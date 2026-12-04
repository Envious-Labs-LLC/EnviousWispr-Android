package com.envi.wispr.paste

import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import com.envi.wispr.paste.AccessibilityInsertionRules.EditorRead
import com.envi.wispr.paste.AccessibilityInsertionRules.EditorSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * #603: Gmail's compose window opened from a `mailto:` link on the S26 gives the service no root, so the take's start
 * finds no editor and the words went to the clipboard. When a row here fails, the user sees either that again (a
 * timely, valid answer not pinned, or a pinned editor never written), or worse: words written into a field they did
 * not dictate into, or written twice. The late pin's ordering is driven step by step and on real threads through
 * [LatePinDiscovery]; its decision through [latePinAdoption]; the write over an absent root through the real
 * [InsertionAttempt] and [refreshDiscoveredNode] on a scripted node. The wiring into the tracker, the runner and the
 * service is source-shaped, because the window list and the event are final Android types a JVM test cannot stage.
 */
class LatePinDiscoveryTest {

    private companion object {
        const val BODY_TYPE = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        const val BODY_HINT = "Compose email"
        const val SUBJECT_TYPE = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        const val SUBJECT_HINT = "Subject"

        /** What the keyboard session said about Gmail's body when the take started. */
        val BODY = FieldFingerprint("com.google.android.gm", BODY_TYPE, BODY_HINT, imeOptions = 0, fieldId = 41)
    }

    private val gmail = "com.google.android.gm"

    /** The field evidence for a node describing itself as ([type], [hint]), the session still live unless said. */
    private fun evidence(
        type: Int, hint: String?, fingerprint: FieldFingerprint? = BODY, sessionLive: Boolean = true,
        sessionPackage: String? = gmail, nodePackage: String? = gmail,
    ) = latePinFieldEvidence(fingerprint, sessionPackage, sessionLive, nodePackage, type, hint, type and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0)

    @Test
    fun theSameFieldIsProvedAndTheSubjectLineIsNot() {
        assertNull(evidence(BODY_TYPE, BODY_HINT))
        // Codex 603 r1 P1: the user moved from the body to the Subject line before the probe's sample; the session the
        // take started with still looks live (its restart and the focus event are not delivered yet). The node is refused.
        assertEquals("field_type", evidence(SUBJECT_TYPE, SUBJECT_HINT))
        assertEquals("field_hint", evidence(BODY_TYPE, SUBJECT_HINT))
        assertEquals("field_hint", evidence(BODY_TYPE, null))
        assertEquals("field_lines", latePinFieldEvidence(BODY, gmail, true, gmail, BODY_TYPE, BODY_HINT, nodeMultiLine = false))
        // And it never reaches a pin.
        assertEquals("field_type", latePinAdoption(false, true, true, null, false, evidence(SUBJECT_TYPE, SUBJECT_HINT)))
        assertEquals("ok", latePinAdoption(false, true, true, null, false, evidence(BODY_TYPE, BODY_HINT)))
    }

    @Test
    fun aMissingStaleOrWeakSessionLeavesTheClipboard() {
        assertEquals("no_session", evidence(BODY_TYPE, BODY_HINT, fingerprint = null))
        assertEquals("no_session", evidence(BODY_TYPE, BODY_HINT, sessionPackage = null))
        assertEquals("session_changed", evidence(BODY_TYPE, BODY_HINT, sessionLive = false))
        assertEquals("field_package", evidence(BODY_TYPE, BODY_HINT, nodePackage = "com.whatsapp"))
        assertEquals("field_package", evidence(BODY_TYPE, BODY_HINT, nodePackage = null))
        // A blank hint over plain single-line text is what a Subject line and a search box share: too weak to pin on,
        // even when the node matches it exactly.
        val plain = FieldFingerprint(gmail, InputType.TYPE_CLASS_TEXT, "", 0, 7)
        assertFalse(plain.discriminating)
        assertEquals("weak_fingerprint", evidence(InputType.TYPE_CLASS_TEXT, null, fingerprint = plain))
        assertFalse(FieldFingerprint(gmail, InputType.TYPE_NULL, " ", 0, 7).discriminating)
        assertFalse(FieldFingerprint(gmail, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, "", 0, 7).discriminating)
        // A hint, a multi-line body or a non-plain variation each discriminate.
        assertTrue(FieldFingerprint(gmail, InputType.TYPE_CLASS_TEXT, "Subject", 0, 7).discriminating)
        assertTrue(FieldFingerprint(gmail, BODY_TYPE, "", 0, 7).discriminating)
        assertTrue(FieldFingerprint(gmail, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, "", 0, 7).discriminating)
    }
    private val window = 9900

