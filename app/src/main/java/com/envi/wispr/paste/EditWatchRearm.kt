package com.envi.wispr.paste

import com.envi.wispr.dictionary.ObservedInsertion

/**
 * #574: why an edit watch waits for its field's next input session instead of watching now.
 *
 * - [COMMIT_FINISHED]: words verified by COMMIT, then the app finished the input session before any edit was seen
 *   (LinkedIn restarts its session about 2 ms after the commit).
 * - [COMMIT_RESTARTED]: the same, with a start and no finish between.
 * - [PASTE_VERIFIED]: words verified by PASTE on the node; the pipe's generation at verification proves nothing about
 *   the field, so the next session start must prove it (DuckDuckGo's web boxes).
 */
internal enum class RearmEntry { COMMIT_FINISHED, COMMIT_RESTARTED, PASTE_VERIFIED }

/**
 * One read of the editor holding input focus in the saved target's window, made off main for a waiting watch
 * ([EditorTargetTracker.rearmFocusProbe]). Plain values only: nothing here reaches back into the framework.
 */
internal class RearmFocusRead(
    /** The focused node is framework-equal (`AccessibilityNodeInfo.equals`) to the saved target. */
    val sameNode: Boolean,
    val windowId: Int,
    val packageName: String?,
    /** The window the read searched holds window focus. */
    val windowFocused: Boolean,
    /** The node itself reports input focus. */
    val inputFocused: Boolean,
    val editable: Boolean,
    val protected: Boolean,
    val showingHint: Boolean,
    val text: String?,
)

/** What one input event, read, timeout or answer does to a waiting watch. */
internal sealed interface RearmStep {
    /** Nothing to do; keep waiting. */
    data object Wait : RearmStep

    /** Read the focused editor off main now; the answer must carry [token]. */
    data class Prove(val generation: Long, val token: Int) : RearmStep

    /** End the watch; [check] names the failed predicate (content-free). */
    data class Cancel(val check: String) : RearmStep

    /**
     * Start a fresh edit chain from the ORIGINAL [insertion] at [generation]. Only events at or after [cutoff] may
     * supply a correction; [deadline] is the original watch's, never reset.
     */
    data class Rearm(val insertion: ObservedInsertion, val generation: Long, val cutoff: Long, val deadline: Long) : RearmStep
}

/**
 * #574: the decisions of a watch that waits for its field's next input session. Android-free so every transition is
 * driven from the JVM; [DictionaryEditWatch] owns the threads, the framework reads and the logging.
 *
 * Exactly ONE input start is accepted after the wait begins. That start must be the target's package and allow
 * learning; then an off-main read must show the saved node itself holding input focus in its focused window, with
 * full non-hint text equal to the original observation (space-folded). Back on main, the session started by that
 * start must still be live and learnable, and the take, consent and focus owners still current. Any further start,
 * a finish during the read, a text event from the field during the wait, another editor taking focus, the target
 * window's removal or the deadline ends it. An ended wait answers [RearmStep.Wait] to everything, so a late answer
 * changes nothing.
 */
