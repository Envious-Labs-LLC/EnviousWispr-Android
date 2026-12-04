package com.envi.wispr.paste

import android.os.Handler
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.envi.wispr.debug.DebugLogger
import com.envi.wispr.dictionary.DictionaryConsent
import com.envi.wispr.dictionary.FinishedEditCandidate
import com.envi.wispr.dictionary.ObservedInsertion
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

/** Owned by a single verified insertion. Only this field may provide before/after edit evidence. */
internal class DictionaryEditTarget(
    val node: AccessibilityNodeInfo,
    /** #574: the editor's identity taken at the pin, immutable; the proof and every source check are held to it. */
    val identity: EditorIdentity,
    val isCurrent: () -> Boolean,
    val acceptsSource: (AccessibilityNodeInfo, () -> Boolean) -> Boolean,
    val eventHost: AccessibilityNodeInfo? = null,
    val verifyForSave: ((() -> Boolean) -> Boolean)? = null,
    val matchesBodyText: (String) -> Boolean = { true },
)

/** Main-thread ownership of one post-insertion observation. Source resolution alone runs off main. */
internal class DictionaryEditWatch(
    private val main: Handler,
    private val sourceScope: CoroutineScope,
    private val setListening: (Boolean) -> Unit,
    /**
     * The finished fix, a one-time [confirm] that it still stands in the editor, [stillWanted] checked right before the
     * save, and #574 [refusal]: why the take may no longer be saved (its continuity veto, or the fix withdrawn), checked
     * once more inside the vocabulary write, immediately before the pair is inserted.
     */
    private val onFinished: (FinishedEditCandidate, confirm: suspend () -> Boolean, stillWanted: suspend () -> Boolean,
        refusal: () -> String?) -> Job,
    /** #574, on main: copies the target and returns the blocking read of the focused editor, run off main. */
    private val focusProbe: (AccessibilityNodeInfo, EditorIdentity, authorized: () -> Boolean) -> () -> RearmFocusRead?,
    /** #574, on main: the pipe's live, learnable session for a package ([EditorInputSession.learnableGeneration]). */
    private val learnableGeneration: (String) -> Long?,
    /** #574, on main: the take still owns learning and no newer insertion is pending. */
    private val takeCurrent: (String) -> Boolean,
) {
    private class Observation(
        val insertion: ObservedInsertion,
        val target: DictionaryEditTarget,
        val inputGeneration: Long,
        val takeId: String,
        val armedAt: Long,
        @Volatile var deadline: Long,
        /** #574: the take's continuity record; every decision on this chain consults it ([ContinuityRecord.veto]). */
        val continuity: ContinuityRecord,
        /** #574: this chain began after an input restart; a further session change ends it. */
        val rearmed: Boolean = false,
    ) {
        @Volatile var text: String = insertion.text
        /** #574: a change from the dictated field was accepted, even one later undone; such a watch never waits. */
        var sawFieldEdit = false
        /**
         * #574: text events not yet traced to their source, resolved one at a time in delivery order, off main; none is
         * read until its source is proven the dictated field ([resolveNextText]). [readInFlight]: one is being resolved.
         */
        val queued = ArrayDeque<AccessibilityEvent>()
        var readInFlight = false
        var candidate: FinishedEditCandidate? = null
        var editTime = armedAt
        var hadOverlappingComposition = false
        var firstCaretOutside: Int? = null
        val earlyRejections = HashSet<String>()
        var lastSelectionCheck = "none"
        var deciding = false
        // #589: the fix was confirmed in the editor before judging. From here only a text event that undoes it (the field
        // still has text but no longer the replacement) withdraws it; Send emptying the field, leaving the editor, or the
        // watch ending otherwise does not, since the judge can take seconds on a cold model.
        var confirmed = false
        @Volatile var reverted = false
        // A clear of the original editor seen after confirmation (a Send): final, whatever is typed next.
        @Volatile var sent = false
        // Text events from the handoff on still being resolved: the save waits for this answer (false: withdrawn).
        @Volatile var confirmedCheck: kotlinx.coroutines.CompletableDeferred<Boolean>? = null
        // The confirmed replacement's span in [text], moved as text changes before it.
        var fixStart = 0
        var fixEnd = 0
        var job: Job? = null
    }

    /** #574: a watch waiting for its field's next input session; never set together with [watch]. */
    private class Awaiting(
        val rearm: EditWatchRearm<AccessibilityEvent>,
        val target: DictionaryEditTarget,
        val takeId: String,
        val continuity: ContinuityRecord,
    ) {
        var proofTimeout: Runnable? = null
        /** A text event's source is being resolved off main; a proof asked meanwhile waits for it ([deferredProof]). */
        var sourceCheck = false
        var deferredProof: Int? = null
        /** The settle hold's pending end ([RearmStep.Settle]), removed when the wait ends. */
        var settle: Runnable? = null
    }

    @Volatile private var watch: Observation? = null
    @Volatile private var awaiting: Awaiting? = null
    private val expire = Runnable { cancel(expiryReason()) }

    /** The resolution of [current]'s text events may go on: it is the watch, or a confirmed fix from it is still pending. */
    private fun resolvable(current: Observation): Boolean = watch === current || current.confirmed && current.job?.isActive == true

    fun arm(insertion: ObservedInsertion, target: DictionaryEditTarget, inputGeneration: Long, takeId: String, continuity: ContinuityRecord) {
        cancel("replaced_by_new_insertion")
        if (sourceSlot.get()) { continuity.close(); DebugLogger.log(TAG, "Not watching: check=source_slot_busy", takeId); return }
        val now = SystemClock.uptimeMillis()
        // Every text the watch holds or compares is folded the same way as the insertion judge (Gmail's no-break space,
        // #589: the first edit read back U+00A0 where the observation had a space, and the watch gave up).
        val observation = Observation(
            ObservedInsertion(AccessibilityInsertionRules.foldSpaces(insertion.text), insertion.start, insertion.end),
            target, inputGeneration, takeId, now, now + WATCH_MS, continuity,
        )
        watch = observation
        main.postAtTime(expire, now + WATCH_MS)
        setListening(true)
        note(observation, "Watching edits fieldChars=${insertion.text.length} insertedChars=${insertion.end - insertion.start}")
    }

    /**
     * #574: a verified PASTE, or a COMMIT whose session moved before verification, watches nothing yet. It waits for the
     * field's next input session after [sinceGeneration] (the pipe at the write), which must prove the same field with
     * the same text ([EditWatchRearm]). [prior] is a start the pipe already saw between the write and verification: it
     * is judged now, exactly as if it had come after. [continuity] is the take's record: a focus event from its write on,
     * delivered after this call, is judged as one delivered before verification would be.
     */
    fun awaitInput(
        insertion: ObservedInsertion,
        target: DictionaryEditTarget,
        entry: RearmEntry,
        sinceGeneration: Long,
        prior: RearmStart?,
        takeId: String,
        continuity: ContinuityRecord,
    ) {
        cancel("replaced_by_new_insertion")
        fun skip(check: String) { continuity.close(); DebugLogger.log(TAG, "Not watching: check=$check", takeId) }
        // A delegated Notes body stays tied to its original session: it is never watched across sessions (unchanged).
        if (target.eventHost != null) return skip("delegated_editor_wait")
        if (sourceSlot.get()) return skip("source_slot_busy")
        val packageName = target.node.packageName?.toString() ?: return skip("no_package_name")
        val now = SystemClock.uptimeMillis()
        val folded = ObservedInsertion(AccessibilityInsertionRules.foldSpaces(insertion.text), insertion.start, insertion.end)
        val rearm = EditWatchRearm<AccessibilityEvent>(entry, folded, target.node.windowId, packageName, sinceGeneration, now, now + WATCH_MS,
            focusSince = continuity.writeAt)
        val waiting = Awaiting(rearm, target, takeId, continuity)
        awaiting = waiting
        main.postAtTime(expire, now + WATCH_MS)
        setListening(true)
        DebugLogger.log(TAG, "Awaiting input entry=$entry startSeen=${prior != null} fieldChars=${insertion.text.length} insertedChars=${insertion.end - insertion.start}", takeId)
        // Judged only while that start's session is still the live, learnable one: a finish seen since cancels unprobed.
        if (prior != null) step(waiting, rearm.onReplayedStart(prior, learnableGeneration(packageName), now))
    }

    /**
     * Ends the watch. [check] names the code condition that ended it (with counts only, never field text): it states the
     * predicate that failed, not a guessed user action, so a tester reads exactly what the code observed.
     */
    fun cancel(check: String) {
        awaiting?.let { waiting ->
            awaiting = null
            waiting.proofTimeout?.let(main::removeCallbacks)
            waiting.settle?.let(main::removeCallbacks)
            DebugLogger.log(TAG, "Stopped awaiting input: check=$check entry=${waiting.rearm.entry}", waiting.takeId)
            waiting.continuity.close()
            main.removeCallbacks(expire)
            setListening(false)
            return
        }
        val current = watch ?: return
        watch = null
        note(current, if (current.confirmed) "Stopped watching confirmed fix: check=$check" else "Stopped watching: check=$check")
        if (!current.confirmed) current.job?.cancel()
        // The record outlives the watch while a confirmed fix may still be saved, so late events still reach the save.
        val pendingSave = current.confirmed && current.job?.isActive == true
        if (pendingSave) current.job?.invokeOnCompletion { current.continuity.close() } else current.continuity.close()
        main.removeCallbacks(expire)
        setListening(false)
    }

    /**
     * #574, on main: ends the watch because the take's continuity broke ([ContinuityRecord.veto]). Unlike [cancel], a
     * fix already confirmed from it is withdrawn too: its job is cancelled, and the save check refuses it anyway since it
     * consults the same record ([keepsConfirmedFix]). An ordinary end (a Send, a later departure) keeps a confirmed fix.
     */
    private fun invalidate(check: String) {
        watch?.job?.cancel()
        cancel(check)
    }

    /**
     * #574, on main: the pipe finished input; [generation] is the pipe's generation after the finish. A pristine ordinary
     * COMMIT watch (no edit seen, none being read, no decision) waits for the next start instead of ending; any other
     * watch ends as before.
     */
    fun inputFinished(generation: Long) {
        awaiting?.let { step(it, it.rearm.onFinish()); return }
        val current = watch ?: return
        waitForInput(current, RearmEntry.COMMIT_FINISHED, generation)
    }

    /**
     * #574, on main: the pipe started input at [generation] for [packageName]; [optedOut]: the editor asks for no
     * personalized learning. A waiting watch judges it; a pristine COMMIT watch restarted without a finish waits and
     * judges this same start.
     */
    fun inputStarted(generation: Long, packageName: String?, optedOut: Boolean) {
        val waiting = awaiting ?: watch?.let { waitForInput(it, RearmEntry.COMMIT_RESTARTED, generation) } ?: return
        step(waiting, waiting.rearm.onStart(generation, packageName, optedOut, SystemClock.uptimeMillis()))
    }

    /**
     * Moves [current] into the wait, keeping its deadline and expiry, or ends it with input_session_changed and returns
     * null. [generation] is the pipe's generation after the finish or start that ended the watched session, which must be
     * the very next one.
     */
    private fun waitForInput(current: Observation, entry: RearmEntry, generation: Long): Awaiting? {
        val packageName = current.target.node.packageName?.toString()
        val pristine = isPristineForWait(
            sawFieldEdit = current.sawFieldEdit, candidate = current.candidate != null,
            sourceReadInFlight = current.readInFlight || current.queued.isNotEmpty(),
            deciding = current.deciding, textUnchanged = current.text == current.insertion.text,
            delegated = current.target.eventHost != null, rearmed = current.rearmed,
            nextGeneration = generation == current.inputGeneration + 1, departed = current.continuity.veto() != null,
        )
        if (!pristine || packageName == null) {
            cancel("input_session_changed")
            return null
        }
        // A restart's own start is the one the wait judges, so the wait begins just before it.
        val since = when (entry) {
            RearmEntry.COMMIT_RESTARTED -> generation - 1
            RearmEntry.COMMIT_FINISHED, RearmEntry.PASTE_VERIFIED, RearmEntry.COMMIT_MOVED_BEFORE_VERIFY -> generation
        }
        val rearm = EditWatchRearm<AccessibilityEvent>(entry, current.insertion, current.target.node.windowId, packageName,
            since, current.armedAt, current.deadline, focusSince = current.continuity.writeAt)
        val waiting = Awaiting(rearm, current.target, current.takeId, current.continuity)
        // The expiry stays posted and listening stays on: the wait is the same watch, under the same deadline.
        watch = null
        awaiting = waiting
        note(current, "Awaiting input entry=$entry")
        return waiting
    }

    /**
     * #574, on main: the tracker remembered an editor from a focus event at [eventTime]; [isTarget] says whether a node
     * is the saved target.
     */
    fun editorRemembered(isTarget: (AccessibilityNodeInfo, EditorIdentity) -> Boolean, eventTime: Long) {
        val waiting = awaiting ?: return
        step(waiting, waiting.rearm.onEditorFocused(runCatching { isTarget(waiting.target.node, waiting.target.identity) }.getOrDefault(false), eventTime))
    }

    /**
     * #574, on main: window focus or view focus moved, judged only while a watch waits, from the event's metadata with no
     * IPC ([focusSignal]): another view taking focus ends a running proof; any window focus change (the target's own included) makes it stale, so
     * activation re-proves. [isTarget] says whether a remembered view focus is the saved target itself; [eventTime]
     * lets an event queued before the watch began be ignored.
     */
    fun focusChanged(move: FocusMove, eventTime: Long, isTarget: (AccessibilityNodeInfo, EditorIdentity) -> Boolean) {
        val waiting = awaiting ?: run {
            // An active watch records a departure, so it never waits for a later session (the chain from the write is
            // kept by the tracker until verification, then here, then by the wait).
            val current = watch ?: return
            val onTarget = move == FocusMove.REMEMBERED_VIEW && runCatching { isTarget(current.target.node, current.target.identity) }.getOrDefault(false)
            // The tracker has already appended this event to the take's record: a break it makes ends the watch now
            // (a departure before confirmation, or anything inside a re-arm's guard); the save would refuse it anyway.
            if (focusSignal(move, onTarget) != FocusSignal.NONE) current.continuity.veto()?.let { invalidate(it) }
            return
        }
        val onTarget = move == FocusMove.REMEMBERED_VIEW && runCatching { isTarget(waiting.target.node, waiting.target.identity) }.getOrDefault(false)
        step(waiting, waiting.rearm.onFocusSignal(focusSignal(move, onTarget), eventTime))
    }

    /** #574, on main: a window was removed. */
    fun windowRemoved(windowId: Int) {
        val waiting = awaiting ?: return
        step(waiting, waiting.rearm.onWindowRemoved(windowId))
    }

    private fun step(waiting: Awaiting, next: RearmStep) {
        if (awaiting !== waiting) return
        when (next) {
            RearmStep.Wait -> Unit
            // Only [onTextChanged] holds an event to resolve; any other path asking for a source has none to trust.
            RearmStep.CheckSource -> cancel("text_event_source_unavailable")
            // Likewise only [onTextChanged] holds an event; nothing else is ever held.
            RearmStep.Hold -> Unit
            RearmStep.ResolveHeld -> resolveNextHeld(waiting)
            RearmStep.Activate -> activate(waiting)
            RearmStep.Settle -> {
                val settle = Runnable { settled(waiting) }
                waiting.settle = settle
                main.postDelayed(settle, EditWatchRearm.SETTLE_MS)
            }
            is RearmStep.Cancel -> cancel(next.check)
            // A re-proof keeps every unresolved held event; [EditWatchRearm.takeHeld] yields none until a proof passes.
            is RearmStep.Prove -> prove(waiting, next.token)
            is RearmStep.Rearm -> rearm(waiting, next)
        }
    }

    /**
     * #574: the proof's blocking read, off main on [sourceScope] under [sourceSlot] like every source read here. The
     * answer is applied on main only while [waiting] is still the wait; a read that outlives [REARM_PROOF_MS] ends the
     * wait, and its answer, if it ever comes, is discarded.
     */
    private fun prove(waiting: Awaiting, token: Int) {
        // A text event from before this start is still being traced to its source: prove once that answer is in.
        if (waiting.sourceCheck) { waiting.deferredProof = token; return }
        if (!sourceSlot.compareAndSet(false, true)) { cancel("source_slot_busy"); return }
        // Checked by the probe after each blocking call and before any text is touched (read off main; all are volatile or
        // fixed): the wait still current, consent on, and the watch deadline (uptime, the watch's clock) not passed.
        val deadline = waiting.rearm.deadline
        val authorized = { rearmReadAuthorized(awaiting === waiting, DictionaryConsent.allowed, SystemClock.uptimeMillis(), deadline) }
        val probe = runCatching { focusProbe(waiting.target.node, waiting.target.identity, authorized) }.getOrNull()
        if (probe == null) {
            sourceSlot.set(false)
            cancel("rearm_probe_unavailable")
            return
        }
        waiting.rearm.proofLaunched(token)
        val timeout = Runnable { step(waiting, waiting.rearm.proofTimedOut(token)) }
        waiting.proofTimeout = timeout
        main.postDelayed(timeout, REARM_PROOF_MS)
        // Released once, before the answer is posted, so the held events' source checks can take the slot.
        val slotHeld = AtomicBoolean(true)
        fun release() { if (slotHeld.compareAndSet(true, false)) sourceSlot.set(false) }
        sourceScope.launch {
            val read = try {
                if (awaiting === waiting && DictionaryConsent.allowed) runCatching(probe).getOrNull() else null
            } finally {
                release()
            }
            main.post { proofAnswered(waiting, token, read) }
        }.invokeOnCompletion { release() }
    }

    /** #574: the next held text event's source, off main under [sourceSlot]; [sourceChecked] continues the chain. */
    private fun resolveNextHeld(waiting: Awaiting) {
        if (awaiting !== waiting || waiting.sourceCheck) return
        val next = waiting.rearm.takeHeld() ?: return
        checkSource(waiting, next)
    }

    private fun proofAnswered(waiting: Awaiting, token: Int, read: RearmFocusRead?) {
        if (awaiting !== waiting) return
        waiting.proofTimeout?.let(main::removeCallbacks)
        waiting.proofTimeout = null
        step(waiting, waiting.rearm.answered(token, read, learnableGeneration(waiting.rearm.packageName), ownersCurrent(waiting),
            SystemClock.uptimeMillis()))
    }

    /** #574: the settle hold ended; the gate is judged once more on owners and session read now ([EditWatchRearm.settled]). */
    private fun settled(waiting: Awaiting) {
        waiting.settle = null
        step(waiting, waiting.rearm.settled(learnableGeneration(waiting.rearm.packageName), ownersCurrent(waiting),
            SystemClock.uptimeMillis()))
    }

    /** #574: every held event was a sibling's; the activation gate is judged again on owners and session read now. */
    private fun activate(waiting: Awaiting) {
        step(waiting, waiting.rearm.activate(learnableGeneration(waiting.rearm.packageName), ownersCurrent(waiting),
            SystemClock.uptimeMillis()))
    }

    /** Consent, the take (no newer insertion, nothing pending) and the saved target are all still current. */
    private fun ownersCurrent(waiting: Awaiting): Boolean =
        DictionaryConsent.allowed && takeCurrent(waiting.takeId) && waiting.target.isCurrent()

    /** #574: a fresh chain from the ORIGINAL text and span; only events from [RearmStep.Rearm.cutoff] on can correct it. */
    private fun rearm(waiting: Awaiting, proved: RearmStep.Rearm) {
        // Activation consults the take's record, then arms its guard there, where it outlives this watch.
        waiting.continuity.veto()?.let { cancel(it); return }
        waiting.continuity.armGuard(proved.guardFrom, proved.guardUntil)
        awaiting = null
        // The expiry stays posted at the original deadline and listening stays on.
        val observation = Observation(proved.insertion, waiting.target, proved.generation, waiting.takeId, proved.cutoff, proved.deadline,
            waiting.continuity, rearmed = true)
        watch = observation
        note(observation, "Watching edits after input restart entry=${waiting.rearm.entry} fieldChars=${proved.insertion.text.length}")
    }

    /**
     * #574: resolves a waiting watch's text event to its source off main under [sourceSlot], as the active watch does
     * (the exact-source rule): only the dictated field's own edit ends the wait. The slot is released before the answer
     * is posted, so a proof deferred behind this check can take it. A second event while one is resolved ends the wait.
     */
    private fun checkSource(waiting: Awaiting, snapshot: AccessibilityEvent) {
        if (waiting.sourceCheck || !sourceSlot.compareAndSet(false, true)) { cancel("text_event_during_source_read"); return }
        waiting.sourceCheck = true
        // The identity taken at the pin: a source reusing the target's node id as another editor is a sibling.
        val identity = waiting.target.identity
        // Released once: after the call returns, or at completion when the job never ran its body.
        val held = AtomicBoolean(true)
        fun release() { if (held.compareAndSet(true, false)) sourceSlot.set(false) }
        sourceScope.launch {
            val isTarget = try {
                if (awaiting === waiting) runCatching { snapshot.getSource(0)?.let { it == waiting.target.node && identity.admits(it.editorIdentity()) } }.getOrNull() else null
            } finally {
                release()
            }
            main.post { sourceChecked(waiting, isTarget) }
        }.invokeOnCompletion { release() }
    }

    private fun sourceChecked(waiting: Awaiting, isTarget: Boolean?) {
        if (awaiting !== waiting) return
        waiting.sourceCheck = false
        step(waiting, waiting.rearm.onSourceAnswered(isTarget))
        resolveNextHeld(waiting)
        val deferred = waiting.deferredProof ?: return
        waiting.deferredProof = null
        if (awaiting === waiting) prove(waiting, deferred)
    }

    fun onTextChanged(event: AccessibilityEvent) {
        awaiting?.let { waiting ->
            // Metadata only (time, window, package): no text of a waiting watch's event is read, on main or off it. An
            // event that passes is traced to its source off main, and the dictated field's own edit ends the wait on that
            // match alone, a space-type swap included. From the proof on, a passing event is held as an unread copy and
            // resolved the same way once the proof passes.
            val next = waiting.rearm.onTextEvent(EventMeta(event)) { AccessibilityEvent(event) }
            if (next == RearmStep.CheckSource) checkSource(waiting, AccessibilityEvent(event))
            else if (next == RearmStep.Hold) resolveNextHeld(waiting)
            else step(waiting, next)
            return
        }
        val current = watch ?: return
        val early = when {
            event.eventTime < current.armedAt -> "event_before_arm"
            event.windowId != current.target.node.windowId -> "event_window_mismatch"
            event.packageName?.toString() != current.target.node.packageName?.toString() -> "event_package_mismatch"
            else -> null
        }
        if (early != null) {
            // Ignored as before; logged once per check per watch so a no_candidate expiry can be traced.
            once(current, "Ignored text event: check=$early")
            return
        }
        // #574, every route: no text of an event is read before its source is proven the dictated field, off main (the
        // rule the wait follows). Events are resolved one at a time in delivery order, so a sibling's event neither has
        // its text read nor withdraws anything, and a space-type swap (Gmail) is recognized only on the field's own event.
        if (current.queued.size >= MAX_QUEUED_TEXT_EVENTS) {
            if (current.confirmed) withdrawConfirmed(current, "text_events_overflow") else cancel("text_events_overflow")
            return
        }
        // After a verified Send the fix's span is gone: later text, such as the next message, is not about it.
        if (current.sent) return
        current.queued.addLast(AccessibilityEvent(event))
        // From the handoff on, the save waits for every queued event (one queued before confirmation is judged after it).
        if (current.deciding && current.confirmedCheck == null) current.confirmedCheck = kotlinx.coroutines.CompletableDeferred()
        resolveNextText(current)
    }

    /** The raw texts of an event already proven to come from the dictated field, with its change indices. */
    private class FieldText(val before: String?, val after: String?, val from: Int, val added: Int, val removed: Int)

    /** What one off-main source resolution found; text only for the dictated field's own event. */
    private class Resolved(
        val isTarget: Boolean,
        /** The source was found and is provably another editor: another node, or the same node with another identity. */
        val sibling: Boolean,
        /**
         * The source is the dictated editor by node and pinned identity, focused or not. After confirmation that is the
         * undo guard's test ([judgeAfterHandoff]); before it, focus is still required ([isTarget]).
         */
        val sameEditor: Boolean = false,
        val eventTime: Long,
        val text: FieldText?,
        val missing: String,
        val ignored: String?,
        /** Set when the source is protected or a delegated source cannot be trusted: the watch ends on it. */
        val ends: String? = null,
    )

    /**
     * #574: traces [current]'s next queued text event to its source off main under [sourceSlot], and reads its text only
     * when that source is the dictated field; [accept] continues the chain on main. With nothing left queued, a
     * confirmed fix's pending check ([Observation.confirmedCheck]) is answered.
     */
    private fun resolveNextText(current: Observation) {
        if (current.readInFlight || !resolvable(current)) return
        if (current.sent) { finishAfterSend(current); return }
        val snapshot = current.queued.removeFirstOrNull() ?: run {
            current.confirmedCheck?.let { current.confirmedCheck = null; it.complete(!current.reverted) }
            return
        }
        if (!sourceSlot.compareAndSet(false, true)) {
            // Another read holds the process-wide slot: this event cannot be traced, so nothing after it can be trusted.
            if (current.confirmed) withdrawConfirmed(current, "text_event_during_source_read") else cancel("text_event_during_source_read")
            return
        }
        current.readInFlight = true
        // Released once, before the answer is posted, so the next queued event can take the slot.
        val held = AtomicBoolean(true)
        fun release() { if (held.compareAndSet(true, false)) sourceSlot.set(false) }
        sourceScope.launch {
            val resolved = try {
                resolveText(current, snapshot)
            } catch (_: Exception) {
                Resolved(isTarget = true, sibling = false, eventTime = 0, text = null, missing = "source_read_threw", ignored = null)
            } finally {
                release()
            }
            main.post { accept(current, resolved) }
        }.invokeOnCompletion { release() }
    }

    /** Off main: the source of [snapshot] and, only for the dictated field, its texts. Same predicates and order as before. */
    private fun resolveText(current: Observation, snapshot: AccessibilityEvent): Resolved {
        fun authorized() = resolvable(current) && DictionaryConsent.allowed && SystemClock.uptimeMillis() < current.deadline
        if (!authorized()) {
            return Resolved(isTarget = false, sibling = false, eventTime = snapshot.eventTime, text = null, missing = "not_authorized",
                ignored = "not_authorized_before_read")
        }
        val source = runCatching { snapshot.getSource(0) }.getOrNull()
        // Another known field provides no edit evidence. A lost original source cannot
        // continue a previous candidate chain in a delegated Notes editor.
        val sameNode = source != null && (source == current.target.node || source == current.target.eventHost)
        val eventProtected = snapshot.isPassword ||
            (android.os.Build.VERSION.SDK_INT >= 34 && snapshot.isAccessibilityDataSensitive)
        val protected = sameNode && (eventProtected || checkNotNull(source).isLearningProtected())
        val authorizedAtCheck = sameNode && !protected && authorized()
        val isTarget = authorizedAtCheck && current.target.acceptsSource(checkNotNull(source), ::authorized)
        if (protected || current.target.eventHost != null && (source == null || sameNode && !isTarget)) {
            val why = when {
                protected -> "protected_field"
                source == null -> "delegated_event_source_unavailable"
                !authorizedAtCheck -> "not_authorized"
                else -> "delegated_source_not_accepted"
            }
            return Resolved(isTarget = false, sibling = false, eventTime = snapshot.eventTime, text = null, missing = why, ignored = null, ends = why)
        }
        // Null: the identity could not be read, so the source cannot be verified either way.
        val identityHolds = if (sameNode && !protected) runCatching { current.target.identity.admits(checkNotNull(source).editorIdentity()) }.getOrNull() else null
        val sameEditor = authorizedAtCheck && identityHolds == true
        val text = if ((isTarget || sameEditor) && authorized()) {
            FieldText(snapshot.beforeText?.toString(), snapshot.text.singleOrNull()?.toString(), snapshot.fromIndex, snapshot.addedCount, snapshot.removedCount)
        } else null
        val ignored = when {
            isTarget -> null
            source == null -> "event_source_unavailable"
            !sameNode -> "event_from_other_node"
            !authorizedAtCheck -> "not_authorized"
            else -> "source_not_accepted"
        }
        val sibling = source != null && !isTarget && (!sameNode || identityHolds == false)
        return Resolved(isTarget = isTarget, sibling = sibling, sameEditor = sameEditor, eventTime = snapshot.eventTime, text = text,
            missing = "not_authorized", ignored = ignored)
    }

    /** On main: one resolved event judged, then the next queued one resolved. */
    private fun accept(current: Observation, resolved: Resolved) {
        current.readInFlight = false
        try {
            judge(current, resolved)
        } finally {
            resolveNextText(current)
        }
    }

    /**
     * #589: the original editor's own clear (a Send) was verified: every later text event is discarded unread and the
     * save's pending text check answers true. The continuity record still vetoes on its own ([saveRefusal]).
     */
    private fun finishAfterSend(current: Observation) {
        current.queued.clear()
        current.confirmedCheck?.let { current.confirmedCheck = null; it.complete(true) }
    }

    /**
     * #574: [current] no longer holds a confirmed fix: an event from the field undid it, or one could not be traced. The
     * save is refused ([keepsConfirmedFix]) and its pending check answered false.
     */
    private fun withdrawConfirmed(current: Observation, check: String) {
        // A verified Send already decided the text side; only the continuity record can still refuse it.
        if (current.sent) { finishAfterSend(current); return }
        current.reverted = true
        current.job?.cancel()
        current.queued.clear()
        current.confirmedCheck?.let { current.confirmedCheck = null; it.complete(false) }
        note(current, "Withdrew confirmed fix: check=$check")
        if (watch === current) cancel(check)
    }

    /**
     * #589 undo guard after the handoff, on an event whose source is already resolved: a sibling's is ignored unread; the
     * field's own is judged by [guardFix] on the texts read after that proof; an untraceable one withdraws the fix.
     */
    private fun judgeAfterHandoff(current: Observation, resolved: Resolved) {
        if (resolved.sibling) { resolved.ignored?.let { once(current, "Ignored text event: check=$it") }; return }
        if (!current.confirmed) { if (watch === current) cancel("text_event_in_window_after_handoff"); return }
        // The dictated editor by node and identity is the target here whether or not it holds focus; a source that cannot
        // be verified either way declines the save.
        if (resolved.ends != null || !(resolved.isTarget || resolved.sameEditor)) {
            withdrawConfirmed(current, resolved.ends ?: "text_event_source_unverified_after_confirm")
            return
        }
        val text = resolved.text
        // In memory only: the field's own before and after text, read for whether the fixed span is untouched.
        val eventBefore = text?.before?.let(AccessibilityInsertionRules::foldSpaces)
        val change = text?.let {
            TextChange.fromEvent(eventBefore, it.after?.let(AccessibilityInsertionRules::foldSpaces), it.from, it.added, it.removed)
        }
        when (val check = guardFix(current, eventBefore, change)) {
            null -> once(current, "Kept confirmed fix: check=fix_span_untouched")
            "field_emptied" -> {
                // The clear's source is the original editor, proven above: a Send.
                current.sent = true
                note(current, "Kept confirmed fix: check=clear_from_original_editor")
                finishAfterSend(current)
                if (watch === current) cancel("clear_from_original_editor")
            }
            else -> withdrawConfirmed(current, check)
        }
    }

    private fun judge(current: Observation, resolved: Resolved) {
        if (!resolvable(current)) return
        if (current.deciding) { judgeAfterHandoff(current, resolved); return }
        if (watch !== current) return
        resolved.ends?.let { cancel(it); return }
        if (!current.target.isCurrent()) { cancel("target_not_current"); return }
        // A non-target event is still ignored, unread; its check is logged here, in the one completion callback, so an
        // expiry with no candidate can be traced to it without a second post.
        if (!resolved.isTarget) { resolved.ignored?.let { once(current, "Ignored text event: check=$it") }; return }
        val text = resolved.text
        val eventTime = resolved.eventTime
        // The field's own whole-field event whose folded text did not change (Gmail swapping a space for a no-break
        // space) changes nothing the watch holds (Codex review m2), recognized only after its source is proven.
        if (text != null && isFoldedNoOp(text.before, text.after, text.from, text.added, text.removed)) {
            once(current, "Ignored text event: check=space_type_only")
            return
        }
        var missing = resolved.missing
        val read = when {
            text == null -> null
            text.before == null -> { missing = "before_text_null"; null }
            text.after == null -> { missing = "after_text_not_single"; null }
            !current.target.matchesBodyText(text.after) -> { missing = "body_text_mismatch"; null }
            else -> sourceReadTexts(text.before, text.after, text.from, text.added, text.removed)
        }
        val why = when {
            SystemClock.uptimeMillis() >= current.deadline -> expiryReason()
            read == null -> missing
            read.first != current.text -> "before_text_mismatch beforeChars=${read.first.length} knownChars=${current.text.length}"
            read.second.length > FinishedEditCandidate.MAX_FIELD_CHARS -> "field_over_limit"
            else -> null
        }
        if (why != null || read == null) {
            cancel(why ?: missing)
            return
        }
        if (read.second != current.text) current.sawFieldEdit = true
        current.text = read.second
        var rejected = "unknown"
        current.candidate = FinishedEditCandidate.from(current.insertion, current.text) { rejected = it }
        current.candidate.let { note(current, if (it == null) "Edit seen: candidate=none check=$rejected" else "Edit seen: candidate originalChars=${it.original.length} replacementChars=${it.replacement.length}") }
        current.editTime = eventTime
        current.hadOverlappingComposition = false
        current.firstCaretOutside = null
        current.lastSelectionCheck = "none"
    }

    fun onSelection(generation: Long, oldStart: Int, oldEnd: Int, start: Int, end: Int, composingStart: Int, composingEnd: Int) {
        val current = watch ?: return
        val why = when {
            generation != current.inputGeneration -> "input_generation_changed"
            !current.target.isCurrent() -> "target_not_current"
            SystemClock.uptimeMillis() >= current.deadline -> expiryReason()
            else -> null
        }
        if (why != null) {
            cancel(why)
            return
        }
        // Every branch below returns exactly as before; the in-flight check is logged first so an update dropped while
        // the first edit is still being read is visible too.
        if ((current.readInFlight || current.queued.isNotEmpty()) && !current.deciding) { once(current, "Ignored selection: check=source_read_in_flight"); return }
        val candidate = current.candidate ?: return
        if (current.deciding) return
        if (SystemClock.uptimeMillis() <= current.editTime) { once(current, "Ignored selection: check=not_after_edit_time"); return }
        if (candidate.overlaps(composingStart, composingEnd)) {
            current.hadOverlappingComposition = true
            current.firstCaretOutside = null
            current.lastSelectionCheck = "composition_overlaps_fix"
            return
        }
        val validSelection = start in 0..current.text.length && end in start..current.text.length
        if (!validSelection) { once(current, "Ignored selection: check=selection_out_of_bounds"); return }
        val composingBoundsKnown = (composingStart == -1 && composingEnd == -1) ||
            (composingStart in 0..current.text.length && composingEnd in composingStart..current.text.length)
        if (!composingBoundsKnown) { once(current, "Ignored selection: check=composing_bounds_unknown"); return }
        val caretOutside = composingStart == -1 && start == end && start !in candidate.start..candidate.end
        val corroborated = caretOutside && oldStart == oldEnd &&
            current.firstCaretOutside == oldStart && start != oldStart
        if (!current.hadOverlappingComposition && !corroborated) {
            // Which completion condition this update failed, kept for the expiry line (state only, no text).
            // The same predicate decides both the saved position and the label, so they cannot disagree.
            val recordsMove = caretOutside && oldStart == oldEnd && oldStart in candidate.start..candidate.end
            current.lastSelectionCheck = when {
                recordsMove -> "outside_move_recorded_awaiting_confirmation"
                composingStart != -1 -> "composing_active"
                start != end -> "selection_is_range"
                start in candidate.start..candidate.end -> "caret_inside_fix"
                oldStart != oldEnd -> "previous_selection_was_range"
                current.firstCaretOutside == null -> "outside_move_not_from_inside_fix"
                current.firstCaretOutside != oldStart -> "move_not_from_recorded_position"
                else -> "caret_did_not_move"
            }
            current.firstCaretOutside = start.takeIf { recordsMove }
            return
        }
        current.deciding = true
        current.job = onFinished(candidate, {
            fun eligible() = watch === current && DictionaryConsent.allowed &&
                current.target.isCurrent() && SystemClock.uptimeMillis() < current.deadline && current.continuity.veto() == null
            val verify = current.target.verifyForSave
            // Same checks in the same order; each refusal names the one that failed.
            val refused = when {
                !eligible() -> "watch_ineligible_before_verify"
                verify != null && !withContext(Dispatchers.IO) {
                    runCatching { verify { watch === current && DictionaryConsent.allowed && SystemClock.uptimeMillis() < current.deadline } }.getOrDefault(false)
                } -> "editor_verification_failed"
                !eligible() -> "watch_ineligible_after_verify"
                // Confirmation is stamped on the take's record, atomically with its veto: breaks after it no longer veto.
                !current.continuity.confirmIfUnbroken(SystemClock.uptimeMillis()) -> "continuity_broken_at_confirm"
                else -> null
            }
            if (refused != null) {
                note(current, "Claim refused: check=$refused")
                false
            } else {
                current.confirmed = true
                current.fixStart = candidate.start
                current.fixEnd = candidate.end
                note(current, "Confirmed fix in editor")
                // The undo guard stays up while the judge may still run; the watch's other checks no longer withdraw it.
                val hold = SystemClock.uptimeMillis() + CONFIRMED_HOLD_MS
                if (hold > current.deadline) {
                    current.deadline = hold
                    main.removeCallbacks(expire)
                    main.postAtTime(expire, hold)
                }
                true
            }
        }, {
            // A clear seen after confirmation is decided by its source (bounded; unknown withdraws), checked again on main
            // after the editor read, since a clear can arrive during it.
            suspend fun clearOk(): Boolean =
                current.confirmedCheck?.let { kotlinx.coroutines.withTimeoutOrNull(SEND_CHECK_WAIT_MS) { it.await() } ?: false } ?: true
            fun vetoed() = current.continuity.veto() != null
            if (!keepsConfirmedFix(clearOk(), current.reverted, vetoed(), editorAgrees = true, sent = false)) return@onFinished false
            val editorAgrees = withContext(Dispatchers.IO) { runCatching { editorStillAgrees(current) }.getOrDefault(false) }
            // A clear verified as the original editor's (a Send) outranks the snapshot, which may already show the next draft.
            keepsConfirmedFix(clearOk(), current.reverted, vetoed(), editorAgrees, current.sent)
        }, { saveRefusal(current) })
    }

    /** #574: why [current]'s confirmed fix may no longer be saved, read inside the vocabulary write; null to save. */
    private fun saveRefusal(current: Observation): String? =
        current.continuity.veto() ?: "fix_withdrawn".takeIf { current.reverted }

    /**
     * #589 undo guard after confirmation: null keeps the fix and moves its span; "field_emptied" keeps it (Send); any
     * other answer withdraws it. Text that cannot be chained to the field as confirmed is unknown, so it withdraws too.
     */
    private fun guardFix(current: Observation, before: String?, change: TextChange?): String? {
        // After a Send (the original editor's own clear) the fix's span is gone: later text, such as the next message,
        // is not about the fix.
        if (current.sent) return null
        if (before != current.text) return "text_chain_broken_after_confirm"
        if (change == null) return "fix_unknown_after_confirm"
        // Texts are folded on read, so an event that only swapped a space for a no-break space (Gmail) leaves the field
        // as confirmed: it neither edits nor undoes the fix (Codex review m1).
        if (change.after == before) return null
        if (change.emptied) { current.text = ""; return "field_emptied" }
        if (change.touches(current.fixStart, current.fixEnd)) return "fix_edited_after_confirm"
        if (change.end <= current.fixStart) {
            current.fixStart += change.delta
            current.fixEnd += change.delta
        }
        current.text = change.after
        return null
    }

    /**
     * #589 last check before the save, off main: unless a Send from the original editor was already seen, when that
     * editor is still on screen it must show exactly the text the guard last accepted, or be empty or showing its hint.
     * Any other text means an edit the delayed events have not delivered yet, so the fix is withdrawn.
     */
    private fun editorStillAgrees(current: Observation): Boolean {
        if (current.sent || !current.target.isCurrent()) return true
        val node = current.target.node
        if (!node.refresh()) return true
        val text = AccessibilityInsertionRules.foldSpaces(node.text?.toString().orEmpty())
        return text == current.text || text.isEmpty() || node.isShowingHintText
    }

    /** The watch's state at expiry, by the flags the code holds (see onSelection for what finishes a candidate). */
    private fun expiryReason(): String {
        awaiting?.let { return "deadline_passed state=awaiting_input phase=${it.rearm.state}" }
        val current = watch ?: return "deadline_passed"
        val state = when {
            current.deciding && current.job?.isActive == true -> "handed_off_job_active"
            current.deciding -> "handed_off_job_done"
            current.candidate == null -> "no_candidate"
            current.hadOverlappingComposition -> "candidate_not_finished overlappingComposition=true lastSelection=${current.lastSelectionCheck}"
            else -> "candidate_not_finished firstCaretOutside=${current.firstCaretOutside != null} lastSelection=${current.lastSelectionCheck}"
        }
        return "deadline_passed state=$state readPending=${current.readInFlight || current.queued.isNotEmpty()}"
    }

    private fun note(current: Observation, message: String) = DebugLogger.log(TAG, message, current.takeId)

    /** A dropped event's check, logged at most once per watch so a busy field cannot flood the log. */
    private fun once(current: Observation, message: String) {
        if (current.earlyRejections.add(message)) note(current, message)
    }

    private companion object {
        const val TAG = "DictionaryEdit"
        const val WATCH_MS = 20_000L
        /** #574: how long the re-arm proof's off-main read may take before the wait ends. */
        const val REARM_PROOF_MS = 2_000L
        // The judge's whole budget plus margin for the language check and the save.
        const val SEND_CHECK_WAIT_MS = 1_000L
        /** #574: text events a watch may hold unresolved; one more ends it (a confirmed fix is withdrawn). */
        const val MAX_QUEUED_TEXT_EVENTS = 8
        const val CONFIRMED_HOLD_MS = com.envi.wispr.dictionary.DICTIONARY_EDIT_BUDGET_MS + 2_000L
        val sourceSlot = AtomicBoolean(false)
    }
}

