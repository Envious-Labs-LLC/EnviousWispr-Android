package com.envi.wispr.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.envi.wispr.history.TranscriptEntity
import com.envi.wispr.insertion.InsertionResults
import com.envi.wispr.paste.AccessibilityInsertionRunner
import com.envi.wispr.paste.InsertionHandoff
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * PRODUCT OUTCOME (#17). Protects which History rows offer the re-insert recovery action,
 * excludes live pending states and already-recovered rows, and ensures every non-scheduled
 * handoff produces a clear, non-silent user message.
 */
class HistoryInsertionRecoveryTest {

    @After
    fun tearDown() {
        HistoryInsertionRecovery.resetSessionRecoveredForTest()
    }

    private fun row(
        id: Long = 7L,
        finalText: String = "Meet me at three.",
        status: String = TranscriptEntity.STATUS_INSERTION_INTERRUPTED,
        insertionResult: String = InsertionResults.COPY_ONLY,
    ) = TranscriptEntity(
        id = id,
        originalText = finalText,
        finalText = finalText,
        createdAtMs = 1_700_000_000_000L,
        durationMs = 2_000L,
        speechEngine = "parakeet-ultra",
        polishEngine = "off",
        polishLatencyMs = 0L,
        insertionResult = insertionResult,
        status = status,
    )

    @Test
    fun canRetryAllowsIncompleteDeliveriesAndExcludesDeliveredInFlightAndSessionRecoveredRows() {
        val delivered = setOf(InsertionResults.COMMITTED, InsertionResults.PASTED)
        val undelivered = listOf(
            InsertionResults.CLIPBOARD,
            InsertionResults.COPY_ONLY,
            InsertionResults.COPY_ONLY_INTERRUPTED,
            InsertionResults.COPY_ONLY_SERVICE_DESTROYED,
            InsertionResults.COPY_ONLY_UNVERIFIED,
            InsertionResults.UNVERIFIED_NOT_COPIED,
            InsertionResults.HISTORY_ONLY,
            InsertionResults.INSERTION_FAILED,
            InsertionResults.INSERTION_INTERRUPTED,
            InsertionResults.DELIVERY_UNKNOWN,
        )
        delivered.forEach { result ->
            assertFalse(
                "delivered result $result should not offer retry",
                HistoryInsertionRecovery.canRetry(
                    row(status = TranscriptEntity.STATUS_COMPLETED, insertionResult = result),
                ),
            )
        }
        undelivered.forEach { result ->
            assertTrue(
                "undelivered result $result should offer retry",
                HistoryInsertionRecovery.canRetry(
                    row(status = TranscriptEntity.STATUS_INSERTION_INTERRUPTED, insertionResult = result),
                ),
            )
        }
        assertFalse(HistoryInsertionRecovery.canRetry(row(finalText = "   ")))
        assertFalse(HistoryInsertionRecovery.canRetry(row(status = TranscriptEntity.STATUS_DRAFT)))
        assertFalse(HistoryInsertionRecovery.canRetry(row(status = TranscriptEntity.STATUS_PROCESSING)))
        assertFalse(
            "saved_unrouted is a live state before routing finishes (tested independently of pending)",
            HistoryInsertionRecovery.canRetry(row(status = TranscriptEntity.STATUS_SAVED_UNROUTED, insertionResult = InsertionResults.COPY_ONLY)),
        )
        assertFalse(
            "ready_for_insertion is a live state while insertion is running (tested independently of pending)",
            HistoryInsertionRecovery.canRetry(row(status = TranscriptEntity.STATUS_READY_FOR_INSERTION, insertionResult = InsertionResults.COPY_ONLY)),
        )
        assertFalse(
            "pending insertionResult must never offer retry",
            HistoryInsertionRecovery.canRetry(row(status = TranscriptEntity.STATUS_INSERTION_INTERRUPTED, insertionResult = "pending")),
        )

        listOf(
            InsertionResults.COPY_ONLY_UNVERIFIED,
            InsertionResults.UNVERIFIED_NOT_COPIED,
            InsertionResults.DELIVERY_UNKNOWN,
            InsertionResults.INSERTION_INTERRUPTED,
            InsertionResults.COPY_ONLY_INTERRUPTED,
            InsertionResults.COPY_ONLY_SERVICE_DESTROYED,
            InsertionResults.INSERTION_FAILED,
        ).forEach { result ->
            assertTrue("uncertain result $result must prompt before reinserting", HistoryInsertionRecovery.needsDuplicateCheck(row(insertionResult = result)))
        }
        listOf(
            InsertionResults.CLIPBOARD,
            InsertionResults.COPY_ONLY,
            InsertionResults.HISTORY_ONLY,
        ).forEach { result ->
            assertFalse("known-unwritten result $result does not need duplicate warning", HistoryInsertionRecovery.needsDuplicateCheck(row(insertionResult = result)))
        }

        val retryable = row(id = 42L, insertionResult = InsertionResults.COPY_ONLY)
        assertTrue(HistoryInsertionRecovery.canRetry(retryable))
        HistoryInsertionRecovery.markSessionUnverified(42L)
        assertTrue("unverified recovery prompts before a second insert", HistoryInsertionRecovery.needsDuplicateCheck(retryable))
        HistoryInsertionRecovery.markSessionRecovered(42L)
        assertFalse("verified recovery blocks immediate resend", HistoryInsertionRecovery.canRetry(retryable))
        assertFalse("verified recovery clears unverified prompt", HistoryInsertionRecovery.needsDuplicateCheck(retryable))
    }

    @Test
    fun everyNonScheduledHandoffProducesNonSilentFeedback() {
        assertNull(HistoryInsertionRecovery.feedbackMessage(InsertionHandoff.SCHEDULED))
        InsertionHandoff.entries
            .filter { it != InsertionHandoff.SCHEDULED }
            .forEach { handoff ->
                val message = HistoryInsertionRecovery.feedbackMessage(handoff)
                assertNotNull("handoff $handoff must not fail silently", message)
                assertTrue("handoff $handoff message must be non-blank", message!!.isNotBlank())
            }
        assertTrue(
            HistoryInsertionRecovery.feedbackMessage(InsertionHandoff.NO_PINNED_TARGET)!!
                .contains("No editable field is focused"),
        )
    }

    @Test
    fun manualSwitchTimeoutExceedsAutoReturnTimeoutAndIsBounded() {
        assertEquals(
            AccessibilityInsertionRunner.INSERTION_TIMEOUT_MS,
            AccessibilityInsertionRunner.recoveryTimeoutMs(manualSwitch = false),
        )
        assertEquals(
            AccessibilityInsertionRunner.MANUAL_RECOVERY_TIMEOUT_MS,
            AccessibilityInsertionRunner.recoveryTimeoutMs(manualSwitch = true),
        )
        assertTrue(
            AccessibilityInsertionRunner.MANUAL_RECOVERY_TIMEOUT_MS >
                AccessibilityInsertionRunner.INSERTION_TIMEOUT_MS,
        )
    }

    private class InMemorySharedPreferences(var commitResult: Boolean = true) : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values?.toSet()
            }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true; pending.clear() }
            override fun apply() { commit() }
            override fun commit(): Boolean {
                if (!commitResult) return false
                if (clearAll) data.clear()
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
                return true
            }
        }
    }

    private fun prefsContext(prefs: SharedPreferences): Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }

    @Test
    fun persistedUncertainLifecycleHydratesClearsSingleAndClearsAll() {
        val prefs = InMemorySharedPreferences()
        val ctx = prefsContext(prefs)

        val first = HistoryInsertionRecovery.recordRecoveryStarted(ctx, 11L)
        assertTrue(first.persisted)
        assertFalse(first.hadPriorUncertain)
        assertTrue(11L in HistoryInsertionRecovery.sessionUnverifiedIds.value)

        val second = HistoryInsertionRecovery.recordRecoveryStarted(ctx, 22L)
        assertTrue(second.persisted)
        assertFalse(second.hadPriorUncertain)
        assertEquals(setOf("11", "22"), prefs.getStringSet("uncertain_ids", mutableSetOf()))

        val retry11 = HistoryInsertionRecovery.recordRecoveryStarted(ctx, 11L)
        assertTrue(retry11.persisted)
        assertTrue(retry11.hadPriorUncertain)

        HistoryInsertionRecovery.clearPersistedUncertain(ctx, 11L)
        assertFalse(11L in HistoryInsertionRecovery.sessionUnverifiedIds.value)
        assertEquals(setOf("22"), prefs.getStringSet("uncertain_ids", mutableSetOf()))

        HistoryInsertionRecovery.resetSessionRecoveredForTest()
        assertTrue(HistoryInsertionRecovery.sessionUnverifiedIds.value.isEmpty())
        HistoryInsertionRecovery.hydratePersistedUncertain(ctx)
        assertEquals(setOf(22L), HistoryInsertionRecovery.sessionUnverifiedIds.value)

        HistoryInsertionRecovery.clearAllPersistedUncertain(ctx)
        assertTrue(HistoryInsertionRecovery.sessionUnverifiedIds.value.isEmpty())
        assertEquals(emptySet<String>(), prefs.getStringSet("uncertain_ids", mutableSetOf()))
    }

    @Test
    fun launchCoordinatorPersistsOffMainAndDeliversHandoffToCallbackInOrder() {
        val mainExecutor = Executors.newSingleThreadExecutor { Thread(it, "recovery-launch-main") }
        val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, "recovery-launch-io") }
        val mainThread = mainExecutor.submit<Thread> { Thread.currentThread() }.get()
        val ioThread = ioExecutor.submit<Thread> { Thread.currentThread() }.get()
        try {
            val prefs = InMemorySharedPreferences()
            val ctx = prefsContext(prefs)
            val persistThread = arrayOfNulls<Thread>(1)
            val requestThread = arrayOfNulls<Thread>(1)
            val callbackThread = arrayOfNulls<Thread>(1)
            val resultLatch = CountDownLatch(1)
            val delivered = mutableListOf<InsertionHandoff>()
            val recordedPrior = mutableListOf<Boolean>()

            val coordinator = HistoryRecoveryLaunchCoordinator(
                persist = { id ->
                    persistThread[0] = Thread.currentThread()
                    HistoryInsertionRecovery.recordRecoveryStarted(ctx, id)
                },
                clearOffMain = { id ->
                    HistoryInsertionRecovery.clearPersistedUncertain(ctx, id)
                },
                launchIo = { work -> ioExecutor.execute(work) },
                postMain = { work -> mainExecutor.execute(work); true },
                isStillValid = { true },
                isSessionRecovered = { false },
                clearPinnedTargetIfIdle = {},
                onPersistFailed = {},
            )

            val started = mainExecutor.submit<Boolean> {
                val first = coordinator.begin(
                    transcriptId = 42L,
                    onResult = { handoff ->
                        callbackThread[0] = Thread.currentThread()
                        delivered += handoff
                        resultLatch.countDown()
                    },
                ) { hadPrior ->
                    requestThread[0] = Thread.currentThread()
                    recordedPrior += hadPrior
                    InsertionHandoff.SCHEDULED
                }
                assertTrue(coordinator.hasInFlight)
                // Re-entrant tap while persistence is still running is refused cleanly.
                assertFalse(
                    coordinator.begin(43L, onResult = {}) { InsertionHandoff.SCHEDULED },
                )
                first
            }.get(5, TimeUnit.SECONDS)

            assertTrue(started)
            assertTrue("handoff timed out", resultLatch.await(5, TimeUnit.SECONDS))
            assertSame(ioThread, persistThread[0])
            assertNotSame(mainThread, persistThread[0])
            assertSame(mainThread, requestThread[0])
            assertSame(mainThread, callbackThread[0])
            assertEquals(listOf(false), recordedPrior)
            assertEquals(listOf(InsertionHandoff.SCHEDULED), delivered)
            assertFalse(coordinator.hasInFlight)
            assertEquals(setOf("42"), prefs.getStringSet("uncertain_ids", mutableSetOf()))
        } finally {
            mainExecutor.shutdownNow()
            ioExecutor.shutdownNow()
        }
    }

    @Test
    fun launchCoordinatorDeliversTrueResultAndCleansUpOnEveryExitPath() {
        val prefs = InMemorySharedPreferences()
        val ctx = prefsContext(prefs)
        val cleared = mutableListOf<Long>()
        val pinClears = AtomicInteger(0)
        val persistFailures = AtomicInteger(0)
        var valid = true
        var recovered = false
        val ioTasks = mutableListOf<Runnable>()
        val mainTasks = mutableListOf<Runnable>()

        fun makeCoordinator() = HistoryRecoveryLaunchCoordinator(
            persist = { id -> HistoryInsertionRecovery.recordRecoveryStarted(ctx, id) },
            clearOffMain = { id ->
                cleared += id
                HistoryInsertionRecovery.clearPersistedUncertain(ctx, id)
            },
            launchIo = { work -> ioTasks += Runnable(work) },
            postMain = { work -> mainTasks += Runnable(work); true },
            isStillValid = { valid },
            isSessionRecovered = { recovered },
            clearPinnedTargetIfIdle = { pinClears.incrementAndGet() },
            onPersistFailed = { persistFailures.incrementAndGet() },
        )

        // 1. Refused handoff delivers runner's result, clears newly added marker, preserves prior marker.
        val c1 = makeCoordinator()
        val r1 = mutableListOf<InsertionHandoff>()
        assertTrue(c1.begin(10L, onResult = { r1 += it }) { InsertionHandoff.NO_PINNED_TARGET })
        ioTasks.removeAt(0).run()
        mainTasks.removeAt(0).run()
        assertEquals(listOf(InsertionHandoff.NO_PINNED_TARGET), r1)
        assertEquals(listOf(10L), cleared)
        assertEquals(1, pinClears.get())
        assertEquals(emptySet<String>(), prefs.getStringSet("uncertain_ids", mutableSetOf()))

        // Pre-existing uncertain id must NOT be cleared when a new attempt fails handoff.
        cleared.clear()
        r1.clear()
        HistoryInsertionRecovery.recordRecoveryStarted(ctx, 11L)
        assertTrue(c1.begin(11L, onResult = { r1 += it }) { InsertionHandoff.NO_PINNED_TARGET })
        ioTasks.removeAt(0).run()
        mainTasks.removeAt(0).run()
        assertEquals(listOf(InsertionHandoff.NO_PINNED_TARGET), r1)
        assertTrue(cleared.isEmpty())
        assertEquals(setOf("11"), prefs.getStringSet("uncertain_ids", mutableSetOf()))

        // 2. Cancelled on interrupt while persistence is in flight delivers SERVICE_DID_NOT_ANSWER once and cleans up.
        val r2 = mutableListOf<InsertionHandoff>()
        var requestedAfterCancel = false
        assertTrue(c1.begin(12L, onResult = { r2 += it }) {
            requestedAfterCancel = true
            InsertionHandoff.SCHEDULED
        })
        c1.cancel(InsertionHandoff.SERVICE_DID_NOT_ANSWER)
        assertFalse(c1.hasInFlight)
        ioTasks.removeAt(0).run()
        mainTasks.removeAt(0).run()
        assertFalse(requestedAfterCancel)
        assertEquals(listOf(InsertionHandoff.SERVICE_DID_NOT_ANSWER), r2)
        assertEquals(listOf(12L), cleared)
        assertEquals(setOf("11"), prefs.getStringSet("uncertain_ids", mutableSetOf()))

        // 3. Persistence failure delivers SERVICE_DID_NOT_ANSWER and clears pin without clearing prior marker.
        cleared.clear()
        prefs.commitResult = false
        val r3 = mutableListOf<InsertionHandoff>()
        var requestedOnPersistFail = false
        assertTrue(c1.begin(13L, onResult = { r3 += it }) {
            requestedOnPersistFail = true
            InsertionHandoff.SCHEDULED
        })
        ioTasks.removeAt(0).run()
        mainTasks.removeAt(0).run()
        assertFalse(requestedOnPersistFail)
        assertEquals(listOf(InsertionHandoff.SERVICE_DID_NOT_ANSWER), r3)
        assertEquals(1, persistFailures.get())
        assertEquals(3, pinClears.get())

        // 4. Unbound / invalid service delivers SERVICE_NOT_RUNNING and cleans up newly added marker.
        prefs.commitResult = true
        cleared.clear()
        valid = false
        val r4 = mutableListOf<InsertionHandoff>()
        assertTrue(c1.begin(15L, onResult = { r4 += it }) { InsertionHandoff.SCHEDULED })
        ioTasks.removeAt(0).run()
        mainTasks.removeAt(0).run()
        assertEquals(listOf(InsertionHandoff.SERVICE_NOT_RUNNING), r4)
        assertEquals(listOf(15L), cleared)

        // 5. Already recovered after persistence delivers INSERTION_ALREADY_PENDING and cleans up newly added marker.
        valid = true
        recovered = true
        cleared.clear()
        val r5 = mutableListOf<InsertionHandoff>()
        assertTrue(c1.begin(16L, onResult = { r5 += it }) { InsertionHandoff.SCHEDULED })
        ioTasks.removeAt(0).run()
        mainTasks.removeAt(0).run()
        assertEquals(listOf(InsertionHandoff.INSERTION_ALREADY_PENDING), r5)
        assertEquals(listOf(16L), cleared)

        // 6. Looper dead (`postMain == false`) cleans up newly persisted marker immediately off-main.
        recovered = false
        cleared.clear()
        val deadLooperCoordinator = HistoryRecoveryLaunchCoordinator(
            persist = { id -> HistoryInsertionRecovery.recordRecoveryStarted(ctx, id) },
            clearOffMain = { id ->
                cleared += id
                HistoryInsertionRecovery.clearPersistedUncertain(ctx, id)
            },
            launchIo = { work -> ioTasks += Runnable(work) },
            postMain = { false },
            isStillValid = { true },
            isSessionRecovered = { false },
            clearPinnedTargetIfIdle = {},
            onPersistFailed = {},
        )
        assertTrue(deadLooperCoordinator.begin(14L, onResult = {}) { InsertionHandoff.SCHEDULED })
        ioTasks.removeAt(0).run()
        assertEquals(listOf(14L), cleared)
        assertEquals(setOf("11"), prefs.getStringSet("uncertain_ids", mutableSetOf()))
    }
}
