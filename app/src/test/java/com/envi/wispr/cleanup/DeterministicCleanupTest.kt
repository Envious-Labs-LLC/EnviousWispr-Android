package com.envi.wispr.cleanup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeterministicCleanupTest {
    /**
     * Product Outcome. When this fails the user watches a word they actually said disappear from the text
     * that gets inserted. Added with #36, which made 24 more languages reachable and therefore made the
     * collision reachable; `err` was already broken in English before that. Owner of the wider sweep: #107.
     */
    @Test fun realWordsThatLookLikeFillersSurvive() {
        fun clean(input: String) = DeterministicCleanup.apply(input, CleanupOptions()).text

        // English, and this one was live before any language work: `err` is a verb.
        assertEquals("To err is human", clean("To err is human"))
        // German preposition, Portuguese article, Croatian noun. All inside Parakeet v3's 25 languages.
        assertEquals("Wir treffen uns um drei", clean("Wir treffen uns um drei"))
        assertEquals("Eu quero um cafe", clean("Eu quero um cafe"))
        assertEquals("Um je bistar", clean("Um je bistar"))

        // The six that stayed are not words in those languages, so filler removal still does its job.
        assertEquals("hold on", clean("Uh, hold on"))
        assertEquals("let me see", clean("Hmm, let me see"))
    }

    @Test fun removesFillersAndExplicitCommands() {
        val result = DeterministicCleanup.apply(
            "uh hello comma thumbs up emoji",
            CleanupOptions(spokenPunctuation = true),
        )
        assertEquals("hello, 👍", result.text)
        assertTrue(result.changed)
        assertTrue(!result.recovered)
    }

    /** Product Outcome: recognizer marks beside a spoken command must not insert doubled punctuation. */
    @Test fun spokenCommandsAbsorbOnlyTheirIdenticalAdjacentRecognizerMarks() {
        val cases = listOf(
            "Hello, comma world full stop." to "Hello, world.",
            "Hello,, comma world full stop.." to "Hello, world.",
            "Hello comma, world" to "Hello, world",
            "Hello? question mark" to "Hello?",
            "Hello question mark?" to "Hello?",
            "Hello! exclamation mark!" to "Hello!",
            "Hello exclamation point!" to "Hello!",
            "Hello; semicolon world" to "Hello; world",
            "Hello semicolon; world" to "Hello; world",
            "Hello: colon world" to "Hello: world",
            "Hello colon: world" to "Hello: world",
            "Hello. period." to "Hello.",
            "HELLO,\tCOMMA WORLD FULL STOP." to "HELLO, WORLD.",
            "Heading\nHello comma, world full stop." to "Heading\nHello, world.",
        )
        cases.forEach { (input, expected) ->
            assertEquals(input, expected, DeterministicCleanup.apply(input, CleanupOptions(spokenPunctuation = true)).text)
        }
    }

    @Test fun recognizerMarkPreparationDoesNotMergeExplicitCommandsOrTheirAliases() {
        val cases = listOf(
            "Hello period full stop" to "Hello..",
            "Hello full stop period" to "Hello..",
            "Hello comma comma" to "Hello,,",
            "The report is ready exclamation mark exclamation point" to "The report is ready!!",
            "The report is ready exclamation point exclamation mark" to "The report is ready!!",
        )
        cases.forEach { (input, expected) ->
            assertEquals(input, expected, DeterministicCleanup.apply(input, CleanupOptions(spokenPunctuation = true)).text)
        }
    }

    /** Product Outcome. When this fails a dictated list of numbers is delivered as one invented total. */
    @Test fun aListOfNumbersIsNeverAddedUp() {
        val cases = listOf(
            "this 40, 20, 10 percent" to "this 40, 20, 10%",
            "this 40 20 10 percent" to "this 40 20 10 percent",
            "it was 100 20 percent" to "it was 100 20 percent",
            "it cost 100 and 5 dollars" to "it cost \$105",
            "it cost 1,500 dollars" to "it cost \$1,500",
            "The survey showed 20 45 100 percent" to "The survey showed 20 45 100 percent",
            "The options are 250 1000 dollars" to "The options are 250 1000 dollars",
            "The increases were 20 45 100.5 percent" to "The increases were 20 45 100.5%",
            "The lot sizes are 20 45 100 square feet" to "The lot sizes are 20 45 100 square feet",
            "The lots are 100 250 1000 square feet" to "The lots are 100 250 1000 square feet",
            "we counted 20 45 100 people" to "we counted 20 45 100 people",
            "the options are 250 1000 and 3000 dollars" to "the options are 250 1000 and 3000 dollars",
            "call 555 123 4567" to "call 555-123-4567",
            "call 555 1234 and 555 5678" to "call 555-1234 and 555-5678",
            "call five five five one two three four" to "call 555-1234",
            "Call us at 555 123 4567 day or night" to "Call us at 555-123-4567 day or night",
            "My number is 555 123 4567 and 2 days later they called" to "My number is 555-123-4567 and 2 days later they called",
            "Text 555 123 4567 and 10 percent comes off" to "Text 555-123-4567 and 10 percent comes off",
            "The rates were 1.5 250 1000" to "The rates were 1.5 250 1000",
            "The tiers are \$250 500 1000" to "The tiers are \$250 500 1000",
            "My birthday is 5 12 1990" to "My birthday is 5 12 1990",
            "The date is 1 15 2026" to "The date is 1 15 2026",
            "The split is 100 50 25" to "The split is 100 50 25",
            "We tried 100 200 1000 samples" to "We tried 100 200 1000 samples",
            "The growth was zero 5 10 percent" to "The growth was zero 5 10 percent",
            "The doses are 1, .5, and .25 mg" to "The doses are 1, .5, and .25 mg",
            "It cost 1,50,000 dollars" to "It cost 1,50,000 dollars",
            "It costs \$100 and 50 cents" to "It costs \$100 and \$0.50",
            "It costs between \$20 and 30 dollars" to "It costs between \$20 and \$30",
            "My mobile is 082 555 1234" to "My mobile is 082-555-1234",
            "It weighs 10 oh 5 pounds" to "It weighs 1005 pounds",
            "Send it to 555 123 4567 and \$20, please" to "Send it to 555-123-4567 and \$20, please",
            "Text 555 123 4567 and 10.5 percent comes off" to "Text 555-123-4567 and 10.5% comes off",
            "it is one oh five degrees" to "it is 105 degrees",
        )
        cases.forEach { (input, expected) -> assertEquals(input, expected, DeterministicCleanup.apply(input).text) }
    }

    /** Product Outcome. When this fails the user sees an hour rewritten that was already right. */
    @Test fun anHourTheEngineWroteInDigitsStaysAsItIs() {
        val cases = listOf(
            "Meet me at 3 o'clock" to "Meet me at 3 o'clock",
            "Meet me at 3 o\u2019clock" to "Meet me at 3 o\u2019clock",
            "Meet me at three o'clock" to "Meet me at 3:00",
        )
        cases.forEach { (input, expected) -> assertEquals(input, expected, DeterministicCleanup.apply(input).text) }
    }

    /** Product Outcome. When this fails stray marks and spaces are left around what the user dictated. */
    @Test fun theEnginesOwnMarksBesideSpokenCommandsAreDropped() {
        val cases = listOf(
            "We need three things. Colon eggs. Comma milk." to "We need three things: eggs, milk.",
            "Hello there. New line. World" to "Hello there.\nWorld",
            "alpha new line beta" to "alpha\nbeta",
            "First item new line. Second item" to "First item\nSecond item",
            "See you tomorrow new line." to "See you tomorrow.",
            "Option 1 new line .5 is the threshold" to "Option 1\n.5 is the threshold",
            "Option 1 new paragraph .5 is the threshold" to "Option 1\n\n.5 is the threshold",
            "eggs new line period milk" to "eggs\n. Milk",
            "John Jr. comma please sit" to "John Jr., please sit",
            "He said \"see you\"? Period." to "He said \"see you\".",
            "Great job \uD83D\uDC4D, comma, see you soon" to "Great job \uD83D\uDC4D, see you soon",
            "I love C#. Period. See you" to "I love C#. See you",
            "That is great! New line! See you soon" to "That is great!\nSee you soon",
            "We won. New paragraph: next steps" to "We won.\n\nNext steps",
            "He said \"I am done. New line.\"" to "He said \"I am done.\n\"",
            "New line." to "New line.",
            "New paragraph." to "New paragraph.",
        )
        cases.forEach { (input, expected) ->
            assertEquals(input, expected, DeterministicCleanup.apply(input, CleanupOptions(spokenPunctuation = true)).text)
        }
    }

    @Test fun spokenCommandPreparationPreservesEllipsesMixedMarksAndUnrelatedText() {
        val cases = listOf(
            "Hello... period" to "Hello....",
            "Hello period..." to "Hello....",
            "Hello… period" to "Hello….",
            "Hello?! question mark" to "Hello?!?",
            "Hello question mark?!" to "Hello??!",
            "Hello. comma world" to "Hello, world",
            "Hello, period" to "Hello.",
            "commander periodical" to "commander periodical",
            "Hello... world?!" to "Hello... World?!",
        )
        cases.forEach { (input, expected) ->
            assertEquals(input, expected, DeterministicCleanup.apply(input, CleanupOptions(spokenPunctuation = true)).text)
        }
    }

    @Test fun recognizerMarkPreparationDoesNotCrossLineOrSuffixWordBoundaries() {
        val cases = listOf(
            "Hello,\ncomma world" to "Hello\n, world",
            "Hello comma\n, world" to "Hello,\n, world",
            "Hello comma,world" to "Hello,,world",
            "Hello, commas" to "Hello, commas",
        )
        cases.forEach { (input, expected) ->
            assertEquals(input, expected, DeterministicCleanup.apply(input, CleanupOptions(spokenPunctuation = true)).text)
        }
    }

    @Test fun punctuationOffAndEstablishedForeignLanguageKeepRecognizerCommands() {
        val input = "Hello, comma world full stop."
        assertEquals(input, DeterministicCleanup.apply(input, CleanupOptions(spokenPunctuation = false)).text)
        assertEquals(input, DeterministicCleanup.apply(input, CleanupOptions(spokenPunctuation = true), CleanupLanguage.Known("de")).text)
    }

    @Test fun disabledOptionsLeaveCommandsAlone() {
        val result = DeterministicCleanup.apply("uh hello comma", CleanupOptions(false, false, false))
        assertEquals("uh hello comma", result.text)
    }

    @Test fun polishPipelineHonorsEachCleanupToggleIndependently() {
        val raw = "uh send thumbs up emoji comma literally"

        assertEquals(
            "uh send 👍 comma literally",
            PolishPipeline.run(
                raw,
                CleanupOptions(removeFillers = false, spokenEmoji = true, spokenPunctuation = false),
            ).text,
        )
        assertEquals(
            "send thumbs up emoji comma literally",
            PolishPipeline.run(
                raw,
                CleanupOptions(removeFillers = true, spokenEmoji = false, spokenPunctuation = false),
            ).text,
        )
        assertEquals(
            "uh send thumbs up emoji, literally",
            PolishPipeline.run(
                raw,
                CleanupOptions(removeFillers = false, spokenEmoji = false, spokenPunctuation = true),
            ).text,
        )
        assertEquals(
            raw,
            PolishPipeline.run(
                raw,
                CleanupOptions(removeFillers = false, spokenEmoji = false, spokenPunctuation = false),
            ).text,
        )
    }

    @Test fun rejectsMeaningDroppingOutput() {
        val result = DeterministicCleanup.apply("uh ".repeat(30))
        assertTrue(result.recovered)
        assertEquals("uh ".repeat(30).trim(), result.text)
    }

    @Test fun modelReceivesCleanedText() {
        var seen = ""
        // Four words or more, so the too-short bypass (#2) lets the model see the cleaned text.
        val result = PolishPipeline.run(
            "uh envious whisper comma works well today",
            CleanupOptions(spokenPunctuation = true),
        ) { cleaned ->
            seen = cleaned
            "enviouswispr works well today"
        }
        assertEquals("enviouswispr works well today", result.text)
        assertEquals("envious whisper, works well today", seen)
        assertTrue(result.usedModel)
    }

    @Test fun unsafeAndBlankModelOutputRecoverToCleanedText() {
        val unsafe = PolishPipeline.run("hello world from the model") { "x".repeat(300) }
        assertEquals("hello world from the model", unsafe.text)
        assertTrue(unsafe.recovered)
        val blank = PolishPipeline.run("uh hello there my friend") { " " }
        assertEquals("hello there my friend", blank.text)
        assertTrue(blank.recovered)
    }

    @Test fun recoveredCleanupSkipsModel() {
        var invoked = false
        val result = PolishPipeline.run("uh ".repeat(30) + "envious whisper") {
            invoked = true
            "model output"
        }
        assertTrue(!invoked)
        assertEquals("uh ".repeat(30).trim() + " envious whisper", result.text)
        assertTrue(result.recovered)
        assertTrue(!result.usedModel)
    }

    @Test fun formatsPhoneCodesAndYears() {
        assertEquals("my number is 055-512-3456", clean("my number is o five five five one two three four five six"))
        assertEquals("the code is 203", clean("the code is two zero three"))
        assertEquals("i was born in 1987", clean("i was born in nineteen eighty seven"))
        assertEquals("the release is 2026", clean("the release is two thousand twenty six"))
    }

    @Test fun formatsCurrencyPercentDecimalsAndCardinals() {
        assertEquals("we raised $80 million last year", clean("we raised eighty million dollars last year"))
        assertEquals("he paid $15.25", clean("he paid fifteen dollars and twenty five cents"))
        assertEquals("20% off", clean("twenty percent off"))
        assertEquals("the measurement is 3.5", clean("the measurement is three point five"))
        assertEquals("945 people came", clean("nine hundred forty five people came"))
        assertEquals("i have two cats", clean("i have two cats"))
    }

    @Test fun formatsDatesTimesOrdinalsAndRanges() {
        assertEquals("meet June 2, 2026 at 3:05 PM", clean("meet june second twenty twenty six at three oh five p m"))
        assertEquals("the 20th century", clean("the twentieth century"))
        assertEquals("between 3-7", clean("between three and seven"))
        assertEquals("use 2 by 4 by 6 boards", clean("use two by four by six boards"))
        assertEquals("the date is 4/6/2021", clean("the date is four slash six slash two thousand twenty one"))
    }

    @Test fun formatsEmailUrlsAndTheirPaths() {
        assertEquals("email alice@example.com", clean("email alice at example dot com"))
        assertEquals("open example.com/docs/start", clean("open example dot com slash docs slash start"))
        assertEquals("open docs.xyz/page", clean("open docs.xyz slash page"))
    }

    @Test fun preservesAmbiguousNaturalSpeech() {
        assertEquals("there were one twenty people there", clean("there were one twenty people there"))
        assertEquals("One thing that i want", clean("One thing that i want"))
        assertEquals("we ate at Five Guys", clean("we ate at Five Guys"))
        assertEquals("do it one by one", clean("do it one by one"))
        assertEquals("wait a quarter to five", clean("wait a quarter to five"))
    }

    @Test fun spokenPunctuationIsOptIn() {
        assertEquals("the grace period expires", DeterministicCleanup.apply("the grace period expires").text)
        assertEquals(
            "hello,",
            DeterministicCleanup.apply(
                "hello comma",
                CleanupOptions(removeFillers = false, spokenEmoji = false, spokenPunctuation = true),
            ).text,
        )
    }

    @Test fun spokenBracketsAndQuotesTakeTheEnginesPauseCommas() {
        val spoken = CleanupOptions(spokenPunctuation = true)
        mapOf(
            "The meeting is on Tuesday, open paren, urgent, close paren, and it starts at noon." to
                "The meeting is on Tuesday, (urgent), and it starts at noon.",
            "Open parenthesis x comma close parenthesis" to "(x,)",
            "She said open quote I will be there. close quote" to "She said \"I will be there.\"",
            "Save it as report underscore final" to "Save it as report_final",
            "Use an asterisk for the footnote" to "Use an asterisk for the footnote",
            // A pair is a command when either end is, so a quote that ends in "that" still closes.
            "She said open quote I love that close quote and left" to "She said \"I love that\" and left",
            "Label this open quote Final draft close quote" to "Label this \"Final draft\"",
            "Type the open quote and then the close quote" to "Type the open quote and then the close quote",
            "Set count to 10 new line underscore total equals sign 10" to "Set count to 10\n_total = 10",
            "Hello. New line. Underscore total" to "Hello.\n_total",
            "Hello. New line. Hyphen milk" to "Hello.\n-milk",
            "Hello. New paragraph! Asterisk milk" to "Hello.\n\n* milk",
            "Put it in x comma underscore y" to "Put it in x,_y",
            "The field is colon_total" to "The field is colon_total",
            // The engine writes a full stop at a pause, and none belongs just inside a pair or twice around its end.
            "We met Sam. Open paren. The new guy. Close paren. And talked." to "We met Sam. (The new guy.) And talked.",
            "She said, open quote. I need this. Close quote." to "She said, \"I need this.\"",
            "Press hash sign. Then enter" to "Press #. Then enter",
            "The error says missing open brace. I fixed it" to "The error says missing {. I fixed it",
            "We hired a firm open paren Acme Inc. close paren. They are good" to "We hired a firm (Acme Inc.). They are good",
            "I met my open quote Mr. Perfect. Close quote. He left" to "I met my \"Mr. Perfect.\" He left",
            "Open quote my open quotes are up. We win. Close quote." to "\"my open quotes are up. We win.\"",
            // Everyday words that are not commands.
            "The open paren and close paren are missing" to "The open paren and close paren are missing",
            "Our open quotes are up. We will close quotes by Friday" to "Our open quotes are up. We will close quotes by Friday",
            "The quote unquote expert told me to wait" to "The quote unquote expert told me to wait",
            "She said open quote I am done unquote and left" to "She said \"I am done\" and left",
            "We use underscore.js in the app" to "We use underscore.js in the app",
            "Come on Friday, plus sign up for the newsletter" to "Come on Friday, plus sign up for the newsletter",
            "Make two vertical bar charts for the deck" to "Make two vertical bar charts for the deck",
            "open angle bracket backslash path close angle bracket" to "<\\path>",
            // Shorter than a quarter of what was said: still delivered with its capital and spacing.
            "question mark! see open parenthesis, close parenthesis" to "? See ()",
        ).forEach { (said, delivered) -> assertEquals(said, delivered, DeterministicCleanup.apply(said, spoken).text) }
    }

    @Test fun spokenBracketsStayWordsWithTheSwitchOffOrInAnotherLanguage() {
        val said = "Note open paren urgent close paren"
        assertEquals(said, DeterministicCleanup.apply(said).text)
        assertEquals(
            said,
            DeterministicCleanup.apply(said, CleanupOptions(spokenPunctuation = true), CleanupLanguage.Known("de")).text,
        )
    }

    @Test fun emojiRequiresAnExplicitNonDiscussionTrigger() {
        assertEquals("fire weather", DeterministicCleanup.apply("fire weather").text)
        assertEquals("send a 🔥", DeterministicCleanup.apply("send a fire emoji").text)
        assertEquals("the fire emoji feature", DeterministicCleanup.apply("the fire emoji feature").text)
        assertEquals(
            "the fire emoji keyboard is missing",
            DeterministicCleanup.apply("the fire emoji keyboard is missing").text,
        )
        assertEquals(
            "the heart emoji character",
            DeterministicCleanup.apply("the heart emoji character").text,
        )
    }

    @Test fun preservesIntentionalRepetition() {
        assertEquals("this is very very important", DeterministicCleanup.apply("this is very very important").text)
    }

    @Test fun protectsDurationNounsOwnedByMac() {
        assertEquals("30 second introduction", clean("thirty second introduction"))
        assertEquals("30 second lead", clean("thirty second lead"))
    }

    @Test fun cleanupIsStableAndFailsBackToOriginalOnMeaningLoss() {
        val once = clean("email alice at example dot com comma call two one two five five five zero one four seven")
        assertEquals(once, clean(once))
        val lossy = DeterministicCleanup.apply("uh ".repeat(30))
        assertTrue(lossy.recovered)
        assertEquals("uh ".repeat(30).trim(), lossy.text)
    }

    /** Product Outcome: a spoken "and" goes missing before an amount when these rows fail (#674). */
    @Test fun aSpokenAndBeforeANumberIsKept() {
        listOf(
            "I have a coupon and 20 percent off" to "I have a coupon and 20% off",
            "He gave me a card and five dollars" to "He gave me a card and $5",
            "and five dollars more" to "and $5 more",
            "five dollars and ten dollars" to "$5 and $10",
            "cats and fifteen percent" to "cats and 15%",
            "and fifty thousand dollars" to "and $50,000",
            "and three point five miles" to "and 3.5 miles",
            "and twenty first" to "and 21st",
            "March third and five people came" to "March third and five people came",
            "and five to ten people" to "and 5-10 people",
            "a photo and five by seven frame" to "a photo and 5 by 7 frame",
        ).forEach { (spoken, delivered) -> assertEquals(spoken, delivered, clean(spoken)) }
    }

    /** Product Outcome: "and" inside a number or a spoken time stops counting when these rows fail (#674). */
    @Test fun anAndInsideANumberOrATimeStillCounts() {
        listOf(
            "a hundred and five dollars" to "$105",
            "two dollars and fifty cents" to "$2.50",
            "Set the alarm for five and ten p m" to "Set the alarm for 5:10 PM",
        ).forEach { (spoken, delivered) -> assertEquals(spoken, delivered, clean(spoken)) }
    }

    private fun clean(input: String): String = DeterministicCleanup.apply(
        input,
        CleanupOptions(spokenPunctuation = true),
    ).text
}
