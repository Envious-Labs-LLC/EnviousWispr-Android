package com.envi.wispr.audio

import android.media.AudioDeviceInfo
import android.os.IBinder
import com.envi.wispr.debug.TakeLog
import com.envi.wispr.ui.CaptureSessionController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.PriorityQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Product Outcome (testing-philosophy.md): when this fails, a recoverable Bluetooth dictation aborts
 * prematurely at 3.0 s (`TAKE_SILENT_BOUND_MS`) before its 3.5 s communication-device reset, fails its
 * reset on a re-enumerated Samsung headset handle, leaves idle timers running after going live/forced/closed,
 * or masks a wedged stop/cancel.
 *
 * Every timer in this suite runs on a single deterministic virtual clock with zero sleeps; real
 * `TakeEventPublisher` delivery is synchronized exclusively through a `CountDownLatch` counted down by
 * the listener (`RULE: never-guess-when-the-subject-is-finished`).
 */
class TakeRouteTest {

    private class ScheduledTask(
        val atMs: Long,
        val seq: Long,
        val runnable: Runnable,
    ) : Comparable<ScheduledTask> {
        var cancelled = false
        override fun compareTo(other: ScheduledTask): Int {
            val byTime = atMs.compareTo(other.atMs)
            return if (byTime != 0) byTime else seq.compareTo(other.seq)
        }
    }

    /** Deterministic shared virtual clock implementing [RouteScheduler] and main-side delayed timers. */
    private class VirtualClockScheduler : RouteScheduler {
        var nowMs: Long = 0L
            private set
        private var nextSeq = 0L
        private val queue = PriorityQueue<ScheduledTask>()

        val pendingCount: Int
            get() = queue.count { !it.cancelled }

        override fun post(runnable: Runnable) = postDelayed(runnable, 0L)

        override fun postDelayed(runnable: Runnable, delayMs: Long) {
            queue.add(ScheduledTask(nowMs + delayMs.coerceAtLeast(0L), nextSeq++, runnable))
        }

        override fun removeCallbacks(runnable: Runnable) {
            queue.forEach { if (it.runnable === runnable) it.cancelled = true }
            queue.removeIf { it.cancelled }
        }

        /** Advances to [targetMs], running every due non-cancelled task in exact timestamp order. */
        fun advanceTo(targetMs: Long) {
            while (true) {
                while (queue.isNotEmpty() && queue.peek()!!.cancelled) queue.poll()
                val next = queue.peek() ?: break
                if (next.atMs > targetMs) break
                queue.poll()
                if (next.cancelled) continue
                nowMs = next.atMs
                next.runnable.run()
            }
            if (targetMs > nowMs) nowMs = targetMs
        }
    }

    /**
     * Real `ITakeListener` receiver whose `onTick` / `onLive` mirror `CaptureSessionController`'s
     * silence-bound re-arm and live-deadline cancellation on the shared virtual clock.
     */
    private class SyncedListener(
        private val clock: VirtualClockScheduler,
        private val expectedTakeId: String,
    ) : ITakeListener {
        val tickTimesMs = CopyOnWriteArrayList<Long>()
        @Volatile var silenceBoundFired = false
        @Volatile var liveDeadlineFired = false
        @Volatile var liveDelivered = false

        private var latch = CountDownLatch(0)
        private val silenceBound = Runnable { silenceBoundFired = true }
        private val liveDeadline = Runnable { liveDeadlineFired = true }
        private var silenceArmed = false

        fun startTakeTimers() {
            silenceArmed = true
            clock.postDelayed(silenceBound, CaptureSessionController.TAKE_SILENT_BOUND_MS)
            clock.postDelayed(liveDeadline, CaptureSessionController.LIVE_WAIT_BOUND_MS)
        }

        fun disarmTimers() {
            silenceArmed = false
            clock.removeCallbacks(silenceBound)
            clock.removeCallbacks(liveDeadline)
        }

        fun expect(count: Int) {
            latch = CountDownLatch(count)
        }

        fun awaitDelivery() {
            check(latch.await(10, TimeUnit.SECONDS)) { "TakeEventPublisher never delivered expected event" }
        }

        override fun onTick(takeId: String?, elapsedMs: Long) {
            if (takeId == expectedTakeId) {
                tickTimesMs += clock.nowMs
                if (silenceArmed) {
                    clock.removeCallbacks(silenceBound)
                    clock.postDelayed(silenceBound, CaptureSessionController.TAKE_SILENT_BOUND_MS)
                }
            }
            latch.countDown()
        }

        override fun onLive(takeId: String?, forced: Boolean, routeKind: Int, routeReason: Int, liveAfterMs: Long) {
            if (takeId == expectedTakeId) {
                liveDelivered = true
                clock.removeCallbacks(liveDeadline)
                if (silenceArmed) {
                    clock.removeCallbacks(silenceBound)
                    clock.postDelayed(silenceBound, CaptureSessionController.TAKE_SILENT_BOUND_MS)
                }
            }
            latch.countDown()
        }

        override fun onCaptureClosed(takeId: String?, resourcesClosed: Boolean) {}
        override fun onSilenceStatus(takeId: String?, status: Int) {}
        override fun onEarbudFacts(takeId: String?, codes: IntArray?) {}
        override fun onEnded(
            takeId: String?,
            terminalReason: Int,
            startFailure: Int,
            audioFilePath: String?,
            silenceStatus: Int,
            takePeakAmplitude: Float,
            effectiveInputDevice: String?,
        ) {}
        override fun asBinder(): IBinder? = null
    }

