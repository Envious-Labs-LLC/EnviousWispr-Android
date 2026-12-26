package com.envi.wispr.ui

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Observability contract (issue #176, plan §11.2, F-02): the exported Assist trampoline maps
 * `ACTION_ASSIST` to `TriggerSource.ASSIST` (and rejects every other action), while the non-exported
 * internal trampoline reads the surface from its extra and maps missing or garbage names to `unknown`,
 * never defaulting to a real surface. Expected values are literal wire strings.
 */
class TriggerSourceTest {

    @Test
    fun aMissingOrGarbageExtraIsUnknownNeverASurface() {
        assertEquals(TriggerSource.UNKNOWN, TriggerSource.fromExtra(null))
        assertEquals(TriggerSource.UNKNOWN, TriggerSource.fromExtra(""))
        assertEquals(TriggerSource.UNKNOWN, TriggerSource.fromExtra("side_button"))
        assertEquals(TriggerSource.UNKNOWN, TriggerSource.fromExtra("unknown"))
        assertEquals(TriggerSource.UNKNOWN, TriggerSource.fromExtra("TILE"))
    }

    @Test
    fun everyRealSurfaceParsesFromItsOwnWireName() {
        assertEquals(TriggerSource.BUBBLE_TAP, TriggerSource.fromExtra("bubble_tap"))
        assertEquals(TriggerSource.BUBBLE_HOLD, TriggerSource.fromExtra("bubble_hold"))
        assertEquals(TriggerSource.ASSIST, TriggerSource.fromExtra("assist"))
        assertEquals(TriggerSource.TILE, TriggerSource.fromExtra("tile"))
        assertEquals(TriggerSource.APP, TriggerSource.fromExtra("app"))
    }

    @Test
    fun theExportedAssistLauncherReadsAssistOnlyAndInternalLauncherReadsTheExtra() {
        // Exported side-button trampoline: only ACTION_ASSIST is admitted, always as ASSIST.
        val assist = VoiceInputActivity.resolveExternalCommand(Intent.ACTION_ASSIST)
        assertEquals(TriggerSource.ASSIST, assist?.trigger)
        assertEquals(DictationSessionService.ACTION_TOGGLE, assist?.action)
        assertNull(assist?.requestToken)
        assertNull(VoiceInputActivity.resolveExternalCommand(null))
        assertNull(VoiceInputActivity.resolveExternalCommand(Intent.ACTION_MAIN))
        assertNull(VoiceInputActivity.resolveExternalCommand(Intent.ACTION_VIEW))

        // Non-exported internal trampoline: the tile and the app name themselves via extra.
        assertEquals(TriggerSource.TILE, InternalVoiceLauncherActivity.triggerOf("tile"))
        assertEquals(TriggerSource.APP, InternalVoiceLauncherActivity.triggerOf("app"))
        // Absent or garbage extra stays unknown, never guessed.
        assertEquals(TriggerSource.UNKNOWN, InternalVoiceLauncherActivity.triggerOf(null))
        assertEquals(TriggerSource.UNKNOWN, InternalVoiceLauncherActivity.triggerOf("garbage"))
    }

    @Test
    fun theWireVocabularyIsPinned() {
        assertEquals(
            listOf("bubble_tap", "bubble_hold", "assist", "tile", "app", "unknown"),
            TriggerSource.entries.map { it.wire },
        )
    }
}
