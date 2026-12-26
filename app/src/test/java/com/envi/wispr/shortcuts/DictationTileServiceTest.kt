package com.envi.wispr.shortcuts

import android.service.quicksettings.Tile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Product Outcome + Drift Guard (Wave 2 Entry-Points Audit F-03):
 *
 * - Product Outcome rows cover the full `Phase × TileAffordance × isLocked` click matrix:
 *   when these fail, tapping "Tap to stop" right after a take ends crashes the app or starts a surprise
 *   recording, or tapping the tile on a locked screen opens the microphone without unlocking first.
 * - Drift Guard rows pin `ACTION_STOP` (never `ACTION_TOGGLE`), `InternalVoiceLauncherActivity`
 *   (never exported `VoiceInputActivity`), `EXTRA_START`, and `isLocked` / `unlockAndRun` wiring.
 */
class DictationTileServiceTest {

    private val tileSource = File("src/main/java/com/envi/wispr/shortcuts/DictationTileService.kt").readText()

    private class Harness(
        var phase: DictationSurfaceState.Phase,
        var locked: Boolean,
        var stopFailure: Throwable? = null,
        var unlockFailure: Throwable? = null,
        var launchFailure: Throwable? = null,
    ) {
        val events = mutableListOf<String>()
        var pendingUnlock: Runnable? = null

        fun click(affordance: TileAffordance) {
            handleDictationTileClick(
                affordance = affordance,
                readPhase = { phase },
                isLocked = { locked },
                syncTile = { synced -> events += "sync:${synced.name}" },
                stopActive = {
                    events += "stop"
                    stopFailure?.let { throw it }
                },
                unlockAndRun = { runnable ->
                    events += "unlock"
                    unlockFailure?.let { throw it }
                    pendingUnlock = runnable
                },
                launchStart = {
                    events += "launch"
                    launchFailure?.let { throw it }
                },
                onError = { _, error -> events += "error:${error.javaClass.simpleName}" },
            )
        }
    }

    @Test
    fun readTileAffordanceMapsEveryPublishedTileState() {
        assertEquals(TileAffordance.START, readTileAffordance(Tile.STATE_INACTIVE, SUBTITLE_IDLE))
        assertEquals(TileAffordance.STOP, readTileAffordance(Tile.STATE_ACTIVE, SUBTITLE_LISTENING))
        assertEquals(TileAffordance.STOP, readTileAffordance(Tile.STATE_ACTIVE, null))
        assertEquals(TileAffordance.PROCESSING, readTileAffordance(Tile.STATE_ACTIVE, SUBTITLE_PROCESSING))
        assertEquals(TileAffordance.UNAVAILABLE, readTileAffordance(Tile.STATE_UNAVAILABLE, null))
        assertEquals(TileAffordance.UNAVAILABLE, readTileAffordance(null, null))
    }

    @Test
    fun processingIgnoresClickWhetherUnlockedOrLocked() {
        for (locked in listOf(false, true)) {
            for (affordance in TileAffordance.entries) {
                val harness = Harness(phase = DictationSurfaceState.Phase.PROCESSING, locked = locked)
                harness.click(affordance)
                assertEquals(
                    "PROCESSING (locked=$locked, affordance=$affordance) must only sync tile",
                    listOf("sync:PROCESSING"),
                    harness.events,
                )
            }
        }
    }

    @Test
    fun listeningSendsStopImmediatelyWhetherUnlockedOrLockedAndCatchesStartServiceFailure() {
        for (locked in listOf(false, true)) {
            val harness = Harness(phase = DictationSurfaceState.Phase.LISTENING, locked = locked)
            harness.click(TileAffordance.STOP)
            assertEquals("LISTENING (locked=$locked) must send STOP immediately", listOf("stop"), harness.events)
        }

        val failing = Harness(
            phase = DictationSurfaceState.Phase.LISTENING,
            locked = false,
            stopFailure = IllegalStateException("BackgroundServiceStartNotAllowedException"),
        )
        failing.click(TileAffordance.STOP)
        assertEquals(listOf("stop", "error:IllegalStateException"), failing.events)
    }

    @Test
    fun tappingStaleStopAffordanceWhenLivePhaseAlreadyIdleSendsStopAndNeverStartsNewTake() {
        for (locked in listOf(false, true)) {
            val harness = Harness(phase = DictationSurfaceState.Phase.IDLE, locked = locked)
            harness.click(TileAffordance.STOP)
            assertEquals(
                "stale STOP tile at IDLE (locked=$locked) must stop + sync IDLE and never launch",
                listOf("stop", "sync:IDLE"),
                harness.events,
            )
        }

        val failing = Harness(
            phase = DictationSurfaceState.Phase.IDLE,
            locked = false,
            stopFailure = IllegalStateException("service stopped"),
        )
        failing.click(TileAffordance.STOP)
        assertEquals(listOf("stop", "error:IllegalStateException", "sync:IDLE"), failing.events)
    }

