package com.envi.wispr.audio

import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.AudioRouting
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import com.envi.wispr.debug.DebugLogger
import com.envi.wispr.debug.TakeLog
import com.envi.wispr.telemetry.AppDefect
import com.envi.wispr.telemetry.Telemetry
import com.envi.wispr.recovery.RecoveryAudioWriter
import com.envi.wispr.vad.SilenceStopDetector
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** Audio capture service running in a separate process (:audio). */
class AudioCaptureService : Service() {

    companion object {
        private const val TAG = "AudioCapture"

        /** The take id a take-less start (`startRecording` from the legacy interface) carries in the local log (#378). */
        private const val UNTRACKED_TAKE = "untracked"

        /**
         * The session owner's bind (#220): with this action and a fresh identifier per bind, `onBind` returns
         * a new `IAudioTakeService` for that binding; every other bind gets the legacy `IAudioCaptureService`.
         */
        internal const val ACTION_BIND_TAKE = "com.envi.wispr.audio.BIND_TAKE"

        /**
         * The owner's bind intent (#220): the take action and a fresh identifier every call. Android hands a
         * bind with the same intent identity the cached binder while the service lives (a warm hold keeps it
         * alive), so each binding must carry its own identity to get its own binder and epoch.
         */
        internal fun takeBindIntent(context: Context): Intent = Intent(context, AudioCaptureService::class.java)
            .setAction(ACTION_BIND_TAKE)
            .setIdentifier(UUID.randomUUID().toString())
        private const val SAMPLE_RATE = PcmAudio.SAMPLE_RATE
        private const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT

        internal const val SILENCE_STATUS_DISABLED = 0
        internal const val SILENCE_STATUS_PREPARING = 1
        internal const val SILENCE_STATUS_READY = 2
        internal const val SILENCE_STATUS_UNAVAILABLE = 3

        /**
         * The detector was working and then stopped being available.
         *
         * Diagnostic and SILENT. The recording is still correct, and a message several seconds into one
         * that is going fine is an interruption for nothing. Only [SILENCE_STATUS_UNAVAILABLE], which
         * means auto-stop never became available at all, is worth telling the user about.
         */
        internal const val SILENCE_STATUS_LOST_AFTER_READY = 4
        /**
         * The terminal reasons, re-exported under the names callers already use. `CaptureEnding` owns the
         * values, because they cross a process boundary and must have exactly one definition.
         *
         * [TERMINAL_REASON_SILENCE] is a NORMAL ending in the same class as [TERMINAL_REASON_MANUAL]: a
         * reader that treats it as a failure discards a good transcript. Nothing sets it yet.
         */
        internal const val TERMINAL_REASON_NONE = CaptureEnding.NONE
        internal const val TERMINAL_REASON_MAX_DURATION = CaptureEnding.MAX_DURATION
        internal const val TERMINAL_REASON_MANUAL = CaptureEnding.MANUAL
        internal const val TERMINAL_REASON_ERROR = CaptureEnding.ERROR
        internal const val TERMINAL_REASON_SILENCE = CaptureEnding.SILENCE
        internal const val TERMINAL_REASON_INTERRUPTED_CALL = CaptureEnding.INTERRUPTED_CALL

        /** Why the last start returned false. A start that never began is not a `CaptureEnding`. */
        internal const val START_FAILURE_NONE = 0
        internal const val START_FAILURE_NO_INPUT_DEVICE = 1
        internal const val START_FAILURE_OTHER = 2
        /** The earbuds are connected and Android would only record from the phone; the founder's rule refuses that. */
        internal const val START_FAILURE_EARBUDS = 3
        /** A phone call or ringtone holds the audio path. */
        internal const val START_FAILURE_CALL_ACTIVE = 4

        /** Sustained `isClientSilenced` debounce before treating a silenced capture as interrupted (P0-1). */
        internal const val SILENCED_DEBOUNCE_MS = 500L

        /** Consecutive zero-byte reads from a stalled HAL before failing the capture loop cleanly (P1-4). */
        internal const val MAX_CONSECUTIVE_ZERO_READS = 10

        /** Bounded flush wait in `onDestroy` after `finishOnCaptureClosed` was signalled (CR-P0-2). */
        internal const val RECOVERY_FLUSH_JOIN_MS = 500L

        /**
         * Monotonic epoch incremented BEFORE each production take creates its PCM file on disk so an
         * earlier take's off-lock sweep aborts after `listFiles()` if a newer take opened a file.
         */
        private val productionTakeEpoch = AtomicLong(0L)

        /**
         * Sweeps stale production capture files in [dir] other than [keep], aborting immediately if
         * [currentEpoch] advanced past [expectedEpoch] after `listFiles()` (prevents a delayed sweep
         * from deleting a subsequent take's newly opened PCM file).
         */
        internal fun sweepProductionFiles(
            dir: File,
            keep: String,
            expectedEpoch: Long,
            currentEpoch: () -> Long,
        ): Pair<Int, Int> {
            val entries = dir.listFiles() ?: return 0 to 0
            if (currentEpoch() != expectedEpoch) return 0 to 0
            var removed = 0
            var failed = 0
            entries.forEach { entry ->
                if (entry.name == keep || !CaptureFiles.isSweptAtTakeStart(entry.name)) return@forEach
                if (entry.delete()) removed++ else failed++
            }
            return removed to failed
        }

        /** Full-scale magnitude of signed 16-bit PCM (`abs(Short.MIN_VALUE)` = 32,768). */
        private const val PCM_FULL_SCALE = 32_768f

        internal fun isCallAudioMode(mode: Int): Boolean =
            mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE

        /**
         * Zero-allocation average & peak magnitude calculation for little-endian PCM16, normalised to `0f..1f`
         * against [PCM_FULL_SCALE] (`32_768f`) so `Short.MIN_VALUE` clamps cleanly to `1f`.
         * High 32 bits carry average level bits; low 32 bits carry peak level bits.
         */
        internal fun computePcmLevels(buffer: ByteArray, bytesRead: Int): Long {
            var sum = 0L
            var peak = 0
            var i = 0
            while (i + 1 < bytesRead) {
                val sample = (buffer[i].toInt() and 0xFF) or
                    (buffer[i + 1].toInt() shl 8)
                val magnitude = abs(sample)
                sum += magnitude
                if (magnitude > peak) peak = magnitude
                i += PcmAudio.BYTES_PER_SAMPLE
            }
            val numSamples = bytesRead / PcmAudio.BYTES_PER_SAMPLE
            val average = if (numSamples > 0) {
                ((sum.toFloat() / numSamples) / PCM_FULL_SCALE).coerceAtMost(1f)
            } else 0f
            val peakLevel = (peak.toFloat() / PCM_FULL_SCALE).coerceAtMost(1f)
            return (average.toRawBits().toLong() shl 32) or (peakLevel.toRawBits().toLong() and 0xFFFF_FFFFL)
        }

        internal fun unpackAverageLevel(packed: Long): Float = Float.fromBits((packed ushr 32).toInt())

        internal fun unpackPeakLevel(packed: Long): Float = Float.fromBits(packed.toInt())

        internal fun callInterruptionOutcome(liveVisible: Boolean): Pair<Int, Int?> =
            if (liveVisible) TERMINAL_REASON_INTERRUPTED_CALL to null
            else TERMINAL_REASON_ERROR to START_FAILURE_CALL_ACTIVE

        /** `getLiveState`: what the session owner waits on before it opens the pill. */
        internal const val LIVE_WAITING = 0
        internal const val LIVE_READY = 1
        internal const val LIVE_FORCED = 2

        /**
         * How long a stop request keeps recording before the take closes (#419). Stopping the microphone the
         * instant the user taps drops the last audio still travelling to the app: on the S26 a stop landing at
         * the last sample lost 105 to 133 ms of it (measured 2026-10-04 from kept recordings against the TTS
         * fixtures), which is the last syllable of the final word. Only a stop REQUEST waits; silence, the caps
         * and errors close at once. The window is bounded, so a stalled recorder is still stopped by the
         * fallback in `endTakeLocked`.
         */
        internal const val STOP_GRACE_MS = 250L

        /** The fallback stop lands this long after the grace window, for a read the window cannot end. */
        internal const val STOP_GRACE_FALLBACK_MS = 150L
    }

