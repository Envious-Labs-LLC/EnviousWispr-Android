package com.envi.wispr.paste

import com.envi.wispr.BuildConfig
import com.envi.wispr.dictionary.DictionaryConsent
import com.envi.wispr.dictionary.FinishedEditCandidate
import com.envi.wispr.dictionary.ObservedInsertion
import com.envi.wispr.dictionary.judgeDictionaryEdit
import com.envi.wispr.vocabulary.CustomTermRepository
import com.envi.wispr.history.HistoryRow
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.InputMethod
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import com.envi.wispr.debug.DebugLogger
import com.envi.wispr.insertion.ClipboardInsertionPolicy
import com.envi.wispr.insertion.ServiceFallbackReason
import com.envi.wispr.ui.DictationSessionService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The accessibility service as Android sees it (#217): its lifecycle callbacks, its
 * `AccessibilityServiceInfo`, the input method it hands the framework, and the published binding every
 * other part of the app reads. The work is its three collaborators': [EditorTargetTracker] (which editor a
 * take aims at), [AccessibilityInsertionRunner] (one insertion, request to outcome) and
 * [AccessibilityBubbleHost] (the floating bubble). Each has one idempotent `close`, called from
 * [onDestroy].
 */
class PasteAccessibilityService : AccessibilityService() {

