package com.envi.wispr.asr

import com.envi.wispr.models.ModelDescriptor

/**
 * Native-worker-only speech engine resolution, single-switch verification handoff, and current refusal facts (#644).
 * Never blacklists an engine across takes on transient `OPEN_FAILED` or pre-download `NOT_INSTALLED`.
 */
internal class SpeechEngineOpener<R : Any>(
    private val usable: (SpeechEngine) -> ModelDescriptor?,
    private val openRecognizer: (SpeechEngine, ModelDescriptor) -> R,
    private val elapsedMs: () -> Long,
    private val onNotInstalled: (SpeechEngine) -> Unit = {},
    private val onOpenFailed: (SpeechEngine, Throwable) -> Unit = { _, _ -> },
) {
    internal class Opened<R : Any>(
        val engine: SpeechEngine,
        val recognizer: R,
        val descriptor: ModelDescriptor,
        val loadMs: Long,
        val switched: Boolean,
    )

    private val refused = HashMap<SpeechEngine, SpeechRunFacts.Fallback>()
    private var verified: Pair<SpeechEngine, ModelDescriptor>? = null
    private var lastFreed: SpeechEngine? = null

    fun noteFreed(engine: SpeechEngine) {
        lastFreed = engine
    }

    fun fallbackFor(chosen: SpeechEngine?): SpeechRunFacts.Fallback? = chosen?.let { refused[it] }

    /** Keeps [loaded] when it already matches [chosen] or when [chosen] is not currently usable on disk. */
    fun fits(loaded: SpeechEngine, chosen: SpeechEngine): Boolean = loaded == chosen || !canRun(chosen)

    fun canRun(engine: SpeechEngine): Boolean {
        verified = null
        val descriptor = usable(engine)
        if (descriptor == null) {
            refused[engine] = SpeechRunFacts.Fallback.NOT_INSTALLED
            return false
        }
        refused.remove(engine)
        verified = engine to descriptor
        return true
    }

    /**
     * Opens [chosen], or the other engine when [chosen] is not installed or fails to open.
     * Records only this attempt's refusal reasons for callback telemetry without memoizing blacklists across takes.
     */
    fun openEngine(chosen: SpeechEngine): Opened<R>? {
        val switched = lastFreed != null
        lastFreed = null
        val failed = HashMap<SpeechEngine, SpeechRunFacts.Fallback>()
        for (engine in listOf(chosen) + SpeechEngine.entries.filter { it != chosen }) {
            val opened = open(engine, failed, switched)
            if (opened != null) {
                refused.clear()
                refused.putAll(failed)
                return opened
            }
        }
        refused.clear()
        refused.putAll(failed)
        return null
    }

    private fun open(
        engine: SpeechEngine,
        failed: MutableMap<SpeechEngine, SpeechRunFacts.Fallback>,
        switched: Boolean,
    ): Opened<R>? {
        return try {
            val t0 = elapsedMs()
            val descriptor = verified?.takeIf { it.first == engine }?.second ?: usable(engine)
            verified = null
            if (descriptor == null) {
                onNotInstalled(engine)
                failed[engine] = SpeechRunFacts.Fallback.NOT_INSTALLED
                return null
            }
            val recognizer = openRecognizer(engine, descriptor)
            val loadMs = elapsedMs() - t0
            Opened(engine, recognizer, descriptor, loadMs, switched)
        } catch (cleanup: AsrCleanupFailure) {
            throw cleanup
        } catch (e: Throwable) {
            onOpenFailed(engine, e)
            failed[engine] = SpeechRunFacts.Fallback.OPEN_FAILED
            null
        }
    }
}
