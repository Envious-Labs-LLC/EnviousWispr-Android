package com.envi.wispr.audio

import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import com.envi.wispr.debug.TakeLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

/**
 * Product Outcome (testing-philosophy.md): when this fails, a Bluetooth `WarmHold` either starts during
 * a phone/VoIP call, ignores an incoming call's mode change (`OnModeChangedListener`), misses a mode or
 * device change between eligibility and listener registration, or plays silent audio without setting the
 * preferred Bluetooth sink on `AudioTrack`.
 */
class WarmHoldOwnerTest {

    private class RecordingScheduler : RouteScheduler {
        val posted = ArrayList<Runnable>()
        var removed = 0
        override fun post(runnable: Runnable) { posted += runnable }
        override fun postDelayed(runnable: Runnable, delayMs: Long) { posted += runnable }
        override fun removeCallbacks(runnable: Runnable) { removed++ }
    }

    private class RecordingTrack : WarmHold.SilentTrack {
        val events = ArrayList<String>()
        var preferredSink: AudioDeviceInfo? = null
        var stops = 0
        override fun setPreferredDevice(sink: AudioDeviceInfo) {
            preferredSink = sink
            events += "setPreferredDevice"
        }
        override fun play(onFailed: () -> Unit) {
            events += "play"
        }
        override fun stop() {
            stops++
            events += "stop"
        }
        override fun writerExited(): Boolean = true
        override fun released(): Boolean = true
    }

    private inline fun <reified T> stub(): T =
        T::class.java.getDeclaredConstructor().also { it.isAccessible = true }.newInstance()

    private fun bluetoothRoute(
        scheduler: RouteScheduler,
        hold: RouteHold = RouteHold({}, {}).also { it.markCommunicationSet() },
    ): Pair<TakeRoute, AudioDeviceInfo> {
        val sink = stub<AudioDeviceInfo>()
        val resolved = ResolvedRoute(
            target = InputDeviceCandidate(7, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "Earbuds", isSource = true, isSink = false),
            info = sink,
            reason = InputRouteReason.AUTO,
            needsBluetooth = true,
            sink = sink,
        )
        val effective = EffectiveDevice(InputRouteReason.AUTO).also {
            it.observe(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "Earbuds")
        }
        val route = TakeRoute(
            hold = hold,
            resolved = resolved,
            effective = effective,
            gate = LiveGate(gated = true),
            phonePicked = false,
            listenerSlot = AtomicReference(null),
            scheduler = scheduler,
            unregisterDeviceCallback = {},
            log = TakeLog("hold-test", "test"),
        )
        return route to sink
    }

