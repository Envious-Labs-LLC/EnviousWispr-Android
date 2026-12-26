package com.envi.wispr.ui

import android.app.UiAutomation
import android.os.Bundle
import android.os.Debug
import android.os.ParcelFileDescriptor
import android.view.Choreographer
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.inspector.WindowInspector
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
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Product Outcome (Device, #644 plan §3.7): playing and swiping through the six films freezes nothing on this phone, and
 * closing them gives the memory back. Frame counts come from the system's own `gfxinfo` for this process, synchronized
 * via real `TextureView` attachment, `ViewTreeObserver.OnDrawListener` frame barriers, `Choreographer` vsync ticks, and
 * an ART GC canary rather than fixed sleeps.
 */
@RunWith(AndroidJUnit4::class)
class HowItWorksDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val packageName = instrumentation.targetContext.packageName

    @Test
    fun theFilmsPlayWithoutFreezingAndGiveTheirMemoryBack() {
        withNormalizedAnimatorScale {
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
    }

    private fun visit(scenario: ActivityScenario<ComponentActivity>, open: androidx.compose.runtime.MutableState<Boolean>) {
        scenario.onActivity { open.value = true }
        var activePlayerView = awaitNextTextureView(scenario, previous = null, cardNumber = 1)
        awaitDrawnFrames(scenario, activePlayerView, FRAMES_PER_CARD, cardNumber = 1)
        val screen = instrumentation.targetContext.resources.displayMetrics
        val y = screen.heightPixels / 3
        for (cardNumber in 2..CARD_COUNT) {
            shell("input swipe ${screen.widthPixels * 4 / 5} $y ${screen.widthPixels / 5} $y 250")
            activePlayerView = awaitNextTextureView(scenario, previous = activePlayerView, cardNumber = cardNumber)
            awaitDrawnFrames(scenario, activePlayerView, FRAMES_PER_CARD, cardNumber = cardNumber)
        }
        scenario.onActivity { open.value = false }
        awaitDialogClosed(scenario, activePlayerView.rootView)
        awaitChoreographerFrames(scenario, count = 2)
    }

    /**
     * Waits on real Choreographer vsync frames until [previous] (if any) has detached and a new card's
     * [TextureView] is attached with an available [android.graphics.SurfaceTexture].
     */
    private fun awaitNextTextureView(
        scenario: ActivityScenario<ComponentActivity>,
        previous: TextureView?,
        cardNumber: Int,
    ): TextureView {
        val found = AtomicReference<TextureView?>()
        val lastObservation = AtomicReference("no frames observed")
        val done = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        scenario.onActivity {
            val choreographer = Choreographer.getInstance()
            val callback = object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    if (cancelled.get()) return
                    val textureViews = findAttachedTextureViews()
                    val previousDetached = previous == null || !previous.isAttachedToWindow
                    val next = textureViews.firstOrNull { it !== previous && it.isAvailable }
                    lastObservation.set("attachedTextureViews=${textureViews.size}, previousDetached=$previousDetached, available=${textureViews.count { it.isAvailable }}")
                    if (previousDetached && next != null) {
                        found.set(next)
                        done.countDown()
                    } else {
                        choreographer.postFrameCallback(this)
                    }
                }
            }
            choreographer.postFrameCallback(callback)
        }
        val landed = done.await(CARD_SETTLE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        cancelled.set(true)
        assertTrue(
            "Card $cardNumber of $CARD_COUNT never settled with an available TextureView within ${CARD_SETTLE_TIMEOUT_SECONDS}s (${lastObservation.get()})",
            landed && found.get() != null,
        )
        return found.get()!!
    }

    /** Counts [requiredFrames] real draw passes on [view]'s window before moving on. */
    private fun awaitDrawnFrames(
        scenario: ActivityScenario<ComponentActivity>,
        view: TextureView,
        requiredFrames: Int,
        cardNumber: Int,
    ) {
        val drawn = AtomicInteger(0)
        val done = CountDownLatch(1)
        val listenerRef = AtomicReference<ViewTreeObserver.OnDrawListener?>()
        val observerRef = AtomicReference<ViewTreeObserver?>()
        scenario.onActivity {
            val observer = view.viewTreeObserver
            val listener = ViewTreeObserver.OnDrawListener {
                if (drawn.incrementAndGet() == requiredFrames) {
                    done.countDown()
                }
            }
            observerRef.set(observer)
            listenerRef.set(listener)
            observer.addOnDrawListener(listener)
        }
        try {
            val reached = done.await(CARD_DRAW_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertTrue(
                "Card $cardNumber of $CARD_COUNT drew only ${drawn.get()} of $requiredFrames frames within ${CARD_DRAW_TIMEOUT_SECONDS}s",
                reached,
            )
        } finally {
            scenario.onActivity {
                val listener = listenerRef.get() ?: return@onActivity
                val observer = observerRef.get()
                if (observer != null && observer.isAlive) {
                    observer.removeOnDrawListener(listener)
                } else if (view.viewTreeObserver.isAlive) {
                    view.viewTreeObserver.removeOnDrawListener(listener)
                }
            }
        }
    }

    /** Waits on real vsync frames until every film [TextureView] and the Dialog's own root view are detached. */
    private fun awaitDialogClosed(scenario: ActivityScenario<ComponentActivity>, dialogRoot: View) {
        val done = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        val lastObservation = AtomicReference("no frames observed")
        scenario.onActivity {
            val choreographer = Choreographer.getInstance()
            val callback = object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    if (cancelled.get()) return
                    val rootAttached = dialogRoot.isAttachedToWindow
                    val textureViews = findAttachedTextureViews().size
                    lastObservation.set("dialogRootAttached=$rootAttached, attachedTextureViews=$textureViews")
                    if (!rootAttached && textureViews == 0) {
                        done.countDown()
                    } else {
                        choreographer.postFrameCallback(this)
                    }
                }
            }
            choreographer.postFrameCallback(callback)
        }
        val closed = done.await(CARD_SETTLE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        cancelled.set(true)
        assertTrue(
            "HowItWorks dialog did not close cleanly within ${CARD_SETTLE_TIMEOUT_SECONDS}s (${lastObservation.get()})",
            closed,
        )
    }

    private fun awaitChoreographerFrames(scenario: ActivityScenario<ComponentActivity>, count: Int) {
        val remaining = AtomicInteger(count)
        val done = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        scenario.onActivity {
            val choreographer = Choreographer.getInstance()
            val callback = object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    if (cancelled.get()) return
                    if (remaining.decrementAndGet() <= 0) {
                        done.countDown()
                    } else {
                        choreographer.postFrameCallback(this)
                    }
                }
            }
            choreographer.postFrameCallback(callback)
        }
        val finished = done.await(CARD_SETTLE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        cancelled.set(true)
        assertTrue("Choreographer did not advance $count frame(s) within ${CARD_SETTLE_TIMEOUT_SECONDS}s", finished)
    }

    private fun findAttachedTextureViews(): List<TextureView> {
        val result = ArrayList<TextureView>()
        fun walk(view: View) {
            if (view is TextureView && view.isAttachedToWindow) {
                result.add(view)
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) {
                    walk(view.getChildAt(index))
                }
            }
        }
        WindowInspector.getGlobalWindowViews().forEach(::walk)
        return result
    }

    /**
     * Triggers ART GC and verifies two unreferenced canaries are actually swept (covering both object collection and
     * post-finalization reclamation) before reading private dirty memory.
     */
    private fun privateMb(): Int {
        repeat(2) { pass ->
            val queue = ReferenceQueue<ByteArray>()
            var canary: ByteArray? = ByteArray(64 * 1024)
            val canaryRef = WeakReference(canary, queue)
            canary = null
            var collected = false
            var attempt = 0
            while (attempt < 20 && !collected) {
                Runtime.getRuntime().gc()
                System.runFinalization()
                Runtime.getRuntime().gc()
                if (queue.remove(50) != null || canaryRef.get() == null) {
                    collected = true
                }
                attempt++
            }
            assertTrue("ART GC pass ${pass + 1} did not sweep the unreferenced canary before reading memory", collected)
        }
        return Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }.totalPrivateDirty / 1024
    }

    private fun withNormalizedAnimatorScale(block: () -> Unit) {
        val previousScale = shell("settings get global animator_duration_scale").trim()
        val needsOverride = isReducedMotionEnabled(instrumentation.targetContext)
        try {
            if (needsOverride) {
                shell("settings put global animator_duration_scale 1.0")
                assertTrue(
                    "staging: animator_duration_scale did not normalize off reduced motion",
                    !isReducedMotionEnabled(instrumentation.targetContext),
                )
            }
            block()
        } finally {
            if (needsOverride) {
                if (previousScale.isEmpty() || previousScale == "null") {
                    shell("settings delete global animator_duration_scale")
                } else {
                    shell("settings put global animator_duration_scale $previousScale")
                }
            }
        }
    }

    private fun shell(command: String): String {
        val automation = checkNotNull(
            instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES),
        )
        return ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun report(key: String, value: String) {
        com.envi.wispr.debug.DebugLogger.log("HowItWorks", "$key: $value")
        instrumentation.sendStatus(0, Bundle().apply { putString("films.$key", value) })
    }

    private companion object {
        const val CARD_COUNT = 6
        const val FRAMES_PER_CARD = 30
        const val CARD_SETTLE_TIMEOUT_SECONDS = 15L
        const val CARD_DRAW_TIMEOUT_SECONDS = 15L
    }
}
