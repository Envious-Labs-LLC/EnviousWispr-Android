package com.envi.wispr.vocabulary

import java.util.Locale
import kotlin.math.abs

/**
 * Pure custom-word matcher shared by the pre-model and post-model dictation paths.
 *
 * Authority is deterministic: exact compound, exact multi-word alias, fuzzy multi-word
 * alias, exact single-word alias, fuzzy single-word alias, then fuzzy canonical fallback.
 * Earlier replacements are protected so a later pass can never rewrite them.
 */
internal object StructuredTermRestorer {
    const val DEFAULT_THRESHOLD = 0.82
    const val MULTI_WORD_THRESHOLD = 0.85
    const val SHORT_TOKEN_THRESHOLD = 0.90
    const val AMBIGUITY_MARGIN = 0.05
    const val SHORT_TOKEN_MAX_LENGTH = 4

    // Match the same whitespace-delimited token cores as macOS while leaving
    // leading/trailing punctuation outside the replacement range.
    private val tokenRegex = Regex("[\\p{L}\\p{N}](?:\\S*[\\p{L}\\p{N}])?")
    private val stopwords = setOf(
        "the", "and", "or", "is", "to", "for", "in",
        "a", "at", "on", "of", "we", "you", "it",
    )
    private val reservedTriggerWords = setOf("emoji", "emoticon")
    internal val knownDomainSuffixes = setOf(
        "com", "org", "net", "edu", "gov", "mil", "int", "info", "biz", "name",
        "pro", "coop", "museum", "aero", "jobs", "mobi", "travel", "tel", "asia", "cat", "xxx",
        "io", "co", "dev", "app", "xyz", "me", "tv", "cc", "ai", "tech",
        "online", "site", "store", "shop", "cloud", "live", "life", "world", "media", "news",
        "agency", "studio", "design", "digital", "email", "expert", "guide", "help",
        "network", "software", "systems", "tools", "works", "so", "academy",
        "us", "uk", "ca", "au", "de", "fr", "jp", "cn", "in", "br", "ru", "es",
        "it", "nl", "se", "no", "dk", "fi", "pl", "ch", "at", "be", "pt", "gr",
        "ie", "nz", "sg", "hk", "tw", "kr", "mx", "ar", "za", "il", "ae", "sa",
        "tr", "id", "my", "th", "ph", "vn", "eu", "uy", "cl", "pe", "ec", "ve", "cr",
        "cz", "sk", "hu", "hr", "si", "bg", "ro", "ee", "lt", "lv", "ua",
    )

    private data class Surface(val value: String, val term: CustomTerm) {
        val key = value.lowercase(Locale.ROOT)
        val tokenCount = value.split(" ").size
        val joined = value.replace(" ", "")
    }

    private data class ScoredSurface(val surface: Surface, val score: Double)
    private data class ChosenSurface(val scored: ScoredSurface, val usedPeeled: Boolean)

    private sealed interface FuzzyOutcome {
        data class Candidate(val value: ScoredSurface) : FuzzyOutcome
        data object AlreadyCorrect : FuzzyOutcome
        data object Ambiguous : FuzzyOutcome
        data object None : FuzzyOutcome
    }

    private sealed interface FuzzyChoice {
        data class Candidate(val value: ChosenSurface) : FuzzyChoice
        data object AlreadyCorrect : FuzzyChoice
        data object None : FuzzyChoice
    }

    private data class DomainSplit(val bare: String, val suffix: String)

    class Matcher internal constructor(rawTerms: List<CustomTerm>) {
        private val terms = rawTerms.filter { it.spelling.isNotEmpty() }

        private val exactSingle = linkedMapOf<String, MutableList<Surface>>()
        private val exactMulti = linkedMapOf<String, MutableList<Surface>>()
        private val exactJoined = linkedMapOf<String, MutableList<Surface>>()
        private val fuzzySingleAliases: List<Surface>
        private val fuzzyMultiByCount: Map<Int, List<Surface>>
        private val fuzzyCanonicals: List<Surface>
        private val maxMultiSpan: Int

