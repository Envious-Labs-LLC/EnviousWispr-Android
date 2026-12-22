package com.envi.wispr.casing

import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Drift guard. The word lists and the model are binary files written by another program, so a reader that
 * is off by one bit still answers, only wrongly: ordinary words keep a stray capital, or names lose theirs.
 */
class CasingDataTest {

    private fun rows(name: String): List<List<String>> =
        checkNotNull(javaClass.getResourceAsStream("/casing/$name")).bufferedReader().readLines().map { it.split('\t') }

    /** `words.tsv` is sampled from the expanded dictionary before its graph is built, near misses included. */
    @Test
    fun everyWordListAnswersAsItsDictionaryDoes() {
        val rows = rows("words.tsv")
        assertEquals(ContinuationCasing.LANGUAGES, rows.map { it[0] }.toSet())
        for ((language, sampled) in rows.groupBy { it[0] }) {
            val words = WordGraph.open(asset("$language.graph"))
            for ((_, word, answer) in sampled) {
                assertEquals("$language $word", WordGraph.Entry.entries[answer.toInt()], words.find(word))
            }
        }
    }

    @Test
    fun aWordThatStopsHalfwayOrRunsOnIsNotKnown() {
        val words = WordGraph.open(asset("en.graph"))
        for (word in listOf("", "museu", "museumx", "Museum", "мир", "mus eum")) {
            assertEquals(word, WordGraph.Entry.ABSENT, words.find(word))
        }
        assertEquals(WordGraph.Entry.WORD, words.find("museum"))
    }

    /** `vectors.tsv` comes from a second implementation, `scripts/eval/casing/vectors.py`. */
    @Test
    fun theModelGivesTheReferenceNumbers() {
        val rows = rows("vectors.tsv")
        assertEquals(ContinuationCasing.LANGUAGES, rows.map { it[0] }.toSet())
        for ((language, vectors) in rows.groupBy { it[0] }) {
            val model = ContextModel.open(asset("context.weights"), language)
            for ((_, left, dictation, expected) in vectors) {
                assertEquals("$language $left|$dictation", expected.toDouble(), model.keepProbability(left, dictation), 0.000_01)
            }
        }
    }

    @Test
    fun aDamagedFileIsRefusedInsteadOfGuessedFrom() {
        val graph = asset("en.graph")
        val short = ByteBuffer.wrap(graph.array().copyOf(graph.limit() - 4))
        for (bytes in listOf(short, asset("context.weights"), ByteBuffer.allocate(0))) {
            assertThrows(IllegalArgumentException::class.java) { WordGraph.open(bytes) }
        }
        assertThrows(IllegalArgumentException::class.java) { ContextModel.open(graph, "en") }
        assertThrows(IllegalArgumentException::class.java) { ContextModel.open(asset("context.weights"), "pl") }
        val halfModel = asset("context.weights").let { ByteBuffer.wrap(it.array().copyOf(it.limit() / 2)) }
        assertTrue(ContinuationCasing.LANGUAGES.any { runCatching { ContextModel.open(halfModel, it) }.isFailure })
    }
}
