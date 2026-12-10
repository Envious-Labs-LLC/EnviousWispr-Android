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

# Keep AIDL Binder interfaces, Stubs, Proxies, and Parcelables within com.envi.wispr so separately
# installed instrumentation/test APKs can bind across R8-minified updates without NoSuchMethodError.
-keep interface com.envi.wispr.** extends android.os.IInterface { *; }
-keep class com.envi.wispr.** implements android.os.IInterface { *; }
-keep class com.envi.wispr.** implements android.os.Parcelable { *; }

# Preserve retained Throwable class names: SentrySchema.THROWABLE_NAME requires
# Throwable.javaClass.simpleName to end with Exception, Error, or Throwable.
-keepnames class * extends java.lang.Throwable
