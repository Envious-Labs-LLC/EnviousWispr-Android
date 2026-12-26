package com.envi.wispr.vocabulary.ui

import com.envi.wispr.vocabulary.CustomTerm
import com.envi.wispr.vocabulary.CustomTermImportResult
import com.envi.wispr.vocabulary.ImportPreview
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Product Outcome (audit P1-3). When this fails, pasting or opening a large vocabulary export freezes the Dictionary
 * tab while up to 2 MB is parsed on the main thread, or the parsed words are not the ones saved.
 * `importVocabulary` is the body of `DictionaryViewModel.importCustomTerms`; the repository is passed as lambdas
 * because `CustomTermRepository` is a final class over Room. Expected values are literals.
 */
class ImportVocabularyTest {
    @Test fun importReadsParsesAndWritesOffTheCallersThread() {
        var computeThread: Thread? = null
        val executor = Executors.newSingleThreadExecutor { Thread(it, "vocabulary-compute-test").also { thread -> computeThread = thread } }
        try {
            val steps = mutableListOf<Pair<String, Thread>>()
            runBlocking {
                importVocabulary(
                    input = "Kubernetes\n",
                    existing = { steps += "list" to Thread.currentThread(); emptyList() },
                    apply = { steps += "apply" to Thread.currentThread(); CustomTermImportResult(1, 0, 0, 0) },
                    compute = executor.asCoroutineDispatcher(),
                )
            }
            assertNotSame("the test must not run on the import thread", computeThread, Thread.currentThread())
            assertEquals(listOf("list", "apply"), steps.map { it.first })
            steps.forEach { (step, thread) -> assertSame("$step ran off the given dispatcher", computeThread, thread) }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun importSavesThePreviewParsedAgainstTheWordsAlreadyKept() {
        var applied: ImportPreview? = null
        val result = runBlocking {
            importVocabulary(
                input = "Kubernetes\nPriya\n",
                existing = { listOf(CustomTerm("Priya", emptyList())) },
                apply = { preview -> applied = preview; CustomTermImportResult(added = 1, updated = 0, skipped = 1, rejected = 0) },
            )
        }
        assertEquals(CustomTermImportResult(added = 1, updated = 0, skipped = 1, rejected = 0), result)
        assertEquals(listOf("Kubernetes"), applied?.accepted?.map(CustomTerm::spelling))
        assertEquals(listOf("Priya"), applied?.collisions?.map(CustomTerm::spelling))
    }
}
