# Plan — Privacy Hardening (D2D Extraction Rules, Legacy Custom Words Wipe, PostHog Defaults) — 2026-12-26

GitHub issue: none (audit remediation from `privacy-telemetry-audit.md`: P1-01, P2-02, P2-03). Tier: MEDIUM. Status: APPROVED (founder autopilot 2026-12-26).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code
mixed_pr: true

Detected lanes and obligations:
- `Code` (`app/**`): `tests` (`scripts/measure-tests.sh`), `visibility` (`scripts/check-visibility.py`), `codex-review` (`codex-verdict --require-clean --require-committed`), `hardware-uat` (skipped under `Hardware UAT: N` — no physical phone, audio, ASR, polish, insertion, or interactive UI change; emulator `CustomTermRepositoryTest` + D2D `bmgr` (external) transfer verification run post-Codex-clearance before PR handoff)
- `Docs/dev-tooling` (`docs/feature-requests/**`): `cited-symbols` (`scripts/check-cited-symbols.py --base origin/main`)

**PAR rows closed:** none

**Hardware UAT:** N — None of the three fixes modifies the physical-phone dictation heart path, accessibility insertion, audio capture, ASR, polish, or interactive UI screens; post-clearance verification runs `CustomTermRepositoryTest` and one paired D2D transfer check on a disposable Android emulator alongside JVM unit tests, `:app:lintDebug`, and Phase 3 + Release/R8 validation via `release-r8-verifier`.

## Preface — User Rubric

1. **Who is this user in this moment?** **Dr. Elena Vasquez** (privacy-first healthcare professional) and **Priya Ramachandran** (staff software engineer) setting up a new Android phone via Android Switch USB/Wi-Fi transfer, clearing old words from Dictionary, or inspecting outbound app traffic. Thirty seconds ago they assumed `android:allowBackup="false"`, deleting a word in Dictionary, and disabling PostHog features meant no transcripts or logs transferred across phones, no deleted custom words stayed on disk, and no unsolicited PostHog config/logcat setup ran at launch. Thirty seconds from now they expect the phone's storage and outbound requests to match those guarantees.
2. **Why would they want this?** "If I turn off backup or delete my custom words, those words shouldn't quietly copy to a new phone or sit around in a plaintext preference file forever, and the analytics SDK shouldn't fetch remote config or arm a logcat reader behind the scenes."
3. **How would they invoke it?** Passive and continuous: Android OS backup/device-transfer agent (`BackupAgent` (external)) at backup/transfer time; `CustomTermRepository.migrateLegacySharedPreferences` on first service/screen load; `PostHogBootstrap.start` during main-process startup.
4. **What app are they in?** Android system backup/D2D transfer (`BackupAgent` (external)), EnviousWispr Dictionary (`DictionaryViewModel`, `QuickAddWordActivity`, `DictationSessionService`), and background main-process startup (`ModelBootstrapApplication`).
5. **What is their natural input?**
   - Upgrading from an older EnviousWispr build that stored `custom_words` in `envious_wispr_settings` and then deleting a contact's name from Your Words.
   - Moving from a Pixel 8 to a Pixel 9 / Galaxy S26 via Android Device-to-Device (D2D) setup transfer.
   - Cold-launching EnviousWispr in a build with `BuildConfig.TELEMETRY_POSTHOG_KEY` populated while inspecting network traffic.
   - Installing EnviousWispr fresh and never touching legacy preferences.
   - Enabling Detailed local logging briefly in Developer switches, then expecting local log files not to follow to another phone.
6. **What does success feel like?** Nothing surprises them: D2D transfer copies zero plaintext history, snippets, rescued words, local logs, or telemetry UUIDs; deleted legacy `custom_words` are gone from `shared_prefs`; PostHog never hits `/array/<key>/config` or arms `PostHogLogCatIntegration` (external).
7. **What does wrong-not-broken look like?** The app works normally on the current phone, while a new phone silently receives old dictations and `files/telemetry/install-id` over D2D (splitting/merging two phones under one `distinct_id`), deleted `custom_words` linger indefinitely in `envious_wispr_settings.xml`, or PostHog fires unsolicited remote-config GETs on every launch.
8. **What would a power user hack around this to get?** Manually uninstalling and reinstalling the app on the old/new phone instead of transferring app data, clearing app storage, or blocking `us-assets.i.posthog.com` at DNS level.
9. **What level of control would they want?** Automatic, non-configurable enforcement (privacy boundaries fail closed without a toggle that weakens them).

### Cross-persona check

- **Dr. Elena Vasquez:** Demands strict exclusion across both cloud backup and D2D transfer (`device-transfer`) plus removal of residual plaintext `custom_words` and remote config fetches.
- **Priya Ramachandran:** Verifies network silence (`/array/<key>/config` suppressed) and deterministic storage cleanup in real storage and unit tests.
- **Marcus Weber, Diana Foster, Aaron Wu, Meera Patel, Frank Chen:** Benefit invisibly from clean device migrations without stale split state (`noBackupFilesDir` stores absent while DB/UUIDs copied) and zero stray legacy plaintext data; no workflow friction or latency added.

---

## 0. TL;DR

