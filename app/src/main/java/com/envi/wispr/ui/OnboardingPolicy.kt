package com.envi.wispr.ui

import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.device.DeviceTier
import com.envi.wispr.history.TranscriptEntity
import com.envi.wispr.insertion.InsertionResults
import com.envi.wispr.models.ModelUiAction
import com.envi.wispr.paste.AutoPasteAvailability
import com.envi.wispr.paste.DictationTargetPin
import com.envi.wispr.settings.AppPreferences
import com.envi.wispr.telemetry.AnalyticsEvent
import com.envi.wispr.telemetry.AutoPasteLaunchFacts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch

/**
 * The setup screens in order. DEMO (founder 2026-09-14) is the drawn walkthrough of the bubble that
 * plays once the permissions are granted, before the real practice; it is skippable and needs the
 * same facts as practice, so a restored step can never show it without them.
 */
internal enum class OnboardingStage { WELCOME, DOWNLOADS, PERMISSIONS, DEMO, PRACTICE }

/** The two gestures practice teaches, in this order: a tap first, then press and hold. */
internal enum class PracticeLesson { TAP, HOLD }

/**
 * One take of the PRACTICE BOX the screen is following, from the moment the session owner left IDLE
 * with the box as its target. Everything here is copied off the owner's published snapshot: [held]
 * is the gesture its token named (null for a take with no bubble token), [transcriptId] is the History
 * row the owner created for it (null until it has), [ended] is the owner back at IDLE, and [takeId]
 * is the stable take id published at `showStarting` before any row exists (#560). Nothing is
 * inferred from time or from the order of rows (Codex reviews 2 to 9, 2026-09-14).
 */
internal data class PracticeTake(
    val held: Boolean?,
    val transcriptId: Long? = null,
    val ended: Boolean = false,
    val takeId: String? = null,
)

/**
 * Three answers, read off the take's terminal delivery outcome (falling back to its History row when
 * no `takeId` is present). Earlier rounds judged extra editor state and each found an ordering that
 * lied (Codex reviews 1 to 5, 2026-09-14); judging the authoritative delivery outcome directly keeps
 * History failures from turning a landed take into `NOTHING_LANDED` (#560).
 */
internal enum class PracticeOutcome {
    /** The take is still finishing: transcribing, polishing, or inserting (bounded by the owner). */
    WORKING,
    /** The words are in the practice box, by the route any other app gets. */
    LANDED,
    /** Landed, but the hold lesson was answered with a tap. Still a success; the hint asks for a hold. */
    LANDED_BY_TAP,
    /**
     * Nothing landed: silent, cancelled, failed, or the words missed the box. None of them put words
     * in the box, so the screen says that one thing and asks for another try.
     */
    NOTHING_LANDED,
}

/**
 * Whether a take's row in [status] can still change where its words went: true while the owner is still
 * writing it, false once the status is final, null for a status this table does not know. Every
 * `TranscriptEntity.STATUS_` value has a row here, and `OnboardingPolicyTest` reads them by reflection so
 * the next one cannot fall into the default unnoticed. That default is #560: `saved_unrouted`, the neutral
 * row the owner writes BEFORE the route (#235), was judged final, so a take whose words committed into the
 * box in the same second was reported as nothing landed.
 */
internal fun practiceRowStillOpen(status: String): Boolean? = when (status) {
    TranscriptEntity.STATUS_DRAFT,
    TranscriptEntity.STATUS_PROCESSING,
    TranscriptEntity.STATUS_SAVED_UNROUTED,
    TranscriptEntity.STATUS_READY_FOR_INSERTION,
    -> true
    TranscriptEntity.STATUS_COMPLETED,
    TranscriptEntity.STATUS_INSERTION_INTERRUPTED,
    TranscriptEntity.STATUS_INTERRUPTED,
    TranscriptEntity.STATUS_ASR_ERROR,
    TranscriptEntity.STATUS_NO_SPEECH,
    TranscriptEntity.STATUS_CANCELED,
    -> false
    // An open String: a status no build writes today. Read as final so the screen never waits on it forever.
    else -> null
}

