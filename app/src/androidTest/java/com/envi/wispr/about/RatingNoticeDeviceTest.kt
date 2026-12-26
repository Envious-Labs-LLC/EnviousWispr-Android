package com.envi.wispr.about

import android.app.NotificationManager
import android.app.UiAutomation
import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.envi.wispr.history.EnviousWisprDatabase
import com.envi.wispr.history.HistoryRow
import com.envi.wispr.history.TranscriptEntity
import com.envi.wispr.insertion.InsertionResults
import com.envi.wispr.insertion.WordsKept
import com.envi.wispr.models.ModelBootstrapApplication
import com.envi.wispr.paste.InsertionEnding
import com.envi.wispr.paste.InsertionOutcomeRecorder
import com.envi.wispr.paste.PasteAccessibilityService
import com.envi.wispr.settings.AppPreferences
import com.envi.wispr.shortcuts.RecordingOverlayState
import com.envi.wispr.telemetry.InstallSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * #671 on a device's own storage: the 20th delivery, recorded by the production recorder on the production History
 * queue, schedules the one rating notification; it waits out a dictation, shows once and silently, and never again.
 * Needs a fresh installation (asserted). The copy is not from Play, so the test says it is; production cannot.
 * It leaves its notification in the shade on purpose: the emulator pass taps it.
 */
@RunWith(AndroidJUnit4::class)
class RatingNoticeDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val play = { InstallSource.PLAY }
    private val dao = EnviousWisprDatabase.get(context).transcriptDao()

    private class SavedRow(private val id: Long) : HistoryRow {
        override fun resolveOnQueue(): Long = id
        override val savedNow: Boolean = true
        override fun wordsKept(): WordsKept = WordsKept.LOST
    }

    private fun row(createdAtMs: Long, result: String, status: String) = TranscriptEntity(
        originalText = "test", finalText = "test", createdAtMs = createdAtMs, durationMs = 1_000, speechEngine = "test",
        polishEngine = "off", polishLatencyMs = 0, insertionResult = result, status = status,
    )

    private fun scheduled(): List<WorkInfo> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(RatingNotice.WORK_NAME).get(10, TimeUnit.SECONDS)

    private fun shown() = context.getSystemService(NotificationManager::class.java).activeNotifications
        .filter { it.id == RatingNotice.NOTIFICATION_ID }

    private fun shell(command: String): String {
        val automation = checkNotNull(
            InstrumentationRegistry.getInstrumentation().getUiAutomation(
                UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES,
            ),
        )
        return ParcelFileDescriptor.AutoCloseInputStream(
            automation.executeShellCommand(command),
        ).use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun restoreSecure(key: String, value: String) {
        if (value.isBlank() || value == "null") shell("settings delete secure $key")
        else shell("settings put secure $key $value")
    }

    private suspend fun disablePasteService() {
        shell("settings put secure accessibility_enabled 0")
        shell("settings delete secure enabled_accessibility_services")
        if (PasteAccessibilityService.isBound.value) {
            val unbound = withTimeoutOrNull(10_000) { PasteAccessibilityService.isBound.first { !it } }
            assertTrue("staging: paste service did not unbind", unbound == false)
        }
    }

    private suspend fun enablePasteService() {
        disablePasteService()
        val service = "${context.packageName}/${PasteAccessibilityService::class.java.name}"
        shell("settings put secure enabled_accessibility_services $service")
        shell("settings put secure accessibility_enabled 1")
        val bound = withTimeoutOrNull(30_000) { PasteAccessibilityService.isBound.first { it } }
        assertTrue("staging: paste service did not bind", bound == true)
    }

    @Test
    fun theTwentiethDeliverySchedulesOneSilentNoticeThatWaitsForTheDictation(): Unit = runBlocking {
        val savedServices = shell("settings get secure enabled_accessibility_services").trim()
        val savedEnabled = shell("settings get secure accessibility_enabled").trim()
        try {
            val prefs = AppPreferences(context)
            assertFalse("a fresh installation", prefs.readReviewPromptPrefs()!!.noticeUsed)
            assertTrue("a fresh installation", dao.deliveredCreatedAtMs(Long.MAX_VALUE).isEmpty() && scheduled().isEmpty())
            shell("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS")
            prefs.completeOnboarding()
            enablePasteService()
            val now = System.currentTimeMillis()
            repeat(19) { i ->
                dao.insert(row(now - 60_000 - (i % 5) * TimeUnit.DAYS.toMillis(1), InsertionResults.PASTED, TranscriptEntity.STATUS_COMPLETED))
            }

            RatingNotice.scheduleIfDue(context, play)
            assertTrue("19 dictations are not enough", scheduled().isEmpty())

            val id = dao.insert(row(now - 1_000, "pending", TranscriptEntity.STATUS_READY_FOR_INSERTION))
            val checked = CompletableDeferred<Unit>()
            InsertionOutcomeRecorder(
                enqueue = { label, kind, body -> ModelBootstrapApplication.historyWrites(context).enqueue(label, kind, body) },
                capture = {}, outcomeTrail = {}, warn = {},
                onDeliverySaved = {
                    CoroutineScope(Dispatchers.IO).launch {
                        RatingNotice.scheduleIfDue(context, play)
                        checked.complete(Unit)
                    }
                },
            ).record(
                InsertionEnding(
                    row = SavedRow(id), takeId = "take", targetPackage = null, status = TranscriptEntity.STATUS_COMPLETED,
                    result = InsertionResults.PASTED, interrupted = false, clipboard = null, latencyMs = 1,
                ),
            )
            withTimeout(10_000) { checked.await() }
            assertEquals("the 20th schedules it, for later", listOf(WorkInfo.State.ENQUEUED), scheduled().map { it.state })
            assertTrue(shown().isEmpty())

            RecordingOverlayState.show()
            try {
                assertTrue("a dictation is running: try later", RatingNotice.run(context, play))
                assertTrue(shown().isEmpty() && !prefs.readReviewPromptPrefs()!!.noticeUsed)
            } finally {
                RecordingOverlayState.hide()
            }

            // Revoked auto-paste must neither post nor consume noticeUsed / cooldown.
            disablePasteService()
            assertFalse("auto-paste off: do not post or retry", RatingNotice.run(context, play))
            assertTrue(shown().isEmpty())
            assertTrue(prefs.readReviewPromptPrefs()!!.let { !it.noticeUsed && it.lastAskedMs == null })

            // Re-enabling auto-paste restores LIVE readiness and allows the notice to post once.
            enablePasteService()
            assertFalse(RatingNotice.run(context, play))
            val notice = withTimeout(5_000) {
                while (shown().isEmpty()) delay(50)
                shown().single()
            }
            val channel = context.getSystemService(NotificationManager::class.java).getNotificationChannel(notice.notification.channelId)
            assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
            assertTrue("silent, still, no badge", channel.sound == null && !channel.shouldVibrate() && !channel.canShowBadge())
            assertTrue(prefs.readReviewPromptPrefs()!!.let { it.noticeUsed && it.lastAskedMs != null })

            assertFalse(RatingNotice.run(context, play))
            assertEquals("used up: never posted again", notice.postTime, shown().single().postTime)
        } finally {
            restoreSecure("enabled_accessibility_services", savedServices)
            restoreSecure("accessibility_enabled", savedEnabled)
        }
    }
}
