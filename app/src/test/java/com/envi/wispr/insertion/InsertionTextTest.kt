package com.envi.wispr.insertion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome: guards cursor merge clamping, smart insertion spacing/capitalization/CJK rules,
 * repeated-word seam stripping, and continuation-seam detection in target fields.
 */
class InsertionTextTest {
    @Test
    fun insertsAtCursorWithoutChangingExistingText() {
        assertEquals(
            "hello brave world",
            InsertionText.mergeAtSelection("hello world", "brave ", 6, 6),
        )
    }

    @Test
    fun replacesOnlyTheSelectedRange() {
        assertEquals(
            "hello Android",
            InsertionText.mergeAtSelection("hello world", "Android", 6, 11),
        )
    }

    @Test
    fun clampsInvalidSelectionWithoutOverwritingOtherText() {
        assertEquals(
            "hello world!",
            InsertionText.mergeAtSelection("hello world", "!", 99, 120),
        )
    }

    @Test
    fun smartInsertionCapitalizesAndSpacesAtDocumentStart() {
        val payload = InsertionText.smartPayload("world", "hello", 0, 0)

        assertEquals("Hello ", payload)
        assertEquals("Hello world", InsertionText.mergeAtSelection("world", payload, 0, 0))
    }

    @Test
    fun smartInsertionAddsOnlyTheMissingMiddleSeams() {
        val existing = "I think today"
        val payload = InsertionText.smartPayload(existing, "this", 7, 7)

        assertEquals(" this", payload)
        assertEquals("I think this today", InsertionText.mergeAtSelection(existing, payload, 7, 7))
    }

    @Test
    fun smartInsertionReplacementKeepsExistingOuterSpaces() {
        val existing = "hello old world"
        val payload = InsertionText.smartPayload(existing, "new", 6, 9)

        assertEquals("new", payload)
        assertEquals("hello new world", InsertionText.mergeAtSelection(existing, payload, 6, 9))
    }

    @Test
    fun smartInsertionDoesNotAddSpaceBeforeClosingPunctuation() {
        val existing = "I saw ."
        val payload = InsertionText.smartPayload(existing, "it", 6, 6)

        assertEquals("it", payload)
        assertEquals("I saw it.", InsertionText.mergeAtSelection(existing, payload, 6, 6))
    }

    @Test
    fun smartInsertionAddsTrailingSpaceAtFieldEnd() {
        assertEquals("done. ", InsertionText.smartPayload("Message: ", "done.", 9, 9))
    }

    @Test
    fun smartInsertionCapitalizesAfterANewLine() {
        assertEquals("Next ", InsertionText.smartPayload("First line\n", "next", 11, 11))
    }

    @Test
    fun smartInsertionKeepsContractionSeamsClosed() {
        assertEquals("t", InsertionText.smartPayload("don'", "t", 4, 4))
        assertEquals("don", InsertionText.smartPayload("'t", "don", 0, 0))
    }

    /** #644. Chinese and Japanese put no space between sentences; Korean does. */
    @Test
    fun smartInsertionAddsNoSpaceBesideChineseOrJapanese() {
        assertEquals("今日は晴れです。", InsertionText.smartPayload("", "今日は晴れです。", 0, 0))
        assertEquals("明日も。", InsertionText.smartPayload("今日は晴れです。", "明日も。", 8, 8))
        assertEquals("你好", InsertionText.smartPayload("他说世界", "你好", 2, 2))
        assertEquals(" 안녕하세요 ", InsertionText.smartPayload("네", "안녕하세요", 1, 1))
    }

    @Test
    fun smartInsertionDropsARepeatedWordAtTheLeftSeam() {
        val plan = InsertionText.smartPayloadPlan("see see", "see today", 7, 7)

        assertEquals(" today ", plan.text)
        assertTrue(plan.changesDictatedText)
    }

    @Test
    fun smartInsertionFailsOpenInsideAnExistingWord() {
        val plan = InsertionText.smartPayloadPlan("hello", "X", 2, 2)

        assertEquals("X", plan.text)
        assertFalse(plan.changesDictatedText)
    }

    @Test
    fun smartInsertionFailsOpenForAnInvalidSelection() {
        assertEquals("literal", InsertionText.smartPayload("hello", "literal", 99, 120))
        assertEquals("literal", InsertionText.smartPayload("hello", "literal", 4, 2))
    }

    @Test
    fun literalInsertionRemainsAvailableWhenSmartInsertionIsOff() {
        assertEquals(
            "helloworld",
            InsertionText.mergeAtSelection("world", "hello", 0, 0),
        )
    }

