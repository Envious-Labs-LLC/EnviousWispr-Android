package com.envi.wispr.about

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.envi.wispr.insertion.InsertionResults
import com.envi.wispr.paste.AutoPasteAvailability
import com.envi.wispr.settings.AppPreferences
import com.envi.wispr.telemetry.InstallSource
import com.envi.wispr.ui.TerminalResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit

/** #671: who gets the one rating notification, when it waits, and that it can never be taken twice. */
class RatingNoticeTest {
    @get:Rule val folder = TemporaryFolder()
    private val day = TimeUnit.DAYS.toMillis(1)
    private val now = 1_800_000_000_000L
    private val ready = ReviewPromptPrefs(onboardingComplete = true, lastAskedMs = null)

    private fun rows(count: Int, days: Int): List<Long> = List(count) { i -> now - 3_600_000L - (i % days) * day }

    private inner class Rig(
        val prefs: ReviewPromptPrefs? = ready,
        val source: InstallSource = InstallSource.PLAY,
        val history: List<Long> = rows(20, 5),
        var autoPaste: AutoPasteAvailability = AutoPasteAvailability.LIVE,
        var ledgerHold: ReviewHeldReason? = null,
        var busy: Boolean = false,
        val on: Boolean = true,
        val wins: Boolean = true,
        var onDelivered: () -> Unit = {},
        var onClaim: suspend () -> Unit = {},
    ) {
        var historyReads = 0
        val claims = mutableListOf<Pair<Long, Boolean>>()
        val order = mutableListOf<String>()
        val check = RatingNoticeCheck(
            readPrefs = { prefs },
            installSource = { source },
            delivered = { historyReads++; onDelivered(); history },
            autoPaste = { autoPaste },
            ledgerHold = { ledgerHold },
            busy = { busy },
            notificationsOn = { on },
            claim = { at, posting -> claims += at to posting; order += "claim"; onClaim(); wins },
            post = { order += "post" },
            report = { order += it.wire },
            clock = { now },
            zone = { ZoneOffset.UTC },
        )
    }

    @Test
    fun onlyARegularPlayUserNeverAskedIsDue() = runBlocking {
        assertTrue(Rig().check.due())
        assertFalse("19 dictations", Rig(history = rows(19, 5)).check.due())
        assertFalse("4 days", Rig(history = rows(40, 4)).check.due())
        assertFalse("setup unfinished", Rig(prefs = ready.copy(onboardingComplete = false)).check.due())
        assertFalse("storage unreadable", Rig(prefs = null).check.due())
        for (source in InstallSource.entries - InstallSource.PLAY) assertFalse(source.name, Rig(source = source).check.due())
        assertTrue("the cooldown is over", Rig(prefs = ready.copy(lastAskedMs = now - ReviewPolicy.COOLDOWN_MS)).check.due())
        for (settled in listOf(ready.copy(noticeUsed = true), ready.copy(lastAskedMs = now - day))) {
            val rig = Rig(prefs = settled)
            assertFalse(rig.check.due())
            assertEquals("someone already asked costs no History read", 0, rig.historyReads)
        }
    }

    @Test
    fun itIsClaimedThenPostedThenReported() = runBlocking {
        val rig = Rig()
        assertFalse(rig.check.run())
        assertEquals(listOf("claim", "post", "posted"), rig.order)
        assertEquals(listOf(now to true), rig.claims)
    }

    @Test
    fun aBusyUserIsLeftAloneAndTriedAgainLater() = runBlocking {
        val rig = Rig(busy = true)
        assertTrue(rig.check.run())
        assertTrue(rig.order.isEmpty())
        assertFalse("no longer due: never retried", Rig(busy = true, history = emptyList()).check.run())
    }

    @Test
    fun notificationsOffUsesTheNoticeUpWithoutTheCooldown() = runBlocking {
        val rig = Rig(on = false)
        assertFalse(rig.check.run())
        assertEquals(listOf("claim", "notifications_off"), rig.order)
        assertEquals(listOf(now to false), rig.claims)
    }

