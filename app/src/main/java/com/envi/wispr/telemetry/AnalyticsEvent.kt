package com.envi.wispr.telemetry

import com.envi.wispr.asr.AsrFailureReason
import com.envi.wispr.audio.InputRouteKind
import com.envi.wispr.audio.InputRouteReason
import com.envi.wispr.paste.InsertionHandoff
import com.envi.wispr.polish.PolishReason
import com.envi.wispr.ui.EarbudGuidanceAction
import com.envi.wispr.ui.EarbudGuidanceNoticeResult
import com.envi.wispr.ui.EarbudRefusalCause
import com.envi.wispr.ui.TerminalReason
import com.envi.wispr.ui.TriggerSource

/**
 * The closed set of PostHog rows this app can send (issue #176, plan §3.1): one subclass per row, typed
 * properties, and the wire name. A string event name cannot be captured: `Telemetry.capture` takes only
 * this type. Property VALUES are numbers, booleans, closed tokens (an enum's wire name) or one of the
 * bounded strings `PayloadSanitizer` admits (`take_id`, `target_app`, the device model); a free string
 * cannot be added without also adding its key to the sanitizer's allowlist, and `AnalyticsEventTest`
 * compares every event's payload to a literal schema.
 *
 * Event names are the Mac's where the meaning is the same, so one query spans both platforms under an
 * `app` filter. A property that is absent means "not measured", never zero (macOS #1809).
 */
internal sealed class AnalyticsEvent(val name: String) {
    /** The properties as they enter the volume policy and the sanitizer; nulls are dropped there. */
    abstract fun properties(): Map<String, Any?>

    companion object {
        /**
         * Every name a subclass passes (#307): the only event names a debug log may print. `TelemetryContractsTest` pins
         * it against the subclasses' literals.
         */
        val NAMES: Set<String> = setOf(
            "app.launched", "install_referrer.received", "dictation.terminal", "insertion.terminal", "dictation.interrupted", "dictation.refused",
            "onboarding.stage_reached", "onboarding.permissions_left", "onboarding.accessibility_guide", "onboarding.completed", "onboarding.practice", "model_delivery.terminal",
            "settings.changed", "api_key.changed", "api_key.validation_completed",
            "review_prompt.requested", "review_prompt.held", "review_link.opened",
            "review_notice.result", "review_notice.opened",
            "earbud_guidance.shown", "earbud_guidance.opened",
        )
    }

    /** Take-keyed rows carry the take id; the rest do not. */
    open val takeId: String? get() = null

    /** One per main-process run, from the bootstrap, so a service-only start counts (G2 D8). */
    class AppLaunched(
        val deviceModel: String,
        val osVersion: String,
        val isFreshInstall: Boolean,
        val modelsReady: Boolean,
        val accessibilityGranted: Boolean,
        val micGranted: Boolean,
        val onboardingComplete: Boolean,
        /** Null when the store could not be read: absent, never a sentinel. */
        val customWordsCount: Int?,
        val installSource: InstallSource,
        /** Firebase Test Lab or a Play pre-launch device. */
        val testLab: Boolean,
        /** Persisted settings as projections; a failed read is the `unknown` token, never a UI default. */
        val settings: Map<String, Any>,
        /** Why auto-paste may have gone off (#622); each fact absent when it was not read. */
        val autoPaste: AutoPasteLaunchFacts = AutoPasteLaunchFacts(),
    ) : AnalyticsEvent("app.launched") {
        override fun properties(): Map<String, Any?> = mapOf(
            "device_model" to deviceModel,
            "os_version" to osVersion,
            "is_fresh_install" to isFreshInstall,
            "models_ready" to modelsReady,
            "accessibility_granted" to accessibilityGranted,
            "mic_granted" to micGranted,
            "onboarding_complete" to onboardingComplete,
            "custom_words_count" to customWordsCount,
            "install_source" to installSource.wire,
            "test_lab" to testLab,
        ) + settings + autoPaste.properties()
    }

