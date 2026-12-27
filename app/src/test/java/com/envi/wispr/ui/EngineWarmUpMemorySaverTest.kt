package com.envi.wispr.ui

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Product Outcome (P2-4 / Memory saver during Onboarding Practice): when Memory saver is active and
 * a Practice take hands off from speech to local polish, setup's `EngineWarmUp` must release `:asr`
 * (and its idle `:polish` hold) alongside `SpeechModelKeepAlive` and `PipelineBindings`, so Parakeet
 * and Local S1 are never resident simultaneously on Take 1 or Take 2.
 */
class EngineWarmUpMemorySaverTest {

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

        fun liveCount(vararg connections: ServiceConnection): Int =
            connections.count { it in bound && it !in unbound }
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

    @After
    fun tearDown() {
        EngineWarmUp.releaseActiveForLocalPolish()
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

    /** REVERT: omit `EngineWarmUp.releaseActiveForLocalPolish()`; setup keeps `:asr` bound during Local S1 polish. */
    @Test
    fun practiceHandoffToLocalPolishUnbindsEveryAsrConnectionAndLeavesNoStalePolishHold() {
        // 1. Setup warms engines on Permissions -> Demo -> Practice.
        val warmUp = EngineWarmUp(context, scope)
        warmUp.start()
        EngineWarmUp.registerActive(warmUp)
        assertEquals(2, context.bound.size)
        val warmUpSpeech = context.bound[0]
        val warmUpPolish = context.bound[1]
        warmUpSpeech.onServiceConnected(null, Binder())
        warmUpPolish.onServiceConnected(null, Binder())

        // 2. Practice Take 1 starts: PipelineBindings binds :asr + :polish, SpeechModelKeepAlive binds :asr.
        val takeSpeechConn = noopConnection()
        val takePolishConn = noopConnection()
        val keepAliveSpeechConn = noopConnection()
        assertTrue(EngineBindings.bind(context, EngineBindings.Engine.SPEECH, takeSpeechConn, Context.BIND_AUTO_CREATE))
        assertTrue(EngineBindings.bind(context, EngineBindings.Engine.POLISH, takePolishConn, Context.BIND_AUTO_CREATE))
        assertTrue(EngineBindings.bind(context, EngineBindings.Engine.SPEECH, keepAliveSpeechConn, Context.BIND_AUTO_CREATE))
        val takeSpeech = context.bound[2]
        val takePolish = context.bound[3]
        val keepAliveSpeech = context.bound[4]
        takeSpeech.onServiceConnected(null, Binder())
        takePolish.onServiceConnected(null, Binder())
        keepAliveSpeech.onServiceConnected(null, Binder())

        // 3. Speech finishes with Memory saver + Local S1: keep-alive, EngineWarmUp, and PipelineBindings release speech.
        EngineBindings.unbind(keepAliveSpeechConn)
        EngineWarmUp.releaseActiveForLocalPolish()
        EngineBindings.unbind(takeSpeechConn)

        assertEquals(
            "zero :asr bindings may remain live when Local S1 loads",
            0,
            context.liveCount(warmUpSpeech, takeSpeech, keepAliveSpeech),
        )
        assertEquals(
            "only the active take's :polish binding stays live during polish",
            1,
            context.liveCount(warmUpPolish, takePolish),
        )
        assertFalse("take's own polish binding must stay live", takePolish in context.unbound)
        assertTrue("setup's idle polish hold must be unbound so Local S1 unloads after Take 1", warmUpPolish in context.unbound)

        // 4. Take 1 finishes and unbinds its :polish connection -> zero :polish bindings remain before Take 2.
        EngineBindings.unbind(takePolishConn)
        assertEquals(
            "zero :polish bindings remain after Take 1 finishes (Take 2 starts clean)",
            0,
            context.liveCount(warmUpPolish, takePolish),
        )

        // 5. Idempotent on repeat release and clean re-bind if user returns to onboarding later.
        EngineWarmUp.releaseActiveForLocalPolish()
        warmUp.stop()
        assertEquals(5, context.unbound.size)

        warmUp.start()
        EngineWarmUp.registerActive(warmUp)
        assertEquals("re-entering onboarding re-binds cleanly", 7, context.bound.size)
        val reboundSpeech = context.bound[5]
        val reboundPolish = context.bound[6]
        reboundSpeech.onServiceConnected(null, Binder())
        reboundPolish.onServiceConnected(null, Binder())

        EngineWarmUp.unregisterActive(warmUp)
        // Once unregistered (coolEngines), local polish release does not touch it.
        EngineWarmUp.releaseActiveForLocalPolish()
        assertEquals(2, context.liveCount(reboundSpeech, reboundPolish))

        warmUp.stop()
        assertEquals(0, context.liveCount(reboundSpeech, reboundPolish))
    }

    @Test
    fun releaseForLocalPolishBeforeConnectionArrivesDefersUnbindCleanly() {
        val warmUp = EngineWarmUp(context, scope)
        warmUp.start()
        EngineWarmUp.registerActive(warmUp)
        val speech = context.bound[0]
        val polish = context.bound[1]

        // Local polish handoff arrives while warm-up bindings are still connecting.
        EngineWarmUp.releaseActiveForLocalPolish()
        assertEquals("still connecting, deferred inside EngineBindings", 0, context.unbound.size)

        // As soon as Android delivers the connections, EngineBindings unbinds both immediately.
        speech.onServiceConnected(null, Binder())
        polish.onServiceConnected(null, Binder())
        assertEquals(listOf(speech, polish), context.unbound)
    }

    @Test
    fun productionWiringConnectsOnboardingViewModelAndDictationSessionService() {
        val service = File("src/main/java/com/envi/wispr/ui/DictationSessionService.kt").readText()
        val releaseMethod = service.substringAfter("override fun speechModelReleaseForLocalPolish(takeId: String)")
            .substringBefore("\n        override fun ")
        assertTrue(
            "DictationSessionService must release SpeechModelKeepAlive for local polish",
            releaseMethod.contains("speechKeepAlive(this@DictationSessionService)?.releaseForLocalPolish(takeId)"),
        )
        assertTrue(
            "DictationSessionService must release active EngineWarmUp for local polish",
            releaseMethod.contains("EngineWarmUp.releaseActiveForLocalPolish()"),
        )

        val viewModel = File("src/main/java/com/envi/wispr/ui/OnboardingViewModel.kt").readText()
        val warmBody = viewModel.substringAfter("fun warmEngines()").substringBefore("\n    }")
        val coolBody = viewModel.substringAfter("fun coolEngines()").substringBefore("\n    }")
        val clearedBody = viewModel.substringAfter("override fun onCleared()").substringBefore("\n    }")
        assertTrue("warmEngines registers active EngineWarmUp", warmBody.contains("EngineWarmUp.registerActive(engines)"))
        assertTrue("coolEngines unregisters active EngineWarmUp", coolBody.contains("EngineWarmUp.unregisterActive(engines)"))
        assertTrue("onCleared cools and unregisters EngineWarmUp", clearedBody.contains("coolEngines()"))
    }

    private fun noopConnection() = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit
        override fun onServiceDisconnected(name: ComponentName?) = Unit
    }
}
