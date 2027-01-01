package com.envi.wispr.dictionary

import com.envi.wispr.BuildConfig
import com.envi.wispr.models.ModelManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import java.io.File
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.Test

/**
 * Drift Guard (#574): pin compatible checker inputs. Product Outcome: wrong cached weights must never
 * decide a spelling change when the installed version switches.
 */
class DictionaryCompatibilityTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun theMicroAddOnIsBoundToBothVerifiedBasesOnly() {
        val current = ModelManifest.eg1Micro
        assertEquals(0.884, DictionaryFiles.microCutoff(current.previous.single()))
        assertEquals(0.928408801, DictionaryFiles.microCutoff(current))
        assertNull(DictionaryFiles.microCutoff(current.copy(pinnedRevision = "eg1-micro-unknown")))
    }

    @Test fun aCacheBuiltWithTheOldBaseCannotDecideSpellingsForTheNewOne() {
        val folder = temp.newFolder()
        File(folder, "weights.static").writeText("old")
        File(folder, "cache-manifest.txt").writeText("eg1-micro-1.0-g3d-mnn-b32 generation\nweights.static 3\n")
        val current = ModelManifest.eg1Micro
        assertTrue(DictionaryMicroJudge.manifestHolds(folder, current.previous.single()))
        assertFalse(DictionaryMicroJudge.manifestHolds(folder, current))
    }

    @Test fun theS1PrefixContractHoldsForThisBuild() {
        assertEquals("llama.cpp moved: regenerate dictionary-prefix.bin", DictionaryFiles.S1_PREFIX_LLAMA_PIN, BuildConfig.LLAMA_CPP_PIN)
        assertTrue("the S1 checker prompt head moved: regenerate dictionary-prefix.bin", DictionaryUseJudge.prefixContractHolds())
    }
}
