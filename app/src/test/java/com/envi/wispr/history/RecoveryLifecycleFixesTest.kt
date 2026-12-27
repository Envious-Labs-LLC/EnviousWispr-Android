package com.envi.wispr.history

import android.content.Context
import android.content.ContextWrapper
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.cleanup.CleanupOptions
import com.envi.wispr.cleanup.EnglishSpelling
import com.envi.wispr.models.ModelSwapGate
import com.envi.wispr.recovery.*
import com.envi.wispr.snippets.RecoveredSnippetText
import com.envi.wispr.ui.DictationSessionRig
import com.envi.wispr.ui.RecoverySpeechTransport
import com.envi.wispr.ui.RecordingProtectionOwner
import com.envi.wispr.ui.RescueOutcome
import com.envi.wispr.ui.RescuedWords
import com.envi.wispr.ui.SaveOutcome
import com.envi.wispr.ui.SaveSlot
import com.envi.wispr.ui.TerminalReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Product Outcome: verified P1-2 lifecycle fixes end-to-end across [AudioHistoryRecovery],
 * [RecordingProtectionOwner], and [ProtectedHistoryDeletion] using real [RecoveryStoreCore],
 * [TranscriptRepository], [HistoryWriteQueue], [RescuedWords], and [ModelSwapGate].
 */
class RecoveryLifecycleFixesTest {
    private lateinit var tempDir: File
    private lateinit var storeDir: File
    private lateinit var rescueDir: File
    private lateinit var backend: JvmRecoveryStoreBackend
    private lateinit var store: RecoveryStoreCore
    private lateinit var mainExecutor: java.util.concurrent.ExecutorService
    private lateinit var mainThread: Thread
    private lateinit var mainDispatcher: kotlinx.coroutines.ExecutorCoroutineDispatcher
    private lateinit var appScope: CoroutineScope
    private lateinit var writesScope: CoroutineScope
    private lateinit var dao: DictationSessionRig.FakeTranscriptDao
    private lateinit var repository: TranscriptRepository
    private lateinit var writes: HistoryWriteQueue
    private lateinit var words: RescuedWords
    private lateinit var recordings: RecordingProtectionOwner
    private lateinit var gate: ModelSwapGate

    @Before fun setUp() {
        tempDir = Files.createTempDirectory("recovery-lifecycle").toFile()
        storeDir = File(tempDir, "store").apply { mkdirs() }
        rescueDir = File(tempDir, "rescued").apply { mkdirs() }
        backend = JvmRecoveryStoreBackend(storeDir)
        store = RecoveryStoreCore(backend)
        mainExecutor = Executors.newSingleThreadExecutor { Thread(it, "recovery-test-main").apply { isDaemon = true } }
        mainThread = mainExecutor.submit<Thread> { Thread.currentThread() }.get()
        mainDispatcher = mainExecutor.asCoroutineDispatcher()
        appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        writesScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        dao = DictationSessionRig.FakeTranscriptDao()
        repository = TranscriptRepository(dao, clock = { 5_000L })
        writes = HistoryWriteQueue(repository, scope = writesScope, warn = {})
        words = RescuedWords(rescueDir, appScope, wallClock = { 5_000L }, warn = {}, trackingBoundMs = 200L)
        recordings = RecordingProtectionOwner(fakeContext(), writes, appScope, store)
        gate = ModelSwapGate().apply { recovered() }
    }

    @After fun tearDown() {
        appScope.cancel()
        writesScope.cancel()
        mainDispatcher.close()
        mainExecutor.shutdownNow()
        tempDir.deleteRecursively()
    }

    private fun fakeContext(): Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    private fun cleanupOptions() = CleanupOptions(true, false, true, EnglishSpelling.AMERICAN, emptySet())

    private fun contextFixture(
        takeId: UUID = UUID.randomUUID(),
        createdAtMs: Long = 1_000L,
        recipeId: String = SpeechEngine.PARAKEET.recipeId,
    ) =
        FrozenRecoveryContext.freeze(
            takeId,
            createdAtMs,
            recipeId,
            "android-pcm-s16le-16000-mono-v1",
            cleanupOptions(),
            emptyList(),
        )

