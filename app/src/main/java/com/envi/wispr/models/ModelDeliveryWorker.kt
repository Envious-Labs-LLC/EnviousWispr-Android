package com.envi.wispr.models

import com.envi.wispr.polish.MNN_VERSION
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.StatFs
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.debug.DebugLogger
import com.envi.wispr.polish.LocalPolishModel
import com.envi.wispr.providers.ProviderConfigurationRepository
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import com.envi.wispr.settings.AppPreferences
import com.envi.wispr.telemetry.AnalyticsEvent
import com.envi.wispr.telemetry.Telemetry
import java.io.IOException
import java.io.FilterInputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val DICTIONARY_LOCK_WAIT_MS = 2_000L

class ModelDeliveryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val model = ModelManifest.all.firstOrNull { it.id == inputData.getString(KEY_MODEL_ID) }
            ?: return@withContext failure("unknown model")
        val store = ModelStorage.deliveryStore(applicationContext)
        val root = ModelStorage.root(applicationContext)
        val controls = ModelDeliveryControlStore(root)
        if (!ModelStorage.ensureDirectory(root)) {
            return@withContext failure("model storage is unavailable")
        }
        if (inputData.getBoolean(KEY_REMOVE, false)) {
            // With dictation paused and the engines stopped (#108); a take in progress finishes first.
            // #531: the engine cache goes with the model, inside the same exclusive section (engines stopped).
            val removed = whenIdle {
                // Play route G2: store monitor, then the swap gate, then the dictionary file lock. A cancelled transfer still
                // holding the monitor delays only this Remove, never a new take.
                store.withModelLock(model) { guardedSwap(model) {
                    store.remove(model) && EngineCache.removeAll(applicationContext, model) &&
                        (model != ModelManifest.dictionaryCheckMicro && model != ModelManifest.eg1Micro || com.envi.wispr.dictionary.DictionaryMicroJudge.removeCache(applicationContext))
                } }
            } ?: return@withContext Result.retry()
            val removedPolish = localPolishModel(model)
            if (removedPolish != null && ModelStorage.usable(applicationContext, model) == null) {
                val fallback = LocalPolishModel.entries.firstOrNull {
                    it != removedPolish && ModelStorage.usable(applicationContext, it.descriptor()) != null
                }
                if (fallback != null) {
                    try {
                        ProviderConfigurationRepository(applicationContext).fallbackAfterLocalPolishRemoval(removedPolish, fallback)
                    } catch (_: IllegalStateException) {
                        return@withContext Result.retry()
                    }
                }
            }
            // The choice moves only once the files are gone, so downloading this engine again later never switches by surprise (#644).
            val engine = SpeechEngine.ofModel(model.id)
            if (removed && engine != null) {
                SpeechEngine.entries.firstOrNull { it != engine && ModelStorage.usable(applicationContext, it.descriptor) != null }
                    ?.let { AppPreferences(applicationContext).moveSpeechEngine(from = engine, to = it) }
            }
            controls.clear(model)
            // #458: removing the speech model also frees the retired one, so the upgrade check stops fetching Ultra.
            SpeechModelUpgrade.afterRemove(root, model)
            ModelDeliveryNotification.clear(applicationContext, model)
            // Says so in its result: the control is cleared above, so the card tells a finished removal from a
            // finished download by reading this.
            return@withContext if (removed) Result.success(Data.Builder().putBoolean(KEY_REMOVED, true).build()) else failure("model removal failed")
        }
        // #574 play-route F1/E1: self-learning files download only while learning is available and switched on. Checked
        // at entry and again just before the transfer; off ends the work as finished, with no retry and no swap. A swap
        // already underway may still land the files, which never turns learning on by itself.
        if (model in ModelManifest.DICTIONARY && !dictionaryDownloadAllowed()) return@withContext Result.success()
        // #449 chunk 2: a blocked phone downloads, adopts and repairs nothing; removal above still runs.
        if (com.envi.wispr.device.DeviceTier.current == com.envi.wispr.device.DeviceTier.BLOCKED) {
            return@withContext failure(UNSUPPORTED_PHONE)
        }
        if (inputData.getBoolean(KEY_REPAIR, false)) {
            val cleaned = whenIdle {
                store.repair(model, id, control = object : DownloadControl {
                    override fun isStopped() = this@ModelDeliveryWorker.isStopped
                    override fun isPaused() = controls.read(model) == ModelDeliveryControlState.PAUSED
                    override fun isCancelled() = controls.read(model) == ModelDeliveryControlState.CANCELLED
                }, exclusive = { mutation -> guardedSwap(model, mutation) })
            } ?: return@withContext Result.retry()
            if (!cleaned) {
                if (isStopped || controls.read(model) != ModelDeliveryControlState.ACTIVE) return@withContext Result.success()
                return@withContext failure("model repair cleanup failed", DownloadState.REPAIR_NEEDED)
            }
        }
        setProgressAsync(Data.Builder().putString(KEY_STATE, DownloadState.VERIFYING.name).build())
        if (store.isVerified(model)) {
            store.reclaimQuarantines(model)
            if (!completePolishDownload(model, controls)) return@withContext Result.retry()
            controls.clear(model)
            ModelDeliveryNotification.clear(applicationContext, model)
            return@withContext Result.success()
        }
        when (controls.read(model)) {
            ModelDeliveryControlState.PAUSED -> {
                val total = model.files.sumOf { it.expectedBytes }
                val staged = store.stagedBytes(model).coerceAtMost(total)
                val status = DownloadStatus(DownloadState.PAUSED, staged, total)
                setProgressAsync(Data.Builder().putString(KEY_STATE, status.state.name).putLong(KEY_BYTES, status.bytes).putLong(KEY_TOTAL, status.total).build())
                ModelDeliveryNotification.notify(applicationContext, model, status.bytes, status.total, status.state, workId = id)
                return@withContext Result.success(Data.Builder().putString(KEY_STATE, status.state.name).putLong(KEY_BYTES, status.bytes).putLong(KEY_TOTAL, status.total).build())
            }
            ModelDeliveryControlState.CANCELLED -> {
                return@withContext failure("cancelled", DownloadState.CANCELLED)
            }
            ModelDeliveryControlState.ACTIVE -> Unit
        }
        // Migration reads only an app-owned external-files directory. Broad shared-storage
        // access is intentionally not requested by the normal manifest.
        val legacy = java.io.File(applicationContext.getExternalFilesDir(null), "models/${model.id}")
        if (inputData.getBoolean(KEY_ADOPT_ONLY, false)) {
            if (!legacy.isDirectory) return@withContext Result.success(Data.Builder().putBoolean(KEY_NO_LEGACY, true).build())
            enterForeground(model, 0, model.files.sumOf { it.expectedBytes }, adoptionWorkName(model))
            if (!settleInterruptedAdmission(model, store)) {
                ModelDeliveryNotification.clearForeground(applicationContext, model)
                return@withContext Result.retry()
            }
            val adopted = runAdoptionWithStorageMutex(
                model = model,
                store = store,
                legacy = legacy,
                remainingEngineCacheBytes = EngineCache.remainingBytes(applicationContext, model, MNN_VERSION),
                availableBytes = { StatFs(root.path).availableBytes },
                admission = { mutation -> gatedAdmission(model, controls, mutation) },
                waitUntilIdle = { attempt -> whenIdle(attempt = attempt) },
            ) ?: run {
                ModelDeliveryNotification.clearForeground(applicationContext, model)
                return@withContext Result.retry()
            }
            ModelDeliveryNotification.clearForeground(applicationContext, model)
            if (adopted.state == DownloadState.READY) return@withContext Result.success()
            return@withContext failure(adopted.message ?: adopted.state.name)
        }
        val totalBytes = model.files.sumOf { it.expectedBytes }
        enterForeground(model, 0, totalBytes)
        if (!settleInterruptedAdmission(model, store)) {
            ModelDeliveryNotification.clearForeground(applicationContext, model)
            return@withContext Result.retry()
        }
        val firstRun = !store.finalDirectory(model).exists()
        val startedAtMs = System.currentTimeMillis()
        var lastProgress = 0L
        var lastProgressTime = 0L
        var lastHost: String? = null
        val control = object : DownloadControl {
            override fun isStopped() = this@ModelDeliveryWorker.isStopped
            override fun isPaused() = controls.read(model) == ModelDeliveryControlState.PAUSED
            override fun isCancelled() = controls.read(model) == ModelDeliveryControlState.CANCELLED
        }
        // A finished download is applied with dictation paused and the engines stopped (#108). While a take runs it
        // ends STAGED, the complete revision waits in staging, and the next idle moment applies it without a refetch
        // or re-hashing unchanged staged files.
        val transferOutcome = try {
            runDeliveryPreflightAndTransfer(
                model = model,
                store = store,
                control = control,
                remainingEngineCacheBytes = EngineCache.remainingBytes(applicationContext, model, MNN_VERSION),
                availableBytes = { StatFs(ModelStorage.root(applicationContext).path).availableBytes },
                beforeTransfer = {
                    val transferNetwork = if (inputData.getBoolean(KEY_WIFI_ONLY, false)) {
                        ModelDownloadPolicy.wifiNetwork(applicationContext, network) ?: run {
                            ModelDeliveryNotification.clearForeground(applicationContext, model)
                            return@runDeliveryPreflightAndTransfer BeforeTransfer.RetryLater
                        }
                    } else network
                    if (model in ModelManifest.DICTIONARY && !dictionaryDownloadAllowed()) {
                        return@runDeliveryPreflightAndTransfer BeforeTransfer.CompleteSilently
                    }
                    BeforeTransfer.Proceed(HttpsRangeTransport(transferNetwork))
                },
                onProgress = { status ->
                    val now = System.currentTimeMillis()
                    val progressBytes = status.bytes.coerceAtMost(totalBytes)
                    if (status.state != DownloadState.DOWNLOADING || progressBytes - lastProgress >= 1024L * 1024L || now - lastProgressTime >= 500L) {
                        lastProgress = progressBytes
                        lastProgressTime = now
                        setProgressAsync(
                            Data.Builder()
                                .putString(KEY_STATE, status.state.name)
                                .putLong(KEY_BYTES, progressBytes)
                                .putLong(KEY_TOTAL, totalBytes)
                                .putString(KEY_REASON, status.message.orEmpty())
                                .build(),
                        )
                        if (ModelDeliveryNotification.isOngoing(status.state)) {
                            ModelDeliveryNotification.notify(applicationContext, model, progressBytes, totalBytes, status.state, status.message, workId = id)
                        }
                    }
                },
                onSource = { file, host ->
                    // Which roof served the bytes (#168). The log, never the screen: a user does not choose hosts.
                    DebugLogger.log(TAG, "Model source: ${model.id}/$file from ${ModelSourceHost.of(host).wire}")
                    lastHost = host
                },
                onStaged = {
                    setProgressAsync(Data.Builder().putString(KEY_STATE, DownloadState.STAGED.name).putLong(KEY_BYTES, totalBytes).putLong(KEY_TOTAL, totalBytes).build())
                    ModelDeliveryNotification.notify(applicationContext, model, totalBytes, totalBytes, DownloadState.STAGED, workId = id)
                },
                admission = { mutation -> gatedAdmission(model, controls, mutation) },
                waitUntilIdle = { attempt -> whenIdle(waitBeforeFirstAttempt = true, attempt = attempt) },
            )
        } catch (_: LearningOffAtAdmission) {
            ModelDeliveryNotification.clear(applicationContext, model)
            return@withContext Result.success()
        }
        val result = when (transferOutcome) {
            is DeliveryTransferOutcome.InsufficientStorage -> {
                reportDelivery(model, DownloadState.FAILED, DeliveryFailureReason.DISK_FULL, ModelSourceHost.UNKNOWN, transferOutcome.partialBytes, startedAtMs, firstRun)
                val status = DownloadStatus(
                    DownloadState.FAILED,
                    transferOutcome.partialBytes,
                    totalBytes,
                    message = "not enough storage for ${model.displayName}",
                    reason = DeliveryFailureReason.DISK_FULL,
                )
                postTerminalNotification(model, status, transferOutcome.partialBytes, totalBytes, controls.read(model))
                return@withContext failure("not enough storage for ${model.displayName}", DownloadState.FAILED, transferOutcome.partialBytes, totalBytes)
            }
            DeliveryTransferOutcome.CompleteSilently -> {
                ModelDeliveryNotification.clear(applicationContext, model)
                return@withContext Result.success()
            }
            DeliveryTransferOutcome.RetryLater -> {
                // Learning switched off before admission: clear both ids and finish without retrying (review r3 #3).
                if (dictionaryOffAtAdmission) {
                    ModelDeliveryNotification.clear(applicationContext, model)
                    return@withContext Result.success()
                }
                // Clear only foreground id so a concurrent Pause or Cancel card on statusId survives (F-06).
                ModelDeliveryNotification.clearForeground(applicationContext, model)
                return@withContext Result.retry()
            }
            is DeliveryTransferOutcome.Finished -> transferOutcome.status
        }
        val reportedBytes = result.bytes.coerceIn(0L, totalBytes)
        reportDelivery(model, result.state, result.reason, ModelSourceHost.of(lastHost), reportedBytes, startedAtMs, firstRun)
        when (result.state) {
            DownloadState.READY -> {
                if (!completePolishDownload(model, controls)) {
                    ModelDeliveryNotification.clearForeground(applicationContext, model)
                    return@withContext Result.retry()
                }
                controls.clear(model)
                postTerminalNotification(model, result, totalBytes, totalBytes, ModelDeliveryControlState.ACTIVE)
                Result.success(
                    Data.Builder()
                        .putString(KEY_STATE, result.state.name)
                        .putLong(KEY_BYTES, totalBytes)
                        .putLong(KEY_TOTAL, totalBytes)
                        .build(),
                )
            }
            DownloadState.PAUSED -> {
                postTerminalNotification(model, result, reportedBytes, totalBytes, controls.read(model))
                Result.success(
                    Data.Builder()
                        .putString(KEY_STATE, result.state.name)
                        .putLong(KEY_BYTES, reportedBytes)
                        .putLong(KEY_TOTAL, totalBytes)
                        .build(),
                )
            }
            DownloadState.CANCELLED -> {
                postTerminalNotification(model, result, reportedBytes, totalBytes, controls.read(model))
                failure("cancelled", result.state, reportedBytes, totalBytes)
            }
            DownloadState.REPAIR_NEEDED -> {
                postTerminalNotification(model, result, reportedBytes, totalBytes, controls.read(model))
                failure(result.message ?: "model integrity check failed", result.state, reportedBytes, totalBytes)
            }
            DownloadState.FAILED -> {
                postTerminalNotification(model, result, reportedBytes, totalBytes, controls.read(model))
                val reasonText = if (result.reason == DeliveryFailureReason.DISK_FULL) {
                    "not enough storage for ${model.displayName}"
                } else {
                    result.message ?: "model download failed"
                }
                failure(reasonText, result.state, reportedBytes, totalBytes)
            }
            DownloadState.DOWNLOADING, DownloadState.VERIFYING, DownloadState.STAGED -> {
                ModelDeliveryNotification.clearForeground(applicationContext, model)
                failure(result.state.name, result.state, reportedBytes, totalBytes)
            }
        }
    }

    private fun postTerminalNotification(
        model: ModelDescriptor,
        status: DownloadStatus,
        reportedBytes: Long,
        totalBytes: Long,
        controlState: ModelDeliveryControlState,
    ) {
        val planned = terminalNotificationFor(model, status, reportedBytes, totalBytes, controlState)
        if (planned != null) {
            ModelDeliveryNotification.notify(applicationContext, model, planned.bytes, planned.total, planned.state, planned.reason, workId = id)
        } else {
            ModelDeliveryNotification.clearForeground(applicationContext, model)
        }
    }

    private suspend fun dictionaryDownloadAllowed(): Boolean =
        com.envi.wispr.BuildConfig.DICTIONARY_LEARNING_AVAILABLE &&
            runCatching { com.envi.wispr.settings.AppPreferences(applicationContext).dictionaryConsent.first() }.getOrDefault(false)

    /** The final-folder renames, with dictation paused; never for work WorkManager stopped or the user paused or cancelled. */
    /** Set when an admission found learning switched off; the run then ends as finished, never as contention (r3 #3). */
    @Volatile private var dictionaryOffAtAdmission = false

    /** Thrown out of an admission that found learning off: not contention, so it leaves every retry loop at once (r4 #2). */
    private class LearningOffAtAdmission : RuntimeException()

    private fun dictionaryAdmissionAllowed(model: ModelDescriptor): Boolean {
        if (model in ModelManifest.DICTIONARY && !kotlinx.coroutines.runBlocking { dictionaryDownloadAllowed() }) {
            dictionaryOffAtAdmission = true
            throw LearningOffAtAdmission()
        }
        return true
    }

    private fun gatedAdmission(model: ModelDescriptor, controls: ModelDeliveryControlStore, mutation: () -> Boolean): Boolean? =
        // Checked before the swap (no engine stop for Off) and again inside it, after the locks.
        if (!dictionaryAdmissionAllowed(model)) null else guardedSwap(model) {
            // Off since the transfer began, read after the gate and the file lock are held (refuter C2): no rename; the
            // staged files wait and the next run ends as finished (F1).
            if (!dictionaryAdmissionAllowed(model)) null
            else if (isStopped || controls.read(model) != ModelDeliveryControlState.ACTIVE) false else mutation()
        }

    /**
     * For files the `:dictionary` engine reads, an admission a process death interrupted is settled here, under the swap
     * gate and the dictionary file lock, before the store's own early settle could move them unguarded (review r1 #2).
     * False when the gate or the lock is busy; the caller retries.
     */
    private suspend fun settleInterruptedAdmission(model: ModelDescriptor, store: ModelDeliveryStore): Boolean {
        if (!com.envi.wispr.dictionary.DictionaryModelLock.covers(model)) return true
        // Store monitor, then the swap gate, then the file lock (G2). Interrupted state is read under the monitor, and the
        // caller proceeds only when nothing interrupted is left, so the store's own early settle has nothing to move.
        return whenIdle {
            store.withModelLock(model) {
                // Only interrupted renames must be settled here; staged bytes, verified or not, are normal delivery's
                // to finish, repair or discard (review r3 #1).
                if (!store.interruptedRename(model)) true
                // Self-learning files: restore only; any promotion goes through the guarded admission (r5 #2).
                else guardedSwap(model) {
                    if (model in ModelManifest.DICTIONARY) store.restoreOnly(model) else store.reconcile(model)
                    !store.interruptedRename(model)
                }?.takeIf { it }
            }
        } == true
    }

    /**
     * `ModelSwap.exclusive` plus, for files the `:dictionary` engine reads, `DictionaryModelLock` exclusive (#574 Play route
     * G2: swap gate, which revokes `:dictionary`, then the file lock, then the mutation). Null, with nothing changed, when
     * either is held elsewhere; the caller's existing idle wait retries.
     */
    private fun <T> guardedSwap(model: ModelDescriptor, mutation: () -> T): T? =
        ModelSwap.exclusive(applicationContext) {
            if (!com.envi.wispr.dictionary.DictionaryModelLock.covers(model)) mutation()
            else com.envi.wispr.dictionary.DictionaryModelLock.of(applicationContext).withExclusive(DICTIONARY_LOCK_WAIT_MS, mutation)
        }

    /**
     * Tries [attempt] until it answers, waiting for the swap gate to be idle between tries (#108): a take in progress
     * finishes first, and idle swap contention backs off exponentially (`1s` to `10s`). Gives up after [IDLE_WAIT_MS]
     * or when WorkManager stops the work; WorkManager then retries.
     */
    private suspend fun <T : Any> whenIdle(
        waitBeforeFirstAttempt: Boolean = false,
        attempt: suspend () -> T?,
    ): T? = awaitIdleSwap(
        isStopped = { isStopped },
        isIdle = { ModelSwapGate.main.idle },
        nowMs = android.os.SystemClock::elapsedRealtime,
        sleep = { kotlinx.coroutines.delay(it) },
        timeoutMs = IDLE_WAIT_MS,
        waitBeforeFirstAttempt = waitBeforeFirstAttempt,
        attempt = attempt,
    )

    private suspend fun enterForeground(
        model: ModelDescriptor,
        bytes: Long,
        total: Long,
        workName: String = downloadWorkName(model),
    ) {
        ModelDeliveryNotification.clearStatus(applicationContext, model)
        try {
            setForeground(
                androidx.work.ForegroundInfo(
                    ModelDeliveryNotification.notificationId(model),
                    ModelDeliveryNotification.build(applicationContext, model, bytes, total, workName = workName, workId = id),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                ),
            )
        } catch (_: SecurityException) {
            // Android 13 can hide notifications when POST_NOTIFICATIONS is denied. Work
            // still proceeds, and the notification is available in the task manager when
            // the platform permits it.
            ModelDeliveryNotification.notify(applicationContext, model, bytes, total, workName = workName, workId = id)
        } catch (_: IllegalStateException) {
            ModelDeliveryNotification.notify(applicationContext, model, bytes, total, workName = workName, workId = id)
        }
    }

    /**
     * One `model_delivery.terminal` per attempt ending, never progress (issue #176, plan §3.1): the
     * model, the closed outcome and reason, which roof served, a byte bucket, the duration, and whether
     * this was the model's first delivery on this phone. Every ending is a breadcrumb; none is a defect.
     */
    private fun reportDelivery(
        model: ModelDescriptor,
        state: DownloadState,
        reason: DeliveryFailureReason?,
        host: ModelSourceHost,
        bytes: Long,
        startedAtMs: Long,
        firstRun: Boolean,
    ) {
        val durationSeconds = (System.currentTimeMillis() - startedAtMs) / 100 / 10.0
        Telemetry.breadcrumb(
            "model_delivery", "terminal",
            mapOf("model" to model.id, "outcome" to state.name.lowercase(), "reason" to reason?.wire, "source_host" to host.wire),
        )
        Telemetry.capture(
            AnalyticsEvent.ModelDeliveryTerminal(
                model = model.id,
                outcome = state.name.lowercase(),
                sourceHost = host.wire,
                reason = reason?.wire,
                bytesBucket = bytesBucket(bytes),
                durationSeconds = durationSeconds,
                firstRun = firstRun,
            ),
        )
    }

    private fun completePolishDownload(model: ModelDescriptor, controls: ModelDeliveryControlStore): Boolean {
        val local = localPolishModel(model) ?: return true
        if (inputData.getBoolean(KEY_ADOPT_ONLY, false) || isStopped ||
            controls.read(model) != ModelDeliveryControlState.ACTIVE
        ) return true
        return try {
            ProviderConfigurationRepository(applicationContext).completeLocalPolishDownload(local)
            true
        } catch (_: IllegalStateException) {
            // The files are already verified. Retrying returns through the verified-file fast path.
            false
        }
    }

    private fun failure(
        reason: String,
        state: DownloadState? = null,
        bytes: Long? = null,
        total: Long? = null,
    ): Result = Result.failure(
        Data.Builder()
            .putString(KEY_STATE, state?.name ?: DownloadState.FAILED.name)
            .putString(KEY_REASON, reason)
            .apply {
                if (bytes != null) putLong(KEY_BYTES, bytes)
                if (total != null) putLong(KEY_TOTAL, total)
            }
            .build(),
    )

    private class HttpsRangeTransport(private val network: android.net.Network?) : ModelTransport {
        override fun open(url: String, offset: Long): TransportResponse {
            var current = URI(url)
            repeat(4) {
                require(current.scheme == "https" && !current.host.isNullOrBlank()) { "model source must use HTTPS" }
                val url = URL(current.toString())
                val connection = ((network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 15_000
                    readTimeout = 60_000
                    if (offset > 0) setRequestProperty("Range", "bytes=$offset-")
                }
                val responseCode = try { connection.responseCode } catch (error: IOException) { connection.disconnect(); throw error }
                when (responseCode) {
                    in 200..299 -> {
                        if (offset == 0L && connection.responseCode == 206) { connection.disconnect(); throw ModelDeliveryException(DeliveryFailureReason.PARTIAL_RESPONSE, "unexpected partial response") }
                        val resumed = offset > 0 && connection.responseCode == 206
                        val input = try {
                            connection.inputStream
                        } catch (error: IOException) {
                            connection.disconnect()
                            throw error
                        }
                        return TransportResponse(object : FilterInputStream(input) {
                            override fun close() { try { super.close() } finally { connection.disconnect() } }
                        }, resumed)
                    }
                    in 300..399 -> {
                        val location = connection.getHeaderField("Location") ?: run { connection.disconnect(); throw ModelDeliveryException(DeliveryFailureReason.REDIRECT_REFUSED, "redirect missing location") }
                        val next = current.resolve(location)
                        connection.disconnect()
                        if (next.scheme != "https" || next.userInfo != null || next.fragment != null || next.port !in listOf(-1, 443) || !allowedHost(current.host, next.host)) throw ModelDeliveryException(DeliveryFailureReason.REDIRECT_REFUSED, "unsafe model redirect")
                        current = next
                    }
                    else -> { connection.disconnect(); throw ModelDeliveryException(DeliveryFailureReason.HTTP_STATUS, "model source returned HTTP $responseCode") }
                }
            }
            throw ModelDeliveryException(DeliveryFailureReason.REDIRECT_REFUSED, "too many model redirects")
        }

        private fun allowedHost(from: String?, to: String?): Boolean = when {
            from == MODEL_HOST_OWN -> to == MODEL_HOST_OWN
            from == MODEL_HOST_HUGGING_FACE -> to == MODEL_HOST_HUGGING_FACE || to?.endsWith(".cdn.hf.co") == true
            from?.endsWith(".cdn.hf.co") == true -> to?.endsWith(".cdn.hf.co") == true
            else -> false
        }
    }

    companion object {
        /** The failure reason on a phone `DeviceTier` blocks (#449). */
        internal const val UNSUPPORTED_PHONE = "unsupported phone"
        private const val TAG = "ModelDelivery"
        internal const val KEY_MODEL_ID = "model_id"
        internal const val KEY_REMOVE = "remove"
        /** Output of a finished removal, so the card offers Download rather than waiting on a download that never ran. */
        internal const val KEY_REMOVED = "removed"
        internal const val KEY_REPAIR = "repair"
        internal const val KEY_UPDATE = "update"
        internal const val KEY_WIFI_ONLY = "wifi_only"
        /** How long a model change waits in the worker for dictation to go idle before WorkManager retries it. */
        private const val IDLE_WAIT_MS = 10L * 60L * 1000L
        /** Free-space margin required beyond remaining model + engine cache bytes before writing model files. */
        internal const val STORAGE_HEADROOM_BYTES = 128L * 1024L * 1024L
        /** Serializes storage preflight and file-writing across concurrent workers; always released before idle waits (F-09). */
        internal val storageTransferMutex = Mutex()
        internal const val KIND_TAG_PREFIX = "model-kind:"
        internal const val KIND_DOWNLOAD = "download"
        internal const val KIND_SETUP = "setup"
        private const val KIND_GUIDED = "guided"
        internal const val KIND_UPDATE = "update"
        internal const val KIND_REPAIR = "repair"
        // Tagged so network reapply never rebuilds a queued Remove as a download (#574 Play route H1).
        internal const val KIND_REMOVE = "remove"
        internal val KINDS = setOf(KIND_DOWNLOAD, KIND_SETUP, KIND_GUIDED, KIND_UPDATE, KIND_REPAIR)
        internal const val KEY_ADOPT_ONLY = "adopt_only"
        internal const val KEY_STATE = "state"
        internal const val KEY_BYTES = "bytes"
        internal const val KEY_TOTAL = "total"
        internal const val KEY_REASON = "reason"
        internal const val KEY_NO_LEGACY = "no_legacy_model"

        /** Bytes moved this attempt, as a closed bucket token: enough to tell a stall from a near-miss. */
        internal fun bytesBucket(bytes: Long): String = when {
            bytes <= 0L -> BYTES_NONE
            bytes < 10L * 1024 * 1024 -> BYTES_LT_10MB
            bytes < 100L * 1024 * 1024 -> BYTES_LT_100MB
            bytes < 500L * 1024 * 1024 -> BYTES_LT_500MB
            bytes < 1024L * 1024 * 1024 -> BYTES_LT_1GB
            else -> BYTES_GE_1GB
        }
        internal const val BYTES_NONE = "0"
        internal const val BYTES_LT_10MB = "lt_10mb"
        internal const val BYTES_LT_100MB = "lt_100mb"
        internal const val BYTES_LT_500MB = "lt_500mb"
        internal const val BYTES_LT_1GB = "lt_1gb"
        internal const val BYTES_GE_1GB = "ge_1gb"
        internal val BYTES_BUCKETS: Set<String> = setOf(BYTES_NONE, BYTES_LT_10MB, BYTES_LT_100MB, BYTES_LT_500MB, BYTES_LT_1GB, BYTES_GE_1GB)
        internal const val DOWNLOAD_PREFIX = "model-download-"
        internal const val ADOPT_PREFIX = "model-adopt-"

        internal fun downloadWorkName(model: ModelDescriptor): String = "$DOWNLOAD_PREFIX${model.id}"
        internal fun adoptionWorkName(model: ModelDescriptor): String = "$ADOPT_PREFIX${model.id}"

        /**
         * Every download, setup, update and repair takes its network from `ModelDownloadPolicy` (#108), so no path
         * can choose its own. Each request carries its kind as a tag, so a changed setting can re-queue it as itself.
         */
        internal suspend fun enqueue(context: Context, model: ModelDescriptor, activateForPolish: Boolean = false) {
            enqueueDownload(context, model, KIND_DOWNLOAD, activateForPolish)
        }

        /** Explicit setup action. KEEP makes recreation/repeated Get Started idempotent. */
        internal suspend fun enqueueSetup(context: Context, model: ModelDescriptor, restart: Boolean = false) {
            if (restart) ModelDeliveryControlStore(ModelStorage.root(context)).clear(model)
            submit(context, model, KIND_SETUP, if (restart) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP)
        }

        /** Older SETUP work is shared with speech upgrades and dictionary prerequisites. */
        internal fun guided(info: androidx.work.WorkInfo) = KIND_TAG_PREFIX + KIND_GUIDED in info.tags

        internal suspend fun enqueueGuided(context: Context, model: ModelDescriptor) {
            val anyNetwork = ModelDownloadPolicy.anyNetwork(context, model)
            withContext(Dispatchers.IO) {
                synchronized(dictionarySubmissions) {
                    val manager = WorkManager.getInstance(context)
                    val name = downloadWorkName(model)
                    val work = manager.getWorkInfosForUniqueWork(name).get()
                    if (work.any { !it.state.isFinished }) return@synchronized
                    val controls = ModelDeliveryControlStore(ModelStorage.root(context))
                    if (controls.read(model) == ModelDeliveryControlState.PAUSED && work.isNotEmpty()) return@synchronized
                    controls.clear(model)
                    ModelDeliveryNotification.clearStatus(context, model)
                    manager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, request(model, KIND_GUIDED, anyNetwork)).result.get()
                }
            }
        }

        /** A different choice retires only guided work. Keep staged files for a later resume. */
        internal suspend fun retireGuided(context: Context, model: ModelDescriptor) = withContext(Dispatchers.IO) {
            synchronized(dictionarySubmissions) {
                val manager = WorkManager.getInstance(context)
                val work = manager.getWorkInfosForUniqueWork(downloadWorkName(model)).get()
                val current = work.firstOrNull { !it.state.isFinished } ?: work.lastOrNull()
                if (current == null || !guided(current)) return@synchronized
                if (!current.state.isFinished) manager.cancelWorkById(current.id).result.get()
                else if (isPausedTransfer(context, model, current.id)) {
                    ModelDeliveryControlStore(ModelStorage.root(context)).write(model, ModelDeliveryControlState.CANCELLED)
                }
                ModelDeliveryNotification.clearStatus(context, model)
            }
        }

        internal suspend fun enqueueUpdate(context: Context, model: ModelDescriptor, activateForPolish: Boolean = false) {
            enqueueDownload(context, model, KIND_UPDATE, activateForPolish)
        }

        /**
         * An update owed at app start (#108): KEEP, so a queued or running download is never restarted, and the
         * user's Pause or Cancel is never cleared (the caller queues only for an ACTIVE control).
         */
        internal suspend fun enqueueOwedUpdate(context: Context, model: ModelDescriptor) {
            submit(context, model, KIND_UPDATE, ExistingWorkPolicy.KEEP)
        }

        internal suspend fun enqueueRepair(context: Context, model: ModelDescriptor, activateForPolish: Boolean = false) {
            enqueueDownload(context, model, KIND_REPAIR, activateForPolish)
        }

        private val requests = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

        /** For callers with no coroutine (card buttons, the notification's Resume): the policy read suspends. */
        internal fun launch(
            onFailure: suspend () -> Unit = {},
            block: suspend () -> Unit,
        ): kotlinx.coroutines.Job = requests.launch {
            try { block() } catch (error: kotlinx.coroutines.CancellationException) { throw error } catch (error: Exception) {
                DebugLogger.warn(TAG, "Model request failed: ${error.javaClass.simpleName}")
                onFailure()
            }
        }

        private fun localPolishModel(model: ModelDescriptor): LocalPolishModel? =
            LocalPolishModel.entries.firstOrNull { it.descriptorId == model.id }

        private suspend fun enqueueDownload(context: Context, model: ModelDescriptor, kind: String, activateForPolish: Boolean) {
            if (activateForPolish) localPolishModel(model)?.let {
                ProviderConfigurationRepository(context).requestLocalPolishDownload(it)
            }
            ModelDeliveryControlStore(ModelStorage.root(context)).clear(model)
            submit(context, model, kind, ExistingWorkPolicy.REPLACE)
        }

        private suspend fun submit(context: Context, model: ModelDescriptor, kind: String, policy: ExistingWorkPolicy) {
            val anyNetwork = ModelDownloadPolicy.anyNetwork(context, model)
            withContext(Dispatchers.IO) {
                // #574 Play route G1: dictionary submissions share one mutex with Remove, and a download never replaces a
                // Remove that is queued or running, so a delayed request cannot undo the user's Remove.
                synchronized(dictionarySubmissions) {
                    val manager = WorkManager.getInstance(context)
                    if (model in ModelManifest.DICTIONARY && removePending(manager, model)) return@withContext
                    if (policy == ExistingWorkPolicy.REPLACE ||
                        manager.getWorkInfosForUniqueWork(downloadWorkName(model)).get().none { !it.state.isFinished }
                    ) {
                        ModelDeliveryNotification.clearStatus(context, model)
                    }
                    manager.enqueueUniqueWork(downloadWorkName(model), policy, request(model, kind, anyNetwork)).result.get()
                }
            }
        }

        /**
         * The Dictionary switch's download (#574): KEEP, so a recheck never restarts an active transfer (review r1 #10), and
         * never over a pending Remove. Returns the id of the transfer now queued or running, for Off to cancel by id (F1).
         */
        internal suspend fun enqueueDictionary(
            context: Context,
            model: ModelDescriptor,
            explicit: Boolean = false,
            requirePaused: java.util.UUID? = null,
        ): java.util.UUID? {
            require(model in ModelManifest.DICTIONARY)
            val anyNetwork = ModelDownloadPolicy.anyNetwork(context, model)
            return withContext(Dispatchers.IO) {
                synchronized(dictionarySubmissions) {
                    val manager = WorkManager.getInstance(context)
                    if (removePending(manager, model)) return@withContext null
                    if (requirePaused != null && !isPausedTransfer(context, model, requirePaused)) return@withContext null
                    val running = manager.getWorkInfosForUniqueWork(downloadWorkName(model)).get().firstOrNull { !it.state.isFinished }
                    // KEEP leaves a live transfer and its controls alone (refuter C3); only new work starts from a clear control.
                    if (running != null) return@withContext running.id
                    // A user's Pause holds until an explicit Resume or Retry, never an automatic re-verification (r5 #4).
                    // ...and so does a Cancel (review r6 #4).
                    if (!explicit && ModelDeliveryControlStore(ModelStorage.root(context)).read(model).let {
                            it == ModelDeliveryControlState.PAUSED || it == ModelDeliveryControlState.CANCELLED
                        }
                    ) return@withContext null
                    ModelDeliveryControlStore(ModelStorage.root(context)).clear(model)
                    ModelDeliveryNotification.clearStatus(context, model)
                    val next = request(model, KIND_DOWNLOAD, anyNetwork)
                    manager.enqueueUniqueWork(downloadWorkName(model), ExistingWorkPolicy.KEEP, next).result.get()
                    next.id
                }
            }
        }

        /** Off: cancels exactly the transfers it captured, never by the shared name, so a newer request survives (F1). */
        internal suspend fun cancelCaptured(context: Context, ids: Collection<java.util.UUID>) = withContext(Dispatchers.IO) {
            synchronized(dictionarySubmissions) {
                // Off: no paused or terminal self-learning card outlives learning.
                ModelManifest.DICTIONARY.forEach { ModelDeliveryNotification.clearStatus(context, it) }
                val manager = WorkManager.getInstance(context)
                ids.forEach { id -> runCatching { manager.cancelWorkById(id).result.get() } }
            }
        }

        /** True when [workId] is the dictionary model's latest transfer and it was paused (cancelled by Pause, not Remove). */
        internal fun isPausedTransfer(context: Context, model: ModelDescriptor, workId: java.util.UUID?): Boolean {
            if (workId == null) return false
            val manager = WorkManager.getInstance(context)
            val latest = manager.getWorkInfosForUniqueWork(downloadWorkName(model)).get().lastOrNull() ?: return false
            // Paused either by cancellation or by the worker ending itself after it saw Pause (it then succeeds as paused).
            val pausedEnd = latest.state == androidx.work.WorkInfo.State.CANCELLED ||
                (latest.state == androidx.work.WorkInfo.State.SUCCEEDED && latest.outputData.getString(KEY_STATE) == DownloadState.PAUSED.name)
            return latest.id == workId && pausedEnd &&
                (KIND_TAG_PREFIX + KIND_REMOVE) !in latest.tags &&
                ModelDeliveryControlStore(ModelStorage.root(context)).read(model) == ModelDeliveryControlState.PAUSED
        }

        /** Serializes dictionary download submissions against Remove (Play route G1). */
        private val dictionarySubmissions = Any()

        /** True when [workId] is the dictionary model's active transfer (not a Remove); a missing id never matches. */
        private fun ownsActiveTransfer(manager: WorkManager, model: ModelDescriptor, workId: java.util.UUID?): Boolean {
            if (workId == null) return false
            val active = activeTransferId(manager, model) ?: return false
            return active == workId
        }

        /** The id of [model]'s currently queued or running non-remove transfer, or null if none is active. */
        private fun activeTransferId(manager: WorkManager, model: ModelDescriptor): java.util.UUID? =
            manager.getWorkInfosForUniqueWork(downloadWorkName(model)).get()
                .firstOrNull { !it.state.isFinished && !isRemoving(it) }?.id

        /** An unfinished removal, which shares the download's work name but is never shown as one. */
        internal fun isRemoving(info: androidx.work.WorkInfo): Boolean = (KIND_TAG_PREFIX + KIND_REMOVE) in info.tags && !info.state.isFinished

        private fun removePending(manager: WorkManager, model: ModelDescriptor): Boolean =
            manager.getWorkInfosForUniqueWork(downloadWorkName(model)).get().any(::isRemoving)

        private fun request(model: ModelDescriptor, kind: String, anyNetwork: Boolean, id: java.util.UUID = java.util.UUID.randomUUID()) = OneTimeWorkRequestBuilder<ModelDeliveryWorker>()
            .setId(id)
            .setInputData(Data.Builder().putString(KEY_MODEL_ID, model.id)
                .putBoolean(KEY_UPDATE, kind == KIND_UPDATE).putBoolean(KEY_REPAIR, kind == KIND_REPAIR)
                .putBoolean(KEY_WIFI_ONLY, !anyNetwork).build())
            .setConstraints(ModelDownloadPolicy.constraints(anyNetwork))
            .addTag(KIND_TAG_PREFIX + kind)
            .build()

        /**
         * After the network rule changes (the setting, or a revision's "Download now"): a download still WAITING is
         * queued again as itself under the new rule. Its partial files stay on disk and the transfer resumes from them;
         * a running download already has its network, and a paused or cancelled one is left alone.
         */
        internal suspend fun reapplyNetwork(context: Context, onlyLegacyWifi: Boolean = false) = withContext(Dispatchers.IO) {
            val manager = WorkManager.getInstance(context)
            val controls = ModelDeliveryControlStore(ModelStorage.root(context))
            ModelManifest.all.forEach { model ->
                if (controls.read(model) != ModelDeliveryControlState.ACTIVE) return@forEach
                val waiting = manager.getWorkInfosForUniqueWork(downloadWorkName(model)).get()
                    .firstOrNull { it.state == androidx.work.WorkInfo.State.ENQUEUED } ?: return@forEach
                if (onlyLegacyWifi && !ModelDownloadPolicy.excludesVpn(waiting.constraints)) return@forEach
                // A queued Remove is never rebuilt as a download (Play route H1).
                if ((KIND_TAG_PREFIX + KIND_REMOVE) in waiting.tags) return@forEach
                // Untagged work was queued by a build before #108; it resumes as a download, never repeating a cleanup.
                val kind = waiting.tags.firstOrNull { it.startsWith(KIND_TAG_PREFIX) }?.removePrefix(KIND_TAG_PREFIX)?.takeIf { it in KINDS } ?: KIND_DOWNLOAD
                // The captured request, by its id: a Remove or a newer request queued meanwhile is never replaced.
                runCatching { manager.updateWork(request(model, kind, ModelDownloadPolicy.anyNetwork(context, model), waiting.id)).get() }
            }
        }

        internal fun enqueueBootstrap(context: Context, model: ModelDescriptor) {
            val request = OneTimeWorkRequestBuilder<ModelDeliveryWorker>().setInputData(
                Data.Builder().putString(KEY_MODEL_ID, model.id).putBoolean(KEY_ADOPT_ONLY, true).build()
            ).build()
            WorkManager.getInstance(context).enqueueUniqueWork(adoptionWorkName(model), ExistingWorkPolicy.KEEP, request)
        }

        internal suspend fun enqueueRemove(context: Context, model: ModelDescriptor) = withContext(Dispatchers.IO) {
            synchronized(dictionarySubmissions) {
                ModelDeliveryNotification.clearStatus(context, model)
                ModelDeliveryControlStore(ModelStorage.root(context)).write(model, ModelDeliveryControlState.CANCELLED)
                val manager = WorkManager.getInstance(context)
                // Explicit cancellation makes removal win over a queued or running transfer.
                manager.cancelUniqueWork(downloadWorkName(model)).result.get()
                manager.cancelUniqueWork(adoptionWorkName(model)).result.get()
                val request = OneTimeWorkRequestBuilder<ModelDeliveryWorker>()
                    .setInputData(Data.Builder().putString(KEY_MODEL_ID, model.id).putBoolean(KEY_REMOVE, true).build())
                    .addTag(KIND_TAG_PREFIX + KIND_REMOVE)
                    .build()
                manager.enqueueUniqueWork(downloadWorkName(model), ExistingWorkPolicy.REPLACE, request).result.get()
                localPolishModel(model)?.let { ProviderConfigurationRepository(context).cancelLocalPolishDownload(it) }
            }
        }

        internal suspend fun cancel(context: Context, model: ModelDescriptor, workId: java.util.UUID? = null) = withContext(Dispatchers.IO) {
            synchronized(dictionarySubmissions) {
                val manager = WorkManager.getInstance(context)
                // A stale notification never cancels a queued Remove or a newer transfer (Play route H3); the paused card's
                // Cancel acts on its own paused transfer (review r8 #3).
                if ((workId != null || model in ModelManifest.DICTIONARY) &&
                    !ownsActiveTransfer(manager, model, workId) && !isPausedTransfer(context, model, workId)
                ) return@withContext
                val activeId = if (model in ModelManifest.DICTIONARY) {
                    workId.takeIf { ownsActiveTransfer(manager, model, workId) }
                } else {
                    activeTransferId(manager, model)
                }
                val root = ModelStorage.root(context)
                ModelDeliveryControlStore(root).write(model, ModelDeliveryControlState.CANCELLED)
                manager.cancelUniqueWork(downloadWorkName(model)).result.get()
                manager.cancelUniqueWork(adoptionWorkName(model)).result.get()
                localPolishModel(model)?.let { ProviderConfigurationRepository(context).cancelLocalPolishDownload(it) }
                // Post Cancelled directly after WorkManager accepts cancellation of an active transfer (works even while
                // blocked in InputStream.read); clear statusId when Cancel was tapped on a Paused card (F-06).
                if (activeId != null) {
                    ModelDeliveryNotification.notify(context, model, 0L, 0L, DownloadState.CANCELLED, workId = activeId)
                } else {
                    ModelDeliveryNotification.clearStatus(context, model)
                }
            }
        }

        internal suspend fun pause(context: Context, model: ModelDescriptor, workId: java.util.UUID? = null, guidedOnly: Boolean = false) = withContext(Dispatchers.IO) {
            synchronized(dictionarySubmissions) {
                val manager = WorkManager.getInstance(context)
                if ((workId != null || model in ModelManifest.DICTIONARY) && !ownsActiveTransfer(manager, model, workId)) return@withContext
                if (guidedOnly && (workId == null || manager.getWorkInfoById(workId).get()?.let(::guided) != true)) return@withContext
                val activeWorkId = workId ?: activeTransferId(manager, model)
                val root = ModelStorage.root(context)
                ModelDeliveryControlStore(root).write(model, ModelDeliveryControlState.PAUSED)
                if (workId != null) manager.cancelWorkById(workId).result.get()
                else {
                    manager.cancelUniqueWork(downloadWorkName(model)).result.get()
                    manager.cancelUniqueWork(adoptionWorkName(model)).result.get()
                }
                // Post the paused card on statusId after WorkManager accepts cancellation so waiting or IO-blocked
                // transfers keep Resume + Cancel immediately and isPausedTransfer is already true (r7 #4, r9 #3, F-06).
                if (activeWorkId != null || model in ModelManifest.DICTIONARY) {
                    val total = model.files.sumOf { it.expectedBytes }
                    val staged = ModelDeliveryStore(root).stagedBytes(model).coerceAtMost(total)
                    ModelDeliveryNotification.notify(context, model, staged, total, DownloadState.PAUSED, workId = activeWorkId)
                }
            }
        }

        internal suspend fun resume(context: Context, model: ModelDescriptor, activateForPolish: Boolean = false, workId: java.util.UUID? = null, guidedOnly: Boolean = false) {
            // A notification Resume never restarts a self-learning transfer after Off, nor one that is not its own paused
            // transfer, nor a checker for a route the user has not confirmed (review r2 #6, r4 #3).
            if (model in ModelManifest.DICTIONARY) {
                com.envi.wispr.dictionary.DictionaryConsent.resumeTransfer(context, model, workId)
                return
            }
            if (workId == null) return enqueue(context, model, activateForPolish)
            // A notification or a shared transfer explicitly resumed in setup keeps its original kind.
            val anyNetwork = ModelDownloadPolicy.anyNetwork(context, model)
            withContext(Dispatchers.IO) {
                synchronized(dictionarySubmissions) {
                    val manager = WorkManager.getInstance(context)
                    val name = downloadWorkName(model)
                    val infos = manager.getWorkInfosForUniqueWork(name).get()
                    if (infos.any { !it.state.isFinished } || !isPausedTransfer(context, model, workId)) return@synchronized
                    if (guidedOnly && !guided(infos.last())) return@synchronized
                    val kind = infos.last().tags.firstOrNull { it.startsWith(KIND_TAG_PREFIX) }
                        ?.removePrefix(KIND_TAG_PREFIX)?.takeIf { it in KINDS } ?: KIND_DOWNLOAD
                    ModelDeliveryControlStore(ModelStorage.root(context)).clear(model)
                    ModelDeliveryNotification.clearStatus(context, model)
                    manager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, request(model, kind, anyNetwork)).result.get()
                }
            }
        }

        internal fun hasStaleInstallation(context: Context, model: ModelDescriptor): Boolean =
            ModelDeliveryStore(ModelStorage.root(context)).needsUpdate(model)
    }
}

