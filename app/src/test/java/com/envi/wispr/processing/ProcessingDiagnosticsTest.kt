package com.envi.wispr.processing

import com.envi.wispr.polish.PolishReason
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome: whenever S1-mini runs on CPU instead of GPU, the processing card explains why in plain
 * English (no em/en dashes, no raw stack traces or linker paths) and surfaces working recovery actions.
 */
class ProcessingDiagnosticsTest {
    private val context = "a".repeat(64)
    private val geniex = setOf(ProcessingBackend.GPU, ProcessingBackend.CPU)
    private val portable = setOf(ProcessingBackend.CPU)
    private val gpu = ProcessingBackend.GPU
    private val cpu = ProcessingBackend.CPU

    private fun s1Observation(
        backend: ProcessingBackend,
        failedCodes: String = "",
        pref: ProcessingPreference = ProcessingPreference.DEFAULT,
        ctx: String = context,
        modelId: String = "s1-mini",
        loadStamp: ProcessingEvidenceStamp? = ProcessingEvidenceStamp(1, 100),
    ): ProcessingObservation = ProcessingObservation(
        takeId = "take-1",
        requestId = 1L,
        completedAtMs = 1000L,
        contextToken = "local",
        reason = PolishReason.POLISHED,
        speechPreference = ProcessingPreference.DEFAULT,
        local = ProcessingUsage(
            backend = backend,
            contextId = ctx,
            preference = pref,
            acceptedLocalText = true,
            failedBackendCodes = failedCodes,
            modelId = modelId,
            loadStamp = loadStamp,
        ),
        takeAcceptedAtMs = 500L,
    )

    private fun assertCleanCopy(diagnostics: ProcessingCardDiagnostics) {
        val strings = listOfNotNull(diagnostics.whyCpuTitle, diagnostics.whyCpuDetail, diagnostics.gpuUnavailableReason)
        for (text in strings) {
            assertFalse("Em dash forbidden in UI copy: $text", text.contains('\u2014'))
            assertFalse("En dash forbidden in UI copy: $text", text.contains('\u2013'))
            assertFalse("Raw stack frame forbidden in UI copy: $text", text.contains("at com."))
            assertFalse("Raw dlopen text forbidden in UI copy: $text", text.contains("dlopen"))
            assertFalse("Raw shared library path forbidden in UI copy: $text", text.contains(".so"))
            assertFalse("Raw hex bitmask forbidden in UI copy: $text", text.contains("0x"))
            assertFalse("Exception class name forbidden in UI copy: $text", text.contains("Exception"))
        }
    }

    @Test fun pathASidelinedGpuInCustomOrderSurfacesRetryGpuAndSwitchToAutomatic() {
        val pref = ProcessingPreference.DEFAULT.custom(listOf(gpu, cpu))
        val qual = ProcessingQualification.of(context, setOf(gpu, cpu))
            .observed(setOf(cpu), setOf(gpu), false, 0, ProcessingEvidenceStamp(1, 100))

        val diagnostics = processingCardDiagnostics(
            preference = pref,
            implemented = geniex,
            qualified = qual.backends,
            failedAtRevision = qual.failedAtRevision,
            attemptedFailedBackends = qual.evidenceStamps.keys - qual.backends,
            gpuEvidenceStamp = qual.evidenceStamps[gpu],
            latestObservation = s1Observation(backend = cpu, failedCodes = "", pref = pref),
            runtimeNote = null,
            modelReady = true,
            contextId = context,
        )

        assertEquals("Why CPU was used", diagnostics.whyCpuTitle)
        assertTrue(diagnostics.whyCpuDetail!!.contains("failed on an earlier dictation"))
        assertEquals(gpu, diagnostics.sidelinedBackend)
        assertEquals(ProcessingRecoveryAction.RETRY_PREFERRED, diagnostics.primaryAction)
        assertTrue(diagnostics.offerSwitchToAutomatic)
        assertCleanCopy(diagnostics)

        // After tapping Retry GPU, retryRevision advances past the failure revision so GPU is queued.
        val retried = processingCardDiagnostics(
            preference = pref.retry(),
            implemented = geniex,
            qualified = qual.backends,
            failedAtRevision = qual.failedAtRevision,
            attemptedFailedBackends = qual.evidenceStamps.keys - qual.backends,
            gpuEvidenceStamp = qual.evidenceStamps[gpu],
            latestObservation = s1Observation(backend = cpu, failedCodes = "", pref = pref),
            runtimeNote = null,
            modelReady = true,
            contextId = context,
        )
        assertEquals("Why CPU was used", retried.whyCpuTitle)
        assertTrue(retried.whyCpuDetail!!.contains("will be tried again on your next dictation"))
        assertNull(retried.primaryAction)
        assertTrue(retried.offerSwitchToAutomatic)
        assertCleanCopy(retried)
    }

