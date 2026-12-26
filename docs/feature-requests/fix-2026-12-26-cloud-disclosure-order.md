# Audit P1-1 & P2-1 — Cloud Polish Disclosure Ordering, Custom-Words Disclosure & Privacy Policy Link Guard — 2026-12-26

GitHub issue: none (verified audit findings P1-1 and P2-1 from `20261226-123823-android-5h-swarm-sprint-ac86`). Tier: SMALL. Status: APPROVED (founder autopilot 2026-12-26).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code
mixed_pr: true

Detected lanes: `Code` (`app/**`) and `Docs/dev-tooling` (`docs/feature-requests/fix-2026-12-26-cloud-disclosure-order.md`). Obligations: `tests`, `visibility`, `codex-review`, `cited-symbols`, plus `hardware-uat` skipped with explicit reason below (and emulator Compose UI + light/dark visual screenshots verified by `@uat-verifier`).

**PAR rows closed:** none.

**Hardware UAT:** N — UI layout, privacy disclosure copy, and a Compose link click guard with zero heart-path, audio, ASR, model, or insertion changes; verified by JVM unit tests, Compose instrumented tests (`CloudDisclosureAndPrivacyPageDeviceTest`), and emulator light/dark visual verification.

Consolidation: `PolishCloudRungs.kt` consolidates per-provider disclosure rendering into ONE place directly above the `KeyRung.FIELD`/`KeyRung.CONNECTED` split (removing the duplicate disclosure from `ModelRung`'s bottom footer) and replaces the hardcoded `"Text is sent to your server."` on the self-hosted card with `Provider.SELF_HOSTED_POLISH.disclosure().summary` so every cloud polish surface reads from the single `Provider.disclosure()` owner.

## Preface — User Rubric

1. **Who is this user in this moment?** **Dr. Elena Vasquez** (privacy-first professional, HIPAA-adjacent) and **Priya Ramachandran** (staff SWE with internal project names and teammate spellings in her Dictionary). Thirty seconds ago they opened **Settings → AI Polish → Cloud** (or **Settings → Privacy**) to decide whether to connect their own OpenAI, Gemini, or Claude key, switch between stored cloud providers, or read the full privacy policy. Thirty seconds from now they want either an informed decision before activating cloud polish, or a calm readable link to the privacy policy even on a locked-down work-profile phone without a browser.
2. **Why would they want this?** In Priya's words: *"Tell me what leaves my phone before my key or model tap activates cloud polish, including my custom dictionary words and aliases, not hidden below the model list afterwards."* In Elena's words: *"If my work profile has no browser, tapping Read the privacy policy shouldn't crash the app; give me the address calmly."*
3. **How would they invoke it?** Voluntary: tapping a provider tile under **AI Polish → Cloud** before entering/checking an API key or selecting a model on another stored-key tile, or tapping **Read the privacy policy** on the **Privacy** screen.
4. **What app are they in?** EnviousWispr's own `SettingsActivity` (`PolishScreen` / `CloudRungs` and `PrivacyPage`).
5. **What is their natural input?** Not dictated speech; UI interactions: (a) tap Cloud → tap OpenAI/Gemini/Claude tile before entering a key; (b) paste an API key and tap Check; (c) switch to another provider tile with a stored key before picking a model; (d) open Privacy page and read `ON_DEVICE_SUMMARY`; (e) tap **Read the privacy policy** on a phone with or without an enabled browser.
6. **What does success feel like?** Directly above Rung 3 (`3 · YOUR OPENAI KEY` or `3 · KEY CONNECTED`), before typing a key, tapping `Check`, or picking a model on another connected provider, the user reads one plain sentence stating that their dictated text and up to 50 saved custom words, along with any aliases for those words, are sent to that provider. On the Privacy page, the same fact is stated plainly (covering both cloud AI providers and legacy self-hosted servers without assuming an API key), and tapping **Read the privacy policy** without a browser never crashes and displays the readable address `enviouswispr.com/privacy-policy`.
7. **What does wrong-not-broken look like?** The key check and cloud polish work mechanically, but the user only discovers after activation that their custom dictionary words and aliases (client names, codenames, imported contact names) leave the phone with every cloud polish call, quietly eroding trust.
8. **What would a power user hack around this to get?** Inspect network payloads or source code to learn whether Dictionary words and aliases are sent to OpenAI/Gemini/Claude, or manually type the website URL after the app crashes on a work-profile device.
9. **What level of control would they want?** Full visibility before opting in or switching providers: read the exact provider disclosure above Rung 3 before tapping `Check` or picking a model on another stored provider, keep the ability to stay on **This phone** or **Off**, and read the same truth on the **Privacy** screen.

### Cross-persona check

- **Dr. Elena Vasquez / Priya Ramachandran:** directly protected; see exact data scope (dictated text + up to 50 saved custom words and their aliases) above both key entry and stored-key model selection.
- **Marcus Weber / Diana Foster / Aaron Wu:** unobtrusive single calm sentence in `bodySmall`; zero extra dialogs, zero extra taps, zero friction on the cloud setup flow, and concise `Check` pill width inside `OutlinedTextField`.
- **Meera Patel / Frank Chen:** plain English with no jargon; if they stay on **This phone** they never see cloud rungs, and on **Privacy** the summary stays short and clear. No persona tension requires a toggle.

---

## 0. TL;DR

Fix verified audit findings P1-1 and P2-1 in a SMALL change across four owned production files (`Provider.kt`, `PrivacyDisclosure.kt`, `PolishCloudRungs.kt`, `PrivacyPage.kt`): consolidate `displayed.disclosure().summary` once directly above the `KeyRung.FIELD`/`KeyRung.CONNECTED` split in `CloudRungs` (and remove the duplicate disclosure from `ModelRung`'s bottom footer) so it appears visibly above both `Check` (first-time setup) and `ModelRung` (switching to another stored-key provider); update `Provider.disclosure()`, `PrivacyDisclosures.ON_DEVICE_SUMMARY`, and the self-hosted card in `PolishCloudRungs.kt` so all cloud polish disclosures accurately describe dictated text plus up to 50 saved custom words and any aliases for those words (bound to `CustomVocabularyFormatter.MAX_WORDS`, without misstating API-key requirements for legacy self-hosted); and wrap `uriHandler.openUri(PrivacyDisclosures.POLICY_URL)` in `PrivacyPage.kt` with `runCatching` and a calm `rememberSaveable` inline hint naming `enviouswispr.com/privacy-policy`.

## 1. Problem

Two verified, reproducible defects from `privacy-app-audit.md`:

1. **P1-1 (Privacy disclosure ordering and custom-words omission):**
   - In `PolishCloudRungs.kt`, `KeyRung.FIELD` (`PolishCloudRungs.kt:148-202`) renders `RungHeader`, `OutlinedTextField` (with the `Check` action), and `GetKeyLink`, with **zero** `Provider.disclosure()` text. The moment `Check` succeeds, `LaunchedEffect` (`PolishCloudRungs.kt:134-141`) calls `PolishLadder.saveAtAccept` and immediately saves the key and activates `PolishMode.PROVIDER`. Similarly, when browsing another provider tile with a stored key (`KeyRung.CONNECTED`), tapping a model row in `ModelRung` (`PolishCloudRungs.kt:235-242, 297`) immediately saves and activates that provider, while `provider.disclosure().summary` only appears BELOW the 270 dp scrollable model list (`PolishCloudRungs.kt:338-342`).
   - `Provider.disclosure()` (`Provider.kt:45-54`) says only `"Text is sent to <Provider> when this provider is used."` (and the self-hosted card at `PolishCloudRungs.kt:105` hardcodes `"Text is sent to your server."`), and `PrivacyDisclosures.ON_DEVICE_SUMMARY` (`PrivacyDisclosure.kt:13-14`) says only `"the selected text goes straight to that provider under your key"`. In reality:
     - `DictationSessionCoordinator` -> `PolishService.kt:646-654` passes the user's **dictated/transcribed text** (not a highlighted text selection) into `ProviderPolishRequest`.
     - `SessionPreferencesSource.freeze` (`SessionPreferencesSource.kt:304-307`) attaches `CustomVocabularyFormatter.render(start.terms.userTerms)` (`CustomVocabularyFormatter.kt:21-41`), which takes up to `MAX_WORDS = 50` saved custom words and appends all non-empty aliases for each included word (capped at `MAX_CHARS = 2000`), sent by ALL FOUR adapters (`OpenAiAdapter`, `GeminiAdapter`, `ClaudeAdapter`, `SelfHostedAdapter`).
     - Legacy `Provider.SELF_HOSTED_POLISH` has `requiresApiKey = false` (`Provider.kt:28`, `SelfHostedAdapter.kt:16-17`), so claiming every cloud destination requires `"your key"` is inaccurate.
2. **P2-1 (Uncaught `openUri` crash on `PrivacyPage`):**
   - `PrivacyPage.kt:74-76` calls `uriHandler.openUri(PrivacyDisclosures.POLICY_URL)` directly inside `FilledTonalButton`'s `onClick` with no error handling. On a work-profile, kiosk, or minimal Android 13+ device without an enabled HTTP browser, Compose's `AndroidUriHandler` (external) throws `IllegalArgumentException` (wrapping `ActivityNotFoundException` (external)) uncaught on the main thread and crashes `SettingsActivity`.

## 2. Goals & non-goals

### 2.1 Goals
- Render `displayed.disclosure().summary` once directly above the `when (PolishLadder.keyRung(displayed, settings))` split in `PolishCloudRungs.kt` (so it appears above `KeyRung.FIELD` before `Check` is tapped AND above `KeyRung.CONNECTED` / `ModelRung` before a model row is tapped on another stored-key tile), and remove the redundant footer copy from `ModelRung`.
- Consolidate the legacy self-hosted card (`PolishCloudRungs.kt:105`) onto `Provider.SELF_HOSTED_POLISH.disclosure().summary`.
- Update all four arms of `Provider.disclosure()` and `PrivacyDisclosures.ON_DEVICE_SUMMARY` to state clearly, with zero em/en dashes, that the user's dictated text and up to 50 saved custom words, along with any aliases for those words, are sent to the chosen provider or configured self-hosted endpoint/server (bound by unit test to `CustomVocabularyFormatter.MAX_WORDS`).
- Guard `uriHandler.openUri(PrivacyDisclosures.POLICY_URL)` directly inside `PrivacyPage.kt` via `runCatching` and show a calm inline `rememberSaveable` hint (`PrivacyDisclosures.POLICY_UNAVAILABLE_HINT`) naming `enviouswispr.com/privacy-policy` when no browser can handle the link, clearing the hint if a later tap succeeds.
- Prove wording, bounds, visual ordering (above `Check` and above model selection on `PolishScreen`), and `PrivacyPage` link error handling with JVM unit tests and `CloudDisclosureAndPrivacyPageDeviceTest`.

### 2.2 Non-goals
- No changes outside this task's exclusive file ownership: do not touch `ProviderConfigurationRepository.kt`, `AndroidKeystoreSecretStore.kt`, `HttpProviderTransport.kt`, `ProviderModelDiscoveryClient.kt`, `PolishScreen.kt`, `PolishLadder.kt`, `CustomVocabularyFormatter.kt`, `ProviderPolishPrompt.kt`, or `docs/play-data-safety-answers.md` (already updated for custom words and tracked separately under audit `P2-7`).
- No new helper wrapper in `PrivacyPage.kt` (the 1-line `runCatching` lives directly on the button's `onClick` and is tested on the real button via `LocalUriHandler`).
- No new confirmation dialog or modal gate before `Check`, and no change to `keyPill`'s `"Check"`/`"Retry"` labels inside `OutlinedTextField`'s `trailingIcon` (a long label like `"Check and turn on"` steals half the single-line key input width on 360 dp phones and edits unowned `PolishLadder.kt`).
- No change to `PrivacyPage` signature or `AppShell.kt` routing, and no change to `"Read the privacy policy"` button text referenced by `SettingsSearchCatalog.kt:756`.

## 2.5 Grounding brief — MANDATORY before §3

### 1. Trace producer → owner → consumer, end to end

- **Custom-vocabulary outbound path (proven via `git grep -n 'customVocabulary' app/`):**
  - `SessionPreferencesSource.kt:195-201` collects `CustomTermRepository` user terms (`userTerms`) -> `SessionPreferencesSource.kt:304-307` calls `CustomVocabularyFormatter.render(start.terms.userTerms)` (takes top `MAX_WORDS = 50` sorted by `priority DESC, spelling ASC`, then appends all non-empty aliases for each included word as `(may be misheard as: ...)`, capped at `MAX_CHARS = 2000`) -> stored on `PolishPolicy.Cloud.customVocabulary` (`PolishPolicy.kt:51,78,115`) -> passed across AIDL into `PolishService.kt:646-654` with the dictated transcript (`request.prompt`) -> consumed by ALL FOUR adapters:
    - `OpenAiAdapter.kt:35` (`ProviderPolishPrompt.systemInstruction(request.prompt, request.customVocabulary)`)
    - `GeminiAdapter.kt:32` (`ProviderPolishPrompt.systemInstruction(request.prompt, request.customVocabulary)`)
    - `ClaudeAdapter.kt:26` (`ProviderPolishPrompt.systemInstruction(request.prompt, request.customVocabulary)`)
    - `SelfHostedAdapter.kt:29` (`ProviderPolishPrompt.systemInstruction(request.prompt, request.customVocabulary)`)
  - Verified negative: Android does NOT send the active app name to any cloud polish adapter (`ProviderPolishRequest.kt:18-26` has no app-name field), and only `OpenAiAdapter.kt:35` sends `"store":false`. Disclosure copy therefore must NOT claim active-app-name sending or universal `store: false`.
- **Disclosure rendering path (proven via `git grep -n 'disclosure()\|PrivacyDisclosures\|CloudRungs' app/`):**
  - `Provider.kt:45-54` (`Provider.disclosure()`) -> currently only `PolishCloudRungs.kt:340` (`ModelRung`, below a 270 dp scrollable model list inside `KeyRung.CONNECTED`). `KeyRung.FIELD` (`PolishCloudRungs.kt:148-202`) never calls `disclosure()`. `PolishCloudRungs.kt:105` (self-hosted card) hardcodes `"Text is sent to your server."`.
  - `PrivacyDisclosure.kt:8-49` (`PrivacyDisclosures`) -> `PrivacyPage.kt:35,46,56,61,70,74` and `DictionaryScreen.kt:1209` (`CONTACTS_IMPORT`).
- **UI vocabulary for dictionary terms (proven via `git grep -n -i 'alias' app/src/main/java/com/envi/wispr/ui/DictionaryScreen.kt`):**
  - `DictionaryScreen.kt:319,863,923,1100` calls them `"aliases"` (`"1 alias"`, `"$aliasCount aliases"`, `"optional aliases"`, `"Misspelling or alias"`), and `PrivacyDisclosures.CONTACTS_IMPORT` calls saved entries `"saved custom words"`.
- **Privacy policy link path (proven via `git grep -n 'openUri' app/`):**
  - Only one `openUri` call exists in `app/src/main`: `PrivacyPage.kt:74` (`FilledTonalButton(onClick = { uriHandler.openUri(PrivacyDisclosures.POLICY_URL) })`).

### 2. Find the existing authority before proposing one

- **Per-provider disclosure owner:** `Provider.disclosure()` in `app/src/main/java/com/envi/wispr/providers/Provider.kt` (exhaustive `when (this)` with no `else`, pinned by `ProviderDisclosureTest`).
- **Privacy page copy owner:** `PrivacyDisclosures` in `app/src/main/java/com/envi/wispr/privacy/PrivacyDisclosure.kt` (pinned by `PrivacyPageSentencesTest`).
- **Inline link-unavailable UI pattern:** `WhatsNewPage` (`app/src/main/java/com/envi/wispr/ui/SettingsPages.kt:80,89,101-103`) keeps a `rememberSaveable` boolean (`playUnavailable`), runs a `runCatching`-guarded launcher (`PlayStoreLink.open`), and renders a calm `bodySmall` `onSurfaceVariant` line beneath the button when unavailable. `GetKeyLink` (`PolishCloudRungs.kt:355-380`) likewise wraps `ACTION_VIEW` in `runCatching` and keeps the readable domain visible in text.

### 3. Read prior attempts and live direction

- `#81` / `#94` / `#97` / `#103` established the 4-rung AI Polish Ladder (`PolishScreen.kt`, `PolishCloudRungs.kt`, `PolishLadder.kt`), auto-saving on accepted `Check`, and keeping `GetKeyLink` with a visible domain fallback.
- `#308` established `Provider.disclosure()` and `PrivacyDisclosures` as the privacy enforcers binding `docs/play-data-safety-answers.md` and `CLAUDE.md` § Privacy.
- `#32` added `PrivacyDisclosures.CONTACTS_IMPORT` mentioning top saved custom words sent as spelling hints to cloud polish, and `docs/play-data-safety-answers.md` was updated accordingly, but `Provider.disclosure()` and `PrivacyDisclosures.ON_DEVICE_SUMMARY` were missed in that sweep.
- macOS catalog (`catalog.db` `cloud-polish`) already discloses custom words alongside transcribed text on the AI Polish settings screen (macOS also mentions active app name and `store: false` where applicable; Android keeps copy truthful to Android's actual payload).
- No settled decision prevents showing `Provider.disclosure().summary` above the `KeyRung` split in `PolishCloudRungs.kt` or guarding `PrivacyPage`'s `openUri`.

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

- **UI process only:** All edited files run in the main UI process (`SettingsActivity`). No AIDL, `:audio`, `:asr`, `:polish`, Room, or Keystore persistence paths change.
- **Configuration change / rotation (`PolishCloudRungs.kt` vs `PrivacyPage.kt`):**
  - `displayed.disclosure().summary` is derived purely from `displayed: Provider`, which derives from `rememberSaveable` `browsedName` and persisted `settings`; it survives rotation automatically with zero new state.
  - `policyUnavailableCount` in `PrivacyPage.kt` uses `rememberSaveable { mutableIntStateOf(0) }` (single independent counter, no paired non-saveable state), so rotating the phone while reading `enviouswispr.com/privacy-policy` keeps the hint visible, repeated failed taps re-trigger `BringIntoViewRequester`, and leaving `PrivacyPage` disposes it cleanly.
- **Activation ordering across cloud paths:** Placing `displayed.disclosure().summary` ONCE directly above `when (PolishLadder.keyRung(displayed, settings))` ensures the user sees the destination and data scope BEFORE tapping `Check` in `KeyRung.FIELD` AND BEFORE tapping any model card to switch/activate another stored-key provider in `KeyRung.CONNECTED`.

### 5. Prove the high-risk premises

- **Existing tests reading `Provider.disclosure()` or `PrivacyDisclosures`:**
  - `ProviderDisclosureTest.kt:27-36` asserts exact strings for all 4 providers (updated here).
  - `ProviderConfigurationValidatorTest.kt:118-120` asserts `networkRequired`, `GEMINI` summary contains `"Google Gemini"`, and `SELF_HOSTED_POLISH` summary contains `"self-hosted"` — all preserved by the new wording.
  - `PrivacyPageSentencesTest.kt:14-20` asserts exact `ON_DEVICE_SUMMARY` (updated here).
  - `PolishScreenLayoutTest.kt:21` asserts the 6 declared function names in `PolishCloudRungs.kt` (`CloudRungs`, `ModelRung`, `GetKeyLink`, `keyPlaceholder`, `ProviderTileButton`, `CheckGlyph`) appear once there and nowhere else — preserved (no function moved or duplicated).
  - `TriggerNameTest.kt:26` reads `ui/PrivacyPage.kt` and forbids `"right button"` — preserved.
  - `SettingsSearchCatalog.kt:756` references `sectionHint = "Read the privacy policy"` — button text preserved verbatim.
- **Negative grep:** `git grep -n 'Text is sent to your server' app/` returned only `PolishCloudRungs.kt:105` (zero test assertions depend on the old hardcoded literal).

## 3. Design

1. **`app/src/main/java/com/envi/wispr/providers/Provider.kt` (ONLY `disclosure()` copy):**
   Update the four exhaustive `when (this)` arms in `Provider.disclosure()`:
   - `Provider.OPENAI -> "Your dictated text and up to 50 saved custom words, along with any aliases for those words, are sent to OpenAI when this provider is used."`
   - `Provider.GEMINI -> "Your dictated text and up to 50 saved custom words, along with any aliases for those words, are sent to Google Gemini when this provider is used."`
   - `Provider.CLAUDE -> "Your dictated text and up to 50 saved custom words, along with any aliases for those words, are sent to Anthropic Claude when this provider is used."`
   - `Provider.SELF_HOSTED_POLISH -> "Your dictated text and up to 50 saved custom words, along with any aliases for those words, are sent to the configured self-hosted endpoint when used."`
   Zero em/en dashes; accurately scopes 50 to `CustomVocabularyFormatter.MAX_WORDS` while naming aliases for those words; describes dictated text rather than a text selection; preserves `"Google Gemini"` and `"self-hosted"` for `ProviderConfigurationValidatorTest`; keeps `when (this)` exhaustive with no `else`.

2. **`app/src/main/java/com/envi/wispr/privacy/PrivacyDisclosure.kt`:**
   - Update `ON_DEVICE_SUMMARY`:
     `"Your voice stays on this phone. Audio never leaves it. Your dictated words stay here too, unless you connect a cloud AI provider or self-hosted server for polish; then your dictated text and up to 50 saved custom words, along with any aliases for those words, go straight to that provider or server."`
     Accurately covers both API-key providers and keyless legacy self-hosted endpoints, scopes 50 to saved custom words plus their aliases, and matches `DictionaryScreen`'s live terminology.
   - Add `const val POLICY_UNAVAILABLE_HINT = "Could not open a browser on this phone. Read the policy at enviouswispr.com/privacy-policy."` right below `POLICY_URL` so both `PrivacyPage` and `PrivacyPageSentencesTest` share one owner.

3. **`app/src/main/java/com/envi/wispr/ui/PolishCloudRungs.kt`:**
   - Render `displayed.disclosure().summary` ONCE directly above `when (PolishLadder.keyRung(displayed, settings))` (`PolishCloudRungs.kt:147`), using `Text(displayed.disclosure().summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)`.
     - Covers BOTH `KeyRung.FIELD` (visibly above Rung 3's header, `OutlinedTextField`, and `Check` BEFORE `Check` is tapped, and remains visible above the field when the soft keyboard opens) AND `KeyRung.CONNECTED` (visibly above `3 · KEY CONNECTED` and `4 · MODEL` BEFORE tapping a model activates another stored-key provider).
     - Inside `KeyRung.FIELD`, directly beneath `RungHeader("3 · YOUR ${name.uppercase()} KEY", error = failed)` and above `OutlinedTextField` (so it stays visible on retry as well as initial entry), render one calm sentence explaining the activation consequence of `Check`: `"When an accepted key and a model are saved, cloud polish turns on."` (`style = MaterialTheme.typography.bodySmall`, `color = MaterialTheme.colorScheme.onSurfaceVariant`).
     - Remove `${provider.disclosure().summary}` from `ModelRung`'s bottom footer (`PolishCloudRungs.kt:340`), leaving `"C cost · S speed · A accuracy."` beside `Refresh` — eliminates duplicate rendering and cuts redundant prose below the 270 dp list.
     - **Alternative rejected:** keeping a second copy in `ModelRung`'s footer or placing disclosure below `GetKeyLink`. Consolidating once above the `KeyRung` split gives one owner, zero duplication, and strictly precedes every activation control inside `CloudRungs`.
   - Replace the hardcoded `"Text is sent to your server."` in the self-hosted card (`PolishCloudRungs.kt:105`) with `Provider.SELF_HOSTED_POLISH.disclosure().summary`.

4. **`app/src/main/java/com/envi/wispr/ui/PrivacyPage.kt`:**
   - Inside `PrivacyPage(showDetailedLog: Boolean)`:
     - Hold `var policyUnavailableCount by rememberSaveable { mutableIntStateOf(0) }`.
     - In `FilledTonalButton`'s `onClick`: `val opened = runCatching { uriHandler.openUri(PrivacyDisclosures.POLICY_URL) }.isSuccess; policyUnavailableCount = if (opened) 0 else policyUnavailableCount + 1`.
     - Below the button, when `policyUnavailableCount > 0`, attach a `BringIntoViewRequester` and call `bringIntoView()` after `withFrameNanos { }` inside `LaunchedEffect(policyUnavailableCount)` on `Text(PrivacyDisclosures.POLICY_UNAVAILABLE_HINT, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)` so a failed tap at the bottom of a narrow screen scrolls the full address into view without requiring an extra user scroll.
     - **Alternatives rejected:** (a) adding a separate wrapper helper and duplicate JVM test (unneeded indirection; testing the real `PrivacyPage` button via `LocalUriHandler` exercises the real composable click path directly); (b) using `Toast.makeText` alone (disappears before the user can read or type `enviouswispr.com/privacy-policy`, unlike `WhatsNewPage`'s inline `bodySmall` hint).

## 3b. MANDATORY for placement-affecting plans — ownership justification

No new placement, helper class, or coordinator is introduced: disclosure text stays on `Provider.disclosure()` and `PrivacyDisclosures`, cloud setup disclosure renders once above the `KeyRung` split in `PolishCloudRungs.kt`, and privacy-policy link error handling stays inline inside `PrivacyPage.kt`.

## 4. MANDATORY — contract deltas

- `Provider.disclosure().summary`: now explicitly discloses dictated text plus up to 50 saved custom words and any aliases for those words across all four `Provider` entries; `networkRequired` and `apiKeyStoredEncrypted` are unchanged.
- `PrivacyDisclosures.ON_DEVICE_SUMMARY`: now discloses dictated text plus up to 50 saved custom words and any aliases for those words, covering both cloud AI providers and legacy self-hosted servers without implying every destination requires an API key.
- `PrivacyDisclosures.POLICY_UNAVAILABLE_HINT`: new constant holding the calm fallback text naming `enviouswispr.com/privacy-policy`.
- `CloudRungs`: renders `displayed.disclosure().summary` once above the `KeyRung` split (removing it from `ModelRung`'s footer) and renders `Provider.SELF_HOSTED_POLISH.disclosure().summary` on the legacy self-hosted card.
- `PrivacyPage`: catches any throw from `uriHandler.openUri(PrivacyDisclosures.POLICY_URL)` and updates `policyUnavailableCount` to show (and bring into view via `BringIntoViewRequester`) or clear `PrivacyDisclosures.POLICY_UNAVAILABLE_HINT`.

## 5. MANDATORY — end-to-end state and lifecycle audit

- **Providers in `Provider.entries` (`Provider.kt:4-9`):** enumerated all 4 (`OPENAI`, `GEMINI`, `CLAUDE`, `SELF_HOSTED_POLISH`); all 4 updated in exhaustive `when (this)` and all 4 rendered via `disclosure().summary` in `PolishCloudRungs.kt`.
- **Cloud rung states (`KeyRung` in `PolishLadder.kt:58`):** enumerated both (`FIELD`, `CONNECTED`): one shared `Text(displayed.disclosure().summary, ...)` directly above the `when` covers both `FIELD` (above `Check`) and `CONNECTED` (above `ModelRung`). Self-hosted configured card renders `Provider.SELF_HOSTED_POLISH.disclosure().summary`.
- **Policy link states (`PrivacyPage.kt`):** enumerated both (`policyUnavailableCount == 0` initial / after successful open; `policyUnavailableCount > 0` after throwing `openUri`). Survives rotation via `rememberSaveable`, brings the hint fully into view after placement via `BringIntoViewRequester`, and clears when leaving `PrivacyPage` or upon a subsequent successful tap.
- **Process death / background / async boundaries:** enumerated, none found (pure synchronous Compose rendering and click handler on the UI process; no coroutines, binders, or background I/O added).

## 6. MANDATORY — downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| `Provider.disclosure().summary` | `PolishCloudRungs.kt` (`CloudRungs` above `KeyRung` split) | Not shown in `FIELD`; shown below 270 dp list in `ModelRung` | Shown once above `FIELD` (`Check`) and `CONNECTED` (`ModelRung`); removed from `ModelRung` footer | Yes | `CloudDisclosureAndPrivacyPageDeviceTest` |
| `Provider.disclosure().summary` | `PolishCloudRungs.kt` (self-hosted card) | Hardcoded `"Text is sent to your server."` | Renders `Provider.SELF_HOSTED_POLISH.disclosure().summary` | Yes | `CloudDisclosureAndPrivacyPageDeviceTest` |
| `Provider.disclosure().summary` | `ProviderConfigurationValidatorTest.kt` | Asserts `"Google Gemini"` and `"self-hosted"` | Passes unchanged | No | `ProviderConfigurationValidatorTest` |
| `Provider.disclosure().summary` | `ProviderDisclosureTest.kt` | Pins old literal strings | Pins new strings + `MAX_WORDS == 50` + no dashes | Yes | `ProviderDisclosureTest` |
| `PrivacyDisclosures.ON_DEVICE_SUMMARY` | `PrivacyPage.kt` | Renders constant verbatim | Automatically renders updated copy | No | `PrivacyPageSentencesTest`, `CloudDisclosureAndPrivacyPageDeviceTest` |
| `PrivacyDisclosures.POLICY_UNAVAILABLE_HINT` | `PrivacyPage.kt` | Uncaught `openUri` crash | Shows calm hint on failure, clears on success | Yes | `PrivacyPageSentencesTest`, `CloudDisclosureAndPrivacyPageDeviceTest` |

## 7. MANDATORY — failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| No browser / activity cannot open `POLICY_URL` | `UriHandler` (external) `openUri` throws `IllegalArgumentException` / `ActivityNotFoundException` (external) / `SecurityException` | `PrivacyPage` button `onClick` | Calm inline hint below button: `"Could not open a browser on this phone. Read the policy at enviouswispr.com/privacy-policy."` | None (ephemeral `rememberSaveable`) | User can tap button again after enabling a browser, or type the visible URL |
| User taps `Check` with invalid key | `ProviderModelDiscoveryClient` | `CloudRungs` (`KeyRung.FIELD`) | Disclosure remains visible above Rung 3 while error supporting text appears on field | Nothing saved | User edits key and taps `Retry` |
| User switches provider tiles in `CloudRungs` | `onPickTile` | `CloudRungs` | Disclosure updates immediately above Rung 3 to the newly selected provider's `disclosure().summary` | None until `Check` succeeds or model row is tapped | N/A |

## 8. MANDATORY — caller-visible signals audit

- `policyUnavailableCount` (`PrivacyPage.kt`): `0` means either the button has not been tapped or the most recent tap opened a handler without throwing; `> 0` means the most recent tap threw, the fallback URL hint stays visible, and each new failure re-triggers `BringIntoViewRequester`.
- `displayed` (`CloudRungs`): null hides Rung 3 and its disclosure; non-null selects the exact `Provider.disclosure().summary` rendered above the `KeyRung` split.

## 9. MANDATORY — fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| `uriHandler.openUri` throws | `PrivacyDisclosures.POLICY_UNAVAILABLE_HINT` | `PrivacyDisclosure.kt` | Single owner of Privacy page copy, pinned beside `POLICY_URL` in `PrivacyPageSentencesTest` | Literal string naming `enviouswispr.com/privacy-policy` with zero em/en dashes | N/A (compile-time constant) | `PrivacyPage` |

## 10. File-by-file changes

Production files (exclusive ownership):
- `app/src/main/java/com/envi/wispr/providers/Provider.kt` (update `disclosure()` summary arms only)
- `app/src/main/java/com/envi/wispr/privacy/PrivacyDisclosure.kt` (update `ON_DEVICE_SUMMARY`, add `POLICY_UNAVAILABLE_HINT`)
- `app/src/main/java/com/envi/wispr/ui/PolishCloudRungs.kt` (render `displayed.disclosure().summary` once above the `KeyRung` split; explain `"When an accepted key and a model are saved, cloud polish turns on."` above the key field inside `KeyRung.FIELD`; remove duplicate disclosure from `ModelRung` footer; use `Provider.SELF_HOSTED_POLISH.disclosure().summary` on self-hosted card)
- `app/src/main/java/com/envi/wispr/ui/PrivacyPage.kt` (wrap `uriHandler.openUri(PrivacyDisclosures.POLICY_URL)` in `runCatching`, track `policyUnavailableCount` with `rememberSaveable`, render `PrivacyDisclosures.POLICY_UNAVAILABLE_HINT` with `BringIntoViewRequester` when unavailable)

Tests and plan:
- `app/src/test/java/com/envi/wispr/providers/ProviderDisclosureTest.kt` (update literal summaries, bind to `CustomVocabularyFormatter.MAX_WORDS`, assert zero em/en dashes)
- `app/src/test/java/com/envi/wispr/privacy/PrivacyPageSentencesTest.kt` (update `ON_DEVICE_SUMMARY` literal, bind to `CustomVocabularyFormatter.MAX_WORDS`, pin `POLICY_UNAVAILABLE_HINT`, assert zero em/en dashes across all constants)
- `app/src/androidTest/java/com/envi/wispr/ui/CloudDisclosureAndPrivacyPageDeviceTest.kt` (Compose UI tests driving real `PolishScreen` and `PrivacyPage` as detailed in §11)
- `docs/feature-requests/fix-2026-12-26-cloud-disclosure-order.md`

## 11. Testing

1. **Class of every new/updated test:**
   - `ProviderDisclosureTest`: **Product Outcome** (when this fails, a user enabling cloud polish reads an inaccurate disclosure or one missing custom words/aliases, or breaks `GR-NO-DASHES`) + **Drift Guard** (`bothProviderTablesHaveNoElse` and `MAX_WORDS` binding).
   - `PrivacyPageSentencesTest`: **Product Outcome** (when this fails, the Privacy page misstates the cloud-polish boundary or displays em/en dashes, or omits the policy URL in the fallback hint).
   - `CloudDisclosureAndPrivacyPageDeviceTest`: **Product Outcome** (when this fails, a user selecting OpenAI, Gemini, or Claude in Cloud setup sees no disclosure above `Check` before auto-save, sees no disclosure above model selection when switching stored-key providers, sees stale self-hosted card text, or hits an uncaught crash tapping **Read the privacy policy** without a browser).
2. **What revert would turn each test red?**
   - Removing `Text(displayed.disclosure().summary, ...)` above the `KeyRung` split OR moving it below `Check` turns `cloudKeyFieldShowsProviderDisclosureAboveCheckBeforeSaving` red (via both visibility and `disclosure.boundsInRoot.bottom <= check.boundsInRoot.top`).
   - Moving the disclosure back below `ModelRung`'s model list turns `browsingAnotherStoredProviderShowsDisclosureAboveModelSelection` red (via `disclosure.boundsInRoot.bottom <= modelRow.boundsInRoot.top`).
   - Reverting `Provider.SELF_HOSTED_POLISH.disclosure().summary` to `"Text is sent to your server."` turns the self-hosted card check red.
   - Reverting `Provider.disclosure()` or `PrivacyDisclosures.ON_DEVICE_SUMMARY` (or changing `CustomVocabularyFormatter.MAX_WORDS`) turns `ProviderDisclosureTest` and `PrivacyPageSentencesTest` red.
   - Removing `runCatching` or the inline hint in `PrivacyPage.kt` turns `privacyPageShowsCalmHintWhenBrowserCannotOpenPolicyUrl` red.
3. **What is deliberately NOT tested, and why?**
   - Live HTTP calls to OpenAI/Gemini/Claude or real browser launch: already covered by `ProviderPolishClientTest` and out of scope for UI disclosure ordering / fallback handling.
   - Physical S26 dictation: no heart-path or dictation-pipeline code changes.

### 11.1 Hardware UAT spec

Not required (`Hardware UAT: N` in Preface). `@uat-verifier` runs `:app:assembleDebug`, `:app:assembleDebugAndroidTest`, `CloudDisclosureAndPrivacyPageDeviceTest`, and captures light/dark emulator screenshots of `KeyRung.FIELD` showing the disclosure above the key field before `Check` and of `PrivacyPage`.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `ProviderDisclosureTest` | Product Outcome / Drift Guard | All 4 provider disclosures name dictated text + up to 50 saved custom words and their aliases, match `MAX_WORDS`, contain no em/en dashes, stay exhaustive | Revert `Provider.kt` wording or change `CustomVocabularyFormatter.MAX_WORDS` |
| `PrivacyPageSentencesTest` | Product Outcome | `ON_DEVICE_SUMMARY` names dictated text + up to 50 saved custom words and their aliases for cloud providers or self-hosted servers, `POLICY_UNAVAILABLE_HINT` names `enviouswispr.com/privacy-policy`, no em/en dashes | Revert `PrivacyDisclosure.kt` wording or change `CustomVocabularyFormatter.MAX_WORDS` |
| `CloudDisclosureAndPrivacyPageDeviceTest` | Product Outcome | Drives production `PolishScreen`: (a) for all 3 cloud tiles in `KeyRung.FIELD`, disclosure and `"When an accepted key and a model are saved, cloud polish turns on."` are displayed ABOVE `Check` (`boundsInRoot.bottom <= checkBounds.top`, `checkCount == 0`, `saveCount == 0`), and entering a fixture key keeps both above enabled `Check` before accepted listing triggers `onSave`; (b) browsing another stored-key tile (`KeyRung.CONNECTED`) displays its disclosure ABOVE the selectable model row (`boundsInRoot.bottom <= modelRowBounds.top`); (c) self-hosted card displays `Provider.SELF_HOSTED_POLISH.disclosure().summary`; (d) `PrivacyPage` catches throwing `LocalUriHandler`, displays `POLICY_UNAVAILABLE_HINT`, and clears it on a subsequent successful tap | Remove or move disclosure/activation note below `Check`/model list, revert self-hosted card text, or remove `runCatching`/hint in `PrivacyPage.kt` |
| `PolishScreenLayoutTest` & `TriggerNameTest` | Drift Guard / Product Outcome | File layout and user-facing naming invariants remain intact | Move composable across files or introduce forbidden phrasing |

## 12. Blast radius & rollback

- **Modules touched:** `:app` only (`providers/Provider.kt`, `privacy/PrivacyDisclosure.kt`, `ui/PolishCloudRungs.kt`, `ui/PrivacyPage.kt`, plus JVM and Compose UI tests).
- **Deliberately NOT touched:** `:llama-android`, `:mnn-android`, `:accelerator-benchmark`, `ProviderConfigurationRepository.kt`, `AndroidKeystoreSecretStore.kt`, `HttpProviderTransport.kt`, `ProviderModelDiscoveryClient.kt`, `PolishScreen.kt`, `PolishLadder.kt`, `AppShell.kt`, `DictationSessionCoordinator.kt`, Room schemas, AIDL, manifest.
- **Exact rollback:** `git revert <commit-sha>` cleanly restores all four files and tests with zero migration or persisted-state impact.

## 13. Ship criteria specific to THIS change

**Target:** Pass if `Provider.disclosure().summary` renders above the `KeyRung` split (above `Check` in `KeyRung.FIELD` and above model selection in `KeyRung.CONNECTED`), `Provider.disclosure()` and `PrivacyDisclosures.ON_DEVICE_SUMMARY` both state dictated text and up to 50 saved custom words with their aliases bound to `CustomVocabularyFormatter.MAX_WORDS`, `PrivacyPage` catches throwing `UriHandler` (external) `openUri` and shows `PrivacyDisclosures.POLICY_UNAVAILABLE_HINT`, and `scripts/measure-tests.sh` reports 0 failures/errors/skips | Verify: `scripts/measure-tests.sh`

- [ ] Selecting OpenAI, Gemini, or Claude in **AI Polish → Cloud** (with no stored key) shows that provider's updated disclosure sentence visibly above Rung 3 and `Check`, in both light and dark themes.
- [ ] Switching to another stored-key cloud tile shows that provider's disclosure above the model list before a model tap activates it.
- [ ] **Settings → Privacy** states that cloud polish sends dictated text and up to 50 saved custom words with their aliases to the chosen provider or self-hosted server, and tapping **Read the privacy policy** with no browser shows `"Could not open a browser on this phone. Read the policy at enviouswispr.com/privacy-policy."` without crashing.

## 13b. Known limits

- **Saved-provider reactivation from `Off` / `This phone` (`PolishScreen.kt` — routed follow-up):** Tapping `Cloud` in Rung 1 when a provider (including legacy self-hosted) is already saved immediately calls `onSetMode(PolishMode.PROVIDER)` (`PolishLadder.cloudTap` -> `CloudTap.ACTIVATE`) and displays `CloudRungs` (where the disclosure now appears immediately at the top above `3 · KEY CONNECTED` or on the self-hosted card). Showing a cloud disclosure before reactivation on `Off` or `This phone` requires modifying `PolishScreen.kt` (outside this PR's exclusive file ownership); routed to `@coordinator` for the `PolishScreen.kt` owner as a follow-up (relevant primarily to upgrade users who saved a provider on an older build before this disclosure existed).
- **`Check` / `Retry` pill wording (`PolishLadder.kt`):** Kept concise inside `OutlinedTextField`'s `trailingIcon` (outside this PR's exclusive file ownership); the activation consequence is stated explicitly above the key field inside `KeyRung.FIELD` (`"When an accepted key and a model are saved, cloud polish turns on."`) and remains visible on retry.
- **`docs/play-data-safety-answers.md:10-11` and website privacy policy (routed follow-up):** Outside this PR's exclusive file ownership; routed to `@coordinator` / `P2-7` docs cleanup handoff to update lines 10-11 to `"Optional cloud polish sends dictated text and up to 50 saved custom words, along with their aliases, directly to the chosen provider or configured self-hosted server."` (the website policy lives in the separate `EnviousWispr` repo).
- **`CustomVocabularyFormatter.MAX_CHARS = 2000`:** Fewer than 50 words may be sent when entries are unusually long; `"up to 50"` remains strictly truthful in all cases.
- **Non-throwing broken browser:** If an installed browser accepts `ACTION_VIEW` without throwing, `openUri` returns normally; only throwing launch failures display `POLICY_UNAVAILABLE_HINT`.

## 14. Open questions

none.

## 15. Related

- Audit report: `privacy-app-audit.md` sections P1-1 and P2-1 (`20261226-123823-android-5h-swarm-sprint-ac86`).
- Prior plans/issues: `#32` (Contacts import), `#81` (AI Polish ladder), `#97` (`GetKeyLink` domain fallback), `#308` (`Provider.disclosure()` and `PrivacyDisclosures`), `docs/play-data-safety-answers.md`.
