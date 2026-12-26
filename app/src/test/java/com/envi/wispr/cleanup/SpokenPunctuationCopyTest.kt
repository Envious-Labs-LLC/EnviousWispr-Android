package com.envi.wispr.cleanup

import com.envi.wispr.ui.SPOKEN_PUNCTUATION_ENGLISH_SUBTITLE
import com.envi.wispr.ui.SPOKEN_PUNCTUATION_EXAMPLES_HINT
import com.envi.wispr.ui.spokenPunctuationExampleLine
import com.envi.wispr.ui.spokenPunctuationSubtitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Product Outcome + Drift Guard:
 * - Product Outcome: every non-English spoken-punctuation help example shown in Settings actually
 *   converts to the promised punctuation mark under `DeterministicCleanup` and `StartWordPunctuation`.
 * - Drift Guard: `SpokenPunctuationRules.helpExamples()` covers every language in
 *   `SpokenPunctuationRules.supportedLanguages`, and none of the Settings copy contains em/en dashes.
 */
class SpokenPunctuationCopyTest {

    @Test fun everyHelpExampleInSpokenPunctuationActuallyConvertsUnderCleanup() {
        val options = CleanupOptions(removeFillers = false, spokenEmoji = false, spokenPunctuation = true)
        val examples = SpokenPunctuationRules.helpExamples()

        for (example in examples) {
            val cleaned = DeterministicCleanup.apply(
                raw = example.exampleSentence,
                options = options,
                language = CleanupLanguage.Known(example.languageCode),
            ).text
            assertEquals("Cleanup failed for ${example.languageCode}", example.expectedSentence, cleaned)

            val phraseResult = StartWordPunctuation.apply(
                text = example.examplePhrase,
                language = example.languageCode,
                startWord = example.startWord,
            ).text
            assertEquals("StartWordPunctuation failed for ${example.languageCode}", ",", phraseResult)
        }
    }

    @Test fun helpExamplesCoverEveryLanguageInSpokenPunctuationRules() {
        val examples = SpokenPunctuationRules.helpExamples()
        assertEquals(
            listOf("de", "fr", "es", "it", "pl", "ru", "pt"),
            examples.map { it.languageCode },
        )
        assertEquals(SpokenPunctuationRules.supportedLanguages, examples.map { it.languageCode })
        assertEquals("Вставить запятую", examples.first { it.languageCode == "ru" }.examplePhrase)
    }

    @Test fun uiCopyContainsNoEmOrEnDashes() {
        val texts = buildList {
            add(SPOKEN_PUNCTUATION_ENGLISH_SUBTITLE)
            add(SPOKEN_PUNCTUATION_EXAMPLES_HINT)
            add(spokenPunctuationSubtitle())
            for (example in SpokenPunctuationRules.helpExamples()) {
                add(example.languageName)
                add(example.startWord)
                add(example.examplePhrase)
                add(example.exampleSentence)
                add(example.expectedSentence)
                add(spokenPunctuationExampleLine(example))
            }
        }
        for (text in texts) {
            assertFalse("Em dash found in: $text", '\u2014' in text)
            assertFalse("En dash found in: $text", '\u2013' in text)
        }
    }
}
