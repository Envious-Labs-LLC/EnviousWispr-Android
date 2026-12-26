package com.envi.wispr.telemetry

import com.posthog.android.PostHogAndroidConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product-outcome test (P2-03): when this fails, PostHog defaults (`remoteConfig = true`,
 * `sessionReplayConfig.captureLogcat = true`) remain enabled on startup, issuing unsolicited
 * `/array/<key>/config` requests and keeping `PostHogLogCatIntegration` armed. Includes a two-way
 * control asserting the raw pinned SDK defaults are `true`, plus a `beforeSend` property check.
 */
class PostHogBootstrapTest {

    private val config = TelemetryConfig(
        versionName = "0.5.5",
        appBuild = 405,
        environment = "production",
        processName = "com.envi.wispr",
        isMainProcess = true,
        processRunId = "2f7a4b3c-1d2e-4f5a-8b6c-9d0e1f2a3b4c",
    )

    @Test
    fun pinnedSdkDefaultsLeaveRemoteConfigAndCaptureLogcatEnabledWithoutExplicitOptOut() {
        val rawDefaults = PostHogAndroidConfig("phc_test_key", PostHogBootstrap.HOST)
        assertTrue("Two-way control: pinned PostHogConfig defaults remoteConfig=true", rawDefaults.remoteConfig)
        assertTrue(
            "Two-way control: pinned PostHogSessionReplayConfig defaults captureLogcat=true",
            rawDefaults.sessionReplayConfig.captureLogcat,
        )
    }

    @Test
    fun buildConfigDisablesRemoteConfigLogcatCaptureAndEveryAutoCollector() {
        val built = PostHogBootstrap.buildConfig(
            apiKey = "phc_test_key",
            installId = "0a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d",
            config = config,
        )

        assertFalse(built.remoteConfig)
        assertFalse(built.sessionReplayConfig.captureLogcat)
        assertFalse(built.sessionReplay)
        assertFalse(built.surveys)
        assertFalse(built.preloadFeatureFlags)
        assertFalse(built.sendFeatureFlagEvent)
        assertFalse(built.setDefaultPersonProperties)
        assertFalse(built.captureApplicationLifecycleEvents)
        assertFalse(built.captureDeepLinks)
        assertFalse(built.captureScreenViews)
        assertFalse(built.capturePushNotificationSubscriptions)
        assertFalse(built.capturePushNotificationOpened)
        assertFalse(built.errorTrackingConfig.autoCapture)
        assertFalse(built.errorTrackingConfig.captureNativeCrashes)
        assertFalse(built.persistOptOut)
    }

    @Test
    fun buildConfigWiresSanitizingBeforeSendThatDropsDisallowedPropertiesAndSdkEvents() {
        val built = PostHogBootstrap.buildConfig(
            apiKey = "phc_test_key",
            installId = "0a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d",
            config = config,
        )
        assertEquals(1, built.beforeSendList.size)
        val processed = PostHogBootstrap.processProperties(
            "dictation.refused",
            mapOf("trigger_source" to "tile", "transcript" to "secret words"),
            config,
        )
        assertNotNull(processed)
        assertFalse(processed!!.containsKey("transcript"))
        assertEquals("tile", processed["trigger_source"])
        assertNull(PostHogBootstrap.processProperties("Application Opened", emptyMap(), config))
    }
}
