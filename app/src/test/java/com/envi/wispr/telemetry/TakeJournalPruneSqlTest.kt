package com.envi.wispr.telemetry

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * Product outcome (vocab audit P0-2, persistence audit P1-3): the weekly journal prune runs the exact
 * production statement, [TakeJournalDao.PRUNE_EXPIRED_SQL], on real SQLite built from the newest exported
 * Room schema. It binds one host variable however many History rows are live, so a heavy week can no
 * longer fail with "too many SQL variables", and it deletes exactly the takes the old Kotlin keep list did.
 */
class TakeJournalPruneSqlTest {
    private lateinit var db: Connection

    @Before
    fun openSchema() {
        db = DriverManager.getConnection("jdbc:sqlite::memory:")
        val schemas = listOf(
            File("schemas/com.envi.wispr.history.EnviousWisprDatabase"),
            File("app/schemas/com.envi.wispr.history.EnviousWisprDatabase"),
        ).first(File::isDirectory)
        val newest = schemas.listFiles { file -> file.name.matches(Regex("""\d+\.json""")) }!!
            .maxBy { it.nameWithoutExtension.toInt() }
        val entities = JSONObject(newest.readText()).getJSONObject("database").getJSONArray("entities")
        db.createStatement().use { statement ->
            for (index in 0 until entities.length()) {
                val entity = entities.getJSONObject(index)
                statement.execute(entity.getString("createSql").replace("\${TABLE_NAME}", entity.getString("tableName")))
            }
        }
    }

    @After
    fun close() = db.close()

    private fun transcript(id: Long, status: String, insertion: String, changedAt: Long) = db.createStatement().use {
        it.execute(
            "INSERT INTO transcripts (id, originalText, finalText, createdAtMs, durationMs, speechEngine, polishEngine, " +
                "polishLatencyMs, insertionResult, kept, recovered, interrupted, status, stateChangedAtMs) " +
                "VALUES ($id, '', '', 1, 0, '', '', 0, '$insertion', 0, 0, 0, '$status', $changedAt)",
        )
    }

    private fun take(id: String, transcriptId: Long?, endedAt: Long?) = db.prepareStatement(
        "INSERT INTO take_journal (take_id, process_run_id, admitted_at_ms, stage, stage_seq, transcript_id, " +
            "terminal_result, terminal_reason, terminal_at_ms, trigger_source) VALUES (?, 'run', 1, 'INSERTING', 3, ?, ?, ?, ?, 'tile')",
    ).use { insert ->
        insert.setString(1, id)
        if (transcriptId == null) insert.setNull(2, java.sql.Types.INTEGER) else insert.setLong(2, transcriptId)
        insert.setString(3, endedAt?.let { "completed" })
        insert.setString(4, endedAt?.let { "COMPLETED" })
        if (endedAt == null) insert.setNull(5, java.sql.Types.INTEGER) else insert.setLong(5, endedAt)
        insert.executeUpdate()
    }

    private fun prune(cutoffMs: Long): Int = db.prepareStatement(TakeJournalDao.PRUNE_EXPIRED_SQL).use { statement ->
        assertEquals("the prune binds only the cutoff", 1, statement.parameterMetaData.parameterCount)
        statement.setLong(1, cutoffMs)
        statement.executeUpdate()
    }

    private fun remaining(): Set<String> = db.createStatement().use { statement ->
        statement.executeQuery("SELECT take_id FROM take_journal").use { rows ->
            buildSet { while (rows.next()) add(rows.getString(1)) }
        }
    }

    @Test
    fun pruneDeletesOnlyOldEndedTakesWhoseHistoryRowIsSettled() {
        transcript(1, "completed", "inserted", changedAt = 100)
        transcript(2, "ready_for_insertion", "pending", changedAt = 100)
        transcript(3, "saved_unrouted", "pending", changedAt = 100)
        transcript(4, "ready_for_insertion", "inserted", changedAt = 100)
        transcript(5, "completed", "inserted", changedAt = 900)
        take("open-old", transcriptId = null, endedAt = null)
        take("ended-recent", transcriptId = null, endedAt = 900)
        take("ended-no-row", transcriptId = null, endedAt = 100)
        take("ended-settled-row", transcriptId = 1, endedAt = 100)
        take("ended-ready-pending", transcriptId = 2, endedAt = 100)
        take("ended-unrouted-pending", transcriptId = 3, endedAt = 100)
        take("ended-ready-but-inserted", transcriptId = 4, endedAt = 100)
        take("ended-row-changed-recently", transcriptId = 5, endedAt = 100)
        take("ended-row-deleted", transcriptId = 99, endedAt = 100)

        assertEquals(4, prune(cutoffMs = 500))
        assertEquals(
            setOf("open-old", "ended-recent", "ended-ready-pending", "ended-unrouted-pending", "ended-row-changed-recently"),
            remaining(),
        )
    }

    @Test
    fun aWeekWithMoreLiveHistoryRowsThanSqlitesVariableLimitStillPrunes() {
        for (n in 0 until 1_500) {
            transcript(1_000L + n, "completed", "inserted", changedAt = 900)
            take("recent-$n", transcriptId = 1_000L + n, endedAt = 100)
        }
        take("ended-no-row", transcriptId = null, endedAt = 100)

        assertEquals(1, prune(cutoffMs = 500))
        assertEquals(1_500, remaining().size)
    }
}
