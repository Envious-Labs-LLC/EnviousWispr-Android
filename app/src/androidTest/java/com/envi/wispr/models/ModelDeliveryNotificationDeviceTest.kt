package com.envi.wispr.models

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Product Outcome (F-06 / Plan R3):
 * Runs against real AndroidX `WorkManager` and Android `NotificationManager` on an emulator or device to verify:
 * 1. Explicit `ModelDeliveryWorker.cancel` on a transfer whose `InputStream.read()` is STILL blocked posts the
 *    `CANCELLED` notification at non-foreground `statusId` while `read()` remains blocked.
 * 2. When a foreground worker exits (`SystemForegroundDispatcher.onExecuted()`), WorkManager cancels foreground
 *    `notificationId(model)` while `READY`, `PAUSED`, and `FAILED` (`Not enough storage`) cards survive at `statusId`.
 * 3. Calling `ModelDeliveryWorker.cancel` on a `PAUSED` card clears `statusId`.
 *
 * Uses a disposable `cacheDir` root for synthetic download bytes and saves/restores any control record so
 * installed user models on the device are never modified.
 */
@RunWith(AndroidJUnit4::class)
class ModelDeliveryNotificationDeviceTest {
    private val model = ModelManifest.cohereSmall

    @Test fun cancelWhileReadIsBlockedPostsCancelledAtStatusIdAndTerminalNotificationsSurviveWorkerExit() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        val workManager = WorkManager.getInstance(context)
        val workName = ModelDeliveryWorker.downloadWorkName(model)
        val controlStore = ModelDeliveryControlStore(ModelStorage.root(context))
        val priorControlFile = File(ModelStorage.root(context), ".model-controls/${model.id}.state")
        val priorControlBytes = if (priorControlFile.isFile) priorControlFile.readBytes() else null

