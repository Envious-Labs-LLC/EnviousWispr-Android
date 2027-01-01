package com.envi.wispr.paste

import com.envi.wispr.dictionary.ObservedInsertion

import com.envi.wispr.insertion.InsertionText
import com.envi.wispr.paste.AccessibilityInsertionRules.EditorRead
import com.envi.wispr.paste.AccessibilityInsertionRules.EditorSelection
import com.envi.wispr.paste.AccessibilityInsertionRules.Judgement
import com.envi.wispr.paste.AccessibilityInsertionRules.SurroundingWindow
import com.envi.wispr.paste.AccessibilityInsertionRules.Verification
import com.envi.wispr.paste.AccessibilityInsertionRules.WINDOW_CHARS
import com.envi.wispr.paste.AccessibilityInsertionRules.foldSpaces

/**
 * The pinned editor as the service can see it on one tick. `null` from [EditorWrites.locateTarget]
 * means it is not present right now; every field here is a read the service made for this tick.
 */
internal data class TargetState(
    val read: EditorRead,
    val selection: EditorSelection?,
)

/** What the editor's paste call reported, classified by the port that made it. */
internal enum class PasteOutcome {
    /** `performAction` returned true. */
    ACCEPTED,

    /** `performAction` returned false: the framework's explicit rejection, nothing mutated. */
    REFUSED,

    /** The pinned node was not there to be asked; `performAction` was never called. */
    TARGET_GONE,

    /**
     * The editor's text or selection no longer matches the snapshot the payload was composed against;
     * `performAction` was never called. The attempt prepares again on its next tick.
     */
    CONTEXT_CHANGED,
}

/** What the input connection's commit call reported, classified by the port that made it. */
internal enum class CommitOutcome {
    /** `commitText` was called on the captured connection. Void by contract. */
    SENT,

    /**
     * The input session captured at the eligibility check is no longer live (input finished or
     * restarted since); `commitText` was never called. The attempt prepares again on its next tick.
     */
    SESSION_CHANGED,
}

/**
 * Everything [InsertionAttempt] may ask the accessibility service to do. The service implements it
 * with its `AccessibilityNodeInfo`, input connection and clipboard calls; a test implements it with a
 * fake. Any of these may throw; the attempt catches and classifies by WHEN the throw happened, never
 * by what it was.
 */
internal interface EditorWrites {
    /** A delegated Notes editor must use its original connection and positively verify the change. */
    val requiresVerifiedCommit: Boolean get() = false

    fun locateTarget(): TargetState?

    /**
     * Whether the input session provably belongs to the pinned node right now. `true` also captures
     * that session inside the port, so [readSurrounding] and [commit] use the connection that was
     * checked, never whichever one is current later.
     */
    fun commitEligible(): Boolean

    /**
     * A read off the captured input connection: up to [beforeChars] characters before the caret and
     * [afterChars] after it. Null when no session was captured, the captured one is no longer live,
     * or the editor answered nothing.
     */
    fun readSurrounding(beforeChars: Int, afterChars: Int): SurroundingWindow?

    /**
     * Whether the pinned editor is still present with the exact text and selection snapshot the paste
     * payload was composed against ([expectedBaseline], [expectedSelection]) AND its window holds
     * uncached input focus right now (#592). Checked immediately before [stageClipboard] so focus
     * loss, a vanished node, or a moved caret/changed draft after [locateTarget] returns
     * [Tick.Waiting] without overwriting the user's clipboard or burning the attempt's one
     * unread-safe staging.
     */
    fun pasteTargetReady(
        expectedBaseline: String?,
        expectedSelection: EditorSelection?,
    ): Boolean

    /**
     * Puts [payload] on the clipboard for the paste route, taking the restore snapshot immediately
     * before the first write. The FIRST staging of an attempt needs no read. Any later staging needs
     * CONFIRMED ownership of the clipboard: a read Android refuses is not a licence to write over a
     * clip the user may have copied since, and it is not a licence to paste an unknown clip either,
     * so `false` there ends the attempt with the words kept wherever they are.
     */
    fun stageClipboard(payload: String): Boolean

    /**
     * The editor's own paste on the pinned node, at the write boundary and in ONE call: refresh the
     * node, compare its text and selection with the snapshot the payload was composed against
     * ([expectedBaseline], [expectedSelection]), confirm `ACTION_PASTE` is advertised, then paste.
     * [PasteOutcome.TARGET_GONE] and [PasteOutcome.CONTEXT_CHANGED] mean `performAction` was never
     * called and nothing was mutated. A throw from `performAction` itself escapes, because that call
     * may have mutated the editor.
     */
    fun paste(expectedBaseline: String?, expectedSelection: EditorSelection?): PasteOutcome

    /**
     * `commitText` on the captured input connection, guarded by its liveness in the same call.
     * [CommitOutcome.SESSION_CHANGED] means `commitText` was never called and nothing was mutated.
     * A throw from `commitText` itself escapes, because that call may have reached the editor.
     */
    fun commit(payload: String): CommitOutcome

