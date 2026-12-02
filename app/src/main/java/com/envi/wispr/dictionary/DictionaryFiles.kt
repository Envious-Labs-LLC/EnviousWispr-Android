package com.envi.wispr.dictionary

import android.content.Context
import com.envi.wispr.models.ModelManifest
import com.envi.wispr.models.ModelStorage
import java.io.File

/**
 * #574: where the self-learning files live once the shared installer has admitted them (Play route plan 3a-6), and which
 * of them a route needs. Readiness hashes every file through [ModelStorage.isReady]; the engine opens the paths only after
 * consent verified them.
 */
internal object DictionaryFiles {
    private fun file(context: Context, model: com.envi.wispr.models.ModelDescriptor, name: String): File =
        File(ModelStorage.directory(context, model), name)

    fun editModel(context: Context) = file(context, ModelManifest.dictionaryLearning, "edit-judge-recovered-fp16-storage.onnx")
    fun tokenizer(context: Context) = file(context, ModelManifest.dictionaryLearning, "tokenizer.json")
    fun s1Adapter(context: Context) = file(context, ModelManifest.dictionaryCheckS1, "s1c-d5-f16.gguf")
    fun s1Prefix(context: Context) = file(context, ModelManifest.dictionaryCheckS1, "dictionary-prefix.bin")
    fun microAdapter(context: Context) = file(context, ModelManifest.dictionaryCheckMicro, "lora.mnn")

    /** Learning from edits needs only the edit judge and its tokenizer. */
    fun learningReady(context: Context): Boolean = ModelStorage.isReady(context, ModelManifest.dictionaryLearning)

    /**
     * Compatibility contracts (Play route D5, review r1 #12). The Micro add-on was exported against this EG-1 Micro
     * revision; a different pinned base makes Micro later use abstain until a matching add-on ships. The S1 saved prefix
     * was generated from the S1 base `DictionaryUseJudge` pins, this prompt head and this llama.cpp pin; on mismatch the
     * judge decodes without the prefix. `DictionaryCompatibilityTest` fails when any of them moves.
     */
    const val MICRO_ADDON_BASE_REVISION = "eg1-micro-1.0-g3d-mnn-b32"
    const val S1_PREFIX_LLAMA_PIN = "ca3d5a3e10d53f7ea672cb9b6178faca3e2807bc"
    const val S1_PREFIX_PROMPT_SHA256 = "cb144f720865b1f372b591dc2ce7c3df81290591dd36c51d1dbd9a75f8f5d927"

    /** Files and base a route's later-use check needs, without the EG-1 Micro private cache. */
    fun useFilesReady(context: Context, route: String): Boolean = when (route) {
        ROUTE_MICRO -> ModelManifest.eg1Micro.pinnedRevision == MICRO_ADDON_BASE_REVISION &&
            ModelStorage.isReady(context, ModelManifest.eg1Micro) && ModelStorage.isReady(context, ModelManifest.dictionaryCheckMicro)
        else -> DictionaryUseJudge.baseFile(context) != null && ModelStorage.isReady(context, ModelManifest.s1) &&
            ModelStorage.isReady(context, ModelManifest.dictionaryCheckS1)
    }

    /** The descriptors the Dictionary switch downloads for [route] (bases are offered separately, never queued here). */
    fun downloadsFor(route: String) = listOf(
        ModelManifest.dictionaryLearning,
        if (route == ROUTE_MICRO) ModelManifest.dictionaryCheckMicro else ModelManifest.dictionaryCheckS1,
    )
}
