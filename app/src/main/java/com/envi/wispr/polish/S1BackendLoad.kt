package com.envi.wispr.polish

import java.util.Collections
import java.util.IdentityHashMap

/** A successful native construction and the candidates that failed before it, captured together. */
internal data class S1BackendLoad<T>(val runtime: T, val backend: String, val failedCodes: String)

internal fun <T> loadFirstS1Backend(
    units: List<String>,
    onFailed: (unit: String, error: Throwable) -> Unit = { _, _ -> },
    create: (String) -> T,
): S1BackendLoad<T> {
    val failed = mutableListOf<String>()
    var lastFailure: Throwable? = null
    for (unit in units) {
        try {
            return S1BackendLoad(create(unit), unit, failed.joinToString(","))
        } catch (error: Throwable) {
            failed += unit
            lastFailure = error
            // A diagnostic callback must never prevent trying the next backend candidate.
            try {
                onFailed(unit, error)
            } catch (_: Exception) {
                // Ignore logging hook errors so fallback still runs.
            }
        }
    }
    throw S1BackendLoadException(failed.joinToString(","), lastFailure)
}

/**
 * Content-free class name chain for a failed backend load: class names only, never exception text or stack frames.
 */
internal fun s1BackendFailureClassSummary(error: Throwable, maxCauses: Int = 4): String {
    val names = mutableListOf<String>()
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var current: Throwable? = error
    var causes = 0
    while (current != null && seen.add(current)) {
        names += current.javaClass.simpleName.ifEmpty { current.javaClass.name.substringAfterLast('.') }
        val next = current.cause ?: break
        if (next in seen || causes >= maxCauses) {
            names += "..."
            break
        }
        causes++
        current = next
    }
    return names.joinToString(" caused by ")
}

/** Content-free loaded log line with candidate order and any failed backends before the winner. */
internal fun formatS1LoadedLogLine(
    modelName: String,
    runtimeResult: String,
    modelStatus: String,
    candidates: List<String>,
    failedComputeUnits: String,
    majorFaults: Long?,
): String {
    val candidateText = candidates.joinToString(",").ifEmpty { "none" }
    val failedText = failedComputeUnits.ifEmpty { "none" }
    return "$modelName loaded: $runtimeResult; $modelStatus; candidates=$candidateText; failed=$failedText; majorFaults=${majorFaults ?: "unknown"}"
}

internal class S1BackendLoadException(val failedCodes: String, cause: Throwable?) : IllegalStateException("No S1 compute backend could load", cause)
