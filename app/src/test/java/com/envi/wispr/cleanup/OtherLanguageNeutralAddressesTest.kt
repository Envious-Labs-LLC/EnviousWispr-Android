package com.envi.wispr.cleanup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/**
 * Product Outcome: non-English speakers get spoken, ready-dotted, full-name, German "at"/"ät",
 * and lost-at-sign email addresses formatted cleanly while ordinary prose, websites, and leading
 * or French whitespace stay byte-identical (macOS parity #5620, #5632, #5643, #1677).
 */
class OtherLanguageNeutralAddressesTest {

    private fun route(text: String, german: Boolean, saved: Set<String> = emptySet()): String =
        SpokenIdentifiers.normalize(
            NeutralAddresses.normalize(text, neutral = true, german = german, savedAddresses = saved),
            english = false,
        )

    private fun clean(text: String, language: CleanupLanguage, removeFillers: Boolean = false): CleanupResult =
        DeterministicCleanup.apply(
            raw = text,
            options = CleanupOptions(removeFillers = removeFillers, spokenEmoji = false, spokenPunctuation = false),
            language = language,
        )

    @Test fun bundledAssetsMatchReferenceSha256PinsAndLoad() {
        val refStream = checkNotNull(javaClass.getResourceAsStream("/cleanup/reference.json"))
        val ref = Json.parseToJsonElement(refStream.bufferedReader().use { it.readText() }).jsonObject
        val shaMap = ref.getValue("sha256").jsonObject
        for (name in listOf("ordinary-words.txt", "scowl-LICENSE.txt", "first-names.txt")) {
            val bytes = checkNotNull(javaClass.getResourceAsStream("/cleanup/$name")) { "Missing $name" }
                .use { it.readBytes() }
            val actual = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            assertEquals("SHA-256 mismatch for $name", shaMap.getValue(name).jsonPrimitive.content, actual)
        }
        val words = checkNotNull(CleanupResources.ordinaryEnglishWords)
        assertTrue(words.contains("download"))
        assertTrue(words.contains("Download"))
        assertTrue(words.contains("doctor's"))
        assertTrue(words.contains("doctor\u2019s"))
        assertFalse(words.contains("zorvan"))
        val firstNames = checkNotNull(CleanupResources.firstNames)
        assertEquals(2_826, firstNames.size)
        assertTrue("priya" in firstNames)
        assertTrue("lena" in firstNames)
        assertTrue("mario" in firstNames)
    }