internal sealed interface BeforeTransfer {
    data object RetryLater : BeforeTransfer
    data object CompleteSilently : BeforeTransfer
    data class Proceed(val transport: ModelTransport) : BeforeTransfer
}

internal sealed interface DeliveryTransferOutcome {
    data class InsufficientStorage(val partialBytes: Long) : DeliveryTransferOutcome
    data object CompleteSilently : DeliveryTransferOutcome
    data object RetryLater : DeliveryTransferOutcome
    data class Finished(val status: DownloadStatus) : DeliveryTransferOutcome
}

internal data class TerminalNotification(
    val state: DownloadState,
    val bytes: Long,
    val total: Long,
    val reason: String? = null,
)

/**
 * Exhaustive worker-exit notification plan across `(DownloadState x ModelDeliveryControlState)`.
 * Explicit `CANCELLED` cards are owned by [ModelDeliveryWorker.cancel] (never posted on worker exit), so
 * Remove and WorkManager constraint/Doze stops never leave a false Cancelled card.
 */
internal fun terminalNotificationFor(
    model: ModelDescriptor,
    result: DownloadStatus,
    reportedBytes: Long,
    totalBytes: Long,
    controlState: ModelDeliveryControlState,
): TerminalNotification? = when (result.state) {
    DownloadState.READY -> TerminalNotification(DownloadState.READY, totalBytes, totalBytes)
    DownloadState.DOWNLOADING, DownloadState.VERIFYING, DownloadState.STAGED -> null
    DownloadState.PAUSED, DownloadState.CANCELLED, DownloadState.REPAIR_NEEDED, DownloadState.FAILED -> when (controlState) {
        // Any worker exit while PAUSED keeps the paused card and Resume (review r6 #5).
        ModelDeliveryControlState.PAUSED -> TerminalNotification(DownloadState.PAUSED, reportedBytes, totalBytes)
        ModelDeliveryControlState.CANCELLED -> null
        ModelDeliveryControlState.ACTIVE -> when (result.state) {
            DownloadState.REPAIR_NEEDED ->
                TerminalNotification(DownloadState.REPAIR_NEEDED, reportedBytes, totalBytes, result.message)
            DownloadState.FAILED -> {
                val message = if (result.reason == DeliveryFailureReason.DISK_FULL) {
                    "Not enough storage for ${model.displayName}"
                } else {
                    result.message
                }
                TerminalNotification(DownloadState.FAILED, reportedBytes, totalBytes, message)
            }
            DownloadState.PAUSED, DownloadState.CANCELLED, DownloadState.READY,
            DownloadState.DOWNLOADING, DownloadState.VERIFYING, DownloadState.STAGED -> null
        }
    }
}

