# Accessibility Fixes for AI Polish Rung 1 & Rung 3 — 2026-12-26

GitHub issue: none (verified audit findings A11Y-P0-1, A11Y-P0-2, A11Y-P1-8 Polish subset, A11Y-P1-12, and A11Y-P2-3 `ModelRung` contrast from `accessibility-ui-audit.md`). Tier: SMALL. Status: APPROVED (founder autopilot 2026-12-26).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code
mixed_pr: true

Detected lanes: `Code` (`app/**`) and `Docs/dev-tooling` (`docs/feature-requests/plan-2026-12-26-a11y-polish-tiles.md`). Obligations: `tests`, `visibility`, `codex-review`, `cited-symbols`, plus `hardware-uat` skipped with explicit reason below (and emulator Compose UI + API 36 TalkBack, Switch Access, 200% system font-scale portrait/landscape verification by `@uat-verifier`).

**PAR rows closed:** none (partial scoped evidence only — passing the Compose tests and §11.1 emulator checks provides scoped AI Polish evidence for `PAR-102` and `PAR-103`; full row closure still requires reduced-motion evidence for `PAR-102` and physical-device visual review for `PAR-103`).

**Hardware UAT:** N — Compose layout, TalkBack semantics, touch-target sizing, and theme-token contrast changes in UI-process files (`PolishScreen.kt`, `PolishChoiceTiles.kt`, and `PolishCloudRungs.kt`) with zero heart-path, audio, ASR, model-delivery, or insertion changes; verified by JVM unit tests, Compose instrumented tests (`PolishAccessibilityDeviceTest` and `CloudDisclosureAndPrivacyPageDeviceTest`), and API 36 emulator TalkBack, Switch Access, and light/dark 200% portrait/landscape checks.

Consolidation: `PolishScreen.kt` centralizes `heading()` and `LiveRegionMode.Polite` once inside shared `RungHeader` and `ErrorLine` (covering every AI Polish rung header and error banner without duplicating modifiers at call sites); `PolishChoiceTiles.kt` extracts one shared `ChoiceTileGroup` layout decision used by both Rung 1 (`Off`, `This phone`, `Cloud`) and Rung 2 (`OpenAI`, `Gemini`, `Claude`) so `PolishScreen.kt` stays well under `PolishScreenLayoutTest`'s 450-line budget even when merged with sibling PR #716; `PolishCloudRungs.kt` preserves the single `Provider.disclosure()` placement from PR #704 and mirrors `SettingsSearchDialog`'s `TextButton("Clear")` pattern rather than inventing custom touch-target wrappers.

## Preface — User Rubric

1. **Who is this user in this moment?** **Aaron Wu** (front-end engineer with RSI using TalkBack / Switch Access) and **Frank Chen** (72, retired teacher using Android 200% system font scaling). Thirty seconds ago they opened **Settings → AI Polish** to switch polish between Off, This phone, and Cloud, check an API key, or pick a cloud model with their saved API key. Thirty seconds from now they want to read every option clearly at their chosen text size without clipped words and hear or reach every control cleanly with TalkBack or Switch Access.
2. **Why would they want this?** In Frank's words: *"At large text size I can't even read 'This phone' or the provider names because the bottoms of the letters are cut off."* In Aaron's words: *"When TalkBack lands on the active cloud model it tells me 'Disabled', it stays quiet when my API key check fails, 'Clear' isn't announced as a button, and the list starts by reading 'C', 'S', 'A' out of nowhere."*
3. **How would they invoke it?** Voluntary: opening the **AI Polish** tab in `SettingsActivity` under 200% system font scale or narrow widths (320–360 dp portrait and landscape), or navigating Rung 1–4 controls with TalkBack or Switch Access.
4. **What app are they in?** EnviousWispr's own `SettingsActivity` (`PolishScreen` / `CloudRungs` / `ModelRung`).
5. **What is their natural input?** UI navigation at 100% and 200% system `fontScale` across 320 dp and 360 dp widths, light and dark themes, portrait and landscape: reading Rung 1 buttons (`"Off"`, `"This phone"`, `"Cloud"`), selecting **Cloud**, reading provider tiles (`"OpenAI"`, `"Gemini"`, `"Claude"`), entering and checking a rejected API key, navigating section headings by TalkBack or Switch Access, typing and clearing a search query in `"Search models"`, and inspecting or selecting rows (including long model IDs and saved-but-unavailable models) in `ModelRung`.
6. **What does success feel like?** Every label on Rung 1 and Rung 2 renders at the user's full chosen `labelLarge` text size without vertical clipping, ellipsis truncation, or mid-word breaks; section headers (`1 · WHERE POLISH RUNS` through `4 · MODEL`) navigate as headings; error announcements (`ErrorLine` and key-field rejection `supportingText`) speak politely when they appear and expose failure reason on the field's error semantics; `"Clear"` has a comfortable >= 48 dp button target reachable by TalkBack and Switch Access; the active cloud model announces as `"Selected"` (never `"Disabled"`); full model IDs (up to 256 characters) read completely; and tags/notes on the selected model card stay crisp (`>= 4.5:1`) in both light and dark themes.
7. **What does wrong-not-broken look like?** The taps still save settings, so automated functional tests pass, while large-text users see sliced-off labels (`"This p..."`, `"OpenAI"` clipped at the baseline) and TalkBack users hear `"Disabled"` on the active model card and think cloud polish is turned off.
8. **What would a power user hack around this to get?** Temporarily drop phone font scale back to 100% just to read AI Polish settings, or turn TalkBack off to guess which model card is highlighted.
9. **What level of control would they want?** No extra setting: standard Android system font scale, TalkBack semantics, and Switch Access focus traversal must work automatically across Rung 1 and Rung 3.

### Cross-persona check

- **Aaron Wu / Frank Chen:** directly protected across TalkBack navigation, Switch Access traversal, >= 48 dp targets, 200% system font scale without shrinking text, and >= 4.5:1 text contrast.
- **Priya Ramachandran / Marcus Weber / Diana Foster / Dr. Elena Vasquez / Meera Patel:** at 100% font scale on standard phones (360 dp+), layout and visual geometry stay identical (`Row`-equivalent 3-across tiles, unchanged minimum heights, unchanged copy) while gaining clean headings and accurate accessibility roles. No persona trade-off exists.

---

## 0. TL;DR