    private fun sample(
        node: String = "body",
        windowId: Int = window,
        refreshed: Boolean = true,
        focused: Boolean = true,
        windowFocused: Boolean = true,
    ) = LatePinSample(node, windowId, gmail, "android.widget.EditText", "body", refreshed, true, focused, true, windowFocused)

    /** Main and background as queues the test drains by hand, and a settable clock. */
    private inner class Harness(
        var answer: (Int) -> LatePinSample<String>? = { sample() },
        budgetMs: Long = 1_500L,
    ) {
        val background = ArrayDeque<Runnable>()
        val main = ArrayDeque<Pair<Runnable, Long>>()
        var clock = 0L
        val probes = mutableListOf<Int>()
        val adopted = mutableListOf<Pair<LatePinDiscovery.Wait<String>, LatePinSample<String>>>()
        val released = mutableListOf<String>()
        val discovery = LatePinDiscovery<String, String>(
            background = { background.addLast(it) },
            mainAfter = { runnable, delay -> main.addLast(runnable to delay) },
            now = { clock },
            budgetMs = budgetMs,
            settleMs = 100L,
            probe = { windowId -> probes += windowId; answer(windowId) },
            adopt = { wait, sample -> adopted += wait to sample },
            release = { released += it },
        )

        fun runBackground() = background.removeFirst().run()
        fun runMain(): Long = main.removeFirst().let { (runnable, delay) -> runnable.run(); delay }
    }

    // ---- the decision on main ---------------------------------------------------------------------------------------

    @Test
    fun theAnswerIsAdoptedOnlyWhenEveryCheckPasses() {
        fun outcome(
            alreadyPinned: Boolean = false, sameWindow: Boolean = true, windowFocused: Boolean = true,
            rejection: String? = null, focusMoved: Boolean = false, fieldEvidence: String? = null,
        ) = latePinAdoption(alreadyPinned, sameWindow, windowFocused, rejection, focusMoved, fieldEvidence)
        assertEquals("ok", outcome())
        // Another pin won while the probe ran (the #589 refocus, a recovery pin).
        assertEquals("already_pinned", outcome(alreadyPinned = true))
        // Android's focus search covers every window: an answer in another window is never this take's editor.
        assertEquals("other_window", outcome(sameWindow = false))
        assertEquals("window_unfocused", outcome(windowFocused = false))
        // The full editor rule on the probe's refreshed read: a button, a hidden box, a field of our own not admitted.
        assertEquals("not_editable", outcome(rejection = "not_editable"))
        assertEquals("not_admitted", outcome(rejection = "not_admitted"))
        assertEquals("refresh_failed", outcome(rejection = "refresh_failed"))
        // A focus event after the pin: the user may have moved to the Subject line before the probe's sample.
        assertEquals("focus_moved", outcome(focusMoved = true))
        // No pin-time evidence that the answered node is the field the take started in: the clipboard stands.
        assertEquals("field_hint", outcome(fieldEvidence = "field_hint"))
        assertEquals("weak_fingerprint", outcome(fieldEvidence = "weak_fingerprint"))
        // Order: an earlier refusal names itself whatever follows.
        assertEquals("already_pinned", outcome(alreadyPinned = true, sameWindow = false, fieldEvidence = "no_session"))
        assertEquals("other_window", outcome(sameWindow = false, rejection = "not_editable", focusMoved = true))
    }

    @Test
    fun onlyTheOneFocusedWindowWithNoRootIsWaitedOn() {
        assertEquals(9900, latePinWindow(focusedWindows = 1, rootlessFocusedWindowId = 9900))
        assertNull(latePinWindow(focusedWindows = 2, rootlessFocusedWindowId = 9900))
        assertNull(latePinWindow(focusedWindows = 1, rootlessFocusedWindowId = null))
        assertNull(latePinWindow(focusedWindows = 0, rootlessFocusedWindowId = null))
    }

    // ---- the wait, step by step --------------------------------------------------------------------------------------