    /** Referral snapshot, not an installation count: existing installations can report once after an update. */
    class InstallReferrerReceived(
        private val referral: InstallReferral,
        private val clickSeconds: Long?,
        private val installSeconds: Long?,
    ) : AnalyticsEvent("install_referrer.received") {
        override fun properties(): Map<String, Any?> = mapOf(
            "referral_status" to referral.status.wire,
            "referral_reason" to referral.reason?.wire,
            "referral_source" to referral.source,
            "referral_medium" to referral.medium,
            "referral_campaign" to referral.campaign,
            "referral_content" to referral.content,
            "referral_click_s" to clickSeconds?.takeIf { it > 0 },
            "referral_install_s" to installSeconds?.takeIf { it > 0 },
        )
    }

    /** The one row per take, at the arbiter's commit. Facts absent when they were never measured. */
    class DictationTerminal(
        override val takeId: String,
        val reason: TerminalReason,
        val asrFailure: AsrFailureReason?,
        val trigger: TriggerSource,
        val routeKind: InputRouteKind?,
        val routeReason: InputRouteReason?,
        val liveAfterMs: Long?,
        val liveState: String?,
        val silenceStopStatus: String?,
        val captureTerminal: String?,
        val recordingSeconds: Double?,
        val inputDevice: String?,
        val asrMs: Long?,
        val asrChars: Int?,
        val peakAmplitude: Float?,
        val polishProvider: String?,
        val polishReason: PolishReason?,
        val polishMs: Long?,
        val polishStatus: Int?,
        val historySave: String?,
        val settingsFallback: String?,
        /** The pre-capture chain (#258), ms since the owner accepted the start command. */
        val settingsAnswerMs: Long?,
        val matcherReadyMs: Long?,
        val policyLoadedMs: Long?,
        val admissionObservedMs: Long?,
        val bindRequestedMs: Long?,
        val liveReceivedMs: Long?,
        val polishDiagnostics: com.envi.wispr.polish.LocalPolishDiagnostics? = null,
        val polishWaitMs: Long? = null,
        val deviceTier: com.envi.wispr.device.DeviceTier? = null,
        val memoryMode: String? = null,
        val asrModelRequested: String? = null,
        val speechRun: com.envi.wispr.asr.SpeechRunFacts? = null,
        val earbuds: com.envi.wispr.audio.EarbudFacts? = null,
    ) : AnalyticsEvent("dictation.terminal") {
        override fun properties(): Map<String, Any?> = mapOf(
            "take_id" to takeId,
            "result" to reason.result.wire,
            // Only a failed ending carries a reason; presence is the signal (plan §8).
            "reason" to reason.name.takeIf { reason.result == com.envi.wispr.ui.TerminalResult.FAILED },
            "asr_failure_reason" to asrFailure?.name,
            "trigger_source" to trigger.wire,
            "route_kind" to routeKind?.name?.lowercase(),
            "route_reason" to routeReason?.name?.lowercase(),
            "live_after_ms" to liveAfterMs,
            "live_state" to liveState,
            "silence_stop_status" to silenceStopStatus,
            "capture_terminal" to captureTerminal,
            "recording_s" to recordingSeconds,
            "input_device" to inputDevice,
            "asr_ms" to asrMs,
            "asr_chars" to asrChars,
            "peak_amplitude" to peakAmplitude,
            "polish_provider" to polishProvider,
            "polish_reason" to polishReason?.name,
            "polish_ms" to polishMs,
            "polish_status" to polishStatus,
            "history_save" to historySave,
            "settings_fallback" to settingsFallback,
            "settings_answer_ms" to settingsAnswerMs,
            "matcher_ready_ms" to matcherReadyMs,
            "policy_loaded_ms" to policyLoadedMs,
            "admission_observed_ms" to admissionObservedMs,
            "bind_requested_ms" to bindRequestedMs,
            "live_received_ms" to liveReceivedMs,
            "memory_mode" to memoryMode,
            "asr_model_requested" to asrModelRequested,
            "asr_model_id" to speechRun?.modelId,
            "asr_fallback" to speechRun?.fallback?.wire,
            "asr_start" to speechRun?.start?.wire,
            "asr_load_ms" to speechRun?.loadMs,
            "asr_decode_ms" to speechRun?.decodeMs,
            "asr_repeat_stops" to speechRun?.repeatStops,
            "asr_limit_hits" to speechRun?.limitHits,
            "earbud_family" to earbuds?.family?.name?.lowercase(),
            "earbud_link" to earbuds?.link?.name?.lowercase(),
            "earbud_request" to earbuds?.request?.name?.lowercase(),
            "earbud_audio_mode" to earbuds?.audioMode?.name?.lowercase(),
            "earbud_other_recorder" to earbuds?.otherRecorder,
            "earbud_comm_device" to earbuds?.commDevice?.name?.lowercase(),
            "earbud_reset" to earbuds?.resetDone,
            "earbud_route" to earbuds?.route?.name?.lowercase(),
            "earbuds_left" to earbuds?.left,
            "earbud_wait_peak" to earbuds?.waitPeak?.name?.lowercase(),
        ) + localPolishProperties(polishDiagnostics, polishWaitMs, deviceTier)
    }

