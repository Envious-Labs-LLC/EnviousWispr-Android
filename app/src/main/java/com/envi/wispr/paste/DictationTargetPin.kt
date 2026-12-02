package com.envi.wispr.paste

/**
 * What happened when a dictation tried to pin the editor it was started from.
 *
 * Five values, not the Boolean this replaced, because `false` folded three different situations
 * into the one for which having no target is the design. The tile, the app's microphone button and
 * the side button pressed outside an editor all fail to pin against a live service, and for all of
 * them the clipboard is the destination the product intends (onboarding practice is not among them:
 * its box is admitted through `OwnFieldAdmission` and pins like any other app's field). A side button
 * pressed INSIDE an editor while the service is dead fails to pin for a completely different
 * reason, which is issue #16; and a dictation started on top of one still being inserted fails for
 * a third, where the words at risk are the new ones.
 *
 * The members are produced by `EditorTargetTracker.pinTarget` and its wrapper, one per exit,
 * so a new way to decline has to name itself rather than inherit the ordinary case.
 */
internal enum class DictationTargetPin {
    /** An editor was pinned. Insertion has somewhere to go. */
    PINNED,

    /** The service answered and there was no editor to pin. The designed clipboard case. */
    NO_TARGET,

    /** A previous insertion is still pending, so this dictation could not take the path. */
    INSERTION_BUSY,

    /** No service instance was bound when the dictation started. */
    SERVICE_NOT_RUNNING,

    /** The service was bound but its main thread did not answer within the handoff deadline. */
    SERVICE_DID_NOT_ANSWER,
}

/** A take's late pin (#589): the editor pinned when its focus returned, with its view id read at that moment. */
internal data class LatePin(val fieldId: String?)

/** Reconciles what the START of a dictation saw with what INSERTION found. */
internal object InsertionJudgement {
    /**
     * A take that started unpinned and pinned its editor when focus returned (#589, Telegram) is judged like one pinned
     * at the start: finding no pin at delivery means the service was replaced meanwhile, issue #16, never the designed
     * no-field case (Codex review m5). [latePinned] is recorded in the service's companion, which outlives an instance.
     */
    fun afterLatePin(latePinned: Boolean, handoff: InsertionHandoff): InsertionHandoff =
        if (latePinned && handoff == InsertionHandoff.NO_PINNED_TARGET) InsertionHandoff.SERVICE_NOT_RUNNING else handoff

    /**
     * The handoff this dictation must be judged by, which is not always the one insertion returned.
     *
     * [InsertionHandoff.NO_PINNED_TARGET] answers two different questions with one word, and only
     * the start of the dictation can tell them apart. Android rebinds an accessibility service on
     * its own schedule, so the service can be dead when the pin is attempted and alive again by the
     * time the transcript is ready. Insertion then finds a live service and a missing pin, reports
     * the designed case, and the announcement is suppressed on the exact failure issue #16 exists
     * to end. The same reclassification arrives from the other direction when the service is
     * replaced mid-dictation: the pin succeeded, teardown cleared it, and the replacement knows
     * nothing about it.
     *
     * Whatever the start observed outranks the state insertion happened to find, so both windows
     * close. The one case left alone is the one where the service was alive at the start and said
     * there was nothing to pin.
     */
    fun handoffToJudge(
        startPin: DictationTargetPin,
        insertionHandoff: InsertionHandoff,
    ): InsertionHandoff {
        if (insertionHandoff != InsertionHandoff.NO_PINNED_TARGET) return insertionHandoff
        return when (startPin) {
            // The service answered and there was genuinely nothing to pin. Four of the five entry
            // points land here on every ordinary dictation.
            DictationTargetPin.NO_TARGET -> InsertionHandoff.NO_PINNED_TARGET
            // A target existed at the start and is gone now. `pinnedTarget` is cleared only by the
            // service's own teardown between those two moments, so the service was replaced while
            // the user was speaking. That is issue #16's acceptance case.
            DictationTargetPin.PINNED -> InsertionHandoff.SERVICE_NOT_RUNNING
            DictationTargetPin.SERVICE_NOT_RUNNING -> InsertionHandoff.SERVICE_NOT_RUNNING
            DictationTargetPin.SERVICE_DID_NOT_ANSWER -> InsertionHandoff.SERVICE_DID_NOT_ANSWER
            // Back to back dictation. The first insertion held the path when this one started, and
            // if it finishes before this transcript is ready, insertion finds a free service and no
            // pin and reports the designed case. The words of the SECOND dictation are the ones
            // that then went nowhere in silence.
            DictationTargetPin.INSERTION_BUSY -> InsertionHandoff.INSERTION_ALREADY_PENDING
        }
    }
}