Fix the AI Polish Rung 1 & Rung 3 subset of `accessibility-ui-audit.md` cleanly stacked on `origin/fix/privacy-cloud-disclosure` (`779ad4d7`, PR #704) while preserving PR #716's `PolishScreen.kt` callbacks:
1. In `PolishScreen.kt` and `PolishChoiceTiles.kt`: add `heading()` on `RungHeader` and `liveRegion = LiveRegionMode.Polite` on `ErrorLine`; extract one shared `ChoiceTileGroup` + `LocalChoiceTilesStacked` layout wrapper into sibling `PolishChoiceTiles.kt` (backed by `FlowRow` so `Modifier.weight(1f)` and PR #716's `onClick` callbacks at lines 150–169 stay untouched — only line 149 changes from `Row(...)` to `ChoiceTileGroup(...)`, keeping `PolishScreen.kt` < 450 lines when merged with PR #716) that keeps three-across tiles where labels fit at `labelLarge` and stacks full-width horizontal tiles when `fontScale >= 1.35f` or slot width is too narrow; update `RungOneButton` to `heightIn(min = 72.dp)` (never shrinking `labelLarge` and removing `maxLines = 1` / `TextOverflow.Ellipsis`).
2. In `PolishCloudRungs.kt`: use the same `ChoiceTileGroup` for `ProviderTileButton`, replace `ProviderTileButton`'s fixed `height(76.dp)` and `maxLines = 1` with `heightIn(min = 76.dp)` and clean wrapping / stacked horizontal layout; mark the key-field `supportingText` as `LiveRegionMode.Polite` and expose `error(hint)` on `OutlinedTextField` semantics while `failed` is true; replace `ModelRung`'s raw clickable `"Clear"` `Text` with `TextButton` (>= 48 dp + `Role.Button`); merge `"C"`, `"S"`, `"A"` headers into one clear description (`"Cost, speed, accuracy"`) via `clearAndSetSemantics`; keep the active model `Card` `enabled = !saving && row.selectable` with `Role.RadioButton` + `selected = selected` (ignoring re-clicks when `selected`, never announced as `"Disabled"`); remove the `maxLines` cap on `row.id` and use `FlowRow` so full supported model IDs wrap cleanly with `row.tag` flowing below as needed; and resolve selected `row.id`, `row.tag`, and `row.note` colors first with `onSecondaryContainer` on `secondaryContainer` (including when the saved model is `ModelAccess.UNAVAILABLE`, achieving >= 6.07:1 contrast in Light and Dark themes vs 3.43:1 / 3.74:1 / 3.83:1 / 4.44:1 before).

## 1. Problem

Verified static/contrast measurements from `accessibility-ui-audit.md` and direct inspection on `origin/fix/privacy-cloud-disclosure`:
1. **A11Y-P0-1 (`PolishScreen.kt:286-306`):** `RungOneButton` fixes `.height(72.dp)`. Padding (`24 dp`) + `20 dp` icon + `8 dp` gap leaves `20 dp` for `labelLarge` (`40 dp` line height at `fontScale = 2.0f`), vertically clipping `"Off"`, `"This phone"`, and `"Cloud"` while `maxLines = 1, overflow = TextOverflow.Ellipsis` truncates `"This phone"` horizontally. At 320 dp width and 200% scale, a 3-across row cannot fit `"This phone"` or `"Cloud"` at full `labelLarge` size without shrinking or breaking mid-word.
2. **A11Y-P1-8 (`PolishScreen.kt:261-272`, `PolishCloudRungs.kt:169-188`):** `RungHeader` lacks `SemanticsProperties.Heading`; `ErrorLine` lacks `liveRegion = LiveRegionMode.Polite`; key-field `supportingText` in `PolishCloudRungs.kt` lacks `liveRegion = LiveRegionMode.Polite` and `OutlinedTextField` does not expose the current failure `hint` in `SemanticsProperties.Error` (external) while `failed` is true.
3. **A11Y-P0-2 (`PolishCloudRungs.kt:83-96, 424-466`):** `ProviderTileButton` fixes `.height(76.dp)` leaving `28 dp` for `labelLarge` (`40 dp` at `2.0f` font scale) with `maxLines = 1` inside an unstackable 3-column `Row`, clipping `"OpenAI"`, `"Gemini"`, `"Claude"` vertically and horizontally at 200% font scale and narrow 320–360 dp screens.
4. **A11Y-P1-12 (`PolishCloudRungs.kt:299-352`):**
   - `"Clear"` in `"Search models"` is a raw `Text(...).clickable { query = "" }` (~20 dp tall, no `Role.Button`).
   - `"C"`, `"S"`, `"A"` emit 3 unmerged single-letter TalkBack stops before the model list.
   - Selected model `Card` sets `enabled = !saving && row.selectable && !selected` without `Role.RadioButton` / `selected` semantics, causing TalkBack to announce the currently active model as `"Disabled"`.
   - `Row` holding `row.id` (`maxLines = 1, overflow = TextOverflow.Ellipsis`) clips long supported IDs (up to 256 chars) and squeezes `row.tag`; header rows (`3 · KEY CONNECTED` + `Remove`, `4 · MODEL` + `countLine`) lack flex weights at 200% scale.
5. **A11Y-P2-3 & secondary contrast (`PolishCloudRungs.kt:324-335`):** Selected `ModelRung` `Card` uses `secondaryContainer` (`#E6C5FF` light / `#612B8F` dark) with `primary` for `row.tag` (**3.74:1** light, **3.43:1** dark), `onSurfaceVariant` for `row.note` (**3.83:1** dark) and unavailable `row.id` (**3.83:1** dark when saved model becomes `ModelAccess.UNAVAILABLE`), and `error` for unavailable `row.note` (**4.44:1** light, **3.47:1** dark) — all `< 4.5:1`.

## 2. Goals & non-goals

### 2.1 Goals
- Unify Rung 1 (`Off`, `This phone`, `Cloud`) and Rung 2 (`OpenAI`, `Gemini`, `Claude`) under one shared `ChoiceTileGroup` layout wrapper that keeps 3-across tiles where labels fit, stacks full-width tiles at `fontScale >= 1.35f` or narrow slot width, lets height grow (`heightIn(min = 72.dp)` / `heightIn(min = 76.dp)`), keeps `labelLarge` at full system-selected scale, and preserves PR #716's callbacks.
- Add `heading()` on `RungHeader` and `liveRegion = LiveRegionMode.Polite` on `ErrorLine` in `PolishScreen.kt`.
- Mark key-field `supportingText` in `PolishCloudRungs.kt` as `LiveRegionMode.Polite` and expose the rejection `hint` via `SemanticsProperties.Error` (external) while `failed` is true.
- Fix P1 #12 (`TextButton` `"Clear"`, merged `"C"/"S"/"A"` column header semantics `"Cost, speed, accuracy"`, active model `Card` `enabled = !saving && row.selectable` + `Role.RadioButton` + `selected = selected` + `selectableGroup()`, unbounded `row.id` wrapping with `FlowRow` `row.tag`) and >= 4.5:1 contrast (`onSecondaryContainer` prioritized for `row.id`, `row.tag`, and `row.note` whenever `selected` is true, including saved-but-unavailable models) in `PolishCloudRungs.kt`.
- Verify via JVM unit/drift checks, Compose instrumented tests (`PolishAccessibilityDeviceTest` and extended `CloudDisclosureAndPrivacyPageDeviceTest`), and API 36 emulator TalkBack, Switch Access, and 200% portrait/landscape UAT.

### 2.2 Non-goals
- Zero edits to PR #716's `PolishScreen.kt` logic (`pendingCloudActivationName` (external), Rung 1 `onClick` lambdas at lines 150–169, `CloudTap`, or `CloudReactivationDialog` (external)), and zero edits to PR #704's disclosure order/copy.
- No edits to files owned by sibling swarm tasks (`PolishStatusChip.kt`, `PolishLocalControls.kt`, `PolishLadder.kt`, `SettingsComponents.kt`, `AppNavigation.kt`, `SettingsPages.kt`, `Provider.kt`, `PrivacyPage.kt`, `EnviousWisprTheme.kt`).
- `apiKey` and `checkSequence` in `PolishCloudRungs.kt` stay plain `remember(displayed)` per `kotlin-patterns.md` (`PolishScreen` KDoc contract); `ModelRung`'s `query` state persistence (audit P2-5) stays out of scope.

## 2.5 Grounding brief — MANDATORY before §3

### 1. Trace producer → owner → consumer, end to end

- **Rung 1 (`PolishScreen.kt:148-171, 260-306`):** `PolishScreen` renders `RungHeader("1 · WHERE POLISH RUNS")` and three `RungOneButton` instances inside `Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(9.dp))`, each given `Modifier.weight(1f)`. `RungHeader` is shared across `PolishScreen.kt`, `PolishCloudRungs.kt:82,162,246,289`, and `PolishLocalControls.kt:89`. `ErrorLine` is shared across `PolishScreen.kt:171,196`, `PolishCloudRungs.kt:116,252,354,356`, `PolishLocalControls.kt:167,500`, and `ProcessingPreferenceCard.kt:54,99,125`.
- **Rung 2 provider tiles (`PolishCloudRungs.kt:82-96, 424-466`):** `CloudRungs` renders `RungHeader("2 · PROVIDER")` and iterates `CloudProviders` (`OPENAI`, `GEMINI`, `CLAUDE`) into `ProviderTileButton`. `ProviderTileButton` merges semantics with `contentDescription = if (hasKey) "$name, key connected" else name` and `Role.RadioButton` (pinned by `CloudDisclosureAndPrivacyPageDeviceTest` and `PolishRemoveDeviceTest`).
- **Key field (`PolishCloudRungs.kt:165-188`):** `OutlinedTextField` renders `isError = failed` and `supportingText = { Text(hint, ...) }` where `hint` carries the Check failure (`draftListing?.line` / `"$name did not accept this key."`) or key-save `writeError`. `CloudDisclosureAndPrivacyPageDeviceTest.kt:169-182` already stages Check rejection and Retry.
- **Rung 4 `ModelRung` (`PolishCloudRungs.kt:269-364`):** renders `RungHeader("4 · MODEL")`, search `OutlinedTextField` (with `"Clear"` trailing icon), `"Newest first"` + `"C"`/`"S"`/`"A"` header row, bounded `verticalScroll` list of `ModelListPresentation.present(...)` `Card`s, error lines, and footer with `Refresh`. `ModelListPresentation.kt:141-152,166-168` keeps a saved-but-unavailable model `selectable = true` with `access = ModelAccess.UNAVAILABLE` and `note = "Not available with this key"`, and allows typed/saved IDs up to `ProviderPolishClient.MAX_MODEL_CHARS` (`256` chars, `ModelListPresentation.kt:198-205`).
- **PR #716 diff check (`git diff origin/main..origin/fix/cloud-reactivation-disclosure -- app/src/main/java/com/envi/wispr/ui/PolishScreen.kt`):** PR #716 edits lines 15+ (imports), lines 83–109 (`pendingCloudActivationName` (external) / `pendingCloudProvider` (external)), lines 152, 157, 164–165 (inside `RungOneButton` `onClick` lambdas), and inserts `CloudReactivationDialog` (external) after `PolishScreen`. Editing ONLY line 149 (`Row(...) {` -> `ChoiceTileGroup(...) {`, keeping lines 150–170 unchanged because `FlowRowScope` (external) implements `RowScope` (external)) plus `RungHeader`, `ErrorLine`, `RungOneButton`, and `ChoiceTileGroup` avoids line overlap with PR #716.

### 2. Find the existing authority before proposing one

- **Adaptive stacking at high `fontScale` / narrow width:** `ThemeModePicker` in `SettingsPages.kt:183-229` uses `BoxWithConstraints` + `LocalDensity.current.fontScale >= 1.35f || slotWidth < ...` to switch a 3-button `Row` to a `Column`.
- **Accessible `"Clear"` button inside search `OutlinedTextField`:** `SettingsSearchDialog` (`SettingsSearchSheet.kt:150-156`) uses `TextButton(onClick = { ... }) { Text("Clear") }` as `trailingIcon`.
- **Merged visual legend semantics:** `ScoreBar` in `PolishLadder.kt:355-372` uses `clearAndSetSemantics` to prevent duplicate/cryptic raw text nodes.
- **Heading & polite live-region semantics:** `SpeechEngineCard.kt:129,243` and `FeedbackScreen.kt:88,100,150` use `Modifier.semantics { heading() }` and `Modifier.semantics { liveRegion = LiveRegionMode.Polite }`.

### 3. Read prior attempts and live direction

- `PolishScreenLayoutTest.kt` pins exact function homes across `PolishScreen.kt`, `PolishCloudRungs.kt`, and `PolishLocalControls.kt`, plus `PolishScreen.kt < 450` lines.
- `PolishRemoveDeviceTest.kt` and `CloudDisclosureAndPrivacyPageDeviceTest.kt` locate `RungOneButton` via `hasText("Cloud") and isRadio`, `ProviderTileButton` via `hasContentDescription("<Name>[, key connected]") and isRadio`, and `ModelRung` rows via `onNodeWithText("gemini-2.5-flash")`.
- PR #704 (`fix/privacy-cloud-disclosure` @ `779ad4d7`) placed `displayed.disclosure().summary` above `KeyRung` in `PolishCloudRungs.kt`; `PAR-102` and `PAR-103` in `docs/enviouswispr-android-parity-spec.md` require TalkBack semantics, Switch Access traversal, large-text scaling without visual defects, and portrait/landscape contrast.

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

- **UI process only:** both files run exclusively inside `SettingsActivity`'s Compose tree; no `:audio`, `:asr`, `:polish`, AIDL, Room, or Keystore persistence paths are touched.
- **No new state to lose on rotation:** stacking/layout decisions derive purely from `LocalDensity.current` and `BoxWithConstraints` `maxWidth`; `selected` / `enabled` derive from persisted `settings` and `saving`.

### 5. Prove the high-risk premises

- **Measured contrast ratios against `EnviousLightColors` and `EnviousDarkColors` in `EnviousWisprTheme.kt`:**
  - `primary` on `secondaryContainer` (`row.tag` selected): **3.74:1** Light, **3.43:1** Dark (FAIL `< 4.5:1`).
  - `onSurfaceVariant` on `secondaryContainer` (`row.note` selected): **6.48:1** Light, **3.83:1** Dark (FAIL `< 4.5:1` in Dark).
  - `error` on `secondaryContainer` (saved model with `ModelAccess.UNAVAILABLE`, `selected = true` + `locked = true`): **4.44:1** Light (`#B41340` on `#E6C5FF`), **3.47:1** Dark (`#FF6E84` on `#612B8F`) (FAIL `< 4.5:1`).
  - `onSecondaryContainer` on `secondaryContainer` (proposed fix for `row.id`, `row.tag`, and `row.note` whenever `selected == true`, including unavailable saved model): **6.07:1** Light (`#612C90` on `#E6C5FF`), **6.08:1** Dark (`#E5C4FF` on `#612B8F`) (PASS `>= 4.5:1`).
  - `onSurfaceVariant` on `secondaryContainer` (saved model with `ModelAccess.UNAVAILABLE` `row.id` today): **6.48:1** Light, **3.83:1** Dark (FAIL `< 4.5:1` in Dark).
  - `onSurface` on `surfaceVariant` (`row.id` unselected): **15.42:1** Light, **12.84:1** Dark (PASS).
  - `onSurfaceVariant` on `surfaceVariant` (`RungOneButton`/`ProviderTileButton` unselected): **7.82:1** Light, **6.32:1** Dark (PASS).
  - `primary` on `surfaceContainerLow` (`RungOneButton`/`ProviderTileButton` selected): **4.90:1** Light, **6.52:1** Dark (PASS).
- **Emulator accessibility services check (`adb -s emulator-5556 shell pm list packages`):** confirmed both `com.google.android.marvin.talkback` (external) and `com.google.android.accessibility.switchaccess` (external) are installed on `emulator-5556` (API 36).
- **Grep across `app/src/` for callers/tests:** confirmed no test asserts `"C"`, `"S"`, or `"A"` header letters directly, no test asserts `270.dp`, and all existing tests (`PolishScreenLayoutTest`, `PolishScreenProviderTilesTest`, `PolishRemoveDeviceTest`, `Eg1LocalPolishUiDeviceTest`, `CloudDisclosureAndPrivacyPageDeviceTest`) stay compatible.

## 3. Design

1. **`PolishScreen.kt` (ONLY imports, line 149 wrapper `ChoiceTileGroup`, `RungHeader`, `ErrorLine`, and `RungOneButton`) and `PolishChoiceTiles.kt` (`ChoiceTileGroup` / `LocalChoiceTilesStacked`):**
   - `RungHeader(text: String, error: Boolean = false, modifier: Modifier = Modifier)`: add `modifier.semantics { heading() }` to `Text`.
   - `ErrorLine(text: String)`: add `Modifier.semantics { liveRegion = LiveRegionMode.Polite }` to `Text`.
   - Shared `ChoiceTileGroup(labels: List<String>, modifier: Modifier = Modifier, content: @Composable FlowRowScope.() -> Unit)` + `LocalChoiceTilesStacked` in `PolishChoiceTiles.kt`:
     - Uses `BoxWithConstraints(modifier.fillMaxWidth())`, `LocalDensity.current`, and `rememberTextMeasurer()` (external) at `MaterialTheme.typography.labelLarge`.
     - Computes available slot width per item `(maxWidth - 9.dp * (labels.size - 1)) / labels.size` and widest label need (measured label width + `20.dp` horizontal padding budget).
     - Stacks whenever `density.fontScale >= 1.35f` OR any label need exceeds slot width.
     - Provides `LocalChoiceTilesStacked provides stacked` around a `FlowRow` (`FlowRowScope` (external) extends `RowScope` (external), so caller `Modifier.weight(1f)` compiles untouched on both Rung 1 and Rung 2!): apply `Modifier.selectableGroup()` once to that `FlowRow` for both stacked and three-across layouts, with `maxItemsInEachRow = if (stacked) 1 else labels.size`, `horizontalArrangement = Arrangement.spacedBy(9.dp)`, `verticalArrangement = Arrangement.spacedBy(9.dp)`, and `height(IntrinsicSize.Min)` when `!stacked` so non-stacked tiles stay equal height and grow together if needed.
   - `RungOneButton`:
     - Replace `.height(72.dp)` with `.heightIn(min = 72.dp)` and when `!LocalChoiceTilesStacked.current`, `.fillMaxHeight()`.
     - Remove `maxLines = 1, overflow = TextOverflow.Ellipsis` and keep `MaterialTheme.typography.labelLarge` at the user's full system-selected scale (never shrinking text).
     - When `stacked == true`, lay out `glyph(fg)` + `Text(label, style = MaterialTheme.typography.labelLarge, color = fg)` in a full-width horizontal `Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically)`. When `stacked == false`, keep the centered vertical `Column`.

2. **`PolishCloudRungs.kt`:**
   - **Rung 2 provider tiles (`CloudRungs` + `ProviderTileButton`):**
     - Replace the raw `Row` around `CloudProviders` with `ChoiceTileGroup(labels = CloudProviders.map { it.capabilities().displayName })` while keeping `Modifier.weight(1f)` on each `ProviderTileButton`.
     - Inside `ProviderTileButton`: read `val stacked = LocalChoiceTilesStacked.current`; replace `.height(76.dp)` with `.heightIn(min = 76.dp)` + `.let { if (stacked) it else it.fillMaxHeight() }`; remove `maxLines = 1` and keep full `MaterialTheme.typography.labelLarge`. When `stacked == true`, lay out `ProviderTile`, `Text(name)` (`Modifier.weight(1f)`), and optional `hasKey` dot in a full-width horizontal `Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), ...)`. When `stacked == false`, keep the centered vertical `Column` + `TopEnd` dot. Preserve `.selectable(selected, enabled, role = Role.RadioButton, onClick)` and `.semantics(mergeDescendants = true) { contentDescription = if (hasKey) "$name, key connected" else name }`.
   - **Key field rejection announcement (`KeyRung.FIELD`):**
     - Mark `supportingText`'s `Text(hint, ...)` with `Modifier.semantics { liveRegion = LiveRegionMode.Polite }`.
     - On `OutlinedTextField`'s `modifier`, expose `SemanticsProperties.Error` (external) with the live failure reason (`Modifier.semantics { if (failed) error(hint) }`) so TalkBack announces both the error state on focus and the polite failure update when Check fails or key save fails. (Verify in `CloudDisclosureAndPrivacyPageDeviceTest` that Material `OutlinedTextField` does not clobber the custom `error(hint)` message.)
   - **Rung 3/4 headers:**
     - Pass `modifier = Modifier.weight(1f)` to `RungHeader("3 · KEY CONNECTED", ...)` so it wraps cleanly beside `"Remove"` at 200% scale.
     - Update `"4 · MODEL"` row to `horizontalArrangement = Arrangement.spacedBy(12.dp)` and `Modifier.weight(1f)` + `TextAlign.End` on the `countLine` `Text`.
   - **Search `"Clear"` (`ModelRung`):**
     - Replace `Text("Clear", ... .clickable { query = "" })` with `TextButton(onClick = { query = "" }) { Text("Clear") }` (>= 48 dp touch target + `Role.Button`).
   - **`"C"`, `"S"`, `"A"` capability headers (`ModelRung`):**
     - Apply `Modifier.clearAndSetSemantics { contentDescription = "Cost, speed, accuracy" }` on the `"C"`, `"S"`, `"A"` `Row` so TalkBack reads one clear column label instead of 3 unmerged single-letter stops.
   - **Model `Card` list (`ModelRung`):**
     - Add `.selectableGroup()` to the list `Column` (with `heightIn(max = if (LocalDensity.current.fontScale >= 1.35f) 360.dp else 270.dp)`).
     - On each `Card`: set `onClick = { if (!selected) onPick(row.id) }`, `enabled = !saving && row.selectable`, and `modifier = Modifier.fillMaxWidth().semantics { this.selected = selected; role = Role.RadioButton }` so an active selected model (including a saved-but-unavailable one) is announced as `Selected` (`RadioButton`) and never `Disabled`, while `locked` non-selected rows (`!row.selectable`) and in-flight `saving` stay disabled.
     - Allow `Text(row.id, ...)` to wrap to its full length (zero `maxLines` cap, zero `TextOverflow.Ellipsis`), inside `FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), itemVerticalAlignment = Alignment.CenterVertically)` so `row.tag` flows cleanly below `row.id` as needed even for 256-char model IDs at 320 dp and 200% scale.
     - Resolve selected-row foreground color FIRST with `onSecondaryContainer` on `secondaryContainer`: `row.id` uses `when { selected -> MaterialTheme.colorScheme.onSecondaryContainer; locked -> MaterialTheme.colorScheme.onSurfaceVariant; else -> MaterialTheme.colorScheme.onSurface }`; `row.tag` uses `if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.primary`; `row.note` uses `when { selected -> MaterialTheme.colorScheme.onSecondaryContainer; locked -> MaterialTheme.colorScheme.error; else -> MaterialTheme.colorScheme.onSurfaceVariant }` (preserving `"Not available with this key"` and model ID at **6.07:1** Light / **6.08:1** Dark when saved and unavailable).

## 3b. MANDATORY for placement-affecting plans — ownership justification

`ChoiceTileGroup` and `LocalChoiceTilesStacked` live in a small sibling UI helper file (`PolishChoiceTiles.kt`, `com.envi.wispr.ui`) shared by `PolishScreen.kt` and `PolishCloudRungs.kt` so `PolishScreen.kt` stays under `PolishScreenLayoutTest`'s strict `< 450`-line limit even when combined with sibling PR #716 (`origin/fix/cloud-reactivation-disclosure`, which adds 71 lines to `PolishScreen.kt` -> 430 combined lines). `RungHeader`, `ErrorLine`, and `RungOneButton` stay in `PolishScreen.kt`, and cloud-specific changes stay in `PolishCloudRungs.kt`, preserving all `PolishScreenLayoutTest` boundaries.

## 4. MANDATORY — contract deltas

- `ChoiceTileGroup` / `LocalChoiceTilesStacked`: shared choice-group wrapper that applies `Modifier.selectableGroup()` to its `FlowRow`, keeps 3-across layout when labels fit at `< 1.35f` font scale, and switches to stacked full-width horizontal tiles when `fontScale >= 1.35f` or any label + padding exceeds slot width.
- `RungHeader`: gains optional `modifier: Modifier = Modifier` parameter (backward-compatible default) and always sets `SemanticsProperties.Heading`.
- `ErrorLine`: sets `SemanticsProperties.LiveRegion` (external) `= LiveRegionMode.Polite`.
- `RungOneButton`: height becomes `heightIn(min = 72.dp)`, adapts horizontally when stacked, keeps `labelLarge` unshrunk, and removes `maxLines = 1` / `TextOverflow.Ellipsis`.
- `ProviderTileButton`: height becomes `heightIn(min = 76.dp)`, adapts horizontally when stacked via `LocalChoiceTilesStacked`, keeps `labelLarge` unshrunk, and removes `maxLines = 1`.
- Key-field `OutlinedTextField`: exposes `SemanticsProperties.Error` (external) with the live failure `hint` while `failed` is true, and its `supportingText` sets `LiveRegionMode.Polite`.
- `ModelRung`: `"Clear"` becomes a `TextButton` (`Role.Button`, `>= 48 dp`); `"C"`/`"S"`/`"A"` row collapses into single semantics node `"Cost, speed, accuracy"`; active model `Card` keeps `enabled = !saving && row.selectable` and carries `Role.RadioButton` + `selected = selected`; `row.id` wraps without line cap; `row.id`, `row.tag`, and `row.note` resolve `selected` first with `onSecondaryContainer`.

## 5. MANDATORY — end-to-end state and lifecycle audit

- **Rung 1 options (`RungOne.entries`):** all 3 (`OFF`, `THIS_PHONE`, `CLOUD`) render through `ChoiceTileGroup` + `RungOneButton` with `heightIn(min = 72.dp)`, `Role.RadioButton`, and `selected` state.
- **Rung 2 providers (`CloudProviders`):** all 3 (`OPENAI`, `GEMINI`, `CLAUDE`) render through `ChoiceTileGroup` + `ProviderTileButton` with `heightIn(min = 76.dp)`, `Role.RadioButton`, and `selected` state.
- **Key field states (`KeyRung.FIELD`):** idle (`failed = false`), checking (`failed = false`), rejected Check / failed key save (`failed = true`, `supportingText` polite live region + field `SemanticsProperties.Error` (external) == `hint`), empty listing (`failed = false`).
- **Model row states in `ModelRung`:** enumerated all combinations of `selected`, `row.selectable`, `row.access`, and `saving`:
  - `selected = true, access = AVAILABLE/UNVERIFIED, row.selectable = true, saving = false`: `enabled = true`, `selected = true`, `Role.RadioButton`, tap is safe no-op, `secondaryContainer` + `onSecondaryContainer` (>= 6.07:1).
  - `selected = true, access = UNAVAILABLE, row.selectable = true, saving = false` (saved model became unavailable): `enabled = true`, `selected = true`, `Role.RadioButton`, tap is safe no-op, `"Not available with this key"` rendered in `onSecondaryContainer` on `secondaryContainer` (**6.07:1** Light / **6.08:1** Dark).
  - `selected = false, row.selectable = true, saving = false`: `enabled = true`, `selected = false`, `Role.RadioButton`, tap calls `onPick(row.id)`.
  - `row.selectable = false` (`access = UNAVAILABLE`, non-saved): `enabled = false`, dimmed container, `error` note color (**5.35:1+**).
  - `saving = true`: `enabled = false` across all rows during pending write.
- **Configuration change / process death:** no new mutable UI state introduced; layout adapts reactively on recomposition.

## 6. MANDATORY — downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| `ChoiceTileGroup` + `RungOneButton` | `PolishScreen` (`Off`, `This phone`, `Cloud`) | Fixed `72.dp` + `maxLines = 1` + `Ellipsis` in fixed `Row` | Stacked at `>= 1.35f` / narrow slot, `heightIn(min = 72.dp)`, full `labelLarge`, callbacks untouched | Line 149 + `RungOneButton` | `PolishAccessibilityDeviceTest` |
| `ChoiceTileGroup` + `ProviderTileButton` | `CloudRungs` (`OpenAI`, `Gemini`, `Claude`) | Fixed `76.dp` + `maxLines = 1` in unstackable `Row` | Stacked at `>= 1.35f` / narrow slot, `heightIn(min = 76.dp)`, full `labelLarge` | Yes | `PolishAccessibilityDeviceTest`, `PolishRemoveDeviceTest`, `CloudDisclosureAndPrivacyPageDeviceTest` |
| `RungHeader` `heading()` + `modifier` | `PolishScreen`, `PolishCloudRungs`, `PolishLocalControls` | Plain `Text`, no heading semantics | All rung headers gain `heading()`; `3 · KEY CONNECTED` takes `Modifier.weight(1f)` | Yes (`PolishCloudRungs` only) | `PolishAccessibilityDeviceTest` |
| `ErrorLine` + key-field `supportingText` `liveRegion` + `error(hint)` | `PolishScreen`, `PolishCloudRungs`, `PolishLocalControls`, `ProcessingPreferenceCard` | No `LiveRegion`, generic/missing field error semantics | Polite announcement when errors appear; field exposes rejection `hint` in error semantics | Yes (`PolishCloudRungs` field) | `PolishAccessibilityDeviceTest`, `CloudDisclosureAndPrivacyPageDeviceTest` |
| `ModelRung` `"Clear"`, `"C/S/A"`, `Card` semantics, full ID wrap & contrast | `CloudRungs` (`KeyRung.CONNECTED`) | Raw clickable `Text`, 3 cryptic stops, `enabled = !selected`, `maxLines = 1` ID, `primary`/`onSurfaceVariant`/`error` on `secondaryContainer` | `TextButton` (`>= 48 dp`), merged `"Cost, speed, accuracy"`, `enabled = !saving && row.selectable` + `Role.RadioButton` + `selected`, unbounded ID + `FlowRow` badge, `onSecondaryContainer` priority when `selected` | Yes | `PolishAccessibilityDeviceTest`, `CloudDisclosureAndPrivacyPageDeviceTest` |

## 7. MANDATORY — failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| Narrow screen + 200% font scale on Rung 1 / Rung 2 | `320–360 dp` portrait/landscape with `fontScale = 2.0f` | `ChoiceTileGroup` + `RungOneButton` / `ProviderTileButton` | Full-width horizontal tiles with full-size `labelLarge` text, zero clipping or truncation | Unchanged | N/A |
| Check or key-save fails | `ProviderModelDiscoveryClient` / repository | `KeyRung.FIELD` `OutlinedTextField` | Polite TalkBack announcement of failure `hint`, field error semantics carries `hint`, Retry enabled | Nothing saved | User edits key and taps `Retry` |
| Saved model becomes `ModelAccess.UNAVAILABLE` | Live model probe | `ModelRung` `Card` | Row stays visible, `selected = true`, `enabled = true`, `"Not available with this key"` at >= 6.07:1 contrast | Saved model preserved until user picks another | User taps another model |
| Tapping already-active model `Card` | User / TalkBack activates selected card (`enabled = true`) | `ModelRung` `Card` `onClick` | Card stays selected; `if (!selected)` prevents redundant write | Unchanged | N/A |
| Long typed/saved model ID (up to 256 chars) | User search / saved model | `ModelRung` `Card` | Complete model ID wraps cleanly across lines with `row.tag` flowing below as needed | Unchanged | N/A |

## 8. MANDATORY — caller-visible signals audit

- `SemanticsProperties.Heading` on `RungHeader`: signals section boundaries to TalkBack heading navigation.
- `SemanticsProperties.LiveRegion` (external) (`Polite`) on `ErrorLine` and key-field `supportingText`, plus `SemanticsProperties.Error` (external) on the key field: announces dynamic errors and exposes failure reason on focus.
- `SemanticsProperties.Selected` + `Role.RadioButton` + `enabled` on `ModelRung` `Card`: active model (even if unavailable) is `selected = true, enabled = true` (never `Disabled`); non-saved unavailable models remain `enabled = false`.
- `clearAndSetSemantics { contentDescription = "Cost, speed, accuracy" }` on header `Row`: replaces raw `"C"`, `"S"`, `"A"` stops with one plain description.

## 9. MANDATORY — fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Selected `ModelRung` ID, tag, or note (including unavailable saved model) | `MaterialTheme.colorScheme.onSecondaryContainer` | `EnviousWisprTheme.kt` | Paired foreground token for `secondaryContainer` across Light (`6.07:1`), Dark (`6.08:1`), and dynamic color | `selected` checked BEFORE `locked`; contrast ratio `>= 4.5:1` on `secondaryContainer` in both Light and Dark | N/A | `ModelRung` (`row.id`, `row.tag`, `row.note`) |

## 10. File-by-file changes

Production files:
- `app/src/main/java/com/envi/wispr/ui/PolishScreen.kt` (ONLY imports, line 149 `Row(...)` -> `ChoiceTileGroup(...)`, `RungHeader`, `ErrorLine`, and `RungOneButton` — PR #716's callbacks, `pendingCloudActivationName` (external), and `CloudReactivationDialog` (external) untouched)
- `app/src/main/java/com/envi/wispr/ui/PolishChoiceTiles.kt` (shared `ChoiceTileGroup` and `LocalChoiceTilesStacked` extracted from `PolishScreen.kt` so combined PR #716 + PR #723 stays `< 450` lines)
- `app/src/main/java/com/envi/wispr/ui/PolishCloudRungs.kt` (`CloudRungs` provider tile `ChoiceTileGroup`, `ProviderTileButton`, `KeyRung.FIELD` polite live region + `error(hint)` semantics, `3 · KEY CONNECTED` / `4 · MODEL` header weights, `ModelRung` `TextButton("Clear")`, merged `"C"/"S"/"A"` semantics, `Card` `enabled`/`selected`/`Role.RadioButton`, unbounded `row.id` + `FlowRow` badge, `onSecondaryContainer` priority contrast fix)

Tests and plan:
- `app/src/androidTest/java/com/envi/wispr/ui/CloudDisclosureAndPrivacyPageDeviceTest.kt` (extend existing Check-rejection / Retry scenario to assert `SemanticsProperties.Error` (external) == `"OpenAI rejected this key."` on the key field and `LiveRegionMode.Polite` on supporting text)
- `app/src/androidTest/java/com/envi/wispr/ui/PolishAccessibilityDeviceTest.kt` (Compose UI tests on real `PolishScreen` covering 100% and 200% `fontScale` at `320.dp` & `360.dp` with full `labelLarge` scale and zero visual overflow, headings, `ErrorLine` `liveRegion`, `"Clear"` `>= 48 dp` `Role.Button`, `"Cost, speed, accuracy"` merged header & 0 cryptic `"C"/"S"/"A"` nodes, active model `Card` `isSelected` + `isEnabled` + `Role.RadioButton`, saved-but-unavailable model `Card` `selected` + `enabled` + no-op tap + both rendered `row.id` and `"Not available with this key"` `>= 4.5:1` contrast in Light/Dark, and complete 256-char typed-model ID wrap at `320.dp` + 200% scale)
- `docs/feature-requests/plan-2026-12-26-a11y-polish-tiles.md`

## 11. Testing

1. **Class of every new/updated test:**
   - `PolishAccessibilityDeviceTest` and `CloudDisclosureAndPrivacyPageDeviceTest` extensions: **Product Outcome** (when any row fails, a user at 200% font scale sees clipped/shrunk/truncated `"Off"`/`"This phone"`/`"Cloud"`, `"OpenAI"`/`"Gemini"`/`"Claude"`, or truncated long model IDs; a TalkBack/Switch Access user misses Polish headings, key-rejection / error announcements, or `"Clear"` button role/target; hears `"Disabled"` on the active or saved-unavailable model; or reads `< 4.5:1` text on the selected model card).
2. **What revert would turn each test red?**
   - Restoring `height(72.dp)`, `maxLines = 1`, or shrinking `labelLarge` in `RungOneButton` turns the Rung 1 200%-scale test red (`hasVisualOverflow` (external), height, or font-size assertion fails).
   - Removing `ChoiceTileGroup` stacking or restoring `height(76.dp)` / `maxLines = 1` in `ProviderTileButton` turns the Rung 2 200%-scale test red.
   - Removing `heading()` from `RungHeader` or `liveRegion` from `ErrorLine` turns the semantics assertions red.
   - Removing `liveRegion` on key-field `supportingText` or `error(hint)` on `OutlinedTextField` turns the extended `CloudDisclosureAndPrivacyPageDeviceTest` assertion red.
   - Reverting `TextButton("Clear")` to raw clickable `Text` turns the `Role.Button` and `>= 48.dp` size checks red.
   - Removing `clearAndSetSemantics` from `"C"/"S"/"A"` turns the cryptic `"C"/"S"/"A"` count check and `"Cost, speed, accuracy"` assertion red.
   - Restoring `enabled = !saving && row.selectable && !selected` on `ModelRung` `Card` turns `assertIsEnabled()` on the active model card red.
   - Restoring `locked` precedence over `selected` on `row.id` or `row.note`, or using `primary`/`onSurfaceVariant` on `selected` cards turns the Light/Dark `>= 4.5:1` contrast test red.
   - Restoring `maxLines = 1` or `2` on `row.id` turns the 256-char typed-model ID wrap test red.
3. **What is deliberately NOT tested, and why?**
   - Physical S26 dictation/insertion/ASR/model-loading: untouched heart path and engines.
   - PR #716 `CloudReactivationDialog` (external): owned by PR #716 and tested there.

### 11.1 Hardware UAT spec

Not required (`Hardware UAT: N` in Preface — no heart path or native runtime change). Scoped `PAR-102` and `PAR-103` emulator acceptance (executed on API 36 `emulator-5556` with `settings put system font_scale 2.0`, `font_scale` (external), `com.google.android.marvin.talkback` (external), and `com.google.android.accessibility.switchaccess` (external)):
- **Compose UI tests (`emulator-5556`):** run `PolishAccessibilityDeviceTest`, `CloudDisclosureAndPrivacyPageDeviceTest`, `PolishRemoveDeviceTest`, and `Eg1LocalPolishUiDeviceTest`.
- **TalkBack pass (`font_scale` = 2.0):** navigate AI Polish by heading across `1 · WHERE POLISH RUNS` .. `4 · MODEL`, trigger a rejected Check and verify TalkBack speaks the rejection reason, focus the active/saved model card and verify it announces `"Selected"` (not `"Disabled"`), and focus/activate `"Clear"` in `"Search models"`.
- **Switch Access pass:** traverse and operate Rung 1 mode tiles, Rung 2 provider tiles, model cards, and `"Clear"`.
- **Portrait + Landscape narrow-layout visual pass (`font_scale` = 2.0, Light & Dark):** inspect screenshots in both orientations to confirm zero clipping, zero mid-word splitting, and crisp readable selected-card text.
- **Phone state to restore afterwards:** restore `font_scale` to `1.0`, disable TalkBack and Switch Access, and clear any temporary staged test settings.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `PolishAccessibilityDeviceTest` | Product Outcome | Real `PolishScreen` at `1.0f` and `2.0f` `fontScale` (`320.dp` & `360.dp`): full `labelLarge` scale, zero visual overflow, `>= 72/76.dp` tile heights, `heading()` on rungs, `liveRegion` on `ErrorLine`, `"Clear"` `Role.Button >= 48.dp`, `"Cost, speed, accuracy"` merged header (0 `"C"/"S"/"A"` nodes), active model `isSelected` + `isEnabled` + `Role.RadioButton`, saved-unavailable model `selected` + `enabled` + no-op click + both rendered `row.id` and `"Not available with this key"` `>= 4.5:1` Light/Dark contrast, 256-char typed ID complete wrap | Reverting any fix listed in §11.2 |
| `CloudDisclosureAndPrivacyPageDeviceTest` | Product Outcome | Existing Check rejection / Retry fixture also proves `SemanticsProperties.Error` (external) carries rejection reason and `supportingText` has `LiveRegionMode.Polite` | Removing `error(hint)` or `liveRegion` on key field |
| `PolishScreenLayoutTest` & `PolishScreenProviderTilesTest` | Drift Guard / Product Outcome | Function placement in `PolishScreen.kt`/`PolishCloudRungs.kt` and file `< 450` lines | Moving composables across files |

## 12. Blast radius & rollback

- **Modules touched:** `:app` only (`PolishScreen.kt`, `PolishChoiceTiles.kt`, `PolishCloudRungs.kt`, plus tests and plan).
- **Deliberately NOT touched:** `PolishLocalControls.kt`, `PolishLadder.kt`, `PolishStatusChip.kt`, `AppShell.kt`, `AppNavigation.kt`, `SettingsComponents.kt`, `SettingsPages.kt`, `Provider.kt`, `PrivacyPage.kt`, `:llama-android`, `:mnn-android`, `:accelerator-benchmark`.
- **Exact rollback:** `git revert <commit-sha>` cleanly restores both UI files and tests.

## 13. Ship criteria specific to THIS change

**Target:** Pass if `RungOneButton` and `ProviderTileButton` keep `labelLarge` unshrunk with `hasVisualOverflow == false` at `fontScale = 2.0f` on `320.dp`/`360.dp`, `RungHeader` exposes `Heading`, key-field rejection exposes `LiveRegionMode.Polite` + `SemanticsProperties.Error` (external), `"Clear"` exposes `Role.Button >= 48.dp`, `"C"/"S"/"A"` emits zero cryptic nodes, active and saved-unavailable model `Card`s are `isSelected` + `isEnabled` + `Role.RadioButton` with `>= 4.5:1` Light/Dark text contrast, 256-char model IDs wrap completely, TalkBack + Switch Access + 200% portrait/landscape emulator UAT passes, and `scripts/measure-tests.sh` reports `0 failures 0 errors 0 skipped` | Verify: `scripts/measure-tests.sh`

- [ ] `"Off"`, `"This phone"`, and `"Cloud"` read cleanly at full system text size without clipping or ellipsis at 200% font scale and narrow widths.
- [ ] `"OpenAI"`, `"Gemini"`, and `"Claude"` stack cleanly without clipping at 200% font scale and narrow widths.
- [ ] AI Polish section headers navigate as TalkBack headings, key rejection announces politely, `"Clear"` is a `>= 48 dp` button reachable by TalkBack and Switch Access, `"C/S/A"` headers announce as `"Cost, speed, accuracy"`, the active (or saved-unavailable) cloud model announces as selected (not disabled), full long model IDs wrap cleanly, and selected model tags/notes have `>= 4.5:1` contrast in light and dark themes.

## 13b. Known limits

none at Gate 2.

## 14. Open questions

none.

## 15. Related

- Audit report: `/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/12/20261226-123823-android-5h-swarm-sprint-ac86/audit/accessibility-ui-audit.md` (A11Y-P0-1, A11Y-P0-2, A11Y-P1-8, A11Y-P1-12, A11Y-P2-3)
- Stacked base PR #704 (`origin/fix/privacy-cloud-disclosure` @ `779ad4d7`) and sibling open PR #716 (`origin/fix/cloud-reactivation-disclosure`)
- Parity rows: `PAR-102`, `PAR-103` (`docs/enviouswispr-android-parity-spec.md`)
