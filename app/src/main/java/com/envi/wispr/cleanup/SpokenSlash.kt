package com.envi.wispr.cleanup

import java.util.Locale

/** The reference's ordered slash reading table. Backslash remains under spoken punctuation. */
internal object SpokenSlash {
    private enum class Reading { WORD, PAIR, PREFIX, GLUE, UNRESOLVED }
    private data class Token(val raw: String, val core: String, val edge: Int)
    private val t = CleanupReferenceTables
    private const val HORIZONTAL = "[ \\t\\x0B\\u000C\\u00A0\\u202F]"
    private const val NOT_SPACE = "[^\\s\\u00A0\\u202F\\u2028\\u2029]"
    private val marker = cleaningRegex("$HORIZONTAL*(?:(?<=$NOT_SPACE),)?$HORIZONTAL*(?<![^\\s\\u00A0\\u202F\\u2028\\u2029\"'(\\[{“‘«])(back$HORIZONTAL*slash|(?:forward$HORIZONTAL+)?slash)(?![^\\s\\u00A0\\u202F\\u2028\\u2029.,;:!?])(?![.,;:!?]$NOT_SPACE)$HORIZONTAL*", RegexOption.IGNORE_CASE)
    private const val TITLE_ABBREVIATIONS = "mr|mrs|ms|dr|prof|sr|jr|st|mt|fr|sra|sig|dott|rev|hon|capt|col|lt|sgt|cmdr|adm|esq"
    private const val NON_TITLE_ABBREVIATIONS = "vs|etc|hr|ii|iii|iv|ave|blvd|rd|ln|hwy|ste|ft|dept|inc|ltd|corp|co|llc|llp|plc|approx|est|fig|vol|pp|cf|viz"
    private const val HORIZONTAL_REGEX = "(?:\\s|\\u00A0|\\u202F)"
    internal val sentenceBreak = cleaningRegex(
        "(?:(?<![^\\p{L}\\p{M}][\\p{L}\\p{M}])(?<!^[\\p{L}\\p{M}])(?<!\\b(?i:$TITLE_ABBREVIATIONS))(?!(?<=\\b(?i:$NON_TITLE_ABBREVIATIONS))\\.(?=[\"'”’»)\\]}]*+$HORIZONTAL_REGEX++[\"'“‘«(\\[{]*+(?:\\z|[^\\p{Lu}\"'“‘«(\\[{\\s\\u00A0\\u202F])))\\.|[!?…])[\"'”’»)\\]}]*+$HORIZONTAL_REGEX|\\R",
    )
    private val ewsnipSentinel = cleaningRegex("EWSNIP[0-9a-f]{32}")
    // Financial/business objects of the verb "slash"; excluded from bare command-prefix rules where "inventory" is an active slash command.
    private val slashVerbOnlyObjects = setOf(
        "prices", "costs", "budgets", "rates", "fares", "taxes", "jobs", "headcount",
        "spending", "expenses", "overhead", "wages", "salaries", "emissions",
    )
    private val slashNounModifiers = setOf("trees", "tires", "tyres", "wounds", "marks", "fiction", "pine", "chords")
    private val slashProseCompounds = mapOf("interest" to setOf("rate", "rates", "payment", "payments"))
    private val slashSentenceVerbs = setOf(
        "played", "performs", "performed", "cost", "costs", "cut", "cuts", "hurt", "hurts",
        "means", "makes", "takes", "went", "was", "were", "has", "had",
    )
    private fun isSpace(c: Char) = c.isWhitespace() || c == '\u00A0' || c == '\u202F'
    private fun horizontal(c: Char) = isSpace(c) && c != '\r' && c != '\n' && c != '\u2028' && c != '\u2029'
    /** What a neighbour may carry and still be the same word. A written symbol such as "+" or "~" is a neighbour itself. */
    private const val AROUND_A_WORD = "\"'“”‘’([{<«)]}>».,;:!?-—–*•"
    private fun core(raw: String, left: Boolean): String {
        var value = raw.trim { it in AROUND_A_WORD }
        if (left) value = value.substringAfterLast('/').substringAfterLast('\\')
        else value = value.substringBefore('/').substringBefore('\\')
        return value.replace('’', '\'').lowercase(Locale.ROOT)
    }
    private fun before(text: String, position: Int): Token {
        var end = position
        while (end > 0 && horizontal(text[end - 1])) end--
        var start = end
        while (start > 0 && !isSpace(text[start - 1])) start--
        val raw = text.substring(start, end)
        return Token(raw, core(raw, true), start)
    }
    private fun after(text: String, position: Int): Token {
        var start = position
        while (start < text.length && horizontal(text[start])) start++
        var end = start
        while (end < text.length && !isSpace(text[end])) end++
        val raw = text.substring(start, end)
        return Token(raw, core(raw, false), end)
    }
    private fun prefixLeft(word: String) = word in t.slashAuxiliaries || (word in t.slashPrepositions && word != "to") || word in t.slashAdverbs || word in t.slashSubordinators || word in t.slashCommandVerbs
    private fun spelledScheme(text: String, end: Int): Boolean {
        var position = end; var letters = ""
        repeat(5) {
            val word = before(text, position)
            if (word.core.length != 1 || word.core[0] !in 'a'..'z') return false
            letters = word.core + letters
            if (letters in t.slashSchemes) return true
            position = word.edge
        }
        return false
    }
    private fun hasBoundaryAfter(text: String, from: Int, commandStart: Int): Boolean =
        sentenceBreak.containsMatchIn(text.substring(from, minOf(text.length, commandStart + 1)))

