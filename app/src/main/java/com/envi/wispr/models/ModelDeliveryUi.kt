package com.envi.wispr.models

internal enum class ModelUiAction { DOWNLOAD, PAUSE, RESUME, RETRY, REPAIR, REMOVE, UPDATE, CANCEL, NONE }

/**
 * What a model's status MEANS, beside the label that says it (#64). Set in the same branch as each label,
 * so the two cannot drift; consumers classify on this and never on the label string.
 */
internal enum class ModelHealth { READY, NOT_READY, BROKEN, UNKNOWN }

internal data class ModelUiState(
    val label: String,
    val health: ModelHealth,
    val bytes: Long = 0L,
    val total: Long = 0L,
    val reason: String? = null,
    val action: ModelUiAction = ModelUiAction.NONE,
    /** A queued download waits for Wi-Fi while the phone is off it; the card offers mobile data beside Pause (#108). */
    val offersMobileData: Boolean = false,
    /** The foreground download worker is actively running (not merely queued or waiting on constraints) (#642). */
    val transferRunning: Boolean = false,
)

/** Maps persisted WorkManager and model-control values to honest lifecycle controls. */
internal fun modelUiState(
    verifiedReady: Boolean,
    workState: String?,
    progressState: String? = null,
    bytes: Long = 0L,
    total: Long = 0L,
    reason: String? = null,
    controlState: String? = null,
    staleInstalled: Boolean = false,
    /** The finished work left no installed model: a removal (`ModelDeliveryWorker.KEY_REMOVED`), not a download. */
    removed: Boolean = false,
    /** The queued work requires Wi-Fi and the phone is not on Wi-Fi now (#108). */
    waitingForWifi: Boolean = false,
    /** The unfinished work is a removal. It waits for a take in progress and offers no action, so nothing can cancel it half way. */
    removing: Boolean = false,
): ModelUiState {
    if (removing) return ModelUiState("Removing", ModelHealth.NOT_READY)
    val normalizedWork = workState?.uppercase()
    val normalizedProgress = progressState?.uppercase()
    val safeBytes = bytes.coerceAtLeast(0L)
    val safeTotal = total.coerceAtLeast(0L)
    val normalizedControl = controlState?.uppercase()
    val paused = normalizedControl == ModelDeliveryControlState.PAUSED.name
    val cancelled = normalizedControl == ModelDeliveryControlState.CANCELLED.name
    return when (normalizedWork) {
        "ENQUEUED", "RUNNING" -> if (paused) {
            ModelUiState("Paused", ModelHealth.NOT_READY, safeBytes, safeTotal, reason?.takeIf(String::isNotBlank), ModelUiAction.RESUME)
        } else if (normalizedWork == "ENQUEUED" && waitingForWifi) {
            ModelUiState("Waiting for Wi-Fi", ModelHealth.NOT_READY, safeBytes, safeTotal, reason?.takeIf(String::isNotBlank), ModelUiAction.PAUSE, offersMobileData = true)
        } else ModelUiState(
            label = if (normalizedProgress == DownloadState.VERIFYING.name) "Verifying" else if (normalizedWork == "ENQUEUED") "Queued" else "Downloading",
            health = ModelHealth.NOT_READY,
            bytes = safeBytes,
            total = safeTotal,
            reason = reason?.takeIf(String::isNotBlank),
            action = ModelUiAction.PAUSE,
            transferRunning = normalizedWork == "RUNNING",
        )
        "FAILED", "CANCELLED" -> if (paused) {
            ModelUiState("Paused", ModelHealth.NOT_READY, safeBytes, safeTotal, reason?.takeIf(String::isNotBlank), ModelUiAction.RESUME)
        } else if (verifiedReady) {
            ModelUiState("Ready", ModelHealth.READY, safeBytes, safeTotal, action = ModelUiAction.REMOVE)
        } else if (cancelled) {
            ModelUiState("Cancelled", ModelHealth.NOT_READY, safeBytes, safeTotal, reason?.takeIf(String::isNotBlank), ModelUiAction.RETRY)
        } else if (staleInstalled) {
            ModelUiState("Update failed", ModelHealth.BROKEN, safeBytes, safeTotal, reason?.takeIf(String::isNotBlank), ModelUiAction.UPDATE)
        } else if (normalizedProgress == DownloadState.REPAIR_NEEDED.name) {
            ModelUiState("Repair needed", ModelHealth.BROKEN, safeBytes, safeTotal, reason?.takeIf(String::isNotBlank), ModelUiAction.REPAIR)
        } else {
            ModelUiState(
                label = if (normalizedWork == "CANCELLED") "Cancelled" else "Failed",
                health = if (normalizedWork == "CANCELLED") ModelHealth.NOT_READY else ModelHealth.BROKEN,
                bytes = safeBytes,
                total = safeTotal,
                reason = reason?.takeIf(String::isNotBlank),
                action = ModelUiAction.RETRY,
            )
        }
        "SUCCEEDED" -> if (paused && !verifiedReady) {
            ModelUiState("Paused", ModelHealth.NOT_READY, safeBytes, safeTotal, reason, ModelUiAction.RESUME)
        } else if (verifiedReady) {
            ModelUiState("Ready", ModelHealth.READY, safeBytes, safeTotal, action = ModelUiAction.REMOVE)
        } else if (removed) {
            // A finished REMOVAL succeeds on the download chain too. Read as a download that is still verifying, it
            // left the card on "Checking" with no action and no way to bring the model back (S26, build 246,
            // 2026-10-01).
            ModelUiState("Missing", ModelHealth.NOT_READY, safeBytes, safeTotal, action = ModelUiAction.DOWNLOAD)
        } else if (staleInstalled) {
            ModelUiState("Update available", ModelHealth.NOT_READY, safeBytes, safeTotal, action = ModelUiAction.UPDATE)
        } else {
            ModelUiState("Checking", ModelHealth.NOT_READY, safeBytes, safeTotal, reason, ModelUiAction.NONE)
        }
        else -> if (paused) {
            ModelUiState("Paused", ModelHealth.NOT_READY, safeBytes, safeTotal, reason?.takeIf(String::isNotBlank), ModelUiAction.RESUME)
        } else if (cancelled) {
            ModelUiState("Cancelled", ModelHealth.NOT_READY, safeBytes, safeTotal, reason?.takeIf(String::isNotBlank), ModelUiAction.RETRY)
        } else if (verifiedReady) {
            ModelUiState("Ready", ModelHealth.READY, safeBytes, safeTotal, action = ModelUiAction.REMOVE)
        } else if (normalizedProgress == DownloadState.REPAIR_NEEDED.name && staleInstalled) {
            // An update's download failed its check while the previous revision is still installed (#108): Repair
            // would delete the model still dictating, so offer the update again instead.
            ModelUiState("Update failed", ModelHealth.BROKEN, safeBytes, safeTotal, reason, ModelUiAction.UPDATE)
        } else if (normalizedProgress == DownloadState.REPAIR_NEEDED.name) {
            ModelUiState("Repair needed", ModelHealth.BROKEN, safeBytes, safeTotal, reason, ModelUiAction.REPAIR)
        } else if (staleInstalled) {
            ModelUiState("Update available", ModelHealth.NOT_READY, safeBytes, safeTotal, reason, ModelUiAction.UPDATE)
        } else {
            ModelUiState("Missing", ModelHealth.NOT_READY, safeBytes, safeTotal, reason, ModelUiAction.DOWNLOAD)
        }
    }
}
