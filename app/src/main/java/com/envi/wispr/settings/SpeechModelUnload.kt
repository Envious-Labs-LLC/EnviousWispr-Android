package com.envi.wispr.settings

/**
 * "Unload model after" for the speech model (#37), the macOS setting `macos.audio.model-unload` ported one to one:
 * the same choices and labels, applied from the moment a dictation's transcript arrives.
 *
 * Two modes (founder 2026-12-11, #621):
 * - Phone performance, every choice but [NEVER], the default [FIVE_MINUTES]: one heavy model at a time. The speech model
 *   lets go before local polish loads, and when Android puts the app in the background, so the app stays inside
 *   Google Play's memory limits.
 * - Best app experience, [NEVER]: the user's opt-in. The speech model stays loaded, also while local polish loads and
 *   runs during a take, so the next dictation skips the load (4 to 7 s on Galaxy A15 and A35, 3.4 s on the S26); only
 *   Android's critical-memory signal releases it. Local polish still leaves with its process after each take.
 */
internal enum class SpeechModelUnload(
    /** What DataStore holds. Never renamed: a stored key that no longer parses falls to [DEFAULT]. */
    val storageKey: String,
    /** What the settings list shows (the macOS labels). */
    val title: String,
    /** How long the model stays loaded after a transcript; null for [NEVER] (no limit) and [IMMEDIATELY] (none). */
    val holdMillis: Long?,
) {
    NEVER("never", "Never", null),
    IMMEDIATELY("immediately", "Immediately", null),
    TWO_MINUTES("two_minutes", "After 2 minutes", 2 * 60_000L),
    FIVE_MINUTES("five_minutes", "After 5 minutes", 5 * 60_000L),
    TEN_MINUTES("ten_minutes", "After 10 minutes", 10 * 60_000L),
    FIFTEEN_MINUTES("fifteen_minutes", "After 15 minutes", 15 * 60_000L),
    SIXTY_MINUTES("sixty_minutes", "After 1 hour", 60 * 60_000L);

    /** Best app experience (see the class): both heavy models may stay loaded together. */
    val keepsModelsLoaded: Boolean get() = this == NEVER

    companion object {
        val DEFAULT = FIVE_MINUTES

        /** The choice a stored key names, or [DEFAULT] for null, blank, or a key no choice carries. */
        fun fromStorage(key: String?): SpeechModelUnload = entries.firstOrNull { it.storageKey == key } ?: DEFAULT
    }
}
