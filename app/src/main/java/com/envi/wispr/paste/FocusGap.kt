package com.envi.wispr.paste

/**
 * An unbroken stretch of refocus checks that each found NO input focus in the pinned window (#606). [beginCheck] opens a
 * check and [sawNothing] records that this check saw nothing focused; a check that ends without [sawNothing] (focus held
 * by any node, or a guard refusing first) breaks the stretch, so two separate gaps never add up (Codex round 2 review).
 * Main thread only, like the tracker that owns it.
 */
internal class FocusGap(private val graceMs: Long) {
    private var startMs = -1L
    private var pending = false

    /** Opens a check; the previous check's stretch survives only if that check saw nothing focused. */
    fun beginCheck() {
        if (pending) startMs = -1L
        pending = true
    }

    /** This check saw nothing focused at [nowMs]; true once the unbroken stretch has lasted [graceMs]. */
    fun sawNothing(nowMs: Long): Boolean {
        pending = false
        if (startMs < 0) startMs = nowMs
        return nowMs - startMs >= graceMs
    }

    fun reset() {
        startMs = -1L
        pending = false
    }
}
