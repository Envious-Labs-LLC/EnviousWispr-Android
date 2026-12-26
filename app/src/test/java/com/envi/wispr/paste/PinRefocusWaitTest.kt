package com.envi.wispr.paste

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Drift Guard & Product Outcome (#589): Telegram gives input focus back to the same box ~70 ms after the side
 * button's start window opens. Tests pure refocus/window decision functions alongside source-text guards on
 * `EditorTargetTracker`, `PasteAccessibilityService`, and `AccessibilityInsertionRunner`.
 */
class PinRefocusWaitTest {
    private val tracker = PasteSources.tracker

    @Test
    fun `the refocused editor is pinned only when it is the same field, in time, unpinned, and passes the whole rule`() {
        assertEquals("ok", refocusAdoption(late = false, sameField = true, alreadyPinned = false, rejection = "ok"))
        assertEquals("late", refocusAdoption(late = true, sameField = true, alreadyPinned = false, rejection = "ok"))
        assertEquals("other_field", refocusAdoption(late = false, sameField = false, alreadyPinned = false, rejection = "ok"))
        assertEquals("already_pinned", refocusAdoption(late = false, sameField = true, alreadyPinned = true, rejection = "ok"))
        assertEquals("window_unfocused", refocusAdoption(late = false, sameField = true, alreadyPinned = false, rejection = "window_unfocused"))
        assertEquals(EditorRule.NOT_FOCUSED, refocusAdoption(late = false, sameField = true, alreadyPinned = false, rejection = EditorRule.NOT_FOCUSED))
    }

    @Test
    fun `the pin never waits on main, it only arms a wait after the Tier 1 and Tier 2 searches`() {
        val pin = PasteSources.slice(tracker, "fun pinTarget(insertionPending: Boolean): DictationTargetPin {", "\n    }\n")
        assertFalse(tracker.contains("SystemClock.sleep("))
        assertTrue(pin.indexOf("endRefocusWait()") in 0 until pin.indexOf("pinnedTarget?.let"))
        assertTrue(pin.indexOf("allowInputSession = false") in 0 until pin.indexOf("allowInputSession = true"))
        assertTrue(pin.contains("if (lastRejection == EditorRule.NOT_FOCUSED) {"))
        val arm = "lastTarget?.takeIf(::armRefocusWait)?.let { return pinResolvedTarget(it, \"refocused\") }"
        assertTrue(pin.indexOf("allowInputSession = true") < pin.indexOf(arm))
        assertTrue(pin.indexOf(arm) < pin.lastIndexOf("clearTarget()"))
    }

    @Test
    fun `a wait is armed only for an otherwise eligible editor in a focused window with no focused node`() {
        val arm = PasteSources.slice(tracker, "private fun armRefocusWait(", "\n    }\n")
        assertTrue(arm.contains("EditorRule.rejection(node.isEditable, true, node.isVisibleToUser,"))
        assertTrue(arm.contains("it.id == target.windowId && it.isFocused"))
        assertTrue(arm.contains("val root = it.root ?: return@runCatching RefocusFocus.UNKNOWN"))
        assertTrue(arm.contains("root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return@runCatching RefocusFocus.NONE"))
        assertTrue(arm.contains("focused == node -> RefocusFocus.SAME"))
        assertTrue(arm.contains("focused.isEditable -> RefocusFocus.OTHER"))
        assertTrue(arm.contains("else -> RefocusFocus.PARKED"))
        assertTrue(arm.contains("}.getOrDefault(RefocusFocus.UNKNOWN)"))
        assertTrue(arm.contains("RefocusStart.CHECK_NOW -> rememberedRejection(target) == PIN_OK"))
        // The decision itself: back already pins after the full check, absent focus waits, anything else declines.
        assertEquals(RefocusStart.CHECK_NOW, refocusStart(true, RefocusFocus.SAME))
        assertEquals(RefocusStart.ARM, refocusStart(true, RefocusFocus.NONE))
        // Telegram parks focus on its chat view during the blink (S26 build 343): wait, as for no focus; the pin needs proof.
        assertEquals(RefocusStart.ARM, refocusStart(true, RefocusFocus.PARKED))
        assertEquals(RefocusStart.DECLINE, refocusStart(false, RefocusFocus.PARKED))
        // The proof: the move onto the parked node happened within the evidence window before the pin, by its own event
        // time, even when the event is delivered after the pin; an older move (a button the user chose) never proves it.
        assertTrue(parkedMoveIsBlink(movedAtUptimeMs = 9_950, pinAtUptimeMs = 10_000, evidenceMs = 250))
        assertTrue(parkedMoveIsBlink(movedAtUptimeMs = 9_750, pinAtUptimeMs = 10_000, evidenceMs = 250))
        // A button the user moved to 400 ms before the pin is their own move, not the blink.
        assertFalse(parkedMoveIsBlink(movedAtUptimeMs = 9_600, pinAtUptimeMs = 10_000, evidenceMs = 250))
        assertFalse(parkedMoveIsBlink(movedAtUptimeMs = 10_001, pinAtUptimeMs = 10_000, evidenceMs = 250))
        // S26 build 344: Telegram's park is never delivered (coalesced), so the editor's own event is the last one at the
        // pin. Its app's keyboard input was still live at the pin, or ended 7 to 10 ms before it: the launch's blink.
        assertTrue(parkedProvedAtPin(LastFocus.WAITED_EDITOR, 2_000, pinAtUptimeMs = 10_000, evidenceMs = 250, pipeLiveAtUptimeMs = 10_000))
        assertTrue(parkedProvedAtPin(LastFocus.WAITED_EDITOR, 2_000, pinAtUptimeMs = 10_000, evidenceMs = 250, pipeLiveAtUptimeMs = 9_990))
        // Codex review p1: the user left the editor for a button 400 ms before the start and that move's focus event
        // never arrived. The move ended the editor's input when it happened, so it is no blink; nor is no input at all.
        assertFalse(parkedProvedAtPin(LastFocus.WAITED_EDITOR, 2_000, pinAtUptimeMs = 10_000, evidenceMs = 250, pipeLiveAtUptimeMs = 9_600))
        assertFalse(parkedProvedAtPin(LastFocus.WAITED_EDITOR, 2_000, pinAtUptimeMs = 10_000, evidenceMs = 250, pipeLiveAtUptimeMs = null))
        assertTrue(parkedProvedAtPin(LastFocus.PARKED_NODE, 9_900, pinAtUptimeMs = 10_000, evidenceMs = 250, pipeLiveAtUptimeMs = null))
        // A delivered park older than the window, or a last event naming some other node, is the user's own move.
        assertFalse(parkedProvedAtPin(LastFocus.PARKED_NODE, 9_600, pinAtUptimeMs = 10_000, evidenceMs = 250, pipeLiveAtUptimeMs = 10_000))
        assertFalse(parkedProvedAtPin(LastFocus.OTHER, 9_990, pinAtUptimeMs = 10_000, evidenceMs = 250, pipeLiveAtUptimeMs = 10_000))
        assertEquals("parked_unproved", refocusAdoption(late = false, sameField = true, alreadyPinned = false, rejection = "ok", proved = false))
        assertEquals(EditorRule.NOT_FOCUSED, refocusAdoption(late = false, sameField = true, alreadyPinned = false, rejection = EditorRule.NOT_FOCUSED, proved = false))
        assertEquals(RefocusStart.DECLINE, refocusStart(true, RefocusFocus.OTHER))
        assertEquals(RefocusStart.DECLINE, refocusStart(true, RefocusFocus.UNKNOWN))
        assertEquals(RefocusStart.DECLINE, refocusStart(false, RefocusFocus.SAME))
        assertEquals(RefocusStart.DECLINE, refocusStart(false, RefocusFocus.NONE))
    }

    @Test
    fun `the wait ends on the next remembered editor, on any new pin and on every pin release`() {
        val adopt = PasteSources.slice(tracker, "private fun adoptRefocus(", "\n    }\n")
        // Only the waited-for field, still unfocused in time, keeps the wait; every other answer ends it first.
        assertTrue(adopt.indexOf("if (outcome == EditorRule.NOT_FOCUSED) return") in adopt.indexOf("refocusAdoption(") until adopt.indexOf("endRefocusWait()"))
        assertTrue(adopt.indexOf("endRefocusWait()") < adopt.indexOf("pinResolvedTarget("))
        assertTrue(adopt.contains("sameField = snapshot.windowId == wait.windowId && snapshot.node == wait.node"))
        assertTrue(adopt.contains("rejection = rememberedRejection(snapshot)"))
        val remember = PasteSources.slice(tracker, "fun rememberEditableTarget(event: AccessibilityEvent): Boolean {", "\n    }\n")
        assertTrue(remember.indexOf("adoptRefocus(snapshot)") in remember.indexOf("lastTarget = snapshot") until remember.indexOf("return true"))
        // A focus move to any other node, editor or not, ends the wait before the editor filter.
        val moved = remember.indexOf("!focusEvent || waitedNode -> Unit")
        assertTrue(moved in 0 until remember.indexOf("val shouldTrack"))
        assertTrue(remember.indexOf("endRefocusWait()", moved) in moved until remember.indexOf("val shouldTrack"))
        val clear = PasteSources.slice(tracker, "fun clearPinnedTarget() {", "\n    }\n")
        assertTrue(clear.contains("endRefocusWait()"))
        assertTrue(tracker.contains("const val REFOCUS_WAIT_MS = 1_500L"))
    }

    @Test
    fun `a late pin gone at delivery is the service-replaced case, and nothing else changes`() {
        assertEquals(InsertionHandoff.SERVICE_NOT_RUNNING, InsertionJudgement.afterLatePin(true, InsertionHandoff.NO_PINNED_TARGET))
        assertEquals(InsertionHandoff.NO_PINNED_TARGET, InsertionJudgement.afterLatePin(false, InsertionHandoff.NO_PINNED_TARGET))
        assertEquals(InsertionHandoff.SCHEDULED, InsertionJudgement.afterLatePin(true, InsertionHandoff.SCHEDULED))
        val service = java.io.File("src/main/java/com/envi/wispr/paste/PasteAccessibilityService.kt").readText()
        val paste = service.substringAfter("internal fun pasteWhenTargetReturns(").substringBefore("\n        }\n")
        assertTrue(paste.indexOf("val late = latePin != null\n            latePin = null") in 0 until paste.indexOf("val service = instance"))
        assertTrue(paste.contains("return InsertionJudgement.afterLatePin(late, handoff)"))
        val pin = service.substringAfter("internal fun pinTargetForDictation(): DictationTargetPin {").substringBefore("\n        }\n")
        assertTrue(pin.trimStart().startsWith("latePin = null"))
        val late = service.substringAfter("EditorTargetTracker(this, onLatePin = { pin ->").substringBefore("    })")
        assertTrue(late.contains("if (instance === this) {"))
        assertTrue(late.indexOf("latePin = pin") in 0 until late.indexOf("RecordingOverlayState.nameTarget(pin.fieldId)"))
        assertTrue(tracker.contains("if (outcome == PIN_OK && pinResolvedTarget(snapshot, \"refocused\") == DictationTargetPin.PINNED) onLatePin(LatePin(snapshot.viewId))"))
    }

    @Test
    fun `a late pin is read only while its window holds input focus`() {
        val resolve = PasteSources.slice(tracker, "private fun pinResolvedTarget(", "\n    }\n")
        assertTrue(resolve.contains("late = role == \"refocused\","))
        val read = PasteSources.slice(tracker, "fun <T> withPinnedNode(", "\n    }\n")
        assertTrue(read.contains("if ((requireWindowFocus || expected.late) && !isInFocusedWindow(expected.windowId)) return null"))
        assertFalse(read.contains("if (requireWindowFocus && !isInFocusedWindow(expected.windowId)) return null"))
    }

    @Test
    fun `a late pin's commit and paste prove window focus at the write`() {
        val runner = PasteSources.runner
        val commit = PasteSources.slice(runner, "private fun send(write: (AccessibilityInputConnection) -> Unit): CommitOutcome {", "\n        }\n")
        assertTrue(commit.contains("if ((pending.recoveryTranscriptId != null || tracker.pinnedLate) &&"))
        assertTrue(commit.indexOf("tracker.pinnedLate") < commit.indexOf("write(captured.connection)"))
        val last = commit.indexOf("if (if (requiresVerifiedCommit) !tracker.beginSessionCommit(captured) else !tracker.pinnedWindowFocused()) {")
        assertTrue(last > commit.indexOf("liveCommitSession()") && last < commit.indexOf("write(captured.connection)"))
        val paste = PasteSources.slice(runner, "override fun paste(", "\n        }\n")
        val guard = paste.indexOf("!tracker.pinnedWindowFocused() -> PasteOutcome.TARGET_GONE")
        assertTrue(guard > 0 && guard < paste.indexOf("asked = true"))
        assertTrue(tracker.contains("val pinnedLate: Boolean get() = pinnedTarget?.late == true"))
    }

    @Test
    fun `the refocus fallback asks for window focus again right before its focus action`() {
        val refocus = PasteSources.slice(tracker, "fun refocusPinnedNode(): RefocusResult {", "\n    }\n")
        val again = refocus.lastIndexOf("if (!isInFocusedWindowUncached(expected.windowId)) return RefocusResult.DECLINED")
        assertTrue(again > refocus.indexOf("siblingHoldsFocus") && again < refocus.indexOf("performAction(AccessibilityNodeInfo.ACTION_FOCUS)"))
    }

    @Test
    fun `a parked wait is proved by the parked node's own focus event, and any other focus move ends it`() {
        val remember = PasteSources.slice(tracker, "fun rememberEditableTarget(event: AccessibilityEvent): Boolean {", "\n    }\n")
        assertTrue(remember.contains("lastFocusAtUptimeMs = event.eventTime"))
        // Only the latest move counts, editor or not, and a repeated blink event for the parked node never cancels a proved wait.
        assertTrue(remember.contains("lastFocusNode = AccessibilityNodeInfo.obtain(source)"))
        assertTrue(remember.contains("val parkedEvent = wait.parked != null && source.windowId == wait.windowId && source == wait.parked"))
        assertTrue(remember.contains("parkedEvent && parkedMoveIsBlink(event.eventTime, wait.pinAtUptimeMs, PARKED_EVIDENCE_MS) -> {"))
        assertTrue(remember.indexOf("endRefocusWait()") in 0 until remember.indexOf("val shouldTrack"))
        val arm = PasteSources.slice(tracker, "private fun armRefocusWait(", "\n    }\n")
        assertTrue(arm.contains("val proved = parked == null || parkedProvedAtPin(last, lastFocusAtUptimeMs, pinAt, PARKED_EVIDENCE_MS, pipeLiveAt)"))
        assertTrue(arm.contains("(service.inputMethod as? EditorInputSession)?.lastLiveAt(it, pinAt)"))
        assertTrue(arm.contains("parked -> LastFocus.PARKED_NODE") && arm.contains("node -> LastFocus.WAITED_EDITOR"))
        assertTrue(arm.indexOf("null -> LastFocus.OTHER") < arm.indexOf("parked -> LastFocus.PARKED_NODE"))
        val adopt = PasteSources.slice(tracker, "private fun adoptRefocus(", "\n    }\n")
        assertTrue(adopt.contains("proved = wait.proved,"))
        assertTrue(tracker.contains("const val PARKED_EVIDENCE_MS = 250L"))
    }

    @Test
    fun `another window taking input focus ends the refocus wait, but not the launch gap or our own window`() {
        assertFalse(refocusWindowMoved(focusedWindowId = null, waitWindowId = 7, focusedPackage = null, ownPackage = "com.envi.wispr"))
        assertFalse(refocusWindowMoved(focusedWindowId = 7, waitWindowId = 7, focusedPackage = "org.telegram.messenger", ownPackage = "com.envi.wispr"))
        assertFalse(refocusWindowMoved(focusedWindowId = 9, waitWindowId = 7, focusedPackage = "com.envi.wispr", ownPackage = "com.envi.wispr"))
        assertTrue(refocusWindowMoved(focusedWindowId = 9, waitWindowId = 7, focusedPackage = "com.whatsapp", ownPackage = "com.envi.wispr"))
        assertTrue(refocusWindowMoved(focusedWindowId = 9, waitWindowId = 7, focusedPackage = null, ownPackage = "com.envi.wispr"))
        val service = PasteSources.service
        assertTrue(service.indexOf("tracker.observeRefocusWindow(event)") in 0 until service.indexOf("tracker.rememberEditableTarget(event)"))
        // A window can open already focused, reported as ADDED alone: every window event is checked, whatever it changed.
        val observe = PasteSources.slice(PasteSources.tracker, "fun observeRefocusWindow(event: AccessibilityEvent) {", "\n    }\n")
        assertFalse(observe.contains("WINDOWS_CHANGE_FOCUSED"))
        assertTrue(observe.contains("TYPE_WINDOWS_CHANGED") && observe.contains("TYPE_WINDOW_STATE_CHANGED"))
    }
}
