package com.envi.wispr.paste

import com.envi.wispr.dictionary.FinishedEditCandidate
import com.envi.wispr.dictionary.ObservedInsertion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * PRODUCT OUTCOME (#574) on [EditWatchRearm]: a dictated word the user corrects is learned after the app restarts its
 * input session (LinkedIn's COMMIT) or after a verified PASTE (DuckDuckGo's web boxes), and nothing is learned from a
 * field, text or session the proof cannot tie to the dictation. When a positive row fails, the user's correction of
 * "Colton" to "Koltyn" in those apps is silently not learned; when a zero row fails, the dictionary learns a pair from a
 * field the user did not dictate into, or from text that is not the dictation.
 *
 * The last rows are a DRIFT GUARD on the Android wiring the JVM cannot run: which file reads off main, the order of the
 * pipe's notifications, and the delegated Notes exclusion. Read from the source text.
 */
class EditWatchRearmTest {
    private val pkg = "com.linkedin.android"
    private val window = 7
    private val dictated = ObservedInsertion("I met Colton today. ", 0, 20)

    private fun waiting(
        entry: RearmEntry = RearmEntry.COMMIT_FINISHED,
        insertion: ObservedInsertion = dictated,
        since: Long = 11L,
    ) = EditWatchRearm(entry, insertion, window, pkg, sinceGeneration = since, evidenceSince = 1_000L, deadline = 21_000L)

    /** How many times a read asked the node for its text: the dictated field's only. */
    private var textReads = 0

    private fun read(
        windowId: Int = window,
        packageName: String? = pkg,
        windowFocused: Boolean = true,
        inputFocused: Boolean = true,
        visible: Boolean = true,
        editable: Boolean = true,
        protected: Boolean = false,
        showingHint: Boolean = false,
        text: String? = "I met Colton today. ",
    ) = RearmFocusRead.of(window, pkg, windowId, packageName, windowFocused, inputFocused, visible, editable, protected,
        hint = { showingHint }, text = { textReads++; text })

    private fun prove(wait: EditWatchRearm, generation: Long = 12L): RearmStep.Prove =
        wait.onStart(generation, pkg, optedOut = false, now = 1_100L) as RearmStep.Prove

    /** The one failed check a proof answer ends the wait with, or null when it re-armed. */
    private fun refusal(
        answer: RearmFocusRead? = read(),
        learnable: Long? = 12L,
        owners: Boolean = true,
        now: Long = 1_200L,
    ): String? {
        val wait = waiting()
        val step = wait.answered(prove(wait).token, answer, learnable, owners, now)
        return (step as? RearmStep.Cancel)?.check ?: null.also { assertTrue(step is RearmStep.Rearm) }
    }

    private fun lesson(rearm: RearmStep.Rearm, edited: String): Pair<String, String>? =
        FinishedEditCandidate.from(rearm.insertion, edited)?.let { it.original to it.replacement }

    // ---- the two device failures, now learned once ----------------------------------------------------------

    @Test fun aCommitWhoseSessionFinishedLearnsOnePairAfterTheSameFieldStartsAgain() {
        val wait = waiting(RearmEntry.COMMIT_FINISHED)
        // The commit's own text event, timed before the watch began, is the insertion, not an edit.
        assertEquals(RearmStep.Wait, wait.onTextEvent(eventTime = 999L, windowId = window, packageName = pkg))
        val proof = prove(wait)
        assertEquals(12L, proof.generation)
        val rearm = wait.answered(proof.token, read(), learnableGeneration = 12L, ownersCurrent = true, now = 1_200L) as RearmStep.Rearm
        assertEquals(12L, rearm.generation)
        assertEquals(1_200L, rearm.cutoff)
        assertEquals("the original deadline is the outer bound, never reset", 21_000L, rearm.deadline)
        assertEquals("I met Colton today. ", rearm.insertion.text)
        assertEquals(0, rearm.insertion.start)
        assertEquals(20, rearm.insertion.end)
        assertEquals("Colton" to "Koltyn", lesson(rearm, "I met Koltyn today. "))
        // One re-arm only: the ended wait answers nothing further.
        assertEquals(RearmStep.Wait, wait.onStart(13L, pkg, optedOut = false, now = 1_300L))
        assertEquals(RearmStep.Wait, wait.answered(proof.token, read(), 12L, true, 1_300L))
    }

    @Test fun aRestartWithoutAFinishIsJudgedByThatSameStart() {
        val wait = waiting(RearmEntry.COMMIT_RESTARTED)
        val rearm = wait.answered(prove(wait).token, read(), 12L, true, 1_200L) as RearmStep.Rearm
        assertEquals("Colton" to "Koltyn", lesson(rearm, "I met Koltyn today. "))
    }

    @Test fun anAcceptedNodePasteLearnsNothingBeforeTheStartThenOnePairAfterIt() {
        val pasted = ObservedInsertion("Search Colton schedule", 7, 22)
        val wait = waiting(RearmEntry.PASTE_VERIFIED, insertion = pasted, since = 4L)
        // Before any start there is no proof to answer, and the session the paste found ending changes nothing.
        assertEquals(RearmStep.Wait, wait.answered(1, read(text = "Search Colton schedule"), 4L, true, 1_100L))
        assertEquals(RearmStep.Wait, wait.onFinish())
        assertEquals("awaiting_start", wait.state)
        val proof = wait.onStart(6L, pkg, optedOut = false, now = 1_150L) as RearmStep.Prove
        val rearm = wait.answered(proof.token, read(text = "Search Colton schedule"), 6L, true, 1_200L) as RearmStep.Rearm
        assertEquals("Colton" to "Koltyn", lesson(rearm, "Search Koltyn schedule"))
    }

    /**
     * Kept to the design: a PASTE whose field never restarts input is not watched at all, even if the user edits. The
     * wait ends at the deadline with no proof and no chain.
     */
    @Test fun aPasteWhoseFieldNeverStartsInputLearnsNothingByItsDeadline() {
        val wait = waiting(RearmEntry.PASTE_VERIFIED, since = 4L)
        assertEquals(RearmStep.Wait, wait.answered(1, read(), 4L, true, 5_000L))
        assertEquals(RearmStep.Cancel("deadline_passed"), wait.onStart(5L, pkg, optedOut = false, now = 21_000L))
    }

    @Test fun aNoBreakSpaceTheFieldReadsBackIsTheSameText() {
        assertNull(refusal(read(text = "I met Colton today. ")))
    }

    // ---- zero lessons -------------------------------------------------------------------------------------

    /**
     * Codex round 1, finding 2: the proof refreshes the SAVED node, never a focus search, so a sibling holding focus
     * with identical text leaves the dictated node unfocused; and no field's text is read until the saved node passes.
     */
    @Test fun identicalTextInASiblingFieldIsNeverTheDictatedFieldAndIsNeverRead() {
        textReads = 0
        val sibling = read(inputFocused = false)
        assertNull("no text is read from a node that is not proved", sibling.text)
        assertEquals(0, textReads)
        assertEquals("field_not_input_focused", refusal(sibling))
        read()
        assertEquals("the dictated field, proved, is read once", 1, textReads)
    }

    @Test fun theSamePackageInAnotherWindowIsNeverTheDictatedField() {
        textReads = 0
        assertEquals("window_not_focused", refusal(read(windowFocused = false)))
        assertEquals("focus_in_other_window", refusal(read(windowId = 8)))
        assertEquals("focus_in_other_package", refusal(read(packageName = "com.other.app")))
        assertEquals("field_not_visible", refusal(read(visible = false)))
        assertEquals("field_not_editable", refusal(read(editable = false)))
        assertEquals("no unproved node's text is read", 0, textReads)
    }

    @Test fun changedOrUnreadableTextEndsTheWait() {
        assertEquals("text_changed", refusal(read(text = "I met Koltyn today. ")))
        assertEquals("text_changed", refusal(read(text = "I met Colton today. More")))
        assertEquals("text_unreadable", refusal(read(text = null)))
        assertEquals("text_unreadable", refusal(read(showingHint = true)))
        assertEquals("rearm_read_failed", refusal(answer = null))
    }

    @Test fun aProtectedOrOptedOutFieldIsNeverLearnedFrom() {
        textReads = 0
        assertEquals("protected_field", refusal(read(protected = true)))
        assertEquals("a protected field's text is never read", 0, textReads)
        assertEquals(RearmStep.Cancel("input_opted_out_of_learning"), waiting().onStart(12L, pkg, optedOut = true, now = 1_100L))
        assertEquals("input_not_learnable", refusal(learnable = null))
    }

    @Test fun aStaleGenerationOrWorkerAnswerIsDiscarded() {
        assertEquals("input_generation_changed", refusal(learnable = 13L))
        assertEquals(RearmStep.Cancel("stale_input_generation"), waiting(since = 11L).onStart(11L, pkg, optedOut = false, now = 1_100L))
        // An answer for another token changes nothing; the proof is still pending.
        val wait = waiting()
        val proof = prove(wait)
        assertEquals(RearmStep.Wait, wait.answered(proof.token + 1, read(), 12L, true, 1_200L))
        assertEquals("proving", wait.state)
        // A read that outlived its bound ends the wait, and its late answer is discarded.
        assertEquals(RearmStep.Wait, wait.proofTimedOut(proof.token + 1))
        assertEquals(RearmStep.Cancel("rearm_proof_timed_out"), wait.proofTimedOut(proof.token))
        assertEquals(RearmStep.Wait, wait.answered(proof.token, read(), 12L, true, 1_200L))
    }

    @Test fun theWatchDeadlineBoundsTheProof() {
        assertEquals("deadline_passed", refusal(now = 21_000L))
    }

    @Test fun consentWithdrawnOrANewTakeEndsTheWait() {
        assertEquals("owners_not_current", refusal(owners = false))
    }

    @Test fun aForeignOrASecondFurtherSessionEndsTheWait() {
        assertEquals(RearmStep.Cancel("foreign_input_session"), waiting().onStart(12L, "com.other.app", optedOut = false, now = 1_100L))
        val twice = waiting()
        prove(twice)
        assertEquals(RearmStep.Cancel("second_input_session"), twice.onStart(13L, pkg, optedOut = false, now = 1_150L))
        val finished = waiting()
        prove(finished)
        assertEquals(RearmStep.Cancel("input_finished_during_proof"), finished.onFinish())
    }

    @Test fun anEditBeforeTheReArmCannotSupplyTheCorrection() {
        // During the wait, an edit from the field itself (timed after the watch began) breaks the proof.
        val edited = waiting()
        assertEquals(RearmStep.CheckSource, edited.onTextEvent(1_050L, window, pkg))
        assertEquals(RearmStep.Cancel("text_event_while_awaiting_input"), edited.onSourceAnswered(isTarget = true))
        // During the proof's read the source cannot be resolved beside it, so any such event ends the wait.
        val proving = waiting()
        prove(proving)
        assertEquals(RearmStep.Cancel("text_event_during_proof"), proving.onTextEvent(1_150L, window, pkg))
        // Another field's or app's text event says nothing about this one.
        assertEquals(RearmStep.Wait, waiting().onTextEvent(1_050L, 8, pkg))
        assertEquals(RearmStep.Wait, waiting().onTextEvent(1_050L, window, "com.other.app"))
        // After the re-arm only events from the cutoff on are read: the chain begins at the answer's time.
        val wait = waiting()
        val rearm = wait.answered(prove(wait).token, read(), 12L, true, 1_200L) as RearmStep.Rearm
        assertEquals(1_200L, rearm.cutoff)
        val watch = sources.getValue("DictionaryEditWatch.kt")
        assertTrue(watch.contains("Observation(proved.insertion, waiting.target, proved.generation, waiting.takeId, proved.cutoff, proved.deadline, rearmed = true)"))
        assertTrue(watch.contains("event.eventTime < current.armedAt -> \"event_before_arm\""))
    }

    @Test fun aCorrectionOutsideTheDictatedSpanIsNeverLearned() {
        val pasted = ObservedInsertion("Draft: I met Colton today. ", 7, 27)
        val wait = waiting(RearmEntry.PASTE_VERIFIED, insertion = pasted, since = 4L)
        val proof = wait.onStart(5L, pkg, optedOut = false, now = 1_100L) as RearmStep.Prove
        val rearm = wait.answered(proof.token, read(text = "Draft: I met Colton today. "), 5L, true, 1_200L) as RearmStep.Rearm
        val rejected = mutableListOf<String>()
        assertNull(FinishedEditCandidate.from(rearm.insertion, "Note: I met Colton today. ") { rejected += it })
        assertEquals(listOf("change_outside_dictated_span"), rejected)
    }

    @Test fun aMoveToAnotherEditorOrTheWindowsRemovalEndsTheWaitEvenIfTheUserReturns() {
        val moved = waiting()
        assertEquals(RearmStep.Wait, moved.onEditorFocused(isTarget = true))
        assertEquals(RearmStep.Cancel("focus_moved_to_other_editor"), moved.onEditorFocused(isTarget = false))
        assertEquals("a return to the field afterwards proves nothing", RearmStep.Wait, moved.onStart(12L, pkg, optedOut = false, now = 1_100L))
        val removed = waiting()
        assertEquals(RearmStep.Wait, removed.onWindowRemoved(8))
        assertEquals(RearmStep.Cancel("target_window_removed"), removed.onWindowRemoved(window))
    }

    // ---- Codex round 1, finding 3: the exact-source rule while waiting ------------------------------------

    @Test fun aSiblingsTextChangeInTheSameWindowDoesNotEndTheWaitAndTheFieldsOwnDoes() {
        val wait = waiting(RearmEntry.PASTE_VERIFIED, since = 4L)
        assertEquals(RearmStep.CheckSource, wait.onTextEvent(1_050L, window, pkg))
        assertEquals("a sibling's edit is ignored", RearmStep.Wait, wait.onSourceAnswered(isTarget = false))
        // The wait goes on and still learns once from the dictated field.
        val proof = wait.onStart(5L, pkg, optedOut = false, now = 1_100L) as RearmStep.Prove
        val rearm = wait.answered(proof.token, read(), 5L, true, 1_200L) as RearmStep.Rearm
        assertEquals("Colton" to "Koltyn", lesson(rearm, "I met Koltyn today. "))
        // The field's own edit, or one whose source cannot be resolved, ends it.
        val own = waiting()
        assertEquals(RearmStep.CheckSource, own.onTextEvent(1_050L, window, pkg))
        assertEquals(RearmStep.Cancel("text_event_while_awaiting_input"), own.onSourceAnswered(isTarget = true))
        val unknown = waiting()
        assertEquals(RearmStep.CheckSource, unknown.onTextEvent(1_050L, window, pkg))
        assertEquals(RearmStep.Cancel("text_event_source_unavailable"), unknown.onSourceAnswered(isTarget = null))
        // A source answer that lands after the start (the proof waits for it) is still applied.
        val late = waiting()
        assertEquals(RearmStep.CheckSource, late.onTextEvent(1_050L, window, pkg))
        prove(late)
        assertEquals(RearmStep.Cancel("text_event_while_awaiting_input"), late.onSourceAnswered(isTarget = true))
    }

    // ---- Codex round 1, finding 4: only a confirmed focus move ends the wait ------------------------------

    @Test fun aClickOnASiblingWithoutFocusDoesNotEndTheWaitAndAConfirmedMoveDoes() {
        assertEquals(false, isConfirmedEditorFocus(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_CLICKED, remembered = true))
        assertEquals(false, isConfirmedEditorFocus(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED, remembered = false))
        assertEquals(true, isConfirmedEditorFocus(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED, remembered = true))
        val service = sources.getValue("PasteAccessibilityService.kt")
        assertTrue(service.contains("if (isConfirmedEditorFocus(event.eventType, remembered)) dictionaryWatch?.editorRemembered(tracker::remembers)"))
        val moved = waiting()
        assertEquals(RearmStep.Cancel("focus_moved_to_other_editor"), moved.onEditorFocused(isTarget = false))
    }

    // ---- Codex round 1, finding 1: a start between the write and verification ----------------------------

    private fun lessonFrom(wait: EditWatchRearm, prove: RearmStep.Prove): Pair<String, String>? {
        val rearm = wait.answered(prove.token, read(), prove.generation, true, 1_200L) as RearmStep.Rearm
        return lesson(rearm, "I met Koltyn today. ")
    }

    @Test fun aStartBeforeVerificationIsJudgedLikeAStartAfterItInBothOrders() {
        val mark = InputWriteMark(generation = 11L, starts = 3L)
        // Order A: verified first, the field's start after. Nothing was seen since the write.
        val after = armPlan(commitSessionLive = null, mark = mark, since = inputSinceWrite(mark, 3L, null)) as ArmPlan.Await
        assertEquals(RearmEntry.PASTE_VERIFIED, after.entry)
        assertEquals(11L, after.sinceGeneration)
        assertNull(after.prior)
        val waitA = EditWatchRearm(after.entry, dictated, window, pkg, after.sinceGeneration, 1_000L, 21_000L)
        val proveA = waitA.onStart(13L, pkg, optedOut = false, now = 1_100L) as RearmStep.Prove
        // Order B: the field finished and started again (generations 12, 13) before the verifying read.
        val start = RearmStart(13L, pkg, optedOut = false)
        val before = armPlan(commitSessionLive = null, mark = mark, since = inputSinceWrite(mark, 4L, start)) as ArmPlan.Await
        assertEquals(13L, checkNotNull(before.prior).generation)
        val waitB = EditWatchRearm(before.entry, dictated, window, pkg, before.sinceGeneration, 1_000L, 21_000L)
        val proveB = waitB.onStart(before.prior!!.generation, before.prior!!.packageName, before.prior!!.optedOut, 1_100L) as RearmStep.Prove
        assertEquals(proveA.generation, proveB.generation)
        assertEquals("Colton" to "Koltyn", lessonFrom(waitA, proveA))
        assertEquals("Colton" to "Koltyn", lessonFrom(waitB, proveB))
    }

    @Test fun aCommitWhoseSessionMovedBeforeVerificationWaitsAndALiveOneWatchesNow() {
        val mark = InputWriteMark(generation = 11L, starts = 3L)
        assertEquals(ArmPlan.WatchNow, armPlan(commitSessionLive = true, mark = mark, since = InputSinceWrite.NoStart))
        val moved = armPlan(commitSessionLive = false, mark = mark, since = inputSinceWrite(mark, 4L, RearmStart(13L, pkg, false))) as ArmPlan.Await
        assertEquals(RearmEntry.COMMIT_MOVED_BEFORE_VERIFY, moved.entry)
        assertEquals(13L, checkNotNull(moved.prior).generation)
        // Only a finish since the write: wait for the start.
        val finished = armPlan(commitSessionLive = false, mark = mark, since = inputSinceWrite(mark, 3L, RearmStart(9L, pkg, false))) as ArmPlan.Await
        assertNull(finished.prior)
    }

    @Test fun twoStartsBetweenTheWriteAndVerificationLearnNothing() {
        val mark = InputWriteMark(generation = 11L, starts = 3L)
        val plan = armPlan(commitSessionLive = null, mark = mark, since = inputSinceWrite(mark, 5L, RearmStart(15L, pkg, false)))
        assertEquals("second_input_session_before_verify", (plan as ArmPlan.Refuse).check)
        assertEquals("no_write_mark", (armPlan(commitSessionLive = null, mark = null, since = null) as ArmPlan.Refuse).check)
        // A start older than the write is never taken for the post-write one.
        assertEquals(InputSinceWrite.SeveralStarts, inputSinceWrite(mark, 4L, RearmStart(10L, pkg, false)))
    }

    // ---- drift guard: the Android half --------------------------------------------------------------------

    private val sources =
        listOf("DictionaryEditWatch.kt", "EditorInputSession.kt", "EditorTargetTracker.kt", "AccessibilityInsertionRunner.kt", "PasteAccessibilityService.kt")
            .associateWith { File("src/main/java/com/envi/wispr/paste/$it").readText() }

    private fun slice(text: String, start: String, end: String): String {
        val from = text.indexOf(start)
        check(from >= 0) { "missing: $start" }
        val to = text.indexOf(end, from + start.length)
        check(to > from) { "no end for: $start" }
        return text.substring(from, to)
    }

    @Test fun thePipeTellsTheWatchAfterItsGenerationMovesAndKeepsItsStarts() {
        val session = sources.getValue("EditorInputSession.kt")
        val start = slice(session, "override fun onStartInput(", "\n    }\n")
        assertTrue(start.indexOf("generation += 1") in 0 until start.indexOf("dictionaryWatch?.inputStarted(start.generation, start.packageName, start.optedOut)"))
        assertTrue(start.indexOf("starts += 1") in 0 until start.indexOf("dictionaryWatch?.inputStarted("))
        assertTrue(start.indexOf("lastStart = start") in 0 until start.indexOf("dictionaryWatch?.inputStarted("))
        val finish = slice(session, "override fun onFinishInput()", "\n    }\n")
        assertTrue(finish.indexOf("generation += 1") in 0 until finish.indexOf("dictionaryWatch?.inputFinished(generation)"))
    }

    @Test fun onlyAPristineOrdinaryCommitWatchMayWaitAndNotesStaysOnItsSession() {
        val watch = sources.getValue("DictionaryEditWatch.kt")
        val pristine = slice(watch, "private fun waitForInput(", "\n    }\n")
        listOf(
            "current.candidate == null", "!sourceReadInFlight", "!current.deciding", "current.text == current.insertion.text",
            "current.target.eventHost == null", "!current.rearmed", "generation == current.inputGeneration + 1",
        ).forEach { assertTrue("the wait requires $it", pristine.contains(it)) }
        assertTrue(pristine.contains("cancel(\"input_session_changed\")"))
        // A restart without a finish is judged by its own start, so its wait begins one generation before it.
        assertTrue(pristine.contains("RearmEntry.COMMIT_RESTARTED -> generation - 1"))
        val await = slice(watch, "fun awaitInput(", "\n    }\n")
        assertTrue(await.contains("if (target.eventHost != null)"))
        // A start seen between the write and verification is judged at once, by the same machine.
        assertTrue(await.contains("if (prior != null) step(waiting, rearm.onStart(prior.generation, prior.packageName, prior.optedOut, now))"))
    }

    @Test fun theProofRefreshesTheSavedNodeOffMainAndNeverSearchesForFocus() {
        val watch = sources.getValue("DictionaryEditWatch.kt")
        val prove = slice(watch, "private fun prove(", "\n    }\n")
        assertTrue(prove.indexOf("if (waiting.sourceCheck) { waiting.deferredProof = token; return }") in 0 until prove.indexOf("sourceSlot.compareAndSet(false, true)"))
        assertTrue(prove.indexOf("sourceScope.launch {") in 0 until prove.indexOf("runCatching(probe)"))
        assertTrue(prove.contains("main.post { proofAnswered(waiting, token, read) }"))
        assertTrue(prove.contains("main.postDelayed(timeout, REARM_PROOF_MS)"))
        assertTrue(slice(watch, "private fun proofAnswered(", "\n    }\n").contains("if (awaiting !== waiting) return"))
        assertEquals(0, Regex("""\bfindFocus\(""").findAll(watch).count())
        // The text event's source is resolved off main, the slot released before the answer is posted.
        val check = slice(watch, "private fun checkSource(", "\n    }\n")
        assertTrue(check.indexOf("sourceScope.launch {") in 0 until check.indexOf("snapshot.getSource(0)"))
        assertTrue(check.indexOf("release()\n") in 0 until check.indexOf("main.post { sourceChecked(waiting, isTarget) }"))
        val probe = slice(sources.getValue("EditorTargetTracker.kt"), "fun rearmFocusProbe(", "\n    }\n")
        assertEquals("the probe searches for no focus", 0, Regex("""\bfindFocus\(""").findAll(probe).count())
        assertTrue(probe.indexOf("return probe@{") in 0 until probe.indexOf("!saved.refresh()"))
        assertTrue(probe.indexOf("!saved.refresh()") in 0 until probe.indexOf("RearmFocusRead.of("))
        assertTrue("text is read only through the proved factory", probe.contains("text = { saved.text?.toString() }"))
        assertEquals("one text read in the probe", 1, Regex("""saved\.text\b""").findAll(probe).count())
        listOf("lastTarget", "pinnedTarget", "targetEpoch").forEach { assertTrue("the probe touches no $it", !probe.contains(it)) }
    }

    @Test fun theRunnerMarksThePipeAtTheWriteAndDecidesTheWatchBeforeThePinClears() {
        val runner = sources.getValue("AccessibilityInsertionRunner.kt")
        val verified = slice(runner, "is InsertionAttempt.Tick.Verified ->", "InsertionAttempt.Tick.Rejected ->")
        assertTrue(verified.indexOf("attempt.watchArm(tick.route, pending.commitSession)") in 0 until verified.indexOf("finish(pending, InsertionOutcomeLine.Outcome.VERIFIED)"))
        assertTrue(verified.contains("onObservedInsertion?.invoke(owner, armed.first, armed.second, pending.writeMark)"))
        val commit = slice(runner, "override fun commit(payload: String): CommitOutcome {", "\n        }\n")
        assertTrue(commit.indexOf("pending.writeMark = inputSession()?.writeMark()") in 0 until commit.indexOf("captured.connection.commitText(payload, 1, null)"))
        val paste = slice(runner, "override fun paste(", "\n        }\n")
        assertTrue(paste.indexOf("pending.writeMark = inputSession()?.writeMark()") in 0 until paste.indexOf("node.performAction(AccessibilityNodeInfo.ACTION_PASTE)"))
        val service = sources.getValue("PasteAccessibilityService.kt")
        val arm = slice(service, "private fun armDictionaryWatch(", "\n    }\n")
        assertTrue(arm.indexOf("tracker.pinnedObservationTarget()") in 0 until arm.indexOf("armPlan(captured?.let(session::isLive), writeMark, writeMark?.let(session::inputSince))"))
        assertTrue(arm.indexOf("if (packageName == this.packageName) return skip(\"own_app_field\")") in 0 until arm.indexOf("armPlan("))
        assertTrue(arm.contains("dictionaryWatch?.awaitInput(evidence, target, plan.entry, plan.sinceGeneration, plan.prior, takeId)"))
    }
}
