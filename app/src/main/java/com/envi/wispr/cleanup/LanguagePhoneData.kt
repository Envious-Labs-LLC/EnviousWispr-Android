package com.envi.wispr.cleanup

/**
 * Generated phone-prefix admission tables, reviewed refusal entries, and typed rule builder
 * (#1677), ported verbatim from macOS `Generated/{GermanPhonePrefixData,PhoneTriggerData}.swift`
 * and `LanguagePhonePrefixRules.swift` (`b60e49a3be1d`).
 */
internal object LanguagePhoneData {
    internal data class RefusalData(
        val id: String,
        val version: Int,
        val contentSha256: String,
        val contextShape: String,
    )

    internal object German {
        const val REPLACEMENT = "+"
        val triggerTokens: List<String> = listOf("plus")
        val linkersBefore: List<String> = listOf(
            "ist", "sind", "lautet", "lauten", "war", "wäre", "jetzt", "nämlich", "also", "bitte",
            "unter", "neue", "neu", "die", "der", "dem", "meine", "seine", "ihre", "unsere",
        )
        val phoneWords: List<String> = listOf(
            "nummer", "nummern", "telefonnummer", "telefonnummern", "handynummer", "handynummern",
            "festnetznummer", "festnetznummern", "mobilnummer", "mobilnummern", "mobilfunknummer",
            "rufnummer", "rufnummern", "faxnummer", "rückrufnummer", "durchwahl", "telefon", "handy",
            "festnetz", "mobiltelefon", "hotline", "whatsapp",
        )
        val nonNounWords: List<String> = listOf(
            "sie", "ihnen", "ihr", "ihre", "ihrer", "ich", "wir", "er", "es", "du", "man", "ruf",
            "rufen", "rufe", "schreib", "schreiben", "notier", "notiere", "unter", "bei", "die",
            "der", "das", "den", "dem", "meine", "mein", "seine", "unsere", "bitte", "erreichen",
            "melden", "hier", "also", "und", "oder", "nämlich", "kurz",
        )
        val valueVerbs: List<String> = listOf(
            "kostet", "kosten", "beträgt", "betragen", "wiegt", "wiegen", "misst", "messen",
            "zählt", "zählen", "zahlen", "zahlt", "summiert", "ergibt", "ergeben", "umfasst",
        )
        val possessorArticles: List<String> = listOf("der", "des", "vom", "von")
        val fieldSuffixes: List<String> = listOf("nummer", "nummern")
        val localQualifiers: List<String> = listOf(
            "lokal", "lokale", "lokalen", "lokaler", "lokales", "national", "nationale", "nationalen",
            "nationaler", "nationales", "inländisch", "inländische", "inländischen", "inländischer",
            "ortsnetz", "ortsnummer", "intern", "interne", "internen", "interner", "hausintern",
            "nebenstelle",
        )
        const val POSSESSIVE_SUFFIX = "s"
        val refusals: List<RefusalData> = listOf(
            RefusalData("ref-phone-001", 2, "c207ff9bd6407413e3608f1e43ce62baacb1bfec74edba093c1f66ee21cc9309", "plus_between_operands"),
            RefusalData("ref-phone-002", 1, "26480031f77b0578882adb794153f03b644d17c74dfd5c7cfc1bc9ad1c15068c", "plus_joining_nouns"),
            RefusalData("ref-phone-003", 2, "83bdfe7aee10a047fe736711a5093b6c4ff0ac6159c8814eb9e2ad5195662bc5", "plus_before_temperature_or_percent"),
            RefusalData("ref-phone-004", 1, "910bb3c2f1aec72182e789d239932fef63f5f4cbd34507c41932cce72d8c5af3", "plus_not_followed_by_digit"),
        )
    }

    internal val signedOnlyTriggers: Map<String, List<String>> = mapOf(
        "es" to listOf("más", "mas"),
        "fr" to listOf("plus"),
        "it" to listOf("più", "piu"),
        "nl" to listOf("plus"),
        "pl" to listOf("plus"),
        "pt" to listOf("mais"),
        "sv" to listOf("plus"),
        "uk" to listOf("плюс"),
    )
}