    @Test fun neutralReadyDottedAndSpokenAddressesMatchMacParity() {
        val rows: List<Pair<String, String?>> = listOf(
            "ventas arroba verbena.com" to "ventas@verbena.com",
            "Escribe arroba verbena.com" to null,
            "Escribe arroba gmail punto com" to null,
            "digite arroba verbena.com" to null,
            "claire arobase solaris.fr" to "claire@solaris.fr",
            "Tape arobase solaris.fr" to null,
            "Tape arobase solaris point fr" to null,
            "marco chiocciola verbena.it" to "marco@verbena.it",
            "Digita chiocciola verbena.it" to null,
            "Digita chiocciola verbena punto it" to null,
            "info chiocciolaverbena.it" to "info@verbena.it",
            "marcochiocciola verbena.it" to "marco@verbena.it",
            "Digita chiocciolaverbena.it" to null,
            "marcochiocciolaverbena.it" to null,
            "envie ao arroba verbena.com" to null,
            "escreva para nós em arroba verbena.com" to null,
            "mande que arroba verbena.com" to null,
            "envie em arroba verbena.tech" to null,
            "o meu email é arroba verbena.com" to null,
            "info apenstaartje tulpen.nl" to "info@tulpen.nl",
            "typ apestaartje tulpen.nl" to null,
            "typ apenstaartje tulpen punt nl" to null,
            "иван собака solaris.ru" to "иван@solaris.ru",
            "напиши собака solaris.ru" to null,
            "иван собачка solaris.ru" to "иван@solaris.ru",
            "info apestaartje tulpen.nl" to "info@tulpen.nl",
            "typ apenstaartje tulpen.nl" to null,
            "напиши собачка solaris.ru" to null,
            "напиши собачка solaris точка ru" to null,
            "напиши собака solaris точка ru" to null,
            "digite arroba verbena ponto com" to null,
            "Jan zavináč seznam.cz" to "Jan@seznam.cz",
            "napiš zavináč seznam.cz" to null,
            "napiš zavináč seznam tečka cz" to null,
            "jan zavináč seznam tečka cz" to "jan@seznam.cz",
            "janzavináčseznam.cz" to "jan@seznam.cz",
            "Jan zavináčseznam.cz" to "Jan@seznam.cz",
            "janzavináč seznam.cz" to "jan@seznam.cz",
            "napiš zavináčseznam.cz" to null,
            "jzavináčseznam.cz" to null,
            "ventas arroba verbena.tech" to "ventas@verbena.tech",
            "ventas arroba verbena punto tech" to null,
            "ventas arroba www.verbena.com" to null,
            "john punkt smith at example.com" to "john.smith@example.com",
            "skriv til jan88 at northwind.dk" to "skriv til jan88@northwind.dk",
            "Priya at Northwind.com" to "priya@northwind.com",
            "jeg tror at northwind.com er nede" to null,
            "b jan88 at northwind.com" to null,
            "j maria.lopez at northwind.com" to null,
            "J. maria.lopez at northwind.com" to null,
            "raport.pdf at northwind.com" to null,
            "jan88 at northwind.com/help" to null,
            "jan88 ät northwind.com" to null,
            "punkt jan88 at northwind.com" to null,
            "bindestrich jan88 at northwind.com" to null,
            "plus jan88 at northwind.com" to null,
            "42 jan88 at northwind.com" to null,
            "unterstrich jan88 at northwind.com" to null,
            "maria guion bajo lopez arroba verbena.com" to null,
            "maria guion bajo lopez arroba verbena punto com" to null,
            "marco trattino basso rossi chiocciola verbena.it" to null,
            "Mon adresse est arobase solaris.fr" to null,
            "D'abord arobase solaris.fr" to null,
            "à l'adresse d'alice arobase solaris.fr" to "à l'adresse d'alice@solaris.fr",
            "La mia email è chiocciola verbena.it" to null,
            "nella chiocciolaverbena.it" to null,
            "juan 23 arroba verbena.com" to null,
            "la palabra arroba verbena.com" to null,
            "Scrivi a Mario Rossi chiocciola verbena.it" to "Scrivi a mariorossi@verbena.it",
            "Scrivi a Mario Rossichiocciola verbena.it" to null,
            "Mario di Rossi chiocciola verbena.it" to null,
            "Mario di Rossichiocciola verbena.it" to null,
            "Jan van der Berg apenstaartje verbena.nl" to null,
            "L'indirizzo di Mario chiocciola verbena.it" to "L'indirizzo di Mario@verbena.it",
            "Escribe Juan arroba verbena.com" to "Escribe Juan@verbena.com",
            "Hola Juan.Perez arroba verbena.com" to "Hola Juan.Perez@verbena.com",
            "můj e-mail je zavináč seznam.cz" to null,
            "skriv til lapiz_azul at northwind.com" to "skriv til lapiz_azul@northwind.com",
            "ao at northwind.com" to null,
            "email at northwind.com" to null,
            "Download at northwind.com" to null,
        )
        for ((said, expected) in rows) {
            val actual = route(said, german = false)
            assertEquals("neutral: $said", expected ?: said, actual)
            assertEquals("idempotent: $said", actual, route(actual, german = false))
        }
    }

