package com.envi.wispr.dictionary

import java.text.Normalizer
import java.util.Locale

/** The exact, bounded editor text and the span that a verified insertion added to it. */
internal class ObservedInsertion(val text: String, val start: Int, val end: Int) {
    init {
        require(start in 0 until end && end <= text.length)
    }
}

internal class FinishedEditCandidate(
    val original: String,
    val replacement: String,
    val context: String,
    val start: Int,
    val end: Int,
) {
    fun overlaps(start: Int, end: Int): Boolean = start >= 0 && end > start && start < this.end && end > this.start

    companion object {
        const val MAX_FIELD_CHARS = 4_096
        private const val MAX_EDIT_CHARS = 96
        private const val MAX_CONTEXT_SIDE_CHARS = 160

        /** Compare against the original insertion, not an intermediate half-typed word. */
        /** [onReject] receives the name of the check that refused (no text), for diagnostics only. */
        fun from(insertion: ObservedInsertion, edited: String, onReject: (String) -> Unit = {}): FinishedEditCandidate? {
            fun reject(check: String): FinishedEditCandidate? = null.also { onReject(check) }
            if (edited.length > MAX_FIELD_CHARS) return reject("field_over_limit")
            if (edited == insertion.text) return reject("text_unchanged")
            val original = insertion.text
            val prefix = original.commonPrefixWith(edited).length
            val suffix = original.substring(prefix).commonSuffixWith(edited.substring(prefix)).length
            val originalEnd = original.length - suffix
            val editedEnd = edited.length - suffix
            if (prefix < insertion.start || originalEnd > insertion.end) return reject("change_outside_dictated_span")

            var start = prefix
            while (start > insertion.start && wordPart(original[start - 1])) start--
            var oldEnd = originalEnd
            var newEnd = editedEnd
            while (oldEnd < insertion.end && wordPart(original[oldEnd])) {
                oldEnd++
                newEnd++
            }
            if (start >= oldEnd || start >= newEnd) return reject("empty_word_span")
            val heard = original.substring(start, oldEnd).trim()
            val corrected = edited.substring(start, newEnd).trim()
            if (!isPossibleTerm(heard)) return reject("heard_not_a_term")
            if (!isPossibleTerm(corrected)) return reject("correction_not_a_term")
            if (comparisonForm(heard) == comparisonForm(corrected)) return reject("case_or_form_only_change")
            val contentStart = start + edited.substring(start, newEnd).indexOf(corrected)
            val contextStart = maxOf(0, start - MAX_CONTEXT_SIDE_CHARS)
            val contextEnd = minOf(original.length, oldEnd + MAX_CONTEXT_SIDE_CHARS)
            return FinishedEditCandidate(
                heard, corrected, original.substring(contextStart, contextEnd),
                contentStart, contentStart + corrected.length,
            )
        }

        /** A letter, digit or combining mark: the one word-character rule (the #589 undo guard uses it too). */
        fun wordPart(char: Char): Boolean =
            char.isLetterOrDigit() || Character.getType(char) in Character.NON_SPACING_MARK.toInt()..Character.COMBINING_SPACING_MARK.toInt()

        private fun isPossibleTerm(text: String): Boolean =
            text.length in 1..MAX_EDIT_CHARS && text.any { it.isLetter() } &&
                text.all { wordPart(it) || it.isWhitespace() } &&
                text.splitToSequence(' ', '\t', '\n').count { it.isNotBlank() } in 1..4

        private fun comparisonForm(text: String): String =
            Normalizer.normalize(text, Normalizer.Form.NFC).lowercase(Locale.ROOT)
    }
}
