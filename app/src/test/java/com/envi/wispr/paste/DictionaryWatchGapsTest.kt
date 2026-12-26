package com.envi.wispr.paste

import android.text.InputType
import com.envi.wispr.dictionary.FinishedEditCandidate
import com.envi.wispr.dictionary.ObservedInsertion
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome + Concurrency/Lifecycle + Samsung Notes Regression + Drift Guard tests for #602
 * (Self-Learning Dictionary watch gaps in Chrome/Brave address bars, DuckDuckGo web boxes, and
 * pre-verification COMMIT restarts).
 *
 * Product Outcome sections verify real production decision functions (`resolveWatchStart`,
 * `observationArmSkipReason`, `selectionFallbackStep`, `selectionSaveStillAgrees`,
 * `shouldApplyDeferredInputFinish`, `InputSessionGate`, `trackRegion`, `FinishedEditCandidate.scan`):
 * when one fails, a user's correction is missed, an incognito/opt-out box or Chrome inline autocomplete
 * suggestion is falsely admitted, an Undo after next-take is falsely saved, or Samsung Notes regresses.
 *
 * Drift Guard section at the bottom explicitly verifies wiring order in `PasteAccessibilityService`,
 * `AccessibilityInsertionRunner`, `EditorInputSession`, and `DictionaryEditWatch` and is not counted as
 * product coverage.
 */
class DictionaryWatchGapsTest {

    private val pkg = "com.example.editor"
    private val otherPkg = "com.other.app"
    private val reader: () -> Pair<Int, String?> = { 0 to "Check wispr today" }

    // ---- Product Outcome: resolveWatchStart & observationArmSkipReason (PASTE, pre-verify COMMIT, Samsung Notes) ----

    @Test
    fun liveCommitArmsActiveWatchForBothOrdinaryAndDelegatedEditors() {
        val ordinary = resolveWatchStart(
            packageName = pkg, delegated = false, liveCommitGeneration = 7L, capturedGeneration = 7L,
            capturedOptsOut = false, writeGeneration = 7L, currentInputStarted = true, livePackage = pkg,
            currentGeneration = 7L, currentEditorInfoValid = true, currentOptsOut = false,
            lastOptOutGeneration = 0L, readCurrentField = reader,
        )
        assertEquals(WatchStart.Live(7L), ordinary)

        val samsungNotes = resolveWatchStart(
            packageName = "com.samsung.android.app.notes", delegated = true, liveCommitGeneration = 9L,
            capturedGeneration = 9L, capturedOptsOut = false, writeGeneration = 9L,
            currentInputStarted = true, livePackage = "com.samsung.android.app.notes", currentGeneration = 9L,
            currentEditorInfoValid = true, currentOptsOut = false, lastOptOutGeneration = 0L, readCurrentField = reader,
        )
        assertEquals(WatchStart.Live(9L), samsungNotes)
    }

    @Test
    fun delegatedSamsungNotesNeverEntersAwaitingBindOnRestartOrPaste() {
        val notesPkg = "com.samsung.android.app.notes"
        // Session finished before verify on delegated editor: must refuse, never enter AwaitingBind.
        assertEquals(
            WatchStart.Refused("no_input_generation"),
            resolveWatchStart(
                packageName = notesPkg, delegated = true, liveCommitGeneration = null, capturedGeneration = 5L,
                capturedOptsOut = false, writeGeneration = 5L, currentInputStarted = false, livePackage = null,
                currentGeneration = 6L, currentEditorInfoValid = false, currentOptsOut = false,
                lastOptOutGeneration = 0L, readCurrentField = null,
            ),
        )
        // Session restarted in same app on delegated editor: must still refuse.
        assertEquals(
            WatchStart.Refused("no_input_generation"),
            resolveWatchStart(
                packageName = notesPkg, delegated = true, liveCommitGeneration = null, capturedGeneration = 5L,
                capturedOptsOut = false, writeGeneration = 5L, currentInputStarted = true, livePackage = notesPkg,
                currentGeneration = 7L, currentEditorInfoValid = true, currentOptsOut = false,
                lastOptOutGeneration = 0L, readCurrentField = reader,
            ),
        )
        // PASTE on delegated editor: must refuse.
        assertEquals(
            WatchStart.Refused("no_input_generation"),
            resolveWatchStart(
                packageName = notesPkg, delegated = true, liveCommitGeneration = null, capturedGeneration = null,
                capturedOptsOut = false, writeGeneration = 5L, currentInputStarted = false, livePackage = null,
                currentGeneration = 5L, currentEditorInfoValid = false, currentOptsOut = false,
                lastOptOutGeneration = 0L, readCurrentField = null,
            ),
        )
        // Existing Samsung Notes reconnect refusal remains false.
        assertFalse(keepsWatchOnInputChange(deciding = false, delegated = true))
    }

