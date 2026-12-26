package com.envi.wispr.models

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.reflect.full.declaredMemberFunctions
import kotlinx.coroutines.runBlocking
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
}

private const val R1 = "1111111111111111111111111111111111111111"
private const val R2 = "2222222222222222222222222222222222222222"
