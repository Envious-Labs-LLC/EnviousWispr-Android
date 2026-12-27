package com.envi.wispr.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.envi.wispr.models.ModelHealth
import com.envi.wispr.models.ModelUiAction
import com.envi.wispr.models.ModelUiState
import com.envi.wispr.privacy.PrivacyDisclosures
import com.envi.wispr.providers.DiscoveredModel
import com.envi.wispr.providers.ModelAccess
import com.envi.wispr.providers.PolishMode
import com.envi.wispr.providers.Provider
import com.envi.wispr.providers.capabilities
import com.envi.wispr.providers.disclosure
import com.envi.wispr.providers.ui.ProviderDiscoveryUiState
import com.envi.wispr.providers.ui.ProviderSettingsUiState
import com.envi.wispr.ui.theme.EnviousWisprTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Product Outcome: when this fails, a user setting up or switching cloud polish does not read what leaves
 * the phone above the action that activates it, sees stale legacy self-hosted copy, or hits an uncaught
 * crash when tapping "Read the privacy policy" on a device without a browser.
 *
 * REVERT: moving `displayed.disclosure().summary` or the activation note below `Check` or below `ModelRung`,
 * reverting the self-hosted card text, or removing `runCatching` / `POLICY_UNAVAILABLE_HINT` in `PrivacyPage`
 * turns the matching row red.
 */
