package com.envi.wispr.audio

import android.media.AudioManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.PriorityQueue
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Product Outcome (testing-philosophy.md): when this fails, a phone/VoIP call or sustained `isClientSilenced`
 * event either loses spoken words or fires on a transient blip, a dead HAL zero-read stalls CPU at 100%,
 * an odd `AudioRecord.read` misaligns 16-bit PCM frames, `Short.MIN_VALUE` overflows amplitude above 1.0f,
 * or concurrent `LiveGate.offer` and `LiveGate.force` both claim victory.
 *
 * Uses a deterministic virtual clock and `CyclicBarrier` synchronization with zero sleeps.
 */
class AudioCallInterruptionAndCaptureLoopTest {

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

    private class VirtualClockScheduler : RouteScheduler {
        var nowMs: Long = 0L
            private set
        private var nextSeq = 0L
        private val queue = PriorityQueue<ScheduledTask>()

        override fun post(runnable: Runnable) = postDelayed(runnable, 0L)

        override fun postDelayed(runnable: Runnable, delayMs: Long) {
            queue.add(ScheduledTask(nowMs + delayMs.coerceAtLeast(0L), nextSeq++, runnable))
        }

        override fun removeCallbacks(runnable: Runnable) {
            queue.forEach { if (it.runnable === runnable) it.cancelled = true }
            queue.removeIf { it.cancelled }
        }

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

