package com.envi.wispr.cleanup

import java.text.BreakIterator
import java.util.Locale

internal sealed interface LanguageEditRefusal {
    data object EmptyRange : LanguageEditRefusal
    data object OutOfBounds : LanguageEditRefusal
    data object SplitsCharacter : LanguageEditRefusal
    data object StaleSnapshot : LanguageEditRefusal
    data object OverlappingEdits : LanguageEditRefusal
    data class IntersectsProtectedSpan(val span: LanguageProtectedSpan) : LanguageEditRefusal
    data object ChangesDigits : LanguageEditRefusal
    data object NotAClockChunk : LanguageEditRefusal
}

internal sealed interface LanguageMintResult {
    data class Success(val edit: LanguageTextEdit) : LanguageMintResult
    data class Failure(val refusal: LanguageEditRefusal) : LanguageMintResult
}

internal sealed interface LanguageEditOutcome {
    data class Applied(val text: String) : LanguageEditOutcome
    data class Refused(val refusal: LanguageEditRefusal) : LanguageEditOutcome
}

internal data class LanguageTextEdit(
    val range: Utf16Range,
    val replacement: String,
    val snapshotIdentity: Long,
    val permission: Permission = Permission.Plain,
) {
    sealed interface Permission {
        data object Plain : Permission
        data object RegroupsDigits : Permission
        data class ReplacesClockChunks(val chunks: List<Utf16Range>) : Permission
        data object RewritesNumberAndUnit : Permission
    }
}

/**
 * Immutable original text with UTF-16 coordinates, FNV-1a content identity, grapheme-cluster
 * boundaries, and typed edit minting (#1677), ported from macOS `LanguageTextEdit.swift`.
 */
internal class LanguageTextSnapshot(val text: String) {
    val utf16Length: Int = text.length
    val identity: Long
    val chunks: List<LanguageProtectedSpans.Chunk> by lazy { LanguageProtectedSpans.chunks(text) }
    private val characterBoundaries: IntArray

    init {
        var hash = -3750763034362895579L // 0xcbf29ce484222325
        for (byte in text.toByteArray(Charsets.UTF_8)) {
            hash = (hash xor (byte.toLong() and 0xFFL)) * 1099511628211L // 0x00000100000001b3
        }
        identity = hash

        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(text)
        val bounds = ArrayList<Int>(text.length + 1)
        var pos = iterator.first()
        while (pos != BreakIterator.DONE) {
            bounds += pos
            pos = iterator.next()
        }
        characterBoundaries = IntArray(bounds.size) { bounds[it] }
    }

    fun isScalarBoundary(offset: Int): Boolean {
        if (offset < 0 || offset > utf16Length) return false
        if (offset == 0 || offset == utf16Length) return true
        return !(Character.isLowSurrogate(text[offset]) && Character.isHighSurrogate(text[offset - 1]))
    }

    fun isCharacterBoundary(offset: Int): Boolean =
        characterBoundaries.binarySearch(offset) >= 0

    fun contains(range: Utf16Range): Boolean = range.start >= 0 && range.end <= utf16Length

    fun substring(range: Utf16Range): String? {
        if (!contains(range) || range.start > range.end) return null
        if (!isScalarBoundary(range.start) || !isScalarBoundary(range.end)) return null
        return text.substring(range.start, range.end)
    }

    fun edit(replacing: Utf16Range, replacement: String): LanguageMintResult {
        validate(replacing)?.let { return LanguageMintResult.Failure(it) }
        return LanguageMintResult.Success(LanguageTextEdit(replacing, replacement, identity))
    }

    fun editRegroupingDigits(range: Utf16Range, replacement: String): LanguageMintResult {
        validate(range)?.let { return LanguageMintResult.Failure(it) }
        if (!keepsDigits(range, replacement)) return LanguageMintResult.Failure(LanguageEditRefusal.ChangesDigits)
        return LanguageMintResult.Success(
            LanguageTextEdit(range, replacement, identity, LanguageTextEdit.Permission.RegroupsDigits),
        )
    }

    fun editReplacingClockChunks(
        range: Utf16Range,
        chunks: List<Utf16Range>,
        replacement: String,
    ): LanguageMintResult {
        validate(range)?.let { return LanguageMintResult.Failure(it) }
        if (!isClockEdit(range, chunks, replacement)) return LanguageMintResult.Failure(LanguageEditRefusal.NotAClockChunk)
        return LanguageMintResult.Success(
            LanguageTextEdit(range, replacement, identity, LanguageTextEdit.Permission.ReplacesClockChunks(chunks)),
        )
    }

    fun editRewritingNumberAndUnit(range: Utf16Range, replacement: String): LanguageMintResult {
        validate(range)?.let { return LanguageMintResult.Failure(it) }
        if (!keepsDigits(range, replacement)) return LanguageMintResult.Failure(LanguageEditRefusal.ChangesDigits)
        return LanguageMintResult.Success(
            LanguageTextEdit(range, replacement, identity, LanguageTextEdit.Permission.RewritesNumberAndUnit),
        )
    }

    internal fun validate(range: Utf16Range): LanguageEditRefusal? {
        if (!contains(range) || range.start > range.end) return LanguageEditRefusal.OutOfBounds
        if (range.isEmpty) return LanguageEditRefusal.EmptyRange
        if (!isCharacterBoundary(range.start) || !isCharacterBoundary(range.end)) {
            return LanguageEditRefusal.SplitsCharacter
        }
        return null
    }

