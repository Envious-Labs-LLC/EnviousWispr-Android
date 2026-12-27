package com.envi.wispr.ui

import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.asr.SpeechRunFacts
import com.envi.wispr.dictionary.LearnedUseRoute
import com.envi.wispr.dictionary.ROUTE_S1
import com.envi.wispr.history.TranscriptEntity
import com.envi.wispr.polish.PolishPolicy
import com.envi.wispr.polish.S1ControlSettings
import com.envi.wispr.settings.AppPreferencesState
import com.envi.wispr.snippets.SnippetExpansion
import com.envi.wispr.vocabulary.CustomTerm
import com.envi.wispr.vocabulary.DictionaryVocabularyRevision
import com.envi.wispr.vocabulary.LearnedDictionaryPair
import com.envi.wispr.vocabulary.LearnedUseInventory
import com.envi.wispr.vocabulary.StructuredTermRestorer
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Product Outcome (W2-02): verifies cross-take preparation cancellation, Memory Saver `:dictionary`
 * warm-up suppression + post-speech-release `:polish` overlap, CR-P1-4b pre-polish raw transcript
 * Room checkpoint, cross-engine speech fallback notice, learned-warmup teardown race safety, and
 * Turkish-locale invariance for take IDs and language codes.
 */
class SessionSpeechRebindAndWarmupTest {
    private val rig = DictationSessionRig()

    @After
    fun tearDown() = rig.close()

    @Test
    fun cancelledTakeOnePreparationNeverCorruptsTakeTwoStateOrPreferences() {
        val take1MatcherEntered = CountDownLatch(1)
        val releaseTake1Matcher = CountDownLatch(1)
        val take1MatcherFinished = CountDownLatch(1)
        val take1PolicyHold = CompletableDeferred<Unit>()
        // Match production: capture is not bound yet before bindPipelineServices() runs.
        rig.pipeline.capture = null
        rig.policyHold = take1PolicyHold
        val coordinator1 = rig.coordinator(
            compileMatcher = {
                take1MatcherEntered.countDown()
                check(releaseTake1Matcher.await(10, TimeUnit.SECONDS)) { "take 1 matcher was never released" }
                take1MatcherFinished.countDown()
                throw IllegalStateException("late matcher failure after cancel")
            },
        )
        coordinator1.onCreated()
        rig.command(coordinator1, DictationSessionService.ACTION_START)
        assertTrue("take 1 entered matcher compile", take1MatcherEntered.await(10, TimeUnit.SECONDS))

        rig.command(coordinator1, DictationSessionService.ACTION_CANCEL)
        assertEquals(TerminalReason.CANCELLED_STARTING, rig.endings.awaitOne())
        rig.host.awaitStopped()

        // Start Take 2 with distinct custom words before releasing Take 1's blocked compileMatcher.
        val rig2 = DictationSessionRig()
        try {
            rig2.terms.value = listOf(CustomTerm(spelling = "EnviousWispr", aliases = listOf("envious whisper")))
            val coordinator2 = rig2.coordinator()
            coordinator2.onCreated()
            rig2.command(coordinator2, DictationSessionService.ACTION_START)
            rig2.surface.awaitShown()

            // Release Take 1's blocked matcher; Take 1's outer preparation job was cancelled, so it emits
            // zero preparation defects, never binds pipeline, and never disrupts Take 2.
            releaseTake1Matcher.countDown()
            assertTrue(take1MatcherFinished.await(10, TimeUnit.SECONDS))
            rig.onMain {}
            assertTrue("Take 1 policy job was cancelled", rig.policyCancelled)
            assertTrue("cancelled Take 1 never bound pipeline: ${rig.pipeline.events}", "bind" !in rig.pipeline.events)
            assertTrue(
                "cancelled Take 1 must emit 0 TakePreparationFailed defects: ${rig.defects}",
                rig.defects.none { it.first == "take_preparation_failed" },
            )

            rig2.command(coordinator2, DictationSessionService.ACTION_STOP)
            rig2.speech.awaitRequest().onResult("envious whisper rocks")
            rig2.polish.awaitRequest()
            assertEquals("EnviousWispr rocks", rig2.polish.lastRawText)
            rig2.onMain { rig2.polish.listener!!.onOutcome(rig2.polish.outcome("EnviousWispr rocks.")) }
            assertEquals(TerminalReason.COMPLETED, rig2.endings.awaitOne())
            rig2.host.awaitStopped()
            assertEquals(listOf(1L to "EnviousWispr rocks."), rig2.insertion.pastes.toList())
        } finally {
            releaseTake1Matcher.countDown()
            take1PolicyHold.complete(Unit)
            rig2.close()
        }
    }

