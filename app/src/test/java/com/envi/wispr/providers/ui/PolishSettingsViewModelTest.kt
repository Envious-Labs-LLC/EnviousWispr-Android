package com.envi.wispr.providers.ui

import android.content.SharedPreferences
import androidx.lifecycle.viewModelScope
import com.envi.wispr.polish.PolishFailure
import com.envi.wispr.providers.DiscoveredModel
import com.envi.wispr.providers.ModelAccess
import com.envi.wispr.providers.ModelListCache
import com.envi.wispr.providers.PolishMode
import com.envi.wispr.providers.Provider
import com.envi.wispr.providers.ProviderCancellation
import com.envi.wispr.providers.ProviderConfigurationRepository
import com.envi.wispr.providers.ProviderDiscovery
import com.envi.wispr.providers.ProviderKeyCheck
import com.envi.wispr.providers.ProviderModelDiscoverer
import com.envi.wispr.providers.SecretStore
import com.envi.wispr.providers.SelfHostedProtocol
import com.envi.wispr.providers.capabilities
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Product Outcome (#218): the AI Polish tab keeps its promises after it moved into its own view model. The
 * mode the user tapped last is the one the phone keeps, every save reports its own completion, and a model
 * list lands only on the page it was asked for.
 *
 * Main is one real thread, as on a phone, and the view model's own `Dispatchers.IO` is real too. Every IO
 * step a row is about is held by a latch in a fake and released by the row; the row then waits for that
 * tap's own coroutine to finish (its `Job`), which is a completion signal, not a guess at a time. Every
 * wait has a deadline and fails loudly when the signal never comes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PolishSettingsViewModelTest {
    private val mainThread: ExecutorService = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "test-main").apply { isDaemon = true } }
    private val main = mainThread.asCoroutineDispatcher()
    private val settingsPrefs = FakePreferences()
    private val cachePrefs = FakePreferences()
    private val secrets = FakeSecrets()
    private val discoverer = GatedDiscoverer()
    private lateinit var viewModel: PolishSettingsViewModel

    @Before fun setUp() {
        Dispatchers.setMain(main)
    }

    @After fun tearDown() {
        // Main is reset whatever fails first, so one stuck row never hands its dispatcher to the next row.
        try {
            discoverer.releaseAll()
            secrets.releaseAll()
            settingsPrefs.releaseAll()
            cachePrefs.releaseAll()
            if (::viewModel.isInitialized) {
                val scope = viewModel.viewModelScope.coroutineContext.job
                scope.cancel()
                // Every coroutine still resuming through Main finishes before Main is reset under it.
                runBlocking { withTimeout(DEADLINE_MS) { scope.join() } }
            }
        } finally {
            mainThread.shutdownNow()
            try {
                check(mainThread.awaitTermination(DEADLINE_MS, TimeUnit.MILLISECONDS)) { "Main never went idle" }
            } finally {
                Dispatchers.resetMain()
                main.close()
            }
        }
    }

    /** Builds the view model and returns the job of its initial load, the one coroutine `init` launches. */
    private fun build(): Job {
        val repository = ProviderConfigurationRepository(settingsPrefs, secrets) { _, _ -> ProviderKeyCheck.Accepted }
        return onMain {
            viewModel = PolishSettingsViewModel(repository, discoverer, ModelListCache(cachePrefs))
            viewModel.viewModelScope.coroutineContext.job.children.single()
        }
    }

    /** Runs [block] on Main, the way a tap arrives, and returns its result with the one coroutine it launched. */
    private fun <T> tap(block: () -> T): Pair<T, Job> = onMain {
        val scope = viewModel.viewModelScope.coroutineContext.job
        val before = scope.children.toSet()
        val result = block()
        result to (scope.children.toSet() - before).single()
    }

    private fun <T> onMain(block: () -> T): T = runBlocking(main) { block() }

    private fun awaitDone(vararg jobs: Job) = runBlocking {
        withTimeout(DEADLINE_MS) { jobs.forEach { it.join() } }
    }

    private fun awaitSettings(predicate: (ProviderSettingsUiState) -> Boolean): ProviderSettingsUiState =
        runBlocking { withTimeout(DEADLINE_MS) { viewModel.settings.first(predicate) } }

    @Test fun refreshKeepsQualificationAndLastResultFromOneProcessingSnapshot() {
        val gpu = com.envi.wispr.processing.ProcessingBackend.GPU
        val cpu = com.envi.wispr.processing.ProcessingBackend.CPU
        val ctx = "a".repeat(64)
        val pref = com.envi.wispr.processing.ProcessingPreference.DEFAULT
        val oldUsage = com.envi.wispr.processing.ProcessingUsage(gpu, ctx, pref, true, generationStamp = com.envi.wispr.processing.ProcessingEvidenceStamp(1, 100))
        val old = com.envi.wispr.processing.ProcessingObservation("old", 1, 100, "local", com.envi.wispr.polish.PolishReason.POLISHED, pref, oldUsage, 1)
        settingsPrefs.values["s1_processing_qualification"] = com.envi.wispr.processing.ProcessingQualification.of(ctx, setOf(gpu, cpu)).encode()
        settingsPrefs.values["latest_processing_result"] = old.encode()
        // Pause after loadProcessingDetails() has captured its atomic snapshot (during storedProviders,
        // which does not hold PROCESSING_LOCK), then mutate processing state concurrently.
        val afterProcessing = secrets.holdNextStoredProviders()
        val load = build()
        afterProcessing.awaitEntered()
        val repository = ProviderConfigurationRepository(settingsPrefs, secrets) { _, _ -> ProviderKeyCheck.Accepted }
        val failed = com.envi.wispr.processing.ProcessingUsage(cpu, ctx, pref, true, "gpu", loadStamp = com.envi.wispr.processing.ProcessingEvidenceStamp(1, 200), generationStamp = com.envi.wispr.processing.ProcessingEvidenceStamp(1, 210))
        repository.recordProcessing(com.envi.wispr.processing.ProcessingObservation("new", 2, 200, "local", com.envi.wispr.polish.PolishReason.POLISHED, pref, failed, 2))
        afterProcessing.release(); awaitDone(load)
        val ui = viewModel.settings.value
        assertEquals("old", ui.latestProcessingResult!!.takeId)
        assertTrue(gpu in ui.s1Qualification.backends)
        assertFalse("The world changed, so an old result/new qualification pair would be torn", gpu in repository.loadS1Qualification().backends)
    }

    /**
     * Product Outcome (#559): a result saved before the fix recorded a local timeout as a runtime failure. When this
     * fails, the user sees "could not start" on every processing route after one slow take, while a real runtime
     * failure still shows it.
     */
    @Test fun aSavedTimeoutFromBeforeTheFixPaintsNoRuntimeFailureButARealOneStillDoes() {
        val model = com.envi.wispr.polish.LocalPolishModel.S1_MINI
        val runtime = com.envi.wispr.polish.S1RuntimeKind.runtimeKindFor(model)
        val ctx = com.envi.wispr.processing.ProcessingEnvironment.s1ContextId(model.descriptor(), runtime)
        val implemented = com.envi.wispr.processing.ProcessingEnvironment.implementedBackends(runtime, model)
        val pref = com.envi.wispr.processing.ProcessingPreference.DEFAULT.custom(implemented.toList())
        settingsPrefs.values["s1_processing"] = pref.encode()
        awaitDone(build())
        fun show(id: String, reason: com.envi.wispr.polish.PolishReason): Map<com.envi.wispr.processing.ProcessingBackend, com.envi.wispr.processing.ProcessingCheckStatus?> {
            val usage = com.envi.wispr.processing.ProcessingUsage(null, ctx, pref, false, "", runtimeFailed = true, modelId = model.wire,
                generationStamp = com.envi.wispr.processing.ProcessingEvidenceStamp(1, 200))
            settingsPrefs.values["latest_processing_result"] = com.envi.wispr.processing.ProcessingObservation(id, 1, 100, "local", reason, pref, usage, 1).encode()
            // The fake store fires no change listener, so each read is the stream's own first emission.
            val observing = viewModel.viewModelScope.launch { viewModel.observeProcessingUpdates() }
            try { return awaitSettings { it.latestProcessingResult?.takeId == id }.processingChecks } finally { observing.cancel(); awaitDone(observing) }
        }
        assertEquals("a saved timeout was shown as software that could not start", emptyMap<com.envi.wispr.processing.ProcessingBackend, com.envi.wispr.processing.ProcessingCheckStatus?>(),
            show("legacy-timeout", com.envi.wispr.polish.PolishReason.LOCAL_TIMEOUT))
        assertEquals(implemented.associateWith { com.envi.wispr.processing.ProcessingCheckStatus.RUNTIME_FAILED },
            show("runtime-failure", com.envi.wispr.polish.PolishReason.LOCAL_NOT_READY))
    }

    /**
     * Product Outcome (#559): a timeout's load failure is shown only where the saved evidence kept it. When this fails,
     * the user sees a newer "could not start" check result replaced by an older "could not load" one.
     */
    @Test fun aLateTimeoutLoadFailureCannotOverwriteANewerCheckButAWinningOneIsShown() {
        val model = com.envi.wispr.polish.LocalPolishModel.S1_MINI
        val runtime = com.envi.wispr.polish.S1RuntimeKind.runtimeKindFor(model)
        val ctx = com.envi.wispr.processing.ProcessingEnvironment.s1ContextId(model.descriptor(), runtime)
        val route = com.envi.wispr.processing.ProcessingEnvironment.implementedBackends(runtime, model).first()
        val pref = com.envi.wispr.processing.ProcessingPreference.DEFAULT.custom(listOf(route))
        settingsPrefs.values["s1_processing"] = pref.encode()
        awaitDone(build())
        // No check client in this rig, so a check answers RUNTIME_FAILED at once.
        onMain { viewModel.checkProcessing(route) }
        assertEquals("the newer check was not staged", com.envi.wispr.processing.ProcessingCheckStatus.RUNTIME_FAILED, viewModel.settings.value.processingChecks[route])
        fun show(id: String, savedStamp: Long): com.envi.wispr.processing.ProcessingCheckStatus? {
            settingsPrefs.values["s1_processing_qualification"] = com.envi.wispr.processing.ProcessingQualification.of(ctx, setOf(route))
                .observed(emptySet(), setOf(route), false, 0, com.envi.wispr.processing.ProcessingEvidenceStamp(1, savedStamp)).encode()
            val usage = com.envi.wispr.processing.ProcessingUsage(null, ctx, pref, false, route.wire, modelId = model.wire,
                loadStamp = com.envi.wispr.processing.ProcessingEvidenceStamp(1, 100), generationStamp = com.envi.wispr.processing.ProcessingEvidenceStamp(1, 200))
            settingsPrefs.values["latest_processing_result"] = com.envi.wispr.processing.ProcessingObservation(id, 1, 100, "local", com.envi.wispr.polish.PolishReason.LOCAL_TIMEOUT, pref, usage, 1).encode()
            val observing = viewModel.viewModelScope.launch { viewModel.observeProcessingUpdates() }
            try { return awaitSettings { it.latestProcessingResult?.takeId == id }.processingChecks[route] } finally { observing.cancel(); awaitDone(observing) }
        }
        assertEquals("an older load failure replaced the newer check", com.envi.wispr.processing.ProcessingCheckStatus.RUNTIME_FAILED, show("late", savedStamp = 300))
        assertEquals("a load failure the evidence kept was not shown", com.envi.wispr.processing.ProcessingCheckStatus.LOAD_FAILED, show("kept", savedStamp = 100))
    }

    @Test fun switchingLocalPolishModelPersistsSelectionPreservesS1PreferenceAndClearsChecks() {
        val customOrder = com.envi.wispr.processing.ProcessingPreference.DEFAULT.custom(
            listOf(com.envi.wispr.processing.ProcessingBackend.GPU, com.envi.wispr.processing.ProcessingBackend.CPU),
        )
        val s1Ctx = com.envi.wispr.processing.ProcessingEnvironment.s1ContextId(
            com.envi.wispr.polish.LocalPolishModel.S1_MINI.descriptor(),
            com.envi.wispr.polish.S1RuntimeKind.PORTABLE_CPU,
        )
        val eg1Ctx = com.envi.wispr.processing.ProcessingEnvironment.s1ContextId(
            com.envi.wispr.polish.LocalPolishModel.EG1_MICRO.descriptor(),
            com.envi.wispr.polish.S1RuntimeKind.MNN_CPU,
        )
        settingsPrefs.values["s1_processing"] = customOrder.encode()
        settingsPrefs.values["s1_processing_qualification"] = com.envi.wispr.processing.ProcessingQualification.of(
            s1Ctx,
            setOf(com.envi.wispr.processing.ProcessingBackend.CPU),
        ).encode()
        settingsPrefs.values["eg1_processing_qualification"] = com.envi.wispr.processing.ProcessingQualification.of(
            eg1Ctx,
            setOf(com.envi.wispr.processing.ProcessingBackend.CPU),
        ).encode()
        awaitDone(build())
        assertEquals(com.envi.wispr.polish.LocalPolishModel.S1_MINI, viewModel.settings.value.localPolishModel)
        assertEquals(customOrder, viewModel.settings.value.s1Processing)

        // Start a CPU check (null client transitions immediately to RUNTIME_FAILED in processingChecks).
        onMain { viewModel.checkProcessing(com.envi.wispr.processing.ProcessingBackend.CPU) }
        assertTrue(viewModel.settings.value.processingChecks.containsKey(com.envi.wispr.processing.ProcessingBackend.CPU))

        val (switchSeq, switchJob) = tap { viewModel.setLocalPolishModel(com.envi.wispr.polish.LocalPolishModel.EG1_MICRO) }
        awaitDone(switchJob)
        val eg1Ui = awaitSettings { it.writeSequence == switchSeq }
        assertEquals(com.envi.wispr.polish.LocalPolishModel.EG1_MICRO, eg1Ui.localPolishModel)
        assertEquals(com.envi.wispr.polish.LocalPolishModel.EG1_MICRO.wire, settingsPrefs.values["local_polish_model"])
        assertEquals(com.envi.wispr.processing.ProcessingPreference.DEFAULT, eg1Ui.s1Processing)
        assertEquals(eg1Ctx, eg1Ui.s1Qualification.contextId)
        assertTrue("switching models clears stale processing check badges", eg1Ui.processingChecks.isEmpty())

        // Delayed S1 processing observation while EG-1 Micro is active must not stamp failure badges onto EG-1.
        val repository = ProviderConfigurationRepository(settingsPrefs, secrets) { _, _ -> ProviderKeyCheck.Accepted }
        val s1Failure = com.envi.wispr.processing.ProcessingUsage(
            com.envi.wispr.processing.ProcessingBackend.CPU,
            s1Ctx,
            customOrder,
            false,
            "gpu",
            runtimeFailed = true,
            modelId = com.envi.wispr.polish.LocalPolishModel.S1_MINI.wire,
        )
        repository.recordProcessing(
            com.envi.wispr.processing.ProcessingObservation("delayed-s1", 3, 300, "local", com.envi.wispr.polish.PolishReason.LOCAL_FAILED, customOrder, s1Failure, 3),
        )
        // This store has no change notifications. Observe the saved result through the initial snapshot.
        val obsJob = viewModel.viewModelScope.launch { viewModel.observeProcessingUpdates() }
        try {
            val observed = awaitSettings { it.latestProcessingResult?.takeId == "delayed-s1" }
            assertTrue("delayed S1 observation must not populate EG-1 checks", observed.processingChecks.isEmpty())
        } finally {
            obsJob.cancel()
            awaitDone(obsJob)
        }

        // Switching back to S1-mini restores the intact custom preference untouched.
        val (backSeq, backJob) = tap { viewModel.setLocalPolishModel(com.envi.wispr.polish.LocalPolishModel.S1_MINI) }
        awaitDone(backJob)
        val backUi = awaitSettings { it.writeSequence == backSeq }
        assertEquals(com.envi.wispr.polish.LocalPolishModel.S1_MINI, backUi.localPolishModel)
        assertEquals(customOrder, backUi.s1Processing)
    }
    @Test fun theInitialLoadPublishesBeforeTheFirstWriteItRacedWith() {
        val read = settingsPrefs.holdNextRead()
        val load = build()
        read.awaitEntered()
        // The load holds the lock and is parked inside its read; the tap queues behind it.
        val (sequence, write) = tap { viewModel.setPolishMode(PolishMode.OFF) }
        read.release()
        awaitDone(load, write)
        val settings = viewModel.settings.value
        assertEquals(1, sequence)
        assertEquals("the initial load landed over the write it raced with", sequence, settings.writeSequence)
        assertEquals(PolishMode.OFF, settings.mode)
        assertFalse(settings.loading)
    }

    /**
     * REVERT: remove `providerSettingsMutex.withLock` from `updateProviderSettings`. The second tap then
     * commits while the first is parked, the first commits last, and the phone keeps the mode tapped first.
     */
    @Test fun twoRapidModeTapsPersistTheLastOneTapped() {
        awaitDone(build())
        val firstCommit = settingsPrefs.holdNextCommit()
        val (first, firstWrite) = tap { viewModel.setPolishMode(PolishMode.OFF) }
        // Asserted, not assumed: the first tap's write took the lock on Main and is parked in its commit
        // before the second tap is made.
        firstCommit.awaitEntered()
        val (second, secondWrite) = tap { viewModel.setPolishMode(PolishMode.OFFLINE_S1) }
        // The second tap's first Main slice has run once Main drains past it. Serialized writes park it on
        // the lock inside that slice; a write path without the lock has already sent it to IO, so the row
        // lets it finish first, the worst order the pool can pick, and never leaves the verdict to a race.
        onMain { }
        val parkedBehindFirst = hasWaiter(settingsMutex())
        if (!parkedBehindFirst) awaitDone(secondWrite)
        firstCommit.release()
        awaitDone(firstWrite, secondWrite)
        assertEquals(listOf(1, 2), listOf(first, second))
        assertEquals("the mode tapped last is not the one the phone kept", PolishMode.OFFLINE_S1.name, settingsPrefs.values["mode"])
        assertTrue("the second tap did not wait behind the first tap's write", parkedBehindFirst)
        assertEquals(PolishMode.OFFLINE_S1, viewModel.settings.value.mode)
        assertEquals("an older write's completion landed after the last tap's", second, viewModel.settings.value.writeSequence)
    }

    @Test fun eachCompletedWritePublishesItsOwnSequenceWithItsMessage() {
        awaitDone(build())
        val name = Provider.OPENAI.capabilities().displayName
        val (saved, _) = tap {
            viewModel.saveProviderSettings(Provider.OPENAI, "gpt-test", null, "sk-test-key", SelfHostedProtocol.OPENAI_COMPATIBLE)
        }
        val afterSave = awaitSettings { it.writeSequence == saved }
        assertEquals("$name saved", afterSave.message)
        assertTrue(afterSave.credentialStored)
        val (removed, _) = tap { viewModel.removeProviderKey(Provider.OPENAI) }
        val afterRemove = awaitSettings { it.writeSequence == removed }
        assertEquals(saved + 1, removed)
        assertEquals("$name removed", afterRemove.message)
        assertFalse(afterRemove.credentialStored)
    }

    /** REVERT: drop `if (appliesNow())` from the empty-list branch of `discoverModels`. */
    @Test fun anEmptyListFromAnOlderCheckLeavesTheNewerCheckShowing() {
        awaitDone(build())
        val older = discoverer.hold("draft-1")
        val newer = discoverer.hold("draft-2")
        val (_, olderJob) = tap { viewModel.discoverModels(Provider.OPENAI, "draft-1") }
        older.awaitEntered()
        val (latest, _) = tap { viewModel.discoverModels(Provider.OPENAI, "draft-2") }
        newer.awaitEntered()
        older.release(ProviderDiscovery.Listed(emptyList(), fetchedAt = 1L))
        awaitDone(olderJob)
        val state = viewModel.providerDiscovery.value
        assertEquals(latest, state.sequence)
        assertEquals(ProviderDiscoveryUiState.Phase.CHECKING, state.phase)
        assertNull("an older Check's empty list replaced the newer Check", state.line)
    }

    /** REVERT: drop `if (appliesNow())` from the refused branch of `discoverModels`. */
    @Test fun aRefusalForAPageThatClosedNeverReachesTheOpenPage() {
        awaitDone(build())
        val closed = discoverer.hold("draft-openai")
        val open = discoverer.hold("draft-claude")
        val (_, closedJob) = tap { viewModel.discoverModels(Provider.OPENAI, "draft-openai") }
        tap { viewModel.discoverModels(Provider.CLAUDE, "draft-claude") }
        closed.awaitEntered()
        open.awaitEntered()
        closed.release(ProviderDiscovery.Refused(ProviderKeyCheck.Unverified(PolishFailure.BAD_REQUEST)))
        awaitDone(closedJob)
        val state = viewModel.providerDiscovery.value
        assertEquals(Provider.CLAUDE, state.provider)
        assertEquals(ProviderDiscoveryUiState.Phase.CHECKING, state.phase)
        assertNull("a refusal for a closed page reached the open page", state.line)
    }

    /** REVERT: remove `if (!appliesNow()) return@launch` before the final publication in `discoverModels`. */
    @Test fun aListForAPageThatClosedNeverReachesTheOpenPage() {
        awaitDone(build())
        val closed = discoverer.hold("draft-openai")
        val open = discoverer.hold("draft-claude")
        val (_, closedJob) = tap { viewModel.discoverModels(Provider.OPENAI, "draft-openai") }
        tap { viewModel.discoverModels(Provider.CLAUDE, "draft-claude") }
        closed.awaitEntered()
        open.awaitEntered()
        closed.release(ProviderDiscovery.Listed(listOf(model("gpt-test")), fetchedAt = 1L))
        awaitDone(closedJob)
        val state = viewModel.providerDiscovery.value
        assertEquals("another provider's list landed on the open page", Provider.CLAUDE, state.provider)
        assertEquals(ProviderDiscoveryUiState.Phase.CHECKING, state.phase)
        assertTrue(state.models.isEmpty())
    }

    /**
     * REVERT: make the stored-key cache write in `discoverModels` also require the active page (write only
     * when `appliesNow()`). The saved key's fresh list is then lost because the user opened another page.
     */
    @Test fun aStoredKeyListRefreshesItsCacheAfterItsPageCloses() {
        secrets.put(Provider.OPENAI, "stored-openai")
        awaitDone(build())
        val closed = discoverer.hold("stored-openai")
        val open = discoverer.hold("draft-claude")
        val (_, closedJob) = tap { viewModel.discoverModels(Provider.OPENAI, null) }
        tap { viewModel.discoverModels(Provider.CLAUDE, "draft-claude") }
        closed.awaitEntered()
        open.awaitEntered()
        closed.release(ProviderDiscovery.Listed(listOf(model("gpt-test")), fetchedAt = 7L))
        awaitDone(closedJob)
        val cached = ModelListCache(cachePrefs).read(Provider.OPENAI)
        assertNotNull("the saved key's list never reached its cache", cached)
        assertEquals(listOf("gpt-test"), cached!!.models.map { it.id })
        assertEquals(Provider.CLAUDE, viewModel.providerDiscovery.value.provider)
    }

    /** REVERT: drop the `isLatest` condition from the stored-key cache write in `discoverModels`. */
    @Test fun anOlderStoredKeyListNeverOverwritesTheCache() {
        secrets.put(Provider.OPENAI, "stored-openai")
        awaitDone(build())
        val older = discoverer.hold("stored-openai")
        val (_, olderJob) = tap { viewModel.discoverModels(Provider.OPENAI, null) }
        older.awaitEntered()
        val newer = discoverer.hold("stored-openai")
        tap { viewModel.discoverModels(Provider.OPENAI, null) }
        newer.awaitEntered()
        older.release(ProviderDiscovery.Listed(listOf(model("gpt-old")), fetchedAt = 1L))
        awaitDone(olderJob)
        assertNull("an older Check wrote the cache under a newer one", ModelListCache(cachePrefs).read(Provider.OPENAI))
    }

    /**
     * Product Outcome (W2-01: NET-03, NET-07): non-ASCII draft keys refuse cleanly without invoking
     * discovery, unexpected discoverer throws never crash viewModelScope, and starting a new discovery
     * cancels the previous ProviderCancellation for that provider.
     */
    @Test fun nonAsciiDraftRefusesWithoutTransportThrowingDiscovererDoesNotCrashAndNewDiscoveryCancelsPrevious() {
        awaitDone(build())

        // Non-ASCII draft fails immediately without calling discoverer.
        val callsBefore = discoverer.callCount()
        val (_, badJob) = tap { viewModel.discoverModels(Provider.OPENAI, "sk-\u200Babc") }
        awaitDone(badJob)
        assertEquals("invalid non-ASCII draft must never call discoverer", callsBefore, discoverer.callCount())
        assertEquals(ProviderDiscoveryUiState.Phase.FAILED, viewModel.providerDiscovery.value.phase)
        assertNotNull(viewModel.providerDiscovery.value.line)

        // Unexpected discoverer exception produces FAILED cleanly instead of crashing viewModelScope.
        val throwingGate = discoverer.hold("draft-throw")
        val (_, throwJob) = tap { viewModel.discoverModels(Provider.OPENAI, "draft-throw") }
        throwingGate.awaitEntered()
        throwingGate.releaseFailure(IllegalArgumentException("unexpected transport error"))
        awaitDone(throwJob)
        assertEquals(ProviderDiscoveryUiState.Phase.FAILED, viewModel.providerDiscovery.value.phase)

        // Overlapping discovery for the same provider cancels the previous ProviderCancellation.
        val first = discoverer.hold("draft-first")
        val second = discoverer.hold("draft-second")
        val (_, firstJob) = tap { viewModel.discoverModels(Provider.OPENAI, "draft-first") }
        first.awaitEntered()
        assertFalse(first.cancellation!!.isCancelled)
        val (_, secondJob) = tap { viewModel.discoverModels(Provider.OPENAI, "draft-second") }
        assertTrue("starting a newer discovery must cancel the previous ProviderCancellation", first.cancellation!!.isCancelled)
        second.awaitEntered()
        first.release(ProviderDiscovery.Listed(listOf(model("gpt-old")), fetchedAt = 1L))
        awaitDone(firstJob)
        second.release(ProviderDiscovery.Listed(listOf(model("gpt-new")), fetchedAt = 2L))
        awaitDone(secondJob)
        assertEquals(listOf("gpt-new"), viewModel.providerDiscovery.value.models.map { it.id })
    }

    /** The deadlines are real: a job that never finishes fails the row instead of hanging the suite. */
    @Test fun aSignalThatNeverComesFailsInsteadOfHanging() {
        val never = Job()
        val failure = runCatching { runBlocking { withTimeout(10) { never.join() } } }.exceptionOrNull()
        assertTrue(failure is TimeoutCancellationException)
        val hold = Hold(deadlineMs = 10)
        assertTrue(runCatching { hold.awaitEntered() }.exceptionOrNull() is IllegalStateException)
    }

    private fun model(id: String) = DiscoveredModel(id, id, ModelAccess.AVAILABLE, recommended = false)

    private fun settingsMutex(): Mutex = PolishSettingsViewModel::class.java.getDeclaredField("providerSettingsMutex")
        .apply { isAccessible = true }
        .get(viewModel) as Mutex

    /**
     * True when a coroutine is suspended waiting for [mutex]. kotlinx.coroutines counts a waiter as a
     * negative permit; the row fails loudly, never silently, if that field is renamed in an upgrade.
     */
    private fun hasWaiter(mutex: Mutex): Boolean {
        var type: Class<*>? = mutex.javaClass
        while (type != null) {
            val field = type.declaredFields.firstOrNull { it.name.startsWith("_availablePermits") }
            if (field != null) {
                field.isAccessible = true
                return (field.get(mutex) as Number).toInt() < 0
            }
            type = type.superclass
        }
        error("kotlinx.coroutines' Mutex no longer counts permits in _availablePermits; re-read how it records a waiter")
    }

    private companion object {
        const val DEADLINE_MS = 5_000L
    }

    /** One held call: the row waits until it is entered, then releases it. Both waits have a deadline. */
    private class Hold(private val deadlineMs: Long = DEADLINE_MS) {
        private val entered = CountDownLatch(1)
        private val released = CountDownLatch(1)

        fun enter() {
            entered.countDown()
            check(released.await(deadlineMs, TimeUnit.MILLISECONDS)) { "the held call was never released" }
        }

        fun awaitEntered() = check(entered.await(deadlineMs, TimeUnit.MILLISECONDS)) { "the held call was never reached" }

        fun release() = released.countDown()
    }

    /** A discoverer whose calls are held per key, in the order the row armed them, until the row answers. */
    private class GatedDiscoverer : ProviderModelDiscoverer {
        class Gate {
            val hold = Hold()
            @Volatile var answer: ProviderDiscovery = ProviderDiscovery.Listed(emptyList(), 0L)
            @Volatile var failure: Throwable? = null
            @Volatile var cancellation: ProviderCancellation? = null
            fun awaitEntered() = hold.awaitEntered()
            fun release(result: ProviderDiscovery) {
                answer = result
                hold.release()
            }
            fun releaseFailure(error: Throwable) {
                failure = error
                hold.release()
            }
        }

        private val armed = ConcurrentHashMap<String, ConcurrentLinkedQueue<Gate>>()
        private val all = ConcurrentLinkedQueue<Gate>()
        private val calls = java.util.concurrent.atomic.AtomicInteger()

        fun callCount(): Int = calls.get()

        fun hold(apiKey: String): Gate = Gate().also { gate ->
            armed.getOrPut(apiKey) { ConcurrentLinkedQueue() }.add(gate)
            all.add(gate)
        }

        fun releaseAll() = all.forEach { it.hold.release() }

        override fun discoverModels(provider: Provider, apiKey: String): ProviderDiscovery =
            discoverModels(provider, apiKey, ProviderCancellation())

        override fun discoverModels(
            provider: Provider,
            apiKey: String,
            cancellation: ProviderCancellation,
        ): ProviderDiscovery {
            calls.incrementAndGet()
            val gate = checkNotNull(armed[apiKey]?.poll()) { "no held discovery armed for this key" }
            gate.cancellation = cancellation
            gate.hold.enter()
            gate.failure?.let { throw it }
            return gate.answer
        }
    }

    private class FakeSecrets : SecretStore {
        private val keys = ConcurrentHashMap<Provider, String>()
        private var nextStoredProvidersHold: Hold? = null
        private val holds = ConcurrentLinkedQueue<Hold>()

        @Synchronized fun holdNextStoredProviders(): Hold = Hold().also { nextStoredProvidersHold = it; holds.add(it) }
        fun releaseAll() = holds.forEach { it.release() }
        @Synchronized private fun takeStoredProvidersHold(): Hold? = nextStoredProvidersHold.also { nextStoredProvidersHold = null }

        override fun put(provider: Provider, secret: String) { keys[provider] = secret }
        override fun get(provider: Provider): String? = keys[provider]
        override fun remove(provider: Provider) { keys.remove(provider) }
        override fun storedProviders(): Set<Provider> {
            takeStoredProvidersHold()?.enter()
            return keys.keys.toSet()
        }
    }

    /**
     * SharedPreferences in memory. A commit applies its whole batch at once, as the real one does. A row can
     * hold the NEXT `getAll` or the NEXT commit, and only that one, so no step the row is not about waits.
     */
    private class FakePreferences : SharedPreferences {
        val values = ConcurrentHashMap<String, Any>()
        private var nextRead: Hold? = null
        private var readNumber = 0
        private var numberedRead: Pair<Int, Hold>? = null
        private var nextCommit: Hold? = null
        private val holds = ConcurrentLinkedQueue<Hold>()

        @Synchronized fun holdRead(number: Int): Hold = Hold().also { numberedRead = number to it; holds.add(it) }
        @Synchronized fun holdNextRead(): Hold = Hold().also { nextRead = it; holds.add(it) }
        @Synchronized fun holdNextCommit(): Hold = Hold().also { nextCommit = it; holds.add(it) }
        fun releaseAll() = holds.forEach { it.release() }

        @Synchronized private fun takeRead(): Hold? = nextRead.also { nextRead = null }
        @Synchronized private fun takeCommit(): Hold? = nextCommit.also { nextCommit = null }

        override fun getAll(): MutableMap<String, *> {
            val numbered = synchronized(this) { readNumber++; numberedRead?.takeIf { it.first == readNumber }?.second }
            numbered?.enter()
            takeRead()?.enter()
            return HashMap(values)
        }
        override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = values[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val puts = HashMap<String, Any>()
            private val removes = HashSet<String>()
            private var clearAll = false
            override fun putString(key: String, value: String?) = apply { if (value == null) removes.add(key) else puts[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { if (values == null) removes.add(key) else puts[key] = values }
            override fun putInt(key: String, value: Int) = apply { puts[key] = value }
            override fun putLong(key: String, value: Long) = apply { puts[key] = value }
            override fun putFloat(key: String, value: Float) = apply { puts[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { puts[key] = value }
            override fun remove(key: String) = apply { removes.add(key) }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                takeCommit()?.enter()
                synchronized(this@FakePreferences) {
                    if (clearAll) values.clear()
                    removes.forEach { values.remove(it) }
                    values.putAll(puts)
                }
                return true
            }
            override fun apply() { commit() }
        }
    }
}