/**
 * Maps a take's terminal delivery [result] (`COMMITTED`/`PASTED` vs fallback/wordless/teardown) to its
 * practice verdict (#560). Independent of whether History persisted a row.
 */
internal fun practiceOutcomeForResult(result: String, lesson: PracticeLesson, held: Boolean?): PracticeOutcome = when {
    !OnboardingSettlement.isLandedInsertionResult(result) -> PracticeOutcome.NOTHING_LANDED
    lesson == PracticeLesson.HOLD && held != true -> PracticeOutcome.LANDED_BY_TAP
    else -> PracticeOutcome.LANDED
}

/**
 * What the practice screen says about [take]: null while the owner is busy with it; otherwise read
 * off [terminalResults] keyed by [PracticeTake.takeId] first (authoritative even when History save
 * fails), falling back to the matching History row. An identified take with no terminal result and
 * no final row yet stays WORKING (#560).
 */
internal fun judgePracticeTake(
    take: PracticeTake,
    lesson: PracticeLesson,
    rows: List<TranscriptEntity>,
    terminalResults: Map<String, String> = emptyMap(),
): PracticeOutcome? {
    if (!take.ended) return null
    take.takeId?.let { id ->
        terminalResults[id]?.let { result -> return practiceOutcomeForResult(result, lesson, take.held) }
    }
    val row = take.takeId?.let { id -> rows.firstOrNull { it.takeId == id } }
        ?: take.transcriptId?.let { id -> rows.firstOrNull { it.id == id } }
    if (row == null) return if (take.takeId != null) PracticeOutcome.WORKING else PracticeOutcome.NOTHING_LANDED
    if (practiceRowStillOpen(row.status) == true) return PracticeOutcome.WORKING
    return when {
        row.status != TranscriptEntity.STATUS_COMPLETED -> PracticeOutcome.NOTHING_LANDED
        else -> practiceOutcomeForResult(row.insertionResult, lesson, take.held)
    }
}

/** One finalized practice verdict recorded by [PracticeTakeTracker]. */
internal data class PracticeVerdict(val lesson: PracticeLesson, val outcome: PracticeOutcome)

/** Atomic snapshot published by [PracticeTakeTracker] so UI outcome and completion unlock never split across frames. */
internal data class PracticeTrackerState(
    val terminalResults: Map<String, String> = emptyMap(),
    val verdicts: Map<String, PracticeVerdict> = emptyMap(),
)

/**
 * Application-owned tracker for identified onboarding practice takes (#560).
 *
 * Joins two independent signals keyed by `takeId`:
 * 1. [track] from `OnboardingViewModel` once the owner names the practice box as target, with the lesson and gesture.
 * 2. [onTerminal] from the delivery paths (`InsertionOutcomeRecorder`, `SessionFinalizer`, `DictationSessionCoordinator`).
 *
 * Whichever arrives first, once BOTH exist for a `takeId`, this tracker emits `AnalyticsEvent.OnboardingPractice`
 * exactly once — even if the user left the practice screen before IDLE or while WORKING, and even if History
 * failed to save the row. Bounded to [MAX_ENTRIES] recent entries so idle memory never grows without limit.
 */
