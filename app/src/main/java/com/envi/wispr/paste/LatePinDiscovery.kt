package com.envi.wispr.paste

/**
 * What the late pin's off-main probe read (#603): the node Android named as holding input focus, refreshed, and
 * whether its window held input focus after that refresh. Every field was read off main; [node] is handed to the
 * main-thread adoption, which owns it from then on.
 */
internal class LatePinSample<N : Any>(
    val node: N,
    val windowId: Int,
    val packageName: String?,
    val className: String,
    val viewId: String?,
    /** False when the node sat in another window (it is then never refreshed) or its refresh failed. */
    val refreshed: Boolean,
    val editable: Boolean,
    val focused: Boolean,
    val visible: Boolean,
    val windowFocused: Boolean,
)

/**
 * The main-thread decision on a late pin probe's answer (#603), `"ok"` or a content-free code for why not, checked in
 * this order. [alreadyPinned]: another pin won meanwhile. [sameWindow]: Android's focus search covers every window,
 * so an answer outside the window captured at the take's start is never this take's editor. [rejection]: the full
 * [EditorRule] on the probe's refreshed read, admission read on main. [focusMoved]: a focus event arrived after the
 * pin, so a field switch in the same window could precede the probe's sample. [corroborated]: pin-time evidence that
 * the answered node is the field the take started in.
 */
internal fun latePinAdoption(
    alreadyPinned: Boolean,
    sameWindow: Boolean,
    windowFocused: Boolean,
    rejection: String?,
    focusMoved: Boolean,
    corroborated: Boolean,
): String = when {
    alreadyPinned -> "already_pinned"
    !sameWindow -> "other_window"
    !windowFocused -> "window_unfocused"
    rejection != null -> rejection
    focusMoved -> "focus_moved"
    !corroborated -> "uncorroborated"
    else -> "ok"
}

/**
 * The window a take's start may wait on for a late pin (#603): the ONE window holding input focus, when Android gave
 * no root for it. Two focused windows (another display) are ambiguous, so neither is waited on.
 */
internal fun latePinWindow(focusedWindows: Int, rootlessFocusedWindowId: Int?): Int? =
    rootlessFocusedWindowId?.takeIf { focusedWindows == 1 }

/**
 * A take's bounded late pin for an editor whose window has no root (#603, Gmail compose opened from a `mailto:` link
 * on the S26): the take's start found the focused window but could not read it, so it arms a wait here and the
 * probe asks Android for the input-focused node directly, off main.
 *
 * Ownership follows [BubbleFieldChecks]: every public call and [adopt] run on main; only [probe] runs on
 * [background]. One probe runs at a time: a wait armed while an earlier probe is still blocked (an app slow to
 * answer holds `findFocus` up to the framework's interaction timeout) waits for that slot, and only the LATEST armed
 * wait is started once it frees. The slot stays occupied until the blocking call actually returns, whatever
 * happened to the wait meanwhile.
 *
 * A wait ends on [end] (a new take, the take's release, delivery admission), on [close] (service teardown), and when
 * its one answer arrives. An answer is adopted only while its wait is still the armed one and within [budgetMs] of
 * the arm; anything else is released unadopted. Answers reach main [settleMs] after the probe returns, so an event
 * the framework batched before the probe's sample (a field switch, a window move) is delivered first.
 *
 * Kept free of Android types so the ordering can be driven step by step, and on real threads, from the JVM tests.
 */
internal class LatePinDiscovery<N : Any, C>(
    private val background: (Runnable) -> Unit,
    private val mainAfter: (Runnable, Long) -> Unit,
    private val now: () -> Long,
    private val budgetMs: Long,
    private val settleMs: Long,
    private val probe: (windowId: Int) -> LatePinSample<N>?,
    private val adopt: (Wait<C>, LatePinSample<N>) -> Unit,
    private val release: (N) -> Unit,
    private val log: (String) -> Unit = {},
) {
    /** One take's wait: the focused window captured at the pin, when it was armed, and the pin-time evidence. */
    class Wait<C>(val windowId: Int, val armedAtMs: Long, val context: C)

    private var wait: Wait<C>? = null
    private var running = false
    private var queued: Wait<C>? = null
    private var closed = false

    /** The window the armed wait is for, or null when none is armed. Main thread. */
    val armedWindowId: Int? get() = wait?.windowId

    /** Main thread. Replaces any armed wait with one for [windowId] and starts its probe, or queues it behind the slot. */
    fun arm(windowId: Int, context: C) {
        if (closed) return
        val armed = Wait(windowId, now(), context)
        wait = armed
        if (running) {
            queued = armed
            return
        }
        start(armed)
    }

    /** Main thread. Ends the armed wait: its answer, if one is still coming, is released unadopted. */
    fun end() {
        wait = null
        queued = null
    }

    /** Main thread. Nothing is adopted after this, and nothing further starts. Safe to call twice. */
    fun close() {
        end()
        closed = true
    }

    private fun start(armed: Wait<C>) {
        running = true
        val dispatched = runCatching {
            background(Runnable {
                // A throw off main is a probe that answered nothing; the slot must not stay "running" forever.
                val sample = runCatching { probe(armed.windowId) }.getOrNull()
                mainAfter(Runnable { completed(armed, sample) }, if (sample != null) settleMs else 0L)
            })
        }
        if (dispatched.isFailure) completed(armed, null)
    }

    private fun completed(armed: Wait<C>, sample: LatePinSample<N>?) {
        running = false
        val current = !closed && wait === armed
        if (current) wait = null
        when {
            sample == null -> if (current) log("Late pin discovery ended: check=no_answer")
            !current -> {
                release(sample.node)
                log("Late pin discovery ended: check=stale")
            }
            now() - armed.armedAtMs > budgetMs -> {
                release(sample.node)
                log("Late pin discovery ended: check=late")
            }
            else -> adopt(armed, sample)
        }
        if (closed) return
        val next = queued ?: return
        queued = null
        if (next === wait) start(next)
    }
}