    /** Whether the keyboard holds a half-typed word right now; a commit would replace it. */
    fun composing(): Boolean = false

    /**
     * [commit], but over the characters from [start] to [end] right before the caret: selects them, then commits, both
     * behind the one liveness check [commit] makes. An empty range is a plain commit.
     */
    fun commitOver(start: Int, end: Int, payload: String): CommitOutcome = CommitOutcome.SESSION_CHANGED

    /**
     * Selects [[start], [end]) on the pinned node for a PASTE full-stop join and verifies read-back
     * while [expectedBaseline] still holds; returns `false` (leaving selection untouched/collapsed) otherwise.
     */
    fun selectRange(expectedBaseline: String?, start: Int, end: Int): Boolean = false

    /**
     * Collapses an abandoned PASTE join selection back to [join.end] iff the pinned node still holds our
     * selection. Returns `true` when nothing remains to restore (collapsed or already moved away).
     */
    fun abandonJoinSelection(expectedBaseline: String?, join: PendingFullStop.Join): Boolean = true

    /** A fresh raw read of the pinned node; `null` when it cannot be refreshed. */
    fun readTarget(): EditorRead?

    /**
     * Asks in the background whether the dictation's first capital may go where the sentence continues. The
     * answer comes back through [InsertionAttempt.casingAnswered] on this thread, or never.
     */
    fun askCasing(seam: InsertionText.ContinuationSeam) = Unit

    /**
     * Whether the input session captured for the commit is STILL the pipe's current live one. A commit
     * accepts (`SENT`) even when the connection is discarded server-side just after the local liveness
     * check, so a `SENT` return is not proof the words landed. Trusting an unconfirmed commit on expiry
     * requires the session to still be live here: a dead session means focus left the field around the
     * write and nothing can vouch for the delivery, so the clipboard fallback must stand.
     */
    fun commitSessionLive(): Boolean

    /**
     * Tries once to give input focus back to the pinned editor when a SIBLING in the same focused window
     * holds it (#201). Only [RefocusResult.DECLINED] means no action was sent. Never changes text.
     */
    fun refocusOriginal(): RefocusResult

    fun now(): Long
}

/**
 * One dictation's insertion: one route, one content write, then judging until the deadline (#141).
 *
 * Ticked by the service every retry interval. The attempted-write record ([verification]) is installed
 * BEFORE the write call, so a throw from the write can never leave this looking as if nothing was sent,
 * and once it exists no tick will write again whatever the call returned. A plain `false` from the
 * editor's paste is the framework's explicit rejection: it is recorded, the attempt ends in
 * [Tick.Rejected], and the words are already on the clipboard.
 *
 * The deadline is checked at tick entry, after every blocking read, and immediately before the write;
 * a write that was already in flight when the deadline passed is judged normally and reported with
 * [overrun].
 */
