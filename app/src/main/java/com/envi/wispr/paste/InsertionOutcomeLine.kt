package com.envi.wispr.paste

/**
 * The one log line every insertion attempt ends with, so a field report from any phone is diagnosable
 * without the transcript. Its parameters are enums, numbers and the target package: there is no
 * String payload parameter, which is how the line is kept content-free by construction
 * (`kotlin-patterns.md` RULE: no-content-in-diagnostics).
 *
 * Callers explicitly choose [includeTargetPackage]: false for release logcat (redacting third-party
 * package names) and true for debug UAT builds and app-private Detailed local logs.
 */
internal object InsertionOutcomeLine {
    const val REDACTED_TARGET = "redacted"

    enum class Outcome {
        VERIFIED,
        UNVERIFIED,
        REJECTED,
        NEVER_RETURNED,
        STAGING_FAILED,
        INTERRUPTED,
        DESTROYED,
    }

    fun format(
        api: Int,
        route: InsertionRoute?,
        written: Boolean,
        returned: InsertionAttempt.Returned,
        evidence: InsertionAttempt.Evidence,
        outcome: Outcome,
        attempts: Int,
        elapsedMs: Long,
        overrun: Boolean,
        targetPackage: String?,
        includeTargetPackage: Boolean,
    ): String =
        "insertion api=$api route=${route?.name ?: "NONE"} written=$written returned=${returned.name} " +
            "evidence=${evidence.name} outcome=${outcome.name} attempts=$attempts ms=$elapsedMs " +
            "overrun=$overrun target=${formatTarget(targetPackage, includeTargetPackage)}"

    internal fun formatTarget(targetPackage: String?, includeTargetPackage: Boolean): String = when {
        targetPackage.isNullOrBlank() -> "none"
        includeTargetPackage -> targetPackage
        else -> REDACTED_TARGET
    }
}
