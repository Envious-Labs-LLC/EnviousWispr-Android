package com.envi.wispr.ui

import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.history.TranscriptEntity
import com.envi.wispr.history.TranscriptRepository
import com.envi.wispr.history.RecoveredWordsRecord
import com.envi.wispr.history.RecoverySaveOutcome
import com.envi.wispr.history.RecoveryWriteFailure
import com.envi.wispr.history.RecoveryWordsCodec
import com.envi.wispr.insertion.InsertionResults
import com.envi.wispr.polish.PolishEngineLabels
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * Product Outcome (#288): the words' last resort, driven alone. A take's final text is on the phone before delivery,
 * leaves only when History answers SAVED, and is written into History by the next recovery otherwise, once. Each row
 * waits on a condition the store makes true, never on a sleep it assumes, and names the mutation that turns it red.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RescuedWordsTest {
    private val dir: File = Files.createTempDirectory("rescued-words").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val warnings = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val store = RescuedWords(dir, scope, wallClock = { 1_000L }, warn = { warnings += it }, trackingBoundMs = 5_000L)
    private val dao = DictationSessionRig.FakeTranscriptDao()
    private val repository = TranscriptRepository(dao, clock = { 2_000L })
    private val take = "0a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d"

    @After fun tearDown() {
        scope.cancel()
        dir.deleteRecursively()
    }

    private fun file() = File(dir, "$take.words")

    /** Harness Contract: pending receipt stays open until both writes settle; dual failure completes false so FileLocks release. */
    @Test fun anUnconfirmedWordsSaveDoesNotAuthorizeAudioDisposal() {
        for (outcome in listOf(SaveOutcome.Failed(IllegalStateException("fixture")), SaveOutcome.Saved(0L))) {
            val saved = SaveSlot()
            val rescue = CompletableDeferred<RescueOutcome>()
            val proof = CompletableDeferred<Boolean>()
            observeDurableWords(saved, rescue, proof)
            assertFalse("starting both writes is not persistence", proof.isCompleted)
            saved.answer(outcome) { 0L }
            assertFalse("waiting on rescue while History failed keeps proof open", proof.isCompleted)
            rescue.complete(RescueOutcome.FAILED)
            assertTrue("dual failure must complete false instead of deadlocking", proof.isCompleted)
            assertFalse("neither failed path authorizes disposal", proof.getCompleted())
        }
    }

    /** Harness Contract: an actual positive History id permits disposal without waiting on rescue. */
    @Test fun aPositiveHistoryReceiptAuthorizesAudioDisposal() {
        val saved = SaveSlot()
        val proof = CompletableDeferred<Boolean>()
        observeDurableWords(saved, CompletableDeferred(), proof)
        saved.answer(SaveOutcome.Saved(7L)) { 0L }
        assertTrue(proof.isCompleted)
        assertTrue(proof.getCompleted())
    }

    /** Harness Contract: the existing KEPT rescue receipt suffices when History failed. */
    @Test fun aKeptRescueReceiptAuthorizesAudioDisposal() {
        val saved = SaveSlot()
        val rescue = CompletableDeferred<RescueOutcome>()
        val proof = CompletableDeferred<Boolean>()
        observeDurableWords(saved, rescue, proof)
        saved.answer(SaveOutcome.Failed(IllegalStateException("fixture"))) { 0L }
        assertFalse(proof.isCompleted)
        rescue.complete(RescueOutcome.KEPT)
        assertTrue(proof.isCompleted)
        assertTrue(proof.getCompleted())
    }

    private fun awaitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "never: $what" }
            Thread.sleep(5)
        }
    }

    /** Row 1: the words are written ahead, whole, with their time. MUTATION m1: no write-ahead. */
    @Test fun theWordsAreOnThePhoneBeforeAnyAnswer() = runBlocking {
        val outcome = store.keep(take, "Keep these words.\nAnd this line.", SaveSlot()).await()
        assertEquals(RescueOutcome.KEPT, outcome)
        assertEquals(RescueOutcome.KEPT, store.outcome(take))
        assertEquals("1000\nKeep these words.\nAnd this line.", file().readText())
        assertFalse("no temporary file is left", File(dir, "$take.tmp").exists())
    }

    /** Row 2: a SAVED answer deletes the words, after the write. MUTATION m3: settle before the SAVED answer. */
    @Test fun aSavedAnswerDeletesTheWordsAndNothingElseDoes() = runBlocking {
        val quick = RescuedWords(dir, scope, wallClock = { 1_000L }, warn = { warnings += it }, trackingBoundMs = 50L)
        val save = SaveSlot()
        quick.keep(take, "Keep these words.", save).await()
        // Past the tracking bound with no answer: the watcher has passed the write and is waiting only on the save.
        awaitUntil("the take is no longer tracked") { !quick.tracking(take) }
        assertTrue("nothing but a SAVED answer removes them", file().exists())
        save.answer(SaveOutcome.Saved(7L)) { 0L }
        awaitUntil("the settled file is gone") { !file().exists() }
    }

    /** Row 3: a FAILED answer keeps the words, and the next recovery writes them into History once. MUTATION m4. */
    @Test fun aFailedSaveIsRecoveredIntoHistoryOnceAndThenDeleted() = runBlocking {
        val save = SaveSlot()
        store.keep(take, "Keep these words.", save).await()
        assertEquals("a tracked take is never recovered", 0, store.recover(repository))
        assertTrue(file().exists())
        assertTrue(store.tracking(take))
        save.answer(SaveOutcome.Failed(IllegalStateException("disk full"))) { 0L }
        awaitUntil("the take is recovered once its save failed") { runBlocking { store.recover(repository) } == 1 }
        val row = dao.rows.values.single()
        assertEquals("Keep these words.", row.finalText)
        assertEquals(take, row.takeId)
        assertEquals(1_000L, row.createdAtMs)
        assertEquals(TranscriptEntity.STATUS_INSERTION_INTERRUPTED, row.status)
        assertFalse("deleted once History holds them", file().exists())
        assertEquals("a second recovery writes nothing", 0, store.recover(repository))
        assertEquals(1, dao.rows.size)
    }

    /** Row 4: a recovery whose History write fails keeps the file for the next start. MUTATION m4: delete before the write. */
    @Test fun aFailedRecoveryWriteKeepsTheWords() = runBlocking {
        val save = SaveSlot()
        store.keep(take, "Keep these words.", save).await()
        save.answer(SaveOutcome.Failed(IllegalStateException("disk full"))) { 0L }
        dao.failInserts = true
        awaitUntil("the take is untracked") { runBlocking { store.recover(repository) }; warnings.any { it.startsWith("Rescued words not written to History") } }
        assertTrue(file().exists())
        assertTrue("never the words in a log", warnings.none { it.contains("Keep these words") })
        dao.failInserts = false
        assertEquals(1, store.recover(repository))
        assertFalse(file().exists())
    }

    /** Row 5: a row the take already wrote is completed when blank, and left when it holds words; never a second row. */
    @Test fun aRowTheTakeWroteIsCompletedOrLeftNeverDuplicated() = runBlocking {
        dao.rows[1L] = TranscriptEntity(id = 1L, originalText = "", finalText = "", createdAtMs = 5L, durationMs = 0L, speechEngine = "Parakeet", polishEngine = "", polishLatencyMs = 0L, insertionResult = "pending", status = TranscriptEntity.STATUS_DRAFT, takeId = take)
        File(dir.apply { mkdirs() }, "$take.words").writeText("1000\nKeep these words.")
        assertEquals(1, store.recover(repository))
        assertEquals("Keep these words.", dao.rows.getValue(1L).finalText)
        assertEquals(1, dao.rows.size)
        File(dir, "$take.words").writeText("1000\nOther words.")
        assertEquals(1, store.recover(repository))
        assertEquals("the saved words are left", "Keep these words.", dao.rows.getValue(1L).finalText)
        assertEquals(1, dao.rows.size)
    }

    /** Row 6: a crash between the write and the rename leaves no record, and recovery removes the half file. */
    @Test fun aHalfWrittenFileIsNeverRead() = runBlocking {
        File(dir.apply { mkdirs() }, "$take.tmp").writeText("1000\nKeep th")
        assertEquals(0, store.recover(repository))
        assertEquals(0, dao.rows.size)
        assertFalse(File(dir, "$take.tmp").exists())
    }

    /** Row 7: deleting a row or all History deletes the words too. MUTATION m6: Delete all leaves the files. */
    @Test fun deletedWordsStayDeleted() = runBlocking {
        val deletes = mutableListOf<String>()
        store.keep(take, "Keep these words.", SaveSlot()).await()
        store.deleting(take) { deletes += "row" }
        assertFalse(file().exists())
        val other = "1a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d"
        store.keep(other, "Other words.", SaveSlot()).await()
        store.clearing { deletes += "all" }
        assertEquals(emptyList<String>(), dir.list()?.toList().orEmpty())
        assertEquals("each History delete ran inside the store's delete", listOf("row", "all"), deletes)
    }

    /**
     * Row 7b (review round 1): a write still queued when the user's row delete commits writes nothing, and a write that
     * lands while Delete all runs is removed with the rest. One thread runs the store, so the lock queues its waiters in
     * the order they are started. MUTATION m9: the write ignores the delete.
     */
    @Test fun aWriteQueuedBehindADeleteWritesNothing() = runBlocking {
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val one = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = RescuedWords(dir, one, wallClock = { 1_000L }, warn = { warnings += it }, trackingBoundMs = 5_000L, beforeWrite = { gate.await() })
        val other = "1a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d"
        // The first write holds the lock at its gate; everything after queues behind it, in this order.
        val holder = slow.keep("2a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d", "Held.", SaveSlot())
        val deleting = one.async { slow.deleting(take) {} }
        val queued = slow.keep(take, "Keep these words.", SaveSlot())
        val clearing = one.async { slow.clearing {} }
        val otherWrite = slow.keep(other, "Other words.", SaveSlot())
        gate.complete(Unit)
        holder.await(); deleting.await(); clearing.await()
        assertEquals("the row was deleted before its write ran", RescueOutcome.FAILED, queued.await())
        otherWrite.await()
        assertFalse(file().exists())
        assertFalse(File(dir, "$other.words").exists())
        one.cancel()
        executor.shutdown()
    }

    /**
     * Row 7c (review round 2): a History delete that stalls holds no other take's rescue write back, and once it commits
     * the deleted take's words are nowhere, though a recovery ran meanwhile. MUTATION m13: the History delete runs
     * inside the store's lock.
     */
    @Test fun aStalledDeleteNeverHoldsAnotherTakesWrite() = runBlocking {
        val other = "1a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d"
        val row = TranscriptEntity(id = 1L, originalText = "", finalText = "", createdAtMs = 5L, durationMs = 0L, speechEngine = "Parakeet", polishEngine = "", polishLatencyMs = 0L, insertionResult = "pending", status = TranscriptEntity.STATUS_DRAFT, takeId = other)
        dao.rows[1L] = row
        File(dir.apply { mkdirs() }, "$other.words").writeText("1000\nOther words.")
        val stalled = kotlinx.coroutines.CompletableDeferred<Unit>()
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val deleting = scope.async { store.deleting(other) { entered.complete(Unit); stalled.await(); repository.delete(row) } }
        entered.await()
        val written = kotlinx.coroutines.withTimeoutOrNull(5_000L) { store.keep(take, "Keep these words.", SaveSlot()).await() }
        assertEquals("another take's write lands while the delete is stalled", RescueOutcome.KEPT, written)
        store.recover(repository)
        stalled.complete(Unit)
        deleting.await()
        assertEquals("the deleted take's words are nowhere", emptyList<TranscriptEntity>(), dao.rows.values.filter { it.takeId == other })
        assertFalse(File(dir, "$other.words").exists())
        store.recover(repository)
        assertTrue("and a recovery after it writes nothing back", dao.rows.values.none { it.takeId == other })
    }

    /**
     * Row 7d (review round 3): a Delete all that fails leaves every take's words where they were: the file stays, and
     * a failed save is still recovered into History. MUTATION m14: the store forgets the takes before the delete commits.
     */
    @Test fun aFailedDeleteAllLosesNoWords() = runBlocking {
        val save = SaveSlot()
        store.keep(take, "Keep these words.", save).await()
        val failed = runCatching { store.clearing { throw IllegalStateException("disk full") } }
        assertTrue(failed.isFailure)
        assertTrue("the words are still on the phone", file().exists())
        save.answer(SaveOutcome.Failed(IllegalStateException("disk full"))) { 0L }
        awaitUntil("recovered into History") { runBlocking { store.recover(repository) } == 1 }
        assertEquals("Keep these words.", dao.rows.values.single().finalText)
    }

    /**
     * Row 7e (review round 3): Delete all while a take's save is stalled with no row yet deletes that take too: its late
     * save and a recovery both find the mark in their own transaction and insert nothing, however many takes came
     * since. MUTATION m15: Delete all marks only the rows' takes.
     */
    @Test fun deleteAllAlsoDeletesATakeWhoseSaveIsStillOnItsWay() = runBlocking {
        val save = SaveSlot()
        store.keep(take, "Keep these words.", save).await()
        // Many later takes, each settled: nothing bounded forgets the stalled take.
        repeat(80) { n ->
            val later = SaveSlot()
            store.keep("%08x-4e5f-4a6b-8c7d-9e8f7a6b5c4d".format(n + 0x10000000), "Later.", later).await()
            later.answer(SaveOutcome.Saved(n + 100L)) { 0L }
        }
        // The write failed: the take is only on its way, with no row and no file.
        assertTrue(file().delete())
        store.clearing { liveTakes -> repository.deleteAll(liveTakes) }
        val late = TranscriptEntity(originalText = "Keep these words.", finalText = "Keep these words.", createdAtMs = 5L, durationMs = 0L, speechEngine = "Parakeet", polishEngine = "", polishLatencyMs = 0L, insertionResult = "pending", status = TranscriptEntity.STATUS_SAVED_UNROUTED, takeId = take)
        assertEquals("the late save inserts nothing", 0L, repository.insert(late))
        assertEquals(0, dao.rows.size)
        // A crash had left the take's file behind: the next process's recovery removes it and writes nothing.
        File(dir, "$take.words").writeText("1000\nKeep these words.")
        RescuedWords(dir, scope, wallClock = { 1_000L }, warn = {}).recover(repository)
        assertEquals(0, dao.rows.size)
        assertFalse(file().exists())
    }

    /**
     * Row 7f (review round 3): the process died after the user's delete committed and before the take's file went; the
     * next process's recovery reads the mark, writes nothing and removes the file. MUTATION m16: recovery ignores the mark.
     */
    @Test fun aFileLeftBehindForADeletedTakeIsNeverRecovered() = runBlocking {
        dao.deletedTakes += take
        File(dir.apply { mkdirs() }, "$take.words").writeText("1000\nKeep these words.")
        store.recover(repository)
        assertEquals(0, dao.rows.size)
        assertFalse(file().exists())
    }

    /** #644: the rescue names the engine that ran, over the draft's, which names the one asked for; an older file names none. */
    @Test fun rescuedWordsNameTheEngineThatRan() = runBlocking {
        val save = SaveSlot()
        store.keep(take, "Keep these words.", save, snippetWordSpacing = true, engine = SpeechEngine.PARAKEET).await()
        save.answer(SaveOutcome.Failed(IllegalStateException("disk full"))) { 0L }
        awaitUntil("the take is recovered once its save failed") { runBlocking { store.recover(repository) } == 1 }
        val row = dao.rows.values.single()
        assertEquals("Parakeet", row.speechEngine)
        assertEquals(true, row.snippetWordSpacing)
        dao.rows[row.id] = row.copy(finalText = "", speechEngine = "Cohere Small")
        File(dir, "$take.words").writeText("1000:engine-parakeet\nKeep these words.")
        assertEquals(1, store.recover(repository))
        assertEquals("Parakeet", dao.rows.values.single().speechEngine)
        dao.rows[row.id] = row.copy(finalText = "", speechEngine = "Cohere Small")
        File(dir, "$take.words").writeText("1000:snippet-literal\nKeep these words.")
        assertEquals(1, store.recover(repository))
        assertEquals("Cohere Small", dao.rows.values.single().speechEngine)
    }

    /** Row 8: a take id that is not a UUID never names a file. */
    @Test fun anUnexpectedTakeIdNamesNoFile() = runBlocking {
        assertEquals(RescueOutcome.FAILED, store.keep("../escape", "Keep these words.", SaveSlot()).await())
        assertEquals(emptyList<String>(), dir.list()?.toList().orEmpty())
    }

    /** Row 9: a write that cannot land is FAILED, measured, and logged by type only. */
    @Test fun aWriteThatCannotLandIsFailed() = runBlocking {
        dir.deleteRecursively()
        dir.writeText("not a directory")
        assertEquals(RescueOutcome.FAILED, store.keep(take, "Keep these words.", SaveSlot()).await())
        assertTrue(warnings.any { it.startsWith("Rescue write failed:") })
        assertTrue(warnings.none { it.contains("Keep these words") })
        dir.delete()
        Unit
    }

    private fun recoveredRecord() = RecoveredWordsRecord(TranscriptEntity(
        originalText = "raw recovered words", finalText = "Recovered words.", createdAtMs = 123L, durationMs = 128L,
        speechEngine = "Parakeet Ultra", polishEngine = PolishEngineLabels.OFF, polishLatencyMs = 0L,
        insertionResult = InsertionResults.HISTORY_ONLY, recovered = true, takeId = take,
        recoveryStartSample = 320L, recoveryPartial = true, recoveryModelIdentity = "synthetic-model-v1",
    ), 2_048L)

    @Test fun structuredWordsSurviveRestartWithTheirProvenanceAndNoDuplicateRow() = runBlocking {
        val answer = CompletableDeferred<RecoverySaveOutcome>().apply { complete(RecoverySaveOutcome.Failed(RecoveryWriteFailure.WRITE_FAILED)) }
        assertEquals(RescueOutcome.KEPT, store.keepRecovered(recoveredRecord(), answer).await())
        val file = File(dir, "$take.recovery-words-v1")
        assertTrue(file.exists())
        val restarted = RescuedWords(dir, scope, wallClock = { 999L }, warn = {})
        assertEquals(1, restarted.recover(repository))
        val row = dao.rows.values.single()
        assertEquals("raw recovered words", row.originalText)
        assertEquals("Recovered words.", row.finalText)
        assertEquals(123L, row.createdAtMs)
        assertEquals(320L, row.recoveryStartSample)
        assertEquals(true, row.recoveryPartial)
        assertEquals("synthetic-model-v1", row.recoveryModelIdentity)
        assertEquals(InsertionResults.HISTORY_ONLY, row.insertionResult)
        assertTrue(row.recovered && !row.interrupted)
        assertFalse(file.exists())
        assertEquals(0, restarted.recover(repository))
        assertEquals(1, dao.rows.size)
    }

    @Test fun aSavedAnswerCannotSettleBeforeTheLateStructuredWrite() = runBlocking {
        val tasks = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        val dispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { tasks.add(block) }
        }
        val appScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val app = RescuedWords(dir, appScope, wallClock = { 1L }, warn = {})
            val answer = CompletableDeferred<RecoverySaveOutcome>().apply { complete(RecoverySaveOutcome.Saved(7L)) }
            val write = app.keepRecovered(recoveredRecord(), answer)
            val writer = checkNotNull(tasks.poll()) { "Writer task not scheduled" }
            val settlement = checkNotNull(tasks.poll()) { "Settlement task not scheduled" }
            // The real IO pool may run settlement before the earlier-submitted writer starts.
            settlement.run()
            assertFalse(write.isCompleted)
            writer.run()
            assertEquals(RescueOutcome.KEPT, write.await())
            assertTrue("The actual structured file must exist before settlement resumes", File(dir, "$take.recovery-words-v1").exists())
            while (true) { val task = tasks.poll() ?: break; task.run() }
            assertFalse(File(dir, "$take.recovery-words-v1").exists())
        } finally { appScope.cancel() }
    }

    @Test fun deleteAllIncludesStructuredWordsWhoseHistorySaveIsPending() = runTest {
        val app = RescuedWords(dir, backgroundScope, wallClock = { 1L }, warn = {})
        val answer = CompletableDeferred<RecoverySaveOutcome>()
        val write = app.keepRecovered(recoveredRecord(), answer)
        runCurrent()
        assertEquals(RescueOutcome.KEPT, write.await())
        app.clearing { ids -> assertEquals(setOf(take), ids); repository.deleteAll(ids) }
        assertFalse(File(dir, "$take.recovery-words-v1").exists())
        assertTrue(take in dao.deletedTakes)
    }

    @Test fun deleteAllIncludesTheProtectedTakeBeforeItsLateWordsExist() = runTest {
        val app = RescuedWords(dir, backgroundScope, wallClock = { 1L }, warn = {})
        app.clearing(setOf(java.util.UUID.fromString(take))) { repository.deleteAll(it) }
        val write = app.keepRecovered(recoveredRecord(), CompletableDeferred())
        runCurrent()
        assertEquals(RescueOutcome.FAILED, write.await())
        assertFalse(File(dir, "$take.recovery-words-v1").exists())
        assertTrue(take in dao.deletedTakes)
    }

    @Test fun ordinarySavedWordsHavePriorityWhenBothRescueFormatsArePresent() = runBlocking {
        file().writeText("1000\nThe full ordinary words.")
        File(dir, "$take.recovery-words-v1").writeBytes(RecoveryWordsCodec.encode(recoveredRecord()))
        store.recover(repository)
        assertEquals("The full ordinary words.", dao.rows.values.single().finalText)
        assertEquals(1, dao.rows.size)
    }

    @Test fun aFailedDirectoryQueryCannotClaimDeleteAllSucceeded() {
        val blocked = File(dir, "not-a-directory").apply { writeText("synthetic") }
        val app = RescuedWords(blocked, scope, wallClock = { 1L }, warn = {})
        var deleted = false
        assertThrows(java.io.IOException::class.java) { runBlocking { app.clearing { deleted = true } } }
        assertFalse(deleted)
    }
}
