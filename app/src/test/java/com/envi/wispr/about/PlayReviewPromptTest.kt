package com.envi.wispr.about

import com.envi.wispr.paste.AutoPasteAvailability
import com.envi.wispr.telemetry.InstallSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * #611: who is asked for a Play rating, which visits may ask, how one waits for a quiet moment (#671), and how one attempt ends. Decision and orchestration
 * tests; Play itself is a double, so whether Google's card appears is the phone pass's question, not this file's.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlayReviewPromptTest {
    private val day = TimeUnit.DAYS.toMillis(1)
    private val utc: ZoneId = ZoneOffset.UTC
    private val now = 1_800_000_000_000L
    private val ready = ReviewPromptPrefs(onboardingComplete = true, lastAskedMs = null)

    /** [count] rows spread over [days] distinct UTC days, the newest an hour ago. */
    private fun rows(count: Int, days: Int): List<Long> = List(count) { i -> now - 3_600_000L - (i % days) * day }

    private fun decide(prefs: ReviewPromptPrefs = ready, source: InstallSource = InstallSource.PLAY, rows: List<Long> = rows(10, 3), zone: ZoneId = utc) =
        ReviewPolicy.decide(prefs, source, rows, now, zone, ReviewUse.CARD)

    @Test
    fun anEstablishedPlayUserIsAsked() {
        assertEquals(ReviewEligibility.Ask, decide())
    }

    @Test
    fun everyHoldHasItsCase() {
        assertEquals(ReviewEligibility.Hold(ReviewHold.ONBOARDING), decide(prefs = ready.copy(onboardingComplete = false)))
        for (source in InstallSource.entries.filter { it != InstallSource.PLAY }) {
            assertEquals(source.name, ReviewEligibility.Hold(ReviewHold.NOT_PLAY), decide(source = source))
        }
        assertEquals(ReviewEligibility.Hold(ReviewHold.ASKED_RECENTLY), decide(prefs = ready.copy(lastAskedMs = now - day)))
        assertEquals(ReviewEligibility.Hold(ReviewHold.TOO_FEW_DICTATIONS), decide(rows = rows(9, 3)))
        assertEquals(ReviewEligibility.Hold(ReviewHold.TOO_FEW_DAYS), decide(rows = rows(30, 2)))
    }

    @Test
    fun theCooldownEndsAtExactlyNinetyDays() {
        val cooldown = ReviewPolicy.COOLDOWN_MS
        assertEquals(TimeUnit.DAYS.toMillis(90), cooldown)
        assertEquals(ReviewEligibility.Hold(ReviewHold.ASKED_RECENTLY), decide(prefs = ready.copy(lastAskedMs = now - cooldown + 1)))
        assertEquals(ReviewEligibility.Ask, decide(prefs = ready.copy(lastAskedMs = now - cooldown)))
    }

    @Test
    fun aClockThatMovedBackNeverAsks() {
        assertEquals("a reservation from the future holds", ReviewEligibility.Hold(ReviewHold.ASKED_RECENTLY), decide(prefs = ready.copy(lastAskedMs = now + day)))
        val future = List(10) { now + (it + 1) * day }
        assertEquals("rows dated after now do not count", ReviewEligibility.Hold(ReviewHold.TOO_FEW_DICTATIONS), decide(rows = rows(9, 3) + future))
    }

    @Test
    fun daysAreLocalDatesInTheUsersZone() {
        // Two rows either side of UTC midnight: one UTC day apart, the same day in New York.
        val midnight = now - now % day
        val split = List(5) { midnight - 60_000L } + List(5) { midnight + 60_000L } + listOf(midnight - 3 * day)
        val nowAfter = midnight + 3_600_000L
        assertEquals(ReviewEligibility.Ask, ReviewPolicy.decide(ready, InstallSource.PLAY, split, nowAfter, utc, ReviewUse.CARD))
        assertEquals(
            ReviewEligibility.Hold(ReviewHold.TOO_FEW_DAYS),
            ReviewPolicy.decide(ready, InstallSource.PLAY, split, nowAfter, ZoneId.of("America/New_York"), ReviewUse.CARD),
        )
    }

    @Test
    fun anOldDayIsNeverHiddenBehindRecentRows() {
        val recent = List(200) { now - 3_600_000L - (it % 2) * day }
        assertEquals(ReviewEligibility.Ask, decide(rows = recent + (now - 400 * day)))
    }

    @Test
    fun onlyAnInstanceTheUserOpenedMayEverAsk() {
        val main = android.content.Intent.ACTION_MAIN
        fun open(action: String? = main, launcher: Boolean = true, data: Boolean = false, recents: Boolean = false, home: Boolean = true) =
            isUserOpen(action, launcher, data, recents) { home }
        assertTrue(open())
        assertTrue("Recents replays the launcher intent, and Android is its sender", open(recents = true, home = false))
        assertFalse("Android Settings' App info, Open sends the same intent from another app", open(home = false))
        assertFalse("explicit intents: microphone redirect, polish notice, guide return", open(action = null, launcher = false))
        assertFalse("an explicit intent reopened from Recents", open(action = null, launcher = false, recents = true))
        assertFalse("MAIN without the launcher category", open(launcher = false))
        assertFalse("an open carrying data", open(data = true))
        var asked = false
        isUserOpen(null, false, false, false) { asked = true; true }
        assertFalse("the sender's extras are read only for a launcher-shaped open", asked)
        assertFalse(callerNamedReferrer(hasReferrerExtra = false, hasReferrerNameExtra = false))
        assertTrue("a sender posing as the home app", callerNamedReferrer(hasReferrerExtra = true, hasReferrerNameExtra = false))
        assertTrue(callerNamedReferrer(hasReferrerExtra = false, hasReferrerNameExtra = true))
    }

    @Test
    fun aVisitIsAFirstOpenOrAReturnAfterFiveMinutes() {
        val away = RATING_VISIT_AWAY_MS
        assertEquals(TimeUnit.MINUTES.toMillis(5), away)
        val at = 50_000_000L
        fun visit(user: Boolean = true, restored: Boolean = false, stopped: Long? = null) = isRatingVisit(user, restored, stopped, at)
        assertTrue("a cold open", visit())
        assertFalse("back a moment too soon", visit(stopped = at - away + 1))
        assertTrue("back after five minutes", visit(stopped = at - away))
        assertTrue("back hours after the process was killed", visit(restored = true, stopped = at - 10 * away))
        assertFalse("a rotation stops and restarts within moments", visit(restored = true, stopped = at - 40))
        assertFalse("restored with no known stop time", visit(restored = true))
        assertFalse("a stop time from before a reboot", visit(restored = true, stopped = at + 1))
        assertFalse("App info, Open: neither the open nor a later return", visit(user = false) || visit(user = false, stopped = at - 10 * away))
    }

    /** One attempt's doubles; [run] drives it under a test dispatcher. */
    private inner class Rig(
        var prefs: ReviewPromptPrefs? = ready,
        var source: InstallSource = InstallSource.PLAY,
        var history: List<Long> = rows(10, 3),
    ) {
        val reports = mutableListOf<ReviewPromptResult>()
        val helds = mutableListOf<ReviewHeldReason>()
        val disturbances = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var keyboard = false
        val reserved = mutableListOf<Long>()
        var historyReads = 0
        var foreground = true
        var blocker: ReviewHeldReason? = null
        var autoPaste: AutoPasteAvailability = AutoPasteAvailability.LIVE
        var detaches = 0
        var requestCalls = 0
        var launches = 0
        var failReserve = false
        var onReserve: () -> Unit = {}
        var historyFails = false
        var updatePending = false
        var request: suspend () -> ReviewFlow = { flow() }
        val guard = AtomicBoolean(false)

        val order = mutableListOf<String>()
        fun flow() = ReviewFlow { launches++; order += "launch" }

        fun attempt(dispatcher: kotlinx.coroutines.CoroutineDispatcher) = PlayReviewAttempt(
            readPrefs = { prefs },
            installSource = { source },
            delivered = { historyReads++; if (historyFails) error("disk"); history },
            modelUpdateQuestion = { updatePending },
            reserve = { if (failReserve) error("disk full"); reserved += it; onReserve() },
            gateway = { requestCalls++; request() },
            inForeground = { foreground },
            blocker = { blocker },
            autoPaste = { autoPaste },
            keyboardOpen = { keyboard },
            disturbances = disturbances,
            detachListeners = { detaches++; order += "detach" },
            report = { reports += it },
            held = { helds += it },
            clock = { now },
            zone = { utc },
            io = dispatcher,
            inFlight = guard,
        )
    }

    @Test
    fun theAskPathReservesBeforeLaunchAndCountsTheLaunchWhenItReturns() = runTest {
        val rig = Rig()
        rig.attempt(StandardTestDispatcher(testScheduler)).run()
        assertEquals(listOf(now), rig.reserved)
        assertEquals(1, rig.launches)
        assertEquals("counted when the call returns, never waiting on Play's completion", listOf(ReviewPromptResult.LAUNCH_CALLED), rig.reports)
        assertFalse("the guard is released", rig.guard.get())
        assertEquals("Play's card takes focus, so the listeners are gone before it launches", "detach", rig.order.first())
        assertTrue(rig.order.indexOf("detach") < rig.order.indexOf("launch"))
    }

    @Test
    fun aThrowingLaunchIsLaunchFailed() = runTest {
        val rig = Rig()
        rig.request = { ReviewFlow { error("play") } }
        rig.attempt(StandardTestDispatcher(testScheduler)).run()
        assertEquals(listOf(ReviewPromptResult.LAUNCH_FAILED), rig.reports)
        assertEquals("the reservation stands", listOf(now), rig.reserved)
    }

    @Test
    fun holdsSendNothingAndAHeldUserCostsNoHistoryRead() = runTest {
        val rig = Rig(prefs = ready.copy(onboardingComplete = false))
        rig.attempt(StandardTestDispatcher(testScheduler)).run()
        assertEquals(0, rig.historyReads)
        val few = Rig(history = rows(3, 3))
        few.attempt(StandardTestDispatcher(testScheduler)).run()
        assertTrue(rig.reports.isEmpty() && few.reports.isEmpty() && few.reserved.isEmpty() && few.launches == 0)
        assertTrue("a new user's visit is not worth a row", rig.helds.isEmpty() && few.helds.isEmpty())
        val asked = Rig(prefs = ready.copy(lastAskedMs = now - day)).apply { blocker = ReviewHeldReason.BUSY }
        asked.attempt(StandardTestDispatcher(testScheduler)).run()
        assertTrue("nor is one in the cooldown", asked.helds.isEmpty())
    }

    @Test
    fun unreadableStorageNeverAsks() = runTest {
        val noPrefs = Rig(prefs = null)
        noPrefs.attempt(StandardTestDispatcher(testScheduler)).run()
        val noHistory = Rig().apply { historyFails = true }
        noHistory.attempt(StandardTestDispatcher(testScheduler)).run()
        for (rig in listOf(noPrefs, noHistory)) {
            assertTrue(rig.reports.isEmpty() && rig.reserved.isEmpty() && rig.launches == 0)
            assertFalse(rig.guard.get())
        }
    }

    @Test
    fun aRequestThatFailsThrowsOrTimesOutWritesNothing() = runTest {
        val failures: List<suspend () -> ReviewFlow> = listOf({ error("no play store") }, { awaitCancellation() })
        for (failure in failures) {
            val rig = Rig().apply { request = failure }
            rig.attempt(StandardTestDispatcher(testScheduler)).run()
            assertEquals(listOf(ReviewPromptResult.REQUEST_FAILED), rig.reports)
            assertTrue(rig.reserved.isEmpty() && rig.launches == 0)
            assertFalse(rig.guard.get())
        }
    }

    @Test
    fun aFailedReservationNeverLaunches() = runTest {
        val rig = Rig().apply { failReserve = true }
        rig.attempt(StandardTestDispatcher(testScheduler)).run()
        assertEquals(listOf(ReviewPromptResult.COOLDOWN_WRITE_FAILED), rig.reports)
        assertEquals(0, rig.launches)
    }

    @Test
    fun leavingBeforeTheRequestSendsNothingAndLeavingLaterIsNotResumedOnce() = runTest {
        val before = Rig().apply { foreground = false }
        before.attempt(StandardTestDispatcher(testScheduler)).run()
        assertTrue(before.reports.isEmpty() && before.reserved.isEmpty())
        assertEquals(listOf(ReviewHeldReason.NEVER_QUIET), before.helds)

        val duringRequest = Rig()
        duringRequest.request = { duringRequest.foreground = false; duringRequest.flow() }
        duringRequest.attempt(StandardTestDispatcher(testScheduler)).run()
        assertTrue("left while Play prepared: no cooldown spent", duringRequest.reserved.isEmpty())
        assertEquals(listOf(ReviewPromptResult.NOT_RESUMED), duringRequest.reports)

        val afterReserve = Rig()
        afterReserve.onReserve = { afterReserve.foreground = false }
        afterReserve.attempt(StandardTestDispatcher(testScheduler)).run()
        assertEquals("left during the reservation write: it is kept", listOf(now), afterReserve.reserved)
        assertEquals(listOf(ReviewPromptResult.NOT_RESUMED), afterReserve.reports)
        assertEquals(0, afterReserve.launches)
    }

    @Test
    fun anEarlierPlayRequestStillOpenIsAHold() = runTest {
        val rig = Rig()
        rig.request = { throw PlayRequestStillOpen() }
        rig.attempt(StandardTestDispatcher(testScheduler)).run()
        assertTrue("Play was never asked, so no requested row and no cooldown", rig.reports.isEmpty() && rig.reserved.isEmpty())
        assertEquals(listOf(ReviewHeldReason.PLAY_REQUEST_OPEN), rig.helds)
        assertFalse(rig.guard.get())
    }

    @Test
    fun onlyAnInstallPlayItselfStartedCountsAsPlay() {
        assertEquals(InstallSource.PLAY, reviewInstallSource("com.android.vending", "com.android.vending"))
        assertEquals("a sideload whose record names Play", InstallSource.OTHER, reviewInstallSource("com.android.vending", "com.android.shell"))
        assertEquals(InstallSource.OTHER, reviewInstallSource("com.android.vending", null))
        assertEquals(InstallSource.NONE, reviewInstallSource(null, null))
    }

    @Test
    fun aVisitShowingTheModelUpdateQuestionNeverShowsTheCard() = runTest {
        val rig = Rig().apply { updatePending = true }
        rig.attempt(StandardTestDispatcher(testScheduler)).run()
        assertTrue(rig.reports.isEmpty() && rig.reserved.isEmpty() && rig.launches == 0)
        assertEquals(listOf(ReviewHeldReason.MODEL_QUESTION), rig.helds)
        assertFalse(rig.guard.get())

        rig.updatePending = false
        rig.attempt(StandardTestDispatcher(testScheduler)).run()
        assertEquals("answered: a later visit may ask", 1, rig.launches)
    }

    @Test
    fun aDictationInProgressIsNeverInterrupted() = runTest {
        val before = Rig().apply { blocker = ReviewHeldReason.BUSY }
        before.attempt(StandardTestDispatcher(testScheduler)).run()
        assertTrue("a take running all visit asks nothing", before.reports.isEmpty() && before.reserved.isEmpty() && before.launches == 0)
        assertEquals(listOf(ReviewHeldReason.BUSY), before.helds)

        val during = Rig()
        during.request = { during.blocker = ReviewHeldReason.BUSY; during.flow() }
        during.attempt(StandardTestDispatcher(testScheduler)).run()
        assertEquals("a take started while Play prepared: no launch", listOf(ReviewPromptResult.NOT_RESUMED), during.reports)
        assertEquals(0, during.launches)
        assertTrue("and no cooldown spent on an ask that never happened", during.reserved.isEmpty())
    }

    @Test
    fun cancellationWhileTheRequestIsPendingIsNotResumedOnceAndNeverRestarts() = runTest {
        val rig = Rig()
        val started = CompletableDeferred<Unit>()
        rig.request = { started.complete(Unit); awaitCancellation() }
        val job = launch { rig.attempt(StandardTestDispatcher(testScheduler)).run() }
        advanceTimeBy(3_100); runCurrent()
        assertTrue(started.isCompleted)
        job.cancel()
        advanceUntilIdle()
        assertEquals(listOf(ReviewPromptResult.NOT_RESUMED), rig.reports)
        assertTrue(rig.reserved.isEmpty() && rig.launches == 0)
        assertFalse(rig.guard.get())
    }

    @Test
    fun cancellationBeforeTheRequestSendsNothing() = runTest {
        val rig = Rig()
        val gate = CompletableDeferred<Unit>()
        val slowPrefs = PlayReviewAttempt(
            readPrefs = { gate.await(); ready }, installSource = { InstallSource.PLAY }, delivered = { rig.history },
            reserve = { rig.reserved += it }, gateway = { rig.flow() }, modelUpdateQuestion = { false }, inForeground = { true }, blocker = { null }, autoPaste = { AutoPasteAvailability.LIVE }, keyboardOpen = { false }, disturbances = rig.disturbances, detachListeners = {},
            report = { rig.reports += it }, held = { rig.helds += it }, clock = { now }, zone = { utc }, io = StandardTestDispatcher(testScheduler), inFlight = rig.guard,
        )
        val job = launch { slowPrefs.run() }
        runCurrent()
        job.cancel()
        advanceUntilIdle()
        assertTrue(rig.reports.isEmpty())
        assertFalse(rig.guard.get())
    }

    @Test
    fun oneAttemptAtATime() = runTest {
        val rig = Rig()
        val held = CompletableDeferred<ReviewFlow>()
        rig.request = { held.await() }
        val first = launch { rig.attempt(StandardTestDispatcher(testScheduler)).run() }
        runCurrent()
        assertTrue(rig.guard.get())
        rig.attempt(StandardTestDispatcher(testScheduler)).run()
        assertEquals("the second attempt returned at the guard, before reading History", 1, rig.historyReads)
        held.complete(rig.flow())
        advanceUntilIdle()
        first.join()
        assertFalse(rig.guard.get())
        assertEquals(listOf(ReviewPromptResult.LAUNCH_CALLED), rig.reports)
    }

    @Test
    fun aTouchPostponesTheCardInsteadOfEndingTheVisit() = runTest {
        val rig = Rig()
        val job = launch { rig.attempt(StandardTestDispatcher(testScheduler)).run() }
        advanceTimeBy(2_900); runCurrent()
        rig.disturbances.tryEmit(Unit); runCurrent()
        advanceTimeBy(2_900); runCurrent()
        assertEquals("three quiet seconds have not passed since the touch", 0, rig.launches)
        advanceTimeBy(200); runCurrent()
        assertEquals(1, rig.launches)
        job.join()
        assertTrue(rig.helds.isEmpty())
    }

    @Test
    fun aScreenThatFallsQuietByItselfIsAsked() = runTest {
        val changes: List<Pair<(Rig) -> Unit, (Rig) -> Unit>> = listOf(
            Pair({ it.blocker = ReviewHeldReason.BUSY }, { it.blocker = null }),
            Pair({ it.keyboard = true }, { it.keyboard = false }),
        )
        for ((block, clear) in changes) {
            val rig = Rig().also(block)
            val job = launch { rig.attempt(StandardTestDispatcher(testScheduler)).run() }
            advanceTimeBy(10_000); runCurrent()
            assertEquals(0, rig.launches)
            clear(rig)
            advanceTimeBy(6_100); runCurrent()
            assertEquals("no touch or focus change was needed", 1, rig.launches)
            job.join()
        }
    }

    @Test
    fun aVisitThatNeverFallsQuietGivesUpAfterTwoMinutesWithOneReason() = runTest {
        val rig = Rig().apply { keyboard = true }
        val start = testScheduler.currentTime
        rig.attempt(StandardTestDispatcher(testScheduler)).run()
        assertEquals(120_000L, testScheduler.currentTime - start)
        assertEquals(listOf(ReviewHeldReason.NEVER_QUIET), rig.helds)
        assertTrue(rig.reports.isEmpty() && rig.reserved.isEmpty())
    }

    @Test
    fun leavingWhileWaitingReportsWhatWasInTheWayElseThatTheyLeft() = runTest {
        for (blocker in listOf(null, ReviewHeldReason.OTHER_SERVICE, ReviewHeldReason.FAILED_TAKE)) {
            val rig = Rig().also { it.blocker = blocker }
            val job = launch { rig.attempt(StandardTestDispatcher(testScheduler)).run() }
            advanceTimeBy(1_000); runCurrent()
            job.cancel()
            advanceUntilIdle()
            assertEquals(listOf(blocker ?: ReviewHeldReason.LEFT_EARLY), rig.helds)
            assertTrue(rig.reports.isEmpty() && rig.reserved.isEmpty())
            assertFalse(rig.guard.get())
        }
    }

    @Test
    fun aTouchEndsAnAttemptOnlyOncePlayWasAsked() = runTest {
        var asking = false
        val job = launch { awaitCancellation() }
        val visit = ReviewVisit(job, { asking }, MutableSharedFlow(extraBufferCapacity = 1))
        visit.disturbed()
        assertFalse(job.isCancelled)
        asking = true
        visit.disturbed()
        assertTrue(job.isCancelled)
    }

    @Test
    fun autoPasteHelpersClassifyEveryAvailabilityState() {
        assertEquals(null, autoPasteReviewHold(AutoPasteAvailability.LIVE))
        assertEquals(ReviewHeldReason.AUTO_PASTE_UNAVAILABLE, autoPasteReviewHold(AutoPasteAvailability.NOT_PERMITTED))
        assertEquals(ReviewHeldReason.AUTO_PASTE_UNAVAILABLE, autoPasteReviewHold(AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY))
        assertEquals(ReviewHeldReason.AUTO_PASTE_UNAVAILABLE, autoPasteReviewHold(AutoPasteAvailability.PERMITTED_NOT_RUNNING))

        assertTrue(autoPasteRevoked(AutoPasteAvailability.NOT_PERMITTED))
        assertTrue(autoPasteRevoked(AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY))
        assertFalse(autoPasteRevoked(AutoPasteAvailability.PERMITTED_NOT_RUNNING))
        assertFalse(autoPasteRevoked(AutoPasteAvailability.LIVE))
    }

    @Test
    fun aVisitStartedWithAutoPasteRevokedHoldsEvenIfFixedBeforeScreenReady() = runTest {
        for (initial in listOf(AutoPasteAvailability.NOT_PERMITTED, AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY)) {
            val rig = Rig().apply { autoPaste = initial }
            val screenReady = MutableStateFlow(false)
            // Constructed at visit creation (before `screenReady` emits), matching `PlayReviewPrompt.start`.
            val attempt = rig.attempt(StandardTestDispatcher(testScheduler))
            val job = launch {
                screenReady.first { it }
                attempt.run()
            }
            runCurrent()
            // User flips auto-paste back on via Accessibility Shortcut while screen is still loading.
            rig.autoPaste = AutoPasteAvailability.LIVE
            screenReady.value = true
            advanceUntilIdle()
            job.join()

            assertEquals("$initial: zero Play requests", 0, rig.requestCalls)
            assertEquals("$initial: zero Play launches", 0, rig.launches)
            assertTrue("$initial: zero cooldown writes", rig.reserved.isEmpty())
            assertTrue("$initial: zero requested telemetry", rig.reports.isEmpty())
            assertEquals(listOf(ReviewHeldReason.AUTO_PASTE_UNAVAILABLE), rig.helds)
            assertFalse(rig.guard.get())
        }
    }

    @Test
    fun coldStartBindingPermittedNotRunningToLiveStillAsksWhileStuckServiceHolds() = runTest {
        // Positive control: cold-start connect window transitions to LIVE and asks cleanly.
        val coldStart = Rig().apply { autoPaste = AutoPasteAvailability.PERMITTED_NOT_RUNNING }
        val coldJob = launch { coldStart.attempt(StandardTestDispatcher(testScheduler)).run() }
        advanceTimeBy(5_000); runCurrent()
        assertEquals("not asked while still binding", 0, coldStart.requestCalls)
        coldStart.autoPaste = AutoPasteAvailability.LIVE
        advanceTimeBy(4_000); runCurrent()
        coldJob.join()
        assertEquals(1, coldStart.requestCalls)
        assertEquals(1, coldStart.launches)
        assertEquals(listOf(ReviewPromptResult.LAUNCH_CALLED), coldStart.reports)
        assertTrue(coldStart.helds.isEmpty())

        // Crashed/stuck service: user leaves early -> held as AUTO_PASTE_UNAVAILABLE.
        val stuckLeave = Rig().apply { autoPaste = AutoPasteAvailability.PERMITTED_NOT_RUNNING }
        val leaveJob = launch { stuckLeave.attempt(StandardTestDispatcher(testScheduler)).run() }
        advanceTimeBy(1_000); runCurrent()
        leaveJob.cancel()
        advanceUntilIdle()
        assertEquals(0, stuckLeave.requestCalls)
        assertTrue(stuckLeave.reserved.isEmpty() && stuckLeave.reports.isEmpty())
        assertEquals(listOf(ReviewHeldReason.AUTO_PASTE_UNAVAILABLE), stuckLeave.helds)

        // Crashed/stuck service: user stays full 2-minute wait -> held as AUTO_PASTE_UNAVAILABLE.
        val stuckTimeout = Rig().apply { autoPaste = AutoPasteAvailability.PERMITTED_NOT_RUNNING }
        stuckTimeout.attempt(StandardTestDispatcher(testScheduler)).run()
        assertEquals(0, stuckTimeout.requestCalls)
        assertTrue(stuckTimeout.reserved.isEmpty() && stuckTimeout.reports.isEmpty())
        assertEquals(listOf(ReviewHeldReason.AUTO_PASTE_UNAVAILABLE), stuckTimeout.helds)
    }

    @Test
    fun autoPasteDroppingDuringWaitRequestOrReserveNeverLaunchesPlay() = runTest {
        // Revoked mid-wait -> holds immediately without requesting Play.
        val duringWait = Rig()
        val waitJob = launch { duringWait.attempt(StandardTestDispatcher(testScheduler)).run() }
        advanceTimeBy(1_500); runCurrent()
        duringWait.autoPaste = AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY
        advanceTimeBy(2_000); runCurrent()
        waitJob.join()
        assertEquals(0, duringWait.requestCalls)
        assertTrue(duringWait.reserved.isEmpty() && duringWait.reports.isEmpty())
        assertEquals(listOf(ReviewHeldReason.AUTO_PASTE_UNAVAILABLE), duringWait.helds)

        // Drops while Play prepares -> NOT_RESUMED with zero cooldown spent and zero launches.
        for (dropped in listOf(AutoPasteAvailability.NOT_PERMITTED, AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY, AutoPasteAvailability.PERMITTED_NOT_RUNNING)) {
            val duringRequest = Rig()
            duringRequest.request = { duringRequest.autoPaste = dropped; duringRequest.flow() }
            duringRequest.attempt(StandardTestDispatcher(testScheduler)).run()
            assertEquals("$dropped: zero launches", 0, duringRequest.launches)
            assertTrue("$dropped: zero cooldown spent", duringRequest.reserved.isEmpty())
            assertEquals(listOf(ReviewPromptResult.NOT_RESUMED), duringRequest.reports)
        }

        // Drops while cooldown is written -> NOT_RESUMED with zero launches.
        val duringReserve = Rig()
        duringReserve.onReserve = { duringReserve.autoPaste = AutoPasteAvailability.NOT_PERMITTED }
        duringReserve.attempt(StandardTestDispatcher(testScheduler)).run()
        assertEquals(0, duringReserve.launches)
        assertEquals(listOf(now), duringReserve.reserved)
        assertEquals(listOf(ReviewPromptResult.NOT_RESUMED), duringReserve.reports)
    }

    @Test
    fun otherServiceAndModelQuestionKeepPrecedenceAndIneligibleRevokedVisitsSendNoHeldRow() = runTest {
        val otherService = Rig().apply {
            autoPaste = AutoPasteAvailability.NOT_PERMITTED
            blocker = ReviewHeldReason.OTHER_SERVICE
        }
        otherService.attempt(StandardTestDispatcher(testScheduler)).run()
        assertEquals(0, otherService.requestCalls)
        assertEquals(listOf(ReviewHeldReason.OTHER_SERVICE), otherService.helds)

        val modelQuestion = Rig().apply {
            autoPaste = AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY
            updatePending = true
        }
        modelQuestion.attempt(StandardTestDispatcher(testScheduler)).run()
        assertEquals(0, modelQuestion.requestCalls)
        assertEquals(listOf(ReviewHeldReason.MODEL_QUESTION), modelQuestion.helds)

        val newUser = Rig(history = rows(3, 3)).apply { autoPaste = AutoPasteAvailability.NOT_PERMITTED }
        newUser.attempt(StandardTestDispatcher(testScheduler)).run()
        assertEquals(0, newUser.requestCalls)
        assertTrue("ineligible users never send review_prompt.held", newUser.helds.isEmpty())
    }
}
