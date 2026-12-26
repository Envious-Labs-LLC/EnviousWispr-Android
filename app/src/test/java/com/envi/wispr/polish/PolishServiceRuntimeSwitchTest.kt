package com.envi.wispr.polish

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import com.envi.wispr.cleanup.CleanupLanguage
import com.envi.wispr.cleanup.CleanupOptions
import com.envi.wispr.models.ModelDescriptor
import com.envi.wispr.processing.IProcessingCheckCallback
import com.envi.wispr.processing.ProcessingBackend
import com.envi.wispr.processing.ProcessingCheckResult
import com.envi.wispr.processing.ProcessingCheckStatus
import com.envi.wispr.processing.ProcessingEnvironment
import com.envi.wispr.processing.ProcessingPreference
import com.envi.wispr.processing.ProcessingQualification
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Product Outcome (audit finding #4): when [PolishService] fails to recover or clear resident state
 * after `resident.ensure` failures, leaks an old native runtime or misses poisoning on
 * [S1RuntimeReleaseException], or fails to close the outgoing runtime before creating the next one
 * during an `EG-1 Micro` <-> `S1-mini` switch, dictation either OOMs with two heavy models resident
 * or stalls/crashes subsequent takes instead of falling back to deterministic text.
 *
 * Drives the real [PolishService] AIDL binder and single-thread worker queue with a fake [S1Runtime]
 * and `@VisibleForTesting` [PolishServiceTestSeams].
 */
class PolishServiceRuntimeSwitchTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var filesRoot: File
    private lateinit var noBackupRoot: File
    private lateinit var testContext: Context
    private lateinit var service: PolishService
    private lateinit var binder: IPolishService

    private val events = CopyOnWriteArrayList<String>()
    private val endProcessReasons = CopyOnWriteArrayList<String>()
    private val requestIds = AtomicInteger(1)

    private var s1Selection: S1ModelSelection? = null
    private var eg1Selection: S1ModelSelection? = null
    private var s1ConfigOverride: ((PolishPolicy.LocalS1) -> S1LoadConfiguration)? = null
    private var runtimeFactory: ((S1RuntimeKind) -> S1Runtime)? = null
    private var s1HardwareKind: S1RuntimeKind = S1RuntimeKind.PORTABLE_CPU

    @Before
    fun setUp() {
        filesRoot = temp.newFolder("files")
        noBackupRoot = temp.newFolder("no_backup")
        val appInfo = ApplicationInfo()
        testContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getNoBackupFilesDir(): File = noBackupRoot
            override fun getApplicationInfo(): ApplicationInfo = appInfo
            override fun getPackageName(): String = "com.envi.wispr"
        }

        val s1File = File(temp.root, "s1-mini.gguf").apply { writeText("s1") }
        val eg1File = File(temp.root, "eg1-config.json").apply { writeText("eg1") }
        s1Selection = S1ModelSelection(s1File, "s1-stamp-v1", LocalPolishModel.S1_MINI.descriptor())
        eg1Selection = S1ModelSelection(eg1File, "eg1-stamp-v1", LocalPolishModel.EG1_MICRO.descriptor())

        service = PolishService().apply {
            testSeams = PolishServiceTestSeams(
                context = testContext,
                createRuntime = { kind, _, _ ->
                    events += "create:${kind.identity}"
                    runtimeFactory!!.invoke(kind)
                },
                resolveModel = { descriptor ->
                    when (descriptor.id) {
                        LocalPolishModel.S1_MINI.descriptorId -> s1Selection
                        LocalPolishModel.EG1_MICRO.descriptorId -> eg1Selection
                        else -> null
                    }
                },
                loadConfiguration = { policy ->
                    s1ConfigOverride?.invoke(policy) ?: defaultLoadConfig(policy)
                },
                runtimeKindFor = { model ->
                    when (model) {
                        LocalPolishModel.S1_MINI -> s1HardwareKind
                        LocalPolishModel.EG1_MICRO -> S1RuntimeKind.MNN_CPU
                    }
                },
                onEndProcess = { reason ->
                    events += "endProcess:$reason"
                    endProcessReasons += reason
                },
                languageDetector = MlKitLanguageDetector({ null }),
            )
            attachContextForTest(testContext)
        }
        binder = service.onBind(null) as IPolishService
    }

    @After
    fun tearDown() {
        if (::service.isInitialized) service.shutdownForTest()
    }

    private fun defaultLoadConfig(policy: PolishPolicy.LocalS1): S1LoadConfiguration {
        val kind = when (policy.model) {
            LocalPolishModel.S1_MINI -> s1HardwareKind
            LocalPolishModel.EG1_MICRO -> S1RuntimeKind.MNN_CPU
        }
        val descriptor = policy.model.descriptor()
        val stamp = when (policy.model) {
            LocalPolishModel.S1_MINI -> s1Selection?.installationStamp.orEmpty()
            LocalPolishModel.EG1_MICRO -> eg1Selection?.installationStamp.orEmpty()
        }
        return S1LoadConfiguration(
            contextId = ProcessingEnvironment.s1ContextId(descriptor, kind),
            implemented = ProcessingEnvironment.implementedBackends(kind, policy.model),
            preference = policy.processing,
            qualification = policy.qualification,
            artifactStamp = stamp,
        )
    }

    private fun localPolicy(
        model: LocalPolishModel,
        preference: ProcessingPreference = ProcessingPreference.DEFAULT,
    ): PolishPolicy.LocalS1 {
        val kind = when (model) {
            LocalPolishModel.S1_MINI -> s1HardwareKind
            LocalPolishModel.EG1_MICRO -> S1RuntimeKind.MNN_CPU
        }
        val contextId = ProcessingEnvironment.s1ContextId(model.descriptor(), kind)
        val implemented = ProcessingEnvironment.implementedBackends(kind, model)
        return PolishPolicy.LocalS1(
            control = S1ControlSettings.DEFAULT,
            processing = preference,
            qualification = ProcessingQualification.of(contextId, implemented),
            model = model,
        )
    }

    private fun warmAndAwait(policy: PolishPolicy.LocalS1) {
        binder.warmUpWithPolicy(policy)
        assertTrue("PolishService worker did not drain", service.awaitWorkerIdleForTest())
    }

    private fun polishAndAwait(raw: String, policy: PolishPolicy.LocalS1): PolishOutcome = runBlocking {
        val id = requestIds.getAndIncrement().toLong()
        val answer = CompletableDeferred<PolishOutcome>()
        binder.polishRequestForTake(
            id,
            raw,
            true,
            false,
            true,
            policy,
            "take-$id",
            object : IPolishCallback.Stub() {
                override fun onOutcome(outcome: PolishOutcome) {
                    answer.complete(outcome)
                }
            },
        )
        withTimeout(5_000L) { answer.await() }
    }

    private fun qualifyAndAwait(backend: ProcessingBackend, model: LocalPolishModel): ProcessingCheckResult = runBlocking {
        val id = requestIds.getAndIncrement().toLong()
        val answer = CompletableDeferred<ProcessingCheckResult>()
        binder.qualifyProcessingForModel(
            id,
            backend.wire,
            model.wire,
            object : IProcessingCheckCallback.Stub() {
                override fun onChecked(result: ProcessingCheckResult) {
                    answer.complete(result)
                }
            },
        )
        withTimeout(5_000L) { answer.await() }
    }

    private inner class FakeS1Runtime(
        private val tag: String,
        var loadAction: ((String, List<String>) -> String)? = null,
        var warmPrefixAction: (String, Long) -> Boolean = { _, _ -> true },
        var generateAction: (String, String, Int, Long) -> String? = { _, _, _, _ -> "Polished by $tag." },
        var closeAction: () -> Unit = {},
    ) : S1Runtime {
        var activeUnit: String = "unloaded"
        override var failedComputeUnits: String = ""
        override var initializationFailed: Boolean = false
        override val activeComputeUnit: String get() = activeUnit
        override var lastGeneration: GenerationEnd? = GenerationEnd("eos", 4L, 12L, 128)
        val warmPrompts = mutableListOf<String>()
        val generatedPrompts = mutableListOf<Pair<String, String>>()

        override fun load(modelPath: String, computeUnits: List<String>): String {
            events += "load:$tag:$computeUnits"
            val custom = loadAction
            if (custom != null) return custom(modelPath, computeUnits)
            activeUnit = computeUnits.first()
            return "loaded:$tag:$activeUnit"
        }

        override fun warmPrefix(systemPrompt: String, timeoutMs: Long): Boolean {
            events += "warm:$tag"
            warmPrompts += systemPrompt
            return warmPrefixAction(systemPrompt, timeoutMs)
        }

        override fun generate(systemPrompt: String, userPrompt: String, maxTokens: Int, timeoutMs: Long): String? {
            events += "generate:$tag"
            generatedPrompts += systemPrompt to userPrompt
            return generateAction(systemPrompt, userPrompt, maxTokens, timeoutMs)
        }

        override fun close() {
            events += "close:$tag"
            closeAction()
            activeUnit = "unloaded"
        }
    }

    /** resident.ensure failure: initialization/load failure clears readiness, leaves process unpoisoned, and falls back deterministically. */
    @Test
    fun residentEnsureLoadFailureClearsStateWithoutPoisoningAndFallsBackDeterministically() {
        val failing = FakeS1Runtime("s1-fail").apply {
            loadAction = { _, _ ->
                initializationFailed = true
                failedComputeUnits = "cpu"
                throw S1RuntimeInitializationException(IllegalStateException("init failed"))
            }
        }
        runtimeFactory = { failing }

        val policy = localPolicy(LocalPolishModel.S1_MINI)
        warmAndAwait(policy)

        assertFalse(binder.isLocalModelReady())
        assertTrue(binder.localModelStatus().contains("unavailable; deterministic fallback active"))
        assertNull(service.residentLoadedForTest)
        assertFalse("load failure must not poison process", service.isPoisonedForTest)
        assertTrue("load failure must not kill process", endProcessReasons.isEmpty())
        assertEquals("cpu" to true, service.lastLoadObservationForTest?.second)

        val outcome = polishAndAwait("uh please send the update today", policy)
        assertEquals(PolishReason.LOCAL_NOT_READY, outcome.reason)
        assertEquals("please send the update today", outcome.text)
    }

    /** resident.ensure failure: empty candidate set closes active runtime and fails ensure; unexpected compute unit fails ensure cleanly. */
    @Test
    fun residentEnsureEmptyCandidatesAndUnexpectedBackendClearResidentWithoutPoisoning() {
        val initial = FakeS1Runtime("s1-ok")
        runtimeFactory = { initial }

        val s1Policy = localPolicy(LocalPolishModel.S1_MINI)
        warmAndAwait(s1Policy)
        assertTrue(binder.isLocalModelReady())

        // 1. Empty supported candidates -> resident.ensure invokes release (closing initial) and throws IllegalArgumentException.
        s1ConfigOverride = { policy ->
            defaultLoadConfig(policy).copy(implemented = emptySet())
        }
        warmAndAwait(s1Policy)

        assertFalse(binder.isLocalModelReady())
        assertNull(service.residentLoadedForTest)
        assertFalse(service.isPoisonedForTest)
        assertTrue("empty candidates must release active runtime", events.contains("close:s1-ok"))
        assertTrue(endProcessReasons.isEmpty())

        // 2. Unexpected backend wire ("npu" vs [cpu]) -> resident.ensure throws IllegalStateException ("Unexpected processing path").
        s1ConfigOverride = null
        initial.loadAction = { _, _ ->
            initial.activeUnit = "npu" // Not in candidates [cpu]
            "loaded:npu"
        }
        warmAndAwait(s1Policy.copy(processing = ProcessingPreference.DEFAULT.retry()))

        assertFalse(binder.isLocalModelReady())
        assertNull(service.residentLoadedForTest)
        assertFalse(service.isPoisonedForTest)
        assertTrue(endProcessReasons.isEmpty())
    }

    /** S1RuntimeReleaseException during runtime replacement poisons engine, ends process, and fails-open all subsequent work. */
    @Test
    fun releaseFailureDuringModelSwapPoisonsProcessAndRoutesLaterRequestsToFallbackLane() {
        val stuckS1 = FakeS1Runtime("s1-stuck").apply {
            closeAction = { throw S1RuntimeReleaseException(IllegalStateException("close wedged")) }
        }
        runtimeFactory = { kind ->
            when (kind) {
                S1RuntimeKind.PORTABLE_CPU, S1RuntimeKind.GENIEX -> stuckS1
                S1RuntimeKind.MNN_CPU, S1RuntimeKind.MNN_OPENCL -> FakeS1Runtime("eg1-never-created")
            }
        }

        val s1Policy = localPolicy(LocalPolishModel.S1_MINI)
        warmAndAwait(s1Policy)
        assertTrue(binder.isLocalModelReady())

        val eg1Policy = localPolicy(LocalPolishModel.EG1_MICRO)
        warmAndAwait(eg1Policy)

        assertTrue("S1RuntimeReleaseException must poison service", service.isPoisonedForTest)
        assertFalse(binder.isLocalModelReady())
        assertNull(service.residentLoadedForTest)
        assertNull(service.activeRuntimeKindForTest)
        assertEquals(listOf("model replacement release failed"), endProcessReasons)
        assertEquals(true, service.lastLoadObservationForTest?.second?.second)
        assertFalse("new runtime must never be created if previous close threw", events.contains("create:${S1RuntimeKind.MNN_CPU.identity}"))

        // Subsequent request answers immediately from fallbackLane as LOCAL_FAILED without touching executor/runtime.
        val afterPoison = polishAndAwait("uh send the update", eg1Policy)
        assertEquals(PolishReason.LOCAL_FAILED, afterPoison.reason)
        assertEquals("send the update", afterPoison.text)

        // Subsequent qualification immediately refuses with RUNTIME_FAILED.
        val qualAfterPoison = qualifyAndAwait(ProcessingBackend.CPU, LocalPolishModel.EG1_MICRO)
        assertEquals(ProcessingCheckStatus.RUNTIME_FAILED, qualAfterPoison.status)
    }

    /** S1RuntimeReleaseException when model becomes unavailable on disk poisons engine and calls endProcess. */
    @Test
    fun releaseFailureOnUnavailableModelPoisonsAndEndsProcess() {
        val stuck = FakeS1Runtime("s1-stuck").apply {
            closeAction = { throw S1RuntimeReleaseException(IllegalStateException("release failed")) }
        }
        runtimeFactory = { stuck }

        val s1Policy = localPolicy(LocalPolishModel.S1_MINI)
        warmAndAwait(s1Policy)
        assertTrue(binder.isLocalModelReady())

        // Model disappears from storage; closing activeRuntime throws S1RuntimeReleaseException.
        s1Selection = null
        warmAndAwait(s1Policy)

        assertTrue(service.isPoisonedForTest)
        assertFalse(binder.isLocalModelReady())
        assertEquals(listOf("unavailable model release failed"), endProcessReasons)
    }

    /** S1RuntimeReleaseException inside resident.ensure's empty-candidates release path poisons engine. */
    @Test
    fun releaseFailureWhenCandidatesBecomeEmptyPoisonsAndEndsProcess() {
        val stuck = FakeS1Runtime("s1-stuck").apply {
            closeAction = { throw S1RuntimeReleaseException(IllegalStateException("empty-route close failed")) }
        }
        runtimeFactory = { stuck }

        val s1Policy = localPolicy(LocalPolishModel.S1_MINI)
        warmAndAwait(s1Policy)
        assertTrue(binder.isLocalModelReady())

        s1ConfigOverride = { policy -> defaultLoadConfig(policy).copy(implemented = emptySet()) }
        warmAndAwait(s1Policy)

        assertTrue(service.isPoisonedForTest)
        assertEquals(listOf("model replacement release failed"), endProcessReasons)
    }

    /** S1-mini <-> EG-1 Micro swap closes old runtime before constructing new one, preserves reuse on repeat, and routes prompts cleanly. */
    @Test
    fun s1MiniAndEg1MicroSwapClosesPriorRuntimeBeforeConstructingReplacement() {
        s1HardwareKind = S1RuntimeKind.GENIEX
        val s1First = FakeS1Runtime("s1-first")
        val eg1 = FakeS1Runtime("eg1")
        val s1Second = FakeS1Runtime("s1-second")
        var s1Count = 0

        runtimeFactory = { kind ->
            when (kind) {
                S1RuntimeKind.GENIEX, S1RuntimeKind.PORTABLE_CPU -> if (s1Count++ == 0) s1First else s1Second
                S1RuntimeKind.MNN_CPU, S1RuntimeKind.MNN_OPENCL -> eg1
            }
        }

        val s1Policy = localPolicy(LocalPolishModel.S1_MINI)
        val eg1Policy = localPolicy(LocalPolishModel.EG1_MICRO)

        // 1. Load S1-mini on GenieX (first backend GPU).
        warmAndAwait(s1Policy)
        assertTrue(binder.isLocalModelReady())
        assertEquals(S1RuntimeKind.GENIEX, service.selectedRuntimeForTest)
        assertEquals(listOf(S1Config.SYSTEM_PROMPT), s1First.warmPrompts)

        val s1Outcome = polishAndAwait("uh please send the quarterly report today", s1Policy)
        assertEquals(PolishReason.POLISHED, s1Outcome.reason)
        assertEquals("Polished by s1-first.", s1Outcome.text)
        assertEquals("S1-mini by Superwhisper (GPU)", s1Outcome.engine)

        // 2. Re-warming S1-mini with matching configuration must NOT reload or recreate.
        val eventsBeforeReuse = events.size
        warmAndAwait(s1Policy)
        assertEquals("matching warm-up must not create or close runtimes", eventsBeforeReuse, events.size)

        // 3. Swap S1-mini -> EG-1 Micro: s1First closes BEFORE eg1 is constructed.
        warmAndAwait(eg1Policy)
        assertTrue(binder.isLocalModelReady())
        assertEquals(S1RuntimeKind.MNN_CPU, service.selectedRuntimeForTest)
        assertEquals(listOf(EGOneNamedLanguagePromptBuilder.SYSTEM_PROMPT), eg1.warmPrompts)
        val closeS1Idx = events.indexOf("close:s1-first")
        val createEg1Idx = events.indexOf("create:${S1RuntimeKind.MNN_CPU.identity}")
        assertTrue("s1First must close before MNN runtime creation ($events)", closeS1Idx in 0 until createEg1Idx)

        val eg1Outcome = polishAndAwait("um schedule the meeting for Tuesday", eg1Policy)
        assertEquals(PolishReason.POLISHED, eg1Outcome.reason)
        assertEquals("Polished by eg1.", eg1Outcome.text)
        assertEquals("EG-1 Micro by Envious Labs (CPU)", eg1Outcome.engine)

        // 4. Swap EG-1 Micro -> S1-mini: eg1 closes BEFORE s1Second is constructed.
        warmAndAwait(s1Policy)
        assertTrue(binder.isLocalModelReady())
        assertEquals(S1RuntimeKind.GENIEX, service.selectedRuntimeForTest)
        val closeEg1Idx = events.indexOf("close:eg1")
        val createS1SecondIdx = events.lastIndexOf("create:${S1RuntimeKind.GENIEX.identity}")
        assertTrue("eg1 must close before replacement S1 runtime creation ($events)", closeEg1Idx in 0 until createS1SecondIdx)

        val s1SecondOutcome = polishAndAwait("uh please verify the second swap works cleanly", s1Policy)
        assertEquals(PolishReason.POLISHED, s1SecondOutcome.reason)
        assertEquals("Polished by s1-second.", s1SecondOutcome.text)
        assertTrue(s1Second.generatedPrompts.isNotEmpty())
        assertFalse(service.isPoisonedForTest)
        assertTrue(endProcessReasons.isEmpty())
    }

    /** Clean swap followed by failed load of replacement clears readiness without poisoning and permits clean recovery back. */
    @Test
    fun failedSwapAfterCleanCloseAllowsSubsequentRecoveryWithoutPoisoning() {
        val s1First = FakeS1Runtime("s1-first")
        val eg1Failing = FakeS1Runtime("eg1-broken").apply {
            loadAction = { _, _ ->
                failedComputeUnits = "cpu"
                throw S1BackendLoadException("cpu", IllegalStateException("weights missing"))
            }
        }
        val s1Recovered = FakeS1Runtime("s1-recovered")
        var s1Count = 0

        runtimeFactory = { kind ->
            when (kind) {
                S1RuntimeKind.PORTABLE_CPU, S1RuntimeKind.GENIEX -> if (s1Count++ == 0) s1First else s1Recovered
                S1RuntimeKind.MNN_CPU, S1RuntimeKind.MNN_OPENCL -> eg1Failing
            }
        }

        val s1Policy = localPolicy(LocalPolishModel.S1_MINI)
        val eg1Policy = localPolicy(LocalPolishModel.EG1_MICRO)

        warmAndAwait(s1Policy)
        assertTrue(binder.isLocalModelReady())

        // Swap to EG-1 Micro: s1First closes cleanly, then eg1Failing.load throws.
        warmAndAwait(eg1Policy)
        assertFalse(binder.isLocalModelReady())
        assertNull(service.residentLoadedForTest)
        assertFalse(service.isPoisonedForTest)
        assertTrue(events.contains("close:s1-first"))

        // Switching back to S1-mini closes eg1Failing (already unloaded, no-op) and loads s1Recovered cleanly.
        warmAndAwait(s1Policy)
        assertTrue(binder.isLocalModelReady())
        assertNotNull(service.residentLoadedForTest)
        val outcome = polishAndAwait("uh please recover back to the first model", s1Policy)
        assertEquals(PolishReason.POLISHED, outcome.reason)
        assertEquals("Polished by s1-recovered.", outcome.text)
    }
}
