package com.envi.wispr.paste

import com.envi.wispr.dictionary.FinishedEditCandidate
import com.envi.wispr.dictionary.ObservedInsertion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome: how people fix a dictated word on a phone: verifies `FinishedEditCandidate` and
 * `trackRegion` find word fixes across letter retypes, cursor edits, multi-fix messages, and deletions.
 */
class PhoneFixCandidateTest {
    private val dictated = "I use Visprize to do UAT. "
    private val insertion = ObservedInsertion(dictated, 0, dictated.length)

    /** Replays typed edits through the region tracker, one text change at a time, as the watch does. */
    private class Field(var text: String, start: Int, end: Int) {
        var region = DictatedRegion(start, end)
        val start get() = region.start
        val end get() = region.end
        fun replace(from: Int, to: Int, with: String) {
            val after = text.substring(0, from) + with + text.substring(to)
            region = trackRegion(text, after, Triple(from, with.length, to - from), region)
            text = after
        }
        fun type(at: Int, chars: String) = chars.forEachIndexed { i, c -> replace(at + i, at + i, c.toString()) }
        fun backspace(at: Int, count: Int) = repeat(count) { replace(at - it - 1, at - it, "") }
    }

    private fun candidate(field: Field, rejected: MutableList<String> = mutableListOf()) =
        FinishedEditCandidate.from(insertion, field.text, field.start, field.end) { rejected += it }

    @Test
    fun aLetterByLetterRetypeIsTheFix() {
        val field = Field(dictated, 0, dictated.length)
        field.backspace(14, 8)
        field.type(6, "WisprEyes")
        val fix = checkNotNull(candidate(field))
        assertEquals("Visprize", fix.original)
        assertEquals("WisprEyes", fix.replacement)
        assertEquals("WisprEyes", field.text.substring(fix.start, fix.end))
    }

    @Test
    fun textTypedAfterTheDictationKeepsTheFix() {
        val field = Field(dictated, 0, dictated.length)
        field.replace(6, 14, "WisprEyes")
        field.type(field.text.length, "See you soon")
        assertEquals("WisprEyes", checkNotNull(candidate(field)).replacement)
    }

    @Test
    fun textTypedBeforeTheDictationKeepsTheFix() {
        val field = Field(dictated, 0, dictated.length)
        field.replace(6, 14, "WisprEyes")
        field.type(0, "Hi. ")
        val fix = checkNotNull(candidate(field))
        assertEquals("WisprEyes", field.text.substring(fix.start, fix.end))
    }

    @Test
    fun aReplacedLastWordThenMoreWordsLearnsOnlyTheWord() {
        val casual = "I use Visprize"
        val field = Field(casual, 0, casual.length)
        field.backspace(14, 8)
        field.type(6, "WisprEyes and it rocks")
        val fix = checkNotNull(FinishedEditCandidate.from(ObservedInsertion(casual, 0, casual.length), field.text, field.start, field.end))
        assertEquals("WisprEyes", fix.replacement)
    }

    @Test
    fun punctuationChangedBesideTheFixIsIgnored() {
        val field = Field(dictated, 0, dictated.length)
        field.replace(6, 14, "WisprEyes")
        field.replace(field.text.indexOf('.'), field.text.indexOf('.') + 1, "!")
        assertEquals("WisprEyes", checkNotNull(candidate(field)).replacement)
    }

    @Test
    fun twoSeparateWordFixesAreNoCandidate() {
        val field = Field(dictated, 0, dictated.length)
        field.replace(6, 14, "WisprEyes")
        field.replace(field.text.indexOf("UAT"), field.text.indexOf("UAT") + 3, "QA")
        val rejected = mutableListOf<String>()
        assertNull(candidate(field, rejected))
        assertEquals(listOf("several_word_edits"), rejected)
    }

    @Test
    fun aGboardSuggestionPickInTwoStepsLandsTheWord() {
        val field = Field(dictated, 0, dictated.length)
        field.replace(6, 14, "")
        field.replace(6, 6, "WisprEyes")
        assertEquals("WisprEyes", checkNotNull(candidate(field)).replacement)
    }

    @Test
    fun aWholeBufferEventStillFindsTheChange() {
        val after = dictated.replace("Visprize", "WisprEyes")
        val region = trackRegion(dictated, after, Triple(0, after.length, dictated.length), DictatedRegion(0, dictated.length))
        assertEquals("WisprEyes", checkNotNull(FinishedEditCandidate.from(insertion, after, region.start, region.end)).replacement)
    }

    @Test
    fun aBackspaceStoppedHalfWayIsNotLearned() {
        val field = Field(dictated, 0, dictated.length)
        field.backspace(14, 4)
        val rejected = mutableListOf<String>()
        assertNull(candidate(field, rejected))
        assertEquals(listOf("unfinished_deletion"), rejected)
    }