    companion object {
        /** Part of the 2 s edit budget for detecting the field's language (#574 D11). */
        private const val EDIT_LANGUAGE_BUDGET_MS = 300L
        private const val TAG = "PasteService"

        /** This take pinned its editor late, when focus returned (#589); reset at each take's pin and at its delivery. */
        @Volatile private var latePin: LatePin? = null
        private const val MAIN_CALL_TIMEOUT_MS = 1_000L
        private const val LIFECYCLE_PREFERENCES = "paste_service_lifecycle"
        private const val KEY_STOP_WAS_CLEAN = "stop_was_clean"
        private val STOP_MARKER_LOCK = Any()
        // TYPE_WINDOWS_CHANGED is how the floating bubble learns a docked keyboard came or went; it
        // needs FLAG_RETRIEVE_INTERACTIVE_WINDOWS and canRetrieveWindowContent, both already set.
        /** Browsers that expose their page tree only to a service subscribed to scrolls (#604). */
        private val WEB_TREE_PACKAGES = setOf("com.sec.android.app.sbrowser", "com.sec.android.app.sbrowser.beta")
        /** Windows that never decide the scroll subscription: the Samsung keyboard can be an application window. */
        private const val WEB_TREE_UNREAD_RETRIES = 3
        private const val WEB_TREE_UNREAD_RETRY_MS = 750L
        private val WEB_TREE_IGNORED_PACKAGES = setOf("com.samsung.android.honeyboard", "com.android.systemui")
        private const val BASE_EVENT_TYPES = AccessibilityEvent.TYPE_VIEW_FOCUSED or
            AccessibilityEvent.TYPE_VIEW_CLICKED or
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOWS_CHANGED

        // The one liveness answer. The insertion path reads the field and the UI collects the flow,
        // both written by publishBinding alone so they cannot report different health.
        @Volatile
        private var instance: PasteAccessibilityService? = null

        private val boundState = MutableStateFlow(false)
        private val observedFieldState = MutableStateFlow<FieldTraits?>(null)

        // onServiceConnected can fire more than once for one process. Report the previous stop only
        // on the first, so a reconnect cannot invent an unclean stop that did not happen.
        @Volatile
        private var previousStopReported = false

        /**
         * Whether a service instance is bound right now. Pushed from the lifecycle callbacks, so
         * readers pay nothing at idle (`architecture-rules.md` RULE: no-idle-cost). The Android
         * setting string cannot answer this: it still names a service that has crashed.
         */
        internal val isBound: StateFlow<Boolean> = boundState.asStateFlow()

        /** Content-free traits of the editor most recently remembered or discovered by the service. */
        internal val observedField: StateFlow<FieldTraits?> = observedFieldState.asStateFlow()

        // Process lifetime on purpose: the marker read belongs to no Activity or Service, and it is one
        // short read that ends by itself.
        private val markerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /**
         * Liveness and the stop marker as readiness reads them (#131): one in-memory value per process,
         * which [publishBinding] and every successful marker write below update. Readers take the value
         * and never storage, so no session start or connect waits on disk.
         */
        internal val lifecycle = PasteLifecycleSnapshot(background = { work -> markerScope.launch { work() } })

        /**
         * Starts the one background read of the marker, if nothing has yet. Either readiness reader may
         * call it, with or without a bound service; only the application context is retained.
         */
        internal fun loadStopMarker(context: Context) {
            val appContext = context.applicationContext
            lifecycle.load { readLastStop(appContext) }
        }

        private fun readLastStop(context: Context): LastServiceStop {
            val preferences = context.getSharedPreferences(LIFECYCLE_PREFERENCES, Context.MODE_PRIVATE)
            // Absence is the signal that keeps a user who never connected out of the new state.
            if (!preferences.contains(KEY_STOP_WAS_CLEAN)) return LastServiceStop.NEVER
            return if (preferences.getBoolean(KEY_STOP_WAS_CLEAN, true)) LastServiceStop.CLEAN else LastServiceStop.UNCLEAN
        }

        private fun publishBinding(service: PasteAccessibilityService?) {
            // An orderly withdrawal: the clean mark follows, but a running service's marker reads UNCLEAN
            // until it lands, and unbound with UNCLEAN is the switched-off state (#131). `withdrawing`
            // drops readiness's liveness and suppresses the distinction in one update, under the marker's
            // lock, so an arm that already passed its instance guard finishes first and one arriving later
            // sees no instance and declines; neither can re-publish UNCLEAN over the suppression. A
            // connect takes no lock: the heart's connect path never waits on a storage write.
            val lock = if (service == null) STOP_MARKER_LOCK else Any()
            synchronized(lock) {
                if (service == null) lifecycle.withdrawing() else lifecycle.connected()
                if (service == null) observedFieldState.value = null
                instance = service
                boundState.value = service != null
            }
        }

        /**
         * Starts an event-assisted insertion attempt. The dictated text remains on the
         * clipboard even if Android never restores a safe editable target.
         */
        internal fun pasteWhenTargetReturns(
            row: HistoryRow,
            text: String,
            previousClipboard: ClipData? = null,
            policy: ClipboardInsertionPolicy = ClipboardInsertionPolicy(),
            takeId: String? = null,
            acceptedAtMs: Long = 0L,
        ): InsertionHandoff {
            // Read and reset once per delivery: this take's late pin, if it had one (#589).
            val late = latePin != null
            latePin = null
            val service = instance ?: run {
                DebugLogger.warn(TAG, "Accessibility service is not running; clipboard only")
                return InsertionHandoff.SERVICE_NOT_RUNNING
            }
            val handoff = service.callOnMain(InsertionHandoff.SERVICE_DID_NOT_ANSWER) {
                service.runner.requestInsertion(row, text, previousClipboard, policy, takeId, acceptedAtMs)
            }
            return InsertionJudgement.afterLatePin(late, handoff).also {
                if (it != handoff) DebugLogger.log(TAG, "Late-pinned editor gone at delivery: handoff=${it.name}")
            }
        }

        /**
         * Re-attempts insertion of a saved History transcript whose delivery did not complete (#17).
         * Pins either a currently focused external editor (multi-window) or the last remembered
         * external editor, and schedules the existing insertion runner without emitting a duplicate
         * take telemetry event.
         */
        internal fun insertFromHistory(
            transcriptId: Long,
            text: String,
            policy: ClipboardInsertionPolicy = ClipboardInsertionPolicy(),
            manualSwitch: Boolean = false,
        ): InsertionHandoff {
            if (text.isBlank()) return InsertionHandoff.EMPTY_TEXT
            if (com.envi.wispr.ui.HistoryInsertionRecovery.isSessionRecovered(transcriptId)) {
                return InsertionHandoff.INSERTION_ALREADY_PENDING
            }
            val service = instance ?: run {
                DebugLogger.warn(TAG, "Accessibility service is not running; cannot retry History insertion")
                return InsertionHandoff.SERVICE_NOT_RUNNING
            }
            return service.callOnMain(InsertionHandoff.SERVICE_DID_NOT_ANSWER) {
                if (com.envi.wispr.ui.HistoryInsertionRecovery.isSessionRecovered(transcriptId)) {
                    return@callOnMain InsertionHandoff.INSERTION_ALREADY_PENDING
                }
                when (service.tracker.pinTargetForRecovery(insertionPending = service.runner.isPending)) {
                    DictationTargetPin.PINNED -> {
                        val mark = com.envi.wispr.ui.HistoryInsertionRecovery.recordRecoveryStarted(
                            service.applicationContext,
                            transcriptId,
                        )
                        if (!mark.persisted) {
                            DebugLogger.warn(TAG, "Unable to persist History recovery marker; refusing retry")
                            if (!service.runner.isPending) {
                                service.tracker.clearPinnedTarget()
                            }
                            return@callOnMain InsertionHandoff.SERVICE_DID_NOT_ANSWER
                        }
                        val handoff = service.runner.requestInsertion(
                            row = HistoryRow.Saved,
                            text = text,
                            previousClipboard = null,
                            policy = policy,
                            takeId = null,
                            acceptedAtMs = 0L,
                            recoveryTranscriptId = transcriptId,
                            recoveryHadPriorUncertain = mark.hadPriorUncertain,
                            timeoutMs = AccessibilityInsertionRunner.recoveryTimeoutMs(manualSwitch),
                        )
                        if (handoff != InsertionHandoff.SCHEDULED) {
                            if (!mark.hadPriorUncertain) {
                                com.envi.wispr.ui.HistoryInsertionRecovery.clearPersistedUncertain(
                                    service.applicationContext,
                                    transcriptId,
                                )
                            }
                            if (!service.runner.isPending) {
                                service.tracker.clearPinnedTarget()
                            }
                        }
                        handoff
                    }
                    DictationTargetPin.NO_TARGET -> InsertionHandoff.NO_PINNED_TARGET
                    DictationTargetPin.INSERTION_BUSY -> InsertionHandoff.INSERTION_ALREADY_PENDING
                    DictationTargetPin.SERVICE_NOT_RUNNING -> InsertionHandoff.SERVICE_NOT_RUNNING
                    DictationTargetPin.SERVICE_DID_NOT_ANSWER -> InsertionHandoff.SERVICE_DID_NOT_ANSWER
                }
            }
        }

        internal fun extendRecoveryTimeout(transcriptId: Long) {
            val service = instance ?: return
            service.callOnMain(Unit) {
                service.runner.extendPendingRecoveryDeadline(transcriptId)
            }
        }

        /**
         * The single pin attempt for the take the session owner is admitting; the owner is the only
         * caller, once per take, through `InsertionGateway`, and the answer may be no pin (#192).
         *
         * The answer is [DictationTargetPin] rather than a Boolean because the session has to
         * carry WHY nothing was pinned all the way to the announcement. See
         * [InsertionJudgement.handoffToJudge].
         */
        /** On the take owner's main thread, before any new pin or capture. */
        internal fun stopDictionaryObservation() {
            val service = instance ?: return
            service.dictionaryTakeId = null
            service.dictionaryJudge?.cancel()
            service.dictionaryWatch?.cancel("learning_not_ready")
            service.dictionaryNotice?.close()
        }

        internal fun noteDictionaryTake(takeId: String) {
            if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE) return
            val service = instance ?: return
            service.dictionaryTakeId = takeId.takeIf { DictionaryConsent.allowed }
            // A judge still loading for the last edit could no longer save (its take is superseded): end it now, so its
            // model load never competes with this take (#589).
            service.dictionaryJudge?.cancel()
            service.dictionaryWatch?.cancel("new_take")
            service.dictionaryNotice?.close()
        }

