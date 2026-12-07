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
        assertTrue(session.contains("dictionaryWatch?.inputStarted(attribute.packageName, generation, optsOutOfLearning(attribute))"))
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
    fun `a field that opts out of learning ends the watch at any start, before any focus read`() {
        val started = watch.substringAfter("fun inputStarted(").substringBefore("\n    }\n")
        assertTrue(started.indexOf("if (optsOutOfLearning) { cancel(\"input_opts_out_of_learning\"); return }") in 0 until started.indexOf("sourceScope.launch {"))
        // Arming and every later start share one check.
        assertTrue(session.contains("optsOutOfLearning(info)"))
        assertTrue(session.contains("info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0"))
    }

    @Test
    fun `a reconnect drops completion evidence and a confirm after it needs focus proved again`() {
        val started = watch.substringAfter("fun inputStarted(").substringBefore("\n    }\n")
        val finished = watch.substringAfter("fun inputFinished(").substringBefore("\n    }\n")
        assertTrue(started.contains("forgetCompletionEvidence(current)"))
        assertTrue(finished.contains("forgetCompletionEvidence(current)"))
        val forget = watch.substringAfter("private fun forgetCompletionEvidence(").substringBefore("\n    }\n")
        assertTrue(forget.contains("current.hadOverlappingComposition = false"))
        assertTrue(forget.contains("current.firstCaretOutside = null"))
        assertTrue(watch.contains("} -> \"focus_not_proven_after_restart\""))
        assertTrue(watch.contains("current.inputGeneration != NO_INPUT && current.pendingGeneration == null"))
    }

    @Test
    fun `only a few missed keystrokes inside the edited word are bridged`() {
        // S26 build 356: deleting and retyping inside one word, with one event lost in the burst.
        val known = "I use EnvioS to build EnviousStaging."
        val before = "I use EnvioSp to build EnviousStaging."
        assertTrue(bridgesMissedKeystrokes(known, before, from = 13, removed = 0))
        // The lost change replaced a whole word while it was being retyped: still one word.
        assertTrue(bridgesMissedKeystrokes("Call Kayrav now", "Call Kai now", from = 8, removed = 0))
        // Identical texts need no bridge.
        assertTrue(bridgesMissedKeystrokes("same", "same", from = 0, removed = 0))
        // A cleared draft, then a near copy typed again (Codex review r1 #3): never bridged.
        assertFalse(bridgesMissedKeystrokes("Ask for Marin tomorrow", "", from = 0, removed = 0))
        assertFalse(bridgesMissedKeystrokes("Ask for Marin tomorrow", "Ask for Maren tomorrow but", from = 22, removed = 0))
        // A lost change that crosses a space, or spans more than one word.
        assertFalse(bridgesMissedKeystrokes("Ask for Marin tomorrow", "Ask forMarin tomorrow", from = 7, removed = 0))
        // A lost change in one word while the event edits another word.
        assertFalse(bridgesMissedKeystrokes("Ask for Marin tomorrow", "Ask for Maren tomorrow", from = 0, removed = 3))
        // Too long to be a few keystrokes.
        assertFalse(bridgesMissedKeystrokes("x", "x" + "a".repeat(MAX_BRIDGED_CHARS + 1), from = 1, removed = 0))
        // A range outside the text.
        assertFalse(bridgesMissedKeystrokes("ab", "abc", from = 5, removed = 0))
    }

    @Test
    fun `a missed text event re-reads the field only when bridged, and the save still checks the live editor`() {
        val accept = watch.substringAfter("private fun accept(").substringBefore("\n    }\n")
        assertTrue(accept.contains("if (!bridgesMissedKeystrokes(current.text, read.first, eventFrom, eventRemoved)) {"))
        assertTrue(accept.contains("check=missed_keystrokes_in_word"))
        assertTrue(accept.contains("current.text = read.second"))
        // The last check before a save compares the editor to exactly the text the watch now holds.
        assertTrue(watch.contains("return text == current.text || text.isEmpty() || node.isShowingHintText"))
    }
}
