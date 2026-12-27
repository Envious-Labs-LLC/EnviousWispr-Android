package com.envi.wispr.dictionary

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import com.envi.wispr.models.EngineBindings
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** The edit judge's probability that [candidate] is a vocabulary correction, or null for no decision. */
internal suspend fun scoreDictionaryEdit(
    context: Context,
    candidate: FinishedEditCandidate,
    canSend: () -> Boolean,
    endAt: Long = SystemClock.elapsedRealtime() + DICTIONARY_EDIT_BUDGET_MS,
): Double? {
    // `:dictionaryEdit` ends after every reply and on cancellation, so its death marks the judge's end (EditJudgeLiveness).
    return engineReply<Double>(context, endAt, canSend, EngineBindings.Engine.DICTIONARY_EDIT) { engine, deadline, reply ->
        EditJudgeLiveness.sent(engine.asBinder(), deadline)
        val callback = object : IDictionaryEditScore.Stub() {
            override fun scored(decided: Boolean, probability: Double) {
                reply(probability.takeIf { decided && it.isFinite() && it in 0.0..1.0 })
            }
        }
        engine.judgeEditScored(candidate.original, candidate.replacement, candidate.context, deadline, callback)
    }
}

/**
 * Whether a judge [score] saves a fix: strong evidence (Send, the next dictation, the caret leaving the fix) needs the Mac
 * reference threshold, weak evidence (a pause, leaving the field, the deadline) the Mac weak-evidence one (#3101).
 */
internal fun judgeAccepts(score: Double, strong: Boolean): Boolean =
    score >= if (strong) MAC_REFERENCE_THRESHOLD else WEAK_EVIDENCE_THRESHOLD

/**
 * #589: whether an edit judge may still be loading or scoring in `:dictionaryEdit`. The judge runs natively until its
 * process ends (after every reply, on cancellation, or at its deadline), so the end is that process's death. A take
 * skips its checker warm-up until then. Bounded by the judge's own deadline plus
 * margin, in case a death notice never arrives.
 */
internal object EditJudgeLiveness {
    private const val DEATH_MARGIN_MS = 1_000L

    /** One judge request; only its own process's death clears it. */
    class Request internal constructor(val busyUntil: Long)

    private val current = java.util.concurrent.atomic.AtomicReference<Request?>(null)

    fun sent(binder: android.os.IBinder, deadline: Long): Request {
        val request = Request(deadline + DEATH_MARGIN_MS)
        current.set(request)
        // Already dead: linkToDeath throws, and that is the end of its work.
        runCatching { binder.linkToDeath({ ended(request) }, 0) }.onFailure { ended(request) }
        return request
    }

    fun ended(request: Request) { current.compareAndSet(request, null) }

    val busy: Boolean get() = current.get()?.let { SystemClock.elapsedRealtime() < it.busyUntil } == true
}

internal suspend fun checkDictionaryUse(
    context: Context,
    word: String,
    original: String,
    rewritten: String,
    use: LearnedUseRoute,
    endAt: Long = SystemClock.elapsedRealtime() + DICTIONARY_USE_BUDGET_MS,
    canSend: () -> Boolean = { true },
): Boolean? =
    dictionaryDecision(context, endAt, canSend) { engine, deadline, callback ->
        engine.checkUseFor(use.route, use.key, word, original, rewritten, deadline, callback)
    }

/**
 * The app's dispatch rule for a later-use check: only a checker its warm-up confirmed for this take, with the take's
 * authorization still valid and the measured budget left (B6-R9, review r2 #9). Checked before binding and again at the
 * Binder send; the replayed-take bench applies the same rule (review r17 #1).
 */
internal fun learnedUseDispatchAllowed(use: LearnedUseRoute, deadline: Long): Boolean =
    DictionaryConsent.useTokenValid(use.route, use.token) && use.ready.get() &&
        deadline - SystemClock.elapsedRealtime() >= use.dispatchFloorMs

