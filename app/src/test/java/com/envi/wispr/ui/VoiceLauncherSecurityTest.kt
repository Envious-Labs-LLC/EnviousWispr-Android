package com.envi.wispr.ui

import android.content.Intent
import android.os.BadParcelableException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Product Outcome + Drift Guard (Wave 2 Entry-Points Audit F-02):
 *
 * - Product Outcome rows protect the real boundary: when these fail, a zero-permission third-party app
 *   can cancel/stop/start dictation via internal extras, spoof `TriggerSource` or `BubbleRequestToken`,
 *   crash `VoiceInputActivity` with an unknown `Parcelable` extra (`BadParcelableException`), omit a
 *   command on the internal launcher and accidentally toggle dictation, or lose rapid `singleTop` taps.
 * - Drift Guard rows pin manifest export/transient flags, zero extra reads on `VoiceInputActivity`,
 *   `onNewIntent` overrides on both `singleTop` activities, `SettingsActivity`'s explicit `EXTRA_TOGGLE`,
 *   and `DeveloperLogProvider`'s `requireShellAndDump()` protection around `stopDictation`/`cancelDictation`.
 */
class VoiceLauncherSecurityTest {

    private val manifest = File("src/main/AndroidManifest.xml").readText()
    private val assistSource = File("src/main/java/com/envi/wispr/ui/VoiceInputActivity.kt").readText()
    private val internalSource = File("src/main/java/com/envi/wispr/ui/InternalVoiceLauncherActivity.kt").readText()
    private val settingsSource = File("src/main/java/com/envi/wispr/ui/SettingsActivity.kt").readText()
    private val providerSource = File("src/main/java/com/envi/wispr/debug/DeveloperLogProvider.kt").readText()

    // ---- Product Outcome: exported VoiceInputActivity admission ----

    @Test
    fun exportedAssistLauncherAdmitsOnlyActionAssistAndNeverHonorsExternalExtras() {
        val admitted = VoiceInputActivity.resolveExternalCommand(Intent.ACTION_ASSIST)
        assertNotNull("ACTION_ASSIST must be admitted", admitted)
        assertEquals(DictationSessionService.ACTION_TOGGLE, admitted?.action)
        assertEquals(TriggerSource.ASSIST, admitted?.trigger)
        assertNull("exported Assist path must never carry a bubble request token", admitted?.requestToken)

        for (rejected in listOf(null, "", Intent.ACTION_MAIN, Intent.ACTION_VIEW, "com.envi.wispr.action.STOP_DICTATION")) {
            assertNull("non-ACTION_ASSIST action $rejected must be rejected", VoiceInputActivity.resolveExternalCommand(rejected))
        }
    }

    // ---- Product Outcome: non-exported InternalVoiceLauncherActivity command & BadParcelable fail-closed ----

    @Test
    fun internalLauncherRequiresAnExplicitCommandAndRespectsPrecedence() {
        // Missing command fails closed (never defaults to ACTION_TOGGLE).
        assertNull(
            InternalVoiceLauncherActivity.resolveCommand(
                cancel = false,
                stop = false,
                start = false,
                toggle = false,
                requestToken = null,
                triggerExtra = TriggerSource.APP.wire,
            ),
        )

        val cancel = InternalVoiceLauncherActivity.resolveCommand(
            cancel = true,
            stop = true,
            start = true,
            toggle = true,
            requestToken = "req-1",
            triggerExtra = TriggerSource.TILE.wire,
        )
        assertEquals(VoiceLauncherCommand(DictationSessionService.ACTION_CANCEL, "req-1", TriggerSource.TILE), cancel)

        val stop = InternalVoiceLauncherActivity.resolveCommand(
            cancel = false,
            stop = true,
            start = true,
            toggle = true,
            requestToken = null,
            triggerExtra = null,
        )
        assertEquals(VoiceLauncherCommand(DictationSessionService.ACTION_STOP, null, TriggerSource.UNKNOWN), stop)

        val start = InternalVoiceLauncherActivity.resolveCommand(
            cancel = false,
            stop = false,
            start = true,
            toggle = true,
            requestToken = "bubble-token",
            triggerExtra = TriggerSource.TILE.wire,
        )
        assertEquals(VoiceLauncherCommand(DictationSessionService.ACTION_START, "bubble-token", TriggerSource.TILE), start)

        val toggle = InternalVoiceLauncherActivity.resolveCommand(
            cancel = false,
            stop = false,
            start = false,
            toggle = true,
            requestToken = null,
            triggerExtra = TriggerSource.APP.wire,
        )
        assertEquals(VoiceLauncherCommand(DictationSessionService.ACTION_TOGGLE, null, TriggerSource.APP), toggle)
    }

