package com.envi.wispr.paste

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.hypot

/**
 * Product Outcome for the elapsed labels, Drift Guard for the rest, and the sections say which.
 *
 * The one that is not cosmetic is `theAcceptButtonStopsAndTheCancelButtonCancels`. The recorder's two
 * controls now look like a quiet X and a bright tick rather than a red circle and a green square, and a
 * swap would put "throw this dictation away" behind the button that reads as "keep it".
 */
class RecorderBrandTest {

    /** The floating recorder since #360: the window, its views and its gesture rules, read as one text. */
    private val overlay = listOf("RecordingAccessibilityOverlay", "BubbleViews", "BubbleGestureController")
        .joinToString("\n") { File("src/main/java/com/envi/wispr/paste/$it.kt").readText() }
    private val palette = File("src/main/java/com/envi/wispr/paste/BrandPalette.kt").readText()
    private val meter = File("src/main/java/com/envi/wispr/paste/RecordingLevelMeterView.kt").readText()
    private val mark = File("src/main/java/com/envi/wispr/paste/BrandMarkView.kt").readText()

    // ---- Product Outcome: what the user reads on the pill ----

    @Test
    fun theElapsedTimeReadsAsAClockAndNotAsASecondCount() {
        assertEquals("0:00", ElapsedLabels.clock(0))
        assertEquals("0:09", ElapsedLabels.clock(9))
        assertEquals("0:12", ElapsedLabels.clock(12))
        assertEquals("1:00", ElapsedLabels.clock(60))
        assertEquals("1:05", ElapsedLabels.clock(65))
        assertEquals("4:07", ElapsedLabels.clock(247))
        assertEquals("10:00", ElapsedLabels.clock(600))
    }

    @Test
    fun theClockNeverShowsANegativeOrARaggedWidth() {
        assertEquals("0:00", ElapsedLabels.clock(-1))
        assertEquals("0:00", ElapsedLabels.clock(Int.MIN_VALUE))
        // Every value inside the cap is four or five characters, so the pill does not resize mid-take.
        (0..600).forEach { seconds ->
            val text = ElapsedLabels.clock(seconds)
            assertTrue("at $seconds the clock read $text", text.length in 4..5)
        }
    }

    @Test
    fun aScreenReaderHearsWordsRatherThanAColon() {
        // "0:12" is announced as "zero colon twelve", which is not what it says.
        assertEquals("12 seconds elapsed", ElapsedLabels.spoken(12))
        assertEquals("1 second elapsed", ElapsedLabels.spoken(1))
        assertEquals("1 minute 5 seconds elapsed", ElapsedLabels.spoken(65))
        assertEquals("1 minute 1 second elapsed", ElapsedLabels.spoken(61))
        assertEquals("4 minutes 7 seconds elapsed", ElapsedLabels.spoken(247))
        assertEquals("0 seconds elapsed", ElapsedLabels.spoken(0))
    }

    // ---- Drift Guard: the brand device and the two controls ----

    @Test
    fun theRainbowIsTheNineBrandStopsInOrder() {
        // Source of truth: the website's :root block, --rainbow-full. A stop edited here and not there
        // makes the product's signature quietly wrong on the one surface that carries it most.
        listOf(
            "0xFFFF2A40", "0xFFFF8C00", "0xFFFFD700", "0xFFADFF2F", "0xFF00FA9A",
            "0xFF00FFFF", "0xFF1E90FF", "0xFF4169E1", "0xFF8A2BE2",
        ).forEachIndexed { index, stop ->
            assertTrue("stop $index ($stop) is missing from the rainbow", palette.contains(stop))
        }
        val order = Regex("0xFF[0-9A-F]{6}")
            .findAll(palette.substringAfter("val RAINBOW").substringBefore("/** `--v2-violet`"))
            .map { it.value }.toList()
        assertEquals(
            listOf(
                "0xFFFF2A40", "0xFFFF8C00", "0xFFFFD700", "0xFFADFF2F", "0xFF00FA9A",
                "0xFF00FFFF", "0xFF1E90FF", "0xFF4169E1", "0xFF8A2BE2",
            ),
            order,
        )
    }

    // ---- #171: the earbud rainbow ----

