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
    ) = EditWatchRearm<TextEventMeta>(entry, insertion, window, pkg, sinceGeneration = since, evidenceSince = 1_000L, deadline = 21_000L, focusSince = 1_000L)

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
        sameEditor: Boolean = true,
        showingHint: Boolean = false,
        text: String? = "I met Colton today. ",
    ) = RearmFocusRead.of(window, pkg, windowId, packageName, windowFocused, inputFocused, visible, editable, protected, sameEditor,
        hint = { showingHint }, text = { textReads++; text })

    /** A text event's metadata; the watch is never handed the event's text while it waits. */
    private class Meta(override val eventTime: Long, override val windowId: Int, override val packageName: String?) : TextEventMeta

    private fun ev(time: Long, windowId: Int, packageName: String?): TextEventMeta = Meta(time, windowId, packageName)

    private fun prove(wait: EditWatchRearm<TextEventMeta>, generation: Long = 12L): RearmStep.Prove =
        wait.onStart(generation, pkg, optedOut = false, now = 1_100L) as RearmStep.Prove

    /** A focus event's time after the watch began ([waiting]'s evidence cutoff is 1_000), and when settle holds end. */
    private val AFTER = 1_150L
    private val SETTLED = 1_500L
    private val FINAL = 1_550L

    /**
     * A passed gate's settle hold, ended with no focus event at [SETTLED], then the final proof launched and answered
     * passing at [FINAL] with no focus event since: the re-arm, judged on [learnable].
     */
    private fun armed(wait: EditWatchRearm<TextEventMeta>, step: RearmStep, learnable: Long, text: String = dictated.text): RearmStep.Rearm {
        assertEquals(RearmStep.Settle, step)
        val final = wait.settled(learnable, true, SETTLED) as RearmStep.Prove
        wait.proofLaunched(final.token)
        return wait.answered(final.token, read(text = text), learnable, true, FINAL) as RearmStep.Rearm
    }

    /** A text event handed to the machine; a held one is kept as the metadata itself. */
    private fun EditWatchRearm<TextEventMeta>.text(event: TextEventMeta): RearmStep = onTextEvent(event) { event }

    /** One source answer, as the watch gives it: for a held event, the machine's next one is taken first. */
    private fun EditWatchRearm<TextEventMeta>.source(isTarget: Boolean?): RearmStep {
        takeHeld()
        return onSourceAnswered(isTarget)
    }

    /** The one failed check a proof answer ends the wait with, or null when it re-armed. */
    private fun refusal(
        answer: RearmFocusRead? = read(),
        learnable: Long? = 12L,
        owners: Boolean = true,
        now: Long = 1_200L,
    ): String? {
        val wait = waiting()
        val step = wait.answered(prove(wait).token, answer, learnable, owners, now)
        return (step as? RearmStep.Cancel)?.check ?: null.also { assertEquals(RearmStep.Settle, step) }
    }

    private fun lesson(rearm: RearmStep.Rearm, edited: String): Pair<String, String>? =
        FinishedEditCandidate.from(rearm.insertion, edited)?.let { it.original to it.replacement }

    // ---- the two device failures, now learned once ----------------------------------------------------------

    @Test fun aCommitWhoseSessionFinishedLearnsOnePairAfterTheSameFieldStartsAgain() {
        val wait = waiting(RearmEntry.COMMIT_FINISHED)
        // The commit's own text event, timed before the watch began, is the insertion, not an edit.
        assertEquals(RearmStep.Wait, wait.text(ev(999L, window, pkg)))
        val proof = prove(wait)
        assertEquals(12L, proof.generation)
        val rearm = armed(wait, wait.answered(proof.token, read(), 12L, true, 1_200L), 12L)
        assertEquals(12L, rearm.generation)
        assertEquals("the chain starts when the final proof answers", FINAL, rearm.cutoff)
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
        val rearm = armed(wait, wait.answered(prove(wait).token, read(), 12L, true, 1_200L), 12L)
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
        val rearm = armed(wait, wait.answered(proof.token, read(text = "Search Colton schedule"), 6L, true, 1_200L), 6L, pasted.text)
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
        assertEquals(RearmStep.CheckSource, edited.text(ev(1_050L, window, pkg)))
        assertEquals(RearmStep.Cancel("text_event_while_awaiting_input"), edited.source(isTarget = true))
        // During the proof's read the event is held, and the field's own edit ends the wait once its source resolves.
        val proving = waiting()
        val proof = prove(proving)
        assertEquals(RearmStep.Hold, proving.text(ev(1_150L, window, pkg)))
        assertEquals(RearmStep.ResolveHeld, proving.answered(proof.token, read(), 12L, true, 1_200L))
        assertEquals(RearmStep.Cancel("text_event_during_proof"), proving.source(isTarget = true))
        // Another field's or app's text event says nothing about this one.
        assertEquals(RearmStep.Wait, waiting().text(ev(1_050L, 8, pkg)))
        assertEquals(RearmStep.Wait, waiting().text(ev(1_050L, window, "com.other.app")))
        // After the re-arm only events from the cutoff on are read: the chain begins when the settle hold ends.
        val wait = waiting()
        val rearm = armed(wait, wait.answered(prove(wait).token, read(), 12L, true, 1_200L), 12L)
        assertEquals(FINAL, rearm.cutoff)
        val watch = sources.getValue("DictionaryEditWatch.kt")
        assertTrue(watch.contains("Observation(proved.insertion, waiting.target, proved.generation, waiting.takeId, proved.cutoff, proved.deadline,\n            waiting.continuity, rearmed = true)"))
        assertTrue(watch.contains("event.eventTime < current.armedAt -> \"event_before_arm\""))
    }

    @Test fun aCorrectionOutsideTheDictatedSpanIsNeverLearned() {
        val pasted = ObservedInsertion("Draft: I met Colton today. ", 7, 27)
        val wait = waiting(RearmEntry.PASTE_VERIFIED, insertion = pasted, since = 4L)
        val proof = wait.onStart(5L, pkg, optedOut = false, now = 1_100L) as RearmStep.Prove
        val rearm = armed(wait, wait.answered(proof.token, read(text = "Draft: I met Colton today. "), 5L, true, 1_200L), 5L, pasted.text)
        val rejected = mutableListOf<String>()
        assertNull(FinishedEditCandidate.from(rearm.insertion, "Note: I met Colton today. ") { rejected += it })
        assertEquals(listOf("change_outside_dictated_span"), rejected)
    }

    @Test fun aMoveToAnotherEditorOrTheWindowsRemovalEndsTheWaitEvenIfTheUserReturns() {
        val moved = waiting()
        assertEquals(RearmStep.Wait, moved.onEditorFocused(isTarget = true, eventTime = AFTER))
        assertEquals(RearmStep.Cancel("focus_moved_to_other_editor"), moved.onEditorFocused(isTarget = false, eventTime = AFTER))
        assertEquals("a return to the field afterwards proves nothing", RearmStep.Wait, moved.onStart(12L, pkg, optedOut = false, now = 1_100L))
        val removed = waiting()
        assertEquals(RearmStep.Wait, removed.onWindowRemoved(8))
        assertEquals(RearmStep.Cancel("target_window_removed"), removed.onWindowRemoved(window))
    }

    // ---- Codex round 1, finding 3: the exact-source rule while waiting ------------------------------------

    @Test fun aSiblingsTextChangeInTheSameWindowDoesNotEndTheWaitAndTheFieldsOwnDoes() {
        val wait = waiting(RearmEntry.PASTE_VERIFIED, since = 4L)
        assertEquals(RearmStep.CheckSource, wait.text(ev(1_050L, window, pkg)))
        assertEquals("a sibling's edit is ignored", RearmStep.Wait, wait.source(isTarget = false))
        // The wait goes on and still learns once from the dictated field.
        val proof = wait.onStart(5L, pkg, optedOut = false, now = 1_100L) as RearmStep.Prove
        val rearm = armed(wait, wait.answered(proof.token, read(), 5L, true, 1_200L), 5L)
        assertEquals("Colton" to "Koltyn", lesson(rearm, "I met Koltyn today. "))
        // The field's own edit, or one whose source cannot be resolved, ends it.
        val own = waiting()
        assertEquals(RearmStep.CheckSource, own.text(ev(1_050L, window, pkg)))
        assertEquals(RearmStep.Cancel("text_event_while_awaiting_input"), own.source(isTarget = true))
        val unknown = waiting()
        assertEquals(RearmStep.CheckSource, unknown.text(ev(1_050L, window, pkg)))
        assertEquals(RearmStep.Cancel("text_event_source_unavailable"), unknown.source(isTarget = null))
        // A source answer that lands after the start (the proof waits for it) is still applied.
        val late = waiting()
        assertEquals(RearmStep.CheckSource, late.text(ev(1_050L, window, pkg)))
        prove(late)
        assertEquals(RearmStep.Cancel("text_event_while_awaiting_input"), late.source(isTarget = true))
    }

    // ---- Codex round 1, finding 4: only a confirmed focus move ends the wait ------------------------------

    @Test fun aClickOnASiblingWithoutFocusDoesNotEndTheWaitAndAConfirmedMoveDoes() {
        assertEquals(false, isConfirmedEditorFocus(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_CLICKED, remembered = true))
        assertEquals(false, isConfirmedEditorFocus(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED, remembered = false))
        assertEquals(true, isConfirmedEditorFocus(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED, remembered = true))
        val service = sources.getValue("PasteAccessibilityService.kt")
        assertTrue(service.contains("if (isConfirmedEditorFocus(event.eventType, remembered)) dictionaryWatch?.editorRemembered(tracker::remembersAs, event.eventTime)"))
        val moved = waiting()
        assertEquals(RearmStep.Cancel("focus_moved_to_other_editor"), moved.onEditorFocused(isTarget = false, eventTime = AFTER))
    }

    // ---- Codex round 1, finding 1: a start between the write and verification ----------------------------

    private fun lessonFrom(wait: EditWatchRearm<TextEventMeta>, prove: RearmStep.Prove): Pair<String, String>? {
        val rearm = armed(wait, wait.answered(prove.token, read(), prove.generation, true, 1_200L), prove.generation)
        return lesson(rearm, "I met Koltyn today. ")
    }

    @Test fun aStartBeforeVerificationIsJudgedLikeAStartAfterItInBothOrders() {
        val mark = InputWriteMark(generation = 11L, starts = 3L, optedOut = false, atUptime = 900L)
        // Order A: verified first, the field's start after. Nothing was seen since the write.
        val after = armPlan(commitSessionLive = null, mark = mark, since = inputSinceWrite(mark, 3L, null)) as ArmPlan.Await
        assertEquals(RearmEntry.PASTE_VERIFIED, after.entry)
        assertEquals(11L, after.sinceGeneration)
        assertNull(after.prior)
        val waitA = EditWatchRearm<TextEventMeta>(after.entry, dictated, window, pkg, after.sinceGeneration, 1_000L, 21_000L, 1_000L)
        val proveA = waitA.onStart(13L, pkg, optedOut = false, now = 1_100L) as RearmStep.Prove
        // Order B: the field finished and started again (generations 12, 13) before the verifying read.
        val start = RearmStart(13L, pkg, optedOut = false)
        val before = armPlan(commitSessionLive = null, mark = mark, since = inputSinceWrite(mark, 4L, start)) as ArmPlan.Await
        assertEquals(13L, checkNotNull(before.prior).generation)
        val waitB = EditWatchRearm<TextEventMeta>(before.entry, dictated, window, pkg, before.sinceGeneration, 1_000L, 21_000L, 1_000L)
        val proveB = waitB.onStart(before.prior!!.generation, before.prior!!.packageName, before.prior!!.optedOut, 1_100L) as RearmStep.Prove
        assertEquals(proveA.generation, proveB.generation)
        assertEquals("Colton" to "Koltyn", lessonFrom(waitA, proveA))
        assertEquals("Colton" to "Koltyn", lessonFrom(waitB, proveB))
    }

    @Test fun aCommitWhoseSessionMovedBeforeVerificationWaitsAndALiveOneWatchesNow() {
        val mark = InputWriteMark(generation = 11L, starts = 3L, optedOut = false, atUptime = 900L)
        assertEquals(ArmPlan.WatchNow, armPlan(commitSessionLive = true, mark = mark, since = InputSinceWrite.NoStart))
        val moved = armPlan(commitSessionLive = false, mark = mark, since = inputSinceWrite(mark, 4L, RearmStart(13L, pkg, false))) as ArmPlan.Await
        assertEquals(RearmEntry.COMMIT_MOVED_BEFORE_VERIFY, moved.entry)
        assertEquals(13L, checkNotNull(moved.prior).generation)
        // Only a finish since the write: wait for the start.
        val finished = armPlan(commitSessionLive = false, mark = mark, since = inputSinceWrite(mark, 3L, RearmStart(9L, pkg, false))) as ArmPlan.Await
        assertNull(finished.prior)
    }

    @Test fun twoStartsBetweenTheWriteAndVerificationLearnNothing() {
        val mark = InputWriteMark(generation = 11L, starts = 3L, optedOut = false, atUptime = 900L)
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
            "sawFieldEdit = current.sawFieldEdit", "candidate = current.candidate != null", "sourceReadInFlight = current.readInFlight || current.queued.isNotEmpty()",
            "deciding = current.deciding", "textUnchanged = current.text == current.insertion.text",
            "delegated = current.target.eventHost != null", "rearmed = current.rearmed",
            "nextGeneration = generation == current.inputGeneration + 1", "departed = current.continuity.veto() != null",
        ).forEach { assertTrue("the wait is judged on $it", pristine.contains(it)) }
        // Each of those alone refuses the wait.
        val ok = isPristineForWait(false, false, false, false, true, false, false, true, false)
        assertTrue(ok)
        assertTrue(!isPristineForWait(false, true, false, false, true, false, false, true, false))
        assertTrue(!isPristineForWait(false, false, true, false, true, false, false, true, false))
        assertTrue(!isPristineForWait(false, false, false, true, true, false, false, true, false))
        assertTrue(!isPristineForWait(false, false, false, false, false, false, false, true, false))
        assertTrue(!isPristineForWait(false, false, false, false, true, true, false, true, false))
        assertTrue(!isPristineForWait(false, false, false, false, true, false, true, true, false))
        assertTrue(!isPristineForWait(false, false, false, false, true, false, false, false, false))
        assertTrue(!isPristineForWait(false, false, false, false, true, false, false, true, departed = true))
        assertTrue(pristine.contains("cancel(\"input_session_changed\")"))
        // A restart without a finish is judged by its own start, so its wait begins one generation before it.
        assertTrue(pristine.contains("RearmEntry.COMMIT_RESTARTED -> generation - 1"))
        val await = slice(watch, "fun awaitInput(", "\n    }\n")
        assertTrue(await.contains("if (target.eventHost != null)"))
        // A start seen between the write and verification is judged at once, by the same machine.
        assertTrue(await.contains("if (prior != null) step(waiting, rearm.onReplayedStart(prior, learnableGeneration(packageName), now))"))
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
        assertTrue(probe.indexOf("return probe@{") in 0 until probe.indexOf("refresh = { saved.refresh() }"))
        assertTrue(probe.indexOf("authorizedRearmRead(") in 0 until probe.indexOf("RearmFocusRead.of("))
        assertTrue("text is read only through the proved factory", probe.contains("text = { saved.text?.toString() },") && probe.contains("text = text,"))
        assertEquals("one text read in the probe", 1, Regex("""saved\.text\b""").findAll(probe).count())
        listOf("lastTarget", "pinnedTarget", "targetEpoch").forEach { assertTrue("the probe touches no $it", !probe.contains(it)) }
    }

    @Test fun theRunnerMarksThePipeAtTheWriteAndDecidesTheWatchBeforeThePinClears() {
        val runner = sources.getValue("AccessibilityInsertionRunner.kt")
        val verified = slice(runner, "is InsertionAttempt.Tick.Verified ->", "InsertionAttempt.Tick.Rejected ->")
        assertTrue(verified.indexOf("attempt.watchArm(tick.route, pending.commitSession)") in 0 until verified.indexOf("finish(pending, InsertionOutcomeLine.Outcome.VERIFIED)"))
        assertTrue(verified.contains("onObservedInsertion?.invoke(owner, armed.first, armed.second, pending.continuity)"))
        assertTrue(verified.indexOf("pending.continuityHandedOff = true") in 0 until verified.indexOf("onObservedInsertion?.invoke("))
        // The take's continuity record is opened at the write, from the write mark and the pin.
        assertTrue(runner.contains("pending.continuity = inputSession()?.writeMark(tracker.pinnedOptOutMark)?.let(tracker::openContinuity)"))
        val commit = slice(runner, "override fun commit(payload: String): CommitOutcome {", "\n        }\n")
        assertTrue(commit.indexOf("openContinuity()") in 0 until commit.indexOf("captured.connection.commitText(payload, 1, null)"))
        val paste = slice(runner, "override fun paste(", "\n        }\n")
        assertTrue(paste.indexOf("openContinuity()") in 0 until paste.indexOf("node.performAction(AccessibilityNodeInfo.ACTION_PASTE)"))
        // A take that never hands its record over closes it when it finishes.
        assertTrue(runner.contains("if (!pending.continuityHandedOff) pending.continuity?.close()"))
        val service = sources.getValue("PasteAccessibilityService.kt")
        val arm = slice(service, "private fun armDictionaryWatch(", "\n    }\n")
        assertTrue(arm.indexOf("tracker.pinnedObservationTarget()") in 0 until arm.indexOf("armPlan(captured?.let(session::isLive), writeMark, writeMark.let(session::inputSince))"))
        assertTrue(arm.indexOf("if (packageName == this.packageName) return skip(\"own_app_field\")") in 0 until arm.indexOf("armPlan("))
        assertTrue(arm.contains("watcher.awaitInput(evidence, target, plan.entry, plan.sinceGeneration, plan.prior, takeId, continuity)"))
        assertTrue(arm.contains("watcher.arm(evidence, target, generation, takeId, continuity)"))
    }

    // ---- Codex round 2, finding 1: the opt-out at the write survives a restart -----------------------------

    @Test fun aWriteIntoAnOptedOutSessionLearnsNothingWhateverTheNextSessionSays() {
        val optedOut = InputWriteMark(generation = 11L, starts = 3L, optedOut = true, atUptime = 900L)
        val refused = "write_session_opted_out_of_learning"
        // Order A: verified before the restart; nothing started since the write.
        assertEquals(refused, (armPlan(commitSessionLive = false, mark = optedOut, since = InputSinceWrite.NoStart) as ArmPlan.Refuse).check)
        assertEquals(refused, (armPlan(commitSessionLive = null, mark = optedOut, since = InputSinceWrite.NoStart) as ArmPlan.Refuse).check)
        // Order B: a replacement session that allows learning started before verification.
        val learnableStart = RearmStart(13L, pkg, optedOut = false)
        assertEquals(refused, (armPlan(commitSessionLive = false, mark = optedOut, since = inputSinceWrite(optedOut, 4L, learnableStart)) as ArmPlan.Refuse).check)
        assertEquals(refused, (armPlan(commitSessionLive = null, mark = optedOut, since = inputSinceWrite(optedOut, 4L, learnableStart)) as ArmPlan.Refuse).check)
        // A commit whose session is still live does not watch either.
        assertEquals(refused, (armPlan(commitSessionLive = true, mark = optedOut, since = InputSinceWrite.NoStart) as ArmPlan.Refuse).check)
        // The same write into a session that allows learning waits: the refusal is the opt-out's alone.
        val allowed = InputWriteMark(generation = 11L, starts = 3L, optedOut = false, atUptime = 900L)
        assertTrue(armPlan(commitSessionLive = false, mark = allowed, since = inputSinceWrite(allowed, 4L, learnableStart)) is ArmPlan.Await)
        assertEquals(ArmPlan.WatchNow, armPlan(commitSessionLive = true, mark = allowed, since = InputSinceWrite.NoStart))
        val session = sources.getValue("EditorInputSession.kt")
        assertTrue(slice(session, "private fun liveOptedOut(", "\n\n").contains("it.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0"))
        assertTrue(slice(session, "fun writeMark(pin: InputOptOutMark?): InputWriteMark", "\n    )\n")
            .contains("optedOut = stickyOptOut(pin, pin?.let { optOutStarts[it.packageName] } ?: 0L, liveOptedOut(null)),"))
    }

    // ---- Codex round 2, finding 2: no event text is inspected before the source is verified --------------

    /** Metadata whose every read is counted; the interface has no text, so the machine cannot read any. */
    private class CountedMeta(private val time: Long, private val window: Int, private val pkg: String?) : TextEventMeta {
        var reads = 0
        override val eventTime: Long get() = time.also { reads++ }
        override val windowId: Int get() = window.also { reads++ }
        override val packageName: String? get() = pkg.also { reads++ }
    }

    @Test fun aWaitingWatchReadsOnlyMetadataFromAnyTextEvent() {
        assertEquals("the metadata a waiting watch is handed has no text accessor", 0,
            TextEventMeta::class.java.methods.count { it.name.contains("text", ignoreCase = true) })
        // Metadata-failing (other window, other package, before the watch) and sibling events: judged on metadata.
        val failing = listOf(CountedMeta(1_050L, 8, pkg), CountedMeta(1_050L, window, "com.other.app"), CountedMeta(999L, window, pkg))
        failing.forEach { assertEquals(RearmStep.Wait, waiting().text(it)) }
        assertTrue("each was judged on its metadata", failing.all { it.reads > 0 })
        val sibling = waiting()
        assertEquals(RearmStep.CheckSource, sibling.text(CountedMeta(1_050L, window, pkg)))
        assertEquals(RearmStep.Wait, sibling.source(isTarget = false))
        // On main the waiting branch hands over metadata and reads none of the event's text, not even for a space no-op.
        val watch = sources.getValue("DictionaryEditWatch.kt")
        val handler = slice(watch, "fun onTextChanged(", "\n    }\n")
        val branch = slice(handler, "awaiting?.let { waiting ->", "\n            return\n")
        assertTrue(branch.contains("waiting.rearm.onTextEvent(EventMeta(event)) { AccessibilityEvent(event) }"))
        listOf("isFoldedNoOp", "beforeText", "event.text", "addedCount", "removedCount", "fromIndex").forEach {
            assertTrue("the waiting branch reads no $it", !branch.contains(it))
        }
        assertTrue("nothing reads the event before the waiting branch",
            slice(handler, "fun onTextChanged(", "awaiting?.let { waiting ->").count { it == '.' } == 0)
        val meta = slice(watch, "private class EventMeta(", "\n}\n")
        listOf(".text", "beforeText", "contentDescription").forEach { assertTrue("the metadata copy reads no $it", !meta.contains(it)) }
    }

    // ---- Codex round 4: the focus and event-timing class, one row per entry ------------------------------
    // (a) a false cancel while the field still holds focus with the verified text; (b) an activation after focus left.

    /** A launched proof for [wait]: its read has begun, so focus changes from here on can make it stale. */
    private fun launched(wait: EditWatchRearm<TextEventMeta>): RearmStep.Prove = prove(wait).also { wait.proofLaunched(it.token) }

    private fun answer(wait: EditWatchRearm<TextEventMeta>, proof: RearmStep.Prove, learnable: Long? = 12L, owners: Boolean = true, now: Long = 1_200L) =
        wait.answered(proof.token, read(), learnable, owners, now)

    @Test fun whichEventsTouchFocusAndWhatTheyMean() {
        val focused = const("TYPE_VIEW_FOCUSED")
        val windows = const("TYPE_WINDOWS_CHANGED")
        assertEquals(FocusMove.REMEMBERED_VIEW, focusMove(focused, remembered = true, ownWindowState = false))
        assertEquals(FocusMove.OTHER_VIEW, focusMove(focused, remembered = false, ownWindowState = false))
        // Every window change, whatever its kind (a bounds or title change may stand in for a replaced focus change).
        assertEquals(FocusMove.WINDOW, focusMove(windows, remembered = false, ownWindowState = false))
        assertEquals(FocusMove.WINDOW, focusMove(windows, remembered = false, ownWindowState = true))
        assertEquals(FocusMove.NONE, focusMove(const("TYPE_VIEW_CLICKED"), remembered = true, ownWindowState = false))
        assertEquals(FocusSignal.AMBIGUOUS, focusSignal(FocusMove.WINDOW, onTarget = false))
        assertEquals(FocusSignal.DEPARTURE, focusSignal(FocusMove.REMEMBERED_VIEW, onTarget = false))
        assertEquals(FocusSignal.DEPARTURE, focusSignal(FocusMove.OTHER_VIEW, onTarget = false))
        assertEquals(FocusSignal.NONE, focusSignal(FocusMove.NONE, onTarget = false))
        val watch = sources.getValue("DictionaryEditWatch.kt")
        val changed = slice(watch, "fun focusChanged(", "\n    }\n")
        assertTrue(changed.contains("step(waiting, waiting.rearm.onFocusSignal(focusSignal(move, onTarget), eventTime))"))
        val prove = slice(watch, "private fun prove(", "\n    }\n")
        assertTrue(prove.indexOf("waiting.rearm.proofLaunched(token)") in 0 until prove.indexOf("sourceScope.launch {"))
        val service = sources.getValue("PasteAccessibilityService.kt")
        assertTrue(service.contains("val focusMove = focusMove(event.eventType, remembered, isOwnWindowState(packageName, event.packageName?.toString()))"))
        assertTrue(service.contains("if (focusMove != FocusMove.NONE) dictionaryWatch?.focusChanged(focusMove, event.eventTime, tracker::remembersAs)"))
    }

    @Test fun a1ThePreviousWindowsDelayedFocusLossDuringTheProofReProvesAndTheFreshProofReArms() {
        val wait = waiting()
        val first = launched(wait)
        assertEquals(RearmStep.Wait, wait.onFocusSignal(FocusSignal.AMBIGUOUS, AFTER))
        val again = answer(wait, first) as RearmStep.Prove
        assertEquals(12L, again.generation)
        wait.proofLaunched(again.token)
        val rearm = armed(wait, answer(wait, again, now = 1_300L), 12L)
        assertEquals("Colton" to "Koltyn", lesson(rearm, "I met Koltyn today. "))
        // A read taken while focus was settling may say the window is unfocused: it is re-read, never trusted to cancel.
        val settling = waiting()
        val p = launched(settling)
        settling.onFocusSignal(FocusSignal.AMBIGUOUS, AFTER)
        assertTrue(settling.answered(p.token, read(windowFocused = false), 12L, true, 1_200L) is RearmStep.Prove)
    }

    @Test fun a2TheTargetWindowsOwnDelayedFocusEventReProvesAndTheFreshProofReArms() {
        // Coalesced by type, the target window's own focus event may be the only one delivered: never ignored.
        assertEquals(FocusSignal.AMBIGUOUS, focusSignal(FocusMove.WINDOW, onTarget = false))
        val wait = waiting()
        val proof = launched(wait)
        assertEquals(RearmStep.Wait, wait.onFocusSignal(FocusSignal.AMBIGUOUS, AFTER))
        val again = answer(wait, proof) as RearmStep.Prove
        wait.proofLaunched(again.token)
        assertEquals("Colton" to "Koltyn", lesson(armed(wait, answer(wait, again, now = 1_300L), 12L), "I met Koltyn today. "))
        // The same event as the target's focus LOSS: the fresh proof reads the window unfocused and ends the wait.
        val lost = waiting()
        val p = launched(lost)
        lost.onFocusSignal(FocusSignal.AMBIGUOUS, AFTER)
        val fresh = answer(lost, p) as RearmStep.Prove
        lost.proofLaunched(fresh.token)
        assertEquals(RearmStep.Cancel("window_not_focused"), lost.answered(fresh.token, read(windowFocused = false), 12L, true, 1_300L))
    }

    @Test fun a3TheTargetNodesOwnDelayedViewFocusIsNothing() {
        assertEquals(FocusSignal.NONE, focusSignal(FocusMove.REMEMBERED_VIEW, onTarget = true))
        assertEquals(RearmStep.Wait, waiting().onEditorFocused(isTarget = true, eventTime = AFTER))
    }

    // a4 (a sibling's text event during the proof or the resolution is held, resolved and ignored) is
    // aSiblingsEditDuringTheProofStillLetsTheReArmHappen below.

    @Test fun a5AWindowChangeBeforeTheReadLaunchesOrBeforeAnyStartIsIgnored() {
        val before = waiting()
        assertEquals(RearmStep.Wait, before.onFocusSignal(FocusSignal.AMBIGUOUS, AFTER))
        // A departure is not: it ends the wait before any start too (Codex round 10, finding 2).
        assertEquals(RearmStep.Cancel("focus_moved_while_awaiting_input"), before.onFocusSignal(FocusSignal.DEPARTURE, AFTER))
        // A proof deferred behind a pre-start source check has not launched its read: the change predates it.
        val deferred = waiting()
        val proof = prove(deferred)
        assertEquals(RearmStep.Wait, deferred.onFocusSignal(FocusSignal.AMBIGUOUS, AFTER))
        deferred.proofLaunched(proof.token)
        assertTrue(answer(deferred, proof) == RearmStep.Settle)
    }

    @Test fun a6AWindowChangeDuringTheResolutionReProvesRatherThanCancels() {
        val (wait, proof) = heldThroughProof(1_150L)
        wait.proofLaunched(proof.token)
        assertEquals(RearmStep.ResolveHeld, answer(wait, proof))
        assertEquals(RearmStep.Wait, wait.onFocusSignal(FocusSignal.AMBIGUOUS, AFTER))
        assertEquals(RearmStep.Activate, wait.source(isTarget = false))
        val again = wait.activate(12L, true, 1_250L) as RearmStep.Prove
        wait.proofLaunched(again.token)
        assertTrue(answer(wait, again, now = 1_300L) == RearmStep.Settle)
    }

    @Test fun b1FocusThatStaysUnsettledAcrossTheBoundedReProofsEndsTheWait() {
        val wait = waiting()
        var proof = launched(wait)
        repeat(EditWatchRearm.MAX_REPROOFS) {
            wait.onFocusSignal(FocusSignal.AMBIGUOUS, AFTER)
            proof = answer(wait, proof) as RearmStep.Prove
            wait.proofLaunched(proof.token)
        }
        wait.onFocusSignal(FocusSignal.AMBIGUOUS, AFTER)
        assertEquals(RearmStep.Cancel("focus_unsettled_after_reproofs"), answer(wait, proof))
        // A fresh proof that reads the window unfocused ends it on its own answer.
        val left = waiting()
        val p = launched(left)
        left.onFocusSignal(FocusSignal.AMBIGUOUS, AFTER)
        val fresh = answer(left, p) as RearmStep.Prove
        left.proofLaunched(fresh.token)
        assertEquals(RearmStep.Cancel("window_not_focused"), left.answered(fresh.token, read(windowFocused = false), 12L, true, 1_300L))
    }

    @Test fun b2FocusLeavingDuringTheResolutionIsReCheckedBeforeActivation() {
        val (wait, proof) = heldThroughProof(1_150L, 1_160L)
        wait.proofLaunched(proof.token)
        assertEquals(RearmStep.ResolveHeld, answer(wait, proof))
        assertEquals(RearmStep.Wait, wait.source(isTarget = false))
        wait.onFocusSignal(FocusSignal.AMBIGUOUS, AFTER)
        assertEquals(RearmStep.Activate, wait.source(isTarget = false))
        assertTrue("never activates on the passed proof", wait.activate(12L, true, 1_250L) is RearmStep.Prove)
        val watch = sources.getValue("DictionaryEditWatch.kt")
        assertTrue(slice(watch, "private fun step(", "\n    }\n").contains("RearmStep.Activate -> activate(waiting)"))
        val activate = slice(watch, "private fun activate(", "\n    }\n")
        assertTrue(activate.contains("waiting.rearm.activate(learnableGeneration(waiting.rearm.packageName), ownersCurrent(waiting),"))
    }

    @Test fun b3AnotherViewTakingFocusDuringTheProofOrResolutionEndsTheWait() {
        val proving = waiting()
        launched(proving)
        assertEquals(RearmStep.Cancel("focus_moved_during_proof"), proving.onFocusSignal(FocusSignal.DEPARTURE, AFTER))
        val (resolving, proof) = heldThroughProof(1_150L)
        resolving.proofLaunched(proof.token)
        assertEquals(RearmStep.ResolveHeld, answer(resolving, proof))
        assertEquals(RearmStep.Cancel("focus_moved_during_proof"), resolving.onFocusSignal(FocusSignal.DEPARTURE, AFTER))
    }

    // b4 (another editor focused at any point ends the wait) is
    // aMoveToAnotherEditorOrTheWindowsRemovalEndsTheWaitEvenIfTheUserReturns above.

    @Test fun b5TheActivationGateIsJudgedAgainAfterTheResolution() {
        fun resolved(): EditWatchRearm<TextEventMeta> {
            val (wait, proof) = heldThroughProof(1_150L)
            assertEquals(RearmStep.ResolveHeld, answer(wait, proof))
            assertEquals(RearmStep.Activate, wait.source(isTarget = false))
            return wait
        }
        assertEquals(RearmStep.Cancel("owners_not_current"), resolved().activate(12L, ownersCurrent = false, now = 1_250L))
        assertEquals(RearmStep.Cancel("input_generation_changed"), resolved().activate(13L, true, 1_250L))
        assertEquals(RearmStep.Cancel("input_not_learnable"), resolved().activate(null, true, 1_250L))
        assertEquals(RearmStep.Cancel("deadline_passed"), resolved().activate(12L, true, 21_000L))
        val wait = resolved()
        val rearm = armed(wait, wait.activate(12L, true, 1_250L), 12L)
        assertEquals("the chain starts when the final proof answers", FINAL, rearm.cutoff)
        val watch = sources.getValue("DictionaryEditWatch.kt")
        assertTrue(slice(watch, "private fun ownersCurrent(", "\n\n")
            .contains("DictionaryConsent.allowed && takeCurrent(waiting.takeId) && waiting.target.isCurrent()"))
    }

    @Test fun b6AStaleProofAnswerAfterAReProofIsDiscarded() {
        val wait = waiting()
        val first = launched(wait)
        wait.onFocusSignal(FocusSignal.AMBIGUOUS, AFTER)
        val again = answer(wait, first) as RearmStep.Prove
        assertEquals(RearmStep.Wait, answer(wait, first))
        assertEquals(RearmStep.Wait, wait.proofTimedOut(first.token))
        wait.proofLaunched(again.token)
        assertTrue(answer(wait, again) == RearmStep.Settle)
    }

    @Test fun b7AnInputFinishOrStartDuringAReProofEndsTheWait() {
        val wait = waiting()
        val first = launched(wait)
        wait.onFocusSignal(FocusSignal.AMBIGUOUS, AFTER)
        answer(wait, first) as RearmStep.Prove
        assertEquals(RearmStep.Cancel("input_finished_during_proof"), wait.onFinish())
        val started = waiting()
        val p = launched(started)
        started.onFocusSignal(FocusSignal.AMBIGUOUS, AFTER)
        answer(started, p) as RearmStep.Prove
        assertEquals(RearmStep.Cancel("second_input_session"), started.onStart(13L, pkg, false, 1_250L))
    }

    @Test fun b8AFieldEditedThenUndoneBeforeTheRestartNeverWaits() {
        // Equal text after an undo is not pristine: the accepted edit alone refuses the wait.
        assertTrue(!isPristineForWait(sawFieldEdit = true, candidate = false, sourceReadInFlight = false, deciding = false,
            textUnchanged = true, delegated = false, rearmed = false, nextGeneration = true, departed = false))
        val watch = sources.getValue("DictionaryEditWatch.kt")
        assertTrue(watch.indexOf("if (read.second != current.text) current.sawFieldEdit = true") in 0 until watch.indexOf("current.text = read.second"))
    }


    @Test fun theProofNeverTogglesTheSharedCacheAndTheInsertionPathKeepsItsOwnUncachedRead() {
        val tracker = sources.getValue("EditorTargetTracker.kt")
        val probe = slice(tracker, "fun rearmFocusProbe(", "\n    }\n")
        assertTrue(probe.indexOf("return probe@{") in 0 until probe.indexOf("windowFocused = { isInFocusedWindow(windowId) }"))
        listOf("Uncached", "setCacheEnabled", "isCacheEnabled").forEach { assertTrue("the probe uses no $it", !probe.contains(it)) }
        assertTrue("no lock is shared between the learner and the insertion path", !tracker.contains("CacheBypassGate"))
        val uncached = slice(tracker, "private fun isInFocusedWindowUncached(windowId: Int): Boolean =", "\n    )")
        assertTrue(uncached.contains("isCacheEnabled = { service.isCacheEnabled }"))
        assertTrue(uncached.contains("setCacheEnabled = service::setCacheEnabled"))
    }

    // ---- Codex round 3, finding 3: text events during the proof are held and resolved, not fatal ------------

    private fun heldThroughProof(vararg times: Long): Pair<EditWatchRearm<TextEventMeta>, RearmStep.Prove> {
        val wait = waiting()
        val proof = prove(wait)
        times.forEach { assertEquals(RearmStep.Hold, wait.text(ev(it, window, pkg))) }
        return wait to proof
    }

    @Test fun aSiblingsEditDuringTheProofStillLetsTheReArmHappen() {
        val (wait, proof) = heldThroughProof(1_150L, 1_160L)
        // Other windows and packages are still judged on metadata alone and never held.
        assertEquals(RearmStep.Wait, wait.text(ev(1_150L, 8, pkg)))
        assertEquals(RearmStep.ResolveHeld, wait.answered(proof.token, read(), 12L, true, 1_200L))
        assertEquals("resolving", wait.state)
        assertEquals(RearmStep.Wait, wait.source(isTarget = false))
        // An event landing while the held ones resolve is held and resolved too.
        assertEquals(RearmStep.Hold, wait.text(ev(1_210L, window, pkg)))
        assertEquals(RearmStep.Wait, wait.source(isTarget = false))
        assertEquals(RearmStep.Activate, wait.source(isTarget = false))
        val rearm = armed(wait, wait.activate(12L, true, 1_250L), 12L)
        assertEquals(FINAL, rearm.cutoff)
        assertEquals("Colton" to "Koltyn", lesson(rearm, "I met Koltyn today. "))
        // With nothing held the proof re-arms at once, as before.
        val clean = waiting()
        assertTrue(clean.answered(prove(clean).token, read(), 12L, true, 1_200L) == RearmStep.Settle)
    }

    @Test fun theDictatedFieldsOwnEditDuringTheProofEndsTheWait() {
        val (wait, proof) = heldThroughProof(1_150L, 1_160L)
        assertEquals(RearmStep.ResolveHeld, wait.answered(proof.token, read(), 12L, true, 1_200L))
        assertEquals(RearmStep.Wait, wait.source(isTarget = false))
        assertEquals(RearmStep.Cancel("text_event_during_proof"), wait.source(isTarget = true))
        assertEquals("an ended wait re-arms nothing", RearmStep.Wait, wait.source(isTarget = false))
    }

    @Test fun aHeldEventWhoseSourceCannotBeIdentifiedEndsTheWait() {
        val (wait, proof) = heldThroughProof(1_150L)
        assertEquals(RearmStep.ResolveHeld, wait.answered(proof.token, read(), 12L, true, 1_200L))
        assertEquals(RearmStep.Cancel("text_event_source_unavailable"), wait.source(isTarget = null))
    }

    @Test fun tooManyHeldEventsEndTheWaitAndAFailedProofIgnoresThem() {
        val (wait, _) = heldThroughProof(*LongArray(EditWatchRearm.MAX_HELD_TEXT_EVENTS) { 1_150L + it })
        assertEquals(RearmStep.Cancel("text_events_overflow_during_proof"), wait.text(ev(1_190L, window, pkg)))
        val (failed, proof) = heldThroughProof(1_150L)
        assertEquals(RearmStep.Cancel("text_changed"), failed.answered(proof.token, read(text = "I met Koltyn today. "), 12L, true, 1_200L))
        // The session moving while the held events resolve ends the wait like a move during the read.
        val (moving, proof2) = heldThroughProof(1_150L)
        assertEquals(RearmStep.ResolveHeld, moving.answered(proof2.token, read(), 12L, true, 1_200L))
        assertEquals(RearmStep.Cancel("input_finished_during_proof"), moving.onFinish())
    }

    // ---- Codex round 5: one owner of the held events, kept across re-proofs ---------------------------------

    @Test fun aReProofKeepsTheHeldSiblingAndTheFieldsOwnEventArrivingDuringItStillEndsTheWait() {
        val wait = waiting()
        val first = launched(wait)
        val sibling = ev(1_150L, window, pkg)
        assertEquals(RearmStep.Hold, wait.text(sibling))
        assertEquals(RearmStep.Wait, wait.onFocusSignal(FocusSignal.AMBIGUOUS, AFTER))
        val again = answer(wait, first) as RearmStep.Prove
        assertEquals("nothing resolves during the re-proof", null, wait.takeHeld())
        val own = ev(1_250L, window, pkg)
        assertEquals(RearmStep.Hold, wait.text(own))
        wait.proofLaunched(again.token)
        assertEquals(RearmStep.ResolveHeld, answer(wait, again, now = 1_300L))
        // Both are resolved, in order: the sibling alone cannot release the re-arm.
        assertTrue(wait.takeHeld() === sibling)
        assertEquals(null, wait.takeHeld())
        assertEquals(RearmStep.Wait, wait.onSourceAnswered(isTarget = false))
        assertEquals(RearmStep.Wait, wait.activate(12L, true, 1_310L))
        assertTrue(wait.takeHeld() === own)
        assertEquals(RearmStep.Cancel("text_event_during_proof"), wait.onSourceAnswered(isTarget = true))
    }

    @Test fun heldEventsStraddlingTwoReProofsAreAllResolvedBeforeActivation() {
        val wait = waiting()
        var proof = launched(wait)
        val events = listOf(ev(1_150L, window, pkg), ev(1_250L, window, pkg), ev(1_350L, window, pkg))
        assertEquals(RearmStep.Hold, wait.text(events[0]))
        repeat(2) { round ->
            wait.onFocusSignal(FocusSignal.AMBIGUOUS, AFTER)
            proof = answer(wait, proof, now = 1_200L + round * 100) as RearmStep.Prove
            assertEquals(RearmStep.Hold, wait.text(events[round + 1]))
            wait.proofLaunched(proof.token)
        }
        assertEquals(RearmStep.ResolveHeld, answer(wait, proof, now = 1_400L))
        events.forEachIndexed { i, event ->
            assertTrue("held event $i is resolved in order", wait.takeHeld() === event)
            val step = wait.onSourceAnswered(isTarget = false)
            assertEquals(if (i < events.lastIndex) RearmStep.Wait else RearmStep.Activate, step)
        }
        val rearm = armed(wait, wait.activate(12L, true, 1_450L), 12L)
        assertEquals(FINAL, rearm.cutoff)
        // The same straddle with the field's own edit last ends the wait.
        val own = waiting()
        var p = launched(own)
        assertEquals(RearmStep.Hold, own.text(ev(1_150L, window, pkg)))
        repeat(2) { round ->
            own.onFocusSignal(FocusSignal.AMBIGUOUS, AFTER)
            p = answer(own, p, now = 1_200L + round * 100) as RearmStep.Prove
            assertEquals(RearmStep.Hold, own.text(ev(1_250L + round * 100, window, pkg)))
            own.proofLaunched(p.token)
        }
        assertEquals(RearmStep.ResolveHeld, answer(own, p, now = 1_400L))
        assertEquals(RearmStep.Wait, own.source(isTarget = false))
        assertEquals(RearmStep.Wait, own.source(isTarget = false))
        assertEquals(RearmStep.Cancel("text_event_during_proof"), own.source(isTarget = true))
    }

    @Test fun heldEventsAreUnreadCopiesResolvedOneAtATimeUnderTheSourceSlot() {
        val watch = sources.getValue("DictionaryEditWatch.kt")
        val handler = slice(watch, "fun onTextChanged(", "\n    }\n")
        assertTrue(handler.contains("else if (next == RearmStep.Hold) resolveNextHeld(waiting)"))
        val resolve = slice(watch, "private fun resolveNextHeld(", "\n    }\n")
        assertTrue(resolve.contains("if (awaiting !== waiting || waiting.sourceCheck) return"))
        assertTrue(resolve.contains("val next = waiting.rearm.takeHeld() ?: return"))
        assertTrue(resolve.contains("checkSource(waiting, next)"))
        assertTrue(slice(watch, "private fun sourceChecked(", "\n    }\n").contains("resolveNextHeld(waiting)"))
        assertTrue(slice(watch, "private fun step(", "\n    }\n")
            .contains("RearmStep.ResolveHeld -> resolveNextHeld(waiting)"))
        // The proof frees the slot before its answer is posted, so the first held check can take it.
        val prove = slice(watch, "private fun prove(", "\n    }\n")
        assertTrue(prove.indexOf("release()\n") in 0 until prove.indexOf("main.post { proofAnswered(waiting, token, read) }"))
    }

    // ---- Codex round 6, finding 1: a settle hold before activation, since every window list is cached ----------

    private fun passed(): EditWatchRearm<TextEventMeta> {
        val wait = waiting()
        assertEquals(RearmStep.Settle, answer(wait, launched(wait)))
        assertEquals("settling", wait.state)
        return wait
    }

    @Test fun aWindowEventDuringTheSettleHoldReProvesAndAQuietHoldReArms() {
        // The cached read said focused, but the pane lost focus: its event lands in the hold and a fresh proof decides.
        val moved = passed()
        assertEquals(RearmStep.Wait, moved.onFocusSignal(FocusSignal.AMBIGUOUS, AFTER))
        val again = moved.settled(12L, true, SETTLED) as RearmStep.Prove
        moved.proofLaunched(again.token)
        assertEquals(RearmStep.Cancel("window_not_focused"),
            moved.answered(again.token, read(windowFocused = false), 12L, true, 1_600L))
        // The reverse: the cached read lagged a regain; the fresh proof passes and a quiet hold re-arms.
        val regained = passed()
        regained.onFocusSignal(FocusSignal.AMBIGUOUS, AFTER)
        val fresh = regained.settled(12L, true, SETTLED) as RearmStep.Prove
        regained.proofLaunched(fresh.token)
        assertTrue(armed(regained, answer(regained, fresh, now = 1_600L), 12L).deadline == 21_000L)
    }

    @Test fun aConfirmedDepartureDuringTheSettleHoldEndsTheWait() {
        assertEquals(RearmStep.Cancel("focus_moved_during_proof"), passed().onFocusSignal(FocusSignal.DEPARTURE, AFTER))
        assertEquals(RearmStep.Cancel("focus_moved_to_other_editor"), passed().onEditorFocused(isTarget = false, eventTime = AFTER))
        assertEquals(RearmStep.Cancel("input_finished_during_proof"), passed().onFinish())
        assertEquals(RearmStep.Cancel("second_input_session"), passed().onStart(13L, pkg, false, 1_300L))
    }

    @Test fun theSettleHoldEndsWithTheGateJudgedAgainAndItsTextEventsResolved() {
        assertEquals(RearmStep.Cancel("owners_not_current"), passed().settled(12L, false, SETTLED))
        assertEquals(RearmStep.Cancel("input_generation_changed"), passed().settled(13L, true, SETTLED))
        assertEquals(RearmStep.Cancel("deadline_passed"), passed().settled(12L, true, 21_000L))
        // A text event during the hold is held, resolved, and the gate runs again, then the final proof (no second hold).
        val wait = passed()
        val sibling = ev(1_250L, window, pkg)
        assertEquals(RearmStep.Hold, wait.text(sibling))
        assertEquals(RearmStep.ResolveHeld, wait.settled(12L, true, SETTLED))
        assertTrue(wait.takeHeld() === sibling)
        assertEquals(RearmStep.Activate, wait.onSourceAnswered(isTarget = false))
        val final = wait.activate(12L, true, SETTLED + 200) as RearmStep.Prove
        wait.proofLaunched(final.token)
        assertEquals(SETTLED + 250, (wait.answered(final.token, read(), 12L, true, SETTLED + 250) as RearmStep.Rearm).cutoff)
        val watch = sources.getValue("DictionaryEditWatch.kt")
        val step = slice(watch, "private fun step(", "\n    }\n")
        assertTrue(step.contains("main.postDelayed(settle, EditWatchRearm.SETTLE_MS)"))
        assertTrue(slice(watch, "fun cancel(", "\n    }\n").contains("waiting.settle?.let(main::removeCallbacks)"))
        val settled = slice(watch, "private fun settled(", "\n    }\n")
        assertTrue(settled.contains("waiting.rearm.settled(learnableGeneration(waiting.rearm.packageName), ownersCurrent(waiting),"))
    }

    // ---- Codex round 6, finding 2: focus events queued before the watch began -----------------------------

    @Test fun aFocusEventFromBeforeTheWatchIsIgnoredAndOneAfterItCounts() {
        // The insertion runner's own refocus before the paste, delivered after the wait began.
        assertEquals(RearmStep.Wait, waiting().onEditorFocused(isTarget = false, eventTime = 999L))
        assertEquals(RearmStep.Cancel("focus_moved_to_other_editor"), waiting().onEditorFocused(isTarget = false, eventTime = 1_000L))
        val early = waiting()
        val proof = launched(early)
        assertEquals(RearmStep.Wait, early.onFocusSignal(FocusSignal.DEPARTURE, 999L))
        assertEquals(RearmStep.Wait, early.onFocusSignal(FocusSignal.AMBIGUOUS, 999L))
        assertEquals("neither ended nor staled the proof", RearmStep.Settle, answer(early, proof))
        val late = waiting()
        launched(late)
        assertEquals(RearmStep.Cancel("focus_moved_during_proof"), late.onFocusSignal(FocusSignal.DEPARTURE, 1_000L))
    }

    // ---- Codex round 6, finding 3: revocation during the probe's blocking calls --------------------------

    @Test fun consentRevokedDuringABlockedRefreshReadsNoText() {
        var consent = true
        var texts = 0
        var windowReads = 0
        var builds = 0
        fun probe(revokeIn: String): RearmFocusRead? = authorizedRearmRead(
            authorized = { consent },
            refresh = { if (revokeIn == "refresh") consent = false; true },
            windowFocused = { windowReads++; if (revokeIn == "window") consent = false; true },
            text = { texts++; "I met Colton today. " },
        ) { focused, text ->
            builds++
            RearmFocusRead.of(window, pkg, window, pkg, focused, true, true, true, false, true,
                hint = { if (revokeIn == "hint") consent = false; false }, text = text)
        }
        // Revoked during the blocked refresh: no further blocking call, no read built, no text.
        consent = true
        assertNull(probe("refresh"))
        assertEquals(0, windowReads)
        assertEquals(0, builds)
        assertEquals(0, texts)
        // Revoked during the window lookup: no read built, no text.
        consent = true
        assertNull(probe("window"))
        assertEquals(0, builds)
        assertEquals(0, texts)
        // Revoked just before the text is touched: the text is never read, so nothing can be proved.
        consent = true
        assertNull(probe("hint")?.text)
        assertEquals(0, texts)
        consent = true
        texts = 0
        assertEquals("I met Colton today. ", probe("none")?.text)
        assertEquals(1, texts)
        val watch = sources.getValue("DictionaryEditWatch.kt")
        val prove = slice(watch, "private fun prove(", "\n    }\n")
        assertTrue(prove.contains("val authorized = { rearmReadAuthorized(awaiting === waiting, DictionaryConsent.allowed, SystemClock.uptimeMillis(), deadline) }"))
        assertTrue(prove.contains("val deadline = waiting.rearm.deadline"))
        assertTrue(prove.contains("focusProbe(waiting.target.node, waiting.target.identity, authorized)"))
        assertTrue(slice(sources.getValue("EditorTargetTracker.kt"), "fun rearmFocusProbe(", "\n    }\n").contains("authorized = authorized,"))
    }

    // ---- Codex round 7, finding 2: the opt-out is sticky from the pin through the write -------------------

    /** The plan for a PASTE written with [pin] and the session state at the write, then judged on the restart's flags. */
    private fun pasteLearns(pin: InputOptOutMark?, optOutStartsAtWrite: Long, liveOptedOutAtWrite: Boolean, restartOptedOut: Boolean): Boolean {
        val mark = InputWriteMark(generation = 11L, starts = 3L, optedOut = stickyOptOut(pin, optOutStartsAtWrite, liveOptedOutAtWrite), atUptime = 900L)
        val plan = armPlan(commitSessionLive = null, mark = mark, since = InputSinceWrite.NoStart) as? ArmPlan.Await ?: return false
        val wait = EditWatchRearm<TextEventMeta>(plan.entry, dictated, window, pkg, plan.sinceGeneration, 1_000L, 21_000L, 1_000L)
        val proof = wait.onStart(12L, pkg, restartOptedOut, 1_100L) as? RearmStep.Prove ?: return false
        return wait.answered(proof.token, read(), 12L, true, 1_200L) == RearmStep.Settle
    }

    @Test fun anOptOutSeenFromThePinThroughTheWriteRefusesWhateverTheRestartSays() {
        // Opted-out session live at the pin, then finished; the paste lands with no session; the field restarts unflagged.
        assertTrue(!pasteLearns(InputOptOutMark(pkg, 0L, optedOutAtPin = true), 0L, liveOptedOutAtWrite = false, restartOptedOut = false))
        // An opted-out session started and finished between the pin and the write.
        assertTrue(!pasteLearns(InputOptOutMark(pkg, 2L, optedOutAtPin = false), 3L, liveOptedOutAtWrite = false, restartOptedOut = false))
        // DuckDuckGo: no session seen before the write; the unflagged restart decides, and learns.
        assertTrue(pasteLearns(InputOptOutMark(pkg, 0L, optedOutAtPin = false), 0L, liveOptedOutAtWrite = false, restartOptedOut = false))
        // The same with a flagged restart learns nothing.
        assertTrue(!pasteLearns(InputOptOutMark(pkg, 0L, optedOutAtPin = false), 0L, liveOptedOutAtWrite = false, restartOptedOut = true))
        // A live unflagged session at the write learns; a live flagged one does not.
        assertEquals(ArmPlan.WatchNow, armPlan(true, InputWriteMark(11L, 3L, stickyOptOut(InputOptOutMark(pkg, 0L, false), 0L, false), 900L), InputSinceWrite.NoStart))
        assertTrue(armPlan(true, InputWriteMark(11L, 3L, stickyOptOut(InputOptOutMark(pkg, 0L, false), 0L, true), 900L), InputSinceWrite.NoStart) is ArmPlan.Refuse)
        // The record is taken at the pin, counted at every flagged start, and read at the write.
        val session = sources.getValue("EditorInputSession.kt")
        assertTrue(session.contains("if (start.optedOut) attribute.packageName?.let { optOutStarts[it] = (optOutStarts[it] ?: 0L) + 1 }"))
        assertTrue(sources.getValue("EditorTargetTracker.kt").contains("optOutMark = (service.inputMethod as? EditorInputSession)\n                ?.optOutMark(target.packageName, SystemClock.uptimeMillis(), PARKED_EVIDENCE_MS),"))
    }

    // ---- Codex round 7, finding 3: the watch deadline guards the probe's text read ---------------------------

    @Test fun aProbeWhoseRefreshReturnsAfterTheDeadlineReadsNoText() {
        var now = 20_900L
        var texts = 0
        val authorized = { rearmReadAuthorized(current = true, consent = true, now = now, deadline = 21_000L) }
        val read = authorizedRearmRead(
            authorized = authorized,
            refresh = { now = 21_000L; true },
            windowFocused = { true },
            text = { texts++; "I met Colton today. " },
        ) { focused, text -> RearmFocusRead.of(window, pkg, window, pkg, focused, true, true, true, false, true, hint = { false }, text = text) }
        assertNull(read)
        assertEquals(0, texts)
        assertTrue(rearmReadAuthorized(true, true, 20_999L, 21_000L))
        assertTrue(!rearmReadAuthorized(false, true, 0L, 21_000L))
        assertTrue(!rearmReadAuthorized(true, false, 0L, 21_000L))
    }

    // ---- Codex round 8, finding 1: a quiet settle hold is not proof; a final proof decides ----------------------

    @Test fun aWindowFocusLossDuringTheHoldDeliveredOnlyAsABoundsOrStateChangeDoesNotReArm() {
        // The batch replaced the focus change with a bounds change: still a window change, so the hold re-proves.
        assertEquals(FocusSignal.AMBIGUOUS, focusSignal(focusMove(const("TYPE_WINDOWS_CHANGED"), false, false), onTarget = false))
        val bounds = passed()
        assertEquals(RearmStep.Wait, bounds.onFocusSignal(FocusSignal.AMBIGUOUS, AFTER))
        val again = bounds.settled(12L, true, SETTLED) as RearmStep.Prove
        bounds.proofLaunched(again.token)
        assertEquals(RearmStep.Cancel("window_not_focused"), bounds.answered(again.token, read(windowFocused = false), 12L, true, 1_600L))
        // Another app's window state change counts too; our own app's does not, unless one of its fields is a target.
        assertEquals(FocusMove.WINDOW, focusMove(const("TYPE_WINDOW_STATE_CHANGED"), false, ownWindowState = false))
        assertEquals(FocusMove.NONE, focusMove(const("TYPE_WINDOW_STATE_CHANGED"), false, ownWindowState = true))
        assertTrue(!isOwnWindowState("com.envi.wispr", pkg))
        assertTrue(!isOwnWindowState("com.envi.wispr", null))
        assertTrue(!isOwnWindowState("com.envi.wispr", ""))
        assertTrue(isOwnWindowState("com.envi.wispr", "com.envi.wispr"))
        OwnFieldAdmission.admit("envious_practice_field")
        try { assertTrue(!isOwnWindowState("com.envi.wispr", "com.envi.wispr")) } finally { OwnFieldAdmission.withdraw("envious_practice_field") }
        // No event delivered at all: the quiet hold launches a final proof, which reads the window unfocused.
        val silent = passed()
        val final = silent.settled(12L, true, SETTLED) as RearmStep.Prove
        silent.proofLaunched(final.token)
        assertEquals(RearmStep.Cancel("window_not_focused"), silent.answered(final.token, read(windowFocused = false), 12L, true, FINAL))
    }

    @Test fun aQuietHoldAndAPassingFinalProofReArmAndAFailingOneCancels() {
        val quiet = passed()
        val final = quiet.settled(12L, true, SETTLED) as RearmStep.Prove
        assertEquals("a quiet hold alone never re-arms", "proving", quiet.state)
        quiet.proofLaunched(final.token)
        val rearm = quiet.answered(final.token, read(), 12L, true, FINAL) as RearmStep.Rearm
        assertEquals(FINAL, rearm.cutoff)
        assertEquals("Colton" to "Koltyn", lesson(rearm, "I met Koltyn today. "))
        // The final proof fails: the wait ends.
        val failing = passed()
        val f = failing.settled(12L, true, SETTLED) as RearmStep.Prove
        failing.proofLaunched(f.token)
        assertEquals(RearmStep.Cancel("text_changed"), failing.answered(f.token, read(text = "I met Koltyn today. "), 12L, true, FINAL))
        // Its gate is judged again on the final answer.
        val moved = passed()
        val m = moved.settled(12L, true, SETTLED) as RearmStep.Prove
        moved.proofLaunched(m.token)
        assertEquals(RearmStep.Cancel("input_generation_changed"), moved.answered(m.token, read(), 13L, true, FINAL))
        // A window change while the final read runs: it re-proves (and never re-arms on that answer); a departure ends it.
        val stale = passed()
        val s = stale.settled(12L, true, SETTLED) as RearmStep.Prove
        stale.proofLaunched(s.token)
        stale.onFocusSignal(FocusSignal.AMBIGUOUS, FINAL)
        assertTrue(stale.answered(s.token, read(), 12L, true, FINAL) is RearmStep.Prove)
        val left = passed()
        val l = left.settled(12L, true, SETTLED) as RearmStep.Prove
        left.proofLaunched(l.token)
        assertEquals(RearmStep.Cancel("focus_moved_during_proof"), left.onFocusSignal(FocusSignal.DEPARTURE, FINAL))
    }

    // ---- Codex round 8, finding 2: an editor reusing the dictated one's node id --------------------------------

    @Test fun anEditorIdentityAdmitsOnlyWhatTheOriginalCarries() {
        val original = EditorIdentity("compose:42", "android.widget.EditText", "com.linkedin.android:id/body")
        assertTrue(original.admits(EditorIdentity("compose:42", "android.widget.EditText", "com.linkedin.android:id/body")))
        assertTrue(!original.admits(EditorIdentity("compose:43", "android.widget.EditText", "com.linkedin.android:id/body")))
        assertTrue(!original.admits(EditorIdentity(null, "android.widget.EditText", "com.linkedin.android:id/body")))
        assertTrue(!original.admits(EditorIdentity("compose:42", "android.widget.TextView", "com.linkedin.android:id/body")))
        assertTrue(!original.admits(EditorIdentity("compose:42", "android.widget.EditText", null)))
        // A part the original lacks says nothing.
        assertTrue(EditorIdentity(null, null, null).admits(EditorIdentity("x", "y", "z")))
    }

    @Test fun aRefreshedNodeWithAnotherUniqueIdReadsNoTextAndNeverReArms() {
        val original = EditorIdentity("compose:42", "android.widget.EditText", null)
        fun proof(now: EditorIdentity): RearmStep {
            val wait = waiting()
            val p = launched(wait)
            val read = authorizedRearmRead({ true }, { true }, { true }, { textReads++; "I met Colton today. " }) { focused, text ->
                RearmFocusRead.of(window, pkg, window, pkg, focused, true, true, true, false, original.admits(now), hint = { false }, text = text)
            }
            return wait.answered(p.token, read, 12L, true, 1_200L)
        }
        textReads = 0
        assertEquals(RearmStep.Cancel("field_identity_changed"), proof(EditorIdentity("compose:7", "android.widget.EditText", null)))
        assertEquals(RearmStep.Cancel("field_identity_changed"), proof(EditorIdentity(null, "android.widget.EditText", null)))
        assertEquals(0, textReads)
        assertEquals(RearmStep.Settle, proof(EditorIdentity("compose:42", "android.widget.EditText", null)))
        assertEquals(1, textReads)
        // Wiring: the original identity is taken from the target copy before any refresh, compared on the refreshed node,
        // and every edit source is held to it.
        val tracker = sources.getValue("EditorTargetTracker.kt")
        val probe = slice(tracker, "fun rearmFocusProbe(", "\n    }\n")
        assertTrue(probe.contains("fun rearmFocusProbe(target: AccessibilityNodeInfo, original: EditorIdentity, authorized: () -> Boolean)"))
        assertTrue(probe.contains("sameEditor = original.admits(saved.editorIdentity()),"))
        assertTrue(tracker.contains("EditorIdentity(runCatching { uniqueId }.getOrNull(), className?.toString(), viewIdResourceName)"))
        val observed = slice(tracker, "fun pinnedObservationTarget(", "\n    }\n")
        assertTrue(observed.contains("{ source, _ -> identity.admits(source.editorIdentity()) && source.isFocused }"))
        assertTrue(observed.contains("source == evidenceBody && identity.admits(source.editorIdentity()) ||"))
        assertTrue(observed.contains("source == evidenceHost && hostIdentity.admits(source.editorIdentity())"))
        val watch = sources.getValue("DictionaryEditWatch.kt")
        assertTrue(watch.contains("it == waiting.target.node && identity.admits(it.editorIdentity())"))
        assertTrue(watch.contains("val identity = waiting.target.identity"))
    }

    // ---- Codex round 9: every piece of evidence is captured at the pin (or write) and tracked through the wait ---
    // One row per entry of the evidence table in the round 9 commit.

    @Test fun e1TheEditorIdentityIsTakenAtThePinAndHeldAtVerificationInTheWaitAndForEverySource() {
        // Pure: the pin's identity refuses a node whose logical id changed or vanished by verification.
        val pinned = EditorIdentity("compose:42", "android.widget.EditText", "com.linkedin.android:id/body")
        assertTrue(!pinned.admits(EditorIdentity("compose:9", "android.widget.EditText", "com.linkedin.android:id/body")))
        assertTrue(!pinned.admits(EditorIdentity(null, "android.widget.EditText", "com.linkedin.android:id/body")))
        assertTrue(pinned.admits(EditorIdentity("compose:42", "android.widget.EditText", "com.linkedin.android:id/body")))
        val tracker = sources.getValue("EditorTargetTracker.kt")
        // Captured at the pin, off the pinned snapshot, immutable on the token.
        val pin = slice(tracker, "pinnedTarget = TargetToken(", "\n        )\n")
        assertTrue(pin.contains("identity = target.node.editorIdentity(),"))
        assertTrue(tracker.contains("        val identity: EditorIdentity,\n"))
        // Verification: the pinned node as last refreshed is held to it, before any target copy is made.
        assertTrue(tracker.contains("fun pinnedIdentityHolds(): Boolean = pinnedTarget?.let { it.identity.admits(it.node.editorIdentity()) } == true"))
        val observed = slice(tracker, "fun pinnedObservationTarget(", "\n    }\n")
        assertTrue(observed.contains("!token.identity.admits(node.editorIdentity())) return null"))
        assertTrue(observed.contains("val identity = token.identity"))
        val arm = slice(sources.getValue("PasteAccessibilityService.kt"), "private fun armDictionaryWatch(", "\n    }\n")
        assertTrue(arm.indexOf("if (!tracker.pinnedIdentityHolds()) return skip(\"field_identity_changed_before_verify\")") in 0 until
            arm.indexOf("tracker.pinnedObservationTarget()"))
        // The wait's proof is handed the pin's identity, never one read later.
        assertTrue(!slice(tracker, "fun rearmFocusProbe(", "\n    }\n").contains("target.editorIdentity()"))
    }

    /** A wait whose write was at 900, verified (and begun) at 1_000. */
    private fun waitingFromWrite() = EditWatchRearm<TextEventMeta>(RearmEntry.PASTE_VERIFIED, dictated, window, pkg, sinceGeneration = 11L,
        evidenceSince = 1_000L, deadline = 21_000L, focusSince = 900L)

    @Test fun e2AFocusDepartureAfterTheWriteRefusesTheWaitInEitherCallbackOrder() {
        // Order 1, delivered before verification: the take's record vetoes the wait.
        assertEquals("focus_moved", record().apply { departed(950L, "focus_moved") }.veto())
        assertEquals("focus_moved", record().apply { departed(900L, "focus_moved") }.veto())
        // A departure before the write (the runner's own refocus) says nothing.
        assertNull(record().apply { departed(899L, "focus_moved") }.veto())
        // Order 2, the same event delivered only after the wait began: the wait ends on it, before any start.
        val late = waitingFromWrite()
        assertEquals(RearmStep.Cancel("focus_moved_before_verify"), late.onFocusSignal(FocusSignal.DEPARTURE, 950L))
        assertEquals(RearmStep.Wait, late.onStart(12L, pkg, false, 1_100L))
        assertEquals(RearmStep.Cancel("focus_moved_to_other_editor"), waitingFromWrite().onEditorFocused(isTarget = false, eventTime = 950L))
        // Before the write, or ambiguous: nothing.
        val quiet = waitingFromWrite()
        assertEquals(RearmStep.Wait, quiet.onFocusSignal(FocusSignal.DEPARTURE, 899L))
        assertEquals(RearmStep.Wait, quiet.onFocusSignal(FocusSignal.AMBIGUOUS, 950L))
        assertEquals(RearmStep.Wait, quiet.onEditorFocused(isTarget = false, eventTime = 899L))
        assertTrue(quiet.onStart(12L, pkg, false, 1_100L) is RearmStep.Prove)
        // A watch whose record holds a break never waits.
        assertTrue(!isPristineForWait(false, false, false, false, true, false, false, true, departed = true))
        // Wiring: the service records every focus move on the open records before the watch hears it, the write mark
        // carries the write's time, every route is refused on the record, and the wait counts focus from the write.
        val service = sources.getValue("PasteAccessibilityService.kt")
        assertTrue(service.indexOf("tracker.recordContinuityFocus(focusMove, event.eventTime)") in
            service.indexOf("val focusMove = focusMove(") until service.indexOf("if (focusMove != FocusMove.NONE) dictionaryWatch?.focusChanged("))
        val arm = slice(service, "private fun armDictionaryWatch(", "\n    }\n")
        assertTrue(arm.indexOf("continuity.veto()?.let { return skip(it) }") in 0 until arm.indexOf("armPlan("))
        val session = sources.getValue("EditorInputSession.kt")
        assertTrue(slice(session, "fun writeMark(pin: InputOptOutMark?)", "\n    )\n").contains("atUptime = SystemClock.uptimeMillis(),"))
        val tracker = sources.getValue("EditorTargetTracker.kt")
        val focus = slice(tracker, "fun recordContinuityFocus(", "\n    }\n")
        assertTrue(focus.contains("FocusSignal.DEPARTURE -> record.departed(eventTime, \"focus_moved\")"))
        assertTrue(focus.contains("FocusSignal.AMBIGUOUS -> record.windowChanged(eventTime)"))
        val watch = sources.getValue("DictionaryEditWatch.kt")
        assertTrue(slice(watch, "fun awaitInput(", "\n    }\n").contains("focusSince = continuity.writeAt)"))
        assertTrue(watch.contains("since, current.armedAt, current.deadline, focusSince = current.continuity.writeAt)"))
    }

    @Test fun e3AnOptOutSessionThatEndedJustBeforeThePinStillBindsTheTake() {
        fun atPin(liveFlagged: Boolean = false, endedAt: Long? = null, lastEndedFlagged: Boolean = false, sessionLive: Boolean = false) =
            optedOutAtPin(liveFlagged, endedAt, lastEndedFlagged, sessionLive, pinAt = 5_000L, evidenceMs = 250L)
        assertTrue(atPin(liveFlagged = true))
        // A flagged session for the package ended within the window, even with another session live since.
        assertTrue(atPin(endedAt = 4_750L, sessionLive = true))
        // Continuity uncertain: a flagged session for it was the last to end, and none started since.
        assertTrue(atPin(endedAt = 1_000L, lastEndedFlagged = true, sessionLive = false))
        // Learnable: long ago and a session started since; or nothing flagged at all.
        assertTrue(!atPin(endedAt = 4_749L, lastEndedFlagged = true, sessionLive = true))
        assertTrue(!atPin(endedAt = 1_000L, lastEndedFlagged = false, sessionLive = false))
        assertTrue(!atPin())
        // An end after the pin is not evidence about the pin (it is counted by the start record instead).
        assertTrue(!atPin(endedAt = 5_001L, sessionLive = true))
        // The pin's record binds the take through the write, whatever the restart says.
        assertTrue(!pasteLearns(InputOptOutMark(pkg, 0L, optedOutAtPin = true), 0L, liveOptedOutAtWrite = false, restartOptedOut = false))
        assertTrue(pasteLearns(InputOptOutMark(pkg, 0L, optedOutAtPin = false), 0L, liveOptedOutAtWrite = false, restartOptedOut = false))
        // Wiring: every end records the flag; the pin judges it on the pin's own clock and the tracker's evidence window.
        val session = sources.getValue("EditorInputSession.kt")
        val end = slice(session, "private fun endLive()", "\n    }\n")
        assertTrue(end.contains("endedFlagged = liveFlagged"))
        assertTrue(end.contains("if (liveFlagged) optOutEndedAt[it] = endedAtUptimeMs"))
        assertTrue(session.indexOf("liveFlagged = attribute.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0") >
            session.indexOf("        endLive()\n        livePackage = attribute.packageName"))
        assertTrue(session.contains("lastEndedFlagged = endedPackage == packageName && endedFlagged,"))
        assertTrue(sources.getValue("EditorTargetTracker.kt").contains("?.optOutMark(target.packageName, SystemClock.uptimeMillis(), PARKED_EVIDENCE_MS),"))
    }

    @Test fun e4AFieldProtectedAtThePinNeverFeedsLearning() {
        val tracker = sources.getValue("EditorTargetTracker.kt")
        assertTrue(slice(tracker, "pinnedTarget = TargetToken(", "\n        )\n").contains("protectedAtPin = target.node.isLearningProtected(),"))
        assertTrue(slice(tracker, "fun pinnedObservationTarget(", "\n    }\n")
            .contains("if (token.protectedAtPin || node.isLearningProtected() || !token.identity.admits(node.editorIdentity())) return null"))
        // Later: the proof read and every source check refuse a protected field (rows above).
        assertEquals("protected_field", refusal(read(protected = true)))
    }

    @Test fun e5TheSessionIsMarkedAtTheWriteAndEveryStartFromThereIsCounted() {
        // Starts between the write and verification: one is judged as if after; two refuse.
        val mark = InputWriteMark(generation = 11L, starts = 3L, optedOut = false, atUptime = 900L)
        assertEquals(InputSinceWrite.NoStart, inputSinceWrite(mark, 3L, null))
        assertTrue(inputSinceWrite(mark, 4L, RearmStart(12L, pkg, false)) is InputSinceWrite.OneStart)
        assertEquals(InputSinceWrite.SeveralStarts, inputSinceWrite(mark, 5L, RearmStart(13L, pkg, false)))
        // A flagged start in that gap refuses, as one after verification would.
        val flagged = waitingFromWrite()
        assertEquals(RearmStep.Cancel("input_opted_out_of_learning"), flagged.onStart(12L, pkg, optedOut = true, now = 1_100L))
    }

    @Test fun e6TheTargetWindowIsPinnedAndItsRemovalAfterTheWriteRefusesInEitherOrder() {
        assertEquals("target_window_removed", record().apply { departed(950L, "target_window_removed") }.veto())
        assertNull(record().apply { departed(899L, "target_window_removed") }.veto())
        assertEquals(RearmStep.Cancel("target_window_removed"), waitingFromWrite().onWindowRemoved(window))
        assertEquals(RearmStep.Wait, waitingFromWrite().onWindowRemoved(8))
        val service = sources.getValue("PasteAccessibilityService.kt")
        assertTrue(service.indexOf("tracker.recordWindowRemoved(event.windowId, event.eventTime)") in 0 until service.indexOf("dictionaryWatch?.windowRemoved(event.windowId)"))
        assertTrue(slice(sources.getValue("EditorTargetTracker.kt"), "fun recordWindowRemoved(", "\n    }\n")
            .contains("if (record.windowId == windowId) record.departed(eventTime, \"target_window_removed\")"))
    }

    // ---- Codex round 10, finding 1: a post-activation guard on the re-armed watch --------------------------------

    @Test fun aWindowChangeStampedDuringTheFinalReadCancelsTheReArmedWatchWhicheverSideOfActivationItLands() {
        // Delivered BEFORE the final answer: the read is stale, so it re-proves and never re-arms on that answer.
        val early = passed()
        val f = early.settled(12L, true, SETTLED) as RearmStep.Prove
        early.proofLaunched(f.token)
        early.onFocusSignal(FocusSignal.AMBIGUOUS, SETTLED + 10)
        assertTrue(early.answered(f.token, read(), 12L, true, FINAL) is RearmStep.Prove)
        // Delivered AFTER activation: the re-arm carries its guard, from the final read's launch through SETTLE_MS on.
        val wait = passed()
        val rearm = armed(wait, RearmStep.Settle, 12L)
        assertEquals("the guard begins at the accepted start", 1_100L, rearm.guardFrom)
        assertEquals(FINAL + EditWatchRearm.SETTLE_MS, rearm.guardUntil)
        // Stamped during the final read, delivered late: vetoes. So does any window change or departure in the guard.
        fun guarded(block: ContinuityRecord.() -> Unit) = record().apply { armGuard(rearm.guardFrom, rearm.guardUntil); block() }.veto()
        assertEquals("window_changed_in_rearm_guard", guarded { windowChanged(SETTLED + 10) })
        assertEquals("window_changed_in_rearm_guard", guarded { windowChanged(SETTLED) })
        assertEquals("focus_moved", guarded { confirmIfUnbroken(FINAL); departed(FINAL + 100, "focus_moved") })
        assertEquals("window_changed_in_rearm_guard", guarded { windowChanged(FINAL + EditWatchRearm.SETTLE_MS - 1) })
        // After the guard, or before the accepted start: an ambiguous signal says nothing (edits stay source-checked).
        assertNull(guarded { windowChanged(FINAL + EditWatchRearm.SETTLE_MS) })
        assertNull(guarded { windowChanged(1_099L) })
        // Wiring: activation consults the record, then arms the guard on it, and the re-armed watch carries the record.
        val watch = sources.getValue("DictionaryEditWatch.kt")
        val rearmFn = slice(watch, "private fun rearm(", "\n    }\n")
        assertTrue(rearmFn.indexOf("waiting.continuity.veto()?.let { cancel(it); return }") in 0 until
            rearmFn.indexOf("waiting.continuity.armGuard(proved.guardFrom, proved.guardUntil)"))
        assertTrue(rearmFn.indexOf("waiting.continuity.armGuard(proved.guardFrom, proved.guardUntil)") in 0 until rearmFn.indexOf("watch = observation"))
        assertTrue(rearmFn.contains("waiting.continuity, rearmed = true)"))
        val changed = slice(watch, "fun focusChanged(", "\n    }\n")
        assertTrue(changed.contains("if (focusSignal(move, onTarget) != FocusSignal.NONE) current.continuity.veto()?.let { invalidate(it) }"))
    }

    // ---- Codex round 10, finding 2: a departure before any start ends the wait ----------------------------------

    @Test fun pasteThenFocusToAButtonThenBackThenAStartNeverReArms() {
        // A view focus on a button (not an editor the tracker remembers) is a departure.
        assertEquals(FocusSignal.DEPARTURE, focusSignal(focusMove(const("TYPE_VIEW_FOCUSED"), remembered = false, ownWindowState = false), onTarget = false))
        val wait = waitingFromWrite()
        assertEquals(RearmStep.Cancel("focus_moved_while_awaiting_input"), wait.onFocusSignal(FocusSignal.DEPARTURE, 1_050L))
        // Back to the field, then its session starts: the ended wait answers nothing.
        assertEquals(RearmStep.Wait, wait.onFocusSignal(FocusSignal.NONE, 1_060L))
        assertEquals(RearmStep.Wait, wait.onStart(12L, pkg, false, 1_100L))
        // A focus move from before the write (the runner's own refocus) is still ignored.
        val early = waitingFromWrite()
        assertEquals(RearmStep.Wait, early.onFocusSignal(FocusSignal.DEPARTURE, 899L))
        assertTrue(early.onStart(12L, pkg, false, 1_100L) is RearmStep.Prove)
    }

    // ---- Codex round 10, finding 3: a replayed start whose session already finished ------------------------------

    @Test fun aReplayedStartIsProbedOnlyWhileItsSessionIsStillLiveInEitherCallbackOrder() {
        val start = RearmStart(12L, pkg, optedOut = false)
        // The finish came before verification: the live generation moved (or nothing learnable is live): no probe.
        assertEquals(RearmStep.Cancel("replayed_start_not_live"), waitingFromWrite().onReplayedStart(start, liveGeneration = 13L, now = 1_000L))
        assertEquals(RearmStep.Cancel("replayed_start_not_live"), waitingFromWrite().onReplayedStart(start, liveGeneration = null, now = 1_000L))
        // Still live: probed as the start itself would be.
        val live = waitingFromWrite()
        val proof = live.onReplayedStart(start, liveGeneration = 12L, now = 1_000L) as RearmStep.Prove
        assertEquals(12L, proof.generation)
        // The finish comes after verification instead: the running proof ends on it.
        assertEquals(RearmStep.Cancel("input_finished_during_proof"), live.onFinish())
    }

    // ---- Codex round 11 ------------------------------------------------------------------------------------------

    @Test fun aWindowChangeStampedMidHoldAndDeliveredAfterTheReArmCancelsIt() {
        val wait = waiting()
        val proof = prove(wait)
        wait.proofLaunched(proof.token)
        // The start was judged at 1_100 (prove), the hold began at 1_200 and the final proof launched at SETTLED.
        val rearm = armed(wait, wait.answered(proof.token, read(), 12L, true, 1_200L), 12L)
        // Stamped mid-hold, before the final proof launched, delivered only after activation: vetoes.
        assertEquals("window_changed_in_rearm_guard", record().apply { armGuard(rearm.guardFrom, rearm.guardUntil); windowChanged(1_350L) }.veto())
        // And during the first proof itself.
        assertEquals("focus_moved", record().apply { armGuard(rearm.guardFrom, rearm.guardUntil); departed(1_150L, "focus_moved") }.veto())
        // Re-proofs keep the first start's time.
        val again = waiting()
        val first = launched(again)
        again.onFocusSignal(FocusSignal.AMBIGUOUS, AFTER)
        val second = answer(again, first) as RearmStep.Prove
        again.proofLaunched(second.token)
        assertEquals(1_100L, armed(again, answer(again, second, now = 1_300L), 12L).guardFrom)
    }

    @Test fun aGuardFailureWithdrawsAConfirmedFixAndAnOrdinaryEndKeepsIt() {
        // A quick correction confirmed, then a guard-failing event vetoes the take: nothing is saved.
        assertTrue(!keepsConfirmedFix(clearOk = true, reverted = false, invalidated = true, editorAgrees = true, sent = false))
        assertTrue(!keepsConfirmedFix(clearOk = true, reverted = false, invalidated = true, editorAgrees = false, sent = true))
        // An ordinary end (a later departure, a Send) does not invalidate: saved as today.
        assertTrue(keepsConfirmedFix(clearOk = true, reverted = false, invalidated = false, editorAgrees = true, sent = false))
        assertTrue(keepsConfirmedFix(clearOk = true, reverted = false, invalidated = false, editorAgrees = false, sent = true))
        assertTrue(!keepsConfirmedFix(clearOk = true, reverted = true, invalidated = false, editorAgrees = true, sent = false))
        assertTrue(!keepsConfirmedFix(clearOk = false, reverted = false, invalidated = false, editorAgrees = true, sent = true))
        val watch = sources.getValue("DictionaryEditWatch.kt")
        val invalidate = slice(watch, "private fun invalidate(", "\n    }\n")
        assertTrue(invalidate.indexOf("watch?.job?.cancel()") in 0 until invalidate.indexOf("cancel(check)"))
        // Both save checks read the record; an ordinary cancel still keeps a confirmed job running.
        assertTrue(watch.contains("fun vetoed() = current.continuity.veto() != null"))
        assertTrue(watch.contains("if (!keepsConfirmedFix(clearOk(), current.reverted, vetoed(), editorAgrees = true, sent = false)) return@onFinished false"))
        assertTrue(watch.contains("keepsConfirmedFix(clearOk(), current.reverted, vetoed(), editorAgrees, current.sent)"))
        assertTrue(slice(watch, "fun cancel(check: String)", "\n    }\n").contains("if (!current.confirmed) current.job?.cancel()"))
        // A later departure, after confirmation and past the guard, on a valid re-armed chain vetoes nothing.
        assertNull(record().apply {
            armGuard(1_100L, FINAL + EditWatchRearm.SETTLE_MS); confirmIfUnbroken(FINAL + 100); departed(FINAL + EditWatchRearm.SETTLE_MS + 1, "focus_moved")
        }.veto())
    }

    @Test fun aRememberedNodeWithTheSameIdButAnotherIdentityIsADeparture() {
        val pinned = EditorIdentity("compose:42", "android.widget.EditText", null)
        // Same node id, another logical id: not the pinned editor, so the focus move is a departure.
        val onTarget = pinned.admits(EditorIdentity("compose:9", "android.widget.EditText", null))
        assertEquals(FocusSignal.DEPARTURE, focusSignal(FocusMove.REMEMBERED_VIEW, onTarget))
        assertEquals(FocusSignal.NONE, focusSignal(FocusMove.REMEMBERED_VIEW, pinned.admits(EditorIdentity("compose:42", "android.widget.EditText", null))))
        val tracker = sources.getValue("EditorTargetTracker.kt")
        assertTrue(tracker.contains("lastTarget?.let { it.windowId == node.windowId && it.node == node && identity.admits(it.node.editorIdentity()) } == true"))
        assertTrue(slice(tracker, "fun recordContinuityFocus(", "\n    }\n").contains("remembersAs(node, record.identity)"))
        val watch = sources.getValue("DictionaryEditWatch.kt")
        assertTrue(watch.contains("isTarget(waiting.target.node, waiting.target.identity)"))
        assertTrue(watch.contains("isTarget(current.target.node, current.target.identity)"))
    }

    // ---- Codex round 12: one continuity record per take ----------------------------------------------------------
    // Timeline: write 900, verification 1_000, accepted start (guardFrom) 1_100, final read FINAL, guard to FINAL + SETTLE_MS.

    /** The take's record: written at 900 into [window], pinned to one editor. */
    private fun record() = ContinuityRecord(InputWriteMark(generation = 11L, starts = 3L, optedOut = false, atUptime = 900L),
        EditorIdentity("v:1", "android.widget.EditText", null), window)

    /** The record after the given phases ran, with the break delivered at [deliverAt] (an index into the phase list). */
    private fun phases(deliverAt: Int, guard: Boolean, confirmAt: Long?, close: Boolean, brk: ContinuityRecord.() -> Unit): ContinuityRecord {
        val r = record()
        val steps = listOfNotNull<ContinuityRecord.() -> Unit>(
            { if (guard) armGuard(1_100L, FINAL + EditWatchRearm.SETTLE_MS) },
            { if (confirmAt != null) confirmIfUnbroken(confirmAt) },
            // The watch was cleared (input finished) while the save job still runs: the record is not closed.
            { if (close) close() },
        )
        steps.forEachIndexed { i, step -> if (i == deliverAt) r.brk(); r.step() }
        if (deliverAt >= steps.size) r.brk()
        return r
    }

    @Test fun aBreakStampedAfterTheWriteAndBeforeConfirmationVetoesTheSaveWhateverPhaseItIsDeliveredIn() {
        // Delivered before activation, after it, after confirmation, and after the watch was cleared: one answer.
        for (guard in listOf(false, true)) for (deliverAt in 0..2) {
            val r = phases(deliverAt, guard, confirmAt = FINAL + 300, close = false) { departed(950L, "focus_moved") }
            assertEquals("guard=$guard deliverAt=$deliverAt", "focus_moved", r.veto())
        }
        // Confirmation itself refuses once the break is on the record, and the save check refuses after it.
        val before = record().apply { departed(950L, "focus_moved") }
        assertTrue(!before.confirmIfUnbroken(FINAL + 300))
        val after = record().apply { assertTrue(confirmIfUnbroken(FINAL + 300)); departed(FINAL + 299, "focus_moved") }
        assertEquals("focus_moved", after.veto())
        // A removal of the target window is the same break.
        assertEquals("target_window_removed", record().apply { confirmIfUnbroken(FINAL + 300); departed(1_200L, "target_window_removed") }.veto())
    }

    @Test fun aBreakStampedAfterConfirmationAndOutsideTheGuardSavesAsAnOrdinarySendOrDeparture() {
        // Delivered after confirmation (an event stamped after it cannot arrive before it), and after the watch cleared.
        for (guard in listOf(false, true)) for (deliverAt in 2..3) {
            val r = phases(deliverAt, guard, confirmAt = FINAL + 300, close = false) { departed(FINAL + 400, "focus_moved") }
            assertNull("guard=$guard deliverAt=$deliverAt", r.veto())
        }
        // An ambiguous window change after the guard, or with no guard at all, never vetoes.
        assertNull(record().apply { windowChanged(950L); confirmIfUnbroken(1_200L); windowChanged(1_300L) }.veto())
        assertNull(record().apply { armGuard(1_100L, FINAL + EditWatchRearm.SETTLE_MS); confirmIfUnbroken(FINAL + 300); windowChanged(FINAL + 400) }.veto())
    }

    @Test fun aBreakInsideTheReArmGuardVetoesEvenAfterConfirmationInEitherDeliveryOrder() {
        val inGuard = FINAL + 50
        // A departure stamped inside the guard, confirmed before or after its delivery, before or after the watch cleared.
        for (deliverAt in 1..3) {
            val r = phases(deliverAt, guard = true, confirmAt = FINAL + 20, close = false) { departed(inGuard, "focus_moved") }
            assertEquals("deliverAt=$deliverAt", "focus_moved", r.veto())
            val w = phases(deliverAt, guard = true, confirmAt = FINAL + 20, close = false) { windowChanged(inGuard) }
            assertEquals("deliverAt=$deliverAt", "window_changed_in_rearm_guard", w.veto())
        }
        // An ambiguous change delivered before the guard was armed was judged by the wait (it re-proves); the record
        // counts ambiguous signals only once the guard is on it.
        assertNull(record().apply { windowChanged(inGuard) }.veto())
        assertNull(record().apply { windowChanged(inGuard); armGuard(1_100L, FINAL + EditWatchRearm.SETTLE_MS); confirmIfUnbroken(FINAL + 100) }.veto())
    }

    @Test fun theEarliestBreakDecidesWhateverOrderTheEventsArrive() {
        // A late departure arrives first, then the earlier one: the earlier one decides.
        val r = record().apply { departed(FINAL + 400, "focus_moved"); confirmIfUnbroken(FINAL + 300); departed(1_200L, "target_window_removed") }
        assertEquals("target_window_removed", r.veto())
        val s = record().apply { departed(1_200L, "target_window_removed"); departed(FINAL + 400, "focus_moved") }
        assertEquals("target_window_removed", s.veto())
        // Confirmation is stamped once: a second confirm does not move it past an earlier break.
        val t = record().apply { confirmIfUnbroken(1_300L); departed(1_250L, "focus_moved"); confirmIfUnbroken(1_400L) }
        assertEquals("focus_moved", t.veto())
        // Nor does a later confirm move it past a break stamped after the first one.
        val u = record().apply { confirmIfUnbroken(1_300L); departed(1_350L, "focus_moved"); confirmIfUnbroken(1_400L) }
        assertNull(u.veto())
    }

    @Test fun aClosedRecordStopsAppendingAndAnAbandonedOneAlwaysVetoes() {
        // The save job ended: later events are not about this take.
        val closed = record().apply { confirmIfUnbroken(1_200L); close(); departed(1_100L, "focus_moved") }
        assertNull(closed.veto())
        // Evicted or expired by the tracker: continuity can no longer be shown, so nothing saves.
        assertEquals("continuity_untracked", record().apply { confirmIfUnbroken(1_200L); abandon() }.veto())
        assertTrue(!record().apply { abandon() }.confirmIfUnbroken(1_200L))
    }

    @Test fun everyDecisionPointConsultsTheSameRecord() {
        val service = sources.getValue("PasteAccessibilityService.kt")
        val arm = slice(service, "private fun armDictionaryWatch(", "\n    }\n")
        // WatchNow and the wait: refused on the record before the plan is chosen; no record, no watch.
        assertTrue(arm.indexOf("if (continuity == null) return skip(\"no_write_mark\")") in 0 until arm.indexOf("armPlan("))
        assertTrue(arm.indexOf("continuity.veto()?.let { return skip(it) }") in 0 until arm.indexOf("armPlan("))
        val watch = sources.getValue("DictionaryEditWatch.kt")
        // The wait: a record with a break never lets an active watch wait.
        assertTrue(slice(watch, "private fun waitForInput(", "\n    }\n").contains("departed = current.continuity.veto() != null"))
        // Activation and guard (rows above); confirmation: eligibility and the atomic stamp; save: both checks.
        assertTrue(watch.contains("SystemClock.uptimeMillis() < current.deadline && current.continuity.veto() == null"))
        assertTrue(watch.contains("!current.continuity.confirmIfUnbroken(SystemClock.uptimeMillis()) -> \"continuity_broken_at_confirm\""))
        // The record outlives a cleared watch while its confirmed fix may still be saved, and is closed when the job ends.
        val cancel = slice(watch, "fun cancel(check: String)", "\n    }\n")
        assertTrue(cancel.contains("val pendingSave = current.confirmed && current.job?.isActive == true"))
        assertTrue(cancel.contains("if (pendingSave) current.job?.invokeOnCompletion { current.continuity.close() } else current.continuity.close()"))
        // The tracker keeps appending to every open record, bounded in count and age (no idle cost after the save).
        val tracker = sources.getValue("EditorTargetTracker.kt")
        assertTrue(slice(tracker, "fun openContinuity(", "\n    }\n").contains("while (continuities.size >= MAX_OPEN_CONTINUITY)"))
        assertTrue(slice(tracker, "private fun pruneContinuities(", "\n    }\n").contains("now - record.writeAt > CONTINUITY_MAX_MS) record.abandon()"))
        assertTrue(slice(tracker, "fun recordContinuityFocus(", "\n    }\n").contains("if (continuities.isEmpty()) return"))
    }

    // ---- Codex round 12, finding 3: no text before the source on any route ---------------------------------------

    @Test fun theActiveWatchReadsNoTextBeforeItsSourceIsProvenOnEveryRoute() {
        val watch = sources.getValue("DictionaryEditWatch.kt")
        // On main the active path copies the event and queues it; it reads none of its text, not even for a space no-op.
        val handler = slice(watch, "fun onTextChanged(", "\n    }\n")
        val active = handler.substringAfter("val current = watch ?: return")
        listOf("isFoldedNoOp", "beforeText", "event.text", "addedCount", "removedCount", "fromIndex", "getSource").forEach {
            assertTrue("the active path reads no $it on main", !active.contains(it))
        }
        assertTrue(active.contains("current.queued.addLast(AccessibilityEvent(event))"))
        // Off main, the text is read only once the source is the dictated field.
        val resolve = slice(watch, "private fun resolveText(", "\n    }\n")
        val textRead = resolve.indexOf("snapshot.beforeText")
        assertTrue(textRead > resolve.indexOf("val isTarget = authorizedAtCheck && current.target.acceptsSource("))
        assertTrue(resolve.contains("val text = if ((isTarget || sameEditor) && authorized()) {"))
        assertEquals("one beforeText read", 1, Regex("""beforeText""").findAll(resolve).count())
        // The space no-op is judged only on the field's own event.
        val judge = slice(watch, "private fun judge(", "\n    }\n")
        assertTrue(judge.indexOf("if (!resolved.isTarget) {") in 0 until judge.indexOf("isFoldedNoOp("))
        // After the handoff a sibling's event is ignored before anything can withdraw the fix.
        val handoff = slice(watch, "private fun judgeAfterHandoff(", "\n    }\n")
        assertTrue(handoff.indexOf("if (resolved.sibling) {") in 0 until handoff.indexOf("withdrawConfirmed("))
        assertTrue(slice(handoff, "if (resolved.sibling) {", "\n").contains("return }"))
        assertTrue(!slice(handoff, "if (resolved.sibling) {", "\n").contains("withdraw"))
        // The source slot is released before the answer is posted, so the next queued event can be traced.
        val next = slice(watch, "private fun resolveNextText(", "\n    }\n")
        assertTrue(next.indexOf("release()") in 0 until next.indexOf("main.post { accept(current, resolved) }"))
        // From the handoff on the save waits for every queued event.
        assertTrue(handler.contains("if (current.deciding && current.confirmedCheck == null) current.confirmedCheck = kotlinx.coroutines.CompletableDeferred()"))
    }

    // ---- Codex round 13 ------------------------------------------------------------------------------------------

    @Test fun aVetoRecordedWhileTheSaveWaitsForTheWriteLockStillRefusesTheInsert() {
        // The take's last word is asked inside the vocabulary transaction, immediately before the pair is inserted.
        val repository = java.io.File("src/main/java/com/envi/wispr/vocabulary/CustomTermRepository.kt").readText()
        val save = slice(repository, "suspend fun saveLearned(", "\n    }\n")
        val inTransaction = save.substringAfter("return withVocabularyWrite {")
        assertTrue(inTransaction.indexOf("refusal()?.let { return@withVocabularyWrite refuse(it) }") in
            inTransaction.indexOf("learnedSaveRefusal(original, corrected, existing)") until inTransaction.indexOf("learned.insert(it)"))
        // The service passes it into the write, under the consent mutex; the watch's answer is the record's veto, or a
        // withdrawn fix.
        val service = sources.getValue("PasteAccessibilityService.kt")
        assertTrue(service.contains("DictionaryConsent.saveIfCurrent(saveToken, owner) { repository.saveLearned(candidate.original, candidate.replacement, owner, refusal) }"))
        val watch = sources.getValue("DictionaryEditWatch.kt")
        assertTrue(watch.contains("}, { saveRefusal(current) })"))
        assertTrue(slice(watch, "private fun saveRefusal(", "\n\n").contains("current.continuity.veto() ?: \"fix_withdrawn\".takeIf { current.reverted }"))
        // A break stamped before the confirmation and delivered while the save waited is on the record by then.
        val r = record().apply { confirmIfUnbroken(1_300L) }
        assertNull(r.veto())
        r.departed(1_250L, "focus_moved")
        assertEquals("focus_moved", r.veto())
    }

    @Test fun afterConfirmationTheDictatedEditorIsKnownByIdentityNotFocus() {
        val watch = sources.getValue("DictionaryEditWatch.kt")
        val resolve = slice(watch, "private fun resolveText(", "\n    }\n")
        // Same node and pinned identity, focused or not: the dictated editor. An unreadable identity verifies nothing.
        assertTrue(resolve.contains("runCatching { current.target.identity.admits(checkNotNull(source).editorIdentity()) }.getOrNull()"))
        assertTrue(resolve.contains("val sameEditor = authorizedAtCheck && identityHolds == true"))
        assertTrue(!slice(resolve, "val identityHolds =", "\n").contains("isFocused"))
        // A sibling is provably another editor: another node, or the same node with another identity.
        assertTrue(resolve.contains("val sibling = source != null && !isTarget && (!sameNode || identityHolds == false)"))
        assertTrue(resolve.contains("val text = if ((isTarget || sameEditor) && authorized()) {"))
        // The undo guard runs for it; anything unverified withdraws (the save is declined).
        val handoff = slice(watch, "private fun judgeAfterHandoff(", "\n    }\n")
        assertTrue(handoff.contains("if (resolved.ends != null || !(resolved.isTarget || resolved.sameEditor)) {"))
        assertTrue(handoff.indexOf("if (resolved.ends != null || !(resolved.isTarget || resolved.sameEditor)) {") in
            0 until handoff.indexOf("guardFix(current, eventBefore, change)"))
        // Before confirmation the active watch still requires focus (the target's own acceptsSource).
        val judge = slice(watch, "private fun judge(", "\n    }\n")
        assertTrue(judge.contains("if (!resolved.isTarget) {"))
        assertTrue(!judge.contains("sameEditor"))
    }

    @Test fun afterAVerifiedSendLaterTextIsDiscardedAndTheCheckAnswersTrue() {
        val watch = sources.getValue("DictionaryEditWatch.kt")
        val send = slice(watch, "private fun finishAfterSend(", "\n    }\n")
        assertTrue(send.contains("current.queued.clear()"))
        assertTrue(send.contains("it.complete(true)"))
        // The Send itself, then: no new event is queued, nothing queued is resolved, and nothing withdraws the fix.
        val handoff = slice(watch, "private fun judgeAfterHandoff(", "\n    }\n")
        assertTrue(slice(handoff, "\"field_emptied\" -> {", "\n            }").let {
            it.indexOf("current.sent = true") in 0 until it.indexOf("finishAfterSend(current)")
        })
        val handler = slice(watch, "fun onTextChanged(", "\n    }\n")
        assertTrue(handler.indexOf("if (current.sent) return") in 0 until handler.indexOf("current.queued.addLast("))
        val next = slice(watch, "private fun resolveNextText(", "\n    }\n")
        assertTrue(next.indexOf("if (current.sent) { finishAfterSend(current); return }") in 0 until next.indexOf("current.queued.removeFirstOrNull()"))
        val withdraw = slice(watch, "private fun withdrawConfirmed(", "\n    }\n")
        assertTrue(withdraw.indexOf("if (current.sent) { finishAfterSend(current); return }") in 0 until withdraw.indexOf("current.reverted = true"))
        // The continuity record still refuses on its own.
        assertTrue(!keepsConfirmedFix(clearOk = true, reverted = false, invalidated = true, editorAgrees = false, sent = true))
    }

    @Test fun siblingEventsDuringTheFinalProofReArmOnceTheyResolveWithNoFurtherHold() {
        val wait = passed()
        val final = wait.settled(12L, true, SETTLED) as RearmStep.Prove
        wait.proofLaunched(final.token)
        assertEquals(RearmStep.Hold, wait.text(ev(SETTLED + 10, window, pkg)))
        assertEquals(RearmStep.Hold, wait.text(ev(SETTLED + 20, window, pkg)))
        assertEquals(RearmStep.ResolveHeld, wait.answered(final.token, read(), 12L, true, FINAL))
        assertEquals(RearmStep.Wait, wait.source(isTarget = false))
        assertEquals(RearmStep.Activate, wait.source(isTarget = false))
        val rearm = wait.activate(12L, true, FINAL + 20) as RearmStep.Rearm
        assertEquals(FINAL, rearm.cutoff)
        assertEquals("ended", wait.state)
        // The gate still decides at that activation.
        val gated = passed()
        val f2 = gated.settled(12L, true, SETTLED) as RearmStep.Prove
        gated.proofLaunched(f2.token)
        gated.text(ev(SETTLED + 10, window, pkg))
        gated.answered(f2.token, read(), 12L, true, FINAL)
        gated.source(isTarget = false)
        assertEquals(RearmStep.Cancel("input_generation_changed"), gated.activate(13L, true, FINAL + 20))
        // The field's own edit among them still ends the wait.
        val own = passed()
        val f3 = own.settled(12L, true, SETTLED) as RearmStep.Prove
        own.proofLaunched(f3.token)
        own.text(ev(SETTLED + 10, window, pkg))
        own.answered(f3.token, read(), 12L, true, FINAL)
        assertEquals(RearmStep.Cancel("text_event_during_proof"), own.source(isTarget = true))
    }

    @Test fun siblingEventsDuringTheSettleHoldGoStraightToTheFinalProof() {
        val wait = passed()
        assertEquals(RearmStep.Hold, wait.text(ev(1_300L, window, pkg)))
        assertEquals(RearmStep.ResolveHeld, wait.settled(12L, true, SETTLED))
        assertEquals(RearmStep.Activate, wait.source(isTarget = false))
        val final = wait.activate(12L, true, SETTLED + 10) as RearmStep.Prove
        wait.proofLaunched(final.token)
        assertTrue(wait.answered(final.token, read(), 12L, true, FINAL) is RearmStep.Rearm)
    }

    @Test fun repeatedSiblingEventsInEveryPhaseCannotStallTheReArm() {
        val wait = passed()
        // A sibling in the hold, then one in the final proof: two resolutions, one final proof, the re-arm.
        wait.text(ev(1_300L, window, pkg))
        assertEquals(RearmStep.ResolveHeld, wait.settled(12L, true, SETTLED))
        wait.source(isTarget = false)
        val final = wait.activate(12L, true, SETTLED + 10) as RearmStep.Prove
        wait.proofLaunched(final.token)
        wait.text(ev(SETTLED + 20, window, pkg))
        assertEquals(RearmStep.ResolveHeld, wait.answered(final.token, read(), 12L, true, FINAL))
        wait.source(isTarget = false)
        assertTrue(wait.activate(12L, true, FINAL + 10) is RearmStep.Rearm)
    }

    @Test fun everyTerminalPathOfAPendingInsertionClosesAnUnhandedContinuityRecord() {
        val runner = sources.getValue("AccessibilityInsertionRunner.kt")
        // One place ends a pending insertion, and it closes a record never handed to the service.
        assertEquals("only endPending clears the pending insertion", 1, Regex("""pendingInsertion = null""").findAll(runner).count())
        val end = slice(runner, "private fun endPending(", "\n    }\n")
        assertTrue(end.contains("pendingInsertion = null"))
        assertTrue(end.contains("if (!pending.continuityHandedOff) pending.continuity?.close()"))
        // finish (verified, rejected, timed out) and finalizePending (abandoned, destroyed) both end through it.
        assertTrue(slice(runner, "private fun finish(", "\n    }\n").contains("endPending(pending)"))
        assertTrue(slice(runner, "private fun finalizePending(", "\n    }\n").contains("endPending(pending)"))
        assertTrue(slice(runner, "fun abandon(reason: ServiceFallbackReason", "\n    }\n").contains("finalizePending(reason, outcome)"))
        assertTrue(slice(runner, "fun close()", "\n    }\n").contains("finalizePending(ServiceFallbackReason.SERVICE_DESTROYED"))
        // Every outcome of a tick that ends the attempt goes through finish.
        val tick = slice(runner, "private fun tryPendingInsertion()", "\n    /** Ends the attempt")
        listOf("Outcome.VERIFIED", "Outcome.UNVERIFIED").forEach { assertTrue("the tick ends $it through finish", tick.contains(it)) }
        assertTrue(Regex("""finish\(\s*pending,""").findAll(tick).count() >= 3)
        // A record handed over whose arming threw is closed there.
        assertTrue(runner.contains(".onFailure { pending.continuity?.close();"))
    }

    private fun const(name: String) = android.view.accessibility.AccessibilityEvent::class.java.getField(name).getInt(null)
}
