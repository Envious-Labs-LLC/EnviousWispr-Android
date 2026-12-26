# Audit P1-3 & P2-5 — Main-Thread Notices Read, Unvirtualized Dictionary List, Main-Thread Import & Exhaustive Consent `when` — 2026-12-26

GitHub issue: none (verified audit findings P1-3 and P2-5 from `20261226-123823-android-5h-swarm-sprint-ac86`). Tier: SMALL. Status: APPROVED (founder autopilot 2026-12-26).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code
mixed_pr: true

Detected lanes: `Code` (`app/**`) and `Docs/dev-tooling` (this plan). Obligations: `tests`, `codex-review`, `cited-symbols`, plus `hardware-uat` skipped with the reason below (emulator Compose tests and Dictionary/Licenses screen checks by `@uat-verifier`).

**PAR rows closed:** none.

**Hardware UAT:** N — settings-screen rendering and off-main-thread file/parse work only. Zero change to capture, ASR, polish, insertion, model loading, or what the dictation path reads from the vocabulary store (`CustomTermRepository` is untouched).

Consolidation: none needed. `LicensesPage` becomes the single owner of reading the notices (today the activity reads them and threads a `String` through `EnviousWisprApp`).

## Preface — User Rubric

1. **Who is this user in this moment?** **Priya Ramachandran** (staff SWE, imported ~1,500 teammate and project names from Contacts and a Mac vocabulary export). She opens EnviousWispr's settings, taps the Dictionary tab, types a name in the search box, or pastes her Mac export into Import.
2. **What do they see today?** Every cold open or rotation of settings stalls while ~1 MB of license text is decoded on the main thread, even though she never opens Licenses. The Dictionary tab builds all 1,500 rows at once on open and on every search keystroke and selection tap, so typing lags. Import parses up to 2 MB on the main thread, freezing the screen.
3. **What do they see after?** Settings opens without the license read. The Dictionary list builds only the rows on screen, so search and selection stay responsive. Import parses and writes off the main thread; the result line appears when it finishes, exactly as today.

### Cross-persona check

- **Dr. Elena Vasquez** (few words, privacy-first): no visible change except Licenses briefly shows "Loading notices" on first open.
- **TalkBack user:** rows keep the same semantics (`toggleable` in selection mode, "More options for …" on the kebab); a lazy list announces the same rows as they scroll in.

## 0. TL;DR

Move the two notices asset reads out of `SettingsActivity.onCreate` into `LicensesPage` (loaded on `Dispatchers.IO` via `produceState`, rendered as lazy paragraphs once loaded so a saved scroll position restores against the full list); replace the Dictionary tab's `ScreenContainer` + eager `Column { entries.forEachIndexed { key(entry.key) { … } } }` with a `LazyColumn` + `itemsIndexed(entries, key = { _, e -> e.key })` drawn as the same single card; run `importCustomTerms`'s parse (and its suspend Room read/write) off the main thread on `Dispatchers.Default` (compute-bound text work, `kotlin-patterns.md` RULE: dispatchers-are-explicit-at-the-io-boundary); give `DictionaryLearningControls`' action `when` explicit `PREPARING, SAVE_OFF_FAILED` arms instead of `else`.

## 1. Problem

From `privacy-app-audit.md` P1-3 and P2-5 (re-verified on `origin/main` `1d96cc53`):

1. `SettingsActivity.onCreate` (`SettingsActivity.kt:110-117`) reads `THIRD_PARTY_NOTICES.txt` (185,464 bytes) and `THIRD_PARTY_NOTICES_RUST.txt` (831,130 bytes) with `assets.open(...).bufferedReader().use { it.readText() }` on the main thread on every activity creation, and holds the ~1M-char `String` for the activity's lifetime, passed through `EnviousWisprApp(licenseNotices = …)` (`AppShell.kt:47`) to `LicensesPage(notices)` (`AppShell.kt:366`). `LicensesPage` then lays the whole string out as ONE `Text`, so opening Licenses also measures ~1M characters on the main thread.
2. `DictionaryScreen` (`DictionaryScreen.kt:755-878`) renders inside `ScreenContainer` (`SettingsComponents.kt:59-88`, one `LazyColumn` with one `item { Column { content() } }`), and the word list is `Card { Column { entries.forEachIndexed { index, entry -> key(entry.key) { DictionaryTermRow(…); HorizontalDivider() } } } }`. Every row is composed and measured whenever `entries` or `selected` changes (each search keystroke, each selection toggle). The custom-word store caps at 2,000 words, plus learned-only rows.
3. `DictionaryViewModel.importCustomTerms` (`DictionaryViewModel.kt:238-251`) runs `customTermRepository.list()`, `VocabularyTransfer.preview(input, existing)` (`VocabularyCore.kt:97`) and `customTermRepository.applyImport(preview)` inside `updateCustomTerms`, which launches on `viewModelScope` (`Dispatchers.Main.immediate`) with no dispatcher switch. `applyContactsImport` directly below already wraps its write in `withContext(Dispatchers.IO)`.
4. P2-5: `DictionaryLearningControls`' action `when (state)` (`DictionaryScreen.kt:394-414`) ends with `else -> TextButton(… dictionary_learning_disable …)` over the closed 7-value `DictionaryConsent.State` (`DictionaryConsent.kt:34`), so `PREPARING` and `SAVE_OFF_FAILED` are implicit and a new state would silently get a Turn off button (`kotlin-patterns.md` RULE: exhaustive-when-no-else).

