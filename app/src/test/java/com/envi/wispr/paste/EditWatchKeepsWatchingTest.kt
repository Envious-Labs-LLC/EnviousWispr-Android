package com.envi.wispr.paste

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Drift Guard & Product Outcome (S26 build 356): of seven watched dictations, five ended about a second after the words landed (`input_session_changed`,
 * WhatsApp, Chrome and Claude restarting the keyboard connection on the same field). Tests pure reconnect/tie helpers
 * alongside source-text wiring checks across `DictionaryEditWatch`, `EditorInputSession`, `EditorTargetTracker`, and `PasteAccessibilityService`.
 */
class EditWatchKeepsWatchingTest {
    private val watch = File("src/main/java/com/envi/wispr/paste/DictionaryEditWatch.kt").readText()
    private val session = File("src/main/java/com/envi/wispr/paste/EditorInputSession.kt").readText()
    private val tracker = File("src/main/java/com/envi/wispr/paste/EditorTargetTracker.kt").readText()
    private val service = File("src/main/java/com/envi/wispr/paste/PasteAccessibilityService.kt").readText()

    private fun body(source: String, start: String) = source.substringAfter(start).substringBefore("\n    }\n")

    @Test
    fun `a keyboard reconnect keeps the watch only before handoff and only for an ordinary field`() {
        assertTrue(keepsWatchOnInputChange(deciding = false, delegated = false))
        assertFalse(keepsWatchOnInputChange(deciding = true, delegated = false))
        assertFalse(keepsWatchOnInputChange(deciding = false, delegated = true))
        assertFalse(keepsWatchOnInputChange(deciding = true, delegated = true))
    }

    @Test
    fun `a restart carries on only on the same package with input focus and window focus on the pinned field`() {
        val started = body(watch, "fun inputStarted(")
        assertTrue(started.contains("packageName == current.target.node.packageName?.toString()"))
        // The field read is a blocking accessibility call (#561): it runs in the background scope, never on main.
        val background = started.substringAfter("sourceScope.launch {")
        val offMain = background.substringBefore("main.post {")
        assertTrue(offMain.contains("runCatching { focusIsOn(current.target) }.getOrDefault(false)"))
        // The answer applies on main only while it is still the latest start for this watch; main makes no blocking read.
        val onMain = background.substringAfter("main.post {")
        assertTrue(onMain.contains("if (watch !== current || current.pendingGeneration != generation) return@post"))
        // Focus on another field is leaving the watched one: a standing fix finishes (weak), none ends the watch.
        assertTrue(onMain.contains("if (!onField) { finishOnLeave(current, \"focus_not_on_field\"); return@post }"))
        assertTrue(onMain.indexOf("finishOnLeave(") in 0 until onMain.indexOf("current.inputGeneration = generation"))
        assertFalse(onMain.contains("focusIsOn("))
        // Until then selection updates wait.
        val tied = started.substringAfter("if (!reconnectTiesToField(current.text, fieldOffset, fieldText)) {")
        assertTrue(tied.indexOf("current.inputGeneration = NO_INPUT") in 0 until tied.indexOf("sourceScope.launch {"))
        // The pipe hands the new generation over; nothing else ends the watch on a session change.
        assertTrue(session.contains("dictionaryWatch?.inputStarted(attribute.packageName, generation, optsOutOfLearning(attribute)) {"))
        assertTrue(session.contains("dictionaryWatch?.inputFinished()"))
        assertFalse(watch.contains("fun inputSessionChanged"))
    }

