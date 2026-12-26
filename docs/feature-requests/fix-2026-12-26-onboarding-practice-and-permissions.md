# Audit P1 F-04 & F-05, P2 F-08, F-10 & F-11: Onboarding Cold-Start Gate, Practice Admission Lifecycle, Download Resume, Permission Recovery & Accessibility Guide Refresh (2026-12-26)

GitHub issue: none (verified audit findings F-04, F-05, F-08, F-10, and F-11 from `native-onboarding-audit.md` in `20261226-123823-android-5h-swarm-sprint-ac86`). Tier: MEDIUM. Status: APPROVED (founder autopilot 2026-12-26).

## Preface: Lane and Hardware UAT Declaration

**Lane:** Code
mixed_pr: true

Detected lanes: `Code` (`app/**`) and `Docs/dev-tooling` (this plan). Obligations: `tests`, `codex-review`, `cited-symbols`, `visibility`, plus `hardware-uat` handled/skipped per below (UI, lifecycle, permission-prompt recovery, and onboarding flow only; zero changes to capture, ASR, polish, or insertion engines).

**PAR rows closed:** none.

**Hardware UAT:** N for automated heart-path pipeline changes (capture, ASR, polish, and `EditorTargetTracker` / `PasteAccessibilityService` insertion code are untouched). Emulator/Compose verification covers `OnboardingScreen`, `AppUiState`, and layout checks via `@uat-verifier`; real Samsung side-button (`ACTION_ASSIST`) practice dictation on the physical Galaxy S26 remains Rung 2 founder phone pass.

**Google Flow / generated media:** Left out; this change fixes onboarding state, lifecycle, download controls, permission recovery, and accessibility-guide refresh with no new visual assets or animations.

**Consolidation:** No new central coordinator or second state home. `AppUiState.screenLoaded` stays the single root loading gate; `OnboardingPolicy.kt` owns the pure per-model download resume rule; a small `PermissionRecoveryPolicy` (proposed) in `ui/` owns the pure permission-recovery state machine used by `SettingsActivity`; `AccessibilityGuideActivity` refreshes its own `entry` from `AutoPasteReadiness`.

## Preface: User Rubric

1. **Who is this user in this moment?**
   - **Cold-start onboarding user (F-04):** A new user who finished downloading models and reached Permissions, Demo, or Practice, left for Android Accessibility Settings, and returned after Android killed the backgrounded process.
   - **Side-button / QS-tile / bubble-fallback Practice user (F-05):** A new user on the Onboarding Practice step who starts or stops practice dictation via the Samsung side button, Quick Settings tile, or Android 14+ bubble fallback (`VoiceInputActivity`).
   - **Partial-download / cellular onboarding user (F-08):** A user whose Parakeet download is already `READY` while S1-mini is paused, failed, or waiting for Wi-Fi, or a user downloading on Wi-Fi who sees the Downloads footer.
   - **One-time or revoked permission user (F-10):** A user who chose "Only this time" for Microphone (later expired), dismissed the first system permission dialog with Back, or revoked a permission in Android Settings, then taps Grant.
   - **Accessibility recovery user (F-11):** A user whose `AccessibilityGuideActivity` (`singleTask`) stays alive while auto-paste transitions between non-`LIVE` states (for example `NOT_PERMITTED` to `PERMITTED_NOT_RUNNING` or `SWITCHED_OFF_UNEXPECTEDLY`).
2. **What do they see today?**
   - F-04: Returning to onboarding flashes `DOWNLOADS` for 1.5 to 5 s while models hash; pressing Back during that flash permanently resets `onboardingStep` to `WELCOME`.
   - F-05: Starting or stopping Practice through `VoiceInputActivity` pauses `SettingsActivity`, withdraws `PRACTICE_FIELD_ID`, breaks pinning, and leaves Practice stuck on "Try your first dictation."
   - F-08: Tapping Resume/Retry/Use mobile data replaces already-`READY` Parakeet (`ExistingWorkPolicy.REPLACE`) and invalidates its verification via shared `refresh`, snapping the screen back to Card 0 and re-hashing 668 MB; "Use mobile data" shows unconditionally even during an active Wi-Fi download and restarts active transfers.
   - F-10: Tapping Grant skips Android's 1-tap permission dialog and kicks the user straight to App Info because `permission_requests` was written `true` before the user answered and never cleared on grant.
   - F-11: Re-entering `AccessibilityGuideActivity` continues showing the initial `entry` steps captured in `onCreate()` instead of updated reconnect or turn-back-on instructions.