    internal fun isClockEdit(range: Utf16Range, chunks: List<Utf16Range>, replacement: String): Boolean {
        if (chunks.isEmpty()) return false
        var previousEnd = range.start
        for (chunk in chunks) {
            if (chunk.isEmpty || chunk.start < previousEnd || chunk.end > range.end) return false
            val chunkText = substring(chunk) ?: return false
            previousEnd = chunk.end
            var idx = 0
            while (idx < chunkText.length && chunkText[idx] in '0'..'9') idx++
            if (idx !in 1..2) return false
            if (idx < chunkText.length && chunkText[idx] == 'h') idx++
            val closing = chunkText.substring(idx)
            if (closing.any { it !in CLOCK_CHUNK_CLOSING }) return false
            if (closing.isNotEmpty()) {
                if (chunk.end != range.end) return false
                if (!replacement.endsWith(closing)) return false
            }
        }
        return true
    }

    internal fun keepsDigits(range: Utf16Range, replacement: String): Boolean {
        val original = substring(range) ?: return false
        val before = asciiDigitsOnly(original) ?: return false
        val after = asciiDigitsOnly(replacement) ?: return false
        return before == after
    }

    private fun asciiDigitsOnly(value: String): String? {
        val digits = StringBuilder()
        var i = 0
        while (i < value.length) {
            val cp = value.codePointAt(i)
            when {
                cp in '0'.code..'9'.code -> digits.append(cp.toChar())
                LanguageProtectedSpans.isDecimalDigit(cp) -> return null
            }
            i += Character.charCount(cp)
        }
        return digits.toString()
    }

    override fun equals(other: Any?): Boolean = other is LanguageTextSnapshot && text == other.text
    override fun hashCode(): Int = text.hashCode()

    private companion object {
        const val CLOCK_CHUNK_CLOSING = ".,;:!?)]}\"'»”’“‘"
    }
}

/**
 * Atomic, fail-closed edit applier over a single [LanguageTextSnapshot] (#1677),
 * ported from macOS `LanguageTextEditor`.
 */
internal object LanguageTextEditor {
    fun apply(edits: List<LanguageTextEdit>, snapshot: LanguageTextSnapshot): LanguageEditOutcome {
        if (edits.isEmpty()) return LanguageEditOutcome.Applied(snapshot.text)
        val spans = LanguageProtectedSpans.collect(snapshot)
        for (edit in edits) {
            if (edit.snapshotIdentity != snapshot.identity) {
                return LanguageEditOutcome.Refused(LanguageEditRefusal.StaleSnapshot)
            }
            snapshot.validate(edit.range)?.let { return LanguageEditOutcome.Refused(it) }
        }
        val ordered = edits.sortedBy { it.range.start }
        for (i in 0 until ordered.size - 1) {
            if (ordered[i].range.end > ordered[i + 1].range.start) {
                return LanguageEditOutcome.Refused(LanguageEditRefusal.OverlappingEdits)
            }
        }
        for (edit in ordered) {
            val intersecting = spans.filter { it.range.intersects(edit.range) }
            when (val perm = edit.permission) {
                LanguageTextEdit.Permission.Plain -> {
                    intersecting.firstOrNull()?.let {
                        return LanguageEditOutcome.Refused(LanguageEditRefusal.IntersectsProtectedSpan(it))
                    }
                }
                LanguageTextEdit.Permission.RegroupsDigits -> {
                    if (!snapshot.keepsDigits(edit.range, edit.replacement)) {
                        return LanguageEditOutcome.Refused(LanguageEditRefusal.ChangesDigits)
                    }
                    for (span in intersecting) {
                        if (span.kind != LanguageProtectedSpan.Kind.NUMBER || !edit.range.contains(span.range)) {
                            return LanguageEditOutcome.Refused(LanguageEditRefusal.IntersectsProtectedSpan(span))
                        }
                    }
                }
                LanguageTextEdit.Permission.RewritesNumberAndUnit -> {
                    if (!snapshot.keepsDigits(edit.range, edit.replacement)) {
                        return LanguageEditOutcome.Refused(LanguageEditRefusal.ChangesDigits)
                    }
                    for (span in intersecting) {
                        val okKind = span.kind == LanguageProtectedSpan.Kind.NUMBER ||
                            span.kind == LanguageProtectedSpan.Kind.MEASUREMENT
                        if (!okKind || !edit.range.contains(span.range)) {
                            return LanguageEditOutcome.Refused(LanguageEditRefusal.IntersectsProtectedSpan(span))
                        }
                    }
                }
                is LanguageTextEdit.Permission.ReplacesClockChunks -> {
                    if (!snapshot.isClockEdit(edit.range, perm.chunks, edit.replacement)) {
                        return LanguageEditOutcome.Refused(LanguageEditRefusal.NotAClockChunk)
                    }
                    for (span in intersecting) {
                        if (span.kind != LanguageProtectedSpan.Kind.NUMBER || span.range !in perm.chunks) {
                            return LanguageEditOutcome.Refused(LanguageEditRefusal.IntersectsProtectedSpan(span))
                        }
                    }
                    val numberRanges = intersecting
                        .filter { it.kind == LanguageProtectedSpan.Kind.NUMBER }
                        .map { it.range }
                        .toSet()
                    if (perm.chunks.any { it !in numberRanges }) {
                        return LanguageEditOutcome.Refused(LanguageEditRefusal.NotAClockChunk)
                    }
                }
            }
        }
        val out = StringBuilder(snapshot.utf16Length)
        var cursor = 0
        for (edit in ordered) {
            out.append(snapshot.text, cursor, edit.range.start)
            out.append(edit.replacement)
            cursor = edit.range.end
        }
        out.append(snapshot.text, cursor, snapshot.utf16Length)
        return LanguageEditOutcome.Applied(out.toString())
    }
}
