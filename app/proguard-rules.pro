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

# Preserve source file names (with .kt/.java extensions) and line numbers for Sentry.
# Do NOT set -renamesourcefileattribute: SentrySchema.FILE_NAME requires original extensions.
-keepattributes SourceFile,LineNumberTable

# Preserve retained Throwable class names: SentrySchema.THROWABLE_NAME requires
# Throwable.javaClass.simpleName to end with Exception, Error, or Throwable.
-keepnames class * extends java.lang.Throwable