internal class EditWatchRearm(
    val entry: RearmEntry,
    /** The original observation, its text already space-folded. */
    val insertion: ObservedInsertion,
    val windowId: Int,
    val packageName: String,
    /** The pipe's generation when the wait began; the accepted start must come after it. */
    private val sinceGeneration: Long,
    /** Text events at or after this uptime are edits the watch never saw; earlier ones are the insertion's own. */
    private val evidenceSince: Long,
    val deadline: Long,
) {
    private sealed interface Phase {
        data object AwaitingStart : Phase
        data class Proving(val generation: Long, val token: Int) : Phase
        data object Ended : Phase
    }

    private var phase: Phase = Phase.AwaitingStart
    private var tokens = 0

    /** Which phase the wait is in, for the expiry line (state only). */
    val state: String
        get() = when (phase) {
            Phase.AwaitingStart -> "awaiting_start"
            is Phase.Proving -> "proving"
            Phase.Ended -> "ended"
        }

    private fun end(check: String): RearmStep {
        phase = Phase.Ended
        return RearmStep.Cancel(check)
    }

    /** An input session started on the pipe at [generation] for [packageName]; [optedOut]: the editor asks for no learning. */
    fun onStart(generation: Long, packageName: String?, optedOut: Boolean, now: Long): RearmStep = when (phase) {
        Phase.Ended -> RearmStep.Wait
        is Phase.Proving -> end("second_input_session")
        Phase.AwaitingStart -> when {
            now >= deadline -> end("deadline_passed")
            generation <= sinceGeneration -> end("stale_input_generation")
            packageName != this.packageName -> end("foreign_input_session")
            optedOut -> end("input_opted_out_of_learning")
            else -> {
                val token = ++tokens
                phase = Phase.Proving(generation, token)
                RearmStep.Prove(generation, token)
            }
        }
    }

    /** An input session finished on the pipe. Before the start it only clears the way; during the read it moves the session. */
    fun onFinish(): RearmStep = when (phase) {
        Phase.Ended, Phase.AwaitingStart -> RearmStep.Wait
        is Phase.Proving -> end("input_finished_during_proof")
    }

    /**
     * A text-changed event that is not a space-type no-op ([isFoldedNoOp] is the caller's filter). From the target's
     * window and package, at or after [evidenceSince], it is an edit the proof cannot account for.
     */
    fun onTextEvent(eventTime: Long, windowId: Int, packageName: String?): RearmStep = when {
        phase == Phase.Ended -> RearmStep.Wait
        eventTime < evidenceSince || windowId != this.windowId || packageName != this.packageName -> RearmStep.Wait
        else -> end("text_event_while_awaiting_input")
    }

    /** The tracker remembered an editor; [isTarget]: it is the saved target. A move to another editor ends the wait. */
    fun onEditorFocused(isTarget: Boolean): RearmStep = when {
        phase == Phase.Ended || isTarget -> RearmStep.Wait
        else -> end("focus_moved_to_other_editor")
    }

    /** A window was removed. */
    fun onWindowRemoved(windowId: Int): RearmStep = when {
        phase == Phase.Ended || windowId != this.windowId -> RearmStep.Wait
        else -> end("target_window_removed")
    }

    /** The off-main read for [token] did not answer in time; its answer, if it ever comes, is discarded. */
    fun proofTimedOut(token: Int): RearmStep {
        val proving = phase as? Phase.Proving ?: return RearmStep.Wait
        return if (proving.token == token) end("rearm_proof_timed_out") else RearmStep.Wait
    }

    /**
     * On main: the off-main [read] for [token] answered. [learnableGeneration] is the pipe's live session for the target
     * package that allows learning ([EditorInputSession.learnableGeneration]), or null. [ownersCurrent]: consent, the
     * take, the target and no newer insertion are all still current.
     */
    fun answered(token: Int, read: RearmFocusRead?, learnableGeneration: Long?, ownersCurrent: Boolean, now: Long): RearmStep {
        val proving = phase as? Phase.Proving ?: return RearmStep.Wait
        if (proving.token != token) return RearmStep.Wait
        val failed = when {
            now >= deadline -> "deadline_passed"
            read == null -> "rearm_read_failed"
            !read.windowFocused -> "window_not_focused"
            read.windowId != windowId -> "focus_in_other_window"
            read.packageName != packageName -> "focus_in_other_package"
            !read.sameNode -> "focus_on_other_field"
            !read.inputFocused -> "field_not_input_focused"
            !read.editable -> "field_not_editable"
            read.protected -> "protected_field"
            read.showingHint || read.text == null -> "text_unreadable"
            AccessibilityInsertionRules.foldSpaces(read.text) != insertion.text -> "text_changed"
            learnableGeneration == null -> "input_not_learnable"
            learnableGeneration != proving.generation -> "input_generation_changed"
            !ownersCurrent -> "owners_not_current"
            else -> null
        }
        if (failed != null) return end(failed)
        phase = Phase.Ended
        return RearmStep.Rearm(insertion, proving.generation, now, deadline)
    }
}