    @Test fun germanJoinedAddressesMatchMacParity() {
        val rows: List<Pair<String, String?>> = listOf(
            "learn more at birkwald.de" to null,
            "schick das an info at birkwald.de" to "schick das an info@birkwald.de",
            "Schreib mir an lena.weber at birkwald.de" to "Schreib mir an lena.weber@birkwald.de",
            "Lena at Gmail.com" to "lena@gmail.com",
            "schick das an priya ät birkwald.de" to "schick das an priya@birkwald.de",
            "E-Mail: rose at birkwald.de" to "E-Mail: rose@birkwald.de",
            "E-Mail ist Lena Weber at birkwald.de" to "E-Mail ist lenaweber@birkwald.de",
            "Frag Lena Weber at birkwald.de" to "Frag lenaweber@birkwald.de",
            "per E-Mail ( info at birkwald.de" to "per E-Mail ( info@birkwald.de",
            "du erreichst mich unter rose at birkwald.de" to "du erreichst mich unter rose@birkwald.de",
            "schick das an ihn at birkwald.de" to null,
            "frag noch at birkwald.de" to null,
            "schreib at birkwald.de" to null,
            "alles steht at birkwald.de" to null,
            "Ich arbeite at birkwald.de" to null,
            "Das Team at birkwald.de hilft dir" to null,
            "Ursula von Weber at birkwald.de" to null,
            "rose at birkwald.de" to "rose@birkwald.de",
            "Download at birkwald.de" to null,
            "max unterstrich mustermann at birkwald.de" to null,
        )
        for ((said, expected) in rows) {
            val actual = route(said, german = true)
            assertEquals("de: $said", expected ?: said, actual)
            assertEquals("de idempotent: $said", actual, route(actual, german = true))
            assertEquals("DeterministicCleanup de: $said", expected ?: said, clean(said, CleanupLanguage.Known("de")).text)
        }
    }

    @Test fun fullNameAddressesOnNonEnglishRoutesMatchMacParity() {
        val rows: List<Pair<String, String?>> = listOf(
            "Escribe a Juan Pérez arroba gmail.com" to "Escribe a juanperez@gmail.com",
            "Escribe a Juan Perez arroba verbena punto com" to "Escribe a juanperez@verbena.com",
            "Mon adresse est Claire Dubois arobase solaris.fr" to "Mon adresse est clairedubois@solaris.fr",
            "Scrivi a Mario Rossi chiocciola gmail punto com" to "Scrivi a mariorossi@gmail.com",
            "Escreva para João Silva arroba verbena.com" to "Escreva para joaosilva@verbena.com",
            "Stuur het naar Daan Bakker apenstaartje tulpen.nl" to "Stuur het naar daanbakker@tulpen.nl",
            "Напиши Иван Петров собака solaris.ru" to "Напиши иванпетров@solaris.ru",
            "Piši Jan Novák zavináč seznam.cz" to "Piši jannovak@seznam.cz",
            "Schreib mir an Lena Weber at birkwald.de" to "Schreib mir an lenaweber@birkwald.de",
            "Lena Weber at birkwald Punkt de" to "lenaweber@birkwald.de",
            "Skriv til Lars Jensen at gmail.com" to "Skriv til larsjensen@gmail.com",
            "E-Mail: Zorvan Vostrik at birkwald.de" to "E-Mail: zorvanvostrik@birkwald.de",
            "Email: Zorvan Vostrik chiocciola gmail.com" to "Email: zorvanvostrik@gmail.com",
            "Escribe a Zorvan Vostrik arroba gmail.com" to "Escribe a zorvanvostrik@gmail.com",
            "Escribe Juan arroba gmail.com" to "Escribe Juan@gmail.com",
            "Das Team Berlin at birkwald.de" to null,
            "L\u2019adresse est Jean Dupré arobase www.solaris.fr" to null,
            "Mario di Rossi chiocciola verbena.it" to null,
        )
        for ((said, expected) in rows) {
            val german = "birkwald" in said
            val actual = route(said, german = german)
            assertEquals("fullName: $said", expected ?: said, actual)
            assertEquals("fullName idempotent: $said", actual, route(actual, german = german))
            assertFalse("keptNameMark leaked on $said", '\u0001' in actual)
        }
    }

