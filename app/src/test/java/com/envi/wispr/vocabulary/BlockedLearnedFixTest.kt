package com.envi.wispr.vocabulary

import org.junit.Assert.assertEquals
import org.junit.Test

class BlockedLearnedFixTest {
    private fun blocked(revision: String, label: String?) = LearnedDictionaryPair("h$revision", "r$revision", revision, null, label)

    @Test fun aBlockedRowNamesItsWordAndHeardForm() {
        assertEquals(BlockedLearnedFix("1", "Kerav", "Kairav"), blockedLabel(blocked("1", "Kairav\u001FKerav")))
    }

    @Test fun aBlockSavedBeforeWordsWereKeptIsUnnamed() {
        assertEquals(BlockedLearnedFix("1", null, null), blockedLabel(blocked("1", null)))
        assertEquals("a label without its separator is not trusted", BlockedLearnedFix("2", null, null), blockedLabel(blocked("2", "Kairav")))
        assertEquals(BlockedLearnedFix("3", null, null), blockedLabel(blocked("3", "Kairav\u001F")))
        assertEquals(BlockedLearnedFix("4", null, null), blockedLabel(blocked("4", "\u001FKerav")))
    }

    @Test fun anActiveRowIsNeverReadAsBlocked() {
        val active = LearnedDictionaryPair("h", "r", "1", "Kerav", "Kairav\u001FKerav")
        assertEquals(emptyList<BlockedLearnedFix>(), blockedLearnedFixes(listOf(active)))
        assertEquals(BlockedLearnedFix("1", null, null), blockedLabel(active))
    }

    @Test fun namedBlocksAreAlphabeticalAndUnnamedOnesLast() {
        val fixes = blockedLearnedFixes(
            listOf(blocked("a", null), blocked("b", "zoltan\u001FSoltan"), blocked("c", "Kairav\u001FKerav"), blocked("d", "Kairav\u001FKairo")),
        )
        assertEquals(listOf("d", "c", "b", "a"), fixes.map(BlockedLearnedFix::revision))
    }
}
