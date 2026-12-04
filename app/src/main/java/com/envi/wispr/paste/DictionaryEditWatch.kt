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
    /** The finished fix, a one-time [confirm] that it still stands in the editor, and [stillWanted] checked right before the save. */
    private val onFinished: (FinishedEditCandidate, confirm: suspend () -> Boolean, stillWanted: suspend () -> Boolean) -> Job,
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
        /** #574: this chain began after an input restart; a further session change ends it. */
        val rearmed: Boolean = false,
        /** #574: a re-armed chain's post-activation guard ([RearmStep.Rearm.guardFrom], [cancelsAfterRearm]). */
        val guardFrom: Long = Long.MAX_VALUE,
        val guardUntil: Long = Long.MIN_VALUE,
    ) {
        var eventRevision = 0
        @Volatile var text: String = insertion.text
        /** #574: a change from the dictated field was accepted, even one later undone; such a watch never waits. */
        var sawFieldEdit = false
        /** #574: focus departed from the dictated field while this watch ran ([focusChanged]); such a watch never waits. */
        var departed = false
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
        // #574: the evidence this re-armed chain stands on failed ([invalidate]); no fix from it is saved.
        @Volatile var invalidated = false
        // A clear whose source is being resolved: the save waits for this answer (true: the original editor).
        @Volatile var sendCheck: kotlinx.coroutines.CompletableDeferred<Boolean>? = null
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
    private var sourceReadInFlight = false

    fun arm(insertion: ObservedInsertion, target: DictionaryEditTarget, inputGeneration: Long, takeId: String) {
        cancel("replaced_by_new_insertion")
        if (sourceSlot.get()) { DebugLogger.log(TAG, "Not watching: check=source_slot_busy", takeId); return }
        val now = SystemClock.uptimeMillis()
        // Every text the watch holds or compares is folded the same way as the insertion judge (Gmail's no-break space,
        // #589: the first edit read back U+00A0 where the observation had a space, and the watch gave up).
        val observation = Observation(
            ObservedInsertion(AccessibilityInsertionRules.foldSpaces(insertion.text), insertion.start, insertion.end),
            target, inputGeneration, takeId, now, now + WATCH_MS,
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
     * is judged now, exactly as if it had come after. [writeAt] is the write's uptime ([InputWriteMark.atUptime]): a
     * focus event from then on, delivered after this call, is judged as one delivered before verification would be.
     */
    fun awaitInput(
        insertion: ObservedInsertion,
        target: DictionaryEditTarget,
        entry: RearmEntry,
        sinceGeneration: Long,
        prior: RearmStart?,
        takeId: String,
        writeAt: Long,
    ) {
        cancel("replaced_by_new_insertion")
        // A delegated Notes body stays tied to its original session: it is never watched across sessions (unchanged).
        if (target.eventHost != null) { DebugLogger.log(TAG, "Not watching: check=delegated_editor_wait", takeId); return }
        if (sourceSlot.get()) { DebugLogger.log(TAG, "Not watching: check=source_slot_busy", takeId); return }
        val packageName = target.node.packageName?.toString()
            ?: run { DebugLogger.log(TAG, "Not watching: check=no_package_name", takeId); return }
        val now = SystemClock.uptimeMillis()
        val folded = ObservedInsertion(AccessibilityInsertionRules.foldSpaces(insertion.text), insertion.start, insertion.end)
        val rearm = EditWatchRearm<AccessibilityEvent>(entry, folded, target.node.windowId, packageName, sinceGeneration, now, now + WATCH_MS,
            focusSince = writeAt)
        val waiting = Awaiting(rearm, target, takeId)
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
            main.removeCallbacks(expire)
            setListening(false)
            return
        }
        val current = watch ?: return
        watch = null
        note(current, if (current.confirmed) "Stopped watching confirmed fix: check=$check" else "Stopped watching: check=$check")
        if (!current.confirmed) current.job?.cancel()
        main.removeCallbacks(expire)
        setListening(false)
    }

    /**
     * #574, on main: ends the watch because the evidence its chain was re-armed on no longer holds. Unlike [cancel], a
     * fix already confirmed from this chain is withdrawn too: its job is cancelled and the save check refuses it
     * ([keepsConfirmedFix]). An ordinary end (a Send, a later departure) keeps a confirmed fix as before.
     */
    private fun invalidate(check: String) {
        watch?.let { current ->
            current.invalidated = true
            current.job?.cancel()
        }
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
            sawFieldEdit = current.sawFieldEdit, candidate = current.candidate != null, sourceReadInFlight = sourceReadInFlight,
            deciding = current.deciding, textUnchanged = current.text == current.insertion.text,
            delegated = current.target.eventHost != null, rearmed = current.rearmed,
            nextGeneration = generation == current.inputGeneration + 1, departed = current.departed,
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
            since, current.armedAt, current.deadline, focusSince = current.armedAt)
        val waiting = Awaiting(rearm, current.target, current.takeId)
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
            val signal = focusSignal(move, onTarget)
            // A re-armed chain's guard: a window change or departure stamped from the final proof's launch through the
            // guard cancels it outright, whenever delivered; the final read's cached window list may predate it.
            if (current.rearmed && cancelsAfterRearm(signal, eventTime, current.guardFrom, current.guardUntil)) {
                invalidate("focus_moved_after_rearm")
                return
            }
            if (eventTime >= current.armedAt && signal == FocusSignal.DEPARTURE) current.departed = true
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
        awaiting = null
        // The expiry stays posted at the original deadline and listening stays on.
        val observation = Observation(proved.insertion, waiting.target, proved.generation, waiting.takeId, proved.cutoff, proved.deadline,
            rearmed = true, guardFrom = proved.guardFrom, guardUntil = proved.guardUntil)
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
        // A whole-field event whose folded text did not change (Gmail swapping a space for a no-break space) changes
        // nothing the watch holds, whichever node sent it: dropped here, before it can cancel a source read in flight
        // or bump the revision that read must match (Codex review m2).
        if (isFoldedNoOp(event.beforeText?.toString(), event.text.singleOrNull()?.toString(), event.fromIndex, event.addedCount, event.removedCount)) {
            once(current, "Ignored text event: check=space_type_only")
            return
        }
        if (current.deciding) {
            if (!current.confirmed) { cancel("text_event_in_window_after_handoff"); return }
            // In memory only: the event's own before and after text, read for whether the fixed span is untouched.
            val eventBefore = event.beforeText?.toString()?.let(AccessibilityInsertionRules::foldSpaces)
            val change = TextChange.fromEvent(eventBefore, event.text.singleOrNull()?.toString()?.let(AccessibilityInsertionRules::foldSpaces),
                event.fromIndex, event.addedCount, event.removedCount)
            when (val check = guardFix(current, eventBefore, change)) {
                null -> once(current, "Kept confirmed fix: check=fix_span_untouched")
                "field_emptied" -> {
                    once(current, "Kept confirmed fix: check=field_emptied_source_pending")
                    confirmSend(current, AccessibilityEvent(event))
                }
                else -> {
                    current.reverted = true
                    current.job?.cancel()
                    cancel(check)
                }
            }
            return
        }
        val revision = ++current.eventRevision
        if (sourceReadInFlight || !sourceSlot.compareAndSet(false, true)) {
            // A potentially relevant edit during a wait can break the before/after chain.
            cancel("text_event_during_source_read")
            return
        }
        sourceReadInFlight = true
        val snapshot = AccessibilityEvent(event)
        sourceScope.launch {
            try {
                fun authorized() = watch === current && DictionaryConsent.allowed && SystemClock.uptimeMillis() < current.deadline
                if (!authorized()) {
                    // Logged where observed: a post could land after expiry clears the watch and be suppressed.
                    DebugLogger.log(TAG, "Ignored text event: check=not_authorized_before_read", current.takeId)
                    main.post { sourceReadInFlight = false }
                    return@launch
                }
                val source = runCatching { snapshot.getSource(0) }.getOrNull()
                // Another known field provides no edit evidence. A lost original source cannot
                // continue a previous candidate chain in a delegated Notes editor.
                val sameNode = source != null && (source == current.target.node || source == current.target.eventHost)
                val eventProtected = snapshot.isPassword ||
                    (android.os.Build.VERSION.SDK_INT >= 34 && snapshot.isAccessibilityDataSensitive)
                val protected = sameNode && (eventProtected || checkNotNull(source).isLearningProtected())
                // Same predicates and order as before, kept apart so a rejection names the check that made it.
                val authorizedAtCheck = sameNode && !protected && authorized()
                val isTarget = authorizedAtCheck && current.target.acceptsSource(checkNotNull(source), ::authorized)
                if (protected || current.target.eventHost != null && (source == null || sameNode && !isTarget)) {
                    val why = when {
                        protected -> "protected_field"
                        source == null -> "delegated_event_source_unavailable"
                        !authorizedAtCheck -> "not_authorized"
                        else -> "delegated_source_not_accepted"
                    }
                    main.post { sourceReadInFlight = false; if (watch === current) cancel(why) }
                    return@launch
                }
                var missing = "not_authorized"
                val read = if (isTarget && authorized()) {
                    val before = snapshot.beforeText?.toString()
                    val after = snapshot.text.singleOrNull()?.toString()
                    when {
                        before == null -> { missing = "before_text_null"; null }
                        after == null -> { missing = "after_text_not_single"; null }
                        !authorized() -> null
                        !current.target.matchesBodyText(after) -> { missing = "body_text_mismatch"; null }
                        else -> sourceReadTexts(before, after, snapshot.fromIndex, snapshot.addedCount, snapshot.removedCount)
                    }
                } else null
                val ignored = when {
                    isTarget -> null
                    source == null -> "event_source_unavailable"
                    !sameNode -> "event_from_other_node"
                    !authorizedAtCheck -> "not_authorized"
                    else -> "source_not_accepted"
                }
                main.post { accept(current, revision, isTarget, snapshot.eventTime, read, missing, ignored) }
            } catch (_: Exception) {
                main.post { accept(current, revision, true, 0, null, missing = "source_read_threw") }
            }
        }.invokeOnCompletion { sourceSlot.set(false) }
    }

    private fun accept(
        current: Observation,
        revision: Int,
        isTarget: Boolean,
        eventTime: Long,
        read: Pair<String, String>?,
        missing: String,
        ignored: String? = null,
    ) {
        sourceReadInFlight = false
        if (watch !== current || revision != current.eventRevision) return
        if (!current.target.isCurrent()) { cancel("target_not_current"); return }
        // A non-target event is still ignored (behavior unchanged); its check is logged here, in the one completion
        // callback, so an expiry with no candidate can be traced to it without a second post.
        if (!isTarget) { ignored?.let { once(current, "Ignored text event: check=$it") }; return }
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
        if (sourceReadInFlight && !current.deciding) { once(current, "Ignored selection: check=source_read_in_flight"); return }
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
                current.target.isCurrent() && SystemClock.uptimeMillis() < current.deadline
            val verify = current.target.verifyForSave
            // Same checks in the same order; each refusal names the one that failed.
            val refused = when {
                !eligible() -> "watch_ineligible_before_verify"
                verify != null && !withContext(Dispatchers.IO) {
                    runCatching { verify { watch === current && DictionaryConsent.allowed && SystemClock.uptimeMillis() < current.deadline } }.getOrDefault(false)
                } -> "editor_verification_failed"
                !eligible() -> "watch_ineligible_after_verify"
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
                current.sendCheck?.let { kotlinx.coroutines.withTimeoutOrNull(SEND_CHECK_WAIT_MS) { it.await() } ?: false } ?: true
            if (!keepsConfirmedFix(clearOk(), current.reverted, current.invalidated, editorAgrees = true, sent = false)) return@onFinished false
            val editorAgrees = withContext(Dispatchers.IO) { runCatching { editorStillAgrees(current) }.getOrDefault(false) }
            // A clear verified as the original editor's (a Send) outranks the snapshot, which may already show the next draft.
            keepsConfirmedFix(clearOk(), current.reverted, current.invalidated, editorAgrees, current.sent)
        })
    }

    /**
     * #589 undo guard after confirmation: null keeps the fix and moves its span; "field_emptied" keeps it (Send); any
     * other answer withdraws it. Text that cannot be chained to the field as confirmed is unknown, so it withdraws too.
     */
    private fun guardFix(current: Observation, before: String?, change: TextChange?): String? {
        // After a clear the fix's span is gone and the clear's source alone decides (the save waits for that answer):
        // later text, such as the next message, is not about the fix.
        if (current.sendCheck != null) return null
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
     * #589: a clear counts as a Send only when it came from the original editor, resolved off main like any event
     * source. Until then the guard stays up; an event from another field, or no source, withdraws the fix.
     */
    private fun confirmSend(current: Observation, snapshot: AccessibilityEvent) {
        val check = kotlinx.coroutines.CompletableDeferred<Boolean>()
        current.sendCheck = check
        sourceScope.launch {
            val source = runCatching { snapshot.getSource(0) }.getOrNull()
            val own = source != null && (source == current.target.node || source == current.target.eventHost)
            // Answered whatever the watch does meanwhile: the save consumes it even after the editor is gone.
            if (own) current.sent = true else current.reverted = true
            check.complete(own)
            main.post {
                if (watch !== current) return@post
                if (own) cancel("clear_from_original_editor")
                else { current.job?.cancel(); cancel("clear_not_from_original_editor") }
            }
        }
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
        return "deadline_passed state=$state readPending=$sourceReadInFlight"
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
