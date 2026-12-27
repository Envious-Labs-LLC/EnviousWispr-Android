package com.envi.wispr.telemetry

import com.envi.wispr.audio.AudioCaptureService
import com.envi.wispr.audio.CaptureEnding
import com.envi.wispr.audio.InputDevicePick
import com.envi.wispr.models.ModelDeliveryWorker
import com.envi.wispr.polish.PolishContext
import com.envi.wispr.polish.PolishFailure
import com.envi.wispr.polish.PolishPolicy
import com.envi.wispr.polish.S1ControlSettings
import com.envi.wispr.providers.Provider
import com.envi.wispr.providers.ProviderDiscovery
import com.envi.wispr.providers.ProviderKeyCheck
import com.envi.wispr.providers.SelfHostedProtocol
import com.envi.wispr.providers.ui.ApiKeyTelemetry
import com.envi.wispr.settings.AppPreferencesState
import com.envi.wispr.ui.PreferenceRead
import com.envi.wispr.ui.PreferenceStart
import com.envi.wispr.ui.SettingsSnapshot
import com.envi.wispr.ui.TermsSnapshot
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product-outcome test (#307): when this fails, either a stray word can ride under a PostHog field, or a value the
 * app really sends is dropped from its row. Token checks use producer outputs and directly supplied tokens, then
 * sanitize them; row fixtures supply values by hand. The #622 test below is an Observability Contract.
 */
class PostHogSchemaTest {

    private fun kept(key: String, value: String): Boolean = PayloadSanitizer.sanitizeValue(key, value) == value

    private fun assertKept(key: String, value: String) = assertTrue("$key=$value must be accepted by the sanitizer", kept(key, value))

    /**
     * Keys meant for numbers or booleans. The tests check that they have no string rule and that a sample string is
     * rejected; they do not enforce the field types.
     */
    private val numberOrBooleanKeys = setOf(
        "app_build", "telemetry_policy_version",
        "live_after_ms", "recording_s", "asr_ms", "asr_chars", "peak_amplitude", "polish_ms", "polish_status",
        "settings_answer_ms", "matcher_ready_ms", "policy_loaded_ms", "admission_observed_ms", "bind_requested_ms",
        "live_received_ms", "latency_ms", "recovered", "opened",
        "polish_queue_ms", "polish_generation_ms", "polish_last_load_ms", "polish_last_load_age_ms",
        "polish_last_load_major_faults", "polish_wait_ms", "polish_parts", "polish_parts_done",
        "asr_load_ms", "asr_decode_ms", "asr_repeat_stops", "asr_limit_hits",
        "earbud_other_recorder", "earbud_reset", "earbuds_left",
        "is_fresh_install", "models_ready", "accessibility_granted", "mic_granted", "notifications_granted", "onboarding_complete",
        "custom_words_count", "test_lab", "service_bound", "a11y_shortcut_on", "floating_guide", "battery_unrestricted", "background_restricted",
        "elapsed_s", "duration_s", "first_run", "referral_click_s", "referral_install_s",
        "\$is_emulator", "\$process_person_profile", "\$sample_threshold",
    )

    @Test
    fun everyAllowedKeyIsEitherInTheNoStringRuleListOrHasAStringRule() {
        val ruled = PostHogSchema.values.keys
        assertEquals("the two lists are disjoint", emptySet<String>(), numberOrBooleanKeys intersect ruled)
        assertEquals("every rule is for an allowed key", emptySet<String>(), ruled - PayloadSanitizer.allowedKeys)
        assertEquals("every allowed key is one or the other", PayloadSanitizer.allowedKeys, numberOrBooleanKeys + ruled)
        assertEquals(146, PayloadSanitizer.allowedKeys.size)
        assertEquals(54, numberOrBooleanKeys.size)
    }

    @Test
    fun aStrayWordUnderAnyRuledKeyIsDropped() {
        // A device or build label is printable ASCII by shape, so a word fits it; every other key refuses one.
        val labels = PostHogSchema.values.filterValues { it is PostHogSchema.ValueRule.Shaped }.keys -
            setOf("settings_fallback", "from", "to", "take_id", "distinct_id", "process_run_id", "\$session_id", "target_app")
        assertEquals(18, labels.size)
        for (key in PostHogSchema.values.keys - labels) {
            assertNull("hello under $key", PayloadSanitizer.sanitizeValue(key, "hello"))
        }
        for (key in numberOrBooleanKeys) {
            assertNull("a string under the number key $key", PayloadSanitizer.sanitizeValue(key, "ready"))
        }
    }

    @Test
    fun aDroppedStringIsReportedByItsKeyAndNeverByItsValue() {
        val heard = mutableListOf<String>()
        val out = PayloadSanitizer.sanitizeProperties(mapOf("reason" to "hello", "result" to "completed"), heard::add)
        assertEquals(mapOf("result" to "completed"), out)
        assertEquals(listOf("reason"), heard)
        assertTrue(heard.none { it.contains("hello") })
    }

    @Test
    fun playReferralPreservesOnlyTheFourPublisherLabelsAndPositiveServerTimes() {
        val referral = InstallReferral.parse(
            "utm_source=reddit&utm_medium=social&utm_campaign=android%5Flaunch&utm_content=post_1" +
                "&utm_term=someone%40example.com&gclid=secret&arbitrary=private",
        )
        val row = AnalyticsEvent.InstallReferrerReceived(referral, 1_799_990_000L, 1_800_000_000L)
        assertEquals("install_referrer.received", row.name)
        assertEquals(
            mapOf(
                "referral_status" to "tagged", "referral_source" to "reddit", "referral_medium" to "social",
                "referral_campaign" to "android_launch", "referral_content" to "post_1",
                "referral_click_s" to 1_799_990_000L, "referral_install_s" to 1_800_000_000L,
            ),
            PayloadSanitizer.sanitizeProperties(row.properties()),
        )
        assertEquals(
            mapOf("referral_status" to "unattributed", "referral_reason" to "empty"),
            PayloadSanitizer.sanitizeProperties(AnalyticsEvent.InstallReferrerReceived(InstallReferral.parse(""), 0L, -1L).properties()),
        )
        assertEquals(
            mapOf("referral_status" to "unattributed", "referral_reason" to "no_utm_keys"),
            PayloadSanitizer.sanitizeProperties(AnalyticsEvent.InstallReferrerReceived(InstallReferral.parse("gclid=secret&utm_term=private"), null, null).properties()),
        )
        assertEquals(emptyMap<String, Any>(), PayloadSanitizer.sanitizeProperties(mapOf("install_referrer" to "utm_source=reddit", "gclid" to "secret")))
        assertNull(PayloadSanitizer.sanitizeValue("referral_source", "https://example.com/?secret=private"))
    }

    @Test
    fun ambiguousMalformedOrUnsafePlayLabelsNeverBecomeAttribution() {
        val invalid = listOf(
            "utm_source=reddit&utm_source=youtube" to "duplicate_key",
            "utm_source=reddit&utm_%73ource=youtube" to "duplicate_key",
            "utm_source=%ZZ" to "malformed_encoding",
            "utm_source=hello+there" to "value_charset",
            "utm_source=someone%40example.com" to "value_charset",
            "utm_source=https%3A%2F%2Fexample.com" to "value_charset",
            "utm_source=reddit#private" to "has_fragment",
            "utm_source=" to "value_empty",
            "utm_source=sk-abcdefghijklmnop12345678" to "value_redacted",
            "utm_source=" + "a".repeat(65) to "value_too_long",
            "utm_source=%E6%B5%8B%E8%AF%95" to "value_charset",
            "unknown=" + "x".repeat(4096) to "raw_too_long",
            "utm_source=550e8400-e29b-41d4-a716-446655440000" to "value_redacted",
            "utm_campaign=post/1" to "value_charset",
        )
        for ((raw, expectedReason) in invalid) {
            val event = AnalyticsEvent.InstallReferrerReceived(InstallReferral.parse(raw), null, null)
            assertEquals(
                "input must be rejected: $raw",
                mapOf("referral_status" to "invalid", "referral_reason" to expectedReason),
                PayloadSanitizer.sanitizeProperties(event.properties()),
            )
        }
        assertEquals("z".repeat(64), InstallReferral.parse("utm_source=" + "z".repeat(64)).source)
        assertEquals("google-play", InstallReferral.parse("utm_source=google-play&utm_medium=organic").source)
    }

    @Test
    fun playReferralHandlesPlayNotSetIgnoredNoiseAndPartialOptionalDrops() {
        assertEquals(
            mapOf("referral_status" to "unattributed", "referral_reason" to "play_not_set"),
            PayloadSanitizer.sanitizeProperties(
                AnalyticsEvent.InstallReferrerReceived(InstallReferral.parse("utm_source=(not%20set)&utm_medium=(not%20set)"), null, null).properties(),
            ),
        )
        assertEquals(
            mapOf("referral_status" to "unattributed", "referral_reason" to "play_not_set"),
            PayloadSanitizer.sanitizeProperties(
                AnalyticsEvent.InstallReferrerReceived(InstallReferral.parse("utm_source=(not set)&utm_medium=(not set)"), null, null).properties(),
            ),
        )
        assertEquals(
            mapOf("referral_status" to "tagged", "referral_source" to "google-play"),
            PayloadSanitizer.sanitizeProperties(
                AnalyticsEvent.InstallReferrerReceived(InstallReferral.parse("utm_source=google-play&utm_medium=(not%20set)"), null, null).properties(),
            ),
        )
        assertEquals(
            mapOf("referral_status" to "tagged", "referral_source" to "reddit", "referral_medium" to "social"),
            PayloadSanitizer.sanitizeProperties(
                AnalyticsEvent.InstallReferrerReceived(InstallReferral.parse("utm_source=reddit&utm_medium=social&utm_term=voice to text|free%ZZ"), null, null).properties(),
            ),
        )
        assertEquals(
            mapOf("referral_status" to "tagged", "referral_source" to "reddit", "referral_medium" to "social", "referral_reason" to "optional_dropped"),
            PayloadSanitizer.sanitizeProperties(
                AnalyticsEvent.InstallReferrerReceived(InstallReferral.parse("utm_source=reddit&utm_medium=social&utm_content=post/1"), null, null).properties(),
            ),
        )
        assertEquals(
            mapOf("referral_status" to "tagged", "referral_source" to "reddit", "referral_medium" to "social", "referral_reason" to "optional_dropped"),
            PayloadSanitizer.sanitizeProperties(
                AnalyticsEvent.InstallReferrerReceived(InstallReferral.parse("utm_source=reddit&utm_medium=social&utm_campaign=" + "a".repeat(65)), null, null).properties(),
            ),
        )
        assertEquals(
            mapOf("referral_status" to "tagged", "referral_source" to "reddit", "referral_reason" to "optional_dropped"),
            PayloadSanitizer.sanitizeProperties(
                AnalyticsEvent.InstallReferrerReceived(InstallReferral.parse("utm_source=reddit&utm_content=550e8400-e29b-41d4-a716-446655440000"), null, null).properties(),
            ),
        )
        assertEquals(
            mapOf("referral_status" to "invalid", "referral_reason" to "duplicate_key"),
            PayloadSanitizer.sanitizeProperties(
                AnalyticsEvent.InstallReferrerReceived(InstallReferral.parse("utm_source=(not%20set)&utm_%73ource=(not%20set)"), null, null).properties(),
            ),
        )
        for (reason in InstallReferral.Reason.entries) {
            assertKept("referral_reason", reason.wire)
        }
    }

    @Test
    fun theDebugLogNamesOnlyAClosedEventNameAndSortedKeys() {
        val config = TelemetryConfig(
            versionName = "0.1.0", appBuild = 150, environment = "production", processName = "com.envi.wispr",
            isMainProcess = true, processRunId = "2f7a4b3c-1d2e-4f5a-8b6c-9d0e1f2a3b4c",
        )
        val lines = mutableListOf<String>()
        PostHogBootstrap.processProperties("dictation.refused", mapOf("trigger_source" to "tile", "reason" to "hello"), config, lines::add)
        PostHogBootstrap.processProperties("Meet me at six", mapOf("trigger_source" to "tile"), config, lines::add)
        assertEquals(
            listOf(
                "PostHog value dropped: reason",
                "PostHog row dictation.refused kept: app,app_build,app_version,environment,process_run_id,telemetry_policy_version,trigger_source",
                "PostHog row unknown kept: app,app_build,app_version,environment,process_run_id,telemetry_policy_version,trigger_source",
            ),
            lines,
        )
    }

    /** #374: the speech model's download row keeps its model id. MUTATION: an allowlist that is not the manifest's. */
    @Test
    fun theSpeechModelIdLeaves() {
        assertKept("model", "parakeet-ultra")
        assertKept("model", "s1-mini")
        assertFalse("the retired id is dropped", kept("model", "parakeet"))
    }

    // ---- every producer's output leaves

    /** #656: every earbud value leaves under its key, and an earbud's own name never can. */
    @Test
    fun theEarbudFactsLeaveAsClosedValuesAndNeverAsAName() {
        fun lower(values: Iterable<Enum<*>>) = values.map { it.name.lowercase() }
        val produced = mapOf(
            "earbud_family" to lower(com.envi.wispr.audio.EarbudFamily.entries),
            "earbud_link" to lower(com.envi.wispr.audio.EarbudLink.entries),
            "earbud_request" to lower(com.envi.wispr.audio.EarbudRequest.entries),
            "earbud_audio_mode" to lower(com.envi.wispr.audio.AudioModeKind.entries),
            "earbud_comm_device" to lower(com.envi.wispr.audio.CommDeviceKind.entries),
            "earbud_route" to lower(com.envi.wispr.audio.InputRouteKind.entries),
            "earbud_wait_peak" to listOf("zero", "below_bar", "over_bar"),
        )
        for ((key, values) in produced) {
            values.forEach { assertKept(key, it) }
            assertFalse(key, kept(key, "Sam's AirPods Pro"))
        }
    }

    @Test
    fun theTakeFactsTokensLeaveForEveryBranch() {
        val statuses = listOf(
            AudioCaptureService.SILENCE_STATUS_DISABLED, AudioCaptureService.SILENCE_STATUS_PREPARING,
            AudioCaptureService.SILENCE_STATUS_READY, AudioCaptureService.SILENCE_STATUS_UNAVAILABLE,
            AudioCaptureService.SILENCE_STATUS_LOST_AFTER_READY, 99,
        )
        assertEquals(6, statuses.map(TakeFacts::silenceStatusToken).toSet().size)
        statuses.forEach { assertKept("silence_stop_status", TakeFacts.silenceStatusToken(it)) }
        val endings = listOf(CaptureEnding.NONE, CaptureEnding.MAX_DURATION, CaptureEnding.MANUAL, CaptureEnding.ERROR, CaptureEnding.SILENCE, 99)
        assertEquals(5, endings.map(TakeFacts::captureEndingToken).toSet().size)
        endings.forEach { assertKept("capture_terminal", TakeFacts.captureEndingToken(it)) }
        assertKept("capture_terminal", TakeFacts.MANUAL_ENDING)
        for (pick in listOf(InputDevicePick.AUTO, "7|Saurabh's AirPods Pro")) assertKept("input_device", TakeFacts.inputDeviceToken(pick))
        listOf(TakeFacts.LIVE_READY, TakeFacts.LIVE_FORCED).forEach { assertKept("live_state", it) }
        val local = PolishPolicy.LocalS1(S1ControlSettings.DEFAULT)
        for (saver in listOf(true, false)) assertKept("memory_mode", checkNotNull(TakeFacts.memoryModeToken(local, saver)))
        assertFalse(kept("memory_mode", "send my private words"))
        listOf(TakeFacts.HISTORY_OK, TakeFacts.HISTORY_FAILED, TakeFacts.HISTORY_PENDING).forEach { assertKept("history_save", it) }
    }

    @Test
    fun everyPolishPolicyTokenLeaves() {
        val control = S1ControlSettings.DEFAULT
        val policies = listOf(PolishPolicy.Off, PolishPolicy.LocalS1(control), PolishPolicy.CloudUnconfigured) +
            Provider.entries.flatMap { provider ->
                SelfHostedProtocol.entries.map { protocol -> PolishPolicy.Cloud(provider, "m", null, protocol) }
            }
        val tokens = policies.map { PolishContext.from(it).encode() }.toSet()
        assertTrue(tokens.contains("cloud:SELF_HOSTED_POLISH:ollama"))
        for (token in tokens) {
            assertKept("polish_provider", token)
            assertKept("polish_policy", token)
        }
        assertKept("polish_policy", AppLaunchFacts.UNKNOWN)
    }

    /** Drift Guard (#531): EG-1 Micro's MNN runtimes leave under `polish_runtime` by these literal names, and nothing near them does. */
    @Test
    fun theMnnRuntimeNamesLeaveUnderPolishRuntime() {
        assertKept("polish_runtime", "mnn-b6a3216-cpu")
        assertKept("polish_runtime", "mnn-b6a3216-opencl")
        assertTrue("an unknown engine name is dropped", !kept("polish_runtime", "mnn-0000000-cpu"))
    }

    @Test
    fun theLaunchProjectionLeavesForOnOffAndAnUnreadableStore() {
        val on = AppPreferencesState(
            dynamicColorEnabled = true, fillerRemovalEnabled = true, emojiFormatterEnabled = true, spokenPunctuationEnabled = true,
            autoCopyToClipboard = true, restoreClipboardAfterPaste = true, smartInsertionEnabled = true, autoStopOnSilenceEnabled = true,
            inputDevicePick = "7|Pixel Buds", keepEarbudsReady = true,
        )
        val off = AppPreferencesState(
            dynamicColorEnabled = false, fillerRemovalEnabled = false, emojiFormatterEnabled = false, spokenPunctuationEnabled = false,
            autoCopyToClipboard = false, restoreClipboardAfterPaste = false, smartInsertionEnabled = false, autoStopOnSilenceEnabled = false,
            keepEarbudsReady = false,
        )
        val projections = listOf(on, off, null).map { AppLaunchFacts.settingsProjection(it, "local") }
        for (projection in projections) {
            val out = PayloadSanitizer.sanitizeProperties(projection)
            assertEquals("every projected setting leaves: $projection", projection, out)
        }
        assertEquals(
            "every launch setting is a `settings.changed` name",
            AppLaunchFacts.SETTING_NAMES.toSet(), projections.last().keys,
        )
    }

    @Test
    fun theInstallSourceLeavesAsATokenAndTheInstallersPackageNeverDoes() {
        // Built by the real producer from each installer the classifier names and an unnamed one; UNKNOWN is the
        // token a failed read sends, appended here, not produced by a failing read.
        val installers = listOf(
            "com.android.vending", "com.sec.android.app.samsungapps", "com.google.android.packageinstaller",
            "com.android.packageinstaller", null, "com.apkpure.aegon",
        )
        val sent = installers.map { InstallSource.from(it).wire } + InstallSource.UNKNOWN.wire
        assertEquals(listOf("play", "galaxy_store", "package_installer", "package_installer", "none", "other", "unknown"), sent)
        for (token in sent) assertKept("install_source", token)
        assertNull("an installer's package never rides under the key", PayloadSanitizer.sanitizeValue("install_source", "com.apkpure.aegon"))
        val row = PayloadSanitizer.sanitizeProperties(
            AnalyticsEvent.AppLaunched("m", "16", false, true, true, true, true, 0, InstallSource.PLAY, true, emptyMap()).properties(),
        )
        assertEquals("play", row["install_source"])
        assertEquals(true, row["test_lab"])
    }

    /**
     * Observability Contract (#622). The token loop checks that the sanitizer keeps every token the pure producers
     * return for the listed fixture inputs (all states and stops; exit codes 0..20; five ages; seven standby values)
     * and rejects a stray word; it calls `sanitizeValue` directly, not the launch row. The row
     * fixtures check the launch row for two fully populated sets with opposite booleans, an empty set, and each fact set
     * alone (the others null); other combinations are not checked. The exact allowed sets are not pinned, the four booleans have no type rule,
     * and that `read` turns a failed read into null is not tested here. REVERT: drop a key from the allowlist or a
     * value from its rule, flip a measured boolean, or default a fact when exactly one other fact is present.
     */
    @Test
    fun theAutoPasteFactsAreKeptWhenSetAndOmittedWhenNull() {
        val tokens = mapOf(
            AutoPasteLaunchFacts.AUTO_PASTE_STATE to AutoPasteLaunchFactsTest.producedStates(),
            AutoPasteLaunchFacts.LAST_SERVICE_STOP to AutoPasteLaunchFactsTest.producedStops(),
            AutoPasteLaunchFacts.PREVIOUS_EXIT_REASON to (0..20).map { ExitReason.token(it) }.toSet() + AutoPasteLaunchFacts.EXIT_NONE,
            AutoPasteLaunchFacts.PREVIOUS_EXIT_AGE to listOf(0L, 3_600_000L, 86_400_000L, 604_800_000L, -1L).map { AutoPasteLaunchFacts.ageBucket(it) }.toSet(),
            AutoPasteLaunchFacts.STANDBY_BUCKET to listOf(5, 10, 20, 30, 40, 45, 50).map { AutoPasteLaunchFacts.bucket(it) }.toSet(),
        )
        for ((key, values) in tokens) {
            for (value in values) assertKept(key, value)
            assertNull("hello under $key", PayloadSanitizer.sanitizeValue(key, "hello"))
        }
        assertEquals(AutoPasteLaunchFacts.STATES, tokens[AutoPasteLaunchFacts.AUTO_PASTE_STATE])
        assertEquals(AutoPasteLaunchFacts.AGES, tokens[AutoPasteLaunchFacts.PREVIOUS_EXIT_AGE])
        assertEquals(AutoPasteLaunchFacts.BUCKETS, tokens[AutoPasteLaunchFacts.STANDBY_BUCKET])

        val read = AutoPasteLaunchFacts("switched_off", false, "unclean", "user_requested", "lt1", true, false, true, "rare")
        val launched = { facts: AutoPasteLaunchFacts ->
            PayloadSanitizer.sanitizeProperties(
                AnalyticsEvent.AppLaunched("m", "16", false, true, false, true, true, 0, InstallSource.PLAY, false, emptyMap(), facts).properties(),
            )
        }
        val row = launched(read)
        assertEquals(
            mapOf(
                "auto_paste_state" to "switched_off", "service_bound" to false, "last_service_stop" to "unclean",
                "previous_exit_reason" to "user_requested", "previous_exit_age_h" to "lt1", "a11y_shortcut_on" to true,
                "battery_unrestricted" to false, "background_restricted" to true, "standby_bucket" to "rare",
            ),
            row.filterKeys { it in AutoPasteLaunchFacts.KEYS },
        )
        val flipped = AutoPasteLaunchFacts("off", true, "clean", "package_updated", "older", false, true, false, "active")
        assertEquals(
            mapOf(
                "auto_paste_state" to "off", "service_bound" to true, "last_service_stop" to "clean",
                "previous_exit_reason" to "package_updated", "previous_exit_age_h" to "older", "a11y_shortcut_on" to false,
                "battery_unrestricted" to true, "background_restricted" to false, "standby_bucket" to "active",
            ),
            launched(flipped).filterKeys { it in AutoPasteLaunchFacts.KEYS },
        )
        assertEquals("an empty set omits every key", emptySet<String>(), launched(AutoPasteLaunchFacts()).keys intersect AutoPasteLaunchFacts.KEYS.toSet())
        // Literal expectations, independent of `properties()` (a derived expectation let a defaulting mutation pass).
        val alone = listOf(
            AutoPasteLaunchFacts(autoPasteState = "switched_off") to ("auto_paste_state" to "switched_off"),
            AutoPasteLaunchFacts(serviceBound = false) to ("service_bound" to false),
            AutoPasteLaunchFacts(lastServiceStop = "unclean") to ("last_service_stop" to "unclean"),
            AutoPasteLaunchFacts(previousExitReason = "none") to ("previous_exit_reason" to "none"),
            AutoPasteLaunchFacts(previousExitAge = "lt1") to ("previous_exit_age_h" to "lt1"),
            AutoPasteLaunchFacts(shortcutOn = true) to ("a11y_shortcut_on" to true),
            AutoPasteLaunchFacts(batteryUnrestricted = false) to ("battery_unrestricted" to false),
            AutoPasteLaunchFacts(backgroundRestricted = true) to ("background_restricted" to true),
            AutoPasteLaunchFacts(standbyBucket = "rare") to ("standby_bucket" to "rare"),
        )
        for ((facts, only) in alone) {
            assertEquals("only ${only.first} is kept", mapOf(only), launched(facts).filterKeys { it in AutoPasteLaunchFacts.KEYS })
        }
        assertEquals(AutoPasteLaunchFacts.KEYS.toSet(), alone.map { it.second.first }.toSet())
    }

    @Test
    fun aSettingsChangeLeavesWithEveryValueASettingCanHold() {
        for (name in AppLaunchFacts.SETTING_NAMES) assertKept("setting", name)
        val values = AppLaunchFacts.settingsProjection(AppPreferencesState(), "local").values.filterIsInstance<String>() +
            AppLaunchFacts.settingsProjection(AppPreferencesState(), "local", "eg1-micro").values.filterIsInstance<String>() +
            AppLaunchFacts.settingsProjection(null, AppLaunchFacts.UNKNOWN).values.filterIsInstance<String>() +
            listOf("on", "off", "picked") + PolishContext.TOKENS +
            listOf(0.5f, 1.25f, 3.0f).map { it.toString() }
        for (value in values) {
            assertKept("from", value)
            assertKept("to", value)
        }
        assertKept(AppLaunchFacts.LOCAL_POLISH_MODEL, "s1-mini")
        assertKept(AppLaunchFacts.LOCAL_POLISH_MODEL, "eg1-micro")
        assertKept(AppLaunchFacts.LOCAL_POLISH_MODEL, AppLaunchFacts.UNKNOWN)
        assertNull(PayloadSanitizer.sanitizeValue(AppLaunchFacts.LOCAL_POLISH_MODEL, "hello"))
        assertNull(PayloadSanitizer.sanitizeValue("to", "hello"))
        assertNull(PayloadSanitizer.sanitizeValue("from", "1.25 seconds"))
    }

    @Test
    fun everyApiKeyTokenLeaves() {
        val verdicts = listOf(ProviderKeyCheck.Accepted, ProviderKeyCheck.NotApplicable, ProviderKeyCheck.Rejected(401), ProviderKeyCheck.Denied(403)) +
            PolishFailure.entries.map { ProviderKeyCheck.Unverified(it) }
        val outcomes = verdicts.map { ProviderDiscovery.Refused(it) } + ProviderDiscovery.Listed(emptyList(), 0L)
        for (outcome in outcomes) assertKept("result", ApiKeyTelemetry.keyCheckToken(outcome))
        for (result in ApiKeyTelemetry.CHANGE_RESULTS) assertKept("result", result)
        for (action in ApiKeyTelemetry.ACTIONS) assertKept("action", action)
        for (provider in Provider.entries) assertKept("provider", provider.name.lowercase())
    }

    @Test
    fun everyReviewPromptResultAndTheRateLinkLeave() {
        for (result in com.envi.wispr.about.ReviewPromptResult.entries) {
            val event = AnalyticsEvent.ReviewPromptRequested(result)
            assertEquals(mapOf("result" to result.wire), PayloadSanitizer.sanitizeProperties(event.properties()))
        }
        val heldWireReasons = setOf(
            "left_early", "never_quiet", "other_service", "failed_take",
            "busy", "model_question", "play_request_open", "auto_paste_unavailable",
        )
        assertEquals(heldWireReasons, com.envi.wispr.about.ReviewHeldReason.entries.map { it.wire }.toSet())
        for (reason in com.envi.wispr.about.ReviewHeldReason.entries) {
            assertEquals(mapOf("reason" to reason.wire), PayloadSanitizer.sanitizeProperties(AnalyticsEvent.ReviewPromptHeld(reason).properties()))
        }
        assertEquals(
            mapOf("reason" to "auto_paste_unavailable"),
            PayloadSanitizer.sanitizeProperties(AnalyticsEvent.ReviewPromptHeld(com.envi.wispr.about.ReviewHeldReason.AUTO_PASTE_UNAVAILABLE).properties()),
        )
        for (opened in listOf(true, false)) {
            assertEquals(mapOf("opened" to opened), PayloadSanitizer.sanitizeProperties(AnalyticsEvent.ReviewLinkOpened(opened).properties()))
            assertEquals(mapOf("opened" to opened), PayloadSanitizer.sanitizeProperties(AnalyticsEvent.ReviewNoticeOpened(opened).properties()))
        }
        for (result in com.envi.wispr.about.RatingNoticeResult.entries) {
            assertEquals(mapOf("result" to result.wire), PayloadSanitizer.sanitizeProperties(AnalyticsEvent.ReviewNoticeResult(result).properties()))
        }
    }

    /** #656: every earbud guidance event leaves with closed tokens only, and device names are dropped. */
    @Test
    fun everyEarbudGuidanceEventLeavesWithClosedTokensOnly() {
        val takeId = "0a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d"
        for (cause in com.envi.wispr.ui.EarbudRefusalCause.entries) {
            for (result in com.envi.wispr.ui.EarbudGuidanceNoticeResult.entries) {
                val event = AnalyticsEvent.EarbudGuidanceShown(takeId, cause, result)
                assertEquals(
                    mapOf("take_id" to takeId, "earbud_refusal_cause" to cause.wire, "result" to result.wire),
                    PayloadSanitizer.sanitizeProperties(event.properties()),
                )
            }
            for (action in com.envi.wispr.ui.EarbudGuidanceAction.entries) {
                val event = AnalyticsEvent.EarbudGuidanceOpened(cause, action)
                assertEquals(
                    mapOf("earbud_refusal_cause" to cause.wire, "action" to action.wire),
                    PayloadSanitizer.sanitizeProperties(event.properties()),
                )
            }
        }
        assertFalse(kept("earbud_refusal_cause", "Sam's AirPods Pro"))
        assertFalse(kept("action", "Sam's AirPods Pro"))
        assertFalse(kept("result", "Sam's AirPods Pro"))
    }

    /** #642 Track A: every onboarding permissions-left and accessibility-guide token passes; stray strings are dropped. */
    @Test
    fun onboardingPermissionsAndAccessibilityGuideEventsPassClosedSchema() {
        for (source in com.envi.wispr.ui.AccessibilityGuideSource.entries) {
            for (outcome in com.envi.wispr.ui.AccessibilityGuideOutcome.entries) {
                val event = AnalyticsEvent.OnboardingAccessibilityGuide(source, outcome, floatingGuide = true, shortcutOn = false)
                assertEquals(
                    mapOf<String, Any>(
                        "guide_source" to source.wire,
                        "guide_outcome" to outcome.wire,
                        "floating_guide" to true,
                        "a11y_shortcut_on" to false,
                    ),
                    PayloadSanitizer.sanitizeProperties(event.properties()),
                )
            }
        }
        assertNull(PayloadSanitizer.sanitizeValue("guide_source", "user_supplied"))
        assertNull(PayloadSanitizer.sanitizeValue("guide_outcome", "free_text"))
        assertNull(PayloadSanitizer.sanitizeValue("floating_guide", "true"))

        for (state in listOf(AutoPasteLaunchFacts.STATE_ON, AutoPasteLaunchFacts.STATE_OFF, AutoPasteLaunchFacts.STATE_SWITCHED_OFF)) {
            val row = AnalyticsEvent.OnboardingPermissionsLeft(
                exit = "later",
                micGranted = true,
                accessibilityGranted = state == AutoPasteLaunchFacts.STATE_ON,
                notificationsGranted = false,
                asked = "accessibility",
                serviceBound = false,
                autoPasteState = state,
            )
            val sanitized = PayloadSanitizer.sanitizeProperties(row.properties())
            assertEquals(false, sanitized["service_bound"])
            assertEquals(state, sanitized["auto_paste_state"])
        }
    }

    @Test
    fun theRefusalReasonsAndByteBucketsLeave() {
        AnalyticsEvent.DictationRefused.REASONS.forEach { assertKept("reason", it) }
        listOf(0L, 1L, 20L shl 20, 200L shl 20, 700L shl 20, 2L shl 30).forEach { assertKept("bytes_bucket", ModelDeliveryWorker.bytesBucket(it)) }
    }

    @Test
    fun theEmitSitesUseTheNamedValuesNotLiterals() {
        fun source(path: String) = File("src/main/java/com/envi/wispr/$path").readText()
        val owner = source("ui/DictationSessionCoordinator.kt")
        assertTrue(Regex("""DictationRefused\("""").find(owner) == null)
        // Since #329 the take's recorder stamps these values; the owner hands it the save's answer.
        val recorder = source("telemetry/TakeOutcomeRecorder.kt")
        assertTrue(recorder.contains("facts.liveState = if (forced) TakeFacts.LIVE_FORCED else TakeFacts.LIVE_READY"))
        assertTrue(recorder.contains("true -> TakeFacts.HISTORY_OK"))
        assertTrue(recorder.contains("false -> TakeFacts.HISTORY_FAILED"))
        assertTrue(recorder.contains("null -> TakeFacts.HISTORY_PENDING"))
        assertTrue(Regex("""changeSetting\("""").find(source("ui/AppViewModel.kt")) == null)
        val polish = source("providers/ui/PolishSettingsViewModel.kt")
        assertTrue(Regex("""SettingsChanged\("|ApiKeyChanged\([^)]*"|ApiKeyValidationCompleted\([^)]*"""").find(polish) == null)
    }

    // ---- the shapes

    @Test
    fun theSettingsFallbackShapeAdmitsOnlyTheProducersTokens() {
        val exception = PreferenceRead.Failed.exception(IOException("disk"))
        val timedOut = PreferenceRead.Failed(PreferenceRead.Failed.TIMED_OUT)
        val empty = PreferenceRead.Failed(PreferenceRead.Failed.COMPLETED_WITHOUT_VALUE)
        val starts = listOf(
            PreferenceStart(SettingsSnapshot(read = timedOut), TermsSnapshot(read = PreferenceRead.Fresh)),
            PreferenceStart(SettingsSnapshot(read = PreferenceRead.Fresh), TermsSnapshot(read = empty)),
            PreferenceStart(SettingsSnapshot(read = timedOut), TermsSnapshot(read = exception)),
        )
        val tokens = starts.map { it.fallbackToken()!! }
        assertEquals(listOf("settings:timed_out", "terms:completed_without_value", "both:timed_out:exception:IOException"), tokens)
        tokens.forEach { assertKept("settings_fallback", it) }
        // A caught class whose name lacks the Exception or Error suffix, and an anonymous one, still report.
        class StoreFailure : Exception()
        for (odd in listOf(StoreFailure(), object : RuntimeException() {})) {
            val token = PreferenceStart(SettingsSnapshot(read = PreferenceRead.Failed.exception(odd)), TermsSnapshot(read = PreferenceRead.Fresh)).fallbackToken()!!
            assertEquals("settings:exception:Exception", token)
            assertKept("settings_fallback", token)
        }
        for (bad in listOf("both:timed_out:exception:java.io.IOException", "settings:hello world", "settings:timed_out:timed_out", "both:timed_out", "settings:hello")) {
            assertNull(bad, PayloadSanitizer.sanitizeValue("settings_fallback", bad))
        }
    }

    @Test
    fun thePauseIsANumberAndOnlyAFailedReadIsAString() {
        assertEquals(1.5f, PayloadSanitizer.sanitizeValue("silence_pause_seconds", 1.5f))
        assertKept("silence_pause_seconds", AppLaunchFacts.UNKNOWN)
        assertNull(PayloadSanitizer.sanitizeValue("silence_pause_seconds", "1.5"))
    }
}
