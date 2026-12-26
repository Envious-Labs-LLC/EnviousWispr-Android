package com.envi.wispr.ui

import com.envi.wispr.paste.AutoPasteAvailability
import com.envi.wispr.polish.PolishFailureNotice
import com.envi.wispr.shortcuts.DictationSurfaceState

/**
 * The Android calls the session owner makes, one method each, implemented by [DictationSessionService]
 * (#186). Every method is one or two lines of Android with no decision in it; the coordinator decides,
 * the host acts. A JVM test fakes this so the coordinator runs without a `Service`.
 */
internal interface SessionHost {
    /** The actual foreground outcome; processing refusal may continue the recorded take degraded. */
    fun promoteToForeground(processing: Boolean): ForegroundPromotion

    /** Notification only, while capture is still closing. */
    fun updateProcessingNotification()

    /** `DictationSurfaceState.update(context, phase)`: the tile and the notification read it. */
    fun updateSurfacePhase(phase: DictationSurfaceState.Phase)

    fun beginRecordingFeedback(takeId: String)
    fun prepareRecordingSound(takeId: String, pairing: com.envi.wispr.audio.RecordingSoundPairing, volume: com.envi.wispr.audio.RecordingSoundVolume, onReady: () -> Unit)
    fun playRecordingSound(takeId: String, pairing: com.envi.wispr.audio.RecordingSoundPairing, moment: com.envi.wispr.audio.RecordingSoundMoment): Boolean
    fun finishRecordingFeedback(takeId: String)

    fun vibrate(cue: HapticCue)

    /**
     * Two toasts, not one, because today's four toast sites use two contexts: the Service for the polish
     * notice, the fallback line and the error line, and `applicationContext` for a line said after the
     * recorder has gone (Codex review G1, 2026-09-20).
     */
    fun toastFromService(line: String)

    fun toastFromApplication(line: String)

    fun showPolishNotice(notice: PolishFailureNotice)

    /** Silent notification carrying the full earbud-refusal reason and a tap path to Microphone settings (#656). */
    fun showEarbudRefusalNotice(notice: EarbudRefusalNotice): EarbudGuidanceNoticeResult =
        EarbudGuidanceNoticeResult.NOTIFICATIONS_OFF

    /** @return whether the words reached the clipboard. */
    fun copyToClipboard(text: String): Boolean

    /** The permission fact plus the paste service's liveness, read only at a start or a fallback. */
    fun autoPasteAvailability(): AutoPasteAvailability

    /** `stopForeground(STOP_FOREGROUND_REMOVE)` then dismiss the notification. */
    fun removeForegroundAndDismiss()

    /**
     * #37 "Unload model after": the take's own speech bind succeeded ([speechModelTakeStarted]), its transcript arrived
     * with text ([speechModelUsed]), and it ended by any path ([speechModelTakeEnded]). The application's
     * `SpeechModelKeepAlive` decides; the host only forwards, with the take's id.
     */
    fun speechModelTakeStarted(takeId: String)
    fun speechModelUsed(takeId: String)
    fun speechModelTakeEnded(takeId: String)

    /** #621, #639: a take with Memory saver on lets the speech hold go before local polish loads. */
    fun speechModelReleaseForLocalPolish(takeId: String)

    /**
     * #563: marks [takeId] as an eligible external take BEFORE `finalizer.deliver()`, so `OnboardingSettlement`
     * can complete setup once its insertion actually lands (`COMMITTED` or `PASTED`). Non-blocking.
     */
    fun registerSettlementCandidate(takeId: String)

    /**
     * #560, #563: forwards a take's terminal delivery outcome (wordless ending, non-SCHEDULED fallback, or
     * pre-handoff teardown) to the application-owned `TakeDeliveryObserver`. Non-blocking and limb-safe.
     */
    fun onTakeDeliveryTerminal(takeId: String, result: String)

    /** `stopSelf()`. Separate from [removeForegroundAndDismiss] because the owner resets state between them. */
    fun stopSelfNow()

    /** The Service's one `Handler(Looper.getMainLooper())`: FIFO on the main looper. */
    fun postToMain(runnable: Runnable)
    /**
     * Run [runnable] on the main thread after [delayMs], unless [cancelMainDelayed] removes it first. The
     * owner's only timer, armed for exactly as long as a take's binding is up (#115; RULE: no-idle-cost).
     */
    fun postToMainDelayed(delayMs: Long, runnable: Runnable)
    fun cancelMainDelayed(runnable: Runnable)

    fun onMainThread(): Boolean

    /** `SystemClock.elapsedRealtime()`. */
    fun elapsedRealtimeMs(): Long
}
