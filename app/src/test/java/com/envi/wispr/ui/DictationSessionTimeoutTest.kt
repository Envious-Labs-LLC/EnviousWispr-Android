package com.envi.wispr.ui

import android.content.pm.ServiceInfo
import com.envi.wispr.audio.AudioCaptureService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Harness Contract & Drift Guard (API 35+ FGS timeout, predictive back, edge-to-edge, PiP configChanges):
 * verifies [DictationSessionService.onTimeout], [handleSessionForegroundTimeout], and
 * [DictationSessionCoordinator.onForegroundTimeout] demote out of foreground immediately without dropping
 * active words or re-promoting a timed-out FGS type, and pins [AccessibilityGuideActivity]'s edge-to-edge,
 * predictive-back, and manifest `configChanges` invariants.
 */
class DictationSessionTimeoutTest {
    private val rig = DictationSessionRig()

    @After
    fun tearDown() = rig.close()

    private fun startAndGoLive(coordinator: DictationSessionCoordinator) {
        coordinator.onCreated()
        rig.command(coordinator, DictationSessionService.ACTION_START)
        rig.surface.awaitShown()
    }

    /** Boundary: synchronous foreground demotion runs before coordinator delegation. */
    @Test
    fun timeoutHandlerDemotesForegroundBeforeDelegatingToCoordinator() {
        val events = mutableListOf<String>()
        handleSessionForegroundTimeout(
            startId = 7,
            fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            demoteForeground = { events += "demote" },
            onCoordinatorTimeout = { events += "coordinator" },
            stopService = { events += "stop" },
        )
        assertEquals(listOf("demote", "coordinator"), events)
    }

    /** Boundary: without an initialized coordinator, timeout demotes and stops the Service immediately. */
    @Test
    fun timeoutHandlerStopsImmediatelyWhenCoordinatorIsNotInitialized() {
        val events = mutableListOf<String>()
        handleSessionForegroundTimeout(
            startId = 3,
            fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            demoteForeground = { events += "demote" },
            onCoordinatorTimeout = null,
            stopService = { events += "stop" },
        )
        assertEquals(listOf("demote", "stop"), events)
    }

    /** Failure/Defect: if foreground demotion itself throws, fall back to stopSelf() so the OS never crashes the app. */
    @Test
    fun timeoutHandlerStopsServiceIfDemotionThrows() {
        val events = mutableListOf<String>()
        handleSessionForegroundTimeout(
            startId = 5,
            fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            demoteForeground = {
                events += "demote-threw"
                throw IllegalStateException("synthetic stopForeground failure")
            },
            onCoordinatorTimeout = { events += "coordinator" },
            stopService = { events += "stop" },
        )
        assertEquals(listOf("demote-threw", "stop"), events)
    }

    /** Product Outcome: a dataSync FGS timeout mid-ASR keeps processing in background and delivers words without loss. */
    @Test
    fun timeoutDuringAsrProcessingStillDeliversAndStopsCleanly() {
        val coordinator = rig.coordinator()
        startAndGoLive(coordinator)
        rig.command(coordinator, DictationSessionService.ACTION_STOP)
        val speechListener = rig.speech.awaitRequest()

        rig.onMain { coordinator.onForegroundTimeout(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) }
        assertFalse("active processing take is not killed immediately on timeout", rig.host.events.contains("stopSelf"))

        speechListener.onResult("kept after timeout")
        rig.polish.awaitRequest { "timeout interrupted polish" }
        rig.polish.listener!!.onOutcome(rig.polish.outcome("Kept after timeout."))

        assertEquals(TerminalReason.COMPLETED, rig.endings.awaitOne())
        rig.host.awaitStopped()
        assertEquals(listOf(1L to "Kept after timeout."), rig.insertion.pastes.toList())
        rig.awaitHistoryIdle()
        assertEquals("Kept after timeout.", rig.dao.rows.values.single().finalText)
    }