    private fun seedRecord(
        storeId: UUID,
        slot: Int,
        generation: Long,
        phase: RecoveryRecordPhase,
        keyStage: RecoveryKeyStage = RecoveryKeyStage.SETTLED,
        disposition: RecoveryDisposition = RecoveryDisposition.NONE,
        attempt: UUID? = null,
        recipeId: String = SpeechEngine.PARAKEET.recipeId,
        writeContext: Boolean = keyStage == RecoveryKeyStage.SETTLED,
        writeAudio: Boolean = phase in setOf(
            RecoveryRecordPhase.ARMABLE,
            RecoveryRecordPhase.WRITING,
            RecoveryRecordPhase.SEALED,
            RecoveryRecordPhase.ATTEMPT_RESERVED,
            RecoveryRecordPhase.NATIVE_CONSUMED,
            RecoveryRecordPhase.TEXT_PENDING,
        ),
        existingSlots: List<RecoveryRecord?>? = null,
    ): Pair<RecoveryRecordRef, RecoveryRecord> {
        val ctx = contextFixture(createdAtMs = generation * 100L, recipeId = recipeId)
        val encoded = RecoveryContextCodec.encode(ctx)
        val identity = RecoveryRecordIdentity(ctx.takeId, generation, RecoveryContextCodec.digest(encoded))
        val record = RecoveryRecord(identity, ctx.createdAtMs, keyStage, phase, disposition, attempt)
        val ref = RecoveryRecordRef(storeId, slot, identity)
        if (keyStage == RecoveryKeyStage.SETTLED) {
            val key = backend.generateAesKey()
            backend.putKey(RecoveryKeyAliases.of(ref), key)
            if (writeContext) {
                val frame = RecoveryFrameCodec.seal(
                    RecoveryFrameHeader(identity, RecoveryFrameKind.CONTEXT, 0L, 0L, 0),
                    encoded,
                    key,
                )
                backend.writeContext(slot, frame)
            }
            if (writeAudio) {
                backend.root.mkdirs()
                val pcm = byteArrayOf(1, 0, 2, 0, 3, 0, 4, 0)
                val audioFrame = RecoveryFrameCodec.seal(
                    RecoveryFrameHeader(identity, RecoveryFrameKind.AUDIO, 0L, 0L, pcm.size / 2),
                    pcm,
                    key,
                )
                val footer = RecoveryFrameCodec.seal(
                    RecoveryFrameHeader(identity, RecoveryFrameKind.COMPLETED_CAPTURE, 1L, 2L, 2),
                    byteArrayOf(),
                    key,
                )
                backend.audioFile(slot).writeBytes(audioFrame + footer)
            }
        }
        val baseSlots = existingSlots ?: (if (backend.hasLedger()) backend.readLedger().slots else listOf(null, null))
        val updated = baseSlots.mapIndexed { idx, old -> if (idx == slot) record else old }
        backend.writeRawLedger(RecoveryLedger.of(storeId, maxOf(generation + 1L, 10L), updated))
        return ref to record
    }

    private fun newRecovery(
        resolveEngineForRecipe: suspend (String) -> SpeechEngine? = { recipeId ->
            if (recipeId == SpeechEngine.PARAKEET.recipeId) SpeechEngine.PARAKEET else null
        },
        showRecoveredToast: () -> Unit = {},
        transportFactory: (
            engine: SpeechEngine,
            result: (RecoveryResult?) -> Unit,
            drained: () -> Unit,
        ) -> RecoverySpeechTransport = { _, result, drained ->
            object : RecoverySpeechTransport {
                override fun admit(wanted: () -> Boolean): Boolean = false
                override fun bind(replay: RecoveryReplayRef): Boolean = false
                override fun close() { result(null); drained() }
            }
        },
    ): AudioHistoryRecovery = AudioHistoryRecovery(
        context = fakeContext(),
        repository = repository,
        writes = writes,
        words = words,
        scope = appScope,
        recordings = recordings,
        chosenEngine = { SpeechEngine.PARAKEET },
        transform = { raw, _ -> RecoveredSnippetText(raw, null) },
        gate = gate,
        store = store,
        mainDispatcher = mainDispatcher,
        isMainThread = { Thread.currentThread() === mainThread },
        postMain = { mainExecutor.execute(it) },
        deviceSupported = { true },
        resolveEngineForRecipe = resolveEngineForRecipe,
        showRecoveredToast = showRecoveredToast,
        transportFactory = transportFactory,
    )

    private fun newDeletion(audio: AudioHistoryRecovery): ProtectedHistoryDeletion =
        ProtectedHistoryDeletion(fakeContext(), repository, words, recordings, audio, store)

    private suspend fun drainScopeJobs() {
        withTimeout(10_000L) {
            val rootJob = appScope.coroutineContext[Job]!!
            while (true) {
                val active = rootJob.children.filter { !it.isCompleted }.toList()
                if (active.isEmpty()) break
                active.forEach { it.join() }
            }
        }
    }

    private fun awaitHistoryQueueIdle() {
        val marker = CompletableDeferred<Unit>()
        writes.enqueue("test_marker") { marker.complete(Unit) }
        runBlocking { withTimeout(5_000L) { marker.await() } }
    }

    private suspend fun runForegroundPass(audio: AudioHistoryRecovery) {
        val lease = withContext(mainDispatcher) {
            audio.foregroundStarted { true }
        }
        drainScopeJobs()
        withContext(mainDispatcher) { lease.close() }
    }

    private suspend fun runCleanup(audio: AudioHistoryRecovery) {
        audio.requestCleanup()
        drainScopeJobs()
    }

