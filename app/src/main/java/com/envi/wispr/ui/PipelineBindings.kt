package com.envi.wispr.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.DeadObjectException
import com.envi.wispr.audio.EarbudFacts
import com.envi.wispr.debug.DebugLogger
import com.envi.wispr.models.EngineBindings
import com.envi.wispr.asr.AsrService
import com.envi.wispr.asr.IAsrCallback
import com.envi.wispr.asr.IAsrService
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.asr.SpeechRunFacts
import com.envi.wispr.audio.AudioCaptureService
import com.envi.wispr.audio.IAudioTakeService
import com.envi.wispr.audio.IAudioSpectrumListener
import com.envi.wispr.audio.ITakeListener
import com.envi.wispr.polish.IPolishCallback
import com.envi.wispr.polish.IPolishService
import com.envi.wispr.polish.LocalPolishModel
import com.envi.wispr.polish.PolishOutcome
import com.envi.wispr.polish.PolishPolicy
import com.envi.wispr.polish.PolishService

/**
 * Owns the three binder connections the session needs, `:audio`, `:asr` and `:polish` (#186).
 *
 * Bound through [appContext], the application context, never the Service: the destroyed-session
 * cleanup thread unbinds AFTER `Service.onDestroy` has returned (`DictationSessionCoordinator.destroy`),
 * which Android defines as a dead Service. Binding through the application makes that late unbind legal
 * instead of accidental. This is the one declared deviation from "no behaviour change" in the #186 plan.
 *
 * The connection callbacks arrive on the main thread; each assigns its link BEFORE calling the listener,
 * so a listener that reads the link on the same thread sees it. The listener owns the log line for each
 * event, so the six lines read in the same order they did when the Service owned the connections. The
 * links are `@Volatile` because the owner's worker threads read them after main wrote them.
 */
