package com.envi.wispr.history

import android.content.Context
import android.content.ContextWrapper
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.cleanup.CleanupOptions
import com.envi.wispr.models.ModelSwapGate
import com.envi.wispr.recovery.FrozenRecoveryContext
import com.envi.wispr.recovery.RecoveryAllocationState
import com.envi.wispr.recovery.RecoveryClaimRelease
import com.envi.wispr.recovery.RecoveryContextDigest
import com.envi.wispr.recovery.RecoveryDisposition
import com.envi.wispr.recovery.RecoveryKeyStage
import com.envi.wispr.recovery.RecoveryLedger
import com.envi.wispr.recovery.RecoveryModelIdentity
import com.envi.wispr.recovery.RecoveryRecord
import com.envi.wispr.recovery.RecoveryRecordIdentity
import com.envi.wispr.recovery.RecoveryRecordPhase
import com.envi.wispr.recovery.RecoveryRecordRef
import com.envi.wispr.recovery.RecoveryReplayRef
import com.envi.wispr.recovery.RecoveryResult
import com.envi.wispr.recovery.RecoveryStoreFailure
import com.envi.wispr.recovery.RecoveryStoreResult
import com.envi.wispr.recovery.RecoveryStoreSnapshot
import com.envi.wispr.snippets.RecoveredSnippetText
import com.envi.wispr.ui.DictationSessionRig
import com.envi.wispr.ui.RecordingProtectionOwner
import com.envi.wispr.ui.RescuedWords
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/**
 * Product Outcome (audit finding #4): when [AudioHistoryRecovery] fails to defer safely on
 * `Busy`/`Unavailable` store responses, drops a replay on fallback/save failure, or forgets
 * uncleaned slots during interrupted cleanup, the user loses unrecovered speech recordings or
 * permanently exhausts the two-slot recovery allocator.
 *
 * Drives the real [AudioHistoryRecovery] pass/cleanup state machine alongside the real
 * [TranscriptRepository], [HistoryWriteQueue], [RescuedWords], [ModelSwapGate], and
 * [RecoveryPassSlot], stubbing only Android IPC/Keystore/Handler edges via [AudioHistoryRecoverySeams].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioHistoryRecoveryTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val mainExecutor = Executors.newSingleThreadExecutor { Thread(it, "test-audio-recovery-main") }
    private val mainThread: Thread = mainExecutor.submit<Thread> { Thread.currentThread() }.get()
    private val mainDispatcher = object : MainCoroutineDispatcher() {
        override val immediate: MainCoroutineDispatcher get() = this
        override fun isDispatchNeeded(context: CoroutineContext): Boolean = Thread.currentThread() !== mainThread
        override fun dispatch(context: CoroutineContext, block: Runnable) = mainExecutor.execute(block)
    }

    private class FailingQueryDao(
        private val inner: DictationSessionRig.FakeTranscriptDao = DictationSessionRig.FakeTranscriptDao(),
    ) : TranscriptDao by inner {
        @Volatile var failQueries = false
        val rows get() = inner.rows
        var failInserts: Boolean
            get() = inner.failInserts
            set(value) { inner.failInserts = value }

        override suspend fun isTakeDeleted(takeId: String): Boolean {
            if (failQueries) throw IllegalStateException("db query unavailable")
            return inner.isTakeDeleted(takeId)
        }

        override suspend fun findByTakeId(takeId: String): TranscriptEntity? {
            if (failQueries) throw IllegalStateException("db query unavailable")
            return inner.findByTakeId(takeId)
        }
    }

    private lateinit var rescueDir: File
    private lateinit var scope: CoroutineScope
    private lateinit var dao: FailingQueryDao
    private lateinit var repository: TranscriptRepository
    private lateinit var writes: HistoryWriteQueue
    private lateinit var words: RescuedWords
    private lateinit var gate: ModelSwapGate
    private lateinit var testContext: Context

    private val warnings = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        rescueDir = temp.newFolder("rescued-words")
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        dao = FailingQueryDao()
        repository = TranscriptRepository(dao, clock = { 2_000L })
        writes = HistoryWriteQueue(repository, scope = scope, warn = { warnings += it })
        words = RescuedWords(rescueDir, scope, wallClock = { 1_000L }, warn = { warnings += it }, trackingBoundMs = 5_000L)
        gate = ModelSwapGate().apply { recovered() }
        testContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
    }

    @After
    fun tearDown() {
        scope.cancel()
        Dispatchers.resetMain()
        mainExecutor.shutdownNow()
        assertTrue("test main executor did not stop", mainExecutor.awaitTermination(5, TimeUnit.SECONDS))
    }

    private fun onMain(block: () -> Unit) {
        mainExecutor.submit(block).get(5, TimeUnit.SECONDS)
    }

    private fun awaitHistoryIdle() {
        val drained = CountDownLatch(1)
        check(writes.enqueue("test-drain", WriteKind.TERMINAL) { drained.countDown() } == Enqueued.ACCEPTED)
        assertTrue("history write queue did not drain", drained.await(5, TimeUnit.SECONDS))
    }

    private fun awaitRecoveryPassDone(recovery: AudioHistoryRecovery) = runBlocking {
        withTimeout(5_000L) {
            recovery.currentPassJobForTest()?.join()
        }
        onMain { }
    }

    private fun awaitCleanupDone(recovery: AudioHistoryRecovery) = runBlocking {
        withTimeout(5_000L) {
            recovery.cleanupJobForTest()?.join()
        }
    }

    private val storeId: UUID = UUID.fromString("11111111-2222-3333-4444-555555555555")
    private val take1: UUID = UUID.fromString("0a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d")
    private val take2: UUID = UUID.fromString("1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d")

    private fun record(
        takeId: UUID = take1,
        generation: Long = 1L,
        createdAtMs: Long = 10_000L,
        phase: RecoveryRecordPhase = RecoveryRecordPhase.ARMABLE,
        disposition: RecoveryDisposition = RecoveryDisposition.NONE,
        attempt: UUID? = null,
    ): RecoveryRecord {
        val digest = RecoveryContextDigest.of(ByteArray(RecoveryContextDigest.BYTES) { generation.toByte() })
        val keyStage = if (phase == RecoveryRecordPhase.TERMINAL) RecoveryKeyStage.DELETE_ACKNOWLEDGED else RecoveryKeyStage.SETTLED
        return RecoveryRecord(
            identity = RecoveryRecordIdentity(takeId, generation, digest),
            createdAtMs = createdAtMs,
            keyStage = keyStage,
            phase = phase,
            disposition = disposition,
            attempt = attempt,
        )
    }

    private fun refFor(slot: Int, rec: RecoveryRecord) = RecoveryRecordRef(storeId, slot, rec.identity)

    private class FakeProtection : RecoveryProtectionPort {
        val pending = mutableSetOf<UUID>()
        val retries = AtomicInteger()
        val forgotten = CopyOnWriteArrayList<RecoveryRecordRef>()
        override fun retryClosedOnWorker() { retries.incrementAndGet() }
        override fun pendingTakeIds(): Set<UUID> = pending.toSet()
        override fun forgetDisposed(ref: RecoveryRecordRef) { forgotten += ref }
    }

    private class FakeStore(
        val storeId: UUID,
        initialSlots: List<RecoveryRecord?> = listOf(null, null),
    ) : RecoveryStorePort {
        val slots: MutableList<RecoveryRecord?> = initialSlots.toMutableList()
        val terminalCalls = CopyOnWriteArrayList<Pair<RecoveryRecordRef, RecoveryDisposition>>()
        val cleanupCalls = CopyOnWriteArrayList<RecoveryRecordRef>()
        val sealCalls = CopyOnWriteArrayList<RecoveryRecordRef>()
        val leaseCloses = CopyOnWriteArrayList<RecoveryRecordRef>()
        val reserveAttemptCalls = CopyOnWriteArrayList<RecoveryRecordRef>()

        var snapshotOverride: (() -> RecoveryStoreResult<RecoveryStoreSnapshot>)? = null
        var sealOverride: ((RecoveryRecordRef) -> RecoveryStoreResult<RecoveryReplayLeasePort>)? = null
        var contextFor: (RecoveryRecordRef) -> FrozenRecoveryContext = { ref ->
            FrozenRecoveryContext.freeze(
                ref.identity.takeId,
                10_000L,
                SpeechEngine.PARAKEET.recipeId,
                "android-pcm-s16le-16000-mono-v1",
                CleanupOptions(),
                emptyList(),
            )
        }
        var reserveAttemptOverride: ((RecoveryRecordRef) -> RecoveryStoreResult<RecoveryReplayRef>)? = null
        var leaseCloseResult: () -> RecoveryClaimRelease = { RecoveryClaimRelease.RELEASED }
        var markTerminalOverride: ((RecoveryRecordRef, RecoveryDisposition) -> RecoveryStoreResult<Unit>)? = null
        var cleanupOverride: ((RecoveryRecordRef) -> RecoveryStoreResult<Unit>)? = null

        override fun snapshotOnWorker(): RecoveryStoreResult<RecoveryStoreSnapshot> {
            snapshotOverride?.let { return it() }
            return RecoveryStoreResult.Ready(
                RecoveryStoreSnapshot(
                    RecoveryLedger.of(storeId, 100L, slots.toList()),
                    RecoveryAllocationState.NOT_QUARANTINED,
                ),
            )
        }

        override fun sealOrphanOnWorker(ref: RecoveryRecordRef): RecoveryStoreResult<RecoveryReplayLeasePort> {
            sealCalls += ref
            sealOverride?.let { return it(ref) }
            return defaultSealOrphanOnWorker(ref)
        }

        fun defaultSealOrphanOnWorker(ref: RecoveryRecordRef): RecoveryStoreResult<RecoveryReplayLeasePort> {
            val current = slots[ref.slot] ?: return RecoveryStoreResult.Unavailable(RecoveryStoreFailure.STALE_IDENTITY)
            if (current.identity != ref.identity) return RecoveryStoreResult.Unavailable(RecoveryStoreFailure.STALE_IDENTITY)
            slots[ref.slot] = current.copy(phase = RecoveryRecordPhase.SEALED)
            val lease = object : RecoveryReplayLeasePort {
                override fun contextOnWorker(): FrozenRecoveryContext = contextFor(ref)

                override fun reserveAttemptOnWorker(): RecoveryStoreResult<RecoveryReplayRef> {
                    reserveAttemptCalls += ref
                    reserveAttemptOverride?.let { return it(ref) }
                    val attempt = UUID.randomUUID()
                    val latest = slots[ref.slot] ?: return RecoveryStoreResult.Unavailable(RecoveryStoreFailure.STALE_IDENTITY)
                    slots[ref.slot] = latest.copy(phase = RecoveryRecordPhase.ATTEMPT_RESERVED, attempt = attempt)
                    return RecoveryStoreResult.Ready(RecoveryReplayRef(ref, attempt))
                }

                override fun closeOnWorker(): RecoveryClaimRelease {
                    leaseCloses += ref
                    return leaseCloseResult()
                }
            }
            return RecoveryStoreResult.Ready(lease)
        }

        override fun markTerminalOnWorker(ref: RecoveryRecordRef, disposition: RecoveryDisposition): RecoveryStoreResult<Unit> {
            terminalCalls += ref to disposition
            markTerminalOverride?.let { return it(ref, disposition) }
            val current = slots[ref.slot] ?: return RecoveryStoreResult.Unavailable(RecoveryStoreFailure.STALE_IDENTITY)
            slots[ref.slot] = current.copy(phase = RecoveryRecordPhase.TERMINAL, disposition = disposition)
            return RecoveryStoreResult.Ready(Unit)
        }

        override fun cleanupOnWorker(ref: RecoveryRecordRef): RecoveryStoreResult<Unit> {
            cleanupCalls += ref
            cleanupOverride?.let { return it(ref) }
            slots[ref.slot] = null
            return RecoveryStoreResult.Ready(Unit)
        }
    }

    private fun buildRecovery(
        store: FakeStore,
        protection: FakeProtection = FakeProtection(),
        wordsOverride: RescuedWords = words,
        resolveEngine: suspend () -> SpeechEngine? = { SpeechEngine.PARAKEET },
        notifyRecovered: () -> Unit = {},
        replayTimeoutMs: Long = 5_000L,
        saveTimeoutMs: Long = 5_000L,
        transform: suspend (String, FrozenRecoveryContext) -> RecoveredSnippetText = { raw, _ -> RecoveredSnippetText(raw, null) },
        createReplayClient: (
            RecoveryReplayRef,
            SpeechEngine,
            (RecoveryResult?) -> Unit,
            () -> Unit,
        ) -> RecoveryReplayClientPort = { replay, _, result, drained ->
            object : RecoveryReplayClientPort {
                override fun start(wanted: () -> Boolean): Boolean {
                    result(null)
                    drained()
                    return true
                }
                override fun close() = Unit
            }
        },
    ): AudioHistoryRecovery {
        val seams = AudioHistoryRecoverySeams(
            store = store,
            protection = protection,
            isMainThread = { Thread.currentThread() === mainThread },
            postToMain = { action -> mainExecutor.execute(action) },
            resolveEngine = resolveEngine,
            createReplayClient = createReplayClient,
            notifyRecovered = notifyRecovered,
            deviceTierBlocked = { false },
            replayTimeoutMs = replayTimeoutMs,
            saveTimeoutMs = saveTimeoutMs,
        )
        return AudioHistoryRecovery(
            context = testContext,
            repository = repository,
            writes = writes,
            words = wordsOverride,
            scope = scope,
            recordings = RecordingProtectionOwner(testContext, writes, scope),
            chosenEngine = { SpeechEngine.PARAKEET },
            transform = transform,
            gate = gate,
            seams = seams,
        )
    }

    private fun recoveryResult(replay: RecoveryReplayRef, text: String): RecoveryResult =
        RecoveryResult(
            replay = replay,
            firstSample = 0L,
            sampleCount = 16_000L,
            completedCapture = true,
            model = RecoveryModelIdentity.loaded(SpeechEngine.PARAKEET, SpeechEngine.PARAKEET.descriptor),
            rawText = text,
        )

    /** Replay failure: missing usable speech engine leaves orphan unsealed and untouched. */
    @Test
    fun missingSpeechEngineDefersWithoutSealingOrMarkingTerminal() {
        val rec = record(take1)
        val store = FakeStore(storeId, listOf(rec, null))
        val protection = FakeProtection()
        val recovery = buildRecovery(store, protection, resolveEngine = { null })

        onMain { recovery.foregroundStarted { true } }
        awaitRecoveryPassDone(recovery)

        assertTrue("unusable engine must not seal slot", store.sealCalls.isEmpty())
        assertTrue("unusable engine must not mark terminal", store.terminalCalls.isEmpty())
        assertTrue("unusable engine must not clean up", store.cleanupCalls.isEmpty())
        assertTrue("protection must remain intact", protection.forgotten.isEmpty())
        assertEquals(RecoveryRecordPhase.ARMABLE, store.slots[0]?.phase)
    }

    /** Replay failure: unsupported recipe/format closes lease cleanly without spending NO_REPLAY or deleting slot. */
    @Test
    fun incompatibleFrozenContextClosesLeaseWithoutTerminalOrCleanup() {
        val rec = record(take1)
        val store = FakeStore(storeId, listOf(rec, null))
        store.contextFor = { ref ->
            FrozenRecoveryContext.freeze(
                ref.identity.takeId,
                10_000L,
                "unknown-recipe",
                "android-pcm-s16le-16000-mono-v1",
                CleanupOptions(),
                emptyList(),
            )
        }
        val protection = FakeProtection()
        val recovery = buildRecovery(store, protection)

        onMain { recovery.foregroundStarted { true } }
        awaitRecoveryPassDone(recovery)

        assertEquals(1, store.sealCalls.size)
        assertTrue("incompatible format must not reserve replay attempt", store.reserveAttemptCalls.isEmpty())
        assertEquals(1, store.leaseCloses.size)
        assertTrue("incompatible record must not mark terminal", store.terminalCalls.isEmpty())
        assertTrue("incompatible record must not clean up", store.cleanupCalls.isEmpty())
        assertTrue("authenticated refs cleared on exit", recovery.authenticatedRefs().isEmpty())
    }

    private enum class FailureMode { START_FALSE, ANSWER_NULL, BLANK_TEXT, TIMEOUT }

    /** Replay failure: transport start refusal, unavailable answer, blank text, and timeout each close as NO_REPLAY. */
    @Test
    fun failedUnavailableBlankOrTimedOutReplaysSpendNoReplayAndCleanSlot() {

        FailureMode.entries.forEach { mode ->
            val rec = record(take1)
            val ref = refFor(0, rec)
            val store = FakeStore(storeId, listOf(rec, null))
            val protection = FakeProtection()
            val closedCount = AtomicInteger()
            val recovery = buildRecovery(
                store = store,
                protection = protection,
                replayTimeoutMs = if (mode == FailureMode.TIMEOUT) 25L else 5_000L,
                createReplayClient = { replay, _, result, drained ->
                    object : RecoveryReplayClientPort {
                        override fun start(wanted: () -> Boolean): Boolean {
                            assertEquals("client start runs on main thread", mainThread, Thread.currentThread())
                            return when (mode) {
                                FailureMode.START_FALSE -> {
                                    drained()
                                    false
                                }
                                FailureMode.ANSWER_NULL -> {
                                    result(null)
                                    drained()
                                    true
                                }
                                FailureMode.BLANK_TEXT -> {
                                    result(recoveryResult(replay, "   \n "))
                                    drained()
                                    true
                                }
                                FailureMode.TIMEOUT -> true
                            }
                        }

                        override fun close() {
                            closedCount.incrementAndGet()
                            if (mode == FailureMode.TIMEOUT) drained()
                        }
                    }
                },
            )

            onMain { recovery.foregroundStarted { true } }
            awaitRecoveryPassDone(recovery)

            assertEquals("$mode marks NO_REPLAY", listOf(ref to RecoveryDisposition.NO_REPLAY), store.terminalCalls)
            assertEquals("$mode releases lease", listOf(ref), store.leaseCloses)
            assertEquals("$mode cleans slot", listOf(ref), store.cleanupCalls)
            assertEquals("$mode forgets disposed ref", listOf(ref), protection.forgotten)
            assertTrue("$mode closes client", closedCount.get() >= 1)
            assertNull("$mode clears slot", store.slots[0])
            assertTrue("$mode has empty History", dao.rows.isEmpty())
            assertFalse("$mode leaves recovery idle", recovery.busy)
        }
    }

    /** Replay failure: failed History insert keeps rescued words on disk, marks TEXT_SAVED, and cleans audio slot. */
    @Test
    fun historySaveFailurePreservesRescuedWordsAndStillSettlesAudioSlot() {
        dao.failInserts = true
        val rec = record(take1)
        val ref = refFor(0, rec)
        val store = FakeStore(storeId, listOf(rec, null))
        val protection = FakeProtection()
        val toasted = AtomicInteger()
        val recovery = buildRecovery(
            store = store,
            protection = protection,
            notifyRecovered = { toasted.incrementAndGet() },
            createReplayClient = { replay, _, result, drained ->
                object : RecoveryReplayClientPort {
                    override fun start(wanted: () -> Boolean): Boolean {
                        result(recoveryResult(replay, "Keep my dictated words."))
                        drained()
                        return true
                    }
                    override fun close() = Unit
                }
            },
        )

        onMain { recovery.foregroundStarted { true } }
        awaitRecoveryPassDone(recovery)
        awaitHistoryIdle()

        assertEquals("toast suppressed when DB save fails", 0, toasted.get())
        assertEquals("rescue KEPT authorizes TEXT_SAVED", listOf(ref to RecoveryDisposition.TEXT_SAVED), store.terminalCalls)
        assertEquals("slot cleaned after rescue settles", listOf(ref), store.cleanupCalls)
        assertEquals(listOf(ref), protection.forgotten)
        assertTrue("rescued file survives for History startup recovery", File(rescueDir, "$take1.recovery-words-v1").isFile)

        // Next History startup recovery writes the rescued words into History.
        dao.failInserts = false
        val recoveredRows = runBlocking { words.recover(repository) }
        assertEquals(1, recoveredRows)
        assertEquals("Keep my dictated words.", dao.rows.values.single().finalText)
    }

    /** Replay failure: when BOTH History save and RescuedWords fail, slot is never marked terminal or deleted. */
    @Test
    fun dualHistoryAndRescueTimeoutRetainsAudioSlotWithoutLosingWords() {
        val rec = record(take1)
        val store = FakeStore(storeId, listOf(rec, null))
        val protection = FakeProtection()
        // A directory at the recovery temp-file path leaves hasPendingOrStoredWords=false while causing
        // RescuedWords.writeRecovered's FileOutputStream(temp) to throw IOException -> RescueOutcome.FAILED.
        assertTrue(File(rescueDir, "$take1.recovery-words-v1.tmp").mkdirs())
        dao.failInserts = true

        val recovery = buildRecovery(
            store = store,
            protection = protection,
            createReplayClient = { replay, _, result, drained ->
                object : RecoveryReplayClientPort {
                    override fun start(wanted: () -> Boolean): Boolean {
                        result(recoveryResult(replay, "Never lose these words."))
                        drained()
                        return true
                    }
                    override fun close() = Unit
                }
            },
        )

        onMain { recovery.foregroundStarted { true } }
        awaitRecoveryPassDone(recovery)
        awaitHistoryIdle()

        assertTrue("must not mark terminal when both DB and rescue failed", store.terminalCalls.isEmpty())
        assertTrue("must not clean audio slot when words are not durable", store.cleanupCalls.isEmpty())
        assertTrue("must not forget protection", protection.forgotten.isEmpty())
        assertEquals("lease still closed on exit", 1, store.leaseCloses.size)
        assertEquals(RecoveryRecordPhase.ATTEMPT_RESERVED, store.slots[0]?.phase)
    }

    /** Replay outcome: transform throw falls back to raw text, saves to History, notifies user, and cleans slot. */
    @Test
    fun transformFailureFallsBackToRawTextAndCompletesRecovery() {
        val rec = record(take1)
        val ref = refFor(0, rec)
        val store = FakeStore(storeId, listOf(rec, null))
        val protection = FakeProtection()
        val toasted = AtomicInteger()
        val recovery = buildRecovery(
            store = store,
            protection = protection,
            notifyRecovered = { toasted.incrementAndGet() },
            transform = { _, _ -> throw IllegalStateException("snippet matcher broke") },
            createReplayClient = { replay, _, result, drained ->
                object : RecoveryReplayClientPort {
                    override fun start(wanted: () -> Boolean): Boolean {
                        result(recoveryResult(replay, "raw recovered transcript"))
                        drained()
                        return true
                    }
                    override fun close() = Unit
                }
            },
        )

        onMain { recovery.foregroundStarted { true } }
        awaitRecoveryPassDone(recovery)
        awaitHistoryIdle()

        assertEquals(1, toasted.get())
        assertEquals("raw recovered transcript", dao.rows.values.single().finalText)
        assertEquals(listOf(ref to RecoveryDisposition.TEXT_SAVED), store.terminalCalls)
        assertEquals(listOf(ref), store.cleanupCalls)
        assertEquals(listOf(ref), protection.forgotten)
    }

    /** Busy/Unavailable deferral: snapshot Busy/Unavailable defers cleanly, then a later pass replays successfully. */
    @Test
    fun snapshotBusyAndUnavailableDeferWithoutErrorUntilStoreIsReady() {
        val rec = record(take1)
        val store = FakeStore(storeId, listOf(rec, null))
        val protection = FakeProtection()
        val snapshotResponses = ArrayDeque(
            listOf(
                RecoveryStoreResult.Busy,
                RecoveryStoreResult.Unavailable(RecoveryStoreFailure.IO_UNAVAILABLE),
            ),
        )
        store.snapshotOverride = {
            if (snapshotResponses.isNotEmpty()) {
                snapshotResponses.removeFirst()
            } else {
                store.snapshotOverride = null
                store.snapshotOnWorker()
            }
        }
        val toasted = AtomicInteger()
        val recovery = buildRecovery(
            store = store,
            protection = protection,
            notifyRecovered = { toasted.incrementAndGet() },
            createReplayClient = { replay, _, result, drained ->
                object : RecoveryReplayClientPort {
                    override fun start(wanted: () -> Boolean): Boolean {
                        result(recoveryResult(replay, "Recovered after deferral."))
                        drained()
                        return true
                    }
                    override fun close() = Unit
                }
            },
        )

        // Pass 1: Busy -> defers
        onMain { recovery.foregroundStarted { true } }
        awaitRecoveryPassDone(recovery)
        assertTrue(store.sealCalls.isEmpty())
        assertTrue(dao.rows.isEmpty())

        // Pass 2: Unavailable -> defers
        onMain { recovery.historyOpened { true } }
        awaitRecoveryPassDone(recovery)
        assertTrue(store.sealCalls.isEmpty())
        assertTrue(dao.rows.isEmpty())

        // Pass 3: Ready -> replays and saves
        onMain { recovery.historyOpened { true } }
        awaitRecoveryPassDone(recovery)
        awaitHistoryIdle()

        assertEquals(1, toasted.get())
        assertEquals("Recovered after deferral.", dao.rows.values.single().finalText)
        assertNull(store.slots[0])
    }

    /** Busy/Unavailable deferral: slot 0 seal Busy skips slot 0 safely and still replays slot 1; reserveAttempt Unavailable keeps slot recoverable. */
    @Test
    fun perSlotSealBusyAndReserveUnavailableDeferWithoutCorruptingOtherSlots() {
        val rec0 = record(take1, generation = 1L, createdAtMs = 1_000L)
        val rec1 = record(take2, generation = 2L, createdAtMs = 2_000L)
        val store = FakeStore(storeId, listOf(rec0, rec1))
        val ref0 = refFor(0, rec0)
        val ref1 = refFor(1, rec1)
        var failSealOnZero = true
        store.sealOverride = { ref ->
            if (ref == ref0 && failSealOnZero) {
                RecoveryStoreResult.Busy
            } else {
                store.defaultSealOrphanOnWorker(ref)
            }
        }
        var failReserveOnZero = true
        store.reserveAttemptOverride = { ref ->
            if (ref == ref0 && failReserveOnZero) {
                RecoveryStoreResult.Unavailable(RecoveryStoreFailure.IO_UNAVAILABLE)
            } else {
                val leaseResult = store.slots[ref.slot]!!
                val attempt = UUID.randomUUID()
                store.slots[ref.slot] = leaseResult.copy(phase = RecoveryRecordPhase.ATTEMPT_RESERVED, attempt = attempt)
                RecoveryStoreResult.Ready(RecoveryReplayRef(ref, attempt))
            }
        }

        val replayedTakes = CopyOnWriteArrayList<UUID>()
        val recovery = buildRecovery(
            store = store,
            createReplayClient = { replay, _, result, drained ->
                object : RecoveryReplayClientPort {
                    override fun start(wanted: () -> Boolean): Boolean {
                        replayedTakes += replay.record.identity.takeId
                        result(recoveryResult(replay, "Text for ${replay.record.identity.takeId}"))
                        drained()
                        return true
                    }
                    override fun close() = Unit
                }
            },
        )

        // Pass 1: slot 0 seal returns Busy -> skipped; slot 1 succeeds and cleans.
        onMain { recovery.foregroundStarted { true } }
        awaitRecoveryPassDone(recovery)
        awaitHistoryIdle()

        assertEquals(listOf(take2), replayedTakes)
        assertEquals(RecoveryRecordPhase.ARMABLE, store.slots[0]?.phase)
        assertNull(store.slots[1])

        // Pass 2: slot 0 seals, reserveAttempt returns Unavailable -> lease closed, NOT marked NO_REPLAY, stays SEALED.
        failSealOnZero = false
        onMain { recovery.historyOpened { true } }
        awaitRecoveryPassDone(recovery)

        assertEquals(listOf(take2), replayedTakes)
        assertEquals(RecoveryRecordPhase.SEALED, store.slots[0]?.phase)
        assertTrue("reserve Unavailable must not mark terminal", store.terminalCalls.none { it.first == ref0 })
        assertTrue("reserve Unavailable must not clean slot", store.cleanupCalls.none { it == ref0 })

        // Pass 3: reserveAttempt succeeds -> slot 0 replays and cleans.
        failReserveOnZero = false
        onMain { recovery.historyOpened { true } }
        awaitRecoveryPassDone(recovery)
        awaitHistoryIdle()

        assertEquals(listOf(take2, take1), replayedTakes)
        assertNull(store.slots[0])
        assertEquals(2, dao.rows.size)
    }

    /** Interrupted cleanup: uncertain lease close or Busy cleanup keeps protection pending until retry succeeds. */
    @Test
    fun interruptedCleanupDefersForgetDisposedUntilSubsequentCleanupSucceeds() {
        val rec = record(take1)
        val ref = refFor(0, rec)
        val store = FakeStore(storeId, listOf(rec, null))
        val protection = FakeProtection()

        // First: uncertain lease close skips cleanup and forgetDisposed.
        store.leaseCloseResult = { RecoveryClaimRelease.UNCERTAIN }
        val recovery = buildRecovery(
            store = store,
            protection = protection,
            createReplayClient = { replay, _, result, drained ->
                object : RecoveryReplayClientPort {
                    override fun start(wanted: () -> Boolean): Boolean {
                        result(recoveryResult(replay, "Saved text"))
                        drained()
                        return true
                    }
                    override fun close() = Unit
                }
            },
        )

        onMain { recovery.foregroundStarted { true } }
        awaitRecoveryPassDone(recovery)
        awaitHistoryIdle()

        assertEquals(listOf(ref to RecoveryDisposition.TEXT_SAVED), store.terminalCalls)
        assertTrue("uncertain lease release must forbid cleanup", store.cleanupCalls.isEmpty())
        assertTrue("uncertain lease release must not forget disposed", protection.forgotten.isEmpty())
        assertEquals(RecoveryRecordPhase.TERMINAL, store.slots[0]?.phase)

        // Second: requestCleanup runs while cleanupOnWorker returns Busy -> still does not forgetDisposed.
        store.cleanupOverride = { RecoveryStoreResult.Busy }
        recovery.requestCleanup()
        awaitCleanupDone(recovery)

        assertEquals(1, store.cleanupCalls.size)
        assertTrue("Busy cleanup must not forget disposed", protection.forgotten.isEmpty())
        assertEquals(RecoveryRecordPhase.TERMINAL, store.slots[0]?.phase)

        // Third: requestCleanup throws while querying repository -> recovers cleanly and allows retry.
        store.cleanupOverride = null
        dao.failQueries = true
        recovery.requestCleanup()
        awaitCleanupDone(recovery)
        assertTrue("query exception must defer cleanup safely", protection.forgotten.isEmpty())

        // Fourth: repository and cleanup succeed -> cleans slot and calls forgetDisposed.
        dao.failQueries = false
        recovery.requestCleanup()
        awaitCleanupDone(recovery)

        assertEquals(2, store.cleanupCalls.size)
        assertNull(store.slots[0])
        assertEquals(listOf(ref), protection.forgotten)
    }

    /** Interrupted cleanup: markTerminal Busy/Unavailable never proceeds to cleanupOnWorker or forgetDisposed. */
    @Test
    fun failedTerminalMarkDuringCleanupNeverDeletesSlotOrForgetsDisposed() {
        val rec = record(take1, phase = RecoveryRecordPhase.TERMINAL, disposition = RecoveryDisposition.TEXT_SAVED)
        val ref = refFor(0, rec)
        val store = FakeStore(storeId, listOf(rec, null))
        val protection = FakeProtection()
        store.markTerminalOverride = { _, _ -> RecoveryStoreResult.Unavailable(RecoveryStoreFailure.IO_UNAVAILABLE) }
        val recovery = buildRecovery(store, protection)

        recovery.requestCleanup()
        awaitCleanupDone(recovery)

        assertEquals(1, store.terminalCalls.size)
        assertTrue("failed markTerminal must not call cleanupOnWorker", store.cleanupCalls.isEmpty())
        assertTrue("failed markTerminal must not forgetDisposed", protection.forgotten.isEmpty())
        assertEquals(ref.identity, store.slots[0]?.identity)
    }

    /** Preemption & transport drain: deleting or admitting a live take closes transport, and busy waits for drain. */
    @Test
    fun preemptionClosesInFlightClientAndBusyRemainsTrueUntilTransportDrains() {
        val rec = record(take1)
        val store = FakeStore(storeId, listOf(rec, null))
        val protection = FakeProtection()
        val clientStarted = CountDownLatch(1)
        val clientClosed = CountDownLatch(1)
        var drainTransport: (() -> Unit)? = null

        val recovery = buildRecovery(
            store = store,
            protection = protection,
            createReplayClient = { _, _, _, drained ->
                drainTransport = drained
                object : RecoveryReplayClientPort {
                    override fun start(wanted: () -> Boolean): Boolean {
                        clientStarted.countDown()
                        return true
                    }
                    override fun close() {
                        clientClosed.countDown()
                    }
                }
            },
        )

        onMain { recovery.foregroundStarted { true } }
        assertTrue("replay client did not start", clientStarted.await(5, TimeUnit.SECONDS))
        assertTrue("recovery reports busy while transport active", recovery.busy)
        assertEquals(setOf(refFor(0, rec)), recovery.authenticatedRefs())

        recovery.deleted(setOf(take1))
        assertTrue("preemption closes active replay client", clientClosed.await(5, TimeUnit.SECONDS))
        awaitRecoveryPassDone(recovery)

        assertTrue("authenticated refs cleared after cancellation", recovery.authenticatedRefs().isEmpty())
        assertEquals(listOf(refFor(0, rec)), store.leaseCloses)
        assertEquals(listOf(refFor(0, rec) to RecoveryDisposition.NO_REPLAY), store.terminalCalls)
        assertNull(store.slots[0])
        assertTrue("busy stays true until transportDrained completes", recovery.busy)

        // A second pass must not open while the previous transport is still draining.
        onMain { recovery.historyOpened { true } }
        assertNull("no new pass starts before transport drain completes", recovery.currentPassJobForTest())

        drainTransport!!.invoke()
        assertFalse("busy clears once job ended and transport drained", recovery.busy)
    }
}
