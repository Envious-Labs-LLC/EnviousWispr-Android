package com.envi.wispr.cleanup

/**
 * Single immutable owner mapping registered non-English base language codes to their ordered
 * deterministic language passes (#1677), ported from macOS `InverseTextNormalizer+Language.swift`.
 *
 * Each pass runs against a fresh [LanguageTextSnapshot] of the previous stage's output; an
 * unavailable pass or refused edit set leaves the previous stage's output intact.
 */
internal object LanguagePassCatalog {
    internal data class Passes(
        val numberStyle: LanguageNumberStylePass?,
    )

    private val byLanguage: Map<String, Passes> = buildMap {
        val numberStyle = runCatching { LanguageNumberStylePass(LanguageNumberStyleRules.german()) }.getOrNull()
        if (numberStyle != null) {
            put("de", Passes(numberStyle = numberStyle))
        }
    }

    fun passes(baseCode: String): Passes? = byLanguage[baseCode]

    fun apply(text: String, baseCode: String): String {
        val passes = passes(baseCode) ?: return text
        var output = text
        passes.numberStyle?.let { pass ->
            val snapshot = LanguageTextSnapshot(output)
            val outcome = LanguageTextEditor.apply(pass.propose(snapshot), snapshot)
            if (outcome is LanguageEditOutcome.Applied) output = outcome.text
        }
        return output
    }
}
