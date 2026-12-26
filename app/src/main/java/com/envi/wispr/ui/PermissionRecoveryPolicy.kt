package com.envi.wispr.ui

import android.content.SharedPreferences

/** What tapping Grant on a runtime permission should do next. */
internal enum class PermissionRequestAction {
    ALREADY_GRANTED,
    REQUEST_SYSTEM_PROMPT,
    OPEN_APP_INFO,
}

/**
 * Decides whether a runtime permission tap should launch Android's native prompt or open App Info.
 * Never opens App Info when the permission is already granted or Android still wants to show a rationale.
 */
internal fun decidePermissionRequest(
    granted: Boolean,
    permanentlyDenied: Boolean,
    shouldShowRationale: Boolean,
): PermissionRequestAction = when {
    granted -> PermissionRequestAction.ALREADY_GRANTED
    permanentlyDenied && !shouldShowRationale -> PermissionRequestAction.OPEN_APP_INFO
    else -> PermissionRequestAction.REQUEST_SYSTEM_PROMPT
}

/**
 * Updates the persisted permanent-denial flag after Android returns from a runtime permission request.
 *
 * - A grant (including "Only this time") or a live rationale always clears permanent denial.
 * - Only the unambiguous Android 13+ permanent-denial transition (`rationaleBefore == true` followed by
 *   `granted == false && rationaleAfter == false`, i.e., a second explicit "Don't allow") sets it.
 * - Any number of Back or swipe dismissals (`rationaleBefore == false && rationaleAfter == false`) keep
 *   [previouslyDenied] unchanged so dismissing the dialog never locks out Android's native prompt.
 */
internal fun nextPermanentlyDenied(
    previouslyDenied: Boolean,
    granted: Boolean,
    rationaleBefore: Boolean,
    rationaleAfter: Boolean,
): Boolean = when {
    granted -> false
    rationaleAfter -> false
    rationaleBefore -> true
    else -> previouslyDenied
}

/**
 * Whether an ambiguous denied result (`!granted && !rationaleBefore && !rationaleAfter`) should offer an
 * optional "Open App info" dialog without locking future Grant taps out of Android's native prompt. Covers
 * users who permanently denied a permission before upgrading (where the legacy flag is ignored) while
 * leaving dismissed prompts free to open the native dialog again.
 */
internal fun shouldOfferAppInfoDialog(
    granted: Boolean,
    rationaleBefore: Boolean,
    rationaleAfter: Boolean,
): Boolean = !granted && !rationaleBefore && !rationaleAfter

/**
 * Persists per-permission permanent-denial flags under a versioned key (`permanently_denied:<permission>`),
 * ignoring and clearing the legacy bare `<permission>` boolean that was previously written before prompts answered.
 */
internal class PermissionRecoveryStore(private val preferences: SharedPreferences) {
    fun isPermanentlyDenied(permission: String): Boolean =
        preferences.getBoolean(keyFor(permission), false)

    fun setPermanentlyDenied(permission: String, denied: Boolean) {
        val editor = preferences.edit().remove(permission)
        if (denied) editor.putBoolean(keyFor(permission), true) else editor.remove(keyFor(permission))
        editor.apply()
    }

    fun clear(permission: String) {
        if (preferences.contains(keyFor(permission)) || preferences.contains(permission)) {
            preferences.edit().remove(keyFor(permission)).remove(permission).apply()
        }
    }

    companion object {
        internal const val PREFS_NAME = "permission_requests"
        internal fun keyFor(permission: String): String = "permanently_denied:$permission"
    }
}
