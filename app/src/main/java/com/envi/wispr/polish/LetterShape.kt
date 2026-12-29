package com.envi.wispr.polish

import java.util.Locale

/**
 * Whether a dictation is shaped like a letter: long enough, and it opens with a greeting or ends with a sign-off,
 * which up to three words may follow for a name. English only.
 *
 * Measured on S1-mini on 2026-12-21: with this rule 66 of 84 test emails were laid out, as many as with email always
 * on; none of 25 short chats was split across lines (20 were without the length rule), and none of 272 other texts.
 */
internal object LetterShape {
    const val MIN_WORDS = 20

    /** Regex alternatives, also read by `EmailMarks`. */
    const val GREETINGS = "hi|hey|hello|dear|good morning|good afternoon|good evening|morning|afternoon|evening"

    /** Regex alternatives, also read by `EmailMarks`. */
    const val SIGN_OFFS =
        "thanks so much|thanks again|many thanks|thanks|thank you|best regards|kind regards|warm regards|regards|" +
            "best wishes|all the best|best|sincerely|cheers|yours truly|talk soon|love|respectfully|warmly|take care"

    private val word = Regex("[a-z']+")
    private val greeting = Regex("^(?:$GREETINGS)\\b")
    private val signOff = Regex("\\b(?:$SIGN_OFFS)(?: [a-z']+){0,3}$")

    fun isLetter(text: String): Boolean {
        val words = word.findAll(text.lowercase(Locale.ROOT).replace('\u2019', '\'')).map { it.value }.toList()
        if (words.size < MIN_WORDS) return false
        val plain = words.joinToString(" ")
        return greeting.containsMatchIn(plain) || signOff.containsMatchIn(plain)
    }
}
