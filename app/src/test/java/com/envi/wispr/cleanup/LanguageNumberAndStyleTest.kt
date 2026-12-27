package com.envi.wispr.cleanup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome: German written number style (`48 Prozent` -> `48%`, dotted 5-digit postcodes
 * after street+house or `PLZ`/`Postleitzahl` before a capitalized city) and German/Dutch complete-span
 * number grammars match macOS parity without corrupting counts, money, dates, or articles (#1677).
 */
class LanguageNumberAndStyleTest {

    private val stylePass = LanguageNumberStylePass(LanguageNumberStyleRules.german())

    private fun styled(text: String): String {
        val snapshot = LanguageTextSnapshot(text)
        return when (val outcome = LanguageTextEditor.apply(stylePass.propose(snapshot), snapshot)) {
            is LanguageEditOutcome.Applied -> outcome.text
            is LanguageEditOutcome.Refused -> error("editor refused pass edit: ${outcome.refusal}")
        }
    }

    @Test fun germanPercentWordMatchesMacParity() {
        val cases = listOf(
            "Die Zustimmung sank auf 48 Prozent." to "Die Zustimmung sank auf 48%.",
            "Die Quote liegt bei 3,5 Prozent." to "Die Quote liegt bei 3,5%.",
            "Also 33 Prozent, fehlt noch." to "Also 33%, fehlt noch.",
            "Rund 1.200 Prozent mehr." to "Rund 1.200% mehr.",
            "(12 Prozent)" to "(12%)",
        )
        for ((input, expected) in cases) {
            assertEquals(input, expected, styled(input))
        }
        val unchanged = listOf(
            "Die Zustimmung lag bei achtundvierzig Prozent.",
            "Das sind 48%.",
            "Es gab 48, Prozent.",
            "Ein Prozentsatz von 48 ist hoch.",
            "Version 2.5.0 Prozent",
            "Der Wert 48\nProzent",
        )
        for (text in unchanged) {
            assertEquals(text, text, styled(text))
        }
    }

    @Test fun germanDottedPostcodesMatchMacParity() {
        val cases = listOf(
            "Meine Adresse ist Hauptstraße 12 10.115 Berlin." to "Meine Adresse ist Hauptstraße 12 10115 Berlin.",
            "Hauptstraße 12, 10.115 Berlin" to "Hauptstraße 12, 10115 Berlin",
            "Postleitzahl 50.667 Köln." to "Postleitzahl 50667 Köln.",
            "PLZ: 10.115 Berlin" to "PLZ: 10115 Berlin",
            "Hauptstr. 12 10.115 Berlin" to "Hauptstr. 12 10115 Berlin",
            "Die PLZ 80.331 München, bitte." to "Die PLZ 80331 München, bitte.",
            "Lindenallee 5a 01.067 Dresden" to "Lindenallee 5a 01067 Dresden",
        )
        for ((input, expected) in cases) {
            assertEquals(input, expected, styled(input))
        }
        val unchanged = listOf(
            "Die Stadt hat 10.115 Einwohner.",
            "Hauptstraße 12 10.115 einwohner",
            "Wir zählen 50.667 Besucher.",
            "Am 05.05.2024 Berlin",
            "Hauptstraße 10.115 Berlin",
            "Haus 12 10.115 Berlin",
            "Postleitzahl 150.667 Köln",
            "Postleitzahl 10115 Berlin",
            // Sentence boundaries and currency/unit tails must never lose grouping dots.
            "Sie belegte Platz 12. 10.115 Zuschauer waren im Stadion.",
            "Bitte prüfe die PLZ. 10.115 Adressen sind noch offen.",
            "Die Kosten betragen je Postleitzahl 12.345 Euro.",
            "Die Kosten betragen je Postleitzahl 12.345 Schweizer Franken.",
            "Die Kosten betragen je Postleitzahl 12.345 US Dollar.",
            "Wir verwenden das Feld PLZ 10.115. Berlin ist der nächste Standort.",
        )
        for (text in unchanged) {
            assertEquals(text, text, styled(text))
        }
    }

    @Test fun numberStyleIsIdempotentAndWiredThroughDeterministicCleanup() {
        val once = styled("Hauptstraße 12 10.115 Berlin, 48 Prozent.")
        assertEquals("Hauptstraße 12 10115 Berlin, 48%.", once)
        assertTrue(stylePass.propose(LanguageTextSnapshot(once)).isEmpty())

        for (text in listOf("Das kostet 19,99 Euro.", "Am 3. Oktober 2026.", "Es waren 1.200.000 Besucher.")) {
            assertTrue(text, stylePass.propose(LanguageTextSnapshot(text)).isEmpty())
        }

        // End-to-end through DeterministicCleanup on German vs French (French must not trigger German number style).
        val options = CleanupOptions(removeFillers = false, spokenEmoji = false, spokenPunctuation = true)
        assertEquals(
            "Hauptstraße 12 10115 Berlin, 48%.",
            DeterministicCleanup.apply("Hauptstraße 12 10.115 Berlin, 48 Prozent Diktiere Punkt", options, CleanupLanguage.Known("de")).text,
        )
        // German percentages + recognizer marks + spoken punctuation must emit a single mark (no 48%.. / 48%,, / 48%??).
        assertEquals(
            "Die Quote beträgt 48%.",
            DeterministicCleanup.apply("Die Quote beträgt 48 Prozent. Diktiere Punkt", options, CleanupLanguage.Known("de")).text,
        )
        assertEquals(
            "Die Quote beträgt 48%, weiter",
            DeterministicCleanup.apply("Die Quote beträgt 48 Prozent, Diktiere Komma weiter", options, CleanupLanguage.Known("de")).text,
        )
        assertEquals(
            "Die Quote beträgt 48%?",
            DeterministicCleanup.apply("Die Quote beträgt 48 Prozent? Diktiere Fragezeichen", options, CleanupLanguage.Known("de")).text,
        )
        assertEquals(
            "48 Prozent",
            DeterministicCleanup.apply("48 Prozent", options, CleanupLanguage.Known("fr")).text,
        )
    }

    @Test fun germanGrammarAndParserCoverCardinalsOrdinalsAndClockHours() {
        val parser = LanguageNumberParser(LanguageNumberGrammar.german())
        fun parseValue(kind: LanguageNumberKind, text: String): Int? {
            val snap = LanguageTextSnapshot(text)
            val res = parser.parse(kind, snap, Utf16Range(0, snap.utf16Length))
            return (res as? LanguageNumberResult.Parsed)?.number?.value
        }

        assertEquals(0, parseValue(LanguageNumberKind.CARDINAL, "null"))
        assertEquals(1, parseValue(LanguageNumberKind.CARDINAL, "eins"))
        assertEquals(21, parseValue(LanguageNumberKind.CARDINAL, "einundzwanzig"))
        assertEquals(21, parseValue(LanguageNumberKind.CARDINAL, "ein und zwanzig"))
        assertEquals(99, parseValue(LanguageNumberKind.CARDINAL, "neunundneunzig"))
        // Article forms are refused standalone.
        assertEquals(
            LanguageNumberResult.Refused(LanguageNumberRefusal.ARTICLE_FORM),
            parser.parse(LanguageNumberKind.CARDINAL, LanguageTextSnapshot("ein"), Utf16Range(0, 3)),
        )
        assertEquals(
            LanguageNumberResult.Refused(LanguageNumberRefusal.ARTICLE_FORM),
            parser.parse(LanguageNumberKind.CARDINAL, LanguageTextSnapshot("eine"), Utf16Range(0, 4)),
        )
        // Ordinals 1..31 in base, -n, -r forms; -s/-m refused.
        assertEquals(1, parseValue(LanguageNumberKind.ORDINAL, "erste"))
        assertEquals(1, parseValue(LanguageNumberKind.ORDINAL, "ersten"))
        assertEquals(1, parseValue(LanguageNumberKind.ORDINAL, "erster"))
        assertEquals(21, parseValue(LanguageNumberKind.ORDINAL, "einundzwanzigsten"))
        assertEquals(31, parseValue(LanguageNumberKind.ORDINAL, "ein und dreißigste"))
        assertNull(parseValue(LanguageNumberKind.ORDINAL, "erstes"))
        assertNull(parseValue(LanguageNumberKind.ORDINAL, "erstem"))
        // Clock hours 1..12 (spelled or 1..2 ASCII digits; NFD preserved).
        assertEquals(8, parseValue(LanguageNumberKind.CLOCK_HOUR, "08"))
        assertEquals(12, parseValue(LanguageNumberKind.CLOCK_HOUR, "zwo\u0308lf"))
        assertNull(parseValue(LanguageNumberKind.CLOCK_HOUR, "13"))
        assertNull(parseValue(LanguageNumberKind.CLOCK_HOUR, "0"))
        assertNull(parseValue(LanguageNumberKind.CLOCK_HOUR, "\uFF18"))
    }

    @Test fun dutchGrammarCoversCardinals0To99WithNfdAndJoints() {
        val parser = LanguageNumberParser(LanguageNumberGrammar.dutch())
        fun parseValue(text: String): Int? {
            val snap = LanguageTextSnapshot(text)
            val res = parser.parse(LanguageNumberKind.CARDINAL, snap, Utf16Range(0, snap.utf16Length))
            return (res as? LanguageNumberResult.Parsed)?.number?.value
        }
        val cases = listOf(
            "nul" to 0, "een" to 1, "één" to 1, "twaalf" to 12, "negentien" to 19, "twintig" to 20,
            "eenentwintig" to 21, "tweeëntwintig" to 22, "drieëntwintig" to 23, "vijfenvijftig" to 55,
            "negenenvijftig" to 59, "twee\u0065\u0308ntwintig" to 22, "tweeën twintig" to 22,
        )
        for ((text, expected) in cases) {
            assertEquals(text, expected, parseValue(text))
        }
        for (bad in listOf("twee en twintig", "tweeentwintig", "honderd", "eerste", "vijf komma vijf")) {
            assertNull(bad, parseValue(bad))
        }
    }
}
