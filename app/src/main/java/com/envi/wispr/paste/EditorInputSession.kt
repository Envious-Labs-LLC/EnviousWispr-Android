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

    /** #574: the live session's no-personalized-learning flag, and whether the last session to end had it. */
    private var liveFlagged = false
    private var endedFlagged = false

    /** #574: per package, when its last flagged session ended (uptime; a handful of packages). */
    private val optOutEndedAt = HashMap<String, Long>()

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
        livePackage?.let {
            endedPackage = it
            endedAtUptimeMs = SystemClock.uptimeMillis()
            endedFlagged = liveFlagged
            if (liveFlagged) optOutEndedAt[it] = endedAtUptimeMs
        }
        livePackage = null
        liveFlagged = false
    }

    fun withDictionaryWatch(watch: DictionaryEditWatch?) = apply { dictionaryWatch = watch }

    fun observationGeneration(packageName: String, captured: Captured): Long? {
        val info = currentInputEditorInfo ?: return null
        if (!isLive(captured) || captured.packageName != packageName || info.packageName != packageName ||
            info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0
        ) return null
        return captured.generation
    }

    /** #574: the live session's generation when it is [packageName]'s and allows learning ([observationGeneration]), else null. */
    fun learnableGeneration(packageName: String): Long? = capture()?.let { observationGeneration(packageName, it) }

    /** #574: every start counted, and the latest one kept, so a start between an insertion's write and its verification is not lost. */
    private var starts = 0L
    private var lastStart: RearmStart? = null

    /** #574: per package, how many sessions started with the no-personalized-learning flag (a handful of packages). */
    private val optOutStarts = HashMap<String, Long>()

    private fun liveOptedOut(packageName: String?): Boolean = currentInputStarted && currentInputEditorInfo?.let {
        (packageName == null || it.packageName == packageName) && it.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0
    } == true

    /**
     * #574, on main: the opt-out record for [packageName] at the pin ([InputOptOutMark]), at [pinAtUptimeMs]: a flagged
     * session for it live then, ended within [evidenceMs] before, or the last to end with none since ([optedOutAtPin]).
     */
    fun optOutMark(packageName: String, pinAtUptimeMs: Long, evidenceMs: Long): InputOptOutMark = InputOptOutMark(
        packageName, optOutStarts[packageName] ?: 0L,
        optedOutAtPin(
            liveFlagged = liveOptedOut(packageName),
            flaggedEndedAt = optOutEndedAt[packageName],
            lastEndedFlagged = endedPackage == packageName && endedFlagged,
            sessionLive = currentInputStarted,
            pinAt = pinAtUptimeMs,
            evidenceMs = evidenceMs,
        ),
    )

    /**
     * #574, on main: the pipe as a write finds it, taken immediately before the write. [InputWriteMark.optedOut] is
     * sticky from the pin ([pin], [stickyOptOut]): any session for the pinned package that opted out since then refuses.
     */
    fun writeMark(pin: InputOptOutMark?): InputWriteMark = InputWriteMark(
        generation, starts,
        optedOut = stickyOptOut(pin, pin?.let { optOutStarts[it.packageName] } ?: 0L, liveOptedOut(null)),
        atUptime = SystemClock.uptimeMillis(),
    )

    /** #574, on main: what the pipe did since [mark] ([inputSinceWrite]). */
    fun inputSince(mark: InputWriteMark): InputSinceWrite = inputSinceWrite(mark, starts, lastStart)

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
        liveFlagged = attribute.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0
        generation += 1
        val start = RearmStart(generation, attribute.packageName,
            attribute.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
        starts += 1
        lastStart = start
        if (start.optedOut) attribute.packageName?.let { optOutStarts[it] = (optOutStarts[it] ?: 0L) + 1 }
        // #574: told after the generation moved, so a waiting watch judges this start by its own generation.
        dictionaryWatch?.inputStarted(start.generation, start.packageName, start.optedOut)
        DebugLogger.debug(TAG, "Input started on the pipe: package=${attribute.packageName} restarting=$restarting generation=$generation")
    }

    override fun onFinishInput() {
        super.onFinishInput()
        endLive()
        generation += 1
        dictionaryWatch?.inputFinished(generation)
        DebugLogger.debug(TAG, "Input finished on the pipe: generation=$generation")
    }

    /** The current session, or null when no editor has input started on this pipe right now. */
    fun capture(): Captured? {
        if (!currentInputStarted) return null
        val connection = currentInputConnection ?: return null
        return Captured(connection, currentInputEditorInfo?.packageName, generation)
    }

    /** Whether [captured] is still the live session: same generation, input still started. */
    fun isLive(captured: Captured): Boolean = currentInputStarted && captured.generation == generation
}
