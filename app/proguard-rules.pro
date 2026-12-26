# Keep ONNX Runtime JNI classes used via FindClass/GetMethodID from libonnxruntime4j_jni.so.
# onnxruntime-android:1.30.0 consumer rules only retain its internal telemetry classes.
-keep class ai.onnxruntime.** { *; }

# Keep Qualcomm GenieX SDK classes used across libnpu_jni.so and native plugins.
# geniex-android:0.4.0 ships no consumer ProGuard rules.
-keep class com.geniex.sdk.** { *; }

# Keep exact JNI holder class names and native method signatures for first-party .so libraries
# so R8 cannot rename or merge companion objects (e.g., CpuFeatures$Companion).
-keep class com.envi.wispr.dictionary.DictionaryTokenizer {
    native <methods>;
}
-keep class com.envi.wispr.polish.S1NativeLog {
    native <methods>;
}
-keep class com.envi.wispr.polish.CpuFeatures$Companion {
    native <methods>;
}
-keep class com.envi.wispr.polish.OpenClProbe {
    native <methods>;
}
-keep class com.envi.wispr.llama.S1Native {
    native <methods>;
}
-keep class com.envi.wispr.mnn.MnnNative {
    native <methods>;
}

# Preserve LineNumberTable in DEX and original source file metadata in mapping.txt for Sentry retracing.
# R8 emits "SourceFile" in obfuscated DEX; do NOT set -renamesourcefileattribute so mapping.txt keeps
# each class's real .kt/.java filename (# {"id":"sourceFile","fileName":"..."}).
-keepattributes SourceFile,LineNumberTable

# Keep com.envi.wispr.* package names so DebugLogger.location() identifies our own call sites
# instead of falling back to Android framework frames (class and method names remain obfuscated).
-keeppackagenames com.envi.wispr.**

# Keep AIDL Binder interfaces, Stubs, Proxies, and Parcelables + their value/enum payload types
# within com.envi.wispr so separately installed instrumentation/test APKs bind without NoSuchMethodError.
-keep interface com.envi.wispr.** extends android.os.IInterface { *; }
-keep class com.envi.wispr.** implements android.os.IInterface { *; }
-keep class com.envi.wispr.** implements android.os.Parcelable { *; }
-keep class com.envi.wispr.audio.AudioCaptureService { *; }
-keep class com.envi.wispr.audio.AudioCaptureService$Companion { *; }
-keep class com.envi.wispr.audio.CaptureFiles { *; }
-keep class com.envi.wispr.asr.AsrService { *; }
-keep class com.envi.wispr.asr.AsrService$Companion { *; }
-keep class com.envi.wispr.asr.AsrFailureReason { *; }
-keep class com.envi.wispr.asr.AsrFailureReason$* { *; }
-keep class com.envi.wispr.polish.PolishService { *; }
-keep class com.envi.wispr.polish.PolishService$Companion { *; }
-keep class com.envi.wispr.vad.SilenceVadService { *; }
-keep class com.envi.wispr.vad.SilenceVadService$Companion { *; }
-keep class com.envi.wispr.paste.PasteAccessibilityService { *; }
-keep class com.envi.wispr.paste.PasteAccessibilityService$Companion { *; }
-keep class com.envi.wispr.ui.PipelineBindings { *; }
-keep class com.envi.wispr.ui.PipelineBindings$Companion { *; }
-keep interface com.envi.wispr.ui.SpeechLink { *; }
-keep interface com.envi.wispr.ui.SpeechListener { *; }
-keep interface com.envi.wispr.ui.PolishLink { *; }
-keep interface com.envi.wispr.ui.PolishListener { *; }
-keep class com.envi.wispr.debug.DebugLogger { *; }
-keep class com.envi.wispr.polish.PolishPolicy$* { *; }
-keep class com.envi.wispr.polish.PolishOutcome$* { *; }
-keep class com.envi.wispr.polish.CleanupRequestOptions$* { *; }
-keep class com.envi.wispr.polish.PolishReason { *; }
-keep class com.envi.wispr.polish.PolishReason$* { *; }
-keep class com.envi.wispr.polish.S1ControlSettings { *; }
-keep class com.envi.wispr.polish.S1ControlSettings$* { *; }
-keep class com.envi.wispr.polish.S1Styling { *; }
-keep class com.envi.wispr.polish.S1Styling$* { *; }
-keep class com.envi.wispr.polish.S1Structure { *; }
-keep class com.envi.wispr.polish.S1Structure$* { *; }
-keep class com.envi.wispr.polish.S1Context { *; }
-keep class com.envi.wispr.polish.S1Context$* { *; }
-keep class com.envi.wispr.polish.LocalPolishModel { *; }
-keep class com.envi.wispr.polish.LocalPolishModel$* { *; }
-keep class com.envi.wispr.polish.S1RuntimeKind { *; }
-keep class com.envi.wispr.polish.S1RuntimeKind$* { *; }
-keep class com.envi.wispr.models.ModelDescriptor { *; }
-keep class com.envi.wispr.models.ModelDescriptor$* { *; }
-keep class kotlin.jvm.internal.DefaultConstructorMarker
-keep interface kotlin.enums.EnumEntries
-keep interface kotlin.jvm.functions.Function0 { *; }
-keep interface kotlin.jvm.functions.Function1 { *; }
-keep class com.envi.wispr.polish.LocalPolishDiagnostics { *; }
-keep class com.envi.wispr.polish.LocalPolishDiagnostics$* { *; }
-keep class com.envi.wispr.polish.S1LoadTiming { *; }
-keep class com.envi.wispr.processing.ProcessingPreference { *; }
-keep class com.envi.wispr.processing.ProcessingPreference$* { *; }
-keep class com.envi.wispr.processing.ProcessingQualification { *; }
-keep class com.envi.wispr.processing.ProcessingQualification$* { *; }
-keep class com.envi.wispr.processing.ProcessingBackend { *; }
-keep class com.envi.wispr.processing.ProcessingBackend$* { *; }
-keep class com.envi.wispr.processing.BackendOrder { *; }
-keep class com.envi.wispr.processing.BackendOrder$* { *; }
-keep class com.envi.wispr.processing.ProcessingUsage { *; }
-keep class com.envi.wispr.processing.ProcessingUsage$* { *; }
-keep class com.envi.wispr.processing.ProcessingCheckResult$* { *; }
-keep class com.envi.wispr.processing.ProcessingCheckStatus { *; }
-keep class com.envi.wispr.processing.ProcessingEvidenceStamp { *; }
-keep class com.envi.wispr.processing.ProcessingEvidenceStamp$* { *; }
-keep class com.envi.wispr.processing.ProcessingObservation { *; }
-keep class com.envi.wispr.processing.ProcessingObservation$* { *; }
-keep class com.envi.wispr.providers.Provider { *; }
-keep class com.envi.wispr.providers.SelfHostedProtocol { *; }
-keep class com.envi.wispr.cleanup.CleanupOptions { *; }
-keep class com.envi.wispr.cleanup.EnglishSpelling { *; }
-keep class com.envi.wispr.cleanup.EnglishSpelling$* { *; }