    @Test
    fun commitSessionFinishedOrRestartedBeforeVerifyUsesSharedAwaitingBindWithoutAwaitingSession() {
        // Finished before verification (no live session): arms awaiting restart, awaitingSession = false.
        val finished = resolveWatchStart(
            packageName = pkg, delegated = false, liveCommitGeneration = null, capturedGeneration = 10L,
            capturedOptsOut = false, writeGeneration = 10L, currentInputStarted = false, livePackage = null,
            currentGeneration = 11L, currentEditorInfoValid = false, currentOptsOut = false,
            lastOptOutGeneration = 0L, readCurrentField = null,
        )
        assertEquals(WatchStart.AwaitingBind(awaitingSession = false, currentStart = null), finished)

        // Already restarted in same package before verification: carries PendingSessionStart to tie + focus proof.
        val restarted = resolveWatchStart(
            packageName = pkg, delegated = false, liveCommitGeneration = null, capturedGeneration = 10L,
            capturedOptsOut = false, writeGeneration = 10L, currentInputStarted = true, livePackage = pkg,
            currentGeneration = 12L, currentEditorInfoValid = true, currentOptsOut = false,
            lastOptOutGeneration = 0L, readCurrentField = reader,
        )
        val bind = restarted as? WatchStart.AwaitingBind
        assertNotNull(bind)
        assertFalse(bind!!.awaitingSession)
        assertEquals(12L, bind.currentStart?.generation)
        assertEquals(0 to "Check wispr today", bind.currentStart?.readField?.invoke())
    }

    @Test
    fun nodeVerifiedPasteArmsWithAwaitingSessionBarrierAndRefusesUnverifiedPaste() {
        // DuckDuckGo web box: PASTE verified by Evidence.NODE with no input session live.
        assertNull(
            observationArmSkipReason(
                route = InsertionRoute.PASTE, evidence = InsertionAttempt.Evidence.NODE,
                hasCommitSession = false, hasObservation = true, observationRejection = null,
            ),
        )
        val pasteNoSession = resolveWatchStart(
            packageName = "com.duckduckgo.mobile.android", delegated = false, liveCommitGeneration = null,
            capturedGeneration = null, capturedOptsOut = false, writeGeneration = 4L,
            currentInputStarted = false, livePackage = null, currentGeneration = 4L,
            currentEditorInfoValid = false, currentOptsOut = false, lastOptOutGeneration = 0L, readCurrentField = null,
        )
        assertEquals(WatchStart.AwaitingBind(awaitingSession = true, currentStart = null), pasteNoSession)

        // PASTE when a same-package non-opt-out session is already live: still starts awaitingSession = true and replays start.
        val pasteWithSession = resolveWatchStart(
            packageName = "com.duckduckgo.mobile.android", delegated = false, liveCommitGeneration = null,
            capturedGeneration = null, capturedOptsOut = false, writeGeneration = 4L,
            currentInputStarted = true, livePackage = "com.duckduckgo.mobile.android", currentGeneration = 6L,
            currentEditorInfoValid = true, currentOptsOut = false, lastOptOutGeneration = 0L, readCurrentField = reader,
        ) as WatchStart.AwaitingBind
        assertTrue(pasteWithSession.awaitingSession)
        assertEquals(6L, pasteWithSession.currentStart?.generation)

        // PASTE without Evidence.NODE (UNREADABLE / SURROUNDING / COMMIT_TRUSTED) must refuse.
        for (badEvidence in listOf(
            InsertionAttempt.Evidence.NONE,
            InsertionAttempt.Evidence.UNREADABLE,
            InsertionAttempt.Evidence.SURROUNDING,
            InsertionAttempt.Evidence.COMMIT_TRUSTED,
        )) {
            val reason = observationArmSkipReason(
                route = InsertionRoute.PASTE, evidence = badEvidence,
                hasCommitSession = false, hasObservation = true, observationRejection = null,
            )
            assertEquals("paste_not_node_verified evidence=$badEvidence", reason)
        }
        // COMMIT without a captured session still refuses.
        assertEquals(
            "no_verified_commit_session",
            observationArmSkipReason(
                route = InsertionRoute.COMMIT, evidence = InsertionAttempt.Evidence.NODE,
                hasCommitSession = false, hasObservation = true, observationRejection = null,
            ),
        )
        // Missing observation still refuses with the rejection reason.
        assertEquals(
            "no_observation reason=inserted_text_ambiguous evidence=NODE",
            observationArmSkipReason(
                route = InsertionRoute.PASTE, evidence = InsertionAttempt.Evidence.NODE,
                hasCommitSession = false, hasObservation = false, observationRejection = "inserted_text_ambiguous",
            ),
        )
    }

