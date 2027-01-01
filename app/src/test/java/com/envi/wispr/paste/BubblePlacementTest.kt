package com.envi.wispr.paste

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * PRODUCT OUTCOME. When these fail, the user sees the bubble behind the keyboard, off the edge of the
 * screen, or forgetting where it was put once the keyboard closes.
 */
class BubblePlacementTest {

    // A 1000 x 2000 screen with a 100 px status bar and a 100 px navigation bar already removed.
    private val usable = Box(left = 0, top = 100, right = 1000, bottom = 1900)
    private val size = 56
    private val margin = 12

    @Test
    fun theDefaultSitsAtTheRightEdgeAboveTheKeyboard() {
        val bounds = BubbleBounds(usable, keyboardTop = 1200)
        val box = BubblePlacement.bubbleBox(BubblePosition.DEFAULT, bounds, size, margin)!!
        assertEquals(1000 - margin - size, box.left)
        assertEquals(1200 - margin - size, box.top)
    }

    @Test
    fun theKeyboardClampsTheBubbleUpwardWithoutChangingTheStoredFraction() {
        val position = BubblePosition(BubbleSide.LEFT, 0.9f)
        val open = BubblePlacement.bubbleBox(position, BubbleBounds(usable, keyboardTop = 1200), size, margin)!!
        val closed = BubblePlacement.bubbleBox(position, BubbleBounds(usable, keyboardTop = null), size, margin)!!
        assertEquals(1200 - margin - size, open.top)
        // Closed: 0.9 of the full range, well below where the keyboard had clamped it.
        val minTop = 100 + margin
        val maxTop = 1900 - margin - size
        assertEquals(minTop + Math.round((maxTop - minTop) * 0.9f), closed.top)
        assertEquals(margin, closed.left)
    }

    @Test
    fun aRangeShorterThanTheBubbleHidesItInsteadOfPlacingItOffScreen() {
        val tiny = Box(0, 100, 1000, 160)
        assertNull(BubblePlacement.bubbleBox(BubblePosition.DEFAULT, BubbleBounds(tiny, null), size, margin))
        val keyboardCoversAll = BubbleBounds(usable, keyboardTop = 130)
        assertNull(BubblePlacement.bubbleBox(BubblePosition.DEFAULT, keyboardCoversAll, size, margin))
    }

    @Test
    fun snapPicksTheNearerSideAndKeepsTheHeightAsAFraction() {
        val bounds = BubbleBounds(usable, null)
        val left = BubblePlacement.snap(dragLeft = 300, dragTop = 100 + margin, bounds, size, margin)
        assertEquals(BubbleSide.LEFT, left.side)
        assertEquals(0f, left.fraction)
        val right = BubblePlacement.snap(dragLeft = 600, dragTop = 1900 - margin - size, bounds, size, margin)
        assertEquals(BubbleSide.RIGHT, right.side)
        assertEquals(1f, right.fraction)
    }

    @Test
    fun snapDuringAnOpenKeyboardStillMeasuresAgainstTheFullRange() {
        // Dropped just above the keyboard: that is about 0.6 of the keyboard-free range, so when the
        // keyboard closes the bubble stays where the finger left it rather than jumping to the bottom.
        val bounds = BubbleBounds(usable, keyboardTop = 1200)
        val snapped = BubblePlacement.snap(dragLeft = 900, dragTop = 1200 - margin - size, bounds, size, margin)
        val minTop = 100 + margin
        val maxTop = 1900 - margin - size
        val expected = (1200 - margin - size - minTop).toFloat() / (maxTop - minTop)
        assertEquals(expected, snapped.fraction, 0.0001f)
    }