    @Test
    fun internalLauncherFailsClosedOnBadParcelableOrNullIntent() {
        assertNull(InternalVoiceLauncherActivity.parseIntent(null))

        val hostileParcelableIntent = object : Intent() {
            override fun getBooleanExtra(name: String?, defaultValue: Boolean): Boolean {
                throw BadParcelableException("ClassNotFoundException when unmarshalling custom Parcelable")
            }
        }
        assertNull(
            "BadParcelableException must fail closed to null rather than crashing or starting dictation",
            InternalVoiceLauncherActivity.parseIntent(hostileParcelableIntent),
        )

        val hostileStringExtraIntent = object : Intent() {
            override fun getBooleanExtra(name: String?, defaultValue: Boolean): Boolean =
                name == InternalVoiceLauncherActivity.EXTRA_START

            override fun getStringExtra(name: String?): String? {
                throw BadParcelableException("untrusted bundle corrupted on string extra")
            }
        }
        assertNull(
            "BadParcelableException on string extra must fail closed to null",
            InternalVoiceLauncherActivity.parseIntent(hostileStringExtraIntent),
        )
    }

    // ---- Drift Guards: manifest boundaries, zero extra reads on exported activity, onNewIntent, devlog ----

    @Test
    fun exportedAssistActivityNeverUnparcelsIntentExtras() {
        for (forbidden in listOf("getBooleanExtra", "getStringExtra", "getExtras", "hasExtra", "getParcelableExtra")) {
            assertFalse(
                "exported VoiceInputActivity must never call $forbidden",
                assistSource.contains(forbidden),
            )
        }
    }

    @Test
    fun bothSingleTopLauncherActivitiesOverrideOnNewIntent() {
        assertTrue(
            "VoiceInputActivity must override onNewIntent",
            assistSource.contains("override fun onNewIntent(intent: Intent)"),
        )
        assertTrue(
            "InternalVoiceLauncherActivity must override onNewIntent",
            internalSource.contains("override fun onNewIntent(intent: Intent)"),
        )
        assertNotNull(VoiceInputActivity::class.java.getDeclaredMethod("onNewIntent", Intent::class.java))
        assertNotNull(InternalVoiceLauncherActivity::class.java.getDeclaredMethod("onNewIntent", Intent::class.java))
    }

    @Test
    fun manifestDeclaresExportedAssistAndNonExportedInternalWithTransientFlags() {
        val assistEntry = manifest.substringAfter("android:name=\".ui.VoiceInputActivity\"").substringBefore("</activity>")
        assertTrue(assistEntry.contains("android:exported=\"true\""))
        assertTrue(assistEntry.contains("android:launchMode=\"singleTop\""))
        assertTrue(assistEntry.contains("android:noHistory=\"true\""))
        assertTrue(assistEntry.contains("android:excludeFromRecents=\"true\""))
        assertTrue(assistEntry.contains("android:taskAffinity=\"com.envi.wispr.dictation.launcher\""))
        assertTrue(assistEntry.contains("android.intent.action.ASSIST"))

        val internalEntry = manifest.substringAfter("android:name=\".ui.InternalVoiceLauncherActivity\"").substringBefore("/>")
        assertTrue(internalEntry.contains("android:exported=\"false\""))
        assertTrue(internalEntry.contains("android:launchMode=\"singleTop\""))
        assertTrue(internalEntry.contains("android:noHistory=\"true\""))
        assertTrue(internalEntry.contains("android:excludeFromRecents=\"true\""))
        assertTrue(internalEntry.contains("android:taskAffinity=\"com.envi.wispr.dictation.launcher\""))
        assertFalse("InternalVoiceLauncherActivity must have no intent-filter", internalEntry.contains("<intent-filter"))
    }

    @Test
    fun settingsAppButtonPassesExplicitToggleAndAppTriggerToInternalLauncher() {
        val block = settingsSource.substringAfter("onStartDictation = {").substringBefore("},")
        assertTrue(block.contains("InternalVoiceLauncherActivity::class.java"))
        assertTrue(block.contains("InternalVoiceLauncherActivity.EXTRA_TOGGLE, true"))
        assertTrue(block.contains("InternalVoiceLauncherActivity.EXTRA_TRIGGER_SOURCE, TriggerSource.APP.wire"))
        assertFalse(block.contains("VoiceInputActivity"))
    }

    @Test
    fun developerLogProviderOnlyExposesStopAndCancelBehindRequireShellAndDump() {
        val callBody = providerSource.substringAfter("override fun call(").substringBefore("\n    }")
        val authIndex = callBody.indexOf("requireShellAndDump()")
        val stopIndex = callBody.indexOf("STOP_DICTATION")
        val cancelIndex = callBody.indexOf("CANCEL_DICTATION")
        assertTrue("requireShellAndDump() must precede STOP_DICTATION", authIndex in 0 until stopIndex)
        assertTrue("requireShellAndDump() must precede CANCEL_DICTATION", authIndex in 0 until cancelIndex)
        assertTrue(callBody.contains("DictationSessionService.ACTION_STOP"))
        assertTrue(callBody.contains("DictationSessionService.ACTION_CANCEL"))
        assertFalse("DeveloperLogProvider must never expose ACTION_START", providerSource.contains("ACTION_START"))
        assertFalse("DeveloperLogProvider must never expose ACTION_TOGGLE", providerSource.contains("ACTION_TOGGLE"))
        assertTrue("STATUS must advertise dictationControl", providerSource.contains("\"dictationControl\""))
        assertTrue("dictation control must report alreadyIdle", providerSource.contains("\"alreadyIdle\""))
    }
}
