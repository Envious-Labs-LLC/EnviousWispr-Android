package com.envi.wispr.polish

import com.envi.wispr.process.EngineDeadline
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The shipped local budgets and the debug override's bounded meaning. A valid override in 1..60 000 sets the
 * cooperative budget to that value and the hard budget to the value plus a grace; anything else is the
 * shipped pair. Every local model gets the same pair: no polish holds the text longer than the session's 15 s
 * ceiling (founder, #510, 2026-11-14). The `when` stays exhaustive so a new model must choose. `EngineDeadlineTest`
 * pins the bounds.
 */
internal data class LocalPolishBudget(val cooperativeMs: Long, val hardMs: Long) {
    /**
     * What is left of this budget [elapsedMs] after the request was accepted (#632), or null when native generation
     * must not start: the hard deadline is already due, or less than [MIN_GENERATION_MS] of cooperative time is left
     * for a budget that had at least that much. A generation started with less would most likely time out, and a
     * local timeout ends the engine process (#75). A budget already below the minimum can only come from the debug
     * override (`polish-deadline-ms`, staging a timeout on purpose), so it is never refused and its cooperative
     * remainder is floored at 1 ms.
     */
    fun generationBudgetAt(elapsedMs: Long): LocalPolishBudget? {
        val elapsed = elapsedMs.coerceAtLeast(0L)
        val hardLeft = hardMs - elapsed
        if (hardLeft <= 0L) return null
        val cooperativeLeft = cooperativeMs - elapsed
        if (cooperativeMs >= MIN_GENERATION_MS) {
            return if (cooperativeLeft < MIN_GENERATION_MS) null else LocalPolishBudget(cooperativeLeft, hardLeft)
        }
        return LocalPolishBudget(cooperativeLeft.coerceAtLeast(1L), hardLeft)
    }

    companion object {
        const val COOPERATIVE_MS = 10_000L
        const val HARD_MS = 12_000L
        const val GRACE_MS = 2_000L
        const val MAX_OVERRIDE_MS = 60_000L

        /**
         * The least cooperative time a local generation is started with (#632), provisional: S26 medians were
         * 199 ms (GPU) and 435 ms (CPU) for a short take and 1,218 ms (CPU) for a medium one
         * (`polish-engines.md` FACT: measured-numbers-2026-08-28).
         */
        const val MIN_GENERATION_MS = 2_000L
        val SHIPPED = LocalPolishBudget(COOPERATIVE_MS, HARD_MS)

        fun forModel(model: LocalPolishModel): LocalPolishBudget = when (model) {
            LocalPolishModel.S1_MINI -> SHIPPED
            LocalPolishModel.EG1_MICRO -> SHIPPED
        }

        fun fromOverride(value: String?, fallback: LocalPolishBudget = SHIPPED): LocalPolishBudget {
            val ms = value?.trim()?.toLongOrNull() ?: return fallback
            if (ms < 1L || ms > MAX_OVERRIDE_MS) return fallback
            return LocalPolishBudget(ms, ms + GRACE_MS)
        }
    }
}

/**
 * The winning expiry path of a local generation, in the order the engine depends on (#75): poison first, so
 * a request entering during delivery already sees it; deliver the deterministic text; then, only if this
 * caller won `deliverOnce`, schedule the exit. A throwing delivery still counts as delivered and still
 * exits, because the engine is poisoned by then. Pure so the JVM tests exercise the production order.
 */
internal fun expireOnce(
    entry: PolishRequestRegistry.Entry,
    poison: () -> Unit,
    deliver: () -> Unit,
    scheduleExit: () -> Unit,
): Boolean {
    val won = entry.deliverOnce {
        poison()
        deliver()
    }
    if (won) scheduleExit()
    return won
}

/**
 * Whether the engine must end its process on destruction instead of closing the runtime in order (#75).
 * Orderly destruction cancels the deadline timer and queues the runtime close behind the worker, so with
 * a local request still in flight a wedged worker would outlive its only hard deadline. A model load queued or
 * running on that worker is the same case (#344): the close would wait behind a load that may never return.
 */
internal fun mustKillEngineOnDestroy(poisoned: Boolean, activeLocalRequests: Int, modelLoading: Boolean): Boolean =
    poisoned || activeLocalRequests > 0 || modelLoading

/**
 * One local request's share of the engine's in-flight count (#632): the worker, the submission rollback and the
 * acceptance expiry may each try to release it, and the count drops exactly once whoever runs first. Who MAY release
 * is decided by the request's deadline handles; this only makes a second release harmless.
 */
internal class OnceRelease(private val action: () -> Unit) {
    private val released = AtomicBoolean(false)

    fun release() {
        if (released.compareAndSet(false, true)) action()
    }
}

/**
 * Whether the worker may begin a local request (#632): false once its acceptance deadline has expired, because the
 * expiry then owns the answer, the count and the registry entry. A read, never a claim.
 */
internal fun beginLocalWork(acceptance: EngineDeadline.Handle?): Boolean =
    acceptance?.current != EngineDeadline.State.EXPIRED

/**
 * The binder's rollback decision when arming or queueing a local request throws (#632): true when the caller still
 * owns the request (nothing was armed, or it cancelled the acceptance deadline) and must release it and rethrow;
 * false when the acceptance expiry already won and owns the one answer.
 */
internal fun settleSubmissionFailure(acceptance: EngineDeadline.Handle?): Boolean =
    acceptance == null || acceptance.cancel()

/**
 * The acceptance expiry's order (#632): release the count first, so destruction never counts a request nobody will
 * finish; a request the owner already cancelled is retired with no answer; otherwise [answer] queues the
 * deterministic `LOCAL_NOT_READY` reply. Never poisons and never ends the process: a load that is still running has
 * its own deadline.
 */
internal fun expireNotReadyOnce(cancelled: () -> Boolean, release: OnceRelease, retire: () -> Unit, answer: () -> Unit) {
    release.release()
    if (cancelled()) {
        retire()
        return
    }
    answer()
}

/**
 * Who may answer one local request and release its count and registry entry, on the worker thread (#632): the
 * unclaimed acceptance deadline, then the worker once it claims, then the generation deadline once armed. A deadline
 * that won keeps both until it settles them itself (acceptance) or the process ends (generation), so destruction
 * never reads an expiring request as finished.
 */
internal class RequestSettlement(acceptance: EngineDeadline.Handle?) {
    /** The handle that currently decides, or null once the worker owns the request outright. */
    var armed: EngineDeadline.Handle? = acceptance
        private set
    var owned: Boolean = acceptance == null
        private set

    /** Claims the request for a worker answer: true when no deadline can act on it any more. */
    fun claim(): Boolean {
        val handle = armed
        val won = handle == null || handle.cancel()
        owned = won
        if (won) armed = null
        return won
    }

    /** [enterGeneration] claimed the acceptance deadline: the worker owns the request. */
    fun claimedForGeneration() {
        armed = null
        owned = true
    }

    /** The generation deadline is armed: from here only a successful [claim] gives the request back. */
    fun generationArmed(handle: EngineDeadline.Handle) {
        armed = handle
        owned = false
    }

    /** Runs [release] only when the worker owns the request. */
    fun finish(release: () -> Unit) {
        if (owned) release()
    }
}

/** How a local request's hand-off to native generation ended (#632). */
internal sealed interface GenerationEntry {
    /** The acceptance expiry won first; it owns the answer. Nothing is generated. */
    data object Lost : GenerationEntry

    /** Claimed, but a deadline is due or too little cooperative time is left. The worker answers not-ready. */
    data class Refused(val elapsedMs: Long) : GenerationEntry

    /** Claimed, but the generation deadline could not be armed. The worker answers the deterministic text. */
    data object ArmFailed : GenerationEntry

    /** Claimed and armed: generate with [cooperativeMs] under [handle]. */
    data class Armed(val handle: EngineDeadline.Handle, val cooperativeMs: Long) : GenerationEntry
}

/**
 * The single hand-off from the non-poisoning acceptance deadline to the poisoning generation deadline (#632),
 * claim-then-arm: the worker first claims [acceptance] (so at most one timer can ever act on the request), reports the
 * claim through [onClaimed] before anything else can fail, then re-reads the clock and refuses when the shipped
 * acceptance deadline ([acceptanceBudgetMs]) or the effective hard deadline is due or the cooperative remainder is too
 * small. Only then is the generation deadline armed, for the remaining hard time, so its absolute expiry stays
 * acceptance plus [budget]'s hard budget. No native call happens before this returns [GenerationEntry.Armed].
 */
internal fun enterGeneration(
    acceptance: EngineDeadline.Handle?,
    acceptanceBudgetMs: Long,
    budget: LocalPolishBudget,
    acceptedAtMs: Long,
    nowMs: () -> Long,
    onClaimed: () -> Unit,
    arm: (Long) -> EngineDeadline.Handle,
): GenerationEntry {
    if (acceptance != null && !acceptance.cancel()) return GenerationEntry.Lost
    onClaimed()
    val elapsed = (nowMs() - acceptedAtMs).coerceAtLeast(0L)
    if (acceptance != null && elapsed >= acceptanceBudgetMs) return GenerationEntry.Refused(elapsed)
    val remaining = budget.generationBudgetAt(elapsed) ?: return GenerationEntry.Refused(elapsed)
    val handle = try {
        arm(remaining.hardMs)
    } catch (refused: RuntimeException) {
        return GenerationEntry.ArmFailed
    }
    return GenerationEntry.Armed(handle, remaining.cooperativeMs)
}