    /** Where the words went, from whichever of the three writers recorded it. */
    class InsertionTerminal(
        override val takeId: String?,
        val handoff: InsertionHandoff?,
        val result: InsertionResultKind,
        val route: InsertionRouteKind?,
        /** The target's PACKAGE name, never a display label; `com.envi.wispr` is our own field. */
        val targetApp: String?,
        val latencyMs: Long?,
        val clipboard: String?,
        val recovered: Boolean,
    ) : AnalyticsEvent("insertion.terminal") {
        override fun properties(): Map<String, Any?> = mapOf(
            "take_id" to takeId,
            "handoff" to handoff?.name?.lowercase(),
            "result" to result.stored,
            "route" to route?.wire,
            "target_app" to targetApp,
            "latency_ms" to latencyMs,
            "clipboard_outcome" to clipboard,
            "recovered" to recovered,
        )
    }

    /** A take an earlier run admitted and never ended: "no durable terminal", never proof of a crash. */
    class DictationInterrupted(override val takeId: String, val stage: TakeStage, val trigger: String) :
        AnalyticsEvent("dictation.interrupted") {
        override fun properties(): Map<String, Any?> = mapOf(
            "take_id" to takeId,
            "stage" to stage.name.lowercase(),
            "trigger_source" to trigger,
        )
    }

    class DictationRefused(val reason: String, val trigger: TriggerSource) : AnalyticsEvent("dictation.refused") {
        override fun properties(): Map<String, Any?> = mapOf("reason" to reason, "trigger_source" to trigger.wire)

        companion object {
            /** A take is already running. */
            const val BUSY = "busy"
            /** A bubble start the request ledger had already retired. */
            const val STALE = "stale"
            /** A model update was being applied, with dictation paused (#108). */
            const val UPDATING = "updating"
            val REASONS: Set<String> = setOf(BUSY, STALE, UPDATING)
        }
    }

    class OnboardingStageReached(val stage: String, val elapsedSeconds: Double) : AnalyticsEvent("onboarding.stage_reached") {
        override fun properties(): Map<String, Any?> = mapOf("stage" to stage, "elapsed_s" to elapsedSeconds)
    }

    /** Leaving the permissions screen (#642): how, what was allowed by then, and the last permission asked for (absent: none). */
    class OnboardingPermissionsLeft(
        val exit: String,
        val micGranted: Boolean,
        val accessibilityGranted: Boolean,
        val notificationsGranted: Boolean,
        val asked: String?,
        val serviceBound: Boolean,
        val autoPasteState: String,
    ) : AnalyticsEvent("onboarding.permissions_left") {
        override fun properties(): Map<String, Any?> = mapOf(
            "setup_exit" to exit,
            "mic_granted" to micGranted,
            "accessibility_granted" to accessibilityGranted,
            "notifications_granted" to notificationsGranted,
            "setup_asked" to asked,
            AutoPasteLaunchFacts.SERVICE_BOUND to serviceBound,
            AutoPasteLaunchFacts.AUTO_PASTE_STATE to autoPasteState,
        )
    }

    /** Closing or completing the accessibility disclosure/guide (#642): source, outcome, PiP eligibility, and shortcut state. */
    class OnboardingAccessibilityGuide(
        val source: com.envi.wispr.ui.AccessibilityGuideSource,
        val outcome: com.envi.wispr.ui.AccessibilityGuideOutcome,
        val floatingGuide: Boolean,
        val shortcutOn: Boolean?,
    ) : AnalyticsEvent("onboarding.accessibility_guide") {
        override fun properties(): Map<String, Any?> = mapOf(
            "guide_source" to source.wire,
            "guide_outcome" to outcome.wire,
            "floating_guide" to floatingGuide,
            AutoPasteLaunchFacts.SHORTCUT_ON to shortcutOn,
        )
    }

