package com.envi.wispr.polish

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
