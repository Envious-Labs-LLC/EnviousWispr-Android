package com.envi.wispr.ui

import com.envi.wispr.audio.AudioModeKind
import com.envi.wispr.audio.EarbudFacts
import com.envi.wispr.audio.EarbudRequest
import com.envi.wispr.audio.InputDevicePick
import com.envi.wispr.audio.InputRouteKind

/**
 * Why a Bluetooth earbud start refused to fall back to the phone microphone (#656).
 * Closed wire values only: emitted under `earbud_refusal_cause`, never a device name.
 */
internal enum class EarbudRefusalCause(val wire: String) {
    IN_CALL("in_call"),
    OTHER_RECORDER("other_recorder"),
    NO_CALL_AUDIO_LINK("no_call_audio_link"),
    EXPLICIT_PICK_UNAVAILABLE("explicit_pick_unavailable"),
    AUTO_UNAVAILABLE("auto_unavailable"),
    ;

    companion object {
        fun fromWire(raw: String?): EarbudRefusalCause? =
            raw?.let { value -> entries.firstOrNull { it.wire == value } }
    }
}

/** What became of the silent earbud-refusal notification (`earbud_guidance.shown` `result`). */
internal enum class EarbudGuidanceNoticeResult(val wire: String) {
    POSTED("posted"),
    NOTIFICATIONS_OFF("notifications_off"),
    POST_FAILED("post_failed"),
}

/** Which tap opened the earbud-refusal recovery screen (`earbud_guidance.opened` `action`). */
internal enum class EarbudGuidanceAction(val wire: String) {
    OPEN_MICROPHONE_SETTINGS("open_microphone_settings"),
}

/**
 * Actionable copy for a refused earbud start (#656): a short toast line, a silent notification with a
 * direct path to Microphone settings, and the calm recovery card shown there. Preserves the 2026-09-18
 * no-auto-fallback rule: the user switches to Phone deliberately and is told how to return to Auto.
 */
