package com.envi.wispr.audio

import com.envi.wispr.ui.SessionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Drift guards on the wiring between capture and the detector.
 *
 * Source-level because the subject is an Android `Service` bound across a process boundary, and because
 * most of what matters here is the ABSENCE of something: no binder call on the capture thread, no
 * unbounded wait, no unbind that Android could reconnect through.
 */
class SilenceStopWiringTest {

    private val service = File("src/main/java/com/envi/wispr/audio/AudioCaptureService.kt").readText()
    /** Since #188 the ring, the staging, the feeder and the detector binding are one owner per take. */
    private val feed = File("src/main/java/com/envi/wispr/audio/DetectorFeed.kt").readText()
    private val aidl = File("src/main/aidl/com/envi/wispr/audio/IAudioCaptureService.aidl").readText()
    private val manifest = File("src/main/AndroidManifest.xml").readText()

    private fun bodyOf(signature: String): String {
        val start = service.indexOf(signature)
        assertTrue("$signature must exist", start >= 0)
        val end = service.indexOf("\n    private fun ", start + 1)
        return service.substring(start, if (end > start) end else service.length)
    }

    /** One member of the feed, whose members each carry a KDoc and are mostly public. */
    private fun feedBody(signature: String): String {
        val start = feed.indexOf(signature)
        assertTrue("$signature must exist in DetectorFeed", start >= 0)
        val end = listOf("\n    /**", "\n    private fun ", "\n    fun ")
            .map { feed.indexOf(it, start + 1) }.filter { it > start }.minOrNull() ?: feed.length
        return feed.substring(start, end)
    }

    @Test
    fun startCaptureIsStillTheFirstTransactionAndNothingWasReordered() {
        // Append-only (architecture-rules.md RULE: aidl-is-append-only): an older installed test APK calls these
        // methods through the app's own generated classes (#330), so the order and names stay as they are.
        val order = Regex("^\\s*(?:boolean|void|int|float\\[]|float|long|String|byte\\[])\\s+(\\w+)\\(", RegexOption.MULTILINE)
            .findAll(aidl).map { it.groupValues[1] }.toList()
        assertEquals(
            listOf(
                "startCapture", "stopCapture", "isCapturing", "getTerminalReason", "getCurrentAmplitude",
                "getAudioFilePath", "getElapsedMs", "getMaxDurationMs", "waitForFileReady", "getAudioData",
                // Transaction 13, getSpectrumBands, is float[]; read since #220 so every transaction is pinned.
                "startCaptureWithSilenceStop", "getSilenceStopStatus", "getSpectrumBands",
                "startCaptureWithInputDevice", "getEffectiveInputDevice", "getInputRouteKind",
                "getInputRouteReason", "getLastStartFailure",
                // 2026-09-18, the live gate and the earbud hold (#26): appended, never inserted.
                "startCaptureWithInputDeviceHeld", "getLiveState", "getLiveAfterMs", "finishTake",
                // 2026-09-20, the take id and the peak (#176): appended, never inserted.
                "startCaptureForTake", "getTakePeakAmplitude",
                // 2026-09-21, the pushed picture (#187): appended, never inserted.
                "registerSpectrumListener", "unregisterSpectrumListener",
                // 2026-09-21, the pushed take events (#115): appended, never inserted.
                "registerTakeListener", "unregisterTakeListener",
            ),
            order,
        )
    }

    @Test
    fun theOldStartMeansExactlyWhatItMeantBefore() {
        assertTrue(
            "startCapture must be the no-auto-stop case of the new one, not a second implementation",
            File("src/main/java/com/envi/wispr/audio/CaptureBinderAdapters.kt").readText().contains("override fun startCapture(): Boolean = ops.startLegacy(autoStopOnSilence = false, pauseSeconds = 0f, pick = InputDevicePick.Auto, keepEarbudsReady = false)"),
        )
        assertTrue("and the legacy start is the same startRecording", service.contains("startRecording(autoStopOnSilence, pauseSeconds, pick, keepEarbudsReady, takeId = \"\")"))
    }

