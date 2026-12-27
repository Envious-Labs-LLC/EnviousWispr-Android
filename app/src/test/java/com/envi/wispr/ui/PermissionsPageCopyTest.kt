package com.envi.wispr.ui

import com.envi.wispr.paste.AccessibilityPermissionCheck
import com.envi.wispr.paste.AutoPasteAvailability
import com.envi.wispr.providers.PolishMode
import com.envi.wispr.providers.ui.ProviderSettingsUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * PRODUCT OUTCOME. These tests check the copy helpers the Permissions page renders from (`autoPasteNotice`,
 * `calmAutoPasteNotice`, the readiness row subtitle), not the rendered screen. These tests check the expected copy and battery
 * flag the helpers return for the supplied facts. When this fails, for example, a helper tells a user whose
 * auto-paste Android switched off to finish first-time setup, or claims a cause it cannot know (#131), or (#622)
 * omits that Android's notice is expected, adds the battery tip or flag when the supplied fact is not `false`, or
 * drops them when it is. Literals rather than the code that renders them: the #131 rows are the founder's approved wording (Gate 2, 2026-10-01); the #622 notice and battery
 * rows are the plan's copy approved at Gate 2 on 2026-12-10, and the ready-row suffix was added in code review. The cards'
 * one-line lead plus bullet steps, and the shorter ready-row suffix, follow the founder's 2026-12-11 phone-pass request to
 * replace the single paragraph with bullets people would read.
 */
class PermissionsPageCopyTest {

    @Test
    fun eachAutoPasteStateHasItsApprovedCardAndRow() {
        val cards = mapOf(
            AutoPasteAvailability.LIVE to null,
            AutoPasteAvailability.NOT_PERMITTED to null,
            AutoPasteAvailability.PERMITTED_NOT_RUNNING to AutoPasteNotice(
                "Auto-paste is not connected",
                "Your words will not go into the field until it reconnects.",
                listOf("If it stays disconnected, turn EnviousWispr off and then on in Accessibility settings."),
            ),
            AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY to AutoPasteNotice(
                "Auto-paste was switched off",
                "This can happen when the app is stopped, or when Android’s floating accessibility button is tapped.",
                listOf(
                    "Turn EnviousWispr back on in Accessibility settings.",
                    "Leave the EnviousWispr shortcut off.",
                    "After you turn EnviousWispr back on, Android may show a “full device access” notice. That is normal for accessibility apps.",
                ),
            ),
        )
        assertEquals(AutoPasteAvailability.entries.toSet(), cards.keys)
        cards.forEach { (autoPaste, card) -> assertEquals("card for $autoPaste", card, autoPasteNotice(autoPaste, shortcutOn = false)) }

        val rows = mapOf(
            // REVERT the #622 suffix and the LIVE row subtitle returned here loses the explanation of Android's notice.
            AutoPasteAvailability.LIVE to "Ready for side-button dictation. A “full device access” notice from Android " +
                "is normal for accessibility apps.",
            AutoPasteAvailability.NOT_PERMITTED to "Needs accessibility permission",
            AutoPasteAvailability.PERMITTED_NOT_RUNNING to
                "Turned on but not connected. Words will not go into the field until it reconnects.",
            AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY to "Switched off. Turn it back on in Accessibility settings.",
        )
        assertEquals(AutoPasteAvailability.entries.toSet(), rows.keys)
        rows.forEach { (autoPaste, row) -> assertEquals("row for $autoPaste", row, autoPasteRowSubtitle(autoPaste)) }
        assertEquals("Needs attention", AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY.statusDescription())
    }

    /**
     * #475: with an accessibility shortcut assigned to us, the switched-off card names it as a fact, while
     * PERMITTED_NOT_RUNNING, LIVE, and first-time NOT_PERMITTED (`stoppedCleanly = false`) ignore it
     * (clean-stop NOT_PERMITTED is covered in `cleanStopOnReturningInstallShowsCalmRecoveryCardAndActionableRow`).
     * REVERT: drop the `shortcutOn` branch, or stop `calmAutoPasteNotice` passing the readiness fact.
     */
    @Test
    fun anAssignedShortcutIsNamedOnlyOnTheSwitchedOffCard() {
        val named = AutoPasteNotice(
            "Auto-paste was switched off",
            "The EnviousWispr accessibility shortcut is on, and using it can switch auto-paste off.",
            listOf(
                "Turn the EnviousWispr shortcut off.",
                "Turn EnviousWispr back on in Accessibility settings.",
                "After you turn EnviousWispr back on, Android may show a “full device access” notice. That is normal for accessibility apps.",
            ),
        )
        assertEquals(named, autoPasteNotice(AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY, shortcutOn = true))
        AutoPasteAvailability.entries.filter { it != AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY }.forEach { state ->
            assertEquals("$state ignores the shortcut", autoPasteNotice(state, shortcutOn = false), autoPasteNotice(state, shortcutOn = true))
        }
        val ready = AppReadiness(microphoneGranted = true, speechModelReady = true, polishModelReady = true, modelsChecked = true)
        // The resume path's own step (Codex round 1: the fact was read but dropped there). REVERT: leave the
        // shortcut field out of `withPermissionFacts`, and this goes red.
        val refreshed = ready.withPermissionFacts(
            microphoneGranted = true,
            notificationsGranted = false,
            accessibility = com.envi.wispr.paste.AccessibilityPermissionCheck.REVOKED,
            accessibilityShortcutOn = true,
            batteryUnrestricted = null,
        )
        assertEquals("the model facts survive a permission refresh", true, refreshed.requiredModelsReady && refreshed.modelsChecked)
        assertEquals(named, calmAutoPasteNotice(refreshed, AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY))
        assertEquals(false, ready.withPermissionFacts(true, false, com.envi.wispr.paste.AccessibilityPermissionCheck.REVOKED, false, null).accessibilityShortcutOn)
    }

    /**
     * #622 (founder 2026-12-10, Granola's approach): for both calm states, the returned notice adds the battery step last
     * and sets the flag that shows the App info button only when the supplied battery fact is `false`; a supplied
     * `null` (ReadinessViewModel maps unread and failed reads to null, not tested here) or `true` returns the notice
     * unchanged. It
     * compares the whole returned notice (copy and flag) from `autoPasteNotice` and from the three-argument
     * `calmAutoPasteNotice` the Permissions page calls, for both shortcut states, in one ready, AI Polish Off fixture
     * (cloud and on-device polish modes are not checked here); not the rendered button. REVERT: show it on `null` too, drop it from one state, leave the fact out of
     * `withPermissionFacts`, or drop `batteryUnrestricted` from the `autoPasteNotice` call inside the
     * three-argument `calmAutoPasteNotice`. The Permissions page dropping the notice or its flag before rendering is
     * not tested.
     */
    @Test
    fun batteryHelpIsAddedToBothCalmCardsOnlyOnAReadFalse() {
        val help = "To help keep auto-paste on, set battery use to Unrestricted in App info."
        val calm = listOf(AutoPasteAvailability.PERMITTED_NOT_RUNNING, AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY)
        for (state in calm) {
            for (shortcut in listOf(false, true)) {
                val plain = autoPasteNotice(state, shortcut, batteryUnrestricted = null)!!
                assertEquals("$state/$shortcut unread", false, plain.batteryHelp)
                assertEquals("$state/$shortcut unrestricted", plain, autoPasteNotice(state, shortcut, batteryUnrestricted = true))
                assertEquals(
                    "$state/$shortcut restricted",
                    AutoPasteNotice(plain.title, plain.lead, plain.steps + help, batteryHelp = true),
                    autoPasteNotice(state, shortcut, batteryUnrestricted = false),
                )
            }
        }
        listOf(AutoPasteAvailability.LIVE, AutoPasteAvailability.NOT_PERMITTED).forEach { state ->
            assertEquals("$state has no card", null, autoPasteNotice(state, false, batteryUnrestricted = false))
        }
        val ready = AppReadiness(microphoneGranted = true, speechModelReady = true, polishModelReady = true, modelsChecked = true)
        val refreshed = ready.withPermissionFacts(true, false, com.envi.wispr.paste.AccessibilityPermissionCheck.GRANTED, false, false)
        assertEquals(true, calmAutoPasteNotice(refreshed, AutoPasteAvailability.PERMITTED_NOT_RUNNING)?.batteryHelp)
        // The overload PermissionsPage calls (SettingsPages: calmAutoPasteNotice(readiness, autoPaste, providerSettings)).
        val offline = ProviderSettingsUiState(loading = false, mode = PolishMode.OFF)
        for (state in calm) {
            val revoked = if (state == AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY) {
                com.envi.wispr.paste.AccessibilityPermissionCheck.REVOKED
            } else {
                com.envi.wispr.paste.AccessibilityPermissionCheck.GRANTED
            }
            for (shortcut in listOf(false, true)) {
                for (battery in listOf(false, true, null)) {
                    val page = ready.withPermissionFacts(true, false, revoked, shortcut, battery)
                    assertEquals(
                        "$state/$shortcut/$battery on the page path",
                        autoPasteNotice(state, shortcut, batteryUnrestricted = battery),
                        calmAutoPasteNotice(page, state, offline),
                    )
                }
            }
        }
        assertEquals(
            "the not-connected card with the shortcut off does not carry the Android notice phrase",
            false,
            autoPasteNotice(AutoPasteAvailability.PERMITTED_NOT_RUNNING, false)!!.let { card ->
                (listOf(card.lead) + card.steps).any { it.contains("full device access") }
            },
        )
    }

    /** Plan §3.2: with core setup unfinished the red card shows as today and the calm card does not. */
    @Test
    fun switchedOffWithSetupUnfinishedShowsOnlyTheSetupCard() {
        val ready = AppReadiness(microphoneGranted = true, speechModelReady = true, polishModelReady = true, modelsChecked = true)
        val switchedOff = AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY
        listOf(ready.copy(microphoneGranted = false), ready.copy(polishModelReady = false)).forEach { unfinished ->
            assertEquals(true, setupCardShows(unfinished, switchedOff))
            assertEquals(null, calmAutoPasteNotice(unfinished, switchedOff))
        }
        assertEquals(false, setupCardShows(ready, switchedOff))
        assertEquals("Auto-paste was switched off", calmAutoPasteNotice(ready, switchedOff)?.title)
        assertEquals("a never-set-up user keeps the setup card", true, setupCardShows(ready, AutoPasteAvailability.NOT_PERMITTED))
    }

    /** #403: opening the page before the model file check answers showed the red card for 2 to 3 seconds. */
    @Test
    fun modelsNotCheckedYetRaiseNoCard() {
        val unchecked = AppReadiness(microphoneGranted = true)
        assertEquals(false, setupCardShows(unchecked, AutoPasteAvailability.LIVE))
        assertEquals(null, calmAutoPasteNotice(unchecked, AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY))
        // Control: the same snapshot once the check has answered that a model is missing.
        assertEquals(true, setupCardShows(unchecked.copy(modelsChecked = true, speechModelReady = true), AutoPasteAvailability.LIVE))
        // Facts known without the file check still raise it.
        assertEquals(true, setupCardShows(AppReadiness(), AutoPasteAvailability.LIVE))
        assertEquals(true, setupCardShows(unchecked, AutoPasteAvailability.NOT_PERMITTED))
    }

    /** #406: after setup was completed, Continue resumed a flow that cannot reopen, so it did nothing. */
    @Test
    fun continueGoesToTheFirstUnmetNeedOnceSetupWasCompleted() {
        val ready = AppReadiness(microphoneGranted = true, speechModelReady = true, polishModelReady = true, modelsChecked = true)
        val cases = listOf(
            Triple(false, ready.copy(speechModelReady = false), SetupContinue.GUIDED_SETUP),
            Triple(true, ready.copy(speechModelReady = false, polishModelReady = false), SetupContinue.SPEECH_MODEL),
            Triple(true, ready.copy(polishModelReady = false, microphoneGranted = false), SetupContinue.POLISH_MODEL),
            Triple(true, ready.copy(microphoneGranted = false), SetupContinue.MICROPHONE),
            Triple(true, ready.copy(microphoneGranted = false, modelsChecked = false, speechModelReady = false), SetupContinue.MICROPHONE),
            Triple(true, ready, SetupContinue.AUTO_PASTE),
        )
        assertEquals(SetupContinue.entries.toSet(), cases.map { it.third }.toSet())
        cases.forEach { (complete, readiness, expected) ->
            assertEquals("complete=$complete $readiness", expected, setupContinue(complete, readiness))
        }
    }

    /**
     * #622 Part 2: an already-connected install returning with `NOT_PERMITTED` after a clean stop
     * (`autoPasteStoppedCleanly = true`) gets a calm, non-accusatory recovery card and actionable row
     * subtitle, including shortcut guidance, Android's "full device access" notice explanation, and the
     * conditional Unrestricted battery step / App info flag only on a read `false`. First-time setup
     * (`stoppedCleanly = false`) stays untouched, and `stoppedCleanly = true` never alters LIVE,
     * PERMITTED_NOT_RUNNING, or SWITCHED_OFF_UNEXPECTEDLY copy.
     */
    @Test
    fun cleanStopOnReturningInstallShowsCalmRecoveryCardAndActionableRow() {
        val noShortcut = AutoPasteNotice(
            "Auto-paste is off",
            "Your words will not go into the field until auto-paste is back on.",
            listOf(
                "Turn EnviousWispr back on in Accessibility settings.",
                "Leave the EnviousWispr shortcut off.",
                "After you turn EnviousWispr back on, Android may show a “full device access” notice. That is normal for accessibility apps.",
            ),
        )
        val withShortcut = AutoPasteNotice(
            "Auto-paste is off",
            "The EnviousWispr accessibility shortcut is on, and using it can turn auto-paste off.",
            listOf(
                "Turn the EnviousWispr shortcut off.",
                "Turn EnviousWispr back on in Accessibility settings.",
                "After you turn EnviousWispr back on, Android may show a “full device access” notice. That is normal for accessibility apps.",
            ),
        )
        val batteryHelp = "To help keep auto-paste on, set battery use to Unrestricted in App info."

        assertEquals(noShortcut, autoPasteNotice(AutoPasteAvailability.NOT_PERMITTED, shortcutOn = false, batteryUnrestricted = null, stoppedCleanly = true))
        assertEquals(noShortcut, autoPasteNotice(AutoPasteAvailability.NOT_PERMITTED, shortcutOn = false, batteryUnrestricted = true, stoppedCleanly = true))
        assertEquals(
            AutoPasteNotice(noShortcut.title, noShortcut.lead, noShortcut.steps + batteryHelp, batteryHelp = true),
            autoPasteNotice(AutoPasteAvailability.NOT_PERMITTED, shortcutOn = false, batteryUnrestricted = false, stoppedCleanly = true),
        )
        assertEquals(withShortcut, autoPasteNotice(AutoPasteAvailability.NOT_PERMITTED, shortcutOn = true, batteryUnrestricted = null, stoppedCleanly = true))
        assertEquals(withShortcut, autoPasteNotice(AutoPasteAvailability.NOT_PERMITTED, shortcutOn = true, batteryUnrestricted = true, stoppedCleanly = true))
        assertEquals(
            AutoPasteNotice(withShortcut.title, withShortcut.lead, withShortcut.steps + batteryHelp, batteryHelp = true),
            autoPasteNotice(AutoPasteAvailability.NOT_PERMITTED, shortcutOn = true, batteryUnrestricted = false, stoppedCleanly = true),
        )

        // First-time setup (NEVER / stoppedCleanly = false) stays null regardless of shortcut or battery.
        for (shortcut in listOf(false, true)) {
            for (battery in listOf(false, true, null)) {
                assertEquals(
                    "first-time setup stays null ($shortcut/$battery)",
                    null,
                    autoPasteNotice(AutoPasteAvailability.NOT_PERMITTED, shortcut, battery, stoppedCleanly = false),
                )
            }
        }

        // Other availability states ignore stoppedCleanly for both cards and row subtitles.
        AutoPasteAvailability.entries.filter { it != AutoPasteAvailability.NOT_PERMITTED }.forEach { state ->
            for (shortcut in listOf(false, true)) {
                for (battery in listOf(false, true, null)) {
                    assertEquals(
                        "$state card ignores stoppedCleanly",
                        autoPasteNotice(state, shortcut, battery, stoppedCleanly = false),
                        autoPasteNotice(state, shortcut, battery, stoppedCleanly = true),
                    )
                }
            }
            assertEquals(
                "$state row ignores stoppedCleanly",
                autoPasteRowSubtitle(state, stoppedCleanly = false),
                autoPasteRowSubtitle(state, stoppedCleanly = true),
            )
        }

        assertEquals(
            "Off. Turn it back on in Accessibility settings.",
            autoPasteRowSubtitle(AutoPasteAvailability.NOT_PERMITTED, stoppedCleanly = true),
        )
        assertEquals(
            "Needs accessibility permission",
            autoPasteRowSubtitle(AutoPasteAvailability.NOT_PERMITTED, stoppedCleanly = false),
        )

        // Page-path wiring: 2-arg and 3-arg calmAutoPasteNotice and setupCardShows honor autoPasteStoppedCleanly.
        val readyClean = AppReadiness(
            microphoneGranted = true,
            speechModelReady = true,
            polishModelReady = true,
            modelsChecked = true,
            autoPasteStoppedCleanly = true,
        )
        val offline = ProviderSettingsUiState(loading = false, mode = PolishMode.OFF)
        for (shortcut in listOf(false, true)) {
            for (battery in listOf(false, true, null)) {
                val refreshed = readyClean.withPermissionFacts(
                    microphoneGranted = true,
                    notificationsGranted = false,
                    accessibility = AccessibilityPermissionCheck.REVOKED,
                    accessibilityShortcutOn = shortcut,
                    batteryUnrestricted = battery,
                )
                val expected = autoPasteNotice(AutoPasteAvailability.NOT_PERMITTED, shortcut, battery, stoppedCleanly = true)
                assertEquals("2-arg setupCardShows ($shortcut/$battery)", false, setupCardShows(refreshed, AutoPasteAvailability.NOT_PERMITTED))
                assertEquals("3-arg setupCardShows ($shortcut/$battery)", false, setupCardShows(refreshed, AutoPasteAvailability.NOT_PERMITTED, offline))
                assertEquals("2-arg calmAutoPasteNotice ($shortcut/$battery)", expected, calmAutoPasteNotice(refreshed, AutoPasteAvailability.NOT_PERMITTED))
                assertEquals("3-arg calmAutoPasteNotice ($shortcut/$battery)", expected, calmAutoPasteNotice(refreshed, AutoPasteAvailability.NOT_PERMITTED, offline))
            }
        }
    }

    /**
     * #622 Part 2: when core setup is unfinished, a clean stop still shows ONLY the red setup card (never two
     * cards); when models are not checked yet, neither card flashes (matching #403 and SWITCHED_OFF_UNEXPECTEDLY).
     */
    @Test
    fun cleanStopRespectsCoreSetupMutualExclusionAndUncheckedModels() {
        val readyClean = AppReadiness(
            microphoneGranted = true,
            speechModelReady = true,
            polishModelReady = true,
            modelsChecked = true,
            autoPasteStoppedCleanly = true,
        )
        val offline = ProviderSettingsUiState(loading = false, mode = PolishMode.OFF)
        listOf(
            readyClean.copy(microphoneGranted = false),
            readyClean.copy(speechModelReady = false),
        ).forEach { unfinished ->
            assertEquals(true, setupCardShows(unfinished, AutoPasteAvailability.NOT_PERMITTED))
            assertEquals(true, setupCardShows(unfinished, AutoPasteAvailability.NOT_PERMITTED, offline))
            assertEquals(null, calmAutoPasteNotice(unfinished, AutoPasteAvailability.NOT_PERMITTED))
            assertEquals(null, calmAutoPasteNotice(unfinished, AutoPasteAvailability.NOT_PERMITTED, offline))
        }
        val polishMissing = readyClean.copy(polishModelReady = false)
        assertEquals(true, setupCardShows(polishMissing, AutoPasteAvailability.NOT_PERMITTED))
        assertEquals(null, calmAutoPasteNotice(polishMissing, AutoPasteAvailability.NOT_PERMITTED))

        val modelsUnchecked = AppReadiness(microphoneGranted = true, autoPasteStoppedCleanly = true)
        assertEquals(false, setupCardShows(modelsUnchecked, AutoPasteAvailability.NOT_PERMITTED))
        assertEquals(false, setupCardShows(modelsUnchecked, AutoPasteAvailability.NOT_PERMITTED, offline))
        assertEquals(null, calmAutoPasteNotice(modelsUnchecked, AutoPasteAvailability.NOT_PERMITTED))
        assertEquals(null, calmAutoPasteNotice(modelsUnchecked, AutoPasteAvailability.NOT_PERMITTED, offline))

        // Control: first-time setup (autoPasteStoppedCleanly = false) still raises the red setup card.
        val firstTime = readyClean.copy(autoPasteStoppedCleanly = false)
        assertEquals(true, setupCardShows(firstTime, AutoPasteAvailability.NOT_PERMITTED))
        assertEquals(true, setupCardShows(firstTime, AutoPasteAvailability.NOT_PERMITTED, offline))
        assertEquals(null, calmAutoPasteNotice(firstTime, AutoPasteAvailability.NOT_PERMITTED))
        assertEquals(null, calmAutoPasteNotice(firstTime, AutoPasteAvailability.NOT_PERMITTED, offline))
    }

    /** GR-NO-DASHES: no em-dash or en-dash in any Permissions auto-paste notice or row subtitle. */
    @Test
    fun autoPasteCopyContainsNoEmOrEnDashes() {
        val strings = buildList {
            for (state in AutoPasteAvailability.entries) {
                for (stoppedCleanly in listOf(false, true)) {
                    add(autoPasteRowSubtitle(state, stoppedCleanly))
                    for (shortcut in listOf(false, true)) {
                        for (battery in listOf(false, true, null)) {
                            autoPasteNotice(state, shortcut, battery, stoppedCleanly)?.let { notice ->
                                add(notice.title)
                                add(notice.lead)
                                addAll(notice.steps)
                            }
                        }
                    }
                }
            }
        }
        strings.forEach { text ->
            assertFalse("Unexpected em-dash in: $text", text.contains('\u2014'))
            assertFalse("Unexpected en-dash in: $text", text.contains('\u2013'))
        }
    }
}
