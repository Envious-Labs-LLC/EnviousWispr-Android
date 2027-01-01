package com.envi.wispr.ui

import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.device.DeviceTier
import com.envi.wispr.history.TranscriptEntity
import com.envi.wispr.insertion.InsertionResults
import com.envi.wispr.models.modelUiState
import com.envi.wispr.paste.AccessibilityPermissionCheck
import com.envi.wispr.paste.AutoPasteAvailability
import com.envi.wispr.paste.DictationTargetPin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Product Outcome: setup cannot skip missing requirements, and practice is judged by what really landed. */
class OnboardingPolicyTest {
    @Test fun onlyTheSelectedSpeechAndLocalPolishAreRequired() {
        val speech = com.envi.wispr.asr.SpeechEngine.COHERE_SMALL
        val local = com.envi.wispr.polish.LocalPolishModel.EG1_MICRO
        val selected = SetupModels(speech, local)
        val facts = AppReadiness(speechEnginesReady = setOf(speech), eg1PolishModelReady = true)
        fun stage(ready: AppReadiness, selection: SetupModels = selected) =
            onboardingStage(OnboardingStage.DOWNLOADS.ordinal, ready, AutoPasteAvailability.NOT_PERMITTED, selection)
        assertEquals(OnboardingStage.PERMISSIONS, stage(facts))
        assertEquals(OnboardingStage.DOWNLOADS, stage(facts.copy(speechEnginesReady = emptySet())))
        assertEquals(OnboardingStage.DOWNLOADS, stage(facts.copy(eg1PolishModelReady = false, onboardingPolishModelReady = true)))
        for (mode in listOf(com.envi.wispr.providers.PolishMode.OFF, com.envi.wispr.providers.PolishMode.PROVIDER)) {
            val speechOnly = SetupModels.active(speech, mode, local)
            assertEquals(listOf(speech.descriptor), speechOnly.files)
            assertEquals(OnboardingStage.PERMISSIONS, stage(facts.copy(eg1PolishModelReady = false), speechOnly))
        }
    }

    private val ready = AppReadiness(
        microphoneGranted = true,
        speechModelReady = true,
        speechEnginesReady = setOf(SpeechEngine.PARAKEET),
        polishModelReady = true,
        onboardingPolishModelReady = true,
    )

    /** #644: guided setup still needs Parakeet when Cohere Small alone can dictate. REVERT: ask `speechModelReady`. */
    @Test fun guidedSetupWaitsForParakeetEvenWhenAnotherEngineIsReady() {
        assertEquals(OnboardingStage.DOWNLOADS, onboardingStage(2, ready.copy(speechEnginesReady = setOf(SpeechEngine.COHERE_SMALL)), AutoPasteAvailability.LIVE))
    }

    @Test fun restoredPracticeReturnsToDownloadsWhenAModelIsMissing() {
        assertEquals(OnboardingStage.DOWNLOADS, onboardingStage(4, ready.copy(onboardingPolishModelReady = false), AutoPasteAvailability.LIVE))
    }

    @Test fun setUpLaterUserSwitchingToMissingEg1MicroDoesNotBlockBaselineOnboarding() {
        assertEquals(OnboardingStage.PRACTICE, onboardingStage(4, ready.copy(polishModelReady = false), AutoPasteAvailability.LIVE))
    }

    @Test fun bothRequiredModelsBlockBothRestoredDemoAndPractice() {
        for (step in listOf(OnboardingStage.DEMO.ordinal, OnboardingStage.PRACTICE.ordinal)) {
            assertEquals(OnboardingStage.DOWNLOADS, onboardingStage(step, ready.copy(speechModelReady = false, speechEnginesReady = emptySet()), AutoPasteAvailability.LIVE))
            assertEquals(OnboardingStage.DOWNLOADS, onboardingStage(step, ready.copy(onboardingPolishModelReady = false), AutoPasteAvailability.LIVE))
        }
    }

    @Test fun enabledButDisconnectedAccessibilityDoesNotAllowPractice() {
        assertEquals(OnboardingStage.PERMISSIONS, onboardingStage(4, ready, AutoPasteAvailability.PERMITTED_NOT_RUNNING))
        assertEquals(OnboardingStage.PERMISSIONS, onboardingStage(3, ready, AutoPasteAvailability.PERMITTED_NOT_RUNNING))
    }

