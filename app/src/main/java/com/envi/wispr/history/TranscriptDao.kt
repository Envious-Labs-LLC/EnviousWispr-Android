package com.envi.wispr.history

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.envi.wispr.insertion.InsertionResults
import com.envi.wispr.polish.PolishEngineLabels
import kotlinx.coroutines.flow.Flow

@Dao
internal interface TranscriptDao {
    @Query("SELECT * FROM transcripts ORDER BY kept DESC, createdAtMs DESC, id DESC")
    fun observeAll(): Flow<List<TranscriptEntity>>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(transcript: TranscriptEntity): Long

    @Update(onConflict = OnConflictStrategy.ABORT)
    suspend fun updateRecovered(transcript: TranscriptEntity): Int

    @Query("UPDATE transcripts SET kept = :kept WHERE id = :id")
    suspend fun setKept(id: Long, kept: Boolean)

    @Delete
    suspend fun delete(transcript: TranscriptEntity)

    /** The row a take wrote, if any (#288). */
    @Query("SELECT * FROM transcripts WHERE takeId = :takeId LIMIT 1")
    suspend fun findByTakeId(takeId: String): TranscriptEntity?

    @Query("DELETE FROM transcripts")
    suspend fun deleteAll()

    /** Marks takes whose words the user deleted (#288); a take marked twice stays one mark. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertDeletedTakes(takes: List<DeletedTake>)

    @Query("SELECT EXISTS(SELECT 1 FROM deleted_takes WHERE takeId = :takeId)")
    suspend fun isTakeDeleted(takeId: String): Boolean

    /**
     * When each delivered dictation was made (#611): completed, not interrupted, dated no later than [nowMs], and
     * committed or pasted into the editor. An allowlist, so a new outcome is not counted until it is named here:
     * the stale-unrouted recovery (`delivery_unknown`), a history-only audio recovery and every clipboard copy are
     * out. A copy to the clipboard as the designed destination is stored exactly like a fallback copy, so it is
     * not counted either: a clipboard-only user is not asked and keeps What's New's Rate button. No limit, so an
     * older day is never hidden behind recent rows.
     */
    @Query(
        "SELECT createdAtMs FROM transcripts WHERE status = '${TranscriptEntity.STATUS_COMPLETED}' " +
            "AND interrupted = 0 AND createdAtMs <= :nowMs AND insertionResult IN " +
            "('${InsertionResults.COMMITTED}', '${InsertionResults.PASTED}')",
    )
    suspend fun deliveredCreatedAtMs(nowMs: Long): List<Long>

    @Query("SELECT takeId FROM transcripts WHERE takeId IS NOT NULL")
    suspend fun rowTakeIds(): List<String>

    @Query("DELETE FROM transcripts WHERE id = :id")
    suspend fun deleteById(id: Long): Int

    /**
     * Removes rows written by an older build for a dictation that produced no words.
     *
     * Nothing writes either status any more — the session owner deletes its own draft instead — so
     * this exists for the rows already on a phone. It matches on STATUS alone rather than on empty
     * text, because a draft row in flight is also textless and is not finished being written.
     */
    @Query(
        "DELETE FROM transcripts WHERE status IN " +
            "('${TranscriptEntity.STATUS_NO_SPEECH}', '${TranscriptEntity.STATUS_CANCELED}')",
    )
    suspend fun deleteWordlessRows(): Int

    @Query(
        "UPDATE transcripts SET status = :status, stateChangedAtMs = :stateChangedAtMs, " +
            "insertionResult = COALESCE(:insertionResult, insertionResult), " +
            "interrupted = :interrupted " +
            "WHERE id = :id",
    )
    suspend fun updateStatus(id: Long, status: String, stateChangedAtMs: Long, interrupted: Boolean = false, insertionResult: String? = null): Int

