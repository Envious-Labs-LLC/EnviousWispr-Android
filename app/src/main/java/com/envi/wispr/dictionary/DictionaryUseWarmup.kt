package com.envi.wispr.dictionary

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.envi.wispr.models.EngineBindings
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * #574 B1: one take's warm-up of the later-use checker. Opened at take start (no text is sent), it holds a binding to
 * the `:dictionary` worker and asks it to load the take's checker (S1 base and adapter, or the EG-1 Micro base, add-on
 * and primed instructions). [close] retires any warm state the take
 * did not use and drops the binding. Every call is idempotent; close may come from any thread.
 */
internal class DictionaryUseWarmup private constructor(private val context: Context, private val use: LearnedUseRoute) : Closeable {
    private val main = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)
    @Volatile private var engine: IDictionaryEngine? = null

    private val callback = object : IDictionaryEditResult.Stub() {
        override fun finished(decided: Boolean, approved: Boolean) {
            if (decided && approved && !closed.get()) use.ready.set(true)
            // A Micro warm that failed may have retired an unusable cache: let readiness re-verify (review r1 #8).
            if (decided && !approved && use.route == ROUTE_MICRO) main.post { DictionaryConsent.sharedModelChanged(context) }
            DictionaryStageClock.mark("warmup_answered", "loaded=${decided && approved}")
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            // The take's authorization is rechecked at the moment the request would be sent (review r3 #6).
            if (closed.get() || !DictionaryConsent.useTokenValid(use.route, use.token)) { close(); return }
            val bound = IDictionaryEngine.Stub.asInterface(binder)
            engine = bound
            runCatching { bound.warmUseFor(use.route, use.key, callback) }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            engine = null
        }
    }

    private fun open(): Boolean {
        DictionaryStageClock.mark("warmup_bind")
        return EngineBindings.bind(context, EngineBindings.Engine.DICTIONARY, connection, Context.BIND_AUTO_CREATE) {
            close()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        open.remove(this)
        main.post {
            engine?.let { runCatching { it.retireWarmFor(use.route, use.key) } }
            engine = null
            EngineBindings.unbind(connection)
            DictionaryStageClock.mark("warmup_closed")
        }
    }

    companion object {
        /** Starts a warm-up on the main thread; null when the worker cannot be bound. */
        private val open = java.util.concurrent.CopyOnWriteArraySet<DictionaryUseWarmup>()

        /** Off, or any authorization change: every take's warm binding retires its state and unbinds (review r3 #6). */
        fun closeAll() = open.forEach { it.close() }

        fun start(context: Context, use: LearnedUseRoute): Closeable? {
            // #589: an edit judge still ending would load its model alongside this checker, so this take's learned-word check abstains.
            if (EditJudgeLiveness.busy) { DictionaryStageClock.mark("warmup_skipped", "edit_judge_busy=true"); return null }
            val warmup = DictionaryUseWarmup(context.applicationContext, use).also { open.add(it) }
            return warmup.takeIf { it.open() } ?: run {
                warmup.close()
                null
            }
        }
    }
}
