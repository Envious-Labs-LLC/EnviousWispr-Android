# Qualification-only rules (loaded ONLY when -PrecoveryQualification=true; never shipped to Play):
# Keep app internals called across APK boundaries by recoveryQualification and Room/model tests.
-keep class com.envi.wispr.** { *; }
-keep interface com.envi.wispr.** { *; }
-keep enum com.envi.wispr.** { *; }
