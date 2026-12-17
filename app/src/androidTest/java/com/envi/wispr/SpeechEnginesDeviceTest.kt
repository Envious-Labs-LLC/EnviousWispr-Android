package com.envi.wispr

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.envi.wispr.asr.AsrService
import com.envi.wispr.asr.IAsrCallback
import com.envi.wispr.asr.IAsrService
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.models.FirebaseModelFixture
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Product Outcome (Device, #644 plan §13): on one phone, through the shipped `:asr` request, the engine asked for is the one
 * that answers across switches, its warm 8 s take is no slower than 1.15 times Parakeet's, and its peak private memory while
 * loading and transcribing is no higher. Test Lab uploads both pinned models and the synthetic clips to /data/local/tmp.
 */
@RunWith(AndroidJUnit4::class)
class SpeechEnginesDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val activities = context.getSystemService(ActivityManager::class.java)

    private data class Answer(val text: String, val model: String?, val start: String?, val fallback: String?, val loadMs: Long, val decodeMs: Long, val wallMs: Long)

    @Test
    fun cohereSmallKeepsUpWithParakeetThroughTheShippedService() {
        report("device", "${Build.MANUFACTURER} ${Build.MODEL} api=${Build.VERSION.SDK_INT} soc=${Build.SOC_MODEL}")
        FirebaseModelFixture.stageParakeet(context)
        FirebaseModelFixture.stageCohereSmall(context)
        val clips = listOf("nb-s3", "nb-s8", "nb-s30").associateWith { FirebaseModelFixture.copyFromTmp("$it.pcm", context.cacheDir) }
        val warm = SpeechEngine.entries.associateWith { mutableListOf<Long>() }
        val peak = SpeechEngine.entries.associateWith { mutableListOf<Long>() }
        val connected = CountDownLatch(1)
        var service: IAsrService? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) { service = IAsrService.Stub.asInterface(binder); connected.countDown() }
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        context.bindService(Intent(context, AsrService::class.java), connection, Context.BIND_AUTO_CREATE)
        try {
            assertTrue("AsrService did not connect", connected.await(30, TimeUnit.SECONDS))
            val asr = checkNotNull(service)
            val order = listOf(SpeechEngine.PARAKEET, SpeechEngine.COHERE_SMALL, SpeechEngine.COHERE_SMALL, SpeechEngine.PARAKEET)
            order.forEachIndexed { block, engine ->
                val sampler = Sampler().also { it.start() }
                try {
                    val first = ask(asr, engine, clips.getValue("nb-s8"))
                    report("$block.${engine.id}.first", "$first")
                    repeat(6) { n ->
                        val answer = ask(asr, engine, clips.getValue("nb-s8"))
                        warm.getValue(engine) += answer.wallMs
                        report("$block.${engine.id}.s8.$n", "wall=${answer.wallMs} decode=${answer.decodeMs} start=${answer.start}")
                    }
                    for (name in listOf("nb-s3", "nb-s30")) report("$block.${engine.id}.$name", ask(asr, engine, clips.getValue(name)).toString())
                } finally {
                    peak.getValue(engine) += sampler.stop()
                }
                report("$block.${engine.id}.peakPrivateMB", "${peak.getValue(engine).last() / 1024}")
            }
        } finally {
            context.unbindService(connection)
            clips.values.forEach { it.delete() }
        }
        fun median(engine: SpeechEngine) = warm.getValue(engine).sorted().let { (it[(it.size - 1) / 2] + it[it.size / 2]) / 2 }
        val parakeet = median(SpeechEngine.PARAKEET)
        val cohere = median(SpeechEngine.COHERE_SMALL)
        report("median", "parakeet=$parakeet cohere_small=$cohere")
        assertTrue("Cohere Small's warm 8 s take took $cohere ms against $parakeet ms", cohere <= parakeet * 1.15)
        assertTrue("Cohere Small's peak memory is above Parakeet's: $peak", peak.getValue(SpeechEngine.COHERE_SMALL).max() <= peak.getValue(SpeechEngine.PARAKEET).max())
    }

    private fun ask(asr: IAsrService, engine: SpeechEngine, clip: File): Answer {
        val done = CountDownLatch(1)
        var answer: Answer? = null
        var failure: String? = null
        val started = SystemClock.elapsedRealtime()
        asr.transcribeFileWithEngine(clip.path, "speech-engines-644", engine.id, object : IAsrCallback.Stub() {
            override fun onResult(text: String?) { failure = "untyped result"; done.countDown() }
            override fun onError(message: String?) { failure = "untyped error"; done.countDown() }
            override fun onFailure(reason: Int, detail: String?) { failure = "untyped failure $reason"; done.countDown() }
            override fun onEngineResult(text: String?, modelId: String?, start: String?, fallback: String?, loadMs: Long, decodeMs: Long, repeatStops: Int, limitHits: Int) {
                answer = Answer(text.orEmpty(), modelId, start, fallback, loadMs, decodeMs, SystemClock.elapsedRealtime() - started)
                done.countDown()
            }
            override fun onEngineFailure(reason: Int, detail: String?, modelId: String?, start: String?, fallback: String?, loadMs: Long) { failure = "failure $reason"; done.countDown() }
        })
        assertTrue("No transcript within 150 s for ${clip.name}", done.await(150, TimeUnit.SECONDS))
        assertEquals("Transcription failed for ${clip.name}", null, failure)
        return checkNotNull(answer).also {
            assertEquals("The engine asked for did not answer", engine.descriptor.id, it.model)
            assertTrue("No words for ${clip.name}", it.text.isNotBlank())
        }
    }

    /** The `:asr` process's highest RssAnon + VmSwap in kB, sampled every 25 ms. A sampled peak can only under-read. */
    private inner class Sampler {
        @Volatile private var running = true
        @Volatile private var highest = 0L
        private val thread = Thread {
            while (running) {
                val pid = activities.runningAppProcesses?.firstOrNull { it.processName == "${context.packageName}:asr" }?.pid
                if (pid != null) runCatching {
                    File("/proc/$pid/status").readLines().filter { it.startsWith("RssAnon:") || it.startsWith("VmSwap:") }
                        .sumOf { it.substringAfter(':').trim().substringBefore(' ').toLong() }
                }.getOrNull()?.let { highest = maxOf(highest, it) }
                SystemClock.sleep(25)
            }
        }
        fun start() = thread.start()
        fun stop(): Long { running = false; thread.join(); check(highest > 0) { "Speech memory was never read" }; return highest }
    }

    private fun report(key: String, value: String) {
        com.envi.wispr.debug.DebugLogger.log("SpeechEngines", "$key: $value")
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("engines.$key", value) })
    }
}
