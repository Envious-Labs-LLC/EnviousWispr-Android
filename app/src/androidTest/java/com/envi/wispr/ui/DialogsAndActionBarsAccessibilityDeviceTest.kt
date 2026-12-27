package com.envi.wispr.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.history.TranscriptEntity
import com.envi.wispr.insertion.InsertionResults
import com.envi.wispr.paste.NoticePreview
import com.envi.wispr.processing.ProcessingBackend
import com.envi.wispr.processing.ProcessingPreference
import com.envi.wispr.snippets.SnippetFormat
import com.envi.wispr.snippets.SnippetImport
import com.envi.wispr.snippets.newSnippet
import com.envi.wispr.ui.theme.EnviousWisprTheme
import com.envi.wispr.vocabulary.CustomTerm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Product Outcome Compose UI tests (A11Y-P1-10, A11Y-P2-4, A11Y-P2-5, A11Y-P2-7):
 * verifies dialogs scroll and expose polite supportingText at 200% font scale, Snippet review
 * rows merge into single Checkbox toggleables, FlowRow bars wrap cleanly without mid-word splits
 * on 320 dp phones at 200% font scale, History Chevron emits no redundant contentDescription, and
 * dialog/sheet/notice states survive Compose state restoration.
 */
@RunWith(AndroidJUnit4::class)
class DialogsAndActionBarsAccessibilityDeviceTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val isPoliteLiveRegion =
        SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    private val isCheckboxRole =
        SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox)

    private fun SemanticsNodeInteraction.textLayout(): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        val action = fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult]
        assertTrue("Expected GetTextLayoutResult action", action.action?.invoke(results) == true && results.isNotEmpty())
        return results.first()
    }

    private fun displayedNode(
        matcher: SemanticsMatcher,
        useUnmergedTree: Boolean = false,
    ): SemanticsNodeInteraction {
        val all = compose.onAllNodes(matcher, useUnmergedTree = useUnmergedTree)
        val count = all.fetchSemanticsNodes().size
        val visible = (0 until count).map { all[it] }.filter { it.isDisplayed() }
        assertEquals(
            "Expected 1 displayed node for ${matcher.description}, found ${visible.size} of $count",
            1,
            visible.size,
        )
        return visible.single()
    }

    private fun assertButtonTextIntact(
        label: String,
        buttonNode: SemanticsNodeInteraction,
        textNode: SemanticsNodeInteraction,
        minHeightDp: Dp = 48.dp,
    ) {
        val layout = textNode.textLayout()
        // Measure rendered line metrics directly rather than `layout.hasVisualOverflow`: Compose 1.10's
        // `ParagraphLayoutCache.slowCreateTextLayoutResultOrNull` passes un-shrunk `prevConstraints.maxWidth`
        // to `MultiParagraph` while keeping wrap-content `layoutSize.width`, triggering false `didOverflowWidth`.
        assertFalse("Expected zero vertical overflow for '$label'", layout.didOverflowHeight)
        val lineRights = (0 until layout.lineCount).map { layout.getLineRight(it) }
        assertTrue(
            "Expected rendered lines within Text width (${layout.size.width}) for '$label', lineRights=$lineRights",
            lineRights.all { it <= layout.size.width + 1f },
        )
        assertFalse(
            "Expected no ellipsized lines for '$label'",
            (0 until layout.lineCount).any { layout.isLineEllipsized(it) },
        )
        assertEquals(
            "Expected entire '$label' without ellipsis or truncation",
            label.length,
            layout.getLineEnd(layout.lineCount - 1),
        )
        val renderedLines = (0 until layout.lineCount).map { line ->
            label.substring(layout.getLineStart(line), layout.getLineEnd(line)).trim()
        }
        assertEquals(
            "Expected '$label' to render completely without clipping or mid-word split, lines=$renderedLines",
            label,
            renderedLines.joinToString(" "),
        )
        assertEquals(
            "Expected '$label' without mid-word split, lines=$renderedLines",
            label.split(' ').filter { it.isNotEmpty() },
            renderedLines.flatMap { it.split(' ') }.filter { it.isNotEmpty() },
        )
        val buttonBounds = buttonNode.fetchSemanticsNode().boundsInRoot
        val textBounds = textNode.fetchSemanticsNode().boundsInRoot
        val heightDp = with(compose.density) { buttonBounds.height.toDp() }
        assertTrue("Expected button '$label' >= $minHeightDp, got $heightDp", heightDp >= minHeightDp)
        assertTrue(
            "Expected '$label' text bounds $textBounds inside button bounds $buttonBounds",
            textBounds.left >= buttonBounds.left - 1f &&
                textBounds.right <= buttonBounds.right + 1f &&
                textBounds.top >= buttonBounds.top - 1f &&
                textBounds.bottom <= buttonBounds.bottom + 1f,
        )
    }

    @Test
    fun quickAddWordDialogScrollsAndAnnouncesSupportingTextErrorPolitely() {
        val error = mutableStateOf<String?>("Enter a preferred spelling.")
        val exactMatch = mutableStateOf(false)
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 2.0f)) {
                EnviousWisprTheme {
                    QuickAddWordDialog(
                        spelling = "EnviousWispr",
                        saving = false,
                        exactMatch = exactMatch.value,
                        relatedMatches = listOf(CustomTerm(spelling = "Envious")),
                        displayError = error.value,
                        canSave = true,
                        onSpellingChange = {},
                        onSave = {},
                        onDismiss = {},
                    )
                }
            }
        }

        compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog())).assertExists()
        compose.onNodeWithText("Enter a preferred spelling.")
            .performScrollTo()
            .assertIsDisplayed()
            .assert(isPoliteLiveRegion)
        compose.onNodeWithText("Add").assertIsDisplayed()
        compose.onNodeWithText("Cancel").assertIsDisplayed()

        compose.runOnIdle {
            error.value = null
            exactMatch.value = true
        }
        compose.waitForIdle()
        compose.onNodeWithText("Already saved in Your Words.")
            .performScrollTo()
            .assertIsDisplayed()
            .assert(isPoliteLiveRegion)
    }

    @Test
    fun snippetTransferImportScrollsFormatChipsWrapAndReviewRowsMergeCheckboxes() {
        val vm = SnippetTransferViewModel()
        vm.startImport()
        vm.selectFormat(SnippetFormat.CSV)
        val candidates = listOf(
            newSnippet("sig", "Best regards, Team"),
            newSnippet("addr", "100 Main Street"),
        )
        val library = com.envi.wispr.snippets.SnippetLibrary(snippets = candidates)

        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 2.0f)) {
                EnviousWisprTheme {
                    Box(Modifier.width(320.dp)) {
                        SnippetTransferActions(
                            current = library,
                            showError = {},
                            transferViewModel = vm,
                        )
                    }
                }
            }
        }

        for (label in listOf("Import", "Export")) {
            val buttonNode = compose.onNode(hasText(label) and hasClickAction() and !hasAnyAncestor(isDialog()))
                .assertIsDisplayed()
            val textNode = compose.onNode(hasText(label) and !hasAnyAncestor(isDialog()), useUnmergedTree = true)
                .assertIsDisplayed()
            assertButtonTextIntact(label, buttonNode, textNode)
        }

        compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog())).assertExists()
        for (label in listOf("Auto", "List", "CSV")) {
            val chip = compose.onNode(hasText(label) and isSelectable() and hasAnyAncestor(isDialog()))
                .performScrollTo()
                .assertIsDisplayed()
            if (label == "CSV") chip.assertIsSelected()
            val chipText = compose.onNode(hasText(label) and hasAnyAncestor(isDialog()), useUnmergedTree = true)
                .assertIsDisplayed()
            assertButtonTextIntact(label, chip, chipText, minHeightDp = 32.dp)
        }

        compose.runOnIdle {
            vm.openReview(
                SnippetImport(
                    before = emptyList(),
                    candidates = candidates,
                    alreadySaved = emptyList(),
                    skippedLines = 0,
                ),
            )
        }
        compose.waitForIdle()

        compose.onAllNodes(isToggleable() and hasAnyAncestor(isDialog())).assertCountEquals(2)
        val firstRow = compose.onNode(hasText("sig") and isCheckboxRole and hasAnyAncestor(isDialog()))
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsOn()
        firstRow.performClick()
        compose.waitForIdle()
        firstRow.assertIsOff()
        assertFalse(candidates.first().id in vm.selected)
    }

    @Test
    fun historyScreenWrapsActionBarRestoresDialogsKeepsChevronDecorativeAndAnnouncesError() {
        val restoration = StateRestorationTester(compose)
        val row = TranscriptEntity(
            id = 42L,
            originalText = "hello world",
            finalText = "Hello world.",
            createdAtMs = 1_700_000_000_000L,
            durationMs = 1_000L,
            speechEngine = "Parakeet",
            polishEngine = "Off",
            polishLatencyMs = 0L,
            insertionResult = InsertionResults.COPY_ONLY_UNVERIFIED,
            status = TranscriptEntity.STATUS_INSERTION_INTERRUPTED,
        )
        var expandedId by mutableStateOf<Long?>(42L)

        restoration.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 2.0f)) {
                EnviousWisprTheme {
                    Box(Modifier.width(320.dp)) {
                        HistoryScreen(
                            transcripts = listOf(row),
                            totalCount = 1,
                            search = "",
                            error = "Could not load history.",
                            expandedId = expandedId,
                            onExpandedChange = { expandedId = it },
                            onSearchChange = {},
                            onKeep = {},
                            onDelete = {},
                            onDeleteAll = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithText("Could not load history.")
            .assertIsDisplayed()
            .assert(isPoliteLiveRegion)
        compose.onAllNodesWithContentDescription("Expand").assertCountEquals(0)
        compose.onAllNodesWithContentDescription("Collapse").assertCountEquals(0)

        for (label in listOf("Insert", "Copy", "Keep", "Delete")) {
            val buttonNode = compose.onNode(hasText(label) and hasClickAction())
                .performScrollTo()
                .assertIsDisplayed()
            val textNode = compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
            assertButtonTextIntact(label, buttonNode, textNode)
        }

        compose.onNode(hasText("Delete") and hasClickAction()).performScrollTo().performClick()
        compose.onNodeWithText("Delete this dictation?").assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Delete this dictation?").assertIsDisplayed()
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()

        compose.onNode(hasText("Delete all") and hasClickAction()).performScrollTo().performClick()
        compose.onNodeWithText("Delete all history?").assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Delete all history?").assertIsDisplayed()
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()

        compose.onNode(hasText("Insert") and hasClickAction()).performScrollTo().performClick()
        compose.onNodeWithText("Insert again?").assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Insert again?").assertIsDisplayed()
    }

    @Test
    fun howItWorksAndSnippetsPageWrapActionAndTemplateBarsAt200PercentScale() {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(base.density, 2.0f),
                LocalReducedMotionOverride provides true,
            ) {
                EnviousWisprTheme {
                    HowItWorksCards(engine = SpeechEngine.COHERE_SMALL, onDismiss = {})
                }
            }
        }

        displayedNode(hasText("Next") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        compose.waitUntil(5_000) {
            val allBack = compose.onAllNodes(hasText("Back") and hasClickAction() and hasAnyAncestor(isDialog()))
            val count = allBack.fetchSemanticsNodes().size
            (0 until count).count { allBack[it].isDisplayed() } == 1
        }
        compose.waitForIdle()
        for (label in listOf("Got it", "Back", "Next")) {
            val buttonNode = displayedNode(hasText(label) and hasClickAction() and hasAnyAncestor(isDialog()))
            val textNode = displayedNode(
                hasText(label) and hasAnyAncestor(isDialog()),
                useUnmergedTree = true,
            )
            assertButtonTextIntact(label, buttonNode, textNode)
        }
    }

    @Test
    fun snippetsPageStacksSearchAndWrapsTemplateButtonsAt200PercentScale() {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 2.0f)) {
                EnviousWisprTheme {
                    Box(Modifier.width(320.dp)) {
                        SnippetsPage()
                    }
                }
            }
        }

        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodes(hasText("Add")).fetchSemanticsNodes().isNotEmpty()
        }
        val searchBounds = compose.onNodeWithText("Search snippets").fetchSemanticsNode().boundsInRoot
        val addButton = compose.onNodeWithText("Add").assertIsDisplayed()
        val addBounds = addButton.fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Expected stacked search field above Add button at 320dp/200%, searchBottom=${searchBounds.bottom}, addTop=${addBounds.top}",
            addBounds.top >= searchBounds.bottom - 1f,
        )

        addButton.performClick()
        compose.waitForIdle()
        for (label in listOf("Today's date", "Time now")) {
            val buttonNode = compose.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(isDialog()))
                .performScrollTo()
                .assertIsDisplayed()
            val textNode = compose.onNode(hasText(label) and hasAnyAncestor(isDialog()), useUnmergedTree = true)
                .assertIsDisplayed()
            assertButtonTextIntact(label, buttonNode, textNode)
        }
    }

    @Test
    fun processingPreferenceCardAndNoticePreviewGroupRestoreStateAndAnnounceLiveNotices() {
        val restoration = StateRestorationTester(compose)
        val showInline = mutableStateOf(false)

        restoration.setContent {
            EnviousWisprTheme {
                Column {
                    if (showInline.value) {
                        ProcessingPreferenceCard(
                            model = "S1-mini",
                            preference = ProcessingPreference.DEFAULT,
                            implemented = setOf(ProcessingBackend.CPU),
                            qualified = setOf(ProcessingBackend.CPU),
                            checks = emptyMap(),
                            enabled = true,
                            error = null,
                            onSave = {},
                            onCheck = null,
                            inline = true,
                        )
                    } else {
                        ProcessingPreferenceCard(
                            model = "S1-mini",
                            preference = ProcessingPreference.DEFAULT,
                            implemented = setOf(ProcessingBackend.CPU),
                            qualified = setOf(ProcessingBackend.CPU),
                            checks = emptyMap(),
                            enabled = true,
                            error = null,
                            onSave = {},
                            onCheck = null,
                            inline = false,
                        )
                        NoticePreviewGroup(preview = { NoticePreview.SHOWN })
                    }
                }
            }
        }

        compose.onNodeWithText("Change").performClick()
        compose.onNodeWithText("S1-mini processing").assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("S1-mini processing").assertIsDisplayed()
        compose.onNodeWithText("Done").performClick()

        compose.onNodeWithText("Added to Dictionary").performClick()
        compose.onNodeWithText(NoticePreview.SHOWN.message)
            .assertIsDisplayed()
            .assert(isPoliteLiveRegion)
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(NoticePreview.SHOWN.message).assertIsDisplayed()

        compose.runOnIdle { showInline.value = true }
        compose.waitForIdle()
        compose.onNodeWithText("Check processing options").performClick()
        compose.onNodeWithText("Hide processing options").assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Hide processing options").assertIsDisplayed()
    }
}
