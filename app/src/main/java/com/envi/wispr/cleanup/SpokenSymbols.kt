package com.envi.wispr.cleanup

import java.util.Locale

/**
 * Spoken brackets, quotes and other symbols ("open paren", "close quote", "underscore"), with macOS's words and
 * spacing. English only, under the Spoken punctuation switch.
 *
 * It runs before the spoken marks are written. A spoken "comma" is still a word then, so the only commas it can drop
 * inside a pair are the ones the speech engine writes at a pause: "open paren, urgent, close paren" is "(urgent)".
 */
internal object SpokenSymbols {
    /** How a symbol sits against its neighbours. */
    private enum class Spacing {
        /** Keeps the space before it and joins the next word: `(`. */
        OPENS,

        /** Joins the word before it and keeps the space after it: `)`. */
        CLOSES,

        /** Joins both sides: `_`. */
        JOINS,

        /** One space on each side: `&`. */
        SPACED,
    }

    private class Symbol(val mark: String, val spacing: Spacing)

    // No bare "quote", "dash", "star" or "dot": they are ordinary words. No "open bracket": it is "(" in the UK, "[" in the US.
    private val symbols: Map<String, Symbol> = buildMap {
        fun add(mark: String, spacing: Spacing, vararg spoken: String) = spoken.forEach { put(it, Symbol(mark, spacing)) }
        add("(", Spacing.OPENS, "open parenthesis", "open paren", "left parenthesis", "left paren")
        add(")", Spacing.CLOSES, "close parenthesis", "close paren", "right parenthesis", "right paren")
        add("[", Spacing.OPENS, "open square bracket", "left square bracket")
        add("]", Spacing.CLOSES, "close square bracket", "right square bracket")
        add(
            "{", Spacing.OPENS, "open curly bracket", "open curly brace", "open brace", "left curly bracket",
            "left curly brace", "left brace",
        )
        add(
            "}", Spacing.CLOSES, "close curly bracket", "close curly brace", "close brace", "right curly bracket",
            "right curly brace", "right brace",
        )
        add("<", Spacing.OPENS, "open angle bracket", "left angle bracket")
        add(">", Spacing.CLOSES, "close angle bracket", "right angle bracket")
        add(
            "\"", Spacing.OPENS, "open double quote", "begin double quote", "open quotes", "begin quotes", "open quote",
            "begin quote",
        )
        add(
            "\"", Spacing.CLOSES, "close double quote", "end double quote", "close quotes", "end quotes", "close quote",
            "end quote", "unquote",
        )
        add("'", Spacing.OPENS, "open single quote", "begin single quote")
        add("'", Spacing.CLOSES, "close single quote", "end single quote")
        add("-", Spacing.JOINS, "hyphen")
        add("_", Spacing.JOINS, "underscore")
        add("'", Spacing.JOINS, "apostrophe")
        add("\u2014", Spacing.JOINS, "em dash")
        add("\u2013", Spacing.SPACED, "en dash")
        add("\u2026", Spacing.CLOSES, "ellipsis")
        add("&", Spacing.SPACED, "ampersand")
        add("+", Spacing.SPACED, "plus sign")
        add("=", Spacing.SPACED, "equals sign", "equal sign")
        add("|", Spacing.SPACED, "vertical bar")
        add("*", Spacing.CLOSES, "asterisk")
        add("#", Spacing.OPENS, "hash sign", "number sign")
        add("~", Spacing.OPENS, "tilde")
    }

    /** After one of these the name is a thing being talked about: "use an asterisk for the footnote". */
    private val determiners = setOf(
        "a", "an", "the", "this", "that", "each", "every", "my", "your", "our", "their", "his", "her", "its",
    )

    /**
     * Stands beside a symbol where a spoken slash or backslash still has to be read, because [SpokenSlash] only reads
     * one that stands as a word of its own. The caller removes it afterwards.
     */
    const val SLASH_GAP = '\u200A'

    private const val HORIZONTAL = "[ \\t\\u00A0]"
    private val horizontal = charArrayOf(' ', '\t', '\u00A0')
    private val blanks = cleaningRegex("$HORIZONTAL+")
    private val command = cleaningRegex(
        "(?<![\\p{L}\\p{M}\\p{N}_-])(?:" +
            symbols.keys.sortedByDescending(String::length).joinToString("|") { it.replace(" ", "$HORIZONTAL+") } +
            ")(?![\\p{L}\\p{M}\\p{N}_-])",
        RegexOption.IGNORE_CASE,
    )

