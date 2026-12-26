package com.envi.wispr.ui

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome: runtime permission recovery keeps Android's 1-tap native prompt available after one-time
 * grant expiry, Settings revocation, and repeated prompt dismissals, and opens App Info only after the
 * unambiguous Android 13+ permanent-denial transition.
 */
class PermissionRecoveryPolicyTest {

    @Test
    fun decidePermissionRequestCoversFullMatrix() {
        for (granted in listOf(false, true)) {
            for (permanentlyDenied in listOf(false, true)) {
                for (rationale in listOf(false, true)) {
                    val expected = when {
                        granted -> PermissionRequestAction.ALREADY_GRANTED
                        permanentlyDenied && !rationale -> PermissionRequestAction.OPEN_APP_INFO
                        else -> PermissionRequestAction.REQUEST_SYSTEM_PROMPT
                    }
                    assertEquals(
                        "granted=$granted permanentlyDenied=$permanentlyDenied rationale=$rationale",
                        expected,
                        decidePermissionRequest(granted, permanentlyDenied, rationale),
                    )
                }
            }
        }
    }

    @Test
    fun nextPermanentlyDeniedCoversFullMatrix() {
        for (previouslyDenied in listOf(false, true)) {
            for (granted in listOf(false, true)) {
                for (rationaleBefore in listOf(false, true)) {
                    for (rationaleAfter in listOf(false, true)) {
                        val expected = when {
                            granted -> false
                            rationaleAfter -> false
                            rationaleBefore -> true
                            else -> previouslyDenied
                        }
                        assertEquals(
                            "prev=$previouslyDenied granted=$granted before=$rationaleBefore after=$rationaleAfter",
                            expected,
                            nextPermanentlyDenied(previouslyDenied, granted, rationaleBefore, rationaleAfter),
                        )
                    }
                }
            }
        }
    }

    @Test
    fun userJourneysPreserveNativePromptForDismissalAndExpiryAndRecoverOnPermanentDenial() {
        // Repeated Back/swipe dismissals (false -> false) never lock out the native prompt.
        var denied = false
        repeat(5) {
            assertEquals(PermissionRequestAction.REQUEST_SYSTEM_PROMPT, decidePermissionRequest(false, denied, false))
            denied = nextPermanentlyDenied(denied, granted = false, rationaleBefore = false, rationaleAfter = false)
            assertFalse("dismissal ${it + 1} must not mark permanently denied", denied)
        }

        // First explicit "Don't allow" sets rationale=true (still promptable); dismissing 2nd dialog keeps rationale=true.
        denied = nextPermanentlyDenied(denied, granted = false, rationaleBefore = false, rationaleAfter = true)
        assertFalse(denied)
        assertEquals(PermissionRequestAction.REQUEST_SYSTEM_PROMPT, decidePermissionRequest(false, denied, true))
        denied = nextPermanentlyDenied(denied, granted = false, rationaleBefore = true, rationaleAfter = true)
        assertFalse(denied)

        // Second explicit "Don't allow" (rationale true -> false while denied) marks permanent denial -> next tap opens App Info.
        denied = nextPermanentlyDenied(denied, granted = false, rationaleBefore = true, rationaleAfter = false)
        assertTrue(denied)
        assertEquals(PermissionRequestAction.OPEN_APP_INFO, decidePermissionRequest(false, denied, false))

        // Grant (e.g. "Only this time" or App Info grant) clears permanent denial so later expiry/revocation gets the native prompt.
        denied = nextPermanentlyDenied(denied, granted = true, rationaleBefore = false, rationaleAfter = false)
        assertFalse(denied)
        assertEquals(PermissionRequestAction.REQUEST_SYSTEM_PROMPT, decidePermissionRequest(false, denied, false))
    }

    @Test
    fun shouldOfferAppInfoDialogCoversFullMatrix() {
        for (granted in listOf(false, true)) {
            for (rationaleBefore in listOf(false, true)) {
                for (rationaleAfter in listOf(false, true)) {
                    val expected = !granted && !rationaleBefore && !rationaleAfter
                    assertEquals(
                        "granted=$granted before=$rationaleBefore after=$rationaleAfter",
                        expected,
                        shouldOfferAppInfoDialog(granted, rationaleBefore, rationaleAfter),
                    )
                }
            }
        }
    }

    @Test
    fun storeIgnoresAndCleansUpLegacyKeysAndIsolatesPermissions() {
        val prefs = InMemorySharedPreferences()
        val mic = "android.permission.RECORD_AUDIO"
        val notif = "android.permission.POST_NOTIFICATIONS"
        // Legacy build wrote bare permission key = true before prompt answered.
        prefs.edit().putBoolean(mic, true).putBoolean(notif, true).apply()

        val store = PermissionRecoveryStore(prefs)
        assertFalse("legacy bare boolean must not force App Info", store.isPermanentlyDenied(mic))
        assertFalse("legacy bare boolean must not force App Info", store.isPermanentlyDenied(notif))

        store.setPermanentlyDenied(mic, true)
        assertTrue(store.isPermanentlyDenied(mic))
        assertFalse(store.isPermanentlyDenied(notif))
        assertFalse("legacy key must be removed on write", prefs.contains(mic))

        store.clear(mic)
        assertFalse(store.isPermanentlyDenied(mic))
        assertFalse(prefs.contains(PermissionRecoveryStore.keyFor(mic)))

        store.clear(notif)
        assertFalse("legacy key must be removed on clear", prefs.contains(notif))
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            @Suppress("UNCHECKED_CAST") (data[key] as? MutableSet<String> ?: defValues)
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = key in data
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { if (key != null) updates[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply { if (key != null) updates[key] = values }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { if (key != null) updates[key] = value }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { if (key != null) updates[key] = value }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { if (key != null) updates[key] = value }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { if (key != null) updates[key] = value }
            override fun remove(key: String?): SharedPreferences.Editor = apply { if (key != null) { removals.add(key); updates.remove(key) } }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true; updates.clear(); removals.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                data.putAll(updates)
            }
        }
    }
}