/**
 * Serializes legacy adoption's space check and copy under [transferMutex], reclaiming quarantines and any prior
 * `.adopt` scratch folder under the model lock BEFORE measuring free space, and releasing [transferMutex] before
 * waiting for idle admission.
 */
internal suspend fun runAdoptionWithStorageMutex(
    model: ModelDescriptor,
    store: ModelDeliveryStore,
    legacy: java.io.File,
    remainingEngineCacheBytes: Long,
    availableBytes: () -> Long,
    admission: (mutation: () -> Boolean) -> Boolean?,
    waitUntilIdle: suspend (attempt: suspend () -> DownloadStatus?) -> DownloadStatus?,
    transferMutex: Mutex = ModelDeliveryWorker.storageTransferMutex,
): DownloadStatus? = waitUntilIdle {
    transferMutex.withLock {
        store.reclaimQuarantines(model)
        store.reclaimAdoptionStaging(model)
        val required = model.files.sumOf { it.expectedBytes } + remainingEngineCacheBytes + ModelDeliveryWorker.STORAGE_HEADROOM_BYTES
        if (availableBytes() < required) {
            return@withLock DownloadStatus(
                DownloadState.FAILED,
                message = "not enough storage to adopt ${model.displayName}",
                reason = DeliveryFailureReason.DISK_FULL,
            )
        }
        store.adoptExisting(model, legacy, admission = admission)
            .takeUnless { it.state == DownloadState.STAGED }
    }
}

