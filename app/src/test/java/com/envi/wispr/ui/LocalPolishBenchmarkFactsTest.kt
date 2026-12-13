package com.envi.wispr.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome: users inspecting EG-1 Micro see verified benchmark results instead of TBD placeholders.
 * Drift Guard: pins the measured head-to-head quality and latency rows and guards copy rules.
 */
class LocalPolishBenchmarkFactsTest {

    @Test
    fun benchmarkRowsMatchMeasuredHeadToHeadResults() {
        assertEquals(
            listOf(
                LocalPolishBenchmarkRow(measure = "English quality", s1Mini = "87%", eg1Micro = "91%"),
                LocalPolishBenchmarkRow(measure = "Other languages", s1Mini = "59%", eg1Micro = "69%"),
                LocalPolishBenchmarkRow(measure = "Polish time", s1Mini = "0.8 to 1.2 s", eg1Micro = "1.3 to 2.2 s"),
            ),
            LocalPolishBenchmarkFacts.rows,
        )
    }

    @Test
    fun benchmarkCopyHasNoPlaceholdersOrTypographicDashes() {
        val allStrings = listOf(LocalPolishBenchmarkFacts.CAPTION) +
            LocalPolishBenchmarkFacts.rows.flatMap { listOf(it.measure, it.s1Mini, it.eg1Micro) }
        assertTrue(LocalPolishBenchmarkFacts.CAPTION.isNotBlank())
        assertTrue(LocalPolishBenchmarkFacts.CAPTION.contains("Mac"))
        assertTrue(LocalPolishBenchmarkFacts.CAPTION.contains("40 short dictations"))
        for (text in allStrings) {
            assertFalse("Unexpected TBD placeholder in: $text", text.contains("TBD", ignoreCase = true))
            assertFalse("Unexpected pending placeholder in: $text", text.contains("pending", ignoreCase = true))
            assertFalse("Unexpected em-dash in: $text", text.contains('\u2014'))
            assertFalse("Unexpected en-dash in: $text", text.contains('\u2013'))
        }
    }
}
