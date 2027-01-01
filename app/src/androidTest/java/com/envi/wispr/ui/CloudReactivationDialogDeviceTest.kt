package com.envi.wispr.ui

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.envi.wispr.models.ModelHealth
import com.envi.wispr.models.ModelUiAction
import com.envi.wispr.models.ModelUiState
import com.envi.wispr.providers.PolishMode
import com.envi.wispr.providers.Provider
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
 * Product Outcome: when this fails, a user tapping Cloud from Off or This phone reactivates a saved
 * cloud provider without reading its disclosure and confirming, cannot cancel or dismiss without
 * activating, gets interrupted by a dialog when Cloud is already active, or confirms a stale provider
 * after settings change underneath the dialog.
 *
 * REVERT: restoring immediate `start(WriteKind.MODE) { onSetMode(PolishMode.PROVIDER) }` on Rung 1 Cloud
 * tap in `PolishScreen.kt` turns these rows red.
 */
@RunWith(AndroidJUnit4::class)
class CloudReactivationDialogDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val isRadio = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
    private val readyModel = ModelUiState("Ready", ModelHealth.READY, action = ModelUiAction.REMOVE)

    private fun rung(label: String) = hasText(label) and isRadio

    @Test
    fun reactivatingEachSavedProviderFromThisPhoneShowsDisclosureBeforeActivatingAndCancelDoesNotWrite() {
        val expectedDestinations = mapOf(
            Provider.OPENAI to "OpenAI",
            Provider.GEMINI to "Google Gemini",
            Provider.CLAUDE to "Anthropic Claude",
            Provider.SELF_HOSTED_POLISH to "self-hosted",
        )
        assertEquals(Provider.entries.toSet(), expectedDestinations.keys)

        val settingsState = mutableStateOf(
            ProviderSettingsUiState(
                loading = false,
                mode = PolishMode.OFFLINE_S1,
                provider = Provider.OPENAI,
                model = "test-model",
                configured = true,
                storedProviders = setOf(Provider.OPENAI),
            ),
        )
        val modeWrites = mutableListOf<PolishMode>()
        var nextWriteSeq = 0

        compose.setContent {
            EnviousWisprTheme {
                PolishScreen(
                    settings = settingsState.value,
                    s1State = readyModel,
                    eg1State = readyModel,
                    discovery = ProviderDiscoveryUiState(),
                    onSetMode = { mode ->
                        modeWrites += mode
                        nextWriteSeq += 1
                        settingsState.value = settingsState.value.copy(mode = mode, writeSequence = nextWriteSeq)
                        nextWriteSeq
                    },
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

        for (provider in Provider.entries) {
            modeWrites.clear()
            val stored = if (provider in CloudProviders) setOf(provider) else emptySet()
            val endpoint = if (provider == Provider.SELF_HOSTED_POLISH) "https://polish.example.test/v1" else ""
            compose.runOnIdle {
                settingsState.value = ProviderSettingsUiState(
                    loading = false,
                    mode = PolishMode.OFFLINE_S1,
                    provider = provider,
                    model = "test-model",
                    endpoint = endpoint,
                    configured = true,
                    storedProviders = stored,
                    writeSequence = nextWriteSeq,
                )
            }
            compose.waitForIdle()
            compose.onNode(rung("This device")).assertIsSelected()
            compose.onNode(rung("Cloud")).assertIsNotSelected()

            // First tap opens disclosure dialog without activating cloud polish.
            compose.onNode(rung("Cloud")).performScrollTo().performClick()
            compose.waitForIdle()

            compose.onNode(hasAnyAncestor(isDialog()) and hasText(PolishLadder.CLOUD_REACTIVATION_TITLE)).assertIsDisplayed()
            compose.onNode(hasAnyAncestor(isDialog()) and hasText(provider.disclosure().summary)).assertIsDisplayed()
            val destination = expectedDestinations.getValue(provider)
            assertTrue(
                "${provider.name} disclosure must name destination '$destination'",
                provider.disclosure().summary.contains(destination),
            )
            compose.onNode(hasAnyAncestor(isDialog()) and hasText(destination, substring = true)).assertIsDisplayed()
            if (provider == Provider.SELF_HOSTED_POLISH) {
                compose.onNode(hasAnyAncestor(isDialog()) and hasText("Server: polish.example.test")).assertIsDisplayed()
            } else {
                compose.onNode(hasAnyAncestor(isDialog()) and hasText("Server:", substring = true)).assertDoesNotExist()
            }
            assertTrue("${provider.name}: tapping Cloud must not activate before confirmation", modeWrites.isEmpty())
            compose.onNode(rung("This device")).assertIsSelected()

            // Tapping Cancel dismisses without activating.
            compose.onNodeWithText(PolishLadder.CLOUD_REACTIVATION_DISMISS).performClick()
            compose.waitForIdle()
            compose.onNodeWithText(PolishLadder.CLOUD_REACTIVATION_TITLE).assertDoesNotExist()
            assertTrue("${provider.name}: Cancel must not write mode", modeWrites.isEmpty())
            compose.onNode(rung("This device")).assertIsSelected()
            compose.onNode(rung("Cloud")).assertIsNotSelected()

            // Reopen and tap Turn on: activates PolishMode.PROVIDER.
            compose.onNode(rung("Cloud")).performScrollTo().performClick()
            compose.waitForIdle()
            compose.onNodeWithText(PolishLadder.CLOUD_REACTIVATION_CONFIRM).performClick()
            compose.waitForIdle()

            compose.onNodeWithText(PolishLadder.CLOUD_REACTIVATION_TITLE).assertDoesNotExist()
            assertEquals("${provider.name}: Turn on must persist PROVIDER once", listOf(PolishMode.PROVIDER), modeWrites)
            compose.onNode(rung("Cloud")).assertIsSelected()
        }
    }

    @Test
    fun reactivatingFromOffBackDismissesWithoutWritingAndAlreadyActiveCloudDoesNotPrompt() {
        val settingsState = mutableStateOf(
            ProviderSettingsUiState(
                loading = false,
                mode = PolishMode.OFF,
                provider = Provider.OPENAI,
                model = "gpt-4.1-mini",
                configured = true,
                storedProviders = setOf(Provider.OPENAI),
            ),
        )
        val modeWrites = mutableListOf<PolishMode>()
        var nextWriteSeq = 0

        compose.setContent {
            EnviousWisprTheme {
                PolishScreen(
                    settings = settingsState.value,
                    s1State = readyModel,
                    eg1State = readyModel,
                    discovery = ProviderDiscoveryUiState(),
                    onSetMode = { mode ->
                        modeWrites += mode
                        nextWriteSeq += 1
                        settingsState.value = settingsState.value.copy(mode = mode, writeSequence = nextWriteSeq)
                        nextWriteSeq
                    },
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

        compose.onNode(rung("Off")).assertIsSelected()
        compose.onNode(rung("Cloud")).performScrollTo().performClick()
        compose.waitForIdle()

        compose.onNodeWithText(PolishLadder.CLOUD_REACTIVATION_TITLE).assertIsDisplayed()
        compose.onNodeWithText(Provider.OPENAI.disclosure().summary).assertIsDisplayed()
        assertTrue(modeWrites.isEmpty())

        // Hardware Back dismisses the confirmation dialog without activating cloud polish.
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.waitUntil("reactivation dialog to close on Back", 5_000L) {
            compose.onAllNodes(hasText(PolishLadder.CLOUD_REACTIVATION_TITLE)).fetchSemanticsNodes().isEmpty()
        }
        assertTrue("Back dismissal must not write mode", modeWrites.isEmpty())
        compose.onNode(rung("Off")).assertIsSelected()

        // Confirming turns Cloud on.
        compose.onNode(rung("Cloud")).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText(PolishLadder.CLOUD_REACTIVATION_CONFIRM).performClick()
        compose.waitForIdle()
        assertEquals(listOf(PolishMode.PROVIDER), modeWrites)
        compose.onNode(rung("Cloud")).assertIsSelected()

        // Tapping Cloud again while already active must neither prompt nor write again.
        compose.onNode(rung("Cloud")).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText(PolishLadder.CLOUD_REACTIVATION_TITLE).assertDoesNotExist()
        assertEquals(1, modeWrites.size)
    }

    @Test
    fun mutatingSavedProviderWhileDialogIsOpenClosesStaleDialogWithoutActivating() {
        val settingsState = mutableStateOf(
            ProviderSettingsUiState(
                loading = false,
                mode = PolishMode.OFFLINE_S1,
                provider = Provider.OPENAI,
                model = "gpt-4.1-mini",
                configured = true,
                storedProviders = setOf(Provider.OPENAI),
            ),
        )
        val modeWrites = mutableListOf<PolishMode>()

        compose.setContent {
            EnviousWisprTheme {
                PolishScreen(
                    settings = settingsState.value,
                    s1State = readyModel,
                    eg1State = readyModel,
                    discovery = ProviderDiscoveryUiState(),
                    onSetMode = { mode -> modeWrites += mode; 1 },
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

        compose.onNode(rung("Cloud")).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText(Provider.OPENAI.disclosure().summary).assertIsDisplayed()

        // Saved provider changes beneath the open dialog: stale OpenAI dialog closes immediately.
        compose.runOnIdle {
            settingsState.value = settingsState.value.copy(
                provider = Provider.GEMINI,
                storedProviders = setOf(Provider.GEMINI),
            )
        }
        compose.waitForIdle()
        compose.onNodeWithText(PolishLadder.CLOUD_REACTIVATION_TITLE).assertDoesNotExist()
        assertTrue(modeWrites.isEmpty())

        // Returning to OpenAI later must not resurrect the previously invalidated dialog.
        compose.runOnIdle {
            settingsState.value = settingsState.value.copy(
                provider = Provider.OPENAI,
                storedProviders = setOf(Provider.OPENAI),
            )
        }
        compose.waitForIdle()
        compose.onNodeWithText(PolishLadder.CLOUD_REACTIVATION_TITLE).assertDoesNotExist()
        assertTrue(modeWrites.isEmpty())
    }
}