    @Test
    fun theEarbudRainbowIsNineStopsEndingInTheBrandViolet() {
        // Product outcome: one bar short and the ninth bar throws; a different last stop and the lips
        // stop reading as the mark. Real values, not source text.
        assertEquals(BrandLips.BAR_COUNT, BrandPalette.RAINBOW_EARBUDS.size)
        assertEquals(BrandPalette.VIOLET, BrandPalette.RAINBOW_EARBUDS.last())
        assertEquals("every stop distinct", 9, BrandPalette.RAINBOW_EARBUDS.toSet().size)
        assertFalse("a different array from the brand one", BrandPalette.RAINBOW.contentEquals(BrandPalette.RAINBOW_EARBUDS))
        // Option A of the mock: the stops the founder chose, in order.
        assertEquals(
            listOf(0xFF3DFFB0, 0xFF00F5D4, 0xFF00E5FF, 0xFF00B4FF, 0xFF1E90FF, 0xFF2E6BFF, 0xFF4169E1, 0xFF5B4BEA, 0xFF8A2BE2).map { it.toInt() },
            BrandPalette.RAINBOW_EARBUDS.toList(),
        )
    }

    @Test
    fun theLipsAndTheRailDrawWhicheverPaletteTheyAreGiven() {
        // Drift guard. The lips read `palette`, never the brand constant, on both lips and under the
        // roll; the rail rebuilds its gradient from `palette` the moment it changes, not at the next
        // layout, which a rail of unchanged size never gets.
        val draw = mark.substringAfter("override fun onDraw")
        assertEquals("both lips read the palette", 2, Regex("paint\\.color = palette\\[").findAll(draw).count())
        assertFalse("no lip reads the brand constant directly", draw.contains("BrandPalette.RAINBOW"))
        val setter = meter.substringAfter("var palette: IntArray").substringBefore("\n\n")
        assertTrue("the rail setter rebuilds the shader itself", setter.contains("rebuildShader()"))
        assertTrue("layout shares the same builder", meter.substringAfter("override fun onLayout").substringBefore("}").contains("rebuildShader()"))
        val builder = meter.substringAfter("private fun rebuildShader()").substringBefore("\n    }")
        assertTrue("the gradient is built from the palette", builder.contains("LinearGradient(start, 0f, end, 0f, palette,"))
        assertFalse("the rail never builds from the brand constant", builder.contains("BrandPalette.RAINBOW"))
        // The overlay sets both from one call, and only two palettes exist.
        val set = overlay.substringAfter("fun setEarbuds(earbuds: Boolean) {").substringBefore("\n    }")
        assertTrue(set.contains("bubbleMark.palette = palette") && set.contains("meter.palette = palette"))
        assertTrue(set.contains("if (earbuds) BrandPalette.RAINBOW_EARBUDS else BrandPalette.RAINBOW"))
    }

    @Test
    fun theAcceptButtonStopsAndTheCancelButtonCancels() {
        // Since #360 the views take the two actions as callbacks and the overlay supplies them.
        assertTrue(overlay.contains("actionButton(ActionGlyph.CROSS, \"Cancel\", BrandPalette.NEUTRAL_CONTROL) { onCancel() }"))
        assertTrue(overlay.contains("actionButton(ActionGlyph.CHECK, \"Stop and use these words\", BrandPalette.ACCENT) { onAccept() }"))
        assertTrue(
            "the X must cancel the dictation",
            overlay.contains("onCancel = { DictationSessionService.sendCommand(service, DictationSessionService.ACTION_CANCEL) },"),
        )
        assertTrue(
            "the check must stop and keep the words",
            overlay.contains("onAccept = { DictationSessionService.sendCommand(service, DictationSessionService.ACTION_STOP) },"),
        )
        assertTrue(
            "the tick is the one filled control, so it must carry the accent",
            overlay.contains("actionButton(ActionGlyph.CHECK, \"Stop and use these words\", BrandPalette.ACCENT)"),
        )
        assertTrue(
            "the X must be the quiet one",
            overlay.contains("actionButton(ActionGlyph.CROSS, \"Cancel\", BrandPalette.NEUTRAL_CONTROL)"),
        )
        // Drawn, never typed: a text glyph sits where its font's line box puts it, and the founder saw
        // the "×" low in its circle on the phone (2026-09-12).
        assertTrue("the controls must draw their symbols", overlay.contains(") = ActionGlyphView(context, glyph).apply {"))
        assertTrue("no text glyph may remain", !overlay.contains("\"×\"") && !overlay.contains("\"✓\""))
    }

