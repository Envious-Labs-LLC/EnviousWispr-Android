package com.envi.wispr.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.app.NotificationManagerCompat
import com.envi.wispr.shortcuts.DictationNotificationController
import com.envi.wispr.telemetry.AnalyticsEvent
import com.envi.wispr.telemetry.Telemetry

/**
 * The earbud-refusal notification's tap (#656): non-exported so external apps cannot spoof
 * `earbud_guidance.opened`, records the tap, cancels the notification, opens Microphone settings, and leaves.
 */
class EarbudGuidanceLinkActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            runCatching {
                NotificationManagerCompat.from(this).cancel(DictationNotificationController.EARBUD_REFUSAL_NOTIFICATION_ID)
            }
            val cause = EarbudRefusalCause.fromWire(
                runCatching { intent?.getStringExtra(EXTRA_EARBUD_REFUSAL_CAUSE) }.getOrNull(),
            ) ?: EarbudRefusalCause.AUTO_UNAVAILABLE
            Telemetry.capture(
                AnalyticsEvent.EarbudGuidanceOpened(
                    cause = cause,
                    action = EarbudGuidanceAction.OPEN_MICROPHONE_SETTINGS,
                ),
            )
            val routeIntent = SettingsPageRoute.microphoneIntent(this, cause)
            runCatching { startActivity(routeIntent) }
                .onFailure { SettingsPageRoute.discardPending(routeIntent) }
        }
        finish()
    }

    internal companion object {
        private const val EXTRA_EARBUD_REFUSAL_CAUSE = "com.envi.wispr.extra.EARBUD_REFUSAL_CAUSE"

        internal fun intent(context: Context, cause: EarbudRefusalCause): Intent =
            Intent(context, EarbudGuidanceLinkActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(EXTRA_EARBUD_REFUSAL_CAUSE, cause.wire)
    }
}
