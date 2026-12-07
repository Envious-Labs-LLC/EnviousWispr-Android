package com.envi.wispr.paste

/** The word the notice preview shows; any learned word would read the same. */
internal const val PREVIEW_SAMPLE_WORD = "Kairav"

/**
 * What the Developer page's "Preview notices" button got back when it asked the paste service to show the
 * self-learning notice. The notice is drawn by the accessibility service, so the page can only ask.
 */
internal enum class NoticePreview(val message: String) {
    SHOWN("Opened the Added to dictionary notice for $PREVIEW_SAMPLE_WORD at the top of the screen. Switch to another app to see it there. It closes by itself, like the real one, and its Undo changes nothing in your dictionary."),
    NO_SERVICE("Turn on EnviousWispr in Accessibility to preview"),
    RECORDER_SHOWING("A dictation is in progress. Try again after it finishes."),
    REAL_NOTICE_SHOWING("A real Added to Dictionary notice is on screen. Try again after it closes."),
    NOT_SHOWN("The notice could not be shown."),
    ;

    companion object {
        /**
         * Whether to show the preview, and what came of it. The recorder wins, as it does over a real notice, so
         * a preview never covers its controls; a real notice on screen is never replaced, so a preview can never
         * take away a real Undo. [show] runs only when the preview may appear.
         */
        fun decide(
            bound: Boolean,
            hasNotice: Boolean,
            recorderShowing: Boolean,
            realNoticeShowing: Boolean,
            show: () -> Boolean,
        ): NoticePreview = when {
            !bound -> NO_SERVICE
            !hasNotice -> NOT_SHOWN
            recorderShowing -> RECORDER_SHOWING
            realNoticeShowing -> REAL_NOTICE_SHOWING
            show() -> SHOWN
            else -> NOT_SHOWN
        }
    }
}
