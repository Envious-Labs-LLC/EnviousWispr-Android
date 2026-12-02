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

    private fun window(before: String, after: String = "", offset: Int = 0) =
        AccessibilityInsertionRules.SurroundingWindow(before, "", after, offset)

    private fun commit(nodeBaseline: String?, beforeWindow: AccessibilityInsertionRules.SurroundingWindow, inserted: String) =
        AccessibilityInsertionRules.Verification(
            AccessibilityInsertionRules.Action.COMMIT, nodeBaseline, false,
            nodeBaseline?.let { AccessibilityInsertionRules.EditorSelection(it.length, it.length) }, inserted, beforeWindow,
        )

    /** WhatsApp (build 339): the empty compose box gave the node unflagged text; the connection said empty. */
    @Test
    fun anEmptyFieldOnTheConnectionOutranksUnflaggedNodeText() {
        val inserted = "I spoke to Kairov today."
        val observation = checkNotNull(
            AccessibilityInsertionRules.windowObservation(commit("Message", window(""), inserted), window(inserted)),
        )
        assertEquals(inserted, observation.text)
        assertEquals(0, observation.start)
        assertEquals(inserted.length, observation.end)
    }

    @Test
    fun anEmptyConnectionReadStillNeedsTheSecondReadToHoldOnlyTheWrite() {
        val inserted = "I spoke to Kairov today."
        val rejected = mutableListOf<String>()
        assertNull(
            AccessibilityInsertionRules.windowObservation(
                commit("Message", window(""), inserted), window("Earlier text. $inserted"),
            ) { rejected += it },
        )
        assertEquals(listOf("length_delta_mismatch"), rejected)
    }

    /** Codex review: a stale empty read over a draft equal to the words, with the write ignored. */
    @Test
    fun anEmptyConnectionReadOverAnUnchangedDraftIsNotAWrite() {
        val draft = "I spoke to Arvindd yesterday about the project."
        val rejected = mutableListOf<String>()
        assertNull(AccessibilityInsertionRules.windowObservation(commit(draft, window(""), draft), window(draft)) { rejected += it })
        assertEquals(listOf("node_text_survives_write"), rejected)
    }

    /** Codex review: a clipped write appended to a draft can read back exactly as the full dictation. */
    @Test
    fun anEmptyConnectionReadOverADraftThatSurvivesTheWriteIsNotAWrite() {
        val draft = "I spoke to Arvindd. "
        val words = "I spoke to Arvindd. I spoke to Arvindd."
        val rejected = mutableListOf<String>()
        assertNull(AccessibilityInsertionRules.windowObservation(commit(draft, window(""), words), window(words)) { rejected += it })
        assertEquals(listOf("node_text_survives_write"), rejected)
    }

    @Test
    fun anEmptyConnectionReadAwayFromTheDocumentStartProvesNothing() {
        val rejected = mutableListOf<String>()
        assertNull(
            AccessibilityInsertionRules.windowObservation(commit("Message", window("", offset = 12), "Hi."), window("Hi.")) { rejected += it },
        )
        assertEquals(listOf("window_does_not_cover_field"), rejected)
    }

    @Test
    fun aNonEmptyFieldStillNeedsTheNodeLengthToProveTheWholeField() {
        val rejected = mutableListOf<String>()
        assertNull(
            AccessibilityInsertionRules.windowObservation(
                commit("Draft: and more text the window missed", window("Draft: "), "Hi."), window("Draft: Hi."),
            ) { rejected += it },
        )
        assertEquals(listOf("window_does_not_cover_field"), rejected)
        val observation = checkNotNull(
            AccessibilityInsertionRules.windowObservation(commit("Draft: ", window("Draft: "), "Hi."), window("Draft: Hi.")),
        )
        assertEquals("Draft: Hi.", observation.text)
    }
}