    @Test
    fun aMissingRootWithATimelyValidAnswerPinsOnce() {
        val h = Harness()
        h.discovery.arm(window, "take-1")
        assertEquals(window, h.discovery.armedWindowId)
        assertTrue("the probe never runs on main", h.probes.isEmpty())
        h.runBackground()
        assertEquals(listOf(window), h.probes)
        h.clock = 300L
        assertEquals("the answer settles before it is judged", 100L, h.runMain())
        assertEquals(1, h.adopted.size)
        assertEquals("take-1", h.adopted.single().first.context)
        assertEquals("body", h.adopted.single().second.node)
        assertTrue(h.released.isEmpty())
        assertNull("one answer per wait", h.discovery.armedWindowId)
        assertTrue(h.background.isEmpty() && h.main.isEmpty())
    }

    @Test
    fun anAnswerPastTheBudgetIsReleasedUnadopted() {
        val h = Harness()
        h.discovery.arm(window, "take-1")
        h.runBackground()
        h.clock = 1_501L
        h.runMain()
        assertTrue(h.adopted.isEmpty())
        assertEquals(listOf("body"), h.released)
    }

    @Test
    fun anAnswerAfterDeliveryAdmissionOrAReleaseIsReleasedUnadopted() {
        val h = Harness()
        h.discovery.arm(window, "take-1")
        h.runBackground()
        // Delivery admission (`requestInsertion`), the take's release or a new take's start, on main, before the answer.
        h.discovery.end()
        assertNull(h.discovery.armedWindowId)
        h.runMain()
        assertTrue(h.adopted.isEmpty())
        assertEquals(listOf("body"), h.released)
    }

    @Test
    fun anAnswerAfterTeardownIsReleasedAndNothingStartsAgain() {
        val h = Harness()
        h.discovery.arm(window, "take-1")
        h.discovery.close()
        h.runBackground()
        h.runMain()
        assertTrue(h.adopted.isEmpty())
        assertEquals(listOf("body"), h.released)
        h.discovery.arm(window, "take-2")
        assertTrue("closed: nothing further starts", h.background.isEmpty())
        assertNull(h.discovery.armedWindowId)
    }

    @Test
    fun noAnswerOrAThrowingProbeEndsTheWaitAndFreesTheSlot() {
        val h = Harness(answer = { null })
        h.discovery.arm(window, "take-1")
        h.runBackground()
        assertEquals("nothing to settle", 0L, h.runMain())
        assertTrue(h.adopted.isEmpty())
        h.answer = { error("binder died") }
        h.discovery.arm(window, "take-2")
        assertEquals("the slot was free", 1, h.background.size)
        h.runBackground()
        h.runMain()
        assertTrue(h.adopted.isEmpty())
        h.answer = { sample() }
        h.discovery.arm(window, "take-3")
        assertEquals("and is free again", 1, h.background.size)
    }

    @Test
    fun aRejectedDispatchFreesTheSlot() {
        var reject = true
        val main = ArrayDeque<Runnable>()
        val adopted = mutableListOf<String>()
        val discovery = LatePinDiscovery<String, String>(
            background = { if (reject) throw java.util.concurrent.RejectedExecutionException() else it.run() },
            mainAfter = { runnable, _ -> main.addLast(runnable) },
            now = { 0L }, budgetMs = 1_500L, settleMs = 100L,
            probe = { sample() }, adopt = { wait, _ -> adopted += wait.context }, release = {},
        )
        discovery.arm(window, "take-1")
        reject = false
        discovery.arm(window, "take-2")
        main.removeFirst().run()
        assertEquals(listOf("take-2"), adopted)
    }

    @Test
    fun aProbeStillBlockedHoldsTheSlotAndOnlyTheLatestWaitStartsAfterIt() {
        val h = Harness()
        h.discovery.arm(window, "take-1")
        // take-1's probe is blocked in the framework: it has not returned. Three later takes arm meanwhile.
        h.discovery.arm(window, "take-2")
        h.discovery.arm(window, "take-3")
        h.discovery.arm(window, "take-4")
        assertEquals("one call in flight", 1, h.background.size)
        h.runBackground()
        h.runMain()
        assertTrue("take-1's answer belongs to an ended wait", h.adopted.isEmpty())
        assertEquals(listOf("body"), h.released)
        assertEquals("only the latest queued wait starts", 1, h.background.size)
        h.runBackground()
        h.runMain()
        assertEquals(listOf("take-4"), h.adopted.map { it.first.context })
        assertEquals(2, h.probes.size)
    }

