package com.envi.wispr.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Product Outcome: ensures ModelUpdatePromptDecision remains undecided until checked and records
 * whether the prompt was shown so answered checks do not block later visits.
 */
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
