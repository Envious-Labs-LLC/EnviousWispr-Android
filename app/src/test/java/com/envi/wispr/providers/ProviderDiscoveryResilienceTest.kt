package com.envi.wispr.providers

import com.envi.wispr.polish.PolishFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Product Outcome (W2-01: NET-03, NET-05, NET-07, per-probe ExecutionException):
 * when this fails, a single throwing probe wipes the entire discovered model list, a captive portal's
 * 200 HTML page overwrites cached working models as UNAVAILABLE, pasted non-ASCII keys reach the wire,
 * overlapping discovery continues probing after cancellation, or rate limits mark models AVAILABLE
 * instead of stopping queued probes.
 */
class ProviderDiscoveryResilienceTest {

    @Test fun singleProbeExecutionExceptionMarksOnlyThatModelUnverifiedAndKeepsRemainingListedModels() {
        val warnings = Collections.synchronizedList(mutableListOf<String>())
        val transport = object : ProviderTransport {
            override fun run(
                plan: RequestPlan,
                cancellation: ProviderCancellation,
                overallTimeoutMs: Int,
                connectTimeoutMs: Int,
                readTimeoutMs: Int,
            ): Transport {
                if (plan.method == "GET") {
                    return Transport.Response(200, openAiList("gpt-5.4-mini", "gpt-5.4-boom", "gpt-5.4-nano"), contentType = "application/json")
                }
                val body = plan.body.orEmpty()
                if (body.contains("\"gpt-5.4-boom\"")) {
                    throw RuntimeException("secret-bearing-exception-detail")
                }
                return Transport.Response(200, okBody(Provider.OPENAI), contentType = "application/json")
            }
        }
        val client = ProviderModelDiscoveryClient(
            transport = transport,
            logInfo = {},
            logWarn = { warnings += it },
        )

        val result = client.discoverModels(Provider.OPENAI, "sk-valid")
        assertTrue("expected Listed rather than Refused, got $result", result is ProviderDiscovery.Listed)
        val access = (result as ProviderDiscovery.Listed).models.associate { it.id to it.access }
        assertEquals(ModelAccess.AVAILABLE, access["gpt-5.4-mini"])
        assertEquals(ModelAccess.AVAILABLE, access["gpt-5.4-nano"])
        assertEquals(ModelAccess.UNVERIFIED, access["gpt-5.4-boom"])
        assertTrue("expected class-name warning for failed probe, got $warnings", warnings.any { it.contains("RuntimeException") })
        assertTrue("warning must never include exception message text", warnings.none { it.contains("secret-bearing-exception-detail") })
    }

    @Test fun captivePortalHtml200MarksProbesUnverifiedAndPreservesCachedAvailableModels() {
        val probeCalls = AtomicInteger()
        val transport = object : ProviderTransport {
            override fun run(
                plan: RequestPlan,
                cancellation: ProviderCancellation,
                overallTimeoutMs: Int,
                connectTimeoutMs: Int,
                readTimeoutMs: Int,
            ): Transport {
                if (plan.method == "GET") {
                    return Transport.Response(200, openAiList("gpt-5.4-mini", "gpt-5.4-nano"), contentType = "application/json")
                }
                probeCalls.incrementAndGet()
                return Transport.Response(200, "<html><body>Hotel Wi-Fi Login</body></html>", contentType = "text/html")
            }
        }
        val client = ProviderModelDiscoveryClient(transport = transport, logInfo = {}, logWarn = {})
        val fresh = (client.discoverModels(Provider.OPENAI, "sk-valid") as ProviderDiscovery.Listed).models
        assertEquals(mapOf("gpt-5.4-mini" to ModelAccess.UNVERIFIED, "gpt-5.4-nano" to ModelAccess.UNVERIFIED), fresh.associate { it.id to it.access })
        assertEquals("captive-portal HTML 200 must never trigger MORE_OUTPUT retries", 2, probeCalls.get())

        val cachedAvailable = listOf(
            DiscoveredModel("gpt-5.4-mini", "Gpt 5.4 Mini", ModelAccess.AVAILABLE, true),
            DiscoveredModel("gpt-5.4-nano", "Gpt 5.4 Nano", ModelAccess.AVAILABLE, true),
        )
        val merged = ModelListRules.mergeAccess(fresh, cachedAvailable)
        assertEquals(mapOf("gpt-5.4-mini" to ModelAccess.AVAILABLE, "gpt-5.4-nano" to ModelAccess.AVAILABLE), merged.associate { it.id to it.access })

        // A captive portal intercepting the list GET itself with 200 text/html must refuse cleanly.
        val htmlListClient = ProviderModelDiscoveryClient(
            transport = object : ProviderTransport {
                override fun run(
                    plan: RequestPlan,
                    cancellation: ProviderCancellation,
                    overallTimeoutMs: Int,
                    connectTimeoutMs: Int,
                    readTimeoutMs: Int,
                ): Transport = Transport.Response(200, "{\"data\":[{\"id\":\"gpt-5.4-mini\"}]}", contentType = "text/html")
            },
            logInfo = {},
            logWarn = {},
        )
        assertEquals(
            ProviderDiscovery.Refused(ProviderKeyCheck.Unverified(PolishFailure.BAD_REQUEST, 200)),
            htmlListClient.discoverModels(Provider.OPENAI, "sk-valid"),
        )

        // Non-ASCII and interior-whitespace keys are refused before touching transport.
        val invalidKeys = listOf("sk-\u200Babc", "sk-\u00A0abc", "sk\u2014abc", "sk-\uD83D\uDE00", "sk-a b", "sk-\r\nEvil")
        val noCallTransport = object : ProviderTransport {
            val calls = AtomicInteger()
            override fun run(
                plan: RequestPlan,
                cancellation: ProviderCancellation,
                overallTimeoutMs: Int,
                connectTimeoutMs: Int,
                readTimeoutMs: Int,
            ): Transport {
                calls.incrementAndGet()
                return Transport.Response(200, openAiList("gpt-5.4-mini"))
            }
        }
        val validatorClient = ProviderModelDiscoveryClient(transport = noCallTransport, logInfo = {}, logWarn = {})
        invalidKeys.forEach { bad ->
            assertFalse("expected invalid key chars for $bad", ProviderConfigurationValidator.hasValidApiKeyChars(bad))
            assertEquals(
                ValidationResult.Invalid(ValidationReason.API_KEY_MUST_NOT_CONTAIN_CONTROL_CHARACTERS),
                ProviderConfigurationValidator.validate(ProviderConfiguration(Provider.OPENAI), bad),
            )
            assertEquals(ProviderKeyCheck.Unverified(PolishFailure.BAD_REQUEST), validatorClient.check(Provider.OPENAI, bad))
            assertEquals(
                ProviderDiscovery.Refused(ProviderKeyCheck.Unverified(PolishFailure.BAD_REQUEST)),
                validatorClient.discoverModels(Provider.OPENAI, bad),
            )
        }
        assertEquals("invalid keys must never reach transport", 0, noCallTransport.calls.get())
    }

