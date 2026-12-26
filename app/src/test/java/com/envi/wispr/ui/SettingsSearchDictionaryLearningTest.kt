package com.envi.wispr.ui

import com.envi.wispr.debug.LogFiles
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Settings Search names what the screens really say (P2-7): the Dictionary settings entries match the
 * self-learning strings and appear exactly in builds that have the section, and the Detailed log's size
 * is the size the log writers actually keep.
 */
class SettingsSearchDictionaryLearningTest {

    private val learning = SettingsSearchCatalog.dictionaryLearningEntries()
    private val strings = File("src/main/res/values/dictionary_learning.xml").readText()

    private fun string(name: String): String =
        Regex("""<string name="$name">([^<]*)</string>""").find(strings)?.groupValues?.get(1)
            ?: error("missing string $name")

    /** MUTATION: rename the gear's dialog or the switch's title in dictionary_learning.xml and leave search behind. */
    @Test
    fun theDictionaryEntriesUseTheScreensOwnWords() {
        val byId = learning.associateBy { it.id }
        assertEquals(string("dictionary_settings"), byId.getValue("dictionary-settings").title)
        assertEquals(string("dictionary_learning_title"), byId.getValue("dictionary-self-learning").title)
        assertEquals(string("dictionary_learning_memory"), byId.getValue("dictionary-learning-memory").title)
        val memory = byId.getValue("dictionary-learning-memory").description
        assertTrue(memory, memory.contains(string("dictionary_learning_allow")))
        assertTrue(memory, memory.contains(string("dictionary_learning_forget_all")))
        for (id in listOf("dictionary-settings", "dictionary-self-learning", "dictionary-learning-memory")) {
            val target = byId.getValue(id).target
            assertEquals(id, SettingsSearchTarget.Tab(AppDestination.Dictionary, string("dictionary_settings")), target)
        }
    }

    /** MUTATION: drop the "learn from my edits" phrase, or the entries, from the learning list. */
    @Test
    fun learningWordsFindTheDictionarySettings() {
        val index = SettingsSearchIndex(learning)
        fun first(query: String) = index.search(query = query, developerUnlocked = false).firstOrNull()?.entry?.id
        assertEquals("dictionary-self-learning", first("learn from my edits"))
        assertEquals("dictionary-self-learning", first("Self-Learning Dictionary"))
        assertEquals("dictionary-learning-memory", first("learning memory"))
        assertEquals("dictionary-learning-memory", first("blocked words"))
        assertEquals("dictionary-settings", first("dictionary settings"))
    }

    /** MUTATION: append the learning entries unconditionally, or never. */
    @Test
    fun theLearningEntriesAreSearchableExactlyInBuildsWithTheSection() {
        val ids = SettingsSearchCatalog.entries.map { it.id }.toSet()
        for (entry in learning) {
            assertEquals(entry.id, com.envi.wispr.BuildConfig.DICTIONARY_LEARNING_AVAILABLE, entry.id in ids)
        }
        val all = SettingsSearchCatalog.entries + learning.filterNot { it.id in ids }
        assertEquals("ids stay unique with the learning entries", all.size, all.map { it.id }.toSet().size)
    }

    /** MUTATION: hardcode "50 MB" again, or add a process to LogFiles.PROCESSES without the copy following. */
    @Test
    fun theDetailedLogSizeIsWhatTheWritersKeep() {
        val dir = Files.createTempDirectory("logfiles").toFile()
        try {
            val filesPerProcess = LogFiles(dir, dir).setOf("main").size
            val keptBytes = LogFiles.PROCESSES.size * filesPerProcess * LogFiles.MAX_FILE_BYTES
            assertEquals(keptBytes / 1_000_000, DETAILED_LOG_CAP_MB)
        } finally {
            dir.deleteRecursively()
        }
        val search = SettingsSearchCatalog.entries.single { it.id == "developer-detailed-log" }.description
        assertTrue(search, search.contains("$DETAILED_LOG_CAP_MB MB"))
        val page = File("src/main/java/com/envi/wispr/ui/DeveloperPage.kt").readText()
        assertTrue(page.contains("(last \$DETAILED_LOG_CAP_MB MB)"))
        assertFalse(page.contains("50 MB"))
    }
}
