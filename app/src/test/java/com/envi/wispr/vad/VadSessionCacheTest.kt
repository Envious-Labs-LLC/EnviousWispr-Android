package com.envi.wispr.vad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Product Outcome (P2-5 / `:vad` session reuse): protects reusing a single verified `OrtSession`
 * across consecutive takes in `:vad` while resetting only per-take recurrent state (`h`, `c`),
 * scratch buffers, and [SilenceStopDetector] pause cadence — and discarding broken sessions on
 * failure so bad state can never poison the next take.
 */
class VadSessionCacheTest {

    private val silentPcmBlock = ByteArray(SilenceVadService.PCM_BYTES_PER_BLOCK)

    private class FakeSession(
        initialPause: Float,
        var failReset: Boolean = false,
        var failClear: Boolean = false,
    ) : VadTakeSession {
        var lastPause: Float = initialPause
        var resetCount: Int = 0
        var clearCount: Int = 0
        var releaseCount: Int = 0

        override fun processBlock(pcm16: ByteArray): Boolean = false

        override fun reset(pauseSeconds: Float) {
            if (failReset) throw IllegalStateException("reset failed")
            resetCount++
            lastPause = pauseSeconds
        }

        override fun clearTakeState() {
            if (failClear) throw IllegalStateException("clear failed")
            clearCount++
        }

        override fun release() {
            releaseCount++
        }
    }

    /** REVERT: keep closing `OrtSession` on `finish`/`onDestroy`; `opens` climbs to 3 instead of staying 1. */
    @Test
    fun cacheReusesOneSessionAcrossFinishDestroyAndPreemption() {
        val cache = VadSessionCache<FakeSession>()
        val opened = mutableListOf<FakeSession>()
        val open: (Float) -> FakeSession = { pause ->
            FakeSession(pause).also { opened += it }
        }

        // Take 1 (cold process): opens once.
        val take1 = cache.acquire(current = null, pauseSeconds = 1.5f, open = open)
        assertNotNull(take1)
        assertFalse("cold start is not reused", take1!!.reused)
        assertEquals(1, opened.size)
        assertEquals(1.5f, take1.session.lastPause, 0f)

        // Take 1 ends (finish / Service onDestroy): clears per-take state and parks without releasing OrtSession.
        cache.park(take1.session)
        assertEquals(1, take1.session.clearCount)
        assertEquals(0, take1.session.releaseCount)

        // Take 2 (fresh SilenceVadService instance in same :vad process): reuses parked session with new pause.
        val take2 = cache.acquire(current = null, pauseSeconds = 0.75f, open = open)
        assertNotNull(take2)
        assertTrue("second take reuses parked session", take2!!.reused)
        assertSame(take1.session, take2.session)
        assertEquals("must not reopen or recompile OrtSession", 1, opened.size)
        assertEquals(1, take2.session.resetCount)
        assertEquals(0.75f, take2.session.lastPause, 0f)

        // Take 3 (preempts Take 2 before finish): resets current in place without reopening.
        val take3 = cache.acquire(current = take2.session, pauseSeconds = 2.5f, open = open)
        assertNotNull(take3)
        assertTrue("preempting take reuses active session in place", take3!!.reused)
        assertSame(take1.session, take3.session)
        assertEquals(1, opened.size)
        assertEquals(2, take3.session.resetCount)
        assertEquals(2.5f, take3.session.lastPause, 0f)
        assertEquals(0, take3.session.releaseCount)
    }

    @Test
    fun cacheDiscardsAndReopensWhenResetOrClearFails() {
        val cache = VadSessionCache<FakeSession>()
        val opened = mutableListOf<FakeSession>()
        val open: (Float) -> FakeSession = { pause -> FakeSession(pause).also { opened += it } }

        val first = cache.acquire(null, 1.5f, open)!!
        first.session.failReset = true
        cache.park(first.session)

        // Reset failure on parked session releases it and opens a fresh replacement.
        val second = cache.acquire(null, 1.0f, open)!!
        assertFalse(second.reused)
        assertEquals(2, opened.size)
        assertEquals("broken parked session must be released", 1, first.session.releaseCount)
        assertEquals(0, second.session.releaseCount)

        // Reset failure on preempted current session releases it and opens a fresh replacement.
        second.session.failReset = true
        val third = cache.acquire(second.session, 2.0f, open)!!
        assertFalse(third.reused)
        assertEquals(3, opened.size)
        assertEquals("broken active session must be released", 1, second.session.releaseCount)

        // clearTakeState failure on park releases immediately instead of parking dirty state.
        third.session.failClear = true
        cache.park(third.session)
        assertEquals(1, third.session.releaseCount)

        val fourth = cache.acquire(null, 1.5f, open)!!
        assertFalse(fourth.reused)
        assertEquals(4, opened.size)
    }

