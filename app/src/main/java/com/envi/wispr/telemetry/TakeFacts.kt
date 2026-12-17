package com.envi.wispr.telemetry

import com.envi.wispr.asr.AsrFailureReason
import com.envi.wispr.asr.SpeechRunFacts
import com.envi.wispr.audio.AudioCaptureService
import com.envi.wispr.audio.CaptureEnding
import com.envi.wispr.audio.EarbudFacts
import com.envi.wispr.audio.InputRouteKind
import com.envi.wispr.audio.InputRouteReason
import com.envi.wispr.polish.PolishReason
import com.envi.wispr.polish.LocalPolishDiagnostics
import com.envi.wispr.polish.PolishContext
import com.envi.wispr.polish.PolishPolicy
import com.envi.wispr.device.DeviceTier
import com.envi.wispr.ui.TerminalReason
import com.envi.wispr.ui.TriggerSource

/** What [TakeFacts.recordPolish] answers: the `polish_done` breadcrumb's fields and the defect to raise, if any. */
internal class PolishRecord(
    val breadcrumb: Map<String, Any?>,
    val defect: AppDefect?,
    val defectData: Map<String, Any?>,
)

/**
 * What the session owner learned about ONE take, written as each fact becomes known and read once, at
 * the arbiter's commit, into the `dictation.terminal` row (issue #176, plan §3.1). Every field starts
 * null and stays null when its stage never ran: an absent property means "not measured", never zero.
 *
 * Every value is already a closed token, a number or a boolean. No sentence, label or transcript can
 * be stored here: the capture device's display name and the polish engine's label have no field.
 */
internal class TakeFacts(val takeId: String, val trigger: TriggerSource) {
    @Volatile var routeKind: InputRouteKind? = null
    @Volatile var routeReason: InputRouteReason? = null
    @Volatile var liveAfterMs: Long? = null
    /** `ready` or `forced` (the take proceeded on earbuds that sent nothing). */
    @Volatile var liveState: String? = null
    /** The silence detector's last status for the take, as a token; see [silenceStatusToken]. */
    @Volatile var silenceStopStatus: String? = null
    /** How the capture process ended the take, as a token; see [captureEndingToken]. */
    @Volatile var captureTerminal: String? = null
    @Volatile var recordingSeconds: Double? = null
    /** `auto` or `picked`: whether the user chose a microphone. The product name never leaves. */
    @Volatile var inputDevice: String? = null
    /** The earbuds the take asked for, as closed values (#656); null when it asked for none. */
    @Volatile var earbuds: EarbudFacts? = null
    @Volatile var asrMs: Long? = null
    @Volatile var asrChars: Int? = null
    @Volatile var peakAmplitude: Float? = null
    /** `PolishContext.encode()`: `off`, `local`, `cloud-unconfigured`, `cloud:<PROVIDER>[:ollama]`. */
    @Volatile var polishProvider: String? = null
    @Volatile var polishReason: PolishReason? = null
    @Volatile var polishMs: Long? = null
    @Volatile var polishStatus: Int? = null
    @Volatile private var polishDiagnostics: LocalPolishDiagnostics? = null
    @Volatile private var polishWaitMs: Long? = null
    @Volatile private var deviceTier: DeviceTier? = null
    /** [MEMORY_FAST] or [MEMORY_SAVER] (#639): how a local-polish take was set to load its models, known at the freeze. */
    @Volatile var memoryMode: String? = null
    /** [HISTORY_OK], [HISTORY_FAILED] or [HISTORY_PENDING], known only on the completed route. */
    @Volatile var historySave: String? = null
    /** The model the user's choice asked for (#644), known at the freeze, so a take with no answer still carries it. */
    @Volatile var asrModelRequested: String? = null
    /** What ran and where the time went; null when speech never answered. */
    @Volatile var speechRun: SpeechRunFacts? = null
    /** The speech process's typed failure; reported only on an `ASR_FAILED` ending. */
    @Volatile var asrFailure: AsrFailureReason? = null
    /**
     * Which settings readers fell back and why, as one content-free token (`settings:<reason>`,
     * `terms:<reason>`, `both:<reason>:<reason>`); null on an ordinary take (#193).
     */
    @Volatile var settingsFallback: String? = null

