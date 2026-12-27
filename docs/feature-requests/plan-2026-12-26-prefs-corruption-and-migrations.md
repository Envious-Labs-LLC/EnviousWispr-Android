# Plan — Preferences Corruption Resilience, Full Room Migration Row Verification, and Explicit 16 KB Native Link Flags — 2026-12-26

GitHub issue: none (sprint task `#126` from `tests-and-r8-audit.md` P1 #3 + P2 migration/16 KB items). Tier: MEDIUM (`AppPreferences.kt` storage corruption handling, `EnviousWisprDatabase.kt` shared builder extraction, `ModelDownloadPolicy.kt` read isolation, native linker config, migration/corruption tests). Status: APPROVED (founder autopilot 2026-12-26).

Consolidation: `EnviousWisprDatabase.build` unifies the database builder + `ALL_MIGRATIONS` array across production `get()` and `EnviousWisprDatabaseMigrationTest` so migration tests exercise production registration. `AppPreferences` already owns DataStore settings (`settings/AppPreferences.kt`), `AndroidKeystoreSecretStore` owns encrypted provider secrets (`providers/AndroidKeystoreSecretStore.kt`), and each native module owns its own build file (`llama-android/src/main/cpp/CMakeLists.txt`, `scripts/build-dictionary-tokenizer.sh`).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code
mixed_pr: true

Detected lanes from changed paths:
- `Code`: `app/**`, `llama-android/**` (`tests`, `visibility`, `codex-review`, `hardware-uat`)
- `Docs/dev-tooling`: `docs/feature-requests/plan-2026-12-26-prefs-corruption-and-migrations.md`, `scripts/build-dictionary-tokenizer.sh` (`cited-symbols`)

**PAR rows closed:** none. Protects installed user settings, Room history/dictionary data across upgrades, and 16 KB page-size compatibility on Android 15–17 devices.

**Hardware UAT:** Y. On the disposable Android emulator (`EnviousWispr_Android_17`):
1. `EnviousWisprDatabaseMigrationTest` passes with real populated v1 `transcripts` rows and v4 `custom_terms` rows migrated to v13 through the shared production builder (`EnviousWisprDatabase.build`) and schema-validated.
2. `AndroidKeystoreSecretStoreTest` passes on emulator against real `AndroidKeyStore`, verifying missing-alias behavior (`ProviderConfigurationRepository.load()` retains metadata with `apiKey = null`, `storedProviders()` excludes it, `discoverModelsWithStoredKey` returns null, direct `store.put()` replaces unreadable entry) and corrupt ciphertext handling.
3. Returning-user DataStore corruption recovery smoke on disposable emulator: complete setup and seed a transcript, custom word, credential, and installed model; force-stop app; corrupt only `files/datastore/enviouswispr_settings.preferences_pb`; relaunch; verify content-free corruption log, setup route with `"Set up later"` landing cleanly in Settings, a changed setting surviving restart, seeded transcript/word/model/credential surviving intact, and dictation landing in Messages.

## Preface — User Rubric

1. **Who is this user in this moment?** Frank Chen, 72, retired teacher who keeps his own custom words and dictation settings, reopening EnviousWispr after a phone OS update or unexpected battery drain; and Priya Ramachandran, staff engineer, upgrading across many app releases with saved transcripts and custom dictionary words. Thirty seconds ago they opened the app or tapped the floating bubble; thirty seconds from now they expect their words and settings to work without losing data or crashing.
2. **Why would they want this?** "My phone died mid-update and now the app crashes or loses my custom words and history when I open Settings."
3. **How would they invoke it?** Passive protection: happens automatically on app start, Settings open, dictation start, model download check, or database upgrade after an update.
4. **What app are they in?** EnviousWispr Settings (`SettingsActivity`) and any target app (`Messages`, `Gmail`, `Slack`) where dictation triggers.
5. **What is their natural input?** Opening Settings, toggling Stop on silence or Theme mode, downloading a speech model, or dictating into Messages ("I will call you back after lunch") after an upgrade.
6. **What does success feel like?** Nothing breaks. If settings storage was corrupted, settings reset safely to defaults without deleting history, custom words, API keys, or downloaded models; a returning user can tap "Set up later" to reach Settings and subsequent changes save normally. On database upgrade, every prior transcript and custom word is still there.
7. **What does wrong-not-broken look like?** DataStore throws `CorruptionException` silently on every edit so toggles appear to flip in UI and crash or fail to persist, or a recovery handler wipes all app data (`filesDir`, `noBackupFilesDir`, Room DB) instead of only the corrupted preferences file.
8. **What would a power user hack around this to get?** Force-stopping and tapping "Clear storage" in Android App Info, which wipes their entire dictation history, custom dictionary, saved keys, and downloaded 1 GB+ models.
9. **What level of control would they want?** None. Safe self-recovery of corrupted settings and intact database migrations are non-negotiable baseline reliability, not a toggle.

### Cross-persona check

- **Frank Chen:** protected from unrecoverable DataStore corruption requiring "Clear storage".
- **Priya Ramachandran / Aaron Wu:** database upgrades from older versions preserve every transcript and custom term; 16 KB ELF alignment prevents native `.so` load failures on Android 15–17 devices.
- **Dr. Elena Vasquez:** `ReplaceFileCorruptionHandler` (external) diagnostic logs emit zero preference keys/values and zero user text (`DebugLogger.error` class + location only), and `AndroidKeystoreSecretStore` keeps zero test seams and zero plaintext leaks.
- **Meera Patel / Diana Foster / Marcus Weber:** unaffected on normal runs; never lose history or models if preferences corrupt.
- **Tension:** none across personas; the engineering tension between `tests-and-r8-audit.md` P1 #3 ("missing `.catch` on `authoritativeState`") and `issue-193-2026-09-21-settings-fallback.md` (which keeps `authoritativeState` propagating read errors to `SessionPreferencesSource` and `AppLaunchFacts`) is resolved by keeping `authoritativeState` authoritative for `#193` while adding `ReplaceFileCorruptionHandler` (external) at the delegate and fixing the two actually unguarded callers (`developerStored` and `ModelDownloadPolicy.anyNetwork`).

---

## 0. TL;DR

Fixes three verified items from `tests-and-r8-audit.md` without touching `app/proguard-rules.pro`, `DictationSessionService.kt`, `TranscriptDao.kt`, `TranscriptRepository.kt`, `Onboarding*`, or `SettingsActivity.kt`:
1. **P1 #3 (`AppPreferences` corruption resilience + tests):** Adds `ReplaceFileCorruptionHandler` (external) (`corruptionHandler`) to `enviousWisprDataStore` (`settings/AppPreferences.kt`) emitting a content-free `DebugLogger.error` log and returning `preferencesOf` (external) defaults with `DETAILED_LOG` and `KEEP_RECORDINGS` pinned `false` without touching Room DB, custom words, Keystore secrets, or models; keeps `authoritativeState` propagating read failures for `#193` (explicitly documented); adds `.catch` with content-free logging on `developerStored` emitting `DeveloperStored(false, false, false)` (preserving `null` for healthy absent switches); isolates `ModelDownloadPolicy.anyNetwork` to read only mobile-data keys (`readModelDownloadPolicy`) failing closed to Wi-Fi only on `IOException`; adds JVM tests (`AppPreferencesCorruptionTest`), instrumented Keystore tests (`AndroidKeystoreSecretStoreTest.kt`), and a real emulator corruption recovery smoke.
2. **P2 (full Room v1->v13 migration row test):** Extracts `EnviousWisprDatabase.ALL_MIGRATIONS` and `EnviousWisprDatabase.build` so production `get()` and `EnviousWisprDatabaseMigrationTest` use the exact same migration registration; populates representative v1 `transcripts` rows and v4 `custom_terms` rows and verifies schema + surviving data through v13.
3. **P2 (explicit 16 KB ELF linker flags):** Keeps explicit `-Wl,-z,max-page-size=16384` in `llama-android/src/main/cpp/CMakeLists.txt` (`CMAKE_SHARED_LINKER_FLAGS` (external) + `CMAKE_MODULE_LINKER_FLAGS` (external) before `add_subdirectory` (external)) and `scripts/build-dictionary-tokenizer.sh` (`RUSTFLAGS` (external)) per sprint mandate `#126` and parity with `app/src/main/cpp/CMakeLists.txt` + `mnn-android/src/main/cpp/CMakeLists.txt`, and verifies ELF `PT_LOAD` (external) `p_align` (external) `>= 16384` on built `arm64-v8a` `.so` artifacts.

## 1. Problem

1. **`AppPreferences.kt` (`enviousWisprDataStore`):** Previously `preferencesDataStore(name = "enviouswispr_settings")` omitted `corruptionHandler`. Corrupting `enviouswispr_settings.preferences_pb` caused DataStore to throw `CorruptionException` (a subclass of `IOException`) on every read and `dataStore.edit`: `state` completed after emitting defaults once, Settings writes crashed `EnviousWisprViewModel`, `developerStored.first()` in `DeveloperSwitches.coldStartRepair()` crashed unhandled, and `ModelDownloadPolicy.anyNetwork()` crashed `ModelDeliveryWorker`. Zero tests covered DataStore corruption or `AndroidKeystoreSecretStore` alias invalidation / corrupt ciphertext.
2. **`AppPreferences.kt` (`developerStored`) & `ModelDownloadPolicy.kt:26-32`:** Previously `developerStored` had no `.catch` (crashing `DeveloperSwitches.coldStartRepair()` on `IOException`), and `ModelDownloadPolicy.anyNetwork` called `authoritativeState.first()` unguarded depending on unrelated `speech_processing` strict decoding. Meanwhile `authoritativeState` intentionally propagates read failures for `#193` (`SessionPreferencesSource`, `AppLaunchFacts`, `AppViewModel`).
3. **`EnviousWisprDatabaseMigrationTest.kt` (`theWholeMigrationChainReachesVersion13`):** Previously migrated an empty v1 database using a duplicate migration list separate from `EnviousWisprDatabase.get()`, violating `.claude/rules/android-testing-patterns.md` RULE `room-schema-changes-ship-their-migration-test` and leaving production migration registration unverified by the full-chain upgrade.
4. **`llama-android/src/main/cpp/CMakeLists.txt` and `scripts/build-dictionary-tokenizer.sh`:** Rely implicitly on NDK 29 default linker flags instead of passing `-Wl,-z,max-page-size=16384` explicitly (unlike `app/src/main/cpp/CMakeLists.txt:6,12` and `mnn-android/src/main/cpp/CMakeLists.txt:13`).

## 2. Goals & non-goals

### 2.1 Goals

- G1. Corrupt `enviouswispr_settings.preferences_pb` bytes are repaired automatically by `ReplaceFileCorruptionHandler` to default preferences (`DETAILED_LOG = false`, `KEEP_RECORDINGS = false` so debug builds do not re-enable debug recording/logging), emit a content-free `DebugLogger.error` diagnostic log, allow subsequent reads and writes to succeed, route returning users cleanly through setup (`"Set up later"` -> Settings), and leave Room DB, custom words, Keystore secrets, and models untouched.
- G2. Preserve `#193` failure propagation on `authoritativeState`; add `.catch` with content-free logging on `developerStored` emitting safe `false` defaults; isolate `ModelDownloadPolicy.anyNetwork` to only mobile-data keys (`MODEL_DOWNLOADS_ON_MOBILE_DATA`, `MOBILE_DATA_APPROVED_REVISIONS`), ignoring unrelated malformed keys (`speech_processing`) and failing closed to `false` (Wi-Fi only) on `IOException`.
- G3. JVM unit tests cover DataStore corruption, `IOException` fallback on `state`/`developerStored`/`bubbleVisibilityStored`/`dictionaryConsent`/`readReviewPromptPrefs`/`ModelDownloadPolicy.anyNetwork`, and malformed `speech_processing`; instrumented Keystore tests cover deleted alias (`AEADBadTagException`), corrupt ciphertexts, and repository load/discovery/store replacement without adding test seams to `AndroidKeystoreSecretStore`; disposable emulator UAT proves real delegate recovery end-to-end.
- G4. `EnviousWisprDatabaseMigrationTest` validates schema and row survival from populated v1 (`transcripts`) and v4 (`custom_terms`) databases through v13 using the shared production `EnviousWisprDatabase.build`.
- G5. `llama-android/src/main/cpp/CMakeLists.txt` and `scripts/build-dictionary-tokenizer.sh` explicitly pass `-Wl,-z,max-page-size=16384`, and built `arm64-v8a` `.so` files confirm ELF `PT_LOAD` alignment `>= 16384`.

### 2.2 Non-goals

- Touching `app/proguard-rules.pro`, `DictationSessionService.kt`, `TranscriptDao.kt`, `TranscriptRepository.kt`, `Onboarding*`, or `SettingsActivity.kt`.
- Changing `useLegacyPackaging = true` in `app/build.gradle.kts` (`code-gotchas.md` RULE `native-packaging-flags-are-not-free`; tracked under §13b).
- Modifying `AndroidKeystoreSecretStore.kt` production behavior or adding test seams (`keystore-security.md` RULE `never-add-a-test-seam-to-the-store`).
- Changing `ProviderConfigurationRepository.saveProvider` / `clearSelection` `#81` readable-snapshot requirement (`ProviderConfigurationRepositoryTest.anUnreadableKeySnapshotAbortsBeforeAnyWrite_failingFake`; tracked under §13b).

## 2.5 Grounding brief

### 1. Trace producer -> owner -> consumer, end to end

- **DataStore settings (`AppPreferences.kt`):**
  - Producer: `Context.enviousWisprDataStore` (`AppPreferences.kt`) via `preferencesDataStore(name = "enviouswispr_settings")`.
  - `authoritativeState` (`AppPreferences.kt`): consumed by `DictationSessionService.kt:261` -> `SessionPreferencesSource` (`ui/SessionPreferencesSource.kt:159-250`), `AppLaunchFacts.kt:32`, `AppViewModel.kt:96`, `OnboardingPolicy.kt:534`, `ModelUpdatePrompt.kt:75`, and `ModelDownloadPolicy.kt:26-32`.
  - `state` (`AppPreferences.kt`): catches `IOException` and emits `AppPreferencesState(speechProcessingReadError = true)`.
  - `developerStored` (`AppPreferences.kt`): consumed by `DeveloperSwitches.kt:183` inside `coldStartRepair()` (`DeveloperSwitches.kt:95-100`).
  - `bubbleVisibilityStored`, `dictionaryConsent`, `readReviewPromptPrefs()` (`AppPreferences.kt`): handle `IOException`/`Exception`.
  - Returning-user navigation after settings reset: `onboardingComplete = false` and `onboardingDismissed = false` send `EnviousWisprUiState.shouldShowOnboarding` (`ui/AppViewModel.kt:32-35`) to Setup (`ui/AppShell.kt:70-84`), where `"Set up later"` exits back to Settings.
- **Keystore secrets (`AndroidKeystoreSecretStore.kt` & `ProviderConfigurationRepository.kt`):**
  - Storage: `noBackupFilesDir/provider-secrets.v1` encrypted under `AndroidKeyStore` AES-256-GCM alias `enviouswispr.provider-secrets.v1` (`AndroidKeystoreSecretStore.kt:18,146-184`). `decrypt()` calls `key()` which calls `generateKey()` if alias is missing, then GCM decryption fails with `AEADBadTagException` (`GeneralSecurityException`).
  - `ProviderConfigurationRepository.load()` (`ProviderConfigurationRepository.kt:97-115`) catches `secrets.get` failure as `apiKey = null` and retains `SelectedProviderConfiguration` when `validation.reason == ValidationReason.API_KEY_REQUIRED`. `storedProviders()` (`:129`) returns `emptySet()`; `discoverModelsWithStoredKey()` (`:149`) returns `null`; `PolishService.kt:650` catches as `apiKey = null`. `saveProvider()` (`:331`) and `clearSelection()` (`:387`) require readable snapshot (`#81`). `store.put()` (`AndroidKeystoreSecretStore.kt:39-44`) reads raw `provider=blob` lines via `readAll()` without decrypting, so `store.put()` can overwrite an unreadable entry.
- **Model download policy (`ModelDownloadPolicy.kt` & `ModelDeliveryWorker.kt`):**
  - `ModelDownloadPolicy.anyNetwork(context, model)` (`ModelDownloadPolicy.kt:26-32`) previously read `authoritativeState.first()`, touching `Keys.SPEECH_PROCESSING`. Existing queued work honors captured `KEY_WIFI_ONLY` input data (`ModelDeliveryWorker.kt:158-166,652-658`).
- **Room database migrations (`EnviousWisprDatabase.kt`):**
  - `get()` (`EnviousWisprDatabase.kt`) builds `"enviouswispr.db"` with `ALL_MIGRATIONS`.
  - `EnviousWisprDatabaseMigrationTest.kt` previously passed its own duplicate migration list on an empty v1 DB, and `migration4To5PreservesTermsAndAddsDefaultStrictness` (`EnviousWisprDatabaseMigrationTest.kt:32-49`) stopped at v5.
- **Native 16 KB link flags:**
  - `llama-android/src/main/cpp/CMakeLists.txt:22-30` calls `add_subdirectory` (external) (`"${LLAMA_SRC}" build-llama`) building `SHARED` libs (`ew-llama`, `ew-llama-common`, `ew-ggml`, `ew-ggml-base`, `s1-polish`) AND `MODULE` libs (`ggml-cpu-android_*` via `ggml_add_backend_library` (external) at `third_party/llama.cpp/ggml/src/CMakeLists.txt:381` under `-DGGML_BACKEND_DL=ON` in `llama-android/build.gradle.kts:34`).
  - `scripts/build-dictionary-tokenizer.sh:31-35` runs `cargo build --locked --release --target aarch64-linux-android` producing `libwispr_dictionary_tokenizer.so`.

### 2. Existing authority

- `DebugLogger` (`debug/DebugLogger.kt`): sole logcat owner (`DiagnosticsShapeTest.kt`).
- `AppPreferences` (`settings/AppPreferences.kt`): sole owner of `enviouswispr_settings` DataStore.
- `ModelDownloadPolicy` (`models/ModelDownloadPolicy.kt`): sole owner of network policy for model download requests.
- `EnviousWisprDatabase` (`history/EnviousWisprDatabase.kt`): sole owner of Room database schema and migration list.

### 3. Prior attempts and live direction

- `docs/feature-requests/issue-193-2026-09-21-settings-fallback.md`: settled decision keeping `authoritativeState` propagating read failures so `SessionPreferencesSource` and `AppLaunchFacts` distinguish read errors from stored defaults.
- `tests-and-r8-audit.md` (P1 #3, P2 #8.2, P2 #10): sprint mandate `#126` requires `ReplaceFileCorruptionHandler` + `.catch`/fallback resilience + corruption/Keystore tests, populated v1->v13 Room migration verification, and explicit `-Wl,-z,max-page-size=16384` in `llama-android/src/main/cpp/CMakeLists.txt` and `scripts/build-dictionary-tokenizer.sh`.

### 4. Boundaries a naive design would miss

- **Bypassing the real DataStore delegate in tests:** Injecting a handler only into `PreferenceDataStoreFactory` in JVM tests leaves `AppPreferences.kt` (`enviousWisprDataStore`) unexercised at runtime. Must be verified via both a Drift Guard source test AND a real emulator recovery test corrupting `files/datastore/enviouswispr_settings.preferences_pb`.
- **Returning user setup routing on reset:** Resetting DataStore clears `onboardingComplete` and `onboardingDismissed`, routing returning users into setup before Settings. The emulator UAT verifies `"Set up later"` reaches Settings cleanly and seeded Room/Keystore/model data survive.
- **Duplicate migration list in Room tests:** Using a separate migration array in `EnviousWisprDatabaseMigrationTest` lets `EnviousWisprDatabase.get()` drift. Extracting `EnviousWisprDatabase.build` + `ALL_MIGRATIONS` exercises the real registration.
- **Keystore `load()` vs `put()` vs `saveProvider()`:** `load()` retains `SelectedProviderConfiguration(..., apiKey = null)` on decryption failure (`ValidationReason.API_KEY_REQUIRED`), while `saveProvider()`/`clearSelection()` abort on unreadable snapshots per `#81`.

### 5. High-risk premises

- **Premise 1:** `CorruptionException` extends `java.io.IOException` in `androidx.datastore:datastore-core-android:1.2.1` (verified via `javap`).
- **Premise 2:** `ggml_add_backend_library` (external) creates `MODULE` libraries under `GGML_BACKEND_DL=ON` (`third_party/llama.cpp/ggml/src/CMakeLists.txt:381`).
- **Premise 3:** `SilenceStopSettingsTest.kt:32`, `OnboardingWiringTest.kt:69`, `ModelDownloadPolicyTest.kt:82` check literal substrings in `AppPreferences.kt` and `DictationSessionService.kt`; all asserted substrings stay intact.

## 3. Design

### A. `AppPreferences.kt` and `ModelDownloadPolicy.kt`

1. **`ReplaceFileCorruptionHandler` (`corruptionHandler`):**
   - Extract `internal fun corruptionHandler` with an optional diagnostic callback parameter in `AppPreferences.companion`.
   - `enviousWisprDataStore` passes `corruptionHandler = AppPreferences.corruptionHandler()`.
   - Default callback calls `DebugLogger.error(TAG, "Settings file corrupt; reset to defaults", failure)` (content-free: class name and call site only via `DebugLogger.render`) and returns `preferencesOf(Keys.DETAILED_LOG to false, Keys.KEEP_RECORDINGS to false)`. DataStore atomically replaces only `enviouswispr_settings.preferences_pb`, preventing debug builds from treating recovered switches as unset/On.
2. **Error handling on flows & callers (consolidated):**
   - **`authoritativeState`:** Keep propagating read/decode failures unchanged (with explicit comment explaining `#193` ownership in `SessionPreferencesSource` and `AppLaunchFacts`, while `ReplaceFileCorruptionHandler` repairs protobuf corruption before any flow emits).
   - **`developerStored`:** Add `.catch { exception -> if (exception is IOException) { DebugLogger.error(TAG, "Developer settings read failed; using defaults", exception); emit(DeveloperStored(unlocked = false, detailedLog = false, keepRecordings = false)) } else throw exception }` so `DeveloperSwitches.coldStartRepair()` never crashes or turns debug retention/logging back on across a fault while healthy unset keys stay `null`.
   - **Existing handlers (`state`, `bubbleVisibilityStored`, `dictionaryConsent`):** Keep unchanged (already catch `IOException` safely).
   - **`readModelDownloadPolicy` + `ModelDownloadPolicy.anyNetwork`:** Add `suspend fun readModelDownloadPolicy(): Pair<Boolean, Set<String>>` on `AppPreferences` that reads ONLY `Keys.MODEL_DOWNLOADS_ON_MOBILE_DATA` and `Keys.MOBILE_DATA_APPROVED_REVISIONS`, ignores unrelated keys (`Keys.SPEECH_PROCESSING`), and on `IOException` logs `DebugLogger.error(TAG, "Download policy read failed; using Wi-Fi only", failure)` and returns `false to emptySet()` (letting `CancellationException` propagate naturally). Refactor `ModelDownloadPolicy.anyNetwork(context, model)` to delegate to an `internal suspend fun anyNetwork(preferences: AppPreferences, model: ModelDescriptor): Boolean` calling `preferences.readModelDownloadPolicy()`, preserving existing queued work (`KEY_WIFI_ONLY` in `ModelDeliveryWorker`).

### B. Tests for DataStore corruption & Keystore invalidation

1. **`app/src/test/java/com/envi/wispr/settings/AppPreferencesCorruptionTest.kt`:**
   - JVM tests with `TemporaryFolder` + `PreferenceDataStoreFactory.create(corruptionHandler = AppPreferences.corruptionHandler { ... })`:
     - Corrupt `.preferences_pb` bytes recover via `corruptionHandler` to default `AppPreferencesState` on both `state` and `authoritativeState`, emit the diagnostic callback without exposing any preference value, allow subsequent `setThemeMode`/`setAutoStopOnSilenceEnabled` edits to persist across reopen, and leave unrelated sibling files untouched.
     - Failing `DataStore<Preferences>` (`IOException`): `state` emits `AppPreferencesState(speechProcessingReadError = true)`, `developerStored` emits safe defaults (`unlocked = false, detailedLog = null, keepRecordings = null`), `bubbleVisibilityStored` fails open, `dictionaryConsent` emits `false`, `readReviewPromptPrefs()` returns `null`, `authoritativeState` propagates `IOException` for `#193`, and `ModelDownloadPolicy.anyNetwork(preferences, model)` fails closed to `false` (Wi-Fi only).
     - Malformed `speech_processing` alongside `modelDownloadsOnMobileData = true` or a revision approval: `state` emits `speechProcessingReadError = true` while preserving other settings, `authoritativeState` throws `IllegalArgumentException`, and `ModelDownloadPolicy.anyNetwork(preferences, model)` still returns `true` (not broken by unrelated key).
     - Drift Guard assertion verifying `AppPreferences.kt`'s `enviousWisprDataStore` delegate wires `corruptionHandler = AppPreferences.corruptionHandler()`.
2. **`app/src/androidTest/java/com/envi/wispr/providers/AndroidKeystoreSecretStoreTest.kt`:**
   - Tests against real `AndroidKeyStore` (no test seam added; SharedPreferences cleaned in `@Before`/`@After`):
     - Missing/deleted Keystore alias (`enviouswispr.provider-secrets.v1`) after seeding a selected key-requiring provider (`ProviderConfigurationRepository.save`): `store.get(Provider.OPENAI)` throws `GeneralSecurityException`, `store.storedProviders()` returns `emptySet()`, `repository.load()` retains the provider selection with `apiKey = null`, `repository.storedProviders()` returns `emptySet()`, `repository.discoverModelsWithStoredKey(...)` returns `null`, and in a separate store-level assertion `store.put(Provider.OPENAI, "sk-recovered")` provisions a fresh key and recovers `store.get`.
     - Corrupt/truncated/bad-Base64/unsupported-version (`v2:...`) lines in `provider-secrets.v1` (solo and alongside a valid provider line): `get()` throws cleanly without crashing, `storedProviders()` returns only valid readable providers, `put()` overwrites the corrupt entry, and `remove()` removes it cleanly.

### C. `EnviousWisprDatabase.kt` & `EnviousWisprDatabaseMigrationTest.kt`

1. **`app/src/main/java/com/envi/wispr/history/EnviousWisprDatabase.kt`:**
   - Extract `internal val ALL_MIGRATIONS` and `internal fun build(context: Context, name: String = "enviouswispr.db"): EnviousWisprDatabase` and call `build(context)` from `get(context)`.
2. **`app/src/androidTest/java/com/envi/wispr/history/EnviousWisprDatabaseMigrationTest.kt`:**
   - `theWholeMigrationChainReachesVersion13()`:
     - Seed two representative v1 `transcripts` rows via `helper.createDatabase(TEST_DATABASE, 1)`: a kept completed row (non-ASCII/punctuation text) and an interrupted/recovered row (`insertionResult = 'clipboard'`).
     - Close SQLite handle, migrate through `EnviousWisprDatabase.build(targetContext, TEST_DATABASE)` (verifying the production registration path end-to-end!), verify all v1 fields, all v2..v13 column defaults/nulls via `transcriptDao()` + `openHelper.readableDatabase`, verify `custom_terms`, `take_journal`, `deleted_takes`, `learned_dictionary_pairs` exist with 0 rows, and run `helper.runMigrationsAndValidate(..., 13, true, *EnviousWisprDatabase.ALL_MIGRATIONS)` on a separate v1 DB to verify exported schema hash match.
   - Add `migration4To13PreservesSavedCustomTermsViaProductionBuilder()`: seed a populated v4 `custom_terms` row (`Kubernetes` with aliases, category, priority, forceReplace, caseSensitive, usageCount), migrate via `EnviousWisprDatabase.build(targetContext, TEST_DATABASE)` through v13, and verify `customTermDao().list()` retains every field intact with `minSimilarityOverride = null`.

### D. Explicit 16 KB ELF alignment link flags

- `llama-android/src/main/cpp/CMakeLists.txt`: before `add_subdirectory` (external), append `" -Wl,-z,max-page-size=16384"` to `CMAKE_SHARED_LINKER_FLAGS` (external) and `CMAKE_MODULE_LINKER_FLAGS` (external) per `#126` and parity with `mnn-android/src/main/cpp/CMakeLists.txt`.
- `scripts/build-dictionary-tokenizer.sh`: export `RUSTFLAGS="${RUSTFLAGS:+$RUSTFLAGS }-C link-arg=-Wl,-z,max-page-size=16384"` for `cargo build --locked --release --target aarch64-linux-android`.
- Verify built `arm64-v8a` `.so` files from `:app:assembleDebug` using `llvm-readelf -l` to confirm `PT_LOAD` `Align >= 0x4000`.

## 4. MANDATORY — contract deltas

- `AppPreferences.corruptionHandler`: `internal` factory in `AppPreferences.companion` returning `ReplaceFileCorruptionHandler<Preferences>`.
- `AppPreferences.readModelDownloadPolicy`: `internal suspend` method returning `Pair<Boolean, Set<String>>` from only the two download-policy keys, failing closed to `false to emptySet()` on `IOException`.
- `AppPreferences.authoritativeState`: unchanged failure propagation (`#193`), documented inline.
- `AppPreferences.developerStored`: catches `IOException`, logs content-free diagnostic, emits `DeveloperStored(unlocked = false, detailedLog = false, keepRecordings = false)` while keeping `null` on healthy absent reads.
- `ModelDownloadPolicy.anyNetwork`: delegates to `AppPreferences.readModelDownloadPolicy` via `internal suspend fun anyNetwork(preferences: AppPreferences, model: ModelDescriptor)`.
- `EnviousWisprDatabase.ALL_MIGRATIONS` & `EnviousWisprDatabase.build`: shared migration list and Room builder used by `get()` and `EnviousWisprDatabaseMigrationTest`.
- Native linker flags: `llama-android` CMake (`SHARED` + `MODULE`) and `scripts/build-dictionary-tokenizer.sh` explicitly pass `-Wl,-z,max-page-size=16384`.

## 5. MANDATORY — end-to-end state and lifecycle audit

| Population | Enumeration |
|---|---|
| `AppPreferences` DataStore corruption (`CorruptionException`) | Handled inside `SingleProcessDataStore` (external) via `ReplaceFileCorruptionHandler` (external) before any flow emits: logs content-free `DebugLogger.error`, atomically replaces only `enviouswispr_settings.preferences_pb` with `preferencesOf(DETAILED_LOG to false, KEEP_RECORDINGS to false)`, preserves Room DB / custom words / Keystore / models, leaves store writable, routes returning users through setup (`"Set up later"` -> Settings). |
| `AppPreferences` unrecovered `IOException` | `state`, `bubbleVisibilityStored`, `dictionaryConsent`, `readReviewPromptPrefs()` retain safe fallbacks; `developerStored` logs content-free + emits safe `false` defaults; `authoritativeState` propagates to `#193` consumers (`SessionPreferencesSource`, `AppLaunchFacts`, `AppViewModel`, `OnboardingSettlement`, `ModelUpdatePrompt`); `ModelDownloadPolicy.anyNetwork` logs content-free + returns `false` (Wi-Fi only). |
| `CancellationException` on any flow/suspend call | Always rethrown, never swallowed or logged as an error. |
| `AndroidKeystoreSecretStore` alias missing / corrupt ciphertext | `get()` throws `GeneralSecurityException`/`IllegalArgumentException`; `storedProviders()` skips unreadable entries; `PolishService` & `ProviderConfigurationRepository.discoverModelsWithStoredKey()` return `null`; `ProviderConfigurationRepository.load()` retains metadata with `apiKey = null`; `store.put()` replaces unreadable entry. |
| Room v1->v13 & v4->v13 migrations | Tested via shared `EnviousWisprDatabase.build` and `MigrationTestHelper` schema validation (`1.json`, `4.json` -> `13.json`). |
| Native `.so` build targets | `libew-llama.so`, `libew-llama-common.so`, `libew-ggml.so`, `libew-ggml-base.so`, `libs1-polish.so` (`SHARED`), `libggml-cpu-android_*.so` (`MODULE`), and `libwispr_dictionary_tokenizer.so` (Rust `cdylib` (external)). |

## 6. MANDATORY — downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| `ReplaceFileCorruptionHandler` (external) | All `AppPreferences` callers | Crash or stuck on `CorruptionException` until Clear storage | Recovers `enviouswispr_settings.preferences_pb` to defaults, logs content-free, keeps Room/keys/models | Yes (`AppPreferences.kt`) | `AppPreferencesCorruptionTest` + emulator recovery UAT |
| `authoritativeState` unchanged (`#193`) | `SessionPreferencesSource`, `AppLaunchFacts`, `AppViewModel`, `OnboardingSettlement`, `ModelUpdatePrompt` | Propagates read errors | Same `#193` propagation | Comment only (`AppPreferences.kt`) | `AppPreferencesCorruptionTest` + `DictationSessionCoordinatorTest` |
| `ModelDownloadPolicy.anyNetwork` | `ModelDeliveryWorker` | Crashes if `authoritativeState` throws `IOException` or bad `speech_processing` | Reads only mobile-data keys; fails closed to `false` (Wi-Fi only) on `IOException`, ignores malformed `speech_processing`, preserves existing queued `KEY_WIFI_ONLY` | Yes (`AppPreferences.kt`, `ModelDownloadPolicy.kt`) | `AppPreferencesCorruptionTest` / `ModelDownloadPolicyTest` |
| `developerStored` `.catch` | `DeveloperSwitches.coldStartRepair` | Crashes on `IOException` | Emits safe `DeveloperStored(false, false, false)` | Yes (`AppPreferences.kt`) | `AppPreferencesCorruptionTest` |
| Shared `EnviousWisprDatabase.build` | `EnviousWisprDatabase.get`, `EnviousWisprDatabaseMigrationTest` | Test duplicated migration list on empty v1 DB | Both use `ALL_MIGRATIONS`; populated v1 & v4 rows verified through v13 | Yes (`EnviousWisprDatabase.kt`, test) | Emulator `EnviousWisprDatabaseMigrationTest` |
| `-Wl,-z,max-page-size=16384` | `:llama-android` `.so`s and `libwispr_dictionary_tokenizer.so` | Relied implicitly on NDK 29 default | Explicit flag on `SHARED`, `MODULE`, and Rust `cdylib` | Yes | `llvm-readelf -l` on built `.so`s |

## 7. MANDATORY — failure-mode x caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| `enviouswispr_settings.preferences_pb` corrupted | Disk / power loss | `enviousWisprDataStore` | Settings reset to defaults; returning user sees setup (`"Set up later"` -> Settings); Room history, custom words, keys, models intact | Corrupted `.preferences_pb` replaced with `preferencesOf(DETAILED_LOG to false, KEEP_RECORDINGS to false)` | Immediate; new edits persist |
| Unrecovered `IOException` reading DataStore | Storage error | `state` / `developerStored` / `ModelDownloadPolicy` | UI shows defaults; downloads fail safe to Wi-Fi only; `SessionPreferencesSource` starts dictation on defaults (`settings_fallback`) | Unchanged | Next read / next take |
| Corrupt `speech_processing` value | Malformed key value | `state` / `ModelDownloadPolicy` | UI ignores bad processing key (`speechProcessingReadError = true`); mobile-data model download approval still honored | Unchanged | User updates processing setting |
| Keystore alias deleted / ciphertext corrupt | OS lockscreen reset / corrupt file | `PolishService` / `ProviderConfigurationRepository` | `:polish` falls back to deterministic cleanup; `load()` keeps provider selection with `apiKey = null`; `storedProviders()` excludes broken key | Corrupt file untouched until re-saved or removed | Direct `store.put()` replaces entry |

## 8. MANDATORY — caller-visible signals audit

- **Diagnostic logs (`DebugLogger.error`):** `"Settings file corrupt; reset to defaults"`, `"Developer settings read failed; using defaults"`, `"Download policy read failed; using Wi-Fi only"`. Content-free only (`DebugLogger.render` prints class name + location, never exception message or pref values).
- **`AppPreferencesState.speechProcessingReadError`:** Existing flag; `true` on `state` `IOException` fallback or invalid `speech_processing` value.

## 9. MANDATORY — fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Corrupt `preferences_pb` | `preferencesOf(DETAILED_LOG to false, KEEP_RECORDINGS to false)` | `AppPreferences.corruptionHandler` | Official `DataStore` defaults with debug retention/logging pinned off | Returned by `ReplaceFileCorruptionHandler` | Not applicable (total) | All `AppPreferences` readers |
| `IOException` on `developerStored` / `ModelDownloadPolicy` | `DeveloperStored(false, false, false)` / `false to emptySet()` | `AppPreferences` | Safe defaults that never enable developer switches or burn mobile data | `exception is IOException` (never `CancellationException`) | Propagates non-IO fatal errors | `DeveloperSwitches` / `ModelDeliveryWorker` |

## 10. File-by-file changes

- `app/src/main/java/com/envi/wispr/settings/AppPreferences.kt`: add `ReplaceFileCorruptionHandler` (`corruptionHandler`) with content-free `DebugLogger.error` log, document `#193` behavior on `authoritativeState`, add `.catch` with content-free `DebugLogger.error` on `developerStored`, add `readModelDownloadPolicy()`.
- `app/src/main/java/com/envi/wispr/models/ModelDownloadPolicy.kt`: extract `internal suspend fun anyNetwork(preferences: AppPreferences, model: ModelDescriptor): Boolean` calling `readModelDownloadPolicy()` so mobile-data policy is isolated from unrelated keys and safe on `IOException`.
- `app/src/main/java/com/envi/wispr/history/EnviousWisprDatabase.kt`: extract `internal val ALL_MIGRATIONS` and `internal fun build(context: Context, name: String = "enviouswispr.db"): EnviousWisprDatabase` used by `get(context)` and migration tests.
- `app/src/test/java/com/envi/wispr/settings/AppPreferencesCorruptionTest.kt`: JVM tests for `ReplaceFileCorruptionHandler`, delegate wiring Drift Guard, sibling-file preservation, `.catch` behavior, `#193` `authoritativeState` propagation, and `ModelDownloadPolicy.anyNetwork` isolation/fallback.
- `app/src/androidTest/java/com/envi/wispr/providers/AndroidKeystoreSecretStoreTest.kt`: add real Keystore alias invalidation and corrupt ciphertext recovery tests covering `get`, `storedProviders`, `put`, `remove`, and `ProviderConfigurationRepository.load`/`storedProviders`/`discoverModelsWithStoredKey`.
- `app/src/androidTest/java/com/envi/wispr/history/EnviousWisprDatabaseMigrationTest.kt`: populate representative v1 `transcripts` rows and v4 `custom_terms` rows and verify v1->v13 & v4->v13 migrations via `EnviousWisprDatabase.build` and `MigrationTestHelper`.
- `llama-android/src/main/cpp/CMakeLists.txt`: append `-Wl,-z,max-page-size=16384` to `CMAKE_SHARED_LINKER_FLAGS` and `CMAKE_MODULE_LINKER_FLAGS` before `add_subdirectory`.
- `scripts/build-dictionary-tokenizer.sh`: export `RUSTFLAGS` with `-C link-arg=-Wl,-z,max-page-size=16384` for Android release cargo build.

## 11. Testing

1. **Class of every new test:**
   - `AppPreferencesCorruptionTest`: **Product Outcome** (corrupt settings recover to defaults without wiping sibling files or crashing future writes; mobile-data approvals work regardless of unrelated bad keys and fail closed on `IOException`) + **Observability Contract** (content-free diagnostic log callback) + **Drift Guard** (real `enviousWisprDataStore` delegate wires `corruptionHandler`).
   - `AndroidKeystoreSecretStoreTest` additions: **Product Outcome** (Keystore invalidation / corrupt encrypted payload handled safely without crashing `:polish` or UI; direct `store.put()` re-keys).
   - `EnviousWisprDatabaseMigrationTest` updates: **Product Outcome** (real v1 transcripts and v4 custom terms survive v1->v13 / v4->v13 upgrades via production builder).
2. **What revert would turn it red?**
   - Removing `corruptionHandler` from `enviousWisprDataStore` turns the Drift Guard test and emulator recovery UAT red.
   - Removing `.catch` from `developerStored` turns the `IOException` `developerStored` test red.
   - Reading `speech_processing` or omitting `IOException` fallback in `ModelDownloadPolicy.anyNetwork` turns those two policy tests red.
   - Removing a migration from `EnviousWisprDatabase.ALL_MIGRATIONS` or breaking a column migration turns `EnviousWisprDatabaseMigrationTest` red.
3. **What is deliberately NOT tested, and why?**
   - Testing `ProviderConfigurationRepository.saveProvider` / `clearSelection` recovering from an unreadable key without removing first: intentionally blocked by `#81` rollback contract (`ProviderConfigurationRepositoryTest.anUnreadableKeySnapshotAbortsBeforeAnyWrite_failingFake`).

### 11.1 Hardware UAT spec

- **Subsystem:** limb (Settings storage, Room migrations, Keystore, native packaging)
- **Recipe:** On `EnviousWispr_Android_17` disposable emulator:
  1. Run `EnviousWisprDatabaseMigrationTest` and `AndroidKeystoreSecretStoreTest` via `connectedDebugAndroidTest` / `am instrument`.
  2. Real DataStore corruption recovery smoke via `wispr_eyes` + `adb`: complete setup and seed a transcript, custom word, credential, and installed model; `am force-stop com.envi.wispr`; overwrite only `files/datastore/enviouswispr_settings.preferences_pb` with corrupt bytes; launch app; confirm content-free `Settings file corrupt; reset to defaults` diagnostic log, tap `"Set up later"` on returning setup screen to enter Settings, change a setting (e.g., Theme mode / Stop on silence), force-stop and relaunch to confirm new setting persists, verify seeded transcript, custom word, credential, and model remain intact, and verify dictation lands in Messages (`route=COMMIT, outcome=VERIFIED`).
- **Expected observation:** Both instrumented suites pass with advancing XML timestamp; returning user recovers cleanly through `"Set up later"` with zero loss of Room/Keystore/model data and persists new settings + dictates cleanly.
- **Phone state to restore afterwards:** Disposable emulator cleaned/restored by `@uat-verifier`; physical phone untouched.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `AppPreferencesCorruptionTest` | Product Outcome + Observability + Drift Guard | Production delegate wires `corruptionHandler`; corrupt `.preferences_pb` recovers cleanly without deleting sibling files; `developerStored` / `ModelDownloadPolicy` handle `IOException` and malformed `speech_processing`; `authoritativeState` preserves `#193` | Remove `corruptionHandler` or `.catch` or `readModelDownloadPolicy` |
| `AndroidKeystoreSecretStoreTest` additions | Product Outcome | Missing alias / corrupt ciphertext handled cleanly; `load()` keeps selection with `apiKey = null`; `put()` re-keys | Remove decryption catch or `storedProviders` skip |
| `EnviousWisprDatabaseMigrationTest` (`theWholeMigrationChainReachesVersion13` + `migration4To13PreservesSavedCustomTermsViaProductionBuilder`) | Product Outcome | Populated v1 transcripts & v4 custom terms survive through v13 via `EnviousWisprDatabase.build` | Drop migration from `ALL_MIGRATIONS` or break SQL |
| Native `.so` ELF `llvm-readelf -l` check | Drift Guard | Every built `arm64-v8a` `.so` (`libs1-polish`, `libew-*`, `libggml-cpu-*`, `libwispr_dictionary_tokenizer`) has `Align 0x4000` | N/A (verified against NDK 29 + explicit flag) |

## 12. Blast radius & rollback

- **Touched:** `settings/AppPreferences.kt`, `models/ModelDownloadPolicy.kt`, `history/EnviousWisprDatabase.kt`, `llama-android/src/main/cpp/CMakeLists.txt`, `scripts/build-dictionary-tokenizer.sh`, and test files `AppPreferencesCorruptionTest.kt`, `AndroidKeystoreSecretStoreTest.kt`, `EnviousWisprDatabaseMigrationTest.kt`.
- **Deliberately NOT touched:** `app/proguard-rules.pro`, `DictationSessionService.kt`, `TranscriptDao.kt`, `TranscriptRepository.kt`, `Onboarding*`, `SettingsActivity.kt`, `AndroidKeystoreSecretStore.kt`, `ProviderConfigurationRepository.kt`.
- **Rollback:** `git revert` of branch commits restores every file cleanly.

## 13. Ship criteria specific to THIS change

**Target:** `0` unit-test failures/errors/skips, `0` AndroidTest failures on `EnviousWisprDatabaseMigrationTest` and `AndroidKeystoreSecretStoreTest`, `1/1` emulator corruption recovery UAT pass, and `0` `arm64-v8a` `.so` targets with ELF `PT_LOAD p_align < 16384` | Verify: `scripts/measure-tests.sh`

- [x] `AppPreferences.kt` wires `ReplaceFileCorruptionHandler` (`corruptionHandler`) with content-free logging, adds `.catch` on `developerStored`, preserves `#193` `authoritativeState`, and adds `readModelDownloadPolicy`.
- [x] `AppPreferencesCorruptionTest` written, plus `AndroidKeystoreSecretStoreTest` and `EnviousWisprDatabaseMigrationTest` updates compiled.
- [x] `llama-android/src/main/cpp/CMakeLists.txt` and `scripts/build-dictionary-tokenizer.sh` explicitly pass `-Wl,-z,max-page-size=16384` (ELF `p_align >= 16384` verified on built APK/libs).
- [ ] Codex Plan Review and Code Review clean (`codex-verdict --require-clean --require-committed`), `check-visibility.py`, `check-cited-symbols.py --base origin/main`, `:app:compileDebugAndroidTestKotlin`, and Phase 3 + `@uat-verifier` pass.

## 13b. Known limits

- `app/build.gradle.kts:134` retains `useLegacyPackaging = true` (explicitly deferred; changing it requires APK size vs install-size evaluation under `code-gotchas.md` RULE `native-packaging-flags-are-not-free`).
- `ProviderConfigurationRepository.saveProvider` / `clearSelection` continue to abort before writing if `secrets.get(provider)` fails (`ProviderConfigurationRepositoryTest.anUnreadableKeySnapshotAbortsBeforeAnyWrite_failingFake`, `#81` rollback invariant); user-facing re-save/removal recovery after Keystore alias loss when a snapshot is unreadable remains a deferred `#81` follow-up.

## 14. Open questions

None after incorporating R1 Codex review feedback.

## 15. Related

- Audit source: `tests-and-r8-audit.md` (P1 #3, P2 #8.2, P2 #10)
- Related prior plan: `docs/feature-requests/issue-193-2026-09-21-settings-fallback.md`
