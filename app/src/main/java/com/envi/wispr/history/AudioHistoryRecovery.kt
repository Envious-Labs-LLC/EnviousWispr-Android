package com.envi.wispr.history

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.envi.wispr.asr.AsrBounds
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.audio.RecordingLimits
import com.envi.wispr.insertion.InsertionResults
import com.envi.wispr.models.ModelStorage
import com.envi.wispr.models.ModelSwapGate
import com.envi.wispr.polish.PolishEngineLabels
import com.envi.wispr.recovery.*
import com.envi.wispr.ui.RecoverySpeechClient
import com.envi.wispr.ui.RecoverySpeechTransport
import com.envi.wispr.ui.RescuedWords
import com.envi.wispr.ui.RescueOutcome
import com.envi.wispr.ui.HistorySaveObserver
import com.envi.wispr.ui.RecordingProtectionOwner
import kotlinx.coroutines.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Audio subordinate of HistoryRecoveryCoordinator. Only explicit visible-app/History events start a pass. */
internal class AudioHistoryRecovery(
    context: Context,
    private val repository: TranscriptRepository,
    private val writes: HistoryWriteQueue,
    private val words: RescuedWords,
    private val scope: CoroutineScope,
    private val recordings: RecordingProtectionOwner,
    /** The user's engine, kept for existing callers; recovery matches the recording's own `frozen.recipeId` first. */
    private val chosenEngine: suspend () -> SpeechEngine,
    private val transform: suspend (String, FrozenRecoveryContext) -> com.envi.wispr.snippets.RecoveredSnippetText,
    private val gate: ModelSwapGate = ModelSwapGate.main,
    private val store: RecoveryStore = RecoveryAudioStore(context.applicationContext),
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val isMainThread: () -> Boolean = { Looper.myLooper() == Looper.getMainLooper() },
    private val postMain: ((() -> Unit) -> Unit)? = null,
    private val deviceSupported: () -> Boolean = { com.envi.wispr.device.DeviceTier.current != com.envi.wispr.device.DeviceTier.BLOCKED },
    private val resolveEngineForRecipe: suspend (String) -> SpeechEngine? = { recipeId ->
        SpeechEngine.entries.firstOrNull { it.recipeId == recipeId }?.takeIf {
            ModelStorage.usable(context.applicationContext, it.descriptor) != null
        }
    },
    private val showRecoveredToast: () -> Unit = {
        Toast.makeText(context.applicationContext, "Recovered a recording\nSaved to History", Toast.LENGTH_LONG).show()
    },
    private val transportFactory: (
        engine: SpeechEngine,
        result: (RecoveryResult?) -> Unit,
        drained: () -> Unit,
    ) -> RecoverySpeechTransport = { engine, result, drained ->
        RecoverySpeechClient(context.applicationContext, engine = engine, scope = scope, result = result, drained = drained, gate = gate)
    },
) {
    private val application = context.applicationContext
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private var visible: Any? = null // Main-thread lifecycle identity; never an Activity.
    private val slot = RecoveryPassSlot<Pass> { onMain(it) }
    private val current: Pass? get() = slot.current
    private var transportDrained: CompletableDeferred<Unit>? = null
    private val cleanupRunning = AtomicBoolean()
    private val authenticated = ConcurrentHashMap<UUID, RecoveryRecordRef>()

    fun foregroundStarted(beforeWords: suspend () -> Boolean): AutoCloseable {
        checkMain()
        val lease = Any()
        visible = lease
        // Only start a new pass if none is mid-attempt; do not kill an in-flight reserved replay on rotation.
        if (current?.inFlightAttempt != true) {
            current?.onForegroundStopped()
            request(beforeWords)
        }
        return AutoCloseable { onMain {
            if (visible === lease) {
                visible = null
                current?.onForegroundStopped()
            }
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
                if (!deviceSupported()) return@launch
                if (!beforeWords()) return@launch
                pass.run()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Optional recovery has no generic History error or vendor prose. */ }
            finally {
                withContext(NonCancellable + mainDispatcher) { pass.client?.close() }
            }
        } }
    }

    private inner class Pass(private val visibility: Any) {
        val live = AtomicBoolean(true)
        private val preempted = AtomicBoolean(false)
        lateinit var job: Job
        /** Whether this pass's job is still running; false once it ended, ran or not. */
        val running: Boolean get() = ::job.isInitialized && job.isActive
        var client: RecoverySpeechTransport? = null // Main thread only.
        var claimed = false // Main: accepted text may save quietly after foreground/preemption ends.
        /** True after reserveAttemptOnWorker() until settlement finishes; survives onStop()/rotation. */
        @Volatile var inFlightAttempt = false
        @Volatile var take: UUID? = null
        fun wanted(): Boolean = live.get() && visible === visibility && current === this
        fun wantedForToast(): Boolean = visible != null && !preempted.get()
        fun onForegroundStopped() {
            live.set(false)
            if (!inFlightAttempt && !claimed) {
                client?.close()
                if (::job.isInitialized) job.cancel()
            }
        }
        fun close() {
            preempted.set(true)
            live.set(false)
            client?.close()
            if (!claimed && ::job.isInitialized) job.cancel()
        }

        suspend fun run() {
            recordings.retryClosedOnWorker()
            val snapshot = value(store.snapshotOnWorker()) ?: return
            val records = snapshot.ledger.slots.mapIndexedNotNull { slot, record ->
                record?.let { RecoveryRecordRef(snapshot.ledger.storeId, slot, it.identity) to it }
            }.sortedWith(compareBy<Pair<RecoveryRecordRef, RecoveryRecord>> { it.second.createdAtMs }
                .thenBy { it.first.identity.takeId.toString() })
            for ((ref, record) in records) {
                if (!withContext(mainDispatcher) { wanted() && gate.idle && transportDrained?.isCompleted != false }) return
                if (settled(ref, record)) continue
                when (record.phase) {
                    RecoveryRecordPhase.ARMABLE, RecoveryRecordPhase.WRITING, RecoveryRecordPhase.SEALED -> replay(ref)
                    RecoveryRecordPhase.RESERVED,
                    RecoveryRecordPhase.ATTEMPT_RESERVED,
                    RecoveryRecordPhase.NATIVE_CONSUMED,
                    RecoveryRecordPhase.TEXT_PENDING -> reclaimIfOrphaned(ref, record)
                    RecoveryRecordPhase.TERMINAL -> Unit
                }
            }
        }

        private suspend fun replay(ref: RecoveryRecordRef) {
            if (ref.identity.takeId in recordings.pendingTakeIds() || words.hasPendingOrStoredWords(ref.identity.takeId)) return
            val lease = value(store.sealOrphanOnWorker(ref)) ?: return
            var disposition: RecoveryDisposition? = null
            take = ref.identity.takeId
            try {
                val frozen = try {
                    lease.contextOnWorker()
                } catch (failure: RecoveryStoreException) {
                    when (failure.reason) {
                        RecoveryStoreFailure.MALFORMED,
                        RecoveryStoreFailure.UNSUPPORTED_FORMAT,
                        RecoveryStoreFailure.KEY_UNAVAILABLE -> {
                            disposition = RecoveryDisposition.NO_REPLAY
                            return
                        }
                        RecoveryStoreFailure.IO_UNAVAILABLE,
                        RecoveryStoreFailure.CRYPTO_UNAVAILABLE,
                        RecoveryStoreFailure.OWNERSHIP_UNCERTAIN,
                        RecoveryStoreFailure.CAPACITY,
                        RecoveryStoreFailure.INELIGIBLE,
                        RecoveryStoreFailure.STALE_IDENTITY -> return
                    }
                }
                if (frozen.formatProvenance != "android-pcm-s16le-16000-mono-v1") return
                // Never replay through a mismatched engine and spend/delete the backup; wait until its recipe is usable.
                SpeechEngine.entries.firstOrNull { it.recipeId == frozen.recipeId } ?: return
                val engine = resolveEngineForRecipe(frozen.recipeId) ?: return
                authenticated[ref.identity.takeId] = ref
                currentCoroutineContext().ensureActive()
                val answer = CompletableDeferred<RecoveryResult?>()
                val localDrain = CompletableDeferred<Unit>()
                var next: RecoverySpeechTransport? = null
                val admitted = withContext(mainDispatcher) {
                    if (!wanted() || !gate.idle || transportDrained?.isCompleted == false) false else {
                        transportDrained = localDrain
                        val transport = transportFactory(
                            engine,
                            { answer.complete(it) },
                            { localDrain.complete(Unit) },
                        )
                        client = transport
                        next = transport
                        val allowed = transport.admit { wanted() }
                        // Enter the foreground-stop-safe state atomically on Main BEFORE reserveAttemptOnWorker()
                        // begins, so onStop()/rotation can never race the one-shot reservation commit and lose the backup.
                        if (allowed) inFlightAttempt = true
                        allowed
                    }
                }
                if (!admitted || preempted.get()) return
                val authorization = value(lease.reserveAttemptOnWorker()) ?: run {
                    // Reservation did not commit; allow a subsequent foreground stop to stop cleanly.
                    withContext(mainDispatcher) { inFlightAttempt = false }
                    return
                }
                disposition = RecoveryDisposition.NO_REPLAY // Spent failure/preemption/empty closes quietly.
                val bound = withContext(mainDispatcher) {
                    if (preempted.get()) false else checkNotNull(next).bind(authorization)
                }
                if (!bound) return
                val result = withTimeoutOrNull(AsrBounds.LOAD_BOUND_MS + AsrBounds.requestBoundMs(RecordingLimits.MAX_DURATION_MS) + AsrBounds.DECODE_GRACE_MS) {
                    answer.await()
                } ?: return
                if (result.rawText.isBlank()) return
                val accepted = withContext(mainDispatcher) {
                    client?.close()
                    if (!preempted.get()) { claimed = true; true } else false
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
                when (withTimeoutOrNull(HistorySaveObserver.HISTORY_SAVE_BOUND_MS) { saved.await() }) {
                    is RecoverySaveOutcome.Saved -> {
                        disposition = RecoveryDisposition.TEXT_SAVED
                        withContext(mainDispatcher) {
                            if (wantedForToast()) showRecoveredToast()
                        }
                    }
                    is RecoverySaveOutcome.PreservedExisting -> disposition = RecoveryDisposition.TEXT_SAVED
                    RecoverySaveOutcome.Deleted -> disposition = RecoveryDisposition.DISCARDED
                    is RecoverySaveOutcome.Failed, null -> {
                        if (withTimeoutOrNull(HistorySaveObserver.HISTORY_SAVE_BOUND_MS) { rescue.await() } == RescueOutcome.KEPT) {
                            disposition = RecoveryDisposition.TEXT_SAVED
                        }
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    withContext(mainDispatcher) { inFlightAttempt = false; client?.close(); client = null; claimed = false }
                    withContext(Dispatchers.IO) {
                        val terminal = disposition?.let { store.markTerminalOnWorker(ref, it) is RecoveryStoreResult.Ready } == true
                        val released = lease.closeOnWorker() == RecoveryClaimRelease.RELEASED
                        authenticated.remove(ref.identity.takeId, ref)
                        if (terminal && released && store.cleanupOnWorker(ref) is RecoveryStoreResult.Ready) recordings.forgetDisposed(ref)
                    }
                    take = null
                }
            }
        }
    }

    /** Cleanup is event-driven and never creates an ASR binding or retries native speech. */
    fun requestCleanup() {
        if (!cleanupRunning.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            try {
                recordings.retryClosedOnWorker()
                val snapshot = value(store.snapshotOnWorker()) ?: return@launch
                snapshot.ledger.slots.forEachIndexed { slot, record ->
                    if (record != null) {
                        val ref = RecoveryRecordRef(snapshot.ledger.storeId, slot, record.identity)
                        if (!settled(ref, record)) reclaimIfOrphaned(ref, record)
                    }
                }
            } catch (_: Exception) { /* Unknown query/ownership defers; never infer empty/deleted. */ }
            finally { cleanupRunning.set(false) }
        }
    }

    private suspend fun reclaimIfOrphaned(ref: RecoveryRecordRef, record: RecoveryRecord) {
        val takeId = ref.identity.takeId
        if (takeId in recordings.pendingTakeIds() || authenticated.containsKey(takeId)) return
        when (record.phase) {
            RecoveryRecordPhase.RESERVED -> Unit
            RecoveryRecordPhase.ATTEMPT_RESERVED,
            RecoveryRecordPhase.NATIVE_CONSUMED,
            RecoveryRecordPhase.TEXT_PENDING -> {
                if (words.hasPendingOrStoredWords(takeId)) return
            }
            RecoveryRecordPhase.ARMABLE,
            RecoveryRecordPhase.WRITING,
            RecoveryRecordPhase.SEALED,
            RecoveryRecordPhase.TERMINAL -> return
        }
        if (store.reclaimOrphanOnWorker(ref) is RecoveryStoreResult.Ready) recordings.forgetDisposed(ref)
    }

    private suspend fun settled(ref: RecoveryRecordRef, record: RecoveryRecord): Boolean {
        val disposition = when {
            repository.isTakeDeleted(ref.identity.takeId.toString()) -> RecoveryDisposition.DISCARDED
            repository.hasSavedWords(ref.identity.takeId.toString()) -> RecoveryDisposition.TEXT_SAVED
            record.phase == RecoveryRecordPhase.TERMINAL -> record.disposition
            else -> null
        } ?: return false
        if (store.markTerminalOnWorker(ref, disposition) is RecoveryStoreResult.Ready &&
            store.cleanupOnWorker(ref) is RecoveryStoreResult.Ready) recordings.forgetDisposed(ref)
        return true
    }

    private fun <T> value(result: RecoveryStoreResult<T>): T? = when (result) {
        is RecoveryStoreResult.Ready -> result.value
        RecoveryStoreResult.Busy, is RecoveryStoreResult.Unavailable -> null // Defer, never claim an empty successful scan.
    }
    private fun checkMain() = check(isMainThread())
    private fun onMain(action: () -> Unit) {
        if (isMainThread()) action() else postMain?.invoke(action) ?: run { mainHandler.post(action) }
    }
}