        /** This take's late pin (#589), one read of one value, for onboarding settlement before delivery resets it. */
        internal fun latePin(): LatePin? = latePin

        internal fun pinTargetForDictation(): DictationTargetPin {
            latePin = null
            val service = instance ?: return DictationTargetPin.SERVICE_NOT_RUNNING.also {
                DebugLogger.log(TAG, "No editor pinned at start: result=${it.name}")
            }
            return service.callOnMain(DictationTargetPin.SERVICE_DID_NOT_ANSWER) {
                service.tracker.pinTarget(insertionPending = service.runner.isPending)
            }.also { pin -> if (pin != DictationTargetPin.PINNED) DebugLogger.log(TAG, "No editor pinned at start: result=${pin.name}") }
        }

        internal fun releasePinnedTarget() {
            val service = instance ?: return
            service.callOnMain(Unit) {
                if (!service.runner.isPending) service.tracker.clearPinnedTarget()
            }
        }

        /** The accessibility view id of the pinned editor, or null when nothing is pinned or it has none. */
        internal fun pinnedFieldId(): String? {
            val service = instance ?: return null
            return service.callOnMain(null) { service.tracker.pinnedViewId }
        }

        /**
         * Every window's accessibility tree as `uiautomator dump` XML, or null when no service is
         * bound (#181). Read on the main thread like every other read of `windows`. Only the
         * debug-build dump receiver calls this; it is here because [instance] stays private.
         */
        internal fun windowTreeXml(): String? {
            val service = instance ?: return null
            return service.callOnMain(null) {
                WindowTreeXml.render(WindowTreeXml.fromWindows(service.windows))
            }
        }

