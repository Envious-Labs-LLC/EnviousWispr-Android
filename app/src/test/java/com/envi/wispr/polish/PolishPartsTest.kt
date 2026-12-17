package com.envi.wispr.polish

import com.envi.wispr.polish.PolishParts.Answer
import com.envi.wispr.polish.PolishParts.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome (#641): when one of these fails, the user's long dictation loses words, gains a cut-off ending, or waits
 * longer than a single polish may. The one Observability Contract row says so.
 */
class PolishPartsTest {
    private fun sentence(n: Int, words: Int = 20) = "Topic$n " + (1..words).joinToString(" ") { "word$it" } + "."
    private fun rebuild(parts: List<PolishParts.Part>) = parts.joinToString("") { it.text + it.separator }
    private val longText = (1..12).joinToString(" ") { sentence(it) }

    private class Clock(var now: Long = 0)

    private fun run(
        parts: List<PolishParts.Part>,
        clock: Clock = Clock(),
        stop: () -> Boolean = { false },
        seen: MutableList<String> = mutableListOf(),
        generate: (String) -> Answer,
    ): Result = PolishParts.polish(parts, 10_000, { clock.now }, stop, {}) { part, _ -> seen += part; generate(part) }

    @Test fun textUpToTheTargetIsOneUntouchedPart() {
        val text = "a".repeat(299) + " " + "b".repeat(300)
        assertEquals(600, text.length)
        assertEquals(listOf(PolishParts.Part(text, "")), PolishParts.split(text))
    }

    @Test fun longTextIsCutAtSentenceEndsAndRebuildsExactly() {
        val parts = PolishParts.split(longText)
        assertTrue("found ${parts.size} parts", parts.size >= 3)
        assertEquals(longText, rebuild(parts))
        parts.forEach { assertTrue(it.text.endsWith(".")); assertTrue("${it.text.length}", it.text.length <= 600) }
    }

    @Test fun anUnpunctuatedTakeOverAThousandCharactersSplitsAndRebuildsExactly() {
        val text = (1..400).joinToString(" ") { "word$it" }
        val parts = PolishParts.split(text)
        assertTrue("found ${parts.size} parts", parts.size > 1)
        parts.forEach { assertTrue("${it.text.length}", it.text.length <= 1_000) }
        assertEquals(text, rebuild(parts))
    }

    @Test fun aScriptWithoutSpacesIsBoundedAndNeverCutInsideACharacter() {
        val text = "𠮷".repeat(1_200)
        val parts = PolishParts.split(text)
        assertTrue(parts.size > 1)
        parts.forEach {
            assertTrue("${it.text.length}", it.text.length <= 1_000)
            assertTrue("cut inside a character", it.text.length % 2 == 0)
        }
        assertEquals(text, rebuild(parts))
    }

    @Test fun oneSentenceThatStillFitsTheAnswerIsNotCut() {
        val text = (1..110).joinToString(" ") { "word$it" } + "."
        assertTrue(text.length in 601..1_000)
        assertEquals(1, PolishParts.split(text).size)
    }

    @Test fun aSpokenCorrectionStaysWithTheSentenceItCorrects() {
        val first = (1..70).joinToString(" ") { "word$it" } + " on Monday."
        val text = "$first Sorry, on Tuesday, " + (1..20).joinToString(" ") { "more$it" } + ". " + sentence(3, 60)
        val holder = PolishParts.split(text).single { "on Monday." in it.text }
        assertTrue(holder.text.contains("on Monday. Sorry, on Tuesday"))
    }

    @Test fun aCorrectionTakesItsSentenceIntoTheNextPartWhenAllThreeDoNotFit() {
        val intro = "Here is a short update on the project before I get into the details of the plan."
        val details = "We " + (1..110).joinToString(" ") { "detail$it" }.take(900) + " on Monday."
        val text = "$intro $details Sorry, Tuesday."
        assertTrue("the first two fit and all three do not", "$intro $details".length <= 1_000 && text.length > 1_000)
        val parts = PolishParts.split(text)
        assertEquals(listOf(intro, "$details Sorry, Tuesday."), parts.map { it.text })
        assertEquals(text, rebuild(parts))
    }

    @Test fun spokenParagraphBreaksSurviveAJoin() {
        val text = sentence(1, 60) + "\n\n" + sentence(2, 60)
        assertEquals(Result.Text(text, 2), run(PolishParts.split(text)) { Answer.Accepted(it) })
    }

    @Test fun aPartThereIsNoTimeForKeepsItsWords() {
        val parts = PolishParts.split(longText)
        val clock = Clock()
        val seen = mutableListOf<String>()
        val result = run(parts, clock, seen = seen) { clock.now += 6_000; Answer.Accepted("POLISHED.") }
        assertEquals("only the first part fits", 1, seen.size)
        assertEquals(Result.Text("POLISHED. " + parts.drop(1).joinToString(" ") { it.text }, 1), result)
    }

    @Test fun cancellingStopsBeforeTheNextPart() {
        val seen = mutableListOf<String>()
        run(PolishParts.split(longText), stop = { true }, seen = seen) { Answer.Accepted(it) }
        assertEquals(1, seen.size)
    }

    @Test fun aRefusedPartKeepsItsWordsAndTheRestIsStillPolished() {
        val parts = PolishParts.split(longText).take(3)
        val result = run(parts) { if (it == parts[1].text) Answer.Refused("x") else Answer.Accepted("OK.") }
        assertEquals(Result.Text("OK. ${parts[1].text} OK.", 2), result)
    }

    @Test fun noAcceptedPartIsARejectedAnswerAndAFailureEndsTheTake() {
        val parts = PolishParts.split(longText)
        assertEquals(Result.Failed(PolishReason.OUTPUT_REJECTED), run(parts) { Answer.Refused("x") })
        val timedOut = run(parts) { if (it == parts[0].text) Answer.Accepted(it) else Answer.Failed(PolishReason.LOCAL_TIMEOUT) }
        assertEquals(Result.Failed(PolishReason.LOCAL_TIMEOUT), timedOut)
    }

    @Test fun aShortLeftoverPartIsNeverSentToTheModel() {
        val parts = listOf(PolishParts.Part(sentence(1), " "), PolishParts.Part("Yeah.", ""))
        val seen = mutableListOf<String>()
        assertEquals(Result.Text("OK. Yeah.", 1), run(parts, seen = seen) { Answer.Accepted("OK.") })
        assertEquals(listOf(sentence(1)), seen)
    }

    @Test fun aSentenceIsNotGluedToAListAtAJoin() {
        val parts = PolishParts.split(longText).take(2)
        val result = run(parts) { if (it == parts[0].text) Answer.Accepted("Buy:\n- milk\n- eggs") else Answer.Accepted("Then go home.") }
        assertEquals(Result.Text("Buy:\n- milk\n- eggs\n\nThen go home.", 2), result)
    }

    @Test fun anAnswerTheEngineStoppedForRoomIsRefused() {
        val words = sentence(1)
        // The portable engine lowers the cap itself and stops below the one it was asked for.
        assertTrue(PolishParts.judge(words, words, GenerationEnd("length", 200, 1_800, cap = 888)) is Answer.Refused)
        assertTrue(PolishParts.judge(words, words, GenerationEnd("unknown", 888, 1_000, cap = 888)) is Answer.Refused)
        assertEquals(Answer.Accepted(words), PolishParts.judge(words, words, GenerationEnd("eos", 888, 1_000, cap = 888)))
        assertEquals(Answer.Accepted(words), PolishParts.judge(words, words, null))
    }

    /** Observability Contract: the counts describe the delivered answer, not the loop. */
    @Test fun deliveredPartsAreZeroUnlessThePolishedAnswerIsDelivered() {
        val timing = LocalPolishTiming(0, S1RuntimeKind.PORTABLE_CPU, null) { 0 }
        assertEquals(null, timing.snapshot().parts)
        assertEquals(null, timing.snapshot().partsDone)
        timing.partsProgress(3, 2)
        assertEquals(3 to 0, timing.snapshot().run { parts to partsDone })
        assertEquals(3 to 2, timing.snapshot(polishedDelivered = true).run { parts to partsDone })
    }

    @Test fun onlyTheModelThatPassedTheComparisonIsSplit() {
        assertTrue(PolishParts.split(longText, LocalPolishModel.S1_MINI).size > 1)
        assertEquals(listOf(PolishParts.Part(longText, "")), PolishParts.split(longText, LocalPolishModel.EG1_MICRO))
    }
}
