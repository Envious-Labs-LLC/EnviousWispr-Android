package com.envi.wispr.cleanup

import com.envi.wispr.text.SentenceStart
import java.util.Locale

internal enum class EnglishSpelling {
    AMERICAN, BRITISH;
    companion object {
        fun fromStored(value: String?): EnglishSpelling = entries.firstOrNull { it.name == value } ?: AMERICAN
    }
}

/** VarCon's sense-independent forms, with the reference's name/code/user-word exclusions. */
internal object BritishSpelling {
    private fun asciiLetter(c: Char) = c in 'a'..'z' || c in 'A'..'Z'
    private fun apostrophe(c: Char) = c == '\'' || c == '’'
    private fun codeNeighbour(cp: Int) = Character.isLetterOrDigit(cp) || Character.getType(cp) in setOf(Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt()) || cp.toChar() in "_@/\\#$=<>"
    fun convert(text: String, spelling: EnglishSpelling, language: CleanupLanguage, protectedWords: Set<String>): String {
        if (spelling != EnglishSpelling.BRITISH || language != CleanupLanguage.Known("en")) return text
        val table = CleanupResources.british ?: return text
        val out = StringBuilder(text.length); var index = 0; var changed = false
        while (index < text.length) {
            if (!asciiLetter(text[index])) { out.append(text[index++]); continue }
            val start = index++
            while (index < text.length && (asciiLetter(text[index]) || (apostrophe(text[index]) && index + 1 < text.length && asciiLetter(text[index + 1])))) index++
            val token = text.substring(start, index)
            val key = token.lowercase(Locale.ROOT).replace('’', '\'')
            val replacement = table[key]
            val lower = token.none(Char::isUpperCase)
            val title = token.first().isUpperCase() && token.drop(1).none(Char::isUpperCase)
            val inCode = (start > 0 && codeNeighbour(text.codePointBefore(start))) || (index < text.length && codeNeighbour(text.codePointAt(index))) ||
                (start > 1 && text[start - 1] in ".:" && !text[start - 2].isWhitespace()) ||
                (index + 1 < text.length && text[index] in ".:" && !text[index + 1].isWhitespace() && text[index + 1] !in "\"')]”’")
            if (replacement == null || key in protectedWords || inCode || !(lower || title && SentenceStart.isAt(text, start))) out.append(token)
            else {
                var rendered = if (title) replacement.replaceFirstChar { it.uppercase(Locale.ROOT) } else replacement
                if ('’' in token) rendered = rendered.replace('\'', '’')
                out.append(rendered); changed = true
            }
        }
        return if (changed) out.toString() else text
    }
    fun protectedWords(userCanonicals: Collection<String>): Set<String> = userCanonicals.flatMap { canonical ->
        val lower = canonical.lowercase(Locale.ROOT).replace('’', '\'')
        listOf(lower) + lower.split(Regex("[^\\p{L}']+")).filter(String::isNotEmpty)
    }.toSet()
}
