package com.envi.wispr.dictionary

import android.app.ActivityManager
import android.content.Context

/**
 * #574 B3 memory admission for the later-use warm-up. Provisional until the Phase B peak receipt sets the budget:
 * never on low-RAM devices or while the system reports low memory, and only with [WARMUP_HEADROOM_BYTES] above the
 * system's low-memory threshold. When admission fails the take runs without warm-up and starts no checker load.
 */
internal object DictionaryMemoryAdmission {
    // Placeholder from Phase A snapshots (isolated S1 scoring process ~716 MiB PSS); replaced by the measured peak.
    private const val WARMUP_HEADROOM_BYTES = 1_024L * 1_024L * 1_024L

    fun allowsWarmup(context: Context): Boolean {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return false
        if (manager.isLowRamDevice) return false
        val info = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        return !info.lowMemory && info.availMem - info.threshold >= WARMUP_HEADROOM_BYTES
    }
}