    /** Product Outcome: a timeout while waiting for capture close does not re-promote DATA_SYNC and still delivers words. */
    @Test
    fun timeoutBeforeCaptureEndingSkipsDataSyncRePromotionAndDeliversWords() {
        val coordinator = rig.coordinator()
        startAndGoLive(coordinator)
        val endingGate = CountDownLatch(1)
        rig.capture.endingGate = endingGate
        try {
            rig.command(coordinator, DictationSessionService.ACTION_STOP)
            rig.capture.awaitStopRequested()

            rig.onMain { coordinator.onForegroundTimeout(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) }
            endingGate.countDown()

            rig.speech.awaitRequest().onResult("captured before timeout")
            rig.polish.awaitRequest { "timeout blocked polish after capture close" }
            rig.polish.listener!!.onOutcome(rig.polish.outcome("Captured before timeout."))

            assertEquals(TerminalReason.COMPLETED, rig.endings.awaitOne())
            rig.host.awaitStopped()
            assertEquals(listOf(1L to "Captured before timeout."), rig.insertion.pastes.toList())
            assertFalse("must not re-promote DATA_SYNC after onTimeout", rig.host.events.contains("foreground:true"))
        } finally {
            endingGate.countDown()
        }
    }

    /** Product Outcome: a timeout during RECORDING stops capture cleanly and preserves already-spoken words without re-promoting. */
    @Test
    fun timeoutDuringRecordingStopsAndDeliversAlreadySpokenWordsWithoutRePromotion() {
        val coordinator = rig.coordinator()
        startAndGoLive(coordinator)

        rig.onMain { coordinator.onForegroundTimeout(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) }
        rig.capture.awaitStopRequested()
        rig.speech.awaitRequest().onResult("spoken before timeout")
        rig.polish.awaitRequest { "recording timeout did not reach polish" }
        rig.polish.listener!!.onOutcome(rig.polish.outcome("Spoken before timeout."))

        assertEquals(TerminalReason.COMPLETED, rig.endings.awaitOne())
        rig.host.awaitStopped()
        assertEquals(listOf(1L to "Spoken before timeout."), rig.insertion.pastes.toList())
        assertFalse("must not re-promote DATA_SYNC after timeout", rig.host.events.contains("foreground:true"))
        assertFalse("must not re-post processing notification after timeout", rig.host.events.contains("processing-notification"))
    }

    /** Invariant: a timeout while IDLE stops immediately and closes admission on the dying instance. */
    @Test
    fun timeoutWhileIdleStopsImmediatelyAndRefusesLaterStart() {
        var admissions = 0
        val coordinator = rig.coordinator(admit = { _, _ -> admissions++; null })
        coordinator.onCreated()

        rig.onMain { coordinator.onForegroundTimeout(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) }
        rig.host.awaitStopped()

        rig.command(coordinator, DictationSessionService.ACTION_START)
        assertEquals("timed-out idle owner must never admit a later take", 0, admissions)
        assertTrue(rig.capture.events.isEmpty())
    }

    /** Invariant: a timeout while STARTING tears down immediately, commits INTERRUPTED_STARTING, and blocks late live publication. */
    @Test
    fun timeoutWhileStartingTearsDownImmediatelyAndBlocksLateLive() {
        rig.capture.liveStateAfterStart = AudioCaptureService.LIVE_WAITING
        val coordinator = rig.coordinator()
        coordinator.onCreated()
        rig.command(coordinator, DictationSessionService.ACTION_START)
        rig.capture.awaitStarted()

        val startedTakeId = rig.capture.currentTakeId
        rig.onMain { coordinator.onForegroundTimeout(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) }
        assertEquals(TerminalReason.INTERRUPTED_STARTING, rig.endings.awaitOne())
        rig.host.awaitStopped()
        assertTrue("surface must be hidden on starting timeout", rig.surface.events.contains("hide"))

        rig.capture.pushLive(startedTakeId)
        rig.capture.settle()
        rig.awaitHistoryIdle()
        assertTrue("late live after starting timeout must not insert a draft row", rig.dao.rows.isEmpty())
    }

