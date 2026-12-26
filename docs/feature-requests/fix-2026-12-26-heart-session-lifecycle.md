# Fix Heart-Path Session Lifecycle & Multi-Process Teardown Defects (F-01, F-02, F-03, F-04, F-09) — 2026-12-26

GitHub issue: none (verified Heart Audit findings `F-01`, `F-02`, `F-03`, `F-04`, `F-09`). Tier: LARGE. Status: APPROVED (founder autopilot 2026-12-26).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code
mixed_pr: true

Detected lanes for this branch:
- `Code`: `app/src/main/java/com/envi/wispr/ui/**`, `app/src/main/java/com/envi/wispr/shortcuts/DictationNotificationController.kt`, `app/src/debug/java/com/envi/wispr/debug/ForegroundProbeService.kt`, `app/src/test/java/com/envi/wispr/**`, `app/src/androidTest/java/com/envi/wispr/ui/SessionForegroundDeviceTest.kt` -> required obligations `tests`, `visibility`, `codex-review`, `hardware-uat`.
- `Docs/dev-tooling`: `docs/feature-requests/fix-2026-12-26-heart-session-lifecycle.md` -> required obligation `cited-symbols`.

**PAR rows closed:** none (reliability and lifecycle fixes for already-shipped heart-path dictation, cancellation, Quick Settings tile, and multi-process service bindings).

**Hardware UAT:** Y

Plain-English success criteria: On the disposable Android 17 emulator acceptance target, a user dictates back-to-back into an editor, triggers a real `startForegroundService()` command when foreground ownership is absent (`FOREGROUND_SERVICE_TYPE_NONE`) without crashing, stops and immediately cancels with the exact raw PCM file removed and no false capture error toast, and uses the Quick Settings tile after a service-only `DictationSessionService` stop (same main process PID via app instrumentation) to start a fresh take.

## Preface — User Rubric

1. **Who is this user in this moment?** **Diana Foster** (senior PM, healthtech) dictating rapid back-to-back Slack and Gmail replies on her Android phone while walking between meetings, and **Aaron Wu** (front-end engineer with RSI) relying on the floating bubble, Samsung side button, and Quick Settings tile without touching the keyboard.
2. **Why would they want this?** "When I dictate two messages in a row or cancel right after hitting stop, the app should never crash, stick my Quick Settings tile on 'Working locally', flash a scary audio error, or freeze on a spinner for minutes."
3. **How would they invoke it?** Voluntarily across all existing dictation entry points (floating lips bubble tap/hold, Samsung side button via `VoiceInputActivity`, Quick Settings tile `DictationTileService`, notification Cancel action, and in-app Mic).
4. **What app are they in?** Gmail, Slack, WhatsApp, Chrome, Messages, and Android Quick Settings shade.
5. **What is their natural input?**
   - "Let's move the Q3 launch review to Thursday at two and send the deck tonight."
   - "Wait, actually cancel that—I'll reply after standup."
   - "Hey Sarah, saw your note on the staging build, looking at it right now."
   - "Can you confirm whether the clinic pilot has the updated consent PDF?"
   - "Quick update: the PR is green and ready for another pass."
6. **What does success feel like?** Dictation stays invisible and predictable: back-to-back takes start cleanly without crashing auto-paste, cancelling right after Stop ends quietly with a cancel haptic only after capture closes safely, the Quick Settings tile always returns to idle after service teardown, and a dead speech/polish/audio binding fails or falls back immediately.
7. **What does wrong-not-broken look like?** A user taps Stop then immediately taps Cancel and gets a scary `"Audio capture did not finish safely. Try again."` toast (or receives a fake cancel haptic when capture actually failed to close), or the Quick Settings tile stays stuck on `"Working locally"` and ignores every tap until they force-stop the app.
8. **What would a power user hack around this to get?** Force-stopping the app in Android App Info to unbrick the Quick Settings tile (which also clears Accessibility auto-paste permission) or re-toggling Accessibility after a `ForegroundServiceDidNotStartInTimeException` (external) kills the main process.
9. **What level of control would they want?** Zero new settings; these are correctness invariants of the existing heart path and cancel/tile controls.

### Cross-persona check

All seven personas (**Priya Ramachandran**, **Marcus Weber**, **Diana Foster**, **Dr. Elena Vasquez**, **Aaron Wu**, **Meera Patel**, **Frank Chen**) share the same expectation: reliable heart-path dictation, honest capture-close alerts, immediate cleanup of cancelled audio (**Dr. Elena Vasquez** especially cares that cancelled raw PCM audio is deleted immediately rather than lingering in cache), and a working fallback tile (**Frank Chen** and **Aaron Wu**). No persona conflict exists.

---

## 0. TL;DR

Fix five verified heart-path session lifecycle defects from the 2026-12-26 Heart Audit (`F-01` P0, `F-02` P1, `F-03` P1, `F-04` P1, `F-09` P2) across `SessionForeground.kt`, `DictationNotificationController.kt`, `DictationSessionService.kt`, `SessionHost.kt`, `DictationSessionCoordinator.kt`, `PipelineLinks.kt`, `PipelineBindings.kt`, and `SpeechWait.kt`:
1. **F-01 (P0):** Always promote to foreground on `EXTRA_FOREGROUND_COMMAND` whenever `foregroundServiceType == ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE` (including degraded `BACKGROUND_CONTINUATION`) via a pure `ensureForegroundForCommand` helper in `SessionForeground.kt` backed by a minimal fallback notification `DictationNotificationController.minimal` so a rich-notification failure never skips `startForeground()`; remove premature foreground teardown from `finishSession()` and **delete** the unused `SessionHost.removeForegroundAndDismiss` (removed) seam so `DictationSessionService.onDestroy()` is the sole owner of foreground removal.
2. **F-02 (P1):** Reset `DictationSurfaceState.Phase.IDLE` in `DictationSessionCoordinator.destroy()` whenever teardown interrupts a non-`IDLE` session so `DictationTileService` is never permanently bricked while the main process stays alive.
3. **F-03 (P1):** Reserve cancel before publishing `IDLE` or playing `HapticCue.SESSION_CANCELED` whenever capture is still bound and closing (`capture.isBound && !capture.endingArrived`) across both `cancelProcessing()` and `cancelCaptureAndFinish()`. In one shared `commitCancelledTake` path, delete the ending PCM and commit the requested cancel only when `captureCloseState` is true; otherwise commit `CAPTURE_CLOSE_UNSAFE_ON_CANCEL` and run `endAsFailure(...)` (whether protection is enabled or disabled).
4. **F-04 (P1):** Propagate terminal `onBindingDied` / `onNullBinding` across all three bindings in `PipelineBindings`: `asrConnection` -> `onSpeechBindingDied` -> `SpeechWait.bindingDied` -> immediate `ASR_PROCESS_DIED` (preserving `#365` post-answer polish continuity); `polishConnection` -> `onPolishDisconnected` (immediate deterministic fallback before watchdog); `audioConnection` -> direct `unbindService` once via `releaseAudioBinding` -> `onCaptureDisconnected` settling `PROCESSING` before `Ended` (`CAPTURE_CLOSE_UNSAFE`) and `CANCELLING` with `pendingCancel` (`CAPTURE_CLOSE_UNSAFE_ON_CANCEL`) immediately instead of waiting 3 s for `onCaptureSilent()`.
5. **F-09 (P2):** Confine all `learnedWarmup` / `learnedWarmupJob` reads, writes, cancellation, and closing strictly to the main thread via `closeLearnedWarmupOnMain` (called in `beginSession()`, dispatched on `finishSession()` entry, and called in `destroy()`—no redundant second close in `finishSession()`'s final block), launching `learnedWarmupJob` only after `take` is published and guarding warmup invocation on live session state.

Tier: **LARGE** (heart-path session ownership). Verified by deterministic JVM Product Outcome, concurrency/race, and drift-guard unit tests (`scripts/measure-tests.sh`), visibility/citation checks, Pipe-First Codex review, and emulator UAT + `SessionForegroundDeviceTest` via `@uat-verifier`.

**Consolidation:** Consolidates four duplicated session-lifecycle sites into single owners: (1) incoming foreground-command promotion into `ensureForegroundForCommand` in `SessionForeground.kt`, and foreground teardown solely into `DictationSessionService.onDestroy()` (deleting dead `SessionHost.removeForegroundAndDismiss` (removed)); (2) cancel completion, `captureCloseState` verification, PCM deletion, and acknowledgement into one `commitCancelledTake` helper; (3) terminal `ServiceConnection` handling uniformly across `audioConnection`, `asrConnection`, and `polishConnection` in `PipelineBindings.kt` plus shared `failPendingProcessingClose` / `failPendingCancelClose` helpers in `DictationSessionCoordinator.kt`; and (4) `learnedWarmup` / `learnedWarmupJob` teardown into one main-thread helper `closeLearnedWarmupOnMain`.

## 1. Problem

All five defects were verified directly in the current `origin/main` source tree:

- **F-01 [P0] — Main-process FGS crash (`ForegroundServiceDidNotStartInTimeException` (external)):**
  - `DictationSessionService.sendCommand` (`app/src/main/java/com/envi/wispr/ui/DictationSessionService.kt:88`) sends `ACTION_START` and `ACTION_TOGGLE` via `ContextCompat.startForegroundService` with `EXTRA_FOREGROUND_COMMAND = true`.
  - `DictationSessionService.onStartCommand` (`app/src/main/java/com/envi/wispr/ui/DictationSessionService.kt:336`) checks `if (!coordinator.hasAdmittedTake && foregroundServiceType == ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE)`. When an admitted take is running with `foregroundServiceType == NONE` (degraded `BACKGROUND_CONTINUATION`), any subsequent `ACTION_TOGGLE` or `ACTION_START` skips `promoteToForeground()`, leaving AMS's FGS start requirement unsatisfied and crashing the main process (killing `PasteAccessibilityService` uncleanly).
  - Additionally, `promoteSessionForeground` (`app/src/main/java/com/envi/wispr/ui/SessionForeground.kt:45`) returns before calling `platform.start(...)` if rich notification construction throws, which can leave an `EXTRA_FOREGROUND_COMMAND` unsatisfied before `stopSelf()` runs.
  - Independently, `DictationSessionCoordinator.finishSession()` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:1556`) calls `host.removeForegroundAndDismiss()` (`stopForeground(STOP_FOREGROUND_REMOVE)`) *before* `surface.hide()` and `host.stopSelfNow()`, dropping the service out of foreground while still alive and exposing a back-to-back `startForegroundService()` window where `hasAdmittedTake == true` and `foregroundServiceType == NONE`.
- **F-02 [P1] — Permanently bricked Quick Settings tile:**
  - `DictationSessionCoordinator.publishLive()` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:949`) writes `DictationSurfaceState.Phase.LISTENING` and `enterProcessing()` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:1006`) writes `DictationSurfaceState.Phase.PROCESSING`.
  - `DictationSessionCoordinator.destroy()` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:1589`) hides `surface` but never resets `DictationSurfaceState` to `IDLE`. Because `PasteAccessibilityService` keeps the main process alive across service-only teardown, `ModelBootstrapApplication` (`app/src/main/java/com/envi/wispr/models/ModelBootstrapApplication.kt:179`) does not re-run; `DictationTileService.onClick()` (`app/src/main/java/com/envi/wispr/shortcuts/DictationTileService.kt:39`) permanently returns early on `PROCESSING` (`"Working locally"`).
