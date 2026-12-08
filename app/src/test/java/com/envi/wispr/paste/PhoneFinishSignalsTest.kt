package com.envi.wispr.paste

import com.envi.wispr.dictionary.judgeAccepts
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * S26 build 360: a Gboard suggestion fix in WhatsApp, sent 3 s later, was never learned: the watch finished a fix only
 * after two caret moves away from it, which phone users almost never make. A fix now finishes the way people leave it
 * on a phone: Send, the next dictation, the caret leaving it, a pause, leaving the field, or the deadline.
 */
class PhoneFinishSignalsTest {
    private val watch = File("src/main/java/com/envi/wispr/paste/DictionaryEditWatch.kt").readText()
    private val service = File("src/main/java/com/envi/wispr/paste/PasteAccessibilityService.kt").readText()
    private val judge = File("src/main/java/com/envi/wispr/dictionary/DictionaryJudgeClient.kt").readText()
    private val editService = File("src/main/java/com/envi/wispr/dictionary/DictionaryEditService.kt").readText()
    private val aidl = File("src/main/aidl/com/envi/wispr/dictionary/IDictionaryEngine.aidl").readText()

    private fun body(source: String, start: String) = source.substringAfter(start).substringBefore("\n    }\n")

    @Test
    fun `a one-step clear of the field with a fix standing is Send, and learns the fix as it stood`() {
        val accept = body(watch, "private fun accept(")
        val clear = accept.substringAfter("if (read.second.isEmpty()) {")
        assertTrue(clear.indexOf("if (current.candidate != null && read.first.length > 1 && range?.third == read.first.length) {") in
            0 until clear.indexOf("finishSend(current, \"clear_event\")"))
        // Before the candidate is recomputed from the empty field.
        assertTrue(accept.indexOf("finishSend(current, \"clear_event\")") < accept.indexOf("val scan = FinishedEditCandidate.scan("))
        val send = body(watch, "private fun finishSend(")
        assertTrue(send.contains("current.sent = true"))
        assertTrue(send.contains("current.sendCheck = kotlinx.coroutines.CompletableDeferred(true)"))
        assertTrue(send.contains("current.job = onFinished(FinishedClaim(candidate, current.takeId, strong = true,"))
    }

    @Test
    fun `a keyboard restart on an empty field is Send only after every waiting event and a focus and clear read`() {
        val started = body(watch, "fun inputStarted(")
        // A fix still being read counts too, and the check refuses once drained with no candidate (Codex review p3 #1).
        assertTrue(started.contains("if ((current.candidate != null || readsPending) && emptyField()) {"))
        // An empty restart during the claim's editor read is kept and checked as Send after it (Codex review p3 #2).
        assertTrue(started.contains("current.heldEmptyRestart = generation"))
        val claim = body(watch, "private fun finish(")
        assertTrue(claim.contains("checkSendOnRestart(current, emptyRestart, \"held_restart\")"))
        assertTrue(claim.contains("if (current.confirmed && current.claims == claim) confirmSendOnRestart(current)"))
        // Codex review p4 #1: a claim withdrawn by a held edit has the restart checked for the fix as it now stands.
        assertTrue(claim.contains("else whenDrained(current) { if (watch === current && !current.deciding) checkSendOnRestart(current, restart, \"held_restart\") }"))
        val check = body(watch, "private fun checkSendOnRestart(")
        assertTrue(check.indexOf("whenDrained(current) {") in 0 until check.indexOf("sourceScope.launch {"))
        assertTrue(check.indexOf("if (current.candidate == null) { cancel(") in 0 until check.indexOf("sourceScope.launch {"))
        val offMain = check.substringAfter("sourceScope.launch {").substringBefore("main.post {")
        assertTrue(offMain.contains("focusIsOn(current.target) && pinnedEditorLooksCleared(current.target.node)"))
        assertTrue(check.contains("if (sent) finishSend(current, \"keyboard_restart\") else finishOnLeave(current, \"restart_on_other_field\")"))
    }

    @Test
    fun `the next dictation finishes a standing fix before it can write, and its save no longer depends on the take`() {
        val note = service.substringAfter("internal fun noteDictionaryTake(").substringBefore("\n        }\n")
        assertTrue(note.indexOf("service.dictionaryWatch?.finishForNextTake()") in 0 until note.indexOf("service.dictionaryTakeId = takeId"))
        assertFalse(note.contains("dictionaryJudge?.cancel()"))
        assertTrue(service.contains("DictionaryConsent.allowed && owner != null && epoch == learningEpoch &&"))
        assertFalse(service.contains("owner != null && owner == dictionaryTakeId &&"))
        // Checked in the editor at the claim; the new take's words then change nothing about the fix, but an edit that
        // makes the fix another pair ends it unsaved (Codex review p2 #4).
        val guard = body(watch, "private fun guardFix(")
        assertTrue(guard.contains("val nextTake = current.signal?.trigger == NEXT_TAKE || current.endedByNextTake"))
        assertTrue(guard.contains("return if (nextTake) \"fix_edited_after_next_take\" else \"fix_edited_after_confirm\""))
        // An event that does not chain (another field of the window) is ignored, and the save's read turns strict.
        assertTrue(guard.contains("if (!nextTake) current.chainUnsure = true"))
        assertTrue(body(watch, "private fun editorStillAgrees(").contains("if (current.sent || current.signal?.trigger == NEXT_TAKE || current.endedByNextTake) return true"))
    }

