package com.envi.wispr.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.graphics.ColorUtils
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.envi.wispr.models.ModelHealth
import com.envi.wispr.models.ModelUiAction
import com.envi.wispr.models.ModelUiState
import com.envi.wispr.providers.DiscoveredModel
import com.envi.wispr.providers.ModelAccess
import com.envi.wispr.providers.PolishMode
import com.envi.wispr.providers.Provider
import com.envi.wispr.providers.ProviderPolishClient
import com.envi.wispr.providers.capabilities
import com.envi.wispr.providers.ui.ProviderDiscoveryUiState
import com.envi.wispr.providers.ui.ProviderSettingsUiState
import com.envi.wispr.ui.theme.EnviousWisprTheme
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Product Outcome: when any check fails, users on 200% font scale or narrow screens see clipped or
 * truncated Rung 1 mode tiles or Rung 2 provider tiles, TalkBack misses AI Polish headings, polite
 * error announcements, Clear button targets/roles, or Cost/Speed/Accuracy headers, announces the active
 * cloud model as Disabled, truncates valid long model IDs, or renders selected-row text below 4.5:1
 * contrast in light or dark theme.
 *
 * REVERT: restoring fixed `height(72.dp)` / `height(76.dp)` or `maxLines = 1` on `RungOneButton` or
 * `ProviderTileButton`, dropping `ChoiceTileGroup` stacking, removing `heading()` on `RungHeader` or
 * `liveRegion` on `ErrorLine`, reverting `TextButton("Clear")` to raw `Text.clickable`, removing
 * `clearAndSetSemantics` on `"C"`/`"S"`/`"A"`, restoring `enabled = !selected` on `ModelRung` `Card`,
 * capping `row.id` lines, or ordering `locked` / `primary` / `onSurfaceVariant` ahead of
 * `onSecondaryContainer` on selected cards turns the corresponding test red.
 */
