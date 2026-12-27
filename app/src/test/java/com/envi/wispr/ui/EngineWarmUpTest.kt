package com.envi.wispr.ui

import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import com.envi.wispr.models.EngineBindings
import com.envi.wispr.models.ModelSwapGate
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Product Outcome (F1 / setup warm-up): when this fails, a terminal binding failure on one engine during onboarding
 * leaves that engine permanently unbound on the next `start()` while the other stays bound, or a disconnected engine
 * blocks re-binding after `stop()`.
 */
class EngineWarmUpTest {
    private class FakeContext : ContextWrapper(null) {
        val bound = mutableListOf<ServiceConnection>()
        val unbound = mutableListOf<ServiceConnection>()

        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            bound += conn
            return true
        }

        override fun unbindService(conn: ServiceConnection) {
            unbound += conn
        }
    }

    private val context = FakeContext()
    private val scopeJob = SupervisorJob()
    private val unexpectedScopeErrors = CopyOnWriteArrayList<Throwable>()
    private val scope = CoroutineScope(
        scopeJob + Dispatchers.Unconfined + CoroutineExceptionHandler { _, error ->
            // EngineWarmUp.polish starts a best-effort IO policy lookup on onServiceConnected;
            // FakeContext wraps null, so isolate only that expected stub NPE instead of leaking
            // it to kotlinx.coroutines.test's global uncaught-exception handler.
            val isExpectedStubNpe = error is NullPointerException &&
                error.stackTrace.any { it.className == "com.envi.wispr.providers.ProviderConfigurationRepository" }
            if (!isExpectedStubNpe) {
                unexpectedScopeErrors += error
            }
        },
    )

    init {
        ModelSwapGate.main.recovered()
    }

    @After fun tearDown() {
        // Connect any remaining pending bindings so revokeAll cleanly empties EngineBindings between tests.
        context.bound.forEach { wrapper ->
            if (wrapper !in context.unbound) wrapper.onServiceConnected(null, Binder())
        }
        EngineBindings.revokeAll { it.run() }
        runBlocking { withTimeout(10_000) { scopeJob.cancelAndJoin() } }
        assertTrue(
            "unexpected async exceptions in EngineWarmUp test scope: $unexpectedScopeErrors",
            unexpectedScopeErrors.isEmpty(),
        )
    }

    /** REVERT: keep `if (speechBound || polishBound) return` in `start()`; speech is never rebound while polish is bound. */
    @Test fun singleEngineBindingDiedRebindsOnlyTheMissingEngineOnNextStart() {
        val warmUp = EngineWarmUp(context, scope)
        warmUp.start()
        assertEquals("start binds both speech and polish", 2, context.bound.size)
        val speech1 = context.bound[0]
        val polish1 = context.bound[1]

        // Idempotent when both are bound.
        warmUp.start()
        assertEquals(2, context.bound.size)

        // Speech dies terminally while polish stays bound: next start() binds ONLY speech.
        speech1.onBindingDied(null)
        assertEquals(listOf(speech1), context.unbound)
        warmUp.start()
        assertEquals("only the missing speech engine is rebound", 3, context.bound.size)
        val speech2 = context.bound[2]

        // Polish dies via onNullBinding while speech stays bound: next start() binds ONLY polish.
        polish1.onNullBinding(null)
        assertEquals(listOf(speech1, polish1), context.unbound)
        warmUp.start()
        assertEquals("only the missing polish engine is rebound", 4, context.bound.size)
        val polish2 = context.bound[3]

        // Connect both rebound engines and stop() -> both live replacements unbind cleanly.
        speech2.onServiceConnected(null, Binder())
        polish2.onServiceConnected(null, Binder())
        warmUp.stop()
        assertEquals(listOf(speech1, polish1, speech2, polish2), context.unbound)
    }

    /** REVERT: clear binding flags on non-terminal disconnect or keep `DISCONNECTED` stuck in `EngineBindings`. */
    @Test fun nonTerminalDisconnectKeepsReconnectUntilStopThenRebindsCleanly() {
        val warmUp = EngineWarmUp(context, scope)
        warmUp.start()
        assertEquals(2, context.bound.size)
        val speech1 = context.bound[0]
        val polish1 = context.bound[1]
        speech1.onServiceConnected(null, Binder())
        polish1.onServiceConnected(null, Binder())

        polish1.onServiceDisconnected(null)
        // Non-terminal disconnect keeps Android's reconnect path while setup stays active.
        warmUp.start()
        assertEquals("non-terminal disconnect does not duplicate polish bind", 2, context.bound.size)

        // Leaving setup unbinds both immediately (including disconnected polish), and returning rebinds both cleanly.
        warmUp.stop()
        assertEquals("both engines unbound immediately", listOf(speech1, polish1), context.unbound)

        warmUp.start()
        assertEquals("both engines rebind cleanly after stop", 4, context.bound.size)
    }
}
