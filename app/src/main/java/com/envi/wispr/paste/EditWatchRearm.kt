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
 * - [COMMIT_MOVED_BEFORE_VERIFY]: words verified by COMMIT whose session finished or restarted after the write and
 *   before the verifying read, so no watch could arm on it.
 */
internal enum class RearmEntry { COMMIT_FINISHED, COMMIT_RESTARTED, PASTE_VERIFIED, COMMIT_MOVED_BEFORE_VERIFY }

/** One input start on the pipe, tagged with the generation it began (#574). */
internal class RearmStart(val generation: Long, val packageName: String?, val optedOut: Boolean)

/**
 * The pipe as an insertion's write found it (#574): its generation, how many starts it had seen, whether any session
 * from the pin through the write asked for no personalized learning ([stickyOptOut]), and when the write was made
 * ([atUptime], uptime ms). That opt-out binds the whole take: a session the editor starts afterwards without the flag
 * cannot lift it. Focus departures and window removals from [atUptime] on break the take's [ContinuityRecord],
 * whenever they are delivered.
 */
internal class InputWriteMark(val generation: Long, val starts: Long, val optedOut: Boolean, val atUptime: Long)

/**
 * The pipe's opt-out record for the pinned package, taken when the editor is pinned (#574): how many sessions for it had
 * started with the no-personalized-learning flag ([optOutStarts]), and whether the package was opted out at the pin
 * ([optedOutAtPin]).
 */
internal class InputOptOutMark(val packageName: String, val optOutStarts: Long, val optedOutAtPin: Boolean)

/**
 * #574: whether the pinned package was opted out of learning at the pin: its session live at the pin has the flag
 * ([liveFlagged]); or a flagged session for it ended within [evidenceMs] before the pin ([flaggedEndedAt], the window
 * [EditorInputSession.lastLiveAt] proves a pin by); or a flagged session for it was the last to end and none started
 * since ([lastEndedFlagged], [sessionLive]), so nothing shows the field's next session will differ: continuity is
 * uncertain and learning is declined.
 */
internal fun optedOutAtPin(
    liveFlagged: Boolean,
    flaggedEndedAt: Long?,
    lastEndedFlagged: Boolean,
    sessionLive: Boolean,
    pinAt: Long,
    evidenceMs: Long,
): Boolean = liveFlagged ||
    flaggedEndedAt != null && flaggedEndedAt <= pinAt && pinAt - flaggedEndedAt <= evidenceMs ||
    lastEndedFlagged && !sessionLive

/**
 * #574: one take's continuity record, created at the write (immutable part: [mark], the pin's [identity] and
 * [windowId]) and appended to (breaks, the guard, the confirmation) until the save decision is made. The insertion
 * runner owns it from the write, then hands it to the service at verification, which hands it to the live watch, the
 * wait, the re-armed watch and the save job. The tracker appends every focus event to every open record, whatever
 * phase the take is in and whether or not a watch object still exists; [close] stops appends once nothing can save
 * from the take (no idle cost after that).
 *
 * The veto ([veto]) every decision point consults: verification (WatchNow and the wait alike), the wait's activation,
 * the active watch on each focus event (the guard), the fix's confirmation ([confirmIfUnbroken]) and the save. All
 * times are event times (uptime ms), so delivery order never matters.
 *
 * | Break | Counted when stamped | Vetoes when |
 * |---|---|---|
 * | Departure: a view focus on any node but the dictated editor (identity-checked) | at or after the write | stamped before the confirmation (or with none yet), or inside the re-arm guard |
 * | The dictated editor's window removed | at or after the write | as a departure |
 * | Ambiguous window change | from the guard's start, delivered after the re-arm activated | stamped inside the re-arm guard [guardFrom, guardUntil) |
 * | Record untracked (abandoned, see [abandon]) | always | always |
 *
 * Before a re-arm activates, an ambiguous window change is the wait's to judge (its proof re-reads focus), so it is
 * not a break. A Send or a departure stamped after a valid confirmation and outside the guard does not veto: the fix
 * stands. Only the earliest break of each kind is kept: a later one can veto only where the earliest already does,
 * since every veto window ends after its start.
 */
internal class ContinuityRecord(val mark: InputWriteMark, val identity: EditorIdentity, val windowId: Int) {
    val writeAt: Long get() = mark.atUptime

