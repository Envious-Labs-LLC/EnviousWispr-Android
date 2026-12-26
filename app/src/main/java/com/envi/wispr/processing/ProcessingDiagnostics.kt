package com.envi.wispr.processing

import com.envi.wispr.polish.PolishReason

/** Actionable recovery step surfaced inline when S1-mini is running on CPU instead of GPU. */
internal enum class ProcessingRecoveryAction {
    RETRY_PREFERRED,
    CHECK_PREFERRED,
}

/**
 * Plain-English diagnostics explaining why CPU is being used (or why a higher-priority option is skipped).
 * Contains fixed plain-English copy only, never raw stack traces, file paths, or em/en dashes.
 */
internal data class ProcessingCardDiagnostics(
    val whyCpuTitle: String? = null,
    val whyCpuDetail: String? = null,
    val sidelinedBackend: ProcessingBackend? = null,
    val primaryAction: ProcessingRecoveryAction? = null,
    val offerSwitchToAutomatic: Boolean = false,
    val gpuUnavailableReason: String? = null,
)

/** Translates `S1RuntimeKind.reason` into plain English without exposing linker paths or hex masks. */
internal fun plainEnglishRuntimeReason(runtimeNote: String): String = when {
    runtimeNote.startsWith("OpenCL:", ignoreCase = true) -> when {
        runtimeNote.contains("libggml-opencl", ignoreCase = true) ||
            runtimeNote.contains("symbol", ignoreCase = true) ->
            "Android on this phone could not bind all required graphics driver (OpenCL) features, so CPU is used."
        runtimeNote.contains("libOpenCL", ignoreCase = true) ||
            runtimeNote.contains("not found", ignoreCase = true) ||
            runtimeNote.contains("dlopen", ignoreCase = true) ->
            "This phone did not expose the Android graphics driver (OpenCL) to the app, so CPU is used."
        else ->
            "Graphics acceleration (OpenCL) is unavailable on this phone, so CPU is used."
    }
    runtimeNote.startsWith("missing hwcap", ignoreCase = true) ||
        runtimeNote.startsWith("missing i8mm", ignoreCase = true) ->
        "This phone's processor does not support the graphics engine for this model, so CPU is used."
    runtimeNote.equals("processor features unreadable", ignoreCase = true) ->
        "This phone could not report the processor features needed for graphics acceleration, so CPU is used."
    else ->
        "Graphics acceleration is unavailable on this phone, so CPU is used."
}

/**
 * Computes plain-English "Why CPU was used" diagnostics and recovery controls for [ProcessingPreferenceCard].
 */
