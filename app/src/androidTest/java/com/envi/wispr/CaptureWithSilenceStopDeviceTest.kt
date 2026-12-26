package com.envi.wispr

import android.app.UiAutomation
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.envi.wispr.audio.AudioCaptureService
import com.envi.wispr.audio.CaptureFiles
import com.envi.wispr.audio.IAudioCaptureService
import com.envi.wispr.audio.IAudioSpectrumListener
import com.envi.wispr.audio.SpectrumAnalyzer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The REAL capture path with the detector attached, on the phone, across the real process boundary.
 *
 * The other device test proves the detector works. This proves the WIRING: that `:audio` binds `:vad`,
 * feeds it, and reports a status, using the same binder the app uses. It needs no screen, so it can run
 * while the phone is locked; what it cannot do is play audio, because that needs a visible activity.
 *
 * It therefore asserts the half that does not need sound: the negative control, that a room with nobody
 * speaking in it never ends a take by itself.
 */
class CaptureWithSilenceStopDeviceTest {

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    /**
     * Every legacy capture gets its own file since #212, and only this client knows when it is done with
     * one, so the files this class's takes left are deleted here rather than piling up in the cache.
     */
    @After
    fun deleteThisClassesCaptureFiles() {
        val files = context.cacheDir.listFiles()
        assertTrue("the cache directory must be readable for cleanup", files != null)
        val undeleted = files.orEmpty()
            .filter { CaptureFiles.isLegacyCapture(it.name) }
            .filter { !it.delete() && it.exists() }
        assertTrue(
            "legacy capture files were not deleted: ${undeleted.map { it.name }}",
            undeleted.isEmpty(),
        )
    }

