package com.envi.wispr.recovery

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Real-filesystem, real-AES-GCM JVM implementation of [RecoveryStoreBackend] for exercising
 * [RecoveryStoreCore] without mocks or production test-seam constructors.
 */
internal class JvmRecoveryStoreBackend(parentDir: File) : RecoveryStoreBackend {
    val root = File(parentDir, "protected-recovery.v1")
    private val ledgerFile = File(root, "ledger.v1")
    private val pendingLedgerFile = File(root, "ledger.v1.pending")
    private val quarantineFile = File(root, "allocation-blocked.v1")

    private val lockMonitor = Any()
    private val initializationLock = ReentrantLock()
    private val metadataSemaphore = Semaphore(1)
    private val keys = ConcurrentHashMap<String, SecretKey>()
    private val claimState = HashMap<RecoveryLockName, Boolean>()

    @Volatile var peerHeldLocks: Set<RecoveryLockName> = emptySet()
    @Volatile var poisonedEverObserved = false
    @Volatile var throwOnGetKey: Exception? = null
    @Volatile var failDeleteKey = false
    @Volatile var failReadLedger: RecoveryStoreFailure? = null
    @Volatile var failRemoveRecordFiles = false
    @Volatile var failVerifyLayout = false
    @Volatile var onObserveAliases: (() -> Unit)? = null
    @Volatile var onWriteLedger: ((RecoveryLedger) -> Unit)? = null

    fun contextFile(slot: Int): File = File(root, "slot-$slot.context")
    fun audioFile(slot: Int): File = File(root, "slot-$slot.audio")
    fun hasKey(alias: String): Boolean = keys.containsKey(alias)
    fun putKey(alias: String, key: SecretKey) { keys[alias] = key }
    fun dropKey(alias: String) { keys.remove(alias) }
    fun currentKeys(): Set<String> = keys.keys.toSet()

    fun writeRawLedger(value: RecoveryLedger) {
        if (!root.exists()) root.mkdirs()
        RecoveryLockName.entries.forEach { File(root, it.fileName).createNewFile() }
        ledgerFile.writeBytes(RecoveryLedgerCodec.encode(value))
    }

    fun deleteLedgerFile() { ledgerFile.delete() }

    fun createIncompleteRoot(withDataFiles: Boolean) {
        root.mkdirs()
        RecoveryLockName.entries.forEach { File(root, it.fileName).createNewFile() }
        if (withDataFiles) contextFile(0).writeBytes(byteArrayOf(1, 2, 3))
    }

    fun generateAesKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    override fun createRootIfAbsent(): Boolean {
        if (root.exists()) {
            if (!root.isDirectory) throw RecoveryStoreException(RecoveryStoreFailure.IO_UNAVAILABLE)
            return false
        }
        if (!root.mkdirs()) throw RecoveryStoreException(RecoveryStoreFailure.IO_UNAVAILABLE)
        return true
    }

    override fun createInitialLockFiles() {
        RecoveryLockName.entries.forEach { name ->
            val file = File(root, name.fileName)
            if (!file.createNewFile()) throw RecoveryStoreException(RecoveryStoreFailure.IO_UNAVAILABLE)
        }
    }

    override fun hasRoot(): Boolean {
        if (!root.exists()) return false
        if (!root.isDirectory) throw RecoveryStoreException(RecoveryStoreFailure.IO_UNAVAILABLE)
        return true
    }

    override fun hasLedger(): Boolean = ledgerFile.exists()

    override fun hasAnyDataFiles(): Boolean {
        val allowedInitial = RecoveryLockName.entries.map { it.fileName }.toSet() +
            listOf("ledger.v1.pending", "allocation-blocked.v1")
        val names = root.list() ?: throw RecoveryStoreException(RecoveryStoreFailure.IO_UNAVAILABLE)
        return names.any { it !in allowedInitial }
    }

    override fun isQuarantined(): Boolean = quarantineFile.exists()

    override fun quarantineAllocation() {
        if (!root.exists()) throw RecoveryStoreException(RecoveryStoreFailure.IO_UNAVAILABLE)
        if (!quarantineFile.exists() && !quarantineFile.createNewFile()) {
            throw RecoveryStoreException(RecoveryStoreFailure.IO_UNAVAILABLE)
        }
    }

