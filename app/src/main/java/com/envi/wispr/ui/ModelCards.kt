package com.envi.wispr.ui

import androidx.work.WorkInfo
import com.envi.wispr.models.ModelDeliveryControlStore
import com.envi.wispr.models.ModelDeliveryWorker
import com.envi.wispr.models.ModelUiState
import com.envi.wispr.models.modelUiState

internal fun workUiState(info: WorkInfo?, ready: Boolean, model: com.envi.wispr.models.ModelDescriptor, context: android.content.Context): ModelUiState {
    val root = com.envi.wispr.models.ModelStorage.root(context)
    val store = com.envi.wispr.models.ModelDeliveryStore(root)
    val controls = ModelDeliveryControlStore(root).read(model)
    val progress = info?.progress
    val output = info?.outputData
    val progressState = progress?.getString(ModelDeliveryWorker.KEY_STATE)?.takeIf { it.isNotBlank() }
        ?: output?.getString(ModelDeliveryWorker.KEY_STATE)?.takeIf { it.isNotBlank() }
    val progressHasBytes = progress?.keyValueMap?.containsKey(ModelDeliveryWorker.KEY_BYTES) == true
    val outputHasBytes = output?.keyValueMap?.containsKey(ModelDeliveryWorker.KEY_BYTES) == true
    val manifestTotal = model.files.sumOf { it.expectedBytes }
    val fallbackStaged = !progressHasBytes && !outputHasBytes &&
        (controls == com.envi.wispr.models.ModelDeliveryControlState.PAUSED ||
            controls == com.envi.wispr.models.ModelDeliveryControlState.CANCELLED ||
            info?.state == WorkInfo.State.CANCELLED)
    val bytes = when {
        progressHasBytes -> progress!!.getLong(ModelDeliveryWorker.KEY_BYTES, 0L)
        outputHasBytes -> output!!.getLong(ModelDeliveryWorker.KEY_BYTES, 0L)
        fallbackStaged -> store.stagedBytes(model)
        else -> 0L
    }
    val total = when {
        progress?.keyValueMap?.containsKey(ModelDeliveryWorker.KEY_TOTAL) == true -> progress.getLong(ModelDeliveryWorker.KEY_TOTAL, 0L)
        output?.keyValueMap?.containsKey(ModelDeliveryWorker.KEY_TOTAL) == true -> output.getLong(ModelDeliveryWorker.KEY_TOTAL, 0L)
        fallbackStaged -> manifestTotal
        else -> 0L
    }
    val reason = output?.getString(ModelDeliveryWorker.KEY_REASON).orEmpty()
        .ifBlank { progress?.getString(ModelDeliveryWorker.KEY_REASON).orEmpty() }
        .ifBlank { null }
    val stale = ModelDeliveryWorker.hasStaleInstallation(context, model)
    // A finished removal says so in its output; one finished before that flag existed is known by the model
    // directory being gone, which a successful download never leaves (it succeeds only once verified in place).
    val removed = output?.getBoolean(ModelDeliveryWorker.KEY_REMOVED, false) == true ||
        !store.finalDirectory(model).exists()
    val waitingForWifi = info?.state == WorkInfo.State.ENQUEUED &&
        com.envi.wispr.models.ModelDownloadPolicy.requiresWifi(info.constraints) && !com.envi.wispr.models.ModelDownloadPolicy.onWifi(context)
    return modelUiState(ready, info?.state?.name, progressState, bytes, total, reason, controls.name, stale, removed, waitingForWifi, removing = info != null && ModelDeliveryWorker.isRemoving(info))
}

internal fun preferredModelWork(download: List<WorkInfo>, adoption: List<WorkInfo>): WorkInfo? {
    val active = (download + adoption).firstOrNull { !it.state.isFinished }
    return active ?: download.firstOrNull() ?: adoption.firstOrNull { !it.outputData.getBoolean(ModelDeliveryWorker.KEY_NO_LEGACY, false) }
}

/**
 * A download size in the units the rest of the phone uses.
 *
 * DECIMAL, not binary, and the unit is the whole point of the function. Android's own
 * `Formatter.formatFileSize` and the Play Store listing both divide by 1000, so a model shown as
 * `484.2 MB` here is the same number the user reads on the store page and in Settings. Dividing by 1024
 * and still writing MB reported S1-mini as `461.8 MB`, which is its size in MiB and understates the space
 * it takes by 22 MB against every other number on the phone.
 *
 * The platform function is not used because it needs a `Context` and cannot be reached from a JVM unit
 * test; `PolishLadderTest` pins this one's convention instead. It formats in the DEFAULT locale, so a
 * German phone reads `484,2 MB`, which is correct and is why no test asserts an English literal.
 */
internal fun formatModelBytes(bytes: Long): String = when {
    bytes >= 1_000_000_000L -> "%.1f GB".format(bytes / 1_000_000_000.0)
    bytes >= 1_000_000L -> "%.1f MB".format(bytes / 1_000_000.0)
    else -> "${bytes / 1_000L} KB"
}

