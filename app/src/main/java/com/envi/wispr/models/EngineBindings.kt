package com.envi.wispr.models

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import com.envi.wispr.asr.AsrService
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.polish.PolishService
import java.util.concurrent.ConcurrentHashMap

/**
 * #108 plan §18.1, §19: every main-process binding to an engine service goes through here. A bind is refused while
 * [ModelSwapGate] is closed, and a swap revokes every binding at once, telling each owner, so no owner can keep an
 * engine process alive (or have Android re-create its service) across a model-folder write. Owners: `PipelineBindings`,
 * `EngineWarmUp`, `SpeechModelKeepAlive`, `ProcessingCheckClient`.
 */
internal object EngineBindings {
    enum class Engine(val service: Class<*>, val processSuffix: String) {
        SPEECH(AsrService::class.java, ":asr"),
        POLISH(PolishService::class.java, ":polish"),
        DICTIONARY(com.envi.wispr.dictionary.DictionaryEngineService::class.java, ":dictionary"),
        DICTIONARY_EDIT(com.envi.wispr.dictionary.DictionaryEditService::class.java, ":dictionaryEdit"),
    }

    private enum class State {
        /** Awaiting the first connection callback; the owner still holds the binding. */
        CONNECTING,
        /** The owner unbound before the first callback arrived; release on arrival without notifying. */
        RELEASING,
        /** First callback arrived (connected or disconnected); safe to unbind and forget immediately. */
        SETTLED,
    }

    private class Held(val context: Context, val wrapper: ServiceConnection, val onRevoked: () -> Unit) {
        @Volatile var state: State = State.CONNECTING
    }

    private val held = ConcurrentHashMap<ServiceConnection, Held>()

    /**
     * Every engine binder seen, kept after its owner unbinds: an engine may still be finishing work then
     * (`AsrService.onDestroy` queues its release behind it), and the swap waits for that binder's death too.
     */
    private val observed = ConcurrentHashMap.newKeySet<IBinder>()

    /**
     * Binds [connection] to [engine] unless a swap holds the gate. [onRevoked] runs on the main thread when a swap
     * unbinds it, so the owner can forget the binding (an explicit unbind never calls `onServiceDisconnected`).
     * [speechEngine] lets a newly created `:asr` start loading the right model before the request arrives (#644).
     */
    fun bind(context: Context, engine: Engine, connection: ServiceConnection, flags: Int, speechEngine: SpeechEngine? = null, onRevoked: () -> Unit = {}): Boolean =
        ModelSwapGate.main.ifOpen {
            // A connection still waiting on its earlier bind's arrival is not reused until that one is released.
            if (held.containsKey(connection)) return@ifOpen false
            lateinit var record: Held
            val wrapper = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    binder?.let { observed.add(it) }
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
                    val notify = synchronized(record) { record.state != State.RELEASING }
                    if (forget(connection, record) && notify) connection.onBindingDied(name)
                }
                override fun onNullBinding(name: ComponentName?) {
                    val notify = synchronized(record) { record.state != State.RELEASING }
                    if (forget(connection, record) && notify) connection.onNullBinding(name)
                }
            }
            record = Held(context, wrapper, onRevoked)
            held[connection] = record
            val intent = Intent(context, engine.service)
            speechEngine?.let { intent.putExtra(AsrService.EXTRA_ENGINE, it.id) }
            val bound = runCatching { context.bindService(intent, wrapper, flags) }.getOrDefault(false)
            if (!bound) {
                held.remove(connection)
                // Android asks for an unbind even when the bind was refused or threw.
                runCatching { context.unbindService(wrapper) }
            }
            bound
        } ?: false

    /** The owner's own unbind; a binding a swap already revoked is a no-op. */
    fun unbind(connection: ServiceConnection) {
        val record = held[connection] ?: return
        val defer = synchronized(record) {
            when (record.state) {
                State.CONNECTING -> {
                    // Unbinding now would not stop Android creating the service; release it when the connection arrives.
                    record.state = State.RELEASING
                    true
                }
                State.RELEASING -> true
                State.SETTLED -> false
            }
        }
        if (!defer) forget(connection, record)
    }

    private fun forget(connection: ServiceConnection, record: Held): Boolean {
        val removed = held.remove(connection, record)
        if (removed) runCatching { record.context.unbindService(record.wrapper) }
        return removed
    }

    /**
     * The swap, with the gate closed: unbinds every holder, posts each owner's [Held.onRevoked], and returns every engine
     * binder still alive, for the death acknowledgement the swap waits on. Null, revoking nothing, while any bind is
     * still awaiting its first callback: its process cannot be identified yet, so the swap waits for the next idle moment.
     */
    fun revokeAll(post: (Runnable) -> Unit): List<IBinder>? {
        if (held.values.any { it.state != State.SETTLED }) return null
        val records = held.keys.toList().mapNotNull { held.remove(it) }
        records.forEach { record ->
            runCatching { record.context.unbindService(record.wrapper) }
            post(Runnable { record.onRevoked() })
        }
        observed.removeIf { !it.isBinderAlive }
        return observed.toList()
    }
}
