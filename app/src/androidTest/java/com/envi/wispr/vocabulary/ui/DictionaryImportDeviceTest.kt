package com.envi.wispr.vocabulary.ui

import android.os.Build
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.envi.wispr.history.EnviousWisprDatabase
import com.envi.wispr.vocabulary.CustomTermRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Bound on one small import through Room; a failure bound, not the wait. */
private const val IMPORT_BOUND_MS = 10_000L

/**
 * Product Outcome (audit P1-3). When this fails, Dictionary → Import → Paste words saves nothing or tells the user
 * nothing, now that the parse runs off the main thread.
 *
 * Drives the real `DictionaryViewModel.importCustomTerms` over a `CustomTermRepository` on an in-memory Room
 * database; the view model's result message is the signal that the import finished. `ImportVocabularyTest` proves
 * the dispatcher hop on the JVM; this row proves the screen's action still reaches it and reports it.
 * Emulator only: building the view model runs the one-time legacy word migration, which writes its marker to this
 * device's app preferences.
 * REVERT: drop the `importVocabulary` call from `importCustomTerms`; no words are saved and the row goes red.
 */
@RunWith(AndroidJUnit4::class)
class DictionaryImportDeviceTest {
    private lateinit var database: EnviousWisprDatabase

    @Before fun setUp() {
        check(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish") {
            "run this row on the emulator only; building DictionaryViewModel runs the legacy word migration"
        }
        database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), EnviousWisprDatabase::class.java).build()
    }

    @After fun tearDown() = database.close()

    @Test fun pastedWordsAreSavedAndReported() = runBlocking {
        val repository = CustomTermRepository(database)
        val viewModel = DictionaryViewModel(repository, ApplicationProvider.getApplicationContext())

        viewModel.importCustomTerms("Kubernetes\nPriya Ramachandran\n")

        val settled = withTimeout(IMPORT_BOUND_MS) {
            viewModel.state.first { it.message.startsWith("Imported 2") || it.error != null }
        }
        assertEquals(null, settled.error)
        assertEquals("Imported 2", settled.message)
        assertEquals(listOf("Kubernetes", "Priya Ramachandran"), repository.list().map { it.term.spelling })
    }
}
