package com.envi.wispr.ui

import com.envi.wispr.polish.PolishPolicy
import com.envi.wispr.providers.PolicyRead
import com.envi.wispr.providers.Provider
import com.envi.wispr.providers.SelfHostedProtocol
import com.envi.wispr.settings.AppPreferencesState
import com.envi.wispr.vocabulary.CustomTerm
import com.envi.wispr.vocabulary.StructuredTermRestorer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Product Outcome (#290, #294): every take goes on to record within a fixed time. The vocabulary matcher and the
 * policy read are limbs with one deadline; a throw or a hang in either starts the take on its fallback (no custom
 * words, or the last read policy) with one defect, and a take cancelled during the wait reports nothing.
 *
 * Each row waits on a subject-fired signal (the recorder going live, the polish request) and names the compiling
 * mutation that turns it red (recorded in the PR's receipts).
 */
class TakePreparationBoundTest {
    private val rig = DictationSessionRig()
    private val released = CountDownLatch(1)

    @After fun tearDown() {
        released.countDown()
        rig.policyHold?.complete(Unit)
        rig.close()
    }

    private val term = CustomTerm(spelling = "Envious", aliases = listOf("envious"))
    private val withTerm = SessionPreferencesSource(
        preferenceStates = flow { emit(AppPreferencesState()) },
        terms = flow { emit(listOf(term)) },
        migrateLegacyTerms = {},
        log = rig.log,
    )

    private fun preparationDefects() = rig.defects.filter { it.first == "take_preparation_failed" }

    private fun policyDefects() = rig.defects.map { it.first }.filter { it == "polish_policy_unreadable" }

    private fun goLive(coordinator: DictationSessionCoordinator) {
        coordinator.onCreated()
        rig.command(coordinator, DictationSessionService.ACTION_START)
        rig.surface.awaitShown()
    }

    /**
     * The subject's own start timings: the bind came at least [boundMs] and well under a second past it after the
     * settings answered, so the take waited for the bound and no longer.
     */
    private fun assertBoundHeld(boundMs: Long) {
        rig.polish.awaitRequest().onOutcome(rig.polish.outcome("Hello envious."))
        rig.endings.awaitOne()
        val facts = rig.endings.facts.single()
        val waited = checkNotNull(facts.bindRequestedMs) - checkNotNull(facts.settingsAnswerMs)
        assertTrue("waited $waited ms for a $boundMs ms bound", waited in boundMs until boundMs + 1_000L)
    }

    /** The raw text the polish request carried: the vocabulary restoration shows whether the matcher was used. */
    private fun rawSentToPolish(coordinator: DictationSessionCoordinator): String? {
        rig.command(coordinator, DictationSessionService.ACTION_STOP)
        rig.speech.awaitRequest().onResult("hello envious")
        rig.polish.awaitRequest { "log: ${rig.log.lines}" }
        return rig.polish.lastRawText
    }

    /** Row 1. A matcher that throws: the take records, restores no custom words, one `error` defect. MUTATION m1: the job's catch removed. */
    @Test fun aMatcherThatThrowsStartsTheTakeWithNoCustomWords() {
        val coordinator = rig.coordinator(preferences = withTerm, compileMatcher = { error("broken term") })
        goLive(coordinator)
        assertEquals("no custom word was restored", "hello envious", rawSentToPolish(coordinator))
        assertEquals(listOf(mapOf("take_id" to preparationDefects().single().second["take_id"], "step" to "matcher", "kind" to "error")), preparationDefects().map { it.second })
    }

    /** Row 3. A matcher that never finishes: the take records by the bound, no custom words, one `timeout` defect. MUTATION m3: the matcher awaited without the deadline. */
    @Test fun aMatcherThatNeverFinishesStartsTheTakeByTheBound() {
        val coordinator = rig.coordinator(preferences = withTerm, preparationBoundMs = 100L, compileMatcher = { terms -> released.await(); StructuredTermRestorer.compile(terms) })
        goLive(coordinator)
        assertEquals("no custom word was restored", "hello envious", rawSentToPolish(coordinator))
        assertEquals(listOf("timeout"), preparationDefects().map { it.second["kind"] })
        assertBoundHeld(100L)
    }

    /** A healthy matcher still restores the custom words (the control for rows 1 and 3). */
    @Test fun aHealthyMatcherRestoresTheCustomWords() {
        val coordinator = rig.coordinator(preferences = withTerm, preparationBoundMs = 100L)
        goLive(coordinator)
        assertEquals("hello Envious", rawSentToPolish(coordinator))
        assertTrue(preparationDefects().isEmpty())
    }

    /**
     * Row 2 (#294). A policy read that never answers: the take records by the bound and polishes on the process's last
     * read policy, with exactly one `polish_policy_unreadable`. MUTATION m2: the policy awaited without the deadline.
     */
    @Test fun aPolicyReadThatNeverAnswersUsesTheLastReadPolicy() {
        val lastRead = PolishPolicy.Cloud(Provider.SELF_HOSTED_POLISH, "llama3.2", "http://localhost:8080/v1", SelfHostedProtocol.OLLAMA)
        rig.lastReadPolicy = lastRead
        rig.policyHold = CompletableDeferred()
        val coordinator = rig.coordinator(preparationBoundMs = 100L)
        goLive(coordinator)
        rawSentToPolish(coordinator)
        assertEquals(lastRead, rig.polish.lastPolicy)
        assertEquals(listOf("polish_policy_unreadable"), policyDefects())
        assertTrue(preparationDefects().isEmpty())
        assertBoundHeld(100L)
    }

    /**
     * Row 4. The two run side by side: with the matcher held, the policy read starts AND answers before the deadline,
     * so the take polishes on the FRESH policy even though the matcher falls back. MUTATION m4: the policy job started
     * only after the matcher returned (the read then never runs before the deadline and the take falls back).
     */
    @Test fun thePolicyAnswersWhileTheMatcherIsHeld() {
        val fresh = PolishPolicy.Cloud(Provider.SELF_HOSTED_POLISH, "fresh", "http://localhost:8080/v1", SelfHostedProtocol.OLLAMA)
        rig.policyRead = PolicyRead.Fresh(fresh)
        rig.lastReadPolicy = PolishPolicy.Off
        val order = CopyOnWriteArrayList<String>()
        val coordinator = rig.coordinator(preparationBoundMs = 300L, compileMatcher = { terms -> order += "matcher held"; released.await(); StructuredTermRestorer.compile(terms) })
        goLive(coordinator)
        rawSentToPolish(coordinator)
        assertEquals("the fresh policy answered in time", fresh, rig.polish.lastPolicy)
        assertTrue("no policy fallback", policyDefects().isEmpty())
        assertEquals(listOf("timeout"), preparationDefects().map { it.second["kind"] })
        assertEquals(listOf("matcher held"), order.toList())
    }

    /** Row 5. `admitTake` throws: the take still records. MUTATION m5: the wrapper removed. */
    @Test fun anAdmissionThatThrowsNeverPreventsTheTake() {
        val coordinator = rig.coordinator(admit = { _, _ -> error("journal broken") })
        goLive(coordinator)
        assertTrue(rig.log.lines.any { it.contains("Journal admission failed to queue") })
    }

    /** Row 6. An admission that completes exceptionally: the take still records. MUTATION m6: the admission wait's catch removed. */
    @Test fun anAdmissionThatFailsNeverPreventsTheTake() {
        val coordinator = rig.coordinator(admit = { _, _ -> CompletableDeferred<Boolean>().apply { completeExceptionally(IllegalStateException("journal broken")) } })
        goLive(coordinator)
        assertTrue(rig.log.lines.any { it.contains("Journal admission failed:") })
    }

    /**
     * Row 7. A cancel while the take is starting and its preparation is held: the take leaves STARTING, both
     * jobs are cancelled (the held policy read sees it), and nothing is reported or bound. MUTATION m7: the fallbacks
     * taken before the STARTING check; MUTATION m8: the cancel does not cancel the jobs.
     *
     * No elapsed time is the oracle: the row waits on the jobs' own completion. The held policy read finishing is the
     * cancel reaching it, and the start coroutine finishing is the moment it has decided, after which nothing can
     * report or bind any more. The real 3 s bound still runs, because m7 is only visible once the bound expires.
     */
    @Test fun aCancelDuringThePreparationWaitReportsNothingAndStopsBothJobs() {
        val entered = CountDownLatch(1)
        rig.policyHold = CompletableDeferred()
        // A long bound, so the cancel alone (never the bound's own clean-up) can stop the held read in time.
        val coordinator = rig.coordinator(preferences = withTerm, preparationBoundMs = 3_000L, compileMatcher = { terms -> entered.countDown(); released.await(); StructuredTermRestorer.compile(terms) })
        coordinator.onCreated()
        val session = checkNotNull(rig.scope.coroutineContext[Job]) { "the rig's session scope carries no Job" }
        val alreadyRunning = session.children.toSet()
        rig.command(coordinator, DictationSessionService.ACTION_START)
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        assertTrue("the policy read is in its held read", rig.policyEntered.await(10, TimeUnit.SECONDS))
        // What this START added to the session scope: the take's start coroutine (a launch) and its two preparation
        // jobs (the matcher and the policy read, each an async). Named, so a change in that shape fails here, loudly.
        val added = session.children.toSet() - alreadyRunning
        val (preparationJobs, starts) = added.partition { it is Deferred<*> }
        assertEquals("the START added one start coroutine and two preparation jobs: $added", 1 to 2, starts.size to preparationJobs.size)
        rig.command(coordinator, DictationSessionService.ACTION_CANCEL)
        // The cancel waits for the capture's own ending, which the rig's bound-from-the-start capture never sends
        // (as the #258 rows note), so the take's terminal is not awaited here; the cancel reaching the jobs is.
        // The matcher is blocked on [released] until tear-down, so the held policy read is the only preparation job
        // that can finish, and it finishes only by being cancelled. The bound only fails the row: without the cancel,
        // the read would be stopped by the start coroutine's own clean-up after the 3 s bound, never before.
        assertTrue(
            "the held policy read was not cancelled by the cancel, well before the 3 s bound",
            anyFinishesWithin(preparationJobs, 1_500L) && rig.policyCancelled,
        )
        // The start coroutine finishing is the signal it has decided: past this point it can report or bind nothing.
        assertTrue(
            "the start coroutine never finished, so whether it would report or bind is still open",
            anyFinishesWithin(starts, 10_000L),
        )
        assertTrue("no preparation defect for a cancelled take", preparationDefects().isEmpty())
        assertTrue("no policy defect for a cancelled take", policyDefects().isEmpty())
        assertTrue("no bind", "bind" !in rig.pipeline.events)
    }

    /**
     * Row 8. A policy read whose answer is stamped past the deadline is late even when it is already there when the
     * owner looks: the take uses the policy read BEFORE this take, even though the late read already replaced the
     * process's last read as it landed (review round 2). MUTATION m9: `awaitBy` ignores the finish stamp; MUTATION m10:
     * the fallback reads the process's last read at fallback time instead of before the read started.
     */
    @Test fun anAnswerStampedPastTheDeadlineIsLate() {
        val lastRead = PolishPolicy.Cloud(Provider.SELF_HOSTED_POLISH, "last", "http://localhost:8080/v1", SelfHostedProtocol.OLLAMA)
        val fresh = PolishPolicy.Cloud(Provider.SELF_HOSTED_POLISH, "fresh", "http://localhost:8080/v1", SelfHostedProtocol.OLLAMA)
        rig.lastReadPolicy = lastRead
        rig.policyRead = PolicyRead.Fresh(fresh)
        val now = java.util.concurrent.atomic.AtomicLong(10_000L)
        rig.host.clock = { now.get() }
        // The read answers at once, but its clock reads far past the deadline as it does, and, like the production
        // reader, it replaces the process's last read as it lands.
        rig.policyAnswering = {
            now.addAndGet(60_000L)
            rig.lastReadPolicy = fresh
        }
        // The policy read is HELD until the preparer has computed its deadline and started the matcher job. The
        // preparer takes the deadline from the host clock AFTER the policy job is launched, and the read's answer
        // advances that clock by 60 s as it lands; a read that answered first made the deadline 60 s later too, so
        // the answer was on time and the row failed on a loaded machine (#389). Releasing the read from the
        // matcher's own entry makes the order the row asserts (deadline first, late stamp after) the only order.
        val matcherStarted = CountDownLatch(1)
        rig.policyHold = CompletableDeferred()
        val releaser = Thread {
            matcherStarted.await(10, TimeUnit.SECONDS)
            rig.policyHold?.complete(Unit)
        }.apply { isDaemon = true; start() }
        val coordinator = rig.coordinator(
            preparationBoundMs = 1_000L,
            compileMatcher = { terms -> matcherStarted.countDown(); StructuredTermRestorer.compile(terms) },
        )
        goLive(coordinator)
        rawSentToPolish(coordinator)
        releaser.join(10_000L)
        assertEquals(lastRead, rig.polish.lastPolicy)
        assertEquals(listOf("polish_policy_unreadable"), policyDefects())
    }

    /** Whether any of [jobs] finished within [boundMs]: the jobs' own completion is the signal; the bound only fails the row. */
    private fun anyFinishesWithin(jobs: Collection<Job>, boundMs: Long): Boolean = runBlocking {
        withTimeoutOrNull(boundMs) { select<Unit> { jobs.forEach { job -> job.onJoin {} } } } != null
    }
}
