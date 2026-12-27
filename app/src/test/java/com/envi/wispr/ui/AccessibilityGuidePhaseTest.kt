package com.envi.wispr.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Drift guard (#476): the guide's saved phase and its recreation rules. When this fails, a recreated guide
 * relaunches Settings by itself or loses the user's place.
 */
class AccessibilityGuidePhaseTest {
    private val every = listOf(
        GuidePhase.Disclosure,
        GuidePhase.Ready(GuideHistory.NeverOpened), GuidePhase.Ready(GuideHistory.Opened),
        GuidePhase.Launching(GuideHistory.NeverOpened), GuidePhase.Launching(GuideHistory.Opened),
        GuidePhase.AwaitingSettings,
        GuidePhase.LaunchFailed(GuideHistory.NeverOpened), GuidePhase.LaunchFailed(GuideHistory.Opened),
        GuidePhase.Complete,
    )

    @Test fun everyPhaseSurvivesSaving() {
        every.forEach { assertEquals(it, GuidePhase.decode(GuidePhase.encode(it))) }
    }

    @Test fun unknownSavedValuesStartFresh() {
        listOf(null, "", "ready", "ready:sometimes", "launching:", "pip").forEach { assertNull(it, GuidePhase.decode(it)) }
    }

    @Test fun aHandOffInFlightIsNotRepeatedAfterRecreation() {
        assertEquals(GuidePhase.Ready(GuideHistory.NeverOpened), GuidePhase.restored(GuidePhase.Launching(GuideHistory.NeverOpened)))
        assertEquals(GuidePhase.Ready(GuideHistory.Opened), GuidePhase.restored(GuidePhase.Launching(GuideHistory.Opened)))
        every.filter { it !is GuidePhase.Launching }.forEach { assertEquals(it, GuidePhase.restored(it)) }
    }

    @Test fun comingBackFromSettingsOffersSettingsAgain() {
        assertEquals(GuidePhase.Ready(GuideHistory.Opened), GuidePhase.returned(GuidePhase.AwaitingSettings))
        every.filter { it != GuidePhase.AwaitingSettings }.forEach { assertEquals(it, GuidePhase.returned(it)) }
    }

    @Test fun guideActivityRefreshesEntryAcrossLiveObservationResumeAndNewIntent() {
        val file = File("src/main/java/com/envi/wispr/ui/AccessibilityGuideActivity.kt")
        val code = codeOnly(listOf(file)).getValue(file)
        assertTrue("must observe AutoPasteReadiness.observe while STARTED", code.contains("AutoPasteReadiness.observe("))
        assertTrue("must observe AccessibilityPermission.changes", code.contains("AccessibilityPermission.changes(applicationContext)"))
        assertTrue("must observe PasteAccessibilityService.lifecycle.current", code.contains("PasteAccessibilityService.lifecycle.current"))
        assertTrue("singleTask re-entry must override onNewIntent", code.contains("override fun onNewIntent(intent: Intent)"))
        assertTrue("onNewIntent must refresh availability", code.substringAfter("override fun onNewIntent").substringBefore("override fun onResume").contains("applyAvailability(availability())"))
        assertTrue("onResume must refresh availability", code.substringAfter("override fun onResume").substringBefore("override fun onSaveInstanceState").contains("applyAvailability(availability())"))
        assertTrue("instruction step counter must reset when entry changes", code.contains("remember(entry) { mutableIntStateOf(0) }"))
    }
}
