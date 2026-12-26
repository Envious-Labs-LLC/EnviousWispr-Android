package com.envi.wispr.ui

import com.envi.wispr.history.ui.HistoryUiState
import com.envi.wispr.providers.ui.ProviderDiscoveryUiState
import com.envi.wispr.providers.ui.ProviderSettingsUiState
import com.envi.wispr.settings.AppPreferencesState
import com.envi.wispr.vocabulary.ui.DictionaryUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome (#218): the app leaves "Preparing EnviousWispr" exactly when preferences, the word list,
 * History and readiness have each answered once. An empty History or Dictionary is an answer; AI Polish
 * still loading, or a model list nobody asked for, never keeps the app waiting.
 *
 * REVERT: make `AppUiState.loading` read `polish.loading`, or read list emptiness instead of `loaded`.
 */
class AppUiStateTest {
    private val ready = AppUiState(
        shell = EnviousWisprUiState(loaded = true),
        readiness = ReadinessUiState(loaded = true),
        history = HistoryUiState(loaded = true),
        dictionary = DictionaryUiState(loaded = true),
    )

    @Test fun theAppWaitsUntilEveryOwnerHasAnswered() {
        assertTrue(AppUiState().loading)
        listOf(
            "preferences" to ready.copy(shell = EnviousWisprUiState()),
            "readiness" to ready.copy(readiness = ReadinessUiState()),
            "History" to ready.copy(history = HistoryUiState()),
            "Dictionary" to ready.copy(dictionary = DictionaryUiState()),
        ).forEach { (missing, state) ->
            assertTrue("the app opened before $missing answered", state.loading)
            assertFalse(state.shouldShowOnboarding)
        }
    }

    @Test fun anEmptyButRealHistoryAndDictionaryOpenTheApp() {
        assertTrue(ready.history.transcripts.isEmpty() && ready.dictionary.allTerms.isEmpty())
        assertFalse("an empty History or Dictionary kept the app on Preparing", ready.loading)
    }

    @Test fun aPolishTabStillLoadingOrAnIdleModelListNeverHoldsTheApp() {
        val state = ready.copy(
            polish = ProviderSettingsUiState(loading = true),
            discovery = ProviderDiscoveryUiState(phase = ProviderDiscoveryUiState.Phase.IDLE),
        )
        assertFalse(state.loading)
    }

    @Test fun onboardingShowsOnlyAfterTheAppHasLoaded() {
        assertFalse(AppUiState().shouldShowOnboarding)
        assertTrue(ready.shouldShowOnboarding)
        assertEquals(ready.shell.shouldShowOnboarding, ready.shouldShowOnboarding)
    }

    @Test fun restoredOnboardingPastWelcomeWaitsForModelsChecked() {
        val unchecked = ReadinessUiState(loaded = true, readiness = AppReadiness(modelsChecked = false))
        val checked = ReadinessUiState(loaded = true, readiness = AppReadiness(modelsChecked = true))
        for (stage in listOf(OnboardingStage.DOWNLOADS, OnboardingStage.PERMISSIONS, OnboardingStage.DEMO, OnboardingStage.PRACTICE)) {
            val shell = EnviousWisprUiState(loaded = true, preferences = AppPreferencesState(onboardingStep = stage.ordinal))
            val waiting = ready.copy(shell = shell, readiness = unchecked)
            assertTrue("$stage must wait on Preparing until modelsChecked is true", waiting.loading)
            assertFalse("$stage must not flash onboarding before modelsChecked", waiting.shouldShowOnboarding)
            val settled = ready.copy(shell = shell, readiness = checked)
            assertFalse("$stage opens once modelsChecked is true", settled.loading)
            assertTrue(settled.shouldShowOnboarding)
        }
    }

    @Test fun welcomeOutOfRangeCompletedAndDismissedDoNotWaitForModelsChecked() {
        val unchecked = ReadinessUiState(loaded = true, readiness = AppReadiness(modelsChecked = false))
        listOf(
            "welcome" to AppPreferencesState(onboardingStep = OnboardingStage.WELCOME.ordinal),
            "negative step" to AppPreferencesState(onboardingStep = -1),
            "out of range step" to AppPreferencesState(onboardingStep = 99),
            "completed" to AppPreferencesState(onboardingComplete = true, onboardingStep = OnboardingStage.PRACTICE.ordinal),
            "dismissed" to AppPreferencesState(onboardingDismissed = true, onboardingStep = OnboardingStage.PERMISSIONS.ordinal),
        ).forEach { (label, prefs) ->
            val state = ready.copy(shell = EnviousWisprUiState(loaded = true, preferences = prefs), readiness = unchecked)
            assertFalse("$label should not wait for modelsChecked", state.loading)
        }
    }
}