- **F-03 [P1] — False capture-close error toast, premature cancel acknowledgement, and leaked raw PCM file on quick Stop -> Cancel:**
  - `stopAndTranscribe()` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:954`) moves `state` to `PROCESSING` immediately while `AudioCaptureService.endTakeLocked()` (`app/src/main/java/com/envi/wispr/audio/AudioCaptureService.kt:838`) arms `STOP_GRACE_MS` (250 ms) before emitting `onCaptureClosed(true)` and `onEnded`.
  - `cancelProcessing()` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:1381`) commits `CANCELLED_PROCESSING` and calls `finishSession()` immediately without waiting for `onCaptureClosed` / `onTakeEnded` when `capture.isBound && !capture.endingArrived`. As a result, protected takes observe `captureCloseState != CaptureCloseState.SAFE` (`DictationSessionCoordinator.kt:1537`) and show the false `"Audio capture did not finish safely. Try again."` toast, and neither protected nor unprotected takes delete `ending.audioFilePath`.
  - Furthermore, both `cancelCaptureAndFinish()` (`DictationSessionCoordinator.kt:1345`) and `cancelProcessing()` (`DictationSessionCoordinator.kt:1399`) publish `IDLE` and play `HapticCue.SESSION_CANCELED` before capture closes when protection is off, and `onTakeEnded` (`DictationSessionCoordinator.kt:889`) commits cancellation without verifying `captureCloseState`, hiding `Closed(false)` as a silent successful cancel when protection is off.
- **F-04 [P1] — 20–320 s hang on `:asr` `onBindingDied` / `onNullBinding`, silent stall on `:polish` binding loss, and 3 s delay / missing unbind on terminal `:audio` loss:**
  - `PipelineBindings.asrConnection` (`app/src/main/java/com/envi/wispr/ui/PipelineBindings.kt:83`) calls `clearSpeech()` in `onBindingDied` / `onNullBinding` without notifying `listener`, and `SpeechWait.disconnected(null)` (`app/src/main/java/com/envi/wispr/ui/SpeechWait.kt:73`) returns `Loss.WAITING` when `slot == null`. If `:asr` loses its binding permanently, the user stays stuck in `PROCESSING` until `AsrBounds.requestBoundMs` (20–320 s) expires.
  - `PipelineBindings.polishConnection` (`app/src/main/java/com/envi/wispr/ui/PipelineBindings.kt:106`) omits `onBindingDied` / `onNullBinding`, stalling local polish until the watchdog fires instead of falling back immediately.
  - `PipelineBindings.audioConnection` (`app/src/main/java/com/envi/wispr/ui/PipelineBindings.kt:61`) binds directly via `appContext.bindService` (`PipelineBindings.kt:130`) and omits `onBindingDied` / `onNullBinding` (missing direct `unbindService` cleanup), while `DictationSessionCoordinator.onCaptureDisconnected()` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:660`) handles only `STARTING` and `RECORDING`, leaving `PROCESSING` before `Ended` and `CANCELLING` with a `pendingCancel` waiting 3 s for `onCaptureSilent()`.
- **F-09 [P2] — Cross-thread race on `learnedWarmup` / `learnedWarmupJob`:**
  - `learnedWarmup` and `learnedWarmupJob` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:176`) are plain non-volatile `var` fields mutated on `mainDispatcher` inside `beginSession()` (`DictationSessionCoordinator.kt:447`) and `destroy()` (`DictationSessionCoordinator.kt:1650`), and concurrently mutated on `Dispatchers.IO` when `finishSession()` (`DictationSessionCoordinator.kt:1578`) is called from worker coroutines (`publishResult`, `onTakeEnded`, `failFromWorker`). In addition, `learnedWarmupJob` does not check `destroyed` / live `SessionState` / `take.arbiter.isOpen` before calling `prewarmLearnedUse.invoke(use)` and was launched before `take = TakeContext(...)` (`DictationSessionCoordinator.kt:502`).

## 2. Goals & non-goals

### 2.1 Goals
1. Satisfy Android's `startForegroundService()` FGS contract on every `EXTRA_FOREGROUND_COMMAND` delivery while `foregroundServiceType == FOREGROUND_SERVICE_TYPE_NONE` (including `BACKGROUND_CONTINUATION` and rich-notification construction failure via minimal fallback), and delete premature `removeForegroundAndDismiss` (removed) so `onDestroy()` solely owns foreground teardown.
2. Guarantee `DictationSurfaceState.Phase.IDLE` is restored when `DictationSessionCoordinator.destroy()` tears down any non-`IDLE` session.
3. Reserve cancel without premature `IDLE`/haptic acknowledgement whenever capture is still bound and closing (`capture.isBound && !capture.endingArrived`), and in one shared cancel-commit helper delete the ending PCM and commit cancellation only when `captureCloseState` is true (else `CAPTURE_CLOSE_UNSAFE_ON_CANCEL` + failure notice for both protected and unprotected takes).
4. Fail fast on terminal `onBindingDied` / `onNullBinding` across `:asr` (`ASR_PROCESS_DIED`, preserving `#365` post-answer polish continuity), `:polish` (immediate deterministic fallback before watchdog), and `:audio` (direct single `unbindService`, immediate `AUDIO_PROCESS_DIED` / `CAPTURE_CLOSE_UNSAFE` / `CAPTURE_CLOSE_UNSAFE_ON_CANCEL` while preserving post-`Ended` transcription/polish).
5. Eliminate cross-thread data races and post-teardown `:dictionary` binding leaks on `learnedWarmup` / `learnedWarmupJob` by confining all mutations to Main with a single close site per teardown path.
6. Keep `DictationSessionService` thin (`SessionOwnerShapeTest` 5 fields unchanged) and every `when` over app enums/sealed types exhaustive (`scripts/check-visibility.py`).

### 2.2 Non-goals
- Do not touch `EngineBindings.kt` (owned by sibling PR), `TakeRoute.kt` / `SilenceWriter.kt` (owned by sibling PR), `AudioCaptureService.kt`, `PolishService.kt`, `PasteAccessibilityService.kt`, or AIDL interfaces.
- Do not change user-facing error copy in `TakeNotices.kt`.
- Do not redesign `DictationSessionCoordinator` beyond thin, surgical fixes and focused helper consolidation.

## 2.5 Grounding brief — MANDATORY before §3

### 1. Trace producer → owner → consumer, end to end

Command used to trace all references across production, unit tests, and androidTests:
```
/usr/bin/grep -rn "PipelineController\.Listener\|removeForegroundAndDismiss\|onSpeechDisconnected\|onPolishDisconnected\|DictationSurfaceState\|hasAdmittedTake\|EXTRA_FOREGROUND_COMMAND\|learnedWarmup\|prewarmLearnedUse" app/src/main/java/ app/src/test/java/ app/src/androidTest/java/
```

