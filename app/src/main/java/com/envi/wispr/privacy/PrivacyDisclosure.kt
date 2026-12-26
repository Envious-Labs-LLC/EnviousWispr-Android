package com.envi.wispr.privacy

/**
 * The Privacy page's sentences (#308): what stays on the phone, and what leaves for telemetry. The per-provider
 * disclosure a user reads before their text leaves is `providers/Provider.disclosure()`, the one table the setup
 * screen shows.
 */
internal object PrivacyDisclosures {
    /** The privacy policy page, one URL for both products. */
    const val POLICY_URL = "https://enviouswispr.com/privacy-policy/"

    /** Shown on the Privacy page when no browser or handler can open [POLICY_URL]. */
    const val POLICY_UNAVAILABLE_HINT =
        "Could not open a browser on this phone. Read the policy at enviouswispr.com/privacy-policy."

    /** What stays: the boundary is the network, and audio never crosses it on any path. */
    const val ON_DEVICE_SUMMARY = "Your voice stays on this phone. Audio never leaves it. Your dictated words stay here too, unless you " +
        "connect a cloud AI provider or self-hosted server for polish; then your dictated text and up to 50 saved custom words, " +
        "along with any aliases for those words, go straight to that provider or server."

    /** Shown inside the Contacts import confirmation sheet before any contact name enters the word list (#32). */
    const val CONTACTS_IMPORT = "Importing reads contact names on this phone to show this preview, and saves them only after you tap Add. " +
        "EnviousWispr never uploads your address book. Later, if you connect a cloud AI provider for polish, " +
        "your top saved custom words (including imported names) are sent with your text as spelling hints."

    /**
     * What leaves for telemetry (issue #176): the closed description of the two vendors' rows. Every
     * claim here is enforced by `telemetry/PayloadSanitizer.kt` (allowlist first: no words, no names, no
     * keys, no paths) and `telemetry/InstallIdentity.kt` (one random id per install, never a person).
     */
    const val TELEMETRY_SUMMARY = "EnviousWispr sends limited usage and crash reports so problems can be found and fixed: " +
        "whether a dictation finished, how long each step took, which settings are on, which app the words went to, " +
        "when a dictation tries to use Bluetooth earbuds, their make (never their name), how they connected, how loud their microphone got while the app waited for it and whether a call or another app was using a microphone, " +
        "limited campaign labels and install timing from Google Play to understand how people find the app, " +
        "whether auto-paste is on and connected, its recorded stop status, the app’s most recent recorded exit reason " +
        "and approximate age, whether the accessibility shortcut is assigned, and the app’s battery and background status, " +
        "and a crash report when the app fails. It never sends audio, your dictated words, names you enter, file contents, or API keys. " +
        "A crash report can include the technical location in the code where it failed. " +
        "A random id tells one install from another; it is not an account. If you send feedback, that report can link to earlier usage from the same install."

    /**
     * #378: shown while the hidden Detailed log switch is on, AND while a local log file or shared log export
     * remains after it is off, so the page never goes quiet while the words are still on the phone.
     */
    const val DETAILED_LOG = "Detailed log keeps what you dictate in a file on this phone. Turning it off stops new logging; " +
        "earlier logs stay on this phone until later logging overwrites them or the app is uninstalled. " +
        "A copy you shared stays in the app you shared it to."

    const val FEEDBACK = "Send feedback sends only the message you choose to submit and an optional reply email to Envious Labs via Sentry. " +
        "You can include and preview technical diagnostics for that report. No audio, dictated words, API keys or detailed local logs are attached. " +
        "The report can link to earlier usage reports from this install, including when diagnostics are excluded. Drafts and waiting reports stay on this phone."

    const val TELEMETRY_VENDORS = "These reports go to PostHog (usage) and Sentry (crashes), stored in the United States. " +
        "PostHog may work out an approximate city or region from the connection; EnviousWispr never reads your phone's location."
}