internal class PracticeTakeTracker(
    private val capture: (AnalyticsEvent) -> Unit,
    /** Application IO scope so telemetry capture never blocks the accessibility or session caller thread. */
    private val scope: CoroutineScope,
) {
    private data class Registration(val lesson: PracticeLesson, val held: Boolean?)

    private val lock = Any()
    private val tracked = LinkedHashMap<String, Registration>()
    private val terminals = LinkedHashMap<String, String>()
    private val reported = LinkedHashMap<String, PracticeVerdict>()
    private val stateFlow = MutableStateFlow(PracticeTrackerState())

    /** Atomic terminal delivery results and reported practice verdicts (bounded), observed by `OnboardingViewModel`. */
    val state: StateFlow<PracticeTrackerState> = stateFlow.asStateFlow()

    fun track(takeId: String, lesson: PracticeLesson, held: Boolean?) {
        if (takeId.isBlank()) return
        val event = synchronized(lock) {
            if (takeId in reported) return
            val existing = tracked[takeId]
            val updated = if (existing == null) Registration(lesson, held) else existing.copy(held = existing.held ?: held)
            putBounded(tracked, takeId, updated)
            val result = terminals[takeId] ?: return
            reportLocked(takeId, updated, result).also { publishLocked() }
        }
        emitAsync(event)
    }

    fun onTerminal(takeId: String, result: String) {
        if (takeId.isBlank()) return
        val event = synchronized(lock) {
            if (takeId in terminals) return
            putBounded(terminals, takeId, result)
            val pending = if (takeId in reported) null else tracked[takeId]?.let { reportLocked(takeId, it, result) }
            publishLocked()
            pending
        }
        if (event != null) emitAsync(event)
    }

    private fun emitAsync(event: AnalyticsEvent.OnboardingPractice) {
        runCatching {
            scope.launch {
                runCatching { capture(event) }
            }
        }
    }

    private fun reportLocked(takeId: String, registration: Registration, result: String): AnalyticsEvent.OnboardingPractice {
        val outcome = practiceOutcomeForResult(result, registration.lesson, registration.held)
        putBounded(reported, takeId, PracticeVerdict(registration.lesson, outcome))
        tracked.remove(takeId)
        return AnalyticsEvent.OnboardingPractice(registration.lesson.name.lowercase(), outcome.name.lowercase())
    }

    private fun publishLocked() {
        stateFlow.value = PracticeTrackerState(terminals.toMap(), reported.toMap())
    }

    private fun <V> putBounded(map: LinkedHashMap<String, V>, key: String, value: V) {
        map[key] = value
        while (map.size > MAX_ENTRIES) {
            val oldest = map.entries.iterator().next().key
            map.remove(oldest)
        }
    }

    companion object {
        const val MAX_ENTRIES = 64
    }
}

/** What the practice screen renders for its visible take, plus any completion earned in this session. */
internal data class PracticeScreenJudgement(
    val shown: PracticeOutcome?,
    val landedTap: Boolean = false,
    val landedHold: Boolean = false,
)

/**
 * Screen-side state for the visible practice take, delegating durable telemetry tracking to the
 * application-owned [PracticeTakeTracker] (#560). Only the visible take drives UI `practiceOutcome`,
 * while takes handed to [tracker] still emit `onboarding.practice` once if the user leaves Practice
 * mid-take or while WORKING.
 */
