package com.envi.wispr.polish

import android.content.Context
import android.os.StatFs
import com.envi.wispr.mnn.MnnNative
import com.envi.wispr.models.EngineCache
import com.envi.wispr.models.ModelDeliveryStore
import com.envi.wispr.models.ModelManifest
import com.envi.wispr.models.ModelStorage
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * EG-1 Micro on Alibaba MNN (#531), on the processor ([S1RuntimeKind.MNN_CPU]) or the graphics processor
 * ([S1RuntimeKind.MNN_OPENCL]). Weights are memory-mapped from a cache folder outside the model folder
 * ([EngineCache]), so most of the model's memory is file-backed and the phone can drop it under pressure.
 * If the cache cannot be built (no room, folder unusable) the load fails and the deterministic text is used;
 * there is deliberately no fallback to loading without the cache, which would hold the whole model in memory the
 * phone cannot free (#531 plan §3.4).
 *
 * [abortTimer] is `PolishService`'s deadline thread, which fires the cooperative abort; the native loop checks it
 * between tokens.
 */
internal class EgOneMnnRuntime(
    private val context: Context,
    private val abortTimer: ScheduledExecutorService,
    private val kind: S1RuntimeKind,
) : S1Runtime {
    init {
        require(kind == S1RuntimeKind.MNN_CPU || kind == S1RuntimeKind.MNN_OPENCL) { "not an MNN runtime: $kind" }
    }

    override var failedComputeUnits: String = ""
        private set
    override var initializationFailed: Boolean = false
        private set
    override var activeComputeUnit: String = UNLOADED
        private set
    @Volatile
    override var lastGeneration: GenerationEnd? = null
        private set

    private val unit: String = if (kind == S1RuntimeKind.MNN_OPENCL) GPU else CPU

    override fun load(selection: S1ModelSelection, computeUnits: List<String>): String {
        failedComputeUnits = ""; initializationFailed = false
        close()
        val model = selection.file
        val cache = EngineCache.folder(context, selection.descriptor, MNN_VERSION)
        EngineCache.sweepExcept(context, selection.descriptor, keep = cache)
        val prefix = File(cache, EngineCache.PREFIX_FOLDER)
        // KV scratch files a killed process left behind; MNN names new ones per run and never reuses these.
        EngineCache.sweepScratch(cache)
        val threads = if (unit == GPU) OPENCL_MODE else MnnCpuThreads.forThisProcess().also {
            com.envi.wispr.debug.DebugLogger.log("EgOneMnnRuntime", it.logLine())
        }.threads
        val loaded = try {
            loadFirstS1Backend(computeUnits) { requested ->
                check(requested == unit) { "${kind.identity} runs on $unit only" }
                check(model.name == CONFIG_FILE) { "not an MNN model folder" }
                cache.mkdirs()
                check(cache.isDirectory) { "cache folder unavailable" }
                check(cache.canWrite()) { "cache folder not writable" }
                prefix.mkdirs()
                check(prefix.isDirectory && prefix.canWrite()) { "prefix folder unavailable" }
                // Reclaim torn non-prefix weight files when a prior build stopped before `*sync.static`, then verify
                // free storage for what this load itself writes (native `prepareEntry` owns prefix reuse and eviction).
                val needed = prepareCacheForLoad(cache)
                check(StatFs(cache.path).availableBytes >= needed + MARGIN_BYTES) { "not enough storage for the engine cache" }
                val status = try {
                    MnnNative.loadModel(model.path, if (unit == GPU) "opencl" else "cpu", threads, cache.path, prefix.path)
                } catch (error: Throwable) {
                    runCatching { if (!cacheBuilt(cache)) EngineCache.clearIncompleteFiles(cache) }
                    initializationFailed = true
                    throw S1RuntimeInitializationException(error)
                }
                if (status.isNotEmpty() && !cacheBuilt(cache)) runCatching { EngineCache.clearIncompleteFiles(cache) }
                check(status.isEmpty()) { status }
            }
        } catch (error: S1BackendLoadException) { failedComputeUnits = error.failedCodes; throw error }
        activeComputeUnit = loaded.backend; failedComputeUnits = loaded.failedCodes
        return "MNN $MNN_VERSION on ${loaded.backend}"
    }

    /** Builds the saved system-prompt state before the first request (#531 plan §3.6), bounded by [timeoutMs]. */
    override fun warmPrefix(systemPrompt: String, timeoutMs: Long): Boolean {
        if (activeComputeUnit != unit) return false
        MnnNative.resetAbort()
        val timer = abortTimer.schedule({ MnnNative.abort() }, timeoutMs, TimeUnit.MILLISECONDS)
        return try {
            MnnNative.warmPrefix(systemPrompt)
        } finally {
            timer.cancel(false)
        }
    }

    override fun generate(systemPrompt: String, userPrompt: String, maxTokens: Int, timeoutMs: Long): String? {
        check(activeComputeUnit == unit) { "EG-1 runtime is not loaded" }
        lastGeneration = null
        // Clear before arming, so an abort can never be lost to a reset that runs after it.
        MnnNative.resetAbort()
        val timer = abortTimer.schedule({ MnnNative.abort() }, timeoutMs, TimeUnit.MILLISECONDS)
        val output = try {
            MnnNative.generate(systemPrompt, userPrompt, maxTokens, S1Config.CONTEXT_SIZE)
        } finally {
            timer.cancel(false)
        }
        val end = MnnNative.lastEnd()
        return when (end.getOrNull(0)) {
            END_ABORTED -> null
            END_STOP, END_CAP -> {
                lastGeneration = GenerationEnd(
                    stopReason = if (end[0] == END_STOP) "eos" else "length",
                    generatedTokens = end[1].toLong(),
                    promptTokens = end[2].toLong(),
                    cap = maxTokens,
                )
                output
            }
            // Engine error or refused input: `output` is the native "ERROR: ..." string PolishService rejects.
            else -> output
        }
    }

    override fun close() {
        if (activeComputeUnit != UNLOADED) {
            try { MnnNative.unload() } catch (error: Throwable) { throw S1RuntimeReleaseException(error) }
        }
        activeComputeUnit = UNLOADED
    }

    internal companion object {
        const val CPU = "cpu"
        const val GPU = "gpu"
        const val UNLOADED = "unloaded"
        const val CONFIG_FILE = "config.json"
        /** For cold-load observation and Settings. The actual load uses the fully verified selection. */
        fun installedCache(context: Context): File {
            val installed = ModelDeliveryStore(ModelStorage.root(context)).cacheIdentity(ModelManifest.eg1Micro)?.model
            return EngineCache.folder(context, installed ?: ModelManifest.eg1Micro, MNN_VERSION)
        }

        /** MNN's OpenCL mode word passed as `thread_num` (buffer memory, tuned kernels), as the 2026-11-15 study ran it. */
        private const val OPENCL_MODE = 68
        private const val MARGIN_BYTES = 128L * 1024L * 1024L
        // One saved prefix entry and the KV scratch at one thread, the larger case (`mnn_jni.cpp` ENTRY_BYTES, SCRATCH_BYTES).
        internal const val KV_SCRATCH_BYTES = 16_777_216L
        internal const val PREFIX_AND_SCRATCH_BYTES = 24_750_854L + KV_SCRATCH_BYTES
        // `mnn_jni.cpp` END_* codes.
        const val END_STOP = 0
        const val END_CAP = 1
        const val END_ABORTED = 2

        /** MNN marks a complete cache with a `*sync.static` file it writes once the cache is fully built. */
        fun cacheBuilt(cache: File): Boolean = cache.listFiles().orEmpty().any {
            it.isFile && !Files.isSymbolicLink(it.toPath()) && it.name.endsWith("sync.static")
        }

        /** Bytes the EG-1 Micro engine still needs free (above [MARGIN_BYTES]) for Settings storage readiness. */
        fun requiredEngineCacheBytes(cache: File): Long =
            if (cacheBuilt(cache)) PREFIX_AND_SCRATCH_BYTES else ModelManifest.eg1Micro.engineCacheBytes

        /**
         * Prepares [cache] for [load] and returns the bytes [load] itself needs free (above [MARGIN_BYTES]): when the
         * weight cache is already built, returns [KV_SCRATCH_BYTES] so MNN opens and native `prepareEntry` can reuse
         * or evict prefixes; otherwise reclaims incomplete non-prefix files before `StatFs` and returns the full
         * engine cache allowance.
         */
        internal fun prepareCacheForLoad(cache: File): Long {
            if (cacheBuilt(cache)) return KV_SCRATCH_BYTES
            check(EngineCache.clearIncompleteFiles(cache)) { "incomplete engine cache could not be cleared" }
            return ModelManifest.eg1Micro.engineCacheBytes
        }
    }
}
