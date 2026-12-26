package com.envi.wispr.ui

import android.content.Intent
import android.os.BadParcelableException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Security & Route Contract (#656, SEC-01): proves `SettingsPageRoute` requires an in-process ephemeral
 * nonce registered for an allowlisted page (`SettingsPage.Microphone`), consumes each nonce at most once
 * (blocking rotation/recents replay), fails closed on forged/missing/expired nonces and malformed/unparcelable
 * third-party extras (`BadParcelableException`), bounds pending entries, and registers
 * `EarbudGuidanceLinkActivity` as a non-exported trampoline in `AndroidManifest.xml`.
 */
class SettingsPageRouteTest {

    @Before
    fun setUp() {
        SettingsPageRoute.clearPendingForTest()
    }

    @After
    fun tearDown() {
        SettingsPageRoute.clearPendingForTest()
    }

    @Test
    fun parseAndClearConsumesRegisteredNonceOnceThenPreventsReplay() {
        val nonce = SettingsPageRoute.registerPending(
            page = SettingsPage.Microphone,
            earbudRefusalCause = EarbudRefusalCause.IN_CALL,
        )
        val extras = mutableMapOf(SettingsPageRoute.EXTRA_ROUTE_NONCE to nonce)

        val first = SettingsPageRoute.parseAndClear(extras::get, extras::remove)
        assertTrue("first parse should redeem registered nonce", first != null)
        assertEquals(SettingsPage.Microphone, first!!.page)
        assertEquals(EarbudRefusalCause.IN_CALL, first.earbudRefusalCause)
        assertTrue("nonce extra must be stripped after consume", extras.isEmpty())

        // Even if Android re-delivers a copy of the original Intent carrying the same nonce, replay fails closed.
        val replayedExtras = mutableMapOf(SettingsPageRoute.EXTRA_ROUTE_NONCE to nonce)
        assertNull("replaying a consumed nonce must return null", SettingsPageRoute.parseAndClear(replayedExtras::get, replayedExtras::remove))

        val secondNonce = SettingsPageRoute.registerPending(
            page = SettingsPage.Microphone,
            earbudRefusalCause = EarbudRefusalCause.AUTO_UNAVAILABLE,
        )
        val nextExtras = mutableMapOf(SettingsPageRoute.EXTRA_ROUTE_NONCE to secondNonce)
        val second = SettingsPageRoute.parseAndClear(nextExtras::get, nextExtras::remove)
        assertTrue("subsequent route gets a distinct monotonic id", second != null && second.id > first.id)
        assertEquals(EarbudRefusalCause.AUTO_UNAVAILABLE, second!!.earbudRefusalCause)
    }

    @Test
    fun parseAndClearRejectsExternalSpoofedExtrasAndPreservesLegitimatePendingRoute() {
        // Legacy/spoofed page + cause extras without any registered nonce must be ignored.
        val spoofedNoPending = mutableMapOf(
            "com.envi.wispr.extra.SETTINGS_PAGE" to SettingsPage.Microphone.name,
            "com.envi.wispr.extra.EARBUD_REFUSAL_CAUSE" to EarbudRefusalCause.IN_CALL.wire,
            SettingsPageRoute.EXTRA_ROUTE_NONCE to "forged-nonce",
        )
        assertNull(SettingsPageRoute.parseAndClear(spoofedNoPending::get, spoofedNoPending::remove))

        // Even while a legitimate in-process route is pending, forged/blank/missing nonces fail closed
        // and never disturb or steal the legitimate pending route.
        val realNonce = SettingsPageRoute.registerPending(
            page = SettingsPage.Microphone,
            earbudRefusalCause = EarbudRefusalCause.OTHER_RECORDER,
        )
        val forgedAttempts = listOf(
            mutableMapOf(
                "com.envi.wispr.extra.SETTINGS_PAGE" to SettingsPage.Microphone.name,
                "com.envi.wispr.extra.EARBUD_REFUSAL_CAUSE" to EarbudRefusalCause.IN_CALL.wire,
            ),
            mutableMapOf(SettingsPageRoute.EXTRA_ROUTE_NONCE to "forged-nonce"),
            mutableMapOf(SettingsPageRoute.EXTRA_ROUTE_NONCE to "   "),
            mutableMapOf(),
        )
        for (attempt in forgedAttempts) {
            assertNull("external attempt must fail closed", SettingsPageRoute.parseAndClear(attempt::get, attempt::remove))
        }

        val realExtras = mutableMapOf(SettingsPageRoute.EXTRA_ROUTE_NONCE to realNonce)
        val parsed = SettingsPageRoute.parseAndClear(realExtras::get, realExtras::remove)
        assertTrue("legitimate route must survive external spoof attempts", parsed != null)
        assertEquals(SettingsPage.Microphone, parsed!!.page)
        assertEquals(EarbudRefusalCause.OTHER_RECORDER, parsed.earbudRefusalCause)
    }

    @Test
    fun parseAndClearSwallowsBadParcelableAndSkipsUnparcelingWhenIdle() {
        val readAttempts = AtomicInteger(0)
        val poisonedIntent = object : Intent() {
            override fun getStringExtra(name: String?): String? {
                readAttempts.incrementAndGet()
                throw BadParcelableException("Unknown external Parcelable")
            }

            override fun removeExtra(name: String?) {
                throw BadParcelableException("Unknown external Parcelable")
            }
        }

        // With no pending internal route, exported SettingsActivity does not even unparcel external Intent extras.
        assertNull(SettingsPageRoute.parseAndClear(poisonedIntent))
        assertEquals("idle parseAndClear must not touch external extras", 0, readAttempts.get())

        // Even while an internal route is pending, a racing external BadParcelableException Intent fails closed
        // without crashing SettingsActivity and without consuming the legitimate pending route.
        val realNonce = SettingsPageRoute.registerPending(
            page = SettingsPage.Microphone,
            earbudRefusalCause = EarbudRefusalCause.NO_CALL_AUDIO_LINK,
        )
        assertNull(SettingsPageRoute.parseAndClear(poisonedIntent))
        assertEquals("active-window BadParcelableException must be caught", 1, readAttempts.get())

        // If removeExtra throws after redeeming a valid nonce, the route still succeeds and cannot replay.
        val validExtras = mutableMapOf(SettingsPageRoute.EXTRA_ROUTE_NONCE to realNonce)
        val redeemed = SettingsPageRoute.parseAndClear(
            readExtra = validExtras::get,
            removeExtra = { throw BadParcelableException("removeExtra failed") },
        )
        assertTrue(redeemed != null)
        assertEquals(SettingsPage.Microphone, redeemed!!.page)
        assertEquals(EarbudRefusalCause.NO_CALL_AUDIO_LINK, redeemed.earbudRefusalCause)
        assertNull("nonce must stay consumed even if removeExtra threw", SettingsPageRoute.parseAndClear(validExtras::get, validExtras::remove))
    }

    @Test
    fun registerPendingRejectsDisallowedPagesEnforcesTtlAndBoundsCapacity() {
        for (page in SettingsPage.entries.filter { it != SettingsPage.Microphone }) {
            val threw = runCatching {
                SettingsPageRoute.registerPending(page = page, earbudRefusalCause = null)
            }.isFailure
            assertTrue("page $page must be rejected", threw)
        }

        // Expired entries are pruned and cannot be redeemed after PENDING_ROUTE_TTL_NS.
        var clockNs = 1_000L
        val expiringNonce = SettingsPageRoute.registerPending(
            page = SettingsPage.Microphone,
            earbudRefusalCause = EarbudRefusalCause.IN_CALL,
            nowNs = { clockNs },
        )
        clockNs += SettingsPageRoute.PENDING_ROUTE_TTL_NS
        val expiredExtras = mutableMapOf(SettingsPageRoute.EXTRA_ROUTE_NONCE to expiringNonce)
        assertNull(
            "expired nonce must be rejected",
            SettingsPageRoute.parseAndClear(expiredExtras::get, expiredExtras::remove, nowNs = { clockNs }),
        )

        // Mailbox evicts oldest entries beyond MAX_PENDING_ROUTES while keeping newest entries redeemable.
        val issued = (1..(SettingsPageRoute.MAX_PENDING_ROUTES + 3)).map { index ->
            SettingsPageRoute.registerPending(
                page = SettingsPage.Microphone,
                earbudRefusalCause = EarbudRefusalCause.AUTO_UNAVAILABLE,
                nowNs = { clockNs },
                nonceGenerator = { "nonce-$index" },
            )
        }
        val evictedExtras = mutableMapOf(SettingsPageRoute.EXTRA_ROUTE_NONCE to issued.first())
        assertNull(
            "oldest nonce past capacity must be evicted",
            SettingsPageRoute.parseAndClear(evictedExtras::get, evictedExtras::remove, nowNs = { clockNs }),
        )
        val newestExtras = mutableMapOf(SettingsPageRoute.EXTRA_ROUTE_NONCE to issued.last())
        val newest = SettingsPageRoute.parseAndClear(newestExtras::get, newestExtras::remove, nowNs = { clockNs })
        assertTrue("newest nonce must remain redeemable", newest != null)
        assertFalse("newest extra must be removed", newestExtras.containsKey(SettingsPageRoute.EXTRA_ROUTE_NONCE))
    }

    @Test
    fun discardPendingRemovesRegisteredNonce() {
        val nonce = SettingsPageRoute.registerPending(
            page = SettingsPage.Microphone,
            earbudRefusalCause = EarbudRefusalCause.EXPLICIT_PICK_UNAVAILABLE,
        )
        val fakeIntent = object : Intent() {
            private var stored: String? = nonce
            override fun getStringExtra(name: String?): String? =
                if (name == SettingsPageRoute.EXTRA_ROUTE_NONCE) stored else null

            override fun removeExtra(name: String?) {
                if (name == SettingsPageRoute.EXTRA_ROUTE_NONCE) stored = null
            }
        }
        SettingsPageRoute.discardPending(fakeIntent)
        val extras = mutableMapOf(SettingsPageRoute.EXTRA_ROUTE_NONCE to nonce)
        assertNull("discarded nonce must not be redeemable", SettingsPageRoute.parseAndClear(extras::get, extras::remove))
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
