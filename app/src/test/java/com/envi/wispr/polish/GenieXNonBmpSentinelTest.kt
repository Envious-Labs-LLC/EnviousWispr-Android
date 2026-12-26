package com.envi.wispr.polish

import com.envi.wispr.cleanup.EmojiRestorer
import com.envi.wispr.polish.GenieXNonBmpSentinel.EntryKind
import com.envi.wispr.polish.GenieXNonBmpSentinel.MaskResult
import com.envi.wispr.polish.GenieXNonBmpSentinel.UnmaskResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Full 20-case JVM verification matrix for [GenieXNonBmpSentinel] (#532 F-07). */
class GenieXNonBmpSentinelTest {

    private val systemPrompt = "Clean up dictation accurately."

    private fun requireReady(userPrompt: String, system: String = systemPrompt): MaskResult.Ready =
        GenieXNonBmpSentinel.mask(system, userPrompt) as MaskResult.Ready

    private fun sentinelFor(index: Int): String = buildString {
        if (index < GenieXNonBmpSentinel.DIRECT_SLOTS) {
            append(GenieXNonBmpSentinel.LEAD)
            append((GenieXNonBmpSentinel.BASE.code + index).toChar())
        } else {
            val ext = index - GenieXNonBmpSentinel.DIRECT_SLOTS
            append(GenieXNonBmpSentinel.LEAD)
            append(GenieXNonBmpSentinel.EXTENDED)
            append((GenieXNonBmpSentinel.BASE.code + (ext ushr 4)).toChar())
            append((GenieXNonBmpSentinel.BASE.code + (ext and 0x0F)).toChar())
        }
    }

    /** Case 1: Pure ASCII / BMP fast path has zero allocations and returns original string references. */
    @Test
    fun case01_pureBmpFastPathUsesEmptyTableAndSameReference() {
        val user = "Meet me at café 5pm"
        val ready = requireReady(user)

        assertTrue(ready.table.isEmpty())
        assertSame(systemPrompt, ready.systemPrompt)
        assertSame(user, ready.userPrompt)
        assertEquals(UnmaskResult.Accepted(user), GenieXNonBmpSentinel.unmaskAndValidate(user, ready.table))
    }

    /** Case 2: Pre-existing U+E100..U+E18F without non-BMP chars passes through untouched. */
    @Test
    fun case02_preExistingPuaWithoutNonBmpPassesThroughUntouched() {
        val user = "Icon \uE100 and \uE110 and \uE18F"
        val ready = requireReady(user)

        assertTrue(ready.table.isEmpty())
        assertSame(user, ready.userPrompt)
        val modelOut = "Icon \uE100 and \uE110 and \uE18F."
        assertEquals(
            UnmaskResult.Accepted(modelOut, strippedMalformed = false),
            GenieXNonBmpSentinel.unmaskAndValidate(modelOut, ready.table),
        )
    }

    /** Case 3: Pre-existing U+E100..U+E18F mixed with emoji encodes both into bijection-safe sentinels. */
    @Test
    fun case03_preExistingPuaMixedWithEmojiRoundTripsLosslessly() {
        val user = "Check \uE100 \uE110 \uE18F 👍"
        val ready = requireReady(user)

        assertEquals(4, ready.table.size)
        assertEquals(EntryKind.LITERAL_PUA, ready.table[0].kind)
        assertEquals(EntryKind.LITERAL_PUA, ready.table[1].kind)
        assertEquals(EntryKind.LITERAL_PUA, ready.table[2].kind)
        assertEquals(EntryKind.EMOJI, ready.table[3].kind)
        assertFalse(ready.userPrompt.any(Char::isSurrogate))
        // Every PUA occurrence on the wire is part of a well-formed 2-char sentinel (no bare literals).
        assertEquals(
            "Check ${sentinelFor(0)} ${sentinelFor(1)} ${sentinelFor(2)} ${sentinelFor(3)}",
            ready.userPrompt,
        )

        val unmasked = GenieXNonBmpSentinel.unmaskAndValidate(ready.userPrompt, ready.table)
        assertEquals(UnmaskResult.Accepted(user, strippedMalformed = false), unmasked)
    }

    /** Case 4: Pre-existing U+E100 dropped by model when mixed with emoji fails preservation. */
    @Test
    fun case04_droppedLiteralPuaFailsPreservation() {
        val user = "Keep \uE100 👍"
        val ready = requireReady(user)
        val modelOut = "Keep ${sentinelFor(1)}"

        val unmasked = GenieXNonBmpSentinel.unmaskAndValidate(modelOut, ready.table)
        assertEquals(UnmaskResult.PreservationFailed(EntryKind.LITERAL_PUA, strippedMalformed = false), unmasked)
    }

    /** Case 5: Pre-existing PUA + combining mark mixed with non-BMP is masked atomically. */
    @Test
    fun case05_puaWithCombiningMarkMixedWithNonBmpRoundTripsAtomically() {
        val user = "Mark \uE110\u0301 and 😀"
        val ready = requireReady(user)

        assertEquals(2, ready.table.size)
        assertEquals("\uE110\u0301", ready.table[0].cluster)
        assertEquals(EntryKind.LITERAL_PUA, ready.table[0].kind)
        assertEquals("😀", ready.table[1].cluster)
        assertEquals(EntryKind.EMOJI, ready.table[1].kind)

        val unmasked = GenieXNonBmpSentinel.unmaskAndValidate(ready.userPrompt, ready.table)
        assertEquals(UnmaskResult.Accepted(user), unmasked)
    }

    /** Case 6: Unpaired high surrogates (mid and trailing) are sanitized to U+FFFD before JNI. */
    @Test
    fun case06_unpairedHighSurrogatesSanitizedToReplacementChar() {
        val mid = requireReady("a\uD83Db")
        assertTrue(mid.table.isEmpty())
        assertEquals("a\uFFFDb", mid.userPrompt)

        val trailing = requireReady("a\uD83D")
        assertTrue(trailing.table.isEmpty())
        assertEquals("a\uFFFD", trailing.userPrompt)
    }

    /** Case 7: Unpaired low surrogate and reversed pair (low then high) are sanitized to U+FFFD. */
    @Test
    fun case07_unpairedLowAndReversedSurrogatesSanitizedToReplacementChar() {
        val low = requireReady("\uDC00z")
        assertTrue(low.table.isEmpty())
        assertEquals("\uFFFDz", low.userPrompt)

        val reversed = requireReady("\uDC00\uD83D")
        assertTrue(reversed.table.isEmpty())
        assertEquals("\uFFFD\uFFFD", reversed.userPrompt)
    }

    /** Case 8: Embedded NUL is sanitized to U+FFFD before JNI (prevents overlong C0 80). */
    @Test
    fun case08_embeddedNulSanitizedToReplacementChar() {
        val ready = requireReady("hi\u0000there")
        assertTrue(ready.table.isEmpty())
        assertEquals("hi\uFFFDthere", ready.userPrompt)
    }

    /** Case 9: Multi-codepoint ZWJ emojis become one atomic 2-char sentinel each. */
    @Test
    fun case09_multiCodepointZwjEmojisMaskedAtomically() {
        val user = "Love 👨‍👩‍👧‍👦 and 👩‍🔬 and 🏳️‍🌈"
        val ready = requireReady(user)

        assertEquals(3, ready.table.size)
        assertEquals("👨‍👩‍👧‍👦", ready.table[0].cluster)
        assertEquals("👩‍🔬", ready.table[1].cluster)
        assertEquals("🏳️‍🌈", ready.table[2].cluster)
        assertEquals(
            "Love ${sentinelFor(0)} and ${sentinelFor(1)} and ${sentinelFor(2)}",
            ready.userPrompt,
        )
        assertFalse(ready.userPrompt.any(Char::isSurrogate))

        assertEquals(
            UnmaskResult.Accepted(user),
            GenieXNonBmpSentinel.unmaskAndValidate(ready.userPrompt, ready.table),
        )
    }

    /** Case 10: Mixed BMP-lead ZWJ, skin-tone modifier, and regional indicator flag each become one sentinel. */
    @Test
    fun case10_mixedBmpZwjSkinToneAndFlagsPreservedVerbatim() {
        val user = "Fire ❤️‍🔥 great 👍🏽 USA 🇺🇸"
        val ready = requireReady(user)

        assertEquals(3, ready.table.size)
        assertEquals("❤️‍🔥", ready.table[0].cluster)
        assertEquals("👍🏽", ready.table[1].cluster)
        assertEquals("🇺🇸", ready.table[2].cluster)
        assertEquals(
            "Fire ${sentinelFor(0)} great ${sentinelFor(1)} USA ${sentinelFor(2)}",
            ready.userPrompt,
        )

        val unmasked = GenieXNonBmpSentinel.unmaskAndValidate(ready.userPrompt, ready.table)
        assertEquals(UnmaskResult.Accepted(user), unmasked)
    }

    /** Case 11: Dropped emoji sentinel still accepts so EmojiRestorer re-inserts the exact emoji. */
    @Test
    fun case11_droppedEmojiSentinelAcceptedForEmojiRestorerRecovery() {
        val user = "Sounds great 👍🏽"
        val ready = requireReady(user)
        val modelOut = "Sounds great."

        val unmasked = GenieXNonBmpSentinel.unmaskAndValidate(modelOut, ready.table) as UnmaskResult.Accepted
        assertEquals("Sounds great.", unmasked.text)
        assertFalse(unmasked.strippedMalformed)
        assertEquals("Sounds great 👍🏽.", EmojiRestorer.restore(user, unmasked.text))
    }

    /** Case 12: Non-BMP CJK Extension B character echoed by model round-trips cleanly. */
    @Test
    fun case12_nonBmpCjkExtensionBEchoedRoundTrips() {
        val user = "Check 𠮟 in text"
        val ready = requireReady(user)

        assertEquals(1, ready.table.size)
        assertEquals(EntryKind.NON_EMOJI_SUPPLEMENTARY, ready.table[0].kind)
        val modelOut = "Check ${sentinelFor(0)} in text."
        assertEquals(
            UnmaskResult.Accepted("Check 𠮟 in text."),
            GenieXNonBmpSentinel.unmaskAndValidate(modelOut, ready.table),
        )
    }

    /** Case 13: Non-BMP CJK Extension B dropped by model triggers PreservationFailed. */
    @Test
    fun case13_nonBmpCjkExtensionBDroppedFailsPreservation() {
        val user = "Check 𠮟 in text"
        val ready = requireReady(user)
        val modelOut = "Check in text."

        assertEquals(
            UnmaskResult.PreservationFailed(EntryKind.NON_EMOJI_SUPPLEMENTARY),
            GenieXNonBmpSentinel.unmaskAndValidate(modelOut, ready.table),
        )
    }

    /** Case 14: Multiset check catches partial drop of duplicate non-BMP CJK characters. */
    @Test
    fun case14_duplicateNonBmpCjkPartiallyDroppedFailsPreservation() {
        val user = "Both 𠮟 and 𠮟"
        val ready = requireReady(user)

        assertEquals(1, ready.table.size)
        assertEquals(2, ready.table.expectedUserCounts[0])
        val modelOut = "Both ${sentinelFor(0)}."
        assertEquals(
            UnmaskResult.PreservationFailed(EntryKind.NON_EMOJI_SUPPLEMENTARY),
            GenieXNonBmpSentinel.unmaskAndValidate(modelOut, ready.table),
        )
    }

    /** Case 15: Sentinel echoed only inside <think>...</think> does not satisfy preservation. */
    @Test
    fun case15_thinkBlockSentinelSmugglingRejected() {
        val user = "Check 𠮟 today"
        val ready = requireReady(user)
        val modelOut = "<think>${sentinelFor(0)}</think>Check today."

        assertEquals(
            UnmaskResult.PreservationFailed(EntryKind.NON_EMOJI_SUPPLEMENTARY),
            GenieXNonBmpSentinel.unmaskAndValidate(modelOut, ready.table),
        )

        // When echoed in the visible tail as well, only the visible tail is returned with zero PUA leakage.
        val validOut = "<think>${sentinelFor(0)}</think>Check ${sentinelFor(0)} today."
        assertEquals(
            UnmaskResult.Accepted("Check 𠮟 today."),
            GenieXNonBmpSentinel.unmaskAndValidate(validOut, ready.table),
        )
    }

    /** Case 16: Hallucinated, out-of-range, dangling, and truncated sentinels are stripped cleanly. */
    @Test
    fun case16_malformedAndTruncatedSentinelsStrippedWithoutLeakingPua() {
        val user = "Hi 😀"
        val ready = requireReady(user)
        val modelOut = "Hi ${sentinelFor(0)}\uE100 \uE100a \uE100\uE18F \uE100\uE101\uE110 \uE115"

        val unmasked = GenieXNonBmpSentinel.unmaskAndValidate(modelOut, ready.table) as UnmaskResult.Accepted
        assertEquals("Hi 😀 a   ", unmasked.text)
        assertTrue(unmasked.strippedMalformed)
        assertFalse(unmasked.text.any { it in GenieXNonBmpSentinel.RESERVED_START..GenieXNonBmpSentinel.RESERVED_END })
    }

    /** Case 17: Extended index slots 128..383 encode as 4-char sentinels and round-trip losslessly. */
    @Test
    fun case17_extendedSlotsEncodeAsFourCharSentinelsAndRoundTrip() {
        val chars = (0 until 150).map { String(Character.toChars(0x20000 + it)) }
        val user = chars.joinToString(" ")
        val ready = requireReady(user)

        assertEquals(150, ready.table.size)
        val expectedMasked = (0 until 150).joinToString(" ") { sentinelFor(it) }
        assertEquals(expectedMasked, ready.userPrompt)
        assertEquals(2, sentinelFor(127).length)
        assertEquals(4, sentinelFor(128).length)
        assertEquals(4, sentinelFor(149).length)
        assertFalse(ready.userPrompt.any(Char::isSurrogate))

        assertEquals(
            UnmaskResult.Accepted(user),
            GenieXNonBmpSentinel.unmaskAndValidate(ready.userPrompt, ready.table),
        )
    }

    /** Case 18: Exceeding 384 distinct non-BMP/PUA clusters returns Overflow without calling JNI. */
    @Test
    fun case18_tableOverflowBeyond384DistinctClustersReturnsOverflow() {
        val exactMax = (0 until GenieXNonBmpSentinel.MAX_TABLE_ENTRIES)
            .joinToString("") { String(Character.toChars(0x20000 + it)) }
        val exactReady = GenieXNonBmpSentinel.mask(systemPrompt, exactMax)
        assertTrue(exactReady is MaskResult.Ready)
        assertEquals(
            UnmaskResult.Accepted(exactMax),
            GenieXNonBmpSentinel.unmaskAndValidate((exactReady as MaskResult.Ready).userPrompt, exactReady.table),
        )

        val overflowInput = (0..GenieXNonBmpSentinel.MAX_TABLE_ENTRIES)
            .joinToString("") { String(Character.toChars(0x20000 + it)) }
        assertEquals(MaskResult.Overflow, GenieXNonBmpSentinel.mask(systemPrompt, overflowInput))
    }

    /** Case 19: More than EmojiRestorer.MAX_EMOJI_CLUSTERS (64) promotes emojis to strict preservation. */
    @Test
    fun case19_moreThanMaxEmojiClustersPromotesStrictPreservation() {
        val user = "😀".repeat(EmojiRestorer.MAX_EMOJI_CLUSTERS + 1)
        val ready = requireReady(user)

        assertTrue(ready.table.strictEmojiPreservation)
        val droppedOne = sentinelFor(0).repeat(EmojiRestorer.MAX_EMOJI_CLUSTERS)
        assertEquals(
            UnmaskResult.PreservationFailed(EntryKind.EMOJI),
            GenieXNonBmpSentinel.unmaskAndValidate(droppedOne, ready.table),
        )

        // Exact 64 clusters remains within EmojiRestorer's admission limit (not promoted to strict).
        val withinLimit = "😀".repeat(EmojiRestorer.MAX_EMOJI_CLUSTERS)
        val withinReady = requireReady(withinLimit)
        assertFalse(withinReady.table.strictEmojiPreservation)
        assertEquals(
            UnmaskResult.Accepted("😀".repeat(EmojiRestorer.MAX_EMOJI_CLUSTERS - 1)),
            GenieXNonBmpSentinel.unmaskAndValidate(
                sentinelFor(0).repeat(EmojiRestorer.MAX_EMOJI_CLUSTERS - 1),
                withinReady.table,
            ),
        )
    }

    /** Case 20: Returning "" from S1GenieXRuntime.generate routes to Answer.Refused, not LOCAL_TIMEOUT. */
    @Test
    fun case20_emptyStringFailOpenProducesRefusedNotTimeoutOrFailure() {
        val part = "Check 𠮟 in the document today."
        val end = GenerationEnd(stopReason = "eos", generatedTokens = 8, promptTokens = 32, cap = 64)

        val judged = PolishParts.judge(part, "", end)
        assertEquals(PolishParts.Answer.Refused("blank output"), judged)

        // Multi-part polish keeps the refused part's original text and continues polishing later parts
        // with timedOut = false (so PolishService neither kills :polish nor records a GPU failure).
        val parts = listOf(
            PolishParts.Part(part, " "),
            PolishParts.Part("Please send the follow up summary before noon.", ""),
        )
        var now = 0L
        val result = PolishParts.polish(
            parts = parts,
            budgetMs = 5_000L,
            nowMs = { now },
            stop = { false },
            progress = {},
        ) { currentPart, _ ->
            now += 100L
            if (currentPart == part) {
                PolishParts.judge(currentPart, "", end)
            } else {
                PolishParts.judge(currentPart, "Please send the follow-up summary before noon.", end)
            }
        }

        assertEquals(
            PolishParts.Result.Text(
                text = "$part Please send the follow-up summary before noon.",
                accepted = 1,
                timedOut = false,
            ),
            result,
        )
    }
}
