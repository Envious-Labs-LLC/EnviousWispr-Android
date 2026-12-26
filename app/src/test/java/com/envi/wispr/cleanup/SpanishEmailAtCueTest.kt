package com.envi.wispr.cleanup

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Product Outcome (#415): when this fails, Spanish dictated email addresses on short takes
 * (`CleanupLanguage.Unknown`) or with two surnames, Spanish imperative/send cue verbs, pause commas
 * around "arroba", or cued lowercase full names paste malformed or keep spoken "arroba" text, while
 * negative prose and URL controls get corrupted with spurious "@".
 */
class SpanishEmailAtCueTest {

    private fun clean(text: String, language: CleanupLanguage): String =
        DeterministicCleanup.apply(
            raw = text,
            options = CleanupOptions(removeFillers = false, spokenEmoji = false, spokenPunctuation = false),
            language = language,
        ).text

    @Test fun spanishEmailGapsConvertUnderBothSpanishAndUnknownShortTakeRoutes() {
        val positiveRows = listOf(
            // Gap 1: #415 exact phone & desktop raw ASR outputs + short Unicode spoken utterance
            "Mi correo es maria.lopez.gmail.com. Puedes escribirme para confirmar la reunión de mañana." to
                "Mi correo es maria.lopez@gmail.com. Puedes escribirme para confirmar la reunión de mañana.",
            "Mi correo es maria.loz.gmail.com. Puedes escribirme." to
                "Mi correo es maria.loz@gmail.com. Puedes escribirme.",
            "maría punto lópez arroba gmail punto com" to
                "maría.lópez@gmail.com",
            "Escribe a Juan Pérez arroba gmail.com" to
                "Escribe a juanperez@gmail.com",
            "Mi correo es maria arroba gmail.com" to
                "Mi correo es maria@gmail.com",
            "Mi correo es maria.lopez arroba gmail.com" to
                "Mi correo es maria.lopez@gmail.com",
            "Mi correo es maria punto lopez arroba gmail.com" to
                "Mi correo es maria.lopez@gmail.com",
            "Escribe a maria arroba gmail.com" to
                "Escribe a maria@gmail.com",
            "Escribe a maria punto lopez arroba gmail.com" to
                "Escribe a maria.lopez@gmail.com",
            "Mi correo es info arrobaverbena.es" to
                "Mi correo es info@verbena.es",
            // Gap 2: two-surname and two-given-name Spanish company addresses
            "Escribe a maria.garcia.lopez.verbena.es" to
                "Escribe a maria.garcia.lopez@verbena.es",
            "Escribe a jose.luis.garcia.verbena.es" to
                "Escribe a jose.luis.garcia@verbena.es",
            "El correo de Eva es maria.garcia.lopez.verbena.com.mx" to
                "El correo de Eva es maria.garcia.lopez@verbena.com.mx",
            // Gap 3: Spanish glued-email imperative/send verbs (including s-initial hosts under explicit cue)
            "Escribe a info arrobaverbena.es" to
                "Escribe a info@verbena.es",
            "Escribe a info arrobastudio.es" to
                "Escribe a info@studio.es",
            "Escríbeme a info arrobaverbena.es" to
                "Escríbeme a info@verbena.es",
            "Envía la factura a info arrobaverbena.es" to
                "Envía la factura a info@verbena.es",
            "Envíame el archivo a maria.lopez arrobagmail.com" to
                "Envíame el archivo a maria.lopez@gmail.com",
            // Gap 4a: pause commas before or after "arroba" under explicit cue
            "Mi correo es maria.lopez, arroba gmail.com" to
                "Mi correo es maria.lopez@gmail.com",
            "Mi correo es maria.lopez arroba, gmail.com" to
                "Mi correo es maria.lopez@gmail.com",
            "Mi correo es maria.lopez arroba, gmail punto com" to
                "Mi correo es maria.lopez@gmail.com",
            "Escríbeme a maria.lopez, arroba gmail.com" to
                "Escríbeme a maria.lopez@gmail.com",
            // Gap 4b: cued lowercase multi-word Spanish names before "arroba"
            "Mi correo es maria lopez arroba gmail.com" to
                "Mi correo es marialopez@gmail.com",
            "Mi correo es maría lópez arroba gmail.com" to
                "Mi correo es marialopez@gmail.com",
            "Escribe a maria lopez arroba gmail.com" to
                "Escribe a marialopez@gmail.com",
            "Mi correo es maria lopez, arroba gmail.com" to
                "Mi correo es marialopez@gmail.com",
        )

        for ((input, expected) in positiveRows) {
            for (language in listOf(CleanupLanguage.Known("es"), CleanupLanguage.Unknown)) {
                val actual = clean(input, language)
                assertEquals("[$language] $input", expected, actual)
                assertEquals("idempotent [$language] $input", actual, clean(actual, language))
            }
        }
    }

    @Test fun negativeControlsPrepositionsAndProseStayIntactAcrossSpanishAndUnknownRoutes() {
        // Preposition must never merge with surname in cued lowercase names.
        for (language in listOf(CleanupLanguage.Known("es"), CleanupLanguage.Unknown)) {
            assertEquals(
                "Mi correo es para lopez@gmail.com",
                clean("Mi correo es para lopez arroba gmail.com", language),
            )
            assertEquals(
                "Mi correo es para lopez@gmail.com",
                clean("Mi correo es para lopez arroba gmail punto com", language),
            )
            assertEquals(
                "Mi correo es maria@gmail.com",
                clean("Mi correo es maria arroba gmail punto com", language),
            )
        }

        // Preserve pinned Mac parity row 1833 ("en"/Unknown) while still converting on explicit Spanish route.
        assertEquals(
            "Escribe a juan.perez@gmail.com",
            clean("Escribe a juan.perez arroba gmail.com", CleanupLanguage.Known("es")),
        )
        assertEquals(
            "Escribe a juan.perez arroba gmail.com",
            clean("Escribe a juan.perez arroba gmail.com", CleanupLanguage.Unknown),
        )

        val unchangedControls = listOf(
            "Escribe a Juan Pérez.gmail.com",
            "Abre la página mail.google.com",
            "Mira info.verbena.es",
            "La dirección es info.verbena.es",
            "Escríbeme a maria.lopez.com",
            "la palabra arroba verbena.com",
            "Escribe arroba verbena.com",
            "Escríbeme arroba gmail.com",
            "Envíame arroba gmail.com",
            "Envía antes la palabra arrobaverbena.es",
            "Envía antes info arrobaverbena.es",
            "Abre https://example.com?redirect=alice.gmail.com",
            "Escribe el símbolo, arroba significa el signo.",
            "Escribe el símbolo, arroba verbena.com",
            "Mi correo es maria.lopez, arroba, gmail.com",
            "La reunión es para mañana punto com.",
            "Escribe a maria.garcia.lopez.de.verbena.es",
            "Escribe a www.maria.lopez.verbena.es",
            "Write to info.northwind.com",
            "Open calendar.gmail.com",
        )

        for (control in unchangedControls) {
            for (language in listOf(CleanupLanguage.Known("es"), CleanupLanguage.Unknown)) {
                assertEquals("control [$language] $control", control, clean(control, language))
            }
        }

        for (englishControl in listOf("Write to info.northwind.com", "My email is info.northwind.com", "Open calendar.gmail.com")) {
            for (language in listOf(CleanupLanguage.Unknown, CleanupLanguage.Known("en"))) {
                assertEquals("english control [$language] $englishControl", englishControl, clean(englishControl, language))
            }
        }
    }
}
