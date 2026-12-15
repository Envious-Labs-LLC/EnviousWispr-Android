package com.envi.wispr.ui

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.envi.wispr.about.PlayReviewPrompt
import com.envi.wispr.about.ReviewRunLedger
import com.envi.wispr.about.isFreshLauncherOpen
import com.envi.wispr.about.openedByHomeApp
import com.envi.wispr.settings.AppPreferences
import com.envi.wispr.telemetry.AnalyticsEvent
import com.envi.wispr.telemetry.Telemetry
import com.envi.wispr.history.EnviousWisprDatabase
import com.envi.wispr.history.TranscriptRepository
import com.envi.wispr.history.ui.HistoryViewModel
import com.envi.wispr.ui.theme.EnviousWisprTheme
import com.envi.wispr.ui.theme.applySystemBarTheme
import com.envi.wispr.models.ModelDeliveryWorker
import com.envi.wispr.models.ModelManifest
import com.envi.wispr.providers.ModelListCache
import com.envi.wispr.providers.ProviderConfigurationRepository
import com.envi.wispr.providers.ui.PolishSettingsViewModel
import com.envi.wispr.vocabulary.CustomTermRepository
import com.envi.wispr.vocabulary.ui.DictionaryViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : ComponentActivity() {
    private var modelReadinessGeneration = 0L
    private var recoveryForeground: AutoCloseable? = null
    /** This open's rating-card attempt (#611); the user's first touch or key cancels it. */
    private var reviewAttempt: Job? = null
    // One view model per feature (#218), each built from its own dependencies only.
    private val shellViewModel: EnviousWisprViewModel by viewModels {
        EnviousWisprViewModel.Factory(appPreferences = AppPreferences(applicationContext))
    }
    private val historyViewModel: HistoryViewModel by viewModels {
        HistoryViewModel.Factory(
            repository = TranscriptRepository(EnviousWisprDatabase.get(applicationContext).transcriptDao()),
            rescuedWords = com.envi.wispr.models.ModelBootstrapApplication.rescuedWords(applicationContext),
            recovery = com.envi.wispr.models.ModelBootstrapApplication.historyRecovery(applicationContext),
            protectedDeletion = com.envi.wispr.models.ModelBootstrapApplication.protectedHistoryDeletion(applicationContext),
        )
    }
    private val dictionaryViewModel: DictionaryViewModel by viewModels {
        DictionaryViewModel.Factory(customTermRepository = CustomTermRepository(applicationContext), appContext = applicationContext)
    }
    private val polishViewModel: PolishSettingsViewModel by viewModels {
        PolishSettingsViewModel.Factory(
            providerRepository = ProviderConfigurationRepository(applicationContext),
            modelCache = ModelListCache(applicationContext),
            processingClient = com.envi.wispr.polish.ProcessingCheckClient(applicationContext),
        )
    }
    private val readinessViewModel: ReadinessViewModel by viewModels {
        ReadinessViewModel.Factory(appContext = applicationContext)
    }
    private val modelWorkViewModel: ModelWorkViewModel by viewModels {
        ModelWorkViewModel.Factory(appContext = applicationContext, readiness = readinessViewModel.state)
    }

    private val bubbleVisibilityViewModel: BubbleVisibilityViewModel by viewModels {
        BubbleVisibilityViewModel.Factory(appContext = applicationContext)
    }

    private val microphonePermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        readinessViewModel.refreshPermissions()
    }

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        readinessViewModel.refreshPermissions()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val thirdPartyNotices = runCatching {
            assets.open("THIRD_PARTY_NOTICES.txt").bufferedReader().use { it.readText() }
        }.getOrElse { "Third-party notices are unavailable in this build." } + "\n\n" + runCatching {
            // The Rust crates in the dictionary word reader, generated with the repository notices (#574).
            assets.open("THIRD_PARTY_NOTICES_RUST.txt").bufferedReader().use { it.readText() }
        }.getOrElse { "Notices for the dictionary word reader are unavailable in this build." }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { polishViewModel.observeProcessingUpdates() }
        }
        // A finished model work refreshes readiness while the activity is started (#255).
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { collectModelRefresh(modelWorkViewModel.finished, ::refreshReadiness) }
        }
        // Switching the active on-device polish model updates polishModelReady for the newly selected model (#528).
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                polishViewModel.settings
                    .filter { !it.loading }
                    .map { it.localPolishModel }
                    .distinctUntilChanged()
                    .collect { refreshReadiness() }
            }
        }

        // #611: Google Play's rating card, only on a fresh open from the launcher icon.
        // Never over the unsupported-phone screen (#449): that screen is the only surface on a blocked phone.
        if (com.envi.wispr.device.DeviceTier.current != com.envi.wispr.device.DeviceTier.BLOCKED && isFreshLauncherOpen(
                restored = savedInstanceState != null,
                action = intent?.action,
                launcherCategory = intent?.hasCategory(Intent.CATEGORY_LAUNCHER) == true,
                hasData = intent?.data != null,
                fromRecents = (intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0,
                fromHomeApp = { openedByHomeApp(this) },
            )
        ) {
            reviewAttempt = PlayReviewPrompt.start(
                activity = this,
                // The same four the screen waits on (`AppUiState.loading`): never over "Preparing EnviousWispr".
                screenReady = combine(
                    shellViewModel.state, historyViewModel.state, dictionaryViewModel.state, readinessViewModel.state,
                    AppUiState::screenLoaded,
                ),
                prefs = AppPreferences(applicationContext),
                history = TranscriptRepository(EnviousWisprDatabase.get(applicationContext).transcriptDao()),
                // No journal means no one reported this run's endings: hold rather than guess.
                runWentWell = { Telemetry.journal != null && ReviewRunLedger.RUN.clean },
            )
        }

        setContent {
            val shell by shellViewModel.state.collectAsStateWithLifecycle()
            val processingWrite by shellViewModel.processingWrite.collectAsStateWithLifecycle()
            val readiness by readinessViewModel.state.collectAsStateWithLifecycle()
            val history by historyViewModel.state.collectAsStateWithLifecycle()
            val dictionary by dictionaryViewModel.state.collectAsStateWithLifecycle()
            val polish by polishViewModel.settings.collectAsStateWithLifecycle()
            val discovery by polishViewModel.providerDiscovery.collectAsStateWithLifecycle()
            val models by modelWorkViewModel.models.collectAsStateWithLifecycle()
            val bubbleVisibility by bubbleVisibilityViewModel.state.collectAsStateWithLifecycle()
            val storageRefreshTick by modelWorkViewModel.storageRefreshTick.collectAsStateWithLifecycle()

            if (!shell.loaded) return@setContent
            val isDark = shell.preferences.themeMode.resolveDarkTheme(isSystemInDarkTheme())
            LaunchedEffect(isDark) {
                applySystemBarTheme(isDark)
            }
            EnviousWisprTheme(
                dynamicColor = shell.preferences.dynamicColorEnabled,
                themeMode = shell.preferences.themeMode,
            ) {
                val actions = remember(shellViewModel, historyViewModel, dictionaryViewModel, polishViewModel, readinessViewModel, modelWorkViewModel, bubbleVisibilityViewModel) {
                    AppActions(
                        shell = ShellActions(
                            onStartDictation = {
                                startActivity(Intent(this, VoiceInputActivity::class.java).putExtra(VoiceInputActivity.EXTRA_TRIGGER_SOURCE, TriggerSource.APP.wire))
                            },
                            onRefreshReadiness = ::refreshReadiness,
                            onShowModels = modelWorkViewModel::show,
                            onMarkWhatsNewSeen = shellViewModel::markWhatsNewSeen,
                            onRatedOnPlay = { opened -> Telemetry.capture(AnalyticsEvent.ReviewLinkOpened(opened)) },
                        ),
                        permissions = PermissionActions(
                            onRequestMicrophone = {
                                requestPermissionWithRecovery(Manifest.permission.RECORD_AUDIO) { microphonePermission.launch(it) }
                            },
                            onRequestNotifications = {
                                requestPermissionWithRecovery(Manifest.permission.POST_NOTIFICATIONS) { notificationPermission.launch(it) }
                            },
                            onOpenAccessibility = {
                                startActivity(Intent(this, AccessibilityGuideActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            },
                            onOpenAppInfo = ::openAppInfo,
                        ),
                        onboarding = OnboardingActions(
                            onStep = shellViewModel::setOnboardingStep,
                            onAdvance = shellViewModel::advanceOnboardingStep,
                            onDismiss = shellViewModel::dismissOnboarding,
                            onResume = shellViewModel::resumeOnboarding,
                            onComplete = shellViewModel::completeOnboarding,
                        ),
                        history = HistoryActions(
                            onOpen = { com.envi.wispr.models.ModelBootstrapApplication.historyRecovery(applicationContext).historyOpened() },
                            onSearchChange = historyViewModel::updateHistorySearch,
                            onKeep = historyViewModel::setHistoryKept,
                            onDelete = historyViewModel::deleteHistory,
                            onDeleteAll = historyViewModel::deleteAllHistory,
                        ),
                        dictionary = DictionaryActions(
                            onSearchChange = dictionaryViewModel::updateCustomTermSearch,
                            onAdd = dictionaryViewModel::addCustomTerm,
                            onEdit = dictionaryViewModel::editCustomTerm,
                            onDelete = dictionaryViewModel::deleteEntries,
                            onImport = dictionaryViewModel::importCustomTerms,
                            onSetLearningEnabled = dictionaryViewModel::setLearningEnabled,
                            onRemoveLearningFiles = dictionaryViewModel::removeLearningFiles,
                            onDownloadLearningBase = dictionaryViewModel::downloadMissingBase,
                            onConfirmLearningRoute = dictionaryViewModel::confirmLearningRoute,
                            onRetryLearning = dictionaryViewModel::retryLearning,
                            onLearningRemovalSettled = dictionaryViewModel::refreshRetainedFiles,
                            onEditLearned = dictionaryViewModel::editLearned,
                            onForgetDismissed = dictionaryViewModel::forgetDismissed,
                            onAllowLearnedAgain = dictionaryViewModel::allowLearnedAgain,
                            onClearLearningMemoryResult = dictionaryViewModel::clearLearningMemoryResult,
                            onPreviewContacts = dictionaryViewModel::previewContactsImport,
                            onApplyContacts = dictionaryViewModel::applyContactsImport,
                        ),
                        transcription = TranscriptionActions(
                            onProcessingChanged = shellViewModel::setSpeechProcessing,
                            onFillerRemovalChanged = shellViewModel::setFillerRemovalEnabled,
                            onEmojiFormatterChanged = shellViewModel::setEmojiFormatterEnabled,
                            onSpokenPunctuationChanged = shellViewModel::setSpokenPunctuationEnabled,
                            onEnglishSpellingChanged = shellViewModel::setEnglishSpelling,
                            onAutoStopOnSilenceChanged = shellViewModel::setAutoStopOnSilenceEnabled,
                            onSilencePauseSecondsChanged = shellViewModel::setSilencePauseSeconds,
                            onMemorySaverChanged = shellViewModel::setMemorySaver,
                            onSpeechModelUnloadChanged = shellViewModel::setSpeechModelUnload,
                            onCasualModeChanged = shellViewModel::setCasualModeEnabled,
                        ),
                        polish = PolishActions(
                            onSetMode = polishViewModel::setPolishMode,
                            onSetLocalModel = polishViewModel::setLocalPolishModel,
                            onSetS1Control = polishViewModel::setS1Control,
                            onSetProcessing = polishViewModel::setS1Processing,
                            onCheckProcessing = polishViewModel::checkProcessing,
                            onCancelProcessingChecks = polishViewModel::cancelProcessingChecks,
                            onSaveProviderSettings = polishViewModel::saveProviderSettings,
                            onClearProvider = polishViewModel::removeProviderKey,
                            onCheckKey = polishViewModel::discoverModels,
                            onKeyDraftChanged = polishViewModel::keyDraftChanged,
                            onLoadCachedModels = polishViewModel::loadCachedModels,
                        ),
                        microphone = MicrophoneActions(
                            onInputDevicePickChanged = shellViewModel::setInputDevicePick,
                            onShowBluetoothTipsChanged = shellViewModel::setShowBluetoothTips,
                            onKeepEarbudsReadyChanged = shellViewModel::setKeepEarbudsReady,
                        ),
                        clipboard = ClipboardActions(
                            onAutoCopyChanged = shellViewModel::setAutoCopyToClipboard,
                            onRestoreClipboardChanged = shellViewModel::setRestoreClipboardAfterPaste,
                            onSmartInsertionChanged = shellViewModel::setSmartInsertionEnabled,
                        ),
                        sounds = SoundsActions(
                            onRecordingSoundsChanged = shellViewModel::setRecordingSoundsEnabled,
                            onRecordingSoundPairingChanged = shellViewModel::setRecordingSoundPairing,
                            onRecordingSoundVolumeChanged = shellViewModel::setRecordingSoundVolume,
                            onRecordingVibrationChanged = shellViewModel::setRecordingVibrationEnabled,
                        ),
                        appearance = AppearanceActions(
                            onThemeModeChanged = shellViewModel::setThemeMode,
                            onDynamicColorChanged = shellViewModel::setDynamicColorEnabled,
                            onBubbleLookChanged = shellViewModel::setBubbleLook,
                            onBubbleShowOnPasswordsChanged = bubbleVisibilityViewModel::setShowOnPasswords,
                            onBubbleHideIn = bubbleVisibilityViewModel::hideIn,
                            onBubbleShowIn = bubbleVisibilityViewModel::showIn,
                            onLoadBubblePickableApps = bubbleVisibilityViewModel::loadPickable,
                        ),
                    )
                }
                EnviousWisprApp(
                    state = AppUiState(
                        shell = shell,
                        processingWrite = processingWrite,
                        readiness = readiness,
                        history = history,
                        dictionary = dictionary,
                        polish = polish,
                        discovery = discovery,
                        models = models,
                        bubbleVisibility = bubbleVisibility,
                        storageRefreshTick = storageRefreshTick,
                    ),
                    licenseNotices = thirdPartyNotices,
                    actions = actions,
                )
            }
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        reviewAttempt?.cancel()
        reviewAttempt = null
    }

    override fun onStart() {
        super.onStart()
        recoveryForeground = com.envi.wispr.models.ModelBootstrapApplication.historyRecovery(applicationContext).foregroundStarted()
    }

    override fun onStop() {
        recoveryForeground?.close()
        recoveryForeground = null
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshReadiness()
    }

    /** Our App info page: permission recovery and the battery help (#622). */
    private fun openAppInfo() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$packageName")))
    }

    private fun requestPermissionWithRecovery(permission: String, request: (String) -> Unit) {
        val requested = getSharedPreferences("permission_requests", MODE_PRIVATE)
        val denied = androidx.core.content.ContextCompat.checkSelfPermission(this, permission) != android.content.pm.PackageManager.PERMISSION_GRANTED
        if (denied && requested.getBoolean(permission, false) && !shouldShowRequestPermissionRationale(permission)) {
            openAppInfo()
        } else {
            requested.edit().putBoolean(permission, true).apply()
            request(permission)
        }
    }

    private fun refreshReadiness() {
        readinessViewModel.refreshPermissions()
        val generation = ++modelReadinessGeneration
        lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                val selectedModel = if (polishViewModel.settings.value.loading) {
                    ProviderConfigurationRepository(this@SettingsActivity).loadLocalPolishModel()
                } else {
                    polishViewModel.settings.value.localPolishModel
                }
                readAppReadiness(this@SettingsActivity, selectedModel.descriptor())
            }
            if (generation == modelReadinessGeneration) readinessViewModel.updateVerifiedModels(snapshot)
        }
    }
}