    @Test
    fun theMarkIsTheBrandLipsOnTheSharedGeometry() {
        // The thick lips: assets/brand/lips/lips.json in the macOS repository times four, moved by
        // (6, 13). Typed out here, not read from the code under test. The founder's first look at the
        // Play build caught a different mark here (2026-09-12).
        assertEquals(9, BrandLips.BAR_COUNT)
        assertEquals(18f, BrandLips.BAR_WIDTH)
        assertEquals(22f, BrandLips.BAR_LEFT)
        assertEquals(24f, BrandLips.BAR_STEP)
        assertEquals(6f, BrandLips.BAR_RADIUS)
        val upperTop = listOf(102f, 83.55f, 61.16f, 80.84f, 99.23f, 80.84f, 61.16f, 83.55f, 102f)
        val upperHeight = listOf(20f, 32f, 48f, 36f, 24f, 36f, 48f, 32f, 20f)
        val lowerTop = listOf(134f, 127.55f, 121.16f, 128.84f, 135.23f, 128.84f, 121.16f, 127.55f, 134f)
        val lowerHeight = listOf(20f, 36f, 48f, 60f, 68f, 60f, 48f, 36f, 20f)
        assertEquals(upperTop, BrandLips.UPPER_TOP.toList())
        assertEquals(upperHeight, BrandLips.UPPER_HEIGHT.toList())
        assertEquals(lowerTop, BrandLips.LOWER_TOP.toList())
        assertEquals(lowerHeight, BrandLips.LOWER_HEIGHT.toList())
        // The lower lip runs the rainbow backwards and both lips end in violet.
        assertEquals(listOf(7, 6, 5, 4, 3, 2, 1, 0, 8), BrandLips.LOWER_COLOUR.toList())
    }

    @Test
    fun theOneColourIconIsTheSameEighteenFilledBars() {
        // res/drawable/ic_launcher_monochrome.xml: each bar is a filled rounded rectangle written as
        // M left+6,top H right-6 A 6,6 ... V bottom-6 ... H left+6 ... V top+6 ... Z.
        val icon = File("src/main/res/drawable/ic_launcher_monochrome.xml").readText()
        assertFalse("the bars are filled, not stroked", icon.contains("android:stroke"))
        val number = "([\\d.]+)"
        val shape = Regex(
            "M$number,${number}H${number}A6,6 0 0 1 $number,${number}V${number}A6,6 0 0 1 $number,$number" +
                "H${number}A6,6 0 0 1 $number,${number}V${number}A6,6 0 0 1 $number,${number}Z",
        )
        val bars = shape.findAll(icon).map { m ->
            val v = m.groupValues.drop(1).map { it.toFloat() }
            // left, top, right, bottom
            listOf(v[9], v[1], v[3], v[7])
        }.toList()
        assertEquals(18, bars.size)
        assertEquals("nothing else is drawn", 18, Regex("M\\d").findAll(icon).count())
        val tops = listOf(102f, 83.55f, 61.16f, 80.84f, 99.23f, 80.84f, 61.16f, 83.55f, 102f) +
            listOf(134f, 127.55f, 121.16f, 128.84f, 135.23f, 128.84f, 121.16f, 127.55f, 134f)
        val heights = listOf(20f, 32f, 48f, 36f, 24f, 36f, 48f, 32f, 20f) +
            listOf(20f, 36f, 48f, 60f, 68f, 60f, 48f, 36f, 20f)
        bars.forEachIndexed { i, (left, top, right, bottom) ->
            assertEquals("bar $i left", 22f + (i % 9) * 24f, left, 0.01f)
            assertEquals("bar $i width", 18f, right - left, 0.01f)
            assertEquals("bar $i top", tops[i], top, 0.01f)
            assertEquals("bar $i height", heights[i], bottom - top, 0.01f)
        }
        // A round launcher shape keeps only the middle circle, 66 of the 108 dp. Every bar, with its rounded
        // corners and after the group's scale and move, has to sit inside that circle.
        fun group(name: String) = Regex("android:$name=\"([-\\d.]+)\"").find(icon)!!.groupValues[1].toFloat()
        val scale = group("scaleX")
        assertEquals(scale, group("scaleY"))
        fun placed(value: Float, pivot: Float, move: Float) = pivot + (value - pivot) * scale + move - 128f
        bars.forEachIndexed { i, (left, top, right, bottom) ->
            for (x in listOf(left + 6f, right - 6f)) for (y in listOf(top + 6f, bottom - 6f)) {
                val reach = hypot(
                    placed(x, group("pivotX"), group("translateX")),
                    placed(y, group("pivotY"), group("translateY")),
                ) + 6f * scale
                assertTrue("bar $i reaches ${reach * 108f / 256f} dp from the middle", reach * 108f / 256f <= 33f)
            }
        }
    }

