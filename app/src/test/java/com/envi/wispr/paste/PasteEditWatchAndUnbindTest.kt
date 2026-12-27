package com.envi.wispr.paste

import com.envi.wispr.dictionary.FinishedEditCandidate
import com.envi.wispr.dictionary.ObservedInsertion
import com.envi.wispr.ui.codeOnly
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome + Concurrency + Wiring tests for PASTE-3 (`DictionaryEditWatch`) and
 * PASTE-4 (`PasteAccessibilityService.onUnbind`).
 */
class PasteEditWatchAndUnbindTest {

    // ---- PASTE-3a: SourceSlot token-owned lease, cross-instance race & waiter wakeups ----

    @Test
    fun staleReleaseFromDestroyedInstanceNeverClearsNewerActiveLease() {
        val slot = SourceSlot()
        val oldService = Any()
        val newService = Any()

        val oldLease = checkNotNull(slot.tryAcquire(oldService))
        assertTrue(slot.isBusy())
        assertTrue(slot.isHeldBy(oldService))
        assertNull(slot.tryAcquire(newService))

        // Old read finishes normally and releases its own lease.
        assertTrue(slot.release(oldLease))
        assertFalse(slot.isBusy())

        // New service acquires a fresh lease.
        val newLease = checkNotNull(slot.tryAcquire(newService))
        assertTrue(slot.isHeldBy(newService))

        // A duplicate/late release of oldLease or a legacy set(false) MUST NOT clear newLease.
        assertFalse(slot.release(oldLease))
        slot.set(false)
        assertFalse(slot.compareAndSet(true, false))
        assertTrue(slot.isBusy())
        assertTrue(slot.isHeldBy(newService))

        // Only newLease can release its own slot.
        assertTrue(slot.release(newLease))
        assertFalse(slot.isBusy())
    }

    @Test
    fun promoteLegacyUpgradesBooleanCasIntoTokenOwnedLease() {
        val slot = SourceSlot()
        val owner = Any()

        assertTrue(slot.compareAndSet(false, true))
        val lease = slot.promoteLegacy(owner)
        assertTrue(slot.isHeldBy(owner))

        // Once promoted, an unowned legacy set(false) can no longer clear it.
        slot.set(false)
        assertTrue(slot.isBusy())
        assertTrue(slot.isHeldBy(owner))

        assertTrue(slot.release(lease))
        assertFalse(slot.isBusy())
    }

    @Test
    fun waiterWakesWhenBusySlotFreesAndCancelledWaiterDoesNotFire() {
        val slot = SourceSlot()
        val serviceA = Any()
        val leaseA = checkNotNull(slot.tryAcquire(serviceA))

        val firedCount = AtomicInteger(0)
        val cancelledCount = AtomicInteger(0)
        val liveWaiter = slot.onFree { firedCount.incrementAndGet() }
        val cancelledWaiter = slot.onFree { cancelledCount.incrementAndGet() }
        cancelledWaiter.cancel()

        assertFalse(liveWaiter.isDone)
        assertTrue(cancelledWaiter.isDone)
        assertEquals(0, firedCount.get())

        assertTrue(slot.release(leaseA))
        assertEquals(1, firedCount.get())
        assertTrue(liveWaiter.isDone)
        assertEquals(0, cancelledCount.get())

        // Registering when already free fires immediately once without hanging.
        val immediateCount = AtomicInteger(0)
        val immediate = slot.onFree { immediateCount.incrementAndGet() }
        assertEquals(1, immediateCount.get())
        assertTrue(immediate.isDone)
    }