## 2. Goals & non-goals

### 2.1 Goals
- No asset read in `SettingsActivity.onCreate`; the notices are read only when Licenses is shown, on `Dispatchers.IO`, with the exact two fallback sentences of today when an asset is missing.
- The Licenses page renders the notices lazily (one item per blank-line-separated paragraph) so opening it does not lay out ~1M characters at once.
- The Dictionary word list composes only visible rows, keyed by `DictionaryListEntry.key`, keeping today's look (one bordered card with dividers), header controls, selection bar, search field, message/error lines, empty-state card, and the row menu staying on its word when a word is added above it.
- `importCustomTerms`' parse runs on `Dispatchers.Default` (with the suspend Room read and write inside the same block, which are main-safe from any dispatcher); messages and error text unchanged.
- `DictionaryLearningControls`' action `when` is exhaustive with no `else`; behavior for `PREPARING` and `SAVE_OFF_FAILED` unchanged (a Turn off button).

### 2.2 Non-goals
- No change to `ScreenContainer`, `SettingsPages.kt`, `HistoryScreen`, the search catalog, or any other page.
- No sticky (always-visible) search or controls: today they scroll with the list, and they still will. (A focused search field stays composed when scrolled off screen because Compose pins focused lazy items, so typing is not interrupted.)
- No change to `VocabularyTransfer`, `CustomTermRepository`, import limits, or message copy.
- No change to how `DictionaryScreen` reads the file picker (already on `Dispatchers.IO`).

## 2.5 Grounding brief — MANDATORY before §3

### 1. Trace producer → owner → consumer, end to end
- Notices: assets `app/src/main/assets/THIRD_PARTY_NOTICES*.txt` (generated by `scripts/generate-notices.py`) → read in `SettingsActivity.onCreate` → `EnviousWisprApp(licenseNotices)` (removed) → `LicensesPage(notices)`. `git grep licenseNotices` finds only `AppShell.kt:47,366`, `SettingsActivity.kt:294`, and `AppShellShapeTest.kt:38,42`. No other consumer of the string.
- Dictionary rows: `DictionaryViewModel.state` → `DictionaryUiState.entries` (`dictionaryListEntries`) → `AppShell.kt:235` `DictionaryScreen(entries = state.dictionary.entries, …)` → rows.
- Import: `VocabularyImportDialog` / file picker → `onImport` → `DictionaryViewModel.importCustomTerms` → `VocabularyTransfer.preview` → `CustomTermRepository.applyImport` (a suspend Room transaction).

### 2. Find the existing authority before proposing one
- Lazy list pattern: `HistoryScreen.kt:93-170` (`LazyColumn` with the same content padding as `ScreenContainer` and `items(transcripts, key = { it.id })`).
- IO pattern: `DictionaryViewModel.previewContactsImport` / `applyContactsImport` (`withContext(Dispatchers.IO)`), and `AppShell.kt:356` (`withContext(Dispatchers.IO)` inside a `LaunchedEffect` for a file check).
- Card look: `CardDefaults` container `surfaceContainerLow`, `brandCardBorder()` (1 dp `outlineVariant`), `MaterialTheme.shapes.medium` = `RoundedCornerShape(16.dp)` (`EnviousWisprTheme.kt:162`).

