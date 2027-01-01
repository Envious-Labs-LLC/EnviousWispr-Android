package com.envi.wispr.polish

import android.content.Context
import java.util.concurrent.ScheduledExecutorService

/**
 * The one surface `PolishService` drives for local inference (#449, #531). Three implementations: [S1GenieXRuntime]
 * and [S1PortableRuntime] for S1-mini (chosen by [S1RuntimeKind.current]), and [EgOneMnnRuntime] for EG-1 Micro. PolishService serializes every
 * call onto one worker thread.
 */
internal interface S1Runtime {
    /** Comma-separated compute units that failed to construct during the last [load]. */
    val failedComputeUnits: String
    /** True when the last [load] failed before any compute unit could be tried. */
    val initializationFailed: Boolean
    /** The compute unit actually serving, `cpu`/`gpu`, or `unloaded`. */
    val activeComputeUnit: String
    /** How the last completed [generate] ended; null until one completes. */
    val lastGeneration: GenerationEnd?

    /** Loads the model on the first unit in [computeUnits] that constructs; returns a content-free description. */
    fun load(selection: S1ModelSelection, computeUnits: List<String>): String

    /** Optionally pre-computes and snapshots the static system-prompt KV/recurrent state before the first request. */
    fun warmPrefix(systemPrompt: String, timeoutMs: Long): Boolean = false

    /** The generated text, or null when [timeoutMs] expired first (treated as a hard expiry, #75). */
    fun generate(systemPrompt: String, userPrompt: String, maxTokens: Int, timeoutMs: Long): String?

    fun close()

    companion object {
        /** [deadlines] is the caller's own deadline thread; the caller shuts it down, never the runtime. */
        fun create(kind: S1RuntimeKind, context: Context, deadlines: ScheduledExecutorService): S1Runtime = when (kind) {
            S1RuntimeKind.GENIEX -> S1GenieXRuntime(context)
            S1RuntimeKind.PORTABLE_CPU -> S1PortableRuntime(context, deadlines)
            S1RuntimeKind.MNN_CPU, S1RuntimeKind.MNN_OPENCL -> EgOneMnnRuntime(context, deadlines, kind)
        }
    }
}
