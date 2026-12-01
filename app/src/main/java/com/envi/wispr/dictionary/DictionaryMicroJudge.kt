package com.envi.wispr.dictionary

import android.content.Context
import android.os.StatFs
import com.envi.wispr.mnn.MnnNative
import com.envi.wispr.models.ModelManifest
import com.envi.wispr.polish.EgOneMnnRuntime
import com.envi.wispr.polish.MNN_VERSION
import com.envi.wispr.polish.MnnCpuThreads
import com.envi.wispr.polish.S1ModelSelector
import java.io.File

/**
 * #574 B6-R9: the EG-1 Micro later-use checker in `:dictionary` (quality plan B6-R9). The EG-1 Micro base loads from a
 * weight cache this process owns (never the polish cache), the checker add-on becomes an MNN split-LoRA child, and the
 * instruction tokens are read at take start; a decision scores only an already-primed child, once. Everything here runs
 * on `DictionaryEngineService`'s single worker; the caller supplies the deadline and process isolation.
 */
internal object DictionaryMicroJudge {
    private const val STAGING_SUFFIX = ".staging"
    private const val SPACE_MARGIN_BYTES = 128L * 1024L * 1024L
    // The built weight cache's allocation, measured on the S26 (#531; the weight part of `eg1Micro.engineCacheBytes`).
    internal const val WEIGHT_CACHE_BYTES = 699_969_536L
    // Warm state: the take key it was primed for, or null. Cleared by every decision and by [retire].
    @Volatile private var primedKey: String? = null
    @Volatile private var loadedKey: String? = null

    /** This process's own cache root, outside [EngineCache.root], so the polish load's sweeps can never reach it. */
    private fun root(context: Context): File =
        File(File(context.applicationContext.noBackupFilesDir, "dictionary-cache"), ModelManifest.eg1Micro.id)

    private fun cache(context: Context): File = File(root(context), "${ModelManifest.eg1Micro.pinnedRevision}-$MNN_VERSION")

    /** The MNN thread count for this process (the polish rule), or a lab override (`dictionary-bench/micro-threads`). */
    private fun threads(context: Context): Int {
        if (com.envi.wispr.BuildConfig.DICTIONARY_LAB) {
            File(context.filesDir, "dictionary-bench/micro-threads").takeIf { it.isFile }
                ?.readText()?.trim()?.toIntOrNull()?.takeIf { it in 1..8 }?.let { return it }
        }
        val decision = MnnCpuThreads.forThisProcess()
        DictionaryStageClock.mark("micro_threads", decision.logLine())
        return decision.threads
    }

    private fun config(context: Context): File? =
        S1ModelSelector.resolve(context, ModelManifest.eg1Micro)?.file?.takeIf { it.name == EgOneMnnRuntime.CONFIG_FILE && it.isFile }

    /** True when this process's EG-1 Micro weight cache is published for the pinned base and engine build. */
    fun cachePublished(context: Context): Boolean = EgOneMnnRuntime.cacheBuilt(cache(context))

    /**
     * Builds the weight cache outside dictation: one full load into a staging folder; after the native model is unloaded
     * the folder is renamed into place, which publishes it, so a take never maps a partial cache. True when published.
     */
    fun prepare(context: Context): Boolean {
        if (cachePublished(context)) return true
        val config = config(context) ?: return false
        val target = cache(context)
        val staging = File(target.parentFile, target.name + STAGING_SUFFIX)
        root(context).listFiles().orEmpty().filter { it != target }.forEach { removeFiles(it) }
        if (staging.exists() || !staging.mkdirs()) return false
        if (StatFs(staging.path).availableBytes < WEIGHT_CACHE_BYTES + SPACE_MARGIN_BYTES) {
            removeFiles(staging)
            return false
        }
        unload()
        val built = try {
            MnnNative.loadModel(config.path, "cpu", threads(context), staging.path, "").isEmpty()
        } finally {
            MnnNative.unload()
        }
        val published = built && EgOneMnnRuntime.cacheBuilt(staging) && staging.renameTo(target)
        if (!published) removeFiles(staging)
        return published && cachePublished(context)
    }

    /** Deletes a cache folder's files and then the folder; never recursive (a cache folder holds files only). */
    private fun removeFiles(folder: File): Boolean {
        if (java.nio.file.Files.isSymbolicLink(folder.toPath())) return false
        if (!folder.isDirectory) return !folder.exists() || folder.delete()
        folder.listFiles().orEmpty().forEach { if (it.isFile) it.delete() }
        return folder.delete()
    }

    /**
     * Take start: load the base from the published cache, create the checker child from [adapter] and read the
     * instruction tokens. [key] names the take and its authorization; a later [decide] must present the same key.
     */
    fun warm(context: Context, adapter: File, key: String): Boolean {
        primedKey = null
        if (!adapter.isFile || !cachePublished(context)) return false
        val config = config(context) ?: return false
        val base = config.path + "|" + adapter.path
        if (loadedKey != base) {
            unload()
            DictionaryStageClock.mark("micro_load_begin")
            val threads = threads(context)
            DictionaryStageClock.mark("micro_threads_used", "threads=$threads")
            val status = MnnNative.loadModel(config.path, "cpu", threads, cache(context).path, "")
            if (status.isNotEmpty()) { unload(); return false }
            // MNN joins llm_model to the base folder (llmconfig.hpp llm_model()), so the child gets a relative path.
            val relative = config.parentFile!!.toPath().relativize(adapter.toPath()).toString()
            if (MnnNative.checkerLoad(relative).isNotEmpty()) { unload(); return false }
            loadedKey = base
            DictionaryStageClock.mark("micro_loaded")
        }
        val primed = MnnNative.checkerPrime(MicroCheckPrompt.full("x", "x", "y"), MicroCheckPrompt.HEAD.length)
        if (primed) primedKey = key
        DictionaryStageClock.mark("micro_primed", "primed=$primed")
        return primed
    }

    /** Scores one proposal on the child primed for [key]; null when not primed for it, no prompt fits, or scoring failed. */
    fun decide(key: String, word: String, original: String, rewritten: String): Boolean? {
        if (primedKey != key || loadedKey == null) return null
        primedKey = null
        val prompt = MicroCheckPrompt.build(word, original, rewritten) { MnnNative.checkerRestTokens(it, MicroCheckPrompt.HEAD.length) }
            ?: return null
        val result = MnnNative.checkerScorePrimed(prompt, MicroCheckPrompt.MAX_REST_TOKENS)
        DictionaryStageClock.mark("micro_scored", "status=${result.getOrNull(0)?.toInt()} rest=${result.getOrNull(2)?.toInt()}")
        if (result.size < 2 || result[0] != 0.0) return null
        return result[1].takeIf { it in 0.0..1.0 }?.let { it >= APPLY_THRESHOLD }
    }

    /** True while a base or child is loaded in this process. */
    val resident: Boolean get() = loadedKey != null

    fun primedFor(key: String): Boolean = primedKey == key

    /** Frees the child, then the base. Safe to call when nothing is loaded. */
    fun unload() {
        primedKey = null
        if (loadedKey != null) {
            MnnNative.checkerUnload()
            MnnNative.unload()
        }
        loadedKey = null
    }

    /**
     * Cutoff for pB/(pA+pB), frozen on tune (score_bar j2 rule, tune cap 2%) for the capped-prompt add-on
     * `ce912a44…fc4fcb`. Host value until the phone tune run replaces it (quality plan B6-R9 gate 1).
     */
    internal const val APPLY_THRESHOLD = 0.8856
}
