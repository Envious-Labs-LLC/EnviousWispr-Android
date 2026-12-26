package com.envi.wispr.models

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import kotlin.reflect.full.declaredMemberFunctions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome (F5, F6) and Drift Guard (F8):
 * - Product Outcome: `runDeliveryPreflightAndTransfer` hashes pre-existing verified staging once across preflight +
 *   download + deferred idle admissions, calls `download` once and retries via `admitVerifiedStaging`, backs off
 *   exponentially on idle swap contention, honors Pause during `STAGED`, and reclaims failed-update quarantines
 *   BEFORE checking free storage so tight-storage retries succeed.
 * - Drift Guard: `ModelDeliveryWorker.pause`, `cancel`, `enqueueRemove`, and `cancelCaptured` stay `suspend` on
 *   `Dispatchers.IO`, and `TranscriptionScreen.kt` invokes `pause` inside `ModelDeliveryWorker.launch`.
 */
class ModelDeliveryWorkerTest {
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun descriptor(bytes: ByteArray, revision: String = R1) = ModelDescriptor(
        id = "demo",
        engineId = "test",
        displayName = "Demo",
        creator = "Test",
        license = "Test",
        notice = "",
        pinnedRevision = revision,
        files = listOf(ModelFile("model.bin", bytes.size.toLong(), hash(bytes), "https://huggingface.co/test/model/resolve/$revision/model.bin")),
    )

    /**
     * Product Outcome (F5): exercises the full production worker preflight-to-admission sequence with complete
     * verified staging from a prior attempt, 2 deferred idle admission attempts, and the 3rd succeeding.
     * Proves: `download` entered 1x, retries entered `admitVerifiedStaging` 2x, 1 total SHA-256 hash across
     * preflight + download + admission retries, 0 transport opens, `[1000, 2000]` backoff, and `READY`.
     * REVERT: route retries through `download`, drop `hasVerifiedDownload` stamp reuse, or flatten backoff.
     */
    @Test fun workerSequenceWithPreexistingCompleteStagingHashesOnceAndRetriesViaAdmitVerifiedStaging() = runBlocking {
        val payload = ByteArray(64 * 1024) { (it % 241).toByte() }
        val model = descriptor(payload, R2)
        val root = Files.createTempDirectory("f5-worker-sequence").toFile()
        try {
            // Stage a complete verified download from a prior worker run using a separate store instance.
            val prior = ModelDeliveryStore(root).download(
                model,
                ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(payload), false) },
                admission = { null },
            )
            assertEquals(DownloadState.STAGED, prior.state)

            var hashes = 0
            val workerStore = ModelDeliveryStore(root, onFileHashed = { hashes++ })
            var transportOpens = 0
            var downloadCalls = 0
            var admitStagedCalls = 0
            var admissionAttempts = 0
            var stagedNotified = 0
            var now = 0L
            val sleeps = mutableListOf<Long>()

            val outcome = runDeliveryPreflightAndTransfer(
                model = model,
                store = workerStore,
                control = object : DownloadControl {},
                remainingEngineCacheBytes = 0L,
                availableBytes = { 0L }, // Complete verified staging needs 0 extra space.
                beforeTransfer = {
                    BeforeTransfer.Proceed(ModelTransport { _, _ ->
                        transportOpens++
                        error("verified staging must never open transport")
                    })
                },
                onStaged = { stagedNotified++ },
                admission = { mutation ->
                    admissionAttempts++
                    if (admissionAttempts <= 2) null else mutation()
                },
                waitUntilIdle = { attempt ->
                    awaitIdleSwap(
                        isStopped = { false },
                        isIdle = { true },
                        nowMs = { now },
                        sleep = { ms -> sleeps += ms; now += ms },
                        timeoutMs = 60_000L,
                        waitBeforeFirstAttempt = true,
                        attempt = attempt,
                    )
                },
                download = { descriptor, transport, downloadControl, progress, source, admit ->
                    downloadCalls++
                    workerStore.download(descriptor, transport, downloadControl, onProgress = progress, onSource = source, admission = admit)
                },
                admitStaged = { descriptor, downloadControl, admit ->
                    admitStagedCalls++
                    workerStore.admitVerifiedStaging(descriptor, downloadControl, admission = admit)
                },
            )

