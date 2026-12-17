package com.envi.wispr.asr

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.RemoteException
import android.os.SystemClock
import com.envi.wispr.debug.DebugLogger
import com.envi.wispr.debug.TakeLog
import com.envi.wispr.audio.PcmAudio
import com.envi.wispr.audio.RecordingLimits
import com.envi.wispr.models.LegacyModelSweep
import com.envi.wispr.models.ModelManifest
import com.envi.wispr.models.ModelDescriptor
import com.envi.wispr.models.ModelStorage
import com.envi.wispr.recovery.RecoveryAudioStore
import com.envi.wispr.recovery.RecoveryClaimRelease
import com.envi.wispr.recovery.RecoveryContextDigest
import com.envi.wispr.recovery.RecoveryModelIdentity
import com.envi.wispr.recovery.RecoveryRecordIdentity
import com.envi.wispr.recovery.RecoveryRecordRef
import com.envi.wispr.recovery.RecoveryReplayRef
import com.envi.wispr.recovery.RecoveryResult
import com.envi.wispr.recovery.RecoveryResultCodec
import com.envi.wispr.recovery.RecoveryStoreResult
import com.envi.wispr.recovery.RecoveryStoreException
import com.envi.wispr.recovery.RecoveryStoreFailure
import com.envi.wispr.process.EngineDeadline
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.UUID

/**
 * ASR service running in a separate process (:asr).
 *
 * Accepts audio via file path (not byte array) to avoid AIDL size limits.
 * Runs one [SpeechEngine] at a time: Parakeet Ultra (#458, #374) by default, or Cohere Small when the user chose it (#644).
 * Returns raw text so the isolated polish service can run S1-mini or a safe fallback.
 */
class AsrService : Service() {
    internal enum class WorkKind { FOREGROUND, RECOVERY }
    private class LoadedRecognizer(
        val engine: SpeechEngine, val recognizer: SpeechRecognizer, val model: RecoveryModelIdentity,
        private val loadMs: Long, private val switched: Boolean,
    ) {
        private var served = false // Native worker only.

        /** This request's facts. [chosen] is null on the older requests, which name no engine and so have no fallback; [refused] is why it could not run. */
        fun serve(chosen: SpeechEngine?, refused: SpeechRunFacts.Fallback?): SpeechRunFacts {
            val first = !served
            served = true
            return SpeechRunFacts(
                modelId = engine.descriptor.id,
                start = when { !first -> SpeechRunFacts.Start.WARM; switched -> SpeechRunFacts.Start.SWITCHED; else -> SpeechRunFacts.Start.COLD },
                fallback = refused.takeIf { chosen != null && chosen != engine },
                loadMs = loadMs.takeIf { first },
            )
        }
    }
    internal sealed class ResultRoute {
        internal data object Ordinary : ResultRoute()
        /** An ordinary take that named its engine and hears what ran (#644). */
        internal data class Engine(val facts: SpeechRunFacts) : ResultRoute()
        internal data class Recovery(val replay: RecoveryReplayRef, val first: Long, val count: Long, val completed: Boolean) : ResultRoute()
    }

    companion object {
        private const val TAG = "AsrService"

        /** The bind Intent's engine, a head start only: the request decides (#644). */
        internal const val EXTRA_ENGINE = "com.envi.wispr.asr.ENGINE"
        private val processResources by lazy { ProcessResources() }

        /**
         * Hands the text over; [onDelivered] runs only when a callback existed and did not throw. The legacy model
         * sweep (#374) hangs off it, so a phone never loses the old model for a result nobody received.
         */
        internal fun deliverResult(callback: IAsrCallback?, text: String, facts: SpeechRunFacts? = null, onDelivered: () -> Unit, onThrew: (Throwable) -> Unit) {
            if (callback == null) return
            runCatching {
                if (facts == null) callback.onResult(text)
                else callback.onEngineResult(text, facts.modelId.orEmpty(), facts.start?.wire.orEmpty(), facts.fallback?.wire.orEmpty(),
                    facts.loadMs ?: -1, facts.decodeMs ?: -1, facts.repeatStops ?: 0, facts.limitHits ?: 0)
            }.onSuccess { onDelivered() }.onFailure(onThrew)
        }

        /** The take id a take-less legacy byte-array request carries in the local log (#378). */
        private const val LEGACY_TAKE = "untracked"

        /**
         * The refusal the user reads if a file somehow arrives longer than the cap.
         *
         * Built from the limit rather than written out, because the two used to be separate: the number
         * in the sentence was 120 while the capture process was free to be changed to anything else.
         */
        private val OVER_LIMIT_MESSAGE =
            "This recording is longer than the ${RecordingLimits.MAX_DURATION_MINUTES} minute limit."
    }

