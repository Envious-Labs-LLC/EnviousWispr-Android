package com.envi.wispr.cleanup

import com.envi.wispr.vocabulary.StructuredTermRestorer
import java.util.Locale

/** Explicit trigger first, then canonical/synonym lookup, then guarded phonetic lookup. */
internal object SpokenEmojiFormatter {
    private val trigger = cleaningRegex("\\b(?:emoji|emoticon)\\b", RegexOption.IGNORE_CASE)
    private val token = cleaningRegex("[\\p{L}\\p{N}'-]+")
    private val discussion = setOf("category", "categories", "feature", "features", "name", "names", "symbol", "symbols", "word", "words", "button", "buttons", "glyph", "glyphs", "icon", "icons", "character", "characters", "version", "format", "library", "set", "picker", "keyboard", "meaning", "description", "usage", "shortcode", "unicode", "code")
    private data class Surface(val text: String, val entry: CleanupResources.Emoji)
    private data class Dictionary(val canonical: Map<String, Surface>, val synonyms: Map<String, Surface>, val phonetic: Map<String, List<Surface>>, val longest: Int)
    private val dictionary: Dictionary? by lazy {
        CleanupResources.emoji?.let { rows ->
            val canon = rows.map { Surface(normalize(it.phrase), it) }
            val synonyms = rows.flatMap { entry -> entry.synonyms.map { Surface(normalize(it), entry) } }
            val all = canon + synonyms
            val phoneticSurfaces = rows.flatMap { row -> (listOf(row.phrase) + row.synonyms).flatMap { surface -> listOf(surface.lowercase(Locale.ROOT)) + surface.lowercase(Locale.ROOT).split(' ') }.map { Surface(it, row) } }
            Dictionary(canon.associateBy { it.text }, synonyms.associateBy { it.text }, phoneticSurfaces.groupBy { StructuredTermRestorer.soundex(it.text.filter(Char::isLetter)) }, all.maxOf { it.text.split(' ').size })
        }
    }
    private fun normalize(text: String) = text.lowercase(Locale.ROOT).replace(cleaningRegex("[\\s,.!?—–-]+"), " ").trim()
    fun format(text: String): String {
        if (!trigger.containsMatchIn(text)) return text
        val data = dictionary ?: return text
        val out = StringBuilder(); var cursor = 0
        val tokens = token.findAll(text).toList(); var tokenCursor = 0
        for (match in trigger.findAll(text)) {
            if (match.range.first < cursor) continue
            val following = text.substring(match.range.last + 1).dropWhile(Char::isWhitespace)
            val noun = token.find(following)?.takeIf { it.range.first == 0 }?.value?.lowercase(Locale.ROOT)
            if (noun in discussion) continue
            while (tokenCursor < tokens.size && tokens[tokenCursor].range.last < match.range.first) tokenCursor++
            val lookStart = 0
            val preceding = tokens.subList(maxOf(0, tokenCursor - data.longest), tokenCursor).filter { it.range.first >= cursor }
            var chosen: Surface? = null; var chosenStart = match.range.first
            // Canonical owns overlaps before synonyms, matching the reference's two exact tiers.
            for (pool in listOf(data.canonical, data.synonyms)) {
                for (size in minOf(data.longest, preceding.size) downTo 1) {
                    val span = preceding.takeLast(size)
                    val start = lookStart + span.first().range.first
                    val raw = text.substring(start, match.range.first).trimEnd()
                    val normalized = normalize(raw)
                    val exact = pool[normalized] ?: continue
                    if (crossesSentenceOrLine(text, span.first().range.first, span.last().range.last + 1, match.range.first, exact.entry)) continue
                    if (normalized in ambiguousExactWords && isAmbiguousProseExact(text, normalized, tokens, tokenCursor, size, cursor, span.first().range.first, match.range.last + 1)) continue
                    chosen = exact; chosenStart = start; break
                }
                if (chosen != null) break
            }
            if (chosen == null) {
                val tail = tailWithinSentence(text, preceding.filter { it.range.first >= maxOf(cursor, match.range.first - 80) }.takeLast(4), match.range.first)
                for (size in tail.size downTo 1) {
                    val span = tail.takeLast(size)
                    val phrase = span.joinToString(" ") { it.value.lowercase(Locale.ROOT) }
                    val candidates = data.phonetic[StructuredTermRestorer.soundex(phrase.filter(Char::isLetter))].orEmpty()
                    val byGlyph = if (isBlockedPhoneticQuery(phrase)) {
                        emptyList()
                    } else {
                        candidates.filter(::isSafePhoneticSurface).groupBy { it.entry.phrase }.map { (_, forms) ->
                            forms.maxBy { StructuredTermRestorer.levenshteinSimilarity(phrase, it.text) }
                        }.map { it to StructuredTermRestorer.levenshteinSimilarity(phrase, it.text) }.sortedByDescending { it.second }
                    }
                    val best = byGlyph.firstOrNull() ?: continue
                    val second = byGlyph.getOrNull(1)?.second ?: 0.0
                    val distance = levenshteinDistance(phrase, best.first.text)
                    val maxDistance = if (phrase.length <= 4) 1 else 2
                    if (best.second - second < 0.05 || distance > maxDistance) continue
                    chosen = best.first; chosenStart = lookStart + span.first().range.first; break
                }
            }
            val selected = chosen ?: continue
            out.append(text, cursor, chosenStart)
            val before = out.lastOrNull()
            if (before != null && !before.isWhitespace() && before !in "([{\"“‘") out.append(' ')
            out.append(selected.entry.glyph)
            val next = text.getOrNull(match.range.last + 1)
            if (next != null && !next.isWhitespace() && next !in ".!? ,;:)]}\"”’—–") out.append(' ')
            cursor = match.range.last + 1
        }
        if (cursor == 0) return text
        return out.append(text, cursor, text.length).toString()
    }