/** #574: a text event's metadata, read from the event itself; it exposes nothing of the event's text. */
private class EventMeta(event: AccessibilityEvent) : TextEventMeta {
    override val eventTime: Long = event.eventTime
    override val windowId: Int = event.windowId
    override val packageName: String? = event.packageName?.toString()
}

/**
 * #574: whether an event the tracker remembered an editor from is a CONFIRMED focus move onto it. Only a focus event
 * is: a click can name an editable that never takes input focus, so it says nothing about where input went. A start
 * for another field is caught by the proof itself.
 */
/**
 * Whether a confirmed fix is still saved, checked right before the save: every pending clear resolved as ours
 * ([clearOk]), not undone ([reverted]), its re-arm evidence still standing ([invalidated], #574), and the editor still
 * showing it or a Send seen ([sent]).
 */
internal fun keepsConfirmedFix(clearOk: Boolean, reverted: Boolean, invalidated: Boolean, editorAgrees: Boolean, sent: Boolean): Boolean =
    clearOk && !reverted && !invalidated && (editorAgrees || sent)

internal fun isConfirmedEditorFocus(eventType: Int, remembered: Boolean): Boolean =
    remembered && eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED

internal fun AccessibilityNodeInfo.isLearningProtected(): Boolean =
    PasswordFieldRule.isPasswordField(this) || (android.os.Build.VERSION.SDK_INT >= 34 && isAccessibilityDataSensitive)

