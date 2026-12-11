package com.envi.wispr.telemetry

import com.envi.wispr.paste.AccessibilityShortcut
import com.envi.wispr.paste.LastServiceStop
import com.envi.wispr.paste.PasteLifecycle
import com.envi.wispr.paste.StopMarkerState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Observability Contract (#622). These tests check the pure helpers behind the PostHog auto-paste columns: the state,
 * stop and exit-reason token mappings, the main-process pick from a supplied list, the shortcut tri-state over supplied
 * read results, and the marker-wait helpers (`awaitMarker`, `afterMarker`) bounded to two seconds. They do not check
 * what a phone reports, that `read` calls these helpers, or that the later startup jobs run.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AutoPasteLaunchFactsTest {

    private val loading = StopMarkerState.Loading
    private fun available(stop: LastServiceStop) = StopMarkerState.Available(stop)

    /**
     * The whole input space of `state`, 3 permission reads x 2 bindings x 5 markers, against a literal table (code review
     * r13: a partial table let single cells regress). This checks `state` only; that `read` builds state, binding and
     * stop from one snapshot is not tested here. REVERT: change any cell, e.g. a failed read to `off` or a granted
     * snapshot to anything but `on`.
     */
    @Test
    fun theStateTokenNeverGuesses() {
        val unavailable = StopMarkerState.Unavailable
        val never = available(LastServiceStop.NEVER)
        val clean = available(LastServiceStop.CLEAN)
        val unclean = available(LastServiceStop.UNCLEAN)
        val markers = listOf(loading, unavailable, never, clean, unclean)
        val revoked = mapOf(
            PasteLifecycle(false, loading) to "unknown", PasteLifecycle(false, unavailable) to "unknown",
            PasteLifecycle(false, never) to "off", PasteLifecycle(false, clean) to "off", PasteLifecycle(false, unclean) to "switched_off",
            PasteLifecycle(true, loading) to "unknown", PasteLifecycle(true, unavailable) to "unknown",
            PasteLifecycle(true, never) to "off", PasteLifecycle(true, clean) to "off", PasteLifecycle(true, unclean) to "off",
        )
        assertEquals(10, revoked.size)
        for (bound in listOf(false, true)) {
            for (marker in markers) {
                val snapshot = PasteLifecycle(bound, marker)
                assertNull("a permission read that threw is absent ($snapshot)", AutoPasteLaunchFacts.state(null, snapshot))
                assertEquals("granted ($snapshot)", "on", AutoPasteLaunchFacts.state(true, snapshot))
                assertEquals("revoked ($snapshot)", revoked.getValue(snapshot), AutoPasteLaunchFacts.state(false, snapshot))
            }
        }
        assertEquals(AutoPasteLaunchFacts.STATES, producedStates())
    }

    /**
     * The whole input space of `stop`, 2 bindings x 5 markers, against a literal table. Every marker value can be seen
     * while bound (connecting sets the binding before the marker is armed). REVERT: report any marker while bound, or
     * report an unread marker.
     */
    @Test
    fun theStopIsReportedOnlyWhenUnboundAndRead() {
        val expected = mapOf(
            PasteLifecycle(false, loading) to null, PasteLifecycle(false, StopMarkerState.Unavailable) to null,
            PasteLifecycle(false, available(LastServiceStop.NEVER)) to "never",
            PasteLifecycle(false, available(LastServiceStop.CLEAN)) to "clean",
            PasteLifecycle(false, available(LastServiceStop.UNCLEAN)) to "unclean",
            PasteLifecycle(true, loading) to null, PasteLifecycle(true, StopMarkerState.Unavailable) to null,
            PasteLifecycle(true, available(LastServiceStop.NEVER)) to null,
            PasteLifecycle(true, available(LastServiceStop.CLEAN)) to null,
            PasteLifecycle(true, available(LastServiceStop.UNCLEAN)) to null,
        )
        assertEquals(10, expected.size)
        for ((snapshot, stop) in expected) assertEquals("$snapshot", stop, AutoPasteLaunchFacts.stop(snapshot))
        assertEquals(AutoPasteLaunchFacts.STOPS, producedStops())
    }

    /**
     * `newestMain` returns the first exact main-process match in the supplied list (Android lists newest first; that
     * order is not checked here). REVERT: drop the process-name filter, and the helper process's record is chosen.
     */
    @Test
    fun theFirstExactMainProcessRecordInTheListIsChosen() {
        val records = listOf("com.envi.wispr:asr" to 4, "com.envi.wispr" to 10, "com.envi.wispr" to 16)
        assertEquals("com.envi.wispr" to 10, AutoPasteLaunchFacts.newestMain(records, "com.envi.wispr") { it.first })
        assertNull(AutoPasteLaunchFacts.newestMain(listOf("com.envi.wispr:polish" to 3), "com.envi.wispr") { it.first })
    }

    @Test
    fun everyPublicReasonHasItsTokenAndAnUnknownCodeIsVisible() {
        assertEquals(17, ExitReason.entries.size)
        assertEquals((0..16).toList(), ExitReason.entries.map { it.code })
        // Literal tokens in SDK code order, so a mispaired entry fails (code review r9).
        assertEquals(
            listOf(
                "unknown", "exit_self", "signaled", "low_memory", "crash", "crash_native", "anr", "initialization_failure",
                "permission_change", "excessive_resource_usage", "user_requested", "user_stopped", "dependency_died", "other",
                "freezer", "package_state_change", "package_updated",
            ),
            (0..16).map { ExitReason.token(it) },
        )
        assertEquals("other_code", ExitReason.token(17))
        assertEquals("other_code", ExitReason.token(-1))
    }

    @Test
    fun ageAndBucketTokens() {
        assertEquals(listOf("lt1", "lt1", "lt24", "lt168", "older"), listOf(0L, 3_599_999L, 3_600_000L, 86_400_000L, 604_800_000L).map { AutoPasteLaunchFacts.ageBucket(it) })
        assertEquals("the helper returns unknown for a negative age (a clock change); the event assembly is not checked here", "unknown", AutoPasteLaunchFacts.ageBucket(-1))
        assertEquals(listOf("active", "working_set", "frequent", "rare", "restricted", "other"), listOf(10, 20, 30, 40, 45, 50).map { AutoPasteLaunchFacts.bucket(it) })
    }

    /** REVERT: treat a supplied read that threw as not assigned in `assignment(reads, ours)`, and it returns `false`. */
    @Test
    fun aShortcutReadThatThrowsCannotRuleOutAssignment() {
        val ours = setOf("com.envi.wispr/.paste.PasteAccessibilityService")
        val ok = { value: String? -> Result.success(value) }
        val threw = Result.failure<String?>(SecurityException())
        assertEquals(true, AccessibilityShortcut.assignment(listOf(threw, ok("com.envi.wispr/.paste.PasteAccessibilityService"), ok(null)), ours))
        assertNull(AccessibilityShortcut.assignment(listOf(threw, ok("other/.Svc"), ok(null)), ours))
        assertEquals(false, AccessibilityShortcut.assignment(listOf(ok(null), ok("other/.Svc"), ok("")), ours))
    }

    /** REVERT: remove the bound from `awaitMarker`, and it waits on a marker that never loads. */
    @Test
    fun aStalledMarkerAddsAtMostTheBound() = runTest {
        val staged = PasteLifecycle(true, loading)
        val stalled = MutableStateFlow(staged)
        val result = AutoPasteLaunchFacts.awaitMarker(stalled, AutoPasteLaunchFacts.MARKER_WAIT_MS)
        // An independent literal (code review r2): raising the production bound fails here. Why the bound matters:
        // crash-report conversion and interrupted-take recovery run after the launch row; this test does not run them.
        assertEquals(2_000L, currentTime)
        assertEquals("the staged snapshot itself, binding kept", staged, result)

        val arriving = MutableStateFlow(PasteLifecycle(false, loading))
        val start = currentTime
        val waiting = async { AutoPasteLaunchFacts.awaitMarker(arriving, AutoPasteLaunchFacts.MARKER_WAIT_MS) }
        advanceTimeBy(500)
        val loaded = PasteLifecycle(false, available(LastServiceStop.UNCLEAN))
        arriving.value = loaded
        assertEquals(loaded, waiting.await())
        assertEquals(500L, currentTime - start)
    }

    /**
     * REVERT inside `afterMarker`: read the switch before the wait, or drop the bound, and these fail. The second case
     * is the r1 race: a re-enable during the wait must not pair the old switch with the new binding. That `read` calls
     * `afterMarker` is not tested here.
     */
    @Test
    fun theLaunchOrderingWaitsAtMostTwoSecondsThenReadsTheSwitchWithTheLatestSnapshot() = runTest {
        val stalled = MutableStateFlow(PasteLifecycle(false, loading))
        val readsAt = mutableListOf<Long>()
        val (granted, snapshot) = AutoPasteLaunchFacts.afterMarker({}, stalled) { readsAt += currentTime; false }
        assertEquals("one switch read, at the end of the wait", listOf(2_000L), readsAt)
        assertEquals(false, granted)
        assertEquals(PasteLifecycle(false, loading), snapshot)

        val toggling = MutableStateFlow(PasteLifecycle(false, loading))
        var switch = false
        val start = currentTime
        val waiting = async { AutoPasteLaunchFacts.afterMarker({}, toggling) { switch } }
        advanceTimeBy(300)
        switch = true
        toggling.value = PasteLifecycle(true, available(LastServiceStop.UNCLEAN))
        val (grantedNow, latest) = waiting.await()
        assertEquals(300L, currentTime - start)
        assertEquals("on", AutoPasteLaunchFacts.state(grantedNow, latest!!))
        assertEquals(true, latest.bound)

        // REVERT: drop load() from afterMarker, and a marker that only the supplied loader publishes waits out the
        // bound and maps to unknown. That a tile cold start relies on this load is the reason, not checked here.
        val cold = MutableStateFlow(PasteLifecycle(false, loading))
        val loadStart = currentTime
        val (coldGranted, coldSnapshot) = AutoPasteLaunchFacts.afterMarker(
            { cold.value = PasteLifecycle(false, available(LastServiceStop.UNCLEAN)) }, cold,
        ) { false }
        assertEquals("switched_off", AutoPasteLaunchFacts.state(coldGranted, coldSnapshot!!))
        assertEquals(0L, currentTime - loadStart)

        // REVERT: return the snapshot the wait produced (or any field of it) instead of reading it again after the switch.
        val moving = MutableStateFlow(PasteLifecycle(false, available(LastServiceStop.CLEAN)))
        val newer = PasteLifecycle(true, available(LastServiceStop.UNCLEAN))
        val (_, afterRead) = AutoPasteLaunchFacts.afterMarker({}, moving) { moving.value = newer; true }
        assertEquals("the whole snapshot is read after the switch", newer, afterRead)

        var readAfterFailedLoad = false
        val (afterLoadFailure, keptAfterLoad) = AutoPasteLaunchFacts.afterMarker({ error("load failed") }, stalled) {
            readAfterFailedLoad = true; true
        }
        assertEquals("a failed load still reads the switch", true, readAfterFailedLoad)
        assertEquals(true, afterLoadFailure)
        assertEquals("the snapshot survives a failed load", PasteLifecycle(false, loading), keptAfterLoad)

        val (threw, keptAfterRead) = AutoPasteLaunchFacts.afterMarker({}, stalled) { error("read failed") }
        assertNull("a failed switch read is absent", threw)
        assertEquals("the snapshot survives a failed read", PasteLifecycle(false, loading), keptAfterRead)
    }

    companion object {
        /** Every state the producer returns over the snapshot space; the schema test reuses it. */
        fun producedStates(): Set<String> {
            val markers = listOf(StopMarkerState.Loading, StopMarkerState.Unavailable) + LastServiceStop.entries.map { StopMarkerState.Available(it) }
            return listOf(true, false).flatMap { granted ->
                listOf(true, false).flatMap { bound -> markers.mapNotNull { AutoPasteLaunchFacts.state(granted, PasteLifecycle(bound, it)) } }
            }.toSet()
        }

        fun producedStops(): Set<String> =
            LastServiceStop.entries.mapNotNull { AutoPasteLaunchFacts.stop(PasteLifecycle(false, StopMarkerState.Available(it))) }.toSet()
    }
}
