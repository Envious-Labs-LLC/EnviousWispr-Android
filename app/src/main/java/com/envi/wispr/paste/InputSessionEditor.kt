package com.envi.wispr.paste

import android.graphics.Rect
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/** Main-captured snapshot of a live external IME input session for off-main probes (#668). */
internal data class SessionSnapshot(
    val packageName: String,
    val inputType: Int,
    val generation: Long,
)

/**
 * Field identity for container-delegated input-session targets (#668).
 *
 * Keyed by window, app package, and container host hash (not session generation) so internal
 * `onStartInput(restarting = true)` calls inside one note keep `"Drop to hide"` intact while note,
 * container, window, or Tier-1 field switches change the key cleanly.
 */
internal data class SessionFieldKey(
    val windowId: Int,
    val packageName: String,
    val hostHash: Int,
)

/** Pure window geometry projection for JVM-testable soft-keyboard visibility rules (#668). */
internal data class WindowBoundsInfo(
    val type: Int,
    val rootPackage: String?,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

/**
 * Thread-safe liveness gate for [EditorInputSession] (#668).
 *
 * Android calls `InputMethod.onFinishInput()` before clearing framework `currentInputStarted`,
 * `currentInputEditorInfo`, and `currentInputConnection` getters (AOSP `InputMethod.doFinishInput()`).
 * Requiring [livePackage] != null here and clearing it inside [onFinish] strictly before notifying
 * listeners guarantees a synchronous finish-triggered probe never captures a closing editor.
 */
internal class InputSessionGate {
    @Volatile
    var generation: Long = 0L
        private set

    @Volatile
    var livePackage: String? = null
        private set

    @Volatile
    var liveInputType: Int = InputType.TYPE_NULL
        private set

    fun onStart(packageName: String?, inputType: Int) {
        livePackage = packageName
        liveInputType = inputType
        generation += 1
    }

    fun onFinish(afterCleared: () -> Unit) {
        livePackage = null
        liveInputType = InputType.TYPE_NULL
        generation += 1
        afterCleared()
    }

    fun canCapture(frameworkStarted: Boolean, hasConnection: Boolean): Boolean =
        frameworkStarted && hasConnection && livePackage != null

    fun snapshot(
        frameworkStarted: Boolean,
        hasConnection: Boolean,
        ownPackage: String,
    ): SessionSnapshot? {
        if (!canCapture(frameworkStarted, hasConnection)) return null
        val pkg = livePackage ?: return null
        if (!OwnFieldAdmission.acceptsSession(ownPackage, pkg)) return null
        if (!InputSessionEditor.isEditableInputType(liveInputType)) return null
        return SessionSnapshot(pkg, liveInputType, generation)
    }

    fun isLive(
        frameworkStarted: Boolean,
        capturedGeneration: Long,
        expectedPackage: String? = null,
    ): Boolean = frameworkStarted &&
        livePackage != null &&
        capturedGeneration == generation &&
        (expectedPackage == null || livePackage == expectedPackage)

    fun hasLiveSessionFor(frameworkStarted: Boolean, packageName: String?): Boolean =
        frameworkStarted &&
            !packageName.isNullOrBlank() &&
            livePackage == packageName &&
            InputSessionEditor.isEditableInputType(liveInputType)
}

/**
 * Pure policy for Tier-2 container-delegated input-session editors (#668).
 *
 * Keeps no mutable state and hardcodes zero editor app packages: any external app whose focused
 * window owns an active non-null [EditorInputSession] and onscreen soft keyboard qualifies to
 * look up its unique visible editable companion child via [CompanionEditableNode].
 */
internal object InputSessionEditor {
    const val HONEYBOARD_PACKAGE = "com.samsung.android.honeyboard"

    fun isEditableInputType(inputType: Int): Boolean =
        (inputType and InputType.TYPE_MASK_CLASS) != InputType.TYPE_NULL

    fun isSoftKeyboardVisible(
        windows: List<WindowBoundsInfo>,
        screenBottom: Int,
        allowHoneyboardFallback: Boolean,
    ): Boolean {
        val imeOnscreen = windows.any { window ->
            window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                window.right > window.left &&
                window.bottom > window.top &&
                (screenBottom <= 0 || window.top < screenBottom)
        }
        if (imeOnscreen) return true
        if (!allowHoneyboardFallback) return false
        return windows.any { window ->
            window.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                window.rootPackage == HONEYBOARD_PACKAGE
        }
    }

    fun qualifies(
        snapshot: SessionSnapshot?,
        ownPackage: String,
        focusedWindowPackage: String?,
        windows: List<WindowBoundsInfo>,
        screenBottom: Int,
        allowHoneyboardFallback: Boolean = false,
    ): Boolean {
        snapshot ?: return false
        if (!OwnFieldAdmission.acceptsSession(ownPackage, snapshot.packageName)) return false
        if (!isEditableInputType(snapshot.inputType)) return false
        if (focusedWindowPackage.isNullOrBlank() || focusedWindowPackage != snapshot.packageName) return false
        return isSoftKeyboardVisible(windows, screenBottom, allowHoneyboardFallback)
    }

    fun windowBounds(
        windows: List<AccessibilityWindowInfo>,
        includeHoneyboardPackage: Boolean,
    ): List<WindowBoundsInfo> {
        val rect = Rect()
        return windows.map { window ->
            window.getBoundsInScreen(rect)
            val pkg = if (includeHoneyboardPackage &&
                window.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                !window.isFocused
            ) {
                window.root?.let { root ->
                    try {
                        root.packageName?.toString()
                    } finally {
                        root.recycle()
                    }
                }
            } else {
                null
            }
            WindowBoundsInfo(
                type = window.type,
                rootPackage = pkg,
                left = rect.left,
                top = rect.top,
                right = rect.right,
                bottom = rect.bottom,
            )
        }
    }
}

/**
 * Bounded direct-child lookup for the unique visible editable child inside a focus-delegating
 * container host (#668). Replaces package-and-sibling-count brittle container heuristics.
 */
internal object CompanionEditableNode {
    const val MAX_DIRECT_CHILDREN = 256

    fun selectUniqueEditableIndex(childCount: Int, isCandidate: (Int) -> Boolean): Int? {
        if (childCount !in 1..MAX_DIRECT_CHILDREN) return null
        var winner: Int? = null
        for (i in 0 until childCount) {
            if (!isCandidate(i)) continue
            if (winner != null) return null
            winner = i
        }
        return winner
    }

    fun isEligibleCompanionChild(
        sameScope: Boolean,
        editable: Boolean,
        visible: Boolean,
        matchesPinned: Boolean,
    ): Boolean = sameScope && editable && (visible || matchesPinned)

    /**
     * Returns a newly obtained direct editable child belonging to ([expectedPackage],
     * [expectedWindowId]) if and only if [host] is non-editable in that scope and exposes exactly one
     * eligible editable direct child across up to [MAX_DIRECT_CHILDREN] children. During fresh
     * discovery ([pinned] == null), the child must be visible; while an exact [pinned] child is held,
     * temporary visibility masking from our overlay preserves readability. Caller recycles the returned node.
     */
    fun find(
        host: AccessibilityNodeInfo,
        expectedPackage: String,
        expectedWindowId: Int,
        pinned: AccessibilityNodeInfo? = null,
    ): AccessibilityNodeInfo? {
        if (host.isEditable) return null
        if (host.packageName?.toString() != expectedPackage || host.windowId != expectedWindowId) return null
        var winner: AccessibilityNodeInfo? = null
        val selectedIndex = try {
            selectUniqueEditableIndex(host.childCount) { i ->
                val child = host.getChild(i) ?: return@selectUniqueEditableIndex false
                val matches = isEligibleCompanionChild(
                    sameScope = child.packageName?.toString() == expectedPackage && child.windowId == expectedWindowId,
                    editable = child.isEditable,
                    visible = child.isVisibleToUser,
                    matchesPinned = pinned != null && child == pinned,
                )
                if (!matches) {
                    child.recycle()
                    return@selectUniqueEditableIndex false
                }
                if (winner != null) {
                    child.recycle()
                    winner?.recycle()
                    winner = null
                } else {
                    winner = child
                }
                true
            }
        } catch (t: Throwable) {
            winner?.recycle()
            throw t
        }
        if (selectedIndex == null) {
            winner?.recycle()
            return null
        }
        val found = winner ?: return null
        if (pinned != null && found != pinned) {
            found.recycle()
            return null
        }
        return found
    }
}
