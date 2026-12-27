package com.envi.wispr.ui

import com.envi.wispr.audio.InputDevicePick
import com.envi.wispr.history.TranscriptEntity
import com.envi.wispr.paste.BubbleLook
import com.envi.wispr.polish.S1ControlSettings
import com.envi.wispr.processing.ProcessingPreference
import com.envi.wispr.processing.ProcessingBackend
import com.envi.wispr.providers.PolishMode
import com.envi.wispr.providers.Provider
import com.envi.wispr.providers.SelfHostedProtocol
import com.envi.wispr.vocabulary.ContactsImportPlan
import com.envi.wispr.vocabulary.CustomTerm
import com.envi.wispr.vocabulary.CustomTermRecord
import com.envi.wispr.vocabulary.ImportPreview

/**
 * Everything the shell can ask the activity and the view model to do (#190): callbacks arranged in
 * groups named after the CAPABILITY that owns the action, so a screen that shares a capability reads
 * the same group. The activity builds one instance inside `remember(viewModel)`, so the object and every
 * lambda in it keep their identity across recompositions; the lambda types are exactly what the screens
 * took before the groups existed.
 *
 * Plain classes, not data classes: identity is what `remember` gives, and value equality over lambdas buys
 * nothing.
 */
internal class AppActions(
    val shell: ShellActions,
    val permissions: PermissionActions,
    val onboarding: OnboardingActions,
    val history: HistoryActions,
    val dictionary: DictionaryActions,
    val transcription: TranscriptionActions,
    val polish: PolishActions,
    val microphone: MicrophoneActions,
    val clipboard: ClipboardActions,
    val appearance: AppearanceActions,
    val sounds: SoundsActions,
)

/** The two actions the shell itself fires: the top-bar microphone and the readiness refresh. */
internal class ShellActions(
    val onStartDictation: () -> Unit,
    val onRefreshReadiness: () -> Unit,
    /** The tab whose model card shows, or null for none (#255); `ModelWorkViewModel.show`. */
    val onShowModels: (AppDestination?) -> Unit,
    val onMarkWhatsNewSeen: () -> Unit = {},
    /** What's New's Rate button tapped (#611); `opened` is whether the Play listing was handed off. */
    val onRatedOnPlay: (opened: Boolean) -> Unit = {},
    /** One-shot allowlisted settings route from an internal notification (#656). */
    val pendingRoute: kotlinx.coroutines.flow.StateFlow<SettingsRouteRequest?> = kotlinx.coroutines.flow.MutableStateFlow(null),
    val onConsumeRoute: (Long) -> Unit = {},
)

/** Launching a system permission or settings screen; read by onboarding, the Microphone page and the Permissions page. */
internal class PermissionActions(
    val onRequestMicrophone: () -> Unit,
    val onRequestNotifications: () -> Unit,
    val onOpenAccessibility: () -> Unit,
    /** Our App info page, where battery use is set (#622). */
    val onOpenAppInfo: () -> Unit,
    val onOpenOnboardingAccessibility: () -> Unit = onOpenAccessibility,
)

/** Onboarding progress; read by onboarding and by the Permissions page's continue-setup control. */
internal class OnboardingActions(
    val onStep: (Int) -> Unit,
    /** The step the setup screen moved to without a tap (#563). */
    val onAdvance: (from: Int, to: Int) -> Unit,
    val onDismiss: () -> Unit,
    val onResume: () -> Unit,
    val onComplete: () -> Unit,
)

internal class HistoryActions(
    val onSearchChange: (String) -> Unit,
    val onKeep: (TranscriptEntity) -> Unit,
    val onDelete: (TranscriptEntity) -> Unit,
    val onDeleteAll: () -> Unit,
    val onOpen: () -> Unit = {},
) {
    constructor(onSearchChange: (String) -> Unit, onKeep: (TranscriptEntity) -> Unit,
        onDelete: (TranscriptEntity) -> Unit, onDeleteAll: () -> Unit) :
        this(onSearchChange, onKeep, onDelete, onDeleteAll, {})
}