        /**
         * An admitted field of our own was withdrawn ([OwnFieldAdmission.withdraw]) without any
         * accessibility event to say so (setup left its practice screen): re-check the remembered
         * editor, so the bubble leaves with the field instead of lingering on the next screen.
         */
        internal fun refreshBubble() {
            val service = instance ?: return
            service.mainHandler.post { service.bubble.refresh() }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainCall = MainThreadHandoff(
        onLooperThread = { Looper.myLooper() == Looper.getMainLooper() },
        post = { runnable -> mainHandler.post(runnable) },
        startTimeoutMs = MAIN_CALL_TIMEOUT_MS,
    )
    /** The stop-marker read and the bubble's dock loads and saves; cancelled after the insertion's teardown. */
    private val historyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tracker = EditorTargetTracker(this, onLatePin = { pin ->
        if (instance === this) {
            latePin = pin
            // Named for the take the recorder shows: every new pin ends the wait, so the wait is that take's (#589,
            // Codex review m9: the practice lesson reads this name).
            com.envi.wispr.shortcuts.RecordingOverlayState.nameTarget(pin.fieldId)
        }
    }) { traits ->
        if (instance === this) observedFieldState.value = traits
    }
    private var dictionaryTakeId: String? = null
    // The edit judge in flight, if any; a new take or learning turning off cancels it, which unbinds `:dictionary`.
    @Volatile private var dictionaryJudge: kotlinx.coroutines.Job? = null
    private var insertionContentEvents = false
    private var dictionaryEditEvents = false
    /**
     * Samsung Internet builds no web page tree for this service (#604): Chromium sizes its tree by what the running
     * services subscribe to, and a scroll subscription asks for the complete tree. Held only while that browser's own
     * app window was the last to change, so no other app pays for scroll events.
     */
    private var webTreeEvents = false
    private val dictionaryWatch = if (BuildConfig.DICTIONARY_LEARNING_AVAILABLE) {
        DictionaryEditWatch(mainHandler, historyScope, ::setDictionaryEvents, ::learnDictionaryEdit)
    } else null
    private val dictionaryNotice = if (BuildConfig.DICTIONARY_LEARNING_AVAILABLE) DictionaryUndoNotice(this, mainHandler) else null

    private val runner = AccessibilityInsertionRunner(
        this,
        mainHandler,
        tracker,
        setContentChanges = ::configureEventMode,
        inputSession = { editorInputSession },
        onObservedInsertion = if (BuildConfig.DICTIONARY_LEARNING_AVAILABLE) ::armDictionaryWatch else null,
    )
    private val bubble = AccessibilityBubbleHost(this, mainHandler, tracker, historyScope)

    override fun onServiceConnected() {
        super.onServiceConnected()
        publishBinding(this)
        configureEventMode(includeContentChanges = false)
        observeWebTreeApp(null)
        bubble.attach()
        DebugLogger.log(TAG, "Accessibility insertion service connected")
        bubble.discoverOnConnect()
        // Disk, and this is the connect path of the heart. Liveness is already published above, so
        // a dictation arriving in this window would otherwise pin a target while a synchronous
        // SharedPreferences load held the main thread and before the event mask was installed.
        historyScope.launch {
            reportPreviousStop()
            // The bubble's remembered dock, applied on the main thread once the disk has answered.
            bubble.restorePosition()
        }
    }

    private val editLanguage by lazy { com.envi.wispr.polish.MlKitLanguageDetector(applicationContext) }

    private fun learnDictionaryEdit(candidate: FinishedEditCandidate, confirm: suspend () -> Boolean, stillWanted: suspend () -> Boolean) =
        historyScope.launch(Dispatchers.Main.immediate) {
            val owner = dictionaryTakeId
            val saveToken = DictionaryConsent.currentSaveToken()
            // Each outcome names the check that decided it, with the take it belongs to and counts only.
            fun outcome(message: String) = DebugLogger.log("DictionaryEdit", message, owner)
            outcome("Finished candidate originalChars=${candidate.original.length} replacementChars=${candidate.replacement.length}")
            val canSend = {
                DictionaryConsent.allowed && owner != null && owner == dictionaryTakeId &&
                    instance === this@PasteAccessibilityService
            }
            // #589: the fix is confirmed in the editor first, then judged. The judge can take seconds on a cold model, and a
            // chat user sends right after fixing a word; the watch keeps only an undo guard from here (see DictionaryEditWatch).
            if (!confirm()) { outcome("Not learned: check=claim_refused"); return@launch }
            // One absolute edit deadline covers detection and judging (review r2 #8).
            val editDeadline = android.os.SystemClock.elapsedRealtime() + com.envi.wispr.dictionary.DICTIONARY_EDIT_BUDGET_MS
            // D11: learn only from confident English context, detected off main inside the edit budget.
            // Timed inside the worker, around the timed block only, so dispatcher waits are not counted as detector time.
            var languageMs = 0L
            val language = withContext(Dispatchers.Default) {
                val languageStart = android.os.SystemClock.elapsedRealtime()
                withTimeoutOrNull(EDIT_LANGUAGE_BUDGET_MS) {
                    com.envi.wispr.cleanup.CleanupLanguagePolicy.resolve(editLanguage.detect(candidate.context))
                }.also { languageMs = android.os.SystemClock.elapsedRealtime() - languageStart }
            }
            // The detector blocks, so the timeout cannot cut it short: the measured time is logged with every outcome.
            val languageTiming = "elapsedMs=$languageMs overBudget=${languageMs > EDIT_LANGUAGE_BUDGET_MS}"
            if (language != com.envi.wispr.cleanup.CleanupLanguage.Known("en")) {
                outcome(when (language) {
                    null -> "Not learned: check=language_timeout_null $languageTiming"
                    com.envi.wispr.cleanup.CleanupLanguage.Unknown -> "Not learned: check=language_unknown $languageTiming"
                    is com.envi.wispr.cleanup.CleanupLanguage.Known -> "Not learned: check=language_not_english $languageTiming"
                })
                return@launch
            }
            outcome("Language check passed $languageTiming")
            if (!canSend()) { outcome("Not learned: check=cannot_send_before_judge"); return@launch }
            val judgeStart = android.os.SystemClock.elapsedRealtime()
            val judge = async { judgeDictionaryEdit(this@PasteAccessibilityService, candidate, canSend, editDeadline) }
            dictionaryJudge = judge
            val verdict = try {
                judge.await()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                // Only the judge was cancelled (a new take, or learning off): this job goes on to log it.
                if (!isActive) throw cancelled
                null
            } finally {
                if (dictionaryJudge === judge) dictionaryJudge = null
            }
            // Counts only: how long the judge took, so cold loads on each phone are measured against the budget.
            val judgeTiming = "judgeMs=${android.os.SystemClock.elapsedRealtime() - judgeStart}"
            if (verdict != true) {
                outcome(when {
                    judge.isCancelled -> "Not learned: check=judge_cancelled $judgeTiming"
                    verdict == false -> "Not learned: check=judge_declined $judgeTiming"
                    else -> "Not learned: check=judge_no_decision $judgeTiming"
                })
                return@launch
            }
            outcome("Judge approved $judgeTiming")
            if (!stillWanted()) { outcome("Not learned: check=fix_gone_before_save"); return@launch }
            // After the editor check, which can wait: a take started meanwhile owns the moment now.
            if (!canSend()) { outcome("Not learned: check=cannot_send_before_save"); return@launch }
            val repository = CustomTermRepository(applicationContext)
            val saved = runCatching {
                DictionaryConsent.saveIfCurrent(saveToken, owner) { repository.saveLearned(candidate.original, candidate.replacement, owner) }
            }
            // Cancellation says nothing about whether the write committed: log it as unknown, then let it end the job.
            saved.exceptionOrNull()?.let {
                if (it is kotlinx.coroutines.CancellationException) {
                    outcome("Save interrupted: check=save_cancelled result=unknown")
                    throw it
                }
            }
            val learned = saved.getOrNull()
            if (learned == null) {
                // Content-free: the exception class only, never its message.
                outcome(saved.exceptionOrNull()?.let { "Not learned: check=save_threw type=${it.javaClass.simpleName}" } ?: "Not learned: check=save_returned_null")
                return@launch
            }
            outcome("Learned one pair")
            if (!DictionaryConsent.allowed || owner == null || owner != dictionaryTakeId ||
                instance !== this@PasteAccessibilityService
            ) return@launch
            dictionaryNotice?.show(candidate.replacement) {
                historyScope.launch {
                    if (runCatching { repository.dismissLearned(learned.revision) }.getOrDefault(false)) {
                        DebugLogger.log("DictionaryEdit", "Undid one pair")
                    }
                }
            }
        }

    private fun setDictionaryEvents(watching: Boolean) {
        dictionaryEditEvents = watching
        configureEventMode(insertionContentEvents)
    }

    private fun armDictionaryWatch(
        takeId: String,
        evidence: ObservedInsertion,
        captured: EditorInputSession.Captured,
    ) {
        fun skip(check: String) = DebugLogger.log("DictionaryEdit", "Not watching: check=$check", takeId)
        if (!DictionaryConsent.allowed) return skip("learning_not_allowed")
        if (dictionaryTakeId != takeId) return skip("take_not_registered_or_superseded")
        val target = tracker.pinnedObservationTarget() ?: return skip("no_observation_target")
        val packageName = target.node.packageName?.toString() ?: return skip("no_package_name")
        if (packageName == this.packageName) return skip("own_app_field")
        val generation = editorInputSession?.observationGeneration(packageName, captured)
            ?: return skip("no_input_generation")
        dictionaryWatch?.arm(evidence, target, generation, takeId)
    }

    private fun configureEventMode(includeContentChanges: Boolean) {
        insertionContentEvents = includeContentChanges
        serviceInfo = AccessibilityServiceInfo().apply {
            eventTypes = BASE_EVENT_TYPES
            if (includeContentChanges) eventTypes = eventTypes or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            if (dictionaryEditEvents) eventTypes = eventTypes or AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
            if (webTreeEvents) eventTypes = eventTypes or AccessibilityEvent.TYPE_VIEW_SCROLLED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            // This is the only writer of serviceInfo, and it replaces the whole object on every
            // call, so the input method flag lives here or it is wiped at the first request (#141).
            flags = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
            notificationTimeout = 50
        }
    }

    /**
     * The web tree check's one worker (#604, Codex review r2): the focused app's root is read OFF main, at most one
     * check at a time, and the thread exits when idle (`architecture-rules.md` RULE: no-idle-cost).
     */
    private val webTreeExecutor = java.util.concurrent.ThreadPoolExecutor(
        0, 1, 5L, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue(),
    ) { runnable -> Thread(runnable, "WebTreeCheck").apply { isDaemon = true } }
    private var webTreeCheckRunning = false
    private var webTreeCheckAgain = false
    /** The focused application window the last conclusive check decided on, or null when none was conclusive. */
    private var webTreeWindowId: Int? = null
    /** The window a pending unread retry belongs to, and the retry itself; cancelled when focus moves (Codex r5). */
    private var webTreeRetryWindowId: Int? = null
    private var webTreeUnreadRetries = 0
    private val webTreeRetry = Runnable { requestWebTreeCheck() }

    /**
     * Turns the scroll subscription on while a browser that needs it for its page tree holds input focus, and off when
     * another app's window does (#604). Every window event compares the focused application window's id (the cached
     * window list, as every window-focus question here) with the last conclusive one, and only a change asks the worker
     * to read that window's app: the 50 ms batch can drop or replace any one event kind (Codex r4, r5), and an
     * unfocused split-screen pane never changes the focused id (Codex r1, r3).
     */
    private fun observeWebTreeApp(event: AccessibilityEvent?) {
        if (event != null && event.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) return
        val focusedId = focusedApplicationWindowId()
        if (focusedId != null && focusedId == webTreeWindowId) return
        if (focusedId != webTreeRetryWindowId) {
            mainHandler.removeCallbacks(webTreeRetry)
            webTreeRetryWindowId = null
            webTreeUnreadRetries = 0
        }
        requestWebTreeCheck()
    }

    private fun focusedApplicationWindowId(): Int? = runCatching {
        windows.firstOrNull { it.isFocused && it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }?.id
    }.getOrNull()

    private fun requestWebTreeCheck() {
        if (webTreeCheckRunning) {
            webTreeCheckAgain = true
            return
        }
        webTreeCheckRunning = true
        runCatching {
            webTreeExecutor.execute {
                val read = runCatching {
                    val focused = windows.firstOrNull { it.isFocused && it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                    WebTreeRead(focused?.id, focused?.root?.packageName?.toString())
                }.getOrDefault(WebTreeRead(null, null))
                mainHandler.post { finishWebTreeCheck(read) }
            }
        }.onFailure { webTreeCheckRunning = false }
    }

    /** One worker read: the focused application window (null when none holds focus) and its app (null when unread). */
    private data class WebTreeRead(val windowId: Int?, val app: String?)

    /**
     * Main thread: apply one check's answer. No focused application window keeps the mode and asks nothing more. An
     * unread root is asked again a few times, tied to its window, then counts as leaving the browser, so the
     * subscription is never held on a guess (Codex r2, r3). Our own window (the take's start window) and the keyboard
     * keep the mode: the browser is still the app being dictated into.
     */
    private fun finishWebTreeCheck(read: WebTreeRead) {
        webTreeCheckRunning = false
        val app = read.app
        val want: Boolean? = when {
            read.windowId == null -> null
            app == null -> if (webTreeUnreadRetries < WEB_TREE_UNREAD_RETRIES) {
                webTreeUnreadRetries++
                webTreeRetryWindowId = read.windowId
                mainHandler.removeCallbacks(webTreeRetry)
                mainHandler.postDelayed(webTreeRetry, WEB_TREE_UNREAD_RETRY_MS)
                null
            } else false
            !OwnFieldAdmission.searches(packageName, app) || app in WEB_TREE_IGNORED_PACKAGES -> null
            else -> app in WEB_TREE_PACKAGES
        }
        if (read.windowId != null && app != null) {
            webTreeWindowId = read.windowId
            mainHandler.removeCallbacks(webTreeRetry)
            webTreeRetryWindowId = null
            webTreeUnreadRetries = 0
        }
        if (want != null && want != webTreeEvents) {
            webTreeEvents = want
            DebugLogger.log(TAG, "Web tree events ${if (want) "on" else "off"}")
            configureEventMode(insertionContentEvents)
        }
        if (webTreeCheckAgain) {
            webTreeCheckAgain = false
            requestWebTreeCheck()
        }
    }

    /** The keyboard pipe: the framework asks for it once the input method flag is set. */
    override fun onCreateInputMethod(): InputMethod = EditorInputSession(this).withDictionaryWatch(dictionaryWatch)

    private val editorInputSession: EditorInputSession?
        get() = inputMethod as? EditorInputSession

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
            dictionaryWatch?.onTextChanged(event)
            return
        }
        // Subscribed only to make a browser build its page tree (#604); nothing here reads it.
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) return
        observeWebTreeApp(event)
        tracker.observeNotesDeparture(event)
        tracker.observeRefocusWindow(event)
        val remembered = tracker.rememberEditableTarget(event)
        bubble.updateBubbleFromEvent(event, remembered)
        runner.onAccessibilityEvent(event.packageName?.toString())
    }

    /**
     * The bubble's direct route into the session owner: start the owner as a foreground service.
     * Returns false when this process may not do that (no microphone permission, or Android refusing
     * a foreground start from a bound accessibility service), and the caller falls back to the
     * transparent launcher. The focused editor is not pinned here: the owner makes the single pin
     * attempt in `beginSession`, and that result is the record every announcement is judged against (#192).
     *
     * The direct route exists because launching an activity, even a 1x1 non-focusable one, pauses the
     * user's app and Chrome then hides its keyboard (measured on the Android 16 emulator, 2026-09-12).
     */
    internal fun startDictationFromBubble(request: String): Boolean {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            return false
        }
        return runCatching { DictationSessionService.sendCommand(this, DictationSessionService.ACTION_START, request) }
            .onFailure { error -> DebugLogger.warn(TAG, "Direct start from the bubble refused: ${error.javaClass.simpleName}") }
            .isSuccess
    }

    override fun onInterrupt() {
        dictionaryWatch?.cancel("service_interrupted")
        dictionaryNotice?.close()
        DebugLogger.warn(TAG, "Accessibility insertion service interrupted")
        // The surface goes; the session owner's phase does NOT. It alone publishes to the bus, so a
        // reconnect renders whatever it retained and a hidden pill never reads as IDLE (#135, R1).
        // The words were accepted against a pinned field and are not going to reach it. This used
        // to copy them and say nothing, which is issue #16's silence reached from the one direction
        // where the service dies holding the text.
        runner.abandon(ServiceFallbackReason.SERVICE_INTERRUPTED, InsertionOutcomeLine.Outcome.INTERRUPTED)
        tracker.clearPinnedTarget()
        bubble.onServiceInterrupted()
    }

    /**
     * Fires before `onDestroy` when the user turns the service off, so the signal is never late.
     * Only this instance may retract its own publication: nulling unconditionally would let an
     * outgoing instance kill a replacement Android had already connected.
     */
    override fun onUnbind(intent: Intent?): Boolean {
        dictionaryWatch?.cancel("service_unbound")
        dictionaryNotice?.close()
        if (instance === this) publishBinding(null)
        markStopWasClean()
        bubble.onServiceUnbound()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        dictionaryWatch?.cancel("service_destroyed")
        dictionaryNotice?.close()
        // Retract the publication FIRST, so no reader sees a healthy binding on a dying service.
        if (instance === this) publishBinding(null)
        bubble.close()
        mainHandler.removeCallbacks(webTreeRetry)
        webTreeExecutor.shutdownNow()
        // The runner copies the words, enqueues the History outcome and requests a Toast while the service
        // is alive. An immediate process kill may lose the Toast. The History write goes on the
        // application's queue (#115).
        runner.close()
        // Nothing is drained here (#115): the take's History writes are the application queue's, in
        // order, and the bubble-position saves on this scope are a preference whose next save wins, so a
        // cancelled in-flight one costs nothing the next open does not restore.
        historyScope.cancel()
        tracker.close()
        // LAST, and written HERE rather than queued behind the outcome write (#115 review, F4): the marker
        // answers whether THIS service stopped in order, which it did once this method runs, and a
        // queued mark could land after a replacement connected and either be declined by the instance
        // guard (the orderly stop then reads as a crash) or overwrite the replacement's own arm. A kill
        // after this point loses only the queued outcome write, which the start-up recovery closes.
        markStopWasClean()
        super.onDestroy()
    }

    private fun lifecyclePreferences() =
        getSharedPreferences(LIFECYCLE_PREFERENCES, Context.MODE_PRIVATE)

    /**
     * Names an unclean stop once per process, then re-arms the marker for the next stop.
     *
     * Nothing else in the app records why this service went away, and it shares the default
     * process, so its death is the app's death. Content-free by construction: one Boolean, no text,
     * no package names.
     */
    private fun reportPreviousStop() {
        runCatching {
            // READ once per process: the marker answers how the PREVIOUS process died, so a second
            // connect inside this one must not re-read our own armed value and invent a crash.
            if (!previousStopReported) {
                previousStopReported = true
                if (!lifecyclePreferences().getBoolean(KEY_STOP_WAS_CLEAN, true)) {
                    DebugLogger.log(TAG, "Reconnected after an unclean stop")
                }
            }
            // ARM on EVERY connect. Turning the service off and on again is the recovery the Home
            // card asks for, and it writes a clean stop; leaving the marker disarmed after that
            // would silence the crash most likely to follow, which is the one this exists to name.
            writeStopMarker(clean = false)
        }.onFailure { error -> DebugLogger.warn(TAG, "Unable to read the previous stop marker: ${error.javaClass.simpleName}") }
    }

    private fun markStopWasClean() = writeStopMarker(clean = true)

    /**
     * The only writer, because the two writes race: arming runs off the connect path so a service
     * that unbinds seconds later would otherwise have its clean stop overwritten by a stale arm and
     * be reported as a crash. `onUnbind` retracts the publication BEFORE marking clean, so an arm
     * that loses the lock sees a stale `instance` and declines, and one that wins is overwritten by
     * the clean write that follows it.
     */
    private fun writeStopMarker(clean: Boolean) {
        synchronized(STOP_MARKER_LOCK) {
            if (!clean && instance !== this) return
            // A replacement has already published, so the marker is ITS arm now. An outgoing
            // instance finishing its teardown must not report the live service's stop as clean:
            // that is the same stuck-at-true marker MIN-1 named, reached from the other side.
            if (clean && instance != null) return
            runCatching {
                lifecyclePreferences().edit().putBoolean(KEY_STOP_WAS_CLEAN, clean).apply()
                lifecycle.recorded(if (clean) LastServiceStop.CLEAN else LastServiceStop.UNCLEAN)
            }.onFailure { error -> DebugLogger.warn(TAG, "Unable to record the stop marker: ${error.javaClass.simpleName}") }
        }
    }

    /**
     * Hands work to this service's main thread. The claim, the single deadline and the reason
     * there is no second one all live in [MainThreadHandoff], where they can be raced by a test.
     *
     * The actions are the tracker's pin and pin release and the runner's `requestInsertion`. Since #362
     * `requestInsertion` admits the text and posts its first attempt, so none of them makes an
     * accessibility call into another process. Once the main-thread body claims the handoff, the caller
     * waits for its admission answer with no second deadline, so it cannot report a fallback while the
     * accepted work continues; read [MainThreadHandoff] for why.
     *
     * The bound on a new action is therefore "cannot block indefinitely", not "returns instantly":
     * no file read, no database call, no network call, and no lock a caller of this may hold.
     */
    private fun <T> callOnMain(fallback: T, action: () -> T): T = mainCall.call(fallback, action)
}

