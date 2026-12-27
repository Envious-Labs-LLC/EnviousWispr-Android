package com.envi.wispr.vad

/**
 * Per-take detector handle owned by [SilenceVadService] and pooled in [VadSessionCache] so `:vad`
 * reuses one verified `OrtSession` across takes while resetting only per-take state (`h`, `c`,
 * scratch buffers, and [SilenceStopDetector]).
 */
internal interface VadTakeSession {
    fun processBlock(pcm16: ByteArray): Boolean
    fun reset(pauseSeconds: Float)
    fun clearTakeState()
    fun release()
}

/**
 * Single-slot reusable detector session cache for the `:vad` process.
 *
 * The pinned `silero_vad.onnx` asset ships inside the immutable APK and carries no cross-take state
 * once `h`, `c`, PCM scratch buffers, and [SilenceStopDetector] are reset. Reusing the live
 * `OrtSession` across takes avoids re-reading, re-hashing, and re-compiling the ONNX graph inside
 * `:vad`'s 2,000 ms `start` deadline while retaining at most one session in the process.
 *
 * Ownership is exclusive borrow/park: while a take owns a session, the cache slot is empty so two
 * service instances can never touch one mutable `OrtSession` concurrently. Any failed `reset`,
 * failed `clearTakeState`, or failed inference discards and closes the session so the next take
 * opens a fresh verified session.
 */
internal class VadSessionCache<S : VadTakeSession> {
    internal data class Acquired<S : VadTakeSession>(val session: S, val reused: Boolean)

    private val lock = Any()
    private var idle: S? = null

    /**
     * Acquire a ready session configured for [pauseSeconds]: reuses [current] if the caller already
     * owns a healthy one (e.g., a newer take preempted an earlier take before `finish`), else borrows
     * the parked process-wide session if present, else opens a fresh one via [open].
     *
     * Never holds [lock] while running [VadTakeSession.reset], [VadTakeSession.release], or [open].
     */
    fun acquire(
        current: S?,
        pauseSeconds: Float,
        open: (Float) -> S?,
    ): Acquired<S>? {
        if (current != null) {
            if (tryReset(current, pauseSeconds)) return Acquired(current, reused = true)
            current.release()
        }
        val parked = synchronized(lock) {
            val found = idle
            idle = null
            found
        }
        if (parked != null) {
            if (tryReset(parked, pauseSeconds)) return Acquired(parked, reused = true)
            parked.release()
        }
        val opened = open(pauseSeconds) ?: return null
        return Acquired(opened, reused = false)
    }

    /**
     * Return a healthy session to the idle slot after clearing its per-take recurrent and PCM state.
     * If clearing fails or another session is already parked, the broken or displaced session is
     * released immediately so at most one `OrtSession` stays allocated.
     */
    fun park(session: S) {
        val cleared = runCatching { session.clearTakeState() }.isSuccess
        if (!cleared) {
            session.release()
            return
        }
        val displaced = synchronized(lock) {
            val previous = idle
            idle = session
            previous
        }
        displaced?.release()
    }

    /** Close and evict any idle session (for critical memory trim or test cleanup). */
    fun clear() {
        val previous = synchronized(lock) {
            val found = idle
            idle = null
            found
        }
        previous?.release()
    }

    private fun tryReset(session: S, pauseSeconds: Float): Boolean =
        runCatching { session.reset(pauseSeconds) }.isSuccess
}
