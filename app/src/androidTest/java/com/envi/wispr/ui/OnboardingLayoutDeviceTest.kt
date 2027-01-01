package com.envi.wispr.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.systemBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import kotlinx.coroutines.flow.first
import org.junit.Before
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.envi.wispr.paste.AutoPasteAvailability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.util.concurrent.atomic.AtomicReference
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Product Outcome: a short setup window must not hide the permission actions or its way out. */
@RunWith(AndroidJUnit4::class)
class OnboardingLayoutDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @Before fun matchProductionWindowInsets() { compose.runOnUiThread { compose.activity.enableEdgeToEdge(); compose.activity.window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE) } }
    private val modelsReady = AppReadiness(
        speechModelReady = true,
        speechEnginesReady = setOf(com.envi.wispr.asr.SpeechEngine.PARAKEET),
        polishModelReady = true,
        onboardingPolishModelReady = true,
        modelsChecked = true,
    )

    @Test fun replayStartsFreshAndReturnsToPermissionsWithoutSavingTheRecommendation() {
        val restoration = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        val ready = modelsReady.copy(microphoneGranted = true, notificationsGranted = true)
        val access = AutoPasteAvailability.LIVE
        val prefs = com.envi.wispr.settings.AppPreferences(compose.activity)
        val provider = com.envi.wispr.providers.ProviderConfigurationRepository(compose.activity)
        fun snapshot() = kotlinx.coroutines.runBlocking { prefs.authoritativeState.first() to provider.setupPolish() }
        val before = snapshot()
        restoration.setContent {
            val replay = androidx.lifecycle.viewmodel.compose.viewModel<OnboardingReplaySession>()
            com.envi.wispr.ui.theme.EnviousWisprTheme {
                if (replay.step != null) {
                    // Pause the demo so the test clock cannot advance to Practice before the Skip tap.
                    CompositionLocalProvider(LocalReducedMotionOverride provides true) {
                        OnboardingReplay(replay, SetupModels(), ready, access, com.envi.wispr.paste.BubbleLook.DEFAULT,
                            PermissionActions({}, {}, {}, {}))
                    }
                } else {
                    PermissionsPage(readiness = ready, autoPaste = access, onboardingComplete = true,
                        onContinueSetup = { error("Replay must never resume initial setup") },
                        onReplay = replay::open, onOpenTab = {},
                        onRequestMicrophone = {}, onRequestNotifications = {}, onOpenAccessibility = {}, onOpenAppInfo = {})
                }
            }
        }
        val start = compose.onNodeWithText("Replay onboarding")
        start.performScrollTo().performClick()
        compose.onNodeWithText("Get Started!").performClick()
        val selector = hasText("Main language") or hasText("Choose language")
        compose.waitUntil(15_000) { compose.onAllNodes(selector).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(selector).performScrollTo().performClick()
        compose.onNodeWithText("Japanese").performScrollTo().performClick()
        compose.onNodeWithText("Cohere Small ·", substring = true).performScrollTo().assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Japanese ▾").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Continue with current models").performClick()
        compose.onNodeWithText("See how it works").performClick()
        compose.onNodeWithText("Skip to practice").performClick()
        compose.onNodeWithText("Skip practice").assertIsDisplayed().performClick()
        assertEquals(before, snapshot())
        start.performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("Get Started!").assertIsDisplayed()
    }

    @Test fun getStartedLetsMeChangeLanguageBeforeDownloading() {
        compose.setContent {
            MaterialTheme {
                OnboardingScreen(step = OnboardingStage.WELCOME.ordinal, readiness = AppReadiness(),
                    autoPaste = AutoPasteAvailability.NOT_PERMITTED, onStepChange = {}, onAdvance = { _, _ -> },
                    onDismiss = {}, onRequestMicrophone = {}, onRequestNotifications = {},
                    onOpenAccessibility = {}, onComplete = {})
            }
        }
        compose.onNodeWithText("Get Started!").performClick()
        val selector = hasText("Main language") or hasText("Choose language")
        compose.waitUntil(15_000) { compose.onAllNodes(selector).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(selector).performScrollTo().performClick()
        compose.onNodeWithText("Japanese").performScrollTo().performClick()
        compose.onNodeWithText("Cohere Small ·", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Main language").performScrollTo().performClick()
        compose.onNodeWithText("Bulgarian").performScrollTo().performClick()
        compose.onNodeWithText("Parakeet Ultra ·", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Speech detection stays automatic.").performScrollTo().assertIsDisplayed()
    }

    @Test fun pausedWelcomeKeepsItsSlideWhenTheTwoColumnsCollapse() {
        val wide = mutableStateOf(true)
        val restoration = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        restoration.setContent {
            val window = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize
            val density = if (wide.value) minOf(window.width / 1024f, window.height / 640f) else window.width / 480f
            CompositionLocalProvider(LocalDensity provides Density(density),
                LocalReducedMotionOverride provides false, LocalTouchExplorationOverride provides false) {
                MaterialTheme {
                    OnboardingScreen(step = OnboardingStage.WELCOME.ordinal, readiness = AppReadiness(),
                        autoPaste = AutoPasteAvailability.NOT_PERMITTED, onStepChange = {}, onAdvance = { _, _ -> },
                        onDismiss = {}, onRequestMicrophone = {}, onRequestNotifications = {},
                        onOpenAccessibility = {}, onComplete = {})
                }
            }
        }
        compose.onNodeWithText("Pause").performClick()
        compose.onNodeWithContentDescription("Slide 3 of 4: Say it. Send it.").performClick()
        compose.runOnIdle { wide.value = false }
        compose.onNodeWithText("Play").assertExists()
        compose.onNodeWithText("Say it. Send it.").assertExists()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Play").assertExists()
        compose.onNodeWithText("Say it. Send it.").assertExists()
    }

    @Test fun allThreeGrantActionsAndDismissWorkInAShortViewport() {
        val called = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                val bars = WindowInsets.systemBars.asPaddingValues()
                Box(Modifier.fillMaxWidth().requiredHeight(280.dp + bars.calculateTopPadding() + bars.calculateBottomPadding() + 28.dp)) {
                    OnboardingScreen(
                        step = OnboardingStage.PERMISSIONS.ordinal,
                        readiness = modelsReady,
                        autoPaste = AutoPasteAvailability.NOT_PERMITTED,
                        onStepChange = {}, onAdvance = { _, _ -> }, onDismiss = { called += "dismiss" },
                        onRequestMicrophone = { called += "microphone" },
                        onRequestNotifications = { called += "notifications" },
                        onOpenAccessibility = { called += "accessibility" }, onComplete = {},
                    )
                }
            }
        }
        for (title in listOf("Microphone", "Accessibility", "Notifications")) {
            compose.onNodeWithContentDescription("Grant $title").performScrollTo().assertIsDisplayed().performClick()
        }
        compose.onNodeWithText("See how it works").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("Set up later").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf("microphone", "accessibility", "notifications", "dismiss"), called) }
    }

    @Test fun permissionActionsRemainReachableAcrossTheHeightBoundaryAndLargerText() {
        val height = mutableStateOf(559)
        val fontScale = mutableStateOf(1f)
        compose.setContent {
            val current = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(current.density, fontScale.value)) {
                MaterialTheme {
                    val bars = WindowInsets.systemBars.asPaddingValues()
                    Box(Modifier.fillMaxWidth().requiredHeight(height.value.dp + bars.calculateTopPadding() + bars.calculateBottomPadding() + 28.dp)) {
                        OnboardingScreen(
                            step = OnboardingStage.PERMISSIONS.ordinal,
                            readiness = modelsReady.copy(microphoneGranted = true, notificationsGranted = true),
                            autoPaste = AutoPasteAvailability.PERMITTED_NOT_RUNNING,
                            onStepChange = {}, onAdvance = { _, _ -> }, onDismiss = {}, onRequestMicrophone = {},
                            onRequestNotifications = {}, onOpenAccessibility = {}, onComplete = {},
                        )
                    }
                }
            }
        }
        for (h in listOf(559, 560, 561, 280)) {
            compose.runOnIdle { height.value = h; fontScale.value = if (h == 280) 1.5f else 1f }
            compose.onNodeWithContentDescription("Reconnect Accessibility").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("See how it works").assertIsNotEnabled()
            val footer = compose.onNodeWithText("Set up later")
            if (h < 560) footer.performScrollTo()
            footer.assertIsDisplayed()
        }
    }
    /** Test the initial fold, before scrolling or moving focus can bring the button into view. */
    @Test fun landscapeTabletShowsTheWholeWelcomeActionBeforeScrolling() {
        val viewport = AtomicReference<androidx.compose.ui.unit.IntSize>()
        compose.setContent {
            val window = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize
            val density = minOf(window.width / 1024f, window.height / 640f)
            CompositionLocalProvider(LocalDensity provides Density(density)) {
                MaterialTheme {
                    Box(Modifier.size(1024.dp, 640.dp).onSizeChanged { viewport.set(it) }) {
                        OnboardingScreen(step = OnboardingStage.WELCOME.ordinal,
                            readiness = AppReadiness(), autoPaste = AutoPasteAvailability.NOT_PERMITTED,
                            onStepChange = {}, onAdvance = { _, _ -> }, onDismiss = {}, onRequestMicrophone = {},
                            onRequestNotifications = {}, onOpenAccessibility = {}, onComplete = {})
                    }
                }
            }
        }
        val action = compose.onNodeWithText("Get Started!").assertIsEnabled().fetchSemanticsNode()
        val size = viewport.get()
        val box = action.boundsInRoot
        assertTrue("Button clipped: $box in $size", box.width == action.size.width.toFloat() &&
            box.height == action.size.height.toFloat() && box.height > 0 && box.left >= 0 && box.top >= 0 &&
            box.right <= size.width && box.bottom <= size.height)
    }

    @Test fun welcomeAndDownloadsKeepTheirFootersReachableAndResetStageScrolling() {
        val step = mutableStateOf(OnboardingStage.WELCOME.ordinal)
        compose.setContent {
            MaterialTheme {
                val bars = WindowInsets.systemBars.asPaddingValues()
                Box(Modifier.fillMaxWidth().requiredHeight(280.dp + bars.calculateTopPadding() + bars.calculateBottomPadding() + 28.dp)) {
                    OnboardingScreen(step = step.value, readiness = AppReadiness(), autoPaste = AutoPasteAvailability.NOT_PERMITTED,
                        onStepChange = { step.value = it }, onAdvance = { _, _ -> }, onDismiss = {}, onRequestMicrophone = {},
                        onRequestNotifications = {}, onOpenAccessibility = {}, onComplete = {})
                }
            }
        }
        compose.onNodeWithText("Get Started!").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { step.value = OnboardingStage.DOWNLOADS.ordinal }
        // Download status comes from the real worker. Its action can be Pause, Resume or Retry.
        compose.onNode(hasText("Pause download") or hasText("Resume download") or hasText("Retry download")).performScrollTo().assertIsDisplayed()
        // A fresh stage starts at its top rather than keeping the prior stage's bottom offset.
        compose.runOnIdle { step.value = OnboardingStage.WELCOME.ordinal }
        compose.onNodeWithText("Speak naturally.\nGet polished text.").assertIsDisplayed()
    }

    @Test fun practiceDraftSurvivesAvailableHeightChanges() {
        val height = mutableStateOf(700)
        compose.setContent {
            MaterialTheme {
                Box(Modifier.fillMaxWidth().requiredHeight(height.value.dp)) {
                    OnboardingScreen(step = OnboardingStage.PRACTICE.ordinal,
                        readiness = modelsReady.copy(microphoneGranted = true), autoPaste = AutoPasteAvailability.LIVE,
                        onStepChange = {}, onAdvance = { _, _ -> }, onDismiss = {}, onRequestMicrophone = {},
                        onRequestNotifications = {}, onOpenAccessibility = {}, onComplete = {})
                }
            }
        }
        compose.onNodeWithTag(OnboardingViewModel.PRACTICE_FIELD_ID).performScrollTo().performTextReplacement("My draft stays here.")
        compose.runOnIdle { height.value = 550 }
        compose.onNodeWithTag(OnboardingViewModel.PRACTICE_FIELD_ID).performScrollTo().assertTextEquals("My draft stays here.")
        compose.onNodeWithText("Skip practice").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { height.value = 700 }
        compose.onNodeWithTag(OnboardingViewModel.PRACTICE_FIELD_ID).performScrollTo().assertTextEquals("My draft stays here.")
    }

    @Test fun demoKeepsItsSkipActionReachableInAShortViewport() {
        compose.setContent {
            MaterialTheme {
                val bars = WindowInsets.systemBars.asPaddingValues()
                Box(Modifier.fillMaxWidth().requiredHeight(280.dp + bars.calculateTopPadding() + bars.calculateBottomPadding() + 28.dp)) {
                    OnboardingScreen(step = OnboardingStage.DEMO.ordinal,
                        readiness = modelsReady.copy(microphoneGranted = true), autoPaste = AutoPasteAvailability.LIVE,
                        onStepChange = {}, onAdvance = { _, _ -> }, onDismiss = {}, onRequestMicrophone = {},
                        onRequestNotifications = {}, onOpenAccessibility = {}, onComplete = {})
                }
            }
        }
        compose.onNodeWithText("Skip to practice").assertIsDisplayed().assertIsEnabled()
    }

    // Rig: a docked software keyboard. On an AVD use show_ime_with_hard_keyboard=1 and
    // stylus_handwriting_enabled=0; the floating handwriting toolbar has no bottom IME inset.
    @Test fun earnedFinishButtonFitsAboveTheKeyboardWithoutManualScrolling() {
        val controller = AtomicReference<SoftwareKeyboardController?>()
        val app = compose.activity.application
        compose.setContent {
            androidx.lifecycle.viewmodel.compose.viewModel<OnboardingViewModel> {
                OnboardingViewModel(app, androidx.lifecycle.SavedStateHandle(mapOf(
                    "practice_complete" to true, "practice_draft" to "This is sentence one ",
                )))
            }
            val keyboard = LocalSoftwareKeyboardController.current
            SideEffect { controller.set(keyboard) }
            MaterialTheme {
                OnboardingScreen(step = OnboardingStage.PRACTICE.ordinal,
                    readiness = modelsReady.copy(microphoneGranted = true), autoPaste = AutoPasteAvailability.LIVE,
                    onStepChange = {}, onAdvance = { _, _ -> }, onDismiss = {}, onRequestMicrophone = {},
                    onRequestNotifications = {}, onOpenAccessibility = {}, onComplete = {})
            }
        }
        compose.runOnIdle { controller.get()!!.show() }
        val page = hasScrollAction() and hasAnyDescendant(hasText("Finish setup"))
        compose.waitUntil(10_000) {
            val keyboard = ViewCompat.getRootWindowInsets(compose.activity.window.decorView)
                ?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
            keyboard > 0 && compose.onAllNodes(page).fetchSemanticsNodes().size == 1
        }
        val finish = compose.onNodeWithText("Finish setup").assertIsEnabled().assertIsDisplayed()
        val button = finish.getUnclippedBoundsInRoot()
        val viewport = compose.onNode(page).getUnclippedBoundsInRoot()
        assertTrue("Finish is fully visible: $button within $viewport",
            button.top >= viewport.top && button.bottom <= viewport.bottom)
        compose.onNodeWithTag(OnboardingViewModel.PRACTICE_FIELD_ID).assertTextEquals("This is sentence one ")
        compose.onNodeWithText("Try press and hold").performClick()
        val instructions = compose.onNodeWithText("Try holding the bubble.").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("Hold instructions start inside the viewport", instructions.top >= viewport.top)
        compose.onNodeWithTag(OnboardingViewModel.PRACTICE_FIELD_ID).assertTextEquals("This is sentence one ")
    }

    @Test fun realKeyboardInsetsSwitchThePageToShortLayoutAndKeepTheDraft() {
        fun imeBottom(): Int = ViewCompat.getRootWindowInsets(compose.activity.window.decorView)
            ?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: -1
        val pageWithFooter = hasScrollAction() and hasAnyDescendant(hasText("Skip practice"))
        fun awaitKeyboardAndLayout(open: Boolean) {
            compose.waitUntil(timeoutMillis = 5_000) {
                val keyboardMatches = if (open) imeBottom() > 0 else imeBottom() == 0
                val pages = compose.onAllNodes(pageWithFooter).fetchSemanticsNodes().size
                keyboardMatches && pages == if (open) 1 else 0
            }
        }
        val densityPx = AtomicReference(1f)
        val keyboard = AtomicReference<SoftwareKeyboardController?>()
        var completed = false
        compose.setContent {
            val density = LocalDensity.current
            val controller = LocalSoftwareKeyboardController.current
            SideEffect { densityPx.set(density.density); keyboard.set(controller) }
            MaterialTheme {
                val bars = WindowInsets.systemBars.asPaddingValues()
                Box(Modifier.fillMaxWidth().requiredHeight(700.dp + bars.calculateTopPadding() + bars.calculateBottomPadding() + 28.dp)) {
                    OnboardingScreen(step = OnboardingStage.PRACTICE.ordinal,
                        readiness = modelsReady.copy(microphoneGranted = true), autoPaste = AutoPasteAvailability.LIVE,
                        onStepChange = {}, onAdvance = { _, _ -> }, onDismiss = {}, onRequestMicrophone = {},
                        onRequestNotifications = {}, onOpenAccessibility = {}, onComplete = { completed = true })
                }
            }
        }
        compose.runOnIdle { keyboard.get()!!.hide() }
        awaitKeyboardAndLayout(open = false)
        compose.onNode(pageWithFooter).assertDoesNotExist()
        compose.onNodeWithTag(OnboardingViewModel.PRACTICE_FIELD_ID).performScrollTo().performClick()
        compose.runOnIdle { keyboard.get()!!.show() }
        awaitKeyboardAndLayout(open = true)
        val pageHeight = compose.onNode(pageWithFooter).fetchSemanticsNode().boundsInRoot.height / densityPx.get()
        assertTrue("IME must leave a positive viewport below560dp, observed $pageHeight", pageHeight > 0f && pageHeight < 560f)
        compose.onNodeWithTag(OnboardingViewModel.PRACTICE_FIELD_ID).performScrollTo().performTextReplacement("Keyboard draft stays.")
        compose.runOnIdle { keyboard.get()!!.hide() }
        awaitKeyboardAndLayout(open = false)
        compose.onNodeWithTag(OnboardingViewModel.PRACTICE_FIELD_ID).assertTextEquals("Keyboard draft stays.")
        compose.onNodeWithTag(OnboardingViewModel.PRACTICE_FIELD_ID).performScrollTo().performClick()
        compose.runOnIdle { keyboard.get()!!.show() }
        awaitKeyboardAndLayout(open = true)
        compose.onNodeWithText("Skip practice").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertTrue(completed) }
    }

}
