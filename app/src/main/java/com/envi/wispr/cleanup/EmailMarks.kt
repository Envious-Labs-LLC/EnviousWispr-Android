package com.envi.wispr.cleanup

import com.envi.wispr.polish.LetterShape

/**
 * The marks around the names of an email that polish has already laid out in lines (#771).
 *
 * The speech engine writes a full stop after "Hi Priya" when the speaker pauses, and ends a take with one, so an email
 * can open "Hi Priya." and close "Maya.". This writes "Hi Priya," and "Maya". It changes marks only, never a word or a
 * line break, and English only. A name it does not recognise keeps its full stop.
 */
internal object EmailMarks {
    /** A capitalised word that can be part of a name. "I", "I'm" and "It's" open a sentence: "Hi, I'm Sam." */
    private const val WORD =
        "(?!I(?![\\p{L}\\p{M}]))(?!\\p{L}+['\u2019](?:m|s|d|t|ll|re|ve)(?![\\p{L}\\p{M}]))\\p{Lu}(?:['\u2019-]?[\\p{L}\\p{M}])*"

    /** The full stop belongs to these, so it is never taken away: "Dr.", "Jr.", "J.R.". */
    private const val ABBREVIATION = "(?:(?:Dr|Mr|Mrs|Ms|Mx|Prof|St|Jr|Sr|Esq|Ph\\.D)\\.|(?:\\p{Lu}\\.)+)"
    private const val GROUP = "(?i:all|both|everybody|everyone|folks|friends|guys|team|there)"
    private const val JOIN = "[ \\t]+(?:(?:and|&)[ \\t]+)?"

    private val greeting = Regex("^(?i:${LetterShape.GREETINGS})(?:,[ \\t]*|[ \\t]+)")
    private val greeted = nameLine("$ABBREVIATION|$WORD|$GROUP")
    private val signature = nameLine("$ABBREVIATION|$WORD")
    private val endsInAbbreviation = Regex("(?:^|[ \\t])$ABBREVIATION$")

    /** The whole line is a sign-off, lead-ins included: "Yours sincerely", "Thanks and best regards", "With love". */
    private val signOff = Regex(
        "(?i:(?:yours |with (?:many |much |my )?|(?:many thanks|thanks|thank you) and )?" +
            "(?:${LetterShape.SIGN_OFFS}|see you soon|see you|speak soon|yours))[,.!]?",
    )

    /** One to four parts, so a title or a second person fits: "Dr. Mary Jane Smith", "Priya Shah and Tom Lee". */
    private fun nameLine(parts: String) = Regex("(?:$parts)(?:$JOIN(?:$parts)){0,3}")

    /** [spokenFinalFullStop]: the user said the last full stop, so it stays. */
    fun tidy(text: String, language: CleanupLanguage, spokenFinalFullStop: Boolean): String {
        if (language is CleanupLanguage.Known && CleanupLanguagePolicy.baseCode(language.code) != "en") return text
        val lines = text.split('\n').toMutableList()
        val written = lines.indices.filter { lines[it].isNotBlank() }
        if (written.size < 2) return text
        val first = written.first()
        val last = written.last()
        val beforeLast = written[written.size - 2]

        lines[first] = lines[first].editingContent(::greetingLine)
        if (signOff.matches(lines[beforeLast].trim()) && isSignature(lines[last].trim())) {
            lines[beforeLast] = lines[beforeLast].editingContent { if (it.endsWith('.')) it.dropLast(1) + "," else it }
            if (!spokenFinalFullStop) lines[last] = lines[last].editingContent(::withoutFullStop)
        }
        return lines.joinToString("\n")
    }

    private fun greetingLine(line: String): String {
        val opening = greeting.find(line) ?: return line
        if (!line.endsWith('.')) return line
        val who = line.substring(opening.range.last + 1)
        return when {
            endsInAbbreviation.containsMatchIn(who) -> if (greeted.matches(who)) "$line," else line
            greeted.matches(who.dropLast(1)) -> line.dropLast(1) + ","
            else -> line
        }
    }

    private fun isSignature(line: String): Boolean = signature.matches(line) || signature.matches(line.removeSuffix("."))

    private fun withoutFullStop(line: String): String =
        if (line.endsWith('.') && !endsInAbbreviation.containsMatchIn(line)) line.dropLast(1) else line

    /** Edits what is written on a line and keeps the white space around it, a carriage return included. */
    private fun String.editingContent(edit: (String) -> String): String {
        val content = trim()
        val start = indexOf(content)
        return substring(0, start) + edit(content) + substring(start + content.length)
    }
}
