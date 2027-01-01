package com.envi.wispr.paste

import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.envi.wispr.debug.DebugLogger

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

/** What the bubble's search does with a `FOCUS_INPUT` answer once refreshed live (#662). Owner: [staleFocusStep]. */
internal enum class StaleFocusStep { JUDGE, EVICT_AND_ASK }

/**
 * #662: `findFocus` answers from our service's `AccessibilityCache` first, and that record moves only on a focus event
 * we receive. An app that moves the keyboard into a box without one leaves a stale answer. A live refresh that still
 * shows focus is judged on its refreshed traits; one that lost focus, or cannot be refreshed, is evicted and asked again.
 */
internal fun staleFocusStep(refreshed: Boolean, focusedNow: Boolean): StaleFocusStep =
    if (refreshed && focusedNow) StaleFocusStep.JUDGE else StaleFocusStep.EVICT_AND_ASK

/**
 * The bubble search's live check of a root's first `FOCUS_INPUT` answer [first] (#662), node-agnostic so the JVM tests
 * drive it. Returns the answer that holds focus now ([first] itself, or the second lookup's answer), or null. Owns
 * [first] and the second answer: whichever is not returned is [release]d. At most one eviction ([evict], that node's
 * cache entry only, never the connection's cache setting) and one extra lookup ([askAgain]). [sameScope] re-applies
 * the first answer's package and window checks to the second.
 */
