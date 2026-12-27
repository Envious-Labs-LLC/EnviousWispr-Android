package com.envi.wispr.cleanup

internal class LanguageHourFirstClockRules private constructor(
    val style: Style,
    val hourAnchors: List<List<String>>,
    val gluedAnchors: List<String>,
    val hours: Map<String, Int>,
    val hourMarkers: Set<String>,
    val noon: Set<String>,
    val midnight: Set<String>,
    val noonAnchors: List<List<String>>,
    val connector: String,
    val fractions: List<LanguageClockData.HourFirstClocks.Fraction>,
    val minus: String,
    val minusFractions: List<LanguageClockData.HourFirstClocks.Fraction>,
    val beforeWord: String?,
    val beforeArticles: Set<String>,
    val articleBeforeTime: Boolean,
    val minuteFirstAnchors: List<List<String>>,
) {
    internal enum class Style { COLON, H }

    companion object {
        fun forLanguage(language: String): LanguageHourFirstClockRules? {
            val data = LanguageClockData.HourFirstClocks.languages[language] ?: return null
            if (data.hourAnchors.isEmpty() || data.hours.size != 12 || data.connector.isEmpty() ||
                data.minus.isEmpty() || data.fractions.isEmpty() || data.minusFractions.isEmpty()
            ) {
                return null
            }
            val style = when (data.style) {
                "colon" -> Style.COLON
                "h" -> Style.H
                else -> return null
            }
            val hourMap = LinkedHashMap<String, Int>()
            for ((word, value) in data.hours) hourMap.putIfAbsent(word, value)
            return LanguageHourFirstClockRules(
                style = style,
                hourAnchors = data.hourAnchors,
                gluedAnchors = data.gluedAnchors,
                hours = hourMap,
                hourMarkers = data.hourMarkers.toSet(),
                noon = data.noon.toSet(),
                midnight = data.midnight.toSet(),
                noonAnchors = data.noonAnchors,
                connector = data.connector,
                fractions = data.fractions.sortedByDescending { it.words.size },
                minus = data.minus,
                minusFractions = data.minusFractions.sortedByDescending { it.words.size },
                beforeWord = data.beforeWord,
                beforeArticles = data.beforeArticles.toSet(),
                articleBeforeTime = data.articleBeforeTime,
                minuteFirstAnchors = data.minuteFirstAnchors,
            )
        }
    }
}

/**
 * Hour-first anchored clock pass for French (`h`), Spanish (`:`), Italian (`:`), and Portuguese (`h`)
 * (#1677), ported from macOS `LanguageHourFirstClockPass.swift`.
 */
internal class LanguageHourFirstClockPass(val rules: LanguageHourFirstClockRules) {
    private data class Word(
        val start: Int,
        val end: Int,
        val folded: String,
        val hasLeadingPunctuation: Boolean,
        val hasTrailingPunctuation: Boolean,
        val gapAfterIsHorizontal: Boolean,
        val chunkText: String,
        val chunkEnd: Int,
        val hasDigit: Boolean,
    )

    private data class Hour(
        val first: Int,
        val start: Int,
        val next: Int,
        val value: Int,
        val kind: Kind,
    ) {
        enum class Kind { CLOCK, NOON, MIDNIGHT }
    }

    fun propose(snapshot: LanguageTextSnapshot): List<LanguageTextEdit> {
        val words = wordsOf(snapshot.chunks)
        val edits = ArrayList<LanguageTextEdit>()
        var index = 0
        while (index < words.size) {
            val match = minuteFirst(index, words, snapshot) ?: hourFirst(index, words, snapshot)
            if (match != null) {
                match.first?.let { edits += it }
                index = match.second
            } else {
                index++
            }
        }
        return edits
    }

    private fun wordsOf(chunks: List<LanguageProtectedSpans.Chunk>): List<Word> = chunks.map { chunk ->
        val split = LanguageProtectedSpans.splitEdgePunctuation(
            chunk.text,
            openingChars = OPENING_PUNCTUATION,
            closingChars = CLOSING_PUNCTUATION,
        )
        Word(
            start = chunk.range.start + split.leadingUtf16,
            end = chunk.range.end - split.trailingUtf16,
            folded = LanguageNumberGrammar.fold(split.core).replace('\u2019', '\''),
            hasLeadingPunctuation = split.leadingUtf16 > 0,
            hasTrailingPunctuation = split.trailingUtf16 > 0,
            gapAfterIsHorizontal = chunk.gapAfterIsHorizontal,
            chunkText = chunk.text,
            chunkEnd = chunk.range.end,
            hasDigit = chunk.hasDecimalDigit,
        )
    }

