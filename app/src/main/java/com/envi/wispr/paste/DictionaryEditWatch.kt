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
    private val onFinished: (FinishedEditCandidate, suspend () -> Boolean) -> Job,
) {
    private class Observation(
        val insertion: ObservedInsertion,
        val target: DictionaryEditTarget,
        val inputGeneration: Long,
        val takeId: String,
        val armedAt: Long,
        val deadline: Long,
    ) {
        var eventRevision = 0
        var text: String = insertion.text
        var candidate: FinishedEditCandidate? = null
        var editTime = armedAt
        var hadOverlappingComposition = false
        var firstCaretOutside: Int? = null
        val earlyRejections = HashSet<String>()
        var lastSelectionCheck = "none"
        var deciding = false
        var claimed = false
        var job: Job? = null
    }

    @Volatile private var watch: Observation? = null
    private val expire = Runnable { cancel(expiryReason()) }
    private var sourceReadInFlight = false

    fun arm(insertion: ObservedInsertion, target: DictionaryEditTarget, inputGeneration: Long, takeId: String) {
        cancel("replaced_by_new_insertion")
        if (sourceSlot.get()) { DebugLogger.log(TAG, "Not watching: check=source_slot_busy", takeId); return }
        val now = SystemClock.uptimeMillis()
        val observation = Observation(insertion, target, inputGeneration, takeId, now, now + WATCH_MS)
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
        if (!current.claimed) note(current, "Stopped watching: check=$check")
        if (!current.claimed) current.job?.cancel()
        main.removeCallbacks(expire)
        setListening(false)
    }

    fun inputSessionChanged() = cancel("input_session_changed")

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
        if (current.deciding) {
            cancel("text_event_in_window_after_handoff")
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
                        else -> before to after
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
        current.job = onFinished(candidate) {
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
                current.claimed = true
                cancel("claimed")
                true
            }
        }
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
        const val WATCH_MS = 20_000L
        val sourceSlot = AtomicBoolean(false)
    }
}


internal fun AccessibilityNodeInfo.isLearningProtected(): Boolean =
    PasswordFieldRule.isPasswordField(this) || (android.os.Build.VERSION.SDK_INT >= 34 && isAccessibilityDataSensitive)