3. **What do they see after?**
   - F-04: Restored onboarding stages past `WELCOME` stay on "Preparing EnviousWispr" until `readiness.readiness.modelsChecked` is `true`, then open directly on the restored stage with no `DOWNLOADS` flash and no Back wipe. Established users and `WELCOME` users see zero added cold-start wait.
   - F-05: `VoiceInputActivity` pauses `SettingsActivity` without stopping it, so `PRACTICE_FIELD_ID` stays admitted and practice tracking survives side-button, QS-tile, and fallback-bubble takes while split-screen and background takes remain excluded.
   - F-08: `resumeDownloads` skips already-`READY` and actively `RUNNING` models, uses `ModelDeliveryWorker.reapplyNetwork` for already-`ENQUEUED` models when enabling mobile data, keeps per-model refresh counters so already-`READY` Parakeet never flashes "Checking" or snaps back to Card 0, and shows "Use mobile data" only when `active?.offersMobileData == true`.
   - F-10: Permission recovery tracks real post-prompt outcomes, clears on grant (in both prompt callbacks and `refreshReadiness()`), preserves the 1-tap native dialog after one-time expiry, Settings revocation, or first Back dismissal, and routes to App Info only when genuinely permanently denied.
   - F-11: `AccessibilityGuideActivity` refreshes `entry` in `onResume()`, `onNewIntent()`, and while `STARTED` on `PasteAccessibilityService.lifecycle.current` and `AccessibilityPermission.changes`, immediately completing if `LIVE` or updating instructions and resetting step index cleanly when non-`LIVE` state changes.

### Cross-Persona Check

- **Established user (`onboardingComplete = true`):** `AppUiState.screenLoaded` does not wait for `modelsChecked`, so History cold-start latency is unchanged and `PlayReviewPrompt` waits on the same condition as before.
- **Blocked-tier device (`DeviceTier.BLOCKED`):** `SettingsActivity.refreshReadiness()` still runs `readAppReadiness()` and emits `modelsChecked = true` (even on empty/unreadable model folders), so `screenLoaded` never wedges and `UnsupportedPhoneScreen` always renders.
- **Split-screen / multi-window user on Practice:** `EditorTargetTracker.isInFocusedWindow` rejects our unfocused Practice window when another pane has focus, and `OnboardingViewModel.followOwner` accepts only snapshots with `snapshot.targetFieldId == PRACTICE_FIELD_ID`.
- **TalkBack / reduced motion / short viewport:** No layout or semantics regression; `"Use mobile data"` only renders when actionable (`active?.offersMobileData == true`), matching `ModelCards` and `SpeechEngineCard`.

## 0. TL;DR