internal class DictionaryActions(
    val onSearchChange: (String) -> Unit,
    val onAdd: (CustomTerm) -> Unit,
    val onEdit: (CustomTermRecord, CustomTerm) -> Unit,
    /** Deletes one row or a selection from the one list (learned words included), by DictionaryListEntry.key. */
    val onDelete: (Set<String>) -> Unit,
    val onImport: (String) -> Unit,
    val onSetLearningEnabled: (Boolean) -> Unit = {},
    val onRemoveLearningFiles: (() -> Unit)? = null,
    val onDownloadLearningBase: (() -> Unit)? = null,
    val onConfirmLearningRoute: (() -> Unit)? = null,
    val onRetryLearning: (() -> Unit)? = null,
    val onLearningRemovalSettled: (() -> Unit)? = null,
    /** Saves a learned word as the user's own: its row key, the learned forms the editor showed, the edited word. */
    val onEditLearned: (String, List<String>, CustomTerm) -> Unit = { _, _, _ -> },
    val onForgetDismissed: () -> Unit = {},
    val onAllowLearnedAgain: (com.envi.wispr.vocabulary.BlockedLearnedFix) -> Unit = {},
    val onClearLearningMemoryResult: () -> Unit = {},
    val onPreviewContacts: suspend () -> ContactsImportPlan = { ContactsImportPlan.EMPTY },
    val onApplyContacts: (ContactsImportPlan) -> Unit = {},
)

internal class TranscriptionActions(
    val onSpeechEngineChanged: (com.envi.wispr.asr.SpeechEngine) -> Unit = {},
    val onFillerRemovalChanged: (Boolean) -> Unit,
    val onEmojiFormatterChanged: (Boolean) -> Unit,
    val onSpokenPunctuationChanged: (Boolean) -> Unit,
    val onEnglishSpellingChanged: (com.envi.wispr.cleanup.EnglishSpelling) -> Unit,
    val onAutoStopOnSilenceChanged: (Boolean) -> Unit,
    val onSilencePauseSecondsChanged: (Float) -> Unit,
    val onMemorySaverChanged: (Boolean) -> Unit = {},
    val onSpeechModelUnloadChanged: (com.envi.wispr.settings.SpeechModelUnload) -> Unit = {},
    val onCasualModeChanged: (Boolean) -> Unit = {},
)

internal class PolishActions(
    val onSetMode: (PolishMode) -> Int,
    val onSetLocalModel: (com.envi.wispr.polish.LocalPolishModel) -> Int = { 0 },
    val onSetS1Control: (S1ControlSettings) -> Int,
    val onSetProcessing: (ProcessingPreference) -> Int = { 0 },
    val onCheckProcessing: (ProcessingBackend) -> Unit = {},
    val onCancelProcessingChecks: () -> Unit = {},
    val onSaveProviderSettings: (Provider, String, String?, String?, SelfHostedProtocol, Int?) -> Int,
    val onClearProvider: (Provider) -> Int,
    val onCheckKey: (Provider, String?) -> Int,
    val onKeyDraftChanged: (Provider) -> Unit,
    val onLoadCachedModels: (Provider) -> Unit,
)

internal class MicrophoneActions(
    val onInputDevicePickChanged: (InputDevicePick) -> Unit,
    val onKeepEarbudsReadyChanged: (Boolean) -> Unit,
)

internal class ClipboardActions(
    val onAutoCopyChanged: (Boolean) -> Unit,
    val onRestoreClipboardChanged: (Boolean) -> Unit,
    val onSmartInsertionChanged: (Boolean) -> Unit,
)

internal class AppearanceActions(
    val onThemeModeChanged: (com.envi.wispr.settings.ThemeMode) -> Unit,
    val onDynamicColorChanged: (Boolean) -> Unit,
    val onBubbleLookChanged: (BubbleLook) -> Unit,
    val onBubbleShowOnPasswordsChanged: (Boolean) -> Unit,
    val onBubbleHideIn: (String) -> Unit,
    val onBubbleShowIn: (String) -> Unit,
    val onLoadBubblePickableApps: () -> Unit,
)

internal class SoundsActions(
    val onRecordingSoundsChanged: (Boolean) -> Unit,
    val onRecordingSoundPairingChanged: (com.envi.wispr.audio.RecordingSoundPairing) -> Unit,
    val onRecordingSoundVolumeChanged: (com.envi.wispr.audio.RecordingSoundVolume) -> Unit,
    val onRecordingVibrationChanged: (Boolean) -> Unit,
)