    /** #131: a restored Demo or Practice step returns to Permissions when Android switched auto-paste off. */
    @Test fun switchedOffAccessibilityDoesNotAllowPractice() {
        assertEquals(OnboardingStage.PERMISSIONS, onboardingStage(4, ready, AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY))
        assertEquals(OnboardingStage.PERMISSIONS, onboardingStage(3, ready, AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY))
    }

    /** #131: the setup row says it was switched off and how to turn it back on, never the first-time copy. */
    @Test fun theSetupRowNamesEachAutoPasteState() {
        val expected = mapOf(
            AutoPasteAvailability.LIVE to ACCESSIBILITY_CARD_COPY,
            AutoPasteAvailability.NOT_PERMITTED to ACCESSIBILITY_CARD_COPY,
            AutoPasteAvailability.PERMITTED_NOT_RUNNING to "Access is on. Waiting for the service to connect.",
            AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY to "Switched off. Turn it back on in Accessibility settings.",
        )
        assertEquals(AutoPasteAvailability.entries.toSet(), expected.keys)
        expected.forEach { (autoPaste, copy) -> assertEquals("$autoPaste", copy, accessibilityRowCopy(autoPaste)) }
    }

    /** #642 Track A: every (microphoneGranted x AutoPasteAvailability) cell gets a specific hint with zero em/en dashes. */
    @Test fun permissionsRemainingHintCoversEveryReadinessCellWithoutEmOrEnDashes() {
        val expected = mapOf(
            (false to AutoPasteAvailability.NOT_PERMITTED) to "Allow Microphone and Accessibility to continue.",
            (false to AutoPasteAvailability.PERMITTED_NOT_RUNNING) to "Allow Microphone and Accessibility to continue.",
            (false to AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY) to "Allow Microphone and Accessibility to continue.",
            (false to AutoPasteAvailability.LIVE) to "Allow Microphone to continue.",
            (true to AutoPasteAvailability.NOT_PERMITTED) to "Allow Accessibility to continue.",
            (true to AutoPasteAvailability.PERMITTED_NOT_RUNNING) to
                "Waiting for auto-paste to connect. If this takes more than a few seconds, tap Reconnect.",
            (true to AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY) to "Turn Accessibility back on to continue.",
            (true to AutoPasteAvailability.LIVE) to null,
        )
        assertEquals(2 * AutoPasteAvailability.entries.size, expected.size)
        for (mic in listOf(false, true)) {
            for (autoPaste in AutoPasteAvailability.entries) {
                val actual = permissionsRemainingHint(ready.copy(microphoneGranted = mic), autoPaste)
                assertEquals("mic=$mic autoPaste=$autoPaste", expected[mic to autoPaste], actual)
                if (actual != null) {
                    assertFalse("no em-dash in '$actual'", actual.contains('\u2014'))
                    assertFalse("no en-dash in '$actual'", actual.contains('\u2013'))
                }
            }
        }
    }

    /** #642 Track A: Accessibility button says Reconnect only while permitted-not-running, Grant otherwise. */
    @Test fun accessibilityRowActionLabelSaysReconnectOnlyWhenPermittedNotRunning() {
        val expected = mapOf(
            AutoPasteAvailability.PERMITTED_NOT_RUNNING to "Reconnect",
            AutoPasteAvailability.NOT_PERMITTED to "Grant",
            AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY to "Grant",
            AutoPasteAvailability.LIVE to "Grant",
        )
        assertEquals(AutoPasteAvailability.entries.toSet(), expected.keys)
        expected.forEach { (state, label) -> assertEquals("$state", label, accessibilityRowActionLabel(state)) }
    }

    /** #642 Track A: post-return Accessibility reassurance appears after returning ungranted and clears when live. */
    @Test fun accessibilityReassuranceTransitionsAndCopyHonourPolicy() {
        assertFalse(ACCESSIBILITY_REASSURANCE_COPY.contains('\u2014'))
        assertFalse(ACCESSIBILITY_REASSURANCE_COPY.contains('\u2013'))
        for (currentlyShown in listOf(false, true)) {
            for (returning in listOf(false, true)) {
                for (state in AutoPasteAvailability.entries) {
                    val expected = when (state) {
                        AutoPasteAvailability.LIVE -> false
                        AutoPasteAvailability.NOT_PERMITTED -> currentlyShown || returning
                        AutoPasteAvailability.PERMITTED_NOT_RUNNING,
                        AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY,
                        -> currentlyShown
                    }
                    assertEquals(
                        "shown=$currentlyShown returning=$returning state=$state",
                        expected,
                        nextAccessibilityReassuranceShown(currentlyShown, returning, state),
                    )
                }
            }
        }
    }