    // The pre-capture chain (#258): milliseconds since the owner accepted the start command (not the physical
    // trigger), each written once when its step completes; a step that never ran stays null.
    /** The settings and terms readers answered (a failed read still answers). */
    @Volatile var settingsAnswerMs: Long? = null
    /** The vocabulary matcher finished compiling. */
    @Volatile var matcherReadyMs: Long? = null
    /** The polish policy was read (a failed read still returns `Off`). */
    @Volatile var policyLoadedMs: Long? = null
    /** The journal admission's completion was observed true; the callback can follow the database write. */
    @Volatile var admissionObservedMs: Long? = null
    /** The owner asked the pipeline to bind, on main, still starting. */
    @Volatile var bindRequestedMs: Long? = null
    /** The owner received live and won the transition to recording: an upper bound on the first frame. */
    @Volatile var liveReceivedMs: Long? = null

    /**
     * The polish outcome's four facts (#176, #293), written once, before the owner reserves the take so any later
     * ending carries them. Answers the `polish_done` breadcrumb and the defect the reason names, if any; the owner
     * raises both, because the defect sink is the owner's seam.
     */
    fun recordPolish(reason: PolishReason, latencyMs: Long, statusCode: Int, provider: String, diagnostics: LocalPolishDiagnostics? = null, waitMs: Long? = null, tier: DeviceTier? = null): PolishRecord {
        polishProvider = provider
        polishReason = reason
        polishMs = latencyMs
        polishStatus = statusCode
        val local = provider == PolishContext.Local.encode()
        polishDiagnostics = diagnostics.takeIf { local }
        polishWaitMs = waitMs.takeIf { local }
        deviceTier = tier.takeIf { local }
        val details = localPolishProperties(polishDiagnostics, polishWaitMs, deviceTier)
        return PolishRecord(
            breadcrumb = mapOf("take_id" to takeId, "polish_reason" to reason.name, "polish_ms" to latencyMs, "polish_provider" to provider) + details,
            defect = TelemetryChannels.defectOf(reason),
            defectData = mapOf("take_id" to takeId, "polish_status" to statusCode) + details,
        )
    }

    /** The row, built from whatever was measured by the time [reason] was committed. */
    fun terminal(reason: TerminalReason): AnalyticsEvent.DictationTerminal = AnalyticsEvent.DictationTerminal(
        takeId = takeId,
        reason = reason,
        asrFailure = asrFailure.takeIf { reason == TerminalReason.ASR_FAILED },
        trigger = trigger,
        routeKind = routeKind,
        routeReason = routeReason,
        liveAfterMs = liveAfterMs,
        liveState = liveState,
        silenceStopStatus = silenceStopStatus,
        captureTerminal = captureTerminal,
        recordingSeconds = recordingSeconds,
        inputDevice = inputDevice,
        earbuds = earbuds,
        asrMs = asrMs,
        asrChars = asrChars,
        peakAmplitude = peakAmplitude,
        polishProvider = polishProvider,
        polishReason = polishReason,
        polishMs = polishMs,
        polishStatus = polishStatus,
        historySave = historySave,
        settingsFallback = settingsFallback,
        settingsAnswerMs = settingsAnswerMs,
        matcherReadyMs = matcherReadyMs,
        policyLoadedMs = policyLoadedMs,
        admissionObservedMs = admissionObservedMs,
        bindRequestedMs = bindRequestedMs,
        liveReceivedMs = liveReceivedMs,
        polishDiagnostics = polishDiagnostics,
        polishWaitMs = polishWaitMs,
        deviceTier = deviceTier,
        memoryMode = memoryMode,
        asrModelRequested = asrModelRequested,
        speechRun = speechRun,
    )

