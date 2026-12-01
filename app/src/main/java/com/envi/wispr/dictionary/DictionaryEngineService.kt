package com.envi.wispr.dictionary

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import com.envi.wispr.BuildConfig
import com.envi.wispr.process.EngineDeadline
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.exp

internal const val DICTIONARY_USE_BUDGET_MS = 800L
internal const val DICTIONARY_EDIT_BUDGET_MS = 2_000L
private const val MAC_REFERENCE_THRESHOLD = 0.6803221702575684
internal const val ROUTE_S1 = "s1"
internal const val ROUTE_MICRO = "eg1-micro"
private const val MICRO_PREPARE_BOUND_MS = 120_000L
private const val MICRO_WARM_BOUND_MS = 10_000L
private const val MICRO_CLEANUP_BOUND_MS = 2_000L
private const val LEASE_WAIT_MS = 300L

/** The qualification engine runs in its own process and keeps no model resident between calls. */
class DictionaryEngineService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val deadline = EngineDeadline(scheduler)
    private val active = AtomicBoolean(false)
    // A warm-up or retire running native work (#574 B1); onDestroy kills the process rather than leave it loading.
    private val warming = AtomicBoolean(false)
    // #574 B6-R9: EG-1 Micro native work (prepare, warm, score, cleanup) on its own worker, so a cache build never delays
    // the edit judge. Every operation is counted before it is queued; onDestroy ends the process while any is pending or
    // Micro native state is resident, so no later service instance can reach the JNI globals.
    private val microWorker = Executors.newSingleThreadExecutor()
    private val microGate = Any()
    private var microPending = 0
    private var microDestroyed = false
    private val microActive = AtomicBoolean(false)
    // DictionaryModelLock leases (Play route D3): held from before any model file opens until native cleanup.
    // s1Lease: S1 warm state (worker thread only); microLease: EG-1 Micro native state (Micro worker only).
    private var s1Lease: DictionaryModelLock.Lease? = null
    private var microLease: DictionaryModelLock.Lease? = null
    private val modelLock by lazy { DictionaryModelLock.of(this) }

    private val engine = object : IDictionaryEngine.Stub() {
        override fun judgeEdit(
            original: String?,
            replacement: String?,
            context: String?,
            deadlineElapsedMs: Long,
            callback: IDictionaryEditResult?,
        ) {
            if (callback == null) return
            if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE || !inEngineProcess() ||
                original.isNullOrBlank() || replacement.isNullOrBlank() || context.isNullOrBlank() ||
                original.length > 96 || replacement.length > 96 || context.length > 500
            ) {
                publish(callback, null)
                return
            }
            runDecision(deadlineElapsedMs, DICTIONARY_EDIT_BUDGET_MS, callback) {
                val lease = modelLock.shared(LEASE_WAIT_MS) ?: return@runDecision null
                try {
                val packet = DictionaryTokenizer(DictionaryFiles.tokenizer(this@DictionaryEngineService)).use { tokenizer ->
                    tokenizer.encode(original, replacement, context)
                }
                val scores = DictionaryEditJudge(DictionaryFiles.editModel(this@DictionaryEngineService)).logits(packet)
                val probability = 1.0 / (1.0 + exp(scores[0].toDouble() - scores[1].toDouble()))
                probability >= MAC_REFERENCE_THRESHOLD
                } finally { lease.release() }
            }
        }

        override fun checkUse(
            word: String?,
            original: String?,
            rewritten: String?,
            deadlineElapsedMs: Long,
            callback: IDictionaryEditResult?,
        ) {
            if (callback == null) return
            if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE || !inEngineProcess() ||
                word.isNullOrBlank() || original.isNullOrBlank() || rewritten.isNullOrBlank() ||
                word.length > 96 || original.length > 500 || rewritten.length > 500 ||
                listOf(word, original, rewritten).any { "<|" in it || '\n' in it || '\r' in it }
            ) {
                publish(callback, null)
                return
            }
            DictionaryStageClock.mark("use_received")
            runDecision(deadlineElapsedMs, DICTIONARY_USE_BUDGET_MS, callback) {
                val lease = s1Lease ?: modelLock.shared(LEASE_WAIT_MS) ?: return@runDecision null
                s1Lease = null
                // The decision always unloads, so its lease ends with it.
                try { DictionaryUseJudge.decide(this@DictionaryEngineService, word, original, rewritten) } finally { lease.release() }
            }
        }

        override fun retireWarm() {
            if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE || !inEngineProcess()) return
            runCatching { worker.execute { runCatching { DictionaryUseJudge.retire() }; s1Lease?.release(); s1Lease = null } }
        }

        // #574 warm-up. Runs on the same single worker, so a checkUse that arrives during warm-up waits for it (it
        // would otherwise have to do the same loads itself) and a warm-up never runs during a decision.
        override fun warmUse(callback: IDictionaryEditResult?) {
            if (callback == null) return
            if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE || !inEngineProcess()) {
                publish(callback, null)
                return
            }
            try {
                worker.execute {
                    warming.set(true)
                    try {
                        publish(callback, runCatching {
                            val lease = s1Lease ?: modelLock.shared(LEASE_WAIT_MS)
                            s1Lease = lease
                            (lease != null && DictionaryUseJudge.warm(this@DictionaryEngineService)).also { warmed ->
                                if (!warmed) { lease?.release(); s1Lease = null }
                            }
                        }.getOrDefault(false))
                    } finally {
                        warming.set(false)
                    }
                }
            } catch (_: RejectedExecutionException) {
                publish(callback, null)
            }
        }

        override fun prepareUse(route: String?, callback: IDictionaryEditResult?) {
            if (callback == null) return
            if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE || !inEngineProcess()) { publish(callback, null); return }
            if (route != ROUTE_MICRO) { publish(callback, true); return }
            val queued = microSubmit {
                val bound = deadline.arm(MICRO_PREPARE_BOUND_MS, ::stopOwnProcess)
                val ready = try {
                    runCatching { DictionaryMicroJudge.prepare(this@DictionaryEngineService, modelLock) }.getOrDefault(false)
                } finally { bound.cancel() }
                publish(callback, ready)
            }
            if (!queued) publish(callback, null)
        }

        override fun warmUseFor(route: String?, key: String?, callback: IDictionaryEditResult?) {
            if (callback == null) return
            if (route != ROUTE_MICRO) { warmUse(callback); return }
            if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE || !inEngineProcess() || key.isNullOrBlank()) { publish(callback, null); return }
            val queued = microSubmit {
                val bound = deadline.arm(MICRO_WARM_BOUND_MS, ::stopOwnProcess)
                val primed = try {
                    val lease = microLease ?: modelLock.shared(LEASE_WAIT_MS)
                    microLease = lease
                    lease != null && runCatching {
                        DictionaryMicroJudge.warm(this@DictionaryEngineService, DictionaryFiles.microAdapter(this@DictionaryEngineService), key)
                    }.getOrDefault(false)
                } finally {
                    bound.cancel()
                    if (!DictionaryMicroJudge.resident) {
                        microLease?.release(); microLease = null
                        DictionaryMicroJudge.retireFailedGeneration(this@DictionaryEngineService, modelLock)
                    }
                }
                publish(callback, primed)
            }
            if (!queued) publish(callback, null)
        }

        override fun checkUseFor(
            route: String?,
            key: String?,
            word: String?,
            original: String?,
            rewritten: String?,
            deadlineElapsedMs: Long,
            callback: IDictionaryEditResult?,
        ) {
            if (callback == null) return
            if (route != ROUTE_MICRO) { checkUse(word, original, rewritten, deadlineElapsedMs, callback); return }
            if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE || !inEngineProcess() || key.isNullOrBlank() ||
                word.isNullOrBlank() || original.isNullOrBlank() || rewritten.isNullOrBlank() ||
                word.length > 96 || original.length > 500 || rewritten.length > 500 ||
                listOf(word, original, rewritten).any { "<|" in it || '\n' in it || '\r' in it }
            ) {
                publish(callback, null)
                return
            }
            DictionaryStageClock.mark("micro_received")
            val remaining = deadlineElapsedMs - SystemClock.elapsedRealtime()
            if (remaining !in 1..DICTIONARY_USE_BUDGET_MS || !microActive.compareAndSet(false, true)) { publish(callback, null); return }
            val bound = deadline.arm(remaining, ::stopOwnProcess)
            fun finish(result: Boolean?) {
                if (bound.cancel()) {
                    microActive.set(false)
                    publish(callback, result)
                }
            }
            val queued = microSubmit {
                finish(runCatching { DictionaryMicroJudge.decide(key, word, original, rewritten) }.getOrNull())
                // The decision is published; cleanup follows with its own bound.
                val cleanup = deadline.arm(MICRO_CLEANUP_BOUND_MS, ::stopOwnProcess)
                try { DictionaryMicroJudge.unload() } finally { cleanup.cancel(); microLease?.release(); microLease = null }
            }
            if (!queued) finish(null)
        }

        override fun retireWarmFor(route: String?, key: String?) {
            if (route != ROUTE_MICRO) { retireWarm(); return }
            if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE || !inEngineProcess() || key.isNullOrBlank()) return
            microSubmit {
                if (DictionaryMicroJudge.primedFor(key)) {
                    val cleanup = deadline.arm(MICRO_CLEANUP_BOUND_MS, ::stopOwnProcess)
                    try { DictionaryMicroJudge.unload() } finally { cleanup.cancel(); microLease?.release(); microLease = null }
                }
            }
        }
    }

    /** Counts [task] before queueing it on the Micro worker; false when the service is ending or the worker refuses. */
    private fun microSubmit(task: () -> Unit): Boolean = synchronized(microGate) {
        if (microDestroyed) return false
        microPending++
        try {
            microWorker.execute {
                try { task() } finally { synchronized(microGate) { microPending-- } }
            }
            true
        } catch (_: RejectedExecutionException) {
            microPending--
            false
        }
    }

    private fun runDecision(
        deadlineElapsedMs: Long,
        budgetMs: Long,
        callback: IDictionaryEditResult,
        decide: () -> Boolean?,
    ) {
        val remaining = deadlineElapsedMs - SystemClock.elapsedRealtime()
        if (remaining !in 1..budgetMs || !active.compareAndSet(false, true)) {
            publish(callback, null)
            return
        }
        val bound = deadline.arm(remaining, ::stopOwnProcess)
        fun finish(result: Boolean?) {
            if (bound.cancel()) {
                active.set(false)
                publish(callback, result)
            }
        }
        try {
            worker.execute {
                finish(runCatching { decide() }.getOrNull())
            }
        } catch (_: RejectedExecutionException) {
            finish(null)
        }
    }

    override fun onCreate() {
        super.onCreate()
        DictionaryStageClock.mark("worker_created")
    }

    override fun onBind(intent: Intent?): IBinder? =
        engine.takeIf { BuildConfig.DICTIONARY_LEARNING_AVAILABLE && inEngineProcess() }

    override fun onDestroy() {
        val microBusy = synchronized(microGate) {
            microDestroyed = true
            microPending > 0 || DictionaryMicroJudge.resident
        }
        // EG-1 Micro native state is never cleaned up here: end the process instead (B6-R9).
        if (microBusy) stopOwnProcess()
        microWorker.shutdownNow()
        worker.shutdownNow()
        // A decision or warm-up still holds native state: end the process so nothing stays loaded.
        if (active.get() || warming.get()) stopOwnProcess()
        runCatching { DictionaryUseJudge.retire() }
        scheduler.shutdownNow()
        super.onDestroy()
    }

    private fun publish(callback: IDictionaryEditResult, approval: Boolean?) {
        runCatching { callback.finished(approval != null, approval == true) }
    }

    private fun inEngineProcess(): Boolean = Application.getProcessName() == "$packageName:dictionary"

    private fun stopOwnProcess() {
        if (inEngineProcess()) Process.killProcess(Process.myPid())
    }

}