    // Ordinary prose words that must never trigger Tier-C phonetic lookup or pollute split-word indexing.
    private val phoneticStopwords = setOf(
        "my", "our", "your", "their", "his", "her", "its", "the", "a", "an", "this", "that", "these", "those",
        "some", "any", "no", "not", "all", "both", "each", "every", "one", "two", "three", "four", "five", "six",
        "seven", "eight", "nine", "ten", "first", "second", "third", "other", "another", "same", "next", "last",
        "good", "bad", "best", "better", "worst", "cute", "nice", "great", "cool", "big", "small", "tiny", "short",
        "long", "new", "old", "empty", "full", "single", "double", "custom", "exact", "real", "add", "drop", "pick",
        "picking", "send", "use", "put", "delete", "remove", "i", "you", "we", "they", "he", "she", "it", "me", "us",
        "them", "him", "who", "what", "which", "whose", "whom", "where", "when", "why", "how", "is", "are", "was",
        "were", "be", "been", "being", "am", "do", "does", "did", "have", "has", "had", "can", "could", "will",
        "would", "shall", "should", "may", "might", "must", "and", "or", "but", "nor", "yet", "so", "for", "of",
        "in", "on", "at", "to", "from", "by", "with", "about", "as", "into", "like", "through", "after", "over",
        "between", "out", "against", "during", "without", "before", "under", "around", "among", "here", "there",
        "now", "then", "just", "only", "also", "still", "even", "such", "very", "too", "more", "most", "much",
        "many", "few", "several", "own", "took", "play", "played", "saved", "want", "call", "move", "come", "tried",
        "form", "line", "text", "test", "home", "today", "keep", "show", "work", "open", "need", "find", "know",
        "look", "help", "turn", "make", "take", "give", "say", "said", "tell", "told", "ask", "asked", "leave",
        "left", "right", "kind", "part", "type", "copy", "edit", "view", "file", "list", "page", "menu", "time",
        "year", "week",
    )
    private val leadingProseStopwords = setOf(
        "a", "an", "the", "this", "that", "my", "your", "our", "their", "his", "her", "its", "some", "any", "no",
        "and", "or", "to", "of", "in", "on", "for", "with", "is", "are", "was", "were",
    )
    private val ambiguousExactWords = setOf("no", "pick", "cool")
    private val noPrecedingProse = setOf(
        "have", "has", "had", "got", "get", "see", "seen", "saw", "want", "wanted", "need", "needed", "use",
        "used", "send", "sent", "add", "added", "with", "without", "is", "are", "was", "were", "there", "find",
        "found", "keep", "kept", "that's", "there's", "here's", "it's", "isn't", "aren't", "wasn't", "weren't",
        "don't", "doesn't", "didn't", "can't", "won't", "say", "said", "make", "made", "give", "gave", "leave",
        "left", "or",
    )
    private val noFollowingProse = setOf(
        "please", "thanks", "support", "needed", "required", "allowed", "available", "here", "there", "left",
        "found", "yet", "anymore", "either", "at", "in", "on", "for", "with", "from", "to", "is", "are", "was", "were",
    )
    private val pickPrecedingProse = setOf(
        "to", "can", "could", "will", "would", "should", "may", "might", "must", "please", "just", "go", "let",
        "lets", "let's", "help", "i", "you", "we", "they",
    )
    private val pickFollowingProse = setOf(
        "from", "out", "up", "one", "any", "some", "another", "the", "a", "an", "my", "your", "our", "their",
        "for", "in", "on", "to", "with", "at", "by", "here", "there", "instead", "later",
    )
    private val coolPrecedingProse = setOf("a", "an", "the", "this", "that", "some", "any", "very", "really", "so", "pretty", "super")

