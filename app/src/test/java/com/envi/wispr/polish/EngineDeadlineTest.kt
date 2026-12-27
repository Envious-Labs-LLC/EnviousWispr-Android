package com.envi.wispr.polish

import com.envi.wispr.process.EngineDeadline
import com.envi.wispr.process.ManualDeadlineScheduler
import java.util.concurrent.Callable
import java.util.concurrent.Delayed
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome: when this fails, a wedged local model keeps a dictation in Processing forever, or a
 * finished polish is thrown away because a late timer fired, or the engine ends its process under a healthy
 * request because a late worker could not tell the timer had already won.
 */
class EngineDeadlineTest {

    private fun deadline(): Pair<EngineDeadline, ManualDeadlineScheduler> { val s = ManualDeadlineScheduler(); return EngineDeadline(s) to s }

    @Test fun expiryRunsTheActionWhenTheTimerWins() {
        val (deadline, scheduler) = deadline()
        val fired = AtomicInteger()
        val handle = deadline.arm(12_000) { fired.incrementAndGet() }
        scheduler.fireAll()
        assertEquals(1, fired.get())
        assertEquals(EngineDeadline.State.EXPIRED, handle.current)
        assertFalse("a worker finishing late cannot cancel an expiry", handle.cancel())
    }

    @Test fun aWorkerFinishingFirstCancelsTheTimerAndTheActionNeverRuns() {
        val (deadline, scheduler) = deadline()
        val fired = AtomicInteger()
        val handle = deadline.arm(12_000) { fired.incrementAndGet() }
        assertTrue(handle.cancel())
        assertEquals(EngineDeadline.State.CANCELLED, handle.current)
        scheduler.fireAll()
        assertEquals("a cancelled timer that still fires must do nothing", 0, fired.get())
        assertFalse("cancel is not repeatable", handle.cancel())
    }

    @Test fun aWinningExpiryPoisonsThenDeliversThenSchedulesTheExit() {
        val entry = PolishRequestRegistry().register(1L)!!
        val order = mutableListOf<String>()
        assertTrue(expireOnce(entry, poison = { order += "poison" }, deliver = { order += "deliver" }, scheduleExit = { order += "exit" }))
        assertEquals(listOf("poison", "deliver", "exit"), order)
        assertFalse("the worker's later delivery is refused", entry.deliverOnce { })
    }

    @Test fun aLosingExpiryDoesNothing() {
        // The worker delivered first; the timer fires late and must not poison, deliver, or exit.
        val (deadline, scheduler) = deadline()
        val entry = PolishRequestRegistry().register(2L)!!
        val order = mutableListOf<String>()
        deadline.arm(12_000) { expireOnce(entry, { order += "poison" }, { order += "deliver" }, { order += "exit" }) }
        assertTrue("the worker delivered first", entry.deliverOnce { })
        scheduler.fireAll()
        assertEquals(emptyList<String>(), order)
    }

    @Test fun aThrowingDeliveryStillCountsAsWonAndStillExits() {
        val entry = PolishRequestRegistry().register(3L)!!
        val exits = AtomicInteger()
        assertTrue(expireOnce(entry, poison = { }, deliver = { throw IllegalStateException("client gone") }, scheduleExit = { exits.incrementAndGet() }))
        assertEquals(1, exits.get())
    }

    @Test fun activeLocalWorkKeepsOnDestroyFromCancellingItsOnlyHardDeadline() {
        assertTrue(mustKillEngineOnDestroy(poisoned = false, activeLocalRequests = 1, modelLoading = false))
        assertTrue(mustKillEngineOnDestroy(poisoned = true, activeLocalRequests = 0, modelLoading = false))
        assertFalse(mustKillEngineOnDestroy(poisoned = false, activeLocalRequests = 0, modelLoading = false))
    }

