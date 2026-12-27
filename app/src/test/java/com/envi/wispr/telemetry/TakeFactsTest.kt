package com.envi.wispr.telemetry

import com.envi.wispr.asr.AsrFailureReason
import com.envi.wispr.audio.AudioModeKind
import com.envi.wispr.audio.CommDeviceKind
import com.envi.wispr.audio.EarbudFacts
import com.envi.wispr.audio.EarbudFamily
import com.envi.wispr.audio.EarbudLink
import com.envi.wispr.audio.EarbudRequest
import com.envi.wispr.audio.WaitPeak
import com.envi.wispr.audio.InputRouteKind
import com.envi.wispr.audio.InputRouteReason
import com.envi.wispr.models.ModelManifest
import com.envi.wispr.polish.LocalPolishModel
import com.envi.wispr.polish.PolishPolicy
import com.envi.wispr.polish.PolishReason
import com.envi.wispr.polish.S1ControlSettings
import com.envi.wispr.settings.AppPreferencesState
import com.envi.wispr.paste.BubbleLook
import com.envi.wispr.ui.TerminalReason
import com.envi.wispr.ui.TriggerSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Observability contract (issue #176): the per-take facts holder builds the terminal row from exactly
 * what was measured, the capture-process integers map to pinned tokens, and the launch row's settings
 * projection is a literal. Nothing here may produce a sentence or a product name.
 */
class TakeFactsTest {
    @Test fun localObservationsReachAllThreeSinksAndNeverRideOnCloudOutcomes() {
        val facts = TakeFacts("t", TriggerSource.TILE)
        val diagnostics = com.envi.wispr.polish.LocalPolishDiagnostics(1, 200, 300, 400, 5, com.envi.wispr.polish.S1RuntimeKind.PORTABLE_CPU)
        val record = facts.recordPolish(PolishReason.LOCAL_TIMEOUT, 1000, 0, "local", diagnostics, 600, com.envi.wispr.device.DeviceTier.MID)
        val expected = mapOf(
            "polish_queue_ms" to 1L, "polish_generation_ms" to 200L,
            "polish_last_load_ms" to 300L, "polish_last_load_age_ms" to 400L,
            "polish_last_load_major_faults" to 5L, "polish_runtime" to "llama_cpp-portable-cpu",
            "polish_wait_ms" to 600L, "device_tier" to "MID",
        )
        for (row in listOf(facts.terminal(TerminalReason.COMPLETED).properties(), record.breadcrumb, record.defectData)) {
            val measured = row.filterKeys { it in expected }
            assertEquals(expected, measured)
            assertEquals(expected, PayloadSanitizer.sanitizeProperties(measured))
            for ((key, value) in measured) assertEquals(SentrySchema.Verdict.Keep(value!!), SentrySchema.judge(key, value))
        }
        for (key in expected.keys) assertNull("No dictated prose under $key", PayloadSanitizer.sanitizeValue(key, "send my private words"))
        facts.recordPolish(PolishReason.POLISHED, 20, 200, "cloud:GEMINI", diagnostics, 600, com.envi.wispr.device.DeviceTier.MID)
        assertEquals(emptyMap<String, Any?>(), facts.terminal(TerminalReason.COMPLETED).properties().filterKeys { it in expected })
    }

    /** #639: the mode is known at the freeze, so a take that fails before polish still says how it loaded its models. */
    @Test fun theMemoryModeRidesOnEveryEndingOfALocalPolishTakeAndNoOther() {
        val local = PolishPolicy.LocalS1(S1ControlSettings.DEFAULT)
        for ((saver, expected) in mapOf(true to "saver", false to "fast")) {
            val facts = TakeFacts("t", TriggerSource.TILE)
            facts.memoryMode = TakeFacts.memoryModeToken(local, saver)
            for (ending in listOf(TerminalReason.ASR_FAILED, TerminalReason.CANCELLED_PROCESSING, TerminalReason.COMPLETED)) {
                assertEquals(expected, facts.terminal(ending).properties()["memory_mode"])
            }
        }
        for (policy in listOf(PolishPolicy.Off, PolishPolicy.CloudUnconfigured)) assertNull(TakeFacts.memoryModeToken(policy, true))
    }

    @Test
    fun anUnmeasuredTakeReportsOnlyItsIdentityResultAndTrigger() {
        val facts = TakeFacts("0a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d", TriggerSource.ASSIST)
        val row = facts.terminal(TerminalReason.AUDIO_BIND_FAILED).properties().filterValues { it != null }
        assertEquals(
            mapOf("take_id" to "0a1b2c3d-4e5f-4a6b-8c7d-9e8f7a6b5c4d", "result" to "failed", "reason" to "AUDIO_BIND_FAILED", "trigger_source" to "assist"),
            row,
        )
    }

    @Test
    fun theSpeechFailureRidesOnlyOnAnAsrFailedEnding() {
        val facts = TakeFacts("t", TriggerSource.TILE)
        facts.asrFailure = AsrFailureReason.DECODE_FAILED
        assertEquals("DECODE_FAILED", facts.terminal(TerminalReason.ASR_FAILED).properties()["asr_failure_reason"])
        // The fact was written before a cancel won the take: the cancelled row must not carry it.
        assertNull(facts.terminal(TerminalReason.CANCELLED_PROCESSING).properties()["asr_failure_reason"])
    }

    /** #293: the polish outcome's four facts, its breadcrumb and its defect, from one call. MUTATIONS m3, m4. */
    @Test
    fun recordPolishWritesTheFourFactsAndAnswersTheBreadcrumbAndTheDefect() {
        val facts = TakeFacts("t", TriggerSource.TILE)
        val failed = facts.recordPolish(PolishReason.LOCAL_TIMEOUT, 2_500L, 7, "local")
        assertEquals("local", facts.polishProvider)
        assertEquals(PolishReason.LOCAL_TIMEOUT, facts.polishReason)
        assertEquals(2_500L, facts.polishMs)
        assertEquals(7, facts.polishStatus)
        assertEquals(
            mapOf("take_id" to "t", "polish_reason" to "LOCAL_TIMEOUT", "polish_ms" to 2_500L, "polish_provider" to "local"),
            failed.breadcrumb,
        )
        assertEquals(AppDefect.LocalPolishDeadline, failed.defect)
        assertEquals(mapOf("take_id" to "t", "polish_status" to 7), failed.defectData)
        assertNull("a polished take names no defect", facts.recordPolish(PolishReason.POLISHED, 900L, 0, "cloud:GEMINI").defect)
        assertEquals("cloud:GEMINI", facts.polishProvider)
    }

    /** #656: a refused earbud take has no live facts, so its row must say what the earbuds did. */
    @Test
    fun aRefusedEarbudTakeNamesItsEarbudsAndTheLastReportStands() {
        val facts = TakeFacts("t", TriggerSource.BUBBLE_TAP)
        val recorder = TakeOutcomeRecorder(facts, defect = { _, _ -> }, advance = { _, _ -> }, breadcrumb = { _, _, _ -> }, started = {})
        recorder.earbuds(EarbudFacts(family = EarbudFamily.AIRPODS_PRO, link = EarbudLink.CLASSIC))
        recorder.earbuds(
            EarbudFacts(
                EarbudFamily.AIRPODS_PRO, EarbudLink.CLASSIC, EarbudRequest.ACCEPTED, AudioModeKind.IN_CALL, true,
                CommDeviceKind.PHONE, true, InputRouteKind.PHONE, false, WaitPeak.ZERO,
            ),
        )
        assertEquals(
            mapOf(
                "take_id" to "t", "result" to "failed", "reason" to "CAPTURE_START_EARBUDS_REFUSED", "trigger_source" to "bubble_tap",
                "earbud_family" to "airpods_pro", "earbud_link" to "classic", "earbud_request" to "accepted",
                "earbud_audio_mode" to "in_call", "earbud_other_recorder" to true, "earbud_comm_device" to "phone",
                "earbud_reset" to true, "earbud_route" to "phone", "earbuds_left" to false,
                "earbud_wait_peak" to "zero",
            ),
            facts.terminal(TerminalReason.CAPTURE_START_EARBUDS_REFUSED).properties().filterValues { it != null },
        )
    }

    @Test
    fun everyMeasuredFactLandsUnderItsOwnKey() {
        val facts = TakeFacts("t", TriggerSource.BUBBLE_HOLD).apply {
            routeKind = InputRouteKind.BLUETOOTH; routeReason = InputRouteReason.PICKED; liveAfterMs = 340L; liveState = "forced"
            silenceStopStatus = "lost_after_ready"; captureTerminal = "silence"; recordingSeconds = 6.4; inputDevice = "picked"
            asrMs = 910L; asrChars = 43; peakAmplitude = 0.22f; polishProvider = "cloud:GEMINI"; polishReason = PolishReason.HTTP_KEY_REJECTED
            polishMs = 1200L; polishStatus = 400; historySave = "ok"
            settingsAnswerMs = 15L; matcherReadyMs = 22L; policyLoadedMs = 31L; admissionObservedMs = 8L; bindRequestedMs = 33L; liveReceivedMs = 260L
        }
        val row = facts.terminal(TerminalReason.COMPLETED).properties().filterValues { it != null }
        assertEquals(
            mapOf(
                "take_id" to "t", "result" to "completed", "trigger_source" to "bubble_hold",
                "route_kind" to "bluetooth", "route_reason" to "picked", "live_after_ms" to 340L, "live_state" to "forced",
                "silence_stop_status" to "lost_after_ready", "capture_terminal" to "silence", "recording_s" to 6.4, "input_device" to "picked",
                "asr_ms" to 910L, "asr_chars" to 43, "peak_amplitude" to 0.22f, "polish_provider" to "cloud:GEMINI",
                "polish_reason" to "HTTP_KEY_REJECTED", "polish_ms" to 1200L, "polish_status" to 400, "history_save" to "ok",
                // #258: the pre-capture chain, each under its own key.
                "settings_answer_ms" to 15L, "matcher_ready_ms" to 22L, "policy_loaded_ms" to 31L, "admission_observed_ms" to 8L,
                "bind_requested_ms" to 33L, "live_received_ms" to 260L,
            ),
            row,
        )
        assertFalse("a completed take carries no reason", row.containsKey("reason"))
    }

    @Test
    fun theCaptureProcessIntegersMapToPinnedTokens() {
        assertEquals(listOf("off", "preparing", "ready", "unavailable_before_ready", "lost_after_ready", "unknown"), (0..5).map(TakeFacts::silenceStatusToken))
        assertEquals(listOf("still_running", "max_duration", "manual", "failure", "silence", "manual", "failure"), (0..6).map(TakeFacts::captureEndingToken))
        assertEquals("auto", TakeFacts.inputDeviceToken("auto"))
        assertEquals("picked", TakeFacts.inputDeviceToken("7|Saurabh's AirPods Pro"))
    }

    @Test
    fun theLaunchSettingsProjectionIsALiteralAndNeverThePickedProductName() {
        val state = AppPreferencesState(
            fillerRemovalEnabled = true, emojiFormatterEnabled = false, spokenPunctuationEnabled = true, autoCopyToClipboard = false,
            restoreClipboardAfterPaste = true, smartInsertionEnabled = false, autoStopOnSilenceEnabled = true, silencePauseSeconds = 2.5f,
            inputDevicePick = "7|Saurabh's AirPods Pro", keepEarbudsReady = true, dynamicColorEnabled = true,
            bubbleLook = BubbleLook.DEFAULT,
        )
        assertEquals(
            mapOf(
                "filler_removal" to "on", "emoji_formatter" to "off", "spoken_punctuation" to "on", "auto_copy_to_clipboard" to "off",
                "restore_clipboard_after_paste" to "on", "smart_insertion" to "off", "auto_stop_on_silence" to "on", "silence_pause_seconds" to 2.5f,
                "input_device" to "picked", "keep_earbuds_ready" to "on", "dynamic_color" to "on",
                "bubble_look" to BubbleLook.DEFAULT.name.lowercase(), "polish_policy" to "local", "local_polish_model" to "s1-mini",
                "speech_engine" to "parakeet",
            ),
            AppLaunchFacts.settingsProjection(state, "local"),
        )
        assertEquals(
            "eg1-micro",
            AppLaunchFacts.settingsProjection(state, "local", "eg1-micro")["local_polish_model"],
        )
    }

    @Test
    fun anUnreadablePreferencesStoreProjectsEverySettingAsUnknown() {
        val projection = AppLaunchFacts.settingsProjection(null, "unknown")
        assertEquals(15, projection.size)
        assertEquals(setOf("unknown"), projection.values.toSet())
    }

    @Test
    fun modelsReadyRequiresSelectedLocalPolishDescriptorNotMerelyAnyInstalledLocalModel() {
        assertFalse(
            AppLaunchFacts.isModelsReady(LocalPolishModel.EG1_MICRO) {
                it == ModelManifest.parakeet || it == ModelManifest.s1
            },
        )
        assertTrue(
            AppLaunchFacts.isModelsReady(LocalPolishModel.EG1_MICRO) {
                it == ModelManifest.parakeet || it == ModelManifest.eg1Micro
            },
        )
        assertFalse(
            AppLaunchFacts.isModelsReady(null) {
                it == ModelManifest.parakeet || it == ModelManifest.s1
            },
        )
    }

    /** #644: which engine was asked for, which ran, why, and where the time went. MUTATION: drop a field or an allowed value. */
    @Test fun theSpeechRunLandsUnderItsOwnKeysAndPassesBothFilters() {
        fun row(facts: TakeFacts, ending: TerminalReason) =
            facts.terminal(ending).properties().filter { (key, value) -> value != null && (key.startsWith("asr_")) }
        val facts = TakeFacts("t", TriggerSource.TILE).apply { asrModelRequested = "cohere-small" }
        for (ending in listOf(TerminalReason.ASR_PROCESS_DIED, TerminalReason.ASR_PROCESS_UNRESPONSIVE)) {
            assertEquals("no answer still names the engine asked for", mapOf("asr_model_requested" to "cohere-small"), row(facts, ending))
        }
        val starts = com.envi.wispr.asr.SpeechRunFacts.Start.entries
        val fallbacks = com.envi.wispr.asr.SpeechRunFacts.Fallback.entries
        for (start in starts) for (fallback in fallbacks) {
            facts.speechRun = com.envi.wispr.asr.SpeechRunFacts("parakeet-ultra", start, fallback, 1200L, 430L, 1, 0)
            val expected = mapOf<String, Any?>(
                "asr_model_requested" to "cohere-small", "asr_model_id" to "parakeet-ultra", "asr_fallback" to fallback.wire,
                "asr_start" to start.wire, "asr_load_ms" to 1200L, "asr_decode_ms" to 430L, "asr_repeat_stops" to 1, "asr_limit_hits" to 0,
            )
            assertEquals(expected, row(facts, TerminalReason.COMPLETED))
            assertEquals(expected, PayloadSanitizer.sanitizeProperties(expected))
        }
        for (key in listOf("asr_model_requested", "asr_model_id", "asr_fallback", "asr_start")) {
            assertNull("No dictated prose under $key", PayloadSanitizer.sanitizeValue(key, "send my private words"))
        }
    }
}
