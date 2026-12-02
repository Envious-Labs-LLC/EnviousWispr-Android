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
    private const val MANIFEST = "cache-manifest.txt"
    private const val LEASE_BUILD_WAIT_MS = 2_000L
    private const val LEASE_COMMIT_WAIT_MS = 2_000L
    // The built weight cache's allocation, measured on the S26 (#531; the weight part of `eg1Micro.engineCacheBytes`).
    internal const val WEIGHT_CACHE_BYTES = 699_969_536L
    // Warm state: the take key it was primed for, or null. Cleared by every decision and by [retire].
    @Volatile private var primedKey: String? = null
    @Volatile private var loadedKey: String? = null
    @Volatile private var loadedThreads = 0
    @Volatile private var ownerKey: String? = null
    // True from the first native load attempt until unload, so a half-loaded base is never forgotten.
    @Volatile private var nativeLoaded = false
    /** The cache generation the last warm could not load; [retireFailedGeneration] removes exactly that one. */
    @Volatile private var failedGeneration: String? = null

    /** This process's own cache root, outside [EngineCache.root], so the polish load's sweeps can never reach it. */
    private fun root(context: Context): File =
        File(File(context.applicationContext.noBackupFilesDir, "dictionary-cache"), ModelManifest.eg1Micro.id)

    private fun cache(context: Context): File = File(root(context), "${ModelManifest.eg1Micro.pinnedRevision}-$MNN_VERSION")

    /** The polish rule's thread count for this process, used for the cache build and as a new phone's first guess. */
    private fun ruleThreads(): Int {
        val decision = MnnCpuThreads.forThisProcess()
        DictionaryStageClock.mark("micro_threads", decision.logLine())
        return decision.threads
    }

    private fun threads(context: Context): Int = ruleThreads()

    private fun choiceFile(context: Context) = File(root(context).parentFile, "eg1-micro-threads.txt")

    /** A take's thread count: a lab override (`dictionary-bench/micro-threads`), else [MicroThreadChoice]. */
    private fun takeThreads(context: Context): Int {
        if (com.envi.wispr.BuildConfig.DICTIONARY_LAB) {
            File(context.filesDir, "dictionary-bench/micro-threads").takeIf { it.isFile }
                ?.readText()?.trim()?.toIntOrNull()?.takeIf { it in 1..8 }?.let { return it }
        }
        val state = MicroThreadChoice.decode(runCatching { choiceFile(context).readText() }.getOrNull())
        return MicroThreadChoice.choose(state, ruleThreads())
    }

    private fun recordScore(context: Context, threads: Int, msPerToken: Double) = runCatching {
        val file = choiceFile(context)
        val state = MicroThreadChoice.recordScore(MicroThreadChoice.decode(runCatching { file.readText() }.getOrNull()), threads, msPerToken)
        file.writeText(MicroThreadChoice.encode(state))
    }

    private fun recordPrime(context: Context, threads: Int, primeMs: Double) = runCatching {
        val file = choiceFile(context)
        val state = MicroThreadChoice.record(MicroThreadChoice.decode(runCatching { file.readText() }.getOrNull()), threads, primeMs)
        file.parentFile?.mkdirs()
        file.writeText(MicroThreadChoice.encode(state))
    }

    private fun config(context: Context): File? =
        S1ModelSelector.resolve(context, ModelManifest.eg1Micro)?.file?.takeIf { it.name == EgOneMnnRuntime.CONFIG_FILE && it.isFile }

    /** True when this process's EG-1 Micro weight cache is published for the pinned base and engine build. */
    fun cachePublished(context: Context): Boolean = cache(context).let { EgOneMnnRuntime.cacheBuilt(it) && manifestHolds(it) }

    /**
     * Builds the weight cache outside dictation: one full load into a staging folder; after the native model is unloaded
     * the folder is renamed into place, which publishes it, so a take never maps a partial cache. True when published.
     */
    fun prepare(context: Context, lock: DictionaryModelLock, prepareId: Long, mayStart: () -> Boolean = { true }, commit: (generation: String) -> Boolean = { commitStaged(context, lock, it) }): Boolean {
        if (cachePublished(context)) return true
        val config = config(context) ?: return false
        val target = cache(context)
        val generation = java.util.UUID.randomUUID().toString()
        // An attempt-specific staging folder, so a late commit for one attempt can never rename another's (review r11 #2).
        val staging = stagingFor(target, generation)
        // Abandoned staging (and any stale generation) goes before the space check (B6-R9 r5 #3), under the exclusive lease
        // like every other change to this folder (refuter C1).
        lock.withExclusive(LEASE_COMMIT_WAIT_MS) { root(context).listFiles().orEmpty().filter { it != target }.forEach { removeFiles(it) } }
            ?: return false
        if (!staging.mkdirs()) return false
        if (StatFs(staging.path).availableBytes < WEIGHT_CACHE_BYTES + SPACE_MARGIN_BYTES) {
            removeFiles(staging)
            return false
        }
        val inputs = inputStamps(context) ?: run { removeFiles(staging); return false }
        // Build under a shared lease: it only reads the installed base (B6-R9 r5 #1).
        val read = lock.shared(LEASE_BUILD_WAIT_MS) ?: run { removeFiles(staging); return false }
        // Rechecked immediately before the native load, after the reads and the lease (review r7 #2).
        if (resident || prepareAborted(prepareId) || !mayStart()) { read.release(); removeFiles(staging); return false }
        val built = try {
            try {
                MnnNative.loadModel(config.path, "cpu", threads(context), staging.path, "").isEmpty()
            } finally {
                MnnNative.unload()
            }
        } finally {
            read.release()
        }
        if (prepareAborted(prepareId) || !built || !EgOneMnnRuntime.cacheBuilt(staging) || !writeManifest(staging, generation)) { removeFiles(staging); return false }
        // The commit is authorized and performed by the main-process owner in one step ordered with Off (review r9 #1);
        // the staging records the inputs it was built from, which the commit rechecks.
        val committed = !prepareAborted(prepareId) && File(staging, INPUTS).runCatching { writeText("${inputs.first}\n${inputs.second}") }.isSuccess &&
            runCatching { commit(generation) }.getOrDefault(false)
        if (!committed) removeFiles(staging)
        return committed && cachePublished(context)
    }

    /** The installed base's and checker's installation stamps; null when either is missing. */
    private fun inputStamps(context: Context): Pair<String, String>? {
        val root = com.envi.wispr.models.ModelStorage.root(context)
        val base = S1ModelSelector.installationStamp(root, ModelManifest.eg1Micro) ?: return null
        val checker = S1ModelSelector.installationStamp(root, ModelManifest.dictionaryCheckMicro) ?: return null
        return base to checker
    }

    private const val INPUTS = "built-from.txt"

    /**
     * Publishes the staged cache: under the exclusive lease, rechecks that the installed base and checker are the ones it
     * was built from, replaces an unverified leftover target, and renames. Called by the main-process owner from inside its
     * Off-ordered commit (review r9 #1); safe from any app process.
     */
    private fun stagingFor(target: File, generation: String) = File(target.parentFile, target.name + STAGING_SUFFIX + "-" + generation)

    fun commitStaged(context: Context, lock: DictionaryModelLock, generation: String, authorize: (rename: () -> Boolean) -> Boolean = { it() }): Boolean {
        if (!generation.matches(Regex("[0-9a-f-]{36}"))) return false
        val target = cache(context)
        val staging = stagingFor(target, generation)
        val built = runCatching { File(staging, INPUTS).readLines() }.getOrNull() ?: return false
        // Installation stamps are read first (store monitors), never while holding the file lease (review r10 #1).
        val now = inputStamps(context) ?: return false
        if (built != listOf(now.first, now.second)) return false
        return lock.withExclusive(LEASE_COMMIT_WAIT_MS) {
            // The exact completed build: its manifest names this generation and every file it lists is whole.
            if (generationOf(staging) != generation || !manifestHolds(staging)) return@withExclusive false
            if (target.exists() && !cachePublished(context)) removeFiles(target)
            // Only the final authorization and the rename run inside the caller's Off-ordered step.
            authorize { !target.exists() && staging.renameTo(target) }
        } == true && cachePublished(context)
    }

    /** Every cache file's name and size, written last into staging; readiness requires all of them (r6 #3). */
    private fun writeManifest(folder: File, generation: String): Boolean = runCatching {
        val files = folder.listFiles().orEmpty().filter { it.isFile && it.name != MANIFEST && it.name != INPUTS }.sortedBy { it.name }
        val body = buildString {
            append(ModelManifest.eg1Micro.pinnedRevision).append(' ').append(generation).append('\n')
            files.forEach { append(it.name).append(' ').append(it.length()).append('\n') }
        }
        File(folder, MANIFEST).writeText(body)
        true
    }.getOrDefault(false)

    private fun generationOf(folder: File): String? =
        runCatching { File(folder, MANIFEST).readLines().firstOrNull()?.substringAfter(' ', "")?.takeIf { it.isNotEmpty() } }.getOrNull()

    private fun manifestHolds(folder: File): Boolean = runCatching {
        val lines = File(folder, MANIFEST).readLines().filter { it.isNotBlank() }
        lines.firstOrNull()?.substringBefore(' ') == ModelManifest.eg1Micro.pinnedRevision && lines.size > 1 && lines.drop(1).all { line ->
            val name = line.substringBeforeLast(' ')
            File(folder, name).let { it.isFile && it.length() == line.substringAfterLast(' ').toLong() }
        }
    }.getOrDefault(false)

    /** Removes the generation a warm failed to load, under an exclusive lease; Micro then reports PREPARING again. */
    fun retireFailedGeneration(context: Context, lock: DictionaryModelLock) {
        val generation = failedGeneration ?: return
        failedGeneration = null
        // Only the exact generation warm opened: a rebuilt one with the same folder name carries a new id.
        lock.withExclusive(LEASE_COMMIT_WAIT_MS) {
            cache(context).takeIf { generationOf(it) == generation }?.let { removeFiles(it) }
        }
    }

    // Each prepare request gets its own id; Off aborts every id issued so far, so a newer request never un-aborts an older
    // build (review r6 #1).
    private val issued = java.util.concurrent.atomic.AtomicLong()
    private val abortedThrough = java.util.concurrent.atomic.AtomicLong()
    fun newPrepareId(): Long = issued.incrementAndGet()
    private val abortGate = Any()
    fun abortPrepare() = synchronized(abortGate) { abortedThrough.set(issued.get()) }
    fun prepareAborted(id: Long): Boolean = id <= abortedThrough.get()

    /** Bytes the private cache holds now (every generation and staging), for the Storage page. */
    fun cacheBytes(context: Context): Long =
        root(context).listFiles().orEmpty().sumOf { folder -> folder.listFiles().orEmpty().filter { it.isFile }.sumOf { it.length() } }

    /** Removes every generation of the private cache (Remove of the Micro checker); the caller holds the exclusive lease. */
    fun removeCache(context: Context): Boolean =
        root(context).listFiles().orEmpty().map { removeFiles(it) }.all { it } && (!root(context).exists() || root(context).delete())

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
     * Null when [headroom] refuses the cold load (an abstention, not a cache failure: review r14 #1/#2).
     */
    fun warm(context: Context, adapter: File, key: String, headroom: () -> Boolean): Boolean? {
        primedKey = null
        if (!adapter.isFile || !cachePublished(context)) return false
        val config = config(context) ?: return false
        val base = config.path + "|" + adapter.path
        if (loadedKey != base) {
            // Memory is checked after verification, immediately before the native load (review r14 #1).
            if (!headroom()) return null
            unload()
            // Native residency is tracked as each step succeeds (review r2 #2): from here a base may be loaded.
            nativeLoaded = true
            DictionaryStageClock.mark("micro_load_begin")
            val threads = takeThreads(context)
            loadedThreads = threads
            DictionaryStageClock.mark("micro_threads_used", "threads=$threads")
            val status = MnnNative.loadModel(config.path, "cpu", threads, cache(context).path, "")
            // A committed generation that still fails to load is retired by the caller after it drops its lease (r6 #1).
            if (status.isNotEmpty()) { unload(); failedGeneration = generationOf(cache(context)); return false }
            // MNN joins llm_model to the base folder (llmconfig.hpp llm_model()), so the child gets a relative path.
            val relative = config.parentFile!!.toPath().relativize(adapter.toPath()).toString()
            if (MnnNative.checkerLoad(relative).isNotEmpty()) { unload(); return false }
            loadedKey = base
            DictionaryStageClock.mark("micro_loaded")
        }
        // Set after any unload above, so a take's own retire can always free what it loaded.
        ownerKey = key
        val primeStart = android.os.SystemClock.elapsedRealtimeNanos()
        val primed = MnnNative.checkerPrime(MicroCheckPrompt.full("x", "x", "y"), MicroCheckPrompt.HEAD.length)
        if (primed) {
            primedKey = key
            recordPrime(context, loadedThreads, (android.os.SystemClock.elapsedRealtimeNanos() - primeStart) / 1e6)
        }
        DictionaryStageClock.mark("micro_primed", "primed=$primed")
        return primed
    }

    /** Scores one proposal on the child primed for [key]; null when not primed for it, no prompt fits, or scoring failed. */
    fun decide(context: Context, key: String, word: String, original: String, rewritten: String): Boolean? {
        if (primedKey != key || loadedKey == null) return null
        primedKey = null
        val prompt = MicroCheckPrompt.build(word, original, rewritten) { MnnNative.checkerRestTokens(it, MicroCheckPrompt.HEAD.length) }
            ?: return null
        val scoreStart = android.os.SystemClock.elapsedRealtimeNanos()
        val result = MnnNative.checkerScorePrimed(prompt, MicroCheckPrompt.MAX_REST_TOKENS)
        val scoreMs = (android.os.SystemClock.elapsedRealtimeNanos() - scoreStart) / 1e6
        result.getOrNull(2)?.takeIf { it > 0 && result[0] == 0.0 }?.let { tokens -> recordScore(context, loadedThreads, scoreMs / tokens) }
        DictionaryStageClock.mark("micro_scored", "status=${result.getOrNull(0)?.toInt()} rest=${result.getOrNull(2)?.toInt()}")
        if (result.size < 2 || result[0] != 0.0) return null
        return result[1].takeIf { it in 0.0..1.0 }?.let { it >= APPLY_THRESHOLD }
    }

    /** True while a base or child is loaded in this process. */
    val resident: Boolean get() = nativeLoaded || loadedKey != null

    /** True when the resident state was loaded for [key] (primed or not), so its retire may free it (review r1 #9). */
    fun ownedBy(key: String): Boolean = ownerKey == key

    /** Frees the child, then the base. Safe to call when nothing is loaded. */
    fun unload() {
        primedKey = null
        ownerKey = null
        if (nativeLoaded || loadedKey != null) {
            MnnNative.checkerUnload()
            MnnNative.unload()
        }
        nativeLoaded = false
        loadedKey = null
    }

    /**
     * Cutoff for pB/(pA+pB), frozen on phone-scored tune (score_bar j2 rule, tune cap 2%) for the capped-prompt add-on
     * `ce912a44…fc4fcb` (quality plan B6-R9 gate 1, Pixel 8, run `a1/bar/phone-micro-c48`; D-4 recorded in §3P).
     */
    internal const val APPLY_THRESHOLD = 0.8840
}
