package com.envi.wispr.text

/** The one answer to "does a sentence or a list item start here?". */
internal object SentenceStart {
    private const val LINE_ENDS = "\n\r\u2028\u2029"
    private const val SENTENCE_ENDS = ".!?\u2026"

    internal fun isOpeningMark(ch: Char): Boolean = ch in "\"'([{\u201C\u2018\u00AB\u201E\u00BF\u00A1"

    internal fun isHorizontalSpace(ch: Char): Boolean =
        ch !in LINE_ENDS && ch != '\u000B' && ch != '\u000C' && ch != '\u0085' &&
            (ch.isWhitespace() || Character.isSpaceChar(ch))

    /**
     * True when only spaces and opening marks stand between [index] and the start of the text, the end of a
     * sentence, a line break, or a list marker (any dash, `*`, `+`, `•`, `#`, `1)`) at the start of its line.
     */
    fun isAt(text: CharSequence, index: Int): Boolean {
        var cursor = index - 1
        while (cursor >= 0 && (isHorizontalSpace(text[cursor]) || isOpeningMark(text[cursor]))) cursor--
        if (cursor < 0 || text[cursor] in SENTENCE_ENDS || text[cursor] in LINE_ENDS) return true
        var markerStart = cursor
        when (text[cursor]) {
            '-', '\u2013', '\u2014', '*', '+', '•' -> Unit
            '#' -> while (markerStart > 0 && text[markerStart - 1] == '#') markerStart--
            ')' -> {
                var digit = cursor - 1
                while (digit >= 0 && text[digit] in '0'..'9') digit--
                if (digit == cursor - 1) return false
                markerStart = digit + 1
            }
            else -> return false
        }
        var previous = markerStart - 1
        while (previous >= 0 && isHorizontalSpace(text[previous])) previous--
        return previous < 0 || text[previous] in LINE_ENDS
    }
}
