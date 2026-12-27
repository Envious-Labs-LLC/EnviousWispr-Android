package com.envi.wispr.audio

import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRouting
import android.os.Build
import android.os.SystemClock
import com.envi.wispr.debug.TakeLog
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** What `startRecording` needs to know about the chosen route, resolved under `sessionLock`. */
internal class ResolvedRoute(
    val target: InputDeviceCandidate,
    val info: AudioDeviceInfo,
    val reason: InputRouteReason,
    val needsBluetooth: Boolean,
    /** The communication sink selected for a Bluetooth target; null otherwise or when none was found. */
    val sink: AudioDeviceInfo?,
    /** What Android answered to the link request; null off Bluetooth (#656). */
    val request: EarbudRequest? = null,
)

/** A warm hold's route on its way to the next take, with the identity the hold was keeping. */
internal class HandedRoute(val route: RouteHold, val sinkType: Int, val sinkName: String)

/**
 * The route thread's work, as one owner: post, delayed post and removal on the `AudioRouteThread`
 * handler. Injected so a JVM test can count what [TakeRoute.close] removes.
 */
internal interface RouteScheduler {
    fun post(runnable: Runnable)
    fun postDelayed(runnable: Runnable, delayMs: Long)
    fun removeCallbacks(runnable: Runnable)
}

/**
 * The communication-device platform edge for [TakeRoute.reset]: reading currently offered sinks,
 * describing each into an [InputDeviceCandidate], clearing the active selection, and selecting the
 * matched live handle. Parameterized on [T] so JVM tests can supply distinct handles with real ids,
 * types and names while production binds [AudioDeviceInfo].
 */
internal interface CommunicationDeviceAccess<T> {
    fun offeredSinks(): List<T>
    fun describe(device: T): InputDeviceCandidate
    fun clear()
    fun select(device: T): Boolean
    /** Fresh input sources (`GET_DEVICES_INPUTS`) so `AudioRecord.setPreferredDevice` updates on port re-enumeration (`P0-05`). */
    fun offeredInputs(): List<T> = emptyList()
    fun setPreferredInput(device: T): Boolean = true
}

/**
 * The route of ONE take (#188): the platform route request ([hold]), what was resolved, what actually
 * captured ([effective]), the live gate, the routing listener, the sink watch and the live deadline.
 *
 * Owned by the take's `CaptureSession`; the service constructs it after the `AudioRecord` exists and
 * closes it exactly once. Session identity and the lock stay the service's: the deadline receives
 * `locked`, `stillWaiting` and `onRefused` and evaluates them where the original did. The routing
 * listener guards on [RouteHold.isReleased]; the sink and `markLive` callbacks only capture this take.
 */
