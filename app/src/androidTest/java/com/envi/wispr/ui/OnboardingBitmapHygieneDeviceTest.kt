package com.envi.wispr.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.paste.AutoPasteAvailability
import com.envi.wispr.paste.BubbleLook
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Product Outcome (Device, testing-philosophy.md):
 * Verifies on real Android lifecycle transitions (`RESUMED -> CREATED (ON_STOP) -> RESUMED`) that:
 * 1. While stopped (BEFORE returning to STARTED, Activity alive), Compose/Canvas/OnboardingViewModel
 *    release all Java references to demo icons and downsampled RGB_565 welcome poster bitmaps, and
 *    icon wall Canvas actually renders non-background pixels before ON_STOP and after RESUMED.
 * 2. Reduced motion keeps the initial welcome poster static (no MediaPlayer clip until Play is tapped),
 *    manual Pause preserves pause synchronously on ON_START and clip position across stop/start,
 *    host retirement ignores a late onPrepared callback when ON_STOP occurs before the host receives
 *    onPrepared, `ON_STOP` releases cleanly while native `MediaPlayer.prepareAsync()` is still
 *    in flight via a slow [MediaDataSource], and resumed explicit Play renders a visible frame
 *    (`alpha == 1f`, `isPlaying == true`) near the saved position.
 */
