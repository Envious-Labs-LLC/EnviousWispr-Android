package com.envi.wispr.providers

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Which cloud polish failures are worth a second and third attempt (#4), the macOS `LLMRetryPolicy` and
 * `PolishFailureReason.isRetryable` rules. Precedence, in this order: cancellation stops; a body signal
 * stops (a rejected key, no credits, too long, blocked: retrying spends the user's account for nothing);
 * an OBSERVED status decides (5xx; 429 when the adapter says so, which Gemini does not because its 429
 * cannot be told from an exhausted quota); otherwise the transport kind decides (no network and a timeout
 * are transient). Status decides eligibility only; it never reclassifies the failure the service receives.
 * The provider-independent skeleton lives here once; each [ProviderAdapter.isRetryable] calls it with its
 * own 429 decision (#189).
 */
internal object ProviderRetryPolicy {
    const val MAX_RETRY_AFTER_MS = 120_000L

    fun isRetryable(failure: ProviderPolishResult.Failure, retryRateLimit: Boolean): Boolean {
        if (failure.signal != null) return false
        // Kinds that a second attempt cannot change, whatever status came with them: a refused
        // configuration, a body that did not parse or was too large to read, a redirect, a cancel.
        when (failure.kind) {
            ProviderFailureKind.CANCELLED,
            ProviderFailureKind.NO_API_KEY,
            ProviderFailureKind.INVALID_CONFIGURATION,
            ProviderFailureKind.MALFORMED_RESPONSE,
            ProviderFailureKind.RESPONSE_TOO_LARGE,
            ProviderFailureKind.REDIRECT_REJECTED,
            -> return false
            ProviderFailureKind.NETWORK, ProviderFailureKind.TIMEOUT, ProviderFailureKind.HTTP_ERROR -> Unit
        }
        val status = failure.statusCode
        if (status != null) return status in 500..599 || (status == 429 && retryRateLimit)
        return failure.kind == ProviderFailureKind.NETWORK || failure.kind == ProviderFailureKind.TIMEOUT
    }

    /**
     * Parses an HTTP `Retry-After` header (non-negative delta-seconds or RFC 1123 HTTP-date),
     * clamped to `0L..MAX_RETRY_AFTER_MS`. Returns null on missing or unparseable values.
     */
    fun parseRetryAfterMs(headerValue: String, nowEpochMs: Long = System.currentTimeMillis()): Long? {
        val trimmed = headerValue.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.all { it in '0'..'9' }) {
            val seconds = trimmed.toLongOrNull() ?: return MAX_RETRY_AFTER_MS
            val maxSeconds = MAX_RETRY_AFTER_MS / 1_000L
            return if (seconds >= maxSeconds) MAX_RETRY_AFTER_MS else seconds * 1_000L
        }
        val targetMs = runCatching {
            ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        }.getOrNull() ?: return null
        return (targetMs - nowEpochMs).coerceIn(0L, MAX_RETRY_AFTER_MS)
    }

    /**
     * Bounded ±20% equal jitter around [baseDelayMs], honoring [retryAfterMs] when larger.
     * [jitterUnit] is clamped to `[0.0, 1.0]` (`0.0` = `-20%`, `0.5` = exact, `1.0` = `+20%`).
     */
    fun backoffDelayMs(baseDelayMs: Long, retryAfterMs: Long?, jitterUnit: Double): Long {
        val safeBase = baseDelayMs.coerceAtLeast(0L)
        val clampedUnit = if (jitterUnit.isFinite()) jitterUnit.coerceIn(0.0, 1.0) else 0.5
        val jitteredBase = Math.round(safeBase * (0.8 + 0.4 * clampedUnit))
        val retryAfter = retryAfterMs?.coerceIn(0L, MAX_RETRY_AFTER_MS) ?: 0L
        return maxOf(jitteredBase, retryAfter)
    }
}