    @Test fun lostAtSignAddressesOnNonEnglishRoutesMatchMacParity() {
        val rows: List<Pair<String, String?>> = listOf(
            "Mon adresse est juliemartin.gmail.com." to "Mon adresse est juliemartin@gmail.com.",
            "Escreve para pedro.costa.gmail.com, por favor." to "Escreve para pedro.costa@gmail.com, por favor.",
            "Envoie la facture à camille-hotmail.com." to "Envoie la facture à camille@hotmail.com.",
            "Schick das an sabine.gmx.de" to "Schick das an sabine@gmx.de",
            "Tu peux écrire à claire.petit.orange.fr" to "Tu peux écrire à claire.petit@orange.fr",
            "juanpérez.hotmail.es" to "juanperez@hotmail.es",
            "Para reservar la sala, escribe a info.verbena.es." to "Para reservar la sala, escribe a info@verbena.es.",
            "Schreib an info.birkwald-bau.de" to "Schreib an info@birkwald-bau.de",
            "Du kannst an info.birkwald.de schreiben" to "Du kannst an info@birkwald.de schreiben",
            "Om te reserveren mail je naar info-verbena.nl" to "Om te reserveren mail je naar info@verbena.nl",
            "L'e-mail du bureau est sophie-verbena.com." to "L'e-mail du bureau est sophie@verbena.com.",
            "El correo de Eva es eva.sol.verbena.com.mx" to "El correo de Eva es eva.sol@verbena.com.mx",
            "Napisz na adres kontakt.verbena.pl" to "Napisz na adres kontakt@verbena.pl",
            "Escribe a info-verbena-sol.es" to "Escribe a info@verbena-sol.es",
            "Abre la página mail.google.com" to null,
            "Czytaj wiadomosci.wp.pl i sport.interia.pl" to null,
            "Mira info.verbena.es" to null,
            "La dirección es info.verbena.es" to null,
            "El correo dice que la web es info.verbena.es" to null,
            "Escribe a www.verbena.es" to null,
            "Écris à marie-claire.fr" to null,
            "Escribe a info.verbena.es/contacto" to null,
            "Escribe a Juan Pérez.gmail.com" to null,
            "Napisz do marekmałpa.gmail.com" to null,
            "Manda la fattura a paolo-chiocciolalibero.it" to null,
            "Escríbeme a maria.lopez.com" to null,
            "Envoie la facture à camille.mail.com" to null,
        )
        for ((said, expected) in rows) {
            val actual = route(said, german = false)
            assertEquals("lostAt: $said", expected ?: said, actual)
            assertEquals("lostAt idempotent: $said", actual, route(actual, german = false))
        }
    }

    @Test fun gluedPolishRussianItalianEngineShapesAndControlsMatchMacParity() {
        val positive = listOf(
            "La mia email è marco.rossi23 chiocciolalibero.it" to "La mia email è marco.rossi23@libero.it",
            "La mia email è marco.rossi23chiocciolalibero.it" to "La mia email è marco.rossi23@libero.it",
            "Scrivimi a anna.rossichiocciola gmail.com" to "Scrivimi a anna.rossi@gmail.com",
            "Mój e-mail to jan.kowalski23małpa.wp.pl" to "Mój e-mail to jan.kowalski23@wp.pl",
            "Napisz do mnie na anna.nowakmałpa gmail.com" to "Napisz do mnie na anna.nowak@gmail.com",
            "Napisz do mnie na anna.nowakmałpa.gmail.com" to "Napisz do mnie na anna.nowak@gmail.com",
            "Моя почта: иван.петров23sobaka.mail.ru" to "Моя почта: иван.петров23@mail.ru",
            "Моя почта anna.ивановаsobaka gmail.com" to "Моя почта anna.иванова@gmail.com",
        )
        for ((said, expected) in positive) {
            assertEquals(said, expected, route(said, german = false))
        }
        val controls = listOf(
            "anna.nowakmałpa.gmail.com",
            "anna.ivanovasobaka gmail.com",
            "Napisz do raport.pdfmałpa.gmail.com",
            "Napisz do anna.nowakmałpami.gmail.com",
            "Napisz do mnie na nowakmałpa gmail.com",
            "Scrivimi a niccolocchiocciolaesempio.it",
            "La chiocciola azienda.it era scritta sul muro.",
        )
        for (control in controls) {
            assertEquals("control: $control", control, route(control, german = false))
        }
    }