    @Query(
        "UPDATE transcripts SET originalText = :originalText, finalText = :finalText, " +
            "speechEngine = :speechEngine, polishEngine = :polishEngine, " +
            "polishLatencyMs = :polishLatencyMs, insertionResult = :insertionResult, " +
            "polishReason = :polishReason, polishStatus = :polishStatus, polishContext = :polishContext, " +
            "captureDevice = :captureDevice, snippetWordSpacing = :snippetWordSpacing, " +
            "liveAfterMs = COALESCE(:liveAfterMs, liveAfterMs), asrMs = COALESCE(:asrMs, asrMs), " +
            "durationMs = :durationMs, status = :status, stateChangedAtMs = :stateChangedAtMs, interrupted = :interrupted " +
            "WHERE id = :id",
    )
    suspend fun finalize(
        id: Long,
        originalText: String,
        finalText: String,
        speechEngine: String,
        polishEngine: String,
        polishLatencyMs: Long,
        insertionResult: String,
        durationMs: Long,
        stateChangedAtMs: Long,
        polishReason: String,
        polishStatus: Int,
        polishContext: String,
        captureDevice: String,
        status: String = TranscriptEntity.STATUS_READY_FOR_INSERTION,
        interrupted: Boolean = false,
        /** Null keeps the row's value (#378 D8): a writer that did not measure a timing never erases one. */
        liveAfterMs: Long? = null,
        asrMs: Long? = null,
        snippetWordSpacing: Boolean? = null,
    ): Int

    @Query(
            "UPDATE transcripts SET status = :status, insertionResult = :result, stateChangedAtMs = :stateChangedAtMs, interrupted = :interrupted, " +
            "insertionMs = COALESCE(:insertionMs, insertionMs), endToEndMs = COALESCE(:endToEndMs, endToEndMs) " +
            "WHERE id = :id AND status IN ('${TranscriptEntity.STATUS_READY_FOR_INSERTION}', " +
            "'${TranscriptEntity.STATUS_SAVED_UNROUTED}') AND insertionResult = 'pending'",
    )
    suspend fun finalizeInsertionOutcome(
        id: Long,
        status: String,
        result: String,
        stateChangedAtMs: Long,
        interrupted: Boolean = false,
        /** The accepted insertion's request to its ending (#378 D8); null when nothing was handed to insertion. */
        insertionMs: Long? = null,
        /** Accepted to this ending (#378 D8); null when not measured. */
        endToEndMs: Long? = null,
    ): Int

    /** A take that died while recording never reached insertion: nothing was attempted. */
    @Query(
        "UPDATE transcripts SET status = '${TranscriptEntity.STATUS_INTERRUPTED}', " +
            "insertionResult = 'not_attempted', stateChangedAtMs = :nowMs, interrupted = 1 " +
            "WHERE stateChangedAtMs <= :cutoffMs AND status = '${TranscriptEntity.STATUS_DRAFT}'",
    )
    suspend fun recoverStaleDrafts(cutoffMs: Long, nowMs: Long): Int

    /**
     * A take that died after it stopped recording and before its save landed (#277): its words may already have
     * been handed to insertion, because insertion never waits on this row, so the honest reading is delivery
     * unknown, never "not attempted".
     */
    @Query(
        "UPDATE transcripts SET status = '${TranscriptEntity.STATUS_INTERRUPTED}', " +
            "insertionResult = '${InsertionResults.DELIVERY_UNKNOWN}', stateChangedAtMs = :nowMs, interrupted = 1 " +
            "WHERE stateChangedAtMs <= :cutoffMs AND status = '${TranscriptEntity.STATUS_PROCESSING}'",
    )
    suspend fun recoverStaleProcessingRows(cutoffMs: Long, nowMs: Long): Int

    /**
     * CR-P1-4b: after rescued finished words have been recovered, promotes any remaining interrupted
     * pre-polish raw checkpoints (`finalText == ''`, `originalText != ''`) so History shows and copies them.
     */
    @Query(
        "UPDATE transcripts SET finalText = originalText " +
            "WHERE status = '${TranscriptEntity.STATUS_INTERRUPTED}' AND finalText = '' AND originalText != ''",
    )
    suspend fun promoteInterruptedRawCheckpoints(): Int