    /** #642 Track A: Downloads notification opt-in shows only while a foreground transfer is actually running. */
    @Test fun downloadNotificationPromptCoversRunningQueuedAndNotificationStates() {
        for (transferRunning in listOf(false, true)) {
            for (notificationsGranted in listOf(false, true)) {
                val expected = when {
                    !transferRunning -> DownloadNotificationPrompt.HIDDEN
                    notificationsGranted -> DownloadNotificationPrompt.GRANTED_CONFIRMATION
                    else -> DownloadNotificationPrompt.OFFER_OPT_IN
                }
                assertEquals(
                    "running=$transferRunning notif=$notificationsGranted",
                    expected,
                    downloadNotificationPrompt(transferRunning, notificationsGranted),
                )
            }
        }
        // Queued work with offersMobileData = false (e.g. held for storage) must NOT advertise foreground notification progress.
        val queued = modelUiState(verifiedReady = false, workState = "ENQUEUED", waitingForWifi = false)
        assertFalse(queued.offersMobileData)
        assertFalse(queued.transferRunning)
        assertEquals(DownloadNotificationPrompt.HIDDEN, downloadNotificationPrompt(queued.transferRunning, notificationsGranted = false))
        assertEquals(DownloadNotificationPrompt.HIDDEN, downloadNotificationPrompt(queued.transferRunning, notificationsGranted = true))

        val waitingForWifi = modelUiState(verifiedReady = false, workState = "ENQUEUED", waitingForWifi = true)
        assertTrue(waitingForWifi.offersMobileData)
        assertFalse(waitingForWifi.transferRunning)
        assertEquals(DownloadNotificationPrompt.HIDDEN, downloadNotificationPrompt(waitingForWifi.transferRunning, notificationsGranted = false))
        assertEquals(DownloadNotificationPrompt.HIDDEN, downloadNotificationPrompt(waitingForWifi.transferRunning, notificationsGranted = true))

        val running = modelUiState(verifiedReady = false, workState = "RUNNING")
        assertTrue(running.transferRunning)
        assertEquals(DownloadNotificationPrompt.OFFER_OPT_IN, downloadNotificationPrompt(running.transferRunning, notificationsGranted = false))
        assertEquals(DownloadNotificationPrompt.GRANTED_CONFIRMATION, downloadNotificationPrompt(running.transferRunning, notificationsGranted = true))
    }

    @Test fun notificationsAreOptionalButMicrophoneIsRequired() {
        assertEquals(OnboardingStage.PRACTICE, onboardingStage(4, ready, AutoPasteAvailability.LIVE))
        assertEquals(OnboardingStage.DEMO, onboardingStage(3, ready, AutoPasteAvailability.LIVE))
        assertEquals(OnboardingStage.PERMISSIONS, onboardingStage(4, ready.copy(microphoneGranted = false), AutoPasteAvailability.LIVE))
        assertEquals(OnboardingStage.PERMISSIONS, onboardingStage(3, ready.copy(microphoneGranted = false), AutoPasteAvailability.LIVE))
    }

    @Test fun verifiedDownloadsAdvanceAndWelcomeRemainsAvailable() {
        assertEquals(OnboardingStage.PERMISSIONS, onboardingStage(1, ready, AutoPasteAvailability.LIVE))
        assertEquals(OnboardingStage.WELCOME, onboardingStage(0, ready, AutoPasteAvailability.LIVE))
    }

