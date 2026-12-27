package com.envi.wispr.cleanup

import java.text.Normalizer
import java.util.Locale

/**
 * Immutable per-language number grammar built from [LanguageNumberData] (#1677),
 * ported from macOS `LanguageNumberGrammar.swift`.
 */
internal data class LanguageNumberGrammar(
    val limits: Limits,
    val standalone: Map<String, Int>,
    val nonStandalone: Set<String>,
    val compoundUnits: Map<String, Int>,
    val connector: String,
    val tens: Map<String, Int>,
    val ordinalForms: Map<String, OrdinalForm>,
) {
    internal data class Limits(
        val cardinalMax: Int,
        val ordinalRange: IntRange,
        val clockHourRange: IntRange,
        val candidateUtf16Max: Int,
        val candidateTokenMax: Int,
    ) {
        companion object {
            val SUPPORTED = Limits(
                cardinalMax = 99,
                ordinalRange = 1..31,
                clockHourRange = 1..12,
                candidateUtf16Max = 128,
                candidateTokenMax = 8,
            )
        }
    }

    internal data class OrdinalForm(val value: Int, val joints: List<Int>)

    companion object {
        fun fold(text: String): String =
            Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFC)

        fun forLanguage(code: String): LanguageNumberGrammar? = when (code) {
            "de" -> german()
            "nl" -> dutch()
            else -> null
        }

        fun dutch(): LanguageNumberGrammar {
            val data = LanguageNumberData.DutchNumbers
            val standalone = buildMap {
                for (w in data.standalone) {
                    val key = fold(w.spoken)
                    check(key.isNotEmpty() && key !in this && w.value in 0..99) { "Dutch standalone ${w.spoken}" }
                    put(key, w.value)
                }
            }
            val tens = buildMap {
                for (w in data.tens) {
                    val key = fold(w.spoken)
                    check(w.value in 20..90 && w.value % 10 == 0 && key !in this && standalone[key] == w.value) {
                        "Dutch tens ${w.spoken}"
                    }
                    put(key, w.value)
                }
            }
            val prefixes = buildMap {
                for (w in data.compoundPrefixes) {
                    val key = fold(w.spoken)
                    check(w.value in 1..9 && key !in this && key.isNotEmpty()) { "Dutch prefix ${w.spoken}" }
                    put(key, w.value)
                }
            }
            val articles = data.articleForms.map(::fold).toSet()
            check(articles.all { it in standalone }) { "Dutch article form missing from standalone" }
            check(standalone.values.toSet() == ((0..19).toSet() + tens.values.toSet())) { "Dutch standalone incomplete" }
            check(tens.values.toSet() == (20..90 step 10).toSet() && prefixes.values.toSet() == (1..9).toSet()) {
                "Dutch tens/prefixes incomplete"
            }
            return LanguageNumberGrammar(
                limits = Limits.SUPPORTED,
                standalone = standalone,
                nonStandalone = articles,
                compoundUnits = prefixes,
                connector = "",
                tens = tens,
                ordinalForms = emptyMap(),
            )
        }

        fun german(): LanguageNumberGrammar {
            val data = LanguageNumberData.GermanNumbers
            val standalone = buildMap {
                for (w in data.standalone) {
                    val key = fold(w.spoken)
                    check(key.isNotEmpty() && key !in this && w.value in 0..99) { "German standalone ${w.spoken}" }
                    put(key, w.value)
                }
            }
            val tens = buildMap {
                for (w in data.tens) {
                    val key = fold(w.spoken)
                    check(w.value in 20..90 && w.value % 10 == 0 && key !in this && standalone[key] == w.value) {
                        "German tens ${w.spoken}"
                    }
                    put(key, w.value)
                }
            }
            val compoundUnits = buildMap {
                for (w in data.compoundUnits) {
                    val key = fold(w.spoken)
                    check(w.value in 1..9 && key !in this && key.isNotEmpty()) { "German compound unit ${w.spoken}" }
                    put(key, w.value)
                }
            }
            val nonStandalone = data.nonStandaloneArticles.map(::fold).toSet()
            val joint = fold(data.CONNECTOR)
            check(standalone.values.toSet().containsAll((0..19).toSet())) { "German standalone 0..19 missing" }
            check(tens.size == 8 && compoundUnits.size == 9 && joint.isNotEmpty()) { "German lexicon incomplete" }

            val standaloneByValue = standalone.entries.associate { (k, v) -> v to k }
            val tensByValue = tens.entries.associate { (k, v) -> v to k }
            val unitByValue = compoundUnits.entries.associate { (k, v) -> v to k }
            val irregular = data.ordinalAtoms.associate { it.value to fold(it.spoken) }
            val suffixRules = data.ordinalSuffixRules.sortedBy { it.first }
            val inflections = data.ordinalInflections.map(::fold)

            val ordinalForms = LinkedHashMap<String, OrdinalForm>()
            for (value in Limits.SUPPORTED.ordinalRange) {
                val stem: String
                val joints: List<Int>
                val irr = irregular[value]
                if (irr != null) {
                    stem = irr
                    joints = emptyList()
                } else {
                    val suffix = checkNotNull(suffixRules.lastOrNull { it.first <= value }?.second)
                    val simple = standaloneByValue[value]
                    if (simple != null) {
                        stem = simple + fold(suffix)
                        joints = emptyList()
                    } else {
                        val unit = value % 10
                        val ten = value - unit
                        val unitWord = checkNotNull(unitByValue[unit])
                        val tensWord = checkNotNull(tensByValue[ten])
                        val firstJoint = unitWord.codePointCount(0, unitWord.length)
                        stem = unitWord + joint + tensWord + fold(suffix)
                        joints = listOf(firstJoint, firstJoint + joint.codePointCount(0, joint.length))
                    }
                }
                for (inf in inflections) {
                    val spelled = stem + inf
                    val existing = ordinalForms[spelled]
                    check(existing == null || existing.value == value) { "German ordinal collision $spelled" }
                    ordinalForms[spelled] = OrdinalForm(value, joints)
                }
            }

            return LanguageNumberGrammar(
                limits = Limits.SUPPORTED,
                standalone = standalone,
                nonStandalone = nonStandalone,
                compoundUnits = compoundUnits,
                connector = joint,
                tens = tens,
                ordinalForms = ordinalForms,
            )
        }
    }
}