    class OnboardingCompleted(val elapsedSeconds: Double) : AnalyticsEvent("onboarding.completed") {
        override fun properties(): Map<String, Any?> = mapOf("elapsed_s" to elapsedSeconds)
    }

    class OnboardingPractice(val lesson: String, val outcome: String) : AnalyticsEvent("onboarding.practice") {
        override fun properties(): Map<String, Any?> = mapOf("lesson" to lesson, "outcome" to outcome)
    }

    class ModelDeliveryTerminal(
        val model: String,
        val outcome: String,
        val sourceHost: String,
        val reason: String?,
        val bytesBucket: String?,
        val durationSeconds: Double?,
        val firstRun: Boolean,
    ) : AnalyticsEvent("model_delivery.terminal") {
        override fun properties(): Map<String, Any?> = mapOf(
            "model" to model,
            "outcome" to outcome,
            "source_host" to sourceHost,
            "reason" to reason,
            "bytes_bucket" to bytesBucket,
            "duration_s" to durationSeconds,
            "first_run" to firstRun,
        )
    }

    class SettingsChanged(val setting: String, val from: String, val to: String) : AnalyticsEvent("settings.changed") {
        override fun properties(): Map<String, Any?> = mapOf("setting" to setting, "from" to from, "to" to to)
    }

    class ApiKeyChanged(val provider: String, val action: String, val result: String) : AnalyticsEvent("api_key.changed") {
        override fun properties(): Map<String, Any?> = mapOf("provider" to provider, "action" to action, "result" to result)
    }

    class ApiKeyValidationCompleted(val provider: String, val result: String) : AnalyticsEvent("api_key.validation_completed") {
        override fun properties(): Map<String, Any?> = mapOf("provider" to provider, "result" to result)
    }

    /**
     * One per Play rating attempt that reached Play (#611). [result] says how far our side got; Play never tells an
     * app whether its card appeared or whether the user rated, so no value claims either.
     */
    class ReviewPromptRequested(val result: com.envi.wispr.about.ReviewPromptResult) : AnalyticsEvent("review_prompt.requested") {
        override fun properties(): Map<String, Any?> = mapOf("result" to result.wire)
    }

    /** An established user's visit that ended without asking Play (#671); at most one per visit, never with a `requested` row. */
    class ReviewPromptHeld(val reason: com.envi.wispr.about.ReviewHeldReason) : AnalyticsEvent("review_prompt.held") {
        override fun properties(): Map<String, Any?> = mapOf("reason" to reason.wire)
    }

    /** The What's New "Rate" button (#611): [opened] is whether the Play listing (or its web page) was handed off. */
    class ReviewLinkOpened(val opened: Boolean) : AnalyticsEvent("review_link.opened") {
        override fun properties(): Map<String, Any?> = mapOf("opened" to opened)
    }

    /** The one rating notification came due (#671); at most once per installation. */
    class ReviewNoticeResult(val result: com.envi.wispr.about.RatingNoticeResult) : AnalyticsEvent("review_notice.result") {
        override fun properties(): Map<String, Any?> = mapOf("result" to result.wire)
    }

    /** The rating notification was tapped (#671): [opened] is whether the Play listing (or its web page) was handed off. */
    class ReviewNoticeOpened(val opened: Boolean) : AnalyticsEvent("review_notice.opened") {
        override fun properties(): Map<String, Any?> = mapOf("opened" to opened)
    }

    /** Once per refused earbud start (#656): the diagnosed cause and whether the silent guidance notification posted. */
    class EarbudGuidanceShown(
        override val takeId: String,
        val cause: EarbudRefusalCause,
        val result: EarbudGuidanceNoticeResult,
    ) : AnalyticsEvent("earbud_guidance.shown") {
        override fun properties(): Map<String, Any?> = mapOf(
            "take_id" to takeId,
            "earbud_refusal_cause" to cause.wire,
            "result" to result.wire,
        )
    }

    /** The silent earbud-refusal notification or its Microphone settings action was tapped (#656). */
    class EarbudGuidanceOpened(
        val cause: EarbudRefusalCause,
        val action: EarbudGuidanceAction,
    ) : AnalyticsEvent("earbud_guidance.opened") {
        override fun properties(): Map<String, Any?> = mapOf(
            "earbud_refusal_cause" to cause.wire,
            "action" to action.wire,
        )
    }
}
