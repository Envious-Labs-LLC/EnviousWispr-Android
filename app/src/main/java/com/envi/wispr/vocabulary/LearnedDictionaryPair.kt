package com.envi.wispr.vocabulary

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * A visible lesson retains both forms. A dismissed (blocked) lesson has [heard] NULL, which is what marks it blocked
 * everywhere, and keeps its comparison keys. Since the Dictionary settings page lists blocked fixes, a dismissal also
 * keeps the fix's words for that list only, encoded in [replacement] by [blockedLabel]; nothing else reads [replacement]
 * on a blocked row. Blocks saved before that keep NULL there and are counted, not named. No schema change: the tester
 * and main lines number this database differently, and an older build still reads such a row as blocked.
 */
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
    @Query("SELECT * FROM learned_dictionary_pairs WHERE heard IS NULL")
    fun observeDismissed(): Flow<List<LearnedDictionaryPair>>

    @Insert
    suspend fun insert(pair: LearnedDictionaryPair)

    /** Blocks one active lesson, keeping its words for the blocked list (see [blockedLabel]; SQLite reads the old row on the right). */
    @Query(
        "UPDATE learned_dictionary_pairs SET replacement = replacement || char(31) || heard, heard = NULL " +
            "WHERE revision = :revision AND heard IS NOT NULL",
    )
    suspend fun dismiss(revision: String): Int

    /** Unblocks one fix, so it may be learned again. */
    @Query("DELETE FROM learned_dictionary_pairs WHERE revision = :revision AND heard IS NULL")
    suspend fun forgetDismissal(revision: String): Int

    @Query("DELETE FROM learned_dictionary_pairs WHERE heard IS NULL")
    suspend fun forgetDismissals()

    /** #594: an active pair is forgotten outright, so its heard spelling may be learned again. */
    @Query("DELETE FROM learned_dictionary_pairs WHERE revision IN (:revisions) AND heard IS NOT NULL")
    suspend fun forget(revisions: List<String>): Int
}

/** One blocked fix as the Dictionary settings page shows it; [heard] and [replacement] are null for a block saved before words were kept. */
internal data class BlockedLearnedFix(val revision: String, val heard: String?, val replacement: String?)

/** Separator between the replacement and heard words of a blocked row's label: SQLite `char(31)`, the unit separator. */
private const val BLOCKED_LABEL_SEPARATOR = '\u001F'

/** Reads a blocked row's label written by [LearnedDictionaryPairDao.dismiss]: `replacement + char(31) + heard`. */
internal fun blockedLabel(pair: LearnedDictionaryPair): BlockedLearnedFix {
    val label = pair.replacement?.takeIf { pair.heard == null }
    val cut = label?.lastIndexOf(BLOCKED_LABEL_SEPARATOR) ?: -1
    if (label == null || cut <= 0 || cut == label.lastIndex) return BlockedLearnedFix(pair.revision, null, null)
    return BlockedLearnedFix(pair.revision, label.substring(cut + 1), label.substring(0, cut))
}

/** Named blocks first, alphabetically by word then heard form; unnamed ones last. */
internal fun blockedLearnedFixes(pairs: List<LearnedDictionaryPair>): List<BlockedLearnedFix> =
    pairs.filter { it.heard == null }.map(::blockedLabel).sortedWith(
        compareBy<BlockedLearnedFix> { it.replacement == null }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.replacement.orEmpty() }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.heard.orEmpty() }
            .thenBy { it.revision },
    )