    @Test fun anOlderModelCheckCannotRevokeANewerPermissionAnswer() {
        val granted = AppReadiness(microphoneGranted = true, notificationsGranted = true, accessibility = AccessibilityPermissionCheck.GRANTED)
        val checkedBeforeGrant = AppReadiness(
            speechModelReady = true,
            speechEnginesReady = SpeechEngine.entries.toSet(),
            polishModelReady = true,
            onboardingPolishModelReady = true,
            eg1PolishModelReady = true,
            modelsChecked = true,
        )
        assertEquals(
            granted.copy(
                speechModelReady = true,
                speechEnginesReady = SpeechEngine.entries.toSet(),
                polishModelReady = true,
                onboardingPolishModelReady = true,
                eg1PolishModelReady = true,
                modelsChecked = true,
            ),
            granted.withVerifiedModels(checkedBeforeGrant),
        )
    }

    // ---- practice is judged from the row the owner named for the take, and nothing else ----

    private val ended = PracticeTake(held = false, transcriptId = 6L, ended = true)

    private fun row(status: String, result: String, id: Long = 6L) = TranscriptEntity(
        id = id, originalText = "um words", finalText = "Words.", createdAtMs = 1_000_000L, durationMs = 1_000L,
        speechEngine = "Parakeet", polishEngine = "none", polishLatencyMs = 0L, insertionResult = result, status = status,
    )

    @Test fun aRunningTakeHasNoVerdictYet() {
        assertNull(judgePracticeTake(ended.copy(ended = false), PracticeLesson.TAP, listOf(row(TranscriptEntity.STATUS_COMPLETED, InsertionResults.COMMITTED))))
    }

    @Test fun wordsThatReachedTheBoxByEitherRouteLand() {
        assertEquals(PracticeOutcome.LANDED, judgePracticeTake(ended, PracticeLesson.TAP, listOf(row(TranscriptEntity.STATUS_COMPLETED, InsertionResults.COMMITTED))))
        assertEquals(PracticeOutcome.LANDED, judgePracticeTake(ended, PracticeLesson.TAP, listOf(row(TranscriptEntity.STATUS_COMPLETED, InsertionResults.PASTED))))
    }

    @Test fun onlyTheRowTheOwnerNamedCounts() {
        // Another row, however it landed, is not this take's; a take the owner gave no row landed nothing.
        val other = row(TranscriptEntity.STATUS_COMPLETED, InsertionResults.COMMITTED, id = 9L)
        assertEquals(PracticeOutcome.NOTHING_LANDED, judgePracticeTake(ended, PracticeLesson.TAP, listOf(other)))
        assertEquals(PracticeOutcome.NOTHING_LANDED, judgePracticeTake(ended.copy(transcriptId = null), PracticeLesson.TAP, listOf(other)))
        // The owner deleted the row (a silent or cancelled take): nothing landed.
        assertEquals(PracticeOutcome.NOTHING_LANDED, judgePracticeTake(ended, PracticeLesson.TAP, emptyList()))
    }

    /** #560: `saved_unrouted` is the row the owner writes before the route, while the words may still commit. */
    @Test fun anInsertionStillRunningKeepsTheScreenWorking() {
        listOf(
            TranscriptEntity.STATUS_DRAFT,
            TranscriptEntity.STATUS_PROCESSING,
            TranscriptEntity.STATUS_SAVED_UNROUTED,
            TranscriptEntity.STATUS_READY_FOR_INSERTION,
        ).forEach { status ->
            assertEquals(status, PracticeOutcome.WORKING, judgePracticeTake(ended, PracticeLesson.TAP, listOf(row(status, "pending"))))
        }
    }

    @Test fun everyRowThatDidNotPutWordsInTheBoxIsNothingLanded() {
        // Copy-only after a missed insertion, an interrupted insertion, and the empty row a failed
        // recognition keeps: none of them landed words, and none claims to.
        listOf(
            row(TranscriptEntity.STATUS_COMPLETED, InsertionResults.COPY_ONLY),
            row(TranscriptEntity.STATUS_INSERTION_INTERRUPTED, InsertionResults.INSERTION_INTERRUPTED),
            row(TranscriptEntity.STATUS_ASR_ERROR, "pending").copy(finalText = ""),
        ).forEach { r -> assertEquals(r.status, PracticeOutcome.NOTHING_LANDED, judgePracticeTake(ended, PracticeLesson.TAP, listOf(r))) }
    }

