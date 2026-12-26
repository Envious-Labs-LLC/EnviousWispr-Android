package com.envi.wispr.providers

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome and Harness Contract rows for [ProviderPolishClient] over local loopback HTTP servers
 * (`ProviderTestServer.kt`): provider envelopes, auth headers, retry policy, privacy redaction, timeouts,
 * and cancellation.
 */
class ProviderPolishClientTest {
    /** Product Outcome: the real HTTP client carries the new model settings and parses their text replies. */
    @Test fun modernCloudModelsPolishThroughTheirActualAdaptersAndTransport() {
        data class Row(val provider: Provider, val model: String, val field: String, val setting: Map<String, String>, val response: String)
        val rows = listOf(
            Row(Provider.OPENAI, "gpt-6.1-sol", "reasoning", mapOf("effort" to "low"), "{\"output\":[{\"type\":\"reasoning\"},{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"Please send the deck today.\"}]}]}"),
            Row(Provider.GEMINI, "gemini-3.8-flash", "thinkingConfig", mapOf("thinkingLevel" to "low"), "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Please send the deck today.\"}]}}]}"),
            Row(Provider.CLAUDE, "claude-opus-5-5", "output_config", mapOf("effort" to "low"), "{\"content\":[{\"type\":\"thinking\",\"thinking\":\"hidden\"},{\"type\":\"text\",\"text\":\"Please send the deck today.\"}]}"),
        )
        rows.forEach { row ->
            withServer(row.response, inspect = { seen ->
                val root = ProviderJson.parseOrNull(seen.body)!!.root as Map<*, *>
                val fields = if (row.provider == Provider.GEMINI) root["generationConfig"] as Map<*, *> else root
                assertEquals(row.model, row.setting, fields[row.field])
            }) { endpoint ->
                val result = client(endpoint, row.provider).polish(ProviderPolishRequest(row.provider, row.model, "please send the deck today", "test-key"))
                assertEquals(row.model, ProviderPolishResult.Success("Please send the deck today."), result)
            }
        }
    }

    @Test fun openAiResponsesRequestUsesBearerAndParsesText() = withServer(
        response = "{\"output\":[{\"content\":[{\"type\":\"output_text\",\"text\":\"clean result\"}]}]}",
        inspect = { request ->
            assertEquals("POST", request.method)
            assertEquals("Bearer openai-test-key", request.headers["authorization"])
            assertEquals("application/json", request.headers["content-type"])
            val body = request.body
            assertTrue(body.contains("\"store\":false"))
            assertTrue(body.contains("Return only their cleaned-up text, nothing else."))
            assertTrue(body.contains("You are capturing their writing, not talking with them."))
            assertTrue(body.contains("line 1\\nline 2"))
        },
    ) { endpoint ->
        val result = client(endpoint).polish(
            ProviderPolishRequest(Provider.OPENAI, "gpt-test", "line 1\nline 2", "openai-test-key"),
        )
        assertEquals(ProviderPolishResult.Success("clean result"), result)
    }

    @Test fun openAiResponsesSkipsALeadingReasoningItemAndParsesTheMessageAfterIt() = withServer(
        // Regression for a real bug caught in code review: OpenAI's Responses API can place a
        // `reasoning` item before the assistant's own `message` item for a reasoning-capable model.
        // Reading a fixed `output[0]` breaks the moment that happens; this fixture reproduces it.
        response = "{\"output\":[" +
            "{\"type\":\"reasoning\",\"summary\":[]}," +
            "{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"clean result\"}]}" +
            "]}",
    ) { endpoint ->
        val result = client(endpoint).polish(
            ProviderPolishRequest(Provider.OPENAI, "gpt-5-mini", "line 1\nline 2", "openai-test-key"),
        )
        assertEquals(ProviderPolishResult.Success("clean result"), result)
    }

