package com.envi.wispr.vocabulary

import java.text.Normalizer
import java.util.Locale

internal fun normalizedLearnedForm(value: String): String =
    Normalizer.normalize(value.trim(), Normalizer.Form.NFC).lowercase(Locale.ROOT)

internal fun learnedExactForms(terms: List<CustomTerm>): Set<String> =
    terms.flatMap { listOf(it.spelling) + it.aliases }.mapTo(mutableSetOf(), ::normalizedLearnedForm)

/** DictionaryEngineService's word limit for a learned-use check. */
internal const val LEARNED_CHECKER_MAX_WORD = 96

/**
 * #594 (the macOS precedent, founder 2026-09-21: a fix to a word already in My Words is learned at once). The one
 * invariant between a learned pair and My Words: the pair's replacement is text My Words leaves exactly as it is.
 * A word's own spelling qualifies, so the pair works like a checker-only alias of that word; an alias, a spelling
 * another word's alias wins over, or a phrase My Words rewrites never does. It is held at save
 * ([learnedSaveRefusal]), after every vocabulary write ([learnedPairsBrokenBy]) and at use
 * ([LearnedUseInventory.propose]).
 */
internal fun StructuredTermRestorer.Matcher.keeps(text: String): Boolean = restore(text) == text

/**
 * The spelling a judged fix is saved as. As on macOS (CustomWordSaveHelper.proposalTarget), a fix whose corrected
 * text is a word's own spelling, ignoring case, is saved as that spelling; any other text is saved as typed and
 * meets the ordinary refusals.
 */
internal fun learnedReplacementSpelling(corrected: String, terms: List<CustomTerm>): String {
    val form = normalizedLearnedForm(corrected)
    return terms.firstOrNull { normalizedLearnedForm(it.spelling) == form }?.spelling ?: corrected
}

/**
 * Why a judged fix may not be saved, or null when it may. The heard side never may be a spelling My Words owns
 * or claims: that word stays with My Words. The replacement may be a word's own spelling that My Words keeps as it
 * is; any other text My Words owns, claims or rewrites (an alias, a fuzzy near-miss) is refused, as before #594.
 */
internal fun learnedSaveRefusal(original: String, corrected: String, terms: List<CustomTerm>): String? {
    val exact = learnedExactForms(terms)
    if (normalizedLearnedForm(original) in exact) return "heard_form_in_vocabulary"
    val matcher = StructuredTermRestorer.compile(terms)
    if (matcher.hasClaim(original)) return "heard_claimed_by_vocabulary_term"
    val correctedForm = normalizedLearnedForm(corrected)
    val isSpelling = terms.any { it.spelling == corrected }
    if (isSpelling) {
        if (!matcher.keeps(corrected)) return "replacement_rewritten_by_vocabulary"
    } else if (correctedForm in exact || matcher.hasClaim(corrected)) {
        return "claimed_by_vocabulary_term"
    }
    // #594 review r2 #4: the learned-use checkers refuse a word longer than this, so such a pair could never apply.
    if (corrected.length > LEARNED_CHECKER_MAX_WORD) return "replacement_too_long_for_checker"
    return null
}

/**
 * The revisions of active pairs to forget, freeing their heard spelling: those that break the invariant under
 * [matcher], and those whose replacement is exactly one of [removedSpellings], so a deleted or renamed word takes
 * its learned fixes with it like the macOS learned alias.
 */
internal fun learnedPairsBrokenBy(
    matcher: StructuredTermRestorer.Matcher,
    pairs: List<LearnedDictionaryPair>,
    removedSpellings: Set<String> = emptySet(),
): List<String> = pairs.filter { pair ->
    val spelling = pair.replacement ?: return@filter false
    pair.heard != null && (spelling in removedSpellings || !matcher.keeps(spelling))
}.map { it.revision }

/**
 * #594 review r6 #1, r7 #1: the spellings a write took away from the user's own entries, matched by entry id and
 * compared exactly. A learned pair only ever targets a word's own spelling, so an alias (or an equivalent form on
 * another entry) coming or going never touches it.
 */
internal fun learnedSpellingsRemovedFromEntries(before: List<CustomTermRecord>, after: List<CustomTermRecord>): Set<String> {
    val now = after.associateBy(CustomTermRecord::id)
    return before.mapNotNullTo(mutableSetOf()) { entry ->
        entry.term.spelling.takeUnless { now[entry.id]?.term?.spelling == it }
    }
}

internal data class LearnedUseInventory(
    val revision: Long,
    val pairs: List<LearnedDictionaryPair>,
    val manualMatcher: StructuredTermRestorer.Matcher,
    val exactManualForms: Set<String> = emptySet(),
) {
    fun propose(prepared: String): LearnedUse? {
        if (prepared.isBlank() || prepared.length > 400 || prepared.any { it.isISOControl() } || "<|" in prepared) return null
        var result: LearnedUse? = null
        for (pair in pairs) {
            val heard = pair.heard ?: continue
            val spelling = pair.replacement ?: continue
            val matches = Regex(
                "(?<![\\p{L}\\p{M}\\p{N}_@'/.-])${Regex.escape(heard)}(?![\\p{L}\\p{M}\\p{N}_@'/-]|\\.[\\p{L}\\p{N}])",
                RegexOption.IGNORE_CASE,
            ).findAll(prepared).iterator()
            if (!matches.hasNext()) continue
            val match = matches.next()
            if (result != null || matches.hasNext() || normalizedLearnedForm(heard) in exactManualForms) return null
            // #594 review r4 #3, r6 #2: a pair an older build saved is held to the invariant at its first use, and only
            // the one pair whose heard spelling this take contains pays for the check.
            if (!manualMatcher.keeps(spelling)) return null
            result = LearnedUse(revision, spelling, prepared.replaceRange(match.range, spelling))
        }
        // #594: My Words must leave the learned text exactly as it is, in its sentence, as it already left the prepared text.
        return result?.takeUnless { manualMatcher.hasClaim(prepared) || !manualMatcher.keeps(it.text) }
    }
}

internal data class LearnedUse(val revision: Long, val spelling: String, val text: String)
