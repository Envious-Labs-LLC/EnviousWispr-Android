package com.envi.wispr.paste

import com.envi.wispr.ui.codeOnly
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Product Outcome & Drift Guard: the Developer page's preview of the self-learning notice. It must never replace a real notice (that would take
 * away a real Undo), must say how to turn the service on when it is off, and its Undo must change nothing; also pins
 * source wiring across `DictionaryUndoNotice.kt`, `DeveloperPage.kt`, and `PasteAccessibilityService.kt`.
 */
class NoticePreviewTest {
    private fun decide(
        bound: Boolean = true,
        hasNotice: Boolean = true,
        recorder: Boolean = false,
        real: Boolean = false,
        shows: Boolean = true,
    ): Pair<NoticePreview, Int> {
        var calls = 0
        val result = NoticePreview.decide(bound, hasNotice, recorder, real) { calls++; shows }
        return result to calls
    }

    @Test fun `a bound service with no notice on screen shows the preview`() {
        assertEquals(NoticePreview.SHOWN to 1, decide())
    }

    @Test fun `no bound service asks to turn on Accessibility and shows nothing`() {
        assertEquals(NoticePreview.NO_SERVICE to 0, decide(bound = false))
        assertEquals("Turn on EnviousWispr in Accessibility to preview", NoticePreview.NO_SERVICE.message)
    }

    @Test fun `a real notice on screen is never replaced`() {
        assertEquals(NoticePreview.REAL_NOTICE_SHOWING to 0, decide(real = true))
    }

    @Test fun `an active dictation blocks a new preview, so it never covers the recorder`() {
        assertEquals(NoticePreview.RECORDER_SHOWING to 0, decide(recorder = true))
    }

    @Test fun `a build without the notice shows nothing`() {
        assertEquals(NoticePreview.NOT_SHOWN to 0, decide(hasNotice = false))
    }

    @Test fun `a window the system refused is reported, not claimed`() {
        assertEquals(NoticePreview.NOT_SHOWN to 1, decide(shows = false))
    }

    @Test fun `messages name the sample word and carry no dashes`() {
        assertTrue(NoticePreview.SHOWN.message.contains("Added to dictionary notice for Kairav"))
        NoticePreview.entries.forEach { assertFalse(it.name, it.message.contains('—') || it.message.contains('–')) }
    }

    /**
     * Source, not behaviour: the decision above is only as good as the service's wiring into it.
     * REVERT: give `showPreview` a real undo, drop a build gate, or pass `realNoticeShowing = false`.
     */
    @Test fun `source keeps the empty preview callback, both build guards and the real-notice wiring`() {
        val code = codeOnly(
            listOf(
                File("src/main/java/com/envi/wispr/paste/DictionaryUndoNotice.kt"),
                File("src/main/java/com/envi/wispr/paste/PasteAccessibilityService.kt"),
                File("src/main/java/com/envi/wispr/ui/DeveloperPage.kt"),
            ),
        ).mapKeys { it.key.name }
        assertTrue(code.getValue("DictionaryUndoNotice.kt").contains("fun showPreview(word: String): Boolean = show(word) { report -> report(true) }"))
        assertTrue(code.getValue("DeveloperPage.kt").contains("if (BuildConfig.DICTIONARY_LEARNING_AVAILABLE) NoticePreviewGroup()"))
        val service = code.getValue("PasteAccessibilityService.kt")
        val from = service.indexOf("internal fun previewDictionaryNotice()")
        assertTrue(from >= 0)
        val body = service.substring(from).substringBefore("internal fun latePin(")
        assertTrue(body.contains("if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE) return NoticePreview.NOT_SHOWN"))
        assertTrue(body.contains("recorderShowing = com.envi.wispr.shortcuts.RecordingOverlayState.snapshots.value.phase != com.envi.wispr.shortcuts.RecordingOverlayState.Phase.IDLE,"))
        assertTrue(body.contains("realNoticeShowing = notice?.isShowing == true && !notice.isPreview,"))
    }
}