@RunWith(AndroidJUnit4::class)
class OnboardingBitmapHygieneDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /**
     * Runs GC and verifies a freshly unreferenced canary was collected before judging target
     * [WeakReference]s, distinguishing delayed GC from a genuine retention leak.
     */
    private fun awaitCollectionWithCanary(refs: List<WeakReference<*>>) {
        val queue = ReferenceQueue<ByteArray>()
        var canary: ByteArray? = ByteArray(64 * 1024)
        val canaryRef = WeakReference(canary, queue)
        canary = null
        var gcCompleted = false
        repeat(15) {
            Runtime.getRuntime().gc()
            System.runFinalization()
            Runtime.getRuntime().gc()
            if (queue.remove(50) != null || canaryRef.get() == null) {
                gcCompleted = true
                if (refs.all { it.get() == null }) return
            }
        }
        assertTrue("ART GC did not sweep the unreferenced canary within budget", gcCompleted)
        val retained = refs.count { it.get() != null }
        assertEquals("Retained $retained pre-stop bitmap reference(s) across a completed GC cycle", 0, retained)
    }

    private fun captureWeakIcons(model: OnboardingViewModel): List<WeakReference<*>> =
        model.iconWall.snapshot().flatMap { img ->
            listOf(WeakReference<Any>(img), WeakReference<Any>(img.asAndroidBitmap()))
        }

    private fun captureWeakPoster(holder: ClearablePosterHolder): WeakReference<Bitmap?> =
        WeakReference(holder.snapshot())

    private fun sampleOverlayFreeIconWallPixels(): List<Color> {
        val wallNode = compose.onNodeWithTag("onboarding_demo_icon_wall")
        val wallBounds = wallNode.fetchSemanticsNode().boundsInRoot
        val cardBounds = compose.onNodeWithTag("onboarding_demo_overlay_card").fetchSemanticsNode().boundsInRoot
        val badgeBounds = compose.onNodeWithTag("onboarding_demo_apps_badge").fetchSemanticsNode().boundsInRoot
        val wallImage = wallNode.captureToImage()
        val pixels = wallImage.toPixelMap()
        assertTrue("Expected positive icon wall bounds", pixels.width > 32 && pixels.height > 32)

        val shadowMarginPx = with(compose.density) { 16.dp.toPx() }
        val topFadeEndY = (pixels.height * 0.14f).toInt()
        val bottomFadeStartY = (pixels.height * 0.85f).toInt()
        val cardTopInWall = (cardBounds.top - wallBounds.top - shadowMarginPx).toInt().coerceIn(0, pixels.height)
        val cardBottomInWall = (cardBounds.bottom - wallBounds.top + shadowMarginPx).toInt().coerceIn(0, pixels.height)
        val badgeBottomInWall = (badgeBounds.bottom - wallBounds.top + 4f).toInt().coerceIn(0, pixels.height)
        val badgeRightInWall = (badgeBounds.right - wallBounds.left + 4f).toInt().coerceIn(0, pixels.width)

        val belowMinY = maxOf(topFadeEndY, cardBottomInWall)
        val belowMaxY = bottomFadeStartY
        val belowHeight = (belowMaxY - belowMinY).coerceAtLeast(0)

        val aboveFullMinY = maxOf(topFadeEndY, badgeBottomInWall)
        val aboveFullMaxY = minOf(bottomFadeStartY, cardTopInWall)
        val aboveFullHeight = (aboveFullMaxY - aboveFullMinY).coerceAtLeast(0)

        val aboveRightMinY = topFadeEndY
        val aboveRightMaxY = minOf(bottomFadeStartY, cardTopInWall)

        val (minX, maxX, minY, maxY) = when {
            belowHeight >= aboveFullHeight && belowHeight >= 8 ->
                listOf((pixels.width * 0.10f).toInt(), (pixels.width * 0.90f).toInt(), belowMinY, belowMaxY)
            aboveFullHeight >= 8 ->
                listOf((pixels.width * 0.10f).toInt(), (pixels.width * 0.90f).toInt(), aboveFullMinY, aboveFullMaxY)
            else ->
                listOf(badgeRightInWall, (pixels.width * 0.95f).toInt().coerceAtLeast(badgeRightInWall), aboveRightMinY, aboveRightMaxY)
        }
        assertTrue(
            "Expected unobstructed icon-wall region outside overlays (got ${maxX - minX}x${maxY - minY})",
            maxX - minX >= 32 && maxY - minY >= 8,
        )

        val sampled = ArrayList<Color>(24 * 8)
        val stepX = ((maxX - minX) / 24).coerceAtLeast(1)
        val stepY = ((maxY - minY) / 8).coerceAtLeast(1)
        for (y in minY until maxY step stepY) {
            for (x in minX until maxX step stepX) {
                sampled.add(pixels[x, y])
            }
        }
        return sampled
    }

    private fun colorsClose(a: Color, b: Color, maxChannelDiff: Float = 0.06f): Boolean =
        kotlin.math.abs(a.red - b.red) <= maxChannelDiff &&
            kotlin.math.abs(a.green - b.green) <= maxChannelDiff &&
            kotlin.math.abs(a.blue - b.blue) <= maxChannelDiff

    private fun assertIconWallRenderedNonUniformPixels(backgroundColor: Color? = null, minDistinctColors: Int = 11) {
        val sampled = sampleOverlayFreeIconWallPixels()
        val colors = sampled.mapTo(HashSet()) { it.value }
        backgroundColor?.let { bg ->
            assertTrue("Expected launcher icon pixels distinct from background", colors.any { it != bg.value })
        }
        assertTrue("Expected multi-color launcher icon pixels in overlay-free Canvas region, found only ${colors.size} color(s)", colors.size >= minDistinctColors)
    }

    private fun assertIconWallContainsColor(expected: Color, present: Boolean) {
        val sampled = sampleOverlayFreeIconWallPixels()
        val found = sampled.any { colorsClose(it, expected) }
        if (present) {
            assertTrue("Expected fixture icon color $expected in overlay-free icon-wall region", found)
        } else {
            assertFalse("Unexpected fixture icon color $expected while wall should show fallback", found)
        }
    }

    private val fixtureIconColor = Color(0xFF00E57A)

    private fun withLauncherIconFixture(block: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val testPackage = instrumentation.context.packageName
        val appContext = instrumentation.targetContext
        val activityClass = "com.envi.wispr.LauncherIconFixtureActivity"
        val component = "$testPackage/$activityClass"
        val scopedLauncherIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(testPackage)
        val model = ViewModelProvider(compose.activity)[OnboardingViewModel::class.java]
        val previousQuery = model.queryLauncherActivities
        try {
            val visible = appContext.packageManager.queryIntentActivities(scopedLauncherIntent, 0)
                .any { it.activityInfo.packageName == testPackage && it.activityInfo.name == activityClass }
            assertTrue("Expected launcher fixture $component to be visible to target app via PackageManager", visible)
            // Scope launcher icon queries to the test package and return 40 fixture entries so loadLauncherIcons proves truncation at DEMO_ICON_LIMIT (29).
            model.queryLauncherActivities = { pm, intent ->
                val hits = pm.queryIntentActivities(Intent(intent).setPackage(testPackage), 0)
                if (hits.isEmpty()) emptyList() else List(40) { hits[it % hits.size] }
            }
            block()
        } finally {
            model.queryLauncherActivities = previousQuery
        }
    }

    private fun assertIconWallRenderedLoadedIcons(
        icons: List<ImageBitmap>,
        fallbackBaselinePixels: List<Color>,
        expectedFixtureColor: Color = fixtureIconColor,
    ) {
        assertTrue("Expected non-empty loaded launcher icons", icons.isNotEmpty())
        assertTrue("Expected non-empty fallback baseline pixels", fallbackBaselinePixels.isNotEmpty())
        val seenArgb = HashSet<Int>()
        val realIconColors = ArrayList<Color>()
        for (icon in icons) {
            val bmp = icon.asAndroidBitmap()
            val minX = (bmp.width * 0.25f).toInt()
            val maxX = (bmp.width * 0.75f).toInt().coerceAtLeast(minX + 1)
            val minY = (bmp.height * 0.25f).toInt()
            val maxY = (bmp.height * 0.75f).toInt().coerceAtLeast(minY + 1)
            for (y in minY until maxY step ((maxY - minY) / 4).coerceAtLeast(1)) {
                for (x in minX until maxX step ((maxX - minX) / 4).coerceAtLeast(1)) {
                    val argb = bmp.getPixel(x, y)
                    if ((argb ushr 24) == 0xFF && seenArgb.add(argb)) {
                        val c = Color(argb)
                        if (fallbackBaselinePixels.none { fb -> colorsClose(c, fb, maxChannelDiff = 0.10f) }) {
                            realIconColors.add(c)
                        }
                    }
                }
            }
        }
        assertTrue("Expected loaded launcher icons to contain non-fallback colors", realIconColors.isNotEmpty())
        assertTrue(
            "Expected loaded launcher icons to include staged fixture icon color $expectedFixtureColor",
            realIconColors.any { colorsClose(it, expectedFixtureColor) },
        )
        val sampled = sampleOverlayFreeIconWallPixels()
        assertTrue(
            "Expected rendered icon-wall Canvas pixels to differ from empty fallback wall baseline",
            sampled.any { rendered -> fallbackBaselinePixels.none { fb -> colorsClose(rendered, fb, maxChannelDiff = 0.08f) } },
        )
        assertTrue(
            "Expected rendered icon-wall Canvas to contain pixels matching loaded launcher icons (not only fallback tiles)",
            sampled.any { rendered -> realIconColors.any { iconColor -> colorsClose(rendered, iconColor, maxChannelDiff = 0.08f) } },
        )
    }

    private fun assertPosterCanvasRenderedNonBackgroundPixels(surfaceColor: Color? = null, minDistinctColors: Int = 11) {
        val posterImage = compose.onNodeWithTag("onboarding_welcome_poster_canvas").captureToImage()
        val pixels = posterImage.toPixelMap()
        assertTrue("Expected positive poster bounds", pixels.width > 32 && pixels.height > 32)
        val minX = (pixels.width * 0.10f).toInt()
        val maxX = (pixels.width * 0.90f).toInt()
        val minY = (pixels.height * 0.10f).toInt()
        val maxY = (pixels.height * 0.90f).toInt()
        val colors = HashSet<ULong>()
        val stepX = ((maxX - minX) / 24).coerceAtLeast(1)
        val stepY = ((maxY - minY) / 12).coerceAtLeast(1)
        for (y in minY..maxY step stepY) {
            for (x in minX..maxX step stepX) {
                colors.add(pixels[x, y].value)
            }
        }
        surfaceColor?.let { bg ->
            assertTrue("Expected poster Canvas pixels to differ from background surface", colors.any { it != bg.value })
        }
        assertTrue("Expected multi-color poster pixels rendered in Canvas, found only ${colors.size} color(s)", colors.size >= minDistinctColors)
    }

    private fun assertPosterCanvasMatchesAsset(expectedAsset: String, unexpectedAsset: String) {
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        val posterImage = compose.onNodeWithTag("onboarding_welcome_poster_canvas").captureToImage()
        val pixels = posterImage.toPixelMap()
        assertTrue("Expected positive poster bounds", pixels.width > 32 && pixels.height > 32)
        val expectedBmp = appContext.assets.open("onboarding/$expectedAsset").use { BitmapFactory.decodeStream(it) }!!
        val unexpectedBmp = appContext.assets.open("onboarding/$unexpectedAsset").use { BitmapFactory.decodeStream(it) }!!
        try {
            fun meanAbsRgbDiff(bmp: Bitmap): Float {
                val scale = maxOf(pixels.width.toFloat() / bmp.width, pixels.height.toFloat() / bmp.height)
                val dx = (pixels.width - bmp.width * scale) / 2f
                val dy = (pixels.height - bmp.height * scale) / 2f
                val minX = (pixels.width * 0.15f).toInt()
                val maxX = (pixels.width * 0.85f).toInt()
                val minY = (pixels.height * 0.15f).toInt()
                val maxY = (pixels.height * 0.85f).toInt()
                val stepX = ((maxX - minX) / 16).coerceAtLeast(1)
                val stepY = ((maxY - minY) / 10).coerceAtLeast(1)
                var sum = 0f
                var count = 0
                for (cy in minY..maxY step stepY) {
                    val by = ((cy - dy) / scale).toInt().coerceIn(0, bmp.height - 1)
                    for (cx in minX..maxX step stepX) {
                        val bx = ((cx - dx) / scale).toInt().coerceIn(0, bmp.width - 1)
                        val c = pixels[cx, cy]
                        val p = bmp.getPixel(bx, by)
                        val er = kotlin.math.abs(c.red - ((p ushr 16) and 0xFF) / 255f)
                        val eg = kotlin.math.abs(c.green - ((p ushr 8) and 0xFF) / 255f)
                        val eb = kotlin.math.abs(c.blue - (p and 0xFF) / 255f)
                        sum += (er + eg + eb) / 3f
                        count++
                    }
                }
                return sum / count.coerceAtLeast(1)
            }
            val errExpected = meanAbsRgbDiff(expectedBmp)
            val errUnexpected = meanAbsRgbDiff(unexpectedBmp)
            assertTrue(
                "Expected poster Canvas to match $expectedAsset (err=$errExpected) far closer than $unexpectedAsset (err=$errUnexpected)",
                errExpected < 0.08f && errExpected * 2f < errUnexpected,
            )
        } finally {
            expectedBmp.recycle()
            unexpectedBmp.recycle()
        }
    }

    private fun runShell(command: String): String {
        val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText().trim() }
    }

    private fun restoreAnimatorScale(previousValue: String) {
        if (previousValue.isEmpty() || previousValue == "null") {
            runShell("settings delete global animator_duration_scale")
        } else {
            runShell("settings put global animator_duration_scale $previousValue")
        }
    }

    private fun withNormalizedAnimatorScale(block: () -> Unit) {
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        val previousScale = runShell("settings get global animator_duration_scale")
        try {
            runShell("settings put global animator_duration_scale 1.0")
            compose.waitUntil(timeoutMillis = 5_000) {
                android.provider.Settings.Global.getFloat(
                    appContext.contentResolver,
                    android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
                    1f,
                ) == 1.0f && !isReducedMotionEnabled(appContext)
            }
            block()
        } finally {
            restoreAnimatorScale(previousScale)
        }
    }

    private fun assertMediaPlayerReleased(label: String, player: MediaPlayer) {
        val failure = runCatching { player.isPlaying }.exceptionOrNull()
        assertTrue(
            "Expected $label MediaPlayer to enter native released state (IllegalStateException on isPlaying), got $failure",
            failure is IllegalStateException,
        )
    }

    private fun awaitPlayerPaused(host: WelcomeVideoHost) {
        compose.waitUntil(timeoutMillis = 5_000) {
            var paused = false
            compose.runOnUiThread {
                val player = host.current?.player
                paused = player != null && !player.isPlaying
            }
            paused
        }
    }

    private data class OnStartSnapshot(
        val activeForeground: Boolean,
        val playing: Boolean,
        val hasCurrentClip: Boolean,
    )

    private fun observeNextOnStart(hostProvider: () -> WelcomeVideoHost?): () -> OnStartSnapshot? {
        var armed = false
        var captured: OnStartSnapshot? = null
        compose.runOnUiThread {
            val lifecycle = compose.activity.lifecycle
            val observer = object : LifecycleEventObserver {
                override fun onStateChanged(source: androidx.lifecycle.LifecycleOwner, event: Lifecycle.Event) {
                    if (event == Lifecycle.Event.ON_STOP) {
                        armed = true
                    } else if (event == Lifecycle.Event.ON_START && armed) {
                        val host = hostProvider()
                        captured = host?.let { OnStartSnapshot(it.activeForeground, it.playing, it.current != null) }
                        lifecycle.removeObserver(this)
                    }
                }
            }
            lifecycle.addObserver(observer)
        }
        return { captured }
    }

    private fun assertTextureViewHasRenderedNonSolidFrame(view: android.view.TextureView) {
        val frame = view.getBitmap(64, 36)
        assertNotNull("Expected TextureView bitmap to be readable after frame reveal", frame)
        val bmp = frame!!
        try {
            val base = bmp.getPixel(0, 0)
            var distinct = false
            for (y in 0 until bmp.height step 4) {
                for (x in 0 until bmp.width step 4) {
                    if (bmp.getPixel(x, y) != base) {
                        distinct = true
                        break
                    }
                }
                if (distinct) break
            }
            assertTrue("Expected non-blank video frame pixels in TextureView", distinct)
        } finally {
            bmp.recycle()
        }
    }
    // Readiness + auto-paste frame emitted through collectAsStateWithLifecycle() matching SettingsActivity.
    private data class ReadinessFrame(val readiness: AppReadiness, val autoPaste: AutoPasteAvailability)
    @Test
    fun demoIconsAreClearedAndGarbageCollectibleWhileActivityIsStoppedBeforeRestart() = withLauncherIconFixture {
        val stageStep = mutableStateOf(OnboardingStage.PERMISSIONS.ordinal)
        val showBaselineOnly = mutableStateOf(true)
        val baseReadiness = AppReadiness(
            speechModelReady = true,
            speechEnginesReady = setOf(SpeechEngine.PARAKEET),
            polishModelReady = true,
            onboardingPolishModelReady = true,
            microphoneGranted = false,
        )
        val stateFlow = MutableStateFlow(ReadinessFrame(baseReadiness, AutoPasteAvailability.LIVE))
        var backgroundColor = Color.Unspecified
        compose.setContent {
            MaterialTheme {
                val palette = onboardingDemoPalette(isSystemInDarkTheme())
                backgroundColor = palette.background
                val frame by stateFlow.collectAsStateWithLifecycle()
                // Keep demo settled on Scene 1 (AppsScene) so Compose test clock does not auto-advance to PRACTICE.
                CompositionLocalProvider(LocalReducedMotionOverride provides true) {
                    if (showBaselineOnly.value) {
                        OnboardingDemo(
                            iconWall = ClearableIconWall(),
                            wallVersion = 0,
                            look = BubbleLook.DEFAULT,
                            palette = palette,
                            onFinished = {},
                        )
                    } else {
                        OnboardingScreen(
                            step = stageStep.value,
                            readiness = frame.readiness,
                            autoPaste = frame.autoPaste,
                            onStepChange = { stageStep.value = it },
                            onAdvance = { _, _ -> },
                            onDismiss = {},
                            onRequestMicrophone = {},
                            onRequestNotifications = {},
                            onOpenAccessibility = {},
                            onComplete = {},
                        )
                    }
                }
            }
        }

        compose.waitForIdle()
        val fallbackBaseline = sampleOverlayFreeIconWallPixels()
        compose.runOnIdle { showBaselineOnly.value = false }

        val model = ViewModelProvider(compose.activity)[OnboardingViewModel::class.java]

        // 1a. Unready PERMISSIONS (!microphoneGranted, autoPaste = LIVE): zero icon loads requested.
        compose.onNodeWithContentDescription("Grant Microphone").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Enable Microphone and Accessibility to continue.").assertExists()
        compose.onNodeWithText("See how it works").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals("Unready PERMISSIONS (!mic) must request 0 icon loads", 0, model.demoIconLoadRequests)
            assertTrue("iconWall must stay empty while !permissionsReady", model.iconWall.snapshot().isEmpty())
            assertTrue("demoIcons must stay empty while !permissionsReady", model.demoIcons.value.isEmpty())
        }

        // 1b. Second unready PERMISSIONS state (microphoneGranted, autoPaste = NOT_PERMITTED): still zero icon loads.
        compose.runOnIdle {
            stateFlow.value = ReadinessFrame(baseReadiness.copy(microphoneGranted = true), AutoPasteAvailability.NOT_PERMITTED)
        }
        compose.onNodeWithContentDescription("Grant Accessibility").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Enable Microphone and Accessibility to continue.").assertExists()
        compose.onNodeWithText("See how it works").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals("Unready PERMISSIONS (!autoPaste) must request 0 icon loads", 0, model.demoIconLoadRequests)
            assertTrue("iconWall must stay empty while !permissionsReady", model.iconWall.snapshot().isEmpty())
            assertTrue("demoIcons must stay empty while !permissionsReady", model.demoIcons.value.isEmpty())
        }

        // 2. Flip permissionsReady = true on PERMISSIONS: prefetch runs once and truncates the 40-entry fixture at 29.
        compose.runOnIdle {
            stateFlow.value = ReadinessFrame(baseReadiness.copy(microphoneGranted = true), AutoPasteAvailability.LIVE)
        }
        compose.waitUntil(timeoutMillis = 10_000) {
            model.iconWall.snapshot().isNotEmpty() && model.demoIcons.value.isNotEmpty()
        }
        compose.runOnIdle {
            assertEquals("Ready PERMISSIONS must prefetch icons once", 1, model.demoIconLoadRequests)
            assertEquals("Prefetched iconWall must truncate at DEMO_ICON_LIMIT (29)", 29, model.iconWall.snapshot().size)
            assertEquals("Prefetched demoIcons must truncate at DEMO_ICON_LIMIT (29)", 29, model.demoIcons.value.size)
        }

        // 3. Advance PERMISSIONS -> DEMO inside helper so strong local icon lists pop before GC checks.
        val weakIcons = verifyPermissionsToDemoReuseAndCaptureWeakIcons(
            model = model,
            fallbackBaseline = fallbackBaseline,
            backgroundColor = backgroundColor,
        ) {
            compose.runOnIdle {
                stageStep.value = OnboardingStage.DEMO.ordinal
            }
        }
        assertEquals("Expected two weak references per demo icon", 29 * 2, weakIcons.size)

        // 4. Background the Activity (ON_STOP) while keeping it alive, and assert BEFORE returning to STARTED.
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.runOnIdle {
            assertTrue("iconWall must be empty while ON_STOP", model.iconWall.snapshot().isEmpty())
            assertTrue("demoIcons flow must be empty while ON_STOP", model.demoIcons.value.isEmpty())
        }
        awaitCollectionWithCanary(weakIcons)

        // Return to STARTED/RESUMED: 29 demo icons reload and render onto the Canvas again.
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNodeWithText("99+ apps. One button.").assertIsDisplayed()
        compose.waitUntil(timeoutMillis = 10_000) {
            model.iconWall.snapshot().size == 29 && model.demoIcons.value.size == 29
        }
        compose.waitForIdle()
        assertIconWallRenderedNonUniformPixels(backgroundColor)
        assertIconWallRenderedLoadedIcons(model.iconWall.snapshot(), fallbackBaseline)

        // 5a. Foreground permission loss on DEMO clamps to unready PERMISSIONS and clears both iconWall and demoIcons.
        compose.runOnIdle {
            assertTrue(model.iconWall.snapshot().isNotEmpty())
            assertTrue(model.demoIcons.value.isNotEmpty())
            stateFlow.value = stateFlow.value.copy(autoPaste = AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY)
        }
        compose.onNodeWithContentDescription("Grant Accessibility").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Enable Microphone and Accessibility to continue.").assertExists()
        compose.onNodeWithText("See how it works").assertIsNotEnabled()
        compose.runOnIdle {
            assertTrue("Foreground permission loss must clear iconWall", model.iconWall.snapshot().isEmpty())
            assertTrue("Foreground permission loss must clear demoIcons", model.demoIcons.value.isEmpty())
        }

        // 5b. Re-grant Accessibility, confirm DEMO reloads 29 icons, then revoke across CREATED -> flow emit -> RESUMED.
        compose.runOnIdle {
            stateFlow.value = stateFlow.value.copy(autoPaste = AutoPasteAvailability.LIVE)
            stageStep.value = OnboardingStage.DEMO.ordinal
        }
        compose.onNodeWithText("99+ apps. One button.").assertIsDisplayed()
        compose.waitUntil(timeoutMillis = 10_000) {
            model.iconWall.snapshot().size == 29 && model.demoIcons.value.size == 29
        }
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        stateFlow.value = stateFlow.value.copy(autoPaste = AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNodeWithContentDescription("Grant Accessibility").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Enable Microphone and Accessibility to continue.").assertExists()
        compose.onNodeWithText("See how it works").assertIsNotEnabled()
        compose.runOnIdle {
            assertTrue("Background permission loss must clear iconWall on RESUMED", model.iconWall.snapshot().isEmpty())
            assertTrue("Background permission loss must clear demoIcons on RESUMED", model.demoIcons.value.isEmpty())
        }
    }

    @Test
    fun coldStartPracticeRestoreDuringServiceConnectWindowIssuesZeroDemoIconLoads() = withLauncherIconFixture {
        val readyModelsAndMic = AppReadiness(
            speechModelReady = true,
            speechEnginesReady = setOf(SpeechEngine.PARAKEET),
            polishModelReady = true,
            onboardingPolishModelReady = true,
            microphoneGranted = true,
        )
        val stateFlow = MutableStateFlow(ReadinessFrame(readyModelsAndMic, AutoPasteAvailability.PERMITTED_NOT_RUNNING))
        compose.setContent {
            MaterialTheme {
                val frame by stateFlow.collectAsStateWithLifecycle()
                CompositionLocalProvider(LocalReducedMotionOverride provides true) {
                    OnboardingScreen(
                        step = OnboardingStage.PRACTICE.ordinal,
                        readiness = frame.readiness,
                        autoPaste = frame.autoPaste,
                        onStepChange = {},
                        onAdvance = { _, _ -> },
                        onDismiss = {},
                        onRequestMicrophone = {},
                        onRequestNotifications = {},
                        onOpenAccessibility = {},
                        onComplete = {},
                    )
                }
            }
        }

        val model = ViewModelProvider(compose.activity)[OnboardingViewModel::class.java]
        compose.onNodeWithText("Access is on. Waiting for the service to connect.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Grant Accessibility").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            assertEquals("Cold-start PERMITTED_NOT_RUNNING clamp must issue 0 icon loads", 0, model.demoIconLoadRequests)
            assertTrue(model.iconWall.snapshot().isEmpty())
            assertTrue(model.demoIcons.value.isEmpty())
        }

        compose.runOnIdle {
            stateFlow.value = stateFlow.value.copy(autoPaste = AutoPasteAvailability.LIVE)
        }
        compose.onNodeWithText("Try your first dictation.").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals("Direct restore from clamped PERMISSIONS to PRACTICE must issue 0 icon loads", 0, model.demoIconLoadRequests)
            assertTrue(model.iconWall.snapshot().isEmpty())
            assertTrue(model.demoIcons.value.isEmpty())
        }
    }

    private fun verifyPermissionsToDemoReuseAndCaptureWeakIcons(
        model: OnboardingViewModel,
        fallbackBaseline: List<Color>,
        backgroundColor: Color,
        onAdvanceToDemo: () -> Unit,
    ): List<WeakReference<*>> {
        val preloadedIcons = model.iconWall.snapshot()
        val loadRequestsAtPermissions = model.demoIconLoadRequests
        onAdvanceToDemo()
        compose.onNodeWithText("99+ apps. One button.").assertIsDisplayed()
        compose.waitForIdle()
        val demoIcons = model.iconWall.snapshot()
        assertEquals(
            "Advancing PERMISSIONS -> DEMO must reuse preloaded icons without requesting another load",
            1,
            loadRequestsAtPermissions,
        )
        assertEquals(
            "Advancing PERMISSIONS -> DEMO must reuse preloaded icons without requesting another load",
            loadRequestsAtPermissions,
            model.demoIconLoadRequests,
        )
        assertEquals(29, demoIcons.size)
        assertEquals(preloadedIcons.size, demoIcons.size)
        assertTrue(
            "DEMO must reuse the exact ImageBitmap instances preloaded on PERMISSIONS",
            preloadedIcons.zip(demoIcons).all { (a, b) -> a === b },
        )
        assertIconWallRenderedNonUniformPixels(backgroundColor)
        assertIconWallRenderedLoadedIcons(demoIcons, fallbackBaseline)
        return captureWeakIcons(model)
    }

    private fun verifyAnimatedIconsRenderedAndCaptureWeak(
        model: OnboardingViewModel,
        fallbackBaseline: List<Color>,
    ): List<WeakReference<*>> {
        assertIconWallRenderedLoadedIcons(model.iconWall.snapshot(), fallbackBaseline)
        return captureWeakIcons(model)
    }

    private fun seekPlayingClipToPosition(host: WelcomeVideoHost, targetMs: Int = 1_000) {
        val seekDone = CountDownLatch(1)
        val stagedPos = AtomicInteger(-1)
        val clipDur = AtomicInteger(-1)
        compose.runOnUiThread {
            val active = host.current
            val player = active?.player
            assertNotNull("Expected active MediaPlayer before staging position", player)
            val targetPlayer = player!!
            targetPlayer.setOnSeekCompleteListener {
                stagedPos.compareAndSet(-1, runCatching { targetPlayer.currentPosition }.getOrDefault(-1))
                clipDur.compareAndSet(-1, runCatching { targetPlayer.duration }.getOrDefault(-1))
                targetPlayer.setOnSeekCompleteListener(null)
                seekDone.countDown()
            }
            // Hold the Offline clip at ~1,000 ms (0.1x speed + completion intercept) until Pause or ON_STOP fires.
            targetPlayer.playbackParams = PlaybackParams().setSpeed(0.1f)
            targetPlayer.setOnCompletionListener {
                if (host.playing && host.current?.player === targetPlayer && !host.released) {
                    runCatching {
                        targetPlayer.seekTo(targetMs.toLong(), MediaPlayer.SEEK_CLOSEST)
                        targetPlayer.start()
                    }
                }
            }
            targetPlayer.seekTo(targetMs.toLong(), MediaPlayer.SEEK_CLOSEST)
        }
        assertTrue("Timed out staging MediaPlayer at ${targetMs}ms", seekDone.await(5, TimeUnit.SECONDS))
        val pos = stagedPos.get()
        val dur = clipDur.get()
        assertTrue("Expected staged playback position > 800ms inside seek callback, got $pos", pos > 800)
        assertTrue("Expected clip duration >= ${pos + 2_000}ms inside seek callback, got $pos / $dur", dur - pos >= 2_000)
    }

    private fun verifyScene1PosterAndCaptureWeak(
        host: WelcomeVideoHost,
        posterHolder: ClearablePosterHolder,
        onEnablePlayback: () -> Unit,
    ): WeakReference<Bitmap?> {
        // Hold autoplay until scene 0's poster is verified so the 1.5s opening clip cannot auto-advance to scene 1 first.
        compose.waitUntil(timeoutMillis = 10_000) { posterHolder.snapshot() != null }
        val scene0Poster = posterHolder.snapshot()
        assertNotNull("Expected initial scene 0 poster before selecting scene 1", scene0Poster)
        compose.runOnIdle {
            assertEquals("Expected scene 0 before enabling playback", 0, host.index)
            onEnablePlayback()
        }
        compose.waitUntil(timeoutMillis = 5_000) {
            var switched = false
            compose.runOnUiThread {
                if (host.animate) {
                    host.select(1)
                    switched = true
                }
            }
            switched
        }
        compose.waitUntil(timeoutMillis = 10_000) {
            var ready = false
            compose.runOnUiThread {
                val clip = host.current
                val player = clip?.player
                val currentPoster = posterHolder.snapshot()
                ready = host.index == 1 &&
                    currentPoster != null &&
                    currentPoster !== scene0Poster &&
                    clip != null &&
                    clip.prepared &&
                    clip.started &&
                    clip.firstFrameRendered &&
                    host.outgoing == null &&
                    host.childCount == 1 &&
                    player != null &&
                    player.isPlaying
            }
            ready
        }
        seekPlayingClipToPosition(host, targetMs = 1_000)
        compose.runOnIdle {
            assertEquals("Expected Offline scene (index 1) after staging clip", 1, host.index)
            val decoded = posterHolder.snapshot()!!
            assertEquals(Bitmap.Config.RGB_565, decoded.config)
            assertTrue(host.current?.player?.isPlaying == true)
        }
        return captureWeakPoster(posterHolder)
    }

    @Test
    fun welcomePosterDownsamplesAndReleasesWhileStoppedAndPreservesManualPauseAcrossStopStart() {
        // Verify real BitmapFactory decoding downsamples the 1280x720 asset to 320x180 RGB_565 for a 300x169 container.
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        val downsampled = decodeWelcomePoster(
            openStream = { appContext.assets.open("onboarding/on_device.png") },
            reqWidth = 300,
            reqHeight = 169,
        )
        assertNotNull(downsampled)
        assertEquals(Bitmap.Config.RGB_565, downsampled!!.config)
        assertEquals(320, downsampled.width)
        assertEquals(180, downsampled.height)
        downsampled.recycle()

        withNormalizedAnimatorScale {
            val showCompactProbe = mutableStateOf(true)
            val compactPosterHolder = ClearablePosterHolder()
            val showStory = mutableStateOf(false)
            val reducedOverride = mutableStateOf(true)
            val posterHolder = ClearablePosterHolder()
            var videoHost: WelcomeVideoHost? = null
            compose.setContent {
                MaterialTheme {
                    // Start with reduced motion on to pin scene 0's poster, then turn autoplay off/on cleanly regardless of device settings.
                    CompositionLocalProvider(LocalReducedMotionOverride provides reducedOverride.value) {
                        if (showCompactProbe.value) {
                            val compactWidth = with(LocalDensity.current) { 300.toDp() }
                            Box(Modifier.width(compactWidth)) {
                                OnboardingWelcomeStoryContent(
                                    surface = MaterialTheme.colorScheme.surface,
                                    foreground = MaterialTheme.colorScheme.onBackground,
                                    muted = MaterialTheme.colorScheme.onSurfaceVariant,
                                    accent = MaterialTheme.colorScheme.primary,
                                    posterHolder = compactPosterHolder,
                                    onHost = {},
                                )
                            }
                        } else if (showStory.value) {
                            OnboardingWelcomeStoryContent(
                                surface = MaterialTheme.colorScheme.surface,
                                foreground = MaterialTheme.colorScheme.onBackground,
                                muted = MaterialTheme.colorScheme.onSurfaceVariant,
                                accent = MaterialTheme.colorScheme.primary,
                                posterHolder = posterHolder,
                                onHost = { videoHost = it },
                            )
                        }
                    }
                }
            }

            // Verify actual mounted welcome story measures the 300px compact container and holds the downsampled 320x180 RGB_565 poster.
            compose.waitUntil(timeoutMillis = 10_000) { compactPosterHolder.snapshot() != null }
            compose.runOnIdle {
                val mountedPoster = compactPosterHolder.snapshot()!!
                assertEquals(Bitmap.Config.RGB_565, mountedPoster.config)
                assertEquals(320, mountedPoster.width)
                assertEquals(180, mountedPoster.height)
                showCompactProbe.value = false
                showStory.value = true
            }

        // Register ON_START observer before waiting on playback so stop runs immediately once checkpoint lands.
        compose.waitUntil(timeoutMillis = 10_000) { videoHost != null }
        val host = videoHost!!
        val readOnStart = observeNextOnStart { videoHost }
        val weakPoster = verifyScene1PosterAndCaptureWeak(host, posterHolder) {
            reducedOverride.value = false
        }
        assertNotNull("Expected non-null scene 1 poster before ON_STOP", weakPoster.get())

        // Manual Pause with Compose frame clock paused -> immediate ON_STOP -> ON_START without an intervening Compose frame.
        var pausedPositionMs = 0
        var onStartSnapshot: OnStartSnapshot? = null
        try {
            compose.mainClock.autoAdvance = false
            compose.onNodeWithText("Pause").performClick()
            compose.runOnUiThread {
                assertEquals("Expected Offline scene (index 1) when Pause is tapped", 1, host.index)
                val activeClip = host.current!!
                assertFalse("Pause click must clear host.playing synchronously before Compose frame", host.playing)
                assertEquals("Expected attached TextureView child before ON_STOP", 1, host.childCount)
                assertTrue(activeClip.view.parent === host && activeClip.view.isAttachedToWindow)
            }
            awaitPlayerPaused(host)
            compose.runOnUiThread {
                val player = host.current!!.player!!
                assertFalse("MediaPlayer must pause after Pause click", player.isPlaying)
                pausedPositionMs = player.currentPosition
                assertTrue("Expected playback position > 800 before Pause, got $pausedPositionMs", pausedPositionMs > 800)
            }
            // Verify Compose has NOT recomposed "Pause" -> "Play" before ON_STOP.
            compose.onNodeWithText("Pause").assertExists()

            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            assertNull("Poster must be cleared synchronously on ON_STOP", posterHolder.snapshot())
            assertNull("Current clip must be null on ON_STOP", host.current)
            assertNull("Outgoing clip must be null on ON_STOP", host.outgoing)
            compose.runOnUiThread {
                assertEquals("Host must remove all TextureView children on ON_STOP", 0, host.childCount)
            }
            assertFalse("Host must remain recoverable on ON_STOP", host.released)
            assertTrue("Clip position should be saved across backgrounding", host.savedPositionMs >= pausedPositionMs - 100)
            awaitCollectionWithCanary(listOf(weakPoster))

            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            onStartSnapshot = readOnStart()
            // Verify ON_START and any queued AndroidView.update saw Pause BEFORE Compose recomposed.
            compose.onNodeWithText("Pause").assertExists()
            compose.runOnUiThread {
                assertFalse("Host must stay paused after RESUMED/AndroidView.update while Compose clock is paused", host.playing)
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        assertNotNull("Expected ON_START observer to capture host state", onStartSnapshot)
        assertTrue(onStartSnapshot!!.activeForeground)
        assertFalse("Manual Pause must keep host.playing=false synchronously on ON_START", onStartSnapshot.playing)
        assertTrue("Clip must begin re-preparing synchronously on ON_START", onStartSnapshot.hasCurrentClip)

        compose.waitUntil(timeoutMillis = 10_000) {
            var ready = false
            compose.runOnUiThread {
                val clip = host.current
                ready = posterHolder.snapshot() != null && clip != null && clip.prepared && clip.seekCompleted && clip.firstFrameRendered && clip.view.alpha >= 0.99f
            }
            ready
        }
        awaitPlayerPaused(host)
        compose.runOnIdle {
            assertEquals("Expected restored paused clip on Offline scene (index 1) after ON_STOP -> ON_START", 1, host.index)
            val resumedClip = host.current!!
            val resumedPlayer = resumedClip.player
            assertFalse("Resumed clip under manual Pause must stay paused", resumedPlayer?.isPlaying ?: true)
            assertEquals("Restored paused frame must be visible (alpha 1f)", 1f, resumedClip.view.alpha, 0.01f)
            assertTextureViewHasRenderedNonSolidFrame(resumedClip.view)
            val resumedPos = resumedPlayer?.currentPosition ?: 0
            assertTrue(
                "Expected resumed clip position in [${pausedPositionMs - 250}..${pausedPositionMs + 500}] ms, got $resumedPos",
                resumedPos in (pausedPositionMs - 250)..(pausedPositionMs + 500),
            )
        }
        compose.onNodeWithText("Play").assertIsDisplayed()

        // Tapping Play then enabling Reduce Motion must pause the video along with the Play button.
        compose.onNodeWithText("Play").performClick()
        compose.onNodeWithText("Pause").assertIsDisplayed()
        compose.runOnIdle { assertTrue(host.playing) }
        compose.runOnIdle { reducedOverride.value = true }
        compose.onNodeWithText("Play").assertIsDisplayed()
        compose.runOnIdle {
            assertFalse("Enabling Reduce Motion must pause active playback", host.playing)
        }
        awaitPlayerPaused(host)
        compose.runOnIdle {
            assertFalse("MediaPlayer must pause when Reduce Motion turns on", host.current?.player?.isPlaying ?: true)
        }

        // Detaching OnboardingWelcomeStory (simulating Get Started! -> DOWNLOADS) must not crash and leaves no children.
        compose.runOnIdle { showStory.value = false }
        compose.waitForIdle()
        assertTrue(host.released)
        compose.runOnUiThread { assertEquals(0, host.childCount) }
        }
    }

    @Test
    fun explicitPlayUnderReducedMotionResumesVisiblePlaybackAndRetiresPendingHostPreparation() {
        val posterHolder = ClearablePosterHolder()
        var videoHost: WelcomeVideoHost? = null
        val targetedClipRef = AtomicReference<WelcomeVideoHost.Clip?>(null)
        val deferredPreparedCallbackRef = AtomicReference<(() -> Unit)?>(null)
        val targetPreparedByNative = CountDownLatch(1)
        val inFlightClipRef = AtomicReference<WelcomeVideoHost.Clip?>(null)
        val inFlightReadingStarted = CountDownLatch(1)
        val inFlightHoldGate = CountDownLatch(1)
        val inFlightReadExited = CountDownLatch(1)
        val inFlightAbortReads = AtomicBoolean(false)
        val inFlightNativePrepared = AtomicBoolean(false)
        val inFlightReadBlocked = AtomicBoolean(false)
        val inFlightRetiredWhileBlocked = AtomicBoolean(false)
        val inFlightClosedByTeardown = AtomicBoolean(false)
        val inFlightGateTimedOut = AtomicBoolean(false)

        var surfaceColor = Color.Unspecified
        compose.setContent {
            MaterialTheme {
                surfaceColor = MaterialTheme.colorScheme.surface
                CompositionLocalProvider(LocalReducedMotionOverride provides true) {
                    OnboardingWelcomeStoryContent(
                        surface = MaterialTheme.colorScheme.surface,
                        foreground = MaterialTheme.colorScheme.onBackground,
                        muted = MaterialTheme.colorScheme.onSurfaceVariant,
                        accent = MaterialTheme.colorScheme.primary,
                        posterHolder = posterHolder,
                        prepareMedia = { player, appContext, videoRes, onPrepared ->
                            val currentClip = videoHost?.current
                            val targeted = targetedClipRef.get()
                            val isDeferredTarget = targeted != null && currentClip === targeted
                            val inFlightTarget = inFlightClipRef.get()
                            val isInFlightPrepare = inFlightTarget != null && currentClip === inFlightTarget
                            if (isInFlightPrepare) {
                                val videoBytes = appContext.resources.openRawResource(videoRes).use { it.readBytes() }
                                player.setOnPreparedListener {
                                    inFlightNativePrepared.set(true)
                                    onPrepared()
                                }
                                player.setDataSource(object : MediaDataSource() {
                                    private val reads = AtomicInteger(0)
                                    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                                        if (inFlightAbortReads.get()) return -1
                                        if (reads.incrementAndGet() == 2) {
                                            inFlightReadBlocked.set(true)
                                            inFlightReadingStarted.countDown()
                                            try {
                                                // Hold native prepareAsync mid-read until ON_STOP signals clip retirement and the releaser opens the gate; timeout prevents deadlock.
                                                val unblocked = inFlightHoldGate.await(5, TimeUnit.SECONDS)
                                                if (!unblocked) {
                                                    inFlightGateTimedOut.set(true)
                                                } else if (inFlightTarget.retired) {
                                                    inFlightRetiredWhileBlocked.set(true)
                                                }
                                                return -1
                                            } finally {
                                                inFlightReadBlocked.set(false)
                                                inFlightReadExited.countDown()
                                            }
                                        }
                                        if (position >= videoBytes.size) return -1
                                        val avail = (videoBytes.size - position).toInt().coerceAtMost(size)
                                        System.arraycopy(videoBytes, position.toInt(), buffer, offset, avail)
                                        return avail
                                    }

                                    override fun getSize(): Long = videoBytes.size.toLong()
                                    override fun close() {
                                        inFlightClosedByTeardown.set(true)
                                        inFlightAbortReads.set(true)
                                        inFlightHoldGate.countDown()
                                    }
                                })
                                player.prepareAsync()
                            } else {
                                player.setOnPreparedListener {
                                    if (isDeferredTarget) {
                                        // Real prepareAsync completed natively; hold host callback delivery until after ON_STOP.
                                        deferredPreparedCallbackRef.set(onPrepared)
                                        targetPreparedByNative.countDown()
                                    } else {
                                        onPrepared()
                                    }
                                }
                                player.setDataSource(appContext, Uri.parse("android.resource://${appContext.packageName}/$videoRes"))
                                player.prepareAsync()
                            }
                        },
                        onHost = { videoHost = it },
                    )
                }
            }
        }

        // Reduced motion keeps the initial welcome card static (poster Canvas rendered, zero MediaPlayer clip).
        compose.waitUntil(timeoutMillis = 10_000) { posterHolder.snapshot() != null && videoHost != null }
        compose.waitForIdle()
        val host = videoHost!!
        compose.runOnIdle {
            assertNull("Reduced motion must not allocate a video clip before Play is tapped", host.current)
        }
        assertPosterCanvasRenderedNonBackgroundPixels(surfaceColor)

        // Switching scenes via dot before tapping Play under Reduce Motion must stay poster-only (zero clip/TextureView).
        // Verify dot buttons meet >= 48dp touch target bounds and decorative circle glyphs are cleared from semantics.
        compose.onAllNodesWithText("○").assertCountEquals(0)
        compose.onAllNodesWithText("●").assertCountEquals(0)
        val slide1Bounds = compose.onNodeWithContentDescription("Slide 1 of 4: On your device. On your terms.").getUnclippedBoundsInRoot()
        assertTrue("Slide 1 dot width must be >= 48dp", slide1Bounds.right - slide1Bounds.left >= 48.dp)
        assertTrue("Slide 1 dot height must be >= 48dp", slide1Bounds.bottom - slide1Bounds.top >= 48.dp)

        val initialPoster = posterHolder.snapshot()
        compose.onNodeWithContentDescription("Slide 2 of 4: Offline. Still ready.").performClick()
        compose.waitUntil(timeoutMillis = 10_000) {
            val nextPoster = posterHolder.snapshot()
            nextPoster != null && nextPoster !== initialPoster
        }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(1, host.index)
            assertNull("Scene selection under Reduce Motion before Play must not allocate a MediaPlayer clip", host.current)
            assertEquals("Scene selection under Reduce Motion before Play must add no TextureView child", 0, host.childCount)
        }
        assertPosterCanvasRenderedNonBackgroundPixels(surfaceColor)
        assertPosterCanvasMatchesAsset(expectedAsset = "offline.png", unexpectedAsset = "on_device.png")

        // Tap Play under reduced == true, register ON_START observer before waiting, move to scene 1 (4.0s clip),
        // stage cleanly at ~1,000 ms once rendered so scene cannot auto-advance before ON_STOP, then verify resume.
        val readOnPlayingStart = observeNextOnStart { videoHost }
        compose.onNodeWithText("Play").assertIsDisplayed().performClick()
        compose.onNodeWithText("Pause").assertIsDisplayed()
        compose.runOnUiThread { host.select(1) }
        compose.waitUntil(timeoutMillis = 10_000) {
            var ready = false
            compose.runOnUiThread {
                val active = host.current
                val player = active?.player
                ready = host.index == 1 && active != null && active.prepared && active.started && active.firstFrameRendered && player != null && player.isPlaying
            }
            ready
        }
        seekPlayingClipToPosition(host, targetMs = 1_000)
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        val sceneAtStop = host.index
        assertEquals("Expected Offline scene (index 1) at ON_STOP", 1, sceneAtStop)
        val savedAtStop = host.savedPositionMs
        assertNull(host.current)
        assertTrue("Expected nonzero savedPositionMs > 800 at ON_STOP, got $savedAtStop", savedAtStop > 800)

        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        val playingStartSnap = readOnPlayingStart()
        assertNotNull(playingStartSnap)
        assertTrue(playingStartSnap!!.playing)
        var firstResumedPosMs = -1
        compose.waitUntil(timeoutMillis = 10_000) {
            var ready = false
            compose.runOnUiThread {
                val active = host.current
                val player = active?.player
                if (active != null && active.prepared && active.started && active.seekCompleted && active.firstFrameRendered && active.view.alpha >= 0.99f && player != null && player.isPlaying) {
                    firstResumedPosMs = active.seekCompletedPositionMs
                    ready = true
                }
            }
            ready
        }
        compose.runOnIdle {
            assertEquals("Expected Offline scene (index 1) after ON_STOP -> ON_START", 1, host.index)
            assertTextureViewHasRenderedNonSolidFrame(host.current!!.view)
            assertTrue(
                "Expected first resumed position in [${savedAtStop - 250}..${savedAtStop + 500}] ms (never 0 ms restart), got $firstResumedPosMs",
                firstResumedPosMs in (savedAtStop - 250)..(savedAtStop + 500),
            )
        }

        // Under Reduce Motion, pausing a manually played clip and returning from ON_STOP must restore that paused frame.
        compose.onNodeWithText("Pause").performClick()
        var reducedPausedPosMs = 0
        compose.runOnUiThread {
            assertFalse("Pause must clear host.playing", host.playing)
        }
        awaitPlayerPaused(host)
        compose.runOnUiThread {
            val active = host.current!!
            assertFalse("Pause must pause MediaPlayer under Reduce Motion", active.player?.isPlaying ?: true)
            reducedPausedPosMs = active.player?.currentPosition ?: 0
            assertTrue("Expected paused clip position > 500 ms, got $reducedPausedPosMs", reducedPausedPosMs > 500)
        }
        val readOnPausedReducedStart = observeNextOnStart { videoHost }
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        assertNull(host.current)
        assertTrue("Expected savedPositionMs near $reducedPausedPosMs at ON_STOP", host.savedPositionMs >= reducedPausedPosMs - 100)

        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        val pausedReducedSnap = readOnPausedReducedStart()
        assertNotNull(pausedReducedSnap)
        assertFalse("Manually paused clip under Reduce Motion must stay paused synchronously on ON_START", pausedReducedSnap!!.playing)
        assertTrue("Manually paused clip under Reduce Motion must re-prepare paused frame on ON_START", pausedReducedSnap.hasCurrentClip)
        compose.waitUntil(timeoutMillis = 10_000) {
            var ready = false
            compose.runOnUiThread {
                val clip = host.current
                ready = clip != null && clip.prepared && clip.seekCompleted && clip.firstFrameRendered && clip.view.alpha >= 0.99f
            }
            ready
        }
        awaitPlayerPaused(host)
        compose.runOnIdle {
            val pausedClip = host.current!!
            assertEquals(sceneAtStop, host.index)
            assertFalse("Restored paused clip under Reduce Motion must not auto-play", pausedClip.player?.isPlaying ?: true)
            assertTextureViewHasRenderedNonSolidFrame(pausedClip.view)
            val restoredPos = pausedClip.player?.currentPosition ?: 0
            assertTrue(
                "Expected restored paused position in [${reducedPausedPosMs - 250}..${reducedPausedPosMs + 500}] ms, got $restoredPos",
                restoredPos in (reducedPausedPosMs - 250)..(reducedPausedPosMs + 500),
            )
        }
        compose.onNodeWithText("Play").assertIsDisplayed().performClick()
        compose.onNodeWithText("Pause").assertIsDisplayed()

        // Select scene 2, let native prepareAsync complete, and ON_STOP before delivering onPrepared to host.
        compose.runOnUiThread {
            host.select(2)
            targetedClipRef.set(host.current)
        }
        val preStopClip = targetedClipRef.get()!!
        assertTrue("Expected native prepareAsync to complete before holding callback", targetPreparedByNative.await(10, TimeUnit.SECONDS))
        assertFalse("Clip must still be un-prepared in host before ON_STOP", preStopClip.prepared)
        var preStopCurrentPlayer: MediaPlayer? = null
        var preStopOutgoingPlayer: MediaPlayer? = null
        compose.runOnUiThread {
            preStopCurrentPlayer = preStopClip.player
            preStopOutgoingPlayer = host.outgoing?.player
        }
        assertNotNull("Expected current MediaPlayer before ON_STOP", preStopCurrentPlayer)
        assertNotNull("Expected outgoing MediaPlayer while target clip prepares", preStopOutgoingPlayer)
        val readOnStart = observeNextOnStart { videoHost }

        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        // Deliver the held prepared callback after ON_STOP to prove the retired clip ignores it safely.
        compose.runOnUiThread { deferredPreparedCallbackRef.get()?.invoke() }
        assertTrue("Pre-stop clip must be retired on ON_STOP mid-prepare", preStopClip.retired)
        assertFalse("Retired clip must ignore late prepared delivery", preStopClip.prepared)
        assertNull(host.current)
        assertNull(host.outgoing)
        assertNull(posterHolder.snapshot())
        assertMediaPlayerReleased("pre-stop current", preStopCurrentPlayer!!)
        assertMediaPlayerReleased("pre-stop outgoing", preStopOutgoingPlayer!!)

        // Return to RESUMED: verify synchronous ON_START state and visible resumed playback (alpha == 1f, isPlaying == true).
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        val onStartSnapshot = readOnStart()
        assertNotNull("Expected ON_START observer to capture host state", onStartSnapshot)
        assertTrue(onStartSnapshot!!.activeForeground)
        assertTrue("Explicit Play under reduced motion must set host.playing=true synchronously on ON_START", onStartSnapshot.playing)
        assertTrue("Clip must begin re-preparing synchronously on ON_START", onStartSnapshot.hasCurrentClip)

        compose.waitUntil(timeoutMillis = 10_000) {
            var ready = false
            compose.runOnUiThread {
                val active = host.current
                val player = active?.player
                ready = active != null && active.prepared && active.started && active.firstFrameRendered && active.view.alpha >= 0.99f && player != null && player.isPlaying
            }
            ready
        }
        compose.runOnUiThread {
            val active = host.current!!
            assertEquals("Resumed TextureView must be visible (alpha 1f)", 1f, active.view.alpha, 0.01f)
            assertEquals(View.VISIBLE, active.view.visibility)
            assertTrue(active.view.parent === host)
        }
        compose.onNodeWithText("Pause").assertIsDisplayed()

        // Also test ON_STOP while native MediaPlayer.prepareAsync() is genuinely still in flight via MediaDataSource.
        compose.runOnUiThread {
            host.select(3)
            inFlightClipRef.set(host.current)
        }
        val inFlightClip = inFlightClipRef.get()!!
        assertTrue("Expected native prepareAsync to start reading MediaDataSource", inFlightReadingStarted.await(5, TimeUnit.SECONDS))
        assertFalse("Native MediaPlayer.prepareAsync must still be pending before ON_STOP", inFlightNativePrepared.get())
        assertFalse("Host clip must remain un-prepared before ON_STOP", inFlightClip.prepared)
        var inFlightCurrentPlayer: MediaPlayer? = null
        var inFlightOutgoingPlayer: MediaPlayer? = null
        compose.runOnUiThread {
            inFlightCurrentPlayer = inFlightClip.player
            inFlightOutgoingPlayer = host.outgoing?.player
        }
        assertNotNull(inFlightCurrentPlayer)
        assertNotNull(inFlightOutgoingPlayer)

        compose.runOnUiThread {
            assertTrue("Native MediaDataSource read must still be blocked before ON_STOP", inFlightReadBlocked.get())
            assertFalse("MediaDataSource must not be closed before ON_STOP", inFlightClosedByTeardown.get())
        }
        assertFalse("Mid-prepare clip must not be retired before ON_STOP", inFlightClip.retired)
        val clipRetirementSignaled = AtomicBoolean(false)
        val onStopLifecycleStarted = CountDownLatch(1)
        val stopObserver = object : LifecycleEventObserver {
            override fun onStateChanged(source: androidx.lifecycle.LifecycleOwner, event: Lifecycle.Event) {
                if (event == Lifecycle.Event.ON_STOP) {
                    onStopLifecycleStarted.countDown()
                    source.lifecycle.removeObserver(this)
                }
            }
        }
        compose.runOnUiThread { compose.activity.lifecycle.addObserver(stopObserver) }
        val releaser = Thread {
            try {
                clipRetirementSignaled.set(inFlightClip.retiredLatch.await(5, TimeUnit.SECONDS))
            } finally {
                // Unblock readAt() on retirement or timeout because Android's MediaDataSource bridge holds the same lock across readAt() and close().
                inFlightAbortReads.set(true)
                inFlightHoldGate.countDown()
            }
        }.apply { isDaemon = true; start() }
        try {
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            releaser.join(5_000)
            assertFalse("Releaser thread timed out waiting for ON_STOP retirement", releaser.isAlive)
            assertTrue("Missing ON_STOP lifecycle dispatch during moveToState(CREATED)", onStopLifecycleStarted.await(0, TimeUnit.MILLISECONDS))
            assertTrue("Timed out waiting for ON_STOP to signal mid-prepare clip retirement", clipRetirementSignaled.get())
            assertTrue("Expected blocked MediaDataSource read to exit after ON_STOP", inFlightReadExited.await(5, TimeUnit.SECONDS))
            assertFalse("MediaDataSource hold gate timed out instead of being released after clip retirement", inFlightGateTimedOut.get())
            assertTrue("ON_STOP must retire clip while MediaDataSource read was still blocked", inFlightRetiredWhileBlocked.get())
            assertTrue("Native MediaPlayer.release() must close MediaDataSource during ON_STOP", inFlightClosedByTeardown.get())
            assertTrue("Mid-prepare clip must be marked retired on ON_STOP", inFlightClip.retired)
            assertFalse("Native prepareAsync must not complete into retired clip", inFlightClip.prepared)
            assertNull(host.current)
            assertNull(host.outgoing)
            assertMediaPlayerReleased("mid-prepare current", inFlightCurrentPlayer!!)
            assertMediaPlayerReleased("mid-prepare outgoing", inFlightOutgoingPlayer!!)
        } finally {
            inFlightAbortReads.set(true)
            inFlightHoldGate.countDown()
            compose.runOnUiThread { compose.activity.lifecycle.removeObserver(stopObserver) }
        }

        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitUntil(timeoutMillis = 10_000) {
            var ready = false
            compose.runOnUiThread {
                val active = host.current
                val player = active?.player
                ready = active != null && active.prepared && active.started && active.firstFrameRendered && player != null && player.isPlaying
            }
            ready
        }
    }

    @Test
    fun systemReducedMotionEnabledWhileStoppedIsHonoredSynchronouslyBeforeComposeFrame() {
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        val previousScale = runShell("settings get global animator_duration_scale")
        try {
            if (isReducedMotionEnabled(appContext)) {
                runShell("settings put global animator_duration_scale 1.0")
                compose.waitUntil(timeoutMillis = 5_000) { !isReducedMotionEnabled(appContext) }
            }
            val posterHolder = ClearablePosterHolder()
            var videoHost: WelcomeVideoHost? = null
            var surfaceColor = Color.Unspecified
            compose.setContent {
                MaterialTheme {
                    surfaceColor = MaterialTheme.colorScheme.surface
                    // Leave LocalReducedMotionOverride unset so production Settings.Global observation runs.
                    OnboardingWelcomeStoryContent(
                        surface = MaterialTheme.colorScheme.surface,
                        foreground = MaterialTheme.colorScheme.onBackground,
                        muted = MaterialTheme.colorScheme.onSurfaceVariant,
                        accent = MaterialTheme.colorScheme.primary,
                        posterHolder = posterHolder,
                        onHost = { videoHost = it },
                    )
                }
            }
            compose.waitUntil(timeoutMillis = 10_000) {
                var ready = false
                compose.runOnUiThread {
                    val host = videoHost
                    val active = host?.current
                    val player = active?.player
                    ready = host != null && host.playing && active != null && active.prepared && active.started && active.firstFrameRendered && player != null && player.isPlaying
                }
                ready
            }
            val host = videoHost!!
            // Subcase A: Reduce Motion enabled BEFORE ON_STOP must keep welcome poster static after stop/start.
            runShell("settings put global animator_duration_scale 0")
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithText("Play").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Play").assertIsDisplayed()
            compose.runOnIdle {
                assertFalse("Enabling Reduce Motion before ON_STOP must clear host.playing", host.playing)
            }
            awaitPlayerPaused(host)
            compose.runOnIdle {
                assertFalse("Active clip must pause when Reduce Motion turns on", host.current?.player?.isPlaying ?: true)
            }
            val readBeforeStopStart = observeNextOnStart { videoHost }
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            assertNull(host.current)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            val beforeStopStartSnap = readBeforeStopStart()
            assertNotNull(beforeStopStartSnap)
            assertFalse("Reduce Motion enabled before ON_STOP must keep host paused on ON_START", beforeStopStartSnap!!.playing)
            assertFalse("Reduce Motion enabled before ON_STOP must keep poster static (no MediaPlayer allocated)", beforeStopStartSnap.hasCurrentClip)
            compose.runOnIdle {
                assertFalse(host.playing)
                assertNull(host.current)
            }

            // Re-enable animations, let autoplay resume, then test Subcase B: setting changed WHILE STOPPED.
            runShell("settings put global animator_duration_scale 1.0")
            compose.waitUntil(timeoutMillis = 10_000) {
                var ready = false
                compose.runOnUiThread {
                    val active = host.current
                    val player = active?.player
                    ready = host.playing && active != null && active.prepared && active.started && active.firstFrameRendered && player != null && player.isPlaying
                }
                ready
            }
            val readOnStart = observeNextOnStart { videoHost }

            compose.mainClock.autoAdvance = false
            try {
                compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                assertFalse(host.playing)
                assertNull(host.current)

                runShell("settings put global animator_duration_scale 0")
                assertTrue("Expected Settings.Global animator scale to be 0 before ON_START", isReducedMotionEnabled(appContext))

                compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                val onStartSnapshot = readOnStart()
                assertNotNull("Expected ON_START observer to capture host state", onStartSnapshot)
                assertTrue(onStartSnapshot!!.activeForeground)
                assertFalse("Synchronous ON_START must honor live system Reduce Motion before Compose frame", onStartSnapshot.playing)
                assertFalse("System Reduce Motion active on ON_START must not allocate a MediaPlayer clip", onStartSnapshot.hasCurrentClip)
                compose.runOnUiThread {
                    assertFalse("Host must remain paused after RESUMED/AndroidView.update before Compose frame", host.playing)
                    assertFalse("Host animate flag must update to false synchronously", host.animate)
                    assertNull("Host must not allocate or start a video clip before Compose frame", host.current)
                }
                // Compose has not recomposed "Pause" -> "Play" yet because mainClock.autoAdvance is false.
                compose.onNodeWithText("Pause").assertExists()
            } finally {
                compose.mainClock.autoAdvance = true
            }

            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithText("Play").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Play").assertIsDisplayed()
            compose.waitUntil(timeoutMillis = 10_000) { posterHolder.snapshot() != null }
            compose.waitForIdle()
            assertPosterCanvasRenderedNonBackgroundPixels(surfaceColor)
            compose.runOnIdle {
                assertFalse(host.playing)
                assertNull(host.current)
            }

            // Re-enable animations, manually Pause, then tap Play right as system Reduce Motion turns back on:
            // fresh Play must stay playing once Compose's LaunchedEffect(reduced) settles.
            runShell("settings put global animator_duration_scale 1.0")
            compose.waitUntil(timeoutMillis = 10_000) {
                var ready = false
                compose.runOnUiThread {
                    val active = host.current
                    val player = active?.player
                    ready = !isReducedMotionEnabled(appContext) && host.playing && active != null && active.prepared && active.started && active.firstFrameRendered && player != null && player.isPlaying
                }
                ready
            }
            compose.onNodeWithText("Pause").performClick()
            compose.onNodeWithText("Play").assertIsDisplayed()
            compose.mainClock.autoAdvance = false
            try {
                runShell("settings put global animator_duration_scale 0")
                compose.waitUntil(timeoutMillis = 5_000) { isReducedMotionEnabled(appContext) }
                compose.onNodeWithText("Play").performClick()
                compose.runOnUiThread {
                    assertTrue("Play tapped while Reduce Motion effect is pending must start host immediately", host.playing)
                }
                // Compose has not settled LaunchedEffect(reduced) yet while mainClock.autoAdvance is false.
                compose.onNodeWithText("Play").assertExists()
            } finally {
                compose.mainClock.autoAdvance = true
            }
            compose.waitForIdle()
            compose.onNodeWithText("Pause").assertIsDisplayed()
            compose.runOnIdle {
                assertTrue("Fresh Play tapped before LaunchedEffect(reduced) settled must stay playing", host.playing)
            }

            // Also verify tapping Pause while button shows "Pause" as Reduce Motion turns on pauses rather than inverting to Play.
            compose.mainClock.autoAdvance = false
            try {
                runShell("settings put global animator_duration_scale 1.0")
                compose.waitUntil(timeoutMillis = 5_000) { !isReducedMotionEnabled(appContext) }
            } finally {
                compose.mainClock.autoAdvance = true
            }
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithText("Pause").fetchSemanticsNodes().isNotEmpty()
            }
            compose.mainClock.autoAdvance = false
            try {
                runShell("settings put global animator_duration_scale 0")
                compose.waitUntil(timeoutMillis = 5_000) { isReducedMotionEnabled(appContext) }
                // Button still advertises "Pause"; tapping it must pause rather than inverting live reduced=true into Play.
                compose.onNodeWithText("Pause").assertExists().performClick()
                compose.runOnUiThread {
                    assertFalse("Tapping Pause as Reduce Motion turns on must pause host synchronously", host.playing)
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
            compose.waitForIdle()
            compose.onNodeWithText("Play").assertIsDisplayed()
            compose.runOnIdle {
                assertFalse("Tapping Pause before Reduce Motion recomposed must remain paused", host.playing)
            }
        } finally {
            restoreAnimatorScale(previousScale)
        }
    }

    @Test
    fun welcomeClipPausedNearEndRestoresVisibleFrameAcrossStopStart() = withNormalizedAnimatorScale {
        val posterHolder = ClearablePosterHolder()
        var videoHost: WelcomeVideoHost? = null
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalReducedMotionOverride provides false) {
                    OnboardingWelcomeStoryContent(
                        surface = MaterialTheme.colorScheme.surface,
                        foreground = MaterialTheme.colorScheme.onBackground,
                        muted = MaterialTheme.colorScheme.onSurfaceVariant,
                        accent = MaterialTheme.colorScheme.primary,
                        posterHolder = posterHolder,
                        onHost = { videoHost = it },
                    )
                }
            }
        }

        compose.waitUntil(timeoutMillis = 10_000) {
            var ready = false
            compose.runOnUiThread {
                val active = videoHost?.current
                ready = videoHost != null && active != null && active.prepared && active.firstFrameRendered
            }
            ready
        }
        val host = videoHost!!
        compose.onNodeWithText("Pause").performClick()

        // Wait on the paused clip itself before capturing its scene/duration and seeking near its end.
        var pausedScene = -1
        var clipDurationMs = 0
        compose.waitUntil(timeoutMillis = 10_000) {
            var ready = false
            compose.runOnUiThread {
                val active = host.current
                val player = active?.player
                if (!host.playing && active != null && active.prepared && active.firstFrameRendered && player != null) {
                    val dur = player.duration
                    if (dur > 1_000) {
                        ready = true
                    }
                }
            }
            ready
        }
        val seekNearEndDone = CountDownLatch(1)
        var nearEndPosMs = 0
        compose.runOnUiThread {
            pausedScene = host.index
            val player = host.current!!.player!!
            clipDurationMs = player.duration
            val target = (clipDurationMs - 1).coerceAtLeast(1)
            player.setOnSeekCompleteListener { seekNearEndDone.countDown() }
            player.seekTo(target.toLong(), MediaPlayer.SEEK_CLOSEST)
        }
        assertTrue("Expected near-end seek to complete", seekNearEndDone.await(5, TimeUnit.SECONDS))
        compose.runOnUiThread {
            val player = host.current!!.player!!
            nearEndPosMs = player.currentPosition
            assertTrue("Expected paused position near end (> dur - 300), got $nearEndPosMs / $clipDurationMs", nearEndPosMs >= clipDurationMs - 300)
        }

        val readOnStart = observeNextOnStart { videoHost }
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        assertNull(host.current)
        assertTrue("Expected near-end savedPositionMs >= ${nearEndPosMs - 100}", host.savedPositionMs >= nearEndPosMs - 100)

        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        val snap = readOnStart()
        assertNotNull(snap)
        assertFalse("Near-end paused clip must remain paused synchronously on ON_START", snap!!.playing)
        assertTrue("Near-end paused clip must re-prepare on ON_START", snap.hasCurrentClip)

        compose.waitUntil(timeoutMillis = 10_000) {
            var ready = false
            compose.runOnUiThread {
                val clip = host.current
                ready = clip != null && clip.prepared && clip.seekCompleted && clip.firstFrameRendered && clip.view.alpha >= 0.99f
            }
            ready
        }
        awaitPlayerPaused(host)
        compose.runOnIdle {
            val restored = host.current!!
            assertEquals("Expected same paused scene $pausedScene after ON_STOP -> ON_START", pausedScene, host.index)
            assertFalse("Restored near-end paused clip must not be playing", host.playing)
            assertFalse("Restored near-end MediaPlayer must stay paused", restored.player?.isPlaying ?: true)
            assertEquals("Restored paused frame must be visible (alpha 1f)", 1f, restored.view.alpha, 0.01f)
            assertTextureViewHasRenderedNonSolidFrame(restored.view)
            val restoredPos = restored.player?.currentPosition ?: 0
            assertTrue(
                "Expected restored near-end frame near $nearEndPosMs (not rewound to 0 ms), got $restoredPos / $clipDurationMs",
                restoredPos in (nearEndPosMs - 350)..clipDurationMs,
            )
        }
    }

    @Test
    fun animatedDemoFallbackWallDrawsWithoutIconsAndMotionEnabledStopStartReloadsIcons() = withLauncherIconFixture {
        var bgColor = Color.Unspecified
        val showFallbackOnly = mutableStateOf(true)
        val fixtureWall = ClearableIconWall()
        val fixtureColor = fixtureIconColor
        val fixtureBitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFF00E57A.toInt())
        }.asImageBitmap()
        val readiness = AppReadiness(
            speechModelReady = true,
            speechEnginesReady = setOf(SpeechEngine.PARAKEET),
            polishModelReady = true,
            onboardingPolishModelReady = true,
        )
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                MaterialTheme {
                    val palette = onboardingDemoPalette(isSystemInDarkTheme())
                    bgColor = palette.background
                    if (showFallbackOnly.value) {
                        val wallVersion by fixtureWall.wallVersion.collectAsState()
                        OnboardingDemo(
                            iconWall = fixtureWall,
                            wallVersion = wallVersion,
                            look = BubbleLook.DEFAULT,
                            palette = palette,
                            onFinished = {},
                        )
                    } else {
                        CompositionLocalProvider(LocalReducedMotionOverride provides false) {
                            OnboardingScreen(
                                step = OnboardingStage.DEMO.ordinal,
                                readiness = readiness.copy(microphoneGranted = true),
                                autoPaste = AutoPasteAvailability.LIVE,
                                onStepChange = {},
                                onAdvance = { _, _ -> },
                                onDismiss = {},
                                onRequestMicrophone = {},
                                onRequestNotifications = {},
                                onOpenAccessibility = {},
                                onComplete = {},
                            )
                        }
                    }
                }
            }

            // Capture empty fallback baseline at t=500ms (matching animated AppsScene position), then verify fixture cycle.
            compose.mainClock.advanceTimeBy(500L)
            compose.waitForIdle()
            assertIconWallRenderedNonUniformPixels(bgColor, minDistinctColors = 2)
            assertIconWallContainsColor(fixtureColor, present = false)
            val fallbackBaseline = sampleOverlayFreeIconWallPixels()

            fixtureWall.set(listOf(fixtureBitmap))
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertIconWallContainsColor(fixtureColor, present = true)

            fixtureWall.clear()
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertIconWallContainsColor(fixtureColor, present = false)

            fixtureWall.set(listOf(fixtureBitmap))
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertIconWallContainsColor(fixtureColor, present = true)
            fixtureWall.clear()

            // Motion-enabled OnboardingScreen clears icons on ON_STOP and reloads real icons before advancing past Apps.
            compose.runOnIdle { showFallbackOnly.value = false }
            compose.mainClock.advanceTimeBy(500L)
            val model = ViewModelProvider(compose.activity)[OnboardingViewModel::class.java]
            compose.waitUntil(timeoutMillis = 10_000) { model.iconWall.snapshot().isNotEmpty() }
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithText("99+ apps. One button.").assertIsDisplayed()
            val weakIcons = verifyAnimatedIconsRenderedAndCaptureWeak(model, fallbackBaseline)
            val loadRequestsBeforeAppsStop = model.demoIconLoadRequests

            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            compose.runOnIdle {
                assertTrue("Animated demo iconWall must clear on ON_STOP", model.iconWall.snapshot().isEmpty())
            }
            awaitCollectionWithCanary(weakIcons)

            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.mainClock.advanceTimeBy(500L)
            compose.waitUntil(timeoutMillis = 10_000) { model.iconWall.snapshot().isNotEmpty() }
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithText("99+ apps. One button.").assertIsDisplayed()
            assertTrue("ON_START inside Apps scene must request icon reload", model.demoIconLoadRequests > loadRequestsBeforeAppsStop)
            assertIconWallRenderedLoadedIcons(model.iconWall.snapshot(), fallbackBaseline)

            // Advance past the 4-second Apps scene: icons release and resuming in later scenes must never request an icon load.
            repeat(45) { compose.mainClock.advanceTimeBy(100L) }
            compose.waitUntil(timeoutMillis = 10_000) { model.iconWall.snapshot().isEmpty() }
            val loadRequestsBeforeBubbleStop = model.demoIconLoadRequests
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            assertTrue(model.iconWall.snapshot().isEmpty())
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.mainClock.advanceTimeBy(200L)
            compose.waitForIdle()
            assertEquals("Resuming demo after Apps scene must never call loadDemoIcons()", loadRequestsBeforeBubbleStop, model.demoIconLoadRequests)
            assertTrue("Resuming demo after Apps scene must keep iconWall empty", model.iconWall.snapshot().isEmpty())
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun welcomePosterFallbackDrawsWhileAsyncDecodeReloadsAfterStopStart() {
        val posterHolder = ClearablePosterHolder()
        var videoHost: WelcomeVideoHost? = null
        var surfaceColor = Color.Unspecified
        val reloadGateRef = AtomicReference<CountDownLatch?>(null)
        val boundsHoldEnteredRef = AtomicReference<CountDownLatch?>(null)
        val boundsHoldReleaseRef = AtomicReference<CountDownLatch?>(null)
        val boundsDecodeSettledRef = AtomicReference<CountDownLatch?>(null)
        val reloadTimedOut = AtomicBoolean(false)
        val boundsHoldTimedOut = AtomicBoolean(false)
        val boundsHoldOpens = AtomicInteger(0)
        val holdOnOpenNumber = AtomicInteger(1)
        val countPixelDecodes = AtomicBoolean(false)
        val pixelDecodeAllocations = AtomicInteger(0)
        compose.setContent {
            MaterialTheme {
                surfaceColor = MaterialTheme.colorScheme.surface
                CompositionLocalProvider(LocalReducedMotionOverride provides true) {
                    OnboardingWelcomeStoryContent(
                        surface = MaterialTheme.colorScheme.surface,
                        foreground = MaterialTheme.colorScheme.onBackground,
                        muted = MaterialTheme.colorScheme.onSurfaceVariant,
                        accent = MaterialTheme.colorScheme.primary,
                        posterHolder = posterHolder,
                        openPosterAsset = { ctx, path ->
                            reloadGateRef.get()?.let { gate ->
                                if (!gate.await(15, TimeUnit.SECONDS)) {
                                    reloadTimedOut.set(true)
                                    throw IllegalStateException("Timed out waiting for reload gate")
                                }
                            }
                            val entered = boundsHoldEnteredRef.get()
                            if (entered != null) {
                                val openCount = boundsHoldOpens.incrementAndGet()
                                if (openCount == holdOnOpenNumber.get()) {
                                    entered.countDown()
                                    boundsHoldReleaseRef.get()?.let { gate ->
                                        if (!gate.await(15, TimeUnit.SECONDS)) {
                                            boundsHoldTimedOut.set(true)
                                            throw IllegalStateException("Timed out waiting for bounds-hold gate")
                                        }
                                    }
                                }
                            }
                            ctx.assets.open(path)
                        },
                        decodePosterStream = { stream, opts ->
                            if (countPixelDecodes.get() && !opts.inJustDecodeBounds) {
                                pixelDecodeAllocations.incrementAndGet()
                            }
                            BitmapFactory.decodeStream(stream, null, opts)
                        },
                        onPosterDecodeSettled = { boundsDecodeSettledRef.get()?.countDown() },
                        onHost = { videoHost = it },
                    )
                }
            }
        }

        try {
            compose.waitUntil(timeoutMillis = 10_000) { posterHolder.snapshot() != null && videoHost != null }
            compose.waitForIdle()
            assertPosterCanvasRenderedNonBackgroundPixels(surfaceColor, minDistinctColors = 11)

            // Hold async decode across ON_START so Reduce Motion posterCanvas must draw its lightweight fallback.
            val reloadGate = CountDownLatch(1)
            reloadGateRef.set(reloadGate)
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            assertNull(posterHolder.snapshot())

            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitForIdle()
            assertNull(videoHost!!.current)
            assertNull(posterHolder.snapshot())
            assertPosterCanvasRenderedNonBackgroundPixels(surfaceColor, minDistinctColors = 2)
            assertFalse("Reload gate expired before fallback assertion completed", reloadTimedOut.get())

            // Unblock IO decode and confirm the full RGB_565 poster replaces the fallback.
            reloadGateRef.set(null)
            reloadGate.countDown()
            compose.waitUntil(timeoutMillis = 10_000) { posterHolder.snapshot() != null }
            compose.waitForIdle()
            assertPosterCanvasRenderedNonBackgroundPixels(surfaceColor, minDistinctColors = 11)

            // Hold bounds pass across ON_STOP: pixel-decode pass #2 must never open a stream or allocate a Bitmap.
            val boundsEntered = CountDownLatch(1)
            val boundsRelease = CountDownLatch(1)
            val boundsSettled = CountDownLatch(1)
            boundsHoldOpens.set(0)
            boundsHoldEnteredRef.set(boundsEntered)
            boundsHoldReleaseRef.set(boundsRelease)
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            boundsDecodeSettledRef.set(boundsSettled)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(timeoutMillis = 5_000) { boundsEntered.count == 0L }
            assertTrue("Expected decode bounds pass to begin on ON_START", boundsEntered.count == 0L)
            assertFalse("Bounds-hold gate expired before ON_STOP", boundsHoldTimedOut.get())
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            boundsHoldReleaseRef.set(null)
            boundsRelease.countDown()
            assertTrue("Expected Dispatchers.IO decode worker to finish after ON_STOP", boundsSettled.await(5, TimeUnit.SECONDS))
            compose.waitForIdle()
            assertFalse("Bounds-hold gate timed out", boundsHoldTimedOut.get())
            assertEquals("Pixel decode pass must not open stream after ON_STOP during bounds pass", 1, boundsHoldOpens.get())
            assertNull("Stopped decode must not publish a poster bitmap", posterHolder.snapshot())

            // Hold second stream open across ON_STOP: pixel decode must be skipped inside use{} with zero Bitmap allocations.
            val pass2Entered = CountDownLatch(1)
            val pass2Release = CountDownLatch(1)
            val pass2Settled = CountDownLatch(1)
            holdOnOpenNumber.set(2)
            boundsHoldOpens.set(0)
            pixelDecodeAllocations.set(0)
            countPixelDecodes.set(true)
            boundsHoldEnteredRef.set(pass2Entered)
            boundsHoldReleaseRef.set(pass2Release)
            boundsDecodeSettledRef.set(pass2Settled)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(timeoutMillis = 5_000) { pass2Entered.count == 0L }
            assertTrue("Expected pass #2 stream open to begin on ON_START", pass2Entered.count == 0L)
            assertFalse("Pass #2 hold gate expired before ON_STOP", boundsHoldTimedOut.get())
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            boundsHoldReleaseRef.set(null)
            pass2Release.countDown()
            assertTrue("Expected Dispatchers.IO decode worker to finish after pass #2 ON_STOP", pass2Settled.await(5, TimeUnit.SECONDS))
            compose.waitForIdle()
            assertFalse("Pass #2 hold gate timed out", boundsHoldTimedOut.get())
            assertEquals("Expected both bounds pass and second stream open before ON_STOP", 2, boundsHoldOpens.get())
            assertEquals("ON_STOP during second stream open must skip pixel decoding without allocating a Bitmap", 0, pixelDecodeAllocations.get())
            assertNull("Stopped pass #2 decode must not publish a poster bitmap", posterHolder.snapshot())
        } finally {
            reloadGateRef.getAndSet(null)?.countDown()
            boundsHoldReleaseRef.getAndSet(null)?.countDown()
        }
    }

    @Test
    fun welcomeStoryRecreationPreservesRestoredSlideIntoWelcomeVideoHost() {
        val restorationTester = StateRestorationTester(compose)
        val posterHolder = ClearablePosterHolder()
        var currentHost: WelcomeVideoHost? = null
        val preparedResIds = mutableListOf<Int>()
        restorationTester.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalReducedMotionOverride provides true) {
                    OnboardingWelcomeStoryContent(
                        surface = MaterialTheme.colorScheme.surface,
                        foreground = MaterialTheme.colorScheme.onBackground,
                        muted = MaterialTheme.colorScheme.onSurfaceVariant,
                        accent = MaterialTheme.colorScheme.primary,
                        posterHolder = posterHolder,
                        prepareMedia = { _, _, videoRes, onPrepared ->
                            preparedResIds += videoRes
                            onPrepared()
                        },
                        onHost = { currentHost = it },
                    )
                }
            }
        }

        compose.waitUntil(timeoutMillis = 10_000) { currentHost != null }
        compose.onNodeWithContentDescription("Slide 2 of 4: Offline. Still ready.").performClick()
        compose.waitForIdle()
        assertEquals(1, currentHost!!.index)

        currentHost = null
        restorationTester.emulateSavedInstanceStateRestore()
        compose.waitUntil(timeoutMillis = 10_000) { currentHost != null }
        compose.waitForIdle()

        assertEquals(1, currentHost!!.index)
        compose.onNodeWithText("Offline. Still ready.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Slide 2 of 4: Offline. Still ready.")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))

        compose.onNodeWithText("Play").performClick()
        compose.waitForIdle()
        assertEquals(1, currentHost!!.index)
        assertEquals(listOf(com.envi.wispr.R.raw.onboarding_offline), preparedResIds)
    }
}
