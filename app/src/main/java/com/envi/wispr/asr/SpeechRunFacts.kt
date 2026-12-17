package com.envi.wispr.asr

/**
 * How one request was served (#644): which model ran, whether it was already open, why it was not the one asked for, and where the
 * time went. Closed tokens and numbers only, because these reach telemetry; null means not measured.
 */
internal data class SpeechRunFacts(
    val modelId: String?,
    val start: Start?,
    val fallback: Fallback?,
    val loadMs: Long?,
    val decodeMs: Long? = null,
    val repeatStops: Int? = null,
    val limitHits: Int? = null,
) {
    /** [WARM] had served an earlier request; [COLD] opened for this one; [SWITCHED] also had to free the other engine first. */
    enum class Start(val wire: String) { WARM("warm"), COLD("cold"), SWITCHED("switched") }
    enum class Fallback(val wire: String) { NOT_INSTALLED("not_installed"), OPEN_FAILED("open_failed") }

    companion object {
        val NONE = SpeechRunFacts(null, null, null, null)

        /** From the callback's primitives; anything outside the closed sets is dropped, never passed on. */
        fun of(modelId: String?, start: String?, fallback: String?, loadMs: Long, decodeMs: Long = -1, repeatStops: Int? = null, limitHits: Int? = null) =
            SpeechRunFacts(
                modelId = SpeechEngine.ofModel(modelId)?.descriptor?.id,
                start = Start.entries.firstOrNull { it.wire == start },
                fallback = Fallback.entries.firstOrNull { it.wire == fallback },
                loadMs = loadMs.takeIf { it >= 0 },
                decodeMs = decodeMs.takeIf { it >= 0 },
                repeatStops = repeatStops?.takeIf { it >= 0 },
                limitHits = limitHits?.takeIf { it >= 0 },
            )
    }
}
