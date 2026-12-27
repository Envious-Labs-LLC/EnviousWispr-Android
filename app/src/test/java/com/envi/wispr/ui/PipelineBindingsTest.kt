package com.envi.wispr.ui

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.IInterface
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.audio.AudioCaptureService
import com.envi.wispr.models.EngineBindings
import com.envi.wispr.models.ModelSwapGate
import com.envi.wispr.polish.CleanupRequestOptions
import com.envi.wispr.polish.IPolishCallback
import com.envi.wispr.polish.IPolishLoadObserver
import com.envi.wispr.polish.IPolishService
import com.envi.wispr.polish.LocalPolishModel
import com.envi.wispr.polish.PolishPolicy
import com.envi.wispr.polish.PolishService
import com.envi.wispr.polish.S1ControlSettings
import com.envi.wispr.processing.IProcessingCheckCallback
import com.envi.wispr.processing.ProcessingPreference
import com.envi.wispr.processing.ProcessingQualification
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Product outcome (#711): `PipelineBindings` defers `:asr` and `:polish` behind `:polish` retirement under Memory
 * Saver while keeping audio synchronous, propagates deferred bind failures/successes cleanly, cancels queued binds on
 * early take cancellation so they never reach `bindService`, and arms cold EG-1 builds only when the service admits one.
 */
class PipelineBindingsTest {
    private class MultiServiceContext : ContextWrapper(null) {
        data class Call(val clsName: String?, val conn: ServiceConnection)
        val bound = CopyOnWriteArrayList<Call>()
        val unbound = CopyOnWriteArrayList<ServiceConnection>()
        var failBindForClassSuffix: String? = null

        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.envi.wispr"

        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            val name = service.component?.className
            if (failBindForClassSuffix != null && name?.endsWith(failBindForClassSuffix!!) == true) return false
            bound += Call(name, conn)
            return true
        }

        fun recordAudioBind(conn: ServiceConnection): Boolean {
            val name = AudioCaptureService::class.java.name
            if (failBindForClassSuffix != null && name.endsWith(failBindForClassSuffix!!)) return false
            bound += Call(name, conn)
            return true
        }

        fun recordEngineBind(engine: EngineBindings.Engine, conn: ServiceConnection): Boolean {
            val name = engine.service.name
            if (failBindForClassSuffix != null && name.endsWith(failBindForClassSuffix!!)) return false
            bound += Call(name, conn)
            return true
        }

        override fun unbindService(conn: ServiceConnection) {
            unbound += conn
        }
    }

    private class FakeListener : PipelineController.Listener {
        val events = CopyOnWriteArrayList<String>()
        override fun onCaptureConnected() { events += "capture-connected" }
        override fun onCaptureDisconnected() { events += "capture-disconnected" }
        override fun onSpeechConnected() { events += "speech-connected" }
        override fun onSpeechDisconnected() { events += "speech-disconnected" }
        override fun onSpeechBindingDied() { events += "speech-binding-died" }
        override fun onSpeechBindSucceeded() { events += "speech-bind-ok" }
        override fun onSpeechBindFailed() { events += "speech-bind-failed" }
        override fun onPolishConnected() { events += "polish-connected" }
        override fun onPolishDisconnected() { events += "polish-disconnected" }
        override fun onPolishBindFailed() { events += "polish-bind-failed" }
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val noOpLog = object : SessionLog {
        override fun log(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
        override fun mark(event: String) = Unit
        override fun pipelineSummary(): String = ""
    }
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
    }

    @After
    fun tearDown() {
        EngineBindings.resetForTest()
        ModelSwapGate.main.recovered()
        worker.shutdownNow()
    }

    private fun newBindings(context: MultiServiceContext): PipelineBindings = PipelineBindings(
        appContext = context,
        mainHandler = Handler(),
        log = noOpLog,
        bindAudioService = { _, conn -> context.recordAudioBind(conn) },
        postToMain = { it.run() },
    )

    private fun armColdHoldOnTake1(context: MultiServiceContext, memorySaver: Boolean): IPolishLoadObserver {
        val pipeline1 = newBindings(context)
        val listener1 = FakeListener()
        assertEquals(PipelineController.BindResult.BOUND, pipeline1.bind(listener1, SpeechEngine.PARAKEET, memorySaver).result)
        val polishConn1 = context.bound.last { it.clsName?.endsWith("PolishService") == true }.conn
        var warmObserver: IPolishLoadObserver? = null
        val fakePolish = object : IPolishService.Stub() {
            override fun queryLocalInterface(descriptor: String): IInterface = this
            override fun polishRequest(id: Long, r: String?, f: Boolean, e: Boolean, p: Boolean, pol: PolishPolicy?, cb: IPolishCallback?) = Unit
            override fun polishRequestForTake(id: Long, r: String?, f: Boolean, e: Boolean, p: Boolean, pol: PolishPolicy?, tid: String?, cb: IPolishCallback?) = Unit
            override fun polishRequestWithCleanupForTake(id: Long, r: String?, c: CleanupRequestOptions?, pol: PolishPolicy?, tid: String?, cb: IPolishCallback?) = Unit
            override fun warmUpWithPolicy(policy: PolishPolicy?) = error("cold EG-1 must use warmUpAndObserveColdCache")
            override fun cancel(id: Long) = Unit
            override fun isLocalModelReady() = false
            override fun localModelStatus() = "loading"
            override fun qualifyProcessing(id: Long, backend: String?, cb: IProcessingCheckCallback?) = Unit
            override fun qualifyProcessingForModel(id: Long, backend: String?, wire: String?, cb: IProcessingCheckCallback?) = Unit
            override fun cancelQualification(id: Long) = Unit
            override fun warmUpAndObserveColdCache(policy: PolishPolicy?, observer: IPolishLoadObserver?): Boolean {
                warmObserver = observer
                return true
            }
        }
        polishConn1.onServiceConnected(ComponentName("com.envi.wispr", PolishService::class.java.name), fakePolish)
        checkNotNull(pipeline1.polish).warmUpWithPolicy(eg1Policy)
        pipeline1.unbind()
        assertTrue("Take 1 teardown holds active cold EG-1 build", EngineBindings.hasColdHoldForTest())
        return checkNotNull(warmObserver)
    }

    /** REVERT: guard `EngineBindings.unbind` in `PipelineBindings.unbind` behind a local bound flag; cancelling Take 2 skips `unbind`, and opening the barrier calls `bindService`. */
    @Test
    fun cancellingDeferredTakeUnconditionallyCancelsQueuedBindingsBeforeBindService() {
        val context = MultiServiceContext()
        val deathRecipients = mutableMapOf<IBinder, IBinder.DeathRecipient>()
        val workerFinished = CountDownLatch(1)
        EngineBindings.setHooksForTest(
            binderAlive = { true },
            linkDeath = { b, r -> deathRecipients[b] = r; true },
            unlinkDeath = { b, _ -> deathRecipients.remove(b) },
            postToMain = { it.run() },
            scheduleHoldTimeout = { _, _ -> { } },
            runOffMain = { r -> worker.execute { try { r.run() } finally { workerFinished.countDown() } } },
            bindEngine = { _, engine, _, conn, _ -> context.recordEngineBind(engine, conn) },
        )

        armColdHoldOnTake1(context, memorySaver = true)
        val boundBeforeTake2 = context.bound.size

        val take2 = newBindings(context)
        val listener2 = FakeListener()
        val outcome = take2.bind(listener2, SpeechEngine.PARAKEET, memorySaver = true)
        assertEquals(PipelineController.BindResult.DEFERRED, outcome.result)
        assertFalse(outcome.polishBound)
        // Only `:audio` bound immediately (`+1`).
        assertEquals(boundBeforeTake2 + 1, context.bound.size)
        assertTrue(context.bound.last().clsName?.endsWith("AudioCaptureService") == true)

        // Cancel Take 2 while still DEFERRED, BEFORE `:polish` dies.
        take2.unbind()

        // Now `:polish` finishes retiring; neither Take 2 speech nor Take 2 polish may bind!
        val recipient = deathRecipients.values.single()
        recipient.binderDied()
        assertTrue(workerFinished.await(5, TimeUnit.SECONDS))
        assertEquals("cancelled DEFERRED bindings must never reach bindService", boundBeforeTake2 + 1, context.bound.size)
        assertEquals(emptyList<String>(), listener2.events)
    }

    /** REVERT: return `BOUND` or drop `onBindFailed`; deferred `:asr` failure hangs silently without `onSpeechBindFailed`. */
    @Test
    fun deferredSpeechRefusalSignalsOnSpeechBindFailedAndCancelsCompanionPolishBind() {
        val context = MultiServiceContext()
        val deathRecipients = mutableMapOf<IBinder, IBinder.DeathRecipient>()
        val drained = CountDownLatch(1)
        EngineBindings.setHooksForTest(
            binderAlive = { true },
            linkDeath = { b, r -> deathRecipients[b] = r; true },
            unlinkDeath = { b, _ -> deathRecipients.remove(b) },
            postToMain = { r -> r.run(); drained.countDown() },
            scheduleHoldTimeout = { _, _ -> { } },
            runOffMain = { worker.execute(it) },
            bindEngine = { _, engine, _, conn, _ -> context.recordEngineBind(engine, conn) },
        )

        armColdHoldOnTake1(context, memorySaver = true)
        val take2 = newBindings(context)
        val listener2 = FakeListener()
        val outcome = take2.bind(listener2, SpeechEngine.PARAKEET, memorySaver = true)
        assertEquals(PipelineController.BindResult.DEFERRED, outcome.result)

        val beforeOpenCount = context.bound.size
        context.failBindForClassSuffix = "AsrService"
        deathRecipients.values.single().binderDied()
        assertTrue(drained.await(5, TimeUnit.SECONDS))

        assertTrue("onSpeechBindFailed reported on refusal", listener2.events.contains("speech-bind-failed"))
        assertFalse("companion POLISH bind was cancelled before reaching bindService", context.bound.drop(beforeOpenCount).any { it.clsName?.endsWith("PolishService") == true })
    }

    /** REVERT: arm cold hold regardless of `warmUpAndObserveColdCache` return value; built caches hold `:polish` unnecessarily. */
    @Test
    fun builtEg1CacheClearsHoldAndUnbindsImmediatelyOnTeardown() {
        val context = MultiServiceContext()
        EngineBindings.setHooksForTest(
            binderAlive = { true },
            postToMain = { it.run() },
            scheduleHoldTimeout = { _, _ -> { } },
            bindEngine = { _, engine, _, conn, _ -> context.recordEngineBind(engine, conn) },
        )
        val pipeline = newBindings(context)
        assertEquals(PipelineController.BindResult.BOUND, pipeline.bind(FakeListener(), SpeechEngine.PARAKEET, memorySaver = true).result)
        val asrConn = context.bound.last { it.clsName?.endsWith("AsrService") == true }.conn
        asrConn.onServiceConnected(ComponentName("com.envi.wispr", com.envi.wispr.asr.AsrService::class.java.name), Binder())
        val polishConn = context.bound.last { it.clsName?.endsWith("PolishService") == true }.conn
        var warmCalls = 0
        val fakePolish = object : IPolishService.Stub() {
            override fun queryLocalInterface(descriptor: String): IInterface = this
            override fun polishRequest(id: Long, r: String?, f: Boolean, e: Boolean, p: Boolean, pol: PolishPolicy?, cb: IPolishCallback?) = Unit
            override fun polishRequestForTake(id: Long, r: String?, f: Boolean, e: Boolean, p: Boolean, pol: PolishPolicy?, tid: String?, cb: IPolishCallback?) = Unit
            override fun polishRequestWithCleanupForTake(id: Long, r: String?, c: CleanupRequestOptions?, pol: PolishPolicy?, tid: String?, cb: IPolishCallback?) = Unit
            override fun warmUpWithPolicy(policy: PolishPolicy?) = error("EG-1 should check warmUpAndObserveColdCache")
            override fun cancel(id: Long) = Unit
            override fun isLocalModelReady() = true
            override fun localModelStatus() = "Ready"
            override fun qualifyProcessing(id: Long, backend: String?, cb: IProcessingCheckCallback?) = Unit
            override fun qualifyProcessingForModel(id: Long, backend: String?, wire: String?, cb: IProcessingCheckCallback?) = Unit
            override fun cancelQualification(id: Long) = Unit
            override fun warmUpAndObserveColdCache(policy: PolishPolicy?, observer: IPolishLoadObserver?): Boolean {
                warmCalls++
                return false
            }
        }
        polishConn.onServiceConnected(ComponentName("com.envi.wispr", PolishService::class.java.name), fakePolish)
        checkNotNull(pipeline.polish).warmUpWithPolicy(eg1Policy)
        pipeline.unbind()

        assertEquals(1, warmCalls)
        assertFalse("built cache must not acquire coldHold", EngineBindings.hasColdHoldForTest())
        assertFalse("built cache must not enter retiring", EngineBindings.isRetiringForTest())
        assertEquals("all bindings dropped immediately", 3, context.unbound.size)
    }
}