    @Test
    fun optOutOfLearningAndOtherAppSessionsAlwaysRefuseAcrossBothCommitAndPaste() {
        // COMMIT whose captured session opted out of personalized learning.
        assertEquals(
            WatchStart.Refused("input_opts_out_of_learning"),
            resolveWatchStart(
                packageName = pkg, delegated = false, liveCommitGeneration = null, capturedGeneration = 10L,
                capturedOptsOut = true, writeGeneration = 10L, currentInputStarted = false, livePackage = null,
                currentGeneration = 11L, currentEditorInfoValid = false, currentOptsOut = false,
                lastOptOutGeneration = 10L, readCurrentField = null,
            ),
        )
        // Opt-out start occurred between write and verification (COMMIT and PASTE).
        for (capturedGen in listOf(10L, null)) {
            assertEquals(
                WatchStart.Refused("input_opts_out_of_learning"),
                resolveWatchStart(
                    packageName = pkg, delegated = false, liveCommitGeneration = null, capturedGeneration = capturedGen,
                    capturedOptsOut = false, writeGeneration = 10L, currentInputStarted = false, livePackage = null,
                    currentGeneration = 12L, currentEditorInfoValid = false, currentOptsOut = false,
                    lastOptOutGeneration = 11L, readCurrentField = null,
                ),
            )
        }
        // Current live same-package session opted out or has invalid/mismatched EditorInfo.
        for (pair in listOf(true to true, false to false)) {
            assertEquals(
                WatchStart.Refused("input_opts_out_of_learning"),
                resolveWatchStart(
                    packageName = pkg, delegated = false, liveCommitGeneration = null, capturedGeneration = null,
                    capturedOptsOut = false, writeGeneration = 4L, currentInputStarted = true, livePackage = pkg,
                    currentGeneration = 6L, currentEditorInfoValid = pair.first, currentOptsOut = pair.second,
                    lastOptOutGeneration = 0L, readCurrentField = reader,
                ),
            )
        }
        // Live session in another package (user switched apps before verification).
        for (capturedGen in listOf(10L, null)) {
            assertEquals(
                WatchStart.Refused("input_session_in_other_app"),
                resolveWatchStart(
                    packageName = pkg, delegated = false, liveCommitGeneration = null, capturedGeneration = capturedGen,
                    capturedOptsOut = false, writeGeneration = 10L, currentInputStarted = true, livePackage = otherPkg,
                    currentGeneration = 12L, currentEditorInfoValid = true, currentOptsOut = false,
                    lastOptOutGeneration = 0L, readCurrentField = reader,
                ),
            )
        }
    }

    // ---- Product Outcome: Chrome/Brave address-bar selection-snapshot fallback ----

