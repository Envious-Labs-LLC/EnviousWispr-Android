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
 * - Product Outcome rows cover the full `Phase × TileAffordance × isLocked` click matrix AND the real
 *   Android `ACTIVE_TILE` callback sequence (`onStartListening` -> `onClick` -> `onStopListening`):
 *   when these fail, tapping "Tap to stop" or "Working locally" right after a take ends crashes the app
 *   or starts a surprise recording after `onStartListening` overwrote the local `Tile` object, or
 *   tapping the tile on a locked screen opens the microphone without unlocking first.
 * - Drift Guard rows pin `ACTION_STOP` (never `ACTION_TOGGLE`), `InternalVoiceLauncherActivity`
 *   (never exported `VoiceInputActivity`), `EXTRA_START`, `onStopListening`, and `isLocked` /
 *   `unlockAndRun` wiring.
 */
class DictationTileServiceTest {

    private val tileSource = File("src/main/java/com/envi/wispr/shortcuts/DictationTileService.kt").readText()

    private class TileHarness(
        var tileState: Int? = Tile.STATE_INACTIVE,
        var tileSubtitle: CharSequence? = SUBTITLE_IDLE,
        var phase: DictationSurfaceState.Phase = DictationSurfaceState.Phase.IDLE,
        var locked: Boolean = false,
        var stopFailure: Throwable? = null,
        var unlockFailure: Throwable? = null,
        var launchFailure: Throwable? = null,
    ) {
        val session = DictationTileSessionState()
        val events = mutableListOf<String>()
        var pendingUnlock: Runnable? = null

        private fun syncTile(newPhase: DictationSurfaceState.Phase) {
            events += "sync:${newPhase.name}"
            tileState = when (newPhase) {
                DictationSurfaceState.Phase.IDLE -> Tile.STATE_INACTIVE
                DictationSurfaceState.Phase.LISTENING,
                DictationSurfaceState.Phase.PROCESSING,
                -> Tile.STATE_ACTIVE
            }
            tileSubtitle = when (newPhase) {
                DictationSurfaceState.Phase.IDLE -> SUBTITLE_IDLE
                DictationSurfaceState.Phase.LISTENING -> SUBTITLE_LISTENING
                DictationSurfaceState.Phase.PROCESSING -> SUBTITLE_PROCESSING
            }
        }

        fun startListening() {
            session.onStartListening(
                priorAffordance = readTileAffordance(tileState, tileSubtitle),
                livePhase = phase,
                syncTile = ::syncTile,
            )
        }

        fun stopListening() {
            session.onStopListening()
        }

        fun click() {
            session.onClick(
                currentTileAffordance = readTileAffordance(tileState, tileSubtitle),
                readPhase = { phase },
                isLocked = { locked },
                syncTile = ::syncTile,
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
    fun activeTileRebindDeliveringOnStartListeningBeforeOnClickNeverTurnsStopOrProcessingTapIntoStart() {
        // Reproduces Android 13-17 TileLifecycleManager ACTIVE_TILE order:
        // SystemUI shows "Tap to stop" (STATE_ACTIVE) while session just ended to IDLE; user taps Stop;
        // SystemUI calls onStartListening() (which updates Tile to STATE_INACTIVE / "Tap to dictate"),
        // then immediately calls onClick() for that same tap. Zero new takes may start.
        for (staleSubtitle in listOf(SUBTITLE_LISTENING, SUBTITLE_PROCESSING)) {
            for (locked in listOf(false, true)) {
                val harness = TileHarness(
                    tileState = Tile.STATE_ACTIVE,
                    tileSubtitle = staleSubtitle,
                    phase = DictationSurfaceState.Phase.IDLE,
                    locked = locked,
                )
                harness.startListening()
                assertEquals(Tile.STATE_INACTIVE, harness.tileState)
                assertEquals(SUBTITLE_IDLE, harness.tileSubtitle)

                harness.click()
                assertEquals(
                    "onStartListening->onClick after stale $staleSubtitle (locked=$locked) must only sync IDLE and never launch",
                    listOf("sync:IDLE", "sync:IDLE"),
                    harness.events,
                )
            }
        }
    }

    @Test
    fun aSubsequentTapAfterRefreshCompletedStartsDictationNormally() {
        // 1. Background requestListeningState refresh updates stale STOP tile to IDLE, then unbinds.
        val harness = TileHarness(
            tileState = Tile.STATE_ACTIVE,
            tileSubtitle = SUBTITLE_LISTENING,
            phase = DictationSurfaceState.Phase.IDLE,
            locked = false,
        )
        harness.startListening()
        harness.stopListening()
        harness.events.clear()

        // 2. Later, user intentionally taps the visibly redrawn "Tap to dictate" tile.
        harness.startListening()
        harness.click()
        assertEquals(listOf("sync:IDLE", "launch"), harness.events)
    }

    @Test
    fun aSecondClickInTheSameOpenShadeAfterAbsorbingStaleStopStartsNormally() {
        val harness = TileHarness(
            tileState = Tile.STATE_ACTIVE,
            tileSubtitle = SUBTITLE_LISTENING,
            phase = DictationSurfaceState.Phase.IDLE,
            locked = false,
        )
        harness.startListening()
        harness.click() // absorbs stale Stop tap
        harness.events.clear()

        harness.click() // user now intentionally taps "Tap to dictate"
        assertEquals(listOf("launch"), harness.events)
    }

    @Test
    fun processingIgnoresClickWhetherUnlockedOrLocked() {
        for (locked in listOf(false, true)) {
            for ((state, subtitle) in listOf(
                Tile.STATE_INACTIVE to SUBTITLE_IDLE,
                Tile.STATE_ACTIVE to SUBTITLE_LISTENING,
                Tile.STATE_ACTIVE to SUBTITLE_PROCESSING,
                Tile.STATE_UNAVAILABLE to null,
            )) {
                val harness = TileHarness(
                    tileState = state,
                    tileSubtitle = subtitle,
                    phase = DictationSurfaceState.Phase.PROCESSING,
                    locked = locked,
                )
                harness.click()
                assertEquals(
                    "PROCESSING (locked=$locked, state=$state) must only sync tile",
                    listOf("sync:PROCESSING"),
                    harness.events,
                )
            }
        }
    }

    @Test
    fun listeningSendsStopImmediatelyWhetherUnlockedOrLockedAndCatchesStartServiceFailure() {
        for (locked in listOf(false, true)) {
            val harness = TileHarness(
                tileState = Tile.STATE_ACTIVE,
                tileSubtitle = SUBTITLE_LISTENING,
                phase = DictationSurfaceState.Phase.LISTENING,
                locked = locked,
            )
            harness.startListening()
            harness.events.clear()
            harness.click()
            assertEquals("LISTENING (locked=$locked) must send STOP immediately", listOf("stop"), harness.events)
        }

        val failing = TileHarness(
            tileState = Tile.STATE_ACTIVE,
            tileSubtitle = SUBTITLE_LISTENING,
            phase = DictationSurfaceState.Phase.LISTENING,
            locked = false,
            stopFailure = IllegalStateException("BackgroundServiceStartNotAllowedException"),
        )
        failing.click()
        assertEquals(listOf("stop", "error:IllegalStateException"), failing.events)
    }

    @Test
    fun tappingStaleStopOrProcessingOrUnavailableTileWithoutPriorRefreshRefreshesWithoutStarting() {
        for ((state, subtitle) in listOf(
            Tile.STATE_ACTIVE to SUBTITLE_LISTENING,
            Tile.STATE_ACTIVE to SUBTITLE_PROCESSING,
            Tile.STATE_UNAVAILABLE to null,
            null to null,
        )) {
            for (locked in listOf(false, true)) {
                val harness = TileHarness(
                    tileState = state,
                    tileSubtitle = subtitle,
                    phase = DictationSurfaceState.Phase.IDLE,
                    locked = locked,
                )
                harness.click()
                assertEquals(
                    "stale non-start tile (state=$state, subtitle=$subtitle, locked=$locked) must sync IDLE only",
                    listOf("sync:IDLE"),
                    harness.events,
                )
            }
        }
    }

    @Test
    fun idleStartUnlockedLaunchesDirectlyAndIsolatesLaunchFailure() {
        val harness = TileHarness(phase = DictationSurfaceState.Phase.IDLE, locked = false)
        harness.click()
        assertEquals(listOf("launch"), harness.events)

        val failing = TileHarness(
            phase = DictationSurfaceState.Phase.IDLE,
            locked = false,
            launchFailure = RuntimeException("binder dead"),
        )
        failing.click()
        assertEquals(listOf("launch", "error:RuntimeException"), failing.events)
    }

    @Test
    fun idleStartLockedRequiresUnlockAndRevalidatesStateAfterUnlock() {
        // 1. Cancelled unlock: runnable never invoked -> never launches behind lock screen.
        val cancelled = TileHarness(phase = DictationSurfaceState.Phase.IDLE, locked = true)
        cancelled.click()
        assertEquals(listOf("unlock"), cancelled.events)

        // 2. Successful unlock while still IDLE -> launches.
        val unlocked = TileHarness(phase = DictationSurfaceState.Phase.IDLE, locked = true)
        unlocked.click()
        unlocked.locked = false
        unlocked.pendingUnlock!!.run()
        assertEquals(listOf("unlock", "launch"), unlocked.events)

        // 3. Another trigger started a take before unlock completed -> does NOT launch.
        val startedElsewhere = TileHarness(phase = DictationSurfaceState.Phase.IDLE, locked = true)
        startedElsewhere.click()
        startedElsewhere.locked = false
        startedElsewhere.phase = DictationSurfaceState.Phase.LISTENING
        startedElsewhere.pendingUnlock!!.run()
        assertEquals(listOf("unlock"), startedElsewhere.events)

        // 4. Phone still locked when runnable fires -> does NOT launch.
        val stillLocked = TileHarness(phase = DictationSurfaceState.Phase.IDLE, locked = true)
        stillLocked.click()
        stillLocked.pendingUnlock!!.run()
        assertEquals(listOf("unlock"), stillLocked.events)

        // 5. unlockAndRun throwing -> caught and reported without crashing.
        val unlockThrows = TileHarness(
            phase = DictationSurfaceState.Phase.IDLE,
            locked = true,
            unlockFailure = IllegalStateException("tile detached"),
        )
        unlockThrows.click()
        assertEquals(listOf("unlock", "error:IllegalStateException"), unlockThrows.events)

        // 6. Launch throwing inside unlock callback -> caught and reported without crashing.
        val postUnlockLaunchThrows = TileHarness(
            phase = DictationSurfaceState.Phase.IDLE,
            locked = true,
            launchFailure = IllegalStateException("collapsed"),
        )
        postUnlockLaunchThrows.click()
        postUnlockLaunchThrows.locked = false
        postUnlockLaunchThrows.pendingUnlock!!.run()
        assertEquals(listOf("unlock", "launch", "error:IllegalStateException"), postUnlockLaunchThrows.events)
    }

    @Test
    fun tileServiceWiringUsesSingleActionStopInternalLauncherSessionStateAndUnlockGate() {
        val handleBody = tileSource.substringAfter("internal fun handleDictationTileClick(").substringBefore("class DictationTileService")
        assertEquals("exactly one stopActive() call in handleDictationTileClick", 1, Regex("""\bstopActive\(\)""").findAll(handleBody).count())
        assertEquals(
            "exactly one ACTION_STOP sendCommand in DictationTileService",
            1,
            Regex("""DictationSessionService\.sendCommand\(this,\s*DictationSessionService\.ACTION_STOP\)""").findAll(tileSource).count(),
        )
        assertFalse("DictationTileService must not send ACTION_TOGGLE", tileSource.contains("ACTION_TOGGLE"))
        assertTrue(tileSource.contains("Intent(this, InternalVoiceLauncherActivity::class.java)"))
        assertTrue(tileSource.contains("InternalVoiceLauncherActivity.EXTRA_START, true"))
        assertTrue(tileSource.contains("InternalVoiceLauncherActivity.EXTRA_TRIGGER_SOURCE, TriggerSource.TILE.wire"))
        assertFalse("DictationTileService must not target exported VoiceInputActivity", tileSource.contains("VoiceInputActivity"))
        assertTrue(tileSource.contains("override fun onStopListening()"))
        assertTrue(tileSource.contains("sessionState.onStartListening("))
        assertTrue(tileSource.contains("sessionState.onStopListening()"))
        assertTrue(tileSource.contains("sessionState.onClick("))
        assertTrue(tileSource.contains("isLocked = { isLocked }"))
        assertTrue(tileSource.contains("unlockAndRun(runnable)"))
    }
}
