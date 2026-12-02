package com.envi.wispr.ui

import com.envi.wispr.history.HistoryRow
import com.envi.wispr.insertion.ClipboardInsertionPolicy
import com.envi.wispr.paste.DictationTargetPin
import com.envi.wispr.paste.InsertionHandoff
import com.envi.wispr.paste.PasteAccessibilityService

/**
 * The five doors the session owner uses into the accessibility service (#186): the members of
 * [PasteAccessibilityService]'s companion it calls, and nothing else. A JVM test fakes this.
 */
internal interface InsertionGateway {
    fun pinTargetForDictation(): DictationTargetPin
    fun pinnedFieldId(): String?
    fun releasePinnedTarget()
    /** [acceptedAtMs] is the take's acceptance on `elapsedRealtime`, for its end-to-end time (#378 D8); 0 is unknown. */
    fun pasteWhenTargetReturns(row: HistoryRow, text: String, policy: ClipboardInsertionPolicy, takeId: String, acceptedAtMs: Long): InsertionHandoff

    /** `PasteAccessibilityService.isBound.value`: liveness, never the setting string. */
    fun isBound(): Boolean
}

/** Production: every call delegates to the [PasteAccessibilityService] companion. */
internal object AccessibilityInsertionGateway : InsertionGateway {
    override fun pinTargetForDictation(): DictationTargetPin = PasteAccessibilityService.pinTargetForDictation()
    override fun pinnedFieldId(): String? = PasteAccessibilityService.pinnedFieldId()
    override fun releasePinnedTarget() = PasteAccessibilityService.releasePinnedTarget()
    override fun pasteWhenTargetReturns(row: HistoryRow, text: String, policy: ClipboardInsertionPolicy, takeId: String, acceptedAtMs: Long): InsertionHandoff =
        PasteAccessibilityService.pasteWhenTargetReturns(row, text, policy = policy, takeId = takeId, acceptedAtMs = acceptedAtMs).also { handoff ->
            // The final handoff is the one owner of admission refusals, whichever layer refused (service or runner).
            if (com.envi.wispr.BuildConfig.DICTIONARY_LEARNING_AVAILABLE && handoff != InsertionHandoff.SCHEDULED) {
                com.envi.wispr.debug.DebugLogger.log("DictionaryEdit", "Not watching: check=insertion_handoff_refused handoff=${handoff.name}", takeId)
            }
        }
    override fun isBound(): Boolean = PasteAccessibilityService.isBound.value
}
