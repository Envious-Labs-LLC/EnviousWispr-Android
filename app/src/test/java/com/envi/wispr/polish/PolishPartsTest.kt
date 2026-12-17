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
        assertEquals(listOf(PolishParts.Part(text, "")), PolishParts.split(text, PolishParts.S1_SIZE))
    }

    @Test fun longTextIsCutAtSentenceEndsAndRebuildsExactly() {
        val parts = PolishParts.split(longText, PolishParts.S1_SIZE)
        assertTrue("found ${parts.size} parts", parts.size >= 3)
        assertEquals(longText, rebuild(parts))
        parts.forEach { assertTrue(it.text.endsWith(".")); assertTrue("${it.text.length}", it.text.length <= 600) }
    }

    @Test fun anUnpunctuatedTakeOverAThousandCharactersSplitsAndRebuildsExactly() {
        val text = (1..400).joinToString(" ") { "word$it" }
        val parts = PolishParts.split(text, PolishParts.S1_SIZE)
        assertTrue("found ${parts.size} parts", parts.size > 1)
        parts.forEach { assertTrue("${it.text.length}", it.text.length <= 1_000) }
        assertEquals(text, rebuild(parts))
    }

    @Test fun aScriptWithoutSpacesIsBoundedAndNeverCutInsideACharacter() {
        val text = "𠮷".repeat(1_200)
        val parts = PolishParts.split(text, PolishParts.S1_SIZE)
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
        assertEquals(1, PolishParts.split(text, PolishParts.S1_SIZE).size)
    }

    @Test fun aSpokenCorrectionStaysWithTheSentenceItCorrects() {
        val first = (1..70).joinToString(" ") { "word$it" } + " on Monday."
        val text = "$first Sorry, on Tuesday, " + (1..20).joinToString(" ") { "more$it" } + ". " + sentence(3, 60)
        val holder = PolishParts.split(text, PolishParts.S1_SIZE).single { "on Monday." in it.text }
        assertTrue(holder.text.contains("on Monday. Sorry, on Tuesday"))
    }

    @Test fun aCorrectionTakesItsSentenceIntoTheNextPartWhenAllThreeDoNotFit() {
        val intro = "Here is a short update on the project before I get into the details of the plan."
        val details = "We " + (1..110).joinToString(" ") { "detail$it" }.take(900) + " on Monday."
        val text = "$intro $details Sorry, Tuesday."
        assertTrue("the first two fit and all three do not", "$intro $details".length <= 1_000 && text.length > 1_000)
        val parts = PolishParts.split(text, PolishParts.S1_SIZE)
        assertEquals(listOf(intro, "$details Sorry, Tuesday."), parts.map { it.text })
        assertEquals(text, rebuild(parts))
    }

    @Test fun spokenParagraphBreaksSurviveAJoin() {
        val text = sentence(1, 60) + "\n\n" + sentence(2, 60)
        assertEquals(Result.Text(text, 2), run(PolishParts.split(text, PolishParts.S1_SIZE)) { Answer.Accepted(it) })
    }

    @Test fun aPartThereIsNoTimeForKeepsItsWords() {
        val parts = PolishParts.split(longText, PolishParts.S1_SIZE)
        val clock = Clock()
        val seen = mutableListOf<String>()
        val result = run(parts, clock, seen = seen) { clock.now += 6_000; Answer.Accepted("POLISHED.") }
        assertEquals("only the first part fits", 1, seen.size)
        assertEquals(Result.Text("POLISHED. " + parts.drop(1).joinToString(" ") { it.text }, 1), result)
    }

    @Test fun cancellingStopsBeforeTheNextPart() {
        val seen = mutableListOf<String>()
        run(PolishParts.split(longText, PolishParts.S1_SIZE), stop = { true }, seen = seen) { Answer.Accepted(it) }
        assertEquals(1, seen.size)
    }

    @Test fun aRefusedPartKeepsItsWordsAndTheRestIsStillPolished() {
        val parts = PolishParts.split(longText, PolishParts.S1_SIZE).take(3)
        val result = run(parts) { if (it == parts[1].text) Answer.Refused("x") else Answer.Accepted("OK.") }
        assertEquals(Result.Text("OK. ${parts[1].text} OK.", 2), result)
    }

    @Test fun aPartTurnedIntoOneBulletKeepsItsWords() {
        val parts = PolishParts.split(longText, PolishParts.S1_SIZE).take(2)
        val bullet = "It is done.\n\n- The plumber came."
        val result = run(parts) { if (it == parts[0].text) Answer.Accepted(bullet) else Answer.Accepted("OK.") }
        assertEquals(Result.Text("${parts[0].text} OK.", 1), result)
        assertEquals("a whole take is not judged by this", Result.Text(bullet, 1), run(parts.take(1)) { Answer.Accepted(bullet) })
        val listed = PolishParts.Part("Buy this.\n- milk", "\n\n")
        assertEquals("the speaker's own item stays", Result.Text("Buy this:\n- Milk\n\nOK.", 2),
            run(listOf(listed, parts[1])) { if (it == listed.text) Answer.Accepted("Buy this:\n- Milk") else Answer.Accepted("OK.") })
    }

    @Test fun aTimeoutKeepsThePartsAlreadyPolished() {
        val parts = PolishParts.split(longText, PolishParts.S1_SIZE)
        val seen = mutableListOf<String>()
        val result = run(parts, seen = seen) { if (it == parts[0].text) Answer.Accepted("Polished.") else Answer.Failed(PolishReason.LOCAL_TIMEOUT) }
        assertEquals(Result.Text("Polished." + longText.removePrefix(parts[0].text), 1, timedOut = true), result)
        assertEquals("nothing runs after a timeout", parts.take(2).map { it.text }, seen)
    }

    @Test fun noAcceptedPartIsARejectedAnswerAndAnEngineErrorEndsTheTake() {
        val parts = PolishParts.split(longText, PolishParts.S1_SIZE)
        assertEquals(Result.Failed(PolishReason.OUTPUT_REJECTED), run(parts) { Answer.Refused("x") })
        assertEquals(Result.Failed(PolishReason.LOCAL_TIMEOUT), run(parts) { Answer.Failed(PolishReason.LOCAL_TIMEOUT) })
        val broken = run(parts) { if (it == parts[0].text) Answer.Accepted(it) else Answer.Failed(PolishReason.LOCAL_FAILED) }
        assertEquals(Result.Failed(PolishReason.LOCAL_FAILED), broken)
    }

    @Test fun aShortLeftoverPartIsNeverSentToTheModel() {
        val parts = listOf(PolishParts.Part(sentence(1), " "), PolishParts.Part("Yeah.", ""))
        val seen = mutableListOf<String>()
        assertEquals(Result.Text("OK. Yeah.", 1), run(parts, seen = seen) { Answer.Accepted("OK.") })
        assertEquals(listOf(sentence(1)), seen)
    }

    @Test fun aSentenceIsNotGluedToAListAtAJoin() {
        val parts = PolishParts.split(longText, PolishParts.S1_SIZE).take(2)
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

    /** EG-1 Micro is slower, so its parts are shorter: a first part sized for S1-mini can use up the whole time limit. */
    @Test fun eachModelGetsPartsItHasTimeFor() {
        val unpunctuated = (1..400).joinToString(" ") { "word$it" }
        for ((model, size) in listOf(LocalPolishModel.S1_MINI to PolishParts.S1_SIZE, LocalPolishModel.EG1_MICRO to PolishParts.EG1_SIZE)) {
            for (text in listOf(longText, unpunctuated)) {
                val parts = PolishParts.split(text, model)
                assertEquals("$model", text, rebuild(parts))
                assertTrue("$model longest ${parts.maxOf { it.text.length }}", parts.all { it.text.length <= size.most })
            }
            assertTrue("$model packs to its own target", PolishParts.split(longText, model).dropLast(1).all { it.text.length <= size.target })
        }
        val ordinary = longText.take(500)
        assertEquals("a take EG-1 Micro has time for stays whole", listOf(PolishParts.Part(ordinary, "")), PolishParts.split(ordinary, LocalPolishModel.EG1_MICRO))
        val sentence = (1..90).joinToString(" ") { "word$it" } + "."
        assertTrue(sentence.length in 501..700)
        assertEquals("EG-1 Micro adds words to a sentence cut short", 1, PolishParts.split(sentence, LocalPolishModel.EG1_MICRO).size)
        assertTrue(PolishParts.split(longText, LocalPolishModel.EG1_MICRO).size > PolishParts.split(longText, LocalPolishModel.S1_MINI).size)
    }
}
