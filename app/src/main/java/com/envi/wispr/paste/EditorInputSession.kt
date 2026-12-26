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

    /** The connection, package, generation, and opt-out flag captured at one eligibility check. */
    class Captured(
        val connection: AccessibilityInputConnection,
        val packageName: String?,
        val generation: Long,
        val optsOutOfLearning: Boolean = false,
    )

    private val gate = InputSessionGate()
    private var lastOptOutGeneration: Long = 0L

    val generation: Long
        get() = gate.generation

    private var dictionaryWatch: DictionaryEditWatch? = null

    /** Whether the keyboard holds a half-typed word: a commit would replace that word, not only add to it. */
    var composing = false
        private set

    /** The package and time (uptime) of the last session to end (#589). */
    private var endedPackage: String? = null
    private var endedAtUptimeMs = 0L

    /**
     * When this pipe last carried input for [packageName]: [nowUptimeMs] while it still does, else when that session
     * ended, or null when the last session to end was another package's. On main, like the framework's calls.
     */
    fun lastLiveAt(packageName: String, nowUptimeMs: Long): Long? = when {
        currentInputStarted && gate.livePackage == packageName -> nowUptimeMs
        endedPackage == packageName -> endedAtUptimeMs
        else -> null
    }

    private fun recordEndedSession() {
        gate.livePackage?.let {
            endedPackage = it
            endedAtUptimeMs = SystemClock.uptimeMillis()
        }
    }

    fun withDictionaryWatch(watch: DictionaryEditWatch?) = apply { dictionaryWatch = watch }

    /** Told, on main, which package a new input session belongs to: the bubble looks for its box then (#662). */
    private var inputStarted: (String?) -> Unit = {}

    /** Told, on main, strictly after [gate] clears liveness when an input session finishes (#668). */
    private var inputFinished: () -> Unit = {}

    fun withInputStarted(onStarted: (String?) -> Unit) = apply { inputStarted = onStarted }

    fun withInputFinished(onFinished: () -> Unit) = apply { inputFinished = onFinished }

    fun observationGeneration(packageName: String, captured: Captured): Long? {
        val info = currentInputEditorInfo ?: return null
        if (!isLive(captured) || captured.packageName != packageName || info.packageName != packageName ||
            optsOutOfLearning(info)
        ) return null
        return captured.generation
    }

    /** How a verified insertion should arm [DictionaryEditWatch] (#602): live, awaiting bind, or refused. */
    fun observationStart(packageName: String, delegated: Boolean, captured: Captured?, writeGeneration: Long): WatchStart {
        val info = currentInputEditorInfo
        return resolveWatchStart(
            packageName = packageName, delegated = delegated,
            liveCommitGeneration = captured?.let { observationGeneration(packageName, it) },
            capturedGeneration = captured?.generation, capturedOptsOut = captured?.optsOutOfLearning == true,
            writeGeneration = writeGeneration, currentInputStarted = currentInputStarted, livePackage = gate.livePackage,
            currentGeneration = generation, currentEditorInfoValid = info != null && info.packageName == packageName,
            currentOptsOut = info?.let(::optsOutOfLearning) == true, lastOptOutGeneration = lastOptOutGeneration,
            readCurrentField = info?.let { { initialSurrounding(it) } },
        )
    }

    private fun initialSurrounding(info: EditorInfo): Pair<Int, String?> {
        val initial = info.getInitialSurroundingText(RECONNECT_TEXT_CHARS, RECONNECT_TEXT_CHARS, 0)
        return (initial?.offset ?: -1) to initial?.text?.toString()
    }

    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int, candidatesStart: Int, candidatesEnd: Int,
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        composing = candidatesStart in 0 until candidatesEnd
        dictionaryWatch?.onSelection(generation, oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
    }

    override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        // A start with no finish between ends the earlier session too.
        recordEndedSession()
        composing = false
        gate.onStart(attribute.packageName, attribute.inputType)
        if (optsOutOfLearning(attribute)) lastOptOutGeneration = generation
        // The field's own text as the app hands it to the keyboard: how the watch ties a reconnect to its field (#574).
        // Read lazily: only a live watch in the same app on a field that allows learning asks for it.
        dictionaryWatch?.inputStarted(attribute.packageName, generation, optsOutOfLearning(attribute)) {
            val initial = attribute.getInitialSurroundingText(RECONNECT_TEXT_CHARS, RECONNECT_TEXT_CHARS, 0)
            (initial?.offset ?: -1) to initial?.text?.toString()
        }
        DebugLogger.debug(TAG) {
            "Input started on the pipe: package=${attribute.packageName} restarting=$restarting generation=$generation"
        }
        inputStarted(attribute.packageName)
    }

    override fun onFinishInput() {
        super.onFinishInput()
        recordEndedSession()
        gate.onFinish {
            dictionaryWatch?.inputFinished()
            DebugLogger.debug(TAG, "Input finished on the pipe: generation=$generation")
            inputFinished()
        }
    }

    /** A field that asks keyboards not to learn from it: never watched, at arming or at any later start. */
    private fun optsOutOfLearning(info: EditorInfo): Boolean = info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0

    /** The current session, or null when no editor has active input started on this pipe right now. */
    fun capture(): Captured? {
        if (!gate.canCapture(currentInputStarted, currentInputConnection != null)) return null
        val connection = currentInputConnection ?: return null
        val optsOut = currentInputEditorInfo?.let(::optsOutOfLearning) ?: true
        return Captured(connection, gate.livePackage, generation, optsOut)
    }

    /** Main-thread snapshot for off-main Tier-2 probes (#668). */
    fun snapshot(ownPackage: String): SessionSnapshot? =
        gate.snapshot(currentInputStarted, currentInputConnection != null, ownPackage)

    /** Whether [captured] is still the live session: same generation, live package present, input started. */
    fun isLive(captured: Captured): Boolean =
        gate.isLive(currentInputStarted, captured.generation, captured.packageName)

    /** Whether a main-captured [snapshot] is still live and editable on main (#668). */
    fun isLiveSnapshot(snapshot: SessionSnapshot): Boolean =
        gate.isLive(currentInputStarted, snapshot.generation, snapshot.packageName) &&
            InputSessionEditor.isEditableInputType(snapshot.inputType)

    /** O(1) main-thread check for an active editable session belonging to [packageName] (#668). */
    fun hasLiveSessionFor(packageName: String?): Boolean =
        gate.hasLiveSessionFor(currentInputStarted, packageName)

    fun isPasswordField(): Boolean = PasswordFieldRule.isPasswordInputType(gate.liveInputType)
}

