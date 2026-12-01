package com.envi.wispr.dictionary

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import com.envi.wispr.BuildConfig
import com.envi.wispr.process.EngineDeadline
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.exp

internal const val DICTIONARY_USE_BUDGET_MS = 800L
internal const val DICTIONARY_EDIT_BUDGET_MS = 2_000L
private const val QUALIFICATION_FOLDER = "dictionary-qualification"
private const val MAC_REFERENCE_THRESHOLD = 0.6803221702575684

/** The qualification engine runs in its own process and keeps no model resident between calls. */
class DictionaryEngineService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val deadline = EngineDeadline(scheduler)
    private val active = AtomicBoolean(false)
    // A warm-up or retire running native work (#574 B1); onDestroy kills the process rather than leave it loading.
    private val warming = AtomicBoolean(false)

    private val engine = object : IDictionaryEngine.Stub() {
        override fun judgeEdit(
            original: String?,
            replacement: String?,
            context: String?,
            deadlineElapsedMs: Long,
            callback: IDictionaryEditResult?,
        ) {
            if (callback == null) return
            if (!BuildConfig.DICTIONARY_QUALIFICATION || !inEngineProcess() ||
                original.isNullOrBlank() || replacement.isNullOrBlank() || context.isNullOrBlank() ||
                original.length > 96 || replacement.length > 96 || context.length > 500
            ) {
                publish(callback, null)
                return
            }
            runDecision(deadlineElapsedMs, DICTIONARY_EDIT_BUDGET_MS, callback) { files ->
                val packet = DictionaryTokenizer(File(files, QualificationDictionaryAsset.TOKENIZER.filename)).use { tokenizer ->
                    tokenizer.encode(original, replacement, context)
                }
                val scores = DictionaryEditJudge(File(files, QualificationDictionaryAsset.EDIT_MODEL.filename)).logits(packet)
                val probability = 1.0 / (1.0 + exp(scores[0].toDouble() - scores[1].toDouble()))
                probability >= MAC_REFERENCE_THRESHOLD
            }
        }

        override fun checkUse(
            word: String?,
            original: String?,
            rewritten: String?,
            deadlineElapsedMs: Long,
            callback: IDictionaryEditResult?,
        ) {
            if (callback == null) return
            if (!BuildConfig.DICTIONARY_QUALIFICATION || !inEngineProcess() ||
                word.isNullOrBlank() || original.isNullOrBlank() || rewritten.isNullOrBlank() ||
                word.length > 96 || original.length > 500 || rewritten.length > 500 ||
                listOf(word, original, rewritten).any { "<|" in it || '\n' in it || '\r' in it }
            ) {
                publish(callback, null)
                return
            }
            DictionaryStageClock.mark("use_received")
            runDecision(deadlineElapsedMs, DICTIONARY_USE_BUDGET_MS, callback) { files ->
                DictionaryUseJudge.decide(this@DictionaryEngineService, files, word, original, rewritten)
            }
        }

        override fun retireWarm() {
            if (!BuildConfig.DICTIONARY_QUALIFICATION || !inEngineProcess()) return
            runCatching { worker.execute { runCatching { DictionaryUseJudge.retire() } } }
        }

        // #574 warm-up. Runs on the same single worker, so a checkUse that arrives during warm-up waits for it (it
        // would otherwise have to do the same loads itself) and a warm-up never runs during a decision.
        override fun warmUse(callback: IDictionaryEditResult?) {
            if (callback == null) return
            if (!BuildConfig.DICTIONARY_QUALIFICATION || !inEngineProcess()) {
                publish(callback, null)
                return
            }
            try {
                worker.execute {
                    warming.set(true)
                    try {
                        publish(callback, runCatching {
                            DictionaryUseJudge.warm(this@DictionaryEngineService, File(filesDir, QUALIFICATION_FOLDER))
                        }.getOrDefault(false))
                    } finally {
                        warming.set(false)
                    }
                }
            } catch (_: RejectedExecutionException) {
                publish(callback, null)
            }
        }
    }

    private fun runDecision(
        deadlineElapsedMs: Long,
        budgetMs: Long,
        callback: IDictionaryEditResult,
        decide: (File) -> Boolean?,
    ) {
        val remaining = deadlineElapsedMs - SystemClock.elapsedRealtime()
        if (remaining !in 1..budgetMs || !active.compareAndSet(false, true)) {
            publish(callback, null)
            return
        }
        val bound = deadline.arm(remaining, ::stopOwnProcess)
        fun finish(result: Boolean?) {
            if (bound.cancel()) {
                active.set(false)
                publish(callback, result)
            }
        }
        try {
            worker.execute {
                finish(runCatching { decide(File(filesDir, QUALIFICATION_FOLDER)) }.getOrNull())
            }
        } catch (_: RejectedExecutionException) {
            finish(null)
        }
    }

    override fun onCreate() {
        super.onCreate()
        DictionaryStageClock.mark("worker_created")
    }

    override fun onBind(intent: Intent?): IBinder? =
        engine.takeIf { BuildConfig.DICTIONARY_QUALIFICATION && inEngineProcess() }

    override fun onDestroy() {
        worker.shutdownNow()
        // A decision or warm-up still holds native state: end the process so nothing stays loaded.
        if (active.get() || warming.get()) stopOwnProcess()
        runCatching { DictionaryUseJudge.retire() }
        scheduler.shutdownNow()
        super.onDestroy()
    }

    private fun publish(callback: IDictionaryEditResult, approval: Boolean?) {
        runCatching { callback.finished(approval != null, approval == true) }
    }

    private fun inEngineProcess(): Boolean = Application.getProcessName() == "$packageName:dictionary"

    private fun stopOwnProcess() {
        if (inEngineProcess()) Process.killProcess(Process.myPid())
    }

}
