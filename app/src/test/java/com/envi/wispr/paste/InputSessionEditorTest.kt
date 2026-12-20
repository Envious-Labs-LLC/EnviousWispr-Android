package com.envi.wispr.paste

import android.text.InputType
import android.view.accessibility.AccessibilityWindowInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome: tier-2 detection qualifies container-delegated editors across checklists and rich
 * layouts, refuses read-only or own-app screens, preserves "Drop to hide" identity across restarts,
 * and never captures a closing session inside `onFinishInput`.
 */
class InputSessionEditorTest {
    private val ownPkg = "com.envi.wispr"
    private val notesPkg = "com.samsung.android.app.notes"
    private val otherPkg = "com.example.richeditor"
    private val textInput = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
    private val onscreenIme = WindowBoundsInfo(
        type = AccessibilityWindowInfo.TYPE_INPUT_METHOD,
        rootPackage = null,
        left = 0,
        top = 1350,
        right = 1080,
        bottom = 2340,
    )

    @After
    fun clearPracticeAdmission() {
        OwnFieldAdmission.withdraw("envious_practice_field")
    }

    @Test
    fun qualifiesExternalEditableSessionsWhenOnscreenImeWindowIsVisible() {
        val windows = listOf(onscreenIme)
        for (inputType in listOf(
            textInput,
            InputType.TYPE_CLASS_NUMBER,
            InputType.TYPE_CLASS_PHONE,
            InputType.TYPE_CLASS_DATETIME,
        )) {
            assertTrue(
                "InputType $inputType should qualify",
                InputSessionEditor.qualifies(
                    snapshot = SessionSnapshot(notesPkg, inputType, 1L),
                    ownPackage = ownPkg,
                    focusedWindowPackage = notesPkg,
                    windows = windows,
                    screenBottom = 2340,
                ),
            )
        }
        assertTrue(
            "Works generically for any external package, not just Samsung Notes",
            InputSessionEditor.qualifies(
                snapshot = SessionSnapshot(otherPkg, textInput, 2L),
                ownPackage = ownPkg,
                focusedWindowPackage = otherPkg,
                windows = windows,
                screenBottom = 2340,
            ),
        )
    }

    @Test
    fun rejectsReadOnlyOwnPackageMismatchedWindowAndClosedOrOffscreenKeyboard() {
        val windows = listOf(onscreenIme)
        // Handwriting / reading views report TYPE_NULL (0).
        assertFalse(
            InputSessionEditor.qualifies(
                snapshot = SessionSnapshot(notesPkg, InputType.TYPE_NULL, 1L),
                ownPackage = ownPkg,
                focusedWindowPackage = notesPkg,
                windows = windows,
                screenBottom = 2340,
            ),
        )
        // Our own app must stay excluded from Tier-2 even if the onboarding practice field is admitted.
        OwnFieldAdmission.admit("envious_practice_field")
        assertFalse(
            InputSessionEditor.qualifies(
                snapshot = SessionSnapshot(ownPkg, textInput, 1L),
                ownPackage = ownPkg,
                focusedWindowPackage = ownPkg,
                windows = windows,
                screenBottom = 2340,
            ),
        )
        // Mismatched window package or blank focused package must fail closed.
        assertFalse(
            InputSessionEditor.qualifies(
                snapshot = SessionSnapshot(notesPkg, textInput, 1L),
                ownPackage = ownPkg,
                focusedWindowPackage = otherPkg,
                windows = windows,
                screenBottom = 2340,
            ),
        )
        assertFalse(
            InputSessionEditor.qualifies(
                snapshot = SessionSnapshot(notesPkg, textInput, 1L),
                ownPackage = ownPkg,
                focusedWindowPackage = "",
                windows = windows,
                screenBottom = 2340,
            ),
        )
        // Zero-height, zero-width, absent, or offscreen IME windows must fail closed.
        val zeroHeightIme = listOf(onscreenIme.copy(bottom = onscreenIme.top))
        val zeroWidthIme = listOf(onscreenIme.copy(right = onscreenIme.left))
        val offscreenIme = listOf(onscreenIme.copy(top = 2340, bottom = 2900))
        for (badWindows in listOf(emptyList(), zeroHeightIme, zeroWidthIme, offscreenIme)) {
            assertFalse(
                InputSessionEditor.qualifies(
                    snapshot = SessionSnapshot(notesPkg, textInput, 1L),
                    ownPackage = ownPkg,
                    focusedWindowPackage = notesPkg,
                    windows = badWindows,
                    screenBottom = 2340,
                ),
            )
        }
    }

    @Test
    fun honeyboardApplicationWindowRetainsExistingOfferOnlyAndNeverQualifiesFreshDiscovery() {
        val honeyboardAppWindow = listOf(
            WindowBoundsInfo(
                type = AccessibilityWindowInfo.TYPE_APPLICATION,
                rootPackage = InputSessionEditor.HONEYBOARD_PACKAGE,
                left = 0,
                top = 1350,
                right = 1080,
                bottom = 2340,
            ),
        )
        val snap = SessionSnapshot(notesPkg, textInput, 3L)
        assertFalse(
            InputSessionEditor.qualifies(
                snapshot = snap,
                ownPackage = ownPkg,
                focusedWindowPackage = notesPkg,
                windows = honeyboardAppWindow,
                screenBottom = 2340,
                allowHoneyboardFallback = false,
            ),
        )
        assertTrue(
            InputSessionEditor.qualifies(
                snapshot = snap,
                ownPackage = ownPkg,
                focusedWindowPackage = notesPkg,
                windows = honeyboardAppWindow,
                screenBottom = 2340,
                allowHoneyboardFallback = true,
            ),
        )
    }

