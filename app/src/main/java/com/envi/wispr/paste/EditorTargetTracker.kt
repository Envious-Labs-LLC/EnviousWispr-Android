package com.envi.wispr.paste

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.envi.wispr.debug.DebugLogger
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** The remembered editor's app and password flag, for the bubble only (#523); content-free. */
internal data class FieldTraits(val packageName: String, val passwordField: Boolean)

/**
 * The one rule for an editor the service may write into: editable, holding input focus, visible, and admitted
 * ([OwnFieldAdmission]). Answers the first check that fails, as a fixed code for the pin's log line, or null.
 */
internal object EditorRule {
    const val NOT_FOCUSED = "not_focused"

    fun rejection(editable: Boolean, focused: Boolean, visible: Boolean, admitted: Boolean): String? = when {
        !editable -> "not_editable"
        !focused -> NOT_FOCUSED
        !visible -> "not_visible"
        !admitted -> "not_admitted"
        else -> null
    }
}

/**
 * Whether a take that started with its editor briefly unfocused may pin that editor when it reports focus again
 * (#589, Telegram). [late]: the focus came back after the wait's deadline. [sameField]: the newly focused editor is the
 * very node the wait remembered, in the same window. [alreadyPinned]: something else pinned meanwhile. [rejection]:
 * the full editor rule plus window focus, read at the event, `"ok"` when it passes. Answers `"ok"` or why not.
 */
/**
 * What holds input focus in the remembered editor's window when the pin checks it (#589). [PARKED]: a node that is not
 * an editor (Telegram parks focus on its chat view during the blink, S26 build 343); [OTHER]: a different editor.
 */
internal enum class RefocusFocus { UNKNOWN, NONE, PARKED, SAME, OTHER }

/** What the pin does with an editor that failed on focus alone (#589). */
internal enum class RefocusStart { CHECK_NOW, ARM, DECLINE }

/**
 * The editor is back: check it now. Nothing focused, or focus parked on a node that is not an editor: wait for the
 * editor's own focus event. Another editor, or an unread window: no wait. A parked wait pins only once the move onto
 * the parked node is proved to be the blink ([parkedMoveIsBlink]).
 */
internal fun refocusStart(eligible: Boolean, focus: RefocusFocus): RefocusStart = when {
    !eligible -> RefocusStart.DECLINE
    focus == RefocusFocus.SAME -> RefocusStart.CHECK_NOW
    focus == RefocusFocus.NONE || focus == RefocusFocus.PARKED -> RefocusStart.ARM
    else -> RefocusStart.DECLINE
}

/**
 * The blink's proof (#589, Codex reviews n1 and n2): focus moved onto the parked node no more than [evidenceMs] before
 * the pin, by the focus event's own time, which may be delivered after the pin (events are batched 50 ms). A move
 * older than that is a control the user went to on purpose: that wait never pins.
 */
internal fun parkedMoveIsBlink(movedAtUptimeMs: Long, pinAtUptimeMs: Long, evidenceMs: Long): Boolean =
    movedAtUptimeMs <= pinAtUptimeMs && pinAtUptimeMs - movedAtUptimeMs <= evidenceMs

/** Which node the last delivered focus event named, as the pin sees it (#589). */
internal enum class LastFocus { PARKED_NODE, WAITED_EDITOR, OTHER }

/**
 * A parked wait's proof at the pin. The parked node's own event, delivered before the pin, proves the blink when it is
 * recent ([parkedMoveIsBlink]). Telegram's park is never delivered (coalesced, S26 build 344), so the waited editor's
 * own event is the last one; then the proof is the keyboard pipe ([pipeLiveAtUptimeMs], from
 * [EditorInputSession.lastLiveAt]): input for the editor's app was still live at the pin or ended within [evidenceMs]
 * before it. A move the user made earlier ends that input when it happens, so its focus event, delivered or not,
 * cannot pass for the blink (Codex review p1). A parked event arriving in the wait is checked again
 * ([EditorTargetTracker.rememberEditableTarget]). Anything else is a move the pin cannot explain: no proof.
 */
internal fun parkedProvedAtPin(
    last: LastFocus, lastAtUptimeMs: Long, pinAtUptimeMs: Long, evidenceMs: Long, pipeLiveAtUptimeMs: Long?,
): Boolean = when (last) {
    LastFocus.PARKED_NODE -> parkedMoveIsBlink(lastAtUptimeMs, pinAtUptimeMs, evidenceMs)
    LastFocus.WAITED_EDITOR -> pipeLiveAtUptimeMs != null && pipeLiveAtUptimeMs <= pinAtUptimeMs &&
        pinAtUptimeMs - pipeLiveAtUptimeMs <= evidenceMs
    LastFocus.OTHER -> false
}

/**
 * A window took input focus during a refocus wait (Codex review q1): it ends the wait unless it is the waited editor's
 * own window, our own launcher window, or no window at all (the launch's brief gap). A window whose app cannot be
 * read ends it too.
 */
internal fun refocusWindowMoved(focusedWindowId: Int?, waitWindowId: Int, focusedPackage: String?, ownPackage: String): Boolean = when {
    focusedWindowId == null || focusedWindowId == waitWindowId -> false
    focusedPackage == ownPackage -> false
    else -> true
}

internal fun refocusAdoption(late: Boolean, sameField: Boolean, alreadyPinned: Boolean, rejection: String, proved: Boolean = true): String = when {
    late -> "late"
    !sameField -> "other_field"
    alreadyPinned -> "already_pinned"
    // Every check passed but the parked move was never shown to be the blink: no pin.
    rejection == "ok" && !proved -> "parked_unproved"
    else -> rejection
}

/**
 * The blocking half of the bubble's field check ([EditorTargetTracker.fieldProbe]): run it OFF the main thread.
 * [windows] is the check's one window-list read, reused for every window-focus question but the last.
 */
internal fun interface FieldProbe {
    fun probe(discover: Boolean, windows: List<AccessibilityWindowInfo>): FieldAdoption
}

/** The main-thread half: applies what [FieldProbe] read, unless the remembered editor changed meanwhile. */
internal fun interface FieldAdoption {
    fun adopt(): FieldProbeOutcome
}

/** What adopting a probe's answer did. */
internal sealed interface FieldProbeOutcome {
    /** The remembered editor changed while the probe ran; nothing was applied. */
    data object Stale : FieldProbeOutcome

    /** The focused field's key, or null when no editor is focused. */
    data class Current(val key: Any?) : FieldProbeOutcome
}

/** What adopting a probe's candidate editor does, on main. Owner: [fieldAdoptionStep]. */
internal enum class FieldAdoptionStep { STALE, ADOPT, NO_FIELD }

/**
 * Does a window hold input focus right now without consulting `AccessibilityCache` (#592)?
 *
 * `AccessibilityService.windows` reads `AccessibilityCache` first, and that cache is invalidated by
 * window events delivered on the service's main thread, so a split-screen pane switch whose event is
 * still queued on main leaves cached reads answering `true` for the departed pane. `clearCache()`
 * alone does not close the race: `AccessibilityBubbleHost` reads `service.windows` off main, and an
 * in-flight `getWindowsOnAllDisplays` started before `clearCache()` can repopulate the cache with its
 * older snapshot (`AccessibilityCache.clear` leaves `mValidWindowCacheTimeStamp` unchanged).
 *
 * `setCacheEnabled(false)` (API 33, our `minSdk`) disables and clears the cache across the connection
 * during [focusedWhileUncached] (one `IAccessibilityServiceConnection.getWindows()` call to
 * `system_server`), and `finally` restores the prior state. Concurrent off-main readers
 * (`AccessibilityBubbleHost`, `DictionaryEditWatch`) simply fall through to live IPC during that single
 * call, and main-thread insertion verification runs after `finally` has re-enabled the cache. Fails
 * closed (`false`) if disabling the cache returns `false` or throws.
 */
internal fun uncachedWindowFocused(
    isCacheEnabled: () -> Boolean,
    setCacheEnabled: (Boolean) -> Boolean,
    focusedWhileUncached: () -> Boolean,
): Boolean {
    val wasEnabled = try {
        isCacheEnabled()
    } catch (_: Exception) {
        return false
    }
    return try {
        setCacheEnabled(false) && focusedWhileUncached()
    } catch (_: Exception) {
        false
    } finally {
        if (wasEnabled) {
            runCatching { setCacheEnabled(true) }
        }
    }
}