    private fun contiguous(words: List<Word>, first: Int, count: Int, lastMayClose: Boolean): Boolean {
        if (count <= 0 || first < 0 || first + count > words.size) return false
        for (offset in 0 until count) {
            val w = words[first + offset]
            if (w.folded.isEmpty()) return false
            if (offset > 0 && w.hasLeadingPunctuation) return false
            val isLast = offset == count - 1
            if (!isLast && (w.hasTrailingPunctuation || !w.gapAfterIsHorizontal)) return false
            if (isLast && !lastMayClose && w.hasTrailingPunctuation) return false
        }
        return true
    }

    private fun matches(phrase: List<String>, index: Int, words: List<Word>, lastMayClose: Boolean): Boolean {
        if (!contiguous(words, index, phrase.size, lastMayClose)) return false
        return phrase.indices.all { words[index + it].folded == phrase[it] }
    }

    private fun anchored(before: Int, anchors: List<List<String>>, words: List<Word>): Boolean {
        if (before <= 0 || words[before].hasLeadingPunctuation) return false
        for (anchor in anchors) {
            val first = before - anchor.size
            if (first >= 0 && matches(anchor, first, words, lastMayClose = false) &&
                words[before - 1].gapAfterIsHorizontal
            ) {
                return true
            }
        }
        return false
    }

    private fun digitValue(folded: String, allowH: Boolean): Pair<Int, Boolean>? {
        val hasH = allowH && folded.endsWith("h")
        val text = if (hasH) folded.dropLast(1) else folded
        if (text.length !in 1..2 || text.any { it !in '0'..'9' }) return null
        val value = text.toIntOrNull() ?: return null
        return value to hasH
    }

    private fun hour(index: Int, words: List<Word>, anchors: List<List<String>>): Hour? {
        val word = words[index]
        val markerRequired = rules.hourMarkers.isNotEmpty()
        for (glued in rules.gluedAnchors) {
            if (!word.folded.startsWith(glued) || word.hasLeadingPunctuation) continue
            val rest = word.folded.drop(glued.length)
            val value = rules.hours[rest] ?: digitValue(rest, allowH = false)?.first
            if (value != null && value in 1..23 && !markerRequired) {
                return Hour(index, word.start + glued.length, index + 1, value, Hour.Kind.CLOCK)
            }
        }
        if (word.folded in rules.noon || word.folded in rules.midnight) {
            if (!anchored(index, rules.noonAnchors, words)) return null
            val isNoon = word.folded in rules.noon
            return Hour(
                first = index,
                start = word.start,
                next = index + 1,
                value = if (isNoon) 12 else 0,
                kind = if (isNoon) Hour.Kind.NOON else Hour.Kind.MIDNIGHT,
            )
        }
        if (!anchored(index, anchors, words)) return null
        val spelled = rules.hours[word.folded]
        if (spelled != null) {
            if (markerRequired) {
                if (index + 1 >= words.size || !contiguous(words, index, 2, lastMayClose = false) ||
                    words[index + 1].folded !in rules.hourMarkers
                ) {
                    return null
                }
                return Hour(index, word.start, index + 2, spelled, Hour.Kind.CLOCK)
            }
            return Hour(index, word.start, index + 1, spelled, Hour.Kind.CLOCK)
        }
        val digits = digitValue(word.folded, allowH = markerRequired) ?: return null
        if (digits.first !in 1..23) return null
        if (markerRequired && !digits.second) {
            if (index + 1 >= words.size || !contiguous(words, index, 2, lastMayClose = false) ||
                words[index + 1].folded !in rules.hourMarkers
            ) {
                return null
            }
            return Hour(index, word.start, index + 2, digits.first, Hour.Kind.CLOCK)
        }
        return Hour(index, word.start, index + 1, digits.first, Hour.Kind.CLOCK)
    }

    private fun hourFirst(
        index: Int,
        words: List<Word>,
        snapshot: LanguageTextSnapshot,
    ): Pair<LanguageTextEdit?, Int>? {
        val hour = hour(index, words, rules.hourAnchors) ?: return null
        val operatorIndex = hour.next
        if (operatorIndex >= words.size ||
            !contiguous(words, hour.first, operatorIndex - hour.first + 1, lastMayClose = false)
        ) {
            return null
        }
        val op = words[operatorIndex].folded
        val tail = operatorIndex + 1
        if (tail >= words.size || words[tail].hasLeadingPunctuation) return null
        var minutes: Int? = null
        var last = -1
        var isTo = false
        if (op == rules.connector) {
            for (fraction in rules.fractions) {
                if (matches(fraction.words, tail, words, lastMayClose = true)) {
                    minutes = fraction.minutes
                    last = tail + fraction.words.size - 1
                    break
                }
            }
        } else if (op == rules.minus) {
            isTo = true
            for (fraction in rules.minusFractions) {
                if (matches(fraction.words, tail, words, lastMayClose = true)) {
                    minutes = 60 - fraction.minutes
                    last = tail + fraction.words.size - 1
                    break
                }
            }
            if (minutes == null && contiguous(words, tail, 1, lastMayClose = true)) {
                val digits = digitValue(words[tail].folded, allowH = false)
                if (digits != null && digits.first in 1..30) {
                    minutes = 60 - digits.first
                    last = tail
                }
            }
        }
        if (minutes == null || last < 0) return null
        return finish(hour.value, hour.kind, isTo, minutes, hour.start, hour.first, last, words, snapshot)
    }

