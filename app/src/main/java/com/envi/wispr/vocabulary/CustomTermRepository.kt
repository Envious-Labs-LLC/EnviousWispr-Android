package com.envi.wispr.vocabulary

import android.content.Context
import android.content.SharedPreferences
import com.envi.wispr.debug.DebugLogger
import androidx.room.withTransaction
import com.envi.wispr.history.EnviousWisprDatabase
import com.envi.wispr.settings.CustomWordsStore
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

internal class DuplicateCustomTermException(spelling: String) : IllegalArgumentException("A custom term already exists for '$spelling'")

internal data class CustomTermImportResult(val added: Int, val updated: Int, val skipped: Int, val rejected: Int)

/** Transaction boundary for structured vocabulary mutations and legacy import. */
internal class CustomTermRepository(private val database: EnviousWisprDatabase) {
    constructor(context: Context) : this(EnviousWisprDatabase.get(context))

    private val dao: CustomTermDao = database.customTermDao()

    fun observeLearned(): Flow<List<LearnedDictionaryPair>> = database.learnedDictionaryPairDao().observeActive()

    suspend fun learnedUseInventory(): LearnedUseInventory? {
        val revision = DictionaryVocabularyRevision.readable() ?: return null
        val pairs = database.learnedDictionaryPairDao().active()
        if (pairs.isEmpty()) return null
        val terms = vocabularyTerms()
        return LearnedUseInventory(revision, pairs, StructuredTermRestorer.compile(terms), learnedExactForms(terms))
            .takeIf { DictionaryVocabularyRevision.readable() == revision }
    }

    /** The caller has already claimed a judged edit. The write competes with current manual terms. */
    suspend fun saveLearned(heard: String, replacement: String, takeId: String? = null): LearnedDictionaryPair? {
        // Each refusal names its check (no words) with the take, so a tester can tell why an approved fix was not saved.
        fun refuse(check: String): LearnedDictionaryPair? = null.also { DebugLogger.log(LEARN_TAG, "Save refused: check=$check", takeId) }
        val original = heard.trim()
        val typed = replacement.trim()
        if (original.length !in 1..MAX_STRING_LENGTH || typed.length !in 1..MAX_STRING_LENGTH) return refuse("length_out_of_range")
        val originalForm = normalizedLearnedForm(original)
        if (originalForm.isBlank() || normalizedLearnedForm(typed).isBlank()) return refuse("blank_normalized_form")
        val learned = database.learnedDictionaryPairDao()
        return withVocabularyWrite {
            // A pair an earlier build saved that My Words now rewrites never blocks relearning its heard spelling.
            forgetBrokenLearnedPairs(emptySet())
            val existing = vocabularyTerms()
            val corrected = learnedReplacementSpelling(typed, existing)
            val correctedForm = normalizedLearnedForm(corrected)
            if (originalForm == correctedForm) return@withVocabularyWrite refuse("same_normalized_form")
            val heardKey = learnedKey(originalForm)
            val replacementKey = learnedKey(correctedForm)
            if (learned.blocks(heardKey, replacementKey)) return@withVocabularyWrite refuse("heard_already_learned_or_pair_recorded")
            if (learned.count() >= MAX_TERMS) return@withVocabularyWrite refuse("learned_list_full")
            learnedSaveRefusal(original, corrected, existing)?.let { return@withVocabularyWrite refuse(it) }
            LearnedDictionaryPair(heardKey, replacementKey, UUID.randomUUID().toString(), original, corrected).also {
                learned.insert(it)
            }
        }
    }

    fun observeBlockedLearned(): Flow<List<BlockedLearnedFix>> =
        database.learnedDictionaryPairDao().observeDismissed().map(::blockedLearnedFixes)

    /** Unblocks one fix from the Dictionary settings page, so it may be learned again. */
    suspend fun forgetLearnedDismissal(revision: String): Boolean = withVocabularyWrite {
        database.learnedDictionaryPairDao().forgetDismissal(revision) == 1
    }

    /** Dictation's Undo: blocks the one fix it just learned, by revision. */
    suspend fun dismissLearned(revisions: Collection<String>): Int = withVocabularyWrite {
        revisions.distinct().sumOf { database.learnedDictionaryPairDao().dismiss(it) }
    }

    /** The one list's rows as they are now, unfiltered, folded exactly as the screen folds them. Call inside a write. */
    private suspend fun currentRows(): Map<String, DictionaryListEntry> =
        dictionaryListEntries(list(), database.learnedDictionaryPairDao().active()).associateBy(DictionaryListEntry::key)