    /**
     * A scheduled handoff's row, promoted from neutral to ready AFTER the handoff and never awaited (#235):
     * conditional, so an outcome that already landed wins and this updates nothing.
     */
    @Query(
        "UPDATE transcripts SET status = '${TranscriptEntity.STATUS_READY_FOR_INSERTION}', stateChangedAtMs = :nowMs " +
            "WHERE id = :id AND status = '${TranscriptEntity.STATUS_SAVED_UNROUTED}' AND insertionResult = 'pending'",
    )
    suspend fun promoteUnroutedToReady(id: Long, nowMs: Long): Int

    /**
     * A neutral row that outlived the cutoff: its words are kept, and no route was recorded, so the
     * honest reading is delivery unknown, never an interrupted paste (#235).
     */
    @Query(
        "UPDATE transcripts SET status = '${TranscriptEntity.STATUS_COMPLETED}', " +
            "insertionResult = '${InsertionResults.DELIVERY_UNKNOWN}', stateChangedAtMs = :nowMs, interrupted = 1 " +
            "WHERE stateChangedAtMs <= :cutoffMs AND status = '${TranscriptEntity.STATUS_SAVED_UNROUTED}' " +
            "AND insertionResult = 'pending'",
    )
    suspend fun recoverStaleUnroutedRows(cutoffMs: Long, nowMs: Long): Int

    @Query(
        "UPDATE transcripts SET status = '${TranscriptEntity.STATUS_INSERTION_INTERRUPTED}', " +
            "insertionResult = '${InsertionResults.INSERTION_INTERRUPTED}', stateChangedAtMs = :nowMs, interrupted = 1 " +
            "WHERE stateChangedAtMs <= :cutoffMs AND status = '${TranscriptEntity.STATUS_READY_FOR_INSERTION}' " +
            "AND insertionResult = 'pending'",
    )
    suspend fun recoverStaleReadyRows(cutoffMs: Long, nowMs: Long): Int

    @Query(
        "SELECT id FROM transcripts WHERE stateChangedAtMs <= :cutoffMs AND " +
            "status = '${TranscriptEntity.STATUS_READY_FOR_INSERTION}' AND insertionResult = 'pending'",
    )
    suspend fun staleReadyRowIds(cutoffMs: Long): List<Long>

    /**
     * The ready rows recovered, BY ID, in the one transaction that recovers them: each is an insertion
     * outcome telemetry reports (issue #176, G2 D4), and a select after the update would find nothing.
     */
    /**
     * The user deletes one row (#288): the row and its take's mark go in one transaction, so a late save or a recovery
     * for that take reads the mark, and a failed delete leaves neither.
     */
    @Transaction
    suspend fun deleteForGood(transcript: TranscriptEntity) {
        transcript.takeId?.let { insertDeletedTakes(listOf(DeletedTake(it))) }
        delete(transcript)
    }

    /** Cancel can commit deletion before a draft row exists. Late inserts use this same permanent mark. */
    @Transaction
    suspend fun discardTakeForGood(takeId: String) {
        insertDeletedTakes(listOf(DeletedTake(takeId)))
        findByTakeId(takeId)?.let { delete(it) }
    }

    /** The tombstone, existing words and replacement/insert are decided in one database transaction. */
    @Transaction
    suspend fun saveRecovered(transcript: TranscriptEntity): RecoverySaveOutcome {
        val takeId = requireNotNull(transcript.takeId)
        if (isTakeDeleted(takeId)) return RecoverySaveOutcome.Deleted
        val existing = findByTakeId(takeId)
        if (existing != null && (existing.finalText.isNotBlank() || existing.originalText.isNotBlank())) {
            return RecoverySaveOutcome.PreservedExisting(existing.id)
        }
        if (existing == null) {
            val id = insertUnlessDeleted(transcript)
            return if (id > 0L) RecoverySaveOutcome.Saved(id) else RecoverySaveOutcome.Deleted
        }
        val updated = updateRecovered(transcript.copy(id = existing.id, kept = existing.kept,
            captureDevice = existing.captureDevice, liveAfterMs = existing.liveAfterMs))
        return if (updated == 1) RecoverySaveOutcome.Saved(existing.id)
            else RecoverySaveOutcome.Failed(RecoveryWriteFailure.WRITE_FAILED)
    }

