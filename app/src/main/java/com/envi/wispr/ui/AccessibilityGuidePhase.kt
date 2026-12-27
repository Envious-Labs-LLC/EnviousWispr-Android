package com.envi.wispr.ui

import com.envi.wispr.telemetry.AnalyticsEvent

/** Where an [AccessibilityGuideActivity] session started (#642); closed tokens for PostHog. */
internal enum class AccessibilityGuideSource(val wire: String) {
    ONBOARDING("onboarding"),
    PERMISSIONS("permissions"),
    OTHER("other"),
    ;

    companion object {
        const val EXTRA_SOURCE = "com.envi.wispr.extra.ACCESSIBILITY_GUIDE_SOURCE"

        fun fromWire(raw: String?): AccessibilityGuideSource =
            entries.firstOrNull { it.wire == raw } ?: OTHER
    }
}

/** How far an [AccessibilityGuideActivity] session got before finishing or completing (#642). */
internal enum class AccessibilityGuideOutcome(val wire: String) {
    ALREADY_LIVE("already_live"),
    DECLINED_DISCLOSURE("declined_disclosure"),
    LEFT_BEFORE_SETTINGS("left_before_settings"),
    SETTINGS_LAUNCH_FAILED("settings_launch_failed"),
    RETURNED_UNGRANTED("returned_ungranted"),
    COMPLETED_LIVE("completed_live"),
}

/** Maps a guide session's final [phase] and whether auto-paste became live ([completed]) to one closed outcome (#642). */
internal fun accessibilityGuideOutcome(phase: GuidePhase, completed: Boolean): AccessibilityGuideOutcome = when (phase) {
    GuidePhase.Disclosure ->
        if (completed) AccessibilityGuideOutcome.ALREADY_LIVE
        else AccessibilityGuideOutcome.DECLINED_DISCLOSURE
    is GuidePhase.Ready -> if (completed) {
        AccessibilityGuideOutcome.COMPLETED_LIVE
    } else when (phase.history) {
        GuideHistory.NeverOpened -> AccessibilityGuideOutcome.LEFT_BEFORE_SETTINGS
        GuideHistory.Opened -> AccessibilityGuideOutcome.RETURNED_UNGRANTED
    }
    is GuidePhase.Launching -> if (completed) {
        AccessibilityGuideOutcome.COMPLETED_LIVE
    } else when (phase.history) {
        GuideHistory.NeverOpened -> AccessibilityGuideOutcome.LEFT_BEFORE_SETTINGS
        GuideHistory.Opened -> AccessibilityGuideOutcome.RETURNED_UNGRANTED
    }
    GuidePhase.AwaitingSettings ->
        if (completed) AccessibilityGuideOutcome.COMPLETED_LIVE
        else AccessibilityGuideOutcome.RETURNED_UNGRANTED
    is GuidePhase.LaunchFailed ->
        if (completed) AccessibilityGuideOutcome.COMPLETED_LIVE
        else AccessibilityGuideOutcome.SETTINGS_LAUNCH_FAILED
    GuidePhase.Complete -> AccessibilityGuideOutcome.COMPLETED_LIVE
}

/**
 * Single-emit session reporter for `onboarding.accessibility_guide` (#642). Restoring [initiallyReported]
 * from `savedInstanceState` guarantees configuration changes and lifecycle retries never double-emit.
 */
internal class AccessibilityGuideReporter(
    private val capture: (AnalyticsEvent) -> Unit,
    initiallyReported: Boolean = false,
) {
    var reported: Boolean = initiallyReported
        private set

    fun reportIfNeeded(
        source: AccessibilityGuideSource,
        phase: GuidePhase,
        completed: Boolean,
        floatingGuide: Boolean,
        shortcutOn: Boolean?,
    ): Boolean {
        if (reported) return false
        reported = true
        capture(
            AnalyticsEvent.OnboardingAccessibilityGuide(
                source = source,
                outcome = accessibilityGuideOutcome(phase, completed),
                floatingGuide = floatingGuide,
                shortcutOn = shortcutOn,
            ),
        )
        return true
    }

    fun onActivityStoppingOrDestroying(
        isFinishing: Boolean,
        isChangingConfigurations: Boolean,
        source: AccessibilityGuideSource,
        phase: GuidePhase,
        floatingGuide: Boolean,
        shortcutOn: () -> Boolean?,
    ): Boolean {
        if (!isFinishing || isChangingConfigurations || reported) return false
        return reportIfNeeded(
            source = source,
            phase = phase,
            completed = false,
            floatingGuide = floatingGuide,
            shortcutOn = shortcutOn(),
        )
    }
}

/** Whether this guide session has handed the user to Android Settings yet; selects the button copy only. */
internal sealed interface GuideHistory {
    data object NeverOpened : GuideHistory
    data object Opened : GuideHistory
}

/**
 * Where the accessibility guide is (#476). One value instead of `agreed`/`launchFailed` flags, so a state such
 * as "Settings opened before consent" cannot be represented. Permission and binding are observed separately
 * through `AutoPasteReadiness`; they are not phase fields.
 */
internal sealed interface GuidePhase {
    /** The prominent disclosure, before consent. */
    data object Disclosure : GuidePhase

    /** Consent given; the guide is on screen with Open Settings as its primary action. */
    data class Ready(val history: GuideHistory) : GuidePhase

    /** Open Settings was tapped and the hand-off is in progress. Transient: never restored as is. */
    data class Launching(val history: GuideHistory) : GuidePhase

    /** Android Settings is in front of the guide. */
    data object AwaitingSettings : GuidePhase

    /** Android Settings could not be opened. */
    data class LaunchFailed(val history: GuideHistory) : GuidePhase

    /** Auto-paste is live; the guide closes. */
    data object Complete : GuidePhase

    companion object {
        /** The phase a recreated guide resumes in. A hand-off in flight is not repeated by itself. */
        fun restored(saved: GuidePhase): GuidePhase = when (saved) {
            is Launching -> Ready(saved.history)
            Disclosure, is Ready, AwaitingSettings, is LaunchFailed, Complete -> saved
        }

        /** The phase after the user comes back to the guide while auto-paste is still not live. */
        fun returned(current: GuidePhase): GuidePhase = when (current) {
            AwaitingSettings -> Ready(GuideHistory.Opened)
            Disclosure, is Ready, is Launching, is LaunchFailed, Complete -> current
        }

        fun encode(phase: GuidePhase): String = when (phase) {
            Disclosure -> "disclosure"
            is Ready -> "ready:" + encode(phase.history)
            is Launching -> "launching:" + encode(phase.history)
            AwaitingSettings -> "awaiting"
            is LaunchFailed -> "failed:" + encode(phase.history)
            Complete -> "complete"
        }

        /** Null for anything this build did not write, which the caller treats as a fresh start. */
        fun decode(value: String?): GuidePhase? {
            val parts = value?.split(':') ?: return null
            val history = parts.getOrNull(1)?.let(::decodeHistory)
            return when (parts[0]) {
                "disclosure" -> Disclosure
                "ready" -> history?.let(::Ready)
                "launching" -> history?.let(::Launching)
                "awaiting" -> AwaitingSettings
                "failed" -> history?.let(::LaunchFailed)
                "complete" -> Complete
                else -> null
            }
        }

        private fun encode(history: GuideHistory): String = when (history) {
            GuideHistory.NeverOpened -> "never"
            GuideHistory.Opened -> "opened"
        }

        private fun decodeHistory(value: String): GuideHistory? = when (value) {
            "never" -> GuideHistory.NeverOpened
            "opened" -> GuideHistory.Opened
            else -> null
        }
    }
}
