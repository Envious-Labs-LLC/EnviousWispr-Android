package com.envi.wispr.history

import kotlinx.coroutines.Job

/**
 * The audio recovery's one pass at a time (#612). The slot empties when the pass's job ENDS, whether its body ran or
 * it was cancelled before it began. A job cancelled before dispatch never runs its body or its `finally`, so the body
 * cannot be the one to empty the slot: if it were, that pass would hold the slot and block every later recovery in
 * the process.
 *
 * Emptying goes through [onMain] and is a no-op once a newer pass holds the slot. Until that turn of the main thread
 * comes, [vacant] already counts an ended job's slot as empty, so a request in between is not lost.
 * Every write happens on the main thread.
 */
internal class RecoveryPassSlot<P : Any>(private val onMain: (() -> Unit) -> Unit) {
    @Volatile var current: P? = null
        private set
    private var job: Job? = null

    /** Whether a new pass may start: the slot is empty, or its pass's job has ended. Main thread. */
    fun vacant(): Boolean {
        if (job?.isCompleted == true) empty(current ?: return true)
        return current == null
    }

    /**
     * Puts [pass] in the slot, then starts its job with [launch]; the slot is the pass's until that job ends. Main
     * thread, and only while [vacant]. The pass is in the slot before its job can look for it there.
     */
    fun hold(pass: P, launch: () -> Job): Job {
        check(vacant()) { "a recovery pass already holds the slot" }
        current = pass
        val started = try { launch() } catch (failure: Throwable) { current = null; throw failure }
        job = started
        started.invokeOnCompletion { onMain { empty(pass) } }
        return started
    }

    private fun empty(pass: P) { if (current === pass) { current = null; job = null } }
}
