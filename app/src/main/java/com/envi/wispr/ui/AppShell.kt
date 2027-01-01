package com.envi.wispr.ui

import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.activity.compose.BackHandler
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import com.envi.wispr.paste.AutoPasteAvailability
import com.envi.wispr.paste.BubbleLook
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.envi.wispr.insertion.ClipboardInsertionPolicy
import com.envi.wispr.paste.PasteAccessibilityService
import com.envi.wispr.polish.LocalPolishModel
import com.envi.wispr.providers.SelfHostedProtocol
import kotlinx.coroutines.launch

@Composable
internal fun EnviousWisprApp(
    state: AppUiState,
    actions: AppActions,
) {
    if (state.loading) {
        Surface(Modifier.fillMaxSize()) {
            Box(contentAlignment = Alignment.Center) {
                Text("Preparing EnviousWispr", style = MaterialTheme.typography.titleMedium)
            }
        }
        return
    }

    // #449 chunk 2: a blocked phone gets one screen and nothing that can start a download, a load or a take.
    if (com.envi.wispr.device.DeviceTier.current == com.envi.wispr.device.DeviceTier.BLOCKED) {
        UnsupportedPhoneScreen()
        return
    }

    val preferences = state.shell.preferences
    val readiness = state.readiness.readiness
    val autoPaste = state.readiness.autoPaste
    val providerSettings = state.polish

    if (state.shouldShowOnboarding) {
        if (providerSettings.loading && preferences.onboardingStep != OnboardingStage.WELCOME.ordinal) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return
        }
        OnboardingScreen(
            selected = SetupModels.active(preferences.speechEngine, providerSettings.mode, providerSettings.localPolishModel),
            pending = preferences.setupPending,
            step = preferences.onboardingStep,
            readiness = readiness,
            autoPaste = autoPaste,
            onStepChange = actions.onboarding.onStep,
            onAdvance = actions.onboarding.onAdvance,
            onDismiss = actions.onboarding.onDismiss,
            onRequestMicrophone = actions.permissions.onRequestMicrophone,
            onRequestNotifications = actions.permissions.onRequestNotifications,
            onOpenAccessibility = actions.permissions.onOpenOnboardingAccessibility,
            onComplete = actions.onboarding.onComplete,
            look = preferences.bubbleLook,
        )
        return
    }

    var destinationName by rememberSaveable { mutableStateOf(AppDestination.History.name) }
    val destination = AppRoutes.destination(destinationName)
    var settingsPageName by rememberSaveable { mutableStateOf<String?>(null) }
    var microphoneRefusalCauseName by rememberSaveable { mutableStateOf<String?>(null) }
    // This QA-only branch is for internal build 424. Do not expose the replay on later builds.
    val replayAvailable = preferences.onboardingComplete &&
        (com.envi.wispr.BuildConfig.DEBUG || com.envi.wispr.BuildConfig.VERSION_CODE == 424)
    var replaying by rememberSaveable { mutableStateOf(false) }
    if (replayAvailable && replaying) {
        OnboardingReplay(
            selected = SetupModels.active(preferences.speechEngine, providerSettings.mode, providerSettings.localPolishModel),
            readiness = readiness,
            autoPaste = autoPaste,
            look = preferences.bubbleLook,
            permissions = actions.permissions,
            close = { replaying = false },
        )
        return
    }
    val pendingRoute by actions.shell.pendingRoute.collectAsStateWithLifecycle()
    // The AI Polish snackbar shows each completed write once. The memory lives HERE, above the animated
    // screen body, because the tab is removed while a settings page shows and a value inside it would be
    // reborn with the tab and replay the message (#67, `PolishSnackbarPolicy`).
    var lastShownWriteSequence by rememberSaveable { mutableStateOf(0) }
    val snackbarHostState = remember { SnackbarHostState() }
    // The one History card that is open, held here rather than inside the row so that scrolling it
    // out of the list, or leaving History for another tab, does not close it. Null is "all closed",
    // and holding ONE id is what makes "only one open at a time" true by construction.
    var expandedTranscriptId by rememberSaveable { mutableStateOf<Long?>(null) }
    var feedbackOpen by rememberSaveable { mutableStateOf(false) }
    if (feedbackOpen) FeedbackScreen(onDismiss = { feedbackOpen = false })
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val settingsSearchIndex = remember(preferences.onboardingComplete) {
        SettingsSearchCatalog.index(preferences.onboardingComplete)
    }
    ModelUpdatePrompt()
    // The hidden Developer page (#378 D1): the switches' owner says whether it is unlocked; seven taps on the
    // drawer's version line within three seconds unlock it. A saved Developer route resolves to nothing while
    // locked, so the tab beneath shows.
    val context = LocalContext.current
    val developerSwitches = remember { com.envi.wispr.debug.DeveloperSwitches.of(context) }
    val developerState by developerSwitches.state.collectAsState()
    val versionTaps = remember { VersionTapCounter(SystemClock::elapsedRealtime) }
    val settingsPage = AppRoutes.settingsPage(settingsPageName, developerState.unlocked)
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val view = LocalView.current

    // One path for every settings page transition so the Microphone recovery banner stays in sync (#656).
    val openSettingsPage: (SettingsPage?, String?) -> Unit = { page, causeWire ->
        settingsPageName = page?.name
        microphoneRefusalCauseName = if (page == SettingsPage.Microphone) causeWire else null
    }
    // Only armed while a settings page is open, so the system back gesture on a tab still leaves the
    // app rather than being swallowed by a handler with nothing to close.
    val closePages = { openSettingsPage(null, null) }
    val selectDestination: (AppDestination) -> Unit = { tab ->
        closePages()
        destinationName = tab.name
        if (tab == AppDestination.History) actions.history.onOpen()
    }
    BackHandler(enabled = settingsPage != null, onBack = closePages)

    LaunchedEffect(pendingRoute) {
        val route = pendingRoute ?: return@LaunchedEffect
        openSettingsPage(route.page, route.earbudRefusalCause?.wire)
        searchOpen = false
        feedbackOpen = false
        if (drawerState.isOpen) scope.launch { drawerState.close() }
        actions.shell.onConsumeRoute(route.id)
    }

    LaunchedEffect(providerSettings.writeSequence, providerSettings.message, destination) {
        val decision = PolishSnackbarPolicy.decide(lastShownWriteSequence, providerSettings.writeSequence, providerSettings.message)
        if (decision.show && destination == AppDestination.Polish) {
            lastShownWriteSequence = decision.remember
            snackbarHostState.showSnackbar(providerSettings.message)
        } else if (!decision.show) {
            lastShownWriteSequence = decision.remember
        }
    }

    // The model owner observes only the tab that shows while the activity is started (#255); a settings page,
    // onboarding and a stopped activity show none. Both the app-bar badge and PolishScreen's body read the one
    // published value, never a second computation of the same fact (architecture-rules.md RULE: own-state-locally).
    LifecycleStartEffect(destination, settingsPage) {
        actions.shell.onShowModels(if (settingsPage == null) destination else null)
        onStopOrDispose { actions.shell.onShowModels(null) }
    }
    val polishS1State = state.models.polish
    val polishEg1State = state.models.eg1Micro
    val activePolishState = if (providerSettings.localPolishModel == LocalPolishModel.EG1_MICRO) polishEg1State else polishS1State

    val layout = currentWindowLayout()
    val inlineSettings = layout.paired && settingsPage?.inDrawer == true
    val settingsIndex: @Composable (Boolean) -> Unit = { inline ->
        SettingsDrawerSheet(
            inline = inline,
            current = settingsPage,
            preferences = preferences,
            autoPaste = autoPaste,
            onClose = if (inline) null else ({ scope.launch { drawerState.close() } }),
            developerUnlocked = developerState.unlocked,
            hasUnreadWhatsNew = preferences.hasUnreadWhatsNew,
            onVersionTap = {
                if (!developerState.unlocked && versionTaps.tap()) {
                    developerSwitches.unlock()
                    Toast.makeText(context, "Developer options unlocked", Toast.LENGTH_SHORT).show()
                }
            },
            onPick = { page ->
                openSettingsPage(page, if (page == SettingsPage.Microphone) microphoneRefusalCauseName else null)
                if (!inline) scope.launch { drawerState.close() }
            },
            onOpenSearch = {
                searchOpen = true
                if (!inline) scope.launch { drawerState.close() }
            },
        )
    }
    LaunchedEffect(layout.paired) {
        if (layout.paired && drawerState.isOpen) {
            if (settingsPage == null) openSettingsPage(SettingsPage.FloatingButton, null)
            drawerState.close()
        }
    }
    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = settingsPage == null && !searchOpen && !layout.paired,
        drawerContent = { settingsIndex(false) },
    ) {
        val reducedMotion = onboardingReducedMotion()
        AppScaffold(
            destination = destination,
            page = settingsPage?.let { PageChrome(it.title) },
            snackbarHostState = snackbarHostState,
            onOpenDrawer = {
                if (layout.paired) openSettingsPage(SettingsPage.FloatingButton, null)
                else scope.launch { drawerState.open() }
            },
            inlineIndex = if (inlineSettings) ({ settingsIndex(true) }) else null,
            railSelection = when {
                settingsPage == SettingsPage.Snippets -> AppDestination.Dictionary
                settingsPage == SettingsPage.MemoryAndProcessing -> AppDestination.Transcription
                settingsPage == null -> destination
                else -> null
            },
            onBack = closePages,
            onSelectDestination = selectDestination,
            onFeedback = { feedbackOpen = true },
            onStartDictation = {
                view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                actions.shell.onStartDictation()
            },
            // `providerSettings` starts at its placeholder default (mode = OFFLINE_S1) and only
            // becomes real once the ViewModel's async initial load lands (`loading` flips to false) —
            // showing the badge before then would name a mode that may not be what is actually saved,
            // contradicting its own persisted-state contract (real bug caught in code review,
            // 2026-09-01, the badge-side twin of the same gate `PolishScreen` uses for its own body).
            topBarBadge = if (destination == AppDestination.Polish && !providerSettings.loading) {
                { PolishStatusBadge(polishStatusChip(providerSettings, activePolishState)) }
            } else null,
            hasUnreadWhatsNew = preferences.hasUnreadWhatsNew,
            onOpenSearch = { searchOpen = true },
        ) { contentModifier ->
            AnimatedContent(
                targetState = settingsPage?.let(Screen::Page) ?: Screen.Tab(destination),
                transitionSpec = {
                    if (reducedMotion) EnterTransition.None togetherWith ExitTransition.None
                    else fadeIn() togetherWith fadeOut()
                },
                label = "destination",
                modifier = contentModifier,
            ) { current ->
                when (current) {
                    is Screen.Tab -> when (current.destination) {
                        AppDestination.History -> HistoryScreen(
                            transcripts = state.history.transcripts,
                            totalCount = state.history.totalCount,
                            search = state.history.search,
                            error = state.history.error,
                            expandedId = expandedTranscriptId,
                            onExpandedChange = { expandedTranscriptId = it },
                            onSearchChange = actions.history.onSearchChange,
                            onKeep = actions.history.onKeep,
                            onDelete = actions.history.onDelete,
                            onDeleteAll = actions.history.onDeleteAll,
                            onRetryInsert = { transcript, manualSwitch, onResult ->
                                PasteAccessibilityService.insertFromHistory(
                                    transcriptId = transcript.id,
                                    text = transcript.finalText,
                                    policy = ClipboardInsertionPolicy(
                                        autoCopyToClipboard = preferences.autoCopyToClipboard,
                                        restoreClipboardAfterPaste = preferences.restoreClipboardAfterPaste,
                                        smartInsertion = preferences.smartInsertionEnabled,
                                        snippetWordSpacing = transcript.snippetWordSpacing,
                                    ),
                                    manualSwitch = manualSwitch,
                                    onResult = onResult,
                                )
                            },
                            onFallbackToManualSwitch = PasteAccessibilityService::extendRecoveryTimeout,
                            showTimings = developerState.unlocked,
                        )
                        AppDestination.Dictionary -> DictionaryScreen(
                            onOpenSnippets = { openSettingsPage(SettingsPage.Snippets, null) },
                            entries = state.dictionary.entries,
                            allTerms = state.dictionary.allTerms,
                            search = state.dictionary.search,
                            message = state.dictionary.message,
                            error = state.dictionary.error,
                            onSearchChange = actions.dictionary.onSearchChange,
                            onAdd = actions.dictionary.onAdd,
                            onEdit = actions.dictionary.onEdit,
                            onDelete = actions.dictionary.onDelete,
                            onImport = actions.dictionary.onImport,
                            blocked = state.dictionary.blocked,
                            learningMemoryResult = state.dictionary.learningMemoryResult,
                            onClearLearningMemoryResult = actions.dictionary.onClearLearningMemoryResult,
                            learningState = state.dictionary.learningState,
                            learningUseReady = state.dictionary.learningUseReady,
                            learningProgress = state.models.dictionaryProgress,
                            learningMissingBase = state.dictionary.learningMissingBase,
                            learningFilesRetained = state.dictionary.learningFilesRetained,
                            learningRouteToConfirm = state.dictionary.learningRouteToConfirm,
                            learningRemoval = state.models.dictionaryRemoval,
                            onRetryLearning = actions.dictionary.onRetryLearning,
                            onLearningRemovalSettled = actions.dictionary.onLearningRemovalSettled,
                            onConfirmLearningRoute = actions.dictionary.onConfirmLearningRoute,
                            learningAutoPasteReady = state.readiness.autoPaste == com.envi.wispr.paste.AutoPasteAvailability.LIVE,
                            onSetLearningEnabled = actions.dictionary.onSetLearningEnabled,
                            onRemoveLearningFiles = actions.dictionary.onRemoveLearningFiles,
                            onDownloadLearningBase = actions.dictionary.onDownloadLearningBase,
                            onEditLearned = actions.dictionary.onEditLearned,
                            onForgetDismissed = actions.dictionary.onForgetDismissed,
                            onAllowLearnedAgain = actions.dictionary.onAllowLearnedAgain,
                            onPreviewContacts = actions.dictionary.onPreviewContacts,
                            onApplyContacts = actions.dictionary.onApplyContacts,
                        )
                        AppDestination.Transcription -> TranscriptionScreen(
                            engineStates = com.envi.wispr.asr.SpeechEngine.entries.associateWith(state.models::speechEngine),
                            readiness = readiness,
                            preferences = preferences,
                            onSpeechEngineChanged = actions.transcription.onSpeechEngineChanged,
                            onOpenMemoryAndProcessing = { openSettingsPage(SettingsPage.MemoryAndProcessing, null) },
                            onRefreshReadiness = actions.shell.onRefreshReadiness,
                            onFillerRemovalChanged = actions.transcription.onFillerRemovalChanged,
                            onEmojiFormatterChanged = actions.transcription.onEmojiFormatterChanged,
                            onSpokenPunctuationChanged = actions.transcription.onSpokenPunctuationChanged,
                            onEnglishSpellingChanged = actions.transcription.onEnglishSpellingChanged,
                            onAutoStopOnSilenceChanged = actions.transcription.onAutoStopOnSilenceChanged,
                            onSilencePauseSecondsChanged = actions.transcription.onSilencePauseSecondsChanged,
                            onCasualModeChanged = actions.transcription.onCasualModeChanged,
                        )
                        AppDestination.Polish -> PolishScreen(
                            settings = providerSettings,
                            s1State = polishS1State,
                            eg1State = polishEg1State,
                            discovery = state.discovery,
                            onSetMode = actions.polish.onSetMode,
                            onSetLocalModel = actions.polish.onSetLocalModel,
                            onSetS1Control = actions.polish.onSetS1Control,
                            onSetProcessing = actions.polish.onSetProcessing,
                            onCheckProcessing = actions.polish.onCheckProcessing,
                            onCancelProcessingChecks = actions.polish.onCancelProcessingChecks,
                            latestPolishResult = providerSettings.latestProcessingResult?.displayLine(),
                            onSave = { provider, model, apiKey, discoverySequence ->
                                actions.polish.onSaveProviderSettings(provider, model, null, apiKey, SelfHostedProtocol.OPENAI_COMPATIBLE, discoverySequence)
                            },
                            onClearProvider = actions.polish.onClearProvider,
                            onCheckKey = actions.polish.onCheckKey,
                            onKeyDraftChanged = actions.polish.onKeyDraftChanged,
                            onLoadCachedModels = actions.polish.onLoadCachedModels,
                            onRefreshReadiness = actions.shell.onRefreshReadiness,
                        )
                    }
                    is Screen.Page -> when (current.page) {
                        SettingsPage.WhatsNew -> WhatsNewPage(onSeen = actions.shell.onMarkWhatsNewSeen, onRatedOnPlay = actions.shell.onRatedOnPlay)
                        SettingsPage.Appearance -> AppearancePage(preferences, actions.appearance)
                        SettingsPage.FloatingButton -> FloatingButtonPage(
                            preferences = preferences,
                            bubbleVisibility = state.bubbleVisibility,
                            actions = actions.appearance,
                        )
                        SettingsPage.Microphone -> MicrophonePage(
                            readiness = readiness,
                            preferences = preferences,
                            onRequestMicrophone = actions.permissions.onRequestMicrophone,
                            onInputDevicePickChanged = actions.microphone.onInputDevicePickChanged,
                            onKeepEarbudsReadyChanged = actions.microphone.onKeepEarbudsReadyChanged,
                            refusalCause = EarbudRefusalCause.fromWire(microphoneRefusalCauseName),
                            onDismissRefusalNotice = { microphoneRefusalCauseName = null },
                        )
                        SettingsPage.Sounds -> SoundsPage(preferences, actions.sounds)
                        SettingsPage.MemoryAndProcessing -> MemoryAndProcessingPage(
                            preferences = preferences,
                            latestSpeechResult = providerSettings.latestProcessingResult?.speechDisplayLine(),
                            onMemorySaverChanged = actions.transcription.onMemorySaverChanged,
                            onSpeechModelUnloadChanged = actions.transcription.onSpeechModelUnloadChanged,
                        )
                        SettingsPage.Snippets -> SnippetsPage(onOpenWords = {
                            selectDestination(AppDestination.Dictionary)
                        })
                        SettingsPage.Clipboard -> ClipboardPage(
                            preferences = preferences,
                            onAutoCopyChanged = actions.clipboard.onAutoCopyChanged,
                            onRestoreClipboardChanged = actions.clipboard.onRestoreClipboardChanged,
                            onSmartInsertionChanged = actions.clipboard.onSmartInsertionChanged,
                        )
                        SettingsPage.Permissions -> PermissionsPage(
                            readiness = readiness,
                            autoPaste = autoPaste,
                            providerSettings = providerSettings,
                            speechEngine = preferences.speechEngine,
                            modelWorkRefreshTick = state.storageRefreshTick,
                            onboardingComplete = preferences.onboardingComplete,
                            onContinueSetup = actions.onboarding.onResume,
                            onReplay = if (replayAvailable) ({ replaying = true }) else null,
                            onOpenTab = selectDestination,
                            onOpenStorage = { openSettingsPage(SettingsPage.Storage, null) },
                            onRequestMicrophone = actions.permissions.onRequestMicrophone,
                            onRequestNotifications = actions.permissions.onRequestNotifications,
                            onOpenAccessibility = actions.permissions.onOpenAccessibility,
                            onOpenAppInfo = actions.permissions.onOpenAppInfo,
                        )
                        SettingsPage.Privacy -> {
                            var retained by remember { mutableStateOf(false) }
                            LaunchedEffect(developerState) {
                                retained = withContext(Dispatchers.IO) { com.envi.wispr.debug.DeveloperLogs.of(context).retainedFilesExist() }
                            }
                            PrivacyPage(
                                showDetailedLog = detailedLogSentenceShown(
                                    detailedLogOn = developerState.detailedLog == com.envi.wispr.debug.DeveloperSwitches.Switch.On,
                                    retainedFilesExist = retained,
                                ),
                            )
                        }
                        SettingsPage.Storage -> StoragePage()
                        SettingsPage.Licenses -> LicensesPage()
                        SettingsPage.Developer -> DeveloperPage()
                    }
                }
            }
        }
    }
    if (searchOpen) {
        SettingsSearchDialog(
            index = settingsSearchIndex,
            query = searchQuery,
            developerUnlocked = developerState.unlocked,
            onQueryChange = { searchQuery = it },
            onSelect = { picked ->
                searchOpen = false
                searchQuery = ""
                val target = picked.entry.target
                when (target) {
                    is SettingsSearchTarget.Tab -> selectDestination(target.destination)
                    is SettingsSearchTarget.Page -> {
                        openSettingsPage(target.page, if (target.page == SettingsPage.Microphone) microphoneRefusalCauseName else null)
                    }
                }
                target.sectionHint?.let { hint ->
                    scope.launch {
                        snackbarHostState.currentSnackbarData?.dismiss()
                        snackbarHostState.showSnackbar("Look for $hint")
                    }
                }
            },
            onDismiss = {
                searchOpen = false
                searchQuery = ""
            },
        )
    }
}

/** A replay never writes first-run progress or confirms a model change. */
@Composable
internal fun OnboardingReplay(
    selected: SetupModels,
    readiness: AppReadiness,
    autoPaste: AutoPasteAvailability,
    look: BubbleLook,
    permissions: PermissionActions,
    close: () -> Unit,
) {
    var step by rememberSaveable { mutableIntStateOf(OnboardingStage.WELCOME.ordinal) }
    BackHandler(onBack = close)
    OnboardingScreen(
        step = step,
        readiness = readiness,
        autoPaste = autoPaste,
        onStepChange = { step = it },
        onAdvance = { _, _ -> },
        onDismiss = close,
        onRequestMicrophone = permissions.onRequestMicrophone,
        onRequestNotifications = permissions.onRequestNotifications,
        onOpenAccessibility = permissions.onOpenOnboardingAccessibility,
        onComplete = close,
        selected = selected,
        look = look,
        replay = true,
    )
}
