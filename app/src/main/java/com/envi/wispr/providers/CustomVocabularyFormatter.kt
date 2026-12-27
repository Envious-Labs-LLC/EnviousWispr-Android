package com.envi.wispr.providers

import com.envi.wispr.vocabulary.CustomTerm
import java.util.Locale

/**
 * Renders user custom vocabulary entries into a prompt-safe block for cloud polish (#88), matching
 * macOS `CustomVocabularyFormatter.render` (max 50 words, max 2,000 characters, injection-safe
 * sanitization). Returns null when no usable entries remain.
 */
internal object CustomVocabularyFormatter {
    const val MAX_WORDS = 50
    const val MAX_CHARS = 2000

    const val FULL_HEADER =
        "CUSTOM VOCABULARY: The following are the user's preferred spellings. " +
            "When the transcript contains similar-sounding words, use these exact spellings:"

    private val LINE_BREAK = Regex("[\\r\\n\\u000B\\u000C\\u0085\\u2028\\u2029\\t]+")
    private val MULTI_SPACE = Regex("\\s{2,}")

    fun render(words: List<CustomTerm>): String? {
        if (words.isEmpty()) return null
        // Sort higher priority first (`priority DESC`), matching CustomTermDao and VocabularyCore.rank,
        // so user-added terms (priority 0) are never crowded out by lower-priority imports (-10).
        // Filter empty/punctuation-only spellings BEFORE taking MAX_WORDS so they never waste slots.
        val sorted = words
            .sortedWith(compareByDescending<CustomTerm> { it.priority }.thenBy { it.spelling })
            .asSequence()
            .mapNotNull { word ->
                val clean = sanitize(word.spelling)
                if (clean.isEmpty()) null else clean to word.aliases.map(::sanitize).filter(String::isNotEmpty)
            }
            .take(MAX_WORDS)
            .toList()
        val lines = ArrayList<String>(sorted.size)
        var charCount = FULL_HEADER.length
        for ((clean, cleanAliases) in sorted) {
            val line = when {
                cleanAliases.isNotEmpty() -> "- $clean (may be misheard as: ${cleanAliases.joinToString(", ")})"
                isAllLowercaseCased(clean) -> "- $clean (match sentence case)"
                else -> "- $clean"
            }
            if (charCount + 1 + line.length > MAX_CHARS) continue
            lines.add(line)
            charCount += 1 + line.length
        }
        if (lines.isEmpty()) return null
        return FULL_HEADER + "\n" + lines.joinToString("\n")
    }

    private fun isAllLowercaseCased(value: String): Boolean =
        value == value.lowercase(Locale.ROOT) && value != value.uppercase(Locale.ROOT)

    /** Strip prompt-injection-risky, framing, control, and bidi characters and collapse whitespace. */
    fun sanitize(text: String): String =
        text.trim()
            .replace(LINE_BREAK, " ")
            .replace("`", "'")
            .filterNot { it.isDisallowedPromptChar() }
            .replace(MULTI_SPACE, " ")
            .trim()

    private fun Char.isDisallowedPromptChar(): Boolean =
        this == '<' ||
            this == '>' ||
            this == '(' ||
            this == ')' ||
            this == ':' ||
            this.isISOControl() ||
            this in '\u202A'..'\u202E' ||
            this in '\u2066'..'\u2069' ||
            this == '\u200E' ||
            this == '\u200F' ||
            this == '\u061C'
}