    /** Process-owned scheduling/control only; every model remains owned by its service instance. */
    private class ProcessResources {
        private val worker = Executors.newSingleThreadExecutor {
            Thread(it, "AsrTranscriptionThread").apply { isDaemon = true }
        }
        val control = Executors.newSingleThreadExecutor {
            Thread(it, "AsrNativeControl").apply { isDaemon = true }
        }
        private val scheduler = ScheduledThreadPoolExecutor(1) {
            Thread(it, "AsrWatchdog").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
        val watchdog = AsrWatchdog(EngineDeadline(scheduler)) { why ->
            DebugLogger.warn(TAG, "Ending the speech process: $why")
            android.os.Process.killProcess(android.os.Process.myPid())
        }
        val lane = RecognizerLane(worker, watchdog)
        val requests = AtomicLong()
        private val admission = Any()
        private var foreground = 0
        private val recoveries = mutableSetOf<Enrollment>()

        internal inner class Enrollment(val kind: WorkKind) {
            private val revoked = AtomicBoolean()
            private val request = AtomicReference<AsrRequest?>()
            private var retired = false // admission lock
            val allowed: Boolean get() = !revoked.get()
            fun markRevoked() { revoked.set(true) }
            fun cancelRevoked() { if (revoked.get()) request.get()?.cancel() }
            fun attach(value: AsrRequest) { request.set(value); cancelRevoked() }
            fun retire() {
                synchronized(admission) {
                    if (!retired) {
                        retired = true
                        when (kind) {
                            WorkKind.FOREGROUND -> { check(foreground > 0); foreground-- }
                            WorkKind.RECOVERY -> recoveries.remove(this)
                        }
                    }
                }
            }
        }

        fun enroll(kind: WorkKind): Enrollment {
            val revoked: List<Enrollment>
            val entry: Enrollment
            synchronized(admission) {
                entry = Enrollment(kind)
                when (kind) {
                    WorkKind.FOREGROUND -> {
                        foreground++
                        revoked = recoveries.toList()
                        revoked.forEach { it.markRevoked() }
                    }
                    WorkKind.RECOVERY -> {
                        revoked = emptyList()
                        if (foreground > 0 || watchdog.wedged) entry.markRevoked() else recoveries += entry
                    }
                }
            }
            // No callback, request lock, native control or cleanup under process admission.
            revoked.forEach { it.cancelRevoked() }
            return entry
        }
    }
    private val resources = processResources
    private val watchdog = resources.watchdog
    private val owner = RecognizerOwner<LoadedRecognizer>(
        resources.lane, watchdog, resources.control,
        free = { loaded ->
            loaded.recognizer.close()
            lastFreed = loaded.engine
            DebugLogger.log(TAG, "Speech engine closed")
        },
        discarded = { DebugLogger.log(TAG, "ASR answer discarded: the service closed during the decode") },
        releaseBoundMs = AsrBounds.RELEASE_BOUND_MS,
    )

    /** Native worker only. Engines that could not run in this process; a delivered model always starts a fresh one (`ModelSwap`). */
    private val unusable = HashMap<SpeechEngine, SpeechRunFacts.Fallback>()
    private var lastFreed: SpeechEngine? = null
    /** Why each engine could not open the last time neither could; empty once one opens. */
    private var lastRefused: Map<SpeechEngine, SpeechRunFacts.Fallback> = emptyMap()

    /** What [chosen] needs open: itself, or whichever engine is already open while [chosen] cannot run, so a download never reloads it. */
    private fun demand(chosen: SpeechEngine) = RecognizerOwner.Loader<LoadedRecognizer>(
        AsrBounds.LOAD_BOUND_MS, fits = { it.engine == chosen || !canRun(chosen) },
    ) { openEngine(chosen) }

