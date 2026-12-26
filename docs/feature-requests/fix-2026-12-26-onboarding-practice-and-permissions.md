# Audit P1 F-04 & F-05, P2 F-08, F-10 & F-11: Onboarding Cold-Start Gate, Practice Admission Lifecycle, Download Resume, Permission Recovery & Accessibility Guide Refresh (2026-12-26)

GitHub issue: none (verified audit findings F-04, F-05, F-08, F-10, and F-11 from `native-onboarding-audit.md` in `20261226-123823-android-5h-swarm-sprint-ac86`). Tier: MEDIUM. Status: APPROVED (founder autopilot 2026-12-26).

## Preface: Lane and Hardware UAT Declaration

**Lane:** Code
mixed_pr: true

Detected lanes: `Code` (`app/**`) and `Docs/dev-tooling` (this plan). Obligations: `tests`, `codex-review`, `cited-symbols`, `visibility`, plus `hardware-uat` handled/skipped per below (UI, lifecycle, permission-prompt recovery, and onboarding flow only; zero changes to capture, ASR, polish, or insertion engines).

**PAR rows closed:** none.

**Hardware UAT:** N for automated heart-path pipeline changes (capture, ASR, polish, and `EditorTargetTracker` / `PasteAccessibilityService` insertion code are untouched). Emulator/Compose verification via `@uat-verifier` runs `OnboardingLayoutDeviceTest` and a real Practice take started and stopped through `VoiceInputActivity`; physical Samsung side-button (`ACTION_ASSIST`) practice dictation on the Galaxy S26 is recorded separately as Rung 2 founder phone pass.

**Google Flow / generated media:** Left out; this change fixes onboarding state, lifecycle, download controls, permission recovery, and accessibility-guide refresh with no new visual assets or animations.

**Consolidation:** No new central coordinator or second state home. `AppUiState.screenLoaded` stays the single root loading gate; `OnboardingPolicy.kt` owns the pure onboarding back-step and model-restart rules; `ModelSetupProgress.kt` reuses its existing verification-preserving projection pipeline for connectivity reprojection; a tiny `PermissionRecoveryPolicy.kt` in `ui/` owns the 5-line permanent-denial transition used by `SettingsActivity`; `AccessibilityGuideActivity` reuses `AutoPasteReadiness.observe`.

## Preface: User Rubric

1. **Who is this user in this moment?**
   - **Cold-start onboarding user (F-04):** A new user who finished downloading models and reached Permissions, Demo, or Practice, left for Android Accessibility Settings, and returned after Android killed the backgrounded process (or returned while auto-paste is reconnecting).
   - **Side-button / QS-tile / bubble-fallback Practice user (F-05):** A new user on the Onboarding Practice step who starts or stops practice dictation via the Samsung side button, Quick Settings tile, or Android 14+ bubble fallback (`VoiceInputActivity`).
   - **Partial-download / cellular onboarding user (F-08):** A user whose Parakeet download is already `READY` while S1-mini is paused, failed, or waiting for Wi-Fi, or a user whose phone drops off Wi-Fi while downloads stay queued.
   - **One-time, dismissed, or revoked permission user (F-10):** A user who chose "Only this time" for Microphone (later expired), dismissed the notification or microphone dialog with Back/swipe one or more times, revoked a permission in Android Settings, or explicitly denied a permission twice and needs App Info recovery.
   - **Accessibility recovery user (F-11):** A user whose `AccessibilityGuideActivity` (`singleTask`) stays alive while auto-paste transitions between non-`LIVE` states (for example `NOT_PERMITTED` to `PERMITTED_NOT_RUNNING` or `SWITCHED_OFF_UNEXPECTEDLY`).
2. **What do they see today?**
   - F-04: Returning to onboarding flashes `DOWNLOADS` for 1.5 to 5 s while models hash; pressing Back during that flash (or during a `PERMISSIONS` readiness fallback while auto-paste reconnects) permanently resets `onboardingStep` to `WELCOME`.
   - F-05: Starting or stopping Practice through `VoiceInputActivity` pauses `SettingsActivity`, withdraws `PRACTICE_FIELD_ID`, breaks pinning, and leaves Practice stuck on "Try your first dictation."
   - F-08: Tapping Resume/Retry/Use mobile data replaces already-`READY` Parakeet (`ExistingWorkPolicy.REPLACE`) and invalidates its verification via shared `refresh`, snapping the screen back to Card 0 and re-hashing 668 MB; "Use mobile data" shows unconditionally even during an active Wi-Fi download and restarts active transfers.
   - F-10: Tapping Grant skips Android's 1-tap permission dialog and kicks the user straight to App Info because `permission_requests` was written `true` before the user answered and never cleared on grant.
   - F-11: Re-entering `AccessibilityGuideActivity` continues showing the initial `entry` steps captured in `onCreate()` instead of updated reconnect or turn-back-on instructions.
