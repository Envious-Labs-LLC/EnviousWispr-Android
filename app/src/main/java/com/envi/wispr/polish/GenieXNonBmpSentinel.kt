package com.envi.wispr.polish

/**
 * Collision-free BMP Private Use Area (`U+E100..U+E18F`) sentinel codec for GenieX (#532 F-07).
 *
 * Isolates `S1GenieXRuntime.generate()` from `libnpu_jni.so`'s `GetStringUTFChars` / `NewStringUTF`
 * calls by:
 * 1. Replacing unpaired UTF-16 surrogates and embedded NUL (`\u0000`) with `U+FFFD` before JNI so
 *    ART's modified-UTF-8 encoder never emits raw CESU-8 surrogates or overlong `C0 80`.
 * 2. When any valid supplementary character (non-BMP) is present, atomically masking every
 *    grapheme cluster containing a supplementary code point or a literal `U+E100..U+E18F` char
 *    into a bijection-safe BMP sentinel (2 chars for slots `0..127`, 4 chars for slots `128..383`).
 *    Every wire code point is BMP (`U+E100..U+E18F`, disjoint from `StructuredTermRestorer`'s
 *    `U+E000..U+E002`), and zero bare `U+E100..U+E18F` chars appear on the wire when masking is
 *    active.
 * 3. Decoding past any single leading `<think>...</think>` (or bare leading `</think>`) reasoning
 *    block so sentinels echoed inside thinking blocks cannot satisfy preservation checks while
 *    literal dictated `</think>` in the user's words is never wiped, stripping any
 *    malformed/hallucinated sentinel bytes, and verifying multiset preservation for every masked
 *    user cluster so a dropped cluster fails open for that part alone even when whole-transcript
 *    `EmojiRestorer` limits reject restoration.
 */
internal object GenieXNonBmpSentinel {
    internal const val RESERVED_START: Char = '\uE100'
    internal const val RESERVED_END: Char = '\uE18F'
    internal const val LEAD: Char = '\uE100'
    internal const val EXTENDED: Char = '\uE101'
    internal const val BASE: Char = '\uE110'
    internal const val DIRECT_SLOTS: Int = 128
    internal const val EXTENDED_SLOTS: Int = 256
    internal const val MAX_TABLE_ENTRIES: Int = DIRECT_SLOTS + EXTENDED_SLOTS

    private const val EXTENDED_NIBBLE_END: Char = '\uE11F'
    private const val OPEN_THINK = "<think>"
    private const val CLOSE_THINK = "</think>"
    private val grapheme = Regex("\\X")

    internal enum class EntryKind(val wire: String) {
        LITERAL_PUA("literal_pua"),
        EMOJI("emoji"),
        NON_EMOJI_SUPPLEMENTARY("non_emoji_supplementary"),
    }

    internal data class Entry(val cluster: String, val kind: EntryKind)

    internal class Table internal constructor(
        private val entries: List<Entry>,
        internal val expectedUserCounts: IntArray,
        internal val userOpensWithThink: Boolean = false,
        internal val userOpensWithCloseThink: Boolean = false,
        internal val userCloseThinkCount: Int = 0,
    ) {
        val size: Int get() = entries.size
        fun isEmpty(): Boolean = entries.isEmpty()
        fun isNotEmpty(): Boolean = entries.isNotEmpty()
        operator fun get(index: Int): Entry = entries[index]

        internal companion object {
            val EMPTY = Table(emptyList(), IntArray(0))
        }
    }

    internal sealed interface MaskResult {
        data class Ready(val systemPrompt: String, val userPrompt: String, val table: Table) : MaskResult
        data object Overflow : MaskResult
    }

    internal sealed interface UnmaskResult {
        data class Accepted(val text: String, val strippedMalformed: Boolean = false) : UnmaskResult
        data class PreservationFailed(val droppedKind: EntryKind, val strippedMalformed: Boolean = false) : UnmaskResult
    }

    private data class Sanitized(val text: String, val hasNonBmp: Boolean)

