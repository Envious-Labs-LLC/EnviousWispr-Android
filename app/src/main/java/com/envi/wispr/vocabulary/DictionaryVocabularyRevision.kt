package com.envi.wispr.vocabulary

import com.envi.wispr.BuildConfig

/** Orders changes in Room against the optional final publication check without waiting for Room. */
internal object DictionaryVocabularyRevision {
    private val lock = Any()
    private var revision = 0L
    private var writes = 0

    fun invalidateAuthorization() = synchronized(lock) { revision++ }

    fun readable(): Long? = synchronized(lock) { revision.takeIf { writes == 0 } }

    fun <T> withCurrent(block: (Long?) -> T): T = synchronized(lock) {
        block(revision.takeIf { writes == 0 })
    }

    suspend fun <T> write(block: suspend () -> T): T {
        if (!BuildConfig.DICTIONARY_LEARNING_AVAILABLE) return block()
        synchronized(lock) {
            revision++
            writes++
        }
        return try {
            block()
        } finally {
            synchronized(lock) {
                revision++
                writes--
            }
        }
    }
}