    @Test fun audioHistoryRecoveryReclaimsIntermediateOrphansInPassAndCleanup() = runBlocking {
        val storeId = UUID.randomUUID()
        val audio = newRecovery()

        // Pass.run() clears RESERVED + NOT_ISSUED and ATTEMPT_RESERVED + SETTLED.
        seedRecord(storeId, slot = 0, generation = 1L, phase = RecoveryRecordPhase.RESERVED, keyStage = RecoveryKeyStage.NOT_ISSUED)
        val (ref1, _) = seedRecord(
            storeId, slot = 1, generation = 2L, phase = RecoveryRecordPhase.ATTEMPT_RESERVED, attempt = UUID.randomUUID(),
        )
        runForegroundPass(audio)
        assertEquals(listOf(null, null), backend.readLedger().slots)
        assertFalse(backend.hasKey(RecoveryKeyAliases.of(ref1)))

        // requestCleanup() clears NATIVE_CONSUMED and TEXT_PENDING without starting ASR replay.
        val (ref2, _) = seedRecord(
            storeId, slot = 0, generation = 3L, phase = RecoveryRecordPhase.NATIVE_CONSUMED, attempt = UUID.randomUUID(),
        )
        val (ref3, _) = seedRecord(
            storeId, slot = 1, generation = 4L, phase = RecoveryRecordPhase.TEXT_PENDING, attempt = UUID.randomUUID(),
        )
        runCleanup(audio)
        assertEquals(listOf(null, null), backend.readLedger().slots)
        assertFalse(backend.hasKey(RecoveryKeyAliases.of(ref2)))
        assertFalse(backend.hasKey(RecoveryKeyAliases.of(ref3)))
    }

    @Test fun audioHistoryRecoveryReclaimsOrphansAndCreateMayHaveRunSafelyWhenClaimed() = runBlocking {
        val storeId = UUID.randomUUID()
        val audio = newRecovery()

        val (refCreate, _) = seedRecord(
            storeId, slot = 0, generation = 1L, phase = RecoveryRecordPhase.RESERVED, keyStage = RecoveryKeyStage.CREATE_MAY_HAVE_RUN,
        )
        backend.putKey(RecoveryKeyAliases.of(refCreate), backend.generateAesKey())
        val (refPendingWords, recPendingWords) = seedRecord(
            storeId, slot = 1, generation = 2L, phase = RecoveryRecordPhase.TEXT_PENDING, attempt = UUID.randomUUID(),
        )
        // Track pending rescued words for slot 1.
        File(rescueDir, "${refPendingWords.identity.takeId}.words").writeText("5000\nkept rescue")

        runForegroundPass(audio)
        runCleanup(audio)

        val slots = backend.readLedger().slots
        assertNull("Idle CREATE_MAY_HAVE_RUN slot is reclaimed once all 3 claims are free", slots[0])
        assertFalse(backend.hasKey(RecoveryKeyAliases.of(refCreate)))
        assertEquals("In-flight rescued words take is not prematurely reclaimed", recPendingWords.identity, slots[1]?.identity)
    }

    @Test fun foregroundStopAfterReserveAttemptLetsInFlightReplayFinishAndSavesRecoveredWords() = runBlocking {
        val storeId = UUID.randomUUID()
        val (refSealed, _) = seedRecord(storeId, slot = 0, generation = 1L, phase = RecoveryRecordPhase.SEALED)
        val reserveEntered = CountDownLatch(1)
        val allowReserveCommit = CountDownLatch(1)
        val reserveCommitReleased = java.util.concurrent.atomic.AtomicBoolean(false)
        val boundLatch = CountDownLatch(1)
        val resultGate = CompletableDeferred<RecoveryResult?>()
        var toastCount = 0
        backend.onWriteLedger = { ledger ->
            if (ledger.slots[0]?.phase == RecoveryRecordPhase.ATTEMPT_RESERVED) {
                backend.onWriteLedger = null
                reserveEntered.countDown()
                if (!allowReserveCommit.await(30, TimeUnit.SECONDS)) {
                    throw AssertionError("reserve commit gate timed out")
                }
                reserveCommitReleased.set(true)
            }
        }
        val audio = newRecovery(
            showRecoveredToast = { toastCount++ },
            transportFactory = { _, result, drained ->
                var hasPermit = false
                object : RecoverySpeechTransport {
                    override fun admit(wanted: () -> Boolean): Boolean {
                        val ok = gate.admitTake { gate.idle && wanted() } == ModelSwapGate.Admission.ADMITTED
                        if (ok) hasPermit = true else drained()
                        return ok
                    }
                    override fun bind(replay: RecoveryReplayRef): Boolean {
                        boundLatch.countDown()
                        resultGate.invokeOnCompletion {
                            result(resultGate.getCompleted())
                            drained()
                        }
                        return true
                    }
                    override fun close() {
                        if (hasPermit) { hasPermit = false; gate.releaseTake() }
                        drained()
                    }
                }
            },
        )
        val lease = withContext(mainDispatcher) { audio.foregroundStarted { true } }
        try {
            assertTrue("expected worker to enter reserveAttemptOnWorker()", reserveEntered.await(10, TimeUnit.SECONDS))
            // Simulate SettingsActivity.onStop() / rotation while reserveAttemptOnWorker() is mid-commit.
            withContext(mainDispatcher) { lease.close() }
            allowReserveCommit.countDown()
            assertTrue("in-flight attempt must survive foreground stop and bind after reservation", boundLatch.await(10, TimeUnit.SECONDS))
            assertTrue("worker must pass reserve commit gate without timing out", reserveCommitReleased.get())
            assertEquals(RecoveryRecordPhase.ATTEMPT_RESERVED, backend.readLedger().slots[0]?.phase)
            resultGate.complete(
                RecoveryResult(
                    replay = RecoveryReplayRef(refSealed, backend.readLedger().slots[0]!!.attempt!!),
                    firstSample = 0L,
                    sampleCount = 2L,
                    completedCapture = true,
                    model = RecoveryModelIdentity.loaded(SpeechEngine.PARAKEET, SpeechEngine.PARAKEET.descriptor),
                    rawText = "recovered after rotation",
                ),
            )
            drainScopeJobs()
            awaitHistoryQueueIdle()
        } finally {
            backend.onWriteLedger = null
            allowReserveCommit.countDown()
            resultGate.complete(null)
            withContext(mainDispatcher) { lease.close() }
        }

        val savedRow = dao.findByTakeId(refSealed.identity.takeId.toString())
        assertNotNull("in-flight reserved replay must finish saving after onStop()", savedRow)
        assertEquals("recovered after rotation", savedRow!!.finalText)
        assertEquals("toast must be suppressed while backgrounded", 0, toastCount)
        assertNull("slot cleaned up after TEXT_SAVED", backend.readLedger().slots[0])
    }

