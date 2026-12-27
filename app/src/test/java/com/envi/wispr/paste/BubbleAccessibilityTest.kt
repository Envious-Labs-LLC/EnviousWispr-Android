package com.envi.wispr.paste

import android.content.Context
import android.widget.Button
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Accessibility & font-scaling invariants for the floating recorder overlay (A11Y-P0-3, A11Y-P1-7).
 *
 * Keeps the runtime constants, button role semantics, >= 48 dp hit-target geometry, live-region wiring,
 * non-focusable window flags, pill container semantics, and adaptive font-scale layout locked against drift.
 */
class BubbleAccessibilityTest {

    private val bubbleViews = File("src/main/java/com/envi/wispr/paste/BubbleViews.kt").readText()
    private val overlay = File("src/main/java/com/envi/wispr/paste/RecordingAccessibilityOverlay.kt").readText()
    private val glyphView = File("src/main/java/com/envi/wispr/paste/ActionGlyphView.kt").readText()

    @Test
    fun actionControlsMeetMinimumTouchTargetWhilePreservingVisualCircleGeometry() {
        assertTrue(
            "Cancel and accept controls must be at least 48 dp",
            RecordingAccessibilityOverlay.CONTROL_TARGET_DP >= 48,
        )
        assertEquals(
            "48 dp target inset 4 dp on each side paints the exact 40 dp circle",
            2 * RecordingAccessibilityOverlay.CONTROL_RADIUS_DP,
            RecordingAccessibilityOverlay.CONTROL_TARGET_DP - 2 * RecordingAccessibilityOverlay.CONTROL_INSET_DP,
        )
        assertEquals(
            "Full pill vertical padding plus 48 dp targets preserves the 60 dp pill height",
            RecordingAccessibilityOverlay.PILL_HEIGHT_DP,
            RecordingAccessibilityOverlay.CONTROL_TARGET_DP + 2 * RecordingAccessibilityOverlay.FULL_PILL_VERTICAL_PADDING_DP,
        )
        assertEquals(44, RecordingAccessibilityOverlay.TIMER_MIN_HEIGHT_DP)
        assertEquals(4, RecordingAccessibilityOverlay.NOTICE_MAX_LINES)
    }

    @Test
    fun actionGlyphViewExposesButtonSemanticsAndRespectsInsetPadding() {
        val cross = ActionGlyphView(StubContext(), ActionGlyph.CROSS)
        val check = ActionGlyphView(StubContext(), ActionGlyph.CHECK)
        assertEquals(Button::class.java.name, cross.accessibilityClassName)
        assertEquals(Button::class.java.name, check.accessibilityClassName)
        assertTrue(glyphView.contains("width - paddingLeft - paddingRight"))
        assertTrue(glyphView.contains("height - paddingTop - paddingBottom"))
    }

    @Test
    fun overlayWindowParamsPreserveFlagNotFocusableWhileControlsAreFocusable() {
        val mainParams = overlay.substringAfter("private val layoutParams = WindowManager.LayoutParams(")
            .substringBefore("private val hideTargetParams")
        assertTrue(mainParams.contains("WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE"))
        val hideParams = overlay.substringAfter("private val hideTargetParams = WindowManager.LayoutParams(")
            .substringBefore("/** What each gesture does")
        assertTrue(hideParams.contains("WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE"))

        val actionButton = bubbleViews.substringAfter("private fun actionButton(")
            .substringBefore("private fun controlBackground(")
        assertTrue(actionButton.contains("isFocusable = true"))
        assertTrue(actionButton.contains("isFocusableInTouchMode = false"))
        assertTrue(actionButton.contains("background = controlBackground(color)"))
        val controlBg = bubbleViews.substringAfter("private fun controlBackground(")
            .substringBefore("private fun brandTypeface(")
        assertTrue(controlBg.contains("InsetDrawable("))
        val buildPill = bubbleViews.substringAfter("private fun buildPill()").substringBefore("private fun buildHideTarget()")
        assertTrue(buildPill.contains("val controlTarget = dp(RecordingAccessibilityOverlay.CONTROL_TARGET_DP)"))
        assertTrue(buildPill.contains("container.addView(cancelButton, LinearLayout.LayoutParams(controlTarget, controlTarget))"))
        assertTrue(buildPill.contains("container.addView(acceptButton, LinearLayout.LayoutParams(controlTarget, controlTarget))"))
    }

    @Test
    fun pillClearsRedundantContentDescriptionInFullModeAndKeepsCompactLabel() {
        assertEquals("Recording. Let go to finish.", RecordingAccessibilityOverlay.COMPACT_PILL_LABEL)
        assertFalse("Full mode must not keep the stray container label", bubbleViews.contains("\"Recording controls\""))
        val layOut = bubbleViews.substringAfter("fun layOutPill(").substringBefore("private fun buildRoot()")
        assertTrue(layOut.contains("pill.contentDescription = if (compact) RecordingAccessibilityOverlay.COMPACT_PILL_LABEL else null"))
        assertTrue(layOut.contains("pill.importantForAccessibility = if (compact) View.IMPORTANT_FOR_ACCESSIBILITY_YES else View.IMPORTANT_FOR_ACCESSIBILITY_NO"))
        val buildPill = bubbleViews.substringAfter("private fun buildPill()").substringBefore("private fun buildHideTarget()")
        assertTrue(buildPill.contains("contentDescription = null"))
        assertTrue(buildPill.contains("importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO"))
    }