- **F-01:** `DictationSessionService.sendCommand` (`app/src/main/java/com/envi/wispr/ui/DictationSessionService.kt:88`) -> `ContextCompat.startForegroundService` with `EXTRA_FOREGROUND_COMMAND = true` -> `DictationSessionService.onStartCommand` (`app/src/main/java/com/envi/wispr/ui/DictationSessionService.kt:335`) -> `promoteSessionForeground` (`app/src/main/java/com/envi/wispr/ui/SessionForeground.kt:35`) -> `DictationNotificationController` (`app/src/main/java/com/envi/wispr/shortcuts/DictationNotificationController.kt:19`) -> `DictationSessionCoordinator.handleCommand` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:299`) -> `finishSession()` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:1513`) -> `host.stopSelfNow()` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:1562`) -> `DictationSessionService.onDestroy()` (`app/src/main/java/com/envi/wispr/ui/DictationSessionService.kt:354`, calling `stopForeground(STOP_FOREGROUND_REMOVE)` and `DictationNotificationController.dismiss(this)`).
- **F-02:** `DictationSessionCoordinator.publishLive()` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:949`) & `enterProcessing()` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:1006`) -> `SessionHost.updateSurfacePhase` -> `DictationSurfaceState.update` (`app/src/main/java/com/envi/wispr/shortcuts/DictationSurfaceState.kt:21`) -> SharedPreferences + `TileService.requestListeningState` -> `DictationTileService.onStartListening` & `onClick` (`app/src/main/java/com/envi/wispr/shortcuts/DictationTileService.kt:13`). `destroy()` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:1662`) never writes `Phase.IDLE`.
- **F-03:** `stopAndTranscribe()` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:954`) -> `enterProcessing()` (`state = PROCESSING`) + `capture.stop("stop")` -> `AudioCaptureService.endTakeLocked` (`app/src/main/java/com/envi/wispr/audio/AudioCaptureService.kt:836`, arms `STOP_GRACE_MS = 250L`) -> user sends `ACTION_CANCEL` -> `cancelProcessing()` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:1381`) -> `AudioCaptureService.releaseSession` (`app/src/main/java/com/envi/wispr/audio/AudioCaptureService.kt:881`) emits `publishCaptureClosed` -> `CaptureEvent.Closed` (`DictationSessionCoordinator.kt:760`, sets `captureCloseState`) then `publishEnded` -> `onTakeEnded` `SessionState.CANCELLING` (`DictationSessionCoordinator.kt:889`).
- **F-04:** `EngineBindings.bind` (`app/src/main/java/com/envi/wispr/models/EngineBindings.kt:67`) forwards `onBindingDied` and `onNullBinding` after calling `forget(connection, record)` -> `PipelineBindings.asrConnection` / `polishConnection` (`app/src/main/java/com/envi/wispr/ui/PipelineBindings.kt:83`), and direct `audioConnection` (`app/src/main/java/com/envi/wispr/ui/PipelineBindings.kt:61`, bound at `PipelineBindings.kt:130`) -> `PipelineController.Listener` (`app/src/main/java/com/envi/wispr/ui/PipelineLinks.kt:130`) -> `DictationSessionCoordinator` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:660`) -> `SpeechWait` (`app/src/main/java/com/envi/wispr/ui/SpeechWait.kt:6`) and `TakePolishController.disconnected()` (`app/src/main/java/com/envi/wispr/ui/TakePolishController.kt:202`).
- **F-09:** `DictationSessionService.onCreate` supplies `prewarmLearnedUse` (`app/src/main/java/com/envi/wispr/ui/DictationSessionService.kt:299`) calling `DictionaryUseWarmup.start` (`app/src/main/java/com/envi/wispr/dictionary/DictionaryUseWarmup.kt:70`) -> `DictationSessionCoordinator.beginSession` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:447`) launches `learnedWarmupJob` on `mainDispatcher` -> writes `learnedWarmup` on Main -> `finishSession()` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:1578`, called from both Main and `Dispatchers.IO`) and `destroy()` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:1650`, Main) cancel `learnedWarmupJob` and close `learnedWarmup`.

### 2. Find the existing authority before proposing one

- Foreground promotion policy: already owned by `SessionForeground.kt` (`ForegroundPlatform`, `promoteSessionForeground`, `updateSessionNotification`). Notification channel and building: already owned by `DictationNotificationController.kt` (`CHANNEL_ID`, `ensureChannel`).
- Surface phase persistence: already owned by `SessionHost.updateSurfacePhase` -> `DictationSurfaceState.update`.
- Bounded capture-close cancel wait: already owned by `DictationSessionCoordinator` (`pendingCancel`, `pendingCancelReason`, `onTakeEnded` `SessionState.CANCELLING`, `onCaptureSilent` `SessionState.CANCELLING`, `CaptureSessionController.TAKE_SILENT_BOUND_MS`).
- Speech request wait & retry state machine: already owned by `SpeechWait.kt`.
- Polish fail-open disconnect latch: already owned by `TakePolishController.disconnected()`.
- Only `PipelineController.Listener` implementor in the entire repository: verified via grep to be `DictationSessionCoordinator` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:139`).
- All references to `removeForegroundAndDismiss` (removed): `SessionHost.kt:47`, `SessionHost.kt:73`, `DictationSessionService.kt:153`, `DictationSessionCoordinator.kt:1556`, `DictationSessionRig.kt:388`, `LipsBubbleWiringTest.kt:49`, `DictationSessionCoordinatorTest.kt:116` — all in this change's scope, so the unused seam is deleted cleanly.

### 3. Read prior attempts and live direction

- `#498` (PR #499, 2026-11-01): introduced `SessionForeground.kt` and `SessionForegroundDeviceTest.kt` (`ForegroundProbeService`) so a rejected processing type change preserves already-recorded words. F-01 closes the follow-on FGS crash when a second `startForegroundService()` arrives while `foregroundServiceType == NONE`, when rich notification construction throws, or during `finishSession()` teardown.
- `#186` / `#216` / `#115`: established `DictationSessionCoordinator` as the single non-blocking take owner behind seams, with `SessionOwnerShapeTest` pinning `DictationSessionService`'s 5 fields, `LipsBubbleWiringTest` pinning `finishSession()`'s `surface.hide()` ordering, and `LiveGateWiringTest` (`app/src/test/java/com/envi/wispr/audio/LiveGateWiringTest.kt:217`) pinning `finishTakeOrStop()` in `cancelCaptureAndFinish`.
- `#356` / `#365` / PR #500 / PR #515: established `SpeechWait`'s one-retry-under-original-deadline contract and post-answer `:polish` continuity when `:asr` drops after delivering a transcript. F-04 preserves `#365` (`State.Answered` returns `Loss.FINISHED`) while fixing terminal `onBindingDied` / `onNullBinding`.
- `#419`: introduced `STOP_GRACE_MS = 250L` in `AudioCaptureService`, which opened the F-03 `cancelProcessing()` window.
- `#574`: added `learnedWarmup` / `learnedWarmupJob` in `DictationSessionCoordinator`.
- Settled decisions respected: no sensitive-field insertion guard (`#540`), 30 s Bluetooth warm hold, polish required at setup, rating notification kept.

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

- **Notification construction vs. OS foreground promotion (`F-01`):** A rich notification (`DictationNotificationController.listening`) reads `autoPasteAvailability()` and builds `PendingIntent` actions; if it throws, returning before calling `startForeground()` leaves AMS's FGS obligation unsatisfied when `stopSelf()` runs. Building a minimal channel-only fallback notification (`DictationNotificationController.minimal`) when rich construction throws ensures `startForeground()` is still called with the applicable type (`ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC` for admitted takes, `ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE` for fresh starts).
- **Service teardown vs. process kill for Quick Settings tile (`F-02`):** Android Task Manager / Active Apps Stop kills the whole process, which triggers `ModelBootstrapApplication.onCreate()`'s startup reset (`DictationSurfaceState.Phase.IDLE`) on next launch and hides a broken `destroy()`. Only a service-only stop with unchanged main-process PID (while `PasteAccessibilityService` keeps the process alive) proves `destroy()` actually unbricks the tile.
- **Cancel acknowledgement vs. capture-close verdict (`F-03`):** Publishing `IDLE` or vibrating `HapticCue.SESSION_CANCELED` before `onCaptureClosed` arrives—or omitting the `captureCloseState` check in `onTakeEnded` (`CANCELLING`) when protection is off—reports a failed resource close (`Closed(false)`) as a clean cancel. Both `cancelCaptureAndFinish()` and `cancelProcessing()` must reserve cancel first and defer acknowledgement and terminal decision until `commitCancelledTake` runs on Main with `captureCloseState` known.
- **Terminal audio loss vs. transient silence (`F-04`):** `audioConnection` is bound directly via `appContext.bindService` (not `EngineBindings`), so `PipelineBindings` must unbind it once on `onBindingDied` / `onNullBinding`. In the coordinator, `:audio` disconnect during `PROCESSING` before `Ended` or during `CANCELLING` with `pendingCancel` can never produce `onEnded` and must settle immediately (`CAPTURE_CLOSE_UNSAFE` / `CAPTURE_CLOSE_UNSAFE_ON_CANCEL`), while post-`Ended` `:audio` disconnect leaves transcription/polish undisturbed.
- **Main vs. `Dispatchers.IO` warmup teardown (`F-09`):** Launching `learnedWarmupJob` before `take = TakeContext(...)` (`DictationSessionCoordinator.kt:502`) means an immediately-completing inventory observes `TakeContext.NONE` (`arbiter.isOpen == false`). Launching after `take` publication and confining all `learnedWarmup` / `learnedWarmupJob` mutations strictly to Main guarantees zero data races and zero leaked bindings.

### 5. Prove the high-risk premises

- `DictationSessionService.onDestroy()` (`app/src/main/java/com/envi/wispr/ui/DictationSessionService.kt:359`) already calls `stopForeground(STOP_FOREGROUND_REMOVE)` and `DictationNotificationController.dismiss(this)`.
- `DictationSessionCoordinator` is the sole implementor of `PipelineController.Listener` (verified by grep above).
- `SessionOwnerShapeTest` (`app/src/test/java/com/envi/wispr/ui/SessionOwnerShapeTest.kt:29`) pins the exact 5 fields on `DictationSessionService` (`mainHandler`, `languageDetector`, `preferences`, `bindings`, `coordinator`); zero fields are added.
- `LiveGateWiringTest` (`app/src/test/java/com/envi/wispr/audio/LiveGateWiringTest.kt:217`) checks `cancelCaptureAndFinish` contains `finishTakeOrStop()`; passing `{ capture.finishTakeOrStop() }` at the `cancelCaptureAndFinish` call site preserves that drift guard without touching `audio/` tests.
- `EngineBindings.bind` (`app/src/main/java/com/envi/wispr/models/EngineBindings.kt:67`) already forwards `onBindingDied` and `onNullBinding` to wrapped `ServiceConnection`s (`asrConnection` and `polishConnection`), and `EngineBindings.unbind()` is idempotent after `forget()`.

## 3. Design

