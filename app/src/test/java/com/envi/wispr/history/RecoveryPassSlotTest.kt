package com.envi.wispr.history

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Product Outcome (#612, TestScope): the recovery's pass slot empties whenever the pass's job ends or throws, including a job cancelled before it began. */
@OptIn(ExperimentalCoroutinesApi::class)
class RecoveryPassSlotTest {
    private val scope = TestScope(StandardTestDispatcher())
    private val posted = mutableListOf<() -> Unit>()
    private val slot = RecoveryPassSlot<String> { posted += it }
    private fun runPosted() { while (posted.isNotEmpty()) posted.removeAt(0)() }

    @Test
    fun aPassCancelledBeforeItBeganStillFreesTheSlot() {
        var bodyRan = false
        var finallyRan = false
        val job = slot.hold("first") {
            scope.launch { try { bodyRan = true } finally { finallyRan = true } }
        }
        assertSame("first", slot.current)

        job.cancel() // Before the dispatcher ever ran it: the body and its finally are skipped.
        scope.advanceUntilIdle()
        assertFalse(bodyRan)
        assertFalse(finallyRan)

        runPosted()
        assertNull("a later recovery may start", slot.current)
        slot.hold("second") { scope.launch { } }
        assertSame("second", slot.current)
    }

    @Test
    fun aPassHoldsTheSlotUntilItsJobEnds() {
        val release = CompletableDeferred<Unit>()
        slot.hold("pass") { scope.launch { release.await() } }
        scope.advanceUntilIdle()
        runPosted()
        assertSame("still running", "pass", slot.current)

        release.complete(Unit)
        scope.advanceUntilIdle()
        runPosted()
        assertNull(slot.current)
    }

    @Test
    fun whenAlreadyOnTheMainThreadTheSlotEmptiesAsTheCancelledJobEnds() {
        // The app empties inline when the job ends on the main thread; no second hop is needed.
        val inline = RecoveryPassSlot<String> { it() }
        inline.hold("old") { scope.launch { } }.cancel()
        scope.advanceUntilIdle() // A job cancelled before it began still ends only once its start is dispatched.
        assertNull(inline.current)
        inline.hold("new") { scope.launch { } }
        assertSame("new", inline.current)
    }

    @Test
    fun aRequestBetweenTheJobEndingAndTheQueuedEmptyingIsNotLost() {
        val old = slot.hold("old") { scope.launch { } }
        scope.advanceUntilIdle()
        assertTrue(old.isCompleted)
        assertSame("the emptying is still queued for the main thread", "old", slot.current)

        assertTrue(slot.vacant())
        slot.hold("new") { scope.launch { CompletableDeferred<Unit>().await() } }
        runPosted() // The old pass's late emptying leaves the newer pass alone.
        assertSame("new", slot.current)
        assertFalse(slot.vacant())
    }

    @Test(expected = IllegalStateException::class)
    fun aSecondPassCannotTakeAHeldSlot() {
        slot.hold("one") { scope.launch { CompletableDeferred<Unit>().await() } }
        slot.hold("two") { scope.launch { } }
    }

    @Test
    fun aLaunchThatThrowsLeavesTheSlotEmpty() {
        runCatching { slot.hold("broken") { throw IllegalStateException("scope gone") } }
        assertNull(slot.current)
    }
}
