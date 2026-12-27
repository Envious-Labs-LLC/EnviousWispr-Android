package com.envi.wispr.providers

import com.envi.wispr.debug.DebugLogger

import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The one diagnostic tag for the polish client, the discovery client and the transport (#189). The value
 * predates the split and is kept so every `Key check:`, `Discovery:` and `Cloud request failed:` line reads
 * exactly as before; nothing greps it.
 */
internal const val PROVIDER_LOG_TAG = "ProviderPolishClient"

internal data class RequestPlan(
    val url: URI,
    val headers: Map<String, String>,
    /** Null sends no body and no Content-Type: the key check's GET. */
    val body: String?,
    val responseFormat: ProviderReplyFormat,
    val method: String = "POST",
) {
    override fun toString(): String =
        "RequestPlan(url=<redacted>, headers=<redacted>, body=<redacted>, responseFormat=$responseFormat)"
}

/** What one connection produced, before any parsing: the provider's status with its body, or the failure that stopped the read. */
internal sealed interface Transport {
    data class Response(
        val status: Int,
        val body: String,
        val contentType: String? = null,
        val retryAfterMs: Long? = null,
    ) : Transport
    data class Failed(val kind: ProviderFailureKind, val status: Int? = null) : Transport
}

/** One HTTP round trip under a deadline, with a cancel hook. [HttpProviderTransport] is the production implementation. */
internal interface ProviderTransport {
    fun run(
        plan: RequestPlan,
        cancellation: ProviderCancellation,
        overallTimeoutMs: Int,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): Transport
}

/** Deadline arithmetic shared by both clients and the transport: nanos in, whole milliseconds out, never below zero. */
internal object ProviderDeadlines {
    fun remainingMillis(deadline: Long, now: Long = System.nanoTime()): Int {
        val nanos = deadline - now
        return if (nanos <= 0) 0 else minOf(Int.MAX_VALUE.toLong(), TimeUnit.NANOSECONDS.toMillis(nanos).coerceAtLeast(1)).toInt()
    }

    fun minTimeout(configured: Int, remaining: Int): Int = minOf(configured, remaining).coerceAtLeast(1)
}

/**
 * OkHttp execution and cancellation for cloud providers (#189): the request executor, the absolute overall
 * deadline, pre-submit [Call] cancellation, redirect refusal, one-shot/no-503-replay protection, request
 * and response size caps, and every catch that decides CANCELLED against TIMEOUT. It logs the SHAPE of a
 * failure (the exception class) and never a body, a header or a key.
 */
internal class HttpProviderTransport internal constructor(
    private val logWarn: (String) -> Unit,
    /** Invoked on the worker immediately before `call.execute()` so concurrency tests can gate a real call. */
    private val beforeExecute: () -> Unit,
    /** Monotonic time; tests advance deadlines deterministically without depending on host scheduling. */
    private val nanoTime: () -> Long = System::nanoTime,
) : ProviderTransport {
    constructor(
        logWarn: (String) -> Unit = { DebugLogger.warn(PROVIDER_LOG_TAG, it) },
    ) : this(logWarn = logWarn, beforeExecute = {}, nanoTime = System::nanoTime)

    /** The executor, the overall deadline and the cancel hook, shared by the polish request and the key check. */
    override fun run(
        plan: RequestPlan,
        cancellation: ProviderCancellation,
        overallTimeoutMs: Int,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): Transport {
        if (cancellation.isCancelled) return Transport.Failed(ProviderFailureKind.CANCELLED)
        val deadline = nanoTime() + TimeUnit.MILLISECONDS.toNanos(overallTimeoutMs.toLong())
        val bodyBytes = plan.body?.toByteArray(StandardCharsets.UTF_8)
        if (bodyBytes != null && bodyBytes.size > MAX_REQUEST_BYTES) {
            return Transport.Failed(ProviderFailureKind.INVALID_CONFIGURATION)
        }
        val httpUrl = plan.url.toString().toHttpUrlOrNull()
            ?: return Transport.Failed(ProviderFailureKind.NETWORK)
        val remainingMs = ProviderDeadlines.remainingMillis(deadline, nanoTime())
        if (remainingMs <= 0) return Transport.Failed(ProviderFailureKind.TIMEOUT)

        val requestBody = when {
            bodyBytes != null -> OneShotRequestBody(bodyBytes, JSON_MEDIA_TYPE)
            plan.method.equals("POST", ignoreCase = true) -> OneShotRequestBody(ByteArray(0), null)
            else -> null
        }
        val request = try {
            val requestBuilder = Request.Builder()
                .url(httpUrl)
                .method(plan.method, requestBody)
            plan.headers.forEach { (name, value) -> requestBuilder.header(name, value) }
            requestBuilder.build()
        } catch (_: IllegalArgumentException) {
            return Transport.Failed(ProviderFailureKind.INVALID_CONFIGURATION)
        }

        val callClient = BASE_CLIENT.newBuilder()
            .connectTimeout(ProviderDeadlines.minTimeout(connectTimeoutMs, remainingMs).toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(ProviderDeadlines.minTimeout(readTimeoutMs, remainingMs).toLong(), TimeUnit.MILLISECONDS)
            .writeTimeout(ProviderDeadlines.minTimeout(readTimeoutMs, remainingMs).toLong(), TimeUnit.MILLISECONDS)
            .build()
        val call = callClient.newCall(request)
        call.timeout().deadlineNanoTime(deadline)

        val callerInterrupted = AtomicBoolean(false)
        val task = FutureTask<Transport> {
            executeCall(call, cancellation, deadline, callerInterrupted)
        }
        val cancelRegistration = cancellation.onCancel {
            call.cancel()
            task.cancel(true)
        }
        if (cancellation.isCancelled || call.isCanceled()) {
            cancelRegistration.close()
            call.cancel()
            return Transport.Failed(ProviderFailureKind.CANCELLED)
        }

        REQUEST_EXECUTOR.execute(task)

        return try {
            val waitMs = ProviderDeadlines.remainingMillis(deadline, nanoTime())
            if (waitMs <= 0) {
                call.cancel()
                task.cancel(true)
                Transport.Failed(ProviderFailureKind.TIMEOUT)
            } else {
                task.get(waitMs.toLong(), TimeUnit.MILLISECONDS)
            }
        } catch (_: TimeoutException) {
            call.cancel()
            task.cancel(true)
            Transport.Failed(ProviderFailureKind.TIMEOUT)
        } catch (_: CancellationException) {
            if (cancellation.isCancelled) Transport.Failed(ProviderFailureKind.CANCELLED)
            else Transport.Failed(ProviderFailureKind.TIMEOUT)
        } catch (_: InterruptedException) {
            callerInterrupted.set(true)
            call.cancel()
            task.cancel(true)
            Thread.currentThread().interrupt()
            Transport.Failed(ProviderFailureKind.CANCELLED)
        } catch (failure: ExecutionException) {
            logWarn("Cloud request failed: ${failure.cause?.javaClass?.simpleName ?: failure.javaClass.simpleName}")
            if (cancellation.isCancelled) Transport.Failed(ProviderFailureKind.CANCELLED)
            else Transport.Failed(ProviderFailureKind.NETWORK)
        } finally {
            cancelRegistration.close()
            call.cancel()
        }
    }

    /**
     * One call: the status the provider sent with its body, or the failure that stopped the read.
     * A read failure on an error status keeps that status beside its kind, so a caller can never mistake
     * an unread 401 for a verdict (#61).
     */
    private fun executeCall(
        call: Call,
        cancellation: ProviderCancellation,
        deadline: Long,
        callerInterrupted: AtomicBoolean,
    ): Transport {
        // The status the provider already sent, kept beside any failure that follows it (#61).
        var observedStatus: Int? = null
        return try {
            beforeExecute()
            if (nanoTime() >= deadline) {
                call.cancel()
                return Transport.Failed(ProviderFailureKind.TIMEOUT)
            }
            call.execute().use { response ->
                val status = response.code.also { observedStatus = it }
                if (status in 300..399) {
                    Transport.Failed(ProviderFailureKind.REDIRECT_REJECTED, status)
                } else {
                    val contentType = response.header("Content-Type")
                        ?.substringBefore(';')
                        ?.trim()
                        ?.takeIf(String::isNotEmpty)
                        ?.lowercase(Locale.ROOT)
                    val retryAfterMs = (response.header("Retry-After") ?: response.header(SYNTHETIC_RETRY_AFTER_HEADER))
                        ?.let(ProviderRetryPolicy::parseRetryAfterMs)
                    when (val read = readResponse(response, cancellation, deadline, callerInterrupted)) {
                        is ResponseRead.Failure -> Transport.Failed(read.kind, status)
                        is ResponseRead.Success -> Transport.Response(status, read.body, contentType, retryAfterMs)
                    }
                }
            }
        } catch (_: ProviderCancelledException) {
            Transport.Failed(ProviderFailureKind.CANCELLED, observedStatus)
        } catch (_: ProviderTimedOutException) {
            Transport.Failed(ProviderFailureKind.TIMEOUT, observedStatus)
        } catch (_: InterruptedIOException) {
            // Covers both SocketTimeoutException and OkHttp's deadline AsyncTimeout. Never use
            // `call.isCanceled()` here: OkHttp's own deadline timeout cancels the call too.
            val kind = when {
                cancellation.isCancelled -> ProviderFailureKind.CANCELLED
                callerInterrupted.get() && nanoTime() < deadline -> ProviderFailureKind.CANCELLED
                else -> ProviderFailureKind.TIMEOUT
            }
            Transport.Failed(kind, observedStatus)
        } catch (failure: IOException) {
            val kind = failureKindAfter(cancellation, deadline, callerInterrupted)
            // Shape only, never content: the exception class names the layer that refused (#77).
            if (kind == ProviderFailureKind.NETWORK) logWarn("Cloud request failed: ${failure.javaClass.simpleName}")
            Transport.Failed(kind, observedStatus)
        } catch (failure: RuntimeException) {
            val kind = failureKindAfter(cancellation, deadline, callerInterrupted)
            if (kind == ProviderFailureKind.NETWORK) logWarn("Cloud request failed: ${failure.javaClass.simpleName}")
            Transport.Failed(kind, observedStatus)
        }
    }

    private fun failureKindAfter(
        cancellation: ProviderCancellation,
        deadline: Long,
        callerInterrupted: AtomicBoolean,
    ): ProviderFailureKind = when {
        cancellation.isCancelled -> ProviderFailureKind.CANCELLED
        nanoTime() >= deadline -> ProviderFailureKind.TIMEOUT
        callerInterrupted.get() -> ProviderFailureKind.CANCELLED
        else -> ProviderFailureKind.NETWORK
    }

    private fun readResponse(
        response: Response,
        cancellation: ProviderCancellation,
        deadline: Long,
        callerInterrupted: AtomicBoolean,
    ): ResponseRead {
        val declared = response.header("Content-Length")?.toLongOrNull() ?: -1L
        if (declared > MAX_RESPONSE_BYTES) return ResponseRead.Failure(ProviderFailureKind.RESPONSE_TOO_LARGE)
        // An error response with no body yields an empty body rather than a network failure (#79).
        val body = response.body ?: return if (response.code >= 400) {
            ResponseRead.Success("")
        } else {
            ResponseRead.Failure(ProviderFailureKind.NETWORK)
        }
        body.byteStream().use { input ->
            val output = ByteArrayOutputStream(minOf(MAX_RESPONSE_BYTES, 16 * 1024))
            val buffer = ByteArray(4096)
            while (true) {
                ensureActive(cancellation, deadline, callerInterrupted)
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
                if (output.size() > MAX_RESPONSE_BYTES) {
                    return ResponseRead.Failure(ProviderFailureKind.RESPONSE_TOO_LARGE)
                }
            }
            return ResponseRead.Success(output.toString(StandardCharsets.UTF_8.name()))
        }
    }

    private fun ensureActive(
        cancellation: ProviderCancellation,
        deadline: Long,
        callerInterrupted: AtomicBoolean,
    ) {
        if (cancellation.isCancelled) throw ProviderCancelledException()
        if (nanoTime() >= deadline) throw ProviderTimedOutException()
        if (callerInterrupted.get()) throw ProviderCancelledException()
    }

    /** Marks POST bodies one-shot so OkHttp cannot replay a request inside one transport attempt. */
    private class OneShotRequestBody(
        private val bytes: ByteArray,
        private val mediaType: MediaType?,
    ) : RequestBody() {
        override fun contentType(): MediaType? = mediaType
        override fun contentLength(): Long = bytes.size.toLong()
        override fun isOneShot(): Boolean = true
        override fun writeTo(sink: BufferedSink) {
            sink.write(bytes)
        }
    }

    private sealed interface ResponseRead {
        data class Success(val body: String) : ResponseRead
        data class Failure(val kind: ProviderFailureKind) : ResponseRead
    }

    private class ProviderCancelledException : IOException()
    private class ProviderTimedOutException : IOException()

    internal companion object {
        const val IDLE_THREAD_KEEP_ALIVE_MS = 15_000L
        private const val SYNTHETIC_RETRY_AFTER_HEADER = "X-Envious-Retry-After"
        private val JSON_MEDIA_TYPE: MediaType = "application/json".toMediaType()

        private val BASE_CLIENT: OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectionPool(ConnectionPool(4, IDLE_THREAD_KEEP_ALIVE_MS, TimeUnit.MILLISECONDS))
            // OkHttp 4.12 still retries a bodyless 503 carrying `Retry-After: 0` even when
            // `retryOnConnectionFailure` is false. Copy the raw value into a synthetic header and strip
            // `Retry-After` before OkHttp's follow-up logic sees it so ProviderPolishClient remains the
            // sole owner of retry budgeting while still receiving the server's Retry-After hint.
            .addNetworkInterceptor { chain ->
                val response = chain.proceed(chain.request())
                val retryAfter = response.header("Retry-After")
                if (response.code == 503 && retryAfter != null) {
                    response.newBuilder()
                        .removeHeader("Retry-After")
                        .header(SYNTHETIC_RETRY_AFTER_HEADER, retryAfter)
                        .build()
                } else if (response.header(SYNTHETIC_RETRY_AFTER_HEADER) != null) {
                    response.newBuilder()
                        .removeHeader(SYNTHETIC_RETRY_AFTER_HEADER)
                        .build()
                } else {
                    response
                }
            }
            .build()

        internal fun newIdleExpiringExecutor(
            poolSize: Int,
            threadName: String,
            keepAliveMs: Long = IDLE_THREAD_KEEP_ALIVE_MS,
        ): ThreadPoolExecutor = ThreadPoolExecutor(
            poolSize,
            poolSize,
            keepAliveMs,
            TimeUnit.MILLISECONDS,
            LinkedBlockingQueue(),
            ThreadFactory { runnable ->
                Thread(runnable, threadName).apply { isDaemon = true }
            },
        ).apply { allowCoreThreadTimeOut(true) }

        val REQUEST_EXECUTOR: ExecutorService = newIdleExpiringExecutor(4, "provider-polish")
        const val MAX_REQUEST_BYTES = 256 * 1024
        const val MAX_RESPONSE_BYTES = 512 * 1024
    }
}
