# Submitted Play Data Safety answers

This records the October 12, 2026 submission and the Contacts addition submitted November 19, 2026. Source truth: app/src/main/java/com/envi/wispr/privacy/PrivacyDisclosure.kt,
app/src/main/java/com/envi/wispr/providers/Provider.kt, feedback sender and telemetry sanitizers.
Keep the form, listing and https://enviouswispr.com/privacy-policy/ aligned with each new candidate.
Submission is not Google approval. Both submissions have since cleared review: Publishing overview showed
zero changes in review when 0.5.5 (build 405) went live on December 24, 2026.

## FACT: what-the-app-actually-sends

Audio stays on the phone. Optional cloud polish sends dictated text and up to 50 saved custom words,
along with their aliases, directly to the chosen provider or configured self-hosted server. Optional, user-initiated Contacts import
(`READ_CONTACTS`) reads structured given and family names on-device to build a preview and saves
them locally only after confirmation; EnviousWispr never uploads the address book or reads contacts
silently, though saved imported names can travel as spelling hints with cloud polish if the user
enables a cloud provider. Model downloads use the Envious Labs mirror with pinned
Hugging Face fallback. Automatic PostHog/Sentry reports include usage, app/result/timing metadata,
crash locations and a random install identifier; PostHog may derive approximate location from IP.
Automatic reports exclude audio, dictated words, entered names, file contents and keys.
Since production 315 (November 2026), referral tracking also reports bounded publisher campaign labels (source, medium,
campaign and placement) and available Google Play server click/install-start times through the same
PostHog analytics path. It does not send the raw referral string, search terms or advertising click IDs.
Earbud connection diagnostics may include a three-level peak microphone loudness bucket from the wait. Since 0.5.5 (build 405), Play referral diagnostics may include a fixed reason code describing the parser result.
The release records name no Data Safety form change for these fields.
Voluntary feedback separately sends the chosen message, optional reply email and previewed diagnostics
to Envious Labs via Sentry. Do not describe all outbound data as content-free.

## FACT: the-form-answers

Collect/share data: Yes. Encryption in transit: Yes. No app accounts. No audio collection/sharing.
The submitted handling for every selected type is not ephemeral.

| Type | Collected | Shared | Choice | Collection purposes | Sharing purposes |
|---|---|---|---|---|---|
| Email address | Yes | No | Optional | App functionality | None |
| Other in-app messages | Yes | Yes | Optional | App functionality | App functionality |
| Other user-generated content | Yes | Yes | Optional | App functionality, Analytics | App functionality |
| Approximate location | Yes | No | Required | Analytics | None |
| App interactions | Yes | No | Required | Analytics | None |
| Installed apps | Yes | No | Required | Analytics | None |
| Crash logs | Yes | No | Required | Analytics | None |
| Diagnostics | Yes | No | Required | Analytics | None |
| Device or other IDs | Yes | No | Required | Analytics | None |
| Contacts | Yes | Yes | Optional | App functionality | App functionality |

Cloud sharing is declared conservatively. PostHog/Sentry process reports for Envious Labs and are not
declared as sharing for that processor use. Installed apps covers target-app package metadata, not
a claimed full app inventory. Email and submitted feedback must not disappear from the answers.

### Contacts addition (#32, submitted November 19, 2026)

**Contacts** was added in Play Console on November 19, 2026, submitted together with production
327 (0.2.0), the first public build with Contacts import (`READ_CONTACTS`). The nine earlier types were
preserved. Contacts is collected and shared, optional, not ephemeral, for App functionality: optional
cloud polish sends saved imported names as spelling hints when the user enables a provider.

The optional deletion badge/URL was not claimed; those optional form fields were left blank. The
privacy policy provides a contact-request route. Do not substitute the old No-deletion-path statement
or promise automated deletion/retention controls the app does not implement. Families/UPI-specific
answers are blank where inapplicable. Do not enter guessed FALSE values for empty optional fields.

## FACT: the-listing-and-policy-must-agree

Distinguish local audio, optional cloud text, automatic metadata reports and voluntary feedback.
Use random installation identifier, not anonymous or no personal details. NPU is not offered.
Cloud provider charges/terms apply; no Envious Labs subscription is required.

## FACT: the-foreground-service-and-accessibility-declarations-are-separate

Both were saved with current videos. [Submitted declarations](play-listing/console-declarations.md)
own their exact choices. Update them when permissions, use, data or the prominent disclosure changes.
