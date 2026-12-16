package com.envi.wispr.polish

import android.os.Parcel
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.envi.wispr.providers.Provider
import com.envi.wispr.providers.SelfHostedProtocol
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Harness contract (#152): the hand-written parcel carries every variant across the `:polish` binder
 * unchanged. When the local case fails, the engine polishes under a tone the user did not pick.
 * Instrumented because `android.os.Parcel` is a stub on the JVM.
 */
@RunWith(AndroidJUnit4::class)
class PolishPolicyParcelTest {

    private fun roundTrip(policy: PolishPolicy): PolishPolicy {
        val parcel = Parcel.obtain()
        try {
            policy.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            return PolishPolicy.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    @Test fun customProcessingAndStructuredOutcomeSurviveTheirExtendedParcels() {
        val processing = com.envi.wispr.processing.ProcessingPreference.DEFAULT.custom(listOf(com.envi.wispr.processing.ProcessingBackend.CPU)).retry()
        val qualification = com.envi.wispr.processing.ProcessingQualification.of("a".repeat(64), setOf(com.envi.wispr.processing.ProcessingBackend.CPU))
        val policy = PolishPolicy.LocalS1(S1ControlSettings.DEFAULT, processing, qualification)
        assertEquals(policy, roundTrip(policy))
        val eg1Policy = PolishPolicy.LocalS1(
            S1ControlSettings.DEFAULT,
            com.envi.wispr.processing.ProcessingPreference.DEFAULT,
            qualification,
            LocalPolishModel.EG1_MICRO,
        )
        assertEquals(eg1Policy, roundTrip(eg1Policy))
        val usage = com.envi.wispr.processing.ProcessingUsage(com.envi.wispr.processing.ProcessingBackend.CPU, "a".repeat(64), processing, true, "gpu", artifactStamp = "receipt")
        val diagnosticsCases = listOf(null) + S1RuntimeKind.entries.map { LocalPolishDiagnostics(7, 8, 9, 10, 11, it, 3, 2) }
        for (diagnostics in diagnosticsCases) {
            val outcome = PolishOutcome(9, "Kept words.", "S1-mini", PolishReason.POLISHED, 0, 5, usage, diagnostics)
            val parcel = Parcel.obtain()
            try {
                outcome.writeToParcel(parcel, 0); parcel.setDataPosition(0)
                assertEquals(outcome, PolishOutcome.CREATOR.createFromParcel(parcel))
                assertEquals(0, parcel.dataAvail())
            } finally { parcel.recycle() }
        }
    }
    @Test fun compiledClientsRetainBothOutcomeConstructorSignatures() {
        val prefix = arrayOf(java.lang.Long.TYPE, String::class.java, String::class.java, PolishReason::class.java, Integer.TYPE, java.lang.Long.TYPE)
        PolishOutcome::class.java.getDeclaredConstructor(*prefix)
        PolishOutcome::class.java.getDeclaredConstructor(*prefix, com.envi.wispr.processing.ProcessingUsage::class.java)
    }
    @Test fun everyVariantSurvivesTheParcel() {
        val nonDefault = S1ControlSettings(S1Styling.CASUAL, S1Structure.PROSE, S1Context.EMAIL)
        val cases = listOf(
            PolishPolicy.Off,
            PolishPolicy.LocalS1(S1ControlSettings.DEFAULT),
            PolishPolicy.LocalS1(nonDefault),
            PolishPolicy.CloudUnconfigured,
            PolishPolicy.Cloud(Provider.SELF_HOSTED_POLISH, "llama3.2", "http://localhost:8080/v1", SelfHostedProtocol.OLLAMA),
        )
        for (policy in cases) assertEquals(policy, roundTrip(policy))
    }

    @Test fun everyPickOfEveryAxisSurvivesTheParcel() {
        for (styling in S1Styling.entries) for (structure in S1Structure.entries) for (context in S1Context.entries) {
            val policy = PolishPolicy.LocalS1(S1ControlSettings(styling, structure, context))
            assertEquals(policy, roundTrip(policy))
        }
    }
}
