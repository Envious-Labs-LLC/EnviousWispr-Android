package com.envi.wispr.about

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.envi.wispr.settings.AppPreferences
import com.envi.wispr.telemetry.InstallSource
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
        val busy: Boolean = false,
        val on: Boolean = true,
        val wins: Boolean = true,
    ) {
        var historyReads = 0
        val claims = mutableListOf<Pair<Long, Boolean>>()
        val order = mutableListOf<String>()
        val check = RatingNoticeCheck(
            readPrefs = { prefs }, installSource = { source }, delivered = { historyReads++; history }, busy = { busy },
            notificationsOn = { on }, claim = { at, posting -> claims += at to posting; order += "claim"; wins },
            post = { order += "post" }, report = { order += it.wire }, clock = { now }, zone = { ZoneOffset.UTC },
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
}
