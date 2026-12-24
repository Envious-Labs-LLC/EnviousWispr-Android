package com.envi.wispr.telemetry

import java.net.URLDecoder

/** Publisher-authored campaign labels only. The original Play query never reaches storage or telemetry. */
internal data class InstallReferral(
    val status: Status,
    val source: String? = null,
    val medium: String? = null,
    val campaign: String? = null,
    val content: String? = null,
    val reason: Reason? = null,
) {
    enum class Status { TAGGED, UNATTRIBUTED, INVALID;
        val wire: String get() = name.lowercase()
    }

    enum class Reason {
        EMPTY,
        NO_UTM_KEYS,
        PLAY_NOT_SET,
        OPTIONAL_DROPPED,
        RAW_TOO_LONG,
        HAS_FRAGMENT,
        MALFORMED_ENCODING,
        DUPLICATE_KEY,
        VALUE_EMPTY,
        VALUE_TOO_LONG,
        VALUE_CHARSET,
        VALUE_REDACTED;

        val wire: String get() = name.lowercase()
    }

    companion object {
        /** Shared with the existing outbound schema, so a producer cannot broaden the accepted label shape. */
        val LABEL = Regex("\\A[A-Za-z0-9][A-Za-z0-9._-]{0,63}\\z")
        private val UUID_PATTERN = Regex("\\A[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\z")
        private val KEYS = setOf("utm_source", "utm_medium", "utm_campaign", "utm_content")
        private val CORE_KEYS = setOf("utm_source", "utm_medium")
        private const val MAX_QUERY = 4096
        private const val MAX_LABEL = 64
        private const val PLAY_NOT_SET_VALUE = "(not set)"

        fun parse(raw: String): InstallReferral {
            if (raw.isEmpty()) return InstallReferral(Status.UNATTRIBUTED, reason = Reason.EMPTY)
            if (raw.length > MAX_QUERY) return InstallReferral(Status.INVALID, reason = Reason.RAW_TOO_LONG)
            if ('#' in raw) return InstallReferral(Status.INVALID, reason = Reason.HAS_FRAGMENT)

            val seenKeys = mutableSetOf<String>()
            val labels = linkedMapOf<String, String>()
            var sawPlayNotSet = false
            var firstOptionalFail: Reason? = null

            for (pair in raw.split('&')) {
                if (pair.isEmpty()) continue
                val rawKey = pair.substringBefore('=')
                val rawValue = pair.substringAfter('=', "")
                // Decode each key once; undecodable or unrecognised keys are ignored so noisy
                // parameters like utm_term or gclid never discard valid attribution.
                val key = try {
                    URLDecoder.decode(rawKey, Charsets.UTF_8)
                } catch (_: IllegalArgumentException) {
                    continue
                }
                if (key !in KEYS) continue
                if (!seenKeys.add(key)) {
                    return InstallReferral(Status.INVALID, reason = Reason.DUPLICATE_KEY)
                }

                val value = try {
                    URLDecoder.decode(rawValue, Charsets.UTF_8)
                } catch (_: IllegalArgumentException) {
                    if (key in CORE_KEYS) {
                        return InstallReferral(Status.INVALID, reason = Reason.MALFORMED_ENCODING)
                    }
                    firstOptionalFail = firstOptionalFail ?: Reason.MALFORMED_ENCODING
                    continue
                }

                if (value == PLAY_NOT_SET_VALUE) {
                    sawPlayNotSet = true
                    continue
                }

                val failReason = when {
                    value.isEmpty() -> Reason.VALUE_EMPTY
                    value.length > MAX_LABEL -> Reason.VALUE_TOO_LONG
                    !LABEL.matches(value) -> Reason.VALUE_CHARSET
                    UUID_PATTERN.matches(value) || PayloadSanitizer.redactPatterns(value) != value -> Reason.VALUE_REDACTED
                    else -> null
                }
                if (failReason != null) {
                    if (key in CORE_KEYS) {
                        return InstallReferral(Status.INVALID, reason = failReason)
                    }
                    firstOptionalFail = firstOptionalFail ?: failReason
                    continue
                }

                labels[key] = value
            }

            return when {
                labels.isNotEmpty() -> InstallReferral(
                    status = Status.TAGGED,
                    source = labels["utm_source"],
                    medium = labels["utm_medium"],
                    campaign = labels["utm_campaign"],
                    content = labels["utm_content"],
                    reason = if (firstOptionalFail != null) Reason.OPTIONAL_DROPPED else null,
                )
                firstOptionalFail != null -> InstallReferral(Status.INVALID, reason = firstOptionalFail)
                sawPlayNotSet -> InstallReferral(Status.UNATTRIBUTED, reason = Reason.PLAY_NOT_SET)
                else -> InstallReferral(Status.UNATTRIBUTED, reason = Reason.NO_UTM_KEYS)
            }
        }
    }
}