/**
 * Production preflight-to-admission sequence for a download or update attempt:
 * 1. If verified staging already exists, skip [transferMutex] (0 bytes written) and proceed directly to admission.
 * 2. Otherwise serialize quarantine reclamation, free-space check, and file writing under [transferMutex] so
 *    concurrent transfers cannot both pass preflight on tight storage, releasing [transferMutex] strictly BEFORE
 *    waiting in [waitUntilIdle] on `STAGED`.
 * 3. Retry lightweight [admitStaged] (`store.admitVerifiedStaging`) inside [waitUntilIdle] without re-hashing
 *    unchanged staged files.
 */
internal suspend fun runDeliveryPreflightAndTransfer(
    model: ModelDescriptor,
    store: ModelDeliveryStore,
    control: DownloadControl,
    remainingEngineCacheBytes: Long,
    availableBytes: () -> Long,
    beforeTransfer: suspend () -> BeforeTransfer,
    onProgress: (DownloadStatus) -> Unit = {},
    onSource: (file: String, host: String) -> Unit = { _, _ -> },
    onStaged: () -> Unit = {},
    admission: (mutation: () -> Boolean) -> Boolean?,
    waitUntilIdle: suspend (attempt: suspend () -> DownloadStatus?) -> DownloadStatus?,
    transferMutex: Mutex = ModelDeliveryWorker.storageTransferMutex,
    download: (ModelDescriptor, ModelTransport, DownloadControl, (DownloadStatus) -> Unit, (String, String) -> Unit, (() -> Boolean) -> Boolean?) -> DownloadStatus =
        { descriptor, transport, downloadControl, progress, source, admit ->
            store.download(descriptor, transport, downloadControl, onProgress = progress, onSource = source, admission = admit)
        },
    admitStaged: (ModelDescriptor, DownloadControl, (() -> Boolean) -> Boolean?) -> DownloadStatus =
        { descriptor, downloadControl, admit ->
            store.admitVerifiedStaging(descriptor, downloadControl, admission = admit)
        },
): DeliveryTransferOutcome {
    val total = model.files.sumOf { it.expectedBytes }
    store.reclaimQuarantines(model)
    val initial = if (store.hasVerifiedDownload(model)) {
        // Complete verified staging needs 0 extra disk bytes and does no file writes, so skip transferMutex.
        val transport = when (val gate = beforeTransfer()) {
            BeforeTransfer.RetryLater -> return DeliveryTransferOutcome.RetryLater
            BeforeTransfer.CompleteSilently -> return DeliveryTransferOutcome.CompleteSilently
            is BeforeTransfer.Proceed -> gate.transport
        }
        download(model, transport, control, onProgress, onSource, admission)
    } else {
        transferMutex.withLock {
            if (control.isCancelled()) {
                return@withLock DownloadStatus(
                    DownloadState.CANCELLED,
                    store.stagedBytes(model).coerceAtMost(total),
                    total,
                    reason = DeliveryFailureReason.CANCELLED,
                )
            }
            if (control.isPaused()) {
                return@withLock DownloadStatus(
                    DownloadState.PAUSED,
                    store.stagedBytes(model).coerceAtMost(total),
                    total,
                    reason = DeliveryFailureReason.PAUSED,
                )
            }
            if (control.isStopped()) {
                return DeliveryTransferOutcome.RetryLater
            }
            store.reclaimQuarantines(model)
            val partial = store.resumableBytes(model)
            // A complete download waiting to be applied needs no more space: only renames remain (#108).
            // #531: the engine cache is built on first load, so a download also needs room for what it still has to write
            // (a repair keeps a matching cache, which is credited; another revision's never is).
            val required = if (store.hasVerifiedDownload(model)) {
                0L
            } else {
                (total - partial).coerceAtLeast(0L) + remainingEngineCacheBytes + ModelDeliveryWorker.STORAGE_HEADROOM_BYTES
            }
            if (availableBytes() < required) {
                return DeliveryTransferOutcome.InsufficientStorage(partial)
            }
            val transport = when (val gate = beforeTransfer()) {
                BeforeTransfer.RetryLater -> return DeliveryTransferOutcome.RetryLater
                BeforeTransfer.CompleteSilently -> return DeliveryTransferOutcome.CompleteSilently
                is BeforeTransfer.Proceed -> gate.transport
            }
            download(model, transport, control, onProgress, onSource, admission)
        }
    }
    if (initial.state != DownloadState.STAGED) {
        return DeliveryTransferOutcome.Finished(initial)
    }
    if (control.isCancelled()) {
        return DeliveryTransferOutcome.Finished(DownloadStatus(DownloadState.CANCELLED, initial.bytes, initial.total, reason = DeliveryFailureReason.CANCELLED))
    }
    if (control.isPaused()) {
        return DeliveryTransferOutcome.Finished(DownloadStatus(DownloadState.PAUSED, initial.bytes, initial.total, reason = DeliveryFailureReason.PAUSED))
    }
    if (control.isStopped()) {
        return DeliveryTransferOutcome.RetryLater
    }
    onStaged()
    val admitted = waitUntilIdle {
        admitStaged(model, control, admission).takeUnless { it.state == DownloadState.STAGED }
    } ?: return DeliveryTransferOutcome.RetryLater
    return DeliveryTransferOutcome.Finished(admitted)
}

