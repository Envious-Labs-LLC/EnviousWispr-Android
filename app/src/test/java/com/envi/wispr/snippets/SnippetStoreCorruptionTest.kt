package com.envi.wispr.snippets

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Product Outcome + Drift Guard (persistence audit P1-1): a `snippets.json` DataStore cannot read recovers to
 * an empty library instead of failing every read and write forever, leaves the app's other files alone,
 * accepts new snippets afterward, and the production `snippetStore` delegate stays wired to the handler.
 */
class SnippetStoreCorruptionTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun productionDelegateWiresCorruptionHandler() {
        val source = listOf(
            File("src/main/java/com/envi/wispr/snippets/SnippetStore.kt"),
            File("app/src/main/java/com/envi/wispr/snippets/SnippetStore.kt"),
        ).first(File::isFile).readText()
        val delegate = source.substringAfter("internal val Context.snippetStore by dataStore(").substringBefore("\n)")
        assertTrue("snippetStore must keep the snippets.json name", delegate.contains("\"snippets.json\""))
        assertTrue(
            "snippetStore must wire snippetCorruptionHandler()",
            Regex("""corruptionHandler\s*=\s*snippetCorruptionHandler\(\)""").containsMatchIn(delegate),
        )
    }

    @Test
    fun corruptOrTruncatedSnippetFilesResetToEmptyAndAcceptLaterWrites() = runBlocking {
        for (damage in listOf("{\"version\": 1, \"keyword\": \"backslash\", \"snippets\": [", "\u0000\u00ff garbage", "{\"version\": 2}")) {
            val dataDir = folder.newFolder()
            val file = File(File(dataDir, "datastore").apply { mkdirs() }, "snippets.json").apply { writeText(damage) }
            val sibling = File(dataDir, "enviouswispr.db").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            val events = mutableListOf<CorruptionException>()
            val saved = newSnippet("sig", "Best, Sam")

            withStore(file, events) { store ->
                assertEquals(damage, SnippetLibrary(snippets = emptyList()), store.data.first())
                store.updateData { it.save(null, saved) }
            }
            assertEquals(damage, 1, events.size)
            assertArrayEquals(byteArrayOf(1, 2, 3, 4), sibling.readBytes())

            val reopened = mutableListOf<CorruptionException>()
            withStore(file, reopened) { store -> assertEquals(damage, listOf(saved), store.data.first().snippets) }
            assertTrue("a repaired file reopens without another reset", reopened.isEmpty())
        }
    }

    private suspend fun withStore(
        file: File,
        events: MutableList<CorruptionException>,
        block: suspend (androidx.datastore.core.DataStore<SnippetLibrary>) -> Unit,
    ) {
        val job = SupervisorJob()
        try {
            block(
                DataStoreFactory.create(
                    serializer = SnippetSerializer,
                    corruptionHandler = snippetCorruptionHandler { events += it },
                    scope = CoroutineScope(job + Dispatchers.IO),
                    produceFile = { file },
                ),
            )
        } finally {
            // DataStore frees the file only when its scope has finished, and the next store opens the same file.
            job.cancelAndJoin()
        }
    }
}