    @Test fun pathBExistingCpuFirstCustomOrderExplainsAndOffersSwitchToAutomatic() {
        val cpuFirst = ProcessingPreference(false, BackendOrder.of(listOf(cpu, gpu, ProcessingBackend.NPU)), 0)

        val unqualifiedGpu = processingCardDiagnostics(
            preference = cpuFirst,
            implemented = geniex,
            qualified = setOf(cpu),
            failedAtRevision = emptyMap(),
            attemptedFailedBackends = emptySet(),
            gpuEvidenceStamp = null,
            latestObservation = s1Observation(backend = cpu, pref = cpuFirst),
            runtimeNote = null,
            modelReady = true,
            contextId = context,
        )
        assertEquals("Why CPU was used", unqualifiedGpu.whyCpuTitle)
        assertTrue(unqualifiedGpu.whyCpuDetail!!.contains("Custom order puts CPU ahead of GPU"))
        assertEquals(gpu, unqualifiedGpu.sidelinedBackend)
        assertEquals(ProcessingRecoveryAction.CHECK_PREFERRED, unqualifiedGpu.primaryAction)
        assertTrue(unqualifiedGpu.offerSwitchToAutomatic)
        assertCleanCopy(unqualifiedGpu)

        val bothQualified = processingCardDiagnostics(
            preference = cpuFirst,
            implemented = geniex,
            qualified = setOf(cpu, gpu),
            failedAtRevision = emptyMap(),
            attemptedFailedBackends = emptySet(),
            gpuEvidenceStamp = ProcessingEvidenceStamp(1, 100),
            latestObservation = s1Observation(backend = cpu, pref = cpuFirst),
            runtimeNote = null,
            modelReady = true,
            contextId = context,
        )
        assertEquals("Why CPU was used", bothQualified.whyCpuTitle)
        assertTrue(bothQualified.whyCpuDetail!!.contains("Move Graphics (GPU) up"))
        assertNull(bothQualified.primaryAction)
        assertTrue(bothQualified.offerSwitchToAutomatic)
        assertCleanCopy(bothQualified)
    }

