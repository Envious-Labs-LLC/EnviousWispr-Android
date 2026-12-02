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
    /** This take's editor pinned late, when focus returned, with its field id (#589); a read, never a reset. */
    fun latePin(): com.envi.wispr.paste.LatePin? = null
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
    override fun latePin(): com.envi.wispr.paste.LatePin? = PasteAccessibilityService.latePin()
    override fun pasteWhenTargetReturns(row: HistoryRow, text: String, policy: ClipboardInsertionPolicy, takeId: String, acceptedAtMs: Long): InsertionHandoff =
        PasteAccessibilityService.pasteWhenTargetReturns(row, text, policy = policy, takeId = takeId, acceptedAtMs = acceptedAtMs)
    override fun isBound(): Boolean = PasteAccessibilityService.isBound.value
}
