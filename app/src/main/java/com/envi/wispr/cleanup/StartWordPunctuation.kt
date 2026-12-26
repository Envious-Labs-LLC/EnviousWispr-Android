package com.envi.wispr.cleanup

import java.text.BreakIterator
import java.text.Normalizer
import java.util.Locale

internal data class StartWordPunctuationResult(
    val text: String,
    val rulesFired: Int,
    val spokenFinalFullStop: Boolean = false,
)

/**
 * Start-word spoken punctuation for non-English languages (#2450, #3594, #3738, #5065, #1677),
 * ported from macOS `InverseTextNormalizer+StartWordPunctuation.swift`,
 * `InverseTextNormalizer+RecognizerMarks.swift`, and `InverseTextNormalizer+SpokenSymbols.swift`.
 */
internal object StartWordPunctuation {
    private const val HORIZONTAL_SPACE = "[ \\t\\u00A0]"
    private const val SEPARATOR_SPACE = "[ \\t\\u00A0\\u202F]"

    private val onlyClosersAndSpace = cleaningRegex("^[\\s\\u201D\\u2019\"')\\]}\\u00BB]*$")
    private val closerSet = setOf('\u201D', '\u2019', '"', '\'', ')', ']', '}', '\u00BB')
    private val spacingSet = setOf(' ', '\u00A0', '\u202F')
    private val tightAfter = setOf('(', '[', '{', '<', '\u201C', '\u2018', '\u201E', '\u00AB')
    private val tightBefore = setOf('.', ',', ';', ':', '!', '?', ')', ']', '}', '>', '\u201D', '\u2019', '\u00BB', '\u2026')
    private val singleUpperLetter = cleaningRegex("^\\p{Lu}$")
    private val dottedInitialism = cleaningRegex("\\p{L}\\.\\p{L}$")

    private val commonDotAbbreviations: Set<String> =
        "mr mrs ms dr prof hr fr sr sra sig dott jr st mt vs etc ii iii iv".split(' ').toSet()
    private val languageDotAbbreviations: Map<String, Set<String>> = mapOf(
        "en" to "rev hon capt col lt sgt cmdr adm esq ave blvd rd ln hwy ste ft dept inc ltd corp co llc llp plc approx est fig vol pp cf viz".split(' ').toSet(),
        "de" to "str pl ca bzw usw vgl evtl inkl zzgl nr abs abb aufl bd gmbh".split(' ').toSet(),
        "fr" to "mme mlle mm av bd rte env approx réf fig vol éd sarl sas".split(' ').toSet(),
        "es" to "srta dra ud uds av avda ctra aprox pág págs núm fig".split(' ').toSet(),
        "it" to "sig.ra sig.na dott.ssa ing avv arch rag geom ecc cfr pag pagg num art fig srl spa".split(' ').toSet(),
    )