    @Test
    fun `quiet windows decide the rest, strong only when the caret left the fix`() {
        val settle = body(watch, "private fun scheduleSettle(")
        assertTrue(settle.contains("current.caretOutside -> CARET_SETTLE_MS to FinishSignal(CARET_LEFT, strong = true)"))
        assertTrue(settle.contains("current.composingOverFix -> COMPOSING_QUIET_MS to FinishSignal(QUIET, strong = false)"))
        assertTrue(settle.contains("else -> QUIET_MS to FinishSignal(QUIET, strong = false)"))
        // Every applied edit and every keyboard report restarts it.
        assertTrue(body(watch, "private fun accept(").substringAfter("current.text = read.second").contains("scheduleSettle(current)"))
        assertTrue(body(watch, "fun onSelection(").contains("scheduleSettle(current)"))
        // The caret right after the word is still on it.
        assertTrue(body(watch, "fun onSelection(").contains("(start < candidate.start || start > candidate.end)"))
    }

    @Test
    fun `leaving the field or the deadline finish weakly, never right after an edit`() {
        val leave = body(watch, "private fun finishOnLeave(")
        assertTrue(leave.indexOf("MIN_QUIET_BEFORE_LEAVE_MS") in 0 until leave.indexOf("FinishSignal(LEFT_FIELD, strong = false)"))
        assertTrue(watch.contains("finish(current, FinishSignal(DEADLINE, strong = false))"))
        assertTrue(body(watch, "fun inputFinished(").contains("main.postDelayed(depart, DEPART_WAIT_MS)"))
    }

    @Test
    fun `a finish waits for queued reads, and an edit before the save withdraws the claim instead of ending the watch`() {
        val finish = body(watch, "private fun finish(")
        assertTrue(finish.indexOf("if (sourceReadInFlight || current.queuedEvents.isNotEmpty()) { whenDrained(current) { finish(current, signal) }; return }") in
            0 until finish.indexOf("current.deciding = true"))
        // Pauses get MAX_CLAIMS claims, then wait for Send; the next dictation always gets one more.
        assertTrue(finish.contains("if (current.claims >= MAX_CLAIMS + if (signal.trigger == NEXT_TAKE) 1 else 0) {"))
        assertTrue(finish.contains("once(current, \"Not finishing: check=claims_exhausted_awaiting_send\")"))
        assertTrue(body(watch, "private fun finishSend(").contains("if (current.claims > MAX_CLAIMS) { cancel(\"claims_exhausted\"); return }"))
        val text = body(watch, "fun onTextChanged(")
        val edited = text.substringAfter("\"fix_edited_after_confirm\" -> {")
        assertTrue(edited.indexOf("withdraw(current, check)") in 0 until edited.indexOf("onTextChanged(event)"))
        assertTrue(body(watch, "private fun withdraw(").contains("current.job?.cancel()"))
        // The claim's checks belong to that claim only.
        assertTrue(finish.contains("fun standing() = current.claims == claim && !current.reverted"))
    }

    @Test
    fun `weak evidence needs the Mac weak score, and a score between the bars waits for a strong end`() {
        assertTrue(judgeAccepts(0.7, strong = true))
        assertFalse(judgeAccepts(0.6, strong = true))
        assertFalse(judgeAccepts(0.9, strong = false))
        assertTrue(judgeAccepts(0.95, strong = false))
        // The score comes through an appended engine call (the interface is append-only).
        assertTrue(aidl.trimEnd().removeSuffix("}").trimEnd().endsWith(
            "void judgeEditScored(String original, String replacement, String context, long deadlineElapsedMs, IDictionaryEditScore callback);"))
        assertTrue(judge.contains("engine.judgeEditScored(candidate.original, candidate.replacement, candidate.context, deadline, callback)"))
        assertTrue(judge.contains("reply(probability.takeIf { decided && it.isFinite() && it in 0.0..1.0 })"))
        val learn = service.substringAfter("private fun learnDictionaryEdit(")
        val held = learn.substringAfter("if (!judgeAccepts(score, strong)) {").substringBefore("outcome(\"Judge approved")
        assertTrue(held.indexOf("if (strong || !judgeAccepts(score, strong = true)) {") in 0 until held.indexOf("if (!claim.strongEnd())"))
        // Send and the next dictation are the strong ends a held claim waits for; anything else ends it unsaved.
        assertTrue(body(watch, "private fun confirmSend(").contains("current.strongEnd.complete(own)"))
        assertTrue(body(watch, "fun finishForNextTake(").contains("if (current.confirmed) endForNextTake(current)"))
        // Codex review p1 #3: the next take's strong end needs the editor to still show the fix as held.
        val nextTake = body(watch, "private fun endForNextTake(")
        assertTrue(nextTake.indexOf("pinnedEditorShowsText(current.target.node, known)") in 0 until nextTake.indexOf("current.strongEnd.complete(true)"))
        // Codex review p1 #5: a keyboard restart on the emptied original editor is the Send a held claim waits for.
        val restart = body(watch, "private fun confirmSendOnRestart(")
        assertTrue(restart.indexOf("focusIsOn(current.target) && pinnedEditorLooksCleared(current.target.node)") in 0 until restart.indexOf("current.strongEnd.complete(true)"))
        assertTrue(body(watch, "fun cancel(").contains("current.strongEnd.complete(false)"))
        assertTrue(body(watch, "private fun withdraw(").contains("current.strongEnd.complete(false)"))
    }