    @Test
    fun sourceSlotEnforcesSingleFlightUnderConcurrentAcquisitionAndStaleReleases() {
        val slot = SourceSlot()
        val pool = Executors.newFixedThreadPool(4)
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val completed = AtomicInteger(0)
        val start = CountDownLatch(1)
        val done = CountDownLatch(4)
        try {
            repeat(4) { workerId ->
                pool.submit {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        val owner = "service-$workerId"
                        var lastLease: SourceSlot.Lease? = null
                        repeat(150) {
                            // Deliberately hammer stale releases while others may hold the slot.
                            lastLease?.let { slot.release(it) }
                            val lease = slot.tryAcquire(owner)
                            if (lease != null) {
                                val now = inFlight.incrementAndGet()
                                maxConcurrent.accumulateAndGet(now, ::maxOf)
                                Thread.yield()
                                assertTrue(slot.isHeldBy(owner))
                                inFlight.decrementAndGet()
                                assertTrue(slot.release(lease))
                                lastLease = lease
                                completed.incrementAndGet()
                            }
                        }
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertEquals(1, maxConcurrent.get())
            assertTrue(completed.get() > 0)
            assertFalse(slot.isBusy())
        } finally {
            pool.shutdownNow()
        }
    }

    // ---- PASTE-3b: shiftPreservedFix prevents false revert on Take-2 boundary edits ----

    private fun claimedFix(dictated: String, edited: String): FinishedEditCandidate =
        checkNotNull(FinishedEditCandidate.from(ObservedInsertion(dictated, 0, dictated.length), edited))

    @Test
    fun nextTakeStrippingTrailingPeriodAndAppendingWordsPreservesConfirmedFix() {
        // Reproduces the PASTE-3 guardFix false-revert bug: "Use WisprEyes." -> "Use WisprEyes and go"
        // where scan aligns "Visprize." -> "WisprEyes and go" (3 words, passes isPossibleTerm!).
        val before = "Use WisprEyes."
        val after = "Use WisprEyes and go"
        val claimed = claimedFix("Use Visprize.", before)
        val change = checkNotNull(TextChange.fromEvent(before, after, from = 13, added = 7, removed = 1))

        val preserved = checkNotNull(shiftPreservedFix(claimed, before, change))
        assertEquals("Visprize", preserved.original)
        assertEquals("WisprEyes", preserved.replacement)
        assertEquals("WisprEyes", after.substring(preserved.start, preserved.end))
        assertEquals(4, preserved.start)
        assertEquals(13, preserved.end)

        // A subsequent Take-2 chunk still preserves the fix; a subsequent real undo reverts it.
        val after2 = "Use WisprEyes and go home"
        val chunk2 = checkNotNull(TextChange.fromEvent(after, after2, from = 20, added = 5, removed = 0))
        val preserved2 = checkNotNull(shiftPreservedFix(preserved, after, chunk2))
        assertEquals("WisprEyes", after2.substring(preserved2.start, preserved2.end))

        val undone = "Use Visprize and go home"
        val undoChange = checkNotNull(TextChange.fromEvent(after2, undone, from = 4, added = 8, removed = 9))
        assertNull(shiftPreservedFix(preserved2, after2, undoChange))
    }

    @Test
    fun casualModePendingFullStopReplacingTrailingSpacePreservesConfirmedFix() {
        val before = "I use WisprEyes "
        val after = "I use WisprEyes. See you soon"
        val claimed = claimedFix("I use Visprize ", before)
        val change = checkNotNull(TextChange.fromEvent(before, after, from = 15, added = 14, removed = 1))

        val preserved = checkNotNull(shiftPreservedFix(claimed, before, change))
        assertEquals("WisprEyes", after.substring(preserved.start, preserved.end))
        assertEquals(6, preserved.start)
        assertEquals(15, preserved.end)

        // Even compact punctuation+text replacement (".OK") preserves the fix when non-word "." separates them.
        val compactAfter = "I use WisprEyes.OK"
        val compactChange = checkNotNull(TextChange.fromEvent(before, compactAfter, from = 15, added = 3, removed = 1))
        val preservedCompact = checkNotNull(shiftPreservedFix(claimed, before, compactChange))
        assertEquals("WisprEyes", compactAfter.substring(preservedCompact.start, preservedCompact.end))
    }

    @Test
    fun nextTakePrependingTextShiftsConfirmedFixSpanAccurately() {
        val before = "WisprEyes."
        val after = "Hello. WisprEyes."
        val claimed = claimedFix("Visprize.", before)
        val change = checkNotNull(TextChange.fromEvent(before, after, from = 0, added = 7, removed = 0))

        val preserved = checkNotNull(shiftPreservedFix(claimed, before, change))
        assertEquals(7, preserved.start)
        assertEquals(16, preserved.end)
        assertEquals("WisprEyes", after.substring(preserved.start, preserved.end))
    }

    @Test
    fun wholeBufferComposeEventFromNextTakePreservesUntouchedFixAndRevertsEditedFix() {
        val before = "Use WisprEyes."
        val claimed = claimedFix("Use Visprize.", before)

        val appended = "Use WisprEyes and go"
        val wholeAppend = checkNotNull(TextChange.fromEvent(before, appended, from = 0, added = appended.length, removed = before.length))
        val preserved = checkNotNull(shiftPreservedFix(claimed, before, wholeAppend))
        assertEquals("WisprEyes", appended.substring(preserved.start, preserved.end))

        val reverted = "Use Visprize."
        val wholeRevert = checkNotNull(TextChange.fromEvent(before, reverted, from = 0, added = reverted.length, removed = before.length))
        assertNull(shiftPreservedFix(claimed, before, wholeRevert))
    }

    @Test
    fun wholeBufferRepeatedWordDeletionRevertsClaimedFixInsteadOfKeepingIt() {
        // Codex R1 P2 regression: "Use Visprize WisprEyes." -> user corrects first name to
        // "Use WisprEyes WisprEyes.", starts next dictation, then deletes the first copy in a
        // whole-buffer editor -> "Use WisprEyes.". Prefix-first diff places the deletion after
        // the claimed span, while suffix-first diff overlaps it; must fail closed (return null).
        val dictated = "Use Visprize WisprEyes."
        val before = "Use WisprEyes WisprEyes."
        val after = "Use WisprEyes."
        val claimed = claimedFix(dictated, before)
        assertEquals(4, claimed.start)
        assertEquals(13, claimed.end)

        val wholeDelete = checkNotNull(TextChange.fromEvent(before, after, from = 0, added = after.length, removed = before.length))
        assertNull(shiftPreservedFix(claimed, before, wholeDelete))

        // Control: appending Take 2 at the end of a repeated-name sentence still preserves the fix
        // because both leftmost and rightmost minimal diffs leave [4, 13) untouched at [4, 13).
        val appended = "Use WisprEyes WisprEyes and go"
        val wholeAppend = checkNotNull(TextChange.fromEvent(before, appended, from = 0, added = appended.length, removed = before.length))
        val preserved = checkNotNull(shiftPreservedFix(claimed, before, wholeAppend))
        assertEquals(4, preserved.start)
        assertEquals(13, preserved.end)
        assertEquals("WisprEyes", appended.substring(preserved.start, preserved.end))

        // Ambiguous whole-buffer duplicate insertion shifting coordinates differently between left/right diffs fails closed.
        val dupBefore = "WisprEyes WisprEyes."
        val dupClaimed = claimedFix("Visprize WisprEyes.", dupBefore)
        val dupAfter = "WisprEyes WisprEyes WisprEyes."
        val wholeDupInsert = checkNotNull(TextChange.fromEvent(dupBefore, dupAfter, from = 0, added = dupAfter.length, removed = dupBefore.length))
        assertNull(shiftPreservedFix(dupClaimed, dupBefore, wholeDupInsert))
    }

    @Test
    fun realEditsTouchingOrJoiningConfirmedFixStillRevertAfterNextTake() {
        val before = "Use WisprEyes."
        val claimed = claimedFix("Use Visprize.", before)

        // Direct undo of the fix.
        val undo = checkNotNull(TextChange.fromEvent(before, "Use Visprize.", from = 4, added = 8, removed = 9))
        assertNull(shiftPreservedFix(claimed, before, undo))

        // Letter edit inside the fix.
        val typo = checkNotNull(TextChange.fromEvent(before, "Use WisprEyez.", from = 12, added = 1, removed = 1))
        assertNull(shiftPreservedFix(claimed, before, typo))

        // Appending a word character directly onto the fix (turns "WisprEyes" into "WisprEyesX").
        val wordTouch = checkNotNull(TextChange.fromEvent(before, "Use WisprEyesX.", from = 13, added = 1, removed = 0))
        assertNull(shiftPreservedFix(claimed, before, wordTouch))

        // Deleting the space before the fix joins it with "Use" -> "UseWisprEyes.".
        val join = checkNotNull(TextChange.fromEvent(before, "UseWisprEyes.", from = 3, added = 0, removed = 1))
        assertNull(shiftPreservedFix(claimed, before, join))
    }

    // ---- PASTE-3c: Burst compaction & MAX_QUEUED_EVENTS overflow handling ----

    private fun step(
        before: String,
        after: String,
        from: Int,
        added: Int,
        removed: Int,
        className: String? = "android.widget.EditText",
        protectedEvent: Boolean = false,
    ) = CoalescedTextEvent(before, after, from, added, removed, className, protectedEvent)

    private fun recordTypingBurst(start: String, at: Int, deleteCount: Int, typeText: String): List<CoalescedTextEvent> {
        val events = mutableListOf<CoalescedTextEvent>()
        var text = start
        var cursor = at
        repeat(deleteCount) {
            val next = text.substring(0, cursor - 1) + text.substring(cursor)
            events += step(text, next, from = cursor - 1, added = 0, removed = 1)
            text = next
            cursor--
        }
        for (ch in typeText) {
            val next = text.substring(0, cursor) + ch + text.substring(cursor)
            events += step(text, next, from = cursor, added = 1, removed = 0)
            text = next
            cursor++
        }
        return events
    }

    @Test
    fun burstExceedingQueueCapacityCompactsContiguousWordAndBackspaceRunsWithExactCandidateParity() {
        val dictated = "I use Visprize daily. "
        val insertion = ObservedInsertion(dictated, 0, dictated.length)
        // Simulate a 30+ event burst (backspace "Visprize", type "WisprEyes", backspace 3, retype "yes" -> "WisprEyes")
        // against a tight maxSize=4 queue to exercise both tail and interior compaction thoroughly.
        val events = mutableListOf<CoalescedTextEvent>()
        events += recordTypingBurst(dictated, at = 14, deleteCount = 8, typeText = "WisprEyez")
        val afterTypo = events.last().rawAfter
        events += recordTypingBurst(afterTypo, at = 15, deleteCount = 1, typeText = "s")
        val afterFix = events.last().rawAfter
        // Followed by typing another sentence after a space (must NOT cross the space boundary into the fix).
        events += recordTypingBurst(afterFix, at = afterFix.length, deleteCount = 0, typeText = "and it works great")
        assertTrue(events.size > 30)

        // 1 fix + 4 words + 3 spaces = 8 distinct non-mergeable chunks from 35+ raw events.
        val queue = ArrayDeque<CoalescedTextEvent>()
        for (ev in events) {
            assertTrue(
                "Expected burst event to fit via compaction: $ev",
                enqueueWithBurstCompaction(queue, ev, maxSize = 8) { a, b ->
                    coalesceBurstSteps(a, b, delegated = false)
                },
            )
        }
        assertEquals(8, queue.size)

        // Replaying the compacted queue through trackRegion produces the exact same text and fix candidate.
        var text = dictated
        var region = DictatedRegion(0, dictated.length)
        for (ev in queue) {
            assertEquals("Compacted queue broke text continuity", text, ev.rawBefore)
            region = trackRegion(ev.rawBefore, ev.rawAfter, Triple(ev.fromIndex, ev.addedCount, ev.removedCount), region)
            text = ev.rawAfter
        }
        assertEquals(events.last().rawAfter, text)
        val fix = checkNotNull(FinishedEditCandidate.from(insertion, text, region.start, region.end))
        assertEquals("Visprize" to "WisprEyes", fix.original to fix.replacement)
    }

    @Test
    fun burstCompactionNeverCrossesWordSeparatorSoLaterWordsNeverJoinFixedTerm() {
        val dictated = "I use Visprize"
        val insertion = ObservedInsertion(dictated, 0, dictated.length)
        val events = recordTypingBurst(dictated, at = 14, deleteCount = 8, typeText = "WisprEyes and it rocks")
        val queue = ArrayDeque<CoalescedTextEvent>()
        for (ev in events) {
            assertTrue(
                enqueueWithBurstCompaction(queue, ev, maxSize = 8) { a, b ->
                    coalesceBurstSteps(a, b, delegated = false)
                },
            )
        }
        var text = dictated
        var region = DictatedRegion(0, dictated.length)
        for (ev in queue) {
            assertEquals(text, ev.rawBefore)
            region = trackRegion(ev.rawBefore, ev.rawAfter, Triple(ev.fromIndex, ev.addedCount, ev.removedCount), region)
            text = ev.rawAfter
        }
        val fix = checkNotNull(FinishedEditCandidate.from(insertion, text, region.start, region.end))
        assertEquals("Visprize" to "WisprEyes", fix.original to fix.replacement)
    }

    @Test
    fun burstCompactionRefusesProtectedEventsDelegatedEditorsClearsDifferentWidgetsAndRunawayOverflow() {
        val s1 = step("I use Visprize", "I use Vispriz", from = 13, added = 0, removed = 1)
        val s2 = step("I use Vispriz", "I use Vispri", from = 12, added = 0, removed = 1)

        // Delegated editor (Samsung Notes): never coalesces.
        assertNull(coalesceBurstSteps(s1, s2, delegated = true))

        // Protected event: never coalesces.
        assertNull(coalesceBurstSteps(s1.copy(protectedEvent = true), s2, delegated = false))
        assertNull(coalesceBurstSteps(s1, s2.copy(protectedEvent = true), delegated = false))

        // Different widget classes: never coalesces.
        assertNull(coalesceBurstSteps(s1, s2.copy(className = "android.widget.AutoCompleteTextView"), delegated = false))

        // Full clear: never coalesces across empty field.
        val clear = step("Hi", "", from = 0, added = 0, removed = 2)
        val retype = step("", "H", from = 0, added = 1, removed = 0)
        assertNull(coalesceBurstSteps(clear, retype, delegated = false))

        // Exceeding maxMergedPerSlot fails closed.
        assertNull(coalesceBurstSteps(s1.copy(mergedCount = 64), s2, delegated = false, maxMergedPerSlot = 64))

        // Non-coalesceable runaway burst fails closed once capacity is exhausted.
        val queue = ArrayDeque<CoalescedTextEvent>()
        val unmergeable1 = step("a b c", "a  b c", from = 2, added = 1, removed = 0)
        val unmergeable2 = step("a  b c", "a   b c", from = 3, added = 1, removed = 0)
        val unmergeable3 = step("a   b c", "a    b c", from = 4, added = 1, removed = 0)
        assertTrue(enqueueWithBurstCompaction(queue, unmergeable1, maxSize = 2) { a, b -> coalesceBurstSteps(a, b, false) })
        assertTrue(enqueueWithBurstCompaction(queue, unmergeable2, maxSize = 2) { a, b -> coalesceBurstSteps(a, b, false) })
        assertFalse(enqueueWithBurstCompaction(queue, unmergeable3, maxSize = 2) { a, b -> coalesceBurstSteps(a, b, false) })
    }

    // ---- Drift Guards: PASTE-3 & PASTE-4 production wiring ----

    @Test
    fun pasteAccessibilityServiceOnUnbindAbandonsRunnerAndClearsPinAfterRetractingBinding() {
        val code = codeOnly(listOf(File("src/main/java/com/envi/wispr/paste/PasteAccessibilityService.kt"))).values.single()
        val from = code.indexOf("override fun onUnbind(")
        val to = code.indexOf("\n    }\n", from)
        val unbind = code.substring(from, to)

        val steps = listOf(
            "dictionaryWatch?.cancel(",
            "if (instance === this) publishBinding(null)",
            "runner.abandon(ServiceFallbackReason.SERVICE_DESTROYED, InsertionOutcomeLine.Outcome.DESTROYED)",
            "tracker.clearPinnedTarget()",
            "markStopWasClean()",
            "bubble.onServiceUnbound()",
        )
        var cursor = -1
        for (step in steps) {
            val idx = unbind.indexOf(step, cursor + 1)
            assertTrue("Expected '$step' in order inside onUnbind:\n$unbind", idx > cursor)
            cursor = idx
        }
    }

    @Test
    fun dictionaryEditWatchWiringAppliesSourceSlotGuardFixAndBurstCompaction() {
        val watch = File("src/main/java/com/envi/wispr/paste/DictionaryEditWatch.kt").readText()
        fun body(start: String) = watch.substringAfter(start).substringBefore("\n    }\n")

        // PASTE-3a: SourceSlot replaces bare AtomicBoolean; cancel clears waiter; onSelection guards queuedEvents.
        assertTrue(watch.contains("val sourceSlot = SourceSlot()"))
        assertTrue(body("fun cancel(").contains("clearSlotWaiter()"))
        assertTrue(body("fun cancel(").contains("current.coalescedEvents.clear()"))
        assertTrue(body("fun onSelection(").contains("if (current.queuedEvents.isNotEmpty()) {"))
        assertTrue(body("private fun readSource(").contains("val lease = sourceSlot.promoteLegacy(this)"))
        assertTrue(body("fun onTextChanged(").contains("drainQueuedIfSlotFree(current)"))

        // PASTE-3b: guardFix invokes shiftPreservedFix ONLY when nextTake is true.
        val guard = body("private fun guardFix(")
        assertTrue(guard.contains("?: if (nextTake) shiftPreservedFix(claimed, before, change) else null"))

        // PASTE-3c: MAX_QUEUED_EVENTS raised to 64 and burst compaction wired before text_events_overflow.
        assertTrue(watch.contains("const val MAX_QUEUED_EVENTS = 64"))
        assertTrue(body("private fun enqueueTextEvent(").contains("enqueueWithBurstCompaction("))
        assertTrue(body("private fun enqueueTextEvent(").contains("coalesceBurstSteps("))
    }
}