    /**
     * Capture-thread helper (zero allocation): bounds consecutive zero-byte reads from a dead HAL
     * ([MAX_CONSECUTIVE_ZERO_READS]) and carries a trailing odd byte across reads so 16-bit PCM
     * sample framing stays aligned for the file, detector, spectrum, and recovery writer.
     */
    internal class PcmReadAligner {
        private var consecutiveZeroReads = 0
        private var hasCarry = false
        private var carryByte: Byte = 0

        /** Validates [rawRead], throws on negative or sustained zeros, and returns aligned even bytes in [buffer]. */
        fun accept(buffer: ByteArray, rawRead: Int): Int {
            if (rawRead < 0) throw IOException("AudioRecord.read failed: $rawRead")
            if (rawRead == 0) {
                if (++consecutiveZeroReads >= MAX_CONSECUTIVE_ZERO_READS) {
                    throw IOException("AudioRecord.read returned 0 ten times")
                }
                return 0
            }
            consecutiveZeroReads = 0
            if (!hasCarry) {
                if ((rawRead and 1) == 0) return rawRead
                carryByte = buffer[rawRead - 1]
                hasCarry = true
                return rawRead - 1
            }
            if ((rawRead and 1) != 0) {
                check(rawRead < buffer.size) { "Odd read filled odd-sized PCM buffer" }
                System.arraycopy(buffer, 0, buffer, 1, rawRead)
                buffer[0] = carryByte
                hasCarry = false
                return rawRead + 1
            }
            val nextCarry = buffer[rawRead - 1]
            System.arraycopy(buffer, 0, buffer, 1, rawRead - 1)
            buffer[0] = carryByte
            carryByte = nextCarry
            return rawRead
        }
    }

    /**
     * Debounces `AudioRecordingConfiguration.isClientSilenced` on the route scheduler so transient focus
     * blips (< [delayMs]) do not abort a live dictation while sustained silencing interrupts cleanly.
     */
    internal class SilencedDebounce(
        private val scheduler: RouteScheduler,
        private val delayMs: Long = SILENCED_DEBOUNCE_MS,
        private val onDebounced: () -> Unit,
    ) {
        private var pending: Runnable? = null
        private var fired = false
        private var closed = false

        @Synchronized
        fun onSilencedChanged(silenced: Boolean) {
            if (closed || fired) return
            if (silenced) {
                if (pending != null) return
                val task = object : Runnable {
                    override fun run() {
                        val shouldFire = synchronized(this@SilencedDebounce) {
                            if (closed || fired || pending !== this) false
                            else {
                                pending = null
                                fired = true
                                true
                            }
                        }
                        if (shouldFire) onDebounced()
                    }
                }
                pending = task
                scheduler.postDelayed(task, delayMs)
            } else {
                pending?.let { runCatching { scheduler.removeCallbacks(it) } }
                pending = null
            }
        }

        @Synchronized
        fun cancel() {
            if (closed) return
            closed = true
            pending?.let { runCatching { scheduler.removeCallbacks(it) } }
            pending = null
        }
    }

    /** Every native and file resource for one take has one owner and one lifetime. */
    private class CaptureSession(
        val record: AudioRecord,
        val file: File,
        val output: FileOutputStream,
        val readBuffer: ByteArray,
        val token: Long,
        /** The silence detector's feed for this take; disabled when the user has auto-stop off (#188). */
        val detector: DetectorFeed,
        /** The recorder's live picture for this take (#188). */
        val picture: PicturePublisher,
        /** This take's route: the request, the gate, the listener, the sink watch and the deadline (#188). */
        val route: TakeRoute,
        /** The setting, frozen per take like the pick. */
        val keepEarbudsReady: Boolean,
        /** The owner's per-take UUID, request context only; empty for a legacy start. Forwarded to the detector. */
        val takeId: String,
        /** The take's logger (#378): every take-scoped capture line carries its id to the local log file. */
        val log: TakeLog,
    ) {
        /** True once the first admitted block is on disk: only then does the binder report READY or FORCED. */
        @Volatile var liveVisible: Boolean = false

        /** Capture thread writes; read over the binder and by the routing listener's log line. */
        @Volatile var bytesWritten: Long = 0L

        /** The one owner of how this take ended. First claim wins; see `CaptureEndingClaim`. */
        val endingClaim = CaptureEndingClaim()
        val recovery = AtomicReference<RecoveryAudioWriter?>()

        val stopRequested: Boolean get() = endingClaim.ended

        /** The stretch after a stop request in which the loop reads on and files the tail (#419). */
        val grace = StopGraceWindow()

        /** Capture-thread-only zero-read guard and odd-byte carry across `AudioRecord.read` calls. */
        val pcmAligner = PcmReadAligner()

        /** Delayed fallback stop posted when a manual stop grace window opens; removed on release/destroy. */
        @Volatile var graceFallbackRunnable: Runnable? = null

        /** Mid-take call / silenced watchers, registered after capture starts and removed on release/destroy. */
        @Volatile var silencedDebounce: SilencedDebounce? = null
        @Volatile var recordingCallback: AudioManager.AudioRecordingCallback? = null
        @Volatile var modeListener: AudioManager.OnModeChangedListener? = null
    }

    private val sessionLock = Any()
    @Volatile private var session: CaptureSession? = null
    private val recoveryAttachment by lazy {
        RecoveryCaptureAttachment(applicationContext) { ref, writer ->
            synchronized(sessionLock) {
                val active = session
                !destroyed && active != null && !active.stopRequested &&
                    active.takeId == ref.identity.takeId.toString() && active.recovery.compareAndSet(null, writer)
            }
        }
    }

    /**
     * The most recent take's device record. Kept after the take ends until the next start, so the
     * session owner can read a complete history once at stop, however short the take was.
     */
    @Volatile private var lastEffective: EffectiveDevice? = null
    @Volatile private var lastStartFailure = START_FAILURE_NONE

    /** The warm hold between takes, one owner for the service's lifetime (#188). Built in [onCreate]. */
    private lateinit var warmHoldOwner: WarmHoldOwner

    /** Set first thing in `onDestroy`: no take that ends after this may start a hold (Codex review 1). */
    @Volatile private var destroyed = false

