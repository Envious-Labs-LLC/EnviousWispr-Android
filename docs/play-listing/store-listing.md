# Google Play Store Listing

**STATUS: TEXT LIVE (2026-12-29 with Production 411 / 0.6.0). NEW IMAGES AND VIDEO SUBMITTED FOR REVIEW (2026-12-29; NOT LIVE YET).**
Founder-approved `0.6.0` store listing copy went live with Production `411 (0.6.0)` on 2026-12-29. The founder approved the new phone screenshots, feature graphic and promo video on 2026-12-29; they were submitted alone the same day. Check Publishing overview before calling them live. Reconcile any future changes with `PrivacyDisclosure.kt`, `Provider.kt`, the privacy policy, and [Data Safety](../play-data-safety-answers.md) before editing Console.

## App name

```text
EnviousWispr: Voice to Text
```

## Short description

```text
Free, offline voice to text with on-device AI polish. Keep your keyboard.
```

## Full description

```text
Free, offline voice to text on your phone. Speak naturally and put clean, finished text at your cursor in compatible text fields while keeping the keyboard you already use. Powered by on-device speech recognition and AI polish, with our EG-1 Micro model available as a free download. No subscription, no ads, no account. Your voice never leaves your phone.

COMPLETELY FREE
EnviousWispr is free, with no subscription, trial, in-app purchases, account, or ads. Dictation and on-device AI polish cost nothing. Optional cloud polish lets you connect your own OpenAI, Anthropic, or Google Gemini API key. Any cloud charges come directly from that provider under its pricing and terms. Envious Labs never charges you.

HOW IT WORKS
Keep Gboard, Samsung Keyboard, or whichever keyboard you already use. Start dictating from the floating bubble beside your text box (tap or hold), a Samsung side-button double-press configured to open EnviousWispr, the Quick Settings tile, or inside the app. Your speech becomes clean, punctuated text in apps such as Gmail, WhatsApp, Chrome, and Samsung Notes, using your phone microphone or connected earbuds with automatic microphone selection.

ON-DEVICE SPEECH & EG-1 AI POLISH
Dictate offline with Parakeet Ultra (default, 25 European languages) or download Cohere Small (14 languages, including Japanese, Chinese, Korean, and Arabic). Tidy your writing right on your phone with S1-mini (with Tone, Structure, and Context) or download our own EG-1 Micro AI polish model to remove filler words, fix punctuation, and format text cleanly while keeping your voice.

DICTIONARY, SNIPPETS & HISTORY
Turn on Self-Learning Dictionary to learn spelling corrections you make after dictating, import names from Contacts on your phone, or add custom terms and aliases. Set up spoken Snippets to insert saved text such as signatures or links. Completed dictations are saved locally in History so you can search, copy, or insert them again.

ON YOUR DEVICE, ON YOUR TERMS
Audio never leaves your phone. Speech recognition and local AI polish run offline once models are downloaded. If you connect your own OpenAI, Anthropic, or Google Gemini API key for cloud polish, or still use a self-hosted server saved in an earlier version, your dictated text and up to 50 saved custom words with aliases (including saved imported Contact names) go directly to that provider under your key or that server.

EnviousWispr sends limited usage and crash reports to PostHog and Sentry (stored in the United States) using a random installation ID to help find and fix problems. PostHog may derive an approximate city or region from the connection; EnviousWispr never reads your phone's location. Automatic reports exclude audio, dictated words, names you enter, file contents, and API keys. If you send feedback, your chosen message, optional reply email, and any diagnostics you preview and choose to attach are sent to Envious Labs via Sentry. Feedback reports can link to earlier usage reports from the same install even if you exclude diagnostics.

WHAT YOU NEED
Android 13 or newer, a 64-bit ARM phone with at least 6 GB of memory (Android Go and some older processors are excluded), and about 1.2 GB of free storage for the initial on-device models. Wi-Fi is recommended for setup.

ACCESSIBILITY ACCESS
EnviousWispr is a general dictation app. It uses Android's Accessibility access to find the focused editable field, show the floating bubble beside it, and insert your transcribed words after you start a dictation (and, if you turn on Self-Learning Dictionary, to check that same field briefly after dictation to save spelling corrections on your phone). Field text and cursor position are processed on your phone and are not sent to Envious Labs. Usage and crash reports can include which app you were typing in and details about insertion. EnviousWispr does not operate your phone on its own, and you can turn this access off in Android Settings at any time.
```

## Category, contact and assets

| Field | Submitted value |
|---|---|
| Category | Productivity |
| Contact | support@enviouslabs.co |
| Website | https://enviouswispr.com |
| Privacy policy | https://enviouswispr.com/privacy-policy/ |
| Default language | English (United States) |
| Icon | app-icon-512.png, 512x512 |
| Feature graphic | [graphic](graphics/feature-graphic-1024x500.png), 1024x500, submitted for review 2026-12-29. The October graphic stays live until Google approves it |
| Phone screenshots | Eight v3 shots ([screenshots/v3](screenshots/v3/README.md)), 1080x1920, with alt text. Submitted for review 2026-12-29; [v2](screenshots/v2/README.md) stays live until Google approves them |
| Promotional video | https://www.youtube.com/watch?v=8WPbIW4tyx0 (EnviousLabs channel, public, 40 s), submitted for review 2026-12-29. The October video (`DdDj-2Bambw`) stays on the live listing until Google approves it: keep it public until then. AI asset declaration: not labeled (founder 2026-10-19: stylized cartoon and narration, not realistic synthetic content). Declaration video is separate |
| Release notes | Bundled per release in `app/src/main/java/com/envi/wispr/about/ReleaseNotes.kt` |

## Claim owners

Audio/local processing and automatic reports: `app/src/main/java/com/envi/wispr/privacy/PrivacyDisclosure.kt`.
Cloud text: `app/src/main/java/com/envi/wispr/providers/Provider.kt` and the provider adapters. Voluntary
feedback is a separate content-bearing path; [Data Safety](../play-data-safety-answers.md) includes it.
Compatibility/filter: [device support](../device-support-decision.md), `app/build.gradle.kts`.
Local polish: `app/src/main/java/com/envi/wispr/polish/S1Config.kt`, `app/src/main/java/com/envi/wispr/models/ModelManifest.kt`, and qualified runtime routes.
Accessibility disclosure: `app/src/main/java/com/envi/wispr/ui/AccessibilityGuideActivity.kt`.
History excludes wordless/cancelled takes; do not promise every attempted dictation is retained.
Do not restore old any-text-box/password-refusal, only-cloud-text-leaves, CPU-only, NPU-offered, or notification-start claims.
