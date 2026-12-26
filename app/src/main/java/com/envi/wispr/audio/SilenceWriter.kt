package com.envi.wispr.audio

import java.util.concurrent.atomic.AtomicReference

/**
 * The warm hold's write loop (#241), pure so the JVM drives the loop the silent track actually runs: write
 * silence until stopped, and report a failed write once. A negative result, a thrown write, or
 * [MAX_CONSECUTIVE_ZEROS] consecutive zero-byte writes is a failure; transient zero returns reset on any
 * positive write, since Android documents zero as a possible return of this blocking write.
 *
 * One state decides every race: only `RUNNING` to `FAILED` reports, and `stop()` moves `RUNNING` to
 * `STOPPED`, so a stop that wins silences the error its own `AudioTrack.stop()` can cause in the blocked
 * write. A failure that won first may still be reported after a stop; the hold owner's identity check makes
 * that harmless.
 */
internal class SilenceWriter(
    private val write: () -> Int,
    private val onFailed: () -> Unit,
) {
    companion object {
        /**
         * Consecutive zero-byte writes before declaring the silent track stalled. Preserves tolerance for
         * a transient zero return while preventing a non-progressing track from busy-spinning for the full
         * warm-hold window.
         */
        internal const val MAX_CONSECUTIVE_ZEROS = 5
    }

    private enum class State { RUNNING, STOPPED, FAILED }

    private val state = AtomicReference(State.RUNNING)

    /** The loop, on the caller's thread; returns when stopped or failed. */
    fun run() {
        var consecutiveZeros = 0
        try {
            while (state.get() == State.RUNNING) {
                val written = write()
                when {
                    written < 0 -> {
                        fail()
                        return
                    }
                    written == 0 -> {
                        consecutiveZeros++
                        if (consecutiveZeros >= MAX_CONSECUTIVE_ZEROS) {
                            fail()
                            return
                        }
                    }
                    else -> consecutiveZeros = 0
                }
            }
        } catch (error: Exception) {
            fail()
        }
    }

    /** Called before the platform track is stopped, so the stop's own write error is not a failure. */
    fun stop() {
        state.compareAndSet(State.RUNNING, State.STOPPED)
    }

    private fun fail() {
        if (state.compareAndSet(State.RUNNING, State.FAILED)) onFailed()
    }
}
