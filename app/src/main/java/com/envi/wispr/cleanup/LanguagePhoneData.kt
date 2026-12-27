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
        val phoneCues: List<String> = phoneWords + listOf(
            "ruf", "rufe", "rufen", "ruft", "anruf", "anrufen", "anrufe", "anruft",
            "tel", "fon", "fax", "mobil", "sms", "kontakt", "erreichen", "erreichbar",
            "wählen", "wähle", "vorwahl", "zentrale",
        )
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

    internal val signedOnlyPhoneCues: Map<String, List<String>> = mapOf(
        "es" to listOf("llama", "llámame", "llamame", "llamar", "llame", "teléfono", "telefono", "tel", "móvil", "movil", "celular", "número", "numero", "whatsapp", "contacto", "marca", "marcar", "fax"),
        "fr" to listOf("appelle", "appelez", "appelez-moi", "appeler", "téléphone", "telephone", "tél", "tel", "numéro", "numero", "portable", "mobile", "whatsapp", "contact", "joindre", "fax"),
        "it" to listOf("chiama", "chiamami", "chiamare", "chiami", "telefono", "tel", "numero", "cellulare", "mobile", "whatsapp", "contatto", "fax"),
        "pt" to listOf("ligue", "liga", "ligar", "chama", "chame", "telefone", "tel", "número", "numero", "celular", "telemóvel", "telemovel", "whatsapp", "contato", "contacto", "fax"),
        "nl" to listOf("bel", "bellen", "telefoon", "telefoonnummer", "nummer", "mobiel", "tel", "whatsapp", "contact", "bereikbaar", "fax"),
        "pl" to listOf("zadzwoń", "zadzwon", "dzwoń", "dzwon", "dzwonić", "dzwonic", "telefon", "tel", "numer", "komórka", "komorka", "komórkowy", "komorkowy", "whatsapp", "kontakt", "fax"),
        "sv" to listOf("ring", "ringa", "telefon", "telefonnummer", "nummer", "mobil", "mobilnummer", "tel", "whatsapp", "kontakt", "nå", "fax"),
        "uk" to listOf("подзвони", "подзвоніть", "дзвони", "дзвоніть", "зателефонуй", "зателефонуйте", "телефонуй", "телефон", "тел", "номер", "мобільний", "whatsapp", "контакт", "факс"),
    )

    private val italianCompounds21To99: List<String> = listOf(
        "venti", "trenta", "quaranta", "cinquanta", "sessanta", "settanta", "ottanta", "novanta",
    ).flatMap { tens ->
        listOf("uno", "due", "tre", "tré", "quattro", "cinque", "sei", "sette", "otto", "nove").map { unit ->
            val stem = if (unit == "uno" || unit == "otto") tens.dropLast(1) else tens
            stem + unit
        }
    }

    private val swedishCompounds21To99: List<String> = listOf(
        "tjugo", "trettio", "fyrtio", "femtio", "sextio", "sjuttio", "åttio", "attio", "nittio",
    ).flatMap { tens ->
        listOf("ett", "två", "tva", "tre", "fyra", "fem", "sex", "sju", "åtta", "atta", "nio").map { unit ->
            tens + unit
        }
    }

    // Spoken cardinal operands immediately preceding the trigger for signed-only languages without
    // a full LanguageNumberGrammar (`de` and `nl` use LanguageNumberParser).
    internal val signedOnlySpokenOperands: Map<String, List<String>> = mapOf(
        "es" to listOf("cero", "uno", "una", "dos", "tres", "cuatro", "cinco", "seis", "siete", "ocho", "nueve", "diez", "once", "doce", "trece", "catorce", "quince", "dieciséis", "dieciseis", "diecisiete", "dieciocho", "diecinueve", "veinte", "veintiuno", "veintidós", "veintidos", "veintitrés", "veintitres", "veinticuatro", "veinticinco", "veintiséis", "veintiseis", "veintisiete", "veintiocho", "veintinueve", "treinta", "cuarenta", "cincuenta", "sesenta", "setenta", "ochenta", "noventa", "cien", "ciento", "doscientos", "trescientos", "cuatrocientos", "quinientos", "seiscientos", "setecientos", "ochocientos", "novecientos", "mil", "millón", "millon", "millones"),
        "fr" to listOf("zéro", "zero", "un", "une", "deux", "trois", "quatre", "cinq", "six", "sept", "huit", "neuf", "dix", "onze", "douze", "treize", "quatorze", "quinze", "seize", "vingt", "vingts", "trente", "quarante", "cinquante", "soixante", "septante", "huitante", "nonante", "cent", "cents", "mille", "million", "millions", "milliard", "milliards"),
        "it" to (listOf("zero", "uno", "una", "due", "tre", "quattro", "cinque", "sei", "sette", "otto", "nove", "dieci", "undici", "dodici", "tredici", "quattordici", "quindici", "sedici", "diciassette", "diciotto", "diciannove", "venti", "trenta", "quaranta", "cinquanta", "sessanta", "settanta", "ottanta", "novanta", "cento", "mille", "mila", "milione", "milioni", "miliardo", "miliardi") + italianCompounds21To99),
        "pl" to listOf("zero", "jeden", "jedna", "jedno", "dwa", "dwie", "trzy", "cztery", "pięć", "piec", "sześć", "szesc", "siedem", "osiem", "dziewięć", "dziewiec", "dziesięć", "dziesiec", "jedenaście", "jedenascie", "dwanaście", "dwanascie", "trzynaście", "trzynascie", "czternaście", "czternascie", "piętnaście", "pietnascie", "szesnaście", "szesnascie", "siedemnaście", "siedemnascie", "osiemnaście", "osiemnascie", "dziewiętnaście", "dziewietnascie", "dwadzieścia", "dwadziescia", "trzydzieści", "trzydziesci", "czterdzieści", "czterdziesci", "pięćdziesiąt", "piecdziesiat", "sześćdziesiąt", "szescdziesiat", "siedemdziesiąt", "siedemdziesiat", "osiemdziesiąt", "osiemdziesiat", "dziewięćdziesiąt", "dziewiecdziesiat", "sto", "dwieście", "dwiescie", "trzysta", "czterysta", "pięćset", "piecset", "sześćset", "szescset", "siedemset", "osiemset", "dziewięćset", "dziewiecset", "tysiąc", "tysiac", "tysiące", "tysiace", "tysięcy", "tysiecy", "milion", "miliony", "milionów", "milionow"),
        "pt" to listOf("zero", "um", "uma", "dois", "duas", "três", "tres", "quatro", "cinco", "seis", "sete", "oito", "nove", "dez", "onze", "doze", "treze", "catorze", "quatorze", "quinze", "dezesseis", "dezasseis", "dezessete", "dezassete", "dezoito", "dezenove", "dezanove", "vinte", "trinta", "quarenta", "cinquenta", "sessenta", "setenta", "oitenta", "noventa", "cem", "cento", "duzentos", "trezentos", "quatrocentos", "quinhentos", "seiscentos", "setecentos", "oitocentos", "novecentos", "mil", "milhão", "milhao", "milhões", "milhoes", "bilhão", "bilhao", "bilhões", "bilhoes"),
        "sv" to (listOf("noll", "ett", "två", "tva", "tre", "fyra", "fem", "sex", "sju", "åtta", "atta", "nio", "tio", "elva", "tolv", "tretton", "fjorton", "femton", "sexton", "sjutton", "arton", "nitton", "tjugo", "trettio", "fyrtio", "femtio", "sextio", "sjuttio", "åttio", "attio", "nittio", "hundra", "tusen", "miljon", "miljoner", "miljard", "miljarder") + swedishCompounds21To99),
        "uk" to listOf("нуль", "один", "одна", "одне", "два", "дві", "три", "чотири", "п'ять", "пять", "шість", "сім", "вісім", "дев'ять", "девять", "десять", "одинадцять", "дванадцять", "тринадцять", "чотирнадцять", "п'ятнадцять", "пятнадцять", "шістнадцять", "сімнадцять", "вісімнадцять", "дев'ятнадцять", "девятнадцять", "двадцять", "тридцять", "сорок", "п'ятдесят", "пятдесят", "шістдесят", "сімдесят", "вісімдесят", "дев'яносто", "девяносто", "сто", "двісті", "триста", "чотириста", "п'ятсот", "пятсот", "шістсот", "сімсот", "вісімсот", "дев'ятсот", "девятсот", "тисяча", "тисячі", "тисяч", "мільйон", "мільйони", "мільйонів"),
    )
}