internal data class EarbudRefusalNotice(
    val cause: EarbudRefusalCause,
    val toastLine: String,
    val notificationTitle: String,
    val notificationDetail: String,
    val actionLabel: String,
    val pageBannerTitle: String,
    val pageBannerLead: String,
    val pageBannerSteps: List<String>,
) {
    companion object {
        const val ACTION_LABEL = "Microphone settings"
        private const val AUTO_RETURN_STEP = "Selecting Phone stays active until you choose Auto again."

        fun classify(facts: EarbudFacts?, inputDevicePick: String): EarbudRefusalCause = when {
            facts?.audioMode == AudioModeKind.IN_CALL ||
                facts?.audioMode == AudioModeKind.IN_COMMUNICATION ||
                facts?.audioMode == AudioModeKind.RINGTONE -> EarbudRefusalCause.IN_CALL
            facts?.otherRecorder == true -> EarbudRefusalCause.OTHER_RECORDER
            facts?.request == EarbudRequest.NO_SINK -> EarbudRefusalCause.NO_CALL_AUDIO_LINK
            isExplicitBluetoothPick(inputDevicePick) -> EarbudRefusalCause.EXPLICIT_PICK_UNAVAILABLE
            else -> EarbudRefusalCause.AUTO_UNAVAILABLE
        }

        private fun isExplicitBluetoothPick(inputDevicePick: String): Boolean {
            val pick = InputDevicePick.parse(inputDevicePick)
            return pick is InputDevicePick.Device && InputRouteKind.of(pick.type) == InputRouteKind.BLUETOOTH
        }

        fun forCause(cause: EarbudRefusalCause): EarbudRefusalNotice = when (cause) {
            EarbudRefusalCause.IN_CALL -> EarbudRefusalNotice(
                cause = cause,
                toastLine = "Earbuds are busy on a call. Pick Phone in Microphone settings.",
                notificationTitle = "Earbuds are busy",
                notificationDetail = "A call or voice app is using your earbuds microphone. Finish the call, or tap to switch to Phone in Microphone settings.",
                actionLabel = ACTION_LABEL,
                pageBannerTitle = "Earbuds were busy",
                pageBannerLead = "A call or voice app was using your earbuds microphone, so dictation did not start.",
                pageBannerSteps = listOf(
                    "Finish the call or voice chat, then dictate again.",
                    "Or select Phone under Input Device below to use your phone microphone instead.",
                    AUTO_RETURN_STEP,
                ),
            )
            EarbudRefusalCause.OTHER_RECORDER -> EarbudRefusalNotice(
                cause = cause,
                toastLine = "Another app is using the mic. Pick Phone in Microphone settings.",
                notificationTitle = "Another app is using the microphone",
                notificationDetail = "Another app is holding the microphone, so your earbuds could not start. Close it, or switch to Phone in Microphone settings.",
                actionLabel = ACTION_LABEL,
                pageBannerTitle = "Another app was using the microphone",
                pageBannerLead = "Another app was recording when dictation tried to use your earbuds.",
                pageBannerSteps = listOf(
                    "Stop the other recording app, then try again.",
                    "Or select Phone under Input Device below.",
                    AUTO_RETURN_STEP,
                ),
            )
            EarbudRefusalCause.NO_CALL_AUDIO_LINK -> EarbudRefusalNotice(
                cause = cause,
                toastLine = "Earbuds have no call audio. Check Bluetooth or pick Phone.",
                notificationTitle = "Earbuds have no call audio",
                notificationDetail = "Android could not open a call audio link to your earbuds. Check that Calls audio is on in Bluetooth settings, or pick Phone in Microphone settings.",
                actionLabel = ACTION_LABEL,
                pageBannerTitle = "Earbuds had no call audio link",
                pageBannerLead = "Android could not connect to your earbuds microphone.",
                pageBannerSteps = listOf(
                    "In your phone's Bluetooth settings, check that Calls audio is turned on for your earbuds.",
                    "Or select Phone under Input Device below to dictate right away.",
                    AUTO_RETURN_STEP,
                ),
            )
            EarbudRefusalCause.EXPLICIT_PICK_UNAVAILABLE -> EarbudRefusalNotice(
                cause = cause,
                toastLine = "Selected earbuds could not start. Switch to Auto or Phone.",
                notificationTitle = "Selected earbuds could not be used",
                notificationDetail = "Your selected Bluetooth microphone did not connect in time. Reconnect your earbuds, or switch to Auto or Phone in Microphone settings.",
                actionLabel = ACTION_LABEL,
                pageBannerTitle = "Selected earbuds could not be used",
                pageBannerLead = "The Bluetooth microphone selected below did not connect in time.",
                pageBannerSteps = listOf(
                    "Reconnect your earbuds and try again.",
                    "Or select Auto or Phone under Input Device below.",
                    AUTO_RETURN_STEP,
                ),
            )
            EarbudRefusalCause.AUTO_UNAVAILABLE -> EarbudRefusalNotice(
                cause = cause,
                toastLine = "Earbuds could not be used. Pick Phone in Microphone settings.",
                notificationTitle = "Earbuds could not be used",
                notificationDetail = "Your earbuds did not connect in time, and EnviousWispr never switches to the phone microphone on its own. Reconnect them, or pick Phone in Microphone settings.",
                actionLabel = ACTION_LABEL,
                pageBannerTitle = "Earbuds could not be used",
                pageBannerLead = "Your earbuds did not connect in time. EnviousWispr does not switch to the phone microphone automatically while earbuds are connected.",
                pageBannerSteps = listOf(
                    "Reconnect your earbuds and try again.",
                    "Or select Phone under Input Device below to dictate using your phone.",
                    AUTO_RETURN_STEP,
                ),
            )
        }

        fun from(facts: EarbudFacts?, inputDevicePick: String): EarbudRefusalNotice =
            forCause(classify(facts, inputDevicePick))
    }
}