    override fun readLedger(): RecoveryLedger {
        failReadLedger?.let { throw RecoveryStoreException(it) }
        if (!ledgerFile.exists()) throw RecoveryStoreException(RecoveryStoreFailure.OWNERSHIP_UNCERTAIN)
        return RecoveryLedgerCodec.decode(ledgerFile.readBytes())
    }

    override fun writeLedger(value: RecoveryLedger) {
        onWriteLedger?.invoke(value)
        val bytes = RecoveryLedgerCodec.encode(value)
        pendingLedgerFile.writeBytes(bytes)
        if (!pendingLedgerFile.renameTo(ledgerFile)) {
            ledgerFile.writeBytes(bytes)
            pendingLedgerFile.delete()
        }
    }

    override fun verifyAllocatorLayout(value: RecoveryLedger) {
        if (failVerifyLayout) throw RecoveryStoreException(RecoveryStoreFailure.IO_UNAVAILABLE)
        val allowed = RecoveryLockName.entries.map { it.fileName }.toMutableSet()
        allowed.addAll(listOf("ledger.v1", "ledger.v1.pending", "allocation-blocked.v1"))
        repeat(RecoveryLedger.SLOT_COUNT) { slot ->
            allowed.addAll(listOf("slot-$slot.context", "slot-$slot.context.pending", "slot-$slot.audio"))
            if (value.slots[slot] == null && hasRecordFiles(slot)) {
                throw RecoveryStoreException(RecoveryStoreFailure.IO_UNAVAILABLE)
            }
        }
        val names = root.list() ?: throw RecoveryStoreException(RecoveryStoreFailure.IO_UNAVAILABLE)
        if (names.any { it !in allowed }) throw RecoveryStoreException(RecoveryStoreFailure.IO_UNAVAILABLE)
    }

    override fun hasRecordFiles(slot: Int): Boolean {
        val names = listOf("context", "context.pending", "audio")
        return names.any { File(root, "slot-$slot.$it").exists() }
    }

    override fun readContext(slot: Int): ByteArray {
        val file = contextFile(slot)
        if (!file.exists()) throw RecoveryStoreException(RecoveryStoreFailure.MALFORMED)
        if (!file.isFile) throw RecoveryStoreException(RecoveryStoreFailure.IO_UNAVAILABLE)
        val size = file.length()
        if (size !in RecoveryFrameLimits.OVERHEAD_BYTES.toLong()..RecoveryFrameLimits.MAX_FRAME_BYTES.toLong()) {
            throw RecoveryStoreException(RecoveryStoreFailure.MALFORMED)
        }
        return file.readBytes()
    }

    override fun writeContext(slot: Int, frame: ByteArray) {
        if (!root.exists()) root.mkdirs()
        if (frame.size !in RecoveryFrameLimits.OVERHEAD_BYTES..RecoveryFrameLimits.MAX_FRAME_BYTES) {
            throw RecoveryStoreException(RecoveryStoreFailure.IO_UNAVAILABLE)
        }
        val pending = File(root, "slot-$slot.context.pending")
        pending.writeBytes(frame)
        val target = contextFile(slot)
        if (!pending.renameTo(target)) {
            target.writeBytes(frame)
            pending.delete()
        }
    }

    override fun createAudio(slot: Int): RecoveryAudioChannel {
        val file = audioFile(slot)
        if (!file.createNewFile()) throw RecoveryStoreException(RecoveryStoreFailure.IO_UNAVAILABLE)
        val out = ByteArrayOutputStream()
        return object : RecoveryAudioChannel {
            private var closed = false
            override fun writeFrame(frame: ByteArray) {
                if (closed) throw RecoveryStoreException(RecoveryStoreFailure.IO_UNAVAILABLE)
                out.write(frame)
                file.writeBytes(out.toByteArray())
            }

            override fun close() {
                if (!closed) {
                    closed = true
                    file.writeBytes(out.toByteArray())
                }
            }
        }
    }