    @Test
    fun theCaptureThreadNeverCallsTheDetector() {
        // The capture thread may not block, allocate, log on the hot path, or make a binder call. It
        // copies into a slot it already owns and moves on.
        val loop = bodyOf("private fun captureLoop(")
        val offer = feedBody("fun offer(buffer: ByteArray, bytesRead: Int, position: Long)")
        assertTrue("the capture thread hands every read to the feed", loop.contains("active.detector.offer(buffer, bytesRead, position)"))
        listOf(loop, offer).forEach { body ->
            assertFalse("no binder call on the capture thread", body.contains("vadService"))
            assertFalse("no bind on the capture thread", body.contains("bindService"))
            assertFalse("no waiting on the capture thread", body.contains("Thread.sleep"))
            assertFalse("no allocation on the capture thread", body.contains("ByteArray("))
        }
        assertTrue("it hands blocks to the ring", offer.contains("ring.offer("))
    }

    @Test
    fun aFullRingGivesUpOnAutoStopRatherThanResumingAcrossAGap() {
        // Resuming after dropped audio breaks the model's recurrent continuity, so speech that resumed
        // inside the gap could read as silence. The flag is what the feeder actually reads: setting a
        // status the feeder never checks would look like giving up while still processing stale blocks.
        val offer = feedBody("fun offer(buffer: ByteArray, bytesRead: Int, position: Long)")
        assertTrue(offer.contains("if (!ring.offer(pending, READ_BLOCK_BYTES, pendingPosition)) {"))
        assertTrue("the flag the feeder reads, set without allocating or publishing on the capture thread", offer.contains("detectorAbandoned.set(true)") && !offer.contains("abandon()"))
        assertTrue("and it stops feeding immediately", offer.contains("if (detectorAbandoned.get()) return"))

        val feeder = feedBody("private fun feederLoop(")
        assertTrue("the feeder checks the flag and publishes abandon status off the capture thread", feeder.contains("detectorAbandoned.get()") && feeder.contains("abandon()"))
        assertTrue("after every remote call, because a gap can open while one is in flight",
            feeder.contains("if (shouldStop()) return"))
    }

    @Test
    fun everyBindingFailureIsHandledAndTheDeadOnesUnbind() {
        // Android reconnects a disconnected binding on its own. Unbinding explicitly is what stops it
        // reconnecting into a take that already gave up on the detector.
        listOf("onServiceConnected", "onServiceDisconnected", "onNullBinding", "onBindingDied")
            .forEach { assertTrue("$it must be handled", feed.contains("override fun $it(")) }

        val disconnected = feed.substringAfter("override fun onServiceDisconnected(").substringBefore("}")
        val died = feed.substringAfter("override fun onBindingDied(").substringBefore("}")
        val nulled = feed.substringAfter("override fun onNullBinding(").substringBefore("}")
        assertTrue("a disconnected binding unbinds because abandon is terminal for this take", disconnected.contains("unbindVad()"))
        assertTrue("a dead binding unbinds", died.contains("unbindVad()"))
        assertTrue("a null binding unbinds", nulled.contains("unbindVad()"))
    }

    @Test
    fun aCallbackFromAFinishedTakeCannotTouchTheOneRunningNow() {
        // The connection is built per take and closes over it, so a late callback has something to
        // compare against. A service-wide connection has nothing, and would clear the live take's
        // status or unbind its detector.
        assertTrue(feed.contains("private fun connectionFor(isCurrent: () -> Boolean)"))
        val connected = feed.substringAfter("override fun onServiceConnected(").substringBefore("override fun onServiceDisconnected(")
        assertTrue("a late connection refuses and unbinds", connected.contains("if (!isCurrent())"))
        assertTrue(connected.contains("unbindVad()"))
        assertTrue("and the identity it asks is the service's own take check",
            bodyOf("private fun startRecording(").contains("isCurrent = { session === newSession },"))
    }

    @Test
    fun captureTeardownNeverWaitsForTheDetector() {
        // The user is waiting for words that are already recorded. Interrupting a stalled binder call
        // does not unblock it, so any join here would charge the user for the detector's problem.
        val release = bodyOf("private fun releaseSession(")
        assertFalse("no join of any kind on the teardown path", release.contains(".join("))
        assertTrue("the file closes first", release.indexOf("closeResources(active, keepRoute = holding)") < release.indexOf("active.detector.close(unbindNow = false)"))
        val close = feedBody("fun close(unbindNow: Boolean)")
        assertFalse("and the feed's close joins nothing either", close.contains(".join("))
        assertTrue("then the feeder is told to stop and abandoned", close.contains("detectorAbandoned.set(true)") && close.contains("interrupt(it)"))
        assertTrue("and the unbind stays the feeder's on release", close.contains("if (unbindNow) runCatching { unbindVad() }"))
    }

