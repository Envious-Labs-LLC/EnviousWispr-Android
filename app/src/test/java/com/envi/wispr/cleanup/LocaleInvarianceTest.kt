package com.envi.wispr.cleanup

import com.envi.wispr.insertion.InsertionText
import com.envi.wispr.polish.EGOneNamedLanguagePromptBuilder
import com.envi.wispr.vocabulary.BuiltinVocabulary
import com.envi.wispr.vocabulary.CustomTerm
import com.envi.wispr.vocabulary.StructuredTermRestorer
import com.envi.wispr.vocabulary.VocabularyTransfer
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome (F1): deterministic cleanup, language routing, vocabulary deduplication,
 * term restoration, sentence-start capitalization, and EG-1 prompting behave identically
 * when the phone OS locale is Turkish (`tr-TR`), Azerbaijani (`az-AZ`), Lithuanian (`lt-LT`),
 * or Greek (`el-GR`).
 */
class LocaleInvarianceTest {
    private val adversarialLocales = listOf(
        Locale.forLanguageTag("tr-TR"),
        Locale.forLanguageTag("az-AZ"),
        Locale.forLanguageTag("lt-LT"),
        Locale.forLanguageTag("el-GR"),
    )

    private inline fun withDefaultLocale(locale: Locale, block: () -> Unit) {
        val previous = Locale.getDefault()
        Locale.setDefault(locale)
        try {
            block()
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test fun languagePolicyAndEgOnePromptingSurviveTurkishAndLithuanianLocales() {
        for (locale in adversarialLocales) {
            withDefaultLocale(locale) {
                assertEquals("[$locale] FI", "fi", CleanupLanguagePolicy.baseCode("FI"))
                assertEquals("[$locale] IT", "it", CleanupLanguagePolicy.baseCode("IT"))
                assertEquals("[$locale] IT-IT", "it", CleanupLanguagePolicy.baseCode("IT-IT"))
                assertEquals("[$locale] EN_GB", "en", CleanupLanguagePolicy.baseCode("EN_GB"))
                assertEquals(
                    "[$locale] EG-1 IT prompt",
                    "${EGOneNamedLanguagePromptBuilder.SYSTEM_PROMPT} The transcript is in Italian; write the cleaned text in Italian.",
                    EGOneNamedLanguagePromptBuilder.systemPrompt(CleanupLanguage.Known("IT")),
                )
            }
        }
    }

    @Test fun deterministicCleanupNeverThrowsOrEmitsDottedCapitalIUnderTurkishLocale() {
        for (locale in adversarialLocales) {
            withDefaultLocale(locale) {
                // Dates and ordinals with uppercase 'I' previously threw NoSuchElementException in getValue().
                val date = DeterministicCleanup.apply("APRIL fifth, twenty twenty six")
                assertFalse("[$locale] date recovered", date.recovered)
                assertEquals("[$locale] date", "April 5, 2026", date.text)

                val ordinal = DeterministicCleanup.apply("FIFTEENTH and FIFTY FIFTH and MILLIONTH")
                assertFalse("[$locale] ordinal recovered", ordinal.recovered)
                assertEquals("[$locale] ordinal", "15th and 55th and 1,000,000th", ordinal.text)

                // Sentence-start capitalization after '.' must emit ASCII 'I', never Turkish 'İ'.
                val cap = DeterministicCleanup.apply("Done. it works")
                assertEquals("[$locale] formatText cap", "Done. It works", cap.text)

                // SpokenIdentifiers must still block lowercase "i dash 5" (must NOT become "İ-5").
                val id = DeterministicCleanup.apply("i dash 5")
                assertEquals("[$locale] i dash 5", "i dash 5", id.text)

                // SpokenSlash must lowercase "/INIT" to "/init", never "/ınıt".
                val slash = DeterministicCleanup.apply("slash INIT", CleanupOptions(spokenPunctuation = true))
                assertEquals("[$locale] slash INIT", "/init", slash.text)

                // BritishSpelling sentence-start capitalization on 'i'-initial word.
                val uk = BritishSpelling.convert(
                    "Itemize the list.",
                    EnglishSpelling.BRITISH,
                    CleanupLanguage.Known("en"),
                    emptySet(),
                )
                assertEquals("[$locale] BritishSpelling Itemize", "Itemise the list.", uk)

                // ListMarkers and NeutralLinks must stay invariant for 'I', count nouns, and .ai under tr-TR.
                assertEquals("[$locale] ListMarkers I blocked", "one I 2B", ListMarkers.apply("one I two B"))
                assertEquals("[$locale] ListMarkers FIVE", "5A 6B", ListMarkers.apply("FIVE A SIX B"))
                assertEquals("[$locale] ListMarkers INCHES guard", "one A INCHES", ListMarkers.apply("one A INCHES"))
                assertEquals("[$locale] NeutralLinks .ai guard", "example point AI barre oblique docs", NeutralLinks.normalize("example point AI barre oblique docs"))

                // TextSafety question and count checks on all-caps 'I' words.
                assertTrue("[$locale] IS IT READY", TextSafety.looksLikeQuestion("IS IT READY"))
                assertEquals("[$locale] count", 1, TextSafety.numbersMissing("FIVE, SIX, SEVEN", "FIVE, SIX"))

                // InsertionText sentence-start capitalization must not emit Turkish 'İ'.
                assertEquals("[$locale] InsertionText", "It works ", InsertionText.smartPayload("", "it works", 0, 0))

                // SpokenEmoji discussion guard on uppercase "ICON".
                val emoji = DeterministicCleanup.apply("thumbs up emoji ICON", CleanupOptions(spokenEmoji = true))
                assertEquals("[$locale] emoji ICON guard", "thumbs up emoji ICON", emoji.text)
            }
        }
    }

    @Test fun vocabularyDeduplicationAndRestorationSurviveTurkishLithuanianAndGreekLocales() {
        for (locale in adversarialLocales) {
            withDefaultLocale(locale) {
                // BuiltinVocabulary shadowing: user "api" must shadow builtin "API".
                val merged = BuiltinVocabulary.withUserTerms(listOf(CustomTerm("api"), CustomTerm("openai")))
                assertEquals("[$locale] API dedup", 1, merged.count { it.spelling.equals("api", ignoreCase = true) })
                assertEquals("[$locale] OpenAI dedup", 1, merged.count { it.spelling.equals("openai", ignoreCase = true) })

                // VocabularyTransfer collision detection (Turkish 'I'/'i' and Lithuanian 'Ì'/'ì').
                val previewTr = VocabularyTransfer.preview("api\n", existing = listOf(CustomTerm("API")))
                assertEquals("[$locale] API collision", 1, previewTr.collisions.size)
                assertEquals("[$locale] API accepted", 0, previewTr.accepted.size)

                val previewLt = VocabularyTransfer.preview("ìndice\n", existing = listOf(CustomTerm("\u00CCndice")))
                assertEquals("[$locale] Ìndice collision", 1, previewLt.collisions.size)
                assertEquals("[$locale] Ìndice accepted", 0, previewLt.accepted.size)

                // StructuredTermRestorer exact match, domain-suffix peeling, reserved trigger, and Greek final sigma.
                val terms = listOf(
                    CustomTerm("API", aliases = listOf("A P I")),
                    CustomTerm("iOS", aliases = listOf("I OS")),
                    CustomTerm("EnviousWispr.io", aliases = listOf("enviousvisper")),
                    CustomTerm("Wrong", aliases = listOf("emoji")),
                    CustomTerm("οδυσσεας"),
                    CustomTerm("ılık", aliases = listOf("ilik")),
                )
                assertEquals("[$locale] API/iOS", "Use API on iOS", StructuredTermRestorer.restore("Use api on IOS", terms))
                assertEquals("[$locale] domain .IO", "EnviousWispr.io", StructuredTermRestorer.restore("enviousvisper.IO", terms))
                assertEquals("[$locale] EMOJI reserved", "EMOJI", StructuredTermRestorer.restore("EMOJI", terms))
                assertEquals("[$locale] Greek final sigma", "ΟΔΥΣΣΕΑΣ", StructuredTermRestorer.restore("ΟΔΥΣΣΕΑΣ", terms))
                assertEquals("[$locale] Turkish ı vs i", "Ilık", StructuredTermRestorer.restore("Ilik", terms))
            }
        }
    }
}
