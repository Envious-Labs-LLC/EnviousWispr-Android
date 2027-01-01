package com.envi.wispr.ui

import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.app.UiAutomation
import android.view.KeyCharacterMap
import android.view.inspector.WindowInspector
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.assertIsFocused
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.envi.wispr.feedback.FeedbackController
import com.envi.wispr.snippets.newSnippet
import com.envi.wispr.snippets.save
import com.envi.wispr.snippets.snippetStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Product Outcome. When this fails, opening a settings page and coming back drops the user somewhere
 * other than where they were, or leaves them on a page with no way out.
 *
 * **This is the repo's first test that can press a button** (#48). Everything about `ui/AppShell.kt`
 * was covered either by a person driving the phone, which is the right oracle for how a screen FEELS and
 * the wrong one for a regression that appears months later, or by reading the file as source TEXT in
 * `paste/AutoPasteWiringTest`, which is a drift guard over string literals and cannot press anything.
 *
 * It drives the REAL activity rather than a harness. `AppShell` takes UI state plus one grouped-actions
 * holder and queries WorkManager, so standing up a fake would mostly test the fake
 * (`testing-philosophy.md`: a unit test that stubs the service is a Harness Contract test, whatever it
 * is named). `createAndroidComposeRule` launches what the user launches.
 */
/** A fresh process re-verifies the downloaded models (about 1.1 GB) before setup offers "Set up later". */
private const val MODEL_CHECK_BOUND_MS = 120_000L

@RunWith(AndroidJUnit4::class)
class AppShellNavigationTest {

    @get:Rule val composeRule = createAndroidComposeRule<SettingsActivity>()

    /**
     * Get to the shell, and REFUSE to continue if that did not work.
     *
     * Onboarding replaces the whole shell and returns early, so a device that has not completed it has
     * no navigation to drive. An earlier version skipped that case with `assumeTrue`, and that was a
     * false green of the worst kind: the Android XML writer reports an assumption failure as a PASS with
     * `failures="0"` and `skipped="0"`, so two tests that never executed a single assertion read as two
     * green rows. Two mutation controls, one disabling the back handler and one making the back arrow do
     * nothing, both came back green before this was found.
     *
     * The scenario is stageable, so it is staged rather than skipped: onboarding offers "Set up later".
     * And the precondition is ASSERTED, because a test that configures its own precondition and does not
     * check it landed goes on to exercise the default and pass having tested nothing
     * (`validation-discipline.md` RULE: verify-the-feature-not-the-crash).
     */
    @Before
    fun reachTheShell() {
        composeRule.waitForIdle()
        // Since the guide-first setup (#476), "Set up later" shows only on the permissions step, after both models
        // are verified, and a fresh process re-verifies them on the downloads step first. Wait on the screen's own
        // semantics for either way forward; the bound only fails the row, naming what it saw.
        val onward = hasText("Set up later") or hasContentDescription("Open settings menu")
        composeRule.waitUntil("setup's permissions step or the shell (are both models downloaded on this device?)", MODEL_CHECK_BOUND_MS) {
            composeRule.onAllNodes(onward).fetchSemanticsNodes().isNotEmpty()
        }
        if (present(hasText("Set up later"))) {
            composeRule.onNodeWithText("Set up later").performClick()
            composeRule.waitForIdle()
        }
        // Every row starts with no settings page open, and this is ASSERTED, never repaired. The activity rule
        // launches a NEW activity for each row, with no saved state, and the open page lives only in that
        // activity's `rememberSaveable`; so the reset is the rule's own fresh launch. An earlier version closed a
        // left-open page by pressing the Back arrow here, which is itself under test: breaking the arrow then
        // reddened every row instead of only the rows that press it, so a control said less than it should. A page
        // still open here means that state now outlives the activity, and this names it instead of hiding it.
        check(!present(hasContentDescription("Back"))) {
            "a settings page is already open as the row starts, so the open page outlived the last row's activity"
        }
        composeRule.onNodeWithContentDescription("Open settings menu")
            .assertExists("the shell never appeared, so nothing below tested navigation")
    }

