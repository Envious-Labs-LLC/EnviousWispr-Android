package com.envi.wispr.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Product outcome (#644): when these fail, a user's chosen engine is ignored, or dictation stops because it is missing. */
class SpeechEngineTest {
    private fun resolve(chosen: SpeechEngine, vararg installed: SpeechEngine) =
        SpeechEngine.resolve(chosen) { engine -> engine.descriptor.takeIf { engine in installed } }?.engine

    /** MUTATION: return null when the chosen engine is missing. */
    @Test fun theChosenEngineRunsElseTheOtherElseNone() {
        val (parakeet, cohere) = SpeechEngine.PARAKEET to SpeechEngine.COHERE_SMALL
        assertEquals(cohere, resolve(cohere, parakeet, cohere))
        assertEquals(parakeet, resolve(parakeet, parakeet, cohere))
        assertEquals(parakeet, resolve(cohere, parakeet))
        assertEquals(cohere, resolve(parakeet, cohere))
        assertNull(resolve(cohere))
    }

    @Test fun aMissingOrUnknownStoredChoiceIsParakeet() {
        for (stored in listOf(null, "", "whisper", "PARAKEET")) assertEquals(stored, SpeechEngine.PARAKEET, SpeechEngine.of(stored))
        assertEquals("the stored ids are permanent", listOf("parakeet", "cohere_small"), SpeechEngine.entries.map { it.id })
        SpeechEngine.entries.forEach { assertEquals(it, SpeechEngine.of(it.id)) }
    }

    @Test fun callbackFactsKeepOnlyTheClosedSets() {
        val facts = SpeechRunFacts.of("some words the user said", "hot", "because", loadMs = -1, decodeMs = -1, repeatStops = -3)
        assertEquals(SpeechRunFacts.NONE, facts)
        val real = SpeechRunFacts.of("cohere-small", "switched", "open_failed", 900, 400, 1, 0)
        assertEquals(SpeechRunFacts("cohere-small", SpeechRunFacts.Start.SWITCHED, SpeechRunFacts.Fallback.OPEN_FAILED, 900, 400, 1, 0), real)
        assertTrue(SpeechEngine.entries.map { it.historyName }.toSet().size == SpeechEngine.entries.size)
    }
}