/**
 * The adoption decision (#561). [epochCurrent]: the remembered editor is still the one the probe copied.
 * [candidateAdmitted]: null when the probe found no editor, else whether the candidate (the refreshed
 * remembered editor or a discovered one) still passes [OwnFieldAdmission] read ON MAIN, so a field of our
 * own withdrawn while the probe ran is never adopted on the worker's earlier answer.
 */
internal fun fieldAdoptionStep(epochCurrent: Boolean, candidateAdmitted: Boolean?): FieldAdoptionStep = when {
    !epochCurrent -> FieldAdoptionStep.STALE
    candidateAdmitted == true -> FieldAdoptionStep.ADOPT
    else -> FieldAdoptionStep.NO_FIELD
}

/** Whether [node] still carries the pinned editor's identity: its package, window, class, and view id when it had one. */
internal fun nodeMatchesPin(node: AccessibilityNodeInfo, pinnedPackage: String, windowId: Int, className: String, viewId: String?): Boolean {
    if (node.packageName?.toString() != pinnedPackage) return false
    if (node.windowId != windowId) return false
    if (node.className?.toString().orEmpty() != className) return false
    return viewId == null || node.viewIdResourceName == viewId
}

/**
 * The direct refresh of an editor pinned through the late pin's discovery (#603), whose window gives no root to read:
 * the exact saved node is refreshed (the same refresh the normal path makes first) and must still be visible, editable,
 * focused and the pinned identity. Null when it may be used, else a content-free code. Never searches for another node.
 */
internal fun refreshDiscoveredNode(
    node: AccessibilityNodeInfo,
    pinnedPackage: String,
    windowId: Int,
    className: String,
    viewId: String?,
): String? = when {
    !node.refresh() -> "refresh_failed"
    !node.isVisibleToUser -> "not_visible"
    !node.isEditable -> "not_editable"
    !node.isFocused -> EditorRule.NOT_FOCUSED
    !nodeMatchesPin(node, pinnedPackage, windowId, className, viewId) -> "identity_changed"
    else -> null
}

/**
 * Which editor a dictation aims at (#217): the editor the user last focused (remembered), and the editor a
 * take pinned (the one its words go to). Both the pin and the floating bubble ask this one owner the same
 * question, which editor is focused in the window that holds input focus, so they cannot disagree.
 *
 * Every call runs on the service's main thread, except the blocking half of the bubble's check
 * ([fieldProbe]) and the late pin's probe ([probeFocusedEditor], #603), which run off main and touch none of this state. The node copies this holds are its
 * own: it recycles them, and a caller reads the pinned editor only through [withPinnedNode] and the three
 * read-only properties.
 */