    @Test
    fun aDetectorResultCanOnlyEndTheTakeItBelongsTo() {
        // Checking the session and THEN ending "the current one" leaves a window in which the old take
        // finishes and a new one starts, and the stale result stops the new recording. The name of the
        // take travels with the request instead, and is re-checked under the same lock that ends it.
        val feeder = feedBody("private fun feederLoop(")
        assertTrue("the ending is the injected decision, which names its take", feeder.contains("endOnSilence()"))
        assertTrue(bodyOf("private fun startRecording(").contains("endOnSilence = { endTake(newSession, TERMINAL_REASON_SILENCE) },"))
        assertFalse("never end whatever happens to be current", feeder.contains("session === ") && feeder.contains("endTake("))
        assertTrue("and the token travels with every call", feeder.contains("remote.processBlock(token, block)"))
        assertTrue(feeder.contains("remote.start(token, pauseSeconds)"))

        val endTake = bodyOf("private fun endTake(expected: CaptureSession")
        assertTrue("the identity check and the claim share one hold of the lock",
            endTake.contains("synchronized(sessionLock)") && endTake.contains("if (session !== expected"))
    }

    @Test
    fun nothingAfterTheTakeEndsCanTellHowItEnded() {
        // Since #186 the ending is classified in the coordinator, the owner the Service delegates to.
        // The strongest statement available about insertion without a real editor in front of a person:
        // a silence-stopped take and a hand-stopped one are INDISTINGUISHABLE to everything downstream,
        // so transcription, polish and insertion cannot behave differently after one.
        //
        // Enumerated from the producer rather than from a guess: every reader of the ending in the whole
        // app, then the absence of any reader inside the path that runs afterwards.
        val session = File("src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt").readText()

        val readers = Regex("CaptureEnding\\.fromAidl\\(").findAll(SessionSources.all).count()
        assertEquals("the ending is classified in exactly one place", 1, readers)

        val afterTheEnding = session.substringAfter("private fun stopAndTranscribe(")
        val downstream = afterTheEnding.substringBefore("\n    private fun ")
        listOf("terminalReason", "CaptureEnding", "TERMINAL_REASON").forEach { name ->
            assertFalse(
                "$name must not be visible to the path that runs after a take ends",
                downstream.contains(name),
            )
        }
    }

    @Test
    fun theDetectorRunsInItsOwnProcess() {
        assertTrue(
            manifest.contains("android:name=\".vad.SilenceVadService\"") &&
                manifest.contains("android:process=\":vad\""),
        )
        assertTrue("and is not reachable from outside the app", manifest.contains("android:exported=\"false\""))
    }

    @Test
    fun anOutOfRangePauseRefusesAutoStopRatherThanSubstitutingANumber() {
        // A value outside the slider's range arriving over the binder means a caller we do not control.
        // Quietly using 1.5 would give that caller a detector configured with a number nobody chose.
        val start = bodyOf("private fun startRecording(")
        assertTrue(start.contains("it >= SilenceStopDetector.MIN_PAUSE_SECONDS"))
        assertTrue(start.contains("it <= SilenceStopDetector.MAX_PAUSE_SECONDS"))
        assertTrue("requested is not the same as enabled", start.contains("val detectorEnabled = autoStopOnSilence && validPause != null"))
        assertTrue("and the user is told, because they asked for it and cannot have it",
            start.contains("newSession.detector.markRequestedButRefused()") &&
                feedBody("fun markRequestedButRefused()").contains("silenceStatus.set(AudioCaptureService.SILENCE_STATUS_UNAVAILABLE)"))
        assertTrue("no detector is built for a refused request", start.contains("if (detectorEnabled) {\n                    newSession.detector.start("))
    }

    @Test
    fun losingTheDetectorAfterItWorkedIsSilentButLosingItBeforeIsNot() {
        // Both are "unavailable" to the code. Only one is worth interrupting someone for: a take that
        // never got a detector, versus a take whose recording is still perfectly correct.
        val abandon = feedBody("fun abandon()")
        assertTrue(abandon.contains("AudioCaptureService.SILENCE_STATUS_READY -> AudioCaptureService.SILENCE_STATUS_LOST_AFTER_READY"))
        assertTrue("and the first landing wins, so a second failure cannot rewrite it",
            abandon.contains("compareAndSet(previous, next)"))
        assertTrue("an already-terminal status is left alone",
            abandon.contains("AudioCaptureService.SILENCE_STATUS_UNAVAILABLE,\n                AudioCaptureService.SILENCE_STATUS_LOST_AFTER_READY -> return"))

        // The presenter decides whether the line is due (#309).
        val notice = File("src/main/java/com/envi/wispr/ui/SessionNotice.kt").readText()
        assertTrue("only the never-became-available status speaks",
            notice.contains("!= AudioCaptureService.SILENCE_STATUS_UNAVAILABLE) return"))
    }