internal class TakeRoute(
    val hold: RouteHold,
    val resolved: ResolvedRoute,
    val effective: EffectiveDevice,
    val gate: LiveGate,
    /** The take asked for earbuds (a Bluetooth target); the phone may then only record if picked. */
    val phonePicked: Boolean,
    private val listenerSlot: AtomicReference<Pair<AudioRecord, AudioRouting.OnRoutingChangedListener>?>,
    private val scheduler: RouteScheduler,
    private val unregisterDeviceCallback: (AudioDeviceCallback) -> Unit,
    /** The take's logger (#378): every route line carries the take id to the local log file. */
    private val log: TakeLog,
) {
    companion object {
        /**
         * Waiting liveness heartbeat cadence while Bluetooth SCO negotiation can block `AudioRecord.read`:
         * matches `TakeEventPublisher.TICK_INTERVAL_NANOS` so a blocked read does not trigger the owner's
         * 3.0 s `TAKE_SILENT_BOUND_MS` before the 3.5 s `LiveGate.DEADLINE_MS` reset can run.
         */
        internal const val WAITING_TICK_MS = 1_000L

        /** Settle gap between `clearCommunicationDevice()` and `setCommunicationDevice()` on reset (`P0-05`). */
        internal const val RESET_SETTLE_MS = 150L

        /**
         * The platform route request, built BEFORE the session so every failure path can release it. Its
         * listener remover targets the slot the take will own, so the hold removes exactly this one.
         */
        fun newHold(
            audioManager: AudioManager,
            listenerSlot: AtomicReference<Pair<AudioRecord, AudioRouting.OnRoutingChangedListener>?>,
        ): RouteHold = RouteHold(
            clearCommunicationDevice = { audioManager.clearCommunicationDevice() },
            removeListener = { listenerSlot.get()?.let { (r, l) -> r.removeOnRoutingChangedListener(l) } },
        )

        /**
         * Pick the device and, for a Bluetooth target, select the headset as the communication device: the
         * one call that makes Android open the link for `VOICE_RECOGNITION` (measured 2026-09-16: the
         * preferred device alone records silence; the communication device alone starts on the phone).
         *
         * A refusal on the Bluetooth path (no sink, `false`, a throw) does NOT re-resolve onto the phone: with
         * earbuds connected the phone may only record when picked (founder rule 2026-09-18). The take keeps
         * the earbud source with `LINK_REFUSED`, and the live gate's reset and notice speak for it. Returns
         * null only when nothing at all can record.
         *
         * [handedOver] is a warm hold's route: when its sink is the one this take wants, the platform request
         * is adopted untouched and no call is made; otherwise it is released here before anything is set.
         */
        fun resolve(
            audioManager: AudioManager,
            pick: InputDevicePick,
            hold: RouteHold,
            handedOver: HandedRoute?,
            log: TakeLog,
        ): ResolvedRoute? {
            val infos = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
            val candidates = infos.map(InputDeviceCandidate::from)
            val resolution = InputDeviceResolver.resolve(pick, candidates)
            var target = resolution.target ?: run { handedOver?.route?.release(); return null }
            var reason = resolution.reason
            var sinkInfo: AudioDeviceInfo? = null
            var request: EarbudRequest? = null

            if (InputDeviceResolver.needsBluetoothRoute(target)) {
                var available: List<AudioDeviceInfo> = emptyList()
                var availableCandidates: List<InputDeviceCandidate> = emptyList()
                var opened = runCatching {
                    available = audioManager.availableCommunicationDevices
                    availableCandidates = available.map(InputDeviceCandidate::from)
                    val sink = InputDeviceResolver.communicationSinkFor(target, availableCandidates)
                        ?: run { request = EarbudRequest.NO_SINK; return@runCatching false }
                    sinkInfo = available.first { it.id == sink.id }
                    val held = handedOver != null && handedOver.sinkType == sink.type && handedOver.sinkName == sink.name
                    if (held) {
                        hold.adoptCommunicationFrom(handedOver!!.route)
                        log.log("route adopt=${target.label} from the warm hold")
                        request = EarbudRequest.ADOPTED
                        true
                    } else {
                        handedOver?.route?.release()
                        audioManager.setCommunicationDevice(sinkInfo!!).also {
                            if (it) hold.markCommunicationSet()
                            request = if (it) EarbudRequest.ACCEPTED else EarbudRequest.DECLINED
                        }
                    }
                }.getOrElse { e ->
                    log.warn("setCommunicationDevice threw: ${e.javaClass.simpleName}")
                    request = EarbudRequest.THREW
                    false
                }
                if (!opened && target.type == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                    if (available.isEmpty()) {
                        available = runCatching { audioManager.availableCommunicationDevices }.getOrDefault(emptyList())
                        availableCandidates = available.map(InputDeviceCandidate::from)
                    }
                    val fallback = InputDeviceResolver.bluetoothScoFallbackFor(target, candidates, availableCandidates)
                    if (fallback != null) {
                        val (scoSource, scoSink) = fallback
                        val scoSinkInfo = available.firstOrNull { it.id == scoSink.id }
                        if (scoSinkInfo != null && infos.any { it.id == scoSource.id }) {
                            val scoOpened = runCatching {
                                val held = handedOver != null && !handedOver.route.isReleased &&
                                    handedOver.sinkType == scoSink.type && handedOver.sinkName == scoSink.name
                                if (held) {
                                    hold.adoptCommunicationFrom(handedOver!!.route)
                                    request = EarbudRequest.ADOPTED
                                    true
                                } else {
                                    handedOver?.route?.release()
                                    audioManager.setCommunicationDevice(scoSinkInfo).also {
                                        if (it) hold.markCommunicationSet()
                                        request = if (it) EarbudRequest.ACCEPTED else EarbudRequest.DECLINED
                                    }
                                }
                            }.getOrElse {
                                request = EarbudRequest.THREW
                                false
                            }
                            if (scoOpened) {
                                target = scoSource
                                sinkInfo = scoSinkInfo
                                opened = true
                                log.log("route fallback LE->SCO for ${target.label}")
                            }
                        }
                    }
                }
                if (!opened) {
                    log.warn("Bluetooth link refused for ${target.label}; staying on the earbuds")
                    handedOver?.route?.release()
                    hold.releaseCommunicationDevice()
                    reason = InputRouteReason.LINK_REFUSED
                }
            } else {
                handedOver?.route?.release()
            }
            val info = infos.firstOrNull { it.id == target.id } ?: return null
            return ResolvedRoute(
                target = target,
                info = info,
                reason = reason,
                needsBluetooth = InputDeviceResolver.needsBluetoothRoute(target),
                sink = sinkInfo,
                request = request,
            )
        }
    }

    /** The take asked for earbuds (a Bluetooth target); the phone may then only record if picked. */
    val targetBluetooth: Boolean get() = resolved.needsBluetooth

    /** The communication sink the take selected, for the one reset and for the hold. Null off Bluetooth. */
    val sink: AudioDeviceInfo? get() = resolved.sink

    /**
     * When the recorder started, so `live after N ms` can be logged. Taken by [markRecorderStarted]
     * right after `AudioRecord.startRecording()`, never earlier: the route request, the file and the
     * recorder's own start are not the user's wait (Codex code review 1).
     */
    @Volatile var startedAtMs: Long = 0L
        private set

    /** Set on the capture thread when the gate opens; the timer and the duration cap count from here. */
    @Volatile var liveAtMs: Long = 0L

    /**
     * The earbuds this take asked for have been removed (their sink left the device list). Set on
     * the route thread by [sinkWatch]; read on the capture thread. Once true the phone may record:
     * the earbuds are disconnected, which is the one case the founder's rule allows.
     */
    @Volatile var sinkGone: Boolean = false
    @Volatile private var sinkWatch: AudioDeviceCallback? = null

    /** Set when `AudioRecord.setPreferredDevice` refused at start; cleared if reset re-applies it cleanly. */
    @Volatile var preferredRefused: Boolean = false
        internal set

    /** Set on the capture thread as soon as any `AudioRecord.read` returns > 0 bytes. */
    @Volatile var anyReadReturned: Boolean = false

    @Volatile private var preferredInputSetter: ((AudioDeviceInfo) -> Boolean)? = null

    /** The route thread's deadline message for this take, removed at every end. */
    @Volatile private var deadline: Runnable? = null

    /** Pending second half of split `resetWith` (`clear -> RESET_SETTLE_MS -> select`), removed at stopWatching/close. */
    @Volatile private var resetPendingRunnable: Runnable? = null

    /** The route thread's waiting heartbeat while the Bluetooth gate is WAITING, removed on live/force/stop. */
    @Volatile private var waitingTick: Runnable? = null
    private val closed = AtomicBoolean(false)

    /** Once, after `record.startRecording()` returned. */
    fun markRecorderStarted(atMs: Long) {
        check(startedAtMs == 0L) { "the recorder start was already marked" }
        startedAtMs = atMs
    }

    /**
     * Only a Bluetooth target, or any explicit pick, names a preferred device; Auto on wired, USB or the
     * phone leaves today's behaviour untouched. A refusal is recorded and the take proceeds on whatever
     * Android routes, reported truthfully by `routedDevice`, never by the target.
     */
    fun applyPreferred(record: AudioRecord) {
        preferredInputSetter = { device -> runCatching { record.setPreferredDevice(device) }.getOrDefault(false) }
        if (!resolved.needsBluetooth && resolved.reason != InputRouteReason.PICKED) return
        val accepted = runCatching { record.setPreferredDevice(resolved.info) }.getOrDefault(false)
        if (!accepted) {
            preferredRefused = true
            log.warn("setPreferredDevice refused for ${resolved.target.label}")
            effective.markReason(InputRouteReason.PREFERRED_REFUSED)
            // The link is given back; listener ownership stays with the take so its route changes are recorded.
            hold.releaseCommunicationDevice()
        }
    }

    /**
     * Registered on the route thread, removed by the hold. A callback checks the hold before writing so
     * one already running when cleanup starts writes nothing; a callback for a dead session finds its
     * own take object, never the live one. [bytesWritten] is the take's byte count for the log line.
     */
    fun registerListener(record: AudioRecord, handler: android.os.Handler, bytesWritten: () -> Long) {
        val listener = AudioRouting.OnRoutingChangedListener { router ->
            if (hold.isReleased) return@OnRoutingChangedListener
            val device = runCatching { router.routedDevice }.getOrNull() ?: return@OnRoutingChangedListener
            effective.observe(device.type, device.productName?.toString().orEmpty())
            log.log("route change=${effective.label()} at ${bytesWritten()} bytes")
        }
        runCatching {
            record.addOnRoutingChangedListener(listener, handler)
        }.onSuccess {
            hold.markListenerSet()
            listenerSlot.set(record to listener)
        }.onFailure { log.warn("Routing listener not registered: ${it.javaClass.simpleName}") }
    }

    /** Read the final route while the recorder is still active. Null preserves the history as it stands. */
    fun observeFinal(record: AudioRecord) {
        val device = runCatching { record.routedDevice }.getOrNull() ?: return
        effective.observe(device.type, device.productName?.toString().orEmpty())
    }

    /**
     * May a read on the OBSERVED route open the gate? An earbud target that Android is routing to the
     * phone may not, unless the phone was picked or the earbuds have left: the founder's rule, applied
     * to the observation and never to the request. A route not yet observed is not refused.
     *
     * The rule binds what this app SELECTS, and is enforced at the gate. A route Android moves by itself
     * once the take is live (V7, a call taking the link) is recorded on the History card ("AirPods Pro 3,
     * then Phone") and not fought: ending a take mid-sentence would lose the words, and capture must never
     * fail (architecture: heart and limbs). Decided at Codex code review 5, 2026-09-18.
     */
    fun admissible(): Boolean =
        !targetBluetooth || phonePicked || sinkGone || effective.currentKind != InputRouteKind.PHONE

    /**
     * Watch the take's earbuds leave, on the route thread, so the gate can admit the phone once they
     * are gone (V7: Android moves the route itself within 120 ms). Registered after the session exists,
     * removed in [close].
     */
    fun watchSink(audioManager: AudioManager, handler: android.os.Handler) {
        val sink = sink ?: return
        val type = sink.type
        val name = sink.productName?.toString().orEmpty()
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
                if (removed.any { it.type == type && it.productName?.toString().orEmpty() == name }) {
                    sinkGone = true
                    log.log("route earbuds removed while ${gate.state}; the phone may record")
                }
            }
        }
        sinkWatch = callback
        runCatching { audioManager.registerAudioDeviceCallback(callback, handler) }
            .onFailure { log.warn("sink watch not registered: ${it.javaClass.simpleName}") }
        // Reconcile once: a removal between route resolution and this registration is not replayed by
        // the callback (Codex review 5). The list is read AFTER registering, so nothing can fall between.
        val stillOffered = runCatching {
            audioManager.availableCommunicationDevices.any { it.type == type && it.productName?.toString().orEmpty() == name }
        }.getOrDefault(true)
        if (!stillOffered) {
            sinkGone = true
            log.log("route earbuds already gone at start; the phone may record")
        }
    }

    /**
     * The route thread's half of going live, built with the route (#327): the deadline is cancelled and the line is
     * logged there, never on the capture thread.
     */
    private val announceLive = Runnable {
        deadline?.let { scheduler.removeCallbacks(it) }
        deadline = null
        resetPendingRunnable?.let { runCatching { scheduler.removeCallbacks(it) } }
        resetPendingRunnable = null
        stopWaitingTick()
        log.log("route live=${effective.label()} after ${liveAtMs - startedAtMs} ms " +
                "resets=${gate.resetsUsed} state=${gate.state}",
        )
    }

    private fun stopWaitingTick() {
        waitingTick?.let { runCatching { scheduler.removeCallbacks(it) } }
        waitingTick = null
    }

    /**
     * Posts [announceLive] to the route thread; prebuilt, and run by the take-event worker when it delivers this
     * take's Live (#327 review round 1), because a post takes the message queue's lock and may allocate its
     * message, which the capture thread must never do. A deadline that fires first finds the gate open and does
     * nothing.
     */
    val announceFromWorker = Runnable { scheduler.post(announceLive) }

    /**
     * Capture thread, on the read that opened the gate: one clock read and one volatile write, nothing else (#327,
     * `architecture-rules.md` RULE: protect-audio-asr-stability). The announce travels with the Live event.
     */
    fun markLive() {
        liveAtMs = SystemClock.elapsedRealtime()
    }

    @Volatile private var audioMode: AudioModeKind? = null
    @Volatile private var otherRecorder: Boolean? = null
    @Volatile private var commDevice: CommDeviceKind? = null
    @Volatile private var resetDone: Boolean? = null

    /** What this take knows about its earbuds so far (#656); null when it did not ask for any. Any thread. */
    fun earbudFacts(): EarbudFacts? {
        if (!targetBluetooth) return null
        return EarbudFacts(
            family = EarbudFamily.of(resolved.info.productName?.toString().orEmpty(), Build.MODEL.orEmpty()),
            link = EarbudLink.of(resolved.info.type),
            request = resolved.request,
            audioMode = audioMode,
            otherRecorder = otherRecorder,
            commDevice = commDevice,
            resetDone = resetDone,
            route = effective.currentKind,
            left = sinkGone,
            waitPeak = if (gate.state == LiveGate.State.FORCED) WaitPeak.of(gate.waitPeak) else null,
        )
    }

    /**
     * Route thread, OUTSIDE the session lock and never on the start path: each read is a call into the system.
     * A failed read leaves its fact unmeasured; nothing here can touch the take.
     */
    private fun readAudioState(audioManager: AudioManager, ownSessionId: Int) {
        runCatching { audioMode = AudioModeKind.of(audioManager.mode) }
        runCatching { otherRecorder = audioManager.activeRecordingConfigurations.any { it.clientAudioSessionId != ownSessionId } }
    }

    private fun readCommDevice(audioManager: AudioManager) {
        runCatching {
            val device = audioManager.communicationDevice
            commDevice = when {
                device == null -> CommDeviceKind.NONE
                EarbudLink.of(device.type) != null -> CommDeviceKind.EARBUDS
                device.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE || device.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> CommDeviceKind.PHONE
                else -> CommDeviceKind.OTHER
            }
        }
    }

    /**
     * Read the phone's audio state on the route thread and hand the facts over at once (#656): a user who gives
     * up before the deadline ends the take before its ending could carry them. Read again when a deadline passes.
     */
    fun reportEarbuds(audioManager: AudioManager, ownSessionId: Int, report: (EarbudFacts) -> Unit) {
        onDeadline = {
            readAudioState(audioManager, ownSessionId)
            readCommDevice(audioManager)
        }
        scheduler.post {
            if (closed.get()) return@post
            readAudioState(audioManager, ownSessionId)
            earbudFacts()?.let(report)
        }
    }

    /** Set before [armDeadline] posts, read on the route thread. */
    @Volatile private var onDeadline: () -> Unit = {}

    /**
     * The live deadline runs on the route thread as a clock, so a blocked read cannot starve it. First
     * miss: reset the communication device once, if the sink is still there. Second miss: proceed without
     * sound on the earbuds (FORCED), or, when the observed route is the phone with earbuds connected,
     * fail the take rather than record from the phone.
     *
     * While [stillWaiting] holds, a [WAITING_TICK_MS] heartbeat also runs on the route thread under [locked]
     * and invokes [onWaitingTick], preventing the owner's 3.0 s silence bound from preempting the 3.5 s
     * reset when `AudioRecord.read` blocks during SCO negotiation, while still detecting a frozen audio
     * process or wedged route thread.
     *
     * [locked] runs its block under the service's session lock; [stillWaiting] is the service's check
     * that this take is still the live one, recording, with the gate WAITING, evaluated inside it; [onRefused] is the
     * service's failure of the take (its `lastStartFailure` and `endTakeLocked`).
     */
    fun armDeadline(
        audioManager: AudioManager,
        locked: (() -> Unit) -> Unit,
        stillWaiting: () -> Boolean,
        onWaitingTick: () -> Unit,
        onRefused: () -> Unit,
    ) = armDeadline(
        locked = locked,
        stillWaiting = stillWaiting,
        onWaitingTick = onWaitingTick,
        onRefused = onRefused,
        performReset = { done -> reset(audioManager, locked, stillWaiting, done) },
    )

    internal fun armDeadline(
        locked: (() -> Unit) -> Unit,
        stillWaiting: () -> Boolean,
        onWaitingTick: () -> Unit,
        onRefused: () -> Unit,
        performReset: ((Boolean) -> Unit) -> Unit,
    ) {
        val tick = object : Runnable {
            override fun run() {
                locked {
                    if (closed.get() || waitingTick !== this || !stillWaiting()) {
                        if (waitingTick === this) waitingTick = null
                        return@locked
                    }
                    onWaitingTick()
                    scheduler.postDelayed(this, WAITING_TICK_MS)
                }
            }
        }
        val runnable = object : Runnable {
            override fun run() {
                if (gate.state == LiveGate.State.WAITING) onDeadline()
                locked {
                    if (!stillWaiting()) {
                        stopWaitingTick()
                        return@locked
                    }
                    when (gate.deadlinePassed()) {
                        LiveGate.DeadlineAction.NONE -> {
                            stopWaitingTick()
                            return@locked
                        }
                        LiveGate.DeadlineAction.RESET -> {
                            performReset { reset ->
                                resetDone = reset
                                log.warn("route reset=${effective.label()} performed=$reset after ${LiveGate.DEADLINE_MS} ms")
                            }
                            deadline = this
                            scheduler.postDelayed(this, LiveGate.DEADLINE_MS)
                        }
                        LiveGate.DeadlineAction.FORCE -> {
                            deadline = null
                            stopWaitingTick()
                            if (admissible() && anyReadReturned && !preferredRefused) {
                                if (gate.force()) {
                                    liveAtMs = SystemClock.elapsedRealtime()
                                    log.warn("route forced=${effective.label()} after ${liveAtMs - startedAtMs} ms")
                                }
                            } else {
                                log.warn("route refused=${effective.label()}: earbuds connected, phone would record; failing the take")
                                onRefused()
                            }
                        }
                    }
                }
            }
        }
        deadline = runnable
        scheduler.postDelayed(runnable, LiveGate.DEADLINE_MS)
        waitingTick = tick
        scheduler.post(tick)
    }

    private fun warnResetThrew(e: Throwable) {
        log.warn("communication device reset threw: ${e.javaClass.simpleName}")
    }

    private fun <T> resolveLiveSink(original: InputDeviceCandidate, access: CommunicationDeviceAccess<T>): T? =
        runCatching {
            val offered = access.offeredSinks()
            val candidates = offered.map(access::describe)
            val exactIndex = candidates.indexOfFirst {
                it.isSink && it.id == original.id && it.type == original.type && it.name == original.name
            }
            val matchedIndex = if (exactIndex >= 0) {
                exactIndex
            } else {
                val fallback = InputDeviceResolver.communicationSinkFor(original, candidates)
                if (fallback != null) candidates.indexOfFirst { it === fallback } else -1
            }
            offered.getOrNull(matchedIndex)
        }.getOrNull()

    private fun <T> refreshPreferredInput(access: CommunicationDeviceAccess<T>) {
        val inputs = runCatching { access.offeredInputs() }.getOrDefault(emptyList())
        if (inputs.isEmpty()) return
        val candidates = inputs.map(access::describe)
        val wanted = resolved.target
        val exactIndex = candidates.indexOfFirst {
            it.isSource && it.id == wanted.id && it.type == wanted.type && it.name == wanted.name
        }
        val matchedIndex = if (exactIndex >= 0) {
            exactIndex
        } else {
            candidates.indexOfFirst {
                it.isSource && it.type == wanted.type && it.name == wanted.name
            }
        }
        val freshInput = inputs.getOrNull(matchedIndex) ?: return
        val applied = runCatching { access.setPreferredInput(freshInput) }.getOrDefault(false)
        preferredRefused = !applied
    }

    /**
     * Route thread, under the session lock. Split communication-device reset: clear now, then after
     * [RESET_SETTLE_MS] re-query and select the live offered sink matching [original] (preferring an exact
     * `(isSink, id, type, name)` match, else [InputDeviceResolver.communicationSinkFor] so Samsung port-ID
     * re-enumeration re-selects the current handle rather than a stale snapshot) and refresh
     * `AudioRecord.setPreferredDevice` on the fresh input handle.
     */
    internal fun <T> resetWith(
        original: InputDeviceCandidate,
        access: CommunicationDeviceAccess<T>,
        locked: (() -> Unit) -> Unit = { it() },
        stillWaiting: () -> Boolean = { !closed.get() && gate.state == LiveGate.State.WAITING },
        onComplete: (Boolean) -> Unit = {},
    ): Boolean {
        if (resolveLiveSink(original, access) == null) {
            onComplete(false)
            return false
        }
        val cleared = runCatching { access.clear() }.onFailure(::warnResetThrew).isSuccess
        if (!cleared) {
            onComplete(false)
            return false
        }
        resetPendingRunnable?.let { runCatching { scheduler.removeCallbacks(it) } }
        val pending = object : Runnable {
            override fun run() {
                locked {
                    if (resetPendingRunnable !== this) return@locked
                    resetPendingRunnable = null
                    if (closed.get() || !stillWaiting()) {
                        onComplete(false)
                        return@locked
                    }
                    val current = resolveLiveSink(original, access) ?: run {
                        onComplete(false)
                        return@locked
                    }
                    val selected = runCatching {
                        access.select(current).also { if (it) hold.markCommunicationSet() }
                    }.getOrElse { e ->
                        warnResetThrew(e)
                        false
                    }
                    if (selected) {
                        refreshPreferredInput(access)
                    }
                    onComplete(selected)
                }
            }
        }
        resetPendingRunnable = pending
        scheduler.postDelayed(pending, RESET_SETTLE_MS)
        return true
    }

    /** Route thread, under the session lock. Clear and re-select the sink, only while it is still offered. */
    private fun reset(
        audioManager: AudioManager,
        locked: (() -> Unit) -> Unit,
        stillWaiting: () -> Boolean,
        onComplete: (Boolean) -> Unit,
    ) {
        val original = sink ?: run { onComplete(false); return }
        val originalCandidate = runCatching { InputDeviceCandidate.from(original) }.getOrNull() ?: run { onComplete(false); return }
        resetWith(
            original = originalCandidate,
            access = object : CommunicationDeviceAccess<AudioDeviceInfo> {
                override fun offeredSinks(): List<AudioDeviceInfo> = audioManager.availableCommunicationDevices
                override fun describe(device: AudioDeviceInfo): InputDeviceCandidate = InputDeviceCandidate.from(device)
                override fun clear() { audioManager.clearCommunicationDevice() }
                override fun select(device: AudioDeviceInfo): Boolean = audioManager.setCommunicationDevice(device)
                override fun offeredInputs(): List<AudioDeviceInfo> =
                    audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
                override fun setPreferredInput(device: AudioDeviceInfo): Boolean =
                    preferredInputSetter?.invoke(device) ?: true
            },
            locked = locked,
            stillWaiting = stillWaiting,
            onComplete = onComplete,
        )
    }

    /**
     * The deadline, pending reset settle, waiting heartbeat and sink watch go, under the session lock, first
     * thing at release: a late deadline, reset select, heartbeat or removal callback then finds nothing to do.
     * Idempotent; [close] runs it again.
     */
    fun stopWatching() {
        deadline?.let { runCatching { scheduler.removeCallbacks(it) } }
        deadline = null
        resetPendingRunnable?.let { runCatching { scheduler.removeCallbacks(it) } }
        resetPendingRunnable = null
        stopWaitingTick()
        sinkWatch?.let { runCatching { unregisterDeviceCallback(it) } }
        sinkWatch = null
    }

    /**
     * Everything above, then the route is released HERE, synchronously, before the session slot frees,
     * so a later start can never install a request that an earlier release still has to clear. With
     * [keepRoute] only the recorder's listener goes (it dies with the `AudioRecord`); the communication
     * ownership stays in the `RouteHold` the warm hold now carries. Idempotent.
     */
    fun close(keepRoute: Boolean) {
        if (!closed.compareAndSet(false, true)) return
        stopWatching()
        runCatching { if (keepRoute) hold.releaseListener() else hold.release() }
    }
}