    /**
     * Edit on a learned word makes it the user's own. [key] is the row's DictionaryListEntry.key, resolved inside the
     * write; a row that is gone or now belongs to a My Words entry is refused. Every fix currently learned for it is
     * dropped (not dismissed, so nothing is blocked) and [term] is added as a My Words entry. A refused add rolls
     * everything back. The saved aliases are decided against the row as it is now, for every case of a heard form:
     * - shown in the editor, kept by the user, still learned: saved;
     * - shown and kept, but undone or removed since (no longer learned): dropped, so an Undo is never reversed;
     * - shown and removed by the user: dropped;
     * - learned after the editor opened (not in [shownHeard]): saved, so it is not lost;
     * - typed by the user (not a shown form): saved.
     */
    suspend fun promoteLearned(
        key: String,
        term: CustomTerm,
        shownHeard: Collection<String> = term.aliases,
        nowMs: Long = System.currentTimeMillis(),
    ): CustomTermRecord = withVocabularyWrite {
        val row = currentRows()[key]?.takeIf { it.record == null }
            ?: error("That word changed. Open it again to edit it.")
        val shown = shownHeard.mapTo(mutableSetOf(), ::normalizedLearnedForm)
        val current = row.heardForms.mapTo(mutableSetOf(), ::normalizedLearnedForm)
        val kept = term.aliases.filter { alias -> normalizedLearnedForm(alias).let { it !in shown || it in current } }
        val arrived = row.heardForms.filter { normalizedLearnedForm(it) !in shown }
        val aliases = (kept + arrived).distinctBy(::normalizedLearnedForm)
        val normalized = normalizeForStorage(term.copy(aliases = aliases))
        row.learnedRevisions.chunked(500).forEach { database.learnedDictionaryPairDao().forget(it) }
        addInside(normalized, nowMs)
    }

    /**
     * Deletes rows of the one list by DictionaryListEntry.key, resolved against the current rows inside one write (a
     * key that is gone, or whose word changed owner, is skipped). A learned-only word has every fix it has now
     * blocked from being learned again; a My Words entry is deleted and the fixes shown on it leave with it.
     * Returns how many rows were deleted.
     */
    suspend fun deleteRows(keys: Collection<String>): Int {
        if (keys.isEmpty()) return 0
        return withVocabularyWrite {
            val learned = database.learnedDictionaryPairDao()
            val rows = currentRows()
            val chosen = keys.toSet().mapNotNull(rows::get)
            val (owned, learnedOnly) = chosen.partition { it.record != null }
            // Blocked first, inside the block, so the write's own cleanup can never forget them instead.
            learnedOnly.flatMap(DictionaryListEntry::learnedRevisions).forEach { learned.dismiss(it) }
            owned.flatMap(DictionaryListEntry::learnedRevisions).chunked(500).forEach { learned.forget(it) }
            owned.mapNotNull { it.record?.id }.chunked(500).forEach { dao.deleteByIds(it) }
            chosen.size
        }
    }

    suspend fun forgetLearnedDismissals() = withVocabularyWrite {
        database.learnedDictionaryPairDao().forgetDismissals()
    }

    /**
     * Every vocabulary write ends by forgetting the learned pairs it broke (learnedPairsBrokenBy, #594): those My Words
     * no longer leaves as they are, and those whose replacement is a spelling the write removed from one of the
     * user's own entries (learnedSpellingsRemovedFromEntries), so a renamed or deleted entry takes its learned fixes
     * with it even where a built-in word or another entry has an equivalent form. It runs only after the block, so a Remove of a stale pair is recorded as a dismissal.
     */
    private suspend fun <T> withVocabularyWrite(block: suspend () -> T): T =
        DictionaryVocabularyRevision.write {
            database.withTransaction {
                val before = list()
                block().also { forgetBrokenLearnedPairs(learnedSpellingsRemovedFromEntries(before, list())) }
            }
        }

    private suspend fun forgetBrokenLearnedPairs(removedUserSpellings: Set<String>) {
        val learned = database.learnedDictionaryPairDao()
        val pairs = learned.active()
        if (pairs.isEmpty()) return
        val matcher = StructuredTermRestorer.compile(vocabularyTerms())
        // Chunked under SQLite's 999 bound-variable limit, so a large cleanup never rolls back the write.
        learnedPairsBrokenBy(matcher, pairs, removedUserSpellings).chunked(500).forEach { learned.forget(it) }
    }

    /** The vocabulary in the order live dictation compiles it (observeTerms: by id), so every learned check sees its matcher. */
    private suspend fun vocabularyTerms(): List<CustomTerm> = BuiltinVocabulary.withUserTerms(list().map(CustomTermRecord::term))

