package com.envi.wispr.polish

/**
 * Silences GenieX's native logging after `libnpu_jni.so` loads and before SDK init: replaces
 * `libgeniex.so`'s log callback with a no-op and restores `stdout`/`stderr` (FDs 1 and 2) to
 * `/dev/null` so `libnpu_jni.so` `JNI_OnLoad` cannot redirect native `printf` output to logcat.
 */
internal object S1NativeLog {
    init {
        System.loadLibrary("enviouswispr-geniex-log")
    }

    external fun installContentFreeLogger(): Int
}
