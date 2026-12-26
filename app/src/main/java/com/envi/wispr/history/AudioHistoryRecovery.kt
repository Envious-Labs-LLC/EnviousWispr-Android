package com.envi.wispr.history

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import com.envi.wispr.asr.AsrBounds
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.audio.RecordingLimits
import com.envi.wispr.insertion.InsertionResults
import com.envi.wispr.models.ModelStorage
import com.envi.wispr.models.ModelSwapGate
import com.envi.wispr.polish.PolishEngineLabels
import com.envi.wispr.recovery.*
import com.envi.wispr.ui.RecoverySpeechClient
import com.envi.wispr.ui.RescuedWords
import com.envi.wispr.ui.RescueOutcome
import com.envi.wispr.ui.HistorySaveObserver
import com.envi.wispr.ui.RecordingProtectionOwner
import kotlinx.coroutines.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal interface RecoveryReplayLeasePort {
    fun contextOnWorker(): FrozenRecoveryContext
    fun reserveAttemptOnWorker(): RecoveryStoreResult<RecoveryReplayRef>
    fun closeOnWorker(): RecoveryClaimRelease
}

internal interface RecoveryStorePort {
    fun snapshotOnWorker(): RecoveryStoreResult<RecoveryStoreSnapshot>
    fun sealOrphanOnWorker(ref: RecoveryRecordRef): RecoveryStoreResult<RecoveryReplayLeasePort>
    fun markTerminalOnWorker(ref: RecoveryRecordRef, disposition: RecoveryDisposition): RecoveryStoreResult<Unit>
    fun cleanupOnWorker(ref: RecoveryRecordRef): RecoveryStoreResult<Unit>
}

internal interface RecoveryReplayClientPort : AutoCloseable {
    fun start(wanted: () -> Boolean): Boolean
}

internal interface RecoveryProtectionPort {
    fun retryClosedOnWorker()
    fun pendingTakeIds(): Set<UUID>
    fun forgetDisposed(ref: RecoveryRecordRef)
}

@VisibleForTesting
internal class AudioHistoryRecoverySeams(
    val store: RecoveryStorePort,
    val protection: RecoveryProtectionPort,
    val isMainThread: () -> Boolean,
    val postToMain: (() -> Unit) -> Unit,
    val resolveEngine: suspend () -> SpeechEngine?,
    val createReplayClient: (
        replay: RecoveryReplayRef,
        engine: SpeechEngine,
        result: (RecoveryResult?) -> Unit,
        drained: () -> Unit,
    ) -> RecoveryReplayClientPort,
    val notifyRecovered: () -> Unit = {},
    val deviceTierBlocked: () -> Boolean = { false },
    val replayTimeoutMs: Long = 5_000L,
    val saveTimeoutMs: Long = 5_000L,
)