    private var breakAt = Long.MAX_VALUE
    private var breakKind: String? = null
    private var guardFrom = Long.MAX_VALUE
    private var guardUntil = Long.MIN_VALUE
    private var guardBreakAt = Long.MAX_VALUE
    private var confirmedAt = Long.MAX_VALUE

    /** No decision can still use this record; appends stop. */
    @get:Synchronized var closed = false
        private set

    /** A departure (or the window's removal, [kind]) at [eventTime]. */
    @Synchronized fun departed(eventTime: Long, kind: String) {
        if (closed || eventTime < writeAt || eventTime >= breakAt) return
        breakAt = eventTime
        breakKind = kind
    }

    /** An ambiguous window change at [eventTime]; a break only once the re-arm guard is armed ([armGuard]). */
    @Synchronized fun windowChanged(eventTime: Long) {
        if (closed || guardUntil == Long.MIN_VALUE || eventTime < guardFrom) return
        if (eventTime < guardBreakAt) guardBreakAt = eventTime
    }

    /** The re-arm activated: its guard is [from] (the accepted start) until [until] ([RearmStep.Rearm.guardUntil]). */
    @Synchronized fun armGuard(from: Long, until: Long) {
        guardFrom = from
        guardUntil = until
    }

    /** Marks the fix confirmed at [at] unless a break already vetoes; false when it does. */
    @Synchronized fun confirmIfUnbroken(at: Long): Boolean {
        if (veto() != null) return false
        if (confirmedAt == Long.MAX_VALUE) confirmedAt = at
        return true
    }

    /** Why the take's continuity is broken, by the table above, or null. */
    @Synchronized fun veto(): String? = when {
        breakAt < confirmedAt -> breakKind
        breakAt >= guardFrom && breakAt < guardUntil -> breakKind
        guardBreakAt >= guardFrom && guardBreakAt < guardUntil -> "window_changed_in_rearm_guard"
        else -> null
    }

    /** The record can no longer be tracked (too many open, or held past its bound): it vetoes from here on. */
    @Synchronized fun abandon() {
        breakAt = Long.MIN_VALUE
        breakKind = "continuity_untracked"
        closed = true
    }

    @Synchronized fun close() {
        closed = true
    }
}

/**
 * #574: whether any session for the pinned package, from the pin through the write, opted out of learning: the one live
 * at the pin, any started since (even one already finished, as when an opted-out editor ends its session but still
 * accepts a paste), or the one live at the write. With none seen and no session live at the write (a web box that never
 * starts input), the later restart's own flags decide. With no pin record, only the live session is known.
 */
internal fun stickyOptOut(pin: InputOptOutMark?, optOutStartsNow: Long, liveOptedOutNow: Boolean): Boolean =
    liveOptedOutNow || pin != null && (pin.optedOutAtPin || optOutStartsNow > pin.optOutStarts)

/** What the pipe did between an insertion's write and its verification (#574). */
internal sealed interface InputSinceWrite {
    /** No start since the write: the wait judges the next one. */
    data object NoStart : InputSinceWrite

    /** Exactly one start since the write, retained so the wait judges it as if it came after verification. */
    class OneStart(val start: RearmStart) : InputSinceWrite

    /** More than one start: a further session already began, so nothing can be tied to the field. */
    data object SeveralStarts : InputSinceWrite
}

/**
 * #574: the starts the pipe saw after [mark]. [starts] is the pipe's start count now and [last] its latest start; with
 * exactly one start since the write, [last] is that first post-write start.
 */
internal fun inputSinceWrite(mark: InputWriteMark, starts: Long, last: RearmStart?): InputSinceWrite = when {
    starts == mark.starts -> InputSinceWrite.NoStart
    starts == mark.starts + 1 && last != null && last.generation > mark.generation -> InputSinceWrite.OneStart(last)
    else -> InputSinceWrite.SeveralStarts
}

/** How a verified insertion's edit watch begins (#574). */
internal sealed interface ArmPlan {
    /** A COMMIT whose verified session is still the pipe's live one: watch now, as before #574. */
    data object WatchNow : ArmPlan

    /** Wait for the field's next input session from [sinceGeneration]; [prior] is a start already seen since the write. */
    class Await(val entry: RearmEntry, val sinceGeneration: Long, val prior: RearmStart?) : ArmPlan

    class Refuse(val check: String) : ArmPlan
}