    /** #344: a model load queued or running forces the kill on its own. MUTATION m1: the predicate ignores it. */
    @Test fun aLoadingModelEndsTheProcessRatherThanQueueTheCloseBehindIt() {
        assertTrue(mustKillEngineOnDestroy(poisoned = false, activeLocalRequests = 0, modelLoading = true))
    }

    /**
     * #344, source shape (the engine service cannot be built in a JVM test): the load is admitted and destruction
     * decides under one lock; the whole load body clears the flag and its deadline in one `finally`; the deadline
     * is armed before model selection. MUTATIONS m2 (onDestroy passes `false`), m3 (the flag cleared only after
     * selection) and m4 (no load deadline).
     */
    @Test fun theLoadIsBoundedAndDestructionSeesIt() {
        val source = java.io.File("src/main/java/com/envi/wispr/polish/PolishService.kt").readText()
        val destroy = source.substringAfter("override fun onDestroy()").substringBefore("\n    }\n")
        assertTrue(destroy.contains("mustKillEngineOnDestroy(poisoned.get(), activeLocalRequests.get() + activeQualifications.get(), loading)"))
        assertTrue(destroy.contains("synchronized(loadLock)") && destroy.contains("destroyed = true"))
        val ensure = source.substringAfter("private fun ensureModelLoaded(policy: PolishPolicy.LocalS1)").substringBefore("\n    }\n")
        assertTrue(ensure.contains("synchronized(loadLock)") && ensure.contains("if (destroyed || poisoned.get())"))
        val load = source.substringAfter("private fun loadModel(policy: PolishPolicy.LocalS1)").substringBefore("\n    /**")
        // The constant is the armed budget, not only a word in the log line.
        val deadline = load.indexOf("deadline.arm(MODEL_LOAD_DEADLINE_MS)")
        val selection = load.indexOf("S1ModelSelector.resolve(this,")
        assertTrue("the deadline is armed before selection", deadline in 0 until selection)
        val finally = load.lastIndexOf("} finally {")
        assertTrue("one finally after selection clears the flag and the deadline", finally > selection &&
            load.substring(finally).contains("finishWarm()") && load.substring(finally).contains("stall?.cancel()"))
        // Review round 1: the load's return and the timer race once; readiness is published only by a load that won.
        // MUTATION m5: readiness before the cancel.
        val fresh = load.substring(selection)
        val won = fresh.indexOf("if (stall != null && !stall.cancel()) return")
        assertTrue("a fresh load that lost the race never publishes readiness", won in 0 until fresh.indexOf("modelReady = true"))
        assertTrue("reuse is configuration-specific", load.contains("resident.matches(requested)"))
        assertTrue("every completed queued warm-up decrements its count", source.contains("modelLoading = activeModelLoads.decrementAndGet() > 0"))
    }

    /**
     * #344 review round 2, source shape: the orderly close is itself bounded. After queueing the close and shutting
     * the worker down, `onDestroy` starts a watch that ends the process when the worker has not finished within
     * ORDERLY_CLOSE_BOUND_MS, whatever it is stuck in. MUTATION m6: no watch.
     */
    @Test fun theOrderlyCloseIsBoundedWhateverTheWorkerHolds() {
        val source = java.io.File("src/main/java/com/envi/wispr/polish/PolishService.kt").readText()
        val destroy = source.substringAfter("override fun onDestroy()").substringBefore("\n    /**")
        val shutdown = destroy.indexOf("executor.shutdown()")
        val watch = destroy.indexOf("executor.awaitTermination(ORDERLY_CLOSE_BOUND_MS")
        assertTrue("the watch waits on the worker after its shutdown", shutdown >= 0 && watch > shutdown)
        // Review round 3: the fallback lane's worker too, within the same bound. MUTATION m7: the watch ignores it.
        assertTrue("the fallback lane's worker is waited on too", destroy.substring(watch).contains("fallbackLane.awaitTermination(left)"))
        assertTrue("either unfinished worker ends the process", destroy.substring(watch).contains("if (!mainDone || !fallbackDone) endProcess("))
        assertTrue("the watch never runs on main", destroy.contains("\"PolishCloseWatch\").apply { isDaemon = true }.start()"))
    }

