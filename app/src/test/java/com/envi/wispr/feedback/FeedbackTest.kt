package com.envi.wispr.feedback

import com.envi.wispr.telemetry.Telemetry
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.regex.Pattern

/** Product Outcome: invalid or unsaved feedback never disappears, and resending a crash-restored draft cannot duplicate admission. */
class FeedbackStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private fun record(message: String = "Android feedback marker") = FeedbackRecord(UUID.randomUUID().toString().replace("-", ""), 1000, message, null, null, null, context())
    private fun store(file: File = File(temp.root, "feedback.json")) = FeedbackStore(file)
    @Test fun draftSurvivesRestart() {
        val draft = FeedbackDraft(1, "My last word was lost.\nPlease take a look.", "")
        store().saveDraft(draft)
        assertEquals(draft, store().read().draft)
    }
    @Test fun admissionAtomicallyClearsOnlySubmittedDraftAndKeepsIdAfterDelivery() {
        val draft = FeedbackDraft(1, "My message", "reply@example.invalid")
        val report = record(draft.message)
        store().saveDraft(draft)
        assertEquals(FeedbackStore.Admission.SAVED, store().admit(draft, report))
        val restarted = store().read()
        assertEquals("", restarted.draft.message)
        assertEquals(report.id, restarted.admittedId)
        assertEquals(report, restarted.records.single())
        store().settle(report.id, FeedbackReply(FeedbackReply.Kind.ACCEPTED), "launch")
        assertEquals(FeedbackStore.Admission.ALREADY_SAVED, store().admit(draft, record()))
        assertTrue(store().read().records.isEmpty())
        assertEquals(report.id, store().read().admittedId)
    }
    @Test fun admissionPreservesNewerEditsAndLateWritesCannotResurrectSentText() {
        val submitted = FeedbackDraft(1, "first", "")
        val newer = FeedbackDraft(2, "second", "")
        store().saveDraft(submitted); store().saveDraft(newer)
        store().admit(submitted, record("first"))
        store().saveDraft(submitted)
        assertEquals(newer, store().read().draft)
    }
    @Test fun oldRevisionAfterTwoAdmissionsAndRestartCannotCreateThirdReport() {
        val first = FeedbackDraft(1, "first", "")
        val second = FeedbackDraft(2, "second", "")
        val a = record("first"); val b = record("second")
        store().admit(first, a)
        store().settle(a.id, FeedbackReply(FeedbackReply.Kind.ACCEPTED), "launch")
        store().admit(second, b)
        assertEquals(FeedbackStore.Admission.STALE, store().admit(first, record("first")))
        assertEquals(listOf(b), store().read().records)
    }
    @Test fun draftWritesOutOfOrderKeepLatest() {
        store().saveDraft(FeedbackDraft(3, "latest", ""))
        store().saveDraft(FeedbackDraft(2, "old", ""))
        assertEquals("latest", store().read().draft.message)
    }
    @Test fun fullQueueRetainsDraft() {
        val store = store()
        repeat(FeedbackStore.MAX_REPORTS) { store.admit(FeedbackDraft(it.toLong(), "queued", ""), record()) }
        val draft = FeedbackDraft(100, "keep me", "")
        store.saveDraft(draft)
        assertEquals(FeedbackStore.Admission.FULL, store.admit(draft, record()))
        assertEquals(draft, store.read().draft)
    }
    @Test fun failedCommitDoesNotClearDraftOrConfirmAdmission() {
        val file = File(temp.root, "state.json")
        val store = store(file)
        val draft = FeedbackDraft(1, "keep me", "")
        store.saveDraft(draft)
        val failing = FeedbackStore(file) { _, _ -> throw IOException("Fixture refuses commit") }
        assertThrows(IOException::class.java) { failing.admit(draft, record()) }
        assertEquals(draft, store.read().draft)
        assertTrue(store.read().records.isEmpty())
    }
    @Test fun corruptStateIsQuarantinedPreservingBytesAndUnblockingAdmission() {
        val cases = listOf(
            "malformed.json" to "{broken",
            "wrong-schema.json" to """{"schema":99}""",
            "wrong-type.json" to """{"schema":"bad"}""",
            "oversized.json" to "x".repeat(FeedbackStore.MAX_BYTES + 1),
        )
        for ((name, raw) in cases) {
            val file = File(temp.root, name).apply { writeText(raw) }
            val quarantined = File(temp.root, name + FeedbackStore.CORRUPT_SUFFIX)
            val recovered = store(file).read()
            assertEquals("clean document returned for $name", FeedbackDocument(), recovered)
            assertFalse("corrupt source file moved aside for $name", file.exists())
            assertTrue("quarantined copy exists for $name", quarantined.exists())
            assertEquals("original corrupt bytes preserved for $name", raw, quarantined.readText())

            val report = record("after quarantine $name")
            assertEquals(FeedbackStore.Admission.SAVED, store(file).admit(FeedbackDraft(1, report.message, ""), report))
            assertEquals(listOf(report), store(file).read().records)
            assertEquals("subsequent writes leave quarantine intact for $name", raw, quarantined.readText())
        }
    }
    @Test fun corruptStateIsPreservedWhenQuarantineFails() {
        val file = File(temp.root, "state.json").apply { writeText("not-json") }
        // A non-empty directory at state.json.corrupt blocks Files.move(..., REPLACE_EXISTING).
        val blocker = File(temp.root, "state.json" + FeedbackStore.CORRUPT_SUFFIX).apply { mkdir() }
        File(blocker, "occupant").writeText("keep")
        assertThrows(Exception::class.java) { store(file).admit(FeedbackDraft(1, "keep", ""), record()) }
        assertEquals("not-json", file.readText())
    }
    @Test fun ioFailureDoesNotQuarantineStateFile() {
        val dirAsFile = File(temp.root, "unreadable.json").apply { mkdir() }
        assertThrows(IOException::class.java) { store(dirAsFile).read() }
        assertTrue("directory was not quarantined on IOException", dirAsFile.isDirectory)
        assertFalse(File(temp.root, "unreadable.json" + FeedbackStore.CORRUPT_SUFFIX).exists())
    }
    @Test fun successfulResponseRemovesOwnRecordAndCommitsGlobalHoldTogether() {
        val a = record(); val b = record()
        store().admit(FeedbackDraft(1, "a", ""), a); store().admit(FeedbackDraft(2, "b", ""), b)
        store().settle(a.id, FeedbackReply(FeedbackReply.Kind.ACCEPTED, 99_000), "launch")
        val state = store().read()
        assertEquals(listOf(b), state.records)
        assertEquals(99_000L, state.holdUntilMs)
    }
    @Test fun permanentRejectionRetainsReportAndConfigPauseReopensOnlyOnNewLaunch() {
        val report = record()
        store().admit(FeedbackDraft(1, "report", ""), report)
        store().settle(report.id, FeedbackReply(FeedbackReply.Kind.CONFIGURATION, 50_000), "launch1")
        assertEquals("launch1", store().recover("launch1").pausedLaunch)
        val recovered = store().recover("launch2")
        assertNull(recovered.pausedLaunch)
        assertEquals(50_000L, recovered.holdUntilMs)
        assertEquals(FeedbackRecordState.PENDING, recovered.records.single().state)
        store().settle(report.id, FeedbackReply(FeedbackReply.Kind.REJECTED), "launch2")
        assertEquals(FeedbackRecordState.REJECTED, store().recover("launch3").records.single().state)
    }
    @Test fun responseWriteFailureBlocksNextSendUntilSettlementSucceeds() {
        val file = File(temp.root, "state.json")
        val good = store(file)
        val report = record()
        good.admit(FeedbackDraft(1, "report", ""), report)
        val failing = FeedbackStore(file) { _, _ -> throw IOException("Fixture refuses commit") }
        try {
            assertThrows(IOException::class.java) { FeedbackDelivery.responseReceived(failing, report.id, FeedbackReply(FeedbackReply.Kind.ACCEPTED, 99_000)) }
            assertFalse(FeedbackDelivery.retrySettlement(failing))
            assertEquals(1, good.read().records.size)
            assertTrue(FeedbackDelivery.retrySettlement(good))
            assertTrue(good.read().records.isEmpty())
            assertEquals(99_000L, good.read().holdUntilMs)
        } finally { FeedbackDelivery.retrySettlement(good) }
    }
}