/**
 * #574: the plan for a verified insertion. [commitSessionLive]: a COMMIT's verified session is still live (null for a
 * PASTE). [mark] is the pipe at the write and [since] what it did from then to verification, so a session the editor
 * restarted in that gap is judged exactly as one restarted after verification, whichever order the callbacks came in.
 */
internal fun armPlan(commitSessionLive: Boolean?, mark: InputWriteMark?, since: InputSinceWrite?): ArmPlan {
    // Checked first, whatever any later session says: the field opted out when the words went in.
    if (mark?.optedOut == true) return ArmPlan.Refuse("write_session_opted_out_of_learning")
    if (commitSessionLive == true) return ArmPlan.WatchNow
    if (mark == null || since == null) return ArmPlan.Refuse("no_write_mark")
    val entry = if (commitSessionLive == null) RearmEntry.PASTE_VERIFIED else RearmEntry.COMMIT_MOVED_BEFORE_VERIFY
    return when (since) {
        InputSinceWrite.NoStart -> ArmPlan.Await(entry, mark.generation, null)
        is InputSinceWrite.OneStart -> ArmPlan.Await(entry, mark.generation, since.start)
        InputSinceWrite.SeveralStarts -> ArmPlan.Refuse("second_input_session_before_verify")
    }
}

/**
 * #574: what names an editor beyond its accessibility node id, which an app may reuse for a different editor: the app's
 * own logical id (API 33+, null when the app sets none), its class and its view id. Plain values, read off a node with no
 * IPC.
 */
internal class EditorIdentity(val uniqueId: String?, val className: String?, val viewId: String?) {
    /**
     * Whether [now] can be the same editor: every part this (the original) carries must match exactly, so a logical id
     * the original had and [now] lacks or changes refuses. A part the original lacks says nothing.
     */
    fun admits(now: EditorIdentity): Boolean =
        (uniqueId == null || now.uniqueId == uniqueId) &&
            (className == null || now.className == className) &&
            (viewId == null || now.viewId == viewId)
}

/**
 * One off-main read of the SAVED target node for a waiting watch ([EditorTargetTracker.rearmFocusProbe]): the node
 * copy refreshed, never a focus search. Plain values only. Build it with [of], which reads the node's text only once
 * the node is proved to be the dictated field.
 */
internal class RearmFocusRead private constructor(
    val windowId: Int,
    val packageName: String?,
    /** The saved node's window holds window focus. */
    val windowFocused: Boolean,
    /** The saved node itself reports input focus. */
    val inputFocused: Boolean,
    val visible: Boolean,
    val editable: Boolean,
    val protected: Boolean,
    /** The refreshed node still carries the original's identity ([EditorIdentity.admits]). */
    val sameEditor: Boolean,
    val showingHint: Boolean,
    /** Null unless the node was proved to be the dictated field and unprotected. */
    val text: String?,
) {
    companion object {
        /**
         * The read, with [hint] and [text] asked ONLY when the node is in [expectedWindowId] and [expectedPackage], in a
         * focused window, focused, visible, editable, not protected and still the original editor ([sameEditor]): text
         * is read from the dictated field alone.
         */
        fun of(
            expectedWindowId: Int,
            expectedPackage: String,
            windowId: Int,
            packageName: String?,
            windowFocused: Boolean,
            inputFocused: Boolean,
            visible: Boolean,
            editable: Boolean,
            protected: Boolean,
            sameEditor: Boolean,
            hint: () -> Boolean,
            text: () -> String?,
        ): RearmFocusRead {
            val proved = windowId == expectedWindowId && packageName == expectedPackage && windowFocused &&
                inputFocused && visible && editable && !protected && sameEditor
            return RearmFocusRead(windowId, packageName, windowFocused, inputFocused, visible, editable, protected, sameEditor,
                showingHint = proved && hint(), text = if (proved) text() else null)
        }
    }
}

/** A text event's metadata for a waiting watch (#574): when, which window, which package. Never its text. */
internal interface TextEventMeta {
    val eventTime: Long
    val windowId: Int
    val packageName: String?
}

/** What one input event, read, timeout or answer does to a waiting watch. */
internal sealed interface RearmStep {
    /** Nothing to do; keep waiting. */
    data object Wait : RearmStep

    /** Resolve the text event's source off main; only the dictated field's own edit ends the wait. */
    data object CheckSource : RearmStep

