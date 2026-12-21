package com.envi.wispr.about

import android.app.Activity
import android.os.Bundle
import android.widget.Toast
import com.envi.wispr.telemetry.AnalyticsEvent
import com.envi.wispr.telemetry.Telemetry

/** The rating notification's tap (#671): opens the Play listing and leaves. It has no screen of its own. */
class RatingLinkActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            val opened = PlayStoreLink.open(this)
            Telemetry.capture(AnalyticsEvent.ReviewNoticeOpened(opened))
            if (!opened) Toast.makeText(this, "Google Play could not be opened on this phone.", Toast.LENGTH_LONG).show()
        }
        finish()
    }
}