            assertTrue("expected Finished outcome, got $outcome", outcome is DeliveryTransferOutcome.Finished)
            assertEquals(DownloadState.READY, (outcome as DeliveryTransferOutcome.Finished).status.state)
            assertEquals("store.download must be entered exactly once", 1, downloadCalls)
            assertEquals("both retry attempts must enter store.admitVerifiedStaging", 2, admitStagedCalls)
            assertEquals("preflight + download + 2 retries must hash staging exactly once", 1, hashes)
            assertEquals("zero transport opens for pre-existing verified staging", 0, transportOpens)
            assertEquals(1, stagedNotified)
            assertEquals(listOf(1_000L, 2_000L), sleeps)
            assertTrue(ModelDeliveryStore(root).isVerified(model))
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * Product Outcome (F5): tapping Pause after the worker publishes `STAGED` transitions cleanly to `PAUSED`
     * before admission and leaves the model unadmitted.
     * REVERT: skip the Pause check in `admitVerifiedStaging`.
     */
    @Test fun pauseDuringStagedWaitReachesPausedBeforeAdmission() = runBlocking {
        val payload = "staged pause payload".toByteArray()
        val model = descriptor(payload, R2)
        val root = Files.createTempDirectory("f5-staged-pause").toFile()
        try {
            val workerStore = ModelDeliveryStore(root)
            val controls = ModelDeliveryControlStore(root)
            var now = 0L
            var swapCalls = 0
            val outcome = runDeliveryPreflightAndTransfer(
                model = model,
                store = workerStore,
                control = object : DownloadControl {
                    override fun isPaused() = controls.read(model) == ModelDeliveryControlState.PAUSED
                },
                remainingEngineCacheBytes = 0L,
                availableBytes = { 256L * 1024L * 1024L },
                beforeTransfer = { BeforeTransfer.Proceed(ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(payload), false) }) },
                onStaged = {
                    // User taps Pause on the STAGED notification while admission is held.
                    controls.write(model, ModelDeliveryControlState.PAUSED)
                },
                admission = {
                    swapCalls++
                    null
                },
                waitUntilIdle = { attempt ->
                    awaitIdleSwap(
                        isStopped = { false },
                        isIdle = { true },
                        nowMs = { now },
                        sleep = { ms -> now += ms },
                        timeoutMs = 60_000L,
                        waitBeforeFirstAttempt = true,
                        attempt = attempt,
                    )
                },
            )
            assertTrue(outcome is DeliveryTransferOutcome.Finished)
            assertEquals(DownloadState.PAUSED, (outcome as DeliveryTransferOutcome.Finished).status.state)
            assertEquals("admission must not run again after Pause", 1, swapCalls)
            assertFalse(workerStore.finalDirectory(model).exists())
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * Product Outcome (F6): a tight-storage phone whose available space is BELOW the preflight threshold
     * before reclaiming a failed update's quarantine — and ABOVE the threshold once reclaimed — succeeds
     * on the Update retry without losing the installed previous revision or resumable staging.
     * REVERT: move `reclaimQuarantines` after the `availableBytes() < required` check.
     */
    @Test fun tightStorageUpdateReclaimsQuarantineBeforePreflightSpaceCheckAndReachesReady() = runBlocking {
        val v1Bytes = ByteArray(1024) { 1 }
        val v2Bytes = ByteArray(2048) { 2 }
        val v1 = descriptor(v1Bytes, R1)
        val v2 = descriptor(v2Bytes, R2).copy(previous = listOf(v1))
        val root = Files.createTempDirectory("f6-tight-retry").toFile()
        try {
            val store = ModelDeliveryStore(root)
            assertEquals(
                DownloadState.READY,
                store.download(v1, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(v1Bytes), false) }).state,
            )
            // Failed update leaves a large 4 MiB quarantine on disk.
            val quarantine = File(root, ".demo.download.quarantine-999").apply {
                mkdirs()
                File(this, "corrupt.bin").writeBytes(ByteArray(4 * 1024 * 1024))
            }
            // Leave a small resumable v2 partial (512 bytes) to verify reclaim preserves staging.
            File(root, ".demo.download").mkdirs()
            File(root, ".demo.download/.staging-revision").writeText(R2)
            File(root, ".demo.download/model.bin.part").writeBytes(v2Bytes.copyOf(512))

