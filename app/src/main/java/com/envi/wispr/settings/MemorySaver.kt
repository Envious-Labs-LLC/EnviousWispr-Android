package com.envi.wispr.settings

import android.app.ActivityManager
import android.content.Context

/**
 * "Memory saver" (#639): may the speech model and on-phone AI Polish be loaded together during a take? Off is fast:
 * polish loads while the user speaks. On is one heavy model at a time (#621): speech lets go before polish loads, so the
 * load falls inside the user's wait. "Unload model after" ([SpeechModelUnload]) answers only what stays loaded when idle.
 *
 * Founder 2026-12-15: fast by default on phones of 8 GB and up, the switch for everyone. Google Play judges an app's
 * memory by the phone's total memory from 2027-02-15.
 */
internal object MemorySaver {
    /** Between what 6 GB and 8 GB phones report, and Google Play's own line between those tiers. */
    const val FAST_FROM_TOTAL_BYTES = 6_800L * 1_024 * 1_024

    /**
     * The user's own [choice] always wins. With none, someone who keeps the speech model loaded ([SpeechModelUnload.NEVER])
     * already asked for speed; otherwise the phone's size decides, and an unreadable size is on.
     */
    fun isOn(choice: Boolean?, unload: SpeechModelUnload, totalMemoryBytes: Long?): Boolean = when {
        choice != null -> choice
        unload == SpeechModelUnload.NEVER -> false
        else -> totalMemoryBytes == null || totalMemoryBytes < FAST_FROM_TOTAL_BYTES
    }

    /** `MemoryInfo.totalMem`, or null when Android does not answer. */
    fun totalMemoryBytes(context: Context): Long? = runCatching {
        val manager = context.getSystemService(ActivityManager::class.java)
        ActivityManager.MemoryInfo().also(manager::getMemoryInfo).totalMem
    }.getOrNull()
}

/** Whether Memory saver is on for these settings on a phone with [totalMemoryBytes]. */
internal fun AppPreferencesState.memorySaverOn(totalMemoryBytes: Long?): Boolean =
    MemorySaver.isOn(memorySaverChoice, speechModelUnload, totalMemoryBytes)
