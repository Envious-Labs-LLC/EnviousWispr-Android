package com.envi.wispr.ui

import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.models.ModelHealth
import com.envi.wispr.models.ModelUiAction
import com.envi.wispr.models.ModelUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Product Outcome (#644): what each speech engine row promises while it is missing, on its way, paused or removed. */
class SpeechEngineCopyTest {
    private fun state(label: String, action: ModelUiAction, bytes: Long = 0, total: Long = 0) =
        ModelUiState(label, ModelHealth.NOT_READY, bytes, total, action = action)

    @Test fun languageCountsAndTheLossOnRemovalAreTrue() {
        assertEquals("25 European languages", SpeechEngineCopy.claim(SpeechEngine.PARAKEET))
        assertEquals("14 languages", SpeechEngineCopy.claim(SpeechEngine.COHERE_SMALL))
        assertEquals(listOf("Arabic", "Chinese", "Japanese", "Korean", "Vietnamese"), SpeechEngineCopy.onlyIn(SpeechEngine.COHERE_SMALL))
        assertEquals(9, SpeechEngineCopy.shared.size)
        assertEquals(16, SpeechEngineCopy.onlyIn(SpeechEngine.PARAKEET).size)
        assertEquals("Remove it and you switch to Parakeet Ultra, losing 5 languages.", SpeechEngineCopy.removal(SpeechEngine.COHERE_SMALL, SpeechEngine.PARAKEET))
        assertEquals("Remove it and you switch to Cohere Small, losing 16 languages.", SpeechEngineCopy.removal(SpeechEngine.PARAKEET, SpeechEngine.COHERE_SMALL))
    }

    @Test fun aDownloadSaysWhatHappensNext() {
        val half = state("Downloading", ModelUiAction.PAUSE, 244_000_000, 488_000_000)
        val size = formatModelBytes(488_000_000)
        assertEquals("50% of $size. Switches when ready.", SpeechEngineCopy.status(half, chosen = true, anotherInUse = true))
        assertEquals("50% of $size. You can dictate when it’s ready.", SpeechEngineCopy.status(half, chosen = true, anotherInUse = false))
        assertEquals("a background download promises no switch", "50% of $size.", SpeechEngineCopy.status(half, chosen = false, anotherInUse = true))
        assertEquals("Paused.", SpeechEngineCopy.status(state("Paused", ModelUiAction.RESUME, 1, 2), chosen = true, anotherInUse = true))
    }

    @Test fun aRestingRowSaysNothingAndAFailureIsNamed() {
        assertNull(SpeechEngineCopy.status(state("Missing", ModelUiAction.DOWNLOAD), chosen = false, anotherInUse = true))
        assertNull(SpeechEngineCopy.status(state("Ready", ModelUiAction.REMOVE), chosen = true, anotherInUse = false))
        assertEquals("Repair needed.", SpeechEngineCopy.status(state("Repair needed", ModelUiAction.REPAIR), chosen = true, anotherInUse = false))
    }
}
