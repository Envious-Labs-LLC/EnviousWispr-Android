package com.envi.wispr.ui

import android.app.Notification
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
 * verifies [DictationSessionService.onTimeout], [TimedOutServiceTracker], [shouldStartSessionForeground],
 * [promoteSessionForegroundIfNotTimedOut], [handleSessionForegroundTimeout], and
 * [DictationSessionCoordinator.onForegroundTimeout] demote out of foreground immediately, route
 * subsequent START/TOGGLE commands off `startForegroundService()` while the timed-out instance is still
 * running, preserve active words without re-promoting, and pin [AccessibilityGuideActivity]'s
 * edge-to-edge, predictive-back, and manifest `configChanges` invariants.
 */
class DictationSessionTimeoutTest {
    private val rig = DictationSessionRig()

    private class FakePlatform(override var currentType: Int = 0) : ForegroundPlatform {
        var starts = 0
        var updates = 0
        override fun start(notification: Notification, type: Int) {
            starts++
            currentType = type
        }
        override fun update(notification: Notification) {
            updates++
        }
    }

    @After
    fun tearDown() = rig.close()

    private fun startAndGoLive(coordinator: DictationSessionCoordinator) {
        coordinator.onCreated()
        rig.command(coordinator, DictationSessionService.ACTION_START)
        rig.surface.awaitShown()
    }

    /** Boundary: timeout marks the instance before demotion and coordinator delegation, and clears on destroy. */
    @Test
    fun timeoutHandlerMarksInstanceBeforeDemotingAndDelegatingToCoordinator() {
        val tracker = TimedOutServiceTracker()
        val instance = Any()
        val events = mutableListOf<String>()
        handleSessionForegroundTimeout(
            instance = instance,
            startId = 7,
            fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            demoteForeground = {
                assertTrue("instance must already be marked timed out during demotion", tracker.isTimedOut(instance))
                events += "demote"
            },
            onCoordinatorTimeout = {
                assertTrue("instance must remain marked timed out during coordinator callback", tracker.isTimedOut(instance))
                events += "coordinator"
            },
            stopService = { events += "stop" },
            tracker = tracker,
        )
        assertEquals(listOf("demote", "coordinator"), events)
        assertTrue(tracker.hasTimedOutInstance())

        tracker.clear(instance)
        assertFalse(tracker.isTimedOut(instance))
        assertFalse(tracker.hasTimedOutInstance())
    }

    /** Boundary: START and TOGGLE bypass startForegroundService while a timed-out instance is still running. */
    @Test
    fun startAndToggleUseBackgroundStartWhileTimedOutInstanceLivesAndResumeForegroundAfterDestroy() {
        val tracker = TimedOutServiceTracker()
        val firstInstance = Any()
        val secondInstance = Any()

        assertTrue(shouldStartSessionForeground(DictationSessionService.ACTION_START, tracker))
        assertTrue(shouldStartSessionForeground(DictationSessionService.ACTION_TOGGLE, tracker))
        assertFalse(shouldStartSessionForeground(DictationSessionService.ACTION_STOP, tracker))
        assertFalse(shouldStartSessionForeground(DictationSessionService.ACTION_CANCEL, tracker))

        tracker.markTimedOut(firstInstance)
        assertFalse("START must not arm fgRequired on a timed-out running instance",
            shouldStartSessionForeground(DictationSessionService.ACTION_START, tracker))
        assertFalse("TOGGLE must not arm fgRequired on a timed-out running instance",
            shouldStartSessionForeground(DictationSessionService.ACTION_TOGGLE, tracker))

        // Instance-scoped clearing: destroying an unrelated older instance cannot clear a live timed-out one.
        tracker.markTimedOut(secondInstance)
        tracker.clear(firstInstance)
        assertFalse(tracker.isTimedOut(firstInstance))
        assertTrue(tracker.isTimedOut(secondInstance))
        assertFalse(shouldStartSessionForeground(DictationSessionService.ACTION_START, tracker))

        tracker.clear(secondInstance)
        assertTrue(shouldStartSessionForeground(DictationSessionService.ACTION_START, tracker))
        assertTrue(shouldStartSessionForeground(DictationSessionService.ACTION_TOGGLE, tracker))
    }

