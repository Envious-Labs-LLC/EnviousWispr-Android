package com.envi.wispr.polish

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.models.EngineBindings
import com.envi.wispr.models.EngineCache
import com.envi.wispr.models.FirebaseModelFixture
import com.envi.wispr.models.ModelDeliveryStore
import com.envi.wispr.models.ModelManifest
import com.envi.wispr.models.ModelStorage
import com.envi.wispr.models.ModelSwapGate
import com.envi.wispr.processing.ProcessingPreference
import com.envi.wispr.processing.ProcessingQualification
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Physical-device verification for #711 (Engines Audit F2 Part 2):
 * 1) Cold EG-1 Micro weight-cache build survives short-take unbind under `EngineBindings` `coldHold`, completes
 *    `*sync.static` on disk, retires cleanly on orderly close, and does NOT re-arm once built.
 * 2) Memory Saver `Engine.SPEECH` admission revokes any active `coldHold`, kills `:polish` (`#344`), and
 *    waits for exit confirmation before binding `:asr` (`#639`).
 */
@RunWith(AndroidJUnit4::class)
class Eg1ColdCacheHoldDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val activeConnections = mutableListOf<ServiceConnection>()

    private val eg1Policy = PolishPolicy.LocalS1(
        S1ControlSettings.DEFAULT,
        ProcessingPreference.DEFAULT,
        ProcessingQualification.NONE,
        LocalPolishModel.EG1_MICRO,
    )

    @Before
    fun setUp() {
        ModelSwapGate.main.recovered()
        EngineBindings.resetForTest()
        FirebaseModelFixture.stageEg1IfRequested(context)
        FirebaseModelFixture.stageParakeet(context)
        val store = ModelDeliveryStore(ModelStorage.root(context))
        assertTrue("EG-1 Micro fixture must be verified before hardware UAT", store.isVerified(ModelManifest.eg1Micro))
    }

    @After
    fun tearDown() {
        activeConnections.toList().forEach { runCatching { EngineBindings.unbind(it) } }
        activeConnections.clear()
        EngineBindings.revokeAll { it.run() }
        EngineBindings.resetForTest()
        ModelSwapGate.main.recovered()
    }

    private fun shell(command: String): String {
        val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
    }

    private fun pidFor(processSuffix: String): String = shell("pidof com.envi.wispr$processSuffix").trim()

    private fun cacheSyncFilePresent(): Boolean {
        val folders = EngineCache.modelFolder(context, ModelManifest.eg1Micro).listFiles().orEmpty()
        return folders.any { folder -> folder.isDirectory && EgOneMnnRuntime.cacheBuilt(folder) }
    }

    private fun awaitCondition(timeoutMs: Long, message: String, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (predicate()) return
            Thread.sleep(50)
        }
        assertTrue(message, predicate())
    }

    private fun bindPolishImmediate(): Pair<ServiceConnection, IPolishService> {
        val connected = CountDownLatch(1)
        var proxy: IPolishService? = null
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                proxy = IPolishService.Stub.asInterface(service)
                connected.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName?) { proxy = null }
        }
        activeConnections += conn
        val disp = EngineBindings.bindForResult(
            context = context,
            engine = EngineBindings.Engine.POLISH,
            connection = conn,
            flags = Context.BIND_AUTO_CREATE,
            revokeColdPolishHold = false,
        )
        assertEquals(EngineBindings.BindDisposition.BOUND_IMMEDIATE, disp)
        assertTrue(":polish did not connect", connected.await(15, TimeUnit.SECONDS))
        return conn to checkNotNull(proxy)
    }

    @Test
    fun coldEg1HoldKeepsProcessAliveAfterUnbindUntilCacheBuiltAndExitsOrderly() {
        assertTrue("Unable to clear EG-1 cache before cold test", EngineCache.removeAll(context, ModelManifest.eg1Micro))
        assertFalse("Cold start requires no *sync.static before load", cacheSyncFilePresent())

        val (conn1, proxy1) = bindPolishImmediate()
        val pid1 = pidFor(":polish")
        assertTrue(":polish process PID missing", pid1.isNotEmpty())

        val observer = checkNotNull(EngineBindings.createColdCacheObserver(conn1))
        assertTrue("Cold EG-1 warmUpAndObserveColdCache must admit cold build", proxy1.warmUpAndObserveColdCache(eg1Policy, observer))
        EngineBindings.armColdCacheBuild(conn1, memorySaver = true)

        // Short take teardown before build finishes must arm coldHold without immediately killing :polish.
        EngineBindings.unbind(conn1)
        activeConnections.remove(conn1)
        assertTrue("Short-take teardown must retain coldHold while EG-1 builds", EngineBindings.hasColdHoldForTest())

        // Wait for natural build completion + orderly close retirement confirmation.
        awaitCondition(PolishService.MODEL_LOAD_DEADLINE_MS + 5_000L, "Cold hold never released after build") {
            !EngineBindings.hasColdHoldForTest()
        }
        awaitCondition(PolishService.ORDERLY_CLOSE_BOUND_MS + 5_000L, "Orderly retirement did not confirm") {
            !EngineBindings.isRetiringForTest()
        }
        assertTrue("*sync.static cache file must exist after completed cold hold", cacheSyncFilePresent())

        // Follow-up take sees built cache, does NOT arm another cold hold, and actually polishes with EG-1.
        val (conn2, proxy2) = bindPolishImmediate()
        val observer2 = checkNotNull(EngineBindings.createColdCacheObserver(conn2))
        assertFalse("Built EG-1 cache must return false from warmUpAndObserveColdCache", proxy2.warmUpAndObserveColdCache(eg1Policy, observer2))
        val polishedLatch = CountDownLatch(1)
        var outcome2: PolishOutcome? = null
        proxy2.polishRequestForTake(
            1L,
            "uh can you push that PR after standup",
            true,
            true,
            false,
            eg1Policy,
            "uat-711-cache-reuse",
            object : IPolishCallback.Stub() {
                override fun onOutcome(delivered: PolishOutcome?) {
                    outcome2 = delivered
                    polishedLatch.countDown()
                }
            },
        )
        assertTrue("Cached EG-1 follow-up polish request timed out", polishedLatch.await(30, TimeUnit.SECONDS))
        assertEquals(PolishReason.POLISHED, checkNotNull(outcome2).reason)
        EngineBindings.unbind(conn2)
        activeConnections.remove(conn2)
        assertFalse("Built EG-1 cache teardown must never acquire coldHold", EngineBindings.hasColdHoldForTest())
    }

    @Test
    fun memorySaverSpeechRevokesColdHoldKillsPolishProcessBeforeAsrBinds() {
        assertTrue("Unable to clear EG-1 cache before Memory Saver conflict test", EngineCache.removeAll(context, ModelManifest.eg1Micro))
        assertFalse(cacheSyncFilePresent())

        val (polishConn, polishProxy) = bindPolishImmediate()
        val polishPid1 = pidFor(":polish")
        assertTrue(":polish PID missing", polishPid1.isNotEmpty())

        val observer = checkNotNull(EngineBindings.createColdCacheObserver(polishConn))
        assertTrue(polishProxy.warmUpAndObserveColdCache(eg1Policy, observer))
        EngineBindings.armColdCacheBuild(polishConn, memorySaver = true)
        EngineBindings.unbind(polishConn)
        activeConnections.remove(polishConn)
        assertTrue(EngineBindings.hasColdHoldForTest())

        val deferredOutcome = CountDownLatch(1)
        val speechBound = AtomicBoolean(false)
        val speechConnected = CountDownLatch(1)
        val speechConn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                speechConnected.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        activeConnections += speechConn

        val disp = EngineBindings.bindForResult(
            context = context,
            engine = EngineBindings.Engine.SPEECH,
            connection = speechConn,
            flags = Context.BIND_AUTO_CREATE,
            speechEngine = SpeechEngine.PARAKEET,
            revokeColdPolishHold = true,
            onDeferredBound = {
                speechBound.set(true)
                deferredOutcome.countDown()
            },
            onBindFailed = {
                deferredOutcome.countDown()
            },
        )
        assertEquals("Conflicting speech under active coldHold must defer", EngineBindings.BindDisposition.DEFERRED, disp)
        assertTrue("Deferred speech bind did not settle", deferredOutcome.await(PolishService.ORDERLY_CLOSE_BOUND_MS + 5_000L, TimeUnit.MILLISECONDS))
        assertTrue("Deferred speech bind failed unexpectedly", speechBound.get())
        assertTrue(":asr did not connect after :polish exit", speechConnected.await(15, TimeUnit.SECONDS))

        // Confirm original :polish process ended before/when :asr became bound (#639, #344).
        val polishPidAfter = pidFor(":polish")
        assertNotEquals("Original cold-building :polish PID must not remain resident alongside :asr", polishPid1, polishPidAfter)
        assertTrue(":asr PID missing after bind", pidFor(":asr").isNotEmpty())
        assertFalse("Retirement barrier must be clear once :asr bound", EngineBindings.isRetiringForTest())
    }
}