    private class FakeSink(
        val id: Int,
        val type: Int,
        val name: String,
        val isSink: Boolean = true,
    ) {
        fun candidate(): InputDeviceCandidate =
            InputDeviceCandidate(id = id, type = type, name = name, isSource = !isSink, isSink = isSink)
    }

    private class FakeCommunicationAccess(
        private val offered: List<FakeSink>,
        private val inputs: List<FakeSink> = emptyList(),
        private val onSetPreferredInput: (FakeSink) -> Boolean = { true },
        private val onSelect: (FakeSink) -> Boolean,
    ) : CommunicationDeviceAccess<FakeSink> {
        val events = ArrayList<String>()
        var selected: FakeSink? = null
        var preferredInput: FakeSink? = null

        override fun offeredSinks(): List<FakeSink> = offered
        override fun describe(device: FakeSink): InputDeviceCandidate = device.candidate()
        override fun clear() {
            events += "clear"
        }
        override fun select(device: FakeSink): Boolean {
            events += "select(${device.id})"
            selected = device
            return onSelect(device)
        }
        override fun offeredInputs(): List<FakeSink> = inputs
        override fun setPreferredInput(device: FakeSink): Boolean {
            events += "preferred(${device.id})"
            preferredInput = device
            return onSetPreferredInput(device)
        }
    }

    private inline fun <reified T> stub(): T =
        T::class.java.getDeclaredConstructor().also { it.isAccessible = true }.newInstance()

    private fun bluetoothRoute(
        scheduler: RouteScheduler,
        hold: RouteHold = RouteHold({}, {}).also { it.markCommunicationSet() },
        effective: EffectiveDevice = EffectiveDevice(InputRouteReason.AUTO).also {
            it.observe(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "Galaxy Buds")
        },
        gate: LiveGate = LiveGate(gated = true),
    ): TakeRoute {
        val info = stub<AudioDeviceInfo>()
        val resolved = ResolvedRoute(
            target = InputDeviceCandidate(
                id = 42,
                type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                name = "Galaxy Buds",
                isSource = true,
                isSink = false,
            ),
            info = info,
            reason = InputRouteReason.AUTO,
            needsBluetooth = true,
            sink = info,
        )
        return TakeRoute(
            hold = hold,
            resolved = resolved,
            effective = effective,
            gate = gate,
            phonePicked = false,
            listenerSlot = AtomicReference(null),
            scheduler = scheduler,
            unregisterDeviceCallback = {},
            log = TakeLog("bt-take", "test"),
        )
    }

