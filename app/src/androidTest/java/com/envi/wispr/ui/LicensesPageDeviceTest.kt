package com.envi.wispr.ui

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Bound on the off-main-thread read of about 1 MB of notices; a failure bound, not the wait. */
private const val NOTICES_BOUND_MS = 10_000L

/**
 * Product Outcome (audit P1-3). When this fails, Settings → Licenses shows no notices or only the first file's, or
 * rotating the phone deep in the notices sends the reader back to the top.
 *
 * Renders the real `LicensesPage`, which now reads both notices assets from this APK itself (the activity no longer
 * hands it a string). The page signals it is done by replacing its "Loading notices" line with the notices list.
 * REVERT: compose the notices list while loading (one list for both states); the restored row lands near the top
 * and `aRestoredLicensesPageKeepsTheReadersPlace` goes red.
 */
@RunWith(AndroidJUnit4::class)
class LicensesPageDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val legal = "Copyright (C) 2026 Envious Labs LLC"
    private val first = "EnviousWispr Android proof of concept third-party notices"
    private val deps = "PART 2 - MAVEN DEPENDENCIES ON THE RELEASE RUNTIME CLASSPATH"

    /** The first paragraph of the Rust notices file, scrolled past main and deps notices. */
    private val rust = "EnviousWispr Android: Rust crates in the dictionary word reader"

    private fun awaitNotices() = compose.waitUntil(NOTICES_BOUND_MS) {
        compose.onAllNodesWithText("Loading notices").fetchSemanticsNodes().isEmpty()
    }

    @Test fun licensesShowNoticesFromTheApk() {
        compose.setContent { MaterialTheme { LicensesPage() } }
        awaitNotices()
        compose.onNodeWithText(legal, substring = true).assertIsDisplayed()
        compose.onNodeWithText(first).assertIsDisplayed()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(deps, substring = true))
        compose.onNodeWithText(deps, substring = true).assertIsDisplayed()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(rust, substring = true))
        compose.onNodeWithText(rust, substring = true).assertIsDisplayed()
    }

    @Test fun aRestoredLicensesPageKeepsTheReadersPlace() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { MaterialTheme { LicensesPage() } }
        awaitNotices()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(rust, substring = true))
        compose.onNodeWithText(rust, substring = true).assertIsDisplayed()

        restoration.emulateSavedInstanceStateRestore()
        awaitNotices()

        compose.onNodeWithText(rust, substring = true).assertIsDisplayed()
    }
}
