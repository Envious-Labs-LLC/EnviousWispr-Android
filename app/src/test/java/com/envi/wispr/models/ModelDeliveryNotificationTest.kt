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
}
