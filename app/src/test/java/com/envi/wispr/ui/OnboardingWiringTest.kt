package com.envi.wispr.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** DRIFT GUARD for three founder findings on build 121 (2026-09-14), so a later edit cannot quietly undo them. */
class OnboardingWiringTest {
    private val screenFile = File("src/main/java/com/envi/wispr/ui/OnboardingScreen.kt")
    private val warmUpFile = File("src/main/java/com/envi/wispr/ui/EngineWarmUp.kt")
    private val screen = screenFile.readText()

    @Test
    fun backNeverSkipsSetupAndNeverDismissesIt() {
        val back = screen.substringAfter("BackHandler(").substringBefore("\n    }")
        assertFalse("Back must not dismiss setup", back.contains("onDismiss"))
        assertTrue(back.contains("enabled = onboardingAllowsStepBack(step, stage)"))
        // One screen back: practice to the demo, the demo to the permissions.
        assertTrue(back.contains("OnboardingStage.PRACTICE -> OnboardingStage.DEMO.ordinal"))
        assertTrue(back.contains("OnboardingStage.DEMO -> OnboardingStage.PERMISSIONS.ordinal"))
        // Only explicit "Set up later" actions dismiss, including a shared transfer that setup cannot control.
        assertTrue(screen.contains("if (transfer?.sharedPause == true)"))
        assertTrue(screen.contains("TextButton(onClick = onDismiss,"))
        assertTrue(screen.contains("TextButton(onClick = { leavePermissions(SetupExit.LATER); onDismiss() }"))
        assertEquals("permission or shared pause dismissal", 2, Regex("""\bonDismiss\b""").findAll(screen.substringAfter(") {\n    val model")).count())
    }

    /** Every way off the permissions screen is reported (#642); turning the phone is not one. */
    @Test
    fun everyWayOffThePermissionsScreenIsReported() {
        for (exit in SetupExit.entries) assertEquals("$exit", 1, Regex("SetupExit\\.$exit\\b").findAll(screen).count())
        assertTrue(screen.contains("if (shownStage == OnboardingStage.PERMISSIONS && stage > OnboardingStage.PERMISSIONS)"))
        assertTrue(screen.contains("if (activity?.isChangingConfigurations != true) leavePermissions(SetupExit.AWAY)"))
        for (asked in SetupPermission.entries) assertTrue("$asked", screen.contains("model.permissionReport.ask(SetupPermission.$asked)"))
    }

    @Test
    fun theEnginesWarmWhileThePermissionsAndPracticeScreensShow() {
        val stripped = codeOnly(listOf(screenFile, warmUpFile))
        val screenCode = stripped.getValue(screenFile)
        val warmUpCode = stripped.getValue(warmUpFile)
        assertTrue(screenCode.contains("val permissionsReady = readiness.setupPermissionsReady(autoPaste)"))
        assertTrue(screenCode.contains("val warming = shouldWarmOnboardingEngines(stage, permissionsReady, DeviceTier.current)"))
        // Started and stopped with the app, not only with the screen: Home or the lock releases both.
        assertTrue(screenCode.contains("LifecycleStartEffect(warming, selected)"))
        assertTrue(screenCode.contains("if (warming) model.warmEngines()"))
        assertTrue(screenCode.contains("onStopOrDispose { if (warming) model.coolEngines() }"))
        // Both engines, by binding, in their own processes; the polish load follows the user's policy.
        assertTrue(warmUpCode.contains("EngineBindings.bind(context, EngineBindings.Engine.SPEECH, speech, Context.BIND_AUTO_CREATE, speechEngine = engine)"))
        assertTrue(warmUpCode.contains("EngineBindings.bind(context, EngineBindings.Engine.POLISH, polish, Context.BIND_AUTO_CREATE)"))
        assertTrue(warmUpCode.contains("warmUpWithPolicy(policy)"))
        val stopBody = warmUpCode.substringAfter("fun stop()")
        assertTrue("EngineWarmUp.stop() must unbind speech", stopBody.contains("if (speechBound) EngineBindings.unbind(speech)"))
        assertTrue("EngineWarmUp.stop() must unbind polish", stopBody.contains("if (wasPolishBound) EngineBindings.unbind(polish)"))
    }

