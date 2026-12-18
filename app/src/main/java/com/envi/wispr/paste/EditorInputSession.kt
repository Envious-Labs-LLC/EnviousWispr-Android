package com.envi.wispr.paste

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.os.SystemClock
import android.view.inputmethod.EditorInfo
import com.envi.wispr.debug.DebugLogger

/**
 * The accessibility input method (API 33): the pipe through which a dictation is committed straight
 * into the focused editor, with no clipboard write and therefore no system "Copied" notice (#141
 * chunk 2).
 *
 * The framework starts and finishes input on this object as focus moves between editors. The input
 * session and the pinned node are two identities, so the service only commits after proving they
 * coincide, and [generation] is what makes that proof hold across the write: it is bumped on every
 * start and finish, the service captures it with the connection at the eligibility check, and a
 * commit on a connection whose generation has moved is refused, never sent.
 */
internal class EditorInputSession(service: AccessibilityService) : InputMethod(service) {
    private companion object {
        const val TAG = "PasteService"
    }

    /** The connection and package the service captured at one eligibility check. */
    class Captured(
        val connection: AccessibilityInputConnection,
        val packageName: String?,
        val generation: Long,
    )

    @Volatile
    var generation: Long = 0L
        private set

    private var dictionaryWatch: DictionaryEditWatch? = null

    /** The package the live session carries, and the package and time (uptime) of the last session to end (#589). */
    private var livePackage: String? = null
    private var endedPackage: String? = null
    private var endedAtUptimeMs = 0L

    /**
     * When this pipe last carried input for [packageName]: [nowUptimeMs] while it still does, else when that session
     * ended, or null when the last session to end was another package's. On main, like the framework's calls.
     */
    fun lastLiveAt(packageName: String, nowUptimeMs: Long): Long? = when {
        currentInputStarted && livePackage == packageName -> nowUptimeMs
        endedPackage == packageName -> endedAtUptimeMs
        else -> null
    }

    private fun endLive() {
        livePackage?.let { endedPackage = it; endedAtUptimeMs = SystemClock.uptimeMillis() }
        livePackage = null
    }

    fun withDictionaryWatch(watch: DictionaryEditWatch?) = apply { dictionaryWatch = watch }

    /** Told, on main, which package a new input session belongs to: the bubble looks for its box then (#662). */
    private var inputStarted: (String?) -> Unit = {}

    fun withInputStarted(onStarted: (String?) -> Unit) = apply { inputStarted = onStarted }

    fun observationGeneration(packageName: String, captured: Captured): Long? {
        val info = currentInputEditorInfo ?: return null
        if (!isLive(captured) || captured.packageName != packageName || info.packageName != packageName ||
            optsOutOfLearning(info)
        ) return null
        return captured.generation
    }

    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int, candidatesStart: Int, candidatesEnd: Int,
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        dictionaryWatch?.onSelection(generation, oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
    }

    override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        // A start with no finish between ends the earlier session too.
        endLive()
        livePackage = attribute.packageName
        generation += 1
        // The field's own text as the app hands it to the keyboard: how the watch ties a reconnect to its field (#574).
        // Read lazily: only a live watch in the same app on a field that allows learning asks for it.
        dictionaryWatch?.inputStarted(attribute.packageName, generation, optsOutOfLearning(attribute)) {
            val initial = attribute.getInitialSurroundingText(RECONNECT_TEXT_CHARS, RECONNECT_TEXT_CHARS, 0)
            (initial?.offset ?: -1) to initial?.text?.toString()
        }
        DebugLogger.debug(TAG, "Input started on the pipe: package=${attribute.packageName} restarting=$restarting generation=$generation")
        inputStarted(attribute.packageName)
    }

    override fun onFinishInput() {
        super.onFinishInput()
        endLive()
        generation += 1
        dictionaryWatch?.inputFinished()
        DebugLogger.debug(TAG, "Input finished on the pipe: generation=$generation")
    }

    /** A field that asks keyboards not to learn from it: never watched, at arming or at any later start. */
    private fun optsOutOfLearning(info: EditorInfo): Boolean = info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0

    /** The current session, or null when no editor has input started on this pipe right now. */
    fun capture(): Captured? {
        if (!currentInputStarted) return null
        val connection = currentInputConnection ?: return null
        return Captured(connection, currentInputEditorInfo?.packageName, generation)
    }

    /** Whether [captured] is still the live session: same generation, input still started. */
    fun isLive(captured: Captured): Boolean = currentInputStarted && captured.generation == generation
}