    /** Native worker only, asked before the open model is given up. */
    private fun canRun(engine: SpeechEngine): Boolean {
        if (engine in unusable) return false
        val descriptor = ModelStorage.usable(this, engine.descriptor)
        if (descriptor == null) unusable[engine] = SpeechRunFacts.Fallback.NOT_INSTALLED else verified = engine to descriptor
        return descriptor != null
    }

    /** Native worker only. What [canRun] just verified, so the open that follows does not read every file again. */
    private var verified: Pair<SpeechEngine, ModelDescriptor>? = null

    private val entriesLock = Any()
    private val entries = mutableSetOf<Entry>()

    /** Preparing requests retain their cleanup obligation until linkToDeath really returns. */
    private inner class Entry(val takeId: String, val callback: IAsrCallback?, kind: WorkKind = WorkKind.FOREGROUND) {
        val enrollment = resources.enroll(kind)
        var recoveryInput: RecoveryAudioStore.ReplayInputLease? = null
        val callbackBinder: IBinder? = callback?.asBinder()
        private val identity = resources.requests.incrementAndGet()
        private val callbackIdentity = System.identityHashCode(callbackBinder)
        private var linked = false
        private val death = IBinder.DeathRecipient {
            request.cancel()
            AsrDiagnostics.callbackDied(owner.generationIdentity, identity, takeId, callbackIdentity)
        }
        val request: AsrRequest = owner.request(
            cleanup = {
                try {
                    closeAsrNative(listOf(
                        AutoCloseable {
                            val input = recoveryInput
                            recoveryInput = null
                            if (input != null && input.closeOnWorker() != RecoveryClaimRelease.RELEASED) {
                                throw RecoveryStoreException(RecoveryStoreFailure.OWNERSHIP_UNCERTAIN)
                            }
                        },
                        AutoCloseable { if (linked) callbackBinder?.unlinkToDeath(death, 0); Unit },
                    ))
                }
                finally { synchronized(entriesLock) { entries.remove(this) } }
            },
            retired = {
                try { AsrDiagnostics.retired(owner.generationIdentity, identity, takeId, callbackIdentity, it, request.cancellation.isCancelled) }
                finally { enrollment.retire() }
            },
            controlFailed = { DebugLogger.warn(TAG, "Speech cancellation control failed: ${it.javaClass.simpleName}") },
        ).also(enrollment::attach)
        fun register() {
            synchronized(entriesLock) { entries += this }
            AsrDiagnostics.registered(owner.generationIdentity, identity, takeId, callbackIdentity)
            try {
                if (callbackBinder != null) {
                    try { callbackBinder.linkToDeath(death, 0); linked = true }
                    catch (_: RemoteException) { request.cancel() }
                }
            } catch (failure: Throwable) {
                watchdog.poison("Speech callback registration")
                request.cancel()
                throw failure
            } finally { request.registrationComplete() }
        }
        fun active() = AsrDiagnostics.active(owner.generationIdentity, identity, takeId, callbackIdentity)
        fun observer(): AsrObserver = AsrDiagnostics.observer(owner.generationIdentity, identity, takeId, callbackIdentity)
    }

    /**
     * How a request wants to hear about a failure. The legacy transactions answer `onError` with the
     * sentences they always sent, so the separately installed instrumentation client keeps working; the
     * versioned request answers `onFailure` with a closed code (issue #176). One decode path, two adapters.
     */
    private fun interface FailureReporter {
        fun report(reason: AsrFailureReason, detail: String)
    }

    private fun legacyReporter(callback: IAsrCallback?) = FailureReporter { reason, detail ->
        // The exact strings the legacy callback has always carried, chosen by reason, not by exception.
        val sentence = when (reason) {
            AsrFailureReason.AUDIO_MISSING -> detail
            AsrFailureReason.OVER_LIMIT -> OVER_LIMIT_MESSAGE
            AsrFailureReason.AUDIO_UNREADABLE -> detail.ifBlank { "Unable to read audio" }
            AsrFailureReason.MODEL_NOT_LOADED -> "ASR model not loaded"
            AsrFailureReason.DECODE_FAILED -> detail.ifBlank { "Unknown transcription error" }
            AsrFailureReason.UNKNOWN -> "Unknown transcription error"
        }
        runCatching { callback?.onError(sentence) }
            .onFailure { DebugLogger.warn(TAG, "Legacy failure callback threw: ${it.javaClass.simpleName}") }
    }

