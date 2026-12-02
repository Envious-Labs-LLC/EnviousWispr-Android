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

    /** WhatsApp (build 339): the empty compose box put its placeholder in the node text without the hint flag. */
    @Test
    fun textThatIsTheFieldsOwnHintIsThePlaceholder() {
        assertEquals(true, AccessibilityInsertionRules.showsHint("Message", false, "Message"))
        assertEquals(true, AccessibilityInsertionRules.showsHint("Message", true, null))
        assertEquals(false, AccessibilityInsertionRules.showsHint("Message me later", false, "Message"))
        assertEquals(false, AccessibilityInsertionRules.showsHint("Message", false, null))
        assertEquals(false, AccessibilityInsertionRules.showsHint("", false, ""))
        assertEquals(false, AccessibilityInsertionRules.showsHint(null, false, "Message"))
    }

    /** Codex review: after a placeholder read by its text, the same text after the write proves nothing. */
    @Test
    fun theSamePlaceholderTextAfterTheWriteIsNeverAWrite() {
        val write = AccessibilityInsertionRules.Verification(
            AccessibilityInsertionRules.Action.COMMIT, "", true, null, "Message", placeholderText = "Message",
        )
        val unchanged = AccessibilityInsertionRules.EditorRead("Message", false)
        assertEquals(AccessibilityInsertionRules.Judgement.MISS, AccessibilityInsertionRules.judge(write, unchanged))
        val rejected = mutableListOf<String>()
        assertNull(AccessibilityInsertionRules.observation(write, unchanged) { rejected += it })
        assertEquals(listOf("field_still_shows_placeholder"), rejected)
        val landed = AccessibilityInsertionRules.EditorRead("Message me later", false)
        val longer = write.copy(insertedText = "Message me later")
        assertEquals(AccessibilityInsertionRules.Judgement.VERIFIED, AccessibilityInsertionRules.judge(longer, landed))
    }
}
