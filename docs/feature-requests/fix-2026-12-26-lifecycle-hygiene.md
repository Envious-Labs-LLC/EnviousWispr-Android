# Fix Wave 3B Lifecycle & Hygiene Findings (F-06, P2-2, P2-3, P2-4): 2026-12-26

No standalone GitHub issue (Wave 3B verified audit batch from `audit/heart-audit.md` F-06 and `audit/privacy-app-audit.md` P2-2, P2-3, P2-4). Tier: MEDIUM. Status: APPROVED (founder autopilot 2026-12-26). Codex: Plan R2 addressed (2 P2 verification wording items folded inline). Scope-approved: founder autopilot 2026-12-26 (single Wave 3B PR per coordinator assignment `#61` — 9 tightly scoped production files, <300 added lines; filename `docs/feature-requests/fix-2026-12-26-lifecycle-hygiene.md` mandated by coordinator assignment `#61`).

Evidence folder (outside the repo): `/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/12/20261226-123823-android-5h-swarm-sprint-ac86/fix-lifecycle-hygiene/`. Code read at `origin/main` commit `1d96cc53`.

Consolidation: three small sites. (1) `FeedbackController`: delete eager `init` store read so `open()` is the sole store-read/hydration owner. (2) `SnippetTransferActions`: move split `rememberSaveable`/`remember` import, review, and pending export snapshot state into one `SnippetTransferViewModel` owner and port `DictionaryScreen.kt`'s cancellation-safe SAF cleanup pattern. (3) `ReadinessDiagnostics`: centralize runnable vs requested speech-model selection so `speechModelRow`, `requiredWorkingBytes`, `requiredStorageBytes`, `storageRow`, and `SettingsPages.kt` share one truth.

## Preface: Lane + Hardware UAT declaration

- **Lane:** Code
- **PAR rows closed:** none (lifecycle hygiene, storage-estimation accuracy, and feedback recovery fixes).
- **Hardware UAT:** Y (emulator check via `@uat-verifier` after clean Codex code review; physical S26 covered by combined sprint build at sprint close).

## Preface — User Rubric

1. **Who is this user in this moment?** Priya (power user configuring Cohere Small, importing/exporting snippets, or sending a bug report) and Meera (everyday user dictating on a 6–8 GB phone).
2. **Why would they want this?** Idle memory stays lean after editing a dictated word; rotating the phone never wipes an in-progress snippet import/review or exports stale snippets; choosing the smaller Cohere Small speech model reports accurate free-space needs; and a transient storage glitch or corrupt state file never permanently locks them out of sending feedback.
3. **How would they invoke it?** Passive (edit-learning check, backgrounding screens, rotating during Snippets import/review/export, opening Permissions after switching speech engines, opening Send Feedback).
4. **What app are they in?** EnviousWispr Settings (History, Storage, Snippets, Permissions, Send Feedback), Quick Add Word dialog, and any third-party editor during post-dictation edit watch.
5. **What is their natural input?** Rotating while pasting a large CSV or reviewing snippet selections; tapping Export then cancelling or failing write; choosing Cohere Small with ~600–650 MB free; opening Send Feedback after a transient I/O error or corrupted `state.json`.
6. **What does success feel like?** Nothing breaks or disappears: drafts, review checkboxes, and export snapshots survive rotation; failed exports leave no broken half-written file behind; Permissions accurately reflects Cohere Small vs Parakeet storage; and Send Feedback recovers on reopen.
7. **What does wrong-not-broken look like?** An empty or half-written export file silently left in Downloads, a false "A saved report couldn't be delivered" banner when no report exists, or a permanent disabled feedback form until app data is wiped.
8. **What would a power user hack around this to get?** Re-pasting snippets after every rotation, manually deleting 0-byte export files, freeing extra space needlessly for Cohere Small, or clearing app storage to restore Feedback.
9. **What level of control would they want?** Zero new settings — existing surfaces behave reliably.

## 1. Problem & Audit Findings Covered

