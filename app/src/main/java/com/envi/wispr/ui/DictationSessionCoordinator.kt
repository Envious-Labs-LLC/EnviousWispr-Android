package com.envi.wispr.ui

import com.envi.wispr.asr.AsrFailureReason
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.asr.SpeechRunFacts
import com.envi.wispr.audio.AudioCaptureService
import com.envi.wispr.audio.CaptureEnding
import com.envi.wispr.audio.RecordingLimits
import com.envi.wispr.audio.SpeechEvidence
import com.envi.wispr.cleanup.CasualDelivery
import com.envi.wispr.cleanup.LanguageDetector
import com.envi.wispr.dictionary.DICTIONARY_USE_BUDGET_MS
import com.envi.wispr.dictionary.LearnedUseRoute
import com.envi.wispr.history.HistoryRecoveryCoordinator
import com.envi.wispr.history.HistoryWriteQueue
import com.envi.wispr.history.TranscriptEntity
import com.envi.wispr.history.TranscriptRepository
import com.envi.wispr.paste.AutoPasteAvailability
import com.envi.wispr.paste.DictationTargetPin
import com.envi.wispr.paste.PasteAccessibilityService
import com.envi.wispr.polish.PolishContext
import com.envi.wispr.polish.PolishEngineLabels
import com.envi.wispr.polish.PolishPolicy
import com.envi.wispr.polish.PolishPublicationFacts
import com.envi.wispr.polish.PolishReason
import com.envi.wispr.providers.PolicyRead
import com.envi.wispr.providers.ProviderConfigurationRepository
import com.envi.wispr.shortcuts.BubbleRequestLedger
import com.envi.wispr.shortcuts.BubbleRequestToken
import com.envi.wispr.shortcuts.BubbleRequests
import com.envi.wispr.shortcuts.DictationSurfaceState
import com.envi.wispr.telemetry.AnalyticsEvent
import com.envi.wispr.telemetry.AppDefect
import com.envi.wispr.telemetry.TakeFacts
import com.envi.wispr.telemetry.TakeOutcomeRecorder
import com.envi.wispr.telemetry.recordTakeEnding
import com.envi.wispr.telemetry.Telemetry
import com.envi.wispr.telemetry.TelemetryChannels
import com.envi.wispr.vocabulary.CustomTerm
import com.envi.wispr.vocabulary.DictionaryVocabularyRevision
import com.envi.wispr.vocabulary.LearnedUse
import com.envi.wispr.vocabulary.LearnedUseInventory
import com.envi.wispr.vocabulary.StructuredTermRestorer
import kotlinx.coroutines.isActive
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The one owner of a dictation take (#186): command admission, its state machine, its arbiter, every
 * transition, the speech and polish callbacks, the publication decision, the cancel paths and teardown.
 * It delegates downward (#216): [CaptureSessionController] talks to the capture process and reports
 * [CaptureEvent]s, [SessionFinalizer] writes the History row and delivers the words once this owner has
 * committed; neither can see the state or decide an ending. The take itself is one [TakeContext]. Reached
 * only through seams ([SessionHost], [RecorderSurface], [InsertionGateway], [SessionLog],
 * [PipelineController]) so a JVM test runs it without a `Service`.
 *
 * The Service is the Android adapter: it builds this owner in `onCreate`, forwards commands, implements the
 * host and calls `destroy` in `onDestroy`. Existing take behaviour keeps its call order across the owner and
 * its collaborators; #216 adds the event handler and the read-only phase view. The Service still stops
 * itself after every take, so a fresh owner begins IDLE with the next command; nothing here survives a take
 * on purpose.
 */
internal class DictationSessionCoordinator(
    private val host: SessionHost,
    private val surface: RecorderSurface,
    /** Says recorder notices on the pill or a toast (#256), and decides whether a once-per-take line is due (#309). */
    private val notices: SessionNoticePresenter,
    private val insertion: InsertionGateway,
    private val log: SessionLog,
    private val preferences: SessionPreferencesSource,
    /** Every per-take History write goes through here, in enqueue order, on the application's worker (#115). */
    private val historyWrites: HistoryWriteQueue,
    /** The History save's diagnostics (#304), application-owned so they outlive this Service's scope. */
    private val historySaves: HistorySaveObserver,
    /** The words' last resort (#288), application-owned: written ahead of delivery, recovered into History at start. */
    private val rescuedWords: RescuedWords,
    /** The start-up History recovery's one owner (#346), application-owned, never on the per-take queue. */
    private val historyRecovery: HistoryRecoveryCoordinator,
    private val languageDetector: LanguageDetector,
    private val loadPolicy: suspend () -> PolicyRead,
    /** The process's last successful policy read, never waiting for a read in progress (#290): the fallback when the read misses its bound. */
    private val lastReadPolicy: () -> PolishPolicy?,
    private val pipeline: PipelineController,
    /** The one session scope; the Service's `SupervisorJob() + Dispatchers.IO`. Its job is cancelled on destroy, never joined (#115). */
    private val scope: CoroutineScope,
    /** `Dispatchers.Main.immediate` in production; a JVM test passes its single owner-thread dispatcher. */
    private val mainDispatcher: CoroutineDispatcher,
    private val polishTimeout: PolishTimeout = DelayPolishTimeout,
    /** How long a take waits for the settings readers to answer before starting on the last values; a test shortens it (#193). */
    private val answerBoundMs: Long = SETTINGS_ANSWER_BOUND_MS,
    /** How long the matcher compile and the policy read may take together before the take starts on fallbacks (#290); a test shortens it. */
    private val preparationBoundMs: Long = PREPARATION_BOUND_MS,
    /** The vocabulary matcher's compile (#290): production's own, a test throws or holds it. */
    private val compileMatcher: (List<CustomTerm>) -> StructuredTermRestorer.Matcher = StructuredTermRestorer::compile,
    /** The one first-wins gate on the polish answer; production mints ids off the device clock, a test off the JVM's. */
    private val polishLedger: PolishRequestLedger = PolishRequestLedger(),
    /** The arbiter's sink: where a committed ending goes. Production records it to telemetry. */
    private val endingSink: (TakeFacts, TerminalReason) -> Unit = ::recordTakeEnding,
    /** Where the owner's defects go. Production sends them to telemetry; a test counts them (#214). */
    private val defectSink: (AppDefect, Map<String, Any?>) -> Unit = Telemetry::defect,
    /** Queues the take's journal admission (#176); a test controls its completion (#258). */
    private val admitTake: (String, TriggerSource) -> Deferred<Boolean>? = { takeId, trigger -> Telemetry.journal?.admit(takeId, trigger) },
    /**
     * The take's captured-audio file (#358): its length and its delete, which runs on a process-owned worker, never
     * the session scope, so a Service teardown right after a take's ending cannot cancel it (#253). A test holds it.
     */
    private val capturedAudio: CapturedAudioFiles,
    /** Processing facts are a limb, recorded only after this owner commits the take. */
    private val recordProcessing: (com.envi.wispr.processing.ProcessingObservation) -> Unit = {},
    /** The main process's model-swap gate (#108); a test passes its own. */
    private val swapGate: com.envi.wispr.models.ModelSwapGate = com.envi.wispr.models.ModelSwapGate.main,
    private val recordingProtection: RecordingProtectionOwner? = null,
    private val matchSnippets: suspend (String) -> com.envi.wispr.snippets.SnippetExpansion = { com.envi.wispr.snippets.SnippetExpansion.unchanged(it) },
    private val rescueWaitBoundMs: Long = RescuedWords.RESCUE_WRITE_BOUND_MS,
    private val dictionaryReady: () -> Boolean = { true },
    private val loadLearnedInventory: (suspend () -> LearnedUseInventory?)? = null,
    private val checkLearnedUse: (suspend (LearnedUse, original: String, deadline: Long, canSend: () -> Boolean, route: LearnedUseRoute) -> Boolean?)? = null,
    /** #574 B1: starts a text-free warm-up of the later-use checker for one take; closed when the take finishes. */
    // #574 B6-R9: the take's later-use checker route, chosen once at take start; the warm-up and the check both use it.
    private val chooseLearnedUse: (() -> LearnedUseRoute?)? = null,
    // Every admitted take, whatever the dictionary's state (review r7 #1): stops a pending optional model build.
    private val onTakeAdmitted: () -> Unit = {},
    // Rechecked under the publication reservation: the take's authorization still holds (B6-R9, review r1 #5).
    private val learnedUseAuthorized: (LearnedUseRoute) -> Boolean = { true },
    private val prewarmLearnedUse: ((LearnedUseRoute) -> java.io.Closeable?)? = null,
) : PipelineController.Listener {
    companion object {
        /**
         * How long the matcher compile and the policy read may take together (#290). Both are milliseconds on a
         * normal day (#258); past this the take starts on their fallbacks, so neither can hold it in STARTING.
         */
        const val PREPARATION_BOUND_MS = 1_000L

        /** The only values a preparation defect carries (#290): `SentrySchema` allowlists exactly these. */
        const val STEP_MATCHER = "matcher"
        const val KIND_TIMEOUT = "timeout"
        const val KIND_ERROR = "error"

        /** How long a take waits for its journal admission before starting anyway (a limb, never a gate). */
        const val JOURNAL_ADMISSION_DEADLINE_MS = 300L

        /**
         * How long a take waits for the two settings readers to ANSWER (#193). Not a gate: a reader still
         * silent at the deadline is a failed read for this take and the take starts on the last values.
         * The wait exists only so an ordinary cold start runs on the user's real values, which DataStore
         * and Room deliver in milliseconds; a hung store cannot hold the microphone longer than this.
         */
        const val SETTINGS_ANSWER_BOUND_MS = 2_000L

    }

    private enum class SessionState { IDLE, STARTING, RECORDING, PROCESSING, CANCELLING, FINISHING, ERROR }
    private enum class CaptureCloseState { SAFE, AWAITING_REPORT, UNSAFE }

    private val state = AtomicReference(SessionState.IDLE)

    /**
     * The admitted take (#216): its id, facts, arbiter (the one referee of how it ends, issue #176), the
     * field it aims at and its History row. [TakeContext.NONE] before admission, whose arbiter refuses
     * everything. Published once, in `beginSession`.
     */
    @Volatile private var take: TakeContext = TakeContext.NONE
    private var learnedInventory: Deferred<LearnedUseInventory?>? = null
    private var learnedWarmup: java.io.Closeable? = null
    private var learnedWarmupJob: kotlinx.coroutines.Job? = null
    @Volatile private var captureCloseState = CaptureCloseState.SAFE
    private var endingFailureLine: String? = null
    private var endingEarbudRefusal: EarbudRefusalNotice? = null

    /** The take's peak loudness, read ONCE at stop like the device label; null when it could not be read. */
    @Volatile private var takePeakAmplitude: Float? = null

    /** The surface named on the last START or TOGGLE command; consumed at admission. */
    @Volatile private var pendingTrigger = TriggerSource.UNKNOWN

    /** Names for the two reservations whose outcome is unknown at the claim. */
    private object Claimants {
        const val PUBLICATION = "publication"
        const val CANCEL = "cancel"
    }

    /**
     * Serialises the final state check, the ledger open and the watchdog launch against `cancelProcessing`
     * (#75): without it the transcription thread can read PROCESSING, lose the CPU to a cancel that closes an
     * empty ledger, and then send a request nothing will ever cancel. Shared with [polish] (#237); no binder
     * call is ever made under it.
     */
    private val polishSubmissionLock = Any()
    private val teardownStarted = AtomicBoolean(false)
    /** The injected scope's job, read once; `destroy` cancels exactly this and never joins it (#115). */
    private val serviceJob: Job = requireNotNull(scope.coroutineContext[Job]) { "the session scope needs a Job" }

    /** The take's raw words, written under [polishSubmissionLock] as soon as speech answers. */
    private var rawTranscript = ""

    /**
     * This take's polish (#237): built at admission beside [take], published after it, null before. An owner
     * admits one take, so it is never replaced.
     */
    @Volatile private var polish: TakePolishController? = null

    /** The bubble request this take was admitted for, or null for a take started elsewhere. */
    @Volatile private var admittedRequest: BubbleRequestToken? = null
    /** The pinned editor's view id, read once at the start beside the pin (#563); null when nothing named one. */
    @Volatile private var targetFieldId: String? = null

    /**
     * A release for this take arrived before capture was running. Consumed at the RECORDING
     * transition: the take stops the moment it can, instead of cancelling as an unmarked STOP would
     * from STARTING (issue #135 plan §3 "Stop and cancel").
     */
    @Volatile private var stopAfterRecording = false
    /** True when `:asr` binding died while STARTING/RECORDING or before speech wait armed; rebound lazily for transcription (#709 AUDIO-P0-2). */
    @Volatile private var speechNeedsRebind = false
    /** Outer `beginSession` preparation coroutine; cancelled on cancel/destroy so an ended take never mutates state. */
    @Volatile private var preparationLaunchJob: Job? = null
    /** Guards `learnedWarmup` lifecycle against concurrent completion vs teardown (`coroutines-leaks P1-1`). */
    private val warmupLock = Any()
    private var warmupClosed = false
    private var learnedUseRouteDeferred: Deferred<LearnedUseRoute?>? = null
    @Volatile private var recordingDurationMs = 0L
    /** The capture clock's last reading, in milliseconds: the speech bound's second source for the take's length (#356). */
    @Volatile private var lastTickMs = 0L
    /** One speech deadline, including a single helper reconnection attempt. */
    private val speechWait = SpeechWait(host)
    @Volatile private var sendSpeechRequest: (() -> Unit)? = null
    /** Written before [speechWait] is armed and read after it is closed, both under its lock. */
    @Volatile private var speechAudioPath: String? = null
    /** Set by [destroy]; the owner's surface is never touched from the application queue after it. */
    private val destroyed = AtomicBoolean(false)
    /** Set once this one-take owner asks the Service to stop; late commands racing `onDestroy` re-issue `stopSelf()`. */
    @Volatile private var stopRequested = false
    private var lastElapsedSecond = -1
    /**
     * The take's cancel, reserved under [publishLock] and committed when the capture process publishes
     * the ending (#115): a cancel no longer waits for the file itself.
     */
    @Volatile private var pendingCancel: TakeArbiter.Token? = null
    @Volatile private var pendingCancelReason: TerminalReason = TerminalReason.CANCELLED_RECORDING
    /** The capture process's side of the take: the lane, the listener and both timers (#216). */
    private val capture = CaptureSessionController(host, surface, log, pipeline, ::onCaptureEvent)

    /** The History row and the delivery, after this owner has decided (#216). */
    private val finalizer = SessionFinalizer(
        host, insertion, log, historyWrites, historySaves, rescuedWords,
        onTerminal = { takeId, result -> runCatching { host.onTakeDeliveryTerminal(takeId, result) } },
        rescueWaitBoundMs = rescueWaitBoundMs,
    )

    /** What the start's lane may read of this owner: two answers, never the state (#216). */
    private val phaseView = object : TakePhaseView {
        override fun isStarting(takeId: String): Boolean =
            state.get() == SessionState.STARTING && take.takeId == takeId

        override fun hasEnded(takeId: String): Boolean =
            take.takeId != takeId || state.get().let { it == SessionState.IDLE || it == SessionState.FINISHING || it == SessionState.ERROR }
    }

    @Volatile private var sessionPreferences = SessionPreferences()

    private val soundCue = com.envi.wispr.audio.RecordingSoundCue { pairing, moment -> host.playRecordingSound(take.takeId, pairing, moment) }
    private var feedbackPreferencesReady = false

    private fun recordingVibrate(cue: HapticCue) {
        if (feedbackPreferencesReady && sessionPreferences.recordingVibrationEnabled) runCatching { host.vibrate(cue) }
    }

    /**
     * Serialises the one STARTING→RECORDING publication (the CAS, the pill, the haptic, the surface) with
     * teardown's invalidation, so a live waiter that won its CAS cannot publish after `onDestroy` hid the
     * overlay, and teardown cannot interleave between the CAS and the publication.
     */
    private val publishLock = Any()
    /**
     * What captured the take, carried on the ending the capture process publishes once its thread has
     * exited and the record is complete (#115). Empty means unknown and is stored as such (#26).
     */
    @Volatile private var captureDeviceLabel = ""

    /** True while a take is in PROCESSING; the Service picks the processing notification on a foreground command. */
    val isProcessing: Boolean get() = state.get() == SessionState.PROCESSING

    /** An ongoing take may be finishing in the background after a denied type change. */
    val hasAdmittedTake: Boolean get() = take !== TakeContext.NONE

    /** The Service's `onCreate` work that is the session's: asking for the start-up recovery, and the preference collectors. */
    fun onCreated() {
        // The application's recovery owner runs it, off the per-take queue (#115) and joined with the History screen's
        // (#346): stale rows an EARLIER process left open, then words an earlier take could not get into History (#288).
        // Nothing here waits on it; a take still tracked in this process is left alone by the rescue step.
        historyRecovery.recover()
        preferences.start(scope)
    }

    /**
     * One command from `onStartCommand`, on the main thread, in arrival order. [action] is one of the
     * Service's four actions; [request] the bubble's token when the bubble sent it; [trigger] the surface.
     */
    fun handleCommand(action: String, request: BubbleRequestToken?, trigger: TriggerSource) {
        pendingTrigger = trigger
        if (request != null && !admitBubbleCommand(action, request)) {
            stopIfIdleOrStopping()
            return
        }
        when (action) {
            DictationSessionService.ACTION_CANCEL -> when (state.get()) {
                SessionState.STARTING -> cancelStarting()
                SessionState.RECORDING -> cancelRecording()
                SessionState.PROCESSING -> cancelProcessing()
                SessionState.IDLE, SessionState.CANCELLING, SessionState.FINISHING, SessionState.ERROR -> stopIfIdleOrStopping()
            }
            DictationSessionService.ACTION_STOP -> when (state.get()) {
                SessionState.STARTING -> cancelStarting()
                SessionState.RECORDING -> stopAndTranscribe()
                SessionState.IDLE, SessionState.PROCESSING, SessionState.CANCELLING, SessionState.FINISHING, SessionState.ERROR -> stopIfIdleOrStopping()
            }
            DictationSessionService.ACTION_TOGGLE -> when (state.get()) {
                SessionState.IDLE -> beginSession()
                SessionState.STARTING -> cancelStarting()
                SessionState.RECORDING -> stopAndTranscribe()
                SessionState.PROCESSING, SessionState.CANCELLING -> Unit
                SessionState.FINISHING, SessionState.ERROR -> stopIfIdleOrStopping()
            }
            DictationSessionService.ACTION_START -> if (state.get() == SessionState.IDLE) {
                beginSession()
            } else {
                Telemetry.capture(AnalyticsEvent.DictationRefused(AnalyticsEvent.DictationRefused.BUSY, pendingTrigger))
                stopIfIdleOrStopping()
            }
        }
    }

    /**
     * Resolve a bubble-marked command against the request ledger BEFORE the ordinary dispatch. Returns
     * true when the ordinary dispatch should now run for this action, false when the command was
     * consumed (noted, retired, stale, refused) and nothing else must happen.
     *
     * Every command reaches this method on the main thread in arrival order, which is the whole
     * reason the ledger lives here and not in the bubble (issue #135 plan §3 "Requests").
     */
    private fun admitBubbleCommand(action: String, request: BubbleRequestToken): Boolean {
        return when (action) {
            DictationSessionService.ACTION_START -> when (val decision = BubbleRequests.resolveStart(request, ownerIdle = state.get() == SessionState.IDLE)) {
                BubbleRequestLedger.StartDecision.Stale -> {
                    log.log("Bubble start refused as stale")
                    Telemetry.capture(AnalyticsEvent.DictationRefused(AnalyticsEvent.DictationRefused.STALE, bubbleTrigger(request)))
                    false
                }
                BubbleRequestLedger.StartDecision.RefusedBusy -> {
                    log.log("Bubble start refused: a take is active")
                    Telemetry.capture(AnalyticsEvent.DictationRefused(AnalyticsEvent.DictationRefused.BUSY, bubbleTrigger(request)))
                    false
                }
                is BubbleRequestLedger.StartDecision.Admitted -> {
                    admittedRequest = request
                    stopAfterRecording = decision.stopAfterRecording
                    beginSession()
                    if (decision.cancelAtOnce) cancelStarting()
                    false
                }
            }
            DictationSessionService.ACTION_STOP, DictationSessionService.ACTION_CANCEL -> {
                val cancel = action == DictationSessionService.ACTION_CANCEL
                when (BubbleRequests.resolveCommand(request, cancel, admittedSeq = admittedRequest?.seq)) {
                    BubbleRequestLedger.CommandDecision.ApplyToAdmitted -> {
                        if (!cancel && state.get() == SessionState.STARTING) {
                            // The hold was released before capture started: finish, never cancel.
                            stopAfterRecording = true
                            false
                        } else {
                            true
                        }
                    }
                    BubbleRequestLedger.CommandDecision.Noted -> {
                        log.log("Bubble ${if (cancel) "cancel" else "release"} noted ahead of its start")
                        false
                    }
                    BubbleRequestLedger.CommandDecision.Ignored,
                    BubbleRequestLedger.CommandDecision.Rejected -> false
                }
            }
            else -> true
        }
    }

    /** The bubble's surface from its own token: a hold and a tap are different surfaces (issue #176). */
    private fun bubbleTrigger(request: BubbleRequestToken): TriggerSource =
        if (request.held) TriggerSource.BUBBLE_HOLD else TriggerSource.BUBBLE_TAP

    /** Released once, at the take's end or the Service's teardown (#108). */
    private val swapPermit = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun releaseSwapPermit() {
        if (swapPermit.compareAndSet(true, false)) swapGate.releaseTake()
    }

    private fun beginSession() {
        // IDLE to STARTING and the swap permit are one step (#108 plan §18.2): a model swap never starts under a take.
        when (swapGate.admitTake { state.compareAndSet(SessionState.IDLE, SessionState.STARTING) }) {
            com.envi.wispr.models.ModelSwapGate.Admission.ADMITTED -> swapPermit.set(true)
            com.envi.wispr.models.ModelSwapGate.Admission.NOT_IDLE -> return
            com.envi.wispr.models.ModelSwapGate.Admission.UPDATING -> {
                log.log("Start refused: a model update is being applied")
                Telemetry.capture(AnalyticsEvent.DictationRefused(AnalyticsEvent.DictationRefused.UPDATING, admittedRequest?.let(::bubbleTrigger) ?: pendingTrigger))
                runCatching { notices.say(SessionNotice.MODEL_UPDATING) }
                admittedRequest = null
                stopAfterRecording = false
                stopIfIdle()
                return
            }
        }
        // Refuse before feedback, journal admission or capture owns anything (#498).
        if (host.promoteToForeground(processing = false) != ForegroundPromotion.ACTIVE) {
            releaseSwapPermit()
            admittedRequest = null
            stopAfterRecording = false
            refuseForegroundStart()
            return
        }
        // The pre-capture chain's origin (#258): the accepted start command, right after IDLE -> STARTING.
        val acceptedAtMs = host.elapsedRealtimeMs()
        historyRecovery.recordAdmitted()
        val takeId = UUID.randomUUID().toString().lowercase(Locale.ROOT)
        runCatching { onTakeAdmitted() }
        PasteAccessibilityService.noteDictionaryTake(takeId)
        synchronized(warmupLock) {
            learnedInventory?.cancel()
            val dictionaryRevision = DictionaryVocabularyRevision.readable()
                .takeIf { loadLearnedInventory != null && dictionaryReady() }
            learnedInventory = loadLearnedInventory?.takeIf { dictionaryRevision != null }?.let { load ->
                scope.async {
                    try {
                        load()?.takeIf { it.revision == dictionaryRevision }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                }
            }
        }
        resetLearnedWarmupForTake()
        runCatching { host.beginRecordingFeedback(takeId) }
        // The take's own log (#378), before any of its lines: it carries the id to the local log file and starts
        // this process's timing of the take.
        val takeLog = log.admitTake(takeId)
        takePeakAmplitude = null
        val trigger = admittedRequest?.let(::bubbleTrigger) ?: pendingTrigger
        pendingTrigger = TriggerSource.UNKNOWN
        val takeFacts = TakeFacts(takeId, trigger)
        fun sinceAccepted() = host.elapsedRealtimeMs() - acceptedAtMs
        // The referee for THIS take, in memory, before anything else (G2 D2). Its sink is a limb: it
        // hands the committed reason to telemetry and never waits on storage or the network.
        val protection = recordingProtection?.begin(takeId, System.currentTimeMillis())
        val arbiter = TakeArbiter { reason ->
            // #560, #563: every non-completed ending delivers no words, so notify the delivery observer immediately.
            if (reason != TerminalReason.COMPLETED) {
                runCatching { host.onTakeDeliveryTerminal(takeId, TakeDeliveryObserver.RESULT_NOT_DELIVERED) }
            }
            runCatching { protection?.ended(reason) }
            runCatching { historyRecovery.ordinaryEnded() }
            endingSink(takeFacts, reason)
        }
        // Every take-fact stamp, journal stage and take breadcrumb goes through the take's recorder (#329).
        val outcome = TakeOutcomeRecorder(takeFacts, defect = ::reportDefect)
        outcome.admitted()
        // Queued HERE, on the main thread, before any command can end this take: the journal applies
        // writes in arrival order, so a cancel that lands during the settings wait can never queue its
        // ending ahead of the admission and leave an open row (code review round 1, F2). The wait for
        // it happens below, before capture starts, under a deadline that never gates the take.
        // A limb (#290): a throw here logs and leaves the take without an admission; it never prevents capture.
        // It must stay a non-blocking enqueue, because this wrapper can catch a throw but cannot bound a block.
        val admission = try {
            admitTake(takeId, trigger)
        } catch (error: Exception) {
            takeLog.warn("Journal admission failed to queue: ${error.javaClass.simpleName}; starting anyway")
            null
        }
        // Where the admission is observed to have landed, not where the wait below returns (#258).
        // An optional measurement: nothing in this handler may throw into the journal writer.
        admission?.invokeOnCompletion { cause ->
            if (cause == null) runCatching {
                if (admission.getCompleted()) outcome.admissionObserved(sinceAccepted())
            }
        }
        surface.showStarting(admittedRequest, takeId)
        // Kept for the whole session. Android may rebind the accessibility service while the user
        // is still speaking, so the state insertion finds minutes later cannot say whether this
        // dictation ever had a field to aim at (`InsertionJudgement.handoffToJudge`).
        val targetPin = insertion.pinTargetForDictation()
        // Name the field this take aims at, for a reader that only wants takes aimed at ITS field.
        targetFieldId = if (targetPin == DictationTargetPin.PINNED) insertion.pinnedFieldId() else null
        surface.nameTarget(targetFieldId)
        // The take, published once (#216). `beginSession` is one uninterrupted main-thread call, and nothing
        // is bound and no coroutine launched before this line, so nothing reads half of one take.
        take = TakeContext(takeId, trigger, takeFacts, outcome, arbiter, targetPin, TakeHistory(historyWrites), acceptedAtMs, takeLog, protection)
        // After the take, in the same main-thread call, and before anything is bound (#237).
        polish = TakePolishController(
            lock = polishSubmissionLock,
            ledger = polishLedger,
            timeout = polishTimeout,
            scope = scope,
            link = { pipeline.polish },
            languageDetector = languageDetector,
            log = takeLog,
            takeId = takeId,
            defectSink = ::reportDefect,
            preferences = { sessionPreferences },
            transcript = { rawTranscript },
            isProcessing = { state.get() == SessionState.PROCESSING && take.arbiter.isOpen },
            isLive = ::polishStillWanted,
            onPrepared = ::publishPrepared,
            matchSnippets = matchSnippets,
            mainDispatcher = mainDispatcher,
            stillPublishable = { !destroyed.get() && take.arbiter.isOpen },
            nowMs = host::elapsedRealtimeMs,
        )
        capture.begin(takeId, phaseView)
        teardownStarted.set(false)
        recordingDurationMs = 0L
        lastTickMs = 0L
        lastElapsedSecond = -1
        pendingCancel = null
        preparationLaunchJob = scope.launch {
            // The four steps before the bind (#281): settings, matcher, policy, admission wait. The jobs are published
            // to this owner as they launch, so a cancel of the starting take cancels them.
            val prepared = preparer.prepare(
                takeId = takeId,
                facts = takeFacts,
                admission = admission,
                sinceAccepted = ::sinceAccepted,
                jobs = { preparationJobs = it },
                stillStarting = { state.get() == SessionState.STARTING && take.takeId == takeId },
            )
            withContext(mainDispatcher) {
                // Checked BEFORE any fallback is reported or taken (#290): a take cancelled or ended during the wait
                // reports nothing and freezes nothing.
                if (state.get() != SessionState.STARTING) {
                    prepared.jobs.forEach { it.cancel() }
                    return@withContext
                }
                if (destroyed.get() || take.takeId != takeId) {
                    prepared.jobs.forEach { it.cancel() }
                    return@withContext
                }
                preparationJobs = emptyList()
                val matcher = when (val step = prepared.matcher) {
                    is Prepared.Ready -> step.value
                    is Prepared.Failed -> {
                        takeLog.warn("Vocabulary matcher ${step.kind}; this take restores no custom words")
                        reportDefect(AppDefect.TakePreparationFailed, mapOf("take_id" to takeId, "step" to STEP_MATCHER, "kind" to step.kind))
                        StructuredTermRestorer.compile(emptyList())
                    }
                }
                val read = when (val step = prepared.policy) {
                    is Prepared.Ready -> step.value
                    is Prepared.Failed -> {
                        takeLog.warn("Polish policy read ${step.kind}; this take uses the last read policy")
                        PolicyRead.Failed(prepared.priorPolicy)
                    }
                }
                val policy = takePolicy(read)
                sessionPreferences = preferences.freeze(prepared.start, matcher, policy)
                outcome.memoryModeFrozen(policy, sessionPreferences.memorySaver)
                outcome.speechEngineFrozen(sessionPreferences.speechEngine)
                synchronized(warmupLock) { learnedInventory }?.let { inventory ->
                    launchLearnedWarmup(takeId, inventory, memorySaver = sessionPreferences.memorySaver)
                }
                protection?.arm(sessionPreferences.cleanup, prepared.effectiveTerms, sessionPreferences.speechEngine.recipeId) { ref ->
                    host.postToMain {
                        if (!destroyed.get() && take.takeId == takeId && take.arbiter.isOpen &&
                            (state.get() == SessionState.STARTING || state.get() == SessionState.RECORDING)) capture.attachRecovery(ref)
                    }
                }
                feedbackPreferencesReady = true
                if (sessionPreferences.recordingSoundsEnabled) runCatching { host.prepareRecordingSound(takeId, sessionPreferences.recordingSoundPairing, sessionPreferences.recordingSoundVolume) {
                    if (take.takeId == takeId && !destroyed.get() && state.get() == SessionState.RECORDING) soundCue.prepared()
                } }
                outcome.bindRequested(sinceAccepted())
                bindPipelineServices()
            }
        }
    }

    /** The starting take's two preparation jobs (#290 review), cancelled by a cancel of that take; empty otherwise. */
    @Volatile private var preparationJobs: List<Job> = emptyList()

    /** The steps before the bind (#281), from this owner's own collaborators. */
    private val preparer = TakeStartPreparer(
        preferences, answerBoundMs, preparationBoundMs, compileMatcher, loadPolicy, lastReadPolicy, host::elapsedRealtimeMs, scope, log,
    )

    /**
     * The policy this take runs on (#278). A store that cannot be read is never the user's Off: the take
     * runs on the last policy this process read, or, with none, on the shipped default with polish lost, so
     * it publishes the deterministic text with the polish notice. Either way the controller raises one defect.
     */
    private fun takePolicy(read: PolicyRead): PolishPolicy = when (read) {
        is PolicyRead.Fresh -> read.policy
        is PolicyRead.Failed -> {
            val lastRead = read.lastRead
            take.log.warn(if (lastRead != null) "Polish policy unreadable; this take runs on the last read policy" else "Polish policy unreadable and never read; this take publishes the deterministic text")
            polish?.policyReadFailed(usedLastRead = lastRead != null)
            lastRead ?: ProviderConfigurationRepository.DECLARED_DEFAULT_POLICY
        }
    }

    private fun bindPipelineServices() {
        val outcome = pipeline.bind(this, sessionPreferences.speechEngine, memorySaver = sessionPreferences.memorySaver)
        when (outcome.result) {
            PipelineController.BindResult.BOUND -> {
                // #37: only after the take's own speech bind succeeded, so the hold never creates `:asr` itself.
                host.speechModelTakeStarted(take.takeId)
                if (!outcome.polishBound) {
                    // Polish is a limb (#234): the take records and transcribes, and publishes the deterministic
                    // text with the polish notice. The refusal is a defect, so it gets fixed rather than counted.
                    take.log.warn("Polish service did not bind; this take publishes the deterministic text")
                    polish?.bindRefused()
                }
            }
            PipelineController.BindResult.DEFERRED -> Unit
            PipelineController.BindResult.AUDIO_BIND_FAILED -> {
                pipeline.stopAudioService()
                showError(TerminalReason.AUDIO_BIND_FAILED)
            }
            PipelineController.BindResult.ASR_BIND_FAILED -> handleServiceFailure(TerminalReason.ASR_BIND_FAILED)
        }
    }

    /**
     * Every defect the owner raises goes through here (#252): a sink that throws is logged and never stops the
     * publication or delivery that follows the report.
     */
    private fun reportDefect(defect: AppDefect, data: Map<String, Any?>) {
        try {
            defectSink(defect, data)
        } catch (error: Exception) {
            log.warn("Defect ${defect.semanticId} not reported: ${error.javaClass.simpleName}")
        }
    }

    /** Not destroyed and still live: the polish warm-up is still worth sending (#236). */
    private fun polishStillWanted(): Boolean {
        val seen = state.get()
        return !destroyed.get() &&
            (seen == SessionState.STARTING || seen == SessionState.RECORDING || seen == SessionState.PROCESSING)
    }

    override fun onCaptureConnected() {
        log.log("Audio capture connected")
        tryStartRecording()
    }

    override fun onCaptureDisconnected() {
        log.warn("Audio capture disconnected")
        // STARTING/RECORDING: capture died before stopping. PROCESSING before Ended or CANCELLING
        // with a pending cancel: `:audio` is gone and will never emit `onEnded`, so settle now
        // instead of waiting for the silence bound. Once `Ended` arrived, ASR/polish continue.
        val seen = state.get()
        if (seen == SessionState.RECORDING || seen == SessionState.STARTING) {
            handleServiceFailure(TerminalReason.AUDIO_PROCESS_DIED)
            return
        }
        when (seen) {
            SessionState.PROCESSING -> failPendingProcessingClose()
            SessionState.CANCELLING -> failPendingCancelClose()
            SessionState.STARTING, SessionState.RECORDING,
            SessionState.IDLE, SessionState.FINISHING, SessionState.ERROR,
            -> Unit
        }
    }

    override fun onSpeechConnected() {
        log.log("Speech service connected")
        sendSpeechRequest?.invoke()
    }

    override fun onSpeechBindSucceeded() {
        val seen = state.get()
        if (destroyed.get() || take.arbiter.committed != null) return
        if (seen == SessionState.STARTING || seen == SessionState.RECORDING || seen == SessionState.PROCESSING) {
            host.speechModelTakeStarted(take.takeId)
        }
    }

    override fun onSpeechBindFailed() {
        if (destroyed.get() || take.arbiter.committed != null) return
        when (state.get()) {
            SessionState.STARTING, SessionState.RECORDING -> handleServiceFailure(TerminalReason.ASR_BIND_FAILED)
            SessionState.PROCESSING -> {
                closeSpeechWait()
                if (take.arbiter.commitNow(TerminalReason.ASR_BIND_FAILED)) {
                    take.history.markStatus(TranscriptEntity.STATUS_ASR_ERROR, insertionResult = "asr_error")
                    endAsFailure(TerminalReason.ASR_BIND_FAILED)
                }
            }
            SessionState.CANCELLING, SessionState.FINISHING, SessionState.ERROR, SessionState.IDLE -> Unit
        }
    }

    override fun onSpeechDisconnected() {
        log.warn("Speech service disconnected")
        onSpeechLost()
    }

    override fun onSpeechBindingDied() {
        log.warn("Speech service binding died permanently")
        when (state.get()) {
            SessionState.STARTING, SessionState.RECORDING -> {
                // Never abort live capture or delete encrypted recovery audio when idle :asr dies (#709 AUDIO-P0-2).
                speechNeedsRebind = true
                take.log.warn("Speech binding died while ${state.get()}; deferring rebind until stop")
            }
            SessionState.PROCESSING -> when (speechWait.bindingDied()) {
                SpeechWait.Loss.WAITING -> {
                    // Died during STOP_GRACE_MS before wait.arm(); continueAfterEnding will rebind.
                    speechNeedsRebind = true
                    take.log.warn("Speech binding died before request armed; will rebind for transcription")
                }
                SpeechWait.Loss.RETRYING -> {
                    take.log.warn("Speech binding died during Attempt 1; rebinding speech service once")
                    if (!pipeline.rebindSpeech(sessionPreferences.speechEngine)) {
                        if (speechWait.rebindFailed() == SpeechWait.Loss.EXHAUSTED) failSpeechExhausted()
                    }
                }
                SpeechWait.Loss.EXHAUSTED -> failSpeechExhausted()
                SpeechWait.Loss.FINISHED -> log.log("Speech service binding died after transcript received; polish continues")
            }
            SessionState.IDLE, SessionState.CANCELLING, SessionState.FINISHING, SessionState.ERROR -> Unit
        }
    }

    private fun onSpeechLost(attempt: SpeechWait.Attempt? = null) {
        if (state.get() != SessionState.PROCESSING) return
        when (speechWait.disconnected(attempt)) {
            SpeechWait.Loss.WAITING -> Unit
            SpeechWait.Loss.RETRYING -> log.log("Speech request interrupted; waiting for one reconnect attempt")
            SpeechWait.Loss.EXHAUSTED -> failSpeechExhausted()
            SpeechWait.Loss.FINISHED -> {
                if (attempt != null) {
                    log.log("Late speech Binder loss ignored")
                } else {
                    // Speech already delivered its transcript; a healthy :polish process continues and keeps
                    // its own disconnect and watchdog fallbacks (#365).
                    log.log("Speech service disconnected after transcript received; polish continues")
                }
            }
        }
    }

    private fun failSpeechExhausted() {
        capturedAudio.delete(speechAudioPath)
        if (take.arbiter.commitNow(TerminalReason.ASR_PROCESS_DIED)) {
            take.history.markStatus(TranscriptEntity.STATUS_ASR_ERROR, insertionResult = "asr_error")
            endAsFailure(TerminalReason.ASR_PROCESS_DIED)
        }
    }

    override fun onPolishConnected() {
        // Memory saver (#621, #639): local polish loads when its turn comes, never at connect beside the speech model.
        polish?.connected(sessionPreferences.policy, warm = !sessionPreferences.deferLocalPolish)
    }

    override fun onPolishBindFailed() {
        val seen = state.get()
        if (seen != SessionState.STARTING && seen != SessionState.RECORDING && seen != SessionState.PROCESSING) return
        if (destroyed.get() || take.arbiter.committed != null) return
        take.log.warn("Polish service did not bind; this take publishes the deterministic text")
        polish?.bindRefused()
    }

    /**
     * Polish died (#234). It is a limb, so the take never ends for it; [TakePolishController.disconnected]
     * latches and reports the loss. A first report after the take is already ending (a teardown's own
     * callback) is ignored; a loss observed earlier stays recorded.
     */
    override fun onPolishDisconnected() {
        log.warn("Polish service disconnected")
        val seen = state.get()
        if (seen != SessionState.STARTING && seen != SessionState.RECORDING && seen != SessionState.PROCESSING) return
        // A take already destroyed or committed is past failing: a teardown's own callback reports nothing.
        if (destroyed.get() || take.arbiter.committed != null) return
        polish?.disconnected()
    }

    private fun tryStartRecording() {
        if (state.get() != SessionState.STARTING) return
        var captureStarted = false
        try {
            notices.beginTake()
            captureDeviceLabel = ""
            // The take is STARTING until the capture process publishes live: the lips spin, no pill, no
            // timer, nothing written. The frozen snapshot, never the live source: a settings emission after
            // the take's answer belongs to the next take (#193).
            val preferences = sessionPreferences
            captureCloseState = CaptureCloseState.AWAITING_REPORT
            captureStarted = capture.start(preferences)
            if (!captureStarted) captureCloseState = CaptureCloseState.SAFE
        } catch (error: Exception) {
            if (captureStarted) {
                capture.stop("stop after a failed start")
                pipeline.stopAudioService()
            }
            take.log.error("Failed to start recording", error)
            showError(TerminalReason.START_EXCEPTION)
        }
    }

    /**
     * Main thread. One fact from the capture side (#216), decided here: the controller reports, this owner
     * transitions. Exhaustive with no `else`, so a new kind of fact cannot fall through unhandled.
     */
    private fun onCaptureEvent(event: CaptureEvent) {
        when (event) {
            is CaptureEvent.Live -> publishLive(event.forced, event.routeKind, event.routeReason, event.liveAfterMs)
            is CaptureEvent.Earbuds -> take.outcome.earbuds(event.facts)
            is CaptureEvent.Tick -> onTakeTick(event.elapsedMs)
            is CaptureEvent.SilenceStatus -> publishSilenceNoticeIfNeeded(event.status)
            is CaptureEvent.Closed -> {
                captureCloseState = if (event.resourcesClosed) CaptureCloseState.SAFE else CaptureCloseState.UNSAFE
                take.log.log("Sound capture closure confirmed=${event.resourcesClosed}")
                soundCue.captureClosed(event.resourcesClosed)
            }
            is CaptureEvent.Ended -> onTakeEnded(event.ending)
            CaptureEvent.Silent -> onCaptureSilent()
            CaptureEvent.LiveDeadlinePassed -> onLiveDeadline()
            is CaptureEvent.StartFailed ->
                if (event.processDied) handleServiceFailure(TerminalReason.AUDIO_PROCESS_DIED) else showError(TerminalReason.START_EXCEPTION)
        }
    }

    /**
     * Main thread. The capture process published nothing for the silence bound: frozen, wedged or gone
     * without its ServiceConnection noticing. The hang becomes a reported ending (#115): a take still
     * waiting for sound or recording ends as unresponsive; a stop or a cancel still waiting for the file
     * ends as the close that never came; a take past its ending has its words already and only the
     * binding is released. The capture process is never called again: `announceError` stops the service
     * by intent and `finishSession` unbinds, and a frozen process cannot run either, so the next take
     * waits for the OS or the user to kill it.
     */
    private fun onCaptureSilent() {
        when (state.get()) {
            SessionState.STARTING -> failWhileStarting(TerminalReason.AUDIO_PROCESS_UNRESPONSIVE)
            SessionState.RECORDING -> handleServiceFailure(TerminalReason.AUDIO_PROCESS_UNRESPONSIVE)
            SessionState.PROCESSING -> failPendingProcessingClose()
            SessionState.CANCELLING -> failPendingCancelClose()
            SessionState.IDLE, SessionState.FINISHING, SessionState.ERROR -> Unit
        }
    }

    private fun failPendingProcessingClose() {
        if (!capture.endingArrived) {
            take.history.discard()
            showError(TerminalReason.CAPTURE_CLOSE_UNSAFE)
        }
    }

    private fun failPendingCancelClose() {
        pendingCancel?.let { cancel ->
            pendingCancel = null
            if (take.arbiter.commit(cancel, TerminalReason.CAPTURE_CLOSE_UNSAFE_ON_CANCEL)) {
                take.history.discard()
                endAsFailure(TerminalReason.CAPTURE_CLOSE_UNSAFE_ON_CANCEL)
            }
        }
    }

    /** Main thread. The STARTING bound passed with no live event. */
    private fun onLiveDeadline() {
        if (state.get() != SessionState.STARTING) return
        if (!failWhileStarting(TerminalReason.LIVE_WAIT_DEADLINE)) return
        take.log.error("The route never went live within ${CaptureSessionController.LIVE_WAIT_BOUND_MS} ms")
        capture.stop("stop at the live deadline")
    }

    /** Main thread. A heartbeat: the timer while RECORDING; liveness in every state. */
    private fun onTakeTick(elapsedMs: Long) {
        if (state.get() != SessionState.RECORDING) return
        lastTickMs = maxOf(lastTickMs, elapsedMs)
        val second = (elapsedMs / 1_000L).toInt().coerceAtLeast(0)
        if (second != lastElapsedSecond) {
            lastElapsedSecond = second
            surface.updateElapsed(second)
        }
        // Below the timer, and a limb: a failure here must not cost the take.
        runCatching { notices.sayDurationWarningIfDue(elapsedMs) }
    }

    /**
     * Main thread. The take is over on the capture side and the file is closed (#115). Delivered once
     * (the controller claims the first ending): the capture process publishes one ending per take, and a
     * start refused as busy publishes for the refused start, which this take (still STARTING) reads as its
     * own ending before live.
     */
    private fun onTakeEnded(ending: TakeEnding) {
        val outcome = take.outcome
        captureDeviceLabel = ending.effectiveInputDevice
        takePeakAmplitude = ending.takePeakAmplitude
        outcome.captureEnded(ending.takePeakAmplitude, ending.silenceStatus)
        when (state.get()) {
            SessionState.STARTING -> {
                // Ended before live: the earbud deadline, a start refused before capture began (no
                // reason and no file: the one start failure with its own sentence is "nothing can record
                // at all", macOS copy), or a capture that started and ended before the route went live.
                val reason = when {
                    ending.startFailure == AudioCaptureService.START_FAILURE_EARBUDS -> TerminalReason.CAPTURE_START_EARBUDS_REFUSED
                    ending.terminalReason == AudioCaptureService.TERMINAL_REASON_NONE && ending.audioFilePath == null ->
                        TakeNotices.startFailureReason(ending.startFailure)
                    else -> TerminalReason.CAPTURE_ENDED_BEFORE_LIVE
                }
                if (!failWhileStarting(reason)) return
                take.log.warn("Capture ended while waiting for the route to go live (failure=${ending.startFailure})")
            }
            SessionState.RECORDING -> {
                // The ending as a fact for the take's row, stamped here at the ONE place it is
                // classified; a stop the owner itself requested never reaches this branch and is
                // stamped `manual` at the stop (issue #176).
                outcome.captureTerminal(ending.terminalReason)
                // Exhaustive over CaptureEnding with no `else`, so a reason this build does not
                // know cannot fall through into an ordinary transcription.
                when (CaptureEnding.fromAidl(ending.terminalReason)) {
                    // StillRunning belongs HERE. Capture that stopped without publishing a
                    // reason has no successful ending to report, and the type says so:
                    // StillRunning.transcribes is false. Grouping it with the successes would
                    // send partial audio on as though it were a finished take.
                    CaptureEnding.Failure -> {
                        take.log.error("Audio capture ended without a successful reason")
                        take.history.discard()
                        showError(TerminalReason.CAPTURE_FAILED_MID_TAKE)
                    }

                    CaptureEnding.StillRunning -> {
                        take.log.error("Audio capture stopped without publishing a reason")
                        take.history.discard()
                        showError(TerminalReason.CAPTURE_STILL_RUNNING_AFTER_STOP)
                    }

                    // The words up to the cap are kept and transcribed. What the user needs
                    // to be told is why the recording ended without them asking, because a take
                    // that stops on its own with no sentence reads as a fault.
                    // Transcribe FIRST, then say why. The words are the thing that must
                    // survive; the sentence explaining the ending is a limb, and putting it
                    // ahead of the transition would let a failure in it cost the take.
                    CaptureEnding.MaxDuration -> {
                        if (enterProcessing()) {
                            continueAfterEnding(ending)
                            take.log.log("Take ended at the duration cap")
                            notices.say(SessionNotice.DURATION_REACHED)
                        }
                    }

                    CaptureEnding.Manual,
                    CaptureEnding.Silence -> if (enterProcessing()) continueAfterEnding(ending)
                }
            }
            SessionState.PROCESSING -> continueAfterEnding(ending)
            SessionState.CANCELLING -> pendingCancel?.let { cancel ->
                pendingCancel = null
                // A refused start (`publishStartRefused`) sends no-file `TERMINAL_REASON_NONE` without a prior
                // `Closed` event because no capture loop started; an explicit `Closed(false)` stays UNSAFE.
                if (captureCloseState == CaptureCloseState.AWAITING_REPORT &&
                    ending.terminalReason == AudioCaptureService.TERMINAL_REASON_NONE &&
                    ending.audioFilePath == null
                ) {
                    captureCloseState = CaptureCloseState.SAFE
                }
                commitCancelledTake(cancel, pendingCancelReason, ending.audioFilePath) {
                    capture.finishTakeOrStop()
                }
            }
            SessionState.IDLE, SessionState.FINISHING, SessionState.ERROR -> Unit
        }
    }

    /** The one STARTING→RECORDING publication: main thread, under [publishLock]. */
    private fun publishLive(forced: Boolean, routeKind: Int, routeReason: Int, liveAfterMs: Long) {
        check(host.onMainThread()) { "publishLive runs on the main thread" }
        synchronized(publishLock) {
            if (!state.compareAndSet(SessionState.STARTING, SessionState.RECORDING)) {
                capture.stop("stop a take that went live after its ending")
                return
            }
            capture.cancelLiveDeadline()
            val current = take
            current.outcome.live(routeKind, routeReason, liveAfterMs, { host.elapsedRealtimeMs() - current.acceptedAtMs }, forced)
            // The FIRST queued write of the take (#115), on the application's worker (`TakeHistory`). The id
            // comes back through the deferred; the still-live owner attaches it to its surface from MAIN (a
            // dead surface is never called from the queue).
            val draft = current.history.insertDraft(current.takeId, System.currentTimeMillis(), sessionPreferences.speechEngine.historyName)
            draft.invokeOnCompletion { cause ->
                if (cause != null) return@invokeOnCompletion
                val id = draft.getCompleted()
                // The row's identity goes out on the bridge so a reader judges THIS take's row, never a
                // row it guessed at by time or order (onboarding practice; Codex reviews 2 to 9).
                host.postToMain { if (!destroyed.get() && current.history.isCurrent(draft)) surface.attachTranscript(id) }
            }
            host.updateSurfacePhase(DictationSurfaceState.Phase.LISTENING)
            surface.show()
            recordingVibrate(HapticCue.SESSION_TRANSITION)
            soundCue.live(sessionPreferences.recordingSoundsEnabled, sessionPreferences.recordingSoundPairing)
            current.log.log("Recording started (live after $liveAfterMs ms, forced=$forced)")
            if (forced) notices.sayEarbudsSilent()
            // After show() stamped the take's serial, which the picture is judged against.
            capture.listenForPicture()
            if (stopAfterRecording) {
                // The bubble's hold was already released. Consumed here, at the one transition the
                // early release waits for, so a short hold keeps its words instead of losing them.
                stopAfterRecording = false
                current.log.log("Early release applied: stopping as soon as capture started")
                stopAndTranscribe()
            }
        }
    }

    /** The auto-stop line, for a take the user had auto-stop on for, while it records; the presenter decides the rest. */
    private fun publishSilenceNoticeIfNeeded(status: Int) {
        if (!sessionPreferences.autoStopOnSilence) return
        if (state.get() != SessionState.RECORDING) return
        notices.saySilenceUnavailableIfDue(status)
    }

    /**
     * RECORDING → PROCESSING, the user's stop. The capture process is told to stop; the transcription
     * continues in [continueAfterEnding] when it publishes the ending with the closed file (#115). If it
     * never does, the silence bound ends the take as the close that never came.
     */
    private fun stopAndTranscribe() {
        if (!enterProcessing()) return
        capture.stop("stop")
    }

    /** The one RECORDING → PROCESSING transition, under [publishLock] (Codex review 3, 2026-09-18). */
    private fun enterProcessing(): Boolean {
        // Under publishLock: live publishes RECORDING (pill, draft) under the same lock, so a stop that
        // follows its CAS cannot run ahead of its publication.
        synchronized(publishLock) {
            if (!state.compareAndSet(SessionState.RECORDING, SessionState.PROCESSING)) return false
            soundCue.ending()
            surface.showProcessing()
        }
        host.updateSurfacePhase(DictationSurfaceState.Phase.PROCESSING)
        host.updateProcessingNotification()
        recordingVibrate(HapticCue.SESSION_TRANSITION)
        take.log.log("Stopping recording and starting transcription")
        return true
    }

    /**
     * PROCESSING, with the capture process's ending in hand: the file is closed and every fact about the
     * take is on the event (#115). Runs on the owner's scope; nothing here asks the capture process.
     */
    private fun continueAfterEnding(ending: TakeEnding) {
        // The closed-file ending arrived: capture no longer needs the microphone foreground type.
        // A named platform refusal returns an explicit degraded outcome and still delivers this take.
        host.promoteToForeground(processing = true)
        // Queued behind the draft insert, on main (#356 review round 2): a cancel, disconnect or destroy also runs on
        // main, so its own History write always queues after this one. The id is resolved on the worker (#115).
        take.history.markStatus(TranscriptEntity.STATUS_PROCESSING)
        // Captured before the launch (#378 code review round 1): a late throw below is logged under THIS take, never
        // under whichever take `take` names by then.
        val current = take
        scope.launch {
            // Whether the speech wait was armed: after that, only the side that closes the wait may clean up (#356).
            var requested = false
            try {
                val audioFilePath = ending.audioFilePath
                // The duration is the audio's own length, read from the finished file NOW, before
                // transcription deletes it: the wall clock counted the wait for the earbuds.
                recordingDurationMs = capturedAudio.durationMs(audioFilePath)
                val takeId = current.takeId
                val outcome = current.outcome
                outcome.stopped(recordingDurationMs)
                capture.finishTakeOrStop()

                if (audioFilePath.isNullOrBlank()) {
                    failFromWorker(TerminalReason.AUDIO_FILE_MISSING)
                    return@launch
                }
                // Armed on main alongside any lazy speech rebind so `onSpeechBindingDied` (also on main) cannot
                // interleave between clearing `speechNeedsRebind` and `wait.arm` (#709 AUDIO-P0-2).
                val wait = speechWait
                val asrRequestedAtMs = withContext(mainDispatcher) {
                    if (destroyed.get() || state.get() != SessionState.PROCESSING) {
                        capturedAudio.delete(audioFilePath)
                        current.log.log("The take ended before its speech request; not sent")
                        return@withContext null
                    }
                    if (speechNeedsRebind) {
                        speechNeedsRebind = false
                        if (!pipeline.rebindSpeech(sessionPreferences.speechEngine)) {
                            wait.rebindFailed()
                            capturedAudio.delete(audioFilePath)
                            failFromWorker(TerminalReason.ASR_PROCESS_DIED)
                            return@withContext null
                        }
                    }
                    speechAudioPath = audioFilePath
                    if (!wait.arm(maxOf(recordingDurationMs, lastTickMs)) { onSpeechUnresponsive(current, audioFilePath) }) {
                        capturedAudio.delete(audioFilePath)
                        if (wait.isBindingDead) {
                            failFromWorker(TerminalReason.ASR_PROCESS_DIED)
                        } else {
                            current.log.log("The take ended before its speech request; not sent")
                        }
                        return@withContext null
                    }
                    requested = true
                    val startedAtMs = host.elapsedRealtimeMs()
                    current.log.mark("asr_request")
                    sendSpeechRequest = {
                        scope.launch request@{
                            // Read the volatile proxy under the same claim lock that disconnect closes.
                            // A worker cannot admit an old snapshot after the platform already cleared it.
                            val attempt = wait.claimAttempt { pipeline.speech } ?: return@request
                            val speechService = attempt.peer
                            try {
                                val submission = speechService.prepareFileForTake(audioFilePath, takeId, sessionPreferences.speechEngine, object : SpeechListener {
                                    /** The named-engine request never answers this; kept for the interface, and it names no engine. */
                                    override fun onResult(text: String?) = onEngineResult(text, SpeechRunFacts.NONE)

                                    override fun onEngineResult(text: String?, facts: SpeechRunFacts) {
                                        // An answer after the bound, a cancel or a destroy touches nothing (#356): not the file,
                                        // which whatever closed the wait already deleted, and not the take's facts.
                                        if (!wait.answer(attempt)) return lateSpeechAnswer()
                                        // Posted to main by the speech proxy (#253); the file delete runs on its own worker.
                                        capturedAudio.delete(audioFilePath)
                                        outcome.speechRan(facts)
                                        maybeNotifySpeechFallback(facts)
                                        outcome.asrResult(host.elapsedRealtimeMs() - startedAtMs, text?.length ?: 0)
                                        current.log.log("Transcription result received (chars=${text?.length ?: 0})")
                                        current.log.words("raw_arrived") { text.orEmpty() }
                                        current.log.mark("result_received")
                                        outcome.asrDone()
                                        // #37: an accepted transcript with words starts the "Unload model after" countdown.
                                        if (!text.isNullOrBlank()) host.speechModelUsed(current.takeId)
                                        // Memory saver (#621, #639): one heavy model at a time. Speech lets go before local
                                        // polish loads; off keeps both. The take's frozen answer, as at connect.
                                        if (!text.isNullOrBlank() && sessionPreferences.deferLocalPolish) {
                                            host.speechModelReleaseForLocalPolish(current.takeId)
                                            pipeline.releaseSpeech()
                                            polish?.warmAfterSpeechReleased(sessionPreferences.policy)
                                        }
                                        polishAndPublish(text.orEmpty())
                                    }

                                    /** The versioned request never answers this; a legacy sentence here is a service defect. */
                                    override fun onError(message: String?) {
                                        if (!wait.answer(attempt)) return lateSpeechAnswer()
                                        capturedAudio.delete(audioFilePath)
                                        current.log.error("Legacy onError on a versioned request")
                                        // The fact is written before the claim so the ending's row carries it; a claim
                                        // that loses leaves an unread fact, never a rewritten row (G1 D2).
                                        outcome.asrFailed(AsrFailureReason.UNKNOWN) { host.elapsedRealtimeMs() - startedAtMs }
                                        if (!current.arbiter.commitNow(TerminalReason.ASR_FAILED)) return
                                        current.history.markStatus(TranscriptEntity.STATUS_ASR_ERROR, insertionResult = "asr_error")
                                        endAsFailure(TerminalReason.ASR_FAILED)
                                    }

                                    override fun onFailure(reason: Int, detail: String?) = onEngineFailure(reason, detail, SpeechRunFacts.NONE)

                                    override fun onEngineFailure(reason: Int, detail: String?, facts: SpeechRunFacts) {
                                        if (!wait.answer(attempt)) return lateSpeechAnswer()
                                        capturedAudio.delete(audioFilePath)
                                        outcome.speechRan(facts)
                                        val failure = AsrFailureReason.fromCode(reason)
                                        outcome.asrFailed(failure) { host.elapsedRealtimeMs() - startedAtMs }
                                        // Claim FIRST: a cancel that already owns the take must not see its History row
                                        // rewritten or a failure toast over its acknowledgement (G1 D2).
                                        if (!current.arbiter.commitNow(TerminalReason.ASR_FAILED)) return
                                        current.history.markStatus(TranscriptEntity.STATUS_ASR_ERROR, insertionResult = "asr_error")
                                        // The detail is local diagnostics and stops here: never a toast, never the wire.
                                        current.log.error("ASR failed: ${failure.name} (code $reason) ${detail.orEmpty()}")
                                        endAsFailure(TerminalReason.ASR_FAILED)
                                    }
                                })
                                if (wait.attach(attempt, submission)) submission.submit()
                            } catch (error: Exception) {
                                if (error is android.os.DeadObjectException) {
                                    host.postToMain { onSpeechLost(attempt) }
                                } else if (wait.answer(attempt)) {
                                    capturedAudio.delete(audioFilePath)
                                    current.log.error("Transcription failed", error)
                                    failFromWorker(TerminalReason.ASR_CALLBACK_EXCEPTION)
                                } else {
                                    current.log.warn("Speech request threw after the take ended: ${error.javaClass.simpleName}")
                                }
                            }
                        }
                    }
                    if (pipeline.speech == null) current.log.log("Waiting for speech service connection")
                    sendSpeechRequest?.invoke()
                    startedAtMs
                }
                if (asrRequestedAtMs == null) return@launch
            } catch (cancelled: CancellationException) {
                if (!requested) capturedAudio.delete(ending.audioFilePath)
                throw cancelled
            } catch (error: Exception) {
                // A request that threw after its bound, a cancel or a destroy already ended the take: the side that
                // closed the wait owns the file and the row (#356 review round 1).
                if (requested && !speechWait.close()) {
                    current.log.warn("Speech request threw after the take ended: ${error.javaClass.simpleName}")
                    return@launch
                }
                pipeline.stopAudioService()
                capturedAudio.delete(ending.audioFilePath)
                current.log.error("Transcription failed", error)
                failFromWorker(TerminalReason.ASR_CALLBACK_EXCEPTION)
            }
        }
    }

    private fun maybeNotifySpeechFallback(facts: SpeechRunFacts) {
        if (facts.fallback == null) return
        val ran = SpeechEngine.ofModel(facts.modelId) ?: return
        val requested = sessionPreferences.speechEngine
        if (ran == requested) return
        val line = "Used ${ran.historyName} because ${requested.historyName} wasn't ready."
        if (host.onMainThread()) {
            if (!destroyed.get()) runCatching { host.toastFromApplication(line) }
        } else {
            host.postToMain {
                if (!destroyed.get()) runCatching { host.toastFromApplication(line) }
            }
        }
    }

    private fun polishAndPublish(rawText: String) {
        synchronized(polishSubmissionLock) { rawTranscript = rawText }
        if (rawText.isBlank()) {
            // Committed before the draft is discarded (G2 D2). The peak read at stop decides which of the
            // three empty endings this is; no reading stays unmeasured, never "silence".
            val peak = takePeakAmplitude
            val reason = SpeechEvidence.emptyTranscriptReason(peak)
            if (!take.arbiter.commitNow(reason)) return
            take.history.discard()
            insertion.releasePinnedTarget()
            if (peak?.isFinite() == true) TakeNotices.line(reason)?.let(notices::sayFailure)
            finishSession()
            return
        }
        val current = take
        val speechEngineName = (SpeechEngine.ofModel(current.facts.speechRun?.modelId) ?: sessionPreferences.speechEngine).historyName
        checkpointRawTranscript(
            writes = historyWrites,
            history = current.history,
            rawText = rawText,
            speechEngine = speechEngineName,
            durationMs = recordingDurationMs,
            captureDevice = captureDeviceLabel,
        )
        checkNotNull(polish).prepare(rawText, sessionPreferences)
    }

    private data class ApprovedLearnedUse(val use: LearnedUse, val deadline: Long, val route: LearnedUseRoute)

    /** The optional check gets one chance above the existing publication reservation. */
    private fun publishPrepared(prepared: PreparedText) {
        val (inventory, routeDeferred) = synchronized(warmupLock) { learnedInventory to learnedUseRouteDeferred }
        val check = checkLearnedUse
        // D11: later use runs only on confident English; the fallback carries no resolved language, so it abstains.
        val english = prepared.languageCode?.substringBefore('-')?.lowercase(Locale.ROOT) == "en"
        // A take where a snippet fired carries snippet text the user never dictated: no learned use on it.
        val snippetFired = prepared.snippetWordSpacing != null
        if (inventory == null || !inventory.isCompleted || check == null || routeDeferred == null || !english || snippetFired) {
            publishPreparedText(prepared)
            return
        }
        val deadline = host.elapsedRealtimeMs() + DICTIONARY_USE_BUDGET_MS
        if (host.autoPasteAvailability() != AutoPasteAvailability.LIVE) {
            publishPreparedText(prepared)
            return
        }
        val current = take
        scope.launch(mainDispatcher, start = CoroutineStart.UNDISPATCHED) {
            val decision = scope.async {
                try {
                    val route = routeDeferred.await() ?: return@async null
                    val proposal = inventory.takeUnless { it.isCancelled }?.await()?.propose(prepared.text)
                        ?: return@async null
                    val canSend = {
                        !destroyed.get() && current === take && current.arbiter.isOpen && dictionaryReady() &&
                            DictionaryVocabularyRevision.readable() == proposal.revision &&
                            host.autoPasteAvailability() == AutoPasteAvailability.LIVE && host.elapsedRealtimeMs() < deadline
                    }
                    proposal.takeIf { canSend() && check(it, prepared.text, deadline, canSend, route) == true }?.let { it to route }
                } catch (cancelled: CancellationException) {
                    // Only this coroutine's own cancellation propagates; a checker-side one is an abstention.
                    if (!isActive) throw cancelled
                    null
                } catch (_: Exception) {
                    null
                }
            }
            val approved = try {
                withTimeoutOrNull(deadline - host.elapsedRealtimeMs()) { decision.await() }
            } catch (cancelled: CancellationException) {
                // The take's own cancellation still propagates; a cancelled check publishes the prepared text.
                if (!isActive) throw cancelled
                null
            } finally {
                decision.cancel()
            }
            if (!destroyed.get() && current === take && current.arbiter.isOpen) {
                publishPreparedText(prepared, approved?.let { (use, route) -> ApprovedLearnedUse(use, deadline, route) })
            }
        }
    }

    private fun publishPreparedText(prepared: PreparedText, application: ApprovedLearnedUse? = null) = when (prepared) {
        is PreparedText.Polished ->
            publishResult(prepared.text, prepared.engine, prepared.latencyMs, prepared.reason, prepared.statusCode, prepared.context, prepared.processing, prepared.requestId, prepared.diagnostics, prepared.waitMs, prepared.snippetWordSpacing, application, prepared.casual)
        is PreparedText.Fallback ->
            publishResult(prepared.text, PolishEngineLabels.DETERMINISTIC, 0, prepared.reason, 0, prepared.context, polishWaitMs = prepared.waitMs, snippetWordSpacing = prepared.snippetWordSpacing, application = application, casual = prepared.casual)
    }

    /**
     * The one place a polish outcome becomes a History row and, when it did not do its job, a sentence
     * (#77). Two routes reach it through [publishPrepared], an answer and a fallback; the facts are derived once
     * here. The History write is enqueued WITH the reservation (#115); the notice is posted before the
     * owner's continuation (the commit, the handoff) starts, so it precedes the delivery line when both
     * fire. The row and the delivery are [SessionFinalizer]'s; the reservation and the commits are this
     * owner's (#216).
     */
    private fun publishResult(
        text: String,
        engine: String,
        latencyMs: Long,
        reason: PolishReason,
        statusCode: Int,
        polishContext: PolishContext,
        processing: com.envi.wispr.processing.ProcessingUsage? = null,
        requestId: Long = 0,
        diagnostics: com.envi.wispr.polish.LocalPolishDiagnostics? = null,
        polishWaitMs: Long? = null,
        snippetWordSpacing: Boolean? = null,
        application: ApprovedLearnedUse? = null,
        casual: CasualDelivery? = null,
    ) {
        // The polish facts, written before the reservation so an ending committed by anyone after this
        // point carries them; the reason arrives once per take through the ledger, so the defect it may
        // name is raised once here, whoever ends up owning the take (issue #176, plan §3.6).
        val current = take
        val takeId = current.takeId
        current.outcome.polishDone(
            reason, latencyMs, statusCode, polishContext.encode(), diagnostics, polishWaitMs,
            if (polishContext == PolishContext.Local) com.envi.wispr.device.DeviceTier.current else null,
        )
        // The immutable payload FIRST, so the reservation and its write can be one operation below.
        fun payloadFor(selectedText: String) = Publication(
            finalText = selectedText.ifBlank { rawTranscript },
            engine = if (text.isBlank() && rawTranscript.isNotBlank()) PolishEngineLabels.RAW_FALLBACK else engine,
            originalText = rawTranscript,
            snippetWordSpacing = snippetWordSpacing,
            casual = casual,
            latencyMs = latencyMs,
            durationMs = recordingDurationMs,
            captureDevice = captureDeviceLabel,
            polishFacts = PolishPublicationFacts.from(reason, statusCode, polishContext),
            // Accepted to live as the owner saw it, not the capture route's own live-after (0 on the phone's microphone).
            liveAfterMs = current.facts.liveReceivedMs,
            asrMs = current.facts.asrMs,
            acceptedAtMs = current.acceptedAtMs,
            speechEngine = (SpeechEngine.ofModel(current.facts.speechRun?.modelId) ?: sessionPreferences.speechEngine).historyName,
        )
        // RESERVE, then commit and deliver without waiting for the History save (#277): a cancel that already
        // owns the take, or a second final callback, loses the reservation and does nothing. Under publishLock,
        // and the write is ENQUEUED in the same operation (#115): destroy takes the same lock before enqueueing
        // `interrupted`, so a reserved finalization is always queued ahead of it and `interrupted` is the last
        // word on the row.
        val saved = SaveSlot()
        val reserve = { revision: Long? ->
            synchronized(publishLock) {
                val reserved = current.arbiter.reserve(Claimants.PUBLICATION) ?: return@synchronized null
                val applied = application?.takeIf {
                    it.use.revision == revision && host.autoPasteAvailability() == AutoPasteAvailability.LIVE &&
                        host.elapsedRealtimeMs() < it.deadline && learnedUseAuthorized(it.route)
                }
                val payload = payloadFor(applied?.use?.text ?: text)
                if (payload.finalText.isNotBlank()) {
                    finalizer.enqueueSave(current.history, payload, saved, takeId)
                    current.protection?.observeWords(saved, current.history.rescue)
                }
                reserved to payload
            }
        }
        val reservation = if (application == null) reserve(null) else DictionaryVocabularyRevision.withCurrent(reserve)
        if (reservation == null) {
            current.log.warn("Ignoring a final transcript that arrived after the take was claimed")
            return
        }
        val (publication, payload) = reservation
        val finalText = payload.finalText
        current.log.log("Polish result received (${payload.engine}, ${latencyMs}ms, chars=${finalText.length})")
        current.log.words("final") { finalText }
        if (finalText.isBlank()) {
            if (current.arbiter.commit(publication, TerminalReason.FINAL_TEXT_EMPTY)) finishSession()
            return
        }
        notices.sayPolishFailureIfAny(payload.polishFacts)

        scope.launch {
            var deliveryTransferred = false
            try {
                // The words never wait on History (#277): insertion is the heart, History a limb. The save's answer is
                // recorded if it is already in, else `pending`; the committed facts are never changed afterwards, and
                // a slow or failed save is reported by the application's [HistorySaveObserver] alone (#304).
                current.outcome.historySaved(
                    when (saved.answeredNow()?.outcome) {
                        is SaveOutcome.Saved -> true
                        is SaveOutcome.Failed -> false
                        null -> null
                    },
                )
                // COMMIT BEFORE the insertion handoff: completed means the text finalised, never that insertion
                // succeeded. A revoked reservation (the owner was destroyed) stops here: no handoff, no announcement,
                // no terminal; the teardown's own History write is the last word on that row (G2 D2).
                if (!current.arbiter.commit(publication, TerminalReason.COMPLETED)) {
                    current.log.warn("Publication revoked before the handoff; not inserting")
                    return@launch
                }
                runCatching {
                    recordProcessing(com.envi.wispr.processing.ProcessingObservation(
                        takeId, requestId, System.currentTimeMillis(), polishContext.encode(), reason,
                        sessionPreferences.speechProcessing, processing, current.acceptedAtMs,
                        localPreference = (sessionPreferences.policy as? PolishPolicy.LocalS1)?.processing,
                    ))
                }.onFailure { current.log.warn("Processing result could not be saved: ${it.javaClass.simpleName}") }
                // The words are on this phone before they are handed anywhere (#288), bounded so a slow disk never holds them.
                finalizer.awaitRescue(current.history)
                // #563: register eligible external takes BEFORE deliver() so settlement completes only on COMMITTED/PASTED.
                if (isSettlementTargetAtDelivery(current.targetPin, targetFieldId, insertion.latePin())) {
                    runCatching { host.registerSettlementCandidate(takeId) }
                }
                finalizer.deliver(takeId, current.targetPin, payload, current.history, sessionPreferences.clipboard)
                deliveryTransferred = true
                current.log.log(current.log.pipelineSummary())
                finishSession()
            } finally {
                // #560, #563: Service teardown during awaitRescue() after commit(COMPLETED) never hands off to deliver().
                if (!deliveryTransferred && current.arbiter.committed == TerminalReason.COMPLETED) {
                    runCatching { host.onTakeDeliveryTerminal(takeId, TakeDeliveryObserver.RESULT_NOT_DELIVERED) }
                }
            }
        }
    }

    private fun cancelRecording() {
        val cancel = synchronized(publishLock) {
            if (!state.compareAndSet(SessionState.RECORDING, SessionState.CANCELLING)) return
            surface.showProcessing()
            take.arbiter.reserve(Claimants.CANCEL)
        } ?: return
        take.outcome.cancelledWhileRecording(host.elapsedRealtimeMs() - take.acceptedAtMs)
        cancelCaptureAndFinish(cancel, TerminalReason.CANCELLED_RECORDING)
    }

    /**
     * Shared by a cancel during RECORDING and during STARTING: since the live gate, capture is already
     * running while the lips spin, so a cancelled start stops it, discards the file and still hands the
     * service its `finishTake` (a cancelled take leaves the earbuds warm like a finished one).
     */
    private fun cancelCaptureAndFinish(cancel: TakeArbiter.Token, cancelled: TerminalReason) {
        take.protection?.cancel()
        soundCue.ending()
        surface.showProcessing()
        insertion.releasePinnedTarget()
        // A cancel before the capture process was even bound has nothing to stop: the quiet finish the
        // old cancelStarting always took. Committed BEFORE the draft goes (G2 D2).
        if (!capture.isBound) {
            commitCancelledTake(cancel, cancelled, audioFilePath = null)
            return
        }
        // Otherwise the capture process is told to stop and the cancel is committed when it publishes the
        // ending with the closed file (`onTakeEnded`, #115); a close that never comes is ended by the
        // silence bound as CAPTURE_CLOSE_UNSAFE_ON_CANCEL, a failure and not a cancel, as before.
        if (capture.endingArrived) {
            // The ending already arrived (a take that ended on its own as the cancel landed): commit now.
            commitCancelledTake(cancel, cancelled, audioFilePath = null) {
                capture.finishTakeOrStop()
            }
            return
        }
        pendingCancelReason = cancelled
        pendingCancel = cancel
        capture.stop("stop for a cancel")
    }

    /**
     * Cancel while the words are being transcribed or polished (#75). Claims publication first: if the
     * text is already on its way the cancel is too late and does nothing. Otherwise it takes the submission
     * lock so it either precedes the ledger open (no request is sent) or follows it (the open id is closed
     * and cancelled on the engine, and the submitter re-sends that cancel once the engine has registered).
     */
    private fun cancelProcessing() {
        var closed: Long? = null
        val cancel = synchronized(polishSubmissionLock) {
            // The reservation IS the publication check: a publication already holding the ending makes
            // this cancel too late, exactly as the old flag did, and a cancel that wins keeps a later
            // callback from ever publishing (G2 D2).
            if (state.get() != SessionState.PROCESSING) return
            val reserved = take.arbiter.reserve(Claimants.CANCEL) ?: return
            state.set(SessionState.CANCELLING)
            take.log.log("Cancelled while processing; open polish request: ${polish?.openRequest == true}")
            closed = polish?.closeOpen()
            reserved
        }
        // The engine hears the cancel after the lock is released (#237).
        closed?.let { requestId -> polish?.sendCancel(requestId) }
        take.protection?.cancel()
        surface.showProcessing()
        insertion.releasePinnedTarget()
        if (capture.isBound && !capture.endingArrived) {
            pendingCancelReason = TerminalReason.CANCELLED_PROCESSING
            pendingCancel = cancel
            return
        }
        commitCancelledTake(cancel, TerminalReason.CANCELLED_PROCESSING, audioFilePath = null)
    }

    /** Main thread: verifies capture closure, deletes any ending PCM, commits once, and acknowledges. */
    private fun commitCancelledTake(
        cancel: TakeArbiter.Token,
        cancelled: TerminalReason,
        audioFilePath: String?,
        afterCommit: () -> Unit = {},
    ) {
        if (captureCloseState != CaptureCloseState.SAFE) {
            if (!take.arbiter.commit(cancel, TerminalReason.CAPTURE_CLOSE_UNSAFE_ON_CANCEL)) return
            take.history.discard()
            capturedAudio.delete(audioFilePath)
            endAsFailure(TerminalReason.CAPTURE_CLOSE_UNSAFE_ON_CANCEL)
            return
        }
        if (!take.arbiter.commit(cancel, cancelled)) return
        if (take.protection?.potentiallyProtected != true) {
            recordingVibrate(HapticCue.SESSION_CANCELED)
        }
        take.history.discard()
        capturedAudio.delete(audioFilePath)
        afterCommit()
        finishSession()
    }

    private fun cancelStarting() {
        val cancel = synchronized(publishLock) {
            if (!state.compareAndSet(SessionState.STARTING, SessionState.CANCELLING)) return
            // The take's preparation stops with it (#290 review): nothing it would answer is read any more.
            preparationLaunchJob?.cancel()
            preparationLaunchJob = null
            preparationJobs.forEach { it.cancel() }
            surface.showProcessing()
            take.arbiter.reserve(Claimants.CANCEL)
        } ?: return
        cancelCaptureAndFinish(cancel, TerminalReason.CANCELLED_STARTING)
    }

    /**
     * Ends the take as the failure [reason] when nothing else has claimed it: the arbiter is the guard,
     * so a failure observed after a cancel or a publication owns the take does nothing at all (the
     * old `ERROR` check let it announce over them). The sentence is [TakeNotices]'s, never the caller's.
     */
    private fun showError(reason: TerminalReason) {
        if (!take.arbiter.commitNow(reason)) {
            take.log.log("Ignoring $reason: the take already has an ending")
            return
        }
        endAsFailure(reason)
    }

    /** Teardown for a failure ALREADY committed by the caller; [TakeNotices] supplies the sentence. */
    private fun endAsFailure(reason: TerminalReason) {
        endAsFailure(reason, TakeNotices.line(reason))
    }

    private fun endAsFailure(reason: TerminalReason, line: String?) {
        state.set(SessionState.ERROR)
        take.log.warn("Take ended: $reason")
        announceError(line)
    }

    /**
     * The live waiter's failure: claims ERROR only while the take is still STARTING, under the lock, so
     * a cancel that already owns the take is not overwritten with a failure toast (Codex review 3).
     * Returns false when something else owns the take; the waiter then does nothing.
     */
    private fun failWhileStarting(reason: TerminalReason): Boolean {
        synchronized(publishLock) {
            if (!state.compareAndSet(SessionState.STARTING, SessionState.ERROR)) return false
            // The CAS above and this commit move together under the one lock, so they cannot disagree:
            // a cancel that owns the take already moved the state, and a destruction already committed.
            if (!take.arbiter.commitNow(reason)) return false
        }
        take.log.warn("Take ended while starting: $reason")
        if (reason == TerminalReason.CAPTURE_START_EARBUDS_REFUSED) {
            val refusal = EarbudRefusalNotice.from(take.facts.earbuds, sessionPreferences.inputDevicePick)
            announceError(refusal.toastLine, earbudRefusal = refusal)
        } else {
            announceError(TakeNotices.line(reason))
        }
        return true
    }

    /** Tears the take down as a failure; says [line] when there is one. Teardown never depends on copy. */
    private fun announceError(line: String?, earbudRefusal: EarbudRefusalNotice? = null) {
        polish?.cancelOpen()
        surface.showProcessing()
        insertion.releasePinnedTarget()
        if (take.protection?.potentiallyProtected != true) host.updateSurfacePhase(DictationSurfaceState.Phase.IDLE)
        host.vibrate(HapticCue.FAILURE)
        if (take.protection?.potentiallyProtected == true) {
            endingFailureLine = line
            endingEarbudRefusal = earbudRefusal
        } else {
            deliverFailureNotice(take.takeId, line, earbudRefusal)
        }
        pipeline.stopAudioService()
        finishSession()
    }

    private fun deliverFailureNotice(takeId: String, line: String?, earbudRefusal: EarbudRefusalNotice?) {
        if (earbudRefusal != null) notices.sayEarbudRefusal(takeId, earbudRefusal)
        else if (line != null) notices.sayFailure(line)
    }

    private fun handleServiceFailure(reason: TerminalReason) {
        if (state.get() == SessionState.RECORDING) take.history.discard()
        showError(reason)
    }

    /**
     * Main thread. The speech request outlived its bound (#356): the speech process is alive and not answering. The
     * file goes whoever owns the ending, since the wait that would have consumed it is over.
     */
    private fun onSpeechUnresponsive(current: TakeContext, audioFilePath: String) {
        capturedAudio.delete(audioFilePath)
        current.log.error("Speech service did not answer within its bound; ending the take")
        if (!current.arbiter.commitNow(TerminalReason.ASR_PROCESS_UNRESPONSIVE)) return
        current.history.markStatus(TranscriptEntity.STATUS_ASR_ERROR, insertionResult = "asr_error")
        endAsFailure(TerminalReason.ASR_PROCESS_UNRESPONSIVE)
    }

    /**
     * A failure found on the owner's worker (#356 review round 2). The worker can run after a cancel, disconnect or
     * destroy ended the take on main, so the claim comes BEFORE the History write: a take that already has an
     * ending keeps its row, as every speech callback and main-thread ending already does.
     */
    private fun failFromWorker(reason: TerminalReason) {
        if (!take.arbiter.commitNow(reason)) {
            take.log.log("Ignoring $reason: the take already has an ending")
            return
        }
        take.history.markStatus(TranscriptEntity.STATUS_ASR_ERROR, insertionResult = "asr_error")
        endAsFailure(reason)
    }

    private fun lateSpeechAnswer() {
        log.warn("Speech answer arrived after the request was closed; ignored")
    }

    /** Ends an open speech wait for anything but its answer; the file the request would have consumed goes with it. */
    private fun closeSpeechWait() {
        sendSpeechRequest = null
        if (speechWait.close()) capturedAudio.delete(speechAudioPath)
    }

    private fun resetLearnedWarmupForTake() {
        val toClose = synchronized(warmupLock) {
            warmupClosed = false
            learnedWarmupJob?.cancel()
            learnedWarmupJob = null
            learnedUseRouteDeferred?.cancel()
            learnedUseRouteDeferred = null
            learnedWarmup.also { learnedWarmup = null }
        }
        runCatching { toClose?.close() }
    }

    private fun launchLearnedWarmup(
        takeId: String,
        inventory: Deferred<LearnedUseInventory?>,
        memorySaver: Boolean,
    ) {
        val choose = chooseLearnedUse ?: return
        val routeDeferred = scope.async(Dispatchers.IO) {
            try {
                choose.invoke()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
        val cancelDeferred = synchronized(warmupLock) {
            if (warmupClosed || destroyed.get() || take.takeId != takeId) true
            else {
                learnedUseRouteDeferred = routeDeferred
                false
            }
        }
        if (cancelDeferred) {
            routeDeferred.cancel()
            return
        }
        val prewarm = if (memorySaver) null else prewarmLearnedUse
        if (prewarm == null) return
        val job = scope.launch(Dispatchers.IO) {
            try {
                val route = routeDeferred.await() ?: return@launch
                val loaded = inventory.await() ?: return@launch
                if (!loaded.pairs.any { it.heard != null && it.replacement != null }) return@launch
                withContext(mainDispatcher) {
                    val live = synchronized(warmupLock) {
                        val liveState = state.get()
                        !warmupClosed &&
                            !destroyed.get() &&
                            take.takeId == takeId &&
                            take.arbiter.isOpen &&
                            (liveState == SessionState.STARTING || liveState == SessionState.RECORDING || liveState == SessionState.PROCESSING) &&
                            learnedInventory === inventory &&
                            learnedUseRouteDeferred === routeDeferred
                    }
                    if (!live) return@withContext
                    val handle = runCatching { prewarm.invoke(route) }.getOrNull() ?: return@withContext
                    val shouldClose = synchronized(warmupLock) {
                        if (warmupClosed || destroyed.get() || take.takeId != takeId || !take.arbiter.isOpen) {
                            true
                        } else {
                            learnedWarmup = handle
                            false
                        }
                    }
                    if (shouldClose) runCatching { handle.close() }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Warmup is a limb; never fail the take.
            }
        }
        val cancelJob = synchronized(warmupLock) {
            if (warmupClosed || destroyed.get() || take.takeId != takeId) true
            else {
                learnedWarmupJob = job
                false
            }
        }
        if (cancelJob) job.cancel()
    }

    /** Thread-safe teardown: marks warmup closed immediately so any in-flight prewarm closes its handle, and closes on main. */
    private fun closeLearnedWarmup() {
        val toClose = synchronized(warmupLock) {
            warmupClosed = true
            learnedWarmupJob?.cancel()
            learnedWarmupJob = null
            learnedUseRouteDeferred?.cancel()
            learnedUseRouteDeferred = null
            learnedInventory = null
            learnedWarmup.also { learnedWarmup = null }
        }
        if (toClose != null) {
            if (host.onMainThread()) runCatching { toClose.close() }
            else host.postToMain { runCatching { toClose.close() } }
        }
    }

    private fun finishSession() {
        closeSpeechWait()
        if (state.getAndSet(SessionState.FINISHING) == SessionState.FINISHING) return
        preparationLaunchJob?.cancel()
        preparationLaunchJob = null
        preparationJobs.forEach { it.cancel() }
        closeLearnedWarmup()
        polish?.cancelOpen()
        surface.showProcessing()
        if (take.protection?.potentiallyProtected != true || take.arbiter.committed == TerminalReason.COMPLETED) {
            host.updateSurfacePhase(DictationSurfaceState.Phase.IDLE)
        }
        // Ordinary delivery never waits here. A protected wordless ending observes its application-owned
        // disposition for the existing bounded save window; timing out cannot cancel that write.
        scope.launch {
            val current = take
            val protection = current.protection
            val needsConfirmation = protection?.potentiallyProtected == true && current.arbiter.committed != TerminalReason.COMPLETED
            val confirmed = if (needsConfirmation) withTimeoutOrNull(HistorySaveObserver.HISTORY_SAVE_BOUND_MS) {
                protection?.awaitConfirmedEnding()
            } == true else true
            host.postToMain {
                if (destroyed.get() || take !== current) return@postToMain
                if (needsConfirmation) {
                    when {
                        captureCloseState != CaptureCloseState.SAFE ||
                            current.arbiter.committed == TerminalReason.CAPTURE_CLOSE_UNSAFE_ON_CANCEL ->
                            deliverFailureNotice(
                                take.takeId,
                                endingFailureLine ?: requireNotNull(TakeNotices.line(TerminalReason.CAPTURE_CLOSE_UNSAFE_ON_CANCEL)),
                                endingEarbudRefusal,
                            )
                        !confirmed -> notices.sayFailure(TakeNotices.DISCARD_UNCONFIRMED)
                        protection?.cancelRequested == true -> recordingVibrate(HapticCue.SESSION_CANCELED)
                        else -> deliverFailureNotice(take.takeId, endingFailureLine, endingEarbudRefusal)
                    }
                }
                host.updateSurfacePhase(DictationSurfaceState.Phase.IDLE)
                soundCue.abandon()
                runCatching { host.finishRecordingFeedback(take.takeId) }
                polish?.cancelOpen()
                // Both subscriptions go with the binding; nothing is called on the capture process here,
                // which may be the unresponsive process this take just ended over (#115).
                capture.disarm()
                host.speechModelTakeEnded(take.takeId)
                pipeline.unbind()
                // The take's engine work and bindings have ended: a waiting model swap may now run (#108).
                releaseSwapPermit()
                // IDLE is published at the last moment this instance can still refuse a start: the
                // next command creates a fresh instance whose state begins IDLE.
                admittedRequest = null
                stopAfterRecording = false
                surface.hide()
                requestStopSelf()
            }
        }
    }

    /** Android refused the initial foreground start; no take has been admitted. */
    fun refuseForegroundStart() {
        // This service is ending; never reopen admission on its one-take owner.
        state.set(SessionState.ERROR)
        log.warn("Initial recording foreground start refused")
        runCatching { notices.sayFailure(requireNotNull(TakeNotices.line(TerminalReason.START_EXCEPTION))) }
        requestStopSelf()
    }

    /**
     * Android 15+ (`Service.onTimeout`) signalled that a foreground service type reached its time limit.
     * The Service has already marked itself timed out and demoted out of foreground synchronously so the
     * OS will not raise `ForegroundServiceDidNotStopInTimeException`. Preserves active words while
     * letting non-word-bearing states stop promptly.
     */
    fun onForegroundTimeout(fgsType: Int) {
        when (state.get()) {
            SessionState.RECORDING -> {
                take.log.warn("Foreground service timed out (fgsType=$fgsType); stopping recording to preserve words")
                stopAndTranscribe()
            }
            SessionState.PROCESSING -> {
                take.log.warn("Foreground service timed out (fgsType=$fgsType); continuing active take in background")
            }
            SessionState.CANCELLING, SessionState.FINISHING -> {
                log.warn("Foreground service timed out (fgsType=$fgsType) during teardown; awaiting stop")
            }
            SessionState.STARTING -> {
                take.log.warn("Foreground service timed out (fgsType=$fgsType) while starting; stopping service")
                destroy()
                requestStopSelf()
            }
            SessionState.IDLE -> {
                log.warn("Foreground service timed out (fgsType=$fgsType) while idle; stopping service")
                state.compareAndSet(SessionState.IDLE, SessionState.ERROR)
                requestStopSelf()
            }
            SessionState.ERROR -> {
                log.warn("Foreground service timed out (fgsType=$fgsType) after error; stopping service")
                requestStopSelf()
            }
        }
    }

    private fun requestStopSelf() {
        stopRequested = true
        host.stopSelfNow()
    }

    private fun stopIfIdleOrStopping() {
        if (state.get() == SessionState.IDLE || stopRequested) host.stopSelfNow()
    }

    private fun stopIfIdle() {
        if (state.get() == SessionState.IDLE) requestStopSelf()
    }

    /**
     * The Service's `onDestroy` body, on the main thread and never waiting on anything (#115): invalidate
     * and claim the arbiter under [publishLock], and in the SAME operation enqueue the `interrupted` write
     * when the interrupt won; disarm the bound; cancel the session job without joining it; cancel polish;
     * then clean up capture on its own thread or unbind here. The Service stops foreground and dismisses
     * the notification after this returns. A finalization reserved before this took the lock is already
     * queued ahead of `interrupted`, so `interrupted` is the last word on the row; one not yet reserved
     * loses the arbiter to this interrupt and never enqueues.
     */
    fun destroy() {
        soundCue.abandon()
        runCatching { host.finishRecordingFeedback(take.takeId) }
        destroyed.set(true)
        preparationLaunchJob?.cancel()
        preparationLaunchJob = null
        preparationJobs.forEach { it.cancel() }
        closeLearnedWarmup()
        // Invalidate a live wait or a running take BEFORE any cleanup, under the same lock the live
        // transition publishes under: after this, no pill can appear for a take being torn down.
        val destroyedState = synchronized(publishLock) {
            val seen = state.get()
            if (seen == SessionState.STARTING || seen == SessionState.RECORDING) state.set(SessionState.ERROR)
            surface.hide()
            // The synchronous lifecycle decision (G2 D2): `interrupted` is committed only when nothing
            // was, and it revokes an outstanding publication or cancel reservation so the displaced
            // worker can no longer commit, announce or hand off. Nothing here waits on storage.
            val interrupted = when (seen) {
                SessionState.STARTING -> take.arbiter.interrupt(TerminalReason.INTERRUPTED_STARTING)
                SessionState.RECORDING -> take.arbiter.interrupt(TerminalReason.INTERRUPTED_RECORDING)
                SessionState.PROCESSING -> take.arbiter.interrupt(TerminalReason.INTERRUPTED_PROCESSING)
                SessionState.CANCELLING -> take.arbiter.interrupt(TerminalReason.INTERRUPTED_CANCELLING)
                SessionState.IDLE, SessionState.FINISHING, SessionState.ERROR -> false
            }
            if (interrupted) {
                // Only when the interrupt WON: every terminal commit site owns its own later status or
                // discard write, and a reserved finalization is already queued (plan §3 C1).
                take.history.markInterrupted()
            }
            seen
        }
        if (destroyedState != SessionState.IDLE) {
            runCatching { host.updateSurfacePhase(DictationSurfaceState.Phase.IDLE) }
        }
        // Every delayed callback goes now, on main, before any blocking cleanup: a bound firing into a
        // destroyed owner would act on a Service that is gone (#115 review round 1, F4; the speech bound, #356).
        capture.disarm()
        closeSpeechWait()
        polish?.cancelOpen()
        // A take's pin, or its wait for the editor to come back, outlives no owner (Codex review q1); an insertion the
        // runner already accepted keeps its target.
        insertion.releasePinnedTarget()
        val sessionWasOpen = destroyedState == SessionState.STARTING ||
            destroyedState == SessionState.RECORDING ||
            destroyedState == SessionState.PROCESSING ||
            destroyedState == SessionState.CANCELLING
        // Cancelled, never joined (#115): a late polish callback cannot restore `ready` after
        // `interrupted` because the finalization it would write either lost the arbiter above or was
        // already queued ahead of the `interrupted` write.
        serviceJob.cancel()
        val captureRunning = destroyedState == SessionState.RECORDING || destroyedState == SessionState.STARTING
        if (captureRunning && teardownStarted.compareAndSet(false, true)) {
            // Down the lane, like every other call into the capture process (#115): the lane's daemon
            // thread outlives the Service, and the link it captured stays valid after the unbind below.
            // The file is the capture process's one cache file and the next take overwrites it; nothing
            // waits for it here.
            capture.stop("stop at destroy")
        }
        // The service is stopped by intent whether or not that stop is ever delivered (a wedged process
        // gets neither, and the OS or the user ends it); the bindings go now, on main, with nothing waited
        // for.
        if (sessionWasOpen) pipeline.stopAudioService()
        polish?.cancelOpen()
        host.speechModelTakeEnded(take.takeId)
        pipeline.unbind()
        // The engine bindings are gone; a model swap may run (#108). A swap stops the engine processes itself, so a
        // call still in flight in one of them cannot outlive it into the folder change.
        releaseSwapPermit()
        // No further command is accepted; the stop above, if queued, still runs on the lane's own thread.
        capture.shutdown()
    }
}
