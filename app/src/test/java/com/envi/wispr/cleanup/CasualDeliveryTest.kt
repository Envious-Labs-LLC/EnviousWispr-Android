package com.envi.wispr.cleanup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Product Outcome: records only trailing full stops removed by casual mode so history and insertion know what changed. */
class CasualDeliveryTest {
    @Test fun onlyAFullStopCasualModeRemovedIsRemembered() {
        assertEquals(CasualDelivery('.'), CasualDelivery.between("See you at five.", "See you at five", casualMode = true))
        assertEquals(CasualDelivery('\u3002'), CasualDelivery.between("\u660E\u5929\u89C1\u3002", "\u660E\u5929\u89C1", casualMode = true))
        assertEquals(CasualDelivery(null), CasualDelivery.between("Are you coming?", "Are you coming?", casualMode = true))
        assertNull(CasualDelivery.between("See you at five.", "See you at five.", casualMode = false))
    }

    @Test fun s1CasualRegisterRecoversOmittedFullStopWithoutOverwritingOtherPunctuation() {
        assertEquals(
            CasualDelivery('.'),
            CasualDelivery.resolve(
                before = "see you at five",
                after = "see you at five",
                casualMode = true,
                modelAlreadyDropsFinalPeriod = true,
                languageCode = "en",
            ),
        )
        assertEquals(
            CasualDelivery('.'),
            CasualDelivery.resolve(
                before = "see you at 5",
                after = "see you at 5",
                casualMode = true,
                modelAlreadyDropsFinalPeriod = true,
                languageCode = "en",
            ),
        )
        assertEquals(
            CasualDelivery('\u3002'),
            CasualDelivery.resolve(
                before = "\u660E\u5929\u89C1",
                after = "\u660E\u5929\u89C1",
                casualMode = true,
                modelAlreadyDropsFinalPeriod = true,
                languageCode = "zh",
            ),
        )
        assertEquals(
            CasualDelivery('\u0964'),
            CasualDelivery.resolve(
                before = "\u0915\u0932 \u092E\u093F\u0932\u0924\u0947 \u0939\u0948\u0902",
                after = "\u0915\u0932 \u092E\u093F\u0932\u0924\u0947 \u0939\u0948\u0902",
                casualMode = true,
                modelAlreadyDropsFinalPeriod = true,
                languageCode = "hi",
            ),
        )

        // Never overwrite ?, !, commas, ellipses, quoted/parenthesized endings, dotted abbreviations, or German ordinals.
        for (preserved in listOf(
            "are you coming?",
            "no way!",
            "whoa\uFF01",
            "really\uFF1F",
            "well,",
            "wait...",
            "wait\u2026",
            "U.S.",
            "he said \"hi!\"",
            "he said \u201Chi!\u201D",
            "(really?)",
            "   ",
        )) {
            assertEquals(
                "[$preserved]",
                CasualDelivery(null),
                CasualDelivery.resolve(
                    before = preserved,
                    after = preserved,
                    casualMode = true,
                    modelAlreadyDropsFinalPeriod = true,
                    languageCode = "en",
                ),
            )
        }
        assertEquals(
            CasualDelivery(null),
            CasualDelivery.resolve(
                before = "am 3",
                after = "am 3",
                casualMode = true,
                modelAlreadyDropsFinalPeriod = true,
                languageCode = "de",
            ),
        )
        assertEquals(
            CasualDelivery(null),
            CasualDelivery.resolve(
                before = "see you at five.",
                after = "see you at five.",
                casualMode = true,
                modelAlreadyDropsFinalPeriod = true,
                spokenFinalFullStop = true,
                languageCode = "en",
            ),
        )
        assertNull(
            CasualDelivery.resolve(
                before = "see you at five",
                after = "see you at five",
                casualMode = false,
                modelAlreadyDropsFinalPeriod = true,
                languageCode = "en",
            ),
        )
        assertEquals(
            CasualDelivery(null),
            CasualDelivery.resolve(
                before = "see you at five",
                after = "see you at five",
                casualMode = true,
                modelAlreadyDropsFinalPeriod = false,
                languageCode = "en",
            ),
        )
    }
}