    /**
     * Writes a take's rescued words into History (#288) in one database transaction: the deletion mark,
     * existing words, and blank-row fill or insert cannot interleave with concurrent finalization or
     * deletion. True when the rescue is no longer needed: History holds the words, or the user deleted
     * the take.
     */
    @Transaction
    suspend fun keepRescuedWords(
        takeId: String,
        text: String,
        createdAtMs: Long,
        stateChangedAtMs: Long,
        snippetWordSpacing: Boolean?,
        speechEngine: String?,
    ): Boolean {
        if (isTakeDeleted(takeId)) return true
        val existing = findByTakeId(takeId)
        if (existing != null) {
            if (existing.finalText.isNotBlank()) return true
            return updateRecovered(
                existing.copy(
                    originalText = text,
                    finalText = text,
                    // The draft names the engine asked for; the rescue names the one that ran (#644).
                    speechEngine = speechEngine ?: existing.speechEngine,
                    insertionResult = InsertionResults.INSERTION_FAILED,
                    stateChangedAtMs = stateChangedAtMs,
                    snippetWordSpacing = snippetWordSpacing,
                    status = TranscriptEntity.STATUS_INSERTION_INTERRUPTED,
                    interrupted = true,
                ),
            ) == 1
        }
        // Never for a take the user deleted: insertUnlessDeleted returns 0 then, and the rescue is done all the same.
        insertUnlessDeleted(
            TranscriptEntity(
                originalText = text,
                finalText = text,
                snippetWordSpacing = snippetWordSpacing,
                createdAtMs = createdAtMs,
                durationMs = 0L,
                // A rescue written before it named its engine leaves that unknown (#644).
                speechEngine = speechEngine ?: PolishEngineLabels.NOT_RECORDED,
                polishEngine = PolishEngineLabels.NOT_RECORDED,
                polishLatencyMs = 0L,
                insertionResult = InsertionResults.INSERTION_FAILED,
                interrupted = true,
                status = TranscriptEntity.STATUS_INSERTION_INTERRUPTED,
                stateChangedAtMs = stateChangedAtMs,
                takeId = takeId,
            ),
        )
        return true
    }

    /**
     * The user deletes all History (#288): every row's take and every take in [liveTakes] (words written or still on
     * their way, with no row yet) is marked, and every row deleted, in one transaction.
     */
    @Transaction
    suspend fun deleteAllForGood(liveTakes: Collection<String>) {
        deleteAllForGoodWithSnapshot { liveTakes.toSet() }
    }

    /** Row writers are excluded while the caller takes its final bounded metadata/owner snapshot. */
    @Transaction
    suspend fun deleteAllForGoodWithSnapshot(snapshot: (Set<String>) -> Set<String>): Set<String> {
        val rows = rowTakeIds().toSet()
        val takes = rows + snapshot(rows)
        insertDeletedTakes(takes.map(::DeletedTake))
        deleteAll()
        return takes
    }

    /** Inserts [transcript] unless the user deleted its take (#288), in one transaction; 0 when deleted. */
    @Transaction
    suspend fun insertUnlessDeleted(transcript: TranscriptEntity): Long {
        val takeId = transcript.takeId
        if (takeId != null && isTakeDeleted(takeId)) return 0L
        return insert(transcript)
    }

    @Transaction
    suspend fun recoverStaleReadyRowsReturningIds(cutoffMs: Long, nowMs: Long): List<Long> {
        val ids = staleReadyRowIds(cutoffMs)
        if (ids.isNotEmpty()) recoverStaleReadyRows(cutoffMs, nowMs)
        return ids
    }
}