/** Product Outcome: feedback fields use the Mac's Unicode and optional-email limits, never truncate a report. */
class FeedbackValidationTest {
    private val graphemes: (String) -> Int = { text ->
        val matcher = Pattern.compile("\\X").matcher(text)
        var count = 0
        while (matcher.find()) count++
        count
    }
    @Test fun optionalReplyAddressIsOptionalButBadAddressIsRefused() {
        assertNull(FeedbackValidation.issue(FeedbackDraft(message = "hello"), graphemes))
        assertEquals(FeedbackValidation.Issue.EMAIL, FeedbackValidation.issue(FeedbackDraft(message = "hello", email = "a..b@example.com"), graphemes))
        assertNull(FeedbackValidation.issue(FeedbackDraft(message = " hello ", email = " José@bücher.de "), graphemes))
    }
    @Test fun bothUnicodeLimitsApplyIndependently() {
        assertNull(FeedbackValidation.issue(FeedbackDraft(message = "a".repeat(4000)), graphemes))
        assertEquals(FeedbackValidation.Issue.TOO_LONG, FeedbackValidation.issue(FeedbackDraft(message = "a".repeat(4001)), graphemes))
        assertNull(FeedbackValidation.issue(FeedbackDraft(message = "a\u0301".repeat(2048)), graphemes))
        assertEquals(FeedbackValidation.Issue.TOO_LONG, FeedbackValidation.issue(FeedbackDraft(message = "a\u0301".repeat(2048) + "b"), graphemes))
        assertNull(FeedbackValidation.issue(FeedbackDraft(message = "👨‍👩‍👧‍👦".repeat(585)), graphemes))
        assertEquals(FeedbackValidation.Issue.TOO_LONG, FeedbackValidation.issue(FeedbackDraft(message = "👨‍👩‍👧‍👦".repeat(586)), graphemes))
        assertEquals(FeedbackValidation.Issue.EMPTY, FeedbackValidation.issue(FeedbackDraft(message = " \n "), graphemes))
    }
}