    @Test fun pathCPostAndroidUpdateSkippedGpuOffersCheckGpuAndSwitchToAutomatic() {
        val pref = ProcessingPreference.DEFAULT.custom(listOf(cpu))
        // After an Android update, GPU failed once on the new contextId while CPU succeeded.
        val afterUpdateFailure = ProcessingQualification.of(context, emptySet())
            .observed(emptySet(), setOf(gpu), false, 0, ProcessingEvidenceStamp(2, 100))
            .observed(setOf(cpu), emptySet(), false, 0, ProcessingEvidenceStamp(2, 120))

        val failedAfterUpdate = processingCardDiagnostics(
            preference = pref,
            implemented = geniex,
            qualified = afterUpdateFailure.backends,
            failedAtRevision = afterUpdateFailure.failedAtRevision,
            attemptedFailedBackends = afterUpdateFailure.evidenceStamps.keys - afterUpdateFailure.backends,
            gpuEvidenceStamp = afterUpdateFailure.evidenceStamps[gpu],
            latestObservation = s1Observation(backend = cpu, failedCodes = "gpu", pref = pref),
            runtimeNote = null,
            modelReady = true,
            contextId = context,
        )
        assertEquals("Why CPU was used", failedAfterUpdate.whyCpuTitle)
        assertTrue(failedAfterUpdate.whyCpuDetail!!.contains("failed on this version of Android"))
        assertEquals(gpu, failedAfterUpdate.sidelinedBackend)
        assertEquals(ProcessingRecoveryAction.CHECK_PREFERRED, failedAfterUpdate.primaryAction)
        assertTrue(failedAfterUpdate.offerSwitchToAutomatic)
        assertCleanCopy(failedAfterUpdate)

        // When CPU was checked first and GPU has not been checked on this Android build yet.
        val uncheckedGpu = processingCardDiagnostics(
            preference = pref,
            implemented = geniex,
            qualified = setOf(cpu),
            failedAtRevision = emptyMap(),
            attemptedFailedBackends = emptySet(),
            gpuEvidenceStamp = null,
            latestObservation = null,
            runtimeNote = null,
            modelReady = true,
            contextId = context,
        )
        assertEquals("Why CPU was used", uncheckedGpu.whyCpuTitle)
        assertTrue(uncheckedGpu.whyCpuDetail!!.contains("not checked on this version of Android yet"))
        assertEquals(ProcessingRecoveryAction.CHECK_PREFERRED, uncheckedGpu.primaryAction)
        assertTrue(uncheckedGpu.offerSwitchToAutomatic)
        assertCleanCopy(uncheckedGpu)
    }

    @Test fun pathDPortableRuntimeTranslatesEveryReasonToPlainEnglishWithoutRawErrors() {
        val reasons = listOf(
            "OpenCL: dlopen failed: cannot locate symbol \"clCreateBufferWithProperties\" referenced by \"/data/app/libggml-opencl.so\"",
            "OpenCL: dlopen failed: library \"libOpenCL.so\" not found",
            "OpenCL: UnsatisfiedLinkError",
            "missing hwcap 0x100400",
            "missing i8mm",
            "processor features unreadable",
            "unexpected RuntimeException at com.example.Foo.bar:42",
        )
        for (reason in reasons) {
            val diagnostics = processingCardDiagnostics(
                preference = ProcessingPreference.DEFAULT,
                implemented = portable,
                qualified = setOf(cpu),
                failedAtRevision = emptyMap(),
                attemptedFailedBackends = emptySet(),
                gpuEvidenceStamp = null,
                latestObservation = null,
                runtimeNote = reason,
                modelReady = true,
                contextId = context,
            )
            assertEquals("Why CPU was used", diagnostics.whyCpuTitle)
            assertNotNull(diagnostics.whyCpuDetail)
            assertEquals(diagnostics.whyCpuDetail, diagnostics.gpuUnavailableReason)
            assertNull(diagnostics.primaryAction)
            assertFalse(diagnostics.offerSwitchToAutomatic)
            assertCleanCopy(diagnostics)
        }
        assertTrue(plainEnglishRuntimeReason(reasons[0]).contains("bind"))
        assertTrue(plainEnglishRuntimeReason(reasons[1]).contains("expose"))
        assertTrue(plainEnglishRuntimeReason(reasons[3]).contains("processor does not support"))
    }

