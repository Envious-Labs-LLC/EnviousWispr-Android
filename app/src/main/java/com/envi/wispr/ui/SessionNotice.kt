package com.envi.wispr.ui

import com.envi.wispr.audio.AudioCaptureService
import com.envi.wispr.audio.RecordingLimits
import com.envi.wispr.polish.PolishFailureNotice
import com.envi.wispr.polish.PolishPublicationFacts
import com.envi.wispr.telemetry.AnalyticsEvent
import com.envi.wispr.telemetry.Telemetry
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** When a session notice is said: while the recorder may still be up, or after it has gone (#256). */
internal enum class NoticeTiming { WHILE_RECORDING, AFTER_RECORDER }

/**
 * The session's recorder notices, one member per sentence (#256). [SessionNoticePresenter] picks where each is said,
 * and decides whether a once-per-take line is due (#309); the session owner decides the rest at its own transitions.
 * The two earbud sentences stay owned by [CaptureNotices].
 */
internal enum class SessionNotice(val line: String, val timing: NoticeTiming) {
    /** Shown after the cap has stopped a take. The recorder is already gone by then. */
    DURATION_REACHED(
        "Reached the ${RecordingLimits.MAX_DURATION_MINUTES} minute limit. " +
            "Working on what you said.",
        NoticeTiming.AFTER_RECORDER,
    ),
    EARBUDS_SILENT(CaptureNotices.EARBUDS_SILENT, NoticeTiming.WHILE_RECORDING),

    /**
     * macOS's own sentence for this state, reused rather than reinvented. Android writing its own
     * words for a state macOS has already worded is how the two products drift apart.
     */
    SILENCE_UNAVAILABLE("Auto-stop on silence is unavailable right now", NoticeTiming.WHILE_RECORDING),

    /**
     * Shown on the recorder in the last minute of a take, so the user can finish the sentence
     * they are in rather than discover the cap by losing the end of it.
     */
    /**
     * A start refused while a model update is applied (#108): dictation pauses for those few seconds. It names no
     * model because the one applying may be the speech or the polish model.
     */
    MODEL_UPDATING("A model is updating. Try again in a moment.", NoticeTiming.AFTER_RECORDER),

    DURATION_WARNING(
        "Recording stops in under a minute " +
            "(${RecordingLimits.MAX_DURATION_MINUTES} minute limit)",
        NoticeTiming.WHILE_RECORDING,
    ),
}

/**
 * Says one session notice wherever the user can actually see it (#256), built by the Service and the rig from
 * the same collaborators they give the session owner.
 *
 * The floating recorder exists only while the accessibility service is bound. In clipboard-only mode there
 * is no recorder at all, so a while-recording sentence has to arrive as a toast instead; after the recorder
 * has gone, a toast is the only surface left. Making that decision in one place is what stops the next
 * message being announced on a surface that is not there.
 *
 * It also holds the take's once-per-take lines (#309): the owner asks on main at the moment a fact arrives and keeps
 * the state checks it owns; this class remembers what was already said. It is built per Service and one owner admits
 * one take; [beginTake] clears the latches all the same, where the owner starts capture.
 */
internal class SessionNoticePresenter(
    private val surface: RecorderSurface,
    private val insertion: InsertionGateway,
    private val host: SessionHost,
    private val scope: CoroutineScope,
    private val mainDispatcher: CoroutineDispatcher,
    private val log: SessionLog,
    private val capture: (AnalyticsEvent) -> Unit = Telemetry::capture,
) {
    @Volatile private var silenceNoticeShown = false
    /** One warning per take, latched so the last minute is not announced ten times a second. */
    @Volatile private var durationWarningShown = false

    /** A new take: nothing has been said yet. */
    fun beginTake() {
        silenceNoticeShown = false
        durationWarningShown = false
    }

    /** The take proceeds on earbuds that sent nothing. The owner asks once, at live. */
    fun sayEarbudsSilent() {
        say(SessionNotice.EARBUDS_SILENT)
    }

    /**
     * Once, and only when auto-stop never became available for a take the user had it on for (the owner checks the
     * setting and that the take is recording). Losing the detector after it was already working leaves a correct
     * recording, and a message several seconds into one is an interruption for nothing.
     */
    fun saySilenceUnavailableIfDue(status: Int) {
        if (silenceNoticeShown) return
        if (status != AudioCaptureService.SILENCE_STATUS_UNAVAILABLE) return
        silenceNoticeShown = true
        say(SessionNotice.SILENCE_UNAVAILABLE)
    }

    /**
     * Once, in the last minute of a take, that the cap is about to stop it. The moment comes from `RecordingLimits`,
     * the same object the capture process stops the take with; both processes compile the same constant, so it is
     * never asked for over the binder (issue #115).
     */
    fun sayDurationWarningIfDue(elapsedMs: Long) {
        if (durationWarningShown || elapsedMs < RecordingLimits.WARNING_AT_MS) return
        durationWarningShown = true
        log.log("Duration warning shown at ${elapsedMs}ms")
        say(SessionNotice.DURATION_WARNING)
    }

    fun say(notice: SessionNotice) {
        if (notice.timing == NoticeTiming.WHILE_RECORDING && insertion.isBound()) {
            surface.showNotice(notice.line)
        } else {
            scope.launch(mainDispatcher) {
                runCatching {
                    host.toastFromApplication(notice.line)
                }
            }
        }
    }

    /**
     * A polish that did not do its job (#77, #293): the toast line, then the silent notification that carries the
     * full reason, both on main. The owner posts it before its continuation starts, so it precedes the delivery.
     */
    fun sayPolishFailure(notice: PolishFailureNotice) {
        host.postToMain {
            host.toastFromService(notice.toastLine)
            host.showPolishNotice(notice)
        }
    }

    /**
     * The publication's polish notice, if its facts carry one (#329): logged by failure name, then said as
     * [sayPolishFailure]. The owner calls this once per publication, before its continuation starts.
     */
    fun sayPolishFailureIfAny(facts: PolishPublicationFacts) {
        val notice = facts.notice ?: return
        log.log("Polish notice shown: ${facts.failure}")
        sayPolishFailure(notice)
    }

    /** A take's failure sentence (#293), from [TakeNotices]; a toast on main, since the recorder is going away. */
    fun sayFailure(line: String) {
        host.postToMain { host.toastFromService(line) }
    }

    /** A cross-engine speech fallback notice (#709 W2-02): calm toast on main, never interrupting capture. */
    fun saySpeechFallback(line: String, shouldShow: () -> Boolean = { true }) {
        if (host.onMainThread()) {
            if (shouldShow()) runCatching { host.toastFromApplication(line) }
        } else {
            host.postToMain {
                if (shouldShow()) runCatching { host.toastFromApplication(line) }
            }
        }
    }

    /**
     * A refused earbud start (#656): cause-specific toast, silent notification to Microphone settings, and
     * closed-enum reach telemetry, isolated so a failure on one surface never skips the others.
     */
    fun sayEarbudRefusal(takeId: String, notice: EarbudRefusalNotice) {
        host.postToMain {
            runCatching { host.toastFromService(notice.toastLine) }
            val result = runCatching { host.showEarbudRefusalNotice(notice) }
                .getOrDefault(EarbudGuidanceNoticeResult.POST_FAILED)
            if (takeId.isNotBlank()) {
                runCatching { capture(AnalyticsEvent.EarbudGuidanceShown(takeId, notice.cause, result)) }
            }
        }
    }
}
