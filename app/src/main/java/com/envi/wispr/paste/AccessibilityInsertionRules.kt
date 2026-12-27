package com.envi.wispr.paste

import com.envi.wispr.dictionary.FinishedEditCandidate
import com.envi.wispr.dictionary.ObservedInsertion

/**
 * Pure safety rules shared by the accessibility insertion path and its tests.
 *
 * The judge here never reads the caret. Gmail reports `0/0` before and after a write however far into
 * the field the words went (`device-testing.md` FACT: what-gmail-actually-does-to-insertion-2026-08-30),
 * so a caret clause turned every landed dictation into "Copied too, if it did not arrive". What the
 * judge reads instead is the CHANGED REGION: the field after the write must equal the field before it
 * with the dictated text spliced in exactly once (#141).
 */
internal object AccessibilityInsertionRules {
    data class EditorSelection(val start: Int, val end: Int)

    /** The ONE write a dictation is allowed to make (#141: one route, one write). */
    enum class Action {
        COMMIT,
        PASTE,
    }

    /**
     * Three answers, because "not there" and "cannot see" are different facts to the caller: both keep
     * judging to the deadline without another write, but only one of them says the editor was readable.
     */
    enum class Judgement {
        VERIFIED,
        MISS,
        UNREADABLE,
    }

    /**
     * A raw editor read. `text == null` is what the node gave back, not a folded empty string, so the
     * judge can tell an unknown baseline from an empty field.
     */
    data class EditorRead(
        val text: String?,
        val isShowingHintText: Boolean,
        /** The field's declared hint; read only to confirm a placeholder after a write ([placeholderOf]). */
        val hintText: String? = null,
    )

    /**
     * What the field looked like immediately before the write, and what was written.
     *
     * `beforeText == null` is an UNKNOWN baseline: the node judge cannot verify against it and answers
     * [Judgement.UNREADABLE]. A positively identified hint is an EMPTY baseline (`""`, `beforeWasHint`).
     */
    data class Verification(
        val action: Action,
        val beforeText: String?,
        val beforeWasHint: Boolean,
        val selection: EditorSelection?,
        val insertedText: String,
        /** The commit route's pre-write read off the input connection; null on the paste route. */
        val beforeWindow: SurroundingWindow? = null,
        /**
         * The pre-write node text that [placeholderOf] read as an empty field's placeholder. Delivery never uses it:
         * [beforeText] stays the node's text, so verification is exactly as before. Only [windowObservation] reads
         * it, to watch an edit in a field the connection showed empty.
         */
        val placeholderText: String? = null,
        /**
         * True only on a COMMIT at the end of a complete document-start window where smart
         * insertion appended a single trailing ASCII space (#495).
         */
        val allowsTrimmedTrailingSpace: Boolean = false,
        /** Set when this write also puts back the last take's full stop: only [judgeJoin] may judge it. */
        val join: PendingFullStop.Join? = null,
    )

    /**
     * How many characters the commit route reads on each side of the caret: the same window the smart
     * composer inspects (`InsertionText` CONTEXT_LIMIT), so a seam it repairs was really seen.
     */
    const val WINDOW_CHARS = 64