    @Test fun recoveryDefersWhenRecordingEngineRecipeIsNotInstalledInsteadOfReplayingThroughOtherEngine() = runBlocking {
        val storeId = UUID.randomUUID()
        val (refCohere, _) = seedRecord(
            storeId,
            slot = 0,
            generation = 1L,
            phase = RecoveryRecordPhase.SEALED,
            recipeId = SpeechEngine.COHERE_SMALL.recipeId,
        )
        val cohereAvailable = AtomicBoolean(false)
        var bindCalls = 0
        val audio = newRecovery(
            resolveEngineForRecipe = { recipeId ->
                when (recipeId) {
                    SpeechEngine.PARAKEET.recipeId -> SpeechEngine.PARAKEET
                    SpeechEngine.COHERE_SMALL.recipeId -> if (cohereAvailable.get()) SpeechEngine.COHERE_SMALL else null
                    else -> null
                }
            },
            transportFactory = { engine, result, drained ->
                var hasPermit = false
                object : RecoverySpeechTransport {
                    override fun admit(wanted: () -> Boolean): Boolean {
                        val ok = gate.admitTake { gate.idle && wanted() } == ModelSwapGate.Admission.ADMITTED
                        if (ok) hasPermit = true else drained()
                        return ok
                    }
                    override fun bind(replay: RecoveryReplayRef): Boolean {
                        bindCalls++
                        assertEquals(SpeechEngine.COHERE_SMALL, engine)
                        result(
                            RecoveryResult(
                                replay = replay,
                                firstSample = 0L,
                                sampleCount = 2L,
                                completedCapture = true,
                                model = RecoveryModelIdentity.loaded(SpeechEngine.COHERE_SMALL, SpeechEngine.COHERE_SMALL.descriptor),
                                rawText = "cohere words",
                            ),
                        )
                        drained()
                        return true
                    }
                    override fun close() {
                        if (hasPermit) { hasPermit = false; gate.releaseTake() }
                        drained()
                    }
                }
            },
        )
        // First pass: only Parakeet is usable -> Cohere recording must remain untouched & SEALED.
        runForegroundPass(audio)
        assertEquals(0, bindCalls)
        assertEquals(RecoveryRecordPhase.SEALED, backend.readLedger().slots[0]?.phase)
        assertNull(backend.readLedger().slots[0]?.attempt)
        assertTrue(backend.hasKey(RecoveryKeyAliases.of(refCohere)))

        // Second pass: Cohere becomes usable -> recovers using Cohere Small.
        cohereAvailable.set(true)
        runForegroundPass(audio)
        awaitHistoryQueueIdle()
        assertEquals(1, bindCalls)
        assertEquals("cohere words", dao.findByTakeId(refCohere.identity.takeId.toString())?.finalText)
        assertNull(backend.readLedger().slots[0])
    }

