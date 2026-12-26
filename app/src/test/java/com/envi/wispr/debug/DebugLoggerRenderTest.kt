package com.envi.wispr.debug

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome (#194, `kotlin-patterns.md` RULE: no-content-in-diagnostics): what the logger writes for
 * a failure carries the failure's CLASS and one code location, never its message and never the message of
 * anything in its cause chain. A logcat line is readable by anyone with the phone on a cable, so a
 * transcript or a key inside an exception message is content leaving the app.
 *
 * Every expected value here is a LITERAL; nothing passes through [DebugLogger.render] on the way to the
 * assertion. The frame rows SET the stack-trace array explicitly so the branch each proves is the one it
 * names, not the one the JVM happened to produce.
 */
class DebugLoggerRenderTest {

    /** REVERT: render `throwable.toString()`, or hand the throwable to a three-argument `Log.e`. */
    @Test
    fun aThrowablesMessageNeverReachesTheLine() {
        val failure = RuntimeException(
            "TRANSCRIPT_MARKER https://provider.example/v1?k=SECRET_MARKER",
            IllegalStateException("MARKER2"),
        )
        val line = DebugLogger.render("Polish failed", failure)
        assertTrue(line, line.startsWith("Polish failed (RuntimeException at com.envi.wispr.debug.DebugLoggerRenderTest."))
        assertTrue(line, line.endsWith(") caused by IllegalStateException"))
        assertFalse(line, line.contains("TRANSCRIPT_MARKER"))
        assertFalse(line, line.contains("SECRET_MARKER"))
        assertFalse(line, line.contains("MARKER2"))
        assertFalse(line, line.contains("provider.example"))
    }

    /** REVERT: append a suffix when there is no throwable. */
    @Test
    fun noThrowableRendersTheMessageAlone() {
        assertEquals("x", DebugLogger.render("x", null))
    }

    /** REVERT: take the top frame unconditionally. */
    @Test
    fun prefersTheFirstAppFrameAndFallsBackToTheTop() {
        val lib = StackTraceElement("lib.Frame", "a", "Frame.kt", 1)
        val ours = StackTraceElement("com.envi.wispr.x.Y", "b", "Y.kt", 2)

        val throughOurCode = RuntimeException("m").apply { stackTrace = arrayOf(lib, ours) }
        assertEquals("x (RuntimeException at com.envi.wispr.x.Y.b:2)", DebugLogger.render("x", throughOurCode))

        val libraryOnly = RuntimeException("m").apply { stackTrace = arrayOf(lib) }
        assertEquals("x (RuntimeException at lib.Frame.a:1)", DebugLogger.render("x", libraryOnly))
    }

    /** REVERT: index the first frame without the empty guard (the render then throws). */
    @Test
    fun emptyStackRendersNoFrame() {
        val bare = RuntimeException("m").apply { stackTrace = emptyArray() }
        assertEquals("x (RuntimeException at no frame)", DebugLogger.render("x", bare))
    }

    /**
     * REVERT: drop the identity set (the two-node loop then never ends; the timeout is the tell) or the
     * cap (six names appear).
     */
    @Test(timeout = 5_000)
    fun causeWalkStopsAtARepeatOrFourClasses() {
        val a = RuntimeException("a").apply { stackTrace = emptyArray() }
        val b = IllegalStateException("b", a)
        a.initCause(b)
        assertEquals("x (RuntimeException at no frame) caused by IllegalStateException, …", DebugLogger.render("x", a))

        var deep: Throwable = IllegalArgumentException("6")
        for (i in 5 downTo 1) deep = IllegalArgumentException("$i", deep)
        val top = RuntimeException("0", deep).apply { stackTrace = emptyArray() }
        assertEquals(
            "x (RuntimeException at no frame) caused by IllegalArgumentException, IllegalArgumentException, " +
                "IllegalArgumentException, IllegalArgumentException, …",
            DebugLogger.render("x", top),
        )
        assertEquals(4, DebugLogger.MAX_CAUSE_CLASSES)
    }

    /** REVERT: call `Log.d` in release builds or skip `LocalLog.line` in release builds. */
    @Test
    fun debugRoutingGatesLogcatOnDebugBuildWhilePreservingLocalLog() {
        var logcatCalls = 0
        var localCalls = 0

        DebugLogger.routeDebug(debugBuild = false, logcat = { logcatCalls++ }, local = { localCalls++ })
        assertEquals(0, logcatCalls)
        assertEquals(1, localCalls)

        DebugLogger.routeDebug(debugBuild = true, logcat = { logcatCalls++ }, local = { localCalls++ })
        assertEquals(1, logcatCalls)
        assertEquals(2, localCalls)
    }

    /** REVERT: evaluate lazy debug messages when neither sink is active, or emit to release logcat. */
    @Test
    fun lazyDebugRoutingSkipsFormattingWhenInactiveAndKeepsReleaseLogcatSilent() {
        val logcatLines = mutableListOf<String>()
        val localLines = mutableListOf<String>()
        var evaluations = 0

        DebugLogger.routeLazyDebug(
            debugBuild = false,
            localAccepting = false,
            message = {
                evaluations++
                "package=com.bank.app"
            },
            logcat = logcatLines::add,
            local = localLines::add,
        )
        assertEquals(0, evaluations)
        assertEquals(emptyList<String>(), logcatLines)
        assertEquals(emptyList<String>(), localLines)

        DebugLogger.routeLazyDebug(
            debugBuild = false,
            localAccepting = true,
            message = {
                evaluations++
                "package=com.bank.app"
            },
            logcat = logcatLines::add,
            local = localLines::add,
        )
        assertEquals(1, evaluations)
        assertEquals(emptyList<String>(), logcatLines)
        assertEquals(listOf("package=com.bank.app"), localLines)

        DebugLogger.routeLazyDebug(
            debugBuild = true,
            localAccepting = false,
            message = {
                evaluations++
                "package=com.example.chat"
            },
            logcat = logcatLines::add,
            local = localLines::add,
        )
        assertEquals(2, evaluations)
        assertEquals(listOf("package=com.example.chat"), logcatLines)
        assertEquals(listOf("package=com.bank.app", "package=com.example.chat"), localLines)
    }

    /** REVERT: write the detailed package-bearing line to release logcat or drop it from Detailed local logs. */
    @Test
    fun logWithLocalDetailRedactsReleaseLogcatWhilePreservingDebugAndLocalLog() {
        val logcatLines = mutableListOf<String>()
        val localLines = mutableListOf<String>()
        var releaseEvaluations = 0
        var detailedEvaluations = 0

        DebugLogger.routeLogWithLocalDetail(
            debugBuild = false,
            localAccepting = false,
            releaseLogcatMessage = {
                releaseEvaluations++
                "Pinned original editor window=7"
            },
            detailedMessage = {
                detailedEvaluations++
                "Pinned original editor package=com.bank.app window=7"
            },
            logcat = logcatLines::add,
            local = localLines::add,
        )
        assertEquals(1, releaseEvaluations)
        assertEquals(0, detailedEvaluations)
        assertEquals(listOf("Pinned original editor window=7"), logcatLines)
        assertEquals(emptyList<String>(), localLines)

        DebugLogger.routeLogWithLocalDetail(
            debugBuild = false,
            localAccepting = true,
            releaseLogcatMessage = {
                releaseEvaluations++
                "Pinned original editor window=7"
            },
            detailedMessage = {
                detailedEvaluations++
                "Pinned original editor package=com.bank.app window=7"
            },
            logcat = logcatLines::add,
            local = localLines::add,
        )
        assertEquals(2, releaseEvaluations)
        assertEquals(1, detailedEvaluations)
        assertEquals(
            listOf("Pinned original editor window=7", "Pinned original editor window=7"),
            logcatLines,
        )
        assertEquals(listOf("Pinned original editor package=com.bank.app window=7"), localLines)

        DebugLogger.routeLogWithLocalDetail(
            debugBuild = true,
            localAccepting = true,
            releaseLogcatMessage = {
                releaseEvaluations++
                "Pinned original editor window=7"
            },
            detailedMessage = {
                detailedEvaluations++
                "Pinned original editor package=com.example.chat window=7"
            },
            logcat = logcatLines::add,
            local = localLines::add,
        )
        assertEquals(2, releaseEvaluations)
        assertEquals(2, detailedEvaluations)
        assertEquals("Pinned original editor package=com.example.chat window=7", logcatLines.last())
        assertEquals("Pinned original editor package=com.example.chat window=7", localLines.last())
    }
}