/**
 * One edit as the text-changed event reports it: [start, end) of the old text became [start, end + delta) of [after].
 * Built only when the event's own range agrees with its before and after text (so a repeated word cannot be mistaken for
 * the one edited), or when the event says every character was removed ([emptied]; the after text may then be a hint).
 */
internal class TextChange private constructor(val start: Int, val end: Int, val delta: Int, val after: String, val emptied: Boolean) {
    /**
     * True when the change edits the span [spanStart, spanEnd): it overlaps it, or adds word characters right against it
     * (typing onto the word changes the word; a space or punctuation beside it does not), or joins it to a word.
     */
    fun touches(spanStart: Int, spanEnd: Int): Boolean {
        if (start < spanEnd && end > spanStart) return true
        val inserted = after.substring(start, end + delta)
        val atEnd = start == spanEnd && inserted.firstOrNull()?.let(::wordPart) == true
        val atStart = end == spanStart && inserted.lastOrNull()?.let(::wordPart) == true
        // A deletion beside the span that leaves a word character against it joins two words.
        val joins = inserted.isEmpty() && start < end && (end == spanStart && start > 0 && wordPart(after[start - 1]) ||
            start == spanEnd && start < after.length && wordPart(after[start]))
        return atEnd || atStart || joins
    }

    companion object {
        fun fromEvent(before: String?, after: String?, from: Int, added: Int, removed: Int): TextChange? {
            if (before == null || from < 0 || added < 0 || removed < 0 || from + removed > before.length) return null
            if (from == 0 && added == 0 && removed == before.length && before.isNotEmpty()) return TextChange(0, before.length, -before.length, "", true)
            if (after == null || from + added > after.length) return null
            val rebuilt = before.substring(0, from) + after.substring(from, from + added) + before.substring(from + removed)
            if (rebuilt != after) return null
            return TextChange(from, from + removed, added - removed, after, after.isEmpty())
        }

        private fun wordPart(char: Char): Boolean = FinishedEditCandidate.wordPart(char)
    }
}

