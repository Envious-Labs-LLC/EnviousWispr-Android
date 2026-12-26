package com.envi.wispr.polish

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.system.Os
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.envi.wispr.debug.DebugLogger
import com.envi.wispr.models.FirebaseModelFixture
import com.envi.wispr.processing.ProcessingPreference
import com.envi.wispr.processing.ProcessingQualification
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Product Outcome (F-01 / F-07 dedicated S26 hardware gate): on a GenieX-capable device with both
 * S1-mini and EG-1 Micro staged, verifies S1-mini served by `geniex-0.4.0-llama_cpp` preserves a
 * synthetic canary phrase and user-visible thumbs-up emoji, leaves `:polish` FDs 1 & 2 resolved to
 * `/dev/null` before and after switching to EG-1 Micro (`mnn-b6a3216-cpu`) in the same PID, and
 * leaks zero canary words across all logcat tags.
 */
@RunWith(AndroidJUnit4::class)
class GenieXPrivacyHardwareDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val connected = CountDownLatch(1)
    private var service: IPolishService? = null
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = IPolishService.Stub.asInterface(binder)
            connected.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    @Before
    fun bindPolishService() {
        FirebaseModelFixture.stageS1IfRequested(context)
        FirebaseModelFixture.stageEg1IfRequested(context)
        bound = context.bindService(
            Intent(context, PolishService::class.java),
            connection,
            Context.BIND_AUTO_CREATE,
        )
        assertTrue("PolishService bind returned false", bound)
        assertTrue("PolishService did not connect", connected.await(15, TimeUnit.SECONDS))
    }

    @After
    fun unbindPolishService() {
        if (bound) context.unbindService(connection)
    }

    @Test
    fun s1GenieXRestoresStdioAcrossModelSwitchAndLeaksNoCanary() {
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

        shell("logcat -c")
        proxy.warmUpWithPolicy(s1Policy)
        val s1Outcome = request(proxy, 301L, "please review the $canary tomorrow morning thumbs up emoji", s1Policy)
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
        val eg1Outcome = request(proxy, 302L, "please archive the $canary before friday evening", eg1Policy)
        assertEquals(PolishReason.POLISHED, eg1Outcome.reason)
        assertEquals(S1RuntimeKind.MNN_CPU, eg1Outcome.diagnostics?.runtime)
        assertTrue("Canary marker missing from EG-1 output", eg1Outcome.text.lowercase().contains(canary))
        assertEquals("Model switch must keep the same :polish PID", pid, polishPid())
        assertEquals("/dev/null", readPolishFdTarget(pid, 1))
        assertEquals("/dev/null", readPolishFdTarget(pid, 2))

        val sweepMarker = "geniexStdioSweepMarker=$pid"
        DebugLogger.log("S1DeviceTest", sweepMarker)
        val allLogcat = shell("logcat -d").lowercase()
        assertTrue("Logcat capture missing sweep marker ($sweepMarker)", allLogcat.contains(sweepMarker.lowercase()))
        assertFalse("Canary phrase leaked into logcat", allLogcat.contains(canary))
        for (word in canary.split(' ')) {
            assertFalse("Canary word '$word' leaked into logcat", allLogcat.contains(word))
        }
        DebugLogger.log("S1DeviceTest", "geniexStdioCheck pid=$pid fd1=/dev/null fd2=/dev/null canaryLeaks=0")
    }

    private fun request(proxy: IPolishService, id: Long, text: String, policy: PolishPolicy.LocalS1): PolishOutcome {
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

    private fun shell(command: String): String {
        val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
    }

    private fun polishPid(): String = shell("pidof com.envi.wispr:polish").trim()

    private fun readPolishFdTarget(pid: String, fd: Int): String {
        assertTrue("Expected numeric :polish PID, got '$pid'", pid.isNotEmpty() && pid.all(Char::isDigit))
        return Os.readlink("/proc/$pid/fd/$fd")
    }
}