# Keep release-facing com.envi.wispr APIs invoked directly by the separately installed
# androidTest APK (architecture-rules.md: aidl-is-append-only / installed test pairing).
-keep class com.envi.wispr.about.PlayReviewPromptKt { *; }
-keep class com.envi.wispr.about.ReviewFlow { *; }
-keep class com.envi.wispr.about.ReviewGateway { *; }
-keep class com.envi.wispr.asr.AsrCancellation { *; }
-keep class com.envi.wispr.asr.AsrCleanupFailure { *; }
-keep class com.envi.wispr.asr.AsrNativeResourcesKt { *; }
-keep class com.envi.wispr.asr.AsrObserver { *; }
-keep class com.envi.wispr.asr.AsrObserver$* { *; }
-keep class com.envi.wispr.asr.DecoderState { *; }
-keep class com.envi.wispr.asr.Encoded { *; }
-keep class com.envi.wispr.asr.SpeechModelKeepAlive { *; }
-keep class com.envi.wispr.asr.SpeechModelKeepAlive$* { *; }
-keep class com.envi.wispr.asr.Step { *; }
-keep class com.envi.wispr.asr.TdtModel { *; }
-keep class com.envi.wispr.asr.TdtModel$* { *; }
-keep class com.envi.wispr.asr.TdtRecipe { *; }
-keep class com.envi.wispr.asr.TdtRecipe$* { *; }
-keep class com.envi.wispr.asr.TdtRunner { *; }
-keep class com.envi.wispr.asr.TdtRunner$* { *; }
-keep class com.envi.wispr.audio.PcmAudio { *; }
-keep class com.envi.wispr.audio.RecordingSoundMoment { *; }
-keep class com.envi.wispr.audio.RecordingSoundOutput { *; }
-keep class com.envi.wispr.audio.RecordingSoundPairing { *; }
-keep class com.envi.wispr.audio.RecordingSoundVolume { *; }
-keep class com.envi.wispr.audio.RecordingSoundVolume$* { *; }
-keep class com.envi.wispr.cleanup.CleanupLanguage { *; }
-keep class com.envi.wispr.cleanup.CleanupLanguage$* { *; }
-keep class com.envi.wispr.feedback.FeedbackController { *; }
-keep class com.envi.wispr.feedback.FeedbackController$* { *; }
-keep class com.envi.wispr.feedback.FeedbackDiagnosticsKt { *; }
-keep class com.envi.wispr.feedback.FeedbackDraft { *; }
-keep class com.envi.wispr.feedback.FeedbackFormState { *; }
-keep class com.envi.wispr.feedback.FeedbackPhase { *; }
-keep class com.envi.wispr.feedback.FeedbackValidation { *; }
-keep class com.envi.wispr.feedback.FeedbackValidation$* { *; }
-keep class com.envi.wispr.history.EnviousWisprDatabase { *; }
-keep class com.envi.wispr.history.EnviousWisprDatabase$* { *; }
-keep class com.envi.wispr.history.HistoryRow { *; }
-keep class com.envi.wispr.history.RecoveredWordsRecord { *; }
-keep class com.envi.wispr.history.RecoverySaveOutcome { *; }
-keep class com.envi.wispr.history.RecoverySaveOutcome$* { *; }
-keep class com.envi.wispr.history.RecoveryWriteFailure { *; }
-keep class com.envi.wispr.history.TranscriptDao { *; }
-keep class com.envi.wispr.history.TranscriptDao$* { *; }
-keep class com.envi.wispr.history.TranscriptEntity { *; }
-keep class com.envi.wispr.history.TranscriptRepository { *; }
-keep class com.envi.wispr.history.TranscriptRepository$* { *; }
-keep class com.envi.wispr.insertion.ClipboardInsertionPolicy { *; }
-keep class com.envi.wispr.insertion.WordsKept { *; }
-keepclassmembers class com.envi.wispr.llama.S1Native { public static final com.envi.wispr.llama.S1Native INSTANCE; }
-keep class com.envi.wispr.models.DownloadControl { *; }
-keep class com.envi.wispr.models.DownloadState { *; }
-keep class com.envi.wispr.models.DownloadStatus { *; }
-keep class com.envi.wispr.models.ModelBootstrapApplication { *; }
-keep class com.envi.wispr.models.ModelBootstrapApplication$* { *; }
-keep class com.envi.wispr.models.ModelDeliveryControlStore { *; }
-keep class com.envi.wispr.models.ModelDeliveryStore { *; }
-keep class com.envi.wispr.models.ModelDeliveryWorker { *; }
-keep class com.envi.wispr.models.ModelDeliveryWorker$* { *; }
-keep class com.envi.wispr.models.ModelDownloadPolicy { *; }
-keep class com.envi.wispr.models.ModelFile { *; }
-keep class com.envi.wispr.models.ModelHealth { *; }
-keep class com.envi.wispr.models.ModelManifest { *; }
-keep class com.envi.wispr.models.ModelStorage { *; }
-keep class com.envi.wispr.models.ModelSwapGate { *; }
-keep class com.envi.wispr.models.ModelSwapGate$* { *; }
-keep class com.envi.wispr.models.ModelTransport { *; }
-keep class com.envi.wispr.models.ModelTree { *; }
-keep class com.envi.wispr.models.ModelUiAction { *; }
-keep class com.envi.wispr.models.ModelUiState { *; }
-keep class com.envi.wispr.models.TransportResponse { *; }
-keep class com.envi.wispr.paste.AccessibilityPermissionCheck { *; }
-keep class com.envi.wispr.paste.AutoPasteAvailability { *; }
-keep class com.envi.wispr.paste.BubbleLook { *; }
-keep class com.envi.wispr.paste.BubbleLook$* { *; }
-keep class com.envi.wispr.paste.ClipboardFingerprint { *; }
-keep class com.envi.wispr.paste.ClipboardFingerprint$* { *; }
-keep class com.envi.wispr.paste.ClipboardFingerprintKt { *; }
-keep class com.envi.wispr.paste.DictationTargetPin { *; }
-keep class com.envi.wispr.paste.FieldTraits { *; }
-keep class com.envi.wispr.paste.InsertionHandoff { *; }
-keep class com.envi.wispr.paste.LatePin { *; }
-keep class com.envi.wispr.polish.EGOneNamedLanguagePromptBuilder { *; }
-keep class com.envi.wispr.polish.PolishFailure { *; }
-keep class com.envi.wispr.polish.S1ModelSelection { *; }
-keep class com.envi.wispr.polish.S1ModelSelector { *; }
-keep class com.envi.wispr.polish.S1PromptBuilder { *; }
-keep class com.envi.wispr.providers.AndroidKeystoreSecretStore { *; }
-keep class com.envi.wispr.providers.DiscoveredModel { *; }
-keep class com.envi.wispr.providers.ModelAccess { *; }
-keep class com.envi.wispr.providers.ModelListCache { *; }
-keep class com.envi.wispr.providers.ModelListCache$* { *; }
-keep class com.envi.wispr.providers.PolicyRead { *; }
-keep class com.envi.wispr.providers.PolishMode { *; }
-keep class com.envi.wispr.providers.ProcessingDetails { *; }
-keep class com.envi.wispr.providers.ProviderConfigurationRepository { *; }
-keep class com.envi.wispr.providers.ProviderDiscovery { *; }
-keep class com.envi.wispr.providers.ProviderDiscovery$* { *; }
-keep class com.envi.wispr.providers.ProviderKeyCheck { *; }
-keep class com.envi.wispr.providers.ProviderKeyCheck$* { *; }
-keep class com.envi.wispr.providers.ProviderKeyChecker { *; }
-keep class com.envi.wispr.providers.ProviderKeyRefusedException { *; }
-keep class com.envi.wispr.providers.ProviderModelDiscoverer { *; }
-keep class com.envi.wispr.providers.ProviderPolishRequest { *; }
-keep class com.envi.wispr.providers.SecretStore { *; }
-keep class com.envi.wispr.providers.SelectedProviderConfiguration { *; }
-keep class com.envi.wispr.providers.ui.ProviderDiscoveryUiState { *; }
-keep class com.envi.wispr.providers.ui.ProviderDiscoveryUiState$* { *; }
-keep class com.envi.wispr.providers.ui.ProviderSettingsUiState { *; }
-keep class com.envi.wispr.recovery.FrozenRecoveryContext { *; }
-keep class com.envi.wispr.recovery.FrozenRecoveryContext$* { *; }
-keep class com.envi.wispr.recovery.RecoveryAudioStore { *; }
-keep class com.envi.wispr.recovery.RecoveryAudioStore$* { *; }
-keep class com.envi.wispr.recovery.RecoveryClaimRelease { *; }
-keep class com.envi.wispr.recovery.RecoveryDisposition { *; }
-keep class com.envi.wispr.recovery.RecoveryLedger { *; }
-keep class com.envi.wispr.recovery.RecoveryRecord { *; }
-keep class com.envi.wispr.recovery.RecoveryRecordIdentity { *; }
-keep class com.envi.wispr.recovery.RecoveryRecordPhase { *; }
-keep class com.envi.wispr.recovery.RecoveryRecordRef { *; }
-keep class com.envi.wispr.recovery.RecoveryReservationClose { *; }
-keep class com.envi.wispr.recovery.RecoveryStoreFailure { *; }
-keep class com.envi.wispr.recovery.RecoveryStoreResult { *; }
-keep class com.envi.wispr.recovery.RecoveryStoreResult$* { *; }
-keep class com.envi.wispr.recovery.RecoveryStoreSnapshot { *; }
-keep class com.envi.wispr.settings.AppPreferences { *; }
-keep class com.envi.wispr.settings.AppPreferencesState { *; }
-keep class com.envi.wispr.settings.BubbleVisibilityStored { *; }
-keep class com.envi.wispr.settings.SpeechModelUnload { *; }
-keep class com.envi.wispr.settings.SpeechModelUnload$* { *; }
-keep class com.envi.wispr.settings.ThemeMode { *; }
-keep class com.envi.wispr.shortcuts.DictationNotificationController { *; }
-keep class com.envi.wispr.shortcuts.RecordingOverlayState { *; }
-keep class com.envi.wispr.shortcuts.RecordingOverlayState$* { *; }
-keep class com.envi.wispr.telemetry.InstallIdentity { *; }
-keep class com.envi.wispr.telemetry.InstallIdentity$* { *; }
-keep class com.envi.wispr.telemetry.PendingDefects { *; }
-keep class com.envi.wispr.telemetry.PendingDefects$* { *; }
-keep class com.envi.wispr.telemetry.TakeJournalDao { *; }
-keep class com.envi.wispr.telemetry.TakeJournalEntry { *; }
-keep class com.envi.wispr.telemetry.TakeStage { *; }
-keep class com.envi.wispr.ui.AndroidForegroundPlatform { *; }
-keep class com.envi.wispr.ui.AppDestination { *; }
-keep class com.envi.wispr.ui.AppNavigationKt { *; }
-keep class com.envi.wispr.ui.AppReadiness { *; }
-keep class com.envi.wispr.ui.DemoPalette { *; }
-keep class com.envi.wispr.ui.ForegroundPlatform { *; }
-keep class com.envi.wispr.ui.ForegroundPromotion { *; }
-keep class com.envi.wispr.ui.InternalVoiceLauncherActivity { *; }
-keep class com.envi.wispr.ui.InternalVoiceLauncherActivity$Companion { *; }
-keep class com.envi.wispr.ui.OnboardingDemoKt { *; }
-keep class com.envi.wispr.ui.OnboardingLipsKt { *; }
-keep class com.envi.wispr.ui.OnboardingScreenKt { *; }
-keep class com.envi.wispr.ui.OnboardingStage { *; }
-keep class com.envi.wispr.ui.OnboardingWelcomeStoryKt { *; }
-keep class com.envi.wispr.ui.PageChrome { *; }
-keep class com.envi.wispr.ui.PolishScreenKt { *; }
-keep class com.envi.wispr.ui.PolishStatusChip { *; }
-keep class com.envi.wispr.ui.PolishStatusChipKt { *; }
-keep class com.envi.wispr.ui.PolishStatusDot { *; }
-keep class com.envi.wispr.ui.PolishStatusKind { *; }
-keep class com.envi.wispr.ui.RescueOutcome { *; }
-keep class com.envi.wispr.ui.RescuedWords { *; }
-keep class com.envi.wispr.ui.SessionForegroundKt { *; }
-keep class com.envi.wispr.ui.SettingsActivity { *; }
-keep class com.envi.wispr.ui.SettingsPage { *; }
-keep class com.envi.wispr.ui.SettingsPagesKt { *; }
-keep class com.envi.wispr.ui.SettingsSearchCatalog { *; }
-keep class com.envi.wispr.ui.SettingsSearchEntry { *; }
-keep class com.envi.wispr.ui.SettingsSearchIndex { *; }
-keep class com.envi.wispr.ui.SettingsSearchResult { *; }
-keep class com.envi.wispr.ui.SettingsSearchSheetKt { *; }
-keep class com.envi.wispr.ui.SettingsSearchTarget { *; }
-keep class com.envi.wispr.ui.SettingsSearchTarget$* { *; }
-keep class com.envi.wispr.ui.VoiceInputActivity { *; }
-keep class com.envi.wispr.ui.theme.EnviousWisprThemeKt { *; }
-keep class com.envi.wispr.vocabulary.BlockedLearnedFix { *; }
-keep class com.envi.wispr.vocabulary.BuiltinVocabulary { *; }
-keep class com.envi.wispr.vocabulary.CustomTerm { *; }
-keep class com.envi.wispr.vocabulary.CustomTermImportResult { *; }
-keep class com.envi.wispr.vocabulary.CustomTermRecord { *; }
-keep class com.envi.wispr.vocabulary.CustomTermRepository { *; }
-keep class com.envi.wispr.vocabulary.ImportPreview { *; }
-keep class com.envi.wispr.vocabulary.LearnedDictionaryPair { *; }
-keep class com.envi.wispr.vocabulary.LearnedDictionaryPairDao { *; }
-keep class com.envi.wispr.vocabulary.StructuredTermRestorer { *; }
-keep class com.envi.wispr.vocabulary.StructuredTermRestorer$* { *; }
-keep class com.envi.wispr.vocabulary.VocabularyTransfer { *; }

# Keep parameter/return type names appearing in retained release-facing method signatures
# so separately installed androidTest APKs link full method descriptors cleanly.
-keepnames class androidx.compose.material3.SnackbarHostState
-keepnames class androidx.compose.runtime.Composer
-keepnames class androidx.compose.runtime.ProvidableCompositionLocal
-keepnames class kotlin.coroutines.Continuation
-keepnames class kotlin.jvm.functions.Function2
-keepnames class kotlin.jvm.functions.Function3
-keepnames class kotlin.jvm.functions.Function4
-keepnames class kotlinx.coroutines.CoroutineScope
-keepnames class kotlinx.coroutines.Deferred
-keepnames class kotlinx.coroutines.flow.Flow
-keepnames class kotlinx.coroutines.flow.StateFlow

# Preserve retained Throwable class names: SentrySchema.THROWABLE_NAME requires
# Throwable.javaClass.simpleName to end with Exception, Error, or Throwable.
-keepnames class * extends java.lang.Throwable
