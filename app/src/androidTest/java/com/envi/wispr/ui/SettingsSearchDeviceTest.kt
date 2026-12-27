package com.envi.wispr.ui

import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.envi.wispr.ui.theme.EnviousWisprTheme
import com.envi.wispr.ui.theme.brandReadyTextColor
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Product Outcome Compose UI tests for Settings Search (`PAR-099`):
 * verifies drawer search trigger -> synonym matching + `"Matches “…”"` hint -> emitted target,
 * suggestion chip + empty-state recovery, Developer gating, and narrow 360dp top-bar actions.
 * Production end-to-end navigation + section cue delivery is verified on `SettingsActivity` in
 * `AppShellNavigationTest.drawerSearchJumpsToAppearanceAndShowsSectionCue`.
 */
@RunWith(AndroidJUnit4::class)
class SettingsSearchDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun drawerSearchEmitsAppearanceTarget() {
        var landedPage by mutableStateOf<SettingsPage?>(null)
        var pickedTarget: SettingsSearchTarget? = null
        compose.setContent {
            MaterialTheme {
                val drawerState = rememberDrawerState(DrawerValue.Closed)
                val scope = rememberCoroutineScope()
                val index = remember { SettingsSearchIndex(SettingsSearchCatalog.entries) }
                var searchOpen by remember { mutableStateOf(false) }
                var query by remember { mutableStateOf("") }

                ModalNavigationDrawer(
                    drawerState = drawerState,
                    drawerContent = {
                        SettingsDrawerSheet(
                            current = landedPage,
                            developerUnlocked = false,
                            onVersionTap = {},
                            onPick = { page ->
                                landedPage = page
                                scope.launch { drawerState.close() }
                            },
                            onOpenSearch = {
                                searchOpen = true
                                scope.launch { drawerState.close() }
                            },
                        )
                    },
                ) {
                    AppScaffold(
                        destination = AppDestination.History,
                        page = landedPage?.let { PageChrome(it.title) },
                        snackbarHostState = SnackbarHostState(),
                        onOpenDrawer = { scope.launch { drawerState.open() } },
                        onBack = { landedPage = null },
                        onSelectDestination = {},
                        onStartDictation = {},
                        onFeedback = {},
                        onOpenSearch = { searchOpen = true },
                    ) { modifier ->
                        Box(modifier) {
                            Text(landedPage?.title ?: "History body")
                        }
                    }
                }

                if (searchOpen) {
                    SettingsSearchDialog(
                        index = index,
                        query = query,
                        developerUnlocked = false,
                        onQueryChange = { query = it },
                        onSelect = { result ->
                            pickedTarget = result.entry.target
                            searchOpen = false
                            query = ""
                            if (result.entry.target is SettingsSearchTarget.Page) {
                                landedPage = (result.entry.target as SettingsSearchTarget.Page).page
                            }
                        },
                        onDismiss = { searchOpen = false; query = "" },
                    )
                }
            }
        }

        compose.onNodeWithContentDescription("Open settings menu").performClick()
        compose.onNodeWithText("Search settings").assertIsDisplayed().performClick()
        compose.onNodeWithText("Open the tab or settings page for your result.").assertIsDisplayed()

        compose.onNode(hasSetTextAction() and hasText("Search settings")).performTextReplacement("dark mode")
        compose.onNodeWithText("Matches \u201Cdark mode\u201D").assertIsDisplayed()
        compose.onNodeWithText("Theme").assertIsDisplayed().performClick()

