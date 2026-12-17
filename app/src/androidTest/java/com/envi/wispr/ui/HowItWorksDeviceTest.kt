package com.envi.wispr.ui

import android.os.Bundle
import android.os.Debug
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.ui.theme.EnviousWisprTheme
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Product Outcome (Device, #644 plan §3.7): playing and swiping through the six films freezes nothing on this phone, and
 * closing them gives the memory back. Frame counts come from the system's own `gfxinfo` for this process.
 */
@RunWith(AndroidJUnit4::class)
class HowItWorksDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val packageName = instrumentation.targetContext.packageName

    @Test
    fun theFilmsPlayWithoutFreezingAndGiveTheirMemoryBack() {
        val open = mutableStateOf(false)
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { EnviousWisprTheme { if (open.value) HowItWorksCards(SpeechEngine.COHERE_SMALL) { open.value = false } } } }
            // Once through first, so classes and pictures loaded for good are not counted as the films' cost.
            visit(scenario, open)
            val before = privateMb()
            shell("dumpsys gfxinfo $packageName reset")
            visit(scenario, open)
            val frames = shell("dumpsys gfxinfo $packageName")
            val after = privateMb()
            val total = Regex("Total frames rendered: (\\d+)").find(frames)!!.groupValues[1].toInt()
            val histogram = Regex("^HISTOGRAM: (.*)$", RegexOption.MULTILINE).find(frames)!!.groupValues[1].trim().split(' ')
                .associate { it.substringBefore("ms=").toInt() to it.substringAfter('=').toInt() }
            val frozen = histogram.filterKeys { it >= 700 }.values.sum()
            report("frames", "total=$total frozen=$frozen " + frames.lineSequence().filter { it.startsWith("Janky frames") || it.contains("th percentile") }.joinToString(" ") { it.trim() })
            report("memory", "beforeMB=$before afterMB=$after")
            assertTrue("The films never drew: $total frames", total > 100)
            assertTrue("$frozen frames froze for 700 ms or more", frozen == 0)
            assertTrue("The films kept memory: $before MB before, $after MB after", after - before <= 10)
        }
    }

    private fun visit(scenario: ActivityScenario<ComponentActivity>, open: androidx.compose.runtime.MutableState<Boolean>) {
        scenario.onActivity { open.value = true }
        SystemClock.sleep(3_000)
        val screen = instrumentation.targetContext.resources.displayMetrics
        val y = screen.heightPixels / 3
        repeat(5) {
            shell("input swipe ${screen.widthPixels * 4 / 5} $y ${screen.widthPixels / 5} $y 250")
            SystemClock.sleep(3_000)
        }
        scenario.onActivity { open.value = false }
        SystemClock.sleep(1_500)
    }

    private fun privateMb(): Int {
        Runtime.getRuntime().gc()
        SystemClock.sleep(1_500)
        return Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }.totalPrivateDirty / 1024
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes().toString(Charsets.UTF_8) }

    private fun report(key: String, value: String) {
        com.envi.wispr.debug.DebugLogger.log("HowItWorks", "$key: $value")
        instrumentation.sendStatus(0, Bundle().apply { putString("films.$key", value) })
    }
}
