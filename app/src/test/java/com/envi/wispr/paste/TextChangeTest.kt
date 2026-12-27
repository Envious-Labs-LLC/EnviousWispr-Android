package com.envi.wispr.paste

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome (#589): the undo guard's span rule (first "John" 5..9 as confirmed fix), clear-to-hint
 * Send detection, delta tracking, and folded U+00A0 no-op comparison.
 */
class TextChangeTest {
    private fun change(before: String, after: String, from: Int, added: Int, removed: Int) =
        checkNotNull(TextChange.fromEvent(before, after, from, added, removed))

    @Test fun `undoing the fix touches it even when the same word appears elsewhere`() =
        assertTrue(change("Tell John about John", "Tell Jonn about John", 7, 1, 1).touches(5, 9))

    @Test fun `deleting the fixed word is read from the event's range, not the repeated word`() =
        assertTrue(change("Tell John John", "Tell John", 5, 0, 5).touches(5, 9))

    @Test fun `a range that disagrees with the text is unknown`() =
        assertNull(TextChange.fromEvent("Tell John John", "Tell John", 2, 0, 5))

    @Test fun `typing onto the word or joining it touches it`() {
        assertTrue(change("Tell John about John", "Tell Johnny about John", 9, 2, 0).touches(5, 9))
        assertTrue(change("Tell John about John", "Tell XJohn about John", 5, 1, 0).touches(5, 9))
        assertTrue(change("Tell John about John", "TellJohn about John", 4, 0, 1).touches(5, 9))
    }

    @Test fun `typing after it or elsewhere leaves it alone`() {
        assertFalse(change("Tell John about John", "Tell John, about John", 9, 1, 0).touches(5, 9))
        assertFalse(change("Tell John about John", "Tell John about John today", 20, 6, 0).touches(5, 9))
    }

    @Test fun `a change before the span moves it`() {
        val moved = change("Tell John about John", "Please tell John about John", 0, 11, 4)
        assertFalse(moved.touches(5, 9))
        assertEquals(7, moved.delta)
    }

    @Test fun `clearing every character is a Send even when the event carries the hint`() {
        val sent = change("Tell John", "Message", 0, 0, 9)
        assertTrue(sent.emptied)
    }

    @Test fun `a combining accent added to the word touches it`() =
        assertTrue(change("Tell Juan now", "Tell Juan\u0301 now", 9, 1, 0).touches(5, 9))

    @Test fun `missing indices are unknown`() =
        assertNull(TextChange.fromEvent("Tell John", "Tell Jo", -1, 0, 0))

    @Test fun `a space-type swap read through the fold is no change, and a real undo still touches the fix`() {
        val fold = AccessibilityInsertionRules::foldSpaces
        val before = fold("Tell Mary Jane today")
        val swap = change(before, fold("Tell Mary\u00a0Jane today"), 9, 1, 1)
        // The watch's guard keeps the fix when the event's folded after-text equals its before-text.
        assertEquals(before, swap.after)
        assertTrue(change(before, fold("Tell Marry Jane today"), 8, 2, 1).touches(5, 14))
    }
}