    @Test fun theHoldLessonTellsATapFromAHold() {
        val landed = listOf(row(TranscriptEntity.STATUS_COMPLETED, InsertionResults.COMMITTED))
        assertEquals(PracticeOutcome.LANDED_BY_TAP, judgePracticeTake(ended.copy(held = false), PracticeLesson.HOLD, landed))
        assertEquals(PracticeOutcome.LANDED_BY_TAP, judgePracticeTake(ended.copy(held = null), PracticeLesson.HOLD, landed))
        assertEquals(PracticeOutcome.LANDED, judgePracticeTake(ended.copy(held = true), PracticeLesson.HOLD, landed))
        // The tap lesson does not care how the take was started.
        assertEquals(PracticeOutcome.LANDED, judgePracticeTake(ended.copy(held = true), PracticeLesson.TAP, landed))
    }

    /** #560: a take identified by takeId resolves off its terminal delivery result, even without a History row. */
    @Test fun anIdentifiedTakeResolvesFromTerminalDeliveryEvenWithoutAHistoryRow() {
        val identified = PracticeTake(held = false, transcriptId = null, ended = true, takeId = "take-1")
        val other = row(TranscriptEntity.STATUS_COMPLETED, InsertionResults.COMMITTED, id = 9L).copy(takeId = "take-other")
        // Before any terminal result or matching final row arrives: WORKING, never NOTHING_LANDED.
        assertEquals(PracticeOutcome.WORKING, judgePracticeTake(identified, PracticeLesson.TAP, emptyList()))
        assertEquals(PracticeOutcome.WORKING, judgePracticeTake(identified, PracticeLesson.TAP, listOf(other)))
        // Terminal COMMITTED/PASTED lands even when History save failed (rows is empty or still draft).
        val staleDraft = row(TranscriptEntity.STATUS_DRAFT, "pending", id = 99L).copy(takeId = "take-1")
        assertEquals(PracticeOutcome.LANDED, judgePracticeTake(identified, PracticeLesson.TAP, emptyList(), mapOf("take-1" to InsertionResults.COMMITTED)))
        assertEquals(PracticeOutcome.LANDED, judgePracticeTake(identified, PracticeLesson.TAP, listOf(staleDraft), mapOf("take-1" to InsertionResults.PASTED)))
        assertEquals(PracticeOutcome.LANDED_BY_TAP, judgePracticeTake(identified, PracticeLesson.HOLD, emptyList(), mapOf("take-1" to InsertionResults.COMMITTED)))
        // Non-landed terminal result or wordless/teardown sentinel yields NOTHING_LANDED even with a stale draft.
        assertEquals(PracticeOutcome.NOTHING_LANDED, judgePracticeTake(identified, PracticeLesson.TAP, emptyList(), mapOf("take-1" to TakeDeliveryObserver.RESULT_NOT_DELIVERED)))
        assertEquals(PracticeOutcome.NOTHING_LANDED, judgePracticeTake(identified, PracticeLesson.TAP, listOf(staleDraft), mapOf("take-1" to InsertionResults.COPY_ONLY)))
    }

    /**
     * #560 fell through a default: a status the practice table did not list was read as final. Every status
     * History declares must have an explicit reading, open or final, so the next one fails here rather than
     * on the founder's dashboard. The constants are read off the class, never typed out.
     */
    @Test fun everyHistoryStatusHasAnExplicitPracticeReading() {
        val statuses = TranscriptEntity::class.java.declaredFields
            .filter { java.lang.reflect.Modifier.isStatic(it.modifiers) && it.name.startsWith("STATUS_") }
            .associate { it.name to it.apply { isAccessible = true }.get(null) as String }
        assertTrue("found no STATUS_ constants, so this guard would pass about nothing", statuses.size >= 10)
        val unread = statuses.filterValues { practiceRowStillOpen(it) == null }
        assertEquals("statuses with no practice reading", emptyMap<String, String>(), unread)
        assertEquals(true, practiceRowStillOpen("saved_unrouted"))
        assertEquals(false, practiceRowStillOpen("completed"))
    }

    // ---- #563: the step the downloads move setup to is stored, and a setup finished elsewhere is complete ----

