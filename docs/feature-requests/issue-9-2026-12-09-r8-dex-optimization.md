# Issue #9 — Enable R8 DEX Optimization, Shrinking, and Sentry Deobfuscation — 2026-12-09

GitHub issue: `#9`. Tier: LARGE (release shrinking/obfuscation across all classes, JNI bridges, resources, release packaging, and Play CI workflow). Status: DRAFT.

## Preface — Lane + Hardware UAT declaration

**Lane:** Code
`mixed_pr: true` — `Code` (`app/build.gradle.kts`, `app/proguard-rules.pro` (proposed), `app/test-proguard-rules.pro` (proposed), `gradle.properties`, `R8ProguardContractTest` (proposed)): `tests`, `codex-review`, `hardware-uat`; `CI/workflow` (`.github/workflows/play-internal.yml`): `workflow-run`; `Docs/dev-tooling` (`docs/feature-requests/issue-9-2026-12-09-r8-dex-optimization.md`, `scripts/release/build.sh`): `cited-symbols`.

**PAR rows closed:** `none`. Release shrinking, obfuscation, and symbol upload satisfy Google Play's February 15, 2027 DEX Code Optimization requirement without altering user-facing features.

**Hardware UAT:** Y. R8 shrinks and obfuscates the entire release runtime, including the heart path (`:audio`, `:asr`, `:polish`, `:vad`, `PasteAccessibilityService`). Success is a debug-signed isolated R8 release APK on the Android 16 emulator (`emulator-5556`) and/or Play internal build on the S26 Ultra launching cleanly, booting `Telemetry` (`SentryBootstrap` with `assets/sentry-debug-meta.properties` (proposed) UUID), initializing all JNI bridges (`DictionaryTokenizer`, `S1NativeLog`, `CpuFeatures$Companion`, `OpenClProbe`, `S1Native`, `MnnNative`, ONNX Runtime, ML Kit) with zero `NoSuchMethodError` (external) / `UnsatisfiedLinkError` (external) / `ClassNotFoundException` (external), binding `PasteAccessibilityService`, and completing a full real-speech dictation take that lands the polished words in an external editor and History.

## Preface — User Rubric

1. **Who is this user in this moment?** Meera Patel, a time-pressed parent installing EnviousWispr from Google Play on her 6 GB Android phone to reply by voice in Messages between pickups. Thirty seconds ago she tapped Install on the Play listing; thirty seconds from now she wants a fast install and a reliable app that stays listed on Google Play.
2. **Why would they want this?** "The download should be smaller, and the app must not vanish from Google Play or crash without the team being able to fix it."
3. **How would they invoke it?** Never directly; it governs every Play Store release APK/AAB she downloads and any crash report her phone emits if an error occurs.
4. **What app are they in?** Google Play Store (install/update) and then Messages, Gmail, and WhatsApp during normal dictation.
5. **What is their natural input?** "Running five minutes late." / "Grab milk on the way home." / "Yes, six works." / "Tell Grandma I'll call Sunday." / "On my way."
6. **What does success feel like?** She installs a smaller app update without noticing any difference in dictation, and Play Console's DEX optimization warning clears before the February 15, 2027 deadline.
7. **What does wrong-not-broken look like?** A missing ProGuard rule silently breaks `SentrySchema` exception naming (turning crash types into `[REDACTED]`) or obfuscates production crash frames without a mapped `proguard-mapping.txt` (proposed) uploaded to Sentry, leaving customer crashes undiagnosable.
8. **What would a power user hack around this to get?** An engineer debugging a crash without deobfuscation would have to manually download `proguard.map` (external) from Play Console per build and retrace stack traces by hand.
9. **What level of control would they want?** None for end users; release engineering needs deterministic build receipts (`dist/build.json` `sentry_proguard_uuid` (proposed)) and isolated CI upload (`upload-sentry-symbols` (proposed)) so Sentry failure never blocks Play internal publication.

### Cross-persona check

Priya Ramachandran and Aaron Wu care most that R8 optimization never breaks JNI calls or slows cold launch; Dr. Elena Vasquez requires that `SentrySchema` privacy sanitization (`FILE_NAME`, `THROWABLE_NAME`) remains exact under obfuscation and zero secrets enter the repository; Diana Foster and Marcus Weber care that Play compliance keeps the app installable; Frank Chen and Meera benefit from a smaller download (~81% smaller DEX, single `classes.dex`). No persona disagrees on enabling R8 once JNI and Sentry deobfuscation invariants are preserved.

---

## 0. TL;DR

Live Play release `364 (0.4.0)` ships unminified with **35.7 MB** uncompressed DEX and **0% obfuscation**, triggering Play Console's `"DEX code optimization is below our threshold — Fix by Feb 2027"` alert. This LARGE plan enables R8 (`isMinifyEnabled` (external) `= true`, `isShrinkResources` (external) `= true`) on `release` with minimal JNI and `SentrySchema` ProGuard rules in `app/proguard-rules.pro` (proposed), instrumentation suppressions in `app/test-proguard-rules.pro` (proposed), `-Xmx4096m` (external) in `gradle.properties`, deterministic `-PsentryProguardUuid` (proposed) injection into release `assets/sentry-debug-meta.properties` (proposed) (`io.sentry.ProguardUuids` (external)), `scripts/release/build.sh` mapping export + `dist/build.json` `sentry_proguard_uuid` (proposed), a pinned checksummed `sentry-cli 3.5.1` `upload-sentry-symbols` (proposed) limb job in `.github/workflows/play-internal.yml`, and `R8ProguardContractTest` (proposed). Prototype measurements (`7e3839f9`) already verify DEX shrinks **-80.76%** to **6,832,568 B** (`6.83 MB` < 10 MB), **91.03% shrink / 90.28% opt / 90.86% obf**, `proguard.map` embedded, and all 2,443 release unit tests passing.

---

## 1. Problem

