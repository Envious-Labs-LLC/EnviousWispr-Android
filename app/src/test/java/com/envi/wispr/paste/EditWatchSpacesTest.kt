package com.envi.wispr.paste

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Product Outcome & Drift Guard (#589): Gmail stores the dictation's trailing space as U+00A0. The insertion judge folds it; the edit watch compared raw
 * text and gave up on the first edit (`before_text_mismatch beforeChars=46 knownChars=46`, S26 build 342). Covers pure
 * space folding and no-op detection alongside source-text checks on `DictionaryEditWatch.kt`.
 */
class EditWatchSpacesTest {
    private val watch = File("src/main/java/com/envi/wispr/paste/DictionaryEditWatch.kt").readText()

    @Test
    fun `a no-break space folds to a space and nothing else changes`() {
        assertEquals("send the notes to Saoirse before lunch. ", AccessibilityInsertionRules.foldSpaces("send the notes to Saoirse before lunch. "))
        assertEquals("a b", AccessibilityInsertionRules.foldSpaces("a b"))
        assertEquals("plain", AccessibilityInsertionRules.foldSpaces("plain"))
    }

    @Test
    fun `every editor text the watch holds or compares is folded`() {
        assertTrue(watch.contains("ObservedInsertion(AccessibilityInsertionRules.foldSpaces(insertion.text), insertion.start, insertion.end)"))
        assertTrue(watch.contains("val eventBefore = event.beforeText?.toString()?.let(AccessibilityInsertionRules::foldSpaces)"))
        assertTrue(watch.contains("event.text.singleOrNull()?.toString()?.let(AccessibilityInsertionRules::foldSpaces)"))
        assertTrue(watch.contains("else -> sourceReadTexts(before, after, snapshot.fromIndex, snapshot.addedCount, snapshot.removedCount)"))
        assertEquals("Tell Mary Jane" to "Tell Mary Jane.", sourceReadTexts("Tell Mary\u00a0Jane", "Tell Mary Jane.", 14, 1, 0))
        // A clear whose after-text is a hint equal to the old text reads as an empty field.
        assertEquals("Message" to "", sourceReadTexts("Message", "Message", 0, 0, 7))
        assertTrue(watch.contains("val text = AccessibilityInsertionRules.foldSpaces(node.text?.toString().orEmpty())"))
        assertFalse(watch.contains("guardFix(current, event.beforeText?.toString(), change)"))
        // A space-type swap alone is no edit: the guard keeps the fix and the candidate path keeps its state.
        val guard = watch.substringAfter("private fun guardFix(").substringBefore("\n    }\n")
        assertTrue(guard.indexOf("if (change.after == before) return null") in 0 until guard.indexOf("trackRegion("))
        // The space-type swap is dropped at the event (isFoldedNoOp); the source read never skips an event on equal
        // texts, so a clear whose hint equals the old text still resets the candidate (Codex review m4).
        assertFalse(watch.contains("read.second == read.first"))
    }

    @Test
    fun `a space-type swap is a no-op and a real edit is not`() {
        assertTrue(isFoldedNoOp("Tell Mary Jane today", "Tell Mary\u00a0Jane today", 9, 1, 1))
        assertTrue(isFoldedNoOp("a b", "a b", 1, 1, 1))
        assertFalse(isFoldedNoOp("Tell Marry Jane today", "Tell Mary Jane today", 8, 0, 1))
        assertFalse(isFoldedNoOp(null, "a", 0, 1, 0))
        assertFalse(isFoldedNoOp("a", null, 0, 1, 1))
        // A clear whose after-text is a hint equal to the old text is a clear, not a no-op.
        assertFalse(isFoldedNoOp("Message", "Message", 0, 0, 7))
        // Indices that do not rebuild the after-text prove nothing.
        assertFalse(isFoldedNoOp("a b", "a b", 5, 1, 1))
    }

    @Test
    fun `the no-op is dropped before the confirm guard, the busy-read cancel and the revision bump`() {
        val handler = watch.substringAfter("fun onTextChanged(event: AccessibilityEvent) {").substringBefore("\n    }\n")
        val noOp = handler.indexOf("if (isFoldedNoOp(event.beforeText?.toString(), event.text.singleOrNull()?.toString(), event.fromIndex, event.addedCount, event.removedCount)) {")
        assertTrue(noOp > 0)
        assertTrue(noOp < handler.indexOf("if (current.deciding) {"))
        assertTrue(noOp < handler.indexOf("++current.eventRevision"))
        assertTrue(noOp < handler.indexOf("cancel(\"text_event_during_source_read\")"))
    }
}
