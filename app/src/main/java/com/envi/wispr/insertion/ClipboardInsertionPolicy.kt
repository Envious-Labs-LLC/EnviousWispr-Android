package com.envi.wispr.insertion

import com.envi.wispr.cleanup.CasualDelivery

/** Clipboard and editor behavior frozen for one dictation. */
internal data class ClipboardInsertionPolicy(
    val autoCopyToClipboard: Boolean = true,
    val restoreClipboardAfterPaste: Boolean = true,
    val smartInsertion: Boolean = true,
    val snippetWordSpacing: Boolean? = null,
    /** Set per take, like [snippetWordSpacing]; null is Casual mode off. */
    val casual: CasualDelivery? = null,
)
