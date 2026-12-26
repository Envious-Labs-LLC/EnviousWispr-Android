package com.envi.wispr.cleanup

/**
 * Number-style pass for numbers already written as digits (#1677),
 * ported from macOS `LanguageNumberStylePass.swift`:
 * 1. German `48 Prozent` -> `48%`;
 * 2. German dotted 5-digit postcodes after `PLZ`/`Postleitzahl` or `<street> <houseNumber>`
 *    before a capitalized place name (`Hauptstraße 12 10.115 Berlin` -> `10115`).
 */
internal data class LanguageNumberStyleRules(
    val unitSymbols: Map<String, String>,
    val postcodeLabels: Set<String>,
    val streetSuffixes: List<String>,
    val postcodeDigits: Int,
) {
    companion object {
        fun german(): LanguageNumberStyleRules {
            val data = LanguageNumberData.GermanNumberStyle
            val symbols = LinkedHashMap<String, String>()
            for ((word, symbol) in data.unitSymbols) {
                symbols.putIfAbsent(LanguageNumberGrammar.fold(word), symbol)
            }
            check(symbols.isNotEmpty() && data.postcodeLabels.isNotEmpty() && data.streetSuffixes.isNotEmpty()) {
                "GermanNumberStyle data incomplete"
            }
            return LanguageNumberStyleRules(
                unitSymbols = symbols,
                postcodeLabels = data.postcodeLabels.map(LanguageNumberGrammar::fold).toSet(),
                streetSuffixes = data.streetSuffixes.map(LanguageNumberGrammar::fold),
                postcodeDigits = data.POSTCODE_DIGITS,
            )
        }
    }
}

internal class LanguageNumberStylePass(val rules: LanguageNumberStyleRules) {
    fun propose(snapshot: LanguageTextSnapshot): List<LanguageTextEdit> {
        val chunks = snapshot.chunks
        val words = chunks.map { LanguageProtectedSpans.splitEdgePunctuation(it.text) }
        val edits = ArrayList<LanguageTextEdit>()
        var index = 0
        while (index < chunks.size) {
            if (index + 1 < chunks.size && chunks[index].gapAfterIsHorizontal &&
                words[index].trailing.isEmpty() && words[index + 1].leading.isEmpty() &&
                isWrittenNumber(words[index].core)
            ) {
                val symbol = rules.unitSymbols[LanguageNumberGrammar.fold(words[index + 1].core)]
                if (symbol != null) {
                    val range = Utf16Range(chunks[index].range.start, chunks[index + 1].range.end)
                    val replacement = words[index].leading + words[index].core + symbol + words[index + 1].trailing
                    val minted = snapshot.editRewritingNumberAndUnit(range, replacement)
                    if (minted is LanguageMintResult.Success) {
                        edits += minted.edit
                        index += 2
                        continue
                    }
                }
            }
            if (isPostcodePosition(index, chunks, words)) {
                val word = words[index]
                val replacement = word.leading + word.core.filter { it != '.' } + word.trailing
                val minted = snapshot.editRegroupingDigits(chunks[index].range, replacement)
                if (minted is LanguageMintResult.Success) {
                    edits += minted.edit
                }
            }
            index++
        }
        return edits
    }

    private fun isPostcodePosition(
        index: Int,
        chunks: List<LanguageProtectedSpans.Chunk>,
        words: List<LanguageProtectedSpans.SplitWord>,
    ): Boolean {
        val current = words[index]
        val core = current.core
        val parts = core.split('.')
        if (parts.size != 2 || parts.any { it.any { ch -> ch !in '0'..'9' } }) return false
        if (parts[0].length != 2 || parts[0].length + parts[1].length != rules.postcodeDigits) return false
        if (current.leading.isNotEmpty() || (current.trailing.isNotEmpty() && current.trailing != ",")) return false
        if (index + 1 >= chunks.size || !chunks[index].gapAfterIsHorizontal) return false
        val next = words[index + 1]
        if (next.leading.isNotEmpty() || next.core.isEmpty()) return false
        val nextFirstCp = next.core.codePointAt(0)
        if (!Character.isUpperCase(nextFirstCp) || !Character.isLetter(nextFirstCp)) return false
        if (LanguageProtectedSpans.isMeasurementOrCurrencyUnit(chunks[index + 1].text)) return false
        if (next.trailing.isEmpty() && chunks[index + 1].gapAfterIsHorizontal &&
            index + 2 < chunks.size && LanguageProtectedSpans.isCurrencyUnit(chunks[index + 2].text)
        ) {
            return false
        }
        if (index < 1 || !chunks[index - 1].gapAfterIsHorizontal) return false
        val prevWord = words[index - 1]
        val previous = LanguageNumberGrammar.fold(prevWord.core)
        if (previous in rules.postcodeLabels) {
            return prevWord.trailing.isEmpty() || prevWord.trailing == ":"
        }
        if (index < 2 || !chunks[index - 2].gapAfterIsHorizontal) return false
        if ((prevWord.trailing.isNotEmpty() && prevWord.trailing != ",") || !isHouseNumber(prevWord.core)) {
            return false
        }
        val streetWord = words[index - 2]
        val street = LanguageNumberGrammar.fold(streetWord.core)
        val streetTrailingOk = streetWord.trailing.isEmpty() ||
            (streetWord.trailing == "." && street.endsWith("str"))
        return streetTrailingOk && rules.streetSuffixes.any { street.endsWith(it) }
    }

    companion object {
        fun isWrittenNumber(core: String): Boolean {
            val parts = core.split(',')
            if (parts.size !in 1..2 || parts[0].isEmpty()) return false
            if (parts.size == 2 && (parts[1].isEmpty() || parts[1].any { it !in '0'..'9' })) return false
            val groups = parts[0].split('.')
            if (groups.any { it.isEmpty() || it.any { ch -> ch !in '0'..'9' } }) return false
            return if (groups.size > 1) {
                groups[0].length <= 3 && groups.drop(1).all { it.length == 3 }
            } else {
                true
            }
        }

        fun isHouseNumber(core: String): Boolean {
            val digits = core.takeWhile { it in '0'..'9' }
            val rest = core.drop(digits.length)
            if (digits.length !in 1..4) return false
            if (rest.isEmpty()) return true
            return rest.codePointCount(0, rest.length) == 1 && Character.isLetter(rest.codePointAt(0))
        }
    }
}