internal fun processingCardDiagnostics(
    preference: ProcessingPreference,
    implemented: Set<ProcessingBackend>,
    qualified: Set<ProcessingBackend>,
    failedAtRevision: Map<ProcessingBackend, Long>,
    attemptedFailedBackends: Set<ProcessingBackend>,
    gpuEvidenceStamp: ProcessingEvidenceStamp?,
    latestObservation: ProcessingObservation?,
    runtimeNote: String?,
    modelReady: Boolean,
    modelId: String = "s1-mini",
    contextId: String? = null,
): ProcessingCardDiagnostics {
    val gpuUnavailable = if (ProcessingBackend.GPU !in implemented && !runtimeNote.isNullOrBlank()) {
        plainEnglishRuntimeReason(runtimeNote)
    } else {
        null
    }

    if (ProcessingBackend.GPU !in implemented) {
        return if (gpuUnavailable != null && modelReady) {
            ProcessingCardDiagnostics(
                whyCpuTitle = WHY_CPU_TITLE,
                whyCpuDetail = gpuUnavailable,
                gpuUnavailableReason = gpuUnavailable,
            )
        } else {
            ProcessingCardDiagnostics(gpuUnavailableReason = gpuUnavailable)
        }
    }

    val order = (preference.customOrder ?: BackendOrder.DEFAULT).backends
    val available = order.filter { modelReady && it in implemented && it in qualified }
    val latestLocal = latestObservation?.local?.takeIf {
        latestObservation.reason == PolishReason.POLISHED && it.acceptedLocalText && it.modelId == modelId
    }
    val latestUsedCpu = latestLocal?.backend == ProcessingBackend.CPU
    val latestGpuFailed = latestUsedCpu && ProcessingBackend.GPU in latestLocal!!.failedBackends

    if (!preference.automatic && modelReady) {
        // Case A/C: Custom order wants a higher-priority implemented option (GPU), but CPU is serving instead.
        if (available.firstOrNull() == ProcessingBackend.CPU) {
            val skipped = order.takeWhile { it != ProcessingBackend.CPU }.firstOrNull { it in implemented }
            if (skipped != null) {
                val failedRevision = failedAtRevision[skipped]
                return when {
                    failedRevision != null && preference.retryRevision <= failedRevision -> ProcessingCardDiagnostics(
                        whyCpuTitle = WHY_CPU_TITLE,
                        whyCpuDetail = "${skipped.label} (${skipped.shortLabel}) failed on an earlier dictation, so Custom order is using CPU until you retry ${skipped.shortLabel} or switch to Automatic.",
                        sidelinedBackend = skipped,
                        primaryAction = ProcessingRecoveryAction.RETRY_PREFERRED,
                        offerSwitchToAutomatic = true,
                    )
                    failedRevision != null -> ProcessingCardDiagnostics(
                        whyCpuTitle = WHY_CPU_TITLE,
                        whyCpuDetail = "${skipped.label} (${skipped.shortLabel}) failed on an earlier dictation and will be tried again on your next dictation.",
                        sidelinedBackend = skipped,
                        offerSwitchToAutomatic = true,
                    )
                    skipped in attemptedFailedBackends -> ProcessingCardDiagnostics(
                        whyCpuTitle = WHY_CPU_TITLE,
                        whyCpuDetail = "${skipped.label} (${skipped.shortLabel}) failed on this version of Android, so Custom order is using CPU only. Check ${skipped.shortLabel} or switch to Automatic to try ${skipped.shortLabel} again.",
                        sidelinedBackend = skipped,
                        primaryAction = ProcessingRecoveryAction.CHECK_PREFERRED,
                        offerSwitchToAutomatic = true,
                    )
                    else -> ProcessingCardDiagnostics(
                        whyCpuTitle = WHY_CPU_TITLE,
                        whyCpuDetail = "${skipped.label} (${skipped.shortLabel}) is not checked on this version of Android yet, so Custom order is using CPU only. Check ${skipped.shortLabel} or switch to Automatic to use ${skipped.shortLabel}.",
                        sidelinedBackend = skipped,
                        primaryAction = ProcessingRecoveryAction.CHECK_PREFERRED,
                        offerSwitchToAutomatic = true,
                    )
                }
            }
        }

        // Case B: Custom order itself puts CPU ahead of GPU (including phones saved before the custom-order fix).
        if (order.firstOrNull { it in implemented } == ProcessingBackend.CPU) {
            val gpuUnqualified = ProcessingBackend.GPU !in qualified
            return ProcessingCardDiagnostics(
                whyCpuTitle = WHY_CPU_TITLE,
                whyCpuDetail = if (gpuUnqualified) {
                    "Custom order puts CPU ahead of GPU, and GPU is not checked on this version of Android yet. Check GPU or switch to Automatic to use GPU first."
                } else {
                    "Custom order puts CPU ahead of GPU. Move Graphics (GPU) up or switch to Automatic to use GPU first."
                },
                sidelinedBackend = if (gpuUnqualified) ProcessingBackend.GPU else null,
                primaryAction = if (gpuUnqualified) ProcessingRecoveryAction.CHECK_PREFERRED else null,
                offerSwitchToAutomatic = true,
            )
        }
    }

    // Case E: GPU is supported and first in order, and the last dictation fell back to CPU.
    if (modelReady && latestGpuFailed) {
        val local = latestLocal!!
        val differentContext = contextId != null && local.contextId != contextId
        val requalifiedAfterFailure = local.loadStamp != null &&
            ProcessingBackend.GPU in qualified &&
            gpuEvidenceStamp?.newerThan(local.loadStamp) == true
        val retryQueued = preference.retryRevision > local.preference.retryRevision
        return when {
            differentContext -> ProcessingCardDiagnostics(
                whyCpuTitle = WHY_CPU_TITLE,
                whyCpuDetail = "Graphics (GPU) could not load on your last dictation, so CPU took over. Your next dictation will try GPU again after the system or model update.",
            )
            requalifiedAfterFailure -> ProcessingCardDiagnostics(
                whyCpuTitle = WHY_CPU_TITLE,
                whyCpuDetail = "Graphics (GPU) could not load on your last dictation, so CPU took over. GPU passed its check and will be tried first on your next dictation.",
            )
            retryQueued -> ProcessingCardDiagnostics(
                whyCpuTitle = WHY_CPU_TITLE,
                whyCpuDetail = "Graphics (GPU) could not load on your last dictation, so CPU took over. GPU will be tried again on your next dictation.",
            )
            else -> ProcessingCardDiagnostics(
                whyCpuTitle = WHY_CPU_TITLE,
                whyCpuDetail = "Graphics (GPU) could not load on your last dictation, so CPU took over. Tap Retry GPU to try GPU again on your next dictation.",
                sidelinedBackend = ProcessingBackend.GPU,
                primaryAction = ProcessingRecoveryAction.RETRY_PREFERRED,
            )
        }
    }

    if (modelReady && latestUsedCpu) {
        val detail = if (preference.automatic && !latestLocal!!.preference.automatic) {
            "Your last dictation used CPU under Custom order. Automatic will try GPU first on your next dictation."
        } else {
            "Your last dictation used CPU. Your next dictation will try GPU first."
        }
        return ProcessingCardDiagnostics(
            whyCpuTitle = WHY_CPU_TITLE,
            whyCpuDetail = detail,
        )
    }

    return ProcessingCardDiagnostics()
}

private const val WHY_CPU_TITLE = "Why CPU was used"
