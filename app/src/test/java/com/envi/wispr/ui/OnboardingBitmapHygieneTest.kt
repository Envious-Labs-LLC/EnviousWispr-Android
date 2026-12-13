package com.envi.wispr.ui

import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpace
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File

/**
 * Product Outcome & Drift Guard (testing-philosophy.md):
 * - Product Outcome: when icon cancellation, poster downsampling/RGB_565, or WelcomeVideoHost
 *   background release/re-prepare fails, the user keeps ~18 MB of launcher bitmaps pinned after
 *   leaving DEMO or sees black/frozen welcome video after switching apps.
 * - Drift Guard: OnboardingScreen, OnboardingDemo, OnboardingViewModel, and OnboardingWelcomeStory
 *   wire LifecycleStartEffect(needsDemoIcons), ClearableIconWall, ClearablePosterHolder (Canvas),
 *   rememberUpdatedState(paused), and synchronous ON_STOP cleanup without Compose bitmap retention.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OnboardingBitmapHygieneTest {

    private fun stubImageBitmap(size: Int = 4): ImageBitmap = object : ImageBitmap {
        override val width: Int = size
        override val height: Int = size
        override val colorSpace: ColorSpace = ColorSpaces.Srgb
        override val config: ImageBitmapConfig = ImageBitmapConfig.Argb8888
        override val hasAlpha: Boolean = true
        override fun readPixels(
            buffer: IntArray,
            startX: Int,
            startY: Int,
            width: Int,
            height: Int,
            bufferOffset: Int,
            stride: Int,
        ) = Unit
        override fun prepareToDraw() = Unit
    }

    @Test
    fun clearDemoIconsCancelsInFlightLoadPreventsRepopulationAndAllowsCleanReload() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val wall = ClearableIconWall()
        val flow = MutableStateFlow<List<ImageBitmap>>(emptyList())
        val firstGate = CompletableDeferred<Unit>()
        val secondBatch = listOf(stubImageBitmap(4), stubImageBitmap(4))
        var calls = 0
        var firstFetchCancelled = false

        val loader = DemoIconLoader(
            scope = scope,
            iconWall = wall,
            iconsFlow = flow,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
        ) {
            calls++
            if (calls == 1) {
                try {
                    firstGate.await()
                    listOf(stubImageBitmap(8))
                } catch (cancelled: CancellationException) {
                    firstFetchCancelled = true
                    throw cancelled
                }
            } else {
                secondBatch
            }
        }

        loader.load()
        // Single-flight guard: a second load while active must not start another fetch.
        loader.load()
        scope.testScheduler.runCurrent()
        assertEquals(1, calls)
        assertEquals(2, loader.loadRequests)

        // Clearing while IO is mid-flight cancels the fetch coroutine itself (even with gate kept closed).
        loader.clear()
        scope.advanceUntilIdle()
        assertTrue("Expected clear() to cancel the in-flight fetch coroutine", firstFetchCancelled)
        assertTrue(wall.snapshot().isEmpty())
        assertTrue(flow.value.isEmpty())

        // Re-entering PERMISSIONS/DEMO after clear() loads cleanly (no stuck loading flag).
        loader.load()
        scope.advanceUntilIdle()
        assertEquals(2, calls)
        assertEquals(secondBatch, wall.snapshot())
        assertEquals(secondBatch, flow.value)
        val versionAfterLoad = wall.wallVersion.value

        loader.clear()
        assertTrue(wall.snapshot().isEmpty())
        assertTrue(flow.value.isEmpty())
        assertTrue(wall.wallVersion.value > versionAfterLoad)
    }

    @Test
    fun demoIconLoaderIgnoresLateCommitEvenIfFetchIgnoredCancellationAndRecoversAfterError() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val wall = ClearableIconWall()
        val flow = MutableStateFlow<List<ImageBitmap>>(emptyList())
        var attempt = 0
        val staleList = listOf(stubImageBitmap(2))
        val goodList = listOf(stubImageBitmap(6))

        lateinit var loader: DemoIconLoader
        loader = DemoIconLoader(
            scope = scope,
            iconWall = wall,
            iconsFlow = flow,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
        ) {
            attempt++
            when (attempt) {
                1 -> {
                    // Simulate clear() racing right before IO returns without throwing CancellationException.
                    loader.clear()
                    staleList
                }
                2 -> error("transient pm failure")
                else -> goodList
            }
        }

        loader.load()
        scope.advanceUntilIdle()
        assertTrue("late completion after clear must never repopulate wall", wall.snapshot().isEmpty())
        assertTrue(flow.value.isEmpty())

        loader.load()
        scope.advanceUntilIdle()
        assertTrue(wall.snapshot().isEmpty())

        // Error must clear active job so a retry succeeds.
        loader.load()
        scope.advanceUntilIdle()
        assertEquals(goodList, wall.snapshot())
    }

    @Test
    fun decodeLauncherIconBitmapsSkipsRasterizationWhenCancelledDuringIconLookup() = runTest {
        var rasterizeCalls = 0
        val dummyDrawable = object : android.graphics.drawable.Drawable() {
            override fun draw(canvas: android.graphics.Canvas) = Unit
            override fun setAlpha(alpha: Int) = Unit
            override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit
            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = android.graphics.PixelFormat.OPAQUE
        }
        lateinit var job: Job
        job = launch {
            decodeLauncherIconBitmaps(
                entries = listOf("a"),
                loadDrawable = {
                    job.cancel()
                    dummyDrawable
                },
                rasterize = {
                    rasterizeCalls++
                    stubImageBitmap()
                },
            )
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(0, rasterizeCalls)
    }

    @Test
    fun clearablePosterHolderClearsSynchronouslyAndTracksVersion() {
        val holder = ClearablePosterHolder()
        assertNull(holder.snapshot())
        val initialVersion = holder.posterVersion

        val fakeBitmap = Bitmap::class.java.getDeclaredConstructor().also { it.isAccessible = true }.newInstance()
        holder.set(fakeBitmap)
        assertSame(fakeBitmap, holder.snapshot())
        val loadedVersion = holder.posterVersion
        assertTrue(loadedVersion > initialVersion)

        holder.clear()
        assertNull(holder.snapshot())
        assertTrue(holder.posterVersion > loadedVersion)

        val clearedVersion = holder.posterVersion
        holder.clear()
        assertEquals(clearedVersion, holder.posterVersion)
    }

    @Test
    fun calculatePosterInSampleSizeDownsamplesLargePostersForPhoneContainers() {
        // 1280x720 welcome posters on typical phone containers:
        assertEquals(1, calculatePosterInSampleSize(1280, 720, 1080, 608))
        assertEquals(2, calculatePosterInSampleSize(1280, 720, 640, 360))
        assertEquals(4, calculatePosterInSampleSize(1280, 720, 300, 169))
        assertEquals(8, calculatePosterInSampleSize(1280, 720, 160, 90))
        // Invalid dimensions fall back safely to 1.
        assertEquals(1, calculatePosterInSampleSize(0, 720, 300, 169))
        assertEquals(1, calculatePosterInSampleSize(1280, 720, 0, 169))
        assertEquals(1, calculatePosterInSampleSize(1280, 720, 300, -1))
    }

    @Test
    fun decodeWelcomePosterRejectsZeroContainerBoundsWithoutOpeningStream() {
        var opened = false
        val result = decodeWelcomePoster(
            openStream = {
                opened = true
                ByteArrayInputStream(ByteArray(0))
            },
            reqWidth = 0,
            reqHeight = 180,
        )
        assertNull(result)
        assertFalse(opened)
    }

    @Test
    fun decodeWelcomePosterStopsBeforeSecondStreamWhenCancelledAfterBoundsPass() {
        var openCount = 0
        var active = true
        val result = decodeWelcomePoster(
            openStream = {
                openCount++
                ByteArrayInputStream(ByteArray(0))
            },
            reqWidth = 300,
            reqHeight = 169,
            isDecodeActive = { active },
            decodeStream = { _, opts ->
                if (opts.inJustDecodeBounds) {
                    opts.outWidth = 1280
                    opts.outHeight = 720
                    active = false
                }
                null
            },
        )
        assertNull(result)
        assertEquals(1, openCount)
    }

    @Test
    fun decodeWelcomePosterSkipsPixelDecodeWhenDeactivatedInsideSecondStreamOpen() {
        var openCount = 0
        var pixelDecodeCalls = 0
        var active = true
        val result = decodeWelcomePoster(
            openStream = {
                openCount++
                if (openCount == 2) {
                    active = false
                }
                ByteArrayInputStream(ByteArray(0))
            },
            reqWidth = 300,
            reqHeight = 169,
            isDecodeActive = { active },
            decodeStream = { _, opts ->
                if (opts.inJustDecodeBounds) {
                    opts.outWidth = 1280
                    opts.outHeight = 720
                } else {
                    pixelDecodeCalls++
                }
                null
            },
        )
        assertNull(result)
        assertEquals(2, openCount)
        assertEquals(0, pixelDecodeCalls)
    }

    @Test
    fun welcomeVideoHostEnforcesStoppedGuardIdempotentReleaseAndCallbackInvalidation() {
        val scenes = mutableListOf<Int>()
        val testContext = object : ContextWrapper(null) {
            override fun getPackageName(): String = "com.envi.wispr"
        }
        val host = WelcomeVideoHost(testContext, animate = true, prepareMedia = { _, _, _, _ -> }) { scenes += it }

        // Stopped select() guard: must not allocate a clip while !activeForeground.
        host.select(2)
        assertNull(host.current)
        assertTrue(scenes.isEmpty())

        // Initial paused/reduce-motion entry keeps the poster static (zero clip allocation until playback or scene selection).
        host.updatePlayback(foregrounded = true, paused = true)
        assertTrue(host.activeForeground)
        assertFalse(host.playing)
        assertNull(host.current)

        // Foreground start creates clip 0.

        // Foreground start creates clip 0.
        host.updatePlayback(foregrounded = true, paused = false)
        assertTrue(host.activeForeground)
        assertTrue(host.playing)
        val clip0 = host.current
        assertNotNull(clip0)
        assertFalse(clip0!!.retired)

        // Prepare surface for clip 0.
        clip0.surfaceListener!!.onSurfaceTextureAvailable(SurfaceTexture(0), 640, 360)
        val player0 = clip0.player
        assertNotNull(player0)
        assertNotNull(clip0.surface)

        // Mismatched player identity must not mark clip prepared.
        host.onClipPrepared(clip0, MediaPlayer())
        assertFalse(clip0.prepared)
        // Pausing a clip that has not started yet must not fail or enter invalid MediaPlayer state.
        host.updatePlayback(foregrounded = true, paused = true)
        assertFalse(host.failed)
        assertFalse(clip0.started)
        host.updatePlayback(foregrounded = true, paused = false)
        host.onClipPrepared(clip0, player0!!)
        assertTrue(clip0.prepared)
        assertTrue(clip0.started)

        // Backgrounding while playing preserves savedPositionMs across ON_STOP -> ON_START (not wiped by resetPosition).
        host.updatePlayback(foregrounded = false, paused = false)
        assertNull(host.current)
        // Simulate a non-zero position saved before ON_STOP, then resume while playing = true.
        val posField = WelcomeVideoHost::class.java.getDeclaredField("savedPositionMs").apply { isAccessible = true }
        posField.setInt(host, 1234)
        host.updatePlayback(foregrounded = true, paused = false)
        assertEquals(1234, host.savedPositionMs)
        val resumedClip0 = host.current!!
        resumedClip0.surfaceListener!!.onSurfaceTextureAvailable(SurfaceTexture(0), 640, 360)
        host.onClipPrepared(resumedClip0, resumedClip0.player!!)
        assertEquals(0, host.savedPositionMs)
        assertTrue(resumedClip0.started)

        // Selecting scene 1 retains clip as outgoing and creates clip 1 as current.
        host.select(1)
        val clip1 = host.current
        assertNotNull(clip1)
        assertSame(resumedClip0, host.outgoing)
        assertEquals(1, host.index)

        // Stale resumedClip0 callbacks are ignored while clip1 is current.
        host.onClipCompletion(resumedClip0, resumedClip0.player!!)
        assertFalse(host.ended)

        // ON_STOP (foregrounded = false) retires BOTH current and outgoing, clears refs, preserves index, keeps released=false.
        host.updatePlayback(foregrounded = false, paused = false)
        assertFalse(host.activeForeground)
        assertFalse(host.playing)
        assertFalse(host.released)
        assertEquals(1, host.index)
        assertNull(host.current)
        assertNull(host.outgoing)
        assertTrue(resumedClip0.retired)
        assertTrue(clip1!!.retired)
        assertNull(clip0.player)
        assertNull(clip0.surface)
        assertNull(clip1.player)
        assertNull(clip1.surface)

        // Retired clip callbacks (error / info / completion / surface available) are ignored.
        host.onClipError(clip1, MediaPlayer())
        assertFalse(host.failed)
        host.onClipSurfaceAvailable(clip1, 1, SurfaceTexture(0))
        assertNull(clip1.player)

        // ON_START while paused re-prepares scene 1 in paused state without releasing=true, and reveals frame on surface update after seek.
        host.updatePlayback(foregrounded = true, paused = true)
        assertTrue(host.activeForeground)
        assertFalse(host.playing)
        assertEquals(1, host.index)
        val clip2 = host.current
        assertNotNull(clip2)
        assertFalse(clip2!!.retired)
        clip2.surfaceListener!!.onSurfaceTextureAvailable(SurfaceTexture(0), 640, 360)
        host.onClipPrepared(clip2, clip2.player!!)
        // Case 1: Seek completion arrives BEFORE a nonzero changed frame arrives -> must NOT reveal yet (including 0L or unchanged preSeekTimestampNs).
        val preSeekField = WelcomeVideoHost.Clip::class.java.getDeclaredField("preSeekTimestampNs").apply { isAccessible = true }
        preSeekField.setLong(clip2, 500_000L)
        host.onClipSeekComplete(clip2, clip2.player!!)
        assertTrue(clip2.seekCompleted)
        assertFalse(clip2.firstFrameRendered)
        host.onClipSurfaceUpdated(clip2, 0L)
        assertFalse(clip2.firstFrameRendered)
        host.onClipSurfaceUpdated(clip2, 500_000L)
        assertFalse(clip2.firstFrameRendered)
        // Once a nonzero changed video frame arrives after seek completion, clip primes-pause and reveals.
        host.onClipSurfaceUpdated(clip2, 2_000_000L)
        assertTrue(clip2.firstFrameRendered)
        assertFalse(clip2.pauseOnFirstFrame)
        assertFalse(host.playing)

        // Case 2: Surface update OR MEDIA_INFO_VIDEO_RENDERING_START arrives BEFORE seek completion -> must NOT reveal until seek completion confirms.
        host.select(2)
        assertEquals(0, host.savedPositionMs)
        val clip3 = host.current!!
        clip3.surfaceListener!!.onSurfaceTextureAvailable(SurfaceTexture(0), 640, 360)
        host.onClipPrepared(clip3, clip3.player!!)
        host.onClipInfo(clip3, clip3.player!!, MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START)
        assertFalse(clip3.firstFrameRendered)
        host.onClipSurfaceUpdated(clip3, 3_000_000L)
        assertFalse(clip3.firstFrameRendered)
        host.onClipSeekComplete(clip3, clip3.player!!)
        assertTrue(clip3.firstFrameRendered)

        // Surface destruction on clip3 retires it idempotently, clears host.current, and schedules detached child removal.
        assertTrue(clip3.surfaceListener!!.onSurfaceTextureDestroyed(SurfaceTexture(0)))
        assertTrue(clip3.retired)
        assertNull(host.current)
        assertTrue(host.onClipSurfaceDestroyed(clip3))

        // Reduce Motion pause (animate=false, explicitPause=false) keeps poster static across stop/start,
        // whereas explicit Pause (explicitPause=true) restores a paused frame across stop/start.
        host.updatePlayback(foregrounded = true, paused = false)
        assertNotNull(host.current)
        host.animate = false
        host.explicitPause = false
        host.updatePlayback(foregrounded = true, paused = true)
        host.updatePlayback(foregrounded = false, paused = true)
        assertNull(host.current)
        host.updatePlayback(foregrounded = true, paused = true)
        assertNull(host.current)
        // Scene dot switch in default Reduce Motion poster state updates scene index without allocating a clip.
        val sceneCountBefore = scenes.size
        host.select(2)
        assertEquals(2, host.index)
        assertEquals(sceneCountBefore + 1, scenes.size)
        assertNull(host.current)

        // If playback fails while Reduce Motion user wanted Play, tapping a scene dot retries video playback.
        host.updatePlayback(foregrounded = true, paused = false)
        val failingClip = host.current!!
        failingClip.surfaceListener!!.onSurfaceTextureAvailable(SurfaceTexture(0), 640, 360)
        host.onClipError(failingClip, failingClip.player!!)
        assertTrue(host.failed)
        assertFalse(host.playing)
        assertNull(host.current)
        host.select(1)
        assertFalse(host.failed)
        assertTrue(host.playing)
        assertEquals(1, host.index)
        assertNotNull(host.current)

        host.explicitPause = false
        host.updatePlayback(foregrounded = true, paused = false)
        assertNotNull(host.current)
        host.explicitPause = true
        host.updatePlayback(foregrounded = true, paused = true)
        host.updatePlayback(foregrounded = false, paused = true)
        assertNull(host.current)
        val savedNearEndField = WelcomeVideoHost::class.java.getDeclaredField("savedPositionMs").apply { isAccessible = true }
        savedNearEndField.setInt(host, 1490)
        host.updatePlayback(foregrounded = true, paused = true)
        val restoredPaused = host.current
        assertNotNull(restoredPaused)
        restoredPaused!!.surfaceListener!!.onSurfaceTextureAvailable(SurfaceTexture(0), 640, 360)
        host.onClipPrepared(restoredPaused, restoredPaused.player!!)
        host.onClipCompletion(restoredPaused, restoredPaused.player!!)
        assertTrue(restoredPaused.fallbackSeekRetried)
        assertEquals(1340, restoredPaused.seekTargetMs)
        assertFalse(host.ended)

        // Pause coinciding with completion keeps the completed clip in place across UI updates until Play advances.
        host.animate = true
        host.explicitPause = false
        host.updatePlayback(foregrounded = true, paused = false)
        val clipBeforeCompletion = host.current!!
        clipBeforeCompletion.surfaceListener!!.onSurfaceTextureAvailable(SurfaceTexture(0), 640, 360)
        host.onClipPrepared(clipBeforeCompletion, clipBeforeCompletion.player!!)
        host.onClipSeekComplete(clipBeforeCompletion, clipBeforeCompletion.player!!)
        host.onClipSurfaceUpdated(clipBeforeCompletion, 4_000_000L)
        assertTrue(clipBeforeCompletion.firstFrameRendered)
        val sceneAtCompletion = host.index
        host.updatePlayback(foregrounded = true, paused = true)
        host.onClipCompletion(clipBeforeCompletion, clipBeforeCompletion.player!!)
        assertTrue(host.ended)
        host.updatePlayback(foregrounded = true, paused = true)
        assertSame(clipBeforeCompletion, host.current)
        assertFalse(clipBeforeCompletion.retired)
        host.updatePlayback(foregrounded = true, paused = false)
        assertTrue(host.current !== clipBeforeCompletion)
        assertSame(clipBeforeCompletion, host.outgoing)
        assertEquals((sceneAtCompletion + 1) % 4, host.index)

        // Pause arriving mid-restore (after onClipPrepared seekTo+start, before seekComplete / first frame)
        // must re-arm pauseOnFirstFrame so onClipSeekComplete primes and reveals the first frame once decoded.
        host.updatePlayback(foregrounded = false, paused = false)
        val savedResumeField = WelcomeVideoHost::class.java.getDeclaredField("savedPositionMs").apply { isAccessible = true }
        savedResumeField.setInt(host, 900)
        host.updatePlayback(foregrounded = true, paused = false)
        val midRestoreClip = host.current!!
        midRestoreClip.surfaceListener!!.onSurfaceTextureAvailable(SurfaceTexture(0), 640, 360)
        host.onClipPrepared(midRestoreClip, midRestoreClip.player!!)
        assertFalse(midRestoreClip.pauseOnFirstFrame)
        assertFalse(midRestoreClip.seekCompleted)
        assertTrue(midRestoreClip.started)
        host.updatePlayback(foregrounded = true, paused = true)
        assertTrue(midRestoreClip.pauseOnFirstFrame)
        assertFalse(midRestoreClip.started)
        host.onClipSeekComplete(midRestoreClip, midRestoreClip.player!!)
        assertTrue(midRestoreClip.seekCompleted)
        assertTrue(midRestoreClip.started)
        assertFalse(midRestoreClip.firstFrameRendered)
        host.onClipSurfaceUpdated(midRestoreClip, 5_000_000L)
        assertTrue(midRestoreClip.decodedFrameReady)
        assertTrue(midRestoreClip.firstFrameRendered)
        assertFalse(midRestoreClip.pauseOnFirstFrame)

        // Terminal release() permanently prevents further select/updatePlayback.
        host.release()
        assertTrue(host.released)
        assertFalse(host.activeForeground)
        host.updatePlayback(foregrounded = true, paused = false)
        host.select(0)
        assertNull(host.current)
    }

    @Test
    fun screenDemoAndWelcomeStoryWiringPreventsSnapshotAndPainterRetention() {
        val screen = File("src/main/java/com/envi/wispr/ui/OnboardingScreen.kt").readText()
        val viewModel = File("src/main/java/com/envi/wispr/ui/OnboardingViewModel.kt").readText()
        val demo = File("src/main/java/com/envi/wispr/ui/OnboardingDemo.kt").readText()
        val story = File("src/main/java/com/envi/wispr/ui/OnboardingWelcomeStory.kt").readText()

        // OnboardingScreen gates demo icons on permissionsReady + {PERMISSIONS, DEMO && Apps}, caps at 29, and clears synchronously on stop/dispose.
        assertEquals(29, OnboardingViewModel.DEMO_ICON_LIMIT)
        assertTrue(screen.contains("val permissionsReady = readiness.setupPermissionsReady(autoPaste)"))
        assertTrue(screen.contains("val needsDemoIcons = shouldLoadOnboardingDemoIcons(stage, permissionsReady, demoShowsApps)"))
        assertTrue(screen.contains("onSceneChange = { demoShowsApps = it == DemoScene.APPS }"))
        assertTrue(screen.contains("LifecycleStartEffect(needsDemoIcons)"))
        assertTrue(screen.contains("onStopOrDispose { model.clearDemoIcons() }"))
        assertFalse(screen.contains("model.demoIcons.collectAsStateWithLifecycle"))
        assertTrue(screen.contains("OnboardingDemo(model.iconWall, wallVersion"))

        // OnboardingViewModel clears icons onCleared() and checks ensureActive() per icon.
        assertTrue(viewModel.contains("clearDemoIcons()"))
        assertTrue(viewModel.contains("ensureActive()"))
        assertTrue(viewModel.substringAfter("override fun onCleared()").contains("clearDemoIcons()"))

        // OnboardingDemo draws from ClearableIconWall inside Canvas.
        assertTrue(demo.contains("iconWall.snapshot()"))

        // OnboardingWelcomeStory uses Canvas + ClearablePosterHolder (no Image BitmapPainter), RGB_565 + inSampleSize,
        // rememberUpdatedState(paused), and synchronous ON_STOP cleanup.
        assertFalse(Regex("""\bImage\s*\(""").containsMatchIn(story))
        assertTrue(story.contains("ClearablePosterHolder"))
        assertTrue(story.contains("Bitmap.Config.RGB_565"))
        assertTrue(story.contains("calculatePosterInSampleSize"))
        assertFalse(story.contains("rememberUpdatedState(paused)"))
        assertTrue(story.contains("manualPauseRef"))
        assertTrue(story.contains("posterHolder.clear()"))
        assertTrue(story.contains("host?.updatePlayback(foregrounded = false, paused = currentPaused)"))
        assertTrue(story.contains("host?.updatePlayback(foregrounded = true, paused = currentPaused)"))
        assertTrue(story.contains("foregroundGeneration"))
        assertTrue(story.contains("releaseClip(clip, detachView = false)"))
        assertTrue(story.contains("if (foregrounded && isActive && posterJobRef.get() === currentJob)"))
    }
}