/** A same-package live input start already present at verification, replayed through the watch's bind proof (#602). */
internal data class PendingSessionStart(val generation: Long, val readField: () -> Pair<Int, String?>)

/** How a verified insertion arms [DictionaryEditWatch] (#602): live COMMIT, shared pending-bind path, or refused. */
internal sealed interface WatchStart {
    data class Live(val generation: Long) : WatchStart
    data class AwaitingBind(val awaitingSession: Boolean, val currentStart: PendingSessionStart? = null) : WatchStart
    data class Refused(val check: String) : WatchStart
}

/** Pure arming decision behind [EditorInputSession.observationStart] (#602); delegated editors stay Live-only. */
internal fun resolveWatchStart(
    packageName: String, delegated: Boolean, liveCommitGeneration: Long?, capturedGeneration: Long?,
    capturedOptsOut: Boolean, writeGeneration: Long, currentInputStarted: Boolean, livePackage: String?,
    currentGeneration: Long, currentEditorInfoValid: Boolean, currentOptsOut: Boolean,
    lastOptOutGeneration: Long, readCurrentField: (() -> Pair<Int, String?>)?,
): WatchStart {
    if (liveCommitGeneration != null) return WatchStart.Live(liveCommitGeneration)
    if (delegated) return WatchStart.Refused("no_input_generation")
    val isPaste = capturedGeneration == null
    if (!isPaste && capturedOptsOut || lastOptOutGeneration > (capturedGeneration ?: writeGeneration)) {
        return WatchStart.Refused("input_opts_out_of_learning")
    }
    if (!currentInputStarted || livePackage == null) return WatchStart.AwaitingBind(awaitingSession = isPaste)
    if (livePackage != packageName) return WatchStart.Refused("input_session_in_other_app")
    if (!currentEditorInfoValid || currentOptsOut) return WatchStart.Refused("input_opts_out_of_learning")
    val reader = readCurrentField ?: return WatchStart.Refused("no_input_generation")
    return WatchStart.AwaitingBind(awaitingSession = isPaste, currentStart = PendingSessionStart(currentGeneration, reader))
}
