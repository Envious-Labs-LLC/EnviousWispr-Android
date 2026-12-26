package com.envi.wispr.ui

import com.envi.wispr.history.ui.HistoryUiState
import com.envi.wispr.providers.ui.ProviderDiscoveryUiState
import com.envi.wispr.providers.ui.ProviderSettingsUiState
import com.envi.wispr.vocabulary.ui.DictionaryUiState

/**
 * Everything the screens read, one field per owning view model (#218). The activity builds it from its
 * collected states; nothing here is stored, so no feature has a second home.
 */
internal data class AppUiState(
    val shell: EnviousWisprUiState = EnviousWisprUiState(),
    val readiness: ReadinessUiState = ReadinessUiState(),
    val history: HistoryUiState = HistoryUiState(),
    val dictionary: DictionaryUiState = DictionaryUiState(),
    val polish: ProviderSettingsUiState = ProviderSettingsUiState(),
    val discovery: ProviderDiscoveryUiState = ProviderDiscoveryUiState(),
    /** The two model cards, from `ModelWorkViewModel` (#255). */
    val models: ModelWorkUiState = ModelWorkUiState(),
    /** Where the floating button may appear, from `BubbleVisibilityViewModel` (#523). */
    val bubbleVisibility: BubbleVisibilityUiState = BubbleVisibilityUiState(),
    /** Increments on model download/adoption work updates so Permissions storage stays fresh (#35). */
    val storageRefreshTick: Int = 0,
) {
    /**
     * True until preferences, terms, transcripts, and readiness have each emitted once, and for restored
     * onboarding stages past `WELCOME`, until the initial on-device model check has answered (`modelsChecked`).
     * Read from each state's `loaded`, never from list emptiness, so an empty but real History or Dictionary ends it.
     * AI Polish keeps its own gate (`ProviderSettingsUiState.loading`) and never holds this one.
     */
    val loading: Boolean
        get() = !screenLoaded(shell, history, dictionary, readiness)

    val shouldShowOnboarding: Boolean
        get() = !loading && shell.shouldShowOnboarding

    companion object {
        private fun onboardingNeedsModelsChecked(shell: EnviousWisprUiState): Boolean =
            shell.shouldShowOnboarding &&
                OnboardingStage.entries.getOrElse(shell.preferences.onboardingStep) { OnboardingStage.WELCOME } !=
                OnboardingStage.WELCOME

        /**
         * The one rule for "past the loading view", read by [loading] and by the rating card's wait (#611), so a
         * prerequisite added here changes both and a changed signature breaks every caller.
         */
        fun screenLoaded(
            shell: EnviousWisprUiState,
            history: HistoryUiState,
            dictionary: DictionaryUiState,
            readiness: ReadinessUiState,
        ): Boolean = shell.loaded && history.loaded && dictionary.loaded && readiness.loaded &&
            (!onboardingNeedsModelsChecked(shell) || readiness.readiness.modelsChecked)
    }
}
