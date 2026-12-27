package com.envi.wispr.ui

import com.envi.wispr.cleanup.CasualDelivery
import com.envi.wispr.snippets.SnippetExpansion
import com.envi.wispr.snippets.snippetWordSpacing
import com.envi.wispr.cleanup.CasualEnding
import com.envi.wispr.cleanup.CleanupOptions
import com.envi.wispr.cleanup.LanguageDetector
import com.envi.wispr.cleanup.deterministicText
import com.envi.wispr.cleanup.finalizeCasualFallback
import com.envi.wispr.cleanup.restoreVocabularySafely
import com.envi.wispr.polish.LocalPolishModel
import com.envi.wispr.polish.PolishContext
import com.envi.wispr.polish.PolishEngineLabels
import com.envi.wispr.polish.PolishFallback
import com.envi.wispr.polish.PolishOutcome
import com.envi.wispr.polish.PolishPolicy
import com.envi.wispr.polish.PolishReason
import com.envi.wispr.telemetry.AppDefect
import com.envi.wispr.vocabulary.StructuredTermRestorer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The text a take's polish hands back to the session owner (#237): the engine's answer, or the owner's
 * deterministic fallback with the reason it was chosen. The owner publishes it; nothing here does.
 */
internal sealed interface PreparedText {
    val text: String
    val context: PolishContext
    val snippetWordSpacing: Boolean?
    /** What Casual mode did to this text; null when it was off. */
    val casual: CasualDelivery?
    /** The language the engine resolved for this answer (#574 D11: later use runs only on confident English); null if none. */
    val languageCode: String? get() = null

    data class Polished(
        override val text: String,
        val engine: String,
        val latencyMs: Long,
        val reason: PolishReason,
        val statusCode: Int,
        override val context: PolishContext,
        val processing: com.envi.wispr.processing.ProcessingUsage? = null,
        val requestId: Long = 0,
        val diagnostics: com.envi.wispr.polish.LocalPolishDiagnostics? = null,
        val waitMs: Long? = null,
        override val snippetWordSpacing: Boolean? = null,
        override val languageCode: String? = null,
        override val casual: CasualDelivery? = null,
    ) : PreparedText

    data class Fallback(
        override val text: String,
        val reason: PolishReason,
        override val context: PolishContext,
        val waitMs: Long? = null,
        override val snippetWordSpacing: Boolean? = null,
        override val languageCode: String? = null,
        override val casual: CasualDelivery? = null,
    ) : PreparedText
}

/**
 * One take's polish (#237), below [DictationSessionCoordinator]: the request ledger, the first-wins decision,
 * the loss latch and its once-per-take defect (#234), the warm-up (#236), the watchdog, the request listener
 * and its validation, vocabulary restoration and the deterministic fallback. It emits at most one
 * [PreparedText] for an admitted nonblank speech answer, and none when the owner ends the take first; a loss
 * before speech is latched and becomes a fallback only if nonblank speech arrives. Take admission, the
 * terminal arbiter, publication, History and insertion stay with the owner (`architecture-rules.md` RULE:
 * one-owner-for-the-session).
 *
 * An owner admits exactly one take, so a controller lives exactly as long as its take and nothing is reset
 * (`SessionOwnerShapeTest` pins the one-take admission). [lock] is the owner's submission lock, shared so a
 * cancel's reservation and this controller's ledger open, claim and close are one step. Nothing is sent to the
 * engine, cleaned, reported or handed to [onPrepared] while [lock] is held: those run on binder threads and
 * main too, and a synchronous transaction to a stalled engine must never hold the lock.
 */