    private fun typedReporter(callback: IAsrCallback?) = FailureReporter { reason, detail ->
        // `detail` stays on the phone: the client logs it and never forwards it (IAsrCallback.aidl).
        runCatching { callback?.onFailure(reason.code, detail) }
            .onFailure { DebugLogger.warn(TAG, "Typed failure callback threw: ${it.javaClass.simpleName}") }
    }

    /** [typedReporter] plus what ran. [facts] is set on the worker before anything can fail there. */
    private class EngineReporter(private val callback: IAsrCallback?) : FailureReporter {
        @Volatile var facts = SpeechRunFacts.NONE
        override fun report(reason: AsrFailureReason, detail: String) {
            val ran = facts
            runCatching {
                callback?.onEngineFailure(reason.code, detail, ran.modelId.orEmpty(), ran.start?.wire.orEmpty(), ran.fallback?.wire.orEmpty(), ran.loadMs ?: -1)
            }.onFailure { DebugLogger.warn(TAG, "Engine failure callback threw: ${it.javaClass.simpleName}") }
        }
    }

    private val binder = object : IAsrService.Stub() {

        /**
         * Transcribe audio from a file path.
         * Preferred method — avoids AIDL 1MB transaction limit.
         */
        override fun transcribeFile(audioFilePath: String, callback: IAsrCallback?) {
            transcribeFromFile(audioFilePath, takeId = "", callback, legacyReporter(callback))
        }

        /** The versioned request: same decode, typed failures, the take's id as request context. */
        override fun transcribeFileForTake(audioFilePath: String, takeId: String?, callback: IAsrCallback?) {
            transcribeFromFile(audioFilePath, takeId.orEmpty(), callback, typedReporter(callback))
        }

        override fun transcribeFileWithEngine(audioFilePath: String, takeId: String?, engineId: String?, callback: IAsrCallback?) {
            transcribeFromFile(audioFilePath, takeId.orEmpty(), callback, EngineReporter(callback), SpeechEngine.of(engineId))
        }

        /**
         * Legacy method — kept for backward compatibility.
         * Will hit AIDL transaction limit for recordings >~30s.
         */
        override fun transcribe(audioData: ByteArray, callback: IAsrCallback?) {
            DebugLogger.warn(TAG, "Legacy transcribe(ByteArray) called — prefer transcribeFile()")
            val durationSec = PcmAudio.durationSeconds(audioData.size.toLong())
            val failure = legacyReporter(callback)
            val entry = Entry("", callback).also { it.register() }
            owner.use(transcriptionBoundMs(audioData.size.toLong()), entry.request) { rec ->
                entry.active()
                doTranscribe(rec, audioData, durationSec, callback, failure, TakeLog(LEGACY_TAKE, TAG), entry.request, entry.observer())
            }
        }

        override fun isReady(): Boolean = owner.isReady && !watchdog.wedged

        override fun cancelTranscription(takeId: String?, callback: IAsrCallback?) {
            val binder = callback?.asBinder() ?: return
            val matching = synchronized(entriesLock) {
                entries.filter { it.takeId == takeId.orEmpty() && it.callbackBinder === binder }
            }
            matching.forEach { it.request.cancel() }
        }

        override fun transcribeRecovery(takeId: String?, storeId: String?, slot: Int, generation: Long, attempt: String?, contextDigest: ByteArray?, callback: IAsrCallback?) =
            recover(takeId, storeId, slot, generation, attempt, contextDigest, null, callback)

        override fun transcribeRecoveryWithEngine(takeId: String?, storeId: String?, slot: Int, generation: Long, attempt: String?, contextDigest: ByteArray?, engineId: String?, callback: IAsrCallback?) =
            recover(takeId, storeId, slot, generation, attempt, contextDigest, SpeechEngine.of(engineId), callback)

        private fun recover(takeId: String?, storeId: String?, slot: Int, generation: Long, attempt: String?, contextDigest: ByteArray?, chosen: SpeechEngine?, callback: IAsrCallback?) {
            val failure = typedReporter(callback)
            val replay = runCatching {
                fun uuid(value: String?): UUID {
                    require(value?.length == 36)
                    return UUID.fromString(value).also { require(it.toString() == value) }
                }
                require(slot in 0..1 && generation > 0L)
                RecoveryReplayRef(RecoveryRecordRef(uuid(storeId), slot,
                    RecoveryRecordIdentity(uuid(takeId), generation, RecoveryContextDigest.of(requireNotNull(contextDigest)))), uuid(attempt))
            }.getOrNull()
            if (replay == null) {
                failure.report(AsrFailureReason.AUDIO_UNREADABLE, "protected_recovery_unavailable")
                return
            }
            this@AsrService.transcribeRecovery(replay, callback, failure, chosen)
        }
    }

