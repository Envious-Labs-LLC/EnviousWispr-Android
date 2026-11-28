package com.envi.wispr.vocabulary

import java.text.Normalizer
import java.util.Locale

internal fun normalizedLearnedForm(value: String): String =
    Normalizer.normalize(value.trim(), Normalizer.Form.NFC).lowercase(Locale.ROOT)

internal fun learnedExactForms(terms: List<CustomTerm>): Set<String> =
    terms.flatMap { listOf(it.spelling) + it.aliases }.mapTo(mutableSetOf(), ::normalizedLearnedForm)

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
            if (result != null || matches.hasNext() || normalizedLearnedForm(heard) in exactManualForms ||
                normalizedLearnedForm(spelling) in exactManualForms
            ) return null
            result = LearnedUse(revision, spelling, prepared.replaceRange(match.range, spelling))
        }
        return result?.takeUnless { manualMatcher.hasClaim(prepared) }
    }
}

internal data class LearnedUse(val revision: Long, val spelling: String, val text: String)