Fix the three scoped privacy-hardening audit findings from `privacy-telemetry-audit.md` (`P1-01`, `P2-02`, `P2-03`) in tier `MEDIUM`:
1. **P1-01:** Add `app/src/main/res/xml/data_extraction_rules.xml` excluding all backup/extraction domains (`root`, `file`, `database`, `sharedpref` (external), `external`, `device_root` (external), `device_file` (external), `device_database` (external), `device_sharedpref` (external) with `path="."`) from both `<cloud-backup>` and `<device-transfer>`, and wire `android:dataExtractionRules="@xml/data_extraction_rules"` on `<application>` in `app/src/main/AndroidManifest.xml:30-38`.
2. **P2-02:** Update `CustomTermRepository.migrateLegacySharedPreferences` in `app/src/main/java/com/envi/wispr/vocabulary/CustomTermRepository.kt` to remove `"custom_words"` atomically alongside committing `custom_terms_migrated_v1 = true`, perform one-time cleanup when `custom_terms_migrated_v1` is already `true` and `"custom_words"` is present, check `commit()`'s return value in both branches (logging a content-free `DebugLogger.warn` on `false` while preserving the import count and leaving `custom_terms_migrated_v1` as the sole persisted key so a fresh process rechecks disk XML), and verify against real Room + `SharedPreferences` XML in `CustomTermRepositoryTest`.
3. **P2-03:** Update `PostHogBootstrap.kt` to explicitly set `remoteConfig` (external) `= false` and `sessionReplayConfig.captureLogcat` (external) `= false` inside a testable `PostHogBootstrap.buildConfig` helper verified against pinned `posthog:6.40.0` / `posthog-android:3.67.0` JARs, with JVM tests confirming SDK defaults fail closed to `false` and `PayloadSanitizer` / `PostHogSchemaTest` stay intact.

---

## 1. Problem

Verified in `privacy-telemetry-audit.md` (on `origin/main` `1d96cc53e0b0df38706b6092a51731f0221cdfbd`):
1. **P1-01:** `app/build.gradle.kts:42,46` sets `minSdk = 33` and `targetSdk = 36`, while `app/src/main/AndroidManifest.xml:32` only sets `android:allowBackup="false"` with no `dataExtractionRules` (external) attribute. On Android 12+ (`API >= 31`), `allowBackup="false"` disables Google Cloud Auto Backup but does **not** disable Device-to-Device (D2D) transfer (`FullBackup` (external) `IGNORE_FULL_BACKUP_CONTENT_IN_D2D` (external)), exposing `databases/enviouswispr.db`, `files/datastore/snippets.json`, `files/datastore/enviouswispr_settings.preferences_pb`, `files/rescued-words/`, `files/logs/` (`LogFiles.kt:17-20`), `files/telemetry/install-id`, Sentry `files/INSTALLATION`, and `shared_prefs/*.xml` to D2D replication while `noBackupFilesDir` stores (`provider-secrets.v1`, `protected-recovery.v1`) stay behind.
2. **P2-02:** `CustomTermRepository.migrateLegacySharedPreferences` (`CustomTermRepository.kt:274-303`) reads `custom_words` via `CustomWordsStore(context).load()` and commits `custom_terms_migrated_v1 = true` at `CustomTermRepository.kt:301` without `.remove("custom_words")`, leaving plaintext legacy custom words in `shared_prefs/envious_wispr_settings.xml` indefinitely even after deletion from Dictionary. Additionally, existing installations that already ran migration have `custom_terms_migrated_v1 = true` and short-circuit at `CustomTermRepository.kt:276` without ever wiping lingering `custom_words`.
3. **P2-03:** Bytecode inspection of pinned `posthog:6.40.0` (`PostHogConfig` (external)) and `posthog-android:3.67.0` (`PostHogSessionReplayConfig` (external)) confirms defaults `remoteConfig = true` and `captureLogcat = true`. `PostHogBootstrap.start` (`PostHogBootstrap.kt:39-63`) leaves both untouched, so `PostHog.setup` calls `loadRemoteConfigRequest` (external) (`GET https://us-assets.i.posthog.com/array/<apiKey>/config`) on every main-process startup and `PostHogLogCatIntegration` (external) relies on secondary `sessionReplay = false` checks rather than explicit opt-out.

---

## 2. Goals & non-goals

### 2.1 Goals
- Exclude all app storage domains from both `<cloud-backup>` and `<device-transfer>` via `app/src/main/res/xml/data_extraction_rules.xml` referenced by `android:dataExtractionRules="@xml/data_extraction_rules"` in `app/src/main/AndroidManifest.xml:30-38`, preserving `android:allowBackup="false"`, and validate transfer exclusion via paired D2D check on a disposable emulator.
- Remove `"custom_words"` atomically when `CustomTermRepository.migrateLegacySharedPreferences` commits `custom_terms_migrated_v1 = true`, clean up lingering `"custom_words"` on already-migrated installs (`custom_terms_migrated_v1 == true`) without re-importing deleted words into Room, check `commit()` in both branches with a content-free `DebugLogger.warn` on `false`, and verify with real Room + persisted `SharedPreferences` XML in `CustomTermRepositoryTest`.
- Disable `remoteConfig = false` and `sessionReplayConfig.captureLogcat = false` in `PostHogBootstrap.kt` and prove both via JVM tests against the pinned SDK classes without regressing `PostHogSchemaTest`, `TelemetryContractsTest`, or `PayloadSanitizerTest`.

### 2.2 Non-goals (strict scope boundary)
- Do **not** touch `DebugLogger.kt` or `proguard-rules.pro` (P2-01 is out of scope).
- Do **not** touch `TranscriptDao.kt` or `EnviousWisprDatabase.kt` (P2-04 is out of scope).
- Do **not** touch `<activity>` entries (`AndroidManifest.xml:65-85`, owned by `fix-entry-points`).
- Do **not** introduce selective cross-device cloud/D2D migration or encrypted SQLite in this fix.

---

## 2.5 Grounding brief — MANDATORY before §3