    // ---- A dictation that goes on with the sentence already in the field --------------------------------

    private fun seam(left: String, dictation: String, right: String = "") =
        InsertionText.continuationSeam(left + right, dictation, left.length, left.length)

    @Test
    fun aCapitalAfterAnUnfinishedSentenceIsAskedAbout() {
        for (left in listOf(
            "and maybe", "and maybe ", "and maybe  ", "and maybe\t", "Room 12 ", "Hello Sam, ", "one thing; ", "remember: ",
            "well - ", "well \u2013 ", "well \u2014 ", "well\u2014", "e.g. this one ", "Done. Then we ", "Hi\nand then ",
            "caf\u00E9 ", "\u044F \u0434\u0443\u043C\u0430\u044E ",
        )) {
            assertEquals(left, InsertionText.ContinuationSeam(left, "Call me later."), seam(left, "Call me later."))
        }
    }

    @Test
    fun aCapitalThatOpensASentenceALineOrAnItemIsNeverAskedAbout() {
        for (left in listOf(
            "", " ", "See you at five.", "See you at five. ", "Really? ", "Stop! ", "He said yes.) ", "Dear Sam,\n", "a line\n\n",
            "a line\n  ", "- ", "\u2013 ", "To do:\n\u2014 ", "\u2022 ", "* ", "1. ", "2) ", "Shopping:\n- ", "wait\u2026 ", "wait... ",
            "he said \"", "he said \u201C", "see (", "and/", "mail@",
        )) {
            assertEquals("[$left]", null, seam(left, "Call me later."))
        }
    }

    @Test
    fun onlyALoneCapitalAtTheStartIsAskedAbout() {
        for (dictation in listOf("call me", "NASA called", "iPhone is here", "McDonald is here", "\"Call me\"", "(Call me)", "5 people", "", " Call me", "-Call")) {
            assertEquals("[$dictation]", null, seam("and maybe ", dictation))
        }
        for (dictation in listOf("I think so", "A dog", "\u00C9tait", "\u041F\u043E\u0437\u0432\u043E\u043D\u0438", "IJs eten", "Call, me")) {
            assertEquals(dictation, seam("and maybe ", dictation)?.dictation)
        }
    }

    @Test
    fun aCaretInsideAWordIsNeverAskedAbout() {
        assertEquals(null, seam("under", "Call", "stand"))
        assertEquals(null, seam("don'", "Call", "t"))
        assertEquals(null, seam("well-", "Call"))
        assertEquals(null, seam("dog", "Call", "'s"))
        assertEquals("and maybe ", seam("and maybe ", "Call me", "tomorrow")?.left)
        assertEquals(null, InsertionText.continuationSeam("and maybe", "Call me", 99, 120))
        assertEquals(null, InsertionText.continuationSeam("and maybe", "Call me", 4, 2))
    }

    @Test
    fun aReplacedSelectionIsJudgedByWhatStandsBeforeIt() {
        assertEquals("and ", InsertionText.continuationSeam("and maybe later", "Call me", 4, 9)?.left)
        assertEquals(null, InsertionText.continuationSeam("Hello old world", "Call me", 0, 5))
    }

    @Test
    fun onlyTheLastSixtyFourCharactersAreHandedOver() {
        assertEquals("word ".repeat(40).takeLast(64), seam("word ".repeat(40), "Call me")?.left)
    }

