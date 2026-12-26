# Plan — Harden `VoiceInputActivity` Entry-Point Boundary & `DictationTileService` Stop/Lock-Screen Handling — 2026-12-26

GitHub issue: none (Wave 2 Entry-Points Audit `F-02` and `F-03`). Tier: MEDIUM. Status: APPROVED (founder autopilot 2026-12-26).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code
`mixed_pr: true`

Detected lanes and obligations (`.claude/rules/review-loop.md` FACT: lanes):
- `Code` (`app/**`, `scripts/visibility-allowlist.txt`): `tests`, `visibility`, `codex-review`, `hardware-uat`.
- `Docs/dev-tooling` (`docs/feature-requests/**`, `scripts/uat/**`): `cited-symbols`.

**PAR rows closed:** `none` (security hardening and Android entry-point lifecycle correctness for `F-02` and `F-03`).

**Hardware UAT:** Y

Plain-English acceptance on the disposable Android 17 emulator (plus mandatory founder Galaxy S26 phone pass before merge per `delivery.md`):
- Triggering the `ACTION_ASSIST` intent route starts and stops a real dictation take cleanly (with physical Samsung side-button double-press qualified on the founder's S26), while launching `VoiceInputActivity` without `ACTION_ASSIST` or with forged extras (`stop`, `cancel`, `start`, `trigger_source`, `request`, or an unknown `Parcelable` (external)) does not honor extras, spoof telemetry/tokens, act on non-`ACTION_ASSIST` launches, or crash.
- Opening dictation from the Settings dictate button launches `InternalVoiceLauncherActivity` (proposed) with explicit `EXTRA_TOGGLE` and records `trigger=app`.
- Tapping the Quick Settings tile while idle and unlocked starts dictation; tapping it while listening—or tapping a still-visible `"Tap to stop"` tile after the take just ended—sends `ACTION_STOP` without starting a new recording or crashing; tapping it while idle on the lock screen requires unlocking first and never starts recording if unlock is cancelled.
- Rapid back-to-back launches of the `singleTop` launcher activities deliver the second intent via `onNewIntent` (external) instead of dropping it, `VoicePipelineDeviceTest` compiles and runs cleanly under `com.envi.wispr` instrumentation, and `DeveloperLogProvider` `stopDictation` (proposed) / `cancelDictation` (proposed) (available in both debug and release builds, `DUMP` + `SHELL_UID` gated) completes and cancels takes cleanly without force-stop teardown.

## Preface — User Rubric

1. **Who is this user in this moment?** **Dr. Elena Vasquez** (privacy-first clinician using Android Messages and Gmail) and **Priya Ramachandran** (staff engineer using Slack and GitHub on her phone). Thirty seconds ago they finished dictating a note or locked their phone on a conference table; thirty seconds from now they expect internal dictation controls to stay strictly private to EnviousWispr, tapping `"Tap to stop"` to never surprise-start a fresh recording, and a locked Quick Settings tile to require unlocking before opening the microphone.
2. **Why would they want this?** *"Another app shouldn't be able to crash my dictation, cancel my take, or inject forged commands, tapping 'Tap to stop' a split second late should never crash or restart recording, and brushing the Quick Settings tile on a locked screen shouldn't open the mic."*
3. **How would they invoke it?** Voluntarily via the Samsung side-button double-press (`ACTION_ASSIST`), the Quick Settings tile (`DictationTileService`), the floating lips bubble fallback (`RecordingAccessibilityOverlay`), or the in-app dictate button (`SettingsActivity`), plus defensively whenever another installed app sends malformed or non-`ACTION_ASSIST` intents to our exported entry point.
4. **What app are they in?** Any foreground app (**Dr. Elena Vasquez**: Gmail, Messages, Notes; **Priya Ramachandran**: Slack, GitHub, Notion) or the Android lock screen / Quick Settings shade.
5. **What is their natural input?**
   - Side-button double-press (`ACTION_ASSIST`) to start/stop: *"Remind Sarah to send the lab summary before four."*
   - Quick Settings tile tap while unlocked: *"Check the staging deploy log when we get back."*
   - Quick Settings tile tap while `"Tap to stop"` is visible (including milliseconds after silence auto-stop ends the take): expects recording to end cleanly, never crash or restart.
   - Accidental or deliberate Quick Settings tile tap on a locked screen: expects unlock prompt before recording can begin.
   - Rapid double-press on the side button or tile: expects the second tap to be honored, never silently swallowed.
6. **What does success feel like?** Tapping `"Tap to stop"` reliably stops without a crash or surprise restart even during a stale-tile race; tapping the tile while locked asks to unlock first; side-button, bubble fallback, and in-app triggers keep working with zero visible friction; and hostile non-`ACTION_ASSIST` intents or custom `Parcelable` (external) extras from third-party apps have zero effect.
7. **What does wrong-not-broken look like?** Tapping `"Tap to stop"` right as silence auto-stop fires either crashes the app or secretly starts a fresh recording; or brushing the tile on the lock screen silently records pocket audio and copies it to the clipboard.
8. **What would a power user hack around this to get?** Removing the Quick Settings tile entirely or revoking EnviousWispr's microphone permission when not actively using it because they no longer trust when the mic activates.
9. **What level of control would they want?** No new toggle needed: safe exported boundaries, explicit internal commands, stop-means-stop tile semantics, and lock-screen unlock gating are baseline invariants.

### Cross-persona check

- **Dr. Elena Vasquez:** Closes unauthenticated cross-app extra injection, cancellation/spoofing, `BadParcelableException` (external) crashes, and lock-screen Quick Settings starts; the residual unpermissioned bare `ACTION_ASSIST` toggle required by Samsung's side-button shortcut is explicitly documented in §13b (and always shows Android's system mic indicator and the visible recorder pill).
- **Priya Ramachandran & Diana Foster:** Zero latency or UX friction added to unlocked side-button, tile, bubble, or in-app flows; rapid double-presses stop being dropped.
- **Aaron Wu & Marcus Weber:** Stopping an active dictation from the Quick Settings tile still works immediately even if the screen locked mid-take (never trapping the mic on), while starting a new recording behind a lock screen requires unlocking.
- **Meera Patel & Frank Chen:** Eliminates crashes and accidental new recordings when tapping a still-visible `"Tap to stop"` tile right after auto-stop, and keeps one-tap unlocked tile dictation unchanged.
- **Design tensions resolved in §3:**
  1. Stopping an active recording while locked stays immediate, whereas starting a new recording while locked gates behind `unlockAndRun` (external).
  2. Tapping a tile that still visibly shows `"Tap to stop"` after the session flipped to `IDLE` executes `ACTION_STOP` + refreshes the tile to `IDLE` instead of opening a surprise recording.
  3. Preserving Play-build `silent-audio` and `wispr_eyes.py` UAT stop/cancel without keeping an unauthenticated control door open on `VoiceInputActivity` is resolved by routing shell-only `stopDictation`/`cancelDictation` through the existing `DUMP` + `Process.SHELL_UID` authenticated `DeveloperLogProvider`.

---

## 0. TL;DR

This MEDIUM Code + Docs/dev-tooling fix resolves Wave 2 Entry-Points Audit findings **F-02** (`VoiceInputActivity` exported surface exposure, uncaught `BadParcelableException` (external), and missing `onNewIntent` (external) on `singleTop`) and **F-03** (`DictationTileService` sending `ACTION_TOGGLE` via `startForegroundService` (external) without `runCatching` on stop, stale `"Tap to stop"` restart race, and lock-screen dictation bypass). We split the launcher into exported `ACTION_ASSIST`-only `VoiceInputActivity` (reads zero extras, dispatches `ACTION_TOGGLE` + `TriggerSource.ASSIST`, overrides `onNewIntent` (external)) and non-exported `InternalVoiceLauncherActivity` (proposed) (`android:exported="false"`, requires an explicit command extra, wraps extra reads in fail-closed `runCatching`, overrides `onNewIntent` (external)), sharing one `internal` helper `VoiceLauncher.kt` (proposed). We consolidate `DictationTileService.onClick()` into one exhaustive `when (phase)` over `DictationSurfaceState.Phase` paired with the tile's published `TileAffordance` (proposed) (`qsTile.state`/`subtitle`), sending `ACTION_STOP` inside `runCatching` on live `LISTENING` or stale `STOP` affordance, and gating `IDLE` + `START` behind `isLocked` (external) / `unlockAndRun` (external) with post-unlock re-check. To preserve both debug and Play-release UAT harnesses (`wispr_eyes.py`, `silent-audio/run.py`, `SilentAudio.java`, `dictate-once.sh`) without weakening production security, we add shell-authenticated `stopDictation`/`cancelDictation` (never start/toggle) to the existing `DUMP` + `SHELL_UID` `DeveloperLogProvider`.

**Consolidation:** Shared launcher window setup, `DeviceTier.BLOCKED` / `RECORD_AUDIO` gating, command dispatch, and animation-free finish are consolidated into `app/src/main/java/com/envi/wispr/ui/VoiceLauncher.kt` (proposed). `DictationTileService` click routing is consolidated into one exhaustive `when (phase)` + `TileAffordance` (proposed) check (`handleDictationTileClick` (proposed)) with no separate action/executor hierarchy. Authenticated `adb shell` stop/cancel for both debug and Play release UAT is consolidated onto the existing `DeveloperLogProvider` rather than adding a debug-only activity.

---

## 1. Problem

Verified in `native-onboarding-audit.md` and confirmed against current `origin/main` (`1d96cc53`):