internal class LanguagePhonePrefixRules private constructor(
    val triggers: List<String>,
    val replacement: String,
    val refusals: List<Refusal>,
    val unsigned: Unsigned?,
    val phoneCueWords: Set<String>,
    val spokenOperandWords: Set<String>,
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

    companion object {
        fun german(): LanguagePhonePrefixRules = build(
            rows = LanguagePhoneData.German.refusals,
            triggerTokens = LanguagePhoneData.German.triggerTokens,
            replacement = LanguagePhoneData.German.REPLACEMENT,
            unsigned = Unsigned.german(),
            phoneCueTokens = LanguagePhoneData.German.phoneCues,
        )

        fun signedOnly(baseCode: String): LanguagePhonePrefixRules? {
            val words = LanguagePhoneData.signedOnlyTriggers[baseCode] ?: return null
            return build(
                rows = LanguagePhoneData.German.refusals,
                triggerTokens = words,
                replacement = "+",
                unsigned = null,
                phoneCueTokens = LanguagePhoneData.signedOnlyPhoneCues[baseCode].orEmpty(),
                spokenOperandTokens = LanguagePhoneData.signedOnlySpokenOperands[baseCode].orEmpty(),
            )
        }

        fun build(
            rows: List<LanguagePhoneData.RefusalData>,
            triggerTokens: List<String>,
            replacement: String,
            unsigned: Unsigned?,
            phoneCueTokens: List<String> = emptyList(),
            spokenOperandTokens: List<String> = emptyList(),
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
            val phoneCues = phoneCueTokens.map(LanguageNumberGrammar::fold).filter { it.isNotEmpty() }.toSet()
            val spokenOperands = spokenOperandTokens.map(LanguageNumberGrammar::fold).filter { it.isNotEmpty() }.toSet()
            return LanguagePhonePrefixRules(triggers, replacement, refusals, unsigned, phoneCues, spokenOperands)
        }
    }
}
