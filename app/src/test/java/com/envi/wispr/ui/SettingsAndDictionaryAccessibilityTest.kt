package com.envi.wispr.ui

import androidx.compose.runtime.saveable.SaverScope
import com.envi.wispr.vocabulary.CustomTerm
import com.envi.wispr.vocabulary.CustomTermRecord
import com.envi.wispr.vocabulary.DictionaryListEntry
import com.envi.wispr.vocabulary.LearnedDictionaryPair
import com.envi.wispr.vocabulary.MatchStrictness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.pow

/**
 * Accessibility and rotation-state tests for Settings pages, Storage rows, and Dictionary screen.
 *
 * Classes (per testing-philosophy.md):
 * - Product Outcome: WCAG 2.1 contrast math on the shipped light/dark theme tokens, adaptive
 *   stacking thresholds at high font scale / narrow widths, saveable state savers (Bundle-safe
 *   types and Binder-size bounding), and entry-key resolution after rotation.
 * - Drift Guard: explicitly labeled wiring checks confirming the composables pass the verified
 *   colors, adaptive layouts, FlowRow, and saveable state hooks.
 */
class SettingsAndDictionaryAccessibilityTest {

    private val allowAll = SaverScope { true }

    private fun uiFile(name: String): String =
        listOf(File("src/main/java/com/envi/wispr/ui/$name"), File("app/src/main/java/com/envi/wispr/ui/$name"))
            .first { it.isFile }
            .readText()

