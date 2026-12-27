package com.envi.wispr.paste

import android.os.Handler
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.envi.wispr.debug.DebugLogger
import com.envi.wispr.dictionary.DictionaryConsent
import com.envi.wispr.dictionary.FinishedEditCandidate
import com.envi.wispr.dictionary.ObservedInsertion
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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

/** What finished a candidate, by name (logged), and whether it is strong evidence (Mac #3101). */
internal class FinishSignal(val trigger: String, val strong: Boolean)

/**
 * A finished fix: the dictation's [takeId], whether [strong] evidence finished it (weak evidence must score higher), a
 * one-time [confirm] that it still stands in the editor, [stillWanted] checked right before the save, and [strongEnd],
 * which a weak claim the judge scored between the two bars awaits: true when the text then ends strongly (Send, the next
 * dictation) with the fix in place, false when the watch ends otherwise (Mac #3101 held corrections).
 */
internal class FinishedClaim(
    val candidate: FinishedEditCandidate,
    val takeId: String,
    val strong: Boolean,
    val confirm: suspend () -> Boolean,
    val stillWanted: suspend () -> Boolean,
    val strongEnd: suspend () -> Boolean,
) {
    /** Set by the learner once the judge (or the language check) decided this fix, learned or not. */
    @Volatile var decided = false
    /** Set by the learner when this fix's turn at the judge comes (fixes take turns): the watch guards it until then. */
    @Volatile var turnStarted = false
    /** Called by the learner, off main, when [turnStarted] is set. */
    var onTurn: () -> Unit = {}
}