    @Test fun geminiRequestUsesGoogleHeaderAndParsesCandidate() = withServer(
        response = "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"gemini result\"}]}}]}",
        inspect = { request ->
            assertEquals("gemini-test-key", request.headers["x-goog-api-key"])
            assertTrue(request.body.contains("systemInstruction"))
            assertTrue(request.body.contains("Return only their cleaned-up text, nothing else."))
            assertTrue(request.path.endsWith("/gemini-test:generateContent"))
        },
    ) { endpoint ->
        val result = client("$endpoint/v1beta/models/gemini-test:generateContent", Provider.GEMINI).polish(
            ProviderPolishRequest(Provider.GEMINI, "gemini-test", "hello", "gemini-test-key"),
        )
        assertEquals(ProviderPolishResult.Success("gemini result"), result)
    }

    @Test fun claudeRequestUsesRequiredHeadersAndParsesContentBlock() = withServer(
        response = "{\"content\":[{\"type\":\"text\",\"text\":\"claude result\"}]}",
        inspect = { request ->
            assertEquals("claude-test-key", request.headers["x-api-key"])
            assertEquals("2023-06-01", request.headers["anthropic-version"])
            assertTrue(request.body.contains("\"system\":"))
            assertTrue(request.body.contains("Return only their cleaned-up text, nothing else."))
        },
    ) { endpoint ->
        val result = client(endpoint, Provider.CLAUDE).polish(
            ProviderPolishRequest(Provider.CLAUDE, "claude-test", "hello", "claude-test-key"),
        )
        assertEquals(ProviderPolishResult.Success("claude result"), result)
    }

    @Test fun selfHostedOllamaStaysUnderValidatedBasePath() = withServer(
        response = "{\"message\":{\"role\":\"assistant\",\"content\":\"ollama result\"}}",
        inspect = { request ->
            assertEquals("/configured/api/chat", request.path)
            assertEquals("Bearer local-test-key", request.headers["authorization"])
            assertTrue(request.body.contains("\"role\":\"system\""))
            assertTrue(request.body.contains("Return only their cleaned-up text, nothing else."))
        },
        basePath = "/configured",
    ) { endpoint ->
        val result = client(endpoint).polish(
            ProviderPolishRequest(
                provider = Provider.SELF_HOSTED_POLISH,
                model = "llama3.2",
                prompt = "hello",
                apiKey = "local-test-key",
                endpoint = endpoint,
                selfHostedProtocol = SelfHostedProtocol.OLLAMA,
            ),
        )
        assertEquals(ProviderPolishResult.Success("ollama result"), result)
    }

    @Test fun noApiKeyFailsBeforeOpeningNetwork() {
        val requests = AtomicInteger()
        withServer(
            response = "{\"output\":[]}",
            inspect = { requests.incrementAndGet() },
        ) { endpoint ->
            val result = client(endpoint).polish(
                ProviderPolishRequest(Provider.OPENAI, "gpt-test", "hello"),
            )
            assertEquals(ProviderPolishResult.Failure(ProviderFailureKind.NO_API_KEY), result)
        }
        assertEquals(0, requests.get())
    }

    @Test fun malformedAndOversizedResponsesAreTypedFailures() {
        withServer(response = "not-json") { endpoint ->
            val result = client(endpoint).polish(request(endpoint))
            assertEquals(ProviderPolishResult.Failure(ProviderFailureKind.MALFORMED_RESPONSE), result)
        }
        withServer(response = "x".repeat(600_000)) { endpoint ->
            val result = client(endpoint).polish(request(endpoint))
            assertEquals(ProviderPolishResult.Failure(ProviderFailureKind.RESPONSE_TOO_LARGE, 200), result)
        }
    }

    @Test fun redirectsAreNeverFollowed() {
        val redirectedRequests = AtomicInteger()
        withServer(
            status = 302,
            response = "",
            headers = mapOf("Location" to "http://127.0.0.1:1/secret"),
            inspect = { redirectedRequests.incrementAndGet() },
        ) { endpoint ->
            val result = client(endpoint).polish(request(endpoint))
            assertEquals(ProviderPolishResult.Failure(ProviderFailureKind.REDIRECT_REJECTED, 302), result)
        }
        assertEquals(1, redirectedRequests.get())
    }