    /**
     * Whether exactly one node matches, WITHOUT swallowing anything else.
     *
     * The first version wrapped `assertExists()` in `runCatching`, which turns every throwable into
     * "absent": an ambiguous match, a synchronisation failure, a broken matcher. In setup that silently
     * skips a required action, and in a negative check it passes for the wrong reason. Counting nodes
     * answers only the question asked, and an ambiguous match is a loud failure rather than a false
     * "no". Absence in the tests themselves is asserted with `assertDoesNotExist`, which is the API for
     * it; this helper exists for setup (the conditional \"Set up later\" probe and the no-open-page precondition)
     * and for the one row that must name what it found when the arrow outlives its page.
     */
    private fun present(matcher: SemanticsMatcher): Boolean {
        val count = composeRule.onAllNodes(matcher).fetchSemanticsNodes().size
        check(count <= 1) { "expected at most one node matching $matcher, found $count" }
        return count == 1
    }

    /** Product Outcome: a report draft survives dismissal/rotation and an invalid reply address cannot be submitted. */
    @Test
    fun feedbackKeepsItsDraftAndRefusesAnInvalidReplyAddress() {
        composeRule.onNodeWithContentDescription("Send feedback").performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onNodeWithText("Feedback message").fetchSemanticsNode().config
                .getOrNull(SemanticsProperties.Disabled) == null
        }
        composeRule.onNodeWithText("Feedback message").assertIsEnabled()
        composeRule.onNodeWithText("Send", substring = false).assertIsNotEnabled()
        composeRule.onNodeWithText("Feedback message").performTextReplacement("UAT draft: keep my report when I close the form.")
        composeRule.onNodeWithText("Email (optional, if you'd like a reply)").performTextReplacement("invalid-email")
        composeRule.onNodeWithText("Please check your email address, or leave it empty.").assertExists()
        composeRule.onNodeWithText("Send", substring = false).assertIsNotEnabled()
        composeRule.onNodeWithText("Close").performScrollTo().performClick()
        composeRule.onNodeWithContentDescription("Send feedback").performClick()
        composeRule.onNodeWithText("Feedback message").assertTextContains("UAT draft: keep my report when I close the form.")
        // Both explicit choices survive recreation, independently of this build's telemetry default.
        composeRule.waitUntil(5_000) {
            composeRule.onNodeWithContentDescription("Include diagnostics").fetchSemanticsNode().config
                .getOrNull(SemanticsProperties.Disabled) == null
        }
        val diagnostics = composeRule.onNodeWithContentDescription("Include diagnostics")
        if (diagnostics.fetchSemanticsNode().config[SemanticsProperties.ToggleableState] != ToggleableState.On) {
            diagnostics.performScrollTo().performClick()
        }
        diagnostics.assertIsOn()
        composeRule.activityRule.scenario.recreate()
        composeRule.onNodeWithContentDescription("Include diagnostics").assertIsOn()
        composeRule.onNodeWithContentDescription("Include diagnostics").performScrollTo().performClick()
        composeRule.onNodeWithContentDescription("Include diagnostics").assertIsOff()
        composeRule.activityRule.scenario.recreate()
        composeRule.onNodeWithContentDescription("Include diagnostics").assertIsOff()
        composeRule.onNodeWithText("Feedback message").assertTextContains("UAT draft: keep my report when I close the form.")
        composeRule.onNodeWithText("Send", substring = false).assertIsNotEnabled()
        // This is our emulator's synthetic draft, not the founder's correspondence.
        composeRule.onNodeWithText("Feedback message").performTextReplacement("")
        composeRule.onNodeWithText("Email (optional, if you'd like a reply)").performTextReplacement("")
        composeRule.onNodeWithText("Close").performScrollTo().performClick()
    }

    /** Product Outcome: a stale form cannot borrow another opening's permission to edit, consent or Send. */
    @Test
    fun anOlderFeedbackPresentationCannotActForTheNewerOne() {
        composeRule.onNodeWithContentDescription("Send feedback").performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onNodeWithText("Feedback message").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Disabled) == null
        }
        composeRule.onNodeWithText("Feedback message").performTextReplacement("UAT current draft.")
        composeRule.onNodeWithText("Email (optional, if you'd like a reply)").performTextReplacement("")
        composeRule.onNodeWithText("Send", substring = false).assertIsEnabled()
        val controller = FeedbackController.of(composeRule.activity)
        var newer = 0L
        composeRule.runOnUiThread {
            val old = controller.state.presentation
            newer = controller.open(restoredConsent = false)
            val expectedPhase = controller.state.phase
            val expectedProblem = controller.state.problem
            controller.edit(old, "UAT stale corruption.", "")
            controller.includeDiagnostics(old, true)
            controller.send(old)
            assertEquals("UAT current draft.", controller.state.draft.message)
            assertEquals(false, controller.state.includeDiagnostics)
            assertEquals(expectedPhase, controller.state.phase)
            assertEquals(expectedProblem, controller.state.problem)
        }
        composeRule.onNodeWithText("Send", substring = false).assertIsNotEnabled()
        composeRule.runOnUiThread {
            controller.edit(newer, "", "")
            controller.close(newer)
        }
        composeRule.onNodeWithText("Close").performScrollTo().performClick()
    }

    /** Product Outcome: real rapid keyboard events cannot be overwritten by an older Flow projection. */
    @Test
    fun feedbackRetainsEveryCharacterFromRapidKeyboardInput() {
        composeRule.onNodeWithContentDescription("Send feedback").performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onNodeWithText("Feedback message").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Disabled) == null
        }
        val field = composeRule.onNodeWithText("Feedback message")
        field.performTextReplacement("")
        field.performClick()
        val automation = InstrumentationRegistry.getInstrumentation()
            .getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val originalInfo = automation.serviceInfo
        val info = automation.serviceInfo
        info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = info
        try {
            composeRule.waitUntil(5_000) {
                automation.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            }
            composeRule.waitUntil(5_000) {
                var ready = false
                composeRule.runOnUiThread {
                    val root = WindowInspector.getGlobalWindowViews().singleOrNull { it.hasWindowFocus() }
                    val focused = root?.findFocus()
                    val input = composeRule.activity.getSystemService(InputMethodManager::class.java)
                    ready = focused != null && input.isActive(focused) && input.isAcceptingText
                }
                ready && field.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused) == true
            }
            field.assertIsFocused()
            val expected = "UAT #423 Android feedback with diagnostics. No reply needed."
            val events = checkNotNull(KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(expected.toCharArray()))
            // Keep the rapid batch, but wait for the last existing event's delivery before observing it.
            events.forEachIndexed { index, event ->
                check(automation.injectInputEvent(event, index == events.lastIndex)) { "Keyboard event $index was refused" }
            }
            try {
                composeRule.waitUntil(5_000) {
                    field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text == expected
                }
            } catch (failure: Throwable) {
                val actual = field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text
                val state = FeedbackController.of(composeRule.activity).state
                println("Rapid keyboard mismatch: expected=${org.json.JSONObject.quote(expected)} actual=${org.json.JSONObject.quote(actual)} " +
                    "expectedLength=${expected.length} actualLength=${actual.length} " +
                    "controller=${org.json.JSONObject.quote(state.draft.message)} revision=${state.draft.revision} " +
                    "presentation=${state.presentation} phase=${state.phase}")
                throw failure
            }
            assertEquals(expected, field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            field.performTextReplacement("")
            composeRule.onNodeWithText("Close").performScrollTo().performClick()
        } finally { automation.serviceInfo = originalInfo }
    }

    @Test
    fun aSettingsPageTakesOverTheBarsAndTheSystemBackGestureLeavesIt() {
        // Leave the landing tab, so the app is not sitting on its default while this runs.
        composeRule.onNode(transcriptionTab).performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("Open settings menu").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Storage").performScrollTo().performClick()
        composeRule.waitForIdle()

        // On a settings page: a way out, and no tab bar behind it.
        composeRule.onNodeWithContentDescription("Back").assertIsDisplayed()
        composeRule.onNodeWithText("Space used by files in the models folder.").assertIsDisplayed()
        composeRule.onNodeWithText("AI Polish").assertDoesNotExist()

        // The SYSTEM back gesture, not the arrow. Both must work, and this is the one a person testing
        // by hand is least likely to try every time.
        composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("AI Polish").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Open settings menu").assertIsDisplayed()
        if (present(hasContentDescription("Back"))) {
            throw AssertionError("the way out must be gone once there is nothing to leave: 'Back' is still on screen")
        }
    }

    /**
     * The open page is `rememberSaveable` so a rotation or a process restart keeps the user where they
     * were. Neither row above recreates the activity (#190 review G1), so this one does: `recreate()` runs
     * the save, destroy and restore cycle a configuration change runs. REVERT: replace `settingsPageName`'s
     * `rememberSaveable` with `remember`; the restored Storage assertion turns red.
     */
    @Test
    fun anOpenSettingsPageSurvivesActivityRecreation() {
        composeRule.onNodeWithContentDescription("Open settings menu").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Storage").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Space used by files in the models folder.").assertIsDisplayed()

        composeRule.activityRule.scenario.recreate()
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("Back").assertIsDisplayed()
        composeRule.onNodeWithText("Space used by files in the models folder.").assertIsDisplayed()
    }

    @Test
    fun theBackArrowAlsoLeavesASettingsPage() {
        composeRule.onNodeWithContentDescription("Open settings menu").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Storage").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Back").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("Open settings menu").assertIsDisplayed()
        composeRule.onNodeWithText("AI Polish").assertIsDisplayed()
    }

    /**
     * #48: leaving a settings page returns to the tab that was selected before it, not to the landing tab.
     *
     * The matcher is the bar item itself (role Tab), so no screen heading or drawer row with the same word can
     * answer. Selection is read on BOTH tabs, before leaving and after returning: the precondition proves the
     * matcher sees the selection move off History, so the final read cannot pass on a node that never reports
     * it. REVERT: make `closePages` in `AppShell` also set the destination to History; the last two reads go red.
     */
    @Test
    fun leavingASettingsPageReturnsToTheTabYouLeft() {
        composeRule.onNode(tab("Transcription")).performClick()
        composeRule.waitForIdle()
        composeRule.onNode(tab("Transcription")).assertIsSelected()
        composeRule.onNode(tab("History")).assertIsNotSelected()

        composeRule.onNodeWithContentDescription("Open settings menu").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Storage").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Back").performClick()
        composeRule.waitForIdle()

        composeRule.onNode(tab("Transcription")).assertIsSelected()
        composeRule.onNode(tab("History")).assertIsNotSelected()
    }

    @Test
    fun drawerSearchJumpsToAppearanceAndShowsSectionCue() {
        composeRule.onNodeWithContentDescription("Open settings menu").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Search settings").performClick()
        composeRule.waitForIdle()

        composeRule.onNode(hasSetTextAction() and hasText("Search settings")).performTextReplacement("dark mode")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Matches \u201Cdark mode\u201D").assertIsDisplayed()
        composeRule.onNodeWithText("Theme").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("How EnviousWispr looks on this phone.").assertIsDisplayed()
        composeRule.onNodeWithText("Look for Theme").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Back").performClick()
        composeRule.waitForIdle()
    }

    @Test
    fun snippetsKeepsItsSavedEntryAndSelectionAcrossRecreationThenReturnsToWords() {
        val store = composeRule.activity.applicationContext.snippetStore
        val fixture = newSnippet("review navigation sample", "Saved navigation example")
        runBlocking { store.updateData { it.save(null, fixture) } }
        try {
            composeRule.onNode(tab("Dictionary")).performClick()
            composeRule.onNode(tab("Words")).assertIsSelected()
            composeRule.onNode(tab("Snippets")).performClick()
            fun assertLibrary() {
                composeRule.waitUntil("saved snippet should appear in the library", 5_000) {
                    present(hasText("Saved navigation example"))
                }
                composeRule.onNode(tab("Snippets")).assertIsSelected()
                composeRule.onNodeWithText("Saved navigation example").performScrollTo().assertIsDisplayed()
            }
            assertLibrary()
            composeRule.activityRule.scenario.recreate()
            assertLibrary()
            composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
            composeRule.onNode(tab("Dictionary")).assertIsSelected()
            composeRule.onNode(tab("Words")).assertIsSelected()
        } finally {
            runBlocking {
                store.updateData { library ->
                    library.copy(snippets = library.snippets.filterNot { it.id == fixture.id })
                }
            }
        }
    }

    /** Product outcome. The menu acts on its own row and only confirmed selections are removed. */
    @Test
    fun snippetMenusEditSelectAndDeleteOnlyTheChosenEntries() {
        val store = composeRule.activity.applicationContext.snippetStore
        val first = newSnippet("menu greeting", "Hello from the team")
        val second = newSnippet("menu sign off", "Best wishes")
        val keep = newSnippet("menu address", "Studio 2")
        val staged = runBlocking { store.updateData { it.save(null, keep).save(null, second).save(null, first) } }
        fun openMenu(name: String) {
            val menu = hasContentDescription("More options for $name")
            composeRule.waitUntil("menu for $name", 5_000) { present(menu) }
            composeRule.onNode(menu).performScrollTo().assertIsDisplayed().performClick()
        }
        fun dialog(label: String) = composeRule.onNode(hasText(label) and hasAnyAncestor(isDialog()))
        try {
            composeRule.onNode(tab("Dictionary")).performClick()
            composeRule.onNode(tab("Snippets")).performClick()
            openMenu(second.trigger)
            composeRule.onNode(hasText("Edit") and !hasText("Command word")).performClick()
            composeRule.onNode(hasSetTextAction() and hasText("Text to insert")).assertTextContains("Best wishes")
            composeRule.onNodeWithText("Cancel").performClick()

            openMenu(second.trigger)
            composeRule.onNodeWithText("Delete").performClick()
            dialog("Delete snippet?").assertIsDisplayed()
            dialog(second.trigger).assertIsDisplayed()
            dialog("Cancel").performClick()
            assertEquals(staged, runBlocking { store.data.first() })

            openMenu(first.trigger)
            composeRule.onNodeWithText("Select").performClick()
            composeRule.onNodeWithText(first.trigger).assertIsOn()
            composeRule.onNodeWithText(second.trigger).assertIsOff().performClick()
            composeRule.onNodeWithText("2 selected").assertIsDisplayed()
            composeRule.activityRule.scenario.recreate()
            composeRule.waitUntil("selected snippets after rotation", 5_000) { present(hasText(second.trigger)) }
            composeRule.onNodeWithText(first.trigger).assertIsOn()
            composeRule.onNodeWithText(second.trigger).assertIsOn()
            composeRule.onNodeWithText("Delete").performClick()
            dialog("Delete 2 snippets?").assertIsDisplayed()
            dialog("Cancel").performClick()
            composeRule.onNodeWithText("2 selected").assertIsDisplayed()
            composeRule.onNodeWithText("Delete").performClick()
            dialog("Delete").performClick()
            composeRule.waitUntil("unselected snippet available again", 5_000) {
                present(hasContentDescription("More options for menu address"))
            }
            assertEquals(staged.copy(snippets = staged.snippets.drop(2)), runBlocking { store.data.first() })
        } finally {
            val ids = setOf(first.id, second.id, keep.id)
            runBlocking {
                store.updateData { library -> library.copy(snippets = library.snippets.filterNot { it.id in ids }) }
            }
        }
    }

    /** Product outcome. The visible Edit action must change only the command and update the example. */
    @Test
    fun editCommandWordShowsOneLiveExampleAndPreservesSnippets() {
        val store = composeRule.activity.applicationContext.snippetStore
        val original = runBlocking { store.data.first() }
        val fixture = newSnippet("project signature test", "A sample sign-off")
        val nextWord = if (original.keyword == "insert") "paste" else "insert"
        val staged = runBlocking { store.updateData { it.save(null, fixture) } }
        val action = hasText("Command word") and hasText("Edit") and hasClickAction()
        val editor = hasText("One spoken word") and hasSetTextAction()
        try {
            composeRule.onNode(tab("Dictionary")).performClick()
            composeRule.onNode(tab("Snippets")).performClick()
            composeRule.waitUntil("editable command row", 5_000) { present(action) }
            composeRule.onNode(action).assertIsDisplayed().performClick()
            composeRule.onNode(editor).assertTextContains(original.keyword).performTextReplacement("two words")
            composeRule.onNodeWithText("Save").assertIsNotEnabled()
            composeRule.onNodeWithText("Cancel").performClick()
            composeRule.onNode(action).performClick()
            composeRule.onNode(editor).assertTextContains(original.keyword).performTextReplacement(nextWord)
            composeRule.onNodeWithText("Save").performClick()
            val example = hasText("Say “$nextWord project signature test”")
            composeRule.waitUntil("updated spoken example", 5_000) { present(action and example) }
            composeRule.onNodeWithText("Say your command word, then a trigger to insert the saved text.").assertDoesNotExist()
            composeRule.onNodeWithText("Command word: $nextWord").assertDoesNotExist()
            val saved = runBlocking { store.data.first() }
            assertEquals(nextWord, saved.keyword)
            assertEquals(staged.snippets, saved.snippets)
        } finally {
            runBlocking {
                store.updateData { library ->
                    library.copy(
                        keyword = if (library.keyword == nextWord) original.keyword else library.keyword,
                        snippets = library.snippets.filterNot { it.id == fixture.id },
                    )
                }
            }
        }
    }

    @Test
    fun searchOpensSnippetsOverHistoryAndWordsCanBeSelectedExplicitly() {
        fun openLibrary() {
            composeRule.onNode(tab("History")).assertIsSelected()
            composeRule.onNodeWithContentDescription("Open settings menu").performClick()
            composeRule.onNodeWithText("Search settings").performClick()
            composeRule.onNode(hasSetTextAction() and hasText("Search settings")).performTextReplacement("snippets")
            composeRule.onNodeWithText("Snippets").performClick()
            composeRule.onNode(tab("Snippets")).assertIsSelected()
        }
        openLibrary()
        composeRule.onNodeWithContentDescription("Back").performClick()
        openLibrary()
        composeRule.onNode(tab("Words")).performClick()
        composeRule.onNode(tab("Dictionary")).assertIsSelected()
        composeRule.onNode(tab("Words")).assertIsSelected()
    }

    @Test
    fun drawerOpensFloatingButtonVisibilityAndExistingPermissionHelp() {
        composeRule.onNodeWithContentDescription("Open settings menu").performClick()
        composeRule.onNodeWithText("Snippets").assertDoesNotExist()
        composeRule.onNodeWithText("Floating button").performClick()
        composeRule.onNodeWithText("Hide in an app").assertIsDisplayed()
        composeRule.onNodeWithText("Show on password boxes").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Back").performClick()
        composeRule.onNodeWithContentDescription("Open settings menu").performClick()
        composeRule.onNodeWithText("Permissions").performScrollTo().performClick()
        composeRule.onNodeWithText("Auto-paste access").performScrollTo().assertIsDisplayed()
    }

    /** A bottom-bar item by its label: the node with role Tab, which `NavigationBarItem` merges its label into. */
    private fun tab(label: String) = hasText(label) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)

    /** The Transcription tab, used to move OFF the landing tab so the app is not sitting on its default while a row runs. */
    private val transcriptionTab = tab("Transcription")
}
