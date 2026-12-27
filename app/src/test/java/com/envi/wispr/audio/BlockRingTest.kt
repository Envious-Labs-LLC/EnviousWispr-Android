package com.envi.wispr.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Product Outcome & Drift Guard: proves lock-free BlockRing FIFO order, full-ring refusal, wraparound tags,
 * concurrent producer/consumer tear-freedom, and source-level publication ordering.
 */
class BlockRingTest {

    private fun block(fill: Byte, size: Int = 16) = ByteArray(size) { fill }

    @Test
    fun blocksComeOutInTheOrderTheyWentIn() {
        val ring = BlockRing(capacity = 4, blockBytes = 16)
        (1..4).forEach { assertTrue(ring.offer(block(it.toByte()), 16, 0L)) }

        val out = ByteArray(16)
        (1..4).forEach { expected ->
            assertEquals(16, ring.poll(out))
            assertEquals("order must be preserved", expected.toByte(), out[0])
        }
        assertEquals(-1, ring.poll(out))
    }

    @Test
    fun aFullRingRefusesRatherThanBlocksOrOverwrites() {
        // The capture thread cannot wait, and it cannot be allowed to clobber a block the detector has
        // not read. Refusing is what lets the caller give up on auto-stop instead of losing audio.
        val ring = BlockRing(capacity = 2, blockBytes = 16)
        assertTrue(ring.offer(block(1), 16, 0L))
        assertTrue(ring.offer(block(2), 16, 0L))
        assertFalse("the third offer must be refused", ring.offer(block(3), 16, 0L))

        val out = ByteArray(16)
        ring.poll(out)
        assertEquals("the refused block must not have overwritten the queued one", 1.toByte(), out[0])
        ring.poll(out)
        assertEquals(2.toByte(), out[0])
    }

    @Test
    fun makingRoomLetsTheProducerContinue() {
        val ring = BlockRing(capacity = 2, blockBytes = 16)
        ring.offer(block(1), 16, 0L)
        ring.offer(block(2), 16, 0L)
        assertFalse(ring.offer(block(3), 16, 0L))

        val out = ByteArray(16)
        ring.poll(out)
        assertTrue("a freed slot is reusable", ring.offer(block(3), 16, 0L))
    }

    @Test
    fun clearingDropsTheQueueWithoutLosingLaterBlocks() {
        val ring = BlockRing(capacity = 4, blockBytes = 16)
        ring.offer(block(1), 16, 0L)
        ring.offer(block(2), 16, 0L)
        ring.clear()
        assertEquals(0, ring.size)

        val out = ByteArray(16)
        assertEquals(-1, ring.poll(out))
        assertTrue(ring.offer(block(9), 16, 0L))
        assertEquals(16, ring.poll(out))
        assertEquals(9.toByte(), out[0])
    }

    @Test
    fun eachBlockComesOutWithTheTagItWentInWithAcrossAWrap() {
        // The analyser reads the tag as the block's position in the take. A tag on the wrong block would
        // reset its window at the wrong moment, or fail to reset it at the right one.
        val ring = BlockRing(capacity = 3, blockBytes = 16)
        val out = ByteArray(16)
        var expected = 0L
        repeat(7) { round ->
            assertTrue(ring.offer(block(round.toByte()), 16, round * 1024L))
            if (round % 2 == 1) {
                repeat(2) {
                    assertEquals(16, ring.poll(out))
                    assertEquals("the block's own tag", expected * 1024L, ring.lastPolledTag)
                    assertEquals("and its own bytes", expected.toByte(), out[0])
                    expected++
                }
            }
        }
        assertEquals(16, ring.poll(out))
        assertEquals(6 * 1024L, ring.lastPolledTag)
    }

