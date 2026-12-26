package com.envi.wispr.history

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.Cursor
import android.database.sqlite.SQLiteException
import androidx.sqlite.db.SupportSQLiteDatabase
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.snippets.RecoveredSnippetText
import com.envi.wispr.ui.DictationSessionRig
import com.envi.wispr.ui.HistoryInsertionRecovery
import com.envi.wispr.ui.RecordingProtectionOwner
import com.envi.wispr.ui.RescuedWords
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.UUID

/**
 * Privacy Boundary (P2-04): deleting all History must compact SQLite (`PRAGMA wal_checkpoint(TRUNCATE)` +
 * `VACUUM` + `PRAGMA wal_checkpoint(TRUNCATE)`) outside the delete transaction and clear persisted
 * recovery markers, while `EnviousWisprDatabase` must enable `PRAGMA secure_delete = ON` on open.
 *
 * When this fails, deleted transcript payloads linger in unvacuumed SQLite pages / WAL frames or stale
 * `uncertain_ids` survive deletion, or `VACUUM` runs inside an active transaction and fails.
 * Exercises real [ProtectedHistoryDeletion], [TranscriptRepository], [RescuedWords], and
 * [HistoryInsertionRecovery], plus proxy-backed [SupportSQLiteDatabase] contracts.
 *
 * MUTATION: omit `reclaimDeletedStorage()` after `deleteAllWithSnapshot`, execute `VACUUM` while
 * `inTransaction == true`, or skip `PRAGMA secure_delete = ON` in `enableSecureDelete`.
 */
