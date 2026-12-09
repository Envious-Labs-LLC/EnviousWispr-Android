package com.envi.wispr.ui

import android.graphics.Bitmap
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
 *    ON_STOP -> ON_START before the next Compose update, and ON_STOP mid-prepareAsync cleanly retires clips.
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
        // Seed iconWall if the emulator image happens to have 0 non-self launcher apps, or wait for real launcher icons.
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
    fun welcomePosterAndClipsReleaseWhileStoppedAndPreserveManualPauseAcrossStopStart() {
        val posterHolder = ClearablePosterHolder()
        var videoHost: WelcomeVideoHost? = null
        compose.setContent {
            MaterialTheme {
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

        compose.waitUntil(timeoutMillis = 10_000) { posterHolder.snapshot() != null && videoHost?.current != null }
        compose.runOnIdle {
            val decoded = posterHolder.snapshot()!!
            assertEquals(Bitmap.Config.RGB_565, decoded.config)
            assertTrue("Poster should be decoded for container, got ${decoded.width}x${decoded.height}", decoded.width <= 1280)
        }

        // Manual Pause -> ON_STOP -> verify synchronous release while stopped -> ON_START preserves pause.
        compose.onNodeWithText("Pause").assertIsDisplayed().performClick()
        compose.onNodeWithText("Play").assertIsDisplayed()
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
        compose.onNodeWithText("Play").assertIsDisplayed()
    }

    @Test
    fun explicitPlayUnderReducedMotionResumesPlaybackAcrossStopStartAndMidPrepareStop() {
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
                        onHost = { videoHost = it },
                    )
                }
            }
        }

        compose.waitUntil(timeoutMillis = 10_000) { videoHost?.current != null }
        // Under reduced == true, initial state is paused ("Play" shown); tap Play to override.
        compose.onNodeWithText("Play").assertIsDisplayed().performClick()
        compose.onNodeWithText("Pause").assertIsDisplayed()
        val host = videoHost!!
        compose.runOnIdle { assertTrue(host.playing) }

        // Stop immediately (even if still preparing async) and verify clean retirement.
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        assertNull(host.current)
        assertNull(host.outgoing)
        assertNull(posterHolder.snapshot())

        // Return to STARTED: explicit Play under reduced == true must resume playing=true immediately on ON_START.
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.runOnUiThread {
            assertTrue(host.activeForeground)
            assertTrue("Explicit Play under reduced motion must resume playback on ON_START", host.playing)
            assertNotNull(host.current)
        }
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNodeWithText("Pause").assertIsDisplayed()
    }
}
