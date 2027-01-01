package com.envi.wispr.about

/**
 * One shipped version and what changed in it.
 *
 * [version] must match a `versionName` the app has actually shipped, because the What's New page tells
 * the user which build they are running and then lists these entries under it.
 */
internal data class ReleaseNote(
    val version: String,
    val date: String,
    val lines: List<String>,
)

/**
 * The bundled release history, newest first.
 *
 * This is the only source the What's New page reads. `ReleaseNotesTest` fails when `versionName` moves
 * ahead of the newest entry here, so a release cannot ship with the page silent about it.
 */
internal object ReleaseNotes {
    /** Google Play's per-language character ceiling for a release's "What's new" text. */
    const val MAX_PLAY_RELEASE_NOTES_CHARS = 500

    /** The version whose notes sit at the top of the What's New page. */
    val currentContentVersion: String
        get() = entries.first().version

    /**
     * Unread once an upgraded install has not opened [currentVersion]. Brand-new installs before
     * onboarding completes/dismisses are never badged; upgrades from builds before tracking existed
     * (no stored version yet, onboarding already done/dismissed) show the badge until viewed.
     */
    fun hasUnread(
        lastSeenVersion: String?,
        onboardingComplete: Boolean,
        onboardingDismissed: Boolean,
        currentVersion: String = currentContentVersion,
    ): Boolean = when {
        lastSeenVersion == currentVersion -> false
        lastSeenVersion != null -> true
        else -> onboardingComplete || onboardingDismissed
    }

    fun playStoreText(note: ReleaseNote = entries.first()): String =
        note.lines.joinToString("\n") { "• $it" }