        val enteredRead = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val insideRead = AtomicBoolean(false)
        val disposableRoot = Files.createTempDirectory(context.cacheDir.toPath(), "blocked-cancel-").toFile()
        BlockedReadDeliveryTestWorker.fixture.set(
            BlockedReadFixture(
                root = disposableRoot,
                enteredRead = enteredRead,
                releaseRead = releaseRead,
                insideRead = insideRead,
            ),
        )
        try {
            ModelDeliveryNotification.clear(context, model)
            controlStore.clear(model)

            // Part 1: Controlled stream blocks inside InputStream.read(); real ModelDeliveryWorker.cancel must post
            // CANCELLED at statusId WHILE read() is still blocked.
            val blockedRequest = OneTimeWorkRequestBuilder<BlockedReadDeliveryTestWorker>()
                .setInputData(Data.Builder().putString(ModelDeliveryWorker.KEY_MODEL_ID, model.id).build())
                .build()
            workManager.enqueueUniqueWork(workName, ExistingWorkPolicy.REPLACE, blockedRequest).result.get()
            assertTrue("blocked-read test worker did not enter InputStream.read()", enteredRead.await(20, TimeUnit.SECONDS))

            // Invoke real cancel while InputStream.read() is still blocked (releaseRead has not been released).
            assertTrue("stream must be inside read() before cancel", insideRead.get())
            ModelDeliveryWorker.cancel(context, model, blockedRequest.id)

            val cancelledNotification = awaitNotification(notificationManager, ModelDeliveryNotification.statusId(model))
            assertNotNull("Cancelled notification must appear at statusId while read() is still blocked", cancelledNotification)
            assertTrue("InputStream.read() must still be blocked when Cancelled notification appears", insideRead.get())
            assertEquals("release latch must not have been opened yet", 1L, releaseRead.count)
            assertEquals(
                "${model.displayName} cancelled",
                cancelledNotification!!.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            )
            assertEquals(
                "Download cancelled",
                cancelledNotification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            )
            assertEquals(0, cancelledNotification.flags and Notification.FLAG_ONGOING_EVENT)
            assertTrue("Cancelled notification must not expose Cancel action", cancelledNotification.actions.isNullOrEmpty())

            // Release blocked stream and wait for the cancelled worker to unwind cleanly.
            releaseRead.countDown()
            withTimeout(15_000L) {
                workManager.getWorkInfoByIdFlow(blockedRequest.id).first { it != null && it.state.isFinished }
            }
            ModelDeliveryNotification.clear(context, model)

            // Part 2: Foreground worker posts READY, FAILED (DISK_FULL), and PAUSED to ModelDeliveryNotification.notify
            // right before returning. WorkManager SystemForegroundDispatcher.onExecuted() must remove foreground
            // notificationId(model) while statusId(model) survives for every terminal/paused outcome.
            for ((state, reason, expectedTitle, expectedText) in listOf(
                TerminalCase(DownloadState.READY, null, "${model.displayName} ready", "Model ready"),
                TerminalCase(
                    DownloadState.FAILED,
                    "Not enough storage for ${model.displayName}",
                    "${model.displayName} download failed",
                    "Not enough storage for ${model.displayName}",
                ),
                TerminalCase(DownloadState.PAUSED, null, "${model.displayName} paused", "0 KB of 1.0 MB"),
            )) {
                ModelDeliveryNotification.clear(context, model)
                val req = OneTimeWorkRequestBuilder<ForegroundExitNotificationTestWorker>()
                    .setInputData(
                        Data.Builder()
                            .putString(ModelDeliveryWorker.KEY_MODEL_ID, model.id)
                            .putString(ModelDeliveryWorker.KEY_STATE, state.name)
                            .putString(ModelDeliveryWorker.KEY_REASON, reason.orEmpty())
                            .build(),
                    )
                    .build()
                workManager.enqueueUniqueWork(workName, ExistingWorkPolicy.REPLACE, req).result.get()
                withTimeout(20_000L) {
                    workManager.getWorkInfoByIdFlow(req.id).first { it != null && it.state.isFinished }
                }
                // Wait for SystemForegroundDispatcher.onExecuted() to remove foreground notificationId(model).
                awaitNotificationAbsent(notificationManager, ModelDeliveryNotification.notificationId(model))

                val survived = awaitNotification(notificationManager, ModelDeliveryNotification.statusId(model))
                assertNotNull("$state card must survive WorkManager foreground exit at statusId", survived)
                assertEquals(expectedTitle, survived!!.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
                assertEquals(expectedText, survived.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
                assertEquals(0, survived.flags and Notification.FLAG_ONGOING_EVENT)
                if (state == DownloadState.PAUSED) {
                    val actionTitles = survived.actions?.mapNotNull { it.title?.toString() }.orEmpty()
                    assertEquals(listOf("Resume", "Cancel"), actionTitles)
                } else {
                    assertTrue("$state card must have no actions", survived.actions.isNullOrEmpty())
                }
            }

            // Part 3: Calling ModelDeliveryWorker.cancel while no transfer is active (cancelling the PAUSED card above)
            // must clear statusId(model) cleanly without leaving a Cancelled card behind.
            controlStore.write(model, ModelDeliveryControlState.PAUSED)
            ModelDeliveryWorker.cancel(context, model)
            awaitNotificationAbsent(notificationManager, ModelDeliveryNotification.statusId(model))
            assertNull(
                "cancelling a paused card must clear statusId",
                notificationManager.activeNotifications.firstOrNull { it.id == ModelDeliveryNotification.statusId(model) },
            )
        } finally {
            releaseRead.countDown()
            BlockedReadDeliveryTestWorker.fixture.set(null)
            runCatching { workManager.cancelUniqueWork(workName).result.get() }
            ModelDeliveryNotification.clear(context, model)
            if (priorControlBytes != null) {
                priorControlFile.parentFile?.mkdirs()
                priorControlFile.writeBytes(priorControlBytes)
            } else {
                controlStore.clear(model)
            }
            assertTrue("disposable fixture must be cleaned up", ModelTree.delete(disposableRoot))
        }
    }

    private suspend fun awaitNotification(manager: NotificationManager, id: Int): Notification? = withTimeout(10_000L) {
        while (true) {
            manager.activeNotifications.firstOrNull { it.id == id }?.notification?.let { return@withTimeout it }
            delay(100L)
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    private suspend fun awaitNotificationAbsent(manager: NotificationManager, id: Int) = withTimeout(10_000L) {
        while (manager.activeNotifications.any { it.id == id }) {
            delay(100L)
        }
    }

    private data class TerminalCase(
        val state: DownloadState,
        val reason: String?,
        val expectedTitle: String,
        val expectedText: String,
    )
}

internal data class BlockedReadFixture(
    val root: File,
    val enteredRead: CountDownLatch,
    val releaseRead: CountDownLatch,
    val insideRead: AtomicBoolean,
)

class BlockedReadDeliveryTestWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val model = ModelManifest.all.first { it.id == inputData.getString(ModelDeliveryWorker.KEY_MODEL_ID) }
        val activeFixture = fixture.get() ?: return@withContext Result.failure()
        val total = 1_000_000L
        setForeground(
            ForegroundInfo(
                ModelDeliveryNotification.notificationId(model),
                ModelDeliveryNotification.build(applicationContext, model, 0L, total, DownloadState.DOWNLOADING, workId = id),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            ),
        )
        val payload = "blocked-read-payload".toByteArray()
        val revision = "1111111111111111111111111111111111111111"
        val hash = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
        val synthetic = ModelDescriptor(
            id = "blocked-read-test",
            engineId = "test",
            displayName = model.displayName,
            creator = "Test",
            license = "Test",
            notice = "",
            pinnedRevision = revision,
            files = listOf(ModelFile("model.bin", payload.size.toLong(), hash, "https://huggingface.co/test/model/resolve/$revision/model.bin")),
        )
        ModelDeliveryStore(activeFixture.root).download(
            synthetic,
            ModelTransport { _, _ ->
                TransportResponse(
                    object : InputStream() {
                        override fun read(): Int {
                            activeFixture.insideRead.set(true)
                            activeFixture.enteredRead.countDown()
                            try {
                                activeFixture.releaseRead.await(30, TimeUnit.SECONDS)
                            } finally {
                                activeFixture.insideRead.set(false)
                            }
                            return -1
                        }
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            activeFixture.insideRead.set(true)
                            activeFixture.enteredRead.countDown()
                            try {
                                activeFixture.releaseRead.await(30, TimeUnit.SECONDS)
                            } finally {
                                activeFixture.insideRead.set(false)
                            }
                            return -1
                        }
                    },
                    resumed = false,
                )
            },
        )
        Result.failure()
    }

    companion object {
        internal val fixture = AtomicReference<BlockedReadFixture?>()
    }
}

class ForegroundExitNotificationTestWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val model = ModelManifest.all.first { it.id == inputData.getString(ModelDeliveryWorker.KEY_MODEL_ID) }
        val state = DownloadState.valueOf(inputData.getString(ModelDeliveryWorker.KEY_STATE)!!)
        val reason = inputData.getString(ModelDeliveryWorker.KEY_REASON)?.takeIf { it.isNotBlank() }
        val total = 1_000_000L
        setForeground(
            ForegroundInfo(
                ModelDeliveryNotification.notificationId(model),
                ModelDeliveryNotification.build(applicationContext, model, 0L, total, DownloadState.DOWNLOADING, workId = id),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            ),
        )
        ModelDeliveryNotification.notify(
            applicationContext,
            model,
            bytes = if (state == DownloadState.READY) total else 0L,
            total = total,
            state = state,
            reason = reason,
            workId = id,
        )
        if (state == DownloadState.FAILED) Result.failure() else Result.success()
    }
}
