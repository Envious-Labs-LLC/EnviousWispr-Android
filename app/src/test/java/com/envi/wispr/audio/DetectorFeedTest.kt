package com.envi.wispr.audio

import android.content.ServiceConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Product Outcome (testing-philosophy.md): when this fails, a full `DetectorFeed` ring invokes `onStatus`
 * (allocating/enqueueing) on `AudioCaptureThread`, a failed `bindService` leaks its `ServiceConnection`,
 * `onServiceDisconnected` leaves `:vad` bound to respawn for a dead take, or `SilenceFeederThread` still
 * polls with 20 ms `Thread.sleep` wakeups instead of parking with `LockSupport`.
 *
 * Uses deterministic `CountDownLatch` handshakes with fail-fast deadlines and zero sleeps.
 */
class DetectorFeedTest {

    @Test
    fun overflowDoesNotInvokeOnStatusOnCaptureThreadAndDisconnectUnbindsWithout20msSpin() {
        // (a) Ring overflow sets flag + unparks feeder without calling onStatus on AudioCaptureThread.
        run {
            val statusLatch = CountDownLatch(1)
            val statusThread = AtomicReference<String?>(null)
            val statuses = CopyOnWriteArrayList<Int>()
            val unbinds = AtomicInteger(0)
            val live = AtomicBoolean(true)

            val feed = DetectorFeed(
                tag = "test",
                autoStop = true,
                bind = { true },
                unbind = { unbinds.incrementAndGet() },
                onStatus = { status ->
                    statusThread.set(Thread.currentThread().name)
                    statuses += status
                    statusLatch.countDown()
                },
            )
            feed.start(
                pauseSeconds = 1.5f,
                token = 1L,
                takeId = "t-overflow",
                isCurrent = { true },
                stillLive = { live.get() },
                endOnSilence = {},
            )

            val captureFinished = CountDownLatch(1)
            val block = ByteArray(DetectorFeed.READ_BLOCK_BYTES)
            val captureThread = Thread({
                try {
                    repeat(DetectorFeed.RING_BLOCKS + 1) { index ->
                        feed.offer(block, block.size, index.toLong() * block.size)
                    }
                } finally {
                    captureFinished.countDown()
                }
            }, "AudioCaptureThread")
            captureThread.start()
            assertTrue("capture offer completed", captureFinished.await(10, TimeUnit.SECONDS))
            assertTrue("feeder woke via unpark and emitted onStatus", statusLatch.await(10, TimeUnit.SECONDS))
            assertNotEquals("onStatus must never run on AudioCaptureThread", "AudioCaptureThread", statusThread.get())
            assertEquals("onStatus ran on SilenceFeederThread", "SilenceFeederThread", statusThread.get())
            assertEquals(listOf(AudioCaptureService.SILENCE_STATUS_UNAVAILABLE), statuses.toList())
            assertEquals(AudioCaptureService.SILENCE_STATUS_UNAVAILABLE, feed.status)

            live.set(false)
            feed.close(unbindNow = true)
            assertEquals("connection unbound once", 1, unbinds.get())
        }

        // (b) bind() returning false still calls unbind(connection) once to release the ServiceConnection.
        run {
            val capturedConn = AtomicReference<ServiceConnection?>(null)
            val unbinds = AtomicInteger(0)
            val feed = DetectorFeed(
                tag = "test",
                autoStop = true,
                bind = { conn -> capturedConn.set(conn); false },
                unbind = { conn ->
                    if (conn === capturedConn.get()) unbinds.incrementAndGet()
                },
            )
            feed.start(
                pauseSeconds = 1.5f,
                token = 2L,
                takeId = "t-bind-false",
                isCurrent = { true },
                stillLive = { true },
                endOnSilence = {},
            )
            assertEquals("bind=false must still unbind the connection once", 1, unbinds.get())
            assertEquals(AudioCaptureService.SILENCE_STATUS_UNAVAILABLE, feed.status)
        }

        // (c) onServiceDisconnected unbinds immediately (and only once even after close).
        run {
            val capturedConn = AtomicReference<ServiceConnection?>(null)
            val unbinds = AtomicInteger(0)
            val feed = DetectorFeed(
                tag = "test",
                autoStop = true,
                bind = { conn -> capturedConn.set(conn); true },
                unbind = { conn ->
                    if (conn === capturedConn.get()) unbinds.incrementAndGet()
                },
            )
            feed.start(
                pauseSeconds = 1.5f,
                token = 3L,
                takeId = "t-disconnect",
                isCurrent = { true },
                stillLive = { true },
                endOnSilence = {},
            )
            checkNotNull(capturedConn.get()).onServiceDisconnected(null)
            assertEquals("onServiceDisconnected must unbind immediately", 1, unbinds.get())
            assertEquals(AudioCaptureService.SILENCE_STATUS_UNAVAILABLE, feed.status)
            feed.close(unbindNow = true)
            assertEquals("close after disconnect does not double-unbind", 1, unbinds.get())
        }

        // (d) Drift check: LockSupport.parkNanos replaces 20 ms Thread.sleep polling.
        val source = File("src/main/java/com/envi/wispr/audio/DetectorFeed.kt").readText()
        assertTrue("DetectorFeed must park with LockSupport.parkNanos", source.contains("LockSupport.parkNanos("))
        assertFalse("DetectorFeed must not busy-sleep with Thread.sleep", source.contains("Thread.sleep("))
    }
}
