package com.envi.wispr.about

import android.os.SystemClock
import com.envi.wispr.insertion.InsertionResults
import com.envi.wispr.ui.TerminalResult
import java.util.concurrent.TimeUnit

/**
 * Whether a take of this process went wrong in the last [HOLD_MS], for the rating card alone (#611, #671). A completed
 * take whose words landed in the editor, or were left on the clipboard for the user ([NEUTRAL]), is no failure. Any
 * other delivery of a completed take (History only, a teardown before hand-over, an interrupted fallback) and any
 * ending other than a delivery, a cancel, a discard or silence is one. A completed take still waiting for its delivery
 * holds the card too.
 *
 * Process-local on purpose: a restart forgets. The journal writer reports endings and the delivery
 * observer reports deliveries, each at the moment they happen; either may arrive first. Entries leave as each take
 * settles, so the ledger holds the takes in flight and a few unclaimed deliveries.
 */
internal class ReviewRunLedger(private val nowMs: () -> Long = SystemClock::elapsedRealtime) {
    private val lock = Any()
    /** Completed takes whose delivery has not arrived yet. */
    private val awaitingDelivery = HashSet<String>()
    /**
     * Deliveries with no completed take waiting: take id to whether that delivery is a failure. Most are a wordless take's
     * "not delivered" after its cancel, which no ending ever claims, so only the newest few are kept; a completed
     * take whose early delivery was dropped waits forever and holds the card for the process (fails closed).
     */
    private val earlyDeliveries = object : LinkedHashMap<String, Boolean>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > EARLY_KEPT
    }
    private var lastFailureAtMs: Long? = null

    fun ended(takeId: String, result: TerminalResult) = synchronized(lock) {
        val early = earlyDeliveries.remove(takeId)
        when (result) {
            TerminalResult.COMPLETED -> when (early) {
                null -> awaitingDelivery += takeId
                true -> lastFailureAtMs = nowMs()
                false -> Unit
            }
            TerminalResult.CANCELLED, TerminalResult.DISCARDED, TerminalResult.NO_SPEECH -> Unit
            TerminalResult.FAILED, TerminalResult.AUDIO_INTERRUPTED, TerminalResult.ASR_INTERRUPTED,
            TerminalResult.ASR_EMPTY_DESPITE_AUDIO, TerminalResult.ASR_EMPTY, TerminalResult.INTERRUPTED,
            -> lastFailureAtMs = nowMs()
        }
    }

    fun delivered(takeId: String, result: String) = synchronized(lock) {
        val failed = result != InsertionResults.COMMITTED && result != InsertionResults.PASTED && result !in NEUTRAL
        if (awaitingDelivery.remove(takeId)) {
            if (failed) lastFailureAtMs = nowMs()
        } else {
            earlyDeliveries[takeId] = failed
        }
    }

    /** Why this process's takes hold the card right now, or null. */
    val hold: ReviewHeldReason? get() = synchronized(lock) {
        when {
            lastFailureAtMs?.let { nowMs() - it < HOLD_MS } == true -> ReviewHeldReason.FAILED_TAKE
            awaitingDelivery.isNotEmpty() -> ReviewHeldReason.BUSY
            else -> null
        }
    }

    companion object {
        private const val EARLY_KEPT = 16
        val HOLD_MS: Long = TimeUnit.HOURS.toMillis(24)

        /** The words were left on the clipboard: the designed result with no editor or no auto-paste, not a failure. */
        val NEUTRAL = setOf(InsertionResults.CLIPBOARD, InsertionResults.COPY_ONLY, InsertionResults.COPY_ONLY_UNVERIFIED)

        /** The process's ledger. */
        val RUN = ReviewRunLedger()
    }
}
