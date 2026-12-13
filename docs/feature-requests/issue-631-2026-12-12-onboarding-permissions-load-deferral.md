# Issue #631 — Defer Onboarding Permissions Demo-Icon IPC and Engine Warm-Up Until Permissions Are Ready — 2026-12-12

GitHub issue: `#631`. Tier: SMALL. Status: APPROVED.

Consolidation: none (narrows two existing `OnboardingScreen` lifecycle predicates and lowers `OnboardingViewModel.DEMO_ICON_LIMIT` from `120` to `29` without introducing a new coordinator or merging domains).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code
`mixed_pr: true`
- `Code` (`app/src/main/java/com/envi/wispr/ui/OnboardingPolicy.kt`, `app/src/main/java/com/envi/wispr/ui/OnboardingScreen.kt`, `app/src/main/java/com/envi/wispr/ui/OnboardingViewModel.kt`, `app/src/main/java/com/envi/wispr/ui/EngineWarmUp.kt`, plus unit and instrumented tests): `tests`, `codex-review`, `visibility`, `hardware-uat`.
- `Docs/dev-tooling` (`docs/feature-requests/issue-631-2026-12-12-onboarding-permissions-load-deferral.md`): `cited-symbols`.

**PAR rows closed:** `none`. `PAR-001`, `PAR-002`, `PAR-003`, and `PAR-005` are already shipped; this change defers pre-grant background work on `OnboardingStage.PERMISSIONS` and trims demo launcher-icon decoding from `120` to `29` icons without altering setup stages, copy, or dictation pipeline semantics.

**Hardware UAT:** Y. Limb surface only (onboarding setup UI; dictation trigger, capture, ASR, text finalization, and insertion pipeline are untouched). Per `device-testing.md` RULE: the-emulator-cannot-answer-the-questions-that-matter ("Emulator FIRST for screen-only work"), planned validation runs on the attached isolated Android emulator (`emulator-5556`) while holding the exclusive `/tmp/wispr-emulator-5556.lock` mutex through APK install, `am instrument` (`OnboardingBitmapHygieneDeviceTest` and `OnboardingLayoutDeviceTest`), and cleanup (confirming zero new demo-icon load requests while composed on unready `PERMISSIONS` or during cold-start `PERMITTED_NOT_RUNNING` restore on a fresh owner, single icon prefetch capped at `29` icons with exact `ImageBitmap` reuse across `PERMISSIONS` to `DEMO` once permissions are ready, synchronous icon release on `ON_STOP`, and icon cleanup on permission loss, while exhaustive `DeviceTier` / stage warm-up policy matrices, `DEMO_ICON_LIMIT == 29`, and `EngineBindings` bind/unbind wiring are verified on the JVM). The founder's personal S26 is not used.

## Preface — User Rubric

1. **Who is this user in this moment?** **Meera Patel**, a time-pressed parent setting up EnviousWispr one-handed on her 8 GB mid-range Android phone while her phone is warm from finishing the 1.1 GB model downloads. Thirty seconds ago she watched the speech and AI polish models finish downloading; thirty seconds from now she wants to tap Grant on Microphone and Accessibility, return from Android Settings without the app freezing or getting killed for low memory, see her phone's app icons in the quick walkthrough, and have her first practice dictation start without a long cold-load stall.
2. **Why would they want this?** "Right after the models finish downloading, let me turn on the two permissions without my phone freezing up, and have dictation ready when I reach the practice box."
3. **How would they invoke it?** Never manually; it fires automatically when setup enters `OnboardingStage.PERMISSIONS`, once both required permissions are granted, and when setup advances through `OnboardingStage.DEMO` into `OnboardingStage.PRACTICE`.
4. **What app are they in?** `SettingsActivity` (`OnboardingScreen`), transitioning through the Android runtime permission controller dialog and `AccessibilityGuideActivity` into Android System Settings, then later dictating into WhatsApp, Google Messages, and Gmail.
5. **What is their natural input?**
   - "Um, tell Grandma, uh, I'll call her on Sunday."
   - "And, um, let her know I miss her."
   - "Hey, running five minutes late for school pickup, wait by the front gate."
   - "Can you pick up milk, bananas, and children's Tylenol on your way home?"
   - "Sorry I missed your call, bedtime took forever tonight."
6. **What does success feel like?** The Permissions screen appears immediately after model downloads finish, tapping Grant responds without lag or an "EnviousWispr isn't responding" dialog, the app-icon wall shows her real apps cleanly with a ~76% lower maximum `loadIcon()` attempt and decoded-icon ceiling (`29` vs `120`), and her first practice dictation is already warmed up when she reaches the practice screen.
7. **What does wrong-not-broken look like?** Setup avoids pre-grant work on `PERMISSIONS`, but either forgets to prefetch icons once permissions are granted or delays speech warm-up until `PRACTICE` on `DeviceTier.MID` phones so the user's very first practice tap stalls waiting for cold model initialization.
8. **What would a power user hack around this to get?** Force-closing other background apps before opening EnviousWispr setup, or tapping "Set up later" and granting permissions manually from Android App Info before returning to setup.
9. **What level of control would they want?** Zero new settings. Resource timing and icon-wall cap (`29` real icons) during guided setup are automatic lifecycle hygiene; after setup, model residency remains governed by the user's existing "Unload model after" choice (`SpeechModelUnload`).

### Cross-persona check

- **Meera Patel** and **Frank Chen** (6 to 8 GB phones, often mid-tier SoCs): avoid starting new onboarding `PackageManager` icon loads and `:asr` / `:polish` warm-up requests while `OnboardingStage.PERMISSIONS` is unready, decode at most `29` launcher icons (~4.3 MB at 3x density instead of `120` icons / ~17.7 MB) once permissions are ready, and still get speech pre-warming across `PERMISSIONS` (ready) and `DEMO` so the first practice take feels responsive (`#621` already skips warming local S1-mini alongside `:asr`; field ANR impact remains `NOT VERIFIED` until production telemetry).
- **Priya Ramachandran**, **Diana Foster**, and **Aaron Wu** (`DeviceTier.STANDARD` phones): avoid pre-grant onboarding icon/warm-up churn that `ON_STOP` would discard during the Android Settings trip, and once both required permissions are live on `PERMISSIONS` (before tapping "See how it works"), start both 29-icon prefetch and `EngineWarmUp` ahead of `DEMO` and `PRACTICE`.
- **Marcus Weber** and **Dr. Elena Vasquez**: no change to privacy boundaries, permissions requested, or dictation output; reduced background IPC and APK-icon reads before explicit permission grant align with calm, predictable device behavior.
- **Design tension resolved in §3 (founder Gate 2 decision 2026-12-13):** Deferring `EngineWarmUp` until `PRACTICE` on `DeviceTier.MID` phones would penalize first-take responsiveness right when a new user tests dictation for the first time, whereas `#621` already prevents loading local S1-mini alongside `:asr` by default. Founder chose Option 1 (`DEMO_ICON_LIMIT = 29` prime icon cap, lowering the maximum `loadIcon()` attempt and decoded-icon ceiling by ~76% while staggering 29 distinct entries diagonally in a 7-column grid layout without vertical column alignment) paired with pre-warming speech on **all** non-blocked tiers (`MID` and `STANDARD`) once `setupPermissionsReady(autoPaste)` turns `true`.

---

## 0. TL;DR

Production Sentry ANR `#7896674825` (`com.envi.wispr@0.4.1+368`, Infinix X6880, 8 GB RAM, Android 15, 44.7 C, ~1.3 GB free RAM, followed 8 minutes later by a `low_memory` process exit) occurred right after model downloads completed and onboarding auto-advanced from `OnboardingStage.DOWNLOADS` to `OnboardingStage.PERMISSIONS`. At the ANR snapshot, `main` was in `BinderProxy.transact` (external) inside `IAccessibilityManager.getEnabledAccessibilityServiceList` (external) during `AndroidComposeView` (external) attachment while `DefaultDispatcher` (external) worker 1 was concurrently in `IPackageManager.queryIntentActivities` (external) from `OnboardingViewModel.loadLauncherIcons`; in current code, `OnboardingScreen` on `OnboardingStage.PERMISSIONS` unconditionally starts both `OnboardingViewModel.loadDemoIcons()` (up to `120` external APK icon opens and bitmap allocations) and `OnboardingViewModel.warmEngines()` (requesting `:asr` and `:polish` binds) even when `readiness.setupPermissionsReady(autoPaste)` is `false` and the user must still leave `SettingsActivity` for `AccessibilityGuideActivity` and Android Settings (triggering `ON_STOP`, which discards icons and unbinds warm-up). Causal attribution of the field Binder stall and concurrent `:asr` state in that trace are `NOT VERIFIED`. This SMALL plan introduces two exhaustive pure policy helpers in `OnboardingPolicy.kt` — `shouldLoadOnboardingDemoIcons` (proposed) and `shouldWarmOnboardingEngines` (proposed) — wired into `OnboardingScreen.kt` so composed unready `PERMISSIONS` issues zero new onboarding icon or warm-up requests, pre-warms engines across `PERMISSIONS` (ready), `DEMO`, and `PRACTICE` on all non-blocked tiers (`DeviceTier.MID` and `DeviceTier.STANDARD`), and lowers `OnboardingViewModel.DEMO_ICON_LIMIT` from `120` to `29`.

## 1. Problem

1. **Production ANR and low-memory exit report (`#631`, Sentry `7896674825`):**
   - Reported on `com.envi.wispr@0.4.1+368` (Infinix X6880, 8 GB RAM, Android 15, battery 44.7 C, ~1.3 GB free RAM) via `ApplicationNotResponding` (`AppExitInfo` (external)) immediately after both onboarding models finished downloading and `OnboardingScreen` advanced to `OnboardingStage.PERMISSIONS` (`18:31:05Z`), followed 8 minutes later by a `low_memory` process exit.
   - At the ANR timestamp, `main` held zero app locks and was blocked in `BinderProxy.transact` inside `IAccessibilityManager.getEnabledAccessibilityServiceList` during initial `AndroidComposeView` window attachment, while `DefaultDispatcher` worker thread 1 was concurrently inside `BinderProxy.transact` in `IPackageManager.queryIntentActivities` from `OnboardingViewModel.loadLauncherIcons` (`OnboardingViewModel.kt:191`). Whether `EngineWarmUp` had already spawned `:asr` at that exact millisecond and the causal share of each job in the system-server Binder delay are `NOT VERIFIED` from the summary report.
2. **Unconditional pre-permission work on `OnboardingStage.PERMISSIONS` (`OnboardingScreen.kt:87`, `OnboardingScreen.kt:102`):**
   - `OnboardingScreen.kt:87` computes `val warming = stage == OnboardingStage.PERMISSIONS || stage == OnboardingStage.DEMO || stage == OnboardingStage.PRACTICE` and calls `model.warmEngines()` (`OnboardingScreen.kt:89`), which calls `EngineWarmUp.start()` (`EngineWarmUp.kt:84`), binding `AsrService` in `:asr` (`app/src/main/java/com/envi/wispr/asr/AsrService.kt:527` `onCreate` -> `owner.load` -> `ParakeetEngine.open`, ~600 MB RAM) and `PolishService` in `:polish`.
   - `OnboardingScreen.kt:102` computes `val needsDemoIcons = stage == OnboardingStage.PERMISSIONS || (stage == OnboardingStage.DEMO && demoShowsApps)` and calls `model.loadDemoIcons()` (`OnboardingScreen.kt:105`), querying `PackageManager` and rasterizing up to `DEMO_ICON_LIMIT = 120` launcher icons (`OnboardingViewModel.kt:191`, `OnboardingViewModel.kt:312`).
   - Whenever a user arrives on `OnboardingStage.PERMISSIONS` with `readiness.setupPermissionsReady(autoPaste) == false` (including first entry after `DOWNLOADS` AND the cold-start `AutoPasteAvailability.PERMITTED_NOT_RUNNING` connect window when restoring `DEMO` or `PRACTICE`, `OnboardingPolicy.kt:345`), the "See how it works" button is disabled (`OnboardingScreen.kt:230`) and granting Accessibility launches `AccessibilityGuideActivity` (`SettingsActivity.kt:190`) -> Android System Settings. That transition stops `SettingsActivity`, firing `onStopOrDispose` (`OnboardingScreen.kt:90`, `OnboardingScreen.kt:107`) to call `coolEngines()` and `clearDemoIcons()`, throwing away all pre-grant IPC and model loading.