/** Asks `:dictionary` to build the route's private engine cache (EG-1 Micro), outside dictation. True when ready. */
internal suspend fun prepareDictionaryUse(
    context: Context,
    route: String,
    timeoutMs: Long,
    canSend: () -> Boolean = { true },
    mayStart: () -> Boolean = { false },
    commit: (generation: String) -> Boolean = { false },
): Boolean? {
    // The worker asks these synchronously: right before its native load, and to authorize and perform its commit (r8, r9 #1).
    val gate = object : IDictionaryPrepareGate.Stub() {
        override fun mayStart(): Boolean = runCatching { mayStart() }.getOrDefault(false)
        override fun commit(generation: String?): Boolean = runCatching { generation != null && commit(generation) }.getOrDefault(false)
    }
    return dictionaryDecision(context, SystemClock.elapsedRealtime() + timeoutMs, canSend) { engine, _, callback ->
        engine.prepareUseGated(route, gate, callback)
    }
}

/** The caller waits for one bounded outcome while the installed worker owns native work. */
private suspend fun dictionaryDecision(
    context: Context,
    endAt: Long,
    canSend: () -> Boolean,
    target: EngineBindings.Engine = EngineBindings.Engine.DICTIONARY,
    send: (IDictionaryEngine, Long, IDictionaryEditResult) -> Unit,
): Boolean? = engineReply(context, endAt, canSend, target) { engine, deadline, reply ->
    send(engine, deadline, object : IDictionaryEditResult.Stub() {
        override fun finished(decided: Boolean, approved: Boolean) = reply(if (decided) approved else null)
    })
}

/** Binds [target], sends one request, and waits a bounded time for its one reply (null: none, or no decision). */
private suspend fun <T : Any> engineReply(
    context: Context,
    endAt: Long,
    canSend: () -> Boolean,
    target: EngineBindings.Engine,
    send: (IDictionaryEngine, Long, reply: (T?) -> Unit) -> Unit,
): T? = withTimeoutOrNull(endAt - SystemClock.elapsedRealtime()) {
    suspendCancellableCoroutine { continuation ->
        val main = Handler(Looper.getMainLooper())
        lateinit var connection: ServiceConnection
        fun finish(result: T?) {
            EngineBindings.unbind(connection)
            if (continuation.isActive) continuation.resume(result)
        }
        val reply: (T?) -> Unit = { result -> main.post { finish(result) } }
        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder == null || !continuation.isActive || !canSend()) {
                    finish(null)
                    return
                }
                val engine = IDictionaryEngine.Stub.asInterface(binder)
                runCatching { send(engine, endAt, reply) }
                    .onFailure { finish(null) }
            }

            override fun onServiceDisconnected(name: ComponentName?) = finish(null)
            override fun onBindingDied(name: ComponentName?) = finish(null)
            override fun onNullBinding(name: ComponentName?) = finish(null)
        }
        continuation.invokeOnCancellation { main.post { EngineBindings.unbind(connection) } }
        if (!canSend() ||
            !EngineBindings.bind(context, target, connection, Context.BIND_AUTO_CREATE) { finish(null) }
        ) {
            finish(null)
        }
    }
}

/** Off: asks `:dictionary` to drop a queued or running EG-1 Micro cache build (it stops before loading or before committing). */
internal fun abortDictionaryPrepare(context: Context) {
    val main = Handler(Looper.getMainLooper())
    main.post {
        lateinit var connection: ServiceConnection
        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                runCatching { IDictionaryEngine.Stub.asInterface(binder).abortPrepare() }
                EngineBindings.unbind(connection)
            }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        // Bind only if the worker already runs: an abort never starts the process.
        if (!EngineBindings.bind(context.applicationContext, EngineBindings.Engine.DICTIONARY, connection, 0) {}) EngineBindings.unbind(connection)
    }
}
