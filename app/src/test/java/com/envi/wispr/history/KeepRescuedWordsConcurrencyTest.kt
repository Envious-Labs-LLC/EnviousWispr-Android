package com.envi.wispr.history

import com.envi.wispr.insertion.InsertionResults
import com.envi.wispr.polish.PolishEngineLabels
import com.envi.wispr.ui.DictationSessionRig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Product Outcome & Drift Guard (P1-2, #288): rescued-words recovery runs inside one Room `@Transaction`
 * on `TranscriptDao` so a stale draft read can never overwrite a cleanly `COMPLETED` / `COMMITTED`
 * dictation with `STATUS_INSERTION_INTERRUPTED` / `INSERTION_FAILED` or clobber `originalText`, and a
 * deleted take's tombstone blocks rescue even when a blank draft row exists.
 *
 * When this fails, a user sees a delivered dictation flipped to failed/interrupted in History with a
 * spurious re-insert prompt and lost original text, or sees deleted words come back.
 */
class KeepRescuedWordsConcurrencyTest {
    /**
     * Wraps `FakeTranscriptDao` with one transaction mutex, modeling Room's `IMMEDIATE` write lock on
     * `@Transaction` and single-statement writes. Interface `@Transaction` bodies execute on `inner`
     * under `txLock`, avoiding non-reentrant mutex deadlock on nested `insertUnlessDeleted`.
     */
    private class TransactionalFakeDao(
        val inner: DictationSessionRig.FakeTranscriptDao = DictationSessionRig.FakeTranscriptDao(),
    ) : TranscriptDao by inner {
        private val txLock = Mutex()

        override suspend fun keepRescuedWords(
            takeId: String,
            text: String,
            createdAtMs: Long,
            stateChangedAtMs: Long,
            snippetWordSpacing: Boolean?,
            speechEngine: String?,
        ): Boolean = txLock.withLock {
            inner.keepRescuedWords(takeId, text, createdAtMs, stateChangedAtMs, snippetWordSpacing, speechEngine)
        }

        override suspend fun insertUnlessDeleted(transcript: TranscriptEntity): Long =
            txLock.withLock { inner.insertUnlessDeleted(transcript) }

        override suspend fun deleteForGood(transcript: TranscriptEntity) =
            txLock.withLock { inner.deleteForGood(transcript) }

        override suspend fun discardTakeForGood(takeId: String) =
            txLock.withLock { inner.discardTakeForGood(takeId) }

        override suspend fun deleteAllForGood(liveTakes: Collection<String>) =
            txLock.withLock { inner.deleteAllForGood(liveTakes) }

        override suspend fun deleteAllForGoodWithSnapshot(snapshot: (Set<String>) -> Set<String>): Set<String> =
            txLock.withLock { inner.deleteAllForGoodWithSnapshot(snapshot) }

        override suspend fun saveRecovered(transcript: TranscriptEntity): RecoverySaveOutcome =
            txLock.withLock { inner.saveRecovered(transcript) }

        override suspend fun finalize(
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
            status: String,
            interrupted: Boolean,
            liveAfterMs: Long?,
            asrMs: Long?,
            snippetWordSpacing: Boolean?,
        ): Int = txLock.withLock {
            inner.finalize(
                id, originalText, finalText, speechEngine, polishEngine, polishLatencyMs,
                insertionResult, durationMs, stateChangedAtMs, polishReason, polishStatus,
                polishContext, captureDevice, status, interrupted, liveAfterMs, asrMs, snippetWordSpacing,
            )
        }

        override suspend fun finalizeInsertionOutcome(
            id: Long,
            status: String,
            result: String,
            stateChangedAtMs: Long,
            interrupted: Boolean,
            insertionMs: Long?,
            endToEndMs: Long?,
        ): Int = txLock.withLock {
            inner.finalizeInsertionOutcome(id, status, result, stateChangedAtMs, interrupted, insertionMs, endToEndMs)
        }
    }

    private fun draft(takeId: String, createdAtMs: Long = 1_000L) = TranscriptEntity(
        originalText = "",
        finalText = "",
        createdAtMs = createdAtMs,
        durationMs = 0L,
        speechEngine = "Parakeet",
        polishEngine = PolishEngineLabels.NOT_RECORDED,
        polishLatencyMs = 0L,
        insertionResult = "pending",
        status = TranscriptEntity.STATUS_DRAFT,
        captureDevice = "AirPods Pro 3",
        takeId = takeId,
        liveAfterMs = 22L,
    )

    private suspend fun commitAuthoritative(repo: TranscriptRepository, id: Long) {
        assertEquals(
            1,
            repo.finalize(
                id = id,
                originalText = "raw dictated words",
                finalText = "Polished words.",
                speechEngine = "Parakeet",
                polishEngine = "EG-1 Micro",
                polishLatencyMs = 88L,
                insertionResult = "pending",
                durationMs = 1_500L,
                polishReason = "polished",
                polishStatus = 200,
                polishContext = "default",
                captureDevice = "AirPods Pro 3",
                status = TranscriptEntity.STATUS_SAVED_UNROUTED,
                stateChangedAtMs = 4_000L,
                liveAfterMs = 22L,
                asrMs = 310L,
                snippetWordSpacing = true,
            ),
        )
        assertEquals(
            1,
            repo.finalizeInsertionOutcome(
                id = id,
                status = TranscriptEntity.STATUS_COMPLETED,
                result = InsertionResults.COMMITTED,
                interrupted = false,
                insertionMs = 95L,
                endToEndMs = 2_100L,
            ),
        )
    }

    private fun assertCommittedRowIntact(saved: TranscriptEntity, expectedId: Long) {
        assertEquals(expectedId, saved.id)
        assertEquals("raw dictated words", saved.originalText)
        assertEquals("Polished words.", saved.finalText)
        assertEquals("Parakeet", saved.speechEngine)
        assertEquals("EG-1 Micro", saved.polishEngine)
        assertEquals(88L, saved.polishLatencyMs)
        assertEquals(1_500L, saved.durationMs)
        assertEquals("polished", saved.polishReason)
        assertEquals(200, saved.polishStatus)
        assertEquals("default", saved.polishContext)
        assertEquals("AirPods Pro 3", saved.captureDevice)
        assertEquals(22L, saved.liveAfterMs)
        assertEquals(310L, saved.asrMs)
        assertEquals(95L, saved.insertionMs)
        assertEquals(2_100L, saved.endToEndMs)
        assertEquals(true, saved.snippetWordSpacing)
        assertEquals(TranscriptEntity.STATUS_COMPLETED, saved.status)
        assertEquals(InsertionResults.COMMITTED, saved.insertionResult)
        assertFalse(saved.interrupted)
    }

    /**
     * Product Outcome: traps the exact P1-2 stale-read interleaving (a non-transactional `findByTakeId`
     * returning a blank draft while live finalization commits `COMPLETED`/`COMMITTED`), then verifies
     * an already-committed row and 30 rounds of real two-thread `Dispatchers.IO` races.
     * REVERT: restore `dao.findByTakeId` + `dao.finalize` in `TranscriptRepository.keepRescuedWords`.
     */
    @Test fun staleReadDelegateTrapNeverClobbersAConcurrentlyCommittedDictation() = runBlocking {
        val txDao = TransactionalFakeDao()
        val liveRepo = TranscriptRepository(txDao, clock = { 5_000L })
        val takeId = "0a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d"
        val id = liveRepo.insert(draft(takeId, createdAtMs = 1_000L))

        val staleReadCaptured = CompletableDeferred<Unit>()
        val releaseStaleRead = CompletableDeferred<Unit>()
        val interceptingDao = object : TranscriptDao by txDao {
            override suspend fun findByTakeId(takeId: String): TranscriptEntity? {
                val found = txDao.findByTakeId(takeId)
                if (found != null && found.finalText.isBlank()) {
                    staleReadCaptured.complete(Unit)
                    withTimeout(5_000L) { releaseStaleRead.await() }
                }
                return found
            }
        }
        val rescueRepo = TranscriptRepository(interceptingDao, clock = { 9_000L })

        val rescue = async(Dispatchers.IO) {
            rescueRepo.keepRescuedWords(takeId, "Polished words.", createdAtMs = 1_000L, snippetWordSpacing = null, speechEngine = "Parakeet")
        }
        val trappedStaleRead = withTimeout(10_000L) {
            select<Boolean> {
                staleReadCaptured.onAwait { true }
                rescue.onAwait { false }
            }
        }
        if (trappedStaleRead) {
            // Reached only when TranscriptRepository performs a non-transactional findByTakeId outside the DAO.
            commitAuthoritative(liveRepo, id)
            releaseStaleRead.complete(Unit)
            assertTrue(withTimeout(10_000L) { rescue.await() })
        } else {
            // Fixed path delegated directly into DAO @Transaction; rescue finished atomically first.
            assertTrue(withTimeout(10_000L) { rescue.await() })
            commitAuthoritative(liveRepo, id)
        }

        val saved = requireNotNull(txDao.findByTakeId(takeId))
        assertCommittedRowIntact(saved, id)
        assertEquals(listOf(1_000L), txDao.deliveredCreatedAtMs(nowMs = 10_000L))

        // Already-committed row must remain untouched if a late rescue runs afterwards.
        assertTrue(rescueRepo.keepRescuedWords(takeId, "Stale rescue text.", createdAtMs = 1_000L, snippetWordSpacing = false, speechEngine = "Cohere Small"))
        assertCommittedRowIntact(requireNotNull(txDao.findByTakeId(takeId)), id)
        assertEquals(listOf(1_000L), txDao.deliveredCreatedAtMs(nowMs = 10_000L))

        // Multi-threaded contention across real IO worker threads.
        repeat(30) { round ->
            val raceDao = TransactionalFakeDao()
            val raceLive = TranscriptRepository(raceDao, clock = { 5_000L })
            val raceRescue = TranscriptRepository(raceDao, clock = { 9_000L })
            val raceTake = "%08x-4e5f-4a6b-8c7d-9e8f7a6b5c4d".format(round + 1)
            val createdAt = 2_000L + round
            val raceId = raceLive.insert(draft(raceTake, createdAtMs = createdAt))

            val ready = CountDownLatch(2)
            val start = CompletableDeferred<Unit>()
            val rescueJob = async(Dispatchers.IO) {
                ready.countDown(); start.await()
                raceRescue.keepRescuedWords(raceTake, "Polished words.", createdAtMs = createdAt, snippetWordSpacing = null, speechEngine = "Parakeet")
            }
            val liveJob = async(Dispatchers.IO) {
                ready.countDown(); start.await()
                commitAuthoritative(raceLive, raceId)
            }
            assertTrue("Both workers must reach the start gate", ready.await(10, TimeUnit.SECONDS))
            start.complete(Unit)
            withTimeout(10_000L) {
                assertTrue(rescueJob.await())
                liveJob.await()
            }
            assertCommittedRowIntact(requireNotNull(raceDao.findByTakeId(raceTake)), raceId)
            assertEquals(listOf(createdAt), raceDao.deliveredCreatedAtMs(nowMs = 10_000L))
        }
    }

    /**
     * Product Outcome: a take the user deleted stays deleted even when a blank draft row still exists,
     * and concurrent `discardTakeForGood` / `deleteForGood` racing `keepRescuedWords` never resurrect words.
     * REVERT: remove `if (isTakeDeleted(takeId)) return true` before `findByTakeId`.
     */
    @Test fun tombstoneBlocksRescuedWordsEvenWhenBlankDraftExistsAndConcurrentDeleteNeverResurrects() = runBlocking {
        val txDao = TransactionalFakeDao()
        val repo = TranscriptRepository(txDao, clock = { 6_000L })
        val takeId = "1a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d"
        val id = repo.insert(draft(takeId))
        txDao.insertDeletedTakes(listOf(DeletedTake(takeId)))

        assertTrue(repo.keepRescuedWords(takeId, "Deleted words.", createdAtMs = 1_000L, speechEngine = "Parakeet"))
        val untouched = requireNotNull(txDao.findByTakeId(takeId))
        assertEquals(id, untouched.id)
        assertEquals("", untouched.finalText)
        assertEquals("", untouched.originalText)
        assertEquals(TranscriptEntity.STATUS_DRAFT, untouched.status)

        // Concurrent discardTakeForGood and deleteForGood races across real IO threads.
        repeat(25) { round ->
            val raceDao = TransactionalFakeDao()
            val raceRepo = TranscriptRepository(raceDao, clock = { 6_000L })
            val raceTake = "%08x-5e5f-4a6b-8c7d-9e8f7a6b5c4d".format(round + 1)
            val stagedDraft = if (round % 2 == 0) {
                val draftId = raceRepo.insert(draft(raceTake))
                requireNotNull(raceDao.findByTakeId(raceTake)).also { assertEquals(draftId, it.id) }
            } else {
                null
            }

            val ready = CountDownLatch(2)
            val start = CompletableDeferred<Unit>()
            val rescueJob = async(Dispatchers.IO) {
                ready.countDown(); start.await()
                raceRepo.keepRescuedWords(raceTake, "Rescued words.", createdAtMs = 1_000L, speechEngine = "Parakeet")
            }
            val deleteJob = async(Dispatchers.IO) {
                ready.countDown(); start.await()
                if (stagedDraft != null && round % 4 == 0) {
                    raceRepo.delete(stagedDraft)
                } else {
                    raceRepo.discardTakeForGood(raceTake)
                }
            }
            assertTrue("Both workers must reach the start gate", ready.await(10, TimeUnit.SECONDS))
            start.complete(Unit)
            withTimeout(10_000L) {
                assertTrue(rescueJob.await())
                deleteJob.await()
            }
            assertTrue(raceRepo.isTakeDeleted(raceTake))
            assertNull("Deleted take must never keep or resurrect a row", raceDao.findByTakeId(raceTake))
        }
    }

    /**
     * Product Outcome: rescuing into a blank draft preserves all non-rescue columns and falls back to the
     * draft's engine when the rescue omits one; rescuing with no row stamps `stateChangedAtMs = clock()`.
     */
    @Test fun blankDraftRescuePreservesExistingRowFactsAndEngineFallback() = runBlocking {
        val txDao = TransactionalFakeDao()
        val repo = TranscriptRepository(txDao, clock = { 7_777L })
        val fallbackTake = "2a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d"
        val fallbackId = repo.insert(
            draft(fallbackTake, createdAtMs = 777L).copy(
                kept = true,
                speechEngine = "Cohere Small",
                durationMs = 450L,
                polishEngine = "Off",
                captureDevice = "Pixel Buds",
                liveAfterMs = 19L,
                asrMs = 205L,
            ),
        )

        assertTrue(repo.keepRescuedWords(fallbackTake, "Rescued words.", createdAtMs = 999L, snippetWordSpacing = true, speechEngine = null))
        val filled = requireNotNull(txDao.findByTakeId(fallbackTake))
        assertEquals(fallbackId, filled.id)
        assertEquals("Rescued words.", filled.originalText)
        assertEquals("Rescued words.", filled.finalText)
        assertEquals("Cohere Small", filled.speechEngine)
        assertEquals(InsertionResults.INSERTION_FAILED, filled.insertionResult)
        assertEquals(TranscriptEntity.STATUS_INSERTION_INTERRUPTED, filled.status)
        assertTrue(filled.interrupted)
        assertEquals(7_777L, filled.stateChangedAtMs)
        assertEquals(true, filled.snippetWordSpacing)
        // Non-rescue draft columns stay intact.
        assertEquals(777L, filled.createdAtMs)
        assertTrue(filled.kept)
        assertEquals(450L, filled.durationMs)
        assertEquals("Off", filled.polishEngine)
        assertEquals("Pixel Buds", filled.captureDevice)
        assertEquals(19L, filled.liveAfterMs)
        assertEquals(205L, filled.asrMs)

        // When rescue names the engine that ran (#644), it overrides the draft's requested engine.
        val overrideTake = "3a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d"
        repo.insert(draft(overrideTake).copy(speechEngine = "Cohere Small"))
        assertTrue(repo.keepRescuedWords(overrideTake, "Overridden engine.", createdAtMs = 999L, speechEngine = "Parakeet"))
        assertEquals("Parakeet", requireNotNull(txDao.findByTakeId(overrideTake)).speechEngine)

        // Absent row inserts one row stamped with clock() and NOT_RECORDED engine fallback.
        val absentTake = "4a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d"
        assertTrue(repo.keepRescuedWords(absentTake, "Fresh rescue.", createdAtMs = 1_234L, snippetWordSpacing = false, speechEngine = null))
        val inserted = requireNotNull(txDao.findByTakeId(absentTake))
        assertEquals("Fresh rescue.", inserted.originalText)
        assertEquals("Fresh rescue.", inserted.finalText)
        assertEquals(1_234L, inserted.createdAtMs)
        assertEquals(7_777L, inserted.stateChangedAtMs)
        assertEquals(PolishEngineLabels.NOT_RECORDED, inserted.speechEngine)
        assertEquals(PolishEngineLabels.NOT_RECORDED, inserted.polishEngine)
        assertEquals(InsertionResults.INSERTION_FAILED, inserted.insertionResult)
        assertEquals(TranscriptEntity.STATUS_INSERTION_INTERRUPTED, inserted.status)
        assertTrue(inserted.interrupted)
        assertEquals(false, inserted.snippetWordSpacing)
    }

    /**
     * Drift Guard: `TranscriptRepository.keepRescuedWords` delegates directly to `TranscriptDao.keepRescuedWords`
     * (never calling `findByTakeId` or `finalize` outside the DAO), and `TranscriptDao.keepRescuedWords` keeps
     * `@Transaction` and checks `isTakeDeleted(takeId)` before `findByTakeId(takeId)`.
     */
    @Test fun repositoryKeepRescuedWordsDelegatesToDaoTransaction() = runBlocking {
        val calls = CopyOnWriteArrayList<String>()
        val inner = DictationSessionRig.FakeTranscriptDao()
        val recordingDao = object : TranscriptDao by inner {
            override suspend fun keepRescuedWords(
                takeId: String,
                text: String,
                createdAtMs: Long,
                stateChangedAtMs: Long,
                snippetWordSpacing: Boolean?,
                speechEngine: String?,
            ): Boolean {
                calls += "dao.keepRescuedWords"
                return inner.keepRescuedWords(takeId, text, createdAtMs, stateChangedAtMs, snippetWordSpacing, speechEngine)
            }

            override suspend fun findByTakeId(takeId: String): TranscriptEntity? {
                calls += "dao.findByTakeId"
                return inner.findByTakeId(takeId)
            }

            override suspend fun finalize(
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
                status: String,
                interrupted: Boolean,
                liveAfterMs: Long?,
                asrMs: Long?,
                snippetWordSpacing: Boolean?,
            ): Int {
                calls += "dao.finalize"
                return inner.finalize(
                    id, originalText, finalText, speechEngine, polishEngine, polishLatencyMs,
                    insertionResult, durationMs, stateChangedAtMs, polishReason, polishStatus,
                    polishContext, captureDevice, status, interrupted, liveAfterMs, asrMs, snippetWordSpacing,
                )
            }
        }
        val repo = TranscriptRepository(recordingDao, clock = { 4_242L })
        assertTrue(repo.keepRescuedWords("5a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d", "Words.", createdAtMs = 1_000L))
        assertEquals(listOf("dao.keepRescuedWords"), calls.toList())

        val daoSource = File("src/main/java/com/envi/wispr/history/TranscriptDao.kt").readText()
        val txDecl = Regex("""@Transaction\s+suspend\s+fun\s+keepRescuedWords\(""")
        val match = txDecl.find(daoSource)
        assertTrue("TranscriptDao.keepRescuedWords must be annotated @Transaction", match != null)
        val afterStart = daoSource.substring(match!!.range.first)
        val nextMethodIdx = afterStart.indexOf("\n    @Transaction", startIndex = 1)
        val body = if (nextMethodIdx > 0) afterStart.substring(0, nextMethodIdx) else afterStart
        val deletedIdx = body.indexOf("isTakeDeleted(takeId)")
        val findIdx = body.indexOf("findByTakeId(takeId)")
        assertTrue("isTakeDeleted(takeId) must run before findByTakeId(takeId) inside keepRescuedWords", deletedIdx in 0 until findIdx)
    }
}
