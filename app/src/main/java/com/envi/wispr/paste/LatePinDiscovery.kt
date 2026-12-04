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
    /** The node's own field description, read after its refresh (zero, null and false when it did not refresh). */
    val inputType: Int = 0,
    val hint: String? = null,
    val multiLine: Boolean = false,
)

/**
 * The field the keyboard session described when the take started (#603), read on main from the session's
 * `EditorInfo` with no accessibility call. It is the only pin-time evidence of WHICH field the take started in, since
 * the window gave no root: a late pin is adopted, and later written, only into a node whose own description matches
 * it ([latePinFieldEvidence]). [imeOptions] and [fieldId] describe the session only; the node exposes neither.
 *
 * Residual, accepted: two editors in one window with the same input type and the same hint are indistinguishable here.
 * A field switch between such twins before the probe's sample, with its focus event and its session restart both
 * still undelivered when the answer is judged, could pin the twin.
 */
internal class FieldFingerprint(
    val packageName: String,
    val inputType: Int,
    val hint: String,
    val imeOptions: Int,
    val fieldId: Int,
) {
    /**
     * Whether the description can tell this field from a neighbour at all. A blank hint over plain single-line text
     * (or no input type) is what a Subject line and a search box share, so it identifies nothing.
     */
    val discriminating: Boolean
        get() {
            if (hint.isNotBlank()) return true
            if (inputType == android.text.InputType.TYPE_NULL) return false
            val core = inputType and (android.text.InputType.TYPE_MASK_CLASS or android.text.InputType.TYPE_MASK_VARIATION or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE)
            return core != (android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_NORMAL)
        }
}

/**
 * Whether the keyboard session and a node still prove the late pin's field (#603): null when they do, else a
 * content-free code. Pure, so it costs no accessibility call wherever it runs. Checked in order: a session existed at
 * the take's start with a discriminating [fingerprint]; that session is still the live one ([sessionLive], same
 * generation: a field switch restarts it); and the node is in the session's app and describes itself exactly as the
 * session described its field (input type, hint, and a line mode consistent with the type).
 */
internal fun latePinFieldEvidence(
    fingerprint: FieldFingerprint?,
    sessionPackage: String?,
    sessionLive: Boolean,
    nodePackage: String?,
    nodeInputType: Int,
    nodeHint: String?,
    nodeMultiLine: Boolean,
): String? = when {
    fingerprint == null || sessionPackage == null -> "no_session"
    !fingerprint.discriminating -> "weak_fingerprint"
    !sessionLive -> "session_changed"
    nodePackage == null || nodePackage != sessionPackage || nodePackage != fingerprint.packageName -> "field_package"
    nodeInputType != fingerprint.inputType -> "field_type"
    nodeHint.orEmpty() != fingerprint.hint -> "field_hint"
    fingerprint.inputType and android.text.InputType.TYPE_MASK_CLASS == android.text.InputType.TYPE_CLASS_TEXT &&
        nodeMultiLine != (fingerprint.inputType and android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0) -> "field_lines"
    else -> null
}

/**
 * The main-thread decision on a late pin probe's answer (#603), `"ok"` or a content-free code for why not, checked in
 * this order. [alreadyPinned]: another pin won meanwhile. [sameWindow]: Android's focus search covers every window,
 * so an answer outside the window captured at the take's start is never this take's editor. [rejection]: the full
 * [EditorRule] on the probe's refreshed read, admission read on main. [focusMoved]: a focus event arrived after the
 * pin, so a field switch in the same window could precede the probe's sample. [fieldEvidence]: why the answered node
 * is not proved to be the field the take started in ([latePinFieldEvidence]), or null when it is.
 */
internal fun latePinAdoption(
    alreadyPinned: Boolean,
    sameWindow: Boolean,
    windowFocused: Boolean,
    rejection: String?,
    focusMoved: Boolean,
    fieldEvidence: String?,
): String = when {
    alreadyPinned -> "already_pinned"
    !sameWindow -> "other_window"
    !windowFocused -> "window_unfocused"
    rejection != null -> rejection
    focusMoved -> "focus_moved"
    fieldEvidence != null -> fieldEvidence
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
        if (next !== wait) return
        // A take whose budget ran out while an earlier probe held the slot could never adopt an answer: it never probes.
        if (now() - next.armedAtMs > budgetMs) {
            wait = null
            log("Late pin discovery ended: check=late_before_probe")
            return
        }
        start(next)
    }
}
