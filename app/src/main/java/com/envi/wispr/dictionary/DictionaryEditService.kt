package com.envi.wispr.dictionary

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import com.envi.wispr.BuildConfig
import com.envi.wispr.process.EngineDeadline
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.exp

// #589: the edit judge loads its model cold on every call (no model stays resident), and on the S26 with ASR and polish
// resident the file cache is gone between edits, so the load alone ran past the original 2 s. Nothing waits on this
// decision; learning switched off cancels it (PasteAccessibilityService.stopDictionaryObservation), and the deadline still
// ends the process. A new take does not: dictating the next sentence is often how a phone fix finishes.
internal const val DICTIONARY_EDIT_BUDGET_MS = 8_000L
/** The Mac judge's threshold: a fix finished by strong evidence (Send, the next dictation, the caret leaving it). */
internal const val MAC_REFERENCE_THRESHOLD = 0.6803221702575684
/** Mac #3101 `weakEvidenceThreshold`: a fix finished by weak evidence (a pause, leaving the field) must score this. */
internal const val WEAK_EVIDENCE_THRESHOLD = 0.95
private const val LEASE_WAIT_MS = 300L
// Least time left for a judge to start on the worker (B6-R9 receipts).
private const val EDIT_WORKER_FLOOR_MS = 500L
private const val END_AFTER_REPLY_MS = 200L

/**
 * #589: the edit judge, alone in `:dictionaryEdit`. Only the edit judge binds it, so when that caller unbinds (a new take,
 * learning off, or its own deadline) this process ends at once, and the later-use checker in `:dictionary` is never
 * delayed by it, nor ended with it. The process ends after every reply, so no model or idle process stays between calls.
 */
class DictionaryEditService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val deadline = EngineDeadline(scheduler)
    private val active = AtomicBoolean(false)
    private val modelLock by lazy { DictionaryModelLock.of(this) }

    private val engine = object : IDictionaryEngine.Stub() {
        override fun judgeEdit(
            original: String?,
            replacement: String?,
            context: String?,
            deadlineElapsedMs: Long,
            callback: IDictionaryEditResult?,
        ) {
            if (callback == null) return
            judge(original, replacement, context, deadlineElapsedMs) { score ->
                publish(callback, score?.let { it >= MAC_REFERENCE_THRESHOLD })
            }
        }

        override fun judgeEditScored(
            original: String?,
            replacement: String?,
            context: String?,
            deadlineElapsedMs: Long,
            callback: IDictionaryEditScore?,
        ) {
            if (callback == null) return
            judge(original, replacement, context, deadlineElapsedMs) { score ->
                runCatching { callback.scored(score != null, score ?: 0.0) }
            }
        }

        /** Scores one edit on the worker; [reply] gets the probability, or null for no decision, then the process ends. */
        private fun judge(
            original: String?,
            replacement: String?,
            context: String?,
            deadlineElapsedMs: Long,
            reply: (Double?) -> Unit,
        ) {
            if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE || !inEditProcess() ||
                original.isNullOrBlank() || replacement.isNullOrBlank() || context.isNullOrBlank() ||
                original.length > 96 || replacement.length > 96 || context.length > 500
            ) {
                finish(reply, null)
                return
            }
            val remaining = deadlineElapsedMs - SystemClock.elapsedRealtime()
            if (remaining !in EDIT_WORKER_FLOOR_MS..DICTIONARY_EDIT_BUDGET_MS || !active.compareAndSet(false, true)) {
                finish(reply, null)
                return
            }
            try {
                worker.execute {
                    val left = deadlineElapsedMs - SystemClock.elapsedRealtime()
                    if (left < EDIT_WORKER_FLOOR_MS) {
                        active.set(false)
                        finish(reply, null)
                        return@execute
                    }
                    val bound = deadline.arm(left, ::stopOwnProcess)
                    val result = runCatching { score(original, replacement, context) }.getOrNull()
                    if (bound.cancel()) {
                        active.set(false)
                        finish(reply, result)
                    }
                }
            } catch (_: RejectedExecutionException) {
                active.set(false)
                finish(reply, null)
            }
        }

        // Every later-use and cache call belongs to `:dictionary` (DictionaryEngineService); here they abstain.
        override fun checkUse(word: String?, original: String?, rewritten: String?, deadlineElapsedMs: Long, callback: IDictionaryEditResult?) { callback?.let { publish(it, null) } }
        override fun warmUse(callback: IDictionaryEditResult?) { callback?.let { publish(it, null) } }
        override fun retireWarm() = Unit
        override fun prepareUse(route: String?, callback: IDictionaryEditResult?) { callback?.let { publish(it, null) } }
        override fun warmUseFor(route: String?, key: String?, callback: IDictionaryEditResult?) { callback?.let { publish(it, null) } }
        override fun checkUseFor(route: String?, key: String?, word: String?, original: String?, rewritten: String?, deadlineElapsedMs: Long, callback: IDictionaryEditResult?) { callback?.let { publish(it, null) } }
        override fun retireWarmFor(route: String?, key: String?) = Unit
        override fun abortPrepare() = Unit
        override fun prepareUseGated(route: String?, gate: IDictionaryPrepareGate?, callback: IDictionaryEditResult?) { callback?.let { publish(it, null) } }
    }

    /** The judge's probability that the edit is a vocabulary correction, or null when the model lease is not free. */
    private fun score(original: String, replacement: String, context: String): Double? {
        val lease = modelLock.shared(LEASE_WAIT_MS) ?: return null
        try {
            val packet = DictionaryTokenizer(DictionaryFiles.tokenizer(this)).use { it.encode(original, replacement, context) }
            val scores = DictionaryEditJudge(DictionaryFiles.editModel(this)).logits(packet)
            val probability = 1.0 / (1.0 + exp(scores[0].toDouble() - scores[1].toDouble()))
            return probability
        } finally { lease.release() }
    }

    override fun onBind(intent: Intent?): IBinder? =
        engine.takeIf { BuildConfig.DICTIONARY_LEARNING_AVAILABLE && inEditProcess() }

    override fun onDestroy() {
        // This process holds nothing but the judge: it always ends with its service (a running judge with it), so its
        // death is the end signal even when this teardown cancels the pending exit after a reply.
        stopOwnProcess()
        worker.shutdownNow()
        scheduler.shutdownNow()
        super.onDestroy()
    }

    private fun publish(callback: IDictionaryEditResult, approval: Boolean?) {
        runCatching { callback.finished(approval != null, approval == true) }
    }

    /**
     * Publishes, then ends this process shortly after unless another judge is running: the process's death is the one
     * signal the app reads to know no judge is loading (EditJudgeLiveness), whatever the reply was. The pause lets the
     * reply reach the app before the death notice does.
     */
    private fun finish(reply: (Double?) -> Unit, score: Double?) {
        runCatching { reply(score) }
        runCatching {
            scheduler.schedule({ if (!active.get()) stopOwnProcess() }, END_AFTER_REPLY_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    private fun inEditProcess(): Boolean = Application.getProcessName() == "$packageName:dictionaryEdit"

    private fun stopOwnProcess() {
        if (inEditProcess()) Process.killProcess(Process.myPid())
    }
}