/**
 * The source read's folded before and after texts. A full clear reads as empty after-text whatever the editor reports
 * (a hint equal to the old text must not recreate the correction it cleared, Codex review m13).
 */
internal fun sourceReadTexts(before: String, after: String, from: Int, added: Int, removed: Int): Pair<String, String> {
    val foldedBefore = AccessibilityInsertionRules.foldSpaces(before)
    val foldedAfter = AccessibilityInsertionRules.foldSpaces(after)
    val cleared = TextChange.fromEvent(foldedBefore, foldedAfter, from, added, removed)?.emptied == true
    return foldedBefore to if (cleared) "" else foldedAfter
}

/**
 * True when an event is a whole, consistent change ([TextChange.fromEvent]) that is not a full clear and leaves the
 * folded text as it was: no edit (#589, Gmail's space-type swap). A clear whose after-text is a hint equal to the old
 * text is a clear, never a no-op (Codex review m3).
 */
internal fun isFoldedNoOp(before: String?, after: String?, from: Int, added: Int, removed: Int): Boolean {
    val folded = before?.let(AccessibilityInsertionRules::foldSpaces) ?: return false
    val change = TextChange.fromEvent(folded, after?.let(AccessibilityInsertionRules::foldSpaces), from, added, removed) ?: return false
    return !change.emptied && change.after == folded
}

