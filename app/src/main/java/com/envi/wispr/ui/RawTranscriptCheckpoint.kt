package com.envi.wispr.ui

import com.envi.wispr.history.HistoryWriteQueue
import com.envi.wispr.history.TranscriptEntity
import com.envi.wispr.history.WriteKind
import com.envi.wispr.polish.PolishEngineLabels

/**
 * CR-P1-4b: persists raw ASR words into `originalText` on the take's existing History row before polish runs,
 * leaving `finalText` blank so a later `RescuedWords` finished transcript always upgrades the row on recovery,
 * while `HistoryRecoveryCoordinator` promotes `originalText` into `finalText` when no finished rescue exists.
 */
internal fun checkpointRawTranscript(
    writes: HistoryWriteQueue,
    history: TakeHistory,
    rawText: String,
    speechEngine: String,
    durationMs: Long,
    captureDevice: String,
) {
    writes.enqueue("raw transcript checkpoint", WriteKind.ORDINARY) { repository ->
        val id = history.resolvedId()
        if (id > 0L) {
            repository.finalize(
                id = id,
                originalText = rawText,
                finalText = "",
                speechEngine = speechEngine,
                polishEngine = PolishEngineLabels.NOT_RECORDED,
                polishLatencyMs = 0L,
                insertionResult = "pending",
                durationMs = durationMs,
                polishReason = "",
                polishStatus = 0,
                polishContext = "",
                captureDevice = captureDevice,
                status = TranscriptEntity.STATUS_PROCESSING,
            )
        }
    }
}
