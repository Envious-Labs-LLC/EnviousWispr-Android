package com.envi.wispr.cleanup

/**
 * A take delivered with Casual mode on. [leftOffMark] is the full stop Casual mode removed from its end, so the next
 * take in the same place can put it back; null when the take had none to remove. A null [CasualDelivery] is Casual off.
 */
internal data class CasualDelivery(val leftOffMark: Char?) {
    companion object {
        /** [casualMode] turned [before] into [after]; the one thing it can remove is the final full stop. */
        fun between(before: String, after: String, casualMode: Boolean): CasualDelivery? = when {
            !casualMode -> null
            after.length < before.length -> CasualDelivery(before.trimEnd().lastOrNull())
            else -> CasualDelivery(null)
        }
    }
}
