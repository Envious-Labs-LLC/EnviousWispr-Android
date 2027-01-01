package com.envi.wispr.ui

import android.os.Build
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.envi.wispr.providers.PolishMode
import com.envi.wispr.providers.Provider
import com.envi.wispr.providers.ProviderConfigurationRepository
import com.envi.wispr.providers.disclosure
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith

/** Matches PolishRemoveDeviceTest: fresh process verifies models before setup offers "Set up later". */
private const val REACTIVATION_SHELL_BOUND_MS = 120_000L
private const val STAGED_SELF_HOSTED_ENDPOINT = "https://polish.example.test/v1"

/**
 * Product Outcome: verifies the real `SettingsActivity` -> `PolishSettingsViewModel` ->
 * `ProviderConfigurationRepository` reactivation boundary end to end. When this fails, tapping Cloud
 * from This phone persists `PolishMode.PROVIDER` before confirmation, Cancel fails to keep `OFFLINE_S1`,
 * or confirming Turn on fails to persist `PolishMode.PROVIDER` with the saved provider configuration.
 *
 * Uses the same emulator-only legacy self-hosted staging pattern as `PolishRemoveDeviceTest` (no live API
 * key or network call required) and restores repository state afterwards.
 *
 * REVERT: restoring immediate `onSetMode(PolishMode.PROVIDER)` on Cloud tap in `PolishScreen.kt` fails
 * both the open-dialog repository assertion and the Cancel assertion.
 */
@RunWith(AndroidJUnit4::class)
class PolishCloudReactivationSettingsDeviceTest {
    private val repository by lazy { ProviderConfigurationRepository(InstrumentationRegistry.getInstrumentation().targetContext) }

    private val staging = object : ExternalResource() {
        private var originalMode: PolishMode? = null

        override fun before() {
            check(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish") {
                "run this row on the emulator only; it changes setup and polish settings"
            }
            check(repository.load() == null && repository.storedProviders().isEmpty()) {
                "this device already has AI Polish provider settings; this row would clear them"
            }
            originalMode = repository.loadMode()
            repository.saveProvider(
                Provider.SELF_HOSTED_POLISH,
                model = "stage-model",
                endpoint = STAGED_SELF_HOSTED_ENDPOINT,
            )
            repository.setMode(PolishMode.OFFLINE_S1)
            check(repository.loadMode() == PolishMode.OFFLINE_S1) { "This phone mode was not staged" }
            check(repository.load()?.provider == Provider.SELF_HOSTED_POLISH) { "self-hosted provider was not staged" }
            check(repository.load()?.endpoint == STAGED_SELF_HOSTED_ENDPOINT) { "self-hosted endpoint was not staged" }
        }

        override fun after() {
            repository.clearSelection()
            originalMode?.let(repository::setMode)
        }
    }

    private val composeRule = createAndroidComposeRule<SettingsActivity>()

    @get:Rule val rules: RuleChain = RuleChain.outerRule(staging).around(composeRule)

    @Test
    fun reactivatingSavedSelfHostedProviderPersistsModeOnlyAfterConfirmation() {
        reachTheShell()
        composeRule.onNode(tab("AI Polish")).performClick()
        composeRule.waitForIdle()

        // Precondition: saved self-hosted provider exists, but persisted mode is This phone.
        composeRule.onNode(rung("This device")).assertIsSelected()
        composeRule.onNode(rung("Cloud")).assertIsNotSelected()
        assertEquals(PolishMode.OFFLINE_S1, repository.loadMode())

        // Tapping Cloud opens the disclosure dialog without persisting PROVIDER yet.
        composeRule.onNode(rung("Cloud")).performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasAnyAncestor(isDialog()) and hasText(PolishLadder.CLOUD_REACTIVATION_TITLE)).assertIsDisplayed()
        composeRule.onNode(hasAnyAncestor(isDialog()) and hasText(Provider.SELF_HOSTED_POLISH.disclosure().summary)).assertIsDisplayed()
        composeRule.onNode(hasAnyAncestor(isDialog()) and hasText("Server: polish.example.test")).assertIsDisplayed()
        assertEquals("repository must stay OFFLINE_S1 while dialog is open", PolishMode.OFFLINE_S1, repository.loadMode())

        // Cancel leaves This phone active in both UI and persisted storage.
        composeRule.onNodeWithText(PolishLadder.CLOUD_REACTIVATION_DISMISS).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(PolishLadder.CLOUD_REACTIVATION_TITLE).assertDoesNotExist()
        composeRule.onNode(rung("This device")).assertIsSelected()
        composeRule.onNode(rung("Cloud")).assertIsNotSelected()
        assertEquals("repository must stay OFFLINE_S1 after Cancel", PolishMode.OFFLINE_S1, repository.loadMode())

        // Reopen and tap Turn on: Cloud becomes selected and repository persists PROVIDER with saved endpoint.
        composeRule.onNode(rung("Cloud")).performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(PolishLadder.CLOUD_REACTIVATION_CONFIRM).performClick()
        composeRule.waitUntil("Cloud rung to become selected after Turn on", 10_000L) {
            composeRule.onAllNodes(rung("Cloud") and isSelected).fetchSemanticsNodes().isNotEmpty()
        }

        assertEquals(PolishMode.PROVIDER, repository.loadMode())
        val saved = checkNotNull(repository.load()) { "saved provider disappeared after reactivation" }
        assertEquals(Provider.SELF_HOSTED_POLISH, saved.provider)
        assertEquals(STAGED_SELF_HOSTED_ENDPOINT, saved.endpoint)
        composeRule.onNodeWithText("Self-hosted · polish.example.test").performScrollTo().assertIsDisplayed()
    }

    private fun reachTheShell() {
        composeRule.waitForIdle()
        val onward = hasText("Set up later") or hasContentDescription("Open settings menu")
        composeRule.waitUntil("setup's permissions step or the shell (are both models downloaded on this device?)", REACTIVATION_SHELL_BOUND_MS) {
            composeRule.onAllNodes(onward).fetchSemanticsNodes().isNotEmpty()
        }
        if (composeRule.onAllNodes(hasText("Set up later")).fetchSemanticsNodes().isNotEmpty()) {
            composeRule.onNodeWithText("Set up later").performClick()
            composeRule.waitForIdle()
        }
        composeRule.onNode(hasContentDescription("Open settings menu")).assertExists("the shell never appeared")
    }

    private val isRadio = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
    private val isSelected = SemanticsMatcher.expectValue(SemanticsProperties.Selected, true)

    private fun rung(label: String) = hasText(label) and isRadio

    private fun tab(label: String) = hasText(label) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
}
