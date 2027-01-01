package com.envi.wispr.polish

import android.content.ContextWrapper
import com.envi.wispr.polish.GenieXNonBmpSentinel.EntryKind
import com.envi.wispr.polish.GenieXNonBmpSentinel.MaskResult
import com.envi.wispr.polish.GenieXNonBmpSentinel.UnmaskResult
import com.geniex.sdk.bean.ChatMessage
import com.geniex.sdk.bean.GenerationConfig
import com.geniex.sdk.bean.LlmApplyChatTemplateOutput
import com.geniex.sdk.bean.LlmStreamResult
import com.geniex.sdk.bean.ProfilingData
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome (#532 F-07): when this fails, GenieX crashes or aborts `:polish` on non-BMP,
 * PUA, unpaired surrogate, or NUL text, silently drops dictated emoji or words around literal
 * `</think>`, or bypasses fail-open refusal during [S1GenieXRuntime.generate].
 */
class GenieXNonBmpSentinelTest {

    private val systemPrompt = "Clean up dictation accurately."

    private fun requireReady(userPrompt: String, system: String = systemPrompt): MaskResult.Ready =
        GenieXNonBmpSentinel.mask(system, userPrompt) as MaskResult.Ready

    private class ScriptedGenieXSession(
        private val tokensToEmit: (Array<ChatMessage>) -> List<String>,
        private val stopReason: String = "eos",
    ) : S1GenieXRuntime.LlmSession {
        var applyCalls = 0
        var streamCalls = 0
        val capturedMessages = mutableListOf<List<Pair<String, String>>>()

        override suspend fun reset(): Int = 0

        override suspend fun applyChatTemplate(
            messages: Array<ChatMessage>,
            tools: String?,
            enableThinking: Boolean,
            addGenerationPrompt: Boolean,
        ): Result<LlmApplyChatTemplateOutput> {
            applyCalls++
            capturedMessages += messages.map { it.role to it.content }
            val userContent = messages.last().content
            return Result.success(LlmApplyChatTemplateOutput(userContent))
        }

        override fun generateStreamFlow(prompt: String, config: GenerationConfig): Flow<LlmStreamResult> {
            streamCalls++
            val lastMsgs = capturedMessages.last().map { (r, c) -> ChatMessage(r, c) }.toTypedArray()
            val emitted = tokensToEmit(lastMsgs)
            return flow {
                emitted.forEach { emit(LlmStreamResult.Token(it)) }
                emit(
                    LlmStreamResult.Completed(
                        ProfilingData(
                            ttftMs = 1.0,
                            promptTimeMs = 1.0,
                            decodeTimeMs = 1.0,
                            promptTokens = 16L,
                            generatedTokens = emitted.size.toLong().coerceAtLeast(1L),
                            prefillSpeed = 100.0,
                            decodingSpeed = 50.0,
                            draftNTotal = 0L,
                            draftNAccepted = 0L,
                            stopReason = stopReason,
                        ),
                    ),
                )
            }
        }

        override fun close() = Unit
    }

    private fun newTestRuntime(session: S1GenieXRuntime.LlmSession): S1GenieXRuntime =
        S1GenieXRuntime(
            context = ContextWrapper(null),
            initializeSdkAction = {},
            createSession = { _, _ -> session },
        ).apply {
            load(S1ModelSelection(java.io.File("s1-test.gguf"), "test", com.envi.wispr.models.ModelManifest.s1), listOf("gpu"))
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
            "Check \uE100\uE110 \uE100\uE111 \uE100\uE112 \uE100\uE113",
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
        val modelOut = "Keep \uE100\uE111"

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
            "Love \uE100\uE110 and \uE100\uE111 and \uE100\uE112",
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
            "Fire \uE100\uE110 great \uE100\uE111 USA \uE100\uE112",
            ready.userPrompt,
        )

        val unmasked = GenieXNonBmpSentinel.unmaskAndValidate(ready.userPrompt, ready.table)
        assertEquals(UnmaskResult.Accepted(user), unmasked)
    }

    /** Case 11: Dropped emoji sentinel fails preservation so the part falls back without losing skin tone or emoji. */
    @Test
    fun case11_droppedEmojiSentinelFailsPreservation() {
        val user = "Sounds great 👍🏽"
        val ready = requireReady(user)
        val modelOut = "Sounds great."

        assertEquals(
            UnmaskResult.PreservationFailed(EntryKind.EMOJI, strippedMalformed = false),
            GenieXNonBmpSentinel.unmaskAndValidate(modelOut, ready.table),
        )
    }

    /** Case 12: Non-BMP CJK Extension B character echoed by model round-trips cleanly. */
    @Test
    fun case12_nonBmpCjkExtensionBEchoedRoundTrips() {
        val user = "Check 𠮟 in text"
        val ready = requireReady(user)

        assertEquals(1, ready.table.size)
        assertEquals(EntryKind.NON_EMOJI_SUPPLEMENTARY, ready.table[0].kind)
        val modelOut = "Check \uE100\uE110 in text."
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
        val modelOut = "Both \uE100\uE110."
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
        val modelOut = "<think>\uE100\uE110</think>Check today."

        assertEquals(
            UnmaskResult.PreservationFailed(EntryKind.NON_EMOJI_SUPPLEMENTARY),
            GenieXNonBmpSentinel.unmaskAndValidate(modelOut, ready.table),
        )

        // When echoed in the visible tail as well, only the visible tail is returned with zero PUA leakage.
        val validOut = "<think>\uE100\uE110</think>Check \uE100\uE110 today."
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
        val modelOut = "Hi \uE100\uE110\uE100 \uE100a \uE100\uE18F \uE100\uE101\uE110 \uE115"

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
        val tokens = ready.userPrompt.split(' ')
        assertEquals(150, tokens.size)
        assertEquals(150, tokens.toSet().size)
        assertTrue(tokens.take(128).all { it.length == 2 && it[0] == '\uE100' && it[1] in '\uE110'..'\uE18F' })
        assertTrue(
            tokens.drop(128).all {
                it.length == 4 &&
                    it[0] == '\uE100' &&
                    it[1] == '\uE101' &&
                    it[2] in '\uE110'..'\uE11F' &&
                    it[3] in '\uE110'..'\uE11F'
            },
        )
        assertEquals("\uE100\uE110", tokens[0])
        assertEquals("\uE100\uE111", tokens[1])
        assertEquals("\uE100\uE18F", tokens[127])
        assertEquals("\uE100\uE101\uE110\uE110", tokens[128])
        assertEquals("\uE100\uE101\uE111\uE115", tokens[149])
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

    /** Case 19: Every masked emoji occurrence must survive regardless of count or transcript length. */
    @Test
    fun case19_partialEmojiDropFailsPreservationRegardlessOfCountOrLength() {
        val repeated = "😀".repeat(65)
        val repeatedReady = requireReady(repeated)
        assertEquals(
            UnmaskResult.PreservationFailed(EntryKind.EMOJI),
            GenieXNonBmpSentinel.unmaskAndValidate("\uE100\uE110".repeat(64), repeatedReady.table),
        )

        // Even a single omitted emoji in a long (>200-word) dictation is refused rather than silently
        // dropped when EmojiRestorer declines whole-transcript restoration.
        val longPrefix = (1..230).joinToString(" ") { "word$it" }
        val longDictation = "$longPrefix Thanks for getting that done 👍"
        val longReady = requireReady(longDictation)
        assertEquals(
            UnmaskResult.PreservationFailed(EntryKind.EMOJI),
            GenieXNonBmpSentinel.unmaskAndValidate("$longPrefix Thanks for getting that done.", longReady.table),
        )
    }

    /** Case 20: Literal </think> in dictated text is preserved while only a leading reasoning block is stripped. */
    @Test
    fun case20_literalClosingThinkTagInDictatedTextIsPreservedAndUnclosedThinkFails() {
        val midClose = "Before </think> after 😀"
        val midReady = requireReady(midClose)
        assertEquals(
            UnmaskResult.Accepted(midClose),
            GenieXNonBmpSentinel.unmaskAndValidate(midReady.userPrompt, midReady.table),
        )

        val emojiBeforeClose = "😀 before </think> after"
        val emojiBeforeReady = requireReady(emojiBeforeClose)
        assertEquals(
            UnmaskResult.Accepted(emojiBeforeClose),
            GenieXNonBmpSentinel.unmaskAndValidate(emojiBeforeReady.userPrompt, emojiBeforeReady.table),
        )

        assertEquals(
            UnmaskResult.Accepted("Before </think> after 😀"),
            GenieXNonBmpSentinel.unmaskAndValidate(
                "<think>reasoning \uE100\uE110</think>\nBefore </think> after \uE100\uE110",
                midReady.table,
            ),
        )

        assertEquals(
            UnmaskResult.Accepted("Before </think> after 😀"),
            GenieXNonBmpSentinel.unmaskAndValidate(
                "</think>\nBefore </think> after \uE100\uE110",
                midReady.table,
            ),
        )

        assertEquals(
            UnmaskResult.PreservationFailed(EntryKind.EMOJI),
            GenieXNonBmpSentinel.unmaskAndValidate("<think>unclosed reasoning \uE100\uE110", midReady.table),
        )

        val userOpensThink = "<think> is the tag I meant </think> 😀"
        val opensThinkReady = requireReady(userOpensThink)
        assertEquals(
            UnmaskResult.Accepted(userOpensThink),
            GenieXNonBmpSentinel.unmaskAndValidate(opensThinkReady.userPrompt, opensThinkReady.table),
        )
        assertEquals(
            UnmaskResult.Accepted(userOpensThink),
            GenieXNonBmpSentinel.unmaskAndValidate(
                "<think>plan</think>\n${opensThinkReady.userPrompt}",
                opensThinkReady.table,
            ),
        )
    }

    /** Case 21: Non-BMP, PUA, unpaired surrogates, and NUL in systemPrompt sanitize safely without requiring echo. */
    @Test
    fun case21_nonConstantSystemPromptWithNonBmpAndPuaMasksSafelyWithoutAddingUserExpectations() {
        val customSystem = "Keep 😀 and \uE100\uD83D\u0000 intact."
        val user = "Hello 🚀"
        val ready = requireReady(userPrompt = user, system = customSystem)

        assertFalse(ready.systemPrompt.any(Char::isSurrogate))
        assertFalse('\u0000' in ready.systemPrompt)
        assertEquals("Keep \uE100\uE110 and \uE100\uE111\uFFFD\uFFFD intact.", ready.systemPrompt)
        assertEquals("Hello \uE100\uE112", ready.userPrompt)
        assertEquals(listOf(0, 0, 1), ready.table.expectedUserCounts.toList())

        assertEquals(
            UnmaskResult.Accepted("Hello 🚀"),
            GenieXNonBmpSentinel.unmaskAndValidate("Hello \uE100\uE112", ready.table),
        )
        assertEquals(
            UnmaskResult.PreservationFailed(EntryKind.EMOJI),
            GenieXNonBmpSentinel.unmaskAndValidate("Hello", ready.table),
        )
    }

    /** Case 22: Real S1GenieXRuntime.generate() masks before ChatMessage and unmasks split streamed sentinels. */
    @Test
    fun case22_runtimeGenerateMasksBeforeChatTemplateAndUnmasksSplitStreamedSentinels() {
        val session = ScriptedGenieXSession(
            tokensToEmit = {
                listOf(
                    "<think>plan \uE100\uE111</think>\n",
                    "Before </think> after ",
                    "\uE100",
                    "\uE111",
                    "!",
                )
            },
        )
        val runtime = newTestRuntime(session)
        val generated = runtime.generate(
            systemPrompt = "Keep 😀 intact.",
            userPrompt = "Before </think> after 🚀",
            maxTokens = 64,
            timeoutMs = 5_000L,
        )

        assertEquals(1, session.applyCalls)
        assertEquals(1, session.streamCalls)
        val wireMessages = session.capturedMessages.single()
        assertEquals("system" to "Keep \uE100\uE110 intact.", wireMessages[0])
        assertEquals("user" to "Before </think> after \uE100\uE111", wireMessages[1])
        assertTrue(wireMessages.none { (_, content) -> content.any(Char::isSurrogate) })
        assertEquals("Before </think> after 🚀!", generated)
        assertEquals("eos", runtime.lastGeneration?.stopReason)
        assertEquals(
            PolishParts.Answer.Accepted("Before </think> after 🚀!"),
            PolishParts.judge("Before </think> after 🚀", generated!!, runtime.lastGeneration),
        )
    }

    /** Case 23: Dropped or think-smuggled sentinel in S1GenieXRuntime.generate() fails open to "" -> Answer.Refused. */
    @Test
    fun case23_runtimeGenerateFailsOpenToRefusedWhenNativeDropsOrSmugglesSentinel() {
        val part = "Check 𠮟 in the document today."
        val session = ScriptedGenieXSession(
            tokensToEmit = { listOf("<think>\uE100\uE110</think>Check in the document today.") },
        )
        val runtime = newTestRuntime(session)

        val generated = runtime.generate(
            systemPrompt = systemPrompt,
            userPrompt = part,
            maxTokens = 64,
            timeoutMs = 5_000L,
        )
        assertEquals("", generated)
        val judged = PolishParts.judge(part, generated!!, runtime.lastGeneration)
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
        ) { currentPart, remainingMs ->
            now += 100L
            if (currentPart == part) {
                PolishParts.judge(currentPart, runtime.generate(systemPrompt, currentPart, 64, remainingMs)!!, runtime.lastGeneration)
            } else {
                PolishParts.judge(
                    currentPart,
                    "Please send the follow-up summary before noon.",
                    GenerationEnd(stopReason = "eos", generatedTokens = 8, promptTokens = 32, cap = 64),
                )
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

    /** Case 24: Overflow inside S1GenieXRuntime.generate() fails open before invoking native template/stream. */
    @Test
    fun case24_runtimeGenerateOverflowFailsOpenBeforeCallingNativeSession() {
        val session = ScriptedGenieXSession(tokensToEmit = { error("overflow must not invoke native session") })
        val runtime = newTestRuntime(session)
        val overflowInput = (0..GenieXNonBmpSentinel.MAX_TABLE_ENTRIES)
            .joinToString("") { String(Character.toChars(0x20000 + it)) }

        val generated = runtime.generate(
            systemPrompt = systemPrompt,
            userPrompt = overflowInput,
            maxTokens = 64,
            timeoutMs = 5_000L,
        )

        assertEquals("", generated)
        assertEquals(0, session.applyCalls)
        assertEquals(0, session.streamCalls)
    }
}
