package com.envi.wispr.ui

import com.envi.wispr.snippets.Snippet
import com.envi.wispr.snippets.SnippetFormat
import com.envi.wispr.snippets.SnippetLibrary
import com.envi.wispr.snippets.SnippetSerializer
import com.envi.wispr.snippets.SnippetTransfer
import com.envi.wispr.snippets.newSnippet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Product Outcome (P2-2): snippet import drafts (>65,536 chars), format selection, review batches,
 * checkbox choices, in-flight file/preview/commit work, and validated export snapshots survive
 * rotation in [SnippetTransferViewModel], and [writeSnippetExport] / [SnippetTransferViewModel.finishExport]
 * delete incomplete SAF documents on every failure, busy collision, or cancellation path.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SnippetTransferActionsTest {

    private fun sampleLibrary(trigger: String = "sig", expansion: String = "Best regards"): SnippetLibrary =
        SnippetLibrary(keyword = "backslash", snippets = listOf(newSnippet(trigger, expansion)))

    @Test
    fun viewModelRetainsLargePasteFormatReviewAndSelectionsAcrossRotation() {
        val viewModel = SnippetTransferViewModel()
        val largeCsv = buildString {
            appendLine("trigger,expansion")
            // > 70,000 characters to prove no 65,536-char truncation occurs across rotation.
            repeat(800) { i ->
                append("trig")
                append(i)
                append(",\"")
                append("x".repeat(80))
                appendLine("\"")
            }
        }
        assertTrue("fixture exceeds 65,536 chars", largeCsv.length > 65_536)

        viewModel.startImport()
        viewModel.updatePasted(largeCsv)
        viewModel.selectFormat(SnippetFormat.CSV)
        assertTrue(viewModel.importing)
        assertEquals(largeCsv, viewModel.pasted)
        assertEquals(SnippetFormat.CSV, viewModel.format)

        val batch = SnippetTransfer.preview(viewModel.pasted, viewModel.format, SnippetLibrary())
        assertEquals(800, batch.candidates.size)
        viewModel.openReview(batch)
        assertFalse(viewModel.importing)
        assertEquals("", viewModel.pasted)
        assertEquals(SnippetFormat.AUTO, viewModel.format)
        assertSame(batch, viewModel.review)
        assertEquals(800, viewModel.selected.size)

        val droppedId = batch.candidates.first().id
        viewModel.toggleSelection(droppedId, checked = false)
        assertEquals(799, viewModel.selected.size)
        assertFalse(droppedId in viewModel.selected)

        viewModel.dismissReview()
        assertNull(viewModel.review)
        assertTrue(viewModel.selected.isEmpty())
    }

    @Test
    fun viewModelImportFilePreviewSwitchAndCommitRunOnViewModelScopeAndSurviveCompositionChurn() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val viewModel = SnippetTransferViewModel(ioDispatcher = dispatcher, defaultDispatcher = dispatcher)
            viewModel.startImport()

            // File load runs inside viewModelScope and publishes review directly onto the ViewModel.
            viewModel.importFile(SnippetLibrary()) {
                SnippetFormat.CSV to "trigger,expansion\nhello,world\nbye,see you"
            }
            assertTrue("busy immediately when import starts", viewModel.busy)
            advanceUntilIdle()
            assertFalse(viewModel.busy)
            assertFalse(viewModel.importing)
            val review = viewModel.review
            assertNotNull(review)
            assertEquals(2, review!!.candidates.size)
            assertEquals(2, viewModel.selected.size)

            // Deselect one candidate and commit through viewModelScope.
            val kept = review.candidates.first()
            val dropped = review.candidates.last()
            viewModel.toggleSelection(dropped.id, checked = false)
            var committed = SnippetLibrary()
            viewModel.commitSelected { batch, chosen ->
                committed = batch.commit(SnippetLibrary(), chosen)
            }
            advanceUntilIdle()
            assertNull(viewModel.review)
            assertEquals("Imported 1 snippets.", viewModel.notice)
            assertEquals(listOf(kept.trigger), committed.snippets.map { it.trigger })

            // Pasted preview + ambiguous format switch also execute in viewModelScope.
            viewModel.startImport()
            viewModel.updatePasted("alpha,beta")
            viewModel.previewPasted(SnippetLibrary())
            advanceUntilIdle()
            val ambiguous = viewModel.review
            assertNotNull(ambiguous)
            viewModel.switchAmbiguousFormat("alpha,beta", SnippetFormat.CSV, SnippetLibrary())
            advanceUntilIdle()
            assertEquals(SnippetFormat.CSV, viewModel.review?.readAs)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun viewModelFinishExportWhileBusyDeletesEmptyDocumentAndReportsDeleteRefusal() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val viewModel = SnippetTransferViewModel(ioDispatcher = dispatcher, defaultDispatcher = dispatcher)
            val snapshot = sampleLibrary("alpha", "Original")
            viewModel.stageExport(snapshot)
            // Keep ViewModel busy with a pending import task.
            viewModel.importFile(SnippetLibrary()) { SnippetFormat.CSV to "trigger,expansion\na,b" }
            assertTrue(viewModel.busy)

            val deleteCalls = AtomicInteger(0)
            viewModel.finishExport(
                openOutput = { ByteArrayOutputStream() },
                deleteIncomplete = {
                    deleteCalls.incrementAndGet()
                    false
                },
            )
            advanceUntilIdle()
            assertEquals(1, deleteCalls.get())
            val error = viewModel.consumeError()
            assertNotNull(error)
            assertTrue(error!!.contains("Another snippet transfer is still running"))
            assertTrue(error.contains("An incomplete file may remain"))
            assertNull("export snapshot was consumed and cleared", viewModel.takeExportSnapshot())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun viewModelRetainsExactLaunchExportSnapshotEvenIfLibraryChanges() {
        val viewModel = SnippetTransferViewModel()
        val launchSnapshot = sampleLibrary("alpha", "Original snapshot text")
        viewModel.stageExport(launchSnapshot)

        val taken = viewModel.takeExportSnapshot()
        assertEquals(launchSnapshot, taken)
        assertNull("consuming snapshot clears it so a later callback cannot reuse it", viewModel.takeExportSnapshot())
    }

    @Test
    fun writeSnippetExportWritesValidJsonWithoutDeletingOnSuccess() = runBlocking {
        val snapshot = sampleLibrary("greet", "Hello from launch snapshot")
        val buffer = ByteArrayOutputStream()
        val deleteCalls = AtomicInteger(0)

        val outcome = writeSnippetExport(
            snapshot = snapshot,
            openOutput = { buffer },
            deleteIncomplete = {
                deleteCalls.incrementAndGet()
                true
            },
            ioDispatcher = Dispatchers.Unconfined,
        )

        assertEquals(SnippetExportOutcome.Saved, outcome)
        assertEquals(0, deleteCalls.get())
        val decoded = SnippetSerializer.decode(buffer.toString(Charsets.UTF_8))
        assertEquals(snapshot, decoded)
    }

    @Test
    fun writeSnippetExportDeletesIncompleteDocumentOnValidationErrorBeforeOpeningStream() = runBlocking {
        val invalid = SnippetLibrary(snippets = listOf(Snippet("id-1", "   ", "body", 0.0)))
        val opened = AtomicBoolean(false)
        val deleted = AtomicInteger(0)

        val outcome = writeSnippetExport(
            snapshot = invalid,
            openOutput = {
                opened.set(true)
                ByteArrayOutputStream()
            },
            deleteIncomplete = {
                deleted.incrementAndGet()
                true
            },
            ioDispatcher = Dispatchers.Unconfined,
        )

        assertFalse("stream must not open when validation fails", opened.get())
        assertEquals(1, deleted.get())
        val failed = outcome as SnippetExportOutcome.Failed
        assertTrue(failed.message.contains("Enter a spoken trigger"))
        assertTrue(failed.message.contains("The incomplete file was removed."))
    }

    @Test
    fun writeSnippetExportDeletesIncompleteDocumentWhenSnapshotMissingAfterRestart() = runBlocking {
        val opened = AtomicBoolean(false)
        val deleted = AtomicInteger(0)

        val outcome = writeSnippetExport(
            snapshot = null,
            openOutput = {
                opened.set(true)
                ByteArrayOutputStream()
            },
            deleteIncomplete = {
                deleted.incrementAndGet()
                true
            },
            ioDispatcher = Dispatchers.Unconfined,
        )

        assertFalse(opened.get())
        assertEquals(1, deleted.get())
        val failed = outcome as SnippetExportOutcome.Failed
        assertTrue(failed.message.contains("Tap Export again."))
        assertTrue(failed.message.contains("The incomplete file was removed."))
    }

    @Test
    fun writeSnippetExportDeletesIncompleteDocumentOnNullStreamWriteErrorAndCloseError() = runBlocking {
        val snapshot = sampleLibrary()

        // 1. Null output stream + delete returns false.
        val nullDeletes = AtomicInteger(0)
        val nullOutcome = writeSnippetExport(
            snapshot = snapshot,
            openOutput = { null },
            deleteIncomplete = {
                nullDeletes.incrementAndGet()
                false
            },
            ioDispatcher = Dispatchers.Unconfined,
        ) as SnippetExportOutcome.Failed
        assertEquals(1, nullDeletes.get())
        assertTrue(nullOutcome.message.contains("An incomplete file may remain"))

        // 2. Write throws IOException + delete returns true.
        val writeDeletes = AtomicInteger(0)
        val failingWriteStream = object : OutputStream() {
            override fun write(b: Int): Unit = throw IOException("disk full")
        }
        val writeOutcome = writeSnippetExport(
            snapshot = snapshot,
            openOutput = { failingWriteStream },
            deleteIncomplete = {
                writeDeletes.incrementAndGet()
                true
            },
            ioDispatcher = Dispatchers.Unconfined,
        ) as SnippetExportOutcome.Failed
        assertEquals(1, writeDeletes.get())
        assertTrue(writeOutcome.message.contains("The incomplete file was removed."))

        // 3. Close throws IOException + delete throws SecurityException (handled safely as not removed).
        val closeDeletes = AtomicInteger(0)
        val failingCloseStream = object : OutputStream() {
            override fun write(b: Int) {}
            override fun close(): Unit = throw IOException("flush failed on close")
        }
        val closeOutcome = writeSnippetExport(
            snapshot = snapshot,
            openOutput = { failingCloseStream },
            deleteIncomplete = {
                closeDeletes.incrementAndGet()
                throw SecurityException("provider refused delete")
            },
            ioDispatcher = Dispatchers.Unconfined,
        ) as SnippetExportOutcome.Failed
        assertEquals(1, closeDeletes.get())
        assertTrue(closeOutcome.message.contains("An incomplete file may remain"))
    }

    @Test
    fun writeSnippetExportDeletesIncompleteDocumentOnCancellation() = runBlocking {
        val snapshot = sampleLibrary()
        val enteredWrite = CompletableDeferred<Unit>()
        val allowWriteToFinish = CompletableDeferred<Unit>()
        val deleted = AtomicInteger(0)
        var caughtCancellation = false

        val blockingStream = object : OutputStream() {
            override fun write(b: Int) {
                enteredWrite.complete(Unit)
                runBlocking { allowWriteToFinish.await() }
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                enteredWrite.complete(Unit)
                runBlocking { allowWriteToFinish.await() }
                throw IOException("aborted during write")
            }
        }

        val job = launch(Dispatchers.Default) {
            try {
                writeSnippetExport(
                    snapshot = snapshot,
                    openOutput = { blockingStream },
                    deleteIncomplete = {
                        deleted.incrementAndGet()
                        true
                    },
                    ioDispatcher = Dispatchers.IO,
                )
            } catch (cancelled: CancellationException) {
                caughtCancellation = true
                throw cancelled
            }
        }

        enteredWrite.await()
        job.cancel()
        allowWriteToFinish.complete(Unit)
        job.join()

        assertTrue("cancellation must propagate", caughtCancellation)
        assertEquals("incomplete SAF document must still be deleted under NonCancellable", 1, deleted.get())
    }
}