internal class PipelineBindings(
    private val appContext: Context,
    private val mainHandler: Handler,
    private val log: SessionLog,
    private val postToMain: (Runnable) -> Unit = { mainHandler.post(it) },
    private val bindAudioService: (Context, ServiceConnection) -> Boolean = ::bindTakeAudioService,
) : PipelineController {
    @Volatile override var capture: CaptureLink? = null
        private set

    @Volatile override var speech: SpeechLink? = null
        private set

    @Volatile override var polish: PolishLink? = null
        private set

    private var listener: PipelineController.Listener? = null
    private var audioBound = false
    @Volatile private var bindMemorySaver = false

    private val audioConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            capture = CaptureProxy(IAudioTakeService.Stub.asInterface(binder))
            listener?.onCaptureConnected()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            capture = null
            listener?.onCaptureDisconnected()
        }

        override fun onBindingDied(name: ComponentName?) {
            releaseAudioBinding()
            listener?.onCaptureDisconnected()
        }

        override fun onNullBinding(name: ComponentName?) {
            releaseAudioBinding()
            listener?.onCaptureDisconnected()
        }
    }

    private val asrConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            clearSpeech()
            speech = speechProxy(IAsrService.Stub.asInterface(binder), postToMain)
            listener?.onSpeechConnected()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            clearSpeech()
            listener?.onSpeechDisconnected()
        }

        override fun onBindingDied(name: ComponentName?) {
            releaseSpeechBinding()
            listener?.onSpeechBindingDied()
        }

        override fun onNullBinding(name: ComponentName?) {
            releaseSpeechBinding()
            listener?.onSpeechBindingDied()
        }
    }

    private val polishConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            polish = PolishProxy(
                service = IPolishService.Stub.asInterface(binder),
                post = postToMain,
                onWarmUp = ::warmUpPolishForTake,
            )
            listener?.onPolishConnected()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            polish = null
            listener?.onPolishDisconnected()
        }

        override fun onBindingDied(name: ComponentName?) {
            polish = null
            listener?.onPolishDisconnected()
        }

        override fun onNullBinding(name: ComponentName?) {
            polish = null
            listener?.onPolishDisconnected()
        }
    }

    private fun warmUpPolishForTake(service: IPolishService, policy: PolishPolicy) {
        if (policy is PolishPolicy.LocalS1 && policy.model == LocalPolishModel.EG1_MICRO) {
            val observer = EngineBindings.createColdCacheObserver(polishConnection)
            if (observer != null) {
                val coldStarted = try {
                    service.warmUpAndObserveColdCache(policy, observer)
                } catch (error: Throwable) {
                    EngineBindings.clearColdCacheBuild(polishConnection)
                    throw error
                }
                if (coldStarted) {
                    EngineBindings.armColdCacheBuild(polishConnection, bindMemorySaver)
                } else {
                    EngineBindings.clearColdCacheBuild(polishConnection)
                }
                return
            }
        }
        service.warmUpWithPolicy(policy)
    }

    override fun bind(listener: PipelineController.Listener, engine: SpeechEngine, memorySaver: Boolean): PipelineController.BindOutcome {
        this.listener = listener
        this.bindMemorySaver = memorySaver
        audioBound = bindAudioService(appContext, audioConnection)
        if (!audioBound) {
            // Android asks for unbindService even when bindService returned false so the connection does not leak.
            runCatching { appContext.unbindService(audioConnection) }
            return PipelineController.BindOutcome(PipelineController.BindResult.AUDIO_BIND_FAILED, polishBound = false)
        }

        // Through the engine registry (#108, #711): Memory Saver revokes any cold polish hold and waits for exit off-main.
        val speechDisp = EngineBindings.bindForResult(
            context = appContext,
            engine = EngineBindings.Engine.SPEECH,
            connection = asrConnection,
            flags = Context.BIND_AUTO_CREATE,
            speechEngine = engine,
            revokeColdPolishHold = memorySaver,
            onDeferredBound = {
                this.listener?.onSpeechBindSucceeded()
            },
            onBindFailed = {
                clearSpeech()
                EngineBindings.unbind(polishConnection)
                this.listener?.onSpeechBindFailed()
            },
            onRevoked = {
                clearSpeech()
            },
        )
        if (speechDisp == EngineBindings.BindDisposition.REFUSED) {
            return PipelineController.BindOutcome(PipelineController.BindResult.ASR_BIND_FAILED, polishBound = false)
        }

        var deferredPolishBound = false
        val polishDisp = EngineBindings.bindForResult(
            context = appContext,
            engine = EngineBindings.Engine.POLISH,
            connection = polishConnection,
            flags = Context.BIND_AUTO_CREATE,
            revokeColdPolishHold = false,
            onDeferredBound = { deferredPolishBound = true },
            onBindFailed = {
                polish = null
                this.listener?.onPolishBindFailed()
            },
            onRevoked = {},
        )
        val polishBound = polishDisp == EngineBindings.BindDisposition.BOUND_IMMEDIATE || deferredPolishBound

        val deferred = speechDisp == EngineBindings.BindDisposition.DEFERRED ||
            polishDisp == EngineBindings.BindDisposition.DEFERRED
        if (deferred) {
            if (speechDisp == EngineBindings.BindDisposition.BOUND_IMMEDIATE) {
                postToMain(Runnable { this.listener?.onSpeechBindSucceeded() })
            }
            if (polishDisp == EngineBindings.BindDisposition.REFUSED) {
                postToMain(Runnable { this.listener?.onPolishBindFailed() })
            }
            return PipelineController.BindOutcome(PipelineController.BindResult.DEFERRED, polishBound)
        }
        // A refused polish bind does not stop the take (#234): the owner records it and publishes the
        // deterministic text; unbind skips what never bound.
        return PipelineController.BindOutcome(PipelineController.BindResult.BOUND, polishBound)
    }

    override fun unbind() {
        clearSpeech()
        releaseAudioBinding()
        EngineBindings.unbind(asrConnection)
        EngineBindings.unbind(polishConnection)
        polish = null
    }

    private fun releaseAudioBinding() {
        capture = null
        if (audioBound) {
            audioBound = false
            runCatching { appContext.unbindService(audioConnection) }
        }
    }

    override fun releaseSpeech() {
        releaseSpeechBinding()
    }

    override fun rebindSpeech(engine: SpeechEngine): Boolean {
        releaseSpeechBinding()
        return EngineBindings.bind(
            context = appContext,
            engine = EngineBindings.Engine.SPEECH,
            connection = asrConnection,
            flags = Context.BIND_AUTO_CREATE,
            speechEngine = engine,
            onRevoked = { clearSpeech() },
        )
    }

    private fun releaseSpeechBinding() {
        clearSpeech()
        EngineBindings.unbind(asrConnection)
    }

    private fun clearSpeech() {
        val previous = speech
        speech = null
        previous?.close()
    }

    override fun stopAudioService() {
        runCatching { appContext.stopService(Intent(appContext, AudioCaptureService::class.java)) }
            .onFailure { error -> log.warn("Unable to stop audio capture service: ${error.javaClass.simpleName}") }
    }

    /** Pass-through; a binder exception escapes to the caller's `runCatching`, exactly as the proxy's did. */
    private class CaptureProxy(private val service: IAudioTakeService) : CaptureLink {

        override fun startCaptureForTake(autoStopOnSilence: Boolean, pauseSeconds: Float, inputDevicePick: String, keepEarbudsReady: Boolean, takeId: String): Boolean =
            service.startCaptureForTake(autoStopOnSilence, pauseSeconds, inputDevicePick, keepEarbudsReady, takeId)
        override fun stopCapture() = service.stopCapture()
        override fun listenForSpectrum(listener: SpectrumListener) {
            val stub = object : IAudioSpectrumListener.Stub() {
                override fun onSpectrum(bands: FloatArray?) {
                    listener.onSpectrum(bands ?: FloatArray(0))
                }
            }
            service.registerSpectrumListener(stub)
        }
        override fun finishTake(): Boolean = service.finishTake()
        override fun attachRecovery(ref: com.envi.wispr.recovery.RecoveryRecordRef) =
            service.attachRecoveryForTake(ref.identity.takeId.toString(), ref.storeId.toString(), ref.slot,
                ref.identity.generation, ref.identity.context.copyBytes())

        override fun listenForTake(listener: TakeListener) {
            val stub = object : ITakeListener.Stub() {
                override fun onCaptureClosed(takeId: String?, resourcesClosed: Boolean) = listener.onCaptureClosed(takeId.orEmpty(), resourcesClosed)
                override fun onLive(takeId: String?, forced: Boolean, routeKind: Int, routeReason: Int, liveAfterMs: Long) = listener.onLive(takeId.orEmpty(), forced, routeKind, routeReason, liveAfterMs)
                override fun onTick(takeId: String?, elapsedMs: Long) = listener.onTick(takeId.orEmpty(), elapsedMs)
                override fun onSilenceStatus(takeId: String?, status: Int) = listener.onSilenceStatus(takeId.orEmpty(), status)
                override fun onEarbudFacts(takeId: String?, codes: IntArray?) = listener.onEarbudFacts(takeId.orEmpty(), EarbudFacts.decode(codes ?: IntArray(0)))
                override fun onEnded(takeId: String?, terminalReason: Int, startFailure: Int, audioFilePath: String?, silenceStatus: Int, takePeakAmplitude: Float, effectiveInputDevice: String?) =
                    listener.onEnded(TakeEnding(takeId.orEmpty(), terminalReason, startFailure, audioFilePath?.takeIf { it.isNotEmpty() }, silenceStatus, takePeakAmplitude, effectiveInputDevice.orEmpty()))
            }
            service.registerTakeListener(stub)
        }
    }

    /**
     * Prepare one fresh callback Binder, then submit/cancel that EXACT identity. PreparedSpeechSubmission
     * owns delivery and actual-return obligations; terminal callbacks still post through PostingSpeechListener.
     */
    internal class SpeechProxy(
        private val service: IAsrService,
        private val post: (Runnable) -> Unit,
        drained: () -> Unit,
    ) : SpeechLink {
        /** Preserve the observed constructor as well as the original factory descriptor. */
        constructor(service: IAsrService, post: (Runnable) -> Unit) : this(service, post, {})
        private enum class State { OPEN, CLOSED }
        private val lock = Any()
        private var state = State.OPEN
        private val active = mutableSetOf<PreparedSpeechSubmission>()
        private val port = SpeechCancelPort({ DebugLogger.warn("SpeechProxy", "Speech cancellation control failed: ${it.javaClass.simpleName}") }, drained)

        override fun prepareFileForTake(audioFilePath: String, takeId: String, engine: SpeechEngine, listener: SpeechListener): SpeechSubmission =
            prepareRequest(takeId, listener) { callback -> service.transcribeFileWithEngine(audioFilePath, takeId, engine.id, callback) }

        private fun prepare(audioFilePath: String, takeId: String, listener: SpeechListener): PreparedSpeechSubmission =
            prepareRequest(takeId, listener) { callback -> service.transcribeFileForTake(audioFilePath, takeId, callback) }

        override fun prepareRecovery(replay: com.envi.wispr.recovery.RecoveryReplayRef, engine: SpeechEngine, listener: RecoverySpeechListener): SpeechSubmission {
            val typed = object : SpeechListener {
                override fun onResult(text: String?) {
                    val result = runCatching {
                        com.envi.wispr.recovery.RecoveryResultCodec.decode(requireNotNull(text), replay)
                    }.getOrNull()
                    if (result == null) listener.onUnavailable() else listener.onResult(result)
                }
                override fun onError(message: String?) = listener.onUnavailable()
                override fun onFailure(reason: Int, detail: String?) = listener.onUnavailable()
            }
            val ref = replay.record
            return prepareRequest(ref.identity.takeId.toString(), typed) { callback ->
                service.transcribeRecoveryWithEngine(ref.identity.takeId.toString(), ref.storeId.toString(), ref.slot,
                    ref.identity.generation, replay.attempt.toString(), ref.identity.context.copyBytes(), engine.id, callback)
            }
        }

        private fun prepareRequest(takeId: String, listener: SpeechListener, issue: (IAsrCallback) -> Unit): PreparedSpeechSubmission = synchronized(lock) {
            if (state == State.CLOSED) throw DeadObjectException()
            val registration = port.lease()
            try {
                val tail = port.lease()
                try {
                    lateinit var submission: PreparedSpeechSubmission
                    val callback = object : IAsrCallback.Stub() {
                        override fun onResult(text: String?) = submission.onResult(text)
                        override fun onError(message: String?) = submission.onError(message)
                        override fun onFailure(reason: Int, detail: String?) = submission.onFailure(reason, detail)
                        override fun onEngineResult(text: String?, modelId: String?, start: String?, fallback: String?, loadMs: Long, decodeMs: Long, repeatStops: Int, limitHits: Int) =
                            submission.onEngineResult(text, SpeechRunFacts.of(modelId, start, fallback, loadMs, decodeMs, repeatStops, limitHits))
                        override fun onEngineFailure(reason: Int, detail: String?, modelId: String?, start: String?, fallback: String?, loadMs: Long) =
                            submission.onEngineFailure(reason, detail, SpeechRunFacts.of(modelId, start, fallback, loadMs))
                    }
                    submission = PreparedSpeechSubmission(PostingSpeechListener(post, listener),
                        issue = { issue(callback) },
                        cancelRemote = { service.cancelTranscription(takeId, callback) },
                        port, registration, tail,
                        settled = { synchronized(lock) { active.remove(it) }; Unit })
                    active += submission
                    submission
                } catch (failure: Throwable) { tail.close(); throw failure }
            } catch (failure: Throwable) { registration.close(); throw failure }
        }

        /** Observed v1 ABI, into the SAME core; no new cancellation worker for a normal legacy request. */
        override fun transcribeFileForTake(audioFilePath: String, takeId: String, listener: SpeechListener) {
            val submission = prepare(audioFilePath, takeId, listener)
            try { submission.submit() } finally { submission.releaseUnexposedHandle() }
        }

        override fun close() {
            val pending = synchronized(lock) {
                if (state == State.CLOSED) return
                state = State.CLOSED
                active.toList()
            }
            try { pending.forEach { submission -> runCatching { submission.cancel() }.onFailure(port::report) } }
            finally { port.close() }
        }
    }

    internal companion object {
        private fun bindTakeAudioService(appContext: Context, conn: ServiceConnection): Boolean {
            // The take-sized interface with a fresh identity per bind (#220), so this binding is its own epoch.
            val audioIntent = AudioCaptureService.takeBindIntent(appContext)
            return runCatching {
                appContext.bindService(audioIntent, conn, Context.BIND_AUTO_CREATE)
            }.getOrDefault(false)
        }

        /** The production speech proxy; `androidTest` binds the real `:asr` through it (#253). */
        fun speechProxy(service: IAsrService, post: (Runnable) -> Unit): SpeechLink = SpeechProxy(service, post)
        /** Drain reports local RPC/control return only, never native retirement. */
        fun recoverySpeechProxy(service: IAsrService, post: (Runnable) -> Unit, drained: () -> Unit): SpeechLink =
            SpeechProxy(service, post, drained)
        /** The production cleanup transport, shared with the actual-boundary device test. */
        fun polishProxy(service: IPolishService, post: (Runnable) -> Unit): PolishLink = PolishProxy(service, post)
    }

    /** Same Stub contract as [SpeechProxy], through [PostingPolishListener]. */
    private class PolishProxy(
        private val service: IPolishService,
        private val post: (Runnable) -> Unit,
        private val onWarmUp: (IPolishService, PolishPolicy) -> Unit = { s, p -> s.warmUpWithPolicy(p) },
    ) : PolishLink {
        override fun warmUpWithPolicy(policy: PolishPolicy) = onWarmUp(service, policy)

        override fun polishRequestWithCleanupForTake(
            requestId: Long,
            rawText: String,
            cleanup: com.envi.wispr.cleanup.CleanupOptions,
            policy: PolishPolicy,
            takeId: String,
            listener: PolishListener,
        ) {
            val posting = PostingPolishListener(post, listener)
            service.polishRequestWithCleanupForTake(
                requestId,
                rawText,
                com.envi.wispr.polish.CleanupRequestOptions(cleanup),
                policy,
                takeId,
                object : IPolishCallback.Stub() {
                    override fun onOutcome(outcome: PolishOutcome?) = posting.onOutcome(outcome)
                },
            )
        }

        override fun cancel(requestId: Long) = service.cancel(requestId)
    }
}

/**
 * A speech callback's values, posted to main before the owner's listener sees them (#253): the binder thread
 * only enqueues and returns, the way the capture listener's events already reach the owner (#115). Always a
 * post, never an inline call, even when already on main.
 */
internal class PostingSpeechListener(private val post: (Runnable) -> Unit, private val listener: SpeechListener) : SpeechListener {
    override fun onResult(text: String?) = post(Runnable { listener.onResult(text) })
    override fun onError(message: String?) = post(Runnable { listener.onError(message) })
    override fun onFailure(reason: Int, detail: String?) = post(Runnable { listener.onFailure(reason, detail) })
    override fun onEngineResult(text: String?, facts: SpeechRunFacts) = post(Runnable { listener.onEngineResult(text, facts) })
    override fun onEngineFailure(reason: Int, detail: String?, facts: SpeechRunFacts) = post(Runnable { listener.onEngineFailure(reason, detail, facts) })
}

/** A polish callback's values, posted to main before the owner's listener sees them (#253). */
internal class PostingPolishListener(private val post: (Runnable) -> Unit, private val listener: PolishListener) : PolishListener {
    override fun onOutcome(outcome: PolishOutcome?) = post(Runnable { listener.onOutcome(outcome) })
}
