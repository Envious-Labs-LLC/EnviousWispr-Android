package com.envi.wispr.cleanup

/**
 * Single immutable owner mapping registered non-English base language codes to their ordered
 * deterministic language passes (#1677), ported from macOS `InverseTextNormalizer+Language.swift`.
 *
 * Each pass runs against a fresh [LanguageTextSnapshot] of the previous stage's output in exact
 * macOS order: `numberStyle` -> `phone` -> `clock` -> `hourFirstClock`. An unavailable pass or
 * refused edit set leaves the previous stage's output intact.
 */
internal object LanguagePassCatalog {
    internal data class Passes(
        val numberStyle: LanguageNumberStylePass?,
        val phone: LanguagePhonePrefixPass?,
        val clock: LanguageClockIdiomPass?,
        val hourFirstClock: LanguageHourFirstClockPass?,
    )

    private val byLanguage: Map<String, Passes> = buildMap {
        val germanGrammar = runCatching { LanguageNumberGrammar.german() }.getOrNull()
        if (germanGrammar != null) {
            put(
                "de",
                Passes(
                    numberStyle = runCatching { LanguageNumberStylePass(LanguageNumberStyleRules.german()) }.getOrNull(),
                    phone = runCatching { LanguagePhonePrefixRules.german() }.getOrNull()
                        ?.let { LanguagePhonePrefixPass(germanGrammar, it) },
                    clock = runCatching { LanguageClockIdiomRules.forLanguage("de") }.getOrNull()
                        ?.let { LanguageClockIdiomPass(germanGrammar, it) },
                    hourFirstClock = null,
                ),
            )
        }
        val otherCodes = (
            LanguagePhoneData.signedOnlyTriggers.keys +
                LanguageClockData.HourFirstClocks.languages.keys +
                LanguageClockIdiomRules.languages
            ) - "de"
        for (code in otherCodes) {
            val grammar = runCatching { LanguageNumberGrammar.forLanguage(code) }.getOrNull()
            val phone = runCatching { LanguagePhonePrefixRules.signedOnly(code) }.getOrNull()
                ?.let { LanguagePhonePrefixPass(grammar, it) }
            val clock = if (grammar != null) {
                runCatching { LanguageClockIdiomRules.forLanguage(code) }.getOrNull()
                    ?.let { LanguageClockIdiomPass(grammar, it) }
            } else {
                null
            }
            val hourFirstClock = LanguageHourFirstClockRules.forLanguage(code)
                ?.let { LanguageHourFirstClockPass(it) }
            if (phone != null || clock != null || hourFirstClock != null) {
                put(code, Passes(numberStyle = null, phone = phone, clock = clock, hourFirstClock = hourFirstClock))
            }
        }
    }

    fun passes(baseCode: String): Passes? = byLanguage[baseCode]

    fun apply(text: String, baseCode: String, homeRegion: String? = null): String {
        val passes = passes(baseCode) ?: return text
        var output = text
        passes.numberStyle?.let { pass ->
            val snapshot = LanguageTextSnapshot(output)
            val outcome = LanguageTextEditor.apply(pass.propose(snapshot), snapshot)
            if (outcome is LanguageEditOutcome.Applied) output = outcome.text
        }
        passes.phone?.let { pass ->
            val snapshot = LanguageTextSnapshot(output)
            val proposed = pass.propose(snapshot, homeRegion = homeRegion)
            if (proposed is LanguagePhonePrefixPass.Outcome.Ran) {
                val outcome = LanguageTextEditor.apply(proposed.run.edits, snapshot)
                if (outcome is LanguageEditOutcome.Applied) output = outcome.text
            }
        }
        passes.clock?.let { pass ->
            val snapshot = LanguageTextSnapshot(output)
            val proposed = pass.propose(snapshot)
            if (proposed is LanguageClockIdiomPass.Outcome.Ran) {
                val outcome = LanguageTextEditor.apply(proposed.run.edits, snapshot)
                if (outcome is LanguageEditOutcome.Applied) output = outcome.text
            }
        }
        passes.hourFirstClock?.let { pass ->
            val snapshot = LanguageTextSnapshot(output)
            val outcome = LanguageTextEditor.apply(pass.propose(snapshot), snapshot)
            if (outcome is LanguageEditOutcome.Applied) output = outcome.text
        }
        return output
    }
}
