package com.envi.wispr.dictionary

import android.content.Context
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

    fun decide(context: Context, assets: File, word: String, original: String, rewritten: String): Boolean? {
        val base = baseFile(context) ?: return null
        val prefix = QualificationDictionaryAsset.USE_PREFIX
            .takeIf { it.matches(assets) }?.let { File(assets, it.filename) }
        val score = try {
            if (S1Native.initialize(context.applicationInfo.nativeLibraryDir).startsWith("ERROR:")) return null
            S1Native.resetAbort()
            if (S1Native.loadDictionaryBase(base.path).startsWith("ERROR:")) return null
            val adapter = File(assets, QualificationDictionaryAsset.USE_ADAPTER.filename)
            S1Native.dictionaryUseScore(adapter.path, usePrompt(word, original, rewritten), prefix?.path)
        } finally {
            S1Native.unload()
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