    private fun luminance(rgb: Int): Double {
        fun channel(raw: Int): Double {
            val c = raw / 255.0
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        val r = (rgb shr 16) and 0xFF
        val g = (rgb shr 8) and 0xFF
        val b = rgb and 0xFF
        return 0.2126 * channel(r) + 0.7152 * channel(g) + 0.0722 * channel(b)
    }

    private fun contrastRatio(fg: Int, bg: Int): Double {
        val a = luminance(fg)
        val b = luminance(bg)
        return (maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05)
    }

    private fun parseColorRole(block: String, role: String): Int {
        val match = Regex("""\b$role\s*=\s*Color\(0xFF([0-9A-Fa-f]{6})\)""").find(block)
        assertNotNull("missing color role $role", match)
        return match!!.groupValues[1].toInt(16)
    }

    // ---- Product Outcome: WCAG contrast on shipped Light & Dark theme tokens ----

    /**
     * Product Outcome (A11Y-P1-2, A11Y-P2-3): when this fails, status dots on the Permissions
     * error/calm cards fall below WCAG 3:1 UI contrast, or selected BubbleLookTile descriptions
     * fall below WCAG 4.5:1 normal-text contrast.
     */
    @Test
    fun permissionsDotsAndSelectedBubbleLookTileMeetWcagContrastInLightAndDark() {
        val theme = uiFile("theme/EnviousWisprTheme.kt")
        val light = theme.substringAfter("private val EnviousLightColors").substringBefore("private val EnviousDarkColors")
        val dark = theme.substringAfter("private val EnviousDarkColors").substringBefore("private val EnviousShapes")

        listOf("light" to light, "dark" to dark).forEach { (mode, scheme) ->
            val errorDotRatio = contrastRatio(
                parseColorRole(scheme, "onErrorContainer"),
                parseColorRole(scheme, "errorContainer"),
            )
            assertTrue("$mode Setup card dot contrast ($errorDotRatio) must be >= 3.0", errorDotRatio >= 3.0)

            val calmDotRatio = contrastRatio(
                parseColorRole(scheme, "onTertiaryContainer"),
                parseColorRole(scheme, "tertiaryContainer"),
            )
            assertTrue("$mode AutoPasteNoticeCard dot contrast ($calmDotRatio) must be >= 3.0", calmDotRatio >= 3.0)

            val selectedTileTextRatio = contrastRatio(
                parseColorRole(scheme, "onPrimary"),
                parseColorRole(scheme, "primary"),
            )
            assertTrue(
                "$mode selected BubbleLookTile text contrast ($selectedTileTextRatio) must be >= 4.5",
                selectedTileTextRatio >= 4.5,
            )
        }
    }

    // ---- Product Outcome: Adaptive stacking thresholds ----

    /**
     * Product Outcome (A11Y-P1-3): when this fails, BubbleLookPicker squeezes three tiles into a
     * row at large font scale (>= 1.35x) or narrow slot widths (< 110 dp), truncating titles and
     * descriptions.
     */
    @Test
    fun bubbleLookPickerStacksAtLargeFontScaleOrNarrowSlotWidth() {
        assertFalse("normal font + wide slot stays 3-across", shouldStackBubbleLookPicker(1.0f, 110f))
        assertFalse("just below font threshold + wide slot stays 3-across", shouldStackBubbleLookPicker(1.34f, 120f))
        assertTrue("1.35x font scale stacks even on wide screens", shouldStackBubbleLookPicker(1.35f, 200f))
        assertTrue("2.0x font scale stacks", shouldStackBubbleLookPicker(2.0f, 240f))
        assertTrue("narrow slot (< 110 dp) stacks at 1.0x font scale", shouldStackBubbleLookPicker(1.0f, 109.9f))
        assertTrue("360 dp phone slot (~89 dp) stacks", shouldStackBubbleLookPicker(1.0f, 89.3f))
    }

    /**
     * Product Outcome (A11Y-P1-5): when this fails, DictionaryLearningControls squeezes status
     * copy beside action buttons at high font scales or narrow dialog widths.
     */
    @Test
    fun dictionaryLearningControlsStacksAdaptivelyForScaleWidthAndActionCount() {
        assertFalse(
            "single action on wide dialog at 1.0x stays inline",
            shouldStackDictionaryLearningControls(fontScale = 1.0f, availableWidthDp = 320f, multipleActions = false),
        )
        assertFalse(
            "two actions on tablet/landscape width (>= 400 dp) at 1.0x stays inline",
            shouldStackDictionaryLearningControls(fontScale = 1.0f, availableWidthDp = 400f, multipleActions = true),
        )
        assertTrue(
            "1.35x font scale stacks even for single action on wide dialog",
            shouldStackDictionaryLearningControls(fontScale = 1.35f, availableWidthDp = 500f, multipleActions = false),
        )
        assertTrue(
            "2.0x font scale stacks",
            shouldStackDictionaryLearningControls(fontScale = 2.0f, availableWidthDp = 500f, multipleActions = true),
        )
        assertTrue(
            "narrow phone dialog (< 320 dp, e.g. 360 dp phone at 0.94x minus padding) stacks even for 1 action",
            shouldStackDictionaryLearningControls(fontScale = 1.0f, availableWidthDp = 298f, multipleActions = false),
        )
        assertTrue(
            "two actions on portrait phone dialog (< 400 dp) stacks so status text is not crushed",
            shouldStackDictionaryLearningControls(fontScale = 1.0f, availableWidthDp = 347f, multipleActions = true),
        )
    }

    // ---- Product Outcome: Saveable state savers & key resolution ----

    /**
     * Product Outcome (A11Y-P1-4): when this fails, rotating the device while authoring a custom
     * term, selecting terms, or pasting vocabulary either crashes Bundle serialization or drops
     * user drafts.
     */
    @Test
    fun dictionarySaveableSaversRoundTripBundleSafeTypesAndBoundDraftSize() {
        val emptyListSaved = with(StringListSaver) { allowAll.save(emptyList()) }
        assertTrue("empty list must save as ArrayList for Bundle safety", emptyListSaved is ArrayList<String>)
        assertEquals(emptyList<String>(), StringListSaver.restore(emptyListSaved!!))

        val aliases = listOf("envious whisper", "envious wispa")
        val aliasesSaved = with(StringListSaver) { allowAll.save(aliases) }
        assertTrue(aliasesSaved is ArrayList<String>)
        assertEquals(aliases, StringListSaver.restore(aliasesSaved!!))

        val selected = setOf("term:4", "learned:kuber")
        val selectedSaved = with(StringSetSaver) { allowAll.save(selected) }
        assertTrue(selectedSaved is ArrayList<String>)
        assertEquals(selected, StringSetSaver.restore(selectedSaved!!))

        MatchStrictness.entries.forEach { strictness ->
            val saved = with(MatchStrictnessSaver) { allowAll.save(strictness) }
            assertEquals(strictness.name, saved)
            assertEquals(strictness, MatchStrictnessSaver.restore(saved!!))
        }
        assertEquals(MatchStrictness.DEFAULT, MatchStrictnessSaver.restore("UNKNOWN_FUTURE_VALUE"))

        val atLimit = "a".repeat(MAX_SAVEABLE_IMPORT_DRAFT_CHARS)
        val overLimit = "a".repeat(MAX_SAVEABLE_IMPORT_DRAFT_CHARS + 1)
        assertEquals(
            atLimit,
            BoundedImportDraftSaver.restore(with(BoundedImportDraftSaver) { allowAll.save(atLimit) }!!),
        )
        assertEquals(
            "oversized paste must clear on save instead of risking TransactionTooLargeException",
            "",
            BoundedImportDraftSaver.restore(with(BoundedImportDraftSaver) { allowAll.save(overLimit) }!!),
        )
    }

    /**
     * Product Outcome (A11Y-P1-4): when this fails, an open Edit or Delete dialog target cannot
     * resolve back to the right word after rotation (or fails to handle filtered/removed entries).
     */
    @Test
    fun resolveDictionaryEntryFindsVisibleLearnedAndFilteredCustomEntries() {
        val customRecord = CustomTermRecord(
            id = 42L,
            term = CustomTerm(spelling = "EnviousWispr", aliases = listOf("whisper")),
            createdAtMs = 0L,
            updatedAtMs = 0L,
        )
        val attachedPair = LearnedDictionaryPair(
            heardKey = "h-1",
            replacementKey = "r-1",
            revision = "rev-1",
            heard = "envious wispa",
            replacement = "EnviousWispr",
        )
        val visibleCustom = DictionaryListEntry("EnviousWispr", customRecord, listOf(attachedPair))

        val learnedOnlyPair = LearnedDictionaryPair(
            heardKey = "h-2",
            replacementKey = "r-2",
            revision = "rev-2",
            heard = "kuber",
            replacement = "Kuber",
        )
        val visibleLearned = DictionaryListEntry("Kuber", record = null, learnedPairs = listOf(learnedOnlyPair))

        val filteredOutRecord = CustomTermRecord(
            id = 99L,
            term = CustomTerm(spelling = "Qualtrics"),
            createdAtMs = 0L,
            updatedAtMs = 0L,
        )

        val visibleEntries = listOf(visibleCustom, visibleLearned)
        val allTerms = listOf(customRecord, filteredOutRecord)

        assertEquals(visibleCustom, resolveDictionaryEntry("term:42", visibleEntries, allTerms))
        assertEquals(visibleLearned, resolveDictionaryEntry(visibleLearned.key, visibleEntries, allTerms))

        val fallback = resolveDictionaryEntry("term:99", visibleEntries, allTerms)
        assertNotNull("custom term filtered out of visible entries still resolves via allTerms", fallback)
        assertEquals("Qualtrics", fallback!!.spelling)
        assertEquals(filteredOutRecord, fallback.record)

        assertNull(resolveDictionaryEntry("term:999", visibleEntries, allTerms))
        assertNull(resolveDictionaryEntry("term:not-a-number", visibleEntries, allTerms))
        assertNull(resolveDictionaryEntry("learned:deleted", visibleEntries, allTerms))
    }

    // ---- Drift Guards: Composable wiring matches the verified helpers and accessibility rules ----

    /** Drift Guard: pins SettingsPages.kt red Setup card, BubbleLookPicker, and WhatsNewPage wiring. */
    @Test
    fun settingsPagesWireContrastStackingAndWeightedHeaders() {
        val pages = uiFile("SettingsPages.kt")

        val setupCard = pages
            .substringAfter("if (setupCardShows(readiness, autoPaste, providerSettings))")
            .substringBefore("calmAutoPasteNotice(")
        assertTrue(setupCard.contains("notReadyColor = MaterialTheme.colorScheme.onErrorContainer"))
        assertTrue(setupCard.contains("decorative = true"))
        val setupColumn = setupCard.substringAfter("Column(Modifier.weight(1f)")
        assertTrue(
            "Continue button must sit inside the text Column so it stacks below text",
            setupColumn.contains("FilledTonalButton(") && setupColumn.contains("Text(\"Continue\")"),
        )

        val bubblePicker = pages
            .substringAfter("private fun BubbleLookPicker(")
            .substringBefore("private fun BubbleLookPreview(")
        assertTrue(bubblePicker.contains("shouldStackBubbleLookPicker("))
        assertFalse(
            "selected BubbleLookTile must not dim onPrimary below 4.5:1 contrast",
            bubblePicker.contains("onPrimary.copy("),
        )

        val whatsNewHeader = pages
            .substringAfter("ReleaseNotes.entries.forEach")
            .substringBefore("note.lines.forEach")
        assertTrue(whatsNewHeader.contains("LocalDensity.current.fontScale >= 1.35f"))
        assertTrue(whatsNewHeader.contains(".weight(1f)"))
        assertTrue(whatsNewHeader.contains("Arrangement.spacedBy("))
        assertFalse(whatsNewHeader.contains("Arrangement.SpaceBetween"))
    }

    /** Drift Guard: pins StoragePage.kt weighted and large-font stacked StorageRow wiring. */
    @Test
    fun storageRowUsesWeightedSpacedRowAndStacksAtLargeFontScale() {
        val storage = uiFile("StoragePage.kt")
        val row = storage.substringAfter("private fun StorageRow(")
        assertTrue(row.contains("LocalDensity.current.fontScale >= 1.35f"))
        assertTrue(row.contains("Modifier.weight(1f)"))
        assertTrue(row.contains("Arrangement.spacedBy("))
        assertFalse(row.contains("Arrangement.SpaceBetween"))
    }

    /** Drift Guard: pins DictionaryScreen.kt saveable state, FlowRow strictness chips, and adaptive learning controls. */
    @Test
    fun dictionaryScreenWiresSaveableStateFlowRowAndAdaptiveLearningControls() {
        val dictionary = uiFile("DictionaryScreen.kt")

        val screenBody = dictionary
            .substringAfter("internal fun DictionaryScreen(")
            .substringBefore("private fun CustomTermEditorDialog(")
        assertTrue(screenBody.contains("var selected by rememberSaveable(stateSaver = StringSetSaver)"))
        assertTrue(screenBody.contains("var showNewEditor by rememberSaveable"))
        assertTrue(screenBody.contains("var editTarget by rememberSaveableEntryTarget("))
        assertTrue(screenBody.contains("var deleteTarget by rememberSaveableEntryTarget("))
        assertTrue(screenBody.contains("var confirmBulkDelete by rememberSaveable"))
        assertTrue(screenBody.contains("var showImport by rememberSaveable"))
        assertTrue(screenBody.contains("var showImportPicker by rememberSaveable"))
        assertTrue(screenBody.contains("var showContactsPreview by rememberSaveable"))
        assertTrue(screenBody.contains("LaunchedEffect(showContactsPreview)"))

        val editorBody = dictionary
            .substringAfter("private fun CustomTermEditorDialog(")
            .substringBefore("private fun ImportPickerDialog(")
        assertTrue(editorBody.contains("var spelling by rememberSaveable(stateKey)"))
        assertTrue(editorBody.contains("var aliases by rememberSaveable(stateKey, stateSaver = StringListSaver)"))
        assertTrue(editorBody.contains("var newAlias by rememberSaveable(stateKey)"))
        assertTrue(editorBody.contains("var matchStrictness by rememberSaveable(stateKey, stateSaver = MatchStrictnessSaver)"))
        assertTrue(editorBody.contains("var error by rememberSaveable(stateKey)"))
        assertTrue(editorBody.contains("FlowRow("))
        assertTrue(editorBody.contains("liveRegion = LiveRegionMode.Polite"))

        val importDialog = dictionary
            .substringAfter("private fun VocabularyImportDialog(")
            .substringBefore("internal const val DICTIONARY_LEARNING_STACK_FONT_SCALE")
        assertTrue(importDialog.contains("var input by rememberSaveable(stateSaver = BoundedImportDraftSaver)"))

        val learningControls = dictionary
            .substringAfter("DictionaryLearningControls(")
            .substringBefore("private fun DictionarySettingsDialog(")
        assertTrue(learningControls.contains("AdaptiveLearningControlsLayout("))
    }
}
