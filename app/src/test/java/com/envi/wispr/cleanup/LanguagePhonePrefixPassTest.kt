package com.envi.wispr.cleanup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome: German signed, unsigned international, and `homeRegion`-gated domestic phone
 * numbers and `fr`/`es`/`it`/`pt`/`nl`/`pl`/`sv`/`uk` signed international phone numbers match
 * macOS parity without ever altering digits or rewriting amounts, sums, dates, or temperatures (#1677, #3503).
 */
class LanguagePhonePrefixPassTest {

    private val germanPass = LanguagePhonePrefixPass(
        grammar = LanguageNumberGrammar.german(),
        rules = LanguagePhonePrefixRules.german(),
    )

    private fun runGerman(text: String, home: String? = null): Pair<LanguageTextSnapshot, LanguagePhonePrefixPass.Run> {
        val snap = LanguageTextSnapshot(text)
        return snap to germanPass.propose(snap, homeRegion = home)
    }

    private fun german(text: String, home: String? = null): String {
        val (snap, run) = runGerman(text, home)
        return when (val out = LanguageTextEditor.apply(run.edits, snap)) {
            is LanguageEditOutcome.Applied -> out.text
            is LanguageEditOutcome.Refused -> error("editor refused: ${out.refusal}")
        }
    }

    private fun germanRefusals(text: String): List<LanguagePhonePrefixPass.Refusal> =
        runGerman(text).second.candidates.mapNotNull {
            (it.decision as? LanguagePhonePrefixPass.Decision.Refused)?.refusal
        }

    private fun signed(text: String, language: String): String =
        LanguagePassCatalog.apply(text, language, homeRegion = "FR")

    @Test fun germanSpokenGluedWrittenAndFallbackShapesMatchMacParity() {
        val cases = listOf(
            "Notiere plus 49, 1, 7, 6, 9, 0, 8, 7, 6, 5, 4 bitte." to "Notiere +49 176 9087654 bitte.",
            "Ruf plus 49176 90876 54 an" to "Ruf +49 176 9087654 an",
            "Ruf plus 43.664 9.081.122 an" to "Ruf +43 664 9081122 an",
            "Ruf plus 431 7.894.321 an" to "Ruf +43 1 7894321 an",
            "Ruf plus46319876543 an" to "Ruf +46 31 987 65 43 an",
            "Ruf plus91-11-4567-8901 an" to "Ruf +91 11 4567 8901 an",
            "Ruf plus 4144683 2190 an" to "Ruf +41 44 683 21 90 an",
            "Ruf plus 27214449087 an" to "Ruf +27 21 444 9087 an",
            "Ruf plus 3 2 2 6 0 1 7 7 4 4 an" to "Ruf +32 2 601 77 44 an",
            "Ruf +81/3/4567/8901 an" to "Ruf +81 3 4567 8901 an",
            "Ruf +32/26017744 an" to "Ruf +32 2 601 77 44 an",
            "Ruf +43.664.9081122 an" to "Ruf +43 664 9081122 an",
            "Ruf +49 30 / 1234 5678 an" to "Ruf +49 30 12345678 an",
            "Plus 49 176 9087654" to "+49 176 9087654",
            "PLUS 49 176 9087654" to "+49 176 9087654",
            "Ruf (plus 49 176 9087654) an" to "Ruf (+49 176 9087654) an",
            "Ruf plus\t49 176 9087654 an" to "Ruf +49 176 9087654 an",
            "Ruf plus\u00A049 176 9087654 an" to "Ruf +49 176 9087654 an",
            "Ruf plus 49 176 9087654. Danke" to "Ruf +49 176 9087654. Danke",
            "Ruf plus 49 176 9087654, und" to "Ruf +49 176 9087654, und",
            "Ruf (plus491769087654) an" to "Ruf (+49 176 9087654) an",
            "Ruf plus 49. 176 9087654 an." to "Ruf +49 176 9087654 an.",
            // Sign-only fallback (7..15 digits, assigned calling code).
            "Ruf plus 41 0 22 700 45 61 an" to "Ruf +41 0 22 700 45 61 an",
            "Ruf plus 44 20 731 6085 an" to "Ruf +44 20 731 6085 an",
            "Ruf plus 44 020 7031 3000 an" to "Ruf +44 020 7031 3000 an",
            "Ruf plus 39.08770899 an" to "Ruf +39.08770899 an",
            "Ruf plus 44. 0, 1, 2, 1, 6, 1, 1, 2, 4, 4, 6. Danke" to "Ruf +44. 0, 1, 2, 1, 6, 1, 1, 2, 4, 4, 6. Danke",
        )
        for ((input, expected) in cases) {
            assertEquals(input, expected, german(input))
            assertEquals("idempotent: $input", expected, german(expected))
        }
    }

    @Test fun germanUnsignedInternationalAndDomesticNumbersMatchMacParity() {
        val unsignedIntl = listOf(
            "Meine Handynummer ist 49 176 9087654." to "Meine Handynummer ist +49 176 9087654.",
            "Die Nummer ist 43 664 1168 97." to "Die Nummer ist +43 664 116897.",
            "Nummer 49 176 9087654 bitte." to "Nummer +49 176 9087654 bitte.",
            "Lisas Nummer ist 49 176 9087654." to "Lisas Nummer ist +49 176 9087654.",
            "Erreichen Sie uns unter 41 79 123 45 67." to "Erreichen Sie uns unter +41 79 123 45 67.",
            "Unter 41 79 123 45 67 sind wir erreichbar." to "Unter +41 79 123 45 67 sind wir erreichbar.",
            "Ruf 41 79 123 45 67 an." to "Ruf +41 79 123 45 67 an.",
            "Die Festnetznummer der Praxis lautet 49 30958061." to "Die Festnetznummer der Praxis lautet +49 30 958061.",
            "Die Nummer vom Restaurant ist 43 1 2 38 85 64 70." to "Die Nummer vom Restaurant ist +43 1 238856470.",
            "Ihre Mobilnummer, also bitte 39 312 592 0762 eintragen." to "Ihre Mobilnummer, also bitte +39 312 592 0762 eintragen.",
            "(49 176 9087654)" to "(+49 176 9087654)",
        )
        for ((input, expected) in unsignedIntl) {
            assertEquals(input, expected, german(input))
            assertEquals("idempotent: $input", expected, german(expected))
        }

        // Domestic numbers grouped strictly for homeRegion.
        val deDomestic = listOf(
            "Ruf mich unter 030 86 0800 an." to "Ruf mich unter 030 860800 an.",
            "Meine Nummer ist 015122916272." to "Meine Nummer ist 01512 2916272.",
            "Festnetz 030-408-406, danke." to "Festnetz 030 408406, danke.",
            "Meine Nummer ist 0781 97 59 98." to "Meine Nummer ist 0781 975998.",
        )
        for ((input, expected) in deDomestic) {
            assertEquals(input, expected, german(input, home = "DE"))
        }
        assertEquals("Meine Nummer ist 078 197 59 98.", german("Meine Nummer ist 0781 97 59 98.", home = "CH"))
        assertEquals("Ruf mich unter 030 86 0800 an.", german("Ruf mich unter 030 86 0800 an.", home = null))
        assertEquals("Ruf mich unter 0511 1234567 an.", german("Ruf mich unter 0511 1234567 an.", home = "AT"))
        assertEquals("Ruf (02) 9374 4000 an.", german("Ruf 02 93 74 40 00 an.", home = "AU"))
        assertEquals("Ruf 212 555 12 34 an.", german("Ruf 212 555 12 34 an.", home = "US"))
        assertEquals("Die Rechnung 030 86 0800 ist offen.", german("Die Rechnung 030 86 0800 ist offen.", home = "DE"))
    }

    @Test fun germanRefusalsAlreadyWellFormedAndDateGuardsMatchMacParity() {
        val refused = listOf(
            "Das Projekt 49 176 9087654 läuft." to LanguagePhonePrefixPass.Refusal.AttachedToAnotherField,
            "Seine Steuer-ID ist 49 176 9087654." to LanguagePhonePrefixPass.Refusal.AttachedToAnotherField,
            "Wir zählen 49 176 9087654 Besucher." to LanguagePhonePrefixPass.Refusal.AttachedToAnotherField,
            "Das Handy kostet 49 176 9087654." to LanguagePhonePrefixPass.Refusal.AttachedToAnotherField,
            "Rechnung 49 176 9087654 wurde bezahlt." to LanguagePhonePrefixPass.Refusal.AttachedToAnotherField,
            "Projekt Nummer 49 176 9087654 startet." to LanguagePhonePrefixPass.Refusal.AttachedToAnotherField,
            "Ihre Kundennummer lautet 33 612 75 04 86." to LanguagePhonePrefixPass.Refusal.AttachedToAnotherField,
            "Meine lokale Telefonnummer ist 49 176 9087654." to LanguagePhonePrefixPass.Refusal.LocalOrNationalQualifier,
            "Das sind 49 176 9087654 Euro." to LanguagePhonePrefixPass.Refusal.MeasurementOrCurrencyTail,
            "Das sind 49 176 9087654 Schweizer Franken." to LanguagePhonePrefixPass.Refusal.MeasurementOrCurrencyTail,
            "Rechne 7, 49 176 9087654 dazu." to LanguagePhonePrefixPass.Refusal.ArithmeticOperandBefore,
            "Ruf +49 176 9087654 an" to LanguagePhonePrefixPass.Refusal.AlreadyWellFormed,
            "Ruf +491769087654 an" to LanguagePhonePrefixPass.Refusal.AlreadyWellFormed,
            "Ruf plus 49 176\n9087654 an" to LanguagePhonePrefixPass.Refusal.MalformedContinuation,
            "Ruf plus 49 176 9087654. 3 Leute" to LanguagePhonePrefixPass.Refusal.MalformedContinuation,
            "Ruf plus 49 176 9087654, \u0664 an" to LanguagePhonePrefixPass.Refusal.MalformedContinuation,
            "Ruf plus 49 176 9087654 . 99 an" to LanguagePhonePrefixPass.Refusal.MalformedContinuation,
            "Ruf plus 49 176 9087654 ) 99 an" to LanguagePhonePrefixPass.Refusal.MalformedContinuation,
            "Ruf plus 49 176 9087654 / \n99 an" to LanguagePhonePrefixPass.Refusal.MalformedContinuation,
            "Ruf plus 49 176 9087654 -\n99 an" to LanguagePhonePrefixPass.Refusal.MalformedContinuation,
            "Ruf plus 49 176 9087654.\n(99) an" to LanguagePhonePrefixPass.Refusal.MalformedContinuation,
            "Morgen plus 20 Grad." to LanguagePhonePrefixPass.Refusal.TemperatureOrPercentTail,
            "Sieben plus 49 176 9087654" to LanguagePhonePrefixPass.Refusal.ArithmeticOperandBefore,
        )
        for ((text, reason) in refused) {
            assertEquals(text, listOf(reason), germanRefusals(text))
            assertEquals(text, text, german(text))
        }
        // Spoken `plus` across a line break refuses the signed trigger (NotFollowedByDigit), while
        // the standalone unsigned international number on the next line still converts (macOS parity).
        assertEquals(
            listOf(LanguagePhonePrefixPass.Refusal.NotFollowedByDigit),
            germanRefusals("Ruf plus\n49 176 9087654 an"),
        )
        assertEquals("Ruf plus\n+49 176 9087654 an", german("Ruf plus\n49 176 9087654 an"))
        assertEquals(
            "Ruf +49 176 9087654 - weitere Infos folgen",
            german("Ruf plus 49 176 9087654 - weitere Infos folgen"),
        )
        assertEquals("Ruf +49 176 9087654.\nDanke", german("Ruf plus 49 176 9087654.\nDanke"))
        // Sentence-boundary isolation: previous sentence's number and next sentence's unit do not leak across `.`.
        assertEquals(
            "Die Kundennummer ist 42. +49 176 9087654 ist meine Telefonnummer.",
            german("Die Kundennummer ist 42. Plus 49 176 9087654 ist meine Telefonnummer."),
        )
        assertEquals(
            "Meine Nummer lautet +49 176 9087654. Jahre später war sie noch dieselbe.",
            german("Meine Nummer lautet plus 49 176 9087654. Jahre später war sie noch dieselbe."),
        )
        // Unsigned thousands-grouped amounts without a phone cue (including after `minus`) refuse cleanly.
        assertEquals(
            listOf(LanguagePhonePrefixPass.Refusal.ThousandsGroupedAmount),
            germanRefusals("Der Saldo ist minus 48 501 234 567."),
        )
        assertEquals("Der Saldo ist minus 48 501 234 567.", german("Der Saldo ist minus 48 501 234 567."))
        assertEquals("Meine Telefonnummer ist +48 501 234 567.", german("Meine Telefonnummer ist 48 501 234 567."))
        // Fallback after calling-code dot consumes the entire fallback run so domestic unsigned pass does not rewrite its tail.
        assertEquals("Ruf +49. 030 86 0800 an", german("Ruf plus 49. 030 86 0800 an", home = "DE"))
        val unchangedDates = listOf(
            "Die Frist endet am 05.05.2024.",
            "Die Frist endet am 05-05-2024.",
            "Am 05/05/2024 geht es los.",
            "Am 5 5 2024 geht es los.",
            "Ruf plus 44 123 an",
            "Ruf 00 49 30 12345678 an.",
            "Ruf surplus 41 0 22 700 45 61 an",
            "Ruf plus 99. 176 9087654 an.",
            "Ruf +49. 176 9087654 an.",
        )
        for (text in unchangedDates) {
            assertEquals(text, text, german(text, home = "DE"))
        }
        assertEquals("Ruf +49 176 9087654\nDanke", german("Ruf plus 49 176 9087654\nDanke"))
    }

    @Test fun signedOnlyEightLanguagesAnd3503GroupedAmountGuardMatchMacParity() {
        val cases = listOf(
            Triple("fr", "Vous pouvez me joindre au plus 33 612 34 56 78.", "Vous pouvez me joindre au +33 6 12 34 56 78."),
            Triple("fr", "Le numéro du bureau est le plus 331 42 68 15 23.", "Le numéro du bureau est le +33 1 42 68 15 23."),
            Triple("fr", "Appelez-moi au plus687751234.", "Appelez-moi au +687 75 12 34."),
            Triple("es", "Llámame al más 34612 34 56 78, por favor.", "Llámame al +34 612 34 56 78, por favor."),
            Triple("es", "Mi número es mas 34 612 34 56 78.", "Mi número es +34 612 34 56 78."),
            Triple("it", "Chiamami al più 39 347 1234567.", "Chiamami al +39 347 123 4567."),
            Triple("it", "Il numero è piu 39 06 4827 1935.", "Il numero è +39 06 4827 1935."),
            Triple("pt", "Ligue para mais 351 912 345 678.", "Ligue para +351 912 345 678."),
            Triple("nl", "Mijn nummer is plus 31 6 12 34 56 78.", "Mijn nummer is +31 6 12345678."),
            Triple("pl", "Mój numer to plus 48 612 345 678.", "Mój numer to +48 61 234 56 78."),
            Triple("pl", "Mój numer to PLUS 48 612 345 678.", "Mój numer to +48 61 234 56 78."),
            Triple("pl", "Zadzwoń na plus 48 501 234 567.", "Zadzwoń na +48 501 234 567."),
            Triple("sv", "Mitt nummer är plus 46 70 123 45 67.", "Mitt nummer är +46 70 123 45 67."),
            Triple("uk", "Мій номер плюс 380 67 123 45 67.", "Мій номер +380 67 123 4567."),
            // #3503: written sign, glued trigger, or slash/hyphen grouping still converts.
            Triple("pl", "Razem +79.161.234.567 głosów.", "Razem +7 916 123 45 67 głosów."),
            Triple("pl", "Razem plus79161234567 głosów.", "Razem +7 916 123 45 67 głosów."),
            Triple("pl", "Razem plus 79/161/234/567 głosów.", "Razem +7 916 123 45 67 głosów."),
            Triple("pl", "Razem plus 79-161-234-567 głosów.", "Razem +7 916 123 45 67 głosów."),
        )
        for ((lang, input, expected) in cases) {
            assertEquals("$lang: $input", expected, signed(input, lang))
            assertEquals("idempotent $lang: $input", expected, signed(expected, lang))
        }

        val controls = listOf(
            "fr" to "Il y a plus de 30 personnes.",
            "fr" to "Mon portable est le 06 12 34 56 78.",
            "fr" to "Appelle le 33 6 12 34 56 78.",
            "es" to "Dos más tres son cinco: 2 más 3.",
            "it" to "Servono più 5 euro.",
            "pt" to "Precisamos de mais 1.000.000 reais.",
            "pt" to "São mais 1.000.000 de pessoas.",
            "fr" to "Il y a plus 1 000 000 d'habitants.",
            "es" to "Son más 2.500.000 personas.",
            "nl" to "Morgen wordt het plus 20 graden.",
            "nl" to "Reken uit: een plus 31 612 345 678.",
            "nl" to "Twee plus 31 612 345 678 is veel.",
            "pl" to "To kosztuje plus 48 501 234 567 PLN.",
            "sv" to "Det kostar plus 46 700 000 000 kronor.",
            "uk" to "Разом плюс 380 671 234 567 гривень.",
            // #3503 grouped counts after standalone spoken plus (including matching calling-code prefix without phone cue).
            "pl" to "Budżet podstawowy plus 48 501 234 567 na inwestycje.",
            "pl" to "Razem plus 79 161 234 567 głosów.",
            "pt" to "São mais 16 047 291 846 pessoas.",
            "fr" to "Il y a plus 16 047 291 846 d'habitants.",
            "nl" to "Dat zijn plus 79 161 234 567 stemmen.",
            // Spoken cardinal arithmetic operands in signed-only languages without full number grammars.
            "fr" to "Calcule deux plus 33142681523.",
            "fr" to "Calcule vingt-deux plus 33142681523.",
            "es" to "Suma tres más 34612345678.",
            "it" to "Calcola due più 390687708990.",
            "it" to "Calcola ventuno più 390687708990.",
            "it" to "Calcola novantanove più 390687708990.",
            "pt" to "Some dois mais 351912345678.",
            "pl" to "Dodaj dwa plus 48501234567.",
            "sv" to "Räkna två plus 46319876543.",
            "sv" to "Räkna tjugoett plus 46319876543.",
            "uk" to "Додай два плюс 380671234567.",
        )
        for ((lang, text) in controls) {
            assertEquals("$lang control: $text", text, signed(text, lang))
        }

        for (code in listOf("fr", "es", "it", "pt", "nl", "pl", "sv", "uk")) {
            assertNotNull(code, LanguagePhonePrefixRules.signedOnly(code))
        }
        for (code in listOf("de", "ru", "fi", "en")) {
            assertNull(code, LanguagePhonePrefixRules.signedOnly(code))
        }
    }

    @Test fun deterministicCleanupEndToEndWiresPhonesAndHomeRegion() {
        val options = CleanupOptions(removeFillers = false, spokenEmoji = false, spokenPunctuation = true)
        val de = DeterministicCleanup.apply(
            "Ruf plus 49 176 9087654 an Diktiere Punkt",
            options,
            CleanupLanguage.Known("de"),
            homeRegion = "DE",
        )
        assertEquals("Ruf +49 176 9087654 an.", de.text)
        assertTrue(de.spokenFinalFullStop)

        assertEquals(
            "Ruf mich unter 030 860800 an.",
            DeterministicCleanup.apply("Ruf mich unter 030 86 0800 an.", options, CleanupLanguage.Known("de"), homeRegion = "DE").text,
        )
        assertEquals(
            "Ruf mich unter 030 86 0800 an.",
            DeterministicCleanup.apply("Ruf mich unter 030 86 0800 an.", options, CleanupLanguage.Known("de"), homeRegion = null).text,
        )
        assertEquals(
            "Llámame al +34 612 34 56 78.",
            DeterministicCleanup.apply("Llámame al más 34612 34 56 78 Añade punto", options, CleanupLanguage.Known("es"), homeRegion = "ES").text,
        )
    }
}
