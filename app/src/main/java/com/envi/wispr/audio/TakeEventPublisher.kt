package com.envi.wispr.audio

import com.envi.wispr.debug.DebugLogger
import java.util.Queue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/** The publisher's clock, returning a primitive so reading it on the capture thread allocates nothing (#280). */
internal fun interface NanoClock {
    fun now(): Long
}

/**
 * Pushes the take's events to the one registered [ITakeListener] (#115): live, a heartbeat, the silence
 * status and the ending. Service-scoped like `WarmHoldOwner`: one publisher for the service's lifetime, one
 * worker thread, one queue.
 *
 * The heartbeat, sent from the capture loop after each positive read, allocates NOTHING (#280): it is written
 * into one preallocated slot (two fields and a three-state claim) that the worker reads, so every object and
 * binder Parcel it needs is made on the worker. Live, also published by the capture loop (on the first admitted
 * block), has two preallocated slots (#327, #343), so it never allocates either: the capture thread claims a free
 * slot, or replaces a READY one, with one compare-and-set each, and the worker claims a slot (READY to READING)
 * before it copies it, so a replace never tears. The worker reads one slot at a time, so one of the two is always
 * claimable and the capture thread never waits. A slot still READY at the next take's first live block can only
 * hold a STALE Live: one capture runs at a time, and that take's ending, queued after its Live, has not been
 * delivered either, so for the app's session owner its take is gone (a refused start publishes only an ending,
 * and every owner discards another take's events). A superseded stale Live, and its hook, are discarded by
 * contract. The silence status and the ending are published off the capture thread and go through a lock-free
 * queue (`ConcurrentLinkedQueue`), one event object and one node each. Neither path takes a lock; each ends
 * with an unpark, which is a permit write. A `oneway` binder transaction still allocates a Parcel and can
 * back-pressure its caller, so the worker makes every call, under `runCatching`: a dead or unresponsive
 * owner costs the event and nothing else, and never the capture loop.
 *
 * Order: the queued events arrive in the order their offers linearised in, which for one producer is the order
 * it offered. A retained Live is delivered before a queued event polled after it: the worker re-reads the slots
 * after each poll and delivers every waiting Live first, claimed and copied, then in the order the capture thread
 * published them (a sequence number). Earlier queued events may be overtaken by a waiting Live, and a superseded
 * Live is never delivered at all (review round 1). A heartbeat is NOT ordered against them (#280): the worker delivers a waiting
 * heartbeat, then one queued event, per pass. The owner reads a heartbeat only while recording, so one that
 * arrives before Live or after the ending changes nothing but its silence bound; the cost is that the
 * recorder's elapsed timer can skip one second at the start of a take when the worker is a second behind.
 * A heartbeat is not sent while the previous one is still waiting in the slot; the next positive read retries.
 *
 * Every event names its take, passed by the caller at each publish (never read from a shared field, which a
 * detector callback outliving its take would read as the NEXT take's): the listener slot is the binding's
 * and a new owner can register while the previous take's ending is still queued, so the owner discards
 * events that are not its take's.
 *
 * [close] is the end of delivery, decided by ONE atomic word ([lifecycle]: a closed bit and a count of
 * calls that entered and have not finished publishing or skipping): an offer, heartbeat or queued, enters
 * only by a compare-and-set that fails once the closed bit is set. Accepted heartbeats and enqueued events
 * are handled by the worker before it exits (a heartbeat whose slot claim fails is skipped, and an event with
 * no listener registered is discarded); an offer that finds the bit set is dropped by contract, never lost by
 * a race (the worker leaves only once the bit is set, no call has entered without finishing publishing or
 * skipping, the heartbeat slot is empty and the queue is empty). The worker's exit decision reads [lifecycle]
 * before the heartbeat slot and never reuses an earlier slot read: a heartbeat sets READY before it leaves the
 * lifecycle, so seeing no entered call means an entered heartbeat's READY is visible. After the service's
 * destroy nothing about any take can change, and the owner's silence bound covers a take whose ending was
 * never published.
 *
 * Every event is a limb. The take does not know this class exists.
 */
