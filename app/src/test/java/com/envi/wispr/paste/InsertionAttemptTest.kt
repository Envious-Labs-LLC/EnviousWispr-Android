package com.envi.wispr.paste

import com.envi.wispr.insertion.InsertionText
import com.envi.wispr.paste.AccessibilityInsertionRules.EditorRead
import com.envi.wispr.paste.AccessibilityInsertionRules.EditorSelection
import com.envi.wispr.paste.AccessibilityInsertionRules.Judgement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PRODUCT OUTCOME tests on the one-write loop (#141). When one of these fails the user sees their
 * words twice, or a write is sent after the deadline, or an older clipboard comes back over a newer one.
 */
class InsertionAttemptTest {

    /** A scripted editor. Every call is counted; the field is a real string the paste mutates. */
    private class FakeEditor(
        var field: String? = "Hi team, ",
        var hint: Boolean = false,
        var selection: EditorSelection? = EditorSelection(0, 0),
        var canPaste: Boolean = true,
        var present: Boolean = true,
        var pasteReturns: Boolean = true,
        var pasteMutates: Boolean = true,
        var pasteThrows: Boolean = false,
        var pasteTargetGoneOnce: Boolean = false,
        var stageReturns: Boolean = true,
        var stageThrows: Boolean = false,
        /** Android refuses the read-back: a second staging must then be refused, never guessed. */
        var clipboardUnreadableAfterFirstStaging: Boolean = false,
        /** Uncached window focus drops before Tick 1 stages, then returns before Tick 2 (#592). */
        var windowFocusLostBeforeStagingOnce: Boolean = false,
        /** Cached window focus is stale at Tick 1 locate, so uncached locate rejects Tick 1 (#592). */
        var locateUnfocusedOnce: Boolean = false,
        /** The caret moves between locateTarget and pre-stage validation, once. */
        var caretMovesBeforeStagingOnce: Boolean = false,
        /** The draft text changes between locateTarget and pre-stage validation, once. */
        var draftChangesBeforeStagingOnce: String? = null,
        /** The pinned node vanishes between locateTarget and pre-stage validation, once. */
        var targetGoneBeforeStagingOnce: Boolean = false,
        /** The pre-stage node read throws once before staging. */
        var pasteTargetReadyThrowsOnce: Boolean = false,
        /** The caret moves after staging, at the paste write boundary, once. */
        var caretMovesBeforePasteOnce: Boolean = false,
        /** A standard EditText advertises paste only once the clipboard holds something. */
        var pasteAdvertisedOnlyAfterStaging: Boolean = false,
        var readThrowsAfterWrite: Boolean = false,
        var locateThrowsOnce: Boolean = false,
        var commitEligible: Boolean = false,
        var commitThrows: Boolean = false,
        /** The pipe answers its surrounding-text read; false is an editor like Chromium that gives null. */
        var surroundingAvailable: Boolean = true,
        /**
         * Chrome's web input answers the surrounding read from a FROZEN pre-write snapshot: the
         * post-write read never grows to show the payload. When set, every surrounding read returns
         * this text at offset 0 (document start), while the node ([readTarget]) still holds the live
         * field. This is the stale-pipe MISS the node rescue exists for.
         */
        var frozenSurrounding: String? = null,
        /** Input finishes on the pipe between the eligibility check and the commit call, once. */
        var sessionChangesBeforeCommitOnce: Boolean = false,
        /** The editor applies the commit only when [applyLateCommit] is called, as a slow editor would. */
        var commitAppliesLate: Boolean = false,
        /** The captured input session is still the pipe's live one; false models focus leaving the field. */
        var commitSessionLive: Boolean = true,
        var readCostMs: Long = 0L,
        /** WhatsApp's empty compose box: the node reports this text, unflagged, while the field is empty. */
        var emptyNodeText: String? = null,
        /** The caret the node reports on [emptyNodeText]; null is a box never typed in. */
        var emptyNodeCaret: EditorSelection? = null,
        /** The node, read after the write, shows this instead of the field (a node that disagrees with the connection). */
        var nodeAfterWrite: String? = null,
        /** The hint the node declares once it holds text (WhatsApp declares "Message" then). */
        var declaredHint: String? = null,
        override val requiresVerifiedCommit: Boolean = false,
    ) : EditorWrites {
        var clock: Long = 0L
        var pastes = 0
        var commits = 0
        var surroundingReads = 0
        private var lateCommit: String? = null

        fun applyLateCommit() {
            lateCommit?.let(::mutate)
            lateCommit = null
        }
        var stagings = 0
        var staged: String? = null
        var written = false

        override fun locateTarget(): TargetState? {
            clock += readCostMs
            if (locateThrowsOnce) {
                locateThrowsOnce = false
                throw IllegalStateException("node went away")
            }
            if (locateUnfocusedOnce) {
                locateUnfocusedOnce = false
                return null
            }
            if (!present) return null
            if (emptyNodeText != null && field.isNullOrEmpty()) return TargetState(EditorRead(emptyNodeText, false), emptyNodeCaret)
            return TargetState(EditorRead(field, hint), selection)
        }

        override fun commitEligible(): Boolean = commitEligible

        override fun pasteTargetReady(
            expectedBaseline: String?,
            expectedSelection: EditorSelection?,
        ): Boolean {
            clock += readCostMs
            if (pasteTargetReadyThrowsOnce) {
                pasteTargetReadyThrowsOnce = false
                throw IllegalStateException("node read failed before staging")
            }
            if (windowFocusLostBeforeStagingOnce) {
                windowFocusLostBeforeStagingOnce = false
                return false
            }
            if (targetGoneBeforeStagingOnce) {
                targetGoneBeforeStagingOnce = false
                return false
            }
            if (caretMovesBeforeStagingOnce) {
                caretMovesBeforeStagingOnce = false
                selection = EditorSelection(3, 3)
            }
            draftChangesBeforeStagingOnce?.let { updated ->
                draftChangesBeforeStagingOnce = null
                field = updated
            }
            if (!present) return false
            val (currentText, currentHint, currentSelection) = if (emptyNodeText != null && field.isNullOrEmpty()) {
                Triple(emptyNodeText, false, emptyNodeCaret)
            } else {
                Triple(field, hint, selection)
            }
            val now = AccessibilityInsertionRules.snapshot(
                currentText,
                currentHint,
                currentSelection?.start ?: -1,
                currentSelection?.end ?: -1,
            )
            return now.baseline == expectedBaseline && now.selection == expectedSelection
        }

        /**
         * The pipe reads the editor's TRUE caret, which in this fake is the end of the field even
         * while the node reports 0/0 (Gmail's shape).
         */
        var textAfterCaret = ""

        override fun readSurrounding(beforeChars: Int, afterChars: Int): AccessibilityInsertionRules.SurroundingWindow? {
            clock += readCostMs
            surroundingReads += 1
            if (!surroundingAvailable || !present) return null
            val whole = frozenSurrounding ?: (field ?: "")
            val before = whole.takeLast(beforeChars)
            return AccessibilityInsertionRules.window(before + textAfterCaret, before.length, before.length, whole.length - before.length)
        }

        override fun stageClipboard(payload: String): Boolean {
            if (stageThrows) throw IllegalStateException("clipboard denied")
            stagings += 1
            if (!stageReturns) return false
            if (staged != null && clipboardUnreadableAfterFirstStaging) return false
            staged = payload
            return true
        }

        override fun paste(expectedBaseline: String?, expectedSelection: EditorSelection?): PasteOutcome {
            if (pasteTargetGoneOnce) {
                pasteTargetGoneOnce = false
                return PasteOutcome.TARGET_GONE
            }
            if (caretMovesBeforePasteOnce) {
                caretMovesBeforePasteOnce = false
                selection = EditorSelection(3, 3)
            }
            val now = AccessibilityInsertionRules.snapshot(field, hint, selection?.start ?: -1, selection?.end ?: -1)
            if (now.baseline != expectedBaseline || now.selection != expectedSelection) return PasteOutcome.CONTEXT_CHANGED
            val advertisesPaste = if (pasteAdvertisedOnlyAfterStaging) staged != null else canPaste
            if (!advertisesPaste) return PasteOutcome.REFUSED
            pastes += 1
            if (pasteThrows) throw IllegalStateException("binder died")
            if (!pasteReturns) return PasteOutcome.REFUSED
            if (pasteMutates) mutate(checkNotNull(staged))
            return PasteOutcome.ACCEPTED
        }

        override fun commit(payload: String): CommitOutcome {
            if (sessionChangesBeforeCommitOnce) {
                sessionChangesBeforeCommitOnce = false
                commitEligible = false
                return CommitOutcome.SESSION_CHANGED
            }
            commits += 1
            if (commitThrows) throw IllegalStateException("connection gone")
            if (commitAppliesLate) lateCommit = payload else mutate(payload)
            return CommitOutcome.SENT
        }

        /** The keyboard holds a half-typed word. */
        var holdsAWord = false
        /** An app that ignores the selection and takes the text at the caret. */
        var ignoresSelection = false
        /** The connection answers nothing once a join was sent. */
        var unreadableAfterAJoin = false
        /** Whether `selectRange` accepts a PASTE join range selection. */
        var selectRangeReturns = true
        var selectRangeCalls = 0
        /** Whether `abandonJoinSelection` can reach the focused node to restore selection. */
        var abandonJoinSelectionSucceeds = true
        var abandonJoinSelectionCalls = 0
        var advanceSelectionOnMutate = false
        private var activeSelectedJoin: EditorSelection? = null

        override fun composing(): Boolean = holdsAWord

        override fun commitOver(start: Int, end: Int, payload: String): CommitOutcome {
            if (!ignoresSelection) field = field.orEmpty().removeRange(start, end)
            return commit(payload).also { if (unreadableAfterAJoin) surroundingAvailable = false }
        }

        override fun selectRange(expectedBaseline: String?, start: Int, end: Int): Boolean {
            selectRangeCalls += 1
            if (!present || !selectRangeReturns || ignoresSelection) return false
            val now = AccessibilityInsertionRules.snapshot(field, hint, selection?.start ?: -1, selection?.end ?: -1)
            if (now.baseline != expectedBaseline || now.selection != EditorSelection(end, end)) return false
            val range = EditorSelection(start, end)
            selection = range
            activeSelectedJoin = range
            return true
        }

        override fun abandonJoinSelection(expectedBaseline: String?, join: PendingFullStop.Join): Boolean {
            if (join.start == join.end) return true
            abandonJoinSelectionCalls += 1
            if (!present || !abandonJoinSelectionSucceeds) return false
            val now = AccessibilityInsertionRules.snapshot(field, hint, selection?.start ?: -1, selection?.end ?: -1)
            if (now.baseline == expectedBaseline && now.selection == EditorSelection(join.start, join.end)) {
                selection = EditorSelection(join.end, join.end)
                activeSelectedJoin = null
            }
            return true
        }

        private fun mutate(payload: String) {
            written = true
            val selectedJoin = activeSelectedJoin
            activeSelectedJoin = null
            val current = field
            if (selectedJoin != null && current != null && !ignoresSelection &&
                selectedJoin.start in 0..current.length && selectedJoin.end in selectedJoin.start..current.length
            ) {
                field = current.substring(0, selectedJoin.start) + payload + current.substring(selectedJoin.end)
                val end = selectedJoin.start + payload.length
                selection = EditorSelection(end, end)
                return
            }
            // The real editor inserts at its true caret, which Gmail reports as 0/0: put it at the END.
            field = (field ?: "") + payload
            if (advanceSelectionOnMutate) {
                val end = (field ?: "").length
                selection = EditorSelection(end, end)
            }
        }

        override fun readTarget(): EditorRead? {
            clock += readCostMs
            if (readThrowsAfterWrite && written) throw IllegalStateException("stale node")
            if (!present) return null
            if (emptyNodeText != null && field.isNullOrEmpty()) return EditorRead(emptyNodeText, false)
            if (written) nodeAfterWrite?.let { return EditorRead(it, false, declaredHint) }
            return EditorRead(field, hint, declaredHint)
        }

        override fun commitSessionLive(): Boolean = commitSessionLive

        /** #201: what the focus try answers. ACCEPTED, REJECTED and THREW count as a sent action. */
        var refocusResult: RefocusResult = RefocusResult.DECLINED

        /** An ACCEPTED action brings the pinned editor back, as handing focus back from a sibling would. */
        var refocusBringsTheEditorBack: Boolean = false
        var refocusCalls = 0
        var refocusActionsSent = 0

        override fun refocusOriginal(): RefocusResult {
            refocusCalls += 1
            if (refocusResult.sentAnAction) refocusActionsSent += 1
            if (refocusResult == RefocusResult.THREW) throw IllegalStateException("focus threw")
            if (refocusResult == RefocusResult.ACCEPTED && refocusBringsTheEditorBack) present = true
            return refocusResult
        }

        override fun now(): Long = clock
    }

    private fun attempt(editor: FakeEditor, text: String = "and I will", deadline: Long = 2_500L) =
        InsertionAttempt(editor, text, smartInsertion = false, deadlineMs = deadline)

    // ---- WhatsApp: an empty compose box whose node reports its placeholder as plain text ----------

    private fun whatsApp(text: String, nodeAfterWrite: String? = null, declaredHint: String? = "Message"): Pair<FakeEditor, InsertionAttempt> {
        val editor = FakeEditor(field = "", commitEligible = true, emptyNodeText = "Message", nodeAfterWrite = nodeAfterWrite, declaredHint = declaredHint)
        return editor to InsertionAttempt(editor, text, smartInsertion = false, deadlineMs = 2_500L, captureObservation = true)
    }

    @Test fun anEmptyWhatsAppBoxIsObservedAsEmpty() {
        val (editor, attempt) = whatsApp("I spoke to Kairov today.")
        assertTrue(attempt.tick() is InsertionAttempt.Tick.Verified)
        assertEquals("I spoke to Kairov today.", editor.field)
        val observation = checkNotNull(attempt.observation)
        assertEquals("I spoke to Kairov today.", observation.text)
        assertEquals(0, observation.start)
    }

    @Test fun aWhatsAppWriteTheNodeDoesNotShowIsNotObserved() {
        val (_, attempt) = whatsApp("I spoke to Kairov today.", nodeAfterWrite = "I spoke to Kairov today. Older paragraph.")
        assertTrue(attempt.tick() is InsertionAttempt.Tick.Verified)
        assertNull(attempt.observation)
        assertEquals("node_disagrees_after_write", attempt.observationRejection)
    }

    /** Codex review: caret-less draft text the connection missed is never the field's declared hint. */
    @Test fun aCaretLessDraftThatIsNotTheDeclaredHintIsNotObserved() {
        val (_, attempt) = whatsApp("go go", declaredHint = "Type here")
        assertTrue(attempt.tick() is InsertionAttempt.Tick.Verified)
        assertNull(attempt.observation)
        assertEquals("placeholder_not_declared_hint", attempt.observationRejection)
    }

    /** #589: a caret on the node does not make a prompt a draft; only the input connection says the box is empty. */
    @Test fun onlyAnEmptyConnectionMakesTheNodeTextAPlaceholder() {
        fun of(hintFlag: Boolean, window: AccessibilityInsertionRules.SurroundingWindow?) =
            AccessibilityInsertionRules.placeholderOf(EditorRead("Message", hintFlag), window)
        assertEquals("Message", of(false, AccessibilityInsertionRules.SurroundingWindow("", "", "", 0)))
        assertNull(of(false, AccessibilityInsertionRules.SurroundingWindow("Hi", "", "", 0)))
        assertNull(of(false, AccessibilityInsertionRules.SurroundingWindow("", "", "", 5)))
        assertNull(of(true, AccessibilityInsertionRules.SurroundingWindow("", "", "", 0)))
        assertNull(of(false, null))
    }

    /** A box just emptied: the node still reports a caret on [nodeText] while the connection is empty. */
    private fun justEmptied(
        text: String = "I spoke to Kairov today.",
        nodeText: String = "Message",
        nodeAfterWrite: String? = null,
        smartInsertion: Boolean = false,
    ): Pair<FakeEditor, InsertionAttempt> {
        val editor = FakeEditor(field = "", commitEligible = true, emptyNodeText = nodeText,
            emptyNodeCaret = EditorSelection(nodeText.length, nodeText.length),
            nodeAfterWrite = nodeAfterWrite, declaredHint = "Message")
        return editor to InsertionAttempt(editor, text, smartInsertion, deadlineMs = 2_500L, captureObservation = true)
    }

    /** #589: WhatsApp keeps a caret on its prompt for a few seconds after the box is emptied. */
    @Test fun aBoxJustEmptiedIsStillObservedAsEmpty() {
        val (_, attempt) = justEmptied()
        assertTrue(attempt.tick() is InsertionAttempt.Tick.Verified)
        val observation = checkNotNull(attempt.observation)
        assertEquals("I spoke to Kairov today.", observation.text)
        assertEquals(0, observation.start)
    }

    @Test fun aPromptWithACaretIsNotTreatedAsWordsBeforeTheSentence() {
        val (editor, attempt) = justEmptied(text = "The blue kite is above the old bridge.", smartInsertion = true)
        assertTrue(attempt.tick() is InsertionAttempt.Tick.Verified)
        assertEquals("The blue kite is above the old bridge. ", editor.field)
    }

    @Test fun aDeletedDraftTheNodeStillShowsIsNotObserved() {
        val (_, attempt) = justEmptied(nodeText = "See you at five")
        assertTrue(attempt.tick() is InsertionAttempt.Tick.Verified)
        assertNull(attempt.observation)
        assertEquals("placeholder_not_declared_hint", attempt.observationRejection)
    }

    /** The connection says empty while the box holds real words: the node afterwards holds more than it read. */
    @Test fun aConnectionWronglyEmptyOverRealTextIsNotObserved() {
        val (_, attempt) = justEmptied(nodeText = "See you at five",
            nodeAfterWrite = "See you at fiveI spoke to Kairov today.")
        assertTrue(attempt.tick() is InsertionAttempt.Tick.Verified)
        assertNull(attempt.observation)
        assertEquals("node_disagrees_after_write", attempt.observationRejection)
    }

    // ---- #201: a sibling field in the same window holds input focus when the take stops ----------------

    @Test fun firstNotesParagraphMustContainExactlyTheInsertedWordsOnce() {
        for ((readback, verified) in listOf("First.\n" to true, "First.\n\n" to false, "Firs\n" to false, "First.First.\n" to false)) {
            val editor = FakeEditor(field = "", selection = EditorSelection(0, 0), commitEligible = true,
                requiresVerifiedCommit = true, commitAppliesLate = true, frozenSurrounding = "")
            val attempt = InsertionAttempt(editor, "First.", smartInsertion = true, deadlineMs = 2500L)
            assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
            editor.field = readback
            assertEquals(verified, attempt.tick() is InsertionAttempt.Tick.Verified)
            assertEquals(1, editor.commits)
        }
    }

    @Test fun secondNotesDictationVerifiesOnlyTheExactAppendWithOneParagraphEnding() {
        val before = "Meet me at gate two. "
        val words = "The purple lantern is beside the quiet garden."
        for ((after, verified) in listOf(
            before + words + "\n" to true,
            before to false,
            before + words + words + "\n" to false,
            before + words + "\n\n" to false,
            before + words.dropLast(1) + "\n" to false,
            before.trimEnd() + words + "\n" to false,
        )) {
            val editor = FakeEditor(field = before, commitEligible = true, requiresVerifiedCommit = true,
                commitAppliesLate = true)
            val attempt = InsertionAttempt(editor, words, smartInsertion = true, deadlineMs = 2500L)
            assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
            editor.field = after
            assertEquals(after, verified, attempt.tick() is InsertionAttempt.Tick.Verified)
            assertEquals(1, editor.commits)
        }
    }

    @Test fun paragraphBreakAloneCannotVerifyAnEmptyNotesCommit() {
        val editor = FakeEditor(field = "gate", requiresVerifiedCommit = true, commitEligible = true,
            commitAppliesLate = true)
        val attempt = InsertionAttempt(editor, "gate", smartInsertion = true, deadlineMs = 2500L)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertTrue(attempt.verification!!.insertedText.isBlank())
        editor.field = "gate\n"
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(1, editor.commits)
    }

    @Test fun anUnreadableNotesCommitIsNeverTrustedOrRepeated() {
        val editor = FakeEditor(commitEligible = true, surroundingAvailable = false, readThrowsAfterWrite = true,
            requiresVerifiedCommit = true)
        val attempt = attempt(editor, deadline = 300L)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        editor.clock = 250L
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        editor.clock = 300L
        assertEquals(InsertionAttempt.Tick.Expired(true), attempt.tick())
        assertEquals(1, editor.commits)
        assertEquals(0, editor.stagings)
    }

    @Test fun missingOriginalNotesConnectionCannotFallThroughToPaste() {
        val editor = FakeEditor(commitEligible = false, requiresVerifiedCommit = true)
        val result = InsertionAttempt(editor, "new words", true, 2500L).tick()
        assertEquals(InsertionAttempt.Tick.Expired(false), result)
        assertEquals(0, editor.commits)
        assertEquals(0, editor.stagings)
    }

    @Test
    fun aSiblingFocusedFieldIsRefocusedOnceThenTheWordsArePastedNeverCommitted() {
        val editor = FakeEditor(present = false, commitEligible = true).apply {
            refocusResult = RefocusResult.ACCEPTED
            refocusBringsTheEditorBack = true
        }
        val attempt = attempt(editor)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(1, editor.refocusActionsSent)
        // COMMIT would have been eligible, but after a focus action the input session may still be the sibling's.
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), attempt.tick())
        assertEquals(0, editor.commits)
        assertEquals(1, editor.pastes)
        assertEquals(1, editor.refocusActionsSent)
        assertEquals(RefocusResult.ACCEPTED, attempt.refocusResult)
        assertEquals("Hi team, and I will", editor.field)
    }

    @Test
    fun aGuardRefusalSpendsNothingAndAskingAgainCanStillRecover() {
        val editor = FakeEditor(present = false)
        val attempt = attempt(editor)
        repeat(3) { assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick()) }
        assertEquals(3, editor.refocusCalls)
        assertEquals(0, editor.refocusActionsSent)
        // The window finally holds focus and a sibling has it: the same attempt still gets its one action.
        editor.refocusResult = RefocusResult.ACCEPTED
        editor.refocusBringsTheEditorBack = true
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(1, editor.refocusActionsSent)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), attempt.tick())
    }

    @Test
    fun aRejectedFocusActionIsNeverRepeatedAndTheAttemptEndsOnTheClipboardPath() {
        val editor = FakeEditor(present = false).apply { refocusResult = RefocusResult.REJECTED }
        val attempt = attempt(editor)
        repeat(6) { assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick()) }
        assertEquals(1, editor.refocusCalls)
        assertEquals(1, editor.refocusActionsSent)
        assertEquals(RefocusResult.REJECTED, attempt.refocusResult)
        editor.clock = 2_500L
        assertEquals(InsertionAttempt.Tick.Expired(false), attempt.tick())
        assertEquals(0, editor.pastes)
        assertEquals(0, editor.commits)
    }

    @Test
    fun aThrowingFocusActionSpendsTheActionAndLaterTicksStillPasteOnly() {
        val editor = FakeEditor(present = false, commitEligible = true).apply { refocusResult = RefocusResult.THREW }
        val attempt = attempt(editor)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(RefocusResult.THREW, attempt.refocusResult)
        // The throw may have moved focus: the editor is back, and the next tick must not commit through a stale session.
        editor.present = true
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), attempt.tick())
        assertEquals(1, editor.refocusCalls)
        assertEquals(0, editor.commits)
    }

    @Test
    fun anAcceptedFocusThatNeverBringsTheEditorBackIsNotRepeated() {
        val editor = FakeEditor(present = false).apply { refocusResult = RefocusResult.ACCEPTED }
        val attempt = attempt(editor)
        repeat(6) { assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick()) }
        assertEquals(1, editor.refocusCalls)
    }

    @Test
    fun noFocusActionIsSentOnceTheDeadlinePassedDuringTheLocate() {
        val editor = FakeEditor(present = false, readCostMs = 3_000L).apply { refocusResult = RefocusResult.ACCEPTED }
        val attempt = attempt(editor)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(0, editor.refocusCalls)
    }

    @Test
    fun anEditorThatIsAlreadyFocusedIsNeverRefocusedAndStillCommitsWhenEligible() {
        val editor = FakeEditor(commitEligible = true).apply { refocusResult = RefocusResult.ACCEPTED }
        val attempt = attempt(editor)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.COMMIT), attempt.tick())
        assertEquals(0, editor.refocusCalls)
        assertEquals(1, editor.commits)
    }

    @Test
    fun pasteThatLandsIsVerifiedOnTheFirstTickWithOneWrite() {
        val editor = FakeEditor()
        val attempt = attempt(editor)
        val tick = attempt.tick()
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), tick)
        assertEquals(1, editor.pastes)
        assertEquals(1, attempt.writeCount)
        assertEquals(InsertionAttempt.Returned.TRUE, attempt.returned)
        assertEquals("Hi team, and I will", editor.field)
    }

    @Test
    fun pasteRefusedByTheEditorEndsTheAttemptWithNoFurtherWrite() {
        val editor = FakeEditor(pasteReturns = false)
        val attempt = attempt(editor)
        assertEquals(InsertionAttempt.Tick.Rejected, attempt.tick())
        assertEquals(InsertionAttempt.Returned.FALSE, attempt.returned)
        assertFalse(attempt.written)
        assertEquals(1, attempt.writeCount)
        assertEquals("and I will", editor.staged)
    }

    @Test
    fun pasteThatThrowsIsTreatedAsWrittenAndNeverRetried() {
        val editor = FakeEditor(pasteThrows = true)
        val attempt = attempt(editor)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertNotNull(attempt.verification)
        assertEquals(InsertionAttempt.Returned.THREW, attempt.returned)
        assertTrue(attempt.written)
        repeat(5) { attempt.tick() }
        assertEquals(1, editor.pastes)
        assertEquals(1, attempt.writeCount)
    }

    @Test
    fun pasteAcceptedButNotYetVisibleKeepsJudgingWithoutAnotherWrite() {
        val editor = FakeEditor(pasteMutates = false)
        val attempt = attempt(editor)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(Judgement.MISS, attempt.lastJudgement)
        repeat(3) { assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick()) }
        assertEquals(1, editor.pastes)
        // The words arrive late; the next judge sees them.
        editor.field = "Hi team, and I will"
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), attempt.tick())
        assertEquals(1, attempt.writeCount)
    }

    @Test
    fun readThrowingAfterTheWriteIsUnreadableAndNeverWritesAgain() {
        val editor = FakeEditor(readThrowsAfterWrite = true)
        val attempt = attempt(editor)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(Judgement.UNREADABLE, attempt.lastJudgement)
        repeat(3) { assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick()) }
        assertEquals(1, editor.pastes)
        assertEquals(1, attempt.writeCount)
        assertTrue(attempt.written)
    }

    @Test
    fun readThrowingBeforeTheWriteRetriesPreparationThenWritesOnce() {
        val editor = FakeEditor(locateThrowsOnce = true)
        val attempt = attempt(editor)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(0, attempt.writeCount)
        assertNull(attempt.verification)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), attempt.tick())
        assertEquals(1, attempt.writeCount)
    }

    @Test
    fun commitThatThrowsIsWrittenAndNeverRetried() {
        val editor = FakeEditor(commitEligible = true, commitThrows = true)
        val attempt = attempt(editor)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(InsertionRoute.COMMIT, attempt.route)
        assertEquals(InsertionAttempt.Returned.THREW, attempt.returned)
        repeat(4) { attempt.tick() }
        assertEquals(1, editor.commits)
        assertEquals(0, editor.pastes)
        assertEquals(0, editor.stagings)
    }

    @Test
    fun commitThatLandsIsVerifiedWithoutTouchingTheClipboard() {
        val editor = FakeEditor(commitEligible = true)
        val attempt = attempt(editor)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.COMMIT), attempt.tick())
        assertEquals(InsertionAttempt.Returned.VOID, attempt.returned)
        assertEquals(InsertionAttempt.Evidence.SURROUNDING, attempt.evidence)
        assertEquals(0, editor.stagings)
        assertEquals(1, attempt.writeCount)
        assertEquals("Hi team, and I will", editor.field)
    }

    @Test
    fun commitComposesTheSeamFromThePipeNotFromTheNodeCaret() {
        // The node says 0/0 (Gmail); the pipe says the caret is at the end after "Hi team, ". The
        // smart seam is repaired against the pipe's read: no leading space, one trailing space.
        val editor = FakeEditor(commitEligible = true)
        val attempt = InsertionAttempt(editor, "and I will", smartInsertion = true, deadlineMs = 2_500L)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.COMMIT), attempt.tick())
        assertEquals("Hi team, and I will ", editor.field)
        assertEquals(2, editor.surroundingReads)
    }

    @Test
    fun commitWithoutASurroundingReadIsJudgedByTheNode() {
        val editor = FakeEditor(commitEligible = true, surroundingAvailable = false)
        val attempt = attempt(editor)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.COMMIT), attempt.tick())
        assertEquals(InsertionAttempt.Evidence.NODE, attempt.evidence)
        assertEquals(1, editor.commits)
    }


    @Test
    fun aChromeStalePipeMissIsRescuedByTheNodeAndDeliveredByCommit() {
        // Chrome answers the post-write surrounding read with the PRE-write text at offset 0, so
        // judgeWindow sees a document-start read too short to hold the payload and returns MISS. The
        // node holds the field's real text and verifies it: the take is delivered by COMMIT through the
        // node, never dropped to the clipboard, with exactly one write.
        val editor = FakeEditor(commitEligible = true, frozenSurrounding = "Hi team, ")
        val attempt = attempt(editor)
        val tick = attempt.tick()
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.COMMIT), tick)
        assertEquals(InsertionAttempt.Evidence.NODE, attempt.evidence)
        assertEquals(Judgement.VERIFIED, attempt.lastJudgement)
        assertEquals(1, editor.commits)
        assertEquals(0, editor.pastes)
        assertEquals("Hi team, and I will", editor.field)
    }

    @Test
    fun aGenuineCommitMissWithTheSameStalePipeIsNotRescuedAndKeepsTheClipboardFallback() {
        // The pipe is stale AND the field truly does not hold the words (a real dropped write): the
        // node reads a MISS too, the rescue declines, and the take keeps judging toward the clipboard
        // fallback rather than trusting a write that never landed. Still exactly one write.
        val editor = FakeEditor(commitEligible = true, frozenSurrounding = "Hi team, ", commitAppliesLate = true)
        val attempt = attempt(editor)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(Judgement.MISS, attempt.lastJudgement)
        assertEquals(InsertionAttempt.Evidence.SURROUNDING, attempt.evidence)
        assertEquals(1, editor.commits)
    }

    @Test
    fun aSessionThatMovesBeforeTheCommitWritesNothingAndTheNextTickPastes() {
        val editor = FakeEditor(commitEligible = true, sessionChangesBeforeCommitOnce = true)
        val attempt = attempt(editor)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(0, attempt.writeCount)
        assertEquals(null, attempt.verification)
        assertEquals(0, editor.commits)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), attempt.tick())
        assertEquals(0, editor.commits)
        assertEquals(1, editor.pastes)
        assertEquals(1, attempt.writeCount)
    }

    @Test
    fun aCommitTheEditorHasNotAppliedYetKeepsJudgingWithoutASecondWrite() {
        val editor = FakeEditor(commitEligible = true, commitAppliesLate = true)
        val attempt = attempt(editor, deadline = 500L)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(AccessibilityInsertionRules.Judgement.MISS, attempt.lastJudgement)
        assertEquals(1, editor.commits)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        editor.applyLateCommit()
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.COMMIT), attempt.tick())
        assertEquals(1, editor.commits)
        assertEquals(0, editor.stagings)
        assertEquals(1, attempt.writeCount)
    }

    @Test
    fun targetNotPresentWaitsWithoutWritingUntilTheDeadline() {
        val editor = FakeEditor(present = false)
        val attempt = attempt(editor, deadline = 300L)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        editor.clock = 300L
        assertEquals(InsertionAttempt.Tick.Expired(written = false), attempt.tick())
        assertEquals(0, attempt.writeCount)
    }

    @Test
    fun aReadThatConsumesTheBudgetForbidsTheWrite() {
        val editor = FakeEditor(readCostMs = 400L)
        val attempt = attempt(editor, deadline = 300L)
        assertEquals(InsertionAttempt.Tick.Expired(written = false), attempt.tick())
        assertEquals(0, editor.pastes)
        assertEquals(0, attempt.writeCount)
    }

    @Test
    fun aWriteThatOverrunsTheDeadlineIsStillJudgedAndFlagged() {
        val editor = FakeEditor()
        // The paste itself is slow: the clock passes the deadline inside the write.
        val slow = object : EditorWrites by editor {
            override fun paste(expectedBaseline: String?, expectedSelection: EditorSelection?): PasteOutcome {
                editor.clock = 500L
                return editor.paste(expectedBaseline, expectedSelection)
            }
        }
        val slowAttempt = InsertionAttempt(slow, "and I will", smartInsertion = false, deadlineMs = 100L)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), slowAttempt.tick())
        assertTrue(slowAttempt.overrun)
        assertEquals(1, slowAttempt.writeCount)
        // Two-way control: an ordinary paste inside the budget is not flagged.
        val prompt = attempt(FakeEditor())
        prompt.tick()
        assertFalse(prompt.overrun)
    }

    @Test
    fun stagingFailureWritesNothing() {
        val editor = FakeEditor(stageReturns = false)
        val attempt = attempt(editor)
        assertEquals(InsertionAttempt.Tick.StagingFailed, attempt.tick())
        assertEquals(0, editor.pastes)
        val throwing = FakeEditor(stageThrows = true)
        assertEquals(InsertionAttempt.Tick.StagingFailed, attempt(throwing).tick())
        assertEquals(0, throwing.pastes)
    }

    /**
     * REPRODUCIBLE (Codex code review, round 1): a standard EditText reports ACTION_PASTE only while
     * the clipboard holds something, so on an empty clipboard the first read says "cannot paste" and
     * the read after staging says "can". Revert that turns this red: checking the pre-staging read.
     */
    @Test
    fun pasteAdvertisedOnlyAfterStagingStillLands() {
        val editor = FakeEditor(pasteAdvertisedOnlyAfterStaging = true)
        val attempt = attempt(editor)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), attempt.tick())
        assertEquals(1, editor.pastes)
        assertEquals(1, attempt.writeCount)
    }

    /**
     * HYPOTHETICAL (Codex code review, round 2): the node vanishes between the read and the paste
     * call. ACTION_PASTE was never invoked, so nothing was mutated and the next tick may prepare
     * again. Revert that turns this red: treating a missing node as the editor's own "false".
     */
    @Test
    fun targetGoneAtThePasteCallRetriesPreparationWithoutCountingAWrite() {
        val editor = FakeEditor(pasteTargetGoneOnce = true)
        val attempt = attempt(editor)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(0, attempt.writeCount)
        assertNull(attempt.verification)
        assertFalse(attempt.written)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), attempt.tick())
        assertEquals(1, attempt.writeCount)
        assertEquals(1, editor.pastes)
    }

    /**
     * Round 9: an editor that exposes null text and no hint (some web views) still gets its paste;
     * the boundary comparison is null-to-null, not null-to-empty. The fake derives its baseline the
     * way the service does, through AccessibilityInsertionRules.snapshot.
     */
    @Test
    fun nullTextEditorStillGetsThePaste() {
        val editor = FakeEditor(field = null, selection = EditorSelection(0, 0), pasteMutates = false)
        val attempt = attempt(editor)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(1, editor.pastes)
        assertEquals(1, attempt.writeCount)
        assertEquals(Judgement.UNREADABLE, attempt.lastJudgement)
    }

    @Test
    fun pasteNotAdvertisedIsRejectedWithTheWordsStaged() {
        val editor = FakeEditor(canPaste = false)
        assertEquals(InsertionAttempt.Tick.Rejected, attempt(editor).tick())
        assertEquals("and I will", editor.staged)
        assertEquals(0, editor.pastes)
    }

    @Test
    fun deadlineAfterAWrittenButUnconfirmedPasteReportsWritten() {
        val editor = FakeEditor(pasteMutates = false)
        val attempt = attempt(editor, deadline = 300L)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        editor.clock = 300L
        assertEquals(InsertionAttempt.Tick.Expired(written = true), attempt.tick())
        assertEquals(1, attempt.writeCount)
    }

    @Test
    fun aCleanCommitIntoAnUnreadableFieldIsTrustedOnExpiryNotDroppedToClipboard() {
        // Chrome's web input: the commit is accepted through the connection, but every read-back is
        // null (surrounding pipe gives nothing, the node throws), so the field stays UNREADABLE to the
        // deadline. The words are in the box; the app must trust the commit, not warn and copy (issue).
        val editor = FakeEditor(commitEligible = true, surroundingAvailable = false, readThrowsAfterWrite = true)
        val attempt = attempt(editor, deadline = 300L)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(Judgement.UNREADABLE, attempt.lastJudgement)
        editor.clock = 300L
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.COMMIT), attempt.tick())
        assertEquals(InsertionAttempt.Evidence.COMMIT_TRUSTED, attempt.evidence)
        assertEquals(1, editor.commits)
        assertEquals(1, attempt.writeCount)
        assertEquals(0, editor.stagings)
    }

    @Test
    fun aCleanCommitIntoAnUnreadableFieldIsTrustedWellBeforeTheDeadline() {
        // The point of the whole change: Chrome's unreadable box is trusted after a short grace, not
        // after the full 2.5 s deadline, so the recorder does not stall. Deadline is the real 2500 ms.
        val editor = FakeEditor(commitEligible = true, surroundingAvailable = false, readThrowsAfterWrite = true)
        val attempt = attempt(editor, deadline = 2_500L)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(Judgement.UNREADABLE, attempt.lastJudgement)
        editor.clock = 250L
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.COMMIT), attempt.tick())
        assertEquals(InsertionAttempt.Evidence.COMMIT_TRUSTED, attempt.evidence)
        assertTrue("trusted long before the 2500ms deadline", editor.clock < 2_500L)
    }

    @Test
    fun aCommitStillUnreadableButInsideTheGraceIsNotYetTrusted() {
        // Before the grace elapses, a slow editor still has the chance to reveal a readable text or a
        // MISS, so we keep waiting rather than trusting instantly.
        val editor = FakeEditor(commitEligible = true, surroundingAvailable = false, readThrowsAfterWrite = true)
        val attempt = attempt(editor, deadline = 2_500L)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        editor.clock = 125L
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
    }

    @Test
    fun aCommitThatEverReadBackAMissIsNeverTrustedOnExpiry() {
        // A MISS is real evidence the editor changed or dropped the payload, so a later unreadable tick
        // must not launder it into a trusted commit: the clipboard fallback stays.
        val editor = FakeEditor(commitEligible = true, surroundingAvailable = false, commitAppliesLate = true)
        val attempt = attempt(editor, deadline = 300L)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(Judgement.MISS, attempt.lastJudgement)
        editor.clock = 300L
        assertEquals(InsertionAttempt.Tick.Expired(written = true), attempt.tick())
    }

    @Test
    fun anUnreadablePasteIsNeverTrustedOnExpiry() {
        // Only the COMMIT route (the input connection) is trusted; a clipboard PASTE that cannot be
        // read back keeps the clipboard fallback.
        val editor = FakeEditor(readThrowsAfterWrite = true)
        val attempt = attempt(editor, deadline = 300L)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(InsertionRoute.PASTE, attempt.route)
        assertEquals(Judgement.UNREADABLE, attempt.lastJudgement)
        editor.clock = 300L
        assertEquals(InsertionAttempt.Tick.Expired(written = true), attempt.tick())
    }

    @Test
    fun aCommitIntoADeadSessionIsNeverTrustedEvenWhenUnreadable() {
        // The connection can be discarded server-side just after the local liveness check, so commit
        // still returns SENT into nothing (Codex review 2026-09-15). If the session is no longer live
        // at expiry, focus left the field and nothing vouches for delivery: the clipboard fallback stands.
        val editor = FakeEditor(
            commitEligible = true,
            surroundingAvailable = false,
            readThrowsAfterWrite = true,
            commitSessionLive = false,
        )
        val attempt = attempt(editor, deadline = 300L)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(Judgement.UNREADABLE, attempt.lastJudgement)
        editor.clock = 300L
        assertEquals(InsertionAttempt.Tick.Expired(written = true), attempt.tick())
    }

    @Test
    fun aCommitThatThrewIsNeverTrustedOnExpiry() {
        // THREW means the connection was gone, so the write most likely never landed: never trust it.
        val editor = FakeEditor(commitEligible = true, surroundingAvailable = false, commitThrows = true)
        val attempt = attempt(editor, deadline = 300L)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(InsertionAttempt.Returned.THREW, attempt.returned)
        editor.clock = 300L
        assertEquals(InsertionAttempt.Tick.Expired(written = true), attempt.tick())
    }

    /**
     * The caret moves between the composing read and the paste call. The write boundary sees it
     * (CONTEXT_CHANGED), nothing is written, and the next tick composes against the new caret and
     * stages the literal words, which then land. Round 8 of the code review: a stale smart payload
     * can drop a seam word, so it is never pasted at a caret it was not composed for.
     */
    @Test
    fun caretMovedAtTheWriteBoundaryIsNeverPastedWithTheStalePayload() {
        val editor = FakeEditor(field = "Hi team,", selection = EditorSelection(8, 8), caretMovesBeforePasteOnce = true)
        val attempt = InsertionAttempt(editor, "and I will", smartInsertion = true, deadlineMs = 2_500L)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(0, editor.pastes)
        assertEquals(0, attempt.writeCount)
        assertNull(attempt.verification)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), attempt.tick())
        assertEquals(1, editor.pastes)
        // Composed for the NEW caret (3/3, after "Hi "): no leading space, a trailing one before "team,".
        assertEquals("and I will ", editor.staged)
        assertEquals("and I will ", attempt.verification?.insertedText)
        assertEquals(2, editor.stagings)

        // Two-way control: with the caret still, the smart payload (a space on each side, because the
        // caret sits after a comma at the end of the field) is what is staged and pasted.
        val still = FakeEditor(field = "Hi team,", selection = EditorSelection(8, 8))
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), InsertionAttempt(still, "and I will", smartInsertion = true, deadlineMs = 2_500L).tick())
        assertEquals(" and I will ", still.staged)
        assertEquals(1, still.stagings)
    }

    /**
     * Round 8 of the code review: a paste on a later tick delivers whatever the clipboard holds
     * THEN, so it needs confirmed ownership. Android refuses the read-back on the founder's phone;
     * the second staging is refused and nothing is pasted rather than an unknown clip.
     */
    @Test
    fun retryWithAnUnreadableClipboardNeverPastes() {
        val editor = FakeEditor(pasteTargetGoneOnce = true, clipboardUnreadableAfterFirstStaging = true)
        val attempt = attempt(editor)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(InsertionAttempt.Tick.StagingFailed, attempt.tick())
        assertEquals(0, editor.pastes)
        assertEquals(0, attempt.writeCount)
    }

    /**
     * Round 8 negative control for CONTEXT_CHANGED after staging: once Tick 1 already overwrote the
     * clipboard, a caret move at the post-stage paste boundary still cannot re-stage or paste on
     * Tick 2 when Android 10+ denies primaryClip read-back.
     */
    @Test
    fun caretMovedAfterStagingWithUnreadableClipboardNeverPastes() {
        val editor = FakeEditor(
            field = "Hi team,",
            selection = EditorSelection(8, 8),
            caretMovesBeforePasteOnce = true,
            clipboardUnreadableAfterFirstStaging = true,
        )
        val attempt = InsertionAttempt(editor, "and I will", smartInsertion = true, deadlineMs = 2_500L)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(1, editor.stagings)
        assertEquals(0, editor.pastes)
        assertNull(attempt.verification)
        assertEquals(InsertionAttempt.Tick.StagingFailed, attempt.tick())
        assertEquals(0, editor.pastes)
        assertEquals(0, attempt.writeCount)
    }

    /**
     * PASTE-1 regression: when the caret moves, the draft text changes, or the pinned node goes
     * away/throws between locateTarget and staging, pre-stage validation waits without touching the
     * clipboard so Tick 2 still gets the first staging under Android 10+ clipboard read denial and
     * delivers the freshly composed payload instead of aborting or stranding smart-spaced text.
     */
    @Test
    fun targetChangeBeforeStagingWithUnreadableClipboardWaitsWithoutStagingAndDeliversOnRetry() {
        val movedCaret = FakeEditor(
            field = "Hi team,",
            selection = EditorSelection(8, 8),
            caretMovesBeforeStagingOnce = true,
            clipboardUnreadableAfterFirstStaging = true,
        )
        val movedAttempt = InsertionAttempt(movedCaret, "and I will", smartInsertion = true, deadlineMs = 2_500L)
        assertEquals(InsertionAttempt.Tick.Waiting, movedAttempt.tick())
        assertEquals(0, movedCaret.stagings)
        assertNull(movedCaret.staged)
        assertEquals(0, movedCaret.pastes)
        assertEquals(0, movedAttempt.writeCount)
        assertNull(movedAttempt.verification)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), movedAttempt.tick())
        assertEquals(1, movedCaret.stagings)
        assertEquals(1, movedCaret.pastes)
        assertEquals("and I will ", movedCaret.staged)
        assertEquals("and I will ", movedAttempt.verification?.insertedText)

        // Keep the caret fixed at 8/8 while only the draft changes ("Hi team," -> "Hi team ") so
        // this independently exercises the baseline comparison without relying on a selection move.
        val changedDraft = FakeEditor(
            field = "Hi team,",
            selection = EditorSelection(8, 8),
            draftChangesBeforeStagingOnce = "Hi team ",
            clipboardUnreadableAfterFirstStaging = true,
        )
        val draftAttempt = InsertionAttempt(changedDraft, "and I will", smartInsertion = true, deadlineMs = 2_500L)
        assertEquals(InsertionAttempt.Tick.Waiting, draftAttempt.tick())
        assertEquals(0, changedDraft.stagings)
        assertNull(changedDraft.staged)
        assertEquals(EditorSelection(8, 8), changedDraft.selection)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), draftAttempt.tick())
        assertEquals(1, changedDraft.stagings)
        assertEquals(1, changedDraft.pastes)
        assertEquals("and I will ", changedDraft.staged)
        assertEquals("Hi team and I will ", changedDraft.field)

        val goneBeforeStage = FakeEditor(
            targetGoneBeforeStagingOnce = true,
            clipboardUnreadableAfterFirstStaging = true,
        )
        val goneAttempt = attempt(goneBeforeStage)
        assertEquals(InsertionAttempt.Tick.Waiting, goneAttempt.tick())
        assertEquals(0, goneBeforeStage.stagings)
        assertNull(goneBeforeStage.staged)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), goneAttempt.tick())
        assertEquals(1, goneBeforeStage.stagings)
        assertEquals(1, goneBeforeStage.pastes)
        assertEquals("Hi team, and I will", goneBeforeStage.field)

        val threwBeforeStage = FakeEditor(
            pasteTargetReadyThrowsOnce = true,
            clipboardUnreadableAfterFirstStaging = true,
        )
        val threwAttempt = attempt(threwBeforeStage)
        assertEquals(InsertionAttempt.Tick.Waiting, threwAttempt.tick())
        assertEquals(0, threwBeforeStage.stagings)
        assertNull(threwBeforeStage.staged)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), threwAttempt.tick())
        assertEquals(1, threwBeforeStage.stagings)
        assertEquals(1, threwBeforeStage.pastes)
        assertEquals("Hi team, and I will", threwBeforeStage.field)
    }

    @Test
    fun preStageReadConsumingTheDeadlineExpiresWithoutTouchingClipboard() {
        val editor = FakeEditor(readCostMs = 200L)
        val attempt = attempt(editor, deadline = 300L)
        assertEquals(InsertionAttempt.Tick.Expired(written = false), attempt.tick())
        assertEquals(0, editor.stagings)
        assertNull(editor.staged)
        assertEquals(0, editor.pastes)
        assertEquals(0, attempt.writeCount)
    }

    @Test
    fun splitScreenFocusLossBeforeStagingWaitsWithoutTouchingClipboardAndDeliversOnReturn() {
        // #592 (Codex r1): when window focus leaves before staging on Tick 1 and returns before Tick 2
        // with clipboard read-back denied, Tick 1 must wait without staging so Tick 2 still gets the
        // first staging and inserts the words into the editor.
        val lostBeforeStage = FakeEditor(
            windowFocusLostBeforeStagingOnce = true,
            clipboardUnreadableAfterFirstStaging = true,
        )
        val attemptAfterLocate = attempt(lostBeforeStage)
        assertEquals(InsertionAttempt.Tick.Waiting, attemptAfterLocate.tick())
        assertEquals(0, lostBeforeStage.stagings)
        assertEquals(0, lostBeforeStage.pastes)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), attemptAfterLocate.tick())
        assertEquals(1, lostBeforeStage.stagings)
        assertEquals(1, lostBeforeStage.pastes)
        assertEquals("Hi team, and I will", lostBeforeStage.field)

        val lostAtLocate = FakeEditor(
            locateUnfocusedOnce = true,
            clipboardUnreadableAfterFirstStaging = true,
        )
        val attemptAtLocate = attempt(lostAtLocate)
        assertEquals(InsertionAttempt.Tick.Waiting, attemptAtLocate.tick())
        assertEquals(0, lostAtLocate.stagings)
        assertEquals(0, lostAtLocate.pastes)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), attemptAtLocate.tick())
        assertEquals(1, lostAtLocate.stagings)
        assertEquals(1, lostAtLocate.pastes)
        assertEquals("Hi team, and I will", lostAtLocate.field)
    }

    @Test
    fun extendingDeadlineKeepsWaitingPastOriginalDeadlineAndDeliversWhenTargetReturns() {
        val editor = FakeEditor(present = false)
        val attempt = attempt(editor, deadline = 2_500L)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())

        // Simulate fallback from auto-return to manual switch extending the active deadline.
        attempt.extendDeadline(10_000L)
        editor.clock = 3_000L
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(0, editor.pastes)

        editor.present = true
        editor.clock = 4_500L
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), attempt.tick())
        assertEquals(1, editor.pastes)
    }

    /**
     * REPRODUCIBLE (#495): Chrome's address bar drops the trailing space appended by smart insertion
     * on an empty field. The commit verifies on the first tick through node rescue (when the
     * surrounding-text pipe reports a MISS on the trimmed space) without stalling 2.5 s, while a
     * dropped letter, hidden text past the pipe's read, or a pre-write range selection stays
     * unverified and falls back to the clipboard.
     */
    @Test
    fun aSmartCommitWhoseTrailingSpaceIsTrimmedByTheEditorVerifiesOnTheFirstTick() {
        val rawText = "please send the report to the team tomorrow morning"
        val expectedSmartPayload = "Please send the report to the team tomorrow morning "
        val expectedLanded = "Please send the report to the team tomorrow morning"

        val baseEditor = FakeEditor(field = "", selection = EditorSelection(0, 0), commitEligible = true)
        val trimmingEditor = object : EditorWrites by baseEditor {
            override fun commit(payload: String): CommitOutcome {
                assertEquals(expectedSmartPayload, payload)
                return baseEditor.commit(payload.trimEnd(' '))
            }
        }
        val attempt = InsertionAttempt(
            trimmingEditor,
            rawText,
            smartInsertion = true,
            deadlineMs = 2_500L,
            captureObservation = true,
        )
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.COMMIT), attempt.tick())
        assertEquals(1, attempt.attempts)
        assertEquals(1, baseEditor.commits)
        assertEquals(0, baseEditor.stagings)
        assertEquals(InsertionAttempt.Evidence.NODE, attempt.evidence)
        assertEquals(expectedLanded, baseEditor.field)
        // Learning observes the words the address bar kept (#574 sweep: `length_delta_mismatch` on build 349).
        val observed = checkNotNull(attempt.observation) { "observation refused: ${attempt.observationRejection}" }
        assertEquals(expectedLanded, observed.text)
        assertEquals(0, observed.start)
        assertEquals(expectedLanded.length, observed.end)

        // Stale-window variant: frozen surrounding read triggers node rescue, which verifies when only
        // the trailing ASCII space was stripped.
        val staleBase = FakeEditor(
            field = "",
            selection = EditorSelection(0, 0),
            commitEligible = true,
            frozenSurrounding = "",
        )
        val staleTrimmingEditor = object : EditorWrites by staleBase {
            override fun commit(payload: String): CommitOutcome {
                assertEquals(expectedSmartPayload, payload)
                return staleBase.commit(payload.trimEnd(' '))
            }
        }
        val staleAttempt = InsertionAttempt(
            staleTrimmingEditor,
            rawText,
            smartInsertion = true,
            deadlineMs = 2_500L,
        )
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.COMMIT), staleAttempt.tick())
        assertEquals(1, staleBase.commits)
        assertEquals(InsertionAttempt.Evidence.NODE, staleAttempt.evidence)
        assertEquals(expectedLanded, staleBase.field)

        // Paired negative control: dropping the trailing space AND the final letter must never verify.
        val badBase = FakeEditor(
            field = "",
            selection = EditorSelection(0, 0),
            commitEligible = true,
            frozenSurrounding = "",
        )
        val truncatingEditor = object : EditorWrites by badBase {
            override fun commit(payload: String): CommitOutcome {
                assertEquals(expectedSmartPayload, payload)
                return badBase.commit(payload.trimEnd(' ').dropLast(1))
            }
        }
        val badAttempt = InsertionAttempt(
            truncatingEditor,
            rawText,
            smartInsertion = true,
            deadlineMs = 2_500L,
            captureObservation = true,
        )
        assertEquals(InsertionAttempt.Tick.Waiting, badAttempt.tick())
        assertEquals(Judgement.MISS, badAttempt.lastJudgement)
        badBase.clock = 2_500L
        assertEquals(InsertionAttempt.Tick.Expired(written = true), badAttempt.tick())
        assertEquals(1, badBase.commits)
        assertNull(badAttempt.observation)

        // Bounded surrounding pipe showing only "Hello" while the node holds double insertion
        // "HelloHello": judgeWindow returns MISS and node rescue confirms "HelloHello" != "Hello",
        // so the attempt expires after one write instead of falsely trusting a truncated window.
        val truncatedWindowBase = FakeEditor(
            field = "",
            selection = EditorSelection(0, 0),
            commitEligible = true,
            frozenSurrounding = "",
        )
        val truncatedWindowEditor = object : EditorWrites by truncatedWindowBase {
            override fun commit(payload: String): CommitOutcome {
                assertEquals("Hello ", payload)
                truncatedWindowBase.frozenSurrounding = "Hello"
                return truncatedWindowBase.commit("HelloHello")
            }
        }
        val truncatedWindowAttempt = InsertionAttempt(
            truncatedWindowEditor,
            "Hello",
            smartInsertion = true,
            deadlineMs = 2_500L,
        )
        assertEquals(InsertionAttempt.Tick.Waiting, truncatedWindowAttempt.tick())
        assertEquals(Judgement.MISS, truncatedWindowAttempt.lastJudgement)
        truncatedWindowBase.clock = 2_500L
        assertEquals(InsertionAttempt.Tick.Expired(written = true), truncatedWindowAttempt.tick())
        assertEquals(1, truncatedWindowBase.commits)

        // Paired "See: " selection test: collapsed 0/0 caret verifies via Evidence.NODE (both with
        // live and frozen surrounding reads), whereas a pre-write range selection 0..3 stays
        // unverified and expires after one write even when both reads hold "See: hello".
        val nonEmptyLiveBase = FakeEditor(
            field = "See: ",
            selection = EditorSelection(0, 0),
            commitEligible = true,
        )
        val nonEmptyLiveEditor = object : EditorWrites by nonEmptyLiveBase {
            override fun commit(payload: String): CommitOutcome {
                assertEquals("hello ", payload)
                return nonEmptyLiveBase.commit(payload.trimEnd(' '))
            }
        }
        val nonEmptyLiveAttempt = InsertionAttempt(
            nonEmptyLiveEditor,
            "hello",
            smartInsertion = true,
            deadlineMs = 2_500L,
        )
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.COMMIT), nonEmptyLiveAttempt.tick())
        assertEquals(1, nonEmptyLiveAttempt.attempts)
        assertEquals(1, nonEmptyLiveBase.commits)
        assertEquals(InsertionAttempt.Evidence.NODE, nonEmptyLiveAttempt.evidence)
        assertEquals("See: hello", nonEmptyLiveBase.field)

        val nonEmptyStaleBase = FakeEditor(
            field = "See: ",
            selection = EditorSelection(0, 0),
            commitEligible = true,
            frozenSurrounding = "See: ",
        )
        val nonEmptyStaleEditor = object : EditorWrites by nonEmptyStaleBase {
            override fun commit(payload: String): CommitOutcome {
                assertEquals("hello ", payload)
                return nonEmptyStaleBase.commit(payload.trimEnd(' '))
            }
        }
        val nonEmptyStaleAttempt = InsertionAttempt(
            nonEmptyStaleEditor,
            "hello",
            smartInsertion = true,
            deadlineMs = 2_500L,
        )
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.COMMIT), nonEmptyStaleAttempt.tick())
        assertEquals(1, nonEmptyStaleAttempt.attempts)
        assertEquals(1, nonEmptyStaleBase.commits)
        assertEquals(InsertionAttempt.Evidence.NODE, nonEmptyStaleAttempt.evidence)
        assertEquals("See: hello", nonEmptyStaleBase.field)

        val rangeSelectionBase = FakeEditor(
            field = "See: ",
            selection = EditorSelection(0, 3),
            commitEligible = true,
        )
        val rangeSelectionEditor = object : EditorWrites by rangeSelectionBase {
            override fun commit(payload: String): CommitOutcome {
                assertEquals("hello ", payload)
                return rangeSelectionBase.commit(payload.trimEnd(' '))
            }
        }
        val rangeSelectionAttempt = InsertionAttempt(
            rangeSelectionEditor,
            "hello",
            smartInsertion = true,
            deadlineMs = 2_500L,
        )
        assertEquals(InsertionAttempt.Tick.Waiting, rangeSelectionAttempt.tick())
        assertEquals(Judgement.MISS, rangeSelectionAttempt.lastJudgement)
        rangeSelectionBase.clock = 2_500L
        assertEquals(InsertionAttempt.Tick.Expired(written = true), rangeSelectionAttempt.tick())
        assertEquals(1, rangeSelectionBase.commits)

        // Double insertion in an offset-0 window when the node is unreadable must latch MISS and
        // expire to the clipboard fallback after one write, never falsely trust after 250 ms.
        val doubleBase = FakeEditor(
            field = "",
            selection = EditorSelection(0, 0),
            commitEligible = true,
            readThrowsAfterWrite = true,
        )
        val doubleEditor = object : EditorWrites by doubleBase {
            override fun commit(payload: String): CommitOutcome {
                assertEquals("Hello ", payload)
                return doubleBase.commit("HelloHello")
            }
        }
        val doubleAttempt = InsertionAttempt(
            doubleEditor,
            "Hello",
            smartInsertion = true,
            deadlineMs = 2_500L,
        )
        assertEquals(InsertionAttempt.Tick.Waiting, doubleAttempt.tick())
        assertEquals(Judgement.MISS, doubleAttempt.lastJudgement)
        assertEquals(InsertionAttempt.Evidence.SURROUNDING, doubleAttempt.evidence)
        doubleBase.clock = 250L
        assertEquals(InsertionAttempt.Tick.Waiting, doubleAttempt.tick())
        assertEquals(Judgement.MISS, doubleAttempt.lastJudgement)
        doubleBase.clock = 2_500L
        assertEquals(InsertionAttempt.Tick.Expired(written = true), doubleAttempt.tick())
        assertEquals(1, doubleBase.commits)

        // Partial-window (> 2*WINDOW_CHARS) unreadable-node negative control: a truncated post-write
        // offset-0 read holding a trimmed-space payload after a non-document-start pre-write window
        // must judge MISS on every tick and expire without falsely trusting after 250 ms.
        val longDraft = "x".repeat(150)
        val longBase = FakeEditor(
            field = longDraft,
            selection = EditorSelection(150, 150),
            commitEligible = true,
            readThrowsAfterWrite = true,
        )
        val longTrimmingEditor = object : EditorWrites by longBase {
            override fun commit(payload: String): CommitOutcome {
                assertEquals(" hello ", payload)
                val outcome = longBase.commit(" hello")
                longBase.field = "x".repeat(64) + " hello"
                return outcome
            }
        }
        val longAttempt = InsertionAttempt(
            longTrimmingEditor,
            "hello",
            smartInsertion = true,
            deadlineMs = 2_500L,
        )
        assertEquals(InsertionAttempt.Tick.Waiting, longAttempt.tick())
        assertEquals(Judgement.MISS, longAttempt.lastJudgement)
        longBase.clock = 250L
        assertEquals(InsertionAttempt.Tick.Waiting, longAttempt.tick())
        assertEquals(Judgement.MISS, longAttempt.lastJudgement)
        longBase.clock = 2_500L
        assertEquals(InsertionAttempt.Tick.Expired(written = true), longAttempt.tick())
        assertEquals(1, longBase.commits)
    }

    // ---- Casual mode: the next dictation puts back the full stop the last one left off -----------------

    private fun casualTake(editor: FakeEditor, text: String, after: PendingFullStop? = null): InsertionAttempt {
        editor.commitEligible = true
        editor.selection = null
        return InsertionAttempt(editor, text, smartInsertion = true, deadlineMs = editor.clock + 2_500L, captureObservation = true, pendingFullStop = after)
    }

    /** Delivers [text] the way the first of two Casual takes is, and remembers its full stop. */
    private fun firstCasualTake(editor: FakeEditor, text: String = "See you at five", mark: Char? = '.'): PendingFullStop? {
        val attempt = casualTake(editor, text)
        assertTrue(attempt.tick() is InsertionAttempt.Tick.Verified)
        return PendingFullStop.after(mark, attempt.landedWindow, "field")
    }

    @Test fun backToBackCasualTakesReadAsSentences() {
        val editor = FakeEditor(field = "")
        var stop = firstCasualTake(editor)
        assertEquals("See you at five ", editor.field)
        for (next in listOf("bring the charger", "thanks")) {
            val attempt = casualTake(editor, next, stop)
            assertTrue(attempt.tick() is InsertionAttempt.Tick.Verified)
            assertNull("a join never teaches the dictionary", attempt.observation)
            stop = PendingFullStop.after('.', attempt.landedWindow, "field")
        }
        assertEquals("See you at five. Bring the charger. Thanks ", editor.field)
    }

    @Test fun aJoinWorksWhenTheAppDroppedOrChangedTheSpace() {
        for (left in listOf("See you at five", "See you at five\u00A0")) {
            val editor = FakeEditor(field = "")
            val stop = firstCasualTake(editor)
            editor.field = left
            assertTrue(casualTake(editor, "bring the charger", stop).tick() is InsertionAttempt.Tick.Verified)
            assertEquals("See you at five. Bring the charger ", editor.field)
        }
    }

    @Test fun anEditEarlierInALongDraftDoesNotCancelTheJoin() {
        val opening = "Dear Sam, " + "this is a long opening line that fills the space. ".repeat(3)
        val editor = FakeEditor(field = opening)
        val stop = firstCasualTake(editor, "I am running late")
        editor.field = editor.field?.replace("Sam", "Pam")
        casualTake(editor, "start without me", stop).tick()
        assertEquals(opening.replace("Sam", "Pam") + "I am running late. Start without me ", editor.field)
    }

    @Test fun anythingTheUserDidSinceMakesItAnOrdinaryInsertion() {
        val changed = mapOf(
            "" to "Bring the charger ",
            "See you at six " to "See you at six bring the charger ",
            "See you at five or " to "See you at five or bring the charger ",
            "See you at five\n" to "See you at five\nBring the charger ",
            "See you at five  " to "See you at five  bring the charger ",
            "See you at five? " to "See you at five? Bring the charger ",
        )
        for ((now, expected) in changed) {
            val editor = FakeEditor(field = "")
            val stop = firstCasualTake(editor)
            editor.field = now
            casualTake(editor, "bring the charger", stop).tick()
            assertEquals(expected, editor.field)
        }
    }

    @Test fun aHalfTypedWordOrATakeWithItsOwnMarkIsNeverJoined() {
        val typing = FakeEditor(field = "")
        val stop = firstCasualTake(typing)
        typing.holdsAWord = true
        casualTake(typing, "bring the charger", stop).tick()
        assertEquals("See you at five bring the charger ", typing.field)

        val ownMark = FakeEditor(field = "")
        casualTake(ownMark, ", and bring the charger", firstCasualTake(ownMark)).tick()
        assertEquals("See you at five , and bring the charger ", ownMark.field)
    }

    @Test fun aTakeThatKeptItsEndingLeavesNothingToPutBack() {
        assertNull(firstCasualTake(FakeEditor(field = ""), "Are you coming?", mark = null))
    }

    @Test fun aReadThatDoesNotProveTheEndOfTheFieldIsNotJoined() {
        val stop = checkNotNull(firstCasualTake(FakeEditor(field = "")))
        val window = AccessibilityInsertionRules.SurroundingWindow("See you at five ", "", "", 0)
        assertNotNull(stop.joinWith("bring it", window, 16))
        assertNull(stop.joinWith("bring it", window, null))
        assertNull(stop.joinWith("bring it", window, 40))
        assertNull(stop.joinWith("bring it", window.copy(after = "tomorrow"), 24))
        assertNull(stop.joinWith("bring it", window.copy(before = "See you at five", selected = " "), 16))
    }

    @Test fun aJoinTheAppPutInTheWrongPlaceIsNeverCalledDelivered() {
        val editor = FakeEditor(field = "")
        val stop = firstCasualTake(editor)
        editor.ignoresSelection = true
        val attempt = casualTake(editor, "bring the charger", stop)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertEquals(Judgement.MISS, attempt.lastJudgement)
        editor.clock += 2_500L
        assertEquals(InsertionAttempt.Tick.Expired(written = true), attempt.tick())
        assertEquals("one write for each take", 2, editor.commits)
    }

    @Test fun aJoinThatCannotBeReadIsNeverTrustedAndNeverSentTwice() {
        val editor = FakeEditor(field = "")
        val stop = firstCasualTake(editor)
        val attempt = casualTake(editor, "bring the charger", stop)
        editor.unreadableAfterAJoin = true
        editor.readThrowsAfterWrite = true
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        editor.clock += 300L
        assertEquals("an ordinary write is trusted by now, a join is not", InsertionAttempt.Tick.Waiting, attempt.tick())
        editor.clock += 2_500L
        assertEquals(InsertionAttempt.Tick.Expired(written = true), attempt.tick())
        assertEquals("one write for each take", 2, editor.commits)
    }

    /** Gmail: right after a write the connection still answers with the text from before it, and the node is up to date. */
    @Test fun aConnectionThatAnswersLateStillJoins() {
        val editor = FakeEditor(field = "", frozenSurrounding = "")
        val stop = firstCasualTake(editor)
        editor.frozenSurrounding = null
        val attempt = casualTake(editor, "bring the charger", stop)
        editor.unreadableAfterAJoin = true
        assertTrue(attempt.tick() is InsertionAttempt.Tick.Verified)
        assertEquals("See you at five. Bring the charger ", editor.field)
        assertEquals(2, editor.commits)
    }

    @Test fun aTakePutBeforeOtherTextLeavesNothingToJoin() {
        val seenByTheConnection = AccessibilityInsertionRules.SurroundingWindow("See you at five ", "", "draft", 0)
        assertFalse(checkNotNull(PendingFullStop.after('.', seenByTheConnection, "field")).recognisable)
        // Seen only by the node, where the words that end the field happen to be the ones just dictated.
        val editor = FakeEditor(field = "", frozenSurrounding = "").apply { textAfterCaret = "see you at five" }
        assertFalse(checkNotNull(firstCasualTake(editor)).recognisable)
    }

    @Test fun aTakePutInTheMiddleOfTheTextLeavesNothingToJoin() {
        val editor = FakeEditor(field = "Dear Sam, yours", frozenSurrounding = "Dear Sam, ", nodeAfterWrite = "Dear Sam, see you at five yours")
        editor.commitEligible = true
        editor.selection = EditorSelection(10, 10)
        val attempt = InsertionAttempt(editor, "see you at five", smartInsertion = true, deadlineMs = 2_500L)
        assertTrue(attempt.tick() is InsertionAttempt.Tick.Verified)
        assertFalse(checkNotNull(PendingFullStop.after('.', attempt.landedWindow, "field")).recognisable)
    }

    @Test fun chineseSentencesJoinWithTheirOwnStopAndNoSpace() {
        val editor = FakeEditor(field = "")
        val stop = firstCasualTake(editor, "\u6211\u4ECA\u5929\u4E0D\u6765\u4E86", mark = '\u3002')
        casualTake(editor, "\u660E\u5929\u89C1", stop).tick()
        assertEquals("\u6211\u4ECA\u5929\u4E0D\u6765\u4E86\u3002\u660E\u5929\u89C1", editor.field)
    }

    // ---- A capital in the middle of a sentence: asked once, answered within one turn, never waited for ----

    /** An editor that keeps every question about a capital. */
    private class AskingEditor(val fake: FakeEditor, private val fails: Boolean = false) : EditorWrites by fake {
        val asked = mutableListOf<InsertionText.ContinuationSeam>()
        override fun askCasing(seam: InsertionText.ContinuationSeam) {
            asked += seam
            if (fails) throw IllegalStateException("no worker")
        }
    }

    private fun continuing(field: String, commit: Boolean = true) =
        AskingEditor(FakeEditor(field = field, selection = EditorSelection(field.length, field.length), commitEligible = commit))

    private fun continuation(
        editor: AskingEditor,
        text: String = "Call me later.",
        after: PendingFullStop? = null,
        smart: Boolean = true,
        continues: Boolean = true,
        deadline: Long = 2_500L,
    ) = InsertionAttempt(
        editor, text, smartInsertion = smart, deadlineMs = deadline, captureObservation = true,
        pendingFullStop = after, continuesSentences = continues,
    )

    @Test fun anAnswerInTimeWritesTheLoweredWordOnBothRoutes() {
        for (commit in listOf(true, false)) {
            val editor = continuing("and maybe", commit)
            val attempt = continuation(editor)
            assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
            assertEquals("nothing is written or put on the clipboard while the question is open", 0, editor.fake.commits + editor.fake.stagings)
            assertEquals(listOf(InsertionText.ContinuationSeam("and maybe", "Call me later.")), editor.asked)
            assertTrue(attempt.casingAnswered("call me later."))
            assertTrue(attempt.tick() is InsertionAttempt.Tick.Verified)
            assertEquals("and maybe call me later. ", editor.fake.field)
            assertEquals(1, editor.fake.commits + editor.fake.pastes)
        }
    }

    @Test fun noAnswerByTheNextTurnWritesTodaysTextOnce() {
        for (failsToAnswer in listOf(false, true)) {
            val editor = continuing("and maybe")
            val attempt = continuation(editor)
            attempt.tick()
            if (failsToAnswer) assertTrue(attempt.casingAnswered(null))
            assertTrue(attempt.tick() is InsertionAttempt.Tick.Verified)
            assertEquals("and maybe Call me later. ", editor.fake.field)
            assertFalse("the words are already in", attempt.casingAnswered("call me later."))
            assertEquals(1, editor.fake.commits)
            assertEquals(1, editor.asked.size)
        }
    }

    @Test fun aQuestionThatCouldNotBeSentCostsNoTurn() {
        val editor = AskingEditor(FakeEditor(field = "and maybe", commitEligible = true), fails = true)
        assertTrue(continuation(editor).tick() is InsertionAttempt.Tick.Verified)
        assertEquals("and maybe Call me later. ", editor.fake.field)
    }

    @Test fun anAnswerForTextThatHasSinceChangedIsNotUsed() {
        for ((now, expected) in mapOf(
            "and maybe. " to "and maybe. Call me later. ",
            "and maybe Mark " to "and maybe Mark Call me later. ",
            "" to "Call me later. ",
        )) {
            for (commit in listOf(true, false)) {
                val editor = continuing("and maybe ", commit)
                val attempt = continuation(editor)
                attempt.tick()
                attempt.casingAnswered("call me later.")
                editor.fake.field = now
                editor.fake.selection = EditorSelection(now.length, now.length)
                attempt.tick()
                assertEquals(expected, editor.fake.field)
                assertEquals("never asked twice", 1, editor.asked.size)
            }
        }
    }

    @Test fun aTurnThatFindsNoFieldClosesTheQuestion() {
        val editor = continuing("and maybe")
        val attempt = continuation(editor)
        attempt.tick()
        editor.fake.present = false
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        assertFalse(attempt.casingAnswered("call me later."))
        editor.fake.present = true
        assertTrue(attempt.tick() is InsertionAttempt.Tick.Verified)
        assertEquals("and maybe Call me later. ", editor.fake.field)
        assertEquals(1, editor.asked.size)
    }

    @Test fun anAnswerInTimeStillCountsWhenTheSameTextComesBackATurnLater() {
        for ((now, expected) in mapOf("and maybe" to "and maybe call me later. ", "and maybe." to "and maybe. Call me later. ")) {
            val editor = continuing("and maybe")
            val attempt = continuation(editor)
            attempt.tick()
            assertTrue(attempt.casingAnswered("call me later."))
            editor.fake.present = false
            assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
            editor.fake.present = true
            editor.fake.field = now
            assertTrue(attempt.tick() is InsertionAttempt.Tick.Verified)
            assertEquals(expected, editor.fake.field)
        }
    }

    @Test fun aFieldThatReturnsWithLittleTimeLeftIsWrittenAtOnce() {
        val editor = continuing("and maybe")
        editor.fake.present = false
        val attempt = continuation(editor)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        editor.fake.present = true
        editor.fake.clock = 2_300L
        assertTrue(attempt.tick() is InsertionAttempt.Tick.Verified)
        assertEquals("and maybe Call me later. ", editor.fake.field)
        assertEquals(0, editor.asked.size)
    }

    @Test fun aFieldThatLostFocusWhileTheAnswerCameIsNeverWrittenTo() {
        val editor = continuing("and maybe")
        val attempt = continuation(editor)
        attempt.tick()
        attempt.casingAnswered("call me later.")
        editor.fake.present = false
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        editor.fake.clock = 2_500L
        assertEquals(InsertionAttempt.Tick.Expired(written = false), attempt.tick())
        assertEquals("and maybe", editor.fake.field)
        assertEquals(0, editor.fake.commits + editor.fake.pastes + editor.fake.stagings)
    }

    @Test fun aNotesConnectionThatEndedWhileTheAnswerCameNeverFallsThroughToPaste() {
        val editor = AskingEditor(FakeEditor(field = "and maybe", commitEligible = true, requiresVerifiedCommit = true))
        val attempt = continuation(editor)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt.tick())
        attempt.casingAnswered("call me later.")
        editor.fake.commitEligible = false
        assertEquals(InsertionAttempt.Tick.Expired(written = false), attempt.tick())
        assertEquals("and maybe", editor.fake.field)
        assertEquals(0, editor.fake.commits + editor.fake.pastes + editor.fake.stagings)
    }

    @Test fun theEditWatchLearnsFromTheLoweredTextOnScreen() {
        val editor = continuing("and maybe")
        val attempt = continuation(editor)
        attempt.tick()
        attempt.casingAnswered("call me later.")
        attempt.tick()
        val observed = checkNotNull(attempt.observation)
        assertEquals("call me later.", observed.text.substring(observed.start, observed.end).trim())
    }

    @Test fun aRepeatedWordIsRemovedFromTheLoweredText() {
        val editor = continuing("I like the")
        val attempt = continuation(editor, "The Review is ready")
        attempt.tick()
        attempt.casingAnswered("the Review is ready")
        attempt.tick()
        assertEquals("I like the Review is ready ", editor.fake.field)
    }

    @Test fun aCasualTakeThatOwesAFullStopIsNeverAskedAbout() {
        val joined = continuing("")
        val stop = checkNotNull(firstCasualTake(joined.fake))
        assertTrue(continuation(joined, "Bring the charger", after = stop).tick() is InsertionAttempt.Tick.Verified)
        assertEquals("See you at five. Bring the charger ", joined.fake.field)

        val typing = continuing("")
        val second = checkNotNull(firstCasualTake(typing.fake))
        typing.fake.holdsAWord = true
        continuation(typing, "Bring the charger", after = second).tick()
        assertEquals("See you at five Bring the charger ", typing.fake.field)

        for (commit in listOf(true, false)) {
            val unseen = continuing("")
            val third = checkNotNull(firstCasualTake(unseen.fake))
            unseen.fake.surroundingAvailable = false
            unseen.fake.commitEligible = commit
            unseen.fake.selection = EditorSelection(16, 16)
            unseen.fake.selectRangeReturns = false
            continuation(unseen, "Bring the charger", after = third).tick()
            assertEquals("See you at five Bring the charger ", unseen.fake.field)
            assertEquals(0, unseen.asked.size)
        }
        assertEquals(0, joined.asked.size + typing.asked.size)
    }

    /** A take whose ending could not be proved leaves no ending to recognise, yet still owes its full stop. */
    @Test fun aCasualTakeWithNoKnownEndingStillOwesItsFullStop() {
        for (commit in listOf(true, false)) {
            val editor = AskingEditor(
                FakeEditor(
                    field = "Hi ",
                    selection = EditorSelection(0, 0),
                    commitEligible = false,
                ),
            )
            val first = InsertionAttempt(editor, "See you at five", smartInsertion = true, deadlineMs = 2_500L)
            assertTrue(first.tick() is InsertionAttempt.Tick.Verified)
            val stop = checkNotNull(PendingFullStop.after('.', first.landedWindow, "field"))
            assertFalse("a PASTE take with Gmail 0/0 on a non-empty field has no provable ending", stop.recognisable)
            editor.fake.commitEligible = commit
            editor.fake.selection = EditorSelection(editor.fake.field!!.length, editor.fake.field!!.length)
            assertTrue(continuation(editor, "Bring the charger", after = stop).tick() is InsertionAttempt.Tick.Verified)
            assertEquals("Hi See you at five Bring the charger ", editor.fake.field)
            assertEquals(0, editor.asked.size)
        }
        assertNull("a take that kept its mark owes nothing", PendingFullStop.after(null, null, "field"))
    }

    @Test fun nothingIsAskedWithoutSmartInsertionAReadableFieldOrATake() {
        val off = continuing("and maybe")
        continuation(off, smart = false).tick()
        assertEquals("and maybeCall me later.", off.fake.field)
        val history = continuing("and maybe")
        continuation(history, continues = false).tick()
        assertEquals("and maybe Call me later. ", history.fake.field)
        val unreadable = AskingEditor(FakeEditor(field = null, commitEligible = true, surroundingAvailable = false))
        continuation(unreadable).tick()
        assertEquals("Call me later.", unreadable.fake.field)
        assertEquals(0, off.asked.size + history.asked.size + unreadable.asked.size)
    }

    @Test fun webViewNullFieldLengthAndUnknownOffsetKeepNewSentenceCapital() {
        // WebView: node exposes null text (fieldLength == null), pipe still returns surrounding window.
        val take1Editor = FakeEditor(field = "")
        val stop = checkNotNull(firstCasualTake(take1Editor))
        assertTrue(stop.recognisable)

        val webViewBase = FakeEditor(field = null, selection = null, commitEligible = true)
        val webViewAsked = mutableListOf<InsertionText.ContinuationSeam>()
        val webViewEditor = object : EditorWrites by webViewBase {
            override fun readSurrounding(beforeChars: Int, afterChars: Int) =
                AccessibilityInsertionRules.SurroundingWindow("See you at five ", "", "", offset = 0)
            override fun askCasing(seam: InsertionText.ContinuationSeam) {
                webViewAsked += seam
            }
        }
        val upperAttempt = InsertionAttempt(
            webViewEditor,
            "Bring the charger",
            smartInsertion = true,
            deadlineMs = 2_500L,
            pendingFullStop = stop,
            continuesSentences = true,
        )
        assertEquals(InsertionAttempt.Tick.Waiting, upperAttempt.tick())
        assertEquals("never ask ContinuationCasing when fieldLength is unprovable", 0, webViewAsked.size)
        assertEquals("Bring the charger ", upperAttempt.verification?.insertedText)

        // Lowercase S1 Casual Take 2 into unprovable Chrome offset -1 / unreadable node capitalizes its start.
        val chromeBase = FakeEditor(field = null, selection = null, commitEligible = true)
        val chromeEditor = object : EditorWrites by chromeBase {
            override fun readSurrounding(beforeChars: Int, afterChars: Int) =
                AccessibilityInsertionRules.SurroundingWindow("See you at five ", "", "", offset = -1)
        }
        val lowerAttempt = InsertionAttempt(
            chromeEditor,
            "bring the charger",
            smartInsertion = true,
            deadlineMs = 2_500L,
            pendingFullStop = stop,
            continuesSentences = true,
        )
        assertEquals(InsertionAttempt.Tick.Waiting, lowerAttempt.tick())
        assertEquals("Bring the charger ", lowerAttempt.verification?.insertedText)
    }

    @Test fun verifiedFirstTakeInAnEmptyEditorKeepsItsPeriodWhenTheNodeLags() {
        val base = FakeEditor(field = "", commitEligible = true, nodeAfterWrite = "").apply {
            advanceSelectionOnMutate = true
        }
        val editor = object : EditorWrites by base {
            override fun readSurrounding(beforeChars: Int, afterChars: Int) =
                base.readSurrounding(beforeChars, afterChars)?.copy(offset = -1)
        }
        val first = InsertionAttempt(editor, "This is sentence one", smartInsertion = true, deadlineMs = 2_500L)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.COMMIT), first.tick())
        assertEquals("This is sentence one ", base.field)
        val stop = checkNotNull(PendingFullStop.after('.', first.landedWindow, "practice"))
        base.nodeAfterWrite = null
        val second = InsertionAttempt(editor, "This is sentence two", smartInsertion = true,
            deadlineMs = 2_500L, pendingFullStop = stop, continuesSentences = true)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.COMMIT), second.tick())
        assertEquals("This is sentence one. This is sentence two ", base.field)
        assertEquals(2, base.commits)
        assertNull(second.observation)
    }

    @Test fun staleNodeEndingWithTheSameWordsCannotSupplyTheOldCaret() {
        val old = "Earlier. See you "
        // Gmail can report a fixed 0/0 even when the input connection shows the entire draft to the caret.
        val base = FakeEditor(field = old, selection = EditorSelection(0, 0),
            commitEligible = true, nodeAfterWrite = old)
        val editor = object : EditorWrites by base {
            override fun readSurrounding(beforeChars: Int, afterChars: Int) =
                base.readSurrounding(beforeChars, afterChars)?.copy(offset = -1)
        }
        val first = InsertionAttempt(editor, "See you", smartInsertion = true, deadlineMs = 2_500L)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.COMMIT), first.tick())
        assertEquals("Earlier. See you See you ", first.landedWindow?.before)
        assertEquals(1, base.commits)
    }

    @Test fun aVerifiedSuffixIsNotEnoughToRecoverAnUnknownLanding() {
        fun verify(before: String?, caret: Int, trimPrefix: Int = 0, differentPrefix: Boolean = false) {
            val base = FakeEditor(field = before, selection = EditorSelection(caret, caret),
                commitEligible = true, readThrowsAfterWrite = true)
            val editor = object : EditorWrites by base {
                override fun readSurrounding(beforeChars: Int, afterChars: Int): AccessibilityInsertionRules.SurroundingWindow {
                    val window = checkNotNull(base.readSurrounding(beforeChars, afterChars))
                    if (!base.written) return window
                    val read = if (differentPrefix) "Z" + window.before.drop(1) else window.before.drop(trimPrefix)
                    return window.copy(before = read, offset = -1)
                }
            }
            val first = InsertionAttempt(editor, "See you", smartInsertion = true, deadlineMs = 2_500L)
            assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.COMMIT), first.tick())
            assertNull(first.landedWindow)
            assertEquals(1, base.commits)
        }
        val long = "a".repeat(80) + " "
        verify(long, long.length, trimPrefix = 1)
        verify(long, long.length, differentPrefix = true)
        verify("Earlier ", 3)
        verify(null, 0)
    }

    @Test fun gmailUnknownOffsetWithReadableNodeAnchorsAndJoinsAcrossTakes() {
        val base = FakeEditor(field = "", selection = EditorSelection(0, 0), commitEligible = true)
        val gmail = object : EditorWrites by base {
            override fun readSurrounding(beforeChars: Int, afterChars: Int) =
                base.readSurrounding(beforeChars, afterChars)?.copy(offset = -1)
        }
        val first = InsertionAttempt(gmail, "See you at five", smartInsertion = true, deadlineMs = 2_500L)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.COMMIT), first.tick())
        val stop1 = checkNotNull(PendingFullStop.after('.', first.landedWindow, "field"))
        assertTrue("Take 1 must recover an anchored offset-0 landedWindow from the readable node", stop1.recognisable)

        val second = InsertionAttempt(gmail, "bring the charger", smartInsertion = true, deadlineMs = 2_500L, pendingFullStop = stop1)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.COMMIT), second.tick())
        assertEquals("See you at five. Bring the charger ", base.field)
        val stop2 = checkNotNull(PendingFullStop.after('.', second.landedWindow, "field"))
        assertTrue(stop2.recognisable)

        val third = InsertionAttempt(gmail, "thanks", smartInsertion = true, deadlineMs = 2_500L, pendingFullStop = stop2)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.COMMIT), third.tick())
        assertEquals("See you at five. Bring the charger. Thanks ", base.field)
    }

    @Test fun pasteRouteJoinsBackToBackCasualTakesWithAndWithoutSelection() {
        val editor = FakeEditor(field = "", selection = EditorSelection(0, 0), commitEligible = false).apply {
            advanceSelectionOnMutate = true
        }
        val first = InsertionAttempt(editor, "See you at five", smartInsertion = true, deadlineMs = 2_500L)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), first.tick())
        assertEquals("See you at five ", editor.field)
        val stop1 = checkNotNull(PendingFullStop.after('.', first.landedWindow, "field"))
        assertTrue(stop1.recognisable)

        // Take 2 has trailing space -> uses selectRange + PASTE join.
        val second = InsertionAttempt(editor, "bring the charger", smartInsertion = true, deadlineMs = 2_500L, pendingFullStop = stop1)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), second.tick())
        assertEquals("See you at five. Bring the charger ", editor.field)
        assertEquals(1, editor.selectRangeCalls)
        val stop2 = checkNotNull(PendingFullStop.after('.', second.landedWindow, "field"))
        assertTrue(stop2.recognisable)

        // Take 3 after editor trims trailing space -> gap == "" -> joins without calling selectRange.
        editor.field = "See you at five. Bring the charger"
        editor.selection = EditorSelection(editor.field!!.length, editor.field!!.length)
        val third = InsertionAttempt(editor, "thanks", smartInsertion = true, deadlineMs = 2_500L, pendingFullStop = stop2)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), third.tick())
        assertEquals("See you at five. Bring the charger. Thanks ", editor.field)
        assertEquals(1, editor.selectRangeCalls)

        // CJK PASTE join needs zero selectRange calls and adds no space.
        val cjk = FakeEditor(field = "", selection = EditorSelection(0, 0), commitEligible = false).apply {
            advanceSelectionOnMutate = true
        }
        val cjk1 = InsertionAttempt(cjk, "\u6211\u4ECA\u5929\u4E0D\u6765\u4E86", smartInsertion = true, deadlineMs = 2_500L)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), cjk1.tick())
        val cjkStop = checkNotNull(PendingFullStop.after('\u3002', cjk1.landedWindow, "field"))
        val cjk2 = InsertionAttempt(cjk, "\u660E\u5929\u89C1", smartInsertion = true, deadlineMs = 2_500L, pendingFullStop = cjkStop)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), cjk2.tick())
        assertEquals("\u6211\u4ECA\u5929\u4E0D\u6765\u4E86\u3002\u660E\u5929\u89C1", cjk.field)
        assertEquals(0, cjk.selectRangeCalls)
    }

    @Test fun pasteRouteSelectionRefusalFallsBackOnSameTickWithOwedCapital() {
        val fake = FakeEditor(field = "", selection = EditorSelection(0, 0), commitEligible = false).apply {
            advanceSelectionOnMutate = true
        }
        val first = InsertionAttempt(fake, "See you at five", smartInsertion = true, deadlineMs = 2_500L)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), first.tick())
        val stop = checkNotNull(PendingFullStop.after('.', first.landedWindow, "field"))

        val asking = AskingEditor(fake)
        fake.selectRangeReturns = false
        fake.stagings = 0
        val second = continuation(asking, "bring the charger", after = stop)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), second.tick())
        assertEquals("See you at five Bring the charger ", fake.field)
        assertEquals("only the fallback payload is staged", 1, fake.stagings)
        assertEquals(0, asking.asked.size)
    }

    @Test fun pasteRouteJoinSelectionRollsBackOnStageFailRefusalExpiryAndFocusLoss() {
        fun setup(): Pair<FakeEditor, PendingFullStop> {
            val fake = FakeEditor(field = "", selection = EditorSelection(0, 0), commitEligible = false).apply {
                advanceSelectionOnMutate = true
            }
            val first = InsertionAttempt(fake, "See you at five", smartInsertion = true, deadlineMs = 2_500L)
            assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), first.tick())
            return fake to checkNotNull(PendingFullStop.after('.', first.landedWindow, "field"))
        }

        // 1. Staging failed -> immediately restores collapsed caret [16, 16).
        val (stageFail, stop1) = setup()
        stageFail.stageReturns = false
        val attempt1 = InsertionAttempt(stageFail, "bring it", smartInsertion = true, deadlineMs = 2_500L, pendingFullStop = stop1)
        assertEquals(InsertionAttempt.Tick.StagingFailed, attempt1.tick())
        assertEquals(EditorSelection(16, 16), stageFail.selection)
        assertEquals(1, stageFail.abandonJoinSelectionCalls)

        // 2. Paste refused -> immediately restores collapsed caret [16, 16).
        val (refused, stop2) = setup()
        refused.pasteReturns = false
        val attempt2 = InsertionAttempt(refused, "bring it", smartInsertion = true, deadlineMs = 2_500L, pendingFullStop = stop2)
        assertEquals(InsertionAttempt.Tick.Rejected, attempt2.tick())
        assertEquals(EditorSelection(16, 16), refused.selection)
        assertEquals(1, refused.abandonJoinSelectionCalls)

        // 3. Paste accepted but silently dropped (expires) -> expiredTick restores [16, 16).
        val (expired, stop3) = setup()
        expired.pasteMutates = false
        val attempt3 = InsertionAttempt(expired, "bring it", smartInsertion = true, deadlineMs = 2_500L, pendingFullStop = stop3)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt3.tick())
        assertEquals("selection kept while paste is still judging", EditorSelection(15, 16), expired.selection)
        expired.clock = 2_500L
        assertEquals(InsertionAttempt.Tick.Expired(written = true), attempt3.tick())
        assertEquals(EditorSelection(16, 16), expired.selection)
        assertEquals(1, expired.abandonJoinSelectionCalls)

        // 4. Focus dropped between selectRange and writePaste so Tick 1 rollback failed; Tick 2 restores, Tick 3 joins.
        val (focusDrop, stop4) = setup()
        focusDrop.windowFocusLostBeforeStagingOnce = true
        focusDrop.abandonJoinSelectionSucceeds = false
        val attempt4 = InsertionAttempt(focusDrop, "bring the charger", smartInsertion = true, deadlineMs = 2_500L, pendingFullStop = stop4)
        assertEquals(InsertionAttempt.Tick.Waiting, attempt4.tick())
        assertEquals(EditorSelection(15, 16), focusDrop.selection)
        assertEquals(1, focusDrop.stagings) // only Take 1's staging; Take 2 did not stage
        focusDrop.abandonJoinSelectionSucceeds = true
        assertEquals(InsertionAttempt.Tick.Waiting, attempt4.tick())
        assertEquals(EditorSelection(16, 16), focusDrop.selection)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), attempt4.tick())
        assertEquals("See you at five. Bring the charger ", focusDrop.field)
    }

    @Test fun objectReplacementCharNearSeamNeverJoinsAndSmartInsertionOffSkipsJoin() {
        val withAttachment = AccessibilityInsertionRules.SurroundingWindow("See @Alex\uFFFC ", "", "", 0)
        assertFalse(checkNotNull(PendingFullStop.after('.', withAttachment, "field")).recognisable)

        val editor = FakeEditor(field = "")
        val stop = checkNotNull(firstCasualTake(editor))
        val attachmentTail = AccessibilityInsertionRules.SurroundingWindow("See you at \uFFFC ", "", "", 0)
        assertEquals(
            PendingFullStop.Evaluation.ChangedOrSkipped,
            stop.evaluate("bring it", attachmentTail, attachmentTail.before.length),
        )

        // An earlier inline attachment outside the 64-char seam window still allows joining at the end.
        val prefix = "\uFFFC " + "earlier text that sits far away from the seam. ".repeat(3)
        val longEditor = FakeEditor(field = prefix)
        val longStop = checkNotNull(firstCasualTake(longEditor, "See you at five"))
        assertTrue(longStop.recognisable)
        assertTrue(casualTake(longEditor, "bring the charger", longStop).tick() is InsertionAttempt.Tick.Verified)
        assertEquals("${prefix}See you at five. Bring the charger ", longEditor.field)

        // Smart insertion OFF never triggers a Casual join even if a PendingFullStop is supplied.
        for (commit in listOf(true, false)) {
            val off = FakeEditor(field = "", selection = EditorSelection(0, 0), commitEligible = commit).apply {
                advanceSelectionOnMutate = true
            }
            val first = InsertionAttempt(off, "See you at five", smartInsertion = true, deadlineMs = 2_500L)
            assertTrue(first.tick() is InsertionAttempt.Tick.Verified)
            val offStop = checkNotNull(PendingFullStop.after('.', first.landedWindow, "field"))
            val second = InsertionAttempt(off, "Bring it", smartInsertion = false, deadlineMs = 2_500L, pendingFullStop = offStop)
            assertTrue(second.tick() is InsertionAttempt.Tick.Verified)
            assertEquals("See you at five Bring it", off.field)
        }
    }

    @Test fun joinBeforeTrailingSpaceVerifiesViaNodeOnBothPasteAndCommit() {
        // PASTE route: caret sits 1 char before the trailing space Smart Insertion added after Take 1.
        val pasteBase = FakeEditor(field = "", selection = EditorSelection(0, 0), commitEligible = false).apply {
            advanceSelectionOnMutate = true
        }
        val pasteFirst = InsertionAttempt(pasteBase, "See you at five", smartInsertion = true, deadlineMs = 2_500L)
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), pasteFirst.tick())
        val pasteStop1 = checkNotNull(PendingFullStop.after('.', pasteFirst.landedWindow, "field"))

        pasteBase.selection = EditorSelection(15, 15)
        val pasteSplicingEditor = object : EditorWrites by pasteBase {
            override fun paste(expectedBaseline: String?, expectedSelection: EditorSelection?): PasteOutcome {
                val sel = checkNotNull(pasteBase.selection)
                val current = checkNotNull(pasteBase.field)
                val payload = checkNotNull(pasteBase.staged)
                pasteBase.pastes += 1
                pasteBase.written = true
                pasteBase.field = InsertionText.mergeAtSelection(current, payload, sel.start, sel.end)
                val newCaret = sel.start + payload.length
                pasteBase.selection = EditorSelection(newCaret, newCaret)
                return PasteOutcome.ACCEPTED
            }
        }
        val pasteSecond = InsertionAttempt(
            pasteSplicingEditor,
            "bring the charger",
            smartInsertion = true,
            deadlineMs = 2_500L,
            pendingFullStop = pasteStop1,
        )
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), pasteSecond.tick())
        assertEquals("See you at five. Bring the charger ", pasteBase.field)
        assertEquals(0, pasteBase.selectRangeCalls)
        val pasteStop2 = checkNotNull(PendingFullStop.after('.', pasteSecond.landedWindow, "field"))
        assertTrue(pasteStop2.recognisable)

        // Take 3 right after preserves the join chain too.
        val pasteThird = InsertionAttempt(
            pasteSplicingEditor,
            "thanks",
            smartInsertion = true,
            deadlineMs = 2_500L,
            pendingFullStop = pasteStop2,
        )
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.PASTE), pasteThird.tick())
        assertEquals("See you at five. Bring the charger. Thanks ", pasteBase.field)

        // COMMIT route with node verification fallback when caret sits 1 char before trailing space.
        val commitBase = FakeEditor(field = "", selection = EditorSelection(0, 0), commitEligible = true)
        val commitStop = checkNotNull(firstCasualTake(commitBase))
        val commitEditor = object : EditorWrites by commitBase {
            override fun readSurrounding(beforeChars: Int, afterChars: Int): AccessibilityInsertionRules.SurroundingWindow? {
                if (!commitBase.surroundingAvailable) return null
                return AccessibilityInsertionRules.SurroundingWindow("See you at five", "", " ", offset = 0)
            }
            override fun commitOver(start: Int, end: Int, payload: String): CommitOutcome {
                val current = checkNotNull(commitBase.field)
                commitBase.commits += 1
                commitBase.written = true
                commitBase.field = InsertionText.mergeAtSelection(current, payload, start, end)
                commitBase.surroundingAvailable = false
                return CommitOutcome.SENT
            }
        }
        val commitSecond = InsertionAttempt(
            commitEditor,
            "bring the charger",
            smartInsertion = true,
            deadlineMs = 2_500L,
            pendingFullStop = commitStop,
        )
        assertEquals(InsertionAttempt.Tick.Verified(InsertionRoute.COMMIT), commitSecond.tick())
        assertEquals(InsertionAttempt.Evidence.NODE, commitSecond.evidence)
        assertEquals("See you at five. Bring the charger ", commitBase.field)
    }
}