    @Test
    fun `a reconnect is tied to the field only by the whole field text the app hands the keyboard`() {
        val field = "I use EnvioSper to build EnviousStaging with my company Envious Labs. "
        assertTrue(reconnectTiesToField(field, 0, field))
        // Gmail stores the trailing space as a no-break space; the watch folds it everywhere.
        assertTrue(reconnectTiesToField(field, 0, field.trimEnd() + "\u00a0"))
        // Another field on the same page or screen (r3 #2, r4 #1), part of the field, or no text at all: no tie.
        assertFalse(reconnectTiesToField(field, 0, "Search"))
        assertFalse(reconnectTiesToField(field, 0, field.dropLast(5)))
        assertFalse(reconnectTiesToField(field, 5, field.drop(5)))
        assertFalse(reconnectTiesToField(field, -1, null))
        assertFalse(reconnectTiesToField(field, 0, null))
        assertFalse(reconnectTiesToField("", 0, ""))
        // A field longer than the tie's limit is no tie, so a text Android trimmed (r5 #1) can never match.
        val atLimit = "a".repeat(RECONNECT_TIE_MAX_CHARS)
        assertTrue(reconnectTiesToField(atLimit, 0, atLimit))
        val long = "a".repeat(RECONNECT_TIE_MAX_CHARS + 1)
        assertFalse(reconnectTiesToField(long, 0, long))
        assertTrue(RECONNECT_TIE_MAX_CHARS * 2 <= RECONNECT_TEXT_CHARS)
        // The tie is checked on main before any background read, and the pipe hands over the field's own text.
        val started = body(watch, "fun inputStarted(")
        assertTrue(started.indexOf("if (!reconnectTiesToField(current.text, fieldOffset, fieldText)) {") in 0 until started.indexOf("sourceScope.launch {"))
        assertTrue(session.contains("attribute.getInitialSurroundingText(RECONNECT_TEXT_CHARS, RECONNECT_TEXT_CHARS, 0)"))
        // r5 #2: the text is read lazily, only after the opt-out, package and keepable checks pass.
        val read = started.indexOf("runCatching(readField)")
        assertTrue(read > started.indexOf("if (optsOutOfLearning) {"))
        assertTrue(read > started.indexOf("if (!samePackage || !keepsWatchOnInputChange("))
        assertTrue(read < started.indexOf("if (!reconnectTiesToField("))
        assertFalse(session.contains("val initial = dictionaryWatch?.let"))
    }

    @Test
    fun `a finish counts only when the pinned editor itself shows the field as held`() {
        val field = "Ask for Maren tomorrow "
        assertTrue(editorShowsText(false, field, field))
        assertTrue(editorShowsText(false, field.trimEnd() + "\u00a0", field))
        // Another text, a hint, nothing, or an empty field held: no finish.
        assertFalse(editorShowsText(false, "Ask for Marin tomorrow ", field))
        assertFalse(editorShowsText(true, field, field))
        assertFalse(editorShowsText(false, null, field))
        assertFalse(editorShowsText(false, "", ""))
        // Checked off main in every claim but Send, after the editor verification; no focus or caret is needed, so a
        // reconnect, a hidden keyboard or the next take do not refuse it (r5 #1 still holds: the editor itself decides).
        val claim = body(watch, "private fun finish(").substringAfter("current.job = onFinished(")
        val check = claim.indexOf("runCatching { pinnedEditorShowsText(current.target.node, current.text) }.getOrDefault(false)")
        assertTrue(check > claim.indexOf("\"watch_ineligible_after_verify\""))
        assertTrue(claim.indexOf("\"editor_not_showing_fix\"") in check until claim.indexOf("\"watch_ineligible_after_editor_check\""))
        assertFalse(watch.contains("finishCaret"))
        assertTrue(body(watch, "fun inputStarted(").contains("current.reconnected = true"))
        // r6 #2: text events during the claim's read wait, in order, and replay through the confirmed-fix guard once the
        // fix is verified (a quick Send keeps the fix); on a refusal they withdraw the claim and are read again.
        val text = body(watch, "fun onTextChanged(")
        val held = text.indexOf("current.heldEvents.add(AccessibilityEvent(event))")
        assertTrue(held in text.indexOf("if (current.pinnedCheckPending) {") until text.indexOf("cancel(\"text_event_in_window_after_handoff\")"))
        val finish = body(watch, "private fun finish(")
        assertTrue(finish.indexOf("current.pinnedCheckPending = true") in 0 until finish.indexOf("current.job = onFinished("))
        assertTrue(claim.contains("} finally {\n                current.pinnedCheckPending = false"))
        val refusedAt = claim.indexOf("note(current, \"Claim refused: check=\$refused\")")
        assertTrue(claim.indexOf("withdraw(current, \"edited_during_claim\")") > refusedAt)
        val confirmedAt = claim.indexOf("current.confirmed = true")
        val replay = claim.lastIndexOf("held.forEach { if (watch === current) onTextChanged(it) }")
        assertTrue(replay > confirmedAt && confirmedAt > refusedAt)
        val shows = body(watch, "internal fun pinnedEditorShowsText(")
        assertTrue(shows.contains("val copy = AccessibilityNodeInfo.obtain(node)"))
        assertTrue(shows.contains("copy.recycle()"))
    }