    companion object {
        /** The owner's own stop request, which the capture process reports as its manual ending. */
        const val MANUAL_ENDING = "manual"

        /** The capture process's silence status integer as a closed token; an unknown code is `unknown`. */
        fun silenceStatusToken(status: Int): String = when (status) {
            AudioCaptureService.SILENCE_STATUS_DISABLED -> SILENCE_OFF
            AudioCaptureService.SILENCE_STATUS_PREPARING -> SILENCE_PREPARING
            AudioCaptureService.SILENCE_STATUS_READY -> SILENCE_READY
            AudioCaptureService.SILENCE_STATUS_UNAVAILABLE -> SILENCE_UNAVAILABLE_BEFORE_READY
            AudioCaptureService.SILENCE_STATUS_LOST_AFTER_READY -> SILENCE_LOST_AFTER_READY
            else -> SILENCE_UNKNOWN
        }
        const val SILENCE_OFF = "off"
        const val SILENCE_PREPARING = "preparing"
        const val SILENCE_READY = "ready"
        const val SILENCE_UNAVAILABLE_BEFORE_READY = "unavailable_before_ready"
        const val SILENCE_LOST_AFTER_READY = "lost_after_ready"
        const val SILENCE_UNKNOWN = "unknown"
        val SILENCE_STATUS_TOKENS: Set<String> = setOf(
            SILENCE_OFF, SILENCE_PREPARING, SILENCE_READY, SILENCE_UNAVAILABLE_BEFORE_READY, SILENCE_LOST_AFTER_READY, SILENCE_UNKNOWN,
        )

        /** The capture ending as a token; exhaustive over [CaptureEnding], no `else`. */
        fun captureEndingToken(reason: Int): String = when (CaptureEnding.fromAidl(reason)) {
            CaptureEnding.StillRunning -> ENDING_STILL_RUNNING
            CaptureEnding.MaxDuration -> ENDING_MAX_DURATION
            CaptureEnding.Manual -> MANUAL_ENDING
            CaptureEnding.Silence -> ENDING_SILENCE
            CaptureEnding.Failure -> ENDING_FAILURE
        }
        const val ENDING_STILL_RUNNING = "still_running"
        const val ENDING_MAX_DURATION = "max_duration"
        const val ENDING_SILENCE = "silence"
        const val ENDING_FAILURE = "failure"
        val CAPTURE_ENDING_TOKENS: Set<String> =
            setOf(ENDING_STILL_RUNNING, ENDING_MAX_DURATION, MANUAL_ENDING, ENDING_SILENCE, ENDING_FAILURE)

        /** `auto` or `picked`, from the stored pick string; the name after the bar never leaves. */
        fun inputDeviceToken(pick: String): String = if (pick == com.envi.wispr.audio.InputDevicePick.AUTO) INPUT_AUTO else INPUT_PICKED
        const val INPUT_AUTO = "auto"
        const val INPUT_PICKED = "picked"

        /** [liveState]: live arrived, or the take proceeded on earbuds that sent nothing. */
        const val LIVE_READY = "ready"
        const val LIVE_FORCED = "forced"

        /** [historySave]: the save's answer at the commit, or `pending` when it had not answered yet (#277). */
        const val HISTORY_OK = "ok"
        const val HISTORY_FAILED = "failed"
        const val HISTORY_PENDING = "pending"

        /** [memoryMode] for a take about to run on [policy]; null when polish is not on the phone. */
        fun memoryModeToken(policy: PolishPolicy, memorySaver: Boolean): String? =
            if (policy !is PolishPolicy.LocalS1) null else if (memorySaver) MEMORY_SAVER else MEMORY_FAST
        const val MEMORY_FAST = "fast"
        const val MEMORY_SAVER = "saver"
    }
}

/** The same shaped snapshot goes to the terminal row, breadcrumb and existing defect. */
internal fun localPolishProperties(diagnostics: LocalPolishDiagnostics?, waitMs: Long?, tier: DeviceTier?): Map<String, Any?> =
    (diagnostics?.properties().orEmpty() + mapOf("polish_wait_ms" to waitMs, "device_tier" to tier?.name))
        .filterValues { it != null }
