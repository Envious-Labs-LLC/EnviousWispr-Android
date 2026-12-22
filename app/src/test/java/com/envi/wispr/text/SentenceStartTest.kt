package com.envi.wispr.text

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Product Outcome. Two features ask this question: British spelling, and the capital of a dictation that
 * continues a sentence. A wrong "no" lowers the first word of a new sentence or list item.
 */
class SentenceStartTest {

    private fun startsAtEnd(left: String) = SentenceStart.isAt(left, left.length)

    @Test
    fun aSentenceOrAListItemStartsHere() {
        for (left in listOf("", "  ", "Done. ", "Really? ", "Yes! ", "Dear Sam\n", "one\r\n", "He said. \"", "(", "- ", "\n- ", "a\n* ", "a\n  + ", "\n• ", "# ", "\n## ", "1) ", "a\n12) ", "1. ", "– ", "a\n— ")) {
            assertEquals("[$left]", true, startsAtEnd(left))
        }
    }

    @Test
    fun theSentenceGoesOnHere() {
        for (left in listOf("and maybe ", "first, ", "note: ", "wait - ", "wait – ", "wait — ", "C# ", "(see 1) ", "option a) ", ") ", "said \"", "2 ")) {
            assertEquals("[$left]", false, startsAtEnd(left))
        }
    }
}
