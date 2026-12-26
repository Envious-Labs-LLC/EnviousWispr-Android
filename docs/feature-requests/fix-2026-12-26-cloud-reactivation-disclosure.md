# Fix — Cloud Polish Reactivation Disclosure & Play Data Safety Copy — 2026-12-26

GitHub issue: none (routed follow-ups from PR #704 / audit finding P1-1 in `20261226-123823-android-5h-swarm-sprint-ac86`). Tier: SMALL. Status: APPROVED (founder autopilot 2026-12-26).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code
mixed_pr: true

Detected lanes: `Code` (`app/**`) and `Docs/dev-tooling` (`docs/play-data-safety-answers.md`, `docs/feature-requests/fix-2026-12-26-cloud-reactivation-disclosure.md`). Obligations: `tests`, `codex-review`, `cited-symbols`, plus `hardware-uat` skipped with explicit reason below (and Compose UI + real `SettingsActivity` / `ProviderConfigurationRepository` instrumented tests + light/dark emulator screenshot verification executed by `@uat-verifier`).

**PAR rows closed:** none.

**Hardware UAT:** N — UI confirmation dialog on `PolishScreen` and Play Data Safety documentation alignment with zero heart-path, audio, ASR, model, or insertion changes; verified by JVM unit tests, Compose instrumented tests (`CloudReactivationDialogDeviceTest` and `PolishCloudReactivationSettingsDeviceTest`), and emulator light/dark visual verification.

Consolidation: consolidates Rung 1 Cloud tap routing onto the existing `CloudTap` enum and `PolishLadder.cloudTap` (`ALREADY_ACTIVE`, `CONFIRM_REACTIVATION`, `SETUP`) instead of adding a parallel action hierarchy, and reuses the single `Provider.disclosure()` owner in `PolishScreen.kt` so all four `Provider` arms automatically inherit PR #704's updated payload wording with zero merge conflict.

## Preface — User Rubric

1. **Who is this user in this moment?** **Dr. Elena Vasquez** (privacy-first professional, HIPAA-adjacent) and **Priya Ramachandran** (staff SWE with internal codenames and teammate spellings in her Dictionary). Thirty seconds ago they upgraded EnviousWispr or returned to **Settings -> AI Polish** while on **This phone** or **Off**, with a previously saved cloud provider (OpenAI, Gemini, Claude, or a legacy self-hosted server). Thirty seconds from now they want to decide deliberately whether to re-enable cloud polish after reading what leaves the phone, or cancel without activating it.
2. **Why would they want this?** In Elena's words: *"If I previously connected a cloud provider and switched back to on-device polish, tapping Cloud later should remind me what gets sent off my phone and let me confirm before turning cloud polish back on."*
3. **How would they invoke it?** Voluntary: tapping the **Cloud** radio button in Rung 1 of **AI Polish** while persisted mode is **Off** or **This phone** and a usable saved cloud provider already exists.
4. **What app are they in?** EnviousWispr's `SettingsActivity` (`PolishScreen`).
5. **What is their natural input?** UI taps (not dictated speech): (a) tap **Cloud** from **This phone** with saved OpenAI/Gemini/Claude key, read disclosure, tap **Cancel** -> stays on **This phone**; (b) tap **Cloud** from **Off** with saved provider, press Back / dismiss -> stays on **Off**; (c) tap **Cloud**, read disclosure, tap **Turn on** -> activates `PolishMode.PROVIDER` and opens `CloudRungs`; (d) tap **Cloud** from **This phone** with legacy saved self-hosted server -> sees self-hosted disclosure plus server host before confirming; (e) tap **Cloud** when already in `PolishMode.PROVIDER` -> no redundant reactivation dialog.
6. **What does success feel like?** One calm Material 3 confirmation dialog shows the saved provider's disclosure (`Provider.disclosure().summary`, plus the saved server host for endpoint-backed self-hosted configs) with explicit **Cancel** and **Turn on** buttons; cloud polish activates only after tapping **Turn on**.
7. **What does wrong-not-broken look like?** Tapping **Cloud** immediately switches persisted mode to `PolishMode.PROVIDER` before the user reads what leaves the phone (including saved custom words and aliases on upgrade builds), silently enabling off-device transmission on the next dictation.
8. **What would a power user hack around this to get?** Switch to **Off** or delete their saved key proactively because they cannot trust tapping **Cloud** not to activate immediately.
9. **What level of control would they want?** Explicit opt-in confirmation when transitioning from **Off** or **This phone** back to a saved **Cloud** configuration, with zero interruption when already on **Cloud** or when opening fresh **Cloud** setup (where `PolishCloudRungs` shows the disclosure before `Check` / model selection).

### Cross-persona check

- **Dr. Elena Vasquez / Priya Ramachandran:** strongly want disclosure before any re-activation of off-device transmission, especially after upgrades.
- **Marcus Weber / Diana Foster / Aaron Wu:** accept a single concise confirmation dialog on the infrequent switch from local/off back to cloud; no interruption when already on cloud or during dictation.
- **Meera Patel / Frank Chen:** stay on **This phone** by default and never see the dialog unless they previously configured cloud polish and re-tap **Cloud**; clear **Cancel** / **Turn on** labels avoid confusion.

---

## 0. TL;DR

PR #704 placed `Provider.disclosure()` above `Check` and model selection inside `PolishCloudRungs.kt`, leaving one activation path unguarded in `PolishScreen.kt`: tapping **Cloud** in Rung 1 when a usable provider (API-key provider or legacy self-hosted server) is already saved while mode is `PolishMode.OFF` or `PolishMode.OFFLINE_S1` immediately called `onSetMode(PolishMode.PROVIDER)` without showing the disclosure first. This SMALL fix evolves `CloudTap` into `{ ALREADY_ACTIVE, CONFIRM_REACTIVATION, SETUP }`, gates reactivation in `PolishScreen.kt` behind a Material 3 confirmation dialog displaying `Provider.disclosure().summary` (plus `Server: <host>` for endpoint-backed providers) with explicit **Cancel** / **Turn on** actions, and aligns `docs/play-data-safety-answers.md` lines 10-11 while staying merge-clean alongside PR #704 and PR #707. Final Play-release acceptance requires PR #704 (`Provider.kt`) merged alongside this PR so the dialog displays the full dictated text + up to 50 custom words + aliases payload wording.

## 1. Problem

1. In `app/src/main/java/com/envi/wispr/ui/PolishScreen.kt:182` (before this fix), tapping **Cloud** when `PolishLadder.cloudTap(settings)` returned `CloudTap.ACTIVATE` (removed) immediately executed `start(WriteKind.MODE) { onSetMode(PolishMode.PROVIDER) }`. An upgrade user (or any user returning from **Off** or **This phone**) reactivates cloud polish before seeing `Provider.disclosure().summary`.
2. In `docs/play-data-safety-answers.md` lines 10-11, the `what-the-app-actually-sends` paragraph still says `"Optional cloud polish sends selected text and top saved custom words straight to the chosen provider under the user's own key."`, omitting the 50-word cap (`CustomVocabularyFormatter.MAX_WORDS`), custom word aliases, and legacy self-hosted servers (which do not require an API key).

## 2. Goals & non-goals

### 2.1 Goals
1. When persisted `settings.mode` is `PolishMode.OFF` or `PolishMode.OFFLINE_S1` and a usable saved cloud provider exists (`CloudTap.CONFIRM_REACTIVATION`), tapping **Cloud** opens an explicit confirmation dialog showing `settings.provider.disclosure().summary` (and `Server: ${hostOf(settings.endpoint)}` when `provider.capabilities().requiresEndpoint` and `settings.endpoint` is non-blank) without calling `onSetMode(PolishMode.PROVIDER)`.
2. Tapping **Cancel**, pressing Back, or tapping outside dismisses the dialog with zero `onSetMode` writes, keeping Rung 1 and `ProviderConfigurationRepository.loadMode()` on **Off** or **This phone**.
3. Tapping **Turn on** dismisses the dialog and executes `start(WriteKind.MODE) { onSetMode(PolishMode.PROVIDER) }`, persisting `PolishMode.PROVIDER` with the saved provider configuration intact.
4. Tapping **Cloud** while already in `PolishMode.PROVIDER` (`CloudTap.ALREADY_ACTIVE`) does not open the reactivation dialog or issue a redundant write; tapping **Cloud** under `CloudTap.SETUP` opens `CloudRungs` setup without a mode write or dialog.
5. All user-facing dialog copy obeys `GR-NO-DASHES` (zero em/en dashes).
6. `docs/play-data-safety-answers.md` lines 10-11 read: `"Optional cloud polish sends dictated text and up to 50 saved custom words, along with their aliases, directly to the chosen provider or configured self-hosted server."` without touching lines owned by PR #707.

### 2.2 Non-goals
- Do NOT edit `Provider.kt`, `PrivacyDisclosure.kt`, `PolishCloudRungs.kt`, or `PrivacyPage.kt` (owned by PR #704).
- Do NOT change `ProviderConfigurationRepository`, `PolishSettingsViewModel`, telemetry, or dictation heart-path behavior.
- Do NOT add a third "Browse without turning on" path to the reactivation dialog.
- Do NOT edit the website privacy policy (separate `EnviousWispr` repository).

## 2.5 Grounding brief — MANDATORY before §3

### 1. Trace producer -> owner -> consumer, end to end

Command run: `/usr/bin/grep -rn "PolishMode\.PROVIDER\|setPolishMode\|onSetMode\|cloudTap\|CloudTap" app/src/`

- **UI trigger:** `PolishScreen.kt:179` (`RungOneButton(label = "Cloud")`) calls `PolishLadder.cloudTap(settings)` (`PolishLadder.kt:112`); before this fix, `CloudTap.ACTIVATE` called `start(WriteKind.MODE) { onSetMode(PolishMode.PROVIDER) }` immediately. `PolishScreen.kt` is the ONLY production caller of `CloudTap` / `PolishLadder.cloudTap`.
- **Action wiring:** `AppShell.kt:289` forwards `onSetMode = actions.polish.onSetMode`, bound in `SettingsActivity.kt:244` to `PolishSettingsViewModel.setPolishMode` (`PolishSettingsViewModel.kt:231`).
- **Persistence owner:** `PolishSettingsViewModel.setPolishMode` acquires `providerSettingsMutex`, verifies `providerRepository.load() != null`, calls `ProviderConfigurationRepository.setMode` (`ProviderConfigurationRepository.kt:416`), writes `KEY_MODE = PolishMode.PROVIDER.name`, and publishes updated `ProviderSettingsUiState` with incremented `writeSequence`.
- **Other activation paths verified:** `ProviderConfigurationRepository.saveProvider` (`ProviderConfigurationRepository.kt:345`) is called only via `PolishCloudRungs.kt` (`KeyRung.FIELD` accepted check / typed model save, and `KeyRung.CONNECTED` model row tap). No other screen or service calls `setPolishMode(PolishMode.PROVIDER)`.

### 2. Find the existing authority before proposing one

- **Per-provider disclosure owner:** `Provider.disclosure()` in `app/src/main/java/com/envi/wispr/providers/Provider.kt:45` (exhaustive `when (this)` over all 4 `Provider` enum entries, returning `ProviderDisclosure` with `.summary`). Reusing `provider.disclosure().summary` guarantees zero drift and automatically adopts PR #704's updated wording on merge.
- **Provider capability & endpoint host owners:** `Provider.capabilities()` (`Provider.kt:25`, declaring `requiresEndpoint` and `requiresApiKey`) and `hostOf(endpoint)` (`PolishLadder.kt:291`).
- **Pure Cloud tap & ladder rule owner:** `CloudTap` (`PolishLadder.kt:56`) and `PolishLadder.cloudTap` (`PolishLadder.kt:112`). Evolving `CloudTap` directly into `{ ALREADY_ACTIVE, CONFIRM_REACTIVATION, SETUP }` keeps ONE single owner for Rung 1 Cloud tap routing with zero parallel policy types, while keeping `PolishScreen.kt` well under `PolishScreenLayoutTest.kt:46`'s 450-line cap.
- **Dialog & emulator staging precedents:** Material 3 `AlertDialog` with `TextButton` dismiss/confirm actions (`PolishLocalControls.kt:223`, `PolishLocalControls.kt:436`) and `PolishRemoveDeviceTest.kt:49` (staging `Provider.SELF_HOSTED_POLISH` in `ProviderConfigurationRepository` before launching `SettingsActivity` on an emulator).

### 3. Read prior attempts and live direction

- PR #704 (`fix/privacy-cloud-disclosure`, board #73) updated `Provider.disclosure()`, `PrivacyDisclosures`, `PolishCloudRungs.kt`, and `PrivacyPage.kt`, explicitly routing `PolishScreen.kt` reactivation and `docs/play-data-safety-answers.md` lines 10-11 as follow-ups outside its file ownership.
- PR #707 (`chore/docs-and-copy-hygiene`) edits `docs/play-data-safety-answers.md` lines 3-7, 20-23, and 44-55 only (verified via `git show origin/chore/docs-and-copy-hygiene:docs/play-data-safety-answers.md`), leaving lines 8-19 untouched.
- Catalog decision `b7-decision-local-and-byok` (active): on-device and user-selected cloud polish are both valid offerings; cloud text goes directly to the chosen provider under the user's own configuration, with disclosure shown before activation.

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

- **Configuration change (rotation):** `PolishSettingsViewModel` survives rotation with `settings.loading == false`. Storing `pendingCloudActivationName` via `rememberSaveable` keeps the confirmation dialog open across rotation.
- **Process death:** `PolishSettingsViewModel` restarts with `settings.loading == true`. Declaring `pendingCloudActivationName` ABOVE the `if (settings.loading)` gate (matching `target` and `targetKindName` at `PolishScreen.kt:86`) and clearing it inside the loading gate's `LaunchedEffect` prevents a stale dialog from resurrecting after process death.
- **Stale / mutated provider while dialog is open:** Storing the provider's enum `name` (not a bare `Boolean`) and validating `PolishLadder.canConfirmCloudReactivation` (`cloudTap(settings) == CloudTap.CONFIRM_REACTIVATION && settings.provider == pendingProvider`) ensures that if `settings.provider`, `settings.mode`, or `settings.storedProviders` changes while the dialog is open, the dialog closes immediately (and a `LaunchedEffect` clears `pendingCloudActivationName = null` so it never re-opens later) rather than activating a different provider than the disclosure the user read.
- **Already active `PolishMode.PROVIDER`:** Tapping the already-selected `Cloud` radio button returns `CloudTap.ALREADY_ACTIVE` and never triggers a reactivation dialog or redundant write.
- **Browsed tile vs. saved provider:** `onSetMode(PolishMode.PROVIDER)` activates `settings.provider` (not `browsed`), so `pendingCloudActivationName` always records `settings.provider.name`.
- **Single-write serialization:** While `saving == true`, `RungOneButton` is disabled and the dialog confirm button is also disabled and guarded with `!saving`, matching `PolishScreen.kt`'s one-write-at-a-time invariant.

### 5. Prove the high-risk premises

- `gh pr list --state open` confirmed zero open PRs touch `PolishScreen.kt` or `PolishLadder.kt`, and only PR #707 touches `docs/play-data-safety-answers.md` (lines 3-7, 20-23, 44-55).
- `/usr/bin/grep -rn "CloudTap" app/src/` confirmed `PolishScreen.kt:182` is the sole production consumer of `CloudTap` (`PolishLadderTest.kt` is the sole test consumer).
- `PolishScreenLayoutTest.kt:46` enforces `PolishScreen.kt < 450` lines; current `PolishScreen.kt` is 334 lines.
- `CustomVocabularyFormatter.kt:21` defines `MAX_WORDS = 50` and includes saved aliases, grounding the `docs/play-data-safety-answers.md` sentence.

## 3. Design

1. **Consolidated Cloud tap rules in `PolishLadder.kt`:**
   - Replace `CloudTap { ACTIVATE, SETUP }` with `internal enum class CloudTap { ALREADY_ACTIVE, CONFIRM_REACTIVATION, SETUP }`.
   - Update `PolishLadder.cloudTap(settings: ProviderSettingsUiState): CloudTap`:
     - `!settings.configured` -> `CloudTap.SETUP`
     - `settings.provider.capabilities().requiresApiKey && !settings.credentialStored` -> `CloudTap.SETUP`
     - Exhaustive `when (settings.mode)`: `PolishMode.PROVIDER -> CloudTap.ALREADY_ACTIVE`, `PolishMode.OFF, PolishMode.OFFLINE_S1 -> CloudTap.CONFIRM_REACTIVATION`.
   - Add pure helpers directly on `PolishLadder`:
     - `CLOUD_REACTIVATION_TITLE` (`"Turn on cloud polish?"`), `CLOUD_REACTIVATION_CONFIRM` (`"Turn on"`), `CLOUD_REACTIVATION_DISMISS` (`"Cancel"`), and `cloudReactivationStaticCopy()`.
     - `canConfirmCloudReactivation(pendingProvider: Provider, settings: ProviderSettingsUiState): Boolean`: true iff `cloudTap(settings) == CloudTap.CONFIRM_REACTIVATION && settings.provider == pendingProvider`.
     - `cloudReactivationEndpointLine` (`(provider: Provider, endpoint: String): String?`): returns `"Server: ${hostOf(endpoint)}"` when `provider.capabilities().requiresEndpoint && endpoint.isNotBlank()`, else `null` (capability-gated, never provider-identity-gated).
2. **Confirmation dialog in `PolishScreen.kt`:**
   - Declare `var pendingCloudActivationName by rememberSaveable { mutableStateOf<String?>(null) }` above `if (settings.loading)` and clear it alongside `target` inside the loading gate's `LaunchedEffect`.
   - Resolve `pendingCloudProvider` from `Provider.entries` filtered by `PolishLadder.canConfirmCloudReactivation(it, settings)`, and clear `pendingCloudActivationName = null` in a `LaunchedEffect` whenever `pendingCloudActivationName != null && pendingCloudProvider == null`.
   - In Rung 1 `Cloud` `onClick`: switch exhaustively on `PolishLadder.cloudTap(settings)` -> `CloudTap.ALREADY_ACTIVE -> Unit`, `CloudTap.SETUP -> cloudSetup = true`, `CloudTap.CONFIRM_REACTIVATION -> pendingCloudActivationName = settings.provider.name`.
   - Clear `pendingCloudActivationName = null` on `Off` and `This phone` taps as well.
   - Render `private fun CloudReactivationDialog(...)` when `pendingCloudProvider != null`: Material 3 `AlertDialog` with `verticalScroll` body containing `pendingCloudProvider.disclosure().summary` and optional `PolishLadder.cloudReactivationEndpointLine(...)`, `Cancel` dismiss button (`onDismissRequest` also cancels without writing), and `Turn on` confirm button (`enabled = !saving`, re-checks `!saving && PolishLadder.canConfirmCloudReactivation(...)`, clears `pendingCloudActivationName = null`, `cloudSetup = false`, calls `start(WriteKind.MODE) { onSetMode(PolishMode.PROVIDER) }`).
3. **Documentation alignment in `docs/play-data-safety-answers.md`:**
   - Replace only lines 10-11's cloud-polish sentence with `"Optional cloud polish sends dictated text and up to 50 saved custom words, along with their aliases, directly to the chosen provider or configured self-hosted server."` leaving lines 9 and 12+ byte-identical for clean merge alongside PR #707.

### Alternatives rejected

- **Parallel action/policy wrapper beside `CloudTap`:** duplicates `PolishLadder.cloudTap`'s eligibility check into a second type for a single caller; consolidated onto `CloudTap` directly.
- **Inline warning banner above Rung 1:** clutter on **Off** / **This phone** for users not activating cloud polish, and would still activate immediately on a single tap of **Cloud** without waiting for explicit confirmation.
- **Storing a bare `Boolean` for dialog visibility:** cannot detect if `settings.provider` mutated between opening the dialog and tapping **Turn on**, risking activating a provider whose disclosure the user never saw.

## 3b. MANDATORY for placement-affecting plans — ownership justification

The expanded `CloudTap` outcomes and reactivation guard helpers live on `PolishLadder` in `PolishLadder.kt` because `PolishLadder.kt` is already the single owner of Rung 1 `CloudTap` routing and all pure ladder rules (`PolishLadder`, `PolishWritePolicy`, `PolishSnackbarPolicy`) and keeps `PolishScreen.kt` well below `PolishScreenLayoutTest`'s 450-line cap; the alternative was creating a parallel policy wrapper or placing pure rules inside `PolishScreen.kt`, which adds indirection or bloats the root screen. `CloudReactivationDialog` stays private in `PolishScreen.kt` because only Rung 1 in `PolishScreen` triggers reactivation.

## 4. MANDATORY — contract deltas

- `CloudTap` enum: replaces `ACTIVATE` with `ALREADY_ACTIVE` and `CONFIRM_REACTIVATION` (keeping `SETUP`). `PolishScreen.kt` is the sole production caller.
- `PolishScreen` Rung 1 **Cloud** tap contract: transitioning from `PolishMode.OFF` or `PolishMode.OFFLINE_S1` with a usable saved provider (`CloudTap.CONFIRM_REACTIVATION`) no longer invokes `onSetMode(PolishMode.PROVIDER)` on the first tap; it first requires explicit confirmation in `CloudReactivationDialog` showing `settings.provider.disclosure().summary`.
- `docs/play-data-safety-answers.md` lines 10-11: updated wording matches `Provider.disclosure()` and `PrivacyDisclosures.ON_DEVICE_SUMMARY` from PR #704.

## 5. MANDATORY — end-to-end state and lifecycle audit

- **All persisted modes (`PolishMode.entries`):** `OFF`, `OFFLINE_S1`, `PROVIDER` — enumerated exhaustively in `PolishLadder.cloudTap` with no `else`.
- **All providers (`Provider.entries`):** `OPENAI`, `GEMINI`, `CLAUDE`, `SELF_HOSTED_POLISH` — all handled via `Provider.disclosure()` (exhaustive in `Provider.kt`) and `Provider.capabilities().requiresEndpoint` (no identity literals).
- **All `CloudTap` outcomes (`CloudTap.entries`):** `ALREADY_ACTIVE`, `CONFIRM_REACTIVATION`, `SETUP` — enumerated exhaustively in `PolishScreen.kt`.
- **Other callers of `setPolishMode(PolishMode.PROVIDER)`:** enumerated via grep in §2.5.1; none found outside `PolishScreen.kt`.
- **Async / lifecycle states:** `settings.loading == true` (clears pending dialog), rotation while `loading == false` (preserves dialog via `rememberSaveable`), `saving == true` (disables button and confirm), mutated `settings` while dialog open (`canConfirmCloudReactivation` turns false and clears pending state), failed mode write (dialog closed, `ErrorLine` renders under Rung 1 via existing `WriteKind.MODE` path).

## 6. MANDATORY — downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| Cloud tap from `OFF`/`OFFLINE_S1` with saved provider | `PolishScreen` Rung 1 | Calls `onSetMode(PolishMode.PROVIDER)` immediately | Opens `CloudReactivationDialog` with `provider.disclosure().summary`; activates only on **Turn on** | Yes (`PolishScreen.kt`, `PolishLadder.kt`) | `CloudReactivationDialogDeviceTest`, `PolishCloudReactivationSettingsDeviceTest`, `PolishLadderTest` |
| Cloud tap while `mode == PROVIDER` | `PolishScreen` Rung 1 | Calls redundant `onSetMode(PolishMode.PROVIDER)` | No-op (`CloudTap.ALREADY_ACTIVE`), no dialog | Yes (`PolishScreen.kt`, `PolishLadder.kt`) | `CloudReactivationDialogDeviceTest`, `PolishLadderTest` |
| Cloud tap under `CloudTap.SETUP` | `PolishScreen` Rung 1 | Sets `cloudSetup = true` | Unchanged (`CloudTap.SETUP`) | No behavior change | `PolishLadderTest`, `CloudDisclosureAndPrivacyPageDeviceTest` (external) (PR #704) |
| Saved-key model tap when Cloud setup stays open after Remove (`mode == OFF`/`OFFLINE_S1`, second stored key) | `PolishCloudRungs` (`KeyRung.CONNECTED`) | PR #704 shows `displayed.disclosure().summary` above `ModelRung`, but only `KeyRung.FIELD` states the action turns cloud polish on | Routed to PR #704 / `PolishCloudRungs.kt` owner (outside this PR's file ownership): when `settings.mode != PolishMode.PROVIDER`, show `"Choosing a model turns on cloud polish."` alongside the payload disclosure above the model picker | No (owned by PR #704; routed in §13b) | Routed follow-up |
| Remove flow in `PolishRemoveDeviceTest` | `PolishRemoveDeviceTest` | Starts in `mode == PROVIDER` (`SELF_HOSTED_POLISH`), taps `Gemini`, taps `Remove` | Unchanged (never taps Rung 1 `Cloud` from `OFF`/`OFFLINE_S1`) | No | `PolishRemoveDeviceTest` |
| `docs/play-data-safety-answers.md` lines 10-11 | Play Data Safety review / PR #707 | Old sentence missing 50-word cap, aliases, and self-hosted server | Aligned sentence; PR #707 lines untouched | Yes (`docs/play-data-safety-answers.md`) | Diff inspection + `check-cited-symbols.py` |

## 7. MANDATORY — failure-mode x caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| User taps **Cancel** or presses Back on reactivation dialog | User choice | `PolishScreen` | Dialog closes; stays on **Off** or **This phone** | Unchanged (`OFF` or `OFFLINE_S1`) | Tap **Cloud** again |
| Mode write fails after tapping **Turn on** | `ProviderConfigurationRepository.setMode` / `load() == null` | `PolishScreen` (`WriteKind.MODE`) | Dialog closed; existing `ErrorLine` under Rung 1 (`"Could not update AI Polish settings"`) | Unchanged (`OFF` or `OFFLINE_S1`) | Tap **Cloud**, confirm again |
| Saved provider changes or key disappears while dialog is open | Background/concurrent state change | `PolishScreen` (`canConfirmCloudReactivation` + `LaunchedEffect`) | Dialog closes automatically; no write fires | Unchanged | Tap **Cloud** to act on current state |
| Process death while dialog is open | Android OS | `PolishScreen` loading gate | Loading view, then clean **Off** / **This phone** without stale dialog | Unchanged | Tap **Cloud** again |

## 8. MANDATORY — caller-visible signals audit

- `pendingCloudActivationName: String?`: `null` means no confirmation in progress; non-null enum name means user tapped **Cloud** to reactivate that exact saved `Provider` and must still satisfy `PolishLadder.canConfirmCloudReactivation(provider, settings)`.
- `settings.mode`, `settings.configured`, `settings.provider`, `settings.storedProviders`: read only through `PolishLadder.cloudTap` and `PolishLadder.canConfirmCloudReactivation`; no duplicated predicate in `PolishScreen.kt`.

## 9. MANDATORY — fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Stale/invalid pending dialog | `PolishLadder.canConfirmCloudReactivation(pending, settings)` | `ProviderSettingsUiState` (persisted state from `PolishSettingsViewModel`) | Reflects live persisted mode, provider, and keystore presence | `cloudTap(settings) == CONFIRM_REACTIVATION && settings.provider == pending` | Dialog closes and clears pending state | `PolishScreen` |
| Endpoint display in dialog | `PolishLadder.cloudReactivationEndpointLine(provider, settings.endpoint)` | `Provider.capabilities().requiresEndpoint` + `settings.endpoint` | Capability-driven and backed by persisted endpoint | `requiresEndpoint && endpoint.isNotBlank()` | Omitted (disclosure sentence alone) | `CloudReactivationDialog` |

## 10. File-by-file changes

- `app/src/main/java/com/envi/wispr/ui/PolishLadder.kt`: evolve `CloudTap` to `{ ALREADY_ACTIVE, CONFIRM_REACTIVATION, SETUP }`, update `PolishLadder.cloudTap` exhaustively over `PolishMode`, and add `canConfirmCloudReactivation`, `cloudReactivationEndpointLine`, and dialog static copy constants.
- `app/src/main/java/com/envi/wispr/ui/PolishScreen.kt`: wire `pendingCloudActivationName` (`rememberSaveable`, cleared under loading gate and when `canConfirmCloudReactivation` becomes false), handle all three `CloudTap` arms exhaustively in Rung 1 **Cloud** `onClick`, and add `private fun CloudReactivationDialog`.
- `app/src/test/java/com/envi/wispr/ui/PolishLadderTest.kt`: update existing `CloudTap` rows for `ALREADY_ACTIVE` / `CONFIRM_REACTIVATION` / `SETUP` and add unit tests covering all modes/providers, `canConfirmCloudReactivation` staleness/mutation checks, `cloudReactivationEndpointLine` capability gating, and `GR-NO-DASHES` on `cloudReactivationStaticCopy()`.
- `app/src/androidTest/java/com/envi/wispr/ui/CloudReactivationDialogDeviceTest.kt`: Compose UI tests on `ComponentActivity` covering all 4 providers (`OPENAI`, `GEMINI`, `CLAUDE`, `SELF_HOSTED_POLISH`), **Cancel** and Back dismissal with zero writes, **Turn on** activation, already-active `PROVIDER` no-op, and mutated-provider auto-dismissal.
- `app/src/androidTest/java/com/envi/wispr/ui/PolishCloudReactivationSettingsDeviceTest.kt`: real `SettingsActivity` + `ProviderConfigurationRepository` end-to-end emulator test (matching `PolishRemoveDeviceTest`'s staging fixture) staging `Provider.SELF_HOSTED_POLISH` in `PolishMode.OFFLINE_S1`, asserting repository stays `OFFLINE_S1` while dialog is open and after **Cancel**, then reopening, tapping **Turn on**, waiting for `Cloud` selection, and asserting repository reads `PolishMode.PROVIDER` with the same saved endpoint.
- `docs/play-data-safety-answers.md`: update lines 10-11 cloud polish sentence only.

## 11. Testing

1. **Class of every new test:**
   - `PolishLadderTest` updated/new rows: **Product Outcome** (protecting which taps require confirmation, stale-provider refusal, endpoint display gating, and no em/en dashes in dialog copy).
   - `CloudReactivationDialogDeviceTest` & `PolishCloudReactivationSettingsDeviceTest`: **Product Outcome** — *"when this fails, a user tapping Cloud from Off or This phone activates cloud polish without reading the provider's disclosure or confirming, cannot cancel without activating, or confirming fails to persist `PolishMode.PROVIDER` in `ProviderConfigurationRepository`."*
2. **What revert would turn it red?**
   - Reverting `PolishScreen.kt` Rung 1 `Cloud` click back to immediate `start(WriteKind.MODE) { onSetMode(PolishMode.PROVIDER) }` immediately fails both `CloudReactivationDialogDeviceTest` and `PolishCloudReactivationSettingsDeviceTest` (both dialog assertions and repository/callback unchanged-mode assertions go red).
   - Reverting `PolishLadder.cloudTap` / `canConfirmCloudReactivation` / `cloudReactivationEndpointLine` immediately fails `PolishLadderTest`.
3. **What is deliberately NOT tested on this standalone branch, and why?**
   - Physical S26 dictation / ASR / insertion: untouched (`Hardware UAT: N`).
   - PR #704's updated payload wording inside `Provider.kt` (dictated text + up to 50 saved custom words + aliases): `Provider.kt` is owned by PR #704 and untouched here. On this branch tests assert both `provider.disclosure().summary` wiring and independent destination-name literals (`OpenAI`, `Google Gemini`, `Anthropic Claude`, `self-hosted` + `Server: polish.example.test`). **Final combined release acceptance** (after merging PR #704 and this PR together, see §13) MUST independently verify that the reactivation dialog states dictated text, up to 50 saved custom words, and their aliases before Play release.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `PolishLadderTest` (reactivation rows) | Product Outcome | `cloudTap`, `canConfirmCloudReactivation`, `cloudReactivationEndpointLine`, and `GR-NO-DASHES` hold across all `PolishMode` x `Provider` states | Return immediate activation or drop provider equality / `requiresEndpoint` gate |
| `CloudReactivationDialogDeviceTest` | Product Outcome | Real `PolishScreen` shows `Provider.disclosure().summary` and destination name before `onSetMode(PolishMode.PROVIDER)` for all 4 providers, cancels/dismisses cleanly without writing, activates on **Turn on**, ignores already-active taps, and auto-dismisses on provider mutation | Restore immediate `onSetMode(PolishMode.PROVIDER)` or drop stale-provider guard |
| `PolishCloudReactivationSettingsDeviceTest` | Product Outcome | Real `SettingsActivity` + `PolishSettingsViewModel` + `ProviderConfigurationRepository` persists `OFFLINE_S1` while dialog is open and after **Cancel**, and persists `PROVIDER` with unchanged endpoint after **Turn on** | Break `SettingsActivity` wiring, bypass confirmation, or break repository mode persistence |
| `PolishScreenLayoutTest` | Drift Guard | `PolishScreen.kt` stays `< 450` lines and keeps rung ownership intact | Bloat `PolishScreen.kt` past 450 lines or move rung declarations |

## 12. Blast radius & rollback

- **Modules touched:** `:app` only (`ui/PolishLadder.kt`, `ui/PolishScreen.kt`, JVM + Compose tests) and `docs/play-data-safety-answers.md`.
- **Deliberately NOT touched:** `Provider.kt`, `PrivacyDisclosure.kt`, `PolishCloudRungs.kt`, `PrivacyPage.kt`, `ProviderConfigurationRepository.kt`, `PolishSettingsViewModel.kt`, `:llama-android`, `:mnn-android`, `:accelerator-benchmark`, Room schemas, AIDL, manifest.
- **Exact rollback:** `git revert <commit-sha>` cleanly restores previous behavior with zero persisted-state or schema impact.

## 13. Ship criteria specific to THIS change

**Target:** Pass if (1) tapping **Cloud** in `PolishScreen` from `PolishMode.OFF` or `PolishMode.OFFLINE_S1` under `CloudTap.CONFIRM_REACTIVATION` shows `Provider.disclosure().summary` before any `onSetMode(PolishMode.PROVIDER)` call, **Cancel** leaves `ProviderConfigurationRepository.loadMode()` unchanged, and **Turn on** persists `PolishMode.PROVIDER` with the saved endpoint/provider; (2) `docs/play-data-safety-answers.md` lines 10-11 carry the aligned cloud-polish sentence; (3) `scripts/measure-tests.sh` reports 0 failures/errors/skips AND emulator instrumentation (`CloudReactivationDialogDeviceTest` + `PolishCloudReactivationSettingsDeviceTest`) passes; and (4) before Play release, PR #704 (`Provider.kt`) is merged alongside this PR and combined emulator acceptance independently confirms the reactivation dialog names the destination and states dictated text, up to 50 saved custom words, and their aliases | Verify: `scripts/measure-tests.sh`

- [ ] Standalone PR check: `scripts/measure-tests.sh` reports 0 failures/errors/skips; `CloudReactivationDialogDeviceTest` and `PolishCloudReactivationSettingsDeviceTest` pass on the disposable Android 17 emulator; light and dark screenshots of the reactivation dialog are verified clean.
- [ ] Standalone PR check: `docs/play-data-safety-answers.md` lines 10-11 match the aligned cloud-polish sentence without conflicting with PR #707.
- [ ] **Combined release gate (requires PR #704 merged):** on the combined build containing PR #704 + this PR, before tapping **Turn on**, verify the reactivation dialog independently names the destination and states that dictated text, up to 50 saved custom words, and their aliases are sent.

## 13b. Known limits

- **Combined-candidate disclosure wording dependency on PR #704 (release blocker if shipped solo):** This branch stays strictly off `Provider.kt` (owned by PR #704) to keep merges clean. On this branch alone against `origin/main`, `Provider.disclosure().summary` still carries `origin/main`'s pre-#704 copy (omitting custom words and aliases). **Do not ship this PR to Play without PR #704 merged**; final combined emulator acceptance must independently verify the custom-words-and-aliases payload wording on the merged candidate (see §13).
- **Saved-key model tap when Cloud setup stays open after Remove (`PolishCloudRungs.kt` — routed follow-up to PR #704 owner):** After removing the selected provider while a second provider still has a key in Keystore, `PolishLadder.navigationAfterRemove` keeps `cloudSetup = true` while `ProviderConfigurationRepository.clearSelection` resets mode to `OFFLINE_S1`. Tapping a model row on that second tile invokes `onSave`, which sets `PolishMode.PROVIDER` without going through Rung 1's reactivation dialog. PR #704 already renders `displayed.disclosure().summary` above the connected model picker, and only `KeyRung.FIELD` states the activation consequence. Because `PolishCloudRungs.kt` is owned by PR #704, route the addition of `"Choosing a model turns on cloud polish."` above `ModelRung` when `settings.mode != PolishMode.PROVIDER` to the PR #704 / `PolishCloudRungs.kt` owner.
- **Inspecting/removing a saved provider without turning cloud polish on:** when a usable provider is already saved and mode is **Off** or **This phone**, tapping **Cloud** asks to confirm turning cloud polish on rather than offering a third "manage without activating" button; no text leaves the phone unless the user actually dictates, and once in Cloud the user can immediately switch or tap **Remove**.
- **Website privacy policy (`enviouswispr.com/privacy-policy`):** lives in the separate `EnviousWispr` repository and is outside this Android PR.

## 14. Open questions

none.

## 15. Related

- Routed follow-up from PR #704 (`fix/privacy-cloud-disclosure`, `docs/feature-requests/fix-2026-12-26-cloud-disclosure-order.md` §13b).
- Sibling docs PR #707 (`chore/docs-and-copy-hygiene`).
- Prior issues: `#81` (AI Polish ladder), `#308` (`Provider.disclosure()`), `#310` (legacy self-hosted), `#332` (capability-gated `cloudTap`).