    @Test fun dualHistoryAndRescueFailureReleasesFileLockAndKeepsSlotReplayEligible() = runBlocking {
        val takeId = UUID.randomUUID()
        val protection = recordings.begin(takeId.toString(), 1_000L)
        val armed = CountDownLatch(1)
        protection.arm(cleanupOptions(), emptyList(), SpeechEngine.PARAKEET.recipeId) { armed.countDown() }
        assertTrue(armed.await(5, TimeUnit.SECONDS))
        val ref = checkNotNull(protection.recordRef)

        val failedSave = SaveSlot().apply { answer(SaveOutcome.Failed(IllegalStateException("db failed"))) { 1_000L } }
        protection.observeWords(failedSave, CompletableDeferred(RescueOutcome.FAILED))
        protection.ended(TerminalReason.COMPLETED)
        assertTrue("dual failure must release FileLocks promptly", withTimeout(5_000L) { protection.awaitConfirmedEnding() })
        assertFalse(takeId in recordings.pendingTakeIds())
        assertEquals(RecoveryRecordPhase.ARMABLE, backend.readLedger().slots[0]?.phase)
        assertTrue(backend.hasKey(RecoveryKeyAliases.of(ref)))

        val sealed = store.sealOrphanOnWorker(ref)
        assertTrue("MAIN_0 lock must be released so recovery can seal slot", sealed is RecoveryStoreResult.Ready)
        assertEquals(RecoveryClaimRelease.RELEASED, (sealed as RecoveryStoreResult.Ready).value.closeOnWorker())
    }

    @Test fun runtimeAudioAndAsrDeathsWithoutCancelPreserveSealedBackupForReplay() = runBlocking {
        for (reason in listOf(
            TerminalReason.AUDIO_PROCESS_DIED,
            TerminalReason.ASR_PROCESS_DIED,
            TerminalReason.CAPTURE_CLOSE_UNSAFE,
        )) {
            val takeId = UUID.randomUUID()
            val protection = recordings.begin(takeId.toString(), 1_000L)
            val armed = CountDownLatch(1)
            protection.arm(cleanupOptions(), emptyList(), SpeechEngine.PARAKEET.recipeId) { armed.countDown() }
            assertTrue(armed.await(5, TimeUnit.SECONDS))
            val ref = checkNotNull(protection.recordRef)

            protection.ended(reason)
            assertTrue("expected releaseForReplay to finish for $reason", withTimeout(5_000L) { protection.awaitConfirmedEnding() })
            assertFalse(takeId in recordings.pendingTakeIds())
            assertEquals("slot for $reason must remain non-terminal", RecoveryRecordPhase.ARMABLE, backend.readLedger().slots[0]?.phase)
            assertEquals(RecoveryDisposition.NONE, backend.readLedger().slots[0]?.disposition)
            assertTrue(backend.hasKey(RecoveryKeyAliases.of(ref)))

            val sealed = store.sealOrphanOnWorker(ref)
            assertTrue("MAIN_0 lock must be released after $reason", sealed is RecoveryStoreResult.Ready)
            assertEquals(RecoveryClaimRelease.RELEASED, (sealed as RecoveryStoreResult.Ready).value.closeOnWorker())
            // Clean slot before next loop iteration.
            assertTrue(store.markTerminalOnWorker(ref, RecoveryDisposition.NO_REPLAY) is RecoveryStoreResult.Ready)
            assertTrue(store.cleanupOnWorker(ref) is RecoveryStoreResult.Ready)
        }

        // Control: cancel() + AUDIO_PROCESS_DIED marks DISCARDED and deletes files.
        val cancelledTake = UUID.randomUUID()
        val cancelledProtection = recordings.begin(cancelledTake.toString(), 2_000L)
        val armedCancelled = CountDownLatch(1)
        cancelledProtection.arm(cleanupOptions(), emptyList(), SpeechEngine.PARAKEET.recipeId) { armedCancelled.countDown() }
        assertTrue(armedCancelled.await(5, TimeUnit.SECONDS))
        val cancelledRef = checkNotNull(cancelledProtection.recordRef)
        cancelledProtection.cancel()
        cancelledProtection.ended(TerminalReason.AUDIO_PROCESS_DIED)
        assertTrue(withTimeout(5_000L) { cancelledProtection.awaitConfirmedEnding() })
        drainScopeJobs()
        assertNull("cancelled runtime death must remove slot", backend.readLedger().slots[0])
        assertFalse(backend.hasKey(RecoveryKeyAliases.of(cancelledRef)))
    }

