package com.envi.wispr.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product outcome (#639): when this fails, someone on a phone with room waits for a needless polish load on every
 * dictation, a small phone holds both models at once, or the app overrides a choice the user made.
 * REVERT: ignore the phone's size, a stored Never, or the user's choice in [MemorySaver.isOn]; each turns its own row red.
 */
class MemorySaverTest {
    private val line = MemorySaver.FAST_FROM_TOTAL_BYTES
    private val timed = SpeechModelUnload.entries - SpeechModelUnload.NEVER

    @Test fun thePhonesSizeDecidesUntilTheUserDoes() {
        // What phones sold as 6, 8 and 12 GB report, and the exact line.
        for (unload in timed) {
            assertTrue(MemorySaver.isOn(null, unload, 5_600L * 1_024 * 1_024))
            assertTrue(MemorySaver.isOn(null, unload, line - 1))
            assertFalse(MemorySaver.isOn(null, unload, line))
            assertFalse(MemorySaver.isOn(null, unload, 7_300L * 1_024 * 1_024))
            assertFalse(MemorySaver.isOn(null, unload, 11_000L * 1_024 * 1_024))
        }
    }

    @Test fun anUnreadableSizeKeepsMemorySaverOn() {
        for (unreadable in listOf(null, 0L, -1L)) {
            assertTrue("$unreadable", MemorySaver.isOn(null, SpeechModelUnload.DEFAULT, unreadable))
        }
    }

    @Test fun aStoredNeverStaysFastOnEveryPhone() {
        for (bytes in listOf(null, line - 1, line)) assertFalse("$bytes", MemorySaver.isOn(null, SpeechModelUnload.NEVER, bytes))
    }

    @Test fun theUsersOwnChoiceAlwaysWins() {
        for (unload in SpeechModelUnload.entries) for (bytes in listOf(null, line - 1, line)) for (choice in listOf(true, false)) {
            assertEquals(choice, MemorySaver.isOn(choice, unload, bytes))
        }
    }

    @Test fun aFreshInstallHasMadeNoChoice() = assertNull(AppPreferencesState().memorySaverChoice)
}