    @Test
    fun callInterruptionPreservesSpokenWordsSkipsGraceAndWarmHoldAndSilencedDebounceIgnoresTransientBlip() {
        // (a) Append-only INTERRUPTED_CALL = 5 transcribes as Manual while skipping grace and WarmHold.
        assertEquals(5, CaptureEnding.INTERRUPTED_CALL)
        assertTrue(CaptureEnding.fromAidl(CaptureEnding.INTERRUPTED_CALL).transcribes)
        assertEquals(CaptureEnding.Manual, CaptureEnding.fromAidl(CaptureEnding.INTERRUPTED_CALL))
        assertTrue(CaptureEnding.isCallInterrupted(5))
        assertFalse(CaptureEnding.isCallInterrupted(CaptureEnding.MANUAL))
        assertTrue(AudioCaptureService.isCallAudioMode(AudioManager.MODE_IN_CALL))
        assertTrue(AudioCaptureService.isCallAudioMode(AudioManager.MODE_RINGTONE))
        assertFalse(AudioCaptureService.isCallAudioMode(AudioManager.MODE_NORMAL))
        assertFalse(AudioCaptureService.isCallAudioMode(AudioManager.MODE_IN_COMMUNICATION))
        assertEquals(
            AudioCaptureService.TERMINAL_REASON_INTERRUPTED_CALL to null,
            AudioCaptureService.callInterruptionOutcome(liveVisible = true),
        )
        assertEquals(
            AudioCaptureService.TERMINAL_REASON_ERROR to AudioCaptureService.START_FAILURE_CALL_ACTIVE,
            AudioCaptureService.callInterruptionOutcome(liveVisible = false),
        )

        // (b) isClientSilenced debounce ignores transient 200 ms blip and fires at >= 500 ms.
        val clock = VirtualClockScheduler()
        var interruptions = 0
        val debounce = AudioCaptureService.SilencedDebounce(clock) { interruptions++ }

        debounce.onSilencedChanged(true)
        clock.advanceTo(200L)
        debounce.onSilencedChanged(false)
        clock.advanceTo(1_000L)
        assertEquals("transient 200 ms silenced blip must keep take live", 0, interruptions)

        debounce.onSilencedChanged(true)
        clock.advanceTo(1_499L)
        assertEquals("must not fire before 500 ms debounce", 0, interruptions)
        clock.advanceTo(1_500L)
        assertEquals("sustained >= 500 ms silencing fires exactly once", 1, interruptions)
        debounce.onSilencedChanged(true)
        clock.advanceTo(3_000L)
        assertEquals("subsequent callbacks after firing do not re-trigger", 1, interruptions)

        // Cancelled debounce never fires even if sustained past 500 ms.
        var cancelledFires = 0
        val cancelled = AudioCaptureService.SilencedDebounce(clock) { cancelledFires++ }
        cancelled.onSilencedChanged(true)
        clock.advanceTo(3_250L)
        cancelled.cancel()
        clock.advanceTo(5_000L)
        assertEquals(0, cancelledFires)

        // (c) Capture-loop helpers: 10 consecutive zero-byte reads throw IOException; odd reads align; Short.MIN_VALUE clamps to 1.0f.
        val aligner = AudioCaptureService.PcmReadAligner()
        val buf = ByteArray(PcmAudio.READ_CHUNK_BYTES)
        repeat(AudioCaptureService.MAX_CONSECUTIVE_ZERO_READS - 1) {
            assertEquals(0, aligner.accept(buf, 0))
        }
        // Any positive read resets the consecutive-zero streak.
        assertEquals(4, aligner.accept(buf, 4))
        repeat(AudioCaptureService.MAX_CONSECUTIVE_ZERO_READS - 1) {
            assertEquals(0, aligner.accept(buf, 0))
        }
        try {
            aligner.accept(buf, 0)
            fail("10th consecutive zero-byte read must throw IOException")
        } catch (_: IOException) {
            // expected
        }

        // Odd-byte carry across 513 -> 511 -> 1 -> 2 -> 1 preserves exact 16-bit PCM byte continuity.
        val streamAligner = AudioCaptureService.PcmReadAligner()
        val expectedPcm = ByteArray(1_028) { i -> ((i * 37 + 13) and 0xFF).toByte() }
        val collected = ByteArrayOutputStream()
        val readSizes = intArrayOf(513, 511, 1, 2, 1)
        var offset = 0
        val scratch = ByteArray(PcmAudio.READ_CHUNK_BYTES)
        for (len in readSizes) {
            System.arraycopy(expectedPcm, offset, scratch, 0, len)
            offset += len
            val aligned = streamAligner.accept(scratch, len)
            assertEquals("aligned output must always be even", 0, aligned % 2)
            if (aligned > 0) collected.write(scratch, 0, aligned)
        }
        assertArrayEquals("odd reads must preserve exact 16-bit sample continuity", expectedPcm, collected.toByteArray())

        // Short.MIN_VALUE (-32768 = 0x00, 0x80 LE) clamps peak & average to exactly 1.0f (never > 1.0f).
        val minValBuf = byteArrayOf(0x00, 0x80.toByte(), 0x00, 0x80.toByte())
        val minLevels = AudioCaptureService.computePcmLevels(minValBuf, minValBuf.size)
        assertEquals(1.0f, AudioCaptureService.unpackPeakLevel(minLevels), 0f)
        assertEquals(1.0f, AudioCaptureService.unpackAverageLevel(minLevels), 0f)

        val zeroBuf = ByteArray(8)
        val zeroLevels = AudioCaptureService.computePcmLevels(zeroBuf, zeroBuf.size)
        assertEquals(0.0f, AudioCaptureService.unpackPeakLevel(zeroLevels), 0f)
        assertEquals(0.0f, AudioCaptureService.unpackAverageLevel(zeroLevels), 0f)

        // Drift check: RecordingSoundOutput skips chimes whenever audioManager.mode != MODE_NORMAL.
        val soundOutput = File("src/main/java/com/envi/wispr/audio/RecordingSoundOutput.kt").readText()
        assertTrue(
            "RecordingSoundOutput.Clip.play must skip chime when audio mode != MODE_NORMAL",
            soundOutput.contains("if (audioManager.mode != AudioManager.MODE_NORMAL)"),
        )
    }