    fun apply(
        text: String,
        language: String,
        startWord: String,
        englishPeriodWord: Boolean = true,
        protectedSentinels: List<String> = emptyList(),
    ): StartWordPunctuationResult {
        val unchanged = StartWordPunctuationResult(text = text, rulesFired = 0)
        val rules = SpokenPunctuationRules.activeStartWordRules(language, englishPeriodWord) ?: return unchanged
        val start = Normalizer.normalize(startWord.trim(), Normalizer.Form.NFC)

        val commandText = separatingPortugueseStartWord(text, language, start, rules)
        val (afterSymbols, symbolsFired) = applySymbolCommands(commandText, rules, start)

        val ruleByKey = HashMap<String, SpokenPunctuationRule>()
        val breakForms = mutableListOf<String>()
        val markForms = mutableListOf<String>()
        for (rule in rules) {
            if (rule.command.role == SpokenPunctuationRole.SYMBOL) continue
            val isBreak = rule.command == SpokenPunctuationCommand.LINE_BREAK ||
                rule.command == SpokenPunctuationCommand.PARAGRAPH_BREAK
            for (form in rule.spokenForms) {
                val normalized = Normalizer.normalize(form, Normalizer.Form.NFC)
                ruleByKey[formKey(normalized)] = rule
                if (isBreak) breakForms += normalized else markForms += normalized
            }
        }

        val pattern = cleaningRegex(startWordPattern(start, breakForms, markForms), RegexOption.IGNORE_CASE)
        val mergedText = mergeRepeatedCommand(
            text = afterSymbols,
            forms = alternation(breakForms + markForms),
            startWord = if (start.isEmpty()) "" else literal(start),
        )
        val matches = pattern.findAll(mergedText).toList()
        if (matches.isEmpty()) {
            return if (symbolsFired == 0) unchanged
            else StartWordPunctuationResult(text = mergedText, rulesFired = symbolsFired)
        }

        val out = StringBuilder(mergedText.length)
        var cursor = 0
        var pendingCapital = false
        var fired = symbolsFired
        var finalFullStop = false
        val bareGuillemet = rules.firstOrNull { it.command == SpokenPunctuationCommand.OPEN_QUOTE }?.replacement == "\u00AB"

        for (match in matches) {
            val startIdx = match.range.first
            val endIdx = match.range.last + 1
            val gap = mergedText.substring(cursor, startIdx)
            if (pendingCapital) {
                val (capitalized, stillPending) = capitalizing(gap, protectedSentinels)
                out.append(capitalized)
                pendingCapital = stillPending
            } else {
                out.append(gap)
            }
            cursor = endIdx

            if (gap.any { !isUnicodeWhitespace(it) }) finalFullStop = false
            val form = match.groups[1]?.value ?: match.groups[2]?.value ?: ""
            val rule = ruleByKey[formKey(form)]
            if (rule == null) {
                finalFullStop = false
                out.append(mergedText, startIdx, endIdx)
                pendingCapital = false
                continue
            }

            if (fired == 0 || !onlyClosersAndSpace.matches(gap)) {
                dropRecogniserMark(out, rule, start, language, protectedSentinels)
            }
            if (rule.command.role == SpokenPunctuationRole.MARK && out.endsWith("\u00AB") && !bareGuillemet) {
                out.append('\u00A0')
            }
            out.append(rule.replacement)
            fired++
            when (rule.command) {
                SpokenPunctuationCommand.PERIOD -> {
                    finalFullStop = true
                    pendingCapital = true
                }
                SpokenPunctuationCommand.LINE_BREAK, SpokenPunctuationCommand.PARAGRAPH_BREAK -> {
                    pendingCapital = true
                }
                SpokenPunctuationCommand.QUESTION_MARK, SpokenPunctuationCommand.EXCLAMATION_MARK -> {
                    finalFullStop = false
                    pendingCapital = true
                }
                SpokenPunctuationCommand.COMMA, SpokenPunctuationCommand.COLON, SpokenPunctuationCommand.SEMICOLON -> {
                    finalFullStop = false
                    pendingCapital = false
                }
                SpokenPunctuationCommand.OPEN_PARENTHESIS, SpokenPunctuationCommand.CLOSE_PARENTHESIS,
                SpokenPunctuationCommand.OPEN_SQUARE_BRACKET, SpokenPunctuationCommand.CLOSE_SQUARE_BRACKET,
                SpokenPunctuationCommand.OPEN_BRACE, SpokenPunctuationCommand.CLOSE_BRACE,
                SpokenPunctuationCommand.OPEN_ANGLE_BRACKET, SpokenPunctuationCommand.CLOSE_ANGLE_BRACKET,
                SpokenPunctuationCommand.OPEN_QUOTE, SpokenPunctuationCommand.CLOSE_QUOTE,
                SpokenPunctuationCommand.OPEN_SINGLE_QUOTE, SpokenPunctuationCommand.CLOSE_SINGLE_QUOTE,
                SpokenPunctuationCommand.HYPHEN, SpokenPunctuationCommand.UNDERSCORE,
                SpokenPunctuationCommand.APOSTROPHE, SpokenPunctuationCommand.EM_DASH,
                SpokenPunctuationCommand.EN_DASH, SpokenPunctuationCommand.ELLIPSIS,
                SpokenPunctuationCommand.AMPERSAND, SpokenPunctuationCommand.PLUS_SIGN,
                SpokenPunctuationCommand.EQUALS_SIGN, SpokenPunctuationCommand.VERTICAL_BAR,
                SpokenPunctuationCommand.ASTERISK, SpokenPunctuationCommand.HASH_SIGN,
                SpokenPunctuationCommand.TILDE -> Unit
            }
        }

        val tail = mergedText.substring(cursor)
        if (pendingCapital) {
            val (capitalized, _) = capitalizing(tail, protectedSentinels)
            out.append(capitalized)
        } else {
            out.append(tail)
        }
        if (tail.any { !isUnicodeWhitespace(it) }) finalFullStop = false
        return StartWordPunctuationResult(text = out.toString(), rulesFired = fired, spokenFinalFullStop = finalFullStop)
    }