    @Test fun savedAddressesOverrideRefusalsWithoutCorruptingLongerNamesOrLinks() {
        val saved = setOf("Rose@Northwind.com", "escribe@northwind.com", "digita@northwind.com")
        val cases = listOf(
            Triple("y rose at northwind.com", false, "y rose@northwind.com"),
            Triple("more rose ät northwind.com", true, "more rose@northwind.com"),
            Triple("Escribe arroba northwind.com", false, "Escribe@northwind.com"),
            Triple("Escribe arroba northwind punto com", false, "Escribe@northwind.com"),
            Triple("Digita chiocciolanorthwind.com", false, "Digita@northwind.com"),
        )
        for ((said, german, joined) in cases) {
            assertEquals("unsaved: $said", said, route(said, german = german))
            assertEquals("saved: $said", joined, route(said, german = german, saved = saved))
        }
        for (tail in listOf("john dash rose at northwind.com", "juan guion bajo rose arroba northwind.com")) {
            assertEquals(tail, route(tail, german = false, saved = setOf("rose@northwind.com")))
        }
        assertEquals(
            "Escribe a john.smith@gmail.com",
            route("Escribe a John Smith arroba gmail.com", german = false, saved = setOf("john.smith@gmail.com")),
        )
        assertEquals(
            "Frag muller@verbena.com",
            route("Frag müller.verbena.com", german = true, saved = setOf("muller@verbena.com")),
        )
        assertEquals(
            "Ouvre https://lucia.verbena.com",
            route("Ouvre https deux points barre oblique barre oblique lucia.verbena.com", german = false, saved = setOf("lucia@verbena.com")),
        )
        assertEquals(
            "Ouvre https deux points barre oblique barre oblique lucia.verbena.com deux points 8443",
            route("Ouvre https deux points barre oblique barre oblique lucia.verbena.com deux points 8443", german = false, saved = setOf("lucia@verbena.com")),
        )
    }

    @Test fun nonEnglishRoutePreservesLeadingAndFrenchWhitespaceByteIdentically() {
        val frenchTab = "\tVous êtes là ?"
        val result = clean(frenchTab, CleanupLanguage.Known("fr"))
        assertEquals(frenchTab, result.text)
        assertFalse(result.changed)
        assertEquals("Comment ça va ?", clean("Comment ça va ?", CleanupLanguage.Known("fr")).text)
        assertEquals("  Bonjour !  ", clean("  Bonjour !  ", CleanupLanguage.Known("fr")).text)
        // Two-way control: English route still trims and tightens space before '?'.
        assertEquals("Are you there?", clean("\tAre you there ?", CleanupLanguage.Unknown).text)
        assertEquals("Are you there?", clean("\tAre you there ?", CleanupLanguage.Known("en")).text)
    }

    @Test fun repeatedGluedAtWordsFinishLinearly() {
        val longItalian = "chiocciola".repeat(2_000) + ".it"
        assertEquals(longItalian, route(longItalian, german = false))
        val longDutch = "apenstaartje".repeat(1_700) + ".nl"
        assertEquals(longDutch, route(longDutch, german = false))
    }

