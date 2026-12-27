package com.envi.wispr.recovery

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.KeyStore
import com.envi.wispr.telemetry.AppDefect
import com.envi.wispr.telemetry.Telemetry
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

internal sealed interface RecoveryStoreResult<out T> {
    data class Ready<T>(val value: T) : RecoveryStoreResult<T>
    data object Busy : RecoveryStoreResult<Nothing>
    data class Unavailable(val reason: RecoveryStoreFailure) : RecoveryStoreResult<Nothing>
}

internal data class RecoveryRecordRef(val storeId: UUID, val slot: Int, val identity: RecoveryRecordIdentity)
internal data class RecoveryReplayRef(val record: RecoveryRecordRef, val attempt: UUID)

/** Allocator disposition only, never a key-service or negative-census health verdict. */
internal enum class RecoveryAllocationState { NOT_QUARANTINED, QUARANTINED }
internal data class RecoveryStoreSnapshot(val ledger: RecoveryLedger, val allocation: RecoveryAllocationState)

internal enum class RecoveryReservationClose { REQUESTED, RELEASED, UNCERTAIN }

/**
 * Recovery-only allocation/key ownership. Every method is blocking and must run on an owning IO
 * worker, never UI/capture. No session, model, database, editor or idle worker lives here.
 */
internal class RecoveryAudioStore(context: Context) : RecoveryStore {
    private val core = RecoveryStoreCore(
        backend = AndroidRecoveryStoreBackend(context),
        onQuarantined = { reason ->
            Telemetry.defect(AppDefect.RecoveryStoreQuarantined, mapOf("recovery_reason" to reason))
        },
    )

    override fun reserveOnWorker(context: FrozenRecoveryContext): RecoveryStoreResult<Reservation> =
        mapResult(core.reserveOnWorker(context)) { Reservation(it) }

    /** Metadata only, not encrypted-envelope validation or Delete all authorization. Missing is never empty. */
    override fun snapshotOnWorker(): RecoveryStoreResult<RecoveryStoreSnapshot> = core.snapshotOnWorker()

    /** A positive missing-root result is distinct from a failed/incomplete allocator query. */
    override fun snapshotIfPresentOnWorker(): RecoveryStoreResult<RecoveryStoreSnapshot?> = core.snapshotIfPresentOnWorker()

    /** Deletion census accepting QUARANTINED ledgers and positively empty incomplete roots, while still failing closed on unreadable data. */
    override fun snapshotForDeletionOnWorker(): RecoveryStoreResult<RecoveryStoreSnapshot?> = core.snapshotForDeletionOnWorker()

    /** Delete-all identity proof for an orphan. Live identities come from their actual in-process owner. */
    override fun authenticateTakeOnWorker(ref: RecoveryRecordRef): RecoveryStoreResult<UUID> = core.authenticateTakeOnWorker(ref)

    /** Seal only after all actual owners have gone; attachment and this transition share metadata coordination. */
    override fun sealOrphanOnWorker(ref: RecoveryRecordRef): RecoveryStoreResult<ReplayLease> =
        mapResult(core.sealOrphanOnWorker(ref)) { ReplayLease(it) }

    internal class ReplayLease internal constructor(private val delegate: RecoveryReplayHandle) : RecoveryReplayHandle {
        override val ref: RecoveryRecordRef get() = delegate.ref
        override fun contextOnWorker(): FrozenRecoveryContext = delegate.contextOnWorker()

        /** A failed/ambiguous commit never authorizes binding or model loading. No retry resets this nonce. */
        override fun reserveAttemptOnWorker(): RecoveryStoreResult<RecoveryReplayRef> = delegate.reserveAttemptOnWorker()
        override fun closeOnWorker(): RecoveryClaimRelease = delegate.closeOnWorker()
    }

    /** The deadline-owned ASR worker consumes one authorization before touching a key or input file. */
    override fun consumeReplayOnWorker(replay: RecoveryReplayRef): RecoveryStoreResult<ReplayInputLease> =
        mapResult(core.consumeReplayOnWorker(replay)) { ReplayInputLease(it) }

    internal class ReplayInputLease internal constructor(private val delegate: RecoveryReplayInputHandle) : RecoveryReplayInputHandle {
        /** Input closes before delivery; the ASR claim remains until the request's actual cleanup. */
        override fun readPrefixOnWorker(checkpoint: () -> Unit): RecoveryPcmPrefix = delegate.readPrefixOnWorker(checkpoint)
        override fun closeOnWorker(): RecoveryClaimRelease = delegate.closeOnWorker()
    }

    /** Optional attachment work only. The capture loop never calls the store or waits for this. */
    override fun openAudioWriterOnWorker(ref: RecoveryRecordRef): RecoveryStoreResult<AudioWriterLease> =
        mapResult(core.openAudioWriterOnWorker(ref)) { AudioWriterLease(it) }

    /** One writer worker owns this lease from creation through actual final close. */
    internal class AudioWriterLease internal constructor(private val delegate: RecoveryAudioWriterHandle) : RecoveryAudioWriterHandle {
        override val firstSample: Long? get() = delegate.firstSample
        override val sampleCount: Int get() = delegate.sampleCount
        override fun appendOnWorker(startSample: Long, pcm: ByteArray) = delegate.appendOnWorker(startSample, pcm)
        override fun completeOnWorker(endSample: Long): Boolean = delegate.completeOnWorker(endSample)
        override fun closeOnWorker(): RecoveryClaimRelease = delegate.closeOnWorker()
    }