    private fun learnedKey(normalized: String): String =
        MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    fun observe(): Flow<List<CustomTermRecord>> = dao.observeAll().map { rows ->
        rows.map(CustomTermEntity::toRecord).sortedBy(CustomTermRecord::id)
    }
    fun observeTerms(): Flow<List<CustomTerm>> = observe().map { rows -> rows.map(CustomTermRecord::term) }
    suspend fun list(): List<CustomTermRecord> = dao.list().map(CustomTermEntity::toRecord).sortedBy(CustomTermRecord::id)
    suspend fun search(query: String): List<CustomTermRecord> {
        val needle = query.trim()
        if (needle.isEmpty()) return list()
        return dao.list().map(CustomTermEntity::toRecord).filter { record ->
            record.term.spelling.contains(needle, ignoreCase = true) ||
                record.term.aliases.any { it.contains(needle, ignoreCase = true) } ||
                record.term.category?.contains(needle, ignoreCase = true) == true
        }
    }

    suspend fun add(term: CustomTerm, nowMs: Long = System.currentTimeMillis()): CustomTermRecord {
        val normalized = normalizeForStorage(term)
        return withVocabularyWrite { addInside(normalized, nowMs) }
    }

    private suspend fun addInside(normalized: CustomTerm, nowMs: Long): CustomTermRecord {
        requireTermCapacity(1)
        requireAliasCapacity(normalized.aliases.size)
        ensureNoCollision(normalized)
        val id = dao.insert(CustomTermEntity.fromCustomTerm(normalized, nowMs))
        return dao.findById(id)?.toRecord() ?: error("Inserted custom term disappeared")
    }

    suspend fun edit(id: Long, term: CustomTerm, nowMs: Long = System.currentTimeMillis()): CustomTermRecord? {
        val normalized = normalizeForStorage(term)
        return withVocabularyWrite {
            val existing = dao.findById(id) ?: return@withVocabularyWrite null
            requireAliasCapacity(normalized.aliases.size, removed = existing.toCustomTerm().aliases.size)
            ensureNoCollision(normalized, id)
            val updated = CustomTermEntity.fromCustomTerm(
                normalized.copy(usageCount = existing.usageCount),
                nowMs,
                id,
            ).copy(createdAtMs = existing.createdAtMs)
            if (dao.update(updated) != 1) return@withVocabularyWrite null
            updated.toRecord()
        }
    }

    suspend fun delete(id: Long): Boolean = withVocabularyWrite { dao.deleteById(id) == 1 }

    suspend fun bulkDelete(ids: Collection<Long>): Int {
        val distinctIds = ids.distinct()
        if (distinctIds.isEmpty()) return 0
        return withVocabularyWrite { dao.deleteByIds(distinctIds) }
    }

    suspend fun incrementUsage(id: Long, amount: Long = 1, nowMs: Long = System.currentTimeMillis()): Boolean {
        require(amount > 0) { "Usage increment must be positive" }
        return database.withTransaction { dao.incrementUsage(id, amount, nowMs) == 1 }
    }

    /** Applies one validated import plan in a single Room transaction. */
    suspend fun applyImport(
        preview: ImportPreview,
        nowMs: Long = System.currentTimeMillis(),
    ): CustomTermImportResult = withVocabularyWrite {
        val currentRows = dao.list()
        val occupiedSpellings = currentRows.mapTo(mutableListOf()) { it.spelling }
        val accepted = preview.accepted.map { candidate ->
            normalizeForStorage(candidate.copy(imported = true))
        }
        val additions = accepted.filter { candidate ->
            if (occupiedSpellings.any { it.equals(candidate.spelling, ignoreCase = true) }) {
                false
            } else {
                occupiedSpellings += candidate.spelling
                true
            }
        }
        val replacements = if (preview.replaceCollisions) {
            preview.collisions.mapNotNull { candidate ->
                val normalized = normalizeForStorage(candidate.copy(imported = true))
                currentRows.firstOrNull { existing ->
                    existing.spelling.equals(normalized.spelling, ignoreCase = true)
                }?.let { existing -> existing to normalized }
            }
        } else {
            emptyList()
        }

        requireTermCapacity(additions.size)
        requireAliasCapacity(
            additional = additions.sumOf { it.aliases.size } + replacements.sumOf { it.second.aliases.size },
            removed = replacements.sumOf { it.first.toCustomTerm().aliases.size },
            currentRows = currentRows,
        )

        additions.forEach { candidate ->
            dao.insert(CustomTermEntity.fromCustomTerm(candidate, nowMs))
        }
        replacements.forEach { (existing, normalized) ->
            val entity = CustomTermEntity.fromCustomTerm(normalized, nowMs, existing.id)
                .copy(createdAtMs = existing.createdAtMs)
            check(dao.update(entity) == 1) { "Custom term changed during import" }
        }

        CustomTermImportResult(
            added = additions.size,
            updated = replacements.size,
            skipped = accepted.size - additions.size +
                if (preview.replaceCollisions) preview.collisions.size - replacements.size else preview.collisions.size,
            rejected = preview.rejected,
        )
    }

