package com.envi.wispr.telemetry

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.PowerManager
import com.envi.wispr.paste.AccessibilityPermission
import com.envi.wispr.paste.AccessibilityPermissionCheck
import com.envi.wispr.paste.AccessibilityShortcut
import com.envi.wispr.paste.AutoPasteAvailability
import com.envi.wispr.paste.AutoPasteReadiness
import com.envi.wispr.paste.PasteAccessibilityService
import com.envi.wispr.paste.PasteLifecycle
import com.envi.wispr.paste.StopMarkerState
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The `app.launched` facts that tell why auto-paste went off (#622, plan §3.1). Every one is a clue, never a
 * cause: the exit record is the newest retained death of the main process, not proof it was the one that cleared
 * auto-paste; a shortcut assignment does not prove it was tapped; battery readings at launch do not prove a
 * Samsung sleep list. A fact that could not be read is null (absent on the wire), never a default.
 */
internal data class AutoPasteLaunchFacts(
    val autoPasteState: String? = null,
    val serviceBound: Boolean? = null,
    val lastServiceStop: String? = null,
    val previousExitReason: String? = null,
    val previousExitAge: String? = null,
    val shortcutOn: Boolean? = null,
    val batteryUnrestricted: Boolean? = null,
    val backgroundRestricted: Boolean? = null,
    val standbyBucket: String? = null,
) {
    fun properties(): Map<String, Any?> = mapOf(
        AUTO_PASTE_STATE to autoPasteState,
        SERVICE_BOUND to serviceBound,
        LAST_SERVICE_STOP to lastServiceStop,
        PREVIOUS_EXIT_REASON to previousExitReason,
        PREVIOUS_EXIT_AGE to previousExitAge,
        SHORTCUT_ON to shortcutOn,
        BATTERY_UNRESTRICTED to batteryUnrestricted,
        BACKGROUND_RESTRICTED to backgroundRestricted,
        STANDBY_BUCKET to standbyBucket,
    )

    companion object {
        const val AUTO_PASTE_STATE = "auto_paste_state"
        const val SERVICE_BOUND = "service_bound"
        const val LAST_SERVICE_STOP = "last_service_stop"
        const val PREVIOUS_EXIT_REASON = "previous_exit_reason"
        const val PREVIOUS_EXIT_AGE = "previous_exit_age_h"
        const val SHORTCUT_ON = "a11y_shortcut_on"
        const val BATTERY_UNRESTRICTED = "battery_unrestricted"
        const val BACKGROUND_RESTRICTED = "background_restricted"
        const val STANDBY_BUCKET = "standby_bucket"

        val KEYS: List<String> = listOf(
            AUTO_PASTE_STATE, SERVICE_BOUND, LAST_SERVICE_STOP, PREVIOUS_EXIT_REASON, PREVIOUS_EXIT_AGE,
            SHORTCUT_ON, BATTERY_UNRESTRICTED, BACKGROUND_RESTRICTED, STANDBY_BUCKET,
        )

        const val STATE_ON = "on"
        const val STATE_SWITCHED_OFF = "switched_off"
        const val STATE_OFF = "off"
        const val STATE_UNKNOWN = "unknown"
        val STATES: Set<String> = setOf(STATE_ON, STATE_SWITCHED_OFF, STATE_OFF, STATE_UNKNOWN)

        val STOPS: Set<String> = com.envi.wispr.paste.LastServiceStop.entries.map { it.name.lowercase() }.toSet()

        const val EXIT_NONE = "none"
        const val EXIT_OTHER_CODE = "other_code"
        val EXIT_REASONS: Set<String> = ExitReason.entries.map { it.wire }.toSet() + EXIT_NONE + EXIT_OTHER_CODE

        val AGES: Set<String> = setOf("lt1", "lt24", "lt168", "older", AGE_UNKNOWN)

        /** A record was selected but its age cannot be measured (the clock moved back): sent, never omitted. */
        const val AGE_UNKNOWN = "unknown"

        val BUCKETS: Set<String> = setOf("active", "working_set", "frequent", "rare", "restricted", "other")

        /** How long the launch row waits for the stop marker's first read (plan §3.1). */
        const val MARKER_WAIT_MS = 2_000L

        /** The launch row's one accessibility read (null when it threw) and the facts built with it. */
        class Reading(val granted: Boolean?, val facts: AutoPasteLaunchFacts)

        /**
         * Reads every fact, each on its own so one failure never drops the others. Waits at most [MARKER_WAIT_MS] for
         * the stop marker FIRST, then reads the switch and takes the latest snapshot together, so a toggle during the
         * wait cannot pair an old switch with a new binding; the caller's coroutine is never cancelled.
         *
         * The standby bucket is read before the wait, but on a launcher start Android may already have promoted the
         * app for this launch, so it is a launch-time snapshot, never evidence of the bucket before the loss.
         */
        suspend fun read(context: Context): Reading {
            val standby = runCatching { bucket(context.getSystemService(UsageStatsManager::class.java).appStandbyBucket) }.getOrNull()
            val (granted, lifecycle) = afterMarker(
                load = { PasteAccessibilityService.loadStopMarker(context) },
                current = PasteAccessibilityService.lifecycle.current,
                readGranted = { AccessibilityPermission.isGranted(context) },
            )
            val exit = runCatching { newestMainExit(context) }
            val now = System.currentTimeMillis()
            val facts = AutoPasteLaunchFacts(
                autoPasteState = lifecycle?.let { state(granted, it) },
                serviceBound = lifecycle?.bound,
                lastServiceStop = lifecycle?.let { stop(it) },
                previousExitReason = exit.getOrNull()?.let { ExitReason.token(it.reason) }
                    ?: if (exit.isSuccess) EXIT_NONE else null,
                previousExitAge = exit.getOrNull()?.let { ageBucket(now - it.timestamp) },
                shortcutOn = runCatching { AccessibilityShortcut.assignment(context) }.getOrNull(),
                batteryUnrestricted = runCatching {
                    context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
                }.getOrNull(),
                backgroundRestricted = runCatching {
                    context.getSystemService(ActivityManager::class.java).isBackgroundRestricted
                }.getOrNull(),
                standbyBucket = standby,
            )
            return Reading(granted, facts)
        }

        /**
         * The launch row's ordering (code review r1, r3): start the marker load, wait at most [MARKER_WAIT_MS], THEN read
         * the switch and take the latest snapshot together. Each step fails alone (null), never the others.
         */
        suspend fun afterMarker(
            load: () -> Unit,
            current: StateFlow<PasteLifecycle>,
            readGranted: () -> Boolean,
        ): Pair<Boolean?, PasteLifecycle?> {
            runCatching { load(); awaitMarker(current, MARKER_WAIT_MS) }
            val granted = runCatching { readGranted() }.getOrNull()
            return granted to runCatching { current.value }.getOrNull()
        }

        /**
         * The first snapshot whose marker has been read, or the current one after [waitMs]: one snapshot either way,
         * so the state, binding and stop facts can never pair two moments.
         */
        suspend fun awaitMarker(current: StateFlow<PasteLifecycle>, waitMs: Long): PasteLifecycle =
            withTimeoutOrNull(waitMs) { current.first { it.marker != StopMarkerState.Loading } } ?: current.value

        /** The newest retained exit of the main process; null when none is retained. */
        private fun newestMainExit(context: Context): ApplicationExitInfo? = newestMain(
            context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(context.packageName, 0, 0),
            context.packageName,
        ) { it.processName }

        /**
         * The first record (Android returns newest first) whose process is the main one: `:asr`, `:polish` and the
         * other processes die on their own, and only the main process hosts the paste service.
         */
        fun <T> newestMain(records: List<T>, packageName: String, processName: (T) -> String?): T? =
            records.firstOrNull { processName(it) == packageName }

        /**
         * The state token from ONE snapshot. [granted] null means the permission read threw: the key is then absent,
         * never `off`. Granted is `on` bound or not (a cold start is not yet connected). Revoked with the marker not
         * read is `unknown`; otherwise readiness decides, and only unbound with an unclean stop is `switched_off`.
         */
        fun state(granted: Boolean?, lifecycle: PasteLifecycle): String? = when {
            granted == null -> null
            granted -> STATE_ON
            lifecycle.marker !is StopMarkerState.Available -> STATE_UNKNOWN
            AutoPasteReadiness.evaluate(AccessibilityPermissionCheck.REVOKED, lifecycle) ==
                AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY -> STATE_SWITCHED_OFF
            else -> STATE_OFF
        }

        /** The recorded stop, absent while bound (a running service holds UNCLEAN) and while the marker is unread. */
        fun stop(lifecycle: PasteLifecycle): String? {
            if (lifecycle.bound) return null
            val marker = lifecycle.marker as? StopMarkerState.Available ?: return null
            return marker.stop.name.lowercase()
        }

        /** Hours since the exit, bucketed; a negative age (a clock change) is [AGE_UNKNOWN] (code review r4). */
        fun ageBucket(ageMs: Long): String = when {
            ageMs < 0 -> AGE_UNKNOWN
            ageMs < HOUR_MS -> "lt1"
            ageMs < 24 * HOUR_MS -> "lt24"
            ageMs < 168 * HOUR_MS -> "lt168"
            else -> "older"
        }

        fun bucket(value: Int): String = when (value) {
            UsageStatsManager.STANDBY_BUCKET_ACTIVE -> "active"
            UsageStatsManager.STANDBY_BUCKET_WORKING_SET -> "working_set"
            UsageStatsManager.STANDBY_BUCKET_FREQUENT -> "frequent"
            UsageStatsManager.STANDBY_BUCKET_RARE -> "rare"
            UsageStatsManager.STANDBY_BUCKET_RESTRICTED -> "restricted"
            else -> "other"
        }

        private const val HOUR_MS = 3_600_000L
    }
}

/** The 17 public `ApplicationExitInfo` reasons of the API 36 SDK, as wire tokens (plan §3.1). */
internal enum class ExitReason(val code: Int) {
    UNKNOWN(ApplicationExitInfo.REASON_UNKNOWN),
    EXIT_SELF(ApplicationExitInfo.REASON_EXIT_SELF),
    SIGNALED(ApplicationExitInfo.REASON_SIGNALED),
    LOW_MEMORY(ApplicationExitInfo.REASON_LOW_MEMORY),
    CRASH(ApplicationExitInfo.REASON_CRASH),
    CRASH_NATIVE(ApplicationExitInfo.REASON_CRASH_NATIVE),
    ANR(ApplicationExitInfo.REASON_ANR),
    INITIALIZATION_FAILURE(ApplicationExitInfo.REASON_INITIALIZATION_FAILURE),
    PERMISSION_CHANGE(ApplicationExitInfo.REASON_PERMISSION_CHANGE),
    EXCESSIVE_RESOURCE_USAGE(ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE),
    USER_REQUESTED(ApplicationExitInfo.REASON_USER_REQUESTED),
    USER_STOPPED(ApplicationExitInfo.REASON_USER_STOPPED),
    DEPENDENCY_DIED(ApplicationExitInfo.REASON_DEPENDENCY_DIED),
    OTHER(ApplicationExitInfo.REASON_OTHER),
    FREEZER(ApplicationExitInfo.REASON_FREEZER),
    PACKAGE_STATE_CHANGE(ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE),
    PACKAGE_UPDATED(ApplicationExitInfo.REASON_PACKAGE_UPDATED),
    ;

    val wire: String get() = name.lowercase()

    companion object {
        /** An integer this SDK does not name is `other_code`, visibly, never folded into a known reason. */
        fun token(code: Int): String = entries.firstOrNull { it.code == code }?.wire ?: AutoPasteLaunchFacts.EXIT_OTHER_CODE
    }
}
