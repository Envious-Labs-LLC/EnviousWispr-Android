package com.envi.wispr.history

import android.content.Context
import com.envi.wispr.recovery.*
import com.envi.wispr.ui.RecordingProtectionOwner
import com.envi.wispr.ui.RescuedWords
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/** Existing History transactions own deletion; protected identities extend their snapshot and cleanup. */
internal class ProtectedHistoryDeletion(
    context: Context,
    private val repository: TranscriptRepository,
    private val words: RescuedWords,
    private val recordings: RecordingProtectionOwner,
    private val audio: AudioHistoryRecovery,
    private val store: RecoveryStore = RecoveryAudioStore(context.applicationContext),
) {

    suspend fun delete(row: TranscriptEntity) = withContext(Dispatchers.IO) {
        words.deleting(row.takeId) { repository.delete(row) }
        row.takeId?.let { id -> canonical(id)?.let { committed(setOf(it)) } }
    }

    suspend fun deleteAll() = withContext(Dispatchers.IO) {
        // Authenticate orphan envelopes before the DB transaction; no provider call under its write lock.
        val verified = verifiedIdentities()
        val deleted = words.clearingWithSnapshot { wordSnapshot ->
            repository.deleteAllWithSnapshot { rowIds ->
                // Room owns this snapshot point: new row writers cannot commit before deletion finishes.
                val live = recordings.pendingTakeIds().map(UUID::toString).toSet() +
                    audio.authenticatedRefs().map { it.identity.takeId.toString() }
                val known = verified + rowIds + live
                val latest = snapshot() // Metadata only, nonblocking. A new unknown occupant refuses/rolls back.
                val nonReplayable = latest?.ledger?.slots?.filterNotNull()?.mapNotNull {
                    val id = it.identity.takeId.toString()
                    when {
                        id in known -> null
                        it.phase == RecoveryRecordPhase.RESERVED ||
                            it.phase == RecoveryRecordPhase.TERMINAL ||
                            it.keyStage != RecoveryKeyStage.SETTLED -> id
                        else -> throw HistoryDeletionUnavailable()
                    }
                }.orEmpty()
                wordSnapshot() + known + nonReplayable
            }
        }
        committed(deleted.mapNotNull(::canonical).toSet())
    }

    private fun verifiedIdentities(): Set<String> {
        val known = (recordings.pendingTakeIds().map(UUID::toString) +
            audio.authenticatedRefs().map { it.identity.takeId.toString() }).toMutableSet()
        val initial = snapshot() ?: return known
        initial.ledger.slots.forEachIndexed { slot, record ->
            if (record != null && record.identity.takeId.toString() !in known) {
                val ref = RecoveryRecordRef(initial.ledger.storeId, slot, record.identity)
                val takeId = record.identity.takeId.toString()
                if (record.phase == RecoveryRecordPhase.TERMINAL) {
                    when (val cleaned = store.cleanupOnWorker(ref)) {
                        is RecoveryStoreResult.Ready -> return@forEachIndexed
                        RecoveryStoreResult.Busy -> throw HistoryDeletionUnavailable()
                        is RecoveryStoreResult.Unavailable -> when (cleaned.reason) {
                            RecoveryStoreFailure.STALE_IDENTITY -> return@forEachIndexed
                            RecoveryStoreFailure.KEY_UNAVAILABLE,
                            RecoveryStoreFailure.MALFORMED,
                            RecoveryStoreFailure.UNSUPPORTED_FORMAT,
                            RecoveryStoreFailure.CRYPTO_UNAVAILABLE,
                            RecoveryStoreFailure.INELIGIBLE -> {
                                known += takeId
                                return@forEachIndexed
                            }
                            RecoveryStoreFailure.IO_UNAVAILABLE,
                            RecoveryStoreFailure.OWNERSHIP_UNCERTAIN,
                            RecoveryStoreFailure.CAPACITY -> throw HistoryDeletionUnavailable()
                        }
                    }
                }
                if (record.phase == RecoveryRecordPhase.RESERVED || record.keyStage != RecoveryKeyStage.SETTLED) {
                    known += takeId
                    return@forEachIndexed
                }
                when (val proof = store.authenticateTakeOnWorker(ref)) {
                    is RecoveryStoreResult.Ready -> known += proof.value.toString()
                    RecoveryStoreResult.Busy -> throw HistoryDeletionUnavailable()
                    is RecoveryStoreResult.Unavailable -> when (proof.reason) {
                        RecoveryStoreFailure.MALFORMED,
                        RecoveryStoreFailure.UNSUPPORTED_FORMAT,
                        RecoveryStoreFailure.KEY_UNAVAILABLE,
                        RecoveryStoreFailure.INELIGIBLE,
                        RecoveryStoreFailure.STALE_IDENTITY -> known += takeId
                        RecoveryStoreFailure.IO_UNAVAILABLE,
                        RecoveryStoreFailure.CRYPTO_UNAVAILABLE,
                        RecoveryStoreFailure.OWNERSHIP_UNCERTAIN,
                        RecoveryStoreFailure.CAPACITY -> throw HistoryDeletionUnavailable()
                    }
                }
            }
        }
        return known
    }

    private fun snapshot(): RecoveryStoreSnapshot? = when (val answer = store.snapshotForDeletionOnWorker()) {
        is RecoveryStoreResult.Ready -> answer.value
        RecoveryStoreResult.Busy, is RecoveryStoreResult.Unavailable -> throw HistoryDeletionUnavailable()
    }

    private fun committed(ids: Set<UUID>) {
        recordings.discardCommitted(ids)
        audio.deleted(ids)
        // A confirmed DB deletion suppresses every late save/replay even if physical cleanup defers.
        val current = when (val answer = store.snapshotForDeletionOnWorker()) {
            is RecoveryStoreResult.Ready -> answer.value ?: return
            RecoveryStoreResult.Busy, is RecoveryStoreResult.Unavailable -> return
        }
        current.ledger.slots.forEachIndexed { slot, record ->
            if (record != null && record.identity.takeId in ids) {
                val ref = RecoveryRecordRef(current.ledger.storeId, slot, record.identity)
                val marked = store.markTerminalOnWorker(ref, RecoveryDisposition.DISCARDED)
                val cleaned = if (marked is RecoveryStoreResult.Ready) store.cleanupOnWorker(ref) else marked
                if (cleaned is RecoveryStoreResult.Ready ||
                    (cleaned is RecoveryStoreResult.Unavailable && cleaned.reason == RecoveryStoreFailure.STALE_IDENTITY)
                ) {
                    recordings.forgetDisposed(ref)
                }
            }
        }
    }

    private fun canonical(value: String): UUID? = runCatching {
        UUID.fromString(value).takeIf { it.toString() == value }
    }.getOrNull()
}

internal class HistoryDeletionUnavailable : IllegalStateException("Couldn't delete history. Please try again.")
