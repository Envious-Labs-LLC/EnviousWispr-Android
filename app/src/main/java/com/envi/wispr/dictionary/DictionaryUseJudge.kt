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
    /** Null when [headroom] refuses the cold load (an abstention: review r14 #1). */
    fun warm(context: Context, headroom: () -> Boolean): Boolean? {
        val base = baseFile(context) ?: return false
        val adapter = DictionaryFiles.s1Adapter(context).takeIf { it.isFile } ?: return false
        val key = base.path + "|" + adapter.path
        if (warmedKey == key) return true
        // Memory is checked after verification, immediately before the native load (review r14 #1).
        if (!headroom()) return null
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

    fun decide(context: Context, word: String, original: String, rewritten: String): Boolean? {
        val base = baseFile(context) ?: return null
        // Consent verified both files before any take could reach here (DictionaryFiles.useFilesReady). The saved prefix
        // is used only while its contract still holds (prompt head and llama.cpp pin, Play route D5); otherwise full decode.
        val prefix = DictionaryFiles.s1Prefix(context).takeIf { it.isFile && prefixContractHolds() }
        DictionaryStageClock.mark("use_verified")
        val adapter = DictionaryFiles.s1Adapter(context)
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
            if (BuildConfig.DICTIONARY_LEARNING_AVAILABLE) {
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

    internal fun prefixHead(): String = usePrompt("", "", "").substringBefore("Dictionary word: ")

    internal fun prefixContractHolds(): Boolean =
        java.security.MessageDigest.getInstance("SHA-256").digest(prefixHead().toByteArray())
            .joinToString("") { "%02x".format(it) } == DictionaryFiles.S1_PREFIX_PROMPT_SHA256 &&
            com.envi.wispr.BuildConfig.LLAMA_CPP_PIN == DictionaryFiles.S1_PREFIX_LLAMA_PIN

    internal const val APPLY_THRESHOLD = 0.858
}
