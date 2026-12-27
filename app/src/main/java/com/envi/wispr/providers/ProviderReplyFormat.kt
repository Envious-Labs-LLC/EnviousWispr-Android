package com.envi.wispr.providers

import com.envi.wispr.polish.PolishInputOutputGuard

/**
 * Where each provider puts its answer, and how it says it finished (#189). One owner for both readings, shared
 * by the polish request and the discovery probe; every member is a decision, so a new format must declare
 * its own. The parsed `root` comes from [ProviderJson.parseOrNull].
 */
internal enum class ProviderReplyFormat {
    OPENAI_RESPONSES,
    OPENAI_CHAT,
    GEMINI,
    CLAUDE,
    OLLAMA,
    /** The key check: the body is judged by the adapter's list-envelope check, never parsed for text. */
    NONE,
    ;

    /**
     * The reply text a parsed body carries, trimmed, or null when it carries none.
     *
     * ONE owner for "where does this provider put its answer", used by `ProviderPolishClient.parseResponse` and by the model
     * probe (#104 review round 1). The probe used to look for a `"text"` label in the raw body, which is a
     * second reading of the same envelope and disagreed with this one in both directions: a multipart reply
     * whose FIRST part is empty reads as no answer, and a whitespace-only answer reads as an answer even
     * though polish rejects it. A model must not be offered or hidden on a judgement the polish path does
     * not share.
     *
     * The judgement that stays HERE and out of the probe is [ProviderPolishPrompt.isTranscriptOnly]: it
     * asks whether a polish reply is the transcript rather than commentary about it, and the probe sends
     * the word "Hi" rather than a transcript, so applying it would refuse working models.
     *
     * A reply split across several text parts is joined; a Gemini part marked `"thought": true` is the
     * model's reasoning and never part of the answer. Only a LEADING reasoning block is removed
     * ([PolishInputOutputGuard.stripLeadingThinking]); [input] is the transcript the polish request sent, so a
     * dictation that itself opens with a reasoning tag keeps it.
     */
    fun replyText(root: Any?, input: String = ""): String? = when (this) {
        OPENAI_RESPONSES -> root.messageTextAt("output")
        OPENAI_CHAT -> root.stringAt("choices", 0, "message", "content")
        GEMINI -> root.joinedTextAt("candidates", 0, "content", "parts")
        CLAUDE -> root.joinedTextAt("content")
        OLLAMA -> root.stringAt("message", "content") ?: root.stringAt("response")
        NONE -> null
    }?.let { PolishInputOutputGuard.stripLeadingThinking(it, input) }

    /**
     * Did the provider SAY it stopped the reply early: an output cap, a safety or recitation block, a refusal?
     * A cut-off reply is part of the user's text, so polish must never deliver it in place of the whole.
     *
     * Shares [stopMarker] and [endedOfItsOwnAccord] so both readings stay on one definition of normal
     * completion, with the opposite default when the marker is ABSENT: minimal and self-hosted payloads omit
     * the field, so only an explicit non-normal marker (or Gemini `promptFeedback.blockReason`, or Ollama
     * `done == false`) refuses.
     */
    fun wasCutOffOrBlocked(root: Any?): Boolean {
        if (this == GEMINI && root.stringAt("promptFeedback", "blockReason").let { it != null && it != "BLOCK_REASON_UNSPECIFIED" }) {
            return true
        }
        if (this == OLLAMA && root.valueAt("done") == false) return true
        return stopMarker(root) != null && !endedOfItsOwnAccord(root)
    }