    @Test fun writtenUrlSpansAreNeverRewrittenIntoEmailsEvenWithSavedAddresses() {
        val saved = setOf(
            "alice@gmail.com",
            "info@azienda.it",
            "jan@seznam.cz",
            "jan@voorbeeld.nl",
            "info@yandex.ru",
        )
        val urls = listOf(
            "Abre https://example.com?redirect=alice.gmail.com",
            "Abre https://example.com?redirect=alice.gmail.com.",
            "Abre https://example.com/wiki/(alice.gmail.com)",
            "Abre (https://example.com/wiki/(alice.gmail.com))",
            "Abre https://example.com/it's/alice.gmail.com",
            "Abre https://[2001:db8::1]/?redirect=alice.gmail.com",
            "Abre www.example.com:8443/?redirect=alice.gmail.com",
            "Abre example.com:8443/?redirect=alice.gmail.com",
            "Abre bit.ly/registro?contact=alice.gmail.com",
            "Abre localhost:3000/?contact=alice.gmail.com",
            "Abre 192.168.1.1/login?user=alice.gmail.com",
            "Abre ftp://files.example.org/pub/alice.gmail.com",
            "Abre [2001:db8::1]:8080/?redirect=alice.gmail.com",
            "Abre [::ffff:192.0.2.1]/login?user=alice.gmail.com",
            "Abre cafe\u0301.es/test?contact=alice.gmail.com",
            "Abre example.भारत/test?contact=alice.gmail.com",
            "Abre https://example.com/u/infochiocciolaazienda.it",
            "Abre https://example.com?u=janzavináčseznam.cz",
            "Abre https://example.com?x=info.собака.yandex.ru",
            "Abre example.com?redirect=alice.gmail.com",
            "Abre example.com#target=alice.gmail.com",
            "Mail example.com/p/janapenstaartjevoorbeeld.nl",
            "Abre www.example.com?redirect=alice.gmail.com",
        )
        for (input in urls) {
            assertEquals("unsaved URL: $input", input, route(input, german = false))
            assertEquals("saved URL: $input", input, route(input, german = false, saved = saved))
            assertEquals("apply URL: $input", input, clean(input, CleanupLanguage.Known("es")).text)
        }

        // Bare sentence-ending question marks must never turn an email or sentence boundary into a URL span.
        assertEquals(emptyList<IntRange>(), NeutralLinks.writtenUrlSpans("Wait until it is done.Next? Really?"))
        assertEquals(emptyList<IntRange>(), NeutralLinks.writtenUrlSpans("¿Es tu correo info.verbena.es?"))
        assertEquals(emptyList<IntRange>(), NeutralLinks.writtenUrlSpans("(¿Es tu correo info.verbena.es??)"))
        assertEquals("¿Es tu correo info@verbena.es?", route("¿Es tu correo info.verbena.es?", german = false))
        assertEquals("Escribe a ventas@verbena.com?", route("Escribe a ventas arroba verbena.com?", german = false))
        assertEquals("¿Escribes a maria@gmail.com? Gracias", route("¿Escribes a maria arroba gmail.com? Gracias", german = false))
        assertEquals("¿Mon adresse est juliemartin@gmail.com?", route("¿Mon adresse est juliemartin.gmail.com?", german = false))
        assertEquals("Schreib mir an lenaweber@birkwald.de?", route("Schreib mir an Lena Weber at birkwald.de?", german = true))
    }

    @Test fun spokenPlusTaggedMailboxesStayIntactWhileLiteralPlusTagStillConverts() {
        val saved = setOf("compras@gmail.com", "acquisti@gmail.com", "juanperez@gmail.com")
        val spokenPlusCases = listOf(
            "Escribe a maria más compras arroba gmail.com",
            "Escribe a maria más compras arroba gmail punto com",
            "Escribe a maría más compras arroba gmail punto com",
            "Scrivi a maria più acquisti chiocciola gmail.com",
            "Scrivi a maria più acquistichiocciola gmail.com",
            "Escribe a Maria Más Compras arroba gmail.com",
            "Escribe a maria más Juan Pérez arroba gmail.com",
            "Escribe a maria más compras.gmail.com",
            "skriv til maria plus compras at northwind.com",
        )
        for (input in spokenPlusCases) {
            assertEquals("unsaved plus-tag: $input", input, route(input, german = false))
            assertEquals("saved plus-tag: $input", input, route(input, german = false, saved = saved))
        }
        // Control: literal '+' subaddress still converts cleanly.
        assertEquals(
            "Escribe a maria+compras@gmail.com",
            route("Escribe a maria+compras arroba gmail.com", german = false),
        )
        assertEquals(
            "Escribe a maria+compras@gmail.com",
            route("Escribe a maria+compras arroba gmail punto com", german = false),
        )
    }
}
