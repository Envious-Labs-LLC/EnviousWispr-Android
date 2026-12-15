package com.envi.wispr.settings

/**
 * "Unload model after" for the speech model (#37), the macOS setting `macos.audio.model-unload` ported one to one:
 * the same choices and labels, applied from the moment a dictation's transcript arrives.
 *
 * It answers only what stays loaded when idle: whether speech and on-phone AI Polish may be loaded together during a take
 * is [MemorySaver]'s question (#639). Every choice but [NEVER] also lets the idle model go when Android puts the app in
 * the background (founder 2026-12-11, #621). [NEVER] keeps it, so the next dictation skips the load (4 to 7 s on Galaxy
 * A15 and A35, 3.4 s on the S26), until Android's critical-memory signal, or on-phone polish while Memory saver is on.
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

    /** The idle speech model may stay loaded while the app is in the background. */
    val keepsIdleModelLoaded: Boolean get() = this == NEVER

    companion object {
        val DEFAULT = FIVE_MINUTES

        /** The choice a stored key names, or [DEFAULT] for null, blank, or a key no choice carries. */
        fun fromStorage(key: String?): SpeechModelUnload = entries.firstOrNull { it.storageKey == key } ?: DEFAULT
    }
}