/**
 * Retries [attempt] until it answers or [timeoutMs] / [isStopped] fires. While a take is active (`!isIdle()`),
 * polls every [initialBackoffMs] and resets idle-contention backoff so admission runs promptly when the take ends.
 * When `isIdle()` is already true yet [attempt] returned `null`, backs off exponentially from [initialBackoffMs]
 * to [maxBackoffMs].
 */
internal suspend fun <T : Any> awaitIdleSwap(
    isStopped: () -> Boolean,
    isIdle: () -> Boolean,
    nowMs: () -> Long,
    sleep: suspend (Long) -> Unit,
    timeoutMs: Long,
    initialBackoffMs: Long = 1_000L,
    maxBackoffMs: Long = 10_000L,
    waitBeforeFirstAttempt: Boolean = false,
    attempt: suspend () -> T?,
): T? {
    val until = nowMs() + timeoutMs
    var idleBackoffMs = initialBackoffMs
    var first = true
    while (true) {
        if (isStopped()) return null
        if (!first || !waitBeforeFirstAttempt) {
            attempt()?.let { return it }
        }
        first = false
        val remainingBeforeWait = until - nowMs()
        if (isStopped() || remainingBeforeWait <= 0L) return null
        if (isIdle()) {
            sleep(minOf(idleBackoffMs, remainingBeforeWait))
            idleBackoffMs = (idleBackoffMs * 2L).coerceAtMost(maxBackoffMs)
            while (!isIdle()) {
                val remaining = until - nowMs()
                if (isStopped() || remaining <= 0L) return null
                sleep(minOf(initialBackoffMs, remaining))
                idleBackoffMs = initialBackoffMs
            }
        } else {
            idleBackoffMs = initialBackoffMs
            do {
                val remaining = until - nowMs()
                if (isStopped() || remaining <= 0L) return null
                sleep(minOf(initialBackoffMs, remaining))
            } while (!isIdle())
        }
    }
}
