package com.envi.wispr.about

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.envi.wispr.R
import com.envi.wispr.debug.DebugLogger
import com.envi.wispr.history.EnviousWisprDatabase
import com.envi.wispr.history.TranscriptRepository
import com.envi.wispr.paste.AutoPasteAvailability
import com.envi.wispr.paste.PasteAccessibilityService
import com.envi.wispr.settings.AppPreferences
import com.envi.wispr.shortcuts.RecordingOverlayState
import com.envi.wispr.telemetry.AnalyticsEvent
import com.envi.wispr.telemetry.InstallSource
import com.envi.wispr.telemetry.Telemetry
import com.envi.wispr.ui.SettingsActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/** What became of the one rating notification (`review_notice.result` `result`). Neither says it was seen. */
internal enum class RatingNoticeResult(val wire: String) {
    POSTED("posted"),
    NOTIFICATIONS_OFF("notifications_off"),
}

/** The notification's decisions, apart from Android (#671). Any storage failure throws, and the caller then does nothing. */
internal class RatingNoticeCheck(
    private val readPrefs: suspend () -> ReviewPromptPrefs?,
    private val installSource: () -> InstallSource,
    private val delivered: suspend (nowMs: Long) -> List<Long>,
    private val autoPaste: () -> AutoPasteAvailability,
    private val ledgerHold: () -> ReviewHeldReason?,
    private val busy: () -> Boolean,
    private val notificationsOn: () -> Boolean,
    /** Marks the notice used, and with `posting` starts the cooldown too; false when someone else already did. */
    private val claim: suspend (nowMs: Long, posting: Boolean) -> Boolean,
    private val post: () -> Unit,
    private val report: (RatingNoticeResult) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    private enum class NoticeGate { ALLOW, DEFER, BLOCK }

    private fun autoPasteGate(availability: AutoPasteAvailability): NoticeGate = when (availability) {
        AutoPasteAvailability.LIVE -> NoticeGate.ALLOW
        AutoPasteAvailability.PERMITTED_NOT_RUNNING -> NoticeGate.DEFER
        AutoPasteAvailability.NOT_PERMITTED,
        AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY,
        -> NoticeGate.BLOCK
    }

    private fun ledgerGate(hold: ReviewHeldReason?): NoticeGate = when (hold) {
        null -> NoticeGate.ALLOW
        ReviewHeldReason.BUSY -> NoticeGate.DEFER
        ReviewHeldReason.FAILED_TAKE,
        ReviewHeldReason.AUTO_PASTE_UNAVAILABLE,
        ReviewHeldReason.LEFT_EARLY,
        ReviewHeldReason.NEVER_QUIET,
        ReviewHeldReason.OTHER_SERVICE,
        ReviewHeldReason.MODEL_QUESTION,
        ReviewHeldReason.PLAY_REQUEST_OPEN,
        -> NoticeGate.BLOCK
    }

    private fun runtimeGate(): NoticeGate {
        val paste = autoPasteGate(autoPaste())
        if (paste == NoticeGate.BLOCK) return NoticeGate.BLOCK
        val ledger = ledgerGate(ledgerHold())
        if (ledger == NoticeGate.BLOCK) return NoticeGate.BLOCK
        return if (paste == NoticeGate.DEFER || ledger == NoticeGate.DEFER || busy()) {
            NoticeGate.DEFER
        } else {
            NoticeGate.ALLOW
        }
    }

    /** Preferences first, so a user already asked costs no History read. */
    private suspend fun policyAndUseEligible(): Boolean {
        val prefs = readPrefs() ?: return false
        val source = installSource()
        val nowMs = clock()
        if (prefs.noticeUsed || ReviewPolicy.gate(prefs, source, nowMs) != null) return false
        return ReviewPolicy.decide(prefs, source, delivered(nowMs), nowMs, zone(), ReviewUse.NOTICE) == ReviewEligibility.Ask
    }

    /** Whether the delayed notice should be scheduled now: live auto-paste, no hard ledger hold, and eligible use. */
    suspend fun due(): Boolean {
        if (autoPasteGate(autoPaste()) != NoticeGate.ALLOW) return false
        if (ledgerGate(ledgerHold()) == NoticeGate.BLOCK) return false
        return policyAndUseEligible()
    }

    /** True when the user is busy, a delivery is in flight, or auto-paste is still connecting and should retry later. */
    suspend fun run(): Boolean {
        if (runtimeGate() == NoticeGate.BLOCK) return false
        if (!policyAndUseEligible()) return false
        return when (runtimeGate()) {
            NoticeGate.BLOCK -> false
            NoticeGate.DEFER -> true
            NoticeGate.ALLOW -> {
                val posting = notificationsOn()
                // Claimed before it is posted: a crash in between loses the notice, and it can never show twice.
                if (!claim(clock(), posting)) return false
                if (posting) {
                    // Recheck after DataStore suspends: if a blocker appeared mid-claim, keep the once-only
                    // reservation and exit silently without posting, reporting `posted`, or retrying.
                    if (runtimeGate() != NoticeGate.ALLOW) return false
                    post()
                }
                report(if (posting) RatingNoticeResult.POSTED else RatingNoticeResult.NOTIFICATIONS_OFF)
                false
            }
        }
    }
}

