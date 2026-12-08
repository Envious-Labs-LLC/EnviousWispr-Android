package com.envi.wispr.dictionary

import java.text.Normalizer
import java.util.Locale

/** The exact, bounded editor text and the span that a verified insertion added to it. */
internal class ObservedInsertion(val text: String, val start: Int, val end: Int) {
    init {
        require(start in 0 until end && end <= text.length)
    }
}

internal class FinishedEditCandidate(
    val original: String,
    val replacement: String,
    val context: String,
    val start: Int,
    val end: Int,
    /** Where [original] stands in the insertion's text, or -1 when not known (a fix rebuilt from its anchor). */
    val heardStart: Int = -1,
    val heardEnd: Int = -1,
) {
    fun overlaps(start: Int, end: Int): Boolean = start >= 0 && end > start && start < this.end && end > this.start

    companion object {
        const val MAX_FIELD_CHARS = 4_096
        private const val MAX_EDIT_CHARS = 96
        private const val MAX_CONTEXT_SIDE_CHARS = 160
        // Tokens of the changed middle that are aligned word by word; a longer middle is one hunk.
        private const val MAX_ALIGNED_TOKENS = 400
        // Separately fixed words in one dictation that are each still a candidate.
        const val MAX_CHANGES = 5

        /**
         * The field must hold the text around the dictation exactly as it was: [edited] is compared with the original
         * insertion, and a change outside the dictated span refuses (`change_outside_dictated_span`).
         */
        fun from(insertion: ObservedInsertion, edited: String, onReject: (String) -> Unit = {}): FinishedEditCandidate? {
            if (edited.length > MAX_FIELD_CHARS) return null.also { onReject("field_over_limit") }
            val original = insertion.text
            val head = original.substring(0, insertion.start)
            val tail = original.substring(insertion.end)
            if (!edited.startsWith(head) || !edited.endsWith(tail) || edited.length < head.length + tail.length) {
                return null.also { onReject("change_outside_dictated_span") }
            }
            return from(insertion, edited, head.length, edited.length - tail.length, onReject)
        }

        /**
         * The dictated words as they stand in [edited], [regionStart] to [regionEnd] (tracked by the watch through each
         * text change, so text typed before or after the dictation does not matter), compared with what was dictated.
         * Words are aligned one by one: changes to spaces or punctuation alone are ignored, and exactly one changed run
         * of words is the candidate. Compared against the original insertion, never an intermediate half-typed word.
         * [onReject] receives the name of the check that refused (no text), for diagnostics only.
         */
        fun from(
            insertion: ObservedInsertion,
            edited: String,
            regionStart: Int,
            regionEnd: Int,
            onReject: (String) -> Unit = {},
        ): FinishedEditCandidate? {
            val scan = scan(insertion, edited, regionStart, regionEnd, onReject)
            if (scan.changes > 1) return null.also { onReject("several_word_edits") }
            return scan.candidates.singleOrNull()
        }

        /** The changed runs of dictated words ([changes]) and, of those, the ones that are a possible fix. */
        class Scan(val changes: Int, val candidates: List<FinishedEditCandidate>)

        /**
         * Every changed run of dictated words in the region, each checked as [from] checks one. A phone user often fixes
         * two words of one message (S26 build 361: "Wisprized" and "Ulex"); each fixed word is its own candidate, at most
         * [MAX_CHANGES] of them. [onReject] gets the one run's refusal when there is one run, or why there is none.
         */
        fun scan(
            insertion: ObservedInsertion,
            edited: String,
            regionStart: Int,
            regionEnd: Int,
            onReject: (String) -> Unit = {},
        ): Scan {
            fun reject(check: String): Scan = Scan(0, emptyList()).also { onReject(check) }
            if (edited.length > MAX_FIELD_CHARS) return reject("field_over_limit")
            if (regionStart < 0 || regionEnd < regionStart || regionEnd > edited.length) return reject("region_unknown")
            val original = insertion.text
            val dictated = tokens(original, insertion.start, insertion.end)
            val now = tokens(edited, regionStart, regionEnd)
            val wordHunks = joinAcrossSpaces(align(dictated, now), dictated).filter { hunk ->
                hunk.oldTokens(dictated).any { it.word } || hunk.newTokens(now).any { it.word }
            }
            // Words only added apart from the fix ("thanks" typed after the last dictated word) change no dictated word:
            // with a fix elsewhere they are not a second edit (Antigravity v2 1B).
            val hunks = if (wordHunks.size > 1) wordHunks.filter { hunk -> hunk.oldTokens(dictated).any { it.word } } else wordHunks
            if (hunks.isEmpty()) return reject("text_unchanged")
            // More changed runs than a fix of a few words is a rewrite, not a correction.
            if (hunks.size > MAX_CHANGES) return Scan(hunks.size, emptyList())
            val candidates = hunks.mapNotNull { hunk ->
                check(hunk, dictated, now, original, edited) { if (hunks.size == 1) onReject(it) }
            }
            return Scan(hunks.size, candidates)
        }

        /** One changed run as a candidate, or null with the check that refused it. */
        private fun check(
            hunk: Hunk,
            dictated: List<Token>,
            now: List<Token>,
            original: String,
            edited: String,
            onReject: (String) -> Unit,
        ): FinishedEditCandidate? {
            fun reject(check: String): FinishedEditCandidate? = null.also { onReject(check) }
            // Spaces and punctuation at either end of the changed run are not part of the word.
            val old = hunk.oldTokens(dictated).trimToWords()
            val new = hunk.newTokens(now).trimToWords()
            if (old.isEmpty() || new.isEmpty()) return reject("empty_word_span")
            val heard = original.substring(old.first().start, old.last().end)
            val corrected = edited.substring(new.first().start, new.last().end)
            if (!isPossibleTerm(heard)) return reject("heard_not_a_term")
            if (!isPossibleTerm(corrected)) return reject("correction_not_a_term")
            if (comparisonForm(heard) == comparisonForm(corrected)) return reject("case_or_form_only_change")
            if (isDeletionOnly(heard, corrected)) return reject("unfinished_deletion")
            val contextStart = maxOf(0, old.first().start - MAX_CONTEXT_SIDE_CHARS)
            val contextEnd = minOf(original.length, old.last().end + MAX_CONTEXT_SIDE_CHARS)
            return FinishedEditCandidate(
                heard, corrected, original.substring(contextStart, contextEnd),
                new.first().start, new.last().end, old.first().start, old.last().end,
            )
        }

        /**
         * [original] fixed to [replacement] at [start], under the same checks as [from]: a possible term,
         * more than a case change, and no half-finished backspace. Null when it no longer passes.
         */
        fun withReplacement(original: String, context: String, replacement: String, start: Int): FinishedEditCandidate? {
            if (replacement.isEmpty() || replacement.first().isWhitespace() || replacement.last().isWhitespace()) return null
            if (!isPossibleTerm(replacement)) return null
            if (comparisonForm(original) == comparisonForm(replacement)) return null
            if (isDeletionOnly(original, replacement)) return null
            return FinishedEditCandidate(original, replacement, context, start, start + replacement.length)
        }

        /** A letter, digit or combining mark: the one word-character rule (the #589 undo guard uses it too). */
        fun wordPart(char: Char): Boolean =
            char.isLetterOrDigit() || Character.getType(char) in Character.NON_SPACING_MARK.toInt()..Character.COMBINING_SPACING_MARK.toInt()

        /**
         * Mac #3105 and #3949 (CorrectionCandidateFilter.isDeletionOnly), same rule: the correction is the heard text with
         * two or more letters removed and nothing added, and every way to read it removes two or more letters from one
         * place. That is a backspace stopped half-way ("Visprize" to "Visp", "John Smith" to "John"). Removing one letter
         * ("Saurabhs" to "Saurabh"), or single letters in separate places ("Whisper" to "Wispr"), is a real fix.
         */
        fun isDeletionOnly(original: String, corrected: String): Boolean {
            val o = original.lowercase(Locale.ROOT).toCharArray()
            val c = corrected.lowercase(Locale.ROOT).toCharArray()
            if (c.size >= o.size) return false
            val removedLetters = o.count { it.isLetter() } - c.count { it.isLetter() }
            if (removedLetters < 2) return false
            var i = 0
            for (ch in o) if (i < c.size && ch == c[i]) i++
            if (i != c.size) return false
            return !canRemoveOnlySeparateSingleLetters(o, c)
        }

        /** Some alignment keeps [c] in order and removes at most one letter between two kept characters. */
        private fun canRemoveOnlySeparateSingleLetters(o: CharArray, c: CharArray): Boolean {
            var reach = Array(c.size + 1) { BooleanArray(2) }
            reach[0][0] = true
            for (ch in o) {
                val next = Array(c.size + 1) { BooleanArray(2) }
                for (j in 0..c.size) for (k in 0..1) {
                    if (!reach[j][k]) continue
                    if (j < c.size && ch == c[j]) next[j + 1][0] = true
                    val letters = k + if (ch.isLetter()) 1 else 0
                    if (letters < 2) next[j][letters] = true
                }
                reach = next
            }
            return reach[c.size][0] || reach[c.size][1]
        }

        private class Token(val text: String, val start: Int, val end: Int, val word: Boolean)

        /** Words (runs of word characters) and single other characters, with their positions in [text]. */
        private fun tokens(text: String, from: Int, to: Int): List<Token> {
            val out = ArrayList<Token>()
            var i = from
            while (i < to) {
                if (wordPart(text[i])) {
                    var j = i
                    while (j < to && wordPart(text[j])) j++
                    out += Token(text.substring(i, j), i, j, true)
                    i = j
                } else {
                    out += Token(text[i].toString(), i, i + 1, false)
                    i++
                }
            }
            return out
        }

        private class Hunk(val oldFrom: Int, val oldTo: Int, val newFrom: Int, val newTo: Int) {
            fun oldTokens(tokens: List<Token>) = tokens.subList(oldFrom, oldTo)
            fun newTokens(tokens: List<Token>) = tokens.subList(newFrom, newTo)
        }

        /**
         * Changed runs kept apart only by matching spaces or punctuation are one change: "vis prize" to "Wispr Eyes"
         * keeps the space between, and the two words are one fix, not two (Antigravity bbc49b23 7A).
         */
        private fun joinAcrossSpaces(hunks: List<Hunk>, dictated: List<Token>): List<Hunk> {
            val out = ArrayList<Hunk>()
            for (hunk in hunks) {
                val last = out.lastOrNull()
                // Only two changed dictated words with nothing but spaces between them; a sentence break, or a word only
                // added, keeps them apart (Antigravity 56f7d285 #1).
                if (last != null && last.oldTokens(dictated).any { it.word } && hunk.oldTokens(dictated).any { it.word } &&
                    dictated.subList(last.oldTo, hunk.oldFrom).all { it.text.isBlank() }
                ) {
                    out[out.size - 1] = Hunk(last.oldFrom, hunk.oldTo, last.newFrom, hunk.newTo)
                } else {
                    out += hunk
                }
            }
            return out
        }

        private fun List<Token>.trimToWords(): List<Token> {
            val first = indexOfFirst { it.word }
            if (first < 0) return emptyList()
            return subList(first, indexOfLast { it.word } + 1)
        }

        /** The runs of tokens that differ: common ends first, then a longest-common-subsequence over the middle. */
        private fun align(a: List<Token>, b: List<Token>): List<Hunk> {
            var p = 0
            while (p < a.size && p < b.size && a[p].text == b[p].text) p++
            var s = 0
            while (s < a.size - p && s < b.size - p && a[a.size - 1 - s].text == b[b.size - 1 - s].text) s++
            val aEnd = a.size - s
            val bEnd = b.size - s
            val n = aEnd - p
            val m = bEnd - p
            if (n == 0 && m == 0) return emptyList()
            if (n == 0 || m == 0 || n > MAX_ALIGNED_TOKENS || m > MAX_ALIGNED_TOKENS) return listOf(Hunk(p, aEnd, p, bEnd))
            // lcs[i][j]: the common subsequence length of a[p+i until aEnd] and b[p+j until bEnd].
            val lcs = Array(n + 1) { IntArray(m + 1) }
            for (i in n - 1 downTo 0) for (j in m - 1 downTo 0) {
                lcs[i][j] = if (a[p + i].text == b[p + j].text) lcs[i + 1][j + 1] + 1 else maxOf(lcs[i + 1][j], lcs[i][j + 1])
            }
            val hunks = ArrayList<Hunk>()
            var i = 0
            var j = 0
            var openI = -1
            var openJ = -1
            fun close() {
                if (openI >= 0) hunks += Hunk(p + openI, p + i, p + openJ, p + j)
                openI = -1
                openJ = -1
            }
            while (i < n || j < m) {
                if (i < n && j < m && a[p + i].text == b[p + j].text) {
                    close()
                    i++
                    j++
                } else {
                    if (openI < 0) { openI = i; openJ = j }
                    if (j >= m || i < n && lcs[i + 1][j] >= lcs[i][j + 1]) i++ else j++
                }
            }
            close()
            return hunks
        }

        private fun isPossibleTerm(text: String): Boolean =
            text.length in 1..MAX_EDIT_CHARS && text.any { it.isLetter() } &&
                text.all { wordPart(it) || it.isWhitespace() } &&
                text.splitToSequence(' ', '\t', '\n').count { it.isNotBlank() } in 1..4

        private fun comparisonForm(text: String): String =
            Normalizer.normalize(text, Normalizer.Form.NFC).lowercase(Locale.ROOT)
    }
}