    fun mask(systemPrompt: String, userPrompt: String): MaskResult {
        val sanitizedSystem = sanitizeUtf16(systemPrompt)
        val sanitizedUser = sanitizeUtf16(userPrompt)
        if (!sanitizedSystem.hasNonBmp && !sanitizedUser.hasNonBmp) {
            return MaskResult.Ready(sanitizedSystem.text, sanitizedUser.text, Table.EMPTY)
        }

        val indexByCluster = LinkedHashMap<String, Int>()
        val entries = mutableListOf<Entry>()
        val expectedUserCounts = IntArray(MAX_TABLE_ENTRIES)

        fun maskText(input: String, trackUser: Boolean): String? {
            val matcher = grapheme.toPattern().matcher(input)
            val out = StringBuilder(input.length)
            while (matcher.find()) {
                val cluster = matcher.group()
                val hasPua = containsReservedPua(cluster)
                val hasSurrogate = containsSurrogate(cluster)
                if (!hasPua && !hasSurrogate) {
                    out.append(cluster)
                    continue
                }
                val index = indexByCluster[cluster] ?: run {
                    if (entries.size >= MAX_TABLE_ENTRIES) return null
                    val next = entries.size
                    indexByCluster[cluster] = next
                    entries += Entry(cluster, classify(cluster, hasPua))
                    next
                }
                appendSentinel(out, index)
                if (trackUser) {
                    expectedUserCounts[index]++
                }
            }
            return out.toString()
        }

        val maskedSystem = maskText(sanitizedSystem.text, trackUser = false) ?: return MaskResult.Overflow
        val maskedUser = maskText(sanitizedUser.text, trackUser = true) ?: return MaskResult.Overflow
        val trimmedUser = sanitizedUser.text.trimStart()
        val table = Table(
            entries = entries,
            expectedUserCounts = expectedUserCounts.copyOf(entries.size),
            userOpensWithThink = trimmedUser.startsWith(OPEN_THINK, ignoreCase = true),
            userOpensWithCloseThink = trimmedUser.startsWith(CLOSE_THINK, ignoreCase = true),
            userCloseThinkCount = countTag(sanitizedUser.text, CLOSE_THINK),
        )
        return MaskResult.Ready(maskedSystem, maskedUser, table)
    }

    fun unmaskAndValidate(rawOutput: String, table: Table): UnmaskResult {
        if (table.isEmpty()) return UnmaskResult.Accepted(rawOutput)

        // Guard against <think> sentinel smuggling without wiping dictated text around literal `</think>`.
        val visible = stripLeadingThinkingBlock(rawOutput, table)
        val actualCounts = IntArray(table.size)
        val out = StringBuilder(visible.length)
        var strippedMalformed = false
        val len = visible.length
        var i = 0

        while (i < len) {
            val ch = visible[i]
            if (ch == LEAD) {
                if (i + 1 < len && visible[i + 1] in BASE..RESERVED_END) {
                    val idx = visible[i + 1].code - BASE.code
                    if (idx < table.size) {
                        out.append(table[idx].cluster)
                        actualCounts[idx]++
                    } else {
                        strippedMalformed = true
                    }
                    i += 2
                } else if (i + 1 < len && visible[i + 1] == EXTENDED) {
                    if (
                        i + 3 < len &&
                        visible[i + 2] in BASE..EXTENDED_NIBBLE_END &&
                        visible[i + 3] in BASE..EXTENDED_NIBBLE_END
                    ) {
                        val hi = visible[i + 2].code - BASE.code
                        val lo = visible[i + 3].code - BASE.code
                        val idx = DIRECT_SLOTS + (hi shl 4) + lo
                        if (idx < table.size) {
                            out.append(table[idx].cluster)
                            actualCounts[idx]++
                        } else {
                            strippedMalformed = true
                        }
                        i += 4
                    } else {
                        // Truncated extended sentinel (e.g., maxTokens cut mid-sentinel): drop lead,
                        // extended marker, and any immediately following nibble char (up to 4 total).
                        strippedMalformed = true
                        i += 2
                        var consumedNibbles = 0
                        while (i < len && consumedNibbles < 2 && visible[i] in BASE..EXTENDED_NIBBLE_END) {
                            i++
                            consumedNibbles++
                        }
                    }
                } else {
                    // Dangling LEAD before non-sentinel char or end of string: drop LEAD only.
                    strippedMalformed = true
                    i += 1
                }
            } else if (ch in EXTENDED..RESERVED_END) {
                // Stray/hallucinated non-lead PUA char.
                strippedMalformed = true
                i += 1
            } else {
                out.append(ch)
                i += 1
            }
        }

        for (idx in 0 until table.size) {
            if (actualCounts[idx] < table.expectedUserCounts[idx]) {
                return UnmaskResult.PreservationFailed(
                    droppedKind = table[idx].kind,
                    strippedMalformed = strippedMalformed,
                )
            }
        }

        return UnmaskResult.Accepted(out.toString(), strippedMalformed = strippedMalformed)
    }

