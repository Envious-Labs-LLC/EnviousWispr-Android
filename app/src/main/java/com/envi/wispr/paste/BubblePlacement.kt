package com.envi.wispr.paste

import kotlin.math.roundToInt

/** Which screen edge the bubble is docked to. */
internal enum class BubbleSide { LEFT, RIGHT }

/**
 * Where the user put the bubble: a side, and how far down the usable range, 0 at the top and 1 at the
 * bottom. A fraction rather than a pixel so the same preference survives rotation, a keyboard, and a
 * different screen. Owner of the rules that turn this into a rectangle: [BubblePlacement].
 */
internal data class BubblePosition(val side: BubbleSide, val fraction: Float) {
    companion object {
        /** Right edge, at the bottom of the range: just above the keyboard, clear of the composer. */
        val DEFAULT = BubblePosition(BubbleSide.RIGHT, 1f)

        /**
         * Parse a stored position, or null when it cannot be trusted. Null is the caller's cue to use
         * [DEFAULT]; a malformed or out-of-range value must never place the bubble off screen.
         */
        fun parse(side: String?, fraction: Float?): BubblePosition? {
            val parsedSide = when (side) {
                BubbleSide.LEFT.name -> BubbleSide.LEFT
                BubbleSide.RIGHT.name -> BubbleSide.RIGHT
                else -> return null
            }
            if (fraction == null || !fraction.isFinite() || fraction < 0f || fraction > 1f) return null
            return BubblePosition(parsedSide, fraction)
        }
    }
}

/** An axis-aligned box in window pixels. Our own type so the pure rules need no Android class. */
internal data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val centerX: Int get() = left + width / 2
    val centerY: Int get() = top + height / 2

    fun intersect(other: Box): Box? = Box(
        maxOf(left, other.left), maxOf(top, other.top), minOf(right, other.right), minOf(bottom, other.bottom),
    ).takeIf { it.width > 0 && it.height > 0 }

}

/**
 * What the bubble may occupy: the screen with the status bar, navigation bar, cutout and any
 * multi-window insets already removed, plus the top of a docked keyboard when one is showing.
 *
 * [keyboardTop] is absolute, in the same coordinates as [usable], or null when no keyboard is docked at
 * the bottom edge. A floating or split keyboard is reported as null by the caller: its rectangle does
 * not touch the bottom edge, so clamping above it would push the bubble into the middle of the screen.
 */
internal data class BubbleBounds(
    val usable: Box,
    val keyboardTop: Int?,
    val obstacles: List<Box> = emptyList(),
    val editor: Box? = null,
    val windowed: Boolean = false,
)

/** One event-driven accessibility snapshot. Rectangles are in physical screen coordinates. */
internal data class BubbleWindows(
    val apps: Map<Int, Box> = emptyMap(),
    val keyboard: Box? = null,
    val dividers: List<Box> = emptyList(),
) {
    fun bounds(screen: Box, bottom: Int, id: Int?, editor: Box?): BubbleBounds? {
        val area = if (id == null) screen else apps[id]?.intersect(screen) ?: return null
        val ime = keyboard?.intersect(area)
        val docked = ime != null && keyboard != null && keyboard.bottom >= bottom - 1 &&
            ime.left == area.left && ime.right == area.right
        val split = area != screen
        val avoid = dividers.mapNotNull { it.intersect(area) } + listOfNotNull(ime?.takeUnless { docked })
        // In split screen the field often ends just before the Send button. Reserve the
        // entire composer row when possible, even if the bubble misses the text by a pixel.
        val row = editor?.takeIf { split }?.intersect(area)?.copy(left = area.left, right = area.right)
        return BubbleBounds(area, if (docked) ime?.top else null, avoid, row, split)
    }
}

/**
 * The placement rules, pure and testable.
 *
 * A keyboard shifts the bubble upward WITHOUT changing the stored fraction: the fraction is measured
 * against the range that exists when the keyboard is closed, and the keyboard only clamps the result.
 * Otherwise every keyboard would silently rewrite where the user put the bubble.
 */
internal object BubblePlacement {

    /** Font scale above which the pill widens so enlarged clock and notice text never crowd the rail. */
    const val PILL_FONT_SCALE_THRESHOLD = 1.2f

    private fun maxPillWidth(bounds: BubbleBounds, marginPx: Int): Int =
        (bounds.usable.width - 2 * marginPx).coerceAtLeast(1)

    /**
     * The pill window's width in pixels: [baseWidthPx] up to [PILL_FONT_SCALE_THRESHOLD], growing
     * proportionally above it when [scaleWithFont] is true, and always clamped to the usable screen
     * minus margins.
     */
    fun pillWidth(
        baseWidthPx: Int,
        bounds: BubbleBounds,
        marginPx: Int,
        fontScale: Float,
        scaleWithFont: Boolean,
    ): Int {
        val maxWidth = maxPillWidth(bounds, marginPx)
        val safeBase = baseWidthPx.coerceAtLeast(1)
        val desired = if (scaleWithFont && fontScale.isFinite() && fontScale > PILL_FONT_SCALE_THRESHOLD) {
            (safeBase * (fontScale / PILL_FONT_SCALE_THRESHOLD)).roundToInt()
        } else {
            safeBase
        }
        return desired.coerceIn(1, maxWidth)
    }