internal class PracticeTakeFollower(
    private val tracker: PracticeTakeTracker,
) {
    private class Followed(val take: PracticeTake, val lesson: PracticeLesson)

    private var visible: Followed? = null
    /** Identified takes started in this visible practice session (excluding takes left mid-flight before IDLE). */
    private val sessionTakeIds = LinkedHashSet<String>()

    val take: PracticeTake? get() = visible?.take

    fun follow(ours: Boolean, transcriptId: Long?, held: Boolean?, lesson: PracticeLesson, takeId: String? = null) {
        val current = visible
        if (ours) {
            val replaced = current != null && !current.take.ended &&
                takeId != null && current.take.takeId != null && current.take.takeId != takeId
            if (current == null || current.take.ended || replaced) {
                // Assign visible and sessionTakeIds BEFORE tracker.track() so any synchronous collector reaction sees them.
                val next = Followed(PracticeTake(held = held, transcriptId = transcriptId, takeId = takeId), lesson)
                visible = next
                if (takeId != null) {
                    rememberSessionTake(takeId)
                    tracker.track(takeId, lesson, held)
                }
            } else {
                val merged = current.take.copy(
                    held = current.take.held ?: held,
                    transcriptId = current.take.transcriptId ?: transcriptId,
                    takeId = current.take.takeId ?: takeId,
                )
                visible = Followed(merged, current.lesson)
                merged.takeId?.let { id ->
                    rememberSessionTake(id)
                    tracker.track(id, current.lesson, merged.held)
                }
            }
        } else {
            visible = current?.let { if (it.take.ended) it else Followed(it.take.copy(ended = true), it.lesson) }
        }
    }

    /**
     * Called when leaving the practice screen (`leavePractice` / `onCleared`). Stops showing an in-flight
     * take (not yet IDLE) on UI return, while keeping all identified takes tracked in [tracker] so their
     * terminal outcome still emits `onboarding.practice` once. Returns true when UI state should clear.
     */
    fun leave(): Boolean {
        val current = visible ?: return false
        if (current.take.ended) return false
        current.take.takeId?.let(sessionTakeIds::remove)
        visible = null
        return true
    }

    /** Clears the visible take when advancing lessons; [tracker] continues tracking any earlier take. */
    fun forgetVisible() {
        visible = null
    }

    fun judge(
        rows: List<TranscriptEntity>,
        trackerState: PracticeTrackerState = tracker.state.value,
    ): PracticeScreenJudgement? {
        var landedTap = false
        var landedHold = false
        for (id in sessionTakeIds) {
            val verdict = trackerState.verdicts[id] ?: continue
            when (verdict.outcome) {
                PracticeOutcome.LANDED -> if (verdict.lesson == PracticeLesson.HOLD) landedHold = true else landedTap = true
                PracticeOutcome.LANDED_BY_TAP -> landedTap = true
                PracticeOutcome.WORKING, PracticeOutcome.NOTHING_LANDED -> Unit
            }
        }
        val current = visible ?: return if (landedTap || landedHold) PracticeScreenJudgement(null, landedTap, landedHold) else null
        // Check practice-only verdicts BEFORE terminalResults so external dictations evicting terminals never regress an ended take to WORKING.
        val shown = if (!current.take.ended) {
            null
        } else {
            current.take.takeId?.let { trackerState.verdicts[it]?.outcome }
                ?: judgePracticeTake(current.take, current.lesson, rows, trackerState.terminalResults)
        }
        if (current.take.takeId == null) {
            when (shown) {
                PracticeOutcome.LANDED -> if (current.lesson == PracticeLesson.HOLD) landedHold = true else landedTap = true
                PracticeOutcome.LANDED_BY_TAP -> landedTap = true
                PracticeOutcome.WORKING, PracticeOutcome.NOTHING_LANDED, null -> Unit
            }
        }
        return PracticeScreenJudgement(shown, landedTap, landedHold)
    }

    private fun rememberSessionTake(takeId: String) {
        sessionTakeIds.add(takeId)
        while (sessionTakeIds.size > PracticeTakeTracker.MAX_ENTRIES) {
            val oldest = sessionTakeIds.iterator().next()
            sessionTakeIds.remove(oldest)
        }
    }
}

/** The models guided setup downloads before anything else: Parakeet itself, not just any engine that can dictate (#644). */
private fun AppReadiness.setupModelsReady(): Boolean = SpeechEngine.PARAKEET in speechEnginesReady && onboardingPolishModelReady

/** What the permissions screen requires before the demo; notifications are optional. */
internal fun AppReadiness.setupPermissionsReady(autoPaste: AutoPasteAvailability): Boolean =
    microphoneGranted && autoPaste == AutoPasteAvailability.LIVE

/** Closed `auto_paste_state` wire token for [autoPaste], matching `AutoPasteLaunchFacts` (#642). */
internal fun autoPasteStateToken(autoPaste: AutoPasteAvailability): String = when (autoPaste) {
    AutoPasteAvailability.LIVE,
    AutoPasteAvailability.PERMITTED_NOT_RUNNING,
    -> AutoPasteLaunchFacts.STATE_ON
    AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY -> AutoPasteLaunchFacts.STATE_SWITCHED_OFF
    AutoPasteAvailability.NOT_PERMITTED -> AutoPasteLaunchFacts.STATE_OFF
}