    @Test
    fun companionSelectionAllowsChecklistRichAndLargeLayoutsUpTo256AndFailsClosedOtherwise() {
        // Blank Samsung Notes (3 children) and 2 checklists (5 children: EditText at index 0 + non-View/View siblings).
        assertEquals(0, CompanionEditableNode.selectUniqueEditableIndex(3) { it == 0 })
        assertEquals(0, CompanionEditableNode.selectUniqueEditableIndex(5) { it == 0 })
        assertEquals(255, CompanionEditableNode.selectUniqueEditableIndex(256) { it == 255 })

        // 0 children, 0 editable children, 2 editable children, or >256 children fail closed.
        assertNull(CompanionEditableNode.selectUniqueEditableIndex(0) { true })
        assertNull(CompanionEditableNode.selectUniqueEditableIndex(5) { false })
        assertNull(CompanionEditableNode.selectUniqueEditableIndex(5) { it == 0 || it == 3 })
        assertNull(CompanionEditableNode.selectUniqueEditableIndex(257) { it == 0 })
    }

    @Test
    fun sessionFieldKeyStaysStableAcrossImeRestartsAndChangesOnNoteOrWindowSwitch() {
        val original = SessionFieldKey(windowId = 3367, packageName = notesPkg, hostHash = 9911)
        val sameHostRestart = SessionFieldKey(windowId = 3367, packageName = notesPkg, hostHash = 9911)
        val switchedNoteContainer = SessionFieldKey(windowId = 3367, packageName = notesPkg, hostHash = 9912)
        val switchedWindow = SessionFieldKey(windowId = 3368, packageName = notesPkg, hostHash = 9911)
        val switchedApp = SessionFieldKey(windowId = 3367, packageName = otherPkg, hostHash = 9911)

        assertEquals(original, sameHostRestart)
        assertNotEquals(original, switchedNoteContainer)
        assertNotEquals(original, switchedWindow)
        assertNotEquals(original, switchedApp)
    }

    @Test
    fun passwordInputTypesExposePasswordTraitWithoutBlockingDiscovery() {
        assertTrue(PasswordFieldRule.isPasswordInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD))
        assertTrue(PasswordFieldRule.isPasswordInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD))
        assertTrue(PasswordFieldRule.isPasswordInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD))
        assertTrue(PasswordFieldRule.isPasswordInputType(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD))
        assertFalse(PasswordFieldRule.isPasswordInputType(textInput))
    }

    @Test
    fun finishCallbackClearsLivePackageBeforeListenersRunEvenWhileFrameworkGettersStayPopulated() {
        val gate = InputSessionGate()
        gate.onStart(notesPkg, textInput)
        val startedGeneration = gate.generation
        assertTrue(gate.canCapture(frameworkStarted = true, hasConnection = true))
        val snap = gate.snapshot(frameworkStarted = true, hasConnection = true, ownPackage = ownPkg)
        assertNotNull(snap)
        assertTrue(gate.isLive(frameworkStarted = true, capturedGeneration = startedGeneration, expectedPackage = notesPkg))
        assertTrue(gate.hasLiveSessionFor(frameworkStarted = true, packageName = notesPkg))

        var listenerSawCapture = true
        var listenerSnapshot: SessionSnapshot? = snap
        var listenerSawOldLive = true
        var listenerSawNewLive = true
        var listenerSawPackageSession = true
        var listenerPackage: String? = "unexpected"
        var listenerGeneration = -1L

        // AOSP InputMethod.doFinishInput() calls onFinishInput() BEFORE clearing framework
        // currentInputStarted / currentInputConnection; gate must still refuse capture inside listener.
        gate.onFinish {
            listenerPackage = gate.livePackage
            listenerGeneration = gate.generation
            listenerSawCapture = gate.canCapture(frameworkStarted = true, hasConnection = true)
            listenerSnapshot = gate.snapshot(frameworkStarted = true, hasConnection = true, ownPackage = ownPkg)
            listenerSawOldLive = gate.isLive(frameworkStarted = true, capturedGeneration = startedGeneration, expectedPackage = notesPkg)
            listenerSawNewLive = gate.isLive(frameworkStarted = true, capturedGeneration = gate.generation, expectedPackage = notesPkg)
            listenerSawPackageSession = gate.hasLiveSessionFor(frameworkStarted = true, packageName = notesPkg)
        }

        assertNull(listenerPackage)
        assertEquals(startedGeneration + 1L, listenerGeneration)
        assertFalse(listenerSawCapture)
        assertNull(listenerSnapshot)
        assertFalse(listenerSawOldLive)
        assertFalse(listenerSawNewLive)
        assertFalse(listenerSawPackageSession)
    }

    @Test
    fun companionEligibilityRequiresVisibilityOnDiscoveryButKeepsExactPinnedChildReadableWhenMasked() {
        assertTrue(CompanionEditableNode.isEligibleCompanionChild(sameScope = true, editable = true, visible = true, matchesPinned = false))
        assertFalse(CompanionEditableNode.isEligibleCompanionChild(sameScope = true, editable = true, visible = false, matchesPinned = false))

        // Exact pinned body remains eligible when masked (`visible = false`), while non-editable or other-window nodes do not.
        assertTrue(CompanionEditableNode.isEligibleCompanionChild(sameScope = true, editable = true, visible = false, matchesPinned = true))
        assertFalse(CompanionEditableNode.isEligibleCompanionChild(sameScope = true, editable = false, visible = false, matchesPinned = true))
        assertFalse(CompanionEditableNode.isEligibleCompanionChild(sameScope = false, editable = true, visible = false, matchesPinned = true))
    }
}