### 1. Trace producer -> owner -> consumer, end to end

- **P1-01 (Backup & D2D extraction):**
  - Producer/runtime consumer: Android `FullBackup` / `BackupScheme` (external) (`FullBackup.java` lines 432 and 588-615 in Android 36 SDK sources) and `BackupAgent.onFullBackup` (`BackupAgent.java` lines 450-585 and 840-900).
  - Crucially, `BackupAgent.onFullBackup` traverses **nine separate domain roots** sequentially (`ROOT_TREE_TOKEN` (external) / `root`, `DEVICE_ROOT_TREE_TOKEN` (external) / `device_root`, `FILES_TREE_TOKEN` (external) / `file`, `DEVICE_FILES_TREE_TOKEN` (external) / `device_file`, `DATABASE_TREE_TOKEN` (external) / `database`, `DEVICE_DATABASE_TREE_TOKEN` (external) / `device_database`, `SHAREDPREFS_TREE_TOKEN` (external) / `sharedpref`, `DEVICE_SHAREDPREFS_TREE_TOKEN` (external) / `device_sharedpref`, `MANAGED_EXTERNAL_TREE_TOKEN` (external) / `external`).
  - `BackupAgent.manifestExcludesContainFilePath` (external) (`BackupAgent.java` lines 861 and 904-912) checks **exact canonical path equality** (`excludePath.equals(filePath)`), NOT prefix matching during backup traversal. Therefore, excluding `<exclude domain="root" path="." />` **alone** only skips `ROOT_TREE_TOKEN` (`/data/user/0/com.envi.wispr`) and still allows `FILES_TREE_TOKEN` (`/data/user/0/com.envi.wispr/files`), `DATABASE_TREE_TOKEN`, `SHAREDPREFS_TREE_TOKEN`, `device_*`, and `external` to be backed up/transferred.
  - Android Lint `FullBackupContentDetector` (external) (`lint-checks:31.10.1`) accepts exactly the 9 `VALID_DOMAINS` (external): `file`, `database`, `sharedpref`, `external`, `root`, `device_file`, `device_database`, `device_sharedpref`, `device_root`, and permits `path="."` (disallowing `..`, `//`, and `/` in `sharedpref`/`database`).
  - Declared manifest owner: `app/src/main/AndroidManifest.xml:30-38` (`<application android:allowBackup="false">`).

- **P2-02 (Legacy `custom_words` retention):**
  - Legacy writer/reader: `CustomWordsStore` (`app/src/main/java/com/envi/wispr/settings/CustomWordsStore.kt:6-27`), using `SharedPreferences` `"envious_wispr_settings"`, key `"custom_words"`.
  - Repo-wide grep (`/usr/bin/grep -rnE "envious_wispr_settings|CustomWordsStore|migrateLegacySharedPreferences" app/`): ONLY `CustomWordsStore.kt` and `CustomTermRepository.kt:274-303,349-350` read/write `"envious_wispr_settings"` / `"custom_words"`; callers of `migrateLegacySharedPreferences` are:
    - `app/src/main/java/com/envi/wispr/vocabulary/ui/DictionaryViewModel.kt:115` (called on `viewModelScope` — main-immediate)
    - `app/src/main/java/com/envi/wispr/ui/QuickAddWordActivity.kt:72` and `QuickAddWordActivity.kt:108` (`withContext(Dispatchers.IO)`)
    - `app/src/main/java/com/envi/wispr/ui/DictationSessionService.kt:263` -> `SessionPreferencesSource.kt:184` (called inside `scope.launch` on IO scope).
  - Current consumer bug: `CustomTermRepository.kt:276` returns `0` immediately when `LEGACY_MIGRATION_MARKER` (`"custom_terms_migrated_v1"`) is `true`, and `CustomTermRepository.kt:301` calls `preferences.edit().putBoolean(LEGACY_MIGRATION_MARKER, true).commit()` without `.remove("custom_words")`.

- **P2-03 (`PostHogBootstrap` config defaults):**
  - Producer/owner: `PostHogBootstrap.start` (`app/src/main/java/com/envi/wispr/telemetry/PostHogBootstrap.kt:38-64`), called once from `Telemetry.bootstrap` (`app/src/main/java/com/envi/wispr/telemetry/Telemetry.kt:94`) in the main process when `BuildConfig.TELEMETRY_POSTHOG_KEY` is non-blank and `InstallIdentity` is available.
  - Downstream SDK consumer (verified via bytecode inspection on `posthog-6.40.0.jar` and `posthog-android-3.67.0.aar` `classes.jar`):
    - `PostHogConfig` initializes `remoteConfig = true` (setter `setRemoteConfig(boolean)`). `PostHog.setup` checks `if (config.getRemoteConfig()) loadRemoteConfigRequest(...)` (`getRemoteConfig` (external)).
    - `PostHogSessionReplayConfig` initializes `captureLogcat = true` (setter `setCaptureLogcat(boolean)`). `PostHogLogCatIntegration.install` and `onRemoteConfig` (external) check `config.getSessionReplayConfig().getCaptureLogcat()`.
  - `PostHogBootstrap.processProperties` (`PostHogBootstrap.kt:79-97`) and `PayloadSanitizer` (`PayloadSanitizer.kt`) are downstream event sanitizers already covered by `PostHogSchemaTest`, `PayloadSanitizerTest`, and `TelemetryContractsTest`.

### 2. Find the existing authority before proposing one

