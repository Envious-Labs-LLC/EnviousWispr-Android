package com.envi.wispr.casing

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * One language's word list: every lowercase form its open dictionary accepts, as an exact word graph.
 * `scripts/build-casing-assets.py` writes the file and documents its layout.
 *
 * It reads straight from [data], which on the phone is a memory-mapped asset, so a lookup touches a few
 * pages and nothing is parsed or held on the heap.
 */
internal class WordGraph private constructor(
    private val data: ByteBuffer,
    private val letters: String,
    private val arcsAt: Int,
    private val root: Int,
) {
    /** What the dictionary says about a lowercase word, in the order the file numbers them. */
    enum class Entry {
        ABSENT,
        WORD,

        /** Listed with a capital as well: mark and Mark, will and Will. */
        ALSO_A_NAME,

        /** Only ever a part of a joined word: the "aren" of "aren't". */
        PIECE,
    }

    fun find(word: String): Entry {
        var arc = root
        var end = 0
        for (letter in word) {
            val label = letters.binarySearch(letter)
            if (label < 0 || arc == 0) return Entry.ABSENT
            var bits = arcAt(arc)
            while (bits and LETTER != label) {
                if (bits < 0) return Entry.ABSENT // the top bit marks a node's last arc
                bits = arcAt(++arc)
            }
            end = bits ushr END_SHIFT and END
            arc = bits ushr NEXT_SHIFT and NEXT
        }
        return Entry.entries[end]
    }

    private fun arcAt(index: Int): Int = data.getInt(arcsAt + index * Int.SIZE_BYTES)

    private fun String.binarySearch(letter: Char): Int {
        var low = 0
        var high = length - 1
        while (low <= high) {
            val middle = (low + high) / 2
            when {
                this[middle] < letter -> low = middle + 1
                this[middle] > letter -> high = middle - 1
                else -> return middle
            }
        }
        return -1
    }

    companion object {
        private const val MAGIC = 0x31475745 // "EWG1"
        private const val HEADER_BYTES = 16
        private const val LETTER = 0xFF
        private const val NEXT_SHIFT = 8
        private const val NEXT = 0x1FFFFF
        private const val END_SHIFT = 29
        private const val END = 0x3

        /** Throws [IllegalArgumentException] when the bytes are not a whole word graph. */
        fun open(bytes: ByteBuffer): WordGraph {
            val data = bytes.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            require(data.limit() > HEADER_BYTES && data.getInt(0) == MAGIC) { "not a word graph" }
            val letterCount = data.getInt(4)
            val arcCount = data.getInt(8)
            val root = data.getInt(12)
            require(letterCount in 1..LETTER + 1 && arcCount in 1..NEXT + 1 && root in 0 until arcCount) { "bad header" }
            val lettersEnd = HEADER_BYTES + letterCount * Char.SIZE_BYTES
            val arcsAt = (lettersEnd + Int.SIZE_BYTES - 1) / Int.SIZE_BYTES * Int.SIZE_BYTES
            require(data.limit() == arcsAt + arcCount * Int.SIZE_BYTES) { "wrong length" }
            val letters = String(CharArray(letterCount) { data.getChar(HEADER_BYTES + it * Char.SIZE_BYTES) })
            return WordGraph(data, letters, arcsAt, root)
        }
    }
}