    @Test fun pathEAutomaticFallbackOffersRetryGpuUntilRetriedOrRequalified() {
        val pref = ProcessingPreference.DEFAULT
        val obs = s1Observation(backend = cpu, failedCodes = "gpu", pref = pref, loadStamp = ProcessingEvidenceStamp(1, 100))

        val initial = processingCardDiagnostics(
            preference = pref,
            implemented = geniex,
            qualified = setOf(cpu),
            failedAtRevision = emptyMap(),
            attemptedFailedBackends = setOf(gpu),
            gpuEvidenceStamp = ProcessingEvidenceStamp(1, 100),
            latestObservation = obs,
            runtimeNote = null,
            modelReady = true,
            contextId = context,
        )
        assertEquals("Why CPU was used", initial.whyCpuTitle)
        assertEquals(gpu, initial.sidelinedBackend)
        assertEquals(ProcessingRecoveryAction.RETRY_PREFERRED, initial.primaryAction)
        assertFalse(initial.offerSwitchToAutomatic)
        assertCleanCopy(initial)

        val afterRetry = processingCardDiagnostics(
            preference = pref.retry(),
            implemented = geniex,
            qualified = setOf(cpu),
            failedAtRevision = emptyMap(),
            attemptedFailedBackends = setOf(gpu),
            gpuEvidenceStamp = ProcessingEvidenceStamp(1, 100),
            latestObservation = obs,
            runtimeNote = null,
            modelReady = true,
            contextId = context,
        )
        assertNull(afterRetry.primaryAction)
        assertTrue(afterRetry.whyCpuDetail!!.contains("will be tried again"))
        assertCleanCopy(afterRetry)

        val afterCheckPassed = processingCardDiagnostics(
            preference = pref,
            implemented = geniex,
            qualified = setOf(cpu, gpu),
            failedAtRevision = emptyMap(),
            attemptedFailedBackends = emptySet(),
            gpuEvidenceStamp = ProcessingEvidenceStamp(1, 200),
            latestObservation = obs,
            runtimeNote = null,
            modelReady = true,
            contextId = context,
        )
        assertNull(afterCheckPassed.primaryAction)
        assertTrue(afterCheckPassed.whyCpuDetail!!.contains("passed its check"))
        assertCleanCopy(afterCheckPassed)
    }

    @Test fun healthyGpuAndUnrelatedModelObservationsShowNoCpuWarning() {
        val healthyGpu = processingCardDiagnostics(
            preference = ProcessingPreference.DEFAULT,
            implemented = geniex,
            qualified = geniex,
            failedAtRevision = emptyMap(),
            attemptedFailedBackends = emptySet(),
            gpuEvidenceStamp = ProcessingEvidenceStamp(1, 100),
            latestObservation = s1Observation(backend = gpu),
            runtimeNote = null,
            modelReady = true,
            contextId = context,
        )
        assertNull(healthyGpu.whyCpuTitle)
        assertNull(healthyGpu.whyCpuDetail)

        // An EG-1 Micro CPU dictation does not trigger an S1-mini CPU warning.
        val eg1Cpu = processingCardDiagnostics(
            preference = ProcessingPreference.DEFAULT,
            implemented = geniex,
            qualified = geniex,
            failedAtRevision = emptyMap(),
            attemptedFailedBackends = emptySet(),
            gpuEvidenceStamp = ProcessingEvidenceStamp(1, 100),
            latestObservation = s1Observation(backend = cpu, modelId = "eg1-micro"),
            runtimeNote = null,
            modelReady = true,
            contextId = context,
        )
        assertNull(eg1Cpu.whyCpuTitle)
        assertNull(eg1Cpu.whyCpuDetail)
    }

    @Test fun polishScreenAndCardWireDiagnosticsWithoutEmOrEnDashes() {
        val screen = File("src/main/java/com/envi/wispr/ui/PolishScreen.kt").readText()
        assertTrue(screen.contains("failedBackends ="))
        assertTrue(screen.contains("failedAtRevision ="))
        assertTrue(screen.contains("runtimeNote ="))
        assertTrue(screen.contains("latestObservation = settings.latestProcessingResult"))

        val card = File("src/main/java/com/envi/wispr/ui/ProcessingPreferenceCard.kt").readText()
        assertTrue(card.contains("WhyCpuDiagnosticsSection("))
        assertTrue(card.contains("Switch to Automatic"))
        assertFalse("ProcessingPreferenceCard must not contain em dashes", card.contains('\u2014'))
        assertFalse("ProcessingPreferenceCard must not contain en dashes", card.contains('\u2013'))

        val diag = File("src/main/java/com/envi/wispr/processing/ProcessingDiagnostics.kt").readText()
        assertFalse("ProcessingDiagnostics must not contain em dashes", diag.contains('\u2014'))
        assertFalse("ProcessingDiagnostics must not contain en dashes", diag.contains('\u2013'))
    }
}
