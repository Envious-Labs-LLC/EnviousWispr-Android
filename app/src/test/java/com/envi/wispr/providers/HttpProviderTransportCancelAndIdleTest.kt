package com.envi.wispr.providers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Product Outcome (audits F7 and F11): when this fails, a cancelled or timed-out cloud request can
 * still transmit the user's transcript, OkHttp can silently replay a 503 inside one transport attempt,
 * or 7 idle daemon threads remain resident permanently in the main process.
 */
class HttpProviderTransportCancelAndIdleTest {
    @Test fun aCallCancelledBeforeExecutionSendsZeroRequestsWhileUncancelledControlSucceeds() {
        ScriptedServer({ _ -> 200 to okBody(Provider.OPENAI) }).use { server ->
            val plan = RequestPlan(
                url = URI("${server.base}/v1/responses"),
                headers = mapOf("Authorization" to "Bearer test-key"),
                body = "{\"input\":\"cancelled transcript\"}",
                responseFormat = ProviderReplyFormat.OPENAI_RESPONSES,
                method = "POST",
            )

            // 1. Gated cancel: worker pauses uninterruptibly right before call.execute(), caller cancels,
            //    and only after run() returns CANCELLED is the worker released to actually invoke OkHttp's
            //    cancelled call.execute() and finish.
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val beforeExecuteReturned = AtomicBoolean(false)
            val gatedTransport = HttpProviderTransport(
                logWarn = {},
                beforeExecute = {
                    entered.countDown()
                    awaitUninterruptibly(release, 10, TimeUnit.SECONDS)
                    beforeExecuteReturned.set(true)
                },
            )
            val cancellation = ProviderCancellation()
            val caller = Executors.newSingleThreadExecutor()
            try {
                val future = caller.submit<Transport> {
                    gatedTransport.run(plan, cancellation, overallTimeoutMs = 10_000, connectTimeoutMs = 2_000, readTimeoutMs = 2_000)
                }
                assertTrue("worker did not reach beforeExecute", entered.await(10, TimeUnit.SECONDS))
                cancellation.cancel()
                val result = future.get(10, TimeUnit.SECONDS)
                assertEquals(Transport.Failed(ProviderFailureKind.CANCELLED), result)
            } finally {
                release.countDown()
                drainExecutor(HttpProviderTransport.REQUEST_EXECUTOR as ThreadPoolExecutor)
                caller.shutdownNow()
                assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS))
            }
            assertTrue("worker must pass through beforeExecute into OkHttp call.execute() rather than aborting at the gate", beforeExecuteReturned.get())
            assertEquals("cancelled call must transmit zero requests", 0, server.requests.size)

