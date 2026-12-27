package com.envi.wispr.privacy

import com.envi.wispr.providers.CustomVocabularyFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome: the constants the Privacy page renders (`PrivacyDisclosures`); the rendered page itself is checked
 * by `CloudDisclosureAndPrivacyPageDeviceTest`. The offline constant and policy fallback hint are compared whole; the
 * telemetry constant is checked for exact clauses. When this fails, the Privacy page misstates what leaves the phone
 * for cloud polish, omits the fallback URL when no browser is available, or carries forbidden dashes.
 */
class PrivacyPageSentencesTest {
    @Test fun theOnDeviceSentenceIsTodays() {
        assertEquals(
            "Your voice stays on this phone. Audio never leaves it. Your dictated words stay here too, unless you " +
                "connect a cloud AI provider or self-hosted server for polish; then your dictated text and up to 50 saved custom words, " +
                "along with any aliases for those words, go straight to that provider or server.",
            PrivacyDisclosures.ON_DEVICE_SUMMARY,
        )
    }

    /** Binding check: changing `CustomVocabularyFormatter.MAX_WORDS` must force a deliberate Privacy page copy review. */
    @Test fun onDeviceSummaryMatchesCustomVocabularyFormatterCap() {
        assertEquals(50, CustomVocabularyFormatter.MAX_WORDS)
        assertTrue(
            PrivacyDisclosures.ON_DEVICE_SUMMARY.contains(
                "up to ${CustomVocabularyFormatter.MAX_WORDS} saved custom words, along with any aliases for those words",
            ),
        )
    }

    @Test fun thePolicyUnavailableHintNamesThePolicyAddress() {
        assertEquals(
            "Could not open a browser on this phone. Read the policy at enviouswispr.com/privacy-policy.",
            PrivacyDisclosures.POLICY_UNAVAILABLE_HINT,
        )
        val bareUrl = PrivacyDisclosures.POLICY_URL.removePrefix("https://").removeSuffix("/")
        assertTrue(PrivacyDisclosures.POLICY_UNAVAILABLE_HINT.contains(bareUrl))
    }

    /** GR-NO-DASHES: no Privacy page disclosure constant carries an em-dash or en-dash. */
    @Test fun noPrivacyDisclosureCarriesEmOrEnDash() {
        val all = listOf(
            PrivacyDisclosures.ON_DEVICE_SUMMARY,
            PrivacyDisclosures.CONTACTS_IMPORT,
            PrivacyDisclosures.TELEMETRY_SUMMARY,
            PrivacyDisclosures.DETAILED_LOG,
            PrivacyDisclosures.FEEDBACK,
            PrivacyDisclosures.TELEMETRY_VENDORS,
            PrivacyDisclosures.POLICY_UNAVAILABLE_HINT,
        )
        all.forEach { sentence ->
            assertFalse("privacy copy carries a dash: $sentence", sentence.contains('—') || sentence.contains('–'))
        }
    }

    /** #656: the summary names the earbud facts a dictation row carries. */
    @Test fun theTelemetrySummaryNamesTheEarbudFacts() {
        val expected = "when a dictation tries to use Bluetooth earbuds, their make (never their name), how they connected, how loud their microphone got while the app waited for it and whether a call or another app was using a microphone"
        assertEquals(true, PrivacyDisclosures.TELEMETRY_SUMMARY.contains(expected))
    }

    /** #622: `TELEMETRY_SUMMARY` contains this exact clause naming the launch row's new auto-paste and battery facts. */
    @Test fun theTelemetrySummaryNamesTheAutoPasteFacts() {
        val expected = "whether auto-paste is on and connected, its recorded stop status, the app’s most recent recorded exit reason " +
            "and approximate age, whether the accessibility shortcut is assigned, and the app’s battery and background status"
        assertEquals(true, PrivacyDisclosures.TELEMETRY_SUMMARY.contains(expected))
    }
}