    @Test
    fun theDemoPlaysBetweenThePermissionsAndPractice() {
        // "Try dictation" opens the demo; the demo's end and its Skip both open practice.
        assertTrue(screen.contains("SetupButton(\"See how it works\", fill, ready) { onStepChange(OnboardingStage.DEMO.ordinal) }"))
        assertTrue(screen.contains("onStepChange(OnboardingStage.PRACTICE.ordinal)"))
        // Setup calls the button one thing, the founder's word (2026-09-14).
        val copy = Regex("\"[^\"]*\"").findAll(screen).map { it.value }.joinToString("\n")
        assertFalse("setup copy must say bubble, not lips: $copy", copy.contains("lips"))
    }

    @Test
    fun theStoredStepCanReachTheLastStage() {
        val preferences = File("src/main/java/com/envi/wispr/settings/AppPreferences.kt").readText()
        assertTrue(preferences.contains("step.coerceIn(0, OnboardingStage.entries.lastIndex)"))
        assertEquals(OnboardingStage.PRACTICE, OnboardingStage.entries.last())
    }

    @Test
    fun thePermissionsScreenCarriesNoFakeTextBox() {
        assertFalse(screen.contains("Write a message"))
        assertFalse(screen.contains("HowTheLipsWork"))
    }

    @Test
    fun practiceAdmissionUsesStartLifecycleAndMobileDataIsConditional() {
        val viewModelFile = File("src/main/java/com/envi/wispr/ui/OnboardingViewModel.kt")
        val stripped = codeOnly(listOf(screenFile, viewModelFile))
        val screenCode = stripped.getValue(screenFile)
        val viewModelCode = stripped.getValue(viewModelFile)

        assertFalse("OnboardingScreen must not withdraw Practice on ON_PAUSE", screenCode.contains("LifecycleResumeEffect"))
        assertTrue(screenCode.contains("LifecycleStartEffect(stage)"))
        assertTrue(screenCode.contains("if (stage == OnboardingStage.PRACTICE) model.enterPractice()"))
        assertTrue(screenCode.contains("onStopOrDispose { if (stage == OnboardingStage.PRACTICE) model.leavePractice() }"))

        assertTrue(screenCode.contains("if (activeDownload?.offersMobileData == true)"))
        assertTrue(screenCode.contains("onClick = model::useMobileData"))
        assertTrue(viewModelCode.contains("fun useMobileData()"))
        assertTrue(viewModelCode.contains("ModelDeliveryWorker.reapplyNetwork(context)"))
        assertTrue(viewModelCode.contains("shouldRestartOnboardingModel("))
        assertTrue(viewModelCode.contains("registerDefaultNetworkCallback"))
    }

    @Test
    fun trackAFrictionFixesAndAccessibilitySourceAreWired() {
        val shellFile = File("src/main/java/com/envi/wispr/ui/AppShell.kt")
        val activityFile = File("src/main/java/com/envi/wispr/ui/SettingsActivity.kt")
        val stripped = codeOnly(listOf(screenFile, shellFile, activityFile))
        val screenCode = stripped.getValue(screenFile)
        val shellCode = stripped.getValue(shellFile)
        val activityCode = stripped.getValue(activityFile)

        assertTrue(screenCode.contains("permissionsRemainingHint(readiness, autoPaste)"))
        assertTrue(screenCode.contains("actionLabel = accessibilityRowActionLabel(autoPaste)"))
        assertTrue(screenCode.contains("val transferRunning = state?.transferRunning == true"))
        assertTrue(screenCode.contains("downloadNotificationPrompt(transferRunning, readiness.notificationsGranted)"))
        assertTrue(screenCode.contains("ACCESSIBILITY_REASSURANCE_COPY"))
        assertTrue(screenCode.contains("model.markAccessibilityAsked()"))
        assertTrue(screenCode.contains("model.onPermissionsResumed(autoPaste)"))
        assertTrue(screenCode.contains("model.syncAccessibilityReassurance(autoPaste)"))
        assertTrue(shellCode.contains("onOpenAccessibility = actions.permissions.onOpenOnboardingAccessibility"))
        assertTrue(activityCode.contains("AccessibilityGuideActivity.intent(this, AccessibilityGuideSource.ONBOARDING)"))
        assertTrue(activityCode.contains("AccessibilityGuideActivity.intent(this, AccessibilityGuideSource.PERMISSIONS)"))
    }
}