    @Test
    fun tappingStaleProcessingOrUnavailableTileAtIdleRefreshesWithoutStarting() {
        for (affordance in listOf(TileAffordance.PROCESSING, TileAffordance.UNAVAILABLE)) {
            val harness = Harness(phase = DictationSurfaceState.Phase.IDLE, locked = false)
            harness.click(affordance)
            assertEquals(listOf("sync:IDLE"), harness.events)
        }
    }

    @Test
    fun idleStartUnlockedLaunchesDirectlyAndIsolatesLaunchFailure() {
        val harness = Harness(phase = DictationSurfaceState.Phase.IDLE, locked = false)
        harness.click(TileAffordance.START)
        assertEquals(listOf("launch"), harness.events)

        val failing = Harness(
            phase = DictationSurfaceState.Phase.IDLE,
            locked = false,
            launchFailure = RuntimeException("binder dead"),
        )
        failing.click(TileAffordance.START)
        assertEquals(listOf("launch", "error:RuntimeException"), failing.events)
    }

    @Test
    fun idleStartLockedRequiresUnlockAndRevalidatesStateAfterUnlock() {
        // 1. Cancelled unlock: runnable never invoked -> never launches behind lock screen.
        val cancelled = Harness(phase = DictationSurfaceState.Phase.IDLE, locked = true)
        cancelled.click(TileAffordance.START)
        assertEquals(listOf("unlock"), cancelled.events)

        // 2. Successful unlock while still IDLE -> launches.
        val unlocked = Harness(phase = DictationSurfaceState.Phase.IDLE, locked = true)
        unlocked.click(TileAffordance.START)
        unlocked.locked = false
        unlocked.pendingUnlock!!.run()
        assertEquals(listOf("unlock", "launch"), unlocked.events)

        // 3. Another trigger started a take before unlock completed -> does NOT launch.
        val startedElsewhere = Harness(phase = DictationSurfaceState.Phase.IDLE, locked = true)
        startedElsewhere.click(TileAffordance.START)
        startedElsewhere.locked = false
        startedElsewhere.phase = DictationSurfaceState.Phase.LISTENING
        startedElsewhere.pendingUnlock!!.run()
        assertEquals(listOf("unlock"), startedElsewhere.events)

        // 4. Phone still locked when runnable fires -> does NOT launch.
        val stillLocked = Harness(phase = DictationSurfaceState.Phase.IDLE, locked = true)
        stillLocked.click(TileAffordance.START)
        stillLocked.pendingUnlock!!.run()
        assertEquals(listOf("unlock"), stillLocked.events)

        // 5. unlockAndRun throwing -> caught and reported without crashing.
        val unlockThrows = Harness(
            phase = DictationSurfaceState.Phase.IDLE,
            locked = true,
            unlockFailure = IllegalStateException("tile detached"),
        )
        unlockThrows.click(TileAffordance.START)
        assertEquals(listOf("unlock", "error:IllegalStateException"), unlockThrows.events)

        // 6. Launch throwing inside unlock callback -> caught and reported without crashing.
        val postUnlockLaunchThrows = Harness(
            phase = DictationSurfaceState.Phase.IDLE,
            locked = true,
            launchFailure = IllegalStateException("collapsed"),
        )
        postUnlockLaunchThrows.click(TileAffordance.START)
        postUnlockLaunchThrows.locked = false
        postUnlockLaunchThrows.pendingUnlock!!.run()
        assertEquals(listOf("unlock", "launch", "error:IllegalStateException"), postUnlockLaunchThrows.events)
    }

    @Test
    fun tileServiceWiringUsesActionStopInternalLauncherAndUnlockGate() {
        assertTrue(tileSource.contains("DictationSessionService.ACTION_STOP"))
        assertFalse("DictationTileService must not send ACTION_TOGGLE", tileSource.contains("ACTION_TOGGLE"))
        assertTrue(tileSource.contains("Intent(this, InternalVoiceLauncherActivity::class.java)"))
        assertTrue(tileSource.contains("InternalVoiceLauncherActivity.EXTRA_START, true"))
        assertTrue(tileSource.contains("InternalVoiceLauncherActivity.EXTRA_TRIGGER_SOURCE, TriggerSource.TILE.wire"))
        assertFalse("DictationTileService must not target exported VoiceInputActivity", tileSource.contains("VoiceInputActivity"))
        assertTrue(tileSource.contains("isLocked = { isLocked }"))
        assertTrue(tileSource.contains("unlockAndRun(runnable)"))
    }
}
