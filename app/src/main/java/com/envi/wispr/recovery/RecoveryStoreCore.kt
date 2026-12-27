package com.envi.wispr.recovery

import java.util.UUID
import javax.crypto.SecretKey

internal interface RecoveryReservationHandle {
    val ref: RecoveryRecordRef
    fun prepareOnWorker(): RecoveryStoreResult<Unit>
    fun closeOnWorker(): RecoveryReservationClose
}

internal interface RecoveryReplayHandle {
    val ref: RecoveryRecordRef
    fun contextOnWorker(): FrozenRecoveryContext
    fun reserveAttemptOnWorker(): RecoveryStoreResult<RecoveryReplayRef>
    fun closeOnWorker(): RecoveryClaimRelease
}

internal interface RecoveryReplayInputHandle {
    fun readPrefixOnWorker(checkpoint: () -> Unit): RecoveryPcmPrefix
    fun closeOnWorker(): RecoveryClaimRelease
}

internal interface RecoveryAudioWriterHandle {
    val firstSample: Long?
    val sampleCount: Int
    fun appendOnWorker(startSample: Long, pcm: ByteArray)
    fun completeOnWorker(endSample: Long): Boolean
    fun closeOnWorker(): RecoveryClaimRelease
}

internal interface RecoveryStore {
    fun reserveOnWorker(context: FrozenRecoveryContext): RecoveryStoreResult<RecoveryReservationHandle>
    fun snapshotOnWorker(): RecoveryStoreResult<RecoveryStoreSnapshot>
    fun snapshotIfPresentOnWorker(): RecoveryStoreResult<RecoveryStoreSnapshot?>
    fun snapshotForDeletionOnWorker(): RecoveryStoreResult<RecoveryStoreSnapshot?>
    fun authenticateTakeOnWorker(ref: RecoveryRecordRef): RecoveryStoreResult<UUID>
    fun sealOrphanOnWorker(ref: RecoveryRecordRef): RecoveryStoreResult<RecoveryReplayHandle>
    fun consumeReplayOnWorker(replay: RecoveryReplayRef): RecoveryStoreResult<RecoveryReplayInputHandle>
    fun openAudioWriterOnWorker(ref: RecoveryRecordRef): RecoveryStoreResult<RecoveryAudioWriterHandle>
    fun markTerminalOnWorker(ref: RecoveryRecordRef, disposition: RecoveryDisposition): RecoveryStoreResult<Unit>
    fun cleanupOnWorker(ref: RecoveryRecordRef): RecoveryStoreResult<Unit>
    fun reclaimOrphanOnWorker(ref: RecoveryRecordRef): RecoveryStoreResult<Unit>
}

internal sealed interface RecoveryClaimHandleResult {
    data class Acquired(val claim: RecoveryClaimHandle) : RecoveryClaimHandleResult
    data object Busy : RecoveryClaimHandleResult
    data class Unavailable(val reason: RecoveryStoreFailure) : RecoveryClaimHandleResult
}

internal interface RecoveryClaimHandle {
    fun poisonOnWorker()
    fun matches(name: RecoveryLockName): Boolean
    fun release(): RecoveryClaimRelease
}

internal interface RecoveryAudioChannel : AutoCloseable {
    fun writeFrame(frame: ByteArray)
}

internal interface RecoveryStoreBackend {
    fun createRootIfAbsent(): Boolean
    fun createInitialLockFiles()
    fun hasRoot(): Boolean
    fun hasLedger(): Boolean
    fun hasAnyDataFiles(): Boolean
    fun isQuarantined(): Boolean
    fun quarantineAllocation()
    fun readLedger(): RecoveryLedger
    fun writeLedger(value: RecoveryLedger)
    fun verifyAllocatorLayout(value: RecoveryLedger)
    fun hasRecordFiles(slot: Int): Boolean
    fun readContext(slot: Int): ByteArray
    fun writeContext(slot: Int, frame: ByteArray)
    fun createAudio(slot: Int): RecoveryAudioChannel
    fun openAudioInput(slot: Int): RecoveryAudioInput
    fun removeRecordFiles(slot: Int)
    fun tryAcquireClaim(name: RecoveryLockName): RecoveryClaimHandleResult
    fun acquireMetadataForSettlement(): RecoveryClaimHandleResult
    fun getKey(alias: String): SecretKey?
    fun prepareKeyGeneration(alias: String): () -> SecretKey
    fun deleteKey(alias: String)
    fun observeRecoveryAliases(): RecoveryKeyAliases.Observation
    fun tryLockInitialization(): Boolean
    fun unlockInitialization()
}

/**
 * Pure protocol/state machine for the two-slot recovery ledger, decoupled from OS/Keystore drivers
 * through [RecoveryStoreBackend]. Production constructs this exclusively inside [RecoveryAudioStore].
 */