    @Test
    fun `words typed beside a fix keep it, for the too-long rejection only`() {
        // Codex review p5 to p8: the fix as last made on the dictated word is the fallback when text typed or pasted
        // beside it makes the changed run too long; an edit inside it (or deleting and retyping it) remakes it.
        val through = body(watch, "private fun anchorThrough(")
        assertTrue(through.indexOf("if (!change.touches(anchor.start, anchor.end)) {") in 0 until through.indexOf("if (change.start < anchor.start || change.end > anchor.end) return null"))
        assertTrue(through.contains("change.after.substring(start, end) != anchor.text"))
        assertTrue(through.contains("return anchor.copy(end = end, text = change.after.substring(anchor.start, end))"))
        val accept = body(watch, "private fun accept(")
        assertTrue(accept.contains("?: anchor?.takeIf { rejected == \"correction_not_a_term\" }?.candidate()"))
        assertTrue(accept.contains("current.anchor = anchor ?: current.candidate?.let(::FixAnchor)"))
        val guard = body(watch, "private fun guardFix(")
        assertTrue(guard.contains("?: anchor?.takeIf { scan.changes <= 1 && rejected == \"correction_not_a_term\" }?.candidate()"))
        assertTrue(guard.contains("current.anchor = anchor ?: now?.let(::FixAnchor)"))
    }

    @Test
    fun `two fixed words in one message keep the one being edited, and a claim stands while its fix is one of them`() {
        // S26 build 361: "Wisprized" then "Ulex" fixed in one WhatsApp message; Send learned nothing.
        val accept = body(watch, "private fun accept(")
        assertTrue(accept.contains("oneOfSeveral(fresh, change, previous)"))
        val several = body(watch, "private fun oneOfSeveral(")
        assertTrue(several.indexOf("it.start <= changedEnd && change.start <= it.end") in 0 until several.indexOf("previous?.let"))
        assertTrue(several.indexOf("previous?.let") in 0 until several.indexOf("?: candidates.firstOrNull()"))
        val guard = body(watch, "private fun guardFix(")
        assertTrue(guard.contains("scan.candidates.firstOrNull { sameFix(it, claimed, change) } ?: sameFixReplaced(scan.candidates, claimed, change)"))
        val same = body(watch, "private fun sameFix(")
        assertTrue(same.contains("return candidate.start == start && candidate.end == end"))
    }

    @Test
    fun `every fixed word of a message is judged, one after another and at Send`() {
        // S26 build 362: a name was learned, then the watch ended and three more fixed names were never read.
        val after = body(watch, "private fun afterClaim(")
        assertTrue(after.indexOf("current.lastClaim?.let { if (!it.decided && current.undecided == null) current.undecided = it.candidate }") in 0 until after.indexOf("nextFix(current, done)"))
        assertTrue(body(watch, "private fun learnRest(").contains("val retry = current.undecided ?: current.lastClaim?.takeIf { !it.decided }?.candidate"))
        assertTrue(body(watch, "private fun learnRest(").contains("retry?.takeIf { (it.original to it.replacement) in current.sentPairs }"))
        val next = body(watch, "private fun nextFix(")
        assertTrue(next.contains("current.insertion = ObservedInsertion(text"))
        assertTrue(next.contains("current.claims = 0"))
        assertTrue(next.contains("current.capFrom = now"))
        val rest = body(watch, "private fun learnRest(")
        assertTrue(rest.contains("current.job?.isActive == true"))
        assertTrue(rest.contains(".invokeOnCompletion { main.post { next(i + 1) } }"))
        assertTrue(after.indexOf("if (current.lastClaim?.decided != true) {") in 0 until after.indexOf("nextFix(current, done)"))
        assertTrue(body(watch, "private fun isFresh(").contains("current.joined.none"))
        assertTrue(body(watch, "private fun finishSend(").let { it.indexOf("snapshotAtSend(current)") in 0 until it.indexOf("current.text = \"\"") })
    }
}