    @Test
    fun `the field proof refreshes a private copy and toggles no shared cache`() {
        val proof = body(tracker, "fun inputFocusIsOn(")
        assertTrue(proof.contains("copy.refresh() && copy.isFocused && copy.isEditable && !copy.isLearningProtected()"))
        assertTrue(proof.contains("service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) == node"))
        // r2 #2, r4 #2: no cache-off read here, so insertion never waits on the watch.
        assertFalse(proof.contains("Uncached"))
        assertFalse(tracker.contains("uncachedReadLock"))
    }

    @Test
    fun `a session change during the pinned read waits for it, and a confirmed fix survives it`() {
        // r7 #1: Send can end input while the pinned read runs; the change is held, not applied to an unconfirmed claim.
        assertTrue(body(watch, "fun inputFinished(").contains("if (holdSessionChange(current)) return"))
        val started = body(watch, "fun inputStarted(")
        // The opt-out still ends the watch at once, before any hold.
        assertTrue(started.indexOf("cancel(\"input_opts_out_of_learning\")") in 0 until started.indexOf("if (holdSessionChange(current)) return"))
        val hold = body(watch, "private fun holdSessionChange(")
        assertTrue(hold.contains("if (!current.pinnedCheckPending) return false"))
        assertTrue(hold.contains("current.heldSessionChange = true"))
        val claim = body(watch, "private fun finish(").substringAfter("current.job = onFinished(")
        val replay = claim.lastIndexOf("held.forEach { if (watch === current) onTextChanged(it) }")
        val after = claim.substring(replay)
        assertTrue(after.indexOf("if (current.heldSessionChange) {") in 0 until after.indexOf("current.claims == claim && !current.reverted"))
        // A refused claim with a held session change ends the watch, after its held edits are read (a held Send clear
        // still finishes the fix, Codex review p2 #2).
        val refused = claim.substringAfter("note(current, \"Claim refused: check=\$refused\")").substringBefore("current.confirmed = true")
        assertTrue(refused.indexOf("held.forEach { if (watch === current) onTextChanged(it) }") in 0 until refused.indexOf("if (sessionChanged) cancel(\"input_session_changed\")"))
        assertTrue(refused.contains("} else if (sessionChanged) {"))
    }

    @Test
    fun `protected fields and missing editor evidence never reach a save after a reconnect`() {
        // r7 #2: protection is read on the refreshed node at the finish, before the save and on the Send source.
        assertTrue(body(watch, "internal fun pinnedEditorShowsText(").contains("copy.refresh() && !copy.isLearningProtected() && editorShowsText("))
        val agrees = body(watch, "private fun editorStillAgrees(")
        assertTrue(agrees.indexOf("if (node.isLearningProtected()) return false") in 0 until agrees.indexOf("val text ="))
        assertTrue(body(watch, "private fun confirmSend(").contains("!source.isLearningProtected()"))
        // r7 #3: after a reconnect, no refresh, no current target, an empty field or a hint is not evidence; only the
        // text as held or a verified Send.
        assertTrue(agrees.contains("if (!current.target.isCurrent()) return !strict"))
        assertTrue(agrees.contains("if (!node.refresh()) return !strict"))
        assertTrue(agrees.indexOf("if (current.reconnected || current.chainUnsure) return !node.isShowingHintText") in 0 until agrees.indexOf("text.isEmpty() || node.isShowingHintText"))
    }

    @Test
    fun `a fix confirmed after a reconnect waits for a late Send clear, and only an unprotected verified clear counts`() {
        // r8 #1: a session change no longer ends a confirmed reconnected watch; it stops counting selections and waits.
        val hold = body(watch, "private fun holdSessionChange(")
        // Codex review p1 #5: every confirmed fix waits, so a held weak claim can still see its Send.
        assertTrue(hold.indexOf("if (current.confirmed) { keepConfirmedForSend(current); return true }") in 0 until hold.indexOf("if (!current.pinnedCheckPending) return false"))
        assertTrue(body(watch, "private fun keepConfirmedForSend(").contains("current.inputGeneration = NO_INPUT"))
        val claim = body(watch, "private fun finish(").substringAfter("current.job = onFinished(")
        assertTrue(claim.contains("if (watch === current) keepConfirmedForSend(current)"))
        // r8 #2: the clear's own protection flags count, and its source must refresh unprotected.
        val send = body(watch, "private fun confirmSend(")
        assertTrue(send.contains("val eventProtected = snapshot.isPassword ||"))
        assertTrue(send.contains("!eventProtected && runCatching { source.refresh() && !source.isLearningProtected() }.getOrDefault(false)"))
        // r8 #3: a hint or an empty field is never the text as held after a reconnect.
        assertTrue(body(watch, "private fun editorStillAgrees(").contains("if (current.reconnected || current.chainUnsure) return !node.isShowingHintText && text.isNotEmpty() && text == current.text"))
    }

