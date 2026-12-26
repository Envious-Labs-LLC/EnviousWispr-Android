package com.envi.wispr.debug

import android.os.SystemClock
import android.util.Log
import com.envi.wispr.BuildConfig
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * The one door onto logcat for the shipped `:app` module (#194): every diagnostic line in it goes through
 * here, and what goes through is structurally content-free.
 *
 * - A [Throwable] is rendered by [render] as its class name and ONE code location, never its message
 *   and never its full stack trace: an exception message carries whatever the failing call was holding
 *   (a transcript, a prompt, a URL with a key on it), and Android's own three-argument `Log.e`
 *   prints the message and the whole trace. The cause chain contributes class names only.
 * - It opens no file itself. Every line is also handed, already rendered, to [LocalLog] (#378), which
 *   writes this process's app-private log file only while the hidden Detailed log switch is on. The
 *   shared-storage log this object once wrote (`/sdcard/EnviousWispr/debug.log`) stays deleted.
 * - Pipeline profiling: mark events, get a timing summary. Thread-safe (AtomicInteger, ConcurrentLinkedQueue).
 *
 * `DiagnosticsShapeTest` covers `:app`'s main, debug and androidTest sources plus the llama.cpp JNI bridge:
 * no other `android.util.Log` caller there, no diagnostic line carrying exception text. The standalone,
 * non-shipping `:accelerator-benchmark` module is outside that contract. `DebugLoggerRenderTest` proves
 * the rendering.
 */
internal object DebugLogger {

    private const val MAX_MARKERS = 500

    /** Frames whose class starts with this are OUR code: the location where our code met the failure. */
    private const val APP_PACKAGE_PREFIX = "com.envi.wispr."

    /** Cause class names rendered before the chain is cut with `…`; a repeat cuts it earlier. */
    internal const val MAX_CAUSE_CLASSES = 4

    @Volatile
    private var pipelineStartTime = 0L

    private val markers = ConcurrentLinkedQueue<Pair<String, Long>>()
    private val markerCount = AtomicInteger(0)

    /**
     * Start this process's timing of a take: every later [mark] in THIS process measures from here. Each
     * process calls it where it first meets the take (#378: main at admission, `:audio` at capture start,
     * `:asr` and `:polish` at request start); before, only `:audio` did, so the other processes measured
     * from device uptime.
     */
    fun startPipeline(takeId: String? = null) {
        pipelineStartTime = SystemClock.elapsedRealtime()
        markers.clear()
        markerCount.set(0)
        log("Pipeline", "START", takeId)
    }

    /**
     * Record a named timing marker relative to pipeline start.
     * Capped at [MAX_MARKERS] to prevent unbounded growth.
     */
    fun mark(tag: String, event: String, takeId: String? = null) {
        val elapsed = SystemClock.elapsedRealtime() - pipelineStartTime
        if (markerCount.getAndIncrement() < MAX_MARKERS) {
            markers.add(event to elapsed)
        }
        log(tag, "$event [+${elapsed}ms]", takeId)
    }

    /**
     * Get a one-line summary of all pipeline markers and total time.
     */
    fun pipelineSummary(): String {
        val total = SystemClock.elapsedRealtime() - pipelineStartTime
        val sb = StringBuilder("Pipeline: ${total}ms total")
        for ((event, time) in markers) {
            sb.append(" | $event:${time}ms")
        }
        return sb.toString()
    }

    fun debug(tag: String, message: String) = debug(tag, message, null as String?)

    fun log(tag: String, message: String) = log(tag, message, null as String?)

    fun warn(tag: String, message: String) = warn(tag, message, null as String?)

    /**
     * The throwable is rendered by [render]; it is never handed to `Log.e` itself, which would print its
     * message and full trace.
     */
    fun error(tag: String, message: String, throwable: Throwable? = null) = error(tag, message, throwable, null)

    /**
     * The take-scoped forms (#378): [takeId] travels to the local log file as a FIELD, never inside the
     * message and never read from process state. Logcat output is identical to the plain forms. Only
     * `TakeLog` calls these; a take-scoped owner never calls the plain forms (`DiagnosticsShapeTest`).
     *
     * [debug] writes to logcat only in debug builds ([BuildConfig.DEBUG]) so release logcat never
     * leaks third-party app focus/input metadata, while still forwarding every line to [LocalLog]
     * when the hidden Detailed log switch is on.
     */
    fun debug(tag: String, message: String, takeId: String?) {
        routeDebug(
            debugBuild = BuildConfig.DEBUG,
            logcat = { Log.d(tag, message) },
            local = { LocalLog.line('D', tag, takeId, message) },
        )
    }

    /**
     * Lazy [debug] variant: evaluates [message] only when debug logcat ([BuildConfig.DEBUG]) or the
     * hidden Detailed log ([LocalLog.isAccepting]) will consume it.
     */
    fun debug(tag: String, takeId: String? = null, message: () -> String) {
        routeLazyDebug(
            debugBuild = BuildConfig.DEBUG,
            localAccepting = LocalLog.isAccepting,
            message = message,
            logcat = { Log.d(tag, it) },
            local = { LocalLog.line('D', tag, takeId, it) },
        )
    }

    fun log(tag: String, message: String, takeId: String?) {
        Log.i(tag, message)
        LocalLog.line('I', tag, takeId, message)
    }

    /**
     * Info-level diagnostic line whose full [detailedMessage] (such as a third-party app package name)
     * reaches logcat only in debug builds ([BuildConfig.DEBUG]) and [LocalLog] while Detailed log is
     * enabled. Release logcat receives only [releaseLogcatMessage], keeping third-party app metadata
     * out of shared logcat while preserving debug UAT and Detailed-log diagnostics.
     */
    fun logWithLocalDetail(
        tag: String,
        takeId: String? = null,
        releaseLogcatMessage: () -> String,
        detailedMessage: () -> String,
    ) {
        routeLogWithLocalDetail(
            debugBuild = BuildConfig.DEBUG,
            localAccepting = LocalLog.isAccepting,
            releaseLogcatMessage = releaseLogcatMessage,
            detailedMessage = detailedMessage,
            logcat = { Log.i(tag, it) },
            local = { LocalLog.line('I', tag, takeId, it) },
        )
    }

    internal inline fun routeDebug(
        debugBuild: Boolean,
        logcat: () -> Unit,
        local: () -> Unit,
    ) {
        if (debugBuild) logcat()
        local()
    }

    internal inline fun routeLazyDebug(
        debugBuild: Boolean,
        localAccepting: Boolean,
        message: () -> String,
        logcat: (String) -> Unit,
        local: (String) -> Unit,
    ) {
        if (!debugBuild && !localAccepting) return
        val rendered = message()
        if (debugBuild) logcat(rendered)
        local(rendered)
    }

    internal inline fun routeLogWithLocalDetail(
        debugBuild: Boolean,
        localAccepting: Boolean,
        releaseLogcatMessage: () -> String,
        detailedMessage: () -> String,
        logcat: (String) -> Unit,
        local: (String) -> Unit,
    ) {
        if (debugBuild) {
            val full = detailedMessage()
            logcat(full)
            local(full)
        } else {
            logcat(releaseLogcatMessage())
            if (localAccepting) local(detailedMessage())
        }
    }

    fun warn(tag: String, message: String, takeId: String?) {
        Log.w(tag, message)
        LocalLog.line('W', tag, takeId, message)
    }

    fun error(tag: String, message: String, throwable: Throwable?, takeId: String?) {
        val rendered = render(message, throwable)
        Log.e(tag, rendered)
        LocalLog.line('E', tag, takeId, rendered)
    }

    /** For the local log's own failures only: logcat, never back into the file that just failed. */
    internal fun logcatOnly(tag: String, message: String) {
        Log.w(tag, message)
    }

    /**
     * `message` alone when there is no throwable; otherwise `"$message (Class at Frame.method:line)"`,
     * followed by ` caused by X, Y` for the cause chain's class names.
     *
     * The frame is the first whose class is ours ([APP_PACKAGE_PREFIX]): for a failure thrown by our code
     * that is the throw site; for one thrown by a library and caught by us it is the call our code made.
     * With no such frame the top frame is used; with no frames at all (a throwable built with
     * `writableStackTrace = false`, or a vendor override of `fillInStackTrace`) the location is `no frame`.
     *
     * The cause walk is iterative with identity tracking and stops at [MAX_CAUSE_CLASSES] names or at the
     * first cause already seen, appending `…` when it was cut, so a cycle or a deep chain is bounded.
     * The frames are read once, here, on an error path only.
     */
    internal fun render(message: String, throwable: Throwable?): String {
        if (throwable == null) return message
        val sb = StringBuilder(message)
        sb.append(" (").append(className(throwable)).append(" at ").append(location(throwable)).append(')')
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        seen.add(throwable)
        var cause = throwable.cause
        var rendered = 0
        var first = true
        while (cause != null) {
            if (!seen.add(cause) || rendered == MAX_CAUSE_CLASSES) {
                sb.append(if (first) " caused by …" else ", …")
                break
            }
            sb.append(if (first) " caused by " else ", ").append(className(cause))
            first = false
            rendered++
            cause = cause.cause
        }
        return sb.toString()
    }

    private fun className(throwable: Throwable): String =
        throwable.javaClass.simpleName.ifEmpty { throwable.javaClass.name.substringAfterLast('.') }

    private fun location(throwable: Throwable): String {
        val frames = throwable.stackTrace
        if (frames.isEmpty()) return "no frame"
        val frame = frames.firstOrNull { it.className.startsWith(APP_PACKAGE_PREFIX) } ?: frames[0]
        // Emit the full class name so obfuscated classes in different com.envi.wispr.* packages stay retraceable.
        return "${frame.className}.${frame.methodName}:${frame.lineNumber}"
    }
}