internal class InsertionAttempt(
    private val editor: EditorWrites,
    private val text: String,
    private val smartInsertion: Boolean,
    private var deadlineMs: Long,
    internal val captureObservation: Boolean = false,
    /** The full stop the last Casual take left off in this same field, when this take may put it back. */
    private val pendingFullStop: PendingFullStop? = null,
    /** Whether a capital in the middle of a sentence may be asked about. */
    private val continuesSentences: Boolean = false,
) {
    /** Raises the deadline up to [newDeadlineMs] when a UI fallback switches from auto-return to manual switch (#17). */
    fun extendDeadline(newDeadlineMs: Long) {
        if (newDeadlineMs > deadlineMs) {
            deadlineMs = newDeadlineMs
        }
    }
    enum class Returned { NONE, TRUE, FALSE, VOID, THREW }

    enum class Evidence { NONE, SURROUNDING, NODE, UNREADABLE, COMMIT_TRUSTED }

    sealed interface Tick {
        /** Nothing terminal happened; tick again after the retry interval. */
        data object Waiting : Tick

        data class Verified(val route: InsertionRoute) : Tick

        /** The editor refused the paste (`false`). Nothing was mutated; the clipboard holds the words. */
        data object Rejected : Tick

        /** The clipboard could not be staged; nothing was written. */
        data object StagingFailed : Tick

        /** The deadline passed. [written] says whether a write was sent and is still unconfirmed. */
        data class Expired(val written: Boolean) : Tick
    }

    var attempts: Int = 0
        private set
    var route: InsertionRoute? = null
        private set
    var verification: Verification? = null
        private set
    var returned: Returned = Returned.NONE
        private set
    var evidence: Evidence = Evidence.NONE
        private set
    /**
     * The read that shows this take where it landed: the input connection's own, or the node's whole text when only
     * the node saw it. Gmail's connection still answers with the old text right after the first write into a new draft.
     * Null when no read shows it.
     */
    var landedWindow: SurroundingWindow? = null
        private set
    var observation: ObservedInsertion? = null
    /** The check that withheld [observation] when one was attempted (content-free), for diagnostics. */
    var observationRejection: String? = null
    /** Why an unwritten attempt ended, when it ended for a reason other than its deadline (diagnostics only). */
    var unwrittenReason: String? = null
        private set
    var lastJudgement: Judgement? = null
        private set
    var overrun: Boolean = false
        private set
    var writeCount: Int = 0
        private set

    /** The last result of the focus try (#201), or null while none was made. */
    var refocusResult: RefocusResult? = null
        private set

    // True once a focus ACTION was sent (accepted, rejected or thrown): the attempt's one action is spent and
    // the COMMIT route is off for the rest of the attempt, because the input session may still be the
    // sibling's and a commit through it would land there. A DECLINED try sends nothing and leaves this false.
    private var refocusTried: Boolean = false

    // A read at any point returned a complete but wrong field (the editor changed or dropped the
    // payload). It latches, because a single MISS is real evidence of failure that a later unreadable
    // tick must not erase: a commit is trusted on expiry ONLY when every judgement was UNREADABLE.
    private var sawMiss: Boolean = false

    // The clock at the FIRST UNREADABLE judgement, or -1 before one. A structurally unreadable field
    // (Chrome's web inputs) never becomes readable, so waiting the full deadline to trust a landed
    // commit is a 2.5 s stall the user feels. Trust it after UNREADABLE_COMMIT_TRUST_MS of unbroken
    // unreadability instead: long enough to let a merely-slow editor reveal a readable text or a MISS,
    // short enough to feel instant.
    private var unreadableSinceMs: Long = -1L

    // The one question about the first capital. The next turn closes it, whatever that turn finds, so nothing
    // waits longer than one retry. An answer that came in time is used only at the very seam it was asked about.
    private var casingAsked: InsertionText.ContinuationSeam? = null
    private var casingOpen: Boolean = false
    private var casingText: String? = null

    // Active PASTE-route join being staged/pasted so `writePaste` stays untouched across #742.
    private var activePasteJoin: PendingFullStop.Join? = null
    // A PASTE-route join selection whose rollback could not reach the node while unfocused.
    private var unrestoredJoinSelection: Pair<String?, PendingFullStop.Join>? = null

    /** The dictation as it should read at the seam asked about. False when nobody waits for it any more. */
    fun casingAnswered(text: String?): Boolean {
        if (!casingOpen) return false
        casingText = text
        return true
    }

    /** Why the last judgement said no, in SHAPES only (`kotlin-patterns.md` RULE: no-content-in-diagnostics). */
    var lastMissShape: String? = null
        private set

    /** A write was sent and not explicitly rejected, so the words may be in the field. */
    val written: Boolean
        get() = verification != null && returned != Returned.FALSE

    fun tick(): Tick {
        attempts += 1
        if (expired()) return expiredTick()
        verification?.let { return judge(it) }
        return prepareAndWrite()
    }

    private fun prepareAndWrite(): Tick {
        casingOpen = false
        val target = locate() ?: return refocusThenWait()
        if (expired()) return Tick.Expired(false)

        val baseline = AccessibilityInsertionRules.baseline(target.read)
        unrestoredJoinSelection?.let { (prevBaseline, prevJoin) ->
            unrestoredJoinSelection = null
            if (baseline == prevBaseline &&
                target.selection == EditorSelection(prevJoin.start, prevJoin.end)
            ) {
                if (!abandonJoinSelection(prevBaseline, prevJoin)) {
                    unrestoredJoinSelection = prevBaseline to prevJoin
                }
                return Tick.Waiting
            }
        }
        // After a focus action the COMMIT route is off (see [refocusTried]); PASTE needs no input session.
        val chosen = InsertionRoutePolicy.select(!refocusTried && commitEligible())
        if (editor.requiresVerifiedCommit && chosen != InsertionRoute.COMMIT) {
            unwrittenReason = "verified_commit_unavailable"
            return Tick.Expired(false)
        }
        route = chosen
        val activePendingStop = pendingFullStop?.takeIf { smartInsertion }
        return when (chosen) {
            InsertionRoute.COMMIT -> {
                // The pipe's own read composes the payload, so the seam is repaired against what
                // the editor really holds around the caret even when the node exposes no text. A
                // window the composer cannot use falls back to the node read, as the paste route.
                val window = readSurrounding()?.anchorTo(baseline, target.selection)?.takeIf { it.composable }
                if (expired()) return Tick.Expired(false)
                val joinEval = activePendingStop?.evaluate(text, window, baseline?.length)
                val join = (joinEval as? PendingFullStop.Evaluation.Ready)?.join
                if (join != null && !composing()) {
                    return writeCommit(target, baseline, join.payload, window, placeholder = null, join = join)
                }
                val placeholder = AccessibilityInsertionRules.placeholderOf(target.read, window)
                val existing = window?.let { it.before + it.selected + it.after } ?: baseline
                val selection = window?.let { EditorSelection(it.before.length, it.before.length + it.selected.length) }
                    ?: target.selection
                // The last Casual take still owes its full stop unless we affirmatively saw the draft or caret move away.
                val owesFullStop = joinEval?.owesFullStop == true
                val plan = payloadFor(
                    existing,
                    selection,
                    opensSentence = owesFullStop,
                    capitalizeOwedStart = owesFullStop && join == null,
                ) ?: return Tick.Waiting
                val atDocumentEnd = AccessibilityInsertionRules.isCompleteDocumentEndCommitWindow(
                    beforeText = baseline,
                    selection = target.selection,
                    beforeWindow = window,
                )
                writeCommit(
                    located = target,
                    baseline = baseline,
                    payload = plan.text,
                    window = window,
                    placeholder = placeholder,
                    allowsTrimmedTrailingSpace = plan.appendedTrailingSpace && atDocumentEnd,
                )
            }
            InsertionRoute.PASTE -> {
                val pasteWindow = nodeJoinWindow(baseline, target.selection)
                val joinEval = activePendingStop?.evaluate(text, pasteWindow, baseline?.length)
                val join = (joinEval as? PendingFullStop.Evaluation.Ready)?.join
                if (join != null) {
                    val selected = join.start == join.end || selectForJoin(baseline, join.start, join.end)
                    if (selected) {
                        val joinSelection = EditorSelection(join.start, join.end)
                        val joinTarget = TargetState(target.read, joinSelection)
                        val joinPlan = InsertionText.SmartPayloadPlan(join.payload, changesDictatedText = true)
                        activePasteJoin = join
                        val tick = try {
                            writePaste(joinTarget, baseline, joinPlan)
                        } finally {
                            activePasteJoin = null
                        }
                        if (!written && tick !is Tick.Verified) {
                            if (!abandonJoinSelection(baseline, join)) {
                                unrestoredJoinSelection = baseline to join
                            }
                        }
                        return tick
                    }
                }
                val owesFullStop = joinEval?.owesFullStop == true
                val plan = payloadFor(
                    baseline,
                    target.selection,
                    opensSentence = owesFullStop,
                    capitalizeOwedStart = owesFullStop,
                ) ?: return Tick.Waiting
                writePaste(target, baseline, plan)
            }
        }
    }

    private fun writeCommit(
        located: TargetState,
        baseline: String?,
        payload: String,
        window: SurroundingWindow?,
        placeholder: String?,
        allowsTrimmedTrailingSpace: Boolean = false,
        join: PendingFullStop.Join? = null,
    ): Tick {
        val record = Verification(
            action = AccessibilityInsertionRules.Action.COMMIT,
            beforeText = baseline,
            beforeWasHint = located.read.isShowingHintText,
            selection = located.selection,
            insertedText = payload,
            beforeWindow = window,
            placeholderText = placeholder,
            allowsTrimmedTrailingSpace = allowsTrimmedTrailingSpace,
            join = join,
        )
        if (expired()) return Tick.Expired(false)
        verification = record
        val outcome = try {
            if (join != null) editor.commitOver(join.start, join.end, payload) else editor.commit(payload)
        } catch (error: Exception) {
            writeCount += 1
            returned = Returned.THREW
            noteOverrun()
            return judge(record)
        }
        noteOverrun()
        return when (outcome) {
            CommitOutcome.SESSION_CHANGED -> {
                // commitText was never called: the session moved between the check and the write,
                // so the next tick prepares again and will most likely take the paste route.
                verification = null
                Tick.Waiting
            }
            CommitOutcome.SENT -> {
                writeCount += 1
                returned = Returned.VOID
                judge(record)
            }
        }
    }

    private fun writePaste(
        located: TargetState,
        baseline: String?,
        plan: InsertionText.SmartPayloadPlan,
    ): Tick {
        // Re-check before staging (#592): if the pinned node vanished, its text or selection moved
        // since locateTarget, or its window lost uncached input focus (for instance during
        // commitEligible), wait without touching the clipboard so returning on a later tick still
        // gets the first staging rather than failing Android 10+ primaryClip ownership read-back.
        val ready = pasteTargetReady(baseline, located.selection)
        if (expired()) return Tick.Expired(false)
        if (!ready) return Tick.Waiting
        // The first staging of the attempt writes without a read; a staging on a later tick (after
        // TARGET_GONE or CONTEXT_CHANGED) needs confirmed ownership inside the port, and refuses
        // otherwise, so ACTION_PASTE can never deliver a clip that is not ours.
        if (!stage(plan.text)) return Tick.StagingFailed
        if (expired()) return Tick.Expired(false)
        val record = Verification(
            action = AccessibilityInsertionRules.Action.PASTE,
            beforeText = baseline,
            beforeWasHint = located.read.isShowingHintText,
            selection = located.selection,
            insertedText = plan.text,
            join = activePasteJoin,
        )
        verification = record
        val outcome = try {
            // One call at the write boundary: refresh, compare with the snapshot the payload was
            // composed against, check the action is advertised, paste. A stale smart payload can
            // never be pasted at a caret it was not composed for.
            editor.paste(baseline, located.selection)
        } catch (error: Exception) {
            writeCount += 1
            returned = Returned.THREW
            noteOverrun()
            return judge(record)
        }
        noteOverrun()
        when (outcome) {
            PasteOutcome.TARGET_GONE, PasteOutcome.CONTEXT_CHANGED -> {
                // ACTION_PASTE was never invoked: nothing was mutated, so the next tick prepares again
                // from a fresh read. Its staging then needs confirmed clipboard ownership.
                verification = null
                return Tick.Waiting
            }
            PasteOutcome.REFUSED -> {
                writeCount += 1
                returned = Returned.FALSE
                return Tick.Rejected
            }
            PasteOutcome.ACCEPTED -> {
                writeCount += 1
                returned = Returned.TRUE
                return judge(record)
            }
        }
    }

    /**
     * A join is proved by a read that shows it at its exact place, the connection's or the node's, or not at all. Its text
     * starts with a mark nobody spoke, so it teaches nothing.
     */
    private fun judgeJoin(record: Verification, join: PendingFullStop.Join): Tick {
        var window = if (record.action == AccessibilityInsertionRules.Action.COMMIT) readSurrounding() else null
        var judgement = window?.let { AccessibilityInsertionRules.judgeJoin(join, it) } ?: Judgement.UNREADABLE
        evidence = if (judgement == Judgement.UNREADABLE) Evidence.UNREADABLE else Evidence.SURROUNDING
        if (judgement != Judgement.VERIFIED) {
            val node = nodeWindow(readNode())?.let { whole ->
                val suffix = record.beforeText?.takeIf { join.end in 0..it.length }?.substring(join.end).orEmpty()
                if (suffix.isNotEmpty() && suffix.isBlank() && foldSpaces(whole.before).endsWith(foldSpaces(suffix))) {
                    whole.copy(
                        before = whole.before.dropLast(suffix.length),
                        after = whole.before.takeLast(suffix.length),
                    )
                } else {
                    whole
                }
            }
            val byNode = node?.let { AccessibilityInsertionRules.judgeJoin(join, it) }
            if (byNode == Judgement.VERIFIED ||
                (judgement == Judgement.UNREADABLE && byNode != null && byNode != Judgement.UNREADABLE)
            ) {
                window = node
                judgement = byNode
                evidence = Evidence.NODE
            }
        }
        lastJudgement = judgement
        if (judgement == Judgement.MISS) sawMiss = true
        observationRejection = "casual_join"
        if (judgement == Judgement.VERIFIED) landedWindow = window
        lastMissShape = if (judgement == Judgement.VERIFIED) null else {
            "judgement=${judgement.name} join=true beforeLen=${window?.before?.length ?: -1} " +
                "afterLen=${window?.after?.length ?: -1} insertedLen=${join.payload.length} offset=${window?.offset ?: -1}"
        }
        return verdict(judgement)
    }

    private fun readNode(): EditorRead? = try {
        editor.readTarget()
    } catch (error: Exception) {
        null
    }

    /** The node's text as a read of the whole field with the caret at its end. */
    private fun nodeWindow(read: EditorRead?): SurroundingWindow? =
        read?.takeUnless { it.isShowingHintText }?.text?.let { SurroundingWindow(it, "", "", 0) }

    /** Where a write the node vouched for landed, only when it was written at the end of the field and is still there. */
    private fun landedAtEnd(record: Verification, read: EditorRead?): SurroundingWindow? = nodeWindow(read)?.takeIf {
        val expected = foldSpaces(record.join?.payload ?: record.insertedText).trimEnd()
        val endKnown = when (record.action) {
            AccessibilityInsertionRules.Action.COMMIT -> record.beforeWindow?.let { bw ->
                bw.after.isBlank() &&
                    (record.placeholderText != null || record.beforeText == null ||
                        (bw.offset >= 0 && bw.coversDocumentEnd(record.beforeText.length)))
            } == true
            AccessibilityInsertionRules.Action.PASTE -> {
                val before = record.beforeText
                val sel = record.selection
                before != null && sel != null && !(before.isNotEmpty() && sel == EditorSelection(0, 0)) &&
                    sel.end == before.length
            }
        }
        endKnown && expected.isNotEmpty() && foldSpaces(it.before).trimEnd().endsWith(expected)
    }

    /**
     * The connection has already verified this commit. Compose can return a fresh window with
     * no offset while the accessibility node still shows the old draft. Derive a position only
     * for an exact whole-field append. The next take must independently recognise that ending.
     */
    private fun verifiedLanding(record: Verification, window: SurroundingWindow): SurroundingWindow? {
        if (window.offset >= 0) return window
        val read = readNode()
        val before = record.beforeText
        val node = read?.let(AccessibilityInsertionRules::baseline)
        // A stale draft might itself end in the same words. Never remember its pre-write caret.
        if (node != null && (before == null || !AccessibilityInsertionRules.sameText(node, before))) {
            return landedAtEnd(record, read)
        }
        if (before == null || window.selected.isNotEmpty() || window.after.isNotEmpty()) return null
        val selection = record.selection
        if (!AccessibilityInsertionRules.isCompleteDocumentEndCommitWindow(before, selection, record.beforeWindow)) return null
        // Gmail can report 0/0 throughout a nonempty draft. The full connection read above proves its end.
        if (selection != null && selection.start != 0 && selection.start != before.length) return null
        if (window.before.length != before.length + record.insertedText.length ||
            !AccessibilityInsertionRules.sameText(window.before, before + record.insertedText)) return null
        return window.copy(offset = 0)
    }

    private fun judge(record: Verification): Tick {
        record.join?.let { return judgeJoin(record, it) }
        // The commit route's first evidence is a second read off the same connection; the node judge
        // decides only when the windows cannot (`AccessibilityInsertionRules.judgeWindow`).
        val window = if (record.action == AccessibilityInsertionRules.Action.COMMIT) readSurrounding() else null
        val byWindow = window?.let { AccessibilityInsertionRules.judgeWindow(record, it) }
        if (byWindow != null) {
            if (byWindow == Judgement.MISS) {
                val rescued = rescueCommitMissWithNode(record)
                if (rescued != null) return rescued
            }
            lastJudgement = byWindow
            if (byWindow == Judgement.MISS) sawMiss = true
            evidence = Evidence.SURROUNDING
            if (byWindow == Judgement.VERIFIED) {
                landedWindow = verifiedLanding(record, window)
            }
            if (captureObservation && byWindow == Judgement.VERIFIED) {
                observation = AccessibilityInsertionRules.windowObservation(record, window) { observationRejection = it }
                // A placeholder baseline came from the connection alone: the node, read after the write, must show what
                // the connection read and declare the old text as its hint, the proof that the old text was no draft.
                val placeholder = record.placeholderText
                if (observation != null && placeholder != null) {
                    nodeConfirmsPlaceholder(window.before + window.after, placeholder)?.let {
                        observation = null
                        observationRejection = it
                    }
                }
            }
            lastMissShape = when (byWindow) {
                Judgement.VERIFIED -> null
                Judgement.MISS, Judgement.UNREADABLE -> "judgement=${byWindow.name} evidence=SURROUNDING " +
                    "beforeLen=${window.before.length} afterLen=${window.after.length} " +
                    "insertedLen=${record.insertedText.length} offset=${window.offset}"
            }
            return verdict(byWindow)
        }
        val read = readNode()
        val judgement = if (read == null) Judgement.UNREADABLE else AccessibilityInsertionRules.judge(nodeRecord(record, read), read)
        lastJudgement = judgement
        if (judgement == Judgement.MISS) sawMiss = true
        if (judgement == Judgement.UNREADABLE && unreadableSinceMs < 0) unreadableSinceMs = editor.now()
        evidence = if (judgement == Judgement.UNREADABLE) Evidence.UNREADABLE else Evidence.NODE
        if (judgement == Judgement.VERIFIED) landedWindow = landedAtEnd(record, read)
        if (captureObservation && judgement == Judgement.VERIFIED && read != null) {
            observation = nodeObservation(record, read)
        }
        lastMissShape = when (judgement) {
            Judgement.VERIFIED -> null
            Judgement.MISS -> "judgement=MISS actualLen=${read?.text?.length ?: -1} " +
                "beforeLen=${record.beforeText?.length ?: -1} insertedLen=${record.insertedText.length} " +
                "selection=${record.selection?.let { "${it.start}/${it.end}" } ?: "none"}"
            Judgement.UNREADABLE -> "judgement=UNREADABLE readNull=${read == null} " +
                "hint=${read?.isShowingHintText ?: false} baselineKnown=${record.beforeText != null}"
        }
        return verdict(judgement)
    }

    /**
     * A COMMIT-route window MISS means the pipe's re-read did not show the payload. On some editors
     * (Chrome web inputs) that re-read is STALE: it answers with the pre-write context and offset=0
     * even after the write landed, so [AccessibilityInsertionRules.judgeWindow] sees a document-start
     * read too short to hold the payload and returns MISS. Before accepting that and dropping to the
     * clipboard, read the pinned node once: the node holds the field's own text and is what verifies
     * the PASTE route reliably on these same editors. ONLY a node judge of VERIFIED overrides the
     * window MISS; a missing, unreadable, partial, or genuinely empty field keeps the MISS and the
     * clipboard fallback, so a real dropped write is never trusted. The write is not re-issued: this
     * only re-reads. Returns a Verified tick on rescue, or null to keep the window verdict.
     */
    private fun rescueCommitMissWithNode(record: Verification): Tick? {
        val read = readNode() ?: return null
        if (AccessibilityInsertionRules.judge(nodeRecord(record, read), read) != Judgement.VERIFIED) return null
        landedWindow = landedAtEnd(record, read)
        lastJudgement = Judgement.VERIFIED
        evidence = Evidence.NODE
        if (captureObservation) observation = nodeObservation(record, read)
        lastMissShape = null
        return verdict(Judgement.VERIFIED)
    }

    /** Null when the pinned node, read now, holds exactly [text] and declares [placeholder] as its hint; else the failed check. */
    private fun nodeConfirmsPlaceholder(text: String, placeholder: String): String? {
        val read = readNode() ?: return "node_unreadable_after_write"
        val actual = read.text?.takeUnless { read.isShowingHintText } ?: return "node_unreadable_after_write"
        if (!AccessibilityInsertionRules.sameText(actual, text)) return "node_disagrees_after_write"
        if (read.hintText != placeholder) return "placeholder_not_declared_hint"
        return null
    }

    // Samsung Notes can end an appended dictation with a paragraph break instead of our seam space.
    // Both reads must describe the same append, preserving the entire old body and the dictated words.
    private fun nodeRecord(record: Verification, read: EditorRead): Verification {
        if (!editor.requiresVerifiedCommit || record.beforeWasHint || read.isShowingHintText ||
            text.lastOrNull()?.isWhitespace() != false || record.insertedText.isBlank()) return record
        val before = record.beforeText ?: return record
        val start = record.beforeWindow ?: return record
        if (!start.composable || start.selected.isNotEmpty() || start.after.isNotEmpty() || !start.coversDocumentEnd(before.length) ||
            !before.endsWith(start.before)) return record
        val paragraph = record.insertedText.removeSuffix(" ") + "\n"
        val actual = read.text ?: return record
        return if (actual.length == before.length + paragraph.length && actual.startsWith(before) && actual.endsWith(paragraph)) {
            record.copy(insertedText = paragraph)
        } else record
    }

    private fun nodeObservation(record: Verification, read: EditorRead): ObservedInsertion? {
        // An address bar that dropped the trailing space is observed against the words it kept (#495).
        AccessibilityInsertionRules.trimmedSpaceRecord(record, read)?.let { trimmed ->
            return AccessibilityInsertionRules.observation(trimmed, read) { observationRejection = it }
        }
        val effective = nodeRecord(record, read)
        val observed = AccessibilityInsertionRules.observation(effective, read) { observationRejection = it } ?: return null
        // The native paragraph ending belongs to Notes. Only the words are eligible for a lesson.
        return if (effective === record) observed else ObservedInsertion(observed.text, observed.start, observed.end - 1)
    }

    private fun verdict(judgement: Judgement): Tick = when {
        judgement == Judgement.VERIFIED -> Tick.Verified(checkNotNull(route))
        // Trust a landed-but-unreadable commit EARLY, once the field has been unreadable long enough
        // that it is structural rather than slow: this is what removes the 2.5 s stall in Chrome, not
        // the expiry path below.
        commitLandedButUnreadable() && unreadableGraceElapsed() -> trustedCommit()
        expired() -> expiredTick()
        else -> Tick.Waiting
    }

    /** A landed-but-unreadable commit reported as delivered, tagged so the outcome line stays honest. */
    private fun trustedCommit(): Tick {
        evidence = Evidence.COMMIT_TRUSTED
        return Tick.Verified(InsertionRoute.COMMIT)
    }

    private fun unreadableGraceElapsed(): Boolean =
        unreadableSinceMs >= 0 && editor.now() - unreadableSinceMs >= UNREADABLE_COMMIT_TRUST_MS

    /**
     * The outcome when the deadline passes with no VERIFIED judgement. A commit sent cleanly through
     * the input connection into a field that stayed UNREADABLE the whole time is trusted as delivered
     * rather than dropped to the clipboard: `commitText` is how a keyboard types, the field took it,
     * and the write happened exactly once (`tick` re-judges without re-writing), so there is no
     * double-insert risk. Chrome's web inputs answer every read with null, and clipboard-with-a-warning
     * on every such take is worse than trusting a write that landed. The trust is narrow on purpose,
     * see [commitLandedButUnreadable]; every other expiry keeps the clipboard fallback. The early
     * path in [verdict] normally trusts first; this covers a deadline reached before the grace.
     */
    private fun expiredTick(): Tick {
        unrestoredJoinSelection?.let { (prevBaseline, prevJoin) ->
            unrestoredJoinSelection = null
            abandonJoinSelection(prevBaseline, prevJoin)
        }
        verification?.let { record ->
            if (record.action == AccessibilityInsertionRules.Action.PASTE) {
                record.join?.let { abandonJoinSelection(record.beforeText, it) }
            }
        }
        return if (commitLandedButUnreadable()) trustedCommit() else Tick.Expired(written)
    }

    /**
     * Trust a commit on expiry ONLY when it was the COMMIT route, the input connection accepted it
     * cleanly (`VOID`, never `THREW` or a refusal), a write was sent, and every judgement across the
     * attempt was UNREADABLE. A single MISS ([sawMiss]) is real evidence the editor changed or dropped
     * the payload and always keeps the clipboard fallback; the PASTE route and a throw are never
     * trusted.
     */
    private fun commitLandedButUnreadable(): Boolean =
        !editor.requiresVerifiedCommit && route == InsertionRoute.COMMIT && verification?.join == null &&
            returned == Returned.VOID &&
            written &&
            !sawMiss &&
            lastJudgement == Judgement.UNREADABLE &&
            editor.commitSessionLive()

    /**
     * The same window on both sides of the write: enough before the caret to hold the payload plus
     * the [WINDOW_CHARS] the judge compares AND to show whether the draft already ended that way, and
     * [WINDOW_CHARS] after it.
     */
    private fun readSurrounding(): SurroundingWindow? = try {
        editor.readSurrounding(text.length + 2 * WINDOW_CHARS, WINDOW_CHARS)
    } catch (error: Exception) {
        null
    }

    /** What to write here; null when the question about its first capital just went out, which ends this turn. */
    private fun payloadFor(
        baseline: String?,
        selection: EditorSelection?,
        opensSentence: Boolean,
        capitalizeOwedStart: Boolean = false,
    ): InsertionText.SmartPayloadPlan? {
        if (!smartInsertion || baseline == null || selection == null) {
            return InsertionText.SmartPayloadPlan(text, false)
        }
        val seam = if (opensSentence || !continuesSentences) null else {
            InsertionText.continuationSeam(baseline, text, selection.start, selection.end)
        }
        if (seam != null && askCasing(seam)) return null
        val dictation = casingText?.takeIf { seam == casingAsked } ?: text
        return InsertionText.smartPayloadPlan(
            baseline,
            dictation,
            selection.start,
            selection.end,
            opensSentence = capitalizeOwedStart,
        )
    }

    private fun nodeJoinWindow(baseline: String?, selection: EditorSelection?): SurroundingWindow? {
        if (baseline == null || selection == null) return null
        if (selection.start !in 0..baseline.length || selection.end !in selection.start..baseline.length) return null
        if (baseline.isNotEmpty() && selection == EditorSelection(0, 0)) return null
        return SurroundingWindow(
            before = baseline.substring(0, selection.start),
            selected = baseline.substring(selection.start, selection.end),
            after = baseline.substring(selection.end),
            offset = 0,
        )
    }

    private fun selectForJoin(baseline: String?, start: Int, end: Int): Boolean = try {
        editor.selectRange(baseline, start, end)
    } catch (_: Exception) {
        false
    }

    private fun abandonJoinSelection(baseline: String?, join: PendingFullStop.Join): Boolean = try {
        editor.abandonJoinSelection(baseline, join)
    } catch (_: Exception) {
        false
    }

    /**
     * True when the question went out. Asked once, and never so late that the turn after it could miss the
     * deadline: the words matter more than their first letter.
     */
    private fun askCasing(seam: InsertionText.ContinuationSeam): Boolean {
        if (casingAsked != null) return false
        if (deadlineMs - editor.now() < 2 * AccessibilityInsertionRunner.RETRY_INTERVAL_MS) return false
        casingAsked = seam
        casingOpen = true
        try {
            editor.askCasing(seam)
        } catch (error: Exception) {
            casingOpen = false
        }
        return casingOpen
    }

    /**
     * The pinned editor was not found focused (#201): when a sibling in the same focused window holds input
     * focus, try ONCE to give it back, then let the next tick locate again. Checked against the deadline
     * first; a guard refusal ([RefocusResult.DECLINED]) spends nothing and may be asked again next tick;
     * an accepted, rejected or thrown action spends the one action.
     */
    private fun refocusThenWait(): Tick {
        if (refocusTried || expired()) return Tick.Waiting
        val result = try {
            editor.refocusOriginal()
        } catch (error: Exception) {
            RefocusResult.THREW
        }
        refocusResult = result
        if (result.sentAnAction) refocusTried = true
        return Tick.Waiting
    }

    private fun locate(): TargetState? = try {
        editor.locateTarget()
    } catch (error: Exception) {
        null
    }

    private fun commitEligible(): Boolean = try {
        editor.commitEligible()
    } catch (error: Exception) {
        false
    }

    /** Unknown counts as yes: a join then becomes an ordinary insertion. */
    private fun composing(): Boolean = try {
        editor.composing()
    } catch (error: Exception) {
        true
    }

    private fun pasteTargetReady(
        expectedBaseline: String?,
        expectedSelection: EditorSelection?,
    ): Boolean = try {
        editor.pasteTargetReady(expectedBaseline, expectedSelection)
    } catch (error: Exception) {
        false
    }

    private fun stage(payload: String): Boolean = try {
        editor.stageClipboard(payload)
    } catch (error: Exception) {
        false
    }

    private fun expired(): Boolean = editor.now() >= deadlineMs

    private fun noteOverrun() {
        if (editor.now() > deadlineMs) overrun = true
    }

    companion object {
        // How long a committed field must stay UNREADABLE before the commit is trusted as delivered.
        // Well under the insertion deadline: a slow-but-readable editor answers a real read inside this
        // window and verifies normally; a structurally unreadable one (Chrome) is trusted here instead
        // of stalling to the deadline. Two to three 125 ms retries.
        private const val UNREADABLE_COMMIT_TRUST_MS = 250L
    }
}
