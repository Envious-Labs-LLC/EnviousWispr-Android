package com.envi.wispr.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product outcome (#644): when these fail, the user sees a phrase repeated down the screen, words missing where a long take was
 * split, or stray spaces inside Japanese and Chinese. Real model output is covered by `scripts/eval/cohere/golden`.
 */
class CohereRecipeTest {
    /** 0 is special; END is 3. */
    private val text = CohereText(listOf("", "▁no", "▁yes", "", "明日", "です", "<0xE2>", "<0x82>", "<0xAC>", "▁go"))
    private val features = CohereFeatures(FloatArray(400 + 128 * 257) { 1f })

    private inner class FakeRunner(val script: (part: Int, step: Int) -> Int) : CohereRunner {
        override val cancellation = AsrCancellation()
        val frames = ArrayList<Int>()
        val positions = ArrayList<Pair<Int, Int>>()
        var closed = 0
        override fun encode(features: CohereFeatures.Mel): CohereEncoded {
            val part = frames.size
            frames += features.valid
            var step = 0
            return object : CohereEncoded {
                override fun next(tokens: LongArray, position: Int): Int {
                    positions += tokens.size to position
                    return script(part, step++)
                }
                override fun close() { closed++ }
            }
        }
    }

    private fun run(runner: FakeRunner, samples: FloatArray) = CohereRecipe(runner, features, text).transcribe(ArraySampleSource(samples))
    private fun noise(size: Int) = FloatArray(size) { if (it % 2 == 0) 0.1f else -0.1f }

    @Test fun anEndlessRepeatStopsEarlyAndKeepsThreeCycles() {
        val runner = FakeRunner { _, step -> if (step == 0) 9 else 1 + (step + 1) % 2 }
        val result = run(runner, noise(16_000))
        assertEquals("go no yes no yes no yes", result.text)
        assertEquals(1, result.repeatStops)
        assertEquals(0, result.limitHits)
        assertEquals("the part is released", 1, runner.closed)
    }

    @Test fun tenSpokenRepeatsSurvive() {
        val result = run(FakeRunner { _, step -> if (step < 10) 1 else 3 }, noise(16_000))
        assertEquals(List(10) { "no" }.joinToString(" "), result.text)
        assertEquals(0, result.repeatStops)
    }

    @Test fun theGuardNeedsTwelveCyclesAndTwentyFourTokens() {
        assertNull(CohereRecipe.repeatTrim(List(23) { 1 }))
        assertEquals(3, CohereRecipe.repeatTrim(List(24) { 1 }))
        assertNull(CohereRecipe.repeatTrim(List(95) { it % 8 }))
        assertEquals(24, CohereRecipe.repeatTrim(List(96) { it % 8 }))
        assertNull("a period of nine is outside the guard", CohereRecipe.repeatTrim(List(180) { it % 9 }))
    }

    @Test fun outputWithNoEndStopsAtTheLimitAndIsCounted() {
        val result = run(FakeRunner { _, step -> step * 7 % 211 + 10 }, noise(16_000))
        assertEquals(CohereRecipe.MAX_TOKENS, result.tokens.single().size)
        assertEquals(1, result.limitHits)
    }

    @Test fun aLongTakeIsCutAtTheQuietPointAndEverySampleIsUsedOnce() {
        val samples = noise(700_000)
        for (i in 528_000 until 529_600) samples[i] = 0f
        val runner = FakeRunner { part, step -> if (step == 0) 1 + part else 3 }
        assertEquals("no yes", run(runner, samples).text)
        assertEquals(listOf(528_000 / 160, (700_000 - 528_000) / 160), runner.frames)
        assertEquals("the cache position restarts with each part", listOf(6 to 0, 1 to 6, 6 to 0, 1 to 6), runner.positions)
    }

    @Test fun aTakeTooShortForOneFrameDecodesNothing() {
        val runner = FakeRunner { _, _ -> 1 }
        assertEquals("", run(runner, noise(479)).text)
        assertTrue(runner.frames.isEmpty())
    }

    @Test fun cancellationDuringTheDecodeReleasesThePart() {
        lateinit var runner: FakeRunner
        runner = FakeRunner { _, step -> if (step == 2) runner.cancellation.requestCancellation(); 9 }
        assertThrows(AsrCancelled::class.java) { run(runner, noise(16_000)) }
        assertEquals(1, runner.closed)
    }

    @Test fun bytePiecesJoinIntoOneCharacterAndSpecialTokensWriteNothing() {
        assertEquals("no€", text.decode(listOf(0, 1, 6, 7, 8, 3)))
    }

    @Test fun partsJoinWithASpaceExceptBesideChineseOrJapanese() {
        assertEquals("one two", CohereText.join(listOf("one", "", "two")))
        assertEquals("明日です。行く", CohereText.join(listOf("明日です。", "行く")))
        assertEquals("안녕 하세요", CohereText.join(listOf("안녕", "하세요")))
    }
}