    @Test
    fun thePillCarriesTheFounderSpecifiedOrder() {
        // From docs/mockups/android-v2/06-floating-recorder.png: time, rail, cancel, accept. The mockup's
        // mark and LISTENING word were dropped by the founder on 2026-09-13 (build 114 phone pass): the
        // lips are on the bubble already, and the bar is smaller without them.
        val body = overlay.substringAfter("private fun buildPill()").substringBefore("private fun pillBackground()")
        assertFalse("the pill carries no lips mark", body.contains("BrandMarkView("))
        assertFalse("the pill carries no state label", body.contains("stateLabel"))
        // The recording mark is the hold pill's thumb-end slot (founder 2026-09-15), last in the row and
        // hidden on the tap pill.
        val order = listOf("timer,", "meter,", "cancelButton,", "acceptButton,", "recordMark,")
            .map { it to body.indexOf(it) }
        order.forEach { (piece, at) -> assertTrue("$piece is not in the pill", at >= 0) }
        assertEquals(
            "the pill's order must match the mockup",
            order.sortedBy { it.second }.map { it.first },
            order.map { it.first },
        )
    }

    @Test
    fun noSurfaceCarriesAnOutlineAndTheLookPaintsAllThree() {
        // Founder 2026-09-14: the violet outline and violet glow are retired; none of the three looks
        // has a border, and one ground colour is shared by the bubble and both pills.
        assertFalse("no bubble or pill may draw the violet stroke", overlay.contains("setStroke(dp(1).coerceAtLeast(1), BrandPalette.VIOLET)"))
        val painters = overlay.substringAfter("private fun applyLook()").substringBefore("private fun buildHideTarget()")
        assertFalse("no bubble or pill may draw any stroke", painters.contains("setStroke("))
        assertFalse("no violet glow remains", overlay.contains("ShadowColor = BrandPalette.VIOLET"))
        val apply = overlay.substringAfter("private fun applyLook()").substringBefore("\n    }\n")
        listOf("bubble.background", "bubble.elevation", "pill.background", "pill.elevation", "bubbleMark.inkEdgePx", "meter.inkEdgePx", "cancelButton.background", "acceptButton.background")
            .forEach { assertTrue("applyLook must set $it", apply.contains(it)) }
        assertTrue("the look is applied once the pill exists", overlay.contains("pill = container\n        applyLook()"))
    }

    @Test
    fun neitherPaintedViewIsAnnouncedToAScreenReader() {
        // Both repeat what the timer and the recorder's own label already say, and the rail changes
        // about ten times a second.
        listOf("the level rail" to meter, "the brand mark" to mark).forEach { (what, source) ->
            assertTrue(
                "$what must be hidden from accessibility",
                source.contains("importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO"),
            )
        }
    }

    @Test
    fun onlyTheRailMovesWithTheVoice() {
        // Two things moving with the voice read as two meters, and the user cannot then tell which one
        // is the signal.
        assertTrue("the rail must take the picture", meter.contains("fun setBands(bands: FloatArray)"))
        assertTrue(
            "the mark must not",
            !mark.contains("fun setBands") && !mark.contains("fun pushSample") && !mark.contains("fun setLevel"),
        )
    }
}
