package com.envi.wispr.asr

import java.util.concurrent.Executor

/** Service-owned model, with a borrowed process lane and one watchdog authority across generations. */
internal class RecognizerOwner<R : Any>(
    lane: RecognizerLane,
    private val watchdog: AsrWatchdog,
    private val control: Executor,
    private val free: (R) -> Unit,
    private val discarded: () -> Unit,
    private val releaseBoundMs: Long,
) {
    private class Close(val grace: AsrWatchdog.Scope?, val after: () -> Unit)
    private class CompletedAttempt(val seq: Long, val key: Any?)
    private sealed interface Life {
        data object Open : Life
        data object Closing : Life
        data class FreedAwaitingRequests(val close: Close) : Life
        data object Retired : Life
        data object Incomplete : Life
    }
    private val lock = Any()
    private val generation = lane.generation()
    private val requests = mutableSetOf<AsrRequest>()
    @Volatile private var life: Life = Life.Open
    @Volatile private var ready = false
    /** Native worker only. No global model singleton and no owner-owned executor shutdown. */
    private var recognizer: R? = null
    /** How to open a model, which open model already answers the demand (#644), and a coalescing key for queued demands. */
    class Loader<T>(
        val boundMs: Long,
        val fits: (T) -> Boolean = { true },
        val demandKey: Any? = null,
        val open: () -> T?,
    )
    /** The open the service handed [load]; a [use] that finds no model retries through it (#562). */
    @Volatile private var loader: Loader<R>? = null
    /** Latest finished load attempt. Written by the worker alone; read at demand time to coalesce queued attempts. */
    @Volatile private var completedAttempt = CompletedAttempt(0L, null)

    val isReady: Boolean get() = life == Life.Open && ready && !watchdog.wedged
    val generationIdentity: Long get() = generation.identity

    fun request(
        cleanup: () -> Unit,
        retired: (AsrRequest.Retirement) -> Unit,
        controlFailed: (Throwable) -> Unit,
    ): AsrRequest {
        lateinit var entry: AsrRequest
        val accepted = synchronized(lock) {
            entry = AsrRequest(watchdog, control, { life == Life.Open }, cleanup, { outcome ->
                synchronized(lock) { requests.remove(entry) }
                if (outcome == AsrRequest.Retirement.INCOMPLETE) watchdog.poison("Speech request lifetime")
                finishCloseIfReady()
                retired(outcome)
            }, controlFailed)
            if (life == Life.Open) { requests += entry; true } else false
        }
        // A late old-generation Binder call still completes its own registration/cleanup handshake.
        if (!accepted) entry.cancel()
        return entry
    }

    /**
     * Opens the model on the worker and remembers how, so a [use] that finds no model asks again (#562). Before, one
     * failed open (no verified model yet, a throw, a null) left every take on `MODEL_NOT_LOADED` for the life of the
     * process, and the keep-alive (#37) can hold that process for good.
     */
    fun load(boundMs: Long, open: () -> R?) = load(Loader(boundMs, open = open))

    fun load(loader: Loader<R>) {
        this.loader = loader
        attempt(loader)
    }

    /**
     * Single-flight on the one worker: an attempt opens nothing while a model is present, and nothing when another
     * attempt FINISHED after this one was asked for. That attempt already answered this demand, so a burst of takes
     * queued behind a failed open costs one open, never one each, and a missing model is retried once per later take,
     * never in a loop. Admission refusal after close and the in-worker [life] checks keep a load out of a closed owner.
     * [mayOpen] is read on the worker immediately before the open, so a request cancelled while queued never parks the
     * worker on a model open; a skipped attempt is not counted, so it cannot use up a live request's retry.
     * A model that does not fit the demand is freed BEFORE the next one opens, so two are never in memory together (#644).
     */
    private fun attempt(
        loader: Loader<R>,
        requireMissingOnly: Boolean = false,
        mayOpen: () -> Boolean = { true },
    ) {
        val asked = completedAttempt.seq
        generation.enqueue {
            val current = recognizer
            val latest = completedAttempt
            val coalesced = (requireMissingOnly && current != null) ||
                (latest.seq != asked &&
                    (current == null || (loader.demandKey != null && loader.demandKey == latest.key)))
            if (life != Life.Open || coalesced) return@enqueue
            var opened = false
            try {
                watchdog.guard(loader.boundMs, "the model load") {
                    if (life == Life.Open && mayOpen() && (current == null || !loader.fits(current))) {
                        // Recheck admission after `fits` (which can hash model files) before unloading a warm fallback.
                        if (life == Life.Open && mayOpen()) {
                            opened = true
                            if (current != null) replace(current)
                            if (current == null || (life == Life.Open && mayOpen())) recognizer = loader.open()
                            // Under the close lock: once close() has cleared readiness, a late open cannot set it again.
                            synchronized(lock) { ready = life == Life.Open && recognizer != null }
                        }
                    }
                }
            } catch (failure: AsrCleanupFailure) {
                watchdog.poison("Speech model construction")
            } catch (_: Exception) {
                // A throwing open is a failed attempt like a null one: nothing was handed over, so nothing to free.
            } finally {
                if (opened) completedAttempt = CompletedAttempt(completedAttempt.seq + 1, loader.demandKey)
            }
        }
    }

    private fun replace(current: R) {
        synchronized(lock) { ready = false }
        recognizer = null
        try { free(current) } catch (failure: Throwable) {
            throw if (failure is AsrCleanupFailure) failure else AsrCleanupFailure(failure)
        }
    }

    /** [demand] names the model this request wants; without one it uses whatever is open. [allowed] is the caller's own admission (a revoked recovery), read with the request's before any model open. */
    fun use(boundMs: Long, request: AsrRequest, allowed: () -> Boolean = { true }, demand: Loader<R>? = null, work: (R?) -> () -> Unit) {
        // Queued AHEAD of the work on the same FIFO worker, so the work reads the model this attempt opened.
        val fallback = demand == null
        (demand ?: loader.takeIf { !ready })?.let {
            attempt(it, requireMissingOnly = fallback) { request.canStartModelLoad() && allowed() }
        }
        val admitted = generation.enqueue {
            if (!request.claim(boundMs)) return@enqueue
            try {
                request.check()
                val deliver = work(recognizer)
                if (!request.deliver(deliver)) discarded()
            } catch (_: AsrCancelled) {
                discarded()
            } catch (failure: AsrCleanupFailure) {
                watchdog.poison("Speech invocation")
            } finally {
                request.finish()
            }
        }
        if (!admitted) request.cancel()
    }

    /** Returns immediately; actual free and every registered request must retire before the lane advances. */
    fun close(after: () -> Unit = {}) {
        val pending = synchronized(lock) {
            if (life != Life.Open) return
            life = Life.Closing
            ready = false
            generation.seal { release(after) }
            requests.toList()
        }
        pending.forEach { it.cancel() }
    }

    private fun release(after: () -> Unit) {
        val released = try {
            watchdog.guard(releaseBoundMs, "the recognizer release") {
                val current = recognizer
                if (current != null) free(current)
                recognizer = null
                ready = false
                true
            } == true
        } catch (failure: Throwable) {
            watchdog.poison("Speech model release")
            false
        }
        val incomplete = synchronized(lock) {
            if (!released || watchdog.wedged) {
                life = Life.Incomplete
                true
            } else {
                // Only pending registrations that outlive `free(current)` enter the post-release close grace.
                val grace = if (requests.isEmpty()) null else try {
                    watchdog.begin(AsrBounds.RETIREMENT_GRACE_MS, "speech owner close")
                } catch (failure: Throwable) {
                    life = Life.Incomplete
                    throw failure
                }
                if (requests.isNotEmpty() && grace == null) {
                    life = Life.Incomplete
                    true
                } else {
                    life = Life.FreedAwaitingRequests(Close(grace, after))
                    false
                }
            }
        }
        if (!incomplete) finishCloseIfReady()
    }

    private fun finishCloseIfReady() {
        val completed = synchronized(lock) {
            val freed = life as? Life.FreedAwaitingRequests ?: return
            if (requests.isNotEmpty()) return
            if ((freed.close.grace?.complete() ?: true) && !watchdog.wedged) {
                life = Life.Retired
                freed.close
            } else {
                life = Life.Incomplete
                null
            }
        }
        if (completed != null && generation.completeRetirement()) completed.after()
    }
}