        init {
            terms.forEach { term -> term.aliases.forEach { alias -> addAlias(Surface(alias, term)) } }
            terms.forEach { term ->
                val canonical = Surface(term.spelling, term)
                if (canonical.tokenCount == 1) {
                    exactSingle.getOrPut(canonical.key) { mutableListOf() }.add(canonical)
                }
                addJoined(canonical, replaceOwner = true)
            }
            fuzzySingleAliases = exactSingle.values.mapNotNull(List<Surface>::firstOrNull)
            fuzzyMultiByCount = exactMulti.values.mapNotNull(List<Surface>::firstOrNull).groupBy(Surface::tokenCount)
            fuzzyCanonicals = terms.map { Surface(it.spelling, it) }
            maxMultiSpan = exactMulti.values.flatten().maxOfOrNull(Surface::tokenCount) ?: 1
        }

        fun restore(text: String): String {
            if (text.isBlank() || terms.isEmpty()) return text
            val protected = mutableListOf<Pair<String, String>>()
            fun markerFor(replacement: String, current: String): String {
                var marker = "\uE000" + "\uE001".repeat(protected.size + 1) + "\uE002"
                while (marker in text || marker in current) marker += "\uE001"
                protected += marker to replacement
                return marker
            }

            fun expand(value: String): String =
                protected.asReversed().fold(value) { expanded, (marker, replacement) -> expanded.replace(marker, replacement) }

            return expand(restoreClaims(text, ::markerFor, ::expand))
        }

        /** Qualification conservatively skips the whole sentence if any manual or built-in claim exists. */
        internal fun hasClaim(text: String): Boolean {
            if (terms.isEmpty() || text.isBlank()) return false
            return try {
                restoreClaims(text, { _, _ -> throw VocabularyClaimFound }, { it }, { throw VocabularyClaimFound })
                false
            } catch (_: VocabularyClaimFound) {
                true
            }
        }

        private object VocabularyClaimFound : RuntimeException()

        private fun restoreClaims(
            text: String,
            markerFor: (String, String) -> String,
            expand: (String) -> String,
            onCanonicalCompound: () -> Unit = {},
        ): String {
            // [expand] turns the markers of earlier replacements back into words, so a sentence boundary is read
            // from what the text will say ("prof." is still a title once a marker stands in for "Prof").
            fun opensSentenceAt(current: String, index: Int) = opensSentence(expand(current.substring(0, index)))
            var result = replaceCompounds(text, markerFor, ::opensSentenceAt, onCanonicalCompound)
            result = replaceMulti(result, markerFor, ::opensSentenceAt, fuzzy = false)
            result = replaceMulti(result, markerFor, ::opensSentenceAt, fuzzy = true)
            result = replaceSingleExact(result, markerFor, ::opensSentenceAt)
            return replaceSingleFuzzy(result, markerFor, ::opensSentenceAt)
        }

        private fun addAlias(surface: Surface) {
            if (surface.value.isBlank()) return
            val destination = if (surface.tokenCount > 1) exactMulti else exactSingle
            // macOS ordinary alias authority is last-writer-wins.
            destination[surface.key] = mutableListOf(surface)
            addJoined(surface, replaceOwner = false)
        }

        private fun addJoined(surface: Surface, replaceOwner: Boolean) {
            val key = surface.joined.lowercase(Locale.ROOT)
            if (key.length < 3) return
            if (replaceOwner) exactJoined[key] = mutableListOf(surface)
            else exactJoined.getOrPut(key) { mutableListOf() }.add(surface)
        }

        private fun replaceCompounds(
            text: String,
            markerFor: (String, String) -> String,
            opensSentenceAt: (String, Int) -> Boolean,
            onCanonicalCompound: () -> Unit,
        ): String {
            var current = text
            var tokens = tokenRegex.findAll(current).toList()
            var start = 0
            while (start < tokens.size) {
                var replaced = false
                for (count in minOf(3, tokens.size - start) downTo 1) {
                    val window = tokens.subList(start, start + count)
                    if (!isWhitespaceSeparated(current, window)) continue
                    if (window.any { it.value.lowercase(Locale.ROOT) in reservedTriggerWords }) continue
                    val raw = current.substring(window.first().range.first, window.last().range.last + 1)
                    val joined = window.joinToString("") { it.value }
                    val owner = exactOwner(exactJoined[joined.lowercase(Locale.ROOT)].orEmpty(), joined) ?: continue
                    val canonicalJoined = owner.term.spelling.replace(" ", "")
                    // Pass 0 owns the key but deliberately declines an already-correct
                    // canonical, allowing the ordinary alias passes to decide it.
                    if (joined == canonicalJoined) {
                        onCanonicalCompound()
                        break
                    }
                    current = current.replaceRange(
                        window.first().range.first..window.last().range.last,
                        markerFor(fitHeardCase(raw, owner.term.spelling, opensSentenceAt(current, window.first().range.first)), current),
                    )
                    tokens = tokenRegex.findAll(current).toList()
                    replaced = true
                    break
                }
                if (!replaced) start++
            }
            return current
        }

