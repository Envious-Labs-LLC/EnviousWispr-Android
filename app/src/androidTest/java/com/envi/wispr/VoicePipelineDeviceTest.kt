package com.envi.wispr

import android.app.ActivityManager
import android.app.NotificationManager
import android.app.UiAutomation
import android.content.ClipboardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.core.app.NotificationManagerCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.envi.wispr.asr.AsrService
import com.envi.wispr.asr.AsrProbeEvents
import com.envi.wispr.asr.AsrRequest
import com.envi.wispr.asr.SpeechModelKeepAlive
import com.envi.wispr.asr.IAsrCallback
import com.envi.wispr.asr.IAsrService
import com.envi.wispr.debug.DebugLogger
import com.envi.wispr.history.EnviousWisprDatabase
import com.envi.wispr.history.TranscriptEntity
import com.envi.wispr.insertion.InsertionResults
import com.envi.wispr.models.ModelSwapGate
import com.envi.wispr.models.ModelBootstrapApplication
import com.envi.wispr.paste.PasteAccessibilityService
import com.envi.wispr.polish.IPolishCallback
import com.envi.wispr.polish.IPolishService
import com.envi.wispr.polish.PolishOutcome
import com.envi.wispr.polish.PolishPolicy
import com.envi.wispr.polish.S1ControlSettings
import com.envi.wispr.polish.PolishService
import com.envi.wispr.providers.PolishMode
import com.envi.wispr.providers.ProviderConfigurationRepository
import com.envi.wispr.cleanup.CleanupOptions
import com.envi.wispr.asr.ParakeetEngine
import com.envi.wispr.recovery.FrozenRecoveryContext
import com.envi.wispr.recovery.RecoveryAudioStore
import com.envi.wispr.recovery.RecoveryClaimRelease
import com.envi.wispr.recovery.RecoveryDisposition
import com.envi.wispr.recovery.RecoveryFrameLimits
import com.envi.wispr.recovery.RecoveryRecordPhase
import com.envi.wispr.recovery.RecoveryRecordRef
import com.envi.wispr.recovery.RecoveryReservationClose
import com.envi.wispr.recovery.RecoveryStoreFailure
import com.envi.wispr.recovery.RecoveryStoreResult
import com.envi.wispr.ui.SettingsActivity
import com.envi.wispr.settings.AppPreferences
import com.envi.wispr.settings.SpeechModelUnload
import com.envi.wispr.shortcuts.DictationNotificationController
import com.envi.wispr.ui.DictationSessionService
import com.envi.wispr.vocabulary.BuiltinVocabulary
import com.envi.wispr.vocabulary.CustomTermRecord
import com.envi.wispr.vocabulary.CustomTermRepository
import com.envi.wispr.vocabulary.StructuredTermRestorer
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The heart on a real device, driven the way the side button drives it (#161, REF-09).
 *
 * PRODUCT OUTCOME rows: [aSideButtonTakeLandsInTheFocusedEditorExactlyOnce] (when it fails, the user's
 * words did not reach the field they were typing in, or reached it twice), [aTakeStartedInAAndFocusMovedToBInsertsNowhereAndKeepsTheWordsOnTheClipboard]
 * (the words reached a field the user had left, or the wrong field), [aDictationWithNoFieldToInsertIntoIsNotReportedToTheUserAsAFailure]
 * (an ordinary tile dictation is reported as broken), and [transcribesThenPolishesWithSavedCustomWords]
 * (the polish limb drops the user's own spellings), and [aSilenceStoppedTakeLandsInTheFocusedEditorExactlyOnce]
 * (with stop-on-silence on, a take the user simply stops talking in never ends, or its words do not land).
 *
 * [cancellingSpeechLeavesTheEditorEmptyAndTheNextTakeInsertsOnce] protects Cancel followed by a fresh take.
 *
 * Every wait here is on a signal the SUBJECT fires, never elapsed time: the session owner's phase writes
 * (`DictationSurfaceState`, read through an `OnSharedPreferenceChangeListener`), the History row the
 * owner finalises (`TranscriptDao.observeAll`), the driver's audio-done broadcast, the rig's ordered
 * focus answer, and `AudioTrack.onMarkerReached` for speaker playback. The one poll left is the polish
 * row's wait on `isLocalModelReady`, a binder property with no completion callback, stated here rather
 * than hidden.
 *
 * AUDIO ARRIVES FROM OUTSIDE. `-e audio external` (the default): the row publishes `driver_phase=READY`
 * on the instrumentation stream with the reserved code [DRIVER_READY_STATUS] once it has seen LISTENING
 * and finished staging; the driver (`scripts/uat/wispr_eyes.py` `run_device_test`) then feeds the audio
 * and sends [ACTION_EXTERNAL_AUDIO_DONE] carrying this run's `-e driver_token`; the row waits for it, then
 * stops the take. `-e audio speaker` plays the cached fixture through the phone's speaker instead, for a
 * phone with no driver present. The editor's text is the rig's own receipt file, read from the test
 * package's storage with `run-as`, an oracle this process did not write.
 */
@RunWith(AndroidJUnit4::class)
class VoicePipelineDeviceTest {
    companion object {
        /** The no-field host window, as the system focus log names it (#331). */
        const val NO_FIELD_HOST_WINDOW = "com.envi.wispr.test/com.envi.wispr.PasteTargetActivity"
        const val SURFACE_STATE_PREFERENCES = "dictation_surface_state"
        const val SURFACE_STATE_PHASE = "phase"
        const val ARG_AUDIO = "audio"
        const val AUDIO_EXTERNAL = "external"
        const val AUDIO_SPEAKER = "speaker"
        const val ARG_DRIVER_TOKEN = "driver_token"
        const val ARG_EXPECTED_FINAL = "expected_final"
        const val DRIVER_PHASE_KEY = "driver_phase"

        /** A result code no runner uses; the driver treats a bundle with this code and `driver_phase=READY` as control, never a verdict. */
        const val DRIVER_READY_STATUS = 161
        const val ACTION_EXTERNAL_AUDIO_DONE = "com.envi.wispr.debug.EXTERNAL_AUDIO_DONE"

        /**
         * The WHOLE text the editor must hold after the driver's default sentence, a literal: the speech
         * engine's own terminal period and the insertion's trailing space at the end of an empty field
         * (`InsertionText`). Never derived from the sentence. `-e expected_final` overrides it, and the
         * speaker path REQUIRES it because the cached fixture's words are the caller's.
         */
        const val EXPECTED_TEXT = "The quarterly marker sentence lands tomorrow. "
        const val TEST_PACKAGE = "com.envi.wispr.test"

        /** The owner's terminal statuses for a take that produced words: inserted, or kept on the clipboard. */
        val FINAL_STATUSES = setOf(TranscriptEntity.STATUS_COMPLETED, TranscriptEntity.STATUS_INSERTION_INTERRUPTED)
    }

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val arguments: Bundle get() = InstrumentationRegistry.getArguments()
    private val fixturePath = File(context.cacheDir, "enviouswispr-uat.pcm").path

    // ---- the polish limb ---------------------------------------------------------------------------------

    @Test
    fun transcribesThenPolishesWithSavedCustomWords() {
        // ASSERTED, never assumed (#215): an assumption is reported as a pass by a bare run, so this row read
        // green wherever nobody had staged its fixture.
        assertTrue(
            "The real-model fixture is missing at $fixturePath: stage it with wispr_eyes.stage_uat_fixture(sentence); " +
                "a skipped row is not a pass",
            File(fixturePath).isFile,
        )
        // The saved USER term, read alone, before anything is merged with built-ins: a built-in of the same
        // spelling must never stand in for the founder's own data. The exact `Prerequisite:` prefix is what
        // the harness door reports as NOT RUN (#215, #225).
        val userTerms = runBlocking { CustomTermRepository(context).list() }.map(CustomTermRecord::term)
        assertTrue(
            "Prerequisite: the saved custom name 'Saurabh' is not in this device's dictionary, so the row cannot judge " +
                "saved spellings here (it is the founder's phone's data)",
            userTerms.any { it.spelling == "Saurabh" },
        )
        val savedNameTerm = userTerms.first { it.spelling == "Saurabh" }
        assertTrue(
            "Prerequisite: the saved custom name 'Saurabh' has no aliases configured, so restoration cannot be verified",
            savedNameTerm.aliases.isNotEmpty(),
        )
        val (asr, asrConnection) = bind<IAsrService>(AsrService::class.java) { IAsrService.Stub.asInterface(it) }
        val (polish, polishConnection) = bind<IPolishService>(PolishService::class.java) { IPolishService.Stub.asInterface(it) }
        try {
            polish.warmUpWithPolicy(PolishPolicy.LocalS1(S1ControlSettings.DEFAULT))
            // A binder property with no completion callback: the one poll in this file, bounded.
            val deadline = System.currentTimeMillis() + 30_000
            while (!polish.isLocalModelReady && System.currentTimeMillis() < deadline) Thread.sleep(250)
            assertTrue("S1-mini did not become ready: ${polish.localModelStatus()}", polish.isLocalModelReady)

            val terms = BuiltinVocabulary.withUserTerms(userTerms)
            val matcher = StructuredTermRestorer.compile(terms)

            val asrFinished = CountDownLatch(1)
            var rawText = ""
            var asrError = ""
            asr.transcribeFile(fixturePath, object : IAsrCallback.Stub() {
                override fun onResult(text: String?) {
                    rawText = text.orEmpty()
                    asrFinished.countDown()
                }

                override fun onError(message: String?) {
                    asrError = message.orEmpty()
                    asrFinished.countDown()
                }

                // Never answered on the legacy request (#176): the legacy transaction keeps onError.
                override fun onFailure(reason: Int, detail: String?) {
                    asrError = "typed failure $reason on a legacy request"
                    asrFinished.countDown()
                }

                override fun onEngineResult(text: String?, modelId: String?, start: String?, fallback: String?, loadMs: Long, decodeMs: Long, repeatStops: Int, limitHits: Int) = onFailure(-1, null)
                override fun onEngineFailure(reason: Int, detail: String?, modelId: String?, start: String?, fallback: String?, loadMs: Long) = onFailure(reason, detail)
            })
            assertTrue("ASR callback timed out", asrFinished.await(30, TimeUnit.SECONDS))
            assertTrue("ASR returned no text: $asrError", rawText.isNotBlank())
            // Verify custom-name restoration is genuinely exercised (#225): raw ASR must carry a saved alias
            // rather than already spelling 'Saurabh', and matcher.restore(rawText) must restore it before polish.
            assertTrue(
                "Raw ASR transcript already contained canonical 'Saurabh', so restoration was not exercised: $rawText",
                !rawText.contains("Saurabh"),
            )
            assertTrue(
                "Raw ASR transcript did not contain any saved alias for 'Saurabh' (${savedNameTerm.aliases}): $rawText",
                savedNameTerm.aliases.any { alias -> rawText.contains(alias, ignoreCase = true) },
            )
            val restoredBeforePolish = matcher.restore(rawText)
            assertTrue(
                "Saved name 'Saurabh' was not restored before polish: $restoredBeforePolish",
                restoredBeforePolish.contains("Saurabh"),
            )

            val polishFinished = CountDownLatch(1)
            var polishedText = ""
            var engine = ""
            var latencyMs = -1L
            polish.polishRequest(1L, restoredBeforePolish, true, true, false, PolishPolicy.LocalS1(S1ControlSettings.DEFAULT), object : IPolishCallback.Stub() {
                override fun onOutcome(outcome: PolishOutcome?) {
                    polishedText = matcher.restore(outcome?.text.orEmpty())
                    engine = outcome?.engine.orEmpty()
                    latencyMs = outcome?.latencyMs ?: -1L
                    polishFinished.countDown()
                }
            })
            assertTrue("Polish callback timed out", polishFinished.await(30, TimeUnit.SECONDS))
            assertTrue("Unexpected engine: $engine", engine.startsWith("S1-mini by Superwhisper"))
            assertTrue("Saved product spelling was not applied: $polishedText", polishedText.contains("EnviousWispr"))
            assertTrue("Saved name spelling was not applied: $polishedText", polishedText.contains("Saurabh"))
            DebugLogger.log(
                "VoicePipelineDeviceTest",
                "rawChars=${rawText.length} engine=$engine latencyMs=$latencyMs polishedChars=${polishedText.length}"
            )
        } finally {
            runCatching { context.unbindService(asrConnection) }
            runCatching { context.unbindService(polishConnection) }
        }
    }

    // ---- the heart, driven like the side button ----------------------------------------------------------

    /**
     * REVERT: write the text twice, or disable the editor write (the row fails even though the owner's
     * log lines remain), or judge success from the caret.
     */
    @Test
    fun aSideButtonTakeLandsInTheFocusedEditorExactlyOnce() {
        val expected = expectedFinal()
        val run = SideButtonRun()
        startRig(twoFields = false)
        run.recordOneTake(stage = {})
        val row = run.awaitFinalRow()
        val text = receipt(PasteTargetActivity.RECEIPT_NAME)
        assertEquals("the editor's whole text is the literal expectation", expected, text)
        assertEquals("the words appear exactly once", 1, occurrences(text, expected.trim()))
        assertEquals("the owner recorded the commit route", InsertionResults.COMMITTED, row.insertionResult)
        DebugLogger.log("VoicePipelineDeviceTest", "sideButtonTake chars=${text.length} result=${row.insertionResult}")
    }

    /**
     * Product Outcome: Cancel during actual speech processing, then dictate again into the same editor.
     * Run each selected row through the external driver in its own instrumentation process. The driver
     * feeds one fixed sentence at every READY; the prior-hold row first accepts a real extra take.
     * REVERT: omit cancellation, keep a model without an earned hold, unload an earned hold, ignore
     * Immediately, accept the abandoned result, or duplicate the next write: the matching assertion fails.
     * Native termination is qualified separately; these rows check actual owner lifetime and the editor.
     */
    @Test
    fun cancellingSpeechLeavesTheEditorEmptyAndTheNextTakeInsertsOnce() =
        cancelSpeechThenDictateAgain(CancelResidency.NO_PRIOR_HOLD)

    @Test
    fun cancellingSpeechPreservesAnEarlierAcceptedHoldAndTheNextTakeInsertsOnce() =
        cancelSpeechThenDictateAgain(CancelResidency.PRIOR_ACCEPTED_HOLD)

    @Test
    fun cancellingSpeechWithImmediateUnloadReleasesTheModelAndTheNextTakeInsertsOnce() =
        cancelSpeechThenDictateAgain(CancelResidency.IMMEDIATELY)

    /** Harness Contract: a failing post-Stop observation must not leave a take or phase observer behind. */
    @Test
    fun aFailedRecorderPostStopAssertionStillCancelsAndClosesItsObservers() =
        cancelSpeechThenDictateAgain(CancelResidency.ASSERTION_FAILURE_CONTROL)

    private enum class CancelResidency { NO_PRIOR_HOLD, PRIOR_ACCEPTED_HOLD, IMMEDIATELY, ASSERTION_FAILURE_CONTROL }

    private fun cancelSpeechThenDictateAgain(residency: CancelResidency) {
        val policy = ProviderConfigurationRepository(context)
        val savedMode = policy.loadMode()
        val preferences = AppPreferences(context)
        val savedPreferences = runBlocking { preferences.authoritativeState.first() }
        val unload = when (residency) {
            CancelResidency.NO_PRIOR_HOLD, CancelResidency.PRIOR_ACCEPTED_HOLD, CancelResidency.ASSERTION_FAILURE_CONTROL -> SpeechModelUnload.NEVER
            CancelResidency.IMMEDIATELY -> SpeechModelUnload.IMMEDIATELY
        }
        try {
            awaitNoSessionService()
            // The selected-method driver restarts main. Refuse a borrowed earlier hold rather than
            // manufacturing model-use notifications or hiding a reset in this product-outcome row.
            assertRecorderHold(held = false, earned = false)
            policy.setMode(PolishMode.OFF)
            assertEquals(PolishMode.OFF, policy.loadMode())
            runBlocking {
                preferences.setAutoStopOnSilenceEnabled(false)
                preferences.setSpeechModelUnload(unload)
            }
            val applied = runBlocking {
                withTimeoutOrNull(5_000) { preferences.authoritativeState.first { it.speechModelUnload == unload } }
            }
            assertTrue("the requested unload choice did not persist before the take (staging)", applied != null)
            assertFalse(checkNotNull(applied).autoStopOnSilenceEnabled)
            startRig(twoFields = false)
            AsrProbeEvents(context).use { events ->
                events.register(5_000)
                val expected = expectedFinal()
                val priorModel = when (residency) {
                    CancelResidency.NO_PRIOR_HOLD, CancelResidency.IMMEDIATELY, CancelResidency.ASSERTION_FAILURE_CONTROL -> null
                    CancelResidency.PRIOR_ACCEPTED_HOLD -> {
                        val prior = SideButtonRun()
                        val take = recordIdentifiedTake(prior)
                        val row = awaitRecorderRow(prior)
                        assertEquals(take, row.takeId)
                        assertEquals(InsertionResults.COMMITTED, row.insertionResult)
                        assertEquals("the prior take must actually insert before it can earn a hold", expected, receipt(PasteTargetActivity.RECEIPT_NAME))
                        awaitNoSessionService()
                        assertRecorderHold(held = true, earned = true)
                        // Real accepted-before-Cancel control: this complete inserted take supplies the
                        // production result_received marker. The same staging guard must reject it.
                        val acceptedWindow = prior.closeAcceptanceObservation()
                        prior.cancelAfterStopAndAwaitIdle()
                        val rejected = runCatching { requireUnacceptedRecorderSpeech(acceptedWindow) }.exceptionOrNull()
                        assertTrue("the accepted-before-Cancel control did not fail staging", rejected is RecorderSpeechAlreadyAccepted)
                        awaitNoSessionService()
                        assertEquals(expected, receipt(PasteTargetActivity.RECEIPT_NAME))
                        assertRecorderHold(held = true, earned = true)
                        recorderModel(events.await("encoder", 15_000) { it.getString("take") == take })
                    }
                }
                val beforeCancel = when (residency) {
                    CancelResidency.NO_PRIOR_HOLD, CancelResidency.IMMEDIATELY, CancelResidency.ASSERTION_FAILURE_CONTROL -> ""
                    CancelResidency.PRIOR_ACCEPTED_HOLD -> expected
                }
                val first = SideButtonRun()
                val abandonedTake = recordIdentifiedTake(first)
                var observedEncoder: JSONObject? = null
                val postStopFailure = runCatching {
                    withRecorderPostStopCleanup(first) {
                        val active = events.await("encoder", 15_000) { it.getString("take") == abandonedTake }
                        observedEncoder = active
                        // Read actual application state; never manufacture successful-use notifications.
                        when (residency) {
                            CancelResidency.NO_PRIOR_HOLD -> assertRecorderHold(held = true, earned = false)
                            CancelResidency.PRIOR_ACCEPTED_HOLD -> {
                                assertRecorderHold(held = true, earned = true)
                                assertEquals("the accepted hold did not retain the actual model", priorModel, recorderModel(active))
                            }
                            CancelResidency.IMMEDIATELY -> assertRecorderHold(held = false, earned = false)
                            CancelResidency.ASSERTION_FAILURE_CONTROL -> {
                                try { assertRecorderHold(held = false, earned = false) }
                                catch (expectedFailure: AssertionError) { throw RecorderHoldProbeFailure(expectedFailure) }
                                throw AssertionError("the deliberately wrong post-Stop hold assertion did not fail")
                            }
                        }
                        first.cancelAfterStopAndAwaitIdle()
                    }
                }.exceptionOrNull()
                if (residency == CancelResidency.ASSERTION_FAILURE_CONTROL) {
                    assertTrue("the controlled assertion did not reach its guarded failure path", postStopFailure is RecorderHoldProbeFailure)
                    assertTrue("cleanup after the controlled failure also failed", checkNotNull(postStopFailure).suppressed.isEmpty())
                } else postStopFailure?.let { throw it }
                val active = checkNotNull(observedEncoder)
                // Cancel has completed on main. The complete, take-bracketed marker window rejects a
                // speech answer that already won; a historical encoder or earlier hold cannot mask it.
                requireUnacceptedRecorderSpeech(first.closeAcceptanceObservation())
                val request = AsrProbeEvents.number(active, "request")
                val pid = AsrProbeEvents.number(active, "pid")
                val generation = AsrProbeEvents.number(active, "generation")
                val retired = events.await("retired", 5_000) {
                    it.getString("take") == abandonedTake && AsrProbeEvents.number(it, "request") == request && AsrProbeEvents.number(it, "pid") == pid
                }
                assertEquals("the recorder Cancel did not cancel its actual speech request", true, retired.get("cancelled"))
                assertEquals(AsrRequest.Retirement.BODY_COMPLETED.name, retired.getString("outcome"))
                assertEquals("cancelled words changed the editor", beforeCancel, receipt(PasteTargetActivity.RECEIPT_NAME))
                awaitNoSessionService()
                val callbacksAfterCancel = first.phaseCallbacksAfterMainBarrier()
                when (residency) {
                    CancelResidency.NO_PRIOR_HOLD, CancelResidency.IMMEDIATELY, CancelResidency.ASSERTION_FAILURE_CONTROL -> {
                        assertRecorderHold(held = false, earned = false)
                        events.await("owner_retired", 5_000) {
                            AsrProbeEvents.number(it, "pid") == pid && AsrProbeEvents.number(it, "generation") == generation
                        }
                    }
                    CancelResidency.PRIOR_ACCEPTED_HOLD -> assertRecorderHold(held = true, earned = true)
                }
                if (residency == CancelResidency.NO_PRIOR_HOLD) {
                    first.cancelAfterStopAndAwaitIdle() // Repeating the ordinary Cancel after retirement remains inert.
                    assertEquals(beforeCancel, receipt(PasteTargetActivity.RECEIPT_NAME))
                    awaitNoSessionService()
                }
                val second = SideButtonRun()
                val nextTake = recordIdentifiedTake(second)
                val row = awaitRecorderRow(second)
                assertEquals("the complete next take must land once", beforeCancel + expected, receipt(PasteTargetActivity.RECEIPT_NAME))
                assertEquals(InsertionResults.COMMITTED, row.insertionResult)
                assertEquals(nextTake, row.takeId)
                assertTrue("the replacement row reused the abandoned identity", row.takeId != abandonedTake)
                val next = events.await("encoder", 15_000) { it.getString("take") == nextTake }
                when (residency) {
                    CancelResidency.NO_PRIOR_HOLD, CancelResidency.IMMEDIATELY, CancelResidency.ASSERTION_FAILURE_CONTROL -> assertTrue(
                        "an unretained cancelled owner was reused", recorderModel(next) != recorderModel(active),
                    )
                    CancelResidency.PRIOR_ACCEPTED_HOLD -> assertEquals(
                        "the accepted earlier hold did not preserve healthy reuse", priorModel, recorderModel(next),
                    )
                }
                awaitNoSessionService()
                when (residency) {
                    CancelResidency.NO_PRIOR_HOLD, CancelResidency.PRIOR_ACCEPTED_HOLD, CancelResidency.ASSERTION_FAILURE_CONTROL -> assertRecorderHold(held = true, earned = true)
                    CancelResidency.IMMEDIATELY -> {
                        assertRecorderHold(held = false, earned = false)
                        events.await("owner_retired", 5_000) {
                            AsrProbeEvents.number(it, "pid") == AsrProbeEvents.number(next, "pid") &&
                                AsrProbeEvents.number(it, "generation") == AsrProbeEvents.number(next, "generation")
                        }
                    }
                }
                if (residency == CancelResidency.ASSERTION_FAILURE_CONTROL) {
                    assertEquals("the next owner did not publish its ending", "IDLE", second.phaseNow())
                    assertTrue("the next take did not deliver a real phase callback", second.phaseCallbacksAfterMainBarrier() > 0)
                    assertEquals("an old ordinary or cleanup phase observer remained registered", callbacksAfterCancel, first.phaseCallbacksAfterMainBarrier())
                }
                val rows = runBlocking { EnviousWisprDatabase.get(context).transcriptDao().observeAll().first() }
                assertFalse("the abandoned take returned to History", rows.any { it.takeId == abandonedTake })
            }
        } finally {
            try { runBlocking { preferences.setSpeechModelUnload(savedPreferences.speechModelUnload) } }
            finally {
                try { runBlocking { preferences.setAutoStopOnSilenceEnabled(savedPreferences.autoStopOnSilenceEnabled) } }
                finally { policy.setMode(savedMode) }
            }
        }
    }

    private class RecorderHoldProbeFailure(cause: AssertionError) : AssertionError("deliberately wrong hold assertion") {
        init { initCause(cause) }
    }

    private class RecorderSpeechAlreadyAccepted : AssertionError("NOT STAGED: this take's speech answer was accepted before Cancel")

    private fun requireUnacceptedRecorderSpeech(markers: List<String>) {
        if ("result_received" in markers) throw RecorderSpeechAlreadyAccepted()
    }

    private fun <T> withRecorderPostStopCleanup(run: SideButtonRun, body: () -> T): T = try { body() } catch (failure: Throwable) {
        try { run.cancelAfterStopAndAwaitIdle() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
        throw failure
    }

    private fun assertRecorderHold(held: Boolean, earned: Boolean) {
        var observed: Pair<Boolean, SpeechModelKeepAlive.Deadline?>? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            observed = ModelBootstrapApplication.speechKeepAlive(context)?.let { it.holding to it.currentDeadline }
        }
        // Assert off main, including the deliberate failure control; the main callback only reads.
        val actual = checkNotNull(observed)
        assertEquals("actual application speech binding", held, actual.first)
        assertEquals("actual accepted-transcript hold", if (earned) SpeechModelKeepAlive.Deadline.Forever else null, actual.second)
    }

    private fun recorderModel(event: JSONObject): Triple<Long, Long, Long> = Triple(
        AsrProbeEvents.number(event, "pid"), AsrProbeEvents.number(event, "generation"), AsrProbeEvents.number(event, "model"),
    )

    private fun recordIdentifiedTake(run: SideButtonRun): String {
        var take: String? = null
        run.recordOneTake(stage = {
            val draft = runBlocking {
                withTimeoutOrNull(15_000) {
                    EnviousWisprDatabase.get(context).transcriptDao().observeAll().first { rows ->
                        rows.any { it.createdAtMs >= run.startedAtMs && it.status == TranscriptEntity.STATUS_DRAFT }
                    }.single { it.createdAtMs >= run.startedAtMs && it.status == TranscriptEntity.STATUS_DRAFT }
                }
            }
            take = draft?.takeId
            assertTrue("the recorder did not publish its own draft/take identity before Stop", !take.isNullOrBlank())
            run.openAcceptanceObservation()
        })
        return checkNotNull(take)
    }

    private fun awaitRecorderRow(run: SideButtonRun): TranscriptEntity = try { run.awaitFinalRow() } catch (failure: Throwable) {
        try { run.cancelAfterStopAndAwaitIdle() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
        throw failure
    }

    /**
     * Stop-on-silence, end to end (#239, REF-06): the setting on, the audio in, NO stop sent. The take must end
     * by itself, and the capture process's own ending line must name silence; the words must land in the
     * focused editor exactly once by the commit route. A take silence never ends fails "silence did not end
     * this take" and is ended by the row's cleanup. Replaces `SilenceStopEndToEndDeviceTest`, which slept and
     * asserted nothing.
     * REVERT: start capture with auto-stop off (`CaptureSessionController`, `preferences.autoStopOnSilence`
     * to `false`); the row fails by that name. Or send the manual stop: the cause assertion fails.
     */
    @Test
    fun aSilenceStoppedTakeLandsInTheFocusedEditorExactlyOnce() {
        val expected = expectedFinal()
        val preferences = AppPreferences(context)
        val saved = runBlocking { preferences.authoritativeState.first().autoStopOnSilenceEnabled }
        try {
            // The owner reads its settings when its Service is created, and a Service is built per take; so the
            // write below reaches the take only if no session Service is alive to have read them already.
            awaitNoSessionService()
            runBlocking { preferences.setAutoStopOnSilenceEnabled(true) }
            val run = SideButtonRun()
            startRig(twoFields = false)
            run.recordOneTake(stage = {}, stopByUser = false)
            run.ownTheVerdict {
                val row = run.awaitFinalRow("silence did not end this take")
                val endings = run.captureEndings()
                assertEquals("one capture ending for this take: $endings", 1, endings.size)
                assertTrue("the take ended, but the capture process never logged a silence ending: $endings", endings.single().contains("Stopped by silence."))
                val text = receipt(PasteTargetActivity.RECEIPT_NAME)
                assertEquals("the editor's whole text is the literal expectation", expected, text)
                assertEquals("the words appear exactly once", 1, occurrences(text, expected.trim()))
                assertEquals("the owner recorded the commit route", InsertionResults.COMMITTED, row.insertionResult)
                DebugLogger.log("VoicePipelineDeviceTest", "silenceStoppedTake chars=${text.length} result=${row.insertionResult}")
            }
        } finally {
            runBlocking { preferences.setAutoStopOnSilenceEnabled(saved) }
        }
    }

    /**
     * No session Service is alive: the previous take's owner publishes IDLE before it stops its Service, so
     * IDLE alone is not enough. A bounded wait on harness scaffolding (the platform's own service list), named
     * as staging when it fails.
     */
    private fun awaitNoSessionService() {
        val manager = context.getSystemService(ActivityManager::class.java)
        val name = DictationSessionService::class.java.name
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            @Suppress("DEPRECATION") // Still answers for the caller's own services.
            if (manager.getRunningServices(Int.MAX_VALUE).none { it.service.className == name }) return
            Thread.sleep(100)
        }
        throw AssertionError("a session Service from an earlier take is still running after 15 s (staging)")
    }

    /**
     * REF-01's two-editor case, after #201 (founder decision 2026-09-30): the take is pinned to editor A at
     * its start; when B, a SIBLING in the same window, holds focus at insertion time, the paste service gives
     * focus back to A once and pastes there, so A receives the words and B never does
     * (`architecture-rules.md` RULE: insertion-fails-safe-never-silently still holds: the words go only into
     * the PINNED node, never into whatever is focused now). Before #201 this row asserted the clipboard
     * outcome (`NEVER_RETURNED`, `copy_only`, `insertion_interrupted`).
     * REVERT: remove the refocus (`InsertionAttempt.refocusThenWait`): A and B stay empty and the row is
     * `copy_only` again. Or insert into B: B gains the text.
     */
    @Test
    fun aTakeStartedInAAndFocusMovedToBInsertsIntoAAndNeverIntoB() {
        val expected = expectedFinal()
        val run = SideButtonRun()
        startRig(twoFields = true)
        run.recordOneTake(stage = { moveFocusToB() })
        val row = run.awaitFinalRow()
        val a = receipt(PasteTargetActivity.RECEIPT_NAME)
        val b = receipt(PasteTargetActivity.RECEIPT_B_NAME)
        assertEquals("editor A, the pinned field, holds the words", expected, a)
        assertEquals("the words appear once in A", 1, occurrences(a, expected.trim()))
        assertEquals("editor B, the sibling that held focus, received nothing", "", b)
        assertEquals("the owner recorded the paste route (COMMIT is off after a refocus)", InsertionResults.PASTED, row.insertionResult)
    }

    /**
     * PRODUCT OUTCOME. When this fails, every dictation from the Quick Settings tile, the app's
     * microphone button and the side button pressed outside a text field ends in a failure haptic, a
     * long toast and a shade notification saying auto-paste did not reach the field. Those entry
     * points cannot pin a target, so that is ordinary use of the product being reported as broken.
     *
     * Stages the alive-but-nothing-pinned case: only our own launcher is on screen, and the paste
     * service excludes our own package except the onboarding practice box, which is not admitted
     * here (`OwnFieldAdmission`), so nothing is pinned and the handoff is NO_PINNED_TARGET while the
     * service is perfectly alive. There was no field, so the clipboard is the designed destination and
     * the dictation SUCCEEDED.
     *
     * HONEST LIMIT: this proves the SILENCE on the no-field path, not the announcement on the
     * SERVICE_NOT_RUNNING path. That cause cannot be staged in-process without killing the
     * instrumentation or opening the private liveness field, which `validation-discipline.md`
     * RULE: a-test-seam-on-a-GUARD-is-a-bypass forbids. The announcement is the adb recipe in
     * `.claude/knowledge/device-testing.md`, whose step 6 dictates with the service unbound.
     *
     * The state is STAGED, not hoped for (#331): `pinTarget` falls back to scanning every window for a FOCUSED
     * editable node, so a third-party field still focused behind our 1x1 launcher would pin. The row first opens
     * the rig's no-field host and waits for that host's own window focus, so no other app's editor holds input
     * focus. The system's own input-focus log for the take must name no window but the host: the 1x1 launcher's
     * start and stop move focus to NO window for a moment (measured on the emulator, 2026-09-24), which pins
     * nothing, while any other window taking focus is a staging failure. The handoff is then ASSERTED: anything
     * but NO_PINNED_TARGET is a red row, never a skip.
     */
    @Test
    fun aDictationWithNoFieldToInsertIntoIsNotReportedToTheUserAsAFailure() {
        // NOT RUN, never a pass, when the harness has not granted these (#225): DeviceNotRun logs the reason first.
        DeviceNotRun.skipUnless(
            NotificationManagerCompat.from(context).areNotificationsEnabled(),
            "aDictationWithNoFieldToInsertIntoIsNotReportedToTheUserAsAFailure",
            "notifications are not permitted, so an announcement could not be posted either way " +
                "and this row could not tell silence from a blocked notification",
        )
        DeviceNotRun.skipUnless(
            shell("settings get secure enabled_accessibility_services")
                .contains("com.envi.wispr/com.envi.wispr.paste.PasteAccessibilityService"),
            "aDictationWithNoFieldToInsertIntoIsNotReportedToTheUserAsAFailure",
            "the accessibility service is not enabled",
        )
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        // The session's own notification is dismissed when the session ends, so an empty tray at
        // the end of this run is the state to assert against.
        notificationManager.cancel(DictationNotificationController.NOTIFICATION_ID)
        // The ring buffer wraps, so observedHandoff() must read THIS run
        // (`android-tooling.md` RULE: clear-logcat-before-you-measure).
        shell("logcat -c")
        // Staged before the take (#331): the no-field host fills the screen and holds window focus.
        startRig(twoFields = false, noField = true)
        // The system's focus log from here on is this take's (`input_focus` lives in the events buffer).
        shell("logcat -b events -c")

        val run = SideButtonRun()
        run.recordOneTake(stage = {})
        assertTrue("The session never returned to IDLE; phase was ${run.phaseNow()}", run.awaitIdle())

        // The session owner names its own handoff. With the host staged, anything but NO_PINNED_TARGET is a
        // failure of this row, not a staging miss.
        val focused = focusedWindowsSinceClear()
        assertTrue(
            "staging failure: a window other than the no-field host took input focus during the take ($focused), " +
                "so a field there could have been pinned",
            focused.all { it == NO_FIELD_HOST_WINDOW },
        )
        val handoff = observedHandoff()
        assertEquals("the staged no-field host must leave nothing to pin", "NO_PINNED_TARGET", handoff)

        // NOT a check for one id. The durable fallback notification was DELETED in the messaging
        // rework, so asserting its absence would be a green row about nothing
        // (`testing-philosophy.md` RULE: the-rig-decides-where-a-test-lives-not-the-subject). What
        // is asserted instead is the property that outlives it: after an ordinary dictation with no
        // field, this app has left NOTHING in the user's shade. That goes red if any durable
        // announcement comes back, whatever id it chooses.
        // Two entries are NOT delivery announcements and are set aside BY EXACT NAME: the polish notice
        // (`POLISH_NOTIFICATION_ID`, "AI cleanup skipped" on a device whose local model is not ready,
        // which is about the polish limb and is exactly what the emulator shows), and the SYSTEM's own
        // silent-section group summary (id 1, tag `g:Aggregate_SilentSection`, `FLAG_GROUP_SUMMARY`),
        // which the OS creates around any silent notification of ours. Any OTHER group summary of ours
        // stays in the verdict (code review round 1: a future fallback shaped as a summary must fail this).
        val ourNotifications = notificationManager.activeNotifications
            .filter { it.packageName == context.packageName }
            .filter { it.id != DictationNotificationController.POLISH_NOTIFICATION_ID }
            .filterNot {
                // The OS's tag reads `0|com.envi.wispr|g:Aggregate_SilentSection` (dumpsys, 2026-09-22).
                it.id == 1 && (it.tag ?: "").endsWith("g:Aggregate_SilentSection") &&
                    (it.notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY) != 0
            }
        val titles = ourNotifications.joinToString {
            it.notification.extras?.getCharSequence(android.app.Notification.EXTRA_TITLE)
                ?.toString()
                .orEmpty() + " (id=${it.id})"
        }
        assertEquals(
            "A dictation with no field to insert into left something in the shade: $titles. There " +
                "was no field, the clipboard is the designed destination, and this is what every " +
                "tile dictation and every in-app microphone-button dictation does.",
            emptyList<String>(),
            ourNotifications.map { "id=${'$'}{it.id}" },
        )
        DebugLogger.log("VoiceFallbackDeviceTest", "handoff=$handoff shadeAfterDictation=empty")
    }

    /** Product Outcome: Record interrupts active audio recovery and delivers only the new take's words.
     * Settings stays visible, so this reaches Record priority rather than background cancellation.
     * The existing external-audio driver supplies the ordinary take; replay repeats its cached PCM only
     * to provide scheduling headroom, not to assert ten-minute word fidelity or microphone capacity. */
    @Test
    fun recordingDuringRecoveryKeepsOnlyTheNewWordsAndReleasesTheModelPermit() {
        assertEquals("This row must remain silent", AUDIO_EXTERNAL, arguments.getString(ARG_AUDIO, AUDIO_EXTERNAL))
        val policy = ProviderConfigurationRepository(context)
        val savedMode = policy.loadMode()
        val preferences = AppPreferences(context)
        val saved = runBlocking { preferences.authoritativeState.first() }
        val store = RecoveryAudioStore(context)
        var orphan: RecoveryRecordRef? = null
        try {
            awaitNoSessionService()
            policy.setMode(PolishMode.OFF)
            runBlocking {
                preferences.setAutoStopOnSilenceEnabled(false)
                preferences.setRecordingSoundsEnabled(false)
                preferences.setRecordingVibrationEnabled(false)
                preferences.setAutoCopyToClipboard(true)
                preferences.setSpeechModelUnload(SpeechModelUnload.IMMEDIATELY)
            }
            assertTrue("silent ordinary take preferences did not settle", runBlocking {
                withTimeoutOrNull(5_000) { preferences.authoritativeState.first {
                    !it.autoStopOnSilenceEnabled && !it.recordingSoundsEnabled && !it.recordingVibrationEnabled &&
                        it.autoCopyToClipboard && it.speechModelUnload == SpeechModelUnload.IMMEDIATELY
                } }
            } != null)
            assertEquals(PolishMode.OFF, policy.loadMode())
            AsrProbeEvents(context).use { events ->
                shell("logcat -c")
                events.register(5_000)
                val ref = stageLongRecoveryOrphan(store)
                orphan = ref
                val take = ref.identity.takeId.toString()
                var attempt: java.util.UUID? = null
                val expected = expectedFinal().trimEnd()
                ActivityScenario.launch(SettingsActivity::class.java).use { settings ->
                    val settingsStopped = AtomicBoolean()
                    settings.onActivity { activity ->
                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("preemption baseline", "Before this recording"))
                        assertEquals("Before this recording", clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString())
                        activity.lifecycle.addObserver(LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_STOP) settingsStopped.set(true)
                        })
                    }
                    val encoder = events.await("encoder", 90_000) { it.getString("take") == take }
                    val spent = recoveryReady(store.snapshotOnWorker()).ledger.slots[ref.slot]
                    assertEquals("the exact orphan must have reached native input", ref.identity, checkNotNull(spent).identity)
                    assertEquals(RecoveryRecordPhase.NATIVE_CONSUMED, spent.phase)
                    attempt = checkNotNull(spent.attempt) { "native recovery must have a durable attempt" }
                    val run = SideButtonRun()
                    var recordNanos = 0L
                    run.recordOneTake(stage = {
                        assertFalse("NOT STAGED: leaving Settings cancelled recovery before Record", settingsStopped.get())
                        val retired = events.await("retired", 30_000) { it.getString("take") == take }
                        assertEquals(AsrProbeEvents.number(encoder, "request"), AsrProbeEvents.number(retired, "request"))
                        assertEquals(AsrProbeEvents.number(encoder, "pid"), AsrProbeEvents.number(retired, "pid"))
                        assertEquals(AsrProbeEvents.number(encoder, "generation"), AsrProbeEvents.number(retired, "generation"))
                        assertTrue("NOT STAGED: the native request retired before Record", AsrProbeEvents.number(retired, "nanos") > recordNanos)
                        assertTrue("the old recovery request must actually be cancelled", retired.getBoolean("cancelled"))
                        assertFalse("NOT STAGED: Settings stopped instead of Record preempting recovery", settingsStopped.get())
                    }, beforeStart = {
                        assertFalse("NOT STAGED: recovery had already retired", events.seen("retired") { it.getString("take") == take })
                        assertFalse("NOT STAGED: the actual recovery permit is not held", ModelSwapGate.main.idle)
                        recordNanos = System.nanoTime()
                    })
                    withRecorderPostStopCleanup(run) {
                        val row = awaitRecorderRow(run)
                        assertTrue("ordinary take never returned to IDLE", run.awaitIdle())
                        awaitNoSessionService()
                        assertEquals("the new take alone reaches History", expected, row.finalText)
                        assertFalse("the ordinary take was mislabeled as recovery", row.recovered)
                        assertEquals("the in-app Record path must have no editor", "NO_PINNED_TARGET", observedHandoff())
                        settings.onActivity {
                            val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
                            assertEquals("the clipboard contains only the new take", expected, clip?.getItemAt(0)?.coerceToText(context)?.toString())
                            assertTrue("the actual application model gate retained a permit", ModelSwapGate.main.idle)
                        }
                        val rows = runBlocking { EnviousWisprDatabase.get(context).transcriptDao().observeAll().first() }
                        assertEquals("ordinary History row appears once", 1, rows.count { it.takeId == row.takeId })
                        assertFalse("cancelled recovery published old words", rows.any { it.takeId == take })
                    }
                }
                // A durable spent record, or its completed cleanup, forbids another attempt. Reopen
                // Settings through its real foreground event; no quiet-period timer claims completion.
                ActivityScenario.launch(SettingsActivity::class.java).use { settings ->
                    val after = recoveryReady(store.snapshotOnWorker()).ledger.slots[ref.slot]
                    if (after?.identity == ref.identity) {
                        assertEquals("reopen changed the spent attempt", attempt, after.attempt)
                        assertTrue("reopen made spent audio replayable", after.phase in setOf(
                            RecoveryRecordPhase.NATIVE_CONSUMED, RecoveryRecordPhase.TEXT_PENDING, RecoveryRecordPhase.TERMINAL))
                        assertTrue("spent attempt lost its durable identity", after.attempt != null)
                    }
                    when (val retry = store.sealOrphanOnWorker(ref)) {
                        is RecoveryStoreResult.Ready -> {
                            retry.value.closeOnWorker()
                            throw AssertionError("reopen allowed the spent orphan to reserve a second replay")
                        }
                        is RecoveryStoreResult.Unavailable -> assertTrue(
                            "spent replay refusal must be durable ineligibility, not an unreadable store: ${retry.reason}",
                            retry.reason in setOf(RecoveryStoreFailure.INELIGIBLE, RecoveryStoreFailure.STALE_IDENTITY),
                        )
                        RecoveryStoreResult.Busy -> throw AssertionError("cannot establish spent replay refusal while ownership is busy")
                    }
                    val registered = events.snapshot()
                    assertEquals("the spent take registered native speech again", 1, (0 until registered.length()).count {
                        registered.getJSONObject(it).let { event -> event.getString("kind") == "registered" && event.getString("take") == take }
                    })
                    assertFalse("reopen resurrected the abandoned words", runBlocking {
                        EnviousWisprDatabase.get(context).transcriptDao().observeAll().first().any { it.takeId == take }
                    })
                    settings.onActivity {
                        assertTrue(ModelSwapGate.main.idle)
                        val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
                        assertEquals("reopen replaced the new words", expected, clip?.getItemAt(0)?.coerceToText(context)?.toString())
                    }
                }
            }
        } finally {
            // Only this row's synthetic orphan is eligible for cleanup; never raw-delete protected files.
            try { orphan?.let { if (store.markTerminalOnWorker(it, RecoveryDisposition.DISCARDED) is RecoveryStoreResult.Ready) store.cleanupOnWorker(it) } }
            finally {
                try { runBlocking {
                    preferences.setAutoStopOnSilenceEnabled(saved.autoStopOnSilenceEnabled)
                    preferences.setRecordingSoundsEnabled(saved.recordingSoundsEnabled)
                    preferences.setRecordingVibrationEnabled(saved.recordingVibrationEnabled)
                    preferences.setAutoCopyToClipboard(saved.autoCopyToClipboard)
                    preferences.setSpeechModelUnload(saved.speechModelUnload)
                } } finally { policy.setMode(savedMode) }
            }
        }
    }

    private fun <T> recoveryReady(result: RecoveryStoreResult<T>): T = when (result) {
        is RecoveryStoreResult.Ready -> result.value
        RecoveryStoreResult.Busy -> throw AssertionError("recovery staging ownership is busy")
        is RecoveryStoreResult.Unavailable -> throw AssertionError("recovery staging unavailable: ${result.reason}")
    }

    private fun stageLongRecoveryOrphan(store: RecoveryAudioStore): RecoveryRecordRef {
        val clip = File(fixturePath).readBytes()
        assertTrue("stage_uat_fixture must supply nonempty 16kHz PCM", clip.isNotEmpty() && clip.size % 2 == 0)
        val frozen = FrozenRecoveryContext.freeze(java.util.UUID.randomUUID(), System.currentTimeMillis(),
            ParakeetEngine.RECIPE_ID, "android-pcm-s16le-16000-mono-v1", CleanupOptions(), emptyList())
        val reservation = recoveryReady(store.reserveOnWorker(frozen))
        var writer: RecoveryAudioStore.AudioWriterLease? = null
        try {
            recoveryReady(reservation.prepareOnWorker())
            val active = recoveryReady(store.openAudioWriterOnWorker(reservation.ref))
            writer = active
            val maximum = com.envi.wispr.audio.RecordingLimits.MAX_AUDIO_BYTES
            var offset = 0L
            var source = 0
            while (offset < maximum) {
                val chunk = ByteArray(minOf(RecoveryFrameLimits.PAYLOAD_BYTES.toLong(), maximum - offset).toInt())
                var into = 0
                while (into < chunk.size) {
                    val count = minOf(chunk.size - into, clip.size - source)
                    clip.copyInto(chunk, into, source, source + count)
                    into += count
                    source = (source + count) % clip.size
                }
                active.appendOnWorker(offset / 2, chunk)
                offset += chunk.size
            }
            assertTrue(active.completeOnWorker(maximum / 2))
            assertEquals(RecoveryClaimRelease.RELEASED, active.closeOnWorker())
            writer = null
            return reservation.ref
        } finally {
            try { writer?.closeOnWorker() }
            finally { assertEquals(RecoveryReservationClose.RELEASED, reservation.closeOnWorker()) }
        }
    }

    // ---- one side-button take, every wait on a signal -----------------------------------------------------

    /**
     * Owns one take: start the recorder like the side button, await the owner's LISTENING, run the row's
     * staging, get the audio in (driver or speaker), stop, and hand back the History row the owner
     * finalised. `startedAtMs` bounds the row wait so an earlier take's row cannot answer (the Stale edge).
     */
    private inner class SideButtonRun {
        val startedAtMs = System.currentTimeMillis()
        private val listening = CountDownLatch(1)
        private val idle = CountDownLatch(1)
        private val stopRequested = AtomicBoolean(false)
        private val phaseCallbacks = AtomicInteger(0)
        // Strong references keep a missing unregister observable in the failure control, rather than
        // letting SharedPreferences' weak-listener registry be cleaned by GC before the next phase.
        private val cleanupPhaseObservers = mutableListOf<SharedPreferences.OnSharedPreferenceChangeListener>()
        private val observationNonce = java.util.UUID.randomUUID().toString().replace("-", "")
        private val observationOpen = "recorder_observation_open_$observationNonce"
        private val observationClose = "recorder_observation_close_$observationNonce"
        /** A take this run started and has not handed to a stop or a verdict yet; ended by [endTheTake] on failure. */
        private var takeStarted = false
        private val surfaceState = context.getSharedPreferences(SURFACE_STATE_PREFERENCES, Context.MODE_PRIVATE)
        private val phaseListener = SharedPreferences.OnSharedPreferenceChangeListener { store, key ->
            if (key != SURFACE_STATE_PHASE) return@OnSharedPreferenceChangeListener
            phaseCallbacks.incrementAndGet()
            when (store.getString(key, null)) {
                "LISTENING" -> listening.countDown()
                "IDLE" -> if (stopRequested.get()) idle.countDown()
            }
        }

        fun phaseNow(): String? = surfaceState.getString(SURFACE_STATE_PHASE, null)

        fun phaseCallbacksAfterMainBarrier(): Int {
            var count = -1
            InstrumentationRegistry.getInstrumentation().runOnMainSync { count = phaseCallbacks.get() }
            return count
        }

        fun openAcceptanceObservation() {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                DebugLogger.mark("RecorderQualification", observationOpen)
            }
        }

        fun closeAcceptanceObservation(): List<String> {
            var summary: String? = null
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                DebugLogger.mark("RecorderQualification", observationClose)
                summary = DebugLogger.pipelineSummary()
            }
            val markers = checkNotNull(summary).split(" | ").drop(1).map { it.substringBefore(':') }
            // Both unique brackets are required. A reset loses the open bracket; capacity exhaustion
            // loses the later close bracket, so absent result_received cannot pass either condition.
            assertEquals("NOT STAGED: the take's marker window was reset or incomplete", 1, markers.count { it == observationOpen })
            assertEquals("NOT STAGED: the marker window overflowed or closed twice", 1, markers.count { it == observationClose })
            val start = markers.indexOf(observationOpen)
            val end = markers.indexOf(observationClose)
            assertTrue("NOT STAGED: the marker window is reversed", start < end)
            val window = markers.subList(start + 1, end)
            assertEquals("NOT STAGED: this take's speech request was not observed", 1, window.count { it == "asr_request" })
            return window
        }

        /** Processing has already received Stop; require the owner's ending and actual capture ending. */
        fun cancelAfterStopAndAwaitIdle() {
            // awaitFinalRow may already have released the ordinary observer on its failure path.
            // Own a fresh observer before issuing cleanup, including an already-published IDLE.
            val ended = CountDownLatch(1)
            val endingListener = SharedPreferences.OnSharedPreferenceChangeListener { store, key ->
                if (key == SURFACE_STATE_PHASE) {
                    phaseCallbacks.incrementAndGet()
                    if (store.getString(key, null) == "IDLE") ended.countDown()
                }
            }
            cleanupPhaseObservers += endingListener
            surfaceState.registerOnSharedPreferenceChangeListener(endingListener)
            try {
                if (phaseNow() == "IDLE") ended.countDown()
                context.startActivity(
                    Intent(context, com.envi.wispr.ui.InternalVoiceLauncherActivity::class.java)
                        .putExtra(com.envi.wispr.ui.InternalVoiceLauncherActivity.EXTRA_CANCEL, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
                assertTrue("Cancel never returned the recorder to IDLE; phase=${phaseNow()}", ended.await(30, TimeUnit.SECONDS))
                assertEquals("the stopped take did not close capture exactly once", 1, captureEndings().size)
            } finally {
                surfaceState.unregisterOnSharedPreferenceChangeListener(endingListener)
                surfaceState.unregisterOnSharedPreferenceChangeListener(phaseListener)
            }
        }

        /**
         * [stopByUser] false (#239): no stop is sent; the take must end by itself, and the take stays this run's
         * to end through the verdict ([ownTheVerdict]).
         */
        fun recordOneTake(stage: () -> Unit, stopByUser: Boolean = true, beforeStart: () -> Unit = {}) {
            surfaceState.registerOnSharedPreferenceChangeListener(phaseListener)
            val audio = audioForThisRun()
            var handedOff = false
            try {
                audio.prepare()
                // Instrumentation restarts the app's process, which kills the accessibility service; the
                // system (or the driver) rebinds it, and the take must not start before it is BOUND, read
                // from the service's own liveness fact (`PasteAccessibilityService.isBound`, subject-fired).
                val bound = runBlocking { withTimeoutOrNull(30_000) { PasteAccessibilityService.isBound.first { it } } }
                assertTrue(
                    "the accessibility service is not bound, so no insertion can be judged (staging: " +
                        "enable_auto_paste() in the harness rebinds it)",
                    bound == true,
                )
                beforeStart()
                takeStarted = true
                context.startActivity(
                    Intent(Intent.ACTION_ASSIST)
                        .setClass(context, com.envi.wispr.ui.VoiceInputActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                assertTrue("The recorder never reported LISTENING; phase was ${phaseNow()}", listening.await(20, TimeUnit.SECONDS))
                stage()
                if (stopByUser) {
                    audio.deliver()
                    stopRequested.set(true)
                    context.startActivity(
                        Intent(context, com.envi.wispr.ui.InternalVoiceLauncherActivity::class.java)
                            .putExtra(com.envi.wispr.ui.InternalVoiceLauncherActivity.EXTRA_STOP, true)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    )
                    takeStarted = false
                } else {
                    // IDLE must count BEFORE the audio ends: the take may end itself as soon as it goes quiet.
                    stopRequested.set(true)
                    audio.deliver()
                }
                handedOff = true
            } catch (failure: Throwable) {
                // A TAKE THIS TEST STARTED IS THIS TEST'S TO END. A failure between the start and the stop
                // (LISTENING never came, the staging refused, the audio never arrived) would otherwise leave
                // the microphone open on the device with nothing recording that it was: this take did not
                // go through the harness's journal (code review round 1). Cancel, then require BOTH the
                // owner's IDLE and the capture process's own close line, because the owner publishes IDLE
                // before it asks the capture process to stop (code review round 2): IDLE alone does not
                // prove the microphone closed. A cleanup that could not prove it is attached to the
                // original failure, never swallowed.
                endTheTake(failure)
                throw failure
            } finally {
                audio.close()
                if (!handedOff) surfaceState.unregisterOnSharedPreferenceChangeListener(phaseListener)
                // On success the listener stays registered until awaitIdle/awaitFinalRow release it.
            }
        }

        /**
         * Runs a no-stop take's verdict; a failure there (the take never ended, or ended wrong) ends the take
         * first, so the microphone is never left open behind a red row (#239).
         */
        fun ownTheVerdict(verdict: () -> Unit) {
            try {
                verdict()
                takeStarted = false
            } catch (failure: Throwable) {
                endTheTake(failure)
                throw failure
            } finally {
                surfaceState.unregisterOnSharedPreferenceChangeListener(phaseListener)
            }
        }

        /**
         * A TAKE THIS TEST STARTED IS THIS TEST'S TO END. A failure while it may still be live (LISTENING never
         * came, the staging refused, the audio never arrived, silence never ended it) would otherwise leave the
         * microphone open on the device with nothing recording that it was: this take did not go through the
         * harness's journal (code review round 1). Cancel, then require BOTH the owner's IDLE and the capture
         * process's own close line, because the owner publishes IDLE before it asks the capture process to stop
         * (code review round 2): IDLE alone does not prove the microphone closed. A cleanup that could not prove
         * it is attached to the original failure, never swallowed. The close line counts from the cancel, unless
         * this run's IDLE came before it: a take that ended itself closed the microphone then, so from its start.
         */
        private fun endTheTake(failure: Throwable) {
            if (!takeStarted) return
            takeStarted = false
            stopRequested.set(true)
            val endedBeforeCancel = idle.count == 0L
            val cancelledAtMs = System.currentTimeMillis()
            context.startActivity(
                Intent(context, com.envi.wispr.ui.InternalVoiceLauncherActivity::class.java)
                    .putExtra(com.envi.wispr.ui.InternalVoiceLauncherActivity.EXTRA_CANCEL, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
            val idleSeen = idle.await(30, TimeUnit.SECONDS)
            val closed = captureClosedAfter(if (endedBeforeCancel) startedAtMs else cancelledAtMs, 15_000)
            if (!idleSeen || !closed) {
                failure.addSuppressed(
                    AssertionError(
                        "cleanup after the failure could not prove the take ended: idle=$idleSeen " +
                            "captureClosed=$closed; the microphone may still be open on the device",
                    ),
                )
            }
        }

        /**
         * The capture process's own ending lines (`Stopped by <cause>.`, logged before the ending is published)
         * since this take began. Read once, after the owner's final row, as the cause; never a completion
         * signal. The row requires exactly one, so another take's ending cannot answer for this one.
         */
        fun captureEndings(): List<String> {
            val stamp = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date(startedAtMs))
            return shell("logcat -d -v time -t 2000 AudioCapture:I *:S").lineSequence()
                .filter { it.length > 18 && it.contains("Stopped by ") && it.substring(0, 18) >= stamp }
                .toList()
        }

        /**
         * Whether the capture process wrote its own close line (`recording_stop`, logged when the
         * microphone closes) since [sinceMs]. A bounded read of the CAPTURE process's log on the failure
         * path only, never part of a verdict: the capture process is `:audio`, another process, and its
         * close is not observable from here through any binder this test holds.
         */
        private fun captureClosedAfter(sinceMs: Long, boundMs: Long): Boolean {
            // `executeShellCommand` splits on spaces with no shell, so a `-T "MM-dd HH:mm:ss.SSS"` bound cannot be
            // passed; the last lines are read and the `-v time` prefix compared to the stamp instead.
            val stamp = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date(sinceMs))
            val deadline = System.currentTimeMillis() + boundMs
            while (System.currentTimeMillis() < deadline) {
                val closed = shell("logcat -d -v time -t 300 AudioCapture:I *:S").lineSequence()
                    .any { it.length > 18 && it.contains("recording_stop") && it.substring(0, 18) >= stamp }
                if (closed) return true
                Thread.sleep(250)
            }
            return false
        }

        fun awaitIdle(): Boolean = try {
            idle.await(90, TimeUnit.SECONDS)
        } finally {
            surfaceState.unregisterOnSharedPreferenceChangeListener(phaseListener)
        }

        /** The row the owner created for THIS take and finalised; the failure names [whenMissing] and the rows seen. */
        fun awaitFinalRow(whenMissing: String = "No History row for this take reached a final status within 90 s"): TranscriptEntity {
            val dao = EnviousWisprDatabase.get(context).transcriptDao()
            var seen: List<TranscriptEntity> = emptyList()
            val row = try {
                runBlocking {
                    withTimeoutOrNull(90_000) {
                        dao.observeAll().first { rows ->
                            seen = rows.filter { it.createdAtMs >= startedAtMs }
                            seen.any { it.status in FINAL_STATUSES }
                        }
                    }
                }
            } finally {
                // A no-stop take keeps listening until its verdict: a failed verdict still needs IDLE to prove the end.
                if (!takeStarted) surfaceState.unregisterOnSharedPreferenceChangeListener(phaseListener)
            }
            assertTrue(
                "$whenMissing; rows since the start: " +
                    seen.joinToString { "id=${it.id} status=${it.status} insertion=${it.insertionResult}" },
                row != null,
            )
            return seen.first { it.status in FINAL_STATUSES }
        }
    }

    /** Where the audio comes from: the driver outside the process, or the phone's speaker. */
    private abstract inner class AudioSource {
        abstract fun prepare()
        abstract fun deliver()
        open fun close() = Unit
    }

    private fun audioForThisRun(): AudioSource = when (val mode = arguments.getString(ARG_AUDIO, AUDIO_EXTERNAL)) {
        AUDIO_EXTERNAL -> ExternalAudio()
        AUDIO_SPEAKER -> SpeakerAudio()
        else -> throw AssertionError("-e audio must be '$AUDIO_EXTERNAL' or '$AUDIO_SPEAKER', not '$mode'")
    }

    /**
     * The driver feeds the audio. The done-receiver is registered BEFORE READY is published, so the
     * driver's broadcast cannot arrive into nothing; the token keeps a stale broadcast from an earlier
     * run out.
     */
    private inner class ExternalAudio : AudioSource() {
        private val token = arguments.getString(ARG_DRIVER_TOKEN).orEmpty()
        private val done = CountDownLatch(1)
        private val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.getStringExtra(ARG_DRIVER_TOKEN) == token) done.countDown()
            }
        }

        override fun prepare() {
            assertTrue("-e driver_token is required with -e audio external", token.matches(Regex("[0-9a-f]{8,64}")))
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, IntentFilter(ACTION_EXTERNAL_AUDIO_DONE), Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(receiver, IntentFilter(ACTION_EXTERNAL_AUDIO_DONE))
            }
        }

        override fun deliver() {
            InstrumentationRegistry.getInstrumentation().sendStatus(
                DRIVER_READY_STATUS,
                Bundle().apply { putString(DRIVER_PHASE_KEY, "READY"); putString(ARG_DRIVER_TOKEN, token) },
            )
            assertTrue("the driver never reported the audio done (staging, not the product)", done.await(60, TimeUnit.SECONDS))
        }

        override fun close() {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    /** The phone's own speaker plays the cached fixture; completion is the track's marker, not the clock. */
    private inner class SpeakerAudio : AudioSource() {
        override fun prepare() {
            assertTrue(
                "The fixture is missing at $fixturePath: stage it with wispr_eyes.stage_uat_fixture(sentence); " +
                    "a skipped row is not a pass",
                File(fixturePath).isFile,
            )
            assertTrue("-e expected_final is required with -e audio speaker", arguments.containsKey(ARG_EXPECTED_FINAL))
        }

        override fun deliver() {
            val pcm = File(fixturePath).readBytes()
            val audioManager = context.getSystemService(AudioManager::class.java)
            val originalVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            val testVolume = minOf(5, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
            val audioTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(16_000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(pcm.size)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            val played = CountDownLatch(1)
            try {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, testVolume, 0)
                assertEquals("Phone playback was not queued in full", pcm.size, audioTrack.write(pcm, 0, pcm.size))
                audioTrack.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
                    override fun onMarkerReached(track: AudioTrack) = played.countDown()
                    override fun onPeriodicNotification(track: AudioTrack) = Unit
                })
                audioTrack.notificationMarkerPosition = pcm.size / 2
                audioTrack.play()
                assertTrue(
                    "the speaker never reached the clip's last frame (staging, not the product)",
                    played.await(pcm.size / 32L + 5_000, TimeUnit.MILLISECONDS),
                )
            } finally {
                audioTrack.stop()
                audioTrack.release()
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, originalVolume, 0)
            }
        }
    }

    // ---- the rig ------------------------------------------------------------------------------------------

    private fun startRig(twoFields: Boolean, noField: Boolean = false) {
        // Stale receipts from an earlier run are removed BEFORE the launch, so nothing already on disk can
        // answer for this run (code review round 1).
        for (name in listOf(PasteTargetActivity.RECEIPT_NAME, PasteTargetActivity.RECEIPT_B_NAME, PasteTargetActivity.READY_NAME)) {
            shell("run-as $TEST_PACKAGE rm -f files/$name")
        }
        val rigToken = java.util.UUID.randomUUID().toString().replace("-", "")
        context.startActivity(
            Intent()
                .setClassName(TEST_PACKAGE, "com.envi.wispr.PasteTargetActivity")
                .putExtra(PasteTargetActivity.EXTRA_TWO_FIELDS, twoFields)
                .putExtra(PasteTargetActivity.EXTRA_NO_FIELD, noField)
                .putExtra(PasteTargetActivity.EXTRA_RIG_TOKEN, rigToken)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        )
        // THE RIG'S readiness, not the subject's: the rig lives in another UID and can signal this process
        // only through a file, read through the shell. The file it writes is this run's TOKEN, written only
        // once editor A holds focus, so existence alone answers nothing. A bounded existence check on
        // harness scaffolding, named in the plan's wait table as such.
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            if (receiptExists(PasteTargetActivity.READY_NAME) &&
                shell("run-as $TEST_PACKAGE cat files/${PasteTargetActivity.READY_NAME}").trim() == rigToken
            ) {
                return
            }
            Thread.sleep(100)
        }
        throw AssertionError(
            if (noField) "the no-field host did not take window focus (no ready receipt carrying this run's token after 15 s)"
            else "the paste-target rig did not come up with editor A focused (no ready receipt carrying this run's token after 15 s)",
        )
    }

    /** The rig answers 1 only once editor B holds focus; anything else is a staging failure. */
    private fun moveFocusToB() {
        val answered = CountDownLatch(1)
        var code = -1
        context.sendOrderedBroadcast(
            Intent(PasteTargetActivity.ACTION_FOCUS_B).setPackage(TEST_PACKAGE),
            null,
            object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    code = resultCode
                    answered.countDown()
                }
            },
            null,
            0,
            null,
            null,
        )
        assertTrue("the rig never answered the focus request (staging)", answered.await(10, TimeUnit.SECONDS))
        assertEquals("editor B did not take focus (staging)", 1, code)
    }

    // `executeShellCommand` runs the command directly, not through a shell, so no quoting and no `&&`:
    // `ls <path>` prints the path when it exists and an error otherwise.
    private fun receiptExists(name: String): Boolean =
        shell("run-as $TEST_PACKAGE ls files/$name").trim() == "files/$name"

    private fun receipt(name: String): String {
        assertTrue("the receipt $name does not exist; the rig never wrote it", receiptExists(name))
        return shell("run-as $TEST_PACKAGE cat files/$name")
    }

    private fun expectedFinal(): String = arguments.getString(ARG_EXPECTED_FINAL) ?: EXPECTED_TEXT

    private fun occurrences(text: String, needle: String): Int =
        if (needle.isEmpty()) 0 else Regex(Regex.escape(needle)).findAll(text).count()

    /** The handoff the session owner logged for the run that just finished, or `"none"`. */
    /**
     * Every window the system gave input focus since the events buffer was cleared, by component, from its own
     * `input_focus` log ("Focus entering <hash> <component>,reason=..."). A focus request to no window is not
     * an entry, so it is never counted (#331).
     */
    private fun focusedWindowsSinceClear(): List<String> {
        val events = shell("logcat -d -b events -s input_focus")
        val entering = events.lineSequence().filter { "Focus entering " in it }.toList()
        // Never green on no evidence (#331 review round 2): the launcher's start and stop hand focus back to the host,
        // so a take always logs at least one entry; none means the read or its format failed.
        assertTrue("no input_focus entry after the take", entering.isNotEmpty())
        return entering.map { line ->
            Regex("""Focus entering \S+ ([^,\]]+)""").find(line)
                ?.groupValues?.get(1)?.trim()
                ?: throw AssertionError("unparsed input_focus entry: $line")
        }
    }

    private fun observedHandoff(): String {
        val logs = shell("logcat -d -v brief -s DictationSession:I '*:S'")
        return Regex("\\(handoff=([A-Z_]+)\\)").findAll(logs).lastOrNull()?.groupValues?.get(1)
            ?: "none"
    }

    private fun <T> bind(service: Class<*>, wrap: (IBinder?) -> T): Pair<T, ServiceConnection> {
        val connected = CountDownLatch(1)
        var bound: T? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                bound = wrap(binder)
                connected.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        context.bindService(Intent(context, service), connection, Context.BIND_AUTO_CREATE)
        assertTrue("${service.simpleName} did not connect", connected.await(15, TimeUnit.SECONDS))
        return bound!! to connection
    }

    /**
     * Shell reads through UiAutomation WITHOUT suppressing accessibility services. A plain `uiAutomation`
     * connection makes the system unbind every other accessibility service for as long as it is held
     * (the trap that removed Appium in #177), so a test using it kills the paste service it means to
     * observe and every take falls back to the clipboard (seen live 2026-09-22: handoff=SERVICE_NOT_RUNNING).
     */
    private fun shell(command: String): String {
        val descriptor = InstrumentationRegistry.getInstrumentation()
            .getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            .executeShellCommand(command)
        return FileInputStream(descriptor.fileDescriptor).bufferedReader().use { it.readText() }
            .also { descriptor.close() }
    }
}