    @Test
    fun theTagIsPublishedWithTheBytesNotAfterThem() {
        // A sequential test cannot see publication order (validation-discipline.md
        // RULE: a-single-threaded-test-cannot-distinguish-atomic-from-check-then-act), so it is asserted
        // at the source: bytes, length and tag land before the write index moves, and the consumer copies
        // bytes and tag out before the read index moves.
        val source = java.io.File("src/main/java/com/envi/wispr/audio/BlockRing.kt").readText()
        val offer = source.substringAfter("fun offer(").substringBefore("\n    }")
        assertTrue(offer.indexOf("tags[slot] = tag") < offer.indexOf("writeIndex.set(write + 1)"))
        assertTrue(offer.indexOf("System.arraycopy(source") < offer.indexOf("writeIndex.set(write + 1)"))
        val poll = source.substringAfter("fun poll(").substringBefore("\n    }")
        assertTrue(poll.indexOf("lastPolledTag = tags[slot]") < poll.indexOf("readIndex.set(read + 1)"))
        assertTrue(poll.indexOf("System.arraycopy(slots[slot]") < poll.indexOf("readIndex.set(read + 1)"))
        assertTrue(poll.indexOf("slots[slot].fill(0)") < poll.indexOf("readIndex.set(read + 1)"))
    }

    /**
     * Product Outcome: consumed slots and unread slots after producer stop contain zero plaintext bytes,
     * and RecoveryAudioWriter abandons immediately when its storage lease fails.
     */
    @Test
    fun pollZeroesConsumedSlotAndScrubClearsAllUnreadPlaintextBuffers() {
        val ring = BlockRing(capacity = 4, blockBytes = 16)
        assertTrue(ring.offer(block(0x5A, 16), 16, 0L))
        assertTrue(ring.offer(block(0x3C, 16), 16, 16L))
        assertFalse(ring.allSlotsZeroed())

        val dest = ByteArray(16)
        assertEquals(16, ring.poll(dest))
        assertTrue("polled block bytes preserved", dest.all { it == 0x5A.toByte() })
        assertFalse("unread second slot still held before scrub", ring.allSlotsZeroed())

        ring.scrubAfterProducerStopped()
        assertTrue("every ring slot must be zeroed after scrub", ring.allSlotsZeroed())
        assertEquals(-1, ring.poll(dest))

        var closeCount = 0
        val failingHandle = object : com.envi.wispr.recovery.RecoveryAudioWriterHandle {
            override val firstSample: Long? = null
            override val sampleCount: Int = 0
            override fun appendOnWorker(startSample: Long, pcm: ByteArray) {
                throw java.io.IOException("disk full")
            }
            override fun completeOnWorker(endSample: Long): Boolean = false
            override fun closeOnWorker(): com.envi.wispr.recovery.RecoveryClaimRelease {
                closeCount++
                return com.envi.wispr.recovery.RecoveryClaimRelease.RELEASED
            }
        }
        val lease = com.envi.wispr.recovery.RecoveryAudioStore.AudioWriterLease(failingHandle)
        val writer = com.envi.wispr.recovery.RecoveryAudioWriter.startOnWorker(lease)!!
        val chunk = ByteArray(com.envi.wispr.audio.PcmAudio.READ_CHUNK_BYTES) { 0x42 }
        writer.offer(chunk, chunk.size, 0L)
        writer.finishOnCaptureClosed(chunk.size.toLong(), complete = false)
        val outcome = writer.completion.get(5, TimeUnit.SECONDS)
        assertTrue("writer must mark abandoned on worker error", writer.isAbandoned)
        assertTrue("outcome must report failed", outcome.failed)
        assertEquals(1, closeCount)
        assertTrue("writer ring must be scrubbed on producer-closed exit", writer.allRingSlotsZeroed())

        // Healthy writer reports failed=false even though post-exit abandoned is true.
        val healthyHandle = object : com.envi.wispr.recovery.RecoveryAudioWriterHandle {
            override var firstSample: Long? = null
            override var sampleCount: Int = 0
            override fun appendOnWorker(startSample: Long, pcm: ByteArray) {
                if (firstSample == null) firstSample = startSample
                sampleCount += pcm.size / 2
            }
            override fun completeOnWorker(endSample: Long): Boolean = true
            override fun closeOnWorker(): com.envi.wispr.recovery.RecoveryClaimRelease =
                com.envi.wispr.recovery.RecoveryClaimRelease.RELEASED
        }
        val healthyWriter = com.envi.wispr.recovery.RecoveryAudioWriter.startOnWorker(
            com.envi.wispr.recovery.RecoveryAudioStore.AudioWriterLease(healthyHandle),
        )!!
        healthyWriter.offer(chunk, chunk.size, 0L)
        healthyWriter.finishOnCaptureClosed(chunk.size.toLong(), complete = true)
        val healthyOutcome = healthyWriter.completion.get(5, TimeUnit.SECONDS)
        assertFalse("healthy writer outcome must report failed=false", healthyOutcome.failed)
        assertTrue("healthy writer outcome must report completedCapture=true", healthyOutcome.completedCapture)
        assertTrue("healthy writer ring must be scrubbed", healthyWriter.allRingSlotsZeroed())

        // Error exit BEFORE finishOnCaptureClosed still scrubs unread PCM once finishOnCaptureClosed arrives.
        val appendEntered = CountDownLatch(1)
        val allowAppendThrow = CountDownLatch(1)
        val expectedIoFailure = java.util.concurrent.atomic.AtomicBoolean(false)
        val earlyFailHandle = object : com.envi.wispr.recovery.RecoveryAudioWriterHandle {
            override val firstSample: Long? = null
            override val sampleCount: Int = 0
            override fun appendOnWorker(startSample: Long, pcm: ByteArray) {
                appendEntered.countDown()
                if (!allowAppendThrow.await(30, TimeUnit.SECONDS)) {
                    throw AssertionError("append throw gate timed out")
                }
                expectedIoFailure.set(true)
                throw java.io.IOException("early disk full")
            }
            override fun completeOnWorker(endSample: Long): Boolean = false
            override fun closeOnWorker(): com.envi.wispr.recovery.RecoveryClaimRelease =
                com.envi.wispr.recovery.RecoveryClaimRelease.RELEASED
        }
        val earlyWriter = com.envi.wispr.recovery.RecoveryAudioWriter.startOnWorker(
            com.envi.wispr.recovery.RecoveryAudioStore.AudioWriterLease(earlyFailHandle),
        )!!
        val chunksPerFrame = com.envi.wispr.recovery.RecoveryFrameLimits.PAYLOAD_BYTES / com.envi.wispr.audio.PcmAudio.READ_CHUNK_BYTES
        var pos = 0L
        try {
            repeat(chunksPerFrame) {
                earlyWriter.offer(chunk, chunk.size, pos)
                pos += chunk.size
            }
            assertTrue("worker must enter appendOnWorker on full 32 KiB frame", appendEntered.await(10, TimeUnit.SECONDS))
            // Queue one more unread block while appendOnWorker is blocked, then let append throw.
            earlyWriter.offer(chunk, chunk.size, pos)
            pos += chunk.size
        } finally {
            allowAppendThrow.countDown()
        }
        val earlyOutcome = earlyWriter.completion.get(10, TimeUnit.SECONDS)
        assertTrue("worker must throw the scripted IOException, not a gate timeout", expectedIoFailure.get())
        assertTrue(earlyOutcome.failed)
        assertFalse("unread PCM must still sit in the ring before finishOnCaptureClosed", earlyWriter.allRingSlotsZeroed())
        earlyWriter.finishOnCaptureClosed(pos, complete = false)
        assertTrue("late finishOnCaptureClosed must scrub unread ring slots after early writer exit", earlyWriter.allRingSlotsZeroed())
    }