        private fun replaceMulti(
            text: String,
            markerFor: (String, String) -> String,
            opensSentenceAt: (String, Int) -> Boolean,
            fuzzy: Boolean,
        ): String {
            if (maxMultiSpan < 2) return text
            var current = text
            var tokens = tokenRegex.findAll(current).toList()
            var start = 0
            while (start < tokens.size) {
                var replaced = false
                for (count in minOf(maxMultiSpan, tokens.size - start) downTo 2) {
                    val window = tokens.subList(start, start + count)
                    if (!isWhitespaceSeparated(current, window)) continue
                    if (window.any { it.value.lowercase(Locale.ROOT) in reservedTriggerWords }) continue
                    val raw = window.joinToString(" ") { it.value }
                    val domain = splitDomainSuffix(window.last().value)
                    if (domain?.bare?.lowercase(Locale.ROOT) in reservedTriggerWords) continue
                    val peeled = domain?.let { split ->
                        window.dropLast(1).joinToString(" ", postfix = " ") { it.value } + split.bare
                    }
                    val outcome: FuzzyChoice = if (fuzzy) {
                        chooseFuzzyAcrossDomain(
                            raw,
                            peeled,
                            fuzzyMultiByCount[count].orEmpty(),
                            domainOnlyForRaw = domain != null,
                            multiWord = true,
                        )
                    } else {
                        val rawOwner = exactOwner(exactMulti[raw.lowercase(Locale.ROOT)].orEmpty(), raw)
                        val peeledOwner = peeled?.let { exactOwner(exactMulti[it.lowercase(Locale.ROOT)].orEmpty(), it) }
                        rawOwner?.let { FuzzyChoice.Candidate(ChosenSurface(ScoredSurface(it, 1.0), false)) }
                            ?: peeledOwner?.let { FuzzyChoice.Candidate(ChosenSurface(ScoredSurface(it, 1.0), true)) }
                            ?: FuzzyChoice.None
                    }
                    if (outcome is FuzzyChoice.None) continue
                    val replacement = when (outcome) {
                        is FuzzyChoice.AlreadyCorrect -> raw
                        is FuzzyChoice.Candidate -> place(
                            raw,
                            peeled,
                            outcome.value.scored.surface.term.spelling,
                            domain,
                            outcome.value.usedPeeled,
                            opensSentenceAt(current, window.first().range.first),
                        )
                        FuzzyChoice.None -> error("handled above")
                    }
                    current = current.replaceRange(
                        window.first().range.first..window.last().range.last,
                        markerFor(replacement, current),
                    )
                    tokens = tokenRegex.findAll(current).toList()
                    replaced = true
                    break
                }
                if (!replaced) start++
            }
            return current
        }

        private fun replaceSingleExact(
            text: String,
            markerFor: (String, String) -> String,
            opensSentenceAt: (String, Int) -> Boolean,
        ): String {
            var current = text
            tokenRegex.findAll(current).toList().asReversed().forEach { token ->
                val raw = token.value
                if (raw.lowercase(Locale.ROOT) in reservedTriggerWords) return@forEach
                val domain = splitDomainSuffix(raw)
                if (domain?.bare?.lowercase(Locale.ROOT) in reservedTriggerWords) return@forEach
                val rawOwner = exactOwner(exactSingle[raw.lowercase(Locale.ROOT)].orEmpty(), raw)
                val peeledOwner = domain?.let { exactOwner(exactSingle[it.bare.lowercase(Locale.ROOT)].orEmpty(), it.bare) }
                val owner = rawOwner ?: peeledOwner ?: return@forEach
                val replacement = place(
                    raw,
                    domain?.bare,
                    owner.term.spelling,
                    domain,
                    rawOwner == null,
                    opensSentenceAt(current, token.range.first),
                )
                current = current.replaceRange(token.range, markerFor(replacement, current))
            }
            return current
        }