    @Test fun theDownloadsFinishingStoresThePermissionsStep() {
        assertEquals(2, onboardingStepToRecord(OnboardingStage.DOWNLOADS.ordinal, onboardingStage(1, ready, AutoPasteAvailability.LIVE)))
        // Once stored, nothing more to store; and a download still running stores nothing.
        assertNull(onboardingStepToRecord(OnboardingStage.PERMISSIONS.ordinal, onboardingStage(2, ready, AutoPasteAvailability.LIVE)))
        assertNull(onboardingStepToRecord(1, onboardingStage(1, ready.copy(speechModelReady = false, speechEnginesReady = emptySet()), AutoPasteAvailability.LIVE)))
        assertNull(onboardingStepToRecord(0, onboardingStage(0, ready, AutoPasteAvailability.LIVE)))
    }

    /** The cold-start connect window shows Permissions for a restored practice step; the step must survive it. */
    @Test fun aStageShownBehindTheStoredStepIsNeverStored() {
        val shown = onboardingStage(OnboardingStage.PRACTICE.ordinal, ready, AutoPasteAvailability.PERMITTED_NOT_RUNNING)
        assertEquals(OnboardingStage.PERMISSIONS, shown)
        assertNull(onboardingStepToRecord(OnboardingStage.PRACTICE.ordinal, shown))
    }

    /** #563: only a pinned take into a non-practice field is eligible to settle setup once insertion lands. */
    @Test fun onlyAPinnedNonPracticeFieldIsAnExternalSettlementTarget() {
        // Most third-party editors carry no view id; a pinned take into one still qualifies.
        assertTrue(isExternalSettlementTarget(DictationTargetPin.PINNED, null))
        assertTrue(isExternalSettlementTarget(DictationTargetPin.PINNED, "com.whatsapp:id/entry"))
        assertFalse(isExternalSettlementTarget(DictationTargetPin.PINNED, OnboardingViewModel.PRACTICE_FIELD_ID))
        assertFalse(isExternalSettlementTarget(DictationTargetPin.NO_TARGET, null))
        assertFalse(isExternalSettlementTarget(DictationTargetPin.INSERTION_BUSY, "com.whatsapp:id/entry"))
        // #589: an unpinned start that pinned late is judged by the late pin and its field.
        val telegram = com.envi.wispr.paste.LatePin("org.telegram.messenger:id/chat_input")
        assertTrue(isSettlementTargetAtDelivery(DictationTargetPin.NO_TARGET, null, telegram))
        assertTrue(isSettlementTargetAtDelivery(DictationTargetPin.NO_TARGET, null, com.envi.wispr.paste.LatePin(null)))
        assertFalse(isSettlementTargetAtDelivery(DictationTargetPin.NO_TARGET, null, com.envi.wispr.paste.LatePin(OnboardingViewModel.PRACTICE_FIELD_ID)))
        assertFalse(isSettlementTargetAtDelivery(DictationTargetPin.NO_TARGET, null, null))
        assertTrue(isSettlementTargetAtDelivery(DictationTargetPin.PINNED, "com.whatsapp:id/entry", null))
        assertFalse(isSettlementTargetAtDelivery(DictationTargetPin.INSERTION_BUSY, "x", telegram))
    }

