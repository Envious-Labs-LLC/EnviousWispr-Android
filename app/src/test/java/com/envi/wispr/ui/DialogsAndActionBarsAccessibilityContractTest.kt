package com.envi.wispr.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Drift Guard (A11Y-P1-10, A11Y-P2-4, A11Y-P2-5, A11Y-P2-7): keeps dialog scrollability,
 * FlowRow action bars and format/template rows, merged `toggleable(role = Role.Checkbox)`
 * snippet review rows, `supportingText` + `LiveRegionMode.Polite` error announcements,
 * `rememberSaveable` on transient UI state, `collectAsStateWithLifecycle()` on `DeveloperPage`,
 * and decorative `Chevron` semantics in `HistoryScreen` from quietly regressing.
 */
class DialogsAndActionBarsAccessibilityContractTest {

    private fun readUi(name: String): String =
        File("src/main/java/com/envi/wispr/ui/$name").readText()

    @Test
    fun quickAddWordDialogScrollsAndUsesPoliteSupportingText() {
        val code = readUi("QuickAddWordActivity.kt")
        assertTrue(code.contains("Modifier.verticalScroll(rememberScrollState())"))
        assertTrue(code.contains("supportingText = displayError?.let"))
        assertTrue(code.contains("liveRegion = LiveRegionMode.Polite"))
    }

    @Test
    fun snippetTransferUsesScrollableDialogFlowRowChipsAndMergedCheckboxRows() {
        val code = readUi("SnippetTransferActions.kt")
        assertTrue(code.contains("Modifier.verticalScroll(rememberScrollState())"))
        assertTrue(code.contains("FlowRow("))
        assertTrue(code.contains("FilterChip("))
        assertTrue(code.contains("role = Role.Checkbox"))
        assertTrue(code.contains("onCheckedChange = null"))
        assertTrue(code.contains("liveRegion = LiveRegionMode.Polite"))
    }

    @Test
    fun historyScreenSavesDialogStateUsesFlowRowAndKeepsChevronDecorative() {
        val code = readUi("HistoryScreen.kt")
        assertTrue(code.contains("confirmDeleteAll by rememberSaveable"))
        assertTrue(code.contains("confirmDeleteId by rememberSaveable"))
        assertTrue(code.contains("confirmDuplicateInsert by rememberSaveable"))
        assertFalse(code.contains("remember { mutableStateOf(false) }"))
        assertTrue(code.contains("FlowRow("))
        assertTrue(code.contains("liveRegion = LiveRegionMode.Polite"))
        assertFalse(code.contains("if (expanded) \"Collapse\" else \"Expand\""))
    }

    @Test
    fun howItWorksAndSnippetsPageUseFlowRowActionAndTemplateBars() {
        val howItWorks = readUi("HowItWorks.kt")
        assertTrue(howItWorks.contains("FlowRow("))

        val snippets = readUi("SnippetsPage.kt")
        assertTrue(snippets.contains("BoxWithConstraints"))
        assertTrue(snippets.contains("Modifier.weight(1f)"))
        assertTrue(snippets.contains("FlowRow("))
    }

    @Test
    fun processingPreferenceCardAndDeveloperPagePreserveStateAndLifecycleAwareness() {
        val processing = readUi("ProcessingPreferenceCard.kt")
        assertTrue(processing.contains("var open by rememberSaveable"))
        assertTrue(processing.contains("var showOptions by rememberSaveable"))

        val developer = readUi("DeveloperPage.kt")
        assertTrue(developer.contains("switches.state.collectAsStateWithLifecycle()"))
        assertFalse(developer.contains("collectAsState()"))
        assertTrue(developer.contains("var message by rememberSaveable"))
        assertTrue(developer.contains("var preparingLog by remember"))
        assertTrue(developer.contains("var result by rememberSaveable"))
        assertTrue(developer.contains("liveRegion = LiveRegionMode.Polite"))
    }
}