internal class EditorTargetTracker(
    private val service: AccessibilityService,
    /** A take that started unpinned pinned its editor when focus returned (#589): told on main, once per adoption. */
    private val onLatePin: (LatePin) -> Unit = {},
    private val onFieldObserved: (FieldTraits?) -> Unit = {},
) {

    private companion object {
        const val PIN_OK = "ok"
        /**
         * How long the editor has to take focus back after the launch blink (#589). Telegram returns it in about 70 ms
         * on some takes and about 650 ms on others, with its window focused again at once (S26 builds 344 and 345).
         */
        const val REFOCUS_WAIT_MS = 1_500L
        /**
         * How recent a focus move onto a non-editor must be to count as the blink, not the user's own move (#589). The
         * blink starts when the start window opens, moments before the pin (S26: the editor back 72 ms after the pin);
         * a person cannot move focus and then press the side button and have its window open within this (Codex n4).
         */
        const val PARKED_EVIDENCE_MS = 250L
        /**
         * How long a late pin probe's answer waits on main before it is judged (#603): two of the service's 50 ms event
         * batches (`notificationTimeout`), so a focus or window event from before the probe's sample is delivered first.
         */
        const val LATE_PIN_SETTLE_MS = 100L
        const val TAG = "PasteService"
    }

    private data class TargetSnapshot(
        val node: AccessibilityNodeInfo,
        val packageName: String,
        val windowId: Int,
        val className: String,
        val viewId: String?,
        val capturedAtMs: Long,
        val notesHost: AccessibilityNodeInfo? = null,
        val continuity: NotesPin? = null,
    )

    private data class TargetToken(
        val node: AccessibilityNodeInfo,
        val packageName: String,
        val windowId: Int,
        val className: String,
        val viewId: String?,
        val notes: NotesPin?,
        /** The app's own logical id for the editor at pin time, when it sets one; read by the probe only (#602). */
        val uniqueId: String? = null,
        /** Pinned when focus returned, not at the take's start (#589): every read of it needs its window focused. */
        val late: Boolean = false,
        /**
         * The take-start evidence of a pin made through the late pin's discovery, in a window that gave no root (#603):
         * every read refreshes this exact node and nothing else ([refreshDiscoveredNode]), every read before a write
         * proves the field again against this evidence ([latePinFieldEvidence]); no sibling refocus. Always [late].
         */
        val discoveredField: LatePinEvidence? = null,
    ) {
        val discovered: Boolean get() = discoveredField != null
    }

    /** The search for the focused editor (#603): found, or a focused window whose root Android did not give, or neither. */
    private sealed interface FocusedSearch {
        val found: TargetSnapshot? get() = (this as? Found)?.target

        class Found(val target: TargetSnapshot) : FocusedSearch

        class MissingRoot(val windowId: Int) : FocusedSearch

        data object None : FocusedSearch
    }

    /**
     * What the take's start knew when it armed a late pin discovery (#603), read on main with no accessibility call:
     * the focus-event revision, the keyboard pipe's session if input was started on it, and that session's description
     * of its field ([FieldFingerprint]).
     */
    private class LatePinEvidence(
        val focusRevision: Int,
        val pipe: EditorInputSession.Captured?,
        val fingerprint: FieldFingerprint?,
    )

    private data class NotesPin(
        val host: AccessibilityNodeInfo,
        val session: EditorInputSession,
        val captured: EditorInputSession.Captured,
    ) {
        @Volatile var departed = false
        var dispatched = false
    }

    private data class FieldKey(val windowId: Int, val node: Int)

    /**
     * Bumped by EVERY write of [lastTarget], so the bubble's off-main probe can tell that the editor it
     * copied is no longer the remembered one ([fieldProbe]). Main thread only, like the target itself.
     */
    private var targetEpoch = 0
    private var lastTarget: TargetSnapshot? = null
        set(value) {
            field = value
            targetEpoch++
        }
    // A delegated body is a live offer only. History can still recover the last ordinary editor.
    private var notesOffer: TargetSnapshot? = null
    private val offeredTarget: TargetSnapshot? get() = notesOffer ?: lastTarget
    private var pinnedTarget: TargetToken? = null

    /** A take's start found its editor briefly unfocused (#589); the editor's own copy and the wait's deadline. */
    /**
     * A wait for the editor to regain focus. [parked]: the non-editor focus sat on at the pin, or null when nothing
     * was focused; [proved] is false for a parked wait until its move is shown to be the blink.
     */
    private class RefocusWait(
        val node: AccessibilityNodeInfo,
        val windowId: Int,
        val startedMs: Long,
        val pinAtUptimeMs: Long,
        val parked: AccessibilityNodeInfo?,
        var proved: Boolean,
    )
    private var refocusWait: RefocusWait? = null

    /** The node the last delivered focus event named, editor or not, and that event's time (uptime), #589. */
    private var lastFocusNode: AccessibilityNodeInfo? = null
    private var lastFocusAtUptimeMs = 0L

    /** Bumped by every delivered focus event of an app the service searches, whether or not it carries a source (#603). */
    private var focusRevision = 0

    /**
     * The one thread a late pin probe blocks on (#603). One worker at most; it exits after a few idle seconds, so
     * nothing is resident at idle (`architecture-rules.md` RULE: no-idle-cost). Shut down at [close].
     */
    private val discoveryExecutor = ThreadPoolExecutor(0, 1, 5L, TimeUnit.SECONDS, LinkedBlockingQueue()) { runnable ->
        Thread(runnable, "LatePinProbe").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val latePinDiscovery = LatePinDiscovery<AccessibilityNodeInfo, LatePinEvidence>(
        background = { discoveryExecutor.execute(it) },
        mainAfter = { runnable, delayMs -> mainHandler.postDelayed(runnable, delayMs) },
        now = SystemClock::elapsedRealtime,
        budgetMs = REFOCUS_WAIT_MS,
        settleMs = LATE_PIN_SETTLE_MS,
        probe = ::probeFocusedEditor,
        adopt = ::adoptDiscovered,
        release = AccessibilityNodeInfo::recycle,
        log = { DebugLogger.log(TAG, it) },
    )

    val notesConnection: EditorInputSession.Captured? get() = pinnedTarget?.notes?.captured

    /** The pinned editor's package, or null when nothing is pinned. */
    val pinnedPackage: String? get() = pinnedTarget?.packageName

    /** The pin was made when focus returned, not at the take's start (#589): every read of it needs its window focused. */
    val pinnedLate: Boolean get() = pinnedTarget?.late == true

    /**
     * The pinned editor's window holds input focus right now, read uncached from `system_server` (#592);
     * false when nothing is pinned. Latches departure for a Notes pin so a lost Notes window cannot rearm.
     */
    fun pinnedWindowFocused(): Boolean {
        val target = pinnedTarget ?: return false
        val focused = isInFocusedWindowUncached(target.windowId)
        if (!focused) target.notes?.departed = true
        return focused
    }

    /** The pinned editor's window, or null when nothing is pinned. */
    val pinnedWindowId: Int? get() = pinnedTarget?.windowId

    /** The accessibility view id of the pinned editor, or null when nothing is pinned or it has none. */
    val pinnedViewId: String? get() = pinnedTarget?.viewId

    /** Copy only the already pinned identity. The edit observer must not refresh the node here. */
    fun pinnedObservationTarget(): DictionaryEditTarget? {
        val node = pinnedTarget?.node ?: return null
        if (node.isLearningProtected()) return null
        val copy = AccessibilityNodeInfo.obtain(node)
        val proof = pinnedTarget?.notes ?: return DictionaryEditTarget(copy, { true }, { source, _ -> source.isFocused })
        val host = AccessibilityNodeInfo.obtain(proof.host)
        fun bodyStillCurrent(authorized: () -> Boolean): Boolean =
            !proof.departed && authorized() && host.refresh() && !host.isLearningProtected() && host.isFocused && authorized() && copy.refresh() && authorized() && copy.getParent(0) == host &&
                copy.isEditable && !copy.isLearningProtected() && authorized() && host.window?.isFocused == true
        val evidenceBody = AccessibilityNodeInfo.obtain(copy)
        val evidenceHost = AccessibilityNodeInfo.obtain(host)
        return DictionaryEditTarget(copy,
            { notesSessionLive(proof) },
            { source, authorized ->
                // Notes emits keyboard edits from the focus holder. Only its original editable
                // body supplies the corroborating text, after both identities are checked.
                !proof.departed && proof.session.generation == proof.captured.generation &&
                    (source == evidenceBody || source == evidenceHost) && authorized() && evidenceHost.refresh() &&
                    !evidenceHost.isLearningProtected() && evidenceHost.isFocused && authorized() && evidenceHost.window?.isFocused == true &&
                    authorized() && evidenceBody.refresh() && evidenceBody.isEditable && !evidenceBody.isLearningProtected() &&
                    authorized() && evidenceBody.getParent(0) == evidenceHost
            },
            eventHost = evidenceHost,
            verifyForSave = ::bodyStillCurrent,
            matchesBodyText = { after -> evidenceBody.text?.toString() == after },
        )
    }

    /** True when the event named a new editable target and it was remembered. */
    fun rememberEditableTarget(event: AccessibilityEvent): Boolean {
        val eventPackage = event.packageName?.toString().orEmpty()
        if (!OwnFieldAdmission.searches(service.packageName, eventPackage)) return false
        // Counted before the source is read: a window that gives no root can give no event source either (#603).
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED) focusRevision++

        val source = event.source ?: return false
        try {
            val focusEvent = event.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED
            if (focusEvent) {
                lastFocusNode?.recycle()
                // Only the latest move counts: a move onto an editor replaces an earlier park (Codex review n3).
                lastFocusNode = AccessibilityNodeInfo.obtain(source)
                lastFocusAtUptimeMs = event.eventTime
            }
            refocusWait?.let { wait ->
                val waitedNode = source.windowId == wait.windowId && source == wait.node
                // The parked node's own focus event, delivered after the pin, proves (or not) that the move was the blink.
                val parkedEvent = wait.parked != null && source.windowId == wait.windowId && source == wait.parked
                when {
                    !focusEvent || waitedNode -> Unit
                    parkedEvent && parkedMoveIsBlink(event.eventTime, wait.pinAtUptimeMs, PARKED_EVIDENCE_MS) -> {
                        if (!wait.proved) DebugLogger.log(TAG, "Pin refocus wait proved: check=parked_blink agoMs=${wait.pinAtUptimeMs - event.eventTime}")
                        wait.proved = true
                    }
                    // Any other node taking focus during a refocus wait is a move, even a control that is not an editor
                    // (Codex review m10): the wait ends before the editor filter below can drop that event.
                    else -> {
                        DebugLogger.log(TAG, "Pin refocus wait ended: check=${if (parkedEvent) "parked_not_blink" else "focus_moved"}")
                        endRefocusWait()
                    }
                }
            }
            // A raw Notes body click has no proof that the body owns this keyboard session.
            if (eventPackage == SamsungNotesBody.PACKAGE && !source.isFocused) return false
            val shouldTrack = source.isEditable &&
                OwnFieldAdmission.accepts(service.packageName, eventPackage, source.viewIdResourceName) &&
                (source.isFocused ||
                    event.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED ||
                    event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED)
            if (!shouldTrack) return false

            val snapshot = TargetSnapshot(
                node = AccessibilityNodeInfo.obtain(source),
                packageName = eventPackage,
                windowId = source.windowId,
                className = source.className?.toString().orEmpty(),
                viewId = source.viewIdResourceName,
                capturedAtMs = SystemClock.elapsedRealtime(),
            )
            clearTarget()
            lastTarget = snapshot
            notifyObservedField()
            DebugLogger.debug(
                TAG,
                "Remembered editable target package=${snapshot.packageName} " +
                    "window=${snapshot.windowId} class=${source.className}",
            )
            adoptRefocus(snapshot)
            return true
        } finally {
            source.recycle()
        }
    }

    /**
     * Pins the editor this dictation should return to, and NAMES its own outcome.
     *
     * A Boolean here was read by the caller as "no editor was focused", which is only one of the two
     * ways this declines. Refusing while an insertion is still pending is a dictation started on top
     * of another one, and the words of the second are the ones at risk; classifying it as the
     * ordinary no-editor case suppressed the only sentence that user would have seen. The type is
     * the fix rather than a second matcher at the call site: a new exit here has to say which it is
     * (`workflow-process.md` RULE: enumerate-from-the-producer-not-from-the-findings).
     *
     * [insertionPending] is the insertion runner's answer, read by the service on main: the one state
     * of another owner the pin depends on (#217).
     */
    fun pinTarget(insertionPending: Boolean): DictationTargetPin {
        if (insertionPending) return DictationTargetPin.INSERTION_BUSY
        endRefocusWait()
        latePinDiscovery.end()
        pinnedTarget?.let { existing ->
            if (existing.notes == null && existing.node.refresh() && (editorRejection(existing.node) == null) && isInFocusedWindow(existing.windowId)) {
                return DictationTargetPin.PINNED
            }
            clearPinnedTarget()
        }

        // The window-focus check matches the bubble's revalidation: a remembered editor in the app the user
        // just left keeps its own focus flag, so node focus alone would pin the departed field and the
        // words would land there. Only reuse a target whose window still owns input focus; otherwise
        // rediscover the one that does (Codex review, BUG 1, 2026-09-13).
        notesOffer?.let { offer ->
            val result = pinResolvedTarget(offer, "original")
            if (result == DictationTargetPin.PINNED || isInFocusedWindow(offer.windowId)) return result
        }
        var target = lastTarget
        val startedMs = SystemClock.elapsedRealtime()
        val lastRejection = target?.let(::rememberedRejection) ?: "none"
        if (lastRejection != PIN_OK) {
            // A shortcut can start before the bubble worker publishes its first offer. The existing
            // focused-window lookup can recognize Notes with bounded direct-child reads.
            var searchedNotes = false
            // Content-free codes from these same reads, logged when nothing is pinned (#589: Gmail and Telegram
            // started from the side button found no editor while the bubble's start found one).
            val trace = StringBuilder()
            val search = findFocusedEditableTarget({ service.windows }, ::isInFocusedWindow, trace = trace) { root ->
                if (root.packageName == SamsungNotesBody.PACKAGE) searchedNotes = true
            }
            target = search.found
            if (target == null) {
                DebugLogger.log(
                    TAG,
                    "Pin search found no editor last=$lastRejection search=[$trace] " +
                        "elapsedMs=${SystemClock.elapsedRealtime() - startedMs}",
                )
            }
            if (target?.notesHost != null) return pinResolvedTarget(target, "original")
            if (target == null && searchedNotes) {
                return DictationTargetPin.NO_TARGET
            }
            if (target == null && lastRejection == EditorRule.NOT_FOCUSED) {
                lastTarget?.takeIf(::armRefocusWait)?.let { return pinResolvedTarget(it, "refocused") }
            }
            // The focused window gave no root (#603): the take starts unpinned and asks Android for its focused node
            // off main; the answer may pin it late. Never beside a refocus wait, which already owns this take's pin.
            if (search is FocusedSearch.MissingRoot && refocusWait == null) armLatePinDiscovery(search.windowId)
            clearTarget()
            lastTarget = target
            notifyObservedField()
        }
        target ?: return DictationTargetPin.NO_TARGET
        return pinResolvedTarget(target, "original")
    }

    /**
     * Pins an editor for a History recovery insertion (#17).
     *
     * Unlike [pinTarget], EnviousWispr itself is usually in the foreground when the user taps
     * Insert from History, so a live focused field in another app exists only in multi-window mode.
     * Check for a currently focused external editor first; otherwise reuse the last remembered
     * external editor without discarding it, so returning to that app lets the runner insert.
     */
    fun pinTargetForRecovery(insertionPending: Boolean): DictationTargetPin {
        // Refuse if an insertion is pending OR a live dictation already owns the pin, so History
        // recovery can never steal or clear an active dictation's destination.
        if (insertionPending || pinnedTarget != null) return DictationTargetPin.INSERTION_BUSY
        val liveExternal = runCatching {
            findFocusedEditableTarget()?.takeIf {
                OwnFieldAdmission.accepts(service.packageName, it.packageName, it.viewId) &&
                    isInFocusedWindow(it.windowId)
            }
        }.getOrNull()
        val target = if (liveExternal != null) {
            clearTarget()
            lastTarget = liveExternal
            notifyObservedField()
            liveExternal
        } else {
            lastTarget?.takeIf { OwnFieldAdmission.accepts(service.packageName, it.packageName, it.viewId) }
        } ?: return DictationTargetPin.NO_TARGET
        return pinResolvedTarget(target, "recovery")
    }

    private fun pinResolvedTarget(target: TargetSnapshot, role: String, discovered: LatePinEvidence? = null): DictationTargetPin {
        val notes = target.notesHost?.let { host ->
            val session = service.inputMethod as? EditorInputSession ?: return DictationTargetPin.NO_TARGET
            val captured = session.capture() ?: return DictationTargetPin.NO_TARGET
            if (captured.packageName != SamsungNotesBody.PACKAGE || !notesTextMode(session) ||
                currentNotesBody(target) == null || !session.isLive(captured) ||
                target.continuity?.let { !notesSessionLive(it) } == true
            ) return DictationTargetPin.NO_TARGET
            NotesPin(AccessibilityNodeInfo.obtain(host), session, captured).also {
                notesOffer = target.copy(continuity = it)
                targetEpoch++
            }
        }
        pinnedTarget = TargetToken(
            node = AccessibilityNodeInfo.obtain(target.node),
            packageName = target.packageName,
            windowId = target.windowId,
            className = target.className,
            viewId = target.viewId,
            notes = notes,
            uniqueId = runCatching { target.node.uniqueId }.getOrNull(),
            late = role == "refocused",
            discoveredField = discovered?.takeIf { role == "refocused" },
        )
        editorProbesLogged.clear()
        DebugLogger.log(TAG, "Pinned $role editor package=${target.packageName} window=${target.windowId} discovered=${discovered != null}")
        return DictationTargetPin.PINNED
    }

    /**
     * The remembered editor's key for the bubble's hide-until-the-next-field, or null when nothing is
     * remembered.
     */
    fun rememberedFieldKey(): Any? = offeredTarget?.let(::fieldKey)

    /**
     * What the bubble's visibility decision needs to know about the remembered editor (#523): its app and
     * whether it is a password box. Read right after the field was remembered or refreshed. A node that can
     * no longer be read counts as not a password box, so the bubble fails toward showing.
     */
    fun rememberedFieldTraits(): FieldTraits? = offeredTarget?.let { target ->
        FieldTraits(
            packageName = target.packageName,
            passwordField = runCatching { PasswordFieldRule.isPasswordField(target.node) }.getOrDefault(false),
        )
    }

    /**
     * The bubble's question (#217): is the remembered editor still focused? When it is not, and the probe is
     * asked to discover, look for the editor that IS focused right now and adopt it. Discovery is one window
     * traversal, so the bubble asks for it only on the rare events.
     *
     * Split in two so its accessibility calls leave the main thread (#561: `findFocus` here froze the phone
     * in an ANR). This half runs on main and only copies the remembered editor, so the refresh off main never
     * touches a node main reads. [FieldProbe.probe] makes every blocking call, on any thread, and reads or
     * writes nothing of this tracker. [FieldAdoption.adopt], back on main, applies the answer only while the
     * remembered editor is still the one copied here: any change in between (a newer focus, a pin, a close)
     * bumps [targetEpoch] and the answer is [FieldProbeOutcome.Stale], so an old answer can never overwrite a
     * newer field. A still-focused editor's refreshed copy replaces the remembered one; a discovered editor
     * replaces it too; a failed discovery keeps it. Either candidate is re-admitted on main first
     * ([fieldAdoptionStep]).
     */
    fun fieldProbe(): FieldProbe {
        val epoch = targetEpoch
        val remembered = offeredTarget?.let {
            it.copy(node = AccessibilityNodeInfo.obtain(it.node), notesHost = it.notesHost?.let(AccessibilityNodeInfo::obtain))
        }
        return FieldProbe { discover, windows ->
            val inSnapshotFocus = { windowId: Int -> windows.any { it.id == windowId && it.isFocused } }
            val stillFocused = remembered != null &&
                runCatching {
                    inSnapshotFocus(remembered.windowId) &&
                        (if (remembered.notesHost != null) {
                            currentNotesBody(remembered) != null
                        } else remembered.node.refresh() && (editorRejection(remembered.node) == null)) &&
                        isInFocusedWindow(remembered.windowId)
                }.getOrDefault(false)
            // Still focused: the refreshed copy goes to main to replace the remembered node, so the traits read
            // from it (a box toggled to a password box) are as fresh as a refresh on main used to leave them.
            val refreshed = remembered?.takeIf { stillFocused }
            if (!stillFocused) remembered?.node?.recycle()
            var found: TargetSnapshot? = null
            if (!stillFocused && discover) {
                // One fresh window-focus read confirms a discovered editor; the traversal itself used the snapshot.
                found = runCatching {
                    findFocusedEditableTarget({ windows }, inSnapshotFocus).found?.let { candidate ->
                        if (isInFocusedWindow(candidate.windowId)) {
                            candidate
                        } else {
                            candidate.node.recycle()
                            null
                        }
                    }
                }.getOrNull()
                // Content-free: counts and booleans only (`kotlin-patterns.md` RULE: no-content-in-diagnostics).
                DebugLogger.debug(TAG, "Bubble discovery found=${found != null} windows=${windows.size}")
            }
            FieldAdoption { adoptFieldProbe(epoch, refreshed ?: found) }
        }
    }

    private fun adoptFieldProbe(epoch: Int, candidate: TargetSnapshot?): FieldProbeOutcome {
        val admitted = candidate?.let {
            OwnFieldAdmission.accepts(service.packageName, it.packageName, it.viewId) &&
                (it.continuity == null || notesSessionLive(it.continuity))
        }
        return when (fieldAdoptionStep(epochCurrent = epoch == targetEpoch, candidateAdmitted = admitted)) {
            FieldAdoptionStep.STALE -> {
                candidate?.node?.recycle()
                FieldProbeOutcome.Stale
            }
            FieldAdoptionStep.NO_FIELD -> {
                // A failed discovery, or a candidate withdrawn meanwhile, keeps the remembered editor.
                candidate?.node?.recycle()
                if (notesOffer != null) {
                    notesOffer = null
                    targetEpoch++
                    onFieldObserved(null)
                }
                FieldProbeOutcome.Current(null)
            }
            FieldAdoptionStep.ADOPT -> {
                val adopted = checkNotNull(candidate)
                if (adopted.notesHost != null) {
                    notesOffer = adopted
                    targetEpoch++
                } else {
                    clearTarget()
                    lastTarget = adopted
                }
                notifyObservedField()
                FieldProbeOutcome.Current(fieldKey(adopted))
            }
        }
    }

    /**
     * Runs [block] against the pinned editor if one is pinned and present right now, else returns null.
     *
     * Uses the exact copied node captured before dictation. Metadata alone is ambiguous for Compose
     * editors where several fields can have no view ID. Samsung can invalidate that copied object
     * while a temporary Activity is above the editor; in that case reacquire only a focused node whose
     * framework identity is equal to the originally pinned node.
     */
    fun <T> withPinnedNode(requireWindowFocus: Boolean = false, block: (AccessibilityNodeInfo) -> T): T? {
        val expected = pinnedTarget ?: return null
        expected.notes?.let { proof ->
            val body = runCatching {
                if (!notesPinLive() || !proof.host.refresh()) null
                else SamsungNotesBody.find(proof.host, pinned = expected.node)?.takeIf { notesPinLive() }
            }.getOrNull()
            // Notes repaints its virtual children after a commit. An inconclusive read may be
            // retried against the exact same node. Session/window departure is latched separately.
            return body?.let(block)
        }
        // A late pin never had the start's window-focus proof, so every read, the paste fallback included, asks again
        // (Codex review m12: the editor keeps its own focus flag in a window that lost input focus).
        if ((requireWindowFocus || expected.late) && !isInFocusedWindow(expected.windowId)) return null
        // A pin discovered in a window that gives no root (#603) proves the exact saved node by refreshing it, before
        // any root is looked up: the root may stay null for the whole take, and no other node may stand in for it.
        // Every read that leads to a write (the ones asking for window focus) also proves the field again: the session
        // the take started with is still live and the refreshed node still matches its description. A verification
        // read after the write skips that proof, since writing may restart the session; it still refreshes the node.
        expected.discoveredField?.let { field ->
            val refusal = refreshDiscoveredNode(expected.node, expected.packageName, expected.windowId, expected.className, expected.viewId)
                ?: if (requireWindowFocus) discoveredFieldRefusal(field, expected.node) else null
            refusal?.let {
                probeEditor("discovered_$it")
                return null
            }
            return block(expected.node)
        }
        val pinnedWindowRoot = findPinnedWindowRoot(expected) ?: run {
            probeEditor("root_missing")
            return null
        }
        var reacquiredNode: AccessibilityNodeInfo? = null
        try {
            val originalRefreshed = expected.node.refresh()
            val originalReady = originalRefreshed &&
                expected.node.isVisibleToUser && expected.node.isEditable &&
                expected.node.isFocused && matchesPinnedTarget(expected.node, expected)
            val node = if (originalReady) {
                expected.node
            } else {
                pinnedWindowRoot.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.also {
                    reacquiredNode = it
                } ?: run {
                    probeEditor(EditorProbe.code(originalRefreshed, expected.node, null, expected))
                    return null
                }
            }
            if (node.isVisibleToUser && node.isEditable && node.isFocused &&
                matchesPinnedTarget(node, expected) &&
                (node === expected.node || node == expected.node)
            ) {
                if (node !== expected.node) {
                    DebugLogger.debug(TAG, "Reacquired the pinned editor after its node became stale")
                }
                return block(node)
            }
            probeEditor(EditorProbe.code(originalRefreshed, expected.node, node, expected))
            return null
        } finally {
            reacquiredNode?.recycle()
            pinnedWindowRoot.recycle()
        }
    }

    /**
     * Gives input focus back to the pinned editor, ONCE, when a SIBLING field in the same focused window
     * holds it (#201). Every guard must pass before `ACTION_FOCUS` is sent, and any guard that does not
     * (or throws) answers [RefocusResult.DECLINED] having sent nothing:
     * - the pin exists, its window is found and HAS input focus (`findPinnedWindowRoot` alone finds an
     *   unfocused window, so the focus check is here; another app on top is never touched);
     * - the pinned node refreshes, is visible, editable and focusable, matches the pin, is not already
     *   focused, and advertises `ACTION_FOCUS`;
     * - the window's input-focused node is a DIFFERENT editable node (a sibling holds focus, not "nothing").
     * Never changes text and never moves focus across windows.
     */
    fun refocusPinnedNode(): RefocusResult {
        val expected = pinnedTarget ?: return RefocusResult.DECLINED
        if (expected.notes != null) return RefocusResult.DECLINED
        // A discovered pin (#603) has no root to prove a sibling holds focus, so focus is never pulled for it.
        if (expected.discovered) return RefocusResult.DECLINED
        val pinnedNode = expected.node
        var windowRoot: AccessibilityNodeInfo? = null
        var sibling: AccessibilityNodeInfo? = null
        try {
            val refusal = RefocusGuards.firstRefusal(
                windowFocused = { isInFocusedWindow(expected.windowId) },
                windowFound = {
                    windowRoot = findPinnedWindowRoot(expected)
                    windowRoot != null
                },
                pinRefreshed = { pinnedNode.refresh() },
                pinUsable = {
                    pinnedNode.isVisibleToUser && pinnedNode.isEditable && pinnedNode.isFocusable &&
                        !pinnedNode.isFocused && matchesPinnedTarget(pinnedNode, expected)
                },
                advertisesFocus = { pinnedNode.actionList.any { it.id == AccessibilityNodeInfo.ACTION_FOCUS } },
                siblingHoldsFocus = {
                    sibling = windowRoot?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    sibling?.let { it.isEditable && it != pinnedNode } == true
                },
            )
            refusal?.let { probeEditor("refocus_declined=${it.name.lowercase()}") }
            if (refusal != null) return RefocusResult.DECLINED
        } catch (error: Exception) {
            probeEditor("refocus_declined=threw")
            return RefocusResult.DECLINED
        } finally {
            sibling?.recycle()
            windowRoot?.recycle()
        }
        // Asked again right before the action, uncached (#592): a pane switch whose window event is still queued on
        // main must not let ACTION_FOCUS pull focus in the departed pane (Codex m15, m16).
        if (!isInFocusedWindowUncached(expected.windowId)) return RefocusResult.DECLINED
        // The one focus action. A throw here may have moved focus, so it is its own result.
        return try {
            if (pinnedNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) RefocusResult.ACCEPTED else RefocusResult.REJECTED
        } catch (error: Exception) {
            RefocusResult.THREW
        }
    }

    /** The editor probes logged for the current pin, so a take's 21 retries log each distinct shape once (#602, #605). */
    private val editorProbesLogged = HashSet<String>()

    private fun probeEditor(code: String) {
        if (editorProbesLogged.add(code)) DebugLogger.log(TAG, "Editor probe: $code")
    }

    private object EditorProbe {
        /** Content-free: flags and identity matches only, never text (#602, #605 diagnostics). */
        fun code(oldRefreshed: Boolean, old: AccessibilityNodeInfo, candidate: AccessibilityNodeInfo?, token: TargetToken): String {
            val oldState = "old=[refresh=$oldRefreshed visible=${old.isVisibleToUser} editable=${old.isEditable} focused=${old.isFocused}]"
            candidate ?: return "$oldState candidate=none"
            fun match(pinned: String?, seen: String?) = when {
                pinned == null && seen == null -> "absent"
                pinned == seen -> "match"
                pinned == null -> "pin_absent"
                seen == null -> "seen_absent"
                else -> "mismatch"
            }
            return "$oldState candidate=[editable=${candidate.isEditable} visible=${candidate.isVisibleToUser} " +
                "focused=${candidate.isFocused} equal=${candidate == token.node} " +
                "samePackage=${candidate.packageName?.toString() == token.packageName} sameWindow=${candidate.windowId == token.windowId} " +
                "sameClass=${candidate.className?.toString().orEmpty() == token.className} " +
                "viewId=${match(token.viewId, candidate.viewIdResourceName)} uniqueId=${match(token.uniqueId, candidate.uniqueId)}]"
        }
    }

    private fun currentNotesBody(offer: TargetSnapshot): AccessibilityNodeInfo? {
        val host = offer.notesHost ?: return null
        if (!host.refresh() || !isInFocusedWindow(offer.windowId)) return null
        offer.continuity?.let { proof ->
            if (proof.departed || proof.session.generation != proof.captured.generation || !notesKeyboardPresent()) return null
            return SamsungNotesBody.find(host, pinned = offer.node)
        }
        if (!keyboardVisible()) return null
        return SamsungNotesBody.find(host)?.takeIf { it == offer.node }
    }

    private fun notesTextMode(session: EditorInputSession): Boolean {
        val info = session.currentInputEditorInfo ?: return false
        return info.packageName == SamsungNotesBody.PACKAGE &&
            info.inputType and android.text.InputType.TYPE_MASK_CLASS == android.text.InputType.TYPE_CLASS_TEXT
    }

    private fun notesSessionLive(pin: NotesPin): Boolean = !pin.departed &&
        service.inputMethod === pin.session && pin.session.isLive(pin.captured) && notesTextMode(pin.session)

    /** The last check before dispatch. Once a take loses its Notes destination it cannot be rearmed. */
    fun notesPinLive(): Boolean {
        val target = pinnedTarget ?: return false
        val pin = target.notes ?: return true
        if (!pin.departed && (!notesSessionLive(pin) || !isInFocusedWindow(target.windowId))) pin.departed = true
        // After dispatch the keyboard can replace its window as the note repaints. We only
        // read the original note then; an IME window is required to authorize each new write.
        if (!pin.dispatched && !notesKeyboardPresent()) return false
        return !pin.departed
    }

    fun beginNotesCommit(captured: EditorInputSession.Captured): Boolean {
        val pin = pinnedTarget?.notes ?: return false
        if (pin.dispatched || pin.captured !== captured || !notesPinLive() || !pinnedWindowFocused()) return false
        pin.dispatched = true
        return true
    }

    fun observeNotesDeparture(event: AccessibilityEvent) {
        pinnedTarget?.let { target -> target.notes?.let { observeDeparture(event, it, target.node) } }
        notesOffer?.let { offer ->
            offer.continuity?.takeUnless { it === pinnedTarget?.notes }?.let { observeDeparture(event, it, offer.node) }
        }
    }

    private fun observeDeparture(event: AccessibilityEvent, pin: NotesPin, body: AccessibilityNodeInfo) {
        if (pin.departed) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                // Window-state events also describe a repaint in the same note after a text edit.
                if (!isInFocusedWindow(body.windowId) || !notesSessionLive(pin)) pin.departed = true
            }
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                val changes = event.windowChanges
                if (changes and AccessibilityEvent.WINDOWS_CHANGE_REMOVED != 0 &&
                    (event.windowId == body.windowId || !pin.dispatched && !notesKeyboardPresent()) ||
                    changes and AccessibilityEvent.WINDOWS_CHANGE_FOCUSED != 0 && !isInFocusedWindow(body.windowId)
                ) pin.departed = true
            }
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> {
                val source = event.source
                if (event.windowId == body.windowId && source?.isFocused == true && source != pin.host && source != body) {
                    pin.departed = true
                }
            }
        }
    }

    fun clearTarget() {
        notesOffer = null
        lastTarget?.node?.recycle()
        lastTarget = null
    }

    private fun notifyObservedField() {
        onFieldObserved(rememberedFieldTraits())
    }

    fun clearPinnedTarget() {
        endRefocusWait()
        latePinDiscovery.end()
        pinnedTarget?.node?.recycle()
        pinnedTarget = null
    }

    /**
     * Delivery admission (#603), on main: the take's late pin discovery ends here whatever it is doing, so an answer
     * arriving after the words went to the clipboard can never pin.
     */
    fun endLatePinDiscovery() {
        latePinDiscovery.end()
    }

    /** Releases both node copies: the pin, then the remembered editor. Safe to call twice. */
    fun close() {
        latePinDiscovery.close()
        discoveryExecutor.shutdownNow()
        clearPinnedTarget()
        lastFocusNode?.recycle()
        lastFocusNode = null
        clearTarget()
        notifyObservedField()
    }

    /** The pin's search: the live window list and a live focus read for each question, as before #561. */
    private fun findFocusedEditableTarget(): TargetSnapshot? = findFocusedEditableTarget({ service.windows }, ::isInFocusedWindow, allowNotesBody = false).found

    /**
     * The search for the editor focused in the window that holds input focus. [windows] and [inFocusedWindow]
     * are the window list and the window-focus question: live reads for the pin, the check's one snapshot for
     * the bubble's probe. With no editor found it names the one focused window Android gave no root for, if that
     * is the only focused window ([latePinWindow], #603).
     */
    private fun findFocusedEditableTarget(
        windows: () -> List<AccessibilityWindowInfo>,
        inFocusedWindow: (Int) -> Boolean,
        allowNotesBody: Boolean = true,
        trace: StringBuilder? = null,
        onFocusedRoot: (AccessibilityNodeInfo) -> Unit = {},
    ): FocusedSearch {
        // Only the window that currently holds input focus may supply the pin. An editor in a background
        // window keeps its own focus flag, so an unfiltered search could rediscover a stale editor in an
        // unfocused window and pin it, sending the words to the app the user just left (Codex review,
        // BUG 1 fast-follow, 2026-09-13). The filter is applied DURING the search, not after, so a match
        // in the focused window is never overlooked because an unfocused one answered first.
        val activeRoot = service.rootInActiveWindow
        if (activeRoot == null) trace?.append("active=null ")
        activeRoot?.let { root ->
            if (inFocusedWindow(root.windowId)) {
                onFocusedRoot(root)
                trace?.append("active=${root.windowId}:")
                findFocusedEditableTarget(root, allowNotesBody, trace)?.let { target ->
                    activeRoot.recycle()
                    return FocusedSearch.Found(target)
                }
            } else {
                trace?.append("active=${root.windowId}:window_unfocused ")
            }
        }
        val activeWindowId = activeRoot?.windowId
        activeRoot?.recycle()

        var focusedWindows = 0
        var rootlessWindowId: Int? = null
        for (window in windows()) {
            if (!window.isFocused) continue
            focusedWindows++
            if (window.id == activeWindowId) {
                trace?.append("w${window.id}:skipped_as_active ")
                continue
            }
            val root = window.root
            if (root == null) {
                trace?.append("w${window.id}:root_null ")
                rootlessWindowId = window.id
                continue
            }
            onFocusedRoot(root)
            trace?.append("w${window.id}:")
            val target = findFocusedEditableTarget(root, allowNotesBody, trace)
            root.recycle()
            if (target != null) return FocusedSearch.Found(target)
        }
        trace?.append("focusedWindows=$focusedWindows")
        return latePinWindow(focusedWindows, rootlessWindowId)?.let { FocusedSearch.MissingRoot(it) } ?: FocusedSearch.None
    }

    private fun findFocusedEditableTarget(
        root: AccessibilityNodeInfo?,
        allowNotesBody: Boolean,
        trace: StringBuilder? = null,
    ): TargetSnapshot? {
        fun miss(code: String): TargetSnapshot? = null.also { trace?.append("$code ") }
        root ?: return miss("root_null")
        val rootPackage = root.packageName?.toString().orEmpty()
        if (!OwnFieldAdmission.searches(service.packageName, rootPackage)) {
            return miss(if (rootPackage.isBlank()) "root_package_missing" else "own_window_not_admitted")
        }
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return miss("no_input_focus")
        return try {
            val focusedPackage = focused.packageName?.toString().orEmpty()
            if (focusedPackage != rootPackage) return miss("focus_other_package")
            if (focused.windowId != root.windowId) return miss("focus_other_window")
            val rejection = editorRejection(focused)
            val node = when {
                rejection == null -> focused
                allowNotesBody && focusedPackage == SamsungNotesBody.PACKAGE && keyboardVisible() ->
                    SamsungNotesBody.find(focused) ?: return miss("notes_body_missing")
                else -> return miss("focus_$rejection")
            }
            TargetSnapshot(
                node = AccessibilityNodeInfo.obtain(node),
                packageName = focusedPackage,
                windowId = node.windowId,
                className = node.className?.toString().orEmpty(),
                viewId = node.viewIdResourceName,
                capturedAtMs = SystemClock.elapsedRealtime(),
                notesHost = if (node === focused) null else AccessibilityNodeInfo.obtain(focused),
            )
        } finally {
            focused.recycle()
        }
    }

    // A Galaxy can publish Samsung Keyboard as an application window while the recorder is up.
    // Only use that observation to retain an already qualified Notes field.
    private fun notesKeyboardPresent(): Boolean = service.windows.any {
        it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
            (it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.root?.packageName == "com.samsung.android.honeyboard")
    }

    private fun keyboardVisible(): Boolean =
        service.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }

    /**
     * Telegram drops input focus from its message box for about 70 ms when the side button's start window opens, and
     * then gives it back to the same box in the same window (#589, S26 build 342: `last=not_focused`,
     * `active=8694:no_input_focus`, the box remembered again 68 ms later). The take starts unpinned and NEVER waits here
     * on main; this only arms a wait, when the remembered editor fails the editor rule on focus alone and its window
     * still holds input focus with no focused node, or with focus parked on a node that is not an editor (another
     * editor holding focus is a move, not a drop). The
     * editor's own focus event ([adoptRefocus]) then pins it, so the window list and node are read after the event
     * was delivered, never from a cache a blocked main thread could not update (Codex review m2).
     */
    private fun armRefocusWait(target: TargetSnapshot): Boolean {
        val node = target.node
        val eligible = EditorRule.rejection(node.isEditable, true, node.isVisibleToUser,
            OwnFieldAdmission.accepts(service.packageName, node.packageName?.toString(), node.viewIdResourceName)) == null
        val window = runCatching { service.windows.firstOrNull { it.id == target.windowId && it.isFocused } }.getOrNull()
        // What holds input focus in the editor's window now: a missing root or a thrown read proves nothing.
        var parked: AccessibilityNodeInfo? = null
        val focus = window?.let {
            runCatching {
                val root = it.root ?: return@runCatching RefocusFocus.UNKNOWN
                val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return@runCatching RefocusFocus.NONE
                when {
                    focused == node -> RefocusFocus.SAME.also { focused.recycle() }
                    focused.isEditable -> RefocusFocus.OTHER.also { focused.recycle() }
                    else -> RefocusFocus.PARKED.also { parked = focused }
                }
            }.getOrDefault(RefocusFocus.UNKNOWN)
        } ?: RefocusFocus.UNKNOWN
        val pinAt = SystemClock.uptimeMillis()
        // What the last delivered focus event says about the park; a parked event still to come is checked again (above).
        val last = when (lastFocusNode) {
            null -> LastFocus.OTHER
            parked -> LastFocus.PARKED_NODE
            node -> LastFocus.WAITED_EDITOR
            else -> LastFocus.OTHER
        }
        val pipeLiveAt = node.packageName?.toString()?.let { (service.inputMethod as? EditorInputSession)?.lastLiveAt(it, pinAt) }
        val proved = parked == null || parkedProvedAtPin(last, lastFocusAtUptimeMs, pinAt, PARKED_EVIDENCE_MS, pipeLiveAt)
        val step = refocusStart(eligible, focus)
        DebugLogger.log(TAG, "Pin refocus check: step=$step eligible=$eligible focus=$focus last=$last " +
            "lastAgoMs=${pinAt - lastFocusAtUptimeMs} pipeAgoMs=${pipeLiveAt?.let { pinAt - it }} proved=$proved")
        return when (step) {
            // Focus came back between the search and this read (Codex review m6): the whole rule decides, now.
            RefocusStart.CHECK_NOW -> rememberedRejection(target) == PIN_OK
            RefocusStart.ARM -> {
                refocusWait = RefocusWait(AccessibilityNodeInfo.obtain(node), target.windowId, SystemClock.elapsedRealtime(), pinAt, parked, proved)
                parked = null
                false
            }
            RefocusStart.DECLINE -> false
        }.also { parked?.recycle() }
    }

    /**
     * On main, for every editor remembered: pins the editor when [refocusAdoption] allows, and otherwise ends the wait,
     * except for the waited-for field itself still unfocused in time (a click before its focus event, Codex review m3).
     */
    private fun adoptRefocus(snapshot: TargetSnapshot) {
        val wait = refocusWait ?: return
        val elapsedMs = SystemClock.elapsedRealtime() - wait.startedMs
        val outcome = refocusAdoption(
            late = elapsedMs > REFOCUS_WAIT_MS,
            sameField = snapshot.windowId == wait.windowId && snapshot.node == wait.node,
            alreadyPinned = pinnedTarget != null,
            rejection = rememberedRejection(snapshot),
            proved = wait.proved,
        )
        if (outcome == EditorRule.NOT_FOCUSED) return
        endRefocusWait()
        DebugLogger.log(TAG, "Pin refocus wait ended: check=$outcome elapsedMs=$elapsedMs")
        if (outcome == PIN_OK && pinResolvedTarget(snapshot, "refocused") == DictationTargetPin.PINNED) onLatePin(LatePin(snapshot.viewId))
    }

    /**
     * On main, for every window event while a refocus wait is armed: another window holding input focus ends it
     * ([refocusWindowMoved]). Every change kind is checked, since a window can open already focused with no focus
     * change reported, and the 50 ms batch can replace a pending focus change (Codex review q2).
     */
    fun observeRefocusWindow(event: AccessibilityEvent) {
        val wait = refocusWait ?: return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) return
        val focused = runCatching { service.windows.firstOrNull { it.isFocused } }.getOrNull()
        val focusedPackage = focused?.let { window -> runCatching { window.root?.packageName?.toString() }.getOrNull() }
        if (refocusWindowMoved(focused?.id, wait.windowId, focusedPackage, service.packageName)) {
            DebugLogger.log(TAG, "Pin refocus wait ended: check=window_moved")
            endRefocusWait()
        }
    }

    private fun endRefocusWait() {
        refocusWait?.parked?.recycle()
        refocusWait?.node?.recycle()
        refocusWait = null
    }

    /**
     * On main, at the take's start (#603): Gmail's compose window opened from a `mailto:` link holds input focus but
     * Android gives no root for it, so the search could not read its editor. Arms the take's late pin discovery for
     * that window, with the evidence the start can read without an accessibility call. The probe itself runs off main.
     */
    private fun armLatePinDiscovery(windowId: Int) {
        val session = service.inputMethod as? EditorInputSession
        val pipe = session?.capture()
        val fingerprint = pipe?.let { session.currentInputEditorInfo }?.let { info ->
            info.packageName?.let { app ->
                FieldFingerprint(app, info.inputType, info.hintText?.toString().orEmpty(), info.imeOptions, info.fieldId)
            }
        }
        DebugLogger.log(TAG, "Late pin discovery armed: window=$windowId pipe=${pipe != null} " +
            "fingerprint=${fingerprint?.discriminating?.let { if (it) "discriminating" else "weak" } ?: "none"}")
        latePinDiscovery.arm(windowId, LatePinEvidence(focusRevision, pipe, fingerprint))
    }

    /**
     * Whether the take-start [field] evidence still proves [node] is the late pin's field (#603), or why not: the session
     * captured then is still the live one and the node describes itself as that session described its field. Reads the
     * session's local state and the node's already-refreshed properties only; no accessibility call.
     */
    private fun discoveredFieldRefusal(field: LatePinEvidence, node: AccessibilityNodeInfo): String? {
        val pipe = field.pipe
        return latePinFieldEvidence(
            fingerprint = field.fingerprint,
            sessionPackage = pipe?.packageName,
            sessionLive = pipe != null && (service.inputMethod as? EditorInputSession)?.isLive(pipe) == true,
            nodePackage = node.packageName?.toString(),
            nodeInputType = node.inputType,
            nodeHint = node.hintText?.toString(),
            nodeMultiLine = node.isMultiLine,
        )
    }

    /**
     * OFF MAIN (#603): asks Android for the input-focused node directly, which needs no window root. Android searches
     * every window, so a node outside [windowId] is never refreshed and is answered as such for main to refuse. The
     * window-focus read follows the node's refresh. Reads and writes nothing of this tracker.
     */
    private fun probeFocusedEditor(windowId: Int): LatePinSample<AccessibilityNodeInfo>? {
        val node = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
        val refreshed = runCatching { node.windowId == windowId && node.refresh() }.getOrDefault(false)
        return LatePinSample(
            node = node,
            windowId = node.windowId,
            packageName = node.packageName?.toString(),
            className = node.className?.toString().orEmpty(),
            viewId = node.viewIdResourceName,
            refreshed = refreshed,
            editable = refreshed && node.isEditable,
            focused = refreshed && node.isFocused,
            visible = refreshed && node.isVisibleToUser,
            windowFocused = refreshed && isInFocusedWindow(windowId),
            inputType = if (refreshed) node.inputType else 0,
            hint = if (refreshed) node.hintText?.toString() else null,
            multiLine = refreshed && node.isMultiLine,
        )
    }

    /**
     * On main, with a probe answer that arrived in time for the armed wait (#603). Judged by [latePinAdoption] from the
     * probe's read and what main knows: admission read now, no pin since, no focus event since the pin, and pin-time
     * evidence that the node is the take's exact field ([latePinFieldEvidence]): the keyboard session started for the
     * node's app at the pin is still the same session now (a field switch restarts it), and the node's input type, hint
     * and line mode match that session's description of its field, which must itself be discriminating. A matching app
     * and session alone are not enough: a move from the body to the Subject line before the probe's sample, with the
     * restart not yet delivered, would pass them. Makes no accessibility call. Owns [sample]'s node.
     */
    private fun adoptDiscovered(wait: LatePinDiscovery.Wait<LatePinEvidence>, sample: LatePinSample<AccessibilityNodeInfo>) {
        val evidence = wait.context
        val appPackage = sample.packageName
        val admitted = OwnFieldAdmission.searches(service.packageName, appPackage) &&
            OwnFieldAdmission.accepts(service.packageName, appPackage, sample.viewId)
        val pipe = evidence.pipe
        val fieldEvidence = latePinFieldEvidence(
            fingerprint = evidence.fingerprint,
            sessionPackage = pipe?.packageName,
            sessionLive = pipe != null && (service.inputMethod as? EditorInputSession)?.isLive(pipe) == true,
            nodePackage = appPackage,
            nodeInputType = sample.inputType,
            nodeHint = sample.hint,
            nodeMultiLine = sample.multiLine,
        )
        val outcome = latePinAdoption(
            alreadyPinned = pinnedTarget != null,
            sameWindow = sample.windowId == wait.windowId,
            windowFocused = sample.windowFocused,
            rejection = if (!sample.refreshed) "refresh_failed" else EditorRule.rejection(sample.editable, sample.focused, sample.visible, admitted),
            focusMoved = focusRevision != evidence.focusRevision,
            fieldEvidence = fieldEvidence,
        )
        DebugLogger.log(TAG, "Late pin discovery ended: check=$outcome")
        try {
            if (outcome != PIN_OK || appPackage == null) return
            val snapshot = TargetSnapshot(
                node = sample.node,
                packageName = appPackage,
                windowId = sample.windowId,
                className = sample.className,
                viewId = sample.viewId,
                capturedAtMs = SystemClock.elapsedRealtime(),
            )
            if (pinResolvedTarget(snapshot, "refocused", discovered = evidence) == DictationTargetPin.PINNED) onLatePin(LatePin(sample.viewId))
        } finally {
            sample.node.recycle()
        }
    }

    /**
     * On main, for every window event while a late pin discovery is armed (#603): the armed window no longer holding
     * input focus ends it. Reads the window list only, never a root.
     */
    fun observeLatePinWindow(event: AccessibilityEvent) {
        val windowId = latePinDiscovery.armedWindowId ?: return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) return
        if (!isInFocusedWindow(windowId)) {
            DebugLogger.log(TAG, "Late pin discovery ended: check=window_moved")
            latePinDiscovery.end()
        }
    }

    /** [PIN_OK] when the remembered editor may be reused as is, else why not; refreshes it once. */
    private fun rememberedRejection(target: TargetSnapshot): String {
        if (!target.node.refresh()) return "refresh_failed"
        editorRejection(target.node)?.let { return it }
        return if (isInFocusedWindow(target.windowId)) PIN_OK else "window_unfocused"
    }

    /** [EditorRule] read off [node]. */
    private fun editorRejection(node: AccessibilityNodeInfo): String? = EditorRule.rejection(
        editable = node.isEditable,
        focused = node.isFocused,
        visible = node.isVisibleToUser,
        admitted = OwnFieldAdmission.accepts(service.packageName, node.packageName?.toString(), node.viewIdResourceName),
    )

    /**
     * Does the window holding the editor have input focus right now? In split screen an editor in
     * the other pane keeps reporting itself focused after the user moves to this pane, so the node's
     * own focus flag alone would keep the bubble offering a field the user has left (Codex review of
     * the Play branch, round 5). The bubble asks the window, and hides until focus returns to it.
     */
    private fun isInFocusedWindow(windowId: Int): Boolean = runCatching {
        service.windows.any { it.id == windowId && it.isFocused }
    }.getOrDefault(false)

    private fun isInFocusedWindowUncached(windowId: Int): Boolean = uncachedWindowFocused(
        isCacheEnabled = { service.isCacheEnabled },
        setCacheEnabled = service::setCacheEnabled,
        focusedWhileUncached = { service.windows.any { it.id == windowId && it.isFocused } },
    )

    /**
     * The editor's identity for hide-until-the-next-field: window id plus the node's own hash, which
     * the framework derives from its source node id. Never the window or the view id alone, so two
     * editors in one window are two keys.
     */
    private fun fieldKey(target: TargetSnapshot): Any = FieldKey(target.windowId, target.node.hashCode())

    private fun findPinnedWindowRoot(token: TargetToken): AccessibilityNodeInfo? {
        val activeRoot = service.rootInActiveWindow
        if (matchesPinnedWindow(activeRoot, token)) return activeRoot
        val activeWindowId = activeRoot?.windowId
        activeRoot?.recycle()

        for (window in service.windows) {
            if (window.id == activeWindowId) continue
            if (window.id != token.windowId) continue
            val root = window.root ?: continue
            if (matchesPinnedWindow(root, token)) return root
            root.recycle()
        }
        return null
    }

    private fun matchesPinnedWindow(root: AccessibilityNodeInfo?, token: TargetToken): Boolean =
        root != null && AccessibilityInsertionRules.isExpectedWindow(
            packageName = root.packageName?.toString(),
            windowId = root.windowId,
            expectedPackageName = token.packageName,
            expectedWindowId = token.windowId,
        )

    private fun matchesPinnedTarget(node: AccessibilityNodeInfo, token: TargetToken): Boolean =
        nodeMatchesPin(node, token.packageName, token.windowId, token.className, token.viewId)
}
