package com.envi.wispr.cleanup

internal enum class LanguageNumberKind {
    CARDINAL,
    ORDINAL,
    CLOCK_HOUR,
}

internal enum class LanguageNumberRefusal {
    OUT_OF_BOUNDS,
    SPLITS_CHARACTER,
    EMPTY_CANDIDATE,
    EXCEEDS_UTF16_LIMIT,
    EXCEEDS_TOKEN_LIMIT,
    CROSSES_LINE_BREAK,
    NOT_TIGHT,
    NOT_ADMITTED,
    ARTICLE_FORM,
    AMBIGUOUS,
    OUT_OF_RANGE,
}

internal data class LanguageNumber(
    val kind: LanguageNumberKind,
    val value: Int,
    val range: Utf16Range,
    val tokenRanges: List<Utf16Range>,
    val source: String,
)

internal sealed interface LanguageNumberResult {
    data class Parsed(val number: LanguageNumber) : LanguageNumberResult
    data class Refused(val refusal: LanguageNumberRefusal) : LanguageNumberResult
}

/**
 * Complete-span number parser over an immutable [LanguageTextSnapshot] (#1677),
 * ported from macOS `LanguageNumberParser.swift`.
 */
internal class LanguageNumberParser(val grammar: LanguageNumberGrammar) {
    private data class Token(val range: Utf16Range, val folded: String, val codePoints: IntArray)

    fun parse(kind: LanguageNumberKind, snapshot: LanguageTextSnapshot, range: Utf16Range): LanguageNumberResult {
        if (!snapshot.contains(range) || range.start > range.end) {
            return LanguageNumberResult.Refused(LanguageNumberRefusal.OUT_OF_BOUNDS)
        }
        if (!snapshot.isCharacterBoundary(range.start) || !snapshot.isCharacterBoundary(range.end)) {
            return LanguageNumberResult.Refused(LanguageNumberRefusal.SPLITS_CHARACTER)
        }
        val source = snapshot.substring(range)
            ?: return LanguageNumberResult.Refused(LanguageNumberRefusal.SPLITS_CHARACTER)
        if (range.isEmpty) return LanguageNumberResult.Refused(LanguageNumberRefusal.EMPTY_CANDIDATE)
        if (range.length > grammar.limits.candidateUtf16Max) {
            return LanguageNumberResult.Refused(LanguageNumberRefusal.EXCEEDS_UTF16_LIMIT)
        }

        val tokenList = when (val tokens = tokenize(source, range.start)) {
            is TokenizeResult.Failure -> return LanguageNumberResult.Refused(tokens.refusal)
            is TokenizeResult.Success -> tokens.tokens
        }
        if (tokenList.size > grammar.limits.candidateTokenMax) {
            return LanguageNumberResult.Refused(LanguageNumberRefusal.EXCEEDS_TOKEN_LIMIT)
        }

        fun parsed(value: Int): LanguageNumberResult = LanguageNumberResult.Parsed(
            LanguageNumber(kind, value, range, tokenList.map { it.range }, source),
        )

        return when (kind) {
            LanguageNumberKind.CARDINAL -> when (val res = cardinal(tokenList)) {
                is ValueResult.Success -> parsed(res.value)
                is ValueResult.Failure -> LanguageNumberResult.Refused(res.refusal)
            }
            LanguageNumberKind.CLOCK_HOUR -> {
                if (tokenList.size != 1) return LanguageNumberResult.Refused(LanguageNumberRefusal.NOT_ADMITTED)
                val token = tokenList[0]
                val digits = digitHour(token)
                if (digits != null) {
                    if (digits !in grammar.limits.clockHourRange) {
                        return LanguageNumberResult.Refused(LanguageNumberRefusal.OUT_OF_RANGE)
                    }
                    return parsed(digits)
                }
                when (val res = cardinal(tokenList)) {
                    is ValueResult.Failure -> LanguageNumberResult.Refused(res.refusal)
                    is ValueResult.Success -> {
                        if (res.value !in grammar.limits.clockHourRange) {
                            LanguageNumberResult.Refused(LanguageNumberRefusal.OUT_OF_RANGE)
                        } else {
                            parsed(res.value)
                        }
                    }
                }
            }
            LanguageNumberKind.ORDINAL -> when (val res = ordinal(tokenList)) {
                is ValueResult.Success -> parsed(res.value)
                is ValueResult.Failure -> LanguageNumberResult.Refused(res.refusal)
            }
        }
    }

    private sealed interface TokenizeResult {
        data class Success(val tokens: List<Token>) : TokenizeResult
        data class Failure(val refusal: LanguageNumberRefusal) : TokenizeResult
    }

    private sealed interface ValueResult {
        data class Success(val value: Int) : ValueResult
        data class Failure(val refusal: LanguageNumberRefusal) : ValueResult
    }

