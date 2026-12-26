package com.envi.wispr.dictionary

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.envi.wispr.asr.IAsrCallback
import com.envi.wispr.asr.IAsrService
import com.envi.wispr.models.EngineBindings
import com.envi.wispr.models.FirebaseModelFixture
import com.envi.wispr.polish.IPolishCallback
import com.envi.wispr.polish.IPolishService
import com.envi.wispr.polish.LocalPolishModel
import com.envi.wispr.polish.PolishOutcome
import com.envi.wispr.polish.PolishPolicy
import com.envi.wispr.polish.PolishService
import com.envi.wispr.polish.S1Context
import com.envi.wispr.polish.S1ControlSettings
import com.envi.wispr.processing.ProcessingPreference
import com.envi.wispr.processing.ProcessingQualification
import com.envi.wispr.vocabulary.LearnedDictionaryPair
import com.envi.wispr.vocabulary.LearnedUseInventory
import com.envi.wispr.vocabulary.StructuredTermRestorer
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Harness Contract (#574 Phase B receipt B1/B3): opt-in replay benchmark without a microphone, running one take with the real engines. At take start the polish
 * service is bound and warmed (as a take does) and, in the warm arm, the later-use checker warm-up starts. After the
 * simulated speech, the real speech service transcribes the staged clip, the real polish runs on the chosen route, the
 * learned-word matcher proposes on the prepared text, and the shipped checker decides with its 800 ms deadline.
 * Not covered: live capture and the editor paste (constant and short); both stay for the end-to-end drill.
 * Args: pipeline=true, pipeRoute=s1|eg1|off, pipeArm=warm|cold, pipeTrials (default 10), pipeTakeMs (default 3000),
 * benchFromTmp=true (stage Parakeet, S1, EG-1 when used, checker assets and reference-speech.pcm from Test Lab uploads),
 * benchOutExternal=true. pipeChecker=s1|micro (default s1): the later-use checker; micro stages the EG-1 Micro add-on
 * (eg1-micro-checker-lora.mnn), builds its private engine cache once before the first take (prepareUse) and warms and
 * checks on the EG-1 Micro route in `:dictionary` (#574 B6-R9).
 */
@RunWith(AndroidJUnit4::class)
class DictionaryPipelineBench {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private val args get() = InstrumentationRegistry.getArguments()
    private var gapMs = 0L
    private var measureWarmMemory = false
    private var checkerRoute = ROUTE_S1

    @Test
    fun replayedTakes() = runBlocking {
        assumeTrue("pipeline not requested", args.getString("pipeline") == "true")
        val route = args.getString("pipeRoute") ?: "s1"
        val arm = args.getString("pipeArm") ?: "warm"
        val trials = args.getString("pipeTrials")?.toInt() ?: 10
        val checker = args.getString("pipeChecker") ?: "s1"
        checkerRoute = if (checker == "micro") ROUTE_MICRO else ROUTE_S1
        val takeMs = args.getString("pipeTakeMs")?.toLong() ?: 3_000L
        // Diagnostic only: wait this long after prepared text before the check (contention right after speech).
        gapMs = args.getString("pipeGapMs")?.toLong() ?: 0L
        // Warm memory is a separate measurement run (B3): its ~190 ms dumpsys read would otherwise give the checker
        // warm-up time the app never has, or land inside the timed window (review r16 #1).
        measureWarmMemory = args.getString("pipeWarmMemory") == "true"
        val assets = File(context.filesDir, "dictionary-qualification")
        if (args.getString("benchFromTmp") == "true") {
            check(assets.isDirectory || assets.mkdirs())
            FirebaseModelFixture.stageParakeet(context)
            FirebaseModelFixture.stageS1(context)
            if (route == "eg1" || checker == "micro") FirebaseModelFixture.stageEg1IfRequested(context)
            FirebaseModelFixture.stageDictionary(context, micro = checker == "micro")
            FirebaseModelFixture.copyFromTmp("reference-speech.pcm", assets)
        }
        val speech = File(assets, "reference-speech.pcm")
        assertTrue("Checker inputs and speech clip must be staged",
            speech.isFile && DictionaryFiles.learningReady(context) && DictionaryFiles.useFilesReady(context, checkerRoute))
        val outDir = if (args.getString("benchOutExternal") == "true") {
            File(checkNotNull(context.getExternalFilesDir(null)), "dictionary-bench")
        } else File(context.filesDir, "dictionary-bench")
        check(outDir.isDirectory || outDir.mkdirs())
        val out = File(outDir, "pipeline-$route-$arm-take$takeMs" + (if (gapMs > 0) "-gap$gapMs" else "") +
            (if (checker == "micro") "-microcheck" else "") + (if (measureWarmMemory) "-memory" else "") + ".jsonl")
        if (checker == "micro") {
            // Lab override for the Micro checker's MNN threads (absent: the shipped polish rule decides).
            val threadsFile = File(context.filesDir, "dictionary-bench/micro-threads")
            check(threadsFile.parentFile!!.isDirectory || threadsFile.parentFile!!.mkdirs())
            args.getString("pipeMicroThreads")?.let { threadsFile.writeText(it) } ?: threadsFile.delete()
            val begin = SystemClock.elapsedRealtime()
            val prepared = prepareDictionaryUse(context, ROUTE_MICRO, 180_000L, mayStart = { true },
                commit = { DictionaryMicroJudge.commitStaged(context, DictionaryModelLock.of(context), it) })
            out.appendText(JSONObject().put("status", "prepare").put("ready", prepared ?: JSONObject.NULL)
                .put("ms", SystemClock.elapsedRealtime() - begin).toString() + "\n")
            assertTrue("EG-1 Micro checker cache must be prepared", prepared == true)
        }
        val policy = when (route) {
            "s1" -> PolishPolicy.LocalS1(S1ControlSettings.DEFAULT.copy(context = S1Context.GENERAL))
            "eg1" -> PolishPolicy.LocalS1(S1ControlSettings.DEFAULT, ProcessingPreference.DEFAULT, ProcessingQualification.NONE, LocalPolishModel.EG1_MICRO)
            else -> PolishPolicy.Off
        }
        val asr = bindAsr()
        try {
            repeat(trials) { index ->
                val row = runCatching { trial(route, arm, takeMs, policy, asr.second, speech) }
                    .getOrElse { JSONObject().put("status", "failed").put("error", it.toString().take(300)) }
                    .put("trial", index).put("route", route).put("arm", arm).put("take_ms", takeMs)
                out.appendText(row.toString() + "\n")
                Log.i(TAG, row.toString())
            }
        } finally {
            EngineBindings.unbind(asr.first)
        }
    }

    private suspend fun trial(
        route: String, arm: String, takeMs: Long, policy: PolishPolicy, asr: IAsrService, speech: File,
    ): JSONObject {
        killWorker()
        // The warm-up and the check recheck the take's authorization (review r3 #6), so the bench takes the token the app
        // would hold after consent verified this route.
        val token = checkNotNull(DictionaryConsent.authorizeForLab(checkerRoute)) { "lab authorization unavailable" }
        val use = LearnedUseRoute(checkerRoute, java.util.UUID.randomUUID().toString(), token)
        DictionaryStageClock.mark("take_start", "route=$route arm=$arm checker=$checkerRoute")
        val polish = bindPolish()
        var warmup: Closeable? = null
        try {
            runCatching { polish.second.warmUpWithPolicy(policy) }
            if (arm == "warm" && DictionaryMemoryAdmission.allowsWarmup(context, checkerRoute)) {
                instrumentation.runOnMainSync { warmup = DictionaryUseWarmup.start(context, use) }
            }
            delay(takeMs)
            DictionaryStageClock.mark("stop", "route=$route arm=$arm")
            val stop = SystemClock.elapsedRealtime()
            val raw = transcribe(asr, speech)
            val prepared = if (policy is PolishPolicy.Off) raw else polishText(polish.second, raw, policy)
            if (gapMs > 0) delay(gapMs)
            // B3 memory runs only: every app process's PSS with the checker warm (timing from such runs is not a receipt).
            val warmPss = if (measureWarmMemory) JSONObject(processMemoryKb() as Map<*, *>) else null
            DictionaryStageClock.mark("prepared_text", "route=$route arm=$arm gap_ms=$gapMs")
            val preparedAt = SystemClock.elapsedRealtime()
            val inventory = LearnedUseInventory(
                revision = 0,
                pairs = listOf(LearnedDictionaryPair("heard", "replacement", "fixture", "basil", "Bazel")),
                manualMatcher = StructuredTermRestorer.compile(emptyList()),
            )
            val proposal = inventory.propose(prepared)
            // The app's own dispatch rule, before binding and at the Binder send; a skip counts as a miss (review r17 #1).
            val deadline = preparedAt + DICTIONARY_USE_BUDGET_MS
            val allowed = { learnedUseDispatchAllowed(use, deadline) }
            val decision = proposal?.takeIf { allowed() }?.let {
                checkDictionaryUse(context, it.spelling, prepared, it.text, use, deadline, allowed)
            }
            val checkMs = SystemClock.elapsedRealtime() - preparedAt
            DictionaryStageClock.mark("decision", "route=$route arm=$arm approved=$decision elapsed_ms=$checkMs")
            return JSONObject().put("status", "done")
                .put("raw", raw).put("prepared", prepared).put("proposed", proposal?.text ?: JSONObject.NULL)
                .put("decision", decision ?: JSONObject.NULL)
                .put("success", decision == true && proposal?.text == "Run Bazel on the build target." && checkMs <= DICTIONARY_USE_BUDGET_MS)
                .put("check_ms", checkMs).put("stop_to_prepared_ms", preparedAt - stop)
                .put("warmup_started", warmup != null).put("checker", checkerRoute)
                .put("process_pss_kb", JSONObject(processMemoryKb() as Map<*, *>))
                .put("process_pss_kb_warm", warmPss ?: JSONObject.NULL).put("timing_eligible", !measureWarmMemory && gapMs == 0L)
        } finally {
            warmup?.close()
            instrumentation.runOnMainSync { runCatching { context.unbindService(polish.first) } }
        }
    }

    private suspend fun bindAsr(): Pair<ServiceConnection, IAsrService> {
        val connected = CompletableDeferred<IAsrService>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                connected.complete(IAsrService.Stub.asInterface(binder))
            }
            override fun onServiceDisconnected(name: ComponentName) {}
        }
        instrumentation.runOnMainSync {
            check(EngineBindings.bind(context, EngineBindings.Engine.SPEECH, connection, Context.BIND_AUTO_CREATE))
        }
        return connection to withTimeout(30_000) { connected.await() }
    }

    private suspend fun bindPolish(): Pair<ServiceConnection, IPolishService> {
        val connected = CompletableDeferred<IPolishService>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                connected.complete(IPolishService.Stub.asInterface(binder))
            }
            override fun onServiceDisconnected(name: ComponentName) {}
        }
        instrumentation.runOnMainSync {
            check(context.bindService(Intent(context, PolishService::class.java), connection, Context.BIND_AUTO_CREATE))
        }
        return connection to withTimeout(30_000) { connected.await() }
    }

    private suspend fun transcribe(asr: IAsrService, speech: File): String {
        val result = CompletableDeferred<String>()
        asr.transcribeFile(speech.path, object : IAsrCallback.Stub() {
            override fun onResult(text: String?) { result.complete(text.orEmpty()) }
            override fun onError(message: String?) { result.completeExceptionally(IllegalStateException("speech error")) }
            override fun onFailure(reason: Int, detail: String?) { result.completeExceptionally(IllegalStateException("speech failure $reason")) }
            override fun onEngineResult(text: String?, modelId: String?, start: String?, fallback: String?, loadMs: Long, decodeMs: Long, repeatStops: Int, limitHits: Int) = onResult(text)
            override fun onEngineFailure(reason: Int, detail: String?, modelId: String?, start: String?, fallback: String?, loadMs: Long) = onFailure(reason, detail)
        })
        return withTimeout(30_000) { result.await() }.trim()
    }

    private suspend fun polishText(service: IPolishService, raw: String, policy: PolishPolicy): String {
        val result = CompletableDeferred<PolishOutcome?>()
        service.polishRequest(SystemClock.elapsedRealtime(), raw, true, true, false, policy, object : IPolishCallback.Stub() {
            override fun onOutcome(delivered: PolishOutcome?) { result.complete(delivered) }
        })
        return withTimeout(90_000) { result.await() }?.text?.takeIf { it.isNotBlank() } ?: raw
    }

    private fun processMemoryKb(): Map<String, Int> {
        val manager = context.getSystemService(ActivityManager::class.java)
        val processes = manager.runningAppProcesses.orEmpty().filter { it.processName.startsWith(context.packageName) }
        val info = manager.getProcessMemoryInfo(processes.map { it.pid }.toIntArray())
        return processes.zip(info).associate { (process, memory) ->
            process.processName.removePrefix(context.packageName).ifEmpty { "main" } to memory.totalPss
        }
    }

    private suspend fun killWorker() = killProcess(":dictionary")

    private suspend fun killProcess(suffix: String) {
        val manager = context.getSystemService(ActivityManager::class.java)
        fun worker() = manager.runningAppProcesses.orEmpty().firstOrNull { it.processName == "${context.packageName}$suffix" }
        val pid = worker()?.pid ?: return
        Process.killProcess(pid)
        repeat(50) { if (worker()?.pid != pid) { delay(300); return }; delay(100) }
        error("$suffix worker $pid did not exit")
    }

    private companion object {
        const val TAG = "DictionaryPipeline"
    }
}