internal data class LanguagePhonePrefixRules(
    val triggers: List<String>,
    val replacement: String,
    val refusals: List<Refusal>,
    val unsigned: Unsigned?,
) {
    internal enum class Shape(val rawValue: String) {
        PLUS_BETWEEN_OPERANDS("plus_between_operands"),
        PLUS_JOINING_NOUNS("plus_joining_nouns"),
        PLUS_BEFORE_TEMPERATURE_OR_PERCENT("plus_before_temperature_or_percent"),
        PLUS_NOT_FOLLOWED_BY_DIGIT("plus_not_followed_by_digit"),
        ;

        companion object {
            fun fromRaw(raw: String): Shape? = entries.firstOrNull { it.rawValue == raw }
        }
    }

    internal data class Refusal(
        val id: String,
        val version: Int,
        val contentSha256: String,
        val shape: Shape,
    )

    internal data class Unsigned(
        val linkersBefore: Set<String>,
        val phoneWords: Set<String>,
        val nonNounWords: Set<String>,
        val valueVerbs: Set<String>,
        val possessorArticles: Set<String>,
        val fieldSuffixes: List<String>,
        val localQualifiers: Set<String>,
        val possessiveSuffix: String,
    ) {
        companion object {
            fun german(): Unsigned {
                val u = LanguagePhoneData.German
                return build(
                    linkersBefore = u.linkersBefore,
                    phoneWords = u.phoneWords,
                    nonNounWords = u.nonNounWords,
                    valueVerbs = u.valueVerbs,
                    possessorArticles = u.possessorArticles,
                    fieldSuffixes = u.fieldSuffixes,
                    localQualifiers = u.localQualifiers,
                    possessiveSuffix = u.POSSESSIVE_SUFFIX,
                )
            }

            fun build(
                linkersBefore: List<String>,
                phoneWords: List<String>,
                nonNounWords: List<String>,
                valueVerbs: List<String>,
                possessorArticles: List<String>,
                fieldSuffixes: List<String>,
                localQualifiers: List<String>,
                possessiveSuffix: String,
            ): Unsigned {
                fun folded(words: List<String>, role: String): List<String> {
                    val out = words.map(LanguageNumberGrammar::fold).filter { it.isNotEmpty() }
                    check(out.isNotEmpty() && out.size == words.size) { "emptyWordClass $role" }
                    return out
                }
                val suffix = LanguageNumberGrammar.fold(possessiveSuffix)
                check(suffix.isNotEmpty()) { "emptyWordClass possessiveSuffix" }
                return Unsigned(
                    linkersBefore = folded(linkersBefore, "linkersBefore").toSet(),
                    phoneWords = folded(phoneWords, "phoneWords").toSet(),
                    nonNounWords = folded(nonNounWords, "nonNounWords").toSet(),
                    valueVerbs = folded(valueVerbs, "valueVerbs").toSet(),
                    possessorArticles = folded(possessorArticles, "possessorArticles").toSet(),
                    fieldSuffixes = folded(fieldSuffixes, "fieldSuffixes"),
                    localQualifiers = folded(localQualifiers, "localQualifiers").toSet(),
                    possessiveSuffix = suffix,
                )
            }
        }
    }

    fun refusal(shape: Shape): Refusal? = refusals.firstOrNull { it.shape == shape }

    companion object {
        fun german(): LanguagePhonePrefixRules = build(
            rows = LanguagePhoneData.German.refusals,
            triggerTokens = LanguagePhoneData.German.triggerTokens,
            replacement = LanguagePhoneData.German.REPLACEMENT,
            unsigned = Unsigned.german(),
        )

        fun signedOnly(baseCode: String): LanguagePhonePrefixRules? {
            val words = LanguagePhoneData.signedOnlyTriggers[baseCode] ?: return null
            return build(
                rows = LanguagePhoneData.German.refusals,
                triggerTokens = words,
                replacement = "+",
                unsigned = null,
            )
        }

        fun build(
            rows: List<LanguagePhoneData.RefusalData>,
            triggerTokens: List<String>,
            replacement: String,
            unsigned: Unsigned?,
        ): LanguagePhonePrefixRules {
            check(replacement.isNotEmpty()) { "emptyReplacement" }
            val triggers = triggerTokens.map(LanguageNumberGrammar::fold)
            check(triggers.isNotEmpty() && triggers.all { it.isNotEmpty() }) { "noTriggerToken" }
            val refusals = ArrayList<Refusal>(rows.size)
            for (row in rows) {
                val shape = checkNotNull(Shape.fromRaw(row.contextShape)) { "unsupportedShape ${row.contextShape}" }
                check(refusals.none { it.shape == shape }) { "duplicateShape ${row.contextShape}" }
                refusals += Refusal(row.id, row.version, row.contentSha256, shape)
            }
            for (shape in Shape.entries) {
                check(refusals.any { it.shape == shape }) { "missingShape ${shape.rawValue}" }
            }
            return LanguagePhonePrefixRules(triggers, replacement, refusals, unsigned)
        }
    }
}
