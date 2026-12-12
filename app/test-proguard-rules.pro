# Instrumentation-only suppressions for releaseAndroidTest (e.g. -PrecoveryQualification=true).
# androidx.test references compile-only ErrorProne annotations absent at runtime.
-dontwarn com.google.errorprone.annotations.CanIgnoreReturnValue
-dontwarn com.google.errorprone.annotations.MustBeClosed
