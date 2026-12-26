package com.envi.wispr.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.view.Gravity
import android.view.WindowManager
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.envi.wispr.debug.DebugLogger
import com.envi.wispr.device.DeviceTier

private const val VOICE_LAUNCHER_TAG = "VoiceLauncher"

/**
 * Resolved dictation command passed from a launcher trampoline ([VoiceInputActivity] or
 * [InternalVoiceLauncherActivity]) to [DictationSessionService].
 */
internal data class VoiceLauncherCommand(
    val action: String,
    val requestToken: String?,
    val trigger: TriggerSource,
)

/** Configures a 1×1 transparent, non-focusable trampoline window that never steals editor focus. */
internal fun Activity.configureVoiceLauncherWindow() {
    window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
    window.addFlags(
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
    )
    window.attributes = window.attributes.apply {
        width = 1
        height = 1
        gravity = Gravity.TOP or Gravity.START
        x = 0
        y = 0
    }
}

/**
 * Shared dispatcher for both the exported `ACTION_ASSIST` trampoline and the non-exported internal
 * trampoline. Start/toggle commands gate on [DeviceTier.BLOCKED] before [Manifest.permission.RECORD_AUDIO]
 * (#449); stop/cancel commands always pass through so an active take can always be ended.
 *
 * No pin here: the session owner makes the single pin attempt in `beginSession`, and that result is the
 * record every announcement is judged against (#192).
 */
internal fun Activity.dispatchVoiceLauncherCommand(command: VoiceLauncherCommand) {
    val startsTake = command.action == DictationSessionService.ACTION_START ||
        command.action == DictationSessionService.ACTION_TOGGLE
    if (startsTake) {
        // #449 chunk 2: before the microphone check, so a blocked phone is never sent to grant a permission it cannot use.
        if (DeviceTier.current == DeviceTier.BLOCKED) {
            Toast.makeText(this, UnsupportedPhoneCopy.START_REFUSED, Toast.LENGTH_LONG).show()
            finishVoiceLauncherWithoutAnimation()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(this, "Allow microphone access in EnviousWispr first", Toast.LENGTH_LONG).show()
            startActivity(
                Intent(this, SettingsActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            )
            finishVoiceLauncherWithoutAnimation()
            return
        }
    }

    runCatching {
        DictationSessionService.sendCommand(this, command.action, command.requestToken, command.trigger)
    }.onFailure { error ->
        DebugLogger.error(VOICE_LAUNCHER_TAG, "Dictation command failed", error)
        if (startsTake) {
            Toast.makeText(this, "Dictation service could not start", Toast.LENGTH_LONG).show()
        }
    }
    finishVoiceLauncherWithoutAnimation()
}

internal fun Activity.finishVoiceLauncherWithoutAnimation() {
    finish()
    @Suppress("DEPRECATION")
    overridePendingTransition(0, 0)
}