    override fun markTerminalOnWorker(ref: RecoveryRecordRef, disposition: RecoveryDisposition): RecoveryStoreResult<Unit> =
        core.markTerminalOnWorker(ref, disposition)

    /** No inference from missing keys or alias enumeration; uncertain creation remains capacity-bearing. */
    override fun cleanupOnWorker(ref: RecoveryRecordRef): RecoveryStoreResult<Unit> = core.cleanupOnWorker(ref)

    /** Reclaims an abandoned intermediate slot after verifying zero live owners across MAIN/AUDIO/ASR claims. */
    override fun reclaimOrphanOnWorker(ref: RecoveryRecordRef): RecoveryStoreResult<Unit> = core.reclaimOrphanOnWorker(ref)

    internal class Reservation internal constructor(private val delegate: RecoveryReservationHandle) : RecoveryReservationHandle {
        override val ref: RecoveryRecordRef get() = delegate.ref
        override fun prepareOnWorker(): RecoveryStoreResult<Unit> = delegate.prepareOnWorker()

        /** A request during a blocked creation retains the actual claim until that operation exits. */
        override fun closeOnWorker(): RecoveryReservationClose = delegate.closeOnWorker()
    }

    private inline fun <A, B> mapResult(result: RecoveryStoreResult<A>, transform: (A) -> B): RecoveryStoreResult<B> = when (result) {
        is RecoveryStoreResult.Ready -> RecoveryStoreResult.Ready(transform(result.value))
        RecoveryStoreResult.Busy -> RecoveryStoreResult.Busy
        is RecoveryStoreResult.Unavailable -> result
    }

    private class AndroidRecoveryStoreBackend(context: Context) : RecoveryStoreBackend {
        private val files = RecoveryStoreFiles(context)

        override fun createRootIfAbsent(): Boolean = files.createRootIfAbsent()
        override fun createInitialLockFiles() = files.createInitialLockFiles()
        override fun hasRoot(): Boolean = files.hasRoot()
        override fun hasLedger(): Boolean = files.hasLedger()
        override fun hasAnyDataFiles(): Boolean = files.hasAnyDataFiles()
        override fun isQuarantined(): Boolean = files.isQuarantined()
        override fun quarantineAllocation() = files.quarantineAllocation()
        override fun readLedger(): RecoveryLedger = files.readLedger()
        override fun writeLedger(value: RecoveryLedger) = files.writeLedger(value)
        override fun verifyAllocatorLayout(value: RecoveryLedger) = files.verifyAllocatorLayout(value)
        override fun hasRecordFiles(slot: Int): Boolean = files.hasRecordFiles(slot)
        override fun readContext(slot: Int): ByteArray = files.readContext(slot)
        override fun writeContext(slot: Int, frame: ByteArray) = files.writeContext(slot, frame)
        override fun openAudioInput(slot: Int): RecoveryAudioInput = files.openAudioInput(slot)
        override fun removeRecordFiles(slot: Int) = files.removeRecordFiles(slot)
        override fun tryLockInitialization(): Boolean = initialization.tryLock()
        override fun unlockInitialization() = initialization.unlock()

        override fun createAudio(slot: Int): RecoveryAudioChannel = AndroidAudioChannel(files.createAudio(slot))

        override fun tryAcquireClaim(name: RecoveryLockName): RecoveryClaimHandleResult =
            adaptClaim(RecoveryFileClaim.tryAcquire(files, name))

        override fun acquireMetadataForSettlement(): RecoveryClaimHandleResult =
            adaptClaim(RecoveryFileClaim.acquireMetadataForSettlement(files))

        override fun getKey(alias: String): SecretKey? = keyStore().getKey(alias, null) as? SecretKey

        override fun prepareKeyGeneration(alias: String): () -> SecretKey {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            return { generator.generateKey() }
        }

        override fun deleteKey(alias: String) {
            keyStore().deleteEntry(alias)
        }

        override fun observeRecoveryAliases(): RecoveryKeyAliases.Observation = try {
            RecoveryKeyAliases.observe(keyStore().aliases())
        } catch (_: Exception) {
            RecoveryKeyAliases.failed()
        }

        private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

        private fun adaptClaim(result: RecoveryClaimResult): RecoveryClaimHandleResult = when (result) {
            RecoveryClaimResult.Busy -> RecoveryClaimHandleResult.Busy
            is RecoveryClaimResult.Unavailable -> RecoveryClaimHandleResult.Unavailable(result.reason)
            is RecoveryClaimResult.Acquired -> RecoveryClaimHandleResult.Acquired(AndroidClaimHandle(files, result.claim))
        }
    }

    private class AndroidClaimHandle(
        private val files: RecoveryStoreFiles,
        private val claim: RecoveryFileClaim,
    ) : RecoveryClaimHandle {
        override fun poisonOnWorker() = claim.poisonOnWorker()
        override fun matches(name: RecoveryLockName): Boolean = claim.matches(files, name)
        override fun release(): RecoveryClaimRelease = claim.release()
    }

    private class AndroidAudioChannel(private val channel: FileChannel) : RecoveryAudioChannel {
        override fun writeFrame(frame: ByteArray) {
            val buffer = ByteBuffer.wrap(frame)
            while (buffer.hasRemaining()) {
                if (channel.write(buffer) <= 0) throw RecoveryStoreException(RecoveryStoreFailure.IO_UNAVAILABLE)
            }
            channel.force(false)
        }

        override fun close() = channel.close()
    }

    companion object {
        private val initialization = ReentrantLock()
    }
}
