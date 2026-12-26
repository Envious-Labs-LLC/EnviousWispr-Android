package com.envi.wispr.models

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat

/** Low-importance, content-free progress notification for large local model transfers. */
internal object ModelDeliveryNotification {
    const val ACTION_CANCEL = "com.envi.wispr.models.CANCEL_DELIVERY"
    const val ACTION_PAUSE = "com.envi.wispr.models.PAUSE_DELIVERY"
    const val ACTION_RESUME = "com.envi.wispr.models.RESUME_DELIVERY"
    const val EXTRA_WORK_NAME = "work_name"
    const val EXTRA_MODEL_ID = "model_id"
    /** The transfer the notification belongs to; a self-learning Pause or Cancel acts only on that transfer (Play route H3). */
    const val EXTRA_WORK_ID = "work_id"
    internal const val CHANNEL_PREFIX = "model_delivery_"
    private const val NOTIFICATION_BASE = 43_000

    fun notificationId(model: ModelDescriptor): Int = NOTIFICATION_BASE + when (model.id) {
        "parakeet-ultra" -> 1
        "s1-mini" -> 2
        else -> (model.id.hashCode() and 0x7fff)
    }

    fun channelId(model: ModelDescriptor): String = "$CHANNEL_PREFIX${model.id}"

    fun build(
        context: Context,
        model: ModelDescriptor,
        bytes: Long,
        total: Long,
        state: DownloadState = DownloadState.DOWNLOADING,
        reason: String? = null,
        workName: String = ModelDeliveryWorker.downloadWorkName(model),
        workId: java.util.UUID? = null,
    ): Notification {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                channelId(model),
                "${model.displayName} model download",
                NotificationManager.IMPORTANCE_LOW,
            ).apply { setShowBadge(false) },
        )
        val boundedTotal = total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val boundedBytes = bytes.coerceIn(0L, total.coerceAtLeast(0L)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val text = contentText(bytes, total, state, reason)
        fun actionIntent(action: String) = Intent(context, ModelDeliveryCancelReceiver::class.java)
            .setAction(action)
            .putExtra(EXTRA_WORK_NAME, workName)
            .putExtra(EXTRA_MODEL_ID, model.id)
            .apply {
                workId?.let {
                    putExtra(EXTRA_WORK_ID, it.toString())
                    // The full transfer id in the intent identity (filterEquals compares data), so two transfers' actions
                    // can never share a PendingIntent (review r3 #5).
                    data = android.net.Uri.parse("envi-transfer://$it/$action")
                }
            }
        fun actionPendingIntent(action: String, requestCode: Int) = PendingIntent.getBroadcast(
            context,
            requestCode,
            actionIntent(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val idCode = 0
        val cancelPendingIntent = actionPendingIntent(ACTION_CANCEL, notificationId(model) + 10 + idCode)
        val transferAction = transferActionSpec(model, state)?.let { (label, action) ->
            label to actionPendingIntent(action, notificationId(model) + 11 + idCode)
        }
        return NotificationCompat.Builder(context, channelId(model))
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading ${model.displayName}")
            .setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setOngoing(isOngoing(state))
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(boundedTotal, boundedBytes, total <= 0)
            .apply {
                transferAction?.let { addAction(0, it.first, it.second) }
                if (state != DownloadState.READY) addAction(0, "Cancel", cancelPendingIntent)
            }
            .build()
    }

    fun notify(
        context: Context,
        model: ModelDescriptor,
        bytes: Long,
        total: Long,
        state: DownloadState = DownloadState.DOWNLOADING,
        reason: String? = null,
        workName: String = ModelDeliveryWorker.downloadWorkName(model),
        workId: java.util.UUID? = null,
    ) {
        runCatching {
            context.getSystemService(NotificationManager::class.java).notify(
                notificationId(model),
                build(context, model, bytes, total, state, reason, workName, workId),
            )
        }
    }

    fun clear(context: Context, model: ModelDescriptor) {
        runCatching { context.getSystemService(NotificationManager::class.java).cancel(notificationId(model)) }
    }

    /** A self-learning transfer's paused card has its own id, so WorkManager ending the worker never removes it (r7 #4). */
    fun pausedId(model: ModelDescriptor): Int = notificationId(model) + 5_000

    fun notifyPaused(context: Context, model: ModelDescriptor, workId: java.util.UUID?) {
        runCatching {
            context.getSystemService(NotificationManager::class.java)
                .notify(pausedId(model), build(context, model, 0, 0, DownloadState.PAUSED, null, ModelDeliveryWorker.downloadWorkName(model), workId))
        }
    }

    fun clearPaused(context: Context, model: ModelDescriptor) {
        runCatching { context.getSystemService(NotificationManager::class.java).cancel(pausedId(model)) }
    }

    internal fun contentText(
        bytes: Long,
        total: Long,
        state: DownloadState,
        reason: String? = null,
    ): String = when (state) {
        DownloadState.VERIFYING -> "Verifying model files"
        DownloadState.STAGED -> "Downloaded. Applies when dictation is idle"
        DownloadState.READY -> "Model ready"
        DownloadState.REPAIR_NEEDED -> reason ?: "Model needs repair"
        DownloadState.FAILED -> reason ?: "Model download failed"
        DownloadState.CANCELLED -> "Download cancelled"
        DownloadState.DOWNLOADING, DownloadState.PAUSED ->
            reason ?: if (total > 0) "${formatBytes(bytes)} of ${formatBytes(total)}" else "Preparing download"
    }

    internal fun isOngoing(state: DownloadState): Boolean = when (state) {
        DownloadState.DOWNLOADING, DownloadState.VERIFYING, DownloadState.STAGED -> true
        DownloadState.PAUSED, DownloadState.READY, DownloadState.FAILED, DownloadState.CANCELLED, DownloadState.REPAIR_NEEDED -> false
    }

    internal fun transferActionSpec(model: ModelDescriptor, state: DownloadState): Pair<String, String>? = when (state) {
        DownloadState.PAUSED -> "Resume" to ACTION_RESUME
        DownloadState.DOWNLOADING, DownloadState.VERIFYING, DownloadState.STAGED ->
            if (com.envi.wispr.polish.LocalPolishModel.entries.any { it.descriptorId == model.id }) null
            else "Pause" to ACTION_PAUSE
        DownloadState.READY, DownloadState.FAILED, DownloadState.CANCELLED, DownloadState.REPAIR_NEEDED -> null
    }

    /** Decimal units in the default locale, matching `ui/ModelCards.kt:formatModelBytes` (#89). */
    internal fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1_000_000_000L -> "%.1f GB".format(safe / 1_000_000_000.0)
            safe >= 1_000_000L -> "%.1f MB".format(safe / 1_000_000.0)
            else -> "${safe / 1_000L} KB"
        }
    }
}

class ModelDeliveryCancelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val modelId = intent.getStringExtra(ModelDeliveryNotification.EXTRA_MODEL_ID)
        val model = ModelManifest.all.firstOrNull { it.id == modelId } ?: return
        val workId = intent.getStringExtra(ModelDeliveryNotification.EXTRA_WORK_ID)?.let { runCatching { java.util.UUID.fromString(it) }.getOrNull() }
        val action = intent.action
        val failure = when (action) {
            ModelDeliveryNotification.ACTION_PAUSE -> "Could not pause the download."
            ModelDeliveryNotification.ACTION_RESUME -> "Could not resume the download."
            ModelDeliveryNotification.ACTION_CANCEL -> "Could not cancel the download."
            else -> return
        }
        val pending = goAsync()
        ModelDeliveryWorker.launch(
            onFailure = {
                val status = ModelDeliveryControlStore(ModelStorage.root(context)).read(model)
                val state = if (action == ModelDeliveryNotification.ACTION_RESUME || status == ModelDeliveryControlState.PAUSED) {
                    DownloadState.PAUSED
                } else {
                    DownloadState.FAILED
                }
                ModelDeliveryNotification.notify(context, model, 0, 0, state, failure)
            },
        ) {
            when (action) {
                ModelDeliveryNotification.ACTION_PAUSE -> ModelDeliveryWorker.pause(context, model, workId)
                ModelDeliveryNotification.ACTION_RESUME -> ModelDeliveryWorker.resume(context, model, workId = workId)
                ModelDeliveryNotification.ACTION_CANCEL -> ModelDeliveryWorker.cancel(context, model, workId)
            }
        }.invokeOnCompletion { pending.finish() }
    }
}
