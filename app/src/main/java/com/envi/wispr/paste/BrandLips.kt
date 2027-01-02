package com.envi.wispr.paste

/**
 * The shape of the EnviousWispr mark, the thick rainbow lips: two rows of nine filled, rounded bars in
 * a 256 by 256 drawing. The one table in the app; `BrandMarkView`, `OnboardingLips` and `drawLips`
 * read it.
 *
 * The master is `assets/brand/lips/lips.json` in the EnviousWispr (macOS) repository, in a 64 box. These
 * are its numbers times four, moved by (6, 13) so the lips are centred on (127, 132.195). `RecorderBrandTest`
 * pins them. The bars are drawn flat and at full colour strength.
 *
 * The lips are 12 units apart in every column. A surface that moves the bars must grow them AWAY from
 * that gap: upper bars keep their bottom edge, lower bars keep their top edge.
 */
internal object BrandLips {
    /** The drawing is authored on a 256 by 256 grid. */
    const val DRAWING_SIZE = 256f
    const val BAR_COUNT = 9
    const val BAR_WIDTH = 18f
    const val BAR_RADIUS = 6f
    const val BAR_LEFT = 22f
    const val BAR_STEP = 24f

    /** Upper lip: top edge and height per bar, in drawing units. */
    val UPPER_TOP = floatArrayOf(102f, 83.55f, 61.16f, 80.84f, 99.23f, 80.84f, 61.16f, 83.55f, 102f)
    val UPPER_HEIGHT = floatArrayOf(20f, 32f, 48f, 36f, 24f, 36f, 48f, 32f, 20f)

    /** Lower lip: top edge and height per bar. Coloured in the reverse order, violet on the last bar of both. */
    val LOWER_TOP = floatArrayOf(134f, 127.55f, 121.16f, 128.84f, 135.23f, 128.84f, 121.16f, 127.55f, 134f)
    val LOWER_HEIGHT = floatArrayOf(20f, 36f, 48f, 60f, 68f, 60f, 48f, 36f, 20f)
    val LOWER_COLOUR = intArrayOf(7, 6, 5, 4, 3, 2, 1, 0, 8)
}
