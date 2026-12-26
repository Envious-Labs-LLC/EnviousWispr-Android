package com.envi.wispr.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.envi.wispr.debug.DebugLogger

/**
 * Non-exported internal dictation trampoline used by same-UID app surfaces (`DictationTileService`,
 * `RecordingAccessibilityOverlay`, `SettingsActivity`) and instrumented tests. Never exported to
 * third-party apps; requires an explicit command extra, wraps all extra reads in fail-closed
 * `runCatching`, and handles rapid `singleTop` re-entry in [onNewIntent].
 */
class InternalVoiceLauncherActivity : Activity() {
    companion object {
        private const val TAG = "InternalVoiceLauncher"

        internal const val EXTRA_STOP = "stop"
        internal const val EXTRA_CANCEL = "cancel"
        internal const val EXTRA_TOGGLE = "toggle"

        /**
         * Start, never toggle. The floating bubble and Quick Settings tile send this: a TOGGLE arriving
         * while a take is still STARTING would cancel it, and a second tap during startup is exactly what
         * a user does when nothing has visibly happened yet.
         */
        internal const val EXTRA_START = "start"

        /** The bubble's request token, forwarded onto the service intent unchanged. */
        internal const val EXTRA_REQUEST = "request"

        /**
         * `TriggerSource.wire` from an internal surface that launches this window (the tile, the app).
         * Absent on a bubble fallback (which carries its trigger inside [EXTRA_REQUEST]) or anything else
         * is `unknown`, never a guess (issue #176).
         */
        internal const val EXTRA_TRIGGER_SOURCE = "trigger_source"

        /** The surface this internal launch names, from its extra. Pure, for `TriggerSourceTest`. */
        internal fun triggerOf(extra: String?): TriggerSource = TriggerSource.fromExtra(extra)

        /**
         * Pure resolution of internal command flags, request token, and trigger source. Fails closed
         * (`null`) when no recognized command extra is explicitly true.
         */
        internal fun resolveCommand(
            cancel: Boolean,
            stop: Boolean,
            start: Boolean,
            toggle: Boolean,
            requestToken: String?,
            triggerExtra: String?,
        ): VoiceLauncherCommand? {
            val action = when {
                cancel -> DictationSessionService.ACTION_CANCEL
                stop -> DictationSessionService.ACTION_STOP
                start -> DictationSessionService.ACTION_START
                toggle -> DictationSessionService.ACTION_TOGGLE
                else -> return null
            }
            return VoiceLauncherCommand(
                action = action,
                requestToken = requestToken,
                trigger = triggerOf(triggerExtra),
            )
        }

        /**
         * Reads extras from [incoming] inside a single fail-closed `runCatching` so a malformed or
         * unparcelable bundle never crashes the process and never falls through to starting dictation.
         */
        internal fun parseIntent(incoming: Intent?): VoiceLauncherCommand? {
            if (incoming == null) return null
            return runCatching {
                resolveCommand(
                    cancel = incoming.getBooleanExtra(EXTRA_CANCEL, false),
                    stop = incoming.getBooleanExtra(EXTRA_STOP, false),
                    start = incoming.getBooleanExtra(EXTRA_START, false),
                    toggle = incoming.getBooleanExtra(EXTRA_TOGGLE, false),
                    requestToken = incoming.getStringExtra(EXTRA_REQUEST),
                    triggerExtra = incoming.getStringExtra(EXTRA_TRIGGER_SOURCE),
                )
            }.onFailure { error ->
                DebugLogger.error(TAG, "Ignoring unreadable internal launcher intent", error)
            }.getOrNull()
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
        val command = parseIntent(incoming)
        if (command == null) {
            finishVoiceLauncherWithoutAnimation()
            return
        }
        dispatchVoiceLauncherCommand(command)
    }
}
