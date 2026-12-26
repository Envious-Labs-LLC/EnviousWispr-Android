package com.envi.wispr.asr

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** The allocation-free step helpers answer exactly what the copying code they replaced answered. */
class TdtModelHotPathTest {
    @Test fun frameMajorColumnsMatchTheOldStridedGatherForHeapSlicedAndDirectBuffers() {
        val random = Random(7)
        for ((dims, total) in listOf(0 to 0, 1 to 1, 3 to 5, 1024 to 47, 7 to 1)) {
            val source = FloatArray(dims * total) { random.nextFloat() * 2 - 1 }
            val padded = FloatArray(source.size + 5) { Float.NaN }
            source.copyInto(padded, destinationOffset = 3)
            val slicedHeap = FloatBuffer.wrap(padded, 3, source.size).slice()
            val positionedHeap = FloatBuffer.wrap(padded).apply { position(3); limit(3 + source.size) }
            val buffers = listOf(FloatBuffer.wrap(source), slicedHeap, positionedHeap, direct(source))
            for (buffer in buffers) {
                val out = TdtModel.frameMajor(buffer, dims, total)
                assertEquals(dims * total, out.size)
                for (frame in 0 until total) {
                    val old = FloatArray(dims) { d -> source[d * total + frame] }
                    assertArrayEquals(old, out.copyOfRange(frame * dims, frame * dims + dims), 0f)
                }
            }
        }
    }

    @Test fun frameMajorRejectsShortOrNegativeShapes() {
        assertThrows(IllegalArgumentException::class.java) { TdtModel.frameMajor(FloatBuffer.wrap(FloatArray(5)), 2, 3) }
        assertThrows(IllegalArgumentException::class.java) { TdtModel.frameMajor(FloatBuffer.wrap(FloatArray(6)), -1, 3) }
        assertThrows(IllegalArgumentException::class.java) { TdtModel.frameMajor(FloatBuffer.wrap(FloatArray(6)), 2, -1) }
    }

    @Test fun argmaxMatchesTheOldArrayScanIncludingTiesNaNAndEmptyRanges() {
        val random = Random(11)
        repeat(500) { trial ->
            val size = 1 + random.nextInt(40)
            // Few distinct values force ties; NaN and infinities appear too.
            val scores = FloatArray(size) {
                when (random.nextInt(10)) {
                    0 -> Float.NaN
                    1 -> Float.NEGATIVE_INFINITY
                    2 -> Float.POSITIVE_INFINITY
                    else -> random.nextInt(4).toFloat()
                }
            }
            val padded = FloatArray(size + 4) { 999f }
            scores.copyInto(padded, destinationOffset = 2)
            val sliced = FloatBuffer.wrap(padded, 2, size).slice()
            val vocab = random.nextInt(size + 1)
            assertEquals("token direct, trial $trial", oldToken(scores, vocab), TdtModel.argmax(direct(scores), 0, vocab))
            assertEquals("bin direct, trial $trial", oldBin(scores, vocab), TdtModel.argmax(direct(scores), vocab, size))
            assertEquals("token heap, trial $trial", oldToken(scores, vocab), TdtModel.argmax(FloatBuffer.wrap(scores), 0, vocab))
            assertEquals("bin heap, trial $trial", oldBin(scores, vocab), TdtModel.argmax(FloatBuffer.wrap(scores), vocab, size))
            assertEquals("token sliced, trial $trial", oldToken(scores, vocab), TdtModel.argmax(sliced, 0, vocab))
            assertEquals("bin sliced, trial $trial", oldBin(scores, vocab), TdtModel.argmax(sliced, vocab, size))
            assertEquals("offset token, trial $trial", oldToken(scores, vocab), TdtModel.argmax(FloatBuffer.wrap(padded), 2, 2 + vocab))
            assertEquals("offset bin, trial $trial", oldBin(scores, vocab), TdtModel.argmax(FloatBuffer.wrap(padded), 2 + vocab, 2 + size))
        }
    }

    @Test fun argmaxKeepsTheCancellationCadenceOnAbsoluteIndices() {
        val seen = ArrayList<Int>()
        TdtModel.argmax(FloatBuffer.wrap(FloatArray(1030)), 1025, 1030) { seen += it }
        assertEquals((1026 until 1030).toList(), seen)
        val checks = ArrayList<Int>()
        TdtModel.argmax(FloatBuffer.wrap(FloatArray(1025)), 0, 1025) { if (it % 256 == 0) checks += it }
        assertEquals(listOf(256, 512, 768, 1024), checks)
    }

    /** TdtModel.step's token loop before this change. */
    private fun oldToken(all: FloatArray, vocabSize: Int): Int {
        var token = 0
        for (i in 1 until vocabSize) if (all[i] > all[token]) token = i
        return token
    }

    /** TdtModel.step's duration loop before this change. */
    private fun oldBin(all: FloatArray, vocabSize: Int): Int {
        var bin = 0
        for (i in vocabSize + 1 until all.size) if (all[i] > all[vocabSize + bin]) bin = i - vocabSize
        return bin
    }

    private fun direct(values: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(values); rewind() }
}
