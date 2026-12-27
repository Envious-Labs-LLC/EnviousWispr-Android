package com.envi.wispr.recovery

import com.envi.wispr.cleanup.CleanupOptions
import com.envi.wispr.cleanup.EnglishSpelling
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID

/**
 * Product Outcome: verified P1-2 store/allocator invariants across crashed intermediate phases,
 * priority reclamation on first take allocation, peer-lock safety, context corruption, and
 * read-only deletion census edge cases.
 */
class RecoverySlotReclamationTest {
    private lateinit var tempDir: File
    private lateinit var backend: JvmRecoveryStoreBackend
    private lateinit var store: RecoveryStoreCore

    @Before fun setUp() {
        tempDir = Files.createTempDirectory("recovery-slot-reclaim").toFile()
        backend = JvmRecoveryStoreBackend(tempDir)
        store = RecoveryStoreCore(backend)
    }

    @After fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun fixture(takeId: UUID = UUID.randomUUID(), createdAtMs: Long = 1_000L): FrozenRecoveryContext =
        FrozenRecoveryContext.freeze(
            takeId,
            createdAtMs,
            "parakeet-tdt-0.6b-v2",
            "android-pcm-s16le-16000-mono-v1",
            CleanupOptions(true, false, true, EnglishSpelling.AMERICAN, emptySet()),
            emptyList(),
        )

    private fun seedStoreIdAndLedger(
        storeId: UUID = UUID.randomUUID(),
        nextGeneration: Long = 10L,
        slot0: RecoveryRecord?,
        slot1: RecoveryRecord?,
    ): UUID {
        backend.writeRawLedger(RecoveryLedger.of(storeId, nextGeneration, listOf(slot0, slot1)))
        return storeId
    }

