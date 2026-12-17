package com.envi.wispr.ui

import com.envi.wispr.asr.SpeechEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Product Outcome (#644): the films say what is true for this phone, and never run when they could slow a take. */
class HowItWorksTest {
    @Test fun theLanguageCardCountsTheEngineInUse() {
        fun line(engine: SpeechEngine) = howItWorksCards(engine)[1].captionAt(3_000)
        assertEquals("Supports 25 languages, including Spanish.", line(SpeechEngine.PARAKEET))
        assertEquals("Supports 14 languages, including Spanish.", line(SpeechEngine.COHERE_SMALL))
    }

    @Test fun captionsFollowTheFilm() {
        val train = howItWorksCards(SpeechEngine.PARAKEET).first()
        assertEquals("On the train. No internet.", train.captionAt(0))
        assertEquals("On the train. No internet.", train.captionAt(3_399))
        assertEquals("Just talk. It still hears you.", train.captionAt(3_400))
        assertEquals("Your message is ready.", train.captionAt(60_000))
        howItWorksCards(SpeechEngine.PARAKEET).forEach { card ->
            assertEquals(card.title, 0, card.captions.first().atMs)
            assertEquals(card.title, card.captions.sortedBy { it.atMs }, card.captions)
        }
    }

    @Test fun aFilmNeverPlaysDuringATakeInBatterySaverOrWithMotionOff() {
        assertTrue(filmsMayPlay(foreground = true, takeActive = false, batterySaver = false, reducedMotion = false))
        assertFalse(filmsMayPlay(foreground = false, takeActive = false, batterySaver = false, reducedMotion = false))
        assertFalse(filmsMayPlay(foreground = true, takeActive = true, batterySaver = false, reducedMotion = false))
        assertFalse(filmsMayPlay(foreground = true, takeActive = false, batterySaver = true, reducedMotion = false))
        assertFalse(filmsMayPlay(foreground = true, takeActive = false, batterySaver = false, reducedMotion = true))
    }

    /** A screen reader hears every caption: in the film's description while it plays, or as text below a still. */
    @Test fun aScreenReaderHearsEveryCaption() {
        howItWorksCards(SpeechEngine.COHERE_SMALL).forEach { card ->
            card.captions.forEach { assertTrue(card.title, it.text in card.spoken(captionsShown = false)) }
            assertEquals(card.description, card.spoken(captionsShown = true))
        }
    }

    /** The download cost the plan allows (§3.7): 1.5 MB a film, 10 MB in all. */
    @Test fun theFilmsStayLight() {
        val films = File("src/main/res/raw").listFiles { file -> file.name.startsWith("how_") }.orEmpty()
        assertEquals(6, films.size)
        films.forEach { assertTrue("${it.name} is ${it.length()} bytes", it.length() <= 1_500_000) }
        assertTrue(films.sumOf { it.length() } <= 10_000_000)
    }
}
