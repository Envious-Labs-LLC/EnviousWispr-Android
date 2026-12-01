package com.envi.wispr.dictionary

import android.content.Context
import com.envi.wispr.models.ModelDescriptor
import com.envi.wispr.models.ModelManifest
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * #574 Play route D3/G2/I3: the open-file protection for every file the `:dictionary` engine reads (the three dictionary
 * descriptors, the S1 base, the EG-1 Micro base, and the private EG-1 Micro engine cache). An `fcntl` lock on one file
 * under `noBackupFilesDir`, honoured across the app's processes: the engine holds it SHARED from before it opens any of
 * those files until its native cleanup is done; every writer of them takes it EXCLUSIVE (after `ModelSwap.exclusive` has
 * revoked `:dictionary`) and defers when it cannot get it.
 *
 * In-process: one channel and one read-write lock (the [com.envi.wispr.debug.ProcessLogLock] lesson: a second
 * overlapping `FileChannel` lock in one process throws, and closing any descriptor on the file drops the process's lock).
 * Readers in one process share one shared file lock, taken by the first and released by the last.
 */
internal class DictionaryModelLock private constructor(file: File) {
    private val local = ReentrantReadWriteLock()
    private val channel by lazy {
        file.parentFile?.mkdirs()
        RandomAccessFile(file, "rw").channel
    }
    private val readerGate = Any()
    private var readers = 0
    private var sharedLock: FileLock? = null

    /** A held lease; [release] is idempotent. */
    inner class Lease internal constructor(private val exclusive: Boolean, private var lock: FileLock?) {
        private var released = false
        fun release() {
            if (released) return
            released = true
            if (exclusive) {
                runCatching { lock?.release() }
                local.writeLock().unlock()
            } else {
                synchronized(readerGate) {
                    readers--
                    if (readers == 0) { runCatching { sharedLock?.release() }; sharedLock = null }
                }
                local.readLock().unlock()
            }
        }
    }

    /** A shared lease, waiting up to [timeoutMs]; null when a writer holds the file. */
    fun shared(timeoutMs: Long): Lease? {
        if (!local.readLock().tryLock(timeoutMs, TimeUnit.MILLISECONDS)) return null
        val ok = synchronized(readerGate) {
            if (readers == 0) sharedLock = acquire(shared = true, timeoutMs)
            if (sharedLock != null) { readers++; true } else false
        }
        if (!ok) { local.readLock().unlock(); return null }
        return Lease(exclusive = false, lock = null)
    }

    /** An exclusive lease, waiting up to [timeoutMs] (0 = one try); null when any reader holds the file. */
    fun exclusive(timeoutMs: Long): Lease? {
        if (!local.writeLock().tryLock(timeoutMs, TimeUnit.MILLISECONDS)) return null
        val lock = acquire(shared = false, timeoutMs)
        if (lock == null) { local.writeLock().unlock(); return null }
        return Lease(exclusive = true, lock = lock)
    }

    /** Runs [mutation] under an exclusive lease, or returns null (nothing run) when the lock is held elsewhere. */
    fun <T> withExclusive(timeoutMs: Long, mutation: () -> T): T? {
        val lease = exclusive(timeoutMs) ?: return null
        try { return mutation() } finally { lease.release() }
    }

    private fun acquire(shared: Boolean, timeoutMs: Long): FileLock? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            val lock = try { channel.tryLock(0L, Long.MAX_VALUE, shared) } catch (_: OverlappingFileLockException) { null }
            if (lock != null) return lock
            if (System.nanoTime() >= deadline) return null
            Thread.sleep(RETRY_MS)
        }
    }

    companion object {
        private const val RETRY_MS = 5L
        @Volatile private var instance: DictionaryModelLock? = null

        fun of(context: Context): DictionaryModelLock = instance ?: synchronized(this) {
            instance ?: DictionaryModelLock(File(context.applicationContext.noBackupFilesDir, "locks/dictionary-models.lock"))
                .also { instance = it }
        }

        /** Models whose files the `:dictionary` engine opens; their writers must hold the exclusive lease. */
        fun covers(model: ModelDescriptor): Boolean =
            model in ModelManifest.DICTIONARY || model.id == ModelManifest.s1.id || model.id == ModelManifest.eg1Micro.id
    }
}