### 3. Read prior attempts and live direction
- The `key(entry.key)` wrapper exists so "a word added above an open menu never moves the menu to another word" (`DictionaryScreen.kt:861`); lazy item keys keep that promise.
- `AppShellShapeTest` pins `EnviousWisprApp(state, licenseNotices, actions)` (removed); the #218 split intent (one joined state + one actions holder) is preserved by pinning `(state, actions)`.
- `TriggerNameTest` reads `ui/LicensesPage.kt` as user-facing text; the new "Loading notices" line passes its rules (no "right button" phrasing).

### 4. Name the lifecycle, trust and process boundaries a naive design would miss
- Lazy keys must be unique or `LazyColumn` throws. `DictionaryListEntry.key` is `"term:<id>"` (unique row id) or `"learned:<form>"` where learned-only rows come from `byForm` grouping minus claimed forms (`DictionaryListEntry.kt:16,34-43`): unique by construction, and the prefixes cannot collide. Header items use fixed non-prefixed keys (`"controls"`, `"search"`, `"message"`, `"error"`, `"empty"`), which cannot collide with `"term:*"` or `"learned:*"`.
- A row's `menuExpanded` is plain `remember` inside `DictionaryTermRow`; with lazy items it lives with the item's key, as it does today with `key()`. Selection, edit and delete targets stay in `DictionaryScreen` (unchanged `remember`).
- `produceState` is scoped to the Licenses page composition: leaving the page cancels an in-flight read and frees the text; rotation re-reads once (no longer on every settings open).
- `importCustomTerms`: `updateCustomTerms` still launches on `viewModelScope`; only the body moves to IO, and the message/error `MutableStateFlow` writes stay on the main dispatcher after `withContext` returns. Cancellation still propagates (rethrown in `updateCustomTerms`).

### 5. Prove the high-risk premises
- Asset sizes measured: 185,464 + 831,130 bytes; split on blank lines gives 623 + 2,541 paragraphs, the largest 5,234 chars (`python3` count over the asset files), so per-item layout stays small.
- Compose pins a focused item in a lazy list (`LocalPinnableContainer` (external), used by `focusable`), so the focused search field survives scrolling; verified by the new device test row in §11.

## 3. Design

1. **`ui/SettingsActivity.kt`** (lines ~110-117 and the `licenseNotices = thirdPartyNotices,` (removed) argument only): delete the `thirdPartyNotices` (removed) read; call `EnviousWisprApp(state = …, actions = actions)`. No other change (review prompt code untouched).

2. **`ui/AppShell.kt`**: drop the `licenseNotices: String` (removed) parameter; `SettingsPage.Licenses -> LicensesPage()`.

3. **`ui/LicensesPage.kt`**:
   ```kotlin
   internal suspend fun loadLicenseNotices(
       open: (String) -> InputStream,
       io: CoroutineDispatcher = Dispatchers.IO,
   ): List<String> = withContext(io) {
       val text = readNotice(open, "THIRD_PARTY_NOTICES.txt", "Third-party notices are unavailable in this build.") +
           "\n\n" + readNotice(open, "THIRD_PARTY_NOTICES_RUST.txt", "Notices for the dictionary word reader are unavailable in this build.")
       text.split("\n\n").map { it.trim('\n') }.filter(String::isNotBlank)
   }
   ```
   `readNotice` keeps today's `runCatching { open(name).bufferedReader().use { it.readText() } }.getOrElse { … }` (rethrowing `CancellationException`, and calling `ensureActive()` between the two assets so backing out skips reading the Rust notices). The composable:
   ```kotlin
   @Composable internal fun LicensesPage() {
       val assets = LocalContext.current.assets
       val paragraphs by produceState<List<String>?>(null, assets) { value = loadLicenseNotices(assets::open) }
       val loaded = paragraphs
       if (loaded == null) {
           // Outside the list: the notices LazyColumn is first composed with every paragraph, so a scroll position
           // saved across rotation is applied to the full list instead of being clamped to a two-item list.
           Column(/* ScreenContainer's padding, spacing and alignment */) { subtitle; Notice("Loading notices") }
       } else {
           LazyColumn(/* ScreenContainer's padding, spacing and alignment */) {
               item { subtitle Text (SettingsPage.Licenses.subtitle) }
               items(loaded) { Text(it, bodySmall, onSurfaceVariant, Modifier.fillMaxWidth().widthIn(max = 900.dp)) }
           }
       }
   }
   ```
   `ScreenContainer` only takes a single `ColumnScope` slot (one lazy item), so a page that needs per-paragraph items owns its `LazyColumn`, exactly as `HistoryScreen` does. Same padding (`20/20/8/28 dp`), `spacedBy(16.dp)`, centered, `widthIn(max = 900.dp)`.
   **Alternative rejected:** keeping one `Text(notices)` inside `ScreenContainer` would still lay out ~1M chars on the main thread at first open.

