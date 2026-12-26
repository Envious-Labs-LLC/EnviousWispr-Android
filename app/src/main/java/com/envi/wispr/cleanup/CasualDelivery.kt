package com.envi.wispr.cleanup

/**
 * A take delivered with Casual mode on. [leftOffMark] is the full stop Casual mode removed from its end, so the next
 * take in the same place can put it back; null when the take had none to remove. A null [CasualDelivery] is Casual off.
 */
internal data class CasualDelivery(val leftOffMark: Char?) {
    companion object {
        private val NO_STOP_REQUIRED_ENDINGS = setOf(
            '.', '?', '!', ',', ';', ':', '-', '\u2013', '\u2014', '\u2026',
            '\u3002', '\u0964', '\uFF01', '\uFF1F', '\uFF0C', '\u3001', '\uFF1A', '\uFF1B',
            '\u061F', '\u060C',
            '(', '[', '{', '"', '\'', '\u201C', '\u2018',
            ')', ']', '}', '\u201D', '\u2019', '\u300D', '\u300F', '\uFF09',
        )

        /** [casualMode] turned [before] into [after]; the one thing it can remove is the final full stop. */
        fun between(before: String, after: String, casualMode: Boolean): CasualDelivery? = when {
            !casualMode -> null
            after.length < before.length -> CasualDelivery(before.trimEnd().lastOrNull())
            else -> CasualDelivery(null)
        }

        /**
         * Like [between], but also recovers the omitted full stop when Casual mode is on and an S1
         * `casual` / `semi-casual` register (`dropsFinalPeriod`) already omitted it on a complete
         * unpunctuated ending (never over `?`, `!`, `,`, `…`, spoken `period`, or non-English ordinals).
         */
        fun resolve(
            before: String,
            after: String,
            casualMode: Boolean,
            modelAlreadyDropsFinalPeriod: Boolean = false,
            spokenFinalFullStop: Boolean = false,
            languageCode: String? = null,
        ): CasualDelivery? {
            val direct = between(before, after, casualMode) ?: return null
            if (direct.leftOffMark != null || !modelAlreadyDropsFinalPeriod || spokenFinalFullStop) return direct
            val trimmed = after.trimEnd()
            val last = trimmed.lastOrNull() ?: return direct
            if (last in NO_STOP_REQUIRED_ENDINGS) return direct
            val mark = CasualEnding.defaultFullStopFor(languageCode)
            val stopped = trimmed + mark
            val stripped = CasualEnding.removingFinalFullStop(stopped, languageCode, spokenFinalFullStop = false)
            return if (stripped.length < stopped.length) CasualDelivery(mark) else direct
        }
    }
}
