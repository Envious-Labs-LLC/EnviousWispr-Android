package com.envi.wispr.paste

/**
 * The stretch, from the FIRST refocus check after a pin, in which every check found NO input focus in the pinned window
 * (#606). This is the evidence that the take's own stop left the field without focus: any sign of focus since the pin (a
 * check that did not see nothing, a focus event in the pinned window, the editor located with focus, or a spent refocus)
 * [interrupt]s it for the rest of the pin, so a later empty read never counts (Codex round 2 reviews 1 to 4).
 * Main thread only, like the tracker that owns it.
 */
internal class FocusGap(private val graceMs: Long) {
    private var startMs = -1L
    private var pending = false
    private var interrupted = false

    /** A new pin: nothing seen yet. */
    fun pin() {
        startMs = -1L
        pending = false
        interrupted = false
    }

    /** Any sign of focus since the pin; the gap cannot pass again until the next [pin]. */
    fun interrupt() {
        interrupted = true
    }

    /** Opens a check; a previous check that ended without [sawNothing] interrupts the gap. */
    fun beginCheck() {
        if (pending) interrupted = true
        pending = true
    }

    /** This check saw nothing focused at [nowMs]; true once the uninterrupted stretch has lasted [graceMs]. */
    fun sawNothing(nowMs: Long): Boolean {
        pending = false
        if (interrupted) return false
        if (startMs < 0) startMs = nowMs
        return nowMs - startMs >= graceMs
    }
}
