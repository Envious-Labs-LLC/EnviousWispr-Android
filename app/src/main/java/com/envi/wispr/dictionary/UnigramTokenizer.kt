package com.envi.wispr.dictionary

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.BreakIterator
import java.util.Locale

/**
 * Pure-Kotlin port of macOS `UnigramTokenizer.swift` (#5673) for `multilingual-e5-small`'s
 * pruned 49,152-piece Unigram vocabulary stored in `EWUNIG01` (`pieces.unigram`).
 *
 * Pipeline: literal added-token splitting -> precompiled SentencePiece double-array trie
 * normalizer (per extended grapheme cluster if UTF-8 length < 6, else per Unicode scalar;
 * shortest matching prefix wins) -> split on spaces (`splitsOnlyAtSpaces = true`, appending
 * lone `▁` when normalized segment ends with `' '`) or Unicode whitespace -> prepend `▁` ->
 * Viterbi Unigram DP (ties go to earlier-found path; uncovered scalar gets `unknownScore`,
 * consecutive `<unk>` fused).
 */
internal class UnigramTokenizer private constructor(
    private val trie: IntArray,
    private val pool: ByteArray,
    private val starts: IntArray,
    private val pieceIds: IntArray,
    private val scores: DoubleArray,
    private val blob: ByteArray,
    private val maxScalars: Int,
    private val unknownId: Int,
    private val beginId: Int,
    private val endId: Int,
    private val unknownScore: Double,
    private val added: List<AddedToken>,
) {
    internal class MalformedException(reason: String) : IllegalArgumentException("pieces.unigram is malformed: $reason")

    private class AddedToken(val id: Int, val bytes: ByteArray)

    /** Piece IDs wrapped with `<s>` and `</s>`. */
    fun encode(text: String): IntArray {
        val body = encodePieces(text, splitsOnlyAtSpaces = false)
        return IntArray(body.size + 2).also { out ->
            out[0] = beginId
            body.copyInto(out, destinationOffset = 1)
            out[body.size + 1] = endId
        }
    }

    /**
     * Piece IDs without `<s>` / `</s>`. For `dj-1` (`pieces.unigram`), pass
     * `splitsOnlyAtSpaces = true`: a segment whose normalized text ends in `' '`
     * emits one trailing lone `"▁"` piece.
     */
    fun encodePieces(text: String, splitsOnlyAtSpaces: Boolean = false): IntArray {
        val ids = IntList(64)
        val bytes = text.toByteArray(Charsets.UTF_8)
        var segmentStart = 0
        var index = 0
        while (index < bytes.size) {
            if (bytes[index] == '<'.code.toByte()) {
                val token = literalAt(index, bytes)
                if (token != null) {
                    appendSegment(bytes, segmentStart, index, splitsOnlyAtSpaces, ids)
                    ids.add(token.id)
                    index += token.bytes.size
                    segmentStart = index
                    continue
                }
            }
            index++
        }
        appendSegment(bytes, segmentStart, bytes.size, splitsOnlyAtSpaces, ids)
        return ids.toArray()
    }

    /** Natural-log probability score of piece [id]. */
    fun score(id: Int): Double = scores[id]

    /** Precompiled SentencePiece normalizer (visible `internal` for unit tests). */
    internal fun normalize(text: String): String {
        val out = ByteArrayOutputStream(text.length * 2)
        // Use java.text.BreakIterator (NOT android.icu.text.BreakIterator) so Robolectric-free
        // JVM tests under `unitTests.isReturnDefaultValues = true` execute real grapheme rules.
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(text)
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            val cluster = text.substring(start, end)
            val clusterBytes = cluster.toByteArray(Charsets.UTF_8)
            var matchedWhole = false
            if (clusterBytes.size < 6) {
                val range = transform(clusterBytes)
                if (range >= 0L) {
                    val from = (range ushr 32).toInt()
                    val to = range.toInt()
                    out.write(pool, from, to - from)
                    matchedWhole = true
                }
            }
            if (!matchedWhole) {
                var i = 0
                while (i < cluster.length) {
                    val cp = cluster.codePointAt(i)
                    i += Character.charCount(cp)
                    val scalarBytes = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)
                    val range = transform(scalarBytes)
                    if (range >= 0L) {
                        val from = (range ushr 32).toInt()
                        val to = range.toInt()
                        out.write(pool, from, to - from)
                    } else {
                        out.write(scalarBytes)
                    }
                }
            }
            start = end
            end = iterator.next()
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun literalAt(index: Int, bytes: ByteArray): AddedToken? {
        for (token in added) {
            val len = token.bytes.size
            if (index + len <= bytes.size) {
                var match = true
                for (k in 0 until len) {
                    if (bytes[index + k] != token.bytes[k]) {
                        match = false
                        break
                    }
                }
                if (match) return token
            }
        }
        return null
    }

    private fun appendSegment(
        bytes: ByteArray,
        from: Int,
        to: Int,
        splitsOnlyAtSpaces: Boolean,
        ids: IntList,
    ) {
        if (from >= to) return
        val normalized = normalize(String(bytes, from, to - from, Charsets.UTF_8))
        val cps = normalized.codePoints().toArray()
        val word = StringBuilder()
        for (cp in cps) {
            val isSplit = if (splitsOnlyAtSpaces) cp == ' '.code else PythonText.isSpace(cp)
            if (isSplit) {
                flush(word, ids)
            } else {
                word.appendCodePoint(cp)
            }
        }
        flush(word, ids)
        if (splitsOnlyAtSpaces && cps.isNotEmpty() && cps[cps.lastIndex] == ' '.code) {
            segment("\u2581", ids)
        }
    }

    private fun flush(word: StringBuilder, ids: IntList) {
        if (word.isEmpty()) return
        segment("\u2581$word", ids)
        word.setLength(0)
    }

    /**
     * Packs `[from, to)` inside [pool] into a non-negative `Long` (`(from << 32) | to`), or
     * `-1L` when unmapped (safely handles empty replacements even when `from == 0 && to == 0`).
     */
    private fun transform(key: ByteArray): Long {
        val value = firstPrefixValue(key)
        if (value < 0 || value >= pool.size) return -1L
        var end = value
        while (end < pool.size && pool[end] != 0.toByte()) end++
        if (end >= pool.size) return -1L
        return (value.toLong() shl 32) or (end.toLong() and 0xFFFF_FFFFL)
    }

    /**
     * Value of the shortest key in the double-array trie that is a prefix of [key], or `-1`.
     * CRITICAL: `trie` units have bit 31 set (`max = 0x8000ebda`), so MUST use `ushr`, never `shr`.
     */
    private fun firstPrefixValue(key: ByteArray): Int {
        var node = 0
        var unit = trie[node]
        node = node xor offset(unit)
        for (b in key) {
            val ub = b.toInt() and 0xFF
            if (ub == 0) break
            node = node xor ub
            if (node < 0 || node >= trie.size) return -1
            unit = trie[node]
            if ((unit and 0x8000_00FF.toInt()) != ub) return -1
            node = node xor offset(unit)
            if (((unit ushr 8) and 1) == 1) {
                if (node < 0 || node >= trie.size) return -1
                return trie[node] and 0x7FFF_FFFF
            }
        }
        return -1
    }

    private fun offset(unit: Int): Int = (unit ushr 10) shl ((unit and 0x200) ushr 6)

    private fun segment(word: String, outIds: IntList) {
        val scalars = word.codePoints().toArray()
        val count = scalars.size
        val byteStream = ByteArrayOutputStream(count * 3)
        val offsets = IntArray(count + 1)
        for (i in 0 until count) {
            val sb = String(Character.toChars(scalars[i])).toByteArray(Charsets.UTF_8)
            byteStream.write(sb)
            offsets[i + 1] = byteStream.size()
        }
        val bytes = byteStream.toByteArray()
        val bestScore = DoubleArray(count + 1) { -Double.MAX_VALUE }
        val bestId = IntArray(count + 1) { -1 }
        val bestStart = IntArray(count + 1) { -1 }
        bestScore[0] = 0.0
        for (start in 0 until count) {
            val here = bestScore[start]
            var hasSingle = false
            val maxLen = minOf(maxScalars, count - start)
            for (length in 1..maxLen) {
                val id = pieceId(bytes, offsets[start], offsets[start + length])
                if (id < 0) continue
                val sc = here + scores[id]
                if (sc > bestScore[start + length]) {
                    bestScore[start + length] = sc
                    bestId[start + length] = id
                    bestStart[start + length] = start
                }
                if (length == 1) hasSingle = true
            }
            if (!hasSingle) {
                val sc = here + unknownScore
                if (sc > bestScore[start + 1]) {
                    bestScore[start + 1] = sc
                    bestId[start + 1] = unknownId
                    bestStart[start + 1] = start
                }
            }
        }
        val rev = IntList(count)
        var end = count
        while (end > 0) {
            rev.add(bestId[end])
            end = bestStart[end]
        }
        var prev = Int.MIN_VALUE
        for (i in rev.size - 1 downTo 0) {
            val id = rev[i]
            if (id == unknownId && prev == unknownId) continue
            outIds.add(id)
            prev = id
        }
    }

    private fun pieceId(key: ByteArray, from: Int, to: Int): Int {
        var low = 0
        var high = starts.size - 1
        while (low < high) {
            val mid = (low + high) ushr 1
            val cmp = compare(starts[mid], starts[mid + 1], key, from, to)
            when {
                cmp == 0 -> return pieceIds[mid]
                cmp < 0 -> low = mid + 1
                else -> high = mid
            }
        }
        return -1
    }

    private fun compare(start: Int, end: Int, key: ByteArray, from: Int, to: Int): Int {
        val lenA = end - start
        val lenB = to - from
        val shared = minOf(lenA, lenB)
        for (p in 0 until shared) {
            val a = blob[start + p].toInt() and 0xFF
            val b = key[from + p].toInt() and 0xFF
            if (a != b) return if (a < b) -1 else 1
        }
        return lenA - lenB
    }

    private class IntList(initialCapacity: Int) {
        private var data = IntArray(initialCapacity.coerceAtLeast(8))
        var size: Int = 0
            private set

        fun add(value: Int) {
            if (size == data.size) data = data.copyOf(data.size * 2)
            data[size++] = value
        }

        operator fun get(index: Int): Int = data[index]
        fun toArray(): IntArray = data.copyOf(size)
    }

    companion object {
        private val MAGIC = "EWUNIG01".toByteArray(Charsets.US_ASCII)
        private const val UNKNOWN_PENALTY = 10.0

        fun fromFile(file: File): UnigramTokenizer = fromBytes(file.readBytes())

        fun fromBytes(data: ByteArray): UnigramTokenizer {
            if (data.size < 48) throw MalformedException("header is cut short")
            for (i in MAGIC.indices) {
                if (data[i] != MAGIC[i]) throw MalformedException("not a pieces.unigram file")
            }
            val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            bb.position(8)
            val count = bb.getInt()
            val unknown = bb.getInt()
            val longest = bb.getInt()
            val begin = bb.getInt()
            val end = bb.getInt()
            val flags = bb.getInt()
            val addedCount = bb.getInt()
            val trieBytes = bb.getInt()
            val poolBytes = bb.getInt()
            val blobBytes = bb.getInt()
            if (count <= 1 || unknown !in 0 until count || begin !in 0 until count || end !in 0 until count ||
                longest < 1 || addedCount < 0 || trieBytes < 8 || trieBytes % 4 != 0 || poolBytes < 0 || blobBytes < 0
            ) {
                throw MalformedException("header values are not plausible")
            }
            if (addedCount.toLong() * 8L > bb.remaining().toLong()) {
                throw MalformedException("added tokens are cut short")
            }
            val added = ArrayList<AddedToken>(addedCount)
            for (i in 0 until addedCount) {
                if (bb.remaining() < 8) throw MalformedException("added tokens are cut short")
                val id = bb.getInt()
                val len = bb.getInt()
                if (id !in 0 until count || len <= 0 || bb.remaining() < len) {
                    throw MalformedException("added tokens are invalid or cut short")
                }
                val tokBytes = ByteArray(len)
                bb.get(tokBytes)
                added.add(AddedToken(id, tokBytes))
            }
            if (bb.remaining().toLong() < trieBytes.toLong() + poolBytes.toLong()) {
                throw MalformedException("normalizer table is cut short")
            }
            val trie = IntArray(trieBytes / 4) { bb.getInt() }
            val pool = ByteArray(poolBytes).also { bb.get(it) }
            val indexBytes = (count.toLong() + 1L) * 4L + count.toLong() * 4L
            if (bb.remaining().toLong() < indexBytes) throw MalformedException("piece index is cut short")
            val starts = IntArray(count + 1) { bb.getInt() }
            val pieceIds = IntArray(count) { bb.getInt() }
            val scoreBytes = count.toLong() * if ((flags and 1) == 1) 4L else 8L
            if (bb.remaining().toLong() != scoreBytes + blobBytes.toLong()) {
                throw MalformedException("sizes do not add up to the file")
            }
            val scores = if ((flags and 1) == 1) {
                DoubleArray(count) { bb.getFloat().toDouble() }
            } else {
                DoubleArray(count) { bb.getDouble() }
            }
            val blob = ByteArray(blobBytes).also { bb.get(it) }
            if (starts[0] != 0 || starts[count] != blobBytes) {
                throw MalformedException("piece index bounds are inconsistent")
            }
            var minScore = Double.POSITIVE_INFINITY
            for (i in 0 until count) {
                if (starts[i] >= starts[i + 1]) throw MalformedException("piece starts are not strictly increasing")
                if (pieceIds[i] !in 0 until count) throw MalformedException("piece id out of range")
                if (scores[i] < minScore) minScore = scores[i]
            }
            return UnigramTokenizer(
                trie = trie,
                pool = pool,
                starts = starts,
                pieceIds = pieceIds,
                scores = scores,
                blob = blob,
                maxScalars = longest,
                unknownId = unknown,
                beginId = begin,
                endId = end,
                unknownScore = minScore - UNKNOWN_PENALTY,
                added = added,
            )
        }
    }
}