    /**
     * A read off the input connection: the text before the caret, the selected text, the text after
     * it, and whether [before] starts at the document start. The commit route composes against this
     * and judges against a second one, so it never depends on the node exposing its text.
     */
    data class SurroundingWindow(
        val before: String,
        val selected: String,
        val after: String,
        /** Where [before] starts in the document; -1 when the editor does not say (Chrome). */
        val offset: Int,
    ) {
        val atDocumentStart: Boolean
            get() = offset == 0

        /**
         * An empty left context that is NOT the document start is an editor that gave nothing back,
         * and the smart composer would read it as a sentence start; such a window composes nothing.
         */
        val composable: Boolean
            get() = atDocumentStart || before.isNotEmpty()

        /**
         * Whether this read reaches the END of a document of [documentLength] characters. The pipe
         * never promises a complete tail (an editor may answer with fewer characters than asked), so
         * completeness is proven from outside: the node's own text length, read at the same moment.
         */
        fun coversDocumentEnd(documentLength: Int): Boolean =
            offset >= 0 && offset + before.length + selected.length + after.length == documentLength

        /**
         * Resolves an unknown [offset] (`-1`, Chrome / Gmail) against a full [documentText] read when
         * the surrounding slice sits unambiguously inside it; returns `this` unchanged otherwise.
         */
        fun anchorTo(documentText: String?, selection: EditorSelection? = null): SurroundingWindow {
            if (offset >= 0 || documentText == null) return this
            val sliceLen = before.length + selected.length + after.length
            if (sliceLen > documentText.length) return this
            if (documentText.isEmpty() && sliceLen == 0) return copy(offset = 0)
            val foldedDoc = foldSpaces(documentText)
            val foldedSlice = foldSpaces(before + selected + after)
            val fakeZeroSelection = selection != null &&
                selection.start == 0 && selection.end == 0 && documentText.isNotEmpty()
            if (selection != null && !fakeZeroSelection) {
                if (selection.end - selection.start != selected.length) return this
                val startOffset = selection.start - before.length
                if (startOffset < 0 || startOffset + sliceLen > documentText.length) return this
                return if (foldedDoc.substring(startOffset, startOffset + sliceLen) == foldedSlice) {
                    copy(offset = startOffset)
                } else this
            }
            if (selected.isEmpty() && after.isBlank() && before.isNotEmpty()) {
                val startOffset = documentText.length - sliceLen
                if (startOffset >= 0 &&
                    foldedDoc.substring(startOffset) == foldedSlice &&
                    foldedDoc.indexOf(foldedSlice) == startOffset
                ) {
                    return copy(offset = startOffset)
                }
            }
            return this
        }
    }

    /**
     * The one derivation of a [SurroundingWindow] from what `getSurroundingText` reports: the text
     * with the selection inside it, the selection relative to that text, and the text's offset in the
     * document. Inconsistent numbers give null, which the caller treats as "no window".
     */
    fun window(text: CharSequence?, selectionStart: Int, selectionEnd: Int, offset: Int): SurroundingWindow? {
        val whole = text?.toString() ?: return null
        if (selectionStart !in 0..whole.length || selectionEnd !in selectionStart..whole.length) return null
        return SurroundingWindow(
            before = whole.substring(0, selectionStart),
            selected = whole.substring(selectionStart, selectionEnd),
            after = whole.substring(selectionEnd),
            offset = offset,
        )
    }

    fun isExpectedWindow(
        packageName: String?,
        windowId: Int,
        expectedPackageName: String,
        expectedWindowId: Int,
    ): Boolean = packageName == expectedPackageName && windowId == expectedWindowId

    /**
     * Android may expose an empty editor's hint through node.text. It is not user content.
     *
     * This fold is for the PRE-WRITE snapshot and for composing the smart payload only. The judge takes
     * the raw [EditorRead] on both sides, because a hint AFTER the write is not "the field is empty",
     * it is "the words are not visible", which is a different answer.
     */
    fun observableEditorText(text: CharSequence?, isShowingHintText: Boolean): String =
        if (isShowingHintText) "" else text?.toString().orEmpty()

    /**
     * The node text that is only the placeholder of an empty field, or null. WhatsApp's empty compose box puts
     * "Message" in the node's text with neither the hint flag nor a declared hint (build 339, read on the S26),
     * so its baseline never matched and no edit there was ever watched. The mark is the input connection, read at
     * the same write, reporting an empty document from its start. The node's caret says nothing either way: for a
     * few seconds after the box is emptied WhatsApp reports one on the prompt (#589, build 399). After the write
     * the node must hold what the connection read and declare that same text as its hint (WhatsApp does, once the
     * box holds text); real draft text is never its field's hint. It only lets [windowObservation] watch an edit
     * there; delivery keeps judging against the node's text.
     */
    fun placeholderOf(read: EditorRead, window: SurroundingWindow?): String? {
        if (read.isShowingHintText || window == null) return null
        val text = read.text?.takeIf { it.isNotEmpty() } ?: return null
        val empty = window.atDocumentStart && window.before.isEmpty() && window.selected.isEmpty() && window.after.isEmpty()
        return if (empty) text else null
    }

    /** The baseline a pre-write read establishes: `""` for a hint, the text otherwise, null when unread. */
    fun baseline(read: EditorRead): String? = if (read.isShowingHintText) "" else read.text

    /**
     * The ONE way a node read becomes the `(baseline, selection)` pair the paste route composes against
     * and compares at the write boundary. Two call sites deriving it separately disagreed on a null
     * text (one kept null, one folded it to `""`), which made every boundary check report a changed
     * context on editors that expose no text (Codex code review round 9).
     */
    data class Snapshot(val baseline: String?, val selection: EditorSelection?)