    /** Hold the text event, unread, until the proof answers; its source is resolved before any re-arm. */
    data object Hold : RearmStep

    /** The proof passed: resolve every held event's source off main, one at a time, before the re-arm. */
    data object ResolveHeld : RearmStep

    /** Every held event was a sibling's: judge activation now with fresh owners, session and time ([EditWatchRearm.activate]). */
    data object Activate : RearmStep

    /**
     * The gate passed: hold activation for [EditWatchRearm.SETTLE_MS], then call [EditWatchRearm.settled], which runs
     * the final proof. The cached window list the proof read may lag a focus move; a window event arriving in this time
     * re-proves instead.
     */
    data object Settle : RearmStep

    /** Read the focused editor off main now; the answer must carry [token]. */
    data class Prove(val generation: Long, val token: Int) : RearmStep

    /** End the watch; [check] names the failed predicate (content-free). */
    data class Cancel(val check: String) : RearmStep

    /**
     * Start a fresh edit chain from the ORIGINAL [insertion] at [generation]. Only events at or after [cutoff] may
     * supply a correction; [deadline] is the original watch's, never reset.
     */
    data class Rearm(
        val insertion: ObservedInsertion,
        val generation: Long,
        val cutoff: Long,
        val deadline: Long,
        /**
         * When this activation sequence began (uptime): the accepted start, so its first proof, every re-proof, the
         * settle hold and the final proof all lie after it. A window change or departure stamped from here until
         * [guardUntil], delivered after activation, breaks the take's continuity ([ContinuityRecord.armGuard]).
         */
        val guardFrom: Long,
    ) : RearmStep {
        /** The end of the post-activation guard: [cutoff] plus [EditWatchRearm.SETTLE_MS]. */
        val guardUntil: Long get() = cutoff + EditWatchRearm.SETTLE_MS
    }
}

/**
 * #574: the decisions of a watch that waits for its field's next input session. Android-free so every transition is
 * driven from the JVM; [DictionaryEditWatch] owns the threads, the framework reads and the logging.
 *
 * Exactly ONE input start is accepted after the wait begins. That start must be the target's package and allow
 * learning; then an off-main refresh of the saved node must show it holding input focus in its focused window, with
 * full non-hint text equal to the original observation (space-folded). Back on main, the session started by that
 * start must still be live and learnable, and the take, consent and focus owners still current. Any further start,
 * a finish during the read, a text event from the field during the wait, another editor taking focus, the target
 * window's removal or the deadline ends it. An ended wait answers [RearmStep.Wait] to everything, so a late answer
 * changes nothing.
 *
 * Every activation passes one gate ([gate]) three times: when the proof (and any held events) pass, after a settle
 * hold of [SETTLE_MS] ([settled]), and on the answer of one FINAL proof launched when the hold ends: deadline, focus
 * revision, session and owners. A quiet hold is not proof, since a window focus event may be replaced by a later window
 * change of another kind; only the final read re-arms. Any window change (the target's own included) during a read,
 * the held events' resolution or the hold cannot decide alone, so the gate re-proves (at most [MAX_REPROOFS] times)
 * and only a fresh read decides.
 *
 * Why a settle hold rather than a fresh window read: on API 33+ every public window list
 * (`AccessibilityService.getWindows`, `getWindowsOnAllDisplays`) is served from the service's shared
 * AccessibilityCache while it is enabled, and the only bypasses (`setCacheEnabled`, `clearCache`) change state the
 * insertion path's own uncached reads depend on (#592). The cache is fed by the same window events this watch
 * receives, so a focus move the cached read missed surfaces here as a window event within the hold.
 *
 * Focus events older than [focusSince] (the write) were queued before the words went in (the insertion runner's own
 * refocus before a paste, say) and are ignored. One from the write on but delivered only now, older than
 * [evidenceSince], happened between the write and verification: a departure then ends the wait, as it would have had
 * it been delivered before verification (the take's [ContinuityRecord] holds the same rule).
 */
