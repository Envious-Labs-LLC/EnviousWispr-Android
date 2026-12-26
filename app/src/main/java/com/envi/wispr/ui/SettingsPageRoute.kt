package com.envi.wispr.ui

import android.content.Context
import android.content.Intent
import java.util.concurrent.atomic.AtomicLong

/** One-shot request to open an allowlisted settings page from an internal notification or trampoline (#656). */
internal data class SettingsRouteRequest(
    val id: Long,
    val page: SettingsPage,
    val earbudRefusalCause: EarbudRefusalCause? = null,
)

/**
 * Builds and parses allowlisted deep-link intents targeting [SettingsActivity] (#656).
 * Strictly allowlists [SettingsPage.Microphone] so an untrusted external intent cannot open hidden or
 * arbitrary settings screens, and strips extras on consumption so rotation never replays the route.
 */
internal object SettingsPageRoute {
    const val EXTRA_SETTINGS_PAGE = "com.envi.wispr.extra.SETTINGS_PAGE"
    const val EXTRA_EARBUD_REFUSAL_CAUSE = "com.envi.wispr.extra.EARBUD_REFUSAL_CAUSE"

    private val nextRequestId = AtomicLong(1L)
    private val allowedPages: Set<SettingsPage> = setOf(SettingsPage.Microphone)

    fun microphoneIntent(context: Context, cause: EarbudRefusalCause): Intent =
        Intent(context, SettingsActivity::class.java)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP,
            )
            .putExtra(EXTRA_SETTINGS_PAGE, SettingsPage.Microphone.name)
            .putExtra(EXTRA_EARBUD_REFUSAL_CAUSE, cause.wire)

    fun parseAndClear(intent: Intent?): SettingsRouteRequest? {
        if (intent == null) return null
        return parseAndClear(
            readExtra = intent::getStringExtra,
            removeExtra = intent::removeExtra,
        )
    }

    internal fun parseAndClear(
        readExtra: (String) -> String?,
        removeExtra: (String) -> Unit,
    ): SettingsRouteRequest? {
        val rawPage = readExtra(EXTRA_SETTINGS_PAGE)
        val rawCause = readExtra(EXTRA_EARBUD_REFUSAL_CAUSE)
        removeExtra(EXTRA_SETTINGS_PAGE)
        removeExtra(EXTRA_EARBUD_REFUSAL_CAUSE)
        val page = SettingsPage.entries.firstOrNull { it.name == rawPage } ?: return null
        if (page !in allowedPages) return null
        return SettingsRouteRequest(
            id = nextRequestId.getAndIncrement(),
            page = page,
            earbudRefusalCause = EarbudRefusalCause.fromWire(rawCause),
        )
    }
}