    @Test fun providerHttpErrorsDoNotExposeOrParseErrorBodies() = withServer(
        status = 401,
        response = "{\"error\":{\"message\":\"secret-bearing provider error\"}}",
    ) { endpoint ->
        val result = client(endpoint).polish(request(endpoint))
        assertEquals(ProviderPolishResult.Failure(ProviderFailureKind.HTTP_ERROR, 401), result)
        assertFalse(result.toString().contains("secret-bearing"))
    }

    @Test fun anEmptyBodiedHttpErrorKeepsItsStatusRatherThanReadingAsUnreachable() = withServer(
        status = 401,
        response = "",
    ) { endpoint ->
        assertEquals(ProviderPolishResult.Failure(ProviderFailureKind.HTTP_ERROR, 401), client(endpoint).polish(request(endpoint)))
    }

    @Test fun claudeAsksForTheSameOutputBudgetAsMacOs() = withServer(
        response = "{\"content\":[{\"type\":\"text\",\"text\":\"hello there\"}]}",
        inspect = { request -> assertTrue(request.body.contains("\"max_tokens\":8192,")) },
    ) { endpoint ->
        val result = client(endpoint, Provider.CLAUDE).polish(ProviderPolishRequest(Provider.CLAUDE, "claude-test", "hello", "test-key"))
        assertEquals(ProviderPolishResult.Success("hello there"), result)
    }

    @Test fun backticksInsideASentenceAreTheUsersWordsButALeadingFenceIsAWrapper() {
        assertTrue(ProviderPolishPrompt.isTranscriptOnly("use the ``` fence to quote code"))
        assertFalse(ProviderPolishPrompt.isTranscriptOnly("```\nhello\n```"))
        assertFalse(ProviderPolishPrompt.isTranscriptOnly("```text hello```"))
    }

    @Test fun anErrorBodyBecomesOnlyAClosedSignalOverTheWire() = withServer(
        status = 429,
        response = "{\"error\":{\"type\":\"insufficient_quota\",\"message\":\"secret-bearing quota text\"}}",
    ) { endpoint ->
        val result = client(endpoint).polish(request(endpoint))
        assertEquals(ProviderPolishResult.Failure(ProviderFailureKind.HTTP_ERROR, 429, ProviderErrorSignal.OUT_OF_CREDITS), result)
        assertFalse(result.toString().contains("secret-bearing"))
    }

    @Test fun anOversizedErrorBodyKeepsItsOwnKindWithTheStatus() = withServer(
        status = 500,
        response = "x".repeat(600 * 1024),
    ) { endpoint ->
        val result = client(endpoint).polish(request(endpoint))
        assertEquals(ProviderPolishResult.Failure(ProviderFailureKind.RESPONSE_TOO_LARGE, 500), result)
    }

    @Test fun commentaryWrappersAreRejectedForDeterministicFallback() = withServer(
        response = "{\"output\":[{\"content\":[{\"type\":\"output_text\",\"text\":\"Here is the polished transcript: hello\"}]}]}",
    ) { endpoint ->
        val result = client(endpoint).polish(request(endpoint))
        assertEquals(ProviderPolishResult.Failure(ProviderFailureKind.MALFORMED_RESPONSE), result)
    }

    @Test fun reasoningBlocksAreRemovedBeforeTypedSuccess() = withServer(
        response = "{\"output\":[{\"content\":[{\"type\":\"output_text\",\"text\":\"<think>internal</think>hello\"}]}]}",
    ) { endpoint ->
        val result = client(endpoint).polish(request(endpoint))
        assertEquals(ProviderPolishResult.Success("hello"), result)
    }

    @Test fun requestAndResultToStringsDoNotContainSecretsOrTranscript() {
        val request = ProviderPolishRequest(Provider.OPENAI, "gpt-test", "private transcript", "private-key")
        val result = ProviderPolishResult.Success("private response")
        assertFalse(request.toString().contains("private transcript"))
        assertFalse(request.toString().contains("private-key"))
        assertFalse(result.toString().contains("private response"))
    }