    /** Invariant: a timeout during CANCELLING lets the cancel finish and discard its draft instead of leaving an interrupted card. */
    @Test
    fun timeoutDuringCancellingLetsCancelDiscardDraftCleanly() {
        val coordinator = rig.coordinator()
        startAndGoLive(coordinator)
        val endingGate = CountDownLatch(1)
        rig.capture.endingGate = endingGate
        try {
            rig.command(coordinator, DictationSessionService.ACTION_CANCEL)
            rig.capture.awaitStopRequested()

            rig.onMain { coordinator.onForegroundTimeout(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) }
            assertFalse("pending cancel finishes naturally after demotion", rig.host.events.contains("stopSelf"))

            endingGate.countDown()
            assertEquals(TerminalReason.CANCELLED_RECORDING, rig.endings.awaitOne())
            rig.host.awaitStopped()
            rig.awaitHistoryIdle()
            assertTrue("cancelled draft must be discarded, not marked interrupted", rig.dao.rows.isEmpty())
        } finally {
            endingGate.countDown()
        }
    }

    /** Drift Guard: DictationSessionService overrides API 35 onTimeout(startId, fgsType) safely for minSdk 33. */
    @Test
    fun dictationSessionServiceOverridesOnTimeoutAndDemotesWithoutUnguardedSuperCall() {
        val service = File("src/main/java/com/envi/wispr/ui/DictationSessionService.kt").readText()
        assertTrue("DictationSessionService must override onTimeout(startId: Int, fgsType: Int)",
            service.contains("override fun onTimeout(startId: Int, fgsType: Int)"))
        val body = service.substringAfter("override fun onTimeout(startId: Int, fgsType: Int) {").substringBefore("\n    }\n")
        assertTrue("onTimeout must delegate to handleSessionForegroundTimeout", body.contains("handleSessionForegroundTimeout("))
        assertTrue("onTimeout must call stopForeground(STOP_FOREGROUND_REMOVE)", body.contains("stopForeground(STOP_FOREGROUND_REMOVE)"))
        assertTrue("onTimeout must forward to coordinator.onForegroundTimeout(fgsType)", body.contains("coordinator.onForegroundTimeout(fgsType)"))
        assertTrue("onTimeout must provide stopSelf() fallback", body.contains("stopSelf()"))
        assertFalse("onTimeout must not invoke API 35 super.onTimeout unguarded under minSdk 33", body.contains("super.onTimeout("))
    }

    /** Drift Guard: AccessibilityGuideActivity enables edge-to-edge and allows predictive back natively. */
    @Test
    fun accessibilityGuideActivityEnablesEdgeToEdgeAndHasNoUnconditionalBackHandler() {
        val guide = File("src/main/java/com/envi/wispr/ui/AccessibilityGuideActivity.kt").readText()
        val onCreate = guide.substringAfter("override fun onCreate(savedInstanceState: Bundle?) {").substringBefore("\n    }\n")
        assertTrue("AccessibilityGuideActivity.onCreate must call enableEdgeToEdge()", onCreate.contains("enableEdgeToEdge()"))
        assertFalse("AccessibilityGuideActivity must not register an unconditional BackHandler", guide.contains("BackHandler("))
        assertFalse("BackHandler import should be removed when unused", guide.contains("import androidx.activity.compose.BackHandler"))
    }

    /** Drift Guard: AccessibilityGuideActivity manifest configChanges covers PiP, orientation, density, fontScale, and uiMode. */
    @Test
    fun manifestDeclaresFullConfigChangesForAccessibilityGuideActivity() {
        val manifest = File("src/main/AndroidManifest.xml")
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(manifest)
        val activities = doc.getElementsByTagName("activity")
        var configChanges: String? = null
        for (i in 0 until activities.length) {
            val node = activities.item(i)
            val attrs = node.attributes
            val name = attrs.getNamedItemNS("http://schemas.android.com/apk/res/android", "name")?.nodeValue
            if (name == ".ui.AccessibilityGuideActivity") {
                configChanges = attrs.getNamedItemNS("http://schemas.android.com/apk/res/android", "configChanges")?.nodeValue
                break
            }
        }
        val tokens = configChanges.orEmpty().split("|").filter { it.isNotBlank() }.toSet()
        val required = setOf("screenSize", "smallestScreenSize", "screenLayout", "orientation", "density", "fontScale", "uiMode")
        assertTrue("AccessibilityGuideActivity configChanges ($tokens) must include all of $required", tokens.containsAll(required))
    }
}