    @Test
    fun liveGateConcurrentOfferAndForceCommitExactlyOneTerminalState() {
        val loudBytes = ByteArray(LiveGate.WINDOW_SAMPLES * LiveGate.WINDOWS_REQUIRED * PcmAudio.BYTES_PER_SAMPLE)
        for (i in 0 until LiveGate.WINDOW_SAMPLES * LiveGate.WINDOWS_REQUIRED) {
            val sample = if (i % 2 == 0) 200 else -200
            loudBytes[i * 2] = (sample and 0xFF).toByte()
            loudBytes[i * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
        }

        repeat(500) { iteration ->
            val gate = LiveGate(gated = true)
            // Advance through the first window + all but the final sample of the second window so offer()
            // and force() collide on the exact single CAS transition.
            val prefixBytes = (LiveGate.WINDOW_SAMPLES * LiveGate.WINDOWS_REQUIRED - 1) * PcmAudio.BYTES_PER_SAMPLE
            assertFalse(gate.offer(loudBytes, prefixBytes, admissible = true))
            val finalSample = loudBytes.copyOfRange(prefixBytes, loudBytes.size)

            val barrier = CyclicBarrier(2)
            val offerWon = AtomicBoolean(false)
            val forceWon = AtomicBoolean(false)

            val offerThread = Thread {
                barrier.await(10, TimeUnit.SECONDS)
                offerWon.set(gate.offer(finalSample, finalSample.size, admissible = true))
            }
            val forceThread = Thread {
                barrier.await(10, TimeUnit.SECONDS)
                forceWon.set(gate.force())
            }
            offerThread.start()
            forceThread.start()
            offerThread.join(10_000)
            forceThread.join(10_000)
            assertFalse("offerThread finished", offerThread.isAlive)
            assertFalse("forceThread finished", forceThread.isAlive)

            val o = offerWon.get()
            val f = forceWon.get()
            assertTrue("iteration $iteration: exactly one of offer ($o) or force ($f) must win", o xor f)
            val expectedState = if (o) LiveGate.State.READY else LiveGate.State.FORCED
            assertEquals("iteration $iteration: final state must match winner", expectedState, gate.state)
        }
    }

    @Test
    fun delayedSweepSkipsDeletionWhenNewerTakeAdvancedEpochAndDeletesOrphanWhenCurrent() {
        val dir = File.createTempFile("capture-sweep-test", "").apply { delete(); mkdirs() }
        try {
            val orphan = File(dir, CaptureFiles.nameFor("take-0", 1L)).apply { writeBytes(byteArrayOf(1, 2)) }
            val take1 = File(dir, CaptureFiles.nameFor("take-1", 2L)).apply { writeBytes(byteArrayOf(3, 4)) }
            val take2 = File(dir, CaptureFiles.nameFor("take-2", 3L)).apply { writeBytes(byteArrayOf(5, 6)) }
            val legacy = File(dir, CaptureFiles.nameFor("", 4L)).apply { writeBytes(byteArrayOf(7, 8)) }

            // Take 1's sweep runs late after Take 2 already incremented epoch (1 -> 2) and opened take2:
            // must NOT delete take2 (or anything else).
            val (lateRemoved, lateFailed) = AudioCaptureService.sweepProductionFiles(
                dir = dir,
                keep = take1.name,
                expectedEpoch = 1L,
                currentEpoch = { 2L },
            )
            assertEquals(0, lateRemoved)
            assertEquals(0, lateFailed)
            assertTrue("Take 2's active PCM file survived Take 1's delayed sweep", take2.exists())
            assertTrue(take1.exists())
            assertTrue(orphan.exists())
            assertTrue(legacy.exists())

            // Take 2's own sweep runs while currentEpoch == 2: removes orphan and take1, keeps take2 and legacy.
            val (removed, failed) = AudioCaptureService.sweepProductionFiles(
                dir = dir,
                keep = take2.name,
                expectedEpoch = 2L,
                currentEpoch = { 2L },
            )
            assertEquals(2, removed)
            assertEquals(0, failed)
            assertFalse(orphan.exists())
            assertFalse(take1.exists())
            assertTrue("Take 2's own file kept", take2.exists())
            assertTrue("Legacy capture file untouched", legacy.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
