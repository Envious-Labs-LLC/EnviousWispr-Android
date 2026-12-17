package com.envi.wispr.asr

/** What one decode answered, whichever engine ran. Counts only beside the text, so a log or a telemetry row can carry them. */
internal interface SpeechDecoding {
    val text: String
    /** Parts the audio was decoded in. */
    val windows: Int
    val repairs: Int
    /** Parts ended early because the model was repeating itself. */
    val repeatStops: Int get() = 0
    /** Parts that reached the model's output limit. */
    val limitHits: Int get() = 0
}

/** One open speech engine, owned and closed by `AsrService`'s worker (#644). */
internal interface SpeechRecognizer : AutoCloseable {
    fun transcribe(source: FloatSampleSource, cancellation: AsrCancellation, observer: AsrObserver = AsrObserver.NONE): SpeechDecoding
}