3. **What do they see after?**
   - F-04: Restored onboarding stages past `WELCOME` stay on "Preparing EnviousWispr" until `readiness.readiness.modelsChecked` is `true`, then open directly on the restored stage with no `DOWNLOADS` flash. When any readiness fallback is shown (`stage < saved step`), Back lets Android handle navigation without wiping saved `PRACTICE`/`DEMO` progress. Established users and `WELCOME` users see zero added cold-start wait.
   - F-05: `VoiceInputActivity` pauses `SettingsActivity` without stopping it, so `PRACTICE_FIELD_ID` stays admitted and practice tracking survives side-button, QS-tile, and fallback-bubble takes while split-screen and background takes remain excluded.
   - F-08: `resumeDownloads()` restarts only unfinished, non-active, non-`READY` setup models; `useMobileData()` saves the global mobile-data preference and calls `ModelDeliveryWorker.reapplyNetwork` once without touching active or `READY` transfers; per-model refresh counters keep already-`READY` Parakeet from flashing "Checking" or snapping back to Card 0; `"Use mobile data"` shows only when `active?.offersMobileData == true`; live default-network observation reprojects cards when Wi-Fi drops or returns without re-verifying files.
   - F-10: Grant launches the native 1-tap prompt after one-time expiry, Settings revocation, and any number of Back/swipe dismissals; only an explicit second "Don't allow" (`rationaleBefore == true && !granted && !rationaleAfter`) records permanent denial for App Info recovery, and any grant clears it immediately (both in prompt callbacks and `refreshReadiness()`).
   - F-11: `AccessibilityGuideActivity` collects `AutoPasteReadiness.observe` while `STARTED` (from `AccessibilityPermission.changes` and `PasteAccessibilityService.lifecycle.current`), refreshes synchronously in `onResume()` and `onNewIntent()`, completes immediately on `LIVE`, and resets the instruction step counter cleanly whenever `entry` changes.

### Cross-Persona Check

- **Established user (`onboardingComplete = true`):** `AppUiState.screenLoaded` does not wait for `modelsChecked`, so History cold-start latency is unchanged and `PlayReviewPrompt` waits on the same condition as before.
- **Blocked-tier device (`DeviceTier.BLOCKED`):** `SettingsActivity.refreshReadiness()` still runs `readAppReadiness()` and emits `modelsChecked = true` (even on empty/unreadable model folders), so `screenLoaded` never wedges and `UnsupportedPhoneScreen` always renders.
- **Split-screen / multi-window user on Practice:** `EditorTargetTracker.isInFocusedWindow` rejects our unfocused Practice window when another pane has focus, and `OnboardingViewModel.followOwner` accepts only snapshots with `snapshot.targetFieldId == PRACTICE_FIELD_ID`.
- **TalkBack / reduced motion / short viewport:** No layout or semantics regression; `"Use mobile data"` only renders when actionable (`active?.offersMobileData == true`), matching `ModelCards` and `SpeechEngineCard`.

## 0. TL;DR

