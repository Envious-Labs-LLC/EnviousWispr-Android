package com.envi.wispr.dictionary

import android.app.ActivityManager
import android.content.Context

/**
 * #574 B3 memory admission for the later-use checkers: never on low-RAM devices or while the system reports low memory,
 * and only with the route's measured headroom above the system's low-memory threshold. When admission fails the take runs
 * without warm-up and starts no checker load.
 *
 * Budgets from the B3 receipt (2026-12-01, Pixel 8 and Galaxy S26, ASR and polish resident, checker warm, 10 takes each,
 * no low-memory kill): `:dictionary` PSS peaked at 681 MiB with the S1 checker and 960 MiB with the EG-1 Micro checker
 * (whose private cache build loads the same base). Each budget is that peak plus 25% (review r12 #2).
 */
internal object DictionaryMemoryAdmission {
    private const val MIB = 1_024L * 1_024L
    internal const val S1_HEADROOM_BYTES = 852L * MIB
    internal const val MICRO_HEADROOM_BYTES = 1_200L * MIB

    fun headroomFor(route: String): Long = if (route == ROUTE_MICRO) MICRO_HEADROOM_BYTES else S1_HEADROOM_BYTES

    fun allowsWarmup(context: Context, route: String): Boolean {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return false
        if (manager.isLowRamDevice) return false
        val info = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        return !info.lowMemory && info.availMem - info.threshold >= headroomFor(route)
    }
}
