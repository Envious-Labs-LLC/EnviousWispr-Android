package com.envi.wispr.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** Product outcome: phones retain their bottom bar and short windows never show two clipped panes. */
class WindowLayoutTest {
    @Test fun sizeAndHeightSelectTheVisibleNavigation() {
        assertEquals(WindowLayout.Compact, windowLayout(360, 800, 1f))
        assertEquals(WindowLayout.Compact, windowLayout(599, 800, 1f))
        assertEquals(WindowLayout.Rail, windowLayout(600, 800, 1f))
        assertEquals(WindowLayout.Rail, windowLayout(839, 800, 1f))
        assertEquals(WindowLayout.Compact, windowLayout(1280, 479, 1f))
        assertEquals(WindowLayout.Paired, windowLayout(840, 480, 1f))
        assertEquals(WindowLayout.Paired, windowLayout(1199, 800, 1f))
        assertEquals(WindowLayout.Expanded, windowLayout(1200, 800, 1f))
        assertEquals(WindowLayout.Paired, windowLayout(1280, 800, 1.5f))
        assertEquals(WindowLayout.Compact, windowLayout(320, 700, 2f))
    }
}