    /**
     * Owns every routing callback and nothing else. A callback carries the session it was registered
     * for and writes nothing once that session's hold is released.
     */
    private lateinit var routeThread: HandlerThread
    private lateinit var routeHandler: Handler
    private val routeScheduler = object : RouteScheduler {
        override fun post(runnable: Runnable) { routeHandler.post(runnable) }
        override fun postDelayed(runnable: Runnable, delayMs: Long) { routeHandler.postDelayed(runnable, delayMs) }
        override fun removeCallbacks(runnable: Runnable) { routeHandler.removeCallbacks(runnable) }
    }
    private val isRecording = AtomicBoolean(false)
    @Volatile private var captureThread: Thread? = null
    @Volatile private var lastAudioFile: File? = null
    @Volatile private var currentAmplitude = 0f
    /** Both listener slots and which binding set each (#220): cleared only by the binding that set it. */
    private val listenerSlots = ListenerSlots()
    /**
     * The one listener the picture is pushed to (#187). Owned by the BINDING, not the take: a
     * registration survives a take's release and goes with the client that set it (unregister, its unbind,
     * or a push that finds it dead, through `clearIfCurrent`, so a late clear can never erase a newer
     * registration). Read by the analyser thread, written by binder threads and the service's main thread
     * under the slots' lock; never touched by the capture thread.
     */
    private val spectrumListener = listenerSlots.slot<IAudioSpectrumListener> { it.asBinder() }
    /**
     * The one registered take-event listener (#115): the binding's slot, like the spectrum listener's, so it
     * is dropped with the binding and never has to be unregistered by an owner tearing down.
     */
    private val takeListener = listenerSlots.slot<ITakeListener> { it.asBinder() }
    private lateinit var takeEvents: TakeEventPublisher
    /**
     * The loudest sample of the current or most recent take, 0..1 of full scale. Written on the capture
     * thread, reset at start, kept after the take ends until the next start (like `lastEffective`), so a
     * reader that asks once at stop gets the whole take. It is what lets an empty transcript be told apart
     * from a quiet room (issue #176). Absent (0 before any take) is "not measured", never "silence".
     */
    @Volatile private var takePeakAmplitude = 0f
    /**
     * The silence detector's status as the MOST RECENT take ended, kept like the peak until the next
     * start, so the owner's one read at stop sees `lost after ready` and not the session-gone default
     * (issue #176; a `null` session read as DISABLED, a plausible value that hid the detector's death).
     */
    @Volatile private var lastSilenceStatus = SILENCE_STATUS_DISABLED
    @Volatile private var terminalReason = TERMINAL_REASON_NONE
    /** Set only after `finishOnCaptureClosed` was signalled, so `onDestroy` can wait boundedly for the daemon flush. */
    @Volatile private var pendingRecoveryFlush: RecoveryAudioWriter? = null
    private val tokens = AtomicLong(0L)

    /**
     * A capture token that only ever increases, INCLUDING across a restart of this process.
     *
     * The detector process refuses anything not newer than the newest it has seen, which is what stops a
     * call from a finished take reaching a live one. A plain counter would break that: if `:audio` dies
     * and comes back it would restart at 1, and every take would then be refused forever. The boot clock
     * is shared between processes, so it keeps the order; the compare-and-set keeps consecutive tokens
     * distinct if the clock has not ticked between two takes.
     */
    private fun nextCaptureToken(): Long {
        while (true) {
            val previous = tokens.get()
            val clock = SystemClock.elapsedRealtimeNanos()
            val next = if (clock > previous) clock else previous + 1L
            check(next > 0L) { "capture token clock overflow" }
            if (tokens.compareAndSet(previous, next)) return next
        }
    }

    /**
     * Ends this process when a recorder was never released (#213): the pending defect first, bounded, then the
     * kill. Only ever reached from a production start that condemned the lease, so no newer capture exists.
     */
    private val processEnd = ProcessEnd(
        writeNote = { Telemetry.recordPendingDefect(applicationContext, AppDefect.CaptureReleaseWedged, "capture_release", null) },
        kill = { android.os.Process.killProcess(android.os.Process.myPid()) },
        noteBoundMs = ProcessEnd.NOTE_BOUND_MS,
        park = { ProcessEnd.parkUntilKilled() },
    )

    private fun endCaptureProcess(): Nothing = processEnd.end()

    override fun onCreate() {
        super.onCreate()
        routeThread = HandlerThread("AudioRouteThread").also { it.start() }
        routeHandler = Handler(routeThread.looper)
        val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        warmHoldOwner = WarmHoldOwner(
            tag = TAG,
            scheduler = routeScheduler,
            locked = { block -> synchronized(sessionLock) { block() } },
            addCommListener = { audioManager.addOnCommunicationDeviceChangedListener({ routeHandler.post(it) }, it) },
            removeCommListener = { audioManager.removeOnCommunicationDeviceChangedListener(it) },
            registerDeviceCallback = { audioManager.registerAudioDeviceCallback(it, routeHandler) },
            unregisterDeviceCallback = { audioManager.unregisterAudioDeviceCallback(it) },
            keepAlive = { startService(Intent(this, AudioCaptureService::class.java)) },
            // A new take keeps the service; every other end lets it go once no session is open.
            onIdle = { if (session == null) stopSelf() },
            readAudioMode = { runCatching { audioManager.mode }.getOrDefault(AudioManager.MODE_NORMAL) },
            addModeListener = { audioManager.addOnModeChangedListener({ routeHandler.post(it) }, it) },
            removeModeListener = { audioManager.removeOnModeChangedListener(it) },
            readCurrentCommDevice = { runCatching { audioManager.communicationDevice }.getOrNull() },
            readAvailableCommDevices = { runCatching { audioManager.availableCommunicationDevices }.getOrNull() },
        )
        takeEvents = TakeEventPublisher(takeListener.listener, TAG).also { it.start() }
    }

    /**
     * What the two binder interfaces may do here (#361): each operation is one call of a service function and each
     * read one field, so the adapters in `CaptureBinderAdapters` never see the service's state.
     */
    private val operations = object : CaptureOperations {
        override fun startLegacy(autoStopOnSilence: Boolean, pauseSeconds: Float, pick: InputDevicePick, keepEarbudsReady: Boolean): Boolean =
            startRecording(autoStopOnSilence, pauseSeconds, pick, keepEarbudsReady, takeId = "")

        override fun startTake(autoStopOnSilence: Boolean, pauseSeconds: Float, inputDevicePick: String?, keepEarbudsReady: Boolean, takeId: String?): Boolean =
            this@AudioCaptureService.startTake(autoStopOnSilence, pauseSeconds, inputDevicePick, keepEarbudsReady, takeId)

        override fun finishTake(): Boolean = finishTakeHold()
        override fun stopCapture() = stopRecording()
        override fun attachRecovery(takeId: String?, storeId: String?, slot: Int, generation: Long, contextDigest: ByteArray?) =
            recoveryAttachment.request(takeId, storeId, slot, generation, contextDigest)
        override val takePeakAmplitude: Float get() = this@AudioCaptureService.takePeakAmplitude

        override val liveState: Int
            get() {
                val active = session ?: return LIVE_WAITING
                if (!active.liveVisible) return LIVE_WAITING
                return when (active.route.gate.state) {
                    LiveGate.State.WAITING -> LIVE_WAITING
                    LiveGate.State.READY -> LIVE_READY
                    LiveGate.State.FORCED -> LIVE_FORCED
                }
            }

        override val liveAfterMs: Long
            get() {
                val active = session ?: return 0L
                val live = active.route.liveAtMs
                return if (live > 0L) live - active.route.startedAtMs else 0L
            }

        override val effectiveInputDevice: String get() = lastEffective?.label().orEmpty()
        override val inputRouteKind: Int get() = lastEffective?.kind?.code ?: InputRouteKind.NONE.code
        override val inputRouteReason: Int get() = lastEffective?.reasonCode() ?: InputRouteReason.AUTO.code
        override val lastStartFailure: Int get() = this@AudioCaptureService.lastStartFailure
        override val silenceStopStatus: Int get() = session?.detector?.status ?: lastSilenceStatus
        override val isCapturing: Boolean get() = isRecording.get()
        override val terminalReason: Int get() = this@AudioCaptureService.terminalReason
        override val currentAmplitude: Float get() = this@AudioCaptureService.currentAmplitude

        // LEGACY since #187: no production caller; counted so the take-end line can prove it.
        // Always BAND_COUNT long, never empty: the length is the contract. Zeros when no take is open.
        override fun spectrumBands(): FloatArray {
            val active = session ?: return FloatArray(SpectrumAnalyzer.BAND_COUNT)
            return active.picture.snapshot()
        }

        override val audioFilePath: String? get() = lastAudioFile?.absolutePath

        override val elapsedMs: Long
            get() {
                val active = session
                // From LIVE, not from the recorder's start: the wait for the earbuds is not the user's time.
                val live = active?.route?.liveAtMs ?: 0L
                return if (isRecording.get() && active != null && live > 0L) {
                    SystemClock.elapsedRealtime() - live
                } else 0L
            }

        override fun waitForFileReady(timeoutMs: Long): Boolean = this@AudioCaptureService.waitForFileReady(timeoutMs)
    }