/**
 * One process's in-memory [PasteLifecycle] (#131): liveness and the stop marker, so readiness never reads
 * storage on a caller's thread and never pairs two reads taken at different moments.
 *
 * The first [load] starts the only read of the marker and later calls do nothing. The read's answer lands
 * only while the marker is still Loading: a lifecycle write that [recorded] while the read was in flight
 * is the newer fact. The read holds no lock, so connect, teardown and session start never wait on it.
 * Every change replaces the whole value in one atomic update.
 */
internal class PasteLifecycleSnapshot(private val background: (() -> Unit) -> Unit) {
    private val state = MutableStateFlow(PasteLifecycle())
    private val loadStarted = AtomicBoolean(false)

    val current: StateFlow<PasteLifecycle> = state.asStateFlow()

    fun load(read: () -> LastServiceStop) {
        if (!loadStarted.compareAndSet(false, true)) return
        background {
            val loaded = runCatching(read).fold(
                onSuccess = { StopMarkerState.Available(it) },
                onFailure = { error ->
                    DebugLogger.warn("PasteService", "Unable to read the stop marker: ${error.javaClass.simpleName}")
                    StopMarkerState.Unavailable
                },
            )
            state.update { if (it.marker == StopMarkerState.Loading) it.copy(marker = loaded) else it }
        }
    }

    /** A service instance published itself. Its arm follows and records UNCLEAN while it runs. */
    fun connected() {
        state.update { it.copy(bound = true) }
    }

    /**
     * An orderly stop has begun and its clean mark is not written yet. Liveness drops and the marker
     * claims nothing in the same update, so no reader sees unbound beside the running service's armed
     * UNCLEAN.
     */
    fun withdrawing() {
        state.update { PasteLifecycle(bound = false, marker = StopMarkerState.Unavailable) }
    }

    /** A marker write that succeeded; always newer than whatever the initial read finds. */
    fun recorded(stop: LastServiceStop) {
        state.update { it.copy(marker = StopMarkerState.Available(stop)) }
    }
}
