package com.envi.wispr.dictionary

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.security.MessageDigest

/**
 * Pure-Kotlin port of macOS `WordTable.swift` (#5673) reading `words.bin` (6.88 MB).
 *
 * Little-endian binary layout:
 * - `u32 first[65537]` (`262,148` bytes; `first[0] == 0`, `first[65536] == count`, monotonic)
 * - `u32 key[count]` (sorted ascending unsigned 32-bit values within each bucket)
 * - `u8  step[count]` (`round(Zipf * 2)`, e.g. `15` for `"the"`, `0` when absent -> Zipf < 3.5)
 *
 * Lookup: `SHA-256(lowercaseWord.toByteArray(UTF_8))` -> bytes `[0..1]` big-endian bucket,
 * bytes `[2..5]` big-endian unsigned 32-bit key -> binary search in `[first[b], first[b+1])`.
 *
 * Thread safety: [ByteBuffer.getInt]/[ByteBuffer.get] with explicit absolute offsets are
 * stateless and thread-safe; [MessageDigest] is obtained per-thread via [ThreadLocal].
 */
internal class WordTable private constructor(
    private val buffer: ByteBuffer,
    private val count: Int,
) {
    internal class MalformedException(reason: String) : IllegalArgumentException("words.bin is malformed: $reason")

    /** Twice the Zipf frequency of a lowercase [word], or `0` if absent from the table. */
    fun steps(word: String): Int {
        val digest = checkNotNull(SHA256.get()).run {
            reset()
            digest(word.toByteArray(Charsets.UTF_8))
        }
        val bucket = ((digest[0].toInt() and 0xFF) shl 8) or (digest[1].toInt() and 0xFF)
        val key = ((digest[2].toLong() and 0xFFL) shl 24) or
            ((digest[3].toLong() and 0xFFL) shl 16) or
            ((digest[4].toLong() and 0xFFL) shl 8) or
            (digest[5].toLong() and 0xFFL)
        var low = buffer.getInt(bucket * 4)
        var high = buffer.getInt((bucket + 1) * 4)
        val stepsBase = HEADER_BYTES + count * 4
        while (low < high) {
            val mid = (low + high) ushr 1
            // CRITICAL: unsigned 32-bit comparison! Half of SHA-256 keys have bit 31 set.
            val found = buffer.getInt(HEADER_BYTES + mid * 4).toLong() and 0xFFFF_FFFFL
            when {
                found == key -> return buffer.get(stepsBase + mid).toInt() and 0xFF
                found < key -> low = mid + 1
                else -> high = mid
            }
        }
        return 0
    }

    companion object {
        private const val BUCKETS = 1 shl 16
        private const val HEADER_BYTES = (BUCKETS + 1) * 4
        private val SHA256 = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }

        /** Memory-maps [file] read-only so only touched pages consume resident RAM. */
        fun mapFile(file: File): WordTable {
            val mapped = RandomAccessFile(file, "r").use { raf ->
                val length = raf.length()
                if (length < HEADER_BYTES || length > Int.MAX_VALUE) {
                    throw MalformedException("file length out of range")
                }
                raf.channel.map(FileChannel.MapMode.READ_ONLY, 0L, length)
            }
            return fromBuffer(mapped)
        }

        /** Loads from an in-memory [bytes] array (for unit tests and validation). */
        fun fromBytes(bytes: ByteArray): WordTable = fromBuffer(ByteBuffer.wrap(bytes))

        private fun fromBuffer(raw: ByteBuffer): WordTable {
            val buf = raw.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val totalBytes = buf.capacity().toLong()
            if (totalBytes < HEADER_BYTES) throw MalformedException("header cut short")
            val countLong = buf.getInt(BUCKETS * 4).toLong() and 0xFFFF_FFFFL
            if (countLong > Int.MAX_VALUE || totalBytes != HEADER_BYTES.toLong() + countLong * 5L) {
                throw MalformedException("size does not match word count")
            }
            if ((buf.getInt(0).toLong() and 0xFFFF_FFFFL) != 0L) {
                throw MalformedException("first bucket must start at 0")
            }
            var previous = 0L
            for (bucket in 0..BUCKETS) {
                val start = buf.getInt(bucket * 4).toLong() and 0xFFFF_FFFFL
                if (start < previous || start > countLong) {
                    throw MalformedException("bucket table is not monotonic")
                }
                previous = start
            }
            return WordTable(buf, countLong.toInt())
        }
    }
}
