package com.envi.wispr.about

import android.app.Activity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.tasks.Task
import com.google.android.play.core.review.ReviewInfo
import com.google.android.play.core.review.ReviewManager
import com.google.android.play.core.review.testing.FakeReviewManager
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Product Outcome (over Play's `FakeReviewManager`, #611): the production Play adapter ensures the card Play prepares is the one launched.
 * The fake refuses a launch with any other [ReviewInfo], so a successful launch Task proves the hand-over (uses bare `Activity()` token).
 */
@RunWith(AndroidJUnit4::class)
class PlayReviewGatewayDeviceTest {
    private class Recording(private val fake: FakeReviewManager) : ReviewManager {
        val launches = mutableListOf<Task<Void>>()
        override fun requestReviewFlow(): Task<ReviewInfo> = fake.requestReviewFlow()
        override fun launchReviewFlow(activity: Activity, info: ReviewInfo): Task<Void> =
            fake.launchReviewFlow(activity, info).also { launches += it }
    }

    @Test
    fun theCardPlayPreparedIsTheOneLaunched() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val manager = Recording(FakeReviewManager(instrumentation.targetContext))
        // The fake never touches the activity; a bare one stands in for the screen.
        lateinit var activity: Activity
        instrumentation.runOnMainSync { activity = Activity() }

        val outstanding = java.util.concurrent.atomic.AtomicBoolean(false)
        val flow = withTimeout(10_000) { playReviewGateway({ manager }, activity, outstanding).request() }
        assertTrue("Play answered, so the next visit may ask again", !outstanding.get())
        flow.launch()

        assertEquals(1, manager.launches.size)
        val launch = manager.launches.single()
        assertTrue("the fake refuses any ReviewInfo but the one it prepared", launch.isComplete && launch.isSuccessful)
    }
}
