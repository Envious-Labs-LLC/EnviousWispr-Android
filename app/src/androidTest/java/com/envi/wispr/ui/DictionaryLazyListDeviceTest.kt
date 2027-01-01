package com.envi.wispr.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertTextContains
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.envi.wispr.dictionary.DictionaryConsent
import com.envi.wispr.vocabulary.CustomTerm
import com.envi.wispr.ui.theme.EnviousWisprTheme
import com.envi.wispr.vocabulary.CustomTermRecord
import com.envi.wispr.vocabulary.DictionaryListEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Product Outcome (audit P1-3, P2-5). When this fails, the Dictionary tab builds every one of a large word list's rows
 * on open and on each search keystroke (the lag the audit measured), a row's menu acts on the wrong word, the search
 * field loses focus mid-search, or a self-learning state shows the wrong Turn on / Turn off action.
 *
 * Renders the real `DictionaryScreen` and `DictionaryLearningControls` with literal word lists; no device state is
 * read or written.
 * REVERT: restore `ScreenContainer { … Column { entries.forEachIndexed { … } } }`; the composed-row count goes to
 * 2,000 and `twoThousandWordsComposeOnlyTheVisibleRows` goes red.
 */
@RunWith(AndroidJUnit4::class)
class DictionaryLazyListDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun entry(id: Long, spelling: String) =
        DictionaryListEntry(spelling, CustomTermRecord(id, CustomTerm(spelling), createdAtMs = 0, updatedAtMs = 0), emptyList())

    /** "Word 0001" … "Word 2000": already sorted, as `dictionaryListEntries` hands them over. */
    private val twoThousand = (1L..2_000L).map { entry(it, "Word %04d".format(it)) }

    private fun showDictionary(entries: () -> List<DictionaryListEntry>, onDelete: (Set<String>) -> Unit = {}) {
        compose.setContent {
            EnviousWisprTheme {
                DictionaryScreen(
                    entries = entries(),
                    allTerms = entries().mapNotNull(DictionaryListEntry::record),
                    search = "",
                    message = "",
                    error = null,
                    onSearchChange = {},
                    onAdd = {},
                    onEdit = { _, _ -> },
                    onDelete = onDelete,
                    onImport = {},
                )
            }
        }
    }

    /** Resize the real editor in place. No store writes, no fake draft state. */
    @Test fun draftStaysInTheEditorAcrossWideAndCompactWindows() {
        var wide by mutableStateOf(true)
        val entries = listOf(entry(9, "GraphQL"))
        compose.setContent {
            val size = LocalWindowInfo.current.containerSize
            val density = if (wide) minOf(size.width / 1024f, size.height / 700f) else size.width / 480f
            CompositionLocalProvider(LocalDensity provides Density(density)) {
                EnviousWisprTheme {
                    DictionaryScreen(entries, entries.mapNotNull { it.record }, "", "", "", {}, {}, { _, _ -> }, {}, {})
                }
            }
        }
        compose.onNodeWithText("Choose a word").assertIsDisplayed()
        compose.onNodeWithText("GraphQL").performClick()
        val editor = hasSetTextAction() and hasText("Preferred spelling")
        compose.onNode(editor).performTextReplacement("GraphQL draft")
        compose.runOnIdle { wide = false }
        compose.onNode(editor).assertTextContains("GraphQL draft")
        compose.runOnIdle { wide = true }
        compose.onNode(editor).assertTextContains("GraphQL draft")
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Choose a word").assertIsDisplayed()
    }

    @Test fun twoThousandWordsComposeOnlyTheVisibleRows() {
        showDictionary({ twoThousand })
        compose.onNodeWithContentDescription("More options for Word 0001").assertIsDisplayed()
        val composed = compose.onAllNodesWithContentDescription("More options for", substring = true)
            .fetchSemanticsNodes().size
        assertTrue("expected only the rows on screen to be composed, found $composed of 2000", composed in 1 until 100)
    }

    @Test fun scrollingReachesTheLastWord() {
        showDictionary({ twoThousand })
        compose.onNode(hasScrollToKeyAction()).performScrollToKey("term:2000")
        compose.onNodeWithContentDescription("More options for Word 2000").assertIsDisplayed()
    }

    @Test fun anOpenMenuStaysOnItsWordWhenAWordIsAddedAbove() {
        var entries by mutableStateOf(listOf(entry(2, "Beta"), entry(3, "Gamma")))
        var deleted: Set<String>? = null
        showDictionary({ entries }, onDelete = { deleted = it })
        compose.onNodeWithContentDescription("More options for Beta").performClick()
        compose.onNodeWithText("Delete").assertIsDisplayed()

        compose.runOnIdle { entries = listOf(entry(1, "Alpha"), entry(2, "Beta"), entry(3, "Gamma")) }

        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete Beta?").assertIsDisplayed()
        compose.onNodeWithText("Delete").performClick()
        compose.runOnIdle { assertEquals(setOf("term:2"), deleted) }
    }

    @Test fun searchFieldKeepsFocusWhenScrolledAway() {
        showDictionary({ twoThousand })
        val search = compose.onNode(hasSetTextAction())
        search.performClick()
        search.assertIsFocused()
        compose.onNode(hasScrollToKeyAction()).performScrollToKey("term:2000")
        compose.onNode(hasSetTextAction()).assertIsFocused()
    }

    @Test fun everyLearningStateShowsItsAction() {
        // Literal expectations per state; a new DictionaryConsent.State member fails to compile in the screen, and
        // this map's size check names it here.
        val expected = mapOf(
            DictionaryConsent.State.OFF to listOf("Turn on"),
            DictionaryConsent.State.SAVE_ON_FAILED to listOf("Turn on"),
            DictionaryConsent.State.PREPARING to listOf("Turn off"),
            DictionaryConsent.State.READY to listOf("Turn off"),
            DictionaryConsent.State.MODELS_MISSING to listOf("Turn off"),
            DictionaryConsent.State.SAVE_OFF_FAILED to listOf("Turn off"),
            DictionaryConsent.State.STOPPING to emptyList(),
        )
        assertEquals("a consent state has no expected action here", DictionaryConsent.State.entries.toSet(), expected.keys)
        var state by mutableStateOf(DictionaryConsent.State.OFF)
        compose.setContent {
            MaterialTheme {
                DictionaryLearningControls(state = state, useReady = true, autoPasteReady = true, setEnabled = {})
            }
        }
        expected.forEach { (current, actions) ->
            compose.runOnIdle { state = current }
            listOf("Turn on", "Turn off").forEach { label ->
                val shown = compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
                assertEquals("$current: \"$label\" shown", label in actions, shown)
            }
        }
    }
}
