package com.envi.wispr.ui

import com.envi.wispr.polish.PolishPolicy
import com.envi.wispr.polish.S1ControlSettings
import com.envi.wispr.settings.AppPreferencesState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Harness Contract with the coordinator's DECISIONS (#621, #639, Google Play memory limits). With Memory saver on a
 * local-polish take never warms polish at connect and lets speech go before its polish request, so the speech and polish
 * models are never loaded together. With it off, polish loads while the user speaks and speech stays. The answer is the
 * take's own, frozen at its start. When this fails, a small phone holds both heavy models at once, or everyone else waits
 * for a load on each dictation. The device run owns the real memory numbers; `MemorySaverTest` owns who gets which.
 * REVERT: drop the `releaseSpeech` block in `onResult` (first row red); always warm at connect, or drop the load
 * before the request in `TakePolishController.prepare` (first row red: two warm-ups, or none); always release in
 * `onResult` (fast row red); read the live settings instead of the frozen take (mid-take rows red).
 */
class OneHeavyModelAtATimeTest {
    private val rig = DictationSessionRig()

    @After
    fun tearDown() = rig.close()

    private fun memorySaver(on: Boolean) {
        rig.preferenceStates.value = AppPreferencesState(memorySaverChoice = on)
    }

    /** Changes the switch and returns once the settings reader holds it, so a live reread would see the new value. */
    private fun memorySaverMidTake(on: Boolean) {
        memorySaver(on)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (runBlocking { rig.preferencesSource.awaitAnswers(0) }.settings.memorySaver != on) {
            check(System.nanoTime() < deadline) { "the settings reader never saw memorySaver=$on" }
            Thread.sleep(5)
        }
    }

    private fun dictate(text: String = "hello world", beforeTranscript: () -> Unit = {}) {
        val coordinator = rig.coordinator()
        coordinator.onCreated()
        rig.command(coordinator, DictationSessionService.ACTION_START)
        rig.surface.awaitShown()
        rig.command(coordinator, DictationSessionService.ACTION_STOP)
        val request = rig.speech.awaitRequest()
        beforeTranscript()
        request.onResult(text)
        rig.polish.awaitRequest { "log: ${rig.log.lines}" }
    }

    private fun releasedBeforePolish(): Boolean = rig.timeline.contains("releaseSpeech")

    @Test fun memorySaverReleasesSpeechThenLoadsLocalPolish() {
        memorySaver(on = true)
        rig.polishPolicy = PolishPolicy.LocalS1(S1ControlSettings.DEFAULT)
        rig.polish.onWarmUp = { rig.timeline += "polishWarmUp" }
        dictate()
        assertTrue("speech is released before the polish request", releasedBeforePolish())
        val release = rig.timeline.indexOf("releaseSpeech")
        val warm = rig.timeline.indexOf("polishWarmUp")
        assertTrue("speech lets go before local polish loads: ${rig.timeline}", release in 0 until warm)
        val hold = rig.timeline.indexOf("holdReleasedForPolish")
        assertTrue("the application hold lets go before local polish loads: ${rig.timeline}", hold in 0 until warm)
        assertEquals(1, rig.host.speechHold.count { it.startsWith("releasedForPolish:") })
        assertTrue(rig.log.lines.any { "Polish warm-up skipped" in it })
        // Not at connect: once, at the request's own turn, after speech let go; without it the engine answers not ready.
        assertEquals(1, rig.polish.warmed.count { it is PolishPolicy.LocalS1 })
    }

    @Test fun memorySaverOffKeepsSpeechLoadedAndWarmsLocalPolish() {
        rig.polishPolicy = PolishPolicy.LocalS1(S1ControlSettings.DEFAULT)
        memorySaver(on = false)
        dictate()
        assertTrue("the warm-up ran", rig.polish.warmUpCompleted.await(5, TimeUnit.SECONDS))
        assertFalse(releasedBeforePolish())
        assertTrue(rig.host.speechHold.none { it.startsWith("releasedForPolish:") })
        assertEquals(1, rig.polish.warmed.count { it is PolishPolicy.LocalS1 })
    }

    @Test fun aSwitchTurnedOnMidTakeLeavesThatTakeFast() {
        rig.polishPolicy = PolishPolicy.LocalS1(S1ControlSettings.DEFAULT)
        memorySaver(on = false)
        dictate { memorySaverMidTake(on = true) }
        assertTrue("the warm-up ran", rig.polish.warmUpCompleted.await(5, TimeUnit.SECONDS))
        assertFalse(releasedBeforePolish())
        assertEquals(1, rig.polish.warmed.count { it is PolishPolicy.LocalS1 })
    }

    @Test fun aSwitchTurnedOffMidTakeStillReleasesSpeechForThatTake() {
        rig.polishPolicy = PolishPolicy.LocalS1(S1ControlSettings.DEFAULT)
        memorySaver(on = true)
        dictate { memorySaverMidTake(on = false) }
        assertTrue(releasedBeforePolish())
        assertEquals(1, rig.host.speechHold.count { it.startsWith("releasedForPolish:") })
        assertEquals(1, rig.polish.warmed.count { it is PolishPolicy.LocalS1 })
    }

    @Test fun memorySaverKeepsSpeechWhenPolishIsNotLocal() {
        memorySaver(on = true)
        dictate()
        assertTrue("the warm-up ran", rig.polish.warmUpCompleted.await(5, TimeUnit.SECONDS))
        assertFalse(releasedBeforePolish())
        assertTrue(rig.host.speechHold.none { it.startsWith("releasedForPolish:") })
    }
}
