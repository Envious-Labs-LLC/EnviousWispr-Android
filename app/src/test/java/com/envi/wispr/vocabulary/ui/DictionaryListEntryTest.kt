package com.envi.wispr.vocabulary.ui

import com.envi.wispr.vocabulary.CustomTerm
import com.envi.wispr.vocabulary.CustomTermRecord
import com.envi.wispr.vocabulary.LearnedDictionaryPair
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for the one Dictionary list: learned words fold into the user's words, as on macOS. */
class DictionaryListEntryTest {
    private fun term(id: Long, spelling: String, vararg aliases: String) =
        CustomTermRecord(id, CustomTerm(spelling, aliases.toList()), 0L, 0L)

    private fun pair(revision: String, heard: String?, replacement: String?) =
        LearnedDictionaryPair("h-$revision", "r-$revision", revision, heard, replacement)

    @Test fun learnedWordsSitInTheSameAlphabeticalListWithASparkle() {
        val entries = dictionaryListEntries(
            terms = listOf(term(1, "beads", "bees"), term(2, "anand"), term(3, "Claude")),
            learned = listOf(pair("k", "Kerav", "Kairav")),
        )
        assertEquals(listOf("anand", "beads", "Claude", "Kairav"), entries.map { it.spelling })
        val kairav = entries.last()
        assertTrue(kairav.isLearned)
        assertNull("a learned-only word has no My Words entry", kairav.record)
        assertEquals(1, kairav.aliasCount)
        assertEquals(listOf("k"), kairav.learnedRevisions)
        assertFalse(entries.first().isLearned)
    }

    @Test fun aFixToAMyWordsWordJoinsThatRowAndCountsAsAnAlias() {
        val entries = dictionaryListEntries(
            terms = listOf(term(7, "Sersha", "Searsha")),
            learned = listOf(pair("a", "Sasha", "Sersha"), pair("b", "Sacha", "Sersha")),
        )
        val row = entries.single()
        assertEquals(7L, row.record?.id)
        assertTrue(row.isLearned)
        assertEquals(3, row.aliasCount)
        assertEquals("term:7", row.key)
    }

    @Test fun severalHeardFormsOfOneLearnedWordAreOneRow() {
        val entries = dictionaryListEntries(emptyList(), listOf(pair("a", "Kerav", "Kairav"), pair("b", "Kairo", "kairav")))
        val row = entries.single()
        assertEquals(listOf("Kerav", "Kairo"), row.heardForms)
        assertEquals(listOf("a", "b"), row.learnedRevisions)
    }

    @Test fun dismissedFixesAreNeverListed() {
        assertTrue(dictionaryListEntries(emptyList(), listOf(pair("d", null, null))).isEmpty())
    }

    @Test fun searchFindsALearnedWordByWhatWasHeard() {
        val terms = listOf(term(1, "anand", "and and"))
        val learned = listOf(pair("k", "Kerav", "Kairav"))
        assertEquals(listOf("Kairav"), dictionaryListEntries(terms, learned, "kera").map { it.spelling })
        assertEquals(listOf("anand"), dictionaryListEntries(terms, learned, "and and").map { it.spelling })
        assertTrue(dictionaryListEntries(terms, learned, "zzz").isEmpty())
    }
}