    private fun stripLeadingThinkingBlock(rawOutput: String, table: Table): String {
        val trimmedStart = rawOutput.trimStart()
        val closeCount = countTag(trimmedStart, CLOSE_THINK)
        return when {
            trimmedStart.startsWith(OPEN_THINK, ignoreCase = true) -> {
                if (table.userOpensWithThink && closeCount == table.userCloseThinkCount) return rawOutput
                val end = trimmedStart.indexOf(CLOSE_THINK, OPEN_THINK.length, ignoreCase = true)
                if (end < 0) "" else trimmedStart.substring(end + CLOSE_THINK.length).trimStart()
            }
            trimmedStart.startsWith(CLOSE_THINK, ignoreCase = true) -> {
                if (table.userOpensWithCloseThink && closeCount == table.userCloseThinkCount) return rawOutput
                trimmedStart.substring(CLOSE_THINK.length).trimStart()
            }
            else -> rawOutput
        }
    }

    private fun countTag(text: String, tag: String): Int {
        var count = 0
        var from = 0
        while (true) {
            val found = text.indexOf(tag, from, ignoreCase = true)
            if (found < 0) return count
            count++
            from = found + tag.length
        }
    }

    private fun sanitizeUtf16(text: String): Sanitized {
        var hasNonBmp = false
        var sb: StringBuilder? = null
        val len = text.length
        var i = 0
        while (i < len) {
            val ch = text[i]
            when {
                ch == '\u0000' -> {
                    val builder = sb ?: StringBuilder(len).also { it.append(text, 0, i); sb = it }
                    builder.append('\uFFFD')
                    i += 1
                }
                ch.isHighSurrogate() -> {
                    if (i + 1 < len && text[i + 1].isLowSurrogate()) {
                        hasNonBmp = true
                        sb?.append(ch)?.append(text[i + 1])
                        i += 2
                    } else {
                        val builder = sb ?: StringBuilder(len).also { it.append(text, 0, i); sb = it }
                        builder.append('\uFFFD')
                        i += 1
                    }
                }
                ch.isLowSurrogate() -> {
                    val builder = sb ?: StringBuilder(len).also { it.append(text, 0, i); sb = it }
                    builder.append('\uFFFD')
                    i += 1
                }
                else -> {
                    sb?.append(ch)
                    i += 1
                }
            }
        }
        return Sanitized(sb?.toString() ?: text, hasNonBmp)
    }

    private fun containsReservedPua(cluster: String): Boolean =
        cluster.any { it in RESERVED_START..RESERVED_END }

    private fun containsSurrogate(cluster: String): Boolean =
        cluster.any(Char::isSurrogate)

    private fun classify(cluster: String, hasPua: Boolean): EntryKind = when {
        hasPua -> EntryKind.LITERAL_PUA
        isEmojiCluster(cluster) -> EntryKind.EMOJI
        else -> EntryKind.NON_EMOJI_SUPPLEMENTARY
    }

    /** Diagnostic kind label distinguishing emoji clusters from other supplementary text. */
    private fun isEmojiCluster(cluster: String): Boolean {
        if (cluster.isEmpty()) return false
        val cp = cluster.codePointAt(0)
        return cp in 0x1F000..0x1FAFF ||
            cp in 0x2600..0x27BF ||
            cp in 0x2B00..0x2BFF ||
            cp in 0x2190..0x21FF ||
            cp in 0x2300..0x23FF
    }

    private fun appendSentinel(out: StringBuilder, index: Int) {
        if (index < DIRECT_SLOTS) {
            out.append(LEAD)
            out.append((BASE.code + index).toChar())
        } else {
            val extended = index - DIRECT_SLOTS
            out.append(LEAD)
            out.append(EXTENDED)
            out.append((BASE.code + (extended ushr 4)).toChar())
            out.append((BASE.code + (extended and 0x0F)).toChar())
        }
    }
}
