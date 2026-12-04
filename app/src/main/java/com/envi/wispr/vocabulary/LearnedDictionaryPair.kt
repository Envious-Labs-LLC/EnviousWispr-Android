package com.envi.wispr.vocabulary

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/** A visible lesson retains both forms. A dismissed lesson retains its local comparison keys only. */
@Entity(
    tableName = "learned_dictionary_pairs",
    primaryKeys = ["heardKey", "replacementKey"],
    indices = [Index(value = ["revision"], unique = true)],
)
internal data class LearnedDictionaryPair(
    val heardKey: String,
    val replacementKey: String,
    val revision: String,
    val heard: String?,
    val replacement: String?,
)

@Dao
internal interface LearnedDictionaryPairDao {
    @Query("SELECT * FROM learned_dictionary_pairs WHERE heard IS NOT NULL ORDER BY replacement")
    fun observeActive(): Flow<List<LearnedDictionaryPair>>

    @Query("SELECT * FROM learned_dictionary_pairs WHERE heard IS NOT NULL")
    suspend fun active(): List<LearnedDictionaryPair>

    @Query("""
        SELECT EXISTS(SELECT 1 FROM learned_dictionary_pairs
        WHERE heardKey = :heardKey AND (replacementKey = :replacementKey OR heard IS NOT NULL))
    """)
    suspend fun blocks(heardKey: String, replacementKey: String): Boolean

    @Query("SELECT COUNT(*) FROM learned_dictionary_pairs")
    suspend fun count(): Int

    /** Dismissed lessons: fixes the user removed, never learned again until forgotten. */
    @Query("SELECT COUNT(*) FROM learned_dictionary_pairs WHERE heard IS NULL")
    fun observeDismissedCount(): Flow<Int>

    @Insert
    suspend fun insert(pair: LearnedDictionaryPair)

    @Query("UPDATE learned_dictionary_pairs SET heard = NULL, replacement = NULL WHERE revision = :revision AND heard IS NOT NULL")
    suspend fun dismiss(revision: String): Int

    @Query("DELETE FROM learned_dictionary_pairs WHERE heard IS NULL")
    suspend fun forgetDismissals()

    /** #594: an active pair is forgotten outright, so its heard spelling may be learned again. */
    @Query("DELETE FROM learned_dictionary_pairs WHERE revision IN (:revisions) AND heard IS NOT NULL")
    suspend fun forget(revisions: List<String>): Int
}
