package com.envi.wispr.cleanup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome: anchored spoken clock idioms in German (`:`), Dutch (`.`), Spanish (`:`),
 * Italian (`:`), French (`h`), and Portuguese (`h`) convert to written times while preserving
 * anchors, punctuation, Unicode NFD/emoji, durations, fractions, quantities, and ambiguous
 * noon/midnight controls (#1677).
 */
class LanguageClockPassesTest {

    private val germanGrammar = LanguageNumberGrammar.german()
    private val germanPass = LanguageClockIdiomPass(
        germanGrammar,
        checkNotNull(LanguageClockIdiomRules.forLanguage("de")),
    )

    private fun runGerman(text: String): Pair<LanguageTextSnapshot, LanguageClockIdiomPass.Run> {
        val snap = LanguageTextSnapshot(text)
        val outcome = germanPass.propose(snap)
        check(outcome is LanguageClockIdiomPass.Outcome.Ran) { "German clock pass unavailable: $outcome" }
        return snap to outcome.run
    }

    private fun german(text: String): String {
        val (snap, run) = runGerman(text)
        return when (val out = LanguageTextEditor.apply(run.edits, snap)) {
            is LanguageEditOutcome.Applied -> out.text
            is LanguageEditOutcome.Refused -> error("editor refused: ${out.refusal}")
        }
    }

    private fun germanDispositions(text: String): List<LanguageClockIdiomPass.Disposition> =
        runGerman(text).second.candidates.map { it.disposition }

    private fun applyLang(text: String, code: String): String = LanguagePassCatalog.apply(text, code)

    @Test fun germanClockTemplatesAnchorsAndDigitHoursMatchMacParity() {
        val cases = listOf(
            "Wir kommen um halb sieben." to "Wir kommen um 6:30.",
            "Wir kommen um viertel nach vier." to "Wir kommen um 4:15.",
            "Der Zug fährt gegen halb zwei ab." to "Der Zug fährt gegen 1:30 ab.",
            "Der Zug fährt gegen halb zwölf ab." to "Der Zug fährt gegen 11:30 ab.",
            "Die Tür öffnet um viertel nach eins." to "Die Tür öffnet um 1:15.",
            "Die Tür öffnet um viertel nach elf." to "Die Tür öffnet um 11:15.",
            "Wir bleiben bis halb zehn hier." to "Wir bleiben bis 9:30 hier.",
            "Ab halb drei schließt es." to "Ab 2:30 schließt es.",
            "Er kommt für halb acht" to "Er kommt für 7:30",
            "Er kommt UM HALB ACHT" to "Er kommt UM 7:30",
            "Er kommt um halb  acht" to "Er kommt um 7:30",
            "Er kommt um halb\tacht" to "Er kommt um 7:30",
            "Er kommt um viertel  nach\tacht" to "Er kommt um 8:15",
            "Wir kommen um halb sieben Uhr an." to "Wir kommen um 6:30 Uhr an.",
            "Wir kommen (um halb sieben), ja." to "Wir kommen (um 6:30), ja.",
            "Wir treffen uns um viertel vor acht am Bahnhof." to "Wir treffen uns um 7:45 am Bahnhof.",
            "Der Zug fährt um Viertel vor 12 ab." to "Der Zug fährt um 11:45 ab.",
            "Wir essen um 5 nach 2 zu Mittag." to "Wir essen um 2:05 zu Mittag.",
            "Der Bus kommt um 10 nach 7." to "Der Bus kommt um 7:10.",
            "Treffen wir uns um 20 nach 3?" to "Treffen wir uns um 3:20?",
            "Das Kino fängt um 5 vor 8 an." to "Das Kino fängt um 7:55 an.",
            "Das Kino fängt um fünf vor acht an." to "Das Kino fängt um 7:55 an.",
            "Die Sitzung endet um 20 vor 5." to "Die Sitzung endet um 4:40.",
            "Wir kommen um 5 vor halb neun." to "Wir kommen um 8:25.",
            "Wir kommen um 5 nach halb 9." to "Wir kommen um 8:35.",
            "Das Spiel beginnt um 10 nach halb 8." to "Das Spiel beginnt um 7:40.",
            "Wir kommen um 5 nach 2 Uhr." to "Wir kommen um 2:05 Uhr.",
            "Wir kommen um 5 nach 2. Danach Kaffee." to "Wir kommen um 2:05. Danach Kaffee.",
            "Wir kommen um halb 8" to "Wir kommen um 7:30",
            "Wir kommen um halb 08 an" to "Wir kommen um 7:30 an",
            "Wir kommen gegen halb 12." to "Wir kommen gegen 11:30.",
            "Wir kommen (um halb 8), ja." to "Wir kommen (um 7:30), ja.",
            "Wir kommen um halb 8.) Danke" to "Wir kommen um 7:30.) Danke",
            "Wir sollten bishalb sechs fertig sein." to "Wir sollten bis 5:30 fertig sein.",
            "Wir kommen umhalb sieben." to "Wir kommen um 6:30.",
            "Wir kommen gegenhalb 8, ja." to "Wir kommen gegen 7:30, ja.",
            "Der Tisch ist fu\u0308rhalb acht reserviert." to "Der Tisch ist fu\u0308r 7:30 reserviert.",
            "Für Zoe\u0308 um halb zwo\u0308lf" to "Für Zoe\u0308 um 11:30",
            "\uD83D\uDCDE um halb sieben" to "\uD83D\uDCDE um 6:30",
            "Um halb sieben\r\nUm halb acht" to "Um 6:30\r\nUm 7:30",
        )
        for ((input, expected) in cases) {
            assertEquals(input, expected, german(input))
            assertEquals("idempotent: $input", expected, german(expected))
        }
    }

    @Test fun germanClockRefusalsControlsAndBoundsMatchMacParity() {
        assertEquals(
            listOf(LanguageClockIdiomPass.Disposition.Refused(LanguageClockIdiomPass.Refusal.AmbiguousClockFace)),
            germanDispositions("Wir treffen uns um halb eins."),
        )
        assertEquals(
            listOf(LanguageClockIdiomPass.Disposition.Refused(LanguageClockIdiomPass.Refusal.AmbiguousClockFace)),
            germanDispositions("Der Anruf kam um viertel nach zwölf."),
        )
        assertEquals(
            listOf(LanguageClockIdiomPass.Disposition.Refused(LanguageClockIdiomPass.Refusal.LiteralPhrase("ref-clock-002"))),
            germanDispositions("Das dauert eine halbe Stunde."),
        )
        assertEquals(
            listOf(LanguageClockIdiomPass.Disposition.Refused(LanguageClockIdiomPass.Refusal.LiteralPhrase("ref-clock-003"))),
            germanDispositions("Ein Viertel der Leute kam."),
        )
        assertEquals(
            listOf(LanguageClockIdiomPass.Disposition.Refused(LanguageClockIdiomPass.Refusal.LiteralPhrase("ref-clock-004"))),
            germanDispositions("Die Flasche ist halb voll."),
        )
        assertEquals(
            "Das Glas ist halb voll und wir kommen um 6:30.",
            german("Das Glas ist halb voll und wir kommen um halb sieben."),
        )
        assertEquals(
            listOf(LanguageClockIdiomPass.Disposition.Refused(LanguageClockIdiomPass.Refusal.NumberContinuationAfter)),
            germanDispositions("Wir kommen um halb sieben Uhr dreißig."),
        )
        assertEquals(
            listOf(LanguageClockIdiomPass.Disposition.Refused(LanguageClockIdiomPass.Refusal.NumberContinuationAfter)),
            germanDispositions("Wir kommen um halb sieben einund zwanzig Leute."),
        )
        assertEquals(
            listOf(LanguageClockIdiomPass.Disposition.Refused(LanguageClockIdiomPass.Refusal.MeasurementOrCurrencyTail)),
            germanDispositions("Wir füllen um halb sieben Uhr Euro ein."),
        )
        assertEquals(
            listOf(LanguageClockIdiomPass.Disposition.Refused(LanguageClockIdiomPass.Refusal.NounAfterMinuteIdiom)),
            germanDispositions("Die Punktzahl steigt um fünf nach drei weiteren Treffern."),
        )

        val unchanged = listOf(
            "Es ist halb sieben so",
            "Es ist um, halb sieben so",
            "Es ist um\nhalb sieben so",
            "Wir kommen um viertel drei.",
            "Wir kommen um dreiviertel vier.",
            "Wir treffen uns um halb 1.",
            "Der Anruf kam um viertel nach 12.",
            "Wir essen um 5 nach 12.",
            "Wir kommen um 5 vor 1.",
            "Wir kommen um 30 nach 2.",
            "Wir kommen um 20 vor halb 9.",
            "Wir warten um 5 nach 3 Minuten.",
            "Die Punktzahl steigt um fünf nach drei Treffern.",
            "Der Wert sinkt um 5 nach 3 Runden.",
            "Deshalb sieben Leute.",
            "Innerhalb acht Tagen.",
            "Wir kommen (umhalb sieben).",
            "Wir kommen um halb 8:30.",
            "Wir kommen um halb \uFF18.",
        )
        for (text in unchanged) {
            assertEquals(text, text, german(text))
        }

        // Bounded 128 UTF-16 span limit & 64-entry diagnostic cap.
        val exact128 = "Wir kommen um halb" + " ".repeat(118) + "sieben an."
        val over129 = "Wir kommen um halb" + " ".repeat(119) + "sieben an."
        assertEquals("Wir kommen um 6:30 an.", german(exact128))
        assertEquals(over129, german(over129))
        val many = "Wir kommen um halb sieben oder ".repeat(70)
        val (_, bounded) = runGerman(many)
        assertEquals(70, bounded.edits.size)
        assertEquals(LanguageClockIdiomPass.Run.DIAGNOSTIC_LIMIT, bounded.candidates.size)
        assertTrue(bounded.candidatesTruncated)
    }

    @Test fun dutchClockIdiomsAndControlsMatchMacParity() {
        val cases = listOf(
            "Het is kwart over tien en ik ga nu naar huis rijden." to "Het is 10.15 en ik ga nu naar huis rijden.",
            "Het is nu 10 voor 11." to "Het is nu 10.50.",
            "Het is nu tien voor elf." to "Het is nu 10.50.",
            "Het is nu kwart voor negen." to "Het is nu 8.45.",
            "En ik heb die om half twee." to "En ik heb die om 1.30.",
            "Oké, het is nu 10 voor half 2 en dat betekent" to "Oké, het is nu 1.20 en dat betekent",
            "Oké, het is inmiddels tien voor zes avonds." to "Oké, het is inmiddels 5.50 avonds.",
            "Ok, is inmiddels tien voor zes avonds." to "Ok, is inmiddels 5.50 avonds.",
            "En misschien van kort of 10 tot half 4." to "En misschien van kort of 10 tot 3.30.",
            "Ik kom om kwart voor acht." to "Ik kom om 7.45.",
            "Het is kwart over tien En dan" to "Het is 10.15 En dan",
            "We spreken af om kwart over een." to "We spreken af om 1.15.",
            "Ik heb om half drie een afspraak." to "Ik heb om 2.30 een afspraak.",
            "Het is vijfentwintig over drie." to "Het is 3.25.",
        )
        for ((input, expected) in cases) {
            assertEquals(input, expected, applyLang(input, "nl"))
            assertEquals("idempotent: $input", expected, applyLang(expected, "nl"))
        }

        val unchanged = listOf(
            "Het is vijf voor twaalf voor het klimaat.",
            "Het is 5 voor 12.",
            "We vertrekken om tien voor twaalf.",
            "Een half uur later.",
            "Het glas is half vol.",
            "We zien elkaar om 5 over een week.",
            "We zien elkaar om 5 over 1 week.",
            "Het kost om 5 voor 3 euro.",
            "We eten om half een.",
            "Het was om 5 over 3 tweeëntwintig.",
            "Tien over drie was de beste tijd.",
            "We zien elkaar om 8.30 uur.",
        )
        for (text in unchanged) {
            assertEquals(text, text, applyLang(text, "nl"))
        }
    }

    @Test fun hourFirstClocksInSpanishItalianPortugueseAndFrenchMatchMacParity() {
        val cases = listOf(
            Triple("es", "La reunión empieza a las siete y media de la tarde.", "La reunión empieza a las 7:30 de la tarde."),
            Triple("es", "Nos vemos a las 8 y cuarto de la mañana.", "Nos vemos a las 8:15 de la mañana."),
            Triple("es", "El tren sale a las 9 menos cuarto.", "El tren sale a las 8:45."),
            Triple("es", "La consulta termina a la una y media.", "La consulta termina a la 1:30."),
            Triple("es", "Recógeme a las 10 menos 20.", "Recógeme a las 9:40."),
            Triple("es", "En Lima quedamos a un cuarto para las 8.", "En Lima quedamos a las 7:45."),
            Triple("es", "En México salimos a 20 para las 6.", "En México salimos a las 5:40."),
            Triple("es", "Son las 3 y media.", "Son las 3:30."),
            Triple("it", "Ci vediamo alle 7 e mezza!", "Ci vediamo alle 7:30!"),
            Triple("it", "Il treno parte alle otto e mezzo.", "Il treno parte alle 8:30."),
            Triple("it", "La riunione comincia alle 9 e un quarto.", "La riunione comincia alle 9:15."),
            Triple("it", "Passo da te alle 10 e 3 quarti.", "Passo da te alle 10:45."),
            Triple("it", "Passo da te alle 10 e tre quarti.", "Passo da te alle 10:45."),
            Triple("it", "Il negozio chiude alle 6 meno un quarto.", "Il negozio chiude alle 5:45."),
            Triple("it", "Arrivo alle 4 meno 5.", "Arrivo alle 3:55."),
            Triple("it", "Pranziamo all'una e mezza.", "Pranziamo all'1:30."),
            Triple("it", "La consegna è prevista per mezzogiorno e un quarto.", "La consegna è prevista per 12:15."),
            Triple("it", "Il film finisce a mezzanotte e mezzo.", "Il film finisce a 0:30."),
            Triple("pt", "A reunião começa às sete e meia.", "A reunião começa às 7h30."),
            Triple("pt", "A consulta ficou marcada para as 10 e 1 quarto.", "A consulta ficou marcada para as 10h15."),
            Triple("pt", "Chego às 9 menos um quarto.", "Chego às 8h45."),
            Triple("pt", "Encontramos-nos às 3 menos 10.", "Encontramos-nos às 2h50."),
            Triple("pt", "O autocarro passa às 20 para as 4.", "O autocarro passa às 3h40."),
            Triple("pt", "O autocarro passa às 20 para às 4.", "O autocarro passa às 3h40."),
            Triple("pt", "O almoço começa à uma e meia.", "O almoço começa à 1h30."),
            Triple("fr", "Je passerai vers 8h moins le quart.", "Je passerai vers 7h45."),
            Triple("fr", "Je passerai vers 8 heures moins le quart.", "Je passerai vers 7h45."),
            Triple("fr", "Le rendez-vous est à 10h moins 10.", "Le rendez-vous est à 9h50."),
            Triple("fr", "Nous déjeunerons à midi et quart.", "Nous déjeunerons à 12h15."),
            Triple("fr", "Le dernier bus passe à minuit et demi.", "Le dernier bus passe à 0h30."),
            Triple("fr", "On se retrouve à sept heures et demie devant la gare.", "On se retrouve à 7h30 devant la gare."),
        )
        for ((lang, input, expected) in cases) {
            assertEquals("$lang: $input", expected, applyLang(input, lang))
            assertEquals("idempotent $lang: $input", expected, applyLang(expected, lang))
        }

        val controls = listOf(
            "es" to "Envía el aviso a las 6 y 10 de la lista.",
            "es" to "La clase empieza a las 6 y 10.",
            "it" to "Rispondi alle 5 e 10 del questionario.",
            "pt" to "Distribui 20 para as 4 e guarda o resto.",
            "pt" to "O filme começa a um quarto para as 10.",
            "fr" to "Réserve une table pour une heure et demie.",
            "fr" to "Je passerai vers 8 moins le quart.",
            "es" to "Quedamos a la una menos cuarto.",
            "es" to "Son las 3 y media 4 veces.",
            "es" to "Cuesta a las 3 y media euros.",
            "es" to "A las 9, menos cuarto.",
            "fr" to "On se retrouve à 10h moins 10 minutes.",
            "es" to "Nos vemos a las 10 menos 20 minutos.",
            "it" to "Ci vediamo alle 4 meno 5 minuti.",
            "es" to "Nos vemos a las 8 y (un cuarto.",
            "es" to "Nos vemos a las 10 menos (20).",
        )
        for ((lang, text) in controls) {
            assertEquals("$lang control: $text", text, applyLang(text, lang))
        }
        for (code in listOf("fr", "es", "it", "pt")) {
            assertNotNull(code, LanguageHourFirstClockRules.forLanguage(code))
        }
        for (code in listOf("de", "nl", "pl", "en")) {
            assertNull(code, LanguageHourFirstClockRules.forLanguage(code))
        }
    }

    @Test fun deterministicCleanupCombinesClockPassesWithStartWordPunctuationAndCasualMode() {
        val options = CleanupOptions(removeFillers = false, spokenEmoji = false, spokenPunctuation = true)

        val de = DeterministicCleanup.apply(
            "Wir treffen uns um halb sieben Diktiere Punkt",
            options,
            CleanupLanguage.Known("de"),
        )
        assertEquals("Wir treffen uns um 6:30.", de.text)
        assertTrue(de.spokenFinalFullStop)
        assertEquals(
            "Wir treffen uns um 6:30.",
            CasualEnding.applyWithProvenance(de.text, casualMode = true, languageCode = "de", spokenFinalFullStop = de.spokenFinalFullStop),
        )

        val es = DeterministicCleanup.apply(
            "Nos vemos a las 8 y cuarto Añade punto",
            options,
            CleanupLanguage.Known("es"),
        )
        assertEquals("Nos vemos a las 8:15.", es.text)
        assertTrue(es.spokenFinalFullStop)

        val deEngineDot = DeterministicCleanup.apply(
            "Wir treffen uns um halb 8. Diktiere Punkt",
            options,
            CleanupLanguage.Known("de"),
        )
        assertEquals("Wir treffen uns um 7:30.", deEngineDot.text)
        assertTrue(deEngineDot.spokenFinalFullStop)

        // Unsupported languages stay unaffected.
        assertFalse(DeterministicCleanup.apply("um halb sieben", options, CleanupLanguage.Known("fi")).changed)
    }
}
