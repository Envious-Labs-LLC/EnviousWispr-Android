package com.envi.wispr.insertion

import com.envi.wispr.text.SentenceStart
import com.envi.wispr.text.UnspacedWriting
import java.util.Locale

internal object InsertionText {
    private const val CONTEXT_LIMIT = 64
    private const val SENTENCE_GOES_ON = ",;:-\u2013\u2014"
    private const val SENTENCE_OPENERS = "\"'([{\u201C\u2018"

    data class SmartPayloadPlan(
        val text: String,
        val changesDictatedText: Boolean,
        val appendedTrailingSpace: Boolean = false,
    )

    /** Where a dictation that opens with a capital goes on with a sentence: the text left of the caret, and the dictation. */
    data class ContinuationSeam(val left: String, val dictation: String)

    /**
     * The seam at which the dictation's first capital may be unwanted, or null when it stands as it is: a
     * new sentence, line or list item, a caret inside a word, or no lone capital to begin with. Whether the
     * word may lose it is `ContinuationCasing`'s question.
     */
    fun continuationSeam(existing: String, inserted: String, selectionStart: Int, selectionEnd: Int): ContinuationSeam? {
        if (selectionStart !in 0..existing.length || selectionEnd !in selectionStart..existing.length) return null
        val firstWord = inserted.takeWhile { !it.isWhitespace() }
        if (firstWord.firstOrNull()?.isUpperCase() != true) return null
        if (firstWord.drop(1).any(Char::isUpperCase) && !firstWord.startsWith("IJ")) return null
        val left = existing.substring(0, selectionStart).takeLast(CONTEXT_LIMIT)
        val right = existing.substring(selectionEnd).take(CONTEXT_LIMIT)
        if (selectionStart == selectionEnd && insideWord(left, right)) return null
        val before = left.trimEnd(SentenceStart::isHorizontalSpace).lastOrNull() ?: return null
        if (!before.isLetterOrDigit() && before !in SENTENCE_GOES_ON || SentenceStart.isAt(left, left.length)) return null
        return ContinuationSeam(left, inserted)
    }

    /**
     * Conservatively repairs only unambiguous editor seams. The full editor text is never
     * retained or logged, and only a small window on either side of the selection is inspected.
     */
    fun smartPayload(
        existing: String,
        inserted: String,
        selectionStart: Int,
        selectionEnd: Int,
    ): String = smartPayloadPlan(existing, inserted, selectionStart, selectionEnd).text

    fun smartPayloadPlan(
        existing: String,
        inserted: String,
        selectionStart: Int,
        selectionEnd: Int,
        opensSentence: Boolean = false,
    ): SmartPayloadPlan {
        if (inserted.isBlank()) return SmartPayloadPlan(inserted, false)
        if (selectionStart !in 0..existing.length ||
            selectionEnd !in selectionStart..existing.length
        ) {
            return SmartPayloadPlan(inserted, false)
        }
        val start = selectionStart
        val end = selectionEnd
        val left = existing.substring(0, start).takeLast(CONTEXT_LIMIT)
        val right = existing.substring(end).take(CONTEXT_LIMIT)

        // A caret inside an existing word is ambiguous. Preserve the dictated text exactly.
        if (start == end && insideWord(left, right)) return SmartPayloadPlan(inserted, false)

        var payload = if (opensSentence) inserted else removeDuplicateSeamWord(inserted, left, fromStart = true)
        payload = removeDuplicateSeamWord(payload, right, fromStart = false)
        payload = capitalizeAtSentenceStart(payload, left, opensSentence)

        val first = payload.firstOrNull()
        val leftLast = left.lastOrNull()
        if (leftLast != null && !leftLast.isWhitespace() && first != null &&
            !first.isWhitespace() && !attachesToLeft(first) && !opensRight(leftLast) &&
            !UnspacedWriting.endsAt(left) && !UnspacedWriting.startsAt(payload)
        ) {
            payload = " $payload"
        }

        val last = payload.lastOrNull()
        val rightFirst = right.firstOrNull()
        val needsTrailingSpace = last != null && !last.isWhitespace() &&
            !opensRight(last) && !UnspacedWriting.endsAt(payload) && !UnspacedWriting.startsAt(right) && when {
                rightFirst == null -> true
                rightFirst.isWhitespace() -> false
                attachesToLeft(rightFirst) -> false
                else -> true
            }
        if (needsTrailingSpace) payload += " "
        return SmartPayloadPlan(
            text = payload,
            changesDictatedText = payload != inserted,
            appendedTrailingSpace = needsTrailingSpace,
        )
    }

