package com.envi.wispr.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelUpdatePromptDecisionTest {
    @Test
    fun undecidedUntilTheCheckRanAndAShownQuestionStaysShown() {
        val decision = ModelUpdatePromptDecision()
        assertNull(decision.showsQuestion.value)
        decision.decided(shows = true)
        decision.decided(shows = false)
        assertEquals("a visit that showed the question never turns into a rating visit", true, decision.showsQuestion.value)
        assertEquals(false, ModelUpdatePromptDecision().apply { decided(shows = false) }.showsQuestion.value)
    }
}
