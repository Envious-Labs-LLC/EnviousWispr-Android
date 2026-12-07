package com.envi.wispr.paste

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * S26 build 356: of seven watched dictations, five ended about a second after the words landed (`input_session_changed`,
 * WhatsApp, Chrome and Claude restarting the keyboard connection on the same field) and one ended mid-fix
 * (`before_text_mismatch beforeChars=67 knownChars=69`, a burst of keyboard edits inside the 50 ms notification timeout).
 */
class EditWatchKeepsWatchingTest {
    private val watch = File("src/main/java/com/envi/wispr/paste/DictionaryEditWatch.kt").readText()
    private val session = File("src/main/java/com/envi/wispr/paste/EditorInputSession.kt").readText()

    @Test
    fun `a keyboard reconnect keeps the watch only before handoff and only for an ordinary field`() {
        assertTrue(keepsWatchOnInputChange(deciding = false, delegated = false))
        assertFalse(keepsWatchOnInputChange(deciding = true, delegated = false))
        assertFalse(keepsWatchOnInputChange(deciding = false, delegated = true))
        assertFalse(keepsWatchOnInputChange(deciding = true, delegated = true))
    }

    @Test
    fun `a restart carries on only on the same package with input focus on the pinned field`() {
        val started = watch.substringAfter("fun inputStarted(").substringBefore("\n    }\n")
        assertTrue(started.contains("packageName == current.target.node.packageName?.toString()"))
        // The focus read is a blocking accessibility call (#561): it runs in the background scope, never on main.
        val background = started.substringAfter("sourceScope.launch {")
        assertTrue(background.contains("runCatching { focusIsOn(current.target) }.getOrDefault(false)"))
        // The answer applies on main only while it is still the latest start for this watch.
        assertTrue(background.contains("if (watch !== current || current.pendingGeneration != generation) return@post"))
        assertTrue(background.contains("if (!onField) { cancel(\"input_session_changed\"); return@post }"))
        assertTrue(background.contains("current.inputGeneration = generation"))
        // Until then selection updates wait.
        assertTrue(started.indexOf("current.inputGeneration = NO_INPUT") in 0 until started.indexOf("sourceScope.launch {"))
        // The pipe hands the new generation over; nothing else ends the watch on a session change.
        assertTrue(session.contains("dictionaryWatch?.inputStarted(attribute.packageName, generation)"))
        assertTrue(session.contains("dictionaryWatch?.inputFinished()"))
        assertFalse(watch.contains("fun inputSessionChanged"))
    }

    @Test
    fun `while no keyboard is connected a selection update is ignored, not taken from another session`() {
        val selection = watch.substringAfter("fun onSelection(").substringBefore("\n    }\n")
        assertTrue(selection.indexOf("current.inputGeneration == NO_INPUT -> return") in 0 until
            selection.indexOf("generation != current.inputGeneration -> \"input_generation_changed\""))
    }

    @Test
    fun `a missed text event re-reads the field and the save still checks the live editor`() {
        val accept = watch.substringAfter("private fun accept(").substringBefore("\n    }\n")
        assertFalse(accept.contains("before_text_mismatch"))
        assertTrue(accept.contains("check=missed_text_event"))
        assertTrue(accept.contains("current.text = read.second"))
        // The last check before a save compares the editor to exactly the text the watch now holds.
        assertTrue(watch.contains("return text == current.text || text.isEmpty() || node.isShowingHintText"))
    }
}