/** #574: how an event moves focus, for the revision a running re-arm proof is judged against. */
internal enum class FocusMove { NONE, REMEMBERED_VIEW, OTHER_VIEW, WINDOW }

/**
 * #574: a view focus the tracker remembered may be the saved target's own (checked against the copies, no IPC); any
 * other view focus is a move. Every window change is a WINDOW move, whatever its change kind, as is a window state change
 * unless it is [ownWindowState] ([isOwnWindowState]): the 50 ms batch can replace a pending focus change with a later
 * bounds or title change, as [EditorTargetTracker.observeRefocusWindow] also assumes. Metadata only.
 */
internal fun focusMove(eventType: Int, remembered: Boolean, ownWindowState: Boolean): FocusMove = when (eventType) {
    AccessibilityEvent.TYPE_VIEW_FOCUSED -> if (remembered) FocusMove.REMEMBERED_VIEW else FocusMove.OTHER_VIEW
    AccessibilityEvent.TYPE_WINDOWS_CHANGED -> FocusMove.WINDOW
    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> if (ownWindowState) FocusMove.NONE else FocusMove.WINDOW
    else -> FocusMove.NONE
}

/**
 * #574: a window state change from our own app while none of its fields is admitted as a target
 * ([OwnFieldAdmission.searches]); a missing package is never our own.
 */
internal fun isOwnWindowState(self: String, packageName: String?): Boolean =
    !packageName.isNullOrBlank() && !OwnFieldAdmission.searches(self, packageName)

/**
 * #574: a COMMIT watch may wait for its field's next session only while nothing about the dictation has moved: no
 * change from the field ever accepted (an edit later undone included, so equal text alone is not enough), no candidate,
 * no source read or decision in flight, not delegated, not already re-armed, focus never departed from the field while
 * it was watched, and the session change the very next one.
 */
internal fun isPristineForWait(
    sawFieldEdit: Boolean,
    candidate: Boolean,
    sourceReadInFlight: Boolean,
    deciding: Boolean,
    textUnchanged: Boolean,
    delegated: Boolean,
    rearmed: Boolean,
    nextGeneration: Boolean,
    departed: Boolean,
): Boolean = !sawFieldEdit && !candidate && !sourceReadInFlight && !deciding && textUnchanged && !delegated && !rearmed &&
    nextGeneration && !departed