@RunWith(AndroidJUnit4::class)
class CloudDisclosureAndPrivacyPageDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val isRadio = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
    private val readyModel = ModelUiState("Ready", ModelHealth.READY, action = ModelUiAction.REMOVE)

    @Test
    fun cloudKeyFieldShowsProviderDisclosureAboveCheckBeforeSaving() {
        val activationNote = "When an accepted key and a model are saved, cloud polish turns on."
        val settingsState = mutableStateOf(
            ProviderSettingsUiState(
                loading = false,
                mode = PolishMode.OFFLINE_S1,
                configured = false,
                storedProviders = emptySet(),
            ),
        )
        val discoveryState = mutableStateOf(ProviderDiscoveryUiState())
        var checkCalls = 0
        var saveCalls = 0
        var savedProvider: Provider? = null
        var savedModel: String? = null
        var nextWriteSeq = 0

        compose.setContent {
            EnviousWisprTheme {
                PolishScreen(
                    settings = settingsState.value,
                    s1State = readyModel,
                    eg1State = readyModel,
                    discovery = discoveryState.value,
                    onSetMode = { 0 },
                    onSetS1Control = { 0 },
                    onSave = { provider, model, _, _ ->
                        saveCalls += 1
                        savedProvider = provider
                        savedModel = model
                        nextWriteSeq += 1
                        settingsState.value = settingsState.value.copy(
                            mode = PolishMode.PROVIDER,
                            provider = provider,
                            model = model,
                            configured = true,
                            storedProviders = settingsState.value.storedProviders + provider,
                            writeSequence = nextWriteSeq,
                        )
                        nextWriteSeq
                    },
                    onClearProvider = { 0 },
                    onCheckKey = { _, _ ->
                        checkCalls += 1
                        checkCalls
                    },
                    onKeyDraftChanged = {},
                    onLoadCachedModels = {},
                    onRefreshReadiness = {},
                )
            }
        }

        compose.onNode(hasText("Cloud") and isRadio).performScrollTo().performClick()
        compose.waitForIdle()

        // Every offered cloud provider shows its disclosure and activation note ABOVE Check before any key check.
        for (provider in CloudProviders) {
            compose.onNode(hasContentDescription(provider.capabilities().displayName) and isRadio)
                .performScrollTo()
                .performClick()
            compose.waitForIdle()

            val checkNode = compose.onNodeWithText("Check")
                .performScrollTo()
                .assertIsDisplayed()
            val disclosureNode = compose.onNodeWithText(provider.disclosure().summary)
                .assertIsDisplayed()
            val activationNode = compose.onNodeWithText(activationNote)
                .assertIsDisplayed()

            val disclosureBounds = disclosureNode.fetchSemanticsNode().boundsInRoot
            val activationBounds = activationNode.fetchSemanticsNode().boundsInRoot
            val checkBounds = checkNode.fetchSemanticsNode().boundsInRoot
            assertTrue(
                "${provider.name} disclosure must sit above Check (disclosure bottom=${disclosureBounds.bottom}, check top=${checkBounds.top})",
                disclosureBounds.bottom <= checkBounds.top,
            )
            assertTrue(
                "${provider.name} activation note must sit above Check (note bottom=${activationBounds.bottom}, check top=${checkBounds.top})",
                activationBounds.bottom <= checkBounds.top,
            )
            assertEquals("no key check before user taps Check", 0, checkCalls)
            assertEquals("no auto-save before Check succeeds", 0, saveCalls)
        }

        // Select OpenAI, enter a fixture key, verify failure keeps both notices above Retry, then succeed and auto-save.
        compose.onNode(hasContentDescription("OpenAI") and isRadio).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("sk-proj-test-key")
        compose.waitForIdle()

        val enabledCheck = compose.onNodeWithText("Check").performScrollTo().assertIsDisplayed().assertIsEnabled()
        val openAiDisclosure = compose.onNodeWithText(Provider.OPENAI.disclosure().summary).assertIsDisplayed()
        assertTrue(
            "OpenAI disclosure must remain above enabled Check",
            openAiDisclosure.fetchSemanticsNode().boundsInRoot.bottom <= enabledCheck.fetchSemanticsNode().boundsInRoot.top,
        )

        enabledCheck.performClick()
        compose.waitForIdle()
        assertEquals(1, checkCalls)

        // Rejected check: both disclosure and activation note stay visible above Retry, nothing saves,
        // supporting text acts as a polite live region, and the key field exposes the rejection reason.
        discoveryState.value = ProviderDiscoveryUiState(
            provider = Provider.OPENAI,
            phase = ProviderDiscoveryUiState.Phase.FAILED,
            sequence = 1,
            line = "OpenAI rejected this key.",
        )
        compose.waitForIdle()
        assertEquals(0, saveCalls)
        compose.onNode(
            hasSetTextAction() and SemanticsMatcher.expectValue(SemanticsProperties.Error, "OpenAI rejected this key."),
        ).assertIsDisplayed()
        compose.onNode(
            hasText("OpenAI rejected this key.") and
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
            useUnmergedTree = true,
        ).assertIsDisplayed()
        val retryNode = compose.onNodeWithText("Retry").performScrollTo().assertIsDisplayed().assertIsEnabled()
        val retryDisclosure = compose.onNodeWithText(Provider.OPENAI.disclosure().summary).assertIsDisplayed()
        val retryNote = compose.onNodeWithText(activationNote).assertIsDisplayed()
        assertTrue(retryDisclosure.fetchSemanticsNode().boundsInRoot.bottom <= retryNode.fetchSemanticsNode().boundsInRoot.top)
        assertTrue(retryNote.fetchSemanticsNode().boundsInRoot.bottom <= retryNode.fetchSemanticsNode().boundsInRoot.top)

        // Retry succeeds: accepted listing auto-saves OpenAI with the discovered model.
        retryNode.performClick()
        compose.waitForIdle()
        assertEquals(2, checkCalls)
        discoveryState.value = ProviderDiscoveryUiState(
            provider = Provider.OPENAI,
            phase = ProviderDiscoveryUiState.Phase.LISTED,
            sequence = 2,
            models = listOf(DiscoveredModel("gpt-5.4-mini", "GPT-5.4 Mini", access = ModelAccess.AVAILABLE, recommended = true)),
        )
        compose.waitUntil("accepted Check to save OpenAI", 5_000L) { saveCalls == 1 }
        assertEquals(Provider.OPENAI, savedProvider)
        assertEquals("gpt-5.4-mini", savedModel)
    }

    @Test
    fun browsingAnotherStoredProviderShowsDisclosureAboveModelSelection() {
        val settingsState = mutableStateOf(
            ProviderSettingsUiState(
                loading = false,
                mode = PolishMode.PROVIDER,
                provider = Provider.OPENAI,
                model = "gpt-5.4-mini",
                configured = true,
                storedProviders = setOf(Provider.OPENAI, Provider.GEMINI),
            ),
        )
        val discoveryState = mutableStateOf(
            ProviderDiscoveryUiState(
                provider = Provider.GEMINI,
                phase = ProviderDiscoveryUiState.Phase.LISTED,
                usedStoredKey = true,
                models = listOf(DiscoveredModel("gemini-2.5-flash", "Gemini 2.5 Flash", access = ModelAccess.AVAILABLE, recommended = true)),
            ),
        )
        var saveCalls = 0

        compose.setContent {
            EnviousWisprTheme {
                PolishScreen(
                    settings = settingsState.value,
                    s1State = readyModel,
                    eg1State = readyModel,
                    discovery = discoveryState.value,
                    onSetMode = { 0 },
                    onSetS1Control = { 0 },
                    onSave = { _, _, _, _ -> saveCalls += 1; saveCalls },
                    onClearProvider = { 0 },
                    onCheckKey = { _, _ -> 0 },
                    onKeyDraftChanged = {},
                    onLoadCachedModels = {},
                    onRefreshReadiness = {},
                )
            }
        }

        compose.onNode(hasContentDescription("Gemini, key connected") and isRadio)
            .performScrollTo()
            .performClick()
        compose.waitForIdle()

        // Rendered exactly once (above CONNECTED/ModelRung, not duplicated in the footer).
        compose.onAllNodesWithText(Provider.GEMINI.disclosure().summary).assertCountEquals(1)
        val modelRowNode = compose.onNodeWithText("gemini-2.5-flash")
            .performScrollTo()
            .assertIsDisplayed()
        val disclosureNode = compose.onNodeWithText(Provider.GEMINI.disclosure().summary)
            .assertIsDisplayed()
        assertTrue(
            "Gemini disclosure must sit above selectable model row",
            disclosureNode.fetchSemanticsNode().boundsInRoot.bottom <= modelRowNode.fetchSemanticsNode().boundsInRoot.top,
        )
        assertEquals("switching tiles does not activate before picking a model", 0, saveCalls)
        compose.onNodeWithText("C cost · S speed · A accuracy.").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun legacySelfHostedCardUsesProviderDisclosureSummary() {
        val settingsState = mutableStateOf(
            ProviderSettingsUiState(
                loading = false,
                mode = PolishMode.PROVIDER,
                provider = Provider.SELF_HOSTED_POLISH,
                model = "llama3",
                endpoint = "https://polish.example.test/v1",
                configured = true,
            ),
        )

        compose.setContent {
            EnviousWisprTheme {
                PolishScreen(
                    settings = settingsState.value,
                    s1State = readyModel,
                    eg1State = readyModel,
                    discovery = ProviderDiscoveryUiState(),
                    onSetMode = { 0 },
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

        compose.onNodeWithText("Self-hosted · polish.example.test").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(Provider.SELF_HOSTED_POLISH.disclosure().summary).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Text is sent to your server.").assertDoesNotExist()
    }

    @Test
    fun privacyPageShowsCalmHintWhenBrowserCannotOpenPolicyUrl() {
        var shouldThrow = true
        val openedUris = mutableListOf<String>()
        val controllableHandler = object : UriHandler {
            override fun openUri(uri: String) {
                if (shouldThrow) throw IllegalArgumentException("Can't open $uri.")
                openedUris += uri
            }
        }

        compose.setContent {
            EnviousWisprTheme {
                // Constrained narrow viewport forces scrolling to the bottom button so the fallback hint
                // must scroll itself into full view without requiring an extra user scroll.
                Box(Modifier.size(width = 360.dp, height = 500.dp).testTag("privacyViewport")) {
                    CompositionLocalProvider(LocalUriHandler provides controllableHandler) {
                        PrivacyPage(showDetailedLog = false)
                    }
                }
            }
        }

        compose.onNodeWithText(PrivacyDisclosures.ON_DEVICE_SUMMARY).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(PrivacyDisclosures.POLICY_UNAVAILABLE_HINT).assertDoesNotExist()

        // First tap fails (no browser): does not crash, scrolls the full calm fallback hint into view
        // without any additional test scroll.
        compose.onNodeWithText("Read the privacy policy").performScrollTo().performClick()
        compose.waitForIdle()
        val hintNode = compose.onNodeWithText(PrivacyDisclosures.POLICY_UNAVAILABLE_HINT).assertIsDisplayed()
        val viewportBounds = compose.onNodeWithTag("privacyViewport").fetchSemanticsNode().boundsInRoot
        val hintBounds = hintNode.fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Fallback policy hint must be fully inside viewport without extra scroll " +
                "(hint=${hintBounds.top}..${hintBounds.bottom}, viewport=${viewportBounds.top}..${viewportBounds.bottom})",
            hintBounds.top >= viewportBounds.top && hintBounds.bottom <= viewportBounds.bottom,
        )
        assertTrue(openedUris.isEmpty())

        // Subsequent tap succeeds: opens POLICY_URL and clears the unavailable hint.
        shouldThrow = false
        compose.onNodeWithText("Read the privacy policy").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(listOf(PrivacyDisclosures.POLICY_URL), openedUris)
        compose.onNodeWithText(PrivacyDisclosures.POLICY_UNAVAILABLE_HINT).assertDoesNotExist()
    }
}
