package com.envi.wispr.cleanup

/**
 * Generated clock-idiom admission tables (#1677), ported verbatim from macOS
 * `Generated/{ClockIdiomData,HourFirstClockData}.swift` (`b60e49a3be1d`).
 */
internal object LanguageClockData {
    internal object ClockIdioms {
        internal data class TemplateData(
            val id: String,
            val tokens: List<String>,
            val hourOffset: Int,
            val minute: Int,
            val inputHourLow: Int,
            val inputHourHigh: Int,
            val minuteSign: Int,
            val minuteMax: Int,
        )

        internal data class RefusalData(
            val id: String,
            val version: Int,
            val contentSha256: String,
            val phrases: List<String>,
        )

        internal data class LanguageData(
            val code: String,
            val trailingMarker: String,
            val outputSeparator: String,
            val anchors: List<List<String>>,
            val templates: List<TemplateData>,
            val requiresReviewedRefusals: Boolean,
            val requiredEntries: List<String>,
            val refusals: List<RefusalData>,
            val capitalizedNounGate: Boolean,
        )

        val languages: Map<String, LanguageData> = mapOf(
            "de" to LanguageData(
                code = "de",
                trailingMarker = "uhr",
                outputSeparator = ":",
                anchors = listOf(listOf("um"), listOf("gegen"), listOf("bis"), listOf("ab"), listOf("für")),
                templates = listOf(
                    TemplateData("half", listOf("halb"), -1, 30, 2, 12, 0, 0),
                    TemplateData("quarterAfter", listOf("viertel", "nach"), 0, 15, 1, 11, 0, 0),
                    TemplateData("quarterTo", listOf("viertel", "vor"), -1, 45, 2, 12, 0, 0),
                    TemplateData("minutesAfter", listOf("nach"), 0, 0, 1, 11, 1, 29),
                    TemplateData("minutesBefore", listOf("vor"), -1, 60, 2, 12, -1, 29),
                    TemplateData("minutesAfterHalf", listOf("nach", "halb"), -1, 30, 2, 12, 1, 14),
                    TemplateData("minutesBeforeHalf", listOf("vor", "halb"), -1, 30, 2, 12, -1, 14),
                ),
                requiresReviewedRefusals = true,
                requiredEntries = listOf("ref-clock-002", "ref-clock-003", "ref-clock-004"),
                refusals = listOf(
                    RefusalData("ref-clock-002", 3, "cf0a81090fa661f7a732e8313387c4aeb815699c7e37f4cfd2643012b00506aa", listOf("halbe stunde", "halben stunde", "viertelstunde", "dreiviertelstunde")),
                    RefusalData("ref-clock-003", 2, "89eff1fd38e7d25dcb6a1ed5cb9cdd84b35a25ef0d7b23714a7721353f4bc192", listOf("ein viertel der", "drei viertel eines liters", "ein halbes kilogramm")),
                    RefusalData("ref-clock-004", 2, "7d5eb9c39db876d0ac7447124746523e3dc8e55aff80e4f23de9d1e5f69018f6", listOf("halb voll", "halb leer")),
                ),
                capitalizedNounGate = true,
            ),
            "nl" to LanguageData(
                code = "nl",
                trailingMarker = "uur",
                outputSeparator = ".",
                anchors = listOf(
                    listOf("om"), listOf("tegen"), listOf("tot"), listOf("vanaf"), listOf("rond"),
                    listOf("het", "is"), listOf("het", "is", "nu"), listOf("is", "het"),
                    listOf("is", "het", "nu"), listOf("het", "is", "inmiddels"), listOf("is", "inmiddels"),
                ),
                templates = listOf(
                    TemplateData("half", listOf("half"), -1, 30, 2, 12, 0, 0),
                    TemplateData("quarterAfter", listOf("kwart", "over"), 0, 15, 1, 11, 0, 0),
                    TemplateData("quarterTo", listOf("kwart", "voor"), -1, 45, 2, 12, 0, 0),
                    TemplateData("minutesAfter", listOf("over"), 0, 0, 1, 11, 1, 29),
                    TemplateData("minutesBefore", listOf("voor"), -1, 60, 2, 11, -1, 29),
                    TemplateData("minutesAfterHalf", listOf("over", "half"), -1, 30, 2, 12, 1, 14),
                    TemplateData("minutesBeforeHalf", listOf("voor", "half"), -1, 30, 2, 12, -1, 14),
                ),
                requiresReviewedRefusals = false,
                requiredEntries = emptyList(),
                refusals = emptyList(),
                capitalizedNounGate = false,
            ),
        )
    }

    internal object HourFirstClocks {
        internal data class Fraction(val words: List<String>, val minutes: Int)

        internal data class LanguageData(
            val style: String,
            val hourAnchors: List<List<String>>,
            val gluedAnchors: List<String>,
            val hours: List<Pair<String, Int>>,
            val hourMarkers: List<String>,
            val noon: List<String>,
            val midnight: List<String>,
            val noonAnchors: List<List<String>>,
            val connector: String,
            val fractions: List<Fraction>,
            val minus: String,
            val minusFractions: List<Fraction>,
            val beforeWord: String?,
            val beforeArticles: List<String>,
            val articleBeforeTime: Boolean,
            val minuteFirstAnchors: List<List<String>>,
        )

