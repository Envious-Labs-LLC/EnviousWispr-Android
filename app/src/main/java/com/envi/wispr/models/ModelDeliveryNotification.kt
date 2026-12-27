package com.envi.wispr.models

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat

/** Progress bar specification for a model delivery notification. */
internal data class NotificationProgress(val max: Int, val progress: Int, val indeterminate: Boolean)

/** Low-importance, content-free progress and terminal status notifications for large local model transfers. */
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
    /** Strictly exceeds `0x7fff` (32,767), making every [statusId] mathematically disjoint from every [notificationId]. */
    private const val STATUS_ID_OFFSET = 50_000

    fun notificationId(model: ModelDescriptor): Int = NOTIFICATION_BASE + when (model.id) {
        "parakeet-ultra" -> 1
        "s1-mini" -> 2
        else -> (model.id.hashCode() and 0x7fff)
    }

    /** Non-foreground notification id for terminal/paused outcomes so WorkManager teardown never cancels them (r7 #4, F-06). */
    fun statusId(model: ModelDescriptor): Int = notificationId(model) + STATUS_ID_OFFSET

    internal fun targetNotificationId(model: ModelDescriptor, state: DownloadState): Int =
        if (isOngoing(state)) notificationId(model) else statusId(model)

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
        val progress = progressSpec(bytes, total, state)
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
            .setSmallIcon(smallIcon(state))
            .setContentTitle(contentTitle(model, state))
            .setContentText(text)
            .setCategory(if (isOngoing(state)) NotificationCompat.CATEGORY_PROGRESS else NotificationCompat.CATEGORY_STATUS)
            .setOngoing(isOngoing(state))
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(progress.max, progress.progress, progress.indeterminate)
            .apply {
                transferAction?.let { addAction(0, it.first, it.second) }
                if (showCancelAction(state)) addAction(0, "Cancel", cancelPendingIntent)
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
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.notify(
                targetNotificationId(model, state),
                build(context, model, bytes, total, state, reason, workName, workId),
            )
            // Clean up any fallback non-foreground progress notification when posting a terminal or paused status card.
            if (!isOngoing(state)) manager.cancel(notificationId(model))
        }
    }

    /** Clears only the foreground progress notification id, preserving any non-foreground status card. */
    fun clearForeground(context: Context, model: ModelDescriptor) {
        runCatching { context.getSystemService(NotificationManager::class.java).cancel(notificationId(model)) }
    }

    /** Clears only the non-foreground terminal/paused status notification id. */
    fun clearStatus(context: Context, model: ModelDescriptor) {
        runCatching { context.getSystemService(NotificationManager::class.java).cancel(statusId(model)) }
    }

    /** Clears both foreground progress and non-foreground status notifications for [model]. */
    fun clear(context: Context, model: ModelDescriptor) {
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.cancel(notificationId(model))
            manager.cancel(statusId(model))
        }
    }

    internal fun contentTitle(model: ModelDescriptor, state: DownloadState): String = when (state) {
        DownloadState.DOWNLOADING, DownloadState.VERIFYING, DownloadState.STAGED -> "Downloading ${model.displayName}"
        DownloadState.PAUSED -> "${model.displayName} paused"
        DownloadState.READY -> "${model.displayName} ready"
        DownloadState.FAILED -> "${model.displayName} download failed"
        DownloadState.REPAIR_NEEDED -> "${model.displayName} needs repair"
        DownloadState.CANCELLED -> "${model.displayName} cancelled"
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
        DownloadState.DOWNLOADING ->
            reason ?: if (total > 0) "${formatBytes(bytes)} of ${formatBytes(total)}" else "Preparing download"
        DownloadState.PAUSED ->
            reason ?: if (total > 0) "${formatBytes(bytes)} of ${formatBytes(total)}" else "Download paused"
    }

    internal fun progressSpec(bytes: Long, total: Long, state: DownloadState): NotificationProgress {
        val boundedTotal = total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val boundedBytes = bytes.coerceIn(0L, total.coerceAtLeast(0L)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return when (state) {
            DownloadState.DOWNLOADING, DownloadState.VERIFYING, DownloadState.STAGED ->
                NotificationProgress(boundedTotal, boundedBytes, total <= 0)
            DownloadState.PAUSED ->
                if (total > 0) NotificationProgress(boundedTotal, boundedBytes, false)
                else NotificationProgress(0, 0, false)
            DownloadState.READY, DownloadState.FAILED, DownloadState.CANCELLED, DownloadState.REPAIR_NEEDED ->
                NotificationProgress(0, 0, false)
        }
    }

    internal fun showCancelAction(state: DownloadState): Boolean = when (state) {
        DownloadState.DOWNLOADING, DownloadState.VERIFYING, DownloadState.STAGED, DownloadState.PAUSED -> true
        DownloadState.READY, DownloadState.FAILED, DownloadState.CANCELLED, DownloadState.REPAIR_NEEDED -> false
    }

    internal fun smallIcon(state: DownloadState): Int = when (state) {
        DownloadState.READY -> android.R.drawable.stat_sys_download_done
        DownloadState.DOWNLOADING, DownloadState.PAUSED, DownloadState.VERIFYING, DownloadState.FAILED,
        DownloadState.CANCELLED, DownloadState.REPAIR_NEEDED, DownloadState.STAGED ->
            android.R.drawable.stat_sys_download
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