    private fun minuteFirst(
        index: Int,
        words: List<Word>,
        snapshot: LanguageTextSnapshot,
    ): Pair<LanguageTextEdit?, Int>? {
        val before = rules.beforeWord ?: return null
        if (!anchored(index, rules.minuteFirstAnchors, words)) return null
        var minutesTo: Int? = null
        var afterMinutes = index
        for (fraction in rules.minusFractions) {
            if (matches(fraction.words, index, words, lastMayClose = false)) {
                minutesTo = fraction.minutes
                afterMinutes = index + fraction.words.size
                break
            }
        }
        if (minutesTo == null) {
            val digits = digitValue(words[index].folded, allowH = false)
            if (digits != null && digits.first in 1..30) {
                minutesTo = digits.first
                afterMinutes = index + 1
            }
        }
        if (minutesTo == null || afterMinutes + 2 >= words.size) return null
        if (!contiguous(words, index, afterMinutes - index + 2, lastMayClose = false)) return null
        if (words[afterMinutes].folded != before) return null
        val articleWord = words[afterMinutes + 1]
        if (articleWord.folded !in rules.beforeArticles) return null
        val hour = hour(afterMinutes + 2, words, listOf(listOf(articleWord.folded))) ?: return null
        if (hour.first != afterMinutes + 2 || hour.next != hour.first + 1) return null
        val prefix = if (rules.articleBeforeTime) {
            snapshot.substring(Utf16Range(articleWord.start, articleWord.end)).orEmpty() + " "
        } else {
            ""
        }
        return finish(
            hourValue = hour.value,
            kind = hour.kind,
            isTo = true,
            minutes = 60 - minutesTo,
            start = words[index].start,
            first = index,
            last = hour.first,
            words = words,
            snapshot = snapshot,
            prefix = prefix,
        )
    }

    private fun finish(
        hourValue: Int,
        kind: Hour.Kind,
        isTo: Boolean,
        minutes: Int,
        start: Int,
        first: Int,
        last: Int,
        words: List<Word>,
        snapshot: LanguageTextSnapshot,
        prefix: String = "",
    ): Pair<LanguageTextEdit?, Int> {
        val next = last + 1
        if (next < words.size && words[last].gapAfterIsHorizontal && !words[last].hasTrailingPunctuation) {
            val following = words[next]
            if (following.hasDigit || LanguageProtectedSpans.isMeasurementOrCurrencyUnit(following.chunkText)) {
                return null to next
            }
        }
        var written = hourValue
        if (isTo) {
            written = when (kind) {
                Hour.Kind.CLOCK -> if (hourValue > 1) hourValue - 1 else return null to next
                Hour.Kind.NOON -> 11
                Hour.Kind.MIDNIGHT -> 23
            }
        }
        val minuteText = if (minutes < 10) "0$minutes" else "$minutes"
        val separator = when (rules.style) {
            LanguageHourFirstClockRules.Style.COLON -> ":"
            LanguageHourFirstClockRules.Style.H -> "h"
        }
        val time = "$prefix$written$separator$minuteText"
        val lastWord = words[last]
        val end = if (lastWord.hasDigit) lastWord.chunkEnd else lastWord.end
        val closing = if (lastWord.hasDigit) snapshot.substring(Utf16Range(lastWord.end, lastWord.chunkEnd)).orEmpty() else ""
        val range = Utf16Range(start, end)
        if (range.length > MAX_SPAN_UTF16) return null to next
        val digitChunks = (first..last)
            .map { words[it] }
            .filter { it.hasDigit }
            .map { Utf16Range(it.chunkEnd - it.chunkText.length, it.chunkEnd) }
        val minted = if (digitChunks.isEmpty()) {
            snapshot.edit(range, time)
        } else {
            snapshot.editReplacingClockChunks(range, digitChunks, time + closing)
        }
        return when (minted) {
            is LanguageMintResult.Success -> minted.edit to next
            is LanguageMintResult.Failure -> null to next
        }
    }

    companion object {
        const val MAX_SPAN_UTF16 = 128
        private const val OPENING_PUNCTUATION = "([{\"«„“‘¿¡"
        private const val CLOSING_PUNCTUATION = ".,;:!?)]}\"»”’“‘"
    }
}
