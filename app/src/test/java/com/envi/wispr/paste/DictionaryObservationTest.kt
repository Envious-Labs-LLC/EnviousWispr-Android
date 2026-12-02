package com.envi.wispr.paste

import com.envi.wispr.dictionary.FinishedEditCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Product outcome: uncertain or out-of-span edits cannot become dictionary lessons. */
class DictionaryObservationTest {
    @Test
    fun repeatedInsertionCannotAuthorizeAnObservation() {
        val write = AccessibilityInsertionRules.Verification(
            AccessibilityInsertionRules.Action.COMMIT, "aaa", false, null, "a",
        )
        assertNull(AccessibilityInsertionRules.observation(write, AccessibilityInsertionRules.EditorRead("aaaa", false)))
    }

    @Test
    fun observationFindsTheExactReplacementInTheInsertedText() {
        val write = AccessibilityInsertionRules.Verification(
            AccessibilityInsertionRules.Action.COMMIT, "Draft: ", false, null, "I met Arvindd.",
        )
        val observation = checkNotNull(
            AccessibilityInsertionRules.observation(write, AccessibilityInsertionRules.EditorRead("Draft: I met Arvindd.", false)),
        )
        val edit = checkNotNull(FinishedEditCandidate.from(observation, "Draft: I met Arvind."))
        assertEquals("Arvindd", edit.original)
        assertEquals("Arvind", edit.replacement)
        assertEquals("Arvind", "Draft: I met Arvind.".substring(edit.start, edit.end))
        assertNull(FinishedEditCandidate.from(observation, "Note: I met Arvindd."))
    }
}