    @Test
    fun thePillAnchorsToTheDockedSideAndGrowsInward() {
        val bounds = BubbleBounds(usable, keyboardTop = 1200)
        val bubble = BubblePlacement.bubbleBox(BubblePosition(BubbleSide.RIGHT, 0.5f), bounds, size, margin)!!
        val pill = BubblePlacement.pillBox(BubblePosition(BubbleSide.RIGHT, 0.5f), bubble, bounds, widthPx = 976, heightPx = 60, marginPx = margin)
        assertEquals(bubble.right, pill.right)
        assertEquals(976, pill.width)
        assertEquals(bubble.centerY, pill.centerY)

        val leftBubble = BubblePlacement.bubbleBox(BubblePosition(BubbleSide.LEFT, 0.5f), bounds, size, margin)!!
        val leftPill = BubblePlacement.pillBox(BubblePosition(BubbleSide.LEFT, 0.5f), leftBubble, bounds, 976, 60, margin)
        assertEquals(leftBubble.left, leftPill.left)
    }

    @Test
    fun aTallerPillWithAWarningLineStaysAboveTheKeyboard() {
        // Bubble at the default dock, just above a keyboard at 1200. A 60 px pill fits on the bubble's
        // row; a 110 px column (pill plus a notice) must move up so its bottom stays above the keyboard.
        val bounds = BubbleBounds(usable, keyboardTop = 1200)
        val bubble = BubblePlacement.bubbleBox(BubblePosition.DEFAULT, bounds, size, margin)!!
        val plain = BubblePlacement.pillBox(BubblePosition.DEFAULT, bubble, bounds, 976, 60, margin)
        val withNotice = BubblePlacement.pillBox(BubblePosition.DEFAULT, bubble, bounds, 976, 110, margin)
        assertEquals(true, plain.bottom <= 1200 - margin)
        assertEquals(true, withNotice.bottom <= 1200 - margin)
        assertEquals(110, withNotice.height)
    }

    @Test
    fun thePillIsPulledInsideTheScreenWhenTheBubbleSitsAtTheVeryTop() {
        val bounds = BubbleBounds(usable, null)
        val bubble = BubblePlacement.bubbleBox(BubblePosition(BubbleSide.RIGHT, 0f), bounds, size, margin)!!
        val pill = BubblePlacement.pillBox(BubblePosition(BubbleSide.RIGHT, 0f), bubble, bounds, 976, 120, margin)
        assertEquals(100 + margin, pill.top)
    }

    @Test
    fun theHideTargetSitsCentredInTheStripAboveTheKeyboardOrTheBottomEdge() {
        val withKeyboard = BubbleBounds(usable, keyboardTop = 1200)
        val target = BubblePlacement.hideTargetBox(withKeyboard, widthPx = 300, heightPx = 44, stripPx = 72)
        assertEquals(500, target.centerX)
        assertEquals(1200 - 72 + 14, target.top)
        val noKeyboard = BubblePlacement.hideTargetBox(BubbleBounds(usable, null), 300, 44, 72)
        assertEquals(1900 - 72 + 14, noKeyboard.top)
    }

    @Test
    fun aSidewaysDragFromTheDefaultDockDocksAndNeverHides() {
        // The default dock's centre is 40 px above the keyboard, inside any full-width strip. Only the
        // drawn target counts, so dragging straight across the bottom to the other edge is a dock.
        val bounds = BubbleBounds(usable, keyboardTop = 1200)
        val target = BubblePlacement.hideTargetBox(bounds, widthPx = 300, heightPx = 44, stripPx = 72)
        val defaultBox = BubblePlacement.bubbleBox(BubblePosition.DEFAULT, bounds, size, margin)!!
        assertEquals(false, BubblePlacement.overHideTarget(defaultBox.left, defaultBox.top, size, target, slackPx = 16))
        assertEquals(false, BubblePlacement.overHideTarget(margin, defaultBox.top, size, target, slackPx = 16))
        // Over the drawn label it hides, with a little slack around it.
        assertEquals(true, BubblePlacement.overHideTarget(target.centerX - size / 2, target.centerY - size / 2, size, target, slackPx = 16))
        assertEquals(true, BubblePlacement.overHideTarget(target.right + 10 - size / 2, target.centerY - size / 2, size, target, slackPx = 16))
        assertEquals(false, BubblePlacement.overHideTarget(target.right + 40 - size / 2, target.centerY - size / 2, size, target, slackPx = 16))
    }