    @Test
    fun noticeUsesPoliteLiveRegionFourLinesEllipsizeAndAnnouncesOnlyOnChange() {
        val column = bubbleViews.substringAfter("private fun buildPillColumn()").substringBefore("private fun buildPill()")
        assertTrue(column.contains("accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE"))
        assertTrue(column.contains("maxLines = RecordingAccessibilityOverlay.NOTICE_MAX_LINES"))
        assertTrue(column.contains("ellipsize = TextUtils.TruncateAt.END"))

        val onChanged = overlay.substringAfter("override fun onChanged(").substringBefore("// ---- rendering")
        assertTrue("Notice must only update when it changes so elapsed ticks do not repeat announcements", onChanged.contains("if (noticeChanged) updateNotice(line)"))
        val updateNotice = onChanged.substringAfter("private fun updateNotice(")
        val visAt = updateNotice.indexOf("notice.visibility = View.VISIBLE")
        val textAt = updateNotice.indexOf("notice.text = line")
        assertTrue("Notice becomes VISIBLE before updating text so live-region fires reliably", visAt in 0 until textAt)
        assertFalse("Notice relies on TextView.text without duplicate contentDescription", updateNotice.contains("notice.contentDescription"))
    }

    @Test
    fun timerWrapsHeightWithMinHeightAndRenderComputesAdaptivePillWidthBeforeMeasuring() {
        val buildPill = bubbleViews.substringAfter("private fun buildPill()").substringBefore("private fun buildHideTarget()")
        assertTrue(buildPill.contains("minHeight = dp(RecordingAccessibilityOverlay.TIMER_MIN_HEIGHT_DP)"))
        assertTrue(buildPill.contains("LinearLayout.LayoutParams(WRAP, WRAP)"))
        assertFalse("Timer must not pin a fixed 44 dp height", buildPill.contains("LinearLayout.LayoutParams(WRAP, dp(44))"))

        val render = overlay.substringAfter("private fun render()").substringBefore("private fun showShape(")
        assertTrue(render.contains("views.syncFontScale(fontScale)"))
        val widthAt = render.indexOf("BubblePlacement.pillWidth(")
        val measureAt = render.indexOf("pillColumn.measure(")
        assertTrue("Adaptive width must be resolved before measuring pillColumn", widthAt in 0 until measureAt)
    }

    @Test
    fun bubbleCustomActionsHaveConciseLabelsAndDelegateHandlers() {
        assertEquals("Start dictation", RecordingAccessibilityOverlay.BUBBLE_CLICK_ACTION_LABEL)
        assertEquals("Touch and hold to talk", RecordingAccessibilityOverlay.BUBBLE_HOLD_ACTION_LABEL)
        assertEquals("Hide for this field", RecordingAccessibilityOverlay.BUBBLE_HIDE_ACTION_LABEL)
        val bubble = bubbleViews.substringAfter("private fun buildBubble()").substringBefore("private fun buildPillColumn()")
        assertTrue(bubble.contains("isFocusable = true"))
        assertTrue(bubble.contains("isFocusableInTouchMode = false"))
        assertTrue(bubble.contains("info.className = Button::class.java.name"))
        assertTrue(bubble.contains("AccessibilityNodeInfoCompat.ACTION_CLICK"))
        assertTrue(bubble.contains("R.id.action_bubble_hold_to_talk"))
        assertTrue(bubble.contains("R.id.action_bubble_hide_for_field"))
        assertTrue(bubble.contains("onBubbleHoldToTalk()"))
        assertTrue(bubble.contains("onBubbleHideForField()"))
        // Busy bubble keeps Hide for this field available while suppressing start actions.
        val hideAt = bubble.indexOf("R.id.action_bubble_hide_for_field")
        val busyGuardAt = bubble.indexOf("if (!canStartDictation())")
        val clickAt = bubble.indexOf("AccessibilityNodeInfoCompat.ACTION_CLICK")
        val holdAt = bubble.indexOf("R.id.action_bubble_hold_to_talk")
        assertTrue("Hide stays available when busy, while start actions are gated on canStartDictation", hideAt in 0 until busyGuardAt && busyGuardAt < clickAt && busyGuardAt < holdAt)
        assertTrue(bubble.contains("info.removeAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK)"))
        assertTrue(overlay.contains("canStartDictation = { snapshot.phase == RecordingOverlayState.Phase.IDLE },"))
    }

    /** Minimal Context stub for JVM tests (`unitTests.isReturnDefaultValues = true`); only Kotlin overrides are asserted. */
    private class StubContext : android.content.ContextWrapper(null)
}