        compose.waitForIdle()
        assertEquals(SettingsSearchTarget.Page(SettingsPage.Appearance, sectionHint = "Theme"), pickedTarget)
        assertEquals(SettingsPage.Appearance, landedPage)
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        val searchButtons = compose.onAllNodesWithContentDescription("Search settings")
        val count = searchButtons.fetchSemanticsNodes().size
        assertEquals(1, (0 until count).count { searchButtons[it].isDisplayed() })
    }

    @Test
    fun suggestionChipAndEmptyStateRecoverCleanly() {
        var pickedTarget: SettingsSearchTarget? = null
        var dismissed = false
        compose.setContent {
            MaterialTheme {
                val index = remember { SettingsSearchIndex(SettingsSearchCatalog.entries) }
                var query by remember { mutableStateOf("") }
                SettingsSearchDialog(
                    index = index,
                    query = query,
                    developerUnlocked = false,
                    onQueryChange = { query = it },
                    onSelect = { pickedTarget = it.entry.target },
                    onDismiss = { dismissed = true },
                )
            }
        }

        compose.onNodeWithText("Auto-paste").performClick()
        compose.onNodeWithText("Auto-paste access (Accessibility)").assertIsDisplayed()

        compose.onNode(hasSetTextAction() and hasText("Search settings")).performTextReplacement("zzzznonexistent")
        compose.onNodeWithText("No settings match \u201Czzzznonexistent\u201D").assertIsDisplayed()
        compose.onNodeWithText("Clear search").performClick()
        compose.onNodeWithText("Open the tab or settings page for your result.").assertIsDisplayed()

        compose.onNodeWithText("Auto-paste").performClick()
        compose.onNodeWithText("Auto-paste access (Accessibility)").performClick()
        assertEquals(
            SettingsSearchTarget.Page(SettingsPage.Permissions, sectionHint = "Auto-paste access"),
            pickedTarget,
        )
        assertFalse(dismissed)
    }

    @Test
    fun developerResultsHideWhenLockedAndAppearWhenUnlocked() {
        val unlocked = mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                val index = remember { SettingsSearchIndex(SettingsSearchCatalog.entries) }
                var query by mutableStateOf("detailed log")
                SettingsSearchDialog(
                    index = index,
                    query = query,
                    developerUnlocked = unlocked.value,
                    onQueryChange = { query = it },
                    onSelect = {},
                    onDismiss = {},
                )
            }
        }

        compose.onNodeWithText("No settings match \u201Cdetailed log\u201D").assertIsDisplayed()
        compose.runOnUiThread { unlocked.value = true }
        compose.waitForIdle()
        compose.onNodeWithText("Detailed log").assertIsDisplayed()
    }

    @Test
    fun searchResultsWrapDescriptionAndBreadcrumbWithoutEllipsisAt200PercentScale() {
        val longWrapEntry = SettingsSearchEntry(
            id = "test-long-wrap-entry",
            target = SettingsSearchTarget.Tab(AppDestination.Polish),
            kind = SettingsSearchEntryKind.SETTING,
            title = "Long wrapping check",
            description = "Choose Cloud, then select a connected provider to configure OpenAI, Gemini, or Claude with your own API key, refresh cached models, and verify multiline wrapping beyond two lines on wide displays.",
            breadcrumb = "Settings · Transcription · Memory and processing · Advanced wrapping verification path",
            keywords = listOf("longwrapprobe"),
        )
        val queryState = mutableStateOf("openai")
        compose.setContent {
            EnviousWisprTheme {
                val baseDensity = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale = 2.0f)) {
                    val index = remember { SettingsSearchIndex(SettingsSearchCatalog.entries + longWrapEntry) }
                    SettingsSearchDialog(
                        index = index,
                        query = queryState.value,
                        developerUnlocked = false,
                        onQueryChange = { queryState.value = it },
                        onSelect = {},
                        onDismiss = {},
                    )
                }
            }
        }

        val headerNode = compose.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading) and hasText("Search settings"),
        )
        val closeNode = compose.onNodeWithText("Close")
        headerNode.assertIsDisplayed()
        closeNode.assertIsDisplayed()
        val headerBounds = headerNode.getUnclippedBoundsInRoot()
        val closeBounds = closeNode.getUnclippedBoundsInRoot()
        assertTrue(
            "Search header must not collide with Close button at 200% font scale (header=$headerBounds, close=$closeBounds)",
            headerBounds.right <= closeBounds.left,
        )

        val cloudEntry = SettingsSearchCatalog.entries.first { it.id == "polish-cloud-providers" }
        compose.onNode(hasScrollToKeyAction()).performScrollToKey(cloudEntry.id)
        val cloudDescriptionLayout = assertWrappedTextIntact(
            node = compose.onNodeWithText(cloudEntry.description, useUnmergedTree = true),
            expectedText = cloudEntry.description,
            label = "cloud result description",
        )
        assertTrue(
            "Real catalog search result description should wrap across multiple lines at 200% font scale (lines=${cloudDescriptionLayout.lineCount})",
            cloudDescriptionLayout.lineCount >= 2,
        )

        val memorySaverEntry = SettingsSearchCatalog.entries.first { it.id == "transcription-memory-saver" }
        compose.runOnUiThread { queryState.value = "memory saver" }
        compose.waitForIdle()
        compose.onNode(hasScrollToKeyAction()).performScrollToKey(memorySaverEntry.id)
        assertWrappedTextIntact(
            node = compose.onNode(
                hasText(memorySaverEntry.breadcrumb) and hasAnySibling(hasText(memorySaverEntry.title)),
                useUnmergedTree = true,
            ),
            expectedText = memorySaverEntry.breadcrumb,
            label = "memory saver breadcrumb",
        )

        compose.runOnUiThread { queryState.value = "longwrapprobe" }
        compose.waitForIdle()
        compose.onNode(hasScrollToKeyAction()).performScrollToKey(longWrapEntry.id)
        val longDescriptionLayout = assertWrappedTextIntact(
            node = compose.onNodeWithText(longWrapEntry.description, useUnmergedTree = true),
            expectedText = longWrapEntry.description,
            label = "long probe description",
        )
        assertTrue(
            "Long search result description must wrap beyond 2 lines at 200% font scale (lines=${longDescriptionLayout.lineCount})",
            longDescriptionLayout.lineCount > 2,
        )
        val longBreadcrumbLayout = assertWrappedTextIntact(
            node = compose.onNodeWithText(longWrapEntry.breadcrumb, useUnmergedTree = true),
            expectedText = longWrapEntry.breadcrumb,
            label = "long probe breadcrumb",
        )
        assertTrue(
            "Long search result breadcrumb must wrap beyond 1 line at 200% font scale (lines=${longBreadcrumbLayout.lineCount})",
            longBreadcrumbLayout.lineCount > 1,
        )
    }

    @Test
    fun narrow360dpTopBarShowsNavigationActions() {
        val currentPage = mutableStateOf<PageChrome?>(null)
        compose.setContent {
            EnviousWisprTheme {
                Box(Modifier.width(360.dp)) {
                    AppScaffold(
                        destination = AppDestination.Polish,
                        page = currentPage.value,
                        snackbarHostState = SnackbarHostState(),
                        onOpenDrawer = {},
                        onBack = {},
                        onSelectDestination = {},
                        onStartDictation = {},
                        onFeedback = {},
                        topBarBadge = {
                            PolishStatusBadge(PolishStatusChip(PolishStatusKind.OPENAI, "OpenAI", PolishStatusDot.GREEN))
                        },
                        onOpenSearch = {},
                    ) { modifier ->
                        Box(modifier) { Text("Body") }
                    }
                }
            }
        }

        compose.onNode(
            hasText("AI Polish") and !SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab),
        ).assertIsDisplayed()
        compose.onNodeWithContentDescription("Start dictation").assertIsDisplayed()

        compose.runOnUiThread { currentPage.value = PageChrome(SettingsPage.Licenses.title) }
        compose.waitForIdle()
        compose.onNodeWithText(SettingsPage.Licenses.title).assertIsDisplayed()
        compose.onNodeWithContentDescription("Search settings").assertIsDisplayed()
        compose.onNodeWithContentDescription("Send feedback").assertIsDisplayed()
    }

    @Test
    fun polishStatusBadge200PercentScaleKeepsAiPolishReadableAndMeetsLightDarkContrast() {
        var lightGreen = Color.Unspecified
        var lightSurface = Color.Unspecified
        var lightError = Color.Unspecified
        var lightOutline = Color.Unspecified
        var darkGreen = Color.Unspecified
        var darkSurface = Color.Unspecified
        var darkError = Color.Unspecified
        var darkOutline = Color.Unspecified

        val activeChip = mutableStateOf(
            PolishStatusChip(
                kind = PolishStatusKind.LOCAL,
                label = "EG-1 Micro",
                dot = PolishStatusDot.GREEN,
            ),
        )
        compose.setContent {
            EnviousWisprTheme(darkTheme = false) {
                lightGreen = brandReadyTextColor()
                lightSurface = MaterialTheme.colorScheme.surfaceVariant
                lightError = MaterialTheme.colorScheme.error
                lightOutline = MaterialTheme.colorScheme.outline
            }
            EnviousWisprTheme(darkTheme = true) {
                darkGreen = brandReadyTextColor()
                darkSurface = MaterialTheme.colorScheme.surfaceVariant
                darkError = MaterialTheme.colorScheme.error
                darkOutline = MaterialTheme.colorScheme.outline
            }
            EnviousWisprTheme(darkTheme = false) {
                val baseDensity = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale = 2.0f)) {
                    Box(Modifier.width(360.dp)) {
                        AppScaffold(
                            destination = AppDestination.Polish,
                            page = null,
                            snackbarHostState = SnackbarHostState(),
                            onOpenDrawer = {},
                            onBack = {},
                            onSelectDestination = {},
                            onStartDictation = {},
                            onFeedback = {},
                            topBarBadge = {
                                PolishStatusBadge(
                                    activeChip.value,
                                    modifier = Modifier.testTag("polish_status_badge"),
                                )
                            },
                        ) { modifier ->
                            Box(modifier) { Text("Body") }
                        }
                    }
                }
            }
        }

        assertTrue("Light GREEN contrast must be >= 4.5:1", wcagContrastRatio(lightGreen, lightSurface) >= 4.5f)
        assertTrue("Light RED contrast must be >= 4.5:1", wcagContrastRatio(lightError, lightSurface) >= 4.5f)
        assertTrue("Light NEUTRAL outline contrast must be >= 3.0:1", wcagContrastRatio(lightOutline, lightSurface) >= 3.0f)
        assertTrue("Dark GREEN contrast must be >= 4.5:1", wcagContrastRatio(darkGreen, darkSurface) >= 4.5f)
        assertTrue("Dark RED contrast must be >= 4.5:1", wcagContrastRatio(darkError, darkSurface) >= 4.5f)
        assertTrue("Dark NEUTRAL outline contrast must be >= 3.0:1", wcagContrastRatio(darkOutline, darkSurface) >= 3.0f)

        val titleNode = compose.onNode(
            hasText("AI Polish") and !SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab),
        )
        titleNode.assertIsDisplayed()
        compose.onNodeWithContentDescription("Start dictation").assertIsDisplayed()

        val badgeNode = compose.onNodeWithTag("polish_status_badge")
        badgeNode.assertIsDisplayed()
        badgeNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Ready"))

        val titleBounds = titleNode.getUnclippedBoundsInRoot()
        val badgeBounds = badgeNode.getUnclippedBoundsInRoot()
        assertTrue("Badge must not collide with AI Polish title", badgeBounds.top >= titleBounds.bottom)
        assertTrue("200%-scale monogram must expand beyond 18dp without clipping", badgeBounds.bottom - badgeBounds.top >= 24.dp)

        compose.runOnUiThread {
            activeChip.value = PolishStatusChip(PolishStatusKind.OFF, "Polish off", PolishStatusDot.NEUTRAL, "Not active")
        }
        compose.waitForIdle()
        badgeNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Not active"))

        compose.runOnUiThread {
            activeChip.value = PolishStatusChip(PolishStatusKind.OFF, "Cloud, not set up", PolishStatusDot.NEUTRAL, "Not ready")
        }
        compose.waitForIdle()
        badgeNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Not ready"))

        compose.runOnUiThread {
            activeChip.value = PolishStatusChip(PolishStatusKind.OPENAI, "gpt-5.4-mini", PolishStatusDot.RED)
        }
        compose.waitForIdle()
        badgeNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Needs setup"))
    }

    @Test
    @Suppress("DEPRECATION")
    fun appScaffoldAppliesImePaddingWithoutDoublePaddingUnderAdjustResize() {
        var bottomFieldBottomWithoutIme = Float.NaN
        var bottomFieldBottomWithIme = Float.NaN
        var scaffoldBottomPx = 0f
        var rootViewRef: android.view.View? = null
        val density = compose.density.density

        compose.runOnUiThread {
            compose.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        compose.setContent {
            rootViewRef = LocalView.current
            EnviousWisprTheme {
                AppScaffold(
                    destination = AppDestination.Dictionary,
                    page = null,
                    snackbarHostState = SnackbarHostState(),
                    onOpenDrawer = {},
                    onBack = {},
                    onSelectDestination = {},
                    onStartDictation = {},
                    onFeedback = {},
                ) { contentModifier ->
                    Box(
                        modifier = contentModifier
                            .fillMaxSize()
                            .onGloballyPositioned { coords ->
                                scaffoldBottomPx = coords.boundsInRoot().bottom
                            },
                    ) {
                        Text(
                            "Bottom editor",
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .fillMaxWidth()
                                .padding(8.dp)
                                .testTag("ime_bottom_editor"),
                        )
                    }
                }
            }
        }

        compose.waitForIdle()
        val editorNode = compose.onNodeWithTag("ime_bottom_editor")
        bottomFieldBottomWithoutIme = editorNode.getUnclippedBoundsInRoot().bottom.value * density

        val navBottomPx = (48 * density).toInt()
        val imeHeightPx = (320 * density).toInt()
        compose.runOnUiThread {
            val view = rootViewRef!!
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, navBottomPx))
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, imeHeightPx))
                .build()
            ViewCompat.dispatchApplyWindowInsets(view.rootView, insets)
        }
        compose.waitForIdle()
        bottomFieldBottomWithIme = editorNode.getUnclippedBoundsInRoot().bottom.value * density

        assertTrue(
            "imePadding must lift bottom content up when IME opens (before=$bottomFieldBottomWithoutIme, after=$bottomFieldBottomWithIme, scaffoldBottom=$scaffoldBottomPx)",
            bottomFieldBottomWithIme < bottomFieldBottomWithoutIme - (100f * density),
        )
    }

    private fun assertWrappedTextIntact(
        node: SemanticsNodeInteraction,
        expectedText: String,
        label: String,
    ): TextLayoutResult {
        node.assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        val gotLayout = node
            .fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult]
            .action
            ?.invoke(layouts)
        assertTrue("Expected TextLayoutResult for $label", gotLayout == true && layouts.isNotEmpty())
        val layout = layouts.first()
        // Measure line bounds directly rather than `layout.hasVisualOverflow` (Compose 1.10.4 ParagraphLayoutCache false positive).
        assertFalse("Expected zero vertical overflow for $label", layout.didOverflowHeight)
        val lineRights = (0 until layout.lineCount).map { layout.getLineRight(it) }
        assertTrue(
            "Expected rendered lines within Text width (${layout.size.width}) for $label, lineRights=$lineRights",
            lineRights.all { it <= layout.size.width + 1f },
        )
        assertFalse(
            "Expected no ellipsized lines for $label",
            (0 until layout.lineCount).any { layout.isLineEllipsized(it) },
        )
        assertEquals(
            "Expected full text without truncation for $label",
            expectedText.length,
            layout.getLineEnd(layout.lineCount - 1),
        )
        assertEquals(
            "Expected $label to preserve full text content",
            expectedText,
            layout.layoutInput.text.text,
        )
        return layout
    }

    private fun wcagContrastRatio(a: Color, b: Color): Float {
        val la = a.luminance()
        val lb = b.luminance()
        val lighter = maxOf(la, lb)
        val darker = minOf(la, lb)
        return (lighter + 0.05f) / (darker + 0.05f)
    }
}
