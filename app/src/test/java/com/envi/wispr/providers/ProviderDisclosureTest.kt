package com.envi.wispr.providers

import com.envi.wispr.ui.CloudProviders
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Product Outcome & Drift Guard: the per-provider disclosure the setup screen shows (#308): for every provider,
 * dictated text and up to 50 saved custom words with their aliases leave the phone, and the sentence saying where
 * is pinned as a literal, so rewording a privacy promise is a deliberate test change. When this fails, a user
 * enabling cloud polish reads an inaccurate disclosure or one missing custom words and aliases. These bind the
 * Play Data Safety answer about cloud text; the offline promise is `PrivacyPageSentencesTest`.
 */
class ProviderDisclosureTest {

    /** MUTATIONS m2 and m6: every provider needs the network AND sends text off the phone. */
    @Test fun everyProviderSendsTextOffThePhone() {
        Provider.entries.forEach { provider ->
            assertTrue("$provider sends text off the phone", provider.capabilities().sendsTextOffDevice)
            assertTrue("$provider needs the network", provider.disclosure().networkRequired)
            assertEquals("$provider stores a key encrypted exactly when it needs one", provider.capabilities().requiresApiKey, provider.disclosure().apiKeyStoredEncrypted)
        }
    }

    /** MUTATION m1: each destination sentence the cloud rung shows, literally. */
    @Test fun eachDestinationSentenceIsTodays() {
        val expected = mapOf(
            Provider.OPENAI to "Your dictated text and up to 50 saved custom words, along with any aliases for those words, are sent to OpenAI when this provider is used.",
            Provider.GEMINI to "Your dictated text and up to 50 saved custom words, along with any aliases for those words, are sent to Google Gemini when this provider is used.",
            Provider.CLAUDE to "Your dictated text and up to 50 saved custom words, along with any aliases for those words, are sent to Anthropic Claude when this provider is used.",
            Provider.SELF_HOSTED_POLISH to "Your dictated text and up to 50 saved custom words, along with any aliases for those words, are sent to the configured self-hosted endpoint when used.",
        )
        assertEquals(Provider.entries.toSet(), expected.keys)
        expected.forEach { (provider, sentence) -> assertEquals(provider.name, sentence, provider.disclosure().summary) }
    }

    /** Binding check: changing `CustomVocabularyFormatter.MAX_WORDS` must force a deliberate disclosure review. */
    @Test fun disclosureWordLimitMatchesCustomVocabularyFormatterCap() {
        assertEquals(50, CustomVocabularyFormatter.MAX_WORDS)
        val clause = "up to ${CustomVocabularyFormatter.MAX_WORDS} saved custom words, along with any aliases for those words"
        Provider.entries.forEach { provider ->
            assertTrue("$provider disclosure names formatter cap", provider.disclosure().summary.contains(clause))
        }
    }

    /** GR-NO-DASHES: no user-facing provider disclosure carries an em-dash or en-dash. */
    @Test fun noProviderDisclosureCarriesEmOrEnDash() {
        Provider.entries.forEach { provider ->
            val summary = provider.disclosure().summary
            assertFalse("$provider disclosure carries a dash: $summary", summary.contains('—') || summary.contains('–'))
        }
    }

    /** #310, MUTATIONS m3 and m4: a fresh setup offers exactly these tiles, chosen by capability, in this order. */
    @Test fun theSetupTilesAreTheProvidersThatOfferOne() {
        assertEquals(listOf(Provider.OPENAI, Provider.GEMINI, Provider.CLAUDE), CloudProviders)
        assertFalse(Provider.SELF_HOSTED_POLISH.capabilities().offeredAsSetupTile)
    }

    /** MUTATION m5: both per-provider tables stay exhaustive, so a new provider breaks the build instead of inheriting a row. */
    @Test fun bothProviderTablesHaveNoElse() {
        val source = File("src/main/java/com/envi/wispr/providers/Provider.kt").readText()
        assertFalse("no else branch in Provider.kt's per-provider tables", Regex("""\belse\s*->""").containsMatchIn(source))
    }
}