    fun snapshot(text: CharSequence?, isShowingHintText: Boolean, selectionStart: Int, selectionEnd: Int): Snapshot {
        val read = EditorRead(text?.toString(), isShowingHintText)
        return Snapshot(
            baseline = baseline(read),
            selection = normalizedSelection(observableEditorText(text, isShowingHintText), selectionStart, selectionEnd),
        )
    }

    /** Samsung reports -1/-1 for some focused empty editors. Treat that as the start. */
    fun normalizedSelection(text: String, selectionStart: Int, selectionEnd: Int): EditorSelection? {
        if (selectionStart < 0 || selectionEnd < 0) {
            return if (text.isEmpty()) EditorSelection(0, 0) else null
        }
        if (selectionStart !in 0..text.length || selectionEnd !in selectionStart..text.length) {
            return null
        }
        return EditorSelection(selectionStart, selectionEnd)
    }

    /**
     * Judges a write against a fresh read of the same field.
     *
     * The reported COLLAPSED caret is never trusted as a position: Gmail reports `0/0` while the caret
     * is at the end, so the splice may be anywhere. A non-collapsed RANGE is trusted, because the user
     * made it, and the replacement must land exactly there. A read that is null or a hint is
     * [Judgement.UNREADABLE]; a complete read that fails the delta is [Judgement.MISS], which covers an
     * editor that transformed the payload (smart quotes, autocorrect) and is reported with the hedged
     * line rather than a false success.
     */
    fun judge(verification: Verification, after: EditorRead): Judgement {
        val before = verification.beforeText?.let(::foldSpaces) ?: return Judgement.UNREADABLE
        val actual = after.text?.let(::foldSpaces) ?: return Judgement.UNREADABLE
        if (after.isShowingHintText) return Judgement.UNREADABLE
        val inserted = foldSpaces(verification.insertedText)
        val selection = verification.selection
        if (selection != null && selection.start != selection.end &&
            (selection.start !in 0..before.length || selection.end !in selection.start..before.length)
        ) {
            return Judgement.UNREADABLE
        }
        if (isSingleInsertion(before, selection, inserted, actual)) {
            return Judgement.VERIFIED
        }
        if (landedWithTrimmedSpace(verification, before, actual)) {
            return Judgement.VERIFIED
        }
        return Judgement.MISS
    }

    /**
     * Judges a commit against a second read off the same input connection, or answers null when the
     * windows cannot decide and the node judge must.
     *
     * The write landed when the text immediately before the caret went from `tail` to
     * `tail + inserted` and the text immediately after the caret is unchanged, where `tail` is the
     * last [WINDOW_CHARS] characters the pre-write read held before the caret. Three cases hand over
     * to the node judge: a pre-write read too short to show whether the draft ALREADY ended with
     * `tail + inserted`; a draft that did (a repetitive one, where a landed write and no write look
     * the same); and a post-write read too short to hold `tail + inserted` that is not the document
     * start (the editor truncated it). A too-short post-write read that IS the document start is a
     * complete read of a field that does not hold the words: MISS.
     */
    fun judgeWindow(verification: Verification, after: SurroundingWindow): Judgement? {
        val before = verification.beforeWindow ?: return null
        // A selection is replaced by the commit, and the windows cannot tell "replaced with the same
        // words" from "nothing happened and the selection collapsed": the node judge, which holds
        // the range, decides those (Codex code review round 1 of chunk 2).
        if (before.selected.isNotEmpty() || after.selected.isNotEmpty()) return null
        val inserted = foldSpaces(verification.insertedText)
        if (inserted.isEmpty()) return null
        val pre = foldSpaces(before.before)
        val expected = pre.takeLast(WINDOW_CHARS) + inserted
        if (!before.atDocumentStart && pre.length < expected.length) return null
        if (pre.endsWith(expected)) return null
        val actual = foldSpaces(after.before)
        if (actual.length < expected.length) {
            return if (after.atDocumentStart) Judgement.MISS else null
        }
        if (!actual.endsWith(expected)) return Judgement.MISS
        // The text after the caret must be the same read as before: both windows asked for the same
        // length, so a different length is evidence the windows cannot weigh (a lost or grown tail,
        // or an editor that truncated one read), never a prefix to be waved through. The one
        // exception is whitespace at the END of the document: Gmail on the S26 absorbs the single
        // space that sat after the caret at the end of the draft (2026-09-13, build 110: `after=1`
        // before the commit, `after=0` after it, 1 dictation in 5), and that space is not content.
        // The exception needs PROOF that the pre-write tail was the whole tail, and the pipe cannot
        // give it (Codex chunk 2 round 3): the node's text length read before the write is that
        // proof. A commit at the caret cannot add words after the caret, so a shorter post-write
        // tail that trims to the same text has lost nothing but whitespace.
        val tailBefore = foldSpaces(before.after)
        val tailAfter = foldSpaces(after.after)
        val documentLength = verification.beforeText?.length
        when {
            tailBefore.length == tailAfter.length -> if (tailBefore != tailAfter) return Judgement.MISS
            documentLength != null && before.coversDocumentEnd(documentLength) &&
                tailAfter.length < tailBefore.length &&
                tailBefore.trimEnd() == tailAfter.trimEnd() -> Unit
            else -> return null
        }
        return Judgement.VERIFIED
    }

