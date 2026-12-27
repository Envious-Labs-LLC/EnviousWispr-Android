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
 * Product Outcome: whenever S1-mini uses or will use CPU instead of GPU, the processing card explains why in plain
 * English (no em/en dashes, no raw stack traces or linker paths) using `S1LoadConfiguration.candidates` as the single
 * route-selection authority, and never contradicts a GPU result or promises a false retry.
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

    private fun assertCleanCopy(vararg strings: String?) {
        for (text in strings.filterNotNull()) {
            assertFalse("Em dash forbidden in UI copy: $text", text.contains('\u2014'))
            assertFalse("En dash forbidden in UI copy: $text", text.contains('\u2013'))
            assertFalse("Raw stack frame forbidden in UI copy: $text", text.contains("at com."))
            assertFalse("Raw dlopen text forbidden in UI copy: $text", text.contains("dlopen"))
            assertFalse("Raw shared library path forbidden in UI copy: $text", text.contains(".so"))
            assertFalse("Raw hex bitmask forbidden in UI copy: $text", text.contains("0x"))
            assertFalse("Exception class name forbidden in UI copy: $text", text.contains("Exception"))
        }
    }

    private fun assertCleanCopy(diagnostics: ProcessingCardDiagnostics) =
        assertCleanCopy(diagnostics.whyCpuTitle, diagnostics.whyCpuDetail, diagnostics.gpuUnavailableReason)

    @Test fun pathASidelinedGpuInCustomOrderSurfacesRetryGpuAndSwitchToAutomatic() {
        val pref = ProcessingPreference.DEFAULT.custom()
        val qual = ProcessingQualification.of(context, setOf(gpu, cpu))
            .observed(setOf(cpu), setOf(gpu), false, 0, ProcessingEvidenceStamp(1, 100))

        val diagnostics = processingCardDiagnostics(
            preference = pref,
            implemented = geniex,
            qualification = qual,
            contextId = context,
            latestObservation = s1Observation(backend = cpu, failedCodes = "", pref = pref),
            runtimeNote = null,
            modelReady = true,
        )

        assertEquals("Why CPU was used", diagnostics.whyCpuTitle)
        assertTrue(diagnostics.whyCpuDetail!!.contains("failed on an earlier dictation"))
        assertEquals(gpu, diagnostics.sidelinedBackend)
        assertEquals(ProcessingRecoveryAction.RETRY_PREFERRED, diagnostics.primaryAction)
        assertTrue(diagnostics.offerSwitchToAutomatic)
        assertEquals(listOf(cpu), diagnostics.candidates)
        assertCleanCopy(diagnostics)

        // After tapping Retry GPU, retryRevision advances past the failure revision so candidates puts GPU first.
        val retried = processingCardDiagnostics(
            preference = pref.retry(),
            implemented = geniex,
            qualification = qual,
            contextId = context,
            latestObservation = s1Observation(backend = cpu, failedCodes = "", pref = pref),
            runtimeNote = null,
            modelReady = true,
        )
        assertEquals("Why CPU was used", retried.whyCpuTitle)
        assertTrue(retried.whyCpuDetail!!.contains("will be tried first on your next dictation"))
        assertNull(retried.primaryAction)
        assertTrue(retried.offerSwitchToAutomatic)
        assertEquals(listOf(gpu, cpu), retried.candidates)
        assertCleanCopy(retried)
    }

    @Test fun pathBExistingCpuFirstCustomOrderRespectsQualifiedGpuAndHonestRecoveryCopy() {
        val cpuFirst = ProcessingPreference(false, BackendOrder.of(listOf(cpu, gpu, ProcessingBackend.NPU)), 0)

        // Codex R1 counterexample: after an Android update, if only GPU is checked, candidates=[GPU].
        // The card must NOT show a "Why CPU was used" warning alongside a GPU dictation.
        val onlyGpuQualified = processingCardDiagnostics(
            preference = cpuFirst,
            implemented = geniex,
            qualification = ProcessingQualification.of(context, setOf(gpu)),
            contextId = context,
            latestObservation = s1Observation(backend = gpu, pref = cpuFirst),
            runtimeNote = null,
            modelReady = true,
        )
        assertEquals(listOf(gpu), onlyGpuQualified.candidates)
        assertNull(onlyGpuQualified.whyCpuTitle)
        assertNull(onlyGpuQualified.whyCpuDetail)

        // When CPU is qualified and GPU is not, candidates=[CPU]: Check GPU leaves CPU first until moved.
        val unqualifiedGpu = processingCardDiagnostics(
            preference = cpuFirst,
            implemented = geniex,
            qualification = ProcessingQualification.of(context, setOf(cpu)),
            contextId = context,
            latestObservation = s1Observation(backend = cpu, pref = cpuFirst),
            runtimeNote = null,
            modelReady = true,
        )
        assertEquals("Why CPU was used", unqualifiedGpu.whyCpuTitle)
        assertTrue(unqualifiedGpu.whyCpuDetail!!.contains("Check GPU, then move it above CPU"))
        assertEquals(gpu, unqualifiedGpu.sidelinedBackend)
        assertEquals(ProcessingRecoveryAction.CHECK_PREFERRED, unqualifiedGpu.primaryAction)
        assertTrue(unqualifiedGpu.offerSwitchToAutomatic)
        assertCleanCopy(unqualifiedGpu)

        // When CPU is qualified and GPU failed a check on this Android build, never say GPU was never checked.
        val cpuFirstGpuCheckFailed = ProcessingQualification.of(context, setOf(cpu))
            .observed(emptySet(), setOf(gpu), false, 0, ProcessingEvidenceStamp(1, 100))
        val afterFailedCheck = processingCardDiagnostics(
            preference = cpuFirst,
            implemented = geniex,
            qualification = cpuFirstGpuCheckFailed,
            contextId = context,
            latestObservation = s1Observation(backend = cpu, pref = cpuFirst),
            runtimeNote = null,
            modelReady = true,
        )
        assertEquals("Why CPU was used", afterFailedCheck.whyCpuTitle)
        assertTrue(afterFailedCheck.whyCpuDetail!!.contains("GPU failed on this version of Android"))
        assertFalse(afterFailedCheck.whyCpuDetail!!.contains("not checked on this version of Android yet"))
        assertEquals(gpu, afterFailedCheck.sidelinedBackend)
        assertEquals(ProcessingRecoveryAction.CHECK_PREFERRED, afterFailedCheck.primaryAction)
        assertTrue(afterFailedCheck.offerSwitchToAutomatic)
        assertCleanCopy(afterFailedCheck)

        // When CPU is qualified and GPU failed earlier, advancing retryRevision puts GPU as fallback (not first).
        val cpuFirstGpuFailed = ProcessingQualification.of(context, setOf(cpu, gpu))
            .observed(setOf(cpu), setOf(gpu), false, 0, ProcessingEvidenceStamp(1, 100))
        val cpuFirstSidelined = processingCardDiagnostics(
            preference = cpuFirst,
            implemented = geniex,
            qualification = cpuFirstGpuFailed,
            contextId = context,
            latestObservation = s1Observation(backend = cpu, pref = cpuFirst),
            runtimeNote = null,
            modelReady = true,
        )
        assertTrue(cpuFirstSidelined.whyCpuDetail!!.contains("GPU failed on an earlier dictation"))
        assertEquals(ProcessingRecoveryAction.CHECK_PREFERRED, cpuFirstSidelined.primaryAction)
        assertCleanCopy(cpuFirstSidelined)
        val cpuFirstRetried = processingCardDiagnostics(
            preference = cpuFirst.retry(),
            implemented = geniex,
            qualification = cpuFirstGpuFailed,
            contextId = context,
            latestObservation = s1Observation(backend = cpu, pref = cpuFirst),
            runtimeNote = null,
            modelReady = true,
        )
        assertEquals(listOf(cpu, gpu), cpuFirstRetried.candidates)
        assertTrue(cpuFirstRetried.whyCpuDetail!!.contains("GPU is available as a fallback"))
        assertTrue(cpuFirstRetried.whyCpuDetail!!.contains("Check GPU, then move it above CPU"))
        assertCleanCopy(cpuFirstRetried)

        val fallbackRowMsg = otherChoiceBackendMessage(
            backend = gpu,
            implemented = geniex,
            modelReady = true,
            checking = false,
            checkStatus = null,
            preference = cpuFirst.retry(),
            failedRevision = cpuFirstGpuFailed.failedAtRevision[gpu],
            attemptedFailed = true,
            candidates = cpuFirstRetried.candidates,
            gpuUnavailableReason = null,
        )
        assertEquals("Failed earlier. GPU is available as a fallback on your next dictation.", fallbackRowMsg)
        assertCleanCopy(fallbackRowMsg)

        // When no CPU dictation is recorded yet, title uses future tense ("Why CPU will be used").
        val bothQualifiedNoDictation = processingCardDiagnostics(
            preference = cpuFirst,
            implemented = geniex,
            qualification = ProcessingQualification.of(context, setOf(cpu, gpu)),
            contextId = context,
            latestObservation = s1Observation(backend = gpu, pref = ProcessingPreference.DEFAULT),
            runtimeNote = null,
            modelReady = true,
        )
        assertEquals("Why CPU will be used", bothQualifiedNoDictation.whyCpuTitle)
        assertTrue(bothQualifiedNoDictation.whyCpuDetail!!.contains("Move Graphics (GPU) above CPU"))
        assertNull(bothQualifiedNoDictation.primaryAction)
        assertTrue(bothQualifiedNoDictation.offerSwitchToAutomatic)
        assertCleanCopy(bothQualifiedNoDictation)

        // When only GPU is qualified and CPU was reopened via retry, CPU is absent from reorder controls.
        val cpuRetriedOnlyGpuQualified = ProcessingQualification.of(context, setOf(cpu, gpu))
            .observed(setOf(gpu), setOf(cpu), false, 0, ProcessingEvidenceStamp(1, 100))
        val noReorderControls = processingCardDiagnostics(
            preference = cpuFirst.retry(),
            implemented = geniex,
            qualification = cpuRetriedOnlyGpuQualified,
            contextId = context,
            latestObservation = null,
            runtimeNote = null,
            modelReady = true,
        )
        assertEquals(listOf(cpu, gpu), noReorderControls.candidates)
        assertFalse(noReorderControls.whyCpuDetail!!.contains("Move Graphics (GPU) above CPU"))
        assertTrue(noReorderControls.whyCpuDetail!!.contains("Switch to Automatic to use GPU first"))
        assertCleanCopy(noReorderControls)

        // When the last dictation actually fell back under Automatic before switching to CPU-first Custom,
        // the explanation keeps both the observed fallback and the Custom-order guidance.
        val automaticFallbackThenCpuFirst = processingCardDiagnostics(
            preference = cpuFirst,
            implemented = geniex,
            qualification = ProcessingQualification.of(context, setOf(cpu, gpu)),
            contextId = context,
            latestObservation = s1Observation(backend = cpu, failedCodes = "gpu", pref = ProcessingPreference.DEFAULT),
            runtimeNote = null,
            modelReady = true,
        )
        assertEquals("Why CPU was used", automaticFallbackThenCpuFirst.whyCpuTitle)
        assertTrue(automaticFallbackThenCpuFirst.whyCpuDetail!!.contains("could not load on your last dictation"))
        assertTrue(automaticFallbackThenCpuFirst.whyCpuDetail!!.contains("Custom order puts CPU ahead of GPU"))
        assertCleanCopy(automaticFallbackThenCpuFirst)
    }

    @Test fun pathCPostAndroidUpdateSkippedGpuOffersCheckGpuAndSwitchToAutomatic() {
        val pref = ProcessingPreference.DEFAULT.custom()
        val afterUpdateFailure = ProcessingQualification.of(context, emptySet())
            .observed(emptySet(), setOf(gpu), false, 0, ProcessingEvidenceStamp(2, 100))
            .observed(setOf(cpu), emptySet(), false, 0, ProcessingEvidenceStamp(2, 120))

        val failedAfterUpdate = processingCardDiagnostics(
            preference = pref,
            implemented = geniex,
            qualification = afterUpdateFailure,
            contextId = context,
            latestObservation = s1Observation(backend = cpu, failedCodes = "gpu", pref = pref),
            runtimeNote = null,
            modelReady = true,
        )
        assertEquals("Why CPU was used", failedAfterUpdate.whyCpuTitle)
        assertTrue(failedAfterUpdate.whyCpuDetail!!.contains("failed on this version of Android"))
        assertEquals(gpu, failedAfterUpdate.sidelinedBackend)
        assertEquals(ProcessingRecoveryAction.CHECK_PREFERRED, failedAfterUpdate.primaryAction)
        assertTrue(failedAfterUpdate.offerSwitchToAutomatic)
        assertCleanCopy(failedAfterUpdate)

        val uncheckedGpu = processingCardDiagnostics(
            preference = pref,
            implemented = geniex,
            qualification = ProcessingQualification.of(context, setOf(cpu)),
            contextId = context,
            latestObservation = null,
            runtimeNote = null,
            modelReady = true,
        )
        assertEquals("Why CPU will be used", uncheckedGpu.whyCpuTitle)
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
            val withCpuTake = processingCardDiagnostics(
                preference = ProcessingPreference.DEFAULT,
                implemented = portable,
                qualification = ProcessingQualification.of(context, setOf(cpu)),
                contextId = context,
                latestObservation = s1Observation(backend = cpu),
                runtimeNote = reason,
                modelReady = true,
            )
            assertEquals("Why CPU was used", withCpuTake.whyCpuTitle)
            assertNotNull(withCpuTake.whyCpuDetail)
            assertEquals(withCpuTake.whyCpuDetail, withCpuTake.gpuUnavailableReason)
            assertNull(withCpuTake.primaryAction)
            assertFalse(withCpuTake.offerSwitchToAutomatic)
            assertCleanCopy(withCpuTake)

            val beforeDictation = processingCardDiagnostics(
                preference = ProcessingPreference.DEFAULT,
                implemented = portable,
                qualification = ProcessingQualification.of(context, setOf(cpu)),
                contextId = context,
                latestObservation = null,
                runtimeNote = reason,
                modelReady = true,
            )
            assertEquals("Why CPU will be used", beforeDictation.whyCpuTitle)
            assertCleanCopy(beforeDictation)
        }
        assertTrue(plainEnglishRuntimeReason(reasons[0]).contains("bind"))
        assertTrue(plainEnglishRuntimeReason(reasons[1]).contains("expose"))
        assertTrue(plainEnglishRuntimeReason(reasons[3]).contains("processor does not support"))
    }

    @Test fun pathEAutomaticFallbackOffersRetryGpuUntilRetriedOrRequalified() {
        val pref = ProcessingPreference.DEFAULT
        val obs = s1Observation(backend = cpu, failedCodes = "gpu", pref = pref, loadStamp = ProcessingEvidenceStamp(1, 100))
        val afterFailQual = ProcessingQualification.of(context, emptySet())
            .observed(emptySet(), setOf(gpu), false, 0, ProcessingEvidenceStamp(1, 100))
            .observed(setOf(cpu), emptySet(), false, 0, ProcessingEvidenceStamp(1, 120))

        val initial = processingCardDiagnostics(
            preference = pref,
            implemented = geniex,
            qualification = afterFailQual,
            contextId = context,
            latestObservation = obs,
            runtimeNote = null,
            modelReady = true,
        )
        assertEquals("Why CPU was used", initial.whyCpuTitle)
        assertEquals(gpu, initial.sidelinedBackend)
        assertEquals(ProcessingRecoveryAction.RETRY_PREFERRED, initial.primaryAction)
        assertFalse(initial.offerSwitchToAutomatic)
        assertCleanCopy(initial)

        val afterRetry = processingCardDiagnostics(
            preference = pref.retry(),
            implemented = geniex,
            qualification = afterFailQual,
            contextId = context,
            latestObservation = obs,
            runtimeNote = null,
            modelReady = true,
        )
        assertNull(afterRetry.primaryAction)
        assertTrue(afterRetry.whyCpuDetail!!.contains("will be tried first on your next dictation"))
        assertCleanCopy(afterRetry)

        val afterCheckPassed = processingCardDiagnostics(
            preference = pref,
            implemented = geniex,
            qualification = afterFailQual.observed(setOf(gpu), emptySet(), false, 0, ProcessingEvidenceStamp(1, 200)),
            contextId = context,
            latestObservation = obs,
            runtimeNote = null,
            modelReady = true,
        )
        assertNull(afterCheckPassed.primaryAction)
        assertTrue(afterCheckPassed.whyCpuDetail!!.contains("passed its check"))
        assertCleanCopy(afterCheckPassed)

        // Switching from Custom to Automatic already invalidates the resident CPU fallback in S1LoadedConfiguration.
        val customFallbackObs = s1Observation(
            backend = cpu,
            failedCodes = "gpu",
            pref = ProcessingPreference.DEFAULT.custom(),
            loadStamp = ProcessingEvidenceStamp(1, 100),
        )
        val switchedToAutomatic = processingCardDiagnostics(
            preference = ProcessingPreference.DEFAULT,
            implemented = geniex,
            qualification = afterFailQual,
            contextId = context,
            latestObservation = customFallbackObs,
            runtimeNote = null,
            modelReady = true,
        )
        assertEquals("Why CPU was used", switchedToAutomatic.whyCpuTitle)
        assertNull(switchedToAutomatic.primaryAction)
        assertTrue(switchedToAutomatic.whyCpuDetail!!.contains("will be tried first on your next dictation"))
        assertCleanCopy(switchedToAutomatic)
    }

    @Test fun healthyGpuAndUnrelatedModelObservationsShowNoCpuWarning() {
        val healthyQual = ProcessingQualification.of(context, geniex)
        val healthyGpu = processingCardDiagnostics(
            preference = ProcessingPreference.DEFAULT,
            implemented = geniex,
            qualification = healthyQual,
            contextId = context,
            latestObservation = s1Observation(backend = gpu),
            runtimeNote = null,
            modelReady = true,
        )
        assertNull(healthyGpu.whyCpuTitle)
        assertNull(healthyGpu.whyCpuDetail)

        val eg1Cpu = processingCardDiagnostics(
            preference = ProcessingPreference.DEFAULT,
            implemented = geniex,
            qualification = healthyQual,
            contextId = context,
            latestObservation = s1Observation(backend = cpu, modelId = "eg1-micro"),
            runtimeNote = null,
            modelReady = true,
        )
        assertNull(eg1Cpu.whyCpuTitle)
        assertNull(eg1Cpu.whyCpuDetail)
    }

    @Test fun otherChoiceMessagesReflectCandidatesAndNeverPromiseFalseFirstTry() {
        val gpuFirst = ProcessingPreference.DEFAULT.custom()
        val gpuFirstRow = otherChoiceBackendMessage(
            backend = gpu,
            implemented = geniex,
            modelReady = true,
            checking = false,
            checkStatus = ProcessingCheckStatus.LOAD_FAILED,
            preference = gpuFirst.retry(),
            failedRevision = 0L,
            attemptedFailed = true,
            candidates = listOf(gpu, cpu),
            gpuUnavailableReason = null,
        )
        assertEquals("Failed earlier. GPU will be tried first on your next dictation.", gpuFirstRow)
        assertCleanCopy(gpuFirstRow)

        // A new failed check at the current retry revision reports the check failure again.
        val failedAtCurrentRevision = otherChoiceBackendMessage(
            backend = gpu,
            implemented = geniex,
            modelReady = true,
            checking = false,
            checkStatus = ProcessingCheckStatus.LOAD_FAILED,
            preference = gpuFirst.retry(),
            failedRevision = 1L,
            attemptedFailed = true,
            candidates = listOf(cpu),
            gpuUnavailableReason = null,
        )
        assertEquals("This option did not pass its model check.", failedAtCurrentRevision)
        assertCleanCopy(failedAtCurrentRevision)

        val sidelinedRow = otherChoiceBackendMessage(
            backend = gpu,
            implemented = geniex,
            modelReady = true,
            checking = false,
            checkStatus = null,
            preference = gpuFirst,
            failedRevision = 0L,
            attemptedFailed = true,
            candidates = listOf(cpu),
            gpuUnavailableReason = null,
        )
        assertEquals("Failed on an earlier dictation. Retry or check to try again.", sidelinedRow)
        assertCleanCopy(sidelinedRow)
    }

    @Test fun polishScreenAndCardWireDiagnosticsWithoutEmOrEnDashes() {
        val screen = File("src/main/java/com/envi/wispr/ui/PolishScreen.kt").readText()
        assertTrue(screen.contains("qualification = settings.s1Qualification"))
        assertTrue(screen.contains("contextId = selectedContextId"))
        assertTrue(screen.contains("runtimeNote ="))
        assertTrue(screen.contains("latestObservation = settings.latestProcessingResult"))

        val card = File("src/main/java/com/envi/wispr/ui/ProcessingPreferenceCard.kt").readText()
        assertTrue(card.contains("WhyCpuDiagnosticsSection("))
        assertTrue(card.contains("otherChoiceBackendMessage("))
        assertTrue(card.contains("Switch to Automatic"))
        assertFalse("ProcessingPreferenceCard must not contain em dashes", card.contains('\u2014'))
        assertFalse("ProcessingPreferenceCard must not contain en dashes", card.contains('\u2013'))

        val diag = File("src/main/java/com/envi/wispr/processing/ProcessingDiagnostics.kt").readText()
        assertFalse("ProcessingDiagnostics must not contain em dashes", diag.contains('\u2014'))
        assertFalse("ProcessingDiagnostics must not contain en dashes", diag.contains('\u2013'))
    }
}
