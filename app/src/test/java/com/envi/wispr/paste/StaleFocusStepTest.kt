package com.envi.wispr.paste

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome by proxy (#662): when this fails, the user sees no lips bubble on a box that holds the keyboard
 * (a stale cached focus answer kept), or the bubble on a box that no longer does (stale editor A offered after focus
 * moved to editor B). It drives the bubble search's real live check, [liveFocusAnswer], over fake nodes: the JVM's
 * stub `AccessibilityService` cannot stage real `AccessibilityNodeInfo` focus, so the node calls are the seam.
 *
 * REMOVAL CONTROL (performed before commit): make [liveFocusAnswer] return `first` unconditionally and
 * [aStaleEditorThatLostFocusToAnotherIsNeverOffered] and [aStaleNonEditorAnswerIsEvictedAndTheRealBoxFound] turn red.
 */
class StaleFocusStepTest {

    /** A fake node: whether a live refresh succeeds and whether the app says it holds input focus now. */
    private data class Node(val name: String, val refreshes: Boolean = true, val focusedNow: Boolean = true, val inScope: Boolean = true)

    private val evicted = mutableListOf<String>()
    private val released = mutableListOf<String>()
    private var asks = 0

    private fun check(first: Node, second: Node?): Node? {
        val trace = StringBuilder()
        return liveFocusAnswer(
            first = first,
            refresh = { it.refreshes },
            isFocused = { it.focusedNow },
            evict = { evicted += it.name },
            askAgain = { asks++; second },
            sameScope = { it.inScope },
            release = { released += it.name },
            trace = trace,
        ).also { lastTrace = trace.toString() }
    }

    private var lastTrace = ""

    @Test
    fun theDecisionJudgesOnlyALiveAnswerThatStillHoldsFocus() {
        assertEquals(StaleFocusStep.JUDGE, staleFocusStep(refreshed = true, focusedNow = true))
        assertEquals(StaleFocusStep.EVICT_AND_ASK, staleFocusStep(refreshed = true, focusedNow = false))
        assertEquals(StaleFocusStep.EVICT_AND_ASK, staleFocusStep(refreshed = false, focusedNow = true))
        assertEquals(StaleFocusStep.EVICT_AND_ASK, staleFocusStep(refreshed = false, focusedNow = false))
    }

    @Test
    fun anAnswerThatStillHoldsFocusIsKeptWithNoEvictionOrSecondLookup() {
        val box = Node("box")
        assertEquals(box, check(box, Node("other")))
        assertTrue(evicted.isEmpty())
        assertEquals(0, asks)
        assertTrue(released.isEmpty())
        assertEquals("", lastTrace)
    }

    @Test
    fun aStaleNonEditorAnswerIsEvictedAndTheRealBoxFound() {
        val host = Node("host", focusedNow = false)
        val box = Node("box")
        assertEquals(box, check(host, box))
        assertEquals(listOf("host"), evicted)
        assertEquals(listOf("host"), released)
        assertEquals(1, asks)
        assertEquals("stale_focus recovered=yes ", lastTrace)
    }

    @Test
    fun aStaleEditorThatLostFocusToAnotherIsNeverOffered() {
        // Editor A still looks admissible in the cache; the app moved focus to editor B in the same window.
        val a = Node("A", focusedNow = false)
        val b = Node("B")
        assertEquals(b, check(a, b))
        // With no second answer available, A is declined rather than offered.
        evicted.clear(); released.clear()
        assertNull(check(a, null))
        assertEquals(listOf("A"), released)
        assertEquals("stale_focus recovered=no ", lastTrace)
    }

    @Test
    fun anAnswerThatCannotBeRefreshedIsEvictedAndAskedAgain() {
        val gone = Node("gone", refreshes = false)
        val box = Node("box")
        assertEquals(box, check(gone, box))
        assertEquals(listOf("gone"), evicted)
    }

    @Test
    fun aSecondAnswerIsCheckedLiveTooAndThereIsNoThirdLookup() {
        val first = Node("first", focusedNow = false)
        assertNull(check(first, Node("second", focusedNow = false)))
        assertNull(check(first, Node("elsewhere", inScope = false)))
        assertEquals(2, asks)
        assertEquals(listOf("first", "first"), evicted)
        assertEquals(listOf("first", "second", "first", "elsewhere"), released)
    }

    @Test
    fun onlyTheBubbleSearchRunsTheLiveCheck() {
        // DRIFT GUARD: the pin's searches keep their answer (plan §2.2); only the bubble probe opts in.
        val tracker = PasteSources.tracker
        assertEquals(1, tracker.windowed("liveCheck = true".length).count { it == "liveCheck = true" })
        val probe = PasteSources.slice(tracker, "fun fieldProbe(): FieldProbe", "private fun adoptFieldProbe(")
        assertTrue(probe.contains("liveCheck = true"))
    }
}