    @Test
    fun aQueuedWaitEndedBeforeTheSlotFreesNeverStarts() {
        val h = Harness()
        h.discovery.arm(window, "take-1")
        h.discovery.arm(window, "take-2")
        h.discovery.end()
        h.runBackground()
        h.runMain()
        assertTrue(h.background.isEmpty())
        assertEquals(1, h.probes.size)
        assertTrue(h.adopted.isEmpty())
    }

    @Test
    fun aQueuedTakeWhoseBudgetRanOutWhileTheSlotWasHeldNeverProbes() {
        val h = Harness()
        h.discovery.arm(window, "take-1")
        h.clock = 100L
        h.discovery.arm(window, "take-2")
        // take-1's probe stays blocked past take-2's whole budget.
        h.clock = 1_700L
        h.runBackground()
        h.runMain()
        assertEquals("take-2 never probes", 1, h.probes.size)
        assertTrue(h.background.isEmpty())
        assertNull(h.discovery.armedWindowId)
        assertTrue(h.adopted.isEmpty())
        // A third take, armed in time, probes and is adopted.
        h.discovery.arm(window, "take-3")
        h.runBackground()
        h.runMain()
        assertEquals(2, h.probes.size)
        assertEquals(listOf("take-3"), h.adopted.map { it.first.context })
    }

    /** Real threads: a worker blocked in `findFocus` across many arms keeps exactly one call in flight. */
    @Test
    fun aBlockedWorkerAcrossManyStartsKeepsOneCallInFlightOnRealThreads() {
        val worker = Executors.newCachedThreadPool()
        val mainThread = Executors.newSingleThreadExecutor()
        val inFlight = AtomicInteger()
        val maxInFlight = AtomicInteger()
        val calls = AtomicInteger()
        val unblock = CountDownLatch(1)
        val firstStarted = CountDownLatch(1)
        val adoptedOnMain = CountDownLatch(1)
        val adopted = mutableListOf<String>()
        try {
            lateinit var discovery: LatePinDiscovery<String, String>
            discovery = LatePinDiscovery(
                background = { worker.execute(it) },
                mainAfter = { runnable, _ -> mainThread.execute(runnable) },
                now = { 0L }, budgetMs = 1_500L, settleMs = 100L,
                probe = {
                    val now = inFlight.incrementAndGet()
                    maxInFlight.accumulateAndGet(now) { a, b -> maxOf(a, b) }
                    calls.incrementAndGet()
                    firstStarted.countDown()
                    unblock.await(5, TimeUnit.SECONDS)
                    inFlight.decrementAndGet()
                    sample()
                },
                adopt = { wait, _ -> adopted += wait.context; adoptedOnMain.countDown() },
                release = {},
            )
            mainThread.submit { discovery.arm(window, "take-1") }.get(5, TimeUnit.SECONDS)
            // The first probe is inside the blocking call before any later take arms; the timeout is a failure bound.
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
            for (take in 2..5) mainThread.submit { discovery.arm(window, "take-$take") }.get(5, TimeUnit.SECONDS)
            assertEquals("one call while blocked", 1, calls.get())
            unblock.countDown()
            assertTrue(adoptedOnMain.await(5, TimeUnit.SECONDS))
            mainThread.submit { }.get(5, TimeUnit.SECONDS)
            assertEquals(1, maxInFlight.get())
            assertEquals("the blocked call, then the latest wait's", 2, calls.get())
            assertEquals(listOf("take-5"), adopted)
        } finally {
            worker.shutdownNow()
            mainThread.shutdownNow()
        }
    }

    // ---- the write with no root ---------------------------------------------------------------------------------------

    /** The discovered editor's node, scripted: Gmail's body, in a window that gives no root at any time. */
    private class GmailBody : AccessibilityNodeInfo() {
        var content = "Hello,"
        var refreshes = true
        var focusedNow = true
        var windowNow = 9900
        var classNow = "android.widget.EditText"
        var refreshCalls = 0
        override fun refresh(): Boolean = refreshes.also { refreshCalls++ }
        override fun isFocused() = focusedNow
        override fun isVisibleToUser() = true
        override fun isEditable() = true
        override fun getWindowId() = windowNow
        override fun getPackageName(): CharSequence = "com.google.android.gm"
        override fun getClassName(): CharSequence = classNow
        override fun getViewIdResourceName(): String = "com.google.android.gm:id/body"
        override fun getText(): CharSequence = content
        override fun isShowingHintText() = false
        override fun getTextSelectionStart() = content.length
        override fun getTextSelectionEnd() = content.length
        var inputTypeNow = BODY_TYPE
        var hintNow: String? = BODY_HINT
        override fun getInputType() = inputTypeNow
        override fun getHintText(): CharSequence? = hintNow
        override fun isMultiLine() = inputTypeNow and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0
    }