    /** The server never answers (closing it interrupts the wait), so neither result can race a reply (#584). */
    @Test fun timeoutAndCancellationRemainDistinctTypedFailures() {
        val never = CountDownLatch(1)
        withServer(response = "unused", inspect = { never.await() }) { endpoint ->
            val timed = client(endpoint, connect = 100, read = 100, overall = 250).polish(request(endpoint))
            assertEquals(ProviderPolishResult.Failure(ProviderFailureKind.TIMEOUT), timed)
        }

        val arrived = CountDownLatch(1)
        withServer(response = "unused", inspect = { arrived.countDown(); never.await() }) { endpoint ->
            val cancellation = ProviderCancellation()
            val result = Executors.newSingleThreadExecutor().use { executor ->
                // deadline-fallback: 30 s is far past any load stall, so only the cancel can end the request.
                val future = executor.submit<ProviderPolishResult> { client(endpoint, read = 30_000, overall = 30_000).polish(request(endpoint), cancellation) }
                assertTrue(arrived.await(20, TimeUnit.SECONDS))
                cancellation.cancel()
                future.get(20, TimeUnit.SECONDS)
            }
            assertEquals(ProviderPolishResult.Failure(ProviderFailureKind.CANCELLED), result)
        }
    }

    @Test fun overallTimeoutBoundsSlowMultiChunkResponse() {
        val firstChunkSent = CountDownLatch(1)
        val release = CountDownLatch(1)
        withServer(
            response = "{\"output\":[{\"content\":[{\"text\":\"late\"}]}]}",
            afterFirstChunk = {
                firstChunkSent.countDown()
                release.await(30, TimeUnit.SECONDS)
            },
        ) { endpoint ->
            try {
                // readTimeoutMs (30 s) is far past the fail-fast bound (5 s), so only overall (250 ms) can end the call.
                val executor = Executors.newSingleThreadExecutor()
                val result = try {
                    val future = executor.submit<ProviderPolishResult> {
                        client(endpoint, connect = 5_000, read = 30_000, overall = 250).polish(request(endpoint))
                    }
                    try {
                        future.get(5, TimeUnit.SECONDS)
                    } finally {
                        future.cancel(true)
                    }
                } finally {
                    executor.shutdownNow()
                }
                assertTrue("server did not reach mid-body pause before timeout", firstChunkSent.await(5, TimeUnit.SECONDS))
                // The socket read timeout (bounded by the overall deadline) and the outer deadline race; whichever
                // wins, the kind is TIMEOUT. Since #61 the inner path keeps the status it had already seen (200).
                assertTrue("$result", result is ProviderPolishResult.Failure && result.kind == ProviderFailureKind.TIMEOUT && result.statusCode in setOf(null, 200))
            } finally {
                release.countDown()
                drainWorkers(HttpProviderTransport.REQUEST_EXECUTOR)
            }
        }
    }

    @Test fun cancellationRegistrationRaceAlwaysInvokesCallback() {
        repeat(100) {
            val cancellation = ProviderCancellation()
            val callbackCount = AtomicInteger()
            val ready = CountDownLatch(1)
            val release = CountDownLatch(1)
            val executor = Executors.newFixedThreadPool(2)
            try {
                val registration = executor.submit {
                    ready.countDown()
                    release.await()
                    cancellation.onCancel { callbackCount.incrementAndGet() }
                }
                assertTrue(ready.await(1, TimeUnit.SECONDS))
                val cancel = executor.submit { cancellation.cancel() }
                release.countDown()
                registration.get(1, TimeUnit.SECONDS)
                cancel.get(1, TimeUnit.SECONDS)
                assertEquals(1, callbackCount.get())
            } finally {
                executor.shutdownNow()
            }
        }
    }

    private fun request(@Suppress("UNUSED_PARAMETER") endpoint: String) = ProviderPolishRequest(
        Provider.OPENAI,
        "gpt-test",
        "hello",
        "test-key",
    )

    private fun client(
        endpoint: String,
        provider: Provider = Provider.OPENAI,
        connect: Int = 2_000,
        read: Int = 2_000,
        overall: Int = 4_000,
    ) = ProviderPolishClient(
        // The older single-attempt cases: no retries, no Android logger on the JVM.
        maxRetries = 0,
        logInfo = {},
        logWarn = {},
        connectTimeoutMs = connect,
        readTimeoutMs = read,
        overallTimeoutMs = overall,
        endpointOverrides = mapOf(provider to endpoint),
    )

