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

    // #574 warm-up (B1, qualification builds): base and adapter loaded at take start, released by the take's decision
    // or by [retire]. Keyed by the verified base and adapter paths; a decision with another key loads cold.
    @Volatile private var warmedKey: String? = null

    /** Loads the base and the later-use adapter now; the next [decide] reuses them and still unloads afterwards. */
    fun warm(context: Context, assets: File): Boolean {
        val base = baseFile(context) ?: return false
        if (!QualificationDictionaryAsset.USE_ADAPTER.matches(assets)) return false
        val adapter = File(assets, QualificationDictionaryAsset.USE_ADAPTER.filename)
        val key = base.path + "|" + adapter.path
        if (warmedKey == key) return true
        DictionaryStageClock.mark("warm_begin")
        if (S1Native.initialize(context.applicationInfo.nativeLibraryDir).startsWith("ERROR:")) return false
        val loaded = !S1Native.loadDictionaryBase(base.path).startsWith("ERROR:") && S1Native.dictionaryWarmAdapter(adapter.path)
        if (!loaded) S1Native.unload()
        warmedKey = key.takeIf { loaded }
        DictionaryStageClock.mark("warm_end", "loaded=$loaded")
        return loaded
    }

    /** Releases a warm state no decision used (take ended, cancelled, consent or model changed). */
    fun retire() {
        if (warmedKey == null) return
        S1Native.unload()
        warmedKey = null
        DictionaryStageClock.mark("warm_retired")
    }

    fun decide(context: Context, assets: File, word: String, original: String, rewritten: String): Boolean? {
        val base = baseFile(context) ?: return null
        val prefix = QualificationDictionaryAsset.USE_PREFIX
            .takeIf { it.matches(assets) }?.let { File(assets, it.filename) }
        DictionaryStageClock.mark("use_verified")
        val adapter = File(assets, QualificationDictionaryAsset.USE_ADAPTER.filename)
        val score = try {
            if (warmedKey != base.path + "|" + adapter.path) {
                if (warmedKey != null) S1Native.unload()
                warmedKey = null
                if (S1Native.initialize(context.applicationInfo.nativeLibraryDir).startsWith("ERROR:")) return null
                DictionaryStageClock.mark("use_library_ready")
                S1Native.resetAbort()
                if (S1Native.loadDictionaryBase(base.path).startsWith("ERROR:")) return null
                DictionaryStageClock.mark("use_base_loaded")
            } else {
                S1Native.resetAbort()
                DictionaryStageClock.mark("use_base_warm")
            }
            S1Native.dictionaryUseScore(adapter.path, usePrompt(word, original, rewritten), prefix?.path)
        } finally {
            if (BuildConfig.DICTIONARY_QUALIFICATION) {
                val stages = runCatching { S1Native.dictionaryLastUseStages() }.getOrNull()
                DictionaryStageClock.mark("use_scored", stages?.let {
                    "adapter_ms=${it[0]} restore_ms=${it[1]} decode_ms=${it[2]} cached=${it[3].toInt()}"
                } ?: "stages=unavailable")
            }
            S1Native.unload()
            warmedKey = null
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