    /** Boundary: a timed-out instance never calls startForeground or updates notifications on promotion. */
    @Test
    fun timedOutPromotionSkipsPlatformCallsForProcessingAndRefusesFreshStart() {
        val platform = FakePlatform(0)
        val notification = Notification()

        assertEquals(
            ForegroundPromotion.BACKGROUND_CONTINUATION,
            promoteSessionForegroundIfNotTimedOut(platform, processing = true, timedOut = true) { notification },
        )
        assertEquals(
            ForegroundPromotion.REFUSED,
            promoteSessionForegroundIfNotTimedOut(platform, processing = false, timedOut = true) { notification },
        )
        assertEquals(0, platform.starts)
        assertEquals(0, platform.updates)

        assertEquals(
            ForegroundPromotion.ACTIVE,
            promoteSessionForegroundIfNotTimedOut(platform, processing = true, timedOut = false) { notification },
        )
        assertEquals(1, platform.starts)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, platform.currentType)
    }

    /** Boundary (#709 x #739): queued foreground commands on a timed-out Service never re-promote or repost. */
    @Test
    fun ensureForegroundForCommandSkipsStartAndUpdateWhenTimedOut() {
        val notification = Notification()
        for (currentType in listOf(0, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)) {
            for (hasAdmittedTake in listOf(false, true)) {
                val platform = FakePlatform(currentType)
                var notificationCalls = 0
                var fallbackCalls = 0
                val admitted = ensureForegroundForCommand(
                    platform = platform,
                    hasAdmittedTake = hasAdmittedTake,
                    isProcessing = hasAdmittedTake,
                    notification = { notificationCalls++; notification },
                    fallbackNotification = { fallbackCalls++; notification },
                    timedOut = true,
                )
                assertEquals(
                    "timed-out ensureForegroundForCommand must admit only an existing take (type=$currentType, admitted=$hasAdmittedTake)",
                    hasAdmittedTake,
                    admitted,
                )
                assertEquals(0, platform.starts)
                assertEquals(0, platform.updates)
                assertEquals(0, notificationCalls)
                assertEquals(0, fallbackCalls)
            }
        }
        val activePlatform = FakePlatform(0)
        assertTrue(
            ensureForegroundForCommand(
                platform = activePlatform,
                hasAdmittedTake = false,
                isProcessing = false,
                notification = { notification },
                timedOut = false,
            ),
        )
        assertEquals(1, activePlatform.starts)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, activePlatform.currentType)
    }

    /** Boundary: without an initialized coordinator, timeout marks, demotes, and stops the Service immediately. */
    @Test
    fun timeoutHandlerStopsImmediatelyWhenCoordinatorIsNotInitialized() {
        val tracker = TimedOutServiceTracker()
        val instance = Any()
        val events = mutableListOf<String>()
        handleSessionForegroundTimeout(
            instance = instance,
            startId = 3,
            fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            demoteForeground = { events += "demote" },
            onCoordinatorTimeout = null,
            stopService = { events += "stop" },
            tracker = tracker,
        )
        assertEquals(listOf("demote", "stop"), events)
        assertTrue(tracker.isTimedOut(instance))
    }

    /** Failure/Defect: if foreground demotion itself throws, fall back to stopSelf() so the OS never crashes the app. */
    @Test
    fun timeoutHandlerStopsServiceIfDemotionThrows() {
        val tracker = TimedOutServiceTracker()
        val instance = Any()
        val events = mutableListOf<String>()
        handleSessionForegroundTimeout(
            instance = instance,
            startId = 5,
            fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            demoteForeground = {
                events += "demote-threw"
                throw IllegalStateException("synthetic stopForeground failure")
            },
            onCoordinatorTimeout = { events += "coordinator" },
            stopService = { events += "stop" },
            tracker = tracker,
        )
        assertEquals(listOf("demote-threw", "stop"), events)
        assertTrue(tracker.isTimedOut(instance))
    }

    /** Product Outcome: a dataSync FGS timeout mid-ASR keeps processing and survives a busy retry without losing words. */
    @Test
    fun timeoutDuringAsrProcessingStillDeliversAfterBusyRetryAndStopsCleanly() {
        val coordinator = rig.coordinator()
        startAndGoLive(coordinator)
        rig.command(coordinator, DictationSessionService.ACTION_STOP)
        val speechListener = rig.speech.awaitRequest()

        rig.onMain { coordinator.onForegroundTimeout(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) }
        assertFalse("active processing take is not killed immediately on timeout", rig.host.events.contains("stopSelf"))

        // User retries START/TOGGLE while timed-out take is still processing: busy path leaves processing intact.
        rig.command(coordinator, DictationSessionService.ACTION_START)
        rig.command(coordinator, DictationSessionService.ACTION_TOGGLE)
        assertFalse("busy commands while processing must not stop active take", rig.host.events.contains("stopSelf"))

        speechListener.onResult("kept after timeout")
        rig.polish.awaitRequest { "timeout interrupted polish" }
        rig.polish.listener!!.onOutcome(rig.polish.outcome("Kept after timeout."))

        assertEquals(TerminalReason.COMPLETED, rig.endings.awaitOne())
        rig.host.awaitStopped()
        assertEquals(listOf(1L to "Kept after timeout."), rig.insertion.pastes.toList())
        rig.awaitHistoryIdle()
        assertEquals("Kept after timeout.", rig.dao.rows.values.single().finalText)
    }

    /** Product Outcome: a timeout during RECORDING stops capture cleanly and preserves already-spoken words. */
    @Test
    fun timeoutDuringRecordingStopsAndDeliversAlreadySpokenWords() {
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
    }

    /** Invariant: a timeout while IDLE stops immediately, refuses later START, and re-issues stopSelf if raced. */
    @Test
    fun timeoutWhileIdleStopsImmediatelyRefusesLaterStartAndReStopsOnRace() {
        var admissions = 0
        val coordinator = rig.coordinator(admit = { _, _ -> admissions++; null })
        coordinator.onCreated()

        rig.onMain { coordinator.onForegroundTimeout(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) }
        rig.host.awaitStopped()
        val stopsBeforeRace = rig.host.events.count { it == "stopSelf" }

        rig.command(coordinator, DictationSessionService.ACTION_START)
        rig.command(coordinator, DictationSessionService.ACTION_TOGGLE)
        assertEquals("timed-out idle owner must never admit a later take", 0, admissions)
        assertTrue(rig.capture.events.isEmpty())
        assertEquals("late commands racing onDestroy must re-issue stopSelf", stopsBeforeRace + 2, rig.host.events.count { it == "stopSelf" })
    }

    /** Invariant: a late command after finishSession() requested stopSelf() re-issues stopSelf() so teardown cannot stall. */
    @Test
    fun lateCommandAfterFinishSessionReIssuesStopSelf() {
        val coordinator = rig.coordinator()
        startAndGoLive(coordinator)
        rig.command(coordinator, DictationSessionService.ACTION_STOP)
        rig.speech.awaitRequest().onResult("done")
        rig.polish.awaitRequest { "polish missing" }
        rig.polish.listener!!.onOutcome(rig.polish.outcome("Done."))

        assertEquals(TerminalReason.COMPLETED, rig.endings.awaitOne())
        rig.host.awaitStopped()
        val stopsBeforeRace = rig.host.events.count { it == "stopSelf" }

        rig.command(coordinator, DictationSessionService.ACTION_START)
        rig.command(coordinator, DictationSessionService.ACTION_TOGGLE)
        assertEquals("late commands racing onDestroy must re-issue stopSelf", stopsBeforeRace + 2, rig.host.events.count { it == "stopSelf" })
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

    /** Drift Guard: DictationSessionService consolidates timeout gating at sendCommand, promote, notification, onTimeout, and onDestroy. */
    @Test
    fun dictationSessionServiceWiresTimeoutBoundaryAcrossCommandPromotionNotificationAndDestroy() {
        val service = File("src/main/java/com/envi/wispr/ui/DictationSessionService.kt").readText()
        val sendCommand = service.substringAfter("internal fun sendCommand(").substringBefore("\n        }\n")
        assertTrue("sendCommand must gate startForegroundService via shouldStartSessionForeground",
            sendCommand.contains("shouldStartSessionForeground(action)"))

        val promote = service.substringAfter("private fun promoteToForeground(").substringBefore("\n    private fun updateNotification(")
        assertTrue("promoteToForeground must delegate to promoteSessionForegroundIfNotTimedOut",
            promote.contains("promoteSessionForegroundIfNotTimedOut(") && promote.contains("timedOutSessionServices.isTimedOut(this)"))

        val update = service.substringAfter("private fun updateNotification(").substringBefore("\n    private fun sessionNotification(")
        assertTrue("updateNotification must return early when timedOutSessionServices.isTimedOut(this)",
            update.contains("if (timedOutSessionServices.isTimedOut(this)) return"))

        val onStartCommand = service.substringAfter("override fun onStartCommand(").substringBefore("\n    override fun onBind(")
        assertTrue("onStartCommand must pass timedOut = timedOutSessionServices.isTimedOut(this) to ensureForegroundForCommand",
            onStartCommand.contains("ensureForegroundForCommand(") && onStartCommand.contains("timedOut = timedOutSessionServices.isTimedOut(this)"))

        assertTrue("DictationSessionService must override onTimeout(startId: Int, fgsType: Int)",
            service.contains("override fun onTimeout(startId: Int, fgsType: Int)"))
        val onTimeout = service.substringAfter("override fun onTimeout(startId: Int, fgsType: Int) {").substringBefore("\n    }\n")
        assertTrue("onTimeout must pass instance = this to handleSessionForegroundTimeout",
            onTimeout.contains("handleSessionForegroundTimeout(") && onTimeout.contains("instance = this"))
        assertTrue("onTimeout must call stopForeground(STOP_FOREGROUND_REMOVE)", onTimeout.contains("stopForeground(STOP_FOREGROUND_REMOVE)"))
        assertTrue("onTimeout must forward to coordinator.onForegroundTimeout(fgsType)", onTimeout.contains("coordinator.onForegroundTimeout(fgsType)"))
        assertTrue("onTimeout must provide stopSelf() fallback", onTimeout.contains("stopSelf()"))
        assertFalse("onTimeout must not invoke API 35 super.onTimeout unguarded under minSdk 33", onTimeout.contains("super.onTimeout("))

        val destroy = service.substringAfter("override fun onDestroy() {").substringBefore("\n    }\n")
        val dismissIdx = destroy.indexOf("DictationNotificationController.dismiss(this)")
        val clearIdx = destroy.indexOf("timedOutSessionServices.clear(this)")
        val superIdx = destroy.indexOf("super.onDestroy()")
        assertTrue("onDestroy must clear timedOutSessionServices after dismiss and before super.onDestroy: $destroy",
            dismissIdx in 0 until clearIdx && clearIdx < superIdx)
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