internal class EditWatchRearm<E>(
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
    /** The write's uptime ([InputWriteMark.atUptime]), or the active watch's start: focus events from here on count. */
    private val focusSince: Long,
) {
    private sealed interface Phase {
        data object AwaitingStart : Phase
        /** [final]: the proof after the settle hold; its passing answer re-arms ([settled]). */
        class Proving(val generation: Long, val token: Int, val final: Boolean = false) : Phase {
            /** Its off-main read has begun ([proofLaunched]); only from then can a focus change make it stale. */
            var launched = false
        }
        /**
         * A proof passed (or a settle hold ended); [proved] waits until every held text event's source is resolved,
         * then continues where it stood ([then]): held siblings never send a later phase back to an earlier one.
         */
        class Resolving(val proved: RearmStep.Rearm, val then: AfterHeld) : Phase
        /** The gate passed for [proved]; activation waits out the settle hold ([RearmStep.Settle]). */
        class Settling(val proved: RearmStep.Rearm) : Phase
        data object Ended : Phase
    }

    /** #574: what a passed proof does once its held text events all resolved to siblings ([activate]). */
    private enum class AfterHeld {
        /** A first proof passed: the gate, then the settle hold. */
        SETTLE,
        /** The settle hold ended: the gate, then the final proof (no second hold). */
        FINAL_PROOF,
        /** The final proof passed: the gate, then the re-arm (no further hold or proof). */
        REARM,
    }

    private var phase: Phase = Phase.AwaitingStart

    /** When the accepted start was judged (uptime): the re-arm's guard begins here ([RearmStep.Rearm.guardFrom]). */
    private var startedAt = Long.MIN_VALUE
    private var tokens = 0

    /**
     * The one owner of the held text events: every event held from the start on and not yet resolved, kept across
     * re-proofs, plus the one being resolved ([resolvingHeld]). Bounded by [MAX_HELD_TEXT_EVENTS]; activation needs
     * both empty.
     */
    private val held = ArrayDeque<E>()
    private var resolvingHeld: E? = null

    /** An ambiguous window focus change arrived after the running proof's read began; only a fresh proof decides. */
    private var focusStale = false
    private var reproofs = 0

    /** Which phase the wait is in, for the expiry line (state only). */
    val state: String
        get() = when (phase) {
            Phase.AwaitingStart -> "awaiting_start"
            is Phase.Proving -> "proving"
            is Phase.Resolving -> "resolving"
            is Phase.Settling -> "settling"
            Phase.Ended -> "ended"
        }

    private fun end(check: String): RearmStep {
        phase = Phase.Ended
        return RearmStep.Cancel(check)
    }

    /** An input session started on the pipe at [generation] for [packageName]; [optedOut]: the editor asks for no learning. */
    fun onStart(generation: Long, packageName: String?, optedOut: Boolean, now: Long): RearmStep = when (phase) {
        Phase.Ended -> RearmStep.Wait
        is Phase.Proving, is Phase.Resolving, is Phase.Settling -> end("second_input_session")
        Phase.AwaitingStart -> when {
            now >= deadline -> end("deadline_passed")
            generation <= sinceGeneration -> end("stale_input_generation")
            packageName != this.packageName -> end("foreign_input_session")
            optedOut -> end("input_opted_out_of_learning")
            else -> {
                startedAt = now
                val token = ++tokens
                phase = Phase.Proving(generation, token)
                RearmStep.Prove(generation, token)
            }
        }
    }

    /**
     * A start the pipe already saw between the write and verification, replayed now ([InputSinceWrite.OneStart]).
     * [liveGeneration] is the pipe's live, learnable session for the target package now
     * ([EditorInputSession.learnableGeneration]): unless it is that start's own, the session has since finished or
     * moved (or stopped allowing learning), so no proof is launched for it.
     */
    fun onReplayedStart(start: RearmStart, liveGeneration: Long?, now: Long): RearmStep = when {
        phase != Phase.AwaitingStart -> onStart(start.generation, start.packageName, start.optedOut, now)
        liveGeneration != start.generation -> end("replayed_start_not_live")
        else -> onStart(start.generation, start.packageName, start.optedOut, now)
    }

    /** An input session finished on the pipe. Before the start it only clears the way; during the read it moves the session. */
    fun onFinish(): RearmStep = when (phase) {
        Phase.Ended, Phase.AwaitingStart -> RearmStep.Wait
        is Phase.Proving, is Phase.Resolving, is Phase.Settling -> end("input_finished_during_proof")
    }

    /**
     * A text-changed event, judged by its [TextEventMeta] alone: its text is never read here. Only one from the
     * target's window and package, at or after [evidenceSince], can matter, and only when its source is the dictated
     * field (the exact-source rule the active watch uses): before the start its source is resolved at once
     * ([RearmStep.CheckSource], answered by [onSourceAnswered]). From the start on it is held ([RearmStep.Hold]) and
     * resolved after the proof passes ([RearmStep.ResolveHeld], [takeHeld]), so a sibling's edit is ignored whenever
     * it lands; more than [MAX_HELD_TEXT_EVENTS] unresolved ends the wait. [snapshot] makes the copy that is held; it
     * runs only for an event that is held.
     */
    fun onTextEvent(event: TextEventMeta, snapshot: () -> E): RearmStep {
        if (phase == Phase.Ended) return RearmStep.Wait
        if (event.eventTime < evidenceSince || event.windowId != windowId || event.packageName != packageName) return RearmStep.Wait
        if (phase == Phase.AwaitingStart) return RearmStep.CheckSource
        if (held.size + (if (resolvingHeld != null) 1 else 0) >= MAX_HELD_TEXT_EVENTS) return end("text_events_overflow_during_proof")
        held.addLast(snapshot())
        return RearmStep.Hold
    }

    /**
     * The next held event to resolve, once the proof passed and none is being resolved; null otherwise. Its answer is
     * [onSourceAnswered].
     */
    fun takeHeld(): E? {
        if (phase !is Phase.Resolving || resolvingHeld != null) return null
        return held.removeFirstOrNull()?.also { resolvingHeld = it }
    }

    /**
     * The source of a checked or held text event, resolved off main: true, the dictated field (its own edit ends the
     * wait); false, another node (ignored); null, unknown (missing source trust ends the wait). The last held event's
     * sibling answer, with nothing else held, releases the passed proof's re-arm.
     */
    fun onSourceAnswered(isTarget: Boolean?): RearmStep {
        val resolving = phase is Phase.Resolving
        if (resolving) resolvingHeld = null
        return when {
            phase == Phase.Ended -> RearmStep.Wait
            isTarget == null -> end("text_event_source_unavailable")
            isTarget -> end(if (resolving) "text_event_during_proof" else "text_event_while_awaiting_input")
            !resolving || held.isNotEmpty() -> RearmStep.Wait
            else -> RearmStep.Activate
        }
    }

    /**
     * A CONFIRMED focus move onto an editor ([isConfirmedEditorFocus]) at [eventTime]; [isTarget]: it is the saved
     * target. A move to another editor ends the wait, even if the user later returns; one queued before the watch began
     * ([focusSince]) says nothing about it.
     */
    fun onEditorFocused(isTarget: Boolean, eventTime: Long): RearmStep = when {
        phase == Phase.Ended || isTarget || eventTime < focusSince -> RearmStep.Wait
        else -> end("focus_moved_to_other_editor")
    }

    /** A window was removed. */
    fun onWindowRemoved(windowId: Int): RearmStep = when {
        phase == Phase.Ended || windowId != this.windowId -> RearmStep.Wait
        else -> end("target_window_removed")
    }

    /**
     * A focus event during the wait, classified by [focusSignal]. A departure (another view took focus) ends the wait
     * in every phase, before any start included: focus left the field after the write. An ambiguous window change marks a
     * launched proof, or a passed one still resolving or settling, stale, so activation re-proves instead; before a read
     * launches it does not matter, since the read reads focus itself. An event from before [focusSince] predates the
     * write and is ignored; a departure from the write on that was delivered only after the wait began ([evidenceSince])
     * ends it too.
     */
    fun onFocusSignal(signal: FocusSignal, eventTime: Long): RearmStep {
        if (phase == Phase.Ended || eventTime < focusSince) return RearmStep.Wait
        if (eventTime < evidenceSince) return if (signal == FocusSignal.DEPARTURE) end("focus_moved_before_verify") else RearmStep.Wait
        val running = (phase as? Phase.Proving)?.launched == true || phase is Phase.Resolving || phase is Phase.Settling
        return when (signal) {
            FocusSignal.NONE -> RearmStep.Wait
            // Before any start or read too: focus left the field after the write, so a later start proves nothing.
            FocusSignal.DEPARTURE -> end(if (running) "focus_moved_during_proof" else "focus_moved_while_awaiting_input")
            FocusSignal.AMBIGUOUS -> { if (running) focusStale = true; RearmStep.Wait }
        }
    }

    /** The watch launched the off-main read for [token]; focus changes from here on can make it stale. */
    fun proofLaunched(token: Int) {
        val proving = phase as? Phase.Proving ?: return
        if (proving.token != token) return
        proving.launched = true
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
    fun answered(
        token: Int,
        read: RearmFocusRead?,
        learnableGeneration: Long?,
        ownersCurrent: Boolean,
        now: Long,
    ): RearmStep {
        val proving = phase as? Phase.Proving ?: return RearmStep.Wait
        if (proving.token != token) return RearmStep.Wait
        if (now >= deadline) return end("deadline_passed")
        // A window focus change landed while the read ran: its answer may predate it, so only a fresh read decides.
        if (focusStale) return reprove(proving.generation)
        val failed = when {
            read == null -> "rearm_read_failed"
            !read.windowFocused -> "window_not_focused"
            read.windowId != windowId -> "focus_in_other_window"
            read.packageName != packageName -> "focus_in_other_package"
            !read.sameEditor -> "field_identity_changed"
            !read.inputFocused -> "field_not_input_focused"
            !read.visible -> "field_not_visible"
            !read.editable -> "field_not_editable"
            read.protected -> "protected_field"
            read.showingHint || read.text == null -> "text_unreadable"
            AccessibilityInsertionRules.foldSpaces(read.text) != insertion.text -> "text_changed"
            else -> null
        }
        if (failed != null) return end(failed)
        val proved = RearmStep.Rearm(insertion, proving.generation, now, deadline, guardFrom = startedAt)
        if (held.isNotEmpty()) {
            phase = Phase.Resolving(proved, if (proving.final) AfterHeld.REARM else AfterHeld.SETTLE)
            return RearmStep.ResolveHeld
        }
        if (!proving.final) return decide(proved, learnableGeneration, ownersCurrent, now)
        // The final proof after the hold passed with no focus signal since it began: the gate once more, then the re-arm.
        return rearmNow(proved, learnableGeneration, ownersCurrent, now)
    }

    /** The final proof passed and nothing is held: the gate once more, then the re-arm. */
    private fun rearmNow(proved: RearmStep.Rearm, learnableGeneration: Long?, ownersCurrent: Boolean, now: Long): RearmStep {
        gate(proved, learnableGeneration, ownersCurrent, now)?.let { return it }
        phase = Phase.Ended
        return proved
    }

    /**
     * On main, after every held event resolved to a sibling ([RearmStep.Activate]): the same activation gate as a proof
     * with nothing held, judged on fresh owners, session and time, then the step the proof had reached: a first proof
     * settles, an ended hold runs the final proof, and a passed final proof re-arms. Sibling events never restart a hold.
     */
    fun activate(learnableGeneration: Long?, ownersCurrent: Boolean, now: Long): RearmStep {
        val resolving = phase as? Phase.Resolving ?: return RearmStep.Wait
        if (held.isNotEmpty() || resolvingHeld != null) return RearmStep.Wait
        return when (resolving.then) {
            AfterHeld.SETTLE -> decide(resolving.proved, learnableGeneration, ownersCurrent, now)
            AfterHeld.FINAL_PROOF -> finalProof(resolving.proved, learnableGeneration, ownersCurrent, now)
            AfterHeld.REARM -> rearmNow(resolving.proved, learnableGeneration, ownersCurrent, now)
        }
    }

    /** The gate passed once: hold activation for the settle period ([RearmStep.Settle]). */
    private fun decide(proved: RearmStep.Rearm, learnableGeneration: Long?, ownersCurrent: Boolean, now: Long): RearmStep {
        gate(proved, learnableGeneration, ownersCurrent, now)?.let { return it }
        phase = Phase.Settling(proved)
        return RearmStep.Settle
    }

    /**
     * On main, when the settle hold ends: text events held during it are resolved first (then the gate and the final proof
     * with no second hold); otherwise the gate is judged once more on fresh owners, session and time. A quiet hold is never proof on
     * its own (Android may replace a pending window focus event with a later window change of another kind), so a
     * passed gate launches one FINAL proof ([RearmStep.Prove]); only its passing answer, with no ambiguous or departing
     * focus signal since its read began, re-arms ([answered]).
     */
    fun settled(learnableGeneration: Long?, ownersCurrent: Boolean, now: Long): RearmStep {
        val settling = phase as? Phase.Settling ?: return RearmStep.Wait
        if (held.isNotEmpty()) {
            phase = Phase.Resolving(settling.proved, AfterHeld.FINAL_PROOF)
            return RearmStep.ResolveHeld
        }
        return finalProof(settling.proved, learnableGeneration, ownersCurrent, now)
    }

    /** The hold ended: the gate once more, then the one FINAL proof. */
    private fun finalProof(proved: RearmStep.Rearm, learnableGeneration: Long?, ownersCurrent: Boolean, now: Long): RearmStep {
        gate(proved, learnableGeneration, ownersCurrent, now)?.let { return it }
        val token = ++tokens
        phase = Phase.Proving(proved.generation, token, final = true)
        return RearmStep.Prove(proved.generation, token)
    }

    /** The one activation gate: deadline, focus revision, session and owners. Null when it passes. */
    private fun gate(proved: RearmStep.Rearm, learnableGeneration: Long?, ownersCurrent: Boolean, now: Long): RearmStep? {
        val failed = when {
            now >= deadline -> "deadline_passed"
            focusStale -> return reprove(proved.generation)
            learnableGeneration == null -> "input_not_learnable"
            learnableGeneration != proved.generation -> "input_generation_changed"
            !ownersCurrent -> "owners_not_current"
            else -> null
        }
        return failed?.let(::end)
    }

    /** Reads focus and text once more for the same start, at most [MAX_REPROOFS] times per wait. */
    private fun reprove(generation: Long): RearmStep {
        if (reproofs >= MAX_REPROOFS) return end("focus_unsettled_after_reproofs")
        reproofs += 1
        // Every unresolved held event is kept: the fresh proof must pass and then resolve them all before activation.
        focusStale = false
        val token = ++tokens
        phase = Phase.Proving(generation, token)
        return RearmStep.Prove(generation, token)
    }

    companion object {
        /** Text events a proof may hold for source resolution; one more ends the wait. */
        const val MAX_HELD_TEXT_EVENTS = 8

        /** Fresh proofs a wait may run after an ambiguous window focus change; one more unsettled ends it. */
        const val MAX_REPROOFS = 2

        /** How long a passed gate holds activation for a late window focus event (uptime ms). */
        const val SETTLE_MS = 150L
    }
}

/** #574: what a focus event means for a waiting watch ([EditWatchRearm.onFocusSignal]). */
internal enum class FocusSignal { NONE, DEPARTURE, AMBIGUOUS }

/**
 * #574: a view focus on another node is a departure; a view focus on the target is nothing. Every window focus change
 * is ambiguous, the target's own window included: Android sends one for the window losing focus as well as for the one
 * gaining it, and with a nonzero notification timeout it coalesces them by type, so the target's own focus-loss event
 * may be the only one delivered. It cannot decide alone; only a fresh proof does.
 */
internal fun focusSignal(move: FocusMove, onTarget: Boolean): FocusSignal = when (move) {
    FocusMove.NONE -> FocusSignal.NONE
    FocusMove.REMEMBERED_VIEW -> if (onTarget) FocusSignal.NONE else FocusSignal.DEPARTURE
    FocusMove.OTHER_VIEW -> FocusSignal.DEPARTURE
    FocusMove.WINDOW -> FocusSignal.AMBIGUOUS
}

/**
 * #574: whether the proof's read may go on: the wait is still [current], consent is on, and [now] is before the watch's
 * [deadline] (both uptime, the watch's own clock), so a read whose blocking call returns after the deadline reads no text.
 */
internal fun rearmReadAuthorized(current: Boolean, consent: Boolean, now: Long, deadline: Long): Boolean =
    current && consent && now < deadline

/**
 * #574: the proof's off-main read, ordered so that a revoked wait reads no text. [authorized] (consent on, the wait
 * still current) is checked before and after each blocking call ([refresh], [windowFocused]) and again immediately
 * before [text] is touched; a revoked read returns null, or, when revoked between [build] starting and the text read,
 * hands [build] a text that is null. Android-free so the order is driven from the JVM.
 */
internal fun authorizedRearmRead(
    authorized: () -> Boolean,
    refresh: () -> Boolean,
    windowFocused: () -> Boolean,
    text: () -> String?,
    build: (windowFocused: Boolean, text: () -> String?) -> RearmFocusRead?,
): RearmFocusRead? {
    if (!authorized() || !refresh() || !authorized()) return null
    val focused = windowFocused()
    if (!authorized()) return null
    return build(focused) { if (authorized()) text() else null }
}
