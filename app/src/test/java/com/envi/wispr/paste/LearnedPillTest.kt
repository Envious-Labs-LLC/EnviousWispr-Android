package com.envi.wispr.paste

import com.envi.wispr.ui.codeOnly
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The "Added to dictionary" pill's phases and timings, matched to the Mac's learned-word pill (founder
 * 2026-12-07). When it fails, the pill offers Undo when it should not, hides a result, or its countdown
 * line jumps.
 */
class LearnedPillTest {
    @Test fun `only the offer has live controls and a countdown`() {
        LearnedPillPhase.entries.forEach { phase ->
            assertEquals(phase.name, phase == LearnedPillPhase.OFFER, phase.controlsLive)
            assertEquals(phase.name, phase == LearnedPillPhase.OFFER, phase.showsCountdown)
        }
    }

    @Test fun `pending keeps the controls' room and the subtitle, so the card does not jump`() {
        assertTrue(LearnedPillPhase.PENDING.controlsReserved)
        assertTrue(LearnedPillPhase.PENDING.showsSubtitle)
    }

    @Test fun `a result has no controls and no subtitle`() {
        listOf(LearnedPillPhase.UNDONE, LearnedPillPhase.COULD_NOT_UNDO).forEach {
            assertFalse(it.name, it.controlsLive || it.controlsReserved || it.showsSubtitle)
        }
    }

    @Test fun `the result follows the write`() {
        assertEquals(LearnedPillPhase.UNDONE, LearnedPillPhase.afterUndo(removed = true))
        assertEquals(LearnedPillPhase.COULD_NOT_UNDO, LearnedPillPhase.afterUndo(removed = false))
    }

    @Test fun `the countdown line starts as a spark, grows with time and never overshoots`() {
        assertEquals(LearnedPillTiming.MINIMUM_SPARK, LearnedPillTiming.railFraction(0, 12_000), 0f)
        assertEquals(0.5f, LearnedPillTiming.railFraction(6_000, 12_000), 0.0001f)
        assertEquals(1f, LearnedPillTiming.railFraction(20_000, 12_000), 0f)
        assertEquals(LearnedPillTiming.MINIMUM_SPARK, LearnedPillTiming.railFraction(-5, 12_000), 0f)
        assertEquals(1f, LearnedPillTiming.railFraction(5, 0), 0f)
    }

    @Test fun `timings match the Mac`() {
        assertEquals(12_000, LearnedPillTiming.OFFER_MS)
        assertEquals(1_500L, LearnedPillTiming.UNDONE_MS)
        assertEquals(3_000L, LearnedPillTiming.COULD_NOT_UNDO_MS)
    }

    @Test fun `the word gets what the controls leave, within its cap and floor`() {
        assertEquals(200, LearnedPillLayout.room(available = 500, cap = 200, floor = 48))
        assertEquals(120, LearnedPillLayout.room(available = 120, cap = 200, floor = 48))
        assertEquals(48, LearnedPillLayout.room(available = -10, cap = 200, floor = 48))
    }

    @Test fun `the controls go under the words only when a word of the label has no room beside them`() {
        assertFalse(LearnedPillLayout.stacks(beside = 120, widestWord = 105))
        assertTrue(LearnedPillLayout.stacks(beside = 54, widestWord = 105))
    }

    /** Source, not behaviour. REVERT: report before the write, or drop the report, in the learn path. */
    @Test fun `the real Undo reports the write's own answer`() {
        val service = codeOnly(listOf(File("src/main/java/com/envi/wispr/paste/PasteAccessibilityService.kt"))).values.single()
        val from = service.indexOf("dictionaryNotice?.show(candidate.replacement) { report ->")
        assertTrue(from >= 0)
        val body = service.substring(from, from + 400)
        val write = body.indexOf("val removed = runCatching { repository.dismissLearned(")
        val report = body.indexOf("report(removed)")
        assertTrue("the write comes first", write in 0 until report)
    }
}
