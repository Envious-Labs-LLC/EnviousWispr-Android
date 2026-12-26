package com.envi.wispr.processing

import com.envi.wispr.polish.PolishReason
import com.envi.wispr.polish.S1LoadConfiguration

/** Actionable recovery step surfaced inline when S1-mini is running on CPU instead of GPU. */
internal enum class ProcessingRecoveryAction {
    RETRY_PREFERRED,
    CHECK_PREFERRED,
}

/**
 * Plain-English diagnostics explaining why CPU was or will be used, derived directly from [S1LoadConfiguration.candidates].
 * Contains fixed plain-English copy only, never raw stack traces, file paths, or em/en dashes.
 */
internal data class ProcessingCardDiagnostics(
    val whyCpuTitle: String? = null,
    val whyCpuDetail: String? = null,
    val sidelinedBackend: ProcessingBackend? = null,
    val primaryAction: ProcessingRecoveryAction? = null,
    val offerSwitchToAutomatic: Boolean = false,
    val gpuUnavailableReason: String? = null,
    val candidates: List<ProcessingBackend> = emptyList(),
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
 * Computes plain-English CPU diagnostics and recovery controls using [S1LoadConfiguration.candidates] as the
 * single route-selection authority.
 */
internal fun processingCardDiagnostics(
    preference: ProcessingPreference,
    implemented: Set<ProcessingBackend>,
    qualification: ProcessingQualification,
    contextId: String,
    latestObservation: ProcessingObservation?,
    runtimeNote: String?,
    modelReady: Boolean,
    modelId: String = "s1-mini",
    fallbackQualified: Set<ProcessingBackend> = emptySet(),
): ProcessingCardDiagnostics {
    val activeQualification = qualification.takeIf { contextId.isNotEmpty() && it.contextId == contextId }
    val qualified = activeQualification?.backends ?: fallbackQualified
    val failedAtRevision = activeQualification?.failedAtRevision ?: emptyMap()
    val attemptedFailedBackends = activeQualification?.let { it.evidenceStamps.keys - it.backends } ?: emptySet()
    val gpuEvidenceStamp = activeQualification?.evidenceStamps?.get(ProcessingBackend.GPU)
    val candidates = if (contextId.isNotEmpty()) {
        S1LoadConfiguration(contextId, implemented, preference, qualification).candidates
    } else {
        preference.candidates(implemented, qualified)
    }

    val gpuUnavailable = if (ProcessingBackend.GPU !in implemented && !runtimeNote.isNullOrBlank()) {
        plainEnglishRuntimeReason(runtimeNote)
    } else {
        null
    }

    val latestLocal = latestObservation?.local?.takeIf {
        latestObservation.reason == PolishReason.POLISHED && it.acceptedLocalText && it.modelId == modelId
    }
    val latestUsedCpu = latestLocal?.backend == ProcessingBackend.CPU
    val latestGpuFailed = latestUsedCpu && ProcessingBackend.GPU in latestLocal!!.failedBackends
    val cpuTitle = if (latestUsedCpu) WHY_CPU_WAS_USED_TITLE else WHY_CPU_WILL_BE_USED_TITLE

    if (ProcessingBackend.GPU !in implemented) {
        return if (gpuUnavailable != null && modelReady) {
            ProcessingCardDiagnostics(
                whyCpuTitle = cpuTitle,
                whyCpuDetail = gpuUnavailable,
                gpuUnavailableReason = gpuUnavailable,
                candidates = candidates,
            )
        } else {
            ProcessingCardDiagnostics(gpuUnavailableReason = gpuUnavailable, candidates = candidates)
        }
    }

    val order = (preference.customOrder ?: BackendOrder.DEFAULT).backends
    val nextFirst = candidates.firstOrNull()

    if (!preference.automatic && modelReady) {
        if (nextFirst == ProcessingBackend.CPU) {
            // Case A/C: Custom order ranks GPU ahead of CPU, but S1LoadConfiguration.candidates selects CPU first.
            val skipped = order.takeWhile { it != ProcessingBackend.CPU }.firstOrNull { it in implemented }
            if (skipped != null) {
                val failedRevision = failedAtRevision[skipped]
                return when {
                    failedRevision != null && preference.retryRevision <= failedRevision -> ProcessingCardDiagnostics(
                        whyCpuTitle = cpuTitle,
                        whyCpuDetail = "${skipped.label} (${skipped.shortLabel}) failed on an earlier dictation, so Custom order is using CPU until you retry ${skipped.shortLabel} or switch to Automatic.",
                        sidelinedBackend = skipped,
                        primaryAction = ProcessingRecoveryAction.RETRY_PREFERRED,
                        offerSwitchToAutomatic = true,
                        candidates = candidates,
                    )
                    skipped in attemptedFailedBackends -> ProcessingCardDiagnostics(
                        whyCpuTitle = cpuTitle,
                        whyCpuDetail = "${skipped.label} (${skipped.shortLabel}) failed on this version of Android, so Custom order is using CPU only. Check ${skipped.shortLabel} or switch to Automatic to try ${skipped.shortLabel} again.",
                        sidelinedBackend = skipped,
                        primaryAction = ProcessingRecoveryAction.CHECK_PREFERRED,
                        offerSwitchToAutomatic = true,
                        candidates = candidates,
                    )
                    else -> ProcessingCardDiagnostics(
                        whyCpuTitle = cpuTitle,
                        whyCpuDetail = "${skipped.label} (${skipped.shortLabel}) is not checked on this version of Android yet, so Custom order is using CPU only. Check ${skipped.shortLabel} or switch to Automatic to use ${skipped.shortLabel}.",
                        sidelinedBackend = skipped,
                        primaryAction = ProcessingRecoveryAction.CHECK_PREFERRED,
                        offerSwitchToAutomatic = true,
                        candidates = candidates,
                    )
                }
            }

            // Case B: Custom order itself puts CPU ahead of GPU and candidates selects CPU first.
            val gpuUnqualified = ProcessingBackend.GPU !in qualified
            val cpuQualified = ProcessingBackend.CPU in qualified
            val gpuFallbackAvailable = ProcessingBackend.GPU in candidates
            val gpuFailedPreviously = ProcessingBackend.GPU in failedAtRevision
            val gpuAttemptedFailed = ProcessingBackend.GPU in attemptedFailedBackends
            val fallbackPrefix = if (latestGpuFailed) {
                "Graphics (GPU) could not load on your last dictation, so CPU took over. "
            } else {
                ""
            }
            val checkStep = if (cpuQualified) {
                "Check GPU, then move it above CPU, or switch to Automatic."
            } else {
                "Check GPU or switch to Automatic to use GPU first."
            }
            val detail = fallbackPrefix + when {
                gpuUnqualified && gpuAttemptedFailed && !gpuFallbackAvailable ->
                    if (cpuQualified) {
                        "Custom order puts CPU ahead of GPU. GPU failed on this version of Android. Check GPU again, then move it above CPU, or switch to Automatic to try GPU first."
                    } else {
                        "Custom order puts CPU ahead of GPU. GPU failed on this version of Android. Check GPU again or switch to Automatic to try GPU first."
                    }
                gpuUnqualified && gpuFailedPreviously && !gpuFallbackAvailable ->
                    "Custom order puts CPU ahead of GPU. GPU failed on an earlier dictation. $checkStep"
                gpuUnqualified && gpuFallbackAvailable ->
                    "Custom order puts CPU ahead of GPU. GPU is available as a fallback. $checkStep"
                gpuUnqualified ->
                    "Custom order puts CPU ahead of GPU, and GPU is not checked on this version of Android yet. $checkStep"
                cpuQualified ->
                    "Custom order puts CPU ahead of GPU. Move Graphics (GPU) above CPU or switch to Automatic to use GPU first."
                else ->
                    "Custom order puts CPU ahead of GPU. Switch to Automatic to use GPU first."
            }
            return ProcessingCardDiagnostics(
                whyCpuTitle = cpuTitle,
                whyCpuDetail = detail,
                sidelinedBackend = if (gpuUnqualified) ProcessingBackend.GPU else null,
                primaryAction = if (gpuUnqualified) ProcessingRecoveryAction.CHECK_PREFERRED else null,
                offerSwitchToAutomatic = true,
                candidates = candidates,
            )
        }

        // Case A (post-retry): retryRevision opened GPU back up and candidates now puts GPU first.
        val gpuFailedRevision = failedAtRevision[ProcessingBackend.GPU]
        if (nextFirst == ProcessingBackend.GPU && gpuFailedRevision != null && preference.retryRevision > gpuFailedRevision) {
            return ProcessingCardDiagnostics(
                whyCpuTitle = if (latestUsedCpu) WHY_CPU_WAS_USED_TITLE else GPU_RETRY_QUEUED_TITLE,
                whyCpuDetail = "Graphics (GPU) failed on an earlier dictation and will be tried first on your next dictation.",
                sidelinedBackend = ProcessingBackend.GPU,
                offerSwitchToAutomatic = true,
                candidates = candidates,
            )
        }
    }

    // Case E: Last dictation fell back to CPU after GPU failed to load, and GPU is now the first candidate.
    if (modelReady && latestGpuFailed) {
        val local = latestLocal!!
        val differentContext = contextId.isNotEmpty() && local.contextId != contextId
        val requalifiedAfterFailure = local.loadStamp != null &&
            ProcessingBackend.GPU in qualified &&
            gpuEvidenceStamp?.newerThan(local.loadStamp) == true
        // Mirrors `S1LoadedConfiguration.matches`: any preference change (mode switch, reorder, or retry)
        // invalidates the cached CPU fallback so the next dictation reloads and tries GPU first.
        val preferenceInvalidatedFallback = preference != local.preference
        val gpuFirstNext = nextFirst == ProcessingBackend.GPU
        return when {
            !gpuFirstNext -> ProcessingCardDiagnostics(
                whyCpuTitle = WHY_CPU_WAS_USED_TITLE,
                whyCpuDetail = "Graphics (GPU) could not load on your last dictation, so CPU took over.",
                candidates = candidates,
            )
            differentContext -> ProcessingCardDiagnostics(
                whyCpuTitle = WHY_CPU_WAS_USED_TITLE,
                whyCpuDetail = "Graphics (GPU) could not load on your last dictation, so CPU took over. GPU will be tried first on your next dictation after the system or model update.",
                candidates = candidates,
            )
            requalifiedAfterFailure -> ProcessingCardDiagnostics(
                whyCpuTitle = WHY_CPU_WAS_USED_TITLE,
                whyCpuDetail = "Graphics (GPU) could not load on your last dictation, so CPU took over. GPU passed its check and will be tried first on your next dictation.",
                candidates = candidates,
            )
            preferenceInvalidatedFallback -> ProcessingCardDiagnostics(
                whyCpuTitle = WHY_CPU_WAS_USED_TITLE,
                whyCpuDetail = "Graphics (GPU) could not load on your last dictation, so CPU took over. GPU will be tried first on your next dictation.",
                candidates = candidates,
            )
            else -> ProcessingCardDiagnostics(
                whyCpuTitle = WHY_CPU_WAS_USED_TITLE,
                whyCpuDetail = "Graphics (GPU) could not load on your last dictation, so CPU took over. Tap Retry GPU to try GPU again on your next dictation.",
                sidelinedBackend = ProcessingBackend.GPU,
                primaryAction = ProcessingRecoveryAction.RETRY_PREFERRED,
                candidates = candidates,
            )
        }
    }

    if (modelReady && latestUsedCpu) {
        val detail = when {
            nextFirst != ProcessingBackend.GPU ->
                "Your last dictation used CPU."
            preference.automatic && !latestLocal!!.preference.automatic ->
                "Your last dictation used CPU under Custom order. Automatic will try GPU first on your next dictation."
            else ->
                "Your last dictation used CPU. GPU will be tried first on your next dictation."
        }
        return ProcessingCardDiagnostics(
            whyCpuTitle = WHY_CPU_WAS_USED_TITLE,
            whyCpuDetail = detail,
            candidates = candidates,
        )
    }

    return ProcessingCardDiagnostics(candidates = candidates)
}

/** Plain-English status line for one backend in the "Other choices" section, backed by [candidates]. */
internal fun otherChoiceBackendMessage(
    backend: ProcessingBackend,
    implemented: Set<ProcessingBackend>,
    modelReady: Boolean,
    checking: Boolean,
    checkStatus: ProcessingCheckStatus?,
    preference: ProcessingPreference,
    failedRevision: Long?,
    attemptedFailed: Boolean,
    candidates: List<ProcessingBackend>,
    gpuUnavailableReason: String?,
): String = when {
    backend !in implemented && backend == ProcessingBackend.GPU && gpuUnavailableReason != null ->
        gpuUnavailableReason
    backend !in implemented -> "Not supported for this model in this version."
    !modelReady -> "Download and verify the model first."
    checking -> "Checking on this device"
    checkStatus == ProcessingCheckStatus.RUNTIME_FAILED -> "Local model software could not start."
    checkStatus == ProcessingCheckStatus.MODEL_MISSING -> "Download the model first."
    checkStatus == ProcessingCheckStatus.EXPIRED -> "The check did not finish. Try again."
    checkStatus != null -> "This option did not pass its model check."
    failedRevision != null && preference.retryRevision > failedRevision && candidates.firstOrNull() == backend ->
        "Failed earlier. ${backend.shortLabel} will be tried first on your next dictation."
    failedRevision != null && preference.retryRevision > failedRevision && backend in candidates ->
        "Failed earlier. ${backend.shortLabel} is available as a fallback on your next dictation."
    failedRevision != null ->
        "Failed on an earlier dictation. Retry or check to try again."
    attemptedFailed ->
        "Failed on this version of Android. Tap Check ${backend.shortLabel} to try again."
    else -> "Not checked on this phone yet."
}

private const val WHY_CPU_WAS_USED_TITLE = "Why CPU was used"
private const val WHY_CPU_WILL_BE_USED_TITLE = "Why CPU will be used"
private const val GPU_RETRY_QUEUED_TITLE = "Graphics (GPU) retry queued"
