package com.envi.wispr.paste

/**
 * The brand colours the floating recorder draws with.
 *
 * The recorder is not Compose and cannot reach `ui/theme/EnviousWisprTheme.kt`, so the values it needs
 * are named here rather than left as unexplained integers inside a view. This is a SECOND copy of a few
 * brand values and that is a real cost; it is accepted because the alternative is a hex literal buried
 * in a drawing routine, which is the same copy with nothing saying where it came from.
 *
 * Source of truth, and the file to change first:
 * `~/Developer/EnviousLabs/EnviousWispr/website/src/styles/global.css`, the `:root` block. Measured
 * against it 2026-09-06.
 */
internal object BrandPalette {

    /** `--rainbow-full`, the nine stops of the signature gradient, red through violet. */
    val RAINBOW = intArrayOf(
        0xFFFF2A40.toInt(), // red
        0xFFFF8C00.toInt(), // orange
        0xFFFFD700.toInt(), // gold
        0xFFADFF2F.toInt(), // green-yellow
        0xFF00FA9A.toInt(), // spring green
        0xFF00FFFF.toInt(), // cyan
        0xFF1E90FF.toInt(), // dodger blue
        0xFF4169E1.toInt(), // royal blue
        0xFF8A2BE2.toInt(), // violet
    )

    /** `--v2-violet`. The brand violet, used for the recorder's outline and its glow. */
    const val VIOLET = 0xFF8A2BE2.toInt()

    /**
     * The nine stops the recorder draws with while the earbuds are the chosen microphone: mint through
     * cyan and the blues to the same violet on the last bar, so the lips still read as the mark. Option
     * A of `docs/mockups/android-lips-bluetooth-v1/index.html`, founder's choice 2026-09-18 (#171).
     * Not a brand value: the website has no `--rainbow-earbuds`, and nothing outside the recorder
     * draws it.
     */
    val RAINBOW_EARBUDS = intArrayOf(
        0xFF3DFFB0.toInt(), // mint
        0xFF00F5D4.toInt(), // aqua
        0xFF00E5FF.toInt(), // cyan
        0xFF00B4FF.toInt(), // sky
        0xFF1E90FF.toInt(), // dodger blue
        0xFF2E6BFF.toInt(), // azure
        0xFF4169E1.toInt(), // royal blue
        0xFF5B4BEA.toInt(), // indigo
        0xFF8A2BE2.toInt(), // violet
    )

    /** `--accent`. The Envious purple, used for the one filled action. */
    const val ACCENT = 0xFF7C3AED.toInt()

    /** The recorder's own ground. Near-black and violet-shifted, matching the dark theme's surface. */
    const val PILL_BACKGROUND = 0xFF131019.toInt()

    /** The cancel control's ground: present, and quieter than the accept control. */
    const val NEUTRAL_CONTROL = 0xFF2A2733.toInt()

    /** Primary text on the pill. */
    const val TEXT = 0xFFECE9F4.toInt()

    /** Secondary text on the pill, for the state label. */
    const val TEXT_MUTED = 0xFF9A93AD.toInt()

    /** A resting meter bar, dim enough to read as "nothing heard" without reading as broken. */
    const val METER_RESTING = 0xFF3A3547.toInt()

    /** The bubble's and the pills' grounds per look: `BubbleLook.surfaceFill`. */

    // The "Added to dictionary" pill, dark values of the Mac's pill tokens (EnviousWispr
    // `DesignTokens.generated.swift`, "Overlay pills", and `PillPalette.dark`), measured 2026-12-07.

    /** `pillAccent` dark (#c4a8ff): the icon and the Undo word. */
    const val LEARNED_ACCENT = 0xFFC4A8FF.toInt()

    /** `pillAccentWash` dark (rgb 139 92 237 at 30%): behind the icon disc and the Undo button. */
    const val LEARNED_ACCENT_WASH = 0x4D8B5CED

    /** `pillSecondaryText` dark (white at 62%): the small line under the word and the ×. */
    const val LEARNED_SECONDARY_TEXT = 0x9EFFFFFF.toInt()

    /** `PillPalette.dark.rim` (white at 14%): the card's 1-point edge. */
    const val LEARNED_RIM = 0x24FFFFFF

    /** `Couldn't undo`, drawn in the error colour. */
    const val LEARNED_ERROR = 0xFFFF6B6B.toInt()

    /** `PillSpectrum.dark`: the countdown line, white head first, as the Mac draws it on a dark pill. */
    val LEARNED_SPECTRUM = intArrayOf(
        0xFFFFFFFF.toInt(),
        0xFFFFD700.toInt(),
        0xFFFF8C00.toInt(),
        0xFFFF2A40.toInt(),
        0xFFE91EB4.toInt(),
        0xFF8A2BE2.toInt(),
        0xFF4169E1.toInt(),
        0xFF1E90FF.toInt(),
        0xFF00C7D9.toInt(),
        0xFF00B873.toInt(),
        0xFF6BBF1F.toInt(),
    )
}