/** Specific hint under the disabled "See how it works" button on Permissions (#642), or null when ready. */
internal fun permissionsRemainingHint(readiness: AppReadiness, autoPaste: AutoPasteAvailability): String? = when {
    readiness.setupPermissionsReady(autoPaste) -> null
    !readiness.microphoneGranted && autoPaste != AutoPasteAvailability.LIVE ->
        "Allow Microphone and Accessibility to continue."
    !readiness.microphoneGranted -> "Allow Microphone to continue."
    else -> when (autoPaste) {
        AutoPasteAvailability.LIVE -> null
        AutoPasteAvailability.PERMITTED_NOT_RUNNING ->
            "Waiting for auto-paste to connect. If this takes more than a few seconds, tap Reconnect."
        AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY ->
            "Turn Accessibility back on to continue."
        AutoPasteAvailability.NOT_PERMITTED ->
            "Allow Accessibility to continue."
    }
}

/** Action button label on the setup Accessibility row (#642): Reconnect while permitted-not-running, Grant otherwise. */
internal fun accessibilityRowActionLabel(autoPaste: AutoPasteAvailability): String = when (autoPaste) {
    AutoPasteAvailability.PERMITTED_NOT_RUNNING -> "Reconnect"
    AutoPasteAvailability.NOT_PERMITTED,
    AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY,
    AutoPasteAvailability.LIVE,
    -> "Grant"
}

/**
 * Calm post-return reassurance shown on Permissions after returning from Accessibility ungranted (#642).
 * Separate from `AccessibilityDisclosure`, which stays untouched.
 */
internal const val ACCESSIBILITY_REASSURANCE_COPY =
    "Android shows a “full device access” prompt for every accessibility app. EnviousWispr only inserts words after you start a dictation and never sends field text to Envious Labs."

/** Pure state transition for the post-return Accessibility reassurance card on Permissions (#642). */
internal fun nextAccessibilityReassuranceShown(
    currentlyShown: Boolean,
    returningFromAccessibility: Boolean,
    autoPaste: AutoPasteAvailability,
): Boolean = when (autoPaste) {
    AutoPasteAvailability.LIVE -> false
    AutoPasteAvailability.NOT_PERMITTED -> currentlyShown || returningFromAccessibility
    AutoPasteAvailability.PERMITTED_NOT_RUNNING,
    AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY,
    -> currentlyShown
}

/** Optional download-progress notification prompt state on [OnboardingStage.DOWNLOADS] (#642). */
internal enum class DownloadNotificationPrompt {
    HIDDEN,
    OFFER_OPT_IN,
    GRANTED_CONFIRMATION,
}

internal fun downloadNotificationPrompt(
    action: ModelUiAction?,
    offersMobileData: Boolean,
    notificationsGranted: Boolean,
): DownloadNotificationPrompt {
    if (action != ModelUiAction.PAUSE || offersMobileData) return DownloadNotificationPrompt.HIDDEN
    return if (notificationsGranted) {
        DownloadNotificationPrompt.GRANTED_CONFIRMATION
    } else {
        DownloadNotificationPrompt.OFFER_OPT_IN
    }
}

/** How the user left the permissions screen. AWAY: the app stopped showing, which includes the trip to Android's settings. */
internal enum class SetupExit { CONTINUED, LATER, BACK, AWAY }

/**
 * Reports which permissions were on each time the permissions screen was left (#642). An install that never comes
 * back ends on the row that says where it stopped. The same AWAY twice in a row is sent once.
 */
internal class SetupPermissionReport(private val capture: (AnalyticsEvent) -> Unit) {
    private var asked: SetupPermission? = null
    private var lastAway: List<Any?>? = null

    val lastAsked: SetupPermission? get() = asked

    fun ask(permission: SetupPermission) { asked = permission }