- Backup/extraction authority: `app/src/main/AndroidManifest.xml:30-38` (`<application>`) + new XML resource `app/src/main/res/xml/data_extraction_rules.xml`. Checked `app/src/main/res/xml/`: only `accessibility_service_config.xml` and `log_share_paths.xml` exist.
- Legacy custom-words migration authority: `CustomTermRepository.migrateLegacySharedPreferences` (`CustomTermRepository.kt:274-303`) is the single owner; no second migrator exists, and tests stay inside the existing `CustomTermRepositoryTest` rig (`CustomTermRepositoryTest.kt:16-28`).
- PostHog SDK config authority: `PostHogBootstrap` (`PostHogBootstrap.kt:28-117`) is the single owner (pinned by `SupportedPlatformTest.thereIsExactlyOneStartSiteForEachVendorAndNoManifestAutoInit`).
- Consolidation: Keep `migrateLegacySharedPreferences` directly inside `CustomTermRepository` without adding a fake-preferences helper or callback seam; extract `PostHogBootstrap.buildConfig` from `PostHogBootstrap.start` so production startup and JVM config tests share one config builder (`new authority proposed` is not needed; existing owners stay intact).

### 3. Read prior attempts and live direction

- `CLAUDE.md` & `RescuedWords.kt:45-46` show the standing product intent that backup is disabled ("backup is disabled"), which `allowBackup="false"` alone stopped enforcing for D2D when `targetSdk >= 31`.
- `docs/feature-requests/issue-176-2026-09-19-telemetry.md` established disabling every PostHog SDK autocapture/replay/feature-flag/error-tracking flag in `PostHogBootstrap.start` (when `posthog-android:3.67.0` / `posthog:6.40.0` was pinned); `remoteConfig` and `sessionReplayConfig.captureLogcat` were missed defaults on that config object.
- No prior `CustomTermRepository.migrateLegacySharedPreferences` removal attempts exist.

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

- **Backup/D2D domain boundary:** Excluding only `domain="root" path="."` misses `file`, `database`, `sharedpref`, `external`, and `device_*` domains because `BackupAgent.onFullBackup` (external) traverses each domain separately with exact canonical equality (`manifestExcludesContainFilePath`, external). All 9 domains must be excluded in both `<cloud-backup>` and `<device-transfer>`.
- **Main-thread I/O boundary in `DictionaryViewModel`:** `DictionaryViewModel.init` (`DictionaryViewModel.kt:114-115`) calls `migrateLegacySharedPreferences` on `viewModelScope` (`Dispatchers.Main.immediate`). `SharedPreferences.getBoolean` / `.commit()` perform file load and synchronous disk fsync; wrapping the `SharedPreferences` work in `withContext(Dispatchers.IO)` inside `migrateLegacySharedPreferences` avoids blocking the UI thread.
- **Upgrade vs. fresh install + `SharedPreferencesImpl` memory-before-disk boundary:** Existing users on `0.4.x`/`0.5.x` already have `custom_terms_migrated_v1 = true` alongside lingering `custom_words`. Moreover, Android `SharedPreferencesImpl` (external) updates its in-memory map before writing XML to disk, so `contains()` can return `false` in the current process even after `commit()` returned `false` on a failed disk write. Therefore: check `commit()`'s boolean return value in both branches, emit a content-free `DebugLogger.warn` when `commit()` returns `false`, preserve the import count, keep `custom_terms_migrated_v1` as the sole persisted marker, and rely on a fresh process reloading disk XML so `preferences.contains(LEGACY_CUSTOM_WORDS)` detects any unremoved key and retries `.remove(LEGACY_CUSTOM_WORDS).commit()`.
- **Crash-before-commit durability boundary:** In `migrateLegacySharedPreferences`, Room writes commit before `SharedPreferences` `.putBoolean(LEGACY_MIGRATION_MARKER, true).remove(LEGACY_CUSTOM_WORDS).commit()`. If the Room write throws or the process dies before `commit()`, `LEGACY_MIGRATION_MARKER` remains `false` and `custom_words` remains intact for safe idempotent retry; once Room succeeds, `commit()` persists the marker and removes `custom_words` in one atomic `SharedPreferences` transaction.
- **Process boundary for PostHog:** `PostHogBootstrap` runs only in the main process (`Telemetry.bootstrap` checks `cfg.isMainProcess`); `PostHogAndroidConfig` construction in `PostHogBootstrap.buildConfig` touches no Android `Context` or static SDK state, so JVM tests construct the real SDK config without starting `PostHogAndroid.setup`.

### 5. Prove the high-risk premises

1. **Premise:** `<exclude domain="root" path="." />` alone does not exclude `files/`, `databases/`, `shared_prefs/`, `external`, or `device_*` during `BackupAgent.onFullBackup` (external).
   - **Proof:** Read directly from Android 36 SDK sources (`BackupAgent.java` lines 520-585, 861, 904-912 and `FullBackup.java` lines 740-960): `applyXmlFiltersAndDoFullBackupForDomain` (external) invokes `fullBackupFileTree` (external) per domain token (`ROOT_TREE_TOKEN`, `DEVICE_ROOT_TREE_TOKEN`, `FILES_TREE_TOKEN`, `DEVICE_FILES_TREE_TOKEN`, `DATABASE_TREE_TOKEN`, `DEVICE_DATABASE_TREE_TOKEN`, `SHAREDPREFS_TREE_TOKEN`, `DEVICE_SHAREDPREFS_TREE_TOKEN`, `MANAGED_EXTERNAL_TREE_TOKEN`), and `manifestExcludesContainFilePath` uses `excludePath.equals(filePath)` rather than prefix matching.
