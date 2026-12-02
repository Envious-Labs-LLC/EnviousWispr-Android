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

    private val emptyWindow = AccessibilityInsertionRules.SurroundingWindow("", "", "", 0)

    private fun whatsAppWrite(words: String, nodeText: String = "Message") = AccessibilityInsertionRules.Verification(
        AccessibilityInsertionRules.Action.COMMIT, nodeText, false, null, words, emptyWindow, placeholderText = nodeText,
    )

    private fun after(text: String) = AccessibilityInsertionRules.SurroundingWindow(text, "", "", 0)

    @Test
    fun aWhatsAppPlaceholderBaselineIsObservedAsAnEmptyField() {
        val words = "I spoke to Kerav about the launch today. "
        val observation = checkNotNull(AccessibilityInsertionRules.windowObservation(whatsAppWrite(words), after(words)))
        assertEquals(0, observation.start)
        assertEquals(words.length, observation.end)
    }

    /** Codex review: an old draft the empty read missed survives the write in part, so it shares words. */
    @Test
    fun oldDraftWordsAfterAPlaceholderWriteRefuseTheObservation() {
        for ((node, field) in listOf(
            "I met Kairov today. X" to "I met Kairov today.",
            "old Kairov today." to "I met Kairov today.",
            "Message" to "Message me later.",
            "mur" to "murmur",
            "Kairovs" to "Kairov",
            "!" to "I met Kairov today.",
            "Message" to "This is messy.",
        )) {
            val rejected = mutableListOf<String>()
            assertNull(AccessibilityInsertionRules.windowObservation(whatsAppWrite(field, node), after(field)) { rejected += it })
            assertEquals(node, listOf("after_text_overlaps_placeholder"), rejected)
        }
    }

    /** Codex review: delivery keeps the node's text, so a real caret-less draft still verifies its append. */
    @Test
    fun deliveryStillJudgesAgainstTheNodeText() {
        val write = whatsAppWrite("I met Kairov today.", nodeText = "Draft: ")
        assertEquals(
            AccessibilityInsertionRules.Judgement.VERIFIED,
            AccessibilityInsertionRules.judge(write, AccessibilityInsertionRules.EditorRead("Draft: I met Kairov today.", false)),
        )
    }
}
