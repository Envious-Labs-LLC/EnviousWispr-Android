package com.envi.wispr.models

import com.envi.wispr.ui.formatModelBytes
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome (#374, #89, F5, F12):
 * - Each model has a fixed distinct notification id and channel so concurrent transfers never clobber each other.
 * - Notification byte sizes use decimal 1,000 units in the device locale, matching `ui/ModelCards.kt:formatModelBytes`.
 * - A `STAGED` download notification stays ongoing and preserves Pause eligibility so users can pause before admission.
 */
class ModelDeliveryNotificationTest {
    @Test fun everyModelHasAFixedDistinctIdAndChannel() {
        assertEquals(43_001, ModelDeliveryNotification.notificationId(ModelManifest.parakeet))
        assertEquals(43_002, ModelDeliveryNotification.notificationId(ModelManifest.s1))
        assertEquals("model_delivery_parakeet-ultra", ModelDeliveryNotification.channelId(ModelManifest.parakeet))
        val ids = ModelManifest.all.map(ModelDeliveryNotification::notificationId)
        assertEquals(ids.size, ids.toSet().size)
    }

    /**
     * Product Outcome (F12): notification sizes use decimal 1,000 divisors in the default locale and match
     * `formatModelBytes` at every unit boundary.
     * REVERT: restore `1_024` divisors or `Locale.US` in `ModelDeliveryNotification.formatBytes`.
     */
    @Test fun notificationFormatsDecimalBytesMatchingModelCardsAcrossBoundariesAndLocales() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            assertEquals("0 KB", ModelDeliveryNotification.formatBytes(-50L))
            assertEquals("999 KB", ModelDeliveryNotification.formatBytes(999_999L))
            assertEquals("1.0 MB", ModelDeliveryNotification.formatBytes(1_000_000L))
            assertEquals("484.2 MB", ModelDeliveryNotification.formatBytes(484_219_808L))
            assertEquals("667.8 MB", ModelDeliveryNotification.formatBytes(667_834_754L))
            assertEquals("1.0 GB", ModelDeliveryNotification.formatBytes(1_000_000_000L))
            assertEquals(
                "484.2 MB of 484.2 MB",
                ModelDeliveryNotification.contentText(484_219_808L, 484_219_808L, DownloadState.DOWNLOADING),
            )
            assertEquals(
                "Preparing download",
                ModelDeliveryNotification.contentText(0L, 0L, DownloadState.DOWNLOADING),
            )
            for (sample in listOf(0L, 999_999L, 1_000_000L, 484_219_808L, 488_472_889L, 667_834_754L, 1_000_000_000L)) {
                assertEquals(
                    "notification and model card sizes must agree for $sample bytes",
                    formatModelBytes(sample),
                    ModelDeliveryNotification.formatBytes(sample),
                )
            }

            Locale.setDefault(Locale.GERMANY)
            assertEquals("484,2 MB", ModelDeliveryNotification.formatBytes(484_219_808L))
            assertEquals("1,0 GB", ModelDeliveryNotification.formatBytes(1_000_000_000L))
        } finally {
            Locale.setDefault(original)
        }
    }

    /**
     * Product Outcome (F5): while a worker waits in `STAGED` for an idle swap, the notification remains ongoing
     * and preserves the exact same Pause eligibility (`ACTION_PAUSE`) as `VERIFYING`.
     * REVERT: drop `DownloadState.STAGED` from `isOngoing` or `transferActionSpec`.
     */
    @Test fun stagedNotificationStaysOngoingAndPreservesPauseEligibility() {
        assertTrue(ModelDeliveryNotification.isOngoing(DownloadState.DOWNLOADING))
        assertTrue(ModelDeliveryNotification.isOngoing(DownloadState.VERIFYING))
        assertTrue(ModelDeliveryNotification.isOngoing(DownloadState.STAGED))
        assertFalse(ModelDeliveryNotification.isOngoing(DownloadState.PAUSED))
        assertFalse(ModelDeliveryNotification.isOngoing(DownloadState.READY))

        assertEquals(
            "Pause" to ModelDeliveryNotification.ACTION_PAUSE,
            ModelDeliveryNotification.transferActionSpec(ModelManifest.parakeet, DownloadState.STAGED),
        )
        assertEquals(
            "Pause" to ModelDeliveryNotification.ACTION_PAUSE,
            ModelDeliveryNotification.transferActionSpec(ModelManifest.dictionaryLearning, DownloadState.STAGED),
        )
        assertNull(
            "local polish models keep the same Pause omission in STAGED as in VERIFYING",
            ModelDeliveryNotification.transferActionSpec(ModelManifest.s1, DownloadState.STAGED),
        )
        assertEquals(
            "Resume" to ModelDeliveryNotification.ACTION_RESUME,
            ModelDeliveryNotification.transferActionSpec(ModelManifest.parakeet, DownloadState.PAUSED),
        )
        assertEquals(
            "Downloaded. Applies when dictation is idle",
            ModelDeliveryNotification.contentText(100L, 100L, DownloadState.STAGED),
        )
        // Drift check: build() wires transferActionSpec directly through actionPendingIntent -> actionIntent with EXTRA_WORK_ID.
        val src = java.io.File("src/main/java/com/envi/wispr/models/ModelDeliveryNotification.kt").readText()
        assertTrue(src.contains("transferActionSpec(model, state)?.let { (label, action) ->\n            label to actionPendingIntent(action, notificationId(model) + 11 + idCode)\n        }"))
        assertTrue(src.contains("putExtra(EXTRA_WORK_ID, it.toString())"))
        assertTrue(src.contains("data = android.net.Uri.parse(\"envi-transfer://\$it/\$action\")"))
    }

    /**
     * Product Outcome (F-06): every model's non-foreground `statusId` is strictly disjoint from every model's
     * foreground `notificationId`, all non-ongoing states (`READY`, `PAUSED`, `FAILED`, `REPAIR_NEEDED`, `CANCELLED`)
     * route to `statusId`, ongoing states (`DOWNLOADING`, `VERIFYING`, `STAGED`) stay on `notificationId`, and
     * terminal/paused notifications render honest titles, no spinners, and Cancel only while active or paused.
     * REVERT: post terminal states to `notificationId(model)`, restore `+ 5_000` offset, or show spinners/Cancel on terminal states.
     */
    @Test fun terminalAndPausedStatesRouteToDisjointStatusIdWithHonestPresentation() {
        val foregroundIds = ModelManifest.all.map(ModelDeliveryNotification::notificationId)
        val statusIds = ModelManifest.all.map(ModelDeliveryNotification::statusId)
        assertEquals(statusIds.size, statusIds.toSet().size)
        assertTrue(
            "foreground notificationId and non-foreground statusId ranges must never overlap",
            foregroundIds.toSet().intersect(statusIds.toSet()).isEmpty(),
        )
        assertEquals(93_001, ModelDeliveryNotification.statusId(ModelManifest.parakeet))
        assertEquals(93_002, ModelDeliveryNotification.statusId(ModelManifest.s1))
        // Even synthetic worst-case hash-derived ids (offset 0x7fff = 32_767) stay strictly below statusId minimum (93_000).
        val maxForegroundId = 43_000 + 0x7fff
        assertTrue(
            "max possible foreground id ($maxForegroundId) must be strictly below min statusId (${statusIds.min()})",
            maxForegroundId < statusIds.min(),
        )

        val ongoingStates = setOf(DownloadState.DOWNLOADING, DownloadState.VERIFYING, DownloadState.STAGED)
        val nonOngoingStates = setOf(
            DownloadState.READY,
            DownloadState.PAUSED,
            DownloadState.FAILED,
            DownloadState.REPAIR_NEEDED,
            DownloadState.CANCELLED,
        )
        assertEquals(DownloadState.entries.toSet(), ongoingStates + nonOngoingStates)

        for (model in ModelManifest.all) {
            for (state in ongoingStates) {
                assertEquals(
                    "${model.id} $state must post to foreground notificationId",
                    ModelDeliveryNotification.notificationId(model),
                    ModelDeliveryNotification.targetNotificationId(model, state),
                )
            }
            for (state in nonOngoingStates) {
                assertEquals(
                    "${model.id} $state must post to non-foreground statusId",
                    ModelDeliveryNotification.statusId(model),
                    ModelDeliveryNotification.targetNotificationId(model, state),
                )
            }
        }

        // State-specific titles, zero-total paused text, progress specs (no terminal/paused spinner), and Cancel visibility.
        val parakeet = ModelManifest.parakeet
        assertEquals("Downloading Parakeet Ultra", ModelDeliveryNotification.contentTitle(parakeet, DownloadState.DOWNLOADING))
        assertEquals("Downloading Parakeet Ultra", ModelDeliveryNotification.contentTitle(parakeet, DownloadState.VERIFYING))
        assertEquals("Downloading Parakeet Ultra", ModelDeliveryNotification.contentTitle(parakeet, DownloadState.STAGED))
        assertEquals("Parakeet Ultra paused", ModelDeliveryNotification.contentTitle(parakeet, DownloadState.PAUSED))
        assertEquals("Parakeet Ultra ready", ModelDeliveryNotification.contentTitle(parakeet, DownloadState.READY))
        assertEquals("Parakeet Ultra download failed", ModelDeliveryNotification.contentTitle(parakeet, DownloadState.FAILED))
        assertEquals("Parakeet Ultra needs repair", ModelDeliveryNotification.contentTitle(parakeet, DownloadState.REPAIR_NEEDED))
        assertEquals("Parakeet Ultra cancelled", ModelDeliveryNotification.contentTitle(parakeet, DownloadState.CANCELLED))

        assertEquals("Download paused", ModelDeliveryNotification.contentText(0L, 0L, DownloadState.PAUSED))
        assertEquals("Not enough storage for Parakeet Ultra", ModelDeliveryNotification.contentText(0L, 100L, DownloadState.FAILED, "Not enough storage for Parakeet Ultra"))

        assertEquals(NotificationProgress(0, 0, true), ModelDeliveryNotification.progressSpec(0L, 0L, DownloadState.DOWNLOADING))
        assertEquals(NotificationProgress(100, 40, false), ModelDeliveryNotification.progressSpec(40L, 100L, DownloadState.PAUSED))
        assertEquals(NotificationProgress(0, 0, false), ModelDeliveryNotification.progressSpec(0L, 0L, DownloadState.PAUSED))
        for (terminal in listOf(DownloadState.READY, DownloadState.FAILED, DownloadState.REPAIR_NEEDED, DownloadState.CANCELLED)) {
            assertEquals(NotificationProgress(0, 0, false), ModelDeliveryNotification.progressSpec(50L, 100L, terminal))
            assertFalse("$terminal must not show Cancel action", ModelDeliveryNotification.showCancelAction(terminal))
        }
        for (cancellable in listOf(DownloadState.DOWNLOADING, DownloadState.VERIFYING, DownloadState.STAGED, DownloadState.PAUSED)) {
            assertTrue("$cancellable must keep Cancel action", ModelDeliveryNotification.showCancelAction(cancellable))
        }

        // Drift guard: notify() routes through targetNotificationId and cancels fallback foreground id on non-ongoing posts.
        val src = java.io.File("src/main/java/com/envi/wispr/models/ModelDeliveryNotification.kt").readText()
        assertTrue(src.contains("targetNotificationId(model, state)"))
        assertTrue(src.contains("if (!isOngoing(state)) manager.cancel(notificationId(model))"))
        assertFalse("legacy pausedId must be retired in favor of statusId", src.contains("fun pausedId("))
    }
}