/** Observability Contract: only Android routing and explicit correspondence/consent cross the wire; byte lengths are real UTF-8 lengths. */
class FeedbackEnvelopeTest {
    private val destination = FeedbackDestination.parse("https://abc123@${FeedbackDestination.HOST}/${FeedbackDestination.PROJECT}")!!
    private fun parts(bytes: ByteArray): List<Pair<JSONObject, ByteArray>> {
        val input = ByteArrayInputStream(bytes)
        fun line(): JSONObject {
            val data = ArrayList<Byte>()
            while (true) { val next = input.read(); if (next == 10 || next == -1) break; data.add(next.toByte()) }
            return JSONObject(data.toByteArray().toString(Charsets.UTF_8))
        }
        val envelope = line()
        assertEquals(destination.dsn, envelope.getString("dsn"))
        val list = ArrayList<Pair<JSONObject, ByteArray>>()
        while (input.available() > 0) {
            val header = line()
            val body = input.readNBytes(header.getInt("length"))
            assertEquals(header.getInt("length"), body.size)
            assertEquals(10, input.read())
            list.add(header to body)
        }
        return list
    }
    @Test fun wrongProjectHostOrUnencryptedDestinationCannotBeUsed() {
        assertNull(FeedbackDestination.parse("http://abc@${FeedbackDestination.HOST}/${FeedbackDestination.PROJECT}"))
        assertNull(FeedbackDestination.parse("https://abc@${FeedbackDestination.HOST}/123"))
        assertNull(FeedbackDestination.parse("https://abc@evil.example/${FeedbackDestination.PROJECT}"))
        assertNull(FeedbackDestination.parse("https://abc@${FeedbackDestination.HOST}/${FeedbackDestination.PROJECT}?redirect=1"))
    }
    @Test fun longMessageAndUsageLinkArriveIntactWithNoUnconsentedAttachmentOrSdkScope() {
        val message = "Android marker: " + "é".repeat(3884)
        val id = UUID.randomUUID().toString()
        val record = FeedbackRecord("1".repeat(32), 1000, message, null, null, id, context())
        val items = parts(FeedbackSender.envelope(record, destination, 2000))
        assertEquals(1, items.size)
        val json = JSONObject(items.single().second.toString(Charsets.UTF_8))
        assertEquals(message, json.getJSONObject("contexts").getJSONObject("feedback").getString("message"))
        assertEquals("Android", json.getJSONObject("contexts").getJSONObject("os").getString("name"))
        assertEquals("enviouswispr-android", json.getJSONObject("tags").getString("app"))
        assertEquals("android", json.getJSONObject("tags").getString("product.platform"))
        assertEquals(id, json.getJSONObject("tags").getString("analytics.distinct_id"))
        assertEquals("error", json.getString("level"))
        assertEquals("never", json.getJSONObject("sdk").getJSONObject("settings").getString("infer_ip"))
        assertFalse(json.has("user")); assertFalse(json.has("breadcrumbs")); assertFalse(json.has("extra"))
        assertFalse(json.getJSONObject("contexts").getJSONObject("feedback").has("contact_email"))
    }
    @Test fun consentedAttachmentIsExactlyThePreviewIncludingUnicodeAndLineBreaks() {
        val preview = "{\n  \"platform\": \"android\",\n  \"marker\": \"é\"\n}"
        val record = FeedbackRecord("2".repeat(32), 1000, "report", "reply@example.invalid", preview, null, context())
        val items = parts(FeedbackSender.envelope(record, destination, 2000))
        assertEquals(2, items.size)
        assertEquals(FeedbackSender.FILENAME, items[1].first.getString("filename"))
        assertArrayEquals(preview.toByteArray(Charsets.UTF_8), items[1].second)
        assertEquals("reply@example.invalid", JSONObject(items[0].second.toString(Charsets.UTF_8)).getJSONObject("contexts").getJSONObject("feedback").getString("contact_email"))
    }
    @Test fun rateLimitsApplyByCategoryEvenOnSuccessAndRetryAfterAcceptsHttpDates() {
        assertEquals(61_000L, FeedbackReply.classify(200, mapOf("X-Sentry-Rate-Limits" to "60:feedback:organization,120:error:organization"), 1000).holdUntilMs)
        assertEquals(121_000L, FeedbackReply.classify(429, mapOf("Retry-After" to "120"), 1000).holdUntilMs)
        assertEquals(120_000L, FeedbackReply.classify(429, mapOf("Retry-After" to "Thu, 01 Jan 1970 00:02:00 GMT"), 1000).holdUntilMs)
        assertEquals(FeedbackReply.Kind.CONFIGURATION, FeedbackReply.classify(403, emptyMap(), 1000).kind)
        assertEquals(FeedbackReply.Kind.REJECTED, FeedbackReply.classify(413, emptyMap(), 1000).kind)
        assertEquals(FeedbackReply.Kind.RETRY, FeedbackReply.classify(503, emptyMap(), 1000).kind)
    }
}

