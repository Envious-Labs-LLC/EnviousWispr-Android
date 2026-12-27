package com.envi.wispr.models

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import com.envi.wispr.asr.AsrService
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.debug.DebugLogger
import com.envi.wispr.polish.IPolishLoadObserver
import com.envi.wispr.polish.PolishService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * #108 plan §18.1, §19: every main-process binding to an engine service goes through here. A bind is refused while
 * [ModelSwapGate] is closed, and a swap revokes every binding at once, telling each owner, so no owner can keep an
 * engine process alive (or have Android re-create its service) across a model-folder write. Owners: `PipelineBindings`,
 * `EngineWarmUp`, `SpeechModelKeepAlive`, `ProcessingCheckClient`.
 *
 * #711: also owns EG-1 Micro's bounded cold weight-cache completion hold across short-take teardown, continuous
 * `:polish` retirement tracking (`IBinder.linkToDeath` + `IPolishLoadObserver.onOrderlyRuntimeClosed`), and shared
 * speech admission exclusion so Memory Saver `#639` never overlaps `:asr` and `:polish`.
 */
internal object EngineBindings {
    private const val TAG = "EngineBindings"
    internal const val EXIT_WAIT_MS = PolishService.ORDERLY_CLOSE_BOUND_MS + 1_000L

    enum class Engine(val service: Class<*>, val processSuffix: String) {
        SPEECH(AsrService::class.java, ":asr"),
        POLISH(PolishService::class.java, ":polish"),
        DICTIONARY(com.envi.wispr.dictionary.DictionaryEngineService::class.java, ":dictionary"),
        DICTIONARY_EDIT(com.envi.wispr.dictionary.DictionaryEditService::class.java, ":dictionaryEdit"),
    }

    internal enum class BindDisposition { BOUND_IMMEDIATE, DEFERRED, REFUSED }

    private enum class State {
        /** Queued behind an active `:polish` retirement; `bindService` has NOT been called yet. */
        QUEUED,
        /** `bindService` was called and awaiting the first connection callback; the owner still holds the binding. */
        CONNECTING,
        /** The owner unbound before the first callback arrived (or swap cancelled a queued bind); release on arrival without notifying. */
        RELEASING,
        /** First callback arrived (connected or disconnected); safe to unbind and forget immediately. */
        SETTLED,
    }

    private class Held(
        val context: Context,
        val engine: Engine,
        val wrapper: ServiceConnection,
        val onRevoked: () -> Unit,
        val onBindFailed: () -> Unit,
        val onDeferredBound: () -> Unit,
        initialState: State,
    ) {
        @Volatile var state: State = initialState
        @Volatile var binder: IBinder? = null
        @Volatile var coldBuildStartedAtMs: Long? = null
        @Volatile var coldBuildMemorySaver: Boolean = false
        @Volatile var coldCacheTracked: Boolean = false
        @Volatile var coldBuildFinished: Boolean = false
    }

    private class ColdHold(
        val origin: Held,
        val context: Context,
        val wrapper: ServiceConnection,
        val binder: IBinder,
        val memorySaver: Boolean,
        val cancelTimer: () -> Unit,
    )

    private class PendingBind(
        val connection: ServiceConnection,
        val record: Held,
        val intent: Intent,
        val flags: Int,
    )

    private class RetiringPolish(val binder: IBinder) {
        val signal = CountDownLatch(1)
        @Volatile var recipient: IBinder.DeathRecipient? = null
        @Volatile var released = false
        @Volatile var waiting = false
        val pending = mutableListOf<PendingBind>()
    }

    private val held = ConcurrentHashMap<ServiceConnection, Held>()

    /**
     * Every engine binder seen, kept after its owner unbinds: an engine may still be finishing work then
     * (`AsrService.onDestroy` queues its release behind it), and the swap waits for that binder's death too.
     */
    private val observed = ConcurrentHashMap.newKeySet<IBinder>()

