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
// A prepare that could not start promptly is stale: main's admission (no take, memory) no longer describes now.
private const val PREPARE_START_WINDOW_MS = 2_000L
private const val MICRO_WARM_BOUND_MS = 10_000L
private const val MICRO_CLEANUP_BOUND_MS = 2_000L
private const val LEASE_WAIT_MS = 300L
private const val S1_WARM_BOUND_MS = 5_000L
// Least time left for a check to start on the worker: measured p95 work plus margin (B6-R9 receipts).
private const val MICRO_WORKER_FLOOR_MS = 550L
private const val EDIT_WORKER_FLOOR_MS = 500L
private const val S1_WORKER_FLOOR_MS = 520L

/** The qualification engine runs in its own process and keeps no model resident between calls. */
class DictionaryEngineService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val deadline = EngineDeadline(scheduler)
    private val active = AtomicBoolean(false)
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
    // The take key the S1 warm state belongs to (worker thread; read in onDestroy only to decide on a process kill).
    @Volatile private var s1WarmKey: String? = null
    private var s1Pending = 0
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
            runDecision(deadlineElapsedMs, DICTIONARY_EDIT_BUDGET_MS, callback, EDIT_WORKER_FLOOR_MS) {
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

        // Unkeyed calls from before B6-R9: a check only ever scores a state warmed for its own take, so these abstain.
        override fun checkUse(
            word: String?,
            original: String?,
            rewritten: String?,
            deadlineElapsedMs: Long,
            callback: IDictionaryEditResult?,
        ) {
            if (callback != null) publish(callback, null)
        }

        override fun retireWarm() = retireWarmFor(ROUTE_S1, s1WarmKey)

        override fun warmUse(callback: IDictionaryEditResult?) {
            if (callback != null) publish(callback, null)
        }

        override fun abortPrepare() {
            if (inEngineProcess()) DictionaryMicroJudge.abortPrepare()
        }

        override fun prepareUseGated(route: String?, gate: IDictionaryPrepareGate?, callback: IDictionaryEditResult?) {
            if (callback == null) return
            if (gate == null) { publish(callback, null); return }
            prepare(route, callback, { runCatching { gate.mayStart() }.getOrDefault(false) }, { generation -> runCatching { gate.commit(generation) }.getOrDefault(false) })
        }

        // Ungated requests (older callers) are refused: a build must be authorized by the main-process owner (r8 #1).
        override fun prepareUse(route: String?, callback: IDictionaryEditResult?) {
            if (callback != null) publish(callback, null)
        }

        private fun prepare(route: String?, callback: IDictionaryEditResult, mayStart: () -> Boolean, commit: (String) -> Boolean) {
            if (callback == null) return
            if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE || !inEngineProcess()) { publish(callback, null); return }
            if (route != ROUTE_MICRO) { publish(callback, true); return }
            val received = android.os.SystemClock.elapsedRealtime()
            val prepareId = DictionaryMicroJudge.newPrepareId()
            val queued = microSubmit {
                // A take's warm state is never unloaded by a cache build (refuter C4).
                // Revalidated when the build starts (review r5 #3): stale requests and aborted ones never load.
                if (DictionaryMicroJudge.resident || android.os.SystemClock.elapsedRealtime() - received > PREPARE_START_WINDOW_MS ||
                    DictionaryMicroJudge.prepareAborted(prepareId)
                ) { publish(callback, false); return@microSubmit }
                // Memory is rechecked when the build actually starts, not only when it was asked for (review r3 #4).
                if (!DictionaryMemoryAdmission.allowsWarmup(this@DictionaryEngineService, ROUTE_MICRO)) { publish(callback, false); return@microSubmit }
                val bound = deadline.arm(MICRO_PREPARE_BOUND_MS, ::stopOwnProcess)
                val ready = try {
                    runCatching { DictionaryMicroJudge.prepare(this@DictionaryEngineService, modelLock, prepareId, mayStart, commit) }.getOrDefault(false)
                } finally { bound.cancel() }
                publish(callback, ready)
            }
            if (!queued) publish(callback, null)
        }

        override fun warmUseFor(route: String?, key: String?, callback: IDictionaryEditResult?) {
            if (callback == null) return
            if (route != ROUTE_MICRO) { warmS1(key, callback); return }
            if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE || !inEngineProcess() || key.isNullOrBlank()) { publish(callback, null); return }
            val queued = microSubmit {
                val bound = deadline.arm(MICRO_WARM_BOUND_MS, ::stopOwnProcess)
                val primed = try {
                    val lease = microLease ?: modelLock.shared(LEASE_WAIT_MS)
                    microLease = lease
                    // Headroom is rechecked inside the cold-load branch, after verification (review r13 #1, r14 #1); a
                    // memory refusal is an abstention (null), never a cache failure (false) that re-verifies (r14 #2).
                    if (lease == null) false else runCatching {
                        DictionaryMicroJudge.warm(this@DictionaryEngineService, DictionaryFiles.microAdapter(this@DictionaryEngineService), key) {
                            DictionaryMemoryAdmission.allowsWarmup(this@DictionaryEngineService, ROUTE_MICRO)
                        }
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
            if (route != ROUTE_MICRO) { checkS1(key, word, original, rewritten, deadlineElapsedMs, callback); return }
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
            // Worker admission floor (measured p95 score plus margin), on receipt and again when the task starts, since it
            // can wait behind a warm-up or a cache build; the deadline kill is armed only when scoring starts (refuter C2).
            if (remaining !in MICRO_WORKER_FLOOR_MS..DICTIONARY_USE_BUDGET_MS || !microActive.compareAndSet(false, true)) { publish(callback, null); return }
            val queued = microSubmit {
                val left = deadlineElapsedMs - SystemClock.elapsedRealtime()
                if (left < MICRO_WORKER_FLOOR_MS || !DictionaryMicroJudge.ownedBy(key)) {
                    microActive.set(false)
                    publish(callback, null)
                    return@microSubmit
                }
                val bound = deadline.arm(left, ::stopOwnProcess)
                val result = runCatching { DictionaryMicroJudge.decide(this@DictionaryEngineService, key, word, original, rewritten) }.getOrNull()
                if (bound.cancel()) {
                    microActive.set(false)
                    publish(callback, result)
                }
                // The decision is published; the state it used (its own take's, checked above) is freed with its own bound.
                val cleanup = deadline.arm(MICRO_CLEANUP_BOUND_MS, ::stopOwnProcess)
                try { DictionaryMicroJudge.unload() } finally { cleanup.cancel(); microLease?.release(); microLease = null }
            }
            if (!queued) { microActive.set(false); publish(callback, null) }
        }

        override fun retireWarmFor(route: String?, key: String?) {
            if (route != ROUTE_MICRO) { retireS1(key); return }
            if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE || !inEngineProcess() || key.isNullOrBlank()) return
            microSubmit {
                if (DictionaryMicroJudge.ownedBy(key)) {
                    val cleanup = deadline.arm(MICRO_CLEANUP_BOUND_MS, ::stopOwnProcess)
                    try { DictionaryMicroJudge.unload() } finally { cleanup.cancel(); microLease?.release(); microLease = null }
                }
            }
        }
    }

    /** S1 take-start warm-up for [key] (B1, keyed and counted before it is queued, review r1 #3). */
    private fun warmS1(key: String?, callback: IDictionaryEditResult) {
        if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE || !inEngineProcess() || key.isNullOrBlank()) { publish(callback, null); return }
        val queued = s1Submit {
            // Another take's warm state is that take's to retire, never this one's (refuter C4).
            if (s1WarmKey != null && s1WarmKey != key) { publish(callback, false); return@s1Submit }
            val bound = deadline.arm(S1_WARM_BOUND_MS, ::stopOwnProcess)
            val warmed = try {
                val lease = s1Lease ?: modelLock.shared(LEASE_WAIT_MS)
                s1Lease = lease
                // Headroom is rechecked inside the cold-load branch, after verification (review r13 #1, r14 #1).
                val result: Boolean? = if (lease == null) false else runCatching {
                    DictionaryUseJudge.warm(this@DictionaryEngineService) {
                        DictionaryMemoryAdmission.allowsWarmup(this@DictionaryEngineService, ROUTE_S1)
                    }
                }.getOrDefault(false)
                result.also { ok ->
                    if (ok == true) s1WarmKey = key else { runCatching { DictionaryUseJudge.retire() }; lease?.release(); s1Lease = null; s1WarmKey = null }
                }
            } finally { bound.cancel() }
            publish(callback, warmed)
        }
        if (!queued) publish(callback, null)
    }

    /** One S1 decision on the state warmed for [key]; any other key abstains (no cold load inside the budget). */
    private fun checkS1(key: String?, word: String?, original: String?, rewritten: String?, deadlineElapsedMs: Long, callback: IDictionaryEditResult) {
        if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE || !inEngineProcess() || key.isNullOrBlank() ||
            word.isNullOrBlank() || original.isNullOrBlank() || rewritten.isNullOrBlank() ||
            word.length > 96 || original.length > 500 || rewritten.length > 500 ||
            listOf(word, original, rewritten).any { "<|" in it || '\n' in it || '\r' in it }
        ) {
            publish(callback, null)
            return
        }
        DictionaryStageClock.mark("use_received")
        runDecision(deadlineElapsedMs, DICTIONARY_USE_BUDGET_MS, callback, S1_WORKER_FLOOR_MS) {
            if (s1WarmKey != key) return@runDecision null
            val lease = s1Lease
            s1Lease = null
            s1WarmKey = null
            // The decision always unloads, so its lease ends with it.
            try { DictionaryUseJudge.decide(this@DictionaryEngineService, word, original, rewritten) } finally { lease?.release() }
        }
    }

    /** Releases the S1 state warmed for [key]; a no-op for any other key. */
    private fun retireS1(key: String?) {
        if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE || !inEngineProcess() || key == null) return
        s1Submit {
            if (s1WarmKey == key) {
                val cleanup = deadline.arm(MICRO_CLEANUP_BOUND_MS, ::stopOwnProcess)
                try { runCatching { DictionaryUseJudge.retire() } } finally { cleanup.cancel(); s1Lease?.release(); s1Lease = null; s1WarmKey = null }
            }
        }
    }

    /** Counts [task] before queueing it on the S1 and edit worker; false when the service is ending. */
    private fun s1Submit(task: () -> Unit): Boolean = synchronized(microGate) {
        if (microDestroyed) return false
        s1Pending++
        try {
            worker.execute { try { task() } finally { synchronized(microGate) { s1Pending-- } } }
            true
        } catch (_: RejectedExecutionException) {
            s1Pending--
            false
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

    /**
     * One decision on the S1 and edit worker. Admission happens twice (refuter C2): on receipt, and again when the task
     * STARTS, since it can wait behind a warm-up; the deadline kill is armed only once the decision actually runs.
     */
    private fun runDecision(
        deadlineElapsedMs: Long,
        budgetMs: Long,
        callback: IDictionaryEditResult,
        floorMs: Long,
        decide: () -> Boolean?,
    ) {
        val remaining = deadlineElapsedMs - SystemClock.elapsedRealtime()
        if (remaining !in floorMs..budgetMs || !active.compareAndSet(false, true)) {
            publish(callback, null)
            return
        }
        try {
            worker.execute {
                val left = deadlineElapsedMs - SystemClock.elapsedRealtime()
                if (left < floorMs) {
                    active.set(false)
                    publish(callback, null)
                    return@execute
                }
                val bound = deadline.arm(left, ::stopOwnProcess)
                val result = runCatching { decide() }.getOrNull()
                if (bound.cancel()) {
                    active.set(false)
                    publish(callback, result)
                }
            }
        } catch (_: RejectedExecutionException) {
            active.set(false)
            publish(callback, null)
        }
    }

    override fun onCreate() {
        super.onCreate()
        DictionaryStageClock.mark("worker_created")
    }

    override fun onBind(intent: Intent?): IBinder? =
        engine.takeIf { BuildConfig.DICTIONARY_LEARNING_AVAILABLE && inEngineProcess() }

    override fun onDestroy() {
        val busy = synchronized(microGate) {
            microDestroyed = true
            microPending > 0 || s1Pending > 0 || DictionaryMicroJudge.resident || s1WarmKey != null
        }
        // Native state or a queued operation is never cleaned up here: end the process instead (B6-R9, review r1 #3).
        if (busy || active.get() || microActive.get()) stopOwnProcess()
        microWorker.shutdownNow()
        worker.shutdownNow()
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