    /** The two binder interfaces (#361), one legacy binder for this instance and one take binder per take binding (#220). */
    private val binders = CaptureBinderAdapters(operations, spectrumListener, takeListener)

    /**
     * The only start that may recover an abandoned recorder (#213), for both interfaces' `startCaptureForTake`:
     * it comes from the session owner, which admits a take only after it finished with the earlier one.
     */
    private fun startTake(autoStopOnSilence: Boolean, pauseSeconds: Float, inputDevicePick: String?, keepEarbudsReady: Boolean, takeId: String?): Boolean =
        startRecording(autoStopOnSilence, pauseSeconds, InputDevicePick.parse(inputDevicePick), keepEarbudsReady, takeId.orEmpty(), mayRecover = true)

    /** The take is over: the warm hold decides whether the service outlives the owner's unbind (#26). */
    private fun finishTakeHold(): Boolean = synchronized(sessionLock) { warmHoldOwner.finishTake() }

    /**
     * The owner's bind (the take action, a fresh identifier each time) gets a new take binder and epoch;
     * every other bind, the device tests' actionless one included, gets the legacy binder (#220).
     */
    override fun onBind(intent: Intent?): IBinder =
        if (intent?.action == ACTION_BIND_TAKE) binders.forTake(listenerSlots.openTakeEpoch(intent.identifier)) else binders.legacy

    /**
     * A binding is gone: clear the listener slots THAT binding set, so no future push reaches a client that
     * left, and close a take binding's epoch so its late registrations are refused; a reference already
     * read may still deliver once (#115 review round 1, F8: a warm hold keeps this service alive past the
     * owner's unbind, so the slot is not dropped by the binding going). Runs on the service main thread.
     */
    override fun onUnbind(intent: Intent?): Boolean {
        if (intent?.action == ACTION_BIND_TAKE) listenerSlots.closeTakeEpoch(intent.identifier) else listenerSlots.unbindLegacy()
        return super.onUnbind(intent)
    }