- **Live Play Console compliance failure:** Captured Play Console API/UI snapshots (`console-and-policy-audit.md`, `verified-compliance-synthesis.md`) show Production & Internal `364 (0.4.0)` (`artifactId=4860259509947964251`) reports `Total uncompressed DEX size: 35.7 MB` (exceeding Google Play's `10 MB` trigger), `Optimization/Obfuscation/Shrinking/R8 configuration: -`, `ReTrace mapping file: upload`, and an active `"DEX code optimization is below our threshold — Fix by Feb 2027"` alert under `Memory usage | error Bad behavior`.
- **Current `origin/main` build config:** `app/build.gradle.kts` defines no `release` block setting `isMinifyEnabled` (external) or `isShrinkResources` (external), ships no `app/proguard-rules.pro` (proposed), and sets `org.gradle.jvmargs=-Xmx2048m` (`gradle.properties:1`), which throws `ApkFlinger` (external) `OutOfMemoryError` when packaging R8-minified release APKs with `useLegacyPackaging = true` (`app/build.gradle.kts:114`).
- **Missing Sentry deobfuscation pipeline:** `scripts/release/build.sh` neither injects `io.sentry.ProguardUuids` (external) into `assets/sentry-debug-meta.properties` (proposed) nor exports `mapping.txt` alongside `dist/unsigned.aab`, and `.github/workflows/play-internal.yml` has no Sentry symbol upload job, which would render production Sentry stack traces obfuscated once R8 is enabled.

---

## 2. Goals & non-goals

### 2.1 Goals

- **G1.** Enable R8 minification, optimization, obfuscation, and resource shrinking (`isMinifyEnabled` (external) `= true`, `isShrinkResources` (external) `= true` with `proguard-android-optimize.txt` (external) + `app/proguard-rules.pro` (proposed)) on `release` builds so total uncompressed DEX across **all** `.dex` entries in the AAB drops below 10 MB (`~6.83 MB`), with `r8.json` (external) shrinking/optimization/obfuscation `>= 25%` (noting local `r8.json` is an engineering diagnostic on R8 `8.10.24`, while `< 10 MB` total DEX clears Play's threshold) and embedded `proguard.map` (external).
- **G2.** Preserve 100% of third-party (`onnxruntime-android:1.30.0`, `geniex-android:0.4.0`) and first-party (`DictionaryTokenizer`, `S1NativeLog`, `CpuFeatures$Companion`, `OpenClProbe`, `S1Native`, `MnnNative`) JNI entry points, plus all `SentrySchema` invariants (`fileName` preserves R8's synthetic `"SourceFile"` DEX placeholder while `-keepattributes SourceFile,LineNumberTable` (external) without `-renamesourcefileattribute` (external) retains `.kt`/`.java` source file metadata in `mapping.txt` for retracing; `THROWABLE_NAME` via `-keepnames class * extends java.lang.Throwable` (external)), with zero `-dontwarn` (external) in `app/proguard-rules.pro` (proposed).
- **G3.** Support `-PrecoveryQualification=true` (`recoveryQualification` (external)) `releaseAndroidTest` (external) builds via `testProguardFiles` (external) referencing `app/test-proguard-rules.pro` (proposed) and raise `gradle.properties:1` JVM heap to `-Xmx4096m` (external).
- **G4.** Wire deterministic `-PsentryProguardUuid` (proposed) -> release-only generated `assets/sentry-debug-meta.properties` (proposed) (`io.sentry.ProguardUuids=<uuid>`), export `dist/proguard-mapping.txt` (proposed) and `sentry_proguard_uuid` (proposed) in `dist/build.json` from `scripts/release/build.sh`, verify exact `proguard.map` and UUID identity on `dist/signed.aab` inside `scripts/release/publish.py`, and upload ProGuard mappings via a pinned checksummed `sentry-cli` (`3.5.1`, `sha256: 50a1618336cdbb908e5559d6b941f3aa0ef5f341abeca08de40ed8c0070450b4`) `upload-sentry-symbols` (proposed) limb job in `.github/workflows/play-internal.yml` without adding secrets to tracked files.
- **G5.** Add `R8ProguardContractTest` (proposed) locking ProGuard rule invariants, `SentrySchema` alignment, and release R8/UUID config, plus verify runtime JNI/telemetry/dictation on an R8-minified APK.

### 2.2 Non-goals

- Upgrading AGP (`8.10.1`) or R8 (`8.10.24` -> `8.10.33+`); DEX drops to `6.83 MB < 10 MB` (clearing the `> 10 MB` threshold trigger), and an AGP upgrade is tracked separately.
- Native `.so` `debug-files upload` to Sentry (`SentrySchema.kt:200` notes native server symbolication is a separate unverified path; Play Console already receives `Native debug symbols` inside the AAB).
- Using `io.sentry.android.gradle` (external) plugin (`autoUploadProguardMapping` (external) / bytecode tracing); explicit `-PsentryProguardUuid` (proposed) avoids Gradle plugin classpath expansion and unintended bytecode instrumentation.
- Modifying `debug` or `dictionaryQualification` build behavior (`isMinifyEnabled` stays `false` for fast local debug iteration).

---

## 2.5 Grounding brief — MANDATORY before §3

### 1. Trace producer → owner → consumer, end to end

1. **Release build & shrinking (`app/build.gradle.kts` -> AAB/APK):**
   - `scripts/release/build.sh:17-21` runs `./gradlew :app:testReleaseUnitTest :app:lintVitalRelease :app:bundleRelease --rerun-tasks ... -PplayVersionCode="$PLAY_VERSION_CODE" ...`.
   - `app/build.gradle.kts:68-76` configures `buildTypes.getByName("debug")` and currently omits any `buildTypes.getByName("release")` block (except inside `if (recoveryQualification)` at `app/build.gradle.kts:149-153` which sets `signingConfig = signingConfigs.getByName("debug")`).
   - `app/build.gradle.kts:78-83` keeps `noCompress += "onnx"`, `app/build.gradle.kts:112-116` sets `jniLibs.useLegacyPackaging = true`, and `app/build.gradle.kts:133-148` configures `sourceSets` (including `dictionaryJniLibs` (external) and `recoveryQualification`).
   - With `isMinifyEnabled = true` and `isShrinkResources = true`, AGP runs R8 over release classes/resources, writing `app/build/outputs/mapping/release/mapping.txt` (external), embedding `BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map` (external) and `BUNDLE-METADATA/com.android.tools/r8.json` (external) into `app-release.aab`, and copying `dist/unsigned.aab` + `dist/release-notes.json` + `dist/build.json` (`scripts/release/build.sh:24-52`).
2. **Sentry ProGuard UUID (`scripts/release/build.sh` -> `assets/sentry-debug-meta.properties` -> `SentryBootstrap` -> Sentry backend):**
   - Bytecode inspection of `io.sentry:sentry-android:8.57.0` (`dex-r8-compliance-report.md:144-149`): during `SentryAndroid.init` (`SentryBootstrap.kt:44`), `AssetsDebugMetaLoader` (external) reads `assets/sentry-debug-meta.properties` (proposed) (`DebugMetaPropertiesApplier.DEBUG_META_PROPERTIES_FILENAME` (external)) and parses `io.sentry.ProguardUuids` (external) into `SentryOptions.setProguardUuid` (external), attaching `DebugImage(type = "proguard", uuid = <uuid>)` (external) to `SentryBaseEvent.debugMeta` (external).
   - `SentryBootstrap.HANDLED_FIELDS` (`SentryBootstrap.kt:95`) already preserves `"SentryBaseEvent.debugMeta" to "kept"`, and `TelemetryConfig.release` (`TelemetryConfig.kt:24`) builds `"${BuildConfig.APPLICATION_ID}@$versionName+$appBuild"`, matching `SENTRY_RELEASE` for `sentry-cli` release binding.
   - In `.github/workflows/play-internal.yml:44-49`, `build` uploads `dist/` as artifact `unsigned-play-bundle`. `upload-sentry-symbols` (proposed) runs next (`needs: build`, bounded 5-minute timeout), downloads `unsigned-play-bundle` (`dist/unsigned.aab`, `dist/proguard-mapping.txt` (proposed), `dist/build.json`), verifies `sentry-cli` `3.5.1` checksum + bundle parity, and uploads the mapping with `--uuid` matching `sentry_proguard_uuid` (proposed) **before** Play publication; `publish` (`needs: [build, upload-sentry-symbols]`, running whenever `!cancelled() && needs.build.result == 'success'`) still runs `scripts/release/publish.py`, re-verifies `signed.aab` parity after signing, and uploads `signed-play-bundle` (`published-play-bundle`).
3. **Runtime JNI & `SentrySchema` consumers:**
   - First-party `external fun` classes verified via `grep -rn "external fun" app/src/main/ llama-android/ mnn-android/`:
     - `app/src/main/java/com/envi/wispr/dictionary/DictionaryTokenizer.kt:30-34` (`openNative`, `encodeNative`, `closeNative`)
     - `app/src/main/java/com/envi/wispr/polish/S1NativeLog.kt:9` (`installContentFreeLogger`)
     - `app/src/main/java/com/envi/wispr/polish/S1RuntimeKind.kt:126` (`CpuFeatures$Companion` -> `nativeHwcaps`)
     - `app/src/main/java/com/envi/wispr/polish/S1RuntimeKind.kt:158` (`OpenClProbe` -> `nativeOpenError`)
     - `llama-android/src/main/java/com/envi/wispr/llama/S1Native.kt:14-54`
     - `mnn-android/src/main/java/com/envi/wispr/mnn/MnnNative.kt:19-87`
   - `SentrySchema` validators (`SentrySchema.kt:60,211`): `THROWABLE_NAME` matches `([A-Z][A-Za-z0-9_$]{0,80}(Exception|Error)|Exception|Error|Throwable)` and `FILE_NAME` matches `...\.(kt|java|c|cc|cpp|cxx|h|hpp|so|jar|apk|dex|oat|odex|vdex)`.

### 2. Find the existing authority before proposing one

- Release bundle configuration: `app/build.gradle.kts` (`buildTypes`, `androidResources` (external), `packaging`).
- Release build & receipt: `scripts/release/build.sh` (`dist/build.json`) and `scripts/release/publish.py` (`require_dictionary_library`, `require_dictionary_service`, `compiled_release_notes`).
- CI workflow: `.github/workflows/play-internal.yml` (existing `bundletool` sha256 pin pattern at lines `82-83`; `environment: play-internal` at line `63`).
- `new authority proposed`: `app/proguard-rules.pro` (proposed), `app/test-proguard-rules.pro` (proposed), release-only `sentry-debug-meta.properties` (proposed) generator in `app/build.gradle.kts`, `upload-sentry-symbols` (proposed) job in `.github/workflows/play-internal.yml`, and `R8ProguardContractTest` (proposed).

### 3. Read prior attempts and live direction

- Issue `#9` comments (`2026-10-24`, `2026-11-11`, `2026-11-19`) and `dex-r8-compliance-report.md`:
  - `2026-10-24` probe discovered ONNX Runtime `libonnxruntime4j_jni.so` constructs `ai.onnxruntime.NodeInfo` (external) via JNI `GetMethodID` (external) (`"<init>"`), failing with `NoSuchMethodError` until `-keep class ai.onnxruntime.** { *; }` was added.
  - `2026-11-19` audit confirmed `geniex-android:0.4.0` AAR ships no `proguard.txt` (`libnpu_jni.so` reflects on `com.geniex.sdk.**`), and identified two blockers before enabling R8 on `main`: (1) Sentry `io.sentry.ProguardUuids` (external) mapping upload, and (2) physical/device runtime verification of minified JNI/AARs.
  - `2026-12-09` `@dex-r8` prototype (`7e3839f9`) verified R8 on `emulator-5556` with `.r8smoke` (`r8smoke` (proposed)) (all 6 first-party JNI libs + ORT + ML Kit + `Telemetry` + `PasteAccessibilityService` + Compose tabs clean), `app-release.aab` DEX `6,832,568 B` (`-80.76%`), `missing_rules.txt` absent, zero `-dontwarn`, and `292 suites / 2,443 tests` green. Found `ApkFlinger` OOM at `-Xmx2048m`, fixed by `-Xmx4096m`.
  - AGP `8.10.1` / R8 `8.10.24` vs `8.10.33+`: Play ignores `r8.json` from `< 8.10.33` when DEX `> 10 MB`, falling back to obfuscation heuristics (`dex-r8-compliance-report.md:26`), which our `6.83 MB < 10 MB` DEX avoids.

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

- **Build vs runtime boundary:** Injecting `assets/sentry-debug-meta.properties` (proposed) unconditionally into `src/main/assets/` would pollute debug/PR builds with fake UUIDs and dirty git status. Generating it into a release-only build output dir (`build/generated/sentry-debug-meta/release/`) and only when `-PsentryProguardUuid` (proposed) is non-blank keeps dev builds clean and deterministic.
- **Public repo secret boundary:** `TELEMETRY_POSTHOG_KEY` and `TELEMETRY_SENTRY_DSN` are public client identifiers (`vars.*`), whereas `SENTRY_AUTH_TOKEN` (external), `SENTRY_ORG` (external), `SENTRY_PROJECT` (external) belong strictly in GitHub `environment: play-internal` `secrets.*` inside `upload-sentry-symbols` (proposed), never in Gradle properties, `build.json`, or `assets/`.
- **Play publish vs Sentry upload failure isolation:** `upload-sentry-symbols` (proposed) runs bounded (`timeout-minutes: 15`, step timeouts `3`/`3`/`4` min, `needs: build`) before `publish` (`needs: [build, upload-sentry-symbols]`). When `SENTRY_AUTH_TOKEN`, `SENTRY_ORG`, or `SENTRY_PROJECT` is missing, `upload-sentry-symbols` sets `secrets_configured=false` and `publish` refuses to ship an unreadable R8 build; once secrets are configured (`secrets_configured=true`), a transient Sentry CDN/API outage emits `::error::` + a `$GITHUB_STEP_SUMMARY` recovery notice and exits `0` on `push` so Play publication proceeds and `Re-run failed jobs` cannot replay `publish`, while `workflow_dispatch` (external) with `source_run_id` (proposed) retries symbols from `published-play-bundle` (proposed) (`signed.aab`) and fails hard (`exit 1`) on errors. `finalize-sentry-release` (proposed) is a terminal leaf job (`needs: [build, publish]`) that fails hard (`exit 1`) so it can be retried independently without re-running `publish`.
- **Multi-process `SentryBootstrap` boundary:** All 5–7 app processes read the packaged APK's `assets/sentry-debug-meta.properties` (proposed) during `ModelBootstrapApplication.onCreate` -> `Telemetry.bootstrap` -> `SentryBootstrap.start`, so Java/Kotlin crashes in `:audio`, `:asr`, `:vad`, `:polish`, `:dictionary`, `:dictionaryEdit`, and `main` all tag the exact same ProGuard UUID.
- **`CpuFeatures$Companion` & Kotlin metadata boundary:** R8 aggressive optimization can merge or inline companion classes unless `com.envi.wispr.polish.CpuFeatures$Companion` is explicitly kept for `native <methods>;`, matching the exported JNI symbol `Java_com_envi_wispr_polish_CpuFeatures_00024Companion_nativeHwcaps`.

### 5. Prove the high-risk premises

- **Premise 1 (Custom C++/Rust native code has zero JNI reflection callbacks):** Inspected `native/dictionary-tokenizer/src/lib.rs`, `app/src/main/cpp/*.cpp`, `llama-android/src/main/cpp/s1_jni.cpp`, and `mnn-android/src/main/cpp/mnn_jni.cpp` (`dex-r8-compliance-report.md:74-75`) — zero `FindClass` (external) / `GetMethodID` / `GetFieldID` (external) calls exist.
- **Premise 2 (`SentrySchema` regexes require unrenamed `.kt`/`.java` filenames and `*Exception`/`*Error`/`Throwable` class names):** Verified in `SentrySchema.kt:60,211`; `sentry-android-core` consumer rule uses `-keep,allowshrinking,allowobfuscation class * extends java.lang.Throwable` which would mangle exception simple names unless overridden by `-keepnames class * extends java.lang.Throwable`.
- **Premise 3 (Resource shrinking preserves all `raw/` and `assets/` media/models):** Verified in `dex-r8-compliance-report.md:96-106`: all 28 `res/raw/` files (24 `.wav` chimes + 4 `.mp4` onboarding videos) and all 3 model assets (`nemo128.onnx`, `silero_vad.onnx`, `tflite_langid.tflite.jpg`) remain uncompressed (`STORED`) and non-stubbed (`>= 4,454` bytes each).
- **Premise 4 (`AssetsDebugMetaLoader` reads `io.sentry.ProguardUuids`):** Verified against `sentry-8.57.0.jar` (`DebugMetaPropertiesApplier.getProguardUuid` (external)) and `sentry-android-core-8.57.0.aar` (`AssetsDebugMetaLoader`, `dex-r8-compliance-report.md:145-148`).

---

## 3. Design

1. **R8 & Resource Shrinking (`app/build.gradle.kts`, `gradle.properties`):**
   - Add `buildTypes.getByName("release")` enabling `isMinifyEnabled = true`, `isShrinkResources = true`, and `proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")`.
   - Under `if (recoveryQualification)`, add `testProguardFiles("test-proguard-rules.pro")` to `buildTypes.getByName("release")` so release instrumentation tests compile without ErrorProne warnings leaking into production rules.
   - Increase `gradle.properties:1` `org.gradle.jvmargs` from `-Xmx2048m` to `-Xmx4096m` so `ApkFlinger` and R8 complete without `OutOfMemoryError`.
2. **Minimal ProGuard Rules (`app/proguard-rules.pro` (proposed), `app/test-proguard-rules.pro` (proposed)):**
   - `app/proguard-rules.pro`:
     - `-keep class ai.onnxruntime.** { *; }` (ONNX Runtime JNI reflection)
     - `-keep class com.geniex.sdk.** { *; }` (GenieX SDK JNI reflection)
     - Explicit `native <methods>;` keeps for all 6 first-party JNI holders (`com.envi.wispr.dictionary.DictionaryTokenizer`, `com.envi.wispr.polish.S1NativeLog`, `com.envi.wispr.polish.CpuFeatures$Companion`, `com.envi.wispr.polish.OpenClProbe`, `com.envi.wispr.llama.S1Native`, `com.envi.wispr.mnn.MnnNative`)
     - `-keepattributes SourceFile,LineNumberTable` (NO `-renamesourcefileattribute`) for `SentrySchema.FILE_NAME`
     - `-keepnames class * extends java.lang.Throwable` for `SentrySchema.THROWABLE_NAME`
     - Zero `-dontwarn` rules.
   - `app/test-proguard-rules.pro`: instrumentation-only `-dontwarn com.google.errorprone.annotations.CanIgnoreReturnValue` and `-dontwarn com.google.errorprone.annotations.MustBeClosed`.
3. **Deterministic Sentry ProGuard UUID Asset (`app/build.gradle.kts`, `scripts/release/build.sh`):**
   - In `app/build.gradle.kts`, read optional `-PsentryProguardUuid` (proposed) property (validated as lowercase/canonical UUID regex `^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$` when non-blank; throws at configuration/task time on malformed value).
   - Register a Gradle task (e.g., `generateReleaseSentryDebugMeta` (proposed)) wired via `androidComponents` (external) or `release` `assets.srcDir(...)` that writes `io.sentry.ProguardUuids=<uuid>\n` to `<buildDir>/generated/sentry-debug-meta/release/sentry-debug-meta.properties` ONLY when `-PsentryProguardUuid` is non-blank (empty directory otherwise so local builds without the flag ship no synthetic debug-meta file).
   - In `scripts/release/build.sh`: generate `SENTRY_PROGUARD_UUID` (proposed) (using `uuidgen | tr '[:upper:]' '[:lower:]'` or Python `uuid.uuid4()`), pass `-PsentryProguardUuid="$SENTRY_PROGUARD_UUID"` to `./gradlew`, export `SENTRY_PROGUARD_UUID` (and `TOTAL_DEX_BYTES` (proposed)) into the child `python3` receipt writer's environment (`build.sh:26-43`), assert `app/build/outputs/mapping/release/mapping.txt` exists and copy it to `dist/proguard-mapping.txt`, use the shared AAB ZIP reader (`read_aab_sentry_metadata` (proposed)) on `dist/unsigned.aab` to assert `BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map` exists and `base/assets/sentry-debug-meta.properties` inside `dist/unsigned.aab` contains `io.sentry.ProguardUuids=$SENTRY_PROGUARD_UUID` (reserving `assets/sentry-debug-meta.properties` strictly for APK readback!), sum uncompressed bytes across **every** `*.dex` entry in `dist/unsigned.aab` (failing closed if total uncompressed DEX `>= 10_000_000` bytes without Play-scored R8 coverage), and include `'sentry_proguard_uuid': os.environ['SENTRY_PROGUARD_UUID']` and `'uncompressed_dex_bytes': total_dex_bytes` (`uncompressed_dex_bytes` (proposed)) in `dist/build.json`.
4. **Pinned Checksummed CI Symbol Upload & Signed-Bundle Parity (`scripts/release/publish.py`, `.github/workflows/play-internal.yml`):**
   - In `scripts/release/publish.py` right after `sign(source, signed, material)` (`publish.py:252`): run the same `read_aab_sentry_metadata` (proposed) AAB reader on `dist/signed.aab` to verify `base/assets/sentry-debug-meta.properties` equals `io.sentry.ProguardUuids=${receipt['sentry_proguard_uuid']}` and verify `BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map` inside `dist/signed.aab` is byte-identical (`sha256`) to `dist/proguard-mapping.txt`. (Add Python unit-test fixtures in `scripts/release/test_receipt.py` covering `base/assets/sentry-debug-meta.properties` pass and `assets/` / UUID / `proguard.map` SHA mismatch fail.)
   - Add `upload-sentry-symbols` (proposed) job:
     - `needs: build` (`timeout-minutes: 5`), while `publish` uses `needs: [build, upload-sentry-symbols]` with `if: !cancelled() && needs.build.result == 'success' && ...`
     - Verify `unsigned.aab` UUID/mapping parity (`read_aab_sentry_metadata` (proposed)) and upload `dist/proguard-mapping.txt` (proposed) before Play publish; fail visibly with `::warning::` on missing secrets or upload error/timeout while letting `publish` proceed.
     - `if: github.repository == 'Envious-Labs-LLC/EnviousWispr-Android' && github.ref == 'refs/heads/internal-testing'`
     - `runs-on: ubuntu-24.04`, `timeout-minutes: 15`, `environment: play-internal`, `permissions: { contents: read }`
     - Downloads `unsigned-play-bundle` artifact to `dist/` and `published-play-bundle` (`dist/signed.aab`, `dist/published.json`).
     - Verifies `base/assets/sentry-debug-meta.properties` in `dist/signed.aab` matches `sentry_proguard_uuid` from `dist/published.json` and extracts `proguard.map` directly from `dist/signed.aab` (failing closed if it differs from `dist/proguard-mapping.txt`).
     - Downloads pinned `sentry-cli` `3.5.1` (`https://downloads.sentry-cdn.com/sentry-cli/3.5.1/sentry-cli-Linux-x86_64`) and verifies `sha256sum --check` against `50a1618336cdbb908e5559d6b941f3aa0ef5f341abeca08de40ed8c0070450b4`.
     - If `SENTRY_AUTH_TOKEN`, `SENTRY_ORG`, or `SENTRY_PROJECT` secret is missing, fails explicitly with an actionable message (so a misconfigured CI environment cannot silently skip symbol upload on Play internal builds).
     - Reads `sentry_proguard_uuid`, `version_name`, and `version_code` from `dist/published.json` / `dist/build.json`, verifies mapping is non-empty, runs:
       `sentry-cli upload-proguard --uuid "$SENTRY_PROGUARD_UUID" dist/proguard-mapping.txt`
       `sentry-cli releases new "$SENTRY_RELEASE"` (`SENTRY_RELEASE` (proposed))
       `sentry-cli releases set-commits "$SENTRY_RELEASE" --auto --ignore-missing || true`
       `sentry-cli releases finalize "$SENTRY_RELEASE"`

## 3b. MANDATORY for placement-affecting plans — ownership justification

*R8 config and `sentry-debug-meta.properties` (proposed) generation live in `app/build.gradle.kts` + `app/proguard-rules.pro` (proposed) + `scripts/release/build.sh`, and symbol upload lives in a dedicated `upload-sentry-symbols` (proposed) job in `.github/workflows/play-internal.yml`, because `app/` owns the single Android application bundle and `play-internal.yml` owns release secrets in `environment: play-internal`; the alternative was applying `io.sentry.android.gradle` (external), which adds third-party Gradle plugins and bytecode instrumentation to every build when only one property file and one CLI upload are required.*

---

## 4. MANDATORY — contract deltas

1. **Release build output (`app/build.gradle.kts`):** `release` APK/AAB is now R8-minified, optimized, obfuscated, and resource-shrunk; `mapping.txt` and bundle `proguard.map` + `r8.json` are guaranteed outputs. When `-PsentryProguardUuid` (proposed) is supplied, `assets/sentry-debug-meta.properties` (proposed) carries `io.sentry.ProguardUuids=<uuid>`.
2. **Release receipt & artifact (`scripts/release/build.sh`):** `dist/` now includes `dist/proguard-mapping.txt` (proposed) alongside `dist/unsigned.aab` and `dist/release-notes.json`; `dist/build.json` gains `sentry_proguard_uuid` (proposed) and `uncompressed_dex_bytes` (proposed) (summed across all `*.dex` entries in `dist/unsigned.aab`).
3. **CI workflow (`.github/workflows/play-internal.yml`):** Adds `upload-sentry-symbols` (proposed) before `publish` (`needs: build`, bounded 5-minute timeout; `publish` uses `needs: [build, upload-sentry-symbols]` and proceeds whenever `build` succeeded) using `SENTRY_AUTH_TOKEN`, `SENTRY_ORG`, `SENTRY_PROJECT` secrets from `environment: play-internal` and pinned `sentry-cli 3.5.1`.
4. **Gradle JVM memory (`gradle.properties`):** Build daemon heap increases from `-Xmx2048m` to `-Xmx4096m`.

---

## 5. MANDATORY — end-to-end state and lifecycle audit

- **Every first-party JNI class (6 enumerated):** `DictionaryTokenizer`, `S1NativeLog`, `CpuFeatures$Companion` (`S1RuntimeKind.kt:126`), `OpenClProbe` (`S1RuntimeKind.kt:158`), `S1Native` (`llama-android`), `MnnNative` (`mnn-android`). All 6 have explicit `native <methods>;` keep rules in `app/proguard-rules.pro` (proposed).
- **Every third-party native AAR (3 enumerated):** `onnxruntime-android:1.30.0` (kept via `-keep class ai.onnxruntime.** { *; }`), `geniex-android:0.4.0` (kept via `-keep class com.geniex.sdk.** { *; }`), `com.google.mlkit:language-id:17.0.6` (ships AAR consumer `proguard.txt`).
- **Every `SentrySchema` obfuscation invariant (2 enumerated):** `SentrySchema.fileName` (`SentrySchema.kt:226`) preserves R8's `"SourceFile"` placeholder while `-keepattributes SourceFile,LineNumberTable` without `-renamesourcefileattribute` retains real `.kt`/`.java` source filenames inside `proguard.map` for retracing; `SentrySchema.THROWABLE_NAME` (`SentrySchema.kt:60`) preserved via `-keepnames class * extends java.lang.Throwable`.
- **Every build variant & qualification mode (4 enumerated):** `debug` (unminified, unchanged), `debug` with `-PdictionaryQualification=true` (unminified, unchanged), `release` (R8 on, `sentry-debug-meta.properties` only when `-PsentryProguardUuid` set), `release` with `-PrecoveryQualification=true` (R8 on + `testProguardFiles("test-proguard-rules.pro")`).
- **Every uncompressed asset & raw resource (31 enumerated):** `nemo128.onnx`, `silero_vad.onnx`, `tflite_langid.tflite.jpg`, `THIRD_PARTY_NOTICES.txt`, `THIRD_PARTY_NOTICES_RUST.txt`, `cleanup/*`, 24 `chime_*_{start,stop}.wav`, 4 `onboarding_*.mp4` — preserved by resource shrinker and `noCompress += "onnx"`.
- **Every CI job in `play-internal.yml` (4 enumerated):** `build` (generates UUID, runs `build.sh`, uploads `dist/`), `upload-sentry-symbols` (proposed, `needs: build`, uploads `dist/proguard-mapping.txt` before Play release and supports symbol-only `workflow_dispatch` (external) retry), `publish` (`needs: [build, upload-sentry-symbols]`, runs on `push` whenever `build` succeeds, re-verifies `signed.aab` parity, publishes to Play internal), `finalize-sentry-release` (proposed, `needs: [build, publish]`, creates and finalizes the Sentry release only after confirmed Play publication).
- **Concurrent / stale UUID runs:** Each `build.sh` invocation mints a fresh UUID passed to Gradle and written to `dist/build.json` from the same run, so `unsigned-play-bundle` cannot pair a stale UUID with a newer `mapping.txt`.

---

## 6. MANDATORY — downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| R8 `isMinifyEnabled = true` on `release` | `TdtModel`, `SileroVadSession`, `S1GenieXRuntime`, `S1PortableRuntime`, `EgOneMnnRuntime`, `DictionaryTokenizer` | Unminified classes/methods | Kept by `app/proguard-rules.pro` (proposed); zero `NoSuchMethodError`/`UnsatisfiedLinkError` | Yes (`app/proguard-rules.pro`) | `R8ProguardContractTest` (proposed) + `.r8smoke` emulator run |
| `isShrinkResources = true` on `release` | `RecordingSoundOutput`, `OnboardingWelcomeStory`, `ModelBootstrapApplication` | All resources retained unshrunk | All 28 `res/raw/` + model assets remain reachable & uncompressed | No | `BundleConfig.pb` / `resources.txt` check in bundle build |
| `-keepnames class * extends java.lang.Throwable` + `SourceFile` | `SentryBootstrap`, `SentrySchema` | Unobfuscated class/file names | Retained `Throwable` names pass `THROWABLE_NAME`; `"SourceFile"` passes `fileName` unredacted and retraces to `.kt`/`.java` via `proguard.map` | Yes (`app/proguard-rules.pro`, `SentrySchema.kt`) | `R8ProguardContractTest` (proposed) + `retrace` (external) check |
| `assets/sentry-debug-meta.properties` (proposed) | `SentryAndroid.init` (`AssetsDebugMetaLoader` (external)) | Absent; events have no ProGuard `debugMeta` UUID | Release builds with `-PsentryProguardUuid` (proposed) attach matching UUID; debug builds unchanged | Yes (`app/build.gradle.kts`, `scripts/release/build.sh`) | `R8ProguardContractTest` (proposed) + `build.sh` inspection |
| `dist/build.json` + `dist/proguard-mapping.txt` | `scripts/release/publish.py`, `upload-sentry-symbols` (proposed) | `publish.py` reads `unsigned.aab` & `build.json` | `upload-sentry-symbols` verifies `unsigned.aab` and uploads mapping before Play publish; `publish.py` re-verifies `signed.aab` UUID & `proguard.map` byte parity | Yes (`scripts/release/build.sh`, `publish.py`, `.github/workflows/play-internal.yml`) | `play-internal` CI workflow run |
| `testProguardFiles` under `recoveryQualification` | `:app:assembleReleaseAndroidTest`, recovery instrumentation on minified APK | Unminified test APK | Compiles cleanly with `app/test-proguard-rules.pro` (proposed) and executes against minified release target | Yes (`app/build.gradle.kts`, `app/test-proguard-rules.pro`) | `am instrument` recovery qualification run on minified target |

---

## 7. MANDATORY — failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| Missing ProGuard rule drops JNI class/constructor | `app/proguard-rules.pro` | `:asr` (`TdtModel`), `:polish` (`S1PortableRuntime`), `:dictionary` (`DictionaryTokenizer`) | Engine fails to load; heart ASR fails or polish falls back to deterministic cleanup | None | Add missing keep rule and rebuild |
| `-dontwarn` hides missing runtime class or missing rules emitted (`missing_rules.txt`) | R8 build step | `:app:bundleRelease` | Potential `NoClassDefFoundError` (external) at runtime if reachable | None | Fail build on `missing_rules.txt` check; fix rule without `-dontwarn` |
| Malformed or missing `-PsentryProguardUuid` on Play build | `scripts/release/build.sh` / `app/build.gradle.kts` | CI `build` job | No user effect; CI build fails closed before upload | None | Re-run CI job |
| `sentry-cli` sha256 mismatch or Sentry API 5xx in `upload-sentry-symbols` | `.github/workflows/play-internal.yml` | CI `upload-sentry-symbols` job | On `push`, `upload-sentry-symbols` emits `::error::` + `$GITHUB_STEP_SUMMARY` and exits `0` so `publish` runs and `Re-run failed jobs` cannot replay `publish`; on `workflow_dispatch` (external) retry it exits `1` | Play internal track updated; Sentry mapping missing | Dispatch `play-internal.yml` on `internal-testing` with `source_run_id` (proposed) within 14-day artifact retention (symbol-only retry from `published-play-bundle` (proposed), skipping `build` and `publish`) |
| `ApkFlinger` OOM during release packaging | `gradle.properties` (`-Xmx2048m`) | `:app:bundleRelease` / `assembleRelease` (external) | Build fails in CI/local | None | Fixed by `-Xmx4096m` |

---

## 8. MANDATORY — caller-visible signals audit

- `app/build/outputs/mapping/release/missing_rules.txt` (external): presence indicates unresolved R8 references; must remain absent.
- `BUNDLE-METADATA/com.android.tools/r8.json` (external): presence + `stats` (`noShrinkingPercentage` (external), `noOptimizationPercentage` (external), `noObfuscationPercentage` (external)) prove R8 ran with optimization/obfuscation/shrinking enabled.
- `assets/sentry-debug-meta.properties` (proposed): presence in release APK/AAB signals Sentry ProGuard UUID attachment; absence on local debug/PR builds preserves clean dev builds.
- `dist/build.json` (`sentry_proguard_uuid` (proposed)): carries the exact UUID passed to Gradle so `upload-sentry-symbols` binds the mapping to the exact AAB/APK build.

---

## 9. MANDATORY — fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Sentry mapping upload unavailable (`upload-sentry-symbols` fails) | Original `dist/proguard-mapping.txt` + `sentry_proguard_uuid` (or `BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map` (external) inside Play-signed AAB) | Retained `unsigned-play-bundle` artifact / Play Console Bundle Explorer | Same exact R8 run output packaged for the shipped build (rebuilding changes UUID/mapping and will not match shipped events) | `proguard.map` / `proguard-mapping.txt` matches shipped `sentry-debug-meta.properties` UUID | Manual `sentry-cli upload-proguard --uuid <original-uuid>` using retained mapping | Play Console ReTrace & Sentry manual upload |
| `sentry_proguard_uuid` missing on local manual build | Absent `assets/sentry-debug-meta.properties` | `app/build.gradle.kts` property check | Local builds have no CI upload target | Property unset/blank -> file omitted | Fail closed if property is set but invalid UUID format | `SentryBootstrap.start` |

---

## 10. File-by-file changes

- **`gradle.properties:1`**: change `org.gradle.jvmargs=-Xmx2048m -Dfile.encoding=UTF-8` to `org.gradle.jvmargs=-Xmx4096m -Dfile.encoding=UTF-8`.
- **`app/build.gradle.kts`**:
  - Add `buildTypes.getByName("release")` with `isMinifyEnabled = true`, `isShrinkResources = true`, `proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")`.
  - Add `testProguardFiles("test-proguard-rules.pro")` under `if (recoveryQualification)`.
  - Add release-only `sentry-debug-meta.properties` (proposed) generator gated on `-PsentryProguardUuid` (proposed) with strict UUID format validation.
- **`app/proguard-rules.pro` (proposed)**: minimal JNI (`ai.onnxruntime.**`, `com.geniex.sdk.**`, 6 first-party `native <methods>;` classes) + `SentrySchema` (`SourceFile` (external) `,LineNumberTable`, `-keepnames class * extends java.lang.Throwable`) rules; zero `-dontwarn`.
- **`app/test-proguard-rules.pro` (proposed)**: instrumentation-only `-dontwarn` for `com.google.errorprone.annotations.CanIgnoreReturnValue` (external) and `MustBeClosed` (external).
- **`scripts/release/build.sh`**: mint lowercase `SENTRY_PROGUARD_UUID`, pass `-PsentryProguardUuid="$SENTRY_PROGUARD_UUID"` to `./gradlew`, export `SENTRY_PROGUARD_UUID` into the child `python3` receipt writer environment (`build.sh:26-43`), export `app/build/outputs/mapping/release/mapping.txt` to `dist/proguard-mapping.txt` (proposed), verify `BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map` and `base/assets/sentry-debug-meta.properties` UUID inside `dist/unsigned.aab` via shared `read_aab_sentry_metadata` (proposed) (reserving `assets/sentry-debug-meta.properties` for APK readback), sum all `*.dex` uncompressed bytes (`< 10_000_000` guard), and record `sentry_proguard_uuid` (proposed) and `uncompressed_dex_bytes` in `dist/build.json`.
- **`scripts/release/publish.py`** & **`scripts/release/test_receipt.py`**: run `read_aab_sentry_metadata` on `dist/signed.aab` verifying matching `base/assets/sentry-debug-meta.properties` UUID and byte-identical `BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map` relative to `dist/proguard-mapping.txt` (`publish.py:252`), and add fixture tests proving pass on valid AAB ZIP entries and fail-closed rejection on wrong ZIP entry path (`assets/`), UUID mismatch, or `proguard.map` SHA mismatch.
- **`.github/workflows/play-internal.yml`**: add `upload-sentry-symbols` (proposed) job (`needs: build`, `timeout-minutes: 5`, `environment: play-internal`, `sentry-cli 3.5.1` verified with `sha256: 50a1618336cdbb908e5559d6b941f3aa0ef5f341abeca08de40ed8c0070450b4`) verifying `dist/unsigned.aab` UUID/mapping parity and uploading `proguard.map` before `publish` (`needs: [build, upload-sentry-symbols]`, `if: !cancelled() && needs.build.result == 'success'`).
- **`app/src/test/java/com/envi/wispr/telemetry/R8ProguardContractTest.kt` (proposed)**: Drift Guard verifying `app/proguard-rules.pro`, `app/build.gradle.kts`, and `SentrySchema` alignment.

---

## 11. Testing

1. **Class of every new test:** `R8ProguardContractTest` (proposed) is a **Drift Guard** ("when this fails, a release build could strip JNI constructors, drop Sentry filenames/exception names, or omit resource/minification config"); release `.r8smoke` emulator UAT is **Product Outcome** ("when this fails, the user sees a dictation crash or missing text in a minified build").
2. **What revert would turn it red?** Removing any of the 6 first-party JNI class keeps, `ai.onnxruntime.**`, `com.geniex.sdk.**`, `-keepnames class * extends java.lang.Throwable`, `-keepattributes SourceFile,LineNumberTable`, or adding `-renamesourcefileattribute` / `-dontwarn` to `app/proguard-rules.pro`, or setting `isMinifyEnabled = false` in `app/build.gradle.kts`, immediately turns `R8ProguardContractTest` (proposed) red.
3. **What is deliberately NOT tested, and why?** Live Sentry server deobfuscation via `upload-sentry-symbols` cannot be asserted in a local unit test because `SENTRY_AUTH_TOKEN` is a CI-only GitHub `environment: play-internal` secret; it is verified on the first `internal-testing` workflow run.

### 11.1 Hardware UAT spec

- **Subsystem:** heart path (whole-app minified release binary).
- **Recipe:** (1) Build a temporary isolated debug-signed R8 release APK (`applicationIdSuffix = ".r8smoke"`, `isMinifyEnabled = true`, `isShrinkResources = true`, `-PsentryProguardUuid=<test-uuid>`) and `-PrecoveryQualification=true` release + `releaseAndroidTest` APKs, and install on `emulator-5556` (leaving `com.envi.wispr` untouched); run cold launch, multi-process `:audio`/`:asr`/`:polish`/`:vad` take, JNI checks (`DictionaryTokenizer`, `S1NativeLog`, `CpuFeatures$Companion`, `OpenClProbe`, `S1Native`, `MnnNative`, `OrtSession`, `MlKitLanguageDetector`), `PasteAccessibilityService` binding, full speech-to-editor insertion + History save, `am instrument` for `recoveryQualification` against the minified target, and verify live stack-frame extraction + `retrace` (external) against `app/build/outputs/mapping/release/mapping.txt` alongside `assets/sentry-debug-meta.properties` `<test-uuid>` presence in the minified APK. (2) After Play internal publish, install the Play-signed internal build on GenieX-capable hardware (S26 Ultra, `S1RuntimeKind.GENIEX`), extract `assets/sentry-debug-meta.properties` from the Play-delivered base APK (`pm path com.envi.wispr`) to verify exact UUID parity with `dist/build.json`, verify the `upload-sentry-symbols` (proposed) workflow uploaded `proguard.map` under that exact `sentry_proguard_uuid` (and finalized `com.envi.wispr@versionName+versionCode`), confirm `Telemetry` initializes (`sentry=true`), and run a `LocalS1` dictation confirming actual GenieX NPU/GPU polish execution.
- **Expected observation:** Zero `NoSuchMethodError`, `ClassNotFoundException`, or `UnsatisfiedLinkError`; `recoveryQualification` instrumentation passes against the minified release APK; `retrace` (external) restores real Kotlin class/method/file names from minified frames via `mapping.txt`; `base/assets/sentry-debug-meta.properties` in `dist/signed.aab`, `assets/sentry-debug-meta.properties` in the Play-delivered base APK, and Sentry's uploaded ProGuard mapping all share `dist/build.json`'s `sentry_proguard_uuid`; `Telemetry` initializes with `sentry=true`; real speech takes commit exact polished text on both portable CPU and GenieX (`S1GenieXRuntime`); AAB total uncompressed bytes across all `*.dex` entries `< 10 MB` with `proguard.map` present (and Play Console clears the DEX alert on the next evaluated bundle).
- **Phone state to restore afterwards:** Restore `enabled_accessibility_services` to `com.envi.wispr/com.envi.wispr.paste.PasteAccessibilityService`, uninstall `com.envi.wispr.r8smoke`, and revert any temporary `.r8smoke` Gradle edit before commit.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `R8ProguardContractTest` (proposed) | Drift Guard | `app/build.gradle.kts` enables R8 release shrinking/minification + UUID asset task; `app/proguard-rules.pro` keeps all 6 JNI classes, ORT, GenieX, `SourceFile`, `Throwable` names, zero `-dontwarn`, no `-renamesourcefileattribute`; multi-DEX bundle size helper fails when summed `*.dex` bytes `>= 10 MB` | Remove any keep rule, add `-dontwarn`, disable `isMinifyEnabled`, or check only `classes.dex` |
| `:app:testReleaseUnitTest :app:lintVitalRelease :app:bundleRelease` (`scripts/release/build.sh` with dummy telemetry keys) | Product Outcome + Build Gate | Release unit tests (`2,443+`), `NewApi` (external) lint, R8 bundle (`DEX < 10 MB`), `dist/proguard-mapping.txt`, `dist/build.json` (`sentry_proguard_uuid`), `publish.py` bundle checks | Break `release` ProGuard config or `build.sh` receipt |
| `:app:assembleRelease` (external) `:app:assembleReleaseAndroidTest -PrecoveryQualification=true` + `am instrument` run | Harness Contract + Product Outcome | `recoveryQualification` release instrumentation APKs build with `test-proguard-rules.pro` and execute cleanly against minified release target (`architecture-rules.md:49-55`) | Remove `testProguardFiles` or strip a recovery entrypoint |

---

## 12. Blast radius & rollback

- **Modules touched:** `app` (`build.gradle.kts`, `proguard-rules.pro`, `test-proguard-rules.pro`, `SentrySchema.kt`, `DebugLogger.kt`, `DebugLoggerRenderTest.kt`, `R8ProguardContractTest.kt`), root `gradle.properties`, `scripts/release/build.sh`, `scripts/release/publish.py`, `scripts/release/test_receipt.py`, `scripts/ci/check.sh`, `.github/workflows/play-internal.yml`.
- **Modules NOT touched:** `:llama-android`, `:mnn-android`, `native/dictionary-tokenizer`, `accelerator-benchmark`.
- **Exact revert steps:** `git revert` the PR commit in full (turning off `isMinifyEnabled` alone is insufficient because `scripts/release/build.sh` and `scripts/release/publish.py` require R8 `proguard.map` parity and `< 10 MB` DEX); no database schema, preference key, or AIDL signature changes exist to migrate backward.

---

## 13. Ship criteria specific to THIS change

- [ ] `app-release.aab` built via `scripts/release/build.sh` has summed uncompressed DEX across all `*.dex` entries `< 10 MB`, `r8.json` local shrinking/optimization/obfuscation `>= 25%`, embedded `proguard.map`, verified `base/assets/sentry-debug-meta.properties` (and `assets/sentry-debug-meta.properties` on Play-delivered APKs), `dist/proguard-mapping.txt`, and `dist/build.json` (`sentry_proguard_uuid`, `uncompressed_dex_bytes`), with zero `missing_rules.txt` and zero `-dontwarn` in `app/proguard-rules.pro`.
- [ ] Isolated R8 release APK and `recoveryQualification` `releaseAndroidTest` on `emulator-5556` pass cold launch, JNI, `PasteAccessibilityService`, recovery instrumentation, and full dictation; `internal-testing` workflow completes `build`, `publish` (`signed.aab` UUID & `proguard.map` parity), and `upload-sentry-symbols`; Play-signed internal build on S26 Ultra confirms `assets/sentry-debug-meta.properties` UUID parity on the delivered base APK, `S1GenieXRuntime` polish execution, Sentry retracing an originally obfuscated class and method for a controlled probe event, and Play Console DEX warning clearance.

---

## 14. Open questions

1. Confirm GitHub `environment: play-internal` has `SENTRY_AUTH_TOKEN`, `SENTRY_ORG` (`envious-labs-llc`), and `SENTRY_PROJECT` (`4512117176795136`, the numeric project ID matching `TELEMETRY_SENTRY_DSN` so an `org:ci`-scoped token can verify the project before its first release; `enviouswispr-android` also works once a release exists or if `SENTRY_AUTH_TOKEN` grants `project:read`) secrets configured before pushing to `internal-testing` (a definitive project/credential mismatch blocks `publish` cleanly, while a transient Sentry outage warns and leaves `publish` green).

---

## 15. Related

- Issue `#9`, `verified-compliance-synthesis.md`, `dex-r8-compliance-report.md`, `console-and-policy-audit.md`
- `EnviousWispr/.github/workflows/release.yml` (`upload-sentry-dsyms` pinned `sentry-cli 3.5.1` pattern)
- `app/src/main/java/com/envi/wispr/telemetry/SentrySchema.kt`, `SentryBootstrap.kt`, `TelemetryConfig.kt`
