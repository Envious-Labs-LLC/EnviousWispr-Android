package com.envi.wispr.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.envi.wispr.paste.AutoPasteAvailability
import com.envi.wispr.paste.BubbleLook
import com.envi.wispr.ui.theme.EnviousWisprTheme
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WhatsNewBadgeAndReduceMotionDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** Product outcome. A normal reconnect must never ask someone to fix a disabled service. */
    @Test fun permissionsRowAnnouncesUnexpectedLossAndClearsItOnReconnect() {
        val availability = mutableStateOf(AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY)
        var opened: SettingsPage? = null
        compose.setContent {
            MaterialTheme {
                SettingsDrawerSheet(
                    current = null,
                    developerUnlocked = false,
                    autoPaste = availability.value,
                    onVersionTap = {},
                    onPick = { opened = it },
                )
            }
        }
        val warning = hasText("Permissions") and hasText("Auto-paste off") and hasClickAction()
        compose.onNode(warning).performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(SettingsPage.Permissions, opened) }
        for (next in listOf(AutoPasteAvailability.PERMITTED_NOT_RUNNING, AutoPasteAvailability.LIVE,
            AutoPasteAvailability.NOT_PERMITTED)) {
            availability.value = next
            compose.onNodeWithText("Permissions").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Auto-paste off").assertDoesNotExist()
        }
    }

    @Test fun unreadWhatsNewBadgeShowsInTopBarAndDrawerThenClearsWhenOpened() {
        val unread = mutableStateOf(true)
        val openPage = mutableStateOf<SettingsPage?>(null)
        var markedSeen = 0
        compose.setContent {
            MaterialTheme {
                val drawerState = rememberDrawerState(DrawerValue.Closed)
                val scope = rememberCoroutineScope()
                ModalNavigationDrawer(
                    drawerState = drawerState,
                    drawerContent = {
                        SettingsDrawerSheet(
                            current = openPage.value,
                            developerUnlocked = false,
                            hasUnreadWhatsNew = unread.value,
                            onVersionTap = {},
                            onPick = { page ->
                                openPage.value = page
                                scope.launch { drawerState.close() }
                            },
                        )
                    },
                ) {
                    AppScaffold(
                        destination = AppDestination.History,
                        page = openPage.value?.let { PageChrome(it.title) },
                        snackbarHostState = SnackbarHostState(),
                        onOpenDrawer = { scope.launch { drawerState.open() } },
                        onBack = { openPage.value = null },
                        onSelectDestination = {},
                        onStartDictation = {},
                        onFeedback = {},
                        hasUnreadWhatsNew = unread.value,
                    ) { _ ->
                        if (openPage.value == SettingsPage.WhatsNew) {
                            WhatsNewPage(onSeen = {
                                markedSeen++
                                unread.value = false
                            })
                        } else {
                            Text("History stub")
                        }
                    }
                }
            }
        }

        val hasUnreadState = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "New release notes")
        val noUnreadState = SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)

        compose.onNodeWithContentDescription("Open settings menu").assert(hasUnreadState).performClick()
        compose.onNodeWithText("What's New").performScrollTo().assert(hasUnreadState).performClick()
        compose.onNodeWithText("Check for updates on Google Play").assertIsDisplayed()
        compose.waitForIdle()
        assertEquals(1, markedSeen)
        assertEquals(false, unread.value)

        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Open settings menu").assert(noUnreadState)
    }

    @Test fun onboardingDemoStepsThroughSettledScenesUnderReduceMotion() {
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalReducedMotionOverride provides true) {
                    val palette = DemoPalette(
                        background = MaterialTheme.colorScheme.background,
                        surface = MaterialTheme.colorScheme.surface,
                        foreground = MaterialTheme.colorScheme.onBackground,
                        muted = MaterialTheme.colorScheme.onSurfaceVariant,
                        accent = MaterialTheme.colorScheme.primary,
                        border = MaterialTheme.colorScheme.outlineVariant,
                    )
                    OnboardingDemo(
                        icons = emptyList(),
                        look = BubbleLook.DEFAULT,
                        palette = palette,
                        onFinished = {},
                    )
                }
            }
        }

        compose.onNodeWithText("Works in compatible apps with a text box.").assertIsDisplayed()
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("It appears whenever a text box is active.").assertIsDisplayed()
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Drag it to the side you like.").assertIsDisplayed()
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("It comes in three looks.").assertIsDisplayed()
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText(DemoScript.TAP_EMAIL).assertIsDisplayed()
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithText("It comes in three looks.").assertIsDisplayed()
    }

    @Test fun manualPauseSurvivesReduceMotionToggleInWelcomeStory() {
        val override = mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalReducedMotionOverride provides override.value) {
                    OnboardingWelcomeStory(
                        surface = MaterialTheme.colorScheme.surface,
                        foreground = MaterialTheme.colorScheme.onBackground,
                        muted = MaterialTheme.colorScheme.onSurfaceVariant,
                        accent = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }

        compose.onNodeWithText("Pause").assertIsDisplayed().performClick()
        compose.onNodeWithText("Play").assertIsDisplayed()
        override.value = true
        compose.waitForIdle()
        compose.onNodeWithText("Play").assertIsDisplayed()
        override.value = false
        compose.waitForIdle()
        compose.onNodeWithText("Play").assertIsDisplayed()
    }

    @Test fun compactViewportKeepsBubbleInstructionsVisibleUnderReduceMotion() {
        compose.setContent {
            MaterialTheme {
                val baseConfig = androidx.compose.ui.platform.LocalConfiguration.current
                val compactConfig = android.content.res.Configuration(baseConfig).apply { screenHeightDp = 420 }
                CompositionLocalProvider(
                    androidx.compose.ui.platform.LocalConfiguration provides compactConfig,
                    LocalReducedMotionOverride provides true,
                ) {
                    val palette = DemoPalette(
                        background = MaterialTheme.colorScheme.background,
                        surface = MaterialTheme.colorScheme.surface,
                        foreground = MaterialTheme.colorScheme.onBackground,
                        muted = MaterialTheme.colorScheme.onSurfaceVariant,
                        accent = MaterialTheme.colorScheme.primary,
                        border = MaterialTheme.colorScheme.outlineVariant,
                    )
                    OnboardingDemo(
                        icons = emptyList(),
                        look = BubbleLook.DEFAULT,
                        palette = palette,
                        onFinished = {},
                    )
                }
            }
        }

        compose.onNodeWithText("Messages, notes, search, and more.").assertIsDisplayed()
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("It appears whenever a text box is active.").assertIsDisplayed()
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Drag it to the side you like.").assertIsDisplayed()
    }

    @Test fun onboardingDemoSwitchAccessPauseStopsAutoAdvanceAndStepsToPractice() {
        var finished = 0
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(
                        LocalReducedMotionOverride provides false,
                        LocalTouchExplorationOverride provides false,
                    ) {
                        val palette = DemoPalette(
                            background = MaterialTheme.colorScheme.background,
                            surface = MaterialTheme.colorScheme.surface,
                            foreground = MaterialTheme.colorScheme.onBackground,
                            muted = MaterialTheme.colorScheme.onSurfaceVariant,
                            accent = MaterialTheme.colorScheme.primary,
                            border = MaterialTheme.colorScheme.outlineVariant,
                        )
                        OnboardingDemo(
                            icons = emptyList(),
                            look = BubbleLook.DEFAULT,
                            palette = palette,
                            onFinished = { finished++ },
                        )
                    }
                }
            }

            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            val pauseNode = compose.onNodeWithText("Pause")
            pauseNode.assertIsDisplayed()
            val pauseBounds = pauseNode.getUnclippedBoundsInRoot()
            assertTrue("Pause target height must be >= 48dp", pauseBounds.bottom - pauseBounds.top >= 48.dp)
            pauseNode.performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()

            compose.mainClock.advanceTimeBy(30_000L)
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertEquals("Paused demo must never auto-advance to Practice", 0, finished)

            compose.onNodeWithText("Play").assertIsDisplayed()
            repeat(DemoScript.staticSteps.lastIndex) {
                compose.onNodeWithText("Next").performClick()
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }
            compose.onNodeWithText("Practice").performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertEquals(1, finished)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun onboardingDemoTouchExplorationAutoPausesAndHidesDecorativeNodes() {
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalReducedMotionOverride provides false,
                    LocalTouchExplorationOverride provides true,
                ) {
                    val palette = DemoPalette(
                        background = MaterialTheme.colorScheme.background,
                        surface = MaterialTheme.colorScheme.surface,
                        foreground = MaterialTheme.colorScheme.onBackground,
                        muted = MaterialTheme.colorScheme.onSurfaceVariant,
                        accent = MaterialTheme.colorScheme.primary,
                        border = MaterialTheme.colorScheme.outlineVariant,
                    )
                    OnboardingDemo(
                        icons = emptyList(),
                        look = BubbleLook.DEFAULT,
                        palette = palette,
                        onFinished = {},
                    )
                }
            }
        }

        compose.onNodeWithText("Play").assertIsDisplayed()
        compose.onNodeWithContentDescription("Scene 1 of 5").assertIsDisplayed()
        val decorativeLabels = listOf(
            "ANY TEXT BOX",
            "Start here",
            "99+ apps. One button.",
            "EnviousWispr lips",
        )
        for (text in decorativeLabels) {
            val exposed = compose.onAllNodes(hasText(text, substring = true) or hasContentDescription(text, substring = true))
                .fetchSemanticsNodes()
                .filterNot { it.isHiddenFromTalkBack() }
            assertTrue("Decorative node '$text' must not be visible to TalkBack", exposed.isEmpty())
        }

        // Advance to TAP scene and assert fake Gmail & QWERTY nodes are hidden while TAP_EMAIL stays testable.
        repeat(DemoScript.staticStepIndex(DemoScript.settledElapsed(DemoScene.TAP))) {
            compose.onNodeWithText("Next").performClick()
            compose.waitForIdle()
        }
        compose.onNodeWithText(DemoScript.TAP_EMAIL).assertIsDisplayed()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.HideFromAccessibility))
        for (fakeUiText in listOf("Priya Shah", "Our call this week", "QWERTY", "?123")) {
            val exposed = compose.onAllNodes(hasText(fakeUiText, substring = true) or hasContentDescription(fakeUiText, substring = true))
                .fetchSemanticsNodes()
                .filterNot { it.isHiddenFromTalkBack() }
            assertTrue("Fake Gmail/keyboard text '$fakeUiText' must not be exposed to TalkBack", exposed.isEmpty())
        }

        val clickables = compose.onAllNodes(hasClickAction()).fetchSemanticsNodes()
            .filterNot { it.isHiddenFromTalkBack() }
        for (node in clickables) {
            val heightPx = node.boundsInRoot.height
            assertTrue("Exposed clickable height $heightPx must be >= 48dp", heightPx >= with(compose.density) { 48.dp.toPx() } - 0.5f)
        }
    }

    @Test fun onboardingWelcomeStoryTouchExplorationPausesAndDotsExposeSlideSemantics() {
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalReducedMotionOverride provides false,
                    LocalTouchExplorationOverride provides true,
                ) {
                    OnboardingWelcomeStory(
                        surface = MaterialTheme.colorScheme.surface,
                        foreground = MaterialTheme.colorScheme.onBackground,
                        muted = MaterialTheme.colorScheme.onSurfaceVariant,
                        accent = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }

        compose.onNodeWithText("Play").assertIsDisplayed()
        compose.onAllNodesWithText("●").assertCountEquals(0)
        compose.onAllNodesWithText("○").assertCountEquals(0)

        val slide1 = compose.onNodeWithContentDescription("Slide 1 of 4: On your device. On your terms.")
        slide1.assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
        val slide3 = compose.onNodeWithContentDescription("Slide 3 of 4: Say it. Send it.")
        slide3.assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, false))
        val slide3Bounds = slide3.getUnclippedBoundsInRoot()
        assertTrue("Welcome dot width must be >= 48dp", slide3Bounds.right - slide3Bounds.left >= 48.dp)
        assertTrue("Welcome dot height must be >= 48dp", slide3Bounds.bottom - slide3Bounds.top >= 48.dp)

        slide3.performClick()
        compose.waitForIdle()
        slide3.assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
    }

    @Test fun enablingSecondAccessibilitySettingCancelsPlayOverrideInDemoAndWelcomeStory() {
        val reducedDemo = mutableStateOf(true)
        val touchDemo = mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalReducedMotionOverride provides reducedDemo.value,
                    LocalTouchExplorationOverride provides touchDemo.value,
                ) {
                    val palette = DemoPalette(
                        background = MaterialTheme.colorScheme.background,
                        surface = MaterialTheme.colorScheme.surface,
                        foreground = MaterialTheme.colorScheme.onBackground,
                        muted = MaterialTheme.colorScheme.onSurfaceVariant,
                        accent = MaterialTheme.colorScheme.primary,
                        border = MaterialTheme.colorScheme.outlineVariant,
                    )
                    OnboardingDemo(
                        icons = emptyList(),
                        look = BubbleLook.DEFAULT,
                        palette = palette,
                        onFinished = {},
                    )
                }
            }
        }

        compose.onNodeWithText("Play").performClick()
        compose.onNodeWithText("Pause").assertIsDisplayed()
        touchDemo.value = true
        compose.waitForIdle()
        compose.onNodeWithText("Play").assertIsDisplayed()

        // Reverse order: TalkBack already active, user taps Play, then Reduce Motion enables.
        reducedDemo.value = false
        compose.waitForIdle()
        compose.onNodeWithText("Play").performClick()
        compose.onNodeWithText("Pause").assertIsDisplayed()
        reducedDemo.value = true
        compose.waitForIdle()
        compose.onNodeWithText("Play").assertIsDisplayed()
    }

    @Test fun enablingSecondAccessibilitySettingCancelsPlayOverrideInWelcomeStory() {
        val reducedStory = mutableStateOf(true)
        val touchStory = mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalReducedMotionOverride provides reducedStory.value,
                    LocalTouchExplorationOverride provides touchStory.value,
                ) {
                    OnboardingWelcomeStory(
                        surface = MaterialTheme.colorScheme.surface,
                        foreground = MaterialTheme.colorScheme.onBackground,
                        muted = MaterialTheme.colorScheme.onSurfaceVariant,
                        accent = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }

        compose.onNodeWithText("Play").performClick()
        compose.onNodeWithText("Pause").assertIsDisplayed()
        touchStory.value = true
        compose.waitForIdle()
        compose.onNodeWithText("Play").assertIsDisplayed()
    }

    @Test fun navigationTabsReadOnceWrap2x2At200ScaleDrawerAndGroupsExposeHeadingsAnd48DpVersion() {
        lateinit var openDrawer: () -> Unit
        compose.setContent {
            EnviousWisprTheme {
                val baseDensity = LocalDensity.current
                val drawerState = rememberDrawerState(DrawerValue.Closed)
                val scope = rememberCoroutineScope()
                openDrawer = { scope.launch { drawerState.open() } }
                CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale = 2.0f)) {
                    Box(Modifier.width(320.dp)) {
                        ModalNavigationDrawer(
                            drawerState = drawerState,
                            drawerContent = {
                                SettingsDrawerSheet(
                                    current = null,
                                    developerUnlocked = false,
                                    onVersionTap = {},
                                    onPick = {},
                                )
                            },
                        ) {
                            AppScaffold(
                                destination = AppDestination.History,
                                page = null,
                                snackbarHostState = SnackbarHostState(),
                                onOpenDrawer = {},
                                onBack = {},
                                onSelectDestination = {},
                                onStartDictation = {},
                                onFeedback = {},
                            ) { modifier ->
                                Column(modifier) {
                                    SettingsGroup("Capture") {
                                        ReadinessChip("Auto paste", ready = true, description = "Ready")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Single spoken tab labels & 2x2 grid at 200% font scale (row 1: History, Dictionary; row 2: Transcription, AI Polish).
        for (dest in AppDestination.entries) {
            val tabMatcher = (hasText(dest.label) or hasContentDescription(dest.label)) and
                SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
            compose.onAllNodes(tabMatcher).assertCountEquals(1)
            val tabChildrenWithDuplicateLabel = compose.onAllNodes(
                hasContentDescription(dest.label) and !SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab),
            ).fetchSemanticsNodes()
            assertTrue("Icon inside tab '${dest.label}' must not emit a duplicate contentDescription", tabChildrenWithDuplicateLabel.isEmpty())
        }
        val historyBounds = compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab) and hasText("History")).getUnclippedBoundsInRoot()
        val dictBounds = compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab) and hasText("Dictionary")).getUnclippedBoundsInRoot()
        val transBounds = compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab) and hasText("Transcription")).getUnclippedBoundsInRoot()
        assertTrue("Dictionary tab must sit beside History in row 1", dictBounds.left > historyBounds.right - 4.dp)
        assertTrue("Transcription tab must wrap to row 2 below History at 200% scale", transBounds.top >= historyBounds.bottom - 4.dp)

        // Start dictation button suppresses redundant "Microphone" descendant description.
        val redundantMic = compose.onAllNodes(hasContentDescription("Microphone")).fetchSemanticsNodes()
        assertTrue("Start dictation icon must not emit redundant Microphone description", redundantMic.isEmpty())

        // SettingsGroup heading + merged ReadinessChip.
        compose.onNode(hasText("Capture") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertIsDisplayed()
        compose.onAllNodes(hasContentDescription("Ready")).assertCountEquals(1)
        val readinessNode = compose.onNode(hasText("Auto paste") and hasContentDescription("Ready"))
        readinessNode.assertIsDisplayed()
        assertEquals("ReadinessChip must merge StatusDot into a single focus stop", 0, readinessNode.fetchSemanticsNode().children.size)

        // Open drawer and check drawer group heading + >= 48dp version row target.
        compose.runOnUiThread { openDrawer() }
        compose.waitForIdle()
        compose.onNode(
            hasText(SettingsPageGroup.APP.heading) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading),
        ).performScrollTo().assertIsDisplayed()
        val versionClickable = compose.onNode(hasClickAction() and hasText("Version ", substring = true))
        versionClickable.performScrollTo()
        val versionBounds = versionClickable.getUnclippedBoundsInRoot()
        assertTrue("Drawer version tap target height must be >= 48dp", versionBounds.bottom - versionBounds.top >= 48.dp)
    }

    private fun SemanticsNode.isHiddenFromTalkBack(): Boolean =
        config.contains(SemanticsProperties.HideFromAccessibility)
}