            // Simulated disk capacity: 130 MiB total -> with 4 MiB quarantine present, only ~126 MiB free (< 128 MiB headroom).
            // Once quarantine is reclaimed before preflight, ~130 MiB is free (> 128 MiB + remaining bytes).
            val capacityBytes = 130L * 1024L * 1024L
            fun simulatedAvailableBytes(): Long = capacityBytes - ModelFootprint.bytesUnder(root)
            assertTrue(
                "precondition: before reclaim, free space must be below the 128 MiB headroom",
                simulatedAvailableBytes() < 128L * 1024L * 1024L,
            )

            val offsets = mutableListOf<Long>()
            val outcome = runDeliveryPreflightAndTransfer(
                model = v2,
                store = store,
                control = object : DownloadControl {},
                remainingEngineCacheBytes = 0L,
                availableBytes = ::simulatedAvailableBytes,
                beforeTransfer = {
                    BeforeTransfer.Proceed(ModelTransport { _, offset ->
                        offsets += offset
                        TransportResponse(ByteArrayInputStream(v2Bytes.copyOfRange(offset.toInt(), v2Bytes.size)), offset > 0L)
                    })
                },
                admission = { it() },
                waitUntilIdle = { it() },
            )
            assertTrue("expected Finished outcome after reclaim, got $outcome", outcome is DeliveryTransferOutcome.Finished)
            assertEquals(DownloadState.READY, (outcome as DeliveryTransferOutcome.Finished).status.state)
            assertFalse("quarantine must be removed before preflight", quarantine.exists())
            assertEquals("resumable partial must be preserved across reclaim", listOf(512L), offsets)
            assertTrue(store.isVerified(v2))
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * Product Outcome (F5): `awaitIdleSwap` backs off exponentially (`1s -> 2s -> 4s -> 8s -> 10s -> 10s`)
     * when `isIdle()` is true and `attempt()` returns `null`, resets backoff after a busy->idle transition,
     * clamps the final sleep to remaining timeout, and stops immediately when `isStopped()` fires.
     * REVERT: restore flat `1_000L` delay in `awaitIdleSwap`.
     */
    @Test fun awaitIdleSwapBacksOffExponentiallyWhileIdleAndResetsAfterBusyTake() = runBlocking {
        var now = 0L
        val sleeps = mutableListOf<Long>()
        var attempts = 0
        val idleResult = awaitIdleSwap(
            isStopped = { false },
            isIdle = { true },
            nowMs = { now },
            sleep = { ms -> sleeps += ms; now += ms },
            timeoutMs = 30_000L,
            attempt = {
                attempts++
                if (attempts == 7) "ok" else null
            },
        )
        assertEquals("ok", idleResult)
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 10_000L, 5_000L), sleeps)

        // Busy -> idle transition polls every 1s and resets idle backoff back to 1s.
        var busyNow = 0L
        val busySleeps = mutableListOf<Long>()
        var idle = true
        var busyAttempts = 0
        val resetResult = awaitIdleSwap(
            isStopped = { false },
            isIdle = { idle },
            nowMs = { busyNow },
            sleep = { ms ->
                busySleeps += ms
                busyNow += ms
                if (busySleeps.size == 2) idle = false // take starts after 1s + 2s idle waits
                if (busySleeps.size == 4) idle = true // take finishes after two 1s busy ticks
            },
            timeoutMs = 60_000L,
            attempt = {
                busyAttempts++
                if (busyAttempts == 4) "done" else null
            },
        )
        assertEquals("done", resetResult)
        // Attempt 1 (idle) -> 1s; Attempt 2 (idle) -> 2s, then busy -> 1s, 1s until idle; Attempt 3 (idle, reset!) -> 1s; Attempt 4 -> done.
        assertEquals(listOf(1_000L, 2_000L, 1_000L, 1_000L, 1_000L), busySleeps)

        // `isStopped` terminates immediately with null.
        var stopped = false
        val stoppedSleeps = mutableListOf<Long>()
        var stoppedNow = 0L
        val stoppedResult = awaitIdleSwap(
            isStopped = { stopped },
            isIdle = { true },
            nowMs = { stoppedNow },
            sleep = { ms -> stoppedSleeps += ms; stoppedNow += ms; stopped = true },
            timeoutMs = 60_000L,
            attempt = { null },
        )
        assertNull(stoppedResult)
        assertEquals(listOf(1_000L), stoppedSleeps)
    }

    /**
     * Drift Guard (F8): `ModelDeliveryWorker.pause`, `cancel`, `enqueueRemove`, and `cancelCaptured` must stay
     * `suspend` functions explicitly dispatching onto `Dispatchers.IO`, and `TranscriptionScreen.kt` must invoke
     * `ModelDeliveryWorker.pause` inside `ModelDeliveryWorker.launch`.
     * REVERT: drop `suspend` / `Dispatchers.IO` or call `ModelDeliveryWorker.pause` synchronously on main.
     */
    @Test fun workerControlMethodsAreSuspendOffMainAndTranscriptionScreenLaunchesPause() {
        val companionFunctions = ModelDeliveryWorker.Companion::class.declaredMemberFunctions.associateBy { it.name }
        for (name in listOf("pause", "cancel", "enqueueRemove", "cancelCaptured")) {
            val fn = requireNotNull(companionFunctions[name]) { "missing ModelDeliveryWorker.$name" }
            assertTrue("ModelDeliveryWorker.$name must be suspend so UI handlers cannot call it synchronously", fn.isSuspend)
        }
        val worker = File("src/main/java/com/envi/wispr/models/ModelDeliveryWorker.kt").readText()
        for (sig in listOf(
            "internal suspend fun pause(",
            "internal suspend fun cancel(",
            "internal suspend fun enqueueRemove(",
            "internal suspend fun cancelCaptured(",
        )) {
            assertTrue("expected `$sig` with withContext(Dispatchers.IO)", worker.substringAfter(sig).substringBefore("\n        internal ").contains("withContext(Dispatchers.IO)"))
        }
        val screen = File("src/main/java/com/envi/wispr/ui/TranscriptionScreen.kt").readText()
        assertTrue(
            "TranscriptionScreen Pause must dispatch through ModelDeliveryWorker.launch",
            screen.contains("ModelUiAction.PAUSE, ModelUiAction.CANCEL -> ModelDeliveryWorker.launch { ModelDeliveryWorker.pause(context, model) }"),
        )
    }

    // ---- F-06 & F-09: terminal notification matrix, explicit cancel, mutex serialization, adoption scratch reclaim

    /**
     * Product Outcome (F-06): exhaustive `(DownloadState x ModelDeliveryControlState)` worker-exit notification
     * plan covers `READY`, `PAUSED`, `FAILED`, `DISK_FULL` (`"Not enough storage for ..."`), and `REPAIR_NEEDED`,
     * never posts `CANCELLED` from worker exit (explicit Cancel is owned by `ModelDeliveryWorker.cancel`, while
     * WorkManager stops and Remove leave no Cancelled card), and suppresses stale `PAUSED` after Resume.
     * REVERT: post `CANCELLED` on worker exit or drop `DISK_FULL` notification copy.
     */
    @Test fun terminalNotificationPlanCoversAllOutcomesDiskFullAndDeletesWorkerExitCancel() {
        val model = ModelManifest.parakeet
        val total = 667_834_754L
        val partial = 120_000_000L

        // READY always posts READY at totalBytes.
        assertEquals(
            TerminalNotification(DownloadState.READY, total, total),
            terminalNotificationFor(model, DownloadStatus(DownloadState.READY, total, total), total, total, ModelDeliveryControlState.ACTIVE),
        )

        // PAUSED posts only while control is still PAUSED (never after user resumed or cancelled).
        assertEquals(
            TerminalNotification(DownloadState.PAUSED, partial, total),
            terminalNotificationFor(model, DownloadStatus(DownloadState.PAUSED, partial, total), partial, total, ModelDeliveryControlState.PAUSED),
        )
        assertNull(terminalNotificationFor(model, DownloadStatus(DownloadState.PAUSED, partial, total), partial, total, ModelDeliveryControlState.ACTIVE))
        assertNull(terminalNotificationFor(model, DownloadStatus(DownloadState.PAUSED, partial, total), partial, total, ModelDeliveryControlState.CANCELLED))

        // Worker-exit CANCELLED posts PAUSED when Pause landed as cancellation (review r6 #5), and NEVER posts CANCELLED.
        assertEquals(
            TerminalNotification(DownloadState.PAUSED, partial, total),
            terminalNotificationFor(model, DownloadStatus(DownloadState.CANCELLED, partial, total, reason = DeliveryFailureReason.CANCELLED), partial, total, ModelDeliveryControlState.PAUSED),
        )
        assertNull(
            "WorkManager constraint/Doze stop while ACTIVE must never post a false Cancelled card",
            terminalNotificationFor(model, DownloadStatus(DownloadState.CANCELLED, partial, total, reason = DeliveryFailureReason.CANCELLED), partial, total, ModelDeliveryControlState.ACTIVE),
        )
        assertNull(
            "explicit Cancelled cards are owned by cancel(), never worker exit",
            terminalNotificationFor(model, DownloadStatus(DownloadState.CANCELLED, partial, total, reason = DeliveryFailureReason.CANCELLED), partial, total, ModelDeliveryControlState.CANCELLED),
        )

        // REPAIR_NEEDED and FAILED (including DISK_FULL).
        assertEquals(
            TerminalNotification(DownloadState.REPAIR_NEEDED, partial, total, "model integrity check failed"),
            terminalNotificationFor(model, DownloadStatus(DownloadState.REPAIR_NEEDED, partial, total, "model integrity check failed", DeliveryFailureReason.INTEGRITY_MISMATCH), partial, total, ModelDeliveryControlState.ACTIVE),
        )
        assertEquals(
            TerminalNotification(DownloadState.FAILED, partial, total, "Not enough storage for Parakeet Ultra"),
            terminalNotificationFor(model, DownloadStatus(DownloadState.FAILED, partial, total, "not enough storage", DeliveryFailureReason.DISK_FULL), partial, total, ModelDeliveryControlState.ACTIVE),
        )
        assertEquals(
            TerminalNotification(DownloadState.FAILED, partial, total, "model download interrupted"),
            terminalNotificationFor(model, DownloadStatus(DownloadState.FAILED, partial, total, "model download interrupted", DeliveryFailureReason.TRANSPORT), partial, total, ModelDeliveryControlState.ACTIVE),
        )
        assertEquals(
            TerminalNotification(DownloadState.PAUSED, partial, total),
            terminalNotificationFor(model, DownloadStatus(DownloadState.FAILED, partial, total, "model download interrupted", DeliveryFailureReason.TRANSPORT), partial, total, ModelDeliveryControlState.PAUSED),
        )
        assertNull(terminalNotificationFor(model, DownloadStatus(DownloadState.FAILED, partial, total, "model download interrupted", DeliveryFailureReason.TRANSPORT), partial, total, ModelDeliveryControlState.CANCELLED))
        assertNull(terminalNotificationFor(model, DownloadStatus(DownloadState.STAGED, total, total), total, total, ModelDeliveryControlState.ACTIVE))
    }

    /**
     * Product Outcome (F-06): `applyExplicitCancelNotification` posts `CANCELLED` when cancelling an active
     * transfer (`activeWorkId != null`) and clears `statusId` when cancelling a paused card (`activeWorkId == null`).
     * REVERT: route active cancel to `clearStatus` or post `CANCELLED` when cancelling a paused card.
     */
    @Test fun explicitCancelNotificationHelperBranchesOnActiveVsPausedTransfer() {
        val workId = UUID.randomUUID()
        val posted = mutableListOf<UUID>()
        var cleared = 0

        applyExplicitCancelNotification(
            activeWorkId = workId,
            postCancelled = { posted += it },
            clearStatus = { cleared++ },
        )
        assertEquals(listOf(workId), posted)
        assertEquals(0, cleared)

        applyExplicitCancelNotification(
            activeWorkId = null,
            postCancelled = { posted += it },
            clearStatus = { cleared++ },
        )
        assertEquals(listOf(workId), posted)
        assertEquals(1, cleared)
    }

    /**
     * Product Outcome (F-09): two concurrent `runDeliveryPreflightAndTransfer` runs sharing a coroutine `Mutex`
     * on tight storage (~950 MiB free with ~668 MiB + ~484 MiB scaled to MiB-equivalent headroom) let Model 1
     * finish cleanly to `READY` while Model 2 fails `InsufficientStorage` with 0 transport opens and 0 bytes
     * written; when Model 1 finishes into `STAGED` (waiting on idle admission), the `Mutex` is released BEFORE
     * `waitUntilIdle` so Model 2 proceeds immediately; a paused waiter exits without opening transport.
     * REVERT: drop `transferMutex.withLock` or hold `transferMutex` across `waitUntilIdle`.
     */
    @Test fun serializedTransferMutexPreventsTightDiskOvercommitAndReleasesBeforeStagedIdleWait() = runBlocking {
        val payloadA = ByteArray(2 * 1024 * 1024) { 0x11 }
        val payloadB = ByteArray(2 * 1024 * 1024) { 0x22 }
        val modelA = descriptor(payloadA, R1).copy(id = "model-a", displayName = "Model A")
        val modelB = descriptor(payloadB, R2).copy(id = "model-b", displayName = "Model B")
        val root = Files.createTempDirectory("f9-mutex-tight").toFile()
        try {
            val store = ModelDeliveryStore(root)
            val sharedMutex = Mutex()
            // Total free capacity = 128 MiB headroom + 3 MiB: fits ONE 2 MiB model (leaving ~129 MiB free -> 1 MiB > headroom),
            // NOT both (2 + 2 + 128 = 132 MiB > 131 MiB).
            val capacityBytes = ModelDeliveryWorker.STORAGE_HEADROOM_BYTES + 3L * 1024L * 1024L
            fun simulatedAvailableBytes(): Long = capacityBytes - ModelFootprint.bytesUnder(root)

            val firstEnteredDownload = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            var transportOpensA = 0
            var transportOpensB = 0

            val jobA = async(Dispatchers.IO) {
                runDeliveryPreflightAndTransfer(
                    model = modelA,
                    store = store,
                    control = object : DownloadControl {},
                    remainingEngineCacheBytes = 0L,
                    availableBytes = ::simulatedAvailableBytes,
                    beforeTransfer = {
                        BeforeTransfer.Proceed(ModelTransport { _, _ ->
                            transportOpensA++
                            firstEnteredDownload.complete(Unit)
                            runBlocking { releaseFirst.await() }
                            TransportResponse(ByteArrayInputStream(payloadA), false)
                        })
                    },
                    admission = { it() },
                    waitUntilIdle = { it() },
                    transferMutex = sharedMutex,
                )
            }
            firstEnteredDownload.await()

            // Launch B while A holds the transfer mutex: B must wait until A finishes and then see reduced live free space.
            val jobB = async(Dispatchers.IO) {
                runDeliveryPreflightAndTransfer(
                    model = modelB,
                    store = store,
                    control = object : DownloadControl {},
                    remainingEngineCacheBytes = 0L,
                    availableBytes = ::simulatedAvailableBytes,
                    beforeTransfer = {
                        BeforeTransfer.Proceed(ModelTransport { _, _ ->
                            transportOpensB++
                            TransportResponse(ByteArrayInputStream(payloadB), false)
                        })
                    },
                    admission = { it() },
                    waitUntilIdle = { it() },
                    transferMutex = sharedMutex,
                )
            }
            releaseFirst.complete(Unit)

            val outcomeA = jobA.await()
            val outcomeB = jobB.await()
            assertTrue("model A must succeed, got $outcomeA", outcomeA is DeliveryTransferOutcome.Finished && outcomeA.status.state == DownloadState.READY)
            assertTrue("model B must fail preflight InsufficientStorage after A writes, got $outcomeB", outcomeB is DeliveryTransferOutcome.InsufficientStorage)
            assertEquals(1, transportOpensA)
            assertEquals("refused model B must never open transport", 0, transportOpensB)
            assertFalse("refused model B must leave no staging directory", File(root, ".model-b.download").exists())
            assertFalse("refused model B must leave no final directory", File(root, "model-b").exists())
            assertTrue("free space remains strictly above 128 MiB headroom", simulatedAvailableBytes() >= ModelDeliveryWorker.STORAGE_HEADROOM_BYTES)

            // Part 2: When Model C enters STAGED idle wait, transferMutex MUST be released before waitUntilIdle so Model D proceeds.
            val modelC = descriptor(payloadA, R1).copy(id = "model-c", displayName = "Model C")
            val modelD = descriptor(payloadB, R2).copy(id = "model-d", displayName = "Model D")
            val stagedRoot = Files.createTempDirectory("f9-mutex-staged").toFile()
            try {
                val stagedStore = ModelDeliveryStore(stagedRoot)
                val stagedMutex = Mutex()
                val cInIdleWait = CompletableDeferred<Unit>()
                val releaseCIdle = CompletableDeferred<Unit>()
                var admitC = false

                val jobC = async(Dispatchers.IO) {
                    runDeliveryPreflightAndTransfer(
                        model = modelC,
                        store = stagedStore,
                        control = object : DownloadControl {},
                        remainingEngineCacheBytes = 0L,
                        availableBytes = { 512L * 1024L * 1024L },
                        beforeTransfer = {
                            BeforeTransfer.Proceed(ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(payloadA), false) })
                        },
                        admission = { mutation -> if (admitC) mutation() else null },
                        waitUntilIdle = { attempt ->
                            cInIdleWait.complete(Unit)
                            releaseCIdle.await()
                            admitC = true
                            attempt()
                        },
                        transferMutex = stagedMutex,
                    )
                }
                cInIdleWait.await()

                // While C is blocked in waitUntilIdle, D must acquire stagedMutex and finish READY immediately.
                val outcomeD = runDeliveryPreflightAndTransfer(
                    model = modelD,
                    store = stagedStore,
                    control = object : DownloadControl {},
                    remainingEngineCacheBytes = 0L,
                    availableBytes = { 512L * 1024L * 1024L },
                    beforeTransfer = {
                        BeforeTransfer.Proceed(ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(payloadB), false) })
                    },
                    admission = { it() },
                    waitUntilIdle = { it() },
                    transferMutex = stagedMutex,
                )
                assertTrue("D must complete while C is waiting in idle admission", outcomeD is DeliveryTransferOutcome.Finished && outcomeD.status.state == DownloadState.READY)

                releaseCIdle.complete(Unit)
                val outcomeC = jobC.await()
                assertTrue("C must complete once idle admission opens", outcomeC is DeliveryTransferOutcome.Finished && outcomeC.status.state == DownloadState.READY)
            } finally {
                stagedRoot.deleteRecursively()
            }

            // Part 3: A paused waiter acquiring transferMutex exits PAUSED without opening transport.
            val pausedWaiterMutex = Mutex()
            var pausedOpens = 0
            val pausedOutcome = runDeliveryPreflightAndTransfer(
                model = modelB,
                store = store,
                control = object : DownloadControl { override fun isPaused() = true },
                remainingEngineCacheBytes = 0L,
                availableBytes = { 512L * 1024L * 1024L },
                beforeTransfer = {
                    BeforeTransfer.Proceed(ModelTransport { _, _ ->
                        pausedOpens++
                        error("paused waiter must not open transport")
                    })
                },
                admission = { it() },
                waitUntilIdle = { it() },
                transferMutex = pausedWaiterMutex,
            )
            assertTrue(pausedOutcome is DeliveryTransferOutcome.Finished && pausedOutcome.status.state == DownloadState.PAUSED)
            assertEquals(0, pausedOpens)
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * Product Outcome (F-09 / Plan R2-1): on tight storage with room for ONE legacy adoption copy plus headroom,
     * deferring the first admission leaves `.adopt` on disk; the retry reclaims `.adopt` under the model lock
     * before measuring free space, releases the mutex before idle wait, and reaches `READY`.
     * REVERT: skip `reclaimAdoptionStaging` before measuring free space in `runAdoptionWithStorageMutex`.
     */
    @Test fun tightStorageAdoptionReclaimsPriorAdoptScratchBeforeRetryAndReachesReady() = runBlocking {
        val payload = ByteArray(2 * 1024 * 1024) { 0x33 }
        val model = descriptor(payload, R1)
        val root = Files.createTempDirectory("f9-adopt-root").toFile()
        val legacy = Files.createTempDirectory("f9-adopt-legacy").toFile()
        try {
            File(legacy, "model.bin").writeBytes(payload)
            val store = ModelDeliveryStore(root)
            val adoptMutex = Mutex()
            // Capacity fits ONE 2 MiB adoption copy + 128 MiB headroom + 512 KiB slack (NOT two copies!).
            val capacityBytes = ModelDeliveryWorker.STORAGE_HEADROOM_BYTES + payload.size.toLong() + 512L * 1024L
            fun simulatedAvailableBytes(): Long = capacityBytes - ModelFootprint.bytesUnder(root)

            var attempts = 0
            var mutexUnlockedBetweenAttempts = false
            val result = runAdoptionWithStorageMutex(
                model = model,
                store = store,
                legacy = legacy,
                remainingEngineCacheBytes = 0L,
                availableBytes = ::simulatedAvailableBytes,
                admission = { mutation ->
                    attempts++
                    if (attempts == 1) null else mutation()
                },
                waitUntilIdle = { attempt ->
                    var done: DownloadStatus? = null
                    while (done == null) {
                        done = attempt()
                        if (done == null) {
                            mutexUnlockedBetweenAttempts = !adoptMutex.isLocked
                            assertTrue("prior .adopt scratch must exist after deferred first attempt", File(root, ".demo.adopt").isDirectory)
                        }
                    }
                    done
                },
                transferMutex = adoptMutex,
            )
            assertTrue("mutex must be released before waiting for idle admission", mutexUnlockedBetweenAttempts)
            assertEquals(DownloadState.READY, result?.state)
            assertEquals(2, attempts)
            assertTrue(store.isVerified(model))
        } finally {
            root.deleteRecursively()
            legacy.deleteRecursively()
        }
    }

    /**
     * Drift Guard (F-06, F-09): verifies `ModelDeliveryWorker.kt` wires `InsufficientStorage` through
     * `postTerminalNotification`, gates `onProgress` notifications on `isOngoing`, uses `clearForeground` on
     * `RetryLater`, routes `KEY_ADOPT_ONLY` through `runAdoptionWithStorageMutex`, posts `CANCELLED` from `cancel()`
     * (not worker exit), and clears `statusId` on `enterForeground`/`submit`/`enqueueRemove`.
     * REVERT: drop `postTerminalNotification` on `InsufficientStorage`, remove `isOngoing` guard in `onProgress`,
     * use `clear` in `RetryLater`, or bypass `runAdoptionWithStorageMutex` in `KEY_ADOPT_ONLY`.
     */
    @Test fun workerWiresInsufficientStorageNotifyOngoingProgressGateMutexAndCancelOwnership() {
        val worker = File("src/main/java/com/envi/wispr/models/ModelDeliveryWorker.kt").readText()
        assertTrue(
            "InsufficientStorage must route through postTerminalNotification",
            worker.substringAfter("is DeliveryTransferOutcome.InsufficientStorage ->")
                .substringBefore("DeliveryTransferOutcome.CompleteSilently ->")
                .contains("postTerminalNotification(model, status, transferOutcome.partialBytes, totalBytes, controls.read(model))"),
        )
        assertTrue(
            "onProgress must only post notifications for ongoing states",
            worker.contains("if (ModelDeliveryNotification.isOngoing(status.state)) {\n                            ModelDeliveryNotification.notify("),
        )
        assertTrue(
            "RetryLater must call clearForeground (unless dictionaryOffAtAdmission) so concurrent Pause/Cancel cards survive",
            worker.substringAfter("DeliveryTransferOutcome.RetryLater ->")
                .substringBefore("is DeliveryTransferOutcome.Finished ->")
                .contains("ModelDeliveryNotification.clearForeground(applicationContext, model)"),
        )
        assertTrue(
            "KEY_ADOPT_ONLY must serialize through runAdoptionWithStorageMutex",
            worker.substringAfter("if (inputData.getBoolean(KEY_ADOPT_ONLY, false))")
                .substringBefore("val totalBytes =")
                .contains("runAdoptionWithStorageMutex("),
        )
        assertTrue(
            "enterForeground must clear stale statusId before setForeground",
            worker.substringAfter("private suspend fun enterForeground(")
                .substringBefore("setForeground(")
                .contains("ModelDeliveryNotification.clearStatus(applicationContext, model)"),
        )
        assertTrue(
            "submit must clear stale statusId when starting or replacing work",
            worker.substringAfter("private suspend fun submit(")
                .substringBefore("manager.enqueueUniqueWork(")
                .contains("ModelDeliveryNotification.clearStatus(context, model)"),
        )
        assertTrue(
            "cancel() must own explicit Cancelled notification posting via applyExplicitCancelNotification",
            worker.substringAfter("internal suspend fun cancel(")
                .substringBefore("internal suspend fun pause(")
                .contains("applyExplicitCancelNotification("),
        )
        assertFalse(
            "legacy clearPaused/notifyPaused helpers must be completely retired",
            worker.contains("clearPaused(") || worker.contains("notifyPaused("),
        )
    }
}

private const val R1 = "1111111111111111111111111111111111111111"
private const val R2 = "2222222222222222222222222222222222222222"
