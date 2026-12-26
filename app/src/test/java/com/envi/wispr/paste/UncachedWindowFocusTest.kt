package com.envi.wispr.paste

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import com.envi.wispr.ui.codeOnly
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Harness Contract + Drift Guard (#592); neither class counts as product coverage (the one-write retry
 * outcome with denied clipboard read-back lives in [InsertionAttemptTest]).
 *
 * Harness Contract rows (helper coverage of [uncachedWindowFocused] and [EditorTargetTracker.pinnedWindowFocused]):
 * verify cache disable/restore sequencing, pre-disabled cache preservation, fail-closed refusal when
 * disabling fails or throws, restoration when the window read throws, exception containment when restoration
 * throws, and zero cache toggles when nothing is pinned.
 *
 * Drift Guard row (`everyWriteAndPreStageSiteProvesUncachedWindowFocusForAllPinTypes`): pins the `codeOnly`
 * wiring across `EditorTargetTracker`, `AccessibilityInsertionRunner`, `InsertionAttempt`, and
 * `AccessibilityBubbleHost` so no pin kind, pre-stage gate, or write route falls back to cached focus.
 */
class UncachedWindowFocusTest {

    private class FakeWindowState(
        var cacheEnabled: Boolean = true,
        var cachedFocusedWindowId: Int = 7,
        var liveFocusedWindowId: Int = 7,
        var allowToggle: Boolean = true,
        var throwOnIsCacheEnabled: Boolean = false,
        var throwOnDisable: Boolean = false,
        var throwOnEnable: Boolean = false,
        var throwOnWindowsRead: Boolean = false,
    ) {
        val events = mutableListOf<String>()

        fun check(windowId: Int): Boolean = uncachedWindowFocused(
            isCacheEnabled = {
                events += "isCacheEnabled"
                if (throwOnIsCacheEnabled) throw IllegalStateException("dead service")
                cacheEnabled
            },
            setCacheEnabled = { enabled ->
                events += "setCacheEnabled($enabled)"
                if (!enabled && throwOnDisable) throw IllegalStateException("disable failed")
                if (enabled && throwOnEnable) throw IllegalStateException("enable failed")
                if (!allowToggle) false else {
                    cacheEnabled = enabled
                    // Android's AccessibilityCache.setEnabled clears the cache on every toggle.
                    cachedFocusedWindowId = liveFocusedWindowId
                    true
                }
            },
            focusedWhileUncached = {
                events += "windows(cacheEnabled=$cacheEnabled)"
                if (throwOnWindowsRead) throw IllegalStateException("windows failed")
                val observedFocused = if (cacheEnabled) cachedFocusedWindowId else liveFocusedWindowId
                observedFocused == windowId
            },
        )
    }

    @Test
    fun aSplitScreenPaneSwitchWithQueuedEventRefusesTheDepartedPaneAndRestoresCache() {
        // Cached window list still claims pane 7 has focus because the window event is queued on main,
        // while system_server already moved input focus to pane 9.
        val state = FakeWindowState(cacheEnabled = true, cachedFocusedWindowId = 7, liveFocusedWindowId = 9)

        assertFalse("departed pane 7 must be refused from the uncached read", state.check(7))
        assertTrue("cache must be restored immediately after the lookup", state.cacheEnabled)
        assertEquals(
            listOf("isCacheEnabled", "setCacheEnabled(false)", "windows(cacheEnabled=false)", "setCacheEnabled(true)"),
            state.events,
        )

        state.events.clear()
        state.cachedFocusedWindowId = 7
        assertTrue("focused pane 9 must pass from the uncached read", state.check(9))
        assertTrue("cache must remain enabled afterwards", state.cacheEnabled)
        assertEquals(
            listOf("isCacheEnabled", "setCacheEnabled(false)", "windows(cacheEnabled=false)", "setCacheEnabled(true)"),
            state.events,
        )
    }

    @Test
    fun aPreDisabledCacheStaysDisabledAfterTheUncachedLookup() {
        val state = FakeWindowState(cacheEnabled = false, cachedFocusedWindowId = 7, liveFocusedWindowId = 9)

        assertTrue(state.check(9))
        assertFalse("a cache that was already disabled must not be turned on by finally", state.cacheEnabled)
        assertEquals(
            listOf("isCacheEnabled", "setCacheEnabled(false)", "windows(cacheEnabled=false)"),
            state.events,
        )
    }

    @Test
    fun aFailedOrThrowingCacheToggleFailsClosedWithoutConsultingCachedWindows() {
        val refused = FakeWindowState(cacheEnabled = true, cachedFocusedWindowId = 7, liveFocusedWindowId = 7, allowToggle = false)
        assertFalse(refused.check(7))
        assertFalse("cached windows must never be read when cache could not be disabled", refused.events.any { it.startsWith("windows(") })
        assertEquals(listOf("isCacheEnabled", "setCacheEnabled(false)", "setCacheEnabled(true)"), refused.events)

        val threwDisable = FakeWindowState(cacheEnabled = true, throwOnDisable = true)
        assertFalse(threwDisable.check(7))
        assertFalse(threwDisable.events.any { it.startsWith("windows(") })
        assertEquals(listOf("isCacheEnabled", "setCacheEnabled(false)", "setCacheEnabled(true)"), threwDisable.events)

        val threwReadStatus = FakeWindowState(cacheEnabled = true, throwOnIsCacheEnabled = true)
        assertFalse(threwReadStatus.check(7))
        assertEquals(listOf("isCacheEnabled"), threwReadStatus.events)
    }