    /**
     * Judges a join against a later read of the field. It landed only when the payload sits at exactly the
     * replaced range with the old text before it and nothing but blank space after it; an editor may drop the one
     * trailing space. A read that cannot show this is [Judgement.UNREADABLE], and a join is never trusted unread.
     */
    fun judgeJoin(join: PendingFullStop.Join, after: SurroundingWindow): Judgement {
        if (after.offset < 0) return Judgement.UNREADABLE
        val expected = foldSpaces(join.before).takeLast(WINDOW_CHARS) + foldSpaces(join.payload)
        val actual = foldSpaces(after.before)
        if (actual.length < expected.length - 1 && !after.atDocumentStart) return Judgement.UNREADABLE
        if (after.selected.isNotEmpty() || after.after.isNotBlank()) return Judgement.MISS
        val caret = after.offset + actual.length
        val end = join.start + join.payload.length
        val landed = caret == end && actual.endsWith(expected) ||
            expected.endsWith(' ') && caret == end - 1 && actual.endsWith(expected.dropLast(1))
        return if (landed) Judgement.VERIFIED else Judgement.MISS
    }

    /**
     * Text observation is stricter than delivery. A full read must identify one unique actual splice.
     * A trusted selection can disambiguate repeats. A collapsed or missing selection cannot.
     */
    fun observation(verification: Verification, after: EditorRead, onReject: (String) -> Unit = {}): ObservedInsertion? {
        // [onReject] receives the refusing check's name (no text), for diagnostics only.
        fun reject(check: String): ObservedInsertion? = null.also { onReject(check) }
        val before = verification.beforeText ?: return reject("before_text_unknown")
        val actual = after.text?.takeUnless { after.isShowingHintText } ?: return reject("after_text_unreadable_or_hint")
        if (before.length > FinishedEditCandidate.MAX_FIELD_CHARS || actual.length > FinishedEditCandidate.MAX_FIELD_CHARS) return reject("field_over_limit")
        val inserted = foldSpaces(verification.insertedText)
        if (inserted.isEmpty()) return reject("inserted_text_empty")
        val foldedBefore = foldSpaces(before)
        val foldedActual = foldSpaces(actual)
        if (foldedBefore == foldedActual) return reject("field_unchanged")
        val selection = verification.selection
        if (selection != null && selection.start != selection.end) {
            if (!isSingleInsertion(foldedBefore, selection, inserted, foldedActual)) return reject("selection_not_single_insertion")
            return ObservedInsertion(actual, selection.start, selection.start + inserted.length)
        }
        if (foldedActual.length != foldedBefore.length + inserted.length) return reject("length_delta_mismatch")
        val prefix = foldedBefore.commonPrefixWith(foldedActual).length
        val suffix = foldedBefore.commonSuffixWith(foldedActual).length
        val low = foldedBefore.length - suffix
        val high = prefix
        if (low > high) return reject("splice_bounds_inverted")
        val limit = high + inserted.length
        val first = firstOccurrence(foldedActual, inserted, low, limit)
        if (first < 0) return reject("inserted_text_not_found")
        if (firstOccurrence(foldedActual, inserted, first + 1, limit) >= 0) return reject("inserted_text_ambiguous")
        return ObservedInsertion(actual, first, first + inserted.length)
    }

