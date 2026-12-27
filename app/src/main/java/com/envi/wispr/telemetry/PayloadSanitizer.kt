package com.envi.wispr.telemetry

/**
 * The PostHog allowlist and the pattern pass both vendors share (issue #176, plan §3.7); Sentry's key and
 * shape schema is `SentrySchema` (#240), which calls [redactPatterns] under its shapes. The third privacy
 * enforcer beside `privacy/PrivacyDisclosure.kt` and `cpp/geniex_log_silencer.cpp`.
 *
 * Allowlist first, patterns second. A property leaves only if its NAME is one the schema declares
 * ([allowedKeys]) and its VALUE has an allowed kind: a number, a boolean, or a string its key's rule in
 * `PostHogSchema` admits (#307): a member of the key's closed value set, or a value in the key's shape.
 * A string under a key with no rule, or outside its rule, is DROPPED whatever its length, and URLs get no
 * exemption. Then the pattern rules run on what survived, as defence in depth: key prefixes, hex runs,
 * emails, Android private and shared storage paths, `content://` URIs, credentials inside URLs, and
 * anything over [MAX_STRING] characters.
 *
 * Exception MESSAGES are always dropped, including approved types and nested causes (G2 D7): a short
 * transcript can ride in any message. Only the exception TYPE and the frame locations pass.
 *
 * Pure: no SDK types, so `PayloadSanitizerTest` drives the exact bytes with literal witnesses.
 */
internal object PayloadSanitizer {
    const val REDACTED = "[REDACTED]"
    const val MAX_STRING = 100

    /**
     * The keys a PostHog row may carry: ours (from `AnalyticsEvent`), the stamps the bootstrap adds, and
     * the SDK context keys we keep. Anything else is removed. `$`-prefixed SDK keys the SDK needs for
     * its own bookkeeping are listed too, so filtering never breaks the SDK's contract.
     */
    val allowedKeys: Set<String> = setOf(
        // Stamps
        "app", "environment", "app_version", "app_build", "telemetry_policy_version", "process_run_id",
        // Identity and joins
        "take_id", "distinct_id",
        // dictation.terminal and friends
        "result", "reason", "asr_failure_reason", "trigger_source", "route_kind", "route_reason",
        "live_after_ms", "live_state", "capture_terminal", "silence_stop_status",
        "recording_s", "input_device", "asr_ms", "asr_chars", "peak_amplitude",
        "polish_provider", "polish_reason", "polish_ms", "polish_status", "history_save", "stage",
        "polish_queue_ms", "polish_generation_ms", "polish_last_load_ms", "polish_last_load_age_ms",
        "polish_last_load_major_faults", "polish_runtime", "polish_wait_ms", "polish_parts", "polish_parts_done", "device_tier", "memory_mode",
        // #644: which speech engine was asked for, which ran, and where its time went.
        "asr_model_requested", "asr_model_id", "asr_fallback", "asr_start", "asr_load_ms", "asr_decode_ms",
        "asr_repeat_stops", "asr_limit_hits",
        // #656: which kind of earbuds a take asked for and how the link behaved; never their name.
        "earbud_family", "earbud_link", "earbud_request", "earbud_audio_mode", "earbud_other_recorder",
        "earbud_comm_device", "earbud_reset", "earbud_route", "earbuds_left",
        "earbud_wait_peak", "earbud_refusal_cause",
        "settings_fallback",
        // #258: the pre-capture chain, ms since the owner accepted the start command.
        "settings_answer_ms", "matcher_ready_ms", "policy_loaded_ms", "admission_observed_ms", "bind_requested_ms",
        "live_received_ms",
        // review_link.opened (#611), a boolean
        "opened",
        // insertion.terminal
        "handoff", "route", "target_app", "latency_ms", "clipboard_outcome", "recovered",
        // app.launched and settings
        "device_model", "os_version", "is_fresh_install", "models_ready", "accessibility_granted",
        "mic_granted", "onboarding_complete", "custom_words_count", "install_source", "test_lab", "filler_removal", "emoji_formatter",
        "spoken_punctuation", "auto_copy_to_clipboard", "restore_clipboard_after_paste", "smart_insertion",
        "auto_stop_on_silence", "silence_pause_seconds", "keep_earbuds_ready",
        "dynamic_color", "bubble_look", "speech_engine", "polish_policy", "local_polish_model", "setting", "from", "to",
        // app.launched, why auto-paste may have gone off (#622)
        "auto_paste_state", "service_bound", "last_service_stop", "previous_exit_reason", "previous_exit_age_h",
        "a11y_shortcut_on", "battery_unrestricted", "background_restricted", "standby_bucket",
        // onboarding, model delivery, providers
        "setup_exit", "setup_asked", "notifications_granted", "guide_source", "guide_outcome", "floating_guide",
        "elapsed_s", "lesson", "outcome", "model", "source_host", "bytes_bucket", "duration_s", "first_run",
        "provider", "action",
        // Play referral snapshots: publisher campaign labels, never the raw query or advertising IDs.
        "referral_status", "referral_reason", "referral_source", "referral_medium", "referral_campaign", "referral_content",
        "referral_click_s", "referral_install_s",
        // PostHog SDK context we keep (the rest of the SDK's `$` keys are dropped below). `$is_emulator`
        // stays because it is how a reader excludes our own emulator rows; the network booleans, the
        // timezone, the namespace and the device type answer no forecast question and are dropped.
        "\$app_build", "\$app_version", "\$device_manufacturer", "\$device_model", "\$is_emulator",
        "\$lib", "\$lib_version", "\$locale", "\$os_name", "\$os_version",
        // PostHog SDK bookkeeping the SDK itself reads
        "\$session_id", "\$process_person_profile", "\$sample_threshold",
    )