/** Audio subordinate of HistoryRecoveryCoordinator. Only explicit visible-app/History events start a pass. */
internal class AudioHistoryRecovery(
    context: Context,
    private val repository: TranscriptRepository,
    private val writes: HistoryWriteQueue,
    private val words: RescuedWords,
    private val scope: CoroutineScope,
    private val recordings: RecordingProtectionOwner,
    /** The user's engine, read when a replay starts; recordings made by either engine play through it (#644). */
    private val chosenEngine: suspend () -> SpeechEngine,
    private val transform: suspend (String, FrozenRecoveryContext) -> com.envi.wispr.snippets.RecoveredSnippetText,
    private val gate: ModelSwapGate = ModelSwapGate.main,
    @param:VisibleForTesting
    private val seams: AudioHistoryRecoverySeams? = null,
) {
    private val application by lazy { context.applicationContext }
    private val androidStore by lazy { RecoveryAudioStore(application) }
    private val store: RecoveryStorePort = seams?.store ?: object : RecoveryStorePort {
        override fun snapshotOnWorker(): RecoveryStoreResult<RecoveryStoreSnapshot> = androidStore.snapshotOnWorker()
        override fun sealOrphanOnWorker(ref: RecoveryRecordRef): RecoveryStoreResult<RecoveryReplayLeasePort> =
            when (val result = androidStore.sealOrphanOnWorker(ref)) {
                is RecoveryStoreResult.Ready -> RecoveryStoreResult.Ready(object : RecoveryReplayLeasePort {
                    override fun contextOnWorker(): FrozenRecoveryContext = result.value.contextOnWorker()
                    override fun reserveAttemptOnWorker(): RecoveryStoreResult<RecoveryReplayRef> = result.value.reserveAttemptOnWorker()
                    override fun closeOnWorker(): RecoveryClaimRelease = result.value.closeOnWorker()
                })
                RecoveryStoreResult.Busy -> RecoveryStoreResult.Busy
                is RecoveryStoreResult.Unavailable -> result
            }

        override fun markTerminalOnWorker(ref: RecoveryRecordRef, disposition: RecoveryDisposition): RecoveryStoreResult<Unit> =
            androidStore.markTerminalOnWorker(ref, disposition)

        override fun cleanupOnWorker(ref: RecoveryRecordRef): RecoveryStoreResult<Unit> =
            androidStore.cleanupOnWorker(ref)
    }
    private val protection: RecoveryProtectionPort = seams?.protection ?: object : RecoveryProtectionPort {
        override fun retryClosedOnWorker() = recordings.retryClosedOnWorker()
        override fun pendingTakeIds(): Set<UUID> = recordings.pendingTakeIds()
        override fun forgetDisposed(ref: RecoveryRecordRef) = recordings.forgetDisposed(ref)
    }
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var visible: Any? = null // Main-thread lifecycle identity; never an Activity.
    private val slot = RecoveryPassSlot<Pass> { onMain(it) }
    private val current: Pass? get() = slot.current
    private var transportDrained: CompletableDeferred<Unit>? = null
    private val cleanupRunning = AtomicBoolean()
    @Volatile private var cleanupJob: Job? = null
    private val authenticated = ConcurrentHashMap<UUID, RecoveryRecordRef>()

    @VisibleForTesting
    internal fun currentPassJobForTest(): Job? = current?.let { if (it.hasJob()) it.job else null }

    @VisibleForTesting
    internal fun cleanupJobForTest(): Job? = cleanupJob

    fun foregroundStarted(beforeWords: suspend () -> Boolean): AutoCloseable {
        checkMain()
        val lease = Any()
        visible = lease
        current?.close()
        request(beforeWords)
        return AutoCloseable { onMain {
            if (visible === lease) { visible = null; current?.close() }
        } }
    }

    fun historyOpened(beforeWords: suspend () -> Boolean) { checkMain(); request(beforeWords) }
    /**
     * Whether a recovery pass or its transport is still running (#611: the rating card waits for it). Read from the
     * pass's job: [current] empties on the main thread just after the job ends, so it can trail the job briefly.
     */
    val busy: Boolean get() = current?.running == true || transportDrained?.isCompleted == false
    fun recordAdmitted() { checkMain(); current?.close() }
    fun authenticatedRefs(): Set<RecoveryRecordRef> = authenticated.values.toSet()
    fun deleted(takes: Set<UUID>) {
        current?.let { pass -> if (pass.take in takes) { pass.live.set(false); onMain { pass.close() } } }
    }

    private fun request(beforeWords: suspend () -> Boolean) {
        val lease = visible ?: return
        // The slot empties when the pass's job ends (#612): after its wrapper exits, or, if it never began, once the
        // cancelled start is dispatched (its body and finally are skipped).
        if (!slot.vacant() || transportDrained?.isCompleted == false || !gate.idle) return
        val pass = Pass(lease)
        pass.job = slot.hold(pass) { scope.launch(Dispatchers.IO) {
            try {
                val blocked = seams?.deviceTierBlocked?.invoke()
                    ?: (com.envi.wispr.device.DeviceTier.current == com.envi.wispr.device.DeviceTier.BLOCKED)
                if (blocked) return@launch
                if (!beforeWords()) return@launch
                pass.run()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Optional recovery has no generic History error or vendor prose. */ }
            finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) { pass.client?.close() }
            }
        } }
    }

    private inner class Pass(private val visibility: Any) {
        val live = AtomicBoolean(true)
        lateinit var job: Job
        fun hasJob(): Boolean = ::job.isInitialized
        /** Whether this pass's job is still running; false once it ended, ran or not. */
        val running: Boolean get() = ::job.isInitialized && job.isActive
        var client: RecoveryReplayClientPort? = null // Main thread only.
        var claimed = false // Main: accepted text may save quietly after foreground/preemption ends.
        @Volatile var take: UUID? = null
        fun wanted(): Boolean = live.get() && visible === visibility && current === this
        fun close() { live.set(false); client?.close(); if (!claimed) job.cancel() }

        suspend fun run() {
            protection.retryClosedOnWorker()
            val snapshot = value(store.snapshotOnWorker()) ?: return
            val records = snapshot.ledger.slots.mapIndexedNotNull { slot, record ->
                record?.let { RecoveryRecordRef(snapshot.ledger.storeId, slot, it.identity) to it }
            }.sortedWith(compareBy<Pair<RecoveryRecordRef, RecoveryRecord>> { it.second.createdAtMs }
                .thenBy { it.first.identity.takeId.toString() })
            for ((ref, record) in records) {
                if (!withContext(Dispatchers.Main.immediate) { wanted() && gate.idle && transportDrained?.isCompleted != false }) return
                if (settled(ref, record)) continue
                when (record.phase) {
                    RecoveryRecordPhase.ARMABLE, RecoveryRecordPhase.WRITING, RecoveryRecordPhase.SEALED -> replay(ref)
                    RecoveryRecordPhase.RESERVED, RecoveryRecordPhase.ATTEMPT_RESERVED,
                    RecoveryRecordPhase.NATIVE_CONSUMED, RecoveryRecordPhase.TEXT_PENDING,
                    RecoveryRecordPhase.TERMINAL -> Unit
                }
            }
        }

        private suspend fun replay(ref: RecoveryRecordRef) {
            if (ref.identity.takeId in protection.pendingTakeIds() || words.hasPendingOrStoredWords(ref.identity.takeId)) return
            val engine = (if (seams != null) seams.resolveEngine() else SpeechEngine.resolve(chosenEngine()) { ModelStorage.usable(application, it.descriptor) }?.engine)
                ?: return
            val lease = value(store.sealOrphanOnWorker(ref)) ?: return
            var disposition: RecoveryDisposition? = null
            take = ref.identity.takeId
            try {
                val frozen = lease.contextOnWorker()
                if (SpeechEngine.entries.none { it.recipeId == frozen.recipeId } || frozen.formatProvenance != "android-pcm-s16le-16000-mono-v1") return
                authenticated[ref.identity.takeId] = ref
                currentCoroutineContext().ensureActive()
                if (!withContext(Dispatchers.Main.immediate) { wanted() && gate.idle }) return
                val authorization = value(lease.reserveAttemptOnWorker()) ?: return
                disposition = RecoveryDisposition.NO_REPLAY // Spent failure/preemption/empty closes quietly.
                val answer = CompletableDeferred<RecoveryResult?>()
                val localDrain = CompletableDeferred<Unit>()
                val started = withContext(Dispatchers.Main.immediate) {
                    if (!wanted() || transportDrained?.isCompleted == false) false else {
                        transportDrained = localDrain
                        val next = seams?.createReplayClient?.invoke(
                            authorization,
                            engine,
                            { answer.complete(it) },
                            { localDrain.complete(Unit) },
                        ) ?: object : RecoveryReplayClientPort {
                            private val real = RecoverySpeechClient(
                                application, authorization, engine, scope,
                                result = { answer.complete(it) }, drained = { localDrain.complete(Unit) },
                            )
                            override fun start(wanted: () -> Boolean): Boolean = real.start(wanted)
                            override fun close() = real.close()
                        }
                        client = next
                        next.start { wanted() }
                    }
                }
                if (!started) return
                val replayTimeout = seams?.replayTimeoutMs
                    ?: (AsrBounds.LOAD_BOUND_MS + AsrBounds.requestBoundMs(RecordingLimits.MAX_DURATION_MS) + AsrBounds.DECODE_GRACE_MS)
                val result = withTimeoutOrNull(replayTimeout) {
                    answer.await()
                } ?: return
                if (result.rawText.isBlank()) return
                val accepted = withContext(Dispatchers.Main.immediate) {
                    client?.close()
                    if (wanted()) { claimed = true; true } else false
                }
                if (!accepted) return
                disposition = null // Produced text/input stays retained while either write may still settle.
                val final = try { transform(result.rawText, frozen) }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (_: Exception) { com.envi.wispr.snippets.RecoveredSnippetText(result.rawText, null) }
                val row = TranscriptEntity(originalText = result.rawText, finalText = final.text.ifBlank { result.rawText },
                    snippetWordSpacing = final.wordSpacing,
                    createdAtMs = frozen.createdAtMs, durationMs = result.durationMs,
                    speechEngine = result.model.displayName, polishEngine = PolishEngineLabels.OFF,
                    polishLatencyMs = 0L, insertionResult = InsertionResults.HISTORY_ONLY,
                    recovered = true, takeId = ref.identity.takeId.toString(),
                    recoveryStartSample = result.firstSample, recoveryPartial = result.partial,
                    recoveryModelIdentity = result.model.storedIdentity())
                val saved = writes.saveRecovered(row)
                val rescue = words.keepRecovered(RecoveredWordsRecord(row, result.sampleCount), saved)
                val saveTimeout = seams?.saveTimeoutMs ?: HistorySaveObserver.HISTORY_SAVE_BOUND_MS
                when (withTimeoutOrNull(saveTimeout) { saved.await() }) {
                    is RecoverySaveOutcome.Saved -> {
                        disposition = RecoveryDisposition.TEXT_SAVED
                        withContext(Dispatchers.Main.immediate) {
                            if (wanted()) {
                                seams?.notifyRecovered?.invoke()
                                    ?: Toast.makeText(application, "Recovered a recording\nSaved to History", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                    is RecoverySaveOutcome.PreservedExisting -> disposition = RecoveryDisposition.TEXT_SAVED
                    RecoverySaveOutcome.Deleted -> disposition = RecoveryDisposition.DISCARDED
                    is RecoverySaveOutcome.Failed, null -> {
                        if (withTimeoutOrNull(saveTimeout) { rescue.await() } == RescueOutcome.KEPT) {
                            disposition = RecoveryDisposition.TEXT_SAVED
                        }
                    }
                }
            } finally {
                // Keep all cleanup inside a single NonCancellable block so preemption cancellation does not abort
                // between dispatchers before releasing the claim lease and clearing authenticated state.
                withContext(NonCancellable) {
                    withContext(Dispatchers.Main.immediate) { client?.close(); client = null; claimed = false }
                    withContext(Dispatchers.IO) {
                        val terminal = disposition?.let { store.markTerminalOnWorker(ref, it) is RecoveryStoreResult.Ready } == true
                        val released = lease.closeOnWorker() == RecoveryClaimRelease.RELEASED
                        authenticated.remove(ref.identity.takeId, ref)
                        if (terminal && released && store.cleanupOnWorker(ref) is RecoveryStoreResult.Ready) protection.forgetDisposed(ref)
                    }
                    take = null
                }
            }
        }
    }

    /** Cleanup is event-driven and never creates an ASR binding or retries native speech. */
    fun requestCleanup() {
        if (!cleanupRunning.compareAndSet(false, true)) return
        try {
            cleanupJob = scope.launch(Dispatchers.IO) {
                try {
                    protection.retryClosedOnWorker()
                    val snapshot = value(store.snapshotOnWorker()) ?: return@launch
                    snapshot.ledger.slots.forEachIndexed { slot, record ->
                        record?.let { settled(RecoveryRecordRef(snapshot.ledger.storeId, slot, it.identity), it) }
                    }
                } catch (_: Exception) { /* Unknown query/ownership defers; never infer empty/deleted. */ }
                finally { cleanupRunning.set(false) }
            }
        } catch (t: Throwable) {
            cleanupRunning.set(false)
            throw t
        }
    }

    private suspend fun settled(ref: RecoveryRecordRef, record: RecoveryRecord): Boolean {
        val disposition = when {
            repository.isTakeDeleted(ref.identity.takeId.toString()) -> RecoveryDisposition.DISCARDED
            repository.hasSavedWords(ref.identity.takeId.toString()) -> RecoveryDisposition.TEXT_SAVED
            record.phase == RecoveryRecordPhase.TERMINAL -> record.disposition
            else -> null
        } ?: return false
        if (store.markTerminalOnWorker(ref, disposition) is RecoveryStoreResult.Ready &&
            store.cleanupOnWorker(ref) is RecoveryStoreResult.Ready) protection.forgetDisposed(ref)
        return true
    }

    private fun <T> value(result: RecoveryStoreResult<T>): T? = when (result) {
        is RecoveryStoreResult.Ready -> result.value
        RecoveryStoreResult.Busy, is RecoveryStoreResult.Unavailable -> null // Defer, never claim an empty successful scan.
    }
    private fun checkMain() = check(seams?.isMainThread?.invoke() ?: (Looper.myLooper() == Looper.getMainLooper()))
    private fun onMain(action: () -> Unit) {
        val isMain = seams?.isMainThread?.invoke() ?: (Looper.myLooper() == Looper.getMainLooper())
        if (isMain) action() else seams?.postToMain?.invoke(action) ?: main.post { action() }
    }
}
