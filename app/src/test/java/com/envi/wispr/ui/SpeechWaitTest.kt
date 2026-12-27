package com.envi.wispr.ui

import com.envi.wispr.history.TranscriptEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Harness Contract (#356/#43): the real session owner with fake Android/Binder peers and a synthetic file.
 * Protects bounded processing, one reconnect attempt and rejection of superseded replies. This does not prove
 * microphone capture, real recognition or editor insertion. The rig's one-second file has a 20.5 s bound.
 */
class SpeechWaitTest {
    private val rig = DictationSessionRig()

    @After fun tearDown() = rig.close()

    private fun stopWithTheRequestOpen(audioBytes: Int? = null, tickMs: Long? = null): DictationSessionCoordinator {
        val coordinator = rig.coordinator()
        coordinator.onCreated()
        rig.command(coordinator, DictationSessionService.ACTION_START)
        rig.surface.awaitShown()
        audioBytes?.let { rig.capture.audioFile!!.writeBytes(ByteArray(it)) }
        tickMs?.let { rig.capture.tick(it); rig.capture.settle() }
        rig.command(coordinator, DictationSessionService.ACTION_STOP)
        rig.speech.awaitRequest()
        return coordinator
    }

    private fun theOnlyRow(): TranscriptEntity {
        rig.awaitHistoryIdle()
        assertEquals("one History row", 1, rig.dao.rows.size)
        return rig.dao.rows.values.single()
    }

    /** Row 1: the request never answers; the bound ends the take with its reason, sentence, row status and file delete. MUTATION m1: no bound armed. */
    @Test fun aSpeechRequestThatNeverAnswersEndsAtItsBound() {
        stopWithTheRequestOpen()
        val audio = rig.capture.audioFile!!
        assertEquals("one bound armed for one second of audio", 1, rig.host.postsWithDelay(20_500L))
        rig.host.fireDelayed(20_500L)

        assertEquals(TerminalReason.ASR_PROCESS_UNRESPONSIVE, rig.endings.awaitOne())
        rig.host.awaitStopped()
        assertTrue(rig.host.events.contains("toast:Speech service stopped answering. Try again."))
        assertEquals(TranscriptEntity.STATUS_ASR_ERROR, theOnlyRow().status)
        assertFalse("the take's audio is deleted", audio.exists())
        assertTrue("the binding is released", rig.pipeline.events.contains("unbind"))
    }

    /**
     * Row 2: an answer after the bound publishes nothing and changes nothing, not even the capture file, which the
     * capture process reuses for the next take. MUTATION m2: the late-answer guard removed.
     */
    @Test fun anAnswerAfterTheBoundIsIgnored() {
        stopWithTheRequestOpen()
        val audio = rig.capture.audioFile!!
        rig.host.fireDelayed(20_500L)
        assertEquals(TerminalReason.ASR_PROCESS_UNRESPONSIVE, rig.endings.awaitOne())
        rig.host.awaitStopped()
        assertFalse(audio.exists())
        // The next take records into the same path.
        audio.writeBytes(ByteArray(32_000))

        rig.speech.listener!!.onResult("hello world")
        assertTrue("the next take's recording is untouched", audio.exists())
        assertNull("no polish request for a late answer", rig.polish.listener)
        assertTrue("no insertion", rig.insertion.pastes.isEmpty())
        assertEquals(listOf(TerminalReason.ASR_PROCESS_UNRESPONSIVE), rig.endings.reasons.toList())
        assertEquals(TranscriptEntity.STATUS_ASR_ERROR, theOnlyRow().status)
        // The shared transport now suppresses this callback before it can reach the owner's late-answer log.
        rig.speech.awaitCancellation()
        assertEquals(1, rig.speech.cancellations.size)
    }

    /** Row 3: an answer in time removes the bound; the take completes and a later firing finds nothing. MUTATION m3: no removal on the answer. */
    @Test fun anAnswerInTimeRemovesTheBound() {
        stopWithTheRequestOpen()
        rig.speech.listener!!.onResult("hello world")
        rig.polish.awaitRequest { "log: ${rig.log.lines}; uncaught: ${rig.uncaught}" }
        assertTrue("the bound is gone once the words are here", rig.host.delayed.none { it.first == 20_500L })
        rig.polish.listener!!.onOutcome(rig.polish.outcome("Hello world."))
        assertEquals(TerminalReason.COMPLETED, rig.endings.awaitOne())
        rig.host.awaitStopped()
        assertEquals(listOf(1L to "Hello world."), rig.insertion.pastes.toList())
    }

    /**
     * Row 4: the bound grows with the recording: two minutes of audio get 80 s, not the base, and the take ends when
     * 80 s pass. MUTATION m4: the base alone.
     */
    @Test fun theBoundGrowsWithTheRecording() {
        stopWithTheRequestOpen(audioBytes = 32_000 * 120)
        rig.host.fireDelayed(20_000L)
        assertTrue("nothing ends at the base", rig.endings.reasons.isEmpty())
        rig.host.fireDelayed(80_000L)
        assertEquals(TerminalReason.ASR_PROCESS_UNRESPONSIVE, rig.endings.awaitOne())
    }

    /**
     * Row 6: when the capture clock ran longer than the file says (a short or unreadable file), the clock sets the
     * bound: one minute of ticks over one second of file gets 50 s. MUTATION m6: the file length alone.
     */
    @Test fun theCaptureClockSetsTheBoundWhenItRanLonger() {
        stopWithTheRequestOpen(tickMs = 60_000L)
        rig.host.fireDelayed(20_500L)
        assertTrue("nothing ends at the file's bound", rig.endings.reasons.isEmpty())
        rig.host.fireDelayed(50_000L)
        assertEquals(TerminalReason.ASR_PROCESS_UNRESPONSIVE, rig.endings.awaitOne())
    }

    /**
     * Row 8: a request that throws after the bound already ended the take cleans nothing up a second time: the row
     * keeps its one ending and the next take's recording at the same path is untouched. MUTATION m8: the catch
     * ignores who closed the wait.
     */
    @Test fun aRequestThatThrowsAfterTheBoundChangesNothing() {
        val release = java.util.concurrent.CountDownLatch(1)
        rig.speech.throwWhenReleased = release
        stopWithTheRequestOpen()
        val audio = rig.capture.audioFile!!
        rig.host.fireDelayed(20_500L)
        assertEquals(TerminalReason.ASR_PROCESS_UNRESPONSIVE, rig.endings.awaitOne())
        rig.host.awaitStopped()
        audio.writeBytes(ByteArray(32_000))

        release.countDown()
        rig.log.awaitLine("Speech request threw after the take ended: RemoteException")
        rig.awaitHistoryIdle()
        assertTrue("the next take's recording is untouched", audio.exists())
        assertEquals(listOf(TerminalReason.ASR_PROCESS_UNRESPONSIVE), rig.endings.reasons.toList())
    }

    /** Row 7: a close before the arm refuses it, so a cancel racing the request posts no bound. MUTATION m7: arm ignores an earlier close. */
    @Test fun aCloseBeforeTheArmRefusesIt() {
        val host = rig.host
        val wait = SpeechWait(host)
        assertFalse("nothing was open", wait.close())
        assertFalse("the arm is refused", wait.arm(1_000L) { error("never") })
        assertEquals(0, host.postsWithDelay(20_500L))
    }

    /** Row 5: a cancel while the request is open removes the bound and deletes the file; a later answer is ignored. MUTATION m5: no close on the ending. */
    @Test fun aCancelRemovesTheBoundAndTheLateAnswer() {
        val coordinator = stopWithTheRequestOpen()
        val audio = rig.capture.audioFile!!
        rig.command(coordinator, DictationSessionService.ACTION_CANCEL)
        assertEquals(TerminalReason.CANCELLED_PROCESSING, rig.endings.awaitOne())
        rig.host.awaitStopped()
        assertTrue("the bound is gone", rig.host.delayed.none { it.first == 20_500L })
        assertFalse("the take's audio is deleted", audio.exists())

        rig.speech.listener!!.onResult("hello world")
        assertNull("no polish request after the cancel", rig.polish.listener)
        assertEquals(listOf(TerminalReason.CANCELLED_PROCESSING), rig.endings.reasons.toList())
    }
    /** Harness Contract: same owner/recording survives one helper loss, without duplicate words. */
    @Test fun aDisconnectedRequestIsRetriedWithTheSameRecordingOnce() {
        stopWithTheRequestOpen()
        val original = rig.speech.listener!!
        val audio = rig.capture.audioFile!!
        rig.pipeline.disconnect("speech")
        assertTrue("audio stays available during reconnect", audio.exists())
        assertTrue("no premature ending", rig.endings.reasons.isEmpty())
        original.onResult("superseded words")
        original.onFailure(1, "synthetic failure")
        original.onError("synthetic legacy answer")
        assertTrue("stale answers do not delete the retry input", audio.exists())
        val replacement = DictationSessionRig.FakeSpeech()
        rig.pipeline.reconnectSpeech(replacement)
        val reply = replacement.awaitRequest()
        assertEquals("same file and take id", rig.speech.requests.single(), replacement.requests.single())
        assertEquals("reconnection did not reset the deadline", 1, rig.host.postsWithDelay(20_500L))
        rig.onMain { reply.onResult("hello world") }
        rig.polish.awaitRequest()
        rig.polish.listener!!.onOutcome(rig.polish.outcome("Hello world."))
        assertEquals(TerminalReason.COMPLETED, rig.endings.awaitOne())
        rig.host.awaitStopped()
        assertEquals(listOf(1L to "Hello world."), rig.insertion.pastes.toList())
        assertEquals(listOf(TerminalReason.COMPLETED), rig.endings.reasons.toList())
        assertFalse("audio is removed after acceptance", audio.exists())
    }

    @Test fun aSecondSpeechLossEndsTheTakeInsteadOfRetryingForever() {
        stopWithTheRequestOpen()
        rig.pipeline.disconnect("speech")
        val replacement = DictationSessionRig.FakeSpeech()
        rig.pipeline.reconnectSpeech(replacement)
        replacement.awaitRequest()
        rig.pipeline.disconnect("speech")
        assertEquals(TerminalReason.ASR_PROCESS_DIED, rig.endings.awaitOne())
        rig.host.awaitStopped()
        assertFalse(rig.capture.audioFile!!.exists())
        assertEquals(listOf(TerminalReason.ASR_PROCESS_DIED), rig.endings.reasons.toList())
    }

    @Test fun reconnectDoesNotExtendExpiryAndLateReplacementCannotDeleteANewerFile() {
        stopWithTheRequestOpen()
        rig.pipeline.disconnect("speech")
        val replacement = DictationSessionRig.FakeSpeech()
        rig.pipeline.reconnectSpeech(replacement)
        val late = replacement.awaitRequest()
        assertEquals(1, rig.host.postsWithDelay(20_500L))
        rig.host.fireDelayed(20_500L)
        assertEquals(TerminalReason.ASR_PROCESS_UNRESPONSIVE, rig.endings.awaitOne())
        rig.host.awaitStopped()
        val audio = rig.capture.audioFile!!
        audio.writeBytes(byteArrayOf(5, 6))
        late.onResult("too late")
        late.onFailure(1, "too late")
        assertTrue("the next take's file survives", audio.readBytes().contentEquals(byteArrayOf(5, 6)))
        assertTrue(rig.insertion.pastes.isEmpty())
    }

    @Test fun cancelWhileReconnectingCannotBeRevivedByAConnection() {
        val coordinator = stopWithTheRequestOpen()
        rig.pipeline.disconnect("speech")
        rig.command(coordinator, DictationSessionService.ACTION_CANCEL)
        assertEquals(TerminalReason.CANCELLED_PROCESSING, rig.endings.awaitOne())
        rig.host.awaitStopped()
        val replacement = DictationSessionRig.FakeSpeech()
        rig.pipeline.reconnectSpeech(replacement)
        assertFalse(rig.capture.audioFile!!.exists())
        assertTrue(rig.insertion.pastes.isEmpty())
        assertTrue(replacement.requests.isEmpty())
    }

    @Test fun destructionWhileReconnectingCannotBeRevivedByAConnection() {
        val coordinator = stopWithTheRequestOpen()
        rig.pipeline.disconnect("speech")
        rig.onMain { coordinator.destroy() }
        rig.endings.awaitOne()
        val replacement = DictationSessionRig.FakeSpeech()
        rig.pipeline.reconnectSpeech(replacement)
        assertFalse(rig.capture.audioFile!!.exists())
        assertTrue(rig.insertion.pastes.isEmpty())
        assertTrue(replacement.requests.isEmpty())
    }

    @Test fun anInitiallyAbsentSpeechConnectionCanDeliverAfterConnecting() {
        rig.pipeline.speech = null
        rig.pipeline.connectSpeech = false
        val coordinator = rig.coordinator()
        coordinator.onCreated()
        rig.command(coordinator, DictationSessionService.ACTION_START)
        rig.surface.awaitShown()
        rig.command(coordinator, DictationSessionService.ACTION_STOP)
        rig.log.awaitLine("Waiting for speech service connection")
        val replacement = DictationSessionRig.FakeSpeech()
        rig.pipeline.reconnectSpeech(replacement)
        rig.onMain { replacement.awaitRequest().onResult("hello world") }
        rig.polish.awaitRequest()
        rig.polish.listener!!.onOutcome(rig.polish.outcome("Hello world."))
        assertEquals(TerminalReason.COMPLETED, rig.endings.awaitOne())
        rig.host.awaitStopped()
        assertEquals(1, rig.insertion.pastes.size)
    }

    @Test fun aLateThrowFromTheFirstAttemptDoesNotCloseItsReplacement() {
        val release = java.util.concurrent.CountDownLatch(1)
        rig.speech.throwWhenReleased = release
        stopWithTheRequestOpen()
        rig.pipeline.disconnect("speech")
        val replacement = DictationSessionRig.FakeSpeech()
        rig.pipeline.reconnectSpeech(replacement)
        val reply = replacement.awaitRequest()
        release.countDown()
        rig.log.awaitLine("Speech request threw after the take ended: RemoteException")
        assertTrue(rig.capture.audioFile!!.exists())
        rig.onMain { reply.onResult("hello world") }
        rig.polish.awaitRequest()
        rig.polish.listener!!.onOutcome(rig.polish.outcome("Hello world."))
        assertEquals(TerminalReason.COMPLETED, rig.endings.awaitOne())
        rig.host.awaitStopped()
    }

    @Test fun deadBinderThenPlatformDisconnectConsumesOnlyOneRetry() {
        rig.speech.requestFailure = android.os.DeadObjectException()
        stopWithTheRequestOpen()
        rig.log.awaitLine("Speech request interrupted; waiting for one reconnect attempt")
        rig.pipeline.disconnect("speech")
        val replacement = DictationSessionRig.FakeSpeech()
        rig.pipeline.reconnectSpeech(replacement)
        val reply = replacement.awaitRequest()
        rig.onMain { reply.onResult("hello world") }
        rig.polish.awaitRequest()
        rig.polish.listener!!.onOutcome(rig.polish.outcome("Hello world."))
        assertEquals(TerminalReason.COMPLETED, rig.endings.awaitOne())
        rig.host.awaitStopped()
    }

    @Test fun platformDisconnectThenLateDeadBinderDoesNotConsumeReplacement() {
        val release = java.util.concurrent.CountDownLatch(1)
        rig.speech.throwWhenReleased = release
        rig.speech.requestFailure = android.os.DeadObjectException()
        stopWithTheRequestOpen()
        rig.pipeline.disconnect("speech")
        val replacement = DictationSessionRig.FakeSpeech()
        rig.pipeline.reconnectSpeech(replacement)
        val reply = replacement.awaitRequest()
        release.countDown()
        // A main-queue marker after the actual loss callback proves it cannot end the replacement.
        rig.log.awaitLine("Late speech Binder loss ignored")
        assertTrue(rig.capture.audioFile!!.exists())
        rig.onMain { reply.onResult("hello world") }
        rig.polish.awaitRequest()
        rig.polish.listener!!.onOutcome(rig.polish.outcome("Hello world."))
        assertEquals(TerminalReason.COMPLETED, rig.endings.awaitOne())
        rig.host.awaitStopped()
    }

    @Test fun attemptAdmissionRefusesClosedWaitAndFailedProxy() {
        val wait = SpeechWait(rig.host)
        assertTrue(wait.arm(1_000L) { error("not fired") })
        val original = checkNotNull(wait.claimAttempt { rig.speech })
        assertNull("duplicate connection cannot admit twice", wait.claimAttempt { rig.speech })
        assertEquals(SpeechWait.Loss.RETRYING, wait.disconnected(original))
        assertNull("a dead Binder cannot be reused before the platform callback", wait.claimAttempt { rig.speech })
        assertEquals(SpeechWait.Loss.WAITING, wait.disconnected())
        val next = DictationSessionRig.FakeSpeech()
        val replacement = checkNotNull(wait.claimAttempt { next })
        assertEquals(SpeechWait.Loss.FINISHED, wait.disconnected(original))
        assertFalse(wait.answer(original))
        assertTrue(wait.close())
        assertNull("queued worker cannot admit after cancellation", wait.claimAttempt { next })
        assertFalse(wait.answer(replacement))
    }

    @Test fun aReplacementThrowAfterExpiryCannotDeleteANewerFile() {
        stopWithTheRequestOpen()
        rig.pipeline.disconnect("speech")
        val release = java.util.concurrent.CountDownLatch(1)
        val replacement = DictationSessionRig.FakeSpeech().apply { throwWhenReleased = release }
        rig.pipeline.reconnectSpeech(replacement)
        replacement.awaitRequest()
        rig.host.fireDelayed(20_500L)
        assertEquals(TerminalReason.ASR_PROCESS_UNRESPONSIVE, rig.endings.awaitOne())
        rig.host.awaitStopped()
        val audio = rig.capture.audioFile!!
        audio.writeBytes(byteArrayOf(7, 8))
        release.countDown()
        rig.log.awaitLine("Speech request threw after the take ended: RemoteException")
        assertTrue(audio.readBytes().contentEquals(byteArrayOf(7, 8)))
        assertEquals(listOf(TerminalReason.ASR_PROCESS_UNRESPONSIVE), rig.endings.reasons.toList())
    }

    @Test fun aProxyClearedBeforeWorkerAdmissionCannotBeRequested() {
        val wait = SpeechWait(rig.host)
        assertTrue(wait.arm(1_000L) { error("not fired") })
        var live: SpeechLink? = rig.speech
        // Platform clears the proxy before calling the owner's disconnect, while a worker was queued.
        live = null
        assertEquals(SpeechWait.Loss.WAITING, wait.disconnected())
        assertNull(wait.claimAttempt { live })
        live = DictationSessionRig.FakeSpeech()
        val accepted = checkNotNull(wait.claimAttempt { live })
        assertTrue(wait.answer(accepted))
    }

    @Test fun expiryBeforeWorkerAdmissionCannotBeRevived() {
        val wait = SpeechWait(rig.host)
        var expired = false
        assertTrue(wait.arm(1_000L) { expired = true })
        rig.host.fireDelayed(20_500L)
        assertTrue(expired)
        assertNull(wait.claimAttempt { rig.speech })
    }

    private class Submission(private val cancel: () -> Unit = {}) : SpeechSubmission {
        var submitted = 0
        var cancelled = 0
        override fun submit() { submitted++ }
        override fun cancel() { cancelled++; cancel.invoke() }
    }

    @Test fun anAnsweredWaitKeepsOneTailAndCloseReturnsFalseWithoutCancellingUnderItsLock() {
        val wait = SpeechWait(rig.host)
        val field = SpeechWait::class.java.getDeclaredField("lock").also { it.isAccessible = true }
        val monitor = field.get(wait)
        val submission = Submission { assertFalse("No transport action under the acceptance lock", Thread.holdsLock(monitor)) }
        assertTrue(wait.arm(1_000L) { error("stale expiry") })
        val stale = rig.host.delayed.single { it.first == 20_500L }.second
        val attempt = checkNotNull(wait.claimAttempt { rig.speech })
        assertTrue(wait.attach(attempt, submission))
        assertTrue(wait.answer(attempt))
        assertEquals("An accepted answer must not immediately cancel useful cleanup", 0, submission.cancelled)
        stale.run()
        assertEquals(0, submission.cancelled)
        assertFalse("PCM deletion remains owned by the accepted callback", wait.close())
        assertEquals(1, submission.cancelled)
        assertFalse(wait.close())
        assertEquals(1, submission.cancelled)
    }

    @Test fun aPreparedHandleAttachedAfterCancellationIsCancelledWithoutSubmission() {
        val wait = SpeechWait(rig.host)
        assertTrue(wait.arm(1_000) { error("not fired") })
        val attempt = checkNotNull(wait.claimAttempt { rig.speech })
        assertTrue(wait.close())
        val submission = Submission()
        assertFalse(wait.attach(attempt, submission))
        assertEquals(1, submission.cancelled)
        assertEquals(0, submission.submitted)
    }

    @Test fun aLateOldAttachmentCannotReplaceOrCancelTheReconnectSubmission() {
        val wait = SpeechWait(rig.host)
        assertTrue(wait.arm(1_000) { error("not fired") })
        val old = checkNotNull(wait.claimAttempt { rig.speech })
        assertEquals(SpeechWait.Loss.RETRYING, wait.disconnected(old))
        val replacement = DictationSessionRig.FakeSpeech()
        val current = checkNotNull(wait.claimAttempt { replacement })
        val fresh = Submission()
        val stale = Submission()
        assertTrue(wait.attach(current, fresh))
        assertFalse(wait.attach(old, stale))
        assertEquals(1, stale.cancelled)
        assertEquals(0, fresh.cancelled)
        assertEquals(1, rig.host.postsWithDelay(20_500L))
        assertTrue(wait.close())
        assertEquals(1, fresh.cancelled)
    }

    @Test fun anAlreadyPostedAnswerAfterCancellationCannotTouchANewerRecording() {
        val posted = java.util.concurrent.CopyOnWriteArrayList<Runnable>()
        rig.speech.post = { posted += it }
        val coordinator = stopWithTheRequestOpen()
        rig.speech.listener!!.onResult("already authorized synthetic words")
        assertEquals(1, posted.size)
        rig.command(coordinator, DictationSessionService.ACTION_CANCEL)
        assertEquals(TerminalReason.CANCELLED_PROCESSING, rig.endings.awaitOne())
        rig.host.awaitStopped()
        val nextAudio = rig.capture.audioFile!!
        nextAudio.writeBytes(byteArrayOf(7, 9))
        rig.onMain { posted.single().run() }
        assertTrue(nextAudio.readBytes().contentEquals(byteArrayOf(7, 9)))
        assertTrue(rig.insertion.pastes.isEmpty())
        assertTrue(rig.log.lines.any { it.contains("Speech answer arrived after the request was closed; ignored") })
    }

    @Test fun cancellingDuringPolishClosesTheAnsweredSpeechTailWithoutDeletingAudioAgain() {
        val coordinator = stopWithTheRequestOpen()
        val callback = rig.speech.listener!!
        rig.onMain { callback.onResult("hello world") }
        rig.polish.awaitRequest()
        assertTrue(rig.speech.cancellations.isEmpty())
        assertEquals(1, rig.host.speechHold.count { it.startsWith("used:") })
        val nextAudio = rig.capture.audioFile!!
        nextAudio.writeBytes(byteArrayOf(3, 8))
        rig.command(coordinator, DictationSessionService.ACTION_CANCEL)
        assertEquals(TerminalReason.CANCELLED_PROCESSING, rig.endings.awaitOne())
        rig.host.awaitStopped()
        rig.speech.awaitCancellation(callback)
        assertEquals(1, rig.speech.cancellations.size)
        assertTrue(rig.speech.cancellations.single().second === callback)
        assertTrue(nextAudio.readBytes().contentEquals(byteArrayOf(3, 8)))
        assertEquals(1, rig.host.speechHold.count { it.startsWith("used:") })
        assertTrue(rig.insertion.pastes.isEmpty())
    }

    private fun failureAnswerClosesItsTail(answer: (SpeechListener) -> Unit) {
        stopWithTheRequestOpen()
        val callback = rig.speech.listener!!
        rig.onMain { answer(callback) }
        assertEquals(TerminalReason.ASR_FAILED, rig.endings.awaitOne())
        rig.host.awaitStopped()
        rig.speech.awaitCancellation(callback)
        assertEquals(1, rig.speech.cancellations.size)
        assertTrue(rig.speech.cancellations.single().second === callback)
        assertTrue(rig.host.speechHold.none { it.startsWith("used:") })
    }

    @Test fun anAcceptedLegacyFailureRetainsItsExactTailUntilTeardown() = failureAnswerClosesItsTail { it.onError("synthetic") }

    @Test fun anAcceptedTypedFailureRetainsItsExactTailUntilTeardown() = failureAnswerClosesItsTail {
        it.onFailure(com.envi.wispr.asr.AsrFailureReason.MODEL_NOT_LOADED.code, "synthetic")
    }

    @Test fun anOrdinarySubmissionThrowKeepsOneExactCancellationAndTheExistingFailure() {
        rig.speech.requestFailure = IllegalStateException("synthetic")
        stopWithTheRequestOpen()
        assertEquals(TerminalReason.ASR_CALLBACK_EXCEPTION, rig.endings.awaitOne())
        rig.host.awaitStopped()
        rig.speech.awaitCancellation()
        assertEquals(1, rig.speech.cancellations.size)
        assertTrue(rig.insertion.pastes.isEmpty())
    }

    /** #644: the take asks for the chosen engine and History names the one that answered. MUTATION: write the literal "Parakeet". */
    @Test fun historyNamesTheEngineThatRanNotTheOneAskedFor() {
        rig.preferenceStates.value = rig.preferenceStates.value.copy(speechEngine = com.envi.wispr.asr.SpeechEngine.COHERE_SMALL)
        stopWithTheRequestOpen()
        assertEquals(listOf(com.envi.wispr.asr.SpeechEngine.COHERE_SMALL), rig.speech.engines.toList())
        rig.awaitHistoryIdle()
        assertEquals("the draft names the engine asked for", "Cohere Small", theOnlyRow().speechEngine)
        val facts = com.envi.wispr.asr.SpeechRunFacts.of("parakeet-ultra", "cold", "not_installed", 900, 400, 0, 0)
        rig.onMain { rig.speech.listener!!.onEngineResult("hello there", facts) }
        rig.polish.awaitRequest()
        rig.polish.listener!!.onOutcome(rig.polish.outcome("Hello there."))
        assertEquals(TerminalReason.COMPLETED, rig.endings.awaitOne())
        rig.host.awaitStopped()
        assertEquals("Parakeet", theOnlyRow().speechEngine)
    }

    // ---- F-04: terminal :asr binding death fails fast instead of hanging 20-320 s ----

    /** Product Outcome (F-04): onBindingDied while waiting for reconnect fails immediately with ASR_PROCESS_DIED. */
    @Test fun speechBindingDiedWhileWaitingForReconnectFailsImmediately() {
        stopWithTheRequestOpen()
        val audio = rig.capture.audioFile!!
        rig.pipeline.disconnect("speech")
        assertTrue("still waiting on retry after transient disconnect", rig.endings.reasons.isEmpty())

        rig.pipeline.bindingDied("speech")
        assertEquals(TerminalReason.ASR_PROCESS_DIED, rig.endings.awaitOne())
        rig.host.awaitStopped()
        assertFalse("raw PCM deleted immediately", audio.exists())
        assertTrue("speech deadline cancelled", rig.host.delayed.none { it.first == 20_500L })
        assertEquals(TranscriptEntity.STATUS_ASR_ERROR, theOnlyRow().status)
    }

    private fun withRealProtection(
        targetRig: DictationSessionRig = rig,
        block: (RecordingProtectionOwner) -> Unit,
    ) {
        val dir = java.nio.file.Files.createTempDirectory("speech-wait-protection").toFile()
        try {
            val fakeContext = object : android.content.ContextWrapper(null) {
                override fun getApplicationContext(): android.content.Context = this
                override fun getNoBackupFilesDir(): java.io.File = dir
            }
            block(RecordingProtectionOwner(fakeContext, targetRig.historyWrites, targetRig.saveScope))
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * Product Outcome (#709 AUDIO-P0-2): onBindingDied during Processing Attempt 1 consumes the 1-retry budget
     * via rebindSpeech() instead of killing the take; a second terminal death ends with ASR_PROCESS_DIED without
     * retrying forever.
     */
    @Test fun speechBindingDiedDuringProcessingAttemptOneRebindsOnceAndPreservesRecoveryAudioIfSecondAttemptFails() {
        // Subcase A: Attempt 1 binding dies -> rebinds once -> Attempt 2 delivers transcript.
        withRealProtection { protection ->
            val rebound = java.util.concurrent.CountDownLatch(1)
            rig.pipeline.onSpeechRebind = { rebound.countDown() }
            val coordinator = rig.coordinator(recordingProtection = protection)
            coordinator.onCreated()
            rig.command(coordinator, DictationSessionService.ACTION_START)
            rig.surface.awaitShown()
            val takeId = java.util.UUID.fromString(rig.capture.currentTakeId)
            rig.command(coordinator, DictationSessionService.ACTION_STOP)
            rig.speech.awaitRequest()
            val audio = rig.capture.audioFile!!

            rig.pipeline.bindingDied("speech")
            assertTrue("rebindSpeech invoked on Attempt 1 binding death", rebound.await(10, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(1, rig.pipeline.speechRebindCalls.get())
            assertTrue("take stays open while rebinding", rig.endings.reasons.isEmpty())
            assertTrue("raw PCM retained for retry", audio.exists())
            assertTrue("recovery protection slot stays active", takeId in protection.pendingTakeIds())

            val replacement = DictationSessionRig.FakeSpeech()
            rig.pipeline.reconnectSpeech(replacement)
            val reply = replacement.awaitRequest()
            rig.onMain { reply.onResult("recovered text") }
            rig.polish.awaitRequest().onOutcome(rig.polish.outcome("Recovered text."))
            assertEquals(TerminalReason.COMPLETED, rig.endings.awaitOne())
            rig.host.awaitStopped()
            assertEquals("Recovered text.", theOnlyRow().finalText)
            assertEquals(listOf(1L to "Recovered text."), rig.insertion.pastes.toList())
        }

        // Subcase B: Attempt 1 rebinds once, then Attempt 2 dies -> exhausts immediately without a 2nd rebind.
        val secondRig = DictationSessionRig()
        try {
            withRealProtection(secondRig) { protection ->
                val rebound = java.util.concurrent.CountDownLatch(1)
                secondRig.pipeline.onSpeechRebind = { rebound.countDown() }
                val coordinator = secondRig.coordinator(recordingProtection = protection)
                coordinator.onCreated()
                secondRig.command(coordinator, DictationSessionService.ACTION_START)
                secondRig.surface.awaitShown()
                val takeId = java.util.UUID.fromString(secondRig.capture.currentTakeId)
                secondRig.command(coordinator, DictationSessionService.ACTION_STOP)
                secondRig.speech.awaitRequest()

                secondRig.pipeline.bindingDied("speech")
                assertTrue(rebound.await(10, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(1, secondRig.pipeline.speechRebindCalls.get())
                assertTrue("protection still active after Attempt 1 loss", takeId in protection.pendingTakeIds())

                val replacement = DictationSessionRig.FakeSpeech()
                secondRig.pipeline.reconnectSpeech(replacement)
                replacement.awaitRequest()

                secondRig.pipeline.bindingDied("speech")
                assertEquals(TerminalReason.ASR_PROCESS_DIED, secondRig.endings.awaitOne())
                secondRig.host.awaitStopped()
                assertEquals("never retries a second time", 1, secondRig.pipeline.speechRebindCalls.get())
                assertTrue("speech deadline cancelled", secondRig.host.delayed.none { it.first == 20_500L })
                secondRig.awaitHistoryIdle()
                assertEquals(TranscriptEntity.STATUS_ASR_ERROR, secondRig.dao.rows.values.single().status)
            }
        } finally {
            secondRig.close()
        }
    }

    /**
     * Product Outcome (#709 AUDIO-P0-2): onBindingDied during STOP_GRACE_MS before arm() rebinds on
     * continueAfterEnding and fails fast with zero 20.5 s timer only if rebindSpeech is refused.
     */
    @Test fun speechBindingDiedDuringStopGraceRebindsOnContinueAfterEndingAndFailsOnlyIfRebindRefused() {
        // Subcase A: rebindSpeech succeeds -> transcript "after grace" completes cleanly.
        val gateA = java.util.concurrent.CountDownLatch(1)
        val reboundA = java.util.concurrent.CountDownLatch(1)
        rig.capture.endingGate = gateA
        rig.pipeline.speechRebindResult = true
        rig.pipeline.onSpeechRebind = { reboundA.countDown() }
        val coordinatorA = rig.coordinator()
        coordinatorA.onCreated()
        rig.command(coordinatorA, DictationSessionService.ACTION_START)
        rig.surface.awaitShown()
        rig.command(coordinatorA, DictationSessionService.ACTION_STOP)
        rig.capture.awaitStopRequested()

        rig.pipeline.bindingDied("speech")
        gateA.countDown()
        assertTrue("rebindSpeech ran after capture closed", reboundA.await(10, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(1, rig.pipeline.speechRebindCalls.get())
        val replacement = DictationSessionRig.FakeSpeech()
        rig.pipeline.reconnectSpeech(replacement)
        val reply = replacement.awaitRequest()
        rig.onMain { reply.onResult("after grace") }
        rig.polish.awaitRequest().onOutcome(rig.polish.outcome("After grace."))
        assertEquals(TerminalReason.COMPLETED, rig.endings.awaitOne())
        rig.host.awaitStopped()
        assertEquals("After grace.", theOnlyRow().finalText)

        // Subcase B: rebindSpeech returns false -> fails fast with zero 20.5 s timer ever armed.
        val rigB = DictationSessionRig()
        try {
            val gateB = java.util.concurrent.CountDownLatch(1)
            rigB.capture.endingGate = gateB
            rigB.pipeline.speechRebindResult = false
            val coordinatorB = rigB.coordinator()
            coordinatorB.onCreated()
            rigB.command(coordinatorB, DictationSessionService.ACTION_START)
            rigB.surface.awaitShown()
            val audioB = rigB.capture.audioFile!!
            rigB.command(coordinatorB, DictationSessionService.ACTION_STOP)
            rigB.capture.awaitStopRequested()

            rigB.pipeline.bindingDied("speech")
            gateB.countDown()
            assertEquals(TerminalReason.ASR_PROCESS_DIED, rigB.endings.awaitOne())
            rigB.host.awaitStopped()
            assertEquals(1, rigB.pipeline.speechRebindCalls.get())
            assertFalse("PCM deleted after refused rebind", audioB.exists())
            assertEquals("no 20.5 s timer ever armed", 0, rigB.host.postsWithDelay(20_500L))
            assertTrue(rigB.host.delayed.none { it.first == 20_500L })
            rigB.awaitHistoryIdle()
            assertEquals(TranscriptEntity.STATUS_ASR_ERROR, rigB.dao.rows.values.single().status)
        } finally {
            rigB.close()
        }
    }

    /**
     * Product Outcome (#709 AUDIO-P0-2): onBindingDied while RECORDING keeps live capture and recovery audio
     * alive, defers rebind lazily until Stop, and transcribes the full recording on the fresh `:asr` binding.
     */
    @Test fun speechBindingDiedDuringRecordingKeepsCaptureAndRecoveryAudioAliveAndRebindsOnStop() {
        withRealProtection { protection ->
            val rebound = java.util.concurrent.CountDownLatch(1)
            rig.pipeline.onSpeechRebind = { rebound.countDown() }
            val coordinator = rig.coordinator(recordingProtection = protection)
            coordinator.onCreated()
            rig.command(coordinator, DictationSessionService.ACTION_START)
            rig.surface.awaitShown()
            val takeId = java.util.UUID.fromString(rig.capture.currentTakeId)
            assertTrue("recovery protection slot active while recording", takeId in protection.pendingTakeIds())

            rig.pipeline.bindingDied("speech")
            assertTrue("live capture keeps running", rig.capture.capturing)
            assertEquals("capture was never stopped", 0, rig.capture.events.count { it == "stop" })
            assertTrue("no premature ending committed", rig.endings.reasons.isEmpty())
            assertTrue("recovery protection slot preserved", takeId in protection.pendingTakeIds())
            assertEquals("rebind deferred until Stop", 0, rig.pipeline.speechRebindCalls.get())

            rig.command(coordinator, DictationSessionService.ACTION_STOP)
            assertTrue("rebindSpeech invoked at Stop", rebound.await(10, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(1, rig.pipeline.speechRebindCalls.get())
            val replacement = DictationSessionRig.FakeSpeech()
            rig.pipeline.reconnectSpeech(replacement)
            val reply = replacement.awaitRequest()
            rig.onMain { reply.onResult("hello world") }
            rig.polish.awaitRequest().onOutcome(rig.polish.outcome("Hello world."))
            assertEquals(TerminalReason.COMPLETED, rig.endings.awaitOne())
            rig.host.awaitStopped()
            assertEquals("Hello world.", theOnlyRow().finalText)
            assertEquals(listOf(1L to "Hello world."), rig.insertion.pastes.toList())
        }
    }

    /** Product Outcome (F-04/#365): onBindingDied AFTER speech answered lets healthy polish finish and deliver words. */
    @Test fun speechBindingDiedAfterTranscriptPreservesHealthyPolish() {
        stopWithTheRequestOpen()
        rig.onMain { rig.speech.listener!!.onResult("hello world") }
        val polish = rig.polish.awaitRequest()
        rig.pipeline.bindingDied("speech")
        rig.onMain { polish.onOutcome(rig.polish.outcome("Hello world.")) }
        assertEquals(TerminalReason.COMPLETED, rig.endings.awaitOne())
        rig.host.awaitStopped()
        assertEquals(listOf(1L to "Hello world."), rig.insertion.pastes.toList())
    }

    /** Harness Contract (F-04/AUDIO-P0-2): SpeechWait.bindingDied uses Attempt-1 1-retry budget and rebindFailed exhausts cleanly outside lock. */
    @Test fun speechWaitBindingDiedCoversAllStatesAndCancelsOutsideLock() {
        // State.New -> bindingDied returns WAITING without permanently locking arm (coordinator rebinds at Stop)
        val newWait = SpeechWait(rig.host)
        assertEquals(SpeechWait.Loss.WAITING, newWait.bindingDied())
        assertFalse(newWait.isBindingDead)
        assertTrue(newWait.arm(1_000L) { error("stale") })
        assertTrue(newWait.close())

        // State.New -> rebindFailed marks BindingDead and refuses arm
        val deadBeforeArm = SpeechWait(rig.host)
        assertEquals(SpeechWait.Loss.WAITING, deadBeforeArm.rebindFailed())
        assertTrue(deadBeforeArm.isBindingDead)
        assertFalse(deadBeforeArm.arm(1_000L) { error("must not arm") })
        assertEquals(SpeechWait.Loss.FINISHED, deadBeforeArm.bindingDied())
        assertEquals(SpeechWait.Loss.FINISHED, deadBeforeArm.rebindFailed())
        assertEquals(SpeechWait.Loss.FINISHED, deadBeforeArm.disconnected())
        assertFalse(deadBeforeArm.close())
        assertFalse(deadBeforeArm.isBindingDead)

        // State.Open(slot) Attempt 1 -> cancels submission outside lock, consumes 1-retry budget (RETRYING), then 2nd loss EXHAUSTED
        val openWait = SpeechWait(rig.host)
        val monitor = SpeechWait::class.java.getDeclaredField("lock").also { it.isAccessible = true }.get(openWait)
        val submission = Submission { assertFalse("cancel runs outside lock", Thread.holdsLock(monitor)) }
        assertTrue(openWait.arm(1_000L) { error("stale expiry") })
        val attempt = checkNotNull(openWait.claimAttempt { rig.speech })
        assertTrue(openWait.attach(attempt, submission))
        assertEquals(SpeechWait.Loss.RETRYING, openWait.bindingDied())
        assertEquals(1, submission.cancelled)
        assertNull("dead peer cannot be re-admitted", openWait.claimAttempt { rig.speech })
        val secondSubmission = Submission { assertFalse("cancel runs outside lock", Thread.holdsLock(monitor)) }
        val replacement = DictationSessionRig.FakeSpeech()
        val attempt2 = checkNotNull(openWait.claimAttempt { replacement })
        assertTrue(openWait.attach(attempt2, secondSubmission))
        assertEquals(SpeechWait.Loss.EXHAUSTED, openWait.bindingDied())
        assertEquals(1, secondSubmission.cancelled)
        assertTrue(rig.host.delayed.none { it.first == 20_500L })
        assertEquals(SpeechWait.Loss.FINISHED, openWait.bindingDied())

        // State.Open(null) after disconnect (retry already used) -> bindingDied returns EXHAUSTED
        val retryWait = SpeechWait(rig.host)
        assertTrue(retryWait.arm(1_000L) { error("stale expiry") })
        val first = checkNotNull(retryWait.claimAttempt { rig.speech })
        assertEquals(SpeechWait.Loss.RETRYING, retryWait.disconnected(first))
        assertEquals(SpeechWait.Loss.EXHAUSTED, retryWait.bindingDied())

        // State.Open(null) -> rebindFailed exhausts immediately
        val failedRebindWait = SpeechWait(rig.host)
        assertTrue(failedRebindWait.arm(1_000L) { error("stale expiry") })
        assertEquals(SpeechWait.Loss.RETRYING, failedRebindWait.bindingDied())
        assertEquals(SpeechWait.Loss.EXHAUSTED, failedRebindWait.rebindFailed())
        assertEquals(SpeechWait.Loss.FINISHED, failedRebindWait.rebindFailed())

        // State.Answered -> FINISHED, tail untouched
        val answeredWait = SpeechWait(rig.host)
        val tail = Submission()
        assertTrue(answeredWait.arm(1_000L) { error("stale expiry") })
        val a = checkNotNull(answeredWait.claimAttempt { rig.speech })
        assertTrue(answeredWait.attach(a, tail))
        assertTrue(answeredWait.answer(a))
        assertEquals(SpeechWait.Loss.FINISHED, answeredWait.bindingDied())
        assertEquals(SpeechWait.Loss.FINISHED, answeredWait.rebindFailed())
        assertEquals(0, tail.cancelled)
        assertFalse(answeredWait.close())
        assertEquals(1, tail.cancelled)
    }
}
