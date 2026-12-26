package com.envi.wispr.cleanup

/**
 * International and domestic telephone-number cleanup pass (#1677, #3503),
 * ported from macOS `LanguagePhonePrefixPass.swift`.
 *
 * - German runs full signed (spoken trigger, glued trigger, written non-space sign) + unsigned
 *   (calling-code international + `homeRegion`-gated domestic) paths.
 * - `fr`, `es`, `it`, `pt`, `nl`, `pl`, `sv`, `uk` run the signed path only.
 * - Every edit is atomic and preserves exact ASCII digits via `LanguageTextSnapshot.editRegroupingDigits`
 *   (or replaces only the spoken trigger + separator on the 7..15-digit sign-only fallback).
 */
internal class LanguagePhonePrefixPass(
    val grammar: LanguageNumberGrammar?,
    val rules: LanguagePhonePrefixRules,
    val metadata: LanguagePhoneMetadata = LanguagePhoneMetadata.shared,
) {
    internal sealed interface Refusal {
        data object ArithmeticOperandBefore : Refusal
        data object WordFollowsTrigger : Refusal
        data object NotFollowedByDigit : Refusal
        data object TemperatureOrPercentTail : Refusal
        data object MeasurementOrCurrencyTail : Refusal
        data object MalformedContinuation : Refusal
        data object OverLimit : Refusal
        data object AlreadyWellFormed : Refusal
        data class NotAValidNumber(val reason: LanguagePhoneMetadata.Invalid) : Refusal
        data object ThousandsGroupedAmount : Refusal
        data class MetadataUnavailable(val reason: String) : Refusal
        data object AttachedToAnotherField : Refusal
        data object LocalOrNationalQualifier : Refusal
        data class EditRefused(val refusal: LanguageEditRefusal) : Refusal
    }

    internal sealed interface Decision {
        data class Proposed(val edit: LanguageTextEdit) : Decision
        data class Refused(val refusal: Refusal) : Decision
    }

    internal data class Candidate(val trigger: Utf16Range, val decision: Decision)

    internal data class Run(
        val edits: List<LanguageTextEdit>,
        val candidates: List<Candidate>,
        val candidatesTruncated: Boolean,
    ) {
        companion object {
            const val DIAGNOSTIC_LIMIT = 64
        }
    }

    private data class CandidateOutcome(val marker: Utf16Range, val decision: Decision, val end: Int)

    private enum class AnchorKind { SPOKEN, SPOKEN_GLUED, WRITTEN }

    private data class Anchor(val kind: AnchorKind, val marker: Utf16Range, val chunkStart: Int)

    private data class Word(
        val core: String,
        val folded: String,
        val capitalized: Boolean,
        val endsSentence: Boolean,
    )

    private enum class UnitTail { NONE, TEMPERATURE_OR_PERCENT, OTHER_UNIT_OR_CURRENCY }

    private enum class Separator { SPACE, COMMA, DOT, SLASH, HYPHEN }

    private sealed interface RunScan {
        data class Matched(
            val digits: String,
            val separators: List<Separator>,
            val groupLengths: List<Int>,
            val end: Int,
        ) : RunScan {
            val firstGroup: Int get() = groupLengths.first()
        }
        data object Malformed : RunScan
        data object OverLimit : RunScan
    }

    fun propose(snapshot: LanguageTextSnapshot, homeRegion: String? = null): Run {
        val chunks = snapshot.chunks
        val parser = grammar?.let { LanguageNumberParser(it) }
        val words = wordsOf(chunks)
        val edits = ArrayList<LanguageTextEdit>()
        val candidates = ArrayList<Candidate>()
        var truncated = false
        var consumedUpTo = 0

        for (index in chunks.indices) {
            if (chunks[index].range.start < consumedUpTo) continue
            val result = anchorIn(chunks[index], snapshot)
                ?.let { decide(it, index, chunks, words, snapshot, parser) }
                ?: decideUnsigned(index, chunks, words, snapshot, parser, homeRegion)
                ?: continue
            if (result.decision is Decision.Proposed) {
                edits += result.decision.edit
                consumedUpTo = result.end
            }
            if (candidates.size < Run.DIAGNOSTIC_LIMIT) {
                candidates += Candidate(result.marker, result.decision)
            } else {
                truncated = true
            }
        }
        return Run(edits, candidates, truncated)
    }

    private fun anchorIn(chunk: LanguageProtectedSpans.Chunk, snapshot: LanguageTextSnapshot): Anchor? {
        val text = snapshot.text
        var cursor = chunk.range.start
        while (cursor < chunk.range.end) {
            val cp = text.codePointAt(cursor)
            if (cp > 0xFFFF || cp.toChar() !in LanguageProtectedSpans.DEFAULT_OPENING_PUNCTUATION) break
            cursor += Character.charCount(cp)
        }
        val start = cursor
        if (start >= chunk.range.end) return null
        if (text[start] == '+') {
            if (!isAsciiDigitAt(text, start + 1)) return null
            return Anchor(AnchorKind.WRITTEN, Utf16Range(start, start + 1), chunk.range.start)
        }
        var wordEnd = start
        while (wordEnd < chunk.range.end) {
            val cp = text.codePointAt(wordEnd)
            if (!Character.isLetter(cp)) break
            wordEnd += Character.charCount(cp)
        }
        if (wordEnd == start) return null
        val word = snapshot.substring(Utf16Range(start, wordEnd)) ?: return null
        if (LanguageNumberGrammar.fold(word) !in rules.triggers) return null
        if (wordEnd == chunk.range.end) {
            return Anchor(AnchorKind.SPOKEN, Utf16Range(start, wordEnd), chunk.range.start)
        }
        if (!isAsciiDigitAt(text, wordEnd)) return null
        return Anchor(AnchorKind.SPOKEN_GLUED, Utf16Range(start, wordEnd), chunk.range.start)
    }

    private fun wordsOf(chunks: List<LanguageProtectedSpans.Chunk>): List<Word> = chunks.map { chunk ->
        val split = LanguageProtectedSpans.splitEdgePunctuation(chunk.text)
        val firstCp = if (split.core.isNotEmpty()) split.core.codePointAt(0) else -1
        Word(
            core = split.core,
            folded = LanguageNumberGrammar.fold(split.core),
            capitalized = firstCp >= 0 && Character.isUpperCase(firstCp),
            endsSentence = split.trailing.any { it in SENTENCE_ENDERS } || !chunk.gapAfterIsHorizontal,
        )
    }

    private fun decideUnsigned(
        chunkIndex: Int,
        chunks: List<LanguageProtectedSpans.Chunk>,
        words: List<Word>,
        snapshot: LanguageTextSnapshot,
        parser: LanguageNumberParser?,
        homeRegion: String?,
    ): CandidateOutcome? {
        val classes = rules.unsigned ?: return null
        val text = snapshot.text
        val chunk = chunks[chunkIndex]
        var runStart = chunk.range.start
        while (runStart < chunk.range.end) {
            val cp = text.codePointAt(runStart)
            if (cp > 0xFFFF || cp.toChar() !in LanguageProtectedSpans.DEFAULT_OPENING_PUNCTUATION) break
            runStart += Character.charCount(cp)
        }
        if (!isAsciiDigitAt(text, runStart)) return null
        if (chunkIndex > 0 && !words[chunkIndex - 1].endsSentence) {
            val prev = chunks[chunkIndex - 1]
            val lastCp = text.codePointBefore(prev.range.end)
            if (LanguageProtectedSpans.isNumericCodePoint(lastCp) ||
                lastCp == '+'.code || lastCp == '-'.code || lastCp == '\u2212'.code
            ) {
                return null
            }
            if (words[chunkIndex - 1].folded in rules.triggers) return null
        }
        val scanned = scanRun(text, runStart, dotAfterFirstGroup = null) as? RunScan.Matched ?: return null
        if (scanned.digits.length !in 8..MAX_DIGITS || scanned.digits.startsWith("00")) return null
        if (Separator.DOT in scanned.separators) return null
        val groups = scanned.groupLengths
        if (groups.size == 3 && groups[0] <= 2 && groups[1] <= 2 && (groups[2] == 2 || groups[2] == 4)) {
            return null
        }
        val marker = Utf16Range(runStart, runStart + 1)
        val domestic = scanned.digits.startsWith("0")
        val written = snapshot.substring(Utf16Range(runStart, scanned.end))
        val formatted: String = if (domestic) {
            if (homeRegion == null) return null
            when (val ans = metadata.national(scanned.digits, homeRegion)) {
                is LanguagePhoneMetadata.NationalAnswer.Valid -> ans.formatted
                is LanguagePhoneMetadata.NationalAnswer.Refused -> return null
                is LanguagePhoneMetadata.NationalAnswer.Unavailable -> {
                    return CandidateOutcome(marker, Decision.Refused(Refusal.MetadataUnavailable(ans.reason)), 0)
                }
            }.also { if (written == it) return null }
        } else {
            if (scanned.separators.isEmpty()) return null
            when (val ans = metadata.international(scanned.digits)) {
                is LanguagePhoneMetadata.Answer.Valid -> {
                    if (ans.number.countryCode != scanned.digits.take(scanned.firstGroup)) return null
                    ans.number.formatted
                }
                is LanguagePhoneMetadata.Answer.Unavailable -> {
                    return CandidateOutcome(marker, Decision.Refused(Refusal.MetadataUnavailable(ans.reason)), 0)
                }
                is LanguagePhoneMetadata.Answer.Refused -> return null
            }
        }

        val lastIndex = chunks.indexOfFirst { it.range.start < scanned.end && scanned.end <= it.range.end }
        if (lastIndex < 0) return CandidateOutcome(marker, Decision.Refused(Refusal.MalformedContinuation), 0)
        if (!domestic && isBlockedAsThousandsGroupedAmount(scanned, chunkIndex, lastIndex, words, requirePhoneCueOnMatch = true)) {
            return CandidateOutcome(marker, Decision.Refused(Refusal.ThousandsGroupedAmount), 0)
        }
        if (numberPrecedes(chunkIndex, chunks, words, snapshot, parser) ||
            (chunkIndex > 0 && !words[chunkIndex - 1].endsSentence && words[chunkIndex - 1].folded == "minus")
        ) {
            return CandidateOutcome(marker, Decision.Refused(Refusal.ArithmeticOperandBefore), 0)
        }
        when (unitTail(scanned.end, chunks, words, text)) {
            UnitTail.TEMPERATURE_OR_PERCENT -> return CandidateOutcome(marker, Decision.Refused(Refusal.TemperatureOrPercentTail), 0)
            UnitTail.OTHER_UNIT_OR_CURRENCY -> return CandidateOutcome(marker, Decision.Refused(Refusal.MeasurementOrCurrencyTail), 0)
            UnitTail.NONE -> Unit
        }
        val (before, after, all) = sentenceWords(chunkIndex, lastIndex, words)
        if (attached(before, after, classes) || all.any { isNumberField(it, classes) }) {
            return CandidateOutcome(marker, Decision.Refused(Refusal.AttachedToAnotherField), 0)
        }
        if (!domestic && all.any { it.folded in classes.localQualifiers }) {
            return CandidateOutcome(marker, Decision.Refused(Refusal.LocalOrNationalQualifier), 0)
        }
        val leading = snapshot.substring(Utf16Range(chunk.range.start, runStart))
            ?: return CandidateOutcome(marker, Decision.Refused(Refusal.MalformedContinuation), 0)
        val trailing = snapshot.substring(Utf16Range(scanned.end, chunks[lastIndex].range.end))
            ?: return CandidateOutcome(marker, Decision.Refused(Refusal.MalformedContinuation), 0)
        val range = Utf16Range(chunk.range.start, chunks[lastIndex].range.end)
        return when (val minted = snapshot.editRegroupingDigits(range, leading + formatted + trailing)) {
            is LanguageMintResult.Success -> CandidateOutcome(marker, Decision.Proposed(minted.edit), range.end)
            is LanguageMintResult.Failure -> CandidateOutcome(marker, Decision.Refused(Refusal.EditRefused(minted.refusal)), 0)
        }
    }

    private fun sentenceWords(
        first: Int,
        last: Int,
        words: List<Word>,
    ): Triple<List<Word>, List<Word>, List<Word>> {
        val before = ArrayList<Word>()
        var idx = first - 1
        while (idx >= 0 && !words[idx].endsSentence) {
            if (words[idx].core.isNotEmpty()) before += words[idx]
            idx--
        }
        val after = ArrayList<Word>()
        if (!words[last].endsSentence) {
            idx = last + 1
            while (idx < words.size) {
                if (words[idx].core.isNotEmpty()) after += words[idx]
                if (words[idx].endsSentence) break
                idx++
            }
        }
        return Triple(before, after, before + after)
    }

    private fun isNoun(word: Word, classes: LanguagePhonePrefixRules.Unsigned): Boolean =
        word.capitalized && word.core.isNotEmpty() && Character.isLetter(word.core.codePointAt(0)) &&
            word.folded !in classes.phoneWords && word.folded !in classes.nonNounWords

    private fun isNumberField(word: Word, classes: LanguagePhonePrefixRules.Unsigned): Boolean =
        word.folded !in classes.phoneWords &&
            classes.fieldSuffixes.any { word.folded.endsWith(it) && word.folded != it }

    private fun attached(
        before: List<Word>,
        after: List<Word>,
        classes: LanguagePhonePrefixRules.Unsigned,
    ): Boolean {
        var i = 0
        while (i < before.size && before[i].folded in classes.linkersBefore) i++
        if (i < before.size) {
            val word = before[i]
            if (word.folded in classes.valueVerbs) return true
            if (word.folded in classes.fieldSuffixes && i + 1 < before.size &&
                isNoun(before[i + 1], classes) && !before[i + 1].folded.endsWith(classes.possessiveSuffix)
            ) {
                return true
            }
            if (isNoun(word, classes)) {
                val possessorOfPhoneWord = i + 2 < before.size &&
                    before[i + 1].folded in classes.possessorArticles &&
                    before[i + 2].folded in classes.phoneWords
                if (!possessorOfPhoneWord) return true
            }
        }
        val next = after.firstOrNull()
        return next != null && isNoun(next, classes)
    }

    private fun decide(
        anchor: Anchor,
        chunkIndex: Int,
        chunks: List<LanguageProtectedSpans.Chunk>,
        words: List<Word>,
        snapshot: LanguageTextSnapshot,
        parser: LanguageNumberParser?,
    ): CandidateOutcome {
        val text = snapshot.text
        var runStart = anchor.marker.end
        var wordFollows = false
        if (anchor.kind == AnchorKind.SPOKEN) {
            while (runStart < text.length && isHorizontalWhitespaceAt(text, runStart)) {
                runStart += Character.charCount(text.codePointAt(runStart))
            }
            if (runStart == anchor.marker.end || !isAsciiDigitAt(text, runStart)) {
                wordFollows = runStart > anchor.marker.end && runStart < text.length &&
                    Character.isLetter(text.codePointAt(runStart))
                runStart = -1
            }
        }
        val startsWithDigit = runStart >= 0
        val dotAfterCallingCode: ((String) -> Boolean)? = if (anchor.kind == AnchorKind.SPOKEN) {
            { code -> metadata.isAssignedCallingCode(code) == true }
        } else {
            null
        }
        val scan = if (startsWithDigit) scanRun(text, runStart, dotAfterCallingCode) else null
        val tail = if (scan is RunScan.Matched) unitTail(scan.end, chunks, words, text) else UnitTail.NONE
        val operandBefore = numberPrecedes(chunkIndex, chunks, words, snapshot, parser)

        for (shape in LanguagePhonePrefixRules.Shape.entries) {
            val refusal: Refusal? = when (shape) {
                LanguagePhonePrefixRules.Shape.PLUS_BETWEEN_OPERANDS ->
                    if (startsWithDigit && operandBefore) Refusal.ArithmeticOperandBefore else null
                LanguagePhonePrefixRules.Shape.PLUS_JOINING_NOUNS ->
                    if (wordFollows) Refusal.WordFollowsTrigger else null
                LanguagePhonePrefixRules.Shape.PLUS_BEFORE_TEMPERATURE_OR_PERCENT ->
                    if (tail == UnitTail.TEMPERATURE_OR_PERCENT) Refusal.TemperatureOrPercentTail else null
                LanguagePhonePrefixRules.Shape.PLUS_NOT_FOLLOWED_BY_DIGIT ->
                    if (!startsWithDigit) Refusal.NotFollowedByDigit else null
            }
            if (refusal != null) return CandidateOutcome(anchor.marker, Decision.Refused(refusal), 0)
        }

        if (tail == UnitTail.OTHER_UNIT_OR_CURRENCY) {
            return CandidateOutcome(anchor.marker, Decision.Refused(Refusal.MeasurementOrCurrencyTail), 0)
        }
        val matched = when (scan) {
            is RunScan.Matched -> scan
            RunScan.OverLimit -> return CandidateOutcome(anchor.marker, Decision.Refused(Refusal.OverLimit), 0)
            RunScan.Malformed, null -> return CandidateOutcome(anchor.marker, Decision.Refused(Refusal.MalformedContinuation), 0)
        }
        if (anchor.kind == AnchorKind.WRITTEN && matched.separators.all { it == Separator.SPACE }) {
            return CandidateOutcome(anchor.marker, Decision.Refused(Refusal.AlreadyWellFormed), 0)
        }
        val lastIndex = chunks.indexOfFirst { it.range.start < matched.end && matched.end <= it.range.end }
        if (lastIndex < 0) return CandidateOutcome(anchor.marker, Decision.Refused(Refusal.MalformedContinuation), 0)

        val formatted: String = when (val ans = metadata.international(matched.digits)) {
            is LanguagePhoneMetadata.Answer.Valid -> {
                if (anchor.kind == AnchorKind.SPOKEN &&
                    isBlockedAsThousandsGroupedAmount(
                        matched = matched,
                        chunkIndex = chunkIndex,
                        lastIndex = lastIndex,
                        words = words,
                        requirePhoneCueOnMatch = ans.number.countryCode == matched.digits.take(matched.firstGroup),
                    )
                ) {
                    return CandidateOutcome(anchor.marker, Decision.Refused(Refusal.ThousandsGroupedAmount), 0)
                }
                ans.number.formatted
            }
            is LanguagePhoneMetadata.Answer.Unavailable -> {
                return CandidateOutcome(anchor.marker, Decision.Refused(Refusal.MetadataUnavailable(ans.reason)), 0)
            }
            is LanguagePhoneMetadata.Answer.Refused -> {
                if (isBlockedAsThousandsGroupedAmount(matched, chunkIndex, lastIndex, words, requirePhoneCueOnMatch = false)) {
                    return CandidateOutcome(anchor.marker, Decision.Refused(Refusal.ThousandsGroupedAmount), 0)
                }
                return fallback(anchor, matched, ans.reason, snapshot)
            }
        }

        val lastChunk = chunks[lastIndex]
        val leading = snapshot.substring(Utf16Range(anchor.chunkStart, anchor.marker.start))
            ?: return CandidateOutcome(anchor.marker, Decision.Refused(Refusal.MalformedContinuation), 0)
        val trailing = snapshot.substring(Utf16Range(matched.end, lastChunk.range.end))
            ?: return CandidateOutcome(anchor.marker, Decision.Refused(Refusal.MalformedContinuation), 0)
        val range = Utf16Range(anchor.chunkStart, lastChunk.range.end)
        return when (val minted = snapshot.editRegroupingDigits(range, leading + formatted + trailing)) {
            is LanguageMintResult.Success -> CandidateOutcome(anchor.marker, Decision.Proposed(minted.edit), range.end)
            is LanguageMintResult.Failure -> CandidateOutcome(anchor.marker, Decision.Refused(Refusal.EditRefused(minted.refusal)), 0)
        }
    }

    private fun isBlockedAsThousandsGroupedAmount(
        matched: RunScan.Matched,
        chunkIndex: Int,
        lastIndex: Int,
        words: List<Word>,
        requirePhoneCueOnMatch: Boolean,
    ): Boolean {
        if (!isThousandsGrouped(matched.groupLengths)) return false
        if (matched.separators.any { it == Separator.SLASH || it == Separator.HYPHEN }) return false
        if (!requirePhoneCueOnMatch) return true
        val (_, _, all) = sentenceWords(chunkIndex, lastIndex, words)
        return all.none { it.folded in rules.phoneCueWords }
    }

    private fun fallback(
        anchor: Anchor,
        matched: RunScan.Matched,
        reason: LanguagePhoneMetadata.Invalid,
        snapshot: LanguageTextSnapshot,
    ): CandidateOutcome {
        val digits = matched.digits
        val firstGroup = matched.firstGroup
        val refusal = Decision.Refused(Refusal.NotAValidNumber(reason))
        if (anchor.kind != AnchorKind.SPOKEN || digits.length !in MIN_FALLBACK_DIGITS..MAX_DIGITS) {
            return CandidateOutcome(anchor.marker, refusal, 0)
        }
        when (metadata.isAssignedCallingCode(digits.take(firstGroup))) {
            true -> Unit
            false -> return CandidateOutcome(anchor.marker, refusal, 0)
            null -> return CandidateOutcome(anchor.marker, Decision.Refused(Refusal.MetadataUnavailable("calling codes unavailable")), 0)
        }
        val text = snapshot.text
        var sepEnd = anchor.marker.end
        while (sepEnd < text.length && isHorizontalWhitespaceAt(text, sepEnd)) {
            sepEnd += Character.charCount(text.codePointAt(sepEnd))
        }
        val range = Utf16Range(anchor.marker.start, sepEnd)
        return when (val minted = snapshot.edit(range, rules.replacement)) {
            is LanguageMintResult.Success -> CandidateOutcome(anchor.marker, Decision.Proposed(minted.edit), matched.end)
            is LanguageMintResult.Failure -> CandidateOutcome(anchor.marker, Decision.Refused(Refusal.EditRefused(minted.refusal)), 0)
        }
    }

    private fun numberPrecedes(
        chunkIndex: Int,
        chunks: List<LanguageProtectedSpans.Chunk>,
        words: List<Word>,
        snapshot: LanguageTextSnapshot,
        parser: LanguageNumberParser?,
    ): Boolean {
        if (chunkIndex <= 0 || words[chunkIndex - 1].endsSentence) return false
        if (chunks[chunkIndex - 1].hasDecimalDigit) return true
        if (parser != null) {
            for (width in 1..3) {
                val first = chunkIndex - width
                if (first < 0) return false
                if (width > 1 && words[first].endsSentence) return false
                val span = Utf16Range(chunks[first].range.start, chunks[chunkIndex - 1].range.end)
                if (parser.parse(LanguageNumberKind.CARDINAL, snapshot, span) is LanguageNumberResult.Parsed) {
                    return true
                }
            }
            return false
        }
        return isSpokenOperand(words[chunkIndex - 1].folded, rules.spokenOperandWords)
    }

    private fun isSpokenOperand(folded: String, operands: Set<String>): Boolean {
        if (operands.isEmpty() || folded.isEmpty()) return false
        if (folded in operands) return true
        if ('-' !in folded) return false
        val parts = folded.split('-')
        return parts.any { it in operands } && parts.all { it in operands || it == "et" }
    }

    private fun unitTail(
        runEnd: Int,
        chunks: List<LanguageProtectedSpans.Chunk>,
        words: List<Word>,
        text: String,
    ): UnitTail {
        val numericIndex = chunks.indexOfFirst { it.range.start < runEnd && runEnd <= it.range.end }
        if (numericIndex < 0 || words[numericIndex].endsSentence) return UnitTail.NONE
        var cursor = chunks[numericIndex].range.end
        while (cursor < text.length &&
            (isHorizontalWhitespaceAt(text, cursor) || isEndingPunctuationAt(text, cursor))
        ) {
            if (text[cursor] in SENTENCE_ENDERS) return UnitTail.NONE
            cursor += Character.charCount(text.codePointAt(cursor))
        }
        if (cursor >= text.length) return UnitTail.NONE
        val chunkIndex = chunks.indexOfFirst { it.range.start == cursor }
        if (chunkIndex < 0) return UnitTail.NONE
        val word = chunks[chunkIndex].text
        if (LanguageProtectedSpans.isMeasurementOrCurrencyUnit(word)) {
            return if (LanguageProtectedSpans.isTemperatureOrPercentUnit(word)) {
                UnitTail.TEMPERATURE_OR_PERCENT
            } else {
                UnitTail.OTHER_UNIT_OR_CURRENCY
            }
        }
        val split = LanguageProtectedSpans.splitEdgePunctuation(word)
        if (split.trailing.isEmpty() && chunks[chunkIndex].gapAfterIsHorizontal &&
            chunkIndex + 1 < chunks.size && LanguageProtectedSpans.isCurrencyUnit(chunks[chunkIndex + 1].text)
        ) {
            return UnitTail.OTHER_UNIT_OR_CURRENCY
        }
        return UnitTail.NONE
    }

    private fun scanRun(
        text: String,
        start: Int,
        dotAfterFirstGroup: ((String) -> Boolean)?,
    ): RunScan {
        if (!isAsciiDigitAt(text, start)) return RunScan.Malformed
        val digits = StringBuilder()
        val separators = ArrayList<Separator>()
        val groupLengths = ArrayList<Int>()
        var position = start
        var end = start

        fun completed(): RunScan = RunScan.Matched(digits.toString(), separators, groupLengths, end)

        fun finishAtBoundary(boundary: Int): RunScan {
            var cursor = boundary
            while (cursor < text.length) {
                val cp = text.codePointAt(cursor)
                if (Character.isLetter(cp) || LanguageProtectedSpans.isNumericCodePoint(cp)) break
                cursor += Character.charCount(cp)
            }
            if (cursor < text.length && LanguageProtectedSpans.isNumericCodePoint(text.codePointAt(cursor))) {
                return RunScan.Malformed
            }
            return completed()
        }

        while (true) {
            var groupEnd = position
            while (isAsciiDigitAt(text, groupEnd)) {
                digits.append(text[groupEnd])
                groupEnd++
            }
            end = groupEnd
            groupLengths += groupEnd - position
            if (digits.length > MAX_DIGITS || groupEnd - start > MAX_RUN_UTF16) return RunScan.OverLimit
            if (groupEnd >= text.length) return completed()

            val gluedSep = gluedSeparator(text[groupEnd])
            if (gluedSep != null && isAsciiDigitAt(text, groupEnd + 1)) {
                separators += gluedSep
                position = groupEnd + 1
                continue
            }

            if (separators.isEmpty() && dotAfterFirstGroup != null && text[groupEnd] == '.') {
                var after = groupEnd + 1
                while (after < text.length && isHorizontalWhitespaceAt(text, after)) {
                    after += Character.charCount(text.codePointAt(after))
                }
                if (after > groupEnd + 1 && isAsciiDigitAt(text, after) && dotAfterFirstGroup(digits.toString())) {
                    separators += Separator.DOT
                    position = after
                    continue
                }
            }

            var nextPos = groupEnd
            while (nextPos < text.length && isHorizontalWhitespaceAt(text, nextPos)) {
                nextPos += Character.charCount(text.codePointAt(nextPos))
            }
            val hadHorizontalGap = nextPos > groupEnd
            if (nextPos >= text.length) return completed()

            val followingCp = text.codePointAt(nextPos)
            if (LanguageProtectedSpans.isDecimalDigit(followingCp)) {
                if (!hadHorizontalGap || !isAsciiDigitAt(text, nextPos)) return RunScan.Malformed
                separators += Separator.SPACE
                position = nextPos
                continue
            }

            if (hadHorizontalGap) {
                val spacedSep = gluedSeparator(text[nextPos])
                if (spacedSep != null && spacedSep != Separator.DOT) {
                    var after = nextPos + 1
                    while (after < text.length && isHorizontalWhitespaceAt(text, after)) {
                        after += Character.charCount(text.codePointAt(after))
                    }
                    if (isAsciiDigitAt(text, after)) {
                        separators += spacedSep
                        position = after
                        continue
                    }
                }
            }

            if (followingCp == ','.code) {
                val commaEnd = nextPos + 1
                var after = commaEnd
                while (after < text.length && isHorizontalWhitespaceAt(text, after)) {
                    after += Character.charCount(text.codePointAt(after))
                }
                if (isAsciiDigitAt(text, after)) {
                    separators += Separator.COMMA
                    position = after
                    continue
                }
                if (after >= text.length) return completed()
                val afterCp = text.codePointAt(after)
                if (LanguageProtectedSpans.isDecimalDigit(afterCp)) return RunScan.Malformed
                if (LanguageProtectedSpans.isLineBreak(afterCp)) return finishAtBoundary(after)
                return if (after > commaEnd && Character.isLetter(afterCp)) completed() else RunScan.Malformed
            }

            if (LanguageProtectedSpans.isLineBreak(followingCp)) return finishAtBoundary(nextPos)
            if (hadHorizontalGap) return finishAtBoundary(nextPos)

            if (isEndingPunctuationCp(followingCp)) {
                var after = nextPos
                while (after < text.length) {
                    val cp = text.codePointAt(after)
                    if (!isEndingPunctuationCp(cp) && cp != ','.code) break
                    after += Character.charCount(cp)
                }
                if (after >= text.length) return completed()
                val afterCp = text.codePointAt(after)
                return if (LanguageProtectedSpans.isUnicodeWhiteSpace(afterCp)) finishAtBoundary(after) else RunScan.Malformed
            }
            return RunScan.Malformed
        }
    }

    private fun isAsciiDigitAt(text: String, index: Int): Boolean =
        index in text.indices && text[index] in '0'..'9'

    private fun isHorizontalWhitespaceAt(text: String, index: Int): Boolean {
        if (index !in text.indices) return false
        val cp = text.codePointAt(index)
        return LanguageProtectedSpans.isUnicodeWhiteSpace(cp) && !LanguageProtectedSpans.isLineBreak(cp)
    }

    private fun isEndingPunctuationAt(text: String, index: Int): Boolean =
        index in text.indices && isEndingPunctuationCp(text.codePointAt(index))

    private fun isEndingPunctuationCp(cp: Int): Boolean =
        cp <= 0xFFFF && cp.toChar() in ENDING_PUNCTUATION

    private fun gluedSeparator(ch: Char): Separator? = when (ch) {
        '.' -> Separator.DOT
        '/' -> Separator.SLASH
        '-' -> Separator.HYPHEN
        else -> null
    }

    companion object {
        const val MAX_DIGITS = LanguagePhoneMetadata.MAX_DIGITS
        const val MIN_FALLBACK_DIGITS = 7
        const val MAX_RUN_UTF16 = 128
        private const val ENDING_PUNCTUATION = ".!?;:)]}\"'»”’“‘"
        private const val SENTENCE_ENDERS = ".!?;"

        fun isThousandsGrouped(groups: List<Int>): Boolean =
            groups.size >= 3 && groups[0] in 1..3 && groups.drop(1).all { it == 3 }
    }
}
