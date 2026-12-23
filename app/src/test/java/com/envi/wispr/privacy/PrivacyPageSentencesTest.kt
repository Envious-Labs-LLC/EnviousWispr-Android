package com.envi.wispr.privacy

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Product Outcome: the constants the Privacy page renders (`PrivacyDisclosures`); the rendered page is not checked.
 * The offline constant is compared whole; the telemetry constant is checked for one exact clause. The offline promise (#308): audio never leaves the phone,
 * and the words stay unless the user connects their own provider; it replaces the deleted per-provider table's OFFLINE
 * row and pins the copy the Play Data Safety audio answer relies on (MUTATION m7); whether that answer is true is not
 * checked here. What usage reports name (#622).
 */
class PrivacyPageSentencesTest {
    @Test fun theOnDeviceSentenceIsTodays() {
        assertEquals(
            "Your voice stays on this phone. Audio never leaves it. Your dictated words stay here too, unless you " +
                "connect your own AI provider for cloud polish; then the selected text goes straight to that provider under your key.",
            PrivacyDisclosures.ON_DEVICE_SUMMARY,
        )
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