4. **`ui/DictionaryScreen.kt`**:
   - Replace `ScreenContainer { … }` with `LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20, 20, 8, 28 dp), horizontalAlignment = CenterHorizontally)` with NO `verticalArrangement` spacing (rows must touch). Header items (selection bar or controls row; search field; message; error; empty-state card) each get `Modifier.fillMaxWidth().widthIn(max = 900.dp)` and a 16 dp bottom gap (spacer/padding), reproducing `ScreenContainer`'s `spacedBy(16.dp)` between them.
   - Rows: `itemsIndexed(entries, key = { _, e -> e.key }, contentType = { _, _ -> "word" }) { index, entry -> Column(Modifier.fillMaxWidth().widthIn(max = 900.dp).wordCardSlice(first = index == 0, last = index == entries.lastIndex)) { DictionaryTermRow(…same args…); if (index < entries.lastIndex) HorizontalDivider() } }`.
   - `wordCardSlice` (private `Modifier` extension, ~20 lines): clips/fills `surfaceContainerLow` with a `RoundedCornerShape` whose top corners are 16 dp only on the first row and bottom corners only on the last, and draws `brandCardBorder()` by stroking the full rounded rectangle extended past the segment's top/bottom (when not first/last) and clipped to the segment, so the stacked rows draw one continuous card outline identical to today's `Card(border = brandCardBorder())`.
   - Remove the `key` import if unused.
   - P2-5: replace `else ->` with `DictionaryConsent.State.PREPARING, DictionaryConsent.State.SAVE_OFF_FAILED -> TextButton(onClick = { setEnabled(false) }) { Text(stringResource(R.string.dictionary_learning_disable)) }`. Make `DictionaryLearningControls` `internal` (was `private`) so the device test can render each state (`kotlin-patterns.md` RULE: internal-is-the-right-default-inside-app).
   **Alternative rejected:** one `Card` per row (HistoryScreen style) changes the look; `stickyHeader` (external) for search changes behavior (non-goal).

5. **`vocabulary/ui/DictionaryViewModel.kt`**:
   ```kotlin
   internal suspend fun importVocabulary(
       input: String,
       existing: suspend () -> List<CustomTerm>,
       apply: suspend (ImportPreview) -> CustomTermImportResult,
       compute: CoroutineDispatcher = Dispatchers.Default,
   ): CustomTermImportResult = withContext(compute) { apply(VocabularyTransfer.preview(input, existing())) }
   ```
   `importCustomTerms` calls `importVocabulary(input, { customTermRepository.list().map(CustomTermRecord::term) }, { customTermRepository.applyImport(it) })` inside `updateCustomTerms`, then builds the same message string. The seam takes lambdas because `CustomTermRepository` is a final class over Room, which a JVM test cannot construct; the real view-model path (wiring and result message) is covered on the device with an in-memory Room database (§11).
   **Not moved (recorded, plan review r1 P1):** `dictionaryListEntries` in the view model's `combine` stays on the main dispatcher. The search field's text round-trips through that same state (`DictionaryUiState.search`), and making it asynchronous is the known Compose text-field desync (dropped or jumping characters while typing). Its cost at 2,000 terms is measured (JVM timing, evidence in the run folder) and the emulator jank comparison in §11.1 decides whether a follow-up is needed.

## 3b. MANDATORY for placement-affecting plans — ownership justification

Notices move from the activity to `LicensesPage`, the only consumer: the page that shows them owns reading them, and the shell loses a pass-through parameter (thinner `AppShell`). `importVocabulary` lives beside its only caller in `DictionaryViewModel.kt`.

## 4. MANDATORY — contract deltas

| Symbol | Before | After |
|---|---|---|
| `EnviousWisprApp` | `(state, licenseNotices: String, actions)` (removed) | `(state, actions)` |
| `LicensesPage` | `(notices: String)` | `()` (reads assets itself) |
| `loadLicenseNotices` | — | new `internal suspend` (list of paragraphs) |
| `importVocabulary` | — | new `internal suspend` |
| `DictionaryLearningControls` | `private` | `internal` |

## 5. MANDATORY — end-to-end state and lifecycle audit

