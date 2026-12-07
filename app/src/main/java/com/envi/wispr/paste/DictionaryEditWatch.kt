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
    /**
     * Whether the editor holding input focus right now is [DictionaryEditTarget.node]. A blocking accessibility call, so
     * it runs off main (#561). WhatsApp and Claude restart the keyboard connection about a second after a dictation lands,
     * on the same field; this tells that apart from a move to another field (S26 build 356: five of seven watches ended
     * there before any edit).
     */
    private val focusIsOn: (DictionaryEditTarget) -> Boolean = { false },
) {
    private class Observation(
        val insertion: ObservedInsertion,
        val target: DictionaryEditTarget,
        @Volatile var inputGeneration: Long,
        val takeId: String,
        val armedAt: Long,
        @Volatile var deadline: Long,
    ) {
        var eventRevision = 0
        @Volatile var text: String = insertion.text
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
        // A clear whose source is being resolved: the save waits for this answer (true: the original editor).
        @Volatile var sendCheck: kotlinx.coroutines.CompletableDeferred<Boolean>? = null
        // Completed when a clear of the field is seen after confirmation, before its source is resolved (r9 #1).
        val clearSeen = kotlinx.coroutines.CompletableDeferred<Unit>()
        // The confirmed replacement's span in [text], moved as text changes before it.
        var fixStart = 0
        var fixEnd = 0
        var job: Job? = null
        // A keyboard connection that started on the watched app and is waiting for the focus check (main only).
        @Volatile var pendingGeneration: Long? = null
        // The watch carried over a keyboard reconnect: finishing the fix then needs the pinned editor itself to show it.
        @Volatile var reconnected = false
        // The completion evidence includes a selection update held during a source read: the keyboard reports carets
        // apart from the text events, so a held update may predate the text it is replayed on (r18 #1). Finishing the
        // fix then needs the pinned editor itself to show this text with its caret where the moves ended.
        @Volatile var heldEvidence = false
        // Where the keyboard's last corroborated caret move left the caret, outside the fix.
        @Volatile var finishCaret = -1
        // While the pinned editor's finish is being read (main only): text events wait here, in order, and reach the
        // confirmed-fix guard once the finish is verified (a quick Send keeps the fix), or end the watch if it is not.
        var pinnedCheckPending = false
        val heldEvents = ArrayList<AccessibilityEvent>()
        // A keyboard session change seen during the pinned read: applied after the held events (r7 #1).
        var heldSessionChange = false
        // The field was emptied in the original keyboard session (main only): a clear-and-retype is tracked as on main,
        // but the watch can no longer survive a reconnect (r12 #1).
        var clearedInSession = false
        // Text events that arrived while an earlier one's source was being read (main only), handled in arrival order.
        val queuedEvents = ArrayDeque<Pair<Int, AccessibilityEvent>>()
        // Selection updates that arrived while a source was being read (main only), replayed once the reads are done.
        val heldSelections = ArrayDeque<HeldSelection>()
        // The last text event whose answer was applied to [text] (main only).
        var acceptedRevision = 0
    }

    /** One selection update held during a source read, with the session and the last text event it came after. */
    private class HeldSelection(
        val generation: Long, val revision: Int, val at: Long,
        val oldStart: Int, val oldEnd: Int, val start: Int, val end: Int, val composingStart: Int, val composingEnd: Int,
    )

    @Volatile private var watch: Observation? = null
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
     * Ends the watch. [check] names the code condition that ended it (with counts only, never field text): it states the
     * predicate that failed, not a guessed user action, so a tester reads exactly what the code observed.
     */
    fun cancel(check: String) {
        val current = watch ?: return
        watch = null
        note(current, if (current.confirmed) "Stopped watching confirmed fix: check=$check" else "Stopped watching: check=$check")
        if (!current.confirmed) current.job?.cancel()
        main.removeCallbacks(expire)
        setListening(false)
    }

    /** The keyboard connection ended. Text events still need the original, focused field; the next start decides. */
    fun inputFinished() {
        val current = watch ?: return
        if (holdSessionChange(current)) return
        if (current.clearedInSession || !keepsWatchOnInputChange(current.deciding, current.target.eventHost != null)) { cancel("input_session_changed"); return }
        current.inputGeneration = NO_INPUT
        current.pendingGeneration = null
        forgetCompletionEvidence(current)
        once(current, "Kept watching: check=input_finished_awaiting_restart")
    }

    /**
     * During the pinned read a handed-off watch is not yet confirmed: a session change (a Send can end input) waits until
     * the read answers, after any held text events, instead of cancelling the claim before a Send could reach its guard.
     */
    private fun holdSessionChange(current: Observation): Boolean {
        if (current.confirmed && current.reconnected) { keepConfirmedForSend(current); return true }
        if (!current.pinnedCheckPending) return false
        current.heldSessionChange = true
        once(current, "Held session change: check=pinned_check_pending")
        return true
    }

    /**
     * A fix confirmed after a reconnect outlives a keyboard session change until its deadline (r8 #1): Send can end input
     * before its clear event arrives, and only that clear, verified from the pinned editor, or the editor still showing
     * the text lets it save. Selection updates no longer count; text events still go through the confirmed-fix guard.
     */
    private fun keepConfirmedForSend(current: Observation) {
        current.inputGeneration = NO_INPUT
        current.pendingGeneration = null
        once(current, "Kept confirmed fix: check=input_session_changed_awaiting_send")
    }

    /**
     * Completion evidence belongs to the keyboard session that produced it (Codex review r1 #4): after a reconnect the
     * candidate stays, but finishing it needs fresh caret evidence from the new session.
     */
    private fun forgetCompletionEvidence(current: Observation) {
        current.heldEvidence = false
        current.hadOverlappingComposition = false
        current.firstCaretOutside = null
        current.lastSelectionCheck = "none"
    }

    /**
     * A keyboard connection started. In another app the watch ends, as before. In the watched app, selection updates wait
     * while input focus is checked off main; on the original field the watch carries on under the new [generation],
     * anywhere else it ends. A later start or finish makes this answer stale, and the later one decides.
     */
    fun inputStarted(packageName: String?, generation: Long, optsOutOfLearning: Boolean, readField: () -> Pair<Int, String?>) {
        val current = watch ?: return
        // A field that asks keyboards not to learn from it is never learned from, whenever it says so (Codex review r1 #2).
        if (optsOutOfLearning) {
            // In the watched app the opt-out also withdraws a fix already handed to the judge, which cancel() keeps (r10 #1).
            if (current.confirmed && packageName != null && packageName == current.target.node.packageName?.toString()) {
                current.reverted = true
                current.job?.cancel()
            }
            cancel("input_opts_out_of_learning")
            return
        }
        if (holdSessionChange(current)) return
        val samePackage = packageName != null && packageName == current.target.node.packageName?.toString()
        if (!samePackage || current.clearedInSession || !keepsWatchOnInputChange(current.deciding, current.target.eventHost != null)) {
            val detail = when {
                !samePackage -> "other_app"
                current.clearedInSession -> "cleared_in_session"
                current.deciding -> "handed_off"
                else -> "delegated_editor"
            }
            cancel("input_session_changed detail=$detail")
            return
        }
        // The new session is tied to the watched field by what it edits (r4 #1): the text the app hands the keyboard at
        // the start must be the whole field exactly as the watch holds it. A browser or Compose view hosting several
        // fields gives another field's text, and an app that gives none is not tied: both end the watch, as before.
        // Read only now, for a live watch in the same app on a field that allows learning (r5 #2).
        val (fieldOffset, fieldText) = runCatching(readField).getOrDefault(-1 to null)
        if (!reconnectTiesToField(current.text, fieldOffset, fieldText)) {
            // Lengths only: which part of the tie failed on a real phone, never the text itself.
            cancel("input_session_changed detail=not_tied offset=$fieldOffset fieldChars=${fieldText?.length ?: -1} knownChars=${current.text.length}")
            return
        }
        current.inputGeneration = NO_INPUT
        current.pendingGeneration = generation
        forgetCompletionEvidence(current)
        sourceScope.launch {
            val onField = runCatching { focusIsOn(current.target) }.getOrDefault(false)
            main.post {
                if (watch !== current || current.pendingGeneration != generation) return@post
                current.pendingGeneration = null
                if (!onField) { cancel("input_session_changed detail=focus_not_on_field"); return@post }
                current.inputGeneration = generation
                current.reconnected = true
                note(current, "Kept watching: check=input_restarted_on_same_field")
            }
        }
    }

    fun onTextChanged(event: AccessibilityEvent) {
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
            if (!current.confirmed) {
                if (current.pinnedCheckPending) {
                    current.heldEvents.add(AccessibilityEvent(event))
                    once(current, "Held text event: check=pinned_check_pending")
                    return
                }
                cancel("text_event_in_window_after_handoff")
                return
            }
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
        val snapshot = AccessibilityEvent(event)
        if (sourceReadInFlight) {
            // A keyboard suggestion replaces a word in two quick events: the second waits for the first, in order, instead
            // of ending the watch (S26 build 358: Gboard in WhatsApp). A runaway burst is still unknown.
            if (current.queuedEvents.size >= MAX_QUEUED_EVENTS) { cancel("text_events_overflow"); return }
            current.queuedEvents.addLast(revision to snapshot)
            return
        }
        if (!sourceSlot.compareAndSet(false, true)) {
            cancel("text_event_during_source_read")
            return
        }
        readSource(current, revision, snapshot)
    }

    /** Main only, holding [sourceSlot]: resolves one text event's source off main, then hands the answer back to main. */
    private fun readSource(current: Observation, revision: Int, snapshot: AccessibilityEvent) {
        sourceReadInFlight = true
        // One answer per read (r17 #1): on main, the slot and the in-flight flag are released together and once, then the
        // answer applies and the next queued event of this watch is read. A new watch cannot arm before that callback.
        val answered = AtomicBoolean(false)
        fun deliver(block: () -> Unit) {
            if (!answered.compareAndSet(false, true)) return
            main.post { sourceSlot.set(false); sourceReadInFlight = false; block(); readNext(current) }
        }
        sourceScope.launch {
            try {
                fun authorized() = watch === current && DictionaryConsent.allowed && SystemClock.uptimeMillis() < current.deadline
                if (!authorized()) {
                    // Logged where observed: a post could land after expiry clears the watch and be suppressed.
                    DebugLogger.log(TAG, "Ignored text event: check=not_authorized_before_read", current.takeId)
                    deliver {}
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
                    deliver { if (watch === current) cancel(why) }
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
                deliver { accept(current, revision, isTarget, snapshot.eventTime, read, missing, ignored) }
            } catch (_: Exception) {
                deliver { accept(current, revision, true, 0, null, missing = "source_read_threw") }
            }
        }.invokeOnCompletion { deliver {} } // A read that ended without an answer still releases, once, on main.
    }

    /** Main only: after one read's answer, the next queued event of the same watch is read; anything else drops them. */
    private fun readNext(current: Observation) {
        if (sourceReadInFlight) return
        if (watch !== current || current.deciding) { current.queuedEvents.clear(); current.heldSelections.clear(); return }
        val next = current.queuedEvents.removeFirstOrNull()
        if (next == null) { replaySelections(current); return }
        if (!sourceSlot.compareAndSet(false, true)) { cancel("text_event_during_source_read"); return }
        readSource(current, next.first, next.second)
    }

    /**
     * Main only, after the last queued read (r17 #2): selection updates held during the reads apply in order, but only
     * those made after the last text event, in the same keyboard session, when that event's answer was applied, so their
     * positions describe the text the watch holds. Any other is dropped, which can only delay or miss a fix.
     */
    private fun replaySelections(current: Observation) {
        if (current.heldSelections.isEmpty()) return
        val held = current.heldSelections.toList()
        current.heldSelections.clear()
        for (h in held) {
            if (watch !== current || current.deciding || sourceReadInFlight) return
            val tied = h.generation == current.inputGeneration && current.pendingGeneration == null &&
                h.revision == current.eventRevision && h.revision == current.acceptedRevision
            if (!tied) { once(current, "Ignored selection: check=held_selection_not_tied"); continue }
            val why = when {
                !current.target.isCurrent() -> "target_not_current"
                SystemClock.uptimeMillis() >= current.deadline -> expiryReason()
                else -> null
            }
            if (why != null) { cancel(why); return }
            current.heldEvidence = true
            applySelection(current, h.at, h.oldStart, h.oldEnd, h.start, h.end, h.composingStart, h.composingEnd)
        }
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
        // Answers arrive one at a time in arrival order (queued events wait), so each one applies in turn.
        if (watch !== current) return
        if (!current.target.isCurrent()) { cancel("target_not_current"); return }
        // A non-target event is still ignored (behavior unchanged); its check is logged here, in the one completion
        // callback, so an expiry with no candidate can be traced to it without a second post.
        if (!isTarget) { ignored?.let { once(current, "Ignored text event: check=$it") }; return }
        // A before-text the watch never saw ends it: no text comparison tells a corrected word from a replaced draft (r2 #1,
        // r15, r16). While a watch runs the service asks for every event at once (no notification timeout), and events
        // that arrive during a source read wait in order, so a keyboard suggestion's two quick steps both reach here.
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
        // A field cleared before any fix was confirmed is a new draft, not a correction of the dictation (r3 #1): what is
        // typed next must never be compared with the words that were cleared. After confirmation the Send guard decides.
        // In the original keyboard session a clear is tracked as on main (a delete-and-retype can still be a fix), and the
        // watch then ends at any reconnect (r12 #1). Once a reconnect is pending or has been adopted, a clear ends it.
        if (read.second.isEmpty()) {
            if (current.reconnected || current.inputGeneration == NO_INPUT || current.pendingGeneration != null) {
                cancel("field_cleared_before_fix")
                return
            }
            current.clearedInSession = true
        }
        current.text = read.second
        current.acceptedRevision = revision
        var rejected = "unknown"
        current.candidate = FinishedEditCandidate.from(current.insertion, current.text) { rejected = it }
        current.candidate.let { note(current, if (it == null) "Edit seen: candidate=none check=$rejected" else "Edit seen: candidate originalChars=${it.original.length} replacementChars=${it.replacement.length}") }
        current.editTime = eventTime
        current.heldEvidence = false
        current.hadOverlappingComposition = false
        current.firstCaretOutside = null
        current.lastSelectionCheck = "none"
    }

    fun onSelection(generation: Long, oldStart: Int, oldEnd: Int, start: Int, end: Int, composingStart: Int, composingEnd: Int) {
        val current = watch ?: return
        val why = when {
            current.inputGeneration == NO_INPUT -> return
            generation != current.inputGeneration -> "input_generation_changed"
            !current.target.isCurrent() -> "target_not_current"
            SystemClock.uptimeMillis() >= current.deadline -> expiryReason()
            else -> null
        }
        if (why != null) {
            cancel(why)
            return
        }
        if (sourceReadInFlight && !current.deciding) {
            // Held, not dropped (r17 #2): the update may be the caret leaving a keyboard suggestion's word.
            if (current.heldSelections.size >= MAX_QUEUED_EVENTS) { cancel("selection_updates_overflow"); return }
            current.heldSelections.addLast(HeldSelection(generation, current.eventRevision, SystemClock.uptimeMillis(),
                oldStart, oldEnd, start, end, composingStart, composingEnd))
            once(current, "Held selection: check=source_read_in_flight")
            return
        }
        applySelection(current, SystemClock.uptimeMillis(), oldStart, oldEnd, start, end, composingStart, composingEnd)
    }

    /** Main only: one selection update of the watch's own keyboard session, made at [at] (uptime). */
    private fun applySelection(current: Observation, at: Long, oldStart: Int, oldEnd: Int, start: Int, end: Int, composingStart: Int, composingEnd: Int) {
        val candidate = current.candidate ?: return
        if (current.deciding) return
        if (at <= current.editTime) { once(current, "Ignored selection: check=not_after_edit_time"); return }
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
        current.finishCaret = start
        current.job = onFinished(candidate, {
            // Every keyboard reconnect is proved at its start, and selection updates count only from the proved session,
            // so a confirm needs no second focus read (r2 #3: one would let a quick Send cancel a good fix).
            fun eligible() = watch === current && DictionaryConsent.allowed &&
                current.target.isCurrent() && SystemClock.uptimeMillis() < current.deadline &&
                current.inputGeneration != NO_INPUT && current.pendingGeneration == null
            val verify = current.target.verifyForSave
            suspend fun pinnedFinishShown(): Boolean {
                current.pinnedCheckPending = true
                try {
                    return withContext(Dispatchers.IO) {
                        runCatching { pinnedEditorShowsFinish(current.target.node, current.text, current.finishCaret) }.getOrDefault(false)
                    }
                } finally {
                    current.pinnedCheckPending = false
                }
            }
            // Same checks in the same order; each refusal names the one that failed.
            val refused = when {
                !eligible() -> "watch_ineligible_before_verify"
                verify != null && !withContext(Dispatchers.IO) {
                    runCatching { verify { watch === current && DictionaryConsent.allowed && SystemClock.uptimeMillis() < current.deadline } }.getOrDefault(false)
                } -> "editor_verification_failed"
                !eligible() -> "watch_ineligible_after_verify"
                // After a reconnect the keyboard's caret moves may come from another field with the same text (r5 #1):
                // the pinned editor itself must show the field as held, with its own caret where the moves ended.
                current.reconnected && !pinnedFinishShown() -> "pinned_editor_not_finished_after_restart"
                // A held update may predate the text it was replayed on (r18 #1): the editor's own text and caret decide.
                current.heldEvidence && !current.reconnected && !pinnedFinishShown() -> "pinned_editor_not_finished_after_held_selection"
                !eligible() -> "watch_ineligible_after_pinned_check"
                else -> null
            }
            if (refused != null) {
                note(current, "Claim refused: check=$refused")
                // A text event held during the pinned read is unverified: it ends the watch, as one during a handoff does.
                if (current.heldEvents.isNotEmpty() || current.heldSessionChange) {
                    val why = if (current.heldEvents.isNotEmpty()) "text_event_in_window_after_handoff" else "input_session_changed"
                    current.heldEvents.clear()
                    current.heldSessionChange = false
                    if (watch === current) cancel(why)
                }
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
                // Held events replay now, on main and in order, through the confirmed-fix guard (r6 #2).
                val held = current.heldEvents.toList()
                current.heldEvents.clear()
                held.forEach { if (watch === current) onTextChanged(it) }
                // A confirmed watch ends on a session change without withdrawing the fix (Send ends input).
                if (current.heldSessionChange) {
                    current.heldSessionChange = false
                    if (watch === current) keepConfirmedForSend(current)
                }
                true
            }
        }, {
            // A clear seen after confirmation is decided by its source (bounded; unknown withdraws), checked again on main
            // after the editor read, since a clear can arrive during it.
            suspend fun clearOk(): Boolean =
                current.sendCheck?.let { kotlinx.coroutines.withTimeoutOrNull(SEND_CHECK_WAIT_MS) { it.await() } ?: false } ?: true
            if (!clearOk() || current.reverted) return@onFinished false
            val editorAgrees = withContext(Dispatchers.IO) { runCatching { editorStillAgrees(current) }.getOrDefault(false) }
            // After a reconnect an empty editor is no evidence by itself, but its clear event can still be on its way
            // (Android delivers it up to the notification timeout late): wait a bounded time for it, then for its source
            // check through clearOk() below. A timeout, a cancellation or an unverified clear abstains (r9 #1).
            if (!editorAgrees && current.reconnected && current.sendCheck == null &&
                withContext(Dispatchers.IO) { runCatching { pinnedEditorLooksCleared(current.target.node) }.getOrDefault(false) }
            ) {
                kotlinx.coroutines.withTimeoutOrNull(CLEAR_ARRIVAL_WAIT_MS) { current.clearSeen.await() }
            }
            // A clear verified as the original editor's (a Send) outranks the snapshot, which may already show the next draft.
            clearOk() && !current.reverted && (editorAgrees || current.sent)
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
        current.clearSeen.complete(Unit)
        sourceScope.launch {
            val source = runCatching { snapshot.getSource(0) }.getOrNull()
            // A protected clear is no Send evidence: the fix is withdrawn (r7 #2). The event's own flags count, and the
            // source must refresh and still be unprotected (r8 #2).
            val eventProtected = snapshot.isPassword ||
                (android.os.Build.VERSION.SDK_INT >= 34 && snapshot.isAccessibilityDataSensitive)
            val own = source != null && (source == current.target.node || source == current.target.eventHost) &&
                !eventProtected && runCatching { source.refresh() && !source.isLearningProtected() }.getOrDefault(false)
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
        if (current.sent) return true
        // After a reconnect only a verified Send or the editor itself showing the text as held is evidence (r7 #3).
        if (!current.target.isCurrent()) return !current.reconnected
        val node = current.target.node
        if (!node.refresh()) return !current.reconnected
        // A field that became protected after the reconnect or the confirm is never learned from (r7 #2).
        if (node.isLearningProtected()) return false
        val text = AccessibilityInsertionRules.foldSpaces(node.text?.toString().orEmpty())
        // Android can report the hint as the text of an empty field (r8 #3): neither counts after a reconnect.
        if (current.reconnected) return !node.isShowingHintText && text.isNotEmpty() && text == current.text
        return text == current.text || text.isEmpty() || node.isShowingHintText
    }

    /** The watch's state at expiry, by the flags the code holds (see onSelection for what finishes a candidate). */
    private fun expiryReason(): String {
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
        // The keyboard connection ended and no new one has started on the original field yet.
        const val NO_INPUT = -1L
        const val WATCH_MS = 20_000L
        // The judge's whole budget plus margin for the language check and the save.
        const val SEND_CHECK_WAIT_MS = 1_000L
        // Text events that may wait for an earlier source read; more is a burst the watch cannot follow.
        const val MAX_QUEUED_EVENTS = 16
        // How long a save waits for the clear event of an editor already read empty: well past the 50 ms timeout.
        const val CLEAR_ARRIVAL_WAIT_MS = 500L
        const val CONFIRMED_HOLD_MS = com.envi.wispr.dictionary.DICTIONARY_EDIT_BUDGET_MS + 2_000L
        val sourceSlot = AtomicBoolean(false)
    }
}


/**
 * Whether a keyboard session that started in the watched app edits the watched field: the start's initial text
 * ([fieldText] from [fieldOffset]) is the whole field and equals [known], the field as the watch holds it. Spaces are
 * folded as everywhere else in the watch. A missing, partial or different text is no tie.
 */
internal fun reconnectTiesToField(known: String, fieldOffset: Int, fieldText: String?): Boolean =
    fieldText != null && fieldOffset == 0 && known.isNotEmpty() && known.length <= RECONNECT_TIE_MAX_CHARS &&
        AccessibilityInsertionRules.foldSpaces(fieldText) == known

/** How much of the field's text a keyboard start is asked for, before and after the cursor. */
internal const val RECONNECT_TEXT_CHARS = 2_048

/**
 * The longest field a reconnect can tie to: Android trims only a text past [RECONNECT_TEXT_CHARS], and a trimmed one
 * (r5 #1: a 2,047-character prefix when a cut would split an emoji) is far longer than this, so it never matches.
 */
internal const val RECONNECT_TIE_MAX_CHARS = 1_024

/**
 * Off main: the pinned editor, read fresh through a private copy, shows exactly [known] with a collapsed caret at
 * [caret]. Ties a finish seen by the keyboard after a reconnect to the watched field itself, not to whichever field the
 * new keyboard session edits.
 */
internal fun pinnedEditorShowsFinish(node: AccessibilityNodeInfo, known: String, caret: Int): Boolean {
    val copy = AccessibilityNodeInfo.obtain(node)
    return try {
        copy.refresh() && !copy.isLearningProtected() && finishShownOnField(
            copy.isFocused, copy.textSelectionStart, copy.textSelectionEnd, copy.text?.toString(), known, caret,
        )
    } finally {
        copy.recycle()
    }
}

/** Off main: the pinned editor, refreshed through a private copy, is unprotected and empty or showing its hint. */
internal fun pinnedEditorLooksCleared(node: AccessibilityNodeInfo): Boolean {
    val copy = AccessibilityNodeInfo.obtain(node)
    return try {
        copy.refresh() && !copy.isLearningProtected() &&
            (copy.isShowingHintText || AccessibilityInsertionRules.foldSpaces(copy.text?.toString().orEmpty()).isEmpty())
    } finally {
        copy.recycle()
    }
}

internal fun finishShownOnField(focused: Boolean, selStart: Int, selEnd: Int, fieldText: String?, known: String, caret: Int): Boolean =
    focused && caret >= 0 && selStart == caret && selEnd == caret && fieldText != null &&
        AccessibilityInsertionRules.foldSpaces(fieldText) == known

/**
 * Whether a keyboard reconnect may leave the watch running: never once a fix is handed to the judge (that path keeps its
 * own guard), and never for a delegated editor (Samsung Notes), whose source check is tied to the captured session.
 */
internal fun keepsWatchOnInputChange(deciding: Boolean, delegated: Boolean): Boolean = !deciding && !delegated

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