    @Test
    fun aStoredPositionIsTrustedOnlyWhenItIsWellFormedAndInRange() {
        assertEquals(BubblePosition(BubbleSide.LEFT, 0.25f), BubblePosition.parse("LEFT", 0.25f))
        assertNull(BubblePosition.parse("MIDDLE", 0.25f))
        assertNull(BubblePosition.parse(null, 0.25f))
        assertNull(BubblePosition.parse("RIGHT", null))
        assertNull(BubblePosition.parse("RIGHT", 1.5f))
        assertNull(BubblePosition.parse("RIGHT", -0.1f))
        assertNull(BubblePosition.parse("RIGHT", Float.NaN))
    }

    @Test
    fun pillWidthStaysAtBaseUpToThresholdAndGrowsAtHighFontScaleWithinUsableBounds() {
        val wide = BubbleBounds(Box(0, 100, 1000, 1900), null)
        assertEquals(232, BubblePlacement.pillWidth(232, wide, margin, fontScale = 0.85f, scaleWithFont = true))
        assertEquals(232, BubblePlacement.pillWidth(232, wide, margin, fontScale = 1.0f, scaleWithFont = true))
        assertEquals(232, BubblePlacement.pillWidth(232, wide, margin, fontScale = 1.2f, scaleWithFont = true))
        assertEquals(290, BubblePlacement.pillWidth(232, wide, margin, fontScale = 1.5f, scaleWithFont = true))
        assertEquals(387, BubblePlacement.pillWidth(232, wide, margin, fontScale = 2.0f, scaleWithFont = true))

        // On a 320 px narrow screen, 200% font scale clamps cleanly to usable width minus margins (296 px).
        val narrow = BubbleBounds(Box(0, 100, 320, 900), null)
        assertEquals(296, BubblePlacement.pillWidth(232, narrow, margin, fontScale = 2.0f, scaleWithFont = true))
        // Compact pill without a notice stays at its base width even at 200% font scale.
        assertEquals(216, BubblePlacement.pillWidth(216, narrow, margin, fontScale = 2.0f, scaleWithFont = false))
    }

    @Test
    fun pillWidthHandlesNonFiniteScaleAndTinyScreensSafely() {
        val wide = BubbleBounds(Box(0, 100, 1000, 1900), null)
        assertEquals(232, BubblePlacement.pillWidth(232, wide, margin, fontScale = Float.NaN, scaleWithFont = true))
        assertEquals(232, BubblePlacement.pillWidth(232, wide, margin, fontScale = Float.POSITIVE_INFINITY, scaleWithFont = true))
        assertEquals(232, BubblePlacement.pillWidth(232, wide, margin, fontScale = -1f, scaleWithFont = true))
        val tiny = BubbleBounds(Box(0, 0, 10, 100), null)
        assertEquals(1, BubblePlacement.pillWidth(232, tiny, margin, fontScale = 2.0f, scaleWithFont = true))
    }

    @Test
    fun pillBoxKeepsHorizontalEdgesInsideUsableMargins() {
        val narrow = BubbleBounds(Box(0, 100, 320, 900), null)
        val insetBubble = Box(left = 100, top = 400, right = 156, bottom = 456)
        val rightPill = BubblePlacement.pillBox(BubblePosition(BubbleSide.RIGHT, 0.5f), insetBubble, narrow, widthPx = 296, heightPx = 60, marginPx = margin)
        assertEquals(margin, rightPill.left)
        assertEquals(320 - margin, rightPill.right)
        val leftPill = BubblePlacement.pillBox(BubblePosition(BubbleSide.LEFT, 0.5f), insetBubble, narrow, widthPx = 296, heightPx = margin * 5, marginPx = margin)
        assertEquals(margin, leftPill.left)
        assertEquals(320 - margin, leftPill.right)
    }