        val languages: Map<String, LanguageData> = mapOf(
            "es" to LanguageData(
                style = "colon",
                hourAnchors = listOf(
                    listOf("a", "las"), listOf("a", "la"), listOf("hasta", "las"), listOf("hasta", "la"),
                    listOf("desde", "las"), listOf("desde", "la"), listOf("sobre", "las"), listOf("sobre", "la"),
                    listOf("para", "las"), listOf("para", "la"), listOf("de", "las"), listOf("de", "la"),
                    listOf("son", "las"), listOf("es", "la"),
                ),
                gluedAnchors = emptyList(),
                hours = listOf(
                    "cinco" to 5, "cuatro" to 4, "diez" to 10, "doce" to 12, "dos" to 2, "nueve" to 9,
                    "ocho" to 8, "once" to 11, "seis" to 6, "siete" to 7, "tres" to 3, "una" to 1,
                ),
                hourMarkers = emptyList(),
                noon = emptyList(),
                midnight = emptyList(),
                noonAnchors = emptyList(),
                connector = "y",
                fractions = listOf(Fraction(listOf("media"), 30), Fraction(listOf("cuarto"), 15), Fraction(listOf("un", "cuarto"), 15)),
                minus = "menos",
                minusFractions = listOf(Fraction(listOf("cuarto"), 15), Fraction(listOf("un", "cuarto"), 15)),
                beforeWord = "para",
                beforeArticles = listOf("las", "la"),
                articleBeforeTime = true,
                minuteFirstAnchors = listOf(listOf("a"), listOf("son"), listOf("es")),
            ),
            "fr" to LanguageData(
                style = "h",
                hourAnchors = listOf(listOf("à"), listOf("vers"), listOf("jusqu'à"), listOf("dès"), listOf("avant"), listOf("après")),
                gluedAnchors = emptyList(),
                hours = listOf(
                    "cinq" to 5, "deux" to 2, "dix" to 10, "douze" to 12, "huit" to 8, "neuf" to 9,
                    "onze" to 11, "quatre" to 4, "sept" to 7, "six" to 6, "trois" to 3, "une" to 1,
                ),
                hourMarkers = listOf("heure", "heures"),
                noon = listOf("midi"),
                midnight = listOf("minuit"),
                noonAnchors = listOf(listOf("à"), listOf("vers"), listOf("jusqu'à"), listOf("dès"), listOf("avant"), listOf("après")),
                connector = "et",
                fractions = listOf(Fraction(listOf("demie"), 30), Fraction(listOf("demi"), 30), Fraction(listOf("quart"), 15)),
                minus = "moins",
                minusFractions = listOf(Fraction(listOf("le", "quart"), 15)),
                beforeWord = null,
                beforeArticles = emptyList(),
                articleBeforeTime = false,
                minuteFirstAnchors = emptyList(),
            ),
            "it" to LanguageData(
                style = "colon",
                hourAnchors = listOf(
                    listOf("alle"), listOf("dalle"), listOf("verso", "le"), listOf("fino", "alle"),
                    listOf("entro", "le"), listOf("per", "le"), listOf("sono", "le"),
                ),
                gluedAnchors = listOf("all'", "dall'", "l'"),
                hours = listOf(
                    "cinque" to 5, "dieci" to 10, "dodici" to 12, "due" to 2, "nove" to 9, "otto" to 8,
                    "quattro" to 4, "sei" to 6, "sette" to 7, "tre" to 3, "una" to 1, "undici" to 11,
                ),
                hourMarkers = emptyList(),
                noon = listOf("mezzogiorno"),
                midnight = listOf("mezzanotte"),
                noonAnchors = listOf(listOf("a"), listOf("per"), listOf("verso"), listOf("entro"), listOf("dopo"), listOf("è")),
                connector = "e",
                fractions = listOf(
                    Fraction(listOf("mezza"), 30), Fraction(listOf("mezzo"), 30),
                    Fraction(listOf("un", "quarto"), 15), Fraction(listOf("tre", "quarti"), 45),
                    Fraction(listOf("3", "quarti"), 45),
                ),
                minus = "meno",
                minusFractions = listOf(Fraction(listOf("un", "quarto"), 15), Fraction(listOf("1", "quarto"), 15)),
                beforeWord = null,
                beforeArticles = emptyList(),
                articleBeforeTime = false,
                minuteFirstAnchors = emptyList(),
            ),
            "pt" to LanguageData(
                style = "h",
                hourAnchors = listOf(
                    listOf("às"), listOf("à"), listOf("para", "as"), listOf("para", "a"),
                    listOf("até", "às"), listOf("até", "à"), listOf("até", "as"), listOf("desde", "as"),
                    listOf("pelas"), listOf("pela"),
                ),
                gluedAnchors = emptyList(),
                hours = listOf(
                    "cinco" to 5, "dez" to 10, "doze" to 12, "duas" to 2, "nove" to 9, "oito" to 8,
                    "onze" to 11, "quatro" to 4, "seis" to 6, "sete" to 7, "três" to 3, "uma" to 1,
                ),
                hourMarkers = emptyList(),
                noon = listOf("meio-dia"),
                midnight = listOf("meia-noite"),
                noonAnchors = listOf(listOf("ao"), listOf("à"), listOf("até", "ao"), listOf("até", "à"), listOf("pelo"), listOf("pela")),
                connector = "e",
                fractions = listOf(Fraction(listOf("meia"), 30), Fraction(listOf("um", "quarto"), 15), Fraction(listOf("1", "quarto"), 15)),
                minus = "menos",
                minusFractions = listOf(Fraction(listOf("um", "quarto"), 15), Fraction(listOf("1", "quarto"), 15)),
                beforeWord = "para",
                beforeArticles = listOf("as", "a", "às"),
                articleBeforeTime = false,
                minuteFirstAnchors = listOf(listOf("às"), listOf("à")),
            ),
        )
    }
}