1. **Heart F-06 (`PasteAccessibilityService.kt`):** `private val editLanguage by lazy { com.envi.wispr.polish.MlKitLanguageDetector(applicationContext) }` keeps an ML Kit native language-ID client resident at idle in the long-lived default UI process after the first dictionary-edit check and never closes it in `onDestroy()`, violating `architecture-rules.md` `RULE: no-idle-cost` and `Closeable` discipline.
2. **Privacy/App P2-2 (lifecycle-aware Compose collection & `SnippetTransferActions`):**
   - `HistoryScreen.kt`, `StoragePage.kt`, and `QuickAddWordActivity.kt` use lifecycle-unaware `collectAsState()`, continuing flow collection while backgrounded (`kotlin-patterns.md` `RULE: compose-state-is-hoisted-and-lifecycle-aware`).
   - `SnippetTransferActions.kt` splits `importing` (`rememberSaveable`) from `pasted`, `format`, `review`, `selected`, and `exportSnapshot` (plain `remember`): rotating the phone wipes pasted text, resets format to `AUTO`, drops the review batch and checkbox selections, and loses `exportSnapshot` (silently falling back to `current` instead of the validated launch snapshot).
   - `SnippetTransferActions.kt`'s `writeFile` (`CreateDocument`) callback does not delete the empty/partial SAF document created by the picker when validation, stream open, serialization, close, or coroutine cancellation aborts the export (unlike `DictionaryScreen.kt`).
3. **Privacy/App P2-3 (`ReadinessDiagnostics.kt` & `SettingsPages.kt`):**
   - `ReadinessDiagnostics.requiredStorageBytes`, `requiredWorkingBytes`, and `storageRow` hardcode `ModelManifest.parakeet` (~667.8 MB) even when the user chose `SpeechEngine.COHERE_SMALL` (~488.5 MB), causing inaccurate fresh-download estimates both on clean setup and when switching from Parakeet to Cohere Small (`Get & use`).
   - `SettingsPages.kt` omits `speechEngine` and `readiness.speechEnginesReady` from `storageRefreshKey`, hardcodes `ModelManifest.parakeet` in `remainingCache`, and does not pass `speechEngine` into `ReadinessDiagnostics.storageRow`.
4. **Privacy/App P2-4 (`FeedbackController.kt` & `FeedbackStore.kt`):**
   - If `store.read()` fails once during `FeedbackController.init`, `loaded` remains `false` for the entire process lifetime; `open()` never retries hydrating `loaded` and `draft`, permanently disabling editing and sending feedback. Meanwhile `open()` maps any `store.read()` failure via `getOrDefault(true)` to a false `"A saved report couldn't be delivered"` warning even when no report exists.
   - If `feedback/state.json` becomes truncated, malformed JSON, invalid schema/field type, or oversized (`> MAX_BYTES`), `FeedbackStore.load()` throws on every startup with no quarantine/recovery, permanently locking the user out of sending bug reports even across restarts.

## 2. Goals & Non-Goals

### 2.1 Goals
- **G1 (F-06):** Remove the service-scoped lazy `editLanguage` field from `PasteAccessibilityService.kt` and scope `MlKitLanguageDetector(applicationContext).use { ... }` per dictionary-edit check on `Dispatchers.Default`, matching `AccessibilityInsertionRunner.kt`.
- **G2 (P2-2):** Switch `HistoryScreen.kt`, `StoragePage.kt`, and `QuickAddWordActivity.kt` from `collectAsState` to `collectAsStateWithLifecycle`.
- **G3 (P2-2):** Consolidate `SnippetTransferActions` import, review, selection, and pending export snapshot state into a `SnippetTransferViewModel` (retaining arbitrarily large supported pastes, review batches, selections, and exact export snapshots across rotation, clearing cleanly on cancel/import/process death), remove `exportSnapshot ?: current`, and port `DictionaryScreen.kt`'s `CoroutineStart.UNDISPATCHED` + `finally` + `NonCancellable` + `DocumentsContract.deleteDocument` partial-file cleanup pattern wholesale (`writeSnippetExport`).
- **G4 (P2-3):** Separate the runnable speech model (`runnableSpeechModel`, governing `speechModelRow` and `requiredWorkingBytes`) from the requested speech model (`speechEngine.descriptor`, governing missing-download bytes in `requiredStorageBytes` whenever `!chosenSpeechReady`), keeping the download advisory neutral (`ready = null`) above the working floor, and update `SettingsPages.kt` `storageRefreshKey`, `remainingCache`, and `storageRow(...)`.
- **G5 (P2-4):** Delete `FeedbackController`'s eager `init` store read so `open()` owns the sole store read and hydration per opening (hydrating when unloaded, preserving an already-loaded draft, showing `UNAVAILABLE_PROBLEM` when still unloaded after a failed read, and showing `UNDELIVERED_PROBLEM` only when a successfully read document establishes that condition), and quarantine corrupt `feedback/state.json` to `state.json.corrupt` inside `FeedbackStore.load()` (failing closed if quarantine rename fails, never quarantining on transient `IOException`).

