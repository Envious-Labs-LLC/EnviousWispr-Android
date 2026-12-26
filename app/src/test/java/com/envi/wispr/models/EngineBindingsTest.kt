package com.envi.wispr.models

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import com.envi.wispr.polish.IPolishLoadObserver
import com.envi.wispr.polish.PolishService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Product outcome (#108 review rounds 2 and 3). When this fails, a swap renames model folders while an engine service
 * that was still connecting starts and loads them, or one dead connection blocks every later model update forever.
 */
class EngineBindingsTest {
    private class FakeContext : ContextWrapper(null) {
        val bound = mutableListOf<ServiceConnection>()
        val unbound = mutableListOf<ServiceConnection>()
        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean { bound += conn; return true }
        override fun unbindService(conn: ServiceConnection) { unbound += conn }
    }

    private class Owner : ServiceConnection {
        var events = mutableListOf<String>()
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) { events += "connected" }
        override fun onServiceDisconnected(name: ComponentName?) { events += "disconnected" }
        override fun onNullBinding(name: ComponentName?) { events += "null" }
    }

    private val context = FakeContext()
    private val owner = Owner()

    init { ModelSwapGate.main.recovered() }

    @After fun tearDown() {
        EngineBindings.revokeAll { it.run() }
        EngineBindings.resetForTest()
        ModelSwapGate.main.recovered()
    }

    /** REVERT: unbind a still-connecting record at once; the swap then proceeds while the service may be created. */
    @Test fun aBindReleasedBeforeItConnectsHoldsOffTheSwapUntilItArrives() {
        assertTrue(EngineBindings.bind(context, EngineBindings.Engine.SPEECH, owner, 0))
        EngineBindings.unbind(owner)
        assertTrue("not unbound before it connects", context.unbound.isEmpty())
        assertNull("the swap waits for it", EngineBindings.revokeAll { it.run() })
        context.bound.single().onServiceConnected(null, Binder())
        assertEquals("released on arrival", context.bound, context.unbound)
        assertEquals("the owner never hears a connection it released", emptyList<String>(), owner.events)
        assertNotNull("then the swap may run", EngineBindings.revokeAll { it.run() })
    }

    /** REVERT: forward a terminal callback without forgetting the record; every later swap is deferred forever. */
    @Test fun aConnectionThatEndsBeforeConnectingNeverBlocksASwap() {
        assertTrue(EngineBindings.bind(context, EngineBindings.Engine.POLISH, owner, 0))
        context.bound.single().onNullBinding(null)
        assertEquals(listOf("null"), owner.events)
        EngineBindings.unbind(owner)
        assertNotNull(EngineBindings.revokeAll { it.run() })
    }

    /**
     * F1 (Product Outcome): when an idle `:asr` or timed-out `:polish` dies, `onServiceDisconnected` followed by the
     * owner's `unbind` must call `unbindService` immediately (cancelling Android's `BIND_AUTO_CREATE` restart) and let
     * the owner rebind cleanly on the next take.
     * REVERT: check `record.binder == null` in `unbind()`; `context.unbound` stays empty and rebind fails.
     */
    @Test fun unbindAfterDisconnectUnbindsImmediatelyAndAllowsRebind() {
        assertTrue(EngineBindings.bind(context, EngineBindings.Engine.SPEECH, owner, 0))
        val firstWrapper = context.bound.single()
        firstWrapper.onServiceConnected(null, Binder())
        firstWrapper.onServiceDisconnected(null)
        assertEquals(listOf("connected", "disconnected"), owner.events)

        EngineBindings.unbind(owner)
        assertEquals("disconnected binding is unbound immediately", context.bound, context.unbound)
        assertNotNull("swap is not blocked after unbind", EngineBindings.revokeAll { it.run() })

        assertTrue("same owner can bind again cleanly", EngineBindings.bind(context, EngineBindings.Engine.SPEECH, owner, 0))
        val secondWrapper = context.bound.last()
        secondWrapper.onServiceConnected(null, Binder())
        EngineBindings.unbind(owner)
        assertEquals(context.bound, context.unbound)
    }

    /**
     * F1 (Product Outcome): re-entrant `unbind()` inside `onServiceDisconnected` (the `SpeechModelKeepAlive.onGone()`
     * LMK path) must unbind immediately without leaving Android to restart idle `:asr`.
     * REVERT: set `record.binder = null` without explicit `DISCONNECTED` state; `unbindService` is skipped.
     */
    @Test fun reentrantUnbindInsideOnServiceDisconnectedCancelsRestart() {
        val selfUnbindingOwner = object : ServiceConnection {
            var disconnected = 0
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit
            override fun onServiceDisconnected(name: ComponentName?) {
                disconnected++
                EngineBindings.unbind(this)
            }
        }
        assertTrue(EngineBindings.bind(context, EngineBindings.Engine.SPEECH, selfUnbindingOwner, 0))
        val wrapper = context.bound.single()
        wrapper.onServiceConnected(null, Binder())
        wrapper.onServiceDisconnected(null)

        assertEquals(1, selfUnbindingOwner.disconnected)
        assertEquals("re-entrant unbind inside disconnect calls unbindService at once", context.bound, context.unbound)
        assertNotNull(EngineBindings.revokeAll { it.run() })
    }

    /**
     * F1 (Product Outcome): leaving a `DISCONNECTED` record registered and invoking `revokeAll()` directly (the
     * `ModelSwap.exclusive()` path after a `:polish` crash or timeout kill) must return non-null, invoke one platform
     * unbind, and notify `onRevoked` once instead of stalling swaps indefinitely.
     * REVERT: check `it.binder == null` in `revokeAll()`; `revokeAll()` returns `null` with 0 unbinds.
     */
    @Test fun revokeAllRevokesStillRegisteredDisconnectedBinding() {
        var revoked = 0
        assertTrue(EngineBindings.bind(context, EngineBindings.Engine.POLISH, owner, 0) { revoked++ })
        val wrapper = context.bound.single()
        wrapper.onServiceConnected(null, Binder())
        wrapper.onServiceDisconnected(null)

        val binders = EngineBindings.revokeAll { it.run() }
        assertNotNull("disconnected binding must not stall ModelSwap", binders)
        assertEquals("one platform unbind issued by revokeAll", 1, context.unbound.size)
        assertEquals(context.bound, context.unbound)
        assertEquals("owner notified once", 1, revoked)
    }

    /** Late callbacks delivered after `unbind` or `revokeAll` never reach a former owner. */
    @Test fun lateCallbacksAfterForgetAreIgnored() {
        assertTrue(EngineBindings.bind(context, EngineBindings.Engine.POLISH, owner, 0))
        val wrapper = context.bound.single()
        wrapper.onServiceConnected(null, Binder())
        EngineBindings.unbind(owner)
        val eventsBefore = owner.events.toList()

        wrapper.onServiceDisconnected(null)
        wrapper.onBindingDied(null)
        wrapper.onNullBinding(null)
        wrapper.onServiceConnected(null, Binder())
        assertEquals("former owner receives no stale callbacks", eventsBefore, owner.events)
    }

    /** A `RELEASING` bind that ends via disconnect or binding death releases silently without notifying or blocking swaps. */
    @Test fun releasingBindEndsSilentlyOnDisconnectOrBindingDeath() {
        var revoked = 0
        assertTrue(EngineBindings.bind(context, EngineBindings.Engine.POLISH, owner, 0) { revoked++ })
        EngineBindings.unbind(owner)
        EngineBindings.unbind(owner)
        assertNull("still releasing before first callback", EngineBindings.revokeAll { it.run() })

        context.bound.single().onServiceDisconnected(null)
        assertEquals("released on disconnect", context.bound, context.unbound)
        assertEquals("no callback delivered after unbind", emptyList<String>(), owner.events)
        assertEquals("no spurious onRevoked after unbind", 0, revoked)
        assertNotNull("swap unblocked after release", EngineBindings.revokeAll { it.run() })

        assertTrue(EngineBindings.bind(context, EngineBindings.Engine.SPEECH, owner, 0) { revoked++ })
        EngineBindings.unbind(owner)
        context.bound.last().onBindingDied(null)
        assertEquals("released on binding died", context.bound, context.unbound)
        assertEquals("no terminal callback delivered after unbind", emptyList<String>(), owner.events)
        assertEquals(0, revoked)
        assertNotNull(EngineBindings.revokeAll { it.run() })
    }

    private fun setupControlledHarness(
        aliveBinders: MutableSet<IBinder>,
        deathRecipients: MutableMap<IBinder, IBinder.DeathRecipient>,
        scheduledActions: MutableList<Pair<Long, Runnable>> = mutableListOf(),
        nowMs: () -> Long = { 1_000L },
        exitWaitMs: Long = EngineBindings.EXIT_WAIT_MS,
    ): java.util.concurrent.ExecutorService {
        val worker = Executors.newSingleThreadExecutor()
        EngineBindings.setHooksForTest(
            clock = nowMs,
            exitWaitMs = exitWaitMs,
            binderAlive = { it in aliveBinders },
            linkDeath = { b, r ->
                if (b in aliveBinders) {
                    deathRecipients[b] = r
                    true
                } else false
            },
            unlinkDeath = { b, _ -> deathRecipients.remove(b) },
            postToMain = { it.run() },
            scheduleHoldTimeout = { delayMs, action ->
                val pair = delayMs to action
                scheduledActions += pair
                { scheduledActions.remove(pair) }
            },
            runOffMain = { worker.execute(it) },
        )
        return worker
    }

    /** REVERT: unbind wrapper immediately even when `coldBuildStartedAtMs != null`; short takes kill cold EG-1 build. */
    @Test fun coldCacheBuildPromotesToBoundedHoldAndDetachesTakeConnection() {
        var now = 10_000L
        val alive = mutableSetOf<IBinder>()
        val deaths = mutableMapOf<IBinder, IBinder.DeathRecipient>()
        val timers = mutableListOf<Pair<Long, Runnable>>()
        val worker = setupControlledHarness(alive, deaths, timers, nowMs = { now })
        try {
            val polishBinder = Binder()
            alive += polishBinder
            assertTrue(EngineBindings.bind(context, EngineBindings.Engine.POLISH, owner, 0))
            val wrapper = context.bound.single()
            wrapper.onServiceConnected(null, polishBinder)

            EngineBindings.createColdCacheObserver(owner)!!
            assertTrue(EngineBindings.armColdCacheBuild(owner, memorySaver = false))
            now += 3_000L

            EngineBindings.unbind(owner)
            assertTrue("cold hold keeps wrapper bound across teardown", context.unbound.isEmpty())
            assertTrue(EngineBindings.hasColdHoldForTest())
            assertEquals("deadline bounded to remaining MODEL_LOAD_DEADLINE_MS", PolishService.MODEL_LOAD_DEADLINE_MS - 3_000L, timers.single().first)

            // Deadline expiry moves hold to retiring and unbinds wrapper cleanly without touching Take 1 owner.
            val eventsBefore = owner.events.toList()
            timers.single().second.run()
            assertEquals(1, context.unbound.size)
            assertFalse(EngineBindings.hasColdHoldForTest())
            assertTrue("retiring stays tracked until death/close", EngineBindings.isRetiringForTest())
            assertEquals("detached owner receives zero late events", eventsBefore, owner.events)

            alive.remove(polishBinder)
            deaths.getValue(polishBinder).binderDied()
            assertFalse(EngineBindings.isRetiringForTest())
        } finally {
            worker.shutdownNow()
        }
    }

    /** REVERT: clear `coldCacheObservers` in `finishWarm()`, or clear barrier immediately at load finish without orderly close. */
    @Test fun onColdCacheLoadFinishedRevokesHoldAndRetainsOrderlyCloseBarrier() {
        val alive = mutableSetOf<IBinder>()
        val deaths = mutableMapOf<IBinder, IBinder.DeathRecipient>()
        val worker = setupControlledHarness(alive, deaths)
        try {
            val polishBinder = Binder()
            alive += polishBinder
            assertTrue(EngineBindings.bind(context, EngineBindings.Engine.POLISH, owner, 0))
            context.bound.single().onServiceConnected(null, polishBinder)
            val observer = checkNotNull(EngineBindings.createColdCacheObserver(owner))
            assertTrue(EngineBindings.armColdCacheBuild(owner, memorySaver = true))

            EngineBindings.unbind(owner)
            assertTrue(EngineBindings.hasColdHoldForTest())

            // Cache build finishes naturally -> unbinds wrapper immediately AND starts retiring until onOrderlyRuntimeClosed!
            observer.onColdCacheLoadFinished()
            assertEquals(1, context.unbound.size)
            assertFalse(EngineBindings.hasColdHoldForTest())
            assertTrue(EngineBindings.isRetiringForTest())

            // A speech take arriving right after finishWarm() while activeRuntime?.close() runs MUST wait for close!
            val speechOwner = Owner()
            var deferredBoundCount = 0
            val disp = EngineBindings.bindForResult(
                context, EngineBindings.Engine.SPEECH, speechOwner, 0,
                revokeColdPolishHold = true,
                onDeferredBound = { deferredBoundCount++ },
            )
            assertEquals(EngineBindings.BindDisposition.DEFERRED, disp)
            assertEquals("speech bind waits for orderly close", 1, context.bound.size)

            observer.onOrderlyRuntimeClosed()
            assertFalse(EngineBindings.isRetiringForTest())
            assertEquals("speech bind runs only after onOrderlyRuntimeClosed", 2, context.bound.size)
            assertEquals(1, deferredBoundCount)
        } finally {
            worker.shutdownNow()
        }
    }

    /** REVERT: omit retiring tracking in `forget()` when last tracked `POLISH` unbinds post-`finishWarm`. */
    @Test fun unbindAfterFinishWarmEntersRetiringUntilOrderlyClose() {
        val alive = mutableSetOf<IBinder>()
        val deaths = mutableMapOf<IBinder, IBinder.DeathRecipient>()
        val worker = setupControlledHarness(alive, deaths)
        try {
            val polishBinder = Binder()
            alive += polishBinder
            assertTrue(EngineBindings.bind(context, EngineBindings.Engine.POLISH, owner, 0))
            context.bound.single().onServiceConnected(null, polishBinder)
            val observer = checkNotNull(EngineBindings.createColdCacheObserver(owner))
            assertTrue(EngineBindings.armColdCacheBuild(owner, memorySaver = true))

            // Load finishes BEFORE Take 1 unbinds.
            observer.onColdCacheLoadFinished()
            EngineBindings.unbind(owner)
            assertFalse(EngineBindings.hasColdHoldForTest())
            assertEquals("unbound immediately", 1, context.unbound.size)
            assertTrue("post-finishWarm unbind still tracks orderly close", EngineBindings.isRetiringForTest())

            observer.onOrderlyRuntimeClosed()
            assertFalse(EngineBindings.isRetiringForTest())
        } finally {
            worker.shutdownNow()
        }
    }

    /** REVERT: drop `retiring` during `revokeAll()`, leaving swaps that time out with unconfirmed `:polish` unguarded. */
    @Test fun trimMemoryAndRevokeAllReleaseHoldAndKeepRetiringOnSwapTimeout() {
        val alive = mutableSetOf<IBinder>()
        val deaths = mutableMapOf<IBinder, IBinder.DeathRecipient>()
        val worker = setupControlledHarness(alive, deaths)
        try {
            val binder1 = Binder()
            alive += binder1
            assertTrue(EngineBindings.bind(context, EngineBindings.Engine.POLISH, owner, 0))
            context.bound.single().onServiceConnected(null, binder1)
            EngineBindings.armColdCacheBuild(owner, memorySaver = false)
            EngineBindings.unbind(owner)
            assertTrue(EngineBindings.hasColdHoldForTest())

            EngineBindings.revokeColdCacheHold("trim-memory")
            assertEquals(1, context.unbound.size)
            assertFalse(EngineBindings.hasColdHoldForTest())
            assertTrue(EngineBindings.isRetiringForTest())
            deaths.getValue(binder1).binderDied()
            assertFalse(EngineBindings.isRetiringForTest())

            val binder2 = Binder()
            alive += binder2
            val owner2 = Owner()
            assertTrue(EngineBindings.bind(context, EngineBindings.Engine.POLISH, owner2, 0))
            context.bound.last().onServiceConnected(null, binder2)
            EngineBindings.armColdCacheBuild(owner2, memorySaver = true)
            EngineBindings.unbind(owner2)
            assertTrue(EngineBindings.hasColdHoldForTest())

            val swapBinders = EngineBindings.revokeAll { it.run() }
            assertNotNull(swapBinders)
            assertTrue("swap receives retiring polish binder", binder2 in swapBinders!!)
            assertFalse(EngineBindings.hasColdHoldForTest())
            assertTrue("retiring remains active even before death / after swap timeout", EngineBindings.isRetiringForTest())

            alive.remove(binder2)
            deaths.getValue(binder2).binderDied()
            assertFalse(EngineBindings.isRetiringForTest())
        } finally {
            worker.shutdownNow()
        }
    }

    /** REVERT: arm cold hold on `EngineWarmUp` or cleared steady-state builds. */
    @Test fun steadyStateAndUnarmedBindsUnbindImmediately() {
        val alive = mutableSetOf<IBinder>()
        val deaths = mutableMapOf<IBinder, IBinder.DeathRecipient>()
        val worker = setupControlledHarness(alive, deaths)
        try {
            // Case 1: unarmed (EngineWarmUp.stop(), ProcessingCheckClient).
            val warmUpBinder = Binder()
            alive += warmUpBinder
            assertTrue(EngineBindings.bind(context, EngineBindings.Engine.POLISH, owner, 0))
            context.bound.single().onServiceConnected(null, warmUpBinder)
            EngineBindings.unbind(owner)
            assertEquals(1, context.unbound.size)
            assertFalse(EngineBindings.hasColdHoldForTest())
            assertFalse(EngineBindings.isRetiringForTest())

            // Case 2: cleared after warmUpAndObserveColdCache returned false (cacheBuilt == true).
            val builtBinder = Binder()
            alive += builtBinder
            val steadyOwner = Owner()
            assertTrue(EngineBindings.bind(context, EngineBindings.Engine.POLISH, steadyOwner, 0))
            context.bound.last().onServiceConnected(null, builtBinder)
            EngineBindings.createColdCacheObserver(steadyOwner)
            EngineBindings.armColdCacheBuild(steadyOwner, memorySaver = true)
            EngineBindings.clearColdCacheBuild(steadyOwner)
            EngineBindings.unbind(steadyOwner)
            assertEquals(2, context.unbound.size)
            assertFalse(EngineBindings.hasColdHoldForTest())
            assertFalse(EngineBindings.isRetiringForTest())
        } finally {
            worker.shutdownNow()
        }
    }

    /** REVERT: open `:asr` on `EXIT_WAIT_MS` timeout or bypass `retiring` in `RecoverySpeechClient` shared admission. */
    @Test fun failClosedRetirementTimeoutFailsRecoveryWithoutBindingSpeechAndKeepsRetiring() {
        val alive = mutableSetOf<IBinder>()
        val deaths = mutableMapOf<IBinder, IBinder.DeathRecipient>()
        val worker = setupControlledHarness(alive, deaths, exitWaitMs = 30L)
        try {
            val polishBinder = Binder()
            alive += polishBinder
            assertTrue(EngineBindings.bind(context, EngineBindings.Engine.POLISH, owner, 0))
            context.bound.single().onServiceConnected(null, polishBinder)
            EngineBindings.armColdCacheBuild(owner, memorySaver = true)
            EngineBindings.unbind(owner)
            assertTrue(EngineBindings.hasColdHoldForTest())

            val revoked = CountDownLatch(1)
            val recoveryOwner = Owner()
            val bound = EngineBindings.bind(context, EngineBindings.Engine.SPEECH, recoveryOwner, 0) {
                revoked.countDown()
            }
            assertTrue("shared admission returns true while queued on retiring", bound)
            assertEquals("no speech bindService call while polish unconfirmed", 1, context.bound.size)
            assertTrue("expiry fires onRevoked without opening ASR", revoked.await(5, TimeUnit.SECONDS))
            assertEquals("timed-out speech request NEVER called bindService", 1, context.bound.size)
            assertTrue("retiring remains active after timeout until death/close", EngineBindings.isRetiringForTest())

            // Later confirmed death finally clears retiring and admits the next speech request.
            alive.remove(polishBinder)
            deaths.getValue(polishBinder).binderDied()
            assertFalse(EngineBindings.isRetiringForTest())

            val nextSpeech = Owner()
            assertEquals(
                EngineBindings.BindDisposition.BOUND_IMMEDIATE,
                EngineBindings.bindForResult(context, EngineBindings.Engine.SPEECH, nextSpeech, 0),
            )
            assertEquals(2, context.bound.size)
        } finally {
            worker.shutdownNow()
        }
    }

    /** REVERT: keep `coldHold` intact on `memorySaver == false` vs revoking, OR bind cancelled deferred records on open. */
    @Test fun cancellingDeferredBindsNeverCallsBindServiceWhileNonMemorySaverKeepsHold() {
        val alive = mutableSetOf<IBinder>()
        val deaths = mutableMapOf<IBinder, IBinder.DeathRecipient>()
        val worker = setupControlledHarness(alive, deaths)
        try {
            // Non-Memory-Saver speech take preserves coldHold.
            val b1 = Binder()
            alive += b1
            assertTrue(EngineBindings.bind(context, EngineBindings.Engine.POLISH, owner, 0))
            context.bound.single().onServiceConnected(null, b1)
            EngineBindings.armColdCacheBuild(owner, memorySaver = false)
            EngineBindings.unbind(owner)
            val sharedSpeech = Owner()
            assertEquals(
                EngineBindings.BindDisposition.BOUND_IMMEDIATE,
                EngineBindings.bindForResult(context, EngineBindings.Engine.SPEECH, sharedSpeech, 0, revokeColdPolishHold = false),
            )
            assertTrue("12GB non-Memory-Saver speech keeps cold EG-1 build alive", EngineBindings.hasColdHoldForTest())
            EngineBindings.unbind(sharedSpeech)

            // Revoke hold into retiring, queue SPEECH+POLISH, cancel both, then confirm death -> zero bindService!
            EngineBindings.revokeColdCacheHold("test")
            assertTrue(EngineBindings.isRetiringForTest())
            val s2 = Owner()
            val p2 = Owner()
            var boundCount = 0
            assertEquals(EngineBindings.BindDisposition.DEFERRED, EngineBindings.bindForResult(context, EngineBindings.Engine.SPEECH, s2, 0, onDeferredBound = { boundCount++ }))
            assertEquals(EngineBindings.BindDisposition.DEFERRED, EngineBindings.bindForResult(context, EngineBindings.Engine.POLISH, p2, 0, onDeferredBound = { boundCount++ }))
            val bindsBeforeCancel = context.bound.size

            EngineBindings.unbind(s2)
            EngineBindings.unbind(p2)
            alive.remove(b1)
            deaths.getValue(b1).binderDied()

            assertFalse(EngineBindings.isRetiringForTest())
            assertEquals("cancelled deferred connections never call bindService", bindsBeforeCancel, context.bound.size)
            assertEquals(0, boundCount)
        } finally {
            worker.shutdownNow()
        }
    }

    /** REVERT: keep `deferred = true` after `drainPending()` submits `bindService()`; cancelling before connect leaks services and unblocks swaps. */
    @Test fun cancellingDeferredTakeAfterDrainSubmitStillTracksConnectingAndUnbindsOnArrival() {
        val alive = mutableSetOf<IBinder>()
        val deaths = mutableMapOf<IBinder, IBinder.DeathRecipient>()
        val worker = setupControlledHarness(alive, deaths)
        try {
            val b1 = Binder()
            alive += b1
            assertTrue(EngineBindings.bind(context, EngineBindings.Engine.POLISH, owner, 0))
            context.bound.single().onServiceConnected(null, b1)
            EngineBindings.armColdCacheBuild(owner, memorySaver = true)
            EngineBindings.unbind(owner)

            val s2 = Owner()
            val p2 = Owner()
            assertEquals(EngineBindings.BindDisposition.DEFERRED, EngineBindings.bindForResult(context, EngineBindings.Engine.SPEECH, s2, 0, revokeColdPolishHold = true))
            assertEquals(EngineBindings.BindDisposition.DEFERRED, EngineBindings.bindForResult(context, EngineBindings.Engine.POLISH, p2, 0))
            assertEquals(1, context.bound.size)

            // Barrier opens -> drainPending() transitions QUEUED -> CONNECTING and calls bindService() BEFORE callbacks arrive.
            alive.remove(b1)
            deaths.getValue(b1).binderDied()
            assertEquals("both deferred engines submitted to Android", 3, context.bound.size)

            // Cancel Take 2 before onServiceConnected arrives: swap MUST stay blocked and wrappers MUST unbind on arrival!
            EngineBindings.unbind(s2)
            EngineBindings.unbind(p2)
            assertEquals("must not unbind before first callback", 1, context.unbound.size)
            assertNull("swap blocked while post-drain CONNECTING/RELEASING binds await first callback", EngineBindings.revokeAll { it.run() })

            context.bound[1].onServiceConnected(null, Binder())
            context.bound[2].onServiceConnected(null, Binder())
            assertEquals("released both wrappers on arrival", 3, context.unbound.size)
            assertEquals(emptyList<String>(), s2.events)
            assertEquals(emptyList<String>(), p2.events)
            assertNotNull("swap unblocked once callbacks arrived", EngineBindings.revokeAll { it.run() })
        } finally {
            worker.shutdownNow()
        }
    }

    /** REVERT: call `held.remove(connection, record)` before checking `remainingMs > 0L`; expired teardown drops record without `unbindService`. */
    @Test fun unbindingAfterHoldDeadlineExpiredStillCallsUnbindService() {
        val alive = mutableSetOf<IBinder>()
        val deaths = mutableMapOf<IBinder, IBinder.DeathRecipient>()
        var now = 1_000L
        val worker = setupControlledHarness(alive, deaths, nowMs = { now })
        try {
            val polishBinder = Binder()
            alive += polishBinder
            assertTrue(EngineBindings.bind(context, EngineBindings.Engine.POLISH, owner, 0))
            context.bound.single().onServiceConnected(null, polishBinder)
            assertTrue(EngineBindings.armColdCacheBuild(owner, memorySaver = false))

            // Advance clock past MODEL_LOAD_DEADLINE_MS before Take 1 unbinds.
            now = 1_000L + PolishService.MODEL_LOAD_DEADLINE_MS
            EngineBindings.unbind(owner)

            assertFalse("expired deadline must not arm coldHold", EngineBindings.hasColdHoldForTest())
            assertTrue("expired tracked POLISH unbind transitions cleanly into retiring", EngineBindings.isRetiringForTest())
            assertEquals("unbindService must be called on expired teardown", 1, context.unbound.size)
            alive.remove(polishBinder)
            deaths.getValue(polishBinder).binderDied()
        } finally {
            worker.shutdownNow()
        }
    }
}
