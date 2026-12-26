package com.envi.wispr.vocabulary

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.envi.wispr.history.EnviousWisprDatabase
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CustomTermRepositoryTest {
    private lateinit var appContext: Context
    private lateinit var database: EnviousWisprDatabase
    private lateinit var repository: CustomTermRepository

    @Before fun setUp() {
        appContext = ApplicationProvider.getApplicationContext()
        clearLegacyPrefs()
        database = Room.inMemoryDatabaseBuilder(
            appContext,
            EnviousWisprDatabase::class.java,
        ).allowMainThreadQueries().build()
        repository = CustomTermRepository(database)
    }

    @After fun tearDown() {
        database.close()
        clearLegacyPrefs()
    }

    private fun clearLegacyPrefs() {
        appContext.getSharedPreferences(LEGACY_PREFERENCES, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun legacyPrefs(): SharedPreferences =
        appContext.getSharedPreferences(LEGACY_PREFERENCES, Context.MODE_PRIVATE)

    private fun legacyPrefsXml(): File =
        File(File(appContext.applicationInfo.dataDir, "shared_prefs"), "$LEGACY_PREFERENCES.xml")

    @Test fun addEditSearchUsageAndDeleteAreStructured() = runBlocking {
        val created = repository.add(CustomTerm(" EnviousWispr ", listOf("whisper app"), "product", 8, true, true), nowMs = 10L)
        assertEquals("EnviousWispr", created.term.spelling)
        assertEquals(listOf(created), repository.search("whisper"))
        assertTrue(repository.incrementUsage(created.id, nowMs = 11L))
        val edited = repository.edit(created.id, created.term.copy(category = "brand", priority = 9), nowMs = 12L)!!
        assertEquals("brand", edited.term.category)
        assertEquals(1L, repository.list().single().term.usageCount)
        assertTrue(repository.delete(created.id))
        assertTrue(repository.list().isEmpty())
    }

    /** #594: a fix to a My Words word is learned; renaming or deleting that word forgets it and frees the heard spelling. */
    @Test fun aLearnedFixToAMyWordsWordFollowsTheWord() = runBlocking {
        val word = repository.add(CustomTerm("Sersha", listOf("Searsha")))
        assertNotNull(repository.saveLearned("Sasha", "Sersha"))
        assertNull("the heard spelling is taken while the pair lives", repository.saveLearned("Sasha", "Sorcha"))

        repository.edit(word.id, word.term.copy(spelling = "Saoirse", aliases = listOf("Sersha")))!!
        assertTrue("a rename that keeps the old spelling as an alias forgets the fix", database.learnedDictionaryPairDao().active().isEmpty())
        assertNull("a fix to an alias is not a target", repository.saveLearned("Sasha", "Sersha"))
        val relearned = checkNotNull(repository.saveLearned("Sasha", "saoirse")) { "the heard spelling is free again" }
        assertEquals("a fix is saved as the word's own spelling", "Saoirse", relearned.replacement)

        assertTrue(repository.delete(word.id))
        assertTrue("deleting the word forgets the fix", database.learnedDictionaryPairDao().active().isEmpty())
        Unit
    }

    /** #594 review r5 #1: deleting the user's own entry forgets its fixes even when a built-in word has the same spelling. */
    @Test fun deletingAnEntryThatShadowsABuiltinWordForgetsItsFix() = runBlocking {
        val builtin = checkNotNull(BuiltinVocabulary.withUserTerms(emptyList()).firstOrNull()) { "a built-in word exists" }
        val own = repository.add(CustomTerm(builtin.spelling))
        checkNotNull(repository.saveLearned("Zqxv", builtin.spelling)) { "a fix to the user's entry is learned" }
        assertTrue(repository.delete(own.id))
        assertTrue("the fix left with the entry", database.learnedDictionaryPairDao().active().isEmpty())
        Unit
    }

    @Test fun bulkDeleteAndCaseInsensitiveCollisionRulesAreTransactional() = runBlocking {
        val first = repository.add(CustomTerm("Acme", caseSensitive = true))
        assertTrue(runCatching { repository.add(CustomTerm("acme", caseSensitive = true)) }.isFailure)
        assertTrue(runCatching { repository.add(CustomTerm("ACME")) }.isFailure)
        assertEquals(1, repository.bulkDelete(listOf(first.id, first.id)))
        assertTrue(repository.list().isEmpty())
    }

    @Test fun macImportUpdatesMatchesAddsNewTermsAndIsIdempotent() = runBlocking {
        repository.add(CustomTerm("EnviousWispr", listOf("old alias"), usageCount = 4), nowMs = 10L)
        val incoming = listOf(
            CustomTerm("EnviousWispr", listOf("envious whisper"), "brand", usageCount = 2, imported = true),
            CustomTerm("ExamplePerson", listOf("example person"), "person", imported = true),
        )
        val firstPreview = ImportPreview(
            accepted = listOf(incoming[1]),
            collisions = listOf(incoming[0]),
            rejected = 0,
            replaceCollisions = true,
        )

        val first = repository.applyImport(firstPreview, nowMs = 20L)
        assertEquals(CustomTermImportResult(1, 1, 0, 0), first)
        val afterFirst = repository.list().associateBy { it.term.spelling }
        assertEquals(listOf("envious whisper"), afterFirst.getValue("EnviousWispr").term.aliases)
        assertEquals(2L, afterFirst.getValue("EnviousWispr").term.usageCount)

        val second = repository.applyImport(
            ImportPreview(emptyList(), incoming, 0, replaceCollisions = true),
            nowMs = 30L,
        )
        assertEquals(CustomTermImportResult(0, 2, 0, 0), second)
        assertEquals(2, repository.list().size)
    }

    @Test fun directRepositoryWritesEnforceVocabularyLimits() = runBlocking {
        val tooManyAliases = runCatching {
            repository.add(CustomTerm("ExampleSDK", aliases = (0..256).map { "alias-$it" }))
        }
        val longAlias = runCatching {
            repository.add(CustomTerm("ExampleSDK", aliases = listOf("x".repeat(201))))
        }
        val longCategory = runCatching {
            repository.add(CustomTerm("ExampleSDK", category = "x".repeat(201)))
        }
        val negativeUsage = runCatching {
            repository.add(CustomTerm("ExampleSDK", usageCount = -1L))
        }

        assertTrue(tooManyAliases.isFailure)
        assertTrue(longAlias.isFailure)
        assertTrue(longCategory.isFailure)
        assertTrue(negativeUsage.isFailure)
        assertTrue(repository.list().isEmpty())
    }

    @Test fun priorityMetadataCannotChangeRuntimeAuthority() = runBlocking {
        val alpha = repository.add(CustomTerm("Alpha", aliases = listOf("ny"), priority = 100))
        val beta = repository.add(CustomTerm("Beta", aliases = listOf("ny"), priority = -100))

        suspend fun restored(): String {
            val terms = repository.list().map(CustomTermRecord::term)
            return StructuredTermRestorer.compile(terms).restore("ny")
        }

        assertEquals("Beta", restored())
        repository.edit(alpha.id, alpha.term.copy(priority = -100))
        repository.edit(beta.id, beta.term.copy(priority = 100))
        assertEquals("Beta", restored())
    }

    @Test fun staleUnicodePreviewCannotCreateDuplicateCanonical() = runBlocking {
        val stalePreview = ImportPreview(
            accepted = listOf(CustomTerm("ångström")),
            collisions = emptyList(),
            rejected = 0,
        )
        repository.add(CustomTerm("Ångström"))

        val result = repository.applyImport(stalePreview)

        assertEquals(CustomTermImportResult(0, 0, 1, 0), result)
        assertEquals(1, repository.list().size)
    }

    @Test fun aggregateAliasLimitBoundsMatcherWork() = runBlocking {
        repeat(8) { termIndex ->
            repository.add(
                CustomTerm(
                    "ExampleTerm$termIndex",
                    aliases = (0 until 250).map { aliasIndex -> "alias-$termIndex-$aliasIndex" },
                ),
            )
        }

        val overflow = runCatching {
            repository.add(CustomTerm("Overflow", aliases = listOf("one-too-many")))
        }

        assertTrue(overflow.isFailure)
        assertEquals(2_000, repository.list().sumOf { it.term.aliases.size })
    }

    @Test fun repeatedImportsCannotGrowPastExportableLibraryLimit() = runBlocking {
        val firstBatch = (1..1_999).map { CustomTerm("ExampleTerm$it") }
        repository.applyImport(ImportPreview(firstBatch, emptyList(), 0))
        repository.add(CustomTerm("ExampleTerm2000"))

        val overflow = runCatching {
            repository.applyImport(
                ImportPreview(listOf(CustomTerm("ExampleTerm2001")), emptyList(), 0),
            )
        }

        assertTrue(overflow.isFailure)
        assertEquals(2_000, repository.list().size)
    }

    /** Edit on a learned word makes it the user's own word, and drops (does not block) its learned fix. */
    @Test fun editingALearnedWordSavesItAsAMyWordsEntry() = runBlocking {
        val pair = checkNotNull(repository.saveLearned("Kerav", "Kairav"))
        val other = repository.add(CustomTerm("anand"))
        val refused = runCatching { repository.promoteLearned("learned:kairav", CustomTerm("Anand", listOf("Kerav"))) }
        assertTrue("saving onto an existing word is refused", refused.isFailure)
        assertEquals("a refused save keeps the learned fix", listOf(pair), database.learnedDictionaryPairDao().active())

        checkNotNull(repository.saveLearned("Kairo", "Kairav")) { "a form learned while the editor was open" }
        val saved = repository.promoteLearned("learned:kairav", CustomTerm("Kairav", listOf("Kerav")), shownHeard = listOf("Kerav"))
        assertEquals("the new form is kept, not lost", listOf("Kerav", "Kairo"), saved.term.aliases)
        assertEquals(listOf(other, saved), repository.list())
        assertEquals(0, database.learnedDictionaryPairDao().count())
        val stale = runCatching { repository.promoteLearned("learned:kairav", CustomTerm("Other")) }
        assertTrue("a learned word already gone is refused and nothing is added", stale.isFailure)
        assertEquals(2, repository.list().size)
    }

    /** A form undone while the editor was open is not saved back as one of the user's aliases. */
    @Test fun aFormUndoneWhileEditingIsNotSavedBack() = runBlocking {
        val kerav = checkNotNull(repository.saveLearned("Kerav", "Kairav"))
        checkNotNull(repository.saveLearned("Kairo", "Kairav"))
        checkNotNull(repository.saveLearned("Kayrav", "Kairav"))
        assertEquals(1, repository.dismissLearned(listOf(kerav.revision)))
        val saved = repository.promoteLearned(
            "learned:kairav",
            CustomTerm("Kairav", listOf("Kerav", "Kairo", "Kairaw")),
            shownHeard = listOf("Kerav", "Kairo", "Kayrav"),
        )
        assertEquals("undone and user-removed dropped, kept and typed saved", listOf("Kairo", "Kairaw"), saved.term.aliases)
    }

    /** A learned-only row picked before the word became one of the user's own is not deleted under its old key. */
    @Test fun aRowThatChangedOwnerIsNotDeletedByItsOldKey() = runBlocking {
        val pair = checkNotNull(repository.saveLearned("Kerav", "Kairav"))
        val word = repository.add(CustomTerm("Kairav"))
        assertEquals(0, repository.deleteRows(setOf("learned:kairav")))
        assertEquals(listOf(pair), database.learnedDictionaryPairDao().active())
        assertEquals(listOf(word), repository.list())
    }

    /** Deleting a selection removes My Words entries and blocks the learned words in one write. */
    @Test fun deletingAMixedSelectionBlocksTheLearnedWords() = runBlocking {
        val word = repository.add(CustomTerm("anand"))
        checkNotNull(repository.saveLearned("Kerav", "Kairav"))
        checkNotNull(repository.saveLearned("Kairo", "Kairav")) { "a second form learned after the row was picked" }
        assertEquals(2, repository.deleteRows(setOf("term:${word.id}", "learned:kairav", "learned:gone")))
        assertNull("every form of the word is blocked", repository.saveLearned("Kairo", "Kairav"))
        assertTrue(repository.list().isEmpty())
        assertTrue(database.learnedDictionaryPairDao().active().isEmpty())
        assertNull("a deleted learned word is not learned again", repository.saveLearned("Kerav", "Kairav"))
        repository.forgetLearnedDismissals()
        assertNotNull("forgetting blocked words lets it be learned again", repository.saveLearned("Kerav", "Kairav"))
    }

    /** A blocked fix keeps its words for Dictionary settings, stays blocked, and one Allow unblocks only it. */
    @Test fun aBlockedFixIsNamedAndCanBeAllowedAlone() = runBlocking {
        val kerav = checkNotNull(repository.saveLearned("Kerav", "Kairav"))
        val soltan = checkNotNull(repository.saveLearned("Soltan", "Zoltan"))
        assertEquals(2, repository.dismissLearned(listOf(kerav.revision, soltan.revision)))
        assertTrue("a blocked fix is not a learned word", database.learnedDictionaryPairDao().active().isEmpty())
        val blocked = repository.observeBlockedLearned().first()
        assertEquals(
            listOf(BlockedLearnedFix(kerav.revision, "Kerav", "Kairav"), BlockedLearnedFix(soltan.revision, "Soltan", "Zoltan")),
            blocked,
        )
        assertNull("still blocked", repository.saveLearned("Kerav", "Kairav"))
        assertTrue(repository.forgetLearnedDismissal(kerav.revision))
        assertEquals("already allowed", false, repository.forgetLearnedDismissal(kerav.revision))
        assertNotNull("allowed again", repository.saveLearned("Kerav", "Kairav"))
        assertNull("the other block stays", repository.saveLearned("Soltan", "Zoltan"))

        val odd = checkNotNull(repository.saveLearned("Ke\u001Frav", "Kai:rav")) { "user text with separator-like characters" }
        assertEquals(1, repository.dismissLearned(listOf(odd.revision)))
        assertEquals(
            "SQLite's hex label round-trips any text",
            BlockedLearnedFix(odd.revision, "Ke\u001Frav", "Kai:rav"),
            repository.observeBlockedLearned().first().single { it.revision == odd.revision },
        )
    }

    @Test fun legacyMigrationImportsWordsAndRemovesLegacyPlaintextFromDisk() = runBlocking {
        val prefs = legacyPrefs()
        assertTrue(prefs.edit().putString(LEGACY_CUSTOM_WORDS, "Saurabh, EnviousWispr\nKairav").commit())
        val xmlBefore = legacyPrefsXml().readText()
        assertTrue(xmlBefore.contains(LEGACY_CUSTOM_WORDS))
        assertTrue(xmlBefore.contains("Kairav"))

        val imported = repository.migrateLegacySharedPreferences(appContext, nowMs = 100L)

        assertEquals(3, imported)
        assertEquals(listOf("Saurabh", "EnviousWispr", "Kairav"), repository.list().map { it.term.spelling })
        assertTrue(prefs.getBoolean(LEGACY_MIGRATION_MARKER, false))
        assertFalse(prefs.contains(LEGACY_CUSTOM_WORDS))
        val xmlAfter = legacyPrefsXml().readText()
        assertTrue(xmlAfter.contains(LEGACY_MIGRATION_MARKER))
        assertFalse(xmlAfter.contains(LEGACY_CUSTOM_WORDS))
        assertFalse(xmlAfter.contains("Kairav"))
    }

    @Test fun alreadyMigratedCleanupDeletesLingeringLegacyWordsWithoutResurrectingDeletedTerms() = runBlocking {
        val prefs = legacyPrefs()
        assertTrue(
            prefs.edit()
                .putBoolean(LEGACY_MIGRATION_MARKER, true)
                .putString(LEGACY_CUSTOM_WORDS, "DeletedContact, SecretAlias")
                .commit(),
        )
        assertTrue(repository.list().isEmpty())

        val imported = repository.migrateLegacySharedPreferences(appContext, nowMs = 100L)

        assertEquals(0, imported)
        assertTrue("already-migrated cleanup must not re-import deleted words", repository.list().isEmpty())
        assertTrue(prefs.getBoolean(LEGACY_MIGRATION_MARKER, false))
        assertFalse(prefs.contains(LEGACY_CUSTOM_WORDS))
        val xmlAfter = legacyPrefsXml().readText()
        assertFalse(xmlAfter.contains(LEGACY_CUSTOM_WORDS))
        assertFalse(xmlAfter.contains("DeletedContact"))
        assertFalse(xmlAfter.contains("SecretAlias"))
    }

    @Test fun legacyMigrationPreservesPreferenceWhenRoomWriteFails() = runBlocking {
        val prefs = legacyPrefs()
        assertTrue(prefs.edit().putString(LEGACY_CUSTOM_WORDS, "KeepSafe").commit())
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_custom_terms_insert BEFORE INSERT ON custom_terms BEGIN SELECT RAISE(ABORT, 'simulated room write failure'); END",
        )

        val attempt = runCatching { repository.migrateLegacySharedPreferences(appContext, nowMs = 100L) }

        assertTrue("Room insert failure must abort migration before preference cleanup", attempt.isFailure)
        assertTrue(repository.list().isEmpty())
        assertEquals("KeepSafe", prefs.getString(LEGACY_CUSTOM_WORDS, null))
        assertFalse(prefs.getBoolean(LEGACY_MIGRATION_MARKER, false))
        assertTrue(legacyPrefsXml().readText().contains("KeepSafe"))
    }

    @Test fun legacyMigrationPreservesImportCountWhenPreferenceCommitFails() = runBlocking {
        val prefs = legacyPrefs()
        assertTrue(prefs.edit().putString(LEGACY_CUSTOM_WORDS, "Alpha\nBeta").commit())
        val failingContext = FailingCommitContext(appContext, prefs)

        val imported = repository.migrateLegacySharedPreferences(failingContext, nowMs = 200L)

        assertEquals(2, imported)
        assertEquals(listOf("Alpha", "Beta"), repository.list().map { it.term.spelling })
        assertTrue(
            "Simulated commit failure must leave persisted XML untouched for next-process retry",
            legacyPrefsXml().readText().contains("Alpha"),
        )
        assertEquals(0, repository.migrateLegacySharedPreferences(appContext, nowMs = 300L))
        assertFalse(legacyPrefsXml().readText().contains(LEGACY_CUSTOM_WORDS))
    }

    private class FailingCommitContext(
        base: Context,
        private val realPrefs: SharedPreferences,
    ) : ContextWrapper(base) {
        private val failingPrefs = FailingCommitPreferences(realPrefs)

        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            if (name == LEGACY_PREFERENCES) failingPrefs else super.getSharedPreferences(name, mode)
    }

    private class FailingCommitPreferences(
        private val real: SharedPreferences,
    ) : SharedPreferences by real {
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor by real.edit() {
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = this
            override fun putString(key: String?, value: String?): SharedPreferences.Editor = this
            override fun remove(key: String?): SharedPreferences.Editor = this
            override fun clear(): SharedPreferences.Editor = this
            override fun commit(): Boolean = false
            override fun apply() {}
        }
    }

    private companion object {
        const val LEGACY_PREFERENCES = "envious_wispr_settings"
        const val LEGACY_MIGRATION_MARKER = "custom_terms_migrated_v1"
        const val LEGACY_CUSTOM_WORDS = "custom_words"
    }
}