internal class TakeEventPublisher(
    private val listener: AtomicReference<ITakeListener?>,
    private val tag: String,
    /** A primitive clock: a `() -> Long` returns a boxed Long through `invoke`, on every positive read (#280 review). */
    private val nowNanos: NanoClock = NanoClock { System.nanoTime() },
    /** The event queue; a test hands in one whose enqueue it can hold, to stage close against an entered offer. */
    private val queue: Queue<Event> = ConcurrentLinkedQueue(),
    /**
     * Runs on the capture thread after `publishLive` found no free slot, before it tries a replace (#343 review round
     * 1); production passes the no-op. A test uses it to let the worker empty both slots in exactly that gap.
     */
    private val afterFreePass: () -> Unit = {},
    /**
     * Runs on the worker inside `deliverLives`, after it claims the first slot and before the second (#480);
     * production passes the no-op. A test uses it to publish new Lives in exactly that gap.
     */
    private val betweenLiveClaims: () -> Unit = {},
) {
    companion object {
        /** Heartbeats are throttled by WALL-CLOCK second: elapsed is 0 before live and would send one. */
        const val TICK_INTERVAL_NANOS = 1_000_000_000L

        /** The closed bit of [lifecycle]; see the class doc. */
        private const val CLOSED = 1L shl 62
        private const val ENTERED_MASK = CLOSED - 1

        /** The heartbeat slot's states: empty, being written by the capture thread, ready for the worker. */
        private const val TICK_IDLE = 0
        private const val TICK_WRITING = 1
        private const val TICK_READY = 2

        /** A Live slot's states (#343): the heartbeat's three, and the worker's claim while it copies. */
        private const val LIVE_IDLE = 0
        private const val LIVE_WRITING = 1
        private const val LIVE_READY = 2
        private const val LIVE_READING = 3
    }

    /**
     * One preallocated Live (#343): written by the capture thread only between a won claim and READY, read by the
     * worker only between its READING claim and IDLE. [seq] orders two waiting Lives.
     */
    private class LiveSlot {
        val state = AtomicInteger(LIVE_IDLE)
        var seq = 0L
        var takeId: String? = null
        var forced = false
        var routeKind = 0
        var routeReason = 0
        var liveAfterMs = 0L
        var onDelivered: Runnable? = null
    }

    /** What the worker copied out of a slot before releasing it; made on the worker, never the capture thread. */
    private class LiveCopy(
        val seq: Long,
        val takeId: String?,
        val forced: Boolean,
        val routeKind: Int,
        val routeReason: Int,
        val liveAfterMs: Long,
        val onDelivered: Runnable?,
    )

    internal sealed interface Event {
        val takeId: String

        data class CaptureClosed(override val takeId: String, val resourcesClosed: Boolean) : Event
        data class SilenceStatus(override val takeId: String, val status: Int) : Event
        data class Earbuds(override val takeId: String, val facts: EarbudFacts) : Event
        data class Ended(
            override val takeId: String,
            val terminalReason: Int,
            val startFailure: Int,
            val audioFilePath: String,
            val silenceStatus: Int,
            val takePeakAmplitude: Float,
            val effectiveInputDevice: String,
        ) : Event
    }

    /** The [CLOSED] bit and the entered count; see the class doc. */
    private val lifecycle = AtomicLong(0L)
    @Volatile private var lastTickNanos = Long.MIN_VALUE

    /** The waiting heartbeat: written only between a won IDLE to WRITING claim and READY, read only while READY. */
    private var tickTakeId: String? = null
    private var tickElapsedMs = 0L
    private val tickState = AtomicInteger(TICK_IDLE)

    /** The two Live slots (#343), and the capture thread's own publish counter (one producer). */
    private val liveSlots = arrayOf(LiveSlot(), LiveSlot())
    private var liveSeq = 0L

    /** The worker's own scratch list for [deliverLives]; never touched by the capture thread. */
    private val claimedLives = ArrayList<LiveCopy>(4)
    private val worker = Thread({ drain() }, "TakeEventPublisher").apply { isDaemon = true }

    /** Starts the worker; called once by the service's `onCreate`, before any event can be offered. */
    fun start() {
        runCatching { worker.start() }.onFailure { DebugLogger.warn(tag, "Take events unavailable: ${it.javaClass.simpleName}") }
    }

    /** Resets the throttle for a new take; positive reads retry until the slot is free. */
    fun resetTicks() {
        lastTickNanos = Long.MIN_VALUE
    }

    /**
     * Capture thread, after each positive read; at most one heartbeat a second, assuming one capture loop at a
     * time (overlapping callers could exceed the rate, never corrupt a heartbeat). **Nothing here allocates,
     * logs, locks, waits or calls across a process** (#280): a clock read, the lifecycle entry, one claim, three
     * field writes, one decrement and one unpark. A heartbeat is skipped while the previous one is still in the slot, and then
     * the throttle is NOT advanced, so the next positive read tries again.
     */
    fun offerTick(takeId: String, elapsedMs: Long) {
        val now = nowNanos.now()
        val last = lastTickNanos
        // The sentinel is tested by identity: `now - Long.MIN_VALUE` overflows negative and would swallow
        // the first heartbeat of every take (found by TakeEventPublisherTest).
        if (last != Long.MIN_VALUE && now - last < TICK_INTERVAL_NANOS) return
        if (!enter()) return
        try {
            if (!tickState.compareAndSet(TICK_IDLE, TICK_WRITING)) return
            tickTakeId = takeId
            tickElapsedMs = elapsedMs
            tickState.set(TICK_READY)
            lastTickNanos = now
        } finally {
            lifecycle.decrementAndGet()
            LockSupport.unpark(worker)
        }
    }

    /**
     * Capture thread, on the first admitted block (#327, #343): into a Live slot, allocating nothing, never waiting,
     * like [offerTick]. It claims a free slot first; only when both hold a waiting Live does it replace one, the
     * older first, whose Live is stale (see the class doc). The slot the worker may be READING is skipped, and the
     * other is then always claimable. [onDelivered] is a
     * prebuilt runnable the WORKER runs when it delivers this Live, whether or not a listener is registered: the
     * capture thread passes a reference and never posts it itself.
     */
    fun publishLive(takeId: String, forced: Boolean, routeKind: Int, routeReason: Int, liveAfterMs: Long, onDelivered: Runnable? = null) {
        if (!enter()) return
        try {
            for (slot in liveSlots) {
                if (slot.state.compareAndSet(LIVE_IDLE, LIVE_WRITING)) {
                    fill(slot, takeId, forced, routeKind, routeReason, liveAfterMs, onDelivered)
                    return
                }
            }
            afterFreePass()
            // Both hold a waiting Live: replace the older (the capture thread wrote every seq, so reading them is safe).
            val older = if (liveSlots[0].seq <= liveSlots[1].seq) 0 else 1
            for (k in 0..1) {
                val slot = liveSlots[(older + k) % 2]
                if (slot.state.compareAndSet(LIVE_READY, LIVE_WRITING)) {
                    fill(slot, takeId, forced, routeKind, routeReason, liveAfterMs, onDelivered)
                    return
                }
            }
            // The worker emptied both slots between the passes (review round 1): one is now free, since the worker
            // holds at most one READING and only this thread makes a slot READY.
            for (slot in liveSlots) {
                if (slot.state.compareAndSet(LIVE_IDLE, LIVE_WRITING)) {
                    fill(slot, takeId, forced, routeKind, routeReason, liveAfterMs, onDelivered)
                    return
                }
            }
        } finally {
            lifecycle.decrementAndGet()
            LockSupport.unpark(worker)
        }
    }

    fun publishCaptureClosed(takeId: String, resourcesClosed: Boolean) {
        offer(Event.CaptureClosed(takeId, resourcesClosed))
    }

    fun publishSilenceStatus(takeId: String, status: Int) {
        offer(Event.SilenceStatus(takeId, status))
    }

    /** Reports only (#656): published when first known and again before the ending; the last one stands. */
    fun publishEarbudFacts(takeId: String, facts: EarbudFacts) {
        offer(Event.Earbuds(takeId, facts))
    }

    /** The last thing the capture process does for a take. Exactly once per take is the CALLER's contract. */
    fun publishEnded(
        takeId: String,
        terminalReason: Int,
        startFailure: Int,
        audioFilePath: String?,
        silenceStatus: Int,
        takePeakAmplitude: Float,
        effectiveInputDevice: String?,
    ) {
        offer(Event.Ended(takeId, terminalReason, startFailure, audioFilePath.orEmpty(), silenceStatus, takePeakAmplitude, effectiveInputDevice.orEmpty()))
    }

    /** Ends delivery; see the class doc. Idempotent; never joined. */
    fun close() {
        val before = lifecycle.getAndUpdate { it or CLOSED }
        if (before and CLOSED != 0L) return
        LockSupport.unpark(worker)
    }

    /** A lifecycle entry, released by the caller in finally; see the class doc. */
    private fun enter(): Boolean {
        while (true) {
            val current = lifecycle.get()
            if (current and CLOSED != 0L) return false
            if (lifecycle.compareAndSet(current, current + 1)) return true
        }
    }

    private fun offer(event: Event) {
        if (!enter()) return
        try {
            queue.offer(event)
        } finally {
            lifecycle.decrementAndGet()
            // A permit, never a lock: an unpark before the worker parks makes its next park return at
            // once, so an offer racing the worker's empty check cannot be lost.
            LockSupport.unpark(worker)
        }
    }

    /**
     * Parked between events: no timer, no wake at idle (`architecture-rules.md` RULE: no-idle-cost). When it
     * leaves: see the class doc.
     */
    private fun drain() {
        while (true) {
            // One waiting heartbeat, then one queued event, per pass: neither can starve the other (#280).
            if (tickState.get() == TICK_READY) deliverTick()
            // Every waiting Live goes before any queued event polled after it (#327, #343): see the class doc's order.
            if (anyLiveReady()) deliverLives()
            val event = queue.poll()
            if (event == null) {
                // The exit decision's read order: see the class doc.
                val state = lifecycle.get()
                if (state and CLOSED != 0L && state and ENTERED_MASK == 0L && tickState.get() == TICK_IDLE &&
                    liveSlots[0].state.get() == LIVE_IDLE && liveSlots[1].state.get() == LIVE_IDLE && queue.isEmpty()
                ) {
                    return
                }
                if (tickState.get() == TICK_READY || anyLiveReady()) continue
                LockSupport.park(this)
                continue
            }
            // A Live marked ready before this event was offered is delivered first (#327).
            if (anyLiveReady()) deliverLives()
            val target = listener.get() ?: continue
            runCatching {
                when (event) {
                    is Event.CaptureClosed -> target.onCaptureClosed(event.takeId, event.resourcesClosed)
                    is Event.SilenceStatus -> target.onSilenceStatus(event.takeId, event.status)
                    is Event.Earbuds -> target.onEarbudFacts(event.takeId, event.facts.encode())
                    is Event.Ended -> target.onEnded(event.takeId, event.terminalReason, event.startFailure, event.audioFilePath, event.silenceStatus, event.takePeakAmplitude, event.effectiveInputDevice)
                }
            }.onFailure { DebugLogger.warn(tag, "Take event not delivered: ${event.javaClass.simpleName} ${it.javaClass.simpleName}") }
        }
    }

    /** Capture thread, holding the slot's WRITING claim: the fields, the next sequence, then READY. */
    private fun fill(slot: LiveSlot, takeId: String, forced: Boolean, routeKind: Int, routeReason: Int, liveAfterMs: Long, onDelivered: Runnable?) {
        liveSeq += 1
        slot.seq = liveSeq
        slot.takeId = takeId
        slot.forced = forced
        slot.routeKind = routeKind
        slot.routeReason = routeReason
        slot.liveAfterMs = liveAfterMs
        slot.onDelivered = onDelivered
        slot.state.set(LIVE_READY)
    }

    private fun anyLiveReady(): Boolean =
        liveSlots[0].state.get() == LIVE_READY || liveSlots[1].state.get() == LIVE_READY

    /**
     * The worker's side of the Live slots (#343): claim and copy each waiting slot, releasing it before the next,
     * until a pass over both claims nothing, THEN deliver the copies in the order the capture thread published them.
     * One pass is not enough (#480): the capture thread can refill the slot just released and then fill the other,
     * and a pass that claims only the second would deliver it ahead of the first. Every Live published before the
     * last empty pass is claimed, and any later one has a higher sequence. Choosing a slot before claiming it would
     * race a replace (coverage round).
     */
    private fun deliverLives() {
        while (true) {
            val before = claimedLives.size
            claimLive(liveSlots[0])?.let(claimedLives::add)
            betweenLiveClaims()
            claimLive(liveSlots[1])?.let(claimedLives::add)
            if (claimedLives.size == before) break
        }
        claimedLives.sortBy { it.seq }
        claimedLives.forEach(::deliverLive)
        claimedLives.clear()
    }

    /** READY to READING, copy, IDLE; null when the slot holds no waiting Live. */
    private fun claimLive(slot: LiveSlot): LiveCopy? {
        if (!slot.state.compareAndSet(LIVE_READY, LIVE_READING)) return null
        val copy = LiveCopy(slot.seq, slot.takeId, slot.forced, slot.routeKind, slot.routeReason, slot.liveAfterMs, slot.onDelivered)
        slot.onDelivered = null
        slot.state.set(LIVE_IDLE)
        return copy
    }

    /** One copied Live: its hook, then the one binder call. */
    private fun deliverLive(live: LiveCopy) {
        runHook(live.onDelivered)
        val target = listener.get() ?: return
        val takeId = live.takeId ?: return
        runCatching { target.onLive(takeId, live.forced, live.routeKind, live.routeReason, live.liveAfterMs) }
            .onFailure { DebugLogger.warn(tag, "Take event not delivered: Live ${it.javaClass.simpleName}") }
    }

    /** A Live's delivery hook, on the worker; a throw costs the hook and nothing else. */
    private fun runHook(hook: Runnable?) {
        if (hook == null) return
        runCatching { hook.run() }.onFailure { DebugLogger.warn(tag, "Live hook failed: ${it.javaClass.simpleName}") }
    }

    /** The worker's side of the slot: copy both fields, free the slot, then make the one binder call. */
    private fun deliverTick() {
        val takeId = tickTakeId
        val elapsedMs = tickElapsedMs
        tickState.set(TICK_IDLE)
        val target = listener.get() ?: return
        if (takeId == null) return
        runCatching { target.onTick(takeId, elapsedMs) }
            .onFailure { DebugLogger.warn(tag, "Take event not delivered: Tick ${it.javaClass.simpleName}") }
    }
}