    @Test fun overrideBoundsAreExact() {
        assertEquals(LocalPolishBudget.SHIPPED, LocalPolishBudget.fromOverride(null))
        assertEquals(LocalPolishBudget.SHIPPED, LocalPolishBudget.fromOverride(""))
        assertEquals(LocalPolishBudget.SHIPPED, LocalPolishBudget.fromOverride("abc"))
        assertEquals(LocalPolishBudget.SHIPPED, LocalPolishBudget.fromOverride("0"))
        assertEquals(LocalPolishBudget.SHIPPED, LocalPolishBudget.fromOverride("-5"))
        assertEquals(LocalPolishBudget.SHIPPED, LocalPolishBudget.fromOverride("60001"))
        assertEquals(LocalPolishBudget(1, 2_001), LocalPolishBudget.fromOverride("1"))
        assertEquals(LocalPolishBudget(20_000, 22_000), LocalPolishBudget.fromOverride(" 20000\n"))
        assertEquals(LocalPolishBudget(60_000, 62_000), LocalPolishBudget.fromOverride("60000"))
        assertNull("no shipped value is inside the override range by accident", listOf(LocalPolishBudget.COOPERATIVE_MS).firstOrNull { it > LocalPolishBudget.MAX_OVERRIDE_MS })
        assertTrue(LocalPolishBudget.COOPERATIVE_MS < LocalPolishBudget.HARD_MS)
        assertEquals(LocalPolishBudget.SHIPPED, LocalPolishBudget.forModel(LocalPolishModel.S1_MINI))
        assertEquals(LocalPolishBudget(10_000L, 12_000L), LocalPolishBudget.forModel(LocalPolishModel.EG1_MICRO))
        assertEquals(
            LocalPolishBudget.forModel(LocalPolishModel.EG1_MICRO),
            LocalPolishBudget.fromOverride("bad", LocalPolishBudget.forModel(LocalPolishModel.EG1_MICRO)),
        )
    }


    // --- #632: the acceptance deadline. When these fail, a take queued behind a slow model load waits for the
    // session's 15 s watchdog, or the engine kills itself after a slow load, or a request's count leaks so a
    // destroyed engine is left resident (or released early so destruction skips the kill path).

    private fun budget(cooperative: Long, hard: Long) = LocalPolishBudget(cooperative, hard)

    @Test fun aQueuedRequestIsAnsweredNotReadyAtItsAcceptanceDeadline() {
        val (deadline, scheduler) = deadline()
        val count = AtomicInteger(1)
        val release = OnceRelease { count.decrementAndGet() }
        val answers = AtomicInteger()
        val retired = AtomicInteger()
        val acceptance = deadline.arm(LocalPolishBudget.HARD_MS) {
            expireNotReadyOnce({ false }, release, retire = { retired.incrementAndGet() }, answer = { answers.incrementAndGet() })
        }
        scheduler.fireAll()
        assertEquals("the expiry answers once", 1, answers.get())
        assertEquals("and releases the count", 0, count.get())
        assertEquals("the answer's own settlement retires the entry, not the expiry", 0, retired.get())
        assertFalse("the queued worker may not begin", beginLocalWork(acceptance))
        assertFalse("nor claim the request later", acceptance.cancel())
        release.release()
        assertEquals("a late release changes nothing", 0, count.get())
    }

    @Test fun anExpiredRequestNeverBegins() {
        val (deadline, scheduler) = deadline()
        val pending = deadline.arm(12_000) { }
        assertTrue("an unexpired request begins", beginLocalWork(pending))
        assertTrue("a request with no acceptance deadline begins", beginLocalWork(null))
        scheduler.fireAll()
        assertFalse("an expired one does not", beginLocalWork(pending))
        assertEquals("reading never claims", EngineDeadline.State.EXPIRED, pending.current)
    }

