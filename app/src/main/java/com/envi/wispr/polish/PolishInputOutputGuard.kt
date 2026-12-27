package com.envi.wispr.polish

/**
 * One owner for the polish model's two text boundaries: what dictated text may say inside a prompt, and
 * what part of a model reply is the answer.
 *
 * **Prompt side.** S1-mini (llama.cpp tokenizes with special parsing on) and EG-1 Micro (MNN's tokenizer
 * scans the whole templated prompt for special tokens) turn a literal `<|im_end|>`, `<|im_start|>`,
 * `<think>` or `</think>` in the transcript into a real control token, so dictated text could close the
 * user turn and write the assistant's. S1-mini also reads its closed `[Styling: …]` / `[Structure: …]` /
 * `[Context: …]` control fields from line 1 only, so the same fields inside the transcript must not look
 * like the trained header. Both are broken with a zero-width space after the opening bracket, which no
 * tokenizer matches as the token, and [restore] removes it again from the model's answer.
 *
 * **Reply side.** A reasoning model may open its reply with one `<think>…</think>` block (or, when the chat
 * template opened it, with a bare `</think>`). Only that LEADING block is reasoning; a `</think>` anywhere
 * else is either the user's own dictated text or reasoning that leaked mid-reply, so it is never a place
 * to cut. Cutting at the last `</think>` silently deleted every dictated word before it.
 */
internal object PolishInputOutputGuard {
    private const val OPEN_THINK = "<think>"
    private const val CLOSE_THINK = "</think>"
    private const val MARK = "\u200B"

    private const val TOKEN_TAIL = "(?:\\||/?(?:think|tool_call|tool_response)>)"
    private const val S1_FIELD_TAIL = "(?:\\s*(?:styling|structure|context)\\s*:)"
    private val CONTROL_TOKEN = Regex("<(?=$TOKEN_TAIL)", RegexOption.IGNORE_CASE)
    private val S1_CONTROL_FIELD = Regex("\\[(?=$S1_FIELD_TAIL)", RegexOption.IGNORE_CASE)
    private val THINK_TAG = Regex("<(?=/?think>)", RegexOption.IGNORE_CASE)
    private val NEUTRALIZED = Regex("(?<=<)$MARK(?=$TOKEN_TAIL)|(?<=\\[)$MARK(?=$S1_FIELD_TAIL)", RegexOption.IGNORE_CASE)

    /** [text] with every chat control token broken so a tokenizer reads it as plain characters. */
    fun neutralizeTokens(text: String): String = CONTROL_TOKEN.replace(text, "<$MARK")

    /** [neutralizeTokens] plus S1-mini's control fields, so only the builder's own line 1 is a header. */
    fun neutralizeS1Transcript(text: String): String = S1_CONTROL_FIELD.replace(neutralizeTokens(text), "[$MARK")

    /** Undoes [neutralizeTokens] and [neutralizeS1Transcript]: the user's own characters come back exactly. */
    fun restore(text: String): String = NEUTRALIZED.replace(text, "")

    /**
     * [reply] without its one leading reasoning block, trimmed. An unclosed leading `<think>` is all reasoning
     * and yields "" (refused downstream). When [input] itself opens with a reasoning tag, the leading block is
     * only removed if [reply] carries an extra closing tag beyond [input]'s own, so a dictated leading tag is
     * never mistaken for reasoning.
     */
    fun stripLeadingThinking(reply: String, input: String = ""): String {
        val text = reply.trim()
        val dictated = input.trimStart()
        val hasExtraClose = countTag(restore(text), CLOSE_THINK) > countTag(input, CLOSE_THINK)
        return when {
            text.startsWith(OPEN_THINK, ignoreCase = true) -> {
                if (dictated.startsWith(OPEN_THINK, ignoreCase = true) && !hasExtraClose) return text
                val end = text.indexOf(CLOSE_THINK, OPEN_THINK.length, ignoreCase = true)
                if (end < 0) "" else text.substring(end + CLOSE_THINK.length).trim()
            }
            text.startsWith(CLOSE_THINK, ignoreCase = true) -> {
                if (dictated.startsWith(CLOSE_THINK, ignoreCase = true) && !hasExtraClose) return text
                text.substring(CLOSE_THINK.length).trim()
            }
            else -> text
        }
    }

    /**
     * True when [answer] gained or lost a reasoning tag relative to [input]: either reasoning leaked past the
     * leading block, or a dictated literal tag was dropped (for instance after a leading filler was removed).
     */
    fun hasChangedThinkingTags(input: String, answer: String): Boolean =
        countTag(answer, OPEN_THINK) != countTag(input, OPEN_THINK) ||
            countTag(answer, CLOSE_THINK) != countTag(input, CLOSE_THINK)

    /**
     * One local part's answer from the engine's raw [generated] text for [part]: the leading reasoning block
     * removed and the prompt-side marks restored, or "" when reasoning tags changed (refused as blank). An
     * `ERROR:` status passes through untouched.
     *
     * The reasoning tags the user dictated stay broken in the returned text so `PolishService`'s existing
     * `substringAfterLast("</think>")` line (refactored in parallel PR #713 into `classifyLocalGenerationOutput`)
     * cannot delete the words before them; the caller passes the joined take through [restore] once.
     */
    fun localAnswer(part: String, generated: String): String {
        val trimmed = generated.trim()
        if (trimmed.startsWith("ERROR:")) return trimmed
        val answer = restore(stripLeadingThinking(trimmed, part))
        if (hasChangedThinkingTags(part, answer)) return ""
        return THINK_TAG.replace(answer, "<$MARK")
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
}