@RunWith(AndroidJUnit4::class)
class PolishAccessibilityDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val isRadio = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
    private val isButton = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
    private val isHeading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
    private val isPoliteLiveRegion = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    private val readyModel = ModelUiState("Ready", ModelHealth.READY, action = ModelUiAction.REMOVE)

    private fun SemanticsNodeInteraction.textLayout(): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        val action = fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult]
        val ok = action.action?.invoke(results) == true
        assertTrue("Expected GetTextLayoutResult to return layout", ok && results.isNotEmpty())
        return results.first()
    }

    private fun assertAllWordsIntact(label: String, layout: TextLayoutResult) {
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
            "Expected entire '$label' without truncation",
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
        val expectedWords = label.split(' ').filter { it.isNotEmpty() }
        val actualTokens = renderedLines.flatMap { it.split(' ') }.filter { it.isNotEmpty() }
        assertEquals("Words must never split mid-word for '$label', lines=$renderedLines", expectedWords, actualTokens)
    }

    private fun sampleCardBackgroundArgb(cardNode: SemanticsNodeInteraction): Int {
        val bitmap = cardNode.captureToImage().asAndroidBitmap()
        val insetPx = with(compose.density) { 6.dp.roundToPx() }
            .coerceIn(1, (bitmap.width / 4).coerceAtLeast(1))
        val y = (bitmap.height / 2).coerceIn(0, bitmap.height - 1)
        return bitmap.getPixel(insetPx, y)
    }

    @Test
    fun rungOneAndProviderTilesDoNotClipAt200PercentScaleOnNarrowWidths() {
        val widthDp = mutableStateOf(360)
        val fontScale = mutableStateOf(1.0f)
        val expectedLabelFontSize = mutableStateOf(0f)
        val settingsState = mutableStateOf(
            ProviderSettingsUiState(
                loading = false,
                mode = PolishMode.OFFLINE_S1,
                configured = false,
            ),
        )

        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale.value)) {
                EnviousWisprTheme {
                    expectedLabelFontSize.value = MaterialTheme.typography.labelLarge.fontSize.value
                    Box(Modifier.width(widthDp.value.dp)) {
                        PolishScreen(
                            settings = settingsState.value,
                            s1State = readyModel,
                            eg1State = readyModel,
                            discovery = ProviderDiscoveryUiState(),
                            onSetMode = { 0 },
                            onSetLocalModel = { 0 },
                            onSetS1Control = { 0 },
                            onSave = { _, _, _, _ -> 0 },
                            onClearProvider = { 0 },
                            onCheckKey = { _, _ -> 0 },
                            onKeyDraftChanged = {},
                            onLoadCachedModels = {},
                            onRefreshReadiness = {},
                        )
                    }
                }
            }
        }

        // Standard 100% scale on 360 dp keeps both Rung 1 and provider tiles in equal-sized 3-across rows.
        val rungOneNormal = listOf("Off", "This device", "Cloud").map { label ->
            compose.onNode(hasText(label) and isRadio)
                .performScrollTo()
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        }
        assertTrue(
            "Standard 100% scale on 360 dp should keep Rung 1 tiles in one row, tops=${rungOneNormal.map { it.top }}",
            rungOneNormal.maxOf { it.top } - rungOneNormal.minOf { it.top } < 2f,
        )
        assertTrue(
            "Standard 100% scale on 360 dp should keep Rung 1 tiles equal height, heights=${rungOneNormal.map { it.height }}",
            rungOneNormal.maxOf { it.height } - rungOneNormal.minOf { it.height } < 2f,
        )
        compose.onNode(hasText("Cloud") and isRadio).performScrollTo().performClick()
        compose.waitForIdle()
        val providerNormal = CloudProviders.map { provider ->
            compose.onNode(hasContentDescription(provider.capabilities().displayName) and isRadio)
                .performScrollTo()
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        }
        assertTrue(
            "Standard 100% scale on 360 dp should keep provider tiles in one horizontal row, tops=${providerNormal.map { it.top }}",
            providerNormal.maxOf { it.top } - providerNormal.minOf { it.top } < 2f,
        )
        assertTrue(
            "Standard 100% scale on 360 dp should keep provider tiles equal height, heights=${providerNormal.map { it.height }}",
            providerNormal.maxOf { it.height } - providerNormal.minOf { it.height } < 2f,
        )

        // At 200% font scale on both 360 dp and 320 dp narrow widths, every tile keeps full labelLarge
        // font size, grows >= min height, avoids overflow/mid-word splits, and fits inside tile bounds.
        for (w in listOf(360, 320)) {
            compose.runOnIdle {
                widthDp.value = w
                fontScale.value = 2.0f
            }
            compose.waitForIdle()

            val rungOneLabels = listOf("Off", "This device", "Cloud")
            val rungOneStackedSpans = rungOneLabels.map { label ->
                val node = compose.onNode(hasText(label) and isRadio).fetchSemanticsNode()
                node.positionInRoot.y to (node.positionInRoot.y + node.size.height)
            }
            for (i in 1 until rungOneStackedSpans.size) {
                assertTrue(
                    "Expected stacked vertical layout at ${w}dp/200% for '${rungOneLabels[i]}' " +
                        "(prevBottom=${rungOneStackedSpans[i - 1].second}, top=${rungOneStackedSpans[i].first})",
                    rungOneStackedSpans[i].first >= rungOneStackedSpans[i - 1].second,
                )
            }
            for (label in rungOneLabels) {
                val radio = compose.onNode(hasText(label) and isRadio).performScrollTo().assertIsDisplayed()
                val radioBounds = radio.fetchSemanticsNode().boundsInRoot
                val heightDp = with(compose.density) { radioBounds.height.toDp() }
                assertTrue("Expected Rung 1 '$label' at ${w}dp/200% >= 72.dp, got $heightDp", heightDp >= 72.dp)

                val textNode = compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
                val layout = textNode.textLayout()
                assertEquals(
                    "Rung 1 '$label' must keep system-scaled labelLarge fontSize without shrinking",
                    expectedLabelFontSize.value,
                    layout.layoutInput.style.fontSize.value,
                    0.01f,
                )
                assertEquals(2.0f, layout.layoutInput.density.fontScale, 0.01f)
                assertAllWordsIntact(label, layout)
                val textBounds = textNode.fetchSemanticsNode().boundsInRoot
                assertTrue(
                    "Rung 1 '$label' text clipped inside tile ($textBounds vs $radioBounds)",
                    textBounds.left >= radioBounds.left - 1f &&
                        textBounds.right <= radioBounds.right + 1f &&
                        textBounds.top >= radioBounds.top - 1f &&
                        textBounds.bottom <= radioBounds.bottom + 1f,
                )
            }

            val providerStackedSpans = CloudProviders.map { provider ->
                val node = compose.onNode(hasContentDescription(provider.capabilities().displayName) and isRadio)
                    .fetchSemanticsNode()
                node.positionInRoot.y to (node.positionInRoot.y + node.size.height)
            }
            for (i in 1 until providerStackedSpans.size) {
                val name = CloudProviders[i].capabilities().displayName
                assertTrue(
                    "Expected stacked vertical layout at ${w}dp/200% for '$name' " +
                        "(prevBottom=${providerStackedSpans[i - 1].second}, top=${providerStackedSpans[i].first})",
                    providerStackedSpans[i].first >= providerStackedSpans[i - 1].second,
                )
            }
            for (provider in CloudProviders) {
                val name = provider.capabilities().displayName
                val tile = compose.onNode(hasContentDescription(name) and isRadio).performScrollTo().assertIsDisplayed()
                val tileBounds = tile.fetchSemanticsNode().boundsInRoot
                val heightDp = with(compose.density) { tileBounds.height.toDp() }
                assertTrue("Expected provider '$name' at ${w}dp/200% >= 76.dp, got $heightDp", heightDp >= 76.dp)

                val textNode = compose.onNodeWithText(name, useUnmergedTree = true).assertIsDisplayed()
                val layout = textNode.textLayout()
                assertEquals(
                    "Provider '$name' must keep system-scaled labelLarge fontSize",
                    expectedLabelFontSize.value,
                    layout.layoutInput.style.fontSize.value,
                    0.01f,
                )
                assertEquals(2.0f, layout.layoutInput.density.fontScale, 0.01f)
                assertAllWordsIntact(name, layout)
                assertEquals("Stacked provider '$name' should fit on one unbroken line", 1, layout.lineCount)
                val textBounds = textNode.fetchSemanticsNode().boundsInRoot
                assertTrue(
                    "Provider '$name' text clipped inside tile ($textBounds vs $tileBounds)",
                    textBounds.left >= tileBounds.left - 1f &&
                        textBounds.right <= tileBounds.right + 1f &&
                        textBounds.top >= tileBounds.top - 1f &&
                        textBounds.bottom <= tileBounds.bottom + 1f,
                )
            }
        }
    }

    @Test
    fun polishHeadingsErrorsClearButtonAndModelRowSemanticsAreAccessible() {
        val writeCalls = mutableListOf<String>()
        val settingsState = mutableStateOf(
            ProviderSettingsUiState(
                loading = false,
                mode = PolishMode.PROVIDER,
                provider = Provider.OPENAI,
                model = "gpt-5.4-mini",
                configured = true,
                storedProviders = setOf(Provider.OPENAI),
                error = "Could not save model.",
                writeSequence = 0,
            ),
        )
        val discoveryState = mutableStateOf(
            ProviderDiscoveryUiState(
                provider = Provider.OPENAI,
                phase = ProviderDiscoveryUiState.Phase.LISTED,
                usedStoredKey = true,
                models = listOf(
                    DiscoveredModel("gpt-5.4-mini", "GPT-5.4 Mini", access = ModelAccess.AVAILABLE, recommended = true),
                    DiscoveredModel("gpt-4.1-mini", "GPT-4.1 Mini", access = ModelAccess.AVAILABLE, recommended = false),
                ),
            ),
        )

        compose.setContent {
            EnviousWisprTheme {
                PolishScreen(
                    settings = settingsState.value,
                    s1State = readyModel,
                    eg1State = readyModel,
                    discovery = discoveryState.value,
                    onSetMode = { 0 },
                    onSetLocalModel = { 0 },
                    onSetS1Control = { 0 },
                    onSave = { _, model, _, _ ->
                        writeCalls += model
                        val nextSeq = settingsState.value.writeSequence + 1
                        settingsState.value = settingsState.value.copy(
                            model = model,
                            error = "Could not save model.",
                            writeSequence = nextSeq,
                        )
                        nextSeq
                    },
                    onClearProvider = { 0 },
                    onCheckKey = { _, _ -> 0 },
                    onKeyDraftChanged = {},
                    onLoadCachedModels = {},
                    onRefreshReadiness = {},
                )
            }
        }

        // Section headers expose TalkBack Heading semantics.
        for (heading in listOf("1 · WHERE POLISH RUNS", "2 · PROVIDER", "3 · KEY CONNECTED", "4 · MODEL")) {
            compose.onNode(hasText(heading) and isHeading).performScrollTo().assertIsDisplayed()
        }

        // "C", "S", "A" emit zero cryptic individual stops and merge into one clear column label.
        for (letter in listOf("C", "S", "A")) {
            compose.onAllNodesWithText(letter).assertCountEquals(0)
        }
        compose.onNodeWithContentDescription("Cost, speed, accuracy").performScrollTo().assertIsDisplayed()

        // Active model Card is selected AND enabled (never announced Disabled) with RadioButton role.
        val activeCard = compose.onNode(hasText("gpt-5.4-mini") and isRadio)
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsSelected()
            .assertIsEnabled()

        // Tapping the already-active model Card is a safe no-op.
        activeCard.performClick()
        compose.waitForIdle()
        assertEquals(emptyList<String>(), writeCalls)

        // Inactive available model Card is unselected, enabled, and saves on tap (which surfaces ErrorLine liveRegion).
        val alternateCard = compose.onNode(hasText("gpt-4.1-mini") and isRadio)
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsNotSelected()
            .assertIsEnabled()
        alternateCard.performClick()
        compose.waitForIdle()
        assertEquals(listOf("gpt-4.1-mini"), writeCalls)

        compose.onNode(hasText("Could not save model.") and isPoliteLiveRegion)
            .performScrollTo()
            .assertIsDisplayed()

        // "Clear" only appears once query is non-empty, exposes Role.Button >= 48 dp, and clears query.
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("gpt")
        compose.waitForIdle()
        val clearButton = compose.onNode(hasText("Clear") and isButton).performScrollTo().assertIsDisplayed()
        val clearBounds = clearButton.fetchSemanticsNode().boundsInRoot
        val clearWidthDp = with(compose.density) { clearBounds.width.toDp() }
        val clearHeightDp = with(compose.density) { clearBounds.height.toDp() }
        assertTrue("Expected Clear width >= 48.dp, got $clearWidthDp", clearWidthDp >= 48.dp)
        assertTrue("Expected Clear height >= 48.dp, got $clearHeightDp", clearHeightDp >= 48.dp)
        clearButton.performClick()
        compose.waitForIdle()
        compose.onNode(hasText("Clear") and isButton).assertDoesNotExist()
    }

    @Test
    fun selectedAndSavedUnavailableModelsMeet45ContrastInLightAndDarkThemes() {
        val darkTheme = mutableStateOf(false)
        val savedModelId = "gpt-saved-unavailable"
        val writeCalls = mutableListOf<String>()
        val settingsState = mutableStateOf(
            ProviderSettingsUiState(
                loading = false,
                mode = PolishMode.PROVIDER,
                provider = Provider.OPENAI,
                model = savedModelId,
                configured = true,
                storedProviders = setOf(Provider.OPENAI),
            ),
        )
        val discoveryState = mutableStateOf(
            ProviderDiscoveryUiState(
                provider = Provider.OPENAI,
                phase = ProviderDiscoveryUiState.Phase.LISTED,
                usedStoredKey = true,
                models = listOf(
                    DiscoveredModel(savedModelId, "Saved Unavailable", access = ModelAccess.UNAVAILABLE, recommended = false),
                    DiscoveredModel("gpt-5.4-mini", "GPT-5.4 Mini", access = ModelAccess.AVAILABLE, recommended = true),
                ),
            ),
        )

        compose.setContent {
            EnviousWisprTheme(darkTheme = darkTheme.value) {
                PolishScreen(
                    settings = settingsState.value,
                    s1State = readyModel,
                    eg1State = readyModel,
                    discovery = discoveryState.value,
                    onSetMode = { 0 },
                    onSetLocalModel = { 0 },
                    onSetS1Control = { 0 },
                    onSave = { _, model, _, _ -> writeCalls += model; 1 },
                    onClearProvider = { 0 },
                    onCheckKey = { _, _ -> 0 },
                    onKeyDraftChanged = {},
                    onLoadCachedModels = {},
                    onRefreshReadiness = {},
                )
            }
        }

        for (dark in listOf(false, true)) {
            compose.runOnIdle { darkTheme.value = dark }
            compose.waitForIdle()

            // Saved-but-unavailable row stays visible, selected, enabled, and emits no write when tapped.
            val savedCard = compose.onNode(hasText(savedModelId) and isRadio)
                .performScrollTo()
                .assertIsDisplayed()
                .assertIsSelected()
                .assertIsEnabled()
            savedCard.performClick()
            compose.waitForIdle()
            assertEquals(emptyList<String>(), writeCalls)

            val cardBg = sampleCardBackgroundArgb(savedCard)
            val savedIdFg = compose.onNodeWithText(savedModelId, useUnmergedTree = true)
                .textLayout().layoutInput.style.color.toArgb()
            val savedNoteFg = compose.onNodeWithText("Not available with this key", useUnmergedTree = true)
                .textLayout().layoutInput.style.color.toArgb()

            val idContrast = ColorUtils.calculateContrast(savedIdFg, cardBg)
            val noteContrast = ColorUtils.calculateContrast(savedNoteFg, cardBg)
            assertTrue("Expected selected unavailable model ID contrast >= 4.5 (dark=$dark), got $idContrast", idContrast >= 4.5)
            assertTrue("Expected selected unavailable note contrast >= 4.5 (dark=$dark), got $noteContrast", noteContrast >= 4.5)

            // Also verify selected active Recommended tag contrast when switching selection onto gpt-5.4-mini.
            val recCard = compose.onNode(hasText("gpt-5.4-mini") and isRadio).performScrollTo()
            val recBg = sampleCardBackgroundArgb(recCard)
            val recTagFg = compose.onNodeWithText("Recommended", useUnmergedTree = true)
                .textLayout().layoutInput.style.color.toArgb()
            val recContrast = ColorUtils.calculateContrast(recTagFg, recBg)
            assertTrue("Expected Recommended tag contrast >= 4.5 on card (dark=$dark), got $recContrast", recContrast >= 4.5)
        }

        // Switch active selection to gpt-5.4-mini and re-verify Recommended tag on selected secondaryContainer.
        compose.runOnIdle {
            settingsState.value = settingsState.value.copy(model = "gpt-5.4-mini")
        }
        for (dark in listOf(false, true)) {
            compose.runOnIdle { darkTheme.value = dark }
            compose.waitForIdle()
            val selectedRecCard = compose.onNode(hasText("gpt-5.4-mini") and isRadio)
                .performScrollTo()
                .assertIsSelected()
            val bg = sampleCardBackgroundArgb(selectedRecCard)
            val tagFg = compose.onNodeWithText("Recommended", useUnmergedTree = true)
                .textLayout().layoutInput.style.color.toArgb()
            val contrast = ColorUtils.calculateContrast(tagFg, bg)
            assertTrue("Expected selected Recommended tag contrast >= 4.5 (dark=$dark), got $contrast", contrast >= 4.5)
        }
    }

    @Test
    fun longTypedModelIdWrapsCompletelyAt320DpAnd200PercentScale() {
        val longModelId = "org-custom/very-long-polish-model-identifier-" +
            "a".repeat(ProviderPolishClient.MAX_MODEL_CHARS - 45)
        assertEquals(ProviderPolishClient.MAX_MODEL_CHARS, longModelId.length)

        val settingsState = mutableStateOf(
            ProviderSettingsUiState(
                loading = false,
                mode = PolishMode.PROVIDER,
                provider = Provider.OPENAI,
                model = "gpt-5.4-mini",
                configured = true,
                storedProviders = setOf(Provider.OPENAI),
            ),
        )
        val discoveryState = mutableStateOf(
            ProviderDiscoveryUiState(
                provider = Provider.OPENAI,
                phase = ProviderDiscoveryUiState.Phase.LISTED,
                usedStoredKey = true,
                models = listOf(DiscoveredModel("gpt-5.4-mini", "GPT-5.4 Mini", access = ModelAccess.AVAILABLE, recommended = false)),
            ),
        )

        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 2.0f)) {
                EnviousWisprTheme {
                    Box(Modifier.width(320.dp)) {
                        PolishScreen(
                            settings = settingsState.value,
                            s1State = readyModel,
                            eg1State = readyModel,
                            discovery = discoveryState.value,
                            onSetMode = { 0 },
                            onSetLocalModel = { 0 },
                            onSetS1Control = { 0 },
                            onSave = { _, _, _, _ -> 0 },
                            onClearProvider = { 0 },
                            onCheckKey = { _, _ -> 0 },
                            onKeyDraftChanged = {},
                            onLoadCachedModels = {},
                            onRefreshReadiness = {},
                        )
                    }
                }
            }
        }

        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput(longModelId)
        compose.waitForIdle()

        val typedNode = compose.onNode(hasText(longModelId) and !hasSetTextAction(), useUnmergedTree = true)
            .performScrollTo()
            .assertIsDisplayed()
        val layout = typedNode.textLayout()
        assertFalse("Long typed model ID must not truncate or overflow", layout.hasVisualOverflow)
        val renderedText = (0 until layout.lineCount)
            .joinToString("") { line -> longModelId.substring(layout.getLineStart(line), layout.getLineEnd(line)) }
        assertEquals("Complete 256-char model ID must render across wrapped lines", longModelId, renderedText)
        assertTrue("Expected multi-line wrapping at 320dp/200% for 256-char model ID", layout.lineCount > 2)
    }
}