    @Test
    fun `a save that reads an empty editor after a reconnect waits a bounded time for its clear event`() {
        // r9 #1: the judge and the editor read can finish before Android delivers the Send's clear.
        val claim = body(watch, "private fun finish(").substringAfter("current.job = onFinished(")
        val save = claim.substringAfter("val editorAgrees =")
        val wait = save.indexOf("kotlinx.coroutines.withTimeoutOrNull(CLEAR_ARRIVAL_WAIT_MS) { current.clearSeen.await() }")
        assertTrue(save.indexOf("if (!editorAgrees && (current.reconnected || current.chainUnsure) && current.sendCheck == null &&") in 0 until wait)
        assertTrue(save.contains("pinnedEditorLooksCleared(current.target.node)"))
        // The source check of that clear still decides, through clearOk() after the wait.
        assertTrue(save.indexOf("clearOk() && standing() && (editorAgrees || current.sent)") > wait)
        val send = body(watch, "private fun confirmSend(")
        assertTrue(send.indexOf("current.clearSeen.complete(Unit)") > send.indexOf("current.sendCheck = check"))
        val cleared = body(watch, "internal fun pinnedEditorLooksCleared(")
        assertTrue(cleared.contains("copy.refresh() && !copy.isLearningProtected() &&"))
    }

    @Test
    fun `an opt-out start in the watched app withdraws a fix already handed to the judge`() {
        // r10 #1: cancel() keeps a confirmed job running, so the opt-out marks it reverted and cancels it first.
        val started = body(watch, "fun inputStarted(")
        val optOut = started.substringAfter("if (optsOutOfLearning) {").substringBefore("if (holdSessionChange(current)) return")
        assertTrue(optOut.contains("if (current.confirmed && packageName != null && packageName == current.target.node.packageName?.toString()) {"))
        assertTrue(optOut.indexOf("current.reverted = true") in 0 until optOut.indexOf("current.job?.cancel()"))
        assertTrue(optOut.indexOf("current.job?.cancel()") in 0 until optOut.indexOf("cancel(\"input_opts_out_of_learning\")"))
    }

    @Test
    fun `a clear ends the watch only around a reconnect, and a clear in the session rules out a later reconnect`() {
        val accept = body(watch, "private fun accept(")
        assertTrue(accept.indexOf("if (read.second.isEmpty()) {") in 0 until accept.indexOf("current.text = read.second"))
        val clear = accept.substringAfter("if (read.second.isEmpty()) {").substringBefore("current.text = read.second")
        // r3 #1 still holds once a reconnect is pending or adopted.
        assertTrue(clear.indexOf("if (current.reconnected || current.inputGeneration == NO_INPUT || current.pendingGeneration != null) {") in 0 until clear.indexOf("cancel(\"field_cleared_before_fix\")"))
        // r12 #1: in the original session a delete-and-retype is tracked as on main, and marks the watch.
        assertTrue(clear.contains("current.clearedInSession = true"))
        assertTrue(body(watch, "fun inputFinished(").contains("if (current.clearedInSession || !keepsWatchOnInputChange("))
        assertTrue(body(watch, "fun inputStarted(").contains("if (!samePackage || current.clearedInSession || !keepsWatchOnInputChange("))
    }

    @Test
    fun `while no keyboard is connected a selection update is ignored, not taken from another session`() {
        val selection = body(watch, "fun onSelection(")
        assertTrue(selection.contains("if (current.inputGeneration == NO_INPUT || generation != current.inputGeneration) return"))
    }

    @Test
    fun `a field that opts out of learning ends the watch at any start, before any focus read`() {
        val started = body(watch, "fun inputStarted(")
        assertTrue(started.indexOf("cancel(\"input_opts_out_of_learning\")") in 0 until started.indexOf("sourceScope.launch {"))
        // Arming and every later start share one check.
        assertTrue(session.contains("optsOutOfLearning(info)"))
        assertTrue(session.contains("info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0"))
    }