    @Test
    fun memorySaverSkipsDictionaryWarmupAndTriggersLocalPolishWarmupAfterSpeechRelease() {
        val revision = checkNotNull(DictionaryVocabularyRevision.readable())
        val inventoryLoaded = CountDownLatch(1)
        val prewarmCalls = AtomicInteger(0)
        val snippetsEntered = CountDownLatch(1)
        val releaseSnippets = CompletableDeferred<Unit>()

        rig.preferenceStates.value = AppPreferencesState(memorySaverChoice = true)
        rig.polishPolicy = PolishPolicy.LocalS1(S1ControlSettings.DEFAULT)
        rig.polish.onWarmUp = { rig.timeline += "polishWarmUp" }
        val coordinator = rig.coordinator(
            loadLearnedInventory = {
                LearnedUseInventory(
                    revision,
                    listOf(LearnedDictionaryPair("heard", "spelling", "lesson", "basil", "Bazel")),
                    StructuredTermRestorer.compile(emptyList()),
                ).also { inventoryLoaded.countDown() }
            },
            chooseLearnedUse = { LearnedUseRoute(ROUTE_S1, "ms-on") },
            prewarmLearnedUse = {
                prewarmCalls.incrementAndGet()
                Closeable {}
            },
            matchSnippets = { raw ->
                snippetsEntered.countDown()
                releaseSnippets.await()
                SnippetExpansion.unchanged(raw)
            },
        )
        try {
            coordinator.onCreated()
            rig.command(coordinator, DictationSessionService.ACTION_START)
            rig.surface.awaitShown()
            assertTrue("learned inventory loaded", inventoryLoaded.await(10, TimeUnit.SECONDS))
            rig.onMain {}
            assertEquals("Memory Saver must skip :dictionary warmup during STARTING/RECORDING", 0, prewarmCalls.get())

            rig.command(coordinator, DictationSessionService.ACTION_STOP)
            val speechListener = rig.speech.awaitRequest()
            rig.onMain { speechListener.onResult("test words") }

            // Proves local polish warm-up begins immediately after releaseSpeech in parallel with snippet prep.
            assertTrue("snippet prep entered", snippetsEntered.await(10, TimeUnit.SECONDS))
            assertTrue(
                "local polish warm-up runs before snippet prep finishes",
                rig.polish.warmUpCompleted.await(10, TimeUnit.SECONDS),
            )
            releaseSnippets.complete(Unit)

            rig.polish.awaitRequest().onOutcome(rig.polish.outcome("Test words."))
            assertEquals(TerminalReason.COMPLETED, rig.endings.awaitOne())
            rig.host.awaitStopped()

            val releaseIdx = rig.timeline.indexOf("releaseSpeech")
            val warmIdx = rig.timeline.indexOf("polishWarmUp")
            assertTrue("releaseSpeech precedes polishWarmUp: ${rig.timeline}", releaseIdx in 0 until warmIdx)
            assertEquals("warmUpWithPolicy called exactly once", 1, rig.polish.warmed.count { it is PolishPolicy.LocalS1 })
            assertEquals("Memory Saver never warmed :dictionary", 0, prewarmCalls.get())
        } finally {
            releaseSnippets.complete(Unit)
        }

        // Control: with Memory Saver off, :dictionary warmup IS invoked once.
        val controlRig = DictationSessionRig()
        try {
            val controlPrewarm = CountDownLatch(1)
            controlRig.preferenceStates.value = AppPreferencesState(memorySaverChoice = false)
            val controlCoordinator = controlRig.coordinator(
                loadLearnedInventory = {
                    LearnedUseInventory(
                        revision,
                        listOf(LearnedDictionaryPair("heard", "spelling", "lesson", "basil", "Bazel")),
                        StructuredTermRestorer.compile(emptyList()),
                    )
                },
                chooseLearnedUse = { LearnedUseRoute(ROUTE_S1, "ms-off") },
                prewarmLearnedUse = {
                    controlPrewarm.countDown()
                    Closeable {}
                },
            )
            controlCoordinator.onCreated()
            controlRig.command(controlCoordinator, DictationSessionService.ACTION_START)
            controlRig.surface.awaitShown()
            assertTrue("Memory Saver off warms :dictionary", controlPrewarm.await(10, TimeUnit.SECONDS))
            controlRig.onMain { controlCoordinator.destroy() }
            controlRig.endings.awaitOne()
        } finally {
            controlRig.close()
        }
    }

