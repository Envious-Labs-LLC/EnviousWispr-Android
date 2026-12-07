package com.envi.wispr.paste

/**
 * What the "Added to dictionary" pill shows at each moment, as values a test can read. The Mac's
 * `CorrectionLearnedPillCopy` is the model (founder 2026-12-07: "match the Mac"): the word large over a
 * small "Added to dictionary", a tinted Undo and a quiet ×, a countdown line while Undo can still be
 * pressed, and a result only after the Undo write has finished.
 */
internal enum class LearnedPillPhase(
    /** Undo and × are drawn and can be pressed. */
    val controlsLive: Boolean,
    /** Undo and × keep their room but are invisible and cannot be pressed, so the card does not jump. */
    val controlsReserved: Boolean,
    /** The small "Added to dictionary" line under the word. */
    val showsSubtitle: Boolean,
    /** The countdown line along the bottom edge. */
    val showsCountdown: Boolean,
) {
    /** The unanswered offer: Undo and × press, the line counts down. */
    OFFER(controlsLive = true, controlsReserved = false, showsSubtitle = true, showsCountdown = true),

    /** Undo pressed, the write not finished: the same card with its controls out of play. */
    PENDING(controlsLive = false, controlsReserved = true, showsSubtitle = true, showsCountdown = false),

    /** The write removed the learned correction: `Undone`, no controls. */
    UNDONE(controlsLive = false, controlsReserved = false, showsSubtitle = false, showsCountdown = false),

    /** The write failed: `Couldn't undo` in the error colour, no controls. */
    COULD_NOT_UNDO(controlsLive = false, controlsReserved = false, showsSubtitle = false, showsCountdown = false),
    ;

    companion object {
        /** The phase a finished Undo write leads to. */
        fun afterUndo(removed: Boolean): LearnedPillPhase = if (removed) UNDONE else COULD_NOT_UNDO
    }
}

internal object LearnedPillTiming {
    /** The Undo window before Android's accessibility adjustment (the Mac's `learnedDwellSeconds`). */
    const val OFFER_MS = 12_000

    /** `Undone` shows this long (the Mac's `undoneDwellSeconds`). */
    const val UNDONE_MS = 1_500L

    /** `Couldn't undo` shows this long (the Mac's `errorDwellSeconds`). */
    const val COULD_NOT_UNDO_MS = 3_000L

    /** A Pending card whose write never answers still leaves; a real write answers well inside this. */
    const val PENDING_CAP_MS = 10_000L

    /** The least of the line drawn, so a just-shown pill never looks like a broken rim (the Mac's `minimumSpark`). */
    const val MINIMUM_SPARK = 0.015f

    /** How much of the countdown line is drawn after [elapsedMs] of [totalMs]: a spark at first, never more than all. */
    fun railFraction(elapsedMs: Long, totalMs: Long): Float {
        if (totalMs <= 0) return 1f
        val share = elapsedMs.toFloat() / totalMs.toFloat()
        if (share.isNaN()) return MINIMUM_SPARK
        return share.coerceIn(MINIMUM_SPARK, 1f)
    }
}

internal object LearnedPillLayout {
    /** The least gap kept between the pill and each side of the screen. */
    const val SCREEN_MARGIN_DP = 16f

    /** The width a text line may take: what is [available], at most [cap], never under [floor]. */
    fun room(available: Int, cap: Int, floor: Int): Int = available.coerceAtMost(cap).coerceAtLeast(floor)

    /** Undo and × go under the words when the room [beside] them is narrower than the [widestWord] of the label. */
    fun stacks(beside: Int, widestWord: Int): Boolean = beside < widestWord
}
