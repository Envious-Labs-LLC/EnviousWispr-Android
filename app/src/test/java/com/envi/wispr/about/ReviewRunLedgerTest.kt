package com.envi.wispr.about

import com.envi.wispr.insertion.InsertionResults
import com.envi.wispr.ui.TakeDeliveryObserver
import com.envi.wispr.ui.TerminalResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome: gates the Play review card so pending, failed, or interrupted takes hold the prompt
 * while completed, cancelled, discarded, or clipboard-saved takes do not (fake clock).
 */
class ReviewRunLedgerTest {
    private var time = 7_000_000L
    private fun ledger() = ReviewRunLedger { time }
    private val ReviewRunLedger.clean get() = hold == null

    @Test
    fun aRunIsCleanOnlyWhenEveryCompletedTakesWordsLanded() {
        for (landed in listOf(InsertionResults.COMMITTED, InsertionResults.PASTED)) {
            val ledger = ledger()
            ledger.ended("t", TerminalResult.COMPLETED)
            assertFalse("a completed take still waiting for its words holds the card", ledger.clean)
            ledger.delivered("t", landed)
            assertTrue(landed, ledger.clean)
        }
    }

    @Test
    fun everyOtherDeliveryOfACompletedTakeSpoilsTheRun() {
        val notLanded = listOf(
            InsertionResults.HISTORY_ONLY, InsertionResults.INSERTION_FAILED,
            InsertionResults.COPY_ONLY_INTERRUPTED, InsertionResults.COPY_ONLY_SERVICE_DESTROYED,
            InsertionResults.UNVERIFIED_NOT_COPIED,
            // A teardown after the take completed and before hand-over.
            TakeDeliveryObserver.RESULT_NOT_DELIVERED,
        )
        for (result in notLanded) {
            val ledger = ledger()
            ledger.ended("t", TerminalResult.COMPLETED)
            ledger.delivered("t", result)
            assertFalse(result, ledger.clean)
            ledger.ended("next", TerminalResult.COMPLETED); ledger.delivered("next", InsertionResults.COMMITTED)
            assertEquals("a later good take does not clear it", ReviewHeldReason.FAILED_TAKE, ledger.hold)
        }
    }

    @Test
    fun aDeliveryArrivingBeforeItsEndingIsJudgedTheSame() {
        val good = ledger().apply { delivered("t", InsertionResults.PASTED); ended("t", TerminalResult.COMPLETED) }
        assertTrue(good.clean)
        val bad = ledger().apply { delivered("t", InsertionResults.HISTORY_ONLY); ended("t", TerminalResult.COMPLETED) }
        assertFalse(bad.clean)
    }

    @Test
    fun cancelsDiscardsAndSilenceAreFineAndEveryOtherEndingSpoils() {
        for (fine in listOf(TerminalResult.CANCELLED, TerminalResult.DISCARDED, TerminalResult.NO_SPEECH)) {
            val ledger = ledger()
            ledger.ended("t", fine)
            ledger.delivered("t", TakeDeliveryObserver.RESULT_NOT_DELIVERED)
            assertTrue(fine.wire, ledger.clean)
        }
        val bad = TerminalResult.entries - setOf(TerminalResult.COMPLETED, TerminalResult.CANCELLED, TerminalResult.DISCARDED, TerminalResult.NO_SPEECH)
        for (ending in bad) assertFalse(ending.wire, ledger().apply { ended("t", ending) }.clean)
    }

    @Test
    fun manyUnclaimedDeliveriesStayBoundedAndADroppedOneFailsClosed() {
        val ledger = ledger()
        ledger.delivered("first", InsertionResults.COMMITTED)
        repeat(40) { ledger.delivered("wordless-$it", TakeDeliveryObserver.RESULT_NOT_DELIVERED) }
        ledger.ended("first", TerminalResult.COMPLETED)
        assertFalse("its early delivery was dropped, so it waits and holds the card", ledger.clean)
    }

    @Test
    fun wordsLeftOnTheClipboardHoldNothing() {
        for (result in listOf(InsertionResults.CLIPBOARD, InsertionResults.COPY_ONLY, InsertionResults.COPY_ONLY_UNVERIFIED)) {
            val late = ledger().apply { ended("t", TerminalResult.COMPLETED); delivered("t", result) }
            val early = ledger().apply { delivered("t", result); ended("t", TerminalResult.COMPLETED) }
            assertTrue(result, late.clean && early.clean)
        }
    }

    @Test
    fun aFailureHoldsForADayAndNoLonger() {
        val ledger = ledger().apply { ended("t", TerminalResult.FAILED) }
        time += 24 * 3_600_000L - 1
        assertEquals(ReviewHeldReason.FAILED_TAKE, ledger.hold)
        time += 1
        assertTrue(ledger.clean)
        ledger.ended("next", TerminalResult.COMPLETED)
        assertEquals("a take still being delivered", ReviewHeldReason.BUSY, ledger.hold)
    }
}