1. **F-02 (`VoiceInputActivity.kt`, `app/src/main/AndroidManifest.xml`):**
   - `app/src/main/AndroidManifest.xml:67-77` exports `VoiceInputActivity` (`android:exported="true"`, no permission) to receive Samsung's side-button `ACTION_ASSIST` intent.
   - `VoiceInputActivity.kt:67-78` never verifies `intent.action == Intent.ACTION_ASSIST` and reads `EXTRA_CANCEL`, `EXTRA_STOP`, `EXTRA_START`, `EXTRA_TOGGLE`, `EXTRA_TRIGGER_SOURCE`, and `EXTRA_REQUEST` directly from the untrusted incoming `Intent`. Any zero-permission app can start `com.envi.wispr/.ui.VoiceInputActivity` with arbitrary actions or extras to cancel/stop active takes, invoke `EXTRA_START`, spoof `TriggerSource` analytics, or inject forged `BubbleRequestToken` payloads.
   - `VoiceInputActivity.kt:67-70` calls `intent.getBooleanExtra(...)` without `runCatching`; any app attaching an unknown custom `Parcelable` (external) extra triggers `Bundle.unparcel()` (external) and crashes `VoiceInputActivity` with an uncaught `BadParcelableException` (external).
   - `app/src/main/AndroidManifest.xml:69` declares `android:launchMode="singleTop"` (and callers pass `FLAG_ACTIVITY_SINGLE_TOP`), yet `VoiceInputActivity` never overrides `onNewIntent` (external). A rapid second intent arriving before `finish()` completes is delivered to `onNewIntent` (external) and silently dropped.

2. **F-03 (`DictationTileService.kt`):**
   - `DictationTileService.kt:40-43` handles `phase != DictationSurfaceState.Phase.IDLE` by calling `DictationSessionService.sendCommand(this, DictationSessionService.ACTION_TOGGLE)` without `runCatching`. `DictationSessionService.sendCommand` (`DictationSessionService.kt:91-93`) routes `ACTION_TOGGLE` through `ContextCompat.startForegroundService`, and `DictationSessionCoordinator.handleCommand` (`DictationSessionCoordinator.kt:319-324`) maps `ACTION_TOGGLE` in `IDLE` to `beginSession()`. If the active recording ends just before the user taps `"Tap to stop"`, Android 14+ throws an uncaught `ForegroundServiceStartNotAllowedException` (external) (crashing the main process, which also hosts `PasteAccessibilityService`), or starts an unwanted new recording.
   - Even with `ACTION_STOP` on live `LISTENING`, `DictationSurfaceState.update` (`DictationSurfaceState.kt:23-31`) writes `IDLE` before SystemUI finishes redrawing the tile: a user tapping a still-visible `"Tap to stop"` tile (`Tile.STATE_ACTIVE`) right after the take ended would hit the live `IDLE` branch and start a surprise new recording.
   - `DictationTileService.kt:46-63` launches dictation from `onClick()` when `phase == IDLE` without checking `isLocked` (external) or gating behind `unlockAndRun` (external), allowing microphone capture (and clipboard auto-copy) to start behind the lock screen.

---

## 2. Goals & non-goals

### 2.1 Goals
1. Lock exported `VoiceInputActivity` strictly to `Intent.ACTION_ASSIST` with zero intent-extra reads, unconditional dispatch of `DictationSessionService.ACTION_TOGGLE` with `requestToken = null` and `TriggerSource.ASSIST`, and `onNewIntent` (external) handling.
2. Introduce non-exported `InternalVoiceLauncherActivity` (proposed) (`android:exported="false"`) carrying the four transient manifest attributes (`singleTop`, `noHistory`, `excludeFromRecents`, `taskAffinity`), `onNewIntent` (external), explicit command requirement (fail closed on missing/unknown command), and fail-closed `runCatching` parsing of internal extras, wired to `DictationTileService`, `RecordingAccessibilityOverlay`, `SettingsActivity` (line 179 only, passing explicit `EXTRA_TOGGLE` + `TriggerSource.APP`), and `VoicePipelineDeviceTest`.
3. Harden `DictationTileService.onClick()` with one exhaustive `when (phase)` + published `TileAffordance` (proposed) check: send `ACTION_STOP` inside `runCatching` on live `LISTENING` OR stale `"Tap to stop"` affordance, refresh stale non-`START` tiles to `IDLE` without starting, ignore `PROCESSING`, and gate `IDLE` + `START` behind `isLocked` (external) / `unlockAndRun` (external) with post-unlock re-validation (`!isLocked && phase == IDLE`) and `EXTRA_START`.
4. Preserve release-to-`androidTest` R8 compatibility (`app/proguard-rules.pro`), visibility invariants (`scripts/visibility-allowlist.txt`, `ComponentMemberVisibilityTest`, `LocalLogShapeTest`), bubble/trigger wiring tests, and both debug and Play-release UAT workflows (`DeveloperLogProvider` `stopDictation`/`cancelDictation` + `scripts/uat/`).