        private fun replaceSingleFuzzy(
            text: String,
            markerFor: (String, String) -> String,
            opensSentenceAt: (String, Int) -> Boolean,
        ): String {
            var current = text
            tokenRegex.findAll(current).toList().asReversed().forEach { token ->
                val raw = token.value
                if (raw.length < 3) return@forEach
                if (raw.lowercase(Locale.ROOT) in reservedTriggerWords) return@forEach
                val domain = splitDomainSuffix(raw)
                if (domain?.bare?.lowercase(Locale.ROOT) in reservedTriggerWords) return@forEach
                val outcome = chooseSingleFuzzy(raw, domain?.bare, domain != null)
                if (outcome is FuzzyChoice.None) return@forEach
                val replacement = when (outcome) {
                    FuzzyChoice.AlreadyCorrect -> raw
                    is FuzzyChoice.Candidate -> place(
                        raw,
                        domain?.bare,
                        outcome.value.scored.surface.term.spelling,
                        domain,
                        outcome.value.usedPeeled,
                        opensSentenceAt(current, token.range.first),
                    )
                    FuzzyChoice.None -> error("handled above")
                }
                current = current.replaceRange(token.range, markerFor(replacement, current))
            }
            return current
        }

        private fun exactOwner(candidates: List<Surface>, raw: String): Surface? =
            candidates.firstOrNull()

        private fun chooseSingleFuzzy(raw: String, peeled: String?, domainOnlyForRaw: Boolean): FuzzyChoice {
            val rawOutcome = singleFuzzyAttempt(raw, domainOnlyForRaw)
            val peeledOutcome = peeled?.let { singleFuzzyAttempt(it, false) } ?: FuzzyOutcome.None
            return combineFuzzy(rawOutcome, peeledOutcome)
        }

        private fun singleFuzzyAttempt(raw: String, domainOnly: Boolean): FuzzyOutcome {
            if (raw.length < 3) return FuzzyOutcome.None
            var aliasAmbiguous = false
            when (val alias = bestFuzzy(raw, fuzzySingleAliases, domainOnly, multiWord = false)) {
                is FuzzyOutcome.Candidate -> return alias
                FuzzyOutcome.AlreadyCorrect -> return FuzzyOutcome.AlreadyCorrect
                FuzzyOutcome.Ambiguous -> aliasAmbiguous = true
                FuzzyOutcome.None -> Unit
            }
            return when (val canonical = bestFuzzy(raw, fuzzyCanonicals, domainOnly, multiWord = false)) {
                is FuzzyOutcome.Candidate -> canonical
                FuzzyOutcome.AlreadyCorrect -> FuzzyOutcome.AlreadyCorrect
                FuzzyOutcome.Ambiguous -> FuzzyOutcome.Ambiguous
                FuzzyOutcome.None -> if (aliasAmbiguous) FuzzyOutcome.Ambiguous else FuzzyOutcome.None
            }
        }

        private fun chooseFuzzyAcrossDomain(
            raw: String,
            peeled: String?,
            candidates: List<Surface>,
            domainOnlyForRaw: Boolean,
            multiWord: Boolean,
        ): FuzzyChoice {
            val rawOutcome = bestFuzzy(raw, candidates, domainOnlyForRaw, multiWord)
            val peeledOutcome = peeled?.let { bestFuzzy(it, candidates, false, multiWord) } ?: FuzzyOutcome.None
            return combineFuzzy(rawOutcome, peeledOutcome)
        }

        private fun combineFuzzy(first: FuzzyOutcome, second: FuzzyOutcome): FuzzyChoice = when {
            first is FuzzyOutcome.AlreadyCorrect || second is FuzzyOutcome.AlreadyCorrect -> FuzzyChoice.AlreadyCorrect
            first is FuzzyOutcome.Ambiguous || second is FuzzyOutcome.Ambiguous -> FuzzyChoice.None
            first is FuzzyOutcome.Candidate && second is FuzzyOutcome.Candidate -> {
                if (first.value.surface.term.spelling != second.value.surface.term.spelling &&
                    abs(first.value.score - second.value.score) < AMBIGUITY_MARGIN
                ) FuzzyChoice.None else if (first.value.score >= second.value.score) {
                    FuzzyChoice.Candidate(ChosenSurface(first.value, false))
                } else {
                    FuzzyChoice.Candidate(ChosenSurface(second.value, true))
                }
            }
            first is FuzzyOutcome.Candidate -> FuzzyChoice.Candidate(ChosenSurface(first.value, false))
            second is FuzzyOutcome.Candidate -> FuzzyChoice.Candidate(ChosenSurface(second.value, true))
            else -> FuzzyChoice.None
        }