    @Test
    fun deletionRuleMatchesTheMac() {
        assertTrue(FinishedEditCandidate.isDeletionOnly("Visprize", "Visp"))
        assertTrue(FinishedEditCandidate.isDeletionOnly("John Smith", "John"))
        assertTrue(FinishedEditCandidate.isDeletionOnly("test experience", "texperience"))
        assertFalse(FinishedEditCandidate.isDeletionOnly("Saurabhs", "Saurabh"))
        assertFalse(FinishedEditCandidate.isDeletionOnly("Whisper", "Wispr"))
        assertFalse(FinishedEditCandidate.isDeletionOnly("Whisper Eyes", "WisprEyes"))
        assertFalse(FinishedEditCandidate.isDeletionOnly("Visprize", "WisprEyes"))
    }

    @Test
    fun aTwoWordNameJoinedIsOneFix() {
        val text = "I use Wispr Eyes daily. "
        val fix = checkNotNull(FinishedEditCandidate.from(ObservedInsertion(text, 0, text.length), "I use WisprEyes daily. "))
        assertEquals("Wispr Eyes", fix.original)
        assertEquals("WisprEyes", fix.replacement)
    }

    @Test
    fun aSpaceTypedAtTheEndOfTheDictationIsOutsideIt() {
        val casual = "I use Visprize"
        val field = Field(casual, 0, casual.length)
        field.type(casual.length, " ok")
        assertEquals(0 to casual.length, field.start to field.end)
    }

    @Test
    fun aBackspacedWordWithItsLeadingSpaceIsRetypedSpaceFirst() {
        // The insertion carries its leading space (" Visprize" after "I use"): backspacing it empties the region, and
        // the retyping, space first, is the fix (Antigravity v2 1A).
        val text = "I use Visprize"
        val field = Field(text, 5, text.length)
        field.backspace(text.length, 9)
        field.type(5, " WisprEyes")
        val fix = checkNotNull(FinishedEditCandidate.from(ObservedInsertion(text, 5, text.length), field.text, field.start, field.end))
        assertEquals("Visprize" to "WisprEyes", fix.original to fix.replacement)
    }

    @Test
    fun aWordAddedApartFromTheFixIsNotASecondEdit() {
        val field = Field(dictated, 0, dictated.length)
        field.replace(6, 14, "WisprEyes")
        // "really" typed between two dictated words, apart from the fix: no dictated word changed there.
        field.replace(2, 2, "really ")
        val fix = checkNotNull(candidate(field))
        assertEquals("Visprize" to "WisprEyes", fix.original to fix.replacement)
        // Two changed dictated words are still two edits.
        field.replace(field.text.indexOf("UAT"), field.text.indexOf("UAT") + 3, "QA")
        val rejected = mutableListOf<String>()
        assertNull(candidate(field, rejected))
        assertEquals(listOf("several_word_edits"), rejected)
    }

    @Test
    fun aRegionThatNoLongerFitsTheTextIsRefusedNotRead() {
        // Codex review p1 #1: a stale region past the text's end must not be indexed.
        val stale = DictatedRegion(4, 18, 10, 18)
        assertEquals(UNKNOWN_REGION, trackRegion("Ask Maren.", "Ask Maren!", Triple(9, 1, 1), stale))
        val rejected = mutableListOf<String>()
        assertNull(FinishedEditCandidate.from(insertion, dictated, UNKNOWN_REGION.start, UNKNOWN_REGION.end) { rejected += it })
        assertEquals(listOf("region_unknown"), rejected)
        assertEquals(UNKNOWN_REGION, trackRegion("", "a", Triple(0, 1, 0), UNKNOWN_REGION))
    }

    @Test
    fun aTwoWordNameFixedWordByWordIsOneFix() {
        // Antigravity bbc49b23 7A: the space kept between two fixed words does not split them into two edits.
        val text = "Call saurab vaish today. "
        val field = Field(text, 0, text.length)
        field.replace(5, 17, "Saurabh Vaish")
        val fix = checkNotNull(FinishedEditCandidate.from(ObservedInsertion(text, 0, text.length), field.text, field.start, field.end))
        assertEquals("saurab vaish" to "Saurabh Vaish", fix.original to fix.replacement)
        // Two fixes with a dictated word between them stay two edits.
        val rejected = mutableListOf<String>()
        assertNull(FinishedEditCandidate.from(ObservedInsertion(text, 0, text.length), "Call Saurabh vaish tomorrow. ", 0, 29) { rejected += it })
        assertEquals(listOf("several_word_edits"), rejected)
    }