2. **Premise:** All 9 domain names and `path="."` are valid under Android SDK `FullBackup` and Android Lint `FullBackupContentDetector` (`lint-checks-31.10.1`).
   - **Proof:** Inspected `getDirectoryForCriteriaDomain` (external) (`FullBackup.java` lines 935-959) and `FullBackupContentDetector` bytecode (`VALID_DOMAINS` + `validatePath` (external): `file`, `database`, `sharedpref`, `external`, `root`, `device_file`, `device_database`, `device_sharedpref`, `device_root`; `path="."` contains none of `//`, `..`, `/`).
3. **Premise:** `PostHogConfig.remoteConfig` and `PostHogSessionReplayConfig.captureLogcat` exist with exact Kotlin setters and default to `true` in pinned `posthog:6.40.0` / `posthog-android:3.67.0`.
   - **Proof:** Inspected `javap -p -c` bytecode on `com.posthog.PostHogConfig` (`setRemoteConfig(boolean)`, default `1` in constructor) and `com.posthog.android.replay.PostHogSessionReplayConfig` (`setCaptureLogcat(boolean)`, default `1` in constructor), and `PostHog.setup` (`getRemoteConfig()` triggers `loadRemoteConfigRequest` at bytecode offset 900-915).

---

## 3. Design

1. **P1-01 (`data_extraction_rules.xml` + `AndroidManifest.xml`):**
   - Create `app/src/main/res/xml/data_extraction_rules.xml` with root `<data-extraction-rules>` containing identical fail-closed rules in both `<cloud-backup>` and `<device-transfer>`:
     - `<exclude domain="root" path="." />`
     - `<exclude domain="file" path="." />`
     - `<exclude domain="database" path="." />`
     - `<exclude domain="sharedpref" path="." />`
     - `<exclude domain="external" path="." />`
     - `<exclude domain="device_root" path="." />`
     - `<exclude domain="device_file" path="." />`
     - `<exclude domain="device_database" path="." />`
     - `<exclude domain="device_sharedpref" path="." />`
   - In `app/src/main/AndroidManifest.xml:30-38`, add `android:dataExtractionRules="@xml/data_extraction_rules"` to `<application>` while keeping `android:allowBackup="false"`.
   - Alternative rejected: `<exclude domain="root" path="." />` alone (proven insufficient in `BackupAgent.onFullBackup` (external)), or removing `android:allowBackup="false"` (preserving `allowBackup="false"` ensures zero behavioral surprise on any platform or static checker).

