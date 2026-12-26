package com.envi.wispr.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Security & Route Contract (#656): proves `SettingsPageRoute` strictly allowlists `SettingsPage.Microphone`,
 * clears extras after one read so rotation cannot replay, rejects arbitrary/hidden pages, and that
 * `EarbudGuidanceLinkActivity` is registered non-exported in `AndroidManifest.xml`.
 */
class SettingsPageRouteTest {

    @Test
    fun parseAndClearReadsMicrophoneAndCauseOnceThenClearsBothExtras() {
        val extras = mutableMapOf(
            SettingsPageRoute.EXTRA_SETTINGS_PAGE to SettingsPage.Microphone.name,
            SettingsPageRoute.EXTRA_EARBUD_REFUSAL_CAUSE to EarbudRefusalCause.IN_CALL.wire,
        )

        val first = SettingsPageRoute.parseAndClear(extras::get, extras::remove)
        assertTrue("first parse should produce a request", first != null)
        assertEquals(SettingsPage.Microphone, first!!.page)
        assertEquals(EarbudRefusalCause.IN_CALL, first.earbudRefusalCause)
        assertTrue("extras must be cleared after consume", extras.isEmpty())

        val second = SettingsPageRoute.parseAndClear(extras::get, extras::remove)
        assertNull("second call must return null so rotation does not replay", second)

        val nextExtras = mutableMapOf(
            SettingsPageRoute.EXTRA_SETTINGS_PAGE to SettingsPage.Microphone.name,
            SettingsPageRoute.EXTRA_EARBUD_REFUSAL_CAUSE to EarbudRefusalCause.AUTO_UNAVAILABLE.wire,
        )
        val third = SettingsPageRoute.parseAndClear(nextExtras::get, nextExtras::remove)
        assertTrue("subsequent route gets a distinct monotonic id", third != null && third.id > first.id)
    }

    @Test
    fun parseAndClearRejectsDisallowedHiddenAndUnknownPagesAndStillClearsExtras() {
        val rejected = listOf("Developer", "Permissions", "Privacy", "Unknown", "", null)
        for (rawPage in rejected) {
            val extras = mutableMapOf<String, String>()
            if (rawPage != null) extras[SettingsPageRoute.EXTRA_SETTINGS_PAGE] = rawPage
            extras[SettingsPageRoute.EXTRA_EARBUD_REFUSAL_CAUSE] = EarbudRefusalCause.IN_CALL.wire

            val parsed = SettingsPageRoute.parseAndClear(extras::get, extras::remove)
            assertNull("page '$rawPage' must be rejected", parsed)
            assertTrue("extras must be cleared even when rejected for '$rawPage'", extras.isEmpty())
        }
    }

    @Test
    fun parseAndClearOpensMicrophoneWithNullCauseWhenCauseIsUnknown() {
        val extras = mutableMapOf(
            SettingsPageRoute.EXTRA_SETTINGS_PAGE to SettingsPage.Microphone.name,
            SettingsPageRoute.EXTRA_EARBUD_REFUSAL_CAUSE to "Sam's AirPods Pro",
        )
        val parsed = SettingsPageRoute.parseAndClear(extras::get, extras::remove)
        assertTrue(parsed != null)
        assertEquals(SettingsPage.Microphone, parsed!!.page)
        assertNull(parsed.earbudRefusalCause)
        assertTrue(extras.isEmpty())
    }

    @Test
    fun manifestRegistersEarbudGuidanceLinkActivityAsNonExportedTrampoline() {
        val manifestFile = File("src/main/AndroidManifest.xml").takeIf { it.exists() }
            ?: File("app/src/main/AndroidManifest.xml")
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder().parse(manifestFile)
        val androidNs = "http://schemas.android.com/apk/res/android"

        val activities = doc.getElementsByTagName("activity")
        var link: Element? = null
        for (i in 0 until activities.length) {
            val element = activities.item(i) as Element
            if (element.getAttributeNS(androidNs, "name") == ".ui.EarbudGuidanceLinkActivity") {
                link = element
                break
            }
        }
        assertTrue("EarbudGuidanceLinkActivity must be declared in AndroidManifest.xml", link != null)
        assertEquals("false", link!!.getAttributeNS(androidNs, "exported"))
        assertEquals("true", link.getAttributeNS(androidNs, "excludeFromRecents"))
        assertEquals("true", link.getAttributeNS(androidNs, "noHistory"))
        assertEquals("", link.getAttributeNS(androidNs, "taskAffinity"))
        assertEquals("@style/Theme.EnviousWispr.Launcher", link.getAttributeNS(androidNs, "theme"))
        assertEquals(0, link.getElementsByTagName("intent-filter").length)
    }
}
