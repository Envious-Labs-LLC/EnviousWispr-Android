package com.envi.wispr.dictionary

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.Debug
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.envi.wispr.models.EngineBindings
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #574 Phase A step A2: cold-start timing of the later-use check through the real bound worker.
 * Each trial kills the :dictionary process first (process restart condition), then replays a take on the clock:
 * take start -> (take length) -> Stop -> (Stop-to-prepared-text) -> the shipped checkDictionaryUse with its 800 ms
 * deadline. Arms, interleaved ABCD/DCBA on one device:
 *   baseline       bind only when prepared text is ready (shipped behaviour)
 *   bind_at_stop   hold a binding from Stop (process up, nothing loaded)
 *   bind_at_start  hold a binding from take start
 *   warm_at_start  bind and load the S1 base at take start (warmUse); the check reuses it
 * Args: coldStart=true (required), coldTrials (per arm, default 6), coldTakeMs (default 1500),
 * coldPreparedMs (Stop to prepared text, default 700), benchOutExternal=true for Test Lab.
 * Results: one JSON line per trial; stage lines are in logcat under DictionaryStage.
 */
@RunWith(AndroidJUnit4::class)
class DictionaryColdStartBench {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private val args get() = InstrumentationRegistry.getArguments()

    @Test
    fun laterUseColdStart() = runBlocking {
        assumeTrue("coldStart not requested", args.getString("coldStart") == "true")
        val assets = File(context.filesDir, "dictionary-qualification")
        if (args.getString("benchFromTmp") == "true") {
            check(assets.isDirectory || assets.mkdirs())
            com.envi.wispr.models.FirebaseModelFixture.stageS1(context)
            QualificationDictionaryAsset.entries.forEach { com.envi.wispr.models.FirebaseModelFixture.copyFromTmp(it.filename, assets) }
        }
        assertTrue("Checker inputs must verify before timing",
            DictionaryUseJudge.baseFile(context)?.isFile == true && QualificationDictionaryAsset.entries.all { it.matches(assets) })
        val trials = args.getString("coldTrials")?.toInt() ?: 6
        val takeMs = args.getString("coldTakeMs")?.toLong() ?: 1_500L
        val preparedMs = args.getString("coldPreparedMs")?.toLong() ?: 700L
        val outDir = if (args.getString("benchOutExternal") == "true") {
            File(checkNotNull(context.getExternalFilesDir(null)), "dictionary-bench")
        } else File(context.filesDir, "dictionary-bench")
        check(outDir.isDirectory || outDir.mkdirs())
        val out = File(outDir, "coldstart-take$takeMs-prep$preparedMs.jsonl")
        val blocks = listOf(ARMS, ARMS.reversed())
        var trial = 0
        repeat(trials) { round ->
            for (arm in blocks[round % 2]) {
                val row = runTrial(arm, takeMs, preparedMs).put("trial", trial++).put("round", round)
                out.appendText(row.toString() + "\n")
                Log.i(TAG, row.toString())
            }
        }
    }

    private suspend fun runTrial(arm: String, takeMs: Long, preparedMs: Long): JSONObject {
        val killed = killWorker()
        val holder = Holder()
        try {
            DictionaryStageClock.mark("take_start", "arm=$arm")
            val takeStart = SystemClock.elapsedRealtime()
            var warmed: Boolean? = null
            if (arm == "bind_at_start" || arm == "warm_at_start") holder.bind(warm = arm == "warm_at_start")
            delay(takeMs)
            DictionaryStageClock.mark("stop", "arm=$arm")
            if (arm == "bind_at_stop") holder.bind(warm = false)
            delay(preparedMs)
            if (arm == "warm_at_start") warmed = withTimeoutOrNull(1L) { holder.warmed.await() }
            DictionaryStageClock.mark("prepared_text", "arm=$arm")
            val prepared = SystemClock.elapsedRealtime()
            val decision = checkDictionaryUse(context, "Bazel", "Run basil on the build target.", "Run Bazel on the build target.", S1_USE)
            val elapsed = SystemClock.elapsedRealtime() - prepared
            val memory = processMemoryKb()
            DictionaryStageClock.mark("decision", "arm=$arm approved=$decision elapsed_ms=$elapsed")
            return JSONObject().put("arm", arm).put("take_ms", takeMs).put("prepared_ms", preparedMs)
                .put("decision", decision ?: JSONObject.NULL).put("check_ms", elapsed)
                .put("met_800", decision == true && elapsed <= DICTIONARY_USE_BUDGET_MS)
                .put("warm_done_before_prepared", warmed ?: JSONObject.NULL)
                .put("worker_killed_before", killed).put("stop_to_decision_ms", SystemClock.elapsedRealtime() - takeStart - takeMs)
                .put("test_pss_kb", Debug.getPss()).put("process_pss_kb", JSONObject(memory as Map<*, *>))
        } finally {
            holder.release()
        }
    }

    /** A5: PSS of each of this app's processes right after the decision (same uid, so the system reports them). */
    private fun processMemoryKb(): Map<String, Int> {
        val manager = context.getSystemService(ActivityManager::class.java)
        val processes = manager.runningAppProcesses.orEmpty().filter { it.processName.startsWith(context.packageName) }
        val info = manager.getProcessMemoryInfo(processes.map { it.pid }.toIntArray())
        return processes.zip(info).associate { (process, memory) -> process.processName.removePrefix(context.packageName).ifEmpty { "main" } to memory.totalPss }
    }

    /** Kills this app's :dictionary process if running (same uid), and waits until it is gone. */
    private suspend fun killWorker(): Boolean {
        val manager = context.getSystemService(ActivityManager::class.java)
        fun worker() = manager.runningAppProcesses.orEmpty().firstOrNull { it.processName == "${context.packageName}:dictionary" }
        val pid = worker()?.pid ?: return false
        Process.killProcess(pid)
        repeat(50) { if (worker()?.pid != pid) { delay(300); return true }; delay(100) }
        error("dictionary worker $pid did not exit")
    }

    private inner class Holder {
        val warmed = CompletableDeferred<Boolean>()
        private var connection: ServiceConnection? = null

        fun bind(warm: Boolean) {
            val callback = object : IDictionaryEditResult.Stub() {
                override fun finished(decided: Boolean, approved: Boolean) { warmed.complete(decided && approved) }
            }
            val c = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                    DictionaryStageClock.mark("holder_connected", "warm=$warm")
                    if (warm) runCatching { IDictionaryEngine.Stub.asInterface(binder).warmUse(callback) }
                        .onFailure { warmed.complete(false) }
                }
                override fun onServiceDisconnected(name: ComponentName) {}
            }
            connection = c
            DictionaryStageClock.mark("holder_bind", "warm=$warm")
            instrumentation.runOnMainSync {
                check(EngineBindings.bind(context, EngineBindings.Engine.DICTIONARY, c, Context.BIND_AUTO_CREATE)) { "holder bind refused" }
            }
        }

        fun release() {
            connection?.let { c -> instrumentation.runOnMainSync { EngineBindings.unbind(c) } }
            connection = null
        }
    }

    private companion object {
        const val TAG = "DictionaryColdStart"
        val ARMS = listOf("baseline", "bind_at_stop", "bind_at_start", "warm_at_start")
    }
}
