package com.envi.wispr.paste

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusGapTest {
    @Test fun anUnbrokenGapFromTheFirstCheckPassesOnlyAfterTheGrace() {
        val gap = FocusGap(600)
        gap.pin()
        gap.beginCheck(); assertFalse(gap.sawNothing(1_000))
        gap.beginCheck(); assertFalse(gap.sawNothing(1_500))
        gap.beginCheck(); assertTrue(gap.sawNothing(1_600))
    }

    @Test fun aCheckThatSawFocusEndsTheGapForThePin() {
        val gap = FocusGap(600)
        gap.pin()
        gap.beginCheck(); assertFalse(gap.sawNothing(1_000))
        gap.beginCheck() // a control held focus: no sawNothing for this check
        gap.beginCheck(); assertFalse(gap.sawNothing(1_700))
        gap.beginCheck(); assertFalse(gap.sawNothing(9_000))
    }

    @Test fun anInterruptionEndsTheGapForThePin() {
        val gap = FocusGap(600)
        gap.pin()
        gap.beginCheck(); assertFalse(gap.sawNothing(1_000))
        gap.interrupt()
        gap.beginCheck(); assertFalse(gap.sawNothing(1_700))
        gap.beginCheck(); assertFalse(gap.sawNothing(9_000))
    }

    @Test fun aNewPinStartsAFreshGap() {
        val gap = FocusGap(600)
        gap.pin()
        gap.beginCheck(); assertFalse(gap.sawNothing(1_000))
        gap.interrupt()
        gap.pin()
        gap.beginCheck(); assertFalse(gap.sawNothing(1_700))
        gap.beginCheck(); assertTrue(gap.sawNothing(2_300))
    }
}
