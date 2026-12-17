package com.envi.wispr.asr

import com.envi.wispr.models.ModelDescriptor
import com.envi.wispr.models.ModelManifest

/**
 * The speech engines this app has (#644): the one list that says which model and recipe each one runs. [id] is stored in
 * settings and sent to `:asr`; never rename one. [historyName] is what a dictated row shows.
 */
internal enum class SpeechEngine(val id: String, val descriptor: ModelDescriptor, val recipeId: String, val historyName: String) {
    PARAKEET("parakeet", ModelManifest.parakeet, ParakeetEngine.RECIPE_ID, "Parakeet"),
    COHERE_SMALL("cohere_small", ModelManifest.cohereSmall, CohereRecipe.RECIPE_ID, "Cohere Small");

    /** The engine that can run now and the installed revision it loads. */
    data class Resolved(val engine: SpeechEngine, val descriptor: ModelDescriptor)

    companion object {
        val DEFAULT = PARAKEET

        /** Missing or unknown means the default, so an older or newer app's value never stops dictation. */
        fun of(id: String?): SpeechEngine = entries.firstOrNull { it.id == id } ?: DEFAULT

        fun ofModel(modelId: String?): SpeechEngine? = entries.firstOrNull { it.descriptor.id == modelId }

        fun ofHistoryName(name: String): SpeechEngine? = entries.firstOrNull { it.historyName == name }

        /** [chosen] when its model is usable, else the other engine's, else null. The one fallback rule (plan §3.2). */
        fun resolve(chosen: SpeechEngine, usable: (SpeechEngine) -> ModelDescriptor?): Resolved? =
            (listOf(chosen) + entries.filter { it != chosen }).firstNotNullOfOrNull { engine ->
                usable(engine)?.let { Resolved(engine, it) }
            }
    }
}