        private fun bestFuzzy(
            raw: String,
            candidates: List<Surface>,
            domainOnly: Boolean,
            multiWord: Boolean,
        ): FuzzyOutcome {
            val normalized = raw.lowercase(Locale.ROOT)
            var best: ScoredSurface? = null
            var second: ScoredSurface? = null
            candidates.forEach { candidate ->
                if (domainOnly && !isDomainShaped(candidate.value)) return@forEach
                if (!multiWord) {
                    val shorter = minOf(normalized.length, candidate.key.length)
                    val longer = maxOf(normalized.length, candidate.key.length)
                    if (longer == 0 || shorter.toDouble() / longer < 0.5) return@forEach
                }
                val scored = ScoredSurface(candidate, score(normalized, candidate.key))
                val currentBest = best
                if (currentBest == null || scored.score > currentBest.score) {
                    if (currentBest != null && currentBest.surface.term.spelling != scored.surface.term.spelling) {
                        second = currentBest
                    }
                    best = scored
                } else if (scored.surface.term.spelling != currentBest.surface.term.spelling &&
                    (second == null || scored.score > second!!.score)
                ) {
                    second = scored
                }
            }
            val winner = best ?: return FuzzyOutcome.None
            if (winner.score <= 0.0) return FuzzyOutcome.None
            val base = if (multiWord) {
                MULTI_WORD_THRESHOLD + if (normalized.split(' ').any(stopwords::contains)) 0.05 else 0.0
            } else if (raw.length <= SHORT_TOKEN_MAX_LENGTH) {
                SHORT_TOKEN_THRESHOLD
            } else {
                DEFAULT_THRESHOLD
            }
            val threshold = winner.surface.term.minSimilarityOverride ?: if (multiWord) {
                base
            } else {
                base + largeVocabularyPenalty(candidates.size) - lengthAdjustment(winner.surface.term.spelling.length)
            }
            if (raw == winner.surface.term.spelling) return FuzzyOutcome.AlreadyCorrect
            if (winner.score < threshold) return FuzzyOutcome.None
            if (second != null && winner.score - second!!.score < AMBIGUITY_MARGIN) return FuzzyOutcome.Ambiguous
            return FuzzyOutcome.Candidate(winner)
        }

        /**
         * The entry's spelling in the heard word's case ([fitHeardCase]), judged against the words it replaces: the
         * heard text minus a peeled domain suffix ([heardBare]) when the match peeled one, which is then reattached.
         */
        private fun place(
            heard: String,
            heardBare: String?,
            canonical: String,
            split: DomainSplit?,
            usedPeeled: Boolean,
            sentenceStart: Boolean,
        ): String {
            if (!usedPeeled || split == null || heardBare == null) return fitHeardCase(heard, canonical, sentenceStart)
            val fitted = fitHeardCase(heardBare, canonical, sentenceStart)
            return if (isDomainShaped(canonical)) fitted else fitted + split.suffix
        }
    }

    fun compile(terms: List<CustomTerm>): Matcher = Matcher(terms)

    /** How alike a heard word and an entry word must be ([score]) to count as its correction. */
    private const val CORRECTION_RESEMBLANCE = 0.55

    /** The most words one heard word may split into, or join from, in [fitHeardCase]'s alignment. */
    private const val MAX_JOIN = 3

