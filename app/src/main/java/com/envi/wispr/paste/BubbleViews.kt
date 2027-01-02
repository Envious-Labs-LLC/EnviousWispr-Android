package com.envi.wispr.paste

import android.content.Context
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams.MATCH_PARENT as MATCH
import android.widget.LinearLayout.LayoutParams.WRAP_CONTENT as WRAP
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.envi.wispr.R

/**
 * The floating recorder's views, built and painted (#360): the lips bubble, the pill with its clock, rail and two
 * controls, the notice under it, and the "Drop to hide" label. Nothing here decides where a window goes or what a
 * touch meant; [RecordingAccessibilityOverlay] owns the windows and hands every touch and click back through the
 * callbacks it passes in.
 */
internal class BubbleViews(
    private val context: Context,
    private val canStartDictation: () -> Boolean,
    private val onBubbleTouch: (MotionEvent) -> Boolean,
    private val onBubbleClick: () -> Unit,
    private val onBubbleHoldToTalk: () -> Unit,
    private val onBubbleHideForField: () -> Unit,
    onCancel: () -> Unit,
    onAccept: () -> Unit,
    private val onConfigurationChanged: () -> Unit,
) {
    private val density = context.resources.displayMetrics.density
    private var appliedFontScale = context.resources.configuration.fontScale
    /** Declared before the views: `buildPill` applies it while the views are still being built. */
    private var look = BubbleLook.DEFAULT
    val timer = InkEdgedTextView(context)
    val meter = RecordingLevelMeterView(context)
    private val recordMark = RecordMarkView(context)
    val notice = TextView(context)
    val bubbleMark = BrandMarkView(context)
    private val cancelButton = actionButton(ActionGlyph.CROSS, "Cancel", BrandPalette.NEUTRAL_CONTROL) { onCancel() }
    private val acceptButton = actionButton(ActionGlyph.CHECK, "Stop and use these words", BrandPalette.ACCENT) { onAccept() }
    val bubble = buildBubble()
    val pillColumn = buildPillColumn()
    val root = buildRoot()
    val hideTarget = buildHideTarget()
    /** What the pill's parts were last laid out for; null until the first pill. */
    private var pillCompact: Boolean? = null

    /** The look the user chose in Settings > Appearance. Idempotent. */
    fun setLook(look: BubbleLook) {
        if (this.look == look) return
        this.look = look
        applyLook()
    }

    /**
     * Whether the earbuds are the chosen microphone right now (#171): the lips and the rail take the earbud rainbow,
     * and the bubble's spoken label says so. Idempotent.
     */
    fun setEarbuds(earbuds: Boolean) {
        val palette = if (earbuds) BrandPalette.RAINBOW_EARBUDS else BrandPalette.RAINBOW
        bubbleMark.palette = palette
        meter.palette = palette
        bubble.contentDescription = if (earbuds) RecordingAccessibilityOverlay.BUBBLE_LABEL_EARBUDS else RecordingAccessibilityOverlay.BUBBLE_LABEL
    }

    /**
     * Re-applies SP text sizes when system font scale changes while the overlay service stays alive.
     * `TextView.textSize` resolves SP to pixels when set, so existing overlay views must re-apply on scale changes.
     */
    fun syncFontScale(fontScale: Float = context.resources.configuration.fontScale) {
        if (!fontScale.isFinite() || fontScale == appliedFontScale) return
        appliedFontScale = fontScale
        timer.textSize = RecordingAccessibilityOverlay.TIMER_TEXT_SP
        notice.textSize = RecordingAccessibilityOverlay.NOTICE_TEXT_SP
        hideTarget.textSize = RecordingAccessibilityOverlay.HIDE_TARGET_TEXT_SP
    }

    /**
     * Paint the three surfaces for [look]. One ground colour and one shadow depth shared by the bubble
     * and both pills, no outline on any of them; the lips, the rail and the clock carry the look's ink
     * edge (the lips a thinner one), so all three read on a white page and a dark one alike. The values are
     * Codex's from `docs/mockups/android-bubble-v2/README.md`, ported one to one.
     */
    private fun applyLook() {
        val ground = look.surfaceFill
        val shadow = dp(look.surfaceElevationDp).toFloat()
        // The bubble's visible ground is a 48 dp square inside the 56 dp touch target.
        bubble.background = if (ground ushr 24 == 0) {
            null
        } else {
            InsetDrawable(roundedBackground(ground, dp(RecordingAccessibilityOverlay.BUBBLE_RADIUS_DP).toFloat()), dp(RecordingAccessibilityOverlay.BUBBLE_INSET_DP))
        }
        bubble.elevation = shadow
        bubble.outlineSpotShadowColor = BrandPalette.PILL_BACKGROUND
        bubble.outlineAmbientShadowColor = BrandPalette.PILL_BACKGROUND
        val lipsInset = dp((RecordingAccessibilityOverlay.BUBBLE_DP - look.lipsDp) / 2)
        bubbleMark.setPadding(lipsInset, lipsInset, lipsInset, lipsInset)
        bubbleMark.inkEdgePx = look.lipsEdgeDp * density
        pill.background = if (ground ushr 24 == 0) null else roundedBackground(ground, dp(RecordingAccessibilityOverlay.PILL_RADIUS_DP).toFloat())
        pill.elevation = shadow
        pill.outlineSpotShadowColor = BrandPalette.PILL_BACKGROUND
        pill.outlineAmbientShadowColor = BrandPalette.PILL_BACKGROUND
        meter.inkEdgePx = look.inkEdgeDp * density
        // The clock's edge is heavier than the bars': 1.5 dp, Codex's value, so the digits hold their
        // shape on a white page at 15 sp.
        timer.inkEdgePx = if (look.inkEdgeDp > 0f) RecordingAccessibilityOverlay.CLOCK_INK_EDGE_DP * density else 0f
        // The two controls are see-through like the ground they sit on; only their glyphs are solid.
        // Each 48 dp touch target insets its 40 dp circle by 4 dp so visual geometry stays unchanged.
        cancelButton.background = controlBackground(look.cancelFill)
        acceptButton.background = controlBackground(look.acceptFill)
    }

    /**
     * Two layouts of the one pill, either of them mirrored. Full: time, rail, cancel, accept, at the
     * bubble's edge. Compact, for a hold: the rail and a recording mark, because the finger is already
     * the control and everything else was noise while it was down (founder 2026-09-13, from Wispr Flow's
     * hold pill). The mark sits at the thumb end, under the finger, and the rail keeps the rest: build
     * 130 ran the rail under the thumb and half of it was hidden (founder 2026-09-15). Same height
     * either way, so the pill never jumps between the two.
     *
     * [mirrored] flips the row for a bubble docked on the LEFT, so accept sits at the left edge under
     * the thumb that put the bubble there, rather than across the pill (founder 2026-09-13). The row's
     * layout direction does the flipping, which keeps every margin between the same two neighbours.
     */
    fun layOutPill(compact: Boolean, mirrored: Boolean) {
        pill.layoutDirection = if (mirrored) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        if (pillCompact == compact) return
        pillCompact = compact
        val partsVisibility = if (compact) View.GONE else View.VISIBLE
        timer.visibility = partsVisibility
        cancelButton.visibility = partsVisibility
        acceptButton.visibility = partsVisibility
        recordMark.visibility = if (compact) View.VISIBLE else View.GONE
        (meter.layoutParams as LinearLayout.LayoutParams).apply {
            height = if (compact) dp(RecordingAccessibilityOverlay.COMPACT_RAIL_HEIGHT_DP) else dp(RecordingAccessibilityOverlay.RAIL_HEIGHT_DP)
            marginEnd = if (compact) dp(10) else dp(RecordingAccessibilityOverlay.FULL_PILL_RAIL_END_MARGIN_DP)
        }
        meter.layoutParams = meter.layoutParams
        meter.barCount = if (compact) RecordingLevelMeterView.BAR_COUNT else RecordingAccessibilityOverlay.FULL_PILL_BARS
        if (compact) {
            val horizontal = dp(16)
            val vertical = dp(RecordingAccessibilityOverlay.COMPACT_PILL_PADDING_DP)
            pill.setPaddingRelative(horizontal, vertical, horizontal, vertical)
        } else {
            val vertical = dp(RecordingAccessibilityOverlay.FULL_PILL_VERTICAL_PADDING_DP)
            pill.setPaddingRelative(
                dp(RecordingAccessibilityOverlay.FULL_PILL_START_PADDING_DP),
                vertical,
                dp(RecordingAccessibilityOverlay.FULL_PILL_END_PADDING_DP),
                vertical,
            )
        }
        // Full mode lets TalkBack traverse timer, cancel, and accept directly without a stray container stop.
        pill.contentDescription = if (compact) RecordingAccessibilityOverlay.COMPACT_PILL_LABEL else null
        pill.importantForAccessibility = if (compact) View.IMPORTANT_FOR_ACCESSIBILITY_YES else View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun buildRoot(): View {
        // The root listens for configuration changes itself. A rotation must cancel any gesture in
        // flight BEFORE relayout, and must not wait for a tick or an event to re-place the window.
        return object : FrameLayout(context) {
            override fun onConfigurationChanged(newConfig: Configuration?) {
                super.onConfigurationChanged(newConfig)
                syncFontScale(newConfig?.fontScale ?: context.resources.configuration.fontScale)
                onConfigurationChanged()
            }
        }.apply {
            addView(pillColumn, FrameLayout.LayoutParams(MATCH, WRAP))
            addView(bubble, FrameLayout.LayoutParams(dp(RecordingAccessibilityOverlay.BUBBLE_DP), dp(RecordingAccessibilityOverlay.BUBBLE_DP)))
        }
    }

    /**
     * The idle lips on a 56 dp touch target. Ground, shadow, lips size and ink edge come from the
     * chosen [BubbleLook] through [applyLook]; nothing here paints. The founder dropped the
     * violet-ringed dark circle on 2026-09-14 for Wispr Flow's lighter shape and then chose to
     * offer three looks rather than one.
     */
    private fun buildBubble(): View {
        return FrameLayout(context).apply {
            contentDescription = RecordingAccessibilityOverlay.BUBBLE_LABEL
            isClickable = true
            isFocusable = true
            isFocusableInTouchMode = false
            addView(bubbleMark, FrameLayout.LayoutParams(MATCH, MATCH))
            // The accessibility click action (a TalkBack double tap) arrives here, never through the
            // touch listener below, which consumes every real touch and resolves taps itself. So the
            // two routes cannot fire twice for one gesture (Codex review of the Play branch, round 3).
            setOnClickListener { onBubbleClick() }
            setOnTouchListener { _, event -> onBubbleTouch(event) }
            ViewCompat.setAccessibilityDelegate(
                this,
                object : AccessibilityDelegateCompat() {
                    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = Button::class.java.name
                        info.addAction(
                            AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                                R.id.action_bubble_hide_for_field,
                                RecordingAccessibilityOverlay.BUBBLE_HIDE_ACTION_LABEL,
                            ),
                        )
                        if (!canStartDictation()) {
                            info.isClickable = false
                            info.removeAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK)
                            return
                        }
                        info.addAction(
                            AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                                AccessibilityNodeInfoCompat.ACTION_CLICK,
                                RecordingAccessibilityOverlay.BUBBLE_CLICK_ACTION_LABEL,
                            ),
                        )
                        info.addAction(
                            AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                                R.id.action_bubble_hold_to_talk,
                                RecordingAccessibilityOverlay.BUBBLE_HOLD_ACTION_LABEL,
                            ),
                        )
                    }

                    override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean = when (action) {
                        R.id.action_bubble_hide_for_field -> {
                            onBubbleHideForField()
                            true
                        }
                        AccessibilityNodeInfoCompat.ACTION_CLICK ->
                            canStartDictation() && super.performAccessibilityAction(host, action, args)
                        R.id.action_bubble_hold_to_talk -> {
                            if (!canStartDictation()) {
                                false
                            } else {
                                onBubbleHoldToTalk()
                                true
                            }
                        }
                        else -> super.performAccessibilityAction(host, action, args)
                    }
                },
            )
        }
    }

    private fun buildPillColumn(): View {
        val pill = buildPill()

        // The notice sits BELOW the pill rather than inside it, so the pill keeps its shape and the
        // line can wrap. Hidden by default: an empty slot must not change what the recorder looks like.
        notice.apply {
            gravity = Gravity.CENTER
            setTextColor(BrandPalette.TEXT)
            typeface = brandTypeface(R.font.plus_jakarta_sans_medium)
            textSize = RecordingAccessibilityOverlay.NOTICE_TEXT_SP
            maxLines = RecordingAccessibilityOverlay.NOTICE_MAX_LINES
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = roundedBackground(BrandPalette.PILL_BACKGROUND, dp(12).toFloat())
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(pill, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(notice, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(6) })
        }
    }

    /**
     * The pill: elapsed time, level rail, cancel, accept, in that order from the far edge towards the
     * dock, so the accept control is always the one nearest the thumb that docked the bubble.
     *
     * Layout from `docs/mockups/android-v2/06-floating-recorder.png` and that folder's README, minus the
     * mark and the LISTENING word: the founder dropped both on 2026-09-13 after using build 114, so the
     * bar is smaller and less in the way. The lips are on the bubble; the pill does not need them twice.
     */
    private fun buildPill(): View {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(
                dp(RecordingAccessibilityOverlay.FULL_PILL_START_PADDING_DP),
                dp(RecordingAccessibilityOverlay.FULL_PILL_VERTICAL_PADDING_DP),
                dp(RecordingAccessibilityOverlay.FULL_PILL_END_PADDING_DP),
                dp(RecordingAccessibilityOverlay.FULL_PILL_VERTICAL_PADDING_DP),
            )
            // Ground and shadow come from the chosen look through applyLook. The violet outline and
            // violet glow of the first recorder are retired (founder 2026-09-14): none of the three
            // looks carries a border.
            contentDescription = null
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        timer.apply {
            gravity = Gravity.CENTER
            setTextColor(BrandPalette.TEXT)
            textSize = RecordingAccessibilityOverlay.TIMER_TEXT_SP
            // Plus Jakarta Sans, the brand typeface, which is already bundled and which every Compose
            // screen uses. `minWidth` holds the column steady as the digits change, so the rail beside
            // it does not shift every second.
            typeface = brandTypeface(R.font.plus_jakarta_sans_semibold)
            minWidth = dp(48)
            minHeight = dp(RecordingAccessibilityOverlay.TIMER_MIN_HEIGHT_DP)
            maxLines = 1
            // The clock reads left to right whichever way the pill is mirrored.
            textDirection = View.TEXT_DIRECTION_LTR
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }

        val controlTarget = dp(RecordingAccessibilityOverlay.CONTROL_TARGET_DP)
        container.addView(
            timer,
            LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = dp(10) },
        )
        // The rail takes the room the fixed parts leave, so the two pill widths share one layout.
        container.addView(
            meter,
            LinearLayout.LayoutParams(0, dp(RecordingAccessibilityOverlay.RAIL_HEIGHT_DP), 1f).apply {
                marginEnd = dp(RecordingAccessibilityOverlay.FULL_PILL_RAIL_END_MARGIN_DP)
            },
        )
        container.addView(cancelButton, LinearLayout.LayoutParams(controlTarget, controlTarget))
        container.addView(acceptButton, LinearLayout.LayoutParams(controlTarget, controlTarget))
        // The hold pill's thumb end: the pill is anchored to the bubble, so this slot plus the end
        // padding is exactly the bubble's footprint, under the finger that is holding it.
        // As tall as the compact rail, so the compact pill's 16 dp paddings still make exactly
        // PILL_HEIGHT_DP: a 40 dp child would grow the hold pill to 72 dp (Codex review, 2026-09-15).
        container.addView(recordMark, LinearLayout.LayoutParams(dp(RecordingAccessibilityOverlay.RECORD_MARK_DP), dp(RecordingAccessibilityOverlay.COMPACT_RAIL_HEIGHT_DP)))
        recordMark.visibility = View.GONE
        pill = container
        applyLook()
        return container
    }

    /** "Drop to hide", in its own untouchable window, shown only while a drag is in progress. */
    private fun buildHideTarget(): TextView = TextView(context).apply {
        text = "Drop to hide"
        setTextColor(BrandPalette.TEXT)
        typeface = brandTypeface(R.font.plus_jakarta_sans_medium)
        textSize = RecordingAccessibilityOverlay.HIDE_TARGET_TEXT_SP
        gravity = Gravity.CENTER
        setPadding(dp(18), dp(10), dp(18), dp(10))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(22).toFloat()
            setColor(BrandPalette.PILL_BACKGROUND)
            setStroke(dp(1).coerceAtLeast(1), BrandPalette.TEXT_MUTED)
        }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** A round control whose symbol is drawn, not typed: a text glyph sits where its font puts it, not at the centre. */
    private fun actionButton(
        glyph: ActionGlyph,
        accessibilityLabel: String,
        color: Int,
        action: () -> Unit,
    ) = ActionGlyphView(context, glyph).apply {
        contentDescription = accessibilityLabel
        isClickable = true
        isFocusable = true
        isFocusableInTouchMode = false
        val inset = dp(RecordingAccessibilityOverlay.CONTROL_INSET_DP)
        setPadding(inset, inset, inset, inset)
        background = controlBackground(color)
        setOnClickListener { action() }
    }

    private fun controlBackground(color: Int) = InsetDrawable(
        roundedBackground(color, dp(RecordingAccessibilityOverlay.CONTROL_RADIUS_DP).toFloat()),
        dp(RecordingAccessibilityOverlay.CONTROL_INSET_DP),
    )

    /**
     * The bundled brand font, or the platform default if it cannot be loaded.
     *
     * A missing font must never take the recorder down: it is the window the heart path draws in, and
     * a typeface is the most cosmetic thing on it.
     */
    private fun brandTypeface(fontRes: Int): Typeface =
        runCatching { ResourcesCompat.getFont(context, fontRes) }.getOrNull() ?: Typeface.DEFAULT

    private fun roundedBackground(color: Int, radius: Float) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radius
        setColor(color)
    }

    private lateinit var pill: LinearLayout

    fun dp(value: Int): Int = (value * density).toInt()
}
