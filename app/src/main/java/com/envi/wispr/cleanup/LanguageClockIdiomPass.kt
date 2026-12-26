package com.envi.wispr.cleanup

import java.text.BreakIterator
import java.util.Locale

internal data class LanguageClockIdiomRules(
    val templates: List<Template>,
    val anchors: Set<List<String>>,
    val trailingMarker: String,
    val outputSeparator: String,
    val refusals: List<Refusal>,
    val requiresReviewedRefusals: Boolean,
    val capitalizedNounGate: Boolean,
) {
    internal data class MinuteSlot(val sign: Int, val minutes: IntRange)

    internal data class Template(
        val id: String,
        val tokens: List<String>,
        val hourOffset: Int,
        val minute: Int,
        val inputHours: IntRange,
        val minuteSlot: MinuteSlot?,
    )

    internal data class Refusal(
        val id: String,
        val version: Int,
        val contentSha256: String,
        val phrases: List<List<String>>,
    )

    internal val phrases: List<Pair<List<String>, String>>
        get() = refusals.flatMap { r -> r.phrases.map { it to r.id } }

    companion object {
        val languages: Set<String> = LanguageClockData.ClockIdioms.languages.keys

        fun forLanguage(code: String): LanguageClockIdiomRules? {
            val data = LanguageClockData.ClockIdioms.languages[code] ?: return null
            return build(
                templates = data.templates,
                anchors = data.anchors,
                trailingMarker = data.trailingMarker,
                outputSeparator = data.outputSeparator,
                refusals = data.refusals,
                requiresReviewedRefusals = data.requiresReviewedRefusals,
                requiredEntries = data.requiredEntries,
                capitalizedNounGate = data.capitalizedNounGate,
            )
        }

        fun build(
            templates: List<LanguageClockData.ClockIdioms.TemplateData>,
            anchors: List<List<String>>,
            trailingMarker: String,
            outputSeparator: String,
            refusals: List<LanguageClockData.ClockIdioms.RefusalData>,
            requiresReviewedRefusals: Boolean,
            requiredEntries: List<String>,
            capitalizedNounGate: Boolean,
        ): LanguageClockIdiomRules {
            check(templates.isNotEmpty()) { "noTemplates" }
            val built = ArrayList<Template>(templates.size)
            for (t in templates) {
                check(built.none { it.id == t.id }) { "duplicateTemplate ${t.id}" }
                val tokens = t.tokens.map(LanguageNumberGrammar::fold)
                val low = t.inputHourLow
                val high = t.inputHourHigh
                check(
                    t.id.isNotEmpty() && tokens.isNotEmpty() && tokens.all { it.isNotEmpty() } &&
                        low in 1..12 && high in 1..12 && low <= high &&
                        (low + t.hourOffset) in 1..12 && (high + t.hourOffset) in 1..12 &&
                        (t.minuteSign == 0 || t.minuteMax >= 1),
                ) { "invalidTemplate ${t.id}" }
                val slot: MinuteSlot? = when (t.minuteSign) {
                    0 -> {
                        check(t.minute in 0..59) { "invalidTemplate ${t.id}" }
                        null
                    }
                    1, -1 -> {
                        check(
                            (t.minute + t.minuteSign) in 0..59 &&
                                (t.minute + t.minuteSign * t.minuteMax) in 0..59,
                        ) { "invalidTemplate ${t.id}" }
                        MinuteSlot(t.minuteSign, 1..t.minuteMax)
                    }
                    else -> error("invalidTemplate ${t.id}")
                }
                built += Template(t.id, tokens, t.hourOffset, t.minute, low..high, slot)
            }
            check(anchors.isNotEmpty()) { "noAnchors" }
            val foldedAnchors = anchors.map { seq -> seq.map(LanguageNumberGrammar::fold) }
            check(
                foldedAnchors.all { seq ->
                    seq.isNotEmpty() && seq.all { tok ->
                        tok.isNotEmpty() && tok.none { it.isWhitespace() || Character.isSpaceChar(it) }
                    }
                } && foldedAnchors.toSet().size == foldedAnchors.size,
            ) { "invalidAnchor" }
            val marker = LanguageNumberGrammar.fold(trailingMarker)
            check(marker.isNotEmpty()) { "emptyMarker" }
            check(outputSeparator.codePointCount(0, outputSeparator.length) == 1) { "invalidSeparator" }
            if (requiresReviewedRefusals) {
                check(refusals.isNotEmpty()) { "noRefusals" }
            } else {
                check(refusals.isEmpty() && requiredEntries.isEmpty()) { "refusalsWithoutPolicy" }
            }
            val seen = HashSet<List<String>>()
            val rows = ArrayList<Refusal>(refusals.size)
            for (row in refusals) {
                val parsedPhrases = row.phrases.map { p ->
                    LanguageNumberGrammar.fold(p).split(' ').filter { it.isNotEmpty() }
                }
                check(parsedPhrases.isNotEmpty() && parsedPhrases.all { it.isNotEmpty() }) { "emptyPhrase ${row.id}" }
                for (phrase in parsedPhrases) {
                    check(seen.add(phrase)) { "duplicatePhrase ${phrase.joinToString(" ")}" }
                }
                rows += Refusal(row.id, row.version, row.contentSha256, parsedPhrases)
            }
            if (requiresReviewedRefusals) {
                check(rows.map { it.id }.toSet() == requiredEntries.toSet() && rows.size == requiredEntries.size) {
                    "refusalsNotRequiredSet"
                }
            }
            return LanguageClockIdiomRules(
                templates = built,
                anchors = foldedAnchors.toSet(),
                trailingMarker = marker,
                outputSeparator = outputSeparator,
                refusals = rows,
                requiresReviewedRefusals = requiresReviewedRefusals,
                capitalizedNounGate = capitalizedNounGate,
            )
        }
    }
}

