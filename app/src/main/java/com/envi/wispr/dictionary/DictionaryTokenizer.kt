package com.envi.wispr.dictionary

import java.io.Closeable
import java.io.File

/** Qualification bridge. A loaded tokenizer is owned by one handle until close. */
internal class DictionaryTokenizer(file: File) : Closeable {
    private var handle = openNative(file.absolutePath.toCharArray()).also {
        check(it != 0L) { "Dictionary tokenizer rejected" }
    }

    @Synchronized
    fun encode(original: String, replacement: String, context: String): IntArray {
        check(handle != 0L) { "Dictionary tokenizer already closed" }
        val values = checkNotNull(encodeNative(handle, original.toCharArray(), replacement.toCharArray(), context.toCharArray())) {
            "Dictionary text encoding failed"
        }
        check(values.size == PACKED_SIZE) { "Unexpected Dictionary input size" }
        return values
    }

    @Synchronized
    override fun close() {
        if (handle != 0L) {
            closeNative(handle)
            handle = 0L
        }
    }

    private external fun openNative(path: CharArray): Long
    private external fun encodeNative(
        handle: Long, original: CharArray, replacement: CharArray, context: CharArray,
    ): IntArray?
    private external fun closeNative(handle: Long)

    companion object {
        const val SEQUENCE_LENGTH = 128
        const val PACKED_SIZE = SEQUENCE_LENGTH * 2

        init {
            System.loadLibrary("wispr_dictionary_tokenizer")
        }
    }
}