### 3.1 F-01 — Foreground command promotion with minimal notification fallback & single-owner teardown
1. In `DictationNotificationController.kt`, add `fun minimal(context: Context): Notification` that creates `CHANNEL_ID` via `runCatching { ensureChannel(context) }` and builds a minimal ongoing `NotificationCompat.Builder(context, CHANNEL_ID)` with `R.drawable.ic_wispr_mic` and title `"EnviousWispr"` (no `PendingIntent` actions, no `autoPasteAvailability()` lookup).
2. In `SessionForeground.kt`, add `internal fun ensureForegroundForCommand(platform: ForegroundPlatform, hasAdmittedTake: Boolean, isProcessing: Boolean, notification: (processing: Boolean) -> Notification, fallbackNotification: (() -> Notification)? = null): Boolean`:
   - When `platform.currentType == ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE`: build the notification via `notification(hasAdmittedTake)`; if rich construction throws `Exception` and `fallbackNotification` is non-null, log a warning and build `fallbackNotification()`. Then call `promoteSessionForeground(platform, processing = hasAdmittedTake)` with that notification so `startForeground()` is invoked with `ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC` (admitted take) or `ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE` (fresh start). Return `hasAdmittedTake || promotion != ForegroundPromotion.REFUSED`.
   - Else (already in foreground): call `updateSessionNotification(platform) { notification(isProcessing) }` and return `true`.
   - Existing `promoteSessionForeground` remains unchanged, keeping all existing `SessionForegroundTest` contracts green.
3. In `DictationSessionService.onStartCommand`, replace the `if (!coordinator.hasAdmittedTake && foregroundServiceType == ...)` block with `ensureForegroundForCommand` passing `fallbackNotification = { DictationNotificationController.minimal(this) }`; only call `coordinator.refuseForegroundStart()` and return `START_NOT_STICKY` when it returns `false`.
4. Remove `host.removeForegroundAndDismiss()` from `DictationSessionCoordinator.finishSession()`, and **delete** `removeForegroundAndDismiss` (removed) from `SessionHost.kt`, `DictationSessionService.kt`, and `DictationSessionRig.kt`. `DictationSessionService.onDestroy()` is the single owner of `stopForeground(STOP_FOREGROUND_REMOVE)` and `DictationNotificationController.dismiss(this)`.

*Alternative rejected:* Returning early before `startForeground()` on rich notification failure, or keeping dead `SessionHost.removeForegroundAndDismiss` (removed). Rejected because skipping `startForeground()` can still trigger `ForegroundServiceDidNotStartInTimeException` (external) when `stopSelf()` runs, and keeping an uncalled seam leaves dead adapter code.

### 3.2 F-02 — Reset `DictationSurfaceState` on `destroy()`
In `DictationSessionCoordinator.destroy()`, immediately after `val destroyedState = synchronized(publishLock) { ... }`:
```kotlin
if (destroyedState != SessionState.IDLE) {
    runCatching { host.updateSurfacePhase(DictationSurfaceState.Phase.IDLE) }
}
```
*Alternative rejected:* Only reset for `RECORDING` and `PROCESSING`. Rejected because protected takes in `CANCELLING`, `FINISHING` (during the 1 s `awaitConfirmedEnding()` wait), or `ERROR` still hold a non-`IDLE` persisted phase until `finishSession()`'s `postToMain` runs, which `destroy()` short-circuits.

### 3.3 F-03 — Reserve cancel before acknowledgement; single close-verified cancel commit
1. In both `cancelCaptureAndFinish()` and `cancelProcessing()`, do NOT publish `DictationSurfaceState.Phase.IDLE` or play `HapticCue.SESSION_CANCELED` while waiting on `:audio` (`capture.isBound && !capture.endingArrived`). Reserve the cancel first, call `take.protection?.cancel()`, `surface.showProcessing()`, and `insertion.releasePinnedTarget()`, then:
   - If `capture.isBound && !capture.endingArrived`: store `pendingCancelReason` (`cancelled` or `TerminalReason.CANCELLED_PROCESSING`) and `pendingCancel = cancel` (calling `capture.stop("stop for a cancel")` in `cancelCaptureAndFinish`; `stopAndTranscribe()` already stopped capture before `cancelProcessing()`), and return.
   - Otherwise, commit immediately via `commitCancelledTake` on Main.
2. Add one main-thread helper `private fun commitCancelledTake(cancel: TakeArbiter.Token, cancelled: TerminalReason, audioFilePath: String?, afterCommit: () -> Unit = {})`, called by `onTakeEnded` (`SessionState.CANCELLING`), `cancelCaptureAndFinish` (when `!capture.isBound` or `capture.endingArrived`), and `cancelProcessing` (when `!capture.isBound || capture.endingArrived`):
   - If `captureCloseState != CaptureCloseState.SAFE`: if `!take.arbiter.commit(cancel, TerminalReason.CAPTURE_CLOSE_UNSAFE_ON_CANCEL)` return; discard history, `capturedAudio.delete(audioFilePath)`, and call `endAsFailure(TerminalReason.CAPTURE_CLOSE_UNSAFE_ON_CANCEL)` (which stops `:audio` and handles both protected and unprotected failure copy on Main).
   - If `captureCloseState`: if `!take.arbiter.commit(cancel, cancelled)` return; if `take.protection?.potentiallyProtected != true`, call `host.updateSurfacePhase(DictationSurfaceState.Phase.IDLE)` and `recordingVibrate(HapticCue.SESSION_CANCELED)`; discard history, `capturedAudio.delete(audioFilePath)`, run `afterCommit()`, and call `finishSession()`.
   - When `cancelCaptureAndFinish` hits `capture.endingArrived`, pass `{ capture.finishTakeOrStop() }` as `afterCommit` (keeping `LiveGateWiringTest` green); when `onTakeEnded` (`CANCELLING`) runs, pass `{ capture.finishTakeOrStop() }` and `ending.audioFilePath`.
   - For startup cancels where no capture loop ever started: (a) if `CaptureSessionController.start()` skips `startCaptureForTake` because `!phase.isStarting(id)` while `!phase.hasEnded(id)`, it emits `Closed(true)` followed by a no-file `TERMINAL_REASON_NONE` `Ended` so `pendingCancel` settles immediately without waiting 3 s for `onCaptureSilent()`; (b) if `AudioCaptureService` emits a no-file refused-start `TERMINAL_REASON_NONE` `Ended` without a preceding `Closed` event (`captureCloseState == CaptureCloseState.AWAITING_REPORT`), `onTakeEnded` treats closure as safe while preserving `CAPTURE_CLOSE_UNSAFE_ON_CANCEL` whenever `Closed(false)` was reported.
   - Running `commitCancelledTake` synchronously on Main keeps `endAsFailure` -> `toastFromService` strictly main-thread-safe, avoids an extra `scope.launch` race against `destroy()`, and remains 100% non-blocking.

*Alternative rejected:* Playing `SESSION_CANCELED` upfront in `cancelProcessing()` or only checking `captureCloseState` when `RecordingProtection` is enabled. Rejected because `Closed(false)` with protection off would silently look like a successful cancel with a false success haptic.

### 3.4 F-04 — Fail fast on `onBindingDied` / `onNullBinding` for `:asr`, `:polish`, and `:audio`
1. `PipelineLinks.kt`: add `fun onSpeechBindingDied()` to `PipelineController.Listener`.
2. `PipelineBindings.kt`:
   - Add `private fun releaseAudioBinding()` that clears `capture = null` and, if `audioBound`, sets `audioBound = false` and calls `runCatching { appContext.unbindService(audioConnection) }` once. Reuse it from `unbind()`.
   - `audioConnection.onBindingDied` & `onNullBinding`: `releaseAudioBinding(); listener?.onCaptureDisconnected()`.
   - `asrConnection.onBindingDied` & `onNullBinding`: `clearSpeech(); listener?.onSpeechBindingDied()`.
   - `polishConnection.onBindingDied` & `onNullBinding`: `polish = null; listener?.onPolishDisconnected()`.
3. `SpeechWait.kt`:
   - Add `data object BindingDead : State` to `private sealed interface State`.
   - Add `val isBindingDead: Boolean` (`synchronized(lock) { state == State.BindingDead }`).
   - Add `fun bindingDied(): Loss`: under `lock`, `State.New` -> `State.BindingDead` (`Loss.WAITING`), `State.Open` -> `State.Closed` + cancel `expiry` (`Loss.EXHAUSTED`, cancelling `slot?.submission` outside `lock`), `State.BindingDead`/`State.Answered`/`State.Closed` -> `Loss.FINISHED`.
   - Handle `State.BindingDead` exhaustively in `disconnected()` (`Loss.FINISHED`) and `close()` (transitions to `State.Closed`, returns `false`).
4. `DictationSessionCoordinator.kt`:
   - Extract shared `private fun failPendingProcessingClose()` and `private fun failPendingCancelClose()` used by BOTH `onCaptureSilent()` and `onCaptureDisconnected()`.
   - Update `onCaptureDisconnected()` to an exhaustive `when (state.get())`: `STARTING`/`RECORDING` -> `handleServiceFailure(AUDIO_PROCESS_DIED)`; `PROCESSING` -> `failPendingProcessingClose()` (fails immediately with `CAPTURE_CLOSE_UNSAFE` if `!capture.endingArrived`, preserves ASR/polish once `Ended` arrived); `CANCELLING` -> `failPendingCancelClose()` (fails immediately with `CAPTURE_CLOSE_UNSAFE_ON_CANCEL`); `IDLE`/`FINISHING`/`ERROR` -> `Unit`.
   - Implement `override fun onSpeechBindingDied()`:
     - `STARTING`: `speechWait.bindingDied(); failWhileStarting(TerminalReason.ASR_PROCESS_DIED)`
     - `RECORDING`: `speechWait.bindingDied(); handleServiceFailure(TerminalReason.ASR_PROCESS_DIED)`
     - `PROCESSING`: exhaustive `when (speechWait.bindingDied())`: `EXHAUSTED` -> delete `speechAudioPath`, commit `ASR_PROCESS_DIED`, mark `STATUS_ASR_ERROR`, `endAsFailure(ASR_PROCESS_DIED)`; `WAITING` -> log (defers cleanly until capture closes in `continueAfterEnding()`); `RETRYING` -> `Unit`; `FINISHED` -> log (`#365` polish continuity preserved).
     - `IDLE`/`CANCELLING`/`FINISHING`/`ERROR`: `Unit`.
   - In `continueAfterEnding()` when `wait.arm(...)` returns `false`: delete `audioFilePath`; if `wait.isBindingDead`, call `failFromWorker(TerminalReason.ASR_PROCESS_DIED)` instead of silently returning.

