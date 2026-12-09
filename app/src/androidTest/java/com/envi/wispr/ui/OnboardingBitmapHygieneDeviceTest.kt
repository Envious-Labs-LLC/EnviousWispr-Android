package com.envi.wispr.ui

import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.envi.wispr.paste.AutoPasteAvailability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.ref.WeakReference

/**
 * Product Outcome (Device, testing-philosophy.md):
 * Verifies on real Android lifecycle transitions (`RESUMED -> CREATED (ON_STOP) -> RESUMED`) that:
 * 1. While stopped (BEFORE returning to STARTED, Activity alive), Compose/Canvas/OnboardingViewModel
 *    release all Java references to demo icons and downsampled RGB_565 welcome poster bitmaps.
 * 2. Both manual Pause AND explicit Play under `reduced == true` preserve pause/play state across
 *    ON_STOP -> ON_START with real MediaPlayer playback verified, mid-prepareAsync stop retires cleanly,
 *    and detaching OnboardingWelcomeStory (leaving WELCOME) never crashes.
 */
@RunWith(AndroidJUnit4::class)
class OnboardingBitmapHygieneDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun awaitGarbageCollection(refs: List<WeakReference<*>>) {
        repeat(10) {
            if (refs.all { it.get() == null }) return
            Runtime.getRuntime().gc()
            System.runFinalization()
            Runtime.getRuntime().gc()
            if (refs.all { it.get() == null }) return
            Thread.sleep(50)
        }
    }

    private fun captureWeakIcons(model: OnboardingViewModel): List<WeakReference<ImageBitmap>> =
        model.iconWall.snapshot().map { WeakReference(it) }

    private fun captureWeakPoster(holder: ClearablePosterHolder): WeakReference<Bitmap?> =
        WeakReference(holder.snapshot())

    @Test
    fun demoIconsAreClearedAndGarbageCollectibleWhileActivityIsStoppedBeforeRestart() {
        val stageStep = mutableStateOf(OnboardingStage.DEMO.ordinal)
        val readiness = AppReadiness(speechModelReady = true, polishModelReady = true, onboardingPolishModelReady = true)
        compose.setContent {
            MaterialTheme {
                OnboardingScreen(
                    step = stageStep.value,
                    readiness = readiness.copy(microphoneGranted = true),
                    autoPaste = AutoPasteAvailability.LIVE,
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

        val model = ViewModelProvider(compose.activity)[OnboardingViewModel::class.java]
        compose.waitUntil(timeoutMillis = 10_000) { model.iconWall.snapshot().isNotEmpty() || model.demoIcons.value.isNotEmpty() }
        val weakIcons = captureWeakIcons(model)
        assertTrue("Expected at least one loaded demo icon", weakIcons.isNotEmpty())

        // Background the Activity (ON_STOP) while keeping it alive, and assert BEFORE returning to STARTED.
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.runOnIdle {
            assertTrue("iconWall must be empty while ON_STOP", model.iconWall.snapshot().isEmpty())
            assertTrue("demoIcons flow must be empty while ON_STOP", model.demoIcons.value.isEmpty())
        }
        awaitGarbageCollection(weakIcons)
        val retained = weakIcons.count { it.get() != null }
        assertEquals("Compose/ViewModel retained $retained pre-stop demo ImageBitmaps while stopped", 0, retained)

        // Return to STARTED/RESUMED: demo icons reload cleanly.
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitUntil(timeoutMillis = 10_000) { model.iconWall.snapshot().isNotEmpty() }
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

        val showStory = mutableStateOf(true)
        val posterHolder = ClearablePosterHolder()
        var videoHost: WelcomeVideoHost? = null
        compose.setContent {
            MaterialTheme {
                if (showStory.value) {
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
            val clip = videoHost?.current
            posterHolder.snapshot() != null && clip?.prepared == true && clip.started
        }
        compose.runOnIdle {
            val decoded = posterHolder.snapshot()!!
            assertEquals(Bitmap.Config.RGB_565, decoded.config)
            assertTrue(videoHost?.current?.player?.isPlaying == true)
        }

        // Manual Pause -> ON_STOP -> verify synchronous release while stopped -> ON_START preserves pause.
        compose.onNodeWithText("Pause").assertIsDisplayed().performClick()
        compose.onNodeWithText("Play").assertIsDisplayed()
        compose.runOnIdle {
            assertFalse(videoHost?.current?.player?.isPlaying ?: true)
        }
        val weakPoster = captureWeakPoster(posterHolder)

        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        val host = videoHost!!
        assertNull("Poster must be cleared synchronously on ON_STOP", posterHolder.snapshot())
        assertNull("Current clip must be null on ON_STOP", host.current)
        assertNull("Outgoing clip must be null on ON_STOP", host.outgoing)
        assertFalse("Host must remain recoverable on ON_STOP", host.released)
        awaitGarbageCollection(listOf(weakPoster))
        assertNull("Canvas/Compose retained pre-stop poster Bitmap while stopped", weakPoster.get())

        // Return to STARTED (before RESUMED/Compose frame): paused state must remain false for playing.
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.runOnUiThread {
            assertTrue(host.activeForeground)
            assertFalse("Manual Pause must keep host.playing=false on ON_START", host.playing)
            assertNotNull("Clip must re-prepare on ON_START", host.current)
        }
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitUntil(timeoutMillis = 10_000) {
            posterHolder.snapshot() != null && host.current?.prepared == true
        }
        compose.runOnIdle {
            assertFalse("Resumed clip under manual Pause must stay paused", host.current?.player?.isPlaying ?: true)
        }
        compose.onNodeWithText("Play").assertIsDisplayed()

        // Detaching OnboardingWelcomeStory (simulating Get Started! -> DOWNLOADS) must not crash.
        compose.runOnIdle { showStory.value = false }
        compose.waitForIdle()
        assertTrue(host.released)
    }

    @Test
    fun explicitPlayUnderReducedMotionResumesRealPlaybackAndHandlesMidPrepareStop() {
        var prepareAttempts = 0
        val posterHolder = ClearablePosterHolder()
        var videoHost: WelcomeVideoHost? = null

        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalReducedMotionOverride provides true) {
                    OnboardingWelcomeStoryContent(
                        surface = MaterialTheme.colorScheme.surface,
                        foreground = MaterialTheme.colorScheme.onBackground,
                        muted = MaterialTheme.colorScheme.onSurfaceVariant,
                        accent = MaterialTheme.colorScheme.primary,
                        posterHolder = posterHolder,
                        prepareMedia = { player, appContext, videoRes ->
                            prepareAttempts++
                            player.setDataSource(appContext, Uri.parse("android.resource://${appContext.packageName}/$videoRes"))
                            player.prepareAsync()
                        },
                        onHost = { videoHost = it },
                    )
                }
            }
        }

        compose.waitUntil(timeoutMillis = 10_000) { videoHost?.current != null && prepareAttempts >= 1 }
        // Under reduced == true, initial state is paused ("Play" shown); tap Play to override.
        compose.onNodeWithText("Play").assertIsDisplayed().performClick()
        compose.onNodeWithText("Pause").assertIsDisplayed()
        val host = videoHost!!
        compose.runOnIdle { assertTrue(host.playing) }

        // Trigger scene 1 and stop immediately while prepareAsync() is in flight (before prepared == true).
        val baseAttempts = prepareAttempts
        compose.runOnUiThread { host.select(1) }
        compose.waitUntil(timeoutMillis = 10_000) { prepareAttempts > baseAttempts }
        val preStopClip = host.current!!
        assertFalse("Clip must still be pre-prepared before ON_STOP", preStopClip.prepared)

        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        assertTrue("Pre-stop clip must be retired on ON_STOP mid-prepare", preStopClip.retired)
        assertNull(host.current)
        assertNull(host.outgoing)
        assertNull(posterHolder.snapshot())

        // Return to STARTED -> RESUMED: explicit Play under reduced == true must prepare and actually play.
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.runOnUiThread {
            assertTrue(host.activeForeground)
            assertTrue("Explicit Play under reduced motion must resume playback on ON_START", host.playing)
            assertNotNull(host.current)
        }
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitUntil(timeoutMillis = 10_000) {
            val active = host.current
            active != null && active.prepared && active.started && active.player?.isPlaying == true
        }
        compose.onNodeWithText("Pause").assertIsDisplayed()
    }
}