    val entries: List<ReleaseNote> = listOf(
        ReleaseNote(
            version = "0.6.1",
            date = "January 2027",
            lines = listOf(
                "Setup recommends offline speech and polish models for your language and phone. You can change them before downloading.",
                "EG-1 Micro 1.1 is here. Keep dictating while the update downloads.",
                "Casual mode restores the period between consecutive sentences more reliably.",
                "Find Snippets in Dictionary and edit the command word there.",
                "Tablet layouts make better use of wider screens.",
                "Email greetings and sign-offs get more natural punctuation.",
            ),
        ),
        ReleaseNote(
            version = "0.6.0",
            date = "December 2026",
            lines = listOf(
                "App download is about 67 MB smaller and uses far less phone storage.",
                "Faster speech decoding, faster startup, and S1-mini GPU lock fixes with clear status.",
                "Casual mode joins back-to-back sentences more reliably, and spoken emoji and \"slash\" stay literal in normal prose.",
                "Smarter numbers, times, phone numbers and punctuation across European languages, stronger crash recovery, accessibility fixes, and tighter privacy controls.",
            ),
        ),
        ReleaseNote(
            version = "0.5.5",
            date = "December 2026",
            lines = listOf(
                "Smart insertion can lowercase sentence continuations in 12 languages and checks Dictionary spellings.",
                "S1-mini can format English dictations of 20+ words with a greeting or sign-off in Automatic context.",
                "Spoken punctuation adds English brackets, quotes and symbols. English cleanup better preserves number lists and \"and\" before prices.",
                "Casual mode can add a period between takes in the same field. Auto mic skips recognized watches. Fixed edit learning after clearing WhatsApp drafts.",
            ),
        ),
        ReleaseNote(
            version = "0.5.4",
            date = "December 2026",
            lines = listOf(
                "We changed when the app asks for a Google Play rating. It only asks after regular use, and waits until you have finished dictating.",
                "You may also see one silent notification about rating. It appears only once, and you can ignore it.",
            ),
        ),
        ReleaseNote(
            version = "0.5.3",
            date = "December 2026",
            lines = listOf(
                "The floating dictation bubble now stays visible and inserts cleanly in Samsung Notes, including notes with checklists and richer layouts.",
                "Editor detection now handles other apps that keep text inside a container view, without showing false bubbles on non-text screens.",
            ),
        ),
        ReleaseNote(
            version = "0.5.2",
            date = "December 2026",
            lines = listOf(
                "A short click as Bluetooth earbuds connect no longer makes the recorder say it’s ready too soon.",
                "Cloud AI Polish stops queued model checks when your provider rejects your key.",
            ),
        ),
        ReleaseNote(
            version = "0.5.1",
            date = "December 2026",
            lines = listOf(
                "EG-1 Micro now polishes longer dictations in parts, and can keep finished parts when time runs short.",
                "Fixed: with a custom processing order, AI Polish could stop working after an Android update.",
            ),
        ),
        ReleaseNote(
            version = "0.5.0",
            date = "December 2026",
            lines = listOf(
                "New: Cohere Small, an optional 490 MB speech engine for 14 languages, including Japanese, Chinese, Korean and Arabic.",
                "A new Transcription page, with short films that show how it works.",
                "Faster on-phone AI Polish if your phone has 8 GB of memory or more. Turn on Memory saver to use less memory.",
                "S1-mini now polishes longer dictations in parts.",
                "A simpler EG-1 Micro comparison on the AI Polish screen.",
            ),
        ),
        ReleaseNote(
            version = "0.4.2",
            date = "December 2026",
            lines = listOf(
                "Added measured quality and speed benchmarks comparing S1-mini and EG-1 Micro on the AI Polish screen.",
                "If AI Polish is slow to start on your phone, the app stops waiting after 12 seconds.",
                "Guided setup stays smoother on the permissions step.",
            ),
        ),
        ReleaseNote(
            version = "0.4.1",
            date = "December 2026",
            lines = listOf(
                "Uses less memory: the speech model now unloads after 5 minutes by default, and steps aside while on-phone cleanup runs.",
                "Want the fastest dictation? Set Unload model after to Never in Transcription to keep it loaded.",
                "Setup screens use less memory.",
            ),
        ),
        ReleaseNote(
            version = "0.4.0",
            date = "December 2026",
            lines = listOf(
                "New: Snippets. Say a short command to insert saved text, such as your signature.",
                "Self-learning now fits how you type on a phone: with it on, fix a misheard word, then send or keep typing, and Dictionary can learn it. Each fixed word in a message counts.",
                "Learned words now sit in your one Dictionary list, with a notice and Undo when a word is learned.",
                "Interrupted recordings recover more reliably.",
            ),
        ),
        ReleaseNote(
            version = "0.3.0",
            date = "November 2026",
            lines = listOf(
                "New: Self-Learning Dictionary learns the words you fix after dictating.",
                "Choose System, Light, or Dark theme, search Settings by keyword, and see a badge for unread What's New notes.",
                "Added Casual mode for relaxed capitalization and punctuation, plus wider Reduce Motion support.",
                "A local AI Polish timeout no longer disables local polishing.",
                "Improved responsiveness when detecting text fields. The app now retries if the speech model fails to load at startup.",
            ),
        ),
        ReleaseNote(
            version = "0.2.0",
            date = "November 2026",
            lines = listOf(
                "Import single-word contact names into Dictionary, or add a selected word from Android's text-selection menu when available.",
                "If a dictation did not insert, you can retry from History.",
                "Cloud AI Polish now uses your Dictionary words, and Casual tones note when lowercase or no final period is expected.",
                "Added model, provider and storage checks to Permissions, refreshed Settings cards, and lowered memory use on long takes.",
            ),
        ),
        ReleaseNote(
            version = "0.1.0",
            date = "August to November 2026",
            lines = listOf(
                "Press the side button twice and speak. Your words go straight into whatever you were typing in.",
                "Speech is turned into text on your phone. Your voice never leaves it.",
                "AI Polish tidies your dictation, either on this phone or through a provider key you supply.",
                "Your own words, names and spellings live in Dictionary, and dictation uses them.",
                "Every finished dictation is kept in History on this phone, and you can search it.",
                "When EnviousWispr cannot reach the field you are typing in, it tells you where your words were kept.",
                "Switched on-device speech recognition to Parakeet Ultra and added the EG-1 Micro local AI Polish model alongside S1-mini.",
                "Keep dictating while model updates download over Wi-Fi, and choose when idle models unload from memory.",
                "History can recover text from some interrupted recordings.",
                "Hide the floating bubble in apps you choose, and play start and stop chimes on media or notification volume.",
            ),
        ),
    )
}