Fix all five verified onboarding/permission audit findings across `AppUiState.kt`, `ReadinessViewModel.kt`, `OnboardingScreen.kt`, `OnboardingViewModel.kt`, `OnboardingPolicy.kt`, `PermissionRecoveryPolicy.kt` (proposed), `SettingsActivity.kt`, and `AccessibilityGuideActivity.kt`, without touching `ModelDeliveryWorker.kt`, `ModelDeliveryNotification.kt`, or `ModelDelivery.kt` (owned by PR #705 and `fix-delivery-alerts`) and without overlapping PR #699, PR #700, or PR #712 hunks.

## 1. Problem & Verified Root Causes

All five findings are re-verified on `origin/main` (`1d96cc53`):

1. **F-04 (P1):** `AppUiState.screenLoaded` (`AppUiState.kt:42-47`) checks `shell.loaded && history.loaded && dictionary.loaded && readiness.loaded` without checking `readiness.readiness.modelsChecked`. On cold start after process death, `ReadinessViewModel.state` emits `loaded = true` with `modelsChecked = false` and `speechEnginesReady = emptySet()`, `onboardingPolishModelReady = false` while `SettingsActivity.refreshReadiness()` hashes ~1.15 GB on `Dispatchers.IO`. For restored onboarding users at `PERMISSIONS`/`DEMO`/`PRACTICE`, `onboardingStage()` (`OnboardingPolicy.kt:414`) forces `OnboardingStage.DOWNLOADS`; pressing Back during the flash writes `onboardingStep = 0` (`OnboardingScreen.kt:99-107`). In addition, `readAppReadiness()` (`ReadinessViewModel.kt:163`) and `refreshReadiness()` (`SettingsActivity.kt:394`) lack `runCatching` around `ModelStorage.installed` / `loadLocalPolishModel()`, which could abort before publishing `modelsChecked = true`.
2. **F-05 (P1):** `OnboardingScreen.kt:116-120` binds `model.enterPractice()` / `model.leavePractice()` to `LifecycleResumeEffect(stage)` (`ON_PAUSE`). Launching translucent `VoiceInputActivity` (side button, QS tile, or bubble fallback) pauses `SettingsActivity` synchronously before `VoiceInputActivity.onCreate()` dispatches `DictationSessionService.sendCommand()`, withdrawing `PRACTICE_FIELD_ID` from `OwnFieldAdmission` and cancelling `watching` / clearing practice UI state right before `EditorTargetTracker.pinTarget()` runs.
3. **F-08 (P2):**
   - `OnboardingViewModel.resumeDownloads()` (`OnboardingViewModel.kt:146-150`) runs `ModelDeliveryWorker.enqueueSetup(context, it, restart = true)` (`ExistingWorkPolicy.REPLACE`) across all `ModelManifest.ONBOARDING` models, replacing already-`READY` Parakeet and active `RUNNING` transfers.
   - `OnboardingViewModel.startSetup()` (`OnboardingViewModel.kt:141`) enqueues `ModelManifest.ONBOARDING` with `KEEP`, which re-enqueues even after a finished `SUCCEEDED` work if a user backed out to `WELCOME` and tapped Get Started again.
   - `OnboardingViewModel` shares a single `refresh = MutableStateFlow(0)` (`OnboardingViewModel.kt:67, 163`) across both `parakeet` and `s1` flows in `observeSetupModelProgress`, so ANY `downloadAction` (`resumeDownloads`, `pauseDownloads`) bumps `generation` for already-`READY` Parakeet, immediately flipping `downloads[0].health` from `READY` to `NOT_READY` ("Checking"), snapping `OnboardingScreen.kt:169` back to Card 0, and re-hashing 668 MB!
   - `OnboardingScreen.kt:250` displays `"Use mobile data"` unconditionally regardless of `active?.offersMobileData`, letting users interrupt active Wi-Fi transfers instead of showing it only when waiting for Wi-Fi and updating queued work via `ModelDeliveryWorker.reapplyNetwork(context)`.
4. **F-10 (P2):** `SettingsActivity.requestPermissionWithRecovery()` (`SettingsActivity.kt:379-388`) writes `permission_requests[permission] = true` BEFORE launching the prompt and `microphonePermission`/`notificationPermission` callbacks (`SettingsActivity.kt:97-107`) never clear it on grant. On Android 13+, `shouldShowRequestPermissionRationale()` is `false` after one-time grant expiry, Settings revocation, or first Back dismissal, causing premature redirect to App Info instead of showing Android's 1-tap dialog.
5. **F-11 (P2):** `AccessibilityGuideActivity` (`app/src/main/AndroidManifest.xml:44`, `singleTask`) sets `entry = availability()` only in `onCreate()` (`AccessibilityGuideActivity.kt:55`), never refreshes it in `onResume()` (`AccessibilityGuideActivity.kt:132-135`), does not override `onNewIntent()`, and observes only `PasteAccessibilityService.isBound` (missing `loadStopMarker()` completion and `AccessibilityPermission.changes` updates while alive/in PiP).

## 2. Design Details

### 2.1 F-04: Gate Restored Onboarding Steps on `modelsChecked` & Guarantee Non-Wedging Emission

- In `AppUiState.kt`:
  - Add helper `onboardingNeedsModelsChecked` (proposed) (private in `AppUiState.Companion`):
    `shell.shouldShowOnboarding && OnboardingStage.entries.getOrElse(shell.preferences.onboardingStep) { OnboardingStage.WELCOME } != OnboardingStage.WELCOME`
  - Update `AppUiState.screenLoaded(shell, history, dictionary, readiness)`:
    `shell.loaded && history.loaded && dictionary.loaded && readiness.loaded && (!onboardingNeedsModelsChecked(shell) || readiness.readiness.modelsChecked)`
  - Preserves zero extra cold-start wait for established users (`!shell.shouldShowOnboarding`) and brand-new users at `WELCOME` (`step == 0` or out-of-range falling back to `WELCOME`).
  - Restored users at `DOWNLOADS` (1), `PERMISSIONS` (2), `DEMO` (3), or `PRACTICE` (4) stay on `"Preparing EnviousWispr"` until `modelsChecked == true`, eliminating the `DOWNLOADS` flash and Back progress wipe by construction (close the window, never handle it).
- In `ReadinessViewModel.kt`:
  - In `readAppReadiness()` (`ReadinessViewModel.kt:163`, below PR #699's lines 17-24, 54-63, 121-127, 158): wrap `ModelStorage.installed(context, it)` in `runCatching { ... }.getOrNull()` so an unreadable/corrupt file or directory cannot throw and prevent `modelsChecked = true` from publishing.
- In `SettingsActivity.kt`:
  - In `refreshReadiness()` (`SettingsActivity.kt:390-403`): wrap `ProviderConfigurationRepository(this@SettingsActivity).loadLocalPolishModel()` in `runCatching { ... }.getOrDefault(LocalPolishModel.S1_MINI)` so a corrupted polish preference cannot abort `refreshReadiness()` before `readAppReadiness()` publishes `modelsChecked = true`.
  - Verified all entry paths emit `modelsChecked = true`: normal start (`onResume` + `polishViewModel.settings` `STARTED` collector), split-screen `STARTED` before `onResume` (`polishViewModel.settings` collector), `DeviceTier.BLOCKED` (does not skip `refreshReadiness()`), empty storage (`ModelStorage.installed` returns `null` immediately), and storage/pref read failures (caught and defaulted, still returns `modelsChecked = true`).

### 2.2 F-05: Move Practice Admission to `LifecycleStartEffect`

- In `OnboardingScreen.kt:116-120`:
  - Replace `LifecycleResumeEffect(stage)` / `onPauseOrDispose` with `LifecycleStartEffect(stage)` / `onStopOrDispose`, matching `warmEngines()` directly above it (`OnboardingScreen.kt:109-112`), and remove the unused `LifecycleResumeEffect` import.
- In `OnboardingViewModel.kt:215-221`:
  - Update `enterPractice()` KDoc to describe `ON_START`/`ON_STOP` lifecycle and split-screen safety.
- Safety verification:
  - Translucent `VoiceInputActivity` (`Theme.EnviousWispr.Launcher`, `FLAG_NOT_FOCUSABLE`) pauses `SettingsActivity` without stopping it, so `OwnFieldAdmission.admitted` stays `PRACTICE_FIELD_ID`, `watching` stays active, and in-flight practice state survives both start and stop triggers.
  - Home, recents switch to another full-screen app, lock screen, Back to `DEMO`, or Finish setup dispatches `ON_STOP` or disposes the effect, withdrawing `PRACTICE_FIELD_ID` and refreshing the bubble.
  - Split-screen takes in another app while `SettingsActivity` stays `STARTED` remain safely excluded: `EditorTargetTracker.rememberedRejection` (`EditorTargetTracker.kt:1344-1348`) and `findFocusedEditableTarget` require `isInFocusedWindow(windowId)`, and `OnboardingViewModel.followOwner` (`OnboardingViewModel.kt:259`) accepts only `snapshot.targetFieldId == PRACTICE_FIELD_ID`.

### 2.3 F-08: Per-Model Setup Resume Policy, Per-Model Refresh & Conditional "Use mobile data"

- In `OnboardingPolicy.kt`:
  - Add `OnboardingModelResumeAction` (proposed) (`SKIP`, `REAPPLY_NETWORK` (proposed), `RESTART`) and pure `onboardingModelResumeAction` (proposed)(`alreadyReady` (proposed), activeWorkState, controlState, mobileData):
    - `alreadyReady` == `true` -> `SKIP`
    - `controlState == ACTIVE && activeWorkState == RUNNING` -> `SKIP` (never interrupt active Wi-Fi or cellular download)
    - `controlState == ACTIVE && activeWorkState in {ENQUEUED, BLOCKED}` -> `REAPPLY_NETWORK` when `mobileData != null`, else `SKIP`
    - Otherwise (`PAUSED`, `CANCELLED`, or no active work: `null`/`SUCCEEDED`/`FAILED`/`CANCELLED`) -> `RESTART`
  - Uses exhaustive `when` over `WorkInfo.State?` (no `else`) to satisfy `check-visibility.py` and compiler exhaustiveness.
- In `OnboardingViewModel.kt`:
  - Replace shared `refresh = MutableStateFlow(0)` with per-model `refreshes = ModelManifest.ONBOARDING.associate { it.id to MutableStateFlow(0) }` so refreshing S1-mini never invalidates already-`READY` Parakeet's verification in `observeSetupModelProgress`.
  - Update `downloadAction(block: suspend () -> Collection<ModelDescriptor>)` so only touched models have their `refreshes[model.id]` bumped.
  - Helper `isSetupModelReady(index, model)` checks `downloads.value.getOrNull(index)?.health == ModelHealth.READY || ModelStorage.installed(context, model) == model` (0 ms when already `READY` in UI state; authoritative cached disk check when `downloads` has not emitted yet; still returns `false` for stale previous revisions).
  - Update `startSetup()`: enqueue (`restart = false`) and refresh only models where `!isSetupModelReady(index, model)`.
  - Update `resumeDownloads(mobileData: Boolean? = null)`:
    1. If `mobileData != null`, persist `preferences.setModelDownloadsOnMobileData(mobileData)`.
    2. For each `(index, model)` in `ModelManifest.ONBOARDING`:
       - Compute `alreadyReady = isSetupModelReady(index, model)`.
       - Query `work.getWorkInfosForUniqueWork(ModelDeliveryWorker.downloadWorkName(model)).get()`. If any info satisfies `ModelDeliveryWorker.isRemoving(it)`, skip it.
       - Read `activeWorkState = infos.firstOrNull { !it.state.isFinished }?.state` and `controlState = ModelDeliveryControlStore(ModelStorage.root(context)).read(model)`.
       - Dispatch exhaustively on `onboardingModelResumeAction(alreadyReady, activeWorkState, controlState, mobileData)`:
         - `SKIP`: do nothing (do not refresh).
         - `REAPPLY_NETWORK`: mark `needsReapply` (proposed) `= true`, add `model` to `touched`.
         - `RESTART`: call `ModelDeliveryWorker.enqueueSetup(context, model, restart = true)`, add `model` to `touched`.
    3. If `needsReapply`, call `ModelDeliveryWorker.reapplyNetwork(context)` once (updates queued constraints in-place without cancelling active transfers).
    4. Return `touched` so only touched models increment `refreshes`.
  - Update `pauseDownloads()`: pause and return only non-`READY` models so pausing S1-mini never invalidates already-`READY` Parakeet.
- In `OnboardingScreen.kt:250`:
  - Render `"Use mobile data"` `TextButton` only when `active?.offersMobileData == true` (matching `OnboardingScreen.kt:188`, `ModelCards.kt:112`, `SpeechEngineCard.kt:242`).
- In `OnboardingLayoutDeviceTest.kt:125`:
  - Update `welcomeAndDownloadsKeepTheirFootersReachableAndResetStageScrolling` so it no longer asserts `"Use mobile data"` unconditionally when no download is waiting for Wi-Fi (asserting the primary footer action is displayed and `"Use mobile data"` does not exist when not waiting for Wi-Fi).

### 2.4 F-10: Post-Answer Permission Recovery State Machine

- New internal file `app/src/main/java/com/envi/wispr/ui/PermissionRecoveryPolicy.kt`:
  - `PermissionRecoveryState` (proposed): `PROMPT`, `DISMISSED_ONCE` (proposed), `APP_INFO` (proposed).
  - `PermissionRequestAction` (proposed): `ALREADY_GRANTED` (proposed), `REQUEST_SYSTEM_PROMPT` (proposed), `OPEN_APP_INFO` (proposed).
  - `decidePermissionRequest` (proposed)(granted, state, shouldShowRationale):
    - `granted` -> `ALREADY_GRANTED`
    - `state == APP_INFO && !shouldShowRationale` -> `OPEN_APP_INFO`
    - else -> `REQUEST_SYSTEM_PROMPT`
  - `nextPermissionRecoveryState` (proposed)(previous, granted, `rationaleBefore` (proposed), `rationaleAfter` (proposed)):
    - `granted` -> `PROMPT`
    - `rationaleAfter` -> `PROMPT` (1st explicit "Don't allow": Android still shows the dialog)
    - `rationaleBefore` -> `APP_INFO` (transitioned from `rationale == true` to `false`: 2nd explicit "Don't allow" = permanently denied)
    - `previous == DISMISSED_ONCE` -> `APP_INFO` (2nd consecutive silent/Back denial or OEM 1-strike auto-denial)
    - else -> `DISMISSED_ONCE` (1st Back/outside dismissal: next Grant still tries native 1-tap dialog!)
  - `PermissionRecoveryStore` (proposed): thin wrapper over `SharedPreferences("permission_requests", MODE_PRIVATE)` using key `"state:$permission"` (string enum name; unknown/missing decodes to `PROMPT`) and removing legacy bare `"$permission"` boolean key on write/clear so upgraded installs whose legacy `true` came from a prior grant heal automatically.
- In `SettingsActivity.kt` (zero overlap with PR #700 lines 20-31/346-352 or PR #712 lines 112-117/291):
  - Keep `pendingPermissionRationale` (proposed) (`MutableMap<String, Boolean>`) saved/restored in `onSaveInstanceState` / `onCreate` (around lines 142 and 362) so rotation while the system permission dialog is open preserves `rationaleBefore`.
  - Update `microphonePermission` and `notificationPermission` callbacks (lines 97-107) to route through `onPermissionResult(permission, granted)`: reads `rationaleBefore = pendingPermissionRationale.remove(permission) ?: false`, computes `nextPermissionRecoveryState(...)`, persists to `PermissionRecoveryStore`, and calls `readinessViewModel.refreshPermissions()`.
  - Update `requestPermissionWithRecovery(permission, request)` (lines 379-388) to dispatch exhaustively on `decidePermissionRequest(...)`:
    - `ALREADY_GRANTED`: clear store for `permission`, call `readinessViewModel.refreshPermissions()`.
    - `OPEN_APP_INFO`: `openAppInfo()`.
    - `REQUEST_SYSTEM_PROMPT`: record `pendingPermissionRationale[permission] = rationale`, call `request(permission)` without persisting anything before the user answers.
  - In `refreshReadiness()`: call `clearGrantedPermissionRecovery()` (proposed) to clear `RECORD_AUDIO` and `POST_NOTIFICATIONS` in `PermissionRecoveryStore` whenever currently `PERMISSION_GRANTED` (catches manual grants in App Info / Android Settings so a later revocation or one-time expiry gets the native 1-tap dialog).

### 2.5 F-11: Refresh `AccessibilityGuideActivity.entry` Across Re-Entry and Live State Changes

- In `AccessibilityGuideActivity.kt`:
  - Add private `refreshAvailability` (proposed) (`Boolean`) that evaluates `val current = availability()`, updates `entry = current`, and if `current == AutoPasteAvailability.LIVE` calls `complete()` and returns `true`, else returns `false`.
  - In `onCreate()`: call `if (refreshAvailability()) return`; inside `repeatOnLifecycle(Lifecycle.State.STARTED)`, launch collectors on BOTH `PasteAccessibilityService.lifecycle.current` (covers binding changes AND async `loadStopMarker()` completion) and `AccessibilityPermission.changes(applicationContext)` calling `refreshAvailability()`.
  - In `onResume()`: `if (!refreshAvailability()) phase = GuidePhase.returned(phase)`.
  - Override `onNewIntent(intent: Intent)`: `super.onNewIntent(intent); setIntent(intent); refreshAvailability()`.
  - In `AccessibilityGuide`: key `step` on `entry` (`remember(entry) { mutableIntStateOf(0) }`) and `LaunchedEffect(owner, paused, entry)` and clamp `frames[step.coerceIn(0, frames.lastIndex)]`, so instructions and step counter reset cleanly when `entry` transitions between non-`LIVE` states.

## 3. Async Edge-Case Enumeration

| Operation | Interrupted | Deleted / Destroyed | Mutated | Concurrent | Absent | Stale |
|---|---|---|---|---|---|---|
| `refreshReadiness()` (F-04) | Cancelled on activity destroy; next `onResume()`/`STARTED` starts fresh check | `ReadinessViewModel` outlives config change; `modelsChecked` stays `true` once set | Selected polish model changes -> `polishViewModel.settings` triggers new generation | `modelReadinessGeneration` ensures latest snapshot wins; both set `modelsChecked = true` | Empty dir / missing prefs -> `runCatching` defaults to `false`/`S1_MINI` and emits `modelsChecked = true` | `withVerifiedModels` preserves newer permission facts |
| `enterPractice` / `leavePractice` (F-05) | `VoiceInputActivity` pauses without stopping -> admission stays live; Home/App switch stops -> withdrawn | `onCleared` calls `leavePractice()` | `stage` leaves `PRACTICE` -> `LifecycleStartEffect(stage)` disposes old effect and withdraws | Split-screen take in another app -> unfocused window + `targetFieldId != PRACTICE_FIELD_ID` rejects | `OwnFieldAdmission.withdraw` checks `admittedViewId == viewId` | Old takes remain in `PracticeTakeTracker`; `leavePractice` clears visible in-flight take |
| `resumeDownloads` (F-08) | `CancellationException` rethrown; IO exception sets `downloadMessage` | Removal work in progress (`isRemoving`) -> skipped | Work transitions `ENQUEUED -> RUNNING` before `reapplyNetwork` -> `reapplyNetwork` no-ops safely | `alreadyReady` checked against UI state + `ModelStorage.installed`; per-model `refreshes` never touch untouched models | Missing work info -> `activeWorkState = null` -> `RESTART` | `installed(context, model) == model` rejects stale previous revisions |
| Permission recovery (F-10) | Process death / rotation before dialog answers -> nothing prematurely written; rotation keeps `rationaleBefore` via `onSaveInstanceState` | Legacy boolean key removed on write/clear | Granted in App Info -> `refreshReadiness()` clears state to `PROMPT` | Distinct keys per permission (`RECORD_AUDIO`, `POST_NOTIFICATIONS`) | Unknown/missing stored value decodes to `PROMPT` | Always re-checks live `checkSelfPermission` and `shouldShowRequestPermissionRationale` before acting |
| `AccessibilityGuideActivity` refresh (F-11) | `repeatOnLifecycle(STARTED)` cancels collectors on stop and re-subscribes on start | `phase == Complete` makes `complete()` idempotent | State changes while in PiP or background -> `lifecycle.current`, `AccessibilityPermission.changes`, `onNewIntent`, `onResume` all update `entry` | Main-thread Compose snapshot state `entry` + `phase` | `StopMarkerState.Loading` -> `NOT_PERMITTED`, then updates automatically when `loadStopMarker` publishes | `onNewIntent` updates `intent` and `entry` immediately even if already resumed |

## 4. Matrix Checks

### 4.1 F-04: `AppUiState.screenLoaded` Matrix
- `shouldShowOnboarding = false` (complete or dismissed) x `modelsChecked in {false, true}` -> `true` (once all four `loaded` flags are `true`).
- `shouldShowOnboarding = true` x `step == 0 (WELCOME)` or out-of-range -> `true` regardless of `modelsChecked`.
- `shouldShowOnboarding = true` x `step in {1 (DOWNLOADS), 2 (PERMISSIONS), 3 (DEMO), 4 (PRACTICE)}` x `modelsChecked == false` -> `false` (stays on loading screen).
- `shouldShowOnboarding = true` x `step in {1, 2, 3, 4}` x `modelsChecked == true` -> `true`.

### 4.2 F-08: `onboardingModelResumeAction` Matrix
- `alreadyReady = true` x any `(workState, control, mobileData)` -> `SKIP`.
- `alreadyReady = false` x `control = ACTIVE` x `RUNNING` x `mobileData in {null, false, true}` -> `SKIP`.
- `alreadyReady = false` x `control = ACTIVE` x `ENQUEUED`/`BLOCKED` x `mobileData == null` -> `SKIP`.
- `alreadyReady = false` x `control = ACTIVE` x `ENQUEUED`/`BLOCKED` x `mobileData != null` -> `REAPPLY_NETWORK`.
- `alreadyReady = false` x `control = ACTIVE` x `{null, SUCCEEDED, FAILED, CANCELLED}` x any `mobileData` -> `RESTART`.
- `alreadyReady = false` x `control in {PAUSED, CANCELLED}` x any `workState` x any `mobileData` -> `RESTART`.

### 4.3 F-10: `PermissionRecoveryPolicy` Matrix
- `decidePermissionRequest`: `granted = true` -> `ALREADY_GRANTED`; `granted = false, state = APP_INFO, rationale = false` -> `OPEN_APP_INFO`; all other `granted = false` cells -> `REQUEST_SYSTEM_PROMPT`.
- `nextPermissionRecoveryState`:
  - `granted = true` -> `PROMPT` (from any `previous`).
  - `granted = false, rationaleAfter = true` -> `PROMPT` (1st explicit denial).
  - `granted = false, rationaleBefore = true, rationaleAfter = false` -> `APP_INFO` (2nd explicit denial).
  - `granted = false, rationaleBefore = false, rationaleAfter = false, previous = PROMPT` -> `DISMISSED_ONCE` (1st Back/outside dismissal).
  - `granted = false, rationaleBefore = false, rationaleAfter = false, previous = DISMISSED_ONCE` -> `APP_INFO` (2nd dismissal or auto-denial).
  - `granted = false, rationaleBefore = false, rationaleAfter = false, previous = APP_INFO` -> `APP_INFO`.

## 5. Production File Scope (§10)

Modified production files (7):
1. `app/src/main/java/com/envi/wispr/ui/AppUiState.kt`
2. `app/src/main/java/com/envi/wispr/ui/ReadinessViewModel.kt`
3. `app/src/main/java/com/envi/wispr/ui/OnboardingScreen.kt`
4. `app/src/main/java/com/envi/wispr/ui/OnboardingViewModel.kt`
5. `app/src/main/java/com/envi/wispr/ui/OnboardingPolicy.kt`
6. `app/src/main/java/com/envi/wispr/ui/SettingsActivity.kt`
7. `app/src/main/java/com/envi/wispr/ui/AccessibilityGuideActivity.kt`

New production file (1):
8. `app/src/main/java/com/envi/wispr/ui/PermissionRecoveryPolicy.kt`

Explicitly untouched (owned by PR #705 / `fix-delivery-alerts`):
- `ModelDeliveryWorker.kt`
- `ModelDeliveryNotification.kt`
- `ModelDelivery.kt`

## 6. Verification & Test Plan

1. **Unit tests (Product Outcome + Drift Guards):**
   - `AppUiStateTest.kt`: verify `screenLoaded` / `loading` holds restored onboarding steps (`DOWNLOADS`, `PERMISSIONS`, `DEMO`, `PRACTICE`) until `modelsChecked == true`, never holds `WELCOME` or established/dismissed users, and handles out-of-range steps safely.
   - `OnboardingPolicyTest.kt`: verify full `onboardingModelResumeAction` matrix (`SKIP` for `READY` and `RUNNING`, `REAPPLY_NETWORK` for `ENQUEUED` + `mobileData`, `RESTART` for `PAUSED`/`CANCELLED`/`FAILED`/absent).
   - `OnboardingWiringTest.kt`: verify `OnboardingScreen` binds `enterPractice`/`leavePractice` to `LifecycleStartEffect` (not `LifecycleResumeEffect`), gates `"Use mobile data"` on `active?.offersMobileData == true`, and `OnboardingViewModel` uses per-model refresh counters + `reapplyNetwork`.
   - `PermissionRecoveryPolicyTest.kt` (new): verify full `decidePermissionRequest` and `nextPermissionRecoveryState` matrices plus `PermissionRecoveryStore` round-trip, grant reset, and legacy boolean key cleanup (covering fresh install, Allow, "Only this time" expiry, Settings revocation, 1st/2nd "Don't allow", 1st/2nd Back dismissal, and legacy boolean upgrade).
   - `AccessibilityGuidePhaseTest.kt`: verify `AccessibilityGuideActivity` refreshes `entry` in `onResume()`, overrides `onNewIntent()`, observes `PasteAccessibilityService.lifecycle.current` and `AccessibilityPermission.changes`, and resets `step` on `entry` change.
2. **Android test compile + layout test update:**
   - Update `OnboardingLayoutDeviceTest.kt` line 125 for conditional `"Use mobile data"` visibility.
   - Run `./gradlew :app:compileDebugAndroidTestKotlin`.
3. **Gates:**
   - `scripts/measure-tests.sh` (`0` failures, `0` errors, `0` skips).
   - `scripts/check-visibility.py` (clean).
   - `scripts/check-cited-symbols.py` (clean).
   - Codex Plan Review + Code Review (`codex-verdict --require-clean --require-committed`).
   - Open unmerged PR with `closingIssuesReferences: []`, hand off to `@uat-verifier`, then report `@coordinator [done]` once `[verified]`.