    private fun bindCapture(): Pair<IAudioCaptureService, ServiceConnection> {
        val latch = CountDownLatch(1)
        var service: IAudioCaptureService? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                service = IAudioCaptureService.Stub.asInterface(binder)
                latch.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName?) { service = null }
        }
        assertTrue(
            "the capture service must bind",
            context.bindService(
                Intent(context, AudioCaptureService::class.java),
                connection,
                Context.BIND_AUTO_CREATE,
            ),
        )
        assertTrue("it must connect within ten seconds", latch.await(10, TimeUnit.SECONDS))
        return service!! to connection
    }

    /**
     * The speaker finishes itself when the fixture ends: `SpeakerPlaybackActivity` finishes on its clip's own length
     * plus a margin and releases its track as it goes. So its activity leaving the activity manager's task list is
     * the signal that the audio is over, and the next run waits for that, never for a guessed length. Overlapping
     * runs measure the wrong audio.
     *
     * [speakerSeen] must be true from while the take was running: a listing that never showed the speaker at all
     * means this probe no longer matches the phone's format and waiting for its absence would pass on nothing.
     * Checking during the take (rather than after) also lets a longer pause take succeed if the speaker already
     * finished just as the take ended.
     */
    private fun waitForTheSpeakerToFinish(speakerSeen: Boolean) {
        assertTrue(
            "the speaker ($SPEAKER_COMPONENT) was never listed while the take ran, so this probe cannot see it at all",
            speakerSeen,
        )
        val deadline = SystemClock.uptimeMillis() + SPEAKER_FINISH_BOUND_MS
        while (speakerListed()) {
            assertTrue(
                "the speaker was still listed ${SPEAKER_FINISH_BOUND_MS / 1_000} s after the take ended; it finishes itself when the fixture ends",
                SystemClock.uptimeMillis() < deadline,
            )
            // deadline-fallback: the poll interval for the activity manager's own task list; the deadline only fails the row
            Thread.sleep(250)
        }
    }

    /**
     * Whether the speaker's activity is still in a task: a `Hist` row naming its component. A listing with no `Hist`
     * row at all (the home screen always has one) is "could not tell", which fails here instead of reading as gone.
     */
    private fun speakerListed(): Boolean {
        val rows = shell("dumpsys activity activities").lineSequence().filter { "Hist" in it }.toList()
        assertTrue("`dumpsys activity activities` listed no task rows, so whether the speaker is still playing cannot be told", rows.isNotEmpty())
        return rows.any { SPEAKER_COMPONENT in it }
    }

    /** Shell through UiAutomation WITHOUT suppressing accessibility services, so a later class finds them as it left them. */
    private fun shell(command: String): String {
        val descriptor = InstrumentationRegistry.getInstrumentation()
            .getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            .executeShellCommand(command)
        // Closes the descriptor with the stream, whether or not the read succeeds.
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
    }

    private companion object {
        const val SPEAKER_COMPONENT = "com.envi.wispr.test/com.envi.wispr.SpeakerPlaybackActivity"
        /** Fail-fast only: the 18 s fixture's speaker finishes well inside it after any take that ended on its silence. */
        const val SPEAKER_FINISH_BOUND_MS = 30_000L
    }

    /** Plays whatever fixture is in this package's cache, through the speaker, over the lock screen. */
    private fun playFixture() {
        context.startActivity(
            Intent()
                .setClassName("com.envi.wispr.test", "com.envi.wispr.SpeakerPlaybackActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    @Test
    fun realSpeechThroughTheMicrophoneEndsTheTakeWhenItStops() {
        // The one that matters: real sound, the real microphone, the real detector, the real ending.
        // The fixture is the founder's own recorded speech followed by eight seconds of silence, so a
        // take that does NOT end here is a take that would never end.
        val (capture, connection) = bindCapture()
        try {
            DeviceNotRun.requireMicrophone(context, "realSpeechThroughTheMicrophoneEndsTheTakeWhenItStops")
            val started = capture.startCaptureWithSilenceStop(true, 1.5f)
            assertTrue("capture must start (last start failure ${capture.lastStartFailure})", started)

            var ready = false
            for (i in 0 until 40) {
                if (capture.silenceStopStatus == AudioCaptureService.SILENCE_STATUS_READY) { ready = true; break }
                Thread.sleep(100)
            }
            assertTrue("the detector must be ready before the audio starts", ready)

            playFixture()

            var endedAfterMs = -1L
            val startedAt = System.currentTimeMillis()
            for (i in 0 until 250) {
                Thread.sleep(100)
                if (!capture.isCapturing) { endedAfterMs = System.currentTimeMillis() - startedAt; break }
            }

            assertTrue(
                "speech then silence must end the take by itself; it did not in 25 seconds",
                endedAfterMs > 0,
            )
            assertEquals(
                "and it must end BECAUSE of the silence, not for any other reason",
                AudioCaptureService.TERMINAL_REASON_SILENCE,
                capture.terminalReason,
            )
            assertTrue("the recording must have closed", capture.waitForFileReady(3_000L))
            // The fixture speaks for about 3.7 s before its silence begins, so an ending sooner than
            // that would mean the take ended before the speech, which is the failure this test hides
            // behind its own success if nobody checks.
            assertTrue(
                "it must not have ended before the speech finished, ended after ${endedAfterMs}ms",
                endedAfterMs > 3_000,
            )
        } finally {
            runCatching { context.unbindService(connection) }
        }
    }

    /**
     * The slider has to be worth having. Same audio, two settings, two outcomes.
     *
     * The fixture speaks, goes quiet for 2.5 seconds, speaks again, then goes quiet for good. At the
     * default the take must end IN that gap. At the longest setting it must survive it, hear the second
     * half, and only then end. If both behaved the same the control would be decoration.
     *
     * Run as one test rather than two because the two halves are only meaningful against each other.
     */
    @Test
    fun theWaitSettingDecidesWhetherAThinkingPauseEndsTheTake() {
        val gapEndings = mutableMapOf<Float, Long>()

        listOf(1.5f, 3.0f).forEach { pause ->
            val (capture, connection) = bindCapture()
            var speakerSeen = false
            try {
                DeviceNotRun.requireMicrophone(context, "theWaitSettingDecidesWhetherAThinkingPauseEndsTheTake")
                val started = capture.startCaptureWithSilenceStop(true, pause)
                assertTrue("capture must start (last start failure ${capture.lastStartFailure})", started)
                var ready = false
                for (i in 0 until 40) {
                    if (capture.silenceStopStatus == AudioCaptureService.SILENCE_STATUS_READY) { ready = true; break }
                    Thread.sleep(100)
                }
                assertTrue("the detector must be ready before the audio starts", ready)

                playFixture()
                val startedAt = System.currentTimeMillis()
                var endedAfterMs = -1L
                for (i in 0 until 300) {
                    if (!speakerSeen && speakerListed()) speakerSeen = true
                    Thread.sleep(100)
                    if (!capture.isCapturing) { endedAfterMs = System.currentTimeMillis() - startedAt; break }
                }
                assertTrue("the take must end at $pause seconds", endedAfterMs > 0)
                assertEquals(
                    "and end because of the silence",
                    AudioCaptureService.TERMINAL_REASON_SILENCE,
                    capture.terminalReason,
                )
                capture.waitForFileReady(3_000L)
                gapEndings[pause] = endedAfterMs
            } finally {
                runCatching { context.unbindService(connection) }
            }

            // The fixture is 18 seconds long and the speaker finishes itself only when it ends. The
            // first attempt at this test measured the SECOND run against audio the FIRST run was still
            // playing, which made the two settings look identical when they were not. Wait it out.
            waitForTheSpeakerToFinish(speakerSeen)
        }

        val short = gapEndings.getValue(1.5f)
        val long = gapEndings.getValue(3.0f)
        assertTrue(
            "the longer setting must survive the 2.5 second pause the shorter one ends in: " +
                "1.5s ended after ${short}ms, 3.0s ended after ${long}ms",
            long > short + 2_000,
        )
    }

    @Test
    fun aQuietRoomNeverEndsATakeByItselfThroughTheWholeRealPath() {
        val (capture, connection) = bindCapture()
        try {
            DeviceNotRun.requireMicrophone(context, "aQuietRoomNeverEndsATakeByItselfThroughTheWholeRealPath")
            val started = capture.startCaptureWithSilenceStop(true, 1.5f)
            // A skip only for a separately observed harness restriction (#305): a start that fails while the app
            // holds the microphone permission is a red row, naming the capture process's last start failure.
            assertTrue("capture must start (last start failure ${capture.lastStartFailure})", started)

            // Long enough that a detector willing to stop on silence alone would have done so many times
            // over: the nominal wait at 1.5 seconds is under two.
            var stillCapturing = true
            for (i in 0 until 60) {
                Thread.sleep(200)
                if (!capture.isCapturing) { stillCapturing = false; break }
            }

            assertTrue(
                "a room with nobody speaking must never end a take: the machine cannot reach the " +
                    "countdown without passing through speech first",
                stillCapturing,
            )

            capture.stopCapture()
            assertTrue("the file must close", capture.waitForFileReady(3_000L))
            assertEquals(
                "and the ending must be the manual one, because nothing else ended it",
                AudioCaptureService.TERMINAL_REASON_MANUAL,
                capture.terminalReason,
            )
        } finally {
            runCatching { context.unbindService(connection) }
        }
    }

    @Test
    fun theDetectorBecomesReadyForARealTakeAndTheStatusSaysSo() {
        val (capture, connection) = bindCapture()
        try {
            DeviceNotRun.requireMicrophone(context, "theDetectorBecomesReadyForARealTakeAndTheStatusSaysSo")
            val started = capture.startCaptureWithSilenceStop(true, 1.5f)
            assertTrue("capture must start (last start failure ${capture.lastStartFailure})", started)

            var status = capture.silenceStopStatus
            for (i in 0 until 50) {
                if (status == AudioCaptureService.SILENCE_STATUS_READY) break
                Thread.sleep(200)
                status = capture.silenceStopStatus
            }
            capture.stopCapture()
            capture.waitForFileReady(3_000L)

            assertEquals(
                "the detector must reach ready on a real take, not merely be asked for",
                AudioCaptureService.SILENCE_STATUS_READY,
                status,
            )
        } finally {
            runCatching { context.unbindService(connection) }
        }
    }

    @Test
    fun withTheSwitchOffNoDetectorIsAskedForAtAll() {
        val (capture, connection) = bindCapture()
        try {
            DeviceNotRun.requireMicrophone(context, "withTheSwitchOffNoDetectorIsAskedForAtAll")
            val started = capture.startCaptureWithSilenceStop(false, 0f)
            assertTrue("capture must start (last start failure ${capture.lastStartFailure})", started)
            // The status is decided inside the start call, before it returns: with the switch off the take builds no
            // detector, and a detector built by mistake reads PREPARING from its first instant. So the read right
            // after the start is the verdict, and no pause is needed to guess when one would have appeared.
            assertEquals(
                "off must mean off: no detector, no status to report",
                AudioCaptureService.SILENCE_STATUS_DISABLED,
                capture.silenceStopStatus,
            )
            capture.stopCapture()
            capture.waitForFileReady(3_000L)
        } finally {
            runCatching { context.unbindService(connection) }
        }
    }

    @Test
    fun anOutOfRangePauseRefusesAutoStopButStillRecords() {
        val (capture, connection) = bindCapture()
        try {
            DeviceNotRun.requireMicrophone(context, "anOutOfRangePauseRefusesAutoStopButStillRecords")
            val started = capture.startCaptureWithSilenceStop(true, 99f)
            assertTrue("capture must start (last start failure ${capture.lastStartFailure})", started)
            // Decided inside the start call, before it returns: the refusal is marked as the take is built, and a
            // pause substituted for the refused one would build a detector that reads PREPARING at once. No pause.
            assertEquals(
                "a value nobody could have chosen refuses auto-stop rather than substituting one",
                AudioCaptureService.SILENCE_STATUS_UNAVAILABLE,
                capture.silenceStopStatus,
            )
            assertTrue("and ordinary recording is untouched", capture.isCapturing)
            capture.stopCapture()
            assertTrue(capture.waitForFileReady(3_000L))
        } finally {
            runCatching { context.unbindService(connection) }
        }
    }

    /**
     * Product Outcome across the real binder boundary (#187): when this fails, the bars on the phone
     * never move. A listener registered on the real audio service receives the picture while a take is
     * open, every picture the full band count, and nothing more after it unregisters. The picture is a
     * limb, so its content is not judged here (the rail battery does that on the emulator); its ARRIVAL
     * over the real oneway callback is what no JVM row can prove. REVERT: comment out the
     * `pushSpectrum(active, bands)` call after the arraycopy; no picture arrives and the first latch
     * times out with its message.
     */
    @Test
    fun aRegisteredListenerReceivesThePictureDuringATake() {
        val (capture, connection) = bindCapture()
        try {
            val first = CountDownLatch(1)
            val delivered = AtomicInteger(0)
            val wrongLength = AtomicInteger(0)
            val listener = object : IAudioSpectrumListener.Stub() {
                override fun onSpectrum(bands: FloatArray?) {
                    if (bands == null || bands.size != SpectrumAnalyzer.BAND_COUNT) wrongLength.incrementAndGet()
                    delivered.incrementAndGet()
                    first.countDown()
                }
            }
            capture.registerSpectrumListener(listener)
            DeviceNotRun.requireMicrophone(context, "aRegisteredListenerReceivesThePictureDuringATake")
            val started = capture.startCapture()
            assertTrue("capture must start (last start failure ${capture.lastStartFailure})", started)
            assertTrue(
                "a picture must arrive over the callback within five seconds of a take starting; none did",
                first.await(5, TimeUnit.SECONDS),
            )
            assertEquals("every picture carries the full band count", 0, wrongLength.get())

            // Nothing more after unregistering, measured on the SAME take, which is still open and
            // still analysing: a fixed window is the only instrument for an absence.
            capture.unregisterSpectrumListener(listener)
            // A push already read or queued when unregister returned may still land (the plan's
            // in-flight premise), so the count is allowed to settle first: unchanged for 200 ms, within
            // two seconds, or the take never quiesced and that is the finding.
            var settled = delivered.get()
            var quiet = false
            val settleDeadline = System.currentTimeMillis() + 2_000
            while (System.currentTimeMillis() < settleDeadline) {
                // settle: the in-flight push may still land; the count must hold still for one interval
                Thread.sleep(200)
                val now = delivered.get()
                if (now == settled) { quiet = true; break }
                settled = now
            }
            assertTrue("pictures kept arriving for two seconds after the listener unregistered", quiet)
            // test-fixture-timer: an absence has no signal of its own; this fixed window IS the instrument
            Thread.sleep(1_500)
            assertTrue("the take must still be open while the absence is measured", capture.isCapturing)
            assertEquals(
                "no picture may arrive after the listener unregistered and the in-flight one settled",
                settled,
                delivered.get(),
            )
            capture.stopCapture()
            assertTrue("the recording must have closed", capture.waitForFileReady(3_000L))
        } finally {
            runCatching { context.unbindService(connection) }
        }
    }
}
