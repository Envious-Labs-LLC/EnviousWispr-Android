package com.envi.wispr.ui

import com.envi.wispr.audio.AudioCaptureService
import org.junit.Assert.assertEquals
import org.junit.Test

/** Product Outcome: maps capture start-failure codes to user-facing notices so missing-microphone and earbud errors stay actionable. */
class CaptureNoticesTest {

    @Test
    fun noInputDeviceGetsTheMacSentenceAndEverythingElseGetsTodays() {
        fun line(code: Int) = TakeNotices.line(TakeNotices.startFailureReason(code))
        assertEquals("No microphone found. Please connect one.", line(AudioCaptureService.START_FAILURE_NO_INPUT_DEVICE))
        assertEquals("Earbuds could not be used.", line(AudioCaptureService.START_FAILURE_EARBUDS))
        assertEquals("Microphone capture could not start safely", line(AudioCaptureService.START_FAILURE_OTHER))
        assertEquals("Microphone capture could not start safely", line(AudioCaptureService.START_FAILURE_NONE))
        assertEquals("Microphone capture could not start safely", line(99))
    }
}
