package com.envi.wispr.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome: users inspecting EG-1 Micro see a scannable comparison against S1-mini with on-demand testing details.
 * Drift Guard: pins the measured benchmark rows, winning indicators, and methodology disclosure rules.
 */
class LocalPolishBenchmarkFactsTest {

    @Test
    fun benchmarkRowsMatchMeasuredHeadToHeadResults() {
        assertEquals(
            listOf(
                LocalPolishBenchmarkRow(
                    measure = "English",
                    s1Mini = "87%",
                    eg1Micro = "91%",
                    winner = LocalPolishWinner.EG1_MICRO,
                ),
                LocalPolishBenchmarkRow(
                    measure = "Other languages",
                    s1Mini = "59%",
                    eg1Micro = "69%",
                    winner = LocalPolishWinner.EG1_MICRO,
                ),
                LocalPolishBenchmarkRow(
                    measure = "Short polish",
                    s1Mini = "0.8 to 1.2 s",
                    eg1Micro = "1.3 to 2.2 s",
                    winner = LocalPolishWinner.S1_MINI,
                ),
            ),
            LocalPolishBenchmarkFacts.rows,
        )
    }

    @Test
    fun benchmarkCopyHasNoPlaceholdersOrTypographicDashes() {
        val allStrings = listOf(
            LocalPolishBenchmarkFacts.CARD_TITLE,
            LocalPolishBenchmarkFacts.METHODOLOGY_TITLE,
            LocalPolishBenchmarkFacts.METHODOLOGY_BUTTON_DESCRIPTION,
            LocalPolishBenchmarkFacts.METHODOLOGY_BODY,
        ) + LocalPolishBenchmarkFacts.rows.flatMap { listOf(it.measure, it.s1Mini, it.eg1Micro) }
        assertTrue(LocalPolishBenchmarkFacts.METHODOLOGY_BODY.isNotBlank())
        assertTrue(LocalPolishBenchmarkFacts.METHODOLOGY_BODY.contains("Mac"))
        assertTrue(LocalPolishBenchmarkFacts.METHODOLOGY_BODY.contains("4,352"))
        assertTrue(LocalPolishBenchmarkFacts.METHODOLOGY_BODY.contains("40 short dictations"))
        for (text in allStrings) {
            assertFalse("Unexpected TBD placeholder in: $text", text.contains("TBD", ignoreCase = true))
            assertFalse("Unexpected pending placeholder in: $text", text.contains("pending", ignoreCase = true))
            assertFalse("Unexpected em-dash in: $text", text.contains('\u2014'))
            assertFalse("Unexpected en-dash in: $text", text.contains('\u2013'))
        }
    }
}
