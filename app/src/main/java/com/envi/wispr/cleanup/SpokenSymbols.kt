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

    private val closerOf = mapOf("(" to ")", "[" to "]", "{" to "}", "<" to ">", "\"" to "\"", "'" to "'")

    /** After one of these the name is a thing being talked about: "use an asterisk for the footnote". */
    private val determiners = setOf(
        "a", "an", "the", "this", "that", "each", "every", "my", "your", "our", "their", "his", "her", "its",
    )

    /**
     * Stands between a symbol and a spoken slash or mark that is still to be read, because those are only read as words
     * of their own: in "new line_total" the line break would be lost. The caller removes it afterwards.
     */
    const val WORD_GAP = '\u200A'

    private const val HORIZONTAL = "[ \\t\\u00A0]"
    private val horizontal = charArrayOf(' ', '\t', '\u00A0')
    private val blanks = cleaningRegex("$HORIZONTAL+")
    private val command = cleaningRegex(
        "(?<![\\p{L}\\p{M}\\p{N}_-])(?:" +
            symbols.keys.sortedByDescending(String::length)
                .joinToString("|") { notAfter(it) + it.replace(" ", "$HORIZONTAL+") + notBefore(it) } +
            ")(?![\\p{L}\\p{M}\\p{N}_-])",
        RegexOption.IGNORE_CASE,
    )

    /** What may not stand before a name, because the two are something else together: "example.com/hyphen", "quote unquote". */
    private fun notAfter(name: String): String = when {
        name == "unquote" -> "(?<![/@])(?<!\\bquote,?$HORIZONTAL)"
        ' ' !in name -> "(?<![/@])"
        else -> ""
    }

    /** What may not follow a name: "underscore.js", "plus sign up for it". */
    private fun notBefore(name: String): String = when {
        name.endsWith(" sign") -> "(?!$HORIZONTAL+(?:up|in|on|off)\\b)"
        name == "vertical bar" -> "(?!$HORIZONTAL+(?:chart|graph)s?\\b)"
        ' ' !in name -> "(?![.@/][\\p{L}\\p{N}])"
        else -> ""
    }

    /** The engine glues a spoken hyphen to the word before it: "well-hyphen known", "well-hyphened known". */
    private val gluedHyphen = cleaningRegex("(\\p{L})-hyphen(?:ed)?\\b", RegexOption.IGNORE_CASE)
    // With the engine's own mark, which goes only while a space still follows it: "New line. Underscore total".
    private val markBehind = cleaningRegex(
        "(?<!\\S)(?:${DeterministicCleanup.markAndBreakNames})(?:([.,;:!?])\\1?)?\\z",
        RegexOption.IGNORE_CASE,
    )
    private val markAhead =
        cleaningRegex("\\A$HORIZONTAL*(?:${DeterministicCleanup.markAndBreakNames})\\b", RegexOption.IGNORE_CASE)

    // A spoken slash with the boundaries SpokenSlash asks for on its far side.
    private const val SLASH = "(?:back[^\\S\\r\\n]*slash|(?:forward[^\\S\\r\\n]+)?slash)"
    private const val OPENERS = "\"'([{\u201C\u2018\u00AB"
    private val slashAhead = cleaningRegex("\\A$SLASH(?![^\\s.,;:!?])(?![.,;:!?]\\S)", RegexOption.IGNORE_CASE)
    private val slashBehind = cleaningRegex("(?<![^\\s${OPENERS.replace("[", "\\[")}])$SLASH\\z", RegexOption.IGNORE_CASE)

    private val justNamed = setOf("and", "or")

    /** Longer than any spoken slash or mark, so a long dictation is not searched from its start for every symbol. */
    private const val LONGEST_NAME = 64

    private const val NO_SPACE_AFTER = "([{<\u201C\u2018\u201E\u00AB"
    private const val NO_SPACE_BEFORE = ".,;:!?)]}>\u201D\u2019\u00BB\u2026"

    /** [keepWordGap] is false when the text already holds a [WORD_GAP] of its own, which must not be removed later. */
    fun apply(text: String, keepWordGap: Boolean): String {
        val source = gluedHyphen.replace(text, "$1 hyphen")
        var out = ""
        var cursor = 0
        var previous: Spacing? = null
        var insidePair = false
        for ((match, symbol, talkedAbout, paired) in commandsIn(source)) {
            val gap = gapAfter(previous, source.substring(cursor, match.range.first), out, insidePair, keepWordGap)
            cursor = match.range.last + 1
            insidePair = paired && symbol.spacing == Spacing.OPENS
            out += gap
            if (talkedAbout) {
                out += match.value
                previous = null
                continue
            }
            out = when (symbol.spacing) {
                Spacing.OPENS -> out + symbol.mark
                Spacing.CLOSES, Spacing.JOINS -> {
                    val before = withoutPauseCommaAtEnd(out)
                    val end = before.takeLast(LONGEST_NAME)
                    val hidesWord = slashBehind.containsMatchIn(end) || markBehind.containsMatchIn(end)
                    before + (if (keepWordGap && hidesWord) "$WORD_GAP" else "") + symbol.mark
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
        return out + gapAfter(previous, source.substring(cursor), out, insidePair, keepWordGap)
    }

    /** One spoken symbol name. [talkedAbout] leaves it as words, and [paired] says its other half is there too. */
    private data class Command(
        val match: MatchResult,
        val symbol: Symbol,
        val talkedAbout: Boolean,
        val paired: Boolean = false,
    ) {
        /** Everyday words as well ("12 open quotes", "he is done unquote"), so only half of a pair is a command. */
        val everyday get() = match.value.endsWith("quotes", ignoreCase = true) || match.value.equals("unquote", ignoreCase = true)
    }

    /**
     * Every symbol name in [source]. One after a determiner is talked about, but an opener and its closer are read
     * alike: "open quote I love that close quote" closes the quote, and "the open quote and the close quote" are
     * words. macOS leaves the first one half written.
     */
    private fun commandsIn(source: String): List<Command> {
        val found = command.findAll(source).map { match ->
            val wordBefore = source.substring(0, match.range.first).trimEnd().takeLastWhile(Char::isLetter)
            val symbol = symbols.getValue(blanks.replace(match.value, " ").lowercase(Locale.ROOT))
            Command(match, symbol, wordBefore.lowercase(Locale.ROOT) in determiners)
        }.toMutableList()
        val open = mutableListOf<Int>()
        for ((index, closer) in found.withIndex().toList()) {
            if (closer.symbol.spacing == Spacing.OPENS) open += index
            if (closer.symbol.spacing != Spacing.CLOSES) continue
            val openers = open.filter { closerOf[found[it].symbol.mark] == closer.symbol.mark }
            // A command passes over a name on its way to its own opener: "open quote my open quotes are up close quote".
            val pair = openers.lastOrNull { closer.talkedAbout || !onlyNamed(found[it], closer, source) }
                ?: openers.lastOrNull() ?: continue
            val words = onlyNamed(found[pair], closer, source)
            for (end in listOf(pair, index)) found[end] = found[end].copy(talkedAbout = words, paired = true)
            open.removeAll { it >= pair }
        }
        return found.map { if (it.everyday && !it.paired) it.copy(talkedAbout = true) else it }
    }

    /**
     * Whether a talked-about [opener] is no command for [closer] either: "our open quotes", "the open paren and close
     * paren", or one whose sentence ends first. The engine's stop at a pause just before the closer is no such end.
     */
    private fun onlyNamed(opener: Command, closer: Command, source: String): Boolean {
        if (!opener.talkedAbout) return false
        if (closer.talkedAbout || opener.everyday) return true
        val between = source.substring(opener.match.range.last + 1, closer.match.range.first)
        val upToPause = between.trimEnd { it.isWhitespace() || it in ".,;:!?" }.ifEmpty { between }
        return upToPause.trim(' ', ',').lowercase(Locale.ROOT) in justNamed || SpokenSlash.sentenceBreak.containsMatchIn(upToPause)
    }

    /** The words after a written symbol: what joins it loses its space, and the engine's mark for a pause beside it. */
    private fun gapAfter(
        previous: Spacing?, words: String, written: String, insidePair: Boolean, keepWordGap: Boolean,
    ): String {
        val text = when (previous) {
            null -> return words
            // The sentence already ended inside the pair: "(The new guy.). And" is "(The new guy.) And".
            Spacing.CLOSES -> return if (stoppedInsidePair(written)) withoutPauseMarkAtStart(words, ".") else words
            Spacing.OPENS -> withoutPauseMarkAtStart(words, if (insidePair) ".,;:!?" else ",")
            Spacing.JOINS -> withoutPauseMarkAtStart(words, ",")
            Spacing.SPACED -> words
        }
        // A spoken mark is only read with a space before it: "open paren comma close paren" is "(,)".
        if (markAhead.containsMatchIn(text)) return text
        val rest = text.trimStart(*horizontal)
        val last = written.last()
        val hidesSlash = !last.isWhitespace() && last !in OPENERS && slashAhead.containsMatchIn(rest)
        return if (keepWordGap && hidesSlash) "$WORD_GAP$rest" else rest
    }

    /** Whether [written] ends like "(The new guy.)". The dot of "(Acme Inc.)" is the word's own. */
    private fun stoppedInsidePair(written: String): Boolean {
        val end = written.takeLast(LONGEST_NAME)
        if (end.length < 2 || end.takeLast(1) !in closerOf.values || end[end.length - 2] !in ".!?\u2026") return false
        return end[end.length - 2] != '.' || !DeterministicCleanup.keepsItsDot(end.dropLast(2))
    }

    /** One of the engine's [marks] is a pause. Two in a row are not, and neither is the dot of ".com" or ".5". */
    private fun withoutPauseMarkAtStart(text: String, marks: String): String {
        val rest = text.trimStart(*horizontal)
        val mark = rest.firstOrNull() ?: return text
        val pause = mark in marks && !rest.drop(1).trimStart(*horizontal).startsWith(mark) &&
            (mark == ',' || rest.length > 1 && rest[1].isWhitespace())
        return if (pause) rest.drop(1) else text
    }

    /** One comma is a pause. Two in a row are not. */
    private fun withoutPauseCommaAtEnd(text: String): String {
        val rest = text.trimEnd(*horizontal)
        val pause = rest.endsWith(',') && !rest.dropLast(1).trimEnd(*horizontal).endsWith(',')
        return if (pause) rest.dropLast(1).trimEnd(*horizontal) else rest
    }
}
