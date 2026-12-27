package com.envi.wispr.audio

import java.util.concurrent.atomic.AtomicReference

/**
 * Decides when a take is LIVE: when the chosen route is delivering sound, so the pill, the timer and the
 * file can all start at the same moment. Capture thread only; no locks, no allocation after construction.
 *
 * Measured on the S26 with AirPods Pro 3 (`bluetooth-capture-android.md`, 2026-09-18): before the link
 * opens the recorder reads pure zeros for 0.5 to 1.0 s; for about 1.2 s after that the earbuds' own
 * microphone is still muted (peaks 2 to 6); then a live, quiet microphone reads 12 to 22. A connection
 * click can straddle two 100 ms windows. Require hits at least one window apart in a run of windows
 * with sound. This measures sound, not speech: a deaf link delivering 20 to 110 still opens the gate.
 *
 * A non-Bluetooth route is live on its first read: nothing changes for the phone or a wired headset.
 */
internal class LiveGate(private val gated: Boolean) {
    enum class State { WAITING, READY, FORCED }

    private val stateRef = AtomicReference(if (gated) State.WAITING else State.READY)

    val state: State get() = stateRef.get()

    /** How many deadline misses have been spent; the service performs the reset on the first. */
    var resetsUsed: Int = 0
        private set

    /** The largest sample among countable reads while waiting (#656); [NO_PEAK] until one is read. */
    @Volatile var waitPeak: Int = NO_PEAK
        private set

    private var samples = 0
    private var firstHit = -1
    private var lastHit = -1

    /**
     * Offer one read. [admissible] is whether the OBSERVED route may count (an earbud target that Android
     * is routing to the phone must not open the gate onto the phone). Returns true exactly on the read
     * that opens the gate.
     */
    fun offer(buffer: ByteArray, bytesRead: Int, admissible: Boolean): Boolean {
        if (stateRef.get() != State.WAITING) return false
        var peak = waitPeak
        var i = 0
        while (i + 1 < bytesRead) {
            val s = (buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8)
            val a = if (s < 0) -s else s
            if (admissible && a > peak) peak = a
            if (admissible && a >= LIVE_PEAK) {
                if (firstHit < 0) firstHit = samples
                lastHit = samples
            }
            samples++
            i += PcmAudio.BYTES_PER_SAMPLE
            if (samples % WINDOW_SAMPLES == 0) {
                if (!admissible || lastHit < samples - WINDOW_SAMPLES) {
                    // Silence or a refused route breaks the run, even after a loud click.
                    samples = 0
                    firstHit = -1
                    lastHit = -1
                } else if (lastHit - firstHit >= (WINDOWS_REQUIRED - 1) * WINDOW_SAMPLES) {
                    waitPeak = peak
                    return stateRef.compareAndSet(State.WAITING, State.READY)
                }
            }
        }
        waitPeak = peak
        return false
    }

    /**
     * A deadline passed with the gate still waiting. Returns what the service must do: RESET once, then
     * FORCE. The gate does not force itself: the service decides whether the observed route may be
     * forced ([force]) or the take must fail instead.
     */
    fun deadlinePassed(): DeadlineAction {
        if (stateRef.get() != State.WAITING) return DeadlineAction.NONE
        return if (resetsUsed < MAX_RESETS) {
            resetsUsed++
            DeadlineAction.RESET
        } else {
            DeadlineAction.FORCE
        }
    }

    /** Proceed without sound. Only from WAITING; returns true iff this call committed FORCED. */
    fun force(): Boolean = stateRef.compareAndSet(State.WAITING, State.FORCED)

    enum class DeadlineAction { NONE, RESET, FORCE }

    companion object {
        /** 10 of 32,767: above the muted phase (2 to 6), below a live quiet room (12 to 22). */
        const val LIVE_PEAK = 10

        /** 100 ms at 16 kHz. */
        const val WINDOW_SAMPLES = PcmAudio.SAMPLE_RATE / 10

        const val WINDOWS_REQUIRED = 2

        /** From the recorder's start, and again after the one reset. */
        const val DEADLINE_MS = 3_500L

        const val MAX_RESETS = 1

        const val NO_PEAK = -1
    }
}