    @Test fun audioHistoryRecoveryAdmitsGateBeforeAttemptReserveAndPreservesSealedWhenPreempted() = runBlocking {
        val storeId = UUID.randomUUID()
        val (refSealed, recSealed) = seedRecord(storeId, slot = 0, generation = 1L, phase = RecoveryRecordPhase.SEALED)

        // Case 1: Gate closes AFTER Pass.run() enters replay(), right before transport.admit() runs ->
        // admit() must run, refuse, skip reserveAttemptOnWorker(), skip bind(), and preserve SEALED.
        var admitCalls = 0
        var bindCalls = 0
        val audioBlockedAtAdmit = newRecovery { _, result, drained ->
            object : RecoverySpeechTransport {
                override fun admit(wanted: () -> Boolean): Boolean {
                    admitCalls++
                    gate.beginSwap()
                    val allowed = gate.admitTake { gate.idle && wanted() } == ModelSwapGate.Admission.ADMITTED
                    if (!allowed) { result(null); drained() }
                    return allowed
                }
                override fun bind(replay: RecoveryReplayRef): Boolean { bindCalls++; return true }
                override fun close() { result(null); drained() }
            }
        }
        runForegroundPass(audioBlockedAtAdmit)
        assertEquals(1, admitCalls)
        assertEquals(0, bindCalls)
        assertEquals(RecoveryRecordPhase.SEALED, backend.readLedger().slots[0]?.phase)
        assertNull(backend.readLedger().slots[0]?.attempt)
        assertFalse(audioBlockedAtAdmit.busy)

        // Case 1b: wanted() flips false after transport creation, before admit() -> admit() refuses cleanly.
        gate.endSwap()
        var wantedAdmitCalls = 0
        var wantedBindCalls = 0
        var leaseToCancel: AutoCloseable? = null
        val audioPreemptedAtAdmit = newRecovery { _, result, drained ->
            object : RecoverySpeechTransport {
                override fun admit(wanted: () -> Boolean): Boolean {
                    wantedAdmitCalls++
                    leaseToCancel?.close()
                    val allowed = gate.admitTake { gate.idle && wanted() } == ModelSwapGate.Admission.ADMITTED
                    if (!allowed) { result(null); drained() }
                    return allowed
                }
                override fun bind(replay: RecoveryReplayRef): Boolean { wantedBindCalls++; return true }
                override fun close() { result(null); drained() }
            }
        }
        val lease = withContext(mainDispatcher) {
            audioPreemptedAtAdmit.foregroundStarted { true }.also { leaseToCancel = it }
        }
        drainScopeJobs()
        withContext(mainDispatcher) { lease.close() }
        assertEquals(1, wantedAdmitCalls)
        assertEquals(0, wantedBindCalls)
        assertEquals(RecoveryRecordPhase.SEALED, backend.readLedger().slots[0]?.phase)
        assertNull(backend.readLedger().slots[0]?.attempt)
        assertFalse(audioPreemptedAtAdmit.busy)

        // Case 2: Gate is idle -> exact order is admit() -> ATTEMPT_RESERVED persisted -> bind(replay) -> TEXT_SAVED!
        gate.endSwap()
        val events = CopyOnWriteArrayList<String>()
        val audioReady = newRecovery { _, result, drained ->
            var hasPermit = false
            object : RecoverySpeechTransport {
                override fun admit(wanted: () -> Boolean): Boolean {
                    val admitted = gate.admitTake { gate.idle && wanted() } == ModelSwapGate.Admission.ADMITTED
                    if (admitted) hasPermit = true else drained()
                    events += "admit:$admitted"
                    return admitted
                }

                override fun bind(replay: RecoveryReplayRef): Boolean {
                    val persisted = backend.readLedger().slots[replay.record.slot]!!
                    events += "bind:${persisted.phase}:${persisted.attempt == replay.attempt}"
                    result(
                        RecoveryResult(
                            replay = replay,
                            firstSample = 0L,
                            sampleCount = 2L,
                            completedCapture = true,
                            model = RecoveryModelIdentity.loaded(SpeechEngine.PARAKEET, SpeechEngine.PARAKEET.descriptor),
                            rawText = "recovered speech",
                        ),
                    )
                    drained()
                    return true
                }

                override fun close() {
                    if (hasPermit) {
                        hasPermit = false
                        gate.releaseTake()
                    }
                    drained()
                }
            }
        }

        // Verify replay does not prematurely spend attempt when stopped before admit completes.
        runForegroundPass(audioReady)
        awaitHistoryQueueIdle()

        assertEquals(listOf("admit:true", "bind:ATTEMPT_RESERVED:true"), events.toList())
        val savedRow = dao.findByTakeId(refSealed.identity.takeId.toString())
        assertNotNull("Recovered transcript should be saved to History", savedRow)
        assertEquals("recovered speech", savedRow!!.finalText)
        assertNull("Slot cleaned up after TEXT_SAVED", backend.readLedger().slots[0])
        assertFalse(audioReady.busy)
        assertEquals(RecoveryRecordPhase.SEALED, recSealed.phase)
    }