/**
 * The one notification that ever asks a regular user for a Play rating (#671; plan
 * docs/feature-requests/issue-671-2026-12-21-rating-reach.md): silent, once per installation, never during a dictation.
 */
internal object RatingNotice {
    private const val TAG = "RatingNotice"
    private const val CHANNEL_ID = "rating_request"
    const val NOTIFICATION_ID = 1010
    const val WORK_NAME = "rating-notice"
    const val DELAY_MINUTES = 30L
    const val RETRY_MINUTES = 10L
    const val MAX_ATTEMPTS = 6
    const val TITLE = "Rate EnviousWispr on Google Play"
    const val TEXT = "An honest rating helps other people decide if it is right for them. You will only see this once."

    /** Lives as long as the process: a check outlives the delivery that started it. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** A dictation's words landed and its History row says so. Returns at once; nothing here can reach the dictation. */
    fun deliverySaved(context: Context) {
        val app = context.applicationContext
        scope.launch { scheduleIfDue(app) }
    }

    /** [installSource] is a parameter only so a device test, whose copy is not from Play, can drive the real path. */
    suspend fun scheduleIfDue(context: Context, installSource: () -> InstallSource = { reviewInstallSource(context) }) {
        try {
            if (!check(context, installSource).due()) return
            val request = OneTimeWorkRequestBuilder<RatingNoticeWorker>()
                .setInitialDelay(DELAY_MINUTES, TimeUnit.MINUTES)
                .setBackoffCriteria(BackoffPolicy.LINEAR, RETRY_MINUTES, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            DebugLogger.warn(TAG, "Rating notice not scheduled: ${error.javaClass.simpleName}")
        }
    }

    /** One due attempt; true when it should be tried again later. */
    suspend fun run(context: Context, installSource: () -> InstallSource = { reviewInstallSource(context) }): Boolean = try {
        check(context, installSource).run()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        DebugLogger.warn(TAG, "Rating notice not shown: ${error.javaClass.simpleName}")
        false
    }

    private fun check(context: Context, installSource: () -> InstallSource): RatingNoticeCheck {
        val prefs = AppPreferences(context)
        return RatingNoticeCheck(
            readPrefs = prefs::readReviewPromptPrefs,
            installSource = installSource,
            delivered = TranscriptRepository(EnviousWisprDatabase.get(context).transcriptDao())::deliveredCreatedAtMs,
            autoPaste = { readAutoPasteAvailability(context) },
            ledgerHold = ::reviewLedgerHold,
            busy = {
                RecordingOverlayState.snapshots.value.phase != RecordingOverlayState.Phase.IDLE ||
                    PasteAccessibilityService.insertionPending ||
                    SettingsActivity.onScreen
            },
            notificationsOn = { NotificationManagerCompat.from(context).areNotificationsEnabled() },
            claim = prefs::claimRatingNotice,
            post = { post(context) },
            report = { Telemetry.capture(AnalyticsEvent.ReviewNoticeResult(it)) },
        )
    }

    private fun post(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Rating request", NotificationManager.IMPORTANCE_LOW).apply {
                description = "One request, once, to rate EnviousWispr on Google Play"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            },
        )
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, RatingLinkActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_wispr_mic)
            .setContentTitle(TITLE)
            .setContentText(TEXT)
            .setStyle(NotificationCompat.BigTextStyle().bigText(TEXT))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
    }
}

/** Only WorkManager constructs this by class name. */
class RatingNoticeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        if (RatingNotice.run(applicationContext) && runAttemptCount + 1 < RatingNotice.MAX_ATTEMPTS) Result.retry() else Result.success()
}
