package com.envi.wispr.cleanup

/**
 * Generated number-lexicon and German number-style admission tables (#1677), ported verbatim from
 * macOS `Generated/{GermanNumberData,DutchNumberData,GermanNumberStyleData}.swift` (`b60e49a3be1d`).
 */
internal object LanguageNumberData {
    internal data class NumberWord(val spoken: String, val value: Int)

    internal object GermanNumbers {
        val standalone: List<NumberWord> = listOf(
            NumberWord("null", 0), NumberWord("eins", 1), NumberWord("zwei", 2), NumberWord("drei", 3),
            NumberWord("vier", 4), NumberWord("fünf", 5), NumberWord("sechs", 6), NumberWord("sieben", 7),
            NumberWord("acht", 8), NumberWord("neun", 9), NumberWord("zehn", 10), NumberWord("elf", 11),
            NumberWord("zwölf", 12), NumberWord("dreizehn", 13), NumberWord("vierzehn", 14),
            NumberWord("fünfzehn", 15), NumberWord("sechzehn", 16), NumberWord("siebzehn", 17),
            NumberWord("achtzehn", 18), NumberWord("neunzehn", 19), NumberWord("zwanzig", 20),
            NumberWord("dreißig", 30), NumberWord("vierzig", 40), NumberWord("fünfzig", 50),
            NumberWord("sechzig", 60), NumberWord("siebzig", 70), NumberWord("achtzig", 80),
            NumberWord("neunzig", 90),
        )
        val nonStandaloneArticles: Set<String> = setOf("ein", "eine")
        val compoundUnits: List<NumberWord> = listOf(
            NumberWord("ein", 1), NumberWord("zwei", 2), NumberWord("drei", 3), NumberWord("vier", 4),
            NumberWord("fünf", 5), NumberWord("sechs", 6), NumberWord("sieben", 7), NumberWord("acht", 8),
            NumberWord("neun", 9),
        )
        const val CONNECTOR = "und"
        val tens: List<NumberWord> = listOf(
            NumberWord("zwanzig", 20), NumberWord("dreißig", 30), NumberWord("vierzig", 40),
            NumberWord("fünfzig", 50), NumberWord("sechzig", 60), NumberWord("siebzig", 70),
            NumberWord("achtzig", 80), NumberWord("neunzig", 90),
        )
        val ordinalAtoms: List<NumberWord> = listOf(
            NumberWord("nullte", 0), NumberWord("erste", 1), NumberWord("zweite", 2),
            NumberWord("dritte", 3), NumberWord("vierte", 4), NumberWord("fünfte", 5),
            NumberWord("sechste", 6), NumberWord("siebte", 7), NumberWord("achte", 8),
        )
        val ordinalSuffixRules: List<Pair<Int, String>> = listOf(9 to "te", 20 to "ste")
        val ordinalInflections: List<String> = listOf("", "n", "r")
    }

    internal object DutchNumbers {
        val standalone: List<NumberWord> = listOf(
            NumberWord("nul", 0), NumberWord("een", 1), NumberWord("twee", 2), NumberWord("drie", 3),
            NumberWord("vier", 4), NumberWord("vijf", 5), NumberWord("zes", 6), NumberWord("zeven", 7),
            NumberWord("acht", 8), NumberWord("negen", 9), NumberWord("tien", 10), NumberWord("elf", 11),
            NumberWord("twaalf", 12), NumberWord("dertien", 13), NumberWord("veertien", 14),
            NumberWord("vijftien", 15), NumberWord("zestien", 16), NumberWord("zeventien", 17),
            NumberWord("achttien", 18), NumberWord("negentien", 19), NumberWord("één", 1),
            NumberWord("twintig", 20), NumberWord("dertig", 30), NumberWord("veertig", 40),
            NumberWord("vijftig", 50), NumberWord("zestig", 60), NumberWord("zeventig", 70),
            NumberWord("tachtig", 80), NumberWord("negentig", 90),
        )
        val tens: List<NumberWord> = listOf(
            NumberWord("twintig", 20), NumberWord("dertig", 30), NumberWord("veertig", 40),
            NumberWord("vijftig", 50), NumberWord("zestig", 60), NumberWord("zeventig", 70),
            NumberWord("tachtig", 80), NumberWord("negentig", 90),
        )
        val compoundPrefixes: List<NumberWord> = listOf(
            NumberWord("eenen", 1), NumberWord("tweeën", 2), NumberWord("drieën", 3),
            NumberWord("vieren", 4), NumberWord("vijfen", 5), NumberWord("zesen", 6),
            NumberWord("zevenen", 7), NumberWord("achten", 8), NumberWord("negenen", 9),
        )
        val articleForms: Set<String> = setOf("een")
    }

    internal object GermanNumberStyle {
        val unitSymbols: List<Pair<String, String>> = listOf("prozent" to "%")
        val postcodeLabels: List<String> = listOf("postleitzahl", "plz")
        val streetSuffixes: List<String> = listOf(
            "straße", "strasse", "str", "weg", "platz", "allee", "gasse", "ring", "damm", "ufer",
            "markt", "chaussee", "pfad", "steig", "stieg", "hof", "berg", "park", "brücke", "kai",
            "promenade", "zeile", "graben", "winkel", "feld", "garten", "tor", "anger", "weiler",
        )
        const val POSTCODE_DIGITS = 5
    }
}
