package com.envi.wispr.ui

import android.content.Context
import com.envi.wispr.cleanup.CleanupOptions
import com.envi.wispr.history.HistoryWriteQueue
import com.envi.wispr.history.RecoveryDiscardOutcome
import com.envi.wispr.recovery.FrozenRecoveryContext
import com.envi.wispr.recovery.RecoveryAudioStore
import com.envi.wispr.recovery.RecoveryDisposition
import com.envi.wispr.recovery.RecoveryRecordRef
import com.envi.wispr.recovery.RecoveryReservationHandle
import com.envi.wispr.recovery.RecoveryStore
import com.envi.wispr.recovery.RecoveryStoreFailure
import com.envi.wispr.recovery.RecoveryStoreResult
import com.envi.wispr.vocabulary.CustomTerm
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Application-owned capture protection. It owns no recorder, decoder, editor or retry timer. */
internal class RecordingProtectionOwner(
    context: Context,
    private val writes: HistoryWriteQueue,
    private val scope: CoroutineScope,
    private val store: RecoveryStore = RecoveryAudioStore(context.applicationContext),
) {
    private val preparing = AtomicBoolean()
    private val pending = ConcurrentHashMap<UUID, RecordingProtection>()

    fun begin(takeId: String, createdAtMs: Long): RecordingProtection =
        RecordingProtection(UUID.fromString(takeId), createdAtMs)

    /** Includes an arming take before it has a persistent slot, for the existing Delete all snapshot. */
    fun pendingTakeIds(): Set<UUID> = pending.keys.toSet()

    fun discardCommitted(takes: Set<UUID>) { takes.forEach { pending[it]?.discardCommitted() } }

    fun forgetDisposed(ref: RecoveryRecordRef) {
        pending[ref.identity.takeId]?.let { if (it.recordRef == ref) pending.remove(ref.identity.takeId, it) }
    }

    /** Retry only finished, unconfirmed disposition writes, never arming or native speech. */
    fun retryClosedOnWorker() { pending.values.forEach { it.retryClosedOnWorker() } }

    internal inner class RecordingProtection internal constructor(
        private val takeId: UUID,
        private val createdAtMs: Long,
    ) {
        private val lock = Any()
        private var started = false
        private var closed = false
        private var cancelled = false
        private var ending: Deferred<Boolean>? = null
        private val prepared = CompletableDeferred<Unit>()
        private val wordsOutcome = CompletableDeferred<Boolean>()
        private val discarded = CompletableDeferred<Unit>()
        @Volatile internal var recordRef: RecoveryRecordRef? = null
            private set
        @Volatile private var endingDisposition: RecoveryDisposition? = null
        private var reservation: RecoveryReservationHandle? = null
        private var discard: Deferred<RecoveryDiscardOutcome>? = null

        val potentiallyProtected: Boolean get() = synchronized(lock) { started }
        val cancelRequested: Boolean get() = synchronized(lock) { cancelled }

        fun observeWords(saved: SaveSlot, rescue: Deferred<RescueOutcome>?) =
            observeDurableWords(saved, rescue, wordsOutcome)

        /** Admission is immediate; a blocked provider gets no queued successor preparation. */
        fun arm(cleanup: CleanupOptions, effectiveTerms: List<CustomTerm>, recipeId: String, attach: (RecoveryRecordRef) -> Unit) {
            synchronized(lock) {
                if (closed || started || !preparing.compareAndSet(false, true)) return
                started = true
                pending[takeId] = this
            }
            scope.launch(Dispatchers.IO) {
                try {
                    if (synchronized(lock) { closed }) return@launch
                    val context = FrozenRecoveryContext.freeze(
                        takeId, createdAtMs, recipeId,
                        "android-pcm-s16le-16000-mono-v1", cleanup, effectiveTerms,
                    )
                    val held = when (val answer = store.reserveOnWorker(context)) {
                        is RecoveryStoreResult.Ready -> answer.value
                        RecoveryStoreResult.Busy, is RecoveryStoreResult.Unavailable -> return@launch
                    }
                    reservation = held
                    recordRef = held.ref
                    if (synchronized(lock) { closed }) return@launch
                    when (held.prepareOnWorker()) {
                        is RecoveryStoreResult.Ready -> if (!synchronized(lock) { closed }) attach(held.ref)
                        RecoveryStoreResult.Busy, is RecoveryStoreResult.Unavailable -> Unit
                    }
                } catch (_: Exception) {
                    // Protection is optional. Ordinary capture and its errors retain their existing owners.
                } finally {
                    preparing.set(false)
                    prepared.complete(Unit)
                }
            }
        }

        /** Called when Cancel wins its reservation, before any later arming callback can publish. */
        fun cancel() {
            synchronized(lock) {
                cancelled = true
                closed = true
                if (started && discard == null) discard = writes.discardTakeForGood(takeId.toString())
                discard?.let(::observeDiscard)
            }
            finish(RecoveryDisposition.DISCARDED)
        }

        private fun observeDiscard(answer: Deferred<RecoveryDiscardOutcome>) {
            answer.invokeOnCompletion { failure ->
                if (failure == null && answer.getCompleted() == RecoveryDiscardOutcome.Committed) discarded.complete(Unit)
            }
        }

        internal fun discardCommitted() {
            synchronized(lock) {
                cancelled = true
                closed = true
                discard = CompletableDeferred(RecoveryDiscardOutcome.Committed)
                discarded.complete(Unit)
            }
            finish(RecoveryDisposition.DISCARDED)
        }

        internal fun retryClosedOnWorker() {
            val state = synchronized(lock) {
                if (ending?.isCompleted != true) return
                val ref = recordRef ?: return
                val disposition = if (cancelled) RecoveryDisposition.DISCARDED else endingDisposition ?: return
                ref to disposition
            }
            val marked = store.markTerminalOnWorker(state.first, state.second)
            if (isStaleIdentity(marked)) {
                pending.remove(takeId, this)
                return
            }
            if (marked !is RecoveryStoreResult.Ready) return
            val cleaned = store.cleanupOnWorker(state.first)
            if (cleaned is RecoveryStoreResult.Ready || isStaleIdentity(cleaned)) {
                pending.remove(takeId, this)
            }
        }

        private fun isStaleIdentity(result: RecoveryStoreResult<*>): Boolean =
            result is RecoveryStoreResult.Unavailable && result.reason == RecoveryStoreFailure.STALE_IDENTITY

        /** Seal first, then settle on the application worker, which survives recorder-service teardown. */
        private fun finish(disposition: RecoveryDisposition, requiresWords: Boolean = false): Deferred<Boolean> = synchronized(lock) {
            closed = true
            ending?.let { return@synchronized it }
            if (!started) return@synchronized CompletableDeferred(true).also { ending = it }
            scope.async(Dispatchers.IO) {
                prepared.await()
                var cleanedUp = false
                try {
                    val held = reservation ?: return@async true.also { cleanedUp = true }
                    // COMPLETED decides delivery, not persistence. Keep replay eligible until actual words survive;
                    // if BOTH History and Rescue fail, release the live main claim and keep the sealed slot replayable.
                    val authorized = if (requiresWords) select<RecoveryDisposition?> {
                        wordsOutcome.onAwait { kept ->
                            when {
                                cancelRequested -> RecoveryDisposition.DISCARDED
                                kept -> disposition
                                else -> null
                            }
                        }
                        discarded.onAwait { RecoveryDisposition.DISCARDED }
                    } else if (cancelRequested) RecoveryDisposition.DISCARDED else disposition
                    if (authorized == null) {
                        held.closeOnWorker()
                        cleanedUp = true
                        return@async true
                    }
                    endingDisposition = authorized
                    val result = store.markTerminalOnWorker(held.ref, authorized)
                    val confirmed = result is RecoveryStoreResult.Ready || isStaleIdentity(result)
                    // End the live main claim even if the disposition could not be written.
                    held.closeOnWorker()
                    cleanedUp = when {
                        isStaleIdentity(result) -> true
                        result is RecoveryStoreResult.Ready -> {
                            val cleaned = store.cleanupOnWorker(held.ref)
                            cleaned is RecoveryStoreResult.Ready || isStaleIdentity(cleaned)
                        }
                        else -> false
                    }
                    confirmed
                } catch (_: Exception) {
                    runCatching { reservation?.closeOnWorker() }
                    false
                } finally {
                    reservation = null
                    if (cleanedUp) pending.remove(takeId, this@RecordingProtection)
                }
            }.also { ending = it }
        }

        /**
         * Releases the live main claim after a recoverable mid-take runtime crash without marking the slot
         * terminal or deleting encrypted audio, so AudioHistoryRecovery can replay what :audio synced.
         */
        private fun releaseForReplay(): Deferred<Boolean> = synchronized(lock) {
            closed = true
            ending?.let { return@synchronized it }
            if (!started) return@synchronized CompletableDeferred(true).also { ending = it }
            scope.async(Dispatchers.IO) {
                prepared.await()
                try {
                    val held = reservation ?: return@async true
                    held.closeOnWorker()
                    true
                } catch (_: Exception) {
                    runCatching { reservation?.closeOnWorker() }
                    false
                } finally {
                    reservation = null
                    pending.remove(takeId, this@RecordingProtection)
                }
            }.also { ending = it }
        }

        /** The terminal vocabulary is closed; adding a reason requires choosing its disposition here. */
        fun ended(reason: TerminalReason) {
            when (reason) {
                TerminalReason.CANCELLED_STARTING, TerminalReason.CANCELLED_RECORDING,
                TerminalReason.CANCELLED_PROCESSING, TerminalReason.INTERRUPTED_CANCELLING,
                TerminalReason.CAPTURE_CLOSE_UNSAFE_ON_CANCEL -> cancel()
                TerminalReason.COMPLETED -> finish(RecoveryDisposition.NO_REPLAY, requiresWords = true)
                TerminalReason.NO_SPEECH, TerminalReason.ASR_EMPTY_DESPITE_AUDIO,
                TerminalReason.ASR_EMPTY_UNMEASURED, TerminalReason.FINAL_TEXT_EMPTY,
                TerminalReason.AUDIO_BIND_FAILED, TerminalReason.ASR_BIND_FAILED,
                TerminalReason.CAPTURE_START_NO_MICROPHONE, TerminalReason.CAPTURE_START_EARBUDS_REFUSED,
                TerminalReason.CAPTURE_START_FAILED, TerminalReason.START_EXCEPTION,
                TerminalReason.CAPTURE_ENDED_BEFORE_LIVE, TerminalReason.LIVE_WAIT_DEADLINE,
                TerminalReason.INTERRUPTED_STARTING ->
                    finish(if (cancelRequested) RecoveryDisposition.DISCARDED else RecoveryDisposition.NO_REPLAY)
                TerminalReason.INTERRUPTED_RECORDING, TerminalReason.INTERRUPTED_PROCESSING,
                TerminalReason.AUDIO_PROCESS_DIED, TerminalReason.AUDIO_PROCESS_UNRESPONSIVE,
                TerminalReason.ASR_PROCESS_DIED, TerminalReason.ASR_PROCESS_UNRESPONSIVE,
                TerminalReason.CAPTURE_FAILED_MID_TAKE, TerminalReason.CAPTURE_STILL_RUNNING_AFTER_STOP,
                TerminalReason.CAPTURE_CLOSE_UNSAFE, TerminalReason.AUDIO_FILE_MISSING,
                TerminalReason.ASR_NOT_READY, TerminalReason.ASR_FAILED,
                TerminalReason.ASR_CALLBACK_EXCEPTION ->
                    if (cancelRequested) finish(RecoveryDisposition.DISCARDED) else releaseForReplay()
            }
        }

        /** A database commit suppresses replay even when a separate store-revocation write failed. */
        suspend fun awaitConfirmedEnding(): Boolean {
            val cancelledWrite = synchronized(lock) { discard }
            if (cancelledWrite != null) return cancelledWrite.await() == RecoveryDiscardOutcome.Committed
            return synchronized(lock) { ending }?.await() ?: true
        }
    }
}