    @Test fun cancellationStopsQueuedProbesAndThreeConsecutive429sTripCircuitBreaker() {
        // (a) Cancelling ProviderCancellation after probe 1 starts stops queued probes out of 10.
        val models = Array(10) { "gpt-m$it" }
        val firstProbeEntered = CountDownLatch(1)
        val releaseProbes = CountDownLatch(1)
        val cancelProbeCalls = AtomicInteger()
        val cancellation = ProviderCancellation()
        val cancelTransport = object : ProviderTransport {
            override fun run(
                plan: RequestPlan,
                cancellation: ProviderCancellation,
                overallTimeoutMs: Int,
                connectTimeoutMs: Int,
                readTimeoutMs: Int,
            ): Transport {
                if (plan.method == "GET") {
                    return Transport.Response(200, openAiList(*models), contentType = "application/json")
                }
                cancelProbeCalls.incrementAndGet()
                firstProbeEntered.countDown()
                val cancelled = CountDownLatch(1)
                val reg = cancellation.onCancel { cancelled.countDown() }
                try {
                    cancelled.await(10, TimeUnit.SECONDS)
                    releaseProbes.await(10, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } finally {
                    reg.close()
                }
                return Transport.Failed(ProviderFailureKind.CANCELLED)
            }
        }
        val cancelClient = ProviderModelDiscoveryClient(transport = cancelTransport, logInfo = {}, logWarn = {})
        val caller = Executors.newSingleThreadExecutor()
        try {
            val future = caller.submit<ProviderDiscovery> {
                cancelClient.discoverModels(Provider.OPENAI, "sk-valid", cancellation)
            }
            assertTrue("first probe never started", firstProbeEntered.await(10, TimeUnit.SECONDS))
            cancellation.cancel()
            releaseProbes.countDown()
            val cancelledResult = future.get(10, TimeUnit.SECONDS)
            assertEquals(
                ProviderDiscovery.Refused(ProviderKeyCheck.Unverified(PolishFailure.UNEXPECTED)),
                cancelledResult,
            )
        } finally {
            releaseProbes.countDown()
            caller.shutdownNow()
            assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS))
            drainProbePool()
        }
        assertTrue(
            "expected cancellation to stop queued probes well below 10 (<= 3 in-flight workers), got ${cancelProbeCalls.get()}",
            cancelProbeCalls.get() in 1..3,
        )

