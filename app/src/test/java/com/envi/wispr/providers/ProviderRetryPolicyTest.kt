package com.envi.wispr.providers

import com.envi.wispr.providers.ProviderPolishResult.Failure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Product Outcome: when this fails a momentary outage drops the polish, or a rejected key is retried
 * three times against the user's account.
 */
class ProviderRetryPolicyTest {
    @Test fun transientStatusesRetryExceptGeminisAmbiguousLimit() {
        assertTrue(ProviderAdapters.of(Provider.OPENAI).isRetryable(Failure(ProviderFailureKind.HTTP_ERROR, 429)))
        assertTrue(ProviderAdapters.of(Provider.CLAUDE).isRetryable(Failure(ProviderFailureKind.HTTP_ERROR, 429)))
        assertFalse(ProviderAdapters.of(Provider.GEMINI).isRetryable(Failure(ProviderFailureKind.HTTP_ERROR, 429)))
        assertTrue(ProviderAdapters.of(Provider.GEMINI).isRetryable(Failure(ProviderFailureKind.HTTP_ERROR, 503)))
        assertTrue(ProviderAdapters.of(Provider.CLAUDE).isRetryable(Failure(ProviderFailureKind.HTTP_ERROR, 529)))
    }

    @Test fun keyCreditContentAndConfigurationFailuresNeverRetry() {
        listOf(400, 401, 402, 403, 404, 413).forEach {
            assertFalse("$it", ProviderAdapters.of(Provider.OPENAI).isRetryable(Failure(ProviderFailureKind.HTTP_ERROR, it)))
        }
        ProviderErrorSignal.entries.forEach { signal ->
            assertFalse("$signal on 429", ProviderAdapters.of(Provider.OPENAI).isRetryable(Failure(ProviderFailureKind.HTTP_ERROR, 429, signal)))
            assertFalse("$signal on 503", ProviderAdapters.of(Provider.OPENAI).isRetryable(Failure(ProviderFailureKind.HTTP_ERROR, 503, signal)))
        }
        listOf(
            ProviderFailureKind.NO_API_KEY, ProviderFailureKind.INVALID_CONFIGURATION, ProviderFailureKind.CANCELLED,
            ProviderFailureKind.MALFORMED_RESPONSE, ProviderFailureKind.RESPONSE_TOO_LARGE, ProviderFailureKind.REDIRECT_REJECTED,
        ).forEach { assertFalse("$it", ProviderAdapters.of(Provider.OPENAI).isRetryable(Failure(it))) }
    }

    @Test fun transportFailuresRetryUnlessAnObservedStatusSaysOtherwise() {
        assertTrue(ProviderAdapters.of(Provider.OPENAI).isRetryable(Failure(ProviderFailureKind.NETWORK)))
        assertTrue(ProviderAdapters.of(Provider.OPENAI).isRetryable(Failure(ProviderFailureKind.TIMEOUT)))
        // A read that stalled AFTER a 401 arrived: the status decides, and it says stop.
        assertFalse(ProviderAdapters.of(Provider.OPENAI).isRetryable(Failure(ProviderFailureKind.TIMEOUT, 401)))
        assertTrue(ProviderAdapters.of(Provider.OPENAI).isRetryable(Failure(ProviderFailureKind.TIMEOUT, 503)))
        assertFalse(ProviderAdapters.of(Provider.OPENAI).isRetryable(Failure(ProviderFailureKind.CANCELLED, 503)))
        // An oversized or unreadable body under a 5xx is still that body: a second download cannot change it.
        assertFalse(ProviderAdapters.of(Provider.OPENAI).isRetryable(Failure(ProviderFailureKind.RESPONSE_TOO_LARGE, 503)))
        assertFalse(ProviderAdapters.of(Provider.OPENAI).isRetryable(Failure(ProviderFailureKind.MALFORMED_RESPONSE, 503)))
        assertFalse(ProviderAdapters.of(Provider.OPENAI).isRetryable(Failure(ProviderFailureKind.REDIRECT_REJECTED, 503)))
    }

    /**
     * Product Outcome (NET-06): Retry-After header parsing supports delta-seconds and RFC-1123 dates,
     * clamps extreme values, and applies bounded ±20% jitter without undercutting server Retry-After.
     */
    @Test fun parseRetryAfterSupportsDeltaSecondsHttpDateAndClampsWithBoundedJitter() {
        assertEquals(0L, ProviderRetryPolicy.parseRetryAfterMs("0"))
        assertEquals(45_000L, ProviderRetryPolicy.parseRetryAfterMs("45"))
        assertEquals(120_000L, ProviderRetryPolicy.parseRetryAfterMs("999"))
        assertEquals(120_000L, ProviderRetryPolicy.parseRetryAfterMs("999999999999999999999999"))
        assertNull(ProviderRetryPolicy.parseRetryAfterMs(""))
        assertNull(ProviderRetryPolicy.parseRetryAfterMs("-5"))
        assertNull(ProviderRetryPolicy.parseRetryAfterMs("garbage"))

        val nowMs = 1_798_329_600_000L // 2026-12-27T00:00:00Z
        val futureDate = DateTimeFormatter.RFC_1123_DATE_TIME.format(
            Instant.ofEpochMilli(nowMs + 30_000L).atOffset(ZoneOffset.UTC),
        )
        val pastDate = DateTimeFormatter.RFC_1123_DATE_TIME.format(
            Instant.ofEpochMilli(nowMs - 10_000L).atOffset(ZoneOffset.UTC),
        )
        val farFutureDate = DateTimeFormatter.RFC_1123_DATE_TIME.format(
            Instant.ofEpochMilli(nowMs + 600_000L).atOffset(ZoneOffset.UTC),
        )
        assertEquals(30_000L, ProviderRetryPolicy.parseRetryAfterMs(futureDate, nowEpochMs = nowMs))
        assertEquals(0L, ProviderRetryPolicy.parseRetryAfterMs(pastDate, nowEpochMs = nowMs))
        assertEquals(120_000L, ProviderRetryPolicy.parseRetryAfterMs(farFutureDate, nowEpochMs = nowMs))

        assertEquals(45_000L, ProviderRetryPolicy.backoffDelayMs(1_000L, 45_000L, 0.5))
        assertEquals(800L, ProviderRetryPolicy.backoffDelayMs(1_000L, null, 0.0))
        assertEquals(1_000L, ProviderRetryPolicy.backoffDelayMs(1_000L, null, 0.5))
        assertEquals(1_200L, ProviderRetryPolicy.backoffDelayMs(1_000L, null, 1.0))
    }
}
