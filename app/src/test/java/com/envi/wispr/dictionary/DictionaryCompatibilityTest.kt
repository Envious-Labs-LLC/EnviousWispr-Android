package com.envi.wispr.dictionary

import com.envi.wispr.BuildConfig
import com.envi.wispr.models.ModelManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Drift Guard (#574 Play route D5, review r1 #12): a checker file is only valid with the exact base and engine it was built for. Any
 * of these moving means the matching artifact must be rebuilt and its descriptor revision bumped in the same change.
 */
class DictionaryCompatibilityTest {
    @Test fun theMicroAddOnIsBoundToTheShippedBase() {
        assertEquals(ModelManifest.eg1Micro.pinnedRevision, DictionaryFiles.MICRO_ADDON_BASE_REVISION)
    }

    @Test fun theS1PrefixContractHoldsForThisBuild() {
        assertEquals("llama.cpp moved: regenerate dictionary-prefix.bin", DictionaryFiles.S1_PREFIX_LLAMA_PIN, BuildConfig.LLAMA_CPP_PIN)
        assertTrue("the S1 checker prompt head moved: regenerate dictionary-prefix.bin", DictionaryUseJudge.prefixContractHolds())
    }
}