    private val holdLock = Any()
    private var coldHold: ColdHold? = null
    private var retiring: RetiringPolish? = null

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val defaultHoldScheduler: ScheduledExecutorService by lazy {
        ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "EngineColdHold").apply { isDaemon = true }
        }.apply {
            setKeepAliveTime(15L, TimeUnit.SECONDS)
            allowCoreThreadTimeOut(true)
            removeOnCancelPolicy = true
        }
    }
    private val defaultExitExecutor: ThreadPoolExecutor by lazy {
        ThreadPoolExecutor(1, 1, 15L, TimeUnit.SECONDS, LinkedBlockingQueue()) { runnable ->
            Thread(runnable, "EngineExitWait").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }
    }

    @Volatile private var clock: () -> Long = SystemClock::elapsedRealtime
    @Volatile private var exitWaitMs: Long = EXIT_WAIT_MS
    @Volatile private var binderAlive: (IBinder) -> Boolean = { it.isBinderAlive }
    @Volatile private var linkDeath: (IBinder, IBinder.DeathRecipient) -> Boolean = { binder, recipient ->
        runCatching { binder.linkToDeath(recipient, 0); true }.getOrDefault(false)
    }
    @Volatile private var unlinkDeath: (IBinder, IBinder.DeathRecipient) -> Unit = { binder, recipient ->
        runCatching { binder.unlinkToDeath(recipient, 0) }
    }
    @Volatile private var postToMain: (Runnable) -> Unit = { runnable -> mainHandler.post(runnable) }
    @Volatile private var scheduleHoldTimeout: (Long, Runnable) -> (() -> Unit) = ::defaultScheduleTimeout
    @Volatile private var runOffMain: (Runnable) -> Unit = { runnable -> defaultExitExecutor.execute(runnable) }
    @Volatile private var bindEngineFn: (Context, Engine, Intent, ServiceConnection, Int) -> Boolean = { context, _, intent, conn, flags ->
        context.bindService(intent, conn, flags)
    }

    private fun defaultScheduleTimeout(delayMs: Long, action: Runnable): () -> Unit {
        val future: ScheduledFuture<*> = defaultHoldScheduler.schedule(action, delayMs, TimeUnit.MILLISECONDS)
        return {
            future.cancel(false)
            Unit
        }
    }

    /**
     * Binds [connection] to [engine] unless a swap holds the gate. [onRevoked] runs on the main thread when a swap
     * unbinds it, so the owner can forget the binding (an explicit unbind never calls `onServiceDisconnected`).
     * [speechEngine] lets a newly created `:asr` start loading the right model before the request arrives (#644).
     */
    fun bind(
        context: Context,
        engine: Engine,
        connection: ServiceConnection,
        flags: Int,
        speechEngine: SpeechEngine? = null,
        onBindFailed: (() -> Unit)? = null,
        onRevoked: () -> Unit = {},
    ): Boolean = bindForResult(
        context = context,
        engine = engine,
        connection = connection,
        flags = flags,
        speechEngine = speechEngine,
        revokeColdPolishHold = null,
        onDeferredBound = {},
        onBindFailed = onBindFailed,
        onRevoked = onRevoked,
    ) != BindDisposition.REFUSED

    internal fun bindForResult(
        context: Context,
        engine: Engine,
        connection: ServiceConnection,
        flags: Int,
        speechEngine: SpeechEngine? = null,
        revokeColdPolishHold: Boolean? = null,
        onDeferredBound: () -> Unit = {},
        onBindFailed: (() -> Unit)? = null,
        onRevoked: () -> Unit = {},
    ): BindDisposition =
        ModelSwapGate.main.ifOpen {
            // A connection still waiting on its earlier bind's arrival is not reused until that one is released.
            if (held.containsKey(connection)) return@ifOpen BindDisposition.REFUSED
            if (engine == Engine.SPEECH) {
                val revokedHold = synchronized(holdLock) {
                    val hold = coldHold
                    val shouldRevoke = revokeColdPolishHold ?: (hold?.memorySaver == true)
                    if (shouldRevoke && hold != null) {
                        extractColdHoldLocked()
                    } else null
                }
                revokedHold?.let { runCatching { it.context.unbindService(it.wrapper) } }
            }

            lateinit var record: Held
            val wrapper = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    binder?.let { observed.add(it); record.binder = it }
                    if (dropColdHoldForWrapper(this)) return
                    val release = synchronized(record) {
                        if (record.state == State.RELEASING) true
                        else {
                            record.state = State.SETTLED
                            false
                        }
                    }
                    if (release) {
                        forget(connection, record)
                        return
                    }
                    if (held[connection] !== record) return
                    connection.onServiceConnected(name, binder)
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    if (dropColdHoldForWrapper(this)) return
                    val release = synchronized(record) {
                        if (record.state == State.RELEASING) true
                        else {
                            record.state = State.SETTLED
                            false
                        }
                    }
                    if (release) {
                        forget(connection, record)
                        return
                    }
                    if (held[connection] === record) connection.onServiceDisconnected(name)
                }

                // Terminal: no connection follows, so the record goes before the owner hears, whichever came first.
                override fun onBindingDied(name: ComponentName?) {
                    if (dropColdHoldForWrapper(this)) return
                    val notify = synchronized(record) { record.state != State.RELEASING }
                    if (forget(connection, record) && notify) connection.onBindingDied(name)
                }

                override fun onNullBinding(name: ComponentName?) {
                    if (dropColdHoldForWrapper(this)) return
                    val notify = synchronized(record) { record.state != State.RELEASING }
                    if (forget(connection, record) && notify) connection.onNullBinding(name)
                }
            }

            val intent = Intent(context, engine.service)
            speechEngine?.let { intent.putExtra(AsrService.EXTRA_ENGINE, it.id) }
            val failCallback = onBindFailed ?: onRevoked

            val queued = if (engine == Engine.SPEECH || engine == Engine.POLISH) {
                synchronized(holdLock) {
                    val activeRetiring = retiring
                    if (activeRetiring == null || activeRetiring.released) {
                        null
                    } else {
                        record = Held(
                            context = context,
                            engine = engine,
                            wrapper = wrapper,
                            onRevoked = onRevoked,
                            onBindFailed = failCallback,
                            onDeferredBound = onDeferredBound,
                            initialState = State.QUEUED,
                        )
                        held[connection] = record
                        activeRetiring.pending += PendingBind(connection, record, intent, flags)
                        val startWatchdog = if (!activeRetiring.waiting) {
                            activeRetiring.waiting = true
                            true
                        } else false
                        activeRetiring to startWatchdog
                    }
                }
            } else null

            if (queued != null) {
                val (targetRetiring, startWatchdog) = queued
                if (startWatchdog) runOffMain(Runnable { awaitRetirement(targetRetiring) })
                return@ifOpen BindDisposition.DEFERRED
            }

            record = Held(
                context = context,
                engine = engine,
                wrapper = wrapper,
                onRevoked = onRevoked,
                onBindFailed = failCallback,
                onDeferredBound = onDeferredBound,
                initialState = State.CONNECTING,
            )
            held[connection] = record
            val bound = runCatching { bindEngineFn(context, engine, intent, wrapper, flags) }.getOrDefault(false)
            if (!bound) {
                held.remove(connection, record)
                // Android asks for an unbind even when the bind was refused or threw.
                runCatching { context.unbindService(wrapper) }
                BindDisposition.REFUSED
            } else {
                BindDisposition.BOUND_IMMEDIATE
            }
        } ?: BindDisposition.REFUSED

    /**
     * Creates a one-way observer bound to the caller's currently settled `:polish` connection record so late
     * completions or disconnects on an earlier take never cancel a newer take's hold (#711).
     */
    fun createColdCacheObserver(connection: ServiceConnection): IPolishLoadObserver? {
        val targetRecord = held[connection] ?: return null
        return object : IPolishLoadObserver.Stub() {
            override fun onColdCacheLoadFinished() = onColdBuildEndedFor(targetRecord)
            override fun onOrderlyRuntimeClosed() = confirmRetiredForBinder(targetRecord.binder)
        }
    }

    /**
     * Marks an active dictation take's `:polish` binding as owning a cold EG-1 Micro weight-cache build so short-take
     * teardown may transfer it into the bounded post-take hold if the load is still unfinished (#711).
     */
    fun armColdCacheBuild(connection: ServiceConnection, memorySaver: Boolean): Boolean {
        val record = held[connection] ?: return false
        return synchronized(holdLock) {
            synchronized(record) {
                if (held[connection] !== record ||
                    record.state != State.SETTLED ||
                    record.engine != Engine.POLISH ||
                    record.binder == null
                ) {
                    return@synchronized false
                }
                record.coldCacheTracked = true
                record.coldBuildMemorySaver = memorySaver
                if (!record.coldBuildFinished && record.coldBuildStartedAtMs == null) {
                    record.coldBuildStartedAtMs = clock()
                }
                true
            }
        }
    }

    /** Clears pending cold-cache arming on warm-up failure or when EG-1 already has a built cache. */
    fun clearColdCacheBuild(connection: ServiceConnection) {
        val holdToUnbind = synchronized(holdLock) {
            val record = held[connection]
            if (record != null) {
                synchronized(record) {
                    record.coldBuildStartedAtMs = null
                    record.coldCacheTracked = false
                }
            }
            val hold = coldHold
            if (hold != null && (record == null || hold.origin === record)) {
                extractColdHoldLocked()
            } else null
        }
        holdToUnbind?.let { runCatching { it.context.unbindService(it.wrapper) } }
    }

    /** Revokes any active post-take cold-cache completion hold and tracks `:polish` retirement until confirmed exit. */
    fun revokeColdCacheHold(reason: String = "revoked") {
        val hold = synchronized(holdLock) { extractColdHoldLocked() } ?: return
        DebugLogger.log(TAG, "Revoking cold EG-1 cache hold ($reason)")
        runCatching { hold.context.unbindService(hold.wrapper) }
    }

    /** The owner's own unbind; a binding a swap already revoked is a no-op. */
    fun unbind(connection: ServiceConnection) {
        val record = held[connection] ?: return
        var handled = false
        val promoted = synchronized(holdLock) {
            val stateOutcome = synchronized(record) {
                when (record.state) {
                    State.QUEUED -> {
                        record.state = State.RELEASING
                        retiring?.pending?.removeIf { it.connection === connection && it.record === record }
                        held.remove(connection, record)
                        handled = true
                        true
                    }
                    State.CONNECTING -> {
                        // Unbinding now would not stop Android creating the service; release it when the connection arrives.
                        record.state = State.RELEASING
                        handled = true
                        true
                    }
                    State.RELEASING -> {
                        handled = true
                        true
                    }
                    State.SETTLED -> false
                }
            }
            if (stateOutcome) return@synchronized false

            val activeRecordBinder = record.binder
            val onlyPolishBinding = held.values.none { it !== record && it.engine == Engine.POLISH }
            val startedAtMs = record.coldBuildStartedAtMs
            val remainingMs = if (startedAtMs != null) startedAtMs + PolishService.MODEL_LOAD_DEADLINE_MS - clock() else 0L
            val finished = record.coldBuildFinished
            val existingRetiring = retiring
            if (record.engine == Engine.POLISH &&
                onlyPolishBinding &&
                !finished &&
                remainingMs > 0L &&
                coldHold == null &&
                (existingRetiring == null || existingRetiring.released) &&
                activeRecordBinder != null &&
                binderAlive(activeRecordBinder) &&
                held.remove(connection, record)
            ) {
                lateinit var hold: ColdHold
                val cancelTimer = scheduleHoldTimeout(remainingMs, Runnable {
                    val expired = synchronized(holdLock) {
                        if (coldHold === hold) extractColdHoldLocked() else null
                    }
                    if (expired != null) {
                        DebugLogger.warn(TAG, "Cold EG-1 cache hold hit deadline (${PolishService.MODEL_LOAD_DEADLINE_MS}ms); releasing")
                        runCatching { expired.context.unbindService(expired.wrapper) }
                    }
                })
                hold = ColdHold(
                    origin = record,
                    context = record.context,
                    wrapper = record.wrapper,
                    binder = activeRecordBinder,
                    memorySaver = record.coldBuildMemorySaver,
                    cancelTimer = cancelTimer,
                )
                coldHold = hold
                true
            } else {
                false
            }
        }
        if (handled || promoted) return
        forget(connection, record)
    }

    private fun forget(connection: ServiceConnection, record: Held): Boolean {
        val removed = synchronized(holdLock) {
            val didRemove = held.remove(connection, record)
            if (didRemove &&
                record.engine == Engine.POLISH &&
                record.coldCacheTracked &&
                held.values.none { it.engine == Engine.POLISH }
            ) {
                record.binder?.let { beginRetiringLocked(it) }
            }
            didRemove
        }
        if (removed) runCatching { record.context.unbindService(record.wrapper) }
        return removed
    }

    private fun onColdBuildEndedFor(targetRecord: Held) {
        val holdToUnbind = synchronized(holdLock) {
            synchronized(targetRecord) {
                targetRecord.coldBuildFinished = true
                targetRecord.coldBuildStartedAtMs = null
            }
            val hold = coldHold
            if (hold != null && hold.origin === targetRecord) {
                extractColdHoldLocked()
            } else null
        }
        holdToUnbind?.let { runCatching { it.context.unbindService(it.wrapper) } }
    }

    private fun dropColdHoldForWrapper(wrapper: ServiceConnection): Boolean {
        val hold = synchronized(holdLock) {
            val current = coldHold
            if (current != null && current.wrapper === wrapper) extractColdHoldLocked() else null
        } ?: return false
        runCatching { hold.context.unbindService(hold.wrapper) }
        return true
    }

    private fun extractColdHoldLocked(): ColdHold? {
        val hold = coldHold ?: return null
        coldHold = null
        hold.cancelTimer()
        if (held.values.none { it.engine == Engine.POLISH }) {
            beginRetiringLocked(hold.binder)
        }
        return hold
    }

    private fun beginRetiringLocked(binder: IBinder): RetiringPolish? {
        val existing = retiring
        if (existing != null && !existing.released && existing.binder === binder) return existing
        val next = RetiringPolish(binder)
        if (existing != null && !existing.released) {
            next.pending.addAll(existing.pending)
            existing.pending.clear()
            existing.released = true
            existing.signal.countDown()
            unlinkRecipient(existing)
        }
        val recipient = IBinder.DeathRecipient { confirmRetired(next) }
        next.recipient = recipient
        val linked = linkDeath(binder, recipient)
        if (!linked || !binderAlive(binder)) {
            unlinkDeath(binder, recipient)
            next.released = true
            next.signal.countDown()
            val orphaned = next.pending.toList()
            next.pending.clear()
            retiring = null
            if (orphaned.isNotEmpty()) postToMain(Runnable { drainPending(orphaned, expired = false) })
            return null
        }
        retiring = next
        return next
    }

    private fun confirmRetiredForBinder(binder: IBinder?) {
        if (binder == null) return
        val match = synchronized(holdLock) {
            val current = retiring
            if (current != null && !current.released && current.binder === binder) current else null
        } ?: return
        confirmRetired(match)
    }

    private fun confirmRetired(target: RetiringPolish) {
        val toDrain: List<PendingBind>
        synchronized(holdLock) {
            if (target.released) return
            target.released = true
            target.signal.countDown()
            toDrain = target.pending.toList()
            target.pending.clear()
            if (retiring === target) retiring = null
        }
        unlinkRecipient(target)
        if (toDrain.isNotEmpty()) {
            postToMain(Runnable { drainPending(toDrain, expired = false) })
        }
    }

    private fun unlinkRecipient(target: RetiringPolish) {
        val r = target.recipient ?: return
        target.recipient = null
        unlinkDeath(target.binder, r)
    }

    private fun awaitRetirement(target: RetiringPolish) {
        val done = runCatching { target.signal.await(exitWaitMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (done || target.released) return
        val timedOut: List<PendingBind>
        synchronized(holdLock) {
            if (target.released) return
            // Keep `retiring` active until binderDied or onOrderlyRuntimeClosed confirms release (#711).
            target.waiting = false
            timedOut = target.pending.toList()
            target.pending.clear()
        }
        DebugLogger.warn(TAG, "Timed out waiting ${exitWaitMs}ms for polish retirement; failing queued binds without opening ASR")
        if (timedOut.isNotEmpty()) {
            postToMain(Runnable { drainPending(timedOut, expired = true) })
        }
    }

    private fun drainPending(items: List<PendingBind>, expired: Boolean) {
        items.forEach { item ->
            if (expired) {
                val shouldFail = synchronized(item.record) {
                    if (item.record.state == State.QUEUED) {
                        item.record.state = State.RELEASING
                        true
                    } else false
                }
                if (held.remove(item.connection, item.record) && shouldFail) {
                    runCatching { item.record.onBindFailed() }
                }
                return@forEach
            }
            val bound = ModelSwapGate.main.ifOpen {
                val admitted = synchronized(item.record) {
                    if (item.record.state != State.QUEUED || held[item.connection] !== item.record) {
                        false
                    } else {
                        item.record.state = State.CONNECTING
                        true
                    }
                }
                if (!admitted) return@ifOpen null
                val ok = runCatching {
                    bindEngineFn(item.record.context, item.record.engine, item.intent, item.record.wrapper, item.flags)
                }.getOrDefault(false)
                if (!ok) {
                    synchronized(item.record) { item.record.state = State.RELEASING }
                    held.remove(item.connection, item.record)
                    runCatching { item.record.context.unbindService(item.record.wrapper) }
                    false
                } else {
                    true
                }
            }
            when (bound) {
                true -> runCatching { item.record.onDeferredBound() }
                false -> runCatching { item.record.onBindFailed() }
                null -> {
                    val shouldFail = synchronized(item.record) {
                        if (item.record.state == State.QUEUED) {
                            item.record.state = State.RELEASING
                            true
                        } else false
                    }
                    if (held.remove(item.connection, item.record) && shouldFail) {
                        runCatching { item.record.onBindFailed() }
                    }
                }
            }
        }
    }

    /**
     * The swap, with the gate closed: unbinds every holder, posts each owner's [Held.onRevoked], and returns every engine
     * binder still alive, for the death acknowledgement the swap waits on. Null, revoking nothing, while any submitted
     * bind is still awaiting its first callback: its process cannot be identified yet, so the swap waits for the next
     * idle moment. Active `retiring` tracking remains attached across timed-out swaps until confirmed death or close.
     */
    fun revokeAll(post: (Runnable) -> Unit): List<IBinder>? {
        if (held.values.any { it.state == State.CONNECTING || it.state == State.RELEASING }) return null
        val holdToUnbind = synchronized(holdLock) { extractColdHoldLocked() }
        holdToUnbind?.let { runCatching { it.context.unbindService(it.wrapper) } }

        val queuedEntries = held.entries.filter { it.value.state == State.QUEUED }.toList()
        queuedEntries.forEach { (conn, record) ->
            val cancelled = synchronized(holdLock) {
                retiring?.pending?.removeIf { it.connection === conn && it.record === record }
                val moved = synchronized(record) {
                    if (record.state == State.QUEUED) {
                        record.state = State.RELEASING
                        true
                    } else false
                }
                held.remove(conn, record) && moved
            }
            if (cancelled) post(Runnable { record.onRevoked() })
        }

        val records = held.keys.toList().mapNotNull { conn -> held.remove(conn) }
        records.forEach { record ->
            val trackedBinder = record.binder
            if (record.engine == Engine.POLISH && record.coldCacheTracked && trackedBinder != null) {
                synchronized(holdLock) { beginRetiringLocked(trackedBinder) }
            }
            runCatching { record.context.unbindService(record.wrapper) }
            post(Runnable { record.onRevoked() })
        }
        observed.removeIf { !binderAlive(it) }
        val result = observed.toMutableSet()
        synchronized(holdLock) {
            retiring?.binder?.takeIf { binderAlive(it) }?.let { result.add(it) }
        }
        return result.toList()
    }

    internal fun hasColdHoldForTest(): Boolean = synchronized(holdLock) { coldHold != null }

    internal fun isRetiringForTest(): Boolean = synchronized(holdLock) { retiring != null }

    internal fun notifyOrderlyRuntimeClosedForTest(binder: IBinder?) = confirmRetiredForBinder(binder)

    internal fun setHooksForTest(
        clock: (() -> Long)? = null,
        exitWaitMs: Long? = null,
        binderAlive: ((IBinder) -> Boolean)? = null,
        linkDeath: ((IBinder, IBinder.DeathRecipient) -> Boolean)? = null,
        unlinkDeath: ((IBinder, IBinder.DeathRecipient) -> Unit)? = null,
        postToMain: ((Runnable) -> Unit)? = null,
        scheduleHoldTimeout: ((Long, Runnable) -> (() -> Unit))? = null,
        runOffMain: ((Runnable) -> Unit)? = null,
        bindEngine: ((Context, Engine, Intent, ServiceConnection, Int) -> Boolean)? = null,
    ) {
        clock?.let { this.clock = it }
        exitWaitMs?.let { this.exitWaitMs = it }
        binderAlive?.let { this.binderAlive = it }
        linkDeath?.let { this.linkDeath = it }
        unlinkDeath?.let { this.unlinkDeath = it }
        postToMain?.let { this.postToMain = it }
        scheduleHoldTimeout?.let { this.scheduleHoldTimeout = it }
        runOffMain?.let { this.runOffMain = it }
        bindEngine?.let { this.bindEngineFn = it }
    }

    internal fun resetForTest() {
        val holdToUnbind = synchronized(holdLock) {
            val h = coldHold
            coldHold = null
            h?.cancelTimer?.invoke()
            val r = retiring
            retiring = null
            if (r != null) {
                r.released = true
                r.signal.countDown()
                r.pending.clear()
                unlinkRecipient(r)
            }
            h
        }
        holdToUnbind?.let { runCatching { it.context.unbindService(it.wrapper) } }
        held.clear()
        observed.clear()
        clock = SystemClock::elapsedRealtime
        exitWaitMs = EXIT_WAIT_MS
        binderAlive = { it.isBinderAlive }
        linkDeath = { binder, recipient -> runCatching { binder.linkToDeath(recipient, 0); true }.getOrDefault(false) }
        unlinkDeath = { binder, recipient -> runCatching { binder.unlinkToDeath(recipient, 0) } }
        postToMain = { runnable -> mainHandler.post(runnable) }
        scheduleHoldTimeout = ::defaultScheduleTimeout
        runOffMain = { runnable -> defaultExitExecutor.execute(runnable) }
        bindEngineFn = { context, _, intent, conn, flags -> context.bindService(intent, conn, flags) }
    }
}