    /**
     * The insertion port over a discovered pin, as `ServiceEditor` reaches it through `withPinnedNode`: every read and
     * the write prove window focus and then [refreshDiscoveredNode] on the exact node; nothing reads a root. PASTE route.
     */
    private class DiscoveredEditor(val node: GmailBody) : EditorWrites {
        /** The keyboard session the take started with is still the live one; false once its generation advanced. */
        var sessionLive = true
        /** The session advances after the attempt located the field, right before the write's own proof. */
        var sessionAdvancesBeforeWrite = false
        var windowFocused = true
        var loseWindowBeforeDispatch = false
        var clock = 0L
        var pastes = 0
        var staged: String? = null

        /** As `withPinnedNode`: [beforeWrite] is its `requireWindowFocus`, the reads that lead to a write. */
        private fun <T> pinned(beforeWrite: Boolean = true, block: (GmailBody) -> T): T? {
            if (!windowFocused) return null
            if (refreshDiscoveredNode(node, "com.google.android.gm", 9900, "android.widget.EditText", "com.google.android.gm:id/body") != null) return null
            if (beforeWrite && latePinFieldEvidence(
                    BODY, "com.google.android.gm", sessionLive,
                    node.packageName.toString(), node.inputType, node.hintText?.toString(), node.isMultiLine,
                ) != null
            ) return null
            return block(node)
        }

        private fun snapshot() = AccessibilityInsertionRules.snapshot(node.text, node.isShowingHintText, node.textSelectionStart, node.textSelectionEnd)

        override fun locateTarget(): TargetState? = pinned { n ->
            TargetState(EditorRead(n.text?.toString(), n.isShowingHintText), snapshot().selection)
        }?.takeIf { windowFocused }

        override fun commitEligible() = false
        override fun readSurrounding(beforeChars: Int, afterChars: Int): AccessibilityInsertionRules.SurroundingWindow? = null
        override fun targetWindowFocused() = windowFocused
        override fun stageClipboard(payload: String): Boolean = true.also { staged = payload }

        override fun paste(expectedBaseline: String?, expectedSelection: EditorSelection?): PasteOutcome {
            if (sessionAdvancesBeforeWrite) sessionLive = false
            return pasteNow(expectedBaseline, expectedSelection)
        }

        private fun pasteNow(expectedBaseline: String?, expectedSelection: EditorSelection?): PasteOutcome = pinned { n ->
            val now = snapshot()
            when {
                now.baseline != expectedBaseline || now.selection != expectedSelection -> PasteOutcome.CONTEXT_CHANGED
                else -> {
                    if (loseWindowBeforeDispatch) windowFocused = false
                    // The uncached window-focus check right before dispatch.
                    if (!windowFocused) PasteOutcome.TARGET_GONE
                    else {
                        pastes++
                        n.content += staged.orEmpty()
                        PasteOutcome.ACCEPTED
                    }
                }
            }
        } ?: PasteOutcome.TARGET_GONE

        override fun commit(payload: String): CommitOutcome = error("the paste route only")
        override fun readTarget(): EditorRead? = pinned(beforeWrite = false) { EditorRead(it.text?.toString(), it.isShowingHintText) }
        override fun commitSessionLive() = false
        override fun refocusOriginal() = RefocusResult.DECLINED
        override fun now() = clock
    }

    private fun runToEnd(editor: DiscoveredEditor): InsertionAttempt.Tick {
        val attempt = InsertionAttempt(editor, "see you Friday", smartInsertion = false, deadlineMs = 2_500L)
        while (true) {
            val tick = attempt.tick()
            if (tick != InsertionAttempt.Tick.Waiting) return tick
            editor.clock += AccessibilityInsertionRunner.RETRY_INTERVAL_MS
        }
    }

