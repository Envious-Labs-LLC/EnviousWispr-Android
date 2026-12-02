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

internal suspend fun judgeDictionaryEdit(
    context: Context,
    candidate: FinishedEditCandidate,
    canSend: () -> Boolean,
    endAt: Long = SystemClock.elapsedRealtime() + DICTIONARY_EDIT_BUDGET_MS,
): Boolean? =
    dictionaryDecision(context, endAt, canSend) { engine, deadline, callback ->
        engine.judgeEdit(candidate.original, candidate.replacement, candidate.context, deadline, callback)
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
    send: (IDictionaryEngine, Long, IDictionaryEditResult) -> Unit,
): Boolean? = withTimeoutOrNull(endAt - SystemClock.elapsedRealtime()) {
    suspendCancellableCoroutine { continuation ->
        val main = Handler(Looper.getMainLooper())
        lateinit var connection: ServiceConnection
        fun finish(result: Boolean?) {
            EngineBindings.unbind(connection)
            if (continuation.isActive) continuation.resume(result)
        }
        val callback = object : IDictionaryEditResult.Stub() {
            override fun finished(decided: Boolean, approved: Boolean) {
                main.post { finish(if (decided) approved else null) }
            }
        }
        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (!continuation.isActive || !canSend()) {
                    finish(null)
                    return
                }
                val engine = IDictionaryEngine.Stub.asInterface(binder)
                runCatching { send(engine, endAt, callback) }
                    .onFailure { finish(null) }
            }

            override fun onServiceDisconnected(name: ComponentName) = finish(null)
            override fun onBindingDied(name: ComponentName) = finish(null)
            override fun onNullBinding(name: ComponentName) = finish(null)
        }
        continuation.invokeOnCancellation { main.post { EngineBindings.unbind(connection) } }
        if (!canSend() ||
            !EngineBindings.bind(context, EngineBindings.Engine.DICTIONARY, connection, Context.BIND_AUTO_CREATE) { finish(null) }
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