    @Test
    fun rawTranscriptCheckpointedToRoomBeforePolishStartsAndFallbackNoticeShownOnce() {
        rig.preferenceStates.value = rig.preferenceStates.value.copy(speechEngine = SpeechEngine.COHERE_SMALL)
        val coordinator = rig.coordinator()
        coordinator.onCreated()
        rig.command(coordinator, DictationSessionService.ACTION_START)
        rig.surface.awaitShown()
        rig.command(coordinator, DictationSessionService.ACTION_STOP)
        val speechListener = rig.speech.awaitRequest()

        val fallbackFacts = SpeechRunFacts.of("parakeet-ultra", "cold", "open_failed", 420L, 180L, 0, 0)
        rig.onMain { speechListener.onEngineResult("draft words before kill", fallbackFacts) }
        val polishListener = rig.polish.awaitRequest()
        rig.awaitHistoryIdle()

        // Assert BEFORE polish completes: raw words are already durable in Room under originalText while finalText stays blank for rescue precedence.
        val checkpointRow = rig.dao.rows.values.single()
        assertEquals("draft words before kill", checkpointRow.originalText)
        assertEquals("", checkpointRow.finalText)
        assertEquals(TranscriptEntity.STATUS_PROCESSING, checkpointRow.status)
        assertEquals("Parakeet", checkpointRow.speechEngine)

        // Calm cross-engine fallback toast shown via application context exactly once.
        val expectedToastPrefix = "toast-app:Used Parakeet because Cohere Small wasn't ready."
        assertEquals(
            "expected calm fallback toast in ${rig.host.events}",
            1,
            rig.host.events.count { it.startsWith(expectedToastPrefix) },
        )

        // Completing polish updates the same row cleanly without duplicating the fallback notice.
        rig.onMain { polishListener.onOutcome(rig.polish.outcome("Draft words before kill.")) }
        assertEquals(TerminalReason.COMPLETED, rig.endings.awaitOne())
        rig.host.awaitStopped()
        val finalRow = rig.dao.rows.values.single()
        assertEquals("draft words before kill", finalRow.originalText)
        assertEquals("Draft words before kill.", finalRow.finalText)
        assertEquals(1, rig.host.events.count { it.startsWith(expectedToastPrefix) })

        // Control: when requested engine matches the engine that ran, no fallback notice is emitted.
        val controlRig = DictationSessionRig()
        try {
            controlRig.preferenceStates.value = controlRig.preferenceStates.value.copy(speechEngine = SpeechEngine.PARAKEET)
            val controlCoordinator = controlRig.coordinator()
            controlCoordinator.onCreated()
            controlRig.command(controlCoordinator, DictationSessionService.ACTION_START)
            controlRig.surface.awaitShown()
            controlRig.command(controlCoordinator, DictationSessionService.ACTION_STOP)
            val listener = controlRig.speech.awaitRequest()
            val normalFacts = SpeechRunFacts.of("parakeet-ultra", "warm", null, 50L, 90L, 0, 0)
            controlRig.onMain { listener.onEngineResult("normal words", normalFacts) }
            val controlPolish = controlRig.polish.awaitRequest()
            controlRig.onMain { controlPolish.onOutcome(controlRig.polish.outcome("Normal words.")) }
            assertEquals(TerminalReason.COMPLETED, controlRig.endings.awaitOne())
            controlRig.host.awaitStopped()
            assertTrue(
                "no fallback toast when requested engine ran: ${controlRig.host.events}",
                controlRig.host.events.none { it.startsWith("toast-app:Used ") },
            )
        } finally {
            controlRig.close()
        }
    }

