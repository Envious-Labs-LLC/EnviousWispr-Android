package com.envi.wispr.polish

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Product outcome: when a row here fails, a chat is split across lines or an email is left as one block. */
class LetterShapeTest {
    /** 18 words, neither a greeting nor a sign-off. */
    private val body = "the venue called and they can only hold the room until Friday so please send the deposit today"

    @Test fun aLongEnoughMessageWithAGreetingOrASignOffIsALetter() {
        for (text in listOf(
            "Hi Priya, $body.",
            "Good morning team, $body.",
            "HEY PRIYA $body",
            "So $body. Thanks, Sam",
            "So $body. Best regards, Dr. Sam O\u2019Neil",
            "So $body. Talk soon!",
        )) assertTrue(text, LetterShape.isLetter(text))
    }

    @Test fun aShortMessageIsNeverALetter() {
        for (text in listOf("Hey, what's up?", "Hi mom, landed safe, love you", "Thanks!", "", "Hi $body")) {
            assertFalse(text, LetterShape.isLetter(text))
        }
    }

    @Test fun theLineIsTwentyWords() {
        val words = List(LetterShape.MIN_WORDS - 1) { "word" }
        assertEquals(20, LetterShape.MIN_WORDS)
        assertTrue(LetterShape.isLetter((listOf("Hello") + words).joinToString(" ")))
        assertFalse(LetterShape.isLetter((listOf("Hello") + words.drop(1)).joinToString(" ")))
    }

    @Test fun aLongMessageWithoutEitherIsNotALetter() {
        for (text in listOf(
            "So $body and tell them we will be there early.",
            "So $body. Thanks to the whole team for this.",
            "Tomorrow say hi to Priya because $body.",
            "\u6211\u4ECA\u5929\u4E0D\u6765\u4E86".repeat(20),
        )) assertFalse(text, LetterShape.isLetter(text))
    }
}