    @Test
    fun aLostClaimPostsAndReportsNothing() = runBlocking {
        val rig = Rig(wins = false)
        assertFalse(rig.check.run())
        assertEquals(listOf("claim"), rig.order)
    }

    /** The real preferences over a real DataStore file. */
    private fun <T> withPreferences(body: suspend (AppPreferences) -> T): T = runBlocking {
        val job = Job()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) { File(folder.newFolder(), "s.preferences_pb") }
        try {
            body(AppPreferences(store))
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun manyClaimsAtOnceHaveExactlyOneWinner() = withPreferences { prefs ->
        val wins = List(32) { i -> CoroutineScope(Dispatchers.IO).async { prefs.claimRatingNotice(now + i, posting = true) } }.awaitAll()
        assertEquals(1, wins.count { it })
        val stored = prefs.readReviewPromptPrefs()!!
        assertTrue(stored.noticeUsed)
        assertEquals("the shared cooldown runs from the winner", now + wins.indexOf(true), stored.lastAskedMs)
    }

    @Test
    fun aClaimIsRefusedDuringTheCooldownAndLeavesTheNoticeUnused() = withPreferences { prefs ->
        prefs.setReviewPromptLastAskedMs(now - day)
        assertFalse(prefs.claimRatingNotice(now, posting = true))
        assertFalse(prefs.readReviewPromptPrefs()!!.noticeUsed)
    }

    @Test
    fun aClaimWithNotificationsOffLeavesTheCardFreeToAsk() = withPreferences { prefs ->
        assertTrue(prefs.claimRatingNotice(now, posting = false))
        assertEquals(null, prefs.readReviewPromptPrefs()!!.lastAskedMs)
        assertFalse("never again", prefs.claimRatingNotice(now, posting = true))
    }

    @Test
    fun revokedAutoPasteBlocksSchedulingAndRunningWithoutReadingHistoryOrClaiming() = runBlocking {
        for (revoked in listOf(AutoPasteAvailability.NOT_PERMITTED, AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY)) {
            val rig = Rig(autoPaste = revoked)
            assertFalse("$revoked: not due", rig.check.due())
            assertFalse("$revoked: run finishes without retrying", rig.check.run())
            assertEquals("$revoked: zero History reads", 0, rig.historyReads)
            assertTrue("$revoked: zero claims, posts, or reports", rig.claims.isEmpty() && rig.order.isEmpty())
        }
    }

    @Test
    fun permittedNotRunningBlocksSchedulingAndRetriesOnlyWhenEligible() = runBlocking {
        val eligible = Rig(autoPaste = AutoPasteAvailability.PERMITTED_NOT_RUNNING)
        assertFalse("do not schedule while unbound", eligible.check.due())
        assertEquals(0, eligible.historyReads)
        assertTrue("retry when eligible and still connecting", eligible.check.run())
        assertTrue("zero claims or posts while retrying", eligible.claims.isEmpty() && eligible.order.isEmpty())

        val ineligible = Rig(autoPaste = AutoPasteAvailability.PERMITTED_NOT_RUNNING, history = emptyList())
        assertFalse("never retry an ineligible user", ineligible.check.run())
        assertTrue(ineligible.claims.isEmpty() && ineligible.order.isEmpty())

        val alreadyUsed = Rig(autoPaste = AutoPasteAvailability.PERMITTED_NOT_RUNNING, prefs = ready.copy(noticeUsed = true))
        assertFalse("never retry once already used", alreadyUsed.check.run())
        assertEquals(0, alreadyUsed.historyReads)
    }

    @Test
    fun runLedgerFailedTakeBlocksAndBusyDefersUntilDeliveryLands() = runBlocking {
        var elapsed = 1_000_000L
        val ledger = ReviewRunLedger { elapsed }
        ledger.ended("failed-take", TerminalResult.FAILED)

        val afterFailure = Rig()
        val failedCheck = RatingNoticeCheck(
            readPrefs = { ready }, installSource = { InstallSource.PLAY }, delivered = { afterFailure.historyReads++; afterFailure.history },
            autoPaste = { AutoPasteAvailability.LIVE }, ledgerHold = { ledger.hold }, busy = { false }, notificationsOn = { true },
            claim = { at, posting -> afterFailure.claims += at to posting; afterFailure.order += "claim"; true },
            post = { afterFailure.order += "post" }, report = { afterFailure.order += it.wire }, clock = { now }, zone = { ZoneOffset.UTC },
        )
        assertFalse("failed take blocks scheduling", failedCheck.due())
        assertFalse("failed take blocks running without retrying", failedCheck.run())
        assertEquals(0, afterFailure.historyReads)
        assertTrue(afterFailure.claims.isEmpty() && afterFailure.order.isEmpty())

        // After 24 h, a completed take still awaiting delivery defers until delivery lands cleanly.
        elapsed += ReviewRunLedger.HOLD_MS
        ledger.ended("in-flight", TerminalResult.COMPLETED)
        assertTrue("transient in-flight delivery still allows scheduling", failedCheck.due())
        assertTrue("in-flight delivery defers run for retry", failedCheck.run())
        assertTrue(afterFailure.claims.isEmpty() && afterFailure.order.isEmpty())

        ledger.delivered("in-flight", InsertionResults.COMMITTED)
        assertFalse("clean ledger and live auto-paste posts once", failedCheck.run())
        assertEquals(listOf("claim", "post", "posted"), afterFailure.order)
    }

    @Test
    fun aBlockerArrivingDuringHistoryReadPreventsClaimAndPost() = runBlocking {
        val revokedMidRead = Rig()
        revokedMidRead.onDelivered = { revokedMidRead.autoPaste = AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY }
        assertFalse(revokedMidRead.check.run())
        assertTrue(revokedMidRead.claims.isEmpty() && revokedMidRead.order.isEmpty())

        val failedMidRead = Rig()
        failedMidRead.onDelivered = { failedMidRead.ledgerHold = ReviewHeldReason.FAILED_TAKE }
        assertFalse(failedMidRead.check.run())
        assertTrue(failedMidRead.claims.isEmpty() && failedMidRead.order.isEmpty())

        val unboundMidRead = Rig()
        unboundMidRead.onDelivered = { unboundMidRead.autoPaste = AutoPasteAvailability.PERMITTED_NOT_RUNNING }
        assertTrue("defer when service unbinds mid-read", unboundMidRead.check.run())
        assertTrue(unboundMidRead.claims.isEmpty() && unboundMidRead.order.isEmpty())
    }

    @Test
    fun aBlockerArrivingWhileClaimSuspendsSuppressesPostAndPostedReportWithoutRetry() = runBlocking {
        val mutations: List<Pair<String, (Rig) -> Unit>> = listOf(
            "NOT_PERMITTED" to { it.autoPaste = AutoPasteAvailability.NOT_PERMITTED },
            "SWITCHED_OFF_UNEXPECTEDLY" to { it.autoPaste = AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY },
            "PERMITTED_NOT_RUNNING" to { it.autoPaste = AutoPasteAvailability.PERMITTED_NOT_RUNNING },
            "FAILED_TAKE" to { it.ledgerHold = ReviewHeldReason.FAILED_TAKE },
            "BUSY" to { it.busy = true },
        )
        for ((label, mutate) in mutations) {
            val claimStarted = CompletableDeferred<Unit>()
            val releaseClaim = CompletableDeferred<Unit>()
            val rig = Rig(
                onClaim = {
                    claimStarted.complete(Unit)
                    releaseClaim.await()
                },
            )
            val result = async { rig.check.run() }
            claimStarted.await()
            mutate(rig)
            releaseClaim.complete(Unit)

            assertFalse("$label: never retries once claimed", result.await())
            assertEquals("$label: claim ran once", listOf(now to true), rig.claims)
            assertEquals("$label: suppressed post and posted telemetry", listOf("claim"), rig.order)
        }
    }
}