*Alternative rejected:* Letting `:audio` `onBindingDied`/`onNullBinding` rely on the 3 s `TAKE_SILENT_BOUND_MS` timer during `PROCESSING` or `CANCELLING`, or leaving `audioConnection` unbound only at `finishSession()`. Rejected because `:audio` binding death is terminal and Android requires explicit `unbindService()` on direct bindings.

### 3.5 F-09 — Main-thread confinement for `learnedWarmup` / `learnedWarmupJob`
1. Extract `private fun closeLearnedWarmupOnMain()` in `DictationSessionCoordinator.kt` that cancels/nulls `learnedWarmupJob` and closes/nulls `learnedWarmup`.
2. In `beginSession()` (Main): call `closeLearnedWarmupOnMain()`, and move the `learnedWarmupJob = scope.launch(mainDispatcher) { ... }` block to immediately *after* `take = TakeContext(...)` so `take.arbiter.isOpen` reflects the admitted take. Inside the coroutine, before calling `prewarmLearnedUse.invoke(use)`, verify `!destroyed.get() && (state.get() == SessionState.STARTING || state.get() == SessionState.RECORDING || state.get() == SessionState.PROCESSING) && take.arbiter.isOpen`.
3. In `finishSession()`: remove off-main mutation of `learnedWarmupJob` / `learnedWarmup` before `state.getAndSet(SessionState.FINISHING)`; immediately after the CAS wins `FINISHING`, execute `if (host.onMainThread()) closeLearnedWarmupOnMain() else host.postToMain { closeLearnedWarmupOnMain() }` (no redundant second close in `finishSession()`'s final `postToMain` block). Call `closeLearnedWarmupOnMain()` in `destroy()` (Main).

*Alternative rejected:* Adding `@Volatile` or a lock while still closing on `Dispatchers.IO`, or repeating `closeLearnedWarmupOnMain()` in the final `finishSession()` block. Rejected because Main confinement via the existing FIFO queue closes the race completely with zero extra locks or duplicate teardown sites.

## 3b. MANDATORY for placement-affecting plans — ownership justification

- `ensureForegroundForCommand` lives in `SessionForeground.kt` because `SessionForeground.kt` already owns `ForegroundPlatform` and `promoteSessionForeground`, keeping `DictationSessionService` thin (`SessionOwnerShapeTest`); the alternative was inlining in `DictationSessionService.onStartCommand`, which would block JVM testing.
- `DictationNotificationController.minimal` lives in `DictationNotificationController.kt` because it is the single owner of `CHANNEL_ID` and notification construction; the alternative was duplicating the channel ID inside `DictationSessionService.kt`.
- `onSpeechBindingDied`, `releaseAudioBinding`, `bindingDied`, and `commitCancelledTake` live on `PipelineController.Listener`, `PipelineBindings`, `SpeechWait`, and `DictationSessionCoordinator` because those types already own the bindings and take state machine; no new manager or singleton is introduced.

## 4. MANDATORY — contract deltas

| Type / Member | Semantic contract change |
|---|---|
| `DictationNotificationController.minimal` | Builds a minimal ongoing foreground notification on `CHANNEL_ID` without reading settings/accessibility state or constructing action `PendingIntent`s. |
| `SessionForeground.kt` `ensureForegroundForCommand` | Guarantees `startForeground()` is attempted whenever `EXTRA_FOREGROUND_COMMAND` arrives with `platform.currentType == FOREGROUND_SERVICE_TYPE_NONE` (using `fallbackNotification` if rich notification building throws, `ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC` when admitted and `ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE` when fresh); returns `false` only when a fresh start is refused. |
| `SessionHost.removeForegroundAndDismiss` (removed) & `finishSession()` | Deleted from `SessionHost`, `DictationSessionService`, and `DictationSessionRig`; `DictationSessionService.onDestroy()` is the sole owner of `stopForeground(STOP_FOREGROUND_REMOVE)` and notification dismissal. |
| `DictationSessionCoordinator.destroy()` | Always resets `DictationSurfaceState.Phase.IDLE` whenever `destroyedState != SessionState.IDLE`. |
| `DictationSessionCoordinator.commitCancelledTake` / `cancelProcessing()` / `cancelCaptureAndFinish()` | Cancels waiting on capture never publish `IDLE` or play `SESSION_CANCELED` prematurely; commit verifies `captureCloseState` for both protected and unprotected takes, deletes the ending PCM, and fails with `CAPTURE_CLOSE_UNSAFE_ON_CANCEL` when `captureCloseState != CaptureCloseState.SAFE`. |
| `PipelineController.Listener.onSpeechBindingDied` / `SpeechWait.bindingDied` | Terminal `:asr` binding loss fails fast (`ASR_PROCESS_DIED`) across `STARTING`, `RECORDING`, `STOP_GRACE_MS`, Attempt 1, and retry-wait while preserving `#365` post-answer polish continuity (`State.Answered` -> `Loss.FINISHED`). |
| `PipelineBindings` (`audioConnection`, `asrConnection`, `polishConnection`) & `onCaptureDisconnected()` | All three `ServiceConnection`s handle `onBindingDied` and `onNullBinding`; direct `audioConnection` unbinds once via `releaseAudioBinding`; `onCaptureDisconnected()` settles `PROCESSING` before `Ended` (`CAPTURE_CLOSE_UNSAFE`) and `CANCELLING` with `pendingCancel` (`CAPTURE_CLOSE_UNSAFE_ON_CANCEL`) immediately while preserving post-`Ended` transcription/polish. |
| `DictationSessionCoordinator.closeLearnedWarmupOnMain` | All reads/writes/cancellations/closes of `learnedWarmup` and `learnedWarmupJob` run strictly on Main; `prewarmLearnedUse` never fires once destroyed, committed, or outside `STARTING`/`RECORDING`/`PROCESSING`. |

## 5. MANDATORY — end-to-end state and lifecycle audit

| Population | Audit result (named site or `enumerated, none found`) |
|---|---|
| All `ServiceConnection`s in `PipelineBindings.kt` (`audioConnection`, `asrConnection`, `polishConnection`) | All 3 enumerated (`PipelineBindings.kt:61`, `PipelineBindings.kt:83`, `PipelineBindings.kt:106`): all 3 override `onBindingDied` and `onNullBinding`; `audioConnection` unbinds directly once via `releaseAudioBinding`, while `asrConnection` and `polishConnection` are already unbound by `EngineBindings`. |
| All `SessionState` values on `destroy()` (`IDLE`, `STARTING`, `RECORDING`, `PROCESSING`, `CANCELLING`, `FINISHING`, `ERROR`) | All 7 enumerated (`DictationSessionCoordinator.kt:163`): `IDLE` skips write; all 6 non-`IDLE` states reset `DictationSurfaceState.Phase.IDLE`. |
| All `SessionState` values on `onCaptureDisconnected()` | All 7 enumerated: `STARTING`/`RECORDING` -> `AUDIO_PROCESS_DIED`; `PROCESSING` -> `CAPTURE_CLOSE_UNSAFE` if `!capture.endingArrived` else no-op; `CANCELLING` -> `CAPTURE_CLOSE_UNSAFE_ON_CANCEL` if `pendingCancel != null`; `IDLE`/`FINISHING`/`ERROR` -> no-op. |
| All `SessionState` values on `onSpeechBindingDied()` | All 7 enumerated: `STARTING` -> `failWhileStarting(ASR_PROCESS_DIED)`; `RECORDING` -> `handleServiceFailure(ASR_PROCESS_DIED)`; `PROCESSING` -> `speechWait.bindingDied()` (immediate `ASR_PROCESS_DIED` if `EXHAUSTED`, deferred to `continueAfterEnding` if `WAITING`, polish continues if `FINISHED`); `IDLE`/`CANCELLING`/`FINISHING`/`ERROR` -> no-op. |
| All `SpeechWait.State` values (`New`, `BindingDead`, `Open`, `Answered`, `Closed`) across all 7 methods | All 5 states × 7 operations enumerated: `BindingDead` refuses `arm`, `claimAttempt`, `attach`, `answer`; returns `FINISHED` on `disconnected` / `bindingDied`; transitions to `Closed` (`false`) on `close`. `Answered` is untouched by `bindingDied`. |
| All `cancel*` paths (`cancelStarting`, `cancelRecording`, `cancelProcessing`) × `capture.endingArrived` × `capture.isBound` × `captureCloseState` × `potentiallyProtected` | All combinations enumerated: waiting cancels reserve before `IDLE`/haptic; `commitCancelledTake` checks `captureCloseState` before committing, commits before any haptic/phase write, deletes `audioFilePath`, and routes `captureCloseState != CaptureCloseState.SAFE` to `CAPTURE_CLOSE_UNSAFE_ON_CANCEL` for both protected and unprotected takes. |
| All callers of `finishSession()` (`publishResult`, `polishAndPublish`, `commitCancelledTake`, `cancelCaptureAndFinish`, `announceError`) | All callers enumerated: `finishSession()` dispatches `closeLearnedWarmupOnMain` to Main once on entry and never strips foreground before `stopSelfNow()`. |
| Async edge classes (**Interrupted, Deleted, Mutated, Concurrent, Absent, Stale**) | **Interrupted:** `destroy()` during `STOP_GRACE_MS` cancel revokes `pendingCancel` (`INTERRUPTED_CANCELLING`), cancels `learnedWarmupJob`, resets tile to `IDLE`; a late `onEnded` loses `arbiter.commit` and emits no haptic. **Deleted:** cancelled PCM deleted in `commitCancelledTake` or `closeSpeechWait()`. **Mutated:** `learnedWarmup` confined to Main; `SpeechWait` guarded by `lock`. **Concurrent:** `bindingDied()` racing `continueAfterEnding()`'s `wait.arm()` serialized under `SpeechWait.lock`. **Absent:** `!capture.isBound` skips wait; null `learnedWarmup` is a no-op; throwing rich notification falls back to `minimal`. **Stale:** late `onResult` after `bindingDied()` rejected by `State.Closed`; late `learnedInventory` completion after `FINISHING` blocked by live-state + `arbiter.isOpen` guard. |

## 6. MANDATORY — downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| `ensureForegroundForCommand` + `DictationNotificationController.minimal` | `DictationSessionService.onStartCommand` | Skips `startForeground()` when `hasAdmittedTake == true` or rich notification throws | Always attempts `startForeground()` when `currentType == NONE` (falling back to minimal notification on rich build failure) | Yes | `SessionForegroundTest`, `SessionForegroundDeviceTest`, `DictationSessionServiceTeardownTest` |
| Delete `SessionHost.removeForegroundAndDismiss` (removed) | `DictationSessionCoordinator`, `DictationSessionService`, `DictationSessionRig`, `LipsBubbleWiringTest` | `finishSession()` drops foreground before `surface.hide()` and `stopSelfNow()` | `finishSession()` keeps foreground until `onDestroy()` removes it | Yes | `DictationSessionCoordinatorTest`, `LipsBubbleWiringTest`, `DictationSessionServiceTeardownTest` |
| `destroy()` resets `DictationSurfaceState.Phase.IDLE` | `DictationTileService` | Tile stays stuck in `PROCESSING` / `LISTENING` after service-only destroy | Tile receives `IDLE` update, displays `"Tap to dictate"`, and starts a new take on tap | Yes | `DictationSessionCoordinatorTest`, emulator UAT (§11.1) |
| `commitCancelledTake` + `cancelProcessing()` / `cancelCaptureAndFinish()` | `RecordingProtection`, `CapturedAudioFiles`, `SessionNoticePresenter` | Premature `IDLE`/haptic, false `CAPTURE_CLOSE_UNSAFE_ON_CANCEL` toast, leaked PCM, silent unprotected `Closed(false)` | Waits for capture close, deletes PCM, acknowledges cancel only on `Closed(true)`, fails loudly on `Closed(false)` regardless of protection | Yes | `DictationSessionCoordinatorTest`, emulator UAT (§11.1) |
| `PipelineBindings` `onBindingDied`/`onNullBinding` + `onSpeechBindingDied` + `onCaptureDisconnected()` | `DictationSessionCoordinator`, `SpeechWait`, `TakePolishController`, `DictationSessionRig` | `:asr` hangs 20–320 s; `:polish` waits for watchdog; `:audio` waits 3 s and leaks direct bind | Immediate `ASR_PROCESS_DIED` / deterministic polish fallback / `AUDIO_PROCESS_DIED` or `CAPTURE_CLOSE_UNSAFE*` + direct audio unbind | Yes | `SpeechWaitTest`, `PipelineProxyTest`, `PolishFailsOpenTest`, `DictationSessionCoordinatorTest` |
| `closeLearnedWarmupOnMain` | `DictionaryUseWarmup`, `DictationSessionCoordinator` | Off-main mutation in `finishSession()` can miss/leak handle | All mutations on Main; zero post-`FINISHING` prewarm invocations; every handle closed once | Yes | `DictationSessionCoordinatorTest` |

## 7. MANDATORY — failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| `startForegroundService()` arrives with `FOREGROUND_SERVICE_TYPE_NONE` on admitted take | `DictationSessionService.sendCommand` | `onStartCommand` | Existing take continues cleanly (no crash); busy start ignored/refused | Take row completes normally | User triggers next take once idle |
| Rich notification construction throws on `EXTRA_FOREGROUND_COMMAND` with `NONE` | `sessionNotification` | `ensureForegroundForCommand` | Minimal `"EnviousWispr"` notification shown; `startForeground()` still runs (no FGS crash) | Take proceeds normally (or continues if admitted) | Automatic |
| Android refuses `ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC` re-promotion on admitted take | `AndroidForegroundPlatform.start` | `ensureForegroundForCommand` | Notification updated; admitted take is not aborted | Take continues | Bounded by existing ASR/polish deadlines |
| Android refuses initial `ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE` promotion on fresh start | `AndroidForegroundPlatform.start` | `onStartCommand` | `"Failed to start recording"` (`TakeNotices.line(START_EXCEPTION)`) | No History row | User retries from foreground surface |
| OS stops `DictationSessionService` mid-take (main process stays alive) | System / service teardown | `DictationSessionCoordinator.destroy()` | Overlay hides; Quick Settings tile returns to `"EnviousWispr"` / `"Tap to dictate"` | Row marked `interrupted` if interrupt won; `DictationSurfaceState` = `IDLE` | User taps tile immediately and starts new take |
| User taps Cancel during 250 ms `STOP_GRACE_MS` (`Closed(true)`) | Bubble / Notification Cancel | `cancelProcessing()` -> `onTakeEnded` | Cancel haptic (if enabled) after close, overlay hides cleanly, zero error toast | Draft discarded; raw PCM deleted | User starts next take |
| Capture closes unsafely (`Closed(false)`) or `:audio` dies during Stop/Cancel | `:audio` process | `commitCancelledTake` / `onCaptureDisconnected()` | Immediate `"Audio capture did not finish safely. Try again."` (`CAPTURE_CLOSE_UNSAFE` / `CAPTURE_CLOSE_UNSAFE_ON_CANCEL`), no fake cancel haptic | Draft discarded; PCM deleted if path present | User retries |
| `:audio` dies AFTER `Ended` arrived | `:audio` process | `onCaptureDisconnected()` | Normal transcription/polish delivery unaffected | Normal completed row | None needed |
| `:asr` `onBindingDied` / `onNullBinding` before transcript | `:asr` process / AMS | `onSpeechBindingDied()` | Immediate `"Speech service stopped before transcription finished"` (`ASR_PROCESS_DIED`) | Row marked `asr_error` (if `PROCESSING`) or discarded (if `RECORDING`); PCM deleted | User retries |
| `:asr` `onBindingDied` / `onNullBinding` after transcript arrived | `:asr` process / AMS | `onSpeechBindingDied()` | Normal polished or deterministic delivery (`#365`) | Normal completed row | None needed |
| `:polish` `onBindingDied` / `onNullBinding` | `:polish` process / AMS | `onPolishDisconnected()` | Deterministic cleaned words delivered immediately before watchdog with polish notice | Completed row (`SERVICE_DIED`) | Automatic on next take |
| `learnedInventory` completes concurrently with `finishSession()` | Room / IO worker | `learnedWarmupJob` on Main | No user-visible change; no leaked `:dictionary` binding | None | Automatic on next take |

## 8. MANDATORY — caller-visible signals audit

- `DictationSurfaceState.Phase`: persisted in SharedPreferences and read by `DictationTileService`. `destroy()` restores `IDLE` whenever `destroyedState != SessionState.IDLE`; waiting cancels no longer write `IDLE` before capture closes safely.
- `DictationSessionCoordinator.hasAdmittedTake` / `isProcessing`: read by `DictationSessionService.onStartCommand` and passed into `ensureForegroundForCommand`.
- `SpeechWait.isBindingDead`: internal signal read solely by `continueAfterEnding()` when `wait.arm(...)` returns `false` to distinguish permanent binding death from cancel/destroy teardown.
- `CaptureSessionController.isBound` / `endingArrived` and `captureCloseState`: consulted together by `cancelProcessing()`, `cancelCaptureAndFinish()`, `commitCancelledTake`, and `onCaptureDisconnected()`.
- `SessionHost.removeForegroundAndDismiss` (removed): deleted from `SessionHost`, `DictationSessionService`, and `DictationSessionRig`.

## 9. MANDATORY — fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Incoming FGS command foreground check | `platform.currentType` | `Service.foregroundServiceType` | Live Android OS ownership (never cached boolean, `#498`) | `currentType == FOREGROUND_SERVICE_TYPE_NONE` triggers `promoteSessionForeground` (with `minimal` notification fallback) | Update notification only | `DictationSessionService` |
| Tile phase on `destroy()` | `destroyedState != SessionState.IDLE` | `DictationSessionCoordinator.state` under `publishLock` | Single state machine owner for this service instance | Any non-`IDLE` state may have written `LISTENING` or `PROCESSING` | Skip write when `IDLE` | `DictationTileService` |
| Cancel capture-close verdict | `captureCloseState` on `onTakeEnded` | `CaptureEvent.Closed(resourcesClosed)` emitted before `Ended` | Audio process's actual native close result (`AudioCaptureService.releaseSession`) | `true` -> commit cancel + acknowledge; `false` -> commit `CAPTURE_CLOSE_UNSAFE_ON_CANCEL` | Same (`false` -> failure) | `DictationSessionCoordinator` |
| Speech binding death vs. cancel during `STOP_GRACE_MS` | `speechWait.isBindingDead` | `SpeechWait.state == State.BindingDead` under `SpeechWait.lock` | Atomically records terminal binding death before `arm()`; cleared to `Closed` on cancel/destroy | `true` -> `failFromWorker(ASR_PROCESS_DIED)` | Log already-ended and return | `DictationSessionCoordinator` |
| Warmup live gate | `!destroyed.get() && state in {STARTING, RECORDING, PROCESSING} && take.arbiter.isOpen` | Coordinator atomic state + `TakeArbiter` | Single authoritative lifecycle state | All true -> invoke `prewarmLearnedUse` on Main | Skip warmup | `DictionaryUseWarmup` |

## 10. File-by-file changes

Production files (9 files):
1. `app/src/main/java/com/envi/wispr/shortcuts/DictationNotificationController.kt` — add `fun minimal(context: Context): Notification` for F-01 rich-notification fallback.
2. `app/src/main/java/com/envi/wispr/ui/SessionForeground.kt` — add `internal fun ensureForegroundForCommand(...)` with rich-notification fallback for F-01.
3. `app/src/main/java/com/envi/wispr/ui/SessionHost.kt` — delete unused `removeForegroundAndDismiss` (removed) seam and update `stopSelfNow` KDoc (F-01 simplification).
4. `app/src/main/java/com/envi/wispr/ui/DictationSessionService.kt` — call `ensureForegroundForCommand(...)` with `DictationNotificationController.minimal(this)` in `onStartCommand` and delete `removeForegroundAndDismiss` (removed) override (F-01).
5. `app/src/main/java/com/envi/wispr/ui/CaptureSessionController.kt` — emit `Closed(true)` + no-file `Ended` when `start()` skips `startCaptureForTake` for a still-live cancelled take so startup cancels settle without hitting `onCaptureSilent()` (F-03 / Codex R1 P2).
6. `app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt` — remove premature `host.removeForegroundAndDismiss()` in `finishSession()` (F-01); reset `DictationSurfaceState.Phase.IDLE` in `destroy()` (F-02); reserve cancel before `IDLE`/haptic, unify close-verified cancel commit in `commitCancelledTake`, and track `captureCloseState` (`CaptureCloseState.AWAITING_REPORT`) so no-file refused starts without `Closed` do not false-fail cancel (F-03); share `failPendingProcessingClose` / `failPendingCancelClose` across `onCaptureSilent()` and `onCaptureDisconnected()`, consolidate `failSpeechExhausted()`, implement `onSpeechBindingDied()`, and handle `isBindingDead` in `continueAfterEnding()` (F-04); extract `closeLearnedWarmupOnMain()`, launch `learnedWarmupJob` after `take` publication with live-state guard, and confine teardown to Main without duplicate close in `finishSession()`'s final block (F-09).
7. `app/src/main/java/com/envi/wispr/ui/PipelineLinks.kt` — add `fun onSpeechBindingDied()` to `PipelineController.Listener` (F-04).
8. `app/src/main/java/com/envi/wispr/ui/PipelineBindings.kt` — add `releaseAudioBinding()` and wire `onBindingDied` and `onNullBinding` on `audioConnection`, `asrConnection`, and `polishConnection` (F-04).
9. `app/src/main/java/com/envi/wispr/ui/SpeechWait.kt` — add `State.BindingDead`, `isBindingDead`, and `bindingDied()` (F-04).

Test & debug fixture files (9 files):
9. `app/src/debug/java/com/envi/wispr/debug/ForegroundProbeService.kt` — add optional `onCommand` hook so `SessionForegroundDeviceTest` can invoke `ensureForegroundForCommand` inside `onStartCommand` for a real `startForegroundService()` request while `foregroundServiceType == FOREGROUND_SERVICE_TYPE_NONE`.
10. `app/src/test/java/com/envi/wispr/ui/SessionForegroundTest.kt` — add F-01 tests for `ensureForegroundForCommand` covering `BACKGROUND_CONTINUATION` `ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC` promotion, rich-notification construction failure falling back to minimal notification (both fresh and admitted), denied `ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC` continuation, `RETAINED_MICROPHONE` non-repromotion, and fresh-start refusal.
11. `app/src/androidTest/java/com/envi/wispr/ui/SessionForegroundDeviceTest.kt` — add real-service `onStartCommand` tests on `ForegroundProbeService` via `startForegroundService()` asserting `FOREGROUND_SERVICE_TYPE_NONE` before `ensureForegroundForCommand` runs and the expected foreground type (`ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC` / `ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE`) afterward across successful promotion and a thrown rich-notification builder using `DictationNotificationController.minimal`, plus adapter coverage for injected platform refusal, proving OS FGS startup deadline survival; also add a service-only stop check calling `targetContext.stopService(Intent(targetContext, DictationSessionService::class.java))` (verifying stop acceptance and unchanged main PID).
12. `app/src/test/java/com/envi/wispr/paste/LipsBubbleWiringTest.kt` — update `finishSession()` drift guard to assert `removeForegroundAndDismiss` (removed) is absent from `finishSession()` and `surface.hide()` precedes `host.stopSelfNow()`.
13. `app/src/test/java/com/envi/wispr/ui/DictationSessionServiceTeardownTest.kt` — add drift guards verifying `onStartCommand` delegates `EXTRA_FOREGROUND_COMMAND` to `ensureForegroundForCommand` and `onDestroy()` calls `stopForeground(STOP_FOREGROUND_REMOVE)` and `DictationNotificationController.dismiss(this)`.
14. `app/src/test/java/com/envi/wispr/ui/DictationSessionRig.kt` — remove `removeForegroundAndDismiss` (removed); add `closeSafely` flag on `FakeCapture`, optional `recordingProtection` / `prewarmLearnedUse` / `chooseLearnedUse` on `coordinator(...)`, and `pipeline.bindingDied(which)` helper on `FakePipeline`.
15. `app/src/test/java/com/envi/wispr/ui/DictationSessionCoordinatorTest.kt` — update `completedTakeInsertsOnce()` for deleted `removeForegroundAndDismiss` (removed); add Product Outcome / concurrency tests for F-02 (`destroy()` resets `IDLE` from `RECORDING`, `PROCESSING`, and protected `FINISHING`), F-03 (`cancelProcessing()` during `STOP_GRACE_MS` with `Closed(true)` and `Closed(false)` with protection disabled, plus protected `Closed(true)` success path — verifying no premature `IDLE`/haptic, exact PCM deletion, zero false toast on `Closed(true)`, and `CAPTURE_CLOSE_UNSAFE_ON_CANCEL` on `Closed(false)`), F-04 (terminal audio loss before `Ended` in `PROCESSING` and `CANCELLING` fails immediately without advancing the silence timer, while post-`Ended` audio loss preserves delivery), and F-09 (concurrent `learnedInventory` completion vs IO `finishSession()` never invokes `prewarmLearnedUse` after `FINISHING`, runs all mutations on Main, and closes any created handle exactly once).
16. `app/src/test/java/com/envi/wispr/ui/SpeechWaitTest.kt` & `app/src/test/java/com/envi/wispr/ui/PolishFailsOpenTest.kt` — add F-04 tests proving immediate `ASR_PROCESS_DIED` on `onBindingDied` after disconnect (`RETRYING`), during Attempt 1, during `STOP_GRACE_MS` before `arm()`, during `RECORDING`, post-answer `#365` polish continuity, and immediate deterministic polish delivery before watchdog when `:polish` binding dies.
17. `app/src/test/java/com/envi/wispr/ui/PipelineProxyTest.kt` — add real `PipelineBindings` tests driving `onBindingDied` and `onNullBinding` across `:audio` (asserting direct `unbindService` called exactly once and `onCaptureDisconnected` fired), `:asr` (asserting `clearSpeech` + `onSpeechBindingDied`), and `:polish` (asserting `polish = null` + `onPolishDisconnected`).

## 11. Testing

1. **Class of every new test:**
   - **Product Outcome** (through `DictationSessionCoordinator` / `SessionForeground.kt` / `PipelineBindings` / `SpeechWait` seams):
     - F-01: when this fails, a user pressing the side button or bubble during degraded processing, rich-notification construction failure, or back-to-back dictation crashes the main process and loses auto-paste.
     - F-02: when this fails, a user whose session service is stopped sees the Quick Settings tile permanently stuck on `"Working locally"` and unresponsive.
     - F-03: when this fails, a user cancelling right after Stop sees `"Audio capture did not finish safely. Try again."` and their cancelled PCM recording stays on disk, or receives a false cancel haptic when capture failed to close.
     - F-04: when this fails, a user stares at `"Working locally"` for 20–320 s after `:asr` binding dies, waits for the full polish watchdog after `:polish` binding dies, or waits 3 s and leaks an audio bind after `:audio` binding dies.
     - F-09: when this fails, a finished dictation leaks a `:dictionary` process binding at idle or spawns one during teardown.
   - **Drift Guard:** `LipsBubbleWiringTest` and `DictationSessionServiceTeardownTest` pinning `onStartCommand` delegation, absence of premature foreground removal in `finishSession()`, and presence of `stopForeground(STOP_FOREGROUND_REMOVE)` in `onDestroy()`.
   - **Harness Contract:** `SessionForegroundDeviceTest` staging `FOREGROUND_SERVICE_TYPE_NONE` on real `ForegroundProbeService` on Android 17 to prove OS `startForeground()` behavior and process survival.
2. **What revert would turn each test red?**
   - F-01: restore `!coordinator.hasAdmittedTake` guard, drop minimal notification fallback, or re-add premature `stopForeground()` in `finishSession()`.
   - F-02: remove `host.updateSurfacePhase(DictationSurfaceState.Phase.IDLE)` in `destroy()`.
   - F-03: remove `if (capture.isBound && !capture.endingArrived)` wait, restore premature `SESSION_CANCELED` haptic, or skip `captureCloseState` check in `commitCancelledTake`.
   - F-04: revert `PipelineBindings` `onBindingDied`/`onNullBinding` or `releaseAudioBinding`, revert `onCaptureDisconnected()` `PROCESSING`/`CANCELLING` arms, or revert `SpeechWait.bindingDied`.
   - F-09: restore off-main `learnedWarmup` close in `finishSession()` or drop the live-state guard before `prewarmLearnedUse.invoke(use)`.
3. **What is deliberately NOT tested in JVM unit tests, and why?**
   - Real AMS `ForegroundServiceDidNotStartInTimeException` (external) startup-deadline enforcement and real `TileService` binder refresh require an Android OS instance and are verified on the disposable `EnviousWispr_Android_17` emulator acceptance gate (§11.1).

### 11.1 Hardware UAT spec

- **Subsystem:** heart path
- **Recipe:** Run via `@uat-verifier` on the disposable `EnviousWispr_Android_17` emulator acceptance target using `scripts/uat/wispr_eyes.py` (with `WISPR_SERIAL` set) and `am instrument` (never touching any physical phone):
  1. **F-01 (Real `startForegroundService()` startup deadline + back-to-back dictation):** Run `SessionForegroundDeviceTest` via `am instrument` on `EnviousWispr_Android_17`. Using `ForegroundProbeService.onCommand` inside `onStartCommand` for a real `startForegroundService()` request, assert `foregroundServiceType == FOREGROUND_SERVICE_TYPE_NONE` before `ensureForegroundForCommand` runs and the expected foreground type (`ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC` / `ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE`) afterward across successful promotion and a thrown rich-notification builder falling back to `DictationNotificationController.minimal`; treat injected platform refusal as adapter coverage. Record foreground outcome and process survival. Then run back-to-back dictation into a focused editor via `wispr_eyes.py`, confirming both sentences land cleanly with zero `ForegroundServiceDidNotStartInTimeException` (external) and no unclean `PasteAccessibilityService` stop.
  2. **F-02 (Service-only stop via app instrumentation + live Quick Settings tile):** Hold a take in `PROCESSING` on the disposable emulator, record the `com.envi.wispr` main process PID, call `targetContext.stopService(Intent(targetContext, DictationSessionService::class.java))` from app instrumentation (not shell `am stopservice`, since `DictationSessionService` is `exported="false"`), and assert `stopService` returned `true`. Verify `DictationSessionService` stopped while the main process PID stayed identical (proving `ModelBootstrapApplication.onCreate()` did NOT run). Open Quick Settings, verify the tile displays `"EnviousWispr"` / `"Tap to dictate"`, tap the tile, and confirm a new take reaches `LISTENING`.
  3. **F-03 (Rapid Stop -> Cancel PCM deletion + zero false toast):** Start a dictation on the emulator, observe the active take's PCM file path in app cache before Cancel, issue Stop followed immediately by Cancel, and verify that exact PCM file disappears before starting another take and zero `"Audio capture did not finish safely"` toast appears.
- **Expected observation:** All `SessionForegroundDeviceTest` rows pass; editor holds both back-to-back sentences verbatim; zero fatal exceptions in logcat; `stopService` returns `true` with unchanged main PID while the Quick Settings tile shows `"Tap to dictate"` and starts a fresh `LISTENING` take on tap; exact cancelled PCM file is deleted immediately with zero false capture-close error toast.
- **Phone state to restore afterwards:** Restore emulator state via `wispr_eyes.py restore` (never `--all-devices`, never touch any physical phone).

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `SessionForegroundTest` (F-01 rows) | Product Outcome | `ensureForegroundForCommand` promotes `ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC` on `BACKGROUND_CONTINUATION` + `NONE`, falls back to minimal notification on rich build throw, keeps `RETAINED_MICROPHONE`, refuses fresh denial | Restore `!hasAdmittedTake` guard or drop minimal fallback |
| `SessionForegroundDeviceTest` (F-01 rows) | Harness Contract | Real Android `Service` with `FOREGROUND_SERVICE_TYPE_NONE` satisfies `startForeground()` on success, rich-notification failure, and handles platform refusal without crash | Skip `startForeground()` on `NONE` or on rich build throw |
| `DictationSessionCoordinatorTest` (F-02, F-03, F-04 audio, F-09 rows) | Product Outcome | `destroy()` resets `IDLE`; `cancelProcessing()` waits for capture close, checks `captureCloseState` for protected & unprotected takes, deletes PCM; terminal audio loss before `Ended` fails immediately; `learnedWarmup` thread-safe on Main with zero leaks | Revert respective F-02 / F-03 / F-04 / F-09 change |
| `SpeechWaitTest`, `PolishFailsOpenTest`, `PipelineProxyTest` (F-04 rows) | Product Outcome | Immediate `ASR_PROCESS_DIED` on `onBindingDied`/`onNullBinding` across states; `#365` post-answer polish preserved; open polish falls back immediately before watchdog; real `PipelineBindings` unbinds audio once and forwards all 3 services' terminal callbacks | Revert `SpeechWait.bindingDied` or `PipelineBindings` overrides |
| `LipsBubbleWiringTest` & `DictationSessionServiceTeardownTest` | Drift Guard | `onStartCommand` delegates to `ensureForegroundForCommand`; `finishSession()` omits foreground removal; `onDestroy()` removes foreground | Restore premature removal or bypass helper |

## 12. Blast radius & rollback

- **Modules touched:** `:app` only (`app/src/main/java/com/envi/wispr/ui/`, `app/src/main/java/com/envi/wispr/shortcuts/DictationNotificationController.kt`, `app/src/debug/java/com/envi/wispr/debug/ForegroundProbeService.kt`, and corresponding tests under `app/src/test/java/com/envi/wispr/` and `app/src/androidTest/java/com/envi/wispr/ui/`).
- **Modules deliberately NOT touched:** `:llama-android`, `:mnn-android`, `:accelerator-benchmark`, `audio/`, `asr/`, `vad/`, `polish/`, `models/`, `paste/` production code, `providers/`, `history/`, AIDL, Room schemas, `AndroidManifest.xml`.
- **Exact revert steps:** `git revert <commit-sha>` cleanly restores all touched files with zero migration or storage side effects.

## 13. Ship criteria specific to THIS change

**Target:** Pass if 0 failures/errors/skips across the full `:app:testDebugUnitTest` suite including all new F-01/F-02/F-03/F-04/F-09 unit tests, 0 visibility/citation hits, Codex review `VERDICT: CLEAN`, and `EnviousWispr_Android_17` emulator UAT + `SessionForegroundDeviceTest` confirm `NONE`-type promotion, back-to-back dictation, rapid Stop->Cancel exact PCM deletion, and post-service-stop tile recovery with 0 FGS crashes | Verify: `scripts/measure-tests.sh && scripts/check-visibility.py && scripts/check-cited-symbols.py --base origin/main`

- [ ] `EXTRA_FOREGROUND_COMMAND` with `FOREGROUND_SERVICE_TYPE_NONE` (including `BACKGROUND_CONTINUATION` and rich-notification build failure) invokes `startForeground()` without `ForegroundServiceDidNotStartInTimeException` (external), and `finishSession()` leaves foreground removal solely to `onDestroy()`.
- [ ] Service-only `DictationSessionService` teardown (same main PID) resets `DictationSurfaceState` to `IDLE` so `DictationTileService` displays `"Tap to dictate"` and starts a fresh take on tap.
- [ ] Rapid Stop -> Cancel within `STOP_GRACE_MS` waits for capture close, deletes the exact raw PCM file, plays no premature cancel haptic, emits zero false toast on `Closed(true)`, and reports `CAPTURE_CLOSE_UNSAFE_ON_CANCEL` on `Closed(false)` regardless of protection state.
- [ ] Permanent `:asr`, `:polish`, and `:audio` binding loss (`onBindingDied` / `onNullBinding`) unbinds direct audio once and fails fast or falls back immediately without breaking `#365` post-answer polish continuity or post-`Ended` transcription.
- [ ] `learnedWarmup` / `learnedWarmupJob` are mutated strictly on Main with zero leaked handles and no duplicate close call.

## 13b. Known limits

- The field-observed `ForegroundServiceDidNotStartInTimeException` (external) crash and the ordinary OEM/OS user path into `BACKGROUND_CONTINUATION` remain `NOT VERIFIED` until reproduced in production or on an affected physical device. `SessionForegroundDeviceTest` verifies `ensureForegroundForCommand` inside `ForegroundProbeService.onStartCommand` on a real `startForegroundService()` request starting from `FOREGROUND_SERVICE_TYPE_NONE` (covering successful promotion and a thrown rich-notification builder), while injected platform refusal is treated as adapter coverage rather than reproduction of an OS refusal.
- Ongoing acceptance testing runs on the disposable `EnviousWispr_Android_17` emulator per project device rules rather than on the founder's personal phone.
- Emitting `Closed(resourcesClosed)` from `AudioCaptureService` refused-start setup-cleanup exits (`AudioCaptureService.kt:588`, `AudioCaptureService.kt:785`) is intentionally deferred out of this PR because concurrent PR #703 owns `AudioCaptureService.kt`; `DictationSessionCoordinator` tracks `captureCloseState` (`CaptureCloseState.AWAITING_REPORT`) so no-file refused starts without `Closed` settle cleanly today and automatically enforce `CAPTURE_CLOSE_UNSAFE_ON_CANCEL` once `AudioCaptureService` emits `Closed(false)` on a failed setup cleanup.

## 14. Open questions

None. All five defects and all Round 1 plan review findings are grounded in verified code; founder autopilot approval applies after Codex plan clearance.

## 15. Related

- Heart Audit report (`heart-audit.md`: sections `F-01`, `F-02`, `F-03`, `F-04`, `F-09`)
- Prior plans/PRs: `#115`, `#186`, `#216`, `#356`, `#365`, `#419`, `#498` (PR #499), `#574`, PR #500, PR #515