        // (b) Three consecutive 429 responses trip the per-discovery circuit breaker and stop remaining probes.
        val rateLimitCalls = AtomicInteger()
        val rateLimitTransport = object : ProviderTransport {
            override fun run(
                plan: RequestPlan,
                cancellation: ProviderCancellation,
                overallTimeoutMs: Int,
                connectTimeoutMs: Int,
                readTimeoutMs: Int,
            ): Transport {
                if (plan.method == "GET") {
                    return Transport.Response(200, openAiList(*models), contentType = "application/json")
                }
                rateLimitCalls.incrementAndGet()
                return Transport.Response(429, "{\"error\":{\"message\":\"rate limited\"}}", contentType = "application/json")
            }
        }
        val rateLimitClient = ProviderModelDiscoveryClient(transport = rateLimitTransport, logInfo = {}, logWarn = {})
        val rateLimited = rateLimitClient.discoverModels(Provider.OPENAI, "sk-valid") as ProviderDiscovery.Listed
        assertEquals(10, rateLimited.models.size)
        assertTrue(rateLimited.models.all { it.access == ModelAccess.UNVERIFIED })
        assertTrue(
            "expected 429 circuit breaker to halt queued probes (3..5 calls), got ${rateLimitCalls.get()}",
            rateLimitCalls.get() in ProviderModelDiscoveryClient.MAX_CONSECUTIVE_429..5,
        )

        // (c) Claude 429/529 and Gemini generic 429 classify as UNVERIFIED (never AVAILABLE),
        // while Gemini's explicit "limit: 0" stays UNAVAILABLE.
        assertEquals(
            ProbeOutcome.Access(ModelAccess.UNVERIFIED),
            ClaudeAdapter.probeOutcome(429, "{}", ModelListRules.ProbeReply.INCONCLUSIVE),
        )
        assertEquals(
            ProbeOutcome.Access(ModelAccess.UNVERIFIED),
            ClaudeAdapter.probeOutcome(529, "{}", ModelListRules.ProbeReply.INCONCLUSIVE),
        )
        assertEquals(
            ProbeOutcome.Access(ModelAccess.UNVERIFIED),
            GeminiAdapter.probeOutcome(429, "{\"error\":{\"message\":\"Resource exhausted\"}}", ModelListRules.ProbeReply.INCONCLUSIVE),
        )
        assertEquals(
            ProbeOutcome.Access(ModelAccess.UNAVAILABLE),
            GeminiAdapter.probeOutcome(429, "{\"error\":{\"message\":\"Quota exceeded, limit: 0\"}}", ModelListRules.ProbeReply.INCONCLUSIVE),
        )

        // (d) Gemini per-model `limit: 0` refusals (UNAVAILABLE) must NOT trip the rate-limit circuit
        // breaker and must allow later working models in the same discovery to be probed.
        val geminiList = "{\"models\":[" + listOf(
            "gemini-2.5-pro",
            "gemini-2.5-pro-2",
            "gemini-2.5-pro-3",
            "gemini-2.5-pro-4",
            "gemini-2.5-pro-5",
            "gemini-3.6-flash",
        ).joinToString(",") {
            "{\"name\":\"models/$it\",\"displayName\":\"$it\",\"supportedGenerationMethods\":[\"generateContent\"]}"
        } + "]}"
        val geminiTransport = object : ProviderTransport {
            override fun run(
                plan: RequestPlan,
                cancellation: ProviderCancellation,
                overallTimeoutMs: Int,
                connectTimeoutMs: Int,
                readTimeoutMs: Int,
            ): Transport {
                if (plan.method == "GET") {
                    return Transport.Response(200, geminiList, contentType = "application/json")
                }
                return if (plan.url.toString().contains("gemini-3.6-flash")) {
                    Transport.Response(200, okBody(Provider.GEMINI), contentType = "application/json")
                } else {
                    Transport.Response(429, "{\"error\":{\"message\":\"Quota exceeded, limit: 0\"}}", contentType = "application/json")
                }
            }
        }
        val geminiClient = ProviderModelDiscoveryClient(transport = geminiTransport, logInfo = {}, logWarn = {})
        val geminiListed = (geminiClient.discoverModels(Provider.GEMINI, "AIza-valid") as ProviderDiscovery.Listed)
            .models.associate { it.id to it.access }
        assertEquals(ModelAccess.AVAILABLE, geminiListed["gemini-3.6-flash"])
        assertEquals(ModelAccess.UNAVAILABLE, geminiListed["gemini-2.5-pro"])
        assertEquals(ModelAccess.UNAVAILABLE, geminiListed["gemini-2.5-pro-4"])
    }

    private fun drainProbePool() {
        val pool = ProviderModelDiscoveryClient.PROBE_EXECUTOR as ThreadPoolExecutor
        val held = CountDownLatch(pool.corePoolSize)
        val markers = List(pool.corePoolSize) {
            pool.submit {
                held.countDown()
                check(held.await(10, TimeUnit.SECONDS)) { "fixture: probe workers did not drain" }
            }
        }
        try {
            markers.forEach { it.get(15, TimeUnit.SECONDS) }
        } finally {
            markers.forEach { it.cancel(true) }
        }
    }
}
