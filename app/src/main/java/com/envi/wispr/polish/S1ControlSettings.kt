package com.envi.wispr.polish

import com.envi.wispr.cleanup.CleanupLanguage

/**
 * S1-mini's three control-line axes (#152, the Mac's #2649).
 *
 * S1-mini is one model in one file. Its published input format puts a single control line at the top
 * of every request, and that line is the model's whole API surface:
 * `[Styling: …] [Structure: …] [Context: …]`. Every combination of the values below was trained; a
 * value outside them is off-distribution and the model card warns it makes the model hallucinate or
 * garble its output. So each axis is a closed enum whose [token] IS the wire string, and nothing else
 * can reach the line. [S1Context.AUTO] is the one pick that is not a trained value:
 * [S1ControlSettings.resolvedFor] turns it into one, and [S1ControlSettings.controlLine] never prints it.
 *
 * Founder decision 2026-09-04 (catalog `decision` table): all three are user settings, and automatic
 * choice is an upgrade over the pickers, not a replacement for them. Founder decision 2026-12-21:
 * Context is automatic by default, in every app, for messages of [LetterShape.MIN_WORDS] words or more.
 *
 * The picks travel on [PolishPolicy.LocalS1], latched once per session by the session owner, so a
 * change on the screen applies from the NEXT recording (issue #69 owns why the engine reads no
 * preference itself).
 */
internal enum class S1Styling(val token: String) {
    CASUAL("casual"),
    SEMI_CASUAL("semi-casual"),

    /**
     * The card's own default and the one its published examples use. `casual` and `semi-casual`
     * deliberately keep sentence starts lowercase and drop the final period, which reads as a formatting
     * bug in dictated text destined for other people's documents; that is why the app ships on this one
     * rather than on the loosest register.
     */
    SEMI_FORMAL("semi-formal"),
    FORMAL("formal");

    /** Whether this S1 register omits final periods by training contract (#152). */
    val dropsFinalPeriod: Boolean get() = this == CASUAL || this == SEMI_CASUAL

    companion object {
        fun fromToken(token: String?): S1Styling = entries.firstOrNull { it.token == token } ?: S1ControlSettings.DEFAULT.styling
    }
}

/**
 * Told `lists` the model emits one for genuinely enumerable content (a clear run of at least three
 * items) and leaves everything else as prose; told `prose` it scores zero on list-demanding input.
 * This is a SETTING the model obeys, not a judgement it makes, so the choice is the user's and it is
 * never inferred per transcript. The Mac measured it: 104/114 list cases format under `lists`, and
 * 23/1,348 non-list cases over-trigger.
 */
internal enum class S1Structure(val token: String) {
    PROSE("prose"),
    LISTS("lists");

    companion object {
        fun fromToken(token: String?): S1Structure = entries.firstOrNull { it.token == token } ?: S1ControlSettings.DEFAULT.structure
    }
}

/**
 * Destination conventions. `email` is a PERMISSION, not a forcing instruction: measured on the shipped
 * weights, a note-to-self and a code comment were byte-identical under both values, and only text that
 * already carried a greeting or a sign-off gained email layout. `general` is the neutral value. It also
 * splits a short chat such as "Hey, what's up?" across lines, which is why [AUTO] looks at the length.
 */
internal enum class S1Context(val token: String) {
    /** Email for a dictation shaped like a letter ([LetterShape]), general for every other. Never sent to the model. */
    AUTO("auto"),
    GENERAL("general"),
    EMAIL("email");

    companion object {
        fun fromToken(token: String?): S1Context = entries.firstOrNull { it.token == token } ?: S1ControlSettings.DEFAULT.context
    }
}

/** The three axes together, and the one place the control line is composed. */
internal data class S1ControlSettings(
    val styling: S1Styling,
    val structure: S1Structure,
    val context: S1Context,
) {
    /**
     * These picks with [S1Context.AUTO] decided for one dictation. [wholeTake] is the whole cleaned text, never one part
     * of a long take: a part holds the greeting or the sign-off alone. The rule reads English words, so a take known to
     * be in another language stays general.
     */
    fun resolvedFor(wholeTake: String, language: CleanupLanguage): S1ControlSettings {
        if (context != S1Context.AUTO) return this
        val mayBeEnglish = language !is CleanupLanguage.Known || language.code == "en"
        return copy(context = if (mayBeEnglish && LetterShape.isLetter(wholeTake)) S1Context.EMAIL else S1Context.GENERAL)
    }

    /** The first line of the user message, exactly as the card specifies it. An undecided [S1Context.AUTO] reads as general. */
    fun controlLine(): String {
        val trained = if (context == S1Context.AUTO) S1Context.GENERAL else context
        return "[Styling: ${styling.token}] [Structure: ${structure.token}] [Context: ${trained.token}]"
    }

    companion object {
        /** What every install runs until the user changes something. */
        val DEFAULT = S1ControlSettings(S1Styling.SEMI_FORMAL, S1Structure.LISTS, S1Context.AUTO)
    }
}