    @Test
    fun `a reconnect drops caret evidence and restarts the quiet window`() {
        assertTrue(body(watch, "fun inputStarted(").contains("forgetCompletionEvidence(current)"))
        assertTrue(body(watch, "fun inputFinished(").contains("forgetCompletionEvidence(current)"))
        val forget = body(watch, "private fun forgetCompletionEvidence(")
        assertTrue(forget.contains("current.caretOutside = false"))
        assertTrue(forget.contains("current.composingOverFix = false"))
        assertTrue(forget.contains("scheduleSettle(current)"))
        // r2 #3: a focus read during the handoff would let a quick Send cancel a good fix.
        assertFalse(watch.contains("focus_not_proven_after_restart"))
    }

    @Test
    fun `a missed step still ends the watch, and events during a read wait in order instead`() {
        val accept = body(watch, "private fun accept(")
        // r2 #1, r15, r16: a before-text the watch never saw is unknown, wherever the watch is.
        assertTrue(accept.contains("read.first != current.text -> \"before_text_mismatch beforeChars="))
        assertFalse(watch.contains("Rebased on the field"))
        assertFalse(watch.contains("bridgesMissedKeystrokes"))
        // S26 build 358 (Gboard suggestion in WhatsApp): events wait in arrival order through one queue drain.
        val text = body(watch, "fun onTextChanged(")
        val queued = text.indexOf("if (!enqueueTextEvent(current, revision, snapshot)) { cancel(\"text_events_overflow\"); return }")
        assertTrue(queued in 0 until text.indexOf("drainQueuedIfSlotFree(current)"))
        val next = body(watch, "private fun readNext(")
        assertTrue(next.contains("if (watch !== current || current.deciding) { current.queuedEvents.clear(); runDrained(current); return }"))
        assertTrue(next.contains("current.queuedEvents.removeFirstOrNull()"))
        // r17 #1: one answer per read; on main only this read's lease and the in-flight flag are released together,
        // once, before the answer applies and either this watch or a newly armed replacement drains next.
        val read = body(watch, "private fun readSource(")
        assertTrue(read.contains("if (!answered.compareAndSet(false, true)) return"))
        assertTrue(read.contains("sourceSlot.release(lease)"))
        assertTrue(read.indexOf("sourceSlot.release(lease)") in read.indexOf("main.post {") until read.indexOf("sourceReadInFlight = false"))
        assertTrue(read.indexOf("sourceReadInFlight = false") in 0 until read.indexOf("block()"))
        assertTrue(read.indexOf("block()") in 0 until read.indexOf("drainAfterRead(current)"))
        assertTrue(read.contains("}.invokeOnCompletion { deliver {} }"))
        assertFalse(read.contains("invokeOnCompletion { sourceSlot.set(false) }"))
        assertFalse(read.contains("main.post { accept("))
        assertFalse(body(watch, "private fun accept(").contains("sourceReadInFlight = false"))
        // PASTE-3: a rapid replacement watch arms instead of dropping on source_slot_busy; events queue until the prior lease frees.
        assertFalse(body(watch, "fun arm(").contains("check=source_slot_busy"))
        assertTrue(body(watch, "private fun drainAfterRead(").contains("drainQueuedIfSlotFree(active)"))
        // r17-r19: a selection update during a read cannot be tied to the text it was made on, so it is dropped, and
        // every applied answer resets the caret evidence and restarts the quiet window.
        val selection = body(watch, "fun onSelection(")
        val ignored = selection.substringAfter("if (sourceReadInFlight) {").substringBefore("\n        }\n")
        assertTrue(ignored.contains("once(current, \"Ignored selection: check=source_read_in_flight\")"))
        // Codex review p4 #3: the dropped report also drops the strong caret evidence.
        assertTrue(ignored.indexOf("current.caretOutside = false") in 0 until ignored.indexOf("return"))
        assertFalse(watch.contains("heldSelections"))
        val accepted = body(watch, "private fun accept(").substringAfter("current.text = read.second")
        assertTrue(accepted.contains("current.caretOutside = false"))
        assertTrue(accepted.contains("current.composingOverFix = false"))
        assertTrue(accepted.contains("scheduleSettle(current)"))
        // No notification timeout while a dictionary watch listens, so Android does not replace a pending text event.
        assertTrue(service.contains("notificationTimeout = if (dictionaryEditEvents) 0 else 50"))
    }
}