    /**
     * The bubble's rectangle, or null when the usable range is shorter than the bubble, in which case
     * the bubble is not shown for this layout rather than drawn somewhere it cannot be reached.
     */
    fun bubbleBox(position: BubblePosition, bounds: BubbleBounds, sizePx: Int, marginPx: Int): Box? {
        val usable = bounds.usable
        val minTop = usable.top + marginPx
        val fullRangeBottom = usable.bottom - marginPx - sizePx
        if (fullRangeBottom < minTop || usable.width < sizePx + 2 * marginPx) return null
        val preferredTop = minTop + ((fullRangeBottom - minTop) * position.fraction.coerceIn(0f, 1f)).roundToInt()
        val keyboardLimit = bounds.keyboardTop?.let { it - marginPx - sizePx } ?: fullRangeBottom
        if (keyboardLimit < minTop) return null
        val top = preferredTop.coerceIn(minTop, keyboardLimit)
        val left = when (position.side) {
            BubbleSide.LEFT -> usable.left + marginPx
            BubbleSide.RIGHT -> usable.right - marginPx - sizePx
        }
        return avoidObstacles(Box(left, top, left + sizePx, top + sizePx), bounds, marginPx)
    }

    /** Try the preferred edge first. The field is a soft exclusion (it can fill the whole app). */
    fun avoidObstacles(box: Box, bounds: BubbleBounds, margin: Int): Box? {
        val area = bounds.usable
        val low = area.top + margin
        val high = (bounds.keyboardTop ?: area.bottom) - margin - box.height
        if (high < low || box.width > area.width - 2 * margin) return null
        val mirrored = area.left + area.right - box.right
        fun fit(exclusions: List<Box>): Box? {
            for (x in listOf(box.left, mirrored)) {
                val candidates = listOf(box.top, low, high) +
                    exclusions.flatMap { listOf(it.top - box.height - margin, it.bottom + margin) }
                val best = candidates.filter { it in low..high }.map { Box(x, it, x + box.width, it + box.height) }
                    .filter { candidate -> exclusions.none { it.intersect(candidate) != null } }
                    .minByOrNull { kotlin.math.abs(it.top - box.top) }
                if (best != null) return best
            }
            return null
        }
        return bounds.editor?.let { fit(bounds.obstacles + it) } ?: fit(bounds.obstacles)
    }

    /**
     * The recorder pill's rectangle: anchored to the docked side at the bubble's centre line, growing
     * inward, and pulled back inside the usable rectangle when the bubble sits near the top or bottom.
     */
    fun pillBox(position: BubblePosition, bubble: Box, bounds: BubbleBounds, widthPx: Int, heightPx: Int, marginPx: Int): Box {
        val usable = bounds.usable
        val width = widthPx.coerceAtMost(maxPillWidth(bounds, marginPx))
        val minLeft = usable.left + marginPx
        val maxLeft = (usable.right - marginPx - width).coerceAtLeast(minLeft)
        val preferredLeft = when (position.side) {
            BubbleSide.LEFT -> bubble.left
            BubbleSide.RIGHT -> bubble.right - width
        }
        val left = preferredLeft.coerceIn(minLeft, maxLeft)
        val minTop = usable.top + marginPx
        // [heightPx] is the WHOLE measured column, notice line included, and the floor is the keyboard
        // when one is docked: a warning line that grew the column must never hang over the keys.
        val floor = bounds.keyboardTop ?: usable.bottom
        val maxTop = (floor - marginPx - heightPx).coerceAtLeast(minTop)
        val top = (bubble.centerY - heightPx / 2).coerceIn(minTop, maxTop)
        return Box(left, top, left + width, top + heightPx)
    }

    /**
     * Where a drag that ended with the bubble's top-left at ([dragLeft], [dragTop]) docks: the nearer
     * side, and the fraction of the keyboard-free range the bubble's top landed on.
     */
    fun snap(dragLeft: Int, dragTop: Int, bounds: BubbleBounds, sizePx: Int, marginPx: Int): BubblePosition {
        val usable = bounds.usable
        val centreX = dragLeft + sizePx / 2
        val side = if (centreX < usable.centerX) BubbleSide.LEFT else BubbleSide.RIGHT
        val minTop = usable.top + marginPx
        val fullRangeBottom = usable.bottom - marginPx - sizePx
        val range = fullRangeBottom - minTop
        val fraction = if (range <= 0) 1f else ((dragTop - minTop).toFloat() / range).coerceIn(0f, 1f)
        return BubblePosition(side, fraction)
    }

    /**
     * Where the "Drop to hide" target is drawn while a drag is in progress: centred horizontally in a
     * strip of [stripPx] above the keyboard, or above the bottom edge when no keyboard is docked. Its
     * size is the painted label's, [widthPx] by [heightPx].
     */
    fun hideTargetBox(bounds: BubbleBounds, widthPx: Int, heightPx: Int, stripPx: Int): Box {
        val floor = bounds.keyboardTop ?: bounds.usable.bottom
        val left = bounds.usable.centerX - widthPx / 2
        val top = floor - stripPx + (stripPx - heightPx) / 2
        return Box(left, top, left + widthPx, top + heightPx)
    }

    /**
     * Whether a drag is over the visible hide target: the bubble's centre inside [target] grown by
     * [slackPx] on every side. Hit-testing the drawn rectangle, and only it, is what keeps an ordinary
     * sideways drag along the bottom from hiding the bubble: the default dock is 40 dp above the
     * keyboard, inside any full-width strip, and a drag from there to the other edge must dock, not hide.
     */
    fun overHideTarget(dragLeft: Int, dragTop: Int, sizePx: Int, target: Box, slackPx: Int): Boolean {
        val centreX = dragLeft + sizePx / 2
        val centreY = dragTop + sizePx / 2
        return centreX >= target.left - slackPx && centreX <= target.right + slackPx &&
            centreY >= target.top - slackPx && centreY <= target.bottom + slackPx
    }
}
