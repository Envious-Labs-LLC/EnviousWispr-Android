package com.envi.wispr.paste

import com.envi.wispr.insertion.InsertionText
import com.envi.wispr.paste.AccessibilityInsertionRules.SurroundingWindow
import com.envi.wispr.paste.AccessibilityInsertionRules.WINDOW_CHARS
import com.envi.wispr.paste.AccessibilityInsertionRules.foldSpaces
import com.envi.wispr.text.UnspacedWriting
import java.security.MessageDigest
import kotlin.math.abs

/**
 * The full stop Casual mode left off the last take, and how to recognise that take's ending again. It lives in memory
 * only and never holds the words: a digest of the last [WINDOW_CHARS] characters, a caret position and the field.
 * When nothing shows where the take landed, its ending is unknown: no join, but the stop is still owed.
 */
internal class PendingFullStop private constructor(
    private val mark: Char,
    /** The pinned field's key; the runner offers this only to a take pinned to the same one. */
    val field: Any,
    private val ending: Ending?,
) {
    private class Ending(val caret: Int, val digest: ByteArray)

    /** The take can be recognised again, so a [joinWith] that answers null means the user changed something since. */
    val recognisable: Boolean get() = ending != null

    /**
     * One write that finishes the earlier sentence and starts the next. [payload] replaces the characters from
     * [start] to [end], which are the one space after the earlier take or nothing; [before] is the text left of them.
     */
    data class Join(val start: Int, val end: Int, val payload: String, val before: String)

    /**
     * How [text] joins the earlier take, or null for an ordinary insertion. [window] is the read around the caret and
     * [fieldLength] the node's own length, the proof that the read reaches the end of the field. Anything the user
     * did since that is not plainly "nothing" answers null: a selection, text after the caret, a moved caret, a line
     * break, a changed ending. So does a take that brings its own mark (", and then").
     */
    fun joinWith(text: String, window: SurroundingWindow, fieldLength: Int?): Join? {
        val last = ending ?: return null
        val first = text.firstOrNull() ?: return null
        if (first.isWhitespace() || first in OWN_MARKS) return null
        if (window.selected.isNotEmpty() || window.after.isNotBlank()) return null
        if (fieldLength == null || !window.coversDocumentEnd(fieldLength)) return null
        val at = window.offset + window.before.length
        if (abs(at - last.caret) > 1) return null
        val ended = window.before.trimEnd()
        val gap = foldSpaces(window.before.substring(ended.length))
        if (gap.isNotEmpty() && gap != " " || !digestOf(ended).contentEquals(last.digest)) return null

        val stopped = ended + mark
        val left = if (UnspacedWriting.endsAt(ended) || UnspacedWriting.startsAt(text)) stopped else "$stopped "
        val next = InsertionText.smartPayload(left + window.after, text, left.length, left.length)
        return Join(at - gap.length, at, left.substring(ended.length) + next, ended)
    }

    companion object {
        private const val OWN_MARKS = ".,!?;:%)]}\u2026\u3002\u3001\uFF0C\uFF01\uFF1F\u0964"

        /** Remembers [mark], and the take's ending when [landed] shows it at the end of the field. */
        fun after(mark: Char?, landed: SurroundingWindow?, field: Any?): PendingFullStop? =
            if (mark == null || field == null) null else PendingFullStop(mark, field, endingOf(landed))

        private fun endingOf(landed: SurroundingWindow?): Ending? {
            if (landed == null || landed.offset < 0 || landed.after.isNotBlank()) return null
            val ended = landed.before.trimEnd()
            return if (ended.isEmpty()) null else Ending(landed.offset + landed.before.length, digestOf(ended))
        }

        private fun digestOf(ended: String): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(foldSpaces(ended).takeLast(WINDOW_CHARS).toByteArray())
    }
}