    /** Reuse the commit proof only when the read includes the entire known field. */
    fun windowObservation(verification: Verification, after: SurroundingWindow, onReject: (String) -> Unit = {}): ObservedInsertion? {
        val before = verification.beforeWindow ?: return null.also { onReject("before_window_unknown") }
        val placeholder = verification.placeholderText
        val judged = if (placeholder != null) {
            // The connection showed an empty field. The node's old text is proved to be the placeholder only by the
            // node itself after the write (it then declares that text as its hint: [InsertionAttempt] checks it).
            // Here: the whole placeholder still in the field is ambiguous, so a dictated placeholder word only costs
            // that take its observation.
            if (!after.atDocumentStart) return null.also { onReject("window_does_not_cover_field") }
            if (foldSpaces(after.before + after.after).contains(foldSpaces(placeholder))) {
                return null.also { onReject("after_text_contains_placeholder") }
            }
            verification.copy(beforeText = "", selection = null)
        } else {
            val baseline = verification.beforeText ?: return null.also { onReject("before_text_unknown") }
            if (!before.atDocumentStart || !after.atDocumentStart || !before.coversDocumentEnd(baseline.length)) {
                // Counts only (#589): which side of the read fell short, and what the node showed before the write.
                val counts = "nodeChars=${baseline.length} nodeCaret=${verification.selection != null} " +
                    "hintFlag=${verification.beforeWasHint} beforeStart=${before.atDocumentStart} " +
                    "beforeChars=${before.before.length}+${before.selected.length}+${before.after.length} " +
                    "afterStart=${after.atDocumentStart} afterChars=${after.before.length + after.after.length}"
                return null.also { onReject("window_does_not_cover_field $counts") }
            }
            verification
        }
        if (after.before.length + after.after.length > FinishedEditCandidate.MAX_FIELD_CHARS) return null.also { onReject("field_over_limit") }
        return observation(judged, EditorRead(after.before + after.after, isShowingHintText = false), onReject)
    }

    /**
     * The ONE editor transformation the judge tolerates, and only because it was read off the founder's
     * own draft: Gmail's compose stores a seam space as a NO-BREAK SPACE (U+00A0), so a landed
     * dictation read back with the same length and failed the exact delta on that one character
     * (build 107, 2026-09-13: `judgement=MISS actualLen=67 beforeLen=46 insertedLen=21`, the node
     * text holding `\\xa0` where the payload had a space). Both spaces are folded to U+0020 on every
     * side of the comparison. Nothing else is normalised: a word, a quote or a full stop the editor
     * changed is still a MISS, because those are content.
     */

    fun sameText(a: String, b: String): Boolean = foldSpaces(a) == foldSpaces(b)

    /** Gmail stores a typed space as U+00A0; every editor read is compared with it folded to U+0020. */
    internal fun foldSpaces(text: String): String =
        if (text.indexOf(' ') < 0) text else text.replace(' ', ' ')

    /**
     * The record a learning observation should read when [judge] verified [after] only through the trimmed trailing
     * space (#495: Chrome's and Brave's address bars drop it): the same record with that one space removed from the
     * payload, or null when the trimmed rule did not decide this read.
     */
    fun trimmedSpaceRecord(verification: Verification, after: EditorRead): Verification? {
        val before = verification.beforeText ?: return null
        val actual = after.text?.takeUnless { after.isShowingHintText } ?: return null
        if (!landedWithTrimmedSpace(verification, foldSpaces(before), foldSpaces(actual))) return null
        return verification.copy(insertedText = verification.insertedText.dropLast(1), allowsTrimmedTrailingSpace = false)
    }

    /** The one trimmed-space match [judge] and [trimmedSpaceRecord] share, on space-folded texts (#495, Codex r2 review 6). */
    private fun landedWithTrimmedSpace(verification: Verification, foldedBefore: String, foldedActual: String): Boolean {
        val trimmed = trimmedTrailingSpaceCandidate(verification) ?: return false
        return foldedActual == foldedBefore + trimmed
    }

    /**
     * Whether [beforeWindow] captures the entire field up to a collapsed caret at document end and
     * agrees with [beforeText] and [selection] when the node exposed them.
     */
    fun isCompleteDocumentEndCommitWindow(
        beforeText: String?,
        selection: EditorSelection?,
        beforeWindow: SurroundingWindow?,
    ): Boolean =
        (selection == null || selection.start == selection.end) &&
            beforeWindow != null &&
            beforeWindow.atDocumentStart &&
            beforeWindow.selected.isEmpty() &&
            beforeWindow.after.isEmpty() &&
            (beforeText == null || foldSpaces(beforeText) == foldSpaces(beforeWindow.before))