    @Test
    fun aProducerAndConsumerRunningAtOnceNeverTearABlock() {
        // A block half written by the producer and half read by the consumer would be audio that never
        // existed, and the detector would score it. Raced, because a single-threaded test cannot see it.
        val blockBytes = 64
        val ring = BlockRing(capacity = 8, blockBytes = blockBytes)
        val total = 20_000
        val start = CountDownLatch(1)
        val finished = CountDownLatch(2)
        var torn = 0
        var received = 0

        val producer = Thread {
            start.await()
            var value = 1
            var sent = 0
            while (sent < total) {
                // Every byte of a block carries the same value, so any mixture is a tear.
                if (ring.offer(ByteArray(blockBytes) { value.toByte() }, blockBytes, 0L)) {
                    sent++
                    value = if (value == 127) 1 else value + 1
                }
            }
            finished.countDown()
        }

        val consumer = Thread {
            start.await()
            val out = ByteArray(blockBytes)
            while (received < total) {
                if (ring.poll(out) > 0) {
                    val first = out[0]
                    if (out.any { it != first }) torn++
                    received++
                }
            }
            finished.countDown()
        }

        producer.start()
        consumer.start()
        start.countDown()
        assertTrue("both threads finished", finished.await(30, TimeUnit.SECONDS))
        assertEquals("no block may be read half written", 0, torn)
        assertEquals(total, received)
    }
}