    @Test
    fun chromeUrlBarCoalescedSelectionReadsProduceExactCorrectionCandidate() {
        val dictated = "Check wispr today"
        val insertion = ObservedInsertion(dictated, 0, dictated.length)
        var currentText = dictated
        var region = DictatedRegion(0, dictated.length)

        // Replay the Android 17 Chrome url_bar trace (with both single-char and coalesced multi-char reads).
        val snapshots = listOf(
            SelectionNodeRead.CollapsedText("Check wispr today", 11), // cursor move only -> Ignore
            SelectionNodeRead.CollapsedText("Check wis today", 9),    // coalesced 2-char delete
            SelectionNodeRead.CollapsedText("Check  today", 6),       // remaining deletes
            SelectionNodeRead.CollapsedText("Check whis today", 10),  // coalesced 4-char type
            SelectionNodeRead.CollapsedText("Check whisper today", 13),
        )
        var applied = 0
        for (snap in snapshots) {
            when (val action = step(read = snap, currentText = currentText)) {
                is SelectionReadAction.Apply -> {
                    applied++
                    region = trackRegion(currentText, action.after, null, region)
                    currentText = action.after
                }
                SelectionReadAction.Ignore -> assertEquals(dictated, snap.text)
                is SelectionReadAction.Cancel -> throw AssertionError("unexpected cancel: ${action.reason}")
            }
        }
        assertEquals(4, applied)
        val fix = checkNotNull(FinishedEditCandidate.from(insertion, currentText, region.start, region.end))
        assertEquals("wispr", fix.original)
        assertEquals("whisper", fix.replacement)
        assertEquals("whisper", currentText.substring(fix.start, fix.end))
    }

    @Test
    fun highlightedInlineAutocompleteIsRefusedBothByRangeCancellationAndSnapshotValidation() {
        // 1. Pending collapsed-caret read superseded by a range selection (inline autocomplete highlight): ignored.
        assertEquals(
            SelectionReadAction.Ignore,
            step(
                selectionIsRange = true,
                read = SelectionNodeRead.CollapsedText("Check whisper.com", 13),
                currentText = "Check wispr",
            ),
        )
        // 2. In-flight read started before a range selection bumped selectionSequence: discarded even if caret collapsed again.
        assertEquals(
            SelectionReadAction.Ignore,
            step(
                sequenceMatches = false,
                read = SelectionNodeRead.CollapsedText("Check whisper.com", 13),
                currentText = "Check wispr",
            ),
        )
        // 3. Refreshed node snapshot itself reports a range or unknown selection (selStart != selEnd or < 0): ignored.
        assertEquals(
            SelectionReadAction.Ignore,
            step(read = SelectionNodeRead.RangeOrUnknown, currentText = "Check wispr"),
        )
    }

    @Test
    fun chromeClearButtonProtectedFieldAndOverLimitCancelWithoutTreatingClearAsSend() {
        // Chrome's X clear button reports hint or empty text: must cancel field_cleared_before_fix, never finishSend.
        assertEquals(
            SelectionReadAction.Cancel("field_cleared_before_fix"),
            step(read = SelectionNodeRead.ShowingHint, currentText = "Check whisper today"),
        )
        assertEquals(
            SelectionReadAction.Cancel("field_cleared_before_fix"),
            step(read = SelectionNodeRead.CollapsedText("", 0), currentText = "Check whisper today"),
        )
        // Protected field cancels immediately.
        assertEquals(
            SelectionReadAction.Cancel("protected_field"),
            step(read = SelectionNodeRead.Protected, currentText = "Check whisper today"),
        )
        // Over-limit text cancels.
        val huge = "a".repeat(FinishedEditCandidate.MAX_FIELD_CHARS + 1)
        assertEquals(
            SelectionReadAction.Cancel("field_over_limit"),
            step(read = SelectionNodeRead.CollapsedText(huge, huge.length), currentText = "Check wispr"),
        )
        // Lost target or expired deadline cancels.
        assertEquals(
            SelectionReadAction.Cancel("target_not_current"),
            step(targetCurrent = false, read = SelectionNodeRead.CollapsedText("Check whisper", 13), currentText = "Check wispr"),
        )
        assertEquals(
            SelectionReadAction.Cancel("deadline_passed"),
            step(expired = true, read = SelectionNodeRead.CollapsedText("Check whisper", 13), currentText = "Check wispr"),
        )
    }