    /**
     * Started only by [finishTake], to outlive the owner's unbind while a hold runs. Never sticky: a
     * restart after a kill would have nothing to hold, so it ends at once.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        synchronized(sessionLock) { if (!warmHoldOwner.isActive && session == null) stopSelf() }
        return START_NOT_STICKY
    }

    private fun startRecording(
        autoStopOnSilence: Boolean,
        pauseSeconds: Float,
        pick: InputDevicePick,
        keepEarbudsReady: Boolean = false,
        takeId: String,
        mayRecover: Boolean = false,
    ): Boolean {
        // REQUESTED is not the same as VALID AND ENABLED. A pause outside the slider's range reaching
        // this binder means a caller we do not control, so the detector is not built at all rather than
        // built with a number nobody chose. Ordinary recording is untouched either way.
        val validPause = pauseSeconds.takeIf {
            it.isFinite() &&
                it >= SilenceStopDetector.MIN_PAUSE_SECONDS &&
                it <= SilenceStopDetector.MAX_PAUSE_SECONDS
        }
        val detectorEnabled = autoStopOnSilence && validPause != null
        val requestedButRefused = autoStopOnSilence && validPause == null

        synchronized(sessionLock) {
            // A stopped session remains here until its reader has closed both resources.
            // Starting another take before that point would make the old thread write into
            // the new take's file or release the new take's AudioRecord.
            if (session != null) {
                // The previous take publishes its own ending from releaseSession, under ITS id; this refusal
                // is the REQUESTED take's own event, so the owner never waits for an ending no new session
                // can produce (#115).
                publishStartRefused(takeId, START_FAILURE_OTHER)
                return false
            }
            lastStartFailure = START_FAILURE_NONE
            pendingRecoveryFlush = null
            takeEvents.resetTicks()

            val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
            // This process's log for the take (#378), before its first line.
            val takeLog = TakeLog(takeId.ifEmpty { UNTRACKED_TAKE }, TAG)
            // Refuse before acquiring the recorder lease or disturbing an active call's Bluetooth route (P0-1).
            val initialMode = runCatching { audioManager.mode }.getOrDefault(AudioManager.MODE_NORMAL)
            if (isCallAudioMode(initialMode)) {
                takeLog.warn("Refusing capture start while audio mode=$initialMode")
                lastStartFailure = START_FAILURE_CALL_ACTIVE
                stopSelf()
                publishStartRefused(takeId, lastStartFailure)
                return false
            }
            // Filled in once the listener exists; the hold removes exactly this one and no other.
            val routingListener = AtomicReference<Pair<AudioRecord, AudioRouting.OnRoutingChangedListener>?>(null)
            // Minted once: it names the lease, the file and the session (#212, #213).
            val token = nextCaptureToken()

            // The process's one recorder (#115 review, F3): a previous Service instance's capture thread may
            // still hold it, and `session` cannot see across instances. Acquired BEFORE the route hold and the
            // warm hold's hand-over, so a refused start never consumes a hold (#213).
            if (!RecorderLease.PROCESS.acquire(token)) {
                // A holder that was told to end, or whose release failed, will never give the recorder back;
                // only the production start may decide so (#213).
                if (mayRecover && RecorderLease.PROCESS.condemnAbandoned()) {
                    takeLog.error("A recorder was never released; ending the capture process")
                    endCaptureProcess()
                }
                takeLog.error("A recorder is still held in this process; refusing to start")
                lastStartFailure = START_FAILURE_OTHER
                stopSelf()
                publishStartRefused(takeId, lastStartFailure)
                return false
            }
            // From here to the capture thread's start, every return and every throw reaches failSetup, which
            // releases what exists and then the lease, by its token (#213).
            var routeHold: RouteHold? = null
            var record: AudioRecord? = null
            var threadStarted = false
            var output: FileOutputStream? = null
            try {
                // Route ownership exists BEFORE the session, so every failure path below can release it.
                val hold = TakeRoute.newHold(audioManager, routingListener)
                routeHold = hold
                // A warm hold hands its route to this take (the link stays up; V13: live at ~120 ms). Any hold
                // that does not match the resolved target is ended by resolveRoute before it sets anything.
                val handedOver = warmHoldOwner.handOver()
                val route = TakeRoute.resolve(audioManager, pick, hold, handedOver, takeLog) ?: run {
                    takeLog.error("No input device at all; refusing to start")
                    failSetup(START_FAILURE_NO_INPUT_DEVICE, threadStarted, record, output, routeHold, takeId, token, takeLog)
                    return false
                }

                val nativeBufferBytes = try {
                    val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING)
                        .takeIf { it > 0 }
                        ?: throw IllegalStateException("AudioRecord buffer size unavailable")
                    val coerced = minimum.coerceAtLeast(SAMPLE_RATE * PcmAudio.BYTES_PER_SAMPLE)
                    // Whether the floor binds cannot be settled from source: getMinBufferSize is computed by
                    // the platform from the device's own frame count. Log both so the answer comes from the
                    // phone rather than from an assumption. Android may also enlarge what it actually
                    // allocates, which getBufferSizeInFrames reports once the recorder exists.
                    takeLog.log(
                        "Buffer sizes: minimum=$minimum coerced=$coerced read=${PcmAudio.READ_CHUNK_BYTES} block=${DetectorFeed.READ_BLOCK_BYTES}",
                    )
                    coerced
                } catch (e: Exception) {
                    takeLog.error("Failed to determine audio buffer size", e)
                    failSetup(START_FAILURE_OTHER, threadStarted, record, output, routeHold, takeId, token, takeLog)
                    return false
                }

                record = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    CHANNEL,
                    ENCODING,
                    nativeBufferBytes,
                )
                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    throw IllegalStateException("AudioRecord failed to initialize")
                }
                val effective = EffectiveDevice(route.reason)
                val takeRoute = TakeRoute(
                    hold = hold,
                    resolved = route,
                    effective = effective,
                    gate = LiveGate(gated = route.needsBluetooth),
                    phonePicked = pick is InputDevicePick.Device && InputRouteKind.of(pick.type) == InputRouteKind.PHONE,
                    listenerSlot = routingListener,
                    scheduler = routeScheduler,
                    unregisterDeviceCallback = { audioManager.unregisterAudioDeviceCallback(it) },
                    log = takeLog,
                )
                takeRoute.applyPreferred(record)

                // cacheDir is app-internal and shared by this package's processes. It is
                // excluded from user backups and is less exposed than shared storage.
                // One file per capture (#212, #221): a late answer for an ended take can only delete its
                // own recording. Advance the epoch BEFORE opening the file on disk so any queued earlier
                // sweep observes the newer epoch after `listFiles()` and never deletes this take's file.
                val sweepEpoch = if (CaptureFiles.isProductionTake(takeId)) productionTakeEpoch.incrementAndGet() else 0L
                val file = File(cacheDir, CaptureFiles.nameFor(takeId, token))
                // There is no active session under sessionLock, so no writer can own this
                // path. Remove a partial take left by process death before opening a new one.
                if (file.exists() && !file.delete()) {
                    throw IOException("Unable to remove stale audio recording")
                }
                output = FileOutputStream(file)
                record.startRecording()
                check(record.sampleRate == SAMPLE_RATE && record.channelCount == 1 && record.audioFormat == ENCODING) {
                    "Unexpected AudioRecord format: rate=${record.sampleRate} channels=${record.channelCount} encoding=${record.audioFormat}"
                }
                // The route is the target from the first read when the preferred device was set first
                // (V2, 2026-09-16: routedDevice already the SCO source at startRecording).
                record.routedDevice?.let { effective.observe(it.type, it.productName?.toString().orEmpty()) }
                takeRoute.markRecorderStarted(SystemClock.elapsedRealtime())

                val newSession = CaptureSession(
                    record = record,
                    file = file,
                    output = output,
                    // Allocated HERE, before the thread starts, and never inside the capture loop. The
                    // capture thread may not allocate: it must do nothing that can make it late.
                    readBuffer = ByteArray(PcmAudio.READ_CHUNK_BYTES),
                    token = token,
                    detector = DetectorFeed(
                        tag = TAG,
                        autoStop = detectorEnabled,
                        bind = DetectorFeed.bindingThrough(this),
                        unbind = DetectorFeed.unbindingThrough(this),
                        // The session's own id, captured here: a callback outliving its take must not
                        // borrow the next take's (review round 2, F2).
                        onStatus = { status -> takeEvents.publishSilenceStatus(takeId, status) },
                    ),
                    picture = PicturePublisher(spectrumListener, TAG),
                    route = takeRoute,
                    keepEarbudsReady = keepEarbudsReady,
                    takeId = takeId,
                    log = takeLog,
                )
                takeRoute.registerListener(record, routeHandler) { newSession.bytesWritten }
                session = newSession
                lastEffective = effective
                lastAudioFile = file
                isRecording.set(true)
                terminalReason = TERMINAL_REASON_NONE
                currentAmplitude = 0f
                takePeakAmplitude = 0f
                takeLog.startPipeline()
                takeLog.mark("recording_start")
                takeLog.log(
                    "Recording started (PID: ${android.os.Process.myPid()}, " +
                        "max: ${RecordingLimits.MAX_DURATION_MS}ms, " +
                        "nativeFrames: ${runCatching { record.bufferSizeInFrames }.getOrDefault(-1)})",
                )
                takeLog.log(
                    "route start=${effective.label()} kind=${effective.kind} reason=${route.reason} " +
                        "target=${route.target.label}",
                )

                if (requestedButRefused) {
                    // The caller asked for auto-stop and cannot have it, which is exactly the state the
                    // notice exists for. Recording itself is unaffected.
                    newSession.detector.markRequestedButRefused()
                    takeLog.warn("Auto-stop refused: pause $pauseSeconds is out of range")
                }
                if (detectorEnabled) {
                    newSession.detector.start(
                        pauseSeconds = validPause!!,
                        token = newSession.token,
                        takeId = newSession.takeId,
                        isCurrent = { session === newSession },
                        stillLive = { session === newSession && !newSession.stopRequested },
                        endOnSilence = { endTake(newSession, TERMINAL_REASON_SILENCE) },
                    )
                }

                val thread = Thread({ captureLoop(newSession) }, "AudioCaptureThread")
                captureThread = thread
                try {
                    thread.start()
                    threadStarted = true
                } catch (e: Exception) {
                    isRecording.set(false)
                    session = null
                    closeResources(newSession, keepRoute = false)
                    // The detector was started above and would otherwise keep running for a take that
                    // never began (#115 review); the picture has not started yet, close is idempotent.
                    newSession.detector.close(unbindNow = true)
                    newSession.picture.close()
                    captureThread = null
                    stopSelf()
                    takeLog.error("Failed to start capture thread", e)
                    lastStartFailure = START_FAILURE_OTHER
                    publishStartRefused(takeId, lastStartFailure)
                    return false
                }
                newSession.picture.start(stillLive = { session === newSession && !newSession.stopRequested })
                val silencedDebounce = SilencedDebounce(routeScheduler) { onCallOrSilencedInterruption(newSession) }
                newSession.silencedDebounce = silencedDebounce
                val ownSessionId = record.audioSessionId
                val recordingCallback = object : AudioManager.AudioRecordingCallback() {
                    override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                        val silenced = configs?.firstOrNull { it.clientAudioSessionId == ownSessionId }?.isClientSilenced == true
                        silencedDebounce.onSilencedChanged(silenced)
                    }
                }
                val modeListener = AudioManager.OnModeChangedListener { mode ->
                    if (isCallAudioMode(mode)) onCallOrSilencedInterruption(newSession)
                }
                newSession.recordingCallback = recordingCallback
                newSession.modeListener = modeListener
                runCatching { audioManager.registerAudioRecordingCallback(recordingCallback, routeHandler) }
                    .onFailure {
                        newSession.recordingCallback = null
                        takeLog.warn("Audio recording callback not registered: ${it.javaClass.simpleName}")
                    }
                runCatching { audioManager.addOnModeChangedListener({ routeHandler.post(it) }, modeListener) }
                    .onFailure {
                        newSession.modeListener = null
                        takeLog.warn("Audio mode listener not registered: ${it.javaClass.simpleName}")
                    }
                // Reconcile once after registering so a call/silence transition during setup is not missed.
                val postRegisterMode = runCatching { audioManager.mode }.getOrDefault(AudioManager.MODE_NORMAL)
                if (isCallAudioMode(postRegisterMode)) {
                    onCallOrSilencedInterruption(newSession)
                } else {
                    val alreadySilenced = runCatching {
                        audioManager.activeRecordingConfigurations
                            .firstOrNull { it.clientAudioSessionId == ownSessionId }?.isClientSilenced == true
                    }.getOrDefault(false)
                    if (alreadySilenced) silencedDebounce.onSilencedChanged(true)
                }
                if (isRecording.get()) {
                    if (route.needsBluetooth) {
                        takeRoute.watchSink(audioManager, routeHandler)
                        takeRoute.reportEarbuds(audioManager, record.audioSessionId) { takeEvents.publishEarbudFacts(takeId, it) }
                        takeRoute.armDeadline(
                            audioManager = audioManager,
                            locked = { block -> synchronized(sessionLock) { block() } },
                            stillWaiting = { session === newSession && isRecording.get() && takeRoute.gate.state == LiveGate.State.WAITING },
                            onWaitingTick = { takeEvents.offerTick(takeId, 0L) },
                            onRefused = {
                                lastStartFailure = START_FAILURE_EARBUDS
                                endTakeLocked(newSession, TERMINAL_REASON_ERROR)
                            },
                        )
                    } else {
                        takeRoute.markLive()
                    }
                }
                // After capture started and lastAudioFile names this take: never on the trigger-to-capture
                // path, never under sessionLock, and never while the legacy getter still points at an old file (#212).
                if (CaptureFiles.isProductionTake(takeId)) {
                    routeHandler.post { sweepEarlierTakeFiles(keep = file.name, expectedEpoch = sweepEpoch) }
                }
                return thread.isAlive && session === newSession && isRecording.get()
            } catch (e: SecurityException) {
                takeLog.error("RECORD_AUDIO permission not granted", e)
                failSetup(START_FAILURE_OTHER, threadStarted, record, output, routeHold, takeId, token, takeLog)
                return false
            } catch (e: Exception) {
                takeLog.error("Failed to start recording", e)
                failSetup(START_FAILURE_OTHER, threadStarted, record, output, routeHold, takeId, token, takeLog)
                return false
            }
        }
    }

    private fun captureLoop(active: CaptureSession) {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) }
        val buffer = active.readBuffer
        try {
            while ((isRecording.get() || active.grace.isOpen(SystemClock.elapsedRealtime())) && session === active) {
                // The cap counts from LIVE; the wait for the earbuds has its own bound in the session owner.
                val live = active.route.liveAtMs
                val elapsed = if (live > 0L) SystemClock.elapsedRealtime() - live else 0L
                if (elapsed >= RecordingLimits.MAX_DURATION_MS) {
                    // The reason is the whole signal. The session owner reads it back through
                    // getTerminalReason and is what tells the user why their take ended.
                    claimEnding(active, TERMINAL_REASON_MAX_DURATION)
                    active.log.log("Max duration reached (${elapsed}ms), auto-stopping")
                    break
                }

                // THE CLOCK CANNOT BOUND THE FILE, because the two measure different things.
                // `record.startRecording()` runs before `startedAtMs` is taken, so the hardware is
                // already buffering when the clock starts, and the check above can pass on its last
                // pass with the file already at the ceiling. One more whole block then goes in.
                //
                // That is not a rounding error. `AsrService` REFUSES a file over the ceiling rather
                // than truncating it, so a few bytes past it discards the entire take: exactly the
                // long dictation this limit exists to keep. So the read is bounded by what is left.
                val remaining = RecordingLimits.MAX_AUDIO_BYTES - active.bytesWritten
                if (remaining <= 0L) {
                    claimEnding(active, TERMINAL_REASON_MAX_DURATION)
                    active.log.log("Byte ceiling reached (${active.bytesWritten} bytes), auto-stopping")
                    break
                }

                // Explicit, because the three-argument overload's blocking behaviour is a default
                // rather than a statement, and this loop's timing depends on it.
                val requested = minOf(buffer.size.toLong(), remaining).toInt()
                val rawRead = active.record.read(buffer, 0, requested, AudioRecord.READ_BLOCKING)
                val bytesRead = active.pcmAligner.accept(buffer, rawRead)
                if (rawRead > 0) active.route.anyReadReturned = true
                if (bytesRead == 0) continue
                // The heartbeat, live or not, BEFORE the gate branch: its arrival is liveness to the owner
                // (#115). One primitive comparison here; the publisher's worker makes the binder call.
                takeEvents.offerTick(active.takeId, if (active.liveVisible) SystemClock.elapsedRealtime() - active.route.liveAtMs else 0L)

                // Until the gate opens, a read feeds the gate and nothing else: not the file, not the
                // detector, not the picture, not the level. The take's clock starts when the gate opens.
                if (active.route.gate.state == LiveGate.State.WAITING) {
                    val admissible = active.route.admissible()
                    if (active.route.gate.offer(buffer, bytesRead, admissible)) active.route.markLive() else continue
                }

                val position = active.bytesWritten
                active.output.write(buffer, 0, bytesRead)
                active.bytesWritten += bytesRead
                if (!active.liveVisible) {
                    // Live is published only once the first admitted block is on disk (#115 review).
                    active.liveVisible = true
                    val effective = lastEffective
                    val forced = active.route.gate.state == LiveGate.State.FORCED
                    takeEvents.publishLive(
                        active.takeId,
                        forced,
                        // What is recording NOW: a cold earbud start opens on the phone and moves before the gate does.
                        effective?.currentKind?.code ?: InputRouteKind.NONE.code,
                        effective?.reasonCode() ?: InputRouteReason.AUTO.code,
                        (active.route.liveAtMs - active.route.startedAtMs).coerceAtLeast(0L),
                        // The route's own announce, posted by the event worker (#327); a forced gate announced itself.
                        onDelivered = if (forced) null else active.route.announceFromWorker,
                    )
                }
                active.detector.offer(buffer, bytesRead, position)
                active.picture.offer(buffer, bytesRead, position)
                active.recovery.get()?.offer(buffer, bytesRead, position)

                val packedLevels = computePcmLevels(buffer, bytesRead)
                currentAmplitude = unpackAverageLevel(packedLevels)
                // No allocation, one compare per read: the take's peak, kept for the reader at stop.
                val peakLevel = unpackPeakLevel(packedLevels)
                if (peakLevel > takePeakAmplitude) takePeakAmplitude = peakLevel
            }
        } catch (e: Exception) {
            synchronized(sessionLock) {
                if (session === active) claimEnding(active, TERMINAL_REASON_ERROR)
            }
            active.log.error("Capture thread error", e)
        } finally {
            // The "Stopped by" line counts bytes at the request; this one is the file's size at the close.
            if (active.grace.wasArmed) {
                active.log.log("Stop grace closed: ${active.bytesWritten} bytes")
            }
            releaseSession(active)
        }
    }

    /**
     * A production take is admitted only after the earlier take has ended, so no live outcome still
     * depends on an earlier production file; this removes the files of takes whose ending never reached
     * the owner (an answer discarded at close, a process death). Legacy captures are never swept: a
     * separately installed client may still hold that path across an unbind (#212).
     */
    private fun sweepEarlierTakeFiles(keep: String, expectedEpoch: Long) {
        val (removed, failed) = sweepProductionFiles(cacheDir, keep, expectedEpoch) { productionTakeEpoch.get() }
        if (removed + failed > 0) DebugLogger.log(TAG, "Removed $removed earlier capture files; $failed could not be removed")
    }

