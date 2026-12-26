package com.envi.wispr.ui

import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import com.envi.wispr.asr.SpeechEngine
import com.envi.wispr.paste.AccessibilityPermissionCheck
import com.envi.wispr.paste.AutoPasteAvailability
import com.envi.wispr.paste.LastServiceStop
import com.envi.wispr.paste.PasteAccessibilityService
import com.envi.wispr.paste.PasteLifecycle
import com.envi.wispr.paste.StopMarkerState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/**
 * Product Outcome (audit finding #4): when [ReadinessViewModel] drops or miscombines a permission or
 * battery refresh, the Permissions and Onboarding screens mislead the user—claiming auto-paste is
 * ready after a crash or hiding microphone/notification/battery revocation until restart.
 *
 * Drives the real [ReadinessViewModel], [PasteAccessibilityService.lifecycle], and
 * [com.envi.wispr.paste.AutoPasteReadiness.observe] pipeline on a deterministic test-main thread,
 * injecting only platform permission/PowerManager reads via [ReadinessPermissionSnapshot].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReadinessViewModelTest {
    private val mainExecutor = Executors.newSingleThreadExecutor { Thread(it, "test-readiness-main") }
    private val mainThread: Thread = mainExecutor.submit<Thread> { Thread.currentThread() }.get()
    private val mainDispatcher = object : MainCoroutineDispatcher() {
        override val immediate: MainCoroutineDispatcher get() = this
        override fun isDispatchNeeded(context: CoroutineContext): Boolean = Thread.currentThread() !== mainThread
        override fun dispatch(context: CoroutineContext, block: Runnable) = mainExecutor.execute(block)
    }

    private val appContext: Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    private var snapshot = ReadinessPermissionSnapshot(
        microphoneGranted = false,
        notificationsGranted = false,
        accessibilityGranted = false,
        accessibilityShortcutOn = false,
        batteryUnrestricted = null,
    )

    private val created = mutableListOf<ReadinessViewModel>()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        // Settle the process-wide lifecycle snapshot out of Loading so its one-shot IO marker read
        // cannot race with the first test's lifecycle transitions.
        PasteAccessibilityService.lifecycle.withdrawing()
    }

    @After
    fun tearDown() {
        PasteAccessibilityService.lifecycle.withdrawing()
        val jobs = created.mapNotNull { it.viewModelScope.coroutineContext[Job] }
        mainExecutor.submit {
            ViewModelStore().apply {
                created.forEachIndexed { index, vm -> put("vm-$index", vm) }
                clear()
            }
        }.get(5, TimeUnit.SECONDS)
        runBlocking {
            withTimeout(5_000L) {
                jobs.forEach { it.join() }
            }
        }
        Dispatchers.resetMain()
        mainExecutor.shutdown()
        assertTrue("test main executor did not stop", mainExecutor.awaitTermination(5, TimeUnit.SECONDS))
    }

    private fun viewModel(): ReadinessViewModel =
        ReadinessViewModel(appContext) { snapshot }.also(created::add)

    private fun readyModels() = AppReadiness(
        speechModelReady = true,
        speechEnginesReady = setOf(SpeechEngine.PARAKEET),
        polishModelReady = true,
        onboardingPolishModelReady = true,
        eg1PolishModelReady = false,
        modelsChecked = true,
    )

    private class StateStream(vm: ReadinessViewModel, scope: kotlinx.coroutines.CoroutineScope) {
        private val updates = Channel<ReadinessUiState>(Channel.UNLIMITED)
        val collector = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            vm.state.collect { updates.send(it) }
        }

        suspend fun awaitNext(predicate: (ReadinessUiState) -> Boolean): ReadinessUiState =
            withTimeout(5_000L) {
                while (true) {
                    val item = updates.receive()
                    if (predicate(item)) return@withTimeout item
                }
                @Suppress("UNREACHABLE_CODE")
                error("unreachable")
            }
    }

    /** Unchecked initial defaults stay conservative until refreshPermissions and updateVerifiedModels answer. */
    @Test
    fun initialEmissionStartsLoadedWithUncheckedAccessibilityAndNotPermitted() = runBlocking {
        val vm = viewModel()
        val stream = StateStream(vm, this)
        try {
            val initial = stream.awaitNext { it.loaded }
            assertEquals(AccessibilityPermissionCheck.UNCHECKED, initial.readiness.accessibility)
            assertEquals(AutoPasteAvailability.NOT_PERMITTED, initial.autoPaste)
            assertFalse(initial.readiness.microphoneGranted)
            assertFalse(initial.readiness.notificationsGranted)
            assertNull(initial.readiness.batteryUnrestricted)
            assertFalse(initial.readiness.modelsChecked)
            assertFalse(initial.readiness.coreReady)
        } finally {
            stream.collector.cancel()
        }
    }

    /** Microphone, notification, and battery revocation and recovery transitions are faithfully reflected. */
    @Test
    fun micNotificationAndBatteryRevocationAndRecoveryTransitionsPropagate() = runBlocking {
        val vm = viewModel()
        val stream = StateStream(vm, this)
        try {
            stream.awaitNext { it.loaded }
            vm.updateVerifiedModels(readyModels())
            stream.awaitNext { it.readiness.modelsChecked }

            // 1. Grant mic, notifications, and unrestricted battery.
            snapshot = snapshot.copy(
                microphoneGranted = true,
                notificationsGranted = true,
                batteryUnrestricted = true,
            )
            vm.refreshPermissions()
            val granted = stream.awaitNext { it.readiness.microphoneGranted && it.readiness.notificationsGranted }
            assertTrue(granted.readiness.coreReady)
            assertEquals(true, granted.readiness.batteryUnrestricted)
            assertEquals(AccessibilityPermissionCheck.REVOKED, granted.readiness.accessibility)

            // 2. Revoke microphone and battery unrestricted, keep notifications.
            snapshot = snapshot.copy(
                microphoneGranted = false,
                batteryUnrestricted = false,
            )
            vm.refreshPermissions()
            val micAndBatteryRevoked = stream.awaitNext {
                !it.readiness.microphoneGranted && it.readiness.batteryUnrestricted == false
            }
            assertFalse("coreReady must drop when mic is revoked", micAndBatteryRevoked.readiness.coreReady)
            assertTrue(micAndBatteryRevoked.readiness.notificationsGranted)

            // 3. Revoke notifications and simulate unreadable battery (null), recover mic.
            snapshot = snapshot.copy(
                microphoneGranted = true,
                notificationsGranted = false,
                batteryUnrestricted = null,
            )
            vm.refreshPermissions()
            val notifRevokedBatteryNull = stream.awaitNext {
                it.readiness.microphoneGranted && !it.readiness.notificationsGranted && it.readiness.batteryUnrestricted == null
            }
            assertTrue(notifRevokedBatteryNull.readiness.coreReady)

            // 4. Full recovery across mic, notifications, and battery.
            snapshot = snapshot.copy(
                microphoneGranted = true,
                notificationsGranted = true,
                batteryUnrestricted = true,
            )
            vm.refreshPermissions()
            val recovered = stream.awaitNext {
                it.readiness.microphoneGranted &&
                    it.readiness.notificationsGranted &&
                    it.readiness.batteryUnrestricted == true
            }
            assertTrue(recovered.readiness.coreReady)
            assertTrue(recovered.readiness.speechModelReady)
        } finally {
            stream.collector.cancel()
        }
    }

    /** Accessibility permission + service liveness + stop-marker transitions distinguish crash from clean off and recover cleanly. */
    @Test
    fun accessibilityRevocationUncleanDeathCleanOffAndRecoveryTransitions() = runBlocking {
        val vm = viewModel()
        val stream = StateStream(vm, this)
        try {
            stream.awaitNext { it.loaded }

            // 1. Granted in Settings before service connects -> PERMITTED_NOT_RUNNING.
            snapshot = snapshot.copy(accessibilityGranted = true)
            vm.refreshPermissions()
            val awaitingBind = stream.awaitNext {
                it.readiness.accessibility == AccessibilityPermissionCheck.GRANTED &&
                    it.autoPaste == AutoPasteAvailability.PERMITTED_NOT_RUNNING
            }
            assertEquals(AutoPasteAvailability.PERMITTED_NOT_RUNNING, awaitingBind.autoPaste)

            // 2. Service binds and arms UNCLEAN marker -> LIVE.
            PasteAccessibilityService.lifecycle.connected()
            PasteAccessibilityService.lifecycle.recorded(LastServiceStop.UNCLEAN)
            val live = stream.awaitNext { it.autoPaste == AutoPasteAvailability.LIVE }
            assertEquals(AutoPasteAvailability.LIVE, live.autoPaste)

            // 3. Service dies while Android setting still names us (unbound + UNCLEAN + permission GRANTED) -> PERMITTED_NOT_RUNNING.
            PasteAccessibilityService.lifecycle.withdrawing()
            PasteAccessibilityService.lifecycle.recorded(LastServiceStop.UNCLEAN)
            val crashedWhileEnabled = stream.awaitNext { it.autoPaste == AutoPasteAvailability.PERMITTED_NOT_RUNNING }
            assertEquals(AutoPasteAvailability.PERMITTED_NOT_RUNNING, crashedWhileEnabled.autoPaste)

            // 4. Android revokes setting after unclean stop -> SWITCHED_OFF_UNEXPECTEDLY.
            snapshot = snapshot.copy(accessibilityGranted = false, accessibilityShortcutOn = true)
            vm.refreshPermissions()
            val switchedOff = stream.awaitNext { it.autoPaste == AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY }
            assertEquals(AccessibilityPermissionCheck.REVOKED, switchedOff.readiness.accessibility)
            assertTrue(switchedOff.readiness.accessibilityShortcutOn)

            // 5. Clean stop marker turns that back to ordinary NOT_PERMITTED.
            PasteAccessibilityService.lifecycle.recorded(LastServiceStop.CLEAN)
            val cleanOff = stream.awaitNext { it.autoPaste == AutoPasteAvailability.NOT_PERMITTED }
            assertEquals(AutoPasteAvailability.NOT_PERMITTED, cleanOff.autoPaste)

            // 6. User re-enables accessibility, disables shortcut, and service reconnects -> PERMITTED_NOT_RUNNING -> LIVE.
            snapshot = snapshot.copy(accessibilityGranted = true, accessibilityShortcutOn = false)
            vm.refreshPermissions()
            stream.awaitNext { it.autoPaste == AutoPasteAvailability.PERMITTED_NOT_RUNNING }

            PasteAccessibilityService.lifecycle.connected()
            val recovered = stream.awaitNext { it.autoPaste == AutoPasteAvailability.LIVE }
            assertFalse(recovered.readiness.accessibilityShortcutOn)
            assertEquals(AccessibilityPermissionCheck.GRANTED, recovered.readiness.accessibility)
        } finally {
            stream.collector.cancel()
        }
    }

    /** Updating verified models and refreshing permissions remain orthogonal in both directions. */
    @Test
    fun modelUpdatesPreservePermissionsAndPermissionRefreshesPreserveModels() = runBlocking {
        val vm = viewModel()
        val stream = StateStream(vm, this)
        try {
            stream.awaitNext { it.loaded }
            snapshot = snapshot.copy(
                microphoneGranted = true,
                notificationsGranted = true,
                accessibilityGranted = true,
                accessibilityShortcutOn = false,
                batteryUnrestricted = true,
            )
            vm.refreshPermissions()
            stream.awaitNext { it.readiness.microphoneGranted }

            vm.updateVerifiedModels(readyModels())
            val afterModels = stream.awaitNext { it.readiness.modelsChecked }
            assertTrue(afterModels.readiness.microphoneGranted)
            assertTrue(afterModels.readiness.notificationsGranted)
            assertEquals(AccessibilityPermissionCheck.GRANTED, afterModels.readiness.accessibility)
            assertEquals(true, afterModels.readiness.batteryUnrestricted)
            assertTrue(afterModels.readiness.coreReady)

            snapshot = snapshot.copy(microphoneGranted = false, batteryUnrestricted = false)
            vm.refreshPermissions()
            val afterRevoke = stream.awaitNext { !it.readiness.microphoneGranted }
            assertTrue(afterRevoke.readiness.modelsChecked)
            assertTrue(afterRevoke.readiness.speechModelReady)
            assertTrue(afterRevoke.readiness.polishModelReady)
            assertEquals(setOf(SpeechEngine.PARAKEET), afterRevoke.readiness.speechEnginesReady)
            assertFalse(afterRevoke.readiness.coreReady)
        } finally {
            stream.collector.cancel()
        }
    }

    /** Factory constructs ReadinessViewModel and rejects unrelated ViewModel classes. */
    @Test
    fun factoryCreatesReadinessViewModelAndRejectsOtherTypes() {
        val factory = ReadinessViewModel.Factory(appContext)
        val built = factory.create(ReadinessViewModel::class.java)
        created += built
        assertEquals(ReadinessViewModel::class.java, built::class.java)

        class UnrelatedViewModel : ViewModel()
        val thrown = runCatching { factory.create(UnrelatedViewModel::class.java) }.exceptionOrNull()
        assertTrue("Factory must reject non-ReadinessViewModel", thrown is IllegalArgumentException)
    }
}