/**
 * Minute-first anchored clock-idiom pass for German (`:`) and Dutch (`.`) (#1677),
 * ported from macOS `LanguageClockIdiomPass.swift`.
 */
internal class LanguageClockIdiomPass(
    val grammar: LanguageNumberGrammar,
    val rules: LanguageClockIdiomRules,
) {
    internal sealed interface Refusal {
        data class LiteralPhrase(val entry: String) : Refusal
        data object NoAnchor : Refusal
        data object AmbiguousClockFace : Refusal
        data object ExceedsLimit : Refusal
        data object NumberContinuationAfter : Refusal
        data object MeasurementOrCurrencyTail : Refusal
        data object NounAfterMinuteIdiom : Refusal
        data object ArticleHourBeforeWord : Refusal
        data class EditRefused(val refusal: LanguageEditRefusal) : Refusal
    }

    internal sealed interface Disposition {
        data class Proposed(val edit: LanguageTextEdit) : Disposition
        data class Refused(val refusal: Refusal) : Disposition
    }

    internal data class Candidate(val range: Utf16Range, val hour: Int?, val disposition: Disposition)

    internal data class Run(
        val edits: List<LanguageTextEdit>,
        val candidates: List<Candidate>,
        val candidatesTruncated: Boolean,
    ) {
        companion object {
            const val DIAGNOSTIC_LIMIT = 64
        }
    }

    internal sealed interface Outcome {
        data class Ran(val run: Run) : Outcome
        data class Unavailable(val reason: String) : Outcome
    }

    private data class Word(
        val start: Int,
        val end: Int,
        val text: String,
        val folded: String,
        val hasLeadingPunctuation: Boolean,
        val hasTrailingPunctuation: Boolean,
        val gapAfterIsHorizontal: Boolean,
        val chunkText: String,
        val chunkEnd: Int,
    )

    private val ordinalPrefixes: Set<String> = buildSet {
        for ((spelling, form) in grammar.ordinalForms) {
            for (joint in form.joints) {
                add(spelling.substring(0, spelling.offsetByCodePoints(0, joint)))
            }
        }
    }

    fun propose(snapshot: LanguageTextSnapshot): Outcome {
        if (rules.templates.isEmpty() || rules.anchors.isEmpty() || rules.trailingMarker.isEmpty()) {
            return Outcome.Unavailable("incomplete clock-idiom rules")
        }
        if (rules.requiresReviewedRefusals && rules.refusals.isEmpty()) {
            return Outcome.Unavailable("incomplete clock-idiom rules")
        }
        val words = wordsOf(snapshot.chunks)
        val parser = LanguageNumberParser(grammar)
        val phrases = rules.phrases.sortedByDescending { it.first.size }
        val templates = rules.templates.sortedByDescending { it.tokens.size }

        val edits = ArrayList<LanguageTextEdit>()
        val candidates = ArrayList<Candidate>()
        var truncated = false
        var index = 0
        while (index < words.size) {
            var consumed = 0
            var candidate: Candidate? = null

            val phraseMatch = phrases.firstOrNull { matches(it.first, index, words) }
            if (phraseMatch != null) {
                consumed = phraseMatch.first.size
                candidate = Candidate(
                    range = Utf16Range(words[index].start, words[index + consumed - 1].end),
                    hour = null,
                    disposition = Disposition.Refused(Refusal.LiteralPhrase(phraseMatch.second)),
                )
            } else {
                for (template in templates) {
                    if (candidate != null || template.minuteSlot != null) continue
                    val split = gluedAnchorSplit(words[index], template.tokens[0]) ?: continue
                    val width = template.tokens.size + 1
                    if (!windowIsContiguous(words, index, width)) continue
                    if (template.tokens.size > 1 && !matches(template.tokens.drop(1), index + 1, words)) continue
                    val hourWord = words[index + width - 1]
                    val parsed = parser.parse(
                        LanguageNumberKind.CLOCK_HOUR,
                        snapshot,
                        Utf16Range(hourWord.start, hourWord.end),
                    )
                    if (parsed !is LanguageNumberResult.Parsed) continue
                    consumed = width
                    candidate = decide(
                        template = template,
                        hour = parsed.number.value,
                        minute = template.minute,
                        first = index,
                        hourIndex = index + width - 1,
                        words = words,
                        snapshot = snapshot,
                        gluedAnchorUtf16 = split,
                    )
                }
                for (template in templates) {
                    if (candidate != null) break
                    val slotWidth = if (template.minuteSlot == null) 0 else 1
                    val width = slotWidth + template.tokens.size + 1
                    if (!windowIsContiguous(words, index, width)) continue
                    if (!matches(template.tokens, index + slotWidth, words)) continue
                    var minute = template.minute
                    val slot = template.minuteSlot
                    if (slot != null) {
                        val spoken = spokenMinute(words[index], parser, snapshot) ?: continue
                        if (spoken !in slot.minutes) continue
                        minute = template.minute + slot.sign * spoken
                    }
                    val hourWord = words[index + width - 1]
                    val parsed = parser.parse(
                        LanguageNumberKind.CLOCK_HOUR,
                        snapshot,
                        Utf16Range(hourWord.start, hourWord.end),
                    )
                    if (parsed !is LanguageNumberResult.Parsed) continue
                    consumed = width
                    candidate = decide(
                        template = template,
                        hour = parsed.number.value,
                        minute = minute,
                        first = index,
                        hourIndex = index + width - 1,
                        words = words,
                        snapshot = snapshot,
                    )
                }
            }

            if (candidate == null || consumed == 0) {
                index++
                continue
            }
            val disp = candidate.disposition
            if (disp is Disposition.Proposed) edits += disp.edit
            if (candidates.size < Run.DIAGNOSTIC_LIMIT) {
                candidates += candidate
            } else {
                truncated = true
            }
            index += consumed
        }
        return Outcome.Ran(Run(edits, candidates, truncated))
    }

    private fun wordsOf(chunks: List<LanguageProtectedSpans.Chunk>): List<Word> = chunks.map { chunk ->
        val split = LanguageProtectedSpans.splitEdgePunctuation(chunk.text)
        Word(
            start = chunk.range.start + split.leadingUtf16,
            end = chunk.range.end - split.trailingUtf16,
            text = split.core,
            folded = LanguageNumberGrammar.fold(split.core),
            hasLeadingPunctuation = split.leadingUtf16 > 0,
            hasTrailingPunctuation = split.trailingUtf16 > 0,
            gapAfterIsHorizontal = chunk.gapAfterIsHorizontal,
            chunkText = chunk.text,
            chunkEnd = chunk.range.end,
        )
    }

    private fun windowIsContiguous(words: List<Word>, first: Int, width: Int): Boolean {
        if (width <= 0 || first + width > words.size) return false
        for (offset in 0 until width) {
            val w = words[first + offset]
            if (w.text.isEmpty()) return false
            if (offset > 0 && w.hasLeadingPunctuation) return false
            if (offset < width - 1 && (w.hasTrailingPunctuation || !w.gapAfterIsHorizontal)) return false
        }
        return true
    }

    private fun gluedAnchorSplit(word: Word, firstToken: String): Int? {
        if (word.hasLeadingPunctuation || !word.folded.endsWith(firstToken) || word.folded.length <= firstToken.length) {
            return null
        }
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(word.text)
        iterator.first()
        var pos = iterator.next()
        while (pos != BreakIterator.DONE && pos < word.text.length) {
            val prefixFolded = LanguageNumberGrammar.fold(word.text.substring(0, pos))
            if (listOf(prefixFolded) in rules.anchors) {
                val restFolded = LanguageNumberGrammar.fold(word.text.substring(pos))
                if (restFolded == firstToken) return pos
            }
            pos = iterator.next()
        }
        return null
    }

    private fun matches(phrase: List<String>, index: Int, words: List<Word>): Boolean {
        if (!windowIsContiguous(words, index, phrase.size)) return false
        for (offset in phrase.indices) {
            if (words[index + offset].folded != phrase[offset]) return false
        }
        return true
    }

    private fun spokenMinute(word: Word, parser: LanguageNumberParser, snapshot: LanguageTextSnapshot): Int? {
        if (word.text.length in 1..2 && word.text.all { it in '0'..'9' }) return word.text.toIntOrNull()
        if (hasNumeric(word.text)) return null
        val parsed = parser.parse(LanguageNumberKind.CARDINAL, snapshot, Utf16Range(word.start, word.end))
        return (parsed as? LanguageNumberResult.Parsed)?.number?.value
    }

    private fun decide(
        template: LanguageClockIdiomRules.Template,
        hour: Int,
        minute: Int,
        first: Int,
        hourIndex: Int,
        words: List<Word>,
        snapshot: LanguageTextSnapshot,
        gluedAnchorUtf16: Int? = null,
    ): Candidate {
        val idiomStart = words[first].start + (gluedAnchorUtf16 ?: 0)
        val space = if (gluedAnchorUtf16 == null) "" else " "
        val range = Utf16Range(idiomStart, words[hourIndex].end)
        fun refuse(r: Refusal) = Candidate(range, hour, Disposition.Refused(r))

        if (hourIndex - first + 1 > MAX_TOKENS || range.length > MAX_SPAN_UTF16) return refuse(Refusal.ExceedsLimit)
        if (gluedAnchorUtf16 == null && !hasAnchor(first, words)) return refuse(Refusal.NoAnchor)
        if (hour !in template.inputHours) return refuse(Refusal.AmbiguousClockFace)
        if (words[hourIndex].folded in grammar.nonStandalone && !endsPhrase(hourIndex, words)) {
            return refuse(Refusal.ArticleHourBeforeWord)
        }
        if (hasNumberContinuation(hourIndex, words, snapshot)) return refuse(Refusal.NumberContinuationAfter)
        if (hasCompetingUnit(hourIndex, words)) return refuse(Refusal.MeasurementOrCurrencyTail)
        if (template.minuteSlot != null && rules.capitalizedNounGate && nounFollows(hourIndex, words)) {
            return refuse(Refusal.NounAfterMinuteIdiom)
        }
        val minutes = if (minute < 10) "0$minute" else "$minute"
        val written = "${hour + template.hourOffset}${rules.outputSeparator}$minutes"
        val hourWord = words[hourIndex]
        val digitChunks = (first..hourIndex)
            .map { words[it] }
            .filter { hasNumeric(it.chunkText) }
            .map { Utf16Range(it.chunkEnd - it.chunkText.length, it.chunkEnd) }

        val minted = if (digitChunks.isEmpty()) {
            snapshot.edit(range, space + written)
        } else {
            val hourHasDigit = hasNumeric(hourWord.chunkText)
            val end = if (hourHasDigit) hourWord.chunkEnd else hourWord.end
            val closing = if (hourHasDigit) snapshot.substring(Utf16Range(hourWord.end, hourWord.chunkEnd)).orEmpty() else ""
            snapshot.editReplacingClockChunks(Utf16Range(idiomStart, end), digitChunks, space + written + closing)
        }
        return when (minted) {
            is LanguageMintResult.Success -> Candidate(range, hour, Disposition.Proposed(minted.edit))
            is LanguageMintResult.Failure -> refuse(Refusal.EditRefused(minted.refusal))
        }
    }

    private fun hasAnchor(first: Int, words: List<Word>): Boolean {
        if (first <= 0 || words[first].hasLeadingPunctuation) return false
        val last = words[first - 1]
        if (last.hasTrailingPunctuation || !last.gapAfterIsHorizontal) return false
        for (anchor in rules.anchors) {
            if (anchor.size > first) continue
            val start = first - anchor.size
            if (!windowIsContiguous(words, start, anchor.size)) continue
            if (anchor.indices.all { words[start + it].folded == anchor[it] }) return true
        }
        return false
    }

    private fun endsPhrase(hourIndex: Int, words: List<Word>): Boolean {
        val hourWord = words[hourIndex]
        if (hourIndex + 1 >= words.size || hourWord.hasTrailingPunctuation || !hourWord.gapAfterIsHorizontal) {
            return true
        }
        return words[hourIndex + 1].folded == rules.trailingMarker
    }

    private fun followingTail(hourIndex: Int, words: List<Word>): Pair<Int, Boolean>? {
        var idx = hourIndex + 1
        var horizontal = words[hourIndex].gapAfterIsHorizontal
        while (idx < words.size) {
            val w = words[idx]
            if (isPunctuationOnly(w.chunkText) || w.folded == rules.trailingMarker) {
                horizontal = horizontal && w.gapAfterIsHorizontal
                idx++
                continue
            }
            return idx to horizontal
        }
        return null
    }

    private fun hasNumberContinuation(hourIndex: Int, words: List<Word>, snapshot: LanguageTextSnapshot): Boolean {
        val tail = followingTail(hourIndex, words) ?: return false
        val idx = tail.first
        val next = words[idx]
        if (hasDecimalDigit(next.chunkText)) return true
        val key = next.folded
        val parser = LanguageNumberParser(grammar)
        if (key !in grammar.nonStandalone &&
            parser.parse(LanguageNumberKind.CARDINAL, snapshot, Utf16Range(next.start, next.end)) is LanguageNumberResult.Parsed
        ) {
            return true
        }
        if (key in grammar.nonStandalone) {
            val maxW = minOf(3, words.size - idx)
            for (w in maxW downTo 2) {
                if (!windowIsContiguous(words, idx, w)) continue
                val span = Utf16Range(words[idx].start, words[idx + w - 1].end)
                if (parser.parse(LanguageNumberKind.CARDINAL, snapshot, span) is LanguageNumberResult.Parsed) return true
                if (parser.parse(LanguageNumberKind.ORDINAL, snapshot, span) is LanguageNumberResult.Parsed) return true
            }
            return idx + 1 < words.size && words[idx + 1].folded == grammar.connector
        }
        if (key == grammar.connector || key in grammar.standalone || key in grammar.compoundUnits ||
            key in grammar.tens || key in grammar.ordinalForms || key in ordinalPrefixes
        ) {
            return true
        }
        return false
    }

    private fun nounFollows(hourIndex: Int, words: List<Word>): Boolean {
        var idx = hourIndex
        while (idx + 1 < words.size) {
            val current = words[idx]
            if (current.hasTrailingPunctuation || !current.gapAfterIsHorizontal) return false
            val next = words[idx + 1]
            if (next.hasLeadingPunctuation || next.text.isEmpty()) return false
            val firstCp = next.text.codePointAt(0)
            if (Character.isUpperCase(firstCp)) return next.folded != rules.trailingMarker
            if (!Character.isLowerCase(firstCp) || !next.folded.endsWith("en")) return false
            idx++
        }
        return false
    }

    private fun hasCompetingUnit(hourIndex: Int, words: List<Word>): Boolean {
        val tail = followingTail(hourIndex, words) ?: return false
        if (!tail.second) return false
        return LanguageProtectedSpans.isMeasurementOrCurrencyUnit(words[tail.first].chunkText)
    }

    private fun hasNumeric(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (LanguageProtectedSpans.isNumericCodePoint(cp)) return true
            i += Character.charCount(cp)
        }
        return false
    }

    private fun hasDecimalDigit(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (LanguageProtectedSpans.isDecimalDigit(cp)) return true
            i += Character.charCount(cp)
        }
        return false
    }

    private fun isPunctuationOnly(text: String): Boolean {
        if (text.isEmpty()) return false
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            when (Character.getType(cp).toByte()) {
                Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
                Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION,
                Character.FINAL_QUOTE_PUNCTUATION, Character.OTHER_PUNCTUATION -> Unit
                else -> return false
            }
            i += Character.charCount(cp)
        }
        return true
    }

    companion object {
        const val MAX_SPAN_UTF16 = 128
        const val MAX_TOKENS = 8
    }
}