    private fun transcribeRecovery(replay: RecoveryReplayRef, callback: IAsrCallback?, failure: FailureReporter, chosen: SpeechEngine?) {
        val takeId = replay.record.identity.takeId.toString()
        val entry = Entry(takeId, callback, WorkKind.RECOVERY).also { it.register() }
        owner.use(transcriptionBoundMs(RecordingLimits.MAX_AUDIO_BYTES), entry.request, allowed = { entry.enrollment.allowed }, demand = chosen?.let(::demand)) work@{ rec ->
            entry.active()
            entry.request.check()
            if (!entry.enrollment.allowed) throw AsrCancelled()
            // Before the one-time audio is consumed: with no engine there is nothing to spend it on.
            if (rec == null) return@work { failure.report(AsrFailureReason.MODEL_NOT_LOADED, "") }
            try {
                val input = when (val answer = RecoveryAudioStore(applicationContext).consumeReplayOnWorker(replay)) {
                    is RecoveryStoreResult.Ready -> answer.value
                    RecoveryStoreResult.Busy, is RecoveryStoreResult.Unavailable ->
                        return@work { failure.report(AsrFailureReason.AUDIO_UNREADABLE, "protected_recovery_unavailable") }
                }
                entry.recoveryInput = input
                input.readPrefixOnWorker { entry.request.check() }.use { prefix ->
                    if (prefix.byteCount == 0) return@work { failure.report(AsrFailureReason.AUDIO_UNREADABLE, "protected_recovery_unavailable") }
                    if (!entry.request.tighten(transcriptionBoundMs(prefix.byteCount.toLong()))) return@work { }
                    doTranscribe(rec, prefix.pcm, PcmAudio.durationSeconds(prefix.byteCount.toLong()), callback, failure,
                        TakeLog(takeId, TAG), entry.request, entry.observer(), prefix.byteCount,
                        ResultRoute.Recovery(replay, prefix.firstSample, prefix.sampleCount.toLong(), prefix.completedCapture))
                }
            } catch (cancelled: AsrCancelled) {
                throw cancelled
            } catch (cleanup: AsrCleanupFailure) {
                throw cleanup
            } catch (_: Exception) {
                { failure.report(AsrFailureReason.AUDIO_UNREADABLE, "protected_recovery_unavailable") }
            }
        }
    }