    /**
     * An entry written with its own capitals ("WisprEyes", "iPhone") is the spelling to use. An entry with no
     * capitals ("anand", as an import or sync may store a name) says only which letters, so the heard words keep
     * their capitals. A case-only match leaves the heard text as it was. Otherwise the heard words and the entry's
     * words (runs of letters, digits and marks) are lined up in order, the alignment that scores best, where an
     * entry word lines up with:
     * - a heard word with the same letters, which it copies as heard ("New York City" with entry "new york" gives
     *   "New York"; "Example.COM" with entry "www.example.com" gives "www.Example.COM");
     * - adjacent heard words whose letters join to it, or one heard word whose letters split into it and its
     *   neighbours ("Mary Jane" with entry "maryjane" gives "Maryjane"; "Sanfrancisco" with entry
     *   "san francisco" gives "San francisco");
     * - the heard word it corrects, closely alike or the only word between two lined-up words ("Irvind" with entry
     *   "arvind" gives "Arvind"; "Lake St Louis" with entry "lake saint louis" gives "Lake Saint Louis").
     * A corrected, joined or split word takes the heard word's capital first letter. An entry word left unaligned
     * stays as the entry writes it, and the entry's separators stay. When the match opens a sentence
     * ([sentenceStart]) and the heard text began with a capital, the result begins with one too.
     */
    internal fun fitHeardCase(heard: String, replacement: String, sentenceStart: Boolean = false): String {
        val wanted = replacement.codePoints().toArray()
        if (wanted.any(::isCapital)) return replacement
        val spoken = heard.codePoints().toArray()
        val heardWords = runs(spoken, spoken.indices, ::isWordPart)
        val entryWords = runs(wanted, wanted.indices, ::isWordPart)
        if (isCaseOnly(spoken, heardWords, wanted, entryWords)) return heard
        val heardTexts = heardWords.map { text(spoken, it) }
        val entryTexts = entryWords.map { text(wanted, it) }
        val alignment = align(heardTexts, entryTexts)

        val out = StringBuilder()
        var cursor = 0
        entryWords.forEachIndexed { entry, range ->
            out.append(String(wanted, cursor, range.first - cursor))
            when (val source = alignment[entry]) {
                is Aligned.Copy -> out.append(heardTexts[source.heard])
                is Aligned.Capital -> if (startsWithCapital(spoken, heardWords.subList(source.heard, source.heard + source.count))) {
                    val word = wanted.copyOfRange(range.first, range.last + 1)
                    val letter = word.indexOfFirst(Character::isLetter)
                    if (letter >= 0) word[letter] = Character.toTitleCase(word[letter])
                    out.append(String(word, 0, word.size))
                } else {
                    out.append(entryTexts[entry])
                }
                null -> out.append(entryTexts[entry])
            }
            cursor = range.last + 1
        }
        out.append(String(wanted, cursor, wanted.size - cursor))
        val fitted = out.toString()
        if (!sentenceStart || !startsWithCapital(spoken, heardWords)) return fitted
        // A capital the heard text opened a sentence with opens the sentence still, even on a word the entry adds.
        val letters = fitted.codePoints().toArray()
        val first = letters.indexOfFirst(Character::isLetter)
        if (first < 0 || isCapital(letters[first])) return fitted
        letters[first] = Character.toTitleCase(letters[first])
        return String(letters, 0, letters.size)
    }

    /** Titles whose full stop comes before a name and never ends a sentence ("Dr. Vinci"). */
    private val titles = setOf(
        "mr", "mrs", "ms", "dr", "prof", "sr", "jr", "fr", "rev", "gen", "col", "capt", "lt", "sgt",
    )

    /**
     * Whether a match after [before] opens a sentence: past any space, quotes and brackets, [before] is empty or
     * ends with a full stop, question mark or exclamation mark (also inside closing quotes, "Stop!" Vinci), but
     * not the full stop of a title or of a single-letter initial ("Dr. Vinci", "L. Vinci").
     */
    internal fun opensSentence(before: String): Boolean {
        val trimmed = before.trimEnd { it.isWhitespace() || it in "\"'“”‘’«»()[]{}¿¡" }
        if (trimmed.isEmpty()) return true
        if (trimmed.last() !in ".!?…") return false
        if (trimmed.last() != '.') return true
        val word = trimmed.dropLast(1).takeLastWhile { it.isLetter() }
        if (word.length == 1 && word[0].isUpperCase()) return false
        return word.lowercase(Locale.ROOT) !in titles
    }

    private sealed interface Aligned {
        /** The heard word has the entry word's letters: use it as heard. */
        data class Copy(val heard: Int) : Aligned
        /** The entry word stands for [count] heard words from [heard]: take their capital first letter, if any. */
        data class Capital(val heard: Int, val count: Int = 1) : Aligned
    }