    /** The engine glues a spoken hyphen to the word before it: "well-hyphen known", "well-hyphened known". */
    private val gluedHyphen = cleaningRegex("(\\p{L})-hyphen(?:ed)?\\b", RegexOption.IGNORE_CASE)
    private val markAhead =
        cleaningRegex("\\A$HORIZONTAL*(?:${DeterministicCleanup.markAndBreakNames})\\b", RegexOption.IGNORE_CASE)

    // A spoken slash with the boundaries SpokenSlash asks for on its far side.
    private const val SLASH = "(?:back[^\\S\\r\\n]*slash|(?:forward[^\\S\\r\\n]+)?slash)"
    private const val OPENERS = "\"'([{\u201C\u2018\u00AB"
    private val slashAhead = cleaningRegex("\\A$SLASH(?![^\\s.,;:!?])(?![.,;:!?]\\S)", RegexOption.IGNORE_CASE)
    private val slashBehind = cleaningRegex("(?<![^\\s${OPENERS.replace("[", "\\[")}])$SLASH\\z", RegexOption.IGNORE_CASE)

    private const val NO_SPACE_AFTER = "([{<\u201C\u2018\u201E\u00AB"
    private const val NO_SPACE_BEFORE = ".,;:!?)]}>\u201D\u2019\u00BB\u2026"

    /** [keepSlashGap] is false when the text already holds a [SLASH_GAP] of its own, which must not be removed later. */
    fun apply(text: String, keepSlashGap: Boolean): String {
        val source = gluedHyphen.replace(text, "$1 hyphen")
        var out = ""
        var cursor = 0
        var previous: Spacing? = null
        for (match in command.findAll(source)) {
            val gap = gapAfter(previous, source.substring(cursor, match.range.first), out, keepSlashGap)
            cursor = match.range.last + 1
            out += gap
            if (out.trimEnd().takeLastWhile(Char::isLetter).lowercase(Locale.ROOT) in determiners) {
                out += match.value
                previous = null
                continue
            }
            val symbol = symbols.getValue(blanks.replace(match.value, " ").lowercase(Locale.ROOT))
            out = when (symbol.spacing) {
                Spacing.OPENS -> out + symbol.mark
                Spacing.CLOSES, Spacing.JOINS -> {
                    val before = withoutPauseCommaAtEnd(out)
                    before + (if (keepSlashGap && slashBehind.containsMatchIn(before)) "$SLASH_GAP" else "") + symbol.mark
                }
                Spacing.SPACED -> {
                    val before = out.trimEnd(*horizontal)
                    val after = source.substring(cursor).trimStart(*horizontal)
                    // A straight quote both opens and closes, so only the command can say which one it was.
                    val opened = previous == Spacing.OPENS && gap.isEmpty()
                    val left = if (opened || before.isEmpty() || before.last() in "\r\n$NO_SPACE_AFTER") "" else " "
                    val right = if (after.isEmpty() || after.first() in "\r\n$NO_SPACE_BEFORE") "" else " "
                    before + left + symbol.mark + right
                }
            }
            previous = symbol.spacing
        }
        return out + gapAfter(previous, source.substring(cursor), out, keepSlashGap)
    }

    /** The words after a written symbol: what joins it loses its space, and a pause comma that would land inside a pair. */
    private fun gapAfter(previous: Spacing?, words: String, written: String, keepSlashGap: Boolean): String {
        if (previous == null || previous == Spacing.CLOSES) return words
        val text = if (previous == Spacing.SPACED) words else withoutPauseCommaAtStart(words)
        // A spoken mark is only read with a space before it: "open paren comma close paren" is "(,)".
        if (markAhead.containsMatchIn(text)) return text
        val rest = text.trimStart(*horizontal)
        val last = written.last()
        val hidesSlash = !last.isWhitespace() && last !in OPENERS && slashAhead.containsMatchIn(rest)
        return if (keepSlashGap && hidesSlash) "$SLASH_GAP$rest" else rest
    }

    /** One comma is a pause. Two in a row are not. */
    private fun withoutPauseCommaAtStart(text: String): String {
        val rest = text.trimStart(*horizontal)
        val pause = rest.startsWith(',') && !rest.drop(1).trimStart(*horizontal).startsWith(',')
        return if (pause) rest.drop(1) else text
    }

    private fun withoutPauseCommaAtEnd(text: String): String {
        val rest = text.trimEnd(*horizontal)
        val pause = rest.endsWith(',') && !rest.dropLast(1).trimEnd(*horizontal).endsWith(',')
        return if (pause) rest.dropLast(1).trimEnd(*horizontal) else rest
    }
}
