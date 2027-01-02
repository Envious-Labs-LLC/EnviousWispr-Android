package com.envi.wispr.paste

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/**
 * The EnviousWispr mark: the rainbow lips, two rows of nine bars.
 *
 * It is what makes the bubble and the recorder say whose software this is. The geometry is the
 * approved brand geometry ([BrandLips]), the same 256-unit drawing as the launcher icon
 * (`res/drawable/ic_launcher_monochrome.xml`), the onboarding lips (`ui/OnboardingLips.kt`), the
 * approved bubble mock (`docs/mockups/android-lips-bubble-v1/index.html`) and the macOS
 * `RainbowLipsIcon`. The founder's first look at the Play build (2026-09-12) caught a seven-bar
 * waveform here instead of the lips: "why did you not use our token lips".
 *
 * STATIC while the voice is being captured, and that is the difference between it and the level rail
 * beside it. Two things moving with the voice read as two meters, and the user then cannot tell which
 * one is the signal. It also costs nothing while the bubble idles over the keyboard
 * (`architecture-rules.md` RULE: no-idle-cost).
 *
 * The one motion it has is [setBusy]: while the owner is starting or working on the words, the rainbow
 * rolls along the bars, the lips' own version of Wispr Flow's spinning icon (founder 2026-09-13). The
 * geometry never moves, so it still reads as the mark, and the roll runs only between the finger lifting
 * and the words landing.
 *
 * Decorative to a screen reader: the bubble's and the recorder's own labels already say what they are.
 */
internal class BrandMarkView(context: Context) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bar = RectF()

    /** How far the rainbow has rolled along the bars, in bars; 0 is the brand drawing. */
    private var colourShift = 0

    /**
     * The nine colours on the bars: `BrandPalette.RAINBOW` unless the earbuds are the chosen
     * microphone, then `BrandPalette.RAINBOW_EARBUDS` (#171). Nine entries, one per bar; the roll
     * indexes into whichever array is set.
     */
    var palette: IntArray = BrandPalette.RAINBOW
        set(value) {
            require(value.size == BrandLips.BAR_COUNT) { "a lips palette has ${BrandLips.BAR_COUNT} colours, got ${value.size}" }
            if (field === value) return
            field = value
            invalidate()
        }

    /**
     * A dark edge drawn behind every bar, in pixels; 0 draws none. The look's way of keeping the
     * bright bars readable on a white page without a ground under them.
     */
    var inkEdgePx: Float = 0f
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }
    private val inkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = INK }
    private var roll: ValueAnimator? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /**
     * Roll the rainbow while [busy], and rest on the brand colours otherwise. Idempotent. Returns
     * whether the lips are now moving: false when the system has animations off, so the caller can
     * show its still working state instead.
     */
    fun setBusy(busy: Boolean): Boolean {
        if (!busy) {
            roll?.cancel()
            roll = null
            if (colourShift != 0) {
                colourShift = 0
                invalidate()
            }
            return false
        }
        if (roll != null) return true
        if (!ValueAnimator.areAnimatorsEnabled()) return false
        roll = ValueAnimator.ofInt(0, BrandLips.BAR_COUNT).apply {
            duration = ROLL_MS
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            addUpdateListener { animator ->
                val shift = (animator.animatedValue as Int) % BrandLips.BAR_COUNT
                if (shift != colourShift) {
                    colourShift = shift
                    invalidate()
                }
            }
            start()
        }
        return true
    }

    override fun onDetachedFromWindow() {
        setBusy(false)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val usableWidth = (width - paddingLeft - paddingRight).toFloat()
        val usableHeight = (height - paddingTop - paddingBottom).toFloat()
        if (usableWidth <= 0f || usableHeight <= 0f) return

        // The 256-unit drawing, scaled to fit and centred, so the lips keep their proportions in a
        // 34 dp bubble slot and a 26 dp pill slot alike.
        val unit = minOf(usableWidth, usableHeight) / BrandLips.DRAWING_SIZE
        val originX = paddingLeft + (usableWidth - BrandLips.DRAWING_SIZE * unit) / 2f
        val originY = paddingTop + (usableHeight - BrandLips.DRAWING_SIZE * unit) / 2f
        val radius = BrandLips.BAR_RADIUS * unit

        val edge = inkEdgePx
        // Every edge first, then every bar, so no bar's colour is dimmed by its neighbour's edge.
        if (edge > 0f) {
            for (index in 0 until BrandLips.BAR_COUNT) {
                val left = originX + (BrandLips.BAR_LEFT + index * BrandLips.BAR_STEP) * unit
                bar.set(left - edge, originY + BrandLips.UPPER_TOP[index] * unit - edge, left + BrandLips.BAR_WIDTH * unit + edge, originY + (BrandLips.UPPER_TOP[index] + BrandLips.UPPER_HEIGHT[index]) * unit + edge)
                canvas.drawRoundRect(bar, radius + edge, radius + edge, inkPaint)
                bar.set(left - edge, originY + BrandLips.LOWER_TOP[index] * unit - edge, left + BrandLips.BAR_WIDTH * unit + edge, originY + (BrandLips.LOWER_TOP[index] + BrandLips.LOWER_HEIGHT[index]) * unit + edge)
                canvas.drawRoundRect(bar, radius + edge, radius + edge, inkPaint)
            }
        }
        for (index in 0 until BrandLips.BAR_COUNT) {
            val left = originX + (BrandLips.BAR_LEFT + index * BrandLips.BAR_STEP) * unit
            paint.color = palette[(index + colourShift) % BrandLips.BAR_COUNT]
            bar.set(left, originY + BrandLips.UPPER_TOP[index] * unit, left + BrandLips.BAR_WIDTH * unit, originY + (BrandLips.UPPER_TOP[index] + BrandLips.UPPER_HEIGHT[index]) * unit)
            canvas.drawRoundRect(bar, radius, radius, paint)
            paint.color = palette[(BrandLips.LOWER_COLOUR[index] + colourShift) % BrandLips.BAR_COUNT]
            bar.set(left, originY + BrandLips.LOWER_TOP[index] * unit, left + BrandLips.BAR_WIDTH * unit, originY + (BrandLips.LOWER_TOP[index] + BrandLips.LOWER_HEIGHT[index]) * unit)
            canvas.drawRoundRect(bar, radius, radius, paint)
        }
    }

    companion object {
        /** One full roll of the rainbow across the nine bars. */
        const val ROLL_MS = 1080L

        /** The ink edge's colour: the recorder ground at 85 percent. */
        const val INK = 0xD9131019.toInt()
    }
}