    override fun openAudioInput(slot: Int): RecoveryAudioInput {
        val file = audioFile(slot)
        if (!file.exists()) throw RecoveryStoreException(RecoveryStoreFailure.IO_UNAVAILABLE)
        return RecoveryAudioInput(FileInputStream(file), file.length())
    }

    override fun removeRecordFiles(slot: Int) {
        if (failRemoveRecordFiles) throw RecoveryStoreException(RecoveryStoreFailure.IO_UNAVAILABLE)
        listOf("context", "context.pending", "audio").forEach { suffix ->
            val file = File(root, "slot-$slot.$suffix")
            if (file.exists() && !file.delete()) throw RecoveryStoreException(RecoveryStoreFailure.IO_UNAVAILABLE)
        }
    }

    override fun tryAcquireClaim(name: RecoveryLockName): RecoveryClaimHandleResult = acquire(name, settle = false)

    override fun acquireMetadataForSettlement(): RecoveryClaimHandleResult = acquire(RecoveryLockName.STORE, settle = true)

    private fun acquire(name: RecoveryLockName, settle: Boolean): RecoveryClaimHandleResult {
        val isStore = name == RecoveryLockName.STORE
        if (isStore) {
            if (settle) {
                try { metadataSemaphore.acquire() } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return RecoveryClaimHandleResult.Unavailable(RecoveryStoreFailure.IO_UNAVAILABLE)
                }
            } else if (!metadataSemaphore.tryAcquire()) {
                return RecoveryClaimHandleResult.Busy
            }
        }
        val result = synchronized(lockMonitor) {
            if (name in peerHeldLocks) {
                RecoveryClaimHandleResult.Busy
            } else {
                val existingPoisoned = claimState[name]
                if (existingPoisoned == true) {
                    RecoveryClaimHandleResult.Unavailable(RecoveryStoreFailure.OWNERSHIP_UNCERTAIN)
                } else if (existingPoisoned == false) {
                    RecoveryClaimHandleResult.Busy
                } else {
                    claimState[name] = false
                    RecoveryClaimHandleResult.Acquired(JvmClaimHandle(name, isStore))
                }
            }
        }
        if (isStore && result !is RecoveryClaimHandleResult.Acquired) {
            metadataSemaphore.release()
        }
        return result
    }

    override fun getKey(alias: String): SecretKey? {
        throwOnGetKey?.let { throw it }
        return keys[alias]
    }

    override fun prepareKeyGeneration(alias: String): () -> SecretKey {
        val key = generateAesKey()
        return {
            keys[alias] = key
            key
        }
    }

    override fun deleteKey(alias: String) {
        if (failDeleteKey) throw IllegalStateException("keystore delete unavailable")
        keys.remove(alias)
    }

    override fun observeRecoveryAliases(): RecoveryKeyAliases.Observation {
        onObserveAliases?.invoke()
        return RecoveryKeyAliases.observe(Collections.enumeration(keys.keys.toList()))
    }

    override fun tryLockInitialization(): Boolean = initializationLock.tryLock()

    override fun unlockInitialization() = initializationLock.unlock()

    private inner class JvmClaimHandle(
        private val name: RecoveryLockName,
        private val isStore: Boolean,
    ) : RecoveryClaimHandle {
        private var released: RecoveryClaimRelease? = null

        override fun poisonOnWorker() {
            synchronized(lockMonitor) {
                if (released == null && claimState.containsKey(name)) {
                    claimState[name] = true
                    poisonedEverObserved = true
                }
            }
        }

        override fun matches(name: RecoveryLockName): Boolean = synchronized(lockMonitor) {
            this.name == name && released == null && claimState[name] == false
        }

        override fun release(): RecoveryClaimRelease = synchronized(lockMonitor) {
            released?.let { return@synchronized it }
            val outcome = if (claimState[name] == true) {
                RecoveryClaimRelease.UNCERTAIN
            } else {
                claimState.remove(name)
                RecoveryClaimRelease.RELEASED
            }
            released = outcome
            if (isStore) metadataSemaphore.release()
            outcome
        }
    }
}
