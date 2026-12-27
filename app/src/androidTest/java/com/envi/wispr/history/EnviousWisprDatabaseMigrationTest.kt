package com.envi.wispr.history

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Before

/** Product Outcome: supported database upgrades preserve stored words, dictionary and deletion facts. */
@RunWith(AndroidJUnit4::class)
class EnviousWisprDatabaseMigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        EnviousWisprDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun migration4To5PreservesTermsAndAddsDefaultStrictness() {
        helper.createDatabase(TEST_DATABASE, 4).apply {
            execSQL(
                "INSERT INTO custom_terms " +
                    "(id, spelling, aliases, category, priority, forceReplace, caseSensitive, usageCount, imported, createdAtMs, updatedAtMs) " +
                    "VALUES (1, 'CanaryTerm', 'canary alias', NULL, 0, 0, 0, 0, 1, 1, 1)",
            )
            close()
        }

        helper.runMigrationsAndValidate(TEST_DATABASE, 5, true, EnviousWisprDatabase.MIGRATION_4_5).use { database ->
            database.query("SELECT minSimilarityOverride FROM custom_terms WHERE id = 1").use { cursor ->
                cursor.moveToFirst()
                assertNull(cursor.getString(0))
            }
        }
    }

    @Test
    fun migration5To6PreservesTranscriptsAndDefaultsThePolishFacts() {
        helper.createDatabase(TEST_DATABASE, 5).apply {
            execSQL(
                "INSERT INTO transcripts " +
                    "(id, originalText, finalText, createdAtMs, durationMs, speechEngine, polishEngine, polishLatencyMs, insertionResult, kept, recovered, interrupted, status, stateChangedAtMs) " +
                    "VALUES (7, 'canary original', 'canary final', 1, 1, 'Parakeet', 'Deterministic fallback', 12, 'clipboard', 0, 0, 0, 'completed', 1)",
            )
            close()
        }

        helper.runMigrationsAndValidate(TEST_DATABASE, 6, true, EnviousWisprDatabase.MIGRATION_5_6).use { database ->
            database.query("SELECT finalText, polishReason, polishStatus, polishContext FROM transcripts WHERE id = 7").use { cursor ->
                cursor.moveToFirst()
                assertEquals("canary final", cursor.getString(0))
                assertEquals("", cursor.getString(1))
                assertEquals(0, cursor.getInt(2))
                assertEquals("", cursor.getString(3))
            }
        }
    }

    @Test
    fun migration6To7PreservesTranscriptsAndDefaultsTheCaptureDevice() {
        helper.createDatabase(TEST_DATABASE, 6).use { database ->
            database.execSQL(
                "INSERT INTO transcripts (id, originalText, finalText, createdAtMs, durationMs, speechEngine, polishEngine, " +
                    "polishLatencyMs, insertionResult, kept, recovered, interrupted, status, stateChangedAtMs, " +
                    "polishReason, polishStatus, polishContext) " +
                    "VALUES (9, 'canary raw', 'canary final', 1, 2, 'Parakeet', 'None', 0, 'pending', 0, 0, 0, 'completed', 0, '', 0, '')",
            )
        }

        helper.runMigrationsAndValidate(TEST_DATABASE, 7, true, EnviousWisprDatabase.MIGRATION_6_7).use { database ->
            database.query("SELECT finalText, captureDevice FROM transcripts WHERE id = 9").use { cursor ->
                cursor.moveToFirst()
                assertEquals("canary final", cursor.getString(0))
                assertEquals("", cursor.getString(1))
            }
        }
    }

    /**
     * #176: version 8 adds the take journal and touches no existing value. A populated version-7 database
     * (a transcript and a custom term) is migrated, validated against the exported schema, and every seeded
     * value is read back as the literal that went in; the new table exists and is empty.
     */
    @Test
    fun migration7To8AddsTheTakeJournalAndPreservesEveryExistingValue() {
        helper.createDatabase(TEST_DATABASE, 7).use { database ->
            database.execSQL(
                "INSERT INTO transcripts (id, originalText, finalText, createdAtMs, durationMs, speechEngine, polishEngine, " +
                    "polishLatencyMs, insertionResult, kept, recovered, interrupted, status, stateChangedAtMs, " +
                    "polishReason, polishStatus, polishContext, captureDevice) " +
                    "VALUES (11, 'canary raw', 'canary final', 1000, 2000, 'Parakeet', 'S1-mini', 410, 'committed', 1, 0, 0, 'completed', 3000, " +
                    "'POLISHED', 0, 'general', 'AirPods Pro 3')",
            )
            database.execSQL(
                "INSERT INTO custom_terms " +
                    "(id, spelling, aliases, category, priority, forceReplace, caseSensitive, usageCount, imported, createdAtMs, updatedAtMs, minSimilarityOverride) " +
                    "VALUES (3, 'fooFlux', 'foo flux', 'product', 2, 1, 0, 5, 0, 10, 20, 0.8)",
            )
        }

        helper.runMigrationsAndValidate(TEST_DATABASE, 8, true, EnviousWisprDatabase.MIGRATION_7_8).use { database ->
            database.query(
                "SELECT originalText, finalText, createdAtMs, durationMs, speechEngine, polishEngine, polishLatencyMs, " +
                    "insertionResult, kept, recovered, interrupted, status, stateChangedAtMs, polishReason, polishStatus, " +
                    "polishContext, captureDevice FROM transcripts WHERE id = 11",
            ).use { cursor ->
                cursor.moveToFirst()
                assertEquals("canary raw", cursor.getString(0))
                assertEquals("canary final", cursor.getString(1))
                assertEquals(1000L, cursor.getLong(2))
                assertEquals(2000L, cursor.getLong(3))
                assertEquals("Parakeet", cursor.getString(4))
                assertEquals("S1-mini", cursor.getString(5))
                assertEquals(410L, cursor.getLong(6))
                assertEquals("committed", cursor.getString(7))
                assertEquals(1, cursor.getInt(8))
                assertEquals(0, cursor.getInt(9))
                assertEquals(0, cursor.getInt(10))
                assertEquals("completed", cursor.getString(11))
                assertEquals(3000L, cursor.getLong(12))
                assertEquals("POLISHED", cursor.getString(13))
                assertEquals(0, cursor.getInt(14))
                assertEquals("general", cursor.getString(15))
                assertEquals("AirPods Pro 3", cursor.getString(16))
            }
            database.query("SELECT spelling, aliases, category, priority, forceReplace, caseSensitive, usageCount, imported, createdAtMs, updatedAtMs, minSimilarityOverride FROM custom_terms WHERE id = 3").use { cursor ->
                cursor.moveToFirst()
                assertEquals("fooFlux", cursor.getString(0))
                assertEquals("foo flux", cursor.getString(1))
                assertEquals("product", cursor.getString(2))
                assertEquals(2, cursor.getInt(3))
                assertEquals(1, cursor.getInt(4))
                assertEquals(0, cursor.getInt(5))
                assertEquals(5, cursor.getInt(6))
                assertEquals(0, cursor.getInt(7))
                assertEquals(10L, cursor.getLong(8))
                assertEquals(20L, cursor.getLong(9))
                assertEquals(0.8, cursor.getDouble(10), 0.0001)
            }
            database.query("SELECT COUNT(*) FROM take_journal").use { cursor ->
                cursor.moveToFirst()
                assertEquals(0, cursor.getInt(0))
            }
        }
    }

    /**
     * #288: version 9 adds the take a row records. A populated version-8 row reads null for it and keeps every other
     * value; the column is uniquely indexed, so a second row for one take is refused while two nulls are not.
     */
    @Test
    fun migration8To9AddsTheTakeIdAndPreservesEveryExistingValue() {
        helper.createDatabase(TEST_DATABASE, 8).use { database ->
            database.execSQL(
                "INSERT INTO transcripts (id, originalText, finalText, createdAtMs, durationMs, speechEngine, polishEngine, " +
                    "polishLatencyMs, insertionResult, kept, recovered, interrupted, status, stateChangedAtMs, " +
                    "polishReason, polishStatus, polishContext, captureDevice) " +
                    "VALUES (11, 'canary raw', 'canary final', 1000, 2000, 'Parakeet', 'S1-mini', 410, 'committed', 1, 0, 0, 'completed', 3000, " +
                    "'POLISHED', 0, 'general', 'AirPods Pro 3')",
            )
        }

        helper.runMigrationsAndValidate(TEST_DATABASE, 9, true, EnviousWisprDatabase.MIGRATION_8_9).use { database ->
            database.query("SELECT originalText, finalText, status, captureDevice, takeId FROM transcripts WHERE id = 11").use { cursor ->
                cursor.moveToFirst()
                assertEquals("canary raw", cursor.getString(0))
                assertEquals("canary final", cursor.getString(1))
                assertEquals("completed", cursor.getString(2))
                assertEquals("AirPods Pro 3", cursor.getString(3))
                assertTrue("an existing row records no take", cursor.isNull(4))
            }
            val insert = "INSERT INTO transcripts (originalText, finalText, createdAtMs, durationMs, speechEngine, polishEngine, " +
                "polishLatencyMs, insertionResult, kept, recovered, interrupted, status, stateChangedAtMs, " +
                "polishReason, polishStatus, polishContext, captureDevice, takeId) " +
                "VALUES ('a', 'a', 1, 1, 'Parakeet', '', 0, 'pending', 0, 0, 0, 'draft', 1, '', 0, '', '', ?)"
            database.execSQL(insert, arrayOf<Any?>(null))
            database.execSQL(insert, arrayOf<Any?>("0a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d"))
            val second = runCatching { database.execSQL(insert, arrayOf<Any?>("0a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d")) }
            assertTrue("one row per take", second.isFailure)
            // The user's deleted takes (#288): empty after the migration, one mark per take.
            database.query("SELECT COUNT(*) FROM deleted_takes").use { cursor ->
                cursor.moveToFirst()
                assertEquals(0, cursor.getInt(0))
            }
        }
    }

    /**
     * #378 D8: four nullable timing columns. Every existing value survives, an existing row reads null for each
     * (not measured, never zero), and a new row can record them.
     */
    @Test
    fun migration9To10AddsTheTimingsAndPreservesEveryExistingValue() {
        helper.createDatabase(TEST_DATABASE, 9).use { database ->
            database.execSQL(
                "INSERT INTO transcripts (id, originalText, finalText, createdAtMs, durationMs, speechEngine, polishEngine, " +
                    "polishLatencyMs, insertionResult, kept, recovered, interrupted, status, stateChangedAtMs, " +
                    "polishReason, polishStatus, polishContext, captureDevice, takeId) " +
                    "VALUES (12, 'canary raw', 'canary final', 1000, 2000, 'Parakeet', 'S1-mini', 410, 'committed', 1, 0, 0, 'completed', 3000, " +
                    "'POLISHED', 0, 'general', 'AirPods Pro 3', '0a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d')",
            )
        }

        helper.runMigrationsAndValidate(TEST_DATABASE, 10, true, EnviousWisprDatabase.MIGRATION_9_10).use { database ->
            database.query(
                "SELECT originalText, finalText, polishLatencyMs, takeId, liveAfterMs, asrMs, insertionMs, endToEndMs FROM transcripts WHERE id = 12",
            ).use { cursor ->
                cursor.moveToFirst()
                assertEquals("canary raw", cursor.getString(0))
                assertEquals("canary final", cursor.getString(1))
                assertEquals(410L, cursor.getLong(2))
                assertEquals("0a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d", cursor.getString(3))
                for (column in 4..7) assertTrue("an existing row's timing is not measured", cursor.isNull(column))
            }
            database.execSQL(
                "UPDATE transcripts SET liveAfterMs = 120, asrMs = 702, insertionMs = 140, endToEndMs = 4400 WHERE id = 12",
            )
            database.query("SELECT liveAfterMs, asrMs, insertionMs, endToEndMs FROM transcripts WHERE id = 12").use { cursor ->
                cursor.moveToFirst()
                assertEquals(listOf(120L, 702L, 140L, 4400L), (0..3).map { cursor.getLong(it) })
            }
        }
    }

    @Test fun migration12To13PreservesManualWordsAndProvidesAnEmptyLearnedDictionary() {
        helper.createDatabase(TEST_DATABASE, 12).use { database ->
            database.execSQL(
                "INSERT INTO custom_terms (id, spelling, aliases, priority, forceReplace, caseSensitive, " +
                    "usageCount, imported, createdAtMs, updatedAtMs) " +
                    "VALUES (1, 'Existing word', '', 0, 0, 0, 0, 0, 123, 123)",
            )
        }
        helper.runMigrationsAndValidate(TEST_DATABASE, 13, true, EnviousWisprDatabase.MIGRATION_12_13).use { database ->
            database.query("SELECT spelling FROM custom_terms WHERE id = 1").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Existing word", cursor.getString(0))
            }
            database.query("SELECT COUNT(*) FROM learned_dictionary_pairs").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(0, cursor.getInt(0))
            }
        }
    }

    /** A dictionary-first version 12 (the learned table, no Snippets column) reaches the same version 13. */
    @Test fun migration12To13FromDictionaryFirstLayoutAddsTheSnippetColumnAndKeepsLearnedPairs() {
        helper.createDatabase(TEST_DATABASE, 11).use { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS learned_dictionary_pairs (" +
                    "heardKey TEXT NOT NULL, replacementKey TEXT NOT NULL, revision TEXT NOT NULL, " +
                    "heard TEXT, replacement TEXT, PRIMARY KEY(heardKey, replacementKey))",
            )
            database.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS index_learned_dictionary_pairs_revision ON learned_dictionary_pairs (revision)",
            )
            database.execSQL(
                "INSERT INTO learned_dictionary_pairs (heardKey, replacementKey, revision, heard, replacement) " +
                    "VALUES ('basil', 'bazel', 'r1', 'basil', 'Bazel')",
            )
            database.version = 12
        }
        helper.runMigrationsAndValidate(TEST_DATABASE, 13, true, EnviousWisprDatabase.MIGRATION_12_13).use { database ->
            database.query("SELECT replacement FROM learned_dictionary_pairs WHERE heardKey = 'basil'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Bazel", cursor.getString(0))
            }
            database.query("SELECT snippetWordSpacing FROM transcripts").use { cursor -> assertEquals(0, cursor.count) }
        }
    }

    @Test fun migration10To11PreservesExistingDataAndKeepsLegacyRecoveryFactsUnknown() {
        fun snapshot(database: SupportSQLiteDatabase, table: String): Map<String, String?> =
            database.query("SELECT * FROM $table").use { cursor ->
                assertTrue(cursor.moveToFirst())
                val row = cursor.columnNames.mapIndexed { index, name ->
                    name to if (cursor.isNull(index)) null else cursor.getString(index)
                }.toMap()
                assertTrue("One seeded row required in $table", !cursor.moveToNext())
                row
            }
        val before = mutableMapOf<String, Map<String, String?>>()
        val tables = listOf("transcripts", "custom_terms", "deleted_takes", "take_journal")
        helper.createDatabase(TEST_DATABASE, 10).use { database ->
            database.execSQL("INSERT INTO transcripts (id, originalText, finalText, createdAtMs, durationMs, speechEngine, " +
                "polishEngine, polishLatencyMs, insertionResult, kept, recovered, interrupted, status, stateChangedAtMs, " +
                "polishReason, polishStatus, polishContext, captureDevice, takeId, liveAfterMs, asrMs, insertionMs, endToEndMs) " +
                "VALUES (12, 'canary raw', 'canary final', 1000, 2000, 'Parakeet', 'S1-mini', 410, 'committed', 1, 0, 0, " +
                "'completed', 3000, 'POLISHED', 0, 'general', 'AirPods Pro 3', 'legacy-take', 11, 22, 33, 44)")
            database.execSQL("INSERT INTO custom_terms (id, spelling, aliases, category, priority, forceReplace, " +
                "caseSensitive, usageCount, imported, createdAtMs, updatedAtMs, minSimilarityOverride) " +
                "VALUES (3, 'CanaryTerm', 'canary alias', 'product', 2, 1, 0, 5, 0, 10, 20, 0.8)")
            database.execSQL("INSERT INTO deleted_takes (takeId) VALUES ('deleted-take')")
            database.execSQL("INSERT INTO take_journal (take_id, process_run_id, admitted_at_ms, stage, stage_seq, " +
                "transcript_id, terminal_result, terminal_reason, terminal_at_ms, trigger_source) " +
                "VALUES ('journal-take', 'synthetic-run', 77, 'ADMITTED', 0, 12, NULL, NULL, NULL, 'UNKNOWN')")
            tables.forEach { before[it] = snapshot(database, it) }
            assertEquals("canary final", before.getValue("transcripts")["finalText"])
            assertEquals("CanaryTerm", before.getValue("custom_terms")["spelling"])
            assertEquals("deleted-take", before.getValue("deleted_takes")["takeId"])
            assertEquals("ADMITTED", before.getValue("take_journal")["stage"])
        }
        helper.runMigrationsAndValidate(TEST_DATABASE, 11, true, EnviousWisprDatabase.MIGRATION_10_11).use { database ->
            tables.forEach { table ->
                val original = before.getValue(table)
                assertEquals(original, snapshot(database, table).filterKeys { it in original })
            }
            database.query("SELECT recoveryStartSample, recoveryPartial, recoveryModelIdentity FROM transcripts WHERE id = 12").use {
                assertTrue(it.moveToFirst())
                for (column in 0..2) assertTrue("Legacy recovery provenance must remain unknown", it.isNull(column))
            }
        }
        helper.runMigrationsAndValidate(TEST_DATABASE, 12, true, EnviousWisprDatabase.MIGRATION_11_12).use { database ->
            tables.forEach { table ->
                val original = before.getValue(table)
                assertEquals(original, snapshot(database, table).filterKeys { it in original })
            }
            database.query("SELECT snippetWordSpacing FROM transcripts WHERE id = 12").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertTrue(cursor.isNull(0))
            }
        }
        val reopened = EnviousWisprDatabase.build(
            InstrumentationRegistry.getInstrumentation().targetContext,
            TEST_DATABASE,
        )
        try {
            runBlocking {
                val row = requireNotNull(reopened.transcriptDao().findByTakeId("legacy-take"))
                assertEquals("canary final", row.finalText)
                assertEquals(44L, row.endToEndMs)
                assertNull(row.recoveryStartSample)
                assertNull(row.recoveryPartial)
                assertNull(row.recoveryModelIdentity)
                assertTrue(reopened.transcriptDao().isTakeDeleted("deleted-take"))
            }
        } finally { reopened.close() }
    }

    @Before
    fun clearDatabasesBefore() {
        clearDatabases()
    }

    @After
    fun clearDatabasesAfter() {
        clearDatabases()
    }

    @Test
    fun migration4To13PreservesSavedCustomTermsViaProductionBuilder() {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        helper.createDatabase(TEST_DATABASE, 4).apply {
            execSQL(
                "INSERT INTO custom_terms " +
                    "(id, spelling, aliases, category, priority, forceReplace, caseSensitive, usageCount, imported, createdAtMs, updatedAtMs) " +
                    "VALUES (7, 'Kubernetes', 'k8s,kube', 'infrastructure', 3, 1, 1, 9, 0, 1000, 2000)",
            )
            close()
        }

        val database = EnviousWisprDatabase.build(targetContext, TEST_DATABASE)
        try {
            runBlocking {
                val terms = database.customTermDao().list()
                assertEquals(1, terms.size)
                val term = terms.single()
                assertEquals(7L, term.id)
                assertEquals("Kubernetes", term.spelling)
                assertEquals("k8s,kube", term.aliases)
                assertEquals("infrastructure", term.category)
                assertEquals(3, term.priority)
                assertTrue(term.forceReplace)
                assertTrue(term.caseSensitive)
                assertEquals(9, term.usageCount)
                assertFalse(term.imported)
                assertEquals(1000L, term.createdAtMs)
                assertEquals(2000L, term.updatedAtMs)
                assertNull(term.minSimilarityOverride)
            }
        } finally {
            database.close()
        }

        helper.createDatabase(SCHEMA_VALIDATION_DATABASE, 4).apply {
            execSQL(
                "INSERT INTO custom_terms " +
                    "(id, spelling, aliases, category, priority, forceReplace, caseSensitive, usageCount, imported, createdAtMs, updatedAtMs) " +
                    "VALUES (7, 'Kubernetes', 'k8s,kube', 'infrastructure', 3, 1, 1, 9, 0, 1000, 2000)",
            )
            close()
        }
        helper.runMigrationsAndValidate(
            SCHEMA_VALIDATION_DATABASE,
            13,
            true,
            *EnviousWisprDatabase.ALL_MIGRATIONS,
        ).close()
    }

    /** The whole supported chain, 1 through 13, via production builder and exported schema validation (#126). */
    @Test
    fun theWholeMigrationChainReachesVersion13() {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        helper.createDatabase(TEST_DATABASE, 1).apply {
            seedVersion1Rows(this)
            close()
        }

        val database = EnviousWisprDatabase.build(targetContext, TEST_DATABASE)
        try {
            runBlocking {
                val rows = database.transcriptDao().observeAll().first()
                assertEquals(2, rows.size)

                val keptRow = rows[0]
                assertEquals(101L, keptRow.id)
                assertEquals("hello cafe naive", keptRow.originalText)
                assertEquals("Hello, Café — naïve!", keptRow.finalText)
                assertEquals(5000L, keptRow.createdAtMs)
                assertEquals(1850L, keptRow.durationMs)
                assertEquals("moonshine", keptRow.speechEngine)
                assertEquals("s1-mini", keptRow.polishEngine)
                assertEquals(95L, keptRow.polishLatencyMs)
                assertEquals("committed", keptRow.insertionResult)
                assertTrue(keptRow.kept)
                assertFalse(keptRow.recovered)
                assertFalse(keptRow.interrupted)
                assertEquals("completed", keptRow.status)
                assertEquals(0L, keptRow.stateChangedAtMs)
                assertEquals(0, keptRow.polishStatus)
                assertEquals("", keptRow.polishReason)
                assertEquals("", keptRow.polishContext)
                assertEquals("", keptRow.captureDevice)
                assertNull(keptRow.takeId)
                assertNull(keptRow.snippetWordSpacing)

                val recoveredRow = rows[1]
                assertEquals(102L, recoveredRow.id)
                assertEquals("partial audio text", recoveredRow.originalText)
                assertEquals("Partial audio text.", recoveredRow.finalText)
                assertEquals("clipboard", recoveredRow.insertionResult)
                assertFalse(recoveredRow.kept)
                assertTrue(recoveredRow.recovered)
                assertTrue(recoveredRow.interrupted)
            }

            val readable = database.openHelper.readableDatabase
            for (table in listOf("custom_terms", "take_journal", "deleted_takes", "learned_dictionary_pairs")) {
                readable.query("SELECT COUNT(*) FROM $table").use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals("Expected empty $table after v1->v13 migration", 0, cursor.getInt(0))
                }
            }
        } finally {
            database.close()
        }

        helper.createDatabase(SCHEMA_VALIDATION_DATABASE, 1).apply {
            seedVersion1Rows(this)
            close()
        }
        helper.runMigrationsAndValidate(
            SCHEMA_VALIDATION_DATABASE,
            13,
            true,
            *EnviousWisprDatabase.ALL_MIGRATIONS,
        ).close()
    }

    /** Guard (#729 x #744): production builder registers SECURE_DELETE_CALLBACK so writable opens enable secure_delete. */
    @Test
    fun buildEnablesSecureDeleteOnOpen() {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val database = EnviousWisprDatabase.build(targetContext, TEST_DATABASE)
        try {
            database.openHelper.writableDatabase.query("PRAGMA secure_delete").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1, cursor.getInt(0))
            }
        } finally {
            database.close()
        }
    }

    private fun seedVersion1Rows(database: SupportSQLiteDatabase) {
        database.execSQL(
            "INSERT INTO transcripts " +
                "(id, originalText, finalText, createdAtMs, durationMs, speechEngine, polishEngine, polishLatencyMs, insertionResult, kept, recovered, interrupted) " +
                "VALUES (101, 'hello cafe naive', 'Hello, Café — naïve!', 5000, 1850, 'moonshine', 's1-mini', 95, 'committed', 1, 0, 0)",
        )
        database.execSQL(
            "INSERT INTO transcripts " +
                "(id, originalText, finalText, createdAtMs, durationMs, speechEngine, polishEngine, polishLatencyMs, insertionResult, kept, recovered, interrupted) " +
                "VALUES (102, 'partial audio text', 'Partial audio text.', 4000, 920, 'whisper-base', 'deterministic', 12, 'clipboard', 0, 1, 1)",
        )
    }

    private fun clearDatabases() {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        targetContext.deleteDatabase(TEST_DATABASE)
        targetContext.deleteDatabase(SCHEMA_VALIDATION_DATABASE)
    }

    private companion object {
        const val TEST_DATABASE = "enviouswispr-migration-test"
        const val SCHEMA_VALIDATION_DATABASE = "enviouswispr-migration-schema-test"
    }
}
