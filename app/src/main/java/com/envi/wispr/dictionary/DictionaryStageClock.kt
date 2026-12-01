package com.envi.wispr.dictionary

import android.os.Process
import android.os.SystemClock
import com.envi.wispr.BuildConfig
import com.envi.wispr.debug.DebugLogger

/**
 * #574 Phase A cold-start receipt: one logcat line per later-use stage on the shared boot-time clock
 * (elapsedRealtimeNanos is the same across the app's processes). Qualification builds only; carries no user text.
 */
internal object DictionaryStageClock {
    private const val TAG = "DictionaryStage"

    fun mark(stage: String, detail: String = "") {
        if (!BuildConfig.DICTIONARY_QUALIFICATION) return
        DebugLogger.log(TAG, "stage=$stage t_ns=${SystemClock.elapsedRealtimeNanos()} pid=${Process.myPid()}" +
            if (detail.isEmpty()) "" else " $detail")
    }
}
