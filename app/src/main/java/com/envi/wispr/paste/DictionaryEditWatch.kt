package com.envi.wispr.paste

import android.os.Handler
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.envi.wispr.dictionary.FinishedEditCandidate
import com.envi.wispr.dictionary.ObservedInsertion
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Main-thread ownership of one post-insertion observation. Source resolution alone runs off main. */
internal class DictionaryEditWatch(
    private val main: Handler,
    private val sourceScope: CoroutineScope,
    private val setListening: (Boolean) -> Unit,
    private val onFinished: (FinishedEditCandidate, () -> Boolean) -> Job,
) {
    private class Observation(
        val insertion: ObservedInsertion,
        val target: AccessibilityNodeInfo,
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

    private var watch: Observation? = null
    private val expire = Runnable { cancel() }
    private var sourceReadInFlight = false

    fun arm(insertion: ObservedInsertion, target: AccessibilityNodeInfo, inputGeneration: Long) {
        cancel()
        if (sourceSlot.get()) return
        val now = SystemClock.uptimeMillis()
        watch = Observation(insertion, target, inputGeneration, now, now + WATCH_MS)
        main.postAtTime(expire, now + WATCH_MS)
        setListening(true)
    }

    fun cancel() {
        val current = watch ?: return
        watch = null
        if (!current.claimed) current.job?.cancel()
        main.removeCallbacks(expire)
        setListening(false)
    }

    fun inputSessionChanged() = cancel()

    fun onTextChanged(event: AccessibilityEvent) {
        val current = watch ?: return
        if (event.eventTime < current.armedAt || event.windowId != current.target.windowId ||
            event.packageName?.toString() != current.target.packageName?.toString()
        ) return
        if (current.deciding) {
            cancel()
            return
        }
        val revision = ++current.eventRevision
        if (sourceReadInFlight || !sourceSlot.compareAndSet(false, true)) {
            // A potentially relevant edit during a wait can break the before/after chain.
            cancel()
            return
        }
        sourceReadInFlight = true
        val snapshot = AccessibilityEvent(event)
        sourceScope.launch {
            try {
                val source = runCatching { snapshot.getSource(0) }.getOrNull()
                val isTarget = source?.isFocused == true && source == current.target
                val read = if (isTarget) {
                    val before = snapshot.beforeText?.toString()
                    val after = snapshot.text.singleOrNull()?.toString()
                    if (before != null && after != null) before to after else null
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
        if (!isTarget) return
        if (SystemClock.uptimeMillis() >= current.deadline || read == null || read.first != current.text ||
            read.second.length > FinishedEditCandidate.MAX_FIELD_CHARS
        ) {
            cancel()
            return
        }
        current.text = read.second
        current.candidate = FinishedEditCandidate.from(current.insertion, current.text)
        current.editTime = eventTime
        current.hadOverlappingComposition = false
        current.firstCaretOutside = null
    }

    fun onSelection(generation: Long, oldStart: Int, oldEnd: Int, start: Int, end: Int, composingStart: Int, composingEnd: Int) {
        val current = watch ?: return
        if (generation != current.inputGeneration || SystemClock.uptimeMillis() >= current.deadline) {
            cancel()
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
            if (watch !== current || SystemClock.uptimeMillis() >= current.deadline) {
                false
            } else {
                current.claimed = true
                cancel()
                true
            }
        }
    }

    private companion object {
        const val WATCH_MS = 20_000L
        val sourceSlot = AtomicBoolean(false)
    }
}
