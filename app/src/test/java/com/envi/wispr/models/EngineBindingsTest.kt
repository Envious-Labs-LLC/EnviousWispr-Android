package com.envi.wispr.models

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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

    @After fun tearDown() { EngineBindings.revokeAll { it.run() } }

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
}