    /**
     * Did the model finish because it had finished, rather than because something stopped it?
     *
     * **Asked in the positive on purpose.** Listing the ways a reply can be cut short — an output cap, a
     * safety block, a recitation block, a language refusal, a tool-call fault — is a list that needs
     * extending whenever a provider adds a reason, and every missing entry silently condemns a working
     * model. Normal completion is ONE value per provider and providers do not add new ways to succeed.
     *
     * An absent, misspelt or unexpected marker therefore reads as "not proved", which is the safe answer
     * in both directions: the model stays on screen and is never chosen for the user.
     *
     * Exhaustive with no `else`, so a new response format must declare its own value.
     * `NONE` is the key check and never asks for text at all.
     */
    fun endedOfItsOwnAccord(root: Any?): Boolean = when (this) {
        // Measured 2026-09-02: gpt-4.1-mini answers `completed` with text at the probe's 16-token cap,
        // while gpt-5-mini and gpt-5-nano answer `incomplete` / `max_output_tokens` with none.
        OPENAI_RESPONSES -> stopMarker(root) == "completed"
        OPENAI_CHAT -> stopMarker(root) == "stop"
        GEMINI -> stopMarker(root) == "STOP"
        // Anthropic ends a normal turn with `end_turn`, or with `stop_sequence` when one was matched. We
        // send no stop sequences, so only the first is reachable today; both are the model finishing.
        // Documented rather than measured: reaching it needs a Claude model that writes nothing at all,
        // and both models the founder's key reaches answered within the cap on 2026-09-02.
        CLAUDE -> stopMarker(root) in CLAUDE_NORMAL_STOPS
        OLLAMA -> stopMarker(root) == "stop"
        NONE -> false
    }

    private fun stopMarker(root: Any?): String? = when (this) {
        OPENAI_RESPONSES -> root.stringAt("status")
        OPENAI_CHAT -> root.stringAt("choices", 0, "finish_reason")
        GEMINI -> root.stringAt("candidates", 0, "finishReason")
        CLAUDE -> root.stringAt("stop_reason")
        OLLAMA -> root.stringAt("done_reason")
        NONE -> null
    }
}

private val CLAUDE_NORMAL_STOPS = setOf("end_turn", "stop_sequence")

private fun Any?.valueAt(vararg path: Any): Any? {
    var value: Any? = this
    for (part in path) {
        value = when (part) {
            is String -> (value as? Map<*, *>)?.get(part)
            is Int -> (value as? List<*>)?.getOrNull(part)
            else -> null
        }
        if (value == null) return null
    }
    return value
}

private fun Any?.stringAt(vararg path: Any): String? = valueAt(*path) as? String

/**
 * Every answer text part under [path], joined, or null when none carries text. A part marked
 * `"thought": true` (Gemini's reasoning summary) and a typed block other than text (Claude's `thinking`,
 * a tool call, an OpenAI `refusal`) are not the answer.
 */
private fun Any?.joinedTextAt(vararg path: Any): String? =
    (valueAt(*path) as? List<*>)
        ?.filterIsInstance<Map<*, *>>()
        ?.joinedText()

private fun List<Map<*, *>>.joinedText(): String? =
    filter { part -> part["thought"] != true && (part["type"] as? String).let { it == null || it in TEXT_PART_TYPES } }
        .mapNotNull { it["text"] as? String }
        .filter { it.isNotEmpty() }
        .takeIf { it.isNotEmpty() }
        ?.joinToString("")

private val TEXT_PART_TYPES = setOf("text", "output_text")

/**
 * OpenAI's Responses API `output` array holds typed items — `message`, `reasoning`, tool and
 * function calls among them — and a reasoning model can place a `reasoning` item before the
 * assistant's own `message` item. Reading a fixed index (`output[0]`) breaks the moment that
 * happens, silently, as `MALFORMED_RESPONSE`. This instead finds the first item whose `type` is
 * either absent (accepted for backward compatibility with a minimal payload shape) or exactly
 * `"message"`, skipping any other typed item ahead of it — matching OpenAI's own migration
 * guidance to iterate items by type rather than assume position (found and fixed in code review
 * on issue #62, 2026-09-01; full parser gap tracked separately as #65 for the remaining formats
 * this file does not touch here). The text parts of every such message item are joined.
 */
private fun Any?.messageTextAt(vararg path: Any): String? =
    (valueAt(*path) as? List<*>)
        ?.filterIsInstance<Map<*, *>>()
        ?.filter { item -> (item["type"] as? String)?.let { it == "message" } ?: true }
        ?.flatMap { item -> (item["content"] as? List<*>)?.filterIsInstance<Map<*, *>>().orEmpty() }
        ?.joinedText()