Fix all five verified onboarding/permission audit findings across `AppUiState.kt`, `ReadinessViewModel.kt`, `OnboardingScreen.kt`, `OnboardingViewModel.kt`, `OnboardingPolicy.kt`, `ModelSetupProgress.kt`, `PermissionRecoveryPolicy.kt`, `SettingsActivity.kt`, and `AccessibilityGuideActivity.kt`, without touching `ModelDeliveryWorker.kt`, `ModelDeliveryNotification.kt`, or `ModelDelivery.kt` (owned by PR #705 and `fix-delivery-alerts`) and without overlapping PR #699, PR #700, PR #712, or PR #715 hunks.

## 1. Problem & Verified Root Causes

All five findings are re-verified on `origin/main` (`1d96cc53`):

1. **F-04 (P1):** `AppUiState.screenLoaded` (`AppUiState.kt:42-47`) checks `shell.loaded && history.loaded && dictionary.loaded && readiness.loaded` without checking `readiness.readiness.modelsChecked`. On cold start after process death, `ReadinessViewModel.state` emits `loaded = true` with `modelsChecked = false` while `SettingsActivity.refreshReadiness()` hashes ~1.15 GB on `Dispatchers.IO`, causing `onboardingStage()` (`OnboardingPolicy.kt:414`) to flash `OnboardingStage.DOWNLOADS`. Furthermore, `OnboardingScreen.kt:99-107` enables `BackHandler` whenever `stage != OnboardingStage.WELCOME`, so pressing Back during ANY readiness fallback (such as `PERMISSIONS` while auto-paste reconnects on cold start for a saved `DEMO`/`PRACTICE` step) permanently overwrites `onboardingStep` with `WELCOME`. Also `readAppReadiness()` (`ReadinessViewModel.kt:163`) and `refreshReadiness()` (`SettingsActivity.kt:394`) lack `runCatching` around `ModelStorage.installed` / `loadLocalPolishModel()`, which could abort before publishing `modelsChecked = true`.
2. **F-05 (P1):** `OnboardingScreen.kt:116-120` binds `model.enterPractice()` / `model.leavePractice()` to `LifecycleResumeEffect(stage)` (`ON_PAUSE`). Launching translucent `VoiceInputActivity` (side button, QS tile, or bubble fallback) pauses `SettingsActivity` synchronously before `VoiceInputActivity.onCreate()` dispatches `DictationSessionService.sendCommand()`, withdrawing `PRACTICE_FIELD_ID` from `OwnFieldAdmission` and cancelling `watching` / clearing practice UI state right before `EditorTargetTracker.pinTarget()` runs.
3. **F-08 (P2):**
   - `OnboardingViewModel.resumeDownloads()` (`OnboardingViewModel.kt:146-150`) runs `ModelDeliveryWorker.enqueueSetup(context, it, restart = true)` (`ExistingWorkPolicy.REPLACE`) across all `ModelManifest.ONBOARDING` models, replacing already-`READY` Parakeet and active `RUNNING` transfers.
   - `OnboardingViewModel.startSetup()` (`OnboardingViewModel.kt:141`) enqueues `ModelManifest.ONBOARDING` with `KEEP`, which re-enqueues even after a finished `SUCCEEDED` work if a user backed out to `WELCOME` and tapped Get Started again.
   - `OnboardingViewModel` shares a single `refresh = MutableStateFlow(0)` (`OnboardingViewModel.kt:67, 163`) across both `parakeet` and `s1` flows in `observeSetupModelProgress`, so any `downloadAction` bumps `generation` for already-`READY` Parakeet, flipping `downloads[0].health` to `NOT_READY` ("Checking"), snapping `OnboardingScreen.kt:169` back to Card 0, and re-hashing 668 MB.
   - `OnboardingScreen.kt:250` displays `"Use mobile data"` unconditionally regardless of `active?.offersMobileData`, and `observeSetupModelProgress` never reprojects when default network connectivity changes while work stays `ENQUEUED` (so dropping off Wi-Fi would leave `"Use mobile data"` hidden once gated on `offersMobileData`).
4. **F-10 (P2):** `SettingsActivity.requestPermissionWithRecovery()` (`SettingsActivity.kt:379-388`) writes `permission_requests[permission] = true` before launching the prompt and `microphonePermission`/`notificationPermission` callbacks (`SettingsActivity.kt:97-107`) never clear it on grant. On Android 13+, `shouldShowRequestPermissionRationale()` is `false` after one-time grant expiry, Settings revocation, or Back/swipe dismissal, causing premature redirect to App Info instead of showing Android's 1-tap dialog.
5. **F-11 (P2):** `AccessibilityGuideActivity` (`app/src/main/AndroidManifest.xml:44`, `singleTask`) sets `entry = availability()` only in `onCreate()` (`AccessibilityGuideActivity.kt:55`), never refreshes it in `onResume()` (`AccessibilityGuideActivity.kt:132-135`), does not override `onNewIntent()`, and observes only `PasteAccessibilityService.isBound` instead of `AutoPasteReadiness.observe`.

## 2. Design Details

### 2.1 F-04: Gate Restored Onboarding Steps on `modelsChecked`, Guarantee Emission, & Protect Fallback Back

- In `AppUiState.kt`:
  - Add helper `onboardingNeedsModelsChecked` (private in `AppUiState.Companion`):
    `shell.shouldShowOnboarding && OnboardingStage.entries.getOrElse(shell.preferences.onboardingStep) { OnboardingStage.WELCOME } != OnboardingStage.WELCOME`
  - Update `AppUiState.screenLoaded(shell, history, dictionary, readiness)`:
    `shell.loaded && history.loaded && dictionary.loaded && readiness.loaded && (!onboardingNeedsModelsChecked(shell) || readiness.readiness.modelsChecked)`
  - Preserves zero extra cold-start wait for established users (`!shell.shouldShowOnboarding`) and brand-new users at `WELCOME` (`step == 0` or out-of-range falling back to `WELCOME`).
- In `OnboardingPolicy.kt` & `OnboardingScreen.kt`:
  - Add pure `onboardingAllowsStepBack(step: Int, stage: OnboardingStage): Boolean`:
    `stage != OnboardingStage.WELCOME && stage >= OnboardingStage.entries.getOrElse(step) { OnboardingStage.WELCOME }`
  - In `OnboardingScreen.kt:99`: change `BackHandler(enabled = stage != OnboardingStage.WELCOME)` to `BackHandler(enabled = onboardingAllowsStepBack(step, stage))`.
  - When `stage` is a readiness fallback behind saved `step` (for example saved `PRACTICE` or `DEMO` showing `PERMISSIONS` while auto-paste reconnects, or `DOWNLOADS` if a model went missing), `BackHandler` stays disabled so Android handles Back and preserves saved `onboardingStep`. Normal stages (`stage >= saved step`, including `DOWNLOADS` advancing to `PERMISSIONS` before `onAdvance` commits) still step back one screen as before.
- In `ReadinessViewModel.kt`:
  - In `readAppReadiness()` (`ReadinessViewModel.kt:163`, below PR #699's lines 17-24, 54-63, 121-127, 158): wrap `ModelStorage.installed(context, it)` in `runCatching { ... }.getOrNull()` so an unreadable/corrupt file or directory cannot throw before `modelsChecked = true` publishes.
- In `SettingsActivity.kt`:
  - In `refreshReadiness()` (`SettingsActivity.kt:390-403`): wrap `ProviderConfigurationRepository(this@SettingsActivity).loadLocalPolishModel()` in `runCatching { ... }.getOrDefault(LocalPolishModel.S1_MINI)` so a corrupted polish preference cannot abort `refreshReadiness()` before `readAppReadiness()` publishes `modelsChecked = true`.
  - Verified all entry paths emit `modelsChecked = true`: normal start (`onResume` + `polishViewModel.settings` `STARTED` collector), split-screen `STARTED` before `onResume`, `DeviceTier.BLOCKED` (does not skip `refreshReadiness()`), empty storage (`ModelStorage.installed` returns `null` immediately), and storage/pref read failures.

### 2.2 F-05: Move Practice Admission to `LifecycleStartEffect`

- In `OnboardingScreen.kt:116-120`:
  - Replace `LifecycleResumeEffect(stage)` / `onPauseOrDispose` with `LifecycleStartEffect(stage)` / `onStopOrDispose`, matching `warmEngines()` directly above it (`OnboardingScreen.kt:109-112`), and remove the unused `LifecycleResumeEffect` import.
- In `OnboardingViewModel.kt:215-221`:
  - Update `enterPractice()` KDoc to describe `ON_START`/`ON_STOP` lifecycle and split-screen safety.
- Safety verification:
  - Translucent `VoiceInputActivity` (`Theme.EnviousWispr.Launcher`, `FLAG_NOT_FOCUSABLE`) pauses `SettingsActivity` without stopping it, so `OwnFieldAdmission.admitted` stays `PRACTICE_FIELD_ID`, `watching` stays active, and in-flight practice state survives both start and stop triggers.
  - Home, recents switch to another full-screen app, lock screen, Back to `DEMO`, or Finish setup dispatches `ON_STOP` or disposes the effect, withdrawing `PRACTICE_FIELD_ID` and refreshing the bubble.
  - Split-screen takes in another app while `SettingsActivity` stays `STARTED` remain safely excluded: `EditorTargetTracker.rememberedRejection` (`EditorTargetTracker.kt:1344-1348`) and `findFocusedEditableTarget` require `isInFocusedWindow(windowId)`, and `OnboardingViewModel.followOwner` (`OnboardingViewModel.kt:259`) accepts only `snapshot.targetFieldId == PRACTICE_FIELD_ID`.

### 2.3 F-08: Split `useMobileData()`, Per-Model Restart & Refresh, Live Connectivity Reprojection, & Conditional Button

- In `OnboardingPolicy.kt`:
  - Add pure `shouldRestartOnboardingModel(alreadyReady: Boolean, activeWorkState: WorkInfo.State?, controlState: ModelDeliveryControlState): Boolean`:
    - `alreadyReady` == `true` -> `false`
    - `controlState == ModelDeliveryControlState.ACTIVE` -> exhaustive `when (activeWorkState)` returning `false` for `RUNNING`, `ENQUEUED`, `BLOCKED`, and `true` for `SUCCEEDED`, `FAILED`, `CANCELLED`, `null`
    - Otherwise (`PAUSED`, `CANCELLED`) -> `true`
- In `ModelSetupProgress.kt`:
  - Add optional `reproject` (`Flow<Int> = flowOf(0)`) parameter to `observeSetupModelProgress(...)` and combine `(observations, verification, reproject)` ONLY in the final projection step, leaving `VerificationKey` untouched so connectivity changes reproject `workUiState` without re-hashing or invalidating `READY`.
- In `OnboardingViewModel.kt`:
  - Add a cold `networkChanges` flow backed by `ConnectivityManager.registerDefaultNetworkCallback` (`callbackFlow` emitting an incrementing counter on initial start, `onAvailable`, `onLost`, and `onCapabilitiesChanged`, unregistering in `awaitClose`, wrapped in `runCatching`, shared via `SharingStarted.WhileSubscribed(5_000)` so idle cost is zero). Pass `networkChanges` as `reproject` to `observeSetupModelProgress` for both onboarding models.
  - Replace shared `refresh = MutableStateFlow(0)` with per-model `refreshes = ModelManifest.ONBOARDING.associate { it.id to MutableStateFlow(0) }` so refreshing S1-mini never invalidates already-`READY` Parakeet's verification.
  - Update `downloadAction(block: suspend () -> Collection<ModelDescriptor>)` so only touched models have their `refreshes[model.id]` bumped.
  - Helper `isSetupModelReady(index, model)` checks `downloads.value.getOrNull(index)?.health == ModelHealth.READY || ModelStorage.installed(context, model) == model`.
  - Update `startSetup()`: enqueue (`restart = false`) and refresh only models where `!isSetupModelReady(index, model)`.
  - Update `resumeDownloads()` (no `mobileData` parameter): for each `(index, model)` in `ModelManifest.ONBOARDING`, inspect `WorkInfo` list (skipping `ModelDeliveryWorker.isRemoving`) and `ModelDeliveryControlStore`, and call `ModelDeliveryWorker.enqueueSetup(context, model, restart = true)` ONLY when `shouldRestartOnboardingModel(alreadyReady, activeWorkState, controlState)` is `true`; return only restarted models to bump their `refreshes`.
  - Add `useMobileData()`: persists `preferences.setModelDownloadsOnMobileData(true)` and calls `ModelDeliveryWorker.reapplyNetwork(context)` once (updating queued WorkManager requests in-place via `updateWork` without touching `READY` or `RUNNING` transfers), returning non-`READY` models to bump their `refreshes` so UI updates immediately.
  - Update `pauseDownloads()`: pause and return only non-`READY` models so pausing S1-mini never invalidates already-`READY` Parakeet.
- In `OnboardingScreen.kt:250`:
  - Render `"Use mobile data"` `TextButton` only when `active?.offersMobileData == true`, invoking `model.useMobileData()`, matching `OnboardingScreen.kt:188`, `ModelCards.kt:112`, and `SpeechEngineCard.kt:242`.

### 2.4 F-10: Unambiguous Post-Answer Permanent-Denial Recovery

- New internal file `app/src/main/java/com/envi/wispr/ui/PermissionRecoveryPolicy.kt`:
  - `PermissionRequestAction`: `ALREADY_GRANTED`, `REQUEST_SYSTEM_PROMPT`, `OPEN_APP_INFO`.
  - `decidePermissionRequest(granted: Boolean, permanentlyDenied: Boolean, shouldShowRationale: Boolean): PermissionRequestAction`:
    - `granted` -> `ALREADY_GRANTED`
    - `permanentlyDenied && !shouldShowRationale` -> `OPEN_APP_INFO`
    - else -> `REQUEST_SYSTEM_PROMPT`
  - `nextPermanentlyDenied(previouslyDenied: Boolean, granted: Boolean, rationaleBefore: Boolean, rationaleAfter: Boolean): Boolean`:
    - `granted` -> `false` (Allow / "Only this time" / Settings grant always clears)
    - `rationaleAfter` -> `false` (1st explicit "Don't allow", or dismissal when rationale was already true: Android still shows the native dialog)
    - `rationaleBefore` -> `true` (observed `rationale == true -> false` with `granted == false`: Android 13+ 2nd explicit "Don't allow" permanent denial)
    - else -> `previouslyDenied` (any number of Back/swipe dismissals with `false -> false` keeps `false` and never locks out the native prompt)
  - `shouldOfferAppInfoDialog(granted: Boolean, rationaleBefore: Boolean, rationaleAfter: Boolean): Boolean`: `!granted && !rationaleBefore && !rationaleAfter` (offers a non-destructive `"Open App info"` dialog on ambiguous silent denials such as pre-upgrade permanent denial while keeping `permanentlyDenied = false` so dismissed prompts still open Android's native dialog on subsequent Grant taps).
  - `PermissionRecoveryStore`: thin wrapper over `SharedPreferences("permission_requests", MODE_PRIVATE)` storing a boolean under `"permanently_denied:$permission"` and ignoring/removing the legacy bare `"$permission"` key on write/clear so upgraded installs whose legacy `true` came from a prior grant heal automatically.
- In `SettingsActivity.kt` (zero overlap with PR #700 lines 20-31/346-352, PR #712 lines 112-117/291, or `SettingsPages.kt` PRs #699/#715):
  - Keep `pendingPermissionRationale` (`MutableMap<String, Boolean>`) saved/restored in `onSaveInstanceState` / `onCreate` (around lines 142 and 362) so rotation or process death while the system permission dialog is open preserves `rationaleBefore`.
  - Update `microphonePermission` and `notificationPermission` callbacks (lines 97-107) to route through `onPermissionResult(permission, granted)`: reads `rationaleBefore = pendingPermissionRationale.remove(permission) ?: false`, computes `nextPermanentlyDenied(...)` against `shouldShowRequestPermissionRationale(permission)` (`rationaleAfter`), persists via `PermissionRecoveryStore`, and calls `readinessViewModel.refreshPermissions()`.
  - Update `requestPermissionWithRecovery(permission, request)` (lines 379-388) to dispatch exhaustively on `decidePermissionRequest(...)`:
    - `ALREADY_GRANTED`: clear store for `permission`, call `readinessViewModel.refreshPermissions()`.
    - `OPEN_APP_INFO`: `openAppInfo()`.
    - `REQUEST_SYSTEM_PROMPT`: record `pendingPermissionRationale[permission] = rationale`, launch `request(permission)` with zero premature persistence before the user answers.
  - In `refreshReadiness()`: call `clearGrantedPermissionRecovery()` to clear `RECORD_AUDIO` and `POST_NOTIFICATIONS` in `PermissionRecoveryStore` whenever currently `PERMISSION_GRANTED` (catches grants made in App Info / Android Settings so a later revocation or one-time expiry gets the native 1-tap dialog).

### 2.5 F-11: Consolidate `AccessibilityGuideActivity` Refresh on `AutoPasteReadiness.observe`

- In `AccessibilityGuideActivity.kt`:
  - Add private `applyAvailability(current: AutoPasteAvailability): Boolean` that sets `entry = current`, calls `complete()` if `current == AutoPasteAvailability.LIVE`, and returns whether completed.
  - In `onCreate()`: call `if (applyAvailability(availability())) return`; inside `repeatOnLifecycle(Lifecycle.State.STARTED)`, collect `AutoPasteReadiness.observe(permission = AccessibilityPermission.changes(applicationContext).map { AccessibilityPermissionCheck.of(AccessibilityPermission.isGranted(applicationContext)) }, lifecycle = PasteAccessibilityService.lifecycle.current)` and call `applyAvailability(it)` on every emission (covers permission toggles, binding changes, and async `loadStopMarker()` completion even while floating in PiP).
  - In `onResume()`: keep immediate synchronous check `if (!applyAvailability(availability())) phase = GuidePhase.returned(phase)`.
  - Override `onNewIntent(intent: Intent)`: `super.onNewIntent(intent); setIntent(intent); applyAvailability(availability())` (keeps `intent` current and refreshes immediately even if `singleTask` re-enters while already `STARTED` with a refused `ContentObserver` registration).
  - In `AccessibilityGuide`: key `step` on `entry` (`remember(entry) { mutableIntStateOf(0) }`) and `LaunchedEffect(owner, paused, entry)` so instructions and step index reset cleanly whenever `entry` changes between non-`LIVE` states.

## 3. Async Edge-Case Enumeration

| Operation | Interrupted | Deleted / Destroyed | Mutated | Concurrent | Absent | Stale |
|---|---|---|---|---|---|---|
| `refreshReadiness()` (F-04) | Cancelled on activity destroy; next `onResume()`/`STARTED` starts fresh check | `ReadinessViewModel` outlives config change; `modelsChecked` stays `true` once set | Selected polish model changes -> `polishViewModel.settings` triggers new generation | `modelReadinessGeneration` ensures latest snapshot wins; both set `modelsChecked = true` | Empty dir / missing prefs -> `runCatching` defaults to `false`/`S1_MINI` and emits `modelsChecked = true` | `withVerifiedModels` preserves newer permission facts |
| `enterPractice` / `leavePractice` (F-05) | `VoiceInputActivity` pauses without stopping -> admission stays live; Home/App switch stops -> withdrawn | `onCleared` calls `leavePractice()` | `stage` leaves `PRACTICE` -> `LifecycleStartEffect(stage)` disposes old effect and withdraws | Split-screen take in another app -> unfocused window + `targetFieldId != PRACTICE_FIELD_ID` rejects | `OwnFieldAdmission.withdraw` checks `admittedViewId == viewId` | Old takes remain in `PracticeTakeTracker`; `leavePractice` clears visible in-flight take |
| `resumeDownloads` / `useMobileData` / `networkChanges` (F-08) | `CancellationException` rethrown; `networkChanges` unregisters callback in `awaitClose` | Removal work in progress (`isRemoving`) -> skipped | Work transitions `ENQUEUED -> RUNNING` before `reapplyNetwork` -> `reapplyNetwork` no-ops safely; Wi-Fi drop reprojects without changing `VerificationKey` | `alreadyReady` checked against UI state + `ModelStorage.installed`; per-model `refreshes` never touch untouched models | Missing work info -> `activeWorkState = null` -> restart allowed; missing `ConnectivityManager` -> `callbackFlow` emits initial tick only | `installed(context, model) == model` rejects stale previous revisions |
| Permission recovery (F-10) | Process death / rotation before dialog answers -> nothing prematurely written; `onSaveInstanceState` keeps `rationaleBefore` | Legacy bare boolean key removed on write/clear | Granted in App Info -> `refreshReadiness()` clears flag to `false` | Distinct keys per permission (`RECORD_AUDIO`, `POST_NOTIFICATIONS`) | Missing key defaults to `false` | Always re-checks live `checkSelfPermission` and `shouldShowRequestPermissionRationale` before acting |
| `AccessibilityGuideActivity` refresh (F-11) | `repeatOnLifecycle(STARTED)` cancels `AutoPasteReadiness.observe` on stop and re-subscribes on start | `phase == Complete` makes `complete()` idempotent | State changes while in PiP or background -> `AutoPasteReadiness.observe`, `onNewIntent`, and `onResume` all call `applyAvailability` | Main-thread Compose snapshot state `entry` + `phase` | `StopMarkerState.Loading` -> `NOT_PERMITTED`, then updates automatically when `loadStopMarker` publishes | `onNewIntent` updates `intent` and `entry` immediately even if already resumed |

## 4. Matrix Checks

### 4.1 F-04: `AppUiState.screenLoaded` & `onboardingAllowsStepBack` Matrix
- `screenLoaded`:
  - `shouldShowOnboarding = false` (complete or dismissed) x `modelsChecked in {false, true}` -> `true` (once all four `loaded` flags are `true`).
  - `shouldShowOnboarding = true` x `step == 0 (WELCOME)` or out-of-range -> `true` regardless of `modelsChecked`.
  - `shouldShowOnboarding = true` x `step in {1 (DOWNLOADS), 2 (PERMISSIONS), 3 (DEMO), 4 (PRACTICE)}` x `modelsChecked == false` -> `false`.
  - `shouldShowOnboarding = true` x `step in {1, 2, 3, 4}` x `modelsChecked == true` -> `true`.
- `onboardingAllowsStepBack(step, stage)`:
  - `stage == WELCOME` -> `false`.
  - `stage < saved step` (readiness fallback: saved `PRACTICE`/`DEMO` showing `PERMISSIONS` or `DOWNLOADS`; saved `PERMISSIONS` showing `DOWNLOADS`) -> `false` (Android handles Back, saved step preserved).
  - `stage >= saved step` and `stage != WELCOME` (normal screen or `DOWNLOADS -> PERMISSIONS` auto-advance before write commits) -> `true`.

### 4.2 F-08: `shouldRestartOnboardingModel` Matrix
- `alreadyReady = true` x any `(workState, control)` -> `false`.
- `alreadyReady = false` x `control = ACTIVE` x `{RUNNING, ENQUEUED, BLOCKED}` -> `false`.
- `alreadyReady = false` x `control = ACTIVE` x `{null, SUCCEEDED, FAILED, CANCELLED}` -> `true`.
- `alreadyReady = false` x `control in {PAUSED, CANCELLED}` x any `workState` -> `true`.

### 4.3 F-10: `PermissionRecoveryPolicy.kt` Matrix
- `decidePermissionRequest(granted, permanentlyDenied, shouldShowRationale)`:
  - `granted = true` -> `ALREADY_GRANTED`.
  - `granted = false, permanentlyDenied = true, shouldShowRationale = false` -> `OPEN_APP_INFO`.
  - all other `granted = false` cells -> `REQUEST_SYSTEM_PROMPT`.
- `nextPermanentlyDenied(previouslyDenied, granted, rationaleBefore, rationaleAfter)`:
  - `granted = true` -> `false` (from any `previouslyDenied`).
  - `granted = false, rationaleAfter = true` -> `false` (1st explicit denial, or dismissal after 1st denial).
  - `granted = false, rationaleBefore = true, rationaleAfter = false` -> `true` (2nd explicit denial).
  - `granted = false, rationaleBefore = false, rationaleAfter = false` -> `previouslyDenied` (any number of Back/swipe dismissals keeps `false`; already-permanent keeps `true`).

## 5. Production File Scope (§10)

Modified production files (8):
1. `app/src/main/java/com/envi/wispr/ui/AppUiState.kt`
2. `app/src/main/java/com/envi/wispr/ui/ReadinessViewModel.kt`
3. `app/src/main/java/com/envi/wispr/ui/OnboardingScreen.kt`
4. `app/src/main/java/com/envi/wispr/ui/OnboardingViewModel.kt`
5. `app/src/main/java/com/envi/wispr/ui/OnboardingPolicy.kt`
6. `app/src/main/java/com/envi/wispr/ui/ModelSetupProgress.kt`
7. `app/src/main/java/com/envi/wispr/ui/SettingsActivity.kt`
8. `app/src/main/java/com/envi/wispr/ui/AccessibilityGuideActivity.kt`

New production file (1):
9. `app/src/main/java/com/envi/wispr/ui/PermissionRecoveryPolicy.kt`

Explicitly untouched (owned by PR #705 / `fix-delivery-alerts` / PR #699 / PR #715):
- `ModelDeliveryWorker.kt`
- `ModelDeliveryNotification.kt`
- `ModelDelivery.kt`
- `SettingsPages.kt`

## 6. Verification & Test Plan

1. **Unit tests (Product Outcome + Drift Guards):**
   - `AppUiStateTest.kt`: verify `screenLoaded` / `loading` holds restored onboarding steps (`DOWNLOADS`, `PERMISSIONS`, `DEMO`, `PRACTICE`) until `modelsChecked == true`, never holds `WELCOME` or established/dismissed users, and handles out-of-range steps safely.
   - `OnboardingPolicyTest.kt`: verify `onboardingAllowsStepBack` (readiness fallbacks preserve saved `PRACTICE`/`DEMO`/`PERMISSIONS`, normal stages step back) and full `shouldRestartOnboardingModel` matrix.
   - `ModelSetupProgressTest.kt`: verify `reproject` ticks re-invoke `project` (updating `offersMobileData` on connectivity change) without re-invoking `verify` or invalidating `READY`.
   - `OnboardingWiringTest.kt`: verify `OnboardingScreen` binds `enterPractice`/`leavePractice` to `LifecycleStartEffect` (not `LifecycleResumeEffect`), gates `BackHandler` on `onboardingAllowsStepBack`, gates `"Use mobile data"` on `active?.offersMobileData == true` wired to `useMobileData()`, and `OnboardingViewModel` uses per-model refresh counters + `reapplyNetwork` + `ConnectivityManager` default-network callback.
   - `PermissionRecoveryPolicyTest.kt` (new): verify full `decidePermissionRequest` and `nextPermanentlyDenied` matrices plus `PermissionRecoveryStore` round-trip, grant reset, repeated Back-dismissal survival (2+ dismissals keep native prompt), 2-denial App Info recovery, and legacy bare-boolean cleanup.
   - `AccessibilityGuidePhaseTest.kt`: verify `AccessibilityGuideActivity` uses `AutoPasteReadiness.observe`, refreshes `entry` in `onResume()` and `onNewIntent()`, and resets `step` on `entry` change.
2. **Instrumented layout test & emulator UAT handoff:**
   - Update `OnboardingLayoutDeviceTest.kt`: fix `modelsReady` (`speechEnginesReady = setOf(SpeechEngine.PARAKEET), modelsChecked = true`) so Permissions/Demo/Practice layout tests actually exercise their target stages, and update line 125 for conditional `"Use mobile data"` visibility.
   - Run `./gradlew :app:compileDebugAndroidTestKotlin`.
   - In the `@uat-verifier` emulator handoff, require executing and recording receipts for all four real device/emulator flows:
     - **Layout suite:** Run `OnboardingLayoutDeviceTest` on emulator.
     - **F-04 Back fallback preservation:** With `PRACTICE` saved and `PERMISSIONS` shown as a readiness fallback (models verified, auto-paste not yet `LIVE`), press Android Back, restore auto-paste to `LIVE`, and reopen the app to confirm `PRACTICE` returns intact.
     - **F-05 Practice take via `VoiceInputActivity`:** Open the real onboarding `PRACTICE` screen, start and stop a take through `VoiceInputActivity`, and confirm text lands in `PRACTICE_FIELD_ID` and the lesson advances. Record the physical Samsung side-button (`ACTION_ASSIST`) validation separately for Rung 2 founder phone pass.
     - **F-08 Live Wi-Fi-to-cellular button & in-place `WorkManager` update:** With a Wi-Fi-only setup request held in `ENQUEUED`, switch from Wi-Fi to cellular and confirm `"Use mobile data"` appears while the request remains `ENQUEUED`; tap `"Use mobile data"` and verify the same WorkManager request ID becomes eligible on cellular without replacing already-`READY` models.
     - **F-10 Real Android 13+ permission prompts:** On a disposable Android 13+ emulator install, dismiss the Notifications prompt twice and verify the third Grant still opens the native prompt; explicitly deny twice ("Don't allow" twice) and verify the next Grant opens App Info; Grant Microphone "Only this time", let Android expire the one-time grant, then verify the next Grant opens the native prompt.
     - **F-11 Accessibility guide re-entry:** With `AccessibilityGuideActivity` alive, change auto-paste state across non-`LIVE` states and confirm instructions refresh on re-entry / live observation and auto-complete on `LIVE`.
3. **Gates:**
   - `scripts/measure-tests.sh` (`0` failures, `0` errors, `0` skips).
   - `scripts/check-visibility.py` (clean).
   - `scripts/check-cited-symbols.py` (clean).
   - Codex Plan Review + Code Review (`codex-verdict --require-clean --require-committed`).
   - Open unmerged PR with `closingIssuesReferences: []`, hand off to `@uat-verifier`, then report `@coordinator [done]` once `[verified]`.
