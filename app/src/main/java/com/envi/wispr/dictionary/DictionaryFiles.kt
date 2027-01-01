package com.envi.wispr.dictionary

import android.content.Context
import com.envi.wispr.models.ModelDescriptor
import com.envi.wispr.models.ModelManifest
import com.envi.wispr.models.ModelStorage
import com.envi.wispr.models.ModelSwapGate
import java.io.File

/**
 * #574: where the self-learning files live once the shared installer has admitted them (Play route plan 3a-6), and which
 * of them a route needs. Readiness requires verified files; the engine opens the paths only after
 * consent verified them.
 */
internal object DictionaryFiles {
    private fun file(context: Context, model: ModelDescriptor, name: String): File =
        File(ModelStorage.directory(context, model), name)

    fun editModel(context: Context) = file(context, ModelManifest.dictionaryLearning, "edit-judge-recovered-fp16-storage.onnx")
    fun tokenizer(context: Context) = file(context, ModelManifest.dictionaryLearning, "tokenizer.json")
    fun s1Adapter(context: Context) = file(context, ModelManifest.dictionaryCheckS1, "s1c-d5-f16.gguf")
    fun s1Prefix(context: Context) = file(context, ModelManifest.dictionaryCheckS1, "dictionary-prefix.bin")
    fun microAdapter(context: Context) = file(context, ModelManifest.dictionaryCheckMicro, "lora.mnn")

    /** Learning from edits needs only the edit judge and its tokenizer. */
    fun learningReady(context: Context): Boolean = ModelStorage.isReady(context, ModelManifest.dictionaryLearning)

    // The capped split adapter re-exported against 1.1 is identical after normalizing the converter UUID.
    // Scores depend on the base. The original 1.0 cutoff remains in effect until the verified swap.
    fun microCutoff(base: ModelDescriptor): Double? {
        if (ModelManifest.dictionaryCheckMicro.pinnedRevision != "d370abf6eb9edd40bbab244620edc27025985be9") return null
        return when (base.pinnedRevision) {
            "eg1-micro-1.0-g3d-mnn-b32" -> 0.8840
            // Strictest 1.1 cutoff retaining the 83.08% reference recall on the 3,303 tune rows.
            "eg1-micro-1.1-j3q-mnn-b32" -> 0.928408801
            else -> null
        }
    }

    /** The S1 prefix is usable only with the original runtime and prompt. */
    const val S1_PREFIX_LLAMA_PIN = "ca3d5a3e10d53f7ea672cb9b6178faca3e2807bc"
    const val S1_PREFIX_PROMPT_SHA256 = "cb144f720865b1f372b591dc2ce7c3df81290591dd36c51d1dbd9a75f8f5d927"

    /** The installed base for both the missing-file notice and the checker. */
    fun installedBase(context: Context, route: String): ModelDescriptor? =
        when {
            route != ROUTE_MICRO -> ModelManifest.s1.takeIf { ModelStorage.isReady(context, it) }
            // Consent is invalidated just before the rename. A check for the new generation must
            // wait for that writer's monitor, even when the old installation was already verified.
            !ModelSwapGate.main.open -> ModelStorage.usable(context, ModelManifest.eg1Micro)
            else -> ModelStorage.installed(context, ModelManifest.eg1Micro)
        }

    fun useFilesReady(context: Context, route: String, base: ModelDescriptor? = installedBase(context, route)): Boolean =
        base != null && when (route) {
            ROUTE_MICRO -> microCutoff(base) != null && ModelStorage.isReady(context, ModelManifest.dictionaryCheckMicro)
            else -> DictionaryUseJudge.baseFile(context) != null && ModelStorage.isReady(context, ModelManifest.dictionaryCheckS1)
        }

    /** The descriptors the Dictionary switch downloads for [route] (bases are offered separately, never queued here). */
    fun downloadsFor(route: String) = listOf(
        ModelManifest.dictionaryLearning,
        if (route == ROUTE_MICRO) ModelManifest.dictionaryCheckMicro else ModelManifest.dictionaryCheckS1,
    )
}
