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
        val armedAt: Long,
        val deadline: Long,
    ) {
        var eventRevision = 0
        var text: String = insertion.text
        var candidate: FinishedEditCandidate? = null
        var editTime = armedAt
        var hadOverlappingComposition = false
        var firstCaretOutside: Int? = null
        var deciding = false
        var claimed = false
        var job: Job? = null
    }

    @Volatile private var watch: Observation? = null
    private val expire = Runnable { cancel(expiryReason()) }
    private var sourceReadInFlight = false

    fun arm(insertion: ObservedInsertion, target: DictionaryEditTarget, inputGeneration: Long) {
        cancel("new insertion")
        if (sourceSlot.get()) { note("Not watching: an earlier field read is still running"); return }
        val now = SystemClock.uptimeMillis()
        watch = Observation(insertion, target, inputGeneration, now, now + WATCH_MS)
        main.postAtTime(expire, now + WATCH_MS)
        setListening(true)
        note("Watching edits fieldChars=${insertion.text.length} insertedChars=${insertion.end - insertion.start}")
    }

    /** Ends the watch. [reason] is a fixed phrase with counts only, never field text, so a tester can see where it stopped. */
    fun cancel(reason: String) {
        val current = watch ?: return
        watch = null
        if (!current.claimed) note("Stopped watching: $reason")
        if (!current.claimed) current.job?.cancel()
        main.removeCallbacks(expire)
        setListening(false)
    }

    fun inputSessionChanged() = cancel("the field's input session changed")

    fun onTextChanged(event: AccessibilityEvent) {
        val current = watch ?: return
        if (event.eventTime < current.armedAt || event.windowId != current.target.node.windowId ||
            event.packageName?.toString() != current.target.node.packageName?.toString()
        ) return
        if (current.deciding) {
            cancel("a text change arrived in the same window after the fix was handed to the check")
            return
        }
        val revision = ++current.eventRevision
        if (sourceReadInFlight || !sourceSlot.compareAndSet(false, true)) {
            // A potentially relevant edit during a wait can break the before/after chain.
            cancel("a text change arrived while an earlier one was still being read")
            return
        }
        sourceReadInFlight = true
        val snapshot = AccessibilityEvent(event)
        sourceScope.launch {
            try {
                fun authorized() = watch === current && DictionaryConsent.allowed && SystemClock.uptimeMillis() < current.deadline
                if (!authorized()) { main.post { sourceReadInFlight = false }; return@launch }
                val source = runCatching { snapshot.getSource(0) }.getOrNull()
                // Another known field provides no edit evidence. A lost original source cannot
                // continue a previous candidate chain in a delegated Notes editor.
                val sameNode = source != null && (source == current.target.node || source == current.target.eventHost)
                val eventProtected = snapshot.isPassword ||
                    (android.os.Build.VERSION.SDK_INT >= 34 && snapshot.isAccessibilityDataSensitive)
                val protected = sameNode && (eventProtected || checkNotNull(source).isLearningProtected())
                val isTarget = sameNode && !protected && authorized() && current.target.acceptsSource(checkNotNull(source), ::authorized)
                if (protected || current.target.eventHost != null && (source == null || sameNode && !isTarget)) {
                    val why = when {
                        protected -> "the field is protected"
                        source == null -> "the changed field could not be read"
                        else -> "the dictated field could no longer be verified"
                    }
                    main.post { sourceReadInFlight = false; if (watch === current) cancel(why) }
                    return@launch
                }
                val read = if (isTarget && authorized()) {
                    val before = snapshot.beforeText?.toString()
                    val after = snapshot.text.singleOrNull()?.toString()
                    if (before != null && after != null && authorized() && current.target.matchesBodyText(after)) before to after else null
                } else null
                main.post { accept(current, revision, isTarget, snapshot.eventTime, read) }
            } catch (_: Exception) {
                main.post { accept(current, revision, true, 0, null) }
            }
        }.invokeOnCompletion { sourceSlot.set(false) }
    }

    private fun accept(current: Observation, revision: Int, isTarget: Boolean, eventTime: Long, read: Pair<String, String>?) {
        sourceReadInFlight = false
        if (watch !== current || revision != current.eventRevision) return
        if (!current.target.isCurrent()) { cancel("the dictated field is no longer current"); return }
        if (!isTarget) return
        val why = when {
            SystemClock.uptimeMillis() >= current.deadline -> "the watch window ended"
            read == null -> "the change's text was missing or did not match the field"
            read.first != current.text -> "the change did not follow from the last known text (beforeChars=${read.first.length} knownChars=${current.text.length})"
            read.second.length > FinishedEditCandidate.MAX_FIELD_CHARS -> "the field is too long"
            else -> null
        }
        if (why != null || read == null) {
            cancel(why ?: "the change's text was missing or did not match the field")
            return
        }
        current.text = read.second
        current.candidate = FinishedEditCandidate.from(current.insertion, current.text)
        current.candidate.let { note(if (it == null) "Edit seen: not yet a fix the app can learn" else "Edit seen: fix of originalChars=${it.original.length} replacementChars=${it.replacement.length}") }
        current.editTime = eventTime
        current.hadOverlappingComposition = false
        current.firstCaretOutside = null
    }

    fun onSelection(generation: Long, oldStart: Int, oldEnd: Int, start: Int, end: Int, composingStart: Int, composingEnd: Int) {
        val current = watch ?: return
        val why = when {
            generation != current.inputGeneration -> "the keyboard session changed"
            !current.target.isCurrent() -> "the dictated field is no longer current"
            SystemClock.uptimeMillis() >= current.deadline -> "the watch window ended"
            else -> null
        }
        if (why != null) {
            cancel(why)
            return
        }
        val candidate = current.candidate ?: return
        if (current.deciding) return
        if (sourceReadInFlight || SystemClock.uptimeMillis() <= current.editTime) return
        if (candidate.overlaps(composingStart, composingEnd)) {
            current.hadOverlappingComposition = true
            current.firstCaretOutside = null
            return
        }
        val validSelection = start in 0..current.text.length && end in start..current.text.length
        if (!validSelection) return
        val composingBoundsKnown = (composingStart == -1 && composingEnd == -1) ||
            (composingStart in 0..current.text.length && composingEnd in composingStart..current.text.length)
        if (!composingBoundsKnown) return
        val caretOutside = composingStart == -1 && start == end && start !in candidate.start..candidate.end
        val corroborated = caretOutside && oldStart == oldEnd &&
            current.firstCaretOutside == oldStart && start != oldStart
        if (!current.hadOverlappingComposition && !corroborated) {
            current.firstCaretOutside = start.takeIf {
                caretOutside && oldStart == oldEnd && oldStart in candidate.start..candidate.end
            }
            return
        }
        current.deciding = true
        current.job = onFinished(candidate) {
            fun eligible() = watch === current && DictionaryConsent.allowed &&
                current.target.isCurrent() && SystemClock.uptimeMillis() < current.deadline
            val verify = current.target.verifyForSave
            if (!eligible() || (verify != null && !withContext(Dispatchers.IO) {
                    runCatching { verify { watch === current && DictionaryConsent.allowed && SystemClock.uptimeMillis() < current.deadline } }.getOrDefault(false)
                }) || !eligible()) {
                false
            } else {
                current.claimed = true
                cancel("claimed for saving")
                true
            }
        }
    }

    private fun expiryReason(): String {
        val current = watch ?: return "the watch window ended"
        val candidate = current.candidate
        return when {
            current.deciding && current.job?.isActive == true -> "the watch window ended while the fix was being checked"
            current.deciding -> "the watch window ended after the fix check finished without learning"
            candidate == null -> "the watch window ended with no learnable fix remaining"
            current.hadOverlappingComposition -> "the watch window ended without a qualifying completion signal after the keyboard composed over the fixed word"
            else -> "the watch window ended without a qualifying completion signal (a cursor move from inside the fixed word to outside it, then a second move to a different place outside it)"
        }
    }

    private fun note(message: String) = DebugLogger.log(TAG, message)

    private companion object {
        const val TAG = "DictionaryEdit"
        const val WATCH_MS = 20_000L
        val sourceSlot = AtomicBoolean(false)
    }
}


internal fun AccessibilityNodeInfo.isLearningProtected(): Boolean =
    PasswordFieldRule.isPasswordField(this) || (android.os.Build.VERSION.SDK_INT >= 34 && isAccessibilityDataSensitive)