    private fun transcribeFromFile(audioFilePath: String, takeId: String, callback: IAsrCallback?, failure: FailureReporter, chosen: SpeechEngine? = null) {
        // This process's start of the take (#378): the take id travels to the local log as a field.
        val log = TakeLog(takeId, TAG).also { it.startPipeline() }
        val entry = Entry(takeId, callback).also { it.register() }
        owner.use(transcriptionBoundMs(RecordingLimits.MAX_AUDIO_BYTES), entry.request, demand = chosen?.let(::demand)) { rec ->
            entry.active()
            val facts = rec?.serve(chosen, unusable[chosen]) ?: SpeechRunFacts.NONE.copy(fallback = lastRefused[chosen])
            (failure as? EngineReporter)?.facts = facts
            entry.request.check()
            val file = File(audioFilePath)
            if (!file.exists()) {
                log.error("Audio file not found (take=$takeId)")
                return@use { failure.report(AsrFailureReason.AUDIO_MISSING, "Audio file not found: $audioFilePath") }
            }
            // Not an independent limit. `RecordingLimits` owns the number and the capture process
            // stops a take before this can be reached, so arriving here means something upstream is
            // wrong rather than that the user talked for too long.
            // Metadata belongs to the same guarded worker; tighten from its original start, never restart the budget.
            val audioBytes = file.length()
            if (audioBytes > RecordingLimits.MAX_AUDIO_BYTES) {
                log.warn(
                    "Audio file is $audioBytes bytes, over the " +
                        "${RecordingLimits.MAX_AUDIO_BYTES} byte ceiling",
                )
                return@use { failure.report(AsrFailureReason.OVER_LIMIT, OVER_LIMIT_MESSAGE) }
            }
            if (!entry.request.tighten(transcriptionBoundMs(audioBytes))) return@use { }
            entry.request.check()
            // Stream PCM16 windows directly from disk (#117) instead of allocating full ByteArray + FloatArray.
            // Opening, reading, and closing stay under the FILE boundary (G1 D4), never reported as a decoder error.
            val durationSec = PcmAudio.durationSeconds(audioBytes)
            val sampleCount = (audioBytes / PcmAudio.BYTES_PER_SAMPLE).toInt()
            try {
                java.io.RandomAccessFile(file, "r").use { raf ->
                    log.log("Streaming $audioBytes bytes (${String.format("%.1f", durationSec)}s) for take $takeId")
                    log.mark("asr_file_read")
                    entry.request.check()
                    val source = PcmFileSampleSource(raf, sampleCount) { entry.request.check() }
                    doTranscribeSource(rec, source, audioBytes, durationSec, callback, failure, log, entry.request, entry.observer(),
                        if (chosen == null) ResultRoute.Ordinary else ResultRoute.Engine(facts))
                }
            } catch (cancelled: AsrCancelled) {
                throw cancelled
            } catch (cleanup: AsrCleanupFailure) {
                throw cleanup
            } catch (io: java.io.IOException) {
                log.error("Failed to read audio file", io)
                return@use { failure.report(AsrFailureReason.AUDIO_UNREADABLE, io.javaClass.simpleName) }
            } catch (e: Exception) {
                log.error("Failed to open audio file", e)
                return@use { failure.report(AsrFailureReason.AUDIO_UNREADABLE, e.javaClass.simpleName) }
            }
        }
    }

    /** One task's bound: maximum before metadata, then exact remaining time from the SAME task start. */
    private fun transcriptionBoundMs(audioBytes: Long): Long =
        AsrBounds.requestBoundMs((PcmAudio.durationSeconds(audioBytes) * 1000f).toLong()) + AsrBounds.DECODE_GRACE_MS

    /**
     * Decodes on the worker and RETURNS the answer's delivery rather than making it, so the owner can
     * discard an answer that finished after the service closed (#212). Every path returns exactly one.
     */
    private fun doTranscribe(
        rec: LoadedRecognizer?,
        audioData: ByteArray,
        durationSec: Float,
        callback: IAsrCallback?,
        failure: FailureReporter,
        log: TakeLog,
        request: AsrRequest,
        observer: AsrObserver,
        validBytes: Int = audioData.size,
        route: ResultRoute = ResultRoute.Ordinary,
    ): () -> Unit {
        if (rec == null) {
            log.log("Transcribing $validBytes bytes (${String.format("%.1f", durationSec)}s) (PID: ${android.os.Process.myPid()})")
            log.error("Recognizer not initialized")
            return { failure.report(AsrFailureReason.MODEL_NOT_LOADED, "") }
        }
        val samples = try {
            request.check()
            PcmAudio.toFloatSamples(audioData, validBytes) { request.check() }
        } catch (cancelled: AsrCancelled) {
            throw cancelled
        } catch (cleanup: AsrCleanupFailure) {
            throw cleanup
        } catch (e: Exception) {
            if (route == ResultRoute.Ordinary) log.error("Transcription failed", e)
            else log.warn("Protected speech decode failed")
            val detail = if (route == ResultRoute.Ordinary) e.javaClass.simpleName else "protected_recovery_unavailable"
            return { failure.report(AsrFailureReason.DECODE_FAILED, detail) }
        }
        return doTranscribeSource(
            rec,
            ArraySampleSource(samples),
            validBytes.toLong(),
            durationSec,
            callback,
            failure,
            log,
            request,
            observer,
            route,
        )
    }