- Notices: read per Licenses visit, cancelled with the page, never held by the activity. Config change: re-read once if Licenses is showing.
- Dictionary: `selected`, `editTarget`, `deleteTarget`, dialogs: unchanged `remember`/`rememberSaveable` in `DictionaryScreen`. Lazy list state is created fresh per tab visit, like `ScreenContainer`'s today.
- Import: same `viewModelScope` job; message cleared before launch and set after, as today.

## 6. MANDATORY — downstream consumer matrix

| Consumer | Impact |
|---|---|
| `AppShellShapeTest.theRootTakesStatePlusGroupedActions` | updated regex to `(state: AppUiState, actions: AppActions)` |
| `TriggerNameTest` (reads `LicensesPage.kt`) | unaffected; new copy compliant |
| `SettingsSearchDeviceTest:226` (Licenses title chrome) | unaffected |
| `AppShellNavigationTest` | does not assert Dictionary rows (`grep` clean) |
| Dictation path (`CustomTermRepository.observeTerms`) | untouched |

## 7. MANDATORY — failure-mode × caller table

| Failure | Caller | Result |
|---|---|---|
| Notices asset missing/unreadable | `LicensesPage` | that half shows today's fallback sentence |
| Licenses left mid-read | `produceState` | coroutine cancelled; nothing shown |
| Import parse/validation throws | `updateCustomTerms` | same error text as today (exception message) |
| Import cancelled (VM cleared) | `updateCustomTerms` | `CancellationException` rethrown, as today |

## 8. MANDATORY — caller-visible signals audit

New visible line: "Loading notices" until the read completes (sub-second). No message/error copy changes. No telemetry or log changes.

## 9. MANDATORY — fallback source-of-truth audit

Fallback sentences are moved verbatim from `SettingsActivity` to `LicensesPage.kt`; the unit test pins them with literals.

## 10. File-by-file changes

Production:
- `app/src/main/java/com/envi/wispr/ui/SettingsActivity.kt` — remove notices read and argument.
- `app/src/main/java/com/envi/wispr/ui/AppShell.kt` — drop parameter; `LicensesPage()`.
- `app/src/main/java/com/envi/wispr/ui/LicensesPage.kt` — `loadLicenseNotices`, lazy page.
- `app/src/main/java/com/envi/wispr/ui/DictionaryScreen.kt` — `LazyColumn` + `itemsIndexed`, `wordCardSlice`, exhaustive `when`, `internal` controls.
- `app/src/main/java/com/envi/wispr/vocabulary/ui/DictionaryViewModel.kt` — `importVocabulary` on IO.

Tests:
- `app/src/test/java/com/envi/wispr/ui/AppShellShapeTest.kt` — signature regex.
- `app/src/test/java/com/envi/wispr/ui/LicenseNoticesTest.kt` (new, JVM).
- `app/src/test/java/com/envi/wispr/vocabulary/ui/ImportVocabularyTest.kt` (new, JVM).
- `app/src/androidTest/java/com/envi/wispr/ui/DictionaryLazyListDeviceTest.kt` (new, Compose).
- `app/src/androidTest/java/com/envi/wispr/ui/LicensesPageDeviceTest.kt` (new, Compose).
- `app/src/androidTest/java/com/envi/wispr/vocabulary/ui/DictionaryImportDeviceTest.kt` (new; real `DictionaryViewModel` over an in-memory `CustomTermRepository`).

Docs: this plan.

## 11. Testing

