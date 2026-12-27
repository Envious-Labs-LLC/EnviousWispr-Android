package com.envi.wispr.history

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.envi.wispr.debug.DebugLogger
import com.envi.wispr.telemetry.TakeJournalDao
import com.envi.wispr.telemetry.TakeJournalEntry
import com.envi.wispr.vocabulary.CustomTermDao
import com.envi.wispr.vocabulary.CustomTermEntity
import com.envi.wispr.vocabulary.LearnedDictionaryPair
import com.envi.wispr.vocabulary.LearnedDictionaryPairDao

@Database(
    entities = [TranscriptEntity::class, CustomTermEntity::class, TakeJournalEntry::class, DeletedTake::class, LearnedDictionaryPair::class],
    version = 13,
    exportSchema = true,
)
internal abstract class EnviousWisprDatabase : RoomDatabase() {
    abstract fun transcriptDao(): TranscriptDao
    abstract fun customTermDao(): CustomTermDao
    abstract fun learnedDictionaryPairDao(): LearnedDictionaryPairDao
    abstract fun takeJournalDao(): TakeJournalDao

    companion object {
        @Volatile
        private var instance: EnviousWisprDatabase? = null

        internal fun build(
            context: Context,
            name: String = "enviouswispr.db",
        ): EnviousWisprDatabase {
            return Room.databaseBuilder(
                context.applicationContext,
                EnviousWisprDatabase::class.java,
                name,
            ).addMigrations(*ALL_MIGRATIONS)
                .addCallback(SECURE_DELETE_CALLBACK)
                .build()
        }

        fun get(context: Context): EnviousWisprDatabase {
            return instance ?: synchronized(this) {
                instance ?: build(context).also { database -> instance = database }
            }
        }

        internal val SECURE_DELETE_CALLBACK = object : RoomDatabase.Callback() {
            override fun onOpen(db: SupportSQLiteDatabase) {
                super.onOpen(db)
                enableSecureDelete(db)
            }
        }

        internal fun enableSecureDelete(db: SupportSQLiteDatabase) {
            if (db.isReadOnly) return
            runCatching {
                db.query("PRAGMA secure_delete = ON")?.use { it.moveToFirst() }
            }.onFailure { error ->
                DebugLogger.warn("EnviousWisprDatabase", "Unable to enable secure_delete: ${error.javaClass.simpleName}")
            }
        }

        internal fun reclaimDeletedSpaceIfOpen() {
            val db = instance ?: return
            reclaimDeletedSpace(db.openHelper.writableDatabase)
        }

        internal fun reclaimDeletedSpace(db: SupportSQLiteDatabase) {
            if (db.inTransaction() || db.isReadOnly) return
            runCatching {
                db.query("PRAGMA wal_checkpoint(TRUNCATE)")?.use { it.moveToFirst() }
                db.execSQL("VACUUM")
                db.query("PRAGMA wal_checkpoint(TRUNCATE)")?.use { it.moveToFirst() }
            }.onFailure { error ->
                DebugLogger.warn("EnviousWisprDatabase", "Post-delete compaction skipped: ${error.javaClass.simpleName}")
            }
        }

        internal val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "ALTER TABLE transcripts ADD COLUMN status TEXT NOT NULL DEFAULT 'completed'",
                )
            }
        }

        internal val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "ALTER TABLE transcripts ADD COLUMN stateChangedAtMs INTEGER NOT NULL DEFAULT 0",
                )
                // Legacy open rows retain their recoverable zero timestamp; completed rows remain completed.
            }
        }

        internal val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS custom_terms (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "spelling TEXT NOT NULL, " +
                        "aliases TEXT NOT NULL, " +
                        "category TEXT, " +
                        "priority INTEGER NOT NULL, " +
                        "forceReplace INTEGER NOT NULL, " +
                        "caseSensitive INTEGER NOT NULL, " +
                        "usageCount INTEGER NOT NULL, " +
                        "imported INTEGER NOT NULL, " +
                        "createdAtMs INTEGER NOT NULL, " +
                        "updatedAtMs INTEGER NOT NULL)",
                )
                database.execSQL("CREATE INDEX IF NOT EXISTS index_custom_terms_spelling ON custom_terms (spelling)")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_custom_terms_category ON custom_terms (category)")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_custom_terms_priority ON custom_terms (priority)")
            }
        }

        internal val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "ALTER TABLE custom_terms ADD COLUMN minSimilarityOverride REAL",
                )
            }
        }

        /** #77: why the polish ended the way it did, three additive columns with the entity's defaults. */
        internal val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE transcripts ADD COLUMN polishReason TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE transcripts ADD COLUMN polishStatus INTEGER NOT NULL DEFAULT 0")
                database.execSQL("ALTER TABLE transcripts ADD COLUMN polishContext TEXT NOT NULL DEFAULT ''")
            }
        }

        internal val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE transcripts ADD COLUMN captureDevice TEXT NOT NULL DEFAULT ''")
            }
        }

        /**
         * #176: the take journal. Creates one table and its indexes; touches no existing row or column,
         * so a rollback build keeps version 8 and this table rather than ever downgrading.
         */
        /**
         * #288: the take a row records. One nullable column and its unique index; every existing row reads null, and
         * no existing value changes, so a rollback build keeps version 9 rather than ever downgrading.
         */
        internal val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE transcripts ADD COLUMN takeId TEXT")
                database.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_transcripts_takeId ON transcripts (takeId)")
                database.execSQL("CREATE TABLE IF NOT EXISTS deleted_takes (takeId TEXT NOT NULL, PRIMARY KEY(takeId))")
            }
        }

        /**
         * #378 D8: a take's timings. Four nullable columns; every existing row reads null (not measured) and no
         * existing value changes, so a rollback build keeps version 10 rather than ever downgrading.
         */
        internal val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE transcripts ADD COLUMN liveAfterMs INTEGER")
                database.execSQL("ALTER TABLE transcripts ADD COLUMN asrMs INTEGER")
                database.execSQL("ALTER TABLE transcripts ADD COLUMN insertionMs INTEGER")
                database.execSQL("ALTER TABLE transcripts ADD COLUMN endToEndMs INTEGER")
            }
        }

        /** Additive recovery provenance; legacy words, timing facts and deletion marks keep their values. */
        internal val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE transcripts ADD COLUMN snippetWordSpacing INTEGER")
            }
        }

        internal val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE transcripts ADD COLUMN recoveryStartSample INTEGER")
                database.execSQL("ALTER TABLE transcripts ADD COLUMN recoveryPartial INTEGER")
                database.execSQL("ALTER TABLE transcripts ADD COLUMN recoveryModelIdentity TEXT")
            }
        }

        /**
         * #574 learned dictionary pairs. Version 12 is Snippets' word-spacing column (already on internal testers'
         * phones), so the learned dictionary is version 13 here. Additive and IF NOT EXISTS, so a database that already
         * has the table (from a dictionary-first build whose 12 was this table) is left as it is, and such a database also
         * gets the Snippets column it lacks. Either version-12 layout reaches the same version 13.
         */
        internal val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(database: SupportSQLiteDatabase) {
                val hasSnippetSpacing = database.query("PRAGMA table_info(transcripts)").use { cursor ->
                    val name = cursor.getColumnIndexOrThrow("name")
                    generateSequence { if (cursor.moveToNext()) cursor.getString(name) else null }.any { it == "snippetWordSpacing" }
                }
                if (!hasSnippetSpacing) database.execSQL("ALTER TABLE transcripts ADD COLUMN snippetWordSpacing INTEGER")
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS learned_dictionary_pairs (" +
                        "heardKey TEXT NOT NULL, replacementKey TEXT NOT NULL, revision TEXT NOT NULL, " +
                        "heard TEXT, replacement TEXT, PRIMARY KEY(heardKey, replacementKey))",
                )
                database.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_learned_dictionary_pairs_revision " +
                        "ON learned_dictionary_pairs (revision)",
                )
            }
        }

        internal val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS take_journal (" +
                        "take_id TEXT NOT NULL, " +
                        "process_run_id TEXT NOT NULL, " +
                        "admitted_at_ms INTEGER NOT NULL, " +
                        "stage TEXT NOT NULL, " +
                        "stage_seq INTEGER NOT NULL, " +
                        "transcript_id INTEGER, " +
                        "terminal_result TEXT, " +
                        "terminal_reason TEXT, " +
                        "terminal_at_ms INTEGER, " +
                        "trigger_source TEXT NOT NULL, " +
                        "PRIMARY KEY(take_id))",
                )
            }
        }

        internal val ALL_MIGRATIONS = arrayOf(
            MIGRATION_1_2,
            MIGRATION_2_3,
            MIGRATION_3_4,
            MIGRATION_4_5,
            MIGRATION_5_6,
            MIGRATION_6_7,
            MIGRATION_7_8,
            MIGRATION_8_9,
            MIGRATION_9_10,
            MIGRATION_10_11,
            MIGRATION_11_12,
            MIGRATION_12_13,
        )
    }
}