internal fun <N : Any> liveFocusAnswer(
    first: N,
    refresh: (N) -> Boolean,
    isFocused: (N) -> Boolean,
    evict: (N) -> Unit,
    askAgain: () -> N?,
    sameScope: (N) -> Boolean,
    release: (N) -> Unit,
    trace: StringBuilder?,
): N? {
    if (staleFocusStep(refresh(first), isFocused(first)) == StaleFocusStep.JUDGE) return first
    trace?.append("stale_focus ")
    evict(first)
    release(first)
    val second = askAgain()
    val holds = second != null && sameScope(second) && staleFocusStep(refresh(second), isFocused(second)) == StaleFocusStep.JUDGE
    trace?.append(if (holds) "recovered=yes " else "recovered=no ")
    if (!holds) second?.let(release)
    return second.takeIf { holds }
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

/**
 * Which editor a dictation aims at (#217): the editor the user last focused (remembered), and the editor a
 * take pinned (the one its words go to). Both the pin and the floating bubble ask this one owner the same
 * question, which editor is focused in the window that holds input focus, so they cannot disagree.
 *
 * Every call runs on the service's main thread, except the blocking half of the bubble's check
 * ([fieldProbe]), which runs off main and touches none of this state. The node copies this holds are its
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
        const val TAG = "PasteService"
    }

    private data class TargetSnapshot(
        val node: AccessibilityNodeInfo,
        val packageName: String,
        val windowId: Int,
        val className: String,
        val viewId: String?,
        val capturedAtMs: Long,
        val sessionHost: AccessibilityNodeInfo? = null,
        val sessionSnapshot: SessionSnapshot? = null,
        val continuity: SessionPin? = null,
    )

    private data class TargetToken(
        val node: AccessibilityNodeInfo,
        val packageName: String,
        val windowId: Int,
        val className: String,
        val viewId: String?,
        val session: SessionPin?,
        /** The app's own logical id for the editor at pin time, when it sets one; read by the probe only (#602). */
        val uniqueId: String? = null,
        /** Pinned when focus returned, not at the take's start (#589): every read of it needs its window focused. */
        val late: Boolean = false,
    )

    private data class SessionPin(
        val host: AccessibilityNodeInfo,
        val session: EditorInputSession,
        val captured: EditorInputSession.Captured,
    ) {
        @Volatile var departed = false
        var dispatched = false
    }

    private data class FieldKey(val windowId: Int, val node: Int)

    /**
     * Bumped by EVERY write of [lastTarget] or [sessionOffer], so the bubble's off-main probe can tell that the editor
     * it copied is no longer the remembered one ([fieldProbe]). Main thread only, like the target itself.
     */
    private var targetEpoch = 0
    private var lastTarget: TargetSnapshot? = null
        set(value) {
            field = value
            targetEpoch++
        }
    // A delegated container body is a live offer only. History can still recover the last ordinary editor.
    private var sessionOffer: TargetSnapshot? = null
    private val offeredTarget: TargetSnapshot? get() = sessionOffer ?: lastTarget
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

    val sessionConnection: EditorInputSession.Captured? get() = pinnedTarget?.session?.captured

    /** The pinned editor's package, or null when nothing is pinned. */
    val pinnedPackage: String? get() = pinnedTarget?.packageName

    /** The pin was made when focus returned, not at the take's start (#589): every read of it needs its window focused. */
    val pinnedLate: Boolean get() = pinnedTarget?.late == true

    /**
     * The pinned editor's window holds input focus right now, read uncached from `system_server` (#592);
     * false when nothing is pinned. Latches departure for a session pin so a lost session window cannot rearm.
     */
    fun pinnedWindowFocused(): Boolean {
        val target = pinnedTarget ?: return false
        val focused = isInFocusedWindowUncached(target.windowId)
        if (!focused) target.session?.departed = true
        return focused
    }

    /** The pinned editor's window, or null when nothing is pinned. */
    val pinnedWindowId: Int? get() = pinnedTarget?.windowId

    /** The accessibility view id of the pinned editor, or null when nothing is pinned or it has none. */
    val pinnedViewId: String? get() = pinnedTarget?.viewId

    /**
     * Whether [node] holds input focus right now, editable and not protected. A private copy is refreshed from the app,
     * since a cached `findFocus` can still name the field focus just left (Codex review r1 #1), and the search must agree.
     * A second check behind the edit watch's text tie ([reconnectTiesToField]), which is what identifies the field.
     * Blocking accessibility calls: never on main (#561). Reads nothing of this tracker, so it may run on any thread.
     */
    fun inputFocusIsOn(node: AccessibilityNodeInfo): Boolean {
        val copy = AccessibilityNodeInfo.obtain(node)
        return try {
            copy.refresh() && copy.isFocused && copy.isEditable && !copy.isLearningProtected() &&
                service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) == node
        } finally {
            copy.recycle()
        }
    }

    /** Copy only the already pinned identity. The edit observer must not refresh the node here. */
    fun pinnedObservationTarget(): DictionaryEditTarget? {
        val node = pinnedTarget?.node ?: return null
        if (node.isLearningProtected()) return null
        val copy = AccessibilityNodeInfo.obtain(node)
        val proof = pinnedTarget?.session ?: return DictionaryEditTarget(copy, { true }, { source, _ -> source.isFocused })
        val host = AccessibilityNodeInfo.obtain(proof.host)
        fun bodyStillCurrent(authorized: () -> Boolean): Boolean =
            !proof.departed && authorized() && host.refresh() && !host.isLearningProtected() && host.isFocused && authorized() && copy.refresh() && authorized() && copy.getParent(0) == host &&
                copy.isEditable && !copy.isLearningProtected() && authorized() && host.window?.isFocused == true
        val evidenceBody = AccessibilityNodeInfo.obtain(copy)
        val evidenceHost = AccessibilityNodeInfo.obtain(host)
        return DictionaryEditTarget(copy,
            { sessionLive(proof) },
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
            // A raw body click during an active Tier-2 session has no proof it replaces the container session.
            if (!source.isFocused && event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED && hasLiveSessionFor(eventPackage)) return false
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
            DebugLogger.debug(TAG) {
                "Remembered editable target package=${snapshot.packageName} " +
                    "window=${snapshot.windowId} class=${source.className}"
            }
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
        pinnedTarget?.let { existing ->
            if (existing.session == null && existing.node.refresh() && (editorRejection(existing.node) == null) && isInFocusedWindow(existing.windowId)) {
                return DictationTargetPin.PINNED
            }
            clearPinnedTarget()
        }

        // The window-focus check matches the bubble's revalidation: a remembered editor in the app the user
        // just left keeps its own focus flag, so node focus alone would pin the departed field and the
        // words would land there. Only reuse a target whose window still owns input focus; otherwise
        // rediscover the one that does (Codex review, BUG 1, 2026-09-13).
        val target = lastTarget
        val startedMs = SystemClock.elapsedRealtime()
        val lastRejection = target?.let(::rememberedRejection) ?: "none"
        if (lastRejection != PIN_OK) {
            // Content-free codes from these same reads, logged when nothing is pinned (#589: Gmail and Telegram
            // started from the side button found no editor while the bubble's start found one).
            val trace = StringBuilder()
            val tier1 = findFocusedEditableTarget({ service.windows }, ::isInFocusedWindow, allowInputSession = false, trace = trace)
            if (tier1 != null) {
                clearTarget()
                lastTarget = tier1
                notifyObservedField()
                return pinResolvedTarget(tier1, "original")
            }
            sessionOffer?.let { offer ->
                if (pinResolvedTarget(offer, "original") == DictationTargetPin.PINNED) return DictationTargetPin.PINNED
            }
            currentSessionSnapshot()?.let { sessionSnapshot ->
                val tier2 = findFocusedEditableTarget(
                    windows = { service.windows },
                    inFocusedWindow = ::isInFocusedWindow,
                    allowInputSession = true,
                    sessionSnapshot = sessionSnapshot,
                    screenBottom = currentScreenBottom(),
                    trace = trace,
                )
                if (tier2 != null) {
                    return try {
                        pinResolvedTarget(tier2, "original")
                    } finally {
                        tier2.recycleNodes()
                    }
                }
            }
            DebugLogger.log(
                TAG,
                "Pin search found no editor last=$lastRejection search=[$trace] " +
                    "elapsedMs=${SystemClock.elapsedRealtime() - startedMs}",
            )
            if (lastRejection == EditorRule.NOT_FOCUSED) {
                lastTarget?.takeIf(::armRefocusWait)?.let { return pinResolvedTarget(it, "refocused") }
            }
            clearTarget()
            notifyObservedField()
            return DictationTargetPin.NO_TARGET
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

    private fun pinResolvedTarget(target: TargetSnapshot, role: String): DictationTargetPin {
        val pinnedNode = AccessibilityNodeInfo.obtain(target.node)
        val uniqueId = runCatching { target.node.uniqueId }.getOrNull()
        val sessionPin = target.sessionHost?.let { host ->
            val session = editorInputSession() ?: run {
                pinnedNode.recycle()
                return DictationTargetPin.NO_TARGET
            }
            val captured = session.capture() ?: run {
                pinnedNode.recycle()
                return DictationTargetPin.NO_TARGET
            }
            if (!OwnFieldAdmission.acceptsSession(service.packageName, captured.packageName) ||
                captured.packageName != target.packageName ||
                !session.isLive(captured)
            ) {
                pinnedNode.recycle()
                return DictationTargetPin.NO_TARGET
            }
            val info = session.currentInputEditorInfo ?: run {
                pinnedNode.recycle()
                return DictationTargetPin.NO_TARGET
            }
            if (!InputSessionEditor.isEditableInputType(info.inputType)) {
                pinnedNode.recycle()
                return DictationTargetPin.NO_TARGET
            }
            val snapshot = SessionSnapshot(checkNotNull(captured.packageName), info.inputType, captured.generation)
            val body = currentSessionBody(target, service.windows, snapshot, currentScreenBottom()) ?: run {
                pinnedNode.recycle()
                return DictationTargetPin.NO_TARGET
            }
            body.recycle()
            if (target.continuity?.let { !sessionLive(it) } == true) {
                pinnedNode.recycle()
                return DictationTargetPin.NO_TARGET
            }
            SessionPin(AccessibilityNodeInfo.obtain(host), session, captured).also { pin ->
                replaceSessionOffer(target.obtainCopy(continuityOverride = pin, snapshotOverride = snapshot))
                targetEpoch++
            }
        }
        pinnedTarget = TargetToken(
            node = pinnedNode,
            packageName = target.packageName,
            windowId = target.windowId,
            className = target.className,
            viewId = target.viewId,
            session = sessionPin,
            uniqueId = uniqueId,
            late = role == "refocused",
        )
        editorProbesLogged.clear()
        DebugLogger.logWithLocalDetail(
            tag = TAG,
            releaseLogcatMessage = { "Pinned $role editor window=${target.windowId}" },
            detailedMessage = { "Pinned $role editor package=${target.packageName} window=${target.windowId}" },
        )
        return DictationTargetPin.PINNED
    }

    /** The pinned editor's key, the same identity [rememberedFieldKey] uses; null when nothing is pinned. */
    fun pinnedFieldKey(): Any? = pinnedTarget?.let { fieldKey(it.windowId, it.packageName, it.session?.host, it.node) }

    /**
     * The remembered editor's key for the bubble's hide-until-the-next-field, or null when nothing is
     * remembered.
     */
    val offeredWindowId: Int? get() = offeredTarget?.windowId

    /** Copies the node's cached geometry only. Never refresh the editor on the UI thread. */
    fun offeredBounds(): Box? = offeredTarget?.node?.let { node ->
        val r = android.graphics.Rect()
        node.getBoundsInScreen(r)
        if (r.isEmpty) null else Box(r.left, r.top, r.right, r.bottom)
    }

    fun rememberedFieldKey(): Any? = offeredTarget?.let(::fieldKey)

    /**
     * What the bubble's visibility decision needs to know about the remembered editor (#523): its app and
     * whether it is a password box. Read right after the field was remembered or refreshed. A node that can
     * no longer be read counts as not a password box, so the bubble fails toward showing.
     */
    fun rememberedFieldTraits(): FieldTraits? = offeredTarget?.let { target ->
        val nodePassword = runCatching { PasswordFieldRule.isPasswordField(target.node) }.getOrDefault(false)
        val imePassword = target.sessionSnapshot?.inputType?.let(PasswordFieldRule::isPasswordInputType) == true
        FieldTraits(
            packageName = target.packageName,
            passwordField = nodePassword || imePassword,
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
        val remembered = offeredTarget?.obtainCopy()
        val sessionSnapshot = currentSessionSnapshot()
        val screenBottom = currentScreenBottom()
        return FieldProbe { discover, windows ->
            val inSnapshotFocus = { windowId: Int -> windows.any { it.id == windowId && it.isFocused } }
            val stillFocused = remembered != null &&
                runCatching {
                    inSnapshotFocus(remembered.windowId) &&
                        (if (remembered.sessionHost != null) {
                            currentSessionBody(remembered, windows, sessionSnapshot, screenBottom)?.also { it.recycle() } != null
                        } else remembered.node.refresh() && (editorRejection(remembered.node) == null)) &&
                        isInFocusedWindow(remembered.windowId)
                }.getOrDefault(false)
            // Still focused: the refreshed copy goes to main to replace the remembered node, so the traits read
            // from it (a box toggled to a password box) are as fresh as a refresh on main used to leave them.
            val refreshed = remembered?.takeIf { stillFocused }?.let {
                if (it.sessionHost != null) it.copy(sessionSnapshot = sessionSnapshot) else it
            }
            if (!stillFocused) remembered?.recycleNodes()
            var found: TargetSnapshot? = null
            if (!stillFocused && discover) {
                // One fresh window-focus read confirms a discovered editor; the traversal itself used the snapshot.
                // Why a search found nothing, as the pin's trace does: window ids and codes only (#662).
                val trace = StringBuilder()
                found = runCatching {
                    findFocusedEditableTarget({ windows }, inSnapshotFocus, allowInputSession = true, sessionSnapshot = sessionSnapshot, screenBottom = screenBottom, trace = trace, liveCheck = true)?.let { candidate ->
                        if (isInFocusedWindow(candidate.windowId)) {
                            candidate
                        } else {
                            trace.append(" window_not_focused")
                            candidate.recycleNodes()
                            null
                        }
                    }
                }.onFailure { trace.append(" exception=${it.javaClass.simpleName}") }.getOrNull()
                // Content-free: counts, ids and codes only (`kotlin-patterns.md` RULE: no-content-in-diagnostics).
                DebugLogger.debug(TAG, "Bubble discovery found=${found != null} windows=${windows.size} search=[${trace.toString().trim()}]")
            }
            FieldAdoption { adoptFieldProbe(epoch, refreshed ?: found) }
        }
    }

    private fun adoptFieldProbe(epoch: Int, candidate: TargetSnapshot?): FieldProbeOutcome {
        val admitted = candidate?.let {
            OwnFieldAdmission.accepts(service.packageName, it.packageName, it.viewId) &&
                (it.sessionHost == null ||
                    (OwnFieldAdmission.acceptsSession(service.packageName, it.packageName) &&
                        it.sessionSnapshot != null &&
                        editorInputSession()?.isLiveSnapshot(it.sessionSnapshot) == true)) &&
                (it.continuity == null || sessionLive(it.continuity))
        }
        return when (fieldAdoptionStep(epochCurrent = epoch == targetEpoch, candidateAdmitted = admitted)) {
            FieldAdoptionStep.STALE -> {
                candidate?.recycleNodes()
                FieldProbeOutcome.Stale
            }
            FieldAdoptionStep.NO_FIELD -> {
                // A failed discovery, or a candidate withdrawn meanwhile, keeps the remembered editor.
                candidate?.recycleNodes()
                if (sessionOffer != null) {
                    clearSessionOffer()
                    targetEpoch++
                    onFieldObserved(null)
                }
                FieldProbeOutcome.Current(null)
            }
            FieldAdoptionStep.ADOPT -> {
                val adopted = checkNotNull(candidate)
                if (adopted.sessionHost != null) {
                    replaceSessionOffer(adopted)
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
        expected.session?.let { proof ->
            val body = runCatching {
                if (!sessionPinLive() || !proof.host.refresh()) null
                else CompanionEditableNode.find(proof.host, expected.packageName, expected.windowId, pinned = expected.node)?.takeIf {
                    sessionPinLive()
                }
            }.getOrNull()
            // Container-delegated hosts repaint their virtual children after a commit. An inconclusive read may be
            // retried against the exact same node. Session/window departure is latched separately.
            return try {
                body?.let(block)
            } finally {
                body?.recycle()
            }
        }
        // A late pin never had the start's window-focus proof, so every read, the paste fallback included, asks again
        // (Codex review m12: the editor keeps its own focus flag in a window that lost input focus).
        if ((requireWindowFocus || expected.late) && !isInFocusedWindow(expected.windowId)) return null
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
        if (expected.session != null) return RefocusResult.DECLINED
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

    private fun TargetSnapshot.recycleNodes() {
        node.recycle()
        sessionHost?.recycle()
    }

    private fun TargetSnapshot.obtainCopy(
        continuityOverride: SessionPin? = continuity,
        snapshotOverride: SessionSnapshot? = sessionSnapshot,
    ): TargetSnapshot = copy(
        node = AccessibilityNodeInfo.obtain(node),
        sessionHost = sessionHost?.let(AccessibilityNodeInfo::obtain),
        sessionSnapshot = snapshotOverride,
        continuity = continuityOverride,
    )

    private fun replaceSessionOffer(next: TargetSnapshot?) {
        val previous = sessionOffer
        if (previous != null && previous !== next) previous.recycleNodes()
        sessionOffer = next
    }

    private fun clearSessionOffer() = replaceSessionOffer(null)

    private fun editorInputSession(): EditorInputSession? = service.inputMethod as? EditorInputSession

    private fun currentSessionSnapshot(): SessionSnapshot? = editorInputSession()?.snapshot(service.packageName)

    private fun currentScreenBottom(): Int = runCatching {
        service.getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds?.bottom
            ?: service.resources?.displayMetrics?.heightPixels
    }.getOrNull() ?: 0

    /** O(1) main-thread check whether the active IME session belongs to an editable field in [packageName] (#668). */
    fun hasLiveSessionFor(packageName: String?): Boolean = editorInputSession()?.hasLiveSessionFor(packageName) == true

    /** Called on main when `onStartInput` or `onFinishInput` updates session liveness (#668). */
    fun observeInputSessionChanged() {
        targetEpoch++
        pinnedTarget?.session?.let { pin ->
            if (!pin.departed && !sessionLive(pin)) pin.departed = true
        }
        sessionOffer?.let { offer ->
            if (!isOfferSessionLive(offer)) {
                clearSessionOffer()
                notifyObservedField()
            }
        }
    }

    private fun isOfferSessionLive(offer: TargetSnapshot): Boolean {
        val session = editorInputSession() ?: return false
        val snapshot = offer.sessionSnapshot
        if (snapshot != null) return session.isLiveSnapshot(snapshot)
        return session.hasLiveSessionFor(offer.packageName)
    }

    private fun currentSessionBody(
        offer: TargetSnapshot,
        windows: List<AccessibilityWindowInfo>,
        sessionSnapshot: SessionSnapshot?,
        screenBottom: Int,
    ): AccessibilityNodeInfo? {
        val host = offer.sessionHost ?: return null
        if (!host.refresh() || !host.isFocused || !windows.any { it.id == offer.windowId && it.isFocused }) return null
        val windowRoot = windows.firstOrNull { it.id == offer.windowId }?.root
        if (windowRoot != null) {
            val currentFocus = try {
                windowRoot.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            } finally {
                windowRoot.recycle()
            }
            if (currentFocus != null) {
                val sameHost = try {
                    currentFocus == host
                } finally {
                    currentFocus.recycle()
                }
                if (!sameHost) return null
            }
        }
        val proof = offer.continuity
        if (proof != null) {
            if (proof.departed || sessionSnapshot == null || sessionSnapshot.generation != proof.captured.generation ||
                sessionSnapshot.packageName != offer.packageName ||
                !InputSessionEditor.isSoftKeyboardVisible(
                    InputSessionEditor.windowBounds(windows, includeHoneyboardPackage = true),
                    screenBottom,
                    allowHoneyboardFallback = true,
                )
            ) return null
            return CompanionEditableNode.find(host, offer.packageName, offer.windowId, pinned = offer.node)
        }
        if (!InputSessionEditor.qualifies(
                snapshot = sessionSnapshot,
                ownPackage = service.packageName,
                focusedWindowPackage = offer.packageName,
                windows = InputSessionEditor.windowBounds(windows, includeHoneyboardPackage = true),
                screenBottom = screenBottom,
                allowHoneyboardFallback = true,
            )
        ) return null
        val found = CompanionEditableNode.find(host, offer.packageName, offer.windowId) ?: return null
        return if (found == offer.node) {
            found
        } else {
            found.recycle()
            null
        }
    }

    private fun sessionLive(pin: SessionPin): Boolean {
        val session = pin.session
        val captured = pin.captured
        return !pin.departed &&
            service.inputMethod === session &&
            session.isLive(captured) &&
            OwnFieldAdmission.acceptsSession(service.packageName, captured.packageName) &&
            session.hasLiveSessionFor(captured.packageName)
    }

    private fun sessionKeyboardPresent(): Boolean = InputSessionEditor.isSoftKeyboardVisible(
        windows = InputSessionEditor.windowBounds(service.windows, includeHoneyboardPackage = true),
        screenBottom = currentScreenBottom(),
        allowHoneyboardFallback = true,
    )

    /** The last check before dispatch. Once a take loses its session destination it cannot be rearmed. */
    fun sessionPinLive(): Boolean {
        val target = pinnedTarget ?: return false
        val pin = target.session ?: return true
        if (!pin.departed && (!sessionLive(pin) || !isInFocusedWindow(target.windowId))) pin.departed = true
        // After dispatch the keyboard can replace its window as the note repaints. We only
        // read the original body then; an IME window is required to authorize each new write.
        if (!pin.dispatched && !sessionKeyboardPresent()) return false
        return !pin.departed
    }

    fun beginSessionCommit(captured: EditorInputSession.Captured): Boolean {
        val pin = pinnedTarget?.session ?: return false
        if (pin.dispatched || pin.captured !== captured || !sessionPinLive() || !pinnedWindowFocused()) return false
        pin.dispatched = true
        return true
    }

    fun observeSessionDeparture(event: AccessibilityEvent) {
        pinnedTarget?.let { target -> target.session?.let { observeDeparture(event, it, target.node) } }
        sessionOffer?.let { offer ->
            offer.continuity?.takeUnless { it === pinnedTarget?.session }?.let { observeDeparture(event, it, offer.node) }
        }
    }

    private fun observeDeparture(event: AccessibilityEvent, pin: SessionPin, body: AccessibilityNodeInfo) {
        if (pin.departed) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                // Window-state events also describe a repaint in the same editor after a text edit.
                if (!isInFocusedWindow(body.windowId) || !sessionLive(pin)) pin.departed = true
            }
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                val changes = event.windowChanges
                if (changes and AccessibilityEvent.WINDOWS_CHANGE_REMOVED != 0 &&
                    (event.windowId == body.windowId || !pin.dispatched && !sessionKeyboardPresent()) ||
                    changes and AccessibilityEvent.WINDOWS_CHANGE_FOCUSED != 0 && !isInFocusedWindow(body.windowId)
                ) pin.departed = true
            }
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> {
                event.source?.let { source ->
                    try {
                        if (event.windowId == body.windowId && source.isFocused && source != pin.host && source != body) {
                            pin.departed = true
                        }
                    } finally {
                        source.recycle()
                    }
                }
            }
        }
    }

    fun clearTarget() {
        clearSessionOffer()
        lastTarget?.recycleNodes()
        lastTarget = null
    }

    private fun notifyObservedField() {
        onFieldObserved(rememberedFieldTraits())
    }

    fun clearPinnedTarget() {
        endRefocusWait()
        pinnedTarget?.let { token ->
            token.node.recycle()
            token.session?.host?.recycle()
        }
        pinnedTarget = null
    }

    /** Releases both node copies: the pin, then the remembered editor. Safe to call twice. */
    fun close() {
        clearPinnedTarget()
        lastFocusNode?.recycle()
        lastFocusNode = null
        clearTarget()
        notifyObservedField()
    }

    /** The pin's search: the live window list and a live focus read for each question, as before #561. */
    private fun findFocusedEditableTarget(): TargetSnapshot? = findFocusedEditableTarget({ service.windows }, ::isInFocusedWindow, allowInputSession = false)

    /**
     * The search for the editor focused in the window that holds input focus. [windows] and [inFocusedWindow]
     * are the window list and the window-focus question: live reads for the pin, the check's one snapshot for
     * the bubble's probe.
     */
    private fun findFocusedEditableTarget(
        windows: () -> List<AccessibilityWindowInfo>,
        inFocusedWindow: (Int) -> Boolean,
        allowInputSession: Boolean = false,
        sessionSnapshot: SessionSnapshot? = null,
        screenBottom: Int = 0,
        trace: StringBuilder? = null,
        liveCheck: Boolean = false,
    ): TargetSnapshot? {
        // Only the window that currently holds input focus may supply the pin. An editor in a background
        // window keeps its own focus flag, so an unfiltered search could rediscover a stale editor in an
        // unfocused window and pin it, sending the words to the app the user just left (Codex review,
        // BUG 1 fast-follow, 2026-09-13). The filter is applied DURING the search, not after, so a match
        // in the focused window is never overlooked because an unfocused one answered first.
        val snapshotWindows by lazy(LazyThreadSafetyMode.NONE) { windows() }
        val activeRoot = service.rootInActiveWindow
        if (activeRoot == null) trace?.append("active=null ")
        activeRoot?.let { root ->
            if (inFocusedWindow(root.windowId)) {
                trace?.append("active=${root.windowId}:")
                findFocusedEditableTarget(
                    root = root,
                    allowInputSession = allowInputSession,
                    sessionSnapshot = sessionSnapshot,
                    windowsSnapshot = if (allowInputSession && sessionSnapshot != null) snapshotWindows else emptyList(),
                    screenBottom = screenBottom,
                    trace = trace,
                    liveCheck = liveCheck,
                )?.let { target ->
                    activeRoot.recycle()
                    return target
                }
            } else {
                trace?.append("active=${root.windowId}:window_unfocused ")
            }
        }
        val activeWindowId = activeRoot?.windowId
        activeRoot?.recycle()

        var focusedWindows = 0
        for (window in snapshotWindows) {
            if (!window.isFocused) continue
            focusedWindows++
            if (window.id == activeWindowId) {
                trace?.append("w${window.id}:skipped_as_active ")
                continue
            }
            val root = window.root
            if (root == null) {
                trace?.append("w${window.id}:root_null ")
                continue
            }
            trace?.append("w${window.id}:")
            val target = findFocusedEditableTarget(
                root = root,
                allowInputSession = allowInputSession,
                sessionSnapshot = sessionSnapshot,
                windowsSnapshot = if (allowInputSession && sessionSnapshot != null) snapshotWindows else emptyList(),
                screenBottom = screenBottom,
                trace = trace,
                liveCheck = liveCheck,
            )
            root.recycle()
            if (target != null) return target
        }
        trace?.append(if (focusedWindows == 0) "no_focused_window" else "focusedWindows=$focusedWindows")
        return null
    }

    private fun findFocusedEditableTarget(
        root: AccessibilityNodeInfo?,
        allowInputSession: Boolean,
        sessionSnapshot: SessionSnapshot?,
        windowsSnapshot: List<AccessibilityWindowInfo>,
        screenBottom: Int,
        trace: StringBuilder? = null,
        liveCheck: Boolean = false,
    ): TargetSnapshot? {
        fun miss(code: String): TargetSnapshot? = null.also { trace?.append("$code ") }
        root ?: return miss("root_null")
        val rootPackage = root.packageName?.toString().orEmpty()
        if (!OwnFieldAdmission.searches(service.packageName, rootPackage)) {
            return miss(if (rootPackage.isBlank()) "root_package_missing" else "own_window_not_admitted")
        }
        val answer = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return miss("no_input_focus")
        fun sameScope(node: AccessibilityNodeInfo) =
            node.packageName?.toString().orEmpty() == rootPackage && node.windowId == root.windowId
        if (!sameScope(answer)) {
            val code = if (answer.packageName?.toString().orEmpty() != rootPackage) "focus_other_package" else "focus_other_window"
            answer.recycle()
            return miss(code)
        }
        // The bubble only (#662): the pin's searches keep their answer as before.
        val focused = if (!liveCheck) answer else liveFocusAnswer(
            first = answer,
            refresh = { it.refresh() },
            isFocused = { it.isFocused },
            evict = { service.clearCachedSubtree(it) },
            askAgain = { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) },
            sameScope = ::sameScope,
            release = { it.recycle() },
            trace = trace,
        ) ?: return miss("no_live_focus")
        return try {
            val focusedPackage = rootPackage
            val rejection = editorRejection(focused)
            var matchedSessionSnapshot: SessionSnapshot? = null
            val node = when {
                rejection == null -> focused
                allowInputSession && InputSessionEditor.qualifies(
                    snapshot = sessionSnapshot,
                    ownPackage = service.packageName,
                    focusedWindowPackage = focusedPackage,
                    windows = InputSessionEditor.windowBounds(windowsSnapshot, includeHoneyboardPackage = false),
                    screenBottom = screenBottom,
                    allowHoneyboardFallback = false,
                ) -> {
                    matchedSessionSnapshot = sessionSnapshot
                    CompanionEditableNode.find(focused, focusedPackage, root.windowId)
                        ?: return miss("companion_missing")
                }
                else -> return miss(
                    if (allowInputSession && sessionSnapshot == null) "no_tier2_session" else "focus_$rejection",
                )
            }
            TargetSnapshot(
                node = if (node === focused) AccessibilityNodeInfo.obtain(node) else node,
                packageName = focusedPackage,
                windowId = node.windowId,
                className = node.className?.toString().orEmpty(),
                viewId = node.viewIdResourceName,
                capturedAtMs = SystemClock.elapsedRealtime(),
                sessionHost = if (node === focused) null else AccessibilityNodeInfo.obtain(focused),
                sessionSnapshot = matchedSessionSnapshot,
            )
        } finally {
            focused.recycle()
        }
    }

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
    private fun fieldKey(windowId: Int, packageName: String, sessionHost: Any?, node: AccessibilityNodeInfo): Any =
        if (sessionHost != null) {
            SessionFieldKey(windowId, packageName, sessionHost.hashCode())
        } else {
            FieldKey(windowId, node.hashCode())
        }

    private fun fieldKey(target: TargetSnapshot): Any =
        fieldKey(target.windowId, target.packageName, target.sessionHost, target.node)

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

    private fun matchesPinnedTarget(node: AccessibilityNodeInfo, token: TargetToken): Boolean {
        if (node.packageName?.toString() != token.packageName) return false
        if (node.windowId != token.windowId) return false
        if (node.className?.toString().orEmpty() != token.className) return false
        return token.viewId == null || node.viewIdResourceName == token.viewId
    }
}
