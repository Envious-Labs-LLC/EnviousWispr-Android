package com.envi.wispr.dictionary

/**
 * #574 B6-R9: the EG-1 Micro later-use checker prompt. The macOS HelperWordCheck form with A and B trimmed around the
 * changed spot (the common prefix and suffix of A and B): 6 words each side, narrowed one word at a time until the text
 * after the system turn is at most [MAX_REST_TOKENS] tokens by the shipped tokenizer. A pair that does not fit at one word
 * each side gets no prompt (the check abstains). The checker add-on was trained and qualified on exactly this form
 * (run `20261201-003000-android-574-b6-micro-checker-placement-944a`, `window/make_window_cap.py`).
 */
internal object MicroCheckPrompt {
    const val SYSTEM = "[Task: check] A word from the user's dictionary may have been misheard in a dictated sentence. " +
        "A is the sentence as transcribed. B writes the dictionary word at one spot. Answer B only if the speaker meant " +
        "the dictionary word there; otherwise answer A. Answer with one letter."
    const val HEAD = "<|im_start|>system\n$SYSTEM<|im_end|>\n"
    const val MAX_REST_TOKENS = 49
    private const val MAX_WORDS = 6

    /** The prompt to score, or null when no trim fits. [restTokens] counts the tokens after [HEAD] (native tokenizer). */
    fun build(word: String, original: String, rewritten: String, restTokens: (String) -> Int): String? {
        for (words in MAX_WORDS downTo 1) {
            val (a, b) = trimmed(original, rewritten, words)
            val prompt = full(word, a, b)
            val count = restTokens(prompt)
            if (count in 1..MAX_REST_TOKENS) return prompt
            if (count <= 0) return null
        }
        return null
    }

    fun full(word: String, a: String, b: String): String =
        HEAD + "<|im_start|>user\nDictionary word: $word\nA: $a\nB: $b<|im_end|>\n<|im_start|>assistant\n"

    /** A and B cut to [words] words either side of the spot where they differ; whole sentences when shorter. */
    fun trimmed(a: String, b: String, words: Int): Pair<String, String> {
        val x = a.codePoints().toArray()
        val y = b.codePoints().toArray()
        var start = 0
        while (start < minOf(x.size, y.size) && x[start] == y[start]) start++
        var tail = 0
        while (tail < minOf(x.size, y.size) - start && x[x.size - 1 - tail] == y[y.size - 1 - tail]) tail++
        return window(x, start, x.size - tail, words) to window(y, start, y.size - tail, words)
    }

    private fun window(s: IntArray, start: Int, end: Int, words: Int): String {
        val before = text(s, 0, start)
        val spot = text(s, start, end)
        val after = text(s, end, s.size)
        val left = before.split(' ')
        val right = after.split(' ')
        val l = if (left.size > words + 1) left.takeLast(words + 1).joinToString(" ") else before
        val r = if (right.size > words + 1) right.take(words + 1).joinToString(" ") else after
        return l + spot + r
    }

    private fun text(s: IntArray, from: Int, to: Int): String = String(s, from, to - from)
}