    // ---- The fixed prompt and the retry policy (#2, #3, #4).

    private fun retrying(
        base: String,
        provider: Provider,
        delaysMs: List<Long> = listOf(20L, 40L),
        overall: Int = 5_000,
        read: Int = 2_000,
        logWarn: (String) -> Unit = {},
    ) = ProviderPolishClient(
        connectTimeoutMs = 2_000,
        readTimeoutMs = read,
        overallTimeoutMs = overall,
        endpointOverrides = mapOf(provider to base),
        logInfo = {},
        logWarn = logWarn,
        retryDelaysMs = delaysMs,
    )

    @Test fun theFourBodiesCarryTheAssembledPromptInTheRightPlaces() {
        val transcript = "please send the deck to finance today"
        val system = ProviderPolishPrompt.systemInstruction(transcript)
        val user = ProviderPolishPrompt.userMessage(transcript)
        listOf(Provider.OPENAI, Provider.GEMINI, Provider.CLAUDE).forEach { provider ->
            var body = ""
            withServer(okBody(provider), inspect = { body = it.body }) { base ->
                retrying(base, provider).polish(ProviderPolishRequest(provider, "m", transcript, apiKey = "k"))
            }
            when (provider) {
                Provider.OPENAI -> { assertTrue(body, body.contains("\"instructions\":" + jsonQuoted(system))); assertTrue(body, body.contains("\"input\":" + jsonQuoted(user))) }
                Provider.GEMINI -> { assertTrue(body, body.contains("\"systemInstruction\":{\"parts\":[{\"text\":" + jsonQuoted(system))); assertTrue(body, body.contains("\"contents\":[{\"parts\":[{\"text\":" + jsonQuoted(user))) }
                Provider.CLAUDE -> { assertTrue(body, body.contains("\"system\":" + jsonQuoted(system))); assertTrue(body, body.contains("\"messages\":[{\"role\":\"user\",\"content\":" + jsonQuoted(user))) }
                Provider.SELF_HOSTED_POLISH -> Unit
            }
            assertEquals("the transcript appears exactly once, inside the user message", 1, body.split(jsonQuoted(user)).size - 1)
        }
        assertTrue(system.endsWith("only minimal punctuation fixes."))
        var hosted = ""
        withServer(okBody(Provider.SELF_HOSTED_POLISH), basePath = "/configured", inspect = { hosted = it.body }) { base ->
            retrying(base, Provider.SELF_HOSTED_POLISH).polish(ProviderPolishRequest(Provider.SELF_HOSTED_POLISH, "llama3.2", transcript, apiKey = "k", endpoint = base))
        }
        assertTrue(hosted, hosted.contains("{\"role\":\"system\",\"content\":" + jsonQuoted(system) + "}"))
        assertTrue(hosted, hosted.contains("{\"role\":\"user\",\"content\":" + jsonQuoted(user) + "}"))
    }

    @Test fun anEchoedLabelIsMalformedAndFallsBack() = withServer("{\"output\":[{\"content\":[{\"text\":\"Transcript to clean:\\n\\nhello there\"}]}]}") { base ->
        assertEquals(ProviderPolishResult.Failure(ProviderFailureKind.MALFORMED_RESPONSE), retrying(base, Provider.OPENAI).polish(ProviderPolishRequest(Provider.OPENAI, "m", "hello there", apiKey = "k")))
    }