    @Test
    fun aThrowingWindowReadFailsClosedAndRestoresCache() {
        val threwWindows = FakeWindowState(cacheEnabled = true, liveFocusedWindowId = 7, throwOnWindowsRead = true)
        assertFalse(threwWindows.check(7))
        assertTrue("cache must be restored even when reading windows throws", threwWindows.cacheEnabled)
        assertEquals(
            listOf("isCacheEnabled", "setCacheEnabled(false)", "windows(cacheEnabled=false)", "setCacheEnabled(true)"),
            threwWindows.events,
        )
    }

    @Test
    fun aThrowingCacheRestorePreservesTheAnswerOnEachFreshLookup() {
        val refused = FakeWindowState(cacheEnabled = true, cachedFocusedWindowId = 7, liveFocusedWindowId = 9, throwOnEnable = true)
        assertFalse("a throw while restoring cache must not crash or flip a refusal", refused.check(7))
        assertEquals(
            listOf("isCacheEnabled", "setCacheEnabled(false)", "windows(cacheEnabled=false)", "setCacheEnabled(true)"),
            refused.events,
        )

        val verified = FakeWindowState(cacheEnabled = true, cachedFocusedWindowId = 7, liveFocusedWindowId = 9, throwOnEnable = true)
        assertTrue("a throw while restoring cache must not crash or flip a verified focus read", verified.check(9))
        assertEquals(
            listOf("isCacheEnabled", "setCacheEnabled(false)", "windows(cacheEnabled=false)", "setCacheEnabled(true)"),
            verified.events,
        )
    }

    @Test
    fun anUnpinnedTrackerAnswersFalseWithoutTouchingServiceCache() {
        var cacheCalls = 0
        val service = object : AccessibilityService() {
            override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
            override fun onInterrupt() = Unit
            override fun isCacheEnabled(): Boolean {
                cacheCalls++
                return true
            }
            override fun setCacheEnabled(enabled: Boolean): Boolean {
                cacheCalls++
                return true
            }
        }
        val tracker = EditorTargetTracker(service)
        assertFalse(tracker.pinnedWindowFocused())
        assertEquals("nothing pinned means no binder call to toggle cache", 0, cacheCalls)
    }