    @Test
    fun normalAppsWithTextEventsQueuedEventsOrAwaitingSessionSuppressSelectionFallback() {
        val edit = SelectionNodeRead.CollapsedText("Check whisper today", 13)
        // Normal app already delivered TYPE_VIEW_TEXT_CHANGED.
        assertEquals(SelectionReadAction.Ignore, step(sawTextEvent = true, read = edit, currentText = "Check wispr today"))
        // Real TYPE_VIEW_TEXT_CHANGED arrived while selectionRead was in flight: yield so queued event keeps exact beforeText.
        assertEquals(SelectionReadAction.Ignore, step(queuedEventsEmpty = false, read = edit, currentText = "Check wispr today"))
        // PASTE watch still awaiting non-opt-out session bind.
        assertEquals(SelectionReadAction.Ignore, step(awaitingSession = true, read = edit, currentText = "Check wispr today"))
        // Generation moved on.
        assertEquals(SelectionReadAction.Ignore, step(generationMatches = false, read = edit, currentText = "Check wispr today"))
    }

    @Test
    fun selectionSnapshotSaveCheckRefusesUndoEmptyHintProtectedAndRefreshFailure() {
        val known = "Check whisper today"
        assertTrue(selectionSaveStillAgrees(refreshed = true, protectedField = false, showingHint = false, rawText = known, known = known))
        // Gmail-style NBSP folding still matches.
        assertTrue(selectionSaveStillAgrees(refreshed = true, protectedField = false, showingHint = false, rawText = "Check\u00a0whisper today", known = known))
        // User undid the correction (or next dictation / omnibox navigation changed the field) while judge was pending.
        assertFalse(selectionSaveStillAgrees(refreshed = true, protectedField = false, showingHint = false, rawText = "Check wispr today", known = known))
        assertFalse(selectionSaveStillAgrees(refreshed = true, protectedField = false, showingHint = false, rawText = "https://www.google.com/search?q=check", known = known))
        // Empty field, hint, protected field, or failed refresh never saves.
        assertFalse(selectionSaveStillAgrees(refreshed = true, protectedField = false, showingHint = false, rawText = "", known = known))
        assertFalse(selectionSaveStillAgrees(refreshed = true, protectedField = false, showingHint = true, rawText = known, known = known))
        assertFalse(selectionSaveStillAgrees(refreshed = true, protectedField = true, showingHint = false, rawText = known, known = known))
        assertFalse(selectionSaveStillAgrees(refreshed = false, protectedField = false, showingHint = false, rawText = known, known = known))
    }

    // ---- Product Outcome Concurrency & Lifecycle: deferred inputFinished flush & InputSessionGate races ----

