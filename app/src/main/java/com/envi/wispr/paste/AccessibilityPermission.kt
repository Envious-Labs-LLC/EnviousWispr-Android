package com.envi.wispr.paste

import android.content.ComponentName
import android.content.Context
import android.provider.Settings

/**
 * The one reader of the Android permission fact for auto-paste.
 *
 * Permission only. It cannot answer liveness: the setting string still names a service that has
 * crashed, which is issue #16. `PasteAccessibilityService.isBound` answers that half, and
 * `AutoPasteReadiness.evaluate` combines them.
 */
internal object AccessibilityPermission {

    fun isGranted(context: Context): Boolean {
        val component = ComponentName(context, PasteAccessibilityService::class.java)
        val flattened = component.flattenToString()
        val flattenedShort = component.flattenToShortString()
        return Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ).orEmpty()
            .split(':')
            .map(String::trim)
            .any { it.equals(flattened, ignoreCase = true) || it.equals(flattenedShort, ignoreCase = true) }
    }

    /**
     * Whether the user ENABLED any accessibility service other than ours (#611: such a user is never asked to rate).
     * The setting, not the bound list: a service that is reconnecting is still the user's way of driving the phone.
     */
    fun othersEnabled(context: Context): Boolean = othersIn(
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
        context.packageName,
    )

    /** Any entry not ours; an entry that does not parse counts as another service (fails closed). */
    fun othersIn(setting: String?, ownPackage: String): Boolean =
        setting.orEmpty().split(':').map(String::trim).filter(String::isNotEmpty)
            .any { entry ->
                // `package/class`, the form Android writes; parsed here so the rule runs the same on and off a phone.
                val slash = entry.indexOf('/')
                slash <= 0 || slash == entry.length - 1 || entry.substring(0, slash) != ownPackage
            }
}
