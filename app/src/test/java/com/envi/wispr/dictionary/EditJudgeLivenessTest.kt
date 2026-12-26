package com.envi.wispr.dictionary

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Product Outcome (#589): an older judge's end never clears a newer judge's request (uses JVM SystemClock default stub). */
class EditJudgeLivenessTest {
    private class DeadBinder : android.os.Binder() {
        override fun linkToDeath(recipient: android.os.IBinder.DeathRecipient, flags: Int) = Unit
    }

    @Test fun `only a request's own end clears it`() {
        val far = android.os.SystemClock.elapsedRealtime() + 60_000L
        val first = EditJudgeLiveness.sent(DeadBinder(), far)
        val second = EditJudgeLiveness.sent(DeadBinder(), far)
        EditJudgeLiveness.ended(first)
        assertTrue(EditJudgeLiveness.busy)
        EditJudgeLiveness.ended(second)
        assertFalse(EditJudgeLiveness.busy)
    }
}
