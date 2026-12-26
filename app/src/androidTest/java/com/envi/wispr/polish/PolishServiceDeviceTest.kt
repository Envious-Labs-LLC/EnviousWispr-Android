package com.envi.wispr.polish

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.envi.wispr.debug.DebugLogger
import com.envi.wispr.processing.ProcessingPreference
import com.envi.wispr.processing.ProcessingQualification
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.LinkedBlockingQueue
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Product Outcome: the shipped local model on the real runtime polishes a dictation through the v2 binder surface. */
@RunWith(AndroidJUnit4::class)
class PolishServiceDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val connected = CountDownLatch(1)
    private var service: IPolishService? = null
    private var bound = false
    private val connections = LinkedBlockingQueue<IPolishService>()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = IPolishService.Stub.asInterface(binder)
            connections.offer(checkNotNull(service))
            connected.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    @Before
    fun bindPolishService() {
        com.envi.wispr.models.FirebaseModelFixture.stageS1IfRequested(context)
        bound = context.bindService(
            Intent(context, PolishService::class.java),
            connection,
            Context.BIND_AUTO_CREATE
        )
        assertTrue("PolishService did not connect", connected.await(10, TimeUnit.SECONDS))

    }

    @After
    fun unbindPolishService() {
        if (bound) context.unbindService(connection)
    }

    @Test
    fun s1PolishesTextOnAutomaticStandardBackend() {
        service?.warmUpWithPolicy(PolishPolicy.LocalS1(S1ControlSettings.DEFAULT))
        val completed = CountDownLatch(1)
        var outcome: PolishOutcome? = null

        service?.polishRequest(
            1L,
            "uh enviouswispr works with saurabh and it is really really useful",
            true,
            true,
            false,
            PolishPolicy.LocalS1(S1ControlSettings.DEFAULT),
            object : IPolishCallback.Stub() {
                override fun onOutcome(delivered: PolishOutcome?) {
                    outcome = delivered
                    completed.countDown()
                }
            }
        )

        assertTrue("Polish callback timed out", completed.await(90, TimeUnit.SECONDS))
        val result = assertNotNull(outcome).let { outcome!! }
        assertEquals(1L, result.requestId)
        assertEquals(PolishReason.POLISHED, result.reason)
        assertTrue("Unexpected engine: ${result.engine}", result.engine.startsWith("S1-mini by Superwhisper"))
        val words = result.text.lowercase()
        assertTrue("Polish returned blank text", words.isNotBlank())
        assertFalse("Filler was not removed: ${result.text}", words.startsWith("uh "))
        assertTrue("Product name was lost: ${result.text}", Regex("envious\\s*wispr").containsMatchIn(words))
        assertTrue("Person name was lost: ${result.text}", words.contains("saurabh"))
        assertTrue("Meaning was lost: ${result.text}", words.contains("useful"))
        assertTrue("Expected a standard-model backend, got: ${result.engine}", result.engine.endsWith("(GPU)") || result.engine.endsWith("(CPU)"))
        DebugLogger.log("S1DeviceTest", "engine=${result.engine} latencyMs=${result.latencyMs} chars=${result.text.length}")
    }
    @Test fun explicitCpuUsesCpuOnlyAfterQualificationOrKeepsTheDeterministicFloor() = explicitBackend(com.envi.wispr.processing.ProcessingBackend.CPU)
    @Test fun explicitGpuUsesGpuOnlyAfterQualificationOrKeepsTheDeterministicFloor() = explicitBackend(com.envi.wispr.processing.ProcessingBackend.GPU)

    /** Observability Contract plus Product Outcome: a timeout keeps words and a new process can polish again. */
    @Test fun localTimingsFollowBackToBackRequestsAndTimeoutRecovery() {
        val directory = File(context.filesDir, "debug").apply { mkdirs() }
        val budget = File(directory, "polish-deadline-ms")
        val stall = File(directory, "polish-stall-ms")
        val oldBudget = budget.takeIf(File::isFile)?.readBytes()
        val oldStall = stall.takeIf(File::isFile)?.readBytes()
        val policy = PolishPolicy.LocalS1(S1ControlSettings.DEFAULT)
        val literal = "please send the report tomorrow morning"
        fun request(proxy: IPolishService, id: Long): PolishOutcome {
            val done = CountDownLatch(1)
            var answer: PolishOutcome? = null
            proxy.polishRequest(id, literal, true, true, false, policy, object : IPolishCallback.Stub() {
                override fun onOutcome(result: PolishOutcome?) {
                    answer = result
                    done.countDown()
                }
            })
            assertTrue("Request $id did not return its outcome", done.await(90, TimeUnit.SECONDS))
            return checkNotNull(answer).also { assertEquals(id, it.requestId) }
        }
        fun healthy(result: PolishOutcome) {
            assertEquals(PolishReason.POLISHED, result.reason)
            assertTrue(result.text.lowercase().contains("report"))
            assertTrue(result.text.lowercase().contains("tomorrow"))
            val measured = checkNotNull(result.diagnostics) { "No diagnostics crossed the real service boundary" }
            assertTrue(measured.queueMs >= 0)
            assertTrue("The real model call must be measured", checkNotNull(measured.generationMs) > 0)
            assertTrue("Generation cannot include pre-worker queue wait", checkNotNull(measured.generationMs) <= result.latencyMs)
            assertTrue("The verified model must have a measured load", checkNotNull(measured.lastLoadMs) > 0)
            assertTrue(checkNotNull(measured.lastLoadAgeMs) >= 0)
            assertNotNull(measured.runtime)
            DebugLogger.log("S1DeviceTest", "request=${result.requestId} timing=${measured.properties()}")
        }
        try {
            budget.delete()
            stall.delete()
            val initial = checkNotNull(connections.poll(10, TimeUnit.SECONDS)) { "Initial connection was not recorded" }
            initial.warmUpWithPolicy(policy)
            val first = request(initial, 101)
            healthy(first)
            val second = request(initial, 102)
            healthy(second)
            assertEquals(first.diagnostics?.lastLoadMs, second.diagnostics?.lastLoadMs)
            assertTrue(checkNotNull(second.diagnostics?.lastLoadAgeMs) >= checkNotNull(first.diagnostics?.lastLoadAgeMs))
            budget.writeText("1")
            stall.writeText("5000")
            val timedOut = request(initial, 103)
            assertEquals(PolishReason.LOCAL_TIMEOUT, timedOut.reason)
            assertEquals(literal, timedOut.text)
            assertNotNull(timedOut.diagnostics)
            assertNull("The debug stall happens before generation", timedOut.diagnostics?.generationMs)
            budget.delete()
            stall.delete()
            val fresh = checkNotNull(connections.poll(30, TimeUnit.SECONDS)) { "The timed-out service never reconnected" }
            fresh.warmUpWithPolicy(policy)
            healthy(request(fresh, 104))
        } finally {
            if (oldBudget == null) budget.delete() else budget.writeBytes(oldBudget)
            if (oldStall == null) stall.delete() else stall.writeBytes(oldStall)
        }
    }

    private fun explicitBackend(backend: com.envi.wispr.processing.ProcessingBackend) {
        val checked = CountDownLatch(1)
        var qualification: com.envi.wispr.processing.ProcessingCheckResult? = null
        checkNotNull(service).qualifyProcessing(7, backend.wire, object : com.envi.wispr.processing.IProcessingCheckCallback.Stub() {
            override fun onChecked(result: com.envi.wispr.processing.ProcessingCheckResult?) { qualification = result; checked.countDown() }
        })
        assertTrue("Backend qualification gave no terminal answer", checked.await(90, TimeUnit.SECONDS))
        val result = checkNotNull(qualification)
        val available = result.status == com.envi.wispr.processing.ProcessingCheckStatus.AVAILABLE
        val evidence = com.envi.wispr.processing.ProcessingQualification.of(result.contextId, if (available) setOf(backend) else emptySet())
        val preference = com.envi.wispr.processing.ProcessingPreference.DEFAULT.custom(listOf(backend))
        val policy = PolishPolicy.LocalS1(S1ControlSettings.DEFAULT, preference, evidence)
        checkNotNull(service).warmUpWithPolicy(policy)
        val received = CountDownLatch(1)
        var answer: PolishOutcome? = null
        val literal = "please send the report tomorrow morning"
        checkNotNull(service).polishRequest(8, literal, true, true, false, policy, object : IPolishCallback.Stub() {
            override fun onOutcome(result: PolishOutcome?) { answer = result; received.countDown() }
        })
        assertTrue("Captured explicit policy did not return words", received.await(90, TimeUnit.SECONDS))
        val outcome = checkNotNull(answer)
        if (available) {
            assertEquals(PolishReason.POLISHED, outcome.reason)
            assertEquals(backend, outcome.processing?.backend)
            assertEquals(true, outcome.processing?.acceptedLocalText)
        } else {
            assertEquals(PolishReason.LOCAL_NOT_READY, outcome.reason)
            assertEquals(literal, outcome.text)
            assertNull(outcome.processing?.backend)
            assertEquals(false, outcome.processing?.acceptedLocalText)
        }
        DebugLogger.log("S1DeviceTest", "requested=${backend.wire} qualification=${result.status} reason=${outcome.reason} actual=${outcome.processing?.backend}")
    }


    // --- #632: the engine answers within 12 s of acceptance even behind a slow model load. A debug-only file
    // (`polish-load-stall-ms`) stages the slow load inside the real load on the real runtime. Product Outcome: when
    // these fail, a take after a slow load waits for the session's 15 s watchdog, or the engine ends its own process
    // after a slow load. The file stretches the real load to the staged total, so the queue time is controlled as long
    // as the real load is shorter; each case confirms the staged load ran and asserts its branch, so a real load
    // longer than the staged one fails as the wrong branch, never passes.

    private fun shell(command: String): String {
        val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
    }

    private fun polishPid(): String = shell("pidof com.envi.wispr:polish").trim()

    private fun readPolishFdTarget(pid: String, fd: Int): String {
        assertTrue("Expected numeric :polish PID, got '$pid'", pid.isNotEmpty() && pid.all(Char::isDigit))
        return Os.readlink("/proc/$pid/fd/$fd")
    }

    private fun engineLog(): String = shell("logcat -d -s PolishService:*")

    private class Timed(val outcome: PolishOutcome, val elapsedMs: Long)

    private fun timedRequest(proxy: IPolishService, id: Long, literal: String = "please send the report to the whole team tomorrow morning"): Timed {
        val done = CountDownLatch(1)
        var answer: PolishOutcome? = null
        val sentAt = SystemClock.elapsedRealtime()
        proxy.polishRequest(id, literal, true, true, false, PolishPolicy.LocalS1(S1ControlSettings.DEFAULT), object : IPolishCallback.Stub() {
            override fun onOutcome(result: PolishOutcome?) {
                answer = result
                done.countDown()
            }
        })
        assertTrue("Request $id did not return its outcome", done.await(90, TimeUnit.SECONDS))
        return Timed(checkNotNull(answer).also { assertEquals(id, it.requestId) }, SystemClock.elapsedRealtime() - sentAt)
    }

    /** Runs [block] on the connected engine with the staged files in place, then restores whatever was there. */
    private fun staged(loadStallMs: Long, generationStallMs: Long?, block: (IPolishService, File, File) -> Unit) {
        val directory = File(context.filesDir, "debug").apply { mkdirs() }
        val loadStall = File(directory, "polish-load-stall-ms")
        val stall = File(directory, "polish-stall-ms")
        val budget = File(directory, "polish-deadline-ms")
        val saved = listOf(loadStall, stall, budget).associateWith { it.takeIf(File::isFile)?.readBytes() }
        try {
            budget.delete()
            loadStall.writeText(loadStallMs.toString())
            if (generationStallMs == null) stall.delete() else stall.writeText(generationStallMs.toString())
            shell("logcat -c")
            val proxy = checkNotNull(connections.poll(10, TimeUnit.SECONDS)) { "Initial connection was not recorded" }
            assertFalse("The engine must start without a resident model", proxy.isLocalModelReady)
            proxy.warmUpWithPolicy(PolishPolicy.LocalS1(S1ControlSettings.DEFAULT))
            block(proxy, loadStall, stall)
        } finally {
            saved.forEach { (file, bytes) -> if (bytes == null) file.delete() else file.writeBytes(bytes) }
        }
    }

    private fun assertStagedLoadRan(loadStallMs: Long) {
        assertTrue("The staged load never ran, so this case proves nothing", engineLog().contains("Debug load stall: load held to ${loadStallMs}ms"))
    }

    @Test fun aSlowLoadIsAnsweredNotReadyBeforeTheWatchdog() = staged(13_000, null) { proxy, _, _ ->
        val pid = polishPid()
        val timed = timedRequest(proxy, 201)
        assertStagedLoadRan(13_000)
        assertEquals(PolishReason.LOCAL_NOT_READY, timed.outcome.reason)
        assertTrue("Answered ${timed.elapsedMs} ms after the call; the engine owes an answer by 12 s", timed.elapsedMs <= 12_800)
        assertTrue("The words survive", timed.outcome.text.lowercase().contains("report"))
        val measured = checkNotNull(timed.outcome.diagnostics) { "The not-ready answer must carry its queue time" }
        assertTrue("queueMs=${measured.queueMs}", measured.queueMs >= 12_000)
        assertNull("Nothing was generated", measured.generationMs)
        assertTrue(engineLog().contains("acceptance deadline expired for request 201"))
        // The load was never killed: the same process finishes it and polishes the next request.
        val next = timedRequest(proxy, 202)
        assertEquals("The follow-up is served by the load that kept running", PolishReason.POLISHED, next.outcome.reason)
        assertEquals("No process was ended", pid, polishPid())
        DebugLogger.log("S1DeviceTest", "632 caseA elapsed=${timed.elapsedMs} queue=${measured.queueMs} next=${next.elapsedMs}")
    }

    @Test fun aShortRemainderSkipsGenerationAndKeepsTheProcess() = staged(8_500, 30_000) { proxy, _, stall ->
        val pid = polishPid()
        val timed = timedRequest(proxy, 211)
        assertStagedLoadRan(8_500)
        val log = engineLog()
        val measured = checkNotNull(timed.outcome.diagnostics)
        assertTrue("Wrong branch: queueMs=${measured.queueMs} means the acceptance deadline answered, not the gate", measured.queueMs < 12_000)
        assertEquals(PolishReason.LOCAL_NOT_READY, timed.outcome.reason)
        assertTrue("The gate refused at native entry", log.contains("Local polish generation skipped"))
        assertFalse("Generation (and its staged stall) never started", log.contains("Debug stall of 30000ms before local generation"))
        assertNull(measured.generationMs)
        assertTrue("The freshly loaded model stays loaded", proxy.isLocalModelReady)
        stall.delete()
        val next = timedRequest(proxy, 212)
        assertEquals(PolishReason.POLISHED, next.outcome.reason)
        assertEquals("No process was ended", pid, polishPid())
        DebugLogger.log("S1DeviceTest", "632 caseB elapsed=${timed.elapsedMs} queue=${measured.queueMs}")
    }

    @Test fun aModestLoadStillPolishesWithinTheAcceptanceBudget() = staged(3_000, null) { proxy, _, _ ->
        val timed = timedRequest(proxy, 221)
        assertStagedLoadRan(3_000)
        assertEquals(PolishReason.POLISHED, timed.outcome.reason)
        assertTrue("Answered ${timed.elapsedMs} ms after the call", timed.elapsedMs < 12_000)
        assertTrue(checkNotNull(timed.outcome.diagnostics).queueMs >= 3_000)
        DebugLogger.log("S1DeviceTest", "632 caseC elapsed=${timed.elapsedMs}")
    }

    @Test fun aWedgedGenerationAfterAQueueStillExpiresAtTheAcceptanceDeadline() = staged(6_000, 30_000) { proxy, loadStall, stall ->
        val timed = timedRequest(proxy, 231)
        assertStagedLoadRan(6_000)
        assertTrue("The hand-off happened and generation was staged", engineLog().contains("Debug stall of 30000ms before local generation"))
        assertEquals(PolishReason.LOCAL_TIMEOUT, timed.outcome.reason)
        assertTrue("Answered ${timed.elapsedMs} ms after the call; queue time must count against the 12 s", timed.elapsedMs <= 12_800)
        assertTrue("The words survive", timed.outcome.text.lowercase().contains("report"))
        loadStall.delete()
        stall.delete()
        val fresh = checkNotNull(connections.poll(30, TimeUnit.SECONDS)) { "The timed-out engine never came back" }
        fresh.warmUpWithPolicy(PolishPolicy.LocalS1(S1ControlSettings.DEFAULT))
        assertEquals(PolishReason.POLISHED, timedRequest(fresh, 232).outcome.reason)
        DebugLogger.log("S1DeviceTest", "632 caseD elapsed=${timed.elapsedMs}")
    }

    /**
     * Product Outcome (F-01 / F-07 hardware gate): on a GenieX-capable device (dedicated Galaxy S26),
     * verifies S1-mini served by `geniex-0.4.0-llama_cpp` preserves a synthetic canary phrase and
     * spoken thumbs-up emoji, leaves `:polish` FDs 1 & 2 resolved to `/dev/null` before and after
     * switching to EG-1 Micro (`mnn-b6a3216-cpu`) in the same PID, and leaks zero canary words across
     * all logcat tags.
     */
    @Test fun s1GenieXRestoresStdioAcrossModelSwitchAndLeaksNoCanary() {
        com.envi.wispr.models.FirebaseModelFixture.stageEg1IfRequested(context)
        val proxy = checkNotNull(service) { "PolishService not connected" }
        val canary = "emerald falcon ledger"
        val s1Policy = PolishPolicy.LocalS1(
            S1ControlSettings.DEFAULT,
            ProcessingPreference.DEFAULT,
            ProcessingQualification.NONE,
            LocalPolishModel.S1_MINI,
        )
        val eg1Policy = PolishPolicy.LocalS1(
            S1ControlSettings.DEFAULT,
            ProcessingPreference.DEFAULT,
            ProcessingQualification.NONE,
            LocalPolishModel.EG1_MICRO,
        )
        fun runWithPolicy(id: Long, text: String, policy: PolishPolicy.LocalS1): PolishOutcome {
            val done = CountDownLatch(1)
            var delivered: PolishOutcome? = null
            proxy.polishRequest(id, text, true, true, false, policy, object : IPolishCallback.Stub() {
                override fun onOutcome(result: PolishOutcome?) {
                    delivered = result
                    done.countDown()
                }
            })
            assertTrue("Request $id timed out", done.await(90, TimeUnit.SECONDS))
            return checkNotNull(delivered).also { assertEquals(id, it.requestId) }
        }

        shell("logcat -c")
        proxy.warmUpWithPolicy(s1Policy)
        val s1Outcome = runWithPolicy(301, "please review the $canary tomorrow morning thumbs up emoji", s1Policy)
        assertEquals(PolishReason.POLISHED, s1Outcome.reason)
        assertEquals(
            "Expected GenieX runtime (${S1RuntimeKind.GENIEX.identity}), got ${s1Outcome.diagnostics?.runtime?.identity}",
            S1RuntimeKind.GENIEX,
            s1Outcome.diagnostics?.runtime,
        )
        assertTrue("Canary marker missing from S1 output", s1Outcome.text.lowercase().contains(canary))
        assertTrue("Spoken thumbs-up emoji missing from S1 output", s1Outcome.text.contains("👍"))

        val pid = polishPid()
        assertEquals("/dev/null", readPolishFdTarget(pid, 1))
        assertEquals("/dev/null", readPolishFdTarget(pid, 2))

        proxy.warmUpWithPolicy(eg1Policy)
        val eg1Outcome = runWithPolicy(302, "please archive the $canary before friday evening", eg1Policy)
        assertEquals(PolishReason.POLISHED, eg1Outcome.reason)
        assertEquals(S1RuntimeKind.MNN_CPU, eg1Outcome.diagnostics?.runtime)
        assertTrue("Canary marker missing from EG-1 output", eg1Outcome.text.lowercase().contains(canary))
        assertEquals("Model switch must keep the same :polish PID", pid, polishPid())
        assertEquals("/dev/null", readPolishFdTarget(pid, 1))
        assertEquals("/dev/null", readPolishFdTarget(pid, 2))

        val allLogcat = shell("logcat -d").lowercase()
        assertFalse("Canary phrase leaked into logcat", allLogcat.contains(canary))
        for (word in canary.split(' ')) {
            assertFalse("Canary word '$word' leaked into logcat", allLogcat.contains(word))
        }
        DebugLogger.log("S1DeviceTest", "geniexStdioCheck pid=$pid fd1=/dev/null fd2=/dev/null canaryLeaks=0")
    }

}