/** Product Outcome (P2-4): transient storage failures recover on reopen, failed reads after hydration never claim undelivered reports, and corrupt JSON quarantines automatically. */
class FeedbackControllerTest {
    @get:Rule val temp = TemporaryFolder()
    private val validDestination = FeedbackDestination.parse("https://abc123@${FeedbackDestination.HOST}/${FeedbackDestination.PROJECT}")!!
    private fun controller(
        file: File,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        scheduled: MutableList<String> = CopyOnWriteArrayList(),
        snapshot: () -> String? = { """{"platform":"android"}""" },
    ): FeedbackController = FeedbackController(
        store = FeedbackStore(file),
        mainDispatcher = dispatcher,
        ioDispatcher = dispatcher,
        loadSnapshot = snapshot,
        defaultConsent = { false },
        telemetryStatus = { Telemetry.Status(installId = null, sentry = false, postHog = false, environment = "development") },
        feedbackDestination = { validDestination },
        scheduleDelivery = { scheduled += it },
        isOnline = { true },
        feedbackContext = ::context,
        graphemeCount = { it.length },
    )

    @Test fun failedFirstOpenRetriesOnReopenAndRestoresEditingAndSending() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val file = File(temp.root, "state.json").apply { mkdir() } // Triggers IOException on read.
        val scheduled = CopyOnWriteArrayList<String>()
        val controller = controller(file, dispatcher, scheduled)