    @Test
    fun withTheRootAbsentThroughoutTheExactNodeRefreshesAndIsWrittenOnceAndVerified() {
        val node = GmailBody()
        val editor = DiscoveredEditor(node)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), runToEnd(editor))
        assertEquals(1, editor.pastes)
        assertTrue(node.content.startsWith("Hello,") && node.content.endsWith("see you Friday"))
        assertTrue("every read refreshed the exact node", node.refreshCalls >= 3)
    }

    @Test
    fun aSessionThatAdvancedBeforeTheWriteIsNeverWritten() {
        // Located with the take's session live; the session restarted (a field switch) before the write's own proof.
        val node = GmailBody()
        val editor = DiscoveredEditor(node).apply { sessionAdvancesBeforeWrite = true }
        assertEquals(InsertionAttempt.Tick.Expired(false), runToEnd(editor))
        assertEquals(0, editor.pastes)
        assertEquals("Hello,", node.content)
    }

    @Test
    fun aNodeThatNoLongerMatchesTheSessionsFieldIsNeverWritten() {
        val node = GmailBody().apply { hintNow = SUBJECT_HINT; inputTypeNow = SUBJECT_TYPE }
        val editor = DiscoveredEditor(node)
        assertEquals(InsertionAttempt.Tick.Expired(false), runToEnd(editor))
        assertEquals(0, editor.pastes)
    }

    @Test
    fun aNodeThatNoLongerRefreshesIsNeverWrittenAndTheClipboardStands() {
        val node = GmailBody().apply { refreshes = false }
        val editor = DiscoveredEditor(node)
        assertEquals(InsertionAttempt.Tick.Expired(false), runToEnd(editor))
        assertEquals(0, editor.pastes)
        assertEquals("Hello,", node.content)
    }

    @Test
    fun aSiblingHoldingFocusIsNeverWrittenAndNoFocusIsPulled() {
        // The pinned body lost focus to the Subject line: the pin refreshes but is not focused, and the port declines
        // the sibling refocus for this pin.
        val node = GmailBody().apply { focusedNow = false }
        val editor = DiscoveredEditor(node)
        assertEquals(InsertionAttempt.Tick.Expired(false), runToEnd(editor))
        assertEquals(0, editor.pastes)
        assertEquals("Hello,", node.content)
    }

    @Test
    fun theWindowLostRightBeforeDispatchIsNeverWritten() {
        val node = GmailBody()
        val editor = DiscoveredEditor(node).apply { loseWindowBeforeDispatch = true }
        assertEquals(InsertionAttempt.Tick.Expired(false), runToEnd(editor))
        assertEquals(0, editor.pastes)
        assertEquals("Hello,", node.content)
    }

    @Test
    fun theDirectRefreshRefusesEveryOtherShape() {
        val pin = arrayOf("com.google.android.gm", 9900, "android.widget.EditText", "com.google.android.gm:id/body")
        fun check(node: GmailBody) = refreshDiscoveredNode(node, pin[0] as String, pin[1] as Int, pin[2] as String, pin[3] as String)
        assertNull(check(GmailBody()))
        assertEquals("refresh_failed", check(GmailBody().apply { refreshes = false }))
        assertEquals(EditorRule.NOT_FOCUSED, check(GmailBody().apply { focusedNow = false }))
        assertEquals("identity_changed", check(GmailBody().apply { windowNow = 9901 }))
        assertEquals("identity_changed", check(GmailBody().apply { classNow = "android.widget.Button" }))
        // The refresh comes first, so every later read is of the refreshed node.
        val node = GmailBody()
        check(node)
        assertEquals(1, node.refreshCalls)
    }

    // ---- the wiring (source shape) ---------------------------------------------------------------------------------

    @Test
    fun theTakeStartArmsTheDiscoveryOnlyForAMissingRootAndNeverBesideARefocusWait() {
        val tracker = PasteSources.tracker
        val pin = PasteSources.slice(tracker, "fun pinTarget(insertionPending: Boolean): DictationTargetPin {", "\n    }\n")
        assertTrue(pin.indexOf("latePinDiscovery.end()") in 0 until pin.indexOf("pinnedTarget?.let"))
        val arm = pin.indexOf("if (search is FocusedSearch.MissingRoot && refocusWait == null) armLatePinDiscovery(search.windowId)")
        assertTrue(arm > pin.indexOf("lastTarget?.takeIf(::armRefocusWait)") && arm < pin.indexOf("clearTarget()"))
        val search = PasteSources.slice(tracker, "private fun findFocusedEditableTarget(\n        windows:", "\n    }\n")
        assertTrue(search.contains("rootlessWindowId = window.id"))
        assertTrue(search.contains("return latePinWindow(focusedWindows, rootlessWindowId)?.let { FocusedSearch.MissingRoot(it) } ?: FocusedSearch.None"))
        // The start reads only local state for its evidence: no root, no focus search, no refresh.
        val armBody = PasteSources.slice(tracker, "private fun armLatePinDiscovery(", "\n    }\n")
        assertTrue(armBody.contains("LatePinEvidence(focusRevision, pipe, fingerprint)"))
        assertTrue(armBody.contains("session.currentInputEditorInfo"))
        assertTrue(armBody.contains("FieldFingerprint(app, info.inputType, info.hintText?.toString().orEmpty(), info.imeOptions, info.fieldId)"))
        listOf("findFocus(", ".refresh()", ".root", "rootInActiveWindow", "service.windows").forEach { assertFalse(it, armBody.contains(it)) }
        assertTrue(tracker.contains("budgetMs = REFOCUS_WAIT_MS,"))
        assertTrue(tracker.contains("ThreadPoolExecutor(0, 1, 5L, TimeUnit.SECONDS, LinkedBlockingQueue())"))
    }

    @Test
    fun theProbeIsTheOnlyFocusSearchOffMainAndTouchesNoTrackerState() {
        val tracker = PasteSources.tracker
        val probe = PasteSources.slice(tracker, "private fun probeFocusedEditor(", "\n    }\n")
        assertTrue(probe.contains("service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)"))
        // Refreshed only when in the captured window, then the window focus read after the refresh.
        assertTrue(probe.contains("node.windowId == windowId && node.refresh()"))
        assertTrue(probe.contains("windowFocused = refreshed && isInFocusedWindow(windowId)"))
        listOf("pinnedTarget", "lastTarget", "focusRevision", "lastFocusNode", "latePinDiscovery", "refocusWait", "onLatePin").forEach {
            assertFalse("the probe touches $it", probe.contains(it))
        }
        assertTrue(tracker.contains("probe = ::probeFocusedEditor,"))
        assertTrue(tracker.contains("background = { discoveryExecutor.execute(it) },"))
        assertEquals("the tracker's one service-wide focus search is the probe", 1, Regex("""service\.findFocus\(""").findAll(tracker).count())
    }

    @Test
    fun adoptionOnMainMakesNoAccessibilityCallAndChecksEveryFact() {
        val adopt = PasteSources.slice(PasteSources.tracker, "private fun adoptDiscovered(", "\n    }\n")
        listOf("findFocus(", ".refresh()", ".root", "rootInActiveWindow", "service.windows", "isInFocusedWindow").forEach {
            assertFalse("adoption calls $it", adopt.contains(it))
        }
        assertTrue(adopt.contains("OwnFieldAdmission.searches(service.packageName, appPackage)"))
        assertTrue(adopt.contains("OwnFieldAdmission.accepts(service.packageName, appPackage, sample.viewId)"))
        assertTrue(adopt.contains("alreadyPinned = pinnedTarget != null,"))
        assertTrue(adopt.contains("sameWindow = sample.windowId == wait.windowId,"))
        assertTrue(adopt.contains("EditorRule.rejection(sample.editable, sample.focused, sample.visible, admitted)"))
        assertTrue(adopt.contains("focusMoved = focusRevision != evidence.focusRevision,"))
        assertTrue(adopt.contains("sessionLive = pipe != null && (service.inputMethod as? EditorInputSession)?.isLive(pipe) == true,"))
        assertTrue(adopt.contains("fingerprint = evidence.fingerprint,"))
        assertTrue(adopt.contains("nodeInputType = sample.inputType,") && adopt.contains("nodeHint = sample.hint,") && adopt.contains("nodeMultiLine = sample.multiLine,"))
        assertTrue(adopt.contains("fieldEvidence = fieldEvidence,"))
        // App and session alone never adopt (Codex 603 r1 P1): no other corroboration path.
        assertFalse(adopt.contains("lastFocusNode"))
        assertTrue(adopt.indexOf("if (outcome != PIN_OK || appPackage == null) return") < adopt.indexOf("pinResolvedTarget(snapshot, \"refocused\", discovered = evidence)"))
        assertTrue(adopt.contains("== DictationTargetPin.PINNED) onLatePin(LatePin(sample.viewId))"))
        // Every focus event of a searched app counts, before its source is read (a rootless window gives none).
        val remember = PasteSources.slice(PasteSources.tracker, "fun rememberEditableTarget(event: AccessibilityEvent): Boolean {", "\n    }\n")
        val bump = remember.indexOf("if (event.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED) focusRevision++")
        assertTrue(bump > remember.indexOf("OwnFieldAdmission.searches(") && bump < remember.indexOf("val source = event.source"))
    }

    @Test
    fun theDiscoveredPinIsWrittenThroughItsExactNodeAndNeverRefocused() {
        val tracker = PasteSources.tracker
        val read = PasteSources.slice(tracker, "fun <T> withPinnedNode(", "\n    }\n")
        val gate = read.indexOf("if ((requireWindowFocus || expected.late) && !isInFocusedWindow(expected.windowId)) return null")
        val branch = read.indexOf("expected.discoveredField?.let { field ->")
        assertTrue(gate in 0 until branch)
        assertTrue(branch < read.indexOf("findPinnedWindowRoot(expected)"))
        assertTrue(read.contains("refreshDiscoveredNode(expected.node, expected.packageName, expected.windowId, expected.className, expected.viewId)"))
        assertTrue(read.contains("return block(expected.node)"))
        val refocus = PasteSources.slice(tracker, "fun refocusPinnedNode(): RefocusResult {", "\n    }\n")
        assertTrue(refocus.indexOf("if (expected.discovered) return RefocusResult.DECLINED") in 0 until refocus.indexOf("RefocusGuards.firstRefusal("))
        // A discovered pin is a late pin: every read asks for window focus, the commit proves the node again.
        val resolve = PasteSources.slice(tracker, "private fun pinResolvedTarget(", "\n    }\n")
        assertTrue(resolve.contains("late = role == \"refocused\","))
        assertTrue(resolve.contains("discoveredField = discovered?.takeIf { role == \"refocused\" },"))
        // Every read before a write proves the field again; the verification read after it does not.
        assertTrue(read.contains("?: if (requireWindowFocus) discoveredFieldRefusal(field, expected.node) else null"))
        val refusal = PasteSources.slice(tracker, "private fun discoveredFieldRefusal(", "\n    }\n")
        assertTrue(refusal.contains("sessionLive = pipe != null && (service.inputMethod as? EditorInputSession)?.isLive(pipe) == true,"))
        assertTrue(refusal.contains("nodeInputType = node.inputType,") && refusal.contains("nodeHint = node.hintText?.toString(),") && refusal.contains("nodeMultiLine = node.isMultiLine,"))
        val probe = PasteSources.slice(tracker, "private fun probeFocusedEditor(", "\n    }\n")
        assertTrue(probe.contains("inputType = if (refreshed) node.inputType else 0,"))
    }

    @Test
    fun deliveryAdmissionTheReleaseAndTeardownEndTheWait() {
        val request = PasteSources.slice(PasteSources.runner, "fun requestInsertion(", "\n    }\n")
        val end = request.indexOf("tracker.endLatePinDiscovery()")
        assertTrue(end in 0 until request.indexOf("if (text.isBlank())"))
        val tracker = PasteSources.tracker
        assertTrue(PasteSources.slice(tracker, "fun clearPinnedTarget() {", "\n    }\n").contains("latePinDiscovery.end()"))
        val close = PasteSources.slice(tracker, "fun close() {", "\n    }\n")
        assertTrue(close.indexOf("latePinDiscovery.close()") in 0 until close.indexOf("discoveryExecutor.shutdownNow()"))
        // A window move ends it from the window list alone, never a root.
        val observe = PasteSources.slice(tracker, "fun observeLatePinWindow(event: AccessibilityEvent) {", "\n    }\n")
        assertTrue(observe.contains("val windowId = latePinDiscovery.armedWindowId ?: return"))
        assertTrue(observe.contains("if (!isInFocusedWindow(windowId)) {"))
        assertFalse(observe.contains(".root"))
        val service = PasteSources.service
        assertTrue(service.indexOf("tracker.observeLatePinWindow(event)") in 0 until service.indexOf("tracker.rememberEditableTarget(event)"))
    }
}