    @Test fun audioHistoryRecoveryClearsPermanentCorruptContextWithoutDiscardingTransientIoFailure() = runBlocking {
        val storeId = UUID.randomUUID()
        // Slot 0 has 0-byte context (permanently corrupt); slot 1 has valid SEALED speech.
        val (refCorrupt, _) = seedRecord(storeId, slot = 0, generation = 1L, phase = RecoveryRecordPhase.SEALED)
        backend.contextFile(0).writeBytes(ByteArray(0))
        val (refHealthy, _) = seedRecord(storeId, slot = 1, generation = 2L, phase = RecoveryRecordPhase.SEALED)

        val audio = newRecovery { _, result, drained ->
            var hasPermit = false
            object : RecoverySpeechTransport {
                override fun admit(wanted: () -> Boolean): Boolean {
                    val ok = gate.admitTake { gate.idle && wanted() } == ModelSwapGate.Admission.ADMITTED
                    if (ok) hasPermit = true else drained()
                    return ok
                }
                override fun bind(replay: RecoveryReplayRef): Boolean {
                    result(
                        RecoveryResult(
                            replay = replay,
                            firstSample = 0L,
                            sampleCount = 2L,
                            completedCapture = true,
                            model = RecoveryModelIdentity.loaded(SpeechEngine.PARAKEET, SpeechEngine.PARAKEET.descriptor),
                            rawText = "healthy slot survived",
                        ),
                    )
                    drained()
                    return true
                }
                override fun close() {
                    if (hasPermit) { hasPermit = false; gate.releaseTake() }
                    drained()
                }
            }
        }
        runForegroundPass(audio)
        awaitHistoryQueueIdle()

        assertEquals(listOf(null, null), backend.readLedger().slots)
        assertFalse(backend.hasKey(RecoveryKeyAliases.of(refCorrupt)))
        assertFalse(backend.hasKey(RecoveryKeyAliases.of(refHealthy)))
        assertFalse(backend.poisonedEverObserved)
        assertNotNull(dao.findByTakeId(refHealthy.identity.takeId.toString()))

        // Transient IO_UNAVAILABLE when opening context (directory instead of regular file) preserves SEALED!
        val (refTransient, recTransient) = seedRecord(storeId, slot = 0, generation = 3L, phase = RecoveryRecordPhase.SEALED)
        backend.contextFile(0).delete()
        backend.contextFile(0).mkdirs()
        runForegroundPass(audio)
        assertEquals(RecoveryRecordPhase.SEALED, backend.readLedger().slots[0]?.phase)
        assertTrue(backend.hasKey(RecoveryKeyAliases.of(refTransient)))
        assertEquals(recTransient.identity, backend.readLedger().slots[0]?.identity)
    }

    @Test fun recordingProtectionFinishRetainsPendingOnCleanupAndMetadataBusyUntilRetryClears() = runBlocking {
        // Sub-case A: markTerminal succeeds (Ready) while cleanupOnWorker hits Busy (AUDIO_0 held).
        val takeA = UUID.randomUUID()
        val protectionA = recordings.begin(takeA.toString(), 1_000L)
        val armedA = CountDownLatch(1)
        protectionA.arm(cleanupOptions(), emptyList(), SpeechEngine.PARAKEET.recipeId) { armedA.countDown() }
        assertTrue(armedA.await(5, TimeUnit.SECONDS))
        assertTrue(takeA in recordings.pendingTakeIds())

        backend.peerHeldLocks = setOf(RecoveryLockName.AUDIO_0)
        val savedSlotA = SaveSlot().apply { answer(SaveOutcome.Saved(10L)) { 1_000L } }
        protectionA.observeWords(savedSlotA, CompletableDeferred(RescueOutcome.KEPT))
        protectionA.ended(TerminalReason.COMPLETED)
        assertTrue("Confirmed terminal transition even while AUDIO_0 busy", protectionA.awaitConfirmedEnding())
        assertTrue("pending MUST retain takeId until cleanupOnWorker succeeds", takeA in recordings.pendingTakeIds())
        assertEquals(RecoveryRecordPhase.TERMINAL, backend.readLedger().slots[0]?.phase)

        // Release AUDIO_0 and invoke retryClosedOnWorker -> deletes slot + drops pending.
        backend.peerHeldLocks = emptySet()
        recordings.retryClosedOnWorker()
        assertFalse(takeA in recordings.pendingTakeIds())
        assertNull(backend.readLedger().slots[0])

        // Sub-case B: markTerminal itself returns Busy (STORE held) -> pending retained, retry via requestCleanup clears.
        val takeB = UUID.randomUUID()
        val protectionB = recordings.begin(takeB.toString(), 2_000L)
        val armedB = CountDownLatch(1)
        protectionB.arm(cleanupOptions(), emptyList(), SpeechEngine.PARAKEET.recipeId) { armedB.countDown() }
        assertTrue(armedB.await(5, TimeUnit.SECONDS))

        backend.peerHeldLocks = setOf(RecoveryLockName.STORE)
        protectionB.ended(TerminalReason.NO_SPEECH)
        assertFalse(protectionB.awaitConfirmedEnding())
        assertTrue("pending MUST retain takeId on STORE Busy", takeB in recordings.pendingTakeIds())

        backend.peerHeldLocks = emptySet()
        val audio = newRecovery()
        runCleanup(audio)
        assertFalse(takeB in recordings.pendingTakeIds())
        assertNull(backend.readLedger().slots[0])
    }