    @Test
    fun deferredInputFinishDrainsFinalCharacterReadBeforeTransitioningToNoInput() {
        // Codex Plan R2 P2 lifecycle test: user types final 's' of "WisprEyes", immediately dismisses keyboard
        // while the flushed selection read is still running on a worker thread. Generation MUST remain live until
        // the read delivers so the final character reaches the candidate before inputGeneration becomes NO_INPUT.
        val dictated = "I use Visprize today"
        val insertion = ObservedInsertion(dictated, 0, dictated.length)
        val liveGen = 13L
        val currentGeneration = AtomicLong(liveGen)
        val workerStarted = CountDownLatch(1)
        val releaseWorker = CountDownLatch(1)
        val readDone = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        val produced = AtomicReference<FinishedEditCandidate?>()

        try {
            var currentText = "I use WisprEye today" // penultimate keystroke already applied
            var region = trackRegion(dictated, currentText, null, DictatedRegion(0, dictated.length))

            // 1. Flushed final-character selection read starts on worker while liveGen == 13.
            val capturedGen = currentGeneration.get()
            worker.execute {
                workerStarted.countDown()
                assertTrue(releaseWorker.await(5, TimeUnit.SECONDS))
                val read = SelectionNodeRead.CollapsedText("I use WisprEyes today", 15)
                // Main delivery sees generation STILL equal to liveGen (deferred inputFinished did not clear it yet).
                val action = step(
                    generationMatches = capturedGen == currentGeneration.get(),
                    read = read,
                    currentText = currentText,
                )
                assertTrue("Final character read must apply before finish transition, got $action", action is SelectionReadAction.Apply)
                val applied = action as SelectionReadAction.Apply
                region = trackRegion(currentText, applied.after, null, region)
                currentText = applied.after
                produced.set(FinishedEditCandidate.from(insertion, currentText, region.start, region.end))
                // Now drained: deferred inputFinished still owns liveGen and transitions to WATCH_NO_INPUT.
                assertTrue(shouldApplyDeferredInputFinish(sameWatch = true, deciding = false, currentGeneration = currentGeneration.get(), liveGeneration = liveGen, pendingGeneration = null))
                currentGeneration.set(WATCH_NO_INPUT)
                readDone.countDown()
            }

            // 2. Keyboard finishes BEFORE the worker read returns: generation stays liveGen while draining.
            assertTrue(workerStarted.await(5, TimeUnit.SECONDS))
            assertEquals(liveGen, currentGeneration.get())
            releaseWorker.countDown()
            assertTrue(readDone.await(5, TimeUnit.SECONDS))

            val fix = checkNotNull(produced.get())
            assertEquals("Visprize", fix.original)
            assertEquals("WisprEyes", fix.replacement)
            assertEquals(WATCH_NO_INPUT, currentGeneration.get())

            // Control: if a superseding onStartInput moved generation or set pendingGeneration while draining,
            // the deferred inputFinished MUST NOT clobber it.
            assertFalse(shouldApplyDeferredInputFinish(sameWatch = true, deciding = false, currentGeneration = WATCH_NO_INPUT, liveGeneration = liveGen, pendingGeneration = 14L))
            assertFalse(shouldApplyDeferredInputFinish(sameWatch = true, deciding = true, currentGeneration = liveGen, liveGeneration = liveGen, pendingGeneration = null))
            assertFalse(shouldApplyDeferredInputFinish(sameWatch = false, deciding = false, currentGeneration = liveGen, liveGeneration = liveGen, pendingGeneration = null))
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun inputSessionGateAndOptOutGenerationStayConsistentAcrossStartFinishOptOutSequence() {
        val gate = InputSessionGate()
        var lastOptOutGen = 0L
        val textType = InputType.TYPE_CLASS_TEXT

        gate.onStart(pkg, textType)
        val commitGen = gate.generation
        // Session finishes between commit and verify (no opt-out).
        gate.onFinish {}
        assertEquals(
            WatchStart.AwaitingBind(awaitingSession = false, currentStart = null),
            resolveWatchStart(
                packageName = pkg, delegated = false, liveCommitGeneration = null, capturedGeneration = commitGen,
                capturedOptsOut = false, writeGeneration = commitGen, currentInputStarted = false,
                livePackage = gate.livePackage, currentGeneration = gate.generation,
                currentEditorInfoValid = false, currentOptsOut = false, lastOptOutGeneration = lastOptOutGen,
                readCurrentField = null,
            ),
        )
        // Then an opt-out session starts and finishes before verify: opt-out floor catches it.
        gate.onStart(pkg, textType)
        lastOptOutGen = gate.generation
        gate.onFinish {}
        assertEquals(
            WatchStart.Refused("input_opts_out_of_learning"),
            resolveWatchStart(
                packageName = pkg, delegated = false, liveCommitGeneration = null, capturedGeneration = commitGen,
                capturedOptsOut = false, writeGeneration = commitGen, currentInputStarted = false,
                livePackage = gate.livePackage, currentGeneration = gate.generation,
                currentEditorInfoValid = false, currentOptsOut = false, lastOptOutGeneration = lastOptOutGen,
                readCurrentField = null,
            ),
        )
    }

    // ---- Drift Guard: wiring order in PasteAccessibilityService, Runner, EditorInputSession, DictionaryEditWatch ----

    @Test
    fun driftGuardWiringPreservesPrivacyBoundariesDeferredFinishAndStrictBrowserSaveCheck() {
        val watch = File("src/main/java/com/envi/wispr/paste/DictionaryEditWatch.kt").readText()
        val service = File("src/main/java/com/envi/wispr/paste/PasteAccessibilityService.kt").readText()
        val runner = File("src/main/java/com/envi/wispr/paste/AccessibilityInsertionRunner.kt").readText()
        val session = File("src/main/java/com/envi/wispr/paste/EditorInputSession.kt").readText()

        fun body(source: String, start: String) = source.substringAfter(start).substringBefore("\n    }\n")

        // 1. PASTE awaitingSession barrier runs BEFORE isFoldedNoOp in onTextChanged (zero event text read on main).
        val onText = body(watch, "fun onTextChanged(")
        assertTrue(onText.indexOf("if (current.awaitingSession) { handleAwaitingSessionTextEvent(current, event); return }") in 0 until onText.indexOf("if (isFoldedNoOp("))

        // 2. Range selection cancels pending selectionRead and bumps selectionSequence BEFORE sourceReadInFlight check.
        val onSel = body(watch, "fun onSelection(")
        assertTrue(onSel.indexOf("current.selectionIsRange = true; current.selectionSequence++; cancelSelectionRead(current)") in 0 until onSel.indexOf("if (sourceReadInFlight)"))

        // 3. editorStillAgrees checks usedSelectionRead AHEAD OF sent / NEXT_TAKE / endedByNextTake shortcuts,
        //    and stillWanted returns early for usedSelectionRead AHEAD OF clearSeen and current.sent fallback.
        val agrees = body(watch, "private fun editorStillAgrees(")
        assertTrue(agrees.indexOf("if (current.usedSelectionRead)") in 0 until agrees.indexOf("if (current.sent || current.signal?.trigger == NEXT_TAKE || current.endedByNextTake) return true"))
        val claim = body(watch, "private fun finish(").substringAfter("stillWanted = stillWanted@{")
        assertTrue(claim.indexOf("if (current.usedSelectionRead) return@stillWanted clearOk() && standing() && editorAgrees") in 0 until claim.indexOf("current.clearSeen.await()"))

        // 4. inputFinished flushes pending selectionRead through whenDrained BEFORE transitioning to NO_INPUT.
        val finished = body(watch, "fun inputFinished(")
        assertTrue(finished.contains("if (liveGen != NO_INPUT && flushSelectionRead(current))"))
        assertTrue(finished.contains("shouldApplyDeferredInputFinish("))

        // 5. cancel() removes selectionRead callbacks (no-idle-cost) and clears queuedEvents.
        val cancel = body(watch, "fun cancel(")
        assertTrue(cancel.contains("cancelSelectionRead(current)"))

        // 6. PasteAccessibilityService dispatches exhaustively on WatchStart (no else) and passes target.eventHost != null.
        val arm = body(service, "private fun armDictionaryWatch(")
        assertTrue(arm.contains("session.observationStart(packageName, target.eventHost != null, captured, startGeneration)"))
        assertTrue(arm.contains("is WatchStart.Live ->"))
        assertTrue(arm.contains("is WatchStart.AwaitingBind ->"))
        assertTrue(arm.contains("is WatchStart.Refused ->"))
        assertFalse(arm.contains("else ->"))

        // 7. EditorInputSession.capture records optsOutOfLearning fail-closed and onStartInput tracks lastOptOutGeneration.
        assertTrue(body(session, "fun capture():").contains("currentInputEditorInfo?.let(::optsOutOfLearning) ?: true"))
        assertTrue(body(session, "override fun onStartInput(").contains("if (optsOutOfLearning(attribute)) lastOptOutGeneration = generation"))

        // 8. AccessibilityInsertionRunner uses observationArmSkipReason and captures startGeneration at requestInsertion.
        assertTrue(runner.contains("observationArmSkipReason(tick.route, attempt.evidence, verifiedSession != null, observed != null, attempt.observationRejection)"))
        assertTrue(body(runner, "fun requestInsertion(").contains("startGeneration = inputSession()?.generation ?: 0L"))
    }

    private fun step(
        watchActive: Boolean = true,
        targetCurrent: Boolean = true,
        sawTextEvent: Boolean = false,
        queuedEventsEmpty: Boolean = true,
        awaitingSession: Boolean = false,
        selectionIsRange: Boolean = false,
        generationMatches: Boolean = true,
        sequenceMatches: Boolean = true,
        expired: Boolean = false,
        read: SelectionNodeRead,
        currentText: String,
        maxFieldChars: Int = FinishedEditCandidate.MAX_FIELD_CHARS,
    ): SelectionReadAction = selectionFallbackStep(
        watchActive = watchActive, targetCurrent = targetCurrent, sawTextEvent = sawTextEvent,
        queuedEventsEmpty = queuedEventsEmpty, awaitingSession = awaitingSession,
        selectionIsRange = selectionIsRange, generationMatches = generationMatches,
        sequenceMatches = sequenceMatches, expired = expired, read = read,
        currentText = currentText, maxFieldChars = maxFieldChars,
    )
}