    @Test
    fun clearOnlyReleasesIdleSessionAndParkClosesDisplacedDuplicate() {
        val cache = VadSessionCache<FakeSession>()
        val active = FakeSession(1.5f)
        val borrowed = cache.acquire(active, 1.5f) { FakeSession(it) }!!
        assertSame(active, borrowed.session)

        // Memory trim while a take owns the session must not close the active session.
        cache.clear()
        assertEquals(0, active.releaseCount)

        // Parking two sessions keeps only the newest and immediately closes the displaced one.
        val displaced = FakeSession(1.0f)
        cache.park(displaced)
        cache.park(active)
        assertEquals(1, displaced.releaseCount)
        assertEquals(0, active.releaseCount)

        // Memory trim when idle closes the parked session; next acquire returns null if open fails.
        cache.clear()
        assertEquals(1, active.releaseCount)
        assertNull(cache.acquire(null, 1.5f) { null })
    }

    /** REVERT: skip zeroing `h`/`c` or keep old `SilenceStopDetector` on `reset`; Take 2 sees dirty state or wrong hangover. */
    @Test
    fun sileroVadSessionResetZeroesRecurrentStateAndReconfiguresDetectorWithoutClosing() {
        var probabilityToReturn = 0.9f
        var closeCount = 0
        val observedH = mutableListOf<FloatArray>()
        val observedC = mutableListOf<FloatArray>()

        val session = SileroVadSession(
            pauseSeconds = 1.5f,
            step = { _, h, c ->
                observedH += h.copyOf()
                observedC += c.copyOf()
                SileroVadSession.WindowStep(
                    probability = probabilityToReturn,
                    nextH = FloatArray(h.size) { 0.75f },
                    nextC = FloatArray(c.size) { -0.5f },
                )
            },
            close = { closeCount++ },
        )

        // Take 1 (pauseSeconds = 1.5f -> hangoverBlocks = 6): arm speech and mutate h, c.
        assertFalse(session.processBlock(silentPcmBlock))
        assertFalse(session.processBlock(silentPcmBlock))
        assertTrue("Take 1 first window starts at zero h", observedH.first().all { it == 0f })
        assertTrue("Take 1 later windows carry non-zero h", observedH.last().all { it == 0.75f })
        assertTrue("Take 1 later windows carry non-zero c", observedC.last().all { it == -0.5f })

        // Switch to silence briefly so detector enters HANGOVER.
        probabilityToReturn = 0.0f
        assertFalse(session.processBlock(silentPcmBlock))

        // Reset for Take 2 with shorter pause (0.5f -> hangoverBlocks = 3).
        observedH.clear()
        observedC.clear()
        session.reset(pauseSeconds = 0.5f)
        assertEquals("reset must not close OrtSession", 0, closeCount)

        // Take 2 starts with silence: must see zeroed h/c AND must NOT stop (detector is IDLE, not Take 1's HANGOVER).
        probabilityToReturn = 0.0f
        repeat(10) {
            assertFalse("silence before speech in Take 2 must never stop", session.processBlock(silentPcmBlock))
        }
        assertTrue("Take 2 first window starts at zero h", observedH.first().all { it == 0f })
        assertTrue("Take 2 first window starts at zero c", observedC.first().all { it == 0f })

        // Now speak in Take 2, then go silent; verify 0.5f cadence (hangover = 3 blocks, NOT 1.5f's 6 blocks).
        probabilityToReturn = 0.9f
        assertFalse(session.processBlock(silentPcmBlock))
        assertFalse(session.processBlock(silentPcmBlock))

        probabilityToReturn = 0.0f
        var blocksUntilStop = 0
        while (blocksUntilStop < 12) {
            blocksUntilStop++
            if (session.processBlock(silentPcmBlock)) break
        }
        // EMA from ~0.58 decays below OFFSET=0.2625 in 2 blocks (entering hangover on block 2), then 3 hangover blocks -> 5 blocks.
        // At 1.5f (hangover=6) the same sequence would take 8 blocks.
        assertEquals("Take 2 must use new 0.5f pauseSeconds detector", 5, blocksUntilStop)
        assertEquals("OrtSession remains open across both takes", 0, closeCount)

        // clearTakeState wipes h/c immediately; release closes exactly once and refuses subsequent calls.
        session.clearTakeState()
        observedH.clear()
        observedC.clear()
        session.processBlock(silentPcmBlock)
        assertTrue(observedH.first().all { it == 0f })
        assertTrue(observedC.first().all { it == 0f })

        session.release()
        session.release()
        assertEquals("release must be idempotent", 1, closeCount)
    }

    @Test
    fun silenceVadServiceWiresProcessCacheFailureEvictionAndMemoryTrim() {
        val source = File("src/main/java/com/envi/wispr/vad/SilenceVadService.kt").readText()
        assertTrue("service holds process-wide VadSessionCache", source.contains("private val sessionCache = VadSessionCache<SileroVadSession>()"))
        assertTrue("startTake acquires through sessionCache", source.contains("sessionCache.acquire("))
        assertTrue("finish parks healthy session instead of closing OrtSession", source.contains("guarded(Unit, \"finish\") { parkSessionLocked() }"))
        assertTrue("processBlock evicts session on failure or bad block", source.contains("discardSessionLocked()"))
        assertTrue("service exposes process-wide idle cache clear", source.contains("internal fun clearIdleCache() = sessionCache.clear()"))
        val app = File("src/main/java/com/envi/wispr/models/ModelBootstrapApplication.kt").readText()
        assertTrue("Application.onTrimMemory clears idle :vad cache on critical trim", app.contains("SilenceVadService.clearIdleCache()"))
    }
}
