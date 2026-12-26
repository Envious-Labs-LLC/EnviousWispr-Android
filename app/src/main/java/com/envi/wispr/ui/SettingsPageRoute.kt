package com.envi.wispr.ui

import android.content.Context
import android.content.Intent
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** One-shot request to open an allowlisted settings page from an internal notification or trampoline (#656). */
internal data class SettingsRouteRequest(
    val id: Long,
    val page: SettingsPage,
    val earbudRefusalCause: EarbudRefusalCause? = null,
)

/**
 * Builds and parses allowlisted in-process deep-link intents targeting exported [SettingsActivity] (#656).
 *
 * Each internal launch registers its allowlisted target in an ephemeral, bounded in-process mailbox keyed
 * by a one-time random nonce and places only that nonce on the [Intent]. External apps cannot forge a valid
 * nonce to open [SettingsPage.Microphone] or spoof `EarbudRefusalRecoveryCard`, and all [Intent] extra reads
 * are skipped when no internal route is pending and wrapped in fail-closed `runCatching` so malformed or
 * unparcelable third-party extras (`BadParcelableException`) never crash [SettingsActivity].
 */
internal object SettingsPageRoute {
    internal const val EXTRA_ROUTE_NONCE = "com.envi.wispr.extra.ROUTE_NONCE"

    internal const val MAX_PENDING_ROUTES = 16
    internal val PENDING_ROUTE_TTL_NS: Long = TimeUnit.SECONDS.toNanos(30L)

    private data class PendingRoute(
        val page: SettingsPage,
        val earbudRefusalCause: EarbudRefusalCause?,
        val createdAtNs: Long,
    )

    private val nextRequestId = AtomicLong(1L)
    private val allowedPages: Set<SettingsPage> = setOf(SettingsPage.Microphone)
    private val lock = Any()
    private val pendingRoutes = LinkedHashMap<String, PendingRoute>()

    fun microphoneIntent(context: Context, cause: EarbudRefusalCause): Intent {
        val intent = Intent(context, SettingsActivity::class.java)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP,
            )
        val nonce = registerPending(
            page = SettingsPage.Microphone,
            earbudRefusalCause = cause,
        )
        return intent.putExtra(EXTRA_ROUTE_NONCE, nonce)
    }

    fun discardPending(intent: Intent?) {
        if (intent == null) return
        val nonce = runCatching { intent.getStringExtra(EXTRA_ROUTE_NONCE) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: return
        synchronized(lock) {
            pendingRoutes.remove(nonce)
        }
        runCatching { intent.removeExtra(EXTRA_ROUTE_NONCE) }
    }

    fun parseAndClear(intent: Intent?): SettingsRouteRequest? {
        if (intent == null) return null
        return runCatching {
            parseAndClear(
                readExtra = intent::getStringExtra,
                removeExtra = intent::removeExtra,
            )
        }.getOrNull()
    }

    internal fun registerPending(
        page: SettingsPage,
        earbudRefusalCause: EarbudRefusalCause? = null,
        nowNs: () -> Long = System::nanoTime,
        nonceGenerator: () -> String = { UUID.randomUUID().toString() },
    ): String {
        require(page in allowedPages) { "Settings page $page is not allowlisted for deep-link routing" }
        val nonce = nonceGenerator()
        require(nonce.isNotBlank()) { "Route nonce must not be blank" }
        val createdAtNs = nowNs()
        synchronized(lock) {
            pruneExpiredLocked(createdAtNs)
            pendingRoutes.remove(nonce)
            pendingRoutes[nonce] = PendingRoute(
                page = page,
                earbudRefusalCause = earbudRefusalCause,
                createdAtNs = createdAtNs,
            )
            while (pendingRoutes.size > MAX_PENDING_ROUTES) {
                val oldestKey = pendingRoutes.keys.firstOrNull() ?: break
                pendingRoutes.remove(oldestKey)
            }
        }
        return nonce
    }

    internal fun parseAndClear(
        readExtra: (String) -> String?,
        removeExtra: (String) -> Unit,
        nowNs: () -> Long = System::nanoTime,
    ): SettingsRouteRequest? {
        val currentNs = nowNs()
        if (!hasPendingRoutes(currentNs)) return null
        val nonce = runCatching { readExtra(EXTRA_ROUTE_NONCE) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: return null
        val pending = synchronized(lock) {
            pruneExpiredLocked(currentNs)
            pendingRoutes.remove(nonce)
        } ?: return null
        runCatching { removeExtra(EXTRA_ROUTE_NONCE) }
        if (pending.page !in allowedPages) return null
        return SettingsRouteRequest(
            id = nextRequestId.getAndIncrement(),
            page = pending.page,
            earbudRefusalCause = pending.earbudRefusalCause,
        )
    }

    internal fun clearPendingForTest() {
        synchronized(lock) {
            pendingRoutes.clear()
        }
    }

    private fun hasPendingRoutes(currentNs: Long): Boolean = synchronized(lock) {
        pruneExpiredLocked(currentNs)
        pendingRoutes.isNotEmpty()
    }

    private fun pruneExpiredLocked(currentNs: Long) {
        val iterator = pendingRoutes.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val ageNs = currentNs - entry.value.createdAtNs
            if (ageNs >= PENDING_ROUTE_TTL_NS) {
                iterator.remove()
            }
        }
    }
}