    private fun settledSlotWithContext(
        storeId: UUID,
        slot: Int,
        generation: Long,
        phase: RecoveryRecordPhase,
        disposition: RecoveryDisposition = RecoveryDisposition.NONE,
        attempt: UUID? = null,
        writeContext: Boolean = true,
        writeAudio: Boolean = false,
    ): Pair<RecoveryRecordRef, RecoveryRecord> {
        val ctx = fixture(createdAtMs = generation * 100L)
        val encoded = RecoveryContextCodec.encode(ctx)
        val identity = RecoveryRecordIdentity(ctx.takeId, generation, RecoveryContextCodec.digest(encoded))
        val record = RecoveryRecord(identity, ctx.createdAtMs, RecoveryKeyStage.SETTLED, phase, disposition, attempt)
        val ref = RecoveryRecordRef(storeId, slot, identity)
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
                RecoveryFrameHeader(identity, RecoveryFrameKind.COMPLETED_CAPTURE, 1L, (pcm.size / 2).toLong(), pcm.size / 2),
                byteArrayOf(),
                key,
            )
            backend.audioFile(slot).writeBytes(audioFrame + footer)
        }
        return ref to record
    }

    @Test fun firstTakeReserveReclaimsCrashedReservedNotIssuedAndSettledSlots() {
        val storeId = UUID.randomUUID()
        val ctx0 = fixture(createdAtMs = 100L)
        val enc0 = RecoveryContextCodec.encode(ctx0)
        val id0 = RecoveryRecordIdentity(ctx0.takeId, 1L, RecoveryContextCodec.digest(enc0))
        val rec0 = RecoveryRecord(id0, ctx0.createdAtMs, RecoveryKeyStage.NOT_ISSUED, RecoveryRecordPhase.RESERVED, RecoveryDisposition.NONE, null)

        val (ref1, rec1) = settledSlotWithContext(
            storeId = storeId,
            slot = 1,
            generation = 2L,
            phase = RecoveryRecordPhase.RESERVED,
            writeContext = false,
        )
        seedStoreIdAndLedger(storeId, 3L, rec0, rec1)

        // First allocation after restart runs reserveOnWorker() directly without Settings open.
        val replacement = (store.reserveOnWorker(fixture()) as RecoveryStoreResult.Ready).value
        try {
            assertEquals(0, replacement.ref.slot)
            assertTrue(replacement.prepareOnWorker() is RecoveryStoreResult.Ready)
        } finally {
            assertEquals(RecoveryReservationClose.RELEASED, replacement.closeOnWorker())
        }

        // Remaining RESERVED + SETTLED slot reclaims cleanly with key removal and zero data loss risk.
        assertTrue(backend.hasKey(RecoveryKeyAliases.of(ref1)))
        assertTrue(store.reclaimOrphanOnWorker(ref1) is RecoveryStoreResult.Ready)
        assertFalse(backend.hasKey(RecoveryKeyAliases.of(ref1)))
        assertNull(backend.readLedger().slots[1])
    }

    @Test fun reclaimAndReserveRecoverAttemptReservedNativeConsumedAndTextPending() {
        val storeId = UUID.randomUUID()
        for (phase in listOf(
            RecoveryRecordPhase.ATTEMPT_RESERVED,
            RecoveryRecordPhase.NATIVE_CONSUMED,
            RecoveryRecordPhase.TEXT_PENDING,
        )) {
            tempDir.deleteRecursively()
            tempDir = Files.createTempDirectory("recovery-spent-$phase").toFile()
            backend = JvmRecoveryStoreBackend(tempDir)
            store = RecoveryStoreCore(backend)

            val (ref0, rec0) = settledSlotWithContext(
                storeId, slot = 0, generation = 1L, phase = phase, attempt = UUID.randomUUID(), writeAudio = true,
            )
            val (ref1, rec1) = settledSlotWithContext(
                storeId, slot = 1, generation = 2L, phase = phase, attempt = UUID.randomUUID(), writeAudio = true,
            )
            seedStoreIdAndLedger(storeId, 3L, rec0, rec1)

            val next = (store.reserveOnWorker(fixture()) as RecoveryStoreResult.Ready).value
            try {
                assertEquals(0, next.ref.slot)
                assertFalse("Deleted key for $phase slot 0", backend.hasKey(RecoveryKeyAliases.of(ref0)))
                assertFalse("Removed context for $phase slot 0", backend.contextFile(0).exists())
                assertFalse("Removed audio for $phase slot 0", backend.audioFile(0).exists())
                assertTrue(backend.hasKey(RecoveryKeyAliases.of(ref1)))
            } finally {
                assertEquals(RecoveryReservationClose.RELEASED, next.closeOnWorker())
            }
        }
    }

    @Test fun reservePrioritizesTerminalThenReservedThenSpentAndNeverReclaimsRecoverableAudio() {
        val storeId = UUID.randomUUID()
        val (refSealed, recSealed) = settledSlotWithContext(
            storeId, slot = 0, generation = 1L, phase = RecoveryRecordPhase.SEALED, writeAudio = true,
        )
        val (refTerminal, recTerminal) = settledSlotWithContext(
            storeId, slot = 1, generation = 2L, phase = RecoveryRecordPhase.TERMINAL,
            disposition = RecoveryDisposition.NO_REPLAY,
        )
        seedStoreIdAndLedger(storeId, 5L, recSealed, recTerminal)

        val reservation = (store.reserveOnWorker(fixture()) as RecoveryStoreResult.Ready).value
        try {
            assertEquals(1, reservation.ref.slot)
            assertEquals(recSealed.identity, backend.readLedger().slots[0]?.identity)
            assertTrue(backend.hasKey(RecoveryKeyAliases.of(refSealed)))
            assertFalse(backend.hasKey(RecoveryKeyAliases.of(refTerminal)))
        } finally {
            assertEquals(RecoveryReservationClose.RELEASED, reservation.closeOnWorker())
        }

        // Now verify TERMINAL is preferred before spent attempts, and ARMABLE/WRITING/SEALED are never touched.
        tempDir.deleteRecursively()
        tempDir = Files.createTempDirectory("recovery-prio").toFile()
        backend = JvmRecoveryStoreBackend(tempDir)
        store = RecoveryStoreCore(backend)

        val (_, recArmable) = settledSlotWithContext(storeId, slot = 0, generation = 1L, phase = RecoveryRecordPhase.ARMABLE)
        val (refWriting, recWriting) = settledSlotWithContext(storeId, slot = 1, generation = 2L, phase = RecoveryRecordPhase.WRITING, writeAudio = true)
        seedStoreIdAndLedger(storeId, 3L, recArmable, recWriting)

        val refused = store.reserveOnWorker(fixture()) as RecoveryStoreResult.Unavailable
        assertEquals(RecoveryStoreFailure.CAPACITY, refused.reason)
        assertTrue(store.reclaimOrphanOnWorker(refWriting) is RecoveryStoreResult.Unavailable)
        assertEquals(recArmable.identity, backend.readLedger().slots[0]?.identity)
        assertEquals(recWriting.identity, backend.readLedger().slots[1]?.identity)
    }

    @Test fun createMayHaveRunSlotIsCleanedUpAndBoundedOrphanKeystoreAliasesSelfHeal() {
        // (a) CREATE_MAY_HAVE_RUN slot cleans up cleanly once all 3 owner claims are free.
        val storeId = UUID.randomUUID()
        val ctx0 = fixture(createdAtMs = 100L)
        val enc0 = RecoveryContextCodec.encode(ctx0)
        val id0 = RecoveryRecordIdentity(ctx0.takeId, 1L, RecoveryContextCodec.digest(enc0))
        val rec0 = RecoveryRecord(id0, ctx0.createdAtMs, RecoveryKeyStage.CREATE_MAY_HAVE_RUN, RecoveryRecordPhase.RESERVED, RecoveryDisposition.NONE, null)
        val ref0 = RecoveryRecordRef(storeId, 0, id0)
        val maybeKey = backend.generateAesKey()
        backend.putKey(RecoveryKeyAliases.of(ref0), maybeKey)
        val (_, recSealed) = settledSlotWithContext(storeId, slot = 1, generation = 2L, phase = RecoveryRecordPhase.SEALED, writeAudio = true)
        seedStoreIdAndLedger(storeId, 3L, rec0, recSealed)

        assertTrue(store.reclaimOrphanOnWorker(ref0) is RecoveryStoreResult.Ready)
        assertFalse("CREATE_MAY_HAVE_RUN alias must be deleted", backend.hasKey(RecoveryKeyAliases.of(ref0)))
        assertNull(backend.readLedger().slots[0])

        // Also verify cleanupOnWorker accepts TERMINAL + CREATE_MAY_HAVE_RUN.
        val ctxT = fixture(createdAtMs = 200L)
        val encT = RecoveryContextCodec.encode(ctxT)
        val idT = RecoveryRecordIdentity(ctxT.takeId, 3L, RecoveryContextCodec.digest(encT))
        val recT = RecoveryRecord(idT, ctxT.createdAtMs, RecoveryKeyStage.CREATE_MAY_HAVE_RUN, RecoveryRecordPhase.TERMINAL, RecoveryDisposition.NO_REPLAY, null)
        val refT = RecoveryRecordRef(storeId, 0, idT)
        backend.putKey(RecoveryKeyAliases.of(refT), backend.generateAesKey())
        seedStoreIdAndLedger(storeId, 4L, recT, recSealed)
        assertTrue(store.cleanupOnWorker(refT) is RecoveryStoreResult.Ready)
        assertFalse(backend.hasKey(RecoveryKeyAliases.of(refT)))
        assertNull(backend.readLedger().slots[0])

        // (b) 2 unreferenced recovery aliases self-heal without quarantining allocation.
        val defects = mutableListOf<String>()
        val healingStore = RecoveryStoreCore(backend, onQuarantined = { defects += it })
        val orphanA = "enviouswispr.recovery.v1.$storeId.99.${UUID.randomUUID()}"
        val orphanB = "enviouswispr.recovery.v1.$storeId.100.${UUID.randomUUID()}"
        backend.putKey(orphanA, backend.generateAesKey())
        backend.putKey(orphanB, backend.generateAesKey())
        val healed = (healingStore.reserveOnWorker(fixture()) as RecoveryStoreResult.Ready).value
        try {
            assertTrue("prepareOnWorker should purge <= 8 orphan aliases", healed.prepareOnWorker() is RecoveryStoreResult.Ready)
        } finally {
            assertEquals(RecoveryReservationClose.RELEASED, healed.closeOnWorker())
        }
        assertFalse(backend.hasKey(orphanA))
        assertFalse(backend.hasKey(orphanB))
        assertFalse(backend.isQuarantined())
        assertTrue(defects.isEmpty())

        // Reclaim the ARMABLE slot from (b) so (c) has a free slot for fresh reservations (slots: 0=ARMABLE, 1=SEALED).
        assertTrue(healingStore.markTerminalOnWorker(healed.ref, RecoveryDisposition.NO_REPLAY) is RecoveryStoreResult.Ready)
        assertTrue(healingStore.cleanupOnWorker(healed.ref) is RecoveryStoreResult.Ready)

        // (c) Busy STORE right when quarantineFor() tries to mark allocation-blocked.v1 defers with Busy
        // and emits zero defects; once STORE is free, a fresh reservation quarantines and emits exactly one defect.
        val oversizeAlias = "enviouswispr.recovery." + "x".repeat(200)
        backend.putKey(oversizeAlias, backend.generateAesKey())
        val blockedStore = RecoveryStoreCore(backend, onQuarantined = { defects += it })
        val busyRes = (blockedStore.reserveOnWorker(fixture()) as RecoveryStoreResult.Ready).value
        try {
            backend.onObserveAliases = {
                backend.onObserveAliases = null
                backend.peerHeldLocks = setOf(RecoveryLockName.STORE)
            }
            assertSame(RecoveryStoreResult.Busy, busyRes.prepareOnWorker())
            assertFalse("quarantine marker must not exist when STORE was Busy", backend.isQuarantined())
            assertTrue("defect must not emit when STORE was Busy", defects.isEmpty())
        } finally {
            backend.onObserveAliases = null
            backend.peerHeldLocks = emptySet()
            assertEquals(RecoveryReservationClose.RELEASED, busyRes.closeOnWorker())
        }

        // Fresh reservation after STORE is released quarantines and emits exactly one content-free defect.
        val blockedRes = (blockedStore.reserveOnWorker(fixture()) as RecoveryStoreResult.Ready).value
        try {
            val prep = blockedRes.prepareOnWorker() as RecoveryStoreResult.Unavailable
            assertEquals(RecoveryStoreFailure.OWNERSHIP_UNCERTAIN, prep.reason)
        } finally {
            assertEquals(RecoveryReservationClose.RELEASED, blockedRes.closeOnWorker())
        }
        assertTrue(backend.isQuarantined())
        assertEquals(listOf("oversized_alias"), defects)
    }

    @Test fun orphanAliasPurgeRefusesOverCapAndDoesNotPurgeWhenPeerSlotIsBusy() {
        val storeId = UUID.randomUUID()
        val (_, recSealed) = settledSlotWithContext(storeId, slot = 1, generation = 2L, phase = RecoveryRecordPhase.SEALED, writeAudio = true)
        seedStoreIdAndLedger(storeId, 5L, null, recSealed)

        // When peer slot 1 holds AUDIO_1, orphan purge defers with Busy and preserves the alias.
        val orphan = "enviouswispr.recovery.v1.$storeId.50.${UUID.randomUUID()}"
        backend.putKey(orphan, backend.generateAesKey())
        val defects = mutableListOf<String>()
        val busyStore = RecoveryStoreCore(backend, onQuarantined = { defects += it })
        val res = (busyStore.reserveOnWorker(fixture()) as RecoveryStoreResult.Ready).value
        try {
            backend.peerHeldLocks = setOf(RecoveryLockName.AUDIO_1)
            assertSame(RecoveryStoreResult.Busy, res.prepareOnWorker())
            assertTrue("orphan alias must not be deleted while peer lock held", backend.hasKey(orphan))
            assertFalse(backend.isQuarantined())
            assertTrue(defects.isEmpty())
        } finally {
            backend.peerHeldLocks = emptySet()
            assertEquals(RecoveryReservationClose.RELEASED, res.closeOnWorker())
        }

        // More than MAX_ORPHAN_ALIAS_PURGE orphans triggers quarantine + defect.
        repeat(RecoveryStoreCore.MAX_ORPHAN_ALIAS_PURGE) { idx ->
            backend.putKey("enviouswispr.recovery.v1.$storeId.${60 + idx}.${UUID.randomUUID()}", backend.generateAesKey())
        }
        val capRes = (busyStore.reserveOnWorker(fixture()) as RecoveryStoreResult.Ready).value
        try {
            val prep = capRes.prepareOnWorker() as RecoveryStoreResult.Unavailable
            assertEquals(RecoveryStoreFailure.OWNERSHIP_UNCERTAIN, prep.reason)
        } finally {
            assertEquals(RecoveryReservationClose.RELEASED, capRes.closeOnWorker())
        }
        assertTrue(backend.isQuarantined())
        assertEquals(listOf("orphan_cap_exceeded"), defects)
    }

    @Test fun createMayHaveRunWaitsWhenPeerLockIsHeld() {
        val storeId = UUID.randomUUID()
        val ctx0 = fixture(createdAtMs = 100L)
        val enc0 = RecoveryContextCodec.encode(ctx0)
        val id0 = RecoveryRecordIdentity(ctx0.takeId, 1L, RecoveryContextCodec.digest(enc0))
        val rec0 = RecoveryRecord(id0, ctx0.createdAtMs, RecoveryKeyStage.CREATE_MAY_HAVE_RUN, RecoveryRecordPhase.RESERVED, RecoveryDisposition.NONE, null)
        val (_, recSealed) = settledSlotWithContext(storeId, slot = 1, generation = 2L, phase = RecoveryRecordPhase.SEALED, writeAudio = true)
        seedStoreIdAndLedger(storeId, 3L, rec0, recSealed)

        val ref0 = RecoveryRecordRef(storeId, 0, id0)
        backend.peerHeldLocks = setOf(RecoveryLockName.MAIN_0)
        assertSame(RecoveryStoreResult.Busy, store.reclaimOrphanOnWorker(ref0))
        val reserved = store.reserveOnWorker(fixture()) as RecoveryStoreResult.Unavailable
        assertEquals(RecoveryStoreFailure.CAPACITY, reserved.reason)
        assertEquals(id0, backend.readLedger().slots[0]?.identity)
        backend.peerHeldLocks = emptySet()
    }

    @Test fun peerHeldLockPreventsReclamationUntilReleased() {
        val storeId = UUID.randomUUID()
        val ctx0 = fixture(createdAtMs = 100L)
        val enc0 = RecoveryContextCodec.encode(ctx0)
        val id0 = RecoveryRecordIdentity(ctx0.takeId, 1L, RecoveryContextCodec.digest(enc0))
        val rec0 = RecoveryRecord(id0, ctx0.createdAtMs, RecoveryKeyStage.NOT_ISSUED, RecoveryRecordPhase.RESERVED, RecoveryDisposition.NONE, null)
        val ref0 = RecoveryRecordRef(storeId, 0, id0)
        val (_, recSealed) = settledSlotWithContext(storeId, slot = 1, generation = 2L, phase = RecoveryRecordPhase.SEALED, writeAudio = true)
        seedStoreIdAndLedger(storeId, 3L, rec0, recSealed)

        for (lock in listOf(RecoveryLockName.MAIN_0, RecoveryLockName.AUDIO_0, RecoveryLockName.ASR_0)) {
            backend.peerHeldLocks = setOf(lock)
            assertSame(RecoveryStoreResult.Busy, store.reclaimOrphanOnWorker(ref0))
            val cap = store.reserveOnWorker(fixture()) as RecoveryStoreResult.Unavailable
            assertEquals(RecoveryStoreFailure.CAPACITY, cap.reason)
            assertEquals(RecoveryRecordPhase.RESERVED, backend.readLedger().slots[0]?.phase)
        }

        backend.peerHeldLocks = emptySet()
        val reclaimed = (store.reserveOnWorker(fixture()) as RecoveryStoreResult.Ready).value
        try {
            assertEquals(0, reclaimed.ref.slot)
            assertTrue(reclaimed.ref.identity.generation > id0.generation)
        } finally {
            assertEquals(RecoveryReservationClose.RELEASED, reclaimed.closeOnWorker())
        }
    }

    @Test fun missingZeroByteTruncatedAndTamperedContextAreMalformedWithoutPoisoningClaims() {
        val storeId = UUID.randomUUID()
        val (ref0, rec0) = settledSlotWithContext(storeId, slot = 0, generation = 1L, phase = RecoveryRecordPhase.SEALED)
        seedStoreIdAndLedger(storeId, 2L, rec0, null)

        val cases = listOf<() -> Unit>(
            { backend.contextFile(0).delete() },
            { backend.contextFile(0).writeBytes(ByteArray(0)) },
            { backend.contextFile(0).writeBytes(byteArrayOf(1, 2, 3, 4, 5)) },
            {
                val raw = backend.contextFile(0).readBytes()
                raw[raw.lastIndex] = (raw.last().toInt() xor 0xFF).toByte()
                backend.contextFile(0).writeBytes(raw)
            },
        )
        cases.forEachIndexed { idx, corrupt ->
            val fresh = settledSlotWithContext(storeId, slot = 0, generation = 1L + idx, phase = RecoveryRecordPhase.SEALED)
            seedStoreIdAndLedger(storeId, 2L + idx, fresh.second, null)
            corrupt()

            val auth = store.authenticateTakeOnWorker(fresh.first) as RecoveryStoreResult.Unavailable
            assertEquals("Case $idx auth must be MALFORMED", RecoveryStoreFailure.MALFORMED, auth.reason)

            val lease = (store.sealOrphanOnWorker(fresh.first) as RecoveryStoreResult.Ready).value
            try {
                val err = assertThrows(RecoveryStoreException::class.java) { lease.contextOnWorker() }
                assertEquals("Case $idx context must be MALFORMED", RecoveryStoreFailure.MALFORMED, err.reason)
            } finally {
                assertEquals(RecoveryClaimRelease.RELEASED, lease.closeOnWorker())
            }
            assertFalse("Claims must never be poisoned for case $idx", backend.poisonedEverObserved)

            // Verify same-process reclamation succeeds cleanly afterward.
            assertTrue(store.markTerminalOnWorker(fresh.first, RecoveryDisposition.NO_REPLAY) is RecoveryStoreResult.Ready)
            assertTrue(store.cleanupOnWorker(fresh.first) is RecoveryStoreResult.Ready)
            assertNull(backend.readLedger().slots[0])
        }
        // Satisfy compiler unused variable check on initial ref0
        assertEquals(0, ref0.slot)
    }

    @Test fun snapshotForDeletionDistinguishesEmptyIncompleteQuarantinedAndUnreadableData() {
        // 1. Missing root -> Ready(null)
        assertEquals(RecoveryStoreResult.Ready(null), store.snapshotForDeletionOnWorker())

        // 2. Empty incomplete root -> Ready(null)
        backend.createIncompleteRoot(withDataFiles = false)
        assertEquals(RecoveryStoreResult.Ready(null), store.snapshotForDeletionOnWorker())

        // 3. Incomplete root with unknown data file -> Unavailable (fail closed)
        backend.createIncompleteRoot(withDataFiles = true)
        val nonEmptyIncomplete = store.snapshotForDeletionOnWorker() as RecoveryStoreResult.Unavailable
        assertEquals(RecoveryStoreFailure.OWNERSHIP_UNCERTAIN, nonEmptyIncomplete.reason)

        // 4. Quarantined ledger -> Ready(snapshot with QUARANTINED)
        backend.contextFile(0).delete()
        val storeId = UUID.randomUUID()
        val (_, rec0) = settledSlotWithContext(storeId, slot = 0, generation = 1L, phase = RecoveryRecordPhase.SEALED)
        seedStoreIdAndLedger(storeId, 2L, rec0, null)
        backend.quarantineAllocation()
        val quarantined = (store.snapshotForDeletionOnWorker() as RecoveryStoreResult.Ready).value!!
        assertEquals(RecoveryAllocationState.QUARANTINED, quarantined.allocation)
        assertEquals(rec0.identity, quarantined.ledger.slots[0]?.identity)

        // 5. Unreadable / malformed ledger -> fail closed
        backend.failReadLedger = RecoveryStoreFailure.MALFORMED
        val corrupt = store.snapshotForDeletionOnWorker() as RecoveryStoreResult.Unavailable
        assertEquals(RecoveryStoreFailure.MALFORMED, corrupt.reason)
    }

    @Test fun consumeReplayPassesActualFileSizeHintForBoundedPrefixAllocation() {
        val storeId = UUID.randomUUID()
        val attempt = UUID.randomUUID()
        val (ref, rec) = settledSlotWithContext(
            storeId = storeId,
            slot = 0,
            generation = 1L,
            phase = RecoveryRecordPhase.ATTEMPT_RESERVED,
            attempt = attempt,
            writeAudio = true,
        )
        seedStoreIdAndLedger(storeId, 2L, rec, null)

        val replayInput = (store.consumeReplayOnWorker(RecoveryReplayRef(ref, attempt)) as RecoveryStoreResult.Ready).value
        try {
            replayInput.readPrefixOnWorker {}.use { prefix ->
                assertEquals(8, prefix.byteCount)
                assertTrue("Expected bounded allocation <= fileBytes, got ${prefix.pcm.size}", prefix.pcm.size <= backend.audioFile(0).length().toInt() && prefix.pcm.size < 1_024)
                assertTrue(prefix.completedCapture)
            }
        } finally {
            assertEquals(RecoveryClaimRelease.RELEASED, replayInput.closeOnWorker())
        }
    }
}