    /** Imports old newline/comma vocabulary once and removes the legacy plaintext key. */
    suspend fun migrateLegacySharedPreferences(context: Context, nowMs: Long = System.currentTimeMillis()): Int =
        withContext(Dispatchers.IO) {
            val appContext = context.applicationContext ?: context
            val preferences = appContext.getSharedPreferences(LEGACY_PREFERENCES, Context.MODE_PRIVATE)
            if (preferences.getBoolean(LEGACY_MIGRATION_MARKER, false)) {
                if (preferences.contains(LEGACY_CUSTOM_WORDS)) {
                    commitLegacyPreferenceUpdate(preferences, markMigrated = false)
                }
                return@withContext 0
            }
            val legacyWords = CustomWordsStore(appContext).load()
            val imported = withVocabularyWrite {
                var remaining = (MAX_TERMS - dao.count()).coerceAtLeast(0)
                val occupiedSpellings = dao.list().mapTo(mutableListOf()) { it.spelling }
                legacyWords.count { word ->
                    if (remaining == 0) return@count false
                    val normalized = normalizeForStorage(CustomTerm(word, imported = true))
                    if (occupiedSpellings.any { it.equals(normalized.spelling, ignoreCase = true) }) {
                        false
                    } else {
                        dao.insert(CustomTermEntity.fromCustomTerm(normalized, nowMs))
                        occupiedSpellings += normalized.spelling
                        remaining--
                        true
                    }
                }
            }
            // A crash before marker write is safe: rerun sees the inserted rows and skips them.
            commitLegacyPreferenceUpdate(preferences, markMigrated = true)
            imported
        }

    private fun commitLegacyPreferenceUpdate(preferences: SharedPreferences, markMigrated: Boolean) {
        val editor = preferences.edit().remove(LEGACY_CUSTOM_WORDS)
        if (markMigrated) {
            editor.putBoolean(LEGACY_MIGRATION_MARKER, true)
        }
        if (!editor.commit()) {
            DebugLogger.warn(LEARN_TAG, "Legacy custom-words cleanup commit failed")
        }
    }

    private suspend fun ensureNoCollision(term: CustomTerm, excludedId: Long = 0L) {
        val collision = dao.list().any { existing ->
            existing.id != excludedId && existing.spelling.equals(term.spelling, ignoreCase = true)
        }
        if (collision) {
            throw DuplicateCustomTermException(term.spelling)
        }
    }

    private suspend fun requireAliasCapacity(
        additional: Int,
        removed: Int = 0,
        currentRows: List<CustomTermEntity>? = null,
    ) {
        require(additional >= 0 && removed >= 0) { "Alias count cannot be negative" }
        val current = (currentRows ?: dao.list()).sumOf { it.toCustomTerm().aliases.size }
        require(current - removed + additional <= MAX_TOTAL_ALIASES) {
            "Custom vocabulary cannot exceed $MAX_TOTAL_ALIASES total aliases"
        }
    }

    private suspend fun requireTermCapacity(additional: Int) {
        require(additional >= 0) { "Additional term count cannot be negative" }
        require(dao.count() + additional <= MAX_TERMS) {
            "Custom vocabulary cannot exceed $MAX_TERMS terms"
        }
    }

    private fun normalizeForStorage(term: CustomTerm): CustomTerm {
        require(term.aliases.size <= MAX_ALIASES_PER_TERM) { "Too many aliases" }
        val normalized = term.normalized().copy(category = term.category?.trim()?.takeIf(String::isNotEmpty))
        require(normalized.spelling.isNotEmpty()) { "Custom term spelling cannot be blank" }
        require(normalized.spelling.length <= MAX_STRING_LENGTH) { "Custom term spelling is too long" }
        require(normalized.aliases.all { it.length <= MAX_STRING_LENGTH }) { "Custom term alias is too long" }
        require(normalized.category?.length?.let { it <= MAX_STRING_LENGTH } != false) {
            "Custom term category is too long"
        }
        require(normalized.minSimilarityOverride?.let { it.isFinite() && it in 0.0..1.0 } != false) {
            "Match strictness must be between 0 and 1"
        }
        require(normalized.usageCount >= 0L) { "Usage count cannot be negative" }
        return normalized
    }

    private companion object {
        const val LEARN_TAG = "DictionaryEdit"
        const val MAX_TERMS = 2_000
        const val MAX_TOTAL_ALIASES = 2_000
        const val MAX_STRING_LENGTH = 200
        const val MAX_ALIASES_PER_TERM = 256
        const val LEGACY_PREFERENCES = "envious_wispr_settings"
        const val LEGACY_MIGRATION_MARKER = "custom_terms_migrated_v1"
        const val LEGACY_CUSTOM_WORDS = "custom_words"
    }
}
