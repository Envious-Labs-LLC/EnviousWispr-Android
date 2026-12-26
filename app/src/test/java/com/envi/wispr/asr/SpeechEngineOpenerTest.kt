package com.envi.wispr.asr

import com.envi.wispr.models.ModelDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome (P1-4): when this fails, a user whose preferred speech engine hit one transient open failure
 * or a pre-download probe stays silently locked onto the fallback engine for the rest of the kept-alive `:asr`
 * process lifetime. Real opener state machine, fake storage/recognizers.
 */
class SpeechEngineOpenerTest {

    private class FakeRecognizer(val engine: SpeechEngine)

    private fun opener(
        usable: (SpeechEngine) -> ModelDescriptor?,
        open: (SpeechEngine, ModelDescriptor) -> FakeRecognizer,
        usableCalls: MutableList<SpeechEngine>? = null,
    ): SpeechEngineOpener<FakeRecognizer> {
        var now = 100L
        return SpeechEngineOpener(
            usable = { engine -> usableCalls?.add(engine); usable(engine) },
            openRecognizer = open,
            elapsedMs = { now += 25L; now },
        )
    }

    @Test
    fun transientOpenFailureReportsFallbackOnceAndRetriesChosenOnNextTake() {
        var failCohere = true
        val o = opener(
            usable = { it.descriptor },
            open = { engine, _ ->
                if (engine == SpeechEngine.COHERE_SMALL && failCohere) throw IllegalStateException("transient ort error")
                FakeRecognizer(engine)
            },
        )
        o.noteFreed(SpeechEngine.PARAKEET)
        val first = checkNotNull(o.openEngine(SpeechEngine.COHERE_SMALL))
        assertEquals(SpeechEngine.PARAKEET, first.engine)
        assertTrue(first.switched)
        assertEquals(SpeechRunFacts.Fallback.OPEN_FAILED, o.fallbackFor(SpeechEngine.COHERE_SMALL))

        // On the next take asking for Cohere Small, fits() must NOT permanently keep Parakeet.
        failCohere = false
        assertFalse(o.fits(SpeechEngine.PARAKEET, SpeechEngine.COHERE_SMALL))
        o.noteFreed(SpeechEngine.PARAKEET)
        val second = checkNotNull(o.openEngine(SpeechEngine.COHERE_SMALL))
        assertEquals(SpeechEngine.COHERE_SMALL, second.engine)
        assertTrue(second.switched)
        assertNull(o.fallbackFor(SpeechEngine.COHERE_SMALL))
    }

    @Test
    fun preDownloadNotInstalledKeepsWarmFallbackAndRecoversOnceModelIsUsable() {
        var cohereInstalled = false
        val usableCalls = mutableListOf<SpeechEngine>()
        val o = opener(
            usable = { engine ->
                when (engine) {
                    SpeechEngine.PARAKEET -> engine.descriptor
                    SpeechEngine.COHERE_SMALL -> if (cohereInstalled) engine.descriptor else null
                }
            },
            open = { engine, _ -> FakeRecognizer(engine) },
            usableCalls = usableCalls,
        )
        val initial = checkNotNull(o.openEngine(SpeechEngine.PARAKEET))
        assertEquals(SpeechEngine.PARAKEET, initial.engine)

        // Pre-download probe: keep Parakeet warm and record NOT_INSTALLED without permanently blacklisting Cohere.
        assertTrue(o.fits(SpeechEngine.PARAKEET, SpeechEngine.COHERE_SMALL))
        assertEquals(SpeechRunFacts.Fallback.NOT_INSTALLED, o.fallbackFor(SpeechEngine.COHERE_SMALL))

        // Now Cohere becomes usable without restarting :asr.
        cohereInstalled = true
        usableCalls.clear()
        assertFalse(o.fits(SpeechEngine.PARAKEET, SpeechEngine.COHERE_SMALL))
        val switched = checkNotNull(o.openEngine(SpeechEngine.COHERE_SMALL))
        assertEquals(SpeechEngine.COHERE_SMALL, switched.engine)
        assertNull(o.fallbackFor(SpeechEngine.COHERE_SMALL))
        assertEquals("verified handoff avoids hashing Cohere twice across fits() and openEngine()", listOf(SpeechEngine.COHERE_SMALL), usableCalls)
    }

    @Test
    fun matchingLoadedEngineSkipsDiskVerification() {
        val usableCalls = mutableListOf<SpeechEngine>()
        val o = opener(
            usable = { it.descriptor },
            open = { engine, _ -> FakeRecognizer(engine) },
            usableCalls = usableCalls,
        )
        assertTrue(o.fits(SpeechEngine.PARAKEET, SpeechEngine.PARAKEET))
        assertEquals(emptyList<SpeechEngine>(), usableCalls)
    }

    @Test
    fun bothEnginesUnavailableRecordsRefusalsWithoutBlockingSubsequentRetry() {
        var parakeetInstalled = false
        val o = opener(
            usable = { engine -> if (engine == SpeechEngine.PARAKEET && parakeetInstalled) engine.descriptor else null },
            open = { engine, _ -> FakeRecognizer(engine) },
        )
        assertNull(o.openEngine(SpeechEngine.COHERE_SMALL))
        assertEquals(SpeechRunFacts.Fallback.NOT_INSTALLED, o.fallbackFor(SpeechEngine.COHERE_SMALL))

        parakeetInstalled = true
        val recovered = checkNotNull(o.openEngine(SpeechEngine.COHERE_SMALL))
        assertEquals(SpeechEngine.PARAKEET, recovered.engine)
        assertEquals(SpeechRunFacts.Fallback.NOT_INSTALLED, o.fallbackFor(SpeechEngine.COHERE_SMALL))
    }

    @Test
    fun cleanupFailurePropagatesSoWatchdogCanPoisonTheProcess() {
        val o = opener(
            usable = { it.descriptor },
            open = { _, _ -> throw AsrCleanupFailure(IllegalStateException("partial session leak")) },
        )
        assertThrows(AsrCleanupFailure::class.java) { o.openEngine(SpeechEngine.PARAKEET) }
    }
}
