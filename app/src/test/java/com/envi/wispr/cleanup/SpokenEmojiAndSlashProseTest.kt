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
            "No emoji — please",
            "No emoji should appear",
            "Pick emoji from the menu",
            "Pick emoji and stickers",
            "Cool emoji are hard to find",
            "Could emoji work here",
            "Should emoji appear there",
            "Use a cool emoji",
            "I want no emoji",
            "That's no emoji",
            "There\u2019s no emoji",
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
        val boundaryControls = listOf(
            "It was pure fire. Emoji are great.",
            "It was pure fire! Emoji are great.",
            "I got a star.\nEmoji make chats fun",
            "Turn it on. Arrow emoji are easier to read.",
            "Turn it on! Arrow emoji are easier to read.",
            "Scroll up. Button emoji look better here.",
            "Scroll up! Button emoji look better here.",
            "Thumbs\u2028up emoji",
            "Thumbs / up emoji",
        )
        boundaryControls.forEach { input ->
            assertEquals(input, input, DeterministicCleanup.apply(input, defaultOpts).text)
        }
        assertEquals("I saw a red.\n❤️", DeterministicCleanup.apply("I saw a red.\nHeart emoji", defaultOpts).text)
        assertEquals("🤶", SpokenEmojiFormatter.format("Mrs. Claus emoji"))
        assertEquals("🔛", SpokenEmojiFormatter.format("ON! arrow emoji"))
        assertEquals("🆙", SpokenEmojiFormatter.format("UP! button emoji"))
    }

    @Test fun p1_8_ordinaryVerbAndNounSlashSurvivesWithSpokenPunctuationOff() {
        val proseAndExpected = listOf(
            "Companies slash prices during Black Friday" to "Companies slash prices during Black Friday",
            "Companies slash emissions in winter" to "Companies slash emissions in winter",
            "Airlines slash fares in January" to "Airlines slash fares in January",
            "Banks slash interest rates" to "Banks slash interest rates",
            "Banks slash interest payments" to "Banks slash interest payments",
            "Please slash prices before Friday" to "Please slash prices before Friday",
            "Companies often slash budgets in Q4" to "Companies often slash budgets in Q4",
            "Slash costs." to "Slash costs.",
            "Deep slash wounds need stitches" to "Deep slash wounds need stitches",
            "Slash fiction is popular online" to "Slash fiction is popular online",
            "Slash played guitar last night" to "Slash played guitar last night",
            "Slash performs tonight" to "Slash performs tonight",
            "Come back to slash prices" to "Come back to slash prices",
            "The goal: slash expenses" to "The goal: slash expenses",
        )
        proseAndExpected.forEach { (input, expected) ->
            assertEquals(input, expected, DeterministicCleanup.apply(input, defaultOpts).text)
        }
        // Positive slash controls still convert.
        assertEquals("A/B", DeterministicCleanup.apply("A slash B", defaultOpts).text)
        assertEquals("pass/fail", DeterministicCleanup.apply("pass slash fail", defaultOpts).text)
        assertEquals("https://example.com/docs", DeterministicCleanup.apply("https: slash slash example.com slash docs", defaultOpts).text)
        assertEquals("https://example.com/docs", DeterministicCleanup.apply("https colon slash slash example.com slash docs", CleanupOptions(spokenPunctuation = true)).text)
        assertEquals("run /inventory", DeterministicCleanup.apply("run slash inventory", defaultOpts).text)
        assertEquals("the band/rocked", DeterministicCleanup.apply("the band forward slash rocked", defaultOpts).text)
        assertEquals("go back to /plan when done", DeterministicCleanup.apply("go back to slash plan when done", defaultOpts).text)
        assertEquals("/inventory", DeterministicCleanup.apply("Slash inventory", defaultOpts).text)
        assertEquals("/inventory", DeterministicCleanup.apply("forward slash inventory", defaultOpts).text)
        assertEquals("The /inventory command lists stock", DeterministicCleanup.apply("The slash inventory command lists stock", defaultOpts).text)
        assertEquals("Switch to /inventory", DeterministicCleanup.apply("Switch to slash inventory", defaultOpts).text)
        assertEquals("Go straight to /inventory", DeterministicCleanup.apply("Go straight to slash inventory", defaultOpts).text)
        assertEquals("Go directly to /inventory", DeterministicCleanup.apply("Go directly to slash inventory", defaultOpts).text)
        assertEquals("Move over to /inventory", DeterministicCleanup.apply("Move over to slash inventory", defaultOpts).text)
        assertEquals("Go back to /inventory when done", DeterministicCleanup.apply("Go back to slash inventory when done", defaultOpts).text)
        assertEquals("Kick off /inventory", DeterministicCleanup.apply("Kick off slash inventory", defaultOpts).text)
        assertEquals("Okay /inventory", DeterministicCleanup.apply("Okay slash inventory", defaultOpts).text)
        assertEquals("For billing, /inventory", DeterministicCleanup.apply("For billing, slash inventory", defaultOpts).text)
        assertEquals("Use /help and /inventory", DeterministicCleanup.apply("Use slash help and slash inventory", defaultOpts).text)
        assertEquals("Use /help, /inventory", DeterministicCleanup.apply("Use slash help, slash inventory", defaultOpts).text)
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
        // SpokenSlash keeps lowercase "and" and command state across "Acme Inc."; DeterministicCleanup.formatText uppercases after ". ".
        assertEquals(
            "Use /help at Acme Inc. and /exit",
            SpokenSlash.apply("Use slash help at Acme Inc. and slash exit", punctuation = false),
        )
        assertEquals(
            "Use /help at Acme Inc. And /exit",
            DeterministicCleanup.apply("Use slash help at Acme Inc. and slash exit", defaultOpts).text,
        )
        assertEquals(
            "I moved to Acme Inc. /help works here",
            DeterministicCleanup.apply("I moved to Acme Inc. Slash help works here", defaultOpts).text,
        )
        assertEquals(
            "I moved to Acme Inc. /help works here",
            DeterministicCleanup.apply("I moved to Acme Inc.  Slash help works here", defaultOpts).text,
        )
        assertEquals(
            "I moved to Acme Inc.  /help works here",
            SpokenSlash.apply("I moved to Acme Inc.  Slash help works here", punctuation = false),
        )
        assertEquals(
            "I moved to Acme Inc.\u00A0/help works here",
            DeterministicCleanup.apply("I moved to Acme Inc.\u00A0Slash help works here", defaultOpts).text,
        )
        assertEquals(
            "I moved to Acme Inc. \"/help works here\"",
            DeterministicCleanup.apply("I moved to Acme Inc. \"Slash help works here\"", defaultOpts).text,
        )
        assertEquals(
            "Use /help at Acme Inc. And slash exit remains available",
            DeterministicCleanup.apply("Use slash help at Acme Inc. And slash exit remains available", defaultOpts).text,
        )
        assertEquals(
            "Use /help at Acme Inc. And slash exit remains available",
            DeterministicCleanup.apply("Use slash help at Acme Inc.  And slash exit remains available", defaultOpts).text,
        )
        assertEquals(
            "Use /help at Acme Inc.  And slash exit remains available",
            SpokenSlash.apply("Use slash help at Acme Inc.  And slash exit remains available", punctuation = false),
        )
        assertEquals(
            "Use /help at Acme Inc. \u201CAnd slash exit remains available\u201D",
            DeterministicCleanup.apply("Use slash help at Acme Inc. \u201CAnd slash exit remains available\u201D", defaultOpts).text,
        )
        assertEquals(
            "I work in the finance dept. /help works here",
            DeterministicCleanup.apply("I work in the finance dept. Slash help works here", defaultOpts).text,
        )
        assertEquals(
            "Use /help for reports, etc. And slash exit remains available",
            DeterministicCleanup.apply("Use slash help for reports, etc. And slash exit remains available", defaultOpts).text,
        )
        assertEquals(
            "the (at Acme Inc. today)",
            SpokenSymbols.apply("the open paren at Acme Inc. today close paren", keepWordGap = true),
        )
        assertEquals(
            "the (at Acme Inc. Today)",
            DeterministicCleanup.apply("the open paren at Acme Inc. today close paren", CleanupOptions(spokenPunctuation = true)).text,
        )
        assertEquals(
            "the open paren at Acme Inc. Next week close paren",
            DeterministicCleanup.apply("the open paren at Acme Inc. Next week close paren", CleanupOptions(spokenPunctuation = true)).text,
        )
    }
}
