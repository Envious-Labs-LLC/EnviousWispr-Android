package com.envi.wispr.cleanup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Product Outcome (P1-4, P1-8, P1-9, P2-4): default-on emoji & slash passes must not corrupt ordinary English prose. */
class SpokenEmojiAndSlashProseTest {
    private val defaultOpts = CleanupOptions() // spokenEmoji = true, spokenPunctuation = false

    @Test fun p1_4_commonProseWordsBeforeEmojiAreNotHijacked() {
        val controls = listOf(
            "Delete my emoji",
            "Try our emoji",
            "Send some emoji",
            "That's not emoji",
            "That's a good emoji",
            "That's a cute emoji",
            "Pick the best emoji",
            "We need better emoji",
            "Use a custom emoji",
            "Add emoji support",
            "Use both emoji",
            "Try the other emoji",
            "Send a single emoji",
            "Drop emoji here",
            "No emoji please",
            "Pick emoji from the menu",
            "Could emoji work here",
            "Should emoji appear there",
            "Use a cool emoji",
            "I want no emoji",
            "That's no emoji",
        )
        controls.forEach { input ->
            assertEquals(input, input, DeterministicCleanup.apply(input, defaultOpts).text)
        }
        // Positive controls and #754 ICON discussion-guard invariant continue passing.
        assertEquals("👍", DeterministicCleanup.apply("thumbs up emoji", defaultOpts).text)
        assertEquals("🔥", DeterministicCleanup.apply("fire emoji", defaultOpts).text)
        assertEquals("👍", DeterministicCleanup.apply("thumbz up emoji", defaultOpts).text)
        assertEquals("thumbs up emoji ICON", DeterministicCleanup.apply("thumbs up emoji ICON", defaultOpts).text)
        assertEquals("❌", SpokenEmojiFormatter.format("no emoji"))
        assertEquals("⛏", SpokenEmojiFormatter.format("pick emoji"))
        assertEquals("😎", SpokenEmojiFormatter.format("cool emoji"))
    }

    @Test fun p1_4_emojiMatcherDoesNotCrossSentenceOrLineBoundaries() {
        val crossSentence = "It was pure fire. Emoji are great."
        assertEquals(crossSentence, DeterministicCleanup.apply(crossSentence, defaultOpts).text)
        val crossExclaim = "It was pure fire! Emoji are great."
        assertEquals(crossExclaim, DeterministicCleanup.apply(crossExclaim, defaultOpts).text)
        val crossNewline = "I got a star.\nEmoji make chats fun"
        assertEquals(crossNewline, DeterministicCleanup.apply(crossNewline, defaultOpts).text)
        assertEquals("I saw a red.\n❤️", DeterministicCleanup.apply("I saw a red.\nHeart emoji", defaultOpts).text)
        assertEquals(
            "Turn it on. Arrow emoji are easier to read.",
            DeterministicCleanup.apply("Turn it on. Arrow emoji are easier to read.", defaultOpts).text,
        )
        assertEquals(
            "Scroll up. Button emoji look better here.",
            DeterministicCleanup.apply("Scroll up. Button emoji look better here.", defaultOpts).text,
        )
        assertEquals("🤶", SpokenEmojiFormatter.format("Mrs. Claus emoji"))
        assertEquals("🔛", SpokenEmojiFormatter.format("ON! arrow emoji"))
        assertEquals("🆙", SpokenEmojiFormatter.format("UP! button emoji"))
    }

    @Test fun p1_8_ordinaryVerbAndNounSlashSurvivesWithSpokenPunctuationOff() {
        val proseAndExpected = listOf(
            "Companies slash prices during Black Friday" to "Companies slash prices during Black Friday",
            "Airlines slash fares in January" to "Airlines slash fares in January",
            "Banks slash interest rates" to "Banks slash interest rates",
            "Please slash prices before Friday" to "Please slash prices before Friday",
            "Companies often slash budgets in Q4" to "Companies often slash budgets in Q4",
            "Slash costs." to "Slash costs.",
            "Deep slash wounds need stitches" to "Deep slash wounds need stitches",
            "Slash fiction is popular online" to "Slash fiction is popular online",
            "Slash played guitar last night" to "Slash played guitar last night",
            "Come back to slash prices" to "Come back to slash prices",
        )
        proseAndExpected.forEach { (input, expected) ->
            assertEquals(input, expected, DeterministicCleanup.apply(input, defaultOpts).text)
        }
        // Positive slash controls still convert.
        assertEquals("a/b", DeterministicCleanup.apply("a slash b", defaultOpts).text)
        assertEquals("https://example.com/docs", DeterministicCleanup.apply("https colon slash slash example.com slash docs", defaultOpts).text)
        assertEquals("run /inventory", DeterministicCleanup.apply("run slash inventory", defaultOpts).text)
        assertEquals("the band/rocked", DeterministicCleanup.apply("the band forward slash rocked", defaultOpts).text)
        assertEquals("go back to /plan when done", DeterministicCleanup.apply("go back to slash plan when done", defaultOpts).text)
        assertEquals("/inventory", DeterministicCleanup.apply("forward slash inventory", defaultOpts).text)
        assertEquals("The /inventory command lists stock", DeterministicCleanup.apply("The slash inventory command lists stock", defaultOpts).text)
        assertEquals("Switch to /inventory", DeterministicCleanup.apply("Switch to slash inventory", defaultOpts).text)
        assertEquals("Fees/taxes", DeterministicCleanup.apply("Fees forward slash taxes", defaultOpts).text)
        assertEquals("we need to forward slash costs", DeterministicCleanup.apply("we need to forward slash costs", defaultOpts).text)
    }

    @Test fun p1_9_ewsnipSentinelSurvivesSpokenSlashLowercasing() {
        val sentinel = "EWSNIP0123456789abcdef0123456789abcdef"
        assertEquals("/$sentinel", SpokenSlash.apply("slash $sentinel", punctuation = false))
        assertEquals("/$sentinel.", SpokenSlash.apply("slash $sentinel.", punctuation = false))
    }

    @Test fun p2_4_spokenSlashSentenceBreakHandlesExtendedAbbreviations() {
        assertFalse(SpokenSlash.sentenceBreak.containsMatchIn("at Acme Inc. and"))
        assertFalse(SpokenSlash.sentenceBreak.containsMatchIn("at Acme Corp. and"))
        assertTrue(SpokenSlash.sentenceBreak.containsMatchIn("sentence end. And"))
        assertEquals(
            "Use /help at Acme Inc. and /exit",
            DeterministicCleanup.apply("Use slash help at Acme Inc. and slash exit", defaultOpts).text,
        )
        assertEquals(
            "I moved to Acme Inc. /help works here",
            DeterministicCleanup.apply("I moved to Acme Inc. Slash help works here", defaultOpts).text,
        )
        assertEquals(
            "Use /help at Acme Inc. And slash exit remains available",
            DeterministicCleanup.apply("Use slash help at Acme Inc. And slash exit remains available", defaultOpts).text,
        )
        assertEquals(
            "I moved to Acme Inc.  /help works here",
            DeterministicCleanup.apply("I moved to Acme Inc.  Slash help works here", defaultOpts).text,
        )
        assertEquals(
            "Use /help at Acme Inc.  And slash exit remains available",
            DeterministicCleanup.apply("Use slash help at Acme Inc.  And slash exit remains available", defaultOpts).text,
        )
    }
}
