package com.envi.wispr.paste

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome: detects other enabled accessibility services (failing closed on malformed entries)
 * so shared-accessibility gating suppresses the rating card.
 */
class AccessibilityPermissionOthersTest {
    private val own = "com.envi.wispr"
    private val ours = "com.envi.wispr/com.envi.wispr.paste.PasteAccessibilityService"

    @Test
    fun onlyOurOwnServiceOrNothingLeavesTheRatingCardFree() {
        assertFalse(AccessibilityPermission.othersIn(null, own))
        assertFalse(AccessibilityPermission.othersIn("", own))
        assertFalse(AccessibilityPermission.othersIn(ours, own))
        assertFalse("the short form of ours", AccessibilityPermission.othersIn("com.envi.wispr/.paste.PasteAccessibilityService", own))
    }

    @Test
    fun anyOtherEnabledServiceOrAnUnreadableEntryCounts() {
        val switchAccess = "com.google.android.accessibility.switchaccess/.SwitchAccessService"
        assertTrue(AccessibilityPermission.othersIn("$ours:$switchAccess", own))
        assertTrue(AccessibilityPermission.othersIn(switchAccess, own))
        assertTrue("fails closed", AccessibilityPermission.othersIn("$ours:not-a-component", own))
    }
}