    fun hasStartWordCommand(
        text: String,
        language: String,
        startWord: String,
        englishPeriodWord: Boolean = true,
    ): Boolean {
        val start = Normalizer.normalize(startWord.trim(), Normalizer.Form.NFC)
        if (start.isEmpty()) return false
        val rules = SpokenPunctuationRules.activeStartWordRules(language, englishPeriodWord) ?: return false
        val breakForms = mutableListOf<String>()
        val markForms = mutableListOf<String>()
        for (rule in rules) {
            val isBreak = rule.command == SpokenPunctuationCommand.LINE_BREAK ||
                rule.command == SpokenPunctuationCommand.PARAGRAPH_BREAK
            for (form in rule.spokenForms) {
                val normalized = Normalizer.normalize(form, Normalizer.Form.NFC)
                if (isBreak) breakForms += normalized else markForms += normalized
            }
        }
        val pattern = cleaningRegex(startWordPattern(start, breakForms, markForms), RegexOption.IGNORE_CASE)
        val commandText = separatingPortugueseStartWord(text, language, start, rules)
        return pattern.containsMatchIn(commandText)
    }

    // MARK: - Portuguese start-word separator (#5065)

    private fun separatingPortugueseStartWord(
        text: String,
        language: String,
        start: String,
        rules: List<SpokenPunctuationRule>,
    ): String {
        if (SpokenPunctuationRules.baseCode(language) != "pt") return text
        if ('-' !in text && '\u2010' !in text) return text
        val defaultWord = SpokenPunctuationRules.defaultStartWord(language) ?: return text
        if (!start.equals(defaultWord, ignoreCase = true)) return text
        val opening = "[\\p{Ps}\\p{Pi}\"']*"
        val closing = "[\\p{Pe}\\p{Pf}\"'.,;:!?\\u2026]*(?=\\s|\\z)"
        val forms = alternation(rules.flatMap { it.spokenForms })
        val wholeForm = "(?>(?:$forms)\\b)"
        val pattern = cleaningRegex(
            "(?<!\\S)($opening${literal(start)})[-\\u2010](?=$wholeForm$closing)",
            RegexOption.IGNORE_CASE,
        )
        return pattern.replace(text) { m -> "${m.groupValues[1]} " }
    }

    // MARK: - Symbols pass (#3738)

