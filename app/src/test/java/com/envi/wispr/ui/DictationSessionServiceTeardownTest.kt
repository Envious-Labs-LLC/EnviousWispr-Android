package com.envi.wispr.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Drift Guard (#306): the dictation Service's teardown invalidates the session BEFORE the language detector closes,
 * and closes the detector through the process-wide background closer, never on main. A source row, because the
 * order of two calls in `onDestroy` is the property and a Service cannot be destroyed on the JVM.
 * MUTATION m1: restore the original order (detector close first, on main).
 */
class DictationSessionServiceTeardownTest {
    private val service = File("src/main/java/com/envi/wispr/ui/DictationSessionService.kt").readText()

    @Test
    fun theSessionIsInvalidatedBeforeTheDetectorClosesOffMain() {
        val destroy = service.substringAfter("override fun onDestroy() {").substringBefore("\n    }\n")
        val owner = destroy.indexOf("coordinator.destroy()")
        val close = destroy.indexOf("BackgroundCloser.PROCESS.close(languageDetector)")
        assertTrue("the owner is destroyed in onDestroy: $destroy", owner >= 0)
        assertTrue("the detector is closed through the background closer: $destroy", close >= 0)
        assertTrue("the session is invalidated before the detector closes: $destroy", owner < close)
        assertFalse("the Service never closes the detector itself, on main", service.contains("languageDetector.close()"))
    }

    @Test
    fun onDestroyOwnsForegroundRemovalAndNotificationDismissal() {
        val destroy = service.substringAfter("override fun onDestroy() {").substringBefore("\n    }\n")
        val owner = destroy.indexOf("coordinator.destroy()")
        val stopFg = destroy.indexOf("stopForeground(STOP_FOREGROUND_REMOVE)")
        val dismiss = destroy.indexOf("DictationNotificationController.dismiss(this)")
        assertTrue("onDestroy removes foreground after coordinator.destroy(): $destroy", owner in 0 until stopFg)
        assertTrue("onDestroy dismisses notification after stopForeground: $destroy", stopFg in 0 until dismiss)
    }

    @Test
    fun onStartCommandDelegatesForegroundCommandsToEnsureForegroundForCommand() {
        val start = service.substringAfter("override fun onStartCommand(").substringBefore("\n    }\n")
        assertTrue("onStartCommand delegates EXTRA_FOREGROUND_COMMAND to ensureForegroundForCommand: $start",
            start.contains("ensureForegroundForCommand("))
        assertTrue("onStartCommand passes minimal notification fallback: $start",
            start.contains("DictationNotificationController.minimal(this)"))
        assertFalse("onStartCommand never skips foreground promotion for admitted takes: $start",
            start.contains("!coordinator.hasAdmittedTake"))
    }
}
