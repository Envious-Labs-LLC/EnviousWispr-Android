package com.envi.wispr.ui

import com.envi.wispr.telemetry.AnalyticsEvent
import com.envi.wispr.telemetry.PayloadSanitizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Observability Contract + Drift Guard (#642 Track A): every `AccessibilityGuideActivity` exit maps to one
 * closed `onboarding.accessibility_guide` outcome, configuration changes and duplicate lifecycle callbacks
 * never double-emit, and `AccessibilityDisclosure` stays untouched.
 */
class AccessibilityGuideTelemetryTest {

    @Test
    fun everyGuidePhaseAndCompletionPairMapsToItsClosedOutcome() {
        val cases = listOf(
            Triple(GuidePhase.Disclosure, true, AccessibilityGuideOutcome.ALREADY_LIVE),
            Triple(GuidePhase.Disclosure, false, AccessibilityGuideOutcome.DECLINED_DISCLOSURE),
            Triple(GuidePhase.Ready(GuideHistory.NeverOpened), true, AccessibilityGuideOutcome.COMPLETED_LIVE),
            Triple(GuidePhase.Ready(GuideHistory.NeverOpened), false, AccessibilityGuideOutcome.LEFT_BEFORE_SETTINGS),
            Triple(GuidePhase.Ready(GuideHistory.Opened), true, AccessibilityGuideOutcome.COMPLETED_LIVE),
            Triple(GuidePhase.Ready(GuideHistory.Opened), false, AccessibilityGuideOutcome.RETURNED_UNGRANTED),
            Triple(GuidePhase.Launching(GuideHistory.NeverOpened), true, AccessibilityGuideOutcome.COMPLETED_LIVE),
            Triple(GuidePhase.Launching(GuideHistory.NeverOpened), false, AccessibilityGuideOutcome.LEFT_BEFORE_SETTINGS),
            Triple(GuidePhase.Launching(GuideHistory.Opened), true, AccessibilityGuideOutcome.COMPLETED_LIVE),
            Triple(GuidePhase.Launching(GuideHistory.Opened), false, AccessibilityGuideOutcome.RETURNED_UNGRANTED),
            Triple(GuidePhase.AwaitingSettings, true, AccessibilityGuideOutcome.COMPLETED_LIVE),
            Triple(GuidePhase.AwaitingSettings, false, AccessibilityGuideOutcome.RETURNED_UNGRANTED),
            Triple(GuidePhase.LaunchFailed(GuideHistory.NeverOpened), true, AccessibilityGuideOutcome.COMPLETED_LIVE),
            Triple(GuidePhase.LaunchFailed(GuideHistory.NeverOpened), false, AccessibilityGuideOutcome.SETTINGS_LAUNCH_FAILED),
            Triple(GuidePhase.LaunchFailed(GuideHistory.Opened), true, AccessibilityGuideOutcome.COMPLETED_LIVE),
            Triple(GuidePhase.LaunchFailed(GuideHistory.Opened), false, AccessibilityGuideOutcome.SETTINGS_LAUNCH_FAILED),
            Triple(GuidePhase.Complete, true, AccessibilityGuideOutcome.COMPLETED_LIVE),
            Triple(GuidePhase.Complete, false, AccessibilityGuideOutcome.COMPLETED_LIVE),
        )
        assertEquals(
            "all six outcome tokens are reachable",
            AccessibilityGuideOutcome.entries.toSet(),
            cases.map { it.third }.toSet(),
        )
        for ((phase, completed, expected) in cases) {
            assertEquals("phase=$phase completed=$completed", expected, accessibilityGuideOutcome(phase, completed))
        }
    }

    @Test
    fun guideSourceParsesClosedTokensFailClosedToOther() {
        for (source in AccessibilityGuideSource.entries) {
            assertEquals(source, AccessibilityGuideSource.fromWire(source.wire))
        }
        for (invalid in listOf(null, "", "ONBOARDING", "Permissions", "unknown", "user@example.com")) {
            assertEquals("invalid=$invalid", AccessibilityGuideSource.OTHER, AccessibilityGuideSource.fromWire(invalid))
        }
    }

    @Test
    fun reporterEmitsOncePerSessionAndSkipsBackgroundAndConfigChanges() {
        val captured = mutableListOf<Map<String, Any>>()
        val reporter = AccessibilityGuideReporter(
            capture = { captured += PayloadSanitizer.sanitizeProperties(it.properties()) },
        )
        var shortcutReads = 0

        // Going to Android Settings stops the activity without finishing: must NOT report or read shortcut.
        assertFalse(
            reporter.onActivityStoppingOrDestroying(
                isFinishing = false,
                isChangingConfigurations = false,
                source = AccessibilityGuideSource.ONBOARDING,
                phase = GuidePhase.AwaitingSettings,
                floatingGuide = true,
                shortcutOn = { shortcutReads++; true },
            ),
        )
        // Configuration change recreation: must NOT report or read shortcut.
        assertFalse(
            reporter.onActivityStoppingOrDestroying(
                isFinishing = true,
                isChangingConfigurations = true,
                source = AccessibilityGuideSource.ONBOARDING,
                phase = GuidePhase.Ready(GuideHistory.Opened),
                floatingGuide = true,
                shortcutOn = { shortcutReads++; true },
            ),
        )
        assertEquals(0, shortcutReads)
        assertEquals(emptyList<Map<String, Any>>(), captured)
        assertFalse(reporter.reported)

        // Real finish onStop emits once; subsequent onDestroy is a no-op and does not re-read shortcut.
        assertTrue(
            reporter.onActivityStoppingOrDestroying(
                isFinishing = true,
                isChangingConfigurations = false,
                source = AccessibilityGuideSource.ONBOARDING,
                phase = GuidePhase.Ready(GuideHistory.Opened),
                floatingGuide = true,
                shortcutOn = { shortcutReads++; true },
            ),
        )
        assertFalse(
            reporter.onActivityStoppingOrDestroying(
                isFinishing = true,
                isChangingConfigurations = false,
                source = AccessibilityGuideSource.ONBOARDING,
                phase = GuidePhase.Ready(GuideHistory.Opened),
                floatingGuide = true,
                shortcutOn = { shortcutReads++; true },
            ),
        )
        assertEquals(1, shortcutReads)
        assertTrue(reporter.reported)
        assertEquals(
            listOf(
                mapOf<String, Any>(
                    "guide_source" to "onboarding",
                    "guide_outcome" to "returned_ungranted",
                    "floating_guide" to true,
                    "a11y_shortcut_on" to true,
                ),
            ),
            captured,
        )
    }

    @Test
    fun restoredReportedFlagAndCompletionSuppressSubsequentEmitsAndNullShortcutIsOmitted() {
        val restoredCaptured = mutableListOf<AnalyticsEvent>()
        val restored = AccessibilityGuideReporter(capture = restoredCaptured::add, initiallyReported = true)
        assertFalse(
            restored.reportIfNeeded(
                source = AccessibilityGuideSource.PERMISSIONS,
                phase = GuidePhase.Disclosure,
                completed = true,
                floatingGuide = false,
                shortcutOn = null,
            ),
        )
        assertEquals(emptyList<AnalyticsEvent>(), restoredCaptured)

        val liveCaptured = mutableListOf<Map<String, Any>>()
        val live = AccessibilityGuideReporter(
            capture = { liveCaptured += PayloadSanitizer.sanitizeProperties(it.properties()) },
        )
        assertTrue(
            live.reportIfNeeded(
                source = AccessibilityGuideSource.PERMISSIONS,
                phase = GuidePhase.AwaitingSettings,
                completed = true,
                floatingGuide = false,
                shortcutOn = null,
            ),
        )
        assertFalse(
            live.onActivityStoppingOrDestroying(
                isFinishing = true,
                isChangingConfigurations = false,
                source = AccessibilityGuideSource.PERMISSIONS,
                phase = GuidePhase.Complete,
                floatingGuide = false,
                shortcutOn = { false },
            ),
        )
        assertEquals(
            listOf(
                mapOf<String, Any>(
                    "guide_source" to "permissions",
                    "guide_outcome" to "completed_live",
                    "floating_guide" to false,
                ),
            ),
            liveCaptured,
        )
    }

    @Test
    fun guideActivityWiresSingleEmitAcrossLifecycleAndLeavesDisclosureUntouched() {
        val file = File("src/main/java/com/envi/wispr/ui/AccessibilityGuideActivity.kt")
        val raw = file.readText()
        val code = codeOnly(listOf(file)).getValue(file)

        assertTrue(code.contains("outState.putString(KEY_SOURCE, source.wire)"))
        assertTrue(code.contains("outState.putBoolean(KEY_OUTCOME_REPORTED, ::guideReporter.isInitialized && guideReporter.reported)"))
        assertTrue(code.contains("guideReporter.reportIfNeeded("))
        assertTrue(code.contains("override fun onStop()"))
        assertTrue(code.contains("override fun onDestroy()"))
        assertTrue(code.contains("reportExitIfFinishing()"))

        // Play Accessibility disclosure policy check: prominent disclosure and both actions stay intact.
        val disclosure = raw.substringAfter("private fun AccessibilityDisclosure(").substringBefore("private data class GuideFrame")
        assertTrue(disclosure.contains("Let the bubble float\\nbeside your text box"))
        assertTrue(disclosure.contains("Field text and cursor position are processed on your phone. Field contents are not sent to Envious Labs."))
        assertTrue(disclosure.contains("You can turn this access off in Android Settings at any time."))
        assertTrue(disclosure.contains("Text(\"Agree\")"))
        assertTrue(disclosure.contains("Text(\"Not now\")"))
    }
}