            // 2. Uncancelled control through the exact same beforeExecute gate proves the path works live.
            val controlEntered = CountDownLatch(1)
            val controlRelease = CountDownLatch(1)
            val controlTransport = HttpProviderTransport(
                logWarn = {},
                beforeExecute = {
                    controlEntered.countDown()
                    check(controlRelease.await(10, TimeUnit.SECONDS)) { "fixture: control never released" }
                },
            )
            val controlCaller = Executors.newSingleThreadExecutor()
            try {
                val future = controlCaller.submit<Transport> {
                    controlTransport.run(plan, ProviderCancellation(), overallTimeoutMs = 10_000, connectTimeoutMs = 2_000, readTimeoutMs = 2_000)
                }
                assertTrue("control worker did not reach beforeExecute", controlEntered.await(10, TimeUnit.SECONDS))
                controlRelease.countDown()
                val result = future.get(10, TimeUnit.SECONDS)
                assertEquals(Transport.Response(200, okBody(Provider.OPENAI)), result)
            } finally {
                controlRelease.countDown()
                controlCaller.shutdownNow()
                assertTrue(controlCaller.awaitTermination(5, TimeUnit.SECONDS))
            }
            assertEquals("uncancelled control must deliver exactly one request", 1, server.requests.size)
        }
    }

    @Test fun aCallExpiredBeforeExecutionSendsZeroRequestsEvenBeforeCallerProcessesTimeout() {
        ScriptedServer({ _ -> 200 to okBody(Provider.OPENAI) }).use { server ->
            val plan = RequestPlan(
                url = URI("${server.base}/v1/responses"),
                headers = emptyMap(),
                body = "{\"input\":\"expired transcript\"}",
                responseFormat = ProviderReplyFormat.OPENAI_RESPONSES,
                method = "POST",
            )
            // Start from real System.nanoTime() with a 30 s budget so neither OkHttp's real-clock
            // deadlineNanoTime nor the caller's Future.get has timed out; advancing `clock` past
            // the deadline before releasing the worker proves the worker's own deadline check aborts
            // and sends zero requests before the caller processes its timeout.
            val clock = AtomicLong(System.nanoTime())
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val transport = HttpProviderTransport(
                logWarn = {},
                beforeExecute = {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS)) { "fixture: worker never released" }
                },
                nanoTime = clock::get,
            )
            val caller = Executors.newSingleThreadExecutor()
            try {
                val startedAt = System.nanoTime()
                val future = caller.submit<Transport> {
                    transport.run(plan, ProviderCancellation(), overallTimeoutMs = 30_000, connectTimeoutMs = 2_000, readTimeoutMs = 2_000)
                }
                assertTrue("worker did not reach beforeExecute", entered.await(10, TimeUnit.SECONDS))
                clock.addAndGet(TimeUnit.SECONDS.toNanos(31))
                release.countDown()
                val result = future.get(10, TimeUnit.SECONDS)
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
                assertEquals(Transport.Failed(ProviderFailureKind.TIMEOUT), result)
                assertTrue("expected worker-side fast timeout well before 30 s caller wait, took ${elapsedMs}ms", elapsedMs < 5_000)
                drainExecutor(HttpProviderTransport.REQUEST_EXECUTOR as ThreadPoolExecutor)
            } finally {
                release.countDown()
                caller.shutdownNow()
                assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS))
            }
            assertEquals("expired call must transmit zero requests", 0, server.requests.size)
        }
    }

    @Test fun aWorkerReleasedRightAfterAbsoluteDeadlineSendsZeroRequests() {
        ScriptedServer({ _ -> 200 to okBody(Provider.OPENAI) }).use { server ->
            val plan = RequestPlan(
                url = URI("${server.base}/v1/responses"),
                headers = emptyMap(),
                body = "{\"input\":\"queued past deadline\"}",
                responseFormat = ProviderReplyFormat.OPENAI_RESPONSES,
                method = "POST",
            )
            val pool = HttpProviderTransport.REQUEST_EXECUTOR as ThreadPoolExecutor
            val held = CountDownLatch(pool.corePoolSize)
            val releaseHolders = CountDownLatch(1)
            val holders = List(pool.corePoolSize) {
                pool.submit {
                    held.countDown()
                    check(releaseHolders.await(10, TimeUnit.SECONDS)) { "fixture: holder never released" }
                }
            }
            try {
                assertTrue("could not fill all request workers", held.await(10, TimeUnit.SECONDS))
                val result = HttpProviderTransport {}.run(
                    plan,
                    ProviderCancellation(),
                    overallTimeoutMs = 80,
                    connectTimeoutMs = 2_000,
                    readTimeoutMs = 2_000,
                )
                assertEquals(Transport.Failed(ProviderFailureKind.TIMEOUT), result)
            } finally {
                releaseHolders.countDown()
                holders.forEach { it.get(10, TimeUnit.SECONDS) }
                drainExecutor(pool)
            }
            assertEquals("queued call expired before execution must send zero requests", 0, server.requests.size)
        }
    }

    @Test fun preCancelledCallNeverSubmitsToRequestExecutor() {
        val beforeExecuteCalls = AtomicInteger()
        val transport = HttpProviderTransport(
            logWarn = {},
            beforeExecute = { beforeExecuteCalls.incrementAndGet() },
        )
        val cancellation = ProviderCancellation().apply { cancel() }
        val plan = RequestPlan(
            url = URI("http://127.0.0.1:1/never"),
            headers = emptyMap(),
            body = "{\"input\":\"never\"}",
            responseFormat = ProviderReplyFormat.OPENAI_RESPONSES,
            method = "POST",
        )
        val result = transport.run(plan, cancellation, overallTimeoutMs = 5_000, connectTimeoutMs = 1_000, readTimeoutMs = 1_000)
        assertEquals(Transport.Failed(ProviderFailureKind.CANCELLED), result)
        assertEquals(0, beforeExecuteCalls.get())
    }

    @Test fun serviceUnavailableWithRetryAfterZeroMakesExactlyOneRequestForPostAndGet() {
        val accepted = AtomicInteger()
        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { socket ->
            val serverExecutor = Executors.newSingleThreadExecutor()
            val serverTask = serverExecutor.submit {
                repeat(4) {
                    val conn = try { socket.accept() } catch (_: Exception) { return@submit }
                    conn.use {
                        accepted.incrementAndGet()
                        val reader = BufferedReader(InputStreamReader(it.getInputStream(), StandardCharsets.ISO_8859_1))
                        val requestLine = reader.readLine() ?: return@use
                        var contentLength = 0
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                            }
                        }
                        if (contentLength > 0) {
                            val buf = CharArray(contentLength)
                            var read = 0
                            while (read < contentLength) {
                                val n = reader.read(buf, read, contentLength - read)
                                if (n < 0) break
                                read += n
                            }
                        }
                        val payload = "{\"error\":\"busy\"}"
                        val writer = PrintWriter(OutputStreamWriter(it.getOutputStream(), StandardCharsets.ISO_8859_1))
                        writer.print("HTTP/1.1 503 Service Unavailable\r\nRetry-After: 0\r\nContent-Length: ${payload.length}\r\nConnection: close\r\n\r\n$payload")
                        writer.flush()
                        assertTrue(requestLine.isNotEmpty())
                    }
                }
            }
            try {
                val transport = HttpProviderTransport {}
                val postPlan = RequestPlan(
                    url = URI("http://127.0.0.1:${socket.localPort}/v1/responses"),
                    headers = mapOf("Authorization" to "Bearer k"),
                    body = "{\"input\":\"hi\"}",
                    responseFormat = ProviderReplyFormat.OPENAI_RESPONSES,
                    method = "POST",
                )
                assertEquals(
                    Transport.Response(503, "{\"error\":\"busy\"}", retryAfterMs = 0L),
                    transport.run(postPlan, ProviderCancellation(), overallTimeoutMs = 5_000, connectTimeoutMs = 2_000, readTimeoutMs = 2_000),
                )
                assertEquals("POST 503 Retry-After: 0 must not trigger an OkHttp replay", 1, accepted.get())

                val getPlan = RequestPlan(
                    url = URI("http://127.0.0.1:${socket.localPort}/v1/models"),
                    headers = mapOf("Authorization" to "Bearer k"),
                    body = null,
                    responseFormat = ProviderReplyFormat.NONE,
                    method = "GET",
                )
                assertEquals(
                    Transport.Response(503, "{\"error\":\"busy\"}", retryAfterMs = 0L),
                    transport.run(getPlan, ProviderCancellation(), overallTimeoutMs = 5_000, connectTimeoutMs = 2_000, readTimeoutMs = 2_000),
                )
                assertEquals("GET 503 Retry-After: 0 must not trigger an OkHttp replay", 2, accepted.get())
            } finally {
                socket.close()
                serverTask.cancel(true)
                serverExecutor.shutdownNow()
            }
        }
    }

    /**
     * Product Outcome (NET-03): pasted API keys with invisible/non-ASCII/control characters must return
     * INVALID_CONFIGURATION without throwing OkHttp's IllegalArgumentException or sending any request.
     */
    @Test fun nonAsciiAndInvisibleHeaderValuesReturnInvalidConfigurationWithoutCrashingOrSendingRequest() {
        ScriptedServer({ _ -> 200 to okBody(Provider.OPENAI) }).use { server ->
            val transport = HttpProviderTransport {}
            val badHeaders = listOf(
                "Bearer sk-\u200Babc",
                "Bearer sk-\u00A0abc",
                "Bearer sk\u2014abc",
                "Bearer sk-\uD83D\uDE00",
                "Bearer sk-\r\nX-Evil: 1",
            )
            badHeaders.forEach { headerValue ->
                val plan = RequestPlan(
                    url = URI("${server.base}/v1/responses"),
                    headers = mapOf("Authorization" to headerValue),
                    body = "{\"input\":\"hello\"}",
                    responseFormat = ProviderReplyFormat.OPENAI_RESPONSES,
                    method = "POST",
                )
                assertEquals(
                    "invalid header '$headerValue' must return INVALID_CONFIGURATION",
                    Transport.Failed(ProviderFailureKind.INVALID_CONFIGURATION),
                    transport.run(plan, ProviderCancellation(), overallTimeoutMs = 5_000, connectTimeoutMs = 2_000, readTimeoutMs = 2_000),
                )
            }
            assertEquals("invalid headers must send zero network requests", 0, server.requests.size)

            val controlPlan = RequestPlan(
                url = URI("${server.base}/v1/responses"),
                headers = mapOf("Authorization" to "Bearer sk-valid"),
                body = "{\"input\":\"hello\"}",
                responseFormat = ProviderReplyFormat.OPENAI_RESPONSES,
                method = "POST",
            )
            assertEquals(
                Transport.Response(200, okBody(Provider.OPENAI)),
                transport.run(controlPlan, ProviderCancellation(), overallTimeoutMs = 5_000, connectTimeoutMs = 2_000, readTimeoutMs = 2_000),
            )
            assertEquals("valid ASCII control must send exactly one request", 1, server.requests.size)
        }
    }

    /**
     * Product Outcome (NET-05 / NET-06): bodyless 503 with Retry-After: 0 must not trigger OkHttp
     * auto-replay while still preserving retryAfterMs = 0L, and 429 responses preserve both retryAfterMs
     * and normalized Content-Type.
     */
    @Test fun serviceUnavailableWithRetryAfterPreservesRetryAfterMsWithoutOkHttpAutoReplay() {
        val accepted = AtomicInteger()
        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { socket ->
            val serverExecutor = Executors.newSingleThreadExecutor()
            val serverTask = serverExecutor.submit {
                val responses = listOf(
                    "HTTP/1.1 503 Service Unavailable\r\nRetry-After: 0\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                    "HTTP/1.1 429 Too Many Requests\r\nRetry-After: 45\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: 17\r\nConnection: close\r\n\r\n<html>slow</html>",
                    "HTTP/1.1 200 OK\r\nX-Envious-Retry-After: 99\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}",
                )
                responses.forEach { rawResponse ->
                    val conn = try { socket.accept() } catch (_: Exception) { return@submit }
                    conn.use {
                        accepted.incrementAndGet()
                        val reader = BufferedReader(InputStreamReader(it.getInputStream(), StandardCharsets.ISO_8859_1))
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val writer = PrintWriter(OutputStreamWriter(it.getOutputStream(), StandardCharsets.ISO_8859_1))
                        writer.print(rawResponse)
                        writer.flush()
                    }
                }
            }
            try {
                val transport = HttpProviderTransport {}
                val getPlan = RequestPlan(
                    url = URI("http://127.0.0.1:${socket.localPort}/v1/models"),
                    headers = mapOf("Authorization" to "Bearer sk-valid"),
                    body = null,
                    responseFormat = ProviderReplyFormat.NONE,
                    method = "GET",
                )
                assertEquals(
                    Transport.Response(503, "", contentType = null, retryAfterMs = 0L),
                    transport.run(getPlan, ProviderCancellation(), overallTimeoutMs = 5_000, connectTimeoutMs = 2_000, readTimeoutMs = 2_000),
                )
                assertEquals("bodyless 503 Retry-After: 0 must issue exactly one request", 1, accepted.get())

                assertEquals(
                    Transport.Response(429, "<html>slow</html>", contentType = "text/html", retryAfterMs = 45_000L),
                    transport.run(getPlan, ProviderCancellation(), overallTimeoutMs = 5_000, connectTimeoutMs = 2_000, readTimeoutMs = 2_000),
                )
                assertEquals(2, accepted.get())

                assertEquals(
                    Transport.Response(200, "{}", contentType = "application/json", retryAfterMs = null),
                    transport.run(getPlan, ProviderCancellation(), overallTimeoutMs = 5_000, connectTimeoutMs = 2_000, readTimeoutMs = 2_000),
                )
                assertEquals(3, accepted.get())
            } finally {
                socket.close()
                serverTask.cancel(true)
                serverExecutor.shutdownNow()
            }
        }
    }

    @Test fun productionProviderPoolsAllowCoreThreadTimeoutAndKeepParallelism() {
        val requestPool = HttpProviderTransport.REQUEST_EXECUTOR as ThreadPoolExecutor
        assertEquals(4, requestPool.corePoolSize)
        assertEquals(4, requestPool.maximumPoolSize)
        assertTrue("REQUEST_EXECUTOR must allow core thread timeout", requestPool.allowsCoreThreadTimeOut())
        assertEquals(HttpProviderTransport.IDLE_THREAD_KEEP_ALIVE_MS, requestPool.getKeepAliveTime(TimeUnit.MILLISECONDS))

        val probePool = ProviderModelDiscoveryClient.PROBE_EXECUTOR as ThreadPoolExecutor
        assertEquals(3, probePool.corePoolSize)
        assertEquals(3, probePool.maximumPoolSize)
        assertTrue("PROBE_EXECUTOR must allow core thread timeout", probePool.allowsCoreThreadTimeOut())
        assertEquals(HttpProviderTransport.IDLE_THREAD_KEEP_ALIVE_MS, probePool.getKeepAliveTime(TimeUnit.MILLISECONDS))

        // Prove both production pools still execute corePoolSize tasks concurrently on named daemon threads.
        assertPoolParallelism(requestPool, 4, "provider-polish")
        assertPoolParallelism(probePool, 3, "provider-probe")
    }

    @Test fun idleExpiringExecutorReclaimsWorkersToZeroAndRespawnsOnNextTask() {
        val pool = HttpProviderTransport.newIdleExpiringExecutor(
            poolSize = 4,
            threadName = "provider-idle-test",
            keepAliveMs = 50L,
        )
        try {
            val allRunning = CountDownLatch(4)
            val release = CountDownLatch(1)
            val threads = Collections.synchronizedList(mutableListOf<Thread>())
            val futures = List(4) {
                pool.submit {
                    val current = Thread.currentThread()
                    assertTrue(current.isDaemon)
                    assertEquals("provider-idle-test", current.name)
                    threads += current
                    allRunning.countDown()
                    check(release.await(5, TimeUnit.SECONDS)) { "fixture: worker never released" }
                }
            }
            assertTrue("expected 4 concurrent workers", allRunning.await(5, TimeUnit.SECONDS))
            assertEquals(4, pool.poolSize)
            release.countDown()
            futures.forEach { it.get(5, TimeUnit.SECONDS) }

            // Deterministic OS thread-exit wait (no polling/sleep): every worker must exit after keepAliveMs.
            threads.forEach { thread ->
                thread.join(5_000)
                assertFalse("worker thread did not expire while idle", thread.isAlive)
            }
            assertEquals(0, pool.poolSize)

            // Confirm the pool cleanly spawns a new worker after scaling down to zero.
            val respawned = pool.submit<String> { Thread.currentThread().name }.get(5, TimeUnit.SECONDS)
            assertEquals("provider-idle-test", respawned)
        } finally {
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    private fun assertPoolParallelism(pool: ThreadPoolExecutor, expectedWorkers: Int, expectedName: String) {
        val allRunning = CountDownLatch(expectedWorkers)
        val release = CountDownLatch(1)
        val futures = List(expectedWorkers) {
            pool.submit {
                val thread = Thread.currentThread()
                assertTrue(thread.isDaemon)
                assertEquals(expectedName, thread.name)
                allRunning.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "fixture: barrier never released" }
            }
        }
        try {
            assertTrue("pool $expectedName did not run $expectedWorkers tasks concurrently", allRunning.await(10, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
        futures.forEach { it.get(10, TimeUnit.SECONDS) }
    }

    private fun awaitUninterruptibly(latch: CountDownLatch, timeout: Long, unit: TimeUnit) {
        val deadline = System.nanoTime() + unit.toNanos(timeout)
        while (true) {
            val remaining = deadline - System.nanoTime()
            check(remaining > 0L) { "fixture: gate was never released" }
            try {
                if (latch.await(remaining, TimeUnit.NANOSECONDS)) return
            } catch (_: InterruptedException) {
                // Keep the worker parked until the test explicitly releases it so task.cancel(true)
                // cannot bypass exercising OkHttp's Call.cancel() on call.execute().
            }
        }
    }

    private fun drainExecutor(pool: ThreadPoolExecutor) {
        val held = CountDownLatch(pool.corePoolSize)
        val markers = List(pool.corePoolSize) {
            pool.submit {
                held.countDown()
                check(held.await(10, TimeUnit.SECONDS)) { "fixture: workers did not drain: $pool" }
            }
        }
        try {
            markers.forEach { it.get(15, TimeUnit.SECONDS) }
        } finally {
            markers.forEach { it.cancel(true) }
        }
    }
}
