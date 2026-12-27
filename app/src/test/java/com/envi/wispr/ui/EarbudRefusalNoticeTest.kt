package com.envi.wispr.ui

import android.media.AudioDeviceInfo
import com.envi.wispr.audio.AudioModeKind
import com.envi.wispr.audio.EarbudFacts
import com.envi.wispr.audio.EarbudRequest
import com.envi.wispr.audio.InputDevicePick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Product Outcome + Copy Contract (#656): verifies deterministic cause priority from `EarbudFacts` +
 * `inputDevicePick`, toast length bounds, clear-from-same-surface guidance ("Auto"), and zero em/en
 * dashes across every user-facing earbud refusal string.
 */
class EarbudRefusalNoticeTest {

    @Test
    fun activeCallModesBeatEveryLowerPrioritySignal() {
        val explicitPick = "7|Pixel Buds Pro"
        for (mode in listOf(AudioModeKind.IN_CALL, AudioModeKind.IN_COMMUNICATION, AudioModeKind.RINGTONE)) {
            val facts = EarbudFacts(
                audioMode = mode,
                otherRecorder = true,
                request = EarbudRequest.NO_SINK,
            )
            assertEquals("$mode must classify as IN_CALL", EarbudRefusalCause.IN_CALL, EarbudRefusalNotice.classify(facts, explicitPick))
        }
    }

    @Test
    fun otherRecorderBeatsNoSinkAndExplicitPickWhenNotInCall() {
        val explicitPick = "7|Galaxy Buds3 Pro"
        for (mode in listOf(AudioModeKind.NORMAL, AudioModeKind.OTHER, null)) {
            val facts = EarbudFacts(
                audioMode = mode,
                otherRecorder = true,
                request = EarbudRequest.NO_SINK,
            )
            assertEquals("$mode + otherRecorder must classify as OTHER_RECORDER", EarbudRefusalCause.OTHER_RECORDER, EarbudRefusalNotice.classify(facts, explicitPick))
        }
    }

    @Test
    fun noSinkBeatsExplicitPickWhenNotInCallAndNoOtherRecorder() {
        val explicitPick = "7|AirPods Pro"
        for (otherRecorder in listOf(false, null)) {
            val facts = EarbudFacts(
                audioMode = AudioModeKind.NORMAL,
                otherRecorder = otherRecorder,
                request = EarbudRequest.NO_SINK,
            )
            assertEquals(EarbudRefusalCause.NO_CALL_AUDIO_LINK, EarbudRefusalNotice.classify(facts, explicitPick))
        }
    }

    @Test
    fun explicitPickVsAutoFallbacksWorkWithNullOrGenericFacts() {
        val explicitPick = "7|Pixel Buds Pro"
        val genericFacts = listOf(
            null,
            EarbudFacts(audioMode = AudioModeKind.NORMAL, otherRecorder = false, request = EarbudRequest.ACCEPTED),
            EarbudFacts(audioMode = AudioModeKind.NORMAL, otherRecorder = false, request = EarbudRequest.DECLINED),
            EarbudFacts(audioMode = AudioModeKind.NORMAL, otherRecorder = false, request = EarbudRequest.THREW),
            EarbudFacts(audioMode = AudioModeKind.NORMAL, otherRecorder = false, request = EarbudRequest.ADOPTED),
        )
        for (facts in genericFacts) {
            assertEquals(EarbudRefusalCause.EXPLICIT_PICK_UNAVAILABLE, EarbudRefusalNotice.classify(facts, explicitPick))
            assertEquals(EarbudRefusalCause.AUTO_UNAVAILABLE, EarbudRefusalNotice.classify(facts, "${AudioDeviceInfo.TYPE_USB_HEADSET}|USB Headset"))
            assertEquals(EarbudRefusalCause.AUTO_UNAVAILABLE, EarbudRefusalNotice.classify(facts, "${AudioDeviceInfo.TYPE_WIRED_HEADSET}|Wired Headset"))
            assertEquals(EarbudRefusalCause.AUTO_UNAVAILABLE, EarbudRefusalNotice.classify(facts, "${AudioDeviceInfo.TYPE_BUILTIN_MIC}|Phone"))
            assertEquals(EarbudRefusalCause.AUTO_UNAVAILABLE, EarbudRefusalNotice.classify(facts, InputDevicePick.AUTO))
            assertEquals(EarbudRefusalCause.AUTO_UNAVAILABLE, EarbudRefusalNotice.classify(facts, ""))
            assertEquals(EarbudRefusalCause.AUTO_UNAVAILABLE, EarbudRefusalNotice.classify(facts, "malformed-pick"))
        }
    }

    @Test
    fun everyCauseHasBoundedDashFreeActionableCopy() {
        for (cause in EarbudRefusalCause.entries) {
            val notice = EarbudRefusalNotice.forCause(cause)
            assertEquals(cause, notice.cause)
            assertTrue("$cause toast blank", notice.toastLine.isNotBlank())
            assertTrue("$cause toast too long (${notice.toastLine.length} > 64): ${notice.toastLine}", notice.toastLine.length <= 64)
            assertTrue("$cause title blank", notice.notificationTitle.isNotBlank())
            assertTrue("$cause detail blank", notice.notificationDetail.isNotBlank())
            assertEquals("Microphone settings", notice.actionLabel)
            assertTrue("$cause banner title blank", notice.pageBannerTitle.isNotBlank())
            assertTrue("$cause banner lead blank", notice.pageBannerLead.isNotBlank())
            assertTrue("$cause banner steps empty", notice.pageBannerSteps.isNotEmpty())
            assertTrue(
                "$cause steps must explain returning to Auto",
                notice.pageBannerSteps.any { it.contains("Auto") && it.contains("Phone") },
            )
            val allStrings = listOf(
                notice.toastLine,
                notice.notificationTitle,
                notice.notificationDetail,
                notice.actionLabel,
                notice.pageBannerTitle,
                notice.pageBannerLead,
            ) + notice.pageBannerSteps
            for (text in allStrings) {
                assertTrue("$cause blank string", text.isNotBlank())
                assertFalse("$cause contains em-dash: $text", text.contains('\u2014'))
                assertFalse("$cause contains en-dash: $text", text.contains('\u2013'))
            }
        }
        val microphonePage = File("src/main/java/com/envi/wispr/ui/MicrophonePage.kt").readText()
        assertFalse("MicrophonePage.kt contains em-dash", microphonePage.contains('\u2014'))
        assertFalse("MicrophonePage.kt contains en-dash", microphonePage.contains('\u2013'))
        assertTrue(
            "MicrophonePage.kt keeps permanent Bluetooth troubleshooting guidance",
            microphonePage.contains("If earbuds fail to start, check that Calls audio is turned on for them in Bluetooth"),
        )
    }

    @Test
    fun fromWireRoundTripsEveryCauseAndFailsClosed() {
        for (cause in EarbudRefusalCause.entries) {
            assertEquals(cause, EarbudRefusalCause.fromWire(cause.wire))
        }
        for (bad in listOf(null, "", " ", "IN_CALL", "auto", "unknown", "Sam's AirPods Pro")) {
            assertNull("must fail closed for $bad", EarbudRefusalCause.fromWire(bad))
        }
    }
}
