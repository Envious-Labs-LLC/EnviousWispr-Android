package com.envi.wispr.ui

/**
 * The words the session owner says about the microphone, never from the display label and never from
 * the app's own device list. Which start failure gets which sentence is `TakeNotices.startFailureReason`
 * plus `TakeNotices.line` (issue #176): the code decides the ending, the ending decides the words.
 */
internal object CaptureNotices {
    /** macOS `Recording failure` copy, verbatim from the catalog. */
    const val NO_MICROPHONE = "No microphone found. Please connect one."

    /** Today's line for every other start failure, unchanged. */
    const val START_FAILED = "Microphone capture could not start safely"

    /** The earbuds are connected, the link never delivered sound after one reset, and the take proceeds on them anyway. */
    const val EARBUDS_SILENT = "Earbuds are not sending sound."

    /** The earbuds are connected and only the phone would have recorded; by rule the take does not start. */
    const val EARBUDS_UNUSABLE = "Earbuds could not be used."
}
