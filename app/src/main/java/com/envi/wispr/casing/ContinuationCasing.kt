package com.envi.wispr.casing

import com.envi.wispr.casing.ContextModel.Companion.EDGES
import com.envi.wispr.casing.WordGraph.Entry
import com.envi.wispr.cleanup.CleanupLanguage
import com.envi.wispr.cleanup.CleanupLanguagePolicy
import com.envi.wispr.cleanup.LanguageDetector
import java.util.Locale

/**
 * Whether a dictation that continues a sentence may give up its first capital: "and maybe" + "Call me
 * later" becomes "call me later", "I spoke with" + "Mark today" stays.
 *
 * The caller has already seen that the text before the caret continues; this answers only what the word
 * is. A name in lowercase is worse than a stray capital, so every doubt keeps the capital. The guards and
 * their order are the Mac's (`CursorInsertionRepair.swift`); the word lists and the context model stand in
 * for Apple's spell checker and name detector, as on Windows.
 *
 * Reads files and runs a language detector through its arguments: never call it on the main thread.
 */
internal object ContinuationCasing {
    /** What was decided and why. A token for diagnostics, never a word. */
    enum class Outcome {
        LOWERED,

        /** GitHub, USA, iPhone. */
        MIXED_CASE,
        DIGIT,

        /** The user's own Dictionary, or a built-in name, writes it this way. */
        DICTIONARY,

        /** Not recognised for certain, or not one of [LANGUAGES]. */
        LANGUAGE,

        /** English "I", days and months. */
        ENGLISH,

        /** German Sie, Swedish Ni: a capital with a meaning. */
        POLITE,

        /** No dictionary entry in lowercase: a name, a German noun, a foreign word. */
        UNKNOWN_WORD,

        /** An ordinary word that is probably a name or a title here. */
        CONTEXT,
    }

    /** [text] is what to insert: the dictation, with its first letter lowered only for [Outcome.LOWERED]. */
    data class Answer(val text: String, val outcome: Outcome, val language: String?)

    /** The languages with a word list and a model. Every other one keeps its capital. */
    val LANGUAGES = setOf("en", "de", "fr", "it", "es", "pt", "nl", "da", "sv", "fi", "ru", "tr")

    /**
     * How sure the detector must be of the field's text and the dictation read together. Lower than
     * `CleanupLanguagePolicy`'s floor because a wrong guess costs little here: the word must still be in
     * that language's list and pass its model. Chosen with the bars below.
     */
    private const val LANGUAGE_FROM = 0.5f

    /**
     * From which keep-probability on the capital stays: one bar for every language, and a stricter one for
     * a word the dictionary also lists with a capital (mark/Mark). Chosen on half of the public test
     * sentences and checked on the other half, `scripts/eval/casing/score.py`.
     */
    private const val KEEP_FROM = 0.10
    private const val KEEP_POSSIBLE_NAME_FROM = 0.02

    /** Enough of the dictation to recognise its language; more only costs time. */
    private const val LANGUAGE_SAMPLE_CHARS = 200

    // Closed classes of grammar, not samples of vocabulary: the words these languages always capitalise.
    private val englishDates = setOf(
        "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday",
        "january", "february", "march", "april", "may", "june", "july", "august",
        "september", "october", "november", "december",
    )
    private val polite = mapOf(
        "de" to setOf("sie", "ihr", "ihnen", "ihre", "ihrer", "ihres", "ihrem", "ihren"),
        "sv" to setOf("ni", "er", "ert", "era"),
    )
    private val joiners = charArrayOf('-', '\'')

    /** [left] is the text before the caret, [spellings] the words written the user's way. */
    fun decide(
        left: String,
        dictation: String,
        spellings: Collection<String>,
        detector: LanguageDetector,
        resources: CasingResources,
    ): Answer {
        fun keep(outcome: Outcome, language: String? = null) = Answer(dictation, outcome, language)

        val bare = dictation.takeWhile { !it.isWhitespace() }.trimEnd(*EDGES)
        // "IJs" is one Dutch capital written with two letters; "IJ" on its own is the water in Amsterdam.
        val opensWithIj = bare.startsWith("IJ") && bare.getOrNull(2)?.isLowerCase() == true && bare.drop(2).none(Char::isUpperCase)
        if (bare.firstOrNull()?.isUpperCase() != true) return keep(Outcome.MIXED_CASE)
        if (bare.drop(1).any(Char::isUpperCase) && !opensWithIj) return keep(Outcome.MIXED_CASE)
        if (bare.any(Char::isDigit)) return keep(Outcome.DIGIT)
        if (spellings.any { dictation.startsWithWhole(it) }) return keep(Outcome.DICTIONARY)

        val language = language(left, dictation, detector) ?: return keep(Outcome.LANGUAGE)
        if (opensWithIj && language != "nl") return keep(Outcome.MIXED_CASE, language)

        val locale = Locale.forLanguageTag(language)
        val word = bare.lowercase(locale).replace('’', '\'')
        val head = word.split(*joiners).first()
        if (language == "en" && (head == "i" || head in englishDates)) return keep(Outcome.ENGLISH, language)
        if (word in polite[language].orEmpty()) return keep(Outcome.POLITE, language)

        val keepFrom = when (entry(word, resources.words(language))) {
            Entry.WORD -> KEEP_FROM
            Entry.ALSO_A_NAME -> KEEP_POSSIBLE_NAME_FROM
            Entry.ABSENT, Entry.PIECE -> return keep(Outcome.UNKNOWN_WORD, language)
        }
        if (resources.model(language).keepProbability(left, dictation) >= keepFrom) return keep(Outcome.CONTEXT, language)
        val capital = if (opensWithIj) 2 else 1
        return Answer(dictation.take(capital).lowercase(locale) + dictation.drop(capital), Outcome.LOWERED, language)
    }

    /**
     * Two or three words rarely name their language, so they are read together with the text already in the
     * field. A dictation that is surely in another language than that is left alone.
     */
    private fun language(left: String, dictation: String, detector: LanguageDetector): String? {
        val sample = dictation.take(LANGUAGE_SAMPLE_CHARS)
        val together = detector.detect("${left.trimEnd()} $sample")
            ?.takeIf { it.confidence >= LANGUAGE_FROM }
            ?.let { CleanupLanguagePolicy.baseCode(it.code) }
            ?.takeIf { it in LANGUAGES }
            ?: return null
        return when (val alone = CleanupLanguagePolicy.resolve(detector.detect(sample))) {
            CleanupLanguage.Unknown -> together
            is CleanupLanguage.Known -> together.takeIf { alone.code == it }
        }
    }

    /** A joined word is known when all its parts are: "aren't", "l'homme", "check-in". */
    private fun entry(word: String, words: WordGraph): Entry {
        val whole = words.find(word)
        if (whole == Entry.WORD || whole == Entry.ALSO_A_NAME) return whole
        val parts = word.split(*joiners).filter(String::isNotEmpty)
        if (parts.size < 2) return Entry.ABSENT
        val found = parts.map { if (it.length == 1) Entry.PIECE else words.find(it) }
        return when {
            Entry.ABSENT in found -> Entry.ABSENT
            found.first() == Entry.ALSO_A_NAME && parts.drop(1) == listOf("s") -> Entry.ALSO_A_NAME // Mark's
            else -> Entry.WORD
        }
    }

    /** "The Who are" opens with "The Who"; "Storefront" does not open with "Store". */
    private fun String.startsWithWhole(spelling: String): Boolean =
        spelling.isNotEmpty() && startsWith(spelling) && getOrNull(spelling.length)?.isLetterOrDigit() != true
}