        // First open fails with IOException -> unavailable, edits ignored.
        val firstToken = controller.open(restoredConsent = false)
        advanceUntilIdle()
        assertFalse(controller.state.loaded)
        assertEquals(FeedbackController.UNAVAILABLE_PROBLEM, controller.state.problem)
        controller.edit(firstToken, "should be ignored while unloaded", "")
        assertEquals("", controller.state.draft.message)
        controller.close(firstToken)

        // Storage recovers with an existing draft -> reopen hydrates and restores editing & sending.
        assertTrue(file.delete())
        FeedbackStore(file).saveDraft(FeedbackDraft(3, "saved before glitch", "reply@example.invalid"))

        val secondToken = controller.open(restoredConsent = false)
        advanceUntilIdle()
        assertTrue(controller.state.loaded)
        assertNull(controller.state.problem)
        assertEquals("saved before glitch", controller.state.draft.message)
        assertEquals("reply@example.invalid", controller.state.draft.email)
        assertEquals(4L, controller.state.draft.revision)

        controller.edit(secondToken, "updated report after recovery", "reply@example.invalid")
        advanceUntilIdle()
        assertEquals("updated report after recovery", FeedbackStore(file).read().draft.message)

        controller.send(secondToken)
        advanceUntilIdle()
        assertEquals(FeedbackPhase.SAVED, controller.state.phase)
        assertEquals(1, scheduled.size)
        val persisted = FeedbackStore(file).read()
        assertEquals(1, persisted.records.size)
        assertEquals("updated report after recovery", persisted.records.single().message)
        assertEquals(persisted.records.single().id, scheduled.single())
    }

    @Test fun failedReadAfterHydrationWithEmptyQueueDoesNotClaimUndeliveredReport() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val file = File(temp.root, "state.json")
        val controller = controller(file, dispatcher)

        val firstToken = controller.open(restoredConsent = false)
        advanceUntilIdle()
        assertTrue(controller.state.loaded)
        assertNull(controller.state.problem)
        controller.edit(firstToken, "keep my draft", "")
        advanceUntilIdle()
        controller.close(firstToken)

        // Replace state file with a directory to force a transient IOException on the next open().
        assertTrue(file.delete())
        assertTrue(file.mkdir())

        controller.open(restoredConsent = false)
        advanceUntilIdle()
        assertTrue(controller.state.loaded)
        assertEquals("keep my draft", controller.state.draft.message)
        assertNull("failed read must never fabricate an undelivered-report warning", controller.state.problem)
    }

    @Test fun undeliveredWarningAppearsOnlyWhenReadDocumentEstablishesIt() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val file = File(temp.root, "state.json")
        val report = FeedbackRecord("a".repeat(32), 1000, "rejected report", null, null, null, context())
        FeedbackStore(file).admit(FeedbackDraft(1, report.message, ""), report)
        FeedbackStore(file).settle(report.id, FeedbackReply(FeedbackReply.Kind.REJECTED), "launch1")

        val controller = controller(file, dispatcher)
        controller.open(restoredConsent = false)
        advanceUntilIdle()

        assertTrue(controller.state.loaded)
        assertEquals(FeedbackController.UNDELIVERED_PROBLEM, controller.state.problem)
    }

    @Test fun corruptStateOnDiskQuarantinesOnOpenAndAllowsFeedback() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val file = File(temp.root, "state.json").apply { writeText("{broken") }
        val scheduled = CopyOnWriteArrayList<String>()
        val controller = controller(file, dispatcher, scheduled)

        val token = controller.open(restoredConsent = false)
        advanceUntilIdle()
        assertTrue(controller.state.loaded)
        assertNull(controller.state.problem)
        assertEquals("{broken", File(temp.root, "state.json" + FeedbackStore.CORRUPT_SUFFIX).readText())

        controller.edit(token, "brand new bug report", "")
        advanceUntilIdle()
        controller.send(token)
        advanceUntilIdle()
        assertEquals(FeedbackPhase.SAVED, controller.state.phase)
        assertEquals(1, scheduled.size)
        assertEquals("brand new bug report", FeedbackStore(file).read().records.single().message)
    }
}

private fun context() = FeedbackContext("0.1.0", "1", "development", "16", "build", "phone-model")
