package com.envi.wispr.providers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product Outcome: when this fails, a cloud reply the provider cut off at its output cap or blocked for
 * safety is delivered as the user's whole dictation, a Gemini reasoning summary is pasted as their text, or a
 * dictated `</think>` deletes the words before it.
 */
class ProviderReplyCutoffTest {
    private val transcript = "please send the deck today"

    @Test fun `a reply the provider says it cut off or blocked is never delivered`() {
        listOf(
            Provider.CLAUDE to """{"stop_reason":"max_tokens","content":[{"type":"text","text":"Please send"}]}""",
            Provider.CLAUDE to """{"stop_reason":"refusal","content":[{"type":"text","text":"Please send the deck today."}]}""",
            Provider.GEMINI to """{"candidates":[{"finishReason":"MAX_TOKENS","content":{"parts":[{"text":"Please send"}]}}]}""",
            Provider.GEMINI to """{"candidates":[{"finishReason":"SAFETY","content":{"parts":[{"text":"Please send the deck today."}]}}]}""",
            Provider.GEMINI to """{"promptFeedback":{"blockReason":"SAFETY"},"candidates":[{"content":{"parts":[{"text":"Please send the deck today."}]}}]}""",
            Provider.OPENAI to """{"status":"incomplete","output":[{"type":"message","content":[{"type":"output_text","text":"Please send"}]}]}""",
        ).forEach { (provider, body) ->
            assertEquals(body, ProviderPolishResult.Failure(ProviderFailureKind.MALFORMED_RESPONSE), polish(provider, body))
        }
    }

    @Test fun `a reply that finished normally or names no stop reason is delivered`() {
        listOf(
            Provider.CLAUDE to """{"stop_reason":"end_turn","content":[{"type":"text","text":"Please send the deck today."}]}""",
            Provider.GEMINI to """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"Please send the deck today."}]}}]}""",
            Provider.OPENAI to """{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"Please send the deck today."}]}]}""",
            Provider.OPENAI to """{"output":[{"content":[{"type":"output_text","text":"Please send the deck today."}]}]}""",
        ).forEach { (provider, body) ->
            assertEquals(body, ProviderPolishResult.Success("Please send the deck today."), polish(provider, body))
        }
    }

    @Test fun `self-hosted cut-offs and incomplete turns are refused while normal or absent markers pass`() {
        fun chat(reason: String?) = root("""{"choices":[{"message":{"content":"x"}${reason?.let { ""","finish_reason":"$it"""" } ?: ""}}]}""")
        assertTrue(ProviderReplyFormat.OPENAI_CHAT.wasCutOffOrBlocked(chat("length")))
        assertTrue(ProviderReplyFormat.OPENAI_CHAT.wasCutOffOrBlocked(chat("content_filter")))
        assertTrue(ProviderReplyFormat.OPENAI_CHAT.wasCutOffOrBlocked(chat("tool_calls")))
        assertFalse(ProviderReplyFormat.OPENAI_CHAT.wasCutOffOrBlocked(chat("stop")))
        assertFalse(ProviderReplyFormat.OPENAI_CHAT.wasCutOffOrBlocked(chat(null)))
        assertTrue(ProviderReplyFormat.OLLAMA.wasCutOffOrBlocked(root("""{"message":{"content":"x"},"done_reason":"length"}""")))
        assertTrue(ProviderReplyFormat.OLLAMA.wasCutOffOrBlocked(root("""{"message":{"content":"x"},"done":false}""")))
        assertFalse(ProviderReplyFormat.OLLAMA.wasCutOffOrBlocked(root("""{"message":{"content":"x"},"done":true,"done_reason":"stop"}""")))
        assertFalse(ProviderReplyFormat.OLLAMA.wasCutOffOrBlocked(root("""{"message":{"content":"x"}}""")))
    }

    @Test fun `Gemini reasoning parts are skipped and every answer part is joined`() {
        val body = """{"candidates":[{"finishReason":"STOP","content":{"parts":[""" +
            """{"thought":true,"text":"The user wants the deck sent."},{"text":"Please send "},{"text":"the deck today."}]}}]}"""
        assertEquals(ProviderPolishResult.Success("Please send the deck today."), polish(Provider.GEMINI, body))
        val thoughtOnly = """{"candidates":[{"finishReason":"MAX_TOKENS","content":{"parts":[{"thought":true,"text":"Still thinking"}]}}]}"""
        assertNull(ProviderReplyFormat.GEMINI.replyText(root(thoughtOnly)))
    }

    @Test fun `Claude and OpenAI answers split across text blocks are joined`() {
        val claude = """{"content":[{"type":"thinking","thinking":"hidden"},{"type":"text","text":"Please send "},{"type":"text","text":"the deck today."}]}"""
        assertEquals(ProviderPolishResult.Success("Please send the deck today."), polish(Provider.CLAUDE, claude))
        val openAi = """{"output":[{"type":"reasoning"},{"type":"message","content":[""" +
            """{"type":"output_text","text":"Please send "},{"type":"output_text","text":"the deck today."}]}]}"""
        assertEquals(ProviderPolishResult.Success("Please send the deck today."), polish(Provider.OPENAI, openAi))
    }

    @Test fun `a dictated reasoning tag keeps the words before it`() {
        val dictated = "explain why the </think> tag leaks and the first half vanishes"
        val body = """{"output":[{"content":[{"type":"output_text","text":"Explain why the </think> tag leaks and the first half vanishes."}]}]}"""
        assertEquals(
            ProviderPolishResult.Success("Explain why the </think> tag leaks and the first half vanishes."),
            polish(Provider.OPENAI, body, dictated),
        )
    }

    @Test fun `removing a leading filler cannot erase a dictated thinking tag and its body`() {
        val dictated = "um <think>check the input</think> then show the final answer to the reader"
        val body = """{"output":[{"content":[{"type":"output_text","text":"<think>check the input</think> then show the final answer to the reader."}]}]}"""
        assertEquals(ProviderPolishResult.Failure(ProviderFailureKind.MALFORMED_RESPONSE), polish(Provider.OPENAI, body, dictated))
    }

    @Test fun `commentary, unclosed thinking, or reasoning hidden behind a mid-reply closer is refused`() {
        listOf(
            "Here is the polished transcript:\n</think>\nSure, here is a poem.",
            "The user wants it brief, so I will shorten it.</think>Please send the deck today.",
            "<think>ran out of room before closing",
        ).forEach { text ->
            val body = """{"output":[{"content":[{"type":"output_text","text":${ProviderJsonText.quote(text)}}]}]}"""
            assertEquals(text, ProviderPolishResult.Failure(ProviderFailureKind.MALFORMED_RESPONSE), polish(Provider.OPENAI, body))
        }
    }

    private fun polish(provider: Provider, body: String, prompt: String = transcript): ProviderPolishResult {
        val transport = object : ProviderTransport {
            override fun run(
                plan: RequestPlan,
                cancellation: ProviderCancellation,
                overallTimeoutMs: Int,
                connectTimeoutMs: Int,
                readTimeoutMs: Int,
            ): Transport = Transport.Response(200, body)
        }
        val client = ProviderPolishClient(logInfo = {}, logWarn = {}, retryDelaysMs = emptyList(), maxRetries = 0, transport = transport)
        return client.polish(ProviderPolishRequest(provider, "model-x", prompt, "test-key"))
    }

    private fun root(body: String): Any? = ProviderJson.parseOrNull(body)!!.root

    private object ProviderJsonText {
        fun quote(text: String): String = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
    }
}
