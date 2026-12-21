package com.envi.wispr.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelUpdatePromptDecisionTest {
    @Test
    fun undecidedUntilTheCheckRanThenWhetherTheQuestionIsOnScreen() {
        val decision = ModelUpdatePromptDecision()
        assertNull(decision.showsQuestion.value)
        decision.decided(shows = true)
        assertEquals(true, decision.showsQuestion.value)
        decision.decided(shows = false)
        assertEquals("answered: it must not hold every later visit", false, decision.showsQuestion.value)
    }
}