    /**
     * The in-order alignment of heard words to entry words with the best total weight: a same-letters pair, join
     * or split weighs 3, a correction 1 plus its [score], a pair that is neither 0.5 (so a lone word between two
     * lined-up words still pairs), and an unaligned word 0. Returns each entry word's source, or null.
     */
    private fun align(heard: List<String>, entry: List<String>): Array<Aligned?> {
        val n = heard.size
        val m = entry.size
        val best = Array(n + 1) { DoubleArray(m + 1) }
        val move = Array(n + 1) { arrayOfNulls<IntArray>(m + 1) }
        fun pairWeight(i: Int, j: Int): Double = when {
            hasSameLetters(heard[i], entry[j]) -> 3.0
            else -> score(heard[i], entry[j]).let { if (it >= CORRECTION_RESEMBLANCE) 1.0 + it else 0.5 }
        }
        for (i in n downTo 0) for (j in m downTo 0) {
            if (i == n || j == m) continue
            // Moves are (heard words used, entry words used); (1, 0) and (0, 1) leave a word unaligned. On a tie the
            // first move considered wins, so a pair beats skipping, and the earlier heard word is the one paired.
            var bestWeight = Double.NEGATIVE_INFINITY
            var bestMove = intArrayOf(1, 0)
            fun consider(weight: Double, usedHeard: Int, usedEntry: Int) {
                val total = weight + best[i + usedHeard][j + usedEntry]
                if (total > bestWeight) { bestWeight = total; bestMove = intArrayOf(usedHeard, usedEntry) }
            }
            consider(pairWeight(i, j), 1, 1)
            for (k in 2..MAX_JOIN) {
                if (i + k <= n && hasSameLetters(heard.subList(i, i + k).joinToString(""), entry[j])) consider(3.0, k, 1)
                if (j + k <= m && hasSameLetters(heard[i], entry.subList(j, j + k).joinToString(""))) consider(3.0, 1, k)
            }
            consider(0.0, 0, 1)
            consider(0.0, 1, 0)
            best[i][j] = bestWeight
            move[i][j] = bestMove
        }
        val sources = arrayOfNulls<Aligned>(m)
        var i = 0
        var j = 0
        while (i < n && j < m) {
            val (usedHeard, usedEntry) = move[i][j]!!.let { it[0] to it[1] }
            when {
                usedHeard == 1 && usedEntry == 1 ->
                    sources[j] = if (hasSameLetters(heard[i], entry[j])) Aligned.Copy(i) else Aligned.Capital(i)
                usedHeard > 1 && usedEntry == 1 -> sources[j] = Aligned.Capital(i, usedHeard)
                usedHeard == 1 && usedEntry > 1 -> sources[j] = Aligned.Capital(i)
            }
            i += usedHeard
            j += usedEntry
        }
        return sources
    }

    private fun isCapital(codePoint: Int) = Character.isUpperCase(codePoint) || Character.isTitleCase(codePoint)

    private fun text(codePoints: IntArray, range: IntRange) = String(codePoints, range.first, range.last - range.first + 1)

    /** Whether the first letter across [words] is a capital. */
    private fun startsWithCapital(codePoints: IntArray, words: List<IntRange>): Boolean =
        words.asSequence().flatMap { it.asSequence() }.firstOrNull { Character.isLetter(codePoints[it]) }
            ?.let { isCapital(codePoints[it]) } == true

    /**
     * The same letters up to case: by the matcher's own fold ([String.lowercase], so a final "Σ" is "ς") or letter
     * by letter ("İ" is a capital "i"); distinct lowercase letters ("ı" and "i") are never a case difference.
     */
    private fun hasSameLetters(heard: String, entry: String): Boolean {
        if (heard.lowercase(Locale.ROOT) == entry) return true
        val spoken = heard.codePoints().toArray()
        val wanted = entry.codePoints().toArray()
        return spoken.size == wanted.size && spoken.indices.all { Character.toLowerCase(spoken[it]) == wanted[it] }
    }

    /** Case-only when the words pair up in order with identical separators and each has [hasSameLetters]. */
    private fun isCaseOnly(spoken: IntArray, heardWords: List<IntRange>, wanted: IntArray, entryWords: List<IntRange>): Boolean {
        if (String(spoken, 0, spoken.size).lowercase(Locale.ROOT) == String(wanted, 0, wanted.size)) return true
        if (heardWords.size != entryWords.size) return false
        fun gaps(codePoints: IntArray, words: List<IntRange>): List<String> {
            val bounds = listOf(-1) + words.flatMap { listOf(it.first, it.last) } + listOf(codePoints.size)
            return bounds.chunked(2).map { (end, next) -> String(codePoints, end + 1, next - end - 1) }
        }
        if (gaps(spoken, heardWords) != gaps(wanted, entryWords)) return false
        return heardWords.zip(entryWords).all { (heardWord, entryWord) -> hasSameLetters(text(spoken, heardWord), text(wanted, entryWord)) }
    }

    /** A letter, a digit or a mark that sits on one: what a word is made of here. */
    private fun isWordPart(codePoint: Int) = Character.isLetterOrDigit(codePoint) || when (Character.getType(codePoint)) {
        Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt() -> true
        else -> false
    }

    /** Index ranges, in code points within [span], of the runs whose code points all satisfy [inRun]. */
    private fun runs(codePoints: IntArray, span: IntRange, inRun: (Int) -> Boolean): List<IntRange> {
        val found = mutableListOf<IntRange>()
        var start = -1
        span.forEach { index ->
            val inside = inRun(codePoints[index])
            if (inside && start < 0) start = index
            if (!inside && start >= 0) { found += start until index; start = -1 }
        }
        if (start >= 0) found += start..span.last
        return found
    }