    @Test
    fun aStoppedTakeWithNoEndingIsNotTranscribed() {
        // Capture that stopped without publishing a reason has no success to report, and the type says
        // so. Grouping it with the successes sends partial audio on as though it were finished.
        assertFalse(CaptureEnding.StillRunning.transcribes)
        val session = File("src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt").readText()
        assertTrue(session.contains("when (CaptureEnding.fromAidl") && session.contains("CaptureEnding.MaxDuration ->"))
        val terminal = session.substringAfter("when (CaptureEnding.fromAidl").substringBefore("CaptureEnding.MaxDuration ->")
        val failureArm = terminal.substringBefore("CaptureEnding.Manual")
        assertTrue("StillRunning belongs in the failure arm", failureArm.contains("CaptureEnding.StillRunning"))
    }

    @Test
    fun theCaptureThreadDoesNotLogWhenTheDetectorFallsBehind() {
        // Logging is work, and the capture thread must do none that can make it late. The feeder does
        // the reporting, off this thread.
        val offer = feedBody("fun offer(buffer: ByteArray, bytesRead: Int, position: Long)")
        assertFalse(offer.contains("DebugLogger"))
    }

    @Test
    fun theReadIsExplicitlyBlockingRatherThanRelyingOnADefault() {
        val loop = bodyOf("private fun captureLoop(")
        assertTrue(loop.contains("AudioRecord.READ_BLOCKING"))
    }

    @Test
    fun withAutoStopOffNoRingNoFeederAndNoDetectorProcess() {
        // The switch off must be exactly today's behaviour, not today's behaviour plus idle machinery.
        val start = bodyOf("private fun startRecording(")
        // detectorEnabled requires autoStopOnSilence, so the switch being off is sufficient on its own.
        assertTrue(start.contains("val detectorEnabled = autoStopOnSilence &&"))
        assertTrue(start.contains("if (detectorEnabled) {\n                    newSession.detector.start("))
        assertTrue("the feed is told the switch's state at construction", start.contains("autoStop = detectorEnabled,"))
        assertTrue(feed.contains("private val ring: BlockRing? = if (autoStop) BlockRing(RING_BLOCKS, READ_BLOCK_BYTES) else null"))
        assertTrue(feed.contains("private val pendingBlock: ByteArray? = if (autoStop) ByteArray(READ_BLOCK_BYTES) else null"))
    }

    @Test
    fun theStopLineSaysHowTheTakeEnded() {
        // Two endings wrote the same line: a stop button and a silence stop. That is the ONE question a
        // support report or a hardware run asks of this log, and it could not be answered from it.
        val end = bodyOf("private fun endTakeLocked(")
        assertTrue(
            "the stop line must name the ending",
            end.contains("\"Stopped by ${'$'}{active.endingClaim.ending.label}."),
        )
        // Read from the CLAIM, not from this function's `reason` parameter. The claim is first-wins and
        // is the owner of the answer; the parameter is only what one caller proposed.
        assertFalse(
            "the line must not name the parameter instead of the claimed ending",
            end.contains("CaptureEnding.fromAidl(reason)"),
        )
    }

    @Test
    fun theTwoEndingsThatDoNotReachTheStopLineStillLogSomethingOfTheirOwn() {
        // Max duration and a capture failure claim their ending inside the loop and break, so they never
        // reach endTakeLocked. They are already distinguishable, and this pins that they stay so: without
        // it, naming the ending in one place reads as covering all four.
        val loop = bodyOf("private fun captureLoop(")
        assertTrue(loop.contains("claimEnding(active, TERMINAL_REASON_MAX_DURATION)"))
        assertTrue(loop.contains("Max duration reached"))
        assertTrue(loop.contains("claimEnding(active, TERMINAL_REASON_ERROR)"))
        assertTrue(loop.contains("Capture thread error"))
    }
}