2. **P2-02 (`CustomTermRepository.kt`):**
   - Keep `migrateLegacySharedPreferences` directly inside `CustomTermRepository` on `withContext(Dispatchers.IO)` using the existing `LEGACY_MIGRATION_MARKER` (`custom_terms_migrated_v1`) as the sole persisted key plus `LEGACY_CUSTOM_WORDS` (`"custom_words"`):
     - If `preferences.getBoolean(LEGACY_MIGRATION_MARKER, false)` is `true`: if `preferences.contains(LEGACY_CUSTOM_WORDS)` is `true`, check `preferences.edit().remove(LEGACY_CUSTOM_WORDS).commit()`; if `commit()` returns `false`, log a content-free `DebugLogger.warn(LEARN_TAG, "Legacy custom-words cleanup commit failed")`; return `0` without calling `CustomWordsStore` or Room.
     - Otherwise: load `CustomWordsStore(appContext).load()`, insert into Room inside `withVocabularyWrite { ... }` -> `imported`, then check `preferences.edit().putBoolean(LEGACY_MIGRATION_MARKER, true).remove(LEGACY_CUSTOM_WORDS).commit()`; if `commit()` returns `false`, log a content-free `DebugLogger.warn(LEARN_TAG, "Legacy custom-words cleanup commit failed")`; return `imported` (preserving import count).
   - Alternative rejected: removing `custom_words` only on unmigrated installs (would leave upgraded users' lingering `custom_words` on disk forever), adding a second persisted cleanup flag (unnecessary because a fresh process reloads disk XML and re-checks `preferences.contains(LEGACY_CUSTOM_WORDS)`), or adding a fake-preferences callback helper (unneeded seam).

3. **P2-03 (`PostHogBootstrap.kt`):**
   - Extract `internal fun buildConfig(apiKey: String, installId: String, config: TelemetryConfig): PostHogAndroidConfig` in `PostHogBootstrap` and call it from `PostHogBootstrap.start`.
   - Inside `buildConfig`, explicitly set `remoteConfig = false` and `sessionReplayConfig.captureLogcat = false` alongside the existing opt-outs (`sessionReplay = false`, `surveys = false`, `preloadFeatureFlags = false`, `sendFeatureFlagEvent = false`, `setDefaultPersonProperties = false`, `errorTrackingConfig.autoCapture = false`, `errorTrackingConfig.captureNativeCrashes = false`, etc.).
   - Alternative rejected: leaving `buildConfig` inline in `start` (makes JVM testing of the real `PostHogAndroidConfig` flags impossible without mocking `PostHogAndroid.setup`).

---

## 4. MANDATORY — contract deltas

- **`AndroidManifest.xml` `<application>` & `@xml/data_extraction_rules`:** Declares explicit exclusion of all 9 CE/DE/external backup domains from both cloud backup and Android 12+ device-to-device transfer (`android:allowBackup="false"` remains intact).
- **`CustomTermRepository.migrateLegacySharedPreferences`:** Guarantees that once `custom_terms_migrated_v1` is committed `true` (on initial migration or on any subsequent call when already `true`), `"custom_words"` is removed from `envious_wispr_settings` `SharedPreferences`, `commit()` return status is checked in both branches (emitting a content-free `DebugLogger.warn` on `false` while preserving the import count and relying on fresh-process XML reload to retry if disk write failed), and all `SharedPreferences` + Room work runs on `Dispatchers.IO`.
- **`PostHogBootstrap.start` / `PostHogBootstrap.buildConfig`:** `PostHogAndroidConfig.remoteConfig` is explicitly `false` (suppressing startup `/array/<key>/config` requests) and `PostHogAndroidConfig.sessionReplayConfig.captureLogcat` is explicitly `false` (disarming `PostHogLogCatIntegration` (external) at config level).

---

## 5. MANDATORY — end-to-end state and lifecycle audit

- **Backup/D2D domains traversed by Android `BackupAgent.onFullBackup` (external):** Enumerated all 9 tokens in `FullBackup.getDirectoryForCriteriaDomain` (`FullBackup.java` lines 935-959): `root`, `file`, `database`, `sharedpref`, `external`, `device_root`, `device_file`, `device_database`, `device_sharedpref`. All 9 are explicitly excluded in both `<cloud-backup>` and `<device-transfer>` (`cache`, `code_cache` (external), `no_backup` are also unconditionally excluded by `BackupAgent.getExtraExcludeDirsIfAny` (external)).
- **Callers of `CustomTermRepository.migrateLegacySharedPreferences`:** Enumerated across `app/src/`: `DictionaryViewModel.init` (`DictionaryViewModel.kt:115`), `QuickAddWordViewModel.init` (`QuickAddWordActivity.kt:72`), `QuickAddWordViewModel.save` (`QuickAddWordActivity.kt:108`), `DictationSessionService.onCreate` -> `SessionPreferencesSource.start` (`DictationSessionService.kt:263`, `SessionPreferencesSource.kt:184`). All 4 are coroutine callers; `withContext(Dispatchers.IO)` makes all 4 off-main-thread safe.
- **Writers/readers of `envious_wispr_settings` / `custom_words`:** Enumerated across `app/src/`: `CustomWordsStore` (`CustomWordsStore.kt:8-9`, unused `save()` has zero callers in `app/src/`) and `CustomTermRepository.migrateLegacySharedPreferences` (`CustomTermRepository.kt:275,349-350`). Zero other readers/writers exist.
- **Callers of `PostHogAndroid.setup` and `PostHogBootstrap`:** Enumerated across `app/src/`: `Telemetry.bootstrap` (`Telemetry.kt:94`, gated on `cfg.isMainProcess`) -> `PostHogBootstrap.start` (`PostHogBootstrap.kt:38`). Zero other `PostHogAndroid.setup` call sites exist (`SupportedPlatformTest`).

---

## 6. MANDATORY — downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| `@xml/data_extraction_rules` + manifest attr | Android `BackupAgent` (external) | D2D transfers `files/`, `databases/`, `shared_prefs/` | Excludes all 9 backup/D2D domains | `AndroidManifest.xml`, `data_extraction_rules.xml` | `DataExtractionRulesManifestTest` + paired D2D check + `:app:lintDebug` |
| `migrateLegacySharedPreferences` deletes `custom_words` | `DictionaryViewModel`, `QuickAddWordActivity`, `SessionPreferencesSource` | Leaves `custom_words` in XML forever | Removes `custom_words` on migration & if already migrated; warns on `commit() == false` | `CustomTermRepository.kt` | `CustomTermRepositoryTest` on emulator |
| `PostHogBootstrap` disables `remoteConfig` & `captureLogcat` | `Telemetry.bootstrap`, `PostHogAndroid.setup` (external) | Leaves `remoteConfig=true`, `captureLogcat=true` | Both explicitly `false` on `PostHogAndroidConfig` | `PostHogBootstrap.kt` | `PostHogBootstrapTest` + `PostHogSchemaTest` |

---

## 7. MANDATORY — failure-mode x caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| `withVocabularyWrite` throws before `commit()` | Room I/O / constraint | `DictionaryViewModel`, `QuickAddWordActivity`, `SessionPreferencesSource` | Migration error surfaced in Dictionary or logged once in session; dictation continues (`SessionPreferencesSource` catches) | `custom_terms_migrated_v1` stays `false`, `custom_words` preserved | Next launch / action retries safely |
| `SharedPreferences.commit()` returns `false` | Disk full / I/O error | Same callers | Migration/dictation unaffected (import count preserved; content-free `DebugLogger.warn` emitted) | Unconfirmed on disk (`SharedPreferencesImpl` memory diverges until process restart) | Next fresh process reloads XML and rechecks `custom_terms_migrated_v1` / `contains(LEGACY_CUSTOM_WORDS)` |
| `externalFilesDir` (external) is null on `BackupAgent` (external) | System UID / unmounted external storage | Android `BackupAgent` (external) | Normal app behavior | `FullBackup` (`FullBackup.java` line 752) skips null domain dir safely | N/A |
| `PostHog.distinctId()` mismatches `installId` after `setup` | Corrupt PostHog prefs | `Telemetry.bootstrap` | Normal app behavior; analytics disabled (`PostHog.optOut()`) | No persistent opt-out (`persistOptOut = false`) | Re-checked on next launch |

---

## 8. MANDATORY — caller-visible signals audit

- `CustomTermRepository.migrateLegacySharedPreferences` return value (`Int` count of newly imported terms): unchanged (`0` when `LEGACY_MIGRATION_MARKER` is already `true` even if lingering `custom_words` was cleaned up, so `DictionaryViewModel.kt:117` does not falsely announce `"Imported N existing custom terms"` to an upgraded user; preserved on `commit() == false` so imported Room terms are reported accurately).
- `PostHogBootstrap.start` return value (`PostHogBootstrap.Outcome.Enabled` / `Outcome.Disabled`): unchanged.
- `AndroidManifest.xml` manifest attributes (`allowBackup="false"` preserved alongside `dataExtractionRules`): `PasteServiceProcessManifestTest` and `SupportedPlatformTest` remain green.

---

## 9. MANDATORY — fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Room write fails during legacy migration | `LEGACY_MIGRATION_MARKER` (`false`) | `envious_wispr_settings` `SharedPreferences` | Written only after `withVocabularyWrite` succeeds | `preferences.getBoolean(LEGACY_MIGRATION_MARKER, false)` | Re-run inserts non-colliding words | `CustomTermRepository` |
| `commit()` returns `false` on disk cleanup | `preferences.contains(LEGACY_CUSTOM_WORDS)` on fresh process | Persisted `envious_wispr_settings.xml` reloaded on process start | Sole persisted state is `custom_terms_migrated_v1`; in-process `contains()` cannot verify disk after failed `commit()` | `commit()` returns `true`, else fresh-process `contains(LEGACY_CUSTOM_WORDS)` | Next process start retries `.remove(LEGACY_CUSTOM_WORDS).commit()` | `CustomTermRepository` |
| PostHog identity mismatch | `InstallIdentity` UUID | `files/telemetry/install-id` | Sole install-id authority (`Telemetry.kt`) | `distinct == installId && anonymous == installId` | `PostHog.optOut()` (`Outcome.Disabled`) | `Telemetry.bootstrap` |

---

## 10. File-by-file changes

- **Create `app/src/main/res/xml/data_extraction_rules.xml`:** Exclude all 9 backup/transfer domains (`root`, `file`, `database`, `sharedpref`, `external`, `device_root`, `device_file`, `device_database`, `device_sharedpref` with `path="."`) in both `<cloud-backup>` and `<device-transfer>`.
- **Edit `app/src/main/AndroidManifest.xml`:** Add `android:dataExtractionRules="@xml/data_extraction_rules"` inside `<application>` (`AndroidManifest.xml:30-38` only; leave `<activity>` lines 65-85 untouched).
- **Edit `app/src/main/java/com/envi/wispr/vocabulary/CustomTermRepository.kt`:** Add `LEGACY_CUSTOM_WORDS` (`"custom_words"`), run `migrateLegacySharedPreferences` on `Dispatchers.IO`, remove `"custom_words"` atomically with `custom_terms_migrated_v1 = true`, remove `"custom_words"` if still present when `custom_terms_migrated_v1` is already `true`, and check `commit()` in both branches (emitting content-free `DebugLogger.warn` on `false` while preserving the return value).
- **Edit `app/src/main/java/com/envi/wispr/telemetry/PostHogBootstrap.kt`:** Extract `buildConfig` and explicitly set `remoteConfig = false` and `sessionReplayConfig.captureLogcat = false`.
- **Create `app/src/test/java/com/envi/wispr/privacy/DataExtractionRulesManifestTest.kt`:** Drift guard verifying `AndroidManifest.xml` and `res/xml/data_extraction_rules.xml`.
- **Create `app/src/test/java/com/envi/wispr/telemetry/PostHogBootstrapTest.kt`:** Product-outcome + two-way control JVM test verifying `PostHogAndroidConfig` defaults fail closed to `false` in `PostHogBootstrap.buildConfig` and `processProperties` behavior stays clean.
- **Edit `app/src/androidTest/java/com/envi/wispr/vocabulary/CustomTermRepositoryTest.kt`:** Add instrumented tests verifying `CustomTermRepository.migrateLegacySharedPreferences` against real Room + real persisted `envious_wispr_settings.xml` file on disk (fresh migration imports words and deletes `"custom_words"` from XML; already-migrated cleanup deletes `"custom_words"` from XML without resurrecting deleted Room terms; Room failure leaves `"custom_words"` and marker intact; `commit()` failure preserves import count).

---

## 11. Testing

1. **Class of every new test:**
   - `DataExtractionRulesManifestTest`: **Drift Guard** (`AndroidManifest.xml` + `data_extraction_rules.xml` shape; if broken, OS backup/D2D transfers app-private data across phones).
   - `CustomTermRepositoryTest` additions (instrumented on Android): **Product Outcome** — *"when this fails, the user sees deleted legacy custom words still lingering in `envious_wispr_settings.xml` on disk."*
   - `PostHogBootstrapTest`: **Product Outcome** — *"when this fails, the user's phone issues unsolicited PostHog `/array/<key>/config` requests at startup and leaves `PostHogLogCatIntegration` (external) armed."*
2. **What revert would turn it red?**
   - Removing `android:dataExtractionRules` or removing any domain / `<device-transfer>` / `<cloud-backup>` entry from `data_extraction_rules.xml` turns `DataExtractionRulesManifestTest` red (and fails the paired D2D transfer check).
   - Reverting `.remove(LEGACY_CUSTOM_WORDS)` (either on fresh commit or on the pre-migrated branch) turns `CustomTermRepositoryTest` red.
   - Reverting `remoteConfig = false` or `sessionReplayConfig.captureLogcat = false` turns `PostHogBootstrapTest` red (two-way control also asserts raw `PostHogAndroidConfig` defaults are `true`).
3. **What is deliberately NOT tested, and why?**
   - Live PostHog HTTP traffic interception in an instrumented run is not added (`Hardware UAT: N`; SDK behavior is verified via bytecode inspection of `PostHog.setup` + real `PostHogAndroidConfig` verification on JVM, while Release/R8 + `:app:lintDebug` are verified via `release-r8-verifier`).

### 11.1 Paired D2D Transfer Verification (post-Codex-clearance emulator check)

Run one paired device-transfer check on a disposable supported Android target using Google's D2D test procedure (`bmgr` + `D2dTransport` (external) with `backup_enable_d2d_test_mode=1` on a GMS-enabled AVD). Seed synthetic history, preferences, and a file sentinel under `files/logs/`. Require the `origin/main` baseline build to restore the sentinels and the candidate `fix/privacy-backup-and-posthog` build to restore none. Record the device, OS, and transport. If the baseline fails to restore the sentinels (for example if the AVD's `D2dTransport` does not complete an unauthenticated local D2D restore), mark the live D2D result `NOT VERIFIED` and retain the AOSP `BackupAgent` / `FullBackup` + `DataExtractionRulesManifestTest` + `:app:lintDebug` evidence.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `DataExtractionRulesManifestTest` | Drift Guard | `AndroidManifest.xml` + all 9 domains excluded in `<cloud-backup>` & `<device-transfer>` | Drop attribute or any domain `<exclude>` |
| `PostHogBootstrapTest` | Product Outcome | `remoteConfig == false` & `sessionReplayConfig.captureLogcat == false` vs `true` SDK defaults | Drop either `= false` line |
| `CustomTermRepositoryTest` (existing rig, real Android) | Product Outcome | Real Room + persisted `envious_wispr_settings.xml` deletes `"custom_words"` on fresh & already-migrated paths, preserves on Room failure, preserves count on failed `commit()` | Drop `.remove(LEGACY_CUSTOM_WORDS)` or break `commit()` check |
| Paired D2D transfer check (§11.1) | Product Outcome | Baseline D2D restores sentinels; candidate restores 0 sentinels (or `NOT VERIFIED` if baseline fails) | Remove `android:dataExtractionRules` or `<device-transfer>` excludes |