    private fun doTranscribeSource(
        rec: LoadedRecognizer?,
        source: FloatSampleSource,
        validBytes: Long,
        durationSec: Float,
        callback: IAsrCallback?,
        failure: FailureReporter,
        log: TakeLog,
        request: AsrRequest,
        observer: AsrObserver,
        route: ResultRoute = ResultRoute.Ordinary,
    ): () -> Unit {
        log.log("Transcribing $validBytes bytes (${String.format("%.1f", durationSec)}s) (PID: ${android.os.Process.myPid()})")

        if (rec == null) {
            log.error("Recognizer not initialized")
            return { failure.report(AsrFailureReason.MODEL_NOT_LOADED, "") }
        }

        // The decode is its own boundary (G1 D4): only the recogniser's own work is inside this try, so
        // a throwing DELIVERY below can never be reported as a decode failure or produce a second callback.
        var facts = (route as? ResultRoute.Engine)?.facts
        val rawText = try {
            request.check()
            log.mark("pcm_to_float")

            val t0 = SystemClock.elapsedRealtime()

            val result = rec.recognizer.transcribe(source, request.cancellation, observer)

            val decodeMs = SystemClock.elapsedRealtime() - t0
            val text = result.text.trim()
            val rtf = if (durationSec > 0) decodeMs / (durationSec * 1000) else 0f

            log.mark("asr_decode")
            // Transcript text is user content and never enters logcat: logcat keeps only the aggregate. The
            // ordinary words go to the local log file alone, and only while Detailed log is on (#378).
            // Recovery never invokes the word-bearing logger or evaluates its lazy content supplier.
            log.log("Decode: ${decodeMs}ms, RTF=${String.format("%.2f", rtf)}, textChars=${text.length}, windows=${result.windows}, repairs=${result.repairs}, repeatStops=${result.repeatStops}, limitHits=${result.limitHits}, engine=${rec.engine.id}")
            facts = facts?.copy(decodeMs = decodeMs, repeatStops = result.repeatStops, limitHits = result.limitHits)
            if (route !is ResultRoute.Recovery) log.words("raw_speech") { text }
            text
        } catch (cancelled: AsrCancelled) {
            throw cancelled
        } catch (cleanup: AsrCleanupFailure) {
            throw cleanup
        } catch (io: java.io.IOException) {
            if (route !is ResultRoute.Recovery) {
                log.error("Failed to read audio file", io)
                return { failure.report(AsrFailureReason.AUDIO_UNREADABLE, io.javaClass.simpleName) }
            }
            log.warn("Protected speech decode failed")
            return { failure.report(AsrFailureReason.DECODE_FAILED, "protected_recovery_unavailable") }
        } catch (e: Exception) {
            if (route !is ResultRoute.Recovery) log.error("Transcription failed", e)
            else log.warn("Protected speech decode failed")
            val detail = if (route !is ResultRoute.Recovery) e.javaClass.simpleName else "protected_recovery_unavailable"
            return { failure.report(AsrFailureReason.DECODE_FAILED, detail) }
        }

        val resultText = try {
            when (route) {
                ResultRoute.Ordinary, is ResultRoute.Engine -> rawText
                is ResultRoute.Recovery -> RecoveryResultCodec.encode(RecoveryResult(
                    route.replay, route.first, route.count, route.completed, rec.model, rawText,
                ))
            }
        } catch (_: Exception) {
            return { failure.report(AsrFailureReason.DECODE_FAILED, "protected_recovery_unavailable") }
        }
        log.log(DebugLogger.pipelineSummary())
        val ran = facts
        return {
            deliverResult(callback, resultText, ran, onDelivered = {
                request.check()
                if (route !is ResultRoute.Recovery) sweepLegacyModelOnce(rec.engine)
                request.check()
            }) {
                log.warn("Result delivery threw: ${it.javaClass.simpleName}; not reported as a decode failure")
            }
        }
    }

    /** Set once this process has swept the model the engine swap replaced (#374). */
    private var legacySwept = false