    @Test fun elapsedTimeIsDeductedFromBothBudgets() {
        val shipped = LocalPolishBudget.SHIPPED
        assertEquals(budget(10_000, 12_000), shipped.generationBudgetAt(0))
        assertEquals("a clock that moved backwards deducts nothing", budget(10_000, 12_000), shipped.generationBudgetAt(-5))
        assertEquals(budget(5_000, 7_000), shipped.generationBudgetAt(5_000))
        assertEquals(budget(2_000, 4_000), shipped.generationBudgetAt(8_000))
        assertNull(shipped.generationBudgetAt(8_500))
        assertNull(shipped.generationBudgetAt(11_900))
        assertEquals("a long debug override keeps its remainder", budget(17_000, 19_000), budget(20_000, 22_000).generationBudgetAt(3_000))
    }

    @Test fun generationNeedsTheMinimumBudget() {
        val shipped = LocalPolishBudget.SHIPPED
        val cutoff = LocalPolishBudget.COOPERATIVE_MS - LocalPolishBudget.MIN_GENERATION_MS
        assertEquals(budget(LocalPolishBudget.MIN_GENERATION_MS, LocalPolishBudget.MIN_GENERATION_MS + LocalPolishBudget.GRACE_MS), shipped.generationBudgetAt(cutoff))
        assertNull("one millisecond less is refused", shipped.generationBudgetAt(cutoff + 1))
        // A sub-minimum budget only comes from the debug override staging a timeout on purpose: never refused.
        val staged = LocalPolishBudget.fromOverride("1")
        assertEquals(budget(1, 2_001), staged.generationBudgetAt(0))
        assertEquals("floored at 1 ms, not refused", budget(1, 2_000), staged.generationBudgetAt(1))
        assertNull("but never once its hard deadline is due", staged.generationBudgetAt(2_001))
    }

    @Test fun eachRequestReleasesItsCountOnce() {
        val count = AtomicInteger(3)
        val release = OnceRelease { count.decrementAndGet() }
        release.release() // the worker
        release.release() // the rollback
        release.release() // the acceptance expiry
        assertEquals(2, count.get())
    }

    @Test fun aRefusedSubmissionAfterTheTimerWonLeavesTheAnswerToTheExpiry() {
        val (deadline, scheduler) = deadline()
        assertTrue("nothing armed: the binder owns the rollback", settleSubmissionFailure(null))
        val unexpired = deadline.arm(12_000) { }
        assertTrue("an unexpired deadline is cancelled and the binder owns the rollback", settleSubmissionFailure(unexpired))
        assertEquals(EngineDeadline.State.CANCELLED, unexpired.current)
        val fired = deadline.arm(12_000) { }
        scheduler.fireAll()
        assertFalse("the expiry won: no rethrow, no second release", settleSubmissionFailure(fired))
    }

    @Test fun aCancelledQueuedRequestIsRetiredSilently() {
        val count = AtomicInteger(1)
        val answers = AtomicInteger()
        val retired = AtomicInteger()
        expireNotReadyOnce({ true }, OnceRelease { count.decrementAndGet() }, retire = { retired.incrementAndGet() }, answer = { answers.incrementAndGet() })
        assertEquals("no answer for a cancelled take", 0, answers.get())
        assertEquals("the entry is retired", 1, retired.get())
        assertEquals("the count is released", 0, count.get())
    }

