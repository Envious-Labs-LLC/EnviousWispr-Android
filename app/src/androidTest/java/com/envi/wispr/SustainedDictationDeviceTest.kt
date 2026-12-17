package com.envi.wispr

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.envi.wispr.asr.AsrService
import com.envi.wispr.asr.IAsrCallback
import com.envi.wispr.asr.IAsrService
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.debug.DebugLogger
import com.envi.wispr.models.DownloadState
import com.envi.wispr.models.FirebaseModelFixture
import com.envi.wispr.models.ModelBootstrapApplication
import com.envi.wispr.models.ModelDeliveryStore
import com.envi.wispr.models.ModelManifest
import com.envi.wispr.models.ModelStorage
import com.envi.wispr.polish.IPolishCallback
import com.envi.wispr.polish.IPolishService
import com.envi.wispr.polish.PolishOutcome
import com.envi.wispr.polish.PolishPolicy
import com.envi.wispr.polish.PolishReason
import com.envi.wispr.polish.PolishService
import com.envi.wispr.polish.S1ControlSettings
import com.envi.wispr.settings.SpeechModelUnload
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Product Outcome (#37): with "Unload model after" at its default (Never), the speech model stays loaded between
 * dictations while the local polish model loads for each one. This runs that shape back to back on a real Test Lab
 * phone through the REAL `:asr` and `:polish` services and the REAL application hold, and fails when any take loses
 * its transcript or its polish, or when either process dies. Memory is reported per take for the reader to judge.
 * Each take mirrors the session: its own speech bind, the hold told at start, at the transcript and at the end, a
 * polish bind for the take, then both unbound. No capture or insertion (audio comes from synthetic clips).
 * Observability Contract (#510): report each outcome's request identity and content-free timing snapshot.
 * The last-load observations are historical context, not additive stages of the current request.
 * Arguments: `takes` (default 40), `firebaseS1Fixture=true`. Fixtures in /data/local/tmp as in [AsrSpeedDeviceTest].
 *
 * #621 (Google Play memory limits): `mode=phone` runs a take with Memory saver on (#639). Each take lets
 * speech go once its transcript is in hand (the hold and the take's own bind, as the session does) before the polish
 * bind, never warms polish beside speech, and fails when the app's whole private memory (RssAnon + VmSwap summed over
 * its processes, Google's measure) while polish runs exceeds Google's 6 GB tier limit, or when speech stays loaded for
 * all of polish. `mode=never` (the default argument) keeps both loaded, the shape above.
 *
 * #644: `engine=cohere_small` runs the same takes on Cohere Small through the request dictation sends, and fails when another
 * engine answers. `clips` names the synthetic clips, comma separated (default `asr-short,asr-medium,asr-long`).
 */
@RunWith(AndroidJUnit4::class)
class SustainedDictationDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val activityManager = context.getSystemService(ActivityManager::class.java)

    @Test
    fun backToBackDictationsWithTheSpeechModelKeptLoadedAndLocalPolish() {
        val takes = InstrumentationRegistry.getArguments().getString("takes")?.toInt() ?: 40
        val totalRam = ActivityManager.MemoryInfo().also { activityManager.getMemoryInfo(it) }.totalMem / MB
        report("device", "${Build.MANUFACTURER} ${Build.MODEL} api=${Build.VERSION.SDK_INT} soc=${Build.SOC_MANUFACTURER}/${Build.SOC_MODEL} ram=${totalRam}MB takes=$takes")
        // #464: the main process's runtime choice, to compare with `:polish`'s "Local S1 runtime" log line.
        report("runtime", "${com.envi.wispr.polish.S1RuntimeKind.current.identity} (${com.envi.wispr.polish.S1RuntimeKind.reason})")
        val engine = SpeechEngine.of(InstrumentationRegistry.getArguments().getString("engine"))
        report("engine", engine.id)
        if (engine == SpeechEngine.COHERE_SMALL) FirebaseModelFixture.stageCohereSmall(context) else stageParakeet()
        FirebaseModelFixture.stageS1IfRequested(context)
        val clips = (InstrumentationRegistry.getArguments().getString("clips") ?: "asr-short,asr-medium,asr-long").split(',').map { copyFromTmp("$it.pcm", context.cacheDir) }
        val hold = checkNotNull(ModelBootstrapApplication.speechKeepAlive(context)) { "no application hold in this process" }
        val phone = InstrumentationRegistry.getArguments().getString("mode") == "phone"
        val setting = if (phone) SpeechModelUnload.DEFAULT else SpeechModelUnload.NEVER
        onMain { hold.settingChanged(setting) }
        report("mode", "${if (phone) "memory saver" else "both loaded"} setting=${setting.storageKey} uidLimitMiB=$SIX_GB_TIER_LIMIT_MIB")

        var firstAsrPid: Int? = null
        val failures = mutableListOf<String>()
        try {
            for (n in 1..takes) {
                val takeId = "soak-$n"
                val clip = clips[(n - 1) % clips.size]
                val started = SystemClock.elapsedRealtime()
                val asr = Bound<IAsrService>(AsrService::class.java) { IAsrService.Stub.asInterface(it) }
                try {
                    onMain { hold.takeStarted(takeId) }
                    val speechPeak = PeakSampler().also { it.start() }
                    val transcript = transcribe(asr.service, engine, clip, takeId)
                    val speechPhasePeak = speechPeak.stop()
                    val asrMs = SystemClock.elapsedRealtime() - started
                    if (transcript.isNullOrBlank()) failures += "take $n: no transcript" else onMain { hold.transcriptArrived(takeId) }
                    if (phone) {
                        // As the session does with Memory saver on: the hold and the take's own bind go before polish.
                        onMain { hold.releaseForLocalPolish(takeId) }
                        asr.close()
                    }
                    val polishPeak = PeakSampler().also { it.start() }
                    val polishStarted = SystemClock.elapsedRealtime()
                    val polish = Bound<IPolishService>(PolishService::class.java) { IPolishService.Stub.asInterface(it) }
                    val outcome = try {
                        polish(polish.service, n.toLong(), transcript.orEmpty().ifBlank { "nothing was heard" })
                    } finally {
                        polish.close()
                    }
                    val polishPhase = polishPeak.stop()
                    val polishPhaseMs = SystemClock.elapsedRealtime() - polishStarted
                    report(
                        "memory$n",
                        "speechPhaseUidPeakMiB=${speechPhasePeak.uidKb / 1024} polishPhaseUidPeakMiB=${polishPhase.uidKb / 1024} " +
                            "polishPhaseSpeechAtPeakMiB=${polishPhase.asrKb / 1024} speechFreedAfterMs=${polishPhase.speechFreedAfterMs} " +
                            "polishMs=${polishPhaseMs} limitMiB=$SIX_GB_TIER_LIMIT_MIB",
                    )
                    val unreadable = speechPhasePeak.unreadableSamples + polishPhase.unreadableSamples
                    if (unreadable > 0) failures += "take $n: $unreadable memory samples could not read a running process"
                    if (phone && polishPhase.uidKb / 1024 > SIX_GB_TIER_LIMIT_MIB) {
                        failures += "take $n: ${polishPhase.uidKb / 1024} MiB while polish ran, over $SIX_GB_TIER_LIMIT_MIB"
                    }
                    // The speech model closes when its last binding goes, a moment after release; it must be gone while
                    // polish still runs, never held through it.
                    if (phone && polishPhase.speechFreedAfterMs == null) {
                        failures += "take $n: speech stayed loaded for all ${polishPhaseMs} ms of polish"
                    }
                    if (outcome?.reason != PolishReason.POLISHED) failures += "take $n: polish ${outcome?.reason}"
                    if (outcome != null && outcome.requestId != n.toLong()) failures += "take $n: wrong polish request ${outcome.requestId}"
                    if (outcome?.reason == PolishReason.POLISHED && outcome.diagnostics == null) failures += "take $n: no local polish diagnostics"
                    val asrPid = pidOf("$PACKAGE:asr")
                    if (firstAsrPid == null) firstAsrPid = asrPid
                    if (!phone && asrPid != firstAsrPid) failures += "take $n: speech process changed $firstAsrPid -> $asrPid"
                    val memory = ActivityManager.MemoryInfo().also { activityManager.getMemoryInfo(it) }
                    report(
                        "take$n",
                        "asrMs=$asrMs totalMs=${SystemClock.elapsedRealtime() - started} chars=${transcript?.length} " +
                            "polish=${outcome?.reason} polishMs=${outcome?.latencyMs} engine=${outcome?.engine} " +
                            "asrPid=$asrPid asrMB=${pss(asrPid)} polishMB=${pss(pidOf("$PACKAGE:polish"))} " +
                            "mainMB=${pss(android.os.Process.myPid())} availMB=${memory.availMem / MB} low=${memory.lowMemory}",
                    )
                    report("timing$n", "requestId=${outcome?.requestId} diagnostics=${outcome?.diagnostics}")
                } finally {
                    onMain { hold.takeEnded(takeId) }
                    asr.close()
                }
                report("held$n", "${hold.holding}")
                if (!phone && !hold.holding) failures += "take $n: the hold let go"
                if (phone && hold.holding) failures += "take $n: Memory saver kept the speech hold beside polish"
                SystemClock.sleep(GAP_MS)
            }
        } finally {
            onMain { hold.settingChanged(SpeechModelUnload.IMMEDIATELY); hold.settingChanged(SpeechModelUnload.DEFAULT) }
            clips.forEach { it.delete() }
        }
        report("failures", failures.joinToString("; ").ifEmpty { "none" })
        assertEquals("Sustained dictation failures", emptyList<String>(), failures)
    }

    /** One binding for one take, like the session's own. */
    private inner class Bound<T>(type: Class<*>, asInterface: (IBinder) -> T) : AutoCloseable {
        private val connected = CountDownLatch(1)
        private var value: T? = null
        private val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) { value = asInterface(checkNotNull(binder)); connected.countDown() }
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }

        init {
            assertTrue("bind ${type.simpleName} refused", context.bindService(Intent(context, type), connection, Context.BIND_AUTO_CREATE))
            assertTrue("${type.simpleName} did not connect", connected.await(30, TimeUnit.SECONDS))
        }

        val service: T get() = checkNotNull(value)
        private var closed = false
        override fun close() {
            if (closed) return
            closed = true
            context.unbindService(connection)
        }
    }

    /** [speechFreedAfterMs]: when `:asr` first read below [SPEECH_UNLOADED_MIB] (or gone) after the phase began. */
    private data class Peak(val uidKb: Long, val asrKb: Long, val speechFreedAfterMs: Long? = null, val unreadableSamples: Int = 0)

    /**
     * #621: the highest RssAnon + VmSwap summed over the app's processes (Google's measure), and `:asr`'s own share at
     * that moment, sampled every [SAMPLE_MS] from /proc while a phase runs. A sampled peak can only under-read.
     */
    private inner class PeakSampler {
        @Volatile private var running = true
        @Volatile private var peak = Peak(0, 0)
        @Volatile private var freedAfterMs: Long? = null
        @Volatile private var unreadable = 0
        private val began = SystemClock.elapsedRealtime()
        private val thread = Thread {
            while (running) {
                val byProcess = activityManager.runningAppProcesses.orEmpty()
                    .filter { it.processName == PACKAGE || it.processName.startsWith("$PACKAGE:") }
                    .associate { it.processName to privateKb(it.pid) }
                if (byProcess.values.any { it == null }) unreadable++
                val readable = byProcess.mapValues { it.value ?: 0L }
                val uid = readable.values.sum()
                val asr = readable["$PACKAGE:asr"] ?: 0
                if (uid > peak.uidKb) peak = Peak(uid, asr)
                if (freedAfterMs == null && asr / 1024 < SPEECH_UNLOADED_MIB) freedAfterMs = SystemClock.elapsedRealtime() - began
                SystemClock.sleep(SAMPLE_MS)
            }
        }
        fun start() = thread.start()
        fun stop(): Peak {
            running = false
            thread.join()
            return peak.copy(speechFreedAfterMs = freedAfterMs, unreadableSamples = unreadable)
        }
    }

    /**
     * RssAnon + VmSwap in kB. 0 only for a process confirmed gone (no /proc entry); null when a running process could
     * not be read or lacked either field, which [PeakSampler] counts and the test fails on rather than reading as 0.
     */
    private fun privateKb(pid: Int): Long? {
        val status = File("/proc/$pid/status")
        if (!File("/proc/$pid").exists()) return 0L
        val fields = runCatching { status.readLines() }.getOrNull()
            ?.filter { it.startsWith("RssAnon:") || it.startsWith("VmSwap:") }
            ?.map { it.substringAfter(':').trim().substringBefore(' ').toLongOrNull() }
        if (fields == null) return if (File("/proc/$pid").exists()) null else 0L
        if (fields.size != 2 || fields.any { it == null }) return null
        return fields.sumOf { checkNotNull(it) }
    }

    private fun transcribe(asr: IAsrService, engine: SpeechEngine, clip: File, takeId: String): String? {
        val done = CountDownLatch(1)
        var text: String? = null
        var answeredBy: String? = null
        asr.transcribeFileWithEngine(clip.path, takeId, engine.id, object : IAsrCallback.Stub() {
            override fun onResult(result: String?) { text = result; done.countDown() }
            override fun onError(message: String?) = done.countDown()
            override fun onFailure(reason: Int, detail: String?) = done.countDown()
            override fun onEngineResult(text: String?, modelId: String?, start: String?, fallback: String?, loadMs: Long, decodeMs: Long, repeatStops: Int, limitHits: Int) {
                if (modelId != engine.descriptor.id) answeredBy = modelId.orEmpty()
                onResult(text)
            }
            override fun onEngineFailure(reason: Int, detail: String?, modelId: String?, start: String?, fallback: String?, loadMs: Long) = onFailure(reason, detail)
        })
        assertTrue("No transcript within 150 s for $takeId", done.await(150, TimeUnit.SECONDS))
        assertEquals("another engine answered $takeId", null, answeredBy)
        return text
    }

    private fun polish(service: IPolishService, requestId: Long, text: String): PolishOutcome? {
        val done = CountDownLatch(1)
        var outcome: PolishOutcome? = null
        val policy = PolishPolicy.LocalS1(S1ControlSettings.DEFAULT)
        // The load is sent just before the request, which queues behind it on the engine's worker: at connect with
        // Memory saver off, at the request's own turn (after speech let go) with it on (#621, #639).
        service.warmUpWithPolicy(policy)
        service.polishRequest(requestId, text, true, true, false, policy, object : IPolishCallback.Stub() {
            override fun onOutcome(delivered: PolishOutcome?) { outcome = delivered; done.countDown() }
        })
        assertTrue("No polish outcome within 90 s for request $requestId", done.await(90, TimeUnit.SECONDS))
        return outcome
    }

    private fun pidOf(process: String): Int? =
        activityManager.runningAppProcesses?.firstOrNull { it.processName == process }?.pid

    private fun pss(pid: Int?): Long? = pid?.let { activityManager.getProcessMemoryInfo(intArrayOf(it)).single().totalPss / 1024L }

    private fun onMain(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private fun stageParakeet() {
        val model = ModelManifest.parakeet
        val source = Files.createTempDirectory(context.cacheDir.toPath(), "firebase-parakeet-").toFile()
        try {
            model.files.forEach { entry ->
                val local = copyFromTmp(entry.name, source)
                assertEquals("Test Lab fixture ${entry.name} is incomplete", entry.expectedBytes, local.length())
            }
            val store = ModelDeliveryStore(ModelStorage.root(context))
            assertEquals("Pinned Parakeet admission failed", DownloadState.READY, store.adoptExisting(model, source).state)
        } finally {
            source.listFiles()?.forEach { it.delete() }
            source.delete()
        }
    }

    private fun copyFromTmp(name: String, into: File): File {
        val target = File(into, name)
        val descriptor = instrumentation.uiAutomation.executeShellCommand("cat /data/local/tmp/$name")
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input -> target.outputStream().use { input.copyTo(it) } }
        assertTrue("Test Lab did not upload $name", target.length() > 0)
        return target
    }

    private fun report(key: String, value: String) {
        DebugLogger.log(TAG, "$key: $value")
        instrumentation.sendStatus(0, Bundle().apply { putString("soak.$key", value) })
    }

    private companion object {
        const val TAG = "SustainedDictation37"
        const val PACKAGE = "com.envi.wispr"
        const val MB = 1024L * 1024L
        const val GAP_MS = 2_000L
        const val SAMPLE_MS = 100L
        /** Google Play's 6 GB tier P90 limit for user-perceived and background states, 1.25 GB, in MiB (#621). */
        const val SIX_GB_TIER_LIMIT_MIB = 1_192L
        /** `:asr` with its model closed (about 30 MiB measured, #621); several hundred MiB means the model is still loaded. */
        const val SPEECH_UNLOADED_MIB = 200L
    }
}