class ProtectedHistoryVacuumTest {
    private lateinit var tempDir: File
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("protected-history-vacuum").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        HistoryInsertionRecovery.resetSessionRecoveredForTest()
    }

    @After
    fun tearDown() {
        HistoryInsertionRecovery.resetSessionRecoveredForTest()
        scope.cancel()
        tempDir.deleteRecursively()
    }

    private fun testContext(prefs: SharedPreferences): Context {
        val noBackup = File(tempDir, "no-backup").apply { mkdirs() }
        return object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = noBackup
            override fun getFilesDir(): File = File(tempDir, "files").apply { mkdirs() }
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }
    }

    private class MemoryPrefs : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private var cleared = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) updates[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) updates[key] = values?.toSet()
            }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) updates[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) updates[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) updates[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) updates[key] = value }
            override fun remove(key: String?) = apply { if (key != null) updates[key] = null }
            override fun clear() = apply { cleared = true; updates.clear() }
            override fun apply() { commit() }
            override fun commit(): Boolean {
                if (cleared) map.clear()
                updates.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
                return true
            }
        }
    }

    private class DbSpy(
        var inTransaction: Boolean = false,
        var isReadOnly: Boolean = false,
        var throwOnVacuum: Boolean = false,
        var throwOnQuery: Boolean = false,
    ) {
        val statements = mutableListOf<String>()
        var cursorsOpened = 0
        var cursorsMoved = 0
        var cursorsClosed = 0

        fun cursor(): Cursor = Proxy.newProxyInstance(
            Cursor::class.java.classLoader,
            arrayOf(Cursor::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "moveToFirst" -> { cursorsMoved++; true }
                "close" -> { cursorsClosed++; Unit }
                else -> defaultValue(method.returnType)
            }
        } as Cursor

        fun db(): SupportSQLiteDatabase = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            when (method.name) {
                "inTransaction" -> inTransaction
                "isReadOnly" -> isReadOnly
                "query" -> {
                    val sql = args?.firstOrNull()?.toString().orEmpty()
                    statements += "query:$sql"
                    if (throwOnQuery) throw SQLiteException("query failed")
                    cursorsOpened++
                    cursor()
                }
                "execSQL" -> {
                    val sql = args?.firstOrNull()?.toString().orEmpty()
                    statements += "exec:$sql"
                    if (throwOnVacuum && sql == "VACUUM") throw SQLiteException("vacuum failed")
                    Unit
                }
                else -> defaultValue(method.returnType)
            }
        } as SupportSQLiteDatabase

        private fun defaultValue(returnType: Class<*>): Any? = when (returnType) {
            Boolean::class.javaPrimitiveType -> false
            Int::class.javaPrimitiveType -> 0
            Long::class.javaPrimitiveType -> 0L
            Float::class.javaPrimitiveType -> 0f
            Double::class.javaPrimitiveType -> 0.0
            else -> null
        }
    }

    @Test
    fun enableSecureDeleteRunsPragmaOnOpenAndSkipsReadOnly() {
        val writable = DbSpy()
        EnviousWisprDatabase.enableSecureDelete(writable.db())
        assertEquals(listOf("query:PRAGMA secure_delete = ON"), writable.statements)
        assertEquals(1, writable.cursorsOpened)
        assertEquals(1, writable.cursorsMoved)
        assertEquals(1, writable.cursorsClosed)

        val readOnly = DbSpy(isReadOnly = true)
        EnviousWisprDatabase.enableSecureDelete(readOnly.db())
        assertTrue(readOnly.statements.isEmpty())

        val failing = DbSpy(throwOnQuery = true)
        EnviousWisprDatabase.enableSecureDelete(failing.db())
        assertEquals(listOf("query:PRAGMA secure_delete = ON"), failing.statements)
    }

    @Test
    fun reclaimDeletedSpaceCheckpointsVacuumsAndTruncatesOutsideTransaction() {
        val spy = DbSpy(inTransaction = false, isReadOnly = false)
        EnviousWisprDatabase.reclaimDeletedSpace(spy.db())
        assertEquals(
            listOf(
                "query:PRAGMA wal_checkpoint(TRUNCATE)",
                "exec:VACUUM",
                "query:PRAGMA wal_checkpoint(TRUNCATE)",
            ),
            spy.statements,
        )
        assertEquals(2, spy.cursorsOpened)
        assertEquals(2, spy.cursorsMoved)
        assertEquals(2, spy.cursorsClosed)

        val inTx = DbSpy(inTransaction = true)
        EnviousWisprDatabase.reclaimDeletedSpace(inTx.db())
        assertTrue("must not VACUUM inside a transaction", inTx.statements.isEmpty())

        val readOnly = DbSpy(isReadOnly = true)
        EnviousWisprDatabase.reclaimDeletedSpace(readOnly.db())
        assertTrue(readOnly.statements.isEmpty())

        val failingVacuum = DbSpy(throwOnVacuum = true)
        EnviousWisprDatabase.reclaimDeletedSpace(failingVacuum.db())
        assertEquals(
            listOf("query:PRAGMA wal_checkpoint(TRUNCATE)", "exec:VACUUM"),
            failingVacuum.statements,
        )
    }

    @Test
    fun deleteAllCompactsOutsideTransactionAndClearsPersistedUncertainMarkers() = runBlocking {
        val prefs = MemoryPrefs()
        val ctx = testContext(prefs)
        val dao = DictationSessionRig.FakeTranscriptDao()
        val take1 = UUID.randomUUID().toString()
        val take2 = UUID.randomUUID().toString()
        dao.rows[1L] = TranscriptEntity(
            id = 1L, originalText = "Secret A", finalText = "Secret A",
            createdAtMs = 1L, durationMs = 100L, speechEngine = "p", polishEngine = "n",
            polishLatencyMs = 0L, insertionResult = "copy_only", takeId = take1,
        )
        dao.rows[2L] = TranscriptEntity(
            id = 2L, originalText = "Secret B", finalText = "Secret B",
            createdAtMs = 2L, durationMs = 100L, speechEngine = "p", polishEngine = "n",
            polishLatencyMs = 0L, insertionResult = "copy_only", takeId = take2,
        )
        HistoryInsertionRecovery.recordRecoveryStarted(ctx, 1L)
        HistoryInsertionRecovery.recordRecoveryStarted(ctx, 2L)

        var inDeleteTransaction = false
        val orderedEvents = mutableListOf<String>()
        val wrappedDao = object : TranscriptDao by dao {
            override suspend fun deleteAllForGoodWithSnapshot(snapshot: (Set<String>) -> Set<String>): Set<String> {
                inDeleteTransaction = true
                orderedEvents += "tx_start"
                return try {
                    dao.deleteAllForGoodWithSnapshot(snapshot)
                } finally {
                    orderedEvents += "tx_end"
                    inDeleteTransaction = false
                }
            }
        }
        val repo = TranscriptRepository(wrappedDao, clock = { 10L })
        val writes = HistoryWriteQueue(repo, scope, warn = {})
        val words = RescuedWords(File(tempDir, "rescued").apply { mkdirs() }, scope, wallClock = { 10L }, warn = {})
        val recordings = RecordingProtectionOwner(ctx, writes, scope)
        val audio = AudioHistoryRecovery(
            ctx, repo, writes, words, scope, recordings,
            chosenEngine = { SpeechEngine.PARAKEET },
            transform = { raw, _ -> RecoveredSnippetText(raw, null) },
        )
        val deletion = ProtectedHistoryDeletion(ctx, repo, words, recordings, audio)
        deletion.reclaimDeletedStorage = {
            assertFalse("reclaim must run outside DB transaction", inDeleteTransaction)
            assertTrue("rows must already be deleted before reclaim", dao.rows.isEmpty())
            orderedEvents += "reclaim"
        }

        // Single delete clears only that row's persisted marker.
        deletion.delete(dao.rows.getValue(1L))
        assertEquals(setOf("2"), prefs.getStringSet("uncertain_ids", mutableSetOf()))
        assertEquals(setOf(2L), HistoryInsertionRecovery.sessionUnverifiedIds.value)

        // Delete all commits transaction first, then clears markers and runs compaction outside transaction.
        deletion.deleteAll()
        assertEquals(listOf("tx_start", "tx_end", "reclaim"), orderedEvents)
        assertEquals(emptySet<String>(), prefs.getStringSet("uncertain_ids", mutableSetOf()))
        assertTrue(HistoryInsertionRecovery.sessionUnverifiedIds.value.isEmpty())
    }

    @Test
    fun failedDeleteAllSkipsCompactionAndPreservesMarkers() = runBlocking {
        val prefs = MemoryPrefs()
        val ctx = testContext(prefs)
        val dao = DictationSessionRig.FakeTranscriptDao()
        HistoryInsertionRecovery.recordRecoveryStarted(ctx, 5L)

        val failingDao = object : TranscriptDao by dao {
            override suspend fun deleteAllForGoodWithSnapshot(snapshot: (Set<String>) -> Set<String>): Set<String> {
                throw IllegalStateException("delete failed")
            }
        }
        val repo = TranscriptRepository(failingDao, clock = { 10L })
        val writes = HistoryWriteQueue(repo, scope, warn = {})
        val words = RescuedWords(File(tempDir, "rescued").apply { mkdirs() }, scope, wallClock = { 10L }, warn = {})
        val recordings = RecordingProtectionOwner(ctx, writes, scope)
        val audio = AudioHistoryRecovery(
            ctx, repo, writes, words, scope, recordings,
            chosenEngine = { SpeechEngine.PARAKEET },
            transform = { raw, _ -> RecoveredSnippetText(raw, null) },
        )
        val deletion = ProtectedHistoryDeletion(ctx, repo, words, recordings, audio)
        var reclaimed = false
        deletion.reclaimDeletedStorage = { reclaimed = true }

        val result = runCatching { deletion.deleteAll() }
        assertTrue(result.isFailure)
        assertFalse(reclaimed)
        assertEquals(setOf("5"), prefs.getStringSet("uncertain_ids", mutableSetOf()))
    }
}