    @Test
    fun smartInsertionHandlesMultilingualDelimitersAndNbspWithoutSpuriousSpaces() {
        // Spanish inverted marks: no space after opener; capitalize at sentence start, keep lowercase after comma.
        assertEquals("Cómo estás? ", InsertionText.smartPayload("¿", "cómo estás?", 1, 1))
        assertEquals("Cómo estás? ", InsertionText.smartPayload("Hola. ¿", "cómo estás?", 7, 7))
        assertEquals("cómo estás? ", InsertionText.smartPayload("Hola, ¿", "cómo estás?", 7, 7))
        assertEquals("Qué bien! ", InsertionText.smartPayload("¡", "qué bien!", 1, 1))
        assertEquals(" ¿cómo? ", InsertionText.smartPayload("Hola", "¿cómo?", 4, 4))
        assertEquals("¿", InsertionText.smartPayload("", "¿", 0, 0))

        // French guillemets with NBSP: no double space, sentence-start capital preserved, mixed-case brands untouched.
        assertEquals("Bonjour ", InsertionText.smartPayload("«\u00A0", "bonjour", 2, 2))
        assertEquals("macOS works ", InsertionText.smartPayload("«\u00A0", "macOS works", 2, 2))
        assertEquals("macOS works ", InsertionText.smartPayload("„", "macOS works", 1, 1))
        assertEquals("iPhone works ", InsertionText.smartPayload("¿", "iPhone works", 1, 1))
        assertEquals("macOS works ", InsertionText.smartPayload("¡", "macOS works", 1, 1))
        assertEquals("macOS works ", InsertionText.smartPayload("Eso creo… ", "macOS works", 10, 10))
        assertEquals("macOS works ", InsertionText.smartPayload("- ", "macOS works", 2, 2))
        assertEquals("Bonjour ", InsertionText.smartPayload("Il a dit. «\u00A0", "bonjour", 12, 12))
        assertEquals("bonjour ", InsertionText.smartPayload("Il a dit «\u00A0", "bonjour", 11, 11))
        assertEquals("\u00A0» ", InsertionText.smartPayload("bonjour", "\u00A0»", 7, 7))

        // Russian bare guillemets and German/Polish lower opening quote.
        assertEquals("Привет ", InsertionText.smartPayload("«", "привет", 1, 1))
        assertEquals("» ", InsertionText.smartPayload("да", "»", 2, 2))
        assertEquals("Hallo ", InsertionText.smartPayload("„", "hallo", 1, 1))
        assertEquals("Hallo ", InsertionText.smartPayload("Er sagte. „", "hallo", 11, 11))

        // Ellipsis: attaches to left, no trailing space before existing ellipsis, capitalizes after ellipsis.
        assertEquals("… ", InsertionText.smartPayload("Hola", "…", 4, 4))
        assertEquals(" mundo", InsertionText.smartPayload("Hola…", "mundo", 4, 4))
        assertEquals("Hola ", InsertionText.smartPayload("Eso creo… ", "hola", 10, 10))

        // Guard against German U+201C trap: English opening U+201C must keep a space before it.
        assertEquals(" “hello” ", InsertionText.smartPayload("He said", "“hello”", 7, 7))
    }

    @Test
    fun continuationSeamHandlesNbspAndMultilingualOpeners() {
        assertEquals(
            InsertionText.ContinuationSeam("et puis\u00A0", "Appelle"),
            seam("et puis\u00A0", "Appelle"),
        )
        for (left in listOf("«\u00A0", "Il a dit «\u00A0", "Il a dit. «\u00A0", "Hola, ¿", "Hola. ¿", "Er sagte „")) {
            assertEquals("[$left]", null, seam(left, "Call me later."))
        }
    }

    @Test
    fun smartInsertionCapitalizesAfterLineSeparatorsListMarkersQuotedAndFullWidthStops() {
        for (left in listOf(
            "First line\u2028",
            "First line\u2029",
            "- ",
            "1) ",
            "He said \"hi!\" ",
            "He said \u201Chi!\u201D ",
            "(Done!) ",
            "Whoa\uFF01",
            "Really\uFF1F",
        )) {
            val payload = InsertionText.smartPayload(left, "bring the charger", left.length, left.length)
            assertTrue("expected capitalized start after [$left], got [$payload]", payload.trimStart().startsWith("Bring"))
        }
        assertEquals(", and then ", InsertionText.smartPayload("Done. ", ", and then", 6, 6))
        assertEquals("3 apples ", InsertionText.smartPayload("Done. ", "3 apples", 6, 6))
        assertEquals("\"Bring it\"", InsertionText.smartPayload("Done. ", "\"bring it\"", 6, 6))
        assertEquals("\u201CBring it\u201D ", InsertionText.smartPayload("Done. ", "\u201Cbring it\u201D", 6, 6))
    }

    @Test
    fun smartInsertionOpensSentenceCapitalizesLowercaseAndKeepsRepeatedOpeningWord() {
        val capitalized = InsertionText.smartPayloadPlan(
            existing = "See you at five ",
            inserted = "bring the charger",
            selectionStart = 16,
            selectionEnd = 16,
            opensSentence = true,
        )
        assertEquals("Bring the charger ", capitalized.text)

        val repeated = InsertionText.smartPayloadPlan(
            existing = "See you on Monday",
            inserted = "Monday is busy",
            selectionStart = 17,
            selectionEnd = 17,
            opensSentence = true,
        )
        assertEquals(" Monday is busy ", repeated.text)

        val commaLed = InsertionText.smartPayloadPlan(
            existing = "See you at five ",
            inserted = ", and bring it",
            selectionStart = 16,
            selectionEnd = 16,
            opensSentence = true,
        )
        assertEquals(", and bring it ", commaLed.text)
    }
}