    /** #631: unready Permissions starts neither demo-icon loads nor engine warm-up; MID and STANDARD both pre-warm once ready. */
    @Test fun demoIconAndEngineWarmUpGatesFollowPermissionsAndDeviceTier() {
        assertEquals(
            listOf(
                OnboardingStage.WELCOME,
                OnboardingStage.DOWNLOADS,
                OnboardingStage.PERMISSIONS,
                OnboardingStage.DEMO,
                OnboardingStage.PRACTICE,
            ),
            OnboardingStage.entries,
        )
        assertEquals(
            listOf(DeviceTier.BLOCKED, DeviceTier.MID, DeviceTier.STANDARD),
            DeviceTier.entries,
        )

        val expectedIconLoads = setOf(
            Triple(OnboardingStage.PERMISSIONS, true, false),
            Triple(OnboardingStage.PERMISSIONS, true, true),
            Triple(OnboardingStage.DEMO, false, true),
            Triple(OnboardingStage.DEMO, true, true),
        )
        for (stage in OnboardingStage.entries) {
            for (permissionsReady in listOf(false, true)) {
                for (demoShowsApps in listOf(false, true)) {
                    val cell = Triple(stage, permissionsReady, demoShowsApps)
                    assertEquals(
                        "shouldLoadOnboardingDemoIcons($cell)",
                        cell in expectedIconLoads,
                        shouldLoadOnboardingDemoIcons(stage, permissionsReady, demoShowsApps),
                    )
                }
            }
        }

        val expectedWarmUps = setOf(
            Triple(OnboardingStage.PERMISSIONS, true, DeviceTier.MID),
            Triple(OnboardingStage.DEMO, false, DeviceTier.MID),
            Triple(OnboardingStage.DEMO, true, DeviceTier.MID),
            Triple(OnboardingStage.PRACTICE, false, DeviceTier.MID),
            Triple(OnboardingStage.PRACTICE, true, DeviceTier.MID),
            Triple(OnboardingStage.PERMISSIONS, true, DeviceTier.STANDARD),
            Triple(OnboardingStage.DEMO, false, DeviceTier.STANDARD),
            Triple(OnboardingStage.DEMO, true, DeviceTier.STANDARD),
            Triple(OnboardingStage.PRACTICE, false, DeviceTier.STANDARD),
            Triple(OnboardingStage.PRACTICE, true, DeviceTier.STANDARD),
        )
        for (stage in OnboardingStage.entries) {
            for (permissionsReady in listOf(false, true)) {
                for (tier in DeviceTier.entries) {
                    val cell = Triple(stage, permissionsReady, tier)
                    assertEquals(
                        "shouldWarmOnboardingEngines($cell)",
                        cell in expectedWarmUps,
                        shouldWarmOnboardingEngines(stage, permissionsReady, tier),
                    )
                }
            }
        }
    }

    @Test fun backNeverWipesASavedStepDuringAReadinessFallback() {
        // Readiness fallbacks (shown stage behind saved step) disable BackHandler so Android handles Back cleanly.
        assertFalse(onboardingAllowsStepBack(OnboardingStage.PRACTICE.ordinal, OnboardingStage.PERMISSIONS))
        assertFalse(onboardingAllowsStepBack(OnboardingStage.PRACTICE.ordinal, OnboardingStage.DOWNLOADS))
        assertFalse(onboardingAllowsStepBack(OnboardingStage.DEMO.ordinal, OnboardingStage.PERMISSIONS))
        assertFalse(onboardingAllowsStepBack(OnboardingStage.DEMO.ordinal, OnboardingStage.DOWNLOADS))
        assertFalse(onboardingAllowsStepBack(OnboardingStage.PERMISSIONS.ordinal, OnboardingStage.DOWNLOADS))
        // Welcome never intercepts Back.
        for (step in -1..OnboardingStage.entries.size) {
            assertFalse("step=$step at WELCOME", onboardingAllowsStepBack(step, OnboardingStage.WELCOME))
        }
        // Normal stages past Welcome (and auto-advancing DOWNLOADS -> PERMISSIONS before commit) still step back.
        for (stage in listOf(OnboardingStage.DOWNLOADS, OnboardingStage.PERMISSIONS, OnboardingStage.DEMO, OnboardingStage.PRACTICE)) {
            assertTrue("stage=$stage at own step", onboardingAllowsStepBack(stage.ordinal, stage))
        }
        assertTrue(onboardingAllowsStepBack(OnboardingStage.DOWNLOADS.ordinal, OnboardingStage.PERMISSIONS))
    }

    @Test fun resumeDownloadsOnlyRestartsModelsThatActuallyNeedARestart() {
        val workStates: List<androidx.work.WorkInfo.State?> = listOf(null) + androidx.work.WorkInfo.State.entries
        for (alreadyReady in listOf(false, true)) {
            for (workState in workStates) {
                for (control in com.envi.wispr.models.ModelDeliveryControlState.entries) {
                    val expected = when {
                        alreadyReady -> false
                        control != com.envi.wispr.models.ModelDeliveryControlState.ACTIVE -> true
                        workState == androidx.work.WorkInfo.State.RUNNING ||
                            workState == androidx.work.WorkInfo.State.ENQUEUED ||
                            workState == androidx.work.WorkInfo.State.BLOCKED -> false
                        else -> true
                    }
                    assertEquals(
                        "shouldRestartOnboardingModel(ready=$alreadyReady, work=$workState, control=$control)",
                        expected,
                        shouldRestartOnboardingModel(alreadyReady, workState, control),
                    )
                }
            }
        }
    }
}
