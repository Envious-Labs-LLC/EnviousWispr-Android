package com.envi.wispr.models

import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome. When these fail the user loses a working speech engine: a model that never admits, one
 * that admits without verifying, or a failed update that takes the working model down with it.
 */
class ModelDeliveryStoreTest {
    @Test fun deletingTheReceiptOrReplacingAFileInvalidatesTheResidentInstallationStamp() {
        val bytes = "tiny verified model".toByteArray()
        val model = descriptor(bytes)
        val root = Files.createTempDirectory("installation-stamp").toFile()
        val store = ModelDeliveryStore(root)
        assertEquals(DownloadState.READY, store.download(model, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(bytes), false) }).state)
        assertTrue(store.isVerified(model))
        val original = requireNotNull(store.installationStamp(model))
        val file = java.io.File(root, "demo/model.bin")
        assertTrue(file.delete()); file.writeBytes(bytes)
        assertFalse(original == store.installationStamp(model))
        assertTrue(java.io.File(root, "demo/.verified-receipt").delete())
        assertEquals(null, store.installationStamp(model))
    }
    @Test fun pauseCanBeWrittenWhileTheNetworkReadIsBlocked() {
        val payload = "model payload".toByteArray()
        val model = descriptor(payload)
        val root = Files.createTempDirectory("paused-transfer").toFile()
        val controls = ModelDeliveryControlStore(root)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val paused = java.util.concurrent.CountDownLatch(1)
        val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val download = executor.submit<DownloadStatus> {
                ModelDeliveryStore(root).download(model, ModelTransport { _, _ ->
                    TransportResponse(object : ByteArrayInputStream(payload) {
                        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                            entered.countDown()
                            check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                            return super.read(buffer, offset, length)
                        }
                    }, false)
                }, object : DownloadControl { override fun isPaused() = controls.read(model) == ModelDeliveryControlState.PAUSED })
            }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            executor.submit { controls.write(model, ModelDeliveryControlState.PAUSED); paused.countDown() }
            assertTrue("Pause must not wait for the download to finish", paused.await(2, java.util.concurrent.TimeUnit.SECONDS))
            release.countDown()
            assertEquals(DownloadState.PAUSED, download.get(5, java.util.concurrent.TimeUnit.SECONDS).state)
            assertEquals(payload.size.toLong(), ModelDeliveryStore(root).stagedBytes(model))
            assertFalse(ModelDeliveryStore(root).isVerified(model))
        } finally { release.countDown(); executor.shutdown(); executor.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS); root.deleteRecursively() }
    }

    @Test fun anotherModelCanFinishWhileOneTransferIsBlocked() {
        val payload = "payload".toByteArray()
        val first = descriptor(payload)
        val second = first.copy(id = "second")
        val root = Files.createTempDirectory("independent-models").toFile()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            executor.submit {
                ModelDeliveryStore(root).download(first, ModelTransport { _, _ ->
                    entered.countDown(); check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    TransportResponse(ByteArrayInputStream(payload), false)
                })
            }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val other = executor.submit<DownloadStatus> { ModelDeliveryStore(root).download(second, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(payload), false) }) }
            assertEquals(DownloadState.READY, other.get(2, java.util.concurrent.TimeUnit.SECONDS).state)
        } finally { release.countDown(); executor.shutdown(); executor.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS); root.deleteRecursively() }
    }

    @Test fun downloadsVerifiesAndAtomicallyPromotes() {
        val bytes = "model payload".toByteArray()
        val model = descriptor(bytes)
        val root = Files.createTempDirectory("models").toFile()
        val status = ModelDeliveryStore(root).download(model, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(bytes), false) })
        assertEquals(DownloadState.READY, status.state)
        assertEquals("model payload", java.io.File(root, "demo/model.bin").readText())
        assertFalse(java.io.File(root, ".demo.download").exists())
        root.deleteRecursively()
    }

    @Test fun resumesExistingPartialWhenTransportHonorsRange() {
        val bytes = "model payload".toByteArray()
        val model = descriptor(bytes)
        val root = Files.createTempDirectory("models").toFile()
        // Stamped with THIS revision, which is what makes it resumable. An unstamped partial cannot be
        // attributed to any revision, so it is discarded rather than resumed: that is the one-time cost of
        // introducing the stamp, paid by anyone mid-download when it first ships.
        val partial = java.io.File(root, ".demo.download/model.bin.part").apply { parentFile.mkdirs(); writeBytes(bytes.copyOf(5)) }
        java.io.File(root, ".demo.download/.staging-revision").writeText(R1)
        val status = ModelDeliveryStore(root).download(model, ModelTransport { _, offset ->
            assertEquals(5, offset)
            TransportResponse(ByteArrayInputStream(bytes.copyOfRange(offset.toInt(), bytes.size)), true)
        })
        assertEquals(DownloadState.READY, status.state)
        assertTrue(java.io.File(root, "demo/model.bin").exists())
        partial.delete()
        root.deleteRecursively()
    }

    @Test fun badChecksumQuarantinesAndNeverPromotes() {
        val bytes = "bad payload".toByteArray()
        val model = descriptor("correct".toByteArray())
        val root = Files.createTempDirectory("models").toFile()
        val status = ModelDeliveryStore(root).download(model, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(bytes), false) })
        assertEquals(DownloadState.REPAIR_NEEDED, status.state)
        assertFalse(java.io.File(root, "demo").exists())
        assertTrue(root.listFiles()!!.any { it.name.contains("quarantine") })
        root.deleteRecursively()
    }

    @Test fun pauseAndCancelKeepPartialAndDoNotAdmit() {
        val bytes = "model payload".toByteArray()
        val model = descriptor(bytes)
        val root = Files.createTempDirectory("models").toFile()
        val paused = ModelDeliveryStore(root).download(model, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(bytes), false) }, object : DownloadControl { override fun isPaused() = true })
        assertEquals(DownloadState.PAUSED, paused.state)
        assertFalse(java.io.File(root, "demo").exists())
        val cancelled = ModelDeliveryStore(root).download(model, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(bytes), false) }, object : DownloadControl { override fun isCancelled() = true })
        assertEquals(DownloadState.CANCELLED, cancelled.state)
        root.deleteRecursively()
    }

    @Test fun removeAndRepairDeleteAdmittedModel() {
        val bytes = "model payload".toByteArray(); val model = descriptor(bytes)
        val root = Files.createTempDirectory("models").toFile(); val store = ModelDeliveryStore(root)
        store.download(model, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(bytes), false) })
        assertEquals(true, store.repair(model, java.util.UUID.randomUUID())); assertFalse(store.finalDirectory(model).exists())
        root.deleteRecursively()
    }

    @Test fun repeatedRepairDoesNotDiscardDownloadedBytes() {
        val bytes = "model payload".toByteArray()
        val model = descriptor(bytes)
        val root = Files.createTempDirectory("repair-restart").toFile()
        val request = java.util.UUID.randomUUID()
        try {
            assertEquals(true, ModelDeliveryStore(root).repair(model, request))
            val part = java.io.File(root, ".demo.download/model.bin.part").apply { parentFile.mkdirs(); writeBytes(bytes.copyOf(5)) }
            java.io.File(part.parentFile, ".staging-revision").writeText(R1)
            assertEquals(true, ModelDeliveryStore(root).repair(model, request))
            assertEquals("a retry must retain its five downloaded bytes", 5L, part.length())
            val resumed = ModelDeliveryStore(root).download(model, ModelTransport { _, offset ->
                assertEquals(5L, offset)
                TransportResponse(ByteArrayInputStream(bytes.copyOfRange(5, bytes.size)), true)
            })
            assertEquals(DownloadState.READY, resumed.state)
            assertTrue(ModelDeliveryStore(root).isVerified(model))
            assertEquals(true, ModelDeliveryStore(root).repair(model, request, exclusive = { error("completed cleanup must not stop engines again") }))
            assertTrue("the completed model survives a replayed repair attempt", ModelDeliveryStore(root).isVerified(model))
        } finally { root.deleteRecursively() }
    }

    @Test fun aRestartReusesACompletedFileAndResumesOnlyTheInterruptedOne() {
        val first = "first model bytes".toByteArray()
        val second = "second model bytes".toByteArray()
        val model = descriptor(first).copy(files = listOf(
            ModelFile("first.bin", first.size.toLong(), hash(first), "https://huggingface.co/test/model/resolve/$R1/first.bin"),
            ModelFile("second.bin", second.size.toLong(), hash(second), "https://huggingface.co/test/model/resolve/$R1/second.bin"),
        ))
        val root = Files.createTempDirectory("multi-file-restart").toFile()
        try {
            val interrupted = ModelDeliveryStore(root).download(model, ModelTransport { url, _ ->
                if (url.endsWith("first.bin")) TransportResponse(ByteArrayInputStream(first), false)
                else TransportResponse(object : java.io.InputStream() {
                    var delivered = false
                    override fun read(): Int = throw java.io.IOException("synthetic interruption")
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        if (delivered) throw java.io.IOException("synthetic interruption")
                        delivered = true
                        second.copyInto(buffer, offset, 0, 3)
                        return 3
                    }
                }, false)
            })
            assertEquals(DownloadState.FAILED, interrupted.state)
            assertEquals("first model bytes", java.io.File(root, ".demo.download/first.bin").readText())
            assertEquals(3L, java.io.File(root, ".demo.download/second.bin.part").length())
            val requests = mutableListOf<Pair<String, Long>>()
            val resumed = ModelDeliveryStore(root).download(model, ModelTransport { url, offset ->
                assertTrue("completed first file must not be fetched again", url.endsWith("second.bin"))
                requests += "second.bin" to offset
                TransportResponse(ByteArrayInputStream(second.copyOfRange(offset.toInt(), second.size)), true)
            })
            assertEquals(listOf("second.bin" to 3L), requests)
            assertEquals(DownloadState.READY, resumed.state)
            assertTrue(ModelDeliveryStore(root).isVerified(model))
        } finally { root.deleteRecursively() }
    }

    @Test fun aNewRepairRequestReallyCleansThePreviousRequest() {
        val model = descriptor("model payload".toByteArray())
        val root = Files.createTempDirectory("new-repair").toFile()
        try {
            val store = ModelDeliveryStore(root)
            assertEquals(true, store.repair(model, java.util.UUID.randomUUID()))
            val partial = java.io.File(root, ".demo.download/model.bin.part").apply { parentFile.mkdirs(); writeText("saved") }
            assertEquals(true, store.repair(model, java.util.UUID.randomUUID()))
            assertFalse(partial.exists())
        } finally { root.deleteRecursively() }
    }

    @Test fun aChangedDescriptorCannotBorrowTheOldCleanupReceipt() {
        val model = descriptor("model payload".toByteArray())
        val root = Files.createTempDirectory("changed-repair").toFile()
        val request = java.util.UUID.randomUUID()
        try {
            assertEquals(true, ModelDeliveryStore(root).repair(model, request))
            val partial = java.io.File(root, ".demo.download/model.bin.part").apply { parentFile.mkdirs(); writeText("saved") }
            assertEquals(true, ModelDeliveryStore(root).repair(descriptor("new model payload".toByteArray(), R2), request))
            assertFalse(partial.exists())
        } finally { root.deleteRecursively() }
    }

    @Test fun aDeferredRepairGateLeavesDataAndRetriesTheSameCleanup() {
        val model = descriptor("model payload".toByteArray())
        val root = Files.createTempDirectory("deferred-repair").toFile()
        val request = java.util.UUID.randomUUID()
        try {
            val partial = java.io.File(root, ".demo.download/model.bin.part").apply { parentFile.mkdirs(); writeText("saved") }
            assertEquals(null, ModelDeliveryStore(root).repair(model, request, exclusive = { null }))
            assertEquals("saved", partial.readText())
            assertEquals(true, ModelDeliveryStore(root).repair(model, request))
            assertFalse(partial.exists())
        } finally { root.deleteRecursively() }
    }

    @Test fun cancellationDuringEngineStopPreventsTheFirstDeletion() {
        val bytes = "model payload".toByteArray()
        val model = descriptor(bytes)
        val root = Files.createTempDirectory("cancelled-repair").toFile()
        try {
            val store = ModelDeliveryStore(root)
            store.download(model, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(bytes), false) })
            var cancelled = false
            val control = object : DownloadControl { override fun isCancelled() = cancelled }
            assertEquals(false, store.repair(model, java.util.UUID.randomUUID(), control, exclusive = { mutation ->
                cancelled = true
                mutation()
            }))
            assertTrue("cancelled repair preserves the installed model", store.isVerified(model))
        } finally { root.deleteRecursively() }
    }

    @Test fun malformedRepairReceiptRefusesCleanupWithoutDiscardingProgress() {
        val root = Files.createTempDirectory("malformed-repair").toFile()
        val model = descriptor("model payload".toByteArray())
        try {
            java.io.File(root, ".model-controls/demo.repair").apply { parentFile.mkdirs(); writeText("incomplete record") }
            val partial = java.io.File(root, ".demo.download/model.bin.part").apply { parentFile.mkdirs(); writeText("saved") }
            assertEquals(false, ModelDeliveryStore(root).repair(model, java.util.UUID.randomUUID()))
            assertEquals("saved", partial.readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun linkedRepairReceiptCannotAuthorizeCleanupOrResume() {
        val root = Files.createTempDirectory("linked-repair").toFile()
        val model = descriptor("model payload".toByteArray())
        val request = java.util.UUID.randomUUID()
        try {
            assertEquals(true, ModelDeliveryStore(root).repair(model, request))
            val record = java.io.File(root, ".model-controls/demo.repair")
            val outside = java.io.File(root, "saved-record").apply { writeText(record.readText()) }
            assertTrue(record.delete())
            Files.createSymbolicLink(record.toPath(), outside.toPath())
            val partial = java.io.File(root, ".demo.download/model.bin.part").apply { parentFile.mkdirs(); writeText("saved") }
            assertEquals(false, ModelDeliveryStore(root).repair(model, request))
            assertEquals("saved", partial.readText())
            assertTrue(outside.isFile)
        } finally { root.deleteRecursively() }
    }

    @Test fun unavailableControlDirectoryCannotDeleteTheModel() {
        val root = Files.createTempDirectory("unavailable-repair-record").toFile()
        val bytes = "model payload".toByteArray()
        val model = descriptor(bytes)
        try {
            val store = ModelDeliveryStore(root)
            store.download(model, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(bytes), false) })
            java.io.File(root, ".model-controls").writeText("not a directory")
            assertEquals(false, store.repair(model, java.util.UUID.randomUUID()))
            assertTrue(store.isVerified(model))
        } finally { root.deleteRecursively() }
    }

    @Test fun aVerifiedFullPartIsNotFetchedAgainAfterDeathBeforeRename() {
        val root = Files.createTempDirectory("full-model-part").toFile()
        val bytes = "model payload".toByteArray()
        val model = descriptor(bytes)
        try {
            val part = java.io.File(root, ".demo.download/model.bin.part").apply { parentFile.mkdirs(); writeBytes(bytes) }
            java.io.File(part.parentFile, ".staging-revision").writeText(R1)
            val store = ModelDeliveryStore(root)
            assertEquals(13L, store.resumableBytes(model))
            assertEquals(DownloadState.READY, store.download(model, ModelTransport { _, _ -> error("a verified full part must not be fetched") }).state)
            assertTrue(store.isVerified(model))
        } finally { root.deleteRecursively() }
    }

    @Test fun interruptedReceiptWritingKeepsCompletedFilesWithoutRefetching() {
        val root = Files.createTempDirectory("unfinished-staging-receipt").toFile()
        val bytes = "model payload".toByteArray()
        val model = descriptor(bytes)
        try {
            val completed = java.io.File(root, ".demo.download/model.bin").apply { parentFile.mkdirs(); writeBytes(bytes) }
            java.io.File(completed.parentFile, ".staging-revision").writeText(R1)
            java.io.File(completed.parentFile, ".verified-receipt").writeText("interrupted receipt")
            val store = ModelDeliveryStore(root)
            val result = store.download(model, ModelTransport { _, _ -> error("verified completed files must not be fetched") })
            assertEquals(DownloadState.READY, result.state)
            assertTrue(store.isVerified(model))
            assertEquals("model payload", java.io.File(root, "demo/model.bin").readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun corruptedCompletedBytesAreNotCountedAsReusableSpace() {
        val root = Files.createTempDirectory("corrupt-completed-file").toFile()
        val bytes = "model payload".toByteArray()
        val model = descriptor(bytes)
        try {
            val completed = java.io.File(root, ".demo.download/model.bin").apply { parentFile.mkdirs(); writeBytes(bytes.copyOf().apply { this[0] = 0 }) }
            java.io.File(completed.parentFile, ".staging-revision").writeText(R1)
            val store = ModelDeliveryStore(root)
            assertEquals(0L, store.resumableBytes(model))
            val repaired = store.download(model, ModelTransport { _, offset ->
                assertEquals(0L, offset)
                TransportResponse(ByteArrayInputStream(bytes), false)
            })
            assertEquals(DownloadState.READY, repaired.state)
            assertTrue(store.isVerified(model))
        } finally { root.deleteRecursively() }
    }

    @Test fun controlStatePersistsInAppPrivateControlDirectory() {
        val root = Files.createTempDirectory("models").toFile()
        val model = descriptor("payload".toByteArray())
        ModelDeliveryControlStore(root).write(model, ModelDeliveryControlState.PAUSED)
        assertEquals(ModelDeliveryControlState.PAUSED, ModelDeliveryControlStore(root).read(model))
        ModelDeliveryControlStore(root).clear(model)
        assertEquals(ModelDeliveryControlState.ACTIVE, ModelDeliveryControlStore(root).read(model))
        root.deleteRecursively()
    }

    @Test fun admittedOlderReceiptReportsUpdateWithoutReplacingModel() {
        val bytes = "model payload".toByteArray()
        val installed = descriptor(bytes, R1)
        val newer = descriptor(bytes, R2)
        val root = Files.createTempDirectory("models").toFile()
        val store = ModelDeliveryStore(root)
        store.download(installed, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(bytes), false) })
        assertTrue(store.needsUpdate(newer))
        assertEquals("model payload", java.io.File(root, "demo/model.bin").readText())
        root.deleteRecursively()
    }

    @Test fun aCorruptUpdateLeavesTheAdmittedModelByteIdentical() {
        val installed = descriptor("first payload".toByteArray(), R1)
        val newer = descriptor("second payload".toByteArray(), R2)
        val root = Files.createTempDirectory("models").toFile()
        val store = ModelDeliveryStore(root)
        store.download(installed, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream("first payload".toByteArray()), false) })

        val status = store.download(newer, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream("truncated".toByteArray()), false) })

        // The admitted directory is never touched: a hash mismatch quarantines the staging copy and returns
        // before the promotion rename. Moving the promotion ahead of verification turns this red.
        assertEquals(DownloadState.REPAIR_NEEDED, status.state)
        assertEquals("first payload", java.io.File(root, "demo/model.bin").readText())
        // But it is NOT a fallback. Production asks isVerified with the NEW descriptor, which these bytes fail,
        // so the surviving files shorten the recovery and cannot serve a dictation.
        assertFalse(store.isVerified(newer))
        assertTrue(store.isVerified(installed))
        root.deleteRecursively()
    }

    @Test fun aValidUpdateReplacesTheAdmittedModelAndItsReceipt() {
        val installed = descriptor("first payload".toByteArray(), R1)
        val newer = descriptor("second payload".toByteArray(), R2)
        val root = Files.createTempDirectory("models").toFile()
        val store = ModelDeliveryStore(root)
        store.download(installed, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream("first payload".toByteArray()), false) })

        val status = store.download(newer, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream("second payload".toByteArray()), false) })

        assertEquals(DownloadState.READY, status.state)
        assertEquals("second payload", java.io.File(root, "demo/model.bin").readText())
        // The receipt moved with the bytes, so the old revision no longer reads as installed and nothing
        // still offers an update. Skipping the receipt rewrite turns this red.
        assertTrue(store.isVerified(newer))
        assertFalse(store.needsUpdate(newer))
        assertFalse(store.isVerified(installed))
        root.deleteRecursively()
    }

    @Test fun aPartialLeftByAnOlderRevisionIsNeverResumedWhateverItsLength() {
        // BOTH lengths, because fixing only the longer one was the round-4 mistake. Longer wedges on an
        // HTTP 416 with the screen offering only Update, which repeats it. Shorter is quieter and costs
        // more: it looks resumable, so the new suffix lands on old bytes and the whole 670 MB transfer is
        // spent before the hash rejects it.
        listOf(
            "a much longer partial left by the previous revision" to "longer than the new file",
            "old" to "shorter than the new file",
        ).forEach { (stale, note) ->
            val bytes = "second payload".toByteArray()
            val newer = descriptor(bytes, R2)
            val root = Files.createTempDirectory("models").toFile()
            java.io.File(root, ".demo.download/model.bin.part").apply {
                parentFile.mkdirs()
                writeBytes(stale.toByteArray())
            }
            val offsets = mutableListOf<Long>()

            val status = ModelDeliveryStore(root).download(newer, ModelTransport { _, offset ->
                offsets += offset
                TransportResponse(ByteArrayInputStream(bytes), false)
            })

            // Asserting the offsets, not just the end state: an in-memory transport answers a bad resume
            // with resumed=false, which the existing fallback already survives, so only the offset list
            // separates "never asked to resume" from "asked, then recovered".
            assertEquals("resumed a stale partial $note", listOf(0L), offsets)
            assertEquals(DownloadState.READY, status.state)
            assertEquals("second payload", java.io.File(root, "demo/model.bin").readText())
            root.deleteRecursively()
        }
    }

    @Test fun theStagingRevisionStampIsNeverAdmittedIntoTheModelDirectory() {
        val bytes = "model payload".toByteArray()
        val model = descriptor(bytes)
        val root = Files.createTempDirectory("models").toFile()
        val store = ModelDeliveryStore(root)

        store.download(model, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(bytes), false) })

        // isVerified demands EXACTLY the manifest's files plus the receipt, so a leftover stamp would make
        // a byte-perfect model read as not ready, which is the silent failure this whole layer exists to
        // avoid.
        assertEquals(
            setOf("model.bin", ".verified-receipt"),
            java.io.File(root, "demo").listFiles()!!.map { it.name }.toSet(),
        )
        assertTrue(store.isVerified(model))
        root.deleteRecursively()
    }

    /**
     * #461. MUTATION: put `File.deleteRecursively` back in `remove`; it walks through the link and empties the
     * folder outside the models root.
     */
    @Test fun removeDeletesALinkInsideTheModelFolderWithoutFollowingIt() {
        val bytes = "tiny verified model".toByteArray()
        val model = descriptor(bytes)
        val root = Files.createTempDirectory("remove-link").toFile()
        val outside = Files.createTempDirectory("outside-models").toFile()
        val precious = java.io.File(outside, "photo.jpg").apply { writeBytes(ByteArray(7)) }
        val store = ModelDeliveryStore(root)
        assertEquals(DownloadState.READY, store.download(model, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(bytes), false) }).state)
        Files.createSymbolicLink(java.io.File(root, "demo/nested").toPath(), outside.toPath())

        assertTrue(store.remove(model))
        assertFalse(Files.exists(java.io.File(root, "demo").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue("the file outside the models folder survives", precious.isFile)
    }

    private fun descriptor(bytes: ByteArray, revision: String = R1) = ModelDescriptor("demo", "test", "Demo", "Test", "Test", "", revision, listOf(ModelFile("model.bin", bytes.size.toLong(), hash(bytes), "https://huggingface.co/test/model/resolve/$revision/model.bin")))

    private fun twoHostDescriptor(bytes: ByteArray) = ModelDescriptor("demo", "test", "Demo", "Test", "Test", "", R1, listOf(
        ModelFile("model.bin", bytes.size.toLong(), hash(bytes), "https://models.enviouslabs.co/demo/$R1/model.bin", "https://huggingface.co/test/model/resolve/$R1/model.bin"),
    ))

    /** Our host refuses to open, Hugging Face serves, the file is admitted, and the log names the host (#168). */
    @Test fun theFallbackHostServesWhenOursCannotBeOpened() {
        val root = Files.createTempDirectory("fallback").toFile()
        val payload = "model payload".toByteArray()
        val opened = mutableListOf<String>()
        val served = mutableListOf<String>()
        val status = ModelDeliveryStore(root).download(twoHostDescriptor(payload), ModelTransport { url, _ ->
            opened += url
            if (url.startsWith("https://models.enviouslabs.co/")) throw java.io.IOException("model source returned HTTP 404")
            TransportResponse(ByteArrayInputStream(payload), false)
        }, onSource = { file, host -> served += "$file@$host" })
        assertEquals(DownloadState.READY, status.state)
        assertEquals(listOf("https://models.enviouslabs.co/demo/$R1/model.bin", "https://huggingface.co/test/model/resolve/$R1/model.bin"), opened)
        assertEquals(listOf("model.bin@huggingface.co"), served)
    }

    @Test fun ourHostIsTriedFirstAndTheFallbackIsNotTouchedWhenItServes() {
        val root = Files.createTempDirectory("primary").toFile()
        val payload = "model payload".toByteArray()
        val opened = mutableListOf<String>()
        val served = mutableListOf<String>()
        val status = ModelDeliveryStore(root).download(twoHostDescriptor(payload), ModelTransport { url, _ ->
            opened += url
            TransportResponse(ByteArrayInputStream(payload), false)
        }, onSource = { file, host -> served += "$file@$host" })
        assertEquals(DownloadState.READY, status.state)
        assertEquals(listOf("https://models.enviouslabs.co/demo/$R1/model.bin"), opened)
        assertEquals(listOf("model.bin@models.enviouslabs.co"), served)
    }

    @Test fun bothHostsRefusingFailsTheDownloadWithTheLastError() {
        val root = Files.createTempDirectory("both-fail").toFile()
        val payload = "model payload".toByteArray()
        val status = ModelDeliveryStore(root).download(twoHostDescriptor(payload), ModelTransport { url, _ -> throw java.io.IOException("model source returned HTTP 503 for $url") })
        assertEquals("both refusals collapse into the same interrupted state as one host did before", DownloadState.FAILED, status.state)
    }
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    // ---- #108: the previous revision keeps dictating while its update downloads

    /**
     * Product Outcome: after a revision bump, the files already on the phone are usable through their own pinned
     * descriptor, while the current revision is not "verified" (so the update is still offered).
     * REVERT: make `usableDescriptor` try only the current descriptor.
     */
    @Test fun thePreviousRevisionIsUsableWhileTheCurrentIsNot() {
        val root = Files.createTempDirectory("previous").toFile()
        try {
            val previous = descriptor(oldBytes, R1)
            assertEquals(DownloadState.READY, ModelDeliveryStore(root).download(previous, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(oldBytes), false) }).state)
            val current = descriptor(newBytes, R2).copy(previous = listOf(previous))
            val store = ModelDeliveryStore(root)
            assertFalse("the current revision is not installed", store.isVerified(current))
            assertTrue("so the update is offered", store.needsUpdate(current))
            assertEquals("the previous revision dictates", previous, store.usableDescriptor(current))
            assertEquals("with no previous listed, nothing is usable", null, store.usableDescriptor(descriptor(newBytes, R2)))
        } finally { root.deleteRecursively() }
    }

    /**
     * Verification is not relaxed for the previous revision: same-size corrupted bytes under its exact receipt are
     * refused. REVERT: skip the hash for a previous descriptor.
     */
    @Test fun aCorruptedPreviousRevisionIsNotUsable() {
        val root = Files.createTempDirectory("previous-corrupt").toFile()
        try {
            val previous = descriptor(oldBytes, R1)
            assertEquals(DownloadState.READY, ModelDeliveryStore(root).download(previous, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(oldBytes), false) }).state)
            java.io.File(root, "demo/model.bin").writeBytes(ByteArray(oldBytes.size) { 'x'.code.toByte() })
            assertEquals(null, ModelDeliveryStore(root).usableDescriptor(descriptor(newBytes, R2).copy(previous = listOf(previous))))
        } finally { root.deleteRecursively() }
    }

    // ---- #644: a screen's answer is immediate, and still refuses changed files

    /** REVERT: answer `installedDescriptor` under the transfer's lock; the screen then waits out the whole download. */
    @Test fun aScreenLearnsWhatIsInstalledWhileAModelDownloads() {
        val root = Files.createTempDirectory("screen-answer").toFile()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
        val previous = descriptor(oldBytes, R1)
        val current = descriptor(newBytes, R2).copy(previous = listOf(previous))
        fun blocked() = executor.submit<DownloadStatus> {
            ModelDeliveryStore(root).download(current, ModelTransport { _, _ ->
                entered.countDown(); check(release.await(30, java.util.concurrent.TimeUnit.SECONDS))
                TransportResponse(ByteArrayInputStream(newBytes), false)
            })
        }
        fun answer() = executor.submit<ModelDescriptor?> { ModelDeliveryStore(root).installedDescriptor(current) }.get(10, java.util.concurrent.TimeUnit.SECONDS)
        try {
            assertEquals("nothing installed yet", null, answer())
            assertEquals(DownloadState.READY, ModelDeliveryStore(root).download(previous, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(oldBytes), false) }).state)
            val update = blocked()
            assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("the installed revision, during its update", previous, answer())
            release.countDown()
            assertEquals(DownloadState.READY, update.get(10, java.util.concurrent.TimeUnit.SECONDS).state)
            assertEquals("the new revision, as soon as it is in place", current, answer())
        } finally { release.countDown(); executor.shutdownNow(); root.deleteRecursively() }
    }

    /** REVERT: remember an adoption as checked; only its sources were hashed, so a damaged copy would read as installed. */
    @Test fun anAdoptedCopyIsCheckedBeforeAScreenTrustsIt() {
        val root = Files.createTempDirectory("adopted-copy").toFile()
        val legacy = Files.createTempDirectory("legacy-copy").toFile()
        try {
            val model = descriptor(newBytes, R2)
            java.io.File(legacy, "model.bin").writeBytes(newBytes)
            val store = ModelDeliveryStore(root)
            val adopted = store.adoptExisting(model, legacy) { mutation ->
                java.io.File(root, ".demo.adopt/model.bin").writeBytes(ByteArray(newBytes.size) { 'x'.code.toByte() })
                mutation()
            }
            assertEquals(DownloadState.READY, adopted.state)
            assertEquals(null, store.installedDescriptor(model))
        } finally { root.deleteRecursively(); legacy.deleteRecursively() }
    }

    /** REVERT: trust a remembered check without comparing the installation stamp. */
    @Test fun aRememberedCheckEndsWhenTheFilesChange() {
        val root = Files.createTempDirectory("remembered").toFile()
        try {
            val model = descriptor(newBytes, R2)
            val store = ModelDeliveryStore(root)
            assertEquals(DownloadState.READY, store.download(model, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(newBytes), false) }).state)
            assertEquals(model, store.installedDescriptor(model))
            val file = java.io.File(root, "demo/model.bin")
            assertTrue(file.delete()); file.writeBytes(ByteArray(newBytes.size) { 'x'.code.toByte() })
            assertEquals("same size, different bytes", null, store.installedDescriptor(model))
            assertTrue(store.remove(model))
            assertEquals("removed", null, store.installedDescriptor(model))
        } finally { root.deleteRecursively() }
    }

    /** The current revision wins when both would verify: current first. */
    @Test fun theCurrentRevisionIsPreferred() {
        val root = Files.createTempDirectory("current-first").toFile()
        try {
            val current = descriptor(newBytes, R2).copy(previous = listOf(descriptor(oldBytes, R1)))
            assertEquals(DownloadState.READY, ModelDeliveryStore(root).download(current, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(newBytes), false) }).state)
            assertEquals(current, ModelDeliveryStore(root).usableDescriptor(current))
        } finally { root.deleteRecursively() }
    }

    // ---- #492: an admission a process death interrupted between its two renames

    private val oldBytes = "previous model".toByteArray()
    private val newBytes = "current model".toByteArray()

    /** A death after `final → .demo.old` and before `staging → final`: final absent, both other folders present. */
    private fun interruptedAdmission(stagingComplete: Boolean): Pair<java.io.File, ModelDescriptor> {
        val root = Files.createTempDirectory("interrupted").toFile()
        val previous = descriptor(oldBytes, R1)
        val current = descriptor(newBytes, R2)
        val store = ModelDeliveryStore(root)
        assertEquals(DownloadState.READY, store.download(previous, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(oldBytes), false) }).state)
        assertTrue(java.io.File(root, "demo").renameTo(java.io.File(root, ".demo.old")))
        val staging = java.io.File(root, ".demo.download")
        if (stagingComplete) {
            // A real admitted copy of the current model, moved into the staging name the way admission leaves it.
            val elsewhere = Files.createTempDirectory("current").toFile()
            assertEquals(DownloadState.READY, ModelDeliveryStore(elsewhere).download(current, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(newBytes), false) }).state)
            assertTrue(java.io.File(elsewhere, "demo").renameTo(staging))
            elsewhere.deleteRecursively()
        } else {
            staging.mkdirs(); java.io.File(staging, "model.bin.part").writeBytes(newBytes.copyOf(4))
        }
        assertFalse(java.io.File(root, "demo").exists())
        return root to current
    }

    /** Staging finished verifying before the death: the admission completes and `.old` goes. REVERT: drop the staging branch. */
    @Test fun aCompleteStagedModelIsAdmittedAfterTheDeath() {
        val (root, current) = interruptedAdmission(stagingComplete = true)
        try {
            assertTrue(ModelDeliveryStore(root).reconcile(current))
            assertTrue(ModelDeliveryStore(root).isVerified(current))
            assertEquals("current model", java.io.File(root, "demo/model.bin").readText())
            assertFalse(java.io.File(root, ".demo.old").exists())
        } finally { root.deleteRecursively() }
    }

    /** Staging was not complete: the previous model is put back, never deleted. REVERT: drop the `.old` restore. */
    @Test fun anIncompleteStagedModelPutsThePreviousOneBack() {
        val (root, current) = interruptedAdmission(stagingComplete = false)
        try {
            assertTrue(ModelDeliveryStore(root).reconcile(current))
            assertEquals("previous model", java.io.File(root, "demo/model.bin").readText())
            assertTrue("the restored previous model is still verifiable as itself", ModelDeliveryStore(root).isVerified(descriptor(oldBytes, R1)))
            assertFalse(java.io.File(root, ".demo.old").exists())
        } finally { root.deleteRecursively() }
    }

    /**
     * The defect itself: a download started in the interrupted state used to delete `.old` first. Now the previous
     * model is back in place before the transfer, and a transfer that fails leaves it there.
     * REVERT: remove the `reconcileLocked` call at the top of `download`.
     */
    @Test fun aDownloadAfterTheDeathNeverLosesThePreviousModel() {
        val (root, current) = interruptedAdmission(stagingComplete = false)
        try {
            val changing = mutableListOf<ModelDescriptor>()
            val status = ModelDeliveryStore(root) { changing += it }
                .download(current, ModelTransport { _, _ -> throw java.io.IOException("network gone") })
            assertEquals("restoring the old final folder must refresh consumers even when the download fails",
                listOf(current), changing)
            assertEquals(DownloadState.FAILED, status.state)
            assertEquals("previous model", java.io.File(root, "demo/model.bin").readText())
        } finally { root.deleteRecursively() }
    }

    /** A download that finds the admission already complete after reconciling fetches nothing. */
    @Test fun aDownloadAfterACompleteStagedModelFetchesNothing() {
        val (root, current) = interruptedAdmission(stagingComplete = true)
        try {
            val status = ModelDeliveryStore(root).download(current, ModelTransport { _, _ -> error("must not fetch") })
            assertEquals(DownloadState.READY, status.state)
            assertTrue(ModelDeliveryStore(root).isVerified(current))
        } finally { root.deleteRecursively() }
    }

    /**
     * Codex round 1 (P1): a final that exists but does not verify is not a finished admission, so a working `.old`
     * beside it must survive. REVERT: delete `.old` whenever final exists.
     */
    @Test fun aBrokenFinalNeverCostsTheWorkingOld() {
        val (root, current) = interruptedAdmission(stagingComplete = false)
        try {
            val final = java.io.File(root, "demo"); final.mkdirs(); java.io.File(final, "model.bin").writeText("garbage")
            assertFalse(ModelDeliveryStore(root).reconcile(current))
            assertEquals("previous model", java.io.File(root, ".demo.old/model.bin").readText())
        } finally { root.deleteRecursively() }
    }

    /** A dangling link at final does not block a complete staged model; the link makes way. REVERT: follow links. */
    @Test fun aDanglingLinkAtFinalMakesWayForTheVerifiedStagedModel() {
        val (root, current) = interruptedAdmission(stagingComplete = true)
        try {
            Files.createSymbolicLink(java.io.File(root, "demo").toPath(), java.io.File(root, "nowhere").toPath())
            assertTrue(ModelDeliveryStore(root).reconcile(current))
            assertTrue(ModelDeliveryStore(root).isVerified(current))
            assertFalse(Files.isSymbolicLink(java.io.File(root, "demo").toPath()))
        } finally { root.deleteRecursively() }
    }

    /**
     * Codex round 2: a staged copy whose receipt is a link into `.old` must not verify, or `.old` and the receipt it
     * lends would both be deleted. REVERT: drop the receipt link check in `verifies`.
     */
    @Test fun aLinkedReceiptNeverVerifiesOrCostsTheOld() {
        val (root, current) = interruptedAdmission(stagingComplete = true)
        try {
            val staging = java.io.File(root, ".demo.download")
            val oldReceipt = java.io.File(root, ".demo.old/.verified-receipt")
            // The old folder lends the CURRENT receipt text, so only the link check can refuse it.
            oldReceipt.writeText(java.io.File(staging, ".verified-receipt").readText())
            assertTrue(java.io.File(staging, ".verified-receipt").delete())
            Files.createSymbolicLink(java.io.File(staging, ".verified-receipt").toPath(), oldReceipt.toPath())
            ModelDeliveryStore(root).reconcile(current)
            // Refused, so the staged copy does not complete the admission and the previous model is put back.
            assertEquals("the previous model survives, put back at final", "previous model", java.io.File(root, "demo/model.bin").readText())
            assertFalse("the linked copy was not admitted as current", ModelDeliveryStore(root).isVerified(current))
        } finally { root.deleteRecursively() }
    }

    /** Admission finished but its `.old` delete was lost: only the leftover goes; nothing else is touched. */
    @Test fun aLeftoverOldBesideAFinalModelIsRemoved() {
        val root = Files.createTempDirectory("leftover").toFile()
        try {
            val model = descriptor(newBytes, R2)
            assertEquals(DownloadState.READY, ModelDeliveryStore(root).download(model, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(newBytes), false) }).state)
            java.io.File(root, ".demo.old").mkdirs()
            assertTrue(ModelDeliveryStore(root).reconcile(model))
            assertFalse(java.io.File(root, ".demo.old").exists())
            assertTrue(ModelDeliveryStore(root).isVerified(model))
            assertFalse("nothing to do the second time", ModelDeliveryStore(root).reconcile(model))
        } finally { root.deleteRecursively() }
    }

    @Test fun multiShardProgressReportsCumulativeVerifiedBytesAcrossPauseFailureAndIntegrityMismatch() {
        val shard1 = "shard-one-bytes".toByteArray()
        val shard2 = "shard-two-payload".toByteArray()
        val rev = "eg1-test-1.0"
        val model = ModelDescriptor(
            id = "demo-shards",
            engineId = "test",
            displayName = "Demo Shards",
            creator = "Test",
            license = "Test",
            notice = "",
            pinnedRevision = rev,
            files = listOf(
                ModelFile("part1.gguf", shard1.size.toLong(), hash(shard1), "https://models.enviouslabs.co/eg1/$rev/part1.gguf"),
                ModelFile("part2.gguf", shard2.size.toLong(), hash(shard2), "https://models.enviouslabs.co/eg1/$rev/part2.gguf"),
            ),
        )
        val total = (shard1.size + shard2.size).toLong()
        val root = Files.createTempDirectory("multi-shard-progress").toFile()
        try {
            val store = ModelDeliveryStore(root)
            // Mid-shard-2 I/O failure keeps shard 1 verified bytes plus partial shard 2 bytes.
            val failEvents = mutableListOf<DownloadStatus>()
            val failed = store.download(
                model,
                ModelTransport { url, _ ->
                    if (url.endsWith("part1.gguf")) {
                        TransportResponse(ByteArrayInputStream(shard1), false)
                    } else {
                        TransportResponse(
                            object : java.io.InputStream() {
                                private var sent = 0
                                override fun read(): Int = if (sent < 5) {
                                    shard2[sent++].toInt() and 0xff
                                } else {
                                    throw java.io.IOException("dropped on shard 2")
                                }
                            },
                            false,
                        )
                    }
                },
                onProgress = { failEvents += it },
            )
            assertEquals(DownloadState.FAILED, failed.state)
            assertEquals(shard1.size.toLong() + 5L, failed.bytes)
            assertEquals(total, failed.total)
            assertEquals(shard1.size.toLong() + 5L, store.stagedBytes(model))
            assertTrue(failEvents.all { it.total == total })

            // Resuming after shard 2 hash mismatch emits cumulative verified shard1 + offset bytes, never doubled.
            val corruptShard2 = shard2.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 0x01).toByte() }
            val mismatchEvents = mutableListOf<DownloadStatus>()
            val repaired = store.download(
                model,
                ModelTransport { url, offset ->
                    assertTrue("must not re-fetch already verified shard 1", url.endsWith("part2.gguf"))
                    TransportResponse(ByteArrayInputStream(corruptShard2.copyOfRange(offset.toInt(), corruptShard2.size)), offset > 0)
                },
                onProgress = { mismatchEvents += it },
            )
            assertEquals(DownloadState.REPAIR_NEEDED, repaired.state)
            assertEquals(total, repaired.bytes)
            assertEquals(total, repaired.total)
            assertEquals(total, mismatchEvents.last { it.state == DownloadState.VERIFYING }.bytes)

            // Fresh clean download finishes READY at exact totalBytes without double counting.
            val readyEvents = mutableListOf<DownloadStatus>()
            val ready = store.download(
                model,
                ModelTransport { url, _ ->
                    TransportResponse(ByteArrayInputStream(if (url.endsWith("part1.gguf")) shard1 else shard2), false)
                },
                onProgress = { readyEvents += it },
            )
            assertEquals(DownloadState.READY, ready.state)
            assertEquals(total, ready.bytes)
            assertEquals(total, ready.total)
            assertTrue(readyEvents.all { it.total == total && it.bytes <= total })
        } finally {
            root.deleteRecursively()
        }
    }

    // ---- F5: deferred swap admission retries do not re-hash unchanged staging, yet still reject tampering

    /**
     * Product Outcome (F5): when a verified staged model waits across multiple deferred swap attempts,
     * `admitVerifiedStaging` reuses the per-store verified stamp without re-hashing the files, and still
     * rejects a tampered staging file if it changes on disk.
     * REVERT: drop `matchesVerifiedStaging` / `directoryStamp` or bypass `verifies` on mismatch.
     */
    @Test fun deferredStagingAdmissionDoesNotRehashUnchangedFilesAndStillRejectsTampering() {
        val payload = ByteArray(128 * 1024) { (it % 251).toByte() }
        val model = descriptor(payload, R2)
        val root = Files.createTempDirectory("f5-no-rehash").toFile()
        try {
            var hashes = 0
            val store = ModelDeliveryStore(root, onFileHashed = { hashes++ })
            val staged = store.download(
                model,
                ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(payload), false) },
                admission = { null },
            )
            assertEquals(DownloadState.STAGED, staged.state)
            assertEquals("initial download hashes the file once", 1, hashes)

            // Three deferred retries while swap is unavailable must NOT re-hash the staged file.
            repeat(3) {
                assertEquals(DownloadState.STAGED, store.admitVerifiedStaging(model, admission = { null }).state)
            }
            assertEquals("deferred retries must not re-hash unchanged staging", 1, hashes)

            // Final retry succeeds and promotes without re-hashing.
            assertEquals(DownloadState.READY, store.admitVerifiedStaging(model, admission = { it() }).state)
            assertEquals("promotion after verified staging must not re-hash", 1, hashes)
            assertTrue(ModelDeliveryStore(root).isVerified(model))

            // Tampered staging file (replaced with different bytes of the same length) invalidates the stamp and is refused.
            val tamperRoot = Files.createTempDirectory("f5-tamper").toFile()
            try {
                var tamperHashes = 0
                val tamperStore = ModelDeliveryStore(tamperRoot, onFileHashed = { tamperHashes++ })
                assertEquals(
                    DownloadState.STAGED,
                    tamperStore.download(model, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(payload), false) }, admission = { null }).state,
                )
                assertEquals(1, tamperHashes)
                val stagedFile = java.io.File(tamperRoot, ".demo.download/model.bin")
                assertTrue(stagedFile.delete())
                stagedFile.writeBytes(ByteArray(payload.size) { 0x5A })
                val rejected = tamperStore.admitVerifiedStaging(model, admission = { it() })
                assertEquals(DownloadState.FAILED, rejected.state)
                assertEquals(DeliveryFailureReason.STAGING_FAILED, rejected.reason)
                assertEquals("tampered staging triggers re-verification before refusal", 2, tamperHashes)
                assertFalse(java.io.File(tamperRoot, "demo").exists())
            } finally {
                tamperRoot.deleteRecursively()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * Product Outcome (F5): `admitVerifiedStaging` honors user Pause/Cancel without entering the swap gate,
     * and does NOT convert WorkManager `isStopped` into `CANCELLED` so WorkManager retries cleanly.
     * REVERT: map `isStopped` to `CANCELLED` or omit the Pause/Cancel check before `admitStaged`.
     */
    @Test fun admitVerifiedStagingHonorsPauseCancelWithoutFailingOnWorkManagerStop() {
        val payload = "staged payload".toByteArray()
        val model = descriptor(payload, R2)
        val root = Files.createTempDirectory("f5-controls").toFile()
        try {
            val store = ModelDeliveryStore(root)
            assertEquals(
                DownloadState.STAGED,
                store.download(model, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(payload), false) }, admission = { null }).state,
            )
            var swapEntered = 0
            val paused = store.admitVerifiedStaging(
                model,
                control = object : DownloadControl { override fun isPaused() = true },
                admission = { swapEntered++; it() },
            )
            assertEquals(DownloadState.PAUSED, paused.state)
            assertEquals("paused staging must not enter swap", 0, swapEntered)

            val cancelled = store.admitVerifiedStaging(
                model,
                control = object : DownloadControl { override fun isCancelled() = true },
                admission = { swapEntered++; it() },
            )
            assertEquals(DownloadState.CANCELLED, cancelled.state)
            assertEquals("cancelled staging must not enter swap", 0, swapEntered)

            // WorkManager `isStopped` returns STAGED without entering swap, never CANCELLED.
            val stopped = store.admitVerifiedStaging(
                model,
                control = object : DownloadControl { override fun isStopped() = true },
                admission = { swapEntered++; it() },
            )
            assertEquals(DownloadState.STAGED, stopped.state)
            assertEquals("stopped staging must not enter swap", 0, swapEntered)
            assertFalse(store.finalDirectory(model).exists())
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * Product Outcome (F5 / Code Review R1 P2): after a user pauses or cancels a `STAGED` download (or adoption),
     * cold-start `reconcile` must NOT silently promote staging into final until control state returns to `ACTIVE`,
     * while still rolling back `.old` if final is missing.
     * REVERT: remove the `ModelDeliveryControlState.ACTIVE` guard in `reconcileLocked`.
     */
    @Test fun startupReconcileDoesNotPromotePausedOrCancelledStagingWhilePreservingOldRollback() {
        val payload = "staged model bytes".toByteArray()
        val model = descriptor(payload, R2)
        for (blockedState in listOf(ModelDeliveryControlState.PAUSED, ModelDeliveryControlState.CANCELLED)) {
            val root = Files.createTempDirectory("f5-reconcile-${blockedState.name.lowercase()}").toFile()
            try {
                val store = ModelDeliveryStore(root)
                assertEquals(
                    DownloadState.STAGED,
                    store.download(model, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(payload), false) }, admission = { null }).state,
                )
                ModelDeliveryControlStore(root).write(model, blockedState)

                val coldStart = ModelDeliveryStore(root)
                assertFalse("cold-start reconcile must not promote a $blockedState staging download", coldStart.reconcile(model))
                assertFalse(coldStart.finalDirectory(model).exists())
                assertTrue("verified staging stays intact for a later Resume", coldStart.hasVerifiedDownload(model))

                // If an interrupted `.old` exists while paused, rollback still restores `.old` without promoting staging.
                val oldDir = java.io.File(root, ".demo.old").apply {
                    mkdirs()
                    java.io.File(this, "model.bin").writeBytes(oldBytes)
                }
                assertTrue("rollback of .old still runs when final is absent", coldStart.reconcile(model))
                assertFalse(oldDir.exists())
                assertEquals("previous model", java.io.File(root, "demo/model.bin").readText())
                assertFalse("paused new revision was not promoted", coldStart.isVerified(model))
                assertTrue(java.io.File(root, "demo/model.bin").delete())
                assertTrue(java.io.File(root, "demo").delete())

                // Once the user resumes (clearing control state back to ACTIVE), reconcile promotes cleanly.
                ModelDeliveryControlStore(root).clear(model)
                assertTrue(coldStart.reconcile(model))
                assertTrue(coldStart.isVerified(model))
            } finally {
                root.deleteRecursively()
            }
        }
    }

    // ---- F6: quarantine folders are bounded across failures and deleted on promotion or preflight reclaim

    /**
     * Product Outcome (F6): a failed update quarantines at most one folder across repeated failures, leaves
     * the previous installed revision untouched, and a subsequent successful update deletes all `.quarantine-*`
     * folders for that model (without touching another model's quarantine).
     * REVERT: remove `cleanupQuarantines` from `admitStaged` or `quarantine`.
     */
    @Test fun failedUpdateQuarantinesAreBoundedAndCleanedUpAfterSuccessfulUpdate() {
        val v1Bytes = "installed v1 model".toByteArray()
        val v2Bytes = "updated v2 model!!".toByteArray()
        val v1 = descriptor(v1Bytes, R1)
        val v2 = descriptor(v2Bytes, R2).copy(previous = listOf(v1))
        val root = Files.createTempDirectory("f6-quarantine-cleanup").toFile()
        try {
            val store = ModelDeliveryStore(root)
            assertEquals(
                DownloadState.READY,
                store.download(v1, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(v1Bytes), false) }).state,
            )
            // Unrelated model quarantine must remain untouched.
            val otherQuarantine = java.io.File(root, ".demo-shards.download.quarantine-100").apply {
                mkdirs()
                java.io.File(this, "keep.bin").writeText("other")
            }

            // Two consecutive corrupted update attempts must keep at most ONE quarantine folder for `demo`.
            var tick = 1000L
            repeat(2) {
                tick += 10L
                val failed = store.download(
                    v2,
                    ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream("bad bytes of wrong".toByteArray()), false) },
                    now = { tick },
                )
                assertEquals(DownloadState.REPAIR_NEEDED, failed.state)
                assertEquals(DeliveryFailureReason.INTEGRITY_MISMATCH, failed.reason)
                val demoQuarantines = root.listFiles()!!.filter { it.name.startsWith(".demo.download.quarantine-") }
                assertEquals("repeated failures must leave at most one quarantine", 1, demoQuarantines.size)
            }
            assertEquals("installed v1 model", java.io.File(root, "demo/model.bin").readText())

            // Succeeding update promotes v2 and deletes all `.demo.download.quarantine-*` folders.
            val updated = store.download(v2, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(v2Bytes), false) })
            assertEquals(DownloadState.READY, updated.state)
            assertTrue(
                "all quarantines for demo must be removed after promotion",
                root.listFiles()!!.none { it.name.startsWith(".demo.download.quarantine-") },
            )
            assertTrue("another model's quarantine must not be deleted", otherQuarantine.isDirectory)
            assertTrue(store.isVerified(v2))
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * Product Outcome (F6): `reclaimQuarantines` frees `.quarantine-*` folders without following symlinks and
     * without touching the installed model or resumable staging partials.
     * REVERT: remove `reclaimQuarantines` or touch staging/final inside it.
     */
    @Test fun reclaimQuarantinesFreesOnlyQuarantinesWithoutFollowingSymlinksOrTouchingStaging() {
        val v1Bytes = "installed v1 model".toByteArray()
        val v1 = descriptor(v1Bytes, R1)
        val v2 = descriptor("updated v2 model!!".toByteArray(), R2).copy(previous = listOf(v1))
        val root = Files.createTempDirectory("f6-reclaim").toFile()
        val outside = Files.createTempDirectory("f6-outside").toFile()
        try {
            val precious = java.io.File(outside, "precious.txt").apply { writeText("keep") }
            val store = ModelDeliveryStore(root)
            assertEquals(
                DownloadState.READY,
                store.download(v1, ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(v1Bytes), false) }).state,
            )
            val qDir = java.io.File(root, ".demo.download.quarantine-555").apply {
                mkdirs()
                java.io.File(this, "corrupt.bin").writeBytes(ByteArray(2048))
                Files.createSymbolicLink(java.io.File(this, "escape").toPath(), outside.toPath())
            }
            val partial = java.io.File(root, ".demo.download/model.bin.part").apply {
                parentFile!!.mkdirs()
                writeBytes("upda".toByteArray())
            }
            java.io.File(root, ".demo.download/.staging-revision").writeText(R2)

            assertTrue(store.reclaimQuarantines(v2))
            assertFalse(Files.exists(qDir.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
            assertTrue("symlink target outside models root must survive", precious.isFile)
            assertEquals("installed model survives reclaim", "installed v1 model", java.io.File(root, "demo/model.bin").readText())
            assertEquals("resumable partial survives reclaim", 4L, partial.length())
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    // ---- F10: streaming byte cap stops oversized streams before writing past expectedBytes

    /**
     * Product Outcome (F10): an oversized server stream is aborted inside the read loop within one 64 KiB
     * buffer, never writes more than `expectedBytes` to `.part`, closes the transport stream, and quarantines
     * staging as `REPAIR_NEEDED` / `INTEGRITY_MISMATCH`.
     * REVERT: remove the `count > entry.expectedBytes - offset` guard in `ModelDeliveryStore.download`.
     */
    @Test fun oversizedStreamAbortsWithinOneBufferWithoutWritingPastExpectedBytes() {
        val expected = ByteArray(100_000) { (it % 199).toByte() }
        val model = descriptor(expected, R1)
        val root = Files.createTempDirectory("f10-oversized").toFile()
        try {
            var bytesReadFromStream = 0L
            var streamClosed = false
            val totalOversizedBytes = expected.size.toLong() + 10_000_000L
            val store = ModelDeliveryStore(root)
            val status = store.download(
                model,
                ModelTransport { _, _ ->
                    TransportResponse(
                        object : java.io.InputStream() {
                            private var remaining = totalOversizedBytes
                            override fun read(): Int = if (remaining <= 0L) -1 else {
                                remaining--; bytesReadFromStream++; 0x42
                            }
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                if (remaining <= 0L) return -1
                                val chunk = minOf(len.toLong(), remaining).toInt()
                                java.util.Arrays.fill(b, off, off + chunk, 0x42.toByte())
                                remaining -= chunk
                                bytesReadFromStream += chunk
                                return chunk
                            }
                            override fun close() {
                                streamClosed = true
                                super.close()
                            }
                        },
                        resumed = false,
                    )
                },
            )
            assertEquals(DownloadState.REPAIR_NEEDED, status.state)
            assertEquals(DeliveryFailureReason.INTEGRITY_MISMATCH, status.reason)
            assertTrue("stream must be closed before quarantine", streamClosed)
            assertTrue(
                "must stop reading within one 64 KiB buffer past expectedBytes (read $bytesReadFromStream)",
                bytesReadFromStream <= expected.size.toLong() + 64L * 1024L,
            )
            val quarantined = root.listFiles()!!.single { it.name.startsWith(".demo.download.quarantine-") }
            val part = java.io.File(quarantined, "model.bin.part")
            assertTrue("bytes written to disk must never exceed expectedBytes (${part.length()})", part.length() <= expected.size.toLong())
            assertFalse(java.io.File(root, "demo").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * Product Outcome (F10): a resumed stream that sends even 1 byte beyond `expectedBytes` (at the exact boundary)
     * is rejected as `INTEGRITY_MISMATCH` without writing the extra byte.
     * REVERT: use `>=` or drop the streaming cap on resumed offsets.
     */
    @Test fun resumedStreamSendingOneExtraByteIsQuarantinedWithoutWritingExtraByte() {
        val expected = "exact-16-byte-ok".toByteArray()
        val model = descriptor(expected, R1)
        val root = Files.createTempDirectory("f10-resumed-plus-one").toFile()
        try {
            val staging = java.io.File(root, ".demo.download").apply { mkdirs() }
            java.io.File(staging, ".staging-revision").writeText(R1)
            java.io.File(staging, "model.bin.part").writeBytes(expected.copyOf(10))
            // Remaining 6 expected bytes + 1 extra byte sent across two reads so byte 17 arrives at offset == expectedBytes.
            val store = ModelDeliveryStore(root)
            val status = store.download(
                model,
                ModelTransport { _, offset ->
                    assertEquals(10L, offset)
                    TransportResponse(
                        object : java.io.InputStream() {
                            private var step = 0
                            override fun read(): Int = -1
                            override fun read(b: ByteArray, off: Int, len: Int): Int = when (step++) {
                                0 -> {
                                    expected.copyInto(b, off, 10, 16)
                                    6
                                }
                                1 -> {
                                    b[off] = '!'.code.toByte()
                                    1
                                }
                                else -> -1
                            }
                        },
                        resumed = true,
                    )
                },
            )
            assertEquals(DownloadState.REPAIR_NEEDED, status.state)
            assertEquals(DeliveryFailureReason.INTEGRITY_MISMATCH, status.reason)
            val quarantined = root.listFiles()!!.single { it.name.startsWith(".demo.download.quarantine-") }
            assertEquals(expected.size.toLong(), java.io.File(quarantined, "model.bin.part").length())
            assertFalse(store.isVerified(model))
        } finally {
            root.deleteRecursively()
        }
    }

    // ---- F-09: mid-transfer ENOSPC (DISK_FULL) cleans up .part files; adoption scratch reclaim is symlink-safe

    /**
     * Product Outcome (F-09): mid-transfer `ENOSPC` (`DeliveryFailureReason.DISK_FULL`) deletes `.part` files
     * (and deletes the staging directory when `verifiedBytes == 0L`), preserves already-verified shard 1 on
     * multi-file models while deleting shard 2's `.part`, never follows symlinks, and leaves `TRANSPORT`
     * interruptions keeping `.part` intact for HTTP Range resume.
     * REVERT: remove `cleanupPartialsOnDiskFull` from `ModelDeliveryStore.download`'s `catch (e: IOException)`.
     */
    @Test fun diskFullDeletesPartialFilesWhileTransportInterruptionPreservesPartForResume() {
        // Case 1: Single-file model hits ENOSPC after writing partial bytes -> .part and empty staging are deleted.
        val singlePayload = ByteArray(100_000) { (it % 173).toByte() }
        val singleModel = descriptor(singlePayload, R1)
        val singleRoot = Files.createTempDirectory("f9-disk-full-single").toFile()
        try {
            val store = ModelDeliveryStore(singleRoot)
            val failed = store.download(
                singleModel,
                ModelTransport { _, _ ->
                    TransportResponse(
                        object : java.io.InputStream() {
                            private var sent = false
                            override fun read(): Int = throw java.io.IOException("write failed: ENOSPC (No space left on device)")
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                if (sent) throw java.io.IOException("write failed: ENOSPC (No space left on device)")
                                sent = true
                                singlePayload.copyInto(b, off, 0, 16_384)
                                return 16_384
                            }
                        },
                        false,
                    )
                },
            )
            assertEquals(DownloadState.FAILED, failed.state)
            assertEquals(DeliveryFailureReason.DISK_FULL, failed.reason)
            assertEquals("not enough storage", failed.message)
            assertEquals(0L, failed.bytes)
            assertEquals(0L, store.stagedBytes(singleModel))
            assertFalse("single-file staging folder must be removed on DISK_FULL", java.io.File(singleRoot, ".demo.download").exists())
        } finally {
            singleRoot.deleteRecursively()
        }

        // Case 2: Multi-file model completes shard 1, then hits ENOSPC on shard 2 -> shard 2 .part is deleted while verified shard 1 survives.
        val shard1 = "verified-shard-one".toByteArray()
        val shard2 = "second-shard-payload-bytes".toByteArray()
        val multiModel = descriptor(shard1, R1).copy(
            files = listOf(
                ModelFile("shard1.bin", shard1.size.toLong(), hash(shard1), "https://huggingface.co/test/model/resolve/$R1/shard1.bin"),
                ModelFile("shard2.bin", shard2.size.toLong(), hash(shard2), "https://huggingface.co/test/model/resolve/$R1/shard2.bin"),
            ),
        )
        val multiRoot = Files.createTempDirectory("f9-disk-full-multi").toFile()
        val outside = Files.createTempDirectory("f9-disk-full-outside").toFile()
        try {
            val precious = java.io.File(outside, "precious.dat").apply { writeText("keep") }
            val store = ModelDeliveryStore(multiRoot)
            val failed = store.download(
                multiModel,
                ModelTransport { url, _ ->
                    if (url.endsWith("shard1.bin")) {
                        TransportResponse(ByteArrayInputStream(shard1), false)
                    } else {
                        TransportResponse(
                            object : java.io.InputStream() {
                                private var sent = false
                                override fun read(): Int = throw java.io.IOException("write failed: ENOSPC (No space left on device)")
                                override fun read(b: ByteArray, off: Int, len: Int): Int {
                                    if (sent) throw java.io.IOException("write failed: ENOSPC (No space left on device)")
                                    sent = true
                                    shard2.copyInto(b, off, 0, 8)
                                    return 8
                                }
                            },
                            false,
                        )
                    }
                },
            )
            assertEquals(DownloadState.FAILED, failed.state)
            assertEquals(DeliveryFailureReason.DISK_FULL, failed.reason)
            assertEquals(shard1.size.toLong(), failed.bytes)
            assertEquals(shard1.size.toLong(), store.stagedBytes(multiModel))
            assertTrue("verified shard 1 must survive shard 2 ENOSPC", java.io.File(multiRoot, ".demo.download/shard1.bin").isFile)
            assertFalse("shard 2 .part must be deleted on ENOSPC", java.io.File(multiRoot, ".demo.download/shard2.bin.part").exists())

            // Case 3: TRANSPORT interruption on shard 2 MUST keep .part intact for HTTP Range resume.
            val transportFailed = store.download(
                multiModel,
                ModelTransport { url, _ ->
                    assertTrue(url.endsWith("shard2.bin"))
                    TransportResponse(
                        object : java.io.InputStream() {
                            private var sent = false
                            override fun read(): Int = throw java.io.IOException("Connection reset")
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                if (sent) throw java.io.IOException("Connection reset")
                                sent = true
                                shard2.copyInto(b, off, 0, 8)
                                return 8
                            }
                        },
                        false,
                    )
                },
            )
            assertEquals(DownloadState.FAILED, transportFailed.state)
            assertEquals(DeliveryFailureReason.TRANSPORT, transportFailed.reason)
            assertEquals(8L, java.io.File(multiRoot, ".demo.download/shard2.bin.part").length())

            // Case 4: reclaimAdoptionStaging deletes .adopt without following symlinks.
            val adoptDir = java.io.File(multiRoot, ".demo.adopt").apply {
                mkdirs()
                java.io.File(this, "copy.bin").writeBytes(ByteArray(32))
                Files.createSymbolicLink(java.io.File(this, "escape").toPath(), outside.toPath())
            }
            assertTrue(store.reclaimAdoptionStaging(multiModel))
            assertFalse(Files.exists(adoptDir.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
            assertTrue("symlink target outside models root must survive reclaimAdoptionStaging", precious.isFile)
        } finally {
            multiRoot.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    /**
     * Product Outcome (F-06 / Code Review R1 P2): after a download completes into `STAGED` (removing
     * `.staging-revision` and writing `.verified-receipt`), `stagedBytes` reports the full expected byte count
     * rather than `0L` so pausing a staged download shows `"667.8 MB of 667.8 MB"` instead of `"0 KB of 667.8 MB"`.
     * REVERT: remove the `directoryStamp(staging, model) != null` check in `ModelDeliveryStore.stagedBytes`.
     */
    @Test fun stagedBytesReportsFullExpectedBytesForVerifiedStagedDownloadAfterRevisionStampRemoval() {
        val payload = ByteArray(64 * 1024) { (it % 239).toByte() }
        val model = descriptor(payload, R2)
        val root = Files.createTempDirectory("f6-staged-bytes").toFile()
        try {
            val store = ModelDeliveryStore(root)
            val staged = store.download(
                model,
                ModelTransport { _, _ -> TransportResponse(ByteArrayInputStream(payload), false) },
                admission = { null },
            )
            assertEquals(DownloadState.STAGED, staged.state)
            assertFalse("STAGED removes .staging-revision", java.io.File(root, ".demo.download/.staging-revision").exists())
            assertTrue("STAGED writes .verified-receipt", java.io.File(root, ".demo.download/.verified-receipt").isFile)
            assertEquals(
                "pausing a STAGED download must report full staged bytes, not 0",
                payload.size.toLong(),
                store.stagedBytes(model),
            )
            // Corrupting the receipt drops stagedBytes back to 0L (never trusts a mismatched staged receipt).
            java.io.File(root, ".demo.download/.verified-receipt").writeText("wrong-revision")
            assertEquals(0L, store.stagedBytes(model))
        } finally {
            root.deleteRecursively()
        }
    }
}

/** Pinned revisions in the shape the manifest requires (#284): full 40-character commit hashes. */
private const val R1 = "1111111111111111111111111111111111111111"
private const val R2 = "2222222222222222222222222222222222222222"