    private fun reading(left: Token, right: Token, beforeLeft: Token, afterRight: String, previous: Reading?, capitalName: Boolean, leftScheme: Boolean, earlierScheme: Boolean, endSentence: Boolean, forward: Boolean): Reading {
        val l = if (endSentence) "" else left.core; val r = right.core
        val leftMarker = l == "backslash" || (l == "slash" && beforeLeft.core == "back")
        val clause = left.raw.lastOrNull()?.let { it in ",;:.!?" } == true
        val adjacent = !endSentence && (beforeLeft.core == "slash" || leftMarker) && (previous == Reading.GLUE || previous == Reading.PAIR || (previous == Reading.PREFIX && !clause))
        if (r.isEmpty()) return if (leftMarker && previous == Reading.GLUE) Reading.GLUE else Reading.UNRESOLVED
        if (capitalName) return Reading.WORD
        if (r == "slash") return if (l in t.slashSchemes || leftScheme) {
            if ('.' in afterRight || leftScheme) Reading.GLUE else Reading.UNRESOLVED
        } else if (l.isEmpty() || prefixLeft(l)) Reading.PREFIX else Reading.UNRESOLVED
        if (l == "slash") return if ((beforeLeft.core in t.slashSchemes || earlierScheme) && previous == Reading.GLUE) Reading.GLUE else if (previous == Reading.PREFIX) Reading.WORD else Reading.UNRESOLVED
        val chain = afterRight == "slash"
        val pronouns = t.slashSubjectPronouns + t.slashObjectPronouns
        if (("$l/$r" in t.slashFunctionPairs || (l in pronouns && r in pronouns) || (l in t.slashPossessives && r in t.slashPossessives)) && (!clause || chain)) return Reading.PAIR
        if ((left.raw.isNotEmpty() && l.isEmpty() && !endSentence) || left.raw == "A") return Reading.GLUE
        if (l in t.slashModalsAndNegators || l in t.slashSubjectPronouns || l == "back") return Reading.WORD
        if (r in t.slashDeterminers || r in pronouns || r in t.slashAuxiliaries || r in t.slashModalsAndNegators || r in t.slashConjunctions || r in t.slashIndefinites) return Reading.WORD
        val proseAfter = afterRight in t.slashDeterminers || afterRight in pronouns
        if (r in t.slashPrepositions && (!adjacent || proseAfter)) return Reading.WORD
        if (r in t.slashParticles) return Reading.WORD
        if (afterRight in t.slashCommandNouns) return Reading.PREFIX
        val compoundProse = afterRight in slashProseCompounds[r].orEmpty()
        val hasUrlOrPathLeft = '.' in left.core || '/' in left.raw || ((left.core in t.slashSchemes || left.core.length == 1) && left.raw.endsWith(':'))
        val canBlockProse = !forward && !adjacent && !chain && !hasUrlOrPathLeft && l !in t.slashCommandVerbs
        if (canBlockProse) {
            val isProseVerbObject = r in slashVerbOnlyObjects
            val isNounModifier = r in slashNounModifiers || compoundProse
            if (isNounModifier) return Reading.WORD
            if (l.isEmpty() && (r in slashSentenceVerbs || (isProseVerbObject && r != "prices"))) return Reading.WORD
            if (l in t.slashAdverbs && (isProseVerbObject || r == "inventory")) return Reading.WORD
            if (l == "to" && beforeLeft.core == "back" && isProseVerbObject) return Reading.WORD
            if (clause && previous != Reading.PREFIX && isProseVerbObject) return Reading.WORD
        }
        if (l in t.slashDeterminers) return Reading.WORD
        if (adjacent) return Reading.GLUE
        if (l == "to") return if (chain || beforeLeft.core in t.slashDestinationWords) Reading.PREFIX else Reading.UNRESOLVED
        if (l in t.slashConjunctions) return if (previous == Reading.PREFIX || beforeLeft.core == "ahead") Reading.PREFIX else Reading.UNRESOLVED
        if (previous == Reading.PREFIX && clause) return Reading.PREFIX
        if (clause && !chain) return Reading.PREFIX
        if (l == "off" && beforeLeft.core in t.slashParticleVerbs) return Reading.PREFIX
        if (l in t.slashDiscourse) return if (beforeLeft.core.isEmpty()) Reading.PREFIX else Reading.GLUE
        if (l in t.slashCommandVerbs && beforeLeft.core in t.slashDeterminers) return Reading.GLUE
        if (l.isEmpty() || prefixLeft(l)) return Reading.PREFIX
        if (canBlockProse && (r in slashVerbOnlyObjects || r == "inventory")) return Reading.WORD
        return Reading.GLUE
    }
    fun apply(text: String, punctuation: Boolean): String {
        var previous: Reading? = null; var previousEnd = 0; var wrote = false
        val result = marker.replace(text) { m ->
            val group = m.groups[1]!!
            if (hasBoundaryAfter(text, previousEnd, group.range.first)) previous = null
            previousEnd = group.range.last + 1
            val command = group.value
            if (command.lowercase(Locale.ROOT).startsWith("back")) {
                previous = if (punctuation) Reading.GLUE else Reading.WORD
                if (punctuation) (if (',' in m.value) ",\\" else "\\") else m.value
            } else {
                val left = before(text, group.range.first)
                var right = after(text, group.range.last + 1)
                if (right.core == "forward" && after(text, right.edge).core == "slash") right = after(text, right.edge)
                var earlier = before(text, left.edge)
                if (left.core == "slash" && earlier.core == "forward") earlier = before(text, earlier.edge)
                val next = after(text, right.edge)
                val nextCore = if (next.core == "forward" && after(text, next.edge).core == "slash") "slash" else next.core
                val hasOpenerLeft = left.core.isEmpty() && left.raw.isNotEmpty() && left.raw.all { it in "\"'“‘«([{" }
                val boundaryAnchor = if (hasOpenerLeft) earlier else left
                val gapStart = boundaryAnchor.edge + boundaryAnchor.raw.length
                val crossedNewline = boundaryAnchor.raw.isNotEmpty() && text.substring(gapStart, group.range.first).any { it in "\r\n\u2028\u2029" }
                val endSentence = crossedNewline || (boundaryAnchor.core.isNotEmpty() && hasBoundaryAfter(text, boundaryAnchor.edge, group.range.first))
                val sentenceStart = boundaryAnchor.raw.isEmpty() || crossedNewline || if (boundaryAnchor.core.isEmpty()) boundaryAnchor.raw.lastOrNull()?.let { it in ".!?…" } == true else endSentence
                val title = command.split(cleaningRegex("[\\s\\u00A0\\u202F]+")).all { it.first().isUpperCase() && it.drop(1).none(Char::isUpperCase) }
                val decision = reading(left, right, earlier, nextCore, previous, title && !sentenceStart, spelledScheme(text, left.edge + left.raw.length), spelledScheme(text, earlier.edge + earlier.raw.length), endSentence, command.startsWith("forward", ignoreCase = true))
                previous = decision
                when (decision) {
                    Reading.WORD, Reading.UNRESOLVED -> m.value
                    Reading.PAIR, Reading.GLUE -> if (right.core == "slash" && left.core in t.slashSchemes && !left.raw.endsWith(':')) ":/" else "/"
                    Reading.PREFIX -> {
                        if (!ewsnipSentinel.containsMatchIn(right.raw)) wrote = true
                        if (left.raw.isEmpty()) "/" else text.substring(m.range.first, group.range.first) + "/"
                    }
                }
            }
        }
        return if (wrote && cleaningRegex("^\\s*(/[\\p{L}\\p{N}_][\\p{L}\\p{N}_-]*)\\s*\\.?\\s*$").matches(result)) result.trim().removeSuffix(".").trim().lowercase(Locale.ROOT) else result
    }
}