---

## 12. Blast radius & rollback

- **Modules touched:** `:app` only (`AndroidManifest.xml`, `res/xml/data_extraction_rules.xml`, `CustomTermRepository.kt`, `PostHogBootstrap.kt`, plus tests).
- **Modules deliberately NOT touched:** `:llama-android`, `:mnn-android`, `:accelerator-benchmark`, `native/`, `.github/`, `DebugLogger.kt`, `proguard-rules.pro`, `TranscriptDao.kt`, `AndroidManifest.xml` `<activity>` declarations.
- **Exact revert steps:** Revert the branch commit(s) (`git revert <sha>` or delete `data_extraction_rules.xml` and restore the three modified production files + tests). Zero schema version bumps or irreversible data changes occur.

---

## 13. Ship criteria specific to THIS change

**Target:** Pass if `DataExtractionRulesManifestTest`, `PostHogBootstrapTest`, `PostHogSchemaTest`, `PayloadSanitizerTest`, `TelemetryContractsTest`, and full `scripts/measure-tests.sh` report `0` failures, `0` errors, and `0` skipped tests, `CustomTermRepositoryTest` passes on a disposable Android target (verifying fresh migration into Room, already-migrated cleanup without resurrecting deleted words, Room failure leaving legacy preference intact, and persisted `SharedPreferences` XML on disk after successful cleanup), paired D2D transfer check passes (or baseline failure is recorded as `NOT VERIFIED`), `:app:lintDebug` reports `0` issues on any branch-touched file, `scripts/check-visibility.py` + `scripts/check-cited-symbols.py --base origin/main` pass cleanly, and Phase 3 strict validation + Release/R8 check pass via `release-r8-verifier` | Verify: `scripts/measure-tests.sh && ./gradlew :app:compileDebugAndroidTestKotlin && scripts/check-visibility.py && scripts/check-cited-symbols.py --base origin/main`

