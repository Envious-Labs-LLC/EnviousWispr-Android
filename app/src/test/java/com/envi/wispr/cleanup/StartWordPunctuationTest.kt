package com.envi.wispr.cleanup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome: non-English speakers using spoken punctuation behind their language's default
 * start word (de, fr, es, it, pl, ru, pt) get marks, breaks, symbols, capitalization, and
 * Casual-mode final-full-stop provenance without corrupting ordinary prose (#2450, #3594, #3738, #5065, #1677).
 */
class StartWordPunctuationTest {

    private fun apply(
        text: String,
        language: String = "de",
        start: String? = null,
        sentinels: List<String> = emptyList(),
    ): StartWordPunctuationResult = StartWordPunctuation.apply(
        text = text,
        language = language,
        startWord = start ?: SpokenPunctuationRules.defaultStartWord(language).orEmpty(),
        protectedSentinels = sentinels,
    )

    private fun text(input: String, language: String = "de"): String = apply(input, language).text
    private fun codePoints(value: String): List<Int> = value.codePoints().toArray().toList()

    @Test fun germanMarksBreaksAndCaseVariants() {
        val rows = listOf(
            "wir treffen uns morgen Diktiere Punkt das Wetter ist gut" to "wir treffen uns morgen. Das Wetter ist gut",
            "wir treffen uns morgen Diktiere Komma das Wetter ist gut" to "wir treffen uns morgen, das Wetter ist gut",
            "ist das gut Diktiere Fragezeichen" to "ist das gut?",
            "das ist gut Diktiere Ausrufezeichen" to "das ist gut!",
            "hier kommt Diktiere Doppelpunkt der Rest" to "hier kommt: der Rest",
            "erstens Diktiere Semikolon zweitens" to "erstens; zweitens",
            "erstens Diktiere Strichpunkt zweitens" to "erstens; zweitens",
            "alpha Diktiere neue Zeile beta" to "alpha\nBeta",
            "alpha Diktiere neuer Absatz beta" to "alpha\n\nBeta",
            "alpha Diktiere neuen Absatz beta" to "alpha\n\nBeta",
            "alpha Diktiere Neuabsatz beta" to "alpha\n\nBeta",
            "alpha DIKTIERE PUNKT beta" to "alpha. Beta",
            "alpha diktiere punkt beta" to "alpha. Beta",
            "alpha dIkTiErE KoMmA beta" to "alpha, beta",
        )
        for ((input, expected) in rows) {
            assertEquals(input, expected, text(input, "de"))
        }
    }

    @Test fun frenchSpanishAndItalianLongestFormFirst() {
        val rows = listOf(
            Triple("fr", "c'est fini Place point", "c'est fini."),
            Triple("fr", "voulez-vous venir Place point d'interrogation", "voulez-vous venir?"),
            Triple("fr", "voulez-vous venir Place point d\u2019interrogation", "voulez-vous venir?"),
            Triple("fr", "quelle surprise Place point d'exclamation", "quelle surprise!"),
            Triple("fr", "un deux Place point-virgule trois", "un deux; trois"),
            Triple("fr", "un deux Place virgule trois", "un deux, trois"),
            Triple("fr", "voici la liste Place deux points les voici", "voici la liste: les voici"),
            Triple("fr", "alpha Place nouvelle ligne beta", "alpha\nBeta"),
            Triple("fr", "alpha Place à la ligne beta", "alpha\nBeta"),
            Triple("fr", "alpha Place nouveau paragraphe beta", "alpha\n\nBeta"),
            Triple("es", "hola Añade punto y coma adiós", "hola; adiós"),
            Triple("es", "hola Añade punto adiós", "hola. Adiós"),
            Triple("es", "hola Añade coma adiós", "hola, adiós"),
            Triple("es", "mira esto Añade dos puntos aquí", "mira esto: aquí"),
            Triple("es", "quién es Añade signo de interrogación", "quién es?"),
            Triple("es", "qué bien Añade signo de exclamación", "qué bien!"),
            Triple("es", "alpha Añade nueva línea beta", "alpha\nBeta"),
            Triple("es", "alpha Añade nuevo párrafo beta", "alpha\n\nBeta"),
            Triple("it", "ciao Metti punto e virgola dopo", "ciao; dopo"),
            Triple("it", "ciao Metti punto dopo", "ciao. Dopo"),
            Triple("it", "ciao Metti virgola dopo", "ciao, dopo"),
            Triple("it", "guarda Metti due punti ecco", "guarda: ecco"),
            Triple("it", "come stai Metti punto interrogativo", "come stai?"),
            Triple("it", "che bello Metti punto esclamativo", "che bello!"),
            Triple("it", "alpha Metti nuova riga beta", "alpha\nBeta"),
            Triple("it", "alpha Metti nuovo paragrafo beta", "alpha\n\nBeta"),
        )
        for ((lang, input, expected) in rows) {
            assertEquals("$lang: $input", expected, text(input, lang))
        }
    }

    @Test fun polishRussianAndPortugueseCommandsAndSymbols() {
        val rows = listOf(
            Triple("pl", "koniec Dyktuj kropka dalej Dyktuj kropkę i", "koniec. Dalej. I"),
            Triple("pl", "raz Dyktuj przecinek dwa Dyktuj średnik trzy Dyktuj dwukropek cztery", "raz, dwa; trzy: cztery"),
            Triple("pl", "jak Dyktuj znak zapytania super Dyktuj wykrzyknik", "jak? Super!"),
            Triple("pl", "a Dyktuj nowy wiersz b Dyktuj nową linię c Dyktuj nowy akapit d", "a\nB\nC\n\nD"),
            Triple("pl", "raz Dyktuj otwórz nawias dwa Dyktuj zamknij nawias", "raz (dwa)"),
            Triple("ru", "конец Вставить точка дальше Вставить точку и", "конец. Дальше. И"),
            Triple("ru", "раз Вставить запятая два Вставить запятую три Вставить двоеточие четыре", "раз, два, три: четыре"),
            Triple("ru", "раз Вставить точка с запятой два Вставить точку с запятой три", "раз; два; три"),
            Triple("ru", "как Вставить вопросительный знак отлично Вставить восклицательный знак", "как? Отлично!"),
            Triple("ru", "а Вставить новая строка б Вставить новую строку в Вставить новый абзац г", "а\nБ\nВ\n\nГ"),
            Triple("ru", "раз Вставить открыть скобку два Вставить закрыть скобку", "раз (два)"),
            Triple("pt", "acabou Escreva ponto final depois Escreva ponto fim", "acabou. Depois. Fim"),
            Triple("pt", "um Escreva vírgula dois Escreva ponto e vírgula três Escreva dois pontos quatro", "um, dois; três: quatro"),
            Triple("pt", "tudo bem Escreva ponto de interrogação que bom Escreva ponto de exclamação", "tudo bem? Que bom!"),
            Triple("pt", "a Escreva nova linha b Escreva novo parágrafo c", "a\nB\n\nC"),
            Triple("pt", "ele disse Escreva abrir aspas sim Escreva fechar aspas", "ele disse \u201Csim\u201D"),
            Triple("pt", "um Escreva abrir parênteses dois Escreva fechar parênteses", "um (dois)"),
        )
        for ((lang, input, expected) in rows) {
            assertEquals("$lang: $input", expected, text(input, lang))
        }
    }

    @Test fun portugueseHyphenatedStartWordJoinMatchesMacParity() {
        data class Row(
            val lang: String,
            val start: String,
            val input: String,
            val expected: String,
            val fired: Int,
            val finalStop: Boolean,
        )
        val rows = listOf(
            Row("pt-BR", "Escreva", "Isto é um exemplo escreva-vírgula e este é o segundo escreva-ponto.", "Isto é um exemplo, e este é o segundo.", 2, true),
            Row("pt", "ESCREVA", "Foi Escreva\u2010ponto de interrogação mesmo", "Foi? Mesmo", 1, false),
            Row("pt", "Escreva", "a Escreva-ponto-e-vírgula b Escreva-ponto e vírgula c", "a; b; c", 2, false),
            Row("pt", "Escreva", "um Escreva-ponto finalmente", "um. Finalmente", 1, false),
            Row("pt", "Escreva", "Escreva-me no meu-escreva-ponto Escreva-ponto final-extra", "Escreva-me no meu-escreva-ponto Escreva-ponto final-extra", 0, false),
            Row("pt", "Escreva", "já escreva-vírgula escreva-ponto e vírgula\u2011extra", "já, escreva-ponto e vírgula\u2011extra", 1, false),
            Row("pt", "Escreva", "um Escreva-abrir aspas oi Escreva-fechar aspas Escreva-ponto. Escreva-ponto.", "um \u201Coi\u201D.", 3, true),
            Row("pt", "Escreva", "Veja https://escreva-ponto.com e x+escreva-ponto@exemplo.pt", "Veja https://escreva-ponto.com e x+escreva-ponto@exemplo.pt", 0, false),
            Row("pt", "Escreva", "/tmp/escreva-ponto.txt Escreva-ponto final.com", "/tmp/escreva-ponto.txt Escreva-ponto final.com", 0, false),
            Row("pt", "Escreva", "Ela diz \u201CEscreva-ponto\u201D.", "Ela diz \u201C.\u201D.", 1, false),
            Row("pt", "meio", "Suba um meio-ponto. Agora meio ponto", "Suba um meio-ponto. Agora.", 1, true),
            Row("pt", "ponto-e", "Use o ponto-e-vírgula para separar as opções", "Use o ponto-e-vírgula para separar as opções", 0, false),
            Row("de", "Diktiere", "um Diktiere-Punkt", "um Diktiere-Punkt", 0, false),
            Row("pt", "", "um Escreva-ponto", "um Escreva-.", 1, true),
        )
        for (row in rows) {
            val result = apply(row.input, row.lang, start = row.start)
            assertEquals("text for ${row.input}", row.expected, result.text)
            assertEquals("fired for ${row.input}", row.fired, result.rulesFired)
            assertEquals("finalStop for ${row.input}", row.finalStop, result.spokenFinalFullStop)
            assertEquals(
                "hasStartWordCommand for ${row.input}",
                row.start.isNotEmpty() && row.fired > 0,
                StartWordPunctuation.hasStartWordCommand(row.input, row.lang, row.start),
            )
        }
    }

    @Test fun ordinaryUseAndNearMissesNeverConvert() {
        for (language in SpokenPunctuationRules.supportedLanguages) {
            val forms = checkNotNull(SpokenPunctuationRules.spokenForms(language))
            assertTrue(forms.isNotEmpty())
            for (form in forms) {
                val sentence = "wir sagen $form und dann weiter"
                val result = apply(sentence, language)
                assertEquals("$language form=$form", sentence, result.text)
                assertEquals("$language form=$form fired", 0, result.rulesFired)
            }
        }
        val nearMisses = listOf(
            "Zeitpunkt",
            "der Standpunkt ist klar",
            "ein Schwerpunkt der Arbeit",
            "am Fußpunkt der Säule",
            "Punkt für Punkt gehen wir vor",
            "das ist der springende Punkt",
            "wir kommen auf den Punkt",
            "es kostet drei Komma fünf Prozent",
            "Rediktiere Punkt",
            "Diktieren Punkt",
            "Diktiere mir bitte einen Brief",
            "Diktiere Punktuation",
            "das ist ein Punkt Diktiere",
            "Diktiere",
            "",
            "Die linke Klammer ist kaputt",
            "alpha Diktiere\nPunkt beta",
            "alpha Diktiere\r\nPunkt beta",
        )
        for (input in nearMisses) {
            val result = apply(input, "de")
            assertEquals("near miss: $input", input, result.text)
            assertEquals(0, result.rulesFired)
        }
    }

    @Test fun recognizerMarksWhitespaceAndCapitalizationMatchMacParity() {
        val markCases = listOf(
            Triple("de", "Das ist gut Diktiere Punkt. Es geht weiter", "Das ist gut. Es geht weiter"),
            Triple("de", "alpha Diktiere Komma, und beta", "alpha, und beta"),
            Triple("de", "alpha Diktiere Neuer Absatz. Hallo", "alpha\n\nHallo"),
            Triple("de", "alpha Diktiere Punkt.", "alpha."),
            Triple("de", "Wie geht es dir? Diktiere Fragezeichen.", "Wie geht es dir?"),
            Triple("de", "Das ist toll! Diktiere Ausrufezeichen.", "Das ist toll!"),
            Triple("de", "Wie geht es dir Diktiere Fragezeichen?", "Wie geht es dir?"),
            Triple("de", "Toll Diktiere Ausrufezeichen!", "Toll!"),
            Triple("de", "Hallo, Diktiere Komma wie geht es dir", "Hallo, wie geht es dir"),
            Triple("de", "Es kostet 5. Diktiere Punkt", "Es kostet 5."),
            Triple("de", "z.B. Diktiere Komma weiter", "z.B., weiter"),
            Triple("de", "1. Diktiere Komma weiter", "1., weiter"),
            Triple("de", "3.14 Diktiere Punkt", "3.14."),
            Triple("de", "Das ist toll. Diktiere Ausrufezeichen.", "Das ist toll!"),
            Triple("de", "Wie geht es dir. Diktiere Fragezeichen", "Wie geht es dir?"),
            Triple("de", "Erste Zeile. Diktiere neue Zeile zweite", "Erste Zeile.\nZweite"),
            Triple("de", "Moment\u2026 Diktiere Punkt", "Moment\u2026."),
            Triple("de", "Wirklich?! Diktiere Punkt", "Wirklich?!."),
            Triple("de", "alpha Diktiere Komma Diktiere Punkt beta", "alpha,. Beta"),
            Triple("de", "alpha Diktiere Punkt Diktiere Punkt beta", "alpha.. Beta"),
            Triple("de", "alpha Diktiere Punkt. Diktiere Punkt. beta", "alpha. Beta"),
            Triple("de", "alpha Diktiere Punkt.com", "alpha..com"),
            Triple("de", "alpha\tDiktiere\u00A0Punkt beta", "alpha. Beta"),
            Triple("de", "alpha   Diktiere    Komma   beta", "alpha,   beta"),
            Triple("de", "alpha\nDiktiere Punkt beta", "alpha\n. Beta"),
            Triple("de", "alpha Diktiere neue Zeile Diktiere Punkt beta", "alpha\n. Beta"),
            Triple("de", "- item eins Diktiere Punkt\n- item zwei", "- item eins.\n- item zwei"),
            Triple("de", "    code Diktiere Komma weiter", "    code, weiter"),
            Triple("de", "alpha Diktiere Komma beta gamma. delta", "alpha, beta gamma. delta"),
            Triple("de", "alpha Diktiere Punkt beta gamma. delta", "alpha. Beta gamma. delta"),
            Triple("de", "alpha Diktiere Punkt 42 beta", "alpha. 42 beta"),
            Triple("de", "alpha Diktiere Punkt «beta»", "alpha. «Beta»"),
            Triple("de", "alpha Diktiere Punkt\nbeta", "alpha.\nBeta"),
            Triple("de", "alpha Diktiere Punkt ßeta", "alpha. SSeta"),
            Triple("fr", "Comment ça va ? Place point d'interrogation", "Comment ça va?"),
            Triple("fr", "Comment ça va Place point d'interrogation ?", "Comment ça va?"),
            Triple("fr", "Comment ça va\u00A0? Place point d'interrogation", "Comment ça va?"),
            Triple("fr", "Comment ça va\u202F? Place point d'interrogation", "Comment ça va?"),
            Triple("fr", "Comment ça va Place point d'interrogation\u00A0?", "Comment ça va?"),
            Triple("fr", "C'est super Place point d'exclamation\u202F!", "C'est super!"),
            Triple("fr", "C'est super Place point d'exclamation !", "C'est super!"),
            Triple("es", "¿Cómo estás? Añade signo de interrogación.", "¿Cómo estás?"),
            Triple("es", "alpha Añade punto ¿cómo", "alpha. ¿Cómo"),
            Triple("es", "alpha Añade punto élite", "alpha. Élite"),
            Triple("it", "Come stai? Metti punto interrogativo", "Come stai?"),
        )
        for ((lang, input, expected) in markCases) {
            assertEquals("$lang: $input", expected, text(input, lang))
        }
    }

    @Test fun symbolsGuillemetsAndSpacingMatchMacParity() {
        assertEquals(
            "Wir treffen uns (am Dienstag)",
            text("Wir treffen uns Diktiere linke Klammer am Dienstag Diktiere rechte Klammer", "de"),
        )
        assertEquals(
            "Er sagte \u201Ehallo\u201C",
            text("Er sagte Diktiere Anführungszeichen unten hallo Diktiere Anführungszeichen oben", "de"),
        )
        assertEquals("E-Mail", text("E Diktiere Bindestrich Mail", "de"))
        assertEquals("Und dann\u2026", text("Und dann Diktiere Auslassungspunkte", "de"))
        assertEquals(
            "Gut. (Beta)",
            text("Gut Diktiere Punkt Diktiere linke Klammer beta Diktiere rechte Klammer", "de"),
        )
        assertEquals("Fertig.).", text("Fertig Diktiere Punkt Diktiere rechte Klammer.", "de"))
        assertEquals(
            "Il a dit \u00AB\u00A0bonjour\u00A0\u00BB",
            text("Il a dit Place guillemet ouvrant bonjour Place guillemet fermant", "fr"),
        )
        assertEquals(
            "Il dit \u00AB\u00A0\u2026",
            text("Il dit Place guillemet ouvrant Place points de suspension", "fr"),
        )
        assertEquals("Il dit \u00AB\u00A0,", text("Il dit Place guillemet ouvrant Place virgule", "fr"))
        assertEquals("Il dit \u00AB\nOui", text("Il dit Place guillemet ouvrant Place nouvelle ligne oui", "fr"))
        assertEquals(
            "Il dit \u00AB\u00A0oui\u00A0\u00BB.",
            text("Il dit Place guillemet ouvrant oui Place guillemet fermant Place point", "fr"),
        )
        assertEquals("Il dit \u00AB\u00A0,", text("Il dit \u00AB Place virgule", "fr"))
        assertEquals("Il dit \u00AB\nOui", text("Il dit \u00AB Place nouvelle ligne oui", "fr"))
        assertEquals(
            "Он сказал \u00ABда\u00BB",
            text("Он сказал Вставить кавычки открываются да Вставить кавычки закрываются", "ru"),
        )
        assertEquals("Он сказал \u00AB.", text("Он сказал Вставить кавычки открываются Вставить точку", "ru"))
        assertEquals(
            "Powiedział \u201Etak\u201D",
            text("Powiedział Dyktuj otwórz cudzysłów tak Dyktuj zamknij cudzysłów", "pl"),
        )
    }

    @Test fun nfcNfdCustomStartWordsSentinelsAndIdempotence() {
        val decomposed = apply("à demain Insère point", "fr", start = "Inse\u0300re")
        assertEquals(1, decomposed.rulesFired)
        assertEquals(codePoints("à demain."), codePoints(decomposed.text))

        val prefix = "cafe\u0301"
        val french = apply("$prefix Place a\u0300 la ligne beta", "fr")
        assertEquals(codePoints("$prefix\nBeta"), codePoints(french.text))
        assertEquals(1, french.rulesFired)

        val spanish = apply("alpha Añade nuevo pa\u0301rrafo beta", "es")
        assertEquals(codePoints("alpha\n\nBeta"), codePoints(spanish.text))
        assertEquals(1, spanish.rulesFired)

        assertEquals("alpha Setzex Punkt beta", apply("alpha Setzex Punkt beta", "de", start = "Setz.").text)
        assertEquals("alpha Diktiere Punkt beta", apply("alpha Diktiere Punkt beta", "de", start = "(Diktiere|alpha)").text)
        assertEquals("alpha, beta", apply("alpha mets-moi virgule beta", "fr", start = "mets-moi").text)
        assertEquals("alpha. Beta", apply("alpha l'ordre point beta", "fr", start = "l'ordre").text)
        assertEquals("alpha. zzsnip42 beta", apply("alpha Diktiere Punkt zzsnip42 beta", "de", sentinels = listOf("zzsnip42")).text)
        assertEquals("alpha. «zzsnip42»", apply("alpha Diktiere Punkt «zzsnip42»", "de", sentinels = listOf("zzsnip42")).text)

        for (unsupported in listOf("nl", "ja", "xx", "")) {
            val input = "alpha Diktiere Punkt beta period comma"
            val result = apply(input, unsupported, start = "Diktiere")
            assertEquals(input, result.text)
            assertEquals(0, result.rulesFired)
        }
        for (tag in listOf("de", "de-DE", "de_DE", "DE", "De-at")) {
            assertEquals("alpha. Beta", apply("alpha Diktiere Punkt beta", tag, start = "Diktiere").text)
        }
        val once = apply("alpha Diktiere Punkt beta Diktiere Komma gamma", "de")
        val twice = apply(once.text, "de")
        assertEquals(2, once.rulesFired)
        assertEquals(once.text, twice.text)
        assertEquals(0, twice.rulesFired)
    }

    @Test fun tableInvariantsAndDefaultStartWords() {
        assertEquals(listOf("de", "fr", "es", "it", "pl", "ru", "pt"), SpokenPunctuationRules.supportedLanguages)
        assertNull(SpokenPunctuationRules.rules("en"))
        assertNull(SpokenPunctuationRules.defaultStartWord("en"))
        assertNull(SpokenPunctuationRules.defaultStartWord("nl"))
        val expectedCommands = setOf(
            SpokenPunctuationCommand.PERIOD,
            SpokenPunctuationCommand.COMMA,
            SpokenPunctuationCommand.QUESTION_MARK,
            SpokenPunctuationCommand.EXCLAMATION_MARK,
            SpokenPunctuationCommand.COLON,
            SpokenPunctuationCommand.SEMICOLON,
            SpokenPunctuationCommand.LINE_BREAK,
            SpokenPunctuationCommand.PARAGRAPH_BREAK,
            SpokenPunctuationCommand.OPEN_PARENTHESIS,
            SpokenPunctuationCommand.CLOSE_PARENTHESIS,
            SpokenPunctuationCommand.OPEN_QUOTE,
            SpokenPunctuationCommand.CLOSE_QUOTE,
            SpokenPunctuationCommand.HYPHEN,
            SpokenPunctuationCommand.ELLIPSIS,
        )
        assertEquals(
            SpokenPunctuationRules.supportedLanguages.toSet(),
            StartWordPunctuation.languageDotAbbreviations.keys,
        )
        for (lang in SpokenPunctuationRules.supportedLanguages) {
            val rules = checkNotNull(SpokenPunctuationRules.rules(lang))
            assertEquals(lang, expectedCommands, rules.map { it.command }.toSet())
            assertEquals(lang, expectedCommands.size, rules.size)
            val forms = rules.flatMap { it.spokenForms }
            assertTrue(forms.all { it.isNotEmpty() })
            assertEquals(forms.size, forms.map { it.lowercase() }.toSet().size)
            val defaultWord = checkNotNull(SpokenPunctuationRules.defaultStartWord(lang)).lowercase()
            assertTrue(forms.none { it.lowercase() == defaultWord || it.lowercase().substringBefore(' ') == defaultWord })
        }
    }

    @Test fun deterministicCleanupIntegrationAndCasualModeProvenance() {
        val traces = mutableListOf<Pair<String, String>>()
        val on = CleanupOptions(removeFillers = false, spokenEmoji = false, spokenPunctuation = true)
        val off = CleanupOptions(removeFillers = false, spokenEmoji = false, spokenPunctuation = false)

        val german = DeterministicCleanup.apply(
            "Hallo Diktiere Punkt",
            on,
            CleanupLanguage.Known("de"),
        ) { family, value -> traces += family to value }
        assertEquals("Hallo.", german.text)
        assertTrue(german.spokenFinalFullStop)
        assertTrue(traces.any { it.first == "punctuation" && it.second == "Hallo." })
        assertEquals(
            "Hallo.",
            CasualEnding.applyWithProvenance(german.text, casualMode = true, languageCode = "de", spokenFinalFullStop = german.spokenFinalFullStop),
        )

        // Control: engine-written full stop is stripped by Casual mode when user did not speak it.
        val engineStop = DeterministicCleanup.apply("Hallo.", on, CleanupLanguage.Known("de"))
        assertFalse(engineStop.spokenFinalFullStop)
        assertEquals(
            "Hallo",
            CasualEnding.applyWithProvenance(engineStop.text, casualMode = true, languageCode = "de", spokenFinalFullStop = engineStop.spokenFinalFullStop),
        )

        // Toggle OFF leaves start-word command untouched.
        assertEquals("Hallo Diktiere Punkt", DeterministicCleanup.apply("Hallo Diktiere Punkt", off, CleanupLanguage.Known("de")).text)

        // Standalone break command stays literal without tripping safety recovery (same contract as English "new line").
        val loneBreak = DeterministicCleanup.apply("Diktiere neue Zeile", on, CleanupLanguage.Known("de"))
        assertEquals("Diktiere neue Zeile", loneBreak.text)
        assertFalse(loneBreak.recovered)

        // End-to-end CasualEnding.applyAfterCleanup preserves spoken period and drops engine period.
        val casualOn = on.copy(casualMode = true)
        assertEquals(
            "Hallo.",
            CasualEnding.applyAfterCleanup("Hallo.", "Hallo Diktiere Punkt", casualOn, CleanupLanguage.Known("de")),
        )
        assertEquals(
            "Hallo",
            CasualEnding.applyAfterCleanup("Hallo.", "Hallo.", casualOn, CleanupLanguage.Known("de")),
        )

        // Combined neutral email + non-English spoken punctuation runs in macOS order.
        val combined = DeterministicCleanup.apply(
            "Escribe a maria arroba gmail.com Añade punto",
            on,
            CleanupLanguage.Known("es"),
        )
        assertEquals("Escribe a maria@gmail.com.", combined.text)
        assertTrue(combined.spokenFinalFullStop)
    }

    @Test fun unicodeEdgeCasesNbspGuillemetCapAndNfdRecognizerDot() {
        // French guillemet carries NBSP (\u00A0); pending sentence capitalization must cross both « and \u00A0.
        assertEquals(
            "alpha. \u00AB\u00A0Bonjour",
            text("alpha Place point Place guillemet ouvrant bonjour", "fr"),
        )
        // NFD decomposed accented word before recognizer mark must still drop the colliding engine period.
        val nfdResult = text("cafe\u0301. Diktiere Komma weiter", "de")
        assertEquals(codePoints("cafe\u0301, weiter"), codePoints(nfdResult))
        // Repeated multi-word command separated by NBSP still merges into one command.
        assertEquals(
            "alpha\nBeta",
            text("alpha Place \u00E0\u00A0la\u00A0ligne. Place \u00E0 la ligne beta", "fr"),
        )
    }

    @Test fun closingDelimiterPunctuationTrailingRecognizerMarksAndProtectedAbbreviations() {
        // P2-1: punctuation inside closing quotes or brackets is never deleted by a later spoken mark.
        assertEquals(
            "Me preguntó: \u201C¿Vienes?\u201D.",
            text("Me preguntó: \u201C¿Vienes?\u201D Añade punto", "es"),
        )
        assertEquals(
            "Me preguntó: «¿Vienes?».",
            text("Me preguntó: «¿Vienes?» Añade punto", "es"),
        )
        assertEquals(
            "Wir treffen uns (wirklich?).",
            text("Wir treffen uns (wirklich?) Diktiere Punkt", "de"),
        )
        assertEquals(
            "Me preguntó: \u201C¿Vienes?\u201D.",
            text("Me preguntó: Añade abrir comillas ¿Vienes? Añade cerrar comillas Añade punto", "es"),
        )

        // P2-2: trailing recognizer colons, semicolons, and doubled marks are absorbed while keeping glued suffixes intact.
        assertEquals(
            "Les ingrédients sont: farine et eau",
            text("Les ingrédients sont Place deux points: farine et eau", "fr"),
        )
        assertEquals(
            "Les ingrédients sont: farine et eau",
            text("Les ingrédients sont Place deux points : farine et eau", "fr"),
        )
        assertEquals(
            "Primero esto; luego aquello",
            text("Primero esto Añade punto y coma; luego aquello", "es"),
        )
        assertEquals("Das war alles.", text("Das war alles Diktiere Punkt..", "de"))
        assertEquals(
            "Bitte notieren\nZweite Zeile",
            text("Bitte notieren Diktiere neue Zeile; zweite Zeile", "de"),
        )
        assertEquals("alpha..com", text("alpha Diktiere Punkt.com", "de"))
        assertEquals("alpha..5", text("alpha Diktiere Punkt.5", "de"))
        assertEquals("alpha....", text("alpha Diktiere Punkt...", "de"))
        // R2-P2-1: recognizer marks directly before a closing quote, guillemet, or bracket are absorbed without doubling.
        assertEquals(
            "Me preguntó: \u201C¿Vienes?\u201D",
            text("Me preguntó: Añade abrir comillas ¿Vienes Añade signo de interrogación? Añade cerrar comillas", "es"),
        )
        assertEquals(
            "Il dit \u00AB\u00A0oui?\u00A0\u00BB",
            text("Il dit Place guillemet ouvrant oui Place point d'interrogation? Place guillemet fermant", "fr"),
        )
        assertEquals(
            "Er sagte \u201Ekommst du?\u201C",
            text("Er sagte Diktiere Anführungszeichen unten kommst du Diktiere Fragezeichen? Diktiere Anführungszeichen oben", "de"),
        )
        assertEquals(
            "Wir treffen uns (hallo.)",
            text("Wir treffen uns Diktiere linke Klammer hallo Diktiere Punkt. Diktiere rechte Klammer", "de"),
        )

        // P2-3: Polish, Russian, and Portuguese abbreviation dots survive spoken commas and colons.
        assertEquals(
            "Оплата 500 руб., доставка отдельно",
            text("Оплата 500 руб. Вставить запятую доставка отдельно", "ru"),
        )
        assertEquals(
            "Spotkanie o godz.: 14",
            text("Spotkanie o godz. Dyktuj dwukropek 14", "pl"),
        )
        assertEquals(
            "Veja pág.: 12",
            text("Veja pág. Escreva dois pontos 12", "pt"),
        )
    }
}