    @Test fun generationStartsOnlyAfterTheWorkerClaimsTheRequest() {
        val (deadline, scheduler) = deadline()
        val order = mutableListOf<String>()
        val acceptance = deadline.arm(12_000) { order += "not-ready" }
        val entered = enterGeneration(
            acceptance, 12_000, LocalPolishBudget.SHIPPED, acceptedAtMs = 0, nowMs = { 3_000 },
            onClaimed = { order += "claimed" },
            arm = { hardMs ->
                assertEquals("the acceptance deadline is claimed before the generation one exists", EngineDeadline.State.CANCELLED, acceptance.current)
                order += "armed $hardMs"
                deadline.arm(hardMs) { order += "timeout" }
            },
        )
        assertTrue(entered is GenerationEntry.Armed)
        assertEquals("the generation deadline keeps the acceptance expiry", listOf("claimed", "armed 9000"), order)
        assertEquals(7_000, (entered as GenerationEntry.Armed).cooperativeMs)
        // A late acceptance timer never acts.
        scheduler.queue.removeAt(0).second.run()
        assertEquals(listOf("claimed", "armed 9000"), order)

        // The acceptance expiry won first: nothing is claimed or armed.
        val (lateDeadline, lateScheduler) = deadline()
        val expired = lateDeadline.arm(12_000) { }
        lateScheduler.fireAll()
        var armed = 0
        var claimed = 0
        val lost = enterGeneration(expired, 12_000, LocalPolishBudget.SHIPPED, 0, { 3_000 }, onClaimed = { claimed++ }, arm = { armed++; lateDeadline.arm(it) { } })
        assertEquals(GenerationEntry.Lost, lost)
        assertEquals(0, armed)
        assertEquals(0, claimed)
    }

    @Test fun aThrowingGenerationArmAfterTheClaimIsSettledOnce() {
        val (deadline, _) = deadline()
        val acceptance = deadline.arm(12_000) { }
        val settlement = RequestSettlement(acceptance)
        val entered = enterGeneration(
            acceptance, 12_000, LocalPolishBudget.SHIPPED, 0, { 1_000 },
            onClaimed = settlement::claimedForGeneration,
            arm = { throw java.util.concurrent.RejectedExecutionException("scheduler shut down") },
        )
        assertEquals(GenerationEntry.ArmFailed, entered)
        assertTrue("the worker owns the request and answers it", settlement.owned)
        assertTrue("its one delivery claim succeeds", settlement.claim())
    }

    @Test fun aLateClaimPastEitherDeadlineIsRefused() {
        val (deadline, _) = deadline()
        var armed = 0
        fun enter(acceptance: EngineDeadline.Handle?, budget: LocalPolishBudget, now: Long) =
            enterGeneration(acceptance, 12_000, budget, 0, { now }, onClaimed = { }, arm = { armed++; deadline.arm(it) { } })
        // A late scheduler let the claim win after the acceptance deadline was due.
        assertEquals(GenerationEntry.Refused(12_000), enter(deadline.arm(12_000) { }, budget(20_000, 22_000), 12_000))
        // The effective hard deadline is due.
        assertEquals(GenerationEntry.Refused(2_001), enter(null, LocalPolishBudget.fromOverride("1"), 2_001))
        // Too little cooperative time.
        assertEquals(GenerationEntry.Refused(8_500), enter(deadline.arm(12_000) { }, LocalPolishBudget.SHIPPED, 8_500))
        assertEquals("nothing was armed", 0, armed)
    }

    @Test fun aHardTimerWinnerKeepsTheCountUntilTheProcessEnds() {
        val (deadline, scheduler) = deadline()
        val acceptance = deadline.arm(12_000) { }
        val settlement = RequestSettlement(acceptance)
        settlement.claimedForGeneration()
        assertTrue(acceptance.cancel())
        // The generation expiry wins its handle and pauses before it poisons.
        val generation = deadline.arm(9_000) { }
        settlement.generationArmed(generation)
        scheduler.queue.last().second.run()
        assertFalse("the worker cannot claim it back", settlement.claim())
        var released = 0
        settlement.finish { released++ }
        assertEquals("the count and entry stay with the expiry", 0, released)

        // The healthy path: the worker claims and releases.
        val healthy = RequestSettlement(deadline.arm(12_000) { })
        assertTrue(healthy.claim())
        healthy.finish { released++ }
        assertEquals(1, released)
        // A request with no deadline (cloud, Off) is the worker's from the start.
        val cloud = RequestSettlement(null)
        cloud.finish { released++ }
        assertEquals(2, released)
    }