    @Test fun protectedHistoryDeletionUnbricksQuarantinedAndEmptyIncompleteWhileFailingClosedOnBusyOrUnknownData() = runBlocking {
        val audio = newRecovery()
        val deletion = newDeletion(audio)

        suspend fun seedDbAndRescue(text: String = "row text"): String {
            val takeId = UUID.randomUUID().toString()
            dao.insert(
                TranscriptEntity(
                    originalText = text,
                    finalText = text,
                    createdAtMs = 1_000L,
                    durationMs = 500L,
                    speechEngine = "Parakeet",
                    polishEngine = "Off",
                    polishLatencyMs = 0L,
                    insertionResult = "history_only",
                    status = TranscriptEntity.STATUS_COMPLETED,
                    takeId = takeId,
                ),
            )
            File(rescueDir, "$takeId.words").writeText("1000\n$text")
            return takeId
        }

        // Case 1: Empty incomplete root (root + lock files exist, zero ledger.v1, zero data files) -> deletes cleanly!
        backend.createIncompleteRoot(withDataFiles = false)
        seedDbAndRescue("incomplete empty root")
        deletion.deleteAll()
        assertEquals(0, dao.rows.size)
        assertTrue(rescueDir.listFiles().orEmpty().isEmpty())

        // Case 2: Incomplete root WITH data file -> MUST fail closed and keep history untouched!
        backend.createIncompleteRoot(withDataFiles = true)
        seedDbAndRescue("unknown data occupant")
        assertThrows(HistoryDeletionUnavailable::class.java) { runBlocking { deletion.deleteAll() } }
        assertEquals(1, dao.rows.size)
        backend.contextFile(0).delete()

        // Case 3: Quarantined store + CREATE_MAY_HAVE_RUN + corrupt-context SETTLED slot -> succeeds, tombstones, cleans up both slots, preserves quarantine!
        val storeId = UUID.randomUUID()
        val (_, recCreate) = seedRecord(
            storeId, slot = 0, generation = 1L, phase = RecoveryRecordPhase.RESERVED, keyStage = RecoveryKeyStage.CREATE_MAY_HAVE_RUN,
        )
        val (refCorruptSealed, _) = seedRecord(
            storeId, slot = 1, generation = 2L, phase = RecoveryRecordPhase.SEALED, keyStage = RecoveryKeyStage.SETTLED,
        )
        backend.contextFile(1).writeBytes(ByteArray(0))
        backend.quarantineAllocation()
        val dbTake = seedDbAndRescue("quarantined db row")

        deletion.deleteAll()
        assertEquals(0, dao.rows.size)
        assertTrue(rescueDir.listFiles().orEmpty().isEmpty())
        assertTrue(repository.isTakeDeleted(dbTake))
        assertTrue(repository.isTakeDeleted(recCreate.identity.takeId.toString()))
        assertTrue(repository.isTakeDeleted(refCorruptSealed.identity.takeId.toString()))
        assertNull("Corrupt SEALED slot cleaned up after deleteAll commit", backend.readLedger().slots[1])
        assertNull("CREATE_MAY_HAVE_RUN slot cleaned up once all 3 claims are free", backend.readLedger().slots[0])
        assertTrue(backend.isQuarantined())

        // Case 4: Live AUDIO_1 claim Busy on a TERMINAL slot winding down after cancellation ->
        // deleteAll() MUST succeed, tombstone the takeId, and preserve fail-closed behavior for live SEALED slots!
        val (refTerminalBusy, _) = seedRecord(
            storeId,
            slot = 0,
            generation = 3L,
            phase = RecoveryRecordPhase.TERMINAL,
            keyStage = RecoveryKeyStage.SETTLED,
            disposition = RecoveryDisposition.NO_REPLAY,
            existingSlots = listOf(null, null),
        )
        backend.peerHeldLocks = setOf(RecoveryLockName.AUDIO_0)
        val terminalBusyDbTake = seedDbAndRescue("terminal busy winding down")
        deletion.deleteAll()
        assertEquals(0, dao.rows.size)
        assertTrue(repository.isTakeDeleted(terminalBusyDbTake))
        assertTrue(repository.isTakeDeleted(refTerminalBusy.identity.takeId.toString()))
        backend.peerHeldLocks = emptySet()
        assertTrue(store.cleanupOnWorker(refTerminalBusy) is RecoveryStoreResult.Ready)

        // Case 5: Live AUDIO_1 claim Busy on a healthy SEALED slot -> MUST fail closed!
        seedRecord(storeId, slot = 1, generation = 4L, phase = RecoveryRecordPhase.SEALED, keyStage = RecoveryKeyStage.SETTLED)
        backend.peerHeldLocks = setOf(RecoveryLockName.AUDIO_1)
        seedDbAndRescue("busy slot fails closed")
        assertThrows(HistoryDeletionUnavailable::class.java) { runBlocking { deletion.deleteAll() } }
        assertEquals(1, dao.rows.size)

        // Case 6: Corrupt ledger.v1 -> MUST fail closed!
        backend.peerHeldLocks = emptySet()
        backend.failReadLedger = RecoveryStoreFailure.MALFORMED
        assertThrows(HistoryDeletionUnavailable::class.java) { runBlocking { deletion.deleteAll() } }
        assertEquals(1, dao.rows.size)
    }
}
