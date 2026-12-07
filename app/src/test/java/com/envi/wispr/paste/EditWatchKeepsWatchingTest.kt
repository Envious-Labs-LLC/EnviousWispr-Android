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
        assertTrue(session.contains("dictionaryWatch?.inputStarted(attribute.packageName, generation, optsOutOfLearning(attribute))"))
        assertTrue(session.contains("dictionaryWatch?.inputFinished()"))
        assertFalse(watch.contains("fun inputSessionChanged"))
    }

    @Test
    fun `the field proof refreshes a private copy, refuses web content, and serializes the cache-off window read`() {
        val proof = body(tracker, "fun inputFocusIsOn(")
        assertTrue(proof.contains("copy.refresh() && copy.isFocused && copy.isEditable && !copy.isLearningProtected()"))
        // r3 #2: one browser view hosts every field on a page, so a reconnect there ends the watch as before.
        assertTrue(proof.contains("!isWebContent(copy) && isInFocusedWindowUncached(copy.windowId)"))
        assertTrue(proof.contains("service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) == node"))
        assertTrue(tracker.contains("const val WEB_VIEW_CLASS = \"android.webkit.WebView\""))
        // r3 #3: every cache-off read, insertion's and this one, holds one lock, so toggles never interleave.
        val uncached = tracker.substringAfter("private fun isInFocusedWindowUncached(").substringBefore("\n    }\n")
        assertTrue(uncached.contains("synchronized(uncachedReadLock) {"))
        assertTrue(uncached.indexOf("synchronized(uncachedReadLock)") < uncached.indexOf("uncachedWindowFocused("))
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
