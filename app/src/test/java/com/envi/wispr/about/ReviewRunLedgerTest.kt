package com.envi.wispr.about

import com.envi.wispr.insertion.InsertionResults
import com.envi.wispr.ui.TakeDeliveryObserver
import com.envi.wispr.ui.TerminalResult
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReviewRunLedgerTest {
    @Test
    fun aRunIsCleanOnlyWhenEveryCompletedTakesWordsLanded() {
        for (landed in listOf(InsertionResults.COMMITTED, InsertionResults.PASTED)) {
            val ledger = ReviewRunLedger()
            ledger.ended("t", TerminalResult.COMPLETED)
            assertFalse("a completed take still waiting for its words holds the card", ledger.clean)
            ledger.delivered("t", landed)
            assertTrue(landed, ledger.clean)
        }
    }

    @Test
    fun everyOtherDeliveryOfACompletedTakeSpoilsTheRun() {
        val notLanded = listOf(
            InsertionResults.CLIPBOARD, InsertionResults.HISTORY_ONLY, InsertionResults.INSERTION_FAILED,
            InsertionResults.COPY_ONLY, InsertionResults.COPY_ONLY_INTERRUPTED, InsertionResults.COPY_ONLY_SERVICE_DESTROYED,
            InsertionResults.COPY_ONLY_UNVERIFIED, InsertionResults.UNVERIFIED_NOT_COPIED,
            // A teardown after the take completed and before hand-over.
            TakeDeliveryObserver.RESULT_NOT_DELIVERED,
        )
        for (result in notLanded) {
            val ledger = ReviewRunLedger()
            ledger.ended("t", TerminalResult.COMPLETED)
            ledger.delivered("t", result)
            assertFalse(result, ledger.clean)
            ledger.ended("next", TerminalResult.COMPLETED); ledger.delivered("next", InsertionResults.COMMITTED)
            assertFalse("a later good take never clears a spoiled run", ledger.clean)
        }
    }

    @Test
    fun aDeliveryArrivingBeforeItsEndingIsJudgedTheSame() {
        val good = ReviewRunLedger().apply { delivered("t", InsertionResults.PASTED); ended("t", TerminalResult.COMPLETED) }
        assertTrue(good.clean)
        val bad = ReviewRunLedger().apply { delivered("t", InsertionResults.CLIPBOARD); ended("t", TerminalResult.COMPLETED) }
        assertFalse(bad.clean)
    }

    @Test
    fun cancelsDiscardsAndSilenceAreFineAndEveryOtherEndingSpoils() {
        for (fine in listOf(TerminalResult.CANCELLED, TerminalResult.DISCARDED, TerminalResult.NO_SPEECH)) {
            val ledger = ReviewRunLedger()
            ledger.ended("t", fine)
            ledger.delivered("t", TakeDeliveryObserver.RESULT_NOT_DELIVERED)
            assertTrue(fine.wire, ledger.clean)
        }
        val bad = TerminalResult.entries - setOf(TerminalResult.COMPLETED, TerminalResult.CANCELLED, TerminalResult.DISCARDED, TerminalResult.NO_SPEECH)
        for (ending in bad) assertFalse(ending.wire, ReviewRunLedger().apply { ended("t", ending) }.clean)
    }

    @Test
    fun manyUnclaimedDeliveriesStayBoundedAndADroppedOneFailsClosed() {
        val ledger = ReviewRunLedger()
        ledger.delivered("first", InsertionResults.COMMITTED)
        repeat(40) { ledger.delivered("wordless-$it", TakeDeliveryObserver.RESULT_NOT_DELIVERED) }
        ledger.ended("first", TerminalResult.COMPLETED)
        assertFalse("its early delivery was dropped, so it waits and holds the card", ledger.clean)
    }
}
