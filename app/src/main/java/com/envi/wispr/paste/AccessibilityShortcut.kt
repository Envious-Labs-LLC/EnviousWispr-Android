package com.envi.wispr.paste

import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.provider.Settings

/**
 * Whether one of Android's accessibility shortcuts is assigned to our service (#475): the floating accessibility
 * button, the volume-key shortcut, the gesture, or on Samsung the Side + Volume Up shortcut. Using any of them toggles the service, so auto-paste goes off on
 * every other use; a customer S22+ turned one on during setup by mistake.
 *
 * The three keys are hidden settings, but an app can read them: measured from the app's own process on Android 16,
 * targetSdk 36, 2026-10-24 (a hidden key that is not readable throws instead, as `accessibility_qs_targets` did).
 * A read that throws counts as not assigned, so a surface falls back to its general wording.
 */
internal object AccessibilityShortcut {
    /** Software (floating button), hardware (volume keys) and gesture shortcut targets, each a `:`-separated list. */
    val KEYS = listOf("accessibility_button_targets", "accessibility_shortcut_target_service", "accessibility_gesture_targets")

    /**
     * Samsung's Side + Volume Up shortcut (#622 code review r3), stored apart from AOSP's three: One UI's
     * `SideAndVolumeUpSwitchPreferenceFragment` and `AccessibilityManagerService` read this key (Samsung framework
     * sources). It exists only on Samsung, so it is read only there; elsewhere a read could throw and blur the answer.
     */
    const val SAMSUNG_SIDE_KEY = "accessibility_direct_access_target_service"

    /** The keys to read on a phone made by [manufacturer]. */
    fun keys(manufacturer: String = Build.MANUFACTURER): List<String> =
        if (manufacturer.equals("samsung", ignoreCase = true)) KEYS + SAMSUNG_SIDE_KEY else KEYS

    fun assignedToUs(context: Context): Boolean {
        val ours = ours(context)
        return keys().any { key -> names(runCatching { Settings.Secure.getString(context.contentResolver, key) }.getOrNull(), ours) }
    }

    /**
     * The same reads with the failure kept (#622): true when any key names us, null when a key threw and none named
     * us (assignment cannot be ruled out), false otherwise. A returned null value cannot be told from an unset key.
     */
    fun assignment(context: Context): Boolean? {
        val ours = ours(context)
        return assignment(keys().map { key -> runCatching { Settings.Secure.getString(context.contentResolver, key) } }, ours)
    }

    /** Pure core of [assignment]: one read result per key. */
    fun assignment(reads: List<Result<String?>>, ours: Set<String>): Boolean? = when {
        reads.any { read -> read.getOrNull()?.let { names(it, ours) } == true } -> true
        reads.any { it.isFailure } -> null
        else -> false
    }

    private fun ours(context: Context): Set<String> {
        val component = ComponentName(context, PasteAccessibilityService::class.java)
        return setOf(component.flattenToString(), component.flattenToShortString())
    }

    /** Whether [value], a `:`-separated component list, names one of [ours]; parsed as `AccessibilityPermission` does. */
    fun names(value: String?, ours: Set<String>): Boolean =
        value.orEmpty().split(':').map(String::trim).any { entry -> ours.any { it.equals(entry, ignoreCase = true) } }
}