    private fun liveSoundChunk(windows: Int = 2): ByteArray {
        val samples = LiveGate.WINDOW_SAMPLES * windows
        val bytes = ByteArray(samples * PcmAudio.BYTES_PER_SAMPLE)
        for (i in 0 until samples) {
            val sample = if (i % 2 == 0) 20 else -20
            bytes[i * 2] = (sample and 0xFF).toByte()
            bytes[i * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    /**
     * F-05 Product Outcome: a Bluetooth take whose `AudioRecord.read` blocks past 3.0 s stays alive
     * through the real `TakeEventPublisher` heartbeat until the 3.5 s reset recovers it, then cancels
     * all waiting ticks on `announceLive` with zero idle cost.
     */
    @Test
    fun blockedBluetoothReadSurvivesPastSilenceBoundToResetAndGoLive() {
        val clock = VirtualClockScheduler()
        val listener = SyncedListener(clock, "t1")
        val publisher = TakeEventPublisher(
            listener = AtomicReference<ITakeListener?>(listener),
            tag = "test",
            nowNanos = { clock.nowMs * 1_000_000L },
        ).also { it.start() }

        try {
            publisher.resetTicks()
            listener.startTakeTimers()
            // Typical 100 ms setup before armDeadline runs.
            clock.advanceTo(100L)

            val route = bluetoothRoute(clock)
            var recording = true
            var resetCalls = 0
            val stale = FakeSink(id = 42, type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO, name = "Galaxy Buds")
            val fresh = FakeSink(id = 99, type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO, name = "Galaxy Buds")
            val access = FakeCommunicationAccess(listOf(fresh)) { device ->
                if (device === stale) throw IllegalArgumentException("stale device handle")
                device === fresh
            }

            route.armDeadline(
                locked = { it() },
                stillWaiting = { recording && route.gate.state == LiveGate.State.WAITING },
                onWaitingTick = {
                    listener.expect(1)
                    publisher.offerTick("t1", 0L)
                    listener.awaitDelivery()
                },
                onRefused = { throw AssertionError("unexpected refusal") },
                performReset = { done ->
                    resetCalls++
                    route.resetWith(
                        original = stale.candidate(),
                        access = access,
                        locked = { it() },
                        stillWaiting = { recording && route.gate.state == LiveGate.State.WAITING },
                        onComplete = done,
                    )
                },
            )

            // Advance past TAKE_SILENT_BOUND_MS (3,000 ms) to the first route deadline (100 + 3,500 = 3,600 ms).
            clock.advanceTo(3_600L)
            assertFalse("3.0 s silence bound must not preempt the 3.5 s Bluetooth reset", listener.silenceBoundFired)
            assertFalse("8.0 s live wait bound has not elapsed", listener.liveDeadlineFired)
            assertEquals("reset started once at 3.5 s", 1, resetCalls)
            assertEquals("clear ran immediately; select waits 150 ms settle", listOf("clear"), access.events)
            // Advance 150 ms settle gap (3,750 ms): select runs with the fresh device handle.
            clock.advanceTo(3_600L + TakeRoute.RESET_SETTLE_MS)
            assertSame("reset selected the fresh device handle", fresh, access.selected)
            assertEquals(true, route.earbudFacts()?.resetDone)
            assertTrue("waiting heartbeats arrived before reset", listener.tickTimesMs.size >= 3)
            var prev = 0L
            for (at in listener.tickTimesMs) {
                assertTrue("gap ${at - prev} ms must stay below 3,000 ms", at - prev < CaptureSessionController.TAKE_SILENT_BOUND_MS)
                prev = at
            }

            // Reset unblocked SCO at 3,800 ms: gate opens and Live is delivered with announceFromWorker.
            clock.advanceTo(3_800L)
            val chunk = liveSoundChunk(windows = 2)
            assertTrue("two live windows open the gate", route.gate.offer(chunk, chunk.size, route.admissible()))
            route.markLive()
            listener.expect(1)
            publisher.publishLive("t1", false, InputRouteKind.BLUETOOTH.code, InputRouteReason.AUTO.code, 3_700L, route.announceFromWorker)
            listener.awaitDelivery()
            assertTrue("Live delivered to session owner", listener.liveDelivered)

            // Drain announceLive posted onto the route scheduler, then verify zero waiting ticks remain.
            val ticksBeforeIdle = listener.tickTimesMs.size
            clock.advanceTo(3_800L)
            listener.disarmTimers()
            assertEquals("announceLive removed both deadline and waiting tick", 0, clock.pendingCount)
            clock.advanceTo(20_000L)
            assertEquals("no waiting tick fires after going live", ticksBeforeIdle, listener.tickTimesMs.size)
        } finally {
            publisher.close()
        }
    }

    /**
     * F-05 Product Outcome (Codex Plan Review P1-1): with 2.0 s of startup setup and no admitted audio,
     * waiting heartbeats prevent a premature 3.0 s `AUDIO_PROCESS_UNRESPONSIVE` abort, reset runs at 5.5 s,
     * and the existing 8.0 s `LIVE_WAIT_BOUND_MS` cap terminates cleanly as `LIVE_WAIT_DEADLINE` before
     * the 9.0 s second route deadline, leaving zero ticks afterward.
     */
    @Test
    fun slowSetupRecoveryEndsAtLiveWaitDeadlineAtEightSecondsWithoutPrematureSilenceAbort() {
        val clock = VirtualClockScheduler()
        val listener = SyncedListener(clock, "t2")
        val publisher = TakeEventPublisher(
            listener = AtomicReference<ITakeListener?>(listener),
            tag = "test",
            nowNanos = { clock.nowMs * 1_000_000L },
        ).also { it.start() }

        try {
            publisher.resetTicks()
            listener.startTakeTimers()
            // Simulate 2.0 s spent in setCommunicationDevice + AudioRecord initialization.
            clock.advanceTo(2_000L)
            assertFalse("silence bound has not fired during 2.0 s setup", listener.silenceBoundFired)

            val route = bluetoothRoute(clock)
            var recording = true
            var resetAtMs = -1L
            route.armDeadline(
                locked = { it() },
                stillWaiting = { recording && route.gate.state == LiveGate.State.WAITING },
                onWaitingTick = {
                    listener.expect(1)
                    publisher.offerTick("t2", 0L)
                    listener.awaitDelivery()
                },
                onRefused = { throw AssertionError("2nd deadline at 9 s must not beat 8 s live cap") },
                performReset = { done ->
                    resetAtMs = clock.nowMs
                    done(true)
                },
            )

            // At 3.0 s: initial immediate tick at 2.0 s already re-armed silence bound to 5.0 s.
            clock.advanceTo(3_000L)
            assertFalse("no premature silence abort at 3.0 s", listener.silenceBoundFired)
            assertFalse(listener.liveDeadlineFired)

            // At 5.5 s (2,000 + 3,500): reset executes; 2nd route deadline is scheduled for 9,000 ms.
            clock.advanceTo(5_500L)
            assertEquals("reset ran at 5,500 ms", 5_500L, resetAtMs)
            assertFalse("silence bound still alive at 5.5 s", listener.silenceBoundFired)

            // At 8.0 s: LIVE_WAIT_BOUND_MS fires FIRST and stops capture before the 9.0 s route deadline.
            clock.advanceTo(CaptureSessionController.LIVE_WAIT_BOUND_MS)
            assertTrue("8.0 s startup cap fired as LIVE_WAIT_DEADLINE", listener.liveDeadlineFired)
            assertFalse("3.0 s silence bound never falsely fired", listener.silenceBoundFired)
            recording = false
            listener.disarmTimers()

            val ticksAtCap = listener.tickTimesMs.size
            clock.advanceTo(15_000L)
            assertEquals("zero ticks emitted after 8.0 s live deadline stopped recording", ticksAtCap, listener.tickTimesMs.size)
            assertEquals("2nd route deadline did not force after recording stopped", LiveGate.State.WAITING, route.gate.state)
            assertEquals("no timers remain scheduled", 0, clock.pendingCount)
        } finally {
            publisher.close()
        }
    }

    /**
     * F-05 Product Outcome: waiting ticks span the first reset through the second 3.5 s deadline (when < 8 s)
     * and stop immediately on both `FORCE` (admissible earbuds) and `onRefused` (phone observed with earbuds connected).
     */
    @Test
    fun waitingTicksContinueAcrossResetAndStopOnForceOrRefusal() {
        // Subcase A: admissible with read returned -> FORCED at 7,000 ms, waiting tick removed immediately.
        run {
            val clock = VirtualClockScheduler()
            val route = bluetoothRoute(clock).also { it.anyReadReturned = true }
            var ticks = 0
            var resets = 0
            var refused = false
            route.armDeadline(
                locked = { it() },
                stillWaiting = { route.gate.state == LiveGate.State.WAITING },
                onWaitingTick = { ticks++ },
                onRefused = { refused = true },
                performReset = { done -> resets++; done(true) },
            )
            clock.advanceTo(2 * LiveGate.DEADLINE_MS)
            assertEquals(1, resets)
            assertFalse(refused)
            assertEquals(LiveGate.State.FORCED, route.gate.state)
            assertEquals("ticks fired at 0..6 s across the reset", 7, ticks)
            assertEquals("FORCE cancelled waitingTick and cleared deadline", 0, clock.pendingCount)
            clock.advanceTo(20_000L)
            assertEquals("zero ticks after FORCE", 7, ticks)
        }

        // Subcase B: phone observed while earbuds connected -> onRefused at 7,000 ms, waiting tick removed immediately.
        run {
            val clock = VirtualClockScheduler()
            val phoneObserved = EffectiveDevice(InputRouteReason.AUTO).also {
                it.observe(AudioDeviceInfo.TYPE_BUILTIN_MIC, "Phone")
            }
            val route = bluetoothRoute(clock, effective = phoneObserved).also { it.anyReadReturned = true }
            var ticks = 0
            var resets = 0
            var refused = false
            route.armDeadline(
                locked = { it() },
                stillWaiting = { !refused && route.gate.state == LiveGate.State.WAITING },
                onWaitingTick = { ticks++ },
                onRefused = { refused = true },
                performReset = { done -> resets++; done(true) },
            )
            clock.advanceTo(2 * LiveGate.DEADLINE_MS)
            assertEquals(1, resets)
            assertTrue("phone observation refused the earbud take", refused)
            assertEquals(LiveGate.State.WAITING, route.gate.state)
            assertEquals("ticks fired at 0..6 s across the reset", 7, ticks)
            assertEquals("refusal cancelled waitingTick and cleared deadline", 0, clock.pendingCount)
            clock.advanceTo(20_000L)
            assertEquals("zero ticks after refusal", 7, ticks)
        }
    }

    /**
     * F-05 Product Outcome: stopping recording (`!stillWaiting()`, e.g., wedged stop/cancel) or calling
     * `stopWatching()`/`close()` halts waiting ticks immediately so `TAKE_SILENT_BOUND_MS` still catches
     * a wedged recorder close and zero idle timers remain.
     */
    @Test
    fun waitingTickStopsImmediatelyWhenTakeStopsRecordingOrCloses() {
        // Subcase A: recording stops at 1,500 ms (endTakeLocked) while AudioRecord.read stays wedged.
        run {
            val clock = VirtualClockScheduler()
            val listener = SyncedListener(clock, "t3")
            val publisher = TakeEventPublisher(
                listener = AtomicReference<ITakeListener?>(listener),
                tag = "test",
                nowNanos = { clock.nowMs * 1_000_000L },
            ).also { it.start() }
            try {
                publisher.resetTicks()
                listener.startTakeTimers()
                val route = bluetoothRoute(clock)
                var recording = true
                route.armDeadline(
                    locked = { it() },
                    stillWaiting = { recording && route.gate.state == LiveGate.State.WAITING },
                    onWaitingTick = {
                        listener.expect(1)
                        publisher.offerTick("t3", 0L)
                        listener.awaitDelivery()
                    },
                    onRefused = {},
                    performReset = { done -> done(true) },
                )
                clock.advanceTo(1_500L)
                assertEquals("ticks at 0 ms and 1,000 ms", listOf(0L, 1_000L), listener.tickTimesMs.toList())
                recording = false

                // Queued 2,000 ms tick sees !stillWaiting(), emits nothing, and cancels itself;
                // silence bound (armed at 1,000 ms + 3,000 ms = 4,000 ms) MUST fire at 4,000 ms.
                clock.advanceTo(4_000L)
                assertEquals("no tick emitted after recording stopped", listOf(0L, 1_000L), listener.tickTimesMs.toList())
                assertTrue("TAKE_SILENT_BOUND_MS still catches a wedged stop/cancel", listener.silenceBoundFired)
            } finally {
                publisher.close()
            }
        }

        // Subcase B: stopWatching()/close() cancels queued waitingTick and blocks even a late dequeued run.
        run {
            val posted = ArrayList<Runnable>()
            var removed = 0
            val manualScheduler = object : RouteScheduler {
                override fun post(runnable: Runnable) { posted += runnable }
                override fun postDelayed(runnable: Runnable, delayMs: Long) { posted += runnable }
                override fun removeCallbacks(runnable: Runnable) { removed++ }
            }
            val route = bluetoothRoute(manualScheduler)
            var ticks = 0
            route.armDeadline(
                locked = { it() },
                stillWaiting = { true },
                onWaitingTick = { ticks++ },
                onRefused = {},
                performReset = { done -> done(true) },
            )
            assertEquals("deadline and waiting tick were armed", 2, posted.size)
            val tickRunnable = posted[1]
            route.close(keepRoute = false)
            assertEquals("both deadline and waiting tick removed", 2, removed)
            val postedAfterClose = posted.size
            // Simulate a tick runnable that was already dequeued right as close() ran.
            tickRunnable.run()
            assertEquals("late dequeued tick emits nothing after close", 0, ticks)
            assertEquals("late dequeued tick does not reschedule itself", postedAfterClose, posted.size)
        }
    }

    /**
     * F-07 Product Outcome: `TakeRoute.reset` clears before selecting the exact live handle from
     * `availableCommunicationDevices`, handles Samsung port-ID re-enumeration via `InputDeviceResolver.communicationSinkFor`,
     * prefers an exact port-ID match when still offered, ignores non-sinks and wrong type/name devices,
     * skips clear/select when absent, and catches platform throws cleanly.
     */
    @Test
    fun resetClearsBeforeSelectingFreshCurrentHandleAcrossReenumeration() {
        // Case A: Samsung re-enumerated ID (42 -> 99); clear precedes select(fresh), stale handle rejected.
        run {
            val clock = VirtualClockScheduler()
            var holdCleared = 0
            val hold = RouteHold(clearCommunicationDevice = { holdCleared++ }, removeListener = {})
            val route = bluetoothRoute(clock, hold = hold)
            val original = FakeSink(id = 42, type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO, name = "Galaxy Buds")
            val nonSinkSameId = FakeSink(id = 42, type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO, name = "Galaxy Buds", isSink = false)
            val speaker = FakeSink(id = 1, type = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, name = "Phone")
            val wrongTransport = FakeSink(id = 50, type = AudioDeviceInfo.TYPE_BLE_HEADSET, name = "Galaxy Buds")
            val wrongName = FakeSink(id = 51, type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO, name = "Other Buds")
            val fresh = FakeSink(id = 99, type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO, name = "Galaxy Buds")
            val access = FakeCommunicationAccess(listOf(nonSinkSameId, speaker, wrongTransport, wrongName, fresh)) { device ->
                if (device === original) throw IllegalArgumentException("stale AudioDeviceInfo")
                device === fresh
            }

            route.armDeadline(
                locked = { it() },
                stillWaiting = { route.gate.state == LiveGate.State.WAITING },
                onWaitingTick = {},
                onRefused = {},
                performReset = { done ->
                    route.resetWith(
                        original = original.candidate(),
                        access = access,
                        locked = { it() },
                        stillWaiting = { route.gate.state == LiveGate.State.WAITING },
                        onComplete = done,
                    )
                },
            )
            clock.advanceTo(LiveGate.DEADLINE_MS)
            assertEquals(listOf("clear"), access.events)
            clock.advanceTo(LiveGate.DEADLINE_MS + TakeRoute.RESET_SETTLE_MS)
            assertEquals(listOf("clear", "select(99)"), access.events)
            assertSame("select received the exact current handle", fresh, access.selected)
            assertEquals(true, route.earbudFacts()?.resetDone)
            route.close(keepRoute = false)
            assertEquals("successful reset marked RouteHold communication ownership", 1, holdCleared)
        }

        // Case B: exact (isSink, id, type, name) match is preferred over another same-model headset.
        run {
            val clock = VirtualClockScheduler()
            val route = bluetoothRoute(clock)
            val original = FakeSink(id = 42, type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO, name = "Galaxy Buds")
            val otherPair = FakeSink(id = 99, type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO, name = "Galaxy Buds")
            val samePair = FakeSink(id = 42, type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO, name = "Galaxy Buds")
            val access = FakeCommunicationAccess(listOf(otherPair, samePair)) { true }

            assertTrue(route.resetWith(original.candidate(), access))
            assertEquals(listOf("clear"), access.events)
            clock.advanceTo(TakeRoute.RESET_SETTLE_MS)
            assertEquals(listOf("clear", "select(42)"), access.events)
            assertSame(samePair, access.selected)
        }

        // Case C: headset no longer offered -> no clear(), no select(), returns false.
        run {
            val clock = VirtualClockScheduler()
            var holdCleared = 0
            val hold = RouteHold(clearCommunicationDevice = { holdCleared++ }, removeListener = {})
            val route = bluetoothRoute(clock, hold = hold)
            val original = FakeSink(id = 42, type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO, name = "Galaxy Buds")
            val speaker = FakeSink(id = 1, type = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, name = "Phone")
            val access = FakeCommunicationAccess(listOf(speaker)) { true }

            assertFalse(route.resetWith(original.candidate(), access))
            assertEquals("no clear or select when sink is absent", emptyList<String>(), access.events)
            assertEquals("nothing scheduled when sink is absent", 0, clock.pendingCount)
            route.close(keepRoute = false)
            assertEquals("failed reset did not mark RouteHold", 0, holdCleared)
        }

        // Case D: select throws IllegalArgumentException -> caught, returns false, 2nd deadline still runs.
        run {
            val clock = VirtualClockScheduler()
            val route = bluetoothRoute(clock).also { it.anyReadReturned = true }
            val original = FakeSink(id = 42, type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO, name = "Galaxy Buds")
            val fresh = FakeSink(id = 99, type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO, name = "Galaxy Buds")
            val access = FakeCommunicationAccess(listOf(fresh)) { throw IllegalArgumentException("HAL rejected") }

            route.armDeadline(
                locked = { it() },
                stillWaiting = { route.gate.state == LiveGate.State.WAITING },
                onWaitingTick = {},
                onRefused = {},
                performReset = { done ->
                    route.resetWith(
                        original = original.candidate(),
                        access = access,
                        locked = { it() },
                        stillWaiting = { route.gate.state == LiveGate.State.WAITING },
                        onComplete = done,
                    )
                },
            )
            clock.advanceTo(LiveGate.DEADLINE_MS)
            assertEquals(listOf("clear"), access.events)
            clock.advanceTo(LiveGate.DEADLINE_MS + TakeRoute.RESET_SETTLE_MS)
            assertEquals(listOf("clear", "select(99)"), access.events)
            assertEquals(false, route.earbudFacts()?.resetDone)
            // Second deadline still fires at 2 * DEADLINE_MS and forces cleanly.
            clock.advanceTo(2 * LiveGate.DEADLINE_MS)
            assertEquals(LiveGate.State.FORCED, route.gate.state)
        }
    }

    /**
     * W2-04 P0-05 Product Outcome: route reset splits `clear()` and `select()` by 150 ms so the audio
     * broker settles before re-selecting, then refreshes `AudioRecord.setPreferredDevice(freshInput)` on
     * the re-enumerated input handle and clears `preferredRefused`. Also proves `stopWatching()` during
     * the 150 ms settle cancels the delayed `select()`.
     */
    @Test
    fun routeResetSplitsClearAndSelectBy150msAndRefreshesAudioRecordPreferredInput() {
        run {
            val clock = VirtualClockScheduler()
            val route = bluetoothRoute(clock).also { it.preferredRefused = true }
            val staleSink = FakeSink(id = 101, type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO, name = "Galaxy Buds", isSink = true)
            val freshSink = FakeSink(id = 202, type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO, name = "Galaxy Buds", isSink = true)
            val unrelatedInput = FakeSink(id = 301, type = AudioDeviceInfo.TYPE_BUILTIN_MIC, name = "Phone", isSink = false)
            val freshInput = FakeSink(id = 303, type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO, name = "Galaxy Buds", isSink = false)
            val access = FakeCommunicationAccess(
                offered = listOf(freshSink),
                inputs = listOf(unrelatedInput, freshInput),
                onSetPreferredInput = { it === freshInput },
                onSelect = { it === freshSink },
            )

            route.armDeadline(
                locked = { it() },
                stillWaiting = { route.gate.state == LiveGate.State.WAITING },
                onWaitingTick = {},
                onRefused = {},
                performReset = { done ->
                    route.resetWith(
                        original = staleSink.candidate(),
                        access = access,
                        locked = { it() },
                        stillWaiting = { route.gate.state == LiveGate.State.WAITING },
                        onComplete = done,
                    )
                },
            )

            // At 3,500 ms: clear ran immediately; select and setPreferredInput must NOT have run yet.
            clock.advanceTo(LiveGate.DEADLINE_MS)
            assertEquals(listOf("clear"), access.events)
            assertEquals(null, access.selected)
            assertEquals(null, access.preferredInput)

            // Still before 150 ms settle (3,649 ms): still waiting.
            clock.advanceTo(LiveGate.DEADLINE_MS + TakeRoute.RESET_SETTLE_MS - 1L)
            assertEquals(listOf("clear"), access.events)

            // At 3,650 ms (150 ms after clear): select(202) then setPreferredInput(303) run in order.
            clock.advanceTo(LiveGate.DEADLINE_MS + TakeRoute.RESET_SETTLE_MS)
            assertEquals(listOf("clear", "select(202)", "preferred(303)"), access.events)
            assertSame(freshSink, access.selected)
            assertSame(freshInput, access.preferredInput)
            assertFalse("successful preferred refresh clears preferredRefused", route.preferredRefused)
            assertEquals(true, route.earbudFacts()?.resetDone)
        }

        // Cancelling during the 150 ms settle removes the pending select cleanly.
        run {
            val clock = VirtualClockScheduler()
            val route = bluetoothRoute(clock)
            val sink = FakeSink(id = 202, type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO, name = "Galaxy Buds", isSink = true)
            val access = FakeCommunicationAccess(offered = listOf(sink)) { true }
            assertTrue(route.resetWith(sink.candidate(), access))
            assertEquals(listOf("clear"), access.events)
            route.stopWatching()
            clock.advanceTo(TakeRoute.RESET_SETTLE_MS + 100L)
            assertEquals("stopWatching cancelled delayed select during settle", listOf("clear"), access.events)
        }
    }

    /**
     * W2-04 P0-05 Product Outcome: LE Audio (`TYPE_BLE_HEADSET`) refusal falls back to a same-name classic
     * SCO source/sink pair (never mismatched names), and the second deadline refuses instead of forcing
     * whenever `anyReadReturned` is false or `preferredRefused` is true.
     */
    @Test
    fun bleHeadsetRefusalFallsBackToSameNameClassicScoAndNoReadRefusesForce() {
        // (a) LE Audio -> same-name classic SCO fallback matching.
        val bleSource = InputDeviceCandidate(10, AudioDeviceInfo.TYPE_BLE_HEADSET, "Galaxy Buds3 Pro", isSource = true, isSink = false)
        val scoSource = InputDeviceCandidate(11, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "Galaxy Buds3 Pro", isSource = true, isSink = false)
        val otherScoSource = InputDeviceCandidate(12, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "Other Buds", isSource = true, isSink = false)
        val scoSink = InputDeviceCandidate(21, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "Galaxy Buds3 Pro", isSource = false, isSink = true)
        val otherScoSink = InputDeviceCandidate(22, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "Other Buds", isSource = false, isSink = true)
        val matched = InputDeviceResolver.bluetoothScoFallbackFor(
            target = bleSource,
            sources = listOf(bleSource, otherScoSource, scoSource),
            sinks = listOf(otherScoSink, scoSink),
        )
        assertEquals(scoSource to scoSink, matched)
        assertEquals(
            "mismatched names must not fall back",
            null,
            InputDeviceResolver.bluetoothScoFallbackFor(bleSource, listOf(bleSource, otherScoSource), listOf(otherScoSink)),
        )
        assertEquals(
            "missing SCO sink must not fall back",
            null,
            InputDeviceResolver.bluetoothScoFallbackFor(bleSource, listOf(bleSource, scoSource), listOf(otherScoSink)),
        )
        assertEquals(
            "non-BLE target does not invoke LE->SCO fallback",
            null,
            InputDeviceResolver.bluetoothScoFallbackFor(scoSource, listOf(scoSource), listOf(scoSink)),
        )

        // (b) Second deadline with anyReadReturned = false refuses instead of forcing a dead route.
        run {
            val clock = VirtualClockScheduler()
            val route = bluetoothRoute(clock).also { it.anyReadReturned = false }
            var refused = false
            route.armDeadline(
                locked = { it() },
                stillWaiting = { !refused && route.gate.state == LiveGate.State.WAITING },
                onWaitingTick = {},
                onRefused = { refused = true },
                performReset = { done -> done(true) },
            )
            clock.advanceTo(2 * LiveGate.DEADLINE_MS)
            assertTrue("zero reads returned must refuse rather than FORCE", refused)
            assertEquals(LiveGate.State.WAITING, route.gate.state)
        }

        // (c) Second deadline with preferredRefused = true refuses even if reads arrived.
        run {
            val clock = VirtualClockScheduler()
            val route = bluetoothRoute(clock).also {
                it.anyReadReturned = true
                it.preferredRefused = true
            }
            var refused = false
            route.armDeadline(
                locked = { it() },
                stillWaiting = { !refused && route.gate.state == LiveGate.State.WAITING },
                onWaitingTick = {},
                onRefused = { refused = true },
                performReset = { done -> done(true) },
            )
            clock.advanceTo(2 * LiveGate.DEADLINE_MS)
            assertTrue("refused preferred device must refuse rather than FORCE", refused)
            assertEquals(LiveGate.State.WAITING, route.gate.state)
        }
    }
}