    /**
     * A start refused before any capture began: the owner registered for the take's events and would
     * otherwise wait for an ending no session can produce (#115). Carries the REQUESTED take's id, the
     * failure code, no path, and nothing of the previous take: a disabled silence status, a zero peak and
     * no device label (review round 1, F6).
     */
    private fun publishStartRefused(takeId: String, failure: Int) {
        takeEvents.publishEnded(takeId, TERMINAL_REASON_NONE, failure, null, SILENCE_STATUS_DISABLED, 0f, null)
    }

    /**
     * A setup exception in `startRecording`. BEFORE the capture thread started nothing else owns the
     * recorder or the file, so this clears and closes locally and publishes the refusal itself. AFTER it
     * started, the live thread owns both, and closing them from the binder thread would race it: the
     * error is claimed on the session and the recorder signalled, and `releaseSession` alone cleans up
     * and publishes (#115 review, round 4). Under `sessionLock` in both cases (the caller holds it).
     */
    private fun failSetup(
        failure: Int,
        threadStarted: Boolean,
        record: AudioRecord?,
        output: java.io.FileOutputStream?,
        routeHold: RouteHold?,
        takeId: String,
        token: Long,
        log: TakeLog,
    ) {
        lastStartFailure = failure
        val active = session
        if (threadStarted && active != null) {
            endTakeLocked(active, TERMINAL_REASON_ERROR)
            return
        }
        isRecording.set(false)
        if (active != null) {
            session = null
            captureThread = null
            active.detector.close(unbindNow = true)
            active.picture.close()
        }
        routeHold?.release()
        closeResources(record, output, token, log)
        stopSelf()
        publishStartRefused(takeId, lastStartFailure)
    }

