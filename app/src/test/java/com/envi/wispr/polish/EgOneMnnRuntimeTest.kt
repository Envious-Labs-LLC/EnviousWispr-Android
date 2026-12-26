package com.envi.wispr.polish

import com.envi.wispr.models.EngineCache
import com.envi.wispr.models.ModelManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/**
 * Product Outcome (F2 Part 1 & F9): when these fail, an interrupted EG-1 Micro weight-cache build leaves partial
 * `.static` files occupying storage before the `StatFs` check (causing false `"not enough storage for the engine cache"`
 * errors), or a built cache demands prefix space in Kotlin before native `prepareEntry()` can evict old prefix entries.
 */
class EgOneMnnRuntimeTest {
    @get:Rule val temp = TemporaryFolder()

    /** REVERT: omit `clearIncompleteFiles` in `prepareCacheForLoad`; partial weight files remain before `StatFs`. */
    @Test fun incompleteWeightCacheIsReclaimedBeforeLoadStorageCheckWhilePrefixSurvives() {
        val cache = temp.newFolder("eg1-incomplete")
        val partial = File(cache, "0_0_0_0_0.static").apply { writeBytes(ByteArray(8_192)) }
        val prefix = File(cache, EngineCache.PREFIX_FOLDER).apply { mkdirs() }
        val savedPrefix = File(prefix, "p0123456789abcdef.ok").apply { writeText("count 1\n") }

        assertFalse("no sync.static marker means cache is incomplete", EgOneMnnRuntime.cacheBuilt(cache))
        val needed = EgOneMnnRuntime.prepareCacheForLoad(cache)

        assertFalse("torn partial weight file was reclaimed before StatFs", partial.exists())
        assertTrue("prefix subfolder and entry survive", savedPrefix.isFile)
        assertEquals("unbuilt cache still requests full engineCacheBytes", ModelManifest.eg1Micro.engineCacheBytes, needed)
    }

    /** REVERT: keep `PREFIX_AND_SCRATCH_BYTES` on `loadRequiredCacheBytes`; cold-start EG-1 fails below 175.7 MB before native eviction runs. */
    @Test fun builtWeightCacheSurvivesPrepareAndReservesOnlyScratchAtLoadWhileSettingsKeepsPrefixAllowance() {
        val cache = temp.newFolder("eg1-built")
        val weights = File(cache, "0_0_0_0_0.static").apply { writeBytes(ByteArray(2_048)) }
        File(cache, "0_0_0_0_sync.static").writeBytes(ByteArray(0))

        assertTrue(EgOneMnnRuntime.cacheBuilt(cache))
        val loadNeeded = EgOneMnnRuntime.prepareCacheForLoad(cache)
        assertTrue("built weights stay intact", weights.isFile)
        assertEquals("cold-start load reserves KV scratch only so native prepareEntry can evict", EgOneMnnRuntime.KV_SCRATCH_BYTES, loadNeeded)
        assertEquals(
            "Settings storage diagnostics keeps prefix + scratch allowance",
            EgOneMnnRuntime.PREFIX_AND_SCRATCH_BYTES,
            EgOneMnnRuntime.requiredEngineCacheBytes(cache),
        )
    }

    /** REVERT: allow symlink `*sync.static` in `cacheBuilt` or ignore `clearIncompleteFiles` returning false. */
    @Test fun symlinkSyncMarkerIsNotTrustedAndFailsClosed() {
        val outside = temp.newFile("real_sync.static")
        val cache = temp.newFolder("eg1-symlink")
        Files.createSymbolicLink(File(cache, "0_0_0_0_sync.static").toPath(), outside.toPath())

        assertFalse("symlink sync.static is never treated as a built cache", EgOneMnnRuntime.cacheBuilt(cache))
        try {
            EgOneMnnRuntime.prepareCacheForLoad(cache)
            fail("unexpected symlink inside unbuilt cache must fail closed")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("incomplete engine cache"))
        }
        assertTrue("symlink target file outside cache is untouched", outside.isFile)
    }
}