### 2.2 Non-Goals & Strict Do-Not-Touch Boundaries
To avoid collisions with parallel Wave 3 PRs, this PR strictly excludes:
- `AppShell.kt`, `DeveloperPage.kt`, `DictionaryScreen.kt`, `SettingsActivity.kt`, `ReadinessViewModel.kt`, `SettingsPages.kt` lines 680–850 (`autoPasteNotice`/`autoPasteRowSubtitle`, patched in PR #699), `EditorInputSession.kt`, `AccessibilityInsertionRunner.kt`, `DictionaryEditWatch.kt`, and `SnippetsPage.kt`.
- `HistoryScreen.kt` `findActivity()`/`ClipboardManager` boundary extraction (out of scope for this slice).
- `QuickAddWordActivity.kt` `produceState` theme-preference read (only `collectAsState` -> `collectAsStateWithLifecycle` is in scope).

## 3. Grounding Brief (Producer -> Owner -> Consumer)

1. **F-06 (`PasteAccessibilityService.kt`):**
   - Producer: `DictionaryEditWatch` hands `FinishedClaim` to `PasteAccessibilityService.learnDictionaryEdit`.
   - Owner: `PasteAccessibilityService.learnDictionaryEdit` checks language via `MlKitLanguageDetector` on `Dispatchers.Default` inside `withTimeoutOrNull(EDIT_LANGUAGE_BUDGET_MS)` and resolves via `CleanupLanguagePolicy.resolve`.
   - Consumer: `learnDictionaryEdit` gates dictionary judging on `CleanupLanguage.Known("en")`.
   - Verified callers: `/usr/bin/grep -rn "editLanguage" app/src/` hits only `PasteAccessibilityService.kt:405` and `:432`.
2. **P2-2 (`HistoryScreen.kt`, `StoragePage.kt`, `QuickAddWordActivity.kt`, `SnippetTransferActions.kt`):**
   - Verified Flow types:
     - `HistoryInsertionRecovery.sessionRecoveredIds`: `StateFlow<Set<Long>>` -> `.collectAsStateWithLifecycle()`.
     - `AppPreferences.state`: `Flow<AppPreferencesState>` -> `.collectAsStateWithLifecycle(initialValue = null)`.
     - `QuickAddWordViewModel.state`: `StateFlow<QuickAddUiState>` -> `.collectAsStateWithLifecycle()`.
   - `androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0` is already a dependency (`app/build.gradle.kts:275`), used by `OnboardingScreen.kt`.
   - `SnippetTransferActions` is called only from `SnippetsPage.kt:70`. Proven SAF cleanup pattern lives in `DictionaryScreen.kt:637-699`.
3. **P2-3 (`ReadinessDiagnostics.kt`, `SettingsPages.kt`):**
   - Producer: `ReadinessViewModel` emits `AppReadiness(modelsChecked, speechModelReady, speechEnginesReady, ...)`; `TranscriptionScreen` persists `speechEngine` when **Get & use** is tapped before the model downloads.
   - Owner: `ReadinessDiagnostics` computes `speechModelRow`, `requiredWorkingBytes`, `requiredStorageBytes`, and `storageRow`.
   - Consumer: `SettingsPages.PermissionsPage` measures `remainingCache` via `produceState(key1 = storageRefreshKey)` and renders `storageRow`.
   - Verified callers: `/usr/bin/grep -rn "requiredStorageBytes\|requiredWorkingBytes\|storageRow" app/src/` hits only `ReadinessDiagnostics.kt`, `SettingsPages.kt`, and `ReadinessDiagnosticsTest.kt`.
4. **P2-4 (`FeedbackController.kt`, `FeedbackStore.kt`):**
   - Producer/Owner: `FeedbackStore` owns atomic JSON persistence of `FeedbackDocument` under `synchronized(lock)` at `noBackupFilesDir/feedback/state.json`. `FeedbackController` owns in-memory `FeedbackFormState`.
   - Verified callers of `FeedbackController`: only `FeedbackScreen.kt` (which immediately calls `controller.open(savedConsent)` in `DisposableEffect`) and `AppShellNavigationTest.kt` (which opens `FeedbackScreen` first). No caller reads `controller.state` before `open()`. Background delivery uses `FeedbackDelivery.recover()` directly on `FeedbackStore`.
   - Verified corruption exception types in `FeedbackStore.kt` and `FeedbackModels.kt`: `JSONException`, `IllegalArgumentException` (`require`, `valueOf`), and `IllegalStateException` (`strictString`/`strictLong` `error(...)`). `IOException` is transient and must NOT quarantine.

## 4. Detailed Design

### 4.1 F-06 — Per-Check Scoped `MlKitLanguageDetector` (`PasteAccessibilityService.kt`)
- Delete `private val editLanguage by lazy { com.envi.wispr.polish.MlKitLanguageDetector(applicationContext) }`.
- Inside `learnDictionaryEdit`'s `withContext(Dispatchers.Default)` block:
  ```kotlin
  val language = withContext(Dispatchers.Default) {
      val languageStart = android.os.SystemClock.elapsedRealtime()
      withTimeoutOrNull(EDIT_LANGUAGE_BUDGET_MS) {
          com.envi.wispr.polish.MlKitLanguageDetector(applicationContext).use { detector ->
              com.envi.wispr.cleanup.CleanupLanguagePolicy.resolve(detector.detect(candidate.context))
          }
      }.also { languageMs = android.os.SystemClock.elapsedRealtime() - languageStart }
  }
  ```
- Matches `AccessibilityInsertionRunner.kt` (`MlKitLanguageDetector(service).use { ... }`). `MlKitLanguageDetector` handles idempotent `MlKit.initialize` and safe `close()`.

### 4.2 P2-2 — Lifecycle-Aware Collection & `SnippetTransferActions`
- **Lifecycle-aware collection:**
  - `HistoryScreen.kt`: replace `collectAsState()` with `collectAsStateWithLifecycle()`.
  - `StoragePage.kt`: replace `collectAsState(initial = null)` with `collectAsStateWithLifecycle(initialValue = null)`.
  - `QuickAddWordActivity.kt`: replace `collectAsState()` with `collectAsStateWithLifecycle()`.
- **`SnippetTransferActions.kt` ViewModel session ownership:**
  - Add `internal class SnippetTransferViewModel : ViewModel()` in `SnippetTransferActions.kt`, obtained via `viewModel()`.
  - Holds `importing: Boolean`, `pasted: String`, `format: SnippetFormat`, `review: SnippetImport?`, `selected: Set<String>`, `exportSnapshot: SnippetLibrary?`, and `notice: String` via Compose `mutableStateOf` properties.
  - Methods:
    - `startImport()` -> resets `pasted = ""`, `format = SnippetFormat.AUTO`, `review = null`, `selected = emptySet()`, sets `importing = true`.
    - `updatePasted(text: String)` / `selectFormat(format: SnippetFormat)` / `dismissImport()` (clears `importing`, `pasted`, `format`).
    - `openReview(batch: SnippetImport)` -> sets `importing = false`, `pasted = ""`, `format = SnippetFormat.AUTO`, `review = batch`, `selected = batch.candidates.mapTo(mutableSetOf()) { it.id }`.
    - `toggleSelection(id: String, checked: Boolean)` / `dismissReview()` (clears `review`, `selected`).
    - `stageExport(snapshot: SnippetLibrary)` / `takeExportSnapshot(): SnippetLibrary?` (consumes and clears `exportSnapshot`).
  - All transient import/review/export state shares one lifecycle policy: survives rotation regardless of paste size (including >65,536-char CSV/JSON pastes, review batches, checkbox selections, and pending `exportSnapshot`), and clears cleanly on cancel, successful import, or process death with zero split survival.
- **`SnippetTransferActions.kt` SAF export & partial-file cleanup:**
  - Remove `exportSnapshot ?: current`. When `writeFile` (`CreateDocument`) returns a non-null `uri`:
    - Consume `val snapshot = transferViewModel.takeExportSnapshot()`.
    - If `snapshot == null` (process recreation cleared the staged launch snapshot while the picker was open), launch `CoroutineStart.UNDISPATCHED` under `NonCancellable + Dispatchers.IO` to delete the newly created empty SAF document via `DocumentsContract.deleteDocument` and call `showError(...)` asking the user to tap Export again (reporting whether the empty file was removed).
    - If `busy` is already true when a `uri` returns, delete the unused empty SAF document via `CoroutineStart.UNDISPATCHED` under `NonCancellable + Dispatchers.IO` so it is never leaked.
    - Otherwise launch `CoroutineStart.UNDISPATCHED` calling `writeSnippetExport(...)`:
      - Validate `SnippetTransfer.validateLibrary(snapshot)` before opening the output stream.
      - Open `openOutput() ?: throw IOException("Couldn't open the snippet file for writing.")`, write and close via `.use { SnippetSerializer.writeTo(snapshot, it) }`, and set `completed = true` inside `withContext(ioDispatcher)` immediately after `.use` closes cleanly.
      - In `finally`, if `!completed`, run `withContext(NonCancellable + ioDispatcher) { runCatching { deleteIncomplete() }.getOrDefault(false) }`.
      - For non-cancellation failures (`IllegalArgumentException` or `Exception`), append `" The incomplete file was removed."` or `" An incomplete file may remain, so delete it before trusting it."`.
      - Rethrow `CancellationException` after deleting the incomplete file.

### 4.3 P2-3 — Speech-Engine-Aware Storage Estimation (`ReadinessDiagnostics.kt`, `SettingsPages.kt`)
- Add two focused helpers on `ReadinessDiagnostics`:
  - `fun runnableSpeechModel(readiness: AppReadiness, speechEngine: SpeechEngine = SpeechEngine.DEFAULT): ModelDescriptor` — returns `(SpeechEngine.resolve(speechEngine) { engine -> engine.descriptor.takeIf { engine in readiness.speechEnginesReady } }?.engine ?: speechEngine).descriptor`. Used by `speechModelRow` and `requiredWorkingBytes`.
  - `private fun chosenSpeechReady(readiness: AppReadiness, speechEngine: SpeechEngine): Boolean` — returns `speechEngine in readiness.speechEnginesReady || (readiness.speechEnginesReady.isEmpty() && readiness.speechModelReady)`.
- Add `speechEngine: SpeechEngine = SpeechEngine.DEFAULT` parameter to `requiredStorageBytes`, `requiredWorkingBytes`, and `storageRow`:
  - `requiredWorkingBytes`: when `readiness.modelsChecked && readiness.speechModelReady`, adds `remainingCache(runnableSpeechModel(readiness, speechEngine))`.
  - `requiredStorageBytes`:
    - `val chosen = speechEngine.descriptor`
    - `val runnable = runnableSpeechModel(readiness, speechEngine)`
    - If `!chosenSpeechReady(readiness, speechEngine)`: adds `chosen.files.sumOf { it.expectedBytes }`.
    - Adds `remainingCache(chosen)`.
    - If `readiness.speechModelReady && runnable.id != chosen.id`: also adds `remainingCache(runnable)` so `requiredStorageBytes >= requiredWorkingBytes` invariant always holds during an engine switch.
  - `storageRow`: passes `speechEngine` to both `requiredWorkingBytes` and `requiredStorageBytes`; keeps the download advisory (`available >= workingRequired && available < totalRequired`) neutral (`ready = null`).
- Cross-product matrix (`PolishMode.OFF` baseline, `LOW_STORAGE_THRESHOLD_BYTES = 134_217_728L`):

| `speechEngine` | `speechEnginesReady` | `speechModelReady` | `requiredWorkingBytes` | `requiredStorageBytes` | `storageRow` at example free space |
|---|---|---|---|---|---|
| `PARAKEET` | `{}` | `false` | `134_217_728` | `802_052_482` | At `650_000_000`: neutral advisory (`ready = null`) |
| `COHERE_SMALL` | `{}` | `false` | `134_217_728` | `622_690_617` | At `650_000_000`: Ready (`ready = true`) |
| `COHERE_SMALL` | `{PARAKEET}` | `true` | `134_217_728` (+ `parakeet` cache) | `622_690_617` (+ caches) | At `600_000_000`: `speechModelRow` Parakeet Ready (`true`), `storageRow` neutral Cohere advisory (`ready = null`) |
| `COHERE_SMALL` | `{PARAKEET, COHERE_SMALL}` | `true` | `134_217_728` (+ `cohere` cache) | `134_217_728` (+ `cohere` cache) | At `134_217_728`: Ready (`ready = true`) |
| Any | `{}` (legacy test fixture) | `true` | `134_217_728` (+ `chosen` cache) | `134_217_728` (+ `chosen` cache) | Backwards-compatible |

- In `SettingsPages.kt` (lines ~434–485 + removing unused `ModelManifest` import):
  - Include `speechEngine` and `readiness.speechEnginesReady` in `storageRefreshKey`.
  - Compute `runnableSpeech = ReadinessDiagnostics.runnableSpeechModel(readiness, speechEngine)` and `chosenSpeech = speechEngine.descriptor`, measuring `EngineCache.remainingBytes` for each distinct model id (`buildMap` deduplicates when equal).
  - Pass `speechEngine` to `ReadinessDiagnostics.storageRow(storageReadiness, readiness, providerSettings, speechEngine)`.

### 4.4 P2-4 — `FeedbackStore` Corrupt-JSON Quarantine & `FeedbackController` Single-Owner Hydration
- **`FeedbackStore.kt`:**
  - Add `internal const val CORRUPT_SUFFIX = ".corrupt"`.
  - In `load()`:
    - If `!file.exists()`, return `FeedbackDocument()`.
    - In `try`: check `require(file.length() <= MAX_BYTES)` before `file.readText(Charsets.UTF_8)` and `FeedbackDocument.read(JSONObject(text))`.
    - In `catch (error: Exception)`:
      - Only `JSONException`, `IllegalArgumentException`, and `IllegalStateException` trigger quarantine. Any other exception (notably `IOException`) is rethrown immediately without touching `file`.
      - Move `file` to `File(file.parentFile, file.name + CORRUPT_SUFFIX)` (null-safe on `parentFile`) via `Files.move(..., StandardCopyOption.REPLACE_EXISTING)`.
      - If the move fails, attach the move error via `error.addSuppressed(moveError)` and rethrow `error` (fail closed so corrupt bytes are preserved untouched at `file`).
      - Log shape-only diagnostics (`DebugLogger.warn("FeedbackStore", "Quarantined corrupt feedback state: ${error.javaClass.simpleName}")`) and return `FeedbackDocument()`.
- **`FeedbackController.kt`:**
  - Delete the eager `init` block completely so `open()` is the sole store-read/hydration path.
  - Add `internal constructor(...)` with default production collaborators (`store`, `mainDispatcher`, `ioDispatcher`, `loadSnapshot`, `defaultConsent`, `telemetryStatus`, `feedbackDestination`, `scheduleDelivery`, `isOnline`, `feedbackContext`, `graphemeCount`); keep `private constructor(context: Context)` and `FeedbackController.of(context)` identical.
  - In `open(restoredConsent)`:
    - Increment `generation`, set `presentation = token`, `phase = if (phase == SAVING) SAVING else EDITING`, `problem = null`, `includeDiagnostics = restoredConsent ?: defaultConsent()`, `diagnostics = null`, `snapshotLoading = true`.
    - In `scope.launch`:
      1. Read `val doc = withContext(ioDispatcher) { runCatching { store.read() }.getOrNull() }`.
      2. If `generation == token && !mutable.value.loaded && doc != null`: hydrate `draft = initialDraft(doc)`, `loaded = true`, `problem = null` immediately (before waiting on diagnostics snapshot).
      3. Load `val snapshot = withContext(ioDispatcher) { runCatching { loadSnapshot() }.getOrNull() }`.
      4. If `generation == token`: compute `problem`:
         - `!current.loaded` -> `UNAVAILABLE_PROBLEM` (`"Feedback isn't available right now. Your message will stay here."`)
         - `doc != null && hasUndeliveredWarning(doc)` -> `UNDELIVERED_PROBLEM` (`"A saved report couldn't be delivered. It is still on this phone."`)
         - else -> `current.problem` (a failed `store.read()` after hydration never falsely claims an undelivered report exists, and any draft-save error emitted while `snapshot` was loading is preserved).

## 5. Async Edge-Case Enumeration

- **Interrupted:** `onDestroy()` cancels `historyScope` during `learnDictionaryEdit` -> `MlKitLanguageDetector.use` closes detector on `Dispatchers.Default`; leaving `SnippetsPage` during export -> `CoroutineStart.UNDISPATCHED` + `finally` `NonCancellable + Dispatchers.IO` deletes incomplete SAF file; closing `FeedbackScreen` during `open()` -> `generation != token` drops stale UI updates.
- **Deleted:** Absent `state.json` returns `FeedbackDocument()`; file disappearing mid-read throws `IOException` (not quarantined).
- **Mutated:** User edits feedback while `snapshot` loads -> `loaded` is already `true`, so draft and any draft-save error are preserved; rotating during Snippets import/review/export preserves `SnippetTransferViewModel` state intact.
- **Concurrent:** Deleting eager `init` closes the `init`-vs-`open()` race completely; overlapping `open()` calls gate updates on `generation == token`; `FeedbackStore` serializes reads/quarantine/writes under `synchronized(lock)`; concurrent edit-language checks each own and close their own local `MlKitLanguageDetector`.
- **Absent:** Null `openOutputStream` throws `IOException` and triggers SAF delete; missing `exportSnapshot` after process recreation triggers SAF delete and asks user to retry; blocked quarantine target fails closed.
- **Stale:** `storageRefreshKey` includes `speechEngine` and `readiness.speechEnginesReady`.

## 6. Test Plan

1. **Product Outcome (`MlKitLanguageDetectorTest.kt`) + Drift Guard (`PasteServiceShapeTest.kt`):**
   - Repeated per-check `MlKitLanguageDetector(...).use { it.detect(...) }` releases every client immediately (0 open clients between checks) and closes on exception/cancellation.
   - `PasteAccessibilityService.kt` holds no `editLanguage` / `by lazy` `MlKitLanguageDetector` field and scopes `MlKitLanguageDetector(applicationContext).use {` inside `learnDictionaryEdit`.
2. **Product Outcome (`SnippetTransferActionsTest.kt`):**
   - `SnippetTransferViewModel` preserves >65,536-char paste, format, parsed `SnippetImport` review batch, deselected checkbox state, and `exportSnapshot` across recreation (returning the exact launch snapshot even if `current` subsequently mutated), and clears session state on cancel/import.
   - `writeSnippetExport` writes valid JSON without deleting on success; deletes incomplete SAF document on validation error, null stream, write/close `IOException`, `CancellationException`, and missing launch snapshot (`exportSnapshot == null`), reporting removal vs remaining-file status accurately.
   - **Emulator UAT (for `@uat-verifier`):** Rotate with a valid CSV paste over 65,536 characters, verify the paste and format survive, deselect a review row, rotate again, and verify that only the selected rows import. For export, recreate Settings while the system picker is open, arrange for the current test library to differ from the launch snapshot, finish saving, and verify the saved JSON matches the launch snapshot.
3. **Product Outcome (`ReadinessDiagnosticsTest.kt`):**
   - At `650_000_000L` bytes free with polish OFF and neither model installed: Cohere Small (`622_690_617L`) is Ready (`true`), Parakeet (`802_052_482L`) is neutral download advisory (`ready = null`).
   - At `600_000_000L` bytes free with polish OFF, Parakeet installed (`speechEnginesReady = setOf(PARAKEET)`), and Cohere Small selected (`speechEngine = COHERE_SMALL`): `speechModelRow` keeps Parakeet Ultra Ready (`true`), `requiredWorkingBytes` stays `LOW_STORAGE_THRESHOLD_BYTES`, and `storageRow` shows the neutral Cohere download advisory (`ready = null`).
4. **Product Outcome (`FeedbackTest.kt`):**
   - Replace the old "corrupt state is preserved and not overwritten" test (justification under `RULE: deleting-a-test-carries-the-burden-of-adding-one`: original intent — never silently destroy corrupt state — is preserved via `.corrupt` quarantine + fail-closed test):
     - `corruptStateIsQuarantinedPreservingBytesAndUnblockingAdmission` (`"{broken"`, wrong schema, wrong field type `IllegalStateException`, oversized `> MAX_BYTES`).
     - `corruptStateIsPreservedWhenQuarantineFails` (blocked `.corrupt` target fails closed leaving `state.json` intact).
     - `ioFailureDoesNotQuarantineStateFile` (transient `IOException` never quarantines `state.json`).
   - Add `FeedbackControllerTest`:
     - Failed first `open()` (transient `IOException`) sets `UNAVAILABLE_PROBLEM` and blocks `edit()`; subsequent `open()` succeeds, hydrates saved draft, clears error, and enables `edit()` + `send()`.
     - Failed `store.read()` on a later `open()` after hydration with an empty queue does NOT set `UNDELIVERED_PROBLEM`.
     - Valid `store.read()` with a `REJECTED` record sets `UNDELIVERED_PROBLEM`.
     - Corrupt `state.json` on disk quarantines automatically on `open()` and enables editing/sending cleanly.

## 10. File Scope

### Production Files (9)
- `app/src/main/java/com/envi/wispr/paste/PasteAccessibilityService.kt`
- `app/src/main/java/com/envi/wispr/ui/HistoryScreen.kt`
- `app/src/main/java/com/envi/wispr/ui/StoragePage.kt`
- `app/src/main/java/com/envi/wispr/ui/QuickAddWordActivity.kt`
- `app/src/main/java/com/envi/wispr/ui/SnippetTransferActions.kt`
- `app/src/main/java/com/envi/wispr/ui/ReadinessDiagnostics.kt`
- `app/src/main/java/com/envi/wispr/ui/SettingsPages.kt`
- `app/src/main/java/com/envi/wispr/feedback/FeedbackController.kt`
- `app/src/main/java/com/envi/wispr/feedback/FeedbackStore.kt`

### Test & Plan Files (6)
- `docs/feature-requests/fix-2026-12-26-lifecycle-hygiene.md`
- `app/src/test/java/com/envi/wispr/polish/MlKitLanguageDetectorTest.kt`
- `app/src/test/java/com/envi/wispr/paste/PasteServiceShapeTest.kt`
- `app/src/test/java/com/envi/wispr/ui/SnippetTransferActionsTest.kt`
- `app/src/test/java/com/envi/wispr/ui/ReadinessDiagnosticsTest.kt`
- `app/src/test/java/com/envi/wispr/feedback/FeedbackTest.kt`

## 13. Ship criteria

- **Target:** Pass if 0 failures/errors/skips across all JVM unit tests (including `MlKitLanguageDetectorTest`, `PasteServiceShapeTest`, `SnippetTransferActionsTest`, `ReadinessDiagnosticsTest`, and `FeedbackStoreTest` / `FeedbackControllerTest`), Codex code review clears with `VERDICT: CLEAN`, and emulator acceptance verifies snippet rotation/export launch-snapshot preservation, Permissions Cohere storage row, and Feedback recovery | Verify: `scripts/measure-tests.sh && ~/.claude/bin/codex-verdict --require-clean /Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/12/20261226-123823-android-5h-swarm-sprint-ac86/fix-lifecycle-hygiene/r1-review.txt`
- Run `scripts/measure-tests.sh` and confirm zero failures, errors, and skips. Pass the code-review transcript path to `~/.claude/bin/codex-verdict --require-clean` (e.g. the Round-1 or Round-2 confirming transcript in the run evidence folder). Record the emulator acceptance results.

## 13b. Known limits

- **Snippets `CreateDocument` registration inside `SnippetsPage.kt`:** `SnippetsPage.kt:59-70` conditionally mounts `SnippetTransferActions` inside a `LazyColumn` item behind `if (current != null)`. Moving the `CreateDocument` launcher out of `LazyColumn` into `SnippetsPage.kt` requires editing `SnippetsPage.kt`, which is outside this PR's strict exclusive file ownership (avoiding parallel Wave 3 collisions). In this PR, `SnippetTransferViewModel` retains `exportSnapshot` across rotation and refuses silent fallback to `current` after process death (cleaning up the empty SAF document and prompting retry); hoisting the launcher to `SnippetsPage.kt` is routed as a follow-up.
- **ML Kit immediate native memory reclamation:** Closing `LanguageIdentifier` via `.use` removes all Kotlin/app retention at idle (`RULE: no-idle-cost`); exact timing of underlying native allocator/PSS reclamation inside Google ML Kit is vendor-internal and not asserted by JVM tests.
- **Out-of-scope P2-2 files:** `AppShell.kt`, `DeveloperPage.kt`, `DictionaryScreen.kt`, `HistoryScreen.kt` clipboard/activity extraction, and `QuickAddWordActivity.kt` `produceState` are intentionally untouched in this PR to prevent collisions with active parallel PRs.
- **Plan filename convention:** `docs/feature-requests/fix-2026-12-26-lifecycle-hygiene.md` is kept per coordinator assignment `#61` (matching sibling sprint PRs `fix-2026-12-26-history-rescue-race.md` and `fix-2026-12-26-heart-session-lifecycle.md`); all Gate 0.5 / Gate 2 sections (`User Rubric`, `Consolidation`, `Scope-approved`, §13 `Target`, and §13b `Known limits`) are populated directly inside it.