    fun left(exit: SetupExit, readiness: AppReadiness, autoPaste: AutoPasteAvailability) {
        val accessibility = autoPaste == AutoPasteAvailability.LIVE || autoPaste == AutoPasteAvailability.PERMITTED_NOT_RUNNING
        val serviceBound = autoPaste == AutoPasteAvailability.LIVE
        val autoPasteState = autoPasteStateToken(autoPaste)
        val facts = listOf(
            readiness.microphoneGranted,
            accessibility,
            readiness.notificationsGranted,
            asked,
            serviceBound,
            autoPasteState,
        )
        if (exit == SetupExit.AWAY && facts == lastAway) return
        lastAway = facts.takeIf { exit == SetupExit.AWAY }
        capture(
            AnalyticsEvent.OnboardingPermissionsLeft(
                exit = exit.name.lowercase(),
                micGranted = readiness.microphoneGranted,
                accessibilityGranted = accessibility,
                notificationsGranted = readiness.notificationsGranted,
                asked = asked?.name?.lowercase(),
                serviceBound = serviceBound,
                autoPasteState = autoPasteState,
            ),
        )
    }
}

/**
 * Demo launcher icons prefetch on [OnboardingStage.PERMISSIONS] only after required setup permissions
 * are live, stay loaded through [DemoScene.APPS], and stay empty on every other stage (#620, #631).
 */
internal fun shouldLoadOnboardingDemoIcons(
    stage: OnboardingStage,
    permissionsReady: Boolean,
    demoShowsApps: Boolean,
): Boolean = when (stage) {
    OnboardingStage.WELCOME,
    OnboardingStage.DOWNLOADS,
    OnboardingStage.PRACTICE,
    -> false
    OnboardingStage.PERMISSIONS -> permissionsReady
    OnboardingStage.DEMO -> demoShowsApps
}

/**
 * Speech and polish setup warm-up never runs before required setup permissions are live and never runs on
 * [DeviceTier.BLOCKED]; once permissions are live on [OnboardingStage.PERMISSIONS], both [DeviceTier.MID]
 * and [DeviceTier.STANDARD] warm across [OnboardingStage.PERMISSIONS], [OnboardingStage.DEMO], and
 * [OnboardingStage.PRACTICE] (#631, founder Gate 2 decision; #621 skips local polish alongside speech).
 */
internal fun shouldWarmOnboardingEngines(
    stage: OnboardingStage,
    permissionsReady: Boolean,
    deviceTier: DeviceTier,
): Boolean = when (deviceTier) {
    DeviceTier.BLOCKED -> false
    DeviceTier.MID,
    DeviceTier.STANDARD,
    -> when (stage) {
        OnboardingStage.WELCOME,
        OnboardingStage.DOWNLOADS,
        -> false
        OnboardingStage.PERMISSIONS -> permissionsReady
        OnboardingStage.DEMO,
        OnboardingStage.PRACTICE,
        -> true
    }
}

/** Restored navigation never bypasses the facts required by the next screen. */
internal fun onboardingStage(step: Int, readiness: AppReadiness, autoPaste: AutoPasteAvailability): OnboardingStage {
    val requested = OnboardingStage.entries.getOrElse(step) { OnboardingStage.WELCOME }
    if (requested == OnboardingStage.WELCOME) return requested
    if (!readiness.setupModelsReady()) return OnboardingStage.DOWNLOADS
    if (requested == OnboardingStage.DOWNLOADS) return OnboardingStage.PERMISSIONS
    if ((requested == OnboardingStage.DEMO || requested == OnboardingStage.PRACTICE) &&
        !readiness.setupPermissionsReady(autoPaste)
    ) return OnboardingStage.PERMISSIONS
    return requested
}

/**
 * The step to store when the shown [stage] is AHEAD of the stored [step] (#563), else null. Only one
 * advance happens without a tap: the downloads finishing moves DOWNLOADS on to PERMISSIONS, and nothing
 * recorded it, so `onboarding.stage_reached{stage="permissions"}` left for 1 install in 107. Recording it
 * through the atomic advance write reports it once. A stage BEHIND the stored step (a permission lost,
 * or the auto-paste service still connecting at a cold start) is never stored: the restored step comes
 * back once the fact does.
 */
internal fun onboardingStepToRecord(step: Int, stage: OnboardingStage): Int? {
    val requested = OnboardingStage.entries.getOrElse(step) { OnboardingStage.WELCOME }
    return stage.ordinal.takeIf { stage > requested }
}

