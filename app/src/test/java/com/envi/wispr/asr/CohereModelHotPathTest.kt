package com.envi.wispr.asr

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit verification for [CohereModel]'s zero-copy argmax and spent-result retirement on error. */
class CohereModelHotPathTest {
    @Test fun lastTokenArgmaxMatchesFullArrayCopyAcrossPromptAndSingleStepLayouts() {
        val random = Random(19)
        repeat(300) { trial ->
            val vocab = 1 + random.nextInt(32)
            val steps = 1 + random.nextInt(6)
            val scores = FloatArray(steps * vocab) {
                when (random.nextInt(10)) {
                    0 -> Float.NaN
                    1 -> Float.NEGATIVE_INFINITY
                    2 -> Float.POSITIVE_INFINITY
                    else -> random.nextInt(4).toFloat()
                }
            }
            val expected = oldArgmax(scores, vocab)
            val padded = FloatArray(scores.size + 4) { 1000f }
            scores.copyInto(padded, destinationOffset = 2)
            val sliced = FloatBuffer.wrap(padded, 2, scores.size).slice()
            val positioned = FloatBuffer.wrap(padded).apply { position(2); limit(2 + scores.size) }

            assertEquals("heap, trial $trial", expected, CohereModel.lastTokenArgmax(FloatBuffer.wrap(scores), vocab))
            assertEquals("direct, trial $trial", expected, CohereModel.lastTokenArgmax(direct(scores), vocab))
            assertEquals("sliced, trial $trial", expected, CohereModel.lastTokenArgmax(sliced, vocab))
            assertEquals("positioned, trial $trial", expected, CohereModel.lastTokenArgmax(positioned, vocab))
        }
    }

    @Test fun lastTokenArgmaxRejectsLogitsShorterThanVocabulary() {
        assertThrows(IllegalStateException::class.java) {
            CohereModel.lastTokenArgmax(FloatBuffer.wrap(FloatArray(7)), vocabulary = 8)
        }
        assertThrows(IllegalStateException::class.java) {
            CohereModel.lastTokenArgmax(direct(FloatArray(0)), vocabulary = 1)
        }
    }

    @Test fun lastTokenArgmaxChecksCancellationAt256StepCadence() {
        val cancellation = AsrCancellation()
        val seen = ArrayList<Int>()
        CohereModel.lastTokenArgmax(FloatBuffer.wrap(FloatArray(1025)), vocabulary = 1025) { idx ->
            if (idx % 256 == 0) seen += idx
        }
        assertEquals(listOf(256, 512, 768, 1024), seen)

        assertThrows(AsrCancelled::class.java) {
            CohereModel.lastTokenArgmax(FloatBuffer.wrap(FloatArray(1025)), vocabulary = 1025) { idx ->
                if (idx == 512) cancellation.cancel()
                if (idx % 256 == 0) cancellation.check()
            }
        }
    }

    @Test fun retireAfterAlwaysClosesSpentResultWhenAdoptionThrows() {
        var closed = 0
        val spent = AutoCloseable { closed++ }
        val failure = IllegalStateException("corrupt present tensor")
        val thrown = assertThrows(IllegalStateException::class.java) {
            CohereModel.retireAfter(spent) { throw failure }
        }
        assertSame(failure, thrown)
        assertEquals("Spent OrtSession.Result must close even when adoption throws", 1, closed)
    }

    @Test fun retireAfterPreservesAsrCleanupFailureSuppressionWhenBothAdoptionAndCloseThrow() {
        val adoptError = IllegalStateException("corrupt present tensor")
        val closeError = RuntimeException("native close failed")
        val spent = AutoCloseable { throw closeError }
        val thrown = assertThrows(AsrCleanupFailure::class.java) {
            CohereModel.retireAfter(spent) { throw adoptError }
        }
        assertSame(closeError, thrown.cause)
        assertTrue(thrown.suppressed.any { it === adoptError })
    }

    @Test fun retireAfterHandlesFirstStepWithNullSpentResult() {
        var adopted = false
        CohereModel.retireAfter(null) { adopted = true }
        assertTrue(adopted)
    }

    private fun oldArgmax(scores: FloatArray, vocab: Int): Int {
        val base = scores.size - vocab
        var best = 0
        for (i in 1 until vocab) if (scores[base + i] > scores[base + best]) best = i
        return best
    }

    private fun direct(values: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(values); rewind() }
}
