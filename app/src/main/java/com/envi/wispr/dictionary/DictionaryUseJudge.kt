package com.envi.wispr.dictionary

import android.content.Context
import com.envi.wispr.BuildConfig
import com.envi.wispr.llama.S1Native
import com.envi.wispr.models.ModelManifest
import com.envi.wispr.models.ModelStorage
import java.io.File

/** One decision on a fresh native context. The caller supplies deadline and process isolation. */
internal object DictionaryUseJudge {
    // The adapter and saved prefix were trained against these exact weights.
    private const val BASE_SHA256 = "3b41ebe2502cbd03e811d5d16b022f5ab551eda58d62597d152f89535003c634"

    fun baseFile(context: Context): File? {
        val model = ModelManifest.s1
        val entry = model.files.singleOrNull()?.takeIf { it.sha256 == BASE_SHA256 } ?: return null
        return File(ModelStorage.directory(context, model), entry.name)
    }

    // #574 Phase A lab arm only (warmUse): the base loaded ahead of the next decision, released by that decision.
    @Volatile private var warmedBase: String? = null

    /** Lab timing arm: load the base now; the next [decide] reuses it and still unloads afterwards. */
    fun warm(context: Context): Boolean {
        val base = baseFile(context) ?: return false
        if (warmedBase == base.path) return true
        DictionaryStageClock.mark("warm_begin")
        if (S1Native.initialize(context.applicationInfo.nativeLibraryDir).startsWith("ERROR:")) return false
        val loaded = !S1Native.loadDictionaryBase(base.path).startsWith("ERROR:")
        warmedBase = base.path.takeIf { loaded }
        DictionaryStageClock.mark("warm_end", "loaded=$loaded")
        return loaded
    }

    fun decide(context: Context, assets: File, word: String, original: String, rewritten: String): Boolean? {
        val base = baseFile(context) ?: return null
        val prefix = QualificationDictionaryAsset.USE_PREFIX
            .takeIf { it.matches(assets) }?.let { File(assets, it.filename) }
        DictionaryStageClock.mark("use_verified")
        val score = try {
            if (warmedBase != base.path) {
                if (S1Native.initialize(context.applicationInfo.nativeLibraryDir).startsWith("ERROR:")) return null
                DictionaryStageClock.mark("use_library_ready")
                S1Native.resetAbort()
                if (S1Native.loadDictionaryBase(base.path).startsWith("ERROR:")) return null
                DictionaryStageClock.mark("use_base_loaded")
            } else {
                S1Native.resetAbort()
                DictionaryStageClock.mark("use_base_warm")
            }
            val adapter = File(assets, QualificationDictionaryAsset.USE_ADAPTER.filename)
            S1Native.dictionaryUseScore(adapter.path, usePrompt(word, original, rewritten), prefix?.path)
        } finally {
            if (BuildConfig.DICTIONARY_QUALIFICATION) {
                val stages = runCatching { S1Native.dictionaryLastUseStages() }.getOrNull()
                DictionaryStageClock.mark("use_scored", stages?.let {
                    "adapter_ms=${it[0]} restore_ms=${it[1]} decode_ms=${it[2]} cached=${it[3].toInt()}"
                } ?: "stages=unavailable")
            }
            S1Native.unload()
            warmedBase = null
        }
        return score.takeIf { it in 0.0..1.0 }?.let { it >= APPLY_THRESHOLD }
    }

    internal fun usePrompt(word: String, original: String, rewritten: String): String =
        "<|im_start|>system\n" +
            "[Task: check] A word from the user's dictionary may have been misheard in a dictated sentence. " +
            "A is the sentence as transcribed. B writes the dictionary word at one spot. Answer B only if " +
            "the speaker meant the dictionary word there; otherwise answer A. Answer with one letter." +
            "<|im_end|>\n<|im_start|>user\nDictionary word: $word\n" +
            "A: $original\nB: $rewritten<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n"

    internal const val APPLY_THRESHOLD = 0.858
}
