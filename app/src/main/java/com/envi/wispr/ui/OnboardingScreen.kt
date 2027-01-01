package com.envi.wispr.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.envi.wispr.device.DeviceTier
import com.envi.wispr.models.ModelHealth
import com.envi.wispr.models.ModelUiAction
import com.envi.wispr.paste.AutoPasteAvailability
import com.envi.wispr.paste.BubbleLook
import com.envi.wispr.shortcuts.RecordingOverlayState
import com.envi.wispr.ui.theme.LocalDarkTheme

/** The Accessibility card says what the service does, in the words of the Android service description. */
internal const val ACCESSIBILITY_CARD_COPY =
    "To find your text box, show the floating bubble beside it, and paste your words after you start a dictation."

/** The activity retains this visit across rotation. Closing discards its entire child store. */
internal class OnboardingReplaySession : androidx.lifecycle.ViewModel(), ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()
    var step by mutableStateOf<Int?>(null)
        private set

    fun open() { step = OnboardingStage.WELCOME.ordinal }
    fun move(next: Int) { if (step != null) step = next }
    fun close() {
        step = null
        viewModelStore.clear()
    }
    override fun onCleared() = close()
}

@Composable
private fun replayModel(owner: OnboardingReplaySession): OnboardingViewModel {
    val app = androidx.compose.ui.platform.LocalContext.current.applicationContext as android.app.Application
    return viewModel(viewModelStoreOwner = owner) {
        OnboardingViewModel.forReplay(app)
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun OnboardingScreen(
    step: Int,
    readiness: AppReadiness,
    autoPaste: AutoPasteAvailability,
    onStepChange: (Int) -> Unit,
    /** Stores a step the screen moved to without a tap, from the stored one ([onboardingStepToRecord]). */
    onAdvance: (from: Int, to: Int) -> Unit,
    onDismiss: () -> Unit,
    onRequestMicrophone: () -> Unit,
    onRequestNotifications: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onComplete: () -> Unit,
    look: BubbleLook = BubbleLook.DEFAULT,
    selected: SetupModels = SetupModels(),
    pending: Boolean = false,
    replay: OnboardingReplaySession? = null,
) {
    val model: OnboardingViewModel = if (replay != null) replayModel(replay) else viewModel()
    val requested = onboardingStage(step, readiness, autoPaste, selected)
    // If installed models change mid-replay, return to the preview instead of entering live delivery.
    val stage = if (replay != null && requested == OnboardingStage.DOWNLOADS) OnboardingStage.WELCOME else requested
    var choosing by rememberSaveable { mutableStateOf(pending) }
    var languageOpen by remember { mutableStateOf(false) }
    val showChoice = stage == OnboardingStage.WELCOME && choosing
    val downloads by remember(selected, stage) {
        if (stage == OnboardingStage.DOWNLOADS) model.downloads(selected) else kotlinx.coroutines.flow.flowOf(emptyMap())
    }.collectAsStateWithLifecycle(initialValue = emptyMap())
    if (showChoice) {
        LifecycleStartEffect(Unit) {
            model.inspectChoice()
            onStopOrDispose { }
        }
    }
    val offer = if (showChoice) model.choice?.let { model.phone?.recommend(it) } else null
    val permissionsReady = readiness.setupPermissionsReady(autoPaste)
    // The downloads finishing moves setup on without a tap; store that step like every tapped one, so it is
    // restored and reported once (#563). `onboardingStepToRecord` never stores a stage behind the saved step.
    LaunchedEffect(step, stage) { onboardingStepToRecord(step, stage)?.let { onAdvance(step, it) } }
    val dark = LocalDarkTheme.current ?: isSystemInDarkTheme()
    val demoPalette = onboardingDemoPalette(dark)
    val background = demoPalette.background
    val surface = demoPalette.surface
    val foreground = demoPalette.foreground
    val muted = demoPalette.muted
    val accent = demoPalette.accent
    val fill = if (dark) Color(0xFF6B4FD1) else Color(0xFF241432)
    val green = if (dark) Color(0xFF5CC99A) else Color(0xFF087D55)
    val border = demoPalette.border
    val leavePermissions = { exit: SetupExit ->
        if (stage == OnboardingStage.PERMISSIONS) model.permissionReport.left(exit, readiness, autoPaste)
    }
    val activity = LocalActivity.current
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        // Turning the phone stops the activity too, and the user is still on the screen.
        if (activity?.isChangingConfigurations != true) leavePermissions(SetupExit.AWAY)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (stage == OnboardingStage.PERMISSIONS) model.onPermissionsResumed(autoPaste)
    }
    LaunchedEffect(autoPaste) {
        model.syncAccessibilityReassurance(autoPaste)
    }
    // Going on is read from the screen, not the button: a lost permission that comes back restores a later step by itself.
    var shownStage by remember { mutableStateOf(stage) }
    LaunchedEffect(stage) {
        if (shownStage == OnboardingStage.PERMISSIONS && stage > OnboardingStage.PERMISSIONS) {
            model.permissionReport.left(SetupExit.CONTINUED, readiness, autoPaste)
        }
        shownStage = stage
    }
    // Back goes ONE screen back, and at the welcome (or during a readiness fallback behind the saved step)
    // it is Android's own back so saved progress is preserved and setup is never skipped (founder, phone pass
    // of build 121). "Set up later" is the one way to dismiss setup.
    BackHandler(enabled = onboardingAllowsStepBack(step, stage)) {
        if (model.busy) return@BackHandler
        leavePermissions(SetupExit.BACK)
        if (stage == OnboardingStage.DOWNLOADS || stage == OnboardingStage.PERMISSIONS) choosing = true
        onStepChange(when (stage) {
            OnboardingStage.PRACTICE -> OnboardingStage.DEMO.ordinal
            OnboardingStage.DEMO -> OnboardingStage.PERMISSIONS.ordinal
            OnboardingStage.WELCOME, OnboardingStage.DOWNLOADS, OnboardingStage.PERMISSIONS -> OnboardingStage.WELCOME.ordinal
        })
    }
    BackHandler(enabled = showChoice) {
        if (!model.busy) {
            choosing = false
            languageOpen = false
        }
    }
    // Load the speech and polish engines once required setup permissions are live across Permissions, Demo,
    // and Practice on supported phone tiers (#631), so the first practice take does not pay their cold start
    // (founder, phone pass of build 121). Held only while the app is started: Home or the lock screen releases them.
    val warming = shouldWarmOnboardingEngines(stage, permissionsReady, DeviceTier.current)
    LifecycleStartEffect(warming, selected) {
        if (warming) model.warmEngines()
        onStopOrDispose { if (warming) model.coolEngines() }
    }
    // The practice box is admitted to the accessibility service while the practice stage is started (visible),
    // not only resumed: launching translucent VoiceInputActivity (side button, Quick Settings tile, or bubble
    // fallback) pauses SettingsActivity without stopping it, so ON_START/ON_STOP keeps PRACTICE_FIELD_ID
    // admitted across that handoff while Home/app-switch still withdraws it and EditorTargetTracker's
    // isInFocusedWindow check plus snapshot.targetFieldId == PRACTICE_FIELD_ID exclude split-screen takes.
    LifecycleStartEffect(stage) {
        if (stage == OnboardingStage.PRACTICE) model.enterPractice()
        onStopOrDispose { if (stage == OnboardingStage.PRACTICE) model.leavePractice() }
    }
    // The demo's first scene is a wall of the phone's own app icons; they prefetch on Permissions once
    // required setup permissions are live (#631), stay loaded through the Apps demo scene while started,
    // and release synchronously on ON_STOP, scene exit, permission loss, or disposal.
    var demoShowsApps by remember(stage) { mutableStateOf(true) }
    val needsDemoIcons = shouldLoadOnboardingDemoIcons(stage, permissionsReady, demoShowsApps)
    val wallVersion by model.wallVersion.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.CREATED)
    LifecycleStartEffect(needsDemoIcons) {
        if (needsDemoIcons) model.loadDemoIcons()
        else model.clearDemoIcons()
        onStopOrDispose { model.clearDemoIcons() }
    }
    val paired = currentWindowLayout().paired
    // The two layouts mount the video at different composition sites. Own only its
    // user-visible position and pause here, leaving media resources with the visible host.
    val storyState = rememberWelcomeStoryState()
    val practiceBox = remember { FocusRequester() }
    // Test tags are exported as accessibility view ids so the service can name the practice box.
    Surface(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }, color = background, contentColor = foreground) {
        BoxWithConstraints(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()
            .padding(horizontal = 24.dp, vertical = 14.dp)) {
            // Use the actual room left after insets/keyboard, including short portrait and split windows.
            val shortWindow = maxHeight < 560.dp
            val wide = paired && maxWidth >= 720.dp && maxHeight >= 360.dp
            key(stage, showChoice) {
                val pageScroll = rememberScrollState()
                val bodyScroll = rememberScrollState()
                val wholePageScroll = shortWindow && stage != OnboardingStage.DEMO && (!wide || stage == OnboardingStage.PRACTICE)
                val speechReady = selected.speech in readiness.speechEnginesReady ||
                    downloads[selected.speech.descriptor.id]?.state?.health == ModelHealth.READY
                val activeDownloadIndex = if (speechReady && selected.polish != null) 1 else 0
                val activeDescriptor = selected.files[activeDownloadIndex]
                val transfer = downloads[activeDescriptor.id]
                val activeDownload = transfer?.state
                val practiceLanded = model.practiceOutcome == PracticeOutcome.LANDED || model.practiceOutcome == PracticeOutcome.LANDED_BY_TAP
                val story: @Composable () -> Unit = {
                    OnboardingWelcomeStory(surface, foreground, muted, accent, storyState)
                }
                val notice: @Composable () -> Unit = {
                    if (showChoice && model.downloadMessage.isNotBlank()) Text(model.downloadMessage, Modifier.padding(top = 12.dp), color = muted, textAlign = TextAlign.Center)
                }
                val heading: @Composable () -> Unit = {
                    when (stage) {
                        OnboardingStage.WELCOME -> {
                            val phone = model.phone
                            when {
                                !showChoice -> SetupHeading("Speak naturally.\nGet polished text.", "Turn messy speech into clear, ready-to-send writing.", muted)
                                phone == null -> SetupHeading("Your offline setup.", "Checking your phone…", muted)
                                offer == null -> SetupHeading("What do you speak?", "Your phone language isn’t supported yet. Choose a language you speak so we can suggest the right models for your phone.", muted)
                                else -> SetupHeading("Your offline setup.", offer.subtitle(phone), muted)
                            }
                        }
                        OnboardingStage.DOWNLOADS -> {
                            val index = activeDownloadIndex
                            val descriptor = activeDescriptor
                            SetupHeading(if (index == 0) "First, get your\nwords right." else "Less cleanup.\nMore ready to send.",
                                if (index == 0) "${descriptor.displayName} recognizes your speech in ${SpeechEngineCopy.languages(selected.speech).size} languages, even offline."
                                else "${descriptor.displayName} turns your spoken thoughts into polished text, with punctuation, paragraphs and less filler.", muted)
                        }
                        OnboardingStage.PERMISSIONS -> {
                            SetupHeading(if (selected.polish == null) "You’re ready to dictate." else "Your models are ready.\nLet’s try them.",
                                "Allow EnviousWispr to hear your words and put the text where you need it.", muted)
                        }
                        OnboardingStage.PRACTICE -> {
                            val hold = model.lesson == PracticeLesson.HOLD
                            val outcome = model.practiceOutcome
                            val landed = practiceLanded
                            // While a take runs, the instruction follows the gesture actually in use, not the lesson: a
                            // held take has no check to tap, and a tapped take does not stop on release.
                            val holding = model.takeHeld == true
                            val (title, line) = when (model.practicePhase) {
                                RecordingOverlayState.Phase.STARTING -> "Getting ready to listen…" to (if (holding) "Keep holding." else "One moment.")
                                RecordingOverlayState.Phase.RECORDING ->
                                    if (holding) "Keep holding. We’re listening." to "Let go when you’re done."
                                    else "Go ahead. We’re listening." to "Speak naturally. Tap the check when you’re done."
                                RecordingOverlayState.Phase.PROCESSING -> "Tidying your words…" to "Your words will appear in the text box."
                                RecordingOverlayState.Phase.IDLE -> when (outcome) {
                                    PracticeOutcome.WORKING -> "Tidying your words…" to "Your words will appear in the text box."
                                    PracticeOutcome.LANDED -> "Nice, that worked!" to
                                        (if (hold) "You can tap to dictate or hold to talk." else "Your words are in the box. Try holding the bubble next.")
                                    PracticeOutcome.LANDED_BY_TAP -> "Nice, that worked!" to "That was a tap. Now hold the bubble while you talk, and let go when you are done."
                                    PracticeOutcome.NOTHING_LANDED -> "No words landed in the box." to
                                        (if (hold) "Hold the bubble and speak, then let go." else "Tap the bubble and speak, then tap the check.")
                                    null -> if (hold) "Try holding the bubble." to "Now hold the bubble and talk; let go when you are done."
                                        else "Try your first dictation." to "Tap the bubble and say…"
                                }
                            }
                            SetupHeading(title, line, muted)
                            if (!model.practicing && !landed) {
                                Text(if (hold) "“And, um, let her know I miss her.”" else "“Um, tell Grandma, uh, I’ll call her on Sunday.”",
                                    color = muted, fontSize = 12.sp, modifier = Modifier.padding(bottom = 12.dp))
                            }
                        }
                        OnboardingStage.DEMO -> SetupHeading("See how it works", "Tap to dictate or hold to talk.", muted)
                    }
                }
                val welcome = stage == OnboardingStage.WELCOME && !showChoice
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(40.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically) {
                    val panel = Modifier.weight(1f, fill = false).widthIn(max = 480.dp).fillMaxWidth()
                    if (wide) {
                        Column(panel, horizontalAlignment = Alignment.CenterHorizontally) {
                            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                                horizontalAlignment = Alignment.CenterHorizontally) {
                                OnboardingLips(Modifier.size(84.dp), energetic = stage == OnboardingStage.DOWNLOADS ||
                                    model.practicePhase == RecordingOverlayState.Phase.RECORDING)
                                heading()
                                if (welcome) notice()
                            }
                            if (welcome) {
                                Spacer(Modifier.height(18.dp))
                                SetupButton("Get Started!", fill) { choosing = true }
                            }
                        }
                    }
                    if (wide && welcome) {
                        Column(panel.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) { story() }
                    } else {
                        val page = if (wide) panel else Modifier.fillMaxSize()
                        Column(page.then(if (wholePageScroll) Modifier.verticalScroll(pageScroll) else Modifier),
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            if (!wide && !shortWindow) OnboardingLips(Modifier.size(if (stage == OnboardingStage.PRACTICE || stage == OnboardingStage.DEMO) 84.dp else 140.dp),
                                energetic = stage == OnboardingStage.DOWNLOADS || model.practicePhase == RecordingOverlayState.Phase.RECORDING)
                            if (stage == OnboardingStage.DEMO) {
                                Box(Modifier.weight(1f).widthIn(max = 480.dp).fillMaxWidth().padding(top = 8.dp)) {
                                    OnboardingDemo(model.iconWall, wallVersion, look, demoPalette, onFinished = { onStepChange(OnboardingStage.PRACTICE.ordinal) }, onSceneChange = { demoShowsApps = it == DemoScene.APPS })
                                }
                            } else Column((if (wholePageScroll) Modifier else Modifier.weight(1f, fill = !wide).verticalScroll(bodyScroll))
                                .widthIn(max = 480.dp).fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally) {
                                if (!wide) heading()
                                when (stage) {
                                    OnboardingStage.DEMO -> Unit
                                    OnboardingStage.WELCOME -> {
                                        if (showChoice) {
                                            OnboardingChoice(model, offer, demoPalette, languageOpen) { languageOpen = false }
                                            notice()
                                        } else if (!wide) story()
                                    }
                                    OnboardingStage.DOWNLOADS -> {
                                        val descriptor = activeDescriptor
                                        val index = activeDownloadIndex
                                        val state = activeDownload
                                        Surface(color = surface, shape = RoundedCornerShape(16.dp)) {
                                            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                                Text(if (index == 0) "Speech recognition" else "AI polish", fontWeight = FontWeight.Bold)
                                                Text("${descriptor.displayName} · ${formatModelBytes(descriptor.files.sumOf { it.expectedBytes })}", color = muted, fontSize = 12.sp)
                                                if (state != null && state.total > 0 && (state.transferRunning || transfer.sharedPause || state.action in listOf(ModelUiAction.PAUSE, ModelUiAction.RESUME))) {
                                                    LinearProgressIndicator(progress = { (state.bytes.toFloat() / state.total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth(), color = accent)
                                                    Text("${formatModelBytes(state.bytes)} of ${formatModelBytes(state.total)}", fontSize = 12.sp, color = muted)
                                                } else if (state?.action == ModelUiAction.PAUSE) {
                                                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = accent)
                                                }
                                                Text(state?.label ?: "Checking your models…", color = muted, fontSize = 13.sp)
                                                state?.reason?.let { Text(it, fontSize = 12.sp, color = muted) }
                                            }
                                        }
                                        Text(if (selected.polish == null) "We’ll continue when speech recognition is ready." else if (index == 0) "Both models will be ready before we continue." else "Speech recognition is ready. Finishing AI polish.", Modifier.padding(top = 16.dp), color = muted, fontSize = 12.sp, textAlign = TextAlign.Center)
                                        // The download is a foreground job once running, so it carries on behind other apps (#642).
                                        // Queued work (including waiting for Wi-Fi or low storage) has not started a foreground transfer yet.
                                        val transferRunning = state?.transferRunning == true
                                        if (transferRunning) {
                                            Text("You can use other apps while this downloads.", Modifier.padding(top = 6.dp), color = muted, fontSize = 12.sp, textAlign = TextAlign.Center)
                                        }
                                        when (downloadNotificationPrompt(transferRunning, readiness.notificationsGranted)) {
                                            DownloadNotificationPrompt.HIDDEN -> Unit
                                            DownloadNotificationPrompt.OFFER_OPT_IN -> TextButton(onClick = onRequestNotifications) {
                                                Text("Show download progress in notifications", color = accent, fontSize = 12.sp)
                                            }
                                            DownloadNotificationPrompt.GRANTED_CONFIRMATION -> Text(
                                                "EnviousWispr notifications are allowed.",
                                                Modifier.padding(top = 4.dp),
                                                color = muted,
                                                fontSize = 12.sp,
                                                textAlign = TextAlign.Center,
                                            )
                                        }
                                        if (model.downloadMessage.isNotEmpty()) Text(model.downloadMessage, Modifier.padding(top = 12.dp), color = muted)
                                    }
                                    OnboardingStage.PERMISSIONS -> {
                                        // No picture of the lips here: the founder's phone pass (2026-09-14) called the mock's
                                        // fake text box on a permissions page terrible. The lips are introduced where they are
                                        // real, beside the practice box.
                                        PermissionRow("Microphone", "To hear your voice for transcription.", SetupPermission.MICROPHONE, readiness.microphoneGranted, surface, muted, accent, green) {
                                            model.clearPendingAccessibilityReturn()
                                            model.permissionReport.ask(SetupPermission.MICROPHONE)
                                            onRequestMicrophone()
                                        }
                                        PermissionRow("Accessibility", accessibilityRowCopy(autoPaste), SetupPermission.ACCESSIBILITY, autoPaste == AutoPasteAvailability.LIVE, surface, muted, accent, green, actionLabel = accessibilityRowActionLabel(autoPaste)) {
                                            model.permissionReport.ask(SetupPermission.ACCESSIBILITY)
                                            model.markAccessibilityAsked()
                                            onOpenAccessibility()
                                        }
                                        PermissionRow("Notifications", if (wide) "Optional. Recording controls in your notification panel." else "Recording controls in your notification panel.", SetupPermission.NOTIFICATIONS, readiness.notificationsGranted, surface, muted, accent, green) {
                                            model.clearPendingAccessibilityReturn()
                                            model.permissionReport.ask(SetupPermission.NOTIFICATIONS)
                                            onRequestNotifications()
                                        }
                                        if (model.accessibilityReassuranceShown && autoPaste == AutoPasteAvailability.NOT_PERMITTED) {
                                            Surface(color = surface, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) {
                                                Text(ACCESSIBILITY_REASSURANCE_COPY, Modifier.padding(14.dp), color = muted, fontSize = 12.sp, lineHeight = 18.sp)
                                            }
                                        }
                                        if (!wide && !readiness.notificationsGranted) Text("Notifications are optional. You can enable them later.", Modifier.padding(top = 14.dp), color = muted, fontSize = 12.sp, textAlign = TextAlign.Center)
                                    }
                                    OnboardingStage.PRACTICE -> {
                                        OutlinedTextField(value = model.draft, onValueChange = model::editDraft,
                                            modifier = Modifier.fillMaxWidth().heightIn(min = 150.dp).focusRequester(practiceBox).testTag(OnboardingViewModel.PRACTICE_FIELD_ID),
                                            placeholder = { Text("Your words will appear here.") }, shape = RoundedCornerShape(15.dp),
                                            colors = OutlinedTextFieldDefaults.colors(focusedContainerColor = surface, unfocusedContainerColor = surface))
                                        if (practiceLanded) Text("In any app, the bubble appears when a text box is active, just above the keyboard at the edge you chose.",
                                            Modifier.padding(top = 14.dp), color = muted, fontSize = 12.sp, lineHeight = 18.sp, textAlign = TextAlign.Center)
                                        // The lips appear beside a FOCUSED box. Ask for focus once the box is on screen.
                                        LaunchedEffect(Unit) { practiceBox.requestFocus() }
                                    }
                                }
                            }
                            Column(Modifier.widthIn(max = 480.dp).fillMaxWidth().padding(top = 12.dp)) {
                                when (stage) {
                                    OnboardingStage.DEMO -> Unit
                                    OnboardingStage.WELCOME -> if (showChoice) {
                                        if (replay != null && offer != null) {
                                            val ready = selected.ready(readiness)
                                            val total = offer.models.files.sumOf { file -> file.files.sumOf { it.expectedBytes } }
                                            Text("Preview only · ${formatModelBytes(total)} on a new install. Your models won’t change.", Modifier.fillMaxWidth().padding(bottom = 8.dp),
                                                color = muted, fontSize = 12.sp, textAlign = TextAlign.Center)
                                            SetupButton(if (ready) "Continue with current models" else "Finish replay", fill) {
                                                if (ready) onStepChange(OnboardingStage.PERMISSIONS.ordinal) else onComplete()
                                            }
                                        } else SetupChoiceButton(model, offer, fill) { languageOpen = true }
                                    } else SetupButton("Get Started!", fill) { choosing = true }
                                    OnboardingStage.DOWNLOADS -> {
                                        val action = activeDownload?.action
                                        if (action != ModelUiAction.NONE && action != ModelUiAction.REMOVE) SetupButton(when (action) { ModelUiAction.PAUSE -> "Pause download"; ModelUiAction.RESUME -> "Resume download"; ModelUiAction.DOWNLOAD, ModelUiAction.RETRY, ModelUiAction.REPAIR, ModelUiAction.REMOVE, ModelUiAction.UPDATE, ModelUiAction.CANCEL, ModelUiAction.NONE, null -> "Retry download" }, fill, activeDownload != null && !model.busy) {
                                            if (action == ModelUiAction.PAUSE) model.pauseDownload(activeDescriptor, transfer?.requestId) else model.resumeDownload(activeDescriptor, transfer?.requestId)
                                        }
                                        if (transfer?.sharedPause == true) {
                                            Text("This download was paused outside setup. Resume it from its notification or in Settings.", color = muted, fontSize = 13.sp)
                                            TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Set up later", color = accent) }
                                        }
                                        if (activeDownload?.offersMobileData == true) {
                                            TextButton(onClick = model::useMobileData, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Use mobile data", color = accent, fontSize = 12.sp) }
                                        }
                                    }
                                    OnboardingStage.PERMISSIONS -> {
                                        val ready = permissionsReady
                                        SetupButton("See how it works", fill, ready) { onStepChange(OnboardingStage.DEMO.ordinal) }
                                        permissionsRemainingHint(readiness, autoPaste)?.let { hint ->
                                            Text(hint, Modifier.padding(top = 10.dp).align(Alignment.CenterHorizontally), color = muted, fontSize = 12.sp, textAlign = TextAlign.Center)
                                        }
                                        TextButton(onClick = { leavePermissions(SetupExit.LATER); onDismiss() }, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Set up later", color = accent, fontSize = 12.sp) }
                                    }
                                    OnboardingStage.PRACTICE -> {
                                        val settled = !model.practicing
                                        val finishReady = model.practiceComplete && settled
                                        val actions = remember { BringIntoViewRequester() }
                                        if (wholePageScroll && finishReady) {
                                            // Reveal the actions after success. Starting Hold replaces the instructions
                                            // above the field, so return to them instead of keeping the old scroll.
                                            LaunchedEffect(this@BoxWithConstraints.maxHeight, model.lesson, practiceLanded) {
                                                withFrameNanos { }
                                                if (model.lesson == PracticeLesson.HOLD && !practiceLanded) {
                                                    pageScroll.scrollTo(0)
                                                } else {
                                                    actions.bringIntoView()
                                                }
                                            }
                                        }
                                        Column(Modifier.fillMaxWidth().bringIntoViewRequester(actions)) {
                                            if (finishReady && model.lesson == PracticeLesson.TAP) {
                                                OutlinedButton(onClick = model::startHoldLesson, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp), shape = RoundedCornerShape(14.dp), contentPadding = PaddingValues(vertical = 14.dp)) {
                                                    Text("Try press and hold", color = accent, fontWeight = FontWeight.Bold)
                                                }
                                            }
                                            SetupButton("Finish setup", fill, finishReady, onComplete)
                                        }
                                        if (!model.practiceComplete) {
                                            TextButton(onClick = onComplete, enabled = settled, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Skip practice", color = accent, fontSize = 12.sp) }
                                        }
                                        // The lips sit just above the keyboard at the screen's edge; keep the buttons clear of them.
                                        Spacer(Modifier.height(60.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SetupHeading(title: String, subtitle: String, muted: Color) {
    Text(title, fontSize = 26.sp, lineHeight = 33.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
    Text(subtitle, Modifier.padding(top = 12.dp, bottom = 24.dp), fontSize = 13.sp, lineHeight = 21.sp, color = muted, textAlign = TextAlign.Center)
}

@Composable
internal fun SetupButton(text: String, fill: Color, enabled: Boolean = true, action: () -> Unit) {
    Button(onClick = action, enabled = enabled, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), contentPadding = PaddingValues(vertical = 16.dp), colors = ButtonDefaults.buttonColors(containerColor = fill, contentColor = Color.White)) { Text(text, fontWeight = FontWeight.Bold) }
}

@Composable
private fun PermissionRow(
    title: String,
    description: String,
    kind: SetupPermission,
    granted: Boolean,
    surface: Color,
    muted: Color,
    accent: Color,
    green: Color,
    actionLabel: String = "Grant",
    action: () -> Unit,
) {
    Surface(color = surface, shape = RoundedCornerShape(15.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
        Row(Modifier.padding(13.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OnboardingPermissionIcon(kind, if (granted) green else accent)
            Column(Modifier.weight(1f)) { Text(title, fontWeight = FontWeight.Bold, fontSize = 14.sp); Text(description, color = muted, fontSize = 11.sp, lineHeight = 16.sp) }
            if (granted) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(Modifier.size(17.dp).background(green, androidx.compose.foundation.shape.CircleShape), contentAlignment = Alignment.Center) { androidx.compose.foundation.Canvas(Modifier.size(12.dp)) {
                    val path = androidx.compose.ui.graphics.Path().apply { moveTo(size.width * .12f, size.height * .52f); lineTo(size.width * .4f, size.height * .8f); lineTo(size.width * .9f, size.height * .2f) }
                    drawPath(path, surface, style = androidx.compose.ui.graphics.drawscope.Stroke(size.width * .13f, cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
                } }
                Text("Granted", color = green, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            else FilledTonalButton(onClick = action, modifier = Modifier.semantics { contentDescription = "$actionLabel $title" }, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp), shape = RoundedCornerShape(10.dp)) { Text(actionLabel, fontSize = 12.sp) }
        }
    }
}

/** The setup screen's accessibility row: what to do next, per auto-paste state. */
internal fun accessibilityRowCopy(autoPaste: AutoPasteAvailability): String = when (autoPaste) {
    AutoPasteAvailability.PERMITTED_NOT_RUNNING -> "Access is on. Waiting for the service to connect."
    AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY -> AUTO_PASTE_SWITCHED_OFF_ROW
    AutoPasteAvailability.NOT_PERMITTED,
    AutoPasteAvailability.LIVE,
    -> ACCESSIBILITY_CARD_COPY
}

internal fun onboardingDemoPalette(dark: Boolean): DemoPalette = DemoPalette(
    background = if (dark) Color(0xFF251F37) else Color.White,
    surface = if (dark) Color(0xFF201B2C) else Color(0xFFF0ECF8),
    foreground = if (dark) Color(0xFFE8E4F1) else Color(0xFF160F22),
    muted = if (dark) Color(0xFFAAA2BF) else Color(0xFF645675),
    accent = if (dark) Color(0xFFA78BFA) else Color(0xFF7544CE),
    border = if (dark) Color(0xFF463957) else Color(0xFFE7DFF2),
)