internal class TakePolishController(
    private val lock: Any,
    /** The owner's injected ledger: one take per owner, so one ledger per take. */
    private val ledger: PolishRequestLedger,
    private val timeout: PolishTimeout,
    private val scope: CoroutineScope,
    /** `pipeline.polish`; the warm-up and each request capture it once, as before (#236). */
    private val link: () -> PolishLink?,
    private val languageDetector: LanguageDetector,
    private val log: SessionLog,
    private val takeId: String,
    private val defectSink: (AppDefect, Map<String, Any?>) -> Unit,
    /** The owner's frozen preferences, read when a disconnect's fallback needs them. */
    private val preferences: () -> SessionPreferences,
    /** The owner's raw words, read under [lock] where the owner writes them. */
    private val transcript: () -> String,
    /** PROCESSING and the arbiter open; read under [lock]. */
    private val isProcessing: () -> Boolean,
    /** Not destroyed and a live state; the warm-up's pre-send check. */
    private val isLive: () -> Boolean,
    private val onPrepared: (PreparedText) -> Unit,
    /** The owner's main dispatcher (#253): every claim and every hand-back runs there. */
    private val mainDispatcher: CoroutineDispatcher,
    /** Not destroyed, not cancelled, nothing committed: read on main before a prepared text is handed back (#253). */
    private val stillPublishable: () -> Boolean,
    /** The vocabulary restorer (#252: a JVM row makes it throw). */
    private val restore: (String, StructuredTermRestorer.Matcher) -> String = { text, matcher -> matcher.restore(text) },
    /** The deterministic cleanup with its language detection (#252: a JVM row makes it throw). */
    private val cleanup: (String, CleanupOptions, LanguageDetector) -> PolishFallback.Outcome = PolishFallback::deterministicOutcome,
    private val matchSnippets: suspend (String) -> SnippetExpansion = { SnippetExpansion.unchanged(it) },
    private val nowMs: () -> Long = android.os.SystemClock::elapsedRealtime,
) {
    /**
     * Who answers this take's polish (#234), decided once under [lock]: nobody yet, a request that is open, or
     * an answer or fallback that has claimed it. Every ledger claim updates it in the same operation, so a
     * polish disconnect and the speech answer can never both publish.
     */
    private sealed interface Decision {
        data object Undecided : Decision
        data class Open(val requestId: Long) : Decision
        data object Claimed : Decision
    }

    /** Guarded by [lock]. */
    @Volatile private var activeExpansion: SnippetExpansion? = null
    private var decision: Decision = Decision.Undecided
    /** Written at request-open and the winning claim, then read by off-main preparation. */
    private var localOpenedAtMs: Long? = null
    @Volatile private var localWaitMs: Long? = null

    /**
     * Polish was lost for this take (#234): refused at bind, never connected, or its process died while the
     * take was live. Written under [lock]; the take publishes the deterministic text with this reason and a
     * reconnect does not un-lose it.
     */
    @Volatile private var lost: PolishReason? = null
    /** #621: true once connect sent the warm-up; Memory saver skips it, so the request's own turn loads the model. */
    @Volatile private var warmedAtConnect = false
    /** Memory saver overlap: completes once the post-speech-release warm-up IPC has been dispatched to `:polish`. */
    @Volatile private var deferredWarm: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    /** One polish-failure defect per take, whichever failure is observed first (#234). */
    private val failureReported = AtomicBoolean(false)

    /** One preparation defect per take (#252): a different defect from a polish failure, so its own gate. */
    private val preparationFailureReported = AtomicBoolean(false)

    /**
     * Every defect this controller raises goes through here (#252): a sink that throws is logged and never
     * stops the hand-back that follows the report.
     */
    private fun report(defect: AppDefect, data: Map<String, Any?>) {
        try {
            defectSink(defect, data)
        } catch (error: Exception) {
            log.warn("Defect ${defect.semanticId} not reported: ${error.javaClass.simpleName}")
        }
    }

    /** A request is open on the ledger; for the owner's cancel log line. */
    val openRequest: Boolean get() = ledger.openId != null

    /** Polish did not bind for this take (#234): latched and reported once. */
    fun bindRefused() = recordLoss(PolishReason.SERVICE_UNAVAILABLE, AppDefect.PolishServiceUnavailable)

    /**
     * The stored polish policy could not be read at take start (#278). With a last read policy the take
     * polishes on it and only the defect is raised; with none, polish is lost for this take like a refused
     * bind, so it publishes the deterministic text with the polish notice.
     */
    fun policyReadFailed(usedLastRead: Boolean) {
        if (usedLastRead) reportFailure(AppDefect.PolishPolicyUnreadable)
        else recordLoss(PolishReason.SETTINGS_UNREADABLE, AppDefect.PolishPolicyUnreadable)
    }

    /**
     * Polish connected. A take that lost polish keeps its deterministic text (#234): a reconnect is for the
     * next take. Warm at connect, measured and decided (#72): every later moment ends with the same two
     * models resident, because the speech model stays loaded after it transcribes, and costs the user 0.9 to
     * 3.1 s of wait (`architecture-rules.md` RULE: isolate-limbs carries the numbers). On IO, never on main
     * (#236): the call is a synchronous transaction into `:polish`, and a stalled polish process must not hold
     * a stop, a cancel or a publication. The link is captured here; the pre-send check is best effort, and
     * nothing ever waits for the call.
     */
    fun connected(policy: PolishPolicy, warm: Boolean = true) {
        if (lost != null) {
            log.log("Polish service reconnected; this take already lost it and keeps the deterministic text")
            return
        }
        val warmed = link()
        if (!warm) log.log("Polish warm-up skipped: Memory saver loads local polish after speech")
        if (warmed != null && warm) {
            warmedAtConnect = true
            scope.launch(Dispatchers.IO) {
                if (!(isLive() && lost == null)) {
                    log.log("Polish warm-up not sent: take $takeId is no longer live")
                    return@launch
                }
                runCatching { warmed.warmUpWithPolicy(policy) }
                    .onFailure { error -> log.warn("Polish warm-up failed for take $takeId: ${error.javaClass.simpleName}") }
            }
        }
        log.log("Polish service connected")
    }

    /**
     * Memory saver (#621): speech has already been released, so start loading on-phone polish immediately
     * in parallel with snippet/vocabulary preparation. [prepare] awaits [deferredWarm] before issuing the
     * polish request so the warm-up IPC is always queued ahead of the request on `:polish`'s worker.
     */
    fun warmAfterSpeechReleased(policy: PolishPolicy) {
        if (lost != null || warmedAtConnect || policy !is PolishPolicy.LocalS1) return
        val warmed = link() ?: return
        warmedAtConnect = true
        val dispatched = kotlinx.coroutines.CompletableDeferred<Unit>()
        deferredWarm = dispatched
        scope.launch(Dispatchers.IO) {
            try {
                if (!(isLive() && lost == null)) {
                    log.log("Polish warm-up not sent: take $takeId is no longer live")
                    return@launch
                }
                runCatching { warmed.warmUpWithPolicy(policy) }
                    .onFailure { error -> log.warn("Polish warm-up failed for take $takeId: ${error.javaClass.simpleName}") }
            } finally {
                dispatched.complete(Unit)
            }
        }
    }

    /**
     * Polish died (#234), after the owner's gate (a live state, not destroyed, nothing committed). It is a
     * limb, so the take never ends for it: the loss is latched and reported once, and the deterministic text
     * is prepared now if a request was open (this path claims it first), else when speech answers. Once the request has
     * its answer nothing was lost: the engine ends its own process after a timeout that kept polished parts (#641).
     */
    fun disconnected() {
        var text = ""
        var answered = false
        val claimedOpen = synchronized(lock) {
            if (lost == null) lost = PolishReason.SERVICE_DIED
            text = transcript()
            when (val seen = decision) {
                is Decision.Open -> ledger.claim(seen.requestId).also { claimed ->
                    if (claimed) {
                        decision = Decision.Claimed
                        recordWait()
                    }
                }
                Decision.Undecided -> false
                Decision.Claimed -> { answered = true; false }
            }
        }
        if (answered) return
        reportFailure(AppDefect.PolishServiceDied)
        if (claimedOpen) fallBack(text, preferences(), PolishReason.SERVICE_DIED)
    }

    /**
     * Polishes nonblank speech on the owner's scope. The state check, the loss check and the ledger open are
     * one step under [lock] (#75, #234), so a cancel either precedes them (no request is sent) or finds the
     * open id and closes it, and a polish disconnect either latched its loss before this (the fallback is
     * chosen here) or finds the open request and claims it. The binder call itself runs outside the lock.
     */
    fun prepare(rawText: String, takePreferences: SessionPreferences) {
        scope.launch {
            // Fails open to the raw words (#252): the request is sent either way.
            val expansion = matchSnippets(rawText)
            val preparedRaw = restoreVocabulary(expansion.masked, takePreferences, STEP_RESTORE_RAW) ?: expansion.masked
            val service = link()
            var fallback: PolishReason? = null
            var unansweredLink = false
            var ended = false
            val requestId = synchronized(lock) {
                if (!isProcessing()) {
                    ended = true
                    return@synchronized null
                }
                if (decision != Decision.Undecided) return@launch
                activeExpansion = expansion.takeIf { it.fired }
                val seenLoss = lost
                if (service == null || seenLoss != null) {
                    // Refused at bind, never connected, or died: this take publishes the deterministic text.
                    decision = Decision.Claimed
                    unansweredLink = seenLoss == null
                    if (seenLoss == null) lost = PolishReason.SERVICE_UNAVAILABLE
                    fallback = seenLoss ?: PolishReason.SERVICE_UNAVAILABLE
                    return@synchronized null
                }
                val opened = ledger.open()
                localOpenedAtMs = if (takePreferences.policy is PolishPolicy.LocalS1) nowMs() else null
                decision = Decision.Open(opened)
                // The watchdog is armed BEFORE the binder call so the call itself is inside the budget.
                // The ledger is the only first-wins gate: an outcome that arrives first closes it.
                scope.launch {
                    timeout.await(takePreferences.policy)
                    // The claim on main (#253), so an answer already queued there before the timeout wins.
                    val won = withContext(mainDispatcher) { claim(opened) }
                    if (!won) return@launch
                    log.warn("Polish watchdog fired for request $opened; cancelling on the engine")
                    cancelClaimed(opened)
                    fallBack(rawText, takePreferences, PolishReason.WATCHDOG_TIMEOUT)
                }
                opened
            }
            if (ended) {
                log.log("Transcript arrived after the session ended; not polishing")
                return@launch
            }
            if (requestId == null) {
                // A bound polish that never connected before speech answered is a failure too (#234).
                if (unansweredLink) {
                    log.warn("Polish service never connected; this take publishes the deterministic text")
                    reportFailure(AppDefect.PolishServiceUnavailable)
                }
                fallBack(rawText, takePreferences, checkNotNull(fallback))
                return@launch
            }
            try {
                // Memory saver (#621): wait for any post-speech-release warm-up IPC to queue ahead of this request,
                // or load synchronously if `:polish` connected only after speech released.
                deferredWarm?.await()
                if (!warmedAtConnect && takePreferences.policy is PolishPolicy.LocalS1) {
                    runCatching { checkNotNull(service).warmUpWithPolicy(takePreferences.policy) }
                        .onFailure { error -> log.warn("Polish load before request failed for take $takeId: ${error.javaClass.simpleName}") }
                }
                checkNotNull(service).polishRequestWithCleanupForTake(
                    requestId,
                    preparedRaw,
                    takePreferences.cleanup.copy(casualMode = false),
                    takePreferences.policy,
                    takeId,
                    listener(requestId, rawText, takePreferences),
                )
            } catch (error: Exception) {
                log.error("Unable to call polish service", error)
                // The service can throw while alive, so the call itself is reported; a disconnect that
                // follows shares the once gate and raises nothing more (#234). Claimed on main (#253): an
                // answer the engine sent before it threw is queued there first and wins.
                val won = withContext(mainDispatcher) { claim(requestId) }
                if (won) {
                    reportFailure(AppDefect.PolishCallFailed)
                    fallBack(rawText, takePreferences, PolishReason.CALL_FAILED)
                }
            }
            // A cancel that landed between the ledger open and the engine's registration found nothing to
            // cancel on the engine. Now the request is registered, so send it again on the link this request
            // used; on a delivered or never-registered id the engine treats it as a no-op. A read, never a
            // claim: on a normal day the ledger is still open here and must stay open for the outcome.
            if (ledger.openId != requestId) runCatching { service?.cancel(requestId) }
        }
    }

    /**
     * Closes the ledger and returns the id that was open, or null. The owner calls this under [lock] with its
     * cancel reservation and sends the cancel with [sendCancel] after releasing it.
     */
    fun closeOpen(): Long? = ledger.close()

    /** Cancels [requestId] on the engine. Never called with [lock] held. */
    fun sendCancel(requestId: Long) {
        runCatching { link()?.cancel(requestId) }
            .onFailure { error -> log.warn("Unable to cancel polish request $requestId: ${error.javaClass.simpleName}") }
    }

    /**
     * Cancels a request this controller already claimed (a speech drop, the watchdog). Quiet on failure, as
     * before the move: the take's own line already says why it is cancelling. Never called with [lock] held.
     */
    private fun cancelClaimed(requestId: Long) {
        runCatching { link()?.cancel(requestId) }
    }

    /**
     * Closes the ledger and cancels exactly the request that was open, if any. Called as every terminal
     * transition BEGINS and again from the unbind as an idempotent backstop. Never called with [lock] held.
     */
    fun cancelOpen() {
        closeOpen()?.let(::sendCancel)
    }

    private fun listener(requestId: Long, rawText: String, takePreferences: SessionPreferences) = object : PolishListener {
        override fun onOutcome(outcome: PolishOutcome?) {
            // This callback belongs to ONE request and the engine answers it once, so an empty or misnamed
            // outcome is the only answer this request will get: fail open now rather than leave the session
            // in Processing forever.
            if (outcome == null || outcome.requestId != requestId) {
                if (claim(requestId)) {
                    log.warn("Invalid polish outcome for request $requestId")
                    report(AppDefect.PolishProtocolViolation, mapOf("take_id" to takeId, "shape" to if (outcome == null) "null" else "mismatched"))
                    fallBack(rawText, takePreferences, PolishReason.CALL_FAILED)
                }
                return
            }
            if (!claim(outcome.requestId)) {
                log.warn("Ignoring polish outcome for request ${outcome.requestId}: not the open request (reason=${outcome.reason})")
                return
            }
            log.log("Polish outcome ${outcome.requestId}: reason=${outcome.reason} status=${outcome.statusCode}")
            // No correct engine answer is blank for a nonblank request: deterministic cleanup recovers the
            // original rather than erase it, and every fallback keeps that text (#214). A blank answer is a
            // broken engine: the owner's floor, never the raw transcript.
            if (outcome.text.isBlank() && rawText.isNotBlank()) {
                log.warn("Blank polish outcome for request ${outcome.requestId} (reason=${outcome.reason}); publishing the owner's fallback")
                report(AppDefect.PolishProtocolViolation, mapOf("take_id" to takeId, "shape" to "blank"))
                fallBack(rawText, takePreferences, PolishReason.CALL_FAILED)
                return
            }
            // If only the vocabulary restore fails, the engine's own answer lands with its original reason and
            // status (#252); the notice follows that reason, none for POLISHED. Restored off main (#253).
            handBack {
                val restored = restoreVocabulary(outcome.text, takePreferences, STEP_RESTORE_ANSWER) ?: outcome.text
                val casualMode = takePreferences.cleanup.casualMode
                val ended = CasualEnding.applyWithProvenance(
                    restored,
                    casualMode,
                    outcome.languageCode,
                    outcome.spokenFinalFullStop,
                )
                val localPolicy = takePreferences.policy as? PolishPolicy.LocalS1
                val modelDroppedPeriod = outcome.reason == PolishReason.POLISHED &&
                    localPolicy?.model == LocalPolishModel.S1_MINI &&
                    localPolicy.control.styling.dropsFinalPeriod
                PreparedText.Polished(
                    ended,
                    outcome.engine,
                    outcome.latencyMs,
                    outcome.reason,
                    outcome.statusCode,
                    PolishContext.from(takePreferences.policy),
                    outcome.processing, outcome.requestId,
                    outcome.diagnostics, localWaitMs,
                    languageCode = outcome.languageCode,
                    casual = CasualDelivery.resolve(
                        before = restored,
                        after = ended,
                        casualMode = casualMode,
                        modelAlreadyDropsFinalPeriod = modelDroppedPeriod,
                        spokenFinalFullStop = outcome.spokenFinalFullStop,
                        languageCode = outcome.languageCode,
                    ),
                )
            }
        }
    }

    /** Latches this take's polish loss (the first reason wins) and reports it once (#234). */
    private fun recordLoss(reason: PolishReason, defect: AppDefect) {
        synchronized(lock) { if (lost == null) lost = reason }
        reportFailure(defect)
    }

    /** One polish-failure defect per take, raised when the failure is observed, never again at publication. */
    private fun reportFailure(defect: AppDefect) {
        if (failureReported.compareAndSet(false, true)) report(defect, mapOf("take_id" to takeId))
    }

    /**
     * Claims [requestId] on the ledger and marks the decision in ONE operation under [lock] (#234): every
     * answer, watchdog and error exit goes through here, so a polish disconnect sees who won.
     */
    private fun claim(requestId: Long): Boolean = synchronized(lock) {
        ledger.claim(requestId).also { claimed ->
            if (claimed) {
                decision = Decision.Claimed
                recordWait()
            }
        }
    }

    /** Called only by a winning claim under the existing decision lock. */
    private fun recordWait() {
        localWaitMs = localOpenedAtMs?.let { (nowMs() - it).coerceAtLeast(0L) }
    }

    /**
     * The owner's own fallback, handed back under the deterministic label with the reason logged by name.
     * Closes the ledger and cancels the open request first, so a late engine outcome cannot be accepted after
     * it and an abandoned cloud call does not run on.
     */
    private fun fallBack(rawText: String, takePreferences: SessionPreferences, reason: PolishReason) {
        cancelOpen()
        log.warn("Polish fell back on the session owner: reason=$reason")
        handBack { preparedFallback(rawText, takePreferences, reason) }
    }

    /**
     * Prepares a claimed take's text off main (vocabulary restore, ML Kit detection, cleanup) and hands it back
     * on main, once, only while the take can still publish (#253): a callback or a disconnect never runs the
     * preparation on a binder thread or on main, and a take cancelled or destroyed meanwhile publishes nothing.
     */
    private fun handBack(prepare: () -> PreparedText) {
        scope.launch(Dispatchers.IO) {
            val prepared = prepare()
            val expansion = activeExpansion
            val text = if (expansion == null) prepared else {
                // An altered or missing marker cannot be trusted to carry the literal. The intact
                // deterministic result wins, with the original masked transcript as its final floor.
                val restored = expansion.restore(prepared.text)
                val value = restored ?: expansion.restore(deterministic(expansion.masked, preferences()))
                    ?: checkNotNull(expansion.restore(expansion.masked))
                val spacing = snippetWordSpacing(transcript(), languageDetector)
                when (prepared) {
                    is PreparedText.Polished -> if (restored != null) prepared.copy(text = value, snippetWordSpacing = spacing, casual = null)
                        else PreparedText.Fallback(value, PolishReason.OUTPUT_REJECTED, prepared.context, prepared.waitMs, spacing)
                    is PreparedText.Fallback -> prepared.copy(text = value, snippetWordSpacing = spacing, casual = null)
                }
            }
            withContext(mainDispatcher) {
                if (stillPublishable()) onPrepared(text) else log.log("Prepared polish text dropped: the take can no longer publish")
            }
        }
    }

    /**
     * The same deterministic pipeline the engine runs with polish off, so the text a user gets cannot depend
     * on which side failed (issue #69; the regex polisher that used to run here capitalised sentences and
     * appended a period the engine never did). It never throws (#252): on the first step that fails it stops
     * and returns the text completed before that step (`kotlin-patterns.md` RULE:
     * fail-open-to-the-last-good-text), so the fallback always hands its words back.
     */
    private fun preparedFallback(rawText: String, takePreferences: SessionPreferences, reason: PolishReason): PreparedText.Fallback {
        // The language deterministic cleanup resolved travels with the text (#574 D11, review r2 #8).
        var language: String? = null
        var casual: CasualDelivery? = null
        val text = deterministic(activeExpansion?.masked ?: rawText, takePreferences, { casual = it }) { language = it }
        return PreparedText.Fallback(text, reason, PolishContext.from(takePreferences.policy), localWaitMs, languageCode = language, casual = casual)
    }

    private fun deterministic(
        rawText: String,
        takePreferences: SessionPreferences,
        casualDelivery: (CasualDelivery?) -> Unit = {},
        resolvedLanguage: (String?) -> Unit = {},
    ): String {
        var outcome: PolishFallback.Outcome? = null
        return deterministicText(
            rawText,
            restoreRaw = { restoreVocabulary(it, takePreferences, STEP_RESTORE_RAW) },
            clean = { prepared ->
                guarded(STEP_CLEANUP) { cleanup(prepared, takePreferences.cleanup.copy(casualMode = false), languageDetector) }
                    ?.also {
                        outcome = it
                        resolvedLanguage(it.languageCode)
                        log.words(STEP_CLEANUP) { it.text }
                    }
                    ?.text
            },
            restoreCleaned = { restoreVocabulary(it, takePreferences, STEP_RESTORE_CLEANED) },
            finalizeCasual = { final, cleanupInput ->
                finalizeCasualFallback(final, cleanupInput, outcome, takePreferences.cleanup, languageDetector)
                    .also { casualDelivery(CasualDelivery.between(final, it, takePreferences.cleanup.casualMode)) }
            },
        )
    }

    /** The vocabulary restore, or null when it threw ([step] names it in the one preparation defect). */
    private fun restoreVocabulary(text: String, takePreferences: SessionPreferences, step: String): String? = guarded(step) {
        val kept = restoreVocabularySafely(text, takePreferences.matcher, restore)
        // The take's words after this restore step (#378), into the local log file only.
        log.words(step) { kept }
        kept
    }

    /**
     * Runs one preparation step; a thrown `Exception` becomes null and one preparation defect per take. This
     * guard never catches an `Error` (the cancel paths' `runCatching` predates #252 and is out of its scope).
     * Runs outside [lock].
     */
    private fun <T> guarded(step: String, block: () -> T): T? = try {
        block()
    } catch (error: Exception) {
        log.warn("Polish preparation failed at $step: ${error.javaClass.simpleName}")
        reportPreparationFailure(step)
        null
    }

    /** One preparation defect per take (#252), through [report]. */
    private fun reportPreparationFailure(step: String) {
        if (!preparationFailureReported.compareAndSet(false, true)) return
        report(AppDefect.PolishPreparationFailed, mapOf("take_id" to takeId, "step" to step))
    }

    companion object {
        /** The preparation steps a defect names (#252); `SentrySchema` declares exactly these. */
        const val STEP_RESTORE_RAW = "restore_raw"
        const val STEP_CLEANUP = "cleanup"
        const val STEP_RESTORE_CLEANED = "restore_cleaned"
        const val STEP_RESTORE_ANSWER = "restore_answer"
        val PREPARATION_STEPS = setOf(STEP_RESTORE_RAW, STEP_CLEANUP, STEP_RESTORE_CLEANED, STEP_RESTORE_ANSWER)
    }
}
