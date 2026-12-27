package com.envi.wispr.ui

import com.envi.wispr.history.HistoryWriteQueue
import com.envi.wispr.history.TranscriptRepository
import com.envi.wispr.insertion.ClipboardInsertionPolicy
import com.envi.wispr.paste.DictationTargetPin
import com.envi.wispr.paste.InsertionHandoff
import com.envi.wispr.polish.PolishContext
import com.envi.wispr.polish.PolishPublicationFacts
import com.envi.wispr.polish.PolishReason
import com.envi.wispr.telemetry.AnalyticsEvent
import com.envi.wispr.telemetry.TakeJournalDao
import com.envi.wispr.telemetry.TakeJournalEntry
import com.envi.wispr.telemetry.TakeJournalWriter
import com.envi.wispr.telemetry.Telemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Product Outcome: verifies draftless finalize associates its inserted History row with the take journal
 * and that clipboard outcome telemetry tokens remain invariant under Turkish locale (`tr-TR`).
 */
class SessionFinalizerTest {
    private lateinit var tempDir: File
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("session-finalizer-test").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        scope.cancel()
        tempDir.deleteRecursively()
    }

    private class RecordingJournalDao : TakeJournalDao {
        val associated = CopyOnWriteArrayList<Pair<String, Long>>()
        override suspend fun admit(entry: TakeJournalEntry): Long = 1L
        override suspend fun advance(takeId: String, stage: String, seq: Int): Int = 1
        override suspend fun associateTranscript(takeId: String, transcriptId: Long): Int {
            associated += takeId to transcriptId
            return 1
        }
        override suspend fun commitTerminal(takeId: String, result: String, reason: String, atMs: Long): Int = 1
        override suspend fun openFromOtherRuns(currentRunId: String): List<TakeJournalEntry> = emptyList()
        override suspend fun find(takeId: String): TakeJournalEntry? = null
        override suspend fun takeIdForTranscript(transcriptId: Long): String? = null
        override suspend fun insertionTakeIdsToKeep(cutoffMs: Long): List<String> = emptyList()
        override suspend fun prune(cutoffMs: Long, keep: List<String>): Int = 0
    }

    @Test
    fun draftlessFinalizeAssociatesTakeJournalAndClipboardTokenUsesLocaleRoot() = runBlocking {
        val previousLocale = Locale.getDefault()
        val journalField = Telemetry::class.java.getDeclaredField("journalWriter").apply { isAccessible = true }
        val previousJournal = journalField.get(Telemetry)
        val journalDao = RecordingJournalDao()
        val journalWriter = TakeJournalWriter(journalDao, "run-test", capture = {})
        journalField.set(Telemetry, journalWriter)
        Locale.setDefault(Locale("tr", "TR"))
        try {
            val dao = DictationSessionRig.FakeTranscriptDao()
            val repository = TranscriptRepository(dao, clock = { 1_000L })
            val writes = HistoryWriteQueue(repository, scope = scope, warn = {})
            val rescued = RescuedWords(tempDir, scope, wallClock = { 1_000L }, warn = {})
            val rig = DictationSessionRig()
            val finalizer = SessionFinalizer(
                host = rig.host,
                insertion = DictationSessionRig.FakeInsertion().apply { handoff = InsertionHandoff.NO_PINNED_TARGET },
                log = rig.log,
                historyWrites = writes,
                historySaves = HistorySaveObserver(
                    scope = scope,
                    clock = { 1_000L },
                    warn = {},
                    defectSink = { _, _ -> },
                    breadcrumb = { _, _, _ -> },
                ),
                rescuedWords = rescued,
            )

            val history = TakeHistory(writes)
            val saved = SaveSlot()
            val takeId = "0a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d"
            val publication = Publication(
                finalText = "hello turkish locale",
                engine = "Off",
                originalText = "hello turkish locale",
                latencyMs = 0L,
                durationMs = 500L,
                captureDevice = "",
                polishFacts = PolishPublicationFacts.from(PolishReason.POLISHED, 0, PolishContext.Off),
                speechEngine = "Parakeet",
            )
            finalizer.enqueueSave(history, publication, saved, takeId)
            val answer = withTimeout(5_000L) { saved.await() }
            val insertedId = (answer.outcome as SaveOutcome.Saved).id
            assertTrue("expected positive inserted row id", insertedId > 0L)

            val flushed = CountDownLatch(1)
            journalWriter.admit(takeId, TriggerSource.TILE).invokeOnCompletion { flushed.countDown() }
            assertTrue("journal writer must drain association before admit", flushed.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(takeId to insertedId), journalDao.associated.toList())

            // Also verify deliver() executes the clipboard.name.lowercase(Locale.ROOT) path cleanly under tr-TR.
            // Note: HistoryWriteQueue writes asynchronously on scope, so Saved state is observed via TakeHistory.remember above
            // once enqueueSave finishes; autoCopyToClipboard=true exercises ClipboardOutcome.COPIED regardless.
            val delivery = finalizer.deliver(
                takeId = takeId,
                targetPin = DictationTargetPin.NO_TARGET,
                publication = publication,
                row = history,
                clipboardPolicy = ClipboardInsertionPolicy(
                    autoCopyToClipboard = true,
                    restoreClipboardAfterPaste = false,
                    smartInsertion = false,
                ),
            )
            assertEquals(InsertionHandoff.NO_PINNED_TARGET, delivery.handoff)
            assertEquals(com.envi.wispr.insertion.ClipboardOutcome.COPIED, delivery.clipboard)
            val finalizerSource = File("src/main/java/com/envi/wispr/ui/SessionFinalizer.kt").readText()
            assertTrue(
                "SessionFinalizer must lowercase clipboard token with Locale.ROOT",
                finalizerSource.contains("clipboard = clipboard.name.lowercase(Locale.ROOT)"),
            )
            rig.close()
        } finally {
            Locale.setDefault(previousLocale)
            journalField.set(Telemetry, previousJournal)
        }
    }
}