    @Test
    fun warmHoldRejectsNonNormalModeAndEndsImmediatelyOnIncomingCallModeChange() {
        // (a) Non-normal audio modes make WarmHold ineligible.
        for (mode in listOf(AudioManager.MODE_IN_CALL, AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_COMMUNICATION)) {
            val scheduler = RecordingScheduler()
            val (route, _) = bluetoothRoute(scheduler)
            val owner = WarmHoldOwner(
                tag = "test",
                scheduler = scheduler,
                locked = { it() },
                addCommListener = {},
                removeCommListener = {},
                registerDeviceCallback = {},
                unregisterDeviceCallback = {},
                newTrack = { RecordingTrack() },
                watch = SilenceWriterWatch({ 0L }, { _, _ -> }, {}, {}),
                keepAlive = {},
                onIdle = {},
                readAudioMode = { mode },
            )
            assertFalse("mode=$mode must not be eligible for WarmHold", owner.eligible(route, CaptureEnding.Manual, keepEarbudsReady = true, destroyed = false))
        }

        // (b) Hold starts in MODE_NORMAL with AudioTrack.setPreferredDevice(sink) before play();
        // incoming MODE_RINGTONE ends hold immediately and unregisters all three listeners.
        run {
            val scheduler = RecordingScheduler()
            var cleared = 0
            val hold = RouteHold({ cleared++ }, {}).also { it.markCommunicationSet() }
            val (route, sink) = bluetoothRoute(scheduler, hold)
            val track = RecordingTrack()
            var capturedModeListener: AudioManager.OnModeChangedListener? = null
            var commRemoved = 0
            var deviceUnregistered = 0
            var modeRemoved = 0
            var idleCount = 0

            val owner = WarmHoldOwner(
                tag = "test",
                scheduler = scheduler,
                locked = { it() },
                addCommListener = {},
                removeCommListener = { commRemoved++ },
                registerDeviceCallback = {},
                unregisterDeviceCallback = { deviceUnregistered++ },
                newTrack = { track },
                watch = SilenceWriterWatch({ 0L }, { _, _ -> }, {}, {}),
                keepAlive = {},
                onIdle = { idleCount++ },
                readAudioMode = { AudioManager.MODE_NORMAL },
                addModeListener = { capturedModeListener = it },
                removeModeListener = { modeRemoved++ },
                readAvailableCommDevices = { listOf(sink) },
            )

            assertTrue(owner.eligible(route, CaptureEnding.Manual, keepEarbudsReady = true, destroyed = false))
            assertTrue("hold starts in MODE_NORMAL", owner.start(route))
            assertTrue(owner.isActive)
            assertSame("sink handed to AudioTrack preferred device", sink, track.preferredSink)
            assertEquals(listOf("setPreferredDevice", "play"), track.events)

            // Incoming call ringtone arrives via OnModeChangedListener.
            checkNotNull(capturedModeListener).onModeChanged(AudioManager.MODE_RINGTONE)
            assertFalse("hold ended immediately on MODE_RINGTONE", owner.isActive)
            assertEquals("track stopped once", 1, track.stops)
            assertEquals("communication route released once", 1, cleared)
            assertEquals("comm listener removed once", 1, commRemoved)
            assertEquals("device callback unregistered once", 1, deviceUnregistered)
            assertEquals("mode listener removed once", 1, modeRemoved)
            assertEquals("service notified idle once", 1, idleCount)
        }

        // (c) Post-registration reconcile detects mode changed to MODE_IN_COMMUNICATION before start() returns.
        run {
            val scheduler = RecordingScheduler()
            var cleared = 0
            val hold = RouteHold({ cleared++ }, {}).also { it.markCommunicationSet() }
            val (route, sink) = bluetoothRoute(scheduler, hold)
            var currentMode = AudioManager.MODE_NORMAL
            var commRemoved = 0
            var deviceUnregistered = 0
            var modeRemoved = 0

            val owner = WarmHoldOwner(
                tag = "test",
                scheduler = scheduler,
                locked = { it() },
                addCommListener = {},
                removeCommListener = { commRemoved++ },
                registerDeviceCallback = {},
                unregisterDeviceCallback = { deviceUnregistered++ },
                newTrack = { RecordingTrack() },
                watch = SilenceWriterWatch({ 0L }, { _, _ -> }, {}, {}),
                keepAlive = {},
                onIdle = {},
                readAudioMode = { currentMode },
                addModeListener = { currentMode = AudioManager.MODE_IN_COMMUNICATION },
                removeModeListener = { modeRemoved++ },
                readAvailableCommDevices = { listOf(sink) },
            )

            assertFalse("post-register reconcile must abort hold when mode became MODE_IN_COMMUNICATION", owner.start(route))
            assertFalse(owner.isActive)
            assertEquals(1, cleared)
            assertEquals(1, commRemoved)
            assertEquals(1, deviceUnregistered)
            assertEquals(1, modeRemoved)
        }

        // (d) Post-registration reconcile detects held sink vanished from availableCommunicationDevices.
        run {
            val scheduler = RecordingScheduler()
            var cleared = 0
            val hold = RouteHold({ cleared++ }, {}).also { it.markCommunicationSet() }
            val (route, _) = bluetoothRoute(scheduler, hold)
            var commRemoved = 0
            var deviceUnregistered = 0
            var modeRemoved = 0

            val owner = WarmHoldOwner(
                tag = "test",
                scheduler = scheduler,
                locked = { it() },
                addCommListener = {},
                removeCommListener = { commRemoved++ },
                registerDeviceCallback = {},
                unregisterDeviceCallback = { deviceUnregistered++ },
                newTrack = { RecordingTrack() },
                watch = SilenceWriterWatch({ 0L }, { _, _ -> }, {}, {}),
                keepAlive = {},
                onIdle = {},
                readAudioMode = { AudioManager.MODE_NORMAL },
                addModeListener = {},
                removeModeListener = { modeRemoved++ },
                readAvailableCommDevices = { emptyList() },
            )

            assertFalse("post-register reconcile must abort hold when sink already left", owner.start(route))
            assertFalse(owner.isActive)
            assertEquals(1, cleared)
            assertEquals(1, commRemoved)
            assertEquals(1, deviceUnregistered)
            assertEquals(1, modeRemoved)
        }
    }
}
