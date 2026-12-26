package com.envi.wispr.ui

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.MotionEvent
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
import com.envi.wispr.about.ReviewHeldReason
import com.envi.wispr.about.ReviewRunLedger
import com.envi.wispr.about.ReviewVisit
import com.envi.wispr.about.isRatingVisit
import com.envi.wispr.about.isUserOpen
import com.envi.wispr.about.openedByHomeApp
import com.envi.wispr.paste.AccessibilityPermission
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

class SettingsActivity : ComponentActivity() {
    private var modelReadinessGeneration = 0L
    private var recoveryForeground: AutoCloseable? = null
    /** This visit's rating-card attempt (#611); every touch and key reaches it. */
    private var reviewVisit: ReviewVisit? = null
    /** Whether the user opened this instance (#671), decided once and kept with its state. */
    private var openedByUser = false
    private var restored = false
    /** When this instance last stopped, on `elapsedRealtime`; null until it has. */
    private var stoppedAtMs: Long? = null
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

    private val pendingPermissionRationale = mutableMapOf<String, Boolean>()
    private var permissionRecoveryDialog: android.app.AlertDialog? = null

    private val microphonePermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        onPermissionResult(Manifest.permission.RECORD_AUDIO, granted)
    }

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        onPermissionResult(Manifest.permission.POST_NOTIFICATIONS, granted)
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
        // The accessibility shortcut can flip auto-paste with this screen still showing, so no resume follows (#622).
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                AccessibilityPermission.changes(applicationContext).collect { readinessViewModel.refreshPermissions() }
            }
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

        // #611, #671: what makes a later start a visit that may show Google Play's rating card.
        restored = savedInstanceState != null
        for (permission in RECOVERABLE_PERMISSIONS) {
            val key = STATE_PENDING_RATIONALE_PREFIX + permission
            if (savedInstanceState?.containsKey(key) == true) {
                pendingPermissionRationale[permission] = savedInstanceState.getBoolean(key)
            }
        }
        // A screen saved by a version from before #671 carries no answer, so it is worked out again.
        val savedAnswer = savedInstanceState?.takeIf { it.containsKey(STATE_OPENED_BY_USER) }?.getBoolean(STATE_OPENED_BY_USER)
        openedByUser = savedAnswer ?: isUserOpen(
            action = intent?.action,
            launcherCategory = intent?.hasCategory(Intent.CATEGORY_LAUNCHER) == true,
            hasData = intent?.data != null,
            fromRecents = (intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0,
            fromHomeApp = { openedByHomeApp(this) },
        )
        stoppedAtMs = savedInstanceState?.takeIf { it.containsKey(STATE_STOPPED_AT) }?.getLong(STATE_STOPPED_AT)

        setContent {
            val shell by shellViewModel.state.collectAsStateWithLifecycle()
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
                            onRatedOnPlay = ::ratedOnPlay,
                        ),
                        permissions = PermissionActions(
                            onRequestMicrophone = {
                                requestPermissionWithRecovery(Manifest.permission.RECORD_AUDIO) { microphonePermission.launch(it) }
                            },
                            onRequestNotifications = {
                                requestPermissionWithRecovery(Manifest.permission.POST_NOTIFICATIONS) { notificationPermission.launch(it) }
                            },
                            onOpenAccessibility = {
                                startActivity(AccessibilityGuideActivity.intent(this, AccessibilityGuideSource.PERMISSIONS))
                            },
                            onOpenAppInfo = ::openAppInfo,
                            onOpenOnboardingAccessibility = {
                                startActivity(AccessibilityGuideActivity.intent(this, AccessibilityGuideSource.ONBOARDING))
                            },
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
                            onSpeechEngineChanged = shellViewModel::setSpeechEngine,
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
        reviewVisit?.disturbed()
    }

    /** [onUserInteraction] hears only the finger going down; a long scroll must keep the rating card waiting too. */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        reviewVisit?.disturbed()
        return super.dispatchTouchEvent(event)
    }

    /** Another of our screens sent the user here for something: not a visit that may ask (#671). */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        reviewVisit?.job?.cancel()
        stoppedAtMs = SystemClock.elapsedRealtime()
    }

    override fun onStart() {
        super.onStart()
        recoveryForeground = com.envi.wispr.models.ModelBootstrapApplication.historyRecovery(applicationContext).foregroundStarted()
        started.incrementAndGet()
        reviewVisit = if (ratingVisitStarts()) startReviewVisit() else null
    }

    /** The Rate button: someone just sent to the listing is not asked again for the cooldown (#671). */
    private fun ratedOnPlay(opened: Boolean) {
        Telemetry.capture(AnalyticsEvent.ReviewLinkOpened(opened))
        if (!opened) return
        lifecycleScope.launch {
            // A failed write costs one early request, never the button.
            runCatching { AppPreferences(applicationContext).setReviewPromptLastAskedMs(System.currentTimeMillis()) }
        }
    }

    /** Never over the unsupported-phone screen (#449): that screen is the only surface on a blocked phone. */
    private fun ratingVisitStarts(): Boolean =
        com.envi.wispr.device.DeviceTier.current != com.envi.wispr.device.DeviceTier.BLOCKED &&
            isRatingVisit(openedByUser, restored, stoppedAtMs, SystemClock.elapsedRealtime())

    private fun startReviewVisit() = PlayReviewPrompt.start(
        activity = this,
        // The same four the screen waits on (`AppUiState.loading`): never over "Preparing EnviousWispr".
        screenReady = combine(
            shellViewModel.state, historyViewModel.state, dictionaryViewModel.state, readinessViewModel.state,
            AppUiState::screenLoaded,
        ),
        prefs = AppPreferences(applicationContext),
        history = TranscriptRepository(EnviousWisprDatabase.get(applicationContext).transcriptDao()),
        // No journal means no one reported this process's endings: hold rather than guess.
        ledger = { if (Telemetry.journal == null) ReviewHeldReason.FAILED_TAKE else ReviewRunLedger.RUN.hold },
    )

    override fun onStop() {
        recoveryForeground?.close()
        recoveryForeground = null
        stoppedAtMs = SystemClock.elapsedRealtime()
        started.decrementAndGet()
        super.onStop()
    }

    override fun onDestroy() {
        permissionRecoveryDialog?.dismiss()
        permissionRecoveryDialog = null
        super.onDestroy()
    }

    /** Runs after [onStop], so the time just recorded is the one kept. */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_OPENED_BY_USER, openedByUser)
        stoppedAtMs?.let { outState.putLong(STATE_STOPPED_AT, it) }
        pendingPermissionRationale.forEach { (permission, rationale) ->
            outState.putBoolean(STATE_PENDING_RATIONALE_PREFIX + permission, rationale)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshReadiness()
    }

    /** Our App info page: permission recovery and the battery help (#622). */
    private fun openAppInfo() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$packageName")))
    }

    private fun permissionRecoveryStore(): PermissionRecoveryStore =
        PermissionRecoveryStore(getSharedPreferences(PermissionRecoveryStore.PREFS_NAME, MODE_PRIVATE))

    private fun requestPermissionWithRecovery(permission: String, request: (String) -> Unit) {
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(this, permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val store = permissionRecoveryStore()
        val rationale = shouldShowRequestPermissionRationale(permission)
        when (decidePermissionRequest(granted, store.isPermanentlyDenied(permission), rationale)) {
            PermissionRequestAction.ALREADY_GRANTED -> {
                pendingPermissionRationale.remove(permission)
                store.clear(permission)
                readinessViewModel.refreshPermissions()
            }
            PermissionRequestAction.OPEN_APP_INFO -> openAppInfo()
            PermissionRequestAction.REQUEST_SYSTEM_PROMPT -> {
                pendingPermissionRationale[permission] = rationale
                request(permission)
            }
        }
    }

    private fun onPermissionResult(permission: String, granted: Boolean) {
        val rationaleBefore = pendingPermissionRationale.remove(permission) ?: false
        val rationaleAfter = shouldShowRequestPermissionRationale(permission)
        val store = permissionRecoveryStore()
        val next = nextPermanentlyDenied(
            previouslyDenied = store.isPermanentlyDenied(permission),
            granted = granted,
            rationaleBefore = rationaleBefore,
            rationaleAfter = rationaleAfter,
        )
        store.setPermanentlyDenied(permission, next)
        readinessViewModel.refreshPermissions()
        if (shouldOfferAppInfoDialog(granted, rationaleBefore, rationaleAfter) && !isFinishing && !isDestroyed) {
            permissionRecoveryDialog?.dismiss()
            permissionRecoveryDialog = android.app.AlertDialog.Builder(this)
                .setMessage("You can allow this permission in Android Settings.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Open App info") { _, _ -> openAppInfo() }
                .show()
        }
    }

    private fun clearGrantedPermissionRecovery() {
        val store = permissionRecoveryStore()
        for (permission in RECOVERABLE_PERMISSIONS) {
            if (androidx.core.content.ContextCompat.checkSelfPermission(this, permission) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                pendingPermissionRationale.remove(permission)
                store.clear(permission)
            }
        }
    }

    private fun refreshReadiness() {
        readinessViewModel.refreshPermissions()
        clearGrantedPermissionRecovery()
        val generation = ++modelReadinessGeneration
        lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                val selectedModel = if (polishViewModel.settings.value.loading) {
                    runCatching { ProviderConfigurationRepository(this@SettingsActivity).loadLocalPolishModel() }
                        .getOrDefault(com.envi.wispr.polish.LocalPolishModel.S1_MINI)
                } else {
                    polishViewModel.settings.value.localPolishModel
                }
                readAppReadiness(this@SettingsActivity, selectedModel.descriptor())
            }
            if (generation == modelReadinessGeneration) readinessViewModel.updateVerifiedModels(snapshot)
        }
    }

    internal companion object {
        private const val STATE_OPENED_BY_USER = "review_opened_by_user"
        private const val STATE_STOPPED_AT = "review_stopped_at"
        private const val STATE_PENDING_RATIONALE_PREFIX = "pending_permission_rationale:"
        private val RECOVERABLE_PERMISSIONS = listOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.POST_NOTIFICATIONS,
        )
        private val started = AtomicInteger(0)

        /** The app's own screen is showing, so the rating notification waits (#671). */
        internal val onScreen: Boolean get() = started.get() > 0
    }
}
