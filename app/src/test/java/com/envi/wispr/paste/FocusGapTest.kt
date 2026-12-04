package com.envi.wispr.paste

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusGapTest {
    @Test fun anUnbrokenGapPassesOnlyAfterTheGrace() {
        val gap = FocusGap(600)
        gap.beginCheck(); assertFalse(gap.sawNothing(1_000))
        gap.beginCheck(); assertFalse(gap.sawNothing(1_500))
        gap.beginCheck(); assertTrue(gap.sawNothing(1_600))
    }

    @Test fun aCheckThatSawFocusBreaksTheGap() {
        val gap = FocusGap(600)
        gap.beginCheck(); assertFalse(gap.sawNothing(1_000))
        gap.beginCheck() // a control held focus: no sawNothing for this check
        gap.beginCheck(); assertFalse(gap.sawNothing(1_700))
        gap.beginCheck(); assertFalse(gap.sawNothing(2_200))
        gap.beginCheck(); assertTrue(gap.sawNothing(2_300))
    }

    @Test fun aNewPinStartsAFreshGap() {
        val gap = FocusGap(600)
        gap.beginCheck(); assertFalse(gap.sawNothing(1_000))
        gap.reset()
        gap.beginCheck(); assertFalse(gap.sawNothing(1_700))
    }
}