    private fun tokenize(source: String, base: Int): TokenizeResult {
        val tokens = ArrayList<Token>()
        var i = 0
        var start = -1
        var sawEdgeSpace = false
        var lastWasSpace = true
        var first = true

        fun close(end: Int) {
            if (start < 0) return
            val folded = LanguageNumberGrammar.fold(source.substring(start, end))
            tokens += Token(Utf16Range(base + start, base + end), folded, folded.codePoints().toArray())
            start = -1
        }

        while (i < source.length) {
            val cp = source.codePointAt(i)
            val step = Character.charCount(cp)
            if (LanguageProtectedSpans.isLineBreak(cp)) {
                return TokenizeResult.Failure(LanguageNumberRefusal.CROSSES_LINE_BREAK)
            }
            if (LanguageProtectedSpans.isUnicodeWhiteSpace(cp)) {
                if (first) sawEdgeSpace = true
                close(i)
                lastWasSpace = true
            } else {
                if (start < 0) start = i
                lastWasSpace = false
            }
            first = false
            i += step
        }
        close(source.length)
        if (sawEdgeSpace || lastWasSpace) return TokenizeResult.Failure(LanguageNumberRefusal.NOT_TIGHT)
        return TokenizeResult.Success(tokens)
    }

    private fun digitHour(token: Token): Int? {
        if (token.codePoints.size !in 1..2) return null
        if (token.codePoints.any { it !in '0'.code..'9'.code }) return null
        return token.folded.toIntOrNull()
    }

    private fun cardinal(tokens: List<Token>): ValueResult {
        if (tokens.isEmpty()) return ValueResult.Failure(LanguageNumberRefusal.EMPTY_CANDIDATE)
        val word = tokens.joinToString("") { it.folded }
        if (tokens.size == 1) {
            grammar.standalone[word]?.let { return checkCardinal(it) }
            if (word in grammar.nonStandalone) return ValueResult.Failure(LanguageNumberRefusal.ARTICLE_FORM)
        }
        val connectorCpCount = grammar.connector.codePointCount(0, grammar.connector.length)
        var matchedValue: Int? = null
        var matchedCuts: List<Int> = emptyList()
        var matchCount = 0
        for ((tensWord, tensValue) in grammar.tens) {
            if (!word.endsWith(tensWord)) continue
            val beforeTens = word.substring(0, word.length - tensWord.length)
            if (!beforeTens.endsWith(grammar.connector)) continue
            val unitWord = beforeTens.substring(0, beforeTens.length - grammar.connector.length)
            if (unitWord.isEmpty()) continue
            val unitValue = grammar.compoundUnits[unitWord] ?: continue
            val unitCpCount = unitWord.codePointCount(0, unitWord.length)
            matchedValue = tensValue + unitValue
            matchedCuts = listOf(unitCpCount, unitCpCount + connectorCpCount)
            matchCount++
        }
        if (matchCount != 1 || matchedValue == null) {
            return ValueResult.Failure(
                if (matchCount == 0) LanguageNumberRefusal.NOT_ADMITTED else LanguageNumberRefusal.AMBIGUOUS,
            )
        }
        if (!jointsAllowTokens(tokens, matchedCuts)) {
            return ValueResult.Failure(LanguageNumberRefusal.NOT_ADMITTED)
        }
        return checkCardinal(matchedValue)
    }

    private fun checkCardinal(value: Int): ValueResult =
        if (value in 0..grammar.limits.cardinalMax) ValueResult.Success(value)
        else ValueResult.Failure(LanguageNumberRefusal.OUT_OF_RANGE)

    private fun jointsAllowTokens(tokens: List<Token>, allowed: List<Int>): Boolean {
        if (tokens.size <= 1) return true
        var consumed = 0
        for (i in 0 until tokens.size - 1) {
            consumed += tokens[i].codePoints.size
            if (consumed !in allowed) return false
        }
        return true
    }

    private fun ordinal(tokens: List<Token>): ValueResult {
        if (tokens.isEmpty()) return ValueResult.Failure(LanguageNumberRefusal.EMPTY_CANDIDATE)
        val word = tokens.joinToString("") { it.folded }
        val form = grammar.ordinalForms[word]
            ?: return ValueResult.Failure(
                if (word in grammar.nonStandalone) LanguageNumberRefusal.ARTICLE_FORM
                else LanguageNumberRefusal.NOT_ADMITTED,
            )
        if (!jointsAllowTokens(tokens, form.joints)) {
            return ValueResult.Failure(LanguageNumberRefusal.NOT_ADMITTED)
        }
        if (form.value !in grammar.limits.ordinalRange) {
            return ValueResult.Failure(LanguageNumberRefusal.OUT_OF_RANGE)
        }
        return ValueResult.Success(form.value)
    }
}