    private fun isSafePhoneticSurface(surface: Surface): Boolean {
        val full = surface.text == surface.entry.phrase.lowercase(Locale.ROOT) ||
            surface.entry.synonyms.any { it.lowercase(Locale.ROOT) == surface.text }
        return surface.text !in phoneticStopwords && if (full) surface.text.length >= 3 else surface.text.length >= 4
    }

    private fun isBlockedPhoneticQuery(phrase: String): Boolean {
        if (phrase.length < 3 || !phrase.any(Char::isLetter)) return true
        val words = phrase.split(' ')
        if (words.size == 1) return words[0] in phoneticStopwords
        return words.first() in leadingProseStopwords || words.all { it in phoneticStopwords }
    }

    private fun tailWithinSentence(text: String, tail: List<MatchResult>, triggerStart: Int): List<MatchResult> {
        val lastBoundary = text.substring(0, triggerStart).lastIndexOfAny(charArrayOf('.', '!', '?', '\u2026', '\n', '\r'))
        return if (lastBoundary < 0) tail else tail.filter { it.range.first > lastBoundary }
    }

    private fun crossesSentenceOrLine(text: String, spanStart: Int, spanEnd: Int, triggerStart: Int, entry: CleanupResources.Emoji?): Boolean {
        if (text.substring(spanEnd, triggerStart).any { it in ".!?…\n\r" }) return true
        val interior = text.substring(spanStart, spanEnd)
        if (interior.any { it in "?…\n\r" }) return true
        if (interior.any { it in ".!" }) {
            val hasPunct = entry != null && (listOf(entry.phrase) + entry.synonyms).any { s -> s.any { it in ".!" } }
            if (!hasPunct) return true
        }
        return false
    }

    private fun isAmbiguousProseExact(
        text: String,
        normalized: String,
        tokens: List<MatchResult>,
        tokenCursor: Int,
        size: Int,
        cursor: Int,
        spanStart: Int,
        triggerEnd: Int,
    ): Boolean {
        val prevTokenObj = tokens.getOrNull(tokenCursor - size - 1)?.takeIf { it.range.first >= cursor }
        val prevToken = prevTokenObj?.takeIf {
            !text.substring(it.range.last + 1, spanStart).any { ch -> ch in ".!?…\n\r" }
        }?.value?.lowercase(Locale.ROOT)
        val afterTrigger = text.substring(triggerEnd)
        val gapToNextWord = afterTrigger.takeWhile { it.isWhitespace() || it in ",;:" }
        val nextWord = if (gapToNextWord.any { it == '\n' || it == '\r' }) {
            null
        } else {
            token.find(afterTrigger.substring(gapToNextWord.length))?.takeIf { it.range.first == 0 }?.value?.lowercase(Locale.ROOT)
        }
        return when (normalized) {
            "no" -> prevToken in noPrecedingProse || nextWord in noFollowingProse
            "pick" -> prevToken in pickPrecedingProse || nextWord in pickFollowingProse
            "cool" -> prevToken in coolPrecedingProse
            else -> false
        }
    }

    private fun levenshteinDistance(left: String, right: String): Int {
        if (left == right) return 0
        if (left.isEmpty()) return right.length
        if (right.isEmpty()) return left.length
        var previous = IntArray(right.length + 1) { it }
        for (i in left.indices) {
            val current = IntArray(right.length + 1)
            current[0] = i + 1
            val leftChar = left[i]
            for (j in right.indices) {
                current[j + 1] = if (leftChar == right[j]) {
                    previous[j]
                } else {
                    1 + minOf(previous[j], previous[j + 1], current[j])
                }
            }
            previous = current
        }
        return previous[right.length]
    }
}