/**
 * Whether Back on [stage] may step backward in saved onboarding progress. Disabled on [OnboardingStage.WELCOME]
 * and whenever [stage] is a readiness fallback behind the saved [step] (for example `PERMISSIONS` shown while
 * auto-paste reconnects for a saved `DEMO` or `PRACTICE` step), so pressing Back lets Android close the
 * screen instead of wiping saved progress.
 */
internal fun onboardingAllowsStepBack(step: Int, stage: OnboardingStage): Boolean =
    stage != OnboardingStage.WELCOME &&
        stage >= OnboardingStage.entries.getOrElse(step) { OnboardingStage.WELCOME }

/**
 * Whether an onboarding Resume/Retry action should submit a restart (`ExistingWorkPolicy.REPLACE`) for a setup
 * model. Already-ready models and actively queued/running transfers with `ACTIVE` control state are left alone
 * so restarting one model never cancels an active transfer or snaps an already-ready model back to Checking.
 */
internal fun shouldRestartOnboardingModel(
    alreadyReady: Boolean,
    activeWorkState: androidx.work.WorkInfo.State?,
    controlState: com.envi.wispr.models.ModelDeliveryControlState,
): Boolean {
    if (alreadyReady) return false
    if (controlState != com.envi.wispr.models.ModelDeliveryControlState.ACTIVE) return true
    return when (activeWorkState) {
        androidx.work.WorkInfo.State.RUNNING,
        androidx.work.WorkInfo.State.ENQUEUED,
        androidx.work.WorkInfo.State.BLOCKED,
        -> false
        androidx.work.WorkInfo.State.SUCCEEDED,
        androidx.work.WorkInfo.State.FAILED,
        androidx.work.WorkInfo.State.CANCELLED,
        null,
        -> true
    }
}

/**
 * #563: whether a take targeting [targetFieldId] with [pin] is eligible to settle `onboarding_complete`
 * once its insertion actually lands (`COMMITTED` or `PASTED`). Practice takes are excluded so setup
 * never closes under the user mid-lesson.
 */
internal fun isExternalSettlementTarget(pin: DictationTargetPin, targetFieldId: String?): Boolean =
    pin == DictationTargetPin.PINNED && targetFieldId != OnboardingViewModel.PRACTICE_FIELD_ID

/**
 * #589: the same rule for a take that started unpinned and pinned its editor when focus returned (Telegram): judged
 * by [latePin], whose field id was read when it pinned, so pin and field are one record.
 */
internal fun isSettlementTargetAtDelivery(
    startPin: DictationTargetPin,
    startFieldId: String?,
    latePin: com.envi.wispr.paste.LatePin?,
): Boolean =
    if (startPin == DictationTargetPin.NO_TARGET && latePin != null) {
        isExternalSettlementTarget(DictationTargetPin.PINNED, latePin.fieldId)
    } else {
        isExternalSettlementTarget(startPin, startFieldId)
    }

/**
 * Settles `onboarding_complete = true` once an eligible external take actually lands (`COMMITTED` or
 * `PASTED`, #563), so `app.launched` stops reporting an active bubble user as never set up without
 * settling on a failed handoff or failed insertion. Application-owned (`ModelBootstrapApplication`),
 * because the session's Service stops right after handoff and most such takes start with the app closed.
 * No `onboarding.completed` row is emitted, and `onboardingDismissed` is not required.
 */