    @Test fun aTransientFailureIsRetriedAndThenSucceeds() {
        val calls = AtomicInteger()
        ScriptedServer({ _ -> if (calls.incrementAndGet() == 1) 503 to "{}" else 200 to okBody(Provider.OPENAI) }).use { server ->
            val started = System.nanoTime()
            val result = retrying(server.base, Provider.OPENAI).polish(ProviderPolishRequest(Provider.OPENAI, "m", "some words to polish here", apiKey = "k"))
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertEquals(ProviderPolishResult.Success("clean result"), result)
            assertEquals(2, server.requests.size)
            assertTrue("took ${elapsedMs}ms", elapsedMs >= 20)
        }
        val calls2 = AtomicInteger()
        ScriptedServer({ _ -> if (calls2.incrementAndGet() == 1) 429 to "{}" else 200 to okBody(Provider.OPENAI) }).use { server ->
            assertEquals(ProviderPolishResult.Success("clean result"), retrying(server.base, Provider.OPENAI).polish(ProviderPolishRequest(Provider.OPENAI, "m", "some words to polish here", apiKey = "k")))
            assertEquals(2, server.requests.size)
        }
    }

    @Test fun retriesStopAtTwoAndReportTheLastFailure() {
        ScriptedServer({ _ -> 503 to "{}" }).use { server ->
            assertEquals(ProviderPolishResult.Failure(ProviderFailureKind.HTTP_ERROR, 503, null), retrying(server.base, Provider.OPENAI).polish(ProviderPolishRequest(Provider.OPENAI, "m", "some words to polish here", apiKey = "k")))
            assertEquals(3, server.requests.size)
        }
    }

    @Test fun nonRetryableAnswersMakeOneRequest() {
        val cases = listOf(
            Triple(Provider.GEMINI, 429, "{}"),
            Triple(Provider.OPENAI, 401, "{}"),
            Triple(Provider.OPENAI, 429, "{\"error\":{\"code\":\"insufficient_quota\"}}"),
            Triple(Provider.GEMINI, 400, "{\"error\":{\"details\":[{\"reason\":\"API_KEY_INVALID\"}]}}"),
            Triple(Provider.CLAUDE, 400, "{\"error\":{\"message\":\"prompt is too long\"}}"),
            Triple(Provider.OPENAI, 400, "{\"error\":{\"code\":\"content_filter\"}}"),
            Triple(Provider.OPENAI, 404, "{}"),
        )
        cases.forEach { (provider, status, body) ->
            ScriptedServer({ _ -> status to body }).use { server ->
                val result = retrying(server.base, provider).polish(ProviderPolishRequest(provider, "m", "some words to polish here", apiKey = "k"))
                assertTrue("$provider $status: $result", result is ProviderPolishResult.Failure && result.statusCode == status)
                assertEquals("$provider $status", 1, server.requests.size)
            }
        }
    }

    @Test fun aStalledBodyAfterA401MakesOneRequestAndStaysATimeout() {
        val requests = AtomicInteger()
        val firstChunkSent = CountDownLatch(1)
        val release = CountDownLatch(1)
        withServer(
            response = "x".repeat(64),
            status = 401,
            afterFirstChunk = {
                firstChunkSent.countDown()
                release.await(30, TimeUnit.SECONDS)
            },
            inspect = { requests.incrementAndGet() },
        ) { base ->
            try {
                val result = retrying(base, Provider.OPENAI, read = 300).polish(ProviderPolishRequest(Provider.OPENAI, "m", "some words to polish here", apiKey = "k"))
                assertTrue("server did not send 401 first chunk before read timeout", firstChunkSent.await(5, TimeUnit.SECONDS))
                assertEquals(ProviderPolishResult.Failure(ProviderFailureKind.TIMEOUT, 401, null), result)
                assertEquals(1, requests.get())
            } finally {
                release.countDown()
                drainWorkers(HttpProviderTransport.REQUEST_EXECUTOR)
            }
        }
    }

    @Test fun aCancelDuringTheDelayStopsWithOneRequest() {
        ScriptedServer({ _ -> 503 to "{}" }).use { server ->
            val enteringDelay = CountDownLatch(1)
            val cancellation = ProviderCancellation()
            // 20 s delay far exceeds the 5 s fail-fast bound, so only cancellation can end the call in time.
            val client = retrying(
                server.base,
                Provider.OPENAI,
                delaysMs = listOf(20_000L, 20_000L),
                overall = 25_000,
                logWarn = { line -> if (line.startsWith("Cloud retry ")) enteringDelay.countDown() },
            )
            val worker = Executors.newSingleThreadExecutor()
            val result = try {
                val future = worker.submit<ProviderPolishResult> {
                    client.polish(ProviderPolishRequest(Provider.OPENAI, "m", "some words to polish here", apiKey = "k"), cancellation)
                }
                try {
                    assertTrue("client never entered retry delay after first 503", enteringDelay.await(10, TimeUnit.SECONDS))
                    cancellation.cancel()
                    future.get(5, TimeUnit.SECONDS)
                } finally {
                    cancellation.cancel()
                    future.cancel(true)
                }
            } finally {
                worker.shutdownNow()
            }
            assertEquals(ProviderPolishResult.Failure(ProviderFailureKind.CANCELLED), result)
            assertEquals(1, server.requests.size)
        }
    }

