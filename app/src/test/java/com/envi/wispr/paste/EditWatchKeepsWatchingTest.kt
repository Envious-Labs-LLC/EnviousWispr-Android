package com.envi.wispr.paste

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * S26 build 356: of seven watched dictations, five ended about a second after the words landed (`input_session_changed`,
 * WhatsApp, Chrome and Claude restarting the keyboard connection on the same field). The watch now carries on across a
 * reconnect on the same field and ends anywhere else, as before.
 */
class EditWatchKeepsWatchingTest {
    private val watch = File("src/main/java/com/envi/wispr/paste/DictionaryEditWatch.kt").readText()
    private val session = File("src/main/java/com/envi/wispr/paste/EditorInputSession.kt").readText()
    private val tracker = File("src/main/java/com/envi/wispr/paste/EditorTargetTracker.kt").readText()

    private fun body(source: String, start: String) = source.substringAfter(start).substringBefore("\n    }\n")

    @Test
    fun `a keyboard reconnect keeps the watch only before handoff and only for an ordinary field`() {
        assertTrue(keepsWatchOnInputChange(deciding = false, delegated = false))
        assertFalse(keepsWatchOnInputChange(deciding = true, delegated = false))
        assertFalse(keepsWatchOnInputChange(deciding = false, delegated = true))
        assertFalse(keepsWatchOnInputChange(deciding = true, delegated = true))
    }

    @Test
    fun `a restart carries on only on the same package with input focus and window focus on the pinned field`() {
        val started = body(watch, "fun inputStarted(")
        assertTrue(started.contains("packageName == current.target.node.packageName?.toString()"))
        // The field read is a blocking accessibility call (#561): it runs in the background scope, never on main.
        val background = started.substringAfter("sourceScope.launch {")
        val offMain = background.substringBefore("main.post {")
        assertTrue(offMain.contains("runCatching { focusIsOn(current.target) }.getOrDefault(false)"))
        // The answer applies on main only while it is still the latest start for this watch; main makes no blocking read.
        val onMain = background.substringAfter("main.post {")
        assertTrue(onMain.contains("if (watch !== current || current.pendingGeneration != generation) return@post"))
        assertTrue(onMain.contains("if (!onField) { cancel(\"input_session_changed\"); return@post }"))
        assertTrue(onMain.indexOf("cancel(\"input_session_changed\")") in 0 until onMain.indexOf("current.inputGeneration = generation"))
        assertFalse(onMain.contains("focusIsOn("))
        // Until then selection updates wait.
        assertTrue(started.indexOf("current.inputGeneration = NO_INPUT") in 0 until started.indexOf("sourceScope.launch {"))
        // The pipe hands the new generation over; nothing else ends the watch on a session change.
        assertTrue(session.contains("attribute.packageName, generation, optsOutOfLearning(attribute),"))
        assertTrue(session.contains("dictionaryWatch?.inputFinished()"))
        assertFalse(watch.contains("fun inputSessionChanged"))
    }

    @Test
    fun `a reconnect is tied to the field only by the whole field text the app hands the keyboard`() {
        val field = "I use EnvioSper to build EnviousStaging with my company Envious Labs. "
        assertTrue(reconnectTiesToField(field, 0, field))
        // Gmail stores the trailing space as a no-break space; the watch folds it everywhere.
        assertTrue(reconnectTiesToField(field, 0, field.trimEnd() + "\u00a0"))
        // Another field on the same page or screen (r3 #2, r4 #1), part of the field, or no text at all: no tie.
        assertFalse(reconnectTiesToField(field, 0, "Search"))
        assertFalse(reconnectTiesToField(field, 0, field.dropLast(5)))
        assertFalse(reconnectTiesToField(field, 5, field.drop(5)))
        assertFalse(reconnectTiesToField(field, -1, null))
        assertFalse(reconnectTiesToField(field, 0, null))
        assertFalse(reconnectTiesToField("", 0, ""))
        // A field too long for the start's text to cover it whole is no tie.
        val long = "a".repeat(RECONNECT_TEXT_CHARS)
        assertFalse(reconnectTiesToField(long, 0, long))
        // The tie is checked on main before any background read, and the pipe hands over the field's own text.
        val started = body(watch, "fun inputStarted(")
        assertTrue(started.indexOf("if (!reconnectTiesToField(current.text, fieldOffset, fieldText)) {") in 0 until started.indexOf("sourceScope.launch {"))
        assertTrue(session.contains("attribute.getInitialSurroundingText(RECONNECT_TEXT_CHARS, RECONNECT_TEXT_CHARS, 0)"))
    }

    @Test
    fun `the field proof refreshes a private copy and toggles no shared cache`() {
        val proof = body(tracker, "fun inputFocusIsOn(")
        assertTrue(proof.contains("copy.refresh() && copy.isFocused && copy.isEditable && !copy.isLearningProtected()"))
        assertTrue(proof.contains("service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) == node"))
        // r2 #2, r4 #2: no cache-off read here, so insertion never waits on the watch.
        assertFalse(proof.contains("Uncached"))
        assertFalse(tracker.contains("uncachedReadLock"))
    }

    @Test
    fun `a field cleared before a fix is confirmed ends the watch`() {
        val accept = body(watch, "private fun accept(")
        assertTrue(accept.indexOf("if (read.second.isEmpty()) {") in 0 until accept.indexOf("current.text = read.second"))
        assertTrue(accept.contains("cancel(\"field_cleared_before_fix\")"))
    }

    @Test
    fun `while no keyboard is connected a selection update is ignored, not taken from another session`() {
        val selection = body(watch, "fun onSelection(")
        assertTrue(selection.indexOf("current.inputGeneration == NO_INPUT -> return") in 0 until
            selection.indexOf("generation != current.inputGeneration -> \"input_generation_changed\""))
    }

    @Test
    fun `a field that opts out of learning ends the watch at any start, before any focus read`() {
        val started = body(watch, "fun inputStarted(")
        assertTrue(started.indexOf("if (optsOutOfLearning) { cancel(\"input_opts_out_of_learning\"); return }") in 0 until started.indexOf("sourceScope.launch {"))
        // Arming and every later start share one check.
        assertTrue(session.contains("optsOutOfLearning(info)"))
        assertTrue(session.contains("info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0"))
    }

    @Test
    fun `a reconnect drops completion evidence, and a confirm needs the proved session but no second focus read`() {
        assertTrue(body(watch, "fun inputStarted(").contains("forgetCompletionEvidence(current)"))
        assertTrue(body(watch, "fun inputFinished(").contains("forgetCompletionEvidence(current)"))
        val forget = body(watch, "private fun forgetCompletionEvidence(")
        assertTrue(forget.contains("current.hadOverlappingComposition = false"))
        assertTrue(forget.contains("current.firstCaretOutside = null"))
        assertTrue(watch.contains("current.inputGeneration != NO_INPUT && current.pendingGeneration == null"))
        // r2 #3: a focus read during the handoff would let a quick Send cancel a good fix.
        assertFalse(watch.contains("focus_not_proven_after_restart"))
    }

    @Test
    fun `a before-text the watch never saw still ends it`() {
        val accept = body(watch, "private fun accept(")
        assertTrue(accept.contains("read.first != current.text -> \"before_text_mismatch beforeChars="))
        assertFalse(watch.contains("bridgesMissedKeystrokes"))
    }
}