    /**
     * Filters a PostHog property bag: unknown keys dropped, values judged, patterns applied. [dropped] hears the KEY,
     * never the value, of each string its key's rule refused: the debug build's signal that a producer and its set
     * drifted apart (#307).
     */
    fun sanitizeProperties(properties: Map<String, Any?>, dropped: (String) -> Unit = {}): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        for ((key, value) in properties) {
            if (key !in allowedKeys) continue
            val kept = sanitizeValue(key, value, dropped) ?: continue
            out[key] = kept
        }
        return out
    }

    /**
     * A single value under a known key. Numbers and booleans pass. A string passes only when its key's
     * `PostHogSchema` rule admits it, is at most [MAX_STRING] characters, and then survives the pattern pass.
     * Lists of strings are filtered element-wise. Anything else is dropped.
     */
    fun sanitizeValue(key: String, value: Any?, dropped: (String) -> Unit = {}): Any? = when (value) {
        null -> null
        is Boolean, is Int, is Long, is Float, is Double -> value
        is String -> sanitizeString(key, value, dropped)
        is List<*> -> value.mapNotNull { element -> (element as? String)?.let { sanitizeString(key, it, dropped) } }
        else -> null
    }

    private fun sanitizeString(key: String, value: String, dropped: (String) -> Unit): String? {
        // Fail closed: a key with no rule carries numbers and booleans only.
        val rule = PostHogSchema.values[key] ?: return null
        if (value.length > MAX_STRING || !rule.admits(value)) {
            dropped(key)
            return null
        }
        return redactPatterns(value)
    }

    /**
     * The pattern pass, defence in depth under a shape: a PostHog bounded string, a Sentry frame path, a
     * context label. Whole-value [REDACTED] when any rule matches; a path rule rewrites in place. Never an
     * acceptance rule on its own: Sentry text passes only as a shape `SentrySchema` declares (#240).
     */
    fun redactPatterns(raw: String): String {
        var s = raw
        for (rule in PATH_RULES) s = rule.replace(s, "[PATH]")
        if (DENY_RULES.any { it.containsMatchIn(s) }) return REDACTED
        return s
    }

    private val PATH_RULES = listOf(
        Regex("/data/user/\\d+/[^\\s]*"),
        Regex("/data/data/[^\\s]*"),
        Regex("/storage/emulated/\\d+/[^\\s]*"),
        Regex("/sdcard/[^\\s]*"),
        Regex("content://[^\\s]*"),
    )

    private val DENY_RULES = listOf(
        // Key-shaped prefixes: OpenAI, PostHog, Sentry, generic, Google.
        Regex("(?i)\\b(sk-|phc_|sntrys_|key_|AIza)[A-Za-z0-9_\\-]{16,}"),
        // 32+ contiguous hex: tokens, hashes, compact UUIDs.
        Regex("[0-9a-fA-F]{32,}"),
        // Emails.
        Regex("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}"),
        // Credentials, queries or fragments inside a URL: a URL passes only bare.
        Regex("(?i)https?://[^\\s]*[@?#][^\\s]*"),
    )
}
