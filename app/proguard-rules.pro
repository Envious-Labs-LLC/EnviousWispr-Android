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

# Preserve retained Throwable class names: SentrySchema.THROWABLE_NAME requires
# Throwable.javaClass.simpleName to end with Exception, Error, or Throwable.
-keepnames class * extends java.lang.Throwable
