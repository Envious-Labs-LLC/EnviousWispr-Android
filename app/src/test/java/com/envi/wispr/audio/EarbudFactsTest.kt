package com.envi.wispr.audio

import android.media.AudioDeviceInfo
import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** Product Outcome: a failed earbud dictation says which kind of earbuds and what the phone was doing, never whose (#656). */
class EarbudFactsTest {
    private fun family(name: String) = EarbudFamily.of(name, "SM-S938B")

    @Test
    fun aNameBecomesItsFamily() {
        val expected = mapOf(
            "AirPods Pro 3" to EarbudFamily.AIRPODS_PRO,
            "Sam's AirPods Pro" to EarbudFamily.AIRPODS_PRO,
            "Sam’s AirPod Pro 3" to EarbudFamily.AIRPODS_PRO,
            "AirPods Max" to EarbudFamily.AIRPODS_MAX,
            "AirPods" to EarbudFamily.AIRPODS,
            "Powerbeats Pro" to EarbudFamily.OTHER,
            "Beats Studio Buds +" to EarbudFamily.BEATS,
            "Galaxy Buds2 Pro (4C1D)" to EarbudFamily.GALAXY_BUDS,
            "Buds FE" to EarbudFamily.GALAXY_BUDS,
            "Galaxy Watch7" to EarbudFamily.WATCH,
            "Pixel Buds Pro 2" to EarbudFamily.PIXEL_BUDS,
            "WF-1000XM5" to EarbudFamily.SONY,
            "LE_WH-1000XM4" to EarbudFamily.SONY,
            "Bose QC Ultra Earbuds" to EarbudFamily.BOSE,
            "JBL TUNE230NC TWS" to EarbudFamily.JBL,
            "soundcore Liberty 4" to EarbudFamily.SOUNDCORE,
            "OnePlus Nord Buds 3" to EarbudFamily.ONEPLUS,
            "realme Buds Air5" to EarbudFamily.REALME,
            "Redmi Buds 6" to EarbudFamily.XIAOMI,
            "vivo TWS 3e" to EarbudFamily.VIVO,
            "Ray-Ban Meta" to EarbudFamily.SMART_GLASSES,
            "HANDSFREELINK" to EarbudFamily.OTHER,
            "Honda HFT" to EarbudFamily.CAR,
        )
        assertEquals(expected, expected.mapValues { family(it.key) })
    }

    @Test
    fun aPersonsNameIsNeverReadAsABrand() {
        for (name in listOf("Carol's buds", "Oscar", "Polyanna", "Audion", "Boseman's", "my good pair")) {
            assertEquals(name, EarbudFamily.OTHER, family(name))
        }
    }

    @Test
    fun noNameOrThePhonesOwnModelIsUnnamed() {
        assertEquals(EarbudFamily.UNNAMED, family(" "))
        assertEquals(EarbudFamily.UNNAMED, family("sm-s938b"))
    }

    @Test
    fun everyFactSurvivesTheBinderAndAnUnknownCodeIsNotMeasured() {
        val full = EarbudFacts(
            EarbudFamily.OTHER, EarbudLink.HEARING_AID, EarbudRequest.THREW, AudioModeKind.IN_COMMUNICATION, true,
            CommDeviceKind.NONE, false, InputRouteKind.PHONE, true, WaitPeak.BELOW_BAR,
        )
        assertEquals(full, EarbudFacts.decode(full.encode()))
        assertEquals(EarbudFacts(), EarbudFacts.decode(EarbudFacts().encode()))
        assertEquals(EarbudFacts(), EarbudFacts.decode(IntArray(0)))
        assertEquals(EarbudFacts(), EarbudFacts.decode(IntArray(10) { 99 }))
    }

    @Test
    fun platformCodesMapToTheirKind() {
        assertEquals(EarbudLink.CLASSIC, EarbudLink.of(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertEquals(EarbudLink.LE, EarbudLink.of(AudioDeviceInfo.TYPE_BLE_HEADSET))
        assertNull(EarbudLink.of(AudioDeviceInfo.TYPE_BUILTIN_MIC))
        assertEquals(AudioModeKind.IN_CALL, AudioModeKind.of(AudioManager.MODE_IN_CALL))
        assertEquals(AudioModeKind.OTHER, AudioModeKind.of(77))
    }

    @Test
    fun watchClassifierMatchesGarminFitbitAmazfitAndRemainsInvariantUnderTurkishLocale() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale("tr", "TR"))
            assertTrue(EarbudFamily.isWatch("Garmin Forerunner 265"))
            assertTrue(EarbudFamily.isWatch("Fitbit Versa 4"))
            assertTrue(EarbudFamily.isWatch("Amazfit GTR 4"))
            assertTrue(EarbudFamily.isWatch("Suunto Race"))
            assertTrue(EarbudFamily.isWatch("Pixel Watch 3"))
            assertTrue(EarbudFamily.isWatch("Garmin Fenix 7"))
            assertTrue(EarbudFamily.isWatch("Mi Band 8"))
            assertTrue(EarbudFamily.isWatch("Galaxy Fit3"))
            assertTrue(EarbudFamily.isWatch("Wear OS Device"))
            assertEquals(EarbudFamily.UNNAMED, EarbudFamily.of("Pixel 8", "PIXEL 8"))
            assertFalse(EarbudFamily.isWatch("AirPods Pro"))
            // Amazfit & Suunto headphones/earbuds must NOT be misclassified as watches and skipped by Auto.
            val phone = InputDeviceCandidate(1, AudioDeviceInfo.TYPE_BUILTIN_MIC, "SM-S938B", isSource = true, isSink = false)
            for (headsetName in listOf("Amazfit PowerBuds", "Amazfit PowerBuds Pro", "Amazfit Up", "Suunto Wing")) {
                assertFalse("$headsetName must not classify as watch", EarbudFamily.isWatch(headsetName))
                val headset = InputDeviceCandidate(2, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, headsetName, isSource = true, isSink = false)
                assertEquals(
                    "Auto must select $headsetName instead of phone",
                    headset,
                    InputDeviceResolver.resolve(InputDevicePick.Auto, listOf(phone, headset)).target,
                )
            }
            for (watchName in listOf("Amazfit GTR 4", "Suunto Race")) {
                val watch = InputDeviceCandidate(3, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, watchName, isSource = true, isSink = false)
                assertEquals(
                    "Auto must skip watch $watchName in favor of phone",
                    phone,
                    InputDeviceResolver.resolve(InputDevicePick.Auto, listOf(phone, watch)).target,
                )
            }
        } finally {
            Locale.setDefault(original)
        }
    }
}