    private fun applySymbolCommands(
        text: String,
        rules: List<SpokenPunctuationRule>,
        startWord: String,
    ): Pair<String, Int> {
        val symbols = rules.filter { it.command.role == SpokenPunctuationRole.SYMBOL && it.command.spacing != null }
        if (symbols.isEmpty()) return text to 0
        val ruleByKey = HashMap<String, SpokenPunctuationRule>()
        val forms = mutableListOf<String>()
        for (rule in symbols) {
            for (form in rule.spokenForms) {
                val normalized = Normalizer.normalize(form, Normalizer.Form.NFC)
                ruleByKey[formKey(normalized)] = rule
                forms += normalized
            }
        }
        val lead = if (startWord.isEmpty()) "" else "${literal(startWord)}[.,]?$HORIZONTAL_SPACE+"
        val pattern = cleaningRegex(
            "(?<![\\p{L}\\p{M}\\p{N}_-])$lead(${alternation(forms)})(?![\\p{L}\\p{M}\\p{N}_-])",
            RegexOption.IGNORE_CASE,
        )
        val matches = pattern.findAll(text).toList()
        if (matches.isEmpty()) return text to 0

        val legacyForms = alternation(
            rules.filter { it.command.role != SpokenPunctuationRole.SYMBOL }.flatMap { it.spokenForms },
        )
        val legacyAtStart = cleaningRegex("\\A$HORIZONTAL_SPACE*$lead(?:$legacyForms)\\b", RegexOption.IGNORE_CASE)

        fun trimSymbolGap(value: String): String =
            if (legacyAtStart.containsMatchIn(value)) value else value.dropWhile(::isHorizontalSpace)

        val out = StringBuilder(text.length)
        var cursor = 0
        var skipLeadingSpace = false
        var absorbLeadingComma = false
        var lastWasSpaced = false
        var lastOpened = false
        var fired = 0

        for (match in matches) {
            val startIdx = match.range.first
            val endIdx = match.range.last + 1
            if (startIdx < cursor) continue
            var gap = text.substring(cursor, startIdx)
            if (absorbLeadingComma) gap = droppingEngineComma(gap)
            if (skipLeadingSpace) gap = trimSymbolGap(gap)
            skipLeadingSpace = false
            absorbLeadingComma = false
            val form = match.groupValues[1]
            val rule = ruleByKey[formKey(form)]
            val spacing = rule?.command?.spacing
            if (rule == null || spacing == null) {
                out.append(gap).append(text, startIdx, endIdx)
                cursor = endIdx
                lastWasSpaced = false
                lastOpened = false
                continue
            }
            out.append(gap)
            val followsOpener = lastOpened && gap.all(::isHorizontalSpace)
            lastOpened = spacing == SpokenSymbolSpacing.OPENS
            lastWasSpaced = spacing == SpokenSymbolSpacing.SPACED
            when (spacing) {
                SpokenSymbolSpacing.OPENS -> {
                    out.append(rule.replacement)
                    skipLeadingSpace = true
                    absorbLeadingComma = true
                }
                SpokenSymbolSpacing.CLOSES -> {
                    val trimmed = trimmingEngineComma(out.toString())
                    out.setLength(0)
                    out.append(trimmed).append(rule.replacement)
                }
                SpokenSymbolSpacing.JOINS -> {
                    val trimmed = trimmingEngineComma(out.toString())
                    out.setLength(0)
                    out.append(trimmed).append(rule.replacement)
                    skipLeadingSpace = true
                    absorbLeadingComma = true
                }
                SpokenSymbolSpacing.SPACED -> {
                    val left = trimmingTrailingSpace(out.toString())
                    val right = text.substring(endIdx).dropWhile(::isHorizontalSpace)
                    val leftSpace = if (left.isEmpty() || isNewline(left.last()) || followsOpener || left.last() in tightAfter) "" else " "
                    val rightSpace = if (right.isEmpty() || isNewline(right.first()) || right.first() in tightBefore) "" else " "
                    out.setLength(0)
                    out.append(left).append(leftSpace).append(rule.replacement).append(rightSpace)
                    skipLeadingSpace = true
                }
            }
            fired++
            cursor = endIdx
        }

        var tail = text.substring(cursor)
        if (absorbLeadingComma) tail = droppingEngineComma(tail)
        if (skipLeadingSpace) tail = trimSymbolGap(tail)
        var result = out.toString()
        if (tail.isEmpty() && lastWasSpaced) result = trimmingTrailingSpace(result)
        return (result + tail) to fired
    }

    private fun droppingEngineComma(text: String): String {
        val rest = text.dropWhile(::isHorizontalSpace)
        if (rest.firstOrNull() != ',') return text
        if (rest.drop(1).dropWhile(::isHorizontalSpace).firstOrNull() == ',') return text
        return rest.drop(1)
    }

    private fun trimmingEngineComma(text: String): String {
        val trimmed = trimmingTrailingSpace(text)
        if (trimmed.lastOrNull() != ',') return trimmed
        val beforeComma = trimmingTrailingSpace(trimmed.dropLast(1))
        return if (beforeComma.lastOrNull() == ',') trimmed else beforeComma
    }

    private fun trimmingTrailingSpace(text: String): String {
        var end = text.length
        while (end > 0 && isHorizontalSpace(text[end - 1])) end--
        val trimmed = text.substring(0, end)
        val removed = text.substring(end)
        return if (trimmed.endsWith("\u00AB") && '\u00A0' in removed) "$trimmed\u00A0" else trimmed
    }

    private fun isHorizontalSpace(ch: Char): Boolean = ch == ' ' || ch == '\t' || ch == '\u00A0'
    private fun isNewline(ch: Char): Boolean = ch == '\n' || ch == '\r'

    // MARK: - Repeated-command merge and recognizer-mark drop (#3594)