internal class RecoveryStoreCore(
    private val backend: RecoveryStoreBackend,
    private val onQuarantined: (reason: String) -> Unit = {},
) : RecoveryStore {

    override fun reserveOnWorker(context: FrozenRecoveryContext): RecoveryStoreResult<ReservationCore> {
        var encoded: ByteArray? = null
        var transferred = false
        try {
            encoded = RecoveryContextCodec.encode(context)
            val digest = RecoveryContextCodec.digest(encoded)
            ensureInitialized()
            var result = tryReserveSlot(context, digest, encoded)
            if (result is RecoveryStoreResult.Unavailable && result.reason == RecoveryStoreFailure.CAPACITY) {
                for (candidate in reclaimableSlotCandidates(context.takeId)) {
                    if (reclaimOrphanOnWorker(candidate) is RecoveryStoreResult.Ready) {
                        result = tryReserveSlot(context, digest, encoded)
                        if (result !is RecoveryStoreResult.Unavailable || result.reason != RecoveryStoreFailure.CAPACITY) break
                    }
                }
            }
            if (result is RecoveryStoreResult.Ready) transferred = true
            return result
        } catch (_: StoreBusy) {
            return RecoveryStoreResult.Busy
        } catch (error: RecoveryStoreException) {
            return RecoveryStoreResult.Unavailable(error.reason)
        } catch (_: Exception) {
            return RecoveryStoreResult.Unavailable(RecoveryStoreFailure.IO_UNAVAILABLE)
        } finally {
            if (!transferred) encoded?.fill(0)
        }
    }

    private fun tryReserveSlot(
        context: FrozenRecoveryContext,
        digest: RecoveryContextDigest,
        encoded: ByteArray,
    ): RecoveryStoreResult<ReservationCore> {
        var main: RecoveryClaimHandle? = null
        var transferred = false
        try {
            val result = withLedger { ledger ->
                if (backend.isQuarantined()) fail(RecoveryStoreFailure.OWNERSHIP_UNCERTAIN)
                if (ledger.nextGeneration == Long.MAX_VALUE || ledger.slots.any { it?.identity?.takeId == context.takeId }) {
                    fail(RecoveryStoreFailure.CAPACITY)
                }
                val slot = ledger.slots.indexOfFirst { it == null }
                if (slot == -1) fail(RecoveryStoreFailure.CAPACITY)
                main = acquire(ownerNames(slot).first())
                if (backend.hasRecordFiles(slot)) fail(RecoveryStoreFailure.OWNERSHIP_UNCERTAIN)
                val identity = RecoveryRecordIdentity(context.takeId, ledger.nextGeneration, digest)
                val record = RecoveryRecord(identity, context.createdAtMs, RecoveryKeyStage.NOT_ISSUED, RecoveryRecordPhase.RESERVED, RecoveryDisposition.NONE, null)
                backend.writeLedger(RecoveryLedger.of(ledger.storeId, ledger.nextGeneration + 1L, ledger.slots.mapIndexed { index, old -> if (index == slot) record else old }))
                RecoveryRecordRef(ledger.storeId, slot, identity)
            }
            return when (result) {
                is RecoveryStoreResult.Ready -> {
                    val reservation = ReservationCore(this, result.value, checkNotNull(main), encoded)
                    transferred = true
                    RecoveryStoreResult.Ready(reservation)
                }
                RecoveryStoreResult.Busy -> RecoveryStoreResult.Busy
                is RecoveryStoreResult.Unavailable -> result
            }
        } finally {
            if (!transferred) main?.release()
        }
    }

    private fun reclaimableSlotCandidates(incomingTakeId: UUID): List<RecoveryRecordRef> {
        val snapshot = when (val res = withLedger { it }) {
            is RecoveryStoreResult.Ready -> res.value
            RecoveryStoreResult.Busy, is RecoveryStoreResult.Unavailable -> return emptyList()
        }
        if (backend.isQuarantined() || snapshot.nextGeneration == Long.MAX_VALUE) return emptyList()
        if (snapshot.slots.any { it?.identity?.takeId == incomingTakeId }) return emptyList()
        if (snapshot.slots.any { it == null }) return emptyList()
        return snapshot.slots.mapIndexedNotNull { slot, record ->
            val rec = record ?: return@mapIndexedNotNull null
            val priority = when (rec.phase) {
                RecoveryRecordPhase.TERMINAL -> 0
                RecoveryRecordPhase.RESERVED -> 1
                RecoveryRecordPhase.ATTEMPT_RESERVED,
                RecoveryRecordPhase.NATIVE_CONSUMED,
                RecoveryRecordPhase.TEXT_PENDING -> 2
                RecoveryRecordPhase.ARMABLE,
                RecoveryRecordPhase.WRITING,
                RecoveryRecordPhase.SEALED -> return@mapIndexedNotNull null
            }
            priority to RecoveryRecordRef(snapshot.storeId, slot, rec.identity)
        }.sortedBy { it.first }.map { it.second }
    }

    override fun snapshotOnWorker(): RecoveryStoreResult<RecoveryStoreSnapshot> = withLedger {
        RecoveryStoreSnapshot(it, if (backend.isQuarantined()) RecoveryAllocationState.QUARANTINED else RecoveryAllocationState.NOT_QUARANTINED)
    }

    override fun snapshotIfPresentOnWorker(): RecoveryStoreResult<RecoveryStoreSnapshot?> = try {
        if (!backend.hasRoot()) RecoveryStoreResult.Ready(null) else snapshotOnWorker()
    } catch (failure: RecoveryStoreException) {
        RecoveryStoreResult.Unavailable(failure.reason)
    }

    override fun snapshotForDeletionOnWorker(): RecoveryStoreResult<RecoveryStoreSnapshot?> = try {
        when {
            !backend.hasRoot() -> RecoveryStoreResult.Ready(null)
            !backend.hasLedger() -> {
                if (backend.hasAnyDataFiles()) RecoveryStoreResult.Unavailable(RecoveryStoreFailure.OWNERSHIP_UNCERTAIN)
                else RecoveryStoreResult.Ready(null)
            }
            else -> snapshotOnWorker()
        }
    } catch (failure: RecoveryStoreException) {
        RecoveryStoreResult.Unavailable(failure.reason)
    }

    override fun authenticateTakeOnWorker(ref: RecoveryRecordRef): RecoveryStoreResult<UUID> {
        val claims = ArrayList<RecoveryClaimHandle>()
        var released = true
        val result = try {
            when (val admission = withLedger { ledger ->
                val current = record(ledger, ref)
                if (current.keyStage != RecoveryKeyStage.SETTLED) fail(RecoveryStoreFailure.INELIGIBLE)
                ownerNames(ref.slot).forEach { claims.add(acquire(it)) }
            }) {
                RecoveryStoreResult.Busy -> RecoveryStoreResult.Busy
                is RecoveryStoreResult.Unavailable -> admission
                is RecoveryStoreResult.Ready -> {
                    val bytes = contextPlaintextOnWorker(ref, existingKeyOnWorker(ref))
                    try {
                        RecoveryStoreResult.Ready(RecoveryContextCodec.decode(bytes, ref.identity.takeId).takeId)
                    } finally { bytes.fill(0) }
                }
            }
        } catch (failure: RecoveryStoreException) {
            if (failure.reason == RecoveryStoreFailure.IO_UNAVAILABLE) claims.forEach { it.poisonOnWorker() }
            RecoveryStoreResult.Unavailable(failure.reason)
        } catch (failure: RecoveryFrameException) {
            RecoveryStoreResult.Unavailable(mapFrameFailure(failure))
        } catch (_: Exception) {
            RecoveryStoreResult.Unavailable(RecoveryStoreFailure.CRYPTO_UNAVAILABLE)
        } finally {
            claims.asReversed().forEach { if (it.release() != RecoveryClaimRelease.RELEASED) released = false }
        }
        return if (released) result else RecoveryStoreResult.Unavailable(RecoveryStoreFailure.OWNERSHIP_UNCERTAIN)
    }

    override fun sealOrphanOnWorker(ref: RecoveryRecordRef): RecoveryStoreResult<ReplayLeaseCore> {
        val claims = ArrayList<RecoveryClaimHandle>()
        var transferred = false
        try {
            val answer = withLedger { ledger ->
                val current = record(ledger, ref)
                if (current.keyStage != RecoveryKeyStage.SETTLED || current.disposition != RecoveryDisposition.NONE ||
                    current.phase !in setOf(RecoveryRecordPhase.ARMABLE, RecoveryRecordPhase.WRITING, RecoveryRecordPhase.SEALED)
                ) {
                    fail(RecoveryStoreFailure.INELIGIBLE)
                }
                ownerNames(ref.slot).forEach { claims.add(acquire(it)) }
                replace(ledger, ref, current.copy(phase = RecoveryRecordPhase.SEALED))
            }
            when (answer) {
                RecoveryStoreResult.Busy -> return RecoveryStoreResult.Busy
                is RecoveryStoreResult.Unavailable -> return answer
                is RecoveryStoreResult.Ready -> Unit
            }
            var uncertain = false
            claims.drop(1).asReversed().forEach { if (it.release() != RecoveryClaimRelease.RELEASED) uncertain = true }
            if (uncertain) {
                claims.first().poisonOnWorker()
                return RecoveryStoreResult.Unavailable(RecoveryStoreFailure.OWNERSHIP_UNCERTAIN)
            }
            return RecoveryStoreResult.Ready(ReplayLeaseCore(this, ref, claims.first())).also { transferred = true }
        } finally {
            if (!transferred) claims.asReversed().forEach { it.release() }
        }
    }

    internal class ReplayLeaseCore internal constructor(
        private val store: RecoveryStoreCore,
        override val ref: RecoveryRecordRef,
        private val main: RecoveryClaimHandle,
    ) : RecoveryReplayHandle {
        override fun contextOnWorker(): FrozenRecoveryContext {
            var bytes: ByteArray? = null
            try {
                val key = store.existingKeyOnWorker(ref)
                bytes = store.contextPlaintextOnWorker(ref, key)
                return RecoveryContextCodec.decode(bytes, ref.identity.takeId)
            } catch (failure: RecoveryStoreException) {
                if (failure.reason == RecoveryStoreFailure.IO_UNAVAILABLE) main.poisonOnWorker()
                throw failure
            } catch (failure: RecoveryFrameException) {
                throw RecoveryStoreException(store.mapFrameFailure(failure))
            } finally { bytes?.fill(0) }
        }

        override fun reserveAttemptOnWorker(): RecoveryStoreResult<RecoveryReplayRef> {
            val nonce = UUID.randomUUID()
            return store.withLedger { ledger ->
                val current = store.record(ledger, ref)
                if (!main.matches(store.ownerNames(ref.slot).first()) ||
                    current.phase != RecoveryRecordPhase.SEALED || current.disposition != RecoveryDisposition.NONE
                ) {
                    store.fail(RecoveryStoreFailure.INELIGIBLE)
                }
                store.replace(ledger, ref, current.copy(phase = RecoveryRecordPhase.ATTEMPT_RESERVED, attempt = nonce))
                RecoveryReplayRef(ref, nonce)
            }
        }

        override fun closeOnWorker(): RecoveryClaimRelease = main.release()
    }

    override fun consumeReplayOnWorker(replay: RecoveryReplayRef): RecoveryStoreResult<ReplayInputLeaseCore> {
        var claim: RecoveryClaimHandle? = null
        var transferred = false
        try {
            val answer = withLedger { ledger ->
                val ref = replay.record
                val current = record(ledger, ref)
                if (current.phase != RecoveryRecordPhase.ATTEMPT_RESERVED || current.attempt != replay.attempt ||
                    current.disposition != RecoveryDisposition.NONE || current.keyStage != RecoveryKeyStage.SETTLED
                ) {
                    fail(RecoveryStoreFailure.INELIGIBLE)
                }
                claim = acquire(ownerNames(ref.slot)[2])
                replace(ledger, ref, current.copy(phase = RecoveryRecordPhase.NATIVE_CONSUMED))
            }
            return when (answer) {
                RecoveryStoreResult.Busy -> RecoveryStoreResult.Busy
                is RecoveryStoreResult.Unavailable -> answer
                is RecoveryStoreResult.Ready -> RecoveryStoreResult.Ready(ReplayInputLeaseCore(this, replay.record, checkNotNull(claim)))
                    .also { transferred = true }
            }
        } finally { if (!transferred) claim?.release() }
    }

    internal class ReplayInputLeaseCore internal constructor(
        private val store: RecoveryStoreCore,
        private val ref: RecoveryRecordRef,
        private val asr: RecoveryClaimHandle,
    ) : RecoveryReplayInputHandle {
        override fun readPrefixOnWorker(checkpoint: () -> Unit): RecoveryPcmPrefix {
            var prefix: RecoveryPcmPrefix? = null
            try {
                checkpoint()
                val key = store.existingKeyOnWorker(ref)
                checkpoint()
                store.contextPlaintextOnWorker(ref, key).fill(0)
                checkpoint()
                RecoveryIoClose.using(store.backend.openAudioInput(ref.slot)) { input ->
                    prefix = RecoveryAudioPrefix.read(input.stream, ref.identity, key, input.sizeBytes, checkpoint)
                }
                checkpoint()
                return checkNotNull(prefix)
            } catch (failure: Throwable) {
                prefix?.close()
                if (failure is RecoveryStoreException && failure.reason == RecoveryStoreFailure.IO_UNAVAILABLE) asr.poisonOnWorker()
                throw failure
            }
        }

        override fun closeOnWorker(): RecoveryClaimRelease = asr.release()
    }

    private fun existingKeyOnWorker(ref: RecoveryRecordRef): SecretKey =
        backend.getKey(RecoveryKeyAliases.of(ref)) ?: fail(RecoveryStoreFailure.KEY_UNAVAILABLE)

    private fun contextPlaintextOnWorker(ref: RecoveryRecordRef, key: SecretKey): ByteArray {
        val frame = RecoveryFrameCodec.open(backend.readContext(ref.slot), ref.identity, key)
        return try {
            if (frame.header.kind != RecoveryFrameKind.CONTEXT) fail(RecoveryStoreFailure.MALFORMED)
            frame.copyPayload().also {
                if (RecoveryContextCodec.digest(it) != ref.identity.context) {
                    it.fill(0)
                    fail(RecoveryStoreFailure.MALFORMED)
                }
            }
        } finally { frame.clearPayload() }
    }

    private fun mapFrameFailure(failure: RecoveryFrameException): RecoveryStoreFailure = when (failure.reason) {
        RecoveryFrameFailure.MALFORMED,
        RecoveryFrameFailure.WRONG_RECORD,
        RecoveryFrameFailure.AUTHENTICATION_FAILED -> RecoveryStoreFailure.MALFORMED
        RecoveryFrameFailure.CRYPTO_UNAVAILABLE -> RecoveryStoreFailure.CRYPTO_UNAVAILABLE
    }

    override fun openAudioWriterOnWorker(ref: RecoveryRecordRef): RecoveryStoreResult<AudioWriterLeaseCore> {
        var claim: RecoveryClaimHandle? = null
        var channel: RecoveryAudioChannel? = null
        var transferred = false
        try {
            val admission = withLedger { ledger ->
                val current = record(ledger, ref)
                if (current.phase != RecoveryRecordPhase.ARMABLE || current.keyStage != RecoveryKeyStage.SETTLED) {
                    fail(RecoveryStoreFailure.INELIGIBLE)
                }
                claim = acquire(ownerNames(ref.slot)[1])
                replace(ledger, ref, current.copy(phase = RecoveryRecordPhase.WRITING))
            }
            when (admission) {
                RecoveryStoreResult.Busy -> return RecoveryStoreResult.Busy
                is RecoveryStoreResult.Unavailable -> return admission
                is RecoveryStoreResult.Ready -> Unit
            }
            val key = backend.getKey(RecoveryKeyAliases.of(ref))
                ?: return RecoveryStoreResult.Unavailable(RecoveryStoreFailure.KEY_UNAVAILABLE)
            channel = backend.createAudio(ref.slot)
            return RecoveryStoreResult.Ready(AudioWriterLeaseCore(ref.identity, key, channel, checkNotNull(claim)))
                .also { transferred = true }
        } catch (error: RecoveryStoreException) {
            if (error.reason == RecoveryStoreFailure.IO_UNAVAILABLE) claim?.poisonOnWorker()
            return RecoveryStoreResult.Unavailable(error.reason)
        } catch (_: Exception) {
            return RecoveryStoreResult.Unavailable(RecoveryStoreFailure.KEY_UNAVAILABLE)
        } finally {
            if (!transferred) {
                try { channel?.close() } catch (_: Throwable) { claim?.poisonOnWorker() }
                claim?.release()
            }
        }
    }

    internal class AudioWriterLeaseCore internal constructor(
        private val identity: RecoveryRecordIdentity,
        private val key: SecretKey,
        private val channel: RecoveryAudioChannel,
        private val claim: RecoveryClaimHandle,
    ) : RecoveryAudioWriterHandle {
        private var closed: RecoveryClaimRelease? = null
        private var frames = 0L
        override var firstSample: Long? = null
            private set
        override var sampleCount: Int = 0
            private set

        override fun appendOnWorker(startSample: Long, pcm: ByteArray) {
            if (startSample != (firstSample?.plus(sampleCount) ?: startSample)) {
                throw RecoveryFrameException(RecoveryFrameFailure.MALFORMED)
            }
            val frame = RecoveryFrameCodec.seal(
                RecoveryFrameHeader(identity, RecoveryFrameKind.AUDIO, frames, startSample, pcm.size / 2), pcm, key,
            )
            writeOnWorker(frame)
            if (firstSample == null) firstSample = startSample
            sampleCount += pcm.size / 2
            frames++
        }

        override fun completeOnWorker(endSample: Long): Boolean {
            if (frames == 0L || firstSample?.plus(sampleCount) != endSample) return false
            writeOnWorker(RecoveryFrameCodec.seal(
                RecoveryFrameHeader(identity, RecoveryFrameKind.COMPLETED_CAPTURE, frames, endSample, sampleCount), ByteArray(0), key,
            ))
            return true
        }

        private fun writeOnWorker(frame: ByteArray) {
            check(closed == null)
            try {
                channel.writeFrame(frame)
            } catch (_: Exception) {
                claim.poisonOnWorker()
                throw RecoveryStoreException(RecoveryStoreFailure.IO_UNAVAILABLE)
            }
        }

        override fun closeOnWorker(): RecoveryClaimRelease {
            closed?.let { return it }
            try { channel.close() } catch (_: Throwable) { claim.poisonOnWorker() }
            return claim.release().also { closed = it }
        }
    }

    override fun markTerminalOnWorker(ref: RecoveryRecordRef, disposition: RecoveryDisposition): RecoveryStoreResult<Unit> = withLedger { ledger ->
        if (disposition == RecoveryDisposition.NONE) fail(RecoveryStoreFailure.INELIGIBLE)
        val current = record(ledger, ref)
        val chosen = if (current.disposition == RecoveryDisposition.DISCARDED) RecoveryDisposition.DISCARDED else disposition
        replace(ledger, ref, current.copy(phase = RecoveryRecordPhase.TERMINAL, disposition = chosen))
    }

    override fun cleanupOnWorker(ref: RecoveryRecordRef): RecoveryStoreResult<Unit> =
        runClaimedCleanup(ref) { claims ->
            withLedger { ledger ->
                val current = record(ledger, ref)
                if (current.phase != RecoveryRecordPhase.TERMINAL) fail(RecoveryStoreFailure.INELIGIBLE)
                ownerNames(ref.slot).forEach { claims.add(acquire(it)) }
                current.keyStage
            }
        }

    override fun reclaimOrphanOnWorker(ref: RecoveryRecordRef): RecoveryStoreResult<Unit> =
        runClaimedCleanup(ref) { claims ->
            withLedger { ledger ->
                val current = record(ledger, ref)
                val targetDisposition = when (current.phase) {
                    RecoveryRecordPhase.TERMINAL -> current.disposition
                    RecoveryRecordPhase.RESERVED -> when (current.keyStage) {
                        RecoveryKeyStage.NOT_ISSUED -> RecoveryDisposition.DISCARDED
                        RecoveryKeyStage.CREATE_MAY_HAVE_RUN,
                        RecoveryKeyStage.SETTLED -> RecoveryDisposition.NO_REPLAY
                        RecoveryKeyStage.DELETE_ACKNOWLEDGED -> fail(RecoveryStoreFailure.INELIGIBLE)
                    }
                    RecoveryRecordPhase.ATTEMPT_RESERVED,
                    RecoveryRecordPhase.NATIVE_CONSUMED,
                    RecoveryRecordPhase.TEXT_PENDING -> {
                        if (current.keyStage != RecoveryKeyStage.SETTLED) fail(RecoveryStoreFailure.INELIGIBLE)
                        RecoveryDisposition.NO_REPLAY
                    }
                    RecoveryRecordPhase.ARMABLE,
                    RecoveryRecordPhase.WRITING,
                    RecoveryRecordPhase.SEALED -> fail(RecoveryStoreFailure.INELIGIBLE)
                }
                ownerNames(ref.slot).forEach { claims.add(acquire(it)) }
                if (current.phase != RecoveryRecordPhase.TERMINAL) {
                    val chosen = if (current.disposition == RecoveryDisposition.DISCARDED) RecoveryDisposition.DISCARDED else targetDisposition
                    replace(ledger, ref, current.copy(phase = RecoveryRecordPhase.TERMINAL, disposition = chosen))
                }
                current.keyStage
            }
        }

    private fun runClaimedCleanup(
        ref: RecoveryRecordRef,
        admit: (MutableList<RecoveryClaimHandle>) -> RecoveryStoreResult<RecoveryKeyStage>,
    ): RecoveryStoreResult<Unit> {
        val claims = ArrayList<RecoveryClaimHandle>()
        var uncertain = false
        val result = try {
            finishClaimedCleanup(ref, admit(claims), claims)
        } catch (error: RecoveryStoreException) {
            if (error.reason == RecoveryStoreFailure.IO_UNAVAILABLE) claims.forEach { it.poisonOnWorker() }
            RecoveryStoreResult.Unavailable(error.reason)
        } finally {
            claims.asReversed().forEach { if (it.release() != RecoveryClaimRelease.RELEASED) uncertain = true }
        }
        return if (uncertain) RecoveryStoreResult.Unavailable(RecoveryStoreFailure.OWNERSHIP_UNCERTAIN) else result
    }

    private fun finishClaimedCleanup(
        ref: RecoveryRecordRef,
        checked: RecoveryStoreResult<RecoveryKeyStage>,
        claims: MutableList<RecoveryClaimHandle>,
    ): RecoveryStoreResult<Unit> {
        when (checked) {
            RecoveryStoreResult.Busy -> return RecoveryStoreResult.Busy
            is RecoveryStoreResult.Unavailable -> return checked
            is RecoveryStoreResult.Ready -> when (checked.value) {
                RecoveryKeyStage.NOT_ISSUED, RecoveryKeyStage.DELETE_ACKNOWLEDGED -> Unit
                RecoveryKeyStage.CREATE_MAY_HAVE_RUN, RecoveryKeyStage.SETTLED -> {
                    try {
                        backend.deleteKey(RecoveryKeyAliases.of(ref))
                    } catch (_: Exception) {
                        return RecoveryStoreResult.Unavailable(RecoveryStoreFailure.KEY_UNAVAILABLE)
                    }
                    val receipt = settleLedger { ledger ->
                        val current = record(ledger, ref)
                        replace(ledger, ref, current.copy(keyStage = RecoveryKeyStage.DELETE_ACKNOWLEDGED))
                    }
                    when (receipt) {
                        is RecoveryStoreResult.Ready -> Unit
                        RecoveryStoreResult.Busy -> return RecoveryStoreResult.Busy
                        is RecoveryStoreResult.Unavailable -> return receipt
                    }
                }
            }
        }
        backend.removeRecordFiles(ref.slot)
        var auxiliaryUncertain = false
        claims.drop(1).asReversed().forEach {
            if (it.release() != RecoveryClaimRelease.RELEASED) auxiliaryUncertain = true
        }
        if (auxiliaryUncertain) {
            claims.first().poisonOnWorker()
            return RecoveryStoreResult.Unavailable(RecoveryStoreFailure.OWNERSHIP_UNCERTAIN)
        }
        return withLedger { ledger ->
            val current = record(ledger, ref)
            if (current.phase != RecoveryRecordPhase.TERMINAL ||
                current.keyStage !in setOf(RecoveryKeyStage.NOT_ISSUED, RecoveryKeyStage.DELETE_ACKNOWLEDGED)
            ) {
                fail(RecoveryStoreFailure.INELIGIBLE)
            }
            backend.writeLedger(RecoveryLedger.of(ledger.storeId, ledger.nextGeneration, ledger.slots.mapIndexed { index, old -> if (index == ref.slot) null else old }))
        }
    }

    internal class ReservationCore internal constructor(
        private val store: RecoveryStoreCore,
        override val ref: RecoveryRecordRef,
        private val main: RecoveryClaimHandle,
        private var context: ByteArray?,
    ) : RecoveryReservationHandle {
        private val started = java.util.concurrent.atomic.AtomicBoolean()
        private val monitor = Any()
        private var active = false
        private var closing = false
        private var closed: RecoveryReservationClose? = null

        override fun prepareOnWorker(): RecoveryStoreResult<Unit> {
            synchronized(monitor) {
                if (closing || !started.compareAndSet(false, true)) return RecoveryStoreResult.Unavailable(RecoveryStoreFailure.INELIGIBLE)
                active = true
            }
            try {
                return store.prepareOnWorker(ref, main, checkNotNull(context)) { synchronized(monitor) { closing } }
            } finally {
                synchronized(monitor) {
                    active = false
                    context?.fill(0)
                    context = null
                    if (closing) release()
                }
            }
        }

        override fun closeOnWorker(): RecoveryReservationClose = synchronized(monitor) {
            closing = true
            if (active) RecoveryReservationClose.REQUESTED else release()
        }

        private fun release(): RecoveryReservationClose {
            closed?.let { return it }
            context?.fill(0)
            context = null
            return when (main.release()) {
                RecoveryClaimRelease.RELEASED -> RecoveryReservationClose.RELEASED
                RecoveryClaimRelease.UNCERTAIN -> RecoveryReservationClose.UNCERTAIN
            }.also { closed = it }
        }
    }

    private fun prepareOnWorker(
        ref: RecoveryRecordRef,
        main: RecoveryClaimHandle,
        context: ByteArray,
        closing: () -> Boolean,
    ): RecoveryStoreResult<Unit> {
        try {
            if (!main.matches(ownerNames(ref.slot).first()) || closing()) fail(RecoveryStoreFailure.INELIGIBLE)
            if (RecoveryContextCodec.digest(context) != ref.identity.context) fail(RecoveryStoreFailure.MALFORMED)
            when (val observed = inspectPositiveAliasesOnWorker(ref.slot, main)) {
                is RecoveryStoreResult.Ready -> Unit
                RecoveryStoreResult.Busy -> return RecoveryStoreResult.Busy
                is RecoveryStoreResult.Unavailable -> return observed
            }
            val generateKey = backend.prepareKeyGeneration(RecoveryKeyAliases.of(ref))
            val authorization = withLedger { ledger ->
                val current = record(ledger, ref)
                if (backend.isQuarantined() || closing() || current.phase != RecoveryRecordPhase.RESERVED || current.keyStage != RecoveryKeyStage.NOT_ISSUED) {
                    fail(RecoveryStoreFailure.INELIGIBLE)
                }
                replace(ledger, ref, current.copy(keyStage = RecoveryKeyStage.CREATE_MAY_HAVE_RUN))
            }
            when (authorization) {
                RecoveryStoreResult.Busy -> return RecoveryStoreResult.Busy
                is RecoveryStoreResult.Unavailable -> return authorization
                is RecoveryStoreResult.Ready -> Unit
            }
            val key = generateKey()
            val settled = settleLedger { ledger ->
                val current = record(ledger, ref)
                replace(ledger, ref, current.copy(keyStage = RecoveryKeyStage.SETTLED))
            }
            when (settled) {
                RecoveryStoreResult.Busy -> return RecoveryStoreResult.Busy
                is RecoveryStoreResult.Unavailable -> return settled
                is RecoveryStoreResult.Ready -> Unit
            }
            if (closing()) fail(RecoveryStoreFailure.INELIGIBLE)
            val frame = RecoveryFrameCodec.seal(RecoveryFrameHeader(ref.identity, RecoveryFrameKind.CONTEXT, 0L, 0L, 0), context, key)
            backend.writeContext(ref.slot, frame)
            return withLedger { ledger ->
                val current = record(ledger, ref)
                if (closing() || current.phase != RecoveryRecordPhase.RESERVED || current.keyStage != RecoveryKeyStage.SETTLED) {
                    fail(RecoveryStoreFailure.INELIGIBLE)
                }
                replace(ledger, ref, current.copy(phase = RecoveryRecordPhase.ARMABLE))
            }
        } catch (error: RecoveryStoreException) {
            if (error.reason == RecoveryStoreFailure.IO_UNAVAILABLE) main.poisonOnWorker()
            return RecoveryStoreResult.Unavailable(error.reason)
        } catch (_: Exception) {
            return RecoveryStoreResult.Unavailable(RecoveryStoreFailure.KEY_UNAVAILABLE)
        }
    }

    private fun inspectPositiveAliasesOnWorker(heldSlot: Int, heldMain: RecoveryClaimHandle): RecoveryStoreResult<Unit> {
        val before = when (val answer = withLedger { it }) {
            is RecoveryStoreResult.Ready -> answer.value
            RecoveryStoreResult.Busy -> return RecoveryStoreResult.Busy
            is RecoveryStoreResult.Unavailable -> return answer
        }
        val positive = backend.observeRecoveryAliases()
        if (positive.oversizedRecoveryAlias) {
            return quarantineFor("oversized_alias")
        }
        val orphans = orphansFor(before, positive.names)
        if (orphans.isNotEmpty()) {
            if (positive.scan != RecoveryKeyAliases.Scan.ENDED) {
                return if (positive.scan == RecoveryKeyAliases.Scan.CAPPED) RecoveryStoreResult.Busy
                else RecoveryStoreResult.Unavailable(RecoveryStoreFailure.KEY_UNAVAILABLE)
            }
            if (orphans.size > MAX_ORPHAN_ALIAS_PURGE) {
                return quarantineFor("orphan_cap_exceeded")
            }
            // Acquire every unheld slot claim so no peer process can be mid-prepare before purging unreferenced aliases.
            val peerClaims = ArrayList<RecoveryClaimHandle>()
            try {
                val rechecked = withLedger { current ->
                    if (current.storeId != before.storeId || current.nextGeneration != before.nextGeneration || current.slots != before.slots) {
                        throw StoreBusy()
                    }
                    if (!heldMain.matches(ownerNames(heldSlot).first())) fail(RecoveryStoreFailure.INELIGIBLE)
                    repeat(RecoveryLedger.SLOT_COUNT) { slot ->
                        val names = ownerNames(slot)
                        val toAcquire = if (slot == heldSlot) names.drop(1) else names
                        toAcquire.forEach { peerClaims.add(acquire(it)) }
                    }
                    orphansFor(current, positive.names)
                }
                val toPurge = when (rechecked) {
                    RecoveryStoreResult.Busy -> return RecoveryStoreResult.Busy
                    is RecoveryStoreResult.Unavailable -> return rechecked
                    is RecoveryStoreResult.Ready -> rechecked.value
                }
                if (toPurge.size > MAX_ORPHAN_ALIAS_PURGE) {
                    return quarantineFor("orphan_cap_exceeded")
                }
                for (alias in toPurge) {
                    try {
                        backend.deleteKey(alias)
                    } catch (_: Exception) {
                        return quarantineFor("orphan_delete_failed")
                    }
                }
                val afterPurge = backend.observeRecoveryAliases()
                if (afterPurge.oversizedRecoveryAlias) {
                    return quarantineFor("oversized_alias")
                }
                val remaining = withLedger { current ->
                    if (current.storeId != before.storeId || current.nextGeneration != before.nextGeneration || current.slots != before.slots) {
                        throw StoreBusy()
                    }
                    orphansFor(current, afterPurge.names)
                }
                val remainingOrphans = when (remaining) {
                    RecoveryStoreResult.Busy -> return RecoveryStoreResult.Busy
                    is RecoveryStoreResult.Unavailable -> return remaining
                    is RecoveryStoreResult.Ready -> remaining.value
                }
                if (remainingOrphans.isNotEmpty()) {
                    return quarantineFor("orphan_delete_failed")
                }
                if (backend.isQuarantined()) {
                    return quarantineFor("quarantined_marker")
                }
                return when (afterPurge.scan) {
                    RecoveryKeyAliases.Scan.ENDED -> RecoveryStoreResult.Ready(Unit)
                    RecoveryKeyAliases.Scan.CAPPED -> RecoveryStoreResult.Busy
                    RecoveryKeyAliases.Scan.FAILED -> RecoveryStoreResult.Unavailable(RecoveryStoreFailure.KEY_UNAVAILABLE)
                }
            } finally {
                peerClaims.asReversed().forEach { it.release() }
            }
        }
        val evidence = withLedger { current ->
            if (current.storeId != before.storeId || current.nextGeneration != before.nextGeneration || current.slots != before.slots) {
                throw StoreBusy()
            }
            if (backend.isQuarantined()) fail(RecoveryStoreFailure.OWNERSHIP_UNCERTAIN)
        }
        return when (evidence) {
            RecoveryStoreResult.Busy -> RecoveryStoreResult.Busy
            is RecoveryStoreResult.Unavailable -> evidence
            is RecoveryStoreResult.Ready -> when (positive.scan) {
                RecoveryKeyAliases.Scan.ENDED -> RecoveryStoreResult.Ready(Unit)
                RecoveryKeyAliases.Scan.CAPPED -> RecoveryStoreResult.Busy
                RecoveryKeyAliases.Scan.FAILED -> RecoveryStoreResult.Unavailable(RecoveryStoreFailure.KEY_UNAVAILABLE)
            }
        }
    }

    private fun orphansFor(ledger: RecoveryLedger, observed: Set<String>): List<String> {
        val allowed = ledger.slots.mapIndexedNotNull { slot, record ->
            record?.takeIf { it.keyStage == RecoveryKeyStage.SETTLED || it.keyStage == RecoveryKeyStage.CREATE_MAY_HAVE_RUN }
                ?.let { RecoveryKeyAliases.of(RecoveryRecordRef(ledger.storeId, slot, it.identity)) }
        }.toSet()
        return observed.filter { it !in allowed }.sorted()
    }

    private fun quarantineFor(reason: String): RecoveryStoreResult<Unit> {
        val result = withLedger {
            backend.quarantineAllocation()
        }
        return when (result) {
            is RecoveryStoreResult.Ready -> {
                runCatching { onQuarantined(reason) }
                RecoveryStoreResult.Unavailable(RecoveryStoreFailure.OWNERSHIP_UNCERTAIN)
            }
            RecoveryStoreResult.Busy -> RecoveryStoreResult.Busy
            is RecoveryStoreResult.Unavailable -> result
        }
    }

    private fun ensureInitialized() {
        if (!backend.tryLockInitialization()) throw StoreBusy()
        try {
            if (backend.createRootIfAbsent()) {
                backend.createInitialLockFiles()
                val claim = acquire(RecoveryLockName.STORE)
                try {
                    backend.writeLedger(RecoveryLedger.of(UUID.randomUUID(), 1L, List(RecoveryLedger.SLOT_COUNT) { null }))
                } catch (error: RecoveryStoreException) {
                    if (error.reason == RecoveryStoreFailure.IO_UNAVAILABLE) claim.poisonOnWorker()
                    throw error
                } finally {
                    if (claim.release() != RecoveryClaimRelease.RELEASED) fail(RecoveryStoreFailure.OWNERSHIP_UNCERTAIN)
                }
            } else if (!backend.hasLedger()) fail(RecoveryStoreFailure.OWNERSHIP_UNCERTAIN)
        } finally {
            backend.unlockInitialization()
        }
    }

    private fun <T> withLedger(action: (RecoveryLedger) -> T): RecoveryStoreResult<T> = accessLedger(false, action)
    private fun <T> settleLedger(action: (RecoveryLedger) -> T): RecoveryStoreResult<T> = accessLedger(true, action)

    private fun <T> accessLedger(settlement: Boolean, action: (RecoveryLedger) -> T): RecoveryStoreResult<T> {
        try {
            if (!backend.hasLedger()) return RecoveryStoreResult.Unavailable(RecoveryStoreFailure.OWNERSHIP_UNCERTAIN)
        } catch (error: RecoveryStoreException) {
            return RecoveryStoreResult.Unavailable(error.reason)
        }
        val acquisition = if (settlement) backend.acquireMetadataForSettlement() else backend.tryAcquireClaim(RecoveryLockName.STORE)
        val claim = when (acquisition) {
            RecoveryClaimHandleResult.Busy -> return RecoveryStoreResult.Busy
            is RecoveryClaimHandleResult.Unavailable -> return RecoveryStoreResult.Unavailable(acquisition.reason)
            is RecoveryClaimHandleResult.Acquired -> acquisition.claim
        }
        var released = RecoveryClaimRelease.UNCERTAIN
        val answer = try {
            val ledger = backend.readLedger()
            backend.verifyAllocatorLayout(ledger)
            RecoveryStoreResult.Ready(action(ledger))
        } catch (_: StoreBusy) {
            RecoveryStoreResult.Busy
        } catch (error: RecoveryStoreException) {
            if (error.reason == RecoveryStoreFailure.IO_UNAVAILABLE) claim.poisonOnWorker()
            RecoveryStoreResult.Unavailable(error.reason)
        } catch (_: Exception) {
            RecoveryStoreResult.Unavailable(RecoveryStoreFailure.IO_UNAVAILABLE)
        } finally {
            released = claim.release()
        }
        return if (released == RecoveryClaimRelease.RELEASED) answer else RecoveryStoreResult.Unavailable(RecoveryStoreFailure.OWNERSHIP_UNCERTAIN)
    }

    private fun record(ledger: RecoveryLedger, ref: RecoveryRecordRef): RecoveryRecord {
        if (ref.storeId != ledger.storeId || ref.slot !in ledger.slots.indices) fail(RecoveryStoreFailure.STALE_IDENTITY)
        return ledger.slots[ref.slot]?.takeIf { it.identity == ref.identity } ?: fail(RecoveryStoreFailure.STALE_IDENTITY)
    }

    private fun replace(ledger: RecoveryLedger, ref: RecoveryRecordRef, value: RecoveryRecord) {
        backend.writeLedger(RecoveryLedger.of(ledger.storeId, ledger.nextGeneration, ledger.slots.mapIndexed { index, old -> if (index == ref.slot) value else old }))
    }

    private fun acquire(name: RecoveryLockName): RecoveryClaimHandle = when (val answer = backend.tryAcquireClaim(name)) {
        is RecoveryClaimHandleResult.Acquired -> answer.claim
        RecoveryClaimHandleResult.Busy -> throw StoreBusy()
        is RecoveryClaimHandleResult.Unavailable -> fail(answer.reason)
    }

    private fun ownerNames(slot: Int): List<RecoveryLockName> = when (slot) {
        0 -> listOf(RecoveryLockName.MAIN_0, RecoveryLockName.AUDIO_0, RecoveryLockName.ASR_0)
        1 -> listOf(RecoveryLockName.MAIN_1, RecoveryLockName.AUDIO_1, RecoveryLockName.ASR_1)
        else -> fail(RecoveryStoreFailure.MALFORMED)
    }

    private fun fail(reason: RecoveryStoreFailure): Nothing = throw RecoveryStoreException(reason)
    private class StoreBusy : Exception()

    companion object {
        internal const val MAX_ORPHAN_ALIAS_PURGE = 8
    }
}