    /**
     * After the first successful decode on the new engine, remove the sherpa-onnx model it replaced (#374), so a
     * phone is never left with neither. Runs on the worker, after the result was handed over; never throws.
     */
    private fun sweepLegacyModelOnce(engine: SpeechEngine) {
        // Only Parakeet's own result proves the model that replaced the old one works here.
        if (legacySwept || engine != SpeechEngine.PARAKEET) return
        legacySwept = true
        val removed = LegacyModelSweep.sweep(ModelStorage.root(this))
        if (removed > 0) DebugLogger.log(TAG, "Removed the replaced speech model: $removed bytes")
    }

    /**
     * Runs once per service instance. Receipt verification and native model loading are off the service main thread. A failed open is
     * retried by the next request through the same opener (#562, RecognizerOwner.load), never left for the process.
     */
    override fun onBind(intent: Intent?): IBinder {
        owner.load(demand(SpeechEngine.of(intent?.getStringExtra(EXTRA_ENGINE))))
        return binder
    }

    override fun onCreate() {
        super.onCreate()
        DebugLogger.log(TAG, "AsrService created (PID: ${android.os.Process.myPid()})")
    }

    override fun onDestroy() {
        // Borrowed process resources survive this instance; actual retirement gates the next generation's LOAD.
        owner.close { AsrDiagnostics.ownerRetired(owner.generationIdentity) }
        super.onDestroy()
        DebugLogger.log(TAG, "AsrService destroyed; recognizer release queued")
    }

    /**
     * Opens [chosen], or the other engine when [chosen] is not installed or will not open. Null when neither can run; then nothing is
     * remembered, so the next request looks again (#562).
     */
    private fun openEngine(chosen: SpeechEngine): LoadedRecognizer? {
        val switched = lastFreed != null
        lastFreed = null
        val failed = HashMap<SpeechEngine, SpeechRunFacts.Fallback>()
        for (engine in listOf(chosen) + SpeechEngine.entries.filter { it != chosen }) {
            val opened = open(engine, failed, switched)
            if (opened != null) {
                unusable.putAll(failed)
                lastRefused = emptyMap()
                return opened
            }
        }
        lastRefused = failed
        return null
    }

    private fun open(engine: SpeechEngine, failed: MutableMap<SpeechEngine, SpeechRunFacts.Fallback>, switched: Boolean): LoadedRecognizer? {
        return try {
            val t0 = SystemClock.elapsedRealtime()
            // The current revision or a previous one this engine loads (#108): an update in progress keeps dictating.
            val descriptor = verified?.takeIf { it.first == engine }?.second ?: ModelStorage.usable(this, engine.descriptor)
            verified = null
            if (descriptor == null) {
                DebugLogger.warn(TAG, "${engine.id} model is not verified in app-private storage")
                failed[engine] = SpeechRunFacts.Fallback.NOT_INSTALLED
                return null
            }
            AsrDiagnostics.modelOpening(owner.generationIdentity)
            // Before the open, so a crash inside it names the model too.
            com.envi.wispr.telemetry.Telemetry.speechModel(descriptor.id)
            val directory = ModelStorage.directory(this, descriptor)
            val recognizer = when (engine) {
                SpeechEngine.PARAKEET ->
                    ParakeetEngine.open(directory, assets.open(ParakeetEngine.PREPROCESSOR_ASSET).use { it.readBytes() })
                SpeechEngine.COHERE_SMALL -> CohereEngine.open(directory)
            }
            val loadMs = SystemClock.elapsedRealtime() - t0
            DebugLogger.log(TAG, "Speech engine initialized in ${loadMs}ms (${descriptor.id})")
            LoadedRecognizer(engine, recognizer, RecoveryModelIdentity.loaded(engine, descriptor), loadMs, switched)
        } catch (cleanup: AsrCleanupFailure) {
            throw cleanup
        } catch (e: Throwable) {
            // The class name only: an ONNX Runtime message can quote paths or model internals.
            DebugLogger.warn(TAG, "Failed to initialize ${engine.id}: ${e.javaClass.simpleName}")
            failed[engine] = SpeechRunFacts.Fallback.OPEN_FAILED
            null
        }
    }
}
