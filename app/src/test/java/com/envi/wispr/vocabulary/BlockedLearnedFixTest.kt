package com.envi.wispr.vocabulary

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Product Outcome: decodes and sorts user-visible blocked learned-dictionary entries while ignoring
 * active pairs and malformed hex labels.
 */
class BlockedLearnedFixTest {
    private fun blocked(revision: String, label: String?) = LearnedDictionaryPair("h$revision", "r$revision", revision, null, label)

    /** What SQLite `hex(replacement) || ':' || hex(heard)` writes: uppercase hex of the UTF-8 bytes. */
    private fun label(replacement: String, heard: String) =
        listOf(replacement, heard).joinToString(":") { it.toByteArray(Charsets.UTF_8).joinToString("") { b -> "%02X".format(b) } }

    @Test fun aBlockedRowNamesItsWordAndHeardForm() {
        assertEquals(BlockedLearnedFix("1", "Kerav", "Kairav"), blockedLabel(blocked("1", label("Kairav", "Kerav"))))
    }

    @Test fun aBlockSavedBeforeWordsWereKeptIsUnnamed() {
        assertEquals(BlockedLearnedFix("1", null, null), blockedLabel(blocked("1", null)))
        assertEquals("plain text is not a label", BlockedLearnedFix("2", null, null), blockedLabel(blocked("2", "Kairav")))
        assertEquals(BlockedLearnedFix("3", null, null), blockedLabel(blocked("3", "4B:")))
        assertEquals(BlockedLearnedFix("4", null, null), blockedLabel(blocked("4", ":4B")))
        assertEquals("odd-length hex", BlockedLearnedFix("5", null, null), blockedLabel(blocked("5", "4B6:4B")))
        assertEquals("not hex", BlockedLearnedFix("6", null, null), blockedLabel(blocked("6", "ZZ:4B")))
    }

    @Test fun anyUserTextRoundTrips() {
        listOf("Ke\u001Frav" to "Kai:rav", "Zoë" to "zo e", "名前" to "なまえ").forEach { (heard, word) ->
            assertEquals(BlockedLearnedFix("1", heard, word), blockedLabel(blocked("1", label(word, heard))))
        }
    }

    @Test fun anActiveRowIsNeverReadAsBlocked() {
        val active = LearnedDictionaryPair("h", "r", "1", "Kerav", label("Kairav", "Kerav"))
        assertEquals(emptyList<BlockedLearnedFix>(), blockedLearnedFixes(listOf(active)))
        assertEquals(BlockedLearnedFix("1", null, null), blockedLabel(active))
    }

    @Test fun namedBlocksAreAlphabeticalAndUnnamedOnesLast() {
        val fixes = blockedLearnedFixes(
            listOf(blocked("a", null), blocked("b", label("zoltan", "Soltan")), blocked("c", label("Kairav", "Kerav")), blocked("d", label("Kairav", "Kairo"))),
        )
        assertEquals(listOf("d", "c", "b", "a"), fixes.map(BlockedLearnedFix::revision))
    }
}