### 2.2 Non-goals
- Do NOT edit `DictationSessionService.kt` or `DictationSessionCoordinator.kt` (owned by PR #709).
- Do NOT touch `SettingsActivity.kt` outside line 179 (lines 20-31, 109-120, 285-295, 346-352 are owned by PRs #700, #712, and `fix-onboarding-flow`).
- Do NOT alter `OnboardingScreen.kt` (F-05) or model delivery notifications (F-06).
- Do NOT add an in-app confirmation dialog or custom permission to `VoiceInputActivity` (Android/Samsung's `ACTION_ASSIST` side-button shortcut requires an unpermissioned exported activity and eyes-free toggle).

---

## 2.5 Grounding brief — MANDATORY before §3

### 1. Trace producer → owner → consumer, end to end

Exhaustive repo sweep (`grep -rn -E "VoiceInputActivity|DictationTileService|ACTION_ASSIST|EXTRA_TRIGGER_SOURCE|EXTRA_START|EXTRA_TOGGLE|EXTRA_STOP|EXTRA_CANCEL|EXTRA_REQUEST" app/ scripts/`):

- **Side button / Assistant producer:** Android system fires `Intent(Intent.ACTION_ASSIST)` → `app/src/main/AndroidManifest.xml:66-78` (`VoiceInputActivity`, `exported="true"`) → `VoiceInputActivity.kt:46-84` → `DictationSessionService.sendCommand` (`DictationSessionService.kt:80-96`) → `DictationSessionCoordinator.handleCommand` (`DictationSessionCoordinator.kt:308-330`).
- **Quick Settings tile producer:** SystemUI invokes `DictationTileService.onStartListening()` (`DictationTileService.kt:13-34`) to publish `qsTile` state/label/subtitle, then `DictationTileService.onClick()` (`DictationTileService.kt:36-64`):
  - `PROCESSING`: returns early (`line 39`).
  - `LISTENING`: currently sends `ACTION_TOGGLE` via `DictationSessionService.sendCommand` (`line 42`, `startForegroundService` without `runCatching`).
  - `IDLE`: builds `Intent(this, VoiceInputActivity::class.java)` with `EXTRA_TOGGLE=true`, `EXTRA_TRIGGER_SOURCE=TILE` (`lines 46-50`) → `startActivityAndCollapse` (`lines 51-63`) → `VoiceInputActivity` → `DictationSessionService.sendCommand`.
- **Floating bubble fallback producer:** `RecordingAccessibilityOverlay.launch()` (`RecordingAccessibilityOverlay.kt:419-431`) tries `service.startDictationFromBubble(request.encode())`; on failure launches `Intent(service, VoiceInputActivity::class.java)` with `FLAG_ACTIVITY_NEW_TASK or FLAG_ACTIVITY_SINGLE_TOP`, `EXTRA_START=true`, `EXTRA_REQUEST=request.encode()`.
- **In-app dictate button producer:** `SettingsActivity.kt:179` calls `startActivity(Intent(this, VoiceInputActivity::class.java).putExtra(VoiceInputActivity.EXTRA_TRIGGER_SOURCE, TriggerSource.APP.wire))` (relying on the implicit `else -> ACTION_TOGGLE` default).
- **Instrumented test producer (`com.envi.wispr.test`):** `VoicePipelineDeviceTest.kt:144` obtains `context = ApplicationProvider.getApplicationContext<Context>()` (target app `com.envi.wispr` UID) and invokes `VoiceInputActivity` at `VoicePipelineDeviceTest.kt:949` (`EXTRA_CANCEL`), `983` (bare start, no action), `992` (`EXTRA_STOP`), and `1054` (`EXTRA_CANCEL`).
- **UAT shell/Python producers (`adb shell`, UID 2000 — run against both debug AND Play release builds):**
  - `scripts/uat/wispr_eyes.py:62,2348,2444,2476,2673` (`open_recorder`, `_dictation("stop"|"cancel")`, `toggle_dictation`, `_press_launcher`), verified by `scripts/uat/test_wispr_eyes.py:1639,1985,2292`.
  - `scripts/uat/silent-audio/run.py:171,186,204` and `scripts/uat/silent-audio/SilentAudio.java:14` (explicitly targeting Play release builds per `scripts/uat/silent-audio/README.md:3-5`), verified by `scripts/uat/silent-audio/test_run.py` (which `scripts/ci/check.sh` executes in CI!).
  - `scripts/uat/dictate-once.sh:13,17`.

### 2. Find the existing authority before proposing one

- **Session owner:** `DictationSessionService` + `DictationSessionCoordinator` (`architecture-rules.md` RULE: one-owner-for-the-session). Unchanged; every entry point remains a thin command issuer into `DictationSessionService.sendCommand`.
- **Safe exported intent reading precedent:** `QuickAddWordActivity.kt:159-165` validates `incoming?.action == Intent.ACTION_PROCESS_TEXT` first and wraps extra reads in `runCatching`.
- **Authenticated `adb shell` door in BOTH debug and Play release builds:** `DeveloperLogProvider` (`app/src/main/java/com/envi/wispr/debug/DeveloperLogProvider.kt`, `app/src/main/AndroidManifest.xml:152-157`), guarded by manifest `android.permission.DUMP` AND runtime `requireShellAndDump()` (`checkCallingPermission(DUMP)` + `Binder.getCallingUid() != Process.SHELL_UID`), pinned by `LocalLogShapeTest.theAdbDoorOpensOnlyForTheShell` and already used by `wispr_eyes.py:4738-4787` (`DEVLOG_URI`).
- **Visibility enforcement authorities:** `scripts/check-visibility.py`, `scripts/visibility-allowlist.txt`, and `ComponentMemberVisibilityTest.kt` (must stay row-for-row synchronized).
- **New authority proposed:** `VoiceLauncher.kt` (proposed) as the single `internal` owner of trampoline window setup, start-only `DeviceTier`/`RECORD_AUDIO` gating, command dispatch, and animation-free finish shared by `VoiceInputActivity` and `InternalVoiceLauncherActivity` (proposed).

### 3. Read prior attempts and live direction

- `#135` / `#140`: Floating bubble uses direct service start first and falls back to the launcher activity with `EXTRA_START` + `EXTRA_REQUEST`; `LipsBubbleWiringTest.kt:125-133` pins that wiring.
- `#176`: `TriggerSource` tracks the entry surface (`ASSIST`, `TILE`, `APP`, `BUBBLE_TAP`, `BUBBLE_HOLD`, `UNKNOWN`), pinned by `TriggerSourceTest.kt`. `TriggerSource.kt:9` explicitly defines `ASSIST` as the `ACTION_ASSIST` intent route ("the app cannot tell the button from any other assistant mapping").
- `#192`: The launcher activity never pins the editor target; only `DictationSessionCoordinator.beginSession` pins.
- `#378 D10`: Established `DeveloperLogProvider` (`content://com.envi.wispr.devlog`) as the one `DUMP` + `Process.SHELL_UID` authenticated `adb` door across debug and Play release builds.
- `#449`: `DeviceTier.BLOCKED` is checked before `RECORD_AUDIO` so blocked phones are never sent to grant a permission they cannot use (`VoiceInputActivity.kt:50-54`).
- `code-gotchas.md` RULE: `the-overlay-activity-is-transient-by-manifest`: `noHistory`, `excludeFromRecents`, `singleTop`, and `taskAffinity="com.envi.wispr.dictation.launcher"` are load-bearing for focus return and back-to-back insertion; both `VoiceInputActivity` and `InternalVoiceLauncherActivity` (proposed) must declare all four.

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

- **Trust boundary (third-party apps vs same-UID app components vs `adb shell`):**
  - `VoiceInputActivity` (`exported="true"`) sits across the untrusted app boundary: never unparcels extras, rejects every non-`ACTION_ASSIST` launch.
  - `InternalVoiceLauncherActivity` (proposed) (`exported="false"`) is enforced by `ActivityManagerService` (external) to same-UID callers only (`com.envi.wispr` app components + instrumented `VoicePipelineDeviceTest` via `ApplicationProvider.getApplicationContext()`).
  - `DeveloperLogProvider` (`exported="true"`, `DUMP` read/write permission + runtime `checkCallingPermission(DUMP)` + `Binder.getCallingUid() == Process.SHELL_UID`) is enforced to `adb shell` (UID 2000) ONLY — zero third-party apps (even one granted `DUMP` via `pm grant`) can invoke it — and ships identically in both debug and Play release builds.
- **Binder thread boundary (`DeveloperLogProvider.call`):** Runs on a Binder thread, never the UI thread. `DictationSessionService.sendCommand(app, ACTION_STOP/ACTION_CANCEL)` never calls `Toast.makeText` (`startRefused` is `false` for stop/cancel at `DictationSessionService.kt:77`) and only invokes thread-safe `app.startService(intent)`, wrapped in `runCatching` so an already-idle backgrounded app returns `dispatched=false` cleanly instead of throwing.
- **`singleTop` lifecycle boundary:** A rapid second launch before `finish()` completes invokes `onNewIntent(Intent)` (external) rather than `onCreate`. Both launcher activities must override `onNewIntent` (external) and route through one `handleIntent` (proposed) path.
- **`TileService` / published-tile / FGS / keyguard boundary:** `DictationSurfaceState.update` writes `IDLE` before SystemUI refreshes `qsTile`. Reading `qsTile.state`/`subtitle` (`TileAffordance` (proposed)) prevents a click on a still-visible `"Tap to stop"` tile from entering the start branch when live phase just flipped to `IDLE`. Wrapping `ACTION_STOP` in `runCatching` isolates both `ForegroundServiceStartNotAllowedException` (external) and `BackgroundServiceStartNotAllowedException` (external). Gating `IDLE` + `START` behind `isLocked` (external) / `unlockAndRun` (external) with post-unlock re-check prevents lock-screen starts.

### 5. Prove the high-risk premises

- **Premise 1 (`ACTION_STOP` uses `startService`, never `startForegroundService`, and is idempotent at `IDLE`):** Verified at `DictationSessionService.kt:91-95` and `DictationSessionCoordinator.kt:314-318`.
- **Premise 2 (`ACTION_STOP` / `ACTION_CANCEL` via `DictationSessionService.sendCommand` are Binder-thread safe):** Verified at `DictationSessionService.kt:76-96` (`startRefused` returns `false` for `ACTION_STOP`/`ACTION_CANCEL`, so `Toast.makeText` is never called; only `context.startService(intent)` executes).
- **Premise 3 (`VoicePipelineDeviceTest` runs with target app UID and can launch `exported="false"` components):** Verified at `VoicePipelineDeviceTest.kt:144` (`ApplicationProvider.getApplicationContext<Context>()`) and `VoicePipelineDeviceTest.kt:175-176` (binds non-exported `AsrService` and `PolishService`).
- **Premise 4 (`SettingsActivity.kt` stays conflict-free with PRs #700, #712, and `fix-onboarding-flow`):** `SettingsActivity.kt` is in `package com.envi.wispr.ui`, the same package as `InternalVoiceLauncherActivity` (proposed), so editing only `SettingsActivity.kt:179` requires zero import changes and touches zero lines in ranges 20-31, 109-120, 285-295, 346-352, or `requestPermissionWithRecovery`.
- **Premise 5 (`DeveloperLogProvider` is untouched by all 17 open PRs and guarded by `LocalLogShapeTest`):** Verified via `gh pr diff` across PRs #698-#715 (`0` hits) and `LocalLogShapeTest.kt:55-68`.
- **Premise 6 (`scripts/ci/check.sh` runs both `test_wispr_eyes.py` and `silent-audio/test_run.py`):** Verified at `scripts/ci/check.sh:21-22`.
- **Premise 7 (`PendingIntent` from `DictationTileService` can target `exported="false"` activity, and `MinSdkBranchesTest` accepts `SDK_INT >= 34`):** Verified by Android `PendingIntent` creator-UID identity and `MinSdkBranchesTest.kt:35`.

---

## 3. Design

### 3.1 Split launcher architecture (`F-02`)

1. **Shared `internal` helper (`app/src/main/java/com/envi/wispr/ui/VoiceLauncher.kt` (proposed)):**
   - `internal data class VoiceLauncherCommand(val action: String, val requestToken: String?, val trigger: TriggerSource)` (proposed)
   - `internal fun Activity.configureVoiceLauncherWindow()` (proposed): sets the exact 1×1 transparent non-focusable window flags previously in `VoiceInputActivity.configureLauncherWindow()` (removed).
   - `internal fun Activity.dispatchVoiceLauncherCommand(command: VoiceLauncherCommand)` (proposed):
     - For `ACTION_START` and `ACTION_TOGGLE`: enforces `DeviceTier.BLOCKED` first (showing `UnsupportedPhoneCopy.START_REFUSED` toast), then `RECORD_AUDIO` permission check (showing toast and opening `SettingsActivity`).
     - `ACTION_STOP` and `ACTION_CANCEL` bypass the start-only gates so an active take can always end cleanly.
     - Calls `DictationSessionService.sendCommand(this, command.action, command.requestToken, command.trigger)` inside `runCatching`, logging failures via `DebugLogger.error` and showing `"Dictation service could not start"` toast on start/toggle failure.
     - Always finishes via `finishVoiceLauncherWithoutAnimation()` (proposed) (`finish()` + `overridePendingTransition(0, 0)`).

2. **Exported `VoiceInputActivity` (`app/src/main/java/com/envi/wispr/ui/VoiceInputActivity.kt`, `android:exported="true"`):**
   - Manifest keeps all four transient attributes (`singleTop`, `noHistory`, `excludeFromRecents`, `taskAffinity="com.envi.wispr.dictation.launcher"`) and the `ACTION_ASSIST` intent-filter.
   - `companion object` exposes `internal fun resolveExternalCommand(action: String?): VoiceLauncherCommand?` (proposed): returns `VoiceLauncherCommand(ACTION_TOGGLE, requestToken = null, trigger = TriggerSource.ASSIST)` iff `action == Intent.ACTION_ASSIST`, else `null`.
   - Never accesses `intent.extras`, `getBooleanExtra`, or `getStringExtra` — `Bundle.unparcel()` (external) is never triggered, eliminating `BadParcelableException` (external) by construction.
   - Reads `runCatching { incoming?.action }.getOrNull()`; if rejected (`null`), finishes immediately without Toast, `SettingsActivity` redirect, or service dispatch.
   - Overrides `onNewIntent(intent: Intent)` (external) → `super.onNewIntent(intent)`, `setIntent(intent)`, `handleIntent(intent)` (proposed).

3. **Non-exported `InternalVoiceLauncherActivity` (`app/src/main/java/com/envi/wispr/ui/InternalVoiceLauncherActivity.kt` (proposed), `android:exported="false"`):**
   - Manifest declares `android:exported="false"` (no `<intent-filter>`) with the identical four transient attributes and `Theme.EnviousWispr.Launcher`.
   - `companion object` owns `internal const val EXTRA_STOP`, `EXTRA_CANCEL`, `EXTRA_TOGGLE`, `EXTRA_START`, `EXTRA_REQUEST`, `EXTRA_TRIGGER_SOURCE`, plus `internal fun triggerOf(extra: String?)`, `internal fun resolveCommand(...): VoiceLauncherCommand?` (proposed), and `internal fun parseIntent(incoming: Intent?): VoiceLauncherCommand?` (proposed).
   - `resolveCommand` **fails closed** (`return null`) if none of `cancel`/`stop`/`start`/`toggle` is `true` — every internal caller names its command explicitly.
   - `parseIntent(incoming)` wraps all `getBooleanExtra`/`getStringExtra` calls in one `runCatching` block that logs via `DebugLogger.error` and returns `null` (fail closed on malformed/corrupted extras).
   - Overrides `onNewIntent(intent: Intent)` (external) → `super.onNewIntent(intent)`, `setIntent(intent)`, `handleIntent(intent)` (proposed).
   - Added to `scripts/visibility-allowlist.txt`, `ComponentMemberVisibilityTest.kt`, and `app/proguard-rules.pro`.

4. **Internal callers updated:**
   - `RecordingAccessibilityOverlay.kt:421-424`: launches `InternalVoiceLauncherActivity` (proposed) with `EXTRA_START = true` and `EXTRA_REQUEST = request.encode()`.
   - `SettingsActivity.kt:179` ONLY: launches `InternalVoiceLauncherActivity` (proposed) with explicit `EXTRA_TOGGLE = true` and `EXTRA_TRIGGER_SOURCE = TriggerSource.APP.wire`.
   - `DictationTileService.kt`: launches `InternalVoiceLauncherActivity` (proposed) with `EXTRA_START = true` and `EXTRA_TRIGGER_SOURCE = TriggerSource.TILE.wire`.
   - `VoicePipelineDeviceTest.kt`: `recordOneTake()` start (`line 983`) sends `Intent(Intent.ACTION_ASSIST).setClass(context, VoiceInputActivity::class.java)` (driving the real exported `ACTION_ASSIST` door); stop/cancel (`lines 949-950, 992-993, 1054-1055`) target `InternalVoiceLauncherActivity` (proposed).

5. **Authenticated `adb shell` stop/cancel on BOTH debug and Play release builds (`DeveloperLogProvider.kt` + `scripts/uat/`):**
   - In `DeveloperLogProvider.call(method, arg, extras)` (strictly AFTER `requireShellAndDump()`, BEFORE `awaitReady(app)` so ending a take never waits on `DeveloperSwitches`):
     - `STOP_DICTATION` (`"stopDictation"`): calls `DictationSessionService.sendCommand(app, DictationSessionService.ACTION_STOP)` inside `runCatching`, returning `Bundle(action, dispatched)`.
     - `CANCEL_DICTATION` (`"cancelDictation"`): calls `DictationSessionService.sendCommand(app, DictationSessionService.ACTION_CANCEL)` inside `runCatching`, returning `Bundle(action, dispatched)`.
     - NEVER exposes `ACTION_START` or `ACTION_TOGGLE` — cannot open the microphone.
     - `STATUS` (`"status"`) includes `putString("dictationControl", "stop,cancel")` (`dictationControl` (proposed)) so release UAT harnesses can verify stop/cancel support before opening the microphone.
   - `scripts/uat/wispr_eyes.py`, `scripts/uat/dictate-once.sh`, `scripts/uat/silent-audio/run.py`, and `scripts/uat/silent-audio/SilentAudio.java`:
     - Start/toggle commands send `am start -a android.intent.action.ASSIST -n com.envi.wispr/.ui.VoiceInputActivity`.
     - Explicit stop/cancel commands call `content call --uri content://com.envi.wispr.devlog --method stopDictation` / `cancelDictation` (works identically on debug AND Play release builds!).
     - `scripts/uat/silent-audio/run.py` checks `content call --uri content://com.envi.wispr.devlog --method status` for `dictationControl=stop,cancel` before arming the virtual audio injector so it fails closed before opening the microphone if run against a pre-fix Play build.
   - `scripts/uat/test_wispr_eyes.py` and `scripts/uat/silent-audio/test_run.py` updated to verify both the `ACTION_ASSIST` start/toggle and `devlog` stop/cancel (plus the preflight refusal in `test_run.py`).

### 3.2 Consolidated Quick Settings tile stop & lock-screen hardening (`F-03`)

In `app/src/main/java/com/envi/wispr/shortcuts/DictationTileService.kt`:
- Share named label/subtitle constants (`LABEL_IDLE` (proposed), `LABEL_LISTENING` (proposed), `LABEL_PROCESSING` (proposed), `SUBTITLE_IDLE` (proposed), `SUBTITLE_LISTENING` (proposed), `SUBTITLE_PROCESSING` (proposed)) between `renderTile(phase)` and `readTileAffordance(tileState, subtitle)` (proposed).
- Define `internal enum class TileAffordance { START, STOP, PROCESSING, UNAVAILABLE }` (proposed):
  - `Tile.STATE_INACTIVE` → `START`
  - `Tile.STATE_ACTIVE` with `subtitle == SUBTITLE_PROCESSING` → `PROCESSING`
  - `Tile.STATE_ACTIVE` otherwise → `STOP`
  - `null` or `Tile.STATE_UNAVAILABLE` (external) → `UNAVAILABLE`
- Consolidate `onStartListening()`, `onStopListening()` (external), and `onClick()` via `DictationTileSessionState` + ONE `internal fun handleDictationTileClick(...)` with an exhaustive `when (val phase = readPhase())` (no `else`, single `ACTION_STOP` dispatch):
  - `onStartListening()` reads the pre-refresh `priorAffordance` BEFORE updating `qsTile`: if `livePhase == IDLE` and `priorAffordance` was `STOP` or `PROCESSING`, it latches that stale affordance for the active listening session so an immediate rebind-for-click `onStartListening() -> onClick()` sequence never turns a Stop/Processing tap into Start (`onStopListening()` clears the latch once a non-click refresh finishes).
  - `PROCESSING` → `syncTile(phase)` (no-op).
  - `LISTENING` → `runCatching { stopActive() }` (the single `ACTION_STOP` dispatch; works even when locked, never `ACTION_TOGGLE`).
  - `IDLE` → exhaustive `when (affordance)`:
    - `STOP`, `PROCESSING`, `UNAVAILABLE` → `syncTile(IDLE)` only — refreshes tile without starting or issuing redundant `ACTION_STOP` IPC.
    - `START` → if `isLocked()`, `runCatching { unlockAndRun { if (!isLocked() && readPhase() == IDLE) runCatching { launchStart() } } }`; else `runCatching { launchStart() }`.

### 3.3 Alternatives rejected

- **Checking `getLaunchedFromUid()` (external) inside a single exported `VoiceInputActivity`:** Rejected because API 34+ leaves Android 13 (`minSdk = 33`) unprotected and keeps one component mixing untrusted and trusted intents.
- **Debug-only command activity for `scripts/uat/`:** Rejected after Plan Review Round 1 because `scripts/uat/silent-audio/run.py` and `wispr_eyes.py` run against installed Play release builds where debug-only components do not exist; reusing `DeveloperLogProvider` (`DUMP` + `SHELL_UID`) works identically on debug and Play release builds with strictly stronger caller authentication (`SHELL_UID` check).
- **Separate 4-case tile click action and executor class:** Consolidated per Plan Review Round 1 into one exhaustive `when (phase)` + `TileAffordance` (proposed) function.
- **Keeping `EXTRA_TOGGLE` on `DictationTileService`'s `IDLE` launch:** Rejected because a rapid double-tap on `"Tap to dictate"` during `STARTING` would cancel the take the user just asked to start; `EXTRA_START` matches the bubble's safe start semantics while `LISTENING`/`STOP` sends `ACTION_STOP`.

---

## 3b. MANDATORY for placement-affecting plans — ownership justification

- `InternalVoiceLauncherActivity` (proposed) and `VoiceLauncher.kt` (proposed) live in `com.envi.wispr.ui` beside `VoiceInputActivity` because both activities are thin UI-layer trampolines into `DictationSessionService` with no session state (and same-package placement keeps `SettingsActivity.kt` to a single-line edit at line 179 with zero import changes). The alternative was a new `shortcuts` launcher class, which would split twin activities across packages and add imports to `SettingsActivity.kt`.
- Shell-authenticated `stopDictation`/`cancelDictation` live on `DeveloperLogProvider` (`com.envi.wispr.debug`) because it is already the single manifest-and-runtime `DUMP` + `Process.SHELL_UID` authenticated `adb` door shipping in both debug and Play release builds (`#378 D10`, pinned by `LocalLogShapeTest`). The alternative was a second `ContentProvider` or a debug-only activity, which would duplicate the shell-auth gate or break Play-build `silent-audio` UAT.

---

## 4. MANDATORY — contract deltas

1. **`VoiceInputActivity` (modified):** Previously accepted any action and honored internal extras via `onCreate` only. Now strictly accepts `Intent.ACTION_ASSIST`, reads zero extras without unparcelling, dispatches `ACTION_TOGGLE` + `TriggerSource.ASSIST` (with `requestToken = null`), and handles `onNewIntent` (external). Companion constants and `triggerOf` move to `InternalVoiceLauncherActivity` (proposed); `VoiceInputActivity` exposes `internal fun resolveExternalCommand(action: String?)` (proposed).
2. **`InternalVoiceLauncherActivity` (proposed, new):** Non-exported (`android:exported="false"`) same-UID trampoline owning `EXTRA_STOP`, `EXTRA_CANCEL`, `EXTRA_TOGGLE`, `EXTRA_START`, `EXTRA_REQUEST`, `EXTRA_TRIGGER_SOURCE`, `triggerOf(extra)`, explicit-command fail-closed `resolveCommand(...)` (proposed), fail-closed `parseIntent(incoming)` (proposed), and `onNewIntent` (external).
3. **`DictationTileService` (modified):** Replaces `ACTION_TOGGLE` stop and unguarded `IDLE` launch with exhaustive `when (phase)` + `TileAffordance` (proposed) check: sends `ACTION_STOP` inside `runCatching` on live `LISTENING` or stale `STOP` affordance, refreshes stale `PROCESSING`/`UNAVAILABLE` tiles to `IDLE`, and gates `IDLE` + `START` behind `isLocked` (external) / `unlockAndRun` (external) + post-unlock re-check launching `InternalVoiceLauncherActivity` (proposed) (`EXTRA_START`, `TriggerSource.TILE`).
4. **`DeveloperLogProvider` (modified):** Adds `stopDictation` and `cancelDictation` methods to `call()` (strictly after `requireShellAndDump()`, before `awaitReady()`, sending `ACTION_STOP`/`ACTION_CANCEL` inside `runCatching`, never starting recording) and advertises `dictationControl=stop,cancel` in `STATUS`.

---

## 5. MANDATORY — end-to-end state and lifecycle audit

### Async edge-case matrix (6 classes)

| Operation | Interrupted | Deleted / Detached | Mutated | Concurrent | Absent | Stale |
|---|---|---|---|---|---|---|
| `VoiceInputActivity` `onCreate`/`onNewIntent` | Activity destroyed before dispatch completes: `DictationSessionService` is independent; `finishVoiceLauncherWithoutAnimation()` is idempotent. | `DictationSessionService` unavailable: `runCatching` catches and shows error toast on start/toggle. | Untrusted app attaches custom `Parcelable` (external) extras: extras never read (`Bundle.unparcel()` (external) never called); non-`ACTION_ASSIST` rejected before checks. | Rapid double-press while `singleTop` instance is finishing: delivered to `onNewIntent` (external), sets intent, dispatches second `ACTION_TOGGLE`. | `intent == null` or `intent.action == null`: `resolveExternalCommand(null)` returns `null` (fail closed), finishes silently. | N/A — stateless trampoline; `DictationSessionCoordinator` owns phase. |
| `InternalVoiceLauncherActivity` (proposed) `onCreate`/`onNewIntent` | Same as above. | Same as above. | Corrupted extras throw `BadParcelableException` (external) / `RuntimeException` (external): `parseIntent` `runCatching` fails closed (`null`), logs via `DebugLogger.error`, finishes without dispatch. | Rapid tile + bubble launch while `singleTop` alive: `onNewIntent` (external) delivers second intent; `ACTION_START` + `BubbleRequests` deduplicate in coordinator. | `incoming == null` or no command flag set: fails closed (`null`), finishes cleanly. | Stale bubble token rejected by `BubbleRequests.resolveStart` in coordinator. |
| `DictationTileService.onClick()` (`LISTENING` or stale `STOP` tile) | Session ended to `IDLE` right before tap: `ACTION_STOP` uses `startService`, coordinator `stopIfIdle()` is idempotent no-op, tile syncs to `IDLE`, zero new recording. | App backgrounded after service exited (`BackgroundServiceStartNotAllowedException` (external) / `IllegalStateException` (external)): `runCatching` catches and logs via `DebugLogger.error`; zero crash. | Phase flips `LISTENING -> PROCESSING` mid-tap: `ACTION_STOP` in `PROCESSING` is a coordinator no-op. | Double-tap `"Tap to stop"`: second `ACTION_STOP` is idempotent. | `DictationSurfaceState` unset: defaults to `IDLE`; if `qsTile` still showed `STOP`, still routes to `ACTION_STOP` + `syncTile(IDLE)`. | Stale `LISTENING` with dead service: `runCatching` prevents crash; PR #709 resets surface state on service destroy. |
| `DictationTileService.onClick()` (`IDLE` + `START`, locked/unlocked) | User cancels keyguard unlock during `unlockAndRun` (external): runnable never fires; mic stays closed. | `TileService` unbound before `unlockAndRun` (external) callback runs (`startActivityAndCollapse` (external) throws): caught by `runCatching` + logged. | Another surface starts a take while user is unlocking: post-unlock callback re-reads `!isLocked && readPhase() == IDLE` and aborts; `EXTRA_START` also refuses as `BUSY` on micro-race. | Rapid double-tap on unlocked tile: both send `EXTRA_START`; second is refused as `BUSY` rather than cancelling first take. | `qsTile == null` or `STATE_UNAVAILABLE`: `TileAffordance.UNAVAILABLE` refreshes tile to `IDLE` without launching. | Screen re-locks before callback fires: `!isLocked` re-check aborts launch. |
| `DeveloperLogProvider.call` (`stopDictation` / `cancelDictation`) | Caller disconnects mid-call: `startService` is one-way IPC. | Service already stopped & app backgrounded: `runCatching` catches `IllegalStateException` (external) and returns `dispatched=false`. | Non-shell or non-`DUMP` caller: `requireShellAndDump()` throws `SecurityException` (external) before any dispatch. | Concurrent `cancelDictation` + normal stop: `ACTION_CANCEL`/`ACTION_STOP` are serialized on main in coordinator. | Unknown method: throws `IllegalArgumentException` as before. | Stale pre-fix Play APK: `silent-audio/run.py` `STATUS` preflight detects missing `dictationControl=stop,cancel` and refuses before opening the mic. |

### `DictationTileService` `Phase × TileAffordance × isLocked` matrix

| Live `Phase` | `TileAffordance` (proposed) | `isLocked == false` | `isLocked == true` |
|---|---|---|---|
| `PROCESSING` | any | `syncTile(PROCESSING)` (no-op) | `syncTile(PROCESSING)` (no-op) |
| `LISTENING` | any | `runCatching { sendCommand(ACTION_STOP) }` | `runCatching { sendCommand(ACTION_STOP) }` |
| `IDLE` | `STOP` (stale `"Tap to stop"`) | `syncTile(IDLE)` (zero start, zero redundant stop IPC) | `syncTile(IDLE)` (zero start, zero redundant stop IPC) |
| `IDLE` | `PROCESSING` or `UNAVAILABLE` | `syncTile(IDLE)` (zero start) | `syncTile(IDLE)` (zero start) |
| `IDLE` | `START` (`STATE_INACTIVE`) | `runCatching { launchStart() }` (`EXTRA_START`, `TILE`) | `runCatching { unlockAndRun { if (!isLocked && IDLE) launchStart() } }` |

Populations enumerated:
- Exported voice launcher activities: `VoiceInputActivity` (`app/src/main/AndroidManifest.xml:67`).
- All callers of `VoiceInputActivity`: `DictationTileService.kt:46`, `RecordingAccessibilityOverlay.kt:421`, `SettingsActivity.kt:179`, `VoicePipelineDeviceTest.kt:949,983,992,1054`, `scripts/uat/wispr_eyes.py:62`, `scripts/uat/dictate-once.sh:13,17`, `scripts/uat/silent-audio/run.py:171,186,204`, `scripts/uat/silent-audio/SilentAudio.java:14`.
- `DictationSurfaceState.Phase` enum members: `IDLE`, `LISTENING`, `PROCESSING` (exhaustive `when`).
- `TileAffordance` (proposed) enum members: `START`, `STOP`, `PROCESSING`, `UNAVAILABLE` (exhaustive `when`).

---

## 6. MANDATORY — downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| `VoiceInputActivity` `ACTION_ASSIST`-only, no extras | Samsung side button (`ACTION_ASSIST`) | Launches `VoiceInputActivity` with `ACTION_ASSIST`, no extras | Dispatches `ACTION_TOGGLE` + `TriggerSource.ASSIST`; rapid taps handled by `onNewIntent` (external) | Yes (`VoiceInputActivity.kt`) | `VoiceLauncherSecurityTest` (proposed), `TriggerSourceTest`, emulator UAT + S26 pass |
| `VoiceInputActivity` rejects non-`ACTION_ASSIST` & ignores extras | Third-party zero-permission apps | Could send `cancel`/`stop`/`start`/spoofed extras or crash via `BadParcelableException` (external) | Non-`ACTION_ASSIST` ignored silently; extras never read | Yes (`VoiceInputActivity.kt`) | `VoiceLauncherSecurityTest` (proposed), emulator `am start` negative checks |
| Internal extras moved to `InternalVoiceLauncherActivity` (proposed) (explicit command required) | `DictationTileService`, `RecordingAccessibilityOverlay`, `SettingsActivity` | Targeted exported `VoiceInputActivity`; `SettingsActivity` omitted command extra | Target non-exported `InternalVoiceLauncherActivity` (proposed) with explicit command (`EXTRA_START` or `EXTRA_TOGGLE`) | Yes (all 3 callers) | `LipsBubbleWiringTest`, `DictationTileServiceTest` (proposed), emulator UAT |
| `VoicePipelineDeviceTest` instrumentation | `com.envi.wispr.test` (`SideButtonRun`) | Bare start (no action) + `EXTRA_STOP`/`EXTRA_CANCEL` on `VoiceInputActivity` | `ACTION_ASSIST` start on `VoiceInputActivity`; `EXTRA_STOP`/`EXTRA_CANCEL` on `InternalVoiceLauncherActivity` (proposed) | Yes (`VoicePipelineDeviceTest.kt`, `proguard-rules.pro`) | `:app:compileDebugAndroidTestKotlin`, emulator `am instrument` |
| Visibility allowlist & reflection test | `scripts/check-visibility.py`, `ComponentMemberVisibilityTest` | Lists `VoiceInputActivity` | Lists both `VoiceInputActivity` and `InternalVoiceLauncherActivity` (proposed) | Yes (allowlist + test) | `check-visibility.py`, `ComponentMemberVisibilityTest` |
| `adb shell` UAT harnesses (debug + Play release) | `scripts/uat/wispr_eyes.py`, `dictate-once.sh`, `silent-audio/*` | Sent bare `VoiceInputActivity` start and `--ez stop/cancel true` | Send `-a android.intent.action.ASSIST` to `VoiceInputActivity` for start/toggle; `content call` `stopDictation`/`cancelDictation` to `DeveloperLogProvider` (with `STATUS` preflight in `silent-audio/run.py`) | Yes (`DeveloperLogProvider.kt`, `scripts/uat/`) | `test_wispr_eyes.py`, `silent-audio/test_run.py`, `LocalLogShapeTest`, emulator UAT |

---

## 7. MANDATORY — failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| Third-party app sends non-`ACTION_ASSIST` intent to `VoiceInputActivity` | External app | `VoiceInputActivity` | Nothing (finishes silently with no animation, toast, or settings redirect) | Unchanged | N/A |
| Third-party app attaches unknown `Parcelable` (external) extra to `VoiceInputActivity` | External app | `VoiceInputActivity` | No crash (`mExtras` (external) never unparcelled); if `ACTION_ASSIST`, plain toggle; otherwise silent finish | Unchanged | N/A |
| Missing command or corrupted extras on `InternalVoiceLauncherActivity` (proposed) | Malformed internal/test intent | `InternalVoiceLauncherActivity` (proposed) | Nothing (fails closed, logs error when unreadable, finishes cleanly) | Unchanged | User retries trigger |
| `DictationSessionService.sendCommand` throws on start/toggle | Android FGS/system restriction | `VoiceInputActivity` / `InternalVoiceLauncherActivity` (proposed) | Existing toast: `"Dictation service could not start"` | Unchanged | User retries trigger |
| `DictationTileService` taps `"Tap to stop"` right after take ended to `IDLE` | Stale tile / auto-stop race | `DictationTileService` | No crash, zero new recording; tile refreshes immediately to `"EnviousWispr / Tap to dictate"` | Unchanged | N/A |
| `DictationTileService` taps `"Tap to dictate"` on lock screen and cancels unlock | User cancels keyguard prompt | `DictationTileService` | Phone stays locked, microphone never opens, nothing copied to clipboard | Unchanged | Unlock phone and tap tile again |
| `DictationTileService` `unlockAndRun` (external) / `startActivityAndCollapse` (external) throws on binder disconnect | SystemUI tile detach race | `DictationTileService` | No crash; logged via `DebugLogger.error` | Unchanged | Tap tile again |
| Non-shell app calls `DeveloperLogProvider` `stopDictation`/`cancelDictation` | Untrusted app | `DeveloperLogProvider` | `SecurityException` (external) thrown to caller; user dictation unaffected | Unchanged | N/A |

---

## 8. MANDATORY — caller-visible signals audit

- `VoiceInputActivity` rejection (`resolveExternalCommand(action) == null`): finishes silently with no Toast, no `SettingsActivity` launch, and no `DictationSessionService.sendCommand` call.
- `InternalVoiceLauncherActivity.parseIntent` (proposed) returning `null`: fails closed (no dispatch) on missing command or extra-read exception rather than defaulting to `ACTION_TOGGLE`.
- `DictationTileService` reads both `qsTile` (`TileAffordance` (proposed)) and `DictationSurfaceState.read(this)`, refreshes `qsTile` on stale non-start clicks, and re-reads `!isLocked && readPhase() == IDLE` inside `unlockAndRun` (external); `DictationTileService` never writes `DictationSurfaceState` (single owner remains `DictationSessionService`).
- `DeveloperLogProvider` `STATUS` adds `dictationControl=stop,cancel` for `silent-audio/run.py` preflight; `stopDictation`/`cancelDictation` return `Bundle(action, dispatched)` without throwing when already idle.
- `TriggerSource` wire strings (`"assist"`, `"tile"`, `"app"`, `"unknown"`): unchanged (`TriggerSourceTest.theWireVocabularyIsPinned`).

---

## 9. MANDATORY — fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Exported `VoiceInputActivity` action check | `incoming?.action == Intent.ACTION_ASSIST` | Incoming `Intent.action` string | Only Android/Samsung Assist shortcut uses `ACTION_ASSIST`; extras are untrusted | Equals `Intent.ACTION_ASSIST` exactly | Return `null` and finish silently | `VoiceInputActivity` |
| Internal launcher command & extra parse | `runCatching { resolveCommand(...) }.getOrNull()` | `InternalVoiceLauncherActivity` (proposed) | Corrupted or omitted flags cannot be guessed as `ACTION_TOGGLE` | Explicit command flag and clean extra read | Return `null` (fail closed), finish | `InternalVoiceLauncherActivity` (proposed) |
| Tile stale `"Tap to stop"` vs live `IDLE` | `readTileAffordance(qsTile?.state, qsTile?.subtitle)` + `DictationSurfaceState.read(this)` | Published `Tile` affordance + session surface state | User tapped what SystemUI displayed; start requires both visible `START` and live `IDLE` | `affordance == START && phase == IDLE` | Send idempotent `ACTION_STOP` (for `STOP`) and `syncTile(IDLE)` | `DictationTileService` |
| Tile post-unlock state re-check | `!isLocked && DictationSurfaceState.read(this) == Phase.IDLE` | `TileService.isLocked` (external) + `DictationSurfaceState` | Keyguard and surface state can change during async unlock | Unlocked AND `IDLE` | Do not launch `InternalVoiceLauncherActivity` (proposed) | `DictationTileService` |
| `adb shell` stop/cancel caller auth | `checkCallingPermission(DUMP)` + `Binder.getCallingUid() == Process.SHELL_UID` | `DeveloperLogProvider.requireShellAndDump()` | Enforced by Android Binder UID + manifest permission across debug and Play release builds | `DUMP` granted AND `SHELL_UID` | Throw `SecurityException` (external) | `wispr_eyes.py`, `silent-audio/run.py`, `SilentAudio.java` |

---

## 10. File-by-file changes

Production (`app/src/main/` and `app/proguard-rules.pro`):
1. `app/src/main/AndroidManifest.xml` — add non-exported `InternalVoiceLauncherActivity` (proposed) with the four transient launcher flags; keep exported `VoiceInputActivity` with `ACTION_ASSIST`.
2. `app/src/main/java/com/envi/wispr/ui/VoiceLauncher.kt` (proposed) — new `internal` shared trampoline helper (`VoiceLauncherCommand` (proposed), window setup, start-only `DeviceTier`/`RECORD_AUDIO` gate, `DictationSessionService.sendCommand` dispatch, animation-free finish).
3. `app/src/main/java/com/envi/wispr/ui/VoiceInputActivity.kt` — strip all extras; restrict strictly to `ACTION_ASSIST` → `ACTION_TOGGLE` + `TriggerSource.ASSIST`; add `onNewIntent` (external); delegate to `VoiceLauncher.kt` (proposed).
4. `app/src/main/java/com/envi/wispr/ui/InternalVoiceLauncherActivity.kt` (proposed) — new non-exported trampoline with `EXTRA_*` constants, `triggerOf`, explicit-command fail-closed `resolveCommand` (proposed), fail-closed `runCatching` `parseIntent` (proposed), and `onNewIntent` (external).
5. `app/src/main/java/com/envi/wispr/shortcuts/DictationTileService.kt` — shared tile labels/subtitles, `TileAffordance` (proposed) + `readTileAffordance` (proposed), consolidated `handleDictationTileClick` (proposed) with exhaustive `when (phase)`, `ACTION_STOP` inside `runCatching` on live `LISTENING` or stale `STOP`, `isLocked` (external) / `unlockAndRun` (external) + post-unlock re-check on `IDLE` + `START`, launching `InternalVoiceLauncherActivity` (proposed) with `EXTRA_START` + `TriggerSource.TILE`.
6. `app/src/main/java/com/envi/wispr/paste/RecordingAccessibilityOverlay.kt` — switch bubble fallback launch target from `VoiceInputActivity` to `InternalVoiceLauncherActivity` (proposed).
7. `app/src/main/java/com/envi/wispr/ui/SettingsActivity.kt` — line 179 ONLY: launch `InternalVoiceLauncherActivity` (proposed) with explicit `EXTRA_TOGGLE = true` and `TriggerSource.APP.wire` (zero import changes, zero edits near PR #700 / #712 / `fix-onboarding-flow` ranges).
8. `app/src/main/java/com/envi/wispr/debug/DeveloperLogProvider.kt` — add `STOP_DICTATION` / `CANCEL_DICTATION` (`stopDictation` / `cancelDictation`) strictly after `requireShellAndDump()` (sending `ACTION_STOP`/`ACTION_CANCEL` inside `runCatching`) and expose `dictationControl=stop,cancel` in `STATUS`.
9. `app/proguard-rules.pro` — keep `VoiceInputActivity`, `InternalVoiceLauncherActivity` (proposed), and `InternalVoiceLauncherActivity$Companion` (proposed) for release/`androidTest` pairing.

Allowlist, UAT scripts, and tests:
10. `scripts/visibility-allowlist.txt` — add `InternalVoiceLauncherActivity` (proposed).
11. `scripts/uat/wispr_eyes.py`, `scripts/uat/test_wispr_eyes.py`, `scripts/uat/dictate-once.sh`, `scripts/uat/silent-audio/run.py`, `scripts/uat/silent-audio/SilentAudio.java`, `scripts/uat/silent-audio/test_run.py` — send `-a android.intent.action.ASSIST` to `VoiceInputActivity` for start/toggle, call `DeveloperLogProvider` `stopDictation`/`cancelDictation` for stop/cancel (with `STATUS` preflight in `silent-audio/run.py`), and update both Python test suites.
12. `app/src/androidTest/java/com/envi/wispr/VoicePipelineDeviceTest.kt` — line 983 start sends `ACTION_ASSIST` to `VoiceInputActivity`; lines 949-950, 992-993, 1054-1055 stop/cancel target `InternalVoiceLauncherActivity` (proposed).
13. `app/src/test/java/com/envi/wispr/paste/ComponentMemberVisibilityTest.kt` — register `InternalVoiceLauncherActivity` (proposed).
14. `app/src/test/java/com/envi/wispr/paste/LipsBubbleWiringTest.kt` — update launcher assertions (lines 26 and 125-133 only, far from PR #709's line 49) to verify both `InternalVoiceLauncherActivity` (proposed) (explicit command, non-exported) and hardened `VoiceInputActivity`.
15. `app/src/test/java/com/envi/wispr/ui/TriggerSourceTest.kt` — verify `VoiceInputActivity.resolveExternalCommand` (proposed) (`ACTION_ASSIST` → `ASSIST`, others rejected) and `InternalVoiceLauncherActivity.triggerOf` (proposed).
16. `app/src/test/java/com/envi/wispr/ui/VoiceLauncherSecurityTest.kt` (proposed) — new unit test suite for F-02 (`ACTION_ASSIST` gating, zero extra reads on `VoiceInputActivity`, explicit-command fail-closed + `BadParcelableException` (external) fail-closed on `InternalVoiceLauncherActivity` (proposed), manifest export/transient flags, `onNewIntent` (external) overrides, `SettingsActivity` explicit `EXTRA_TOGGLE` + `TriggerSource.APP`, and `DeveloperLogProvider` `stopDictation`/`cancelDictation` `requireShellAndDump()` guard).
17. `app/src/test/java/com/envi/wispr/shortcuts/DictationTileServiceTest.kt` (proposed) — new unit test suite for F-03 (full `Phase × TileAffordance × isLocked` matrix including stale `"Tap to stop"` when live phase is `IDLE`, `ACTION_STOP` instead of `ACTION_TOGGLE`, `runCatching` exception survival, `unlockAndRun` (external) cancel/state-change/re-lock guards, and wiring assertions).

---

## 11. Testing

1. **Class of every new test:**
   - **Product Outcome** (`VoiceLauncherSecurityTest` (proposed) behavioral rows, `DictationTileServiceTest` (proposed) behavioral rows):
     - F-02: when this fails, a third-party app can inject internal control extras or spoof telemetry/tokens via `VoiceInputActivity`, crash `VoiceInputActivity` with an unknown `Parcelable` (external) extra, a missing internal command silently starts recording, or a rapid `singleTop` press is dropped.
     - F-03: when this fails, tapping `"Tap to stop"` right after auto-stop crashes the app or restarts recording, or tapping the tile on a locked screen starts microphone capture without unlocking.
   - **Observability Contract** (`TriggerSourceTest`): pins `ASSIST`, `TILE`, `APP`, `UNKNOWN` trigger mapping across the split launchers.
   - **Drift Guard** (`LipsBubbleWiringTest`, `ComponentMemberVisibilityTest`, `LocalLogShapeTest`, manifest/source assertions in `VoiceLauncherSecurityTest` (proposed) and `DictationTileServiceTest` (proposed)): pins `android:exported="false"` on `InternalVoiceLauncherActivity` (proposed), absence of extra reads on `VoiceInputActivity`, `onNewIntent` (external) overrides, `ACTION_STOP` usage in `DictationTileService`, `DeveloperLogProvider` `requireShellAndDump()` ordering, and visibility allowlist parity.
   - **Harness Contract** (`scripts/uat/test_wispr_eyes.py`, `scripts/uat/silent-audio/test_run.py`): pins `ACTION_ASSIST` start/toggle, `devlog` stop/cancel, and pre-mic `dictationControl` preflight.
2. **What revert would turn it red?**
   - Revert `VoiceInputActivity` to accept `null`/non-`ACTION_ASSIST` actions or read extras → `VoiceLauncherSecurityTest` (proposed) & `TriggerSourceTest` fail.
   - Remove `runCatching` or restore default `ACTION_TOGGLE` in `InternalVoiceLauncherActivity.parseIntent` / `resolveCommand` (proposed) → `VoiceLauncherSecurityTest` (proposed) fails.
   - Remove `onNewIntent` (external) from `VoiceInputActivity` or `InternalVoiceLauncherActivity` (proposed) → `VoiceLauncherSecurityTest` (proposed) fails.
   - Restore `ACTION_TOGGLE`, remove `runCatching`, drop `TileAffordance.STOP` stale-tile guard, or bypass `isLocked`/`unlockAndRun` (external) in `DictationTileService` → `DictationTileServiceTest` (proposed) fails.
   - Remove `requireShellAndDump()` before `stopDictation`/`cancelDictation` → `LocalLogShapeTest` & `VoiceLauncherSecurityTest` (proposed) fail.
3. **What is deliberately NOT tested in JVM unit tests, and why?**
   - Real Android `ActivityManagerService` (external) cross-UID `SecurityException` (external) enforcement on `exported="false"`, real `BadParcelableException` (external) IPC unparcelling, real `TileService.unlockAndRun` (external) keyguard dismissal, SystemUI stale-tile timing, physical Samsung side-button hardware mapping, and real `VoicePipelineDeviceTest` instrumentation launches require a live Android OS and are verified via `@uat-verifier` on the Android 17 emulator (§11.1) and the founder's S26 phone pass.

### 11.1 Hardware UAT spec

- **Subsystem:** heart path (entry-point triggers into `DictationSessionService`)
- **Recipe:** Run by `@uat-verifier` on the disposable `EnviousWispr_Android_17` emulator (and mandatory founder S26 phone pass before merge per `delivery.md`):
  1. **F-02 negative security checks (`VoiceInputActivity` & `InternalVoiceLauncherActivity` (proposed)):**
     - `adb shell am start -n com.envi.wispr/.ui.VoiceInputActivity` (no `ACTION_ASSIST`) → verify zero session start in logcat (`DictationSession`) and mic stays closed.
     - `adb shell am start -n com.envi.wispr/.ui.VoiceInputActivity --ez start true --es trigger_source tile` → verify rejected (zero session start).
     - `adb shell am start -n com.envi.wispr/.ui.InternalVoiceLauncherActivity --ez start true` from `adb shell` (UID 2000) → verify OS refuses with `SecurityException` (external) / `Permission Denial` (`not exported`).
     - During an active take, `adb shell am start -n com.envi.wispr/.ui.VoiceInputActivity --ez cancel true` (no `ACTION_ASSIST`) → verify active take is NOT cancelled.
  2. **F-02 positive `ACTION_ASSIST`, Settings button, `devlog` stop/cancel, and `VoicePipelineDeviceTest` checks:**
     - `adb shell am start -a android.intent.action.ASSIST -n com.envi.wispr/.ui.VoiceInputActivity` → verify take starts with `trigger=assist`; verify `content call --uri content://com.envi.wispr.devlog --method stopDictation` and `cancelDictation` cleanly end takes without force-stop; verify `wispr_eyes.py` end-to-end take succeeds.
     - Open `SettingsActivity` and tap the in-app dictate button → verify dictation starts via `InternalVoiceLauncherActivity` (proposed) with `trigger=app`.
     - Verify `VoicePipelineDeviceTest` compiles (`:app:compileDebugAndroidTestKotlin`) and `SideButtonRun` (`ACTION_ASSIST` start + `InternalVoiceLauncherActivity` (proposed) stop/cancel) runs cleanly via `am instrument` on the emulator.
  3. **F-03 `DictationTileService` stop, stale-Stop-affordance, and lock-screen checks:**
     - Unlock emulator, tap Quick Settings tile when `IDLE` (`"Tap to dictate"`) → verify dictation starts (`LISTENING`) via `InternalVoiceLauncherActivity` (proposed).
     - Tap Quick Settings tile while `LISTENING` (`"Tap to stop"`) → verify `ACTION_STOP` ends the take cleanly without starting a second take or crashing.
     - **Stale `"Tap to stop"` mismatch check:** Count this check as passed ONLY if the previous session has fully ended (capture closed and surface `IDLE`), SystemUI still visibly shows `"Tap to stop"` when tapped, and the tap starts zero new takes while refreshing the tile to `"Tap to dictate"`. If the emulator run cannot reliably capture that narrow SystemUI redraw overlap, record the SystemUI overlap check honestly as `NOT VERIFIED` and report the `DictationTileServiceTest` (proposed) handler proof separately.
     - Lock emulator (with PIN/keyguard), open Quick Settings shade, tap EnviousWispr tile → verify unlock prompt appears and cancelling unlock leaves microphone closed (`IDLE`, zero `recording_start` in logcat).
  4. **Founder S26 phone pass (Play release build, before merge):**
     - Press the mapped physical Samsung side button twice to verify start/stop delivery on hardware.
     - Run one complete `scripts/uat/silent-audio/run.py` take against the candidate Play build, and run one interrupted cleanup where the device helper (`SilentAudio.java`) is interrupted during a confirmed active take with host-side cancel withheld, verifying that the helper's own `content call` cancel ends that take and closes the microphone.
- **Expected observation:** All negative cross-app attempts produce zero recording/cancel/crash; `ACTION_ASSIST`, Settings dictate button (`trigger=app`), and unlocked tile takes complete normally; stale `"Tap to stop"` click starts zero takes; locked tile requires unlock; `devlog` stop/cancel works cleanly without force-stop; zero crashes in `logcat` (`AndroidRuntime` (external)).
- **Phone state to restore afterwards:** Restore lock-screen/keyguard state and ensure no active dictation or accessibility setting drift remains.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `VoiceLauncherSecurityTest` (proposed) | Product Outcome + Drift Guard | Exported `VoiceInputActivity` is `ACTION_ASSIST`-only with no extra reads; `InternalVoiceLauncherActivity` (proposed) fails closed on missing command and `BadParcelableException` (external); manifest export & `onNewIntent` (external) invariants; `SettingsActivity` passes explicit `EXTRA_TOGGLE`; `DeveloperLogProvider` guards stop/cancel | Removing `ACTION_ASSIST` check, reading extras on `VoiceInputActivity`, dropping `runCatching`/explicit-command check, exporting `InternalVoiceLauncherActivity` (proposed), deleting `onNewIntent` (external), or dropping `requireShellAndDump()` |
| `DictationTileServiceTest` (proposed) | Product Outcome + Drift Guard | Full `Phase × TileAffordance × isLocked` matrix including stale `"Tap to stop"` at `IDLE`, `ACTION_STOP` on `LISTENING`, `runCatching` exception survival, `unlockAndRun` (external) cancel/re-check guards | Restoring `ACTION_TOGGLE`, removing `runCatching`, dropping `TileAffordance.STOP` guard, or bypassing `isLocked`/`unlockAndRun` (external) |
| `TriggerSourceTest` | Observability Contract | `VoiceInputActivity` maps `ACTION_ASSIST` → `ASSIST` only; `InternalVoiceLauncherActivity` (proposed) maps wire extras without guessing | Defaulting missing/garbage extra or letting `VoiceInputActivity` read `EXTRA_TRIGGER_SOURCE` |
| `LipsBubbleWiringTest` | Drift Guard | Bubble fallback targets non-exported `InternalVoiceLauncherActivity` (proposed) with `EXTRA_START` + `EXTRA_REQUEST` | Switching overlay back to `VoiceInputActivity` or removing `EXTRA_START`/`EXTRA_REQUEST` |
| `ComponentMemberVisibilityTest` + `LocalLogShapeTest` + `scripts/check-visibility.py` | Drift Guard | `InternalVoiceLauncherActivity` (proposed) allowlisted with no public Kotlin API; `DeveloperLogProvider` keeps `DUMP` + `SHELL_UID` gate on all entries | Exposing public Kotlin member, omitting allowlist entry, or bypassing `requireShellAndDump()` |
| `python3 scripts/uat/test_wispr_eyes.py` + `python3 scripts/uat/silent-audio/test_run.py` | Harness Contract | `wispr_eyes.py` and `silent-audio/run.py` use `ACTION_ASSIST` start/toggle, `devlog` stop/cancel, and pre-mic `dictationControl` check | Reverting UAT commands or dropping preflight check |

---

## 12. Blast radius & rollback

- **Modules touched:** `:app` (`main`, `test`, `androidTest`, `proguard-rules.pro`), `scripts/visibility-allowlist.txt`, `scripts/uat/`, `docs/feature-requests/`.
- **Deliberately NOT touched:** `DictationSessionService.kt`, `DictationSessionCoordinator.kt` (owned by PR #709), `SettingsActivity.kt` outside line 179 (owned by PRs #700, #712, `fix-onboarding-flow`), `OnboardingScreen.kt`, `ModelDelivery*.kt`, `app/src/debug/`, `:llama-android`, `:mnn-android`, `:accelerator-benchmark`, `native/`.
- **Rollback:** `git revert <merge-commit>` cleanly restores the single-activity `VoiceInputActivity` manifest entry, prior `DictationTileService.onClick()`, `DeveloperLogProvider`, and UAT script commands with zero schema or persisted-preference changes.

---

## 13. Ship criteria specific to THIS change

**Target:** Pass if 0 unit test failures/errors/skips (`tests > 0`, `failures=0`, `errors=0`, `skipped=0`), 0 visibility hits, 0 unresolved cited symbols, `:app:compileDebugAndroidTestKotlin` succeeds, `test_wispr_eyes.py` and `silent-audio/test_run.py` pass with 0 failures, and Android 17 emulator UAT confirms `VoiceInputActivity` rejects non-`ACTION_ASSIST`/forged extras without crash while `DictationTileService` stops via `ACTION_STOP` (including stale `"Tap to stop"` taps) and gates locked `IDLE` taps behind unlock | Verify: `scripts/measure-tests.sh && ./gradlew :app:compileDebugAndroidTestKotlin --console=plain && scripts/check-visibility.py && scripts/check-cited-symbols.py && python3 scripts/uat/test_wispr_eyes.py && python3 scripts/uat/silent-audio/test_run.py`

- [ ] Exported `VoiceInputActivity` ignores non-`ACTION_ASSIST` launches and all intent extras without crashing on malformed `Parcelable` (external) payloads, and handles rapid `singleTop` re-entry via `onNewIntent` (external).
- [ ] Non-exported `InternalVoiceLauncherActivity` (proposed) requires an explicit command extra, fails closed on unreadable extras, and cleanly serves `DictationTileService`, `RecordingAccessibilityOverlay`, `SettingsActivity` (`EXTRA_TOGGLE` + `TriggerSource.APP`), and `VoicePipelineDeviceTest`.
- [ ] Quick Settings tile stops active dictation (and stale `"Tap to stop"` taps) via `ACTION_STOP` inside `runCatching` with zero new recording or crash, and never starts recording behind the lock screen without unlocking first.
- [ ] `DeveloperLogProvider` `stopDictation`/`cancelDictation` (`DUMP` + `SHELL_UID`) keeps both debug and Play release UAT scripts working without force-stop fallback or weakened security.

## 13b. Known limits

1. **Accepted residual on exported `ACTION_ASSIST`:** Samsung's side-button shortcut requires an unpermissioned exported `<activity>` accepting `android.intent.action.ASSIST`, so any installed app can still send a bare `ACTION_ASSIST` intent to `VoiceInputActivity` (toggling dictation with Android's system mic indicator and visible recorder pill, recorded as `TriggerSource.ASSIST` per `TriggerSource.kt:9`). An in-app confirmation modal would break eyes-free side-button dictation and is deliberately not added; physical Samsung side-button behavior is qualified during the founder's S26 phone pass before merge.
2. **Pre-fix Play APK preflight in `silent-audio/run.py`:** `scripts/uat/silent-audio/run.py` checks `DeveloperLogProvider`'s `STATUS` bundle for `dictationControl=stop,cancel` before arming the virtual audio injector and fails closed before opening the microphone if run against an older Play build predating this PR.
3. **Host-side `SilentAudio.java` compilation & device-side cancel proof:** The Python mock suite (`scripts/uat/silent-audio/test_run.py`) covers host orchestration only (it mocks `javac`/`d8`/`app_process`). Compiling and executing `scripts/uat/silent-audio/SilentAudio.java`—including verifying its device-side emergency `content call` cancel with host-side cancel withheld—is performed during the candidate Play-build device pass (§11.1 step 4).

## 14. Open questions

None.

## 15. Related

- Audit source: `native-onboarding-audit.md` (`F-02`, `F-03`).
- Sibling PRs kept conflict-free: PR #700 (`SettingsActivity.kt`), PR #709 (`DictationSessionService.kt`, `DictationSessionCoordinator.kt`, `LipsBubbleWiringTest.kt:49`), PR #712 (`SettingsActivity.kt`).
- Prior context: `#135` (floating bubble fallback), `#176` (`TriggerSource`), `#192` (launcher never pins target), `#260` (`MinSdkBranchesTest`), `#261`/`#275` (`ComponentMemberVisibilityTest`), `#378 D10` (`DeveloperLogProvider`), `#449` (`DeviceTier.BLOCKED`).