    @Test
    fun everyWriteAndPreStageSiteProvesUncachedWindowFocusForAllPinTypes() {
        val dir = "src/main/java/com/envi/wispr/paste"
        val clean = codeOnly(
            listOf("EditorTargetTracker.kt", "AccessibilityInsertionRunner.kt", "InsertionAttempt.kt", "AccessibilityBubbleHost.kt")
                .map { File("$dir/$it") },
        ).mapKeys { it.key.name }
        val tracker = clean.getValue("EditorTargetTracker.kt")
        val runner = clean.getValue("AccessibilityInsertionRunner.kt")
        val attempt = clean.getValue("InsertionAttempt.kt")
        val bubble = clean.getValue("AccessibilityBubbleHost.kt")

        // 1. pinnedWindowFocused uses isInFocusedWindowUncached (never cached isInFocusedWindow) and latches session departure.
        val pinnedFocused = PasteSources.slice(tracker, "fun pinnedWindowFocused(): Boolean {", "\n    }\n")
        assertTrue(pinnedFocused.contains("val focused = isInFocusedWindowUncached(target.windowId)"))
        assertTrue(pinnedFocused.contains("if (!focused) target.session?.departed = true"))
        assertFalse(pinnedFocused.contains("isInFocusedWindow("))

        // 2. isInFocusedWindowUncached routes through uncachedWindowFocused with service::setCacheEnabled.
        val uncachedHelper = PasteSources.slice(tracker, "private fun isInFocusedWindowUncached(windowId: Int): Boolean =", "\n    )")
        assertTrue(uncachedHelper.contains("isCacheEnabled = { service.isCacheEnabled }"))
        assertTrue(uncachedHelper.contains("setCacheEnabled = service::setCacheEnabled"))
        assertTrue(uncachedHelper.contains("focusedWhileUncached = { service.windows.any { it.id == windowId && it.isFocused } }"))

        // 3. Session commit checks pinnedWindowFocused before latching pin.dispatched = true.
        val sessionCommit = PasteSources.slice(tracker, "fun beginSessionCommit(", "\n    }\n")
        val sessionCheck = sessionCommit.indexOf("!pinnedWindowFocused()")
        val sessionDispatched = sessionCommit.indexOf("pin.dispatched = true")
        assertTrue("beginSessionCommit must check uncached window focus before dispatching", sessionCheck in 1 until sessionDispatched)

        // 4. Pre-write locate, commit eligibility, pre-stage paste, commit, and paste all require uncached window focus.
        val locate = PasteSources.slice(runner, "override fun locateTarget(): TargetState? =", "\n        override fun refocusOriginal()")
        assertTrue(locate.contains("tracker.withPinnedNode(requireWindowFocus = true)"))
        assertTrue(locate.contains("?.takeIf { tracker.pinnedWindowFocused() }"))

        val commitEligible = PasteSources.slice(runner, "private fun commitIneligibleReason(): String? {", "\n        }\n")
        val notesBranch = PasteSources.slice(commitEligible, "if (requiresVerifiedCommit) {", "\n            }")
        assertTrue(notesBranch.contains("!tracker.pinnedWindowFocused()"))
        val generalUncached = commitEligible.lastIndexOf("if (!tracker.pinnedWindowFocused()) return")
        assertTrue(generalUncached > commitEligible.indexOf("tracker.withPinnedNode(requireWindowFocus = true)") &&
            generalUncached < commitEligible.indexOf("pending.commitSession = captured"))

        val preStage = PasteSources.slice(runner, "override fun pasteTargetReady(", "\n        override fun stageClipboard(")
        assertTrue(preStage.contains("tracker.withPinnedNode(requireWindowFocus = true)"))
        assertTrue(preStage.contains("snapshotMatches(node, expectedBaseline, expectedSelection)"))
        assertTrue(preStage.contains("&& tracker.pinnedWindowFocused()"))
        val snapshotMatch = PasteSources.slice(runner, "private fun snapshotMatches(", "\n    private fun restorePreviousClipboardIfSafe(")
        assertTrue(snapshotMatch.contains("snapshotOf(node) == AccessibilityInsertionRules.Snapshot(expectedBaseline, expectedSelection)"))
        val writePaste = PasteSources.slice(attempt, "private fun writePaste(", "\n        val record = Verification(")
        val preStageCall = writePaste.indexOf("val ready = pasteTargetReady(baseline, located.selection)")
        val preStageExpired = writePaste.indexOf("if (expired()) return Tick.Expired(false)")
        val preStageWait = writePaste.indexOf("if (!ready) return Tick.Waiting")
        val stageCall = writePaste.indexOf("if (!stage(plan.text)) return Tick.StagingFailed")
        assertTrue(preStageCall in 0 until preStageExpired)
        assertTrue(preStageExpired in (preStageCall + 1) until preStageWait)
        assertTrue(preStageWait in (preStageExpired + 1) until stageCall)

        val commit = PasteSources.slice(runner, "private fun send(write: (AccessibilityInputConnection) -> Unit): CommitOutcome {", "\n        }\n")
        val commitGate = commit.indexOf("if (if (requiresVerifiedCommit) !tracker.beginSessionCommit(captured) else !tracker.pinnedWindowFocused())")
        assertTrue(commitGate > commit.indexOf("liveCommitSession()") && commitGate < commit.indexOf("write(captured.connection)"))
        // Both writes go through that gate, and nothing else in the runner touches the input connection.
        val writes = PasteSources.slice(runner, "override fun commit(payload: String): CommitOutcome = send {", "private fun send(")
        for (call in listOf("commitText(", "setSelection(")) {
            assertEquals(call, runner.split(call).size, writes.split(call).size)
        }
        assertEquals(2, writes.split("CommitOutcome = send {").size - 1)
        assertFalse("commit's final window-focus gate must cover all pins, not only late pins", commit.contains("tracker.pinnedLate && !tracker.pinnedWindowFocused()"))

        val paste = PasteSources.slice(runner, "override fun paste(", "\n        }\n")
        assertTrue(paste.contains("tracker.withPinnedNode(requireWindowFocus = true)"))
        val pasteGate = paste.indexOf("!tracker.pinnedWindowFocused() -> PasteOutcome.TARGET_GONE")
        assertTrue(pasteGate > 0 && pasteGate < paste.indexOf("asked = true"))
        assertFalse("paste's final window-focus gate must cover all pins, not only late pins", paste.contains("tracker.pinnedLate && !tracker.pinnedWindowFocused()"))

        // 5. Refocus ACTION_FOCUS checks isInFocusedWindowUncached right before performAction.
        val refocus = PasteSources.slice(tracker, "fun refocusPinnedNode(): RefocusResult {", "\n    }\n")
        val refocusGate = refocus.lastIndexOf("if (!isInFocusedWindowUncached(expected.windowId)) return RefocusResult.DECLINED")
        assertTrue(refocusGate > refocus.indexOf("siblingHoldsFocus") && refocusGate < refocus.indexOf("performAction(AccessibilityNodeInfo.ACTION_FOCUS)"))

        // 6. Off-main bubble probing never toggles service-wide caching.
        assertFalse(bubble.contains("setCacheEnabled"))
        assertFalse(bubble.contains("uncachedWindowFocused"))
    }
}