3. **Oversized launcher-icon batch (`DEMO_ICON_LIMIT = 120`, `OnboardingViewModel.kt:312`):**
   - `AppsScene` (`OnboardingDemo.kt:390`) draws a scrolling 4-second grid of `56 dp` tiles with `10 dp` gaps (~7 columns × 13 rows on a standard portrait phone, covered in the center by `"ANY TEXT BOX"` and faded at top/bottom edges) and already tiles seamlessly via `icons[index % icons.size]` (`OnboardingDemo.kt:417`). Opening and rasterizing up to `120` third-party APK adaptive-icon resources (~17.7 MB at 3x / ~31.5 MB at 4x density) does ~4x more cross-APK I/O and bitmap allocation than needed to show a varied wall of the user's own apps.

## 2. Goals & non-goals

### 2.1 Goals

- **G1.** Compute `val permissionsReady = readiness.setupPermissionsReady(autoPaste)` (`permissionsReady` (proposed)) once per `OnboardingScreen` composition and gate `PERMISSIONS`-stage demo-icon loading so zero new onboarding demo-icon load requests are issued after Compose observes unready `OnboardingStage.PERMISSIONS` (`permissionsReady == false`).
- **G2.** Lower `OnboardingViewModel.DEMO_ICON_LIMIT` from `120` to `29` (prime, so 29 distinct entries in a 7-column grid layout stagger diagonally without vertical column alignment while lowering the maximum `loadIcon()` attempt and decoded-icon ceiling by ~76%; actual APK I/O and decode savings on a given user's app set are `NOT VERIFIED`) and preserve demo-icon prefetch on `OnboardingStage.PERMISSIONS` once `permissionsReady == true`, reusing the exact preloaded `ImageBitmap` instances across `PERMISSIONS -> DEMO` (`DemoScene.APPS`) without re-querying or re-decoding, and releasing them when leaving `DemoScene.APPS`, on `ON_STOP`, or on disposal.
- **G3.** Gate `EngineWarmUp` (`warming`) so zero new onboarding engine warm-up requests are issued after Compose observes unready `OnboardingStage.PERMISSIONS` (`permissionsReady == false`), `shouldWarmOnboardingEngines` returns `true` across `PERMISSIONS` (ready), `DEMO`, and `PRACTICE` on both `DeviceTier.MID` and `DeviceTier.STANDARD`, and always returns `false` on `DeviceTier.BLOCKED`.
- **G4.** Verify the full `OnboardingStage × permissionsReady × DeviceTier` / `demoShowsApps` policy matrices, `DEMO_ICON_LIMIT == 29`, and comment-stripped `EngineBindings` bind/unbind drift guards on the JVM (`OnboardingPolicyTest`, `OnboardingWiringTest`, `OnboardingBitmapHygieneTest`, `WarmUpOffMainTest`), and verify observable demo-icon deferral, 29-icon truncation cap, post-grant `PERMISSIONS -> DEMO` `ImageBitmap` reuse, fresh-owner cold-start `PRACTICE` restore deferral, and `ON_STOP` / permission-loss cleanup in Compose instrumentation (`OnboardingBitmapHygieneDeviceTest`, `OnboardingLayoutDeviceTest`) on `emulator-5556` using the real `DeviceTier.current`.

### 2.2 Non-goals

- Changing `AIDL` interfaces, `AsrService`, `PolishService`, `EngineBindings`, or `#621`'s `keepsModelsLoaded` polish warm-up skip in `EngineWarmUp.kt:68`.
- Changing `DeviceTier.classify` CPU classification rules or adding a total-RAM threshold to `DeviceTier` (`DeviceTier.kt:39`).
- Changing `OnboardingStage` navigation rules (`onboardingStage`, `BackHandler`), `OnboardingWelcomeStory`, `OnboardingDemo` rendering math, or any user-facing onboarding copy.

## 2.5 Grounding brief — MANDATORY before §3

### 1. Trace producer → owner → consumer, end to end

Discovery commands used to trace every hop below:
```text
$ /usr/bin/grep -rn "collectModelRefresh\|refreshReadiness\|OnboardingScreen(" app/src/main/java/com/envi/wispr/ui/
$ /usr/bin/grep -rn "onboardingStage\|setupPermissionsReady" app/src/main/java/com/envi/wispr/ui/
$ /usr/bin/grep -rn "loadDemoIcons\|clearDemoIcons\|DEMO_ICON_LIMIT\|warmEngines\|coolEngines" app/src/main/java/com/envi/wispr/ui/
```

1. **Readiness, download completion, and auto-paste into `OnboardingScreen`:**
   - When onboarding model downloads finish while `SettingsActivity` is started, `SettingsActivity.onCreate`'s `repeatOnLifecycle(Lifecycle.State.STARTED)` collector (`SettingsActivity.kt:112`, `collectModelRefresh(modelWorkViewModel.finished, ::refreshReadiness)`) runs `refreshReadiness()` (`SettingsActivity.kt:336`) -> `readAppReadiness` (`ReadinessViewModel.kt:150`) -> `readinessViewModel.updateVerifiedModels(snapshot)` (`SettingsActivity.kt:348`, `ReadinessViewModel.kt:117`). `SettingsActivity.onResume` (`SettingsActivity.kt:315`) and runtime permission launchers (`SettingsActivity.kt:86`, `SettingsActivity.kt:92`) also call `refreshReadiness()` / `ReadinessViewModel.refreshPermissions()` (`ReadinessViewModel.kt:121`).
   - `ReadinessViewModel.state` (`ReadinessViewModel.kt:109`) combines `readiness` with `AutoPasteReadiness.observe` (`ReadinessViewModel.kt:104`, backed by `PasteAccessibilityService.lifecycle.current`).
   - `SettingsActivity.setContent` collects `readinessViewModel.state.collectAsStateWithLifecycle()` (`SettingsActivity.kt:153`), passes it into `EnviousWisprApp` (`SettingsActivity.kt:278`), which passes `step = preferences.onboardingStep`, `readiness = readiness`, and `autoPaste = autoPaste` into `OnboardingScreen` (`AppShell.kt:71`).
   - Once both models verify ready on `DOWNLOADS` (`step = 1`), `OnboardingScreen` resolves `val stage = onboardingStage(step, readiness, autoPaste)` (`OnboardingScreen.kt:61`, defined at `OnboardingPolicy.kt:340`), which auto-advances `DOWNLOADS -> PERMISSIONS` (`OnboardingPolicy.kt:344`) while `readiness.setupPermissionsReady(autoPaste)` (`OnboardingPolicy.kt:336`, `microphoneGranted && autoPaste == AutoPasteAvailability.LIVE`) is still `false` (currently read only inside the `OnboardingStage.PERMISSIONS` footer at `OnboardingScreen.kt:229`).
2. **Demo icons path:**
   - `OnboardingScreen.kt:101` tracks `var demoShowsApps by remember(stage) { mutableStateOf(true) }` (updated by `OnboardingDemo` `onSceneChange = { demoShowsApps = it == DemoScene.APPS }` at `OnboardingScreen.kt:126` from `OnboardingDemo.kt:136`).
   - `OnboardingScreen.kt:102` computes `needsDemoIcons` and drives `LifecycleStartEffect(needsDemoIcons)` (`OnboardingScreen.kt:104`), calling `model.loadDemoIcons()` (`OnboardingViewModel.kt:186`) or `model.clearDemoIcons()` (`OnboardingViewModel.kt:189`), plus `onStopOrDispose { model.clearDemoIcons() }`.
   - `DemoIconLoader.load()` (`OnboardingViewModel.kt:358`) increments `loadRequests` (exposed via `OnboardingViewModel.demoIconLoadRequests` at `OnboardingViewModel.kt:101`), launches single-flight IO work calling `loadLauncherIcons(context)` (`OnboardingViewModel.kt:191`) -> `queryLauncherActivities(pm, launcher).filter { it.activityInfo.packageName != appContext.packageName }.take(DEMO_ICON_LIMIT)` (`OnboardingViewModel.kt:195`, `DEMO_ICON_LIMIT = 120` at `OnboardingViewModel.kt:312`) + `decodeLauncherIconBitmaps` (`OnboardingViewModel.kt:398`), and commits into `ClearableIconWall` (`OnboardingViewModel.kt:322`), which `AppsScene` draws modulo `icons.size` via `iconWall.snapshot()` (`OnboardingDemo.kt:406`, `OnboardingDemo.kt:417`).
3. **Engine warm-up path:**
   - `OnboardingScreen.kt:87` computes `warming` and drives `LifecycleStartEffect(warming)` (`OnboardingScreen.kt:88`), calling `model.warmEngines()` (`OnboardingViewModel.kt:180`) and `onStopOrDispose { if (warming) model.coolEngines() }` (`OnboardingViewModel.kt:205`), plus `engines.stop()` in `OnboardingViewModel.onCleared()` (`OnboardingViewModel.kt:305`).
   - `EngineWarmUp.start()` (`EngineWarmUp.kt:84`) calls `EngineBindings.bind` (`EngineBindings.kt:44`) for `EngineBindings.Engine.SPEECH` (`AsrService` in `:asr`, where `AsrService.onCreate` at `app/src/main/java/com/envi/wispr/asr/AsrService.kt:527` loads Parakeet Ultra via `initRecognizer` at `app/src/main/java/com/envi/wispr/asr/AsrService.kt:543`) and `EngineBindings.Engine.POLISH` (`PolishService` in `:polish`, where `onServiceConnected` at `EngineWarmUp.kt:53` hops to `Dispatchers.IO`, skips local S1-mini warm-up unless `keepsModelsLoaded` is true per `#621` at `EngineWarmUp.kt:68`, or calls `service.warmUpWithPolicy(policy)` at `EngineWarmUp.kt:73`).

### 2. Find the existing authority before proposing one

Pasted capability and caller sweeps across `app/src/`:

```text
$ /usr/bin/grep -rn "setupPermissionsReady" app/src/
app/src/main/java/com/envi/wispr/ui/OnboardingPolicy.kt:336:internal fun AppReadiness.setupPermissionsReady(autoPaste: AutoPasteAvailability): Boolean =
app/src/main/java/com/envi/wispr/ui/OnboardingPolicy.kt:346:        !readiness.setupPermissionsReady(autoPaste)
app/src/main/java/com/envi/wispr/ui/OnboardingScreen.kt:229:                                val ready = readiness.setupPermissionsReady(autoPaste)

$ /usr/bin/grep -rn "DEMO_ICON_LIMIT" app/src/
app/src/androidTest/java/com/envi/wispr/ui/OnboardingBitmapHygieneDeviceTest.kt:200:            // Scope launcher icon queries to the test package so unrelated apps cannot push the fixture past DEMO_ICON_LIMIT.
app/src/main/java/com/envi/wispr/ui/OnboardingViewModel.kt:183:     * Load up to [DEMO_ICON_LIMIT] launcher icons, once, off the main thread. Only apps a launcher
app/src/main/java/com/envi/wispr/ui/OnboardingViewModel.kt:197:            .take(DEMO_ICON_LIMIT)
app/src/main/java/com/envi/wispr/ui/OnboardingViewModel.kt:312:        const val DEMO_ICON_LIMIT = 120

$ /usr/bin/grep -rn "warmEngines\|coolEngines\|EngineWarmUp" app/src/
app/src/test/java/com/envi/wispr/ui/WarmUpOffMainTest.kt:94:        val warmUp = read("ui/EngineWarmUp.kt")
app/src/test/java/com/envi/wispr/ui/OnboardingWiringTest.kt:12:    private val warmUp = File("src/main/java/com/envi/wispr/ui/EngineWarmUp.kt").readText()
app/src/test/java/com/envi/wispr/ui/OnboardingWiringTest.kt:31:        assertTrue(screen.contains("if (warming) model.warmEngines()"))
app/src/test/java/com/envi/wispr/ui/OnboardingWiringTest.kt:32:        assertTrue(screen.contains("onStopOrDispose { if (warming) model.coolEngines() }"))
app/src/main/java/com/envi/wispr/ui/EngineWarmUp.kt:37:internal class EngineWarmUp(private val context: Context, private val scope: CoroutineScope) {
app/src/main/java/com/envi/wispr/ui/EngineWarmUp.kt:108:        const val TAG = "EngineWarmUp"
app/src/main/java/com/envi/wispr/ui/OnboardingViewModel.kt:97:    private val engines = EngineWarmUp(context, viewModelScope)
app/src/main/java/com/envi/wispr/ui/OnboardingViewModel.kt:180:    fun warmEngines() = engines.start()
app/src/main/java/com/envi/wispr/ui/OnboardingViewModel.kt:205:    fun coolEngines() = engines.stop()
app/src/main/java/com/envi/wispr/ui/OnboardingScreen.kt:89:        if (warming) model.warmEngines()
app/src/main/java/com/envi/wispr/ui/OnboardingScreen.kt:90:        onStopOrDispose { if (warming) model.coolEngines() }
app/src/main/java/com/envi/wispr/models/EngineBindings.kt:16: * `EngineWarmUp`, `SpeechModelKeepAlive`, `ProcessingCheckClient`.

$ /usr/bin/grep -rn "OnboardingScreen(" app/src/
app/src/androidTest/java/com/envi/wispr/ui/OnboardingLayoutDeviceTest.kt:60:                    OnboardingScreen(
app/src/androidTest/java/com/envi/wispr/ui/OnboardingLayoutDeviceTest.kt:89:                        OnboardingScreen(
app/src/androidTest/java/com/envi/wispr/ui/OnboardingLayoutDeviceTest.kt:115:                    OnboardingScreen(step = step.value, readiness = AppReadiness(), autoPaste = AutoPasteAvailability.NOT_PERMITTED,
app/src/androidTest/java/com/envi/wispr/ui/OnboardingLayoutDeviceTest.kt:136:                    OnboardingScreen(step = OnboardingStage.PRACTICE.ordinal,
app/src/androidTest/java/com/envi/wispr/ui/OnboardingLayoutDeviceTest.kt:156:                    OnboardingScreen(step = OnboardingStage.DEMO.ordinal,
app/src/androidTest/java/com/envi/wispr/ui/OnboardingLayoutDeviceTest.kt:189:                    OnboardingScreen(step = OnboardingStage.PRACTICE.ordinal,
app/src/androidTest/java/com/envi/wispr/ui/OnboardingBitmapHygieneDeviceTest.kt:442:                        OnboardingScreen(
app/src/androidTest/java/com/envi/wispr/ui/OnboardingBitmapHygieneDeviceTest.kt:1438:                            OnboardingScreen(
app/src/main/java/com/envi/wispr/ui/AppShell.kt:71:        OnboardingScreen(
app/src/main/java/com/envi/wispr/ui/OnboardingScreen.kt:45:internal fun OnboardingScreen(
```

Existing authorities:
- `AppReadiness.setupPermissionsReady(autoPaste)` (`OnboardingPolicy.kt:336`) already owns whether onboarding's required permissions are live (`microphoneGranted && autoPaste == AutoPasteAvailability.LIVE`).
- `OnboardingViewModel.DEMO_ICON_LIMIT` (`OnboardingViewModel.kt:312`) already owns the upper bound on launcher activities decoded for `DemoScene.APPS`.
- `DeviceTier.current` (`DeviceTier.kt:27`) already owns process-wide tier classification (`BLOCKED`, `MID`, `STANDARD`), and `codeOnly` (`CodeOnly.kt:13`) already wraps `scripts/check-visibility.py --code-only` for comment-stripped JVM drift guards.
- `OnboardingPolicy.kt` already owns pure onboarding stage and settlement predicates tested on the JVM in `OnboardingPolicyTest.kt`; placing `shouldLoadOnboardingDemoIcons` and `shouldWarmOnboardingEngines` in `OnboardingPolicy.kt` keeps pure onboarding decision logic in its existing owner.

### 3. Read prior attempts and live direction

- **Build 121 founder phone pass (2026-09-14, `OnboardingWiringTest.kt:9`, `EngineWarmUp.kt:24`):** Introduced `EngineWarmUp` across `PERMISSIONS`, `DEMO`, and `PRACTICE` so the first practice take would not pay cold model initialization, and `LifecycleStartEffect` so stopping the app releases both bindings (`RULE: no-idle-cost`).
- **Issue `#236` (`WarmUpOffMainTest.kt:17`):** Moved `EngineWarmUp`'s synchronous `warmUpWithPolicy` AIDL call onto `Dispatchers.IO` and cancelled the warm-up job on `stop()`.
- **Issue `#449` (`DeviceTier.kt:8`):** Defined `DeviceTier.BLOCKED`, `DeviceTier.MID` (non-blocked phones without `HWCAP2_I8MM`), and `DeviceTier.STANDARD`.
- **Issue `#620` (PR `#625`, `docs/feature-requests/issue-620-2026-12-09-onboarding-bitmap-hygiene.md`):** Added `ClearableIconWall`, `DemoIconLoader`, and `LifecycleStartEffect(needsDemoIcons)` clearing icons on `ON_STOP` and after `DemoScene.APPS`, explicitly leaving `EngineWarmUp` out of scope (`issue-620-2026-12-09-onboarding-bitmap-hygiene.md:63`). Notice `OnboardingBitmapHygieneDeviceTest.kt:425` staged `microphoneGranted = false` on `PERMISSIONS` and asserted pre-grant prefetch at `:466`, which must be updated because pre-grant prefetch on `PERMISSIONS` is the defect in `#631`.
- **Issue `#621` (PR `#628`, `EngineWarmUp.kt:68`):** Skipped `warmUpWithPolicy` for `PolishPolicy.LocalS1` during setup unless `keepsModelsLoaded` (`SpeechModelUnload.NEVER`) is active so speech and local polish are never resident together by default, while keeping `:asr` speech warm-up active.
- **Founder Gate 2 decision (2026-12-13, `#631`):** Chose Option 1 (`DEMO_ICON_LIMIT = 29` real phone icons after permissions) and pre-warming speech on **all** non-blocked tiers (`MID` and `STANDARD`) once `setupPermissionsReady(autoPaste)` is `true` (rejecting delaying `MID` warm-up to `PRACTICE` so the first Practice dictation never feels slow, since `#621` already prevents loading local polish alongside `:asr`).
- **Cross-platform catalog (`catalog.db` `guided-onboarding` / `warm-engine`):** macOS `guided-onboarding` uses a 14-step desktop flow with no Android `AccessibilityService` Settings trip or `:asr` separate-process bind; no conflicting cross-platform decision exists.

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

1. **`DOWNLOADS -> PERMISSIONS` and cold-start `PERMITTED_NOT_RUNNING` windows (`main` process vs system servers and `:asr` / `:polish`):**
   - Both transitions compose `OnboardingStage.PERMISSIONS` with `setupPermissionsReady(autoPaste) == false`. Gating both `needsDemoIcons` and `warming` on `permissionsReady` issues zero new onboarding `PackageManager` icon load requests and zero new `:asr` / `:polish` `EngineWarmUp` bind requests after composition observes that unready state (including when a cold-restored `PRACTICE` step clamps to `PERMISSIONS` while `autoPaste == PERMITTED_NOT_RUNNING`). Note that `DemoIconLoader.clear()` cancels coroutine work between icons at `ensureActive()` (`OnboardingViewModel.kt:403`) and `EngineWarmUp.stop()` cannot interrupt a Binder transaction already in flight (`EngineWarmUp.kt:96`).
2. **`PERMISSIONS` (not ready) -> `PERMISSIONS` (ready) -> `DEMO` -> `PRACTICE` continuity:**
   - Granting Accessibility stops `SettingsActivity` (`ON_STOP`) while the user enables `PasteAccessibilityService` in Android Settings. After the user returns and Compose observes both `microphoneGranted == true` and `autoPaste == AutoPasteAvailability.LIVE`, `permissionsReady` flips `false -> true`:
     - `needsDemoIcons` transitions `false -> true`, running `loadDemoIcons()` once (decoding at most `DEMO_ICON_LIMIT = 29` launcher icons). When the user taps `"See how it works"` (`stage` advances `PERMISSIONS -> DEMO` with `demoShowsApps == true`), `needsDemoIcons` remains `true`, so `LifecycleStartEffect(needsDemoIcons)` does **not** dispose or clear `iconWall` — any preloaded `ImageBitmap` instances carry directly into `DemoScene.APPS`.
     - On all non-blocked tiers (`DeviceTier.MID` and `DeviceTier.STANDARD`), `warming` transitions `false -> true` on `PERMISSIONS` (ready) and remains continuously `true` across `DEMO` and `PRACTICE` without requesting an owner unbind/rebind.
3. **`LifecycleStartEffect(warming)` disposal on `true -> false` while `STARTED`, and `ON_START` vs `collectAsStateWithLifecycle()` / `ON_RESUME` restart ordering:**
   - `LifecycleStartEffect(warming)` captures each composition's `warming` boolean inside its effect lambda (`if (warming) model.warmEngines(); onStopOrDispose { if (warming) model.coolEngines() }`). When `warming` flips `true -> false` while the Activity remains `STARTED` (for example: pressing Back from `PERMISSIONS (ready) -> WELCOME`, or receiving a foreground readiness update that lost a required permission or model), Compose disposes the `warming == true` effect instance and invokes its `onStopOrDispose` closure (`if (true) model.coolEngines()`), clearing `EngineWarmUp`'s owner flags and calling `EngineBindings.unbind` for both engines without requiring `ON_STOP`.
   - Across `ON_STOP -> ON_START -> ON_RESUME`: `LifecycleStartEffect` runs on `Lifecycle.Event.ON_START` (external), whereas `SettingsActivity.setContent` collects readiness via `collectAsStateWithLifecycle()` (`minActiveState = Lifecycle.State.STARTED`, `SettingsActivity.kt:153`) and `SettingsActivity.onResume` (`SettingsActivity.kt:315`) refreshes polled runtime permissions. Exact relative delivery of `ON_START` vs a new flow frame is `NOT VERIFIED`; in the grant direction (`permissionsReady` previously `false`), any `ON_START` firing before the updated readiness frame still sees `false` (issuing zero premature requests) and starts once Compose observes `permissionsReady == true`, whereas in the revocation direction (`permissionsReady` previously `true`), `ON_START` may fire the prior effect before the permission-loss frame arrives, after which `onboardingStage` clamps to `PERMISSIONS` with `permissionsReady == false` and clears demo icons and warm-up owner bindings.
4. **`EngineWarmUp` and `EngineBindings.unbind` deferred disconnect (`EngineBindings.kt:47`, `EngineBindings.kt:87`):**
   - `EngineWarmUp.stop()` (`EngineWarmUp.kt:95`) clears `polishBound = false` and `speechBound = false` immediately on the caller thread and invokes `EngineBindings.unbind(speech)` and `EngineBindings.unbind(polish)`. If `EngineWarmUp.start()` is followed within milliseconds by `EngineWarmUp.stop()` *before* `:asr` or `:polish` delivers `onServiceConnected`, `EngineBindings.unbind` sets `record.releaseWhenConnected = true` and keeps the `ServiceConnection` entry in `EngineBindings.held` until connection arrival so Android unbinds cleanly on connect (`EngineBindings.kt:47` refuses re-binding that same `ServiceConnection` during that brief pre-connect window). Warm-up tier/stage policy is verified deterministically via exhaustive JVM matrix tests (`OnboardingPolicyTest`) plus `OnboardingWiringTest` comment-stripped drift guards (`codeOnly`) on `shouldWarmOnboardingEngines`, `EngineBindings.bind`, and both `EngineBindings.unbind` calls, while Compose device tests assert observable demo-icon loading, 29-icon cap, reuse, and cleanup under the real `DeviceTier.current`.

### 5. Prove the high-risk premises

- **Premise 1 (`OnboardingWiringTest` and `OnboardingBitmapHygieneTest` currently assert the old literal strings in `OnboardingScreen.kt`, and zero tests pin `DEMO_ICON_LIMIT == 120`):**
  - Verified at `OnboardingWiringTest.kt:28`, `OnboardingWiringTest.kt:42`, `OnboardingBitmapHygieneTest.kt:553`, and the uncurated `grep -rn "DEMO_ICON_LIMIT" app/src/` sweep in §2.5.2 (zero test assertions on `120`). Keeping `val ready = permissionsReady` at `OnboardingScreen.kt:229` preserves `OnboardingWiringTest.kt:42` untouched, and both drift-guard assertions are updated in §10.
- **Premise 2 (`OnboardingBitmapHygieneDeviceTest.kt:422` currently starts with `microphoneGranted = false` and awaits icons before granting microphone):**
  - Verified at `OnboardingBitmapHygieneDeviceTest.kt:425` (`microphoneGranted = false`) and `OnboardingBitmapHygieneDeviceTest.kt:466` (`compose.waitUntil(timeoutMillis = 10_000) { model.iconWall.snapshot().isNotEmpty() }` before `microphoneGranted = true` at `:473`). Updating this test directly turns that pre-existing setup into a live negative-then-positive product-outcome verification of `#631`.
- **Premise 3 (`AppShell.kt:71` is the sole production caller of `OnboardingScreen`):**
  - Verified by the uncurated `grep -rn "OnboardingScreen(" app/src/` sweep in §2.5.2 above (`OnboardingScreen`'s signature stays unchanged).
- **Premise 4 (`scripts/check-visibility.py` forbids `else` branches on app enums and enforces non-public top-level declarations):**
  - Verified in `architecture.md:28`; writing `shouldLoadOnboardingDemoIcons` and `shouldWarmOnboardingEngines` as `internal fun` with exhaustive `when` blocks over `OnboardingStage` and `DeviceTier` (zero `else` branches) satisfies `check-visibility.py` by construction.

## 3. Design

### D1. Exhaustive pure gating functions in `OnboardingPolicy.kt`

Add two pure `internal` functions to `app/src/main/java/com/envi/wispr/ui/OnboardingPolicy.kt` (importing `com.envi.wispr.device.DeviceTier`), using exhaustive `when` expressions with no `else`:

```kotlin
/**
 * Demo launcher icons prefetch on [OnboardingStage.PERMISSIONS] only after required setup permissions
 * are live, stay loaded through [DemoScene.APPS], and stay empty on every other stage (#620, #631).
 */
internal fun shouldLoadOnboardingDemoIcons(
    stage: OnboardingStage,
    permissionsReady: Boolean,
    demoShowsApps: Boolean,
): Boolean = when (stage) {
    OnboardingStage.WELCOME,
    OnboardingStage.DOWNLOADS,
    OnboardingStage.PRACTICE,
    -> false
    OnboardingStage.PERMISSIONS -> permissionsReady
    OnboardingStage.DEMO -> demoShowsApps
}

/**
 * Speech/polish setup warm-up never runs before required setup permissions are live and never runs on
 * [DeviceTier.BLOCKED]; once permissions are live on [OnboardingStage.PERMISSIONS], both [DeviceTier.MID]
 * and [DeviceTier.STANDARD] warm across [OnboardingStage.PERMISSIONS], [OnboardingStage.DEMO], and
 * [OnboardingStage.PRACTICE] (#631, founder Gate 2 decision; #621 skips local polish alongside speech).
 */
internal fun shouldWarmOnboardingEngines(
    stage: OnboardingStage,
    permissionsReady: Boolean,
    deviceTier: DeviceTier,
): Boolean = when (deviceTier) {
    DeviceTier.BLOCKED -> false
    DeviceTier.MID,
    DeviceTier.STANDARD,
    -> when (stage) {
        OnboardingStage.WELCOME,
        OnboardingStage.DOWNLOADS,
        -> false
        OnboardingStage.PERMISSIONS -> permissionsReady
        OnboardingStage.DEMO,
        OnboardingStage.PRACTICE,
        -> true
    }
}
```

### D2. Wire `permissionsReady`, `shouldWarmOnboardingEngines`, and `shouldLoadOnboardingDemoIcons` in `OnboardingScreen.kt`

1. Keep `OnboardingScreen`'s signature unchanged (`OnboardingScreen.kt:45`); import `com.envi.wispr.device.DeviceTier`.
2. Compute `val permissionsReady = readiness.setupPermissionsReady(autoPaste)` once near `val stage = onboardingStage(step, readiness, autoPaste)`, and set `val ready = permissionsReady` inside the `OnboardingStage.PERMISSIONS` footer (`OnboardingScreen.kt:229`).
3. Replace `val warming = ...` (`OnboardingScreen.kt:87`) with:
   ```kotlin
   val warming = shouldWarmOnboardingEngines(stage, permissionsReady, DeviceTier.current)
   LifecycleStartEffect(warming) {
       if (warming) model.warmEngines()
       onStopOrDispose { if (warming) model.coolEngines() }
   }
   ```
4. Replace `val needsDemoIcons = ...` (`OnboardingScreen.kt:102`) with:
   ```kotlin
   val needsDemoIcons = shouldLoadOnboardingDemoIcons(stage, permissionsReady, demoShowsApps)
   ```
5. Update the comments above `warming` and `needsDemoIcons` so prose accurately states post-grant gating across `PERMISSIONS`, `DEMO`, and `PRACTICE`.

### D3. Lower `DEMO_ICON_LIMIT` to `29` in `OnboardingViewModel.kt` and align KDoc in `EngineWarmUp.kt` / `OnboardingViewModel.kt`

1. In `app/src/main/java/com/envi/wispr/ui/OnboardingViewModel.kt`:
   - Change `const val DEMO_ICON_LIMIT = 120` (`OnboardingViewModel.kt:312`) to `const val DEMO_ICON_LIMIT = 29` (prime, so 29 distinct entries in a 7-column `AppsScene` grid layout stagger repeated icons diagonally without vertical column repetition while lowering the maximum `loadIcon()` attempt and decoded-icon ceiling after `queryIntentActivities` by ~76%; actual APK reads and decode savings depend on installed apps and remain `NOT VERIFIED`).
   - Update `warmEngines()` KDoc (`OnboardingViewModel.kt:172`) to state that setup engine warm-up starts once required setup permissions are live.
2. In `app/src/main/java/com/envi/wispr/ui/EngineWarmUp.kt` (`EngineWarmUp.kt:21`):
   - Update class KDoc so prose states setup warm-up starts once required permissions are granted rather than while the user grants them.

### Rejected alternatives

1. **Inline boolean expressions inside `OnboardingScreen.kt` without `shouldWarmOnboardingEngines` / `shouldLoadOnboardingDemoIcons`:** Rejected because inline boolean disjunctions neither enforce compile-time exhaustiveness when `OnboardingStage` or `DeviceTier` gains a member (`RULE: exhaustive-when-no-else`) nor allow direct JVM unit testing of the full `stage × permissionsReady × deviceTier` matrix without string-grepping source files.
2. **Deferring `needsDemoIcons` until `OnboardingStage.DEMO` for all users (removing `PERMISSIONS` prefetch even after `permissionsReady == true`):** Rejected because once `permissionsReady == true`, the user is back inside `OnboardingScreen` looking at the enabled `"See how it works"` button with zero remaining required Settings trips; starting the bounded 29-icon `loadDemoIcons()` during that beat gives `DemoIconLoader` a head start before `DEMO` mounts (whether decode finishes before the first `DEMO` frame depends on device IO speed and is `NOT VERIFIED`, with `AppsScene` falling back to rounded tiles until ready).
3. **Delaying `EngineWarmUp` until `OnboardingStage.PRACTICE` on `DeviceTier.MID` phones:** Rejected by founder at Gate 2 (2026-12-13) because delaying speech warm-up until `PRACTICE` risks a cold-load stall on the user's very first practice dictation (exact first-take latency delta `NOT VERIFIED`), whereas `#621` already skips loading local S1-mini polish alongside `:asr` by default and lowering `DEMO_ICON_LIMIT` from `120` to `29` lowers the maximum `DEMO` decoded-icon ceiling by ~76%.

## 3b. MANDATORY for placement-affecting plans — ownership justification

`shouldLoadOnboardingDemoIcons` and `shouldWarmOnboardingEngines` live in `ui/OnboardingPolicy.kt` because `OnboardingPolicy.kt` already owns `OnboardingStage`, `setupPermissionsReady`, and `onboardingStage`; `DEMO_ICON_LIMIT = 29` stays in `ui/OnboardingViewModel.kt` because `OnboardingViewModel.loadLauncherIcons` owns launcher query truncation.

## 4. MANDATORY — contract deltas

1. **`shouldLoadOnboardingDemoIcons(stage, permissionsReady, demoShowsApps)` (`ui/OnboardingPolicy.kt`, new `internal fun`):** Pure predicate returning `true` iff `(stage == PERMISSIONS && permissionsReady) || (stage == DEMO && demoShowsApps)`.
2. **`shouldWarmOnboardingEngines(stage, permissionsReady, deviceTier)` (`ui/OnboardingPolicy.kt`, new `internal fun`):** Pure predicate returning `false` for `DeviceTier.BLOCKED`, and `(stage == PERMISSIONS && permissionsReady) || stage == DEMO || stage == PRACTICE` for both `DeviceTier.MID` and `DeviceTier.STANDARD`.
3. **`OnboardingScreen` (`ui/OnboardingScreen.kt`, signature unchanged):** Semantic lifecycle change: entering `OnboardingStage.PERMISSIONS` with `setupPermissionsReady(autoPaste) == false` no longer calls `OnboardingViewModel.loadDemoIcons()` or `OnboardingViewModel.warmEngines()`. Once `setupPermissionsReady(autoPaste)` becomes `true` on `PERMISSIONS`, both `loadDemoIcons()` and `warmEngines()` run on `MID` and `STANDARD` (`BLOCKED` remains short-circuited by `AppShell.kt:60` and `false` in `shouldWarmOnboardingEngines`).
4. **`OnboardingViewModel.DEMO_ICON_LIMIT` (`ui/OnboardingViewModel.kt:312`):** Lowered from `120` to `29`, bounding `loadLauncherIcons` to at most `29` non-self launcher activities (~4.3 MB at 3x density). `EngineWarmUp.kt` receives KDoc-only alignment.

## 5. MANDATORY — end-to-end state and lifecycle audit

- **Population 1 — `OnboardingStage.entries` (5 members enumerated from `OnboardingPolicy.kt:25`):**
  1. `WELCOME`: `needsDemoIcons = false`, `warming = false` (`BLOCKED`, `MID`, `STANDARD`).
  2. `DOWNLOADS`: `needsDemoIcons = false`, `warming = false` (`BLOCKED`, `MID`, `STANDARD`).
  3. `PERMISSIONS`: `needsDemoIcons = permissionsReady`; `warming = false` on `BLOCKED`, `warming = permissionsReady` on `MID` and `STANDARD`.
  4. `DEMO`: `needsDemoIcons = demoShowsApps` (`true` during `DemoScene.APPS`, `false` during `BUBBLE`, `TAP`, `HOLD`, `YOURS`); `warming = false` on `BLOCKED`, `true` on `MID` and `STANDARD`.
  5. `PRACTICE`: `needsDemoIcons = false`; `warming = false` on `BLOCKED`, `true` on `MID` and `STANDARD`.
- **Population 2 — `DeviceTier.entries` (3 members enumerated from `DeviceTier.kt:23`):**
  1. `BLOCKED`: short-circuited by `AppShell.kt:60` (`UnsupportedPhoneScreen()`); `shouldWarmOnboardingEngines` also returns `false` across all 5 stages.
  2. `MID`: warms engines on `PERMISSIONS` (once `permissionsReady == true`), `DEMO`, and `PRACTICE`; prefetches up to `29` demo icons on `PERMISSIONS` once `permissionsReady == true` and holds them through `DEMO` (`DemoScene.APPS`).
  3. `STANDARD`: identical to `MID` — warms engines on `PERMISSIONS` (once `permissionsReady == true`), `DEMO`, and `PRACTICE`; prefetches up to `29` demo icons on `PERMISSIONS` once `permissionsReady == true` and holds them through `DEMO` (`DemoScene.APPS`).
- **Population 3 — `AutoPasteAvailability.entries` (4 members enumerated from `OnboardingPolicyTest.kt:51`):**
  1. `NOT_PERMITTED` -> `setupPermissionsReady` is `false` -> no icons, no warm-up on `PERMISSIONS`.
  2. `PERMITTED_NOT_RUNNING` (cold-start service connect window) -> `setupPermissionsReady` is `false` -> no icons, no warm-up while `onboardingStage` temporarily clamps `DEMO` / `PRACTICE` to `PERMISSIONS` (`OnboardingPolicy.kt:345`).
  3. `SWITCHED_OFF_UNEXPECTEDLY` -> `setupPermissionsReady` is `false` -> no icons, no warm-up on `PERMISSIONS`.
  4. `LIVE` -> `setupPermissionsReady` equals `readiness.microphoneGranted`.
- **Population 4 — `OnboardingScreen` stage, scene, readiness, and lifecycle producer transitions (18 transitions enumerated from `OnboardingPolicy.kt:340`, `OnboardingViewModel.kt:134`, `OnboardingViewModel.kt:302`, `OnboardingScreen.kt:64`, `OnboardingScreen.kt:77`, `OnboardingScreen.kt:95`, `OnboardingDemo.kt:116`, `ReadinessViewModel.kt:104`, and `LifecycleStartEffect`):**
  1. Initial or out-of-range stored `step` (`OnboardingStage.entries.getOrElse(step) { OnboardingStage.WELCOME }`, `OnboardingPolicy.kt:341`): resolves to `WELCOME` (`needsDemoIcons = false`, `warming = false`).
  2. `"Get Started!"` (`OnboardingViewModel.startSetup`, `OnboardingViewModel.kt:134`, writing `step = DOWNLOADS.ordinal`): resolves to `DOWNLOADS` when `!readiness.setupModelsReady()` (`needsDemoIcons = false`, `warming = false`), or immediately to `PERMISSIONS` (`OnboardingPolicy.kt:344`) when both setup models are already verified on disk (recording `PERMISSIONS` via `onboardingStepToRecord` at `OnboardingScreen.kt:64` and evaluating `needsDemoIcons = permissionsReady`, `warming = shouldWarmOnboardingEngines(PERMISSIONS, permissionsReady, DeviceTier.current)`).
  3. `DOWNLOADS -> PERMISSIONS` (`OnboardingPolicy.kt:344`, auto-recorded via `onboardingStepToRecord` at `OnboardingScreen.kt:64`): when `permissionsReady == false`, neither `loadDemoIcons()` nor `warmEngines()` is requested; when permissions were already granted beforehand (`permissionsReady == true`), `loadDemoIcons()` (up to `29` icons) and `warmEngines()` (on non-blocked tiers) are each requested once.
  4. Cold-start or foreground restore of saved `DEMO` or `PRACTICE` step across `AutoPasteAvailability.PERMITTED_NOT_RUNNING -> LIVE` (`OnboardingPolicy.kt:345`): while `PERMITTED_NOT_RUNNING` (or `!microphoneGranted`), `onboardingStage` clamps `stage` to `PERMISSIONS` with `permissionsReady == false` (0 new icon loads, 0 new warm-up requests); once **both** `microphoneGranted == true` and `autoPaste == AutoPasteAvailability.LIVE` hold, `stage` restores directly to saved `DEMO` (`needsDemoIcons = demoShowsApps`, `warming = true` on `MID`/`STANDARD`) or `PRACTICE` (`needsDemoIcons = false`, `warming = true` on `MID`/`STANDARD`, plus `LifecycleResumeEffect` `enterPractice()` at `OnboardingScreen.kt:96`).
  5. `PERMISSIONS` (`permissionsReady: false -> true` upon observing both `microphoneGranted` and `autoPaste == LIVE`): `loadDemoIcons()` (up to `29` icons) and `warmEngines()` (on `MID`/`STANDARD`) are each requested once.
  6. `PERMISSIONS (ready) -> DEMO (AppsScene)` (`"See how it works"`, `OnboardingScreen.kt:230`) -> `PRACTICE` (via animated end at `DemoScript.total` `OnboardingDemo.kt:132`, reduced-motion `"Practice"` `OnboardingDemo.kt:167`, or `"Skip to practice"` `OnboardingDemo.kt:170`): `needsDemoIcons` stays `true` into `DEMO` (`AppsScene`, 0 extra icon loads, reusing loaded `ImageBitmap` instances) and clears on leaving `AppsScene` / entering `PRACTICE`; `warming` stays continuously `true` across `PERMISSIONS (ready) -> DEMO -> PRACTICE` on both `MID` and `STANDARD` without owner unbind/rebind churn.
  7. `DEMO` leaving `DemoScene.APPS` (`DemoScene.APPS -> BUBBLE/TAP/HOLD/YOURS` via frame clock `OnboardingDemo.kt:134`, reduced-motion `"Next"` `OnboardingDemo.kt:160`, or Reduce Motion step snap `OnboardingDemo.kt:118`): `demoShowsApps` flips `false` -> `needsDemoIcons` flips `false` -> `clearDemoIcons()` clears both `iconWall` and `demoIcons` (`OnboardingViewModel.kt:389-390`); `warming` remains `true` on `MID`/`STANDARD`.
  8. `DEMO` re-entering `DemoScene.APPS` inside `OnboardingDemo` (reduced-motion `"Back"` from `DemoScene.BUBBLE -> DemoScene.APPS` at `OnboardingDemo.kt:155`): `demoShowsApps` flips `false -> true` -> `needsDemoIcons` flips `false -> true` -> `loadDemoIcons()` reloads up to `29` icons; `warming` remains `true` on `MID`/`STANDARD`.
  9. `PRACTICE -> Back -> DEMO` (`BackHandler` at `OnboardingScreen.kt:79`, exiting Practice via `LifecycleResumeEffect` `leavePractice()` at `OnboardingScreen.kt:97`): `warming` remains `true` on `MID`/`STANDARD` without restarting `EngineWarmUp`, while `remember(stage)` resets `demoShowsApps = true` (`OnboardingScreen.kt:101`) so `needsDemoIcons` flips `false -> true` and reloads up to `29` demo icons for `DemoScene.APPS`.
  10. `BackHandler` `DEMO -> PERMISSIONS` (`OnboardingScreen.kt:80`, `permissionsReady == true`): `warming` stays `true` on `MID`/`STANDARD`; `needsDemoIcons` stays `true` without reload if `DEMO` was still on `DemoScene.APPS`, or transitions `false -> true` and reloads icons if `DEMO` had already left `DemoScene.APPS`.
  11. `BackHandler` `DOWNLOADS -> WELCOME` and `PERMISSIONS -> WELCOME` (`OnboardingScreen.kt:81`): `needsDemoIcons` becomes `false` (`clearDemoIcons()`), and `warming` becomes `false` (`coolEngines()` if `PERMISSIONS` was warming).
  12. Foreground permission loss (`autoPaste` leaves `LIVE` via `PasteAccessibilityService.lifecycle` / `ReadinessViewModel.kt:104`, or `microphoneGranted` turns `false`, while `OnboardingScreen` remains `STARTED`): `onboardingStage` clamps `stage` to `PERMISSIONS` with `permissionsReady == false`, clearing `iconWall` and `demoIcons` (`clearDemoIcons()`) and cooling active warm-up (`coolEngines()`) immediately without requiring `ON_STOP`; foreground recovery when both `microphoneGranted` and `autoPaste == LIVE` return restores the stored `step` (`PERMISSIONS`, `DEMO`, or `PRACTICE`) and reapplies both policies.
  13. Model-readiness loss on any post-`WELCOME` stage (`!readiness.setupModelsReady()`, `OnboardingPolicy.kt:343`): `onboardingStage` clamps `stage` to `OnboardingStage.DOWNLOADS`, setting both `needsDemoIcons = false` (`clearDemoIcons()`) and `warming = false` (`coolEngines()`).
  14. Model-readiness recovery (`readiness.setupModelsReady()` returning `true` after download/repair finishes on clamped `DOWNLOADS`, `OnboardingPolicy.kt:343`): `onboardingStage` resolves the stored `step` again (`DOWNLOADS` advances to `PERMISSIONS`; stored `DEMO`/`PRACTICE` restores to `DEMO`/`PRACTICE` when `setupPermissionsReady(autoPaste)` is `true`, else clamps to `PERMISSIONS`) and reapplies `shouldLoadOnboardingDemoIcons` and `shouldWarmOnboardingEngines` using the current `permissionsReady` and `DeviceTier.current`.
  15. `ON_STOP` (`Home`, lock screen, `AccessibilityGuideActivity`, `openAppInfo`) or screen exit (`onDismiss`, `onComplete`): `onStopOrDispose` synchronously calls `clearDemoIcons()` (emptying `iconWall` and `demoIcons`) and, if `warming`, `coolEngines()` (clearing owner flags immediately; if `:asr`/`:polish` was still mid-connect, `EngineBindings` completes `unbindService` upon `onServiceConnected` via `releaseWhenConnected`).
  16. `ON_STOP -> ON_START` with readiness retained (e.g. `Home` and back on `PERMISSIONS (ready)`, `DEMO`, or `PRACTICE`): `ON_START` re-enters active `LifecycleStartEffect` blocks, requesting `loadDemoIcons()` when `needsDemoIcons == true` (`PERMISSIONS (ready)` or `DEMO` in `DemoScene.APPS`) and requesting `warmEngines()` when `warming == true` (subject to `EngineBindings.bind` gate/pending-disconnect state).
  17. Permission loss across `ON_STOP -> ON_START -> ON_RESUME`: after Compose receives the updated `readiness` / `autoPaste` frame (`autoPaste != LIVE` or `!microphoneGranted`), `onboardingStage` clamps to `PERMISSIONS` with `permissionsReady == false`, disposing active effects so `iconWall` and `demoIcons` are cleared and active warm-up is cooled; whether `ON_START` briefly fires the previously composed effect before that flow frame reaches Compose is `NOT VERIFIED`.
  18. `SettingsActivity` destruction / `ViewModelStore` clear (`OnboardingViewModel.onCleared`, `OnboardingViewModel.kt:302`): unconditionally calls `clearDemoIcons()`, `leavePractice()`, and `engines.stop()`.

## 6. MANDATORY — downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| `shouldLoadOnboardingDemoIcons` / `needsDemoIcons` + `DEMO_ICON_LIMIT = 29` | `OnboardingScreen` `LifecycleStartEffect(needsDemoIcons)` -> `OnboardingViewModel` (`iconWall` + `demoIcons`) -> `OnboardingDemo` (`AppsScene`) | Loads up to `120` launcher icons immediately on `PERMISSIONS` even when `permissionsReady == false` | Defers icon load on `PERMISSIONS` until `permissionsReady == true`; caps decoded non-self launcher icons at `29` (repeating modulo `icons.size` in `AppsScene`); reuses loaded icons into `DEMO` (`DemoScene.APPS`); clears both `iconWall` and `demoIcons` on `ON_STOP`, scene exit, or permission loss | Yes (`OnboardingPolicy.kt`, `OnboardingScreen.kt`, `OnboardingViewModel.kt`) | `OnboardingPolicyTest`, `OnboardingBitmapHygieneTest`, `OnboardingBitmapHygieneDeviceTest` |
| `shouldWarmOnboardingEngines` / `warming` | `OnboardingScreen` `LifecycleStartEffect(warming)` -> `OnboardingViewModel` -> `EngineWarmUp` -> `EngineBindings` | Requests `EngineWarmUp` on `PERMISSIONS` regardless of `permissionsReady` | Defers `EngineWarmUp` on `PERMISSIONS` until `permissionsReady == true`, then warms continuously across `PERMISSIONS` (ready), `DEMO`, and `PRACTICE` on both `DeviceTier.MID` and `DeviceTier.STANDARD` (`false` on `BLOCKED`) | Yes (`OnboardingPolicy.kt`, `OnboardingScreen.kt`, `EngineWarmUp.kt`) | `OnboardingPolicyTest`, `OnboardingWiringTest` |
| Unchanged `OnboardingScreen` sibling effects & ViewModel teardown | `onboardingStepToRecord` (`OnboardingScreen.kt:64`), `LifecycleResumeEffect` Practice admission (`OnboardingScreen.kt:95`), `OnboardingViewModel.onCleared` (`OnboardingViewModel.kt:302`) | Record auto-advanced `PERMISSIONS` step once, admit practice box only while `PRACTICE` is resumed, and clear icons/practice/engines on `onCleared()` | Unchanged | No | `OnboardingPolicyTest`, `OnboardingWiringTest`, `OnboardingBitmapHygieneTest` |
| `OnboardingScreen` callers | `EnviousWisprApp` (`AppShell.kt:71`), `OnboardingLayoutDeviceTest` (6 sites), `OnboardingBitmapHygieneDeviceTest` (2 existing sites) | Call `OnboardingScreen` with existing parameter list | Signature unchanged; callers compile and run with real `DeviceTier.current` | No | `OnboardingLayoutDeviceTest`, `OnboardingBitmapHygieneDeviceTest` |
| Practice dictation session start | `DictationSessionCoordinator` / `PipelineBindings` | Binds `:asr` and `:polish` on demand when a take begins if not already bound | Unchanged: if warm-up was refused/partial (`EngineBindings`) or still loading, session owner binds on demand and awaits readiness under `AsrBounds` | No | Existing `WarmUpOffMainTest`, `SetupProvenByDictationTest` |

## 7. MANDATORY — failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| User enters `PERMISSIONS` right after `DOWNLOADS` on a thermally throttled / low-RAM phone while `AccessibilityManager` IPC is busy | `OnboardingScreen` initial `PERMISSIONS` composition | `EnviousWisprApp` (`AppShell.kt:71`) | While the composed Permissions screen reports unready, it shows the existing permission prompt (`"Enable Microphone and Accessibility to continue."`) and issues zero new onboarding icon or warm-up requests. Window-attachment latency and field ANR impact are `NOT VERIFIED`. | `onboardingStep = PERMISSIONS.ordinal` | Icons/warm-up start automatically once `setupPermissionsReady` turns `true` |
| User taps "See how it works" before `loadDemoIcons()` finishes IO, or `PackageManager` query throws / decodes zero icons | `DemoIconLoader.load()` (`OnboardingViewModel.kt:358`) / `decodeLauncherIconBitmaps` (`OnboardingViewModel.kt:398`) | `OnboardingScreen` -> `OnboardingDemo` | `AppsScene` draws themed rounded fallback tiles (`OnboardingDemo.kt:420`), swapping to real app icons if/when `wallVersion` increments | None | In-flight `iconsJob` completes if running; on thrown error `iconsJob` resets to `null` (`OnboardingViewModel.kt:376`) and retries on next `needsDemoIcons` `false -> true` or `ON_STOP -> ON_START` |
| Phone has fewer than `29` (or more than `29`) launcher apps installed | `OnboardingViewModel.loadLauncherIcons` (`OnboardingViewModel.kt:195`) + `AppsScene` (`OnboardingDemo.kt:417`) | `OnboardingViewModel` -> `OnboardingDemo` | Up to `29` non-self launcher icons load and tile seamlessly via `icons[index % icons.size]` across the scrolling wall | None | None needed |
| `EngineBindings.bind` refuses one or both binds (`ModelSwapGate` closed or prior connection awaiting `releaseWhenConnected`), or `#621` skips local S1-mini warm-up / `warmUpWithPolicy` fails | `EngineWarmUp.start()` (`EngineWarmUp.kt:84`) / `EngineBindings.bind` (`EngineBindings.kt:44`) | `OnboardingScreen` -> `OnboardingViewModel.warmEngines()` | Setup UI renders normally with no error banner; warm-up is best-effort (`EngineWarmUp.kt:60,74`), and if the user reaches `PRACTICE` while `:asr` is still initializing, the existing `"Getting ready to listen…"` / `"Tidying your words…"` headline shows | None | Next `warming` `false -> true` or `ON_STOP -> ON_START` retries `warmEngines()`, and `PipelineBindings` binds `:asr` / `:polish` on demand when a practice take starts |
| User loses Microphone or Accessibility in foreground or while stopped in Android Settings and returns | `PasteAccessibilityService.lifecycle` / `SettingsActivity.onResume` -> `refreshReadiness()` | `OnboardingScreen` | Once Compose receives the updated readiness state, `onboardingStage` clamps to `PERMISSIONS` with `permissionsReady == false`; `clearDemoIcons()` and `coolEngines()` clear `iconWall`/`demoIcons` and owner warm-up state while user re-grants | Stored `onboardingStep` preserved (`OnboardingPolicy.kt:359`) | Automatic when `permissionsReady` returns `true` |

## 8. MANDATORY — caller-visible signals audit

- `permissionsReady: Boolean` (local to `OnboardingScreen`, derived from `readiness.setupPermissionsReady(autoPaste)`): `false` means at least one required permission (`microphoneGranted` or `autoPaste == AutoPasteAvailability.LIVE`) is missing — disables the `"See how it works"` button, shows `"Enable Microphone and Accessibility to continue."`, and now also holds `needsDemoIcons` and `warming` at `false` on `OnboardingStage.PERMISSIONS`.
- `OnboardingViewModel.DEMO_ICON_LIMIT` (`Int` constant): `29`, capping `loadLauncherIcons` to at most `29` non-self launcher activities.
- `OnboardingViewModel.demoIconLoadRequests` (`Int`): `0` while `needsDemoIcons` has never been `true`; increments once per `loadDemoIcons()` entry.
- `OnboardingViewModel.iconWall` (`ClearableIconWall`) and `OnboardingViewModel.demoIcons` (`StateFlow<List<ImageBitmap>>`): both empty (`iconWall.snapshot().isEmpty()` and `demoIcons.value.isEmpty()`) while `!needsDemoIcons`, on query/decode failure, after `ON_STOP`, after `onCleared()`, or after permission/model-readiness loss; both populated together (size `<= 29`) on `Dispatchers.Main.immediate` (`OnboardingViewModel.kt:367-368`) once `loadDemoIcons()` succeeds while active.
- Persisted preferences, Room entities, AIDL payloads, and telemetry event schemas: `not present in this change`.

## 9. MANDATORY — fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| `DemoScene.APPS` renders before `loadDemoIcons()` completes, or `PackageManager` query fails / decodes zero icons | `iconWall.snapshot()` (`emptyList()`) -> drawn `fallbackColors` tiles | `ClearableIconWall` (`OnboardingViewModel.kt:322`) + `AppsScene` (`OnboardingDemo.kt:396`) | Existing `#620` draw-time source of truth when no decoded `ImageBitmap`s are resident | `icons.isEmpty()` inside `AppsScene` `Canvas` | Draws 3-tone themed rounded rectangles (`OnboardingDemo.kt:420`) | `OnboardingDemo` (`AppsScene`) |
| `EngineWarmUp` refused/partial (`EngineBindings`), or polish warm-up skipped/failed (`#621` / `warmUpWithPolicy`) | On-demand session bind via `PipelineBindings.bind` + `RecognizerOwner.load` | `DictationSessionCoordinator` / `PipelineBindings` / `AsrService` | Session owner is the authoritative dictation binding owner (`RULE: one-owner-for-the-session`); setup warm-up is an optional latency optimization | Practice take starts via `DictationSessionService` | Session owner binds `:asr`/`:polish` directly under `AsrBounds` / polish fail-open | `DictationSessionCoordinator` (`PRACTICE` take) |
| `DeviceTier` CPU report unreadable on a device | `DeviceTier.STANDARD` | `DeviceTier.classify` (`DeviceTier.kt:39`) | Existing `#449` fail-open tier authority (`hasI8mm == null -> STANDARD`); both `MID` and `STANDARD` share the same post-grant warm-up policy | `deviceTier != DeviceTier.BLOCKED` | Treated as `DeviceTier.STANDARD` | `OnboardingScreen` (`shouldWarmOnboardingEngines`) |

## 10. File-by-file changes

- **`app/src/main/java/com/envi/wispr/ui/OnboardingPolicy.kt`**:
  - Import `com.envi.wispr.device.DeviceTier` and add pure exhaustive functions `shouldLoadOnboardingDemoIcons(stage: OnboardingStage, permissionsReady: Boolean, demoShowsApps: Boolean): Boolean` and `shouldWarmOnboardingEngines(stage: OnboardingStage, permissionsReady: Boolean, deviceTier: DeviceTier): Boolean` (`BLOCKED -> false`, `MID` and `STANDARD -> PERMISSIONS && permissionsReady || DEMO || PRACTICE`).
- **`app/src/main/java/com/envi/wispr/ui/OnboardingScreen.kt`**:
  - Import `com.envi.wispr.device.DeviceTier` (keeping `OnboardingScreen`'s parameter signature unchanged).
  - Compute `val permissionsReady = readiness.setupPermissionsReady(autoPaste)` once per composition; wire `val warming = shouldWarmOnboardingEngines(stage, permissionsReady, DeviceTier.current)` and `val needsDemoIcons = shouldLoadOnboardingDemoIcons(stage, permissionsReady, demoShowsApps)`; reuse `val ready = permissionsReady` at `:229`; update comments above `warming` and `needsDemoIcons`.
- **`app/src/main/java/com/envi/wispr/ui/OnboardingViewModel.kt`**:
  - Lower `const val DEMO_ICON_LIMIT = 120` (`:312`) to `const val DEMO_ICON_LIMIT = 29` and align `warmEngines()` / `DEMO_ICON_LIMIT` KDoc comments.
- **`app/src/main/java/com/envi/wispr/ui/EngineWarmUp.kt`**:
  - KDoc-only update aligning class comment with post-grant setup warming (zero runtime code changes).
- **`app/src/test/java/com/envi/wispr/ui/OnboardingPolicyTest.kt`**:
  - Add exhaustive matrix tests covering `shouldLoadOnboardingDemoIcons` across all `OnboardingStage.entries` × `permissionsReady` × `demoShowsApps` combinations and `shouldWarmOnboardingEngines` across all `OnboardingStage.entries` × `permissionsReady` × `DeviceTier.entries` combinations (`BLOCKED` always `false`; `MID` and `STANDARD` `false` on `WELCOME`/`DOWNLOADS`/`PERMISSIONS (!ready)` and `true` on `PERMISSIONS (ready)`/`DEMO`/`PRACTICE`).
- **`app/src/test/java/com/envi/wispr/ui/OnboardingWiringTest.kt`**:
  - Update `theEnginesWarmWhileThePermissionsAndPracticeScreensShow` (reading comment-stripped code via `codeOnly` in `CodeOnly.kt:13` and scoping unbind assertions to `EngineWarmUp.stop()` so commented-out calls fail closed) to assert `val permissionsReady = readiness.setupPermissionsReady(autoPaste)` and `val warming = shouldWarmOnboardingEngines(stage, permissionsReady, DeviceTier.current)` in `OnboardingScreen.kt`, PLUS drift-guard both `if (speechBound) EngineBindings.unbind(speech)` and `if (wasPolishBound) EngineBindings.unbind(polish)` inside `EngineWarmUp.stop()`.
- **`app/src/test/java/com/envi/wispr/ui/OnboardingBitmapHygieneTest.kt`**:
  - Assert `assertEquals(29, OnboardingViewModel.DEMO_ICON_LIMIT)` and update `screenDemoAndWelcomeStoryWiringPreventsSnapshotAndPainterRetention` to assert `val needsDemoIcons = shouldLoadOnboardingDemoIcons(stage, permissionsReady, demoShowsApps)` and `val permissionsReady = readiness.setupPermissionsReady(autoPaste)` in `OnboardingScreen.kt`.
- **`app/src/androidTest/java/com/envi/wispr/ui/OnboardingBitmapHygieneDeviceTest.kt`**:
  - Update `withLauncherIconFixture` (`:201`) so the scoped fixture query returns `40` repeated `LauncherIconFixtureActivity` `ResolveInfo` entries (`com.envi.wispr.test`), proving runtime `.take(DEMO_ICON_LIMIT)` truncation at literal `29` icons (`assertEquals(29, model.iconWall.snapshot().size)`). Pre-existing self-package filtering (`it.activityInfo.packageName != appContext.packageName` at `OnboardingViewModel.kt:196`) is untouched and not claimed by this count assertion.
  - Update `demoIconsAreClearedAndGarbageCollectibleWhileActivityIsStoppedBeforeRestart` (using the real `DeviceTier.current`, `LocalReducedMotionOverride provides true`, a `MutableStateFlow` collected via `collectAsStateWithLifecycle()` matching `SettingsActivity.kt:153`, and `compose.runOnIdle` main-thread reads):
    1. On `PERMISSIONS` while `!permissionsReady`: first with `microphoneGranted = false, autoPaste = LIVE`, wait for `onNodeWithContentDescription("Grant Microphone")` to display with `"Enable Microphone and Accessibility to continue."` present and `"See how it works"` disabled, then assert `demoIconLoadRequests == 0`, `iconWall.snapshot().isEmpty()`, and `demoIcons.value.isEmpty()`; next emit `microphoneGranted = true, autoPaste = NOT_PERMITTED`, wait for `onNodeWithContentDescription("Grant Accessibility")` to display with `"Enable Microphone and Accessibility to continue."` present and `"See how it works"` disabled (proving the second distinct unready state recomposed), and assert `demoIconLoadRequests == 0`, `iconWall.snapshot().isEmpty()`, and `demoIcons.value.isEmpty()`.
    2. Flip `permissionsReady` to `true` (`microphoneGranted = true, autoPaste = LIVE`) on `PERMISSIONS`: wait for `iconWall.snapshot().isNotEmpty()` and `demoIcons.value.isNotEmpty()`, and assert `demoIconLoadRequests == 1` and `iconWall.snapshot().size == 29` (`demoIcons.value.size == 29`).
    3. Advance `PERMISSIONS -> DEMO` inside `verifyPermissionsToDemoReuseAndCaptureWeakIcons` (keeping strong `ImageBitmap` comparison locals scoped to that helper so the test frame holds zero strong bitmap references during GC): assert `"99+ apps. One button."` is displayed, `demoIconLoadRequests == 1`, `demoIcons.size == 29`, exact `ImageBitmap` reuse (`a === b`), and rendered launcher icon pixels on Canvas.
    4. `ON_STOP` (`Lifecycle.State.CREATED`) -> `RESUMED`: while stopped, assert `iconWall.snapshot().isEmpty()`, `demoIcons.value.isEmpty()`, and `awaitCollectionWithCanary(weakIcons)`; after `RESUMED`, assert `"99+ apps. One button."` is displayed and `29` icons reload (`iconWall.snapshot().size == 29`, `demoIcons.value.size == 29`) and render onto Canvas.
    5. Mandatory permission-loss cleanup checks (foreground and background): confirming `"99+ apps. One button."` is displayed and `iconWall.snapshot().isNotEmpty()` + `demoIcons.value.isNotEmpty()` on `DEMO`, emit `autoPaste = AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY` while `RESUMED`, wait for `onNodeWithContentDescription("Grant Accessibility")` to display with `"Enable Microphone and Accessibility to continue."` present and `"See how it works"` disabled on clamped `PERMISSIONS`, and assert both `iconWall.snapshot().isEmpty()` and `demoIcons.value.isEmpty()`; then re-grant `autoPaste = AutoPasteAvailability.LIVE`, advance back to `DEMO`, confirm `"99+ apps. One button."` is displayed and `iconWall.snapshot().size == 29`, move to `Lifecycle.State.CREATED`, emit `autoPaste = AutoPasteAvailability.SWITCHED_OFF_UNEXPECTEDLY` into the lifecycle-collected state flow, move to `Lifecycle.State.RESUMED`, wait for `onNodeWithContentDescription("Grant Accessibility")` to display with `"Enable Microphone and Accessibility to continue."` present and `"See how it works"` disabled, and assert both `iconWall.snapshot().isEmpty()` and `demoIcons.value.isEmpty()`.
  - Add `coldStartPracticeRestoreDuringServiceConnectWindowIssuesZeroDemoIconLoads` (proposed) (separate `@Test` method with a fresh `ComponentActivity` and fresh `OnboardingViewModel` owner, `LocalReducedMotionOverride provides true`, lifecycle-collected state flow, and `compose.runOnIdle` main-thread reads):
    - Seed `AppReadiness(speechModelReady = true, polishModelReady = true, onboardingPolishModelReady = true, microphoneGranted = true)` before the first composition and mount `OnboardingScreen` with `step = OnboardingStage.PRACTICE.ordinal` and `autoPaste = AutoPasteAvailability.PERMITTED_NOT_RUNNING`; wait for `"Access is on. Waiting for the service to connect."` and `onNodeWithContentDescription("Grant Accessibility")` on clamped `PERMISSIONS`, assert `demoIconLoadRequests == 0`, `iconWall.snapshot().isEmpty()`, and `demoIcons.value.isEmpty()`; then emit `autoPaste = AutoPasteAvailability.LIVE` keeping those `AppReadiness` model and microphone facts fixed, wait for `"Try your first dictation."` (`PRACTICE`) to display, and assert `demoIconLoadRequests == 0`, `iconWall.snapshot().isEmpty()`, and `demoIcons.value.isEmpty()`.

## 11. Testing

1. **Class of every new test:**
   - `OnboardingPolicyTest` (`demoIconAndEngineWarmUpGatesFollowPermissionsAndDeviceTier` (proposed)): **Product Outcome** ("when this fails, a user entering `PERMISSIONS` before granting permissions starts `PackageManager` icon loads or `:asr`/`:polish` warm-up binds, or a non-blocked phone fails to pre-warm `:asr` ahead of `PRACTICE` once permissions are ready").
   - `OnboardingBitmapHygieneDeviceTest` (`demoIconsAreClearedAndGarbageCollectibleWhileActivityIsStoppedBeforeRestart` updated + `coldStartPracticeRestoreDuringServiceConnectWindowIssuesZeroDemoIconLoads` (proposed)): **Product Outcome (Device)** ("when this fails, real Compose lifecycle attachment on `OnboardingScreen` starts launcher-icon IPC before permissions are granted or during cold-start `PRACTICE` restore, decodes more than `29` icons, reloads icons redundantly on `PERMISSIONS -> DEMO`, or retains icon bitmaps across `ON_STOP` or foreground/background permission loss").
   - `OnboardingWiringTest` & `OnboardingBitmapHygieneTest` source/constant checks: **Drift Guard** (pins `DEMO_ICON_LIMIT == 29`, `OnboardingScreen` feeding `permissionsReady` and `DeviceTier.current` into `shouldWarmOnboardingEngines` and `shouldLoadOnboardingDemoIcons`, and comment-stripped `EngineWarmUp` binding/unbinding both `SPEECH` and `POLISH`).
2. **What revert would turn it red?** (Helper mutants, `DEMO_ICON_LIMIT`, and `OnboardingScreen` / `EngineWarmUp` wiring mutants are executed independently in Phase 3; mutation and emulator results are `NOT VERIFIED` until Phase 3 runs.)
   - Mutating `shouldLoadOnboardingDemoIcons` to return `true` on `PERMISSIONS` when `!permissionsReady` turns `OnboardingPolicyTest` and `OnboardingBitmapHygieneDeviceTest` (`assertEquals(0, model.demoIconLoadRequests)` while `!permissionsReady` and during `coldStartPracticeRestoreDuringServiceConnectWindowIssuesZeroDemoIconLoads`) red; separately bypassing `shouldLoadOnboardingDemoIcons` in `OnboardingScreen.kt` turns `OnboardingBitmapHygieneTest` and `OnboardingBitmapHygieneDeviceTest` red.
   - Mutating `DEMO_ICON_LIMIT` back to `120` turns `OnboardingBitmapHygieneTest` (`29 != 120`) and `OnboardingBitmapHygieneDeviceTest` (`40 != 29`) red; separately removing `.take(DEMO_ICON_LIMIT)` in `OnboardingViewModel.loadLauncherIcons` leaves `OnboardingBitmapHygieneTest`'s constant check green and turns `OnboardingBitmapHygieneDeviceTest` (`40 != 29`) red.
   - Mutating `shouldWarmOnboardingEngines` to return `true` on `PERMISSIONS` when `!permissionsReady` (or `false` on `PERMISSIONS (ready)`/`DEMO` for `DeviceTier.MID` or `true` for `DeviceTier.BLOCKED`) turns `OnboardingPolicyTest` red; separately bypassing `shouldWarmOnboardingEngines` in `OnboardingScreen.kt` turns `OnboardingWiringTest` red.
   - Removing or commenting out either `EngineBindings.unbind(speech)` or `EngineBindings.unbind(polish)` inside `EngineWarmUp.stop()` (tested as two separate single-line mutations) turns `OnboardingWiringTest` red.
   - Dropping `PERMISSIONS` prefetch when `permissionsReady == true` turns `OnboardingBitmapHygieneDeviceTest` (waiting for `iconWall.snapshot().isNotEmpty()` on `PERMISSIONS` after grant and asserting `demoIconLoadRequests` stays `1` across `PERMISSIONS -> DEMO`) red.
3. **What is deliberately NOT tested, and why?**
   - Reproducing a kernel-level `BinderProxy.transact` ANR inside `IAccessibilityManager.getEnabledAccessibilityServiceList` on a thermally throttled Infinix X6880 under 1.3 GB free RAM, or asserting cross-process `:asr` / `:polish` `ServiceConnection` timing from Compose UI tests: system-server Binder contention under vendor thermal throttling cannot be deterministically staged on an emulator, and `EngineBindings` deferred `releaseWhenConnected` makes rapid same-owner stop/re-bind assertions timing-sensitive (`EngineBindingsTest` already covers `EngineBindings`, while `OnboardingPolicyTest` + `OnboardingWiringTest` deterministically cover the tier/stage warm-up matrix and `EngineWarmUp` bind/unbind wiring).

### 11.1 Hardware UAT spec — required when the Preface declared Hardware UAT: Y

- **Subsystem:** limb (onboarding setup UI; dictation heart path untouched).
- **Recipe:** Acquire `/tmp/wispr-emulator-5556.lock`, build fresh `app-debug.apk` and `app-debug-androidTest.apk` from this checkout, install both onto `emulator-5556` (`adb -s emulator-5556 install -r` and `adb -s emulator-5556 install -r -t`), run `OnboardingBitmapHygieneDeviceTest` and `OnboardingLayoutDeviceTest` via `am instrument` (`device-testing.md` RULE: drive-the-instrumented-tests-with-am-instrument-not-gradle), requiring both classes to execute with zero failures and zero skips, and release `/tmp/wispr-emulator-5556.lock`.
- **Expected observation:** All `OnboardingBitmapHygieneDeviceTest` methods (including screen-mounted pre-grant 0-icon-load assertions, post-grant 29-icon truncation cap and `PERMISSIONS -> DEMO` `ImageBitmap` instance reuse, `ON_STOP` canary-verified GC collection, foreground and lifecycle-flow background permission-loss icon cleanup, and fresh-owner cold-start `PRACTICE` restore 0-icon-load verification) and `OnboardingLayoutDeviceTest` methods pass (`INSTRUMENTATION_CODE: -1`, `OK`, 0 failures, 0 skips).
- **Phone state to restore afterwards:** Disposable `emulator-5556` only; founder's S26 untouched. Stop any Wispr Eyes agent if connected and verify `restore.json` has zero pending debt.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `OnboardingPolicyTest.demoIconAndEngineWarmUpGatesFollowPermissionsAndDeviceTier` (proposed) | Product Outcome | Exhaustive `OnboardingStage` × `permissionsReady` × `DeviceTier` / `demoShowsApps` truth tables for `shouldLoadOnboardingDemoIcons` and `shouldWarmOnboardingEngines` (`BLOCKED` off; `MID` and `STANDARD` gated on `permissionsReady` at `PERMISSIONS` and on across `DEMO`/`PRACTICE`) | Allow `PERMISSIONS` load/warm when `!permissionsReady`, disable `MID` warm on `PERMISSIONS (ready)`/`DEMO`, or enable `BLOCKED` |
| `OnboardingBitmapHygieneDeviceTest.demoIconsAreClearedAndGarbageCollectibleWhileActivityIsStoppedBeforeRestart` | Product Outcome (Device) | Under real `DeviceTier.current`, mounted `PERMISSIONS` with `!permissionsReady` issues 0 new icon loads; `permissionsReady = true` prefetches exactly `29` icons from a 40-entry fixture; `PERMISSIONS -> DEMO` reuses exact `ImageBitmap` instances without reload; `ON_STOP` clears icons (GC-verified); foreground and lifecycle-flow background permission loss clamp to `PERMISSIONS` with `iconWall` and `demoIcons` cleared | Remove `permissionsReady` check on `needsDemoIcons`, raise `DEMO_ICON_LIMIT` above `29`, clear icons across `PERMISSIONS -> DEMO`, or retain icons on `ON_STOP` / permission loss |
| `OnboardingBitmapHygieneDeviceTest.coldStartPracticeRestoreDuringServiceConnectWindowIssuesZeroDemoIconLoads` (proposed) | Product Outcome (Device) | On a fresh owner seeded with `AppReadiness(speechModelReady = true, polishModelReady = true, onboardingPolishModelReady = true, microphoneGranted = true)` restoring `step = PRACTICE` while `autoPaste == PERMITTED_NOT_RUNNING` -> `LIVE`, clamped `PERMISSIONS` mounts and transitions directly to `PRACTICE` with `demoIconLoadRequests == 0` throughout | Load demo icons on unready `PERMISSIONS` |
| `OnboardingWiringTest` & `OnboardingBitmapHygieneTest` | Drift Guard | `DEMO_ICON_LIMIT == 29`, `OnboardingScreen` computes `permissionsReady = readiness.setupPermissionsReady(autoPaste)` and routes `warming` (`shouldWarmOnboardingEngines(stage, permissionsReady, DeviceTier.current)`) and `needsDemoIcons` (`shouldLoadOnboardingDemoIcons(stage, permissionsReady, demoShowsApps)`), and comment-stripped `EngineWarmUp.stop()` calls both `EngineBindings.unbind(speech)` and `EngineBindings.unbind(polish)` | Revert `DEMO_ICON_LIMIT` to `120`, bypass either policy helper, or remove/comment out either `EngineBindings.unbind(speech)` or `EngineBindings.unbind(polish)` |

## 12. Blast radius & rollback

- **Modules touched:** `:app` `ui/` (`OnboardingPolicy.kt`, `OnboardingScreen.kt`, `OnboardingViewModel.kt`, `EngineWarmUp.kt`) and `:app` onboarding unit/device tests.
- **Modules deliberately NOT touched:** `:llama-android`, `:mnn-android`, `:accelerator-benchmark`, `asr/`, `polish/`, `audio/`, `vad/`, `paste/`, `insertion/`, `history/`, `recovery/`, `models/`, `settings/`, `telemetry/`, `device/DeviceTier.kt`, and all `.aidl` interfaces.
- **Exact revert steps:** `git revert <commit>` cleanly restores pre-change `OnboardingScreen` predicates and `DEMO_ICON_LIMIT = 120`; zero migrations, preferences, or persistent files are affected.

## 13. Ship criteria specific to THIS change

**Target:** Pass if JVM tests verify DEMO_ICON_LIMIT equals 29, shouldLoadOnboardingDemoIcons and shouldWarmOnboardingEngines return false on unready PERMISSIONS and pre-warm both MID and STANDARD once permissionsReady turns true while keeping BLOCKED false, plus comment-stripped EngineWarmUp bind and unbind wiring, and Compose emulator-5556 tests under the exclusive /tmp/wispr-emulator-5556.lock mutex verify 0 new demo-icon load requests after composition observes unready PERMISSIONS or fresh-owner PRACTICE cold-restore, single 29-icon prefetch with exact ImageBitmap reuse across PERMISSIONS to DEMO, and iconWall plus demoIcons cleanup on ON_STOP and foreground or background permission loss, with 0 test failures and 0 skips | Verify: `./gradlew :app:testDebugUnitTest --tests "com.envi.wispr.ui.OnboardingPolicyTest" --tests "com.envi.wispr.ui.OnboardingWiringTest" --tests "com.envi.wispr.ui.OnboardingBitmapHygieneTest" --tests "com.envi.wispr.ui.WarmUpOffMainTest" :app:assembleDebug :app:assembleDebugAndroidTest && mkdir /tmp/wispr-emulator-5556.lock && (trap 'rmdir /tmp/wispr-emulator-5556.lock 2>/dev/null || true' EXIT; ~/Android/sdk/platform-tools/adb -s emulator-5556 install -r app/build/outputs/apk/debug/app-debug.apk && ~/Android/sdk/platform-tools/adb -s emulator-5556 install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk && ~/Android/sdk/platform-tools/adb -s emulator-5556 shell am instrument -w -e class com.envi.wispr.ui.OnboardingBitmapHygieneDeviceTest,com.envi.wispr.ui.OnboardingLayoutDeviceTest com.envi.wispr.test/androidx.test.runner.AndroidJUnitRunner)`

- [ ] Exhaustive JVM unit tests (`OnboardingPolicyTest`, `OnboardingWiringTest`, `OnboardingBitmapHygieneTest`, `WarmUpOffMainTest`, and full `scripts/measure-tests.sh`) verify `DEMO_ICON_LIMIT == 29`, `shouldLoadOnboardingDemoIcons`, and `shouldWarmOnboardingEngines` across every `OnboardingStage`, `permissionsReady`, and `DeviceTier` (`BLOCKED`, `MID`, `STANDARD`) plus comment-stripped `EngineBindings` bind/unbind wiring inside `EngineWarmUp`.
- [ ] Freshly built debug + androidTest APKs installed onto `emulator-5556` pass `OnboardingBitmapHygieneDeviceTest` and `OnboardingLayoutDeviceTest` (`am instrument`, 0 failures, 0 skips) under real `DeviceTier.current`, proving 0 new demo-icon load requests after composition observes unready `PERMISSIONS` or fresh-owner `PRACTICE` cold-restore, single 29-icon prefetch + `ImageBitmap` reuse across `PERMISSIONS -> DEMO`, and `iconWall` + `demoIcons` cleanup on `ON_STOP` and foreground/background permission loss.

## 13b. Known limits

- **Post-grant speech warm-up RAM on low-headroom phones:** Once `setupPermissionsReady` turns `true` on `OnboardingStage.PERMISSIONS`, both `DeviceTier.MID` and `DeviceTier.STANDARD` pre-warm `:asr` (~600 MB when Parakeet Ultra loads) across `PERMISSIONS` (ready), `DEMO` (alongside up to `29` launcher icons, ~4.3 MB at 3x density, cleared after `DemoScene.APPS`), and `PRACTICE` by founder Gate 2 decision so the first Practice dictation never pays a cold-start stall (`#621` still skips warming local S1-mini polish alongside `:asr` by default). Phones with fewer than `29` installed launcher apps repeat their available icons earlier; phones with more than `29` launcher apps display the first `29` non-self apps returned by `PackageManager`.
- **`ON_START` before updated `collectAsStateWithLifecycle()` / `ON_RESUME` frame:** Across `ON_STOP -> ON_START -> ON_RESUME`, `LifecycleStartEffect` fires on `ON_START` while `collectAsStateWithLifecycle()` (`minActiveState = STARTED`) and `SettingsActivity.onResume` deliver updated readiness on subsequent callbacks (exact relative ordering is `NOT VERIFIED`). If a user previously had `permissionsReady == true` and lost a required permission while stopped without process death, `ON_START` may briefly fire the previously composed effect before Compose receives the updated readiness frame and clamps to `PERMISSIONS` with `permissionsReady == false` (clearing icons and cooling active warm-up).
- **In-flight Binder calls, `EngineBindings` deferred unbind, and background binds during UI tests:** Predicates prevent starting new onboarding loads/binds after composition observes an unready state; if a clear/stop occurs after a load or bind has already started, `DemoIconLoader.clear()` cancels coroutine work between icons at `ensureActive()` (`OnboardingViewModel.kt:403`) rather than interrupting a blocking `PackageManager` Binder call, `EngineWarmUp.stop()` cannot interrupt an in-flight `warmUpWithPolicy` Binder transaction (`EngineWarmUp.kt:96`), and `EngineBindings.unbind` defers `context.unbindService` via `releaseWhenConnected` (`EngineBindings.kt:91`) if `:asr` or `:polish` has not yet delivered `onServiceConnected`. Warm-up tier/stage gating and `EngineBindings` bind/unbind wiring are verified on the JVM; while `OnboardingBitmapHygieneDeviceTest` asserts zero dependency on connection state or `HWCAP2_I8MM`, real `EngineWarmUp` binds still execute in the background when `warming == true` on `emulator-5556` (emulator timing, remote service connection, model residency, and OS process exit remain `NOT VERIFIED` until Phase 3 runs).
- **Emulator lifecycle verification vs field ANR causation/telemetry:** Emulator instrumentation verifies onboarding demo-icon request gating, 29-icon truncation, and bitmap GC across Compose lifecycle transitions; first-frame `DEMO` icon decode completion before user tap, window-attachment latency, concurrent `:asr` state and causal attribution of the single reported `BinderProxy.transact` stall in Sentry `7896674825`, and field ANR reduction on thermal-throttled vendor hardware remain `NOT VERIFIED` until production Sentry monitoring on the next shipped release.

## 14. Open questions

None.

## 15. Related

- Issue `#631` (Sentry ANR `7896674825`)
- Issue `#620` / PR `#625` (`docs/feature-requests/issue-620-2026-12-09-onboarding-bitmap-hygiene.md`)
- Issue `#621` / PR `#628` (one heavy model resident at a time by default)
- Issue `#449` (`docs/feature-requests/issue-449-2026-10-20-low-end-block-and-notice.md`, `DeviceTier`)
- Issue `#236` (`docs/feature-requests/issue-236-2026-09-23-warm-up-off-main.md`, `EngineWarmUp` off main)

---

## Checklist for the plan author

- [x] Gate 0 prior context posted before this file was written
- [x] User Rubric answered against named personas, or N/A with a specific reason
- [x] §2.5 grounded in real code before §3 was written, never the reverse
- [x] §4-9 answered, briefly or in full, none struck through
- [x] Lane declared and matching detection
- [x] Self-reviewed to all-clear before any reviewer saw it

## Checklist for the reviewer

- [ ] Is the direction right, before anything else?
- [ ] Is any load-bearing negative claim unevidenced?
- [ ] Does any §5 row describe a topic instead of enumerating a population?
- [ ] Does the design answer a question the rules already answered?
- [ ] Would any test here pass with its behaviour removed?