/** Main-thread ownership of one post-insertion observation. Source resolution alone runs off main. */
internal class DictionaryEditWatch(
    private val main: Handler,
    private val sourceScope: CoroutineScope,
    private val setListening: (Boolean) -> Unit,
    /** One finished fix handed over for judging and saving (see [FinishedClaim]). */
    private val onFinished: (FinishedClaim) -> Job,
    /**
     * Whether the editor holding input focus right now is [DictionaryEditTarget.node]. A blocking accessibility call, so
     * it runs off main (#561). WhatsApp and Claude restart the keyboard connection about a second after a dictation lands,
     * on the same field; this tells that apart from a move to another field (S26 build 356: five of seven watches ended
     * there before any edit).
     */
    private val focusIsOn: (DictionaryEditTarget) -> Boolean = { false },
) {
    private class Observation(
        // The dictation as the watch compares against it: each fixed word judged in this message joins it, so the next
        // fixed word is read on its own (S26 build 362: a name was learned and three more fixed names were never read).
        var insertion: ObservedInsertion,
        val target: DictionaryEditTarget,
        @Volatile var inputGeneration: Long,
        val takeId: String,
        val armedAt: Long,
        @Volatile var deadline: Long,
    ) {
        var eventRevision = 0
        // Burst-coalesced before/after/range overrides keyed by revision when queuedEvents compacts.
        val coalescedEvents = HashMap<Int, CoalescedTextEvent>()
        @Volatile var text: String = insertion.text
        var candidate: FinishedEditCandidate? = null
        // The fix as the user last made it by editing the dictated word itself; text typed beside it later does not move
        // it, so it is the fallback when that text makes the changed run too long (Codex review p5 #1, p6 #1).
        var anchor: FixAnchor? = null
        // Where the dictated words stand in [text] now, moved through each text change: text typed before or after the
        // dictation never makes the candidate (phone users fix a word, then keep typing).
        var region = DictatedRegion(insertion.start, insertion.end)
        // When the last edit was applied (uptime): the quiet windows count from it.
        var editTime = armedAt
        // The watch's own time cap counts from here: the arm, then each next fixed word of the message.
        var capFrom = armedAt
        // At Send: the message's other fixed words, each judged once the claim in hand is done (main only).
        var restAtSend: List<FinishedEditCandidate> = emptyList()
        var restStarted = false
        // Pairs handed to the judge in this message: never judged twice (Codex review r15 #3).
        val judgedPairs = HashSet<Pair<String, String>>()
        // Where judged words now stand in [insertion]'s text: a later edit of one is a revision, not a dictated word
        // (Codex review r15 #1).
        val joined = ArrayList<Pair<Int, Int>>()
        // The claim in hand, and a confirmed fix whose judge gave no decision (a cold timeout): kept for Send (r15 #2).
        var lastClaim: FinishedClaim? = null
        var undecided: FinishedEditCandidate? = null
        // Every fixed pair in the text Send emptied: a retry is judged only if it was sent (Codex review r16 #1).
        var sentPairs: Set<Pair<String, String>> = emptySet()
        // The keyboard's last report: a collapsed caret outside the fix, or a composing region over it.
        var caretOutside = false
        var composingOverFix = false
        var settleSignal: FinishSignal? = null
        // When the scheduled quiet window ends (uptime), for the caret window that caret moves must not push out.
        var settleAt = 0L
        // A confirmed fix saw a text event it could not chain to the field (another field of the same window, Gmail's
        // subject, or a missed step): it is ignored, and the save then needs the editor to show the text as held
        // exactly (an empty editor is no longer enough).
        @Volatile var chainUnsure = false
        val earlyRejections = HashSet<String>()
        var lastSelectionCheck = "none"
        var deciding = false
        // Claims made so far (each a finish handed to the judge); an edit can withdraw one before the save.
        var claims = 0
        var signal: FinishSignal? = null
        // The current claim's strong end (see FinishedClaim.strongEnd); every claim gets its own.
        var strongEnd = kotlinx.coroutines.CompletableDeferred<Boolean>()
        // The next dictation started while a confirmed claim stood: checked before that take could write.
        @Volatile var endedByNextTake = false
        // The next dictation started while this fix was being read or claimed: it ends the fix strongly once the editor
        // shows the fix as held (main only).
        var nextTakeStarted = false
        // Run once no source read is in flight and no text event waits (main only).
        val drainActions = ArrayList<() -> Unit>()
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
        var job: Job? = null
        // A keyboard connection that started on the watched app and is waiting for the focus check (main only).
        @Volatile var pendingGeneration: Long? = null
        // The watch carried over a keyboard reconnect: the save then needs the pinned editor itself to show the text.
        @Volatile var reconnected = false
        // While a claim's editor read runs (main only): text events wait here, in order, and reach the confirmed-fix
        // guard once the fix is verified (a quick Send keeps the fix), or are read again if the claim is refused.
        var pinnedCheckPending = false
        val heldEvents = ArrayList<AccessibilityEvent>()
        // A keyboard session change seen during the pinned read: applied after the held events (r7 #1).
        var heldSessionChange = false
        // That held change was a keyboard restart in the same app on an empty field (a possible Send): its generation,
        // checked as Send once the read answers (Codex review p3 #2).
        var heldEmptyRestart: Long? = null
        // The field was emptied in the original keyboard session (main only): a clear-and-retype is tracked as on main,
        // but the watch can no longer survive a reconnect (r12 #1).
        var clearedInSession = false
        // Text events that arrived while an earlier one's source was being read (main only), handled in arrival order.
        val queuedEvents = ArrayDeque<Pair<Int, AccessibilityEvent>>()
        // #602: PASTE-armed barrier and selection-snapshot fallback state for text-event-silent editors.
        var awaitingSession = false; var sawTextEvent = false
        @Volatile var usedSelectionRead = false
        var selectionReadBefore: String? = null
        var selectionReadPending = false; var selectionReadDirty = false; var selectionReadInFlight = false
        var selectionSequence = 0; var selectionIsRange = false
        var lastSelectionCoords: SelectionCoords? = null
    }

    @Volatile private var watch: Observation? = null
    // Main-only: one-shot waiter registered on [sourceSlot] when another instance's read is still in flight.
    private var slotWaiter: SourceSlot.Waiter? = null
    // At the deadline a standing candidate still finishes (weak), unless it was edited just now.
    private val expire: Runnable = Runnable {
        val current = watch ?: return@Runnable
        // A confirmed fix still waiting its turn at the judge stays guarded: its edits and Send are still seen
        // (Codex review r21). Its turn extends the hold again.
        val waiting = current.lastClaim
        if (current.confirmed && !current.sent && current.job?.isActive == true && waiting != null && !waiting.turnStarted) {
            current.deadline = SystemClock.uptimeMillis() + JUDGE_TURN_RECHECK_MS
            main.postAtTime(expire, current.deadline)
            return@Runnable
        }
        if (!current.deciding && current.candidate != null &&
            SystemClock.uptimeMillis() - current.editTime >= MIN_QUIET_BEFORE_LEAVE_MS
        ) {
            current.deadline = SystemClock.uptimeMillis() + CLAIM_HOLD_MS
            finish(current, FinishSignal(DEADLINE, strong = false))
            // Not claimed and not waiting for a read to finish: nothing more can finish it.
            if (watch === current && !current.deciding && current.drainActions.isEmpty()) cancel(expiryReason())
            // Past the cap no window moves the deadline again: this timer ends the claim (or the wait for a read) at its
            // hold, so a weak claim cannot wait for a strong end forever (Codex review p1 #2).
            else if (watch === current) main.postAtTime(expire, current.deadline)
        } else {
            cancel(expiryReason())
        }
    }
    // A quiet window that ends while an edit is still being read does not finish: that edit may restart the window or
    // reset the caret evidence, so the window is worked out again once the reads are done (Codex review p1 #6).
    private val settle = Runnable {
        val current = watch ?: return@Runnable
        if (sourceReadInFlight || current.queuedEvents.isNotEmpty()) {
            whenDrained(current) { if (watch === current && !current.deciding) scheduleSettle(current) }
            return@Runnable
        }
        current.settleSignal?.let { finish(current, it) }
    }
    // The keyboard finished and no new session on the field followed in time: the user left the field.
    private val depart = Runnable {
        val current = watch ?: return@Runnable
        if (current.inputGeneration == NO_INPUT && current.pendingGeneration == null) finishOnLeave(current, "keyboard_finished")
    }
    // Coalesced off-main node read for editors that fire onUpdateSelection with no TYPE_VIEW_TEXT_CHANGED (#602).
    private val selectionRead = Runnable { watch?.let { it.selectionReadPending = false; launchSelectionRead(it) } }
    private var sourceReadInFlight = false

    fun arm(
        insertion: ObservedInsertion, target: DictionaryEditTarget, inputGeneration: Long, takeId: String,
        reconnected: Boolean = false, awaitingSession: Boolean = false,
    ) {
        cancel("replaced_by_new_insertion")
        if (sourceSlot.isBusy()) DebugLogger.log(TAG, "Arming while prior source read finishes", takeId)
        val now = SystemClock.uptimeMillis()
        // Every text the watch holds or compares is folded the same way as the insertion judge (Gmail's no-break space,
        // #589: the first edit read back U+00A0 where the observation had a space, and the watch gave up).
        val observation = Observation(
            ObservedInsertion(AccessibilityInsertionRules.foldSpaces(insertion.text), insertion.start, insertion.end),
            target, inputGeneration, takeId, now, now + WATCH_MS,
        ).apply { this.reconnected = reconnected; this.awaitingSession = awaitingSession }
        watch = observation
        main.postAtTime(expire, now + WATCH_MS)
        setListening(true)
        val mode = if (awaitingSession) " mode=awaiting_session" else if (inputGeneration == NO_INPUT) " mode=awaiting_restart" else ""
        note(observation, "Watching edits fieldChars=${insertion.text.length} insertedChars=${insertion.end - insertion.start}$mode")
    }

    /**
     * Ends the watch. [check] names the code condition that ended it (with counts only, never field text): it states the
     * predicate that failed, not a guessed user action, so a tester reads exactly what the code observed.
     */
    fun cancel(check: String) {
        val current = watch ?: return
        watch = null
        clearSlotWaiter()
        current.coalescedEvents.clear()
        note(current, if (current.confirmed) "Stopped watching confirmed fix: check=$check" else "Stopped watching: check=$check")
        if (!current.confirmed) current.job?.cancel()
        current.strongEnd.complete(false)
        main.removeCallbacks(expire)
        stopSettle(current)
        main.removeCallbacks(depart)
        cancelSelectionRead(current)
        current.queuedEvents.clear()
        current.drainActions.clear()
        setListening(false)
    }

    /** The keyboard connection ended. Text events still need the original, focused field; the next start decides. */
    fun inputFinished() {
        val current = watch ?: return
        if (holdSessionChange(current)) return
        if (current.clearedInSession || !keepsWatchOnInputChange(current.deciding, current.target.eventHost != null)) {
            if (!current.deciding && current.candidate != null && current.target.eventHost == null) finishOnLeave(current, "input_finished")
            else cancel("input_session_changed")
            return
        }
        if (current.awaitingSession && current.queuedEvents.isNotEmpty()) { cancel("edited_before_input_session"); return }
        fun applyFinish() {
            current.inputGeneration = NO_INPUT
            current.pendingGeneration = null
            forgetCompletionEvidence(current)
            once(current, "Kept watching: check=input_finished_awaiting_restart")
            main.removeCallbacks(depart)
            if (current.candidate != null) main.postDelayed(depart, DEPART_WAIT_MS)
        }
        val liveGen = current.inputGeneration
        if (liveGen != NO_INPUT && flushSelectionRead(current)) {
            whenDrained(current) { if (shouldApplyDeferredInputFinish(watch === current, current.deciding, current.inputGeneration, liveGen, current.pendingGeneration)) applyFinish() }
            return
        }
        applyFinish()
    }

    /**
     * During the pinned read a handed-off watch is not yet confirmed: a session change (a Send can end input) waits until
     * the read answers, after any held text events, instead of cancelling the claim before a Send could reach its guard.
     */
    private fun holdSessionChange(current: Observation): Boolean {
        // A confirmed fix stays guarded through a session change until its deadline: Send can end or restart input before
        // its clear arrives, and a weak claim held for a strong end must still see that Send (Codex review p1 #5).
        if (current.confirmed) { keepConfirmedForSend(current); return true }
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
     * Caret evidence belongs to the keyboard session that produced it (Codex review r1 #4): after a reconnect the
     * candidate stays and its quiet window restarts, with no caret evidence until the new session reports one.
     */
    private fun forgetCompletionEvidence(current: Observation) {
        current.caretOutside = false
        current.composingOverFix = false
        current.lastSelectionCheck = "none"
        scheduleSettle(current)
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
        val samePackage = packageName != null && packageName == current.target.node.packageName?.toString()
        // Read at most once, and only for a live watch in the same app on a field that allows learning (r5 #2).
        val field by lazy { runCatching(readField).getOrDefault(-1 to null) }
        fun emptyField() = field.first == 0 && field.second?.isEmpty() == true
        // WhatsApp's Send can show only as a keyboard restart on the emptied field: for a confirmed fix that is checked
        // off main and, when it is the original editor, ends the fix strongly.
        if (current.confirmed && samePackage && !current.sent && current.sendCheck == null && emptyField()) confirmSendOnRestart(current)
        // During the claim's editor read the restart waits; an empty one is kept as a possible Send.
        if (!current.confirmed && current.pinnedCheckPending && samePackage && current.target.eventHost == null && emptyField()) {
            current.heldEmptyRestart = generation
        }
        if (holdSessionChange(current)) return
        main.removeCallbacks(depart)
        cancelSelectionRead(current)
        if (current.awaitingSession && current.queuedEvents.isNotEmpty()) { cancel("edited_before_input_session"); return }
        if (!samePackage || current.clearedInSession || !keepsWatchOnInputChange(current.deciding, current.target.eventHost != null)) {
            val detail = when {
                !samePackage -> "other_app"
                current.clearedInSession -> "cleared_in_session"
                current.deciding -> "handed_off"
                else -> "delegated_editor"
            }
            if (!samePackage && !current.deciding && current.target.eventHost == null) finishOnLeave(current, detail)
            else cancel("input_session_changed detail=$detail")
            return
        }
        // The new session is tied to the watched field by what it edits (r4 #1): the text the app hands the keyboard at
        // the start must be the whole field exactly as the watch holds it. A browser or Compose view hosting several
        // fields gives another field's text, and an app that gives none is not tied: both end the watch, as before.
        val (fieldOffset, fieldText) = field
        if (!reconnectTiesToField(current.text, fieldOffset, fieldText)) {
            // Lengths only: which part of the tie failed on a real phone, never the text itself.
            val detail = "not_tied offset=$fieldOffset fieldChars=${fieldText?.length ?: -1} knownChars=${current.text.length}"
            // A fix still being read counts too: the Send check waits for it (Codex review p3 #1).
            val readsPending = sourceReadInFlight || current.queuedEvents.isNotEmpty()
            if ((current.candidate != null || readsPending) && emptyField()) {
                checkSendOnRestart(current, generation, detail)
                return
            }
            // Another field of the same app: the user left the watched one.
            finishOnLeave(current, detail)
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
                if (!onField) { finishOnLeave(current, "focus_not_on_field"); return@post }
                current.inputGeneration = generation
                current.reconnected = true
                val wasAwaiting = current.awaitingSession
                current.awaitingSession = false
                note(current, "Kept watching: check=input_restarted_on_same_field")
                if (wasAwaiting && current.queuedEvents.isNotEmpty()) readNext(current)
            }
        }
    }

    /**
     * A confirmed fix whose field restarted empty: still focused on the original editor and that editor empty is Send,
     * the strong end a held claim waits for. Anything else changes nothing (the clear event, or the deadline, decides).
     */
    private fun confirmSendOnRestart(current: Observation) {
        val claim = current.claims
        // Only a claim still confirmed when every earlier edit has been read: an edit to the fix withdraws it first
        // (Codex review p2 #1).
        fun standing() = watch === current && current.confirmed && current.claims == claim && !current.reverted &&
            !current.sent && current.sendCheck == null
        whenDrained(current) {
            if (!standing()) return@whenDrained
            sourceScope.launch {
                val sent = runCatching { focusIsOn(current.target) && pinnedEditorLooksCleared(current.target.node) }.getOrDefault(false)
                main.post {
                    if (!sent || !standing()) return@post
                    snapshotAtSend(current)
                    current.sent = true
                    current.strongEnd.complete(true)
                    learnRest(current)
                    cancel("send_on_keyboard_restart")
                }
            }
        }
    }

    /**
     * A same-app keyboard start whose field reads empty, while a candidate stands: WhatsApp's Send, whose clear event can
     * still be on its way (S26 build 360: the restart came first). Decided once every waiting text event is read, then
     * off main: still focused on the original editor and that editor empty is Send; anything else is a move to another
     * (empty) field, a weak finish whose editor read decides.
     */
    private fun checkSendOnRestart(current: Observation, generation: Long, detail: String) {
        current.inputGeneration = NO_INPUT
        current.pendingGeneration = generation
        forgetCompletionEvidence(current)
        // The Send check decides first; the quiet window would otherwise race it.
        stopSettle(current)
        once(current, "Checking send: check=$detail")
        whenDrained(current) {
            if (watch !== current || current.deciding || current.pendingGeneration != generation) return@whenDrained
            if (current.candidate == null) { cancel("input_session_changed detail=$detail"); return@whenDrained }
            sourceScope.launch {
                val sent = runCatching { focusIsOn(current.target) && pinnedEditorLooksCleared(current.target.node) }.getOrDefault(false)
                main.post {
                    if (watch !== current || current.deciding || current.pendingGeneration != generation) return@post
                    current.pendingGeneration = null
                    if (sent) finishSend(current, "keyboard_restart") else finishOnLeave(current, "restart_on_other_field")
                }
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
        if (current.awaitingSession) { handleAwaitingSessionTextEvent(current, event); return }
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
                "fix_edited_after_confirm" -> {
                    // A fix edited again before its save is not finished (an autocorrect undone, a second word
                    // typed): the claim is withdrawn and the edit is read as any other.
                    if (current.sent || current.claims > MAX_CLAIMS) {
                        current.reverted = true
                        current.job?.cancel()
                        cancel(check)
                    } else {
                        withdraw(current, check)
                        onTextChanged(event)
                        if (current.nextTakeStarted) whenDrained(current) { finishPendingNextTake(current) }
                    }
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
        // A keyboard suggestion replaces a word in two quick events: events wait in arrival order instead of
        // ending the watch (S26 build 358: Gboard in WhatsApp). Under a burst while a read stalls, adjacent
        // single-word/backspace steps coalesce before failing closed on overflow.
        if (!enqueueTextEvent(current, revision, snapshot)) { cancel("text_events_overflow"); return }
        drainQueuedIfSlotFree(current)
    }

    /** Main only: queues one text event, compacting an adjacent same-word/backspace burst before overflowing. */
    private fun enqueueTextEvent(current: Observation, revision: Int, snapshot: AccessibilityEvent): Boolean =
        enqueueWithBurstCompaction(current.queuedEvents, revision to snapshot, MAX_QUEUED_EVENTS) { first, second ->
            val firstStep = current.coalescedEvents[first.first] ?: coalescedStepOf(first.second)
                ?: return@enqueueWithBurstCompaction null
            val secondStep = current.coalescedEvents[second.first] ?: coalescedStepOf(second.second)
                ?: return@enqueueWithBurstCompaction null
            val merged = coalesceBurstSteps(firstStep, secondStep, delegated = current.target.eventHost != null)
                ?: return@enqueueWithBurstCompaction null
            current.coalescedEvents.remove(first.first)
            current.coalescedEvents[second.first] = merged
            second
        }

    private fun coalescedStepOf(event: AccessibilityEvent): CoalescedTextEvent? {
        val before = event.beforeText?.toString() ?: return null
        val after = event.text.singleOrNull()?.toString() ?: return null
        val protectedEvent = event.isPassword ||
            (android.os.Build.VERSION.SDK_INT >= 34 && event.isAccessibilityDataSensitive)
        return CoalescedTextEvent(
            rawBefore = before,
            rawAfter = after,
            fromIndex = event.fromIndex,
            addedCount = event.addedCount,
            removedCount = event.removedCount,
            className = event.className?.toString(),
            protectedEvent = protectedEvent,
        )
    }

    /** Main only: wakes this watch on main once the process-wide [sourceSlot] becomes free. */
    private fun awaitSourceSlot(current: Observation) {
        if (slotWaiter?.isDone == false) return
        val ref = AtomicReference<SourceSlot.Waiter?>(null)
        val waiter = sourceSlot.onFree {
            main.post {
                val registered = ref.get()
                if (registered != null && slotWaiter === registered) slotWaiter = null
                val active = watch
                if (active != null) drainQueuedIfSlotFree(active)
            }
        }
        ref.set(waiter)
        if (!waiter.isDone && watch === current) slotWaiter = waiter else if (watch !== current) waiter.cancel()
    }

    private fun clearSlotWaiter() {
        slotWaiter?.cancel()
        slotWaiter = null
    }

    /** Main only: drains either the active replacement watch (if re-armed mid-read) or [finished]. */
    private fun drainAfterRead(finished: Observation) {
        val active = watch
        if (active != null && active !== finished) {
            finished.queuedEvents.clear()
            finished.coalescedEvents.clear()
            finished.drainActions.clear()
            drainQueuedIfSlotFree(active)
            return
        }
        readNext(finished)
    }

    /** Main only: starts the next queued read for [current] when the slot is free, else awaits it. */
    private fun drainQueuedIfSlotFree(current: Observation) {
        if (sourceReadInFlight || watch !== current || current.deciding) return
        if (current.queuedEvents.isNotEmpty() && sourceSlot.isBusy()) {
            awaitSourceSlot(current)
            return
        }
        readNext(current)
    }

    /** Main only, holding [sourceSlot]: resolves one text event's source off main, then hands the answer back to main. */
    private fun readSource(current: Observation, revision: Int, snapshot: AccessibilityEvent) {
        val lease = sourceSlot.promoteLegacy(this)
        val coalesced = current.coalescedEvents.remove(revision)
        sourceReadInFlight = true
        // One answer per read (r17 #1): on main, only this read's lease and the in-flight flag are released together
        // and once, then the answer applies and either this watch or a newly armed replacement drains next.
        val answered = AtomicBoolean(false)
        fun deliver(block: () -> Unit) {
            if (!answered.compareAndSet(false, true)) return
            val posted = main.post {
                sourceSlot.release(lease)
                sourceReadInFlight = false
                block()
                drainAfterRead(current)
            }
            if (!posted) sourceSlot.release(lease)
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
                    val before = coalesced?.rawBefore ?: snapshot.beforeText?.toString()
                    val after = coalesced?.rawAfter ?: snapshot.text.singleOrNull()?.toString()
                    when {
                        before == null -> { missing = "before_text_null"; null }
                        after == null -> { missing = "after_text_not_single"; null }
                        !authorized() -> null
                        !current.target.matchesBodyText(after) -> { missing = "body_text_mismatch"; null }
                        coalesced != null -> sourceReadTexts(before, after, coalesced.fromIndex, coalesced.addedCount, coalesced.removedCount)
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
                val range = if (coalesced != null) {
                    Triple(coalesced.fromIndex, coalesced.addedCount, coalesced.removedCount)
                } else {
                    Triple(snapshot.fromIndex, snapshot.addedCount, snapshot.removedCount)
                }
                deliver { accept(current, revision, isTarget, read, missing, ignored, range) }
            } catch (_: Exception) {
                deliver { accept(current, revision, true, null, missing = "source_read_threw") }
            }
        }.invokeOnCompletion { deliver {} } // A read that ended without an answer still releases, once, on main.
    }

    /** Main only: after one read's answer, the next queued event of the same watch is read; anything else drops them. */
    private fun readNext(current: Observation) {
        if (sourceReadInFlight) return
        if (watch !== current || current.deciding) { current.queuedEvents.clear(); runDrained(current); return }
        if (current.awaitingSession) return
        val (revision, snapshot) = current.queuedEvents.removeFirstOrNull() ?: run {
            if (current.selectionReadDirty && canUseSelectionRead(current)) {
                current.selectionReadDirty = false
                if (launchSelectionRead(current)) return
            }
            runDrained(current)
            return
        }
        if (!sourceSlot.compareAndSet(false, true)) { cancel("text_event_during_source_read"); return }
        readSource(current, revision, snapshot)
    }

    /** Main only: PASTE-armed watch drops text events unread until a qualifying start's focus proof runs (#602). */
    private fun handleAwaitingSessionTextEvent(current: Observation, event: AccessibilityEvent) {
        if (current.pendingGeneration == null) { once(current, "Ignored text event: check=awaiting_input_session"); return }
        if (current.queuedEvents.size >= MAX_QUEUED_EVENTS) { cancel("text_events_overflow"); return }
        current.queuedEvents.addLast(++current.eventRevision to AccessibilityEvent(event))
    }

    private fun canUseSelectionRead(current: Observation): Boolean =
        !current.sawTextEvent && !current.awaitingSession && !current.selectionIsRange &&
            current.target.eventHost == null && current.inputGeneration != NO_INPUT

    private fun cancelSelectionRead(current: Observation) {
        main.removeCallbacks(selectionRead); current.selectionReadPending = false; current.selectionReadDirty = false
    }

    private fun maybeScheduleSelectionRead(current: Observation) {
        if (!canUseSelectionRead(current)) return
        if (sourceReadInFlight) { current.selectionReadDirty = true; return }
        if (!current.selectionReadPending) { current.selectionReadPending = true; main.postDelayed(selectionRead, SELECTION_READ_DELAY_MS) }
    }

    private fun flushSelectionRead(current: Observation): Boolean {
        if (!canUseSelectionRead(current)) return false
        if (current.selectionReadPending) { main.removeCallbacks(selectionRead); current.selectionReadPending = false; return launchSelectionRead(current) }
        return current.selectionReadInFlight
    }

    private fun launchSelectionRead(current: Observation): Boolean {
        if (watch !== current || current.deciding || !canUseSelectionRead(current)) return false
        if (sourceReadInFlight) { current.selectionReadDirty = true; return current.selectionReadInFlight }
        if (!sourceSlot.compareAndSet(false, true)) return false
        readSelectionNode(current)
        return true
    }

    private fun readSelectionNode(current: Observation) {
        val gen = current.inputGeneration; val seq = current.selectionSequence
        sourceReadInFlight = true; current.selectionReadInFlight = true; current.selectionReadDirty = false
        val answered = AtomicBoolean(false)
        fun deliver(block: () -> Unit) {
            if (!answered.compareAndSet(false, true)) return
            main.post { sourceSlot.set(false); sourceReadInFlight = false; current.selectionReadInFlight = false; block(); readNext(current) }
        }
        sourceScope.launch {
            try {
                fun authorized() = watch === current && DictionaryConsent.allowed && SystemClock.uptimeMillis() < current.deadline
                if (!authorized()) { deliver {}; return@launch }
                val read = selectionReadNodeText(current.target.node, ::authorized)
                deliver { acceptSelectionText(current, gen, seq, read) }
            } catch (_: Exception) { deliver {} }
        }.invokeOnCompletion { deliver {} }
    }

    private fun acceptSelectionText(current: Observation, gen: Long, seq: Int, read: SelectionNodeRead) {
        when (val action = selectionFallbackStep(
            watchActive = watch === current && !current.deciding, targetCurrent = current.target.isCurrent(),
            sawTextEvent = current.sawTextEvent, queuedEventsEmpty = current.queuedEvents.isEmpty(),
            awaitingSession = current.awaitingSession, selectionIsRange = current.selectionIsRange,
            generationMatches = gen == current.inputGeneration, sequenceMatches = seq == current.selectionSequence,
            expired = SystemClock.uptimeMillis() >= current.deadline, read = read,
            currentText = current.text, maxFieldChars = FinishedEditCandidate.MAX_FIELD_CHARS,
        )) {
            SelectionReadAction.Ignore -> return
            is SelectionReadAction.Cancel -> cancel(if (action.reason == "deadline_passed") expiryReason() else action.reason)
            is SelectionReadAction.Apply -> {
                val before = current.text; current.selectionReadBefore = before; current.usedSelectionRead = true
                current.region = trackRegion(before, action.after, null, current.region)
                current.text = action.after
                var rejected = "unknown"; val previous = current.candidate
                val change = TextChange.between(before, action.after)
                val anchor = current.anchor?.let { anchorThrough(it, change) }
                val scan = FinishedEditCandidate.scan(current.insertion, current.text, current.region.start, current.region.end) { rejected = it }
                val fresh = scan.candidates.filter { isFresh(current, it) }
                if (fresh.size < scan.candidates.size && fresh.isEmpty()) rejected = "already_judged"
                current.candidate = if (scan.changes > 1) {
                    oneOfSeveral(fresh, change, previous).also { if (it == null && rejected != "already_judged") rejected = "several_word_edits" }
                } else fresh.singleOrNull() ?: anchor?.takeIf { rejected == "correction_not_a_term" }?.candidate()
                current.anchor = anchor ?: current.candidate?.let(::FixAnchor)
                current.candidate.let { note(current, if (it == null) "Edit seen: candidate=none check=$rejected" else "Edit seen: candidate originalChars=${it.original.length} replacementChars=${it.replacement.length}") }
                val coords = current.lastSelectionCoords?.takeIf { it.generation == current.inputGeneration }
                    ?: SelectionCoords(current.inputGeneration, action.caret, action.caret, -1, -1)
                val fix = current.candidate
                if (previous != null && fix != null && previous.original == fix.original && previous.replacement == fix.replacement) {
                    val wasOutside = current.caretOutside
                    applySelectionCoords(current, coords.start, coords.end, coords.composingStart, coords.composingEnd)
                    if (!wasOutside && current.caretOutside) scheduleSettle(current)
                    return
                }
                current.editTime = SystemClock.uptimeMillis()
                current.caretOutside = false; current.composingOverFix = false; current.lastSelectionCheck = "none"
                applySelectionCoords(current, coords.start, coords.end, coords.composingStart, coords.composingEnd)
                scheduleSettle(current)
            }
        }
    }

    private fun applySelectionCoords(current: Observation, start: Int, end: Int, composingStart: Int, composingEnd: Int) {
        val candidate = current.candidate ?: return
        if (start !in 0..current.text.length || end !in start..current.text.length) return
        val composingOk = (composingStart == -1 && composingEnd == -1) ||
            (composingStart in 0..current.text.length && composingEnd in composingStart..current.text.length)
        if (!composingOk) return
        current.composingOverFix = candidate.overlaps(composingStart, composingEnd) ||
            composingStart != -1 && (composingStart == candidate.end || composingEnd == candidate.start)
        current.caretOutside = !current.composingOverFix && start == end && (start < candidate.start || start > candidate.end)
        current.lastSelectionCheck = when {
            current.caretOutside -> "caret_outside_fix"; current.composingOverFix -> "composition_over_fix"
            start != end -> "selection_is_range"; else -> "caret_at_fix"
        }
    }

    private fun runDrained(current: Observation) {
        if (watch !== current || current.drainActions.isEmpty()) { current.drainActions.clear(); return }
        val actions = current.drainActions.toList()
        current.drainActions.clear()
        actions.forEach { it() }
    }

    private fun accept(
        current: Observation,
        revision: Int,
        isTarget: Boolean,
        read: Pair<String, String>?,
        missing: String,
        ignored: String? = null,
        range: Triple<Int, Int, Int>? = null,
    ) {
        // Answers arrive one at a time in arrival order (queued events wait), so each one applies in turn.
        if (watch !== current) return
        if (!current.target.isCurrent()) { cancel("target_not_current"); return }
        // A non-target event is still ignored (behavior unchanged); its check is logged here, in the one completion
        // callback, so an expiry with no candidate can be traced to it without a second post.
        if (!isTarget) { ignored?.let { once(current, "Ignored text event: check=$it") }; return }
        current.sawTextEvent = true
        cancelSelectionRead(current)
        if (read != null && current.usedSelectionRead && read.first == current.selectionReadBefore && read.second == current.text) {
            current.selectionReadBefore = null; return
        }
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
            // One step that empties the field with a fix standing is Send (WhatsApp, Messages): the fix is finished.
            if (current.candidate != null && read.first.length > 1 && range?.third == read.first.length) {
                finishSend(current, "clear_event")
                return
            }
            if (current.reconnected || current.inputGeneration == NO_INPUT || current.pendingGeneration != null) {
                cancel("field_cleared_before_fix")
                return
            }
            current.clearedInSession = true
        }
        current.region = trackRegion(read.first, read.second, range, current.region)
        current.text = read.second
        var rejected = "unknown"
        val previous = current.candidate
        val change = changeOf(read.first, read.second, range)
        val anchor = current.anchor?.let { anchorThrough(it, change) }
        val scan = FinishedEditCandidate.scan(current.insertion, current.text, current.region.start, current.region.end) { rejected = it }
        val fresh = scan.candidates.filter { isFresh(current, it) }
        if (fresh.size < scan.candidates.size && fresh.isEmpty()) rejected = "already_judged"
        current.candidate = if (scan.changes > 1) {
            // Several words fixed in one message: the one being edited now, else the one the watch held.
            oneOfSeveral(fresh, change, previous).also { if (it == null && rejected != "already_judged") rejected = "several_word_edits" }
        } else {
            fresh.singleOrNull() ?: anchor?.takeIf { rejected == "correction_not_a_term" }?.candidate()
        }
        current.anchor = anchor ?: current.candidate?.let(::FixAnchor)
        current.candidate.let { note(current, if (it == null) "Edit seen: candidate=none check=$rejected" else "Edit seen: candidate originalChars=${it.original.length} replacementChars=${it.replacement.length}") }
        // Typing on elsewhere (the next sentence) leaves the fix as it was: its quiet window and caret evidence keep
        // running, so a fix followed by long typing still finishes (Antigravity bbc49b23 7C).
        val fix = current.candidate
        if (previous != null && fix != null && previous.original == fix.original && previous.replacement == fix.replacement) return
        current.editTime = SystemClock.uptimeMillis()
        // The keyboard's last report described the text before this edit.
        current.caretOutside = false
        current.composingOverFix = false
        current.lastSelectionCheck = "none"
        scheduleSettle(current)
    }

    /**
     * Of several fixed words in one message, the one [change] just edited (its span overlaps or meets the changed text),
     * else the one the watch held before, else the first. Main only.
     */
    private fun oneOfSeveral(candidates: List<FinishedEditCandidate>, change: TextChange, previous: FinishedEditCandidate?): FinishedEditCandidate? {
        val changedEnd = change.end + change.delta
        return candidates.firstOrNull { it.start <= changedEnd && change.start <= it.end }
            ?: previous?.let { held -> candidates.firstOrNull { sameFix(it, held, change) } ?: sameFixReplaced(candidates, held, change) }
            // An edit elsewhere (undoing another fix) leaves the message's fixes standing: any one of them is held, and
            // Send judges the rest (Codex review r18).
            ?: candidates.firstOrNull()
    }

    /**
     * When [change] replaced text over [held] (a paste of the word with quotes round it), the one candidate with [held]'s
     * pair inside the replaced text, if there is exactly one (Codex review r12).
     */
    private fun sameFixReplaced(candidates: List<FinishedEditCandidate>, held: FinishedEditCandidate, change: TextChange): FinishedEditCandidate? {
        if (change.start >= held.end || change.end <= held.start) return null
        val newEnd = change.end + change.delta
        return candidates.filter {
            it.original == held.original && it.replacement == held.replacement && it.start >= change.start && it.end <= newEnd
        }.singleOrNull()
    }

    /**
     * [candidate] is [held] still: the same pair at the same place, [held]'s span moved by [change] (a word dictated twice
     * and fixed twice is two fixes; Codex review r11).
     */
    private fun sameFix(candidate: FinishedEditCandidate, held: FinishedEditCandidate, change: TextChange): Boolean {
        if (candidate.original != held.original || candidate.replacement != held.replacement) return false
        // Text added right before the word moves its start; text added right after it does not move its end.
        val start = if (change.end <= held.start) held.start + change.delta else held.start
        val end = if (change.end <= held.end && change.start < held.end) held.end + change.delta else held.end
        return candidate.start == start && candidate.end == end
    }

    /** One read's change, from the event's own range when it agrees with the texts, else the smallest single change. */
    private fun changeOf(before: String, after: String, range: Triple<Int, Int, Int>?): TextChange =
        range?.let { (from, added, removed) -> TextChange.fromEvent(before, after, from, added, removed) }
            ?.takeUnless { it.emptied } ?: TextChange.between(before, after)

    /**
     * [anchor] carried through [change]. Beside it (no overlap, no word characters against it, no join: a phrase typed or
     * pasted after the fixed word) it moves, and its text must still be there exactly. Onto it and inside it (a letter
     * fixed, the word deleted and retyped) its text becomes what the word now reads, possibly empty for a moment. Reaching
     * past it is a change to other text: null. Words typed after a fix keep it as the fallback when they make the changed
     * run too long to be a term (Codex review p5 #1, p6 #1, p7 #1, p8). Main only.
     */
    private fun anchorThrough(anchor: FixAnchor, change: TextChange): FixAnchor? {
        if (!change.touches(anchor.start, anchor.end)) {
            val shift = if (change.end <= anchor.start) change.delta else 0
            val start = anchor.start + shift
            val end = anchor.end + shift
            if (start < 0 || end > change.after.length || change.after.substring(start, end) != anchor.text) return null
            return anchor.copy(start = start, end = end)
        }
        if (change.start < anchor.start || change.end > anchor.end) return null
        val end = anchor.end + change.delta
        if (end < anchor.start || end > change.after.length) return null
        return anchor.copy(end = end, text = change.after.substring(anchor.start, end))
    }

    /**
     * The keyboard's caret and composing region (state only). They no longer finish a fix by themselves: they choose how
     * soon a quiet field counts as finished. A caret outside the fix with no composition over it is the strong sign; a
     * composing region over the fix (a name typed letter by letter stays underlined) waits longest.
     */
    fun onSelection(generation: Long, oldStart: Int, oldEnd: Int, start: Int, end: Int, composingStart: Int, composingEnd: Int) {
        val current = watch ?: return
        if (current.inputGeneration == NO_INPUT || generation != current.inputGeneration) return
        if (!current.target.isCurrent()) { cancel("target_not_current"); return }
        if (current.deciding) return
        if (start != end) {
            current.selectionIsRange = true; current.selectionSequence++; cancelSelectionRead(current)
        } else current.selectionIsRange = false
        // During a source read the caret cannot be tied to the text it was made on (r17 #2, r18, r19): ignored, and the
        // quiet timer from the last edit keeps running.
        if (sourceReadInFlight) {
            if (start == end && !current.sawTextEvent && current.target.eventHost == null && !current.awaitingSession) {
                current.lastSelectionCoords = SelectionCoords(generation, start, end, composingStart, composingEnd)
                current.selectionReadDirty = true
            }
            once(current, "Ignored selection: check=source_read_in_flight")
            // Where the caret went is unknown: it no longer counts as outside the fix until a later report says so (Codex
            // review p4 #3).
            if (current.caretOutside) {
                current.caretOutside = false
                scheduleSettle(current)
            }
            return
        }
        if (start == end && !current.sawTextEvent && current.target.eventHost == null && !current.awaitingSession) {
            current.lastSelectionCoords = SelectionCoords(generation, start, end, composingStart, composingEnd)
            maybeScheduleSelectionRead(current)
        }
        val candidate = current.candidate ?: return
        // Unread events waiting on a busy cross-instance slot mean selection coordinates cannot be tied to current.text.
        if (current.queuedEvents.isNotEmpty()) {
            once(current, "Ignored selection: check=queued_events_pending")
            if (current.caretOutside) {
                current.caretOutside = false
                scheduleSettle(current)
            }
            return
        }
        val validSelection = start in 0..current.text.length && end in start..current.text.length
        if (!validSelection) { once(current, "Ignored selection: check=selection_out_of_bounds"); return }
        val composingBoundsKnown = (composingStart == -1 && composingEnd == -1) ||
            (composingStart in 0..current.text.length && composingEnd in composingStart..current.text.length)
        if (!composingBoundsKnown) { once(current, "Ignored selection: check=composing_bounds_unknown"); return }
        current.composingOverFix = candidate.overlaps(composingStart, composingEnd) ||
            composingStart != -1 && (composingStart == candidate.end || composingEnd == candidate.start)
        // The caret right after the fixed word still counts as on it: one more letter would change the word.
        current.caretOutside = !current.composingOverFix && start == end && (start < candidate.start || start > candidate.end)
        current.lastSelectionCheck = when {
            current.caretOutside -> "caret_outside_fix"
            current.composingOverFix -> "composition_over_fix"
            start != end -> "selection_is_range"
            else -> "caret_at_fix"
        }
        scheduleSettle(current)
    }

    /**
     * Phone users rarely move the caret away from a fix: they send, dictate again, put the keyboard away, or stop. So a
     * candidate finishes when the field goes quiet: [CARET_SETTLE_MS] after the caret left it (strong), [QUIET_MS] with
     * no edit (weak), or [COMPOSING_QUIET_MS] while the keyboard still composes over it (weak). Every edit restarts it.
     * The deadline moves with it, up to [MAX_WATCH_MS], so a fix made late still gets its quiet window.
     */
    private fun scheduleSettle(current: Observation) {
        if (current.deciding || current.candidate == null) { stopSettle(current); return }
        val (delay, signal) = when {
            current.caretOutside -> CARET_SETTLE_MS to FinishSignal(CARET_LEFT, strong = true)
            current.composingOverFix -> COMPOSING_QUIET_MS to FinishSignal(QUIET, strong = false)
            else -> QUIET_MS to FinishSignal(QUIET, strong = false)
        }
        val now = SystemClock.uptimeMillis()
        // The caret moving on outside the fix (typing the next sentence) keeps the window that started when it left
        // (Antigravity b2f0683b #1); an edit to the fix resets the caret evidence and so the window.
        if (signal.trigger == CARET_LEFT && current.settleSignal?.trigger == CARET_LEFT && current.settleAt > now) return
        stopSettle(current)
        val at = now + delay
        current.settleSignal = signal
        current.settleAt = at
        extendDeadline(current, at + SETTLE_MARGIN_MS)
        main.postAtTime(settle, at)
    }

    /**
     * Moves the deadline out to [until]. Quiet windows stop at [MAX_WATCH_MS] from arming; a claim's own hold is bounded
     * by its length and the claim count instead, so a fix confirmed near the cap can still see its Send (Codex review
     * p2 #3).
     */
    /** Stops the quiet window; a later one starts afresh (no caret window is left to keep, Antigravity 4718b493 #2). */
    private fun stopSettle(current: Observation) {
        main.removeCallbacks(settle)
        current.settleAt = 0L
    }

    private fun extendDeadline(current: Observation, until: Long, capped: Boolean = true) {
        val target = if (capped) minOf(until, current.capFrom + MAX_WATCH_MS) else until
        if (target <= current.deadline) return
        current.deadline = target
        main.removeCallbacks(expire)
        main.postAtTime(expire, target)
    }

    /** Main only: [action] once no source read is in flight and no text event waits, so it sees every edit. */
    private fun whenDrained(current: Observation, action: () -> Unit) {
        if (!sourceReadInFlight && current.queuedEvents.isEmpty()) action() else current.drainActions.add(action)
    }

    /** The next dictation starts: a candidate finishes now (strong), before the new take can change the field. */
    fun finishForNextTake() {
        val current = watch ?: return
        current.nextTakeStarted = true
        if (current.deciding) {
            // A confirmed claim gets its strong end once the editor shows the fix as held (an edit whose event is still on
            // its way withdraws it instead, Codex review p1 #3). A claim still being confirmed gets it from confirm().
            if (current.confirmed) endForNextTake(current)
            return
        }
        // An edit still being read may be the fix itself (Codex review p1 #4): decided once every read is done.
        flushSelectionRead(current)
        whenDrained(current) { finishPendingNextTake(current) }
    }

    /** Main only: after the next take started, a standing candidate finishes strongly; none ends the watch. */
    private fun finishPendingNextTake(current: Observation) {
        if (watch !== current || current.deciding) return
        if (current.candidate == null) cancel("new_take") else finish(current, FinishSignal(NEXT_TAKE, strong = true))
    }

    /**
     * Main only: a confirmed claim ends strongly for the next take when the pinned editor, read off main before that take
     * can write, still shows the field as the guard holds it.
     */
    private fun endForNextTake(current: Observation) {
        if (current.reverted || current.endedByNextTake) return
        val claim = current.claims
        val known = current.text
        sourceScope.launch {
            val shows = runCatching { pinnedEditorShowsText(current.target.node, known) }.getOrDefault(false)
            main.post {
                if (current.claims != claim || current.reverted || current.text != known) return@post
                if (!shows) { note(current, "Next take: check=editor_differs_from_fix"); return@post }
                current.endedByNextTake = true
                current.strongEnd.complete(true)
            }
        }
    }

    /** Left the field (keyboard away, another field or app): a weak finish, unless the last edit was just now. */
    private fun finishOnLeave(current: Observation, detail: String) {
        if (current.deciding) return
        if (current.candidate == null && (sourceReadInFlight || current.queuedEvents.isNotEmpty())) {
            whenDrained(current) { if (watch === current) finishOnLeave(current, detail) }
            return
        }
        if (current.candidate == null) { cancel("input_session_changed detail=$detail"); return }
        if (SystemClock.uptimeMillis() - current.editTime < MIN_QUIET_BEFORE_LEAVE_MS) { cancel("left_mid_edit detail=$detail"); return }
        whenDrained(current) { finish(current, FinishSignal(LEFT_FIELD, strong = false)) }
    }

    /**
     * Hands the current candidate to the judge, after the editor itself shows the field as the watch holds it (off main,
     * no focus or caret needed: a reconnect, a hidden keyboard or the next take all leave the text in place). Text events
     * during that read wait, then go through the confirmed-fix guard. A claim is not final: an edit to the fix before the
     * save withdraws it and the watch carries on, at most [MAX_CLAIMS] times.
     */
    private fun finish(current: Observation, signal: FinishSignal) {
        if (watch !== current || current.deciding) return
        val candidate = current.candidate ?: return
        if (!DictionaryConsent.allowed) return
        if (sourceReadInFlight || current.queuedEvents.isNotEmpty()) { whenDrained(current) { finish(current, signal) }; return }
        // Leaving or the deadline right after an edit is a half-typed word, judged against the latest edit once every read
        // is done (Codex review p4 #2).
        if ((signal.trigger == LEFT_FIELD || signal.trigger == DEADLINE) &&
            SystemClock.uptimeMillis() - current.editTime < MIN_QUIET_BEFORE_LEAVE_MS
        ) {
            cancel("left_mid_edit trigger=${signal.trigger}")
            return
        }
        // Pauses and caret moves make at most [MAX_CLAIMS] claims (an autocorrect fight can use them up); Send and the
        // next dictation, the ends a chat user gives, always get one more (Antigravity bbc49b23 3b).
        if (current.claims >= MAX_CLAIMS + if (signal.trigger == NEXT_TAKE) 1 else 0) {
            if (signal.trigger == QUIET || signal.trigger == CARET_LEFT) { once(current, "Not finishing: check=claims_exhausted_awaiting_send"); return }
            cancel("claims_exhausted")
            return
        }
        stopSettle(current)
        main.removeCallbacks(depart)
        val claim = ++current.claims
        current.deciding = true
        current.signal = signal
        val strongEnd = kotlinx.coroutines.CompletableDeferred<Boolean>()
        current.strongEnd = strongEnd
        current.pinnedCheckPending = true
        extendDeadline(current, SystemClock.uptimeMillis() + CLAIM_HOLD_MS, capped = false)
        note(current, "Finishing: trigger=${signal.trigger} evidence=${if (signal.strong) "strong" else "weak"} claim=$claim")
        current.lastClaim = null
        current.job = onFinished(FinishedClaim(candidate, current.takeId, signal.strong, confirm = {
            fun eligible() = watch === current && current.claims == claim && DictionaryConsent.allowed &&
                current.target.isCurrent() && SystemClock.uptimeMillis() < current.deadline
            val verify = current.target.verifyForSave
            val refused = try {
                when {
                    !eligible() -> "watch_ineligible_before_verify"
                    // Gmail and bottom-sheet replies close the editor on Send, with no clear event: an editor gone after
                    // the user left it, with no edit waiting, ends the fix as last read (weak evidence; Antigravity v2 #5).
                    signal.trigger == LEFT_FIELD && !current.reconnected && !current.usedSelectionRead && current.heldEvents.isEmpty() &&
                        withContext(Dispatchers.IO) { runCatching { pinnedEditorClosed(current.target.node) }.getOrDefault(false) } ->
                        if (eligible() && current.heldEvents.isEmpty()) null else "watch_ineligible_after_close_check"
                    verify != null && !withContext(Dispatchers.IO) {
                        runCatching { verify { watch === current && DictionaryConsent.allowed && SystemClock.uptimeMillis() < current.deadline } }.getOrDefault(false)
                    } -> "editor_verification_failed"
                    !eligible() -> "watch_ineligible_after_verify"
                    // The editor itself must show the field as held: ties the finish to the pinned editor, whatever
                    // field the keyboard's last session was on (r5 #1).
                    !withContext(Dispatchers.IO) {
                        runCatching { pinnedEditorShowsText(current.target.node, current.text) }.getOrDefault(false)
                    } -> "editor_not_showing_fix"
                    !eligible() -> "watch_ineligible_after_editor_check"
                    else -> null
                }
            } finally {
                current.pinnedCheckPending = false
            }
            if (refused != null) {
                note(current, "Claim refused: check=$refused")
                if (watch === current && current.claims == claim) {
                    val sessionChanged = current.heldSessionChange
                    current.heldSessionChange = false
                    val emptyRestart = current.heldEmptyRestart
                    current.heldEmptyRestart = null
                    if (emptyRestart != null) {
                        // A keyboard restart on the emptied field during the read: the held edits are read, then the
                        // restart is checked as Send for the candidate as it then stands (Codex review p3 #2).
                        withdraw(current, "restart_during_claim")
                        val held = current.heldEvents.toList()
                        current.heldEvents.clear()
                        held.forEach { if (watch === current) onTextChanged(it) }
                        whenDrained(current) {
                            if (watch === current && !current.deciding) checkSendOnRestart(current, emptyRestart, "held_restart")
                        }
                    } else if (current.heldEvents.isNotEmpty()) {
                        // Edits made during the read: the claim is withdrawn and they are read like any other, first, so
                        // a Send's clear among them still finishes the fix (Codex review p2 #2). A held session change
                        // then ends a watch that nothing finished.
                        withdraw(current, "edited_during_claim")
                        val held = current.heldEvents.toList()
                        current.heldEvents.clear()
                        held.forEach { if (watch === current) onTextChanged(it) }
                        whenDrained(current) {
                            if (watch !== current || current.deciding) return@whenDrained
                            if (sessionChanged) cancel("input_session_changed") else if (current.nextTakeStarted) finishPendingNextTake(current)
                        }
                    } else if (sessionChanged) {
                        cancel("input_session_changed")
                    } else if (current.signal?.trigger.let { it == QUIET || it == CARET_LEFT } && current.claims < MAX_CLAIMS) {
                        // The editor may show an edit whose event has not arrived yet: wait for the field to go quiet again.
                        withdraw(current, "editor_differs")
                        if (current.nextTakeStarted) whenDrained(current) { finishPendingNextTake(current) } else scheduleSettle(current)
                    } else {
                        cancel("claim_refused")
                    }
                }
                false
            } else {
                current.confirmed = true
                note(current, "Confirmed fix in editor")
                // The undo guard stays up while the judge may still run; the watch's other checks no longer withdraw it.
                extendDeadline(current, SystemClock.uptimeMillis() + CONFIRMED_HOLD_MS, capped = false)
                // Held events replay now, on main and in order, through the confirmed-fix guard (r6 #2).
                val held = current.heldEvents.toList()
                current.heldEvents.clear()
                held.forEach { if (watch === current) onTextChanged(it) }
                // A confirmed watch ends on a session change without withdrawing the fix (Send ends input).
                if (current.heldSessionChange) {
                    current.heldSessionChange = false
                    if (watch === current) keepConfirmedForSend(current)
                }
                // A keyboard restart on the emptied field during the read is checked as Send now (Codex review p3 #2).
                current.heldEmptyRestart?.let { restart ->
                    current.heldEmptyRestart = null
                    if (watch !== current) return@let
                    if (current.confirmed && current.claims == claim) confirmSendOnRestart(current)
                    // A held edit withdrew the claim: the restart is checked as Send for the fix as it now stands
                    // (Codex review p4 #1).
                    else whenDrained(current) { if (watch === current && !current.deciding) checkSendOnRestart(current, restart, "held_restart") }
                }
                // The next take started during the read: the confirmed fix ends strongly once the editor still shows it.
                if (current.nextTakeStarted && current.claims == claim) endForNextTake(current)
                current.claims == claim && !current.reverted
            }
        }, stillWanted = stillWanted@{
            // A clear seen after confirmation is decided by its source (bounded; unknown withdraws), checked again on main
            // after the editor read, since a clear can arrive during it.
            suspend fun clearOk(): Boolean =
                current.sendCheck?.let { kotlinx.coroutines.withTimeoutOrNull(SEND_CHECK_WAIT_MS) { it.await() } ?: false } ?: true
            fun standing() = current.claims == claim && !current.reverted
            if (!clearOk() || !standing()) return@stillWanted false
            val editorAgrees = withContext(Dispatchers.IO) { runCatching { editorStillAgrees(current) }.getOrDefault(false) }
            // Claims built from selection snapshots have no text-event undo guard: never bypass exact editor proof (#602).
            if (current.usedSelectionRead) return@stillWanted clearOk() && standing() && editorAgrees
            // After a reconnect an empty editor is no evidence by itself, but its clear event can still be on its way
            // (Android delivers it up to the notification timeout late): wait a bounded time for it, then for its source
            // check through clearOk() below. A timeout, a cancellation or an unverified clear abstains (r9 #1).
            if (!editorAgrees && (current.reconnected || current.chainUnsure) && current.sendCheck == null &&
                withContext(Dispatchers.IO) { runCatching { pinnedEditorLooksCleared(current.target.node) }.getOrDefault(false) }
            ) {
                kotlinx.coroutines.withTimeoutOrNull(CLEAR_ARRIVAL_WAIT_MS) { current.clearSeen.await() }
            }
            // A clear verified as the original editor's (a Send) outranks the snapshot, which may already show the next draft.
            clearOk() && standing() && (editorAgrees || current.sent)
        }, strongEnd = { strongEnd.await() && current.claims == claim && !current.reverted }).also { handed ->
            current.lastClaim = handed
            handed.onTurn = {
                main.post {
                    if (watch === current && current.claims == claim) {
                        extendDeadline(current, SystemClock.uptimeMillis() + CONFIRMED_HOLD_MS, capped = false)
                    }
                }
            }
        })
        current.job?.invokeOnCompletion { main.post { afterClaim(current, claim) } }
    }

    /**
     * Main only: a claim's judging is done (learned or not). After Send the message's other fixed words are judged; while
     * the user is still editing, the judged word joins the dictation and the watch reads the next fixed word, with its
     * own claims and time (a phone user fixes the words of a message one after another).
     */
    private fun afterClaim(current: Observation, claim: Int) {
        if (current.sent) {
            // A claim whose judge gave no decision after Send was verified is judged once more with the rest (r16 #2).
            current.lastClaim?.let { if (!it.decided && current.undecided == null) current.undecided = it.candidate }
            learnRest(current)
            return
        }
        whenDrained(current) {
            if (watch !== current || current.claims != claim || !current.confirmed || current.reverted ||
                current.sendCheck != null || current.chainUnsure || current.endedByNextTake || current.nextTakeStarted
            ) return@whenDrained
            val done = current.candidate ?: return@whenDrained
            // No decision (the judge timed out or was cancelled): the fix stays in hand for Send (Codex review r15 #2).
            if (current.lastClaim?.decided != true) {
                current.undecided = done
                note(current, "Claim undecided: check=kept_for_send")
                return@whenDrained
            }
            if (done.heardStart < 0) return@whenDrained
            nextFix(current, done)
        }
    }

    /** Main only: [done] joins the dictation, and the watch starts over on the field as it stands. */
    private fun nextFix(current: Observation, done: FinishedEditCandidate) {
        val before = current.insertion
        val text = before.text.substring(0, done.heardStart) + done.replacement + before.text.substring(done.heardEnd)
        val delta = done.replacement.length - (done.heardEnd - done.heardStart)
        current.insertion = ObservedInsertion(text, before.start, before.end + delta)
        current.judgedPairs += done.original to done.replacement
        current.joined.replaceAll { (s, e) -> if (s >= done.heardEnd) (s + delta) to (e + delta) else s to e }
        current.joined += done.heardStart to (done.heardStart + done.replacement.length)
        current.lastClaim = null
        current.deciding = false
        current.confirmed = false
        current.signal = null
        current.job = null
        current.claims = 0
        current.strongEnd = kotlinx.coroutines.CompletableDeferred()
        current.settleSignal = null
        val now = SystemClock.uptimeMillis()
        current.capFrom = now
        var rejected = "unknown"
        val scan = FinishedEditCandidate.scan(current.insertion, current.text, current.region.start, current.region.end) { rejected = it }
        val fresh = scan.candidates.filter { isFresh(current, it) }
        val edited = current.region.editStart
        current.candidate = if (scan.changes > 1) {
            fresh.firstOrNull { edited >= 0 && it.start <= current.region.editEnd && edited <= it.end } ?: fresh.firstOrNull()
        } else {
            fresh.singleOrNull()
        }
        current.anchor = current.candidate?.let(::FixAnchor)
        note(current, "Next fix in message: changes=${scan.changes} candidate=${if (current.candidate == null) "none check=$rejected" else "found"}")
        current.editTime = now
        current.caretOutside = false
        current.composingOverFix = false
        current.lastSelectionCheck = "none"
        extendDeadline(current, now + WATCH_MS)
        if (current.candidate != null) scheduleSettle(current)
    }

    /**
     * Main only, as Send empties the field: every fixed pair it held ([Observation.sentPairs]) and the message's other
     * fixed words ([Observation.restAtSend]).
     */
    private fun snapshotAtSend(current: Observation) {
        val claimed = current.candidate
        if (claimed == null || current.chainUnsure || current.region == UNKNOWN_REGION) return
        val all = FinishedEditCandidate.scan(current.insertion, current.text, current.region.start, current.region.end).candidates
        // The fix the watch holds counts as sent too: its own guard (or its anchor) keeps it in the text (r17 #2).
        current.sentPairs = all.mapTo(HashSet()) { it.original to it.replacement } + (claimed.original to claimed.replacement)
        current.restAtSend = all
            .filterNot { it.original == claimed.original && it.replacement == claimed.replacement }
            .filter { isFresh(current, it) }
            .distinctBy { it.original to it.replacement }
    }

    /** Not yet judged in this message, and not a revision of a word already judged. */
    private fun isFresh(current: Observation, candidate: FinishedEditCandidate): Boolean =
        (candidate.original to candidate.replacement) !in current.judgedPairs &&
            current.joined.none { (s, e) -> candidate.heardStart < e && s < candidate.heardEnd }

    /**
     * Main only: after a verified Send, once the claim in hand is done, each other fixed word of the message is judged in
     * turn, on the same strong evidence as the Send claim itself.
     */
    private fun learnRest(current: Observation) {
        if (!current.sent || current.reverted || current.restStarted || current.job?.isActive == true) return
        current.restStarted = true
        // The claim in hand is done here (its job is not active): its outcome is read now, whichever callback ran first (r17 #1).
        val retry = current.undecided ?: current.lastClaim?.takeIf { !it.decided }?.candidate
        val rest = (listOfNotNull(retry?.takeIf { (it.original to it.replacement) in current.sentPairs }) + current.restAtSend)
            .filter { (it.original to it.replacement) !in current.judgedPairs }
            .distinctBy { it.original to it.replacement }
        current.judgedPairs += rest.map { it.original to it.replacement }
        if (rest.isEmpty()) return
        note(current, "Judging the message's other fixes: count=${rest.size}")
        fun next(i: Int) {
            if (i >= rest.size || current.reverted || !DictionaryConsent.allowed) return
            onFinished(FinishedClaim(rest[i], current.takeId, strong = true,
                confirm = { DictionaryConsent.allowed && !current.reverted }, stillWanted = { !current.reverted }, strongEnd = { true }))
                .invokeOnCompletion { main.post { next(i + 1) } }
        }
        next(0)
    }

    /**
     * Send: the original editor was emptied in one step while a candidate stood (a source-verified clear event, or a
     * keyboard restart on the same, focused field that reads empty). The candidate as it stood before the clear is the
     * finished fix (strong). Composition over it does not matter: an app's Send button empties the field without asking
     * the keyboard to finish its word. Whatever is typed next is a new message.
     */
    private fun finishSend(current: Observation, via: String) {
        if (watch !== current || current.deciding) return
        val candidate = current.candidate ?: run { cancel("field_cleared_before_fix"); return }
        if (current.claims > MAX_CLAIMS) { cancel("claims_exhausted"); return }
        snapshotAtSend(current)
        // The Send claim's own pair is judged here, never again in the batch (r16 #1).
        current.judgedPairs += candidate.original to candidate.replacement
        current.lastClaim = null
        current.undecided = null
        stopSettle(current)
        main.removeCallbacks(depart)
        val claim = ++current.claims
        current.deciding = true
        current.confirmed = true
        current.sent = true
        current.signal = FinishSignal(SEND, strong = true)
        current.sendCheck = kotlinx.coroutines.CompletableDeferred(true)
        current.clearSeen.complete(Unit)
        current.text = ""
        current.queuedEvents.clear()
        current.coalescedEvents.clear()
        extendDeadline(current, SystemClock.uptimeMillis() + CONFIRMED_HOLD_MS, capped = false)
        note(current, "Finishing: trigger=$SEND via=$via evidence=strong claim=$claim")
        current.job = onFinished(FinishedClaim(candidate, current.takeId, strong = true,
            confirm = { watch === current && DictionaryConsent.allowed }, stillWanted = { !current.reverted }, strongEnd = { true }))
        current.job?.invokeOnCompletion { main.post { afterClaim(current, claim) } }
    }

    /** Main only: a claim not yet saved is withdrawn (its judge ends) and the watch reads edits again. */
    private fun withdraw(current: Observation, why: String) {
        current.job?.cancel()
        current.strongEnd.complete(false)
        current.job = null
        current.deciding = false
        current.confirmed = false
        current.signal = null
        current.caretOutside = false
        current.composingOverFix = false
        // From here every edit is source-read and chained again before any new claim.
        current.chainUnsure = false
        // A fix kept for Send was changed: it is read again like any other (Codex review r16 #1).
        current.undecided = null
        current.lastClaim = null
        note(current, "Claim withdrawn: check=$why")
    }

    /**
     * #589 undo guard after confirmation: null keeps the fix and moves its span; "field_emptied" keeps it (Send); any
     * other answer withdraws it. Text that cannot be chained to the field as confirmed is unknown, so it withdraws too.
     */
    private fun guardFix(current: Observation, before: String?, change: TextChange?): String? {
        // After a clear the fix's span is gone and the clear's source alone decides (the save waits for that answer):
        // later text, such as the next message, is not about the fix.
        if (current.sendCheck != null) return null
        // Finished by the next dictation: that take's own words may follow and are no change to the fix. A change the
        // guard can follow that makes the fix another pair (the user undoing it before the take writes) still ends it,
        // unsaved, since this claim skips the final editor read (Codex review p2 #4).
        val nextTake = current.signal?.trigger == NEXT_TAKE || current.endedByNextTake
        // An event that does not chain to the field as held may be another field of the same window (Gmail's subject,
        // Codex review p2 #5): ignored here, and the save's editor read decides, strictly.
        if (before != current.text || change == null) {
            if (!nextTake) current.chainUnsure = true
            once(current, "Ignored text event: check=${if (change == null) "change_unknown" else "text_chain_broken"}_after_confirm")
            return null
        }
        // Texts are folded on read, so an event that only swapped a space for a no-break space (Gmail) leaves the field
        // as confirmed: it neither edits nor undoes the fix (Codex review m1).
        if (change.after == before) return null
        if (change.emptied) {
            if (nextTake) return null
            snapshotAtSend(current)
            current.text = ""
            return "field_emptied"
        }
        // The dictated region moves with every kept edit, and the fix is read again from it: any edit that makes the
        // fix another pair (a second word typed after it, a letter changed, the old word back) withdraws the claim.
        val region = trackRegion(before, change.after, change.range(), current.region)
        val claimed = current.candidate ?: return "fix_unknown_after_confirm"
        var rejected = "unknown"
        val anchor = current.anchor?.let { anchorThrough(it, change) }
        val scan = FinishedEditCandidate.scan(current.insertion, change.after, region.start, region.end) { rejected = it }
        // The claimed fix stands while it is still one of the fixed words: fixing another word of the message next
        // (S26 build 361, "Ulex" after "Wisprized") is no edit to it.
        val now = scan.candidates.firstOrNull { sameFix(it, claimed, change) } ?: sameFixReplaced(scan.candidates, claimed, change)
            ?: anchor?.takeIf { scan.changes <= 1 && rejected == "correction_not_a_term" }?.candidate()
            ?: if (nextTake) shiftPreservedFix(claimed, before, change) else null
        if (now == null || now.original != claimed.original || now.replacement != claimed.replacement) {
            return if (nextTake) "fix_edited_after_next_take" else "fix_edited_after_confirm"
        }
        current.region = region
        current.candidate = now
        current.anchor = anchor ?: now?.let(::FixAnchor)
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
            // Answered whatever the watch does meanwhile: the save consumes it even after the editor is gone. A Send is
            // the strong end a weak claim held back for.
            if (own) current.sent = true else current.reverted = true
            current.strongEnd.complete(own)
            check.complete(own)
            main.post {
                if (own) learnRest(current)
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
        // Claims built from selection snapshots have no text-event undo guard: re-prove the exact text on the
        // refreshed, unprotected pinned node unconditionally, ahead of sent and next-take shortcuts (#602).
        if (current.usedSelectionRead) {
            val node = current.target.node; val refreshed = current.target.isCurrent() && node.refresh()
            return selectionSaveStillAgrees(refreshed, refreshed && node.isLearningProtected(), refreshed && node.isShowingHintText, if (refreshed) node.text?.toString() else null, current.text)
        }
        if (current.sent || current.signal?.trigger == NEXT_TAKE || current.endedByNextTake) return true
        // After a reconnect only a verified Send or the editor itself showing the text as held is evidence (r7 #3).
        // After a reconnect or an event the guard could not chain, only the editor showing the text as held counts: a
        // gone editor is no evidence (Antigravity 2c25d159).
        val strict = current.reconnected || current.chainUnsure
        if (!current.target.isCurrent()) return !strict
        val node = current.target.node
        if (!node.refresh()) return !strict
        // A field that became protected after the reconnect or the confirm is never learned from (r7 #2).
        if (node.isLearningProtected()) return false
        val text = AccessibilityInsertionRules.foldSpaces(node.text?.toString().orEmpty())
        // Android can report the hint as the text of an empty field (r8 #3): neither counts after a reconnect.
        if (current.reconnected || current.chainUnsure) return !node.isShowingHintText && text.isNotEmpty() && text == current.text
        return text == current.text || text.isEmpty() || node.isShowingHintText
    }

    /** The watch's state at expiry, by the flags the code holds (see onSelection for what finishes a candidate). */
    private fun expiryReason(): String {
        val current = watch ?: return "deadline_passed"
        val state = when {
            current.deciding && current.job?.isActive == true -> "handed_off_job_active"
            current.deciding -> "handed_off_job_done"
            current.candidate == null -> "no_candidate"
            else -> "candidate_not_finished claims=${current.claims} lastSelection=${current.lastSelectionCheck}"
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
        const val NO_INPUT = WATCH_NO_INPUT
        const val SELECTION_READ_DELAY_MS = 50L
        const val WATCH_MS = 20_000L
        // The latest a quiet window can move the deadline to, from arming.
        const val MAX_WATCH_MS = 30_000L
        // Quiet windows (see scheduleSettle).
        const val CARET_SETTLE_MS = 1_500L
        const val QUIET_MS = 3_000L
        const val COMPOSING_QUIET_MS = 5_000L
        const val SETTLE_MARGIN_MS = 200L
        // A keyboard that finished with no restart on the field by then has gone (WhatsApp restarts within about 1 s).
        const val DEPART_WAIT_MS = 1_500L
        // Leaving the field or the deadline right after an edit is a half-typed word, not a finish.
        const val MIN_QUIET_BEFORE_LEAVE_MS = 600L
        // How long a claim may take to read the editor before the watch's own deadline would refuse it.
        const val CLAIM_HOLD_MS = 3_000L
        // How often a confirmed fix waiting its turn at the judge checks again before its hold may end.
        const val JUDGE_TURN_RECHECK_MS = 1_000L
        const val MAX_CLAIMS = 2
        const val SEND = "send"
        const val CARET_LEFT = "caret_left"
        const val QUIET = "quiet"
        const val NEXT_TAKE = "next_dictation"
        const val LEFT_FIELD = "left_field"
        const val DEADLINE = "deadline"
        // The judge's whole budget plus margin for the language check and the save.
        const val SEND_CHECK_WAIT_MS = 1_000L
        // Text events that may wait for an earlier source read before coalescing or failing closed on overflow.
        const val MAX_QUEUED_EVENTS = 64
        // How long a save waits for the clear event of an editor already read empty: well past the 50 ms timeout.
        const val CLEAR_ARRIVAL_WAIT_MS = 500L
        const val CONFIRMED_HOLD_MS = com.envi.wispr.dictionary.DICTIONARY_EDIT_BUDGET_MS + 2_000L
        val sourceSlot = SourceSlot()
    }
}

/** Sentinel generation when a watch waits for an input session bind or restart (#602). */
internal const val WATCH_NO_INPUT = -1L

internal data class SelectionCoords(val generation: Long, val start: Int, val end: Int, val composingStart: Int, val composingEnd: Int)

internal sealed interface SelectionNodeRead {
    data object Protected : SelectionNodeRead; data object ShowingHint : SelectionNodeRead
    data object RangeOrUnknown : SelectionNodeRead; data object Unavailable : SelectionNodeRead
    data class CollapsedText(val text: String, val caret: Int) : SelectionNodeRead
}

internal sealed interface SelectionReadAction {
    data object Ignore : SelectionReadAction
    data class Cancel(val reason: String) : SelectionReadAction
    data class Apply(val after: String, val caret: Int) : SelectionReadAction
}

/** Off main: reads text and collapsed selection together from one refreshed private copy of [node] (#602). */
internal fun selectionReadNodeText(node: AccessibilityNodeInfo, authorized: () -> Boolean): SelectionNodeRead {
    val copy = AccessibilityNodeInfo.obtain(node)
    return try {
        if (!authorized() || !copy.refresh() || !authorized()) return SelectionNodeRead.Unavailable
        if (copy.isLearningProtected()) return SelectionNodeRead.Protected
        if (!copy.isEditable || copy.windowId != node.windowId || copy.packageName?.toString() != node.packageName?.toString()) return SelectionNodeRead.Unavailable
        if (copy.isShowingHintText) return SelectionNodeRead.ShowingHint
        val folded = copy.text?.toString()?.let(AccessibilityInsertionRules::foldSpaces) ?: return SelectionNodeRead.Unavailable
        val selStart = copy.textSelectionStart; val selEnd = copy.textSelectionEnd
        if (selStart < 0 || selStart != selEnd || selStart > folded.length) SelectionNodeRead.RangeOrUnknown else SelectionNodeRead.CollapsedText(folded, selStart)
    } finally { copy.recycle() }
}

/** Pure decision on main for a selection-triggered pinned-node read (#602). */
internal fun selectionFallbackStep(
    watchActive: Boolean, targetCurrent: Boolean, sawTextEvent: Boolean, queuedEventsEmpty: Boolean,
    awaitingSession: Boolean, selectionIsRange: Boolean, generationMatches: Boolean, sequenceMatches: Boolean,
    expired: Boolean, read: SelectionNodeRead, currentText: String, maxFieldChars: Int,
): SelectionReadAction {
    if (!watchActive || sawTextEvent || !queuedEventsEmpty || awaitingSession || selectionIsRange || !generationMatches || !sequenceMatches) return SelectionReadAction.Ignore
    if (!targetCurrent) return SelectionReadAction.Cancel("target_not_current")
    if (expired) return SelectionReadAction.Cancel("deadline_passed")
    return when (read) {
        SelectionNodeRead.Protected -> SelectionReadAction.Cancel("protected_field")
        SelectionNodeRead.ShowingHint -> SelectionReadAction.Cancel("field_cleared_before_fix")
        SelectionNodeRead.RangeOrUnknown, SelectionNodeRead.Unavailable -> SelectionReadAction.Ignore
        is SelectionNodeRead.CollapsedText -> when {
            read.text.isEmpty() -> SelectionReadAction.Cancel("field_cleared_before_fix")
            read.text.length > maxFieldChars -> SelectionReadAction.Cancel("field_over_limit")
            read.text == currentText -> SelectionReadAction.Ignore
            else -> SelectionReadAction.Apply(read.text, read.caret)
        }
    }
}

/** Unconditional refreshed-node save check for selection-snapshot claims (#602), ahead of `sent` and `NEXT_TAKE`. */
internal fun selectionSaveStillAgrees(refreshed: Boolean, protectedField: Boolean, showingHint: Boolean, rawText: String?, known: String): Boolean =
    refreshed && !protectedField && !showingHint && AccessibilityInsertionRules.foldSpaces(rawText.orEmpty()).let { it.isNotEmpty() && it == known }

/** Whether a keyboard finish deferred behind a flushed selection read still owns the watch (#602). */
internal fun shouldApplyDeferredInputFinish(sameWatch: Boolean, deciding: Boolean, currentGeneration: Long, liveGeneration: Long, pendingGeneration: Long?): Boolean =
    sameWatch && !deciding && currentGeneration == liveGeneration && pendingGeneration == null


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
 * Off main: the pinned editor, read fresh through a private copy, is unprotected, not showing its hint, and shows exactly
 * [known]. Ties a finish to the watched field itself, not to whichever field the keyboard last edited.
 */
internal fun pinnedEditorShowsText(node: AccessibilityNodeInfo, known: String): Boolean {
    val copy = AccessibilityNodeInfo.obtain(node)
    return try {
        copy.refresh() && !copy.isLearningProtected() && editorShowsText(copy.isShowingHintText, copy.text?.toString(), known)
    } finally {
        copy.recycle()
    }
}

internal fun editorShowsText(showingHint: Boolean, fieldText: String?, known: String): Boolean =
    !showingHint && known.isNotEmpty() && fieldText != null && AccessibilityInsertionRules.foldSpaces(fieldText) == known

/** Off main: the pinned editor no longer refreshes (its view is gone: the screen holding it closed). */
internal fun pinnedEditorClosed(node: AccessibilityNodeInfo): Boolean {
    val copy = AccessibilityNodeInfo.obtain(node)
    return try { !copy.refresh() } finally { copy.recycle() }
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
    /** The event range (from, added, removed) this change stands for, as [trackRegion] takes it. */
    fun range(): Triple<Int, Int, Int> = Triple(start, end + delta - start, end - start)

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

        /** The smallest single change that turns [before] into [after]: common start, then common end. */
        fun between(before: String, after: String): TextChange {
            val prefix = before.commonPrefixWith(after).length
            val suffix = before.substring(prefix).commonSuffixWith(after.substring(prefix)).length
            return TextChange(prefix, before.length - suffix, after.length - before.length, after, after.isEmpty())
        }

        private fun wordPart(char: Char): Boolean = FinishedEditCandidate.wordPart(char)
    }
}

/**
 * Where the dictated words stand in the field: [start, end), and where the last change to them ended ([editStart],
 * [editEnd], -1 before any), so typing that continues an edit at the region's edge joins it.
 */
/**
 * The dictated word a fix replaced, and what its span [start, end) of the field reads now ([text], possibly empty while
 * the word is retyped). A candidate only when [text] passes the candidate checks.
 */
internal data class FixAnchor(val original: String, val context: String, val start: Int, val end: Int, val text: String) {
    constructor(candidate: FinishedEditCandidate) :
        this(candidate.original, candidate.context, candidate.start, candidate.end, candidate.replacement)

    fun candidate(): FinishedEditCandidate? = FinishedEditCandidate.withReplacement(original, context, text, start)
}

internal data class DictatedRegion(val start: Int, val end: Int, val editStart: Int = -1, val editEnd: Int = -1)

/** A region that lost track of the text: every candidate from it is refused. */
internal val UNKNOWN_REGION = DictatedRegion(-1, -1)

/**
 * Where [region] of [before] stands in [after]. The change is the event's own range when it agrees with its texts and is
 * not a whole-buffer replace (Compose and WebView report those), else the smallest change between the texts. A change
 * belongs to the dictated words when it overlaps them, joins a word to them, or adds word characters at their end where
 * a word ends or where the last edit of them ended (a word deleted, then retyped). Anything else is outside: before them
 * it moves them, after them it leaves them. A space or punctuation typed at their end is outside, so words typed after
 * the dictation never join it. A clear empties them.
 */
internal fun trackRegion(before: String, after: String, range: Triple<Int, Int, Int>?, region: DictatedRegion): DictatedRegion {
    // A region that no longer fits the text it is applied to is unknown from here on: the candidate refuses it
    // (region_unknown) instead of reading past the text (Codex review p1 #1).
    if (region.start < 0 || region.start > region.end || region.end > before.length) return UNKNOWN_REGION
    if (after.isEmpty()) return DictatedRegion(0, 0, 0, 0)
    val fromEvent = range?.let { (from, added, removed) -> TextChange.fromEvent(before, after, from, added, removed) }
    val wholeBuffer = range != null && range.first == 0 && range.third == before.length && range.second == after.length
    val change = fromEvent?.takeUnless { wholeBuffer || it.emptied } ?: TextChange.between(before, after)
    val inserted = after.substring(change.start, change.end + change.delta)
    val overlaps = change.start < region.end && change.end > region.start
    val wordEndsHere = region.end > region.start && FinishedEditCandidate.wordPart(before[region.end - 1])
    // Typing on at the region's end joins it when it continues a word there (or the user's own last edit there). A space
    // or punctuation ends the dictated words: what follows is the next part of the sentence. The one exception is a
    // region the user emptied (a backspaced " Visprize" with its leading space): its retyping, space first, is the fix
    // (Antigravity v2 1A).
    val emptiedByEdit = region.start == region.end && region.end == region.editEnd
    // The user's own last edit ended at the region's end with a space or punctuation after words ("WisprEyes " typed
    // over "Visprize "): the next word is new text, not part of the fix (Codex review p3 #3). After a deletion, or when
    // the region holds no word yet, typing on continues the edit.
    val endsWithTypedSeparator = region.editEnd > region.editStart && !wordEndsHere &&
        (region.start until region.end).any { FinishedEditCandidate.wordPart(before[it]) }
    val continuesEdit = region.end == region.editEnd && !endsWithTypedSeparator
    val atEnd = change.start == region.end && inserted.isNotEmpty() &&
        (FinishedEditCandidate.wordPart(inserted.first()) && (wordEndsHere || continuesEdit) || emptiedByEdit)
    val atStart = change.end == region.start && inserted.lastOrNull()?.let(FinishedEditCandidate::wordPart) == true &&
        region.start == region.editStart
    val joins = inserted.isEmpty() && change.start < change.end && !overlaps && change.touches(region.start, region.end)
    if (overlaps || atEnd || atStart || joins) {
        val end = change.end + change.delta
        return DictatedRegion(minOf(region.start, change.start), maxOf(region.end + change.delta, end), change.start, end)
    }
    if (change.end > region.start) return region
    fun moved(position: Int) = if (position >= change.end) position + change.delta else position
    return DictatedRegion(region.start + change.delta, region.end + change.delta, moved(region.editStart), moved(region.editEnd))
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

/**
 * Process-wide single-flight gate for off-main `AccessibilityEvent.getSource(0)` IPCs.
 *
 * Each acquisition returns a unique [Lease] token; [release] succeeds only while that exact lease is
 * still the active holder, preventing a destroyed service instance's late completion callback from
 * clearing a newer instance's active read. Callers encountering a busy slot register a cancellable
 * [Waiter] via [onFree] instead of dropping the new watch or aborting on the first text event.
 */
internal class SourceSlot {
    class Lease internal constructor(val owner: Any)

    class Waiter internal constructor(
        private val queue: ConcurrentLinkedQueue<Waiter>,
        private val action: () -> Unit,
    ) {
        private val done = AtomicBoolean(false)
        val isDone: Boolean get() = done.get()

        internal fun fire() {
            if (done.compareAndSet(false, true)) action()
        }

        fun cancel() {
            if (done.compareAndSet(false, true)) queue.remove(this)
        }
    }

    private val active = AtomicReference<Lease?>(null)
    private val waiters = ConcurrentLinkedQueue<Waiter>()

    /** Acquires the single in-flight slot for [owner], or null when another read holds it. */
    fun tryAcquire(owner: Any): Lease? {
        val lease = Lease(owner)
        return if (active.compareAndSet(null, lease)) lease else null
    }

    /**
     * Upgrades a legacy `compareAndSet(false, true)` acquisition on the main thread (used by `readNext`)
     * into a unique [Lease] owned by [owner] so only this read can release it.
     */
    fun promoteLegacy(owner: Any): Lease {
        val lease = Lease(owner)
        if (active.compareAndSet(LEGACY_LEASE, lease)) return lease
        active.compareAndSet(null, lease)
        return lease
    }

    /**
     * Releases the slot ONLY if [lease] is still the active holder. Returns true when released and
     * notifies waiting watches; returns false without touching the active holder on stale releases.
     */
    fun release(lease: Lease): Boolean {
        if (!active.compareAndSet(lease, null)) return false
        notifyWaiters()
        return true
    }

    fun isBusy(): Boolean = active.get() != null
    fun isHeldBy(owner: Any): Boolean = active.get()?.owner === owner

    /** Registers a one-shot cancellable waiter invoked once the slot transitions to free. */
    fun onFree(action: () -> Unit): Waiter {
        val waiter = Waiter(waiters, action)
        waiters.add(waiter)
        if (active.get() == null) notifyWaiters()
        return waiter
    }

    private fun notifyWaiters() {
        while (active.get() == null) {
            val waiter = waiters.poll() ?: return
            waiter.fire()
        }
    }

    // Compatibility shims for callers sharing the same single-flight gate via boolean CAS.
    fun get(): Boolean = isBusy()

    fun compareAndSet(expect: Boolean, update: Boolean): Boolean = when {
        !expect && update -> active.compareAndSet(null, LEGACY_LEASE)
        expect && !update -> active.compareAndSet(LEGACY_LEASE, null).also { if (it) notifyWaiters() }
        else -> (active.get() != null) == expect
    }

    fun set(value: Boolean) {
        if (!value) {
            // Never allow an unowned set(false) to clear a token-owned Lease.
            if (active.compareAndSet(LEGACY_LEASE, null)) notifyWaiters()
        } else {
            active.compareAndSet(null, LEGACY_LEASE)
        }
    }

    private companion object {
        val LEGACY_LEASE = Lease(Any())
    }
}

/**
 * When a fix is already finished by the next dictation (`nextTake`), a boundary edit from that take
 * (e.g., Casual mode replacing a trailing period or space, or appending/prepending text beside the
 * fixed word) must not falsely revert [claimed] when the effective change neither touches [claimed]'s
 * span nor alters its text or word boundaries. A real edit or undo touching [claimed] returns null.
 */
internal fun shiftPreservedFix(
    claimed: FinishedEditCandidate,
    before: String,
    change: TextChange,
): FinishedEditCandidate? {
    fun shiftRange(effective: TextChange): Pair<Int, Int>? {
        if (effective.touches(claimed.start, claimed.end)) return null
        val shift = if (effective.end <= claimed.start) effective.delta else 0
        return (claimed.start + shift) to (claimed.end + shift)
    }
    val (start, end) = if (change.start == 0 && change.end == before.length) {
        // Whole-buffer replacements can be ambiguous around repeated words (e.g. deleting the first
        // copy of "WisprEyes WisprEyes"): require both prefix-first (rightmost) and suffix-first
        // (leftmost) minimal diffs to leave the claimed span untouched and map it identically.
        val rightmost = shiftRange(TextChange.between(before, change.after)) ?: return null
        val suffix = before.commonSuffixWith(change.after).length
        val prefix = before.substring(0, before.length - suffix)
            .commonPrefixWith(change.after.substring(0, change.after.length - suffix)).length
        val leftChange = TextChange.fromEvent(
            before,
            change.after,
            prefix,
            added = change.after.length - suffix - prefix,
            removed = before.length - suffix - prefix,
        ) ?: return null
        val leftmost = shiftRange(leftChange) ?: return null
        if (leftmost != rightmost) return null
        rightmost
    } else {
        shiftRange(change) ?: return null
    }
    if (start < 0 || end > change.after.length) return null
    if (change.after.substring(start, end) != claimed.replacement) return null
    if (start > 0 && FinishedEditCandidate.wordPart(change.after[start - 1])) return null
    if (end < change.after.length && FinishedEditCandidate.wordPart(change.after[end])) return null
    return FinishedEditCandidate(
        claimed.original, claimed.replacement, claimed.context,
        start, end, claimed.heardStart, claimed.heardEnd,
    )
}

/** Snapshot of one queued text-change step used when compacting an overflowing burst. */
internal data class CoalescedTextEvent(
    val rawBefore: String,
    val rawAfter: String,
    val fromIndex: Int,
    val addedCount: Int,
    val removedCount: Int,
    val className: String?,
    val protectedEvent: Boolean,
    val mergedCount: Int = 1,
)

internal const val MAX_COALESCED_PER_SLOT = 64

/**
 * Merges two consecutive queued text-change steps into one chained step ONLY when both are
 * unprotected, non-delegated, same-widget, non-clearing, non-whole-buffer edits that either form a
 * continuous deletion run or edit within a single contiguous word without crossing whitespace or
 * punctuation boundaries. Returns null whenever coalescing would risk losing a clear, protection
 * signal, or word/region boundary.
 */
internal fun coalesceBurstSteps(
    first: CoalescedTextEvent,
    second: CoalescedTextEvent,
    delegated: Boolean,
    maxMergedPerSlot: Int = MAX_COALESCED_PER_SLOT,
): CoalescedTextEvent? {
    if (delegated || first.protectedEvent || second.protectedEvent) return null
    if (first.className != second.className) return null
    if (first.mergedCount + second.mergedCount > maxMergedPerSlot) return null
    val before1 = AccessibilityInsertionRules.foldSpaces(first.rawBefore)
    val after1 = AccessibilityInsertionRules.foldSpaces(first.rawAfter)
    val before2 = AccessibilityInsertionRules.foldSpaces(second.rawBefore)
    val after2 = AccessibilityInsertionRules.foldSpaces(second.rawAfter)
    if (before1.isEmpty() || after1.isEmpty() || before2.isEmpty() || after2.isEmpty()) return null
    if (after1 != before2 || after2.length > FinishedEditCandidate.MAX_FIELD_CHARS) return null
    val c1 = TextChange.fromEvent(before1, after1, first.fromIndex, first.addedCount, first.removedCount) ?: return null
    val c2 = TextChange.fromEvent(before2, after2, second.fromIndex, second.addedCount, second.removedCount) ?: return null
    if (c1.emptied || c2.emptied) return null
    // Whole-buffer replacements do not localize the edit span.
    if (c1.start == 0 && c1.end == before1.length && first.addedCount == after1.length) return null
    if (c2.start == 0 && c2.end == before2.length && second.addedCount == after2.length) return null

    val c1NewEnd = c1.end + c1.delta
    val c2NewEnd = c2.end + c2.delta
    val ins1 = after1.substring(c1.start, c1NewEnd)
    val ins2 = after2.substring(c2.start, c2NewEnd)

    val mergedRange: Triple<Int, Int, Int>? = when {
        // Continuous leftward backspace run, optionally followed by retyping a word ending at the same point.
        ins1.isEmpty() && c2.end == c1.start && ins2.all(FinishedEditCandidate::wordPart) ->
            Triple(c2.start, c2NewEnd - c2.start, c1.end - c2.start)
        // Continuous forward-delete run at the same cursor, optionally followed by replacing with a word.
        ins1.isEmpty() && c2.start == c1.start && ins2.all(FinishedEditCandidate::wordPart) ->
            Triple(c1.start, c2NewEnd - c2.start, (c1.end - c1.start) + (c2.end - c2.start))
        // Contiguous single-word typing, replacement, or composing update with no separator crossed.
        c2.start in c1.start..c1NewEnd && c2.end in c1.start..c1NewEnd &&
            ins1.all(FinishedEditCandidate::wordPart) && ins2.all(FinishedEditCandidate::wordPart) ->
            Triple(c1.start, (c1NewEnd - c1.start) + c2.delta, c1.end - c1.start)
        else -> null
    }
    val (from, added, removed) = mergedRange ?: return null
    val combinedFolded = TextChange.fromEvent(before1, after2, from, added, removed) ?: return null
    if (combinedFolded.emptied) return null
    if (TextChange.fromEvent(first.rawBefore, second.rawAfter, from, added, removed) == null) return null
    return CoalescedTextEvent(
        rawBefore = first.rawBefore,
        rawAfter = second.rawAfter,
        fromIndex = from,
        addedCount = added,
        removedCount = removed,
        className = second.className,
        protectedEvent = false,
        mergedCount = first.mergedCount + second.mergedCount,
    )
}

/**
 * Appends [incoming] to [queue] up to [maxSize]. When at capacity, tries coalescing [incoming] with
 * the tail, then scans backward for one compactable adjacent pair inside [queue] before failing closed.
 */
internal fun <T> enqueueWithBurstCompaction(
    queue: ArrayDeque<T>,
    incoming: T,
    maxSize: Int,
    tryMerge: (T, T) -> T?,
): Boolean {
    if (queue.size < maxSize) {
        queue.addLast(incoming)
        return true
    }
    if (queue.isEmpty()) return false
    val tailMerged = tryMerge(queue.last(), incoming)
    if (tailMerged != null) {
        queue[queue.lastIndex] = tailMerged
        return true
    }
    for (i in queue.lastIndex - 1 downTo 0) {
        val merged = tryMerge(queue[i], queue[i + 1])
        if (merged != null) {
            queue[i] = merged
            queue.removeAt(i + 1)
            queue.addLast(incoming)
            return true
        }
    }
    return false
}