    private fun mergeRepeatedCommand(text: String, forms: String, startWord: String): String {
        val lead = if (startWord.isEmpty()) "" else "(?:$startWord[.,]?$SEPARATOR_SPACE+)"
        val anchor = if (startWord.isEmpty()) "(?<!\\S)" else "\\b"
        val primary = cleaningRegex("$anchor$lead($forms)\\b", RegexOption.IGNORE_CASE)
        val separator = "$SEPARATOR_SPACE*(?:[.,;:!?]|[.]{2}|,{2}|;{2}|:{2}|!{2}|[?]{2})(?![.,;:!?\\u2026])$SEPARATOR_SPACE*"
        val repeated = cleaningRegex("\\A$separator$lead($forms)\\b", RegexOption.IGNORE_CASE)

        val out = StringBuilder(text.length)
        var cursor = 0
        for (match in primary.findAll(text)) {
            val startIdx = match.range.first
            if (startIdx < cursor) continue
            val firstEnd = match.range.last + 1
            var end = firstEnd
            val key = formKey(match.groupValues[1])
            while (end < text.length) {
                val next = repeated.find(text.substring(end)) ?: break
                if (formKey(next.groupValues[1]) != key) break
                end += next.value.length
            }
            if (end > firstEnd) {
                out.append(text, cursor, firstEnd)
                cursor = end
            }
        }
        if (cursor == 0) return text
        return out.append(text, cursor, text.length).toString()
    }

    private fun dropRecogniserMark(
        out: StringBuilder,
        rule: SpokenPunctuationRule,
        startWord: String,
        language: String,
        protectedSentinels: List<String>,
    ) {
        if (rule.command == SpokenPunctuationCommand.LINE_BREAK ||
            rule.command == SpokenPunctuationCommand.PARAGRAPH_BREAK
        ) {
            return
        }
        var end = out.length
        var closers = 0
        while (end > 0 && closers < 3 && out[end - 1] in closerSet) {
            end--
            closers++
        }
        var start = end
        while (start > 0 && out[start - 1] in ".,;:!?") start--
        val length = end - start
        if (length != 1 && length != 2) return
        val mark = out[start]
        if (length == 2 && out[start + 1] != mark) return

        var before = start
        if (mark in "?!:;" && before > 0 && out[before - 1] in spacingSet) before--
        if (before <= 0) return
        // Step past trailing combining marks (NFD decomposed letters) to inspect the base code point,
        // matching Swift extended grapheme cluster `isLetter || isNumber`.
        var baseEnd = before
        while (baseEnd > 0) {
            val cp = out.codePointBefore(baseEnd)
            val type = Character.getType(cp)
            if (type == Character.NON_SPACING_MARK.toInt() ||
                type == Character.COMBINING_SPACING_MARK.toInt() ||
                type == Character.ENCLOSING_MARK.toInt()
            ) {
                baseEnd -= Character.charCount(cp)
            } else {
                break
            }
        }
        if (baseEnd <= 0 || !Character.isLetterOrDigit(out.codePointBefore(baseEnd))) return

        val prefix = out.substring(0, before)
        if (startWord.isNotEmpty()) {
            val startWordAtEnd = cleaningRegex("\\b${literal(startWord)}\\z", RegexOption.IGNORE_CASE)
            if (startWordAtEnd.containsMatchIn(prefix)) return
        }
        if (mark == '.' && rule.command != SpokenPunctuationCommand.PERIOD) {
            val token = precedingToken(prefix)
            val isSentinel = protectedSentinels.any { it.isNotEmpty() && token.endsWith(it) }
            if (!isSentinel && isProtectedDotToken(token, digitIsOrdinal = SpokenPunctuationRules.baseCode(language) != "en", language = language)) {
                return
            }
        }
        out.delete(before, end)
    }

    private fun precedingToken(prefix: String): String =
        prefix.trimEnd(::isUnicodeWhitespace).takeLastWhile { !isUnicodeWhitespace(it) }

    private fun isProtectedDotToken(token: String, digitIsOrdinal: Boolean, language: String): Boolean {
        if (token.isEmpty()) return false
        val lastCp = token.codePointBefore(token.length)
        if (Character.isDigit(lastCp)) return digitIsOrdinal
        val trimmed = Normalizer.normalize(token.dropWhile { !it.isLetterOrDigit() }, Normalizer.Form.NFC)
        val key = trimmed.lowercase(Locale.ROOT)
        if (key in commonDotAbbreviations) return true
        if (key in languageDotAbbreviations[SpokenPunctuationRules.baseCode(language)].orEmpty()) return true
        if (singleUpperLetter.matches(trimmed)) return true
        return dottedInitialism.containsMatchIn(trimmed)
    }

