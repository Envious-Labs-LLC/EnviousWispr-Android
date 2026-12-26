package com.envi.wispr.polish

import com.envi.wispr.debug.DebugLogger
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
            onFailed = { unit, error -> failedCallbacks += unit to DebugLogger.classChain(error) },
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
        assertTrue(source.contains("DebugLogger.warn(TAG, \"GenieX backend \$unit failed: \${DebugLogger.classChain(failure)}\")"))
    }

    @Test(timeout = 5_000)
    fun debugLoggerClassChainEmitsOnlyClassNamesAndBoundsCyclesAndDepth() {
        val inner = UnsatisfiedLinkError("secret/path/libOpenCL.so")
        val outer = IllegalStateException("secret prompt text", inner)
        val chain = DebugLogger.classChain(outer)
        assertEquals("IllegalStateException caused by UnsatisfiedLinkError", chain)
        assertFalse(chain.contains("secret"))
        assertFalse(chain.contains("libOpenCL"))

        val single = IllegalArgumentException("secret single")
        assertEquals("IllegalArgumentException", DebugLogger.classChain(single))

        val anon = object : RuntimeException("secret anon") {}
        assertTrue(DebugLogger.classChain(anon).isNotBlank())
        assertFalse(DebugLogger.classChain(anon).contains("secret"))

        val a = RuntimeException("a")
        val b = IllegalStateException("b", a)
        a.initCause(b)
        assertEquals("RuntimeException caused by IllegalStateException, …", DebugLogger.classChain(a))

        var deep: Throwable = IllegalArgumentException("6")
        for (i in 5 downTo 1) deep = IllegalArgumentException("$i", deep)
        val top = RuntimeException("0", deep)
        assertEquals(
            "RuntimeException caused by IllegalArgumentException, IllegalArgumentException, " +
                "IllegalArgumentException, IllegalArgumentException, …",
            DebugLogger.classChain(top),
        )
    }
}