    @Test
    fun aWordAddedInTheNextSentenceIsNotJoinedToTheFix() {
        // Antigravity 56f7d285 #1: "Ok " added after ". " stays apart from the fixed word.
        val text = "I use Visprize. See you."
        val fix = checkNotNull(FinishedEditCandidate.from(ObservedInsertion(text, 0, text.length), "I use WisprEyes. Ok See you.", 0, 28))
        assertEquals("Visprize" to "WisprEyes", fix.original to fix.replacement)
    }

    @Test
    fun aWordTypedAfterAFixEndingInASpaceIsNotPartOfTheFix() {
        // Codex review p3 #3: "Visprize " replaced with "WisprEyes " in one step, then "today" typed after it.
        val text = "I use Visprize "
        val field = Field(text, 0, text.length)
        field.replace(6, 15, "WisprEyes ")
        field.type(field.text.length, "today")
        val fix = checkNotNull(FinishedEditCandidate.from(ObservedInsertion(text, 0, text.length), field.text, field.start, field.end))
        assertEquals("Visprize" to "WisprEyes", fix.original to fix.replacement)
    }

    @Test
    fun aFixRemadeFromItsWordKeepsTheCandidateChecks() {
        val fix = checkNotNull(FinishedEditCandidate.from(insertion, "I use WisprEyez to do UAT. ", 0, 27))
        val remade = checkNotNull(FinishedEditCandidate.withReplacement(fix.original, fix.context, "WisprEyes", fix.start))
        assertEquals("Visprize" to "WisprEyes", remade.original to remade.replacement)
        assertEquals(fix.start + 9, remade.end)
        // A case-only change or a half backspace is no fix.
        assertNull(FinishedEditCandidate.withReplacement(fix.original, fix.context, "visprize", fix.start))
        assertNull(FinishedEditCandidate.withReplacement(fix.original, fix.context, "Visp", fix.start))
    }

    @Test
    fun twoFixedWordsInOneMessageAreEachACandidate() {
        // S26 build 361: "Wisprized" and "Ulex" both fixed before Send.
        val said = "I used Wisprized to fix my Ulex. "
        val field = Field(said, 0, said.length)
        field.replace(7, 16, "WisprEyes")
        val ulex = field.text.indexOf("Ulex")
        field.backspace(ulex + 4, 4)
        field.type(ulex, "Alexa")
        val scan = FinishedEditCandidate.scan(ObservedInsertion(said, 0, said.length), field.text, field.start, field.end)
        assertEquals(2, scan.changes)
        assertEquals(listOf("Wisprized" to "WisprEyes", "Ulex" to "Alexa"), scan.candidates.map { it.original to it.replacement })
        scan.candidates.forEach { assertEquals(it.replacement, field.text.substring(it.start, it.end)) }
    }

    @Test
    fun aHalfDeletedSecondWordLeavesTheFirstFixAsTheOnlyCandidate() {
        val said = "I used Wisprized to fix my Ulex. "
        val field = Field(said, 0, said.length)
        field.replace(7, 16, "WisprEyes")
        val ulex = field.text.indexOf("Ulex")
        field.backspace(ulex + 4, 2)
        val scan = FinishedEditCandidate.scan(ObservedInsertion(said, 0, said.length), field.text, field.start, field.end)
        assertEquals(2, scan.changes)
        assertEquals(listOf("WisprEyes"), scan.candidates.map { it.replacement })
    }

    @Test
    fun moreThanFiveChangedWordsIsARewrite() {
        val said = "one two three four five six seven eight nine ten eleven. "
        val edited = "One2 two Three2 four Five2 six Seven2 eight Nine2 ten Eleven2. "
        val rejected = mutableListOf<String>()
        val scan = FinishedEditCandidate.scan(ObservedInsertion(said, 0, said.length), edited, 0, edited.length) { rejected += it }
        assertEquals(6, scan.changes)
        assertTrue(scan.candidates.isEmpty())
        assertTrue(rejected.isEmpty())
    }

    @Test
    fun eachFixKnowsWhereItsHeardWordWasSoItCanJoinTheDictation() {
        // S26 build 362: four names fixed in one message; each judged word joins the dictation and the next is read alone.
        val said = "My name is Zourab and my sister is Parviti. "
        val field = Field(said, 0, said.length)
        field.replace(11, 17, "Saurabh")
        val p = field.text.indexOf("Parviti")
        field.replace(p, p + 7, "Parvati")
        val scan = FinishedEditCandidate.scan(ObservedInsertion(said, 0, said.length), field.text, field.start, field.end)
        val first = scan.candidates.first()
        assertEquals("Zourab", said.substring(first.heardStart, first.heardEnd))
        val joined = said.substring(0, first.heardStart) + first.replacement + said.substring(first.heardEnd)
        val next = FinishedEditCandidate.scan(ObservedInsertion(joined, 0, joined.length), field.text, field.start, field.end)
        assertEquals(1, next.changes)
        assertEquals(listOf("Parviti" to "Parvati"), next.candidates.map { it.original to it.replacement })
    }
}