    // MARK: - Pattern construction

    private fun startWordPattern(start: String, breakForms: List<String>, markForms: List<String>): String {
        val trailingMark = "(?:(?:[.,!?]|$SEPARATOR_SPACE[!?])(?=\\s|$))?"
        val breaks = alternation(breakForms)
        val marks = alternation(markForms)
        val lead = if (start.isEmpty()) "" else "${literal(start)}[.,]?$HORIZONTAL_SPACE+"
        return "$HORIZONTAL_SPACE*\\b$lead(?:($breaks)\\b$trailingMark$HORIZONTAL_SPACE*|($marks)\\b$trailingMark)"
    }

    private fun alternation(forms: List<String>): String =
        if (forms.isEmpty()) "(?!)"
        else forms.sortedByDescending { it.length }.joinToString("|", transform = ::literal)

    private fun literal(text: String): String {
        val out = StringBuilder(text.length * 2)
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(text)
        var start = iterator.first()
        var end = iterator.next()
        var previousWasSpace = false
        while (end != BreakIterator.DONE) {
            val cluster = text.substring(start, end)
            if (cluster == " ") {
                if (!previousWasSpace) out.append("$HORIZONTAL_SPACE+")
                previousWasSpace = true
            } else {
                previousWasSpace = false
                if (cluster == "'") {
                    out.append("['\\u2019]")
                } else {
                    val composed = Normalizer.normalize(cluster, Normalizer.Form.NFC)
                    val decomposed = Normalizer.normalize(cluster, Normalizer.Form.NFD)
                    val escapedComposed = Regex.escape(composed)
                    if (composed == decomposed) {
                        out.append(escapedComposed)
                    } else {
                        out.append("(?:").append(escapedComposed).append('|').append(Regex.escape(decomposed)).append(')')
                    }
                }
            }
            start = end
            end = iterator.next()
        }
        return out.toString()
    }

    private fun formKey(text: String): String {
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFC).lowercase(Locale.ROOT)
        val out = StringBuilder(normalized.length)
        var previousWasSpace = false
        for (ch in normalized) {
            if (isUnicodeWhitespace(ch)) {
                if (!previousWasSpace) out.append(' ')
                previousWasSpace = true
            } else {
                previousWasSpace = false
                out.append(if (ch == '\u2019') '\'' else ch)
            }
        }
        return out.toString()
    }

    // MARK: - Post-rewrite capitalization

    private fun capitalizing(gap: String, sentinels: List<String>): Pair<String, Boolean> {
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(gap)
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            val cluster = gap.substring(start, end)
            if (!isWhitespaceOrOpening(cluster)) break
            start = end
            end = iterator.next()
        }
        if (end == BreakIterator.DONE) return gap to true
        val rest = gap.substring(start)
        if (sentinels.any { it.isNotEmpty() && rest.startsWith(it) }) return gap to false
        val cluster = gap.substring(start, end)
        val firstCp = cluster.codePointAt(0)
        if (!Character.isLowerCase(firstCp)) return gap to false
        return (gap.substring(0, start) + cluster.uppercase(Locale.ROOT) + gap.substring(end)) to false
    }

    private fun isUnicodeWhitespace(ch: Char): Boolean = ch.isWhitespace() || Character.isSpaceChar(ch)

    private fun isWhitespaceOrOpening(cluster: String): Boolean {
        if (cluster.isEmpty()) return false
        if (cluster.all(::isUnicodeWhitespace)) return true
        if (cluster.length == 1) {
            val ch = cluster[0]
            if (ch == '"' || ch == '\'' || ch == '\u00BF' || ch == '\u00A1' ||
                ch == '<' || ch == '#' || ch == '~'
            ) {
                return true
            }
        }
        var i = 0
        while (i < cluster.length) {
            val cp = cluster.codePointAt(i)
            val type = Character.getType(cp)
            if (type != Character.START_PUNCTUATION.toInt() && type != Character.INITIAL_QUOTE_PUNCTUATION.toInt()) {
                return false
            }
            i += Character.charCount(cp)
        }
        return true
    }
}