    @Test
    fun learnedWarmupClosePreventsLatePrewarmHandleLeakAndEnglishCheckSurvivesTurkishLocale() {
        val revision = checkNotNull(DictionaryVocabularyRevision.readable())

        // Part A: IO finishSession runs while prewarmLearnedUse is mid-flight on Main -> handle closes immediately on return.
        val inventoryReady = CompletableDeferred<LearnedUseInventory?>()
        val prewarmEntered = CountDownLatch(1)
        val releasePrewarm = CountDownLatch(1)
        val releaseSpeechThrow = CountDownLatch(1)
        val finishReachedIdle = CountDownLatch(2)
        val handleClosed = CountDownLatch(1)
        val closedCount = AtomicInteger(0)

        rig.speech.requestFailure = IllegalStateException("synthetic worker failure")
        rig.speech.throwWhenReleased = releaseSpeechThrow
        rig.host.onPhaseUpdate = { phase ->
            if (phase == com.envi.wispr.shortcuts.DictationSurfaceState.Phase.IDLE) finishReachedIdle.countDown()
        }

        val coordinator = rig.coordinator(
            loadLearnedInventory = { inventoryReady.await() },
            chooseLearnedUse = { LearnedUseRoute(ROUTE_S1, "race-close") },
            prewarmLearnedUse = {
                prewarmEntered.countDown()
                check(releasePrewarm.await(10, TimeUnit.SECONDS)) { "prewarm latch not released" }
                Closeable {
                    closedCount.incrementAndGet()
                    handleClosed.countDown()
                }
            },
        )
        try {
            coordinator.onCreated()
            rig.command(coordinator, DictationSessionService.ACTION_START)
            rig.surface.awaitShown()
            rig.command(coordinator, DictationSessionService.ACTION_STOP)
            rig.speech.awaitRequest()

            // Inventory resolves while take is still PROCESSING/open -> prewarmLearnedUse enters on Main and blocks.
            inventoryReady.complete(
                LearnedUseInventory(
                    revision,
                    listOf(LearnedDictionaryPair("heard", "spelling", "lesson", "basil", "Bazel")),
                    StructuredTermRestorer.compile(emptyList()),
                ),
            )
            assertTrue("prewarm entered on main", prewarmEntered.await(10, TimeUnit.SECONDS))

            // Trigger failFromWorker -> finishSession -> closeLearnedWarmup() on IO while prewarmLearnedUse is still blocked on Main.
            releaseSpeechThrow.countDown()
            assertEquals(TerminalReason.ASR_CALLBACK_EXCEPTION, rig.endings.awaitOne())
            // announceError emits IDLE #1, then finishSession runs closeLearnedWarmup() and emits IDLE #2.
            assertTrue("finishSession ran closeLearnedWarmup on IO", finishReachedIdle.await(10, TimeUnit.SECONDS))

            // Release prewarmLearnedUse: its returned handle must close immediately instead of leaking.
            releasePrewarm.countDown()
            assertTrue("late prewarm handle closed immediately", handleClosed.await(10, TimeUnit.SECONDS))
            assertEquals(1, closedCount.get())
            rig.host.awaitStopped()
            assertEquals("closed exactly once", 1, closedCount.get())
        } finally {
            inventoryReady.complete(null)
            releaseSpeechThrow.countDown()
            releasePrewarm.countDown()
        }

        // Part B: Turkish locale (tr-TR) preserves ASCII lowercase UUID takeId and evaluates "EN-US" as English.
        val previousLocale = Locale.getDefault()
        val trRig = DictationSessionRig()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val captured = CountDownLatch(1)
            val checked = AtomicBoolean(false)
            val trInventory = LearnedUseInventory(
                revision,
                listOf(LearnedDictionaryPair("heard", "spelling", "lesson", "basil", "Bazel")),
                StructuredTermRestorer.compile(emptyList()),
            )
            val trCoordinator = trRig.coordinator(
                loadLearnedInventory = { trInventory.also { captured.countDown() } },
                checkLearnedUse = { proposal, _, _, _, _ ->
                    checked.set(true)
                    proposal.text == "Run Bazel on the build target."
                },
            )
            trCoordinator.onCreated()
            trRig.command(trCoordinator, DictationSessionService.ACTION_START)
            trRig.surface.awaitShown()
            assertTrue("inventory loaded", captured.await(10, TimeUnit.SECONDS))
            val takeId = trRig.capture.currentTakeId
            assertTrue("takeId stays ASCII lowercase under tr-TR: $takeId", takeId.all { it in '0'..'9' || it in 'a'..'f' || it == '-' })

            trRig.command(trCoordinator, DictationSessionService.ACTION_STOP)
            val speechListener = trRig.speech.awaitRequest()
            trRig.onMain { speechListener.onResult("run basil on the build target") }
            val polishListener = trRig.polish.awaitRequest()
            trRig.onMain { polishListener.onOutcome(trRig.polish.outcome("Run basil on the build target.", languageCode = "EN-US")) }

            assertEquals(TerminalReason.COMPLETED, trRig.endings.awaitOne())
            trRig.host.awaitStopped()
            assertTrue("EN-US evaluated as English under tr-TR", checked.get())
            assertEquals(listOf(1L to "Run Bazel on the build target."), trRig.insertion.pastes.toList())
        } finally {
            Locale.setDefault(previousLocale)
            trRig.close()
        }
    }

    @Test
    fun rescuedFinishedTranscriptUpgradesRawCheckpointAndMidPolishKillPromotesRawWords() = kotlinx.coroutines.runBlocking {
        // Subcase A: SIGKILL after polish + RescuedWords file write, before final Room write.
        // Recovery must preserve the rescued finished text instead of keeping raw words and deleting the rescue file.
        val takeA = "11111111-1111-1111-1111-111111111111"
        val rowAId = rig.dao.insert(
            TranscriptEntity(
                originalText = "raw spoken words",
                finalText = "",
                createdAtMs = 1_000L,
                durationMs = 2_000L,
                speechEngine = "Parakeet",
                polishEngine = "not_recorded",
                polishLatencyMs = 0L,
                insertionResult = "pending",
                status = TranscriptEntity.STATUS_PROCESSING,
                stateChangedAtMs = 1_000L,
                takeId = takeA,
            ),
        )
        val rescueFileA = java.io.File(rig.rescueDir, "$takeA.words")
        rescueFileA.writeText("1000:engine-${SpeechEngine.PARAKEET.id}\nPolished finished words.")

        // Subcase B: SIGKILL mid-polish with NO rescue file -> recovery promotes raw originalText into finalText.
        val takeB = "22222222-2222-2222-2222-222222222222"
        val rowBId = rig.dao.insert(
            TranscriptEntity(
                originalText = "raw words before kill",
                finalText = "",
                createdAtMs = 1_000L,
                durationMs = 2_000L,
                speechEngine = "Parakeet",
                polishEngine = "not_recorded",
                polishLatencyMs = 0L,
                insertionResult = "pending",
                status = TranscriptEntity.STATUS_PROCESSING,
                stateChangedAtMs = 1_000L,
                takeId = takeB,
            ),
        )

        // Subcase C: already-finalized row stays untouched by recovery.
        val takeC = "33333333-3333-3333-3333-333333333333"
        val rowCId = rig.dao.insert(
            TranscriptEntity(
                originalText = "old raw",
                finalText = "Already finished.",
                createdAtMs = 1_000L,
                durationMs = 2_000L,
                speechEngine = "Parakeet",
                polishEngine = "Local S1",
                polishLatencyMs = 50L,
                insertionResult = "pasted",
                status = TranscriptEntity.STATUS_COMPLETED,
                stateChangedAtMs = 1_000L,
                takeId = takeC,
            ),
        )
        val rescueFileC = java.io.File(rig.rescueDir, "$takeC.words")
        rescueFileC.writeText("1000:engine-${SpeechEngine.PARAKEET.id}\nStale rescue text.")

        val recoveryClock = 1_000L + com.envi.wispr.history.TranscriptRepository.STALE_OPEN_ROW_AGE_MS + 1_000L
        val coordinator = com.envi.wispr.history.HistoryRecoveryCoordinator(
            repository = rig.transcripts,
            rescuedWords = rig.rescuedWords,
            scope = rig.saveScope,
            clock = { recoveryClock },
            log = { rig.log.log(it) },
            warn = { rig.log.warn(it) },
            recordRecovered = {},
        )
        val outcome = coordinator.recover().await()
        assertEquals("no recovery failure", null, outcome.failure)

        val rowA = checkNotNull(rig.dao.rows[rowAId])
        assertEquals("Polished finished words.", rowA.finalText)
        assertEquals(TranscriptEntity.STATUS_INSERTION_INTERRUPTED, rowA.status)
        assertTrue("rescue file settled after upgrade", !rescueFileA.exists())

        val rowB = checkNotNull(rig.dao.rows[rowBId])
        assertEquals("raw words before kill", rowB.originalText)
        assertEquals("raw words before kill", rowB.finalText)
        assertEquals(TranscriptEntity.STATUS_INTERRUPTED, rowB.status)

        val rowC = checkNotNull(rig.dao.rows[rowCId])
        assertEquals("Already finished.", rowC.finalText)
        assertEquals(TranscriptEntity.STATUS_COMPLETED, rowC.status)
    }
}
