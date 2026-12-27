package com.envi.wispr.polish

import com.envi.wispr.process.EngineDeadline
import com.envi.wispr.processing.ProcessingCheckRegistry
import com.envi.wispr.processing.ProcessingBackend
import com.envi.wispr.processing.ProcessingEnvironment
import com.envi.wispr.processing.ProcessingEvidenceStamp
import com.envi.wispr.processing.ProcessingUsage
import com.envi.wispr.processing.ProcessingCheckResult
import com.envi.wispr.processing.ProcessingCheckStatus
import com.envi.wispr.processing.IProcessingCheckCallback
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Intent
import android.os.IBinder
import android.os.SystemClock
import com.envi.wispr.models.EngineCache
import com.envi.wispr.models.ModelManifest
import com.envi.wispr.cleanup.CleanupLanguage
import com.envi.wispr.cleanup.CleanupLanguagePolicy
import com.envi.wispr.cleanup.CleanupOptions
import com.envi.wispr.cleanup.LanguageDetector
import com.envi.wispr.cleanup.PolishPipeline
import com.envi.wispr.cleanup.TextSafety
import com.envi.wispr.debug.DebugLogger
import com.envi.wispr.providers.AndroidKeystoreSecretStore
import com.envi.wispr.providers.ProviderPolishClient
import com.envi.wispr.providers.ProviderPolishRequest
import com.envi.wispr.providers.ProviderPolishResult
import com.envi.wispr.providers.SecretStore
import com.envi.wispr.providers.capabilities
import com.envi.wispr.debug.TakeLog
import java.io.Closeable
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The processing fact a local generation deadline reports (#559): the route that was running and what its load
 * already proved, and no failure of its own. A timeout means this one generation ran past its budget, not that the
 * native runtime cannot start. Reporting it as a runtime failure struck every standard route from the saved evidence,
 * so a Custom priority was left with no qualified route and every later take, across restarts, answered
 * `LOCAL_NOT_READY`. The take still falls back to the deterministic text, and the next request starts on a fresh
 * process. A route that failed to LOAD before the running one took over is still reported, under the load's own stamp,
 * because that failure is real whatever the generation did. Real runtime failures keep their own producers (the load
 * observation in `run` and the qualification check), which this does not touch.
 *
 * [resident] is read with the same test `run` applies before it generates, so a reused instance is recognised even
 * when its configuration is a newer copy of the captured one. `expireLocal` stamps the result when the deadline wins.
 */
internal fun localTimeoutUsage(
    resident: S1LoadedConfiguration,
    modelReady: Boolean,
    requested: S1LoadConfiguration,
    policy: PolishPolicy.LocalS1,
    artifactSha256: String,
): ProcessingUsage {
    val running = resident.loaded?.takeIf { modelReady && requested.artifactStamp.isNotEmpty() && resident.matches(requested) }
    return ProcessingUsage(
        running?.backend, requested.contextId, policy.processing, acceptedLocalText = false,
        failedBackendCodes = running?.failedBackendCodes.orEmpty(), runtimeFailed = false, modelId = policy.model.wire,
        artifactStamp = requested.artifactStamp, artifactSha256 = artifactSha256, loadStamp = running?.failureStamp,
        generationFailed = false,
    )
}

/**
 * Closed set of native prompt-context refusals produced by `mnn_jni.cpp` and `s1_jni.cpp` when a part's tokenized
 * prompt leaves no room in the context window. These reflect input size rather than an engine defect, so they refuse
 * only that part (preserving earlier polished parts) and never set `generationFailed = true`.
 */
private val PROMPT_CONTEXT_REFUSALS = setOf(
    "ERROR: prompt exceeds context",
    "ERROR: S1 prompt exceeds the mobile context limit",
)

/** Classifies one local runtime output string into an accepted, per-part refused, or failed answer. */
internal fun classifyLocalGenerationOutput(
    part: String,
    output: String,
    end: GenerationEnd?,
): PolishParts.Answer {
    if (output in PROMPT_CONTEXT_REFUSALS) return PolishParts.Answer.Refused("prompt exceeds context")
    if (output.startsWith("ERROR:")) return PolishParts.Answer.Failed(PolishReason.LOCAL_FAILED)
    val cleaned = output.substringAfterLast("</think>").trim()
    return PolishParts.judge(part, cleaned, end)
}

/**
 * Keeps S1-mini loaded in a separate process so ASR memory can be reclaimed independently.
 *
 * The engine holds no settings. Every request carries its own [PolishPolicy] snapshot and every
 * answer is one [PolishOutcome] with the request's id (issue #69): a live `:polish` process used to
 * keep the preference values it read when it was created, so a mode change on the screen never
 * reached it. The only state the engine owns is whether its local model is loaded.
 */
class PolishService : Service() {
    companion object {
        /**
         * A model load's hard deadline (#344): about six times the slowest load measured on the S26, 10.63 s for the
         * first GPU load while its kernels compile (`polish-engines.md`).
         */
        internal const val MODEL_LOAD_DEADLINE_MS = 60_000L

        /** How long the orderly close may wait behind the worker before the process ends instead (#344). */
        internal const val ORDERLY_CLOSE_BOUND_MS = 5_000L
        private const val TAG = "PolishService"

        /** The take id a request from the legacy, take-less `polishRequest` carries in the local log (#378). */
        private const val LEGACY_TAKE = "untracked"
        private const val EXIT_GRACE_MS = 300L
    }

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "S1PolishThread")
    }

    /**
     * The failure answers' own worker (#291): never the binder thread, never [executor], which may be wedged (#75).
     * A daemon, so it never holds the process open.
     */
    private val fallbackLane = PolishFallbackLane.withProvenance(
        worker = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "PolishFallbackThread").apply { isDaemon = true } },
        prepareOutcome = { raw, options, log -> fallbackDetails(raw, options, log) },
    )
    private lateinit var secrets: SecretStore
    private val providerClient = ProviderPolishClient()
    private val registry = PolishRequestRegistry()
    private val qualificationRegistry = ProcessingCheckRegistry()
    private val activeQualifications = AtomicInteger()
    private val resident = S1LoadedConfiguration()
    private var lastLoadStamp: ProcessingEvidenceStamp? = null
    private var lastLoadObservation: Pair<S1LoadConfiguration, Pair<String, Boolean>>? = null
    @Volatile
    private var selectedRuntime: S1RuntimeKind? = null
    // Owned by the single worker thread (#528). Switching between S1-mini and EG-1 Micro releases
    // the active native runtime first so at most one heavy model stays resident.
    private var activeRuntimeKind: S1RuntimeKind? = null
    private var activeRuntime: S1Runtime? = null

    private fun runtimeFor(kind: S1RuntimeKind, model: LocalPolishModel): S1Runtime {
        val existing = activeRuntime
        if (existing != null && activeRuntimeKind == kind) return existing
        if (existing != null) {
            DebugLogger.log(TAG, "Releasing ${activeRuntimeKind?.identity} before switching to ${kind.identity}")
            try { existing.close() } finally {
                activeRuntime = null
                activeRuntimeKind = null
            }
        }
        val created = S1Runtime.create(kind, applicationContext, deadlineScheduler)
        activeRuntime = created
        activeRuntimeKind = kind
        selectedRuntime = kind
        val reason = when (model) {
            LocalPolishModel.EG1_MICRO -> "EG-1 Micro runs on MNN"
            LocalPolishModel.S1_MINI -> S1RuntimeKind.reason
        }
        DebugLogger.log(TAG, "Local S1 runtime: ${kind.identity} ($reason)")
        return created
    }

    /**
     * Reads the dictation's language off the finished transcript so deterministic cleanup does not apply
     * English number, money and date rules to the other 24 languages Parakeet v3 decodes (#107).
     * Built in `onCreate`, not as a field initializer and NOT lazily. A field initializer runs before the
     * service's context is attached, and the detector needs an application context to initialize ML Kit
     * in THIS process — `:polish`, where ML Kit's own `ContentProvider` initializer never runs. A `Lazy`
     * would fix that and reopen the close-versus-first-use race one level ABOVE the detector's own lock:
     * `onDestroy` could observe it uninitialised, return, and an in-flight binder callback could then
     * construct it after the only close opportunity had passed. Constructing eagerly in `onCreate` loads
     * no model, so the detector's lock owns the whole race (review round 5).
     */
    private lateinit var languageDetector: MlKitLanguageDetector

    // The hard deadline on local generation runs on its own thread because the worker it watches may be
    // wedged inside native code (#75). Expiry delivers, poisons, and ends this process.
    private val deadlineScheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "S1DeadlineThread").apply { isDaemon = true }
    }
    private val deadline = EngineDeadline(deadlineScheduler)

    /** Once a local generation has timed out the runtime is never reused; this process is ending. */
    private val poisoned = AtomicBoolean(false)

    /** Local requests accepted and not yet finished, queued or running; counted before they reach the worker. */
    private val activeLocalRequests = AtomicInteger()
    private val activeModelLoads = AtomicInteger()

    @Volatile
    private var modelReady = false

    @Volatile
    private var modelStatus = "Waiting to load ${S1Config.MODEL_NAME}"

    @Volatile
    private var modelLoading = false

    /**
     * Guards a warm-up's admission against destruction (#344): `ensureModelLoaded` queues a load only while not
     * [destroyed], and `onDestroy` reads [modelLoading] under the same lock, so no load can be queued behind the
     * orderly close after destruction decided there was none.
     */
    private val loadLock = Any()
    @Volatile private var destroyed = false
    private val coldCacheObservers = mutableListOf<IPolishLoadObserver>()

    private val binder = object : IPolishService.Stub() {
        override fun polishRequest(
            requestId: Long,
            rawText: String?,
            removeFillers: Boolean,
            spokenEmoji: Boolean,
            spokenPunctuation: Boolean,
            policy: PolishPolicy?,
            callback: IPolishCallback?,
        ) = accept(requestId, rawText, CleanupOptions(removeFillers, spokenEmoji, spokenPunctuation), policy, takeId = "", callback)

        /** The versioned request (issue #176): identical, plus the take's id bound to the request entry. */
        override fun polishRequestForTake(
            requestId: Long,
            rawText: String?,
            removeFillers: Boolean,
            spokenEmoji: Boolean,
            spokenPunctuation: Boolean,
            policy: PolishPolicy?,
            takeId: String?,
            callback: IPolishCallback?,
        ) = accept(requestId, rawText, CleanupOptions(removeFillers, spokenEmoji, spokenPunctuation), policy, takeId.orEmpty(), callback)

        override fun polishRequestWithCleanupForTake(
            requestId: Long,
            rawText: String?,
            cleanup: CleanupRequestOptions?,
            policy: PolishPolicy?,
            takeId: String?,
            callback: IPolishCallback?,
        ) = accept(requestId, rawText, cleanup?.options ?: CleanupOptions(), if (cleanup == null) null else policy, takeId.orEmpty(), callback)

        private fun accept(
            requestId: Long,
            rawText: String?,
            options: CleanupOptions,
            policy: PolishPolicy?,
            takeId: String,
            callback: IPolishCallback?,
        ) {
            val raw = rawText.orEmpty().trim()
            // The request's own take id (#378), never only the registry's: polish can answer before registration.
            val log = TakeLog(takeId.ifEmpty { LEGACY_TAKE }, TAG).also { it.startPipeline() }
            log.words("polish_input") { raw }
            if (raw.isBlank()) {
                deliver(callback, PolishOutcome(requestId, raw, PolishEngineLabels.NO_SPEECH, PolishReason.NO_SPEECH, 0, 0), log)
                return
            }
            // Our own client always sends the take's frozen policy; a null one is a protocol fault, never the
            // user's Off (#278). Answer the deterministic text as UNEXPECTED, which raises its defect.
            if (policy == null) {
                log.warn("Polish request $requestId carried no policy")
                fallbackLane.answer(requestId, raw, options, PolishReason.UNEXPECTED, log) { deliver(callback, it, log) }
                return
            }
            val effectivePolicy: PolishPolicy = policy
            if (poisoned.get()) {
                // This process is ending after a timeout; a request queued behind the wedged worker would only
                // learn that when the process died. Answer now, from the fallback lane (#291).
                fallbackLane.answer(requestId, raw, options, PolishReason.LOCAL_FAILED, log) { deliver(callback, it, log) }
                return
            }
            val entry = registry.register(requestId)?.also { it.takeId = takeId }
            if (entry == null) {
                log.warn("Refusing polish request $requestId: id already registered")
                fallbackLane.answer(requestId, raw, options, PolishReason.UNEXPECTED, log) { deliver(callback, it, log) }
                return
            }
            val tracksLocal = effectivePolicy is PolishPolicy.LocalS1
            if (tracksLocal) activeLocalRequests.incrementAndGet()
            // The request's one share of the count (#632): worker, rollback and acceptance expiry all release through it.
            val release = if (tracksLocal) OnceRelease { activeLocalRequests.decrementAndGet() } else null
            val acceptedAtMs = SystemClock.elapsedRealtime()
            var acceptance: EngineDeadline.Handle? = null
            try {
                // #632: the engine answers a local request within its shipped hard budget of ACCEPTANCE, whatever is
                // queued ahead on the worker. Non-poisoning until generation takes over; shipped constant, no file read.
                if (effectivePolicy is PolishPolicy.LocalS1 && release != null) {
                    acceptance = deadline.arm(LocalPolishBudget.forModel(effectivePolicy.model).hardMs) {
                        expireNotReady(entry, callback, requestId, raw, options, log, acceptedAtMs, release)
                    }
                }
                val queuedAcceptance = acceptance
                // The budget's debug override is a file read (#291): it happens on the worker, never on this binder thread.
                executor.execute {
                    val workerStartedAtMs = SystemClock.elapsedRealtime()
                    work(entry, callback, requestId, raw, options, effectivePolicy, { localBudget(effectivePolicy) }, log, acceptedAtMs, workerStartedAtMs, queuedAcceptance, release)
                }
            } catch (failure: RuntimeException) {
                // The acceptance expiry already won: it owns the one answer, the count and the entry (#632).
                if (!settleSubmissionFailure(acceptance)) return
                release?.release()
                registry.release(entry)
                throw failure
            }
        }

        override fun warmUpWithPolicy(policy: PolishPolicy?) {
            // Logged here too (#236): the caller only learns that its send failed, never why the load did not start.
            runCatching { if (policy is PolishPolicy.LocalS1) ensureModelLoaded(policy) }
                .onFailure { error -> DebugLogger.warn(TAG, "Polish warm-up failed: ${error.javaClass.simpleName}") }
        }

        override fun cancel(requestId: Long) {
            registry.cancel(requestId)
            fallbackLane.cancel(requestId)
        }

        override fun qualifyProcessing(operationId: Long, backend: String?, callback: IProcessingCheckCallback?) =
            qualifyProcessingForModel(operationId, backend, LocalPolishModel.S1_MINI.wire, callback)

        override fun qualifyProcessingForModel(
            operationId: Long,
            backend: String?,
            modelWire: String?,
            callback: IProcessingCheckCallback?,
        ) {
            val selected = runCatching { ProcessingBackend.fromWire(backend.orEmpty()) }.getOrNull() ?: return
            val model = LocalPolishModel.fromWireOrNull(modelWire) ?: return
            val fallbackContextId = ProcessingEnvironment.s1ContextId(model.descriptor(), S1RuntimeKind.runtimeKindFor(model))
            synchronized(loadLock) {
                if (destroyed || poisoned.get()) {
                    callback?.onChecked(ProcessingCheckResult(operationId, selected, fallbackContextId, ProcessingCheckStatus.RUNTIME_FAILED))
                    return
                }
                val entry = qualificationRegistry.register(operationId) ?: run {
                    callback?.onChecked(ProcessingCheckResult(operationId, selected, fallbackContextId, ProcessingCheckStatus.CANCELLED))
                    return
                }
                activeQualifications.incrementAndGet()
                try { executor.execute { qualify(entry, selected, model, callback) } }
                catch (error: RuntimeException) {
                    activeQualifications.decrementAndGet(); qualificationRegistry.release(entry)
                    throw error
                }
            }
        }
        override fun cancelQualification(operationId: Long) = qualificationRegistry.cancel(operationId)

        override fun isLocalModelReady(): Boolean = modelReady

        override fun localModelStatus(): String = modelStatus

        override fun warmUpAndObserveColdCache(policy: PolishPolicy?, observer: IPolishLoadObserver?): Boolean {
            if (policy !is PolishPolicy.LocalS1) return false
            return synchronized(loadLock) {
                if (destroyed || poisoned.get()) return@synchronized false
                val coldEg1 = policy.model == LocalPolishModel.EG1_MICRO && !eg1CacheBuilt()
                ensureModelLoaded(policy)
                val tracked = coldEg1 && modelLoading
                if (tracked && observer != null) {
                    coldCacheObservers.removeIf { !it.asBinder().isBinderAlive }
                    coldCacheObservers += observer
                }
                tracked
            }
        }
    }

    /**
     * One request on the single worker. For a local request, [acceptance] is the non-poisoning deadline armed at
     * acceptance (#632): it decides who answers until the worker claims it, either at delivery or at the hand-off to
     * native generation, after which the poisoning generation deadline decides. The settlement tracks which side
     * may answer and release the count and the entry ([RequestSettlement]); a timer that won keeps both.
     */
    private fun work(
        entry: PolishRequestRegistry.Entry,
        callback: IPolishCallback?,
        requestId: Long,
        raw: String,
        options: CleanupOptions,
        effectivePolicy: PolishPolicy,
        budgetFor: () -> LocalPolishBudget,
        log: TakeLog,
        acceptedAtMs: Long,
        workerStartedAtMs: Long,
        acceptance: EngineDeadline.Handle?,
        release: OnceRelease?,
    ) {
        // The acceptance expiry already answered: it owns the answer, the count and the entry (#632).
        if (!beginLocalWork(acceptance)) return
        val started = SystemClock.elapsedRealtime()
        // Who may answer and release this request: the acceptance deadline, then (after the hand-off) the generation
        // deadline, or the worker outright. Worker thread only.
        val settlement = RequestSettlement(acceptance)
        fun claim(): Boolean = settlement.claim()
        // The count guards a WEDGED generation. It is released before a healthy delivery: the client may
        // publish and unbind before this worker's finally, and destroy must not read that as work in flight.
        fun releaseLocal() { release?.release() }
        var timing: LocalPolishTiming? = null
        // A later part ran out of time after others were accepted (#641): their text is delivered and the engine still ends.
        var timedOutAfterParts = false
        try {
            val budget = budgetFor()
            val captured = (effectivePolicy as? PolishPolicy.LocalS1)?.let(::configuration)
            timing = captured?.let {
                LocalPolishTiming(
                    (workerStartedAtMs - acceptedAtMs).coerceAtLeast(0L), selectedRuntime,
                    resident.loaded?.takeIf { resident.matches(captured) }?.loadTiming,
                    SystemClock::elapsedRealtime,
                )
            }
            val requestTiming = timing
            val timeoutUsage = if (effectivePolicy is PolishPolicy.LocalS1 && captured != null) {
                localTimeoutUsage(resident, modelReady, captured, effectivePolicy, installedS1Sha256(effectivePolicy.model.descriptor()))
            } else null
            // The single hand-off to the poisoning generation deadline (#632), run by the local adapter right before
            // generation. Armed only for a local generation: the cloud client bounds itself and honours cancel.
            val enterNative: (() -> GenerationEntry)? = (effectivePolicy as? PolishPolicy.LocalS1)?.let { local ->
                {
                    val entered = enterGeneration(
                        acceptance, LocalPolishBudget.forModel(local.model).hardMs, budget, acceptedAtMs, SystemClock::elapsedRealtime,
                        onClaimed = settlement::claimedForGeneration,
                        arm = { hardMs -> deadline.arm(hardMs) { expireLocal(entry, callback, requestId, raw, options, started, log, timeoutUsage, requestTiming) } },
                    )
                    // From here only a successful cancel of the generation deadline gives the request back.
                    if (entered is GenerationEntry.Armed) settlement.generationArmed(entered.handle)
                    entered
                }
            }
            val outcome = if (entry.cancellation.isCancelled) {
                fallbackOutcome(requestId, raw, options, log, PolishReason.CANCELLED)
            } else if (poisoned.get()) {
                fallbackOutcome(requestId, raw, options, log, PolishReason.LOCAL_FAILED)
            } else {
                run(requestId, raw, options, effectivePolicy, entry, started, enterNative, log, timing) { timedOutAfterParts = true }
            }
            if (outcome.reason == PolishReason.LOCAL_TIMEOUT) {
                // The cooperative timeout returned: the same winning path as the hard timer, once this worker holds
                // the generation deadline; a hard expiry that won already owns the delivery and the exit.
                if (claim()) expireLocal(entry, callback, requestId, raw, options, started, log, timeoutUsage, timing)
            } else if (timedOutAfterParts) {
                if (claim()) expireLocal(entry, callback, requestId, raw, options, started, log, timeoutUsage, timing, outcome)
            } else if (claim()) {
                releaseLocal()
                entry.deliverOnce { deliver(callback, outcome.copy(diagnostics = timing.snapshotOrNull(polishedDelivered = outcome.reason == PolishReason.POLISHED)), log) }
            }
            // else: a deadline already expired and owns the delivery (and, for generation, the exit).
        } catch (exception: Exception) {
            log.error("Polish failed", exception)
            val fallback = fallbackOutcome(requestId, raw, options, log, PolishReason.UNEXPECTED, SystemClock.elapsedRealtime() - started)
            if (timedOutAfterParts) {
                if (claim()) expireLocal(entry, callback, requestId, raw, options, started, log, processing = null, timing, fallback)
            } else if (claim()) {
                releaseLocal()
                entry.deliverOnce { deliver(callback, fallback.copy(diagnostics = timing.snapshotOrNull()), log) }
            }
        } finally {
            // A timer that won keeps the count and the entry (#632): the acceptance expiry settles both itself, and a
            // generation expiry keeps the count until the process ends, so destruction still takes the kill path.
            settlement.finish {
                releaseLocal()
                registry.release(entry)
            }
        }
    }

    /**
     * The acceptance deadline's expiry (#632), on the deadline thread: the request was not handed to native
     * generation within its shipped hard budget, typically because a cold model load was ahead of it on the worker.
     * It answers the deterministic text as `LOCAL_NOT_READY` from the fallback lane and never poisons or ends the
     * process: the load keeps its own deadline and finishes cleanly.
     */
    private fun expireNotReady(
        entry: PolishRequestRegistry.Entry,
        callback: IPolishCallback?,
        requestId: Long,
        raw: String,
        options: CleanupOptions,
        log: TakeLog,
        acceptedAtMs: Long,
        release: OnceRelease,
    ) {
        val firedAtMs = SystemClock.elapsedRealtime()
        val runtime = selectedRuntime
        expireNotReadyOnce(
            cancelled = { entry.cancellation.isCancelled },
            release = release,
            retire = { registry.release(entry) },
            answer = {
                log.warn("Local polish acceptance deadline expired for request $requestId after ${firedAtMs - acceptedAtMs}ms; answering not-ready")
                val diagnostics = LocalPolishTiming(firedAtMs - acceptedAtMs, runtime, null, SystemClock::elapsedRealtime).snapshotOrNull()
                val settle: (PolishOutcome) -> Unit = { outcome ->
                    try {
                        if (!entry.cancellation.isCancelled) entry.deliverOnce { deliver(callback, outcome.copy(diagnostics = diagnostics), log) }
                    } finally {
                        registry.release(entry)
                    }
                }
                try {
                    fallbackLane.answer(requestId, raw, options, PolishReason.LOCAL_NOT_READY, log, settle)
                } catch (refused: RuntimeException) {
                    // The lane takes its own refusals; anything else still answers once, with the raw words.
                    settle(PolishOutcome(requestId, raw, PolishEngineLabels.DETERMINISTIC, PolishReason.LOCAL_NOT_READY, 0, 0, processing = null))
                }
            },
        )
    }

    /**
     * The winning expiry path for a local generation, cooperative or hard (#75): poison first, so a request
     * entering during delivery already sees it; deliver [kept], the answer holding the parts accepted before a
     * cooperative timeout (#641), or else the deterministic text, synchronously; then end this
     * process after the reply has returned, because a wedged native generation cannot be interrupted and
     * the runtime is never reused after a coroutine cancellation either. Runs on the worker for the
     * cooperative case and on the deadline thread for the hard case; `deliverOnce` picks one.
     */
    private fun expireLocal(
        entry: PolishRequestRegistry.Entry,
        callback: IPolishCallback?,
        requestId: Long,
        raw: String,
        options: CleanupOptions,
        started: Long,
        log: TakeLog,
        processing: ProcessingUsage?,
        timing: LocalPolishTiming?,
        kept: PolishOutcome? = null,
    ) {
        expireOnce(
            entry,
            poison = {
                poisoned.set(true)
                log.warn("Local polish deadline expired for request $requestId; engine process will end")
            },
            deliver = {
                val diagnostics = timing.snapshotOrNull(polishedDelivered = kept?.reason == PolishReason.POLISHED)
                deliver(
                    callback,
                    kept?.copy(diagnostics = diagnostics)
                        ?: fallbackOutcome(requestId, raw, options, log, PolishReason.LOCAL_TIMEOUT, SystemClock.elapsedRealtime() - started).copy(processing = processing?.copy(generationStamp = ProcessingEvidenceStamp.now(this)), diagnostics = diagnostics),
                    log,
                )
            },
            scheduleExit = { deadline.after(EXIT_GRACE_MS) { endProcess("local timeout") } },
        )
    }

    private fun endProcess(why: String) {
        DebugLogger.warn(TAG, "Ending the polish engine process: $why")
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    /**
     * Debug builds only: `files/debug/polish-deadline-ms` stages the timeout that a real wedge would
     * produce (`device-testing.md` FACT: the-staged-polish-timeout). A release build never reads it.
     */
    private fun localBudget(policy: PolishPolicy?): LocalPolishBudget {
        val shipped = if (policy is PolishPolicy.LocalS1) LocalPolishBudget.forModel(policy.model) else LocalPolishBudget.SHIPPED
        val debuggable = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (!debuggable) return shipped
        val file = File(filesDir, "debug/polish-deadline-ms")
        return LocalPolishBudget.fromOverride(runCatching { file.takeIf(File::isFile)?.readText() }.getOrNull(), shipped)
    }

    /**
     * Debug builds only: `files/debug/polish-stall-ms` holds the worker here, outside the cooperative
     * timeout, for that many milliseconds, which is the only way to stage a WEDGED generation on a phone: the
     * hard timer, the poison, the exit, and the session watchdog above them all fire against a real stall
     * (`device-testing.md` FACT: the-staged-polish-timeout). A release build never reads it. Bounded like the
     * deadline override, and a value outside the bound is ignored.
     */
    private fun debugStall() {
        val debuggable = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (!debuggable) return
        val file = File(filesDir, "debug/polish-stall-ms")
        val stallMs = runCatching { file.takeIf(File::isFile)?.readText()?.trim()?.toLong() }.getOrNull() ?: return
        if (stallMs < 1L || stallMs > LocalPolishBudget.MAX_OVERRIDE_MS) return
        DebugLogger.warn(TAG, "Debug stall of ${stallMs}ms before local generation")
        Thread.sleep(stallMs)
    }

    /**
     * Debug builds only: `files/debug/polish-load-stall-ms` stretches a real, successful model load to that many
     * milliseconds from its start (#632), under the load's own deadline, so the load's total duration is the staged
     * value whatever the phone's real load time (when it is shorter). It is the only way to stage a slow load on a
     * phone whose load is fast, so the acceptance deadline and the minimum generation budget are exercised against a
     * real runtime at a controlled queue time (`device-testing.md` FACT: the-staged-polish-timeout). A release build
     * never reads it; bounded like [debugStall].
     */
    private fun debugLoadStall(loadStartedAtMs: Long) {
        val debuggable = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (!debuggable) return
        val file = File(filesDir, "debug/polish-load-stall-ms")
        val stallMs = runCatching { file.takeIf(File::isFile)?.readText()?.trim()?.toLong() }.getOrNull() ?: return
        if (stallMs < 1L || stallMs > LocalPolishBudget.MAX_OVERRIDE_MS) return
        val remainingMs = stallMs - (SystemClock.elapsedRealtime() - loadStartedAtMs)
        DebugLogger.warn(TAG, "Debug load stall: load held to ${stallMs}ms (${remainingMs.coerceAtLeast(0L)}ms added)")
        if (remainingMs > 0L) Thread.sleep(remainingMs)
    }

    /**
     * The language answer for one request, resolved through the policy's confidence floor. Every exit
     * from this engine goes through [fallbackText] or through `run`, and both call this, so two exits
     * on one request cannot clean the same words under different language answers.
     */
    private fun detectLanguage(text: String): CleanupLanguage =
        CleanupLanguagePolicy.resolve(languageDetector.detect(text))

    /**
     * The deterministic text for every failure exit. Detection lives here rather than at each of the
     * seven call sites it replaced, so a new failure exit cannot forget the language.
     */
    /** [log] is the request's take log when there is one (#378); the take-less lane and legacy path pass null. */
    private fun fallbackDetails(raw: String, options: CleanupOptions, log: TakeLog?): PolishFallback.Outcome =
        PolishFallback.deterministicOutcomeOrWords(raw, options, languageDetector, warn = { message ->
            if (log != null) log.warn(message) else DebugLogger.warn(TAG, message)
        })

    private fun fallbackOutcome(requestId: Long, raw: String, options: CleanupOptions, log: TakeLog?, reason: PolishReason, latencyMs: Long = 0): PolishOutcome {
        val details = fallbackDetails(raw, options, log)
        return PolishOutcome(
            requestId, details.text, PolishEngineLabels.DETERMINISTIC, reason, 0, latencyMs,
            processing = null, diagnostics = null,
            spokenFinalFullStop = details.spokenFinalFullStop, languageCode = details.languageCode,
        )
    }

    /** The single delivery site. A dead client throws here; the throw is logged and goes no further. */
    private fun deliver(callback: IPolishCallback?, outcome: PolishOutcome, log: TakeLog) {
        log.log("polish_done")
        log.log("$outcome")
        log.words("polish_answer") { outcome.text }
        runCatching { callback?.onOutcome(outcome) }
            .onFailure { error -> log.warn("Outcome for request ${outcome.requestId} not delivered: ${error.javaClass.simpleName}") }
    }

    private fun run(
        requestId: Long,
        raw: String,
        options: CleanupOptions,
        policy: PolishPolicy,
        entry: PolishRequestRegistry.Entry,
        started: Long,
        enterNative: (() -> GenerationEntry)?,
        log: TakeLog,
        timing: LocalPolishTiming?,
        onTimedOutAfterParts: () -> Unit,
    ): PolishOutcome {
        // What the model adapter learned about its own failure, recorded before it hands null back
        // to the pipeline, which cannot tell a thrown adapter from a blank answer.
        val requestedLocal = (policy as? PolishPolicy.LocalS1)?.let(::configuration)
        var attempt: PolishReason? = null
        var statusCode = 0
        var attemptedBackend: ProcessingBackend? = null
        var generationFailed = false
        val language = detectLanguage(raw)
        // The words after each cleanup family (#378), into the local log file only.
        val trace: (String, String) -> Unit = { family, text -> log.words("cleanup_$family") { text } }
        val pipeline = when (policy) {
            PolishPolicy.Off, PolishPolicy.CloudUnconfigured -> PolishPipeline.run(raw, options, language, trace = trace)
            is PolishPolicy.LocalS1 -> PolishPipeline.run(raw, options, language, trace = trace, restoreLocalEmoji = true) { cleaned ->
                if (!modelReady || checkNotNull(requestedLocal).artifactStamp.isEmpty() || !resident.matches(requestedLocal)) {
                    attempt = PolishReason.LOCAL_NOT_READY
                    null
                } else when (val entered = checkNotNull(enterNative).invoke()) {
                    // The acceptance expiry won first and owns the answer; this result is never delivered (#632).
                    GenerationEntry.Lost -> { attempt = PolishReason.LOCAL_NOT_READY; null }
                    is GenerationEntry.Refused -> {
                        log.warn("Local polish generation skipped: ${entered.elapsedMs}ms since acceptance leaves too little budget")
                        attempt = PolishReason.LOCAL_NOT_READY
                        null
                    }
                    GenerationEntry.ArmFailed -> {
                        log.warn("Local polish generation skipped: its deadline could not be armed")
                        attempt = PolishReason.UNEXPECTED
                        null
                    }
                    is GenerationEntry.Armed -> {
                        attemptedBackend = resident.loaded?.backend
                        polishWithS1(cleaned, policy.model, policy.control, language, entered.cooperativeMs, log, timing, entered.handle, { entry.cancellation.isCancelled }, onTimedOutAfterParts) { reason ->
                            attempt = reason; generationFailed = reason == PolishReason.LOCAL_FAILED
                        }
                    }
                }
            }
            is PolishPolicy.Cloud -> PolishPipeline.run(raw, options, language, trace = trace) { cleaned ->
                log.words("cloud_prompt") { cleaned }
                val request = ProviderPolishRequest(
                    provider = policy.provider,
                    model = policy.model,
                    prompt = cleaned,
                    apiKey = runCatching { secrets.get(policy.provider) }.getOrNull(),
                    endpoint = policy.endpoint,
                    selfHostedProtocol = policy.protocol,
                    customVocabulary = policy.customVocabulary,
                )
                when (val result = providerClient.polish(request, entry.cancellation)) {
                    is ProviderPolishResult.Success -> result.text.also { answer -> log.words("cloud_answer") { answer } }
                    is ProviderPolishResult.Failure -> {
                        attempt = PolishReason.from(result.kind, result.signal)
                        statusCode = result.statusCode ?: 0
                        null
                    }
                }
            }
        }
        val reason = PolishReason.resolve(policy, pipeline.outcome, attempt)
        val engine = when {
            policy == PolishPolicy.Off -> PolishEngineLabels.OFF
            pipeline.usedModel && policy is PolishPolicy.Cloud -> policy.provider.capabilities().displayName
            pipeline.usedModel -> {
                val localPolicy = policy as PolishPolicy.LocalS1
                val descriptor = localPolicy.model.descriptor()
                val unit = (activeRuntime?.activeComputeUnit ?: "unloaded").uppercase()
                "${descriptor.displayName} by ${descriptor.creator} ($unit)"
            }
            else -> PolishEngineLabels.DETERMINISTIC
        }
        if (pipeline.refusal != null) log.warn("Polish guard refused: ${pipeline.refusal}")
        if (reason == PolishReason.TOO_SHORT) {
            log.log("Polish bypassed: too short")
        } else if (reason != PolishReason.POLISHED && reason != PolishReason.OFF) {
            log.warn("Polish fell back: reason=$reason status=$statusCode")
        }
        log.words("pipeline_result") { pipeline.text }
        val usage = if (policy is PolishPolicy.LocalS1) {
            val requested = checkNotNull(requestedLocal)
            val observation = lastLoadObservation?.takeIf { it.first.contextId == requested.contextId && it.first.artifactStamp == requested.artifactStamp && it.first.preference == requested.preference }?.second
            val failures = (resident.loaded?.takeIf { resident.matches(requested) }?.failedBackendCodes ?: observation?.first).orEmpty().split(',').filter(String::isNotEmpty).toMutableSet()
            if (generationFailed && attemptedBackend != null) failures += attemptedBackend!!.wire
            ProcessingUsage(
                attemptedBackend, requested.contextId, policy.processing, pipeline.usedModel,
                failures.joinToString(","), observation?.second == true, modelId = policy.model.wire,
                artifactStamp = requested.artifactStamp, artifactSha256 = installedS1Sha256(policy.model.descriptor()),
                loadStamp = resident.loaded?.failureStamp ?: lastLoadStamp, generationStamp = if (attemptedBackend != null) ProcessingEvidenceStamp.now(this) else null, generationFailed = generationFailed,
            )
        } else null
        return PolishOutcome(
            requestId,
            pipeline.text,
            engine,
            reason,
            statusCode,
            SystemClock.elapsedRealtime() - started,
            usage,
            diagnostics = null,
            spokenFinalFullStop = pipeline.spokenFinalFullStop,
            languageCode = pipeline.languageCode,
        )
    }

    override fun onCreate() {
        super.onCreate()
        secrets = AndroidKeystoreSecretStore(this)
        languageDetector = MlKitLanguageDetector(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        // The kill condition FIRST (#291): that branch ends the process without closing the detector or waiting for
        // any fallback answer, so nothing a fallback task holds can delay it.
        // Under the load lock (#344): after this no warm-up can queue a load, and a load already queued or running
        // is known here, so the orderly close is never queued behind it.
        val loading = synchronized(loadLock) {
            destroyed = true
            modelLoading
        }
        if (mustKillEngineOnDestroy(poisoned.get(), activeLocalRequests.get() + activeQualifications.get(), loading)) {
            // Orderly destruction would cancel the deadline timer and queue the runtime close behind a
            // worker that may be wedged (#75). The client has already unbound; nothing is owed to it.
            val why = when {
                poisoned.get() -> "destroyed after a local timeout"
                activeLocalRequests.get() > 0 -> "destroyed with ${activeLocalRequests.get()} local request(s) in flight"
                else -> "destroyed while the model was still loading"
            }
            poisoned.set(true)
            super.onDestroy()
            endProcess(why)
            return
        }
        // Orderly: the detector closes behind every admitted fallback answer, so each detects with a live detector
        // (#291); `close` is a no-op when no detection ever loaded a model.
        fallbackLane.close { if (::languageDetector.isInitialized) languageDetector.close() }
        registry.cancelAll()
        qualificationRegistry.cancelAll()
        deadlineScheduler.shutdownNow()
        executor.execute {
            val closedCleanly = try {
                activeRuntime?.close()
                true
            } catch (error: Throwable) {
                DebugLogger.error(TAG, "Orderly polish runtime close failed; ending process", error)
                false
            } finally {
                activeRuntime = null
                activeRuntimeKind = null
                modelReady = false
            }
            if (closedCleanly) {
                val closeObservers = synchronized(loadLock) {
                    val list = coldCacheObservers.toList()
                    coldCacheObservers.clear()
                    list
                }
                closeObservers.forEach { observer -> runCatching { observer.onOrderlyRuntimeClosed() } }
            } else {
                endProcess("orderly polish runtime close threw")
            }
        }
        executor.shutdown()
        // The orderly close waits behind whatever the workers are running (#344 review rounds 2 and 3): a vendor load,
        // a language-detector acquisition or any other task with no deadline of its own, on the main worker or the
        // fallback lane's (whose detector close is queued behind its answers). Rather than list each, the close itself
        // is bounded: BOTH workers must finish within one ORDERLY_CLOSE_BOUND_MS, or one holds something that never
        // returns and the process ends so nothing stays resident. The client has unbound; nothing is owed to it.
        Thread({
            val end = SystemClock.elapsedRealtime() + ORDERLY_CLOSE_BOUND_MS
            val mainDone = runCatching { executor.awaitTermination(ORDERLY_CLOSE_BOUND_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrDefault(false)
            val left = (end - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            val fallbackDone = runCatching { fallbackLane.awaitTermination(left) }.getOrDefault(false)
            if (!mainDone || !fallbackDone) endProcess("a worker did not finish within $ORDERLY_CLOSE_BOUND_MS ms of destruction")
        }, "PolishCloseWatch").apply { isDaemon = true }.start()
        super.onDestroy()
    }

    /**
     * Queues the model load once. `modelReady`, `modelLoading` and `modelStatus` are `@Volatile`: written here
     * under [loadLock] or on the single worker, and read from binder threads (#236, #711).
     */
    private fun ensureModelLoaded(policy: PolishPolicy.LocalS1) = synchronized(loadLock) {
        if (destroyed || poisoned.get()) return@synchronized
        activeModelLoads.incrementAndGet()
        modelLoading = true
        // A queue that refuses the load (the executor is shut down in onDestroy) must not leave loading set,
        // or no later warm-up could ever start one (#236).
        try {
            executor.execute { loadModel(policy) }
        } catch (refused: java.util.concurrent.RejectedExecutionException) {
            finishWarm()
            DebugLogger.warn(TAG, "Polish model load refused: the worker is shut down")
        }
    }

    /**
     * The single worker's model load, queued by [ensureModelLoaded]. Its own hard deadline ([MODEL_LOAD_DEADLINE_MS],
     * #344) ends the process if the vendor load never returns: a request queued behind it on this worker never
     * starts, so never arms its own deadline, and the owner's fail-open handles the lost process. Every exit,
     * including a throw from model selection, clears [modelLoading] and the deadline.
     */
    private fun finishWarm() {
        val finishedObservers = synchronized(loadLock) {
            modelLoading = activeModelLoads.decrementAndGet() > 0
            if (modelLoading) emptyList() else coldCacheObservers.toList()
        }
        finishedObservers.forEach { observer -> runCatching { observer.onColdCacheLoadFinished() } }
    }

    private fun eg1CacheBuilt(): Boolean =
        EgOneMnnRuntime.cacheBuilt(EngineCache.folder(this, ModelManifest.eg1Micro, MNN_VERSION))

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
        ) {
            val observers = synchronized(loadLock) { coldCacheObservers.toList() }
            observers.forEach { observer -> runCatching { observer.onColdCacheLoadFinished() } }
        }
    }

    /** The hash of the local polish revision actually installed (#108, #528), so processing evidence never mixes revisions. */
    private fun installedS1Sha256(
        model: com.envi.wispr.models.ModelDescriptor = com.envi.wispr.models.ModelManifest.s1,
    ): String {
        val descriptor = S1ModelSelector.installedDescriptor(this, model) ?: model
        return if (descriptor.files.size == 1) {
            checkNotNull(descriptor.files.single().sha256)
        } else {
            ProcessingEnvironment.identity(descriptor.files.joinToString { checkNotNull(it.sha256) })
        }
    }

    private fun warmSystemPrompt(model: LocalPolishModel): String = when (model) {
        LocalPolishModel.S1_MINI -> S1Config.SYSTEM_PROMPT
        LocalPolishModel.EG1_MICRO -> EGOneNamedLanguagePromptBuilder.SYSTEM_PROMPT
    }

    private fun configuration(policy: PolishPolicy.LocalS1) = S1ModelSelector.loadConfiguration(
        com.envi.wispr.models.ModelStorage.root(this),
        policy,
        policy.model.descriptor(),
        S1RuntimeKind.runtimeKindFor(policy.model),
    )

    private fun loadModel(policy: PolishPolicy.LocalS1) {
        if (destroyed || poisoned.get()) { finishWarm(); return }
        val modelDescriptor = policy.model.descriptor()
        val runtimeKind = S1RuntimeKind.runtimeKindFor(policy.model)
        val requested = try { configuration(policy) } catch (error: Exception) { finishWarm(); throw error }
        if (requested.artifactStamp.isNotEmpty() && resident.matches(requested)) {
            resident.ensure(requested) { error("Matching runtime must not reload") }
            modelReady = true; finishWarm(); return
        }
        modelReady = false
        // The load and its deadline race once, atomically (`EngineDeadline`, review round 1): a load that returns after
        // the timer won never publishes readiness, and a timer after a load that won never ends the process.
        val stall = runCatching {
            deadline.arm(MODEL_LOAD_DEADLINE_MS) {
                poisoned.set(true)
                endProcess("model load stalled past $MODEL_LOAD_DEADLINE_MS ms")
            }
        }.getOrNull()
        try {
            val selection = S1ModelSelector.resolve(this, modelDescriptor)
            if (selection == null) {
                resident.clear(); activeRuntime?.close()
                modelStatus = "${modelDescriptor.displayName} is not verified in app-private storage"
                DebugLogger.warn(TAG, modelStatus)
                return
            }
            if (stall?.current == EngineDeadline.State.EXPIRED) return

            modelStatus = "Loading ${modelDescriptor.displayName}"
            val started = SystemClock.elapsedRealtime()
            val faultsBefore = MajorFaults.read()
            var loadTiming: S1LoadTiming? = null
            try {
                val resolved = S1ModelSelector.resolvedConfiguration(requested, selection, runtimeKind)
                val loaded = resident.ensure(resolved, failures = { activeRuntime?.failedComputeUnits.orEmpty().split(',').filter(String::isNotEmpty).map(ProcessingBackend::fromWire).toSet() }, failureStamp = { lastLoadStamp }, release = { activeRuntime?.close() }, loadTiming = { loadTiming }) { candidates ->
                    val runtime = runtimeFor(runtimeKind, policy.model)
                    try { runtime.load(selection.file.path, candidates.map { it.wire }) } finally { lastLoadStamp = ProcessingEvidenceStamp.now(this) }
                    val remainingWarmMs = (MODEL_LOAD_DEADLINE_MS - (SystemClock.elapsedRealtime() - started)).coerceAtLeast(1L)
                    if (runtime.warmPrefix(warmSystemPrompt(policy.model), remainingWarmMs)) {
                        DebugLogger.log(TAG, "${modelDescriptor.displayName} prefix warm ready")
                    } else {
                        DebugLogger.warn(TAG, "${modelDescriptor.displayName} prefix warm skipped; requests will decode full prompt")
                    }
                    val completedAt = SystemClock.elapsedRealtime()
                    val faults = MajorFaults.read()?.let { after -> faultsBefore?.let { after - it } }
                    loadTiming = S1LoadTiming(completedAt - started, completedAt, faults)
                    ProcessingBackend.fromWire(runtime.activeComputeUnit)
                }
                debugLoadStall(started)
                val active = checkNotNull(activeRuntime)
                lastLoadObservation = loaded.requested to (active.failedComputeUnits to active.initializationFailed)
                val result = "${runtimeKind.identity} on ${loaded.backend.wire}"
                if (stall != null && !stall.cancel()) return
                modelReady = true
                val elapsed = SystemClock.elapsedRealtime() - started
                modelStatus = "Ready on ${active.activeComputeUnit.uppercase()} in ${elapsed}ms (${modelDescriptor.displayName})"
                // Major faults during the load (#465): a reload read back from flash shows here, not in the status line.
                val faults = loaded.loadTiming?.majorFaults
                DebugLogger.log(
                    TAG,
                    formatS1LoadedLogLine(
                        modelName = modelDescriptor.displayName,
                        runtimeResult = result,
                        modelStatus = modelStatus,
                        candidates = loaded.requested.candidates.map { it.wire },
                        failedComputeUnits = active.failedComputeUnits,
                        majorFaults = faults,
                    ),
                )
            } catch (exception: Throwable) {
                val active = activeRuntime
                lastLoadObservation = requested to (active?.failedComputeUnits.orEmpty() to (active?.initializationFailed == true || exception is S1RuntimeReleaseException))
                if (exception is S1RuntimeReleaseException) { poisoned.set(true); endProcess("model replacement release failed") }
                modelReady = false
                modelStatus = "${modelDescriptor.displayName} unavailable; deterministic fallback active"
                DebugLogger.error(TAG, modelStatus, exception)
            }
        } catch (release: S1RuntimeReleaseException) {
            poisoned.set(true); endProcess("unavailable model release failed")
        } finally {
            stall?.cancel()
            finishWarm()
        }
    }

    /** A separate operation namespace, sharing only the existing native worker and deadline primitive. */
    private fun qualify(
        entry: ProcessingCheckRegistry.Entry,
        backend: ProcessingBackend,
        model: LocalPolishModel,
        callback: IProcessingCheckCallback?,
    ) {
        val descriptor = model.descriptor()
        val runtimeKind = S1RuntimeKind.runtimeKindFor(model)
        // The loaded revision's identity once selection has run (#108); the current one before that.
        var contextId = S1ModelSelector.qualificationContextId(null, descriptor, runtimeKind)
        try {
            ProcessingQualificationTask(
                deadline, MODEL_LOAD_DEADLINE_MS + LocalPolishBudget.forModel(model).hardMs, poisoned,
                destroyed = { destroyed }, close = { activeRuntime?.close() },
                invalidate = { resident.clear(); modelReady = false },
                released = { activeQualifications.decrementAndGet() }, endProcess = ::endProcess,
            ).run(entry, load = {
                if (backend !in ProcessingEnvironment.implementedBackends(runtimeKind, model)) ProcessingCheckStatus.NOT_IMPLEMENTED
                else {
                    val selection = S1ModelSelector.resolve(this, descriptor)
                    if (selection == null) ProcessingCheckStatus.MODEL_MISSING else {
                        contextId = S1ModelSelector.qualificationContextId(selection, descriptor, runtimeKind)
                        runtimeFor(runtimeKind, model).load(selection.file.path, listOf(backend.wire))
                        ProcessingCheckStatus.AVAILABLE
                    }
                }
            }, canary = {
                val input = "um please send the report tomorrow morning"
                val (systemPrompt, userPrompt, maxTokens) = promptFor(model, input, S1ControlSettings.DEFAULT.copy(context = S1Context.GENERAL), CleanupLanguage.Unknown)
                val runtime = checkNotNull(activeRuntime)
                val generated = runtime.generate(
                    systemPrompt, userPrompt, maxTokens, LocalPolishBudget.forModel(model).cooperativeMs,
                )
                if (generated == null) ProcessingCheckStatus.EXPIRED else {
                    val complete = runtime.lastGeneration
                    val cleaned = PolishInputOutputGuard.localAnswer(input, generated)
                    val valid = cleaned.isNotBlank() && !generated.startsWith("ERROR:") && TextSafety.refusal(input, cleaned) == null && complete != null && complete.stopReason == "eos" && !complete.cutOff &&
                        ProcessingBackend.fromWire(runtime.activeComputeUnit) == backend
                    if (valid) ProcessingCheckStatus.AVAILABLE else ProcessingCheckStatus.CANARY_FAILED
                }
            }, answer = { status -> callback?.onChecked(ProcessingCheckResult(entry.operationId, backend, contextId, status, ProcessingEvidenceStamp.now(this))) })
        } finally { qualificationRegistry.release(entry) }
    }

    /**
     * @return the accepted model text, or null with the reason [record]ed: a thrown or `ERROR:`
     * generation is [PolishReason.LOCAL_FAILED]; a blank or unsafe answer is
     * [PolishReason.OUTPUT_REJECTED].
     */
    private fun polishWithS1(
        rawText: String,
        model: LocalPolishModel,
        picks: S1ControlSettings,
        language: CleanupLanguage,
        cooperativeMs: Long,
        log: TakeLog,
        timing: LocalPolishTiming?,
        generationDeadline: EngineDeadline.Handle?,
        cancelled: () -> Boolean,
        onTimedOutAfterParts: () -> Unit,
        record: (PolishReason) -> Unit,
    ): String? {
        debugStall()
        val runtime = checkNotNull(activeRuntime) { "Local polish runtime is not loaded" }
        // Once, on the whole take: every part below is polished under the same answer.
        val control = picks.resolvedFor(rawText, language)
        when (model) {
            LocalPolishModel.S1_MINI -> log.log("S1 control line: ${control.controlLine()}")
            LocalPolishModel.EG1_MICRO -> log.log("EG-1 prompt language=${(language as? CleanupLanguage.Known)?.code ?: "unknown"}")
        }
        // The hard deadline may already have won during a staged stall (#632): it owns the answer and the exit, so
        // nothing native starts.
        val expired = { generationDeadline?.current == EngineDeadline.State.EXPIRED }
        if (expired()) {
            record(PolishReason.LOCAL_TIMEOUT)
            return null
        }
        val parts = PolishParts.split(rawText, model)
        val polishAll = {
            PolishParts.polish(
                parts, cooperativeMs, SystemClock::elapsedRealtime,
                stop = { cancelled() || expired() },
                progress = { accepted -> timing?.partsProgress(parts.size, accepted) },
            ) { part, remainingMs -> generatePart(runtime, promptFor(model, part, control, language), part, remainingMs, log) }
        }
        val result = if (timing == null) polishAll() else timing.measureGeneration(polishAll)
        return when (result) {
            is PolishParts.Result.Failed -> { record(result.reason); null }
            is PolishParts.Result.Text -> {
                log.log("Local polish parts: ${result.accepted}/${parts.size}${if (result.timedOut) ", then out of time" else ""}")
                if (result.timedOut) onTimedOutAfterParts()
                PolishInputOutputGuard.restore(result.text)
            }
        }
    }

    /** The system prompt, the user prompt and the output cap for [text]: one owner for dictation and the backend check. */
    private fun promptFor(
        model: LocalPolishModel,
        text: String,
        control: S1ControlSettings,
        language: CleanupLanguage,
    ): Triple<String, String, Int> = when (model) {
        LocalPolishModel.S1_MINI -> Triple(
            S1Config.SYSTEM_PROMPT,
            S1PromptBuilder.buildUserPrompt(text, control),
            S1PromptBuilder.maxOutputTokens(text),
        )
        LocalPolishModel.EG1_MICRO -> Triple(
            EGOneNamedLanguagePromptBuilder.systemPrompt(language),
            EGOneNamedLanguagePromptBuilder.buildUserPrompt(text),
            EGOneNamedLanguagePromptBuilder.maxOutputTokens(text),
        )
    }

    /** One native call and its checks. A refused answer costs only that part; an engine error, or a timeout before any part was accepted, ends the take. */
    private fun generatePart(
        runtime: S1Runtime,
        prompt: Triple<String, String, Int>,
        part: String,
        remainingMs: Long,
        log: TakeLog,
    ): PolishParts.Answer {
        val (systemPrompt, userPrompt, maxTokens) = prompt
        log.words("local_prompt") { userPrompt }
        val output = try {
            val generated = runtime.generate(systemPrompt, userPrompt, maxTokens, remainingMs)
                ?: return PolishParts.Answer.Failed(PolishReason.LOCAL_TIMEOUT)
            runtime.lastGeneration?.let { log.log(it.logLine()) }
            PolishInputOutputGuard.localAnswer(part, generated)
        } catch (exception: Exception) {
            log.error("S1 generation threw", exception)
            return PolishParts.Answer.Failed(PolishReason.LOCAL_FAILED)
        }
        if (!output.startsWith("ERROR:")) {
            log.words("local_output") { output.substringAfterLast("</think>").trim() }
        }
        val answer = classifyLocalGenerationOutput(part, output, runtime.lastGeneration)
        // The refusal names a rule and counts only, never words (PayloadSanitizer stays untouched).
        when (answer) {
            is PolishParts.Answer.Failed -> log.warn("S1 generation failed")
            is PolishParts.Answer.Refused -> log.warn("Rejected unsafe S1 output: ${answer.why}")
            is PolishParts.Answer.Accepted -> Unit
        }
        return answer
    }
}
