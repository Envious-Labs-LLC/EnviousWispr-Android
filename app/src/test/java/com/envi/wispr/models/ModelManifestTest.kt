package com.envi.wispr.models

import com.envi.wispr.dictionary.DictionaryFiles
import com.envi.wispr.polish.S1ModelSelector
import java.io.File
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Drift guards for shipped downloads and product checks for the sources the app will accept. */
class ModelManifestTest {
    @get:Rule val temp = TemporaryFolder()

    // Keep both actual pins, file order and paths, with tiny same-size substitutes for the five files.
    private fun fixture(pin: ModelDescriptor, version: String): ModelDescriptor = pin.copy(
        files = pin.files.map { entry ->
            val bytes = (version + entry.name).toByteArray()
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            entry.copy(expectedBytes = bytes.size.toLong(), sha256 = digest)
        },
        previous = emptyList(),
    )

    @Test fun freshStartDuringTransferUsesOldWeightsUntilVerifiedIdleSwap() {
        val root = temp.newFolder("models")
        val store = ModelDeliveryStore(root)
        val old = fixture(ModelManifest.eg1Micro.previous.single(), "1.0")
        val next = fixture(ModelManifest.eg1Micro, "1.1").copy(previous = listOf(old))
        val legacy = temp.newFolder("legacy")
        old.files.forEach { File(legacy, it.name).writeText("1.0" + it.name) }
        // Adoption verifies the source but leaves the new copy cold, as after process restart.
        assertEquals(DownloadState.READY, store.adoptExisting(old, legacy).state)
        assertTrue(ModelUpdates.owed(root, next))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val transfer = workers.submit<DownloadStatus> {
                store.download(next, ModelTransport { url, _ ->
                    entered.countDown()
                    check(release.await(30, TimeUnit.SECONDS)) { "test transfer was not released" }
                    TransportResponse(ByteArrayInputStream(("1.1" + url.substringAfterLast('/')).toByteArray()), false)
                }, admission = { null })
            }
            assertTrue("download never opened", entered.await(10, TimeUnit.SECONDS))
            val installed = workers.submit<ModelDescriptor?> { store.installedDescriptor(next) }.get(10, TimeUnit.SECONDS)
            assertEquals(old, installed)
            assertEquals(0.884, DictionaryFiles.microCutoff(checkNotNull(installed)))
            assertEquals(old, store.cacheIdentity(next)?.model)
            release.countDown()
            assertEquals(DownloadState.STAGED, transfer.get(10, TimeUnit.SECONDS).state)
            val selected = checkNotNull(S1ModelSelector.resolve(root, next))
            assertEquals("1.0config.json", selected.file.readText())
            val cache = temp.newFolder("cache")
            val oldCache = EngineCache.folder(cache, selected.descriptor, "engine")
            assertTrue(oldCache.mkdirs())
            File(oldCache, "weights.static").writeText("old")
            assertEquals(next.engineCacheBytes, EngineCache.remainingBytes(cache, next, "engine"))
            assertEquals(DownloadState.READY, store.admitVerifiedStaging(next).state)
            val replacement = checkNotNull(S1ModelSelector.resolve(root, next))
            assertEquals("1.1config.json", replacement.file.readText())
            assertEquals(next, replacement.descriptor)
            assertEquals(next, store.cacheIdentity(next)?.model)
            assertFalse(EngineCache.folder(cache, replacement.descriptor, "engine").exists())
            assertNull(S1ModelSelector.resolve(root, old))
            assertFalse(ModelUpdates.owed(root, next))
        } finally {
            release.countDown()
            workers.shutdownNow()
        }
    }

    /**
     * Drift guard (#108): every previous revision a model keeps loadable is the same model at a different pin, with
     * the same file names the engine opens, itself pinned and verifiable, and no deeper chain.
     * REVERT: list a previous revision with a different id, a renamed file, or the current revision.
     */
    @Test fun previousRevisionsAreTheSameModelAtAnotherPin() {
        ModelManifest.all.forEach { model ->
            model.previous.forEach { old ->
                assertEquals("${model.id}: id", model.id, old.id)
                assertEquals("${model.id}: engine", model.engineId, old.engineId)
                assertEquals("${model.id}: file names", model.files.map { it.name }.toSet(), old.files.map { it.name }.toSet())
                assertFalse("${model.id}: a previous revision is not the current one", old.pinnedRevision == model.pinnedRevision)
                assertTrue("${model.id}: pinned and verifiable", old.isAvailable)
                assertTrue("${model.id}: no nesting", old.previous.isEmpty())
            }
        }
    }

    @Test fun productionDescriptorsCarryPinnedVerifiedReceipts() {
        assertTrue(ModelManifest.parakeet.isAvailable)
        assertTrue(ModelManifest.s1.isAvailable)
        assertTrue(ModelManifest.eg1Micro.isAvailable)
        assertEquals("3b80a92332b5d34c364a35a880ef049c7fede9f2", ModelManifest.parakeet.pinnedRevision)
        assertEquals("34add00a48a2e5d24e5a4ee5405a99620a3a240c", ModelManifest.s1.pinnedRevision)
        assertEquals("eg1-micro-1.1-j3q-mnn-b32", ModelManifest.eg1Micro.pinnedRevision)
        assertEquals("mnn", ModelManifest.eg1Micro.engineId)
        assertEquals(listOf("config.json", "llm_config.json", "llm.mnn", "llm.mnn.weight", "tokenizer.mtok"), ModelManifest.eg1Micro.files.map { it.name })
        assertEquals(254L + 4_138L + 2_603_920L + 597_498_250L + 7_337_120L, ModelManifest.eg1Micro.files.sumOf { it.expectedBytes })
        val old = ModelManifest.eg1Micro.previous.single()
        assertEquals("eg1-micro-1.0-g3d-mnn-b32", old.pinnedRevision)
        // Fingerprints of the ordered receipts generated from the two real downloads.
        fun receiptHash(model: ModelDescriptor): String {
            val lines = listOf(model.pinnedRevision) + model.files.map { "${it.name}=${it.expectedBytes}:${it.sha256}" }
            return java.security.MessageDigest.getInstance("SHA-256").digest(lines.joinToString("\n").toByteArray())
                .joinToString("") { "%02x".format(it) }
        }
        assertEquals("e12ea468c57aa0d68566efd447851e0611c4a6949c6d65e355875cab01ebe2fa", receiptHash(old))
        assertEquals("cd1697eb43604c71a78cd7224a0c43194bb9736313cc2e8f0bfb962ec1ce5200", receiptHash(ModelManifest.eg1Micro))
        for (pin in listOf(old, ModelManifest.eg1Micro)) {
            assertTrue(pin.files.all { it.sources == listOf("https://models.enviouslabs.co/eg1/${pin.pinnedRevision}/${it.name}") })
        }
        assertEquals(listOf(ModelManifest.parakeet, ModelManifest.s1), ModelManifest.ONBOARDING)
        assertEquals(listOf(ModelManifest.s1, ModelManifest.eg1Micro), ModelManifest.LOCAL_POLISH)
        assertEquals(ModelManifest.s1, ModelManifest.localPolish(null))
        assertEquals(ModelManifest.s1, ModelManifest.localPolish("unknown"))
        assertEquals(ModelManifest.s1, ModelManifest.localPolish("s1-mini"))
        assertEquals(ModelManifest.eg1Micro, ModelManifest.localPolish("eg1-micro"))
    }

    /**
     * #458: the speech model is Parakeet Ultra in the onnx-asr layout, under its own storage id, from our host. The
     * pins are the files the endings gate measured (0 of 288 lost endings) and the founder approved.
     * MUTATIONS: reuse a retired id (`parakeet`, `parakeet-sq`: it would share a swept folder); change a byte count or
     * hash; drop a file.
     */
    /**
     * #574: the three self-learning descriptors, each pinned to the SHA-1 of its sorted `name sha256` lines (the hosted
     * path segment), never onboarding or polish models. REVERT: change a hash or size without moving the revision.
     */
    /** #644: the same rule for the second speech engine, which Setup never downloads. */
    @Test fun cohereSmallIsPinnedToItsOwnFileListAndNeverPartOfSetup() {
        val model = ModelManifest.cohereSmall
        val lines = model.files.map { "${it.name} ${it.sha256}" }.sorted().joinToString("\n")
        val sha1 = java.security.MessageDigest.getInstance("SHA-1").digest(lines.toByteArray()).joinToString("") { "%02x".format(it) }
        assertEquals(sha1, model.pinnedRevision)
        assertTrue(model.isAvailable)
        assertFalse(model in ModelManifest.ONBOARDING)
        assertEquals(488_472_889L, model.files.sumOf { it.expectedBytes })
    }

    @Test fun dictionaryDescriptorsArePinnedToTheirOwnFileLists() {
        ModelManifest.DICTIONARY.forEach { model ->
            assertTrue(model.id, model.isAvailable)
            val lines = model.files.map { "${it.name} ${it.sha256}" }.sorted().joinToString("\n")
            val sha1 = java.security.MessageDigest.getInstance("SHA-1").digest(lines.toByteArray()).joinToString("") { "%02x".format(it) }
            assertEquals(model.id, sha1, model.pinnedRevision)
            assertFalse(model.id, model in ModelManifest.ONBOARDING || model in ModelManifest.LOCAL_POLISH)
        }
        assertEquals(listOf(281_519_483L + 34_363_188L, 80_767_264L + 8_144_684L, 45_591_320L),
            ModelManifest.DICTIONARY.map { m -> m.files.sumOf { it.expectedBytes } })
        assertEquals(listOf("dictionary-learning", "dictionary-check-s1", "dictionary-check-micro"), ModelManifest.DICTIONARY.map { it.id })
        assertTrue(ModelManifest.all.containsAll(ModelManifest.DICTIONARY))
    }

    @Test fun theSpeechModelIsParakeetUltraUnderItsOwnId() {
        val speech = ModelManifest.parakeet
        assertEquals("parakeet-ultra", speech.id)
        assertEquals("Parakeet Ultra", speech.displayName)
        assertEquals(listOf("encoder-model.int8.onnx", "decoder_joint-model.int8.onnx", "vocab.txt"), speech.files.map { it.name })
        assertEquals(listOf(649_537_325L, 18_203_490L, 93_939L), speech.files.map { it.expectedBytes })
        assertEquals(
            listOf(
                "8a2b47169cf3f1b114010e12c0221bc6f07203289477a65a44847b9e3f1e01ed",
                "667ffde2242a560923cba6bc7f69ef03d736f8a36ca9588f2e6f9fa818cf2fc1",
                "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d",
            ),
            speech.files.map { it.sha256 },
        )
        assertTrue(speech.files.all { it.sourceUrl.startsWith("https://models.enviouslabs.co/parakeet-ultra/3b80a92332b5d34c364a35a880ef049c7fede9f2/") })
        assertFalse(ModelManifest.all.any { it.id in LegacyModelSweep.LEGACY })
    }

    private val rev = "2bda32ec70b097a55adaa07d9a7173915b43cc78"
    private val own = "https://models.enviouslabs.co/parakeet-onnx/$rev/encoder.int8.onnx"
    private val hf = "https://huggingface.co/csukuangfj/parakeet/resolve/$rev/encoder.int8.onnx?download=true"
    private fun ok(url: String, revision: String = rev, file: String = "encoder.int8.onnx") = validateModelSource(url, revision, file)

    @Test fun sourceRequiresHttps() {
        assertTrue(ok(own))
        assertFalse(ok(own.replace("https://", "http://")))
        assertFalse(ok("https:///parakeet-onnx/$rev/encoder.int8.onnx"))
    }

    /** Exactly two hosts, both ways: our own bucket domain and Hugging Face, nothing that looks like either (#168). */
    @Test fun sourceAcceptsExactlyTheTwoHosts() {
        assertTrue(ok(own))
        assertTrue(ok(hf))
        assertTrue("Hugging Face with no query", ok(hf.removeSuffix("?download=true")))
        assertFalse("a bare object at the root is not a revisioned path", ok("https://models.enviouslabs.co/encoder.int8.onnx"))
        assertFalse("a look-alike host", ok(own.replace("models.enviouslabs.co", "models.enviouslabs.co.evil.example")))
        assertFalse("a look-alike host", ok(own.replace("models.enviouslabs.co", "evil-models.enviouslabs.co")))
        assertFalse("Hugging Face without the resolve path", ok(hf.replace("/resolve/", "/blob/")))
        assertFalse("user info", ok(own.replace("https://", "https://a@")))
        assertFalse("a port", ok(own.replace("enviouslabs.co/", "enviouslabs.co:8443/")))
    }

    /**
     * Product Outcome (#284): the pinned revision is one whole path segment in its host's place, never a substring,
     * and the revision itself is a full commit hash. MUTATIONS: substring containment; any revision shape; no file check.
     */
    @Test fun theRevisionIsOneWholeSegmentInItsPlace() {
        assertFalse("the revision inside a longer segment", ok("https://models.enviouslabs.co/parakeet-onnx/${rev}x/encoder.int8.onnx"))
        assertFalse("the revision in the wrong place", ok("https://models.enviouslabs.co/$rev/parakeet-onnx/encoder.int8.onnx"))
        assertFalse("an extra segment", ok("https://models.enviouslabs.co/parakeet-onnx/$rev/x/encoder.int8.onnx"))
        assertFalse("Hugging Face revision in the repo place", ok("https://huggingface.co/csukuangfj/$rev/resolve/main/encoder.int8.onnx"))
        assertFalse("an escaped separator", ok("https://models.enviouslabs.co/parakeet-onnx/$rev%2Fx/encoder.int8.onnx"))
        assertFalse("a dot segment", ok("https://models.enviouslabs.co/parakeet-onnx/../$rev/encoder.int8.onnx"))
        assertFalse("a query on our host", ok("$own?v=1"))
        assertFalse("another query on Hugging Face", ok(hf.replace("download=true", "download=true&x=1")))
        assertFalse("a fragment", ok("$own#x"))
        assertFalse("an escaped ordinary character", ok(own.replace("parakeet-onnx", "para%6beet-onnx")))
        assertFalse("a trailing slash", ok("$own/"))
        assertFalse("a doubled slash", ok(own.replace("/$rev/", "//$rev/")))
    }

    @Test fun theRevisionIsAFullCommitHashAndTheLastSegmentIsTheFile() {
        assertFalse("a blank revision", ok(own.replace(rev, ""), revision = ""))
        assertFalse("a branch", ok(own.replace(rev, "main"), revision = "main"))
        assertFalse("a short hash", ok(own.replace(rev, "2bda32ec"), revision = "2bda32ec"))
        assertFalse("an uppercase hash", ok(own.replace(rev, rev.uppercase()), revision = rev.uppercase()))
        assertFalse("another file", ok(own, file = "decoder.int8.onnx"))
    }

    @Test fun eg1ArtifactRevisionsAreAcceptedOnlyUnderOurOwnEg1Prefix() {
        val eg1Rev = "eg1-micro-1.0-g3d"
        val eg1File = "eg1-micro-1.0-g3d-Q4_K_M-00001-of-00002.gguf"
        assertTrue(ok("https://models.enviouslabs.co/eg1/$eg1Rev/$eg1File", revision = eg1Rev, file = eg1File))
        assertFalse("s1 prefix still requires 40-hex commit hash", ok("https://models.enviouslabs.co/s1/$eg1Rev/$eg1File", revision = eg1Rev, file = eg1File))
        assertFalse("parakeet prefix still requires 40-hex commit hash", ok("https://models.enviouslabs.co/parakeet-ultra/$eg1Rev/$eg1File", revision = eg1Rev, file = eg1File))
        assertFalse("Hugging Face still requires 40-hex commit hash", ok("https://huggingface.co/enviouslabs/eg1/resolve/$eg1Rev/$eg1File", revision = eg1Rev, file = eg1File))
    }

    /** Every shipped file has our host first, Hugging Face second, and the pinned revision in both paths. */
    /**
     * Our host first for every file; a Hugging Face fallback wherever one is admissible. The speech model's encoder and
     * decoder sit in an `int8/` folder on Hugging Face, a shape `validateModelSource` rejects, so those two have our
     * host alone (#374). MUTATION: give them a Hugging Face fallback (the model then becomes unavailable).
     */
    @Test fun everyShippedFileHasOurHostFirstAndHuggingFaceAsTheFallback() {
        ModelManifest.all.forEach { model ->
            model.files.forEach { file ->
                assertTrue(file.name, file.sourceUrl.startsWith("https://models.enviouslabs.co/"))
                assertTrue(file.name, validateModelSource(file.sourceUrl, model.pinnedRevision, file.name))
                file.fallbackUrl?.let { fallback ->
                    assertTrue(file.name, fallback.startsWith("https://huggingface.co/"))
                    assertTrue(file.name, validateModelSource(fallback, model.pinnedRevision, file.name))
                }
            }
        }
        val withoutFallback = ModelManifest.all.flatMap { m -> m.files.filter { it.fallbackUrl == null }.map { "${m.id}/${it.name}" } }
        assertEquals(
            listOf(
                "parakeet-ultra/encoder-model.int8.onnx",
                "parakeet-ultra/decoder_joint-model.int8.onnx",
                "cohere-small/nano-cache-init.onnx",
                "cohere-small/nano-cache-init.onnx.data",
                "cohere-small/nano-decoder.onnx",
                "cohere-small/nano-decoder.onnx.data",
                "cohere-small/nano-encoder.onnx",
                "cohere-small/nano-encoder.onnx.data",
                "cohere-small/nano-frontend.f32",
                "cohere-small/nano-vocab.txt",
                "eg1-micro/config.json",
                "eg1-micro/llm_config.json",
                "eg1-micro/llm.mnn",
                "eg1-micro/llm.mnn.weight",
                "eg1-micro/tokenizer.mtok",
                "dictionary-learning/edit-judge-recovered-fp16-storage.onnx",
                "dictionary-learning/tokenizer.json",
                "dictionary-check-s1/s1c-d5-f16.gguf",
                "dictionary-check-s1/dictionary-prefix.bin",
                "dictionary-check-micro/lora.mnn",
            ),
            withoutFallback,
        )
    }

    /** #284: a source that carries the revision in the wrong place, or a revision that is not a full hash, makes the model unavailable. */
    @Test fun aRevisionOutOfPlaceOrOfTheWrongShapeMakesTheModelUnavailable() {
        val good = ModelManifest.s1
        val misplaced = good.copy(files = good.files.map { it.copy(sourceUrl = "https://models.enviouslabs.co/${good.pinnedRevision}/s1/${it.name}") })
        assertFalse(misplaced.isAvailable)
        val short = good.pinnedRevision.take(8)
        val shortRevision = good.copy(
            pinnedRevision = short,
            files = good.files.map { it.copy(sourceUrl = it.sourceUrl.replace(good.pinnedRevision, short), fallbackUrl = it.fallbackUrl!!.replace(good.pinnedRevision, short)) },
        )
        assertFalse(shortRevision.isAvailable)
    }

    @Test fun aFallbackWithoutThePinnedRevisionMakesTheModelUnavailable() {
        val good = ModelManifest.s1
        val bad = good.copy(files = good.files.map { it.copy(fallbackUrl = "https://huggingface.co/x/y/resolve/other/f") })
        assertTrue(good.isAvailable)
        assertFalse(bad.isAvailable)
    }
}