    fun mergeAtSelection(
        existing: String,
        inserted: String,
        selectionStart: Int,
        selectionEnd: Int,
    ): String {
        val start = selectionStart.coerceIn(0, existing.length)
        val end = selectionEnd.coerceIn(start, existing.length)
        return existing.substring(0, start) + inserted + existing.substring(end)
    }

    private fun insideWord(left: String, right: String): Boolean {
        val betweenWordCharacters = left.lastOrNull()?.isLetterOrDigit() == true &&
            right.firstOrNull()?.isLetterOrDigit() == true
        val afterWordJoiner = left.lastOrNull()?.let { it in "'\u2019-" } == true &&
            left.dropLast(1).lastOrNull()?.isLetterOrDigit() == true
        val beforeWordJoiner = right.firstOrNull()?.let { it in "'\u2019-" } == true &&
            right.drop(1).firstOrNull()?.isLetterOrDigit() == true
        return betweenWordCharacters || afterWordJoiner || beforeWordJoiner
    }

    private fun capitalizeAtSentenceStart(
        value: String,
        left: String,
        opensSentence: Boolean = false,
    ): String {
        val sentenceStart = opensSentence ||
            SentenceStart.isAt(left, left.length) ||
            endsWithSentenceStop(left)
        if (!sentenceStart) return value
        val index = value.indexOfFirst { !it.isWhitespace() && it !in SENTENCE_OPENERS && !SentenceStart.isOpeningMark(it) }
        if (index < 0 || !value[index].isLetter()) return value
        val firstWord = value.substring(index).takeWhile { it.isLetterOrDigit() || it in "'’_-" }
        if (firstWord.any(Char::isUpperCase)) return value
        val upper = value[index].uppercase(Locale.ROOT)
        if (upper == value[index].toString()) return value
        return value.replaceRange(index, index + 1, upper)
    }

    private fun endsWithSentenceStop(left: String): Boolean {
        val trimmed = left.trimEnd { it == ' ' || it == '\t' || it in "\"')]\u201D\u2019" }
        return trimmed.lastOrNull()?.let { it in ".!?\uFF01\uFF1F\u3002\u0964" } == true
    }

    private fun removeDuplicateSeamWord(value: String, context: String, fromStart: Boolean): String {
        val word = if (fromStart) {
            Regex("[\\p{L}\\p{N}']+$").find(context)?.value
        } else {
            Regex("^[\\p{L}\\p{N}']+").find(context)?.value
        } ?: return value
        val match = if (fromStart) {
            Regex("^[\\p{L}\\p{N}']+").find(value)
        } else {
            Regex("[\\p{L}\\p{N}']+$").find(value)
        } ?: return value
        if (!word.equals(match.value, ignoreCase = true)) return value
        return value.removeRange(match.range).trimStartIf(fromStart).trimEndIf(!fromStart)
    }

    private fun String.trimStartIf(enabled: Boolean): String = if (enabled) trimStart() else this
    private fun String.trimEndIf(enabled: Boolean): String = if (enabled) trimEnd() else this

    private fun attachesToLeft(char: Char): Boolean = char in ".,!?;:%)]}'\"\u2019\u201D\u00BB\u2026-/"
    private fun opensRight(char: Char): Boolean = SentenceStart.isOpeningMark(char) || char in "-/"
}