    fun restore(text: String, terms: List<CustomTerm>): String = compile(terms).restore(text)

    fun score(candidate: String, target: String): Double {
        val left = candidate.lowercase(Locale.ROOT)
        val right = target.lowercase(Locale.ROOT)
        return levenshteinSimilarity(left, right) * 0.40 +
            bigramDice(left, right) * 0.40 +
            soundexScore(left, right) * 0.20
    }

    private fun isWhitespaceSeparated(text: String, matches: List<MatchResult>): Boolean =
        matches.zipWithNext().all { (left, right) ->
            text.substring(left.range.last + 1, right.range.first).all(Char::isWhitespace)
        }

    private fun largeVocabularyPenalty(poolSize: Int): Double {
        if (poolSize <= 100) return 0.0
        return minOf(0.06, ((poolSize - 100) / 500) * 0.02)
    }

    private fun lengthAdjustment(candidateLength: Int): Double =
        minOf(0.04, 0.005 * maxOf(0, candidateLength - 8))

    internal fun levenshteinSimilarity(left: String, right: String): Double {
        if (left.isEmpty()) return if (right.isEmpty()) 1.0 else 0.0
        var previous = IntArray(right.length + 1) { it }
        left.forEachIndexed { leftIndex, leftCharacter ->
            val current = IntArray(right.length + 1)
            current[0] = leftIndex + 1
            right.forEachIndexed { rightIndex, rightCharacter ->
                current[rightIndex + 1] = if (leftCharacter == rightCharacter) {
                    previous[rightIndex]
                } else {
                    1 + minOf(previous[rightIndex], previous[rightIndex + 1], current[rightIndex])
                }
            }
            previous = current
        }
        return 1.0 - previous[right.length].toDouble() / maxOf(left.length, right.length)
    }

    private fun bigramDice(left: String, right: String): Double {
        fun bigrams(value: String): Set<String> =
            if (value.length < 2) emptySet() else (0 until value.lastIndex).mapTo(mutableSetOf()) { value.substring(it, it + 2) }
        val first = bigrams(left)
        val second = bigrams(right)
        if (first.isEmpty() && second.isEmpty()) return if (left == right) 1.0 else 0.0
        return 2.0 * first.intersect(second).size / (first.size + second.size)
    }

    private fun soundexScore(left: String, right: String): Double = if (soundex(left) == soundex(right)) 1.0 else 0.0

    internal fun soundex(value: String): String {
        val lower = value.lowercase(Locale.ROOT)
        val first = lower.firstOrNull() ?: return "0000"
        fun digit(character: Char): Char? = when (character) {
            in "bfpv" -> '1'
            in "cgjkqsxz" -> '2'
            in "dt" -> '3'
            in "eiouyhw" -> '0'
            'l' -> '4'
            in "mn" -> '5'
            'r' -> '6'
            else -> null
        }
        val result = StringBuilder().append(first.uppercaseChar())
        var last = digit(first) ?: '0'
        lower.drop(1).forEach { character ->
            val current = digit(character) ?: return@forEach
            if (current != '0' && current != last && result.length < 4) result.append(current)
            last = current
        }
        while (result.length < 4) result.append('0')
        return result.toString()
    }

    private fun splitDomainSuffix(value: String): DomainSplit? {
        val dot = value.indexOf('.')
        if (dot <= 0 || dot == value.lastIndex) return null
        val tail = value.substring(dot + 1)
        val labels = tail.split('.')
        if (labels.any(String::isEmpty)) return null
        val last = labels.last()
        val plausible = last.all(Char::isLetter) ||
            (last.lowercase(Locale.ROOT).startsWith("xn--") && last.drop(4).isNotEmpty() && last.drop(4).all { it.isLetterOrDigit() || it == '-' })
        if (!plausible || labels.any { label -> label.any { !it.isLetterOrDigit() && it != '-' } }) return null
        return DomainSplit(value.substring(0, dot), value.substring(dot))
    }

    private fun isDomainShaped(value: String): Boolean {
        val split = splitDomainSuffix(value) ?: return false
        val last = split.suffix.substringAfterLast('.').lowercase(Locale.ROOT)
        return last.startsWith("xn--") || last.any { it.code > 127 } || last in knownDomainSuffixes
    }
}