internal class OnboardingSettlement(
    private val preferences: AppPreferences,
    private val setupModelsReady: () -> Boolean,
    private val scope: CoroutineScope,
    /** Invoked on non-cancellation settlement failures; defaults to no-op in production so dictation stays limb-safe. */
    private val onError: (Throwable) -> Unit = {},
) {
    private val lock = Any()
    private val candidates = LinkedHashSet<String>()
    private val earlyTerminals = LinkedHashMap<String, String>()
    private val activeSettlements = LinkedHashSet<Job>()

    /**
     * Registers [takeId] as an eligible external take BEFORE `finalizer.deliver()`. Bounded to
     * [MAX_ENTRIES] entries; settles immediately if a landed terminal already arrived for [takeId].
     */
    fun registerCandidate(takeId: String): Job? {
        if (takeId.isBlank()) return null
        val earlyResult = synchronized(lock) {
            earlyTerminals.remove(takeId) ?: run {
                candidates.add(takeId)
                while (candidates.size > MAX_ENTRIES) {
                    val oldest = candidates.iterator().next()
                    candidates.remove(oldest)
                }
                return null
            }
        }
        return if (isLandedInsertionResult(earlyResult)) settleAsync() else null
    }

    /**
     * Delivers a take's terminal result. Evicts any candidate for [takeId]; settles ONLY when [takeId]
     * was registered and [result] is `COMMITTED` or `PASTED`.
     */
    fun onTerminal(takeId: String, result: String): Job? {
        if (takeId.isBlank()) return null
        val eligible = synchronized(lock) {
            if (candidates.remove(takeId)) {
                true
            } else {
                if (takeId !in earlyTerminals) {
                    earlyTerminals[takeId] = result
                    while (earlyTerminals.size > MAX_ENTRIES) {
                        val oldest = earlyTerminals.entries.iterator().next().key
                        earlyTerminals.remove(oldest)
                    }
                }
                false
            }
        }
        return if (eligible && isLandedInsertionResult(result)) settleAsync() else null
    }

    /** Exposed for unit tests to verify failed/cancelled candidates are evicted cleanly. */
    internal fun pendingCandidateCount(): Int = synchronized(lock) { candidates.size }

    /** Joins all currently active settlement jobs so tests wait on the settlement signal rather than polling DataStore. */
    internal suspend fun awaitPending() {
        while (true) {
            val pending = synchronized(lock) { activeSettlements.filter { !it.isCompleted } }
            if (pending.isEmpty()) return
            pending.joinAll()
        }
    }

    private fun settleAsync(): Job {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (preferences.authoritativeState.first().onboardingComplete) return@launch
                if (setupModelsReady()) preferences.completeOnboarding()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                runCatching { onError(error) }
            }
        }
        synchronized(lock) { activeSettlements.add(job) }
        job.invokeOnCompletion { synchronized(lock) { activeSettlements.remove(job) } }
        job.start()
        return job
    }

    companion object {
        const val MAX_ENTRIES = 64

        internal fun isLandedInsertionResult(result: String): Boolean =
            result == InsertionResults.COMMITTED || result == InsertionResults.PASTED
    }
}

/**
 * Application-owned fan-out for every take's terminal delivery outcome (#560, #563): forwards each
 * `(takeId, result)` to both [PracticeTakeTracker] and [OnboardingSettlement], independently of
 * History persistence and telemetry opt-in, never blocking or throwing into its caller.
 */
internal class TakeDeliveryObserver(
    val practice: PracticeTakeTracker,
    val settlement: OnboardingSettlement,
    /** Told of each delivery first, for #611's run ledger. */
    private val onDelivery: (takeId: String, result: String) -> Unit = { _, _ -> },
) {
    fun onTerminal(takeId: String, result: String) {
        if (takeId.isBlank()) return
        runCatching { onDelivery(takeId, result) }
        runCatching { practice.onTerminal(takeId, result) }
        runCatching { settlement.onTerminal(takeId, result) }
    }

    companion object {
        /** Explicit no-delivery sentinel for wordless endings and pre-handoff teardowns. */
        const val RESULT_NOT_DELIVERED = "not_delivered"
    }
}

/** A slow file check cannot overwrite a newer permission answer. */
internal fun AppReadiness.withVerifiedModels(checked: AppReadiness): AppReadiness = copy(
    speechModelReady = checked.speechModelReady,
    speechEnginesReady = checked.speechEnginesReady,
    polishModelReady = checked.polishModelReady,
    onboardingPolishModelReady = checked.onboardingPolishModelReady,
    eg1PolishModelReady = checked.eg1PolishModelReady,
    modelsChecked = checked.modelsChecked,
)
