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
                intent?.getStringExtra(SettingsPageRoute.EXTRA_EARBUD_REFUSAL_CAUSE),
            ) ?: EarbudRefusalCause.AUTO_UNAVAILABLE
            Telemetry.capture(
                AnalyticsEvent.EarbudGuidanceOpened(
                    cause = cause,
                    action = EarbudGuidanceAction.OPEN_MICROPHONE_SETTINGS,
                ),
            )
            runCatching { startActivity(SettingsPageRoute.microphoneIntent(this, cause)) }
        }
        finish()
    }

    internal companion object {
        internal fun intent(context: Context, cause: EarbudRefusalCause): Intent =
            Intent(context, EarbudGuidanceLinkActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(SettingsPageRoute.EXTRA_EARBUD_REFUSAL_CAUSE, cause.wire)
    }
}