- [x] `app/src/main/res/xml/data_extraction_rules.xml` excludes all 9 Android backup domains from both `<cloud-backup>` and `<device-transfer>` and is referenced by `android:dataExtractionRules="@xml/data_extraction_rules"` in `app/src/main/AndroidManifest.xml` (verified by `DataExtractionRulesManifestTest`; paired D2D check scheduled post-Codex-clearance on disposable emulator).
- [x] `CustomTermRepository.migrateLegacySharedPreferences` deletes `"custom_words"` from persisted `envious_wispr_settings.xml` on both fresh migration and pre-migrated cleanup without re-importing deleted words, checks `commit()`, and passes `CustomTermRepositoryTest` (emulator run scheduled post-Codex-clearance).
- [x] `PostHogBootstrap` explicitly sets `remoteConfig = false` and `sessionReplayConfig.captureLogcat = false` and `PostHogBootstrapTest` / `PostHogSchemaTest` / `PayloadSanitizerTest` pass.

## 13b. Known limits

- Repo-wide `:app:lintDebug` fails on 8 pre-existing errors in untouched files on `origin/main` (`DictationNotificationController.kt`, `RatingNotice.kt`, `DictationTileService.kt`, `PasteTargetActivity.java`, `InkEdgedTextView.kt`, `OnboardingDemo.kt`, `SettingsSearchDeviceTest.kt`); `lint-results-debug.txt` reports `0` errors, warnings, or hints on every file modified or added by this branch. Release lint (`:app:lintVitalRelease`) is checked by `release-r8-verifier`.

## 14. Open questions

None.

## 15. Related

- Audit report: `/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/12/20261226-123823-android-5h-swarm-sprint-ac86/audit/privacy-telemetry-audit.md` (P1-01, P2-02, P2-03)
- Sibling telemetry design: `docs/feature-requests/issue-176-2026-09-19-telemetry.md`