| Test | Class | When it fails, the user sees | Revert that turns it red |
|---|---|---|---|
| `LicenseNoticesTest.noticesAreReadOnTheGivenDispatcherNotTheCaller` | Product Outcome | settings freezes reading licenses | drop `withContext(io)` |
| `LicenseNoticesTest.bothNoticesAppearInOrderAsParagraphs` | Product Outcome | Licenses missing or reordered text | change join/split |
| `LicenseNoticesTest.aMissingMainNoticeShowsItsSentenceAndKeepsTheRustNotices` / `aMissingRustNoticeShowsItsSentenceAndKeepsTheMainNotices` | Product Outcome | blank Licenses page or crash | remove `getOrElse` fallback |
| `ImportVocabularyTest.importReadsParsesAndWritesOffTheCallersThread` | Product Outcome | Dictionary freezes on large import | drop `withContext(compute)` |
| `ImportVocabularyTest.importSavesThePreviewParsedAgainstTheWordsAlreadyKept` | Product Outcome | imported words not saved | pass wrong preview |
| `AppShellShapeTest` (updated) | Drift Guard | — | re-add `licenseNotices` (removed) |
| `DictionaryLazyListDeviceTest.twoThousandWordsComposeOnlyTheVisibleRows` | Product Outcome | Dictionary tab lags with a large list | restore eager `Column` (all 2,000 kebabs composed) |
| `DictionaryLazyListDeviceTest.scrollingReachesTheLastWord` | Product Outcome | words past the first screen unreachable | — |
| `DictionaryLazyListDeviceTest.anOpenMenuStaysOnItsWordWhenAWordIsAddedAbove` | Product Outcome | Delete on the wrong word | key by index |
| `DictionaryLazyListDeviceTest.searchFieldKeepsFocusWhenScrolledAway` | Product Outcome | keyboard drops mid-search | — |
| `DictionaryLazyListDeviceTest.everyLearningStateShowsItsAction` | Product Outcome | wrong/missing Turn on/Turn off button | change an arm |
| `DictionaryImportDeviceTest.pastedWordsAreSavedAndReported` | Product Outcome | Import reports nothing or saves nothing | stop calling `importVocabulary` / drop the message |
| `LicensesPageDeviceTest.aRestoredLicensesPageKeepsTheReadersPlace` (`StateRestorationTester`: scroll deep into the Rust notices, emulate save/restore, wait for load, same paragraph visible) | Product Outcome | rotation sends the reader back to the top | compose the list during loading |
| `LicensesPageDeviceTest.licensesShowNoticesFromTheApk` | Product Outcome | Licenses page empty | break asset read |

All JVM rows use literals for expected values and a named single-thread executor for the dispatcher-thread assertion (no sleeps). Device rows use `waitUntil` on semantics.

### 11.1 Hardware UAT spec
Not heart path (skip-note). Emulator checks by `@uat-verifier`: run the three new device test classes; on the same emulator with the same 2,000-word fixture (staged on the emulator only), compare `origin/main` and the candidate: reset `adb shell dumpsys gfxinfo com.envi.wispr reset` before each action and record the janky-frame count after it: open Dictionary, type the same four-character query once the list is ready, and toggle selection on three matching rows; open Dictionary with a staged large list (via Import paste of a generated list on the emulator only) and confirm one continuous card, dividers, menus, selection, search; open Settings → Licenses and confirm paragraphs render after the brief loading line, light and dark.

### 11.2 Other obligations
`./gradlew :app:testDebugUnitTest`, `scripts/measure-tests.sh` (0 failures/errors/skips), `:app:compileDebugAndroidTestKotlin`, `scripts/check-visibility.py`, `scripts/check-cited-symbols.py`.

## 12. Blast radius & rollback

`:app` UI and one view-model function. Not touched: `ScreenContainer`, `SettingsPages.kt`, `HistoryScreen`, `CustomTermRepository`, `VocabularyTransfer`, review-prompt code in `SettingsActivity`. Rollback: `git revert <sha>`; no persisted state changes.

## 13. Ship criteria specific to THIS change

**Target:** `SettingsActivity.onCreate` opens no asset; Dictionary with 2,000 words composes fewer than 100 rows (virtualization regression check) and janky-frame counts for opening, typing, and selection are compared individually against `origin/main` (the typing result decides whether to investigate entry building; if that work causes missed frames, open a follow-up); import body runs off the caller's thread; `when (state)` has no `else`; `scripts/measure-tests.sh` reports 0 failures/errors/skips | Verify: `scripts/measure-tests.sh` + `DictionaryLazyListDeviceTest` on the emulator.

- [ ] Dictionary looks the same (one card, dividers, rounded ends) with 0, 1 and many words, in light and dark.
- [ ] Licenses shows the full notices after a brief loading line.

## 13b. Known limits

- Rotation while on Licenses re-reads the assets once (off the main thread). Acceptable; caching across visits would hold ~2 MB for nothing.
- Search and controls still scroll away with the list (unchanged behavior, see §2.2).
- `dictionaryListEntries` (filter + sort per keystroke) stays on the main dispatcher; see §3.5. A follow-up moves it only if the emulator jank comparison shows it missing frames.

## 14. Open questions

none.

## 15. Related

- Audit: `privacy-app-audit.md` P1-3, P2-5.
- `HistoryScreen.kt` lazy pattern; `#218` view-model split; `#574` Rust notices.
