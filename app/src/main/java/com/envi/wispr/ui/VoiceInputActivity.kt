package com.envi.wispr.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Exported Samsung side-button (`ACTION_ASSIST`) trampoline. It never owns a recording session or
 * visible window, admits only [Intent.ACTION_ASSIST], reads zero intent extras (preventing untrusted
 * control/telemetry spoofing and `BadParcelableException` during bundle unparcelling), and handles
 * rapid `singleTop` re-entry in [onNewIntent].
 */
class VoiceInputActivity : Activity() {
    companion object {
        /**
         * Pure admission check for the exported Assist trampoline: only [Intent.ACTION_ASSIST] is
         * accepted, always toggling dictation as [TriggerSource.ASSIST] with no request token.
         */
        internal fun resolveExternalCommand(action: String?): VoiceLauncherCommand? =
            if (action == Intent.ACTION_ASSIST) {
                VoiceLauncherCommand(
                    action = DictationSessionService.ACTION_TOGGLE,
                    requestToken = null,
                    trigger = TriggerSource.ASSIST,
                )
            } else {
                null
            }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureVoiceLauncherWindow()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(incoming: Intent?) {
        val action = runCatching { incoming?.action }.getOrNull()
        val command = resolveExternalCommand(action)
        if (command == null) {
            finishVoiceLauncherWithoutAnimation()
            return
        }
        dispatchVoiceLauncherCommand(command)
    }
}