    /**
     * When a COMMIT at the end of a complete document-start window carries a single trailing ASCII
     * space appended by [com.envi.wispr.insertion.InsertionText.smartPayloadPlan], returns the
     * payload without that one space (checked before NBSP folding, and only when non-whitespace
     * content precedes it). Chrome's address bar strips that trailing space on an initial commit,
     * causing [judgeWindow] to report [Judgement.MISS] and hand off to node rescue (#495).
     */
    private fun trimmedTrailingSpaceCandidate(verification: Verification): String? {
        if (verification.action != Action.COMMIT || !verification.allowsTrimmedTrailingSpace) return null
        if (!isCompleteDocumentEndCommitWindow(
                verification.beforeText,
                verification.selection,
                verification.beforeWindow,
            )
        ) {
            return null
        }
        val raw = verification.insertedText
        if (!raw.endsWith(' ')) return null
        val withoutFinalSpace = raw.dropLast(1)
        if (withoutFinalSpace.isEmpty() || withoutFinalSpace.last().isWhitespace() || withoutFinalSpace.endsWith('\u00A0')) {
            return null
        }
        return foldSpaces(withoutFinalSpace)
    }

    /**
     * Whether [after] is [before] with [inserted] spliced in exactly once.
     *
     * A trusted range (`start != end`) must be replaced at its exact position. A collapsed or absent
     * selection accepts the splice at any one index, and the length clause is what refuses a double
     * paste. An unchanged field is never a verified insertion, so replacing a range with identical
     * text is a miss.
     */
    fun isSingleInsertion(
        before: String,
        selection: EditorSelection?,
        inserted: String,
        after: String,
    ): Boolean {
        if (inserted.isEmpty() || after == before) return false
        if (selection != null && selection.start != selection.end) {
            if (selection.start !in 0..before.length || selection.end !in selection.start..before.length) {
                return false
            }
            return after == before.substring(0, selection.start) + inserted + before.substring(selection.end)
        }
        if (after.length != before.length + inserted.length) return false
        // Linear, on the accessibility service's main thread: `after` is `before` with `inserted`
        // spliced at index i exactly when the first i characters and the last (before.length - i)
        // characters are shared, and `inserted` sits between them. The shared prefix and suffix are
        // measured once; the candidate indices are the overlap of the two, and each is checked in
        // place without rebuilding the field.
        var prefix = 0
        while (prefix < before.length && before[prefix] == after[prefix]) prefix++
        var suffix = 0
        while (suffix < before.length &&
            before[before.length - 1 - suffix] == after[after.length - 1 - suffix]
        ) {
            suffix++
        }
        val lowest = maxOf(0, before.length - suffix)
        val highest = minOf(prefix, before.length)
        // The candidate indices are a contiguous window, so this is one substring search inside
        // `after[lowest, highest + inserted.length)`, done with a failure table so a repetitive draft
        // ("aaaa…" with an insertion that differs only at its last character) costs the window plus the
        // payload, never their product. A naive scan re-compared most of the payload at every index.
        return firstOccurrence(after, inserted, lowest, highest + inserted.length) in lowest..highest
    }

    /**
     * Knuth-Morris-Pratt: the first index in `[from, to)` of [text] at which [pattern] starts, or -1.
     * Linear in the window plus the pattern, whatever the text looks like.
     */
    private fun firstOccurrence(text: String, pattern: String, from: Int, to: Int): Int {
        val end = minOf(to, text.length)
        if (pattern.isEmpty() || end - from < pattern.length) return -1
        val failure = IntArray(pattern.length)
        var k = 0
        for (i in 1 until pattern.length) {
            while (k > 0 && pattern[i] != pattern[k]) k = failure[k - 1]
            if (pattern[i] == pattern[k]) k++
            failure[i] = k
        }
        var matched = 0
        for (i in from until end) {
            while (matched > 0 && text[i] != pattern[matched]) matched = failure[matched - 1]
            if (text[i] == pattern[matched]) matched++
            if (matched == pattern.length) return i - pattern.length + 1
        }
        return -1
    }
}