    /**
     * Drift Guard, #632 source shape: the acceptance deadline is armed in `accept` from the shipped budget with the
     * rollback decision, the worker checks it first and hands off only through `enterGeneration`, and the settlement
     * decides the `finally`. MUTATION: removing the arm makes the device case answer only at the 15 s watchdog.
     */
    @Test fun theAcceptanceDeadlineIsWiredIntoAcceptAndWork() {
        val source = java.io.File("src/main/java/com/envi/wispr/polish/PolishService.kt").readText()
        val accept = source.substringAfter("private fun accept(").substringBefore("\n        override fun warmUpWithPolicy(")
        val arm = accept.indexOf("deadline.arm(LocalPolishBudget.forModel(effectivePolicy.model).hardMs)")
        assertTrue("armed from the shipped budget, before the request is queued", arm >= 0 && arm < accept.indexOf("executor.execute {"))
        assertTrue("the rollback asks who owns the request", accept.contains("if (!settleSubmissionFailure(acceptance)) return"))
        val work = source.substringAfter("private fun work(").substringBefore("\n    /**")
        assertTrue("the worker checks the deadline before anything else", work.contains(") {\n        // The acceptance expiry already answered") && work.contains("if (!beginLocalWork(acceptance)) return"))
        assertTrue("the only hand-off to generation", work.contains("enterGeneration(") && !work.contains("deadline.arm(budget.hardMs)"))
        assertTrue("the settlement decides the finally", work.contains("settlement.finish {"))
    }

    /**
     * Drift Guard, #711 source shape: `warmUpAndObserveColdCache` and `ensureModelLoaded` share `loadLock` without
     * AB-BA `@Synchronized`, `finishWarm` and `onTrimMemory` retain `coldCacheObservers`, and `onDestroy` emits
     * `onOrderlyRuntimeClosed` only when `activeRuntime?.close()` succeeds (killing the process on throw).
     */
    @Test fun coldCacheObserverAdmissionsLockingAndCloseSemanticsArePreserved() {
        val source = java.io.File("src/main/java/com/envi/wispr/polish/PolishService.kt").readText()
        assertTrue("shared MODEL_LOAD_DEADLINE_MS", source.contains("internal const val MODEL_LOAD_DEADLINE_MS"))
        assertTrue("shared ORDERLY_CLOSE_BOUND_MS", source.contains("internal const val ORDERLY_CLOSE_BOUND_MS"))
        val beforeEnsure = source.substringAfter("private fun ensureModelLoaded").let { _ ->
            source.substringBefore("private fun ensureModelLoaded(policy: PolishPolicy.LocalS1)")
        }
        assertFalse("ensureModelLoaded must not acquire service monitor ahead of loadLock",
            beforeEnsure.takeLast(60).contains("@Synchronized"))

        val warm = source.substringAfter("override fun warmUpAndObserveColdCache(").substringBefore("\n        }\n    }")
        assertTrue("cold warm-up inspects EG-1 cache and registers observer under loadLock",
            warm.contains("synchronized(loadLock)") && warm.contains("eg1CacheBuilt()") && warm.contains("coldCacheObservers +="))

        val finish = source.substringAfter("private fun finishWarm()").substringBefore("\n    private fun eg1CacheBuilt()")
        assertTrue("finishWarm snapshots observers without clearing them",
            finish.contains("coldCacheObservers.toList()") && !finish.contains("coldCacheObservers.clear()"))

        val destroy = source.substringAfter("override fun onDestroy()").substringBefore("\n    /**")
        assertTrue("onOrderlyRuntimeClosed runs only after clean activeRuntime?.close()",
            destroy.contains("if (closedCleanly)") &&
                destroy.contains("observer.onOrderlyRuntimeClosed()") &&
                destroy.contains("endProcess(\"orderly polish runtime close threw\")"))
    }
}