    /**
     * Publish the first ending claimed for [active] and stop the loop.
     *
     * The published reason outlives [releaseSession] on the service for the legacy `getTerminalReason`
     * getter (append-only interface; no production caller since #115), while the CLAIM lives on the
     * session and is what makes it first-wins. The owner learns the reason from the ending
     * [releaseSession] pushes, never from the getter.
     */
    private fun claimEnding(active: CaptureSession, reason: Int, graceMs: Long = 0L): Boolean {
        if (!active.endingClaim.claim(reason)) return false
        // From here a later production start may recover the recorder if this capture never gives it back.
        RecorderLease.PROCESS.markEnding(active.token)
        terminalReason = reason
        // Armed BEFORE the take stops being "recording": the capture thread reads both without the lock, and
        // a reader that saw the stop but not the window would leave the loop and lose the tail (#419).
        active.grace.arm(SystemClock.elapsedRealtime(), graceMs)
        isRecording.set(false)
        return true
    }

    /** The user, or anything else with the authority to end whatever take is running. */
    private fun stopRecording() {
        synchronized(sessionLock) {
            val active = session ?: return
            if (!isRecording.get()) return
            endTakeLocked(active, TERMINAL_REASON_MANUAL)
        }
    }

    /**
     * End exactly [expected], and nothing else.
     *
     * The identity check and the claim happen under ONE hold of the lock. Checking outside it and then
     * ending "the current session" is the shape that lets a detector result from a take that has already
     * finished stop the recording that started after it.
     */
    private fun endTake(expected: CaptureSession, reason: Int) {
        synchronized(sessionLock) {
            if (session !== expected || !isRecording.get()) return
            endTakeLocked(expected, reason)
        }
    }

    /** Route-thread callback when a phone/VoIP call or sustained silencing interrupts [active] (P0-1). */
    private fun onCallOrSilencedInterruption(active: CaptureSession) {
        synchronized(sessionLock) {
            if (session !== active || !isRecording.get()) return
            val (reason, failure) = callInterruptionOutcome(active.liveVisible)
            if (failure != null) lastStartFailure = failure
            endTakeLocked(active, reason)
        }
    }

    /** Under [sessionLock]. Cancels debounce and unregisters call/silenced callbacks idempotently. */
    private fun stopCallWatchersLocked(active: CaptureSession) {
        active.silencedDebounce?.cancel()
        val audioManager = runCatching { getSystemService(AUDIO_SERVICE) as AudioManager }.getOrNull()
        active.recordingCallback?.let { cb ->
            active.recordingCallback = null
            runCatching { audioManager?.unregisterAudioRecordingCallback(cb) }
        }
        active.modeListener?.let { listener ->
            active.modeListener = null
            runCatching { audioManager?.removeOnModeChangedListener(listener) }
        }
    }

    /**
     * Signal the reader to finish. The reader performs the one final native release.
     *
     * Called only while [sessionLock] is held and [active] is still the current session.
     */
    private fun endTakeLocked(active: CaptureSession, reason: Int) {
        // Only a stop request waits for the tail; silence, the caps, errors and a destroyed service stop at once.
        val graceMs = if (reason == TERMINAL_REASON_MANUAL && !destroyed) STOP_GRACE_MS else 0L
        if (!claimEnding(active, reason, graceMs)) return
        // routedDevice returns null once the recorder is inactive, so the final route is read HERE,
        // before stop(); a headset removed just before the stop is then in the record even when its
        // routing callback runs late. A null read preserves the history and proves nothing.
        active.route.observeFinal(active.record)
        // A stop request keeps the microphone open for the grace window armed in `claimEnding` so the tail
        // still on its way to the app is filed (#419); the loop reads until the window closes and
        // `closeResources` stops the recorder.
        if (active.grace.wasArmed) {
            // A read the window cannot end (a stalled recorder) is unblocked by the stop() it used to get
            // immediately, only later. Stopping a recorder the loop already released is a no-op here.
            val fallback = Runnable { runCatching { active.record.stop() } }
            active.graceFallbackRunnable = fallback
            routeHandler.postDelayed(
                fallback,
                STOP_GRACE_MS + STOP_GRACE_FALLBACK_MS,
            )
        } else {
            try {
                // stop() unblocks a pending read. Do not release here while the reader may
                // still be using the same AudioRecord instance.
                active.record.stop()
            } catch (e: Exception) {
                // The reader's finally block still owns and releases the resources if stop
                // itself fails, so a vendor-specific AudioRecord error cannot leak a session.
                active.log.warn("AudioRecord stop failed: ${e.javaClass.simpleName}")
            }
        }
        active.log.mark("recording_stop")
        // The ending is read back from the CLAIM rather than from this function's parameter, because the
        // claim is the owner of the answer and the parameter is only what this caller proposed.
        //
        // Naming it here is what makes a stop button and a silence stop tell apart in a log at all. The
        // other two endings already write their own distinct lines from the capture loop; these two wrote
        // the same one. Ordering against the foreground-service line is NOT a discriminator, because
        // `claimEnding` clears `isRecording` before this log runs, so the session's polling thread can log
        // its own promotion first. Measured on the S26 and recorded in issue #114: a silence-ended take
        // did exactly that, by 11 ms.
        active.log.log(
            "Stopped by ${active.endingClaim.ending.label}. ${active.bytesWritten} bytes " +
                "(${String.format("%.1f", PcmAudio.durationSeconds(active.bytesWritten))}s) -> ${active.file.absolutePath}",
        )
    }