    @Test fun aDeadlineSpentByTheFirstAttemptMakesNoRetry() {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        ScriptedServer({ _ ->
            arrived.countDown()
            release.await(30, TimeUnit.SECONDS)
            503 to "{}"
        }).use { server ->
            try {
                val result = retrying(server.base, Provider.OPENAI, overall = 250, read = 5_000).polish(ProviderPolishRequest(Provider.OPENAI, "m", "some words to polish here", apiKey = "k"))
                assertTrue("first attempt never reached server", arrived.await(5, TimeUnit.SECONDS))
                assertTrue("$result", result is ProviderPolishResult.Failure && result.kind == ProviderFailureKind.TIMEOUT)
                release.countDown()
                drainWorkers(HttpProviderTransport.REQUEST_EXECUTOR)
                assertEquals(1, server.requests.size)
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun aDelayThatWouldOutliveTheDeadlineIsNotTaken() {
        // The first attempt fails fast; the 15 s delay would end past the 10 s deadline, so the failure is
        // returned at once rather than slept through and reported as a timeout.
        ScriptedServer({ _ -> 503 to "{}" }).use { server ->
            val retryLogged = AtomicInteger()
            val client = retrying(
                server.base,
                Provider.OPENAI,
                delaysMs = listOf(15_000L, 15_000L),
                overall = 10_000,
                logWarn = { line -> if (line.startsWith("Cloud retry ")) retryLogged.incrementAndGet() },
            )
            val worker = Executors.newSingleThreadExecutor()
            val result = try {
                val future = worker.submit<ProviderPolishResult> {
                    client.polish(ProviderPolishRequest(Provider.OPENAI, "m", "some words to polish here", apiKey = "k"))
                }
                try {
                    future.get(5, TimeUnit.SECONDS)
                } finally {
                    future.cancel(true)
                }
            } finally {
                worker.shutdownNow()
            }
            assertEquals(ProviderPolishResult.Failure(ProviderFailureKind.HTTP_ERROR, 503, null), result)
            assertEquals(1, server.requests.size)
            assertEquals(0, retryLogged.get())
        }
    }

    @Test fun anOversizedAssembledBodyIsRefusedBeforeAnyRequest() {
        // Fits MAX_PROMPT_CHARS as characters, but each is three UTF-8 bytes, so the assembled body passes the byte cap.
        val transcript = "あ".repeat(ProviderPolishClient.MAX_PROMPT_CHARS)
        listOf(Provider.OPENAI, Provider.GEMINI, Provider.CLAUDE).forEach { provider ->
            ScriptedServer({ _ -> 200 to okBody(provider) }).use { server ->
                assertEquals("$provider", ProviderPolishResult.Failure(ProviderFailureKind.INVALID_CONFIGURATION), retrying(server.base, provider).polish(ProviderPolishRequest(provider, "m", transcript, apiKey = "k")))
                assertEquals("$provider", 0, server.requests.size)
            }
        }
        ScriptedServer({ _ -> 200 to okBody(Provider.SELF_HOSTED_POLISH) }).use { server ->
            val request = ProviderPolishRequest(Provider.SELF_HOSTED_POLISH, "m", transcript, endpoint = server.base)
            assertEquals(ProviderPolishResult.Failure(ProviderFailureKind.INVALID_CONFIGURATION), retrying(server.base, Provider.SELF_HOSTED_POLISH).polish(request))
            assertEquals(0, server.requests.size)
        }
    }
}
