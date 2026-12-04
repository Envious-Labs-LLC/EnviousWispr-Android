package com.envi.wispr.about

import com.envi.wispr.insertion.InsertionResults
import com.envi.wispr.ui.TerminalResult

/**
 * Whether every take of this process run went well, for the rating card alone (#611: "no failed take in that
 * run"). Fail closed by construction: a take that ended `completed` counts as good only once its words are known
 * to have LANDED in the editor (committed or pasted). Any other delivery of a completed take (the clipboard, History
 * only, a teardown before hand-over, a fallback) and any ending other than a delivery, a cancel, a discard or
 * silence spoils the run. A completed take still waiting for its delivery holds the card too.
 *
 * Process-local on purpose: "this run" is this process. The journal writer reports endings and the delivery
 * observer reports deliveries, each at the moment they happen; either may arrive first. Entries leave as each take
 * settles, so the ledger holds the takes in flight and a few unclaimed deliveries.
 */
internal class ReviewRunLedger {
    private val lock = Any()
    /** Completed takes whose delivery has not arrived yet. */
    private val awaitingDelivery = HashSet<String>()
    /**
     * Deliveries with no completed take waiting: take id to whether the words landed. Most are a wordless take's
     * "not delivered" after its cancel, which no ending ever claims, so only the newest few are kept; a completed
     * take whose early delivery was dropped waits forever and holds the card for the run (fails closed).
     */
    private val earlyDeliveries = object : LinkedHashMap<String, Boolean>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > EARLY_KEPT
    }
    private var spoiled = false

    fun ended(takeId: String, result: TerminalResult) = synchronized(lock) {
        val early = earlyDeliveries.remove(takeId)
        when (result) {
            TerminalResult.COMPLETED -> when (early) {
                null -> awaitingDelivery += takeId
                true -> Unit
                false -> spoiled = true
            }
            TerminalResult.CANCELLED, TerminalResult.DISCARDED, TerminalResult.NO_SPEECH -> Unit
            TerminalResult.FAILED, TerminalResult.AUDIO_INTERRUPTED, TerminalResult.ASR_INTERRUPTED,
            TerminalResult.ASR_EMPTY_DESPITE_AUDIO, TerminalResult.ASR_EMPTY, TerminalResult.INTERRUPTED,
            -> spoiled = true
        }
    }

    fun delivered(takeId: String, result: String) = synchronized(lock) {
        val landed = result == InsertionResults.COMMITTED || result == InsertionResults.PASTED
        if (awaitingDelivery.remove(takeId)) {
            if (!landed) spoiled = true
        } else {
            earlyDeliveries[takeId] = landed
        }
    }

    /** True while nothing in this run has gone wrong and no completed take is still waiting for its words to land. */
    val clean: Boolean get() = synchronized(lock) { !spoiled && awaitingDelivery.isEmpty() }

    companion object {
        private const val EARLY_KEPT = 16

        /** The process's ledger. */
        val RUN = ReviewRunLedger()
    }
}
