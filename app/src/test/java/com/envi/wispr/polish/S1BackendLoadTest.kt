package com.envi.wispr.polish

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Product Outcome: a failed preferred construction must move to the next candidate and report its winner. */
class S1BackendLoadTest {
    @Test fun aRealCandidateFailureAttemptsCpuAndCapturesTheGpuFailure() {
        val calls = mutableListOf<String>()
        val failedCallbacks = mutableListOf<Pair<String, String>>()
        val native = Any()
        val loaded = loadFirstS1Backend(
            units = listOf("gpu", "cpu"),
            onFailed = { unit, error -> failedCallbacks += unit to s1BackendFailureClassSummary(error) },
        ) { unit ->
            calls += unit
            if (unit == "gpu") throw IllegalStateException("secret user prompt must never appear")
            native
        }
        assertEquals(listOf("gpu", "cpu"), calls)
        assertSame(native, loaded.runtime)
        assertEquals("cpu", loaded.backend)
        assertEquals("gpu", loaded.failedCodes)
        assertEquals(listOf("gpu" to "IllegalStateException"), failedCallbacks)
    }

    @Test fun allFailuresRetainTheirIndividualCandidatesWithoutClaimingAWinner() {
        val reported = mutableListOf<String>()
        val error = runCatching {
            loadFirstS1Backend(
                units = listOf("cpu", "gpu"),
                onFailed = { unit, _ -> reported += unit },
            ) { error("Cannot construct") }
        }.exceptionOrNull() as S1BackendLoadException
        assertEquals("cpu,gpu", error.failedCodes)
        assertEquals(listOf("cpu", "gpu"), reported)
    }

    @Test fun aDiagnosticCallbackFailureNeverBlocksCpuFallback() {
        val native = Any()
        val loaded = loadFirstS1Backend(
            units = listOf("gpu", "cpu"),
            onFailed = { _, _ -> throw RuntimeException("logger unavailable") },
        ) { unit ->
            if (unit == "gpu") error("GPU failed")
            native
        }
        assertSame(native, loaded.runtime)
        assertEquals("cpu", loaded.backend)
        assertEquals("gpu", loaded.failedCodes)
    }

    @Test fun failureClassSummaryNeverIncludesExceptionTextAndBoundsCauseChains() {
        val inner = UnsatisfiedLinkError("secret/path/libOpenCL.so")
        val outer = IllegalStateException("secret prompt text", inner)
        val summary = s1BackendFailureClassSummary(outer)
        assertEquals("IllegalStateException caused by UnsatisfiedLinkError", summary)
        assertFalse(summary.contains("secret"))
        assertFalse(summary.contains("libOpenCL"))

        // Anonymous subclass falls back to outer class name rather than blank.
        val anon = object : RuntimeException("secret anon") {}
        assertTrue(s1BackendFailureClassSummary(anon).isNotBlank())
        assertFalse(s1BackendFailureClassSummary(anon).contains("secret"))

        // Cyclic cause chain terminates cleanly.
        val a = IllegalStateException("a")
        val b = IllegalArgumentException("b", a)
        a.initCause(b)
        assertEquals("IllegalStateException caused by IllegalArgumentException caused by ...", s1BackendFailureClassSummary(a))

        // Deep cause chain caps at maxCauses.
        val c5 = RuntimeException("5")
        val c4 = IllegalStateException("4", c5)
        val c3 = IllegalArgumentException("3", c4)
        val c2 = UnsupportedOperationException("2", c3)
        val c1 = SecurityException("1", c2)
        val root = IndexOutOfBoundsException("0").apply { initCause(c1) }
        assertEquals(
            "IndexOutOfBoundsException caused by SecurityException caused by UnsupportedOperationException caused by IllegalArgumentException caused by IllegalStateException caused by ...",
            s1BackendFailureClassSummary(root, maxCauses = 4),
        )
    }

    @Test fun loadedLogLineIncludesCandidatesAndFailedBackends() {
        val withFailure = formatS1LoadedLogLine(
            modelName = "S1-mini",
            runtimeResult = "geniex-0.4.0-llama_cpp on cpu",
            modelStatus = "Ready on CPU in 412ms (S1-mini)",
            candidates = listOf("gpu", "cpu"),
            failedComputeUnits = "gpu",
            majorFaults = 12L,
        )
        assertEquals(
            "S1-mini loaded: geniex-0.4.0-llama_cpp on cpu; Ready on CPU in 412ms (S1-mini); candidates=gpu,cpu; failed=gpu; majorFaults=12",
            withFailure,
        )

        val clean = formatS1LoadedLogLine(
            modelName = "S1-mini",
            runtimeResult = "geniex-0.4.0-llama_cpp on gpu",
            modelStatus = "Ready on GPU in 205ms (S1-mini)",
            candidates = listOf("gpu", "cpu"),
            failedComputeUnits = "",
            majorFaults = null,
        )
        assertEquals(
            "S1-mini loaded: geniex-0.4.0-llama_cpp on gpu; Ready on GPU in 205ms (S1-mini); candidates=gpu,cpu; failed=none; majorFaults=unknown",
            clean,
        )
    }

    @Test fun genieXRuntimeLogsFailedBackendClassNameThroughOnFailed() {
        val source = File("src/main/java/com/envi/wispr/polish/S1GenieXRuntime.kt").readText()
        assertTrue(source.contains("onFailed = { unit, failure ->"))
        assertTrue(source.contains("DebugLogger.warn(TAG, \"GenieX backend \$unit failed: \${s1BackendFailureClassSummary(failure)}\")"))
    }
}