    private fun releaseSession(active: CaptureSession) {
        var holding = false
        var resourcesClosed = false
        synchronized(sessionLock) {
            if (session !== active) return
            active.graceFallbackRunnable?.let { routeHandler.removeCallbacks(it) }
            active.graceFallbackRunnable = null
            stopCallWatchersLocked(active)
            active.route.stopWatching()
            // Capture-loop endings (cap, byte ceiling, error) reach here with the recorder still active.
            active.route.observeFinal(active.record)
            // The one handoff point every ending reaches: a manual stop, the silence stop and both caps
            // may keep the earbuds warm; call interruptions, errors and teardown release everything.
            holding = !CaptureEnding.isCallInterrupted(active.endingClaim.reason) &&
                warmHoldOwner.eligible(active.route, active.endingClaim.ending, active.keepEarbudsReady, destroyed) &&
                warmHoldOwner.start(active.route)
            resourcesClosed = closeResources(active, keepRoute = holding)
            active.recovery.get()?.let { writer ->
                writer.finishOnCaptureClosed(active.bytesWritten, resourcesClosed)
                pendingRecoveryFlush = writer
            }
            lastSilenceStatus = active.detector.status
            session = null
            if (captureThread === Thread.currentThread()) captureThread = null
            currentAmplitude = 0f
        }

        takeEvents.publishCaptureClosed(active.takeId, resourcesClosed)

        // Audio and the PCM file have been closed or their cleanup attempted above. Detector cleanup therefore cannot delay the
        // file becoming ready, which is what the user is waiting for. Nothing here blocks: each owner's
        // close tells its thread to stop and abandons it (#188); the feeder unbinds as it exits.
        active.detector.close(unbindNow = false)
        active.picture.close()
        // Once per take, on EVERY ending (a stop, a silence stop, a cap, a capture error, teardown):
        // release is the one point they all reach. Shape only; `polled` is the proof that no production
        // code polls the picture any more (#187).
        active.log.log("Live picture: pushed=${active.picture.pushes.get()} polled=${active.picture.polls.get()}")
        // A hold keeps the service alive; its end calls stopSelf (RULE: the service owns its own end).
        if (!holding) stopSelf()
        // Before the ending, whose row reads them (#656).
        active.route.earbudFacts()?.let { takeEvents.publishEarbudFacts(active.takeId, it) }
        // LAST, once per take, after every close and the service-lifetime work: the owner acts on this
        // event and nothing about the take changes after it (#115).
        takeEvents.publishEnded(
            active.takeId,
            terminalReason,
            lastStartFailure,
            active.file.absolutePath,
            lastSilenceStatus,
            takePeakAmplitude,
            lastEffective?.label(),
        )
    }

    /**
     * The route is released HERE, synchronously, before the session slot frees (the caller clears
     * `session` after this returns under `sessionLock`), so a later start can never install a request
     * that an earlier release still has to clear. The loop is over, so the binder call delays no read.
     *
     * With [keepRoute] only the recorder's listener goes (it dies with the `AudioRecord`); the
     * communication ownership stays in the `RouteHold` the warm hold now carries.
     */
    private fun closeResources(active: CaptureSession, keepRoute: Boolean): Boolean {
        active.route.close(keepRoute)
        return closeResources(active.record, active.output, active.token, active.log)
    }

    private fun closeResources(record: AudioRecord?, output: FileOutputStream?, token: Long, log: TakeLog): Boolean {
        val flushed = runCatching { output?.flush() }
            .onFailure { log.warn("Failed to flush audio file: ${it.javaClass.simpleName}") }.isSuccess
        val fileClosed = runCatching { output?.close() }
            .onFailure { log.warn("Failed to close audio file: ${it.javaClass.simpleName}") }.isSuccess
        runCatching { record?.stop() }
            .onFailure {
                if (it !is IllegalStateException) log.warn("Failed to stop AudioRecord: ${it.javaClass.simpleName}")
            }
        val released = record == null || runCatching { record.release() }
            .onFailure { log.warn("Failed to release AudioRecord: ${it.javaClass.simpleName}") }
            .isSuccess
        // Every caller acquired the lease before creating the recorder (or failing to); released only
        // AFTER the recorder was, so the next start in this process cannot open a second one first. A
        // recorder whose release failed is still held by the native layer for all this code knows, so the
        // lease stays held until the process dies (#115 review round 2).
        if (released) {
            RecorderLease.PROCESS.release(token)
        } else {
            // Held, and marked so: the next production start ends this process rather than refusing (#213).
            RecorderLease.PROCESS.releaseFailed(token)
            log.warn("Recorder release failed; the process's recorder lease stays held")
        }
        return flushed && fileClosed && released
    }

    /** Wait for the capture thread to finish writing and close the file. */
    private fun waitForFileReady(timeoutMs: Long = 2_000L): Boolean {
        val thread = captureThread
        if (thread != null && Thread.currentThread() !== thread) {
            thread.join(timeoutMs.coerceAtLeast(0L))
        }
        val ready = thread?.isAlive != true && session == null
        if (ready) captureThread = null
        return ready
    }

    override fun onDestroy() {
        // Ordered: no hold may start after this flag, so the take stopRecording ends below cannot open
        // one after the route thread is gone (Codex review 1).
        destroyed = true
        synchronized(sessionLock) { warmHoldOwner.close(WarmHold.END_DESTROYED) }
        stopRecording()
        // A take already ending by a stop request is inside its grace window, and `quitSafely` below would
        // discard the delayed fallback stop: close the window and stop the recorder now (#419). The reason
        // is unchanged, and the reader still owns closing and releasing.
        synchronized(sessionLock) {
            session?.let { active ->
                active.grace.cancel()
                active.graceFallbackRunnable?.let { routeHandler.removeCallbacks(it) }
                active.graceFallbackRunnable = null
                stopCallWatchersLocked(active)
                active.route.stopWatching()
                runCatching { active.record.stop() }
            }
        }
        session?.let { active ->
            active.detector.close(unbindNow = true)
            active.picture.close()
        }
        // NOT joined (#115): the capture thread is the sole owner of AudioRecord and the file, and it
        // releases both in its own releaseSession whenever its read returns; a thread parked inside a
        // read is abandoned to process termination rather than held on the main thread for two seconds.
        // A new take in this process cannot open a second recorder while the old one is held, in THIS
        // instance (startRecording refuses while `session` is set) or in a replacement instance in the
        // same process (`RecorderLease.PROCESS` is released only after the recorder is).
        if (captureThread?.isAlive != true) {
            captureThread = null
            synchronized(sessionLock) {
                isRecording.set(false)
            }
        }
        // A hold that slipped in between the flag and the stop is ended here, before its expiry dies.
        synchronized(sessionLock) { warmHoldOwner.close(WarmHold.END_DESTROYED) }
        // The route thread quits after what is already posted; the capture thread's cleanup removes its
        // own listener when it runs.
        routeThread.quitSafely()
        // A take that ended above published its ending through this worker, which delivers what is queued
        // and then leaves (#115). Never joined. Both slots cleared here as well: a destroyed service
        // pushes nothing.
        takeEvents.close()
        listenerSlots.clearAll()
        // Bounded flush wait ONLY after `finishOnCaptureClosed` was signalled, so the daemon
        // `ProtectedRecordingWriter` flushes its final encrypted frame before process exit without ANR (CR-P0-2).
        val recoveryToFlush = synchronized(sessionLock) {
            pendingRecoveryFlush.also { pendingRecoveryFlush = null }
        }
        if (recoveryToFlush != null) {
            runCatching { recoveryToFlush.completion.get(RECOVERY_FLUSH_JOIN_MS, TimeUnit.MILLISECONDS) }
        }
        super.onDestroy()
    }
}
