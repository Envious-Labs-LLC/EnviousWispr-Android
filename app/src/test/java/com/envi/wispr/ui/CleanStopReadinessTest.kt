package com.envi.wispr.ui

import com.envi.wispr.paste.AccessibilityPermissionCheck
import com.envi.wispr.paste.AutoPasteAvailability
import com.envi.wispr.paste.AutoPasteReadiness
import com.envi.wispr.paste.LastServiceStop
import com.envi.wispr.paste.PasteLifecycle
import com.envi.wispr.paste.StopMarkerState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * PRODUCT OUTCOME + DRIFT GUARD (#622 Part 2).
 *
 * Product Outcome rows protect the clean-stop readiness predicate (`isCleanAutoPasteStop`) across its
 * full 30-cell input space and its live flow join (`observeReadinessState`): when they fail, either
 * returning clean-stop users fail to receive the calm recovery card, or first-time/cold-start/bound
 * users are falsely shown returning-user recovery guidance.
 *
 * Drift Guard row (`permissionsPageAndViewModelWireCleanStopState`) pins that `ReadinessViewModel`
 * and `PermissionsPage` stay wired to those helpers, because Android ViewModel/Compose plumbing is
 * unreachable from JVM tests.
 */
class CleanStopReadinessTest {

    @Test
    fun onlyVerifiedRevokedUnboundCleanStopQualifiesAcrossFullTruthTable() {
        val markers = listOf(
            StopMarkerState.Loading,
            StopMarkerState.Unavailable,
        ) + LastServiceStop.entries.map { StopMarkerState.Available(it) }

        var casesChecked = 0
        for (permission in AccessibilityPermissionCheck.entries) {
            for (bound in listOf(false, true)) {
                for (marker in markers) {
                    val expected = permission == AccessibilityPermissionCheck.REVOKED &&
                        !bound &&
                        marker == StopMarkerState.Available(LastServiceStop.CLEAN)
                    assertEquals(
                        "permission=$permission bound=$bound marker=$marker",
                        expected,
                        isCleanAutoPasteStop(permission, PasteLifecycle(bound = bound, marker = marker)),
                    )
                    casesChecked++
                }
            }
        }
        assertEquals("all 3 x 2 x 5 combinations must be exercised", 30, casesChecked)
    }

    /**
     * One subscribed observer follows permission, binding, and marker transitions through
     * `observeReadinessState` paired with `AutoPasteReadiness.observe`.
     * REVERT: stop observing `lifecycle` in `observeReadinessState`, or drop the `UNCHECKED`/`bound` guard.
     */
    @Test
    fun oneObserverFollowsCleanStopTransitionsLiveWithoutFalsePositiveOnUnchecked() = runBlocking {
        val readiness = MutableStateFlow(
            AppReadiness(
                microphoneGranted = true,
                speechModelReady = true,
                polishModelReady = true,
                modelsChecked = true,
            ),
        )
        val lifecycle = MutableStateFlow(PasteLifecycle())
        val autoPaste = AutoPasteReadiness.observe(
            permission = readiness.map { it.accessibility },
            lifecycle = lifecycle,
        )
        val emissions = Channel<ReadinessUiState>(Channel.UNLIMITED)
        val observer = launch(start = CoroutineStart.UNDISPATCHED) {
            observeReadinessState(readiness, autoPaste, lifecycle).collect { emissions.send(it) }
        }
        suspend fun awaitState(predicate: (ReadinessUiState) -> Boolean): ReadinessUiState =
            withTimeout(5_000) {
                var match: ReadinessUiState? = null
                while (match == null) {
                    val item = emissions.receive()
                    if (predicate(item)) match = item
                }
                match
            }

        // Initial emission: permission UNCHECKED, marker Loading -> never clean-stop.
        val initial = withTimeout(5_000) { emissions.receive() }
        assertTrue(initial.loaded)
        assertEquals(AutoPasteAvailability.NOT_PERMITTED, initial.autoPaste)
        assertFalse(initial.readiness.autoPasteStoppedCleanly)

        // Marker loads CLEAN while permission is still UNCHECKED -> must stay false.
        lifecycle.update { it.copy(marker = StopMarkerState.Available(LastServiceStop.CLEAN)) }
        val loadedWhileUnchecked = withTimeout(5_000) { emissions.receive() }
        assertEquals(AutoPasteAvailability.NOT_PERMITTED, loadedWhileUnchecked.autoPaste)
        assertFalse(
            "an UNCHECKED permission with a loaded CLEAN marker must never trigger clean-stop recovery",
            loadedWhileUnchecked.readiness.autoPasteStoppedCleanly,
        )

        // Permission check answers REVOKED -> verified clean stop activates!
        readiness.update {
            it.withPermissionFacts(
                microphoneGranted = true,
                notificationsGranted = false,
                accessibility = AccessibilityPermissionCheck.REVOKED,
                accessibilityShortcutOn = true,
                batteryUnrestricted = false,
            )
        }
        val cleanStop = awaitState { it.readiness.accessibility == AccessibilityPermissionCheck.REVOKED }
        assertEquals(AutoPasteAvailability.NOT_PERMITTED, cleanStop.autoPaste)
        assertTrue(cleanStop.readiness.autoPasteStoppedCleanly)
        assertTrue(cleanStop.readiness.accessibilityShortcutOn)
        assertEquals(false, cleanStop.readiness.batteryUnrestricted)

        // Service connects while marker still reads CLEAN (before arm) -> bound=true clears clean stop.
        lifecycle.update { it.copy(bound = true) }
        val boundWithStaleClean = awaitState { !it.readiness.autoPasteStoppedCleanly }
        assertEquals(AutoPasteAvailability.NOT_PERMITTED, boundWithStaleClean.autoPaste)
        assertFalse(boundWithStaleClean.readiness.autoPasteStoppedCleanly)

        // Permission refreshes GRANTED -> LIVE, clean-stop stays false.
        readiness.update {
            it.withPermissionFacts(
                microphoneGranted = true,
                notificationsGranted = false,
                accessibility = AccessibilityPermissionCheck.GRANTED,
                accessibilityShortcutOn = false,
                batteryUnrestricted = true,
            )
        }
        val live = awaitState { it.autoPaste == AutoPasteAvailability.LIVE }
        assertFalse(live.readiness.autoPasteStoppedCleanly)

        // Orderly stop: withdrawing() -> Unavailable, then recorded(CLEAN), then permission REVOKED.
        lifecycle.value = PasteLifecycle(bound = false, marker = StopMarkerState.Unavailable)
        val withdrawing = awaitState { it.autoPaste == AutoPasteAvailability.PERMITTED_NOT_RUNNING }
        assertFalse(withdrawing.readiness.autoPasteStoppedCleanly)

        lifecycle.value = PasteLifecycle(bound = false, marker = StopMarkerState.Available(LastServiceStop.CLEAN))
        readiness.update {
            it.withPermissionFacts(
                microphoneGranted = true,
                notificationsGranted = false,
                accessibility = AccessibilityPermissionCheck.REVOKED,
                accessibilityShortcutOn = false,
                batteryUnrestricted = false,
            )
        }
        val cleanStopAgain = awaitState {
            it.autoPaste == AutoPasteAvailability.NOT_PERMITTED && it.readiness.autoPasteStoppedCleanly
        }
        assertTrue(cleanStopAgain.readiness.autoPasteStoppedCleanly)

        // Marker transitions to NEVER or Unavailable -> reverts to first-time / fallback false.
        lifecycle.value = PasteLifecycle(bound = false, marker = StopMarkerState.Available(LastServiceStop.NEVER))
        val neverStop = awaitState { !it.readiness.autoPasteStoppedCleanly }
        assertEquals(AutoPasteAvailability.NOT_PERMITTED, neverStop.autoPaste)
        assertFalse(neverStop.readiness.autoPasteStoppedCleanly)

        // Marker transitions to UNCLEAN -> SWITCHED_OFF_UNEXPECTEDLY, clean-stop remains false.
        lifecycle.value = PasteLifecycle(bound = false, marker = StopMarkerState.Available(LastServiceStop.UNCLEAN))
        val uncleanStop = awaitState { it.autoPaste == AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY }
        assertFalse(uncleanStop.readiness.autoPasteStoppedCleanly)

        observer.cancel()
    }

    /** DRIFT GUARD: pins that ReadinessViewModel and PermissionsPage pass the clean-stop state through. */
    @Test
    fun permissionsPageAndViewModelWireCleanStopState() {
        val viewModel = readMain("ui/ReadinessViewModel.kt")
        val pages = readMain("ui/SettingsPages.kt")
        assertTrue(
            "ReadinessViewModel.state must derive autoPasteStoppedCleanly through observeReadinessState with lifecycle.current",
            viewModel.contains("observeReadinessState(\n        readiness = readiness,\n        autoPaste = autoPaste,\n        lifecycle = PasteAccessibilityService.lifecycle.current,\n    )"),
        )
        assertTrue(
            "PermissionsPage must pass readiness.autoPasteStoppedCleanly into autoPasteRowSubtitle",
            pages.contains("subtitle = autoPasteRowSubtitle(autoPaste, readiness.autoPasteStoppedCleanly),"),
        )
    }

    private fun readMain(relativePath: String): String {
        val candidates = listOf(
            File("src/main/java/com/envi/wispr/$relativePath"),
            File("app/src/main/java/com/envi/wispr/$relativePath"),
        )
        return candidates.firstOrNull { it.isFile && it.length() > 0L }?.readText()
            ?: throw AssertionError("$relativePath was not found from ${File(".").absolutePath}")
    }
}