    @Test fun splitWindowTracksTheDividerWithoutChangingTheSavedDock() {
        val left = BubbleWindows(mapOf(9 to Box(0, 0, 490, 2000), 10 to Box(510, 0, 1000, 2000)), Box(0, 1200, 1000, 2000))
        fun dock(layout: BubbleWindows, id: Int) = BubblePlacement.bubbleBox(
            BubblePosition.DEFAULT, layout.bounds(usable, 2000, id, null)!!, size, margin,
        )
        assertEquals(Box(422, 1132, 478, 1188), dock(left, 9))
        assertEquals(Box(932, 1132, 988, 1188), dock(left, 10))
        assertEquals(Box(622, 1132, 678, 1188), dock(left.copy(apps = mapOf(9 to Box(0, 0, 690, 2000))), 9))
        assertNull(left.bounds(usable, 2000, 99, null))
        val bounds = left.bounds(usable, 2000, 9, null)!!
        assertEquals(Box(246, 1128, 478, 1188), BubblePlacement.pillBox(BubblePosition.DEFAULT, dock(left, 9)!!, bounds, 232, 60, margin))
    }

    @Test fun keyboardInAnotherPaneDoesNotDisplaceTheBubbleAndFloatingKeysAreAvoided() {
        val pane = Box(520, 100, 1000, 1900)
        val layout = BubbleWindows(mapOf(2 to pane), Box(0, 1200, 500, 2000))
        val bounds = layout.bounds(usable, 2000, 2, null)!!
        assertNull(bounds.keyboardTop)
        assertEquals(Box(932, 1832, 988, 1888), BubblePlacement.bubbleBox(BubblePosition.DEFAULT, bounds, size, margin))
        val floating = layout.copy(keyboard = Box(750, 1600, 1000, 1890)).bounds(usable, 2000, 2, null)!!
        assertEquals(Box(932, 1532, 988, 1588), BubblePlacement.bubbleBox(BubblePosition.DEFAULT, floating, size, margin))
        val topPane = layout.copy(apps = mapOf(2 to Box(0, 0, 1000, 950)), keyboard = Box(0, 1100, 1000, 2000))
        assertEquals(Box(932, 882, 988, 938), BubblePlacement.bubbleBox(BubblePosition.DEFAULT, topPane.bounds(usable, 2000, 2, null)!!, size, margin))
    }

    @Test fun splitEditorAndDividerDoNotCoverTheControl() {
        val bounds = BubbleWindows(mapOf(7 to Box(0, 0, 490, 2000)), dividers = listOf(Box(450, 1500, 540, 1900)))
            .bounds(usable, 2000, 7, Box(10, 1350, 480, 1900))!!
        assertEquals(Box(422, 1282, 478, 1338), BubblePlacement.bubbleBox(BubblePosition.DEFAULT, bounds, size, margin))
        assertNull(BubblePlacement.bubbleBox(BubblePosition.DEFAULT, BubbleBounds(Box(0, 0, 40, 160), null), size, margin))
    }

    @Test fun theSplitBubbleClearsSendBesideTheEditorWithoutMovingThePhoneDock() {
        val field = Box(30, 1780, 402, 1890)
        val split = BubbleWindows(mapOf(1 to Box(0, 0, 490, 2000)))
        val bounds = split.bounds(usable, 2000, 1, field)!!
        assertEquals(Box(422, 1712, 478, 1768), BubblePlacement.bubbleBox(BubblePosition.DEFAULT, bounds, size, margin))
        val phone = split.bounds(bounds.usable, 2000, 1, field)!!
        assertEquals(Box(422, 1832, 478, 1888), BubblePlacement.bubbleBox(BubblePosition.DEFAULT, phone, size, margin))
    }
}
