# Fix: Audio Bluetooth Route & Silence Writer Hardening — 2026-12-26

GitHub issue: none (verified Heart Path Audit findings F-05, F-07, F-08). Tier: MEDIUM. Status: APPROVED (founder autopilot 2026-12-26).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code
mixed_pr: true

Detected lanes: `Code` (`app/src/main/java/com/envi/wispr/audio/**`, `app/src/test/java/com/envi/wispr/audio/**`) and `Docs/dev-tooling` (`docs/feature-requests/fix-2026-12-26-audio-bt-route.md`). Obligations: `tests`, `visibility`, `codex-review`, `hardware-uat`, `cited-symbols`.

**PAR rows closed:** none.

**Hardware UAT:** Y. Before merge (on the combined Play internal-testing candidate delivered to the founder's S26), enable **Keep earbuds ready** (restoring its prior setting afterward), run a cold Bluetooth earbud take and an immediate second take into the same real third-party editor, confirm the first take opened without adopting a warm hold, the warm hold started after it ended (`route hold start=`), and the second take adopted that hold (`route adopt=`); verify the headset was the active recording input during speech in both takes using the observed route during capture (`route live=` / History device label, not `route start=` alone), verify both distinct phrases appear once in the same editor, and record any observed reset or warm-hold failure. Mark delayed SCO (>3.0 s blocked read), within-take port ID re-enumeration, and repeated-zero `AudioTrack.write` hardware cases `NOT VERIFIED` if they cannot be staged. On the Android 17 emulator (which cannot attach a physical Bluetooth SCO microphone), `@uat-verifier` verifies general live microphone capture and dictation end-to-end with zero regressions; BT-specific liveness/reset/silence-writer fault paths are proven by deterministic JVM unit tests. Founder's phone pass is required before merge (`delivery.md`).

Consolidation: none. All three fixes sit directly inside their existing single owners (`TakeRoute`, `SilenceWriter`, and the one existing `takeRoute.armDeadline` call in `AudioCaptureService`) with no new coordinator, service, or parallel state machine.

## Preface — User Rubric

Persona: **Diana Foster** (senior PM, healthtech; dictates quick Slack, Gmail, and doc updates between meetings wearing Bluetooth earbuds without switching apps).

1. **Who is this user in this moment?** Walking out of a standup with Bluetooth earbuds paired to her Android phone, tapping the floating bubble in Slack to send a three-sentence follow-up before her next call.
2. **Why would they want this?** "When my earbuds take a few seconds to wake up, I want the app to wait and connect instead of failing with a microphone error and making me start over."
3. **How would they invoke it?** Voluntary dictation via the floating lips bubble or Samsung side-button double-press while already in Slack, Gmail, or WhatsApp.
4. **What app are they in?** Slack, Gmail, WhatsApp, Chrome, and Docs — any focused editable field where a failed start interrupts her flow.
5. **What is their natural input?** "Running five minutes behind for the triage review.", "Can you share the updated launch checklist before noon?", "Let's keep the clinical sign-off scope unchanged for this sprint.", "Looks good to me, ship it after QA passes.", "I'll follow up with Alex after lunch."
6. **What does success feel like?** The lips spin briefly while her earbuds finish connecting, then open normally and capture her words — she notices nothing broken and moves on. After she stops, her phone stays cool and idle even if the headset audio route drops.
7. **What does wrong-not-broken look like?** Seeing "The microphone stopped answering. Try again." at 3 seconds even though her earbuds were about to connect at 3.5 seconds, or feeling her phone get warm for 30 seconds after dictating because a stopped silent track spun a CPU core.
8. **What would a power user hack around this to get?** Switching Input Device from Auto to Phone (giving up earbuds entirely) or turning off "Keep earbuds ready" to avoid battery drain.
9. **What level of control would they want?** Zero new settings — Bluetooth start recovery and warm-hold teardown should work reliably automatically under the existing Input Device and Keep earbuds ready settings.

### Cross-persona check

- **Priya Ramachandran** / **Marcus Weber** / **Aaron Wu**: frequent short dictations with earbuds or headsets benefit directly from reliable cold-start recovery and zero post-take CPU spin; non-Bluetooth microphone paths are untouched.
- **Dr. Elena Vasquez**: zero telemetry, privacy, or network changes; audio stays strictly on-device in `:audio`.
- **Meera Patel** / **Frank Chen**: zero new UI, copy, or settings complexity; fewer unexplained "microphone stopped answering" errors.
- Disagreement across personas: none.

---

## 0. TL;DR

Fix three verified defects in `:audio` Bluetooth routing and warm-hold silence playback from the 2026-12-26 Heart Path Audit (F-05 P1, F-07 P2, F-08 P2): (1) emit a bounded 1,000 ms waiting liveness heartbeat from `TakeRoute` on `AudioRouteThread` while the Bluetooth `LiveGate` is `WAITING`, wired via one callback argument in `AudioCaptureService` to `TakeEventPublisher.offerTick`, so `CaptureSessionController.TAKE_SILENT_BOUND_MS` (3,000 ms) cannot preempt `TakeRoute`'s 3,500 ms communication-device reset when `AudioRecord.read` blocks during SCO negotiation; (2) pass the freshly matched `AudioDeviceInfo` from `availableCommunicationDevices` (instead of the stale `sink` snapshot) to `setCommunicationDevice` in `TakeRoute.reset`; and (3) fail `SilenceWriter.run` after `MAX_CONSECUTIVE_ZEROS` (proposed) (`5`) consecutive zero-byte writes so a stalled `AudioTrack` cannot spin a CPU core at 100% for up to 30 s. Tier: MEDIUM. Proven by deterministic JVM unit tests and emulator heart-path UAT.

## 1. Problem

Heart Path Audit (`heart-audit.md`) verified three reproducible defects in `app/src/main/java/com/envi/wispr/audio/`:

1. **F-05 [P1] — 3.0 s silence bound preempts 3.5 s Bluetooth reset:** `CaptureSessionController.start` (`app/src/main/java/com/envi/wispr/ui/CaptureSessionController.kt:133`) arms `TAKE_SILENT_BOUND_MS` (`3_000L`) alongside `LIVE_WAIT_BOUND_MS` (`2 * LiveGate.DEADLINE_MS + 1_000L = 8_000L`). In `:audio`, `AudioCaptureService.captureLoop` (`app/src/main/java/com/envi/wispr/audio/AudioCaptureService.kt:656`) calls `active.record.read(buffer, 0, requested, AudioRecord.READ_BLOCKING)` and calls `takeEvents.offerTick(...)` (`AudioCaptureService.kt:661`) only after `bytesRead > 0`. When Bluetooth SCO bring-up blocks `AudioRecord.read` (or returns `0`) past 3.0 s, zero ticks arrive (`onEarbudFacts` intentionally does not re-arm `TAKE_SILENT_BOUND_MS`, `CaptureSessionController.kt:294`). At 3,000 ms, `DictationSessionCoordinator.onCaptureSilent` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:778`) aborts the take with `AUDIO_PROCESS_UNRESPONSIVE` 500 ms before `TakeRoute.armDeadline` (`app/src/main/java/com/envi/wispr/audio/TakeRoute.kt:368`) can execute its 3,500 ms reset (`LiveGate.DEADLINE_MS`, `app/src/main/java/com/envi/wispr/audio/LiveGate.kt:100`).
2. **F-07 [P2] — `TakeRoute.reset` passes stale `AudioDeviceInfo`:** `TakeRoute.reset` (`app/src/main/java/com/envi/wispr/audio/TakeRoute.kt:408`) checks `audioManager.availableCommunicationDevices.any { it.type == sink.type && it.productName?.toString() == sink.productName?.toString() }`, discards the matched live device, and passes the original `sink` snapshot to `audioManager.setCommunicationDevice(sink)`. When Samsung re-enumerates the headset with a fresh `id` (the documented behavior in `WarmHoldOwner.kt:15` and `InputDevicePick.kt:9`), `setCommunicationDevice(sink)` rejects the stale `id` with `IllegalArgumentException` or `false`, wasting the one allowed reset (`LiveGate.MAX_RESETS = 1`).
3. **F-08 [P2] — `SilenceWriter.run` busy-spins on repeated zero writes:** `SilenceWriter.run` (`app/src/main/java/com/envi/wispr/audio/SilenceWriter.kt:24`) loops `while (state.get() == State.RUNNING)` and exits only on `write() < 0` or an exception. If Android's `AudioTrack.write` returns `0` non-blockingly (e.g., stopped/preempted track during the 30 s `WarmHold.HOLD_MS` window in `WarmHoldOwner.kt:217`), `WarmHoldSilence` spins at 100% CPU until `holdExpiry` fires up to 30 s later.

## 2. Goals & non-goals

### 2.1 Goals
- Keep the existing 8.0 s end-to-end startup cap (`CaptureSessionController.LIVE_WAIT_BOUND_MS`). Emit waiting heartbeats from `TakeRoute` so the 3.0 s `CaptureSessionController.TAKE_SILENT_BOUND_MS` silence watchdog cannot preempt Bluetooth recovery when `AudioRecord.read` blocks during `LiveGate.State.WAITING`; the post-reset wait ends at the earlier of `TakeRoute`'s second 3.5 s deadline and `LIVE_WAIT_BOUND_MS`, while still detecting a genuinely frozen `:audio` process, wedged `AudioRouteThread`, deadlocked `sessionLock`, or wedged stop/cancel within 3.0 s.
- Cancel the waiting heartbeat deterministically on every exit from `WAITING` (`announceLive`, `LiveGate.DeadlineAction.FORCE` both forced and refused, `stopWatching`/`close`, and `!stillWaiting()`), leaving zero timers and zero idle cost.
- Pass the live matched `AudioDeviceInfo` from `availableCommunicationDevices` in `TakeRoute.reset` (preferring an exact `(isSink, id, type, name)` match and falling back to `InputDeviceResolver.communicationSinkFor` for Samsung device ID re-enumeration), never passing a stale snapshot handle to `setCommunicationDevice`.
- Bound consecutive zero returns in `SilenceWriter.run` (`MAX_CONSECUTIVE_ZEROS` (proposed) = `5`) so a non-progressing silent track fails once cleanly and stops the warm hold, while preserving tolerance for transient single/short zero writes followed by positive writes.

### 2.2 Non-goals
- No changes to `CaptureSessionController`, `DictationSessionCoordinator`, `LiveGate` thresholds/timings (`DEADLINE_MS = 3_500L`, `MAX_RESETS = 1`), `WarmHold.HOLD_MS` (`30_000L`), AIDL interfaces, UI copy, or non-Bluetooth capture paths.
- No changes to `captureLoop` or anything running on `AudioCaptureThread`.

## 2.5 Grounding brief — MANDATORY before §3

### 1. Trace producer → owner → consumer, end to end

Command run: `git grep -n "TakeRoute\|SilenceWriter\|armDeadline\|offerTick\|TAKE_SILENT_BOUND_MS" app/src/`

- **F-05 liveness path:**
  1. Main process `CaptureSessionController.start` (`app/src/main/java/com/envi/wispr/ui/CaptureSessionController.kt:133`) arms `TAKE_SILENT_BOUND_MS = 3_000L` and `LIVE_WAIT_BOUND_MS = 8_000L`, registers `takeListener` (`CaptureSessionController.kt:138`), then calls `startCaptureForTake(...)` (`CaptureSessionController.kt:148`).
  2. `:audio` process `AudioCaptureService.startRecording` (`app/src/main/java/com/envi/wispr/audio/AudioCaptureService.kt:405`) resets tick throttle (`takeEvents.resetTicks()`), resolves route (`TakeRoute.resolve`, line 445), creates `TakeRoute` (line 481), starts `AudioCaptureThread` (line 575), and for `route.needsBluetooth` calls `takeRoute.watchSink`, `takeRoute.reportEarbuds`, and `takeRoute.armDeadline` (`AudioCaptureService.kt:593-604`).
  3. `AudioCaptureService.captureLoop` (`AudioCaptureService.kt:656-668`) blocks in `active.record.read(..., AudioRecord.READ_BLOCKING)`, then calls `takeEvents.offerTick(active.takeId, if (active.liveVisible) ... else 0L)`.
  4. `TakeEventPublisher.offerTick` (`app/src/main/java/com/envi/wispr/audio/TakeEventPublisher.kt:181`) atomically claims the single preallocated heartbeat slot via `tickState.compareAndSet(TICK_IDLE, TICK_WRITING)`, throttled by `TICK_INTERVAL_NANOS = 1_000_000_000L`, and unparks the `TakeEventPublisher` worker thread, which invokes `ITakeListener.onTick(takeId, elapsedMs)` (`TakeEventPublisher.kt:399`).
  5. Main process `CaptureSessionController.takeListener.onTick` (`CaptureSessionController.kt:282`) posts to Main, validates `ours(takeId)`, calls `rearmSilenceBound()` (rescheduling `silenceBound` for `+3_000L`), and emits `CaptureEvent.Tick(elapsedMs)`.
  6. `DictationSessionCoordinator.onTakeTick` (`app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt:808`) returns immediately when `state.get() != SessionState.RECORDING`, so pre-live ticks (`elapsedMs = 0L`) strictly re-arm liveness and touch no UI timer.
  7. **Why `AudioCaptureService.kt` requires a 1-line edit:** `TakeRoute` holds no reference to `takeEvents` or `takeId` (`TakeRoute.kt:48-60`). Its only callback into `TakeEventPublisher` is `reportEarbuds` (`AudioCaptureService.kt:594`), whose event `onEarbudFacts` explicitly skips `rearmSilenceBound()` (`CaptureSessionController.kt:294`). Passing `onWaitingTick = { takeEvents.offerTick(takeId, 0L) }` to `takeRoute.armDeadline` is the minimal, single-line wiring needed to bridge `TakeRoute` to `TakeEventPublisher`.

- **F-07 reset path:**
  1. `TakeRoute.armDeadline` (`TakeRoute.kt:381`) invokes `reset(audioManager)` on `AudioRouteThread` under `locked` (`sessionLock`) on the first `LiveGate.DeadlineAction.RESET`.
  2. `TakeRoute.reset` (`TakeRoute.kt:408-421`) inspects `audioManager.availableCommunicationDevices`, calls `clearCommunicationDevice()`, then `setCommunicationDevice(...)`, and calls `hold.markCommunicationSet()` if `true`.
  3. Consumers of `TakeRoute.sink`: `TakeRoute.watchSink` (`TakeRoute.kt:253`), `TakeRoute.reset` (`TakeRoute.kt:408`), `WarmHoldOwner.eligible` (`WarmHoldOwner.kt:65`), and `WarmHoldOwner.start` (`WarmHoldOwner.kt:79`). Only `TakeRoute.reset` passes the `AudioDeviceInfo` handle itself to `setCommunicationDevice`; all other sites read only `type` and `productName` (or nullability).

- **F-08 silence writer path:**
  1. `WarmHoldOwner.AudioTrackSilence.play` (`app/src/main/java/com/envi/wispr/audio/WarmHoldOwner.kt:217`) creates `SilenceWriterThread(write = { built.write(zeros, 0, zeros.size) }, onFailed = onFailed)` and starts `WarmHoldSilence`.
  2. `SilenceWriterThread` (`app/src/main/java/com/envi/wispr/audio/SilenceWriterWatch.kt:15`) owns one `SilenceWriter(write, onFailed)` and counts down `exit` in `finally` after `writer.run()` returns.
  3. On failure, `SilenceWriter.fail` calls `onFailed` once (`RUNNING -> FAILED` CAS), which triggers `WarmHoldOwner`'s `onPlaybackFailed` (`WarmHoldOwner.kt:88`): posts to `AudioRouteThread` -> acquires `sessionLock` -> ends that exact hold as `WarmHold.END_TRACK_FAILED`, stopping the track, releasing the route, and calling `onIdle()`.

### 2. Find the existing authority before proposing one

- **Route deadline and watches:** `TakeRoute` already owns the `AudioRouteThread` `RouteScheduler`, `deadline`, `announceLive`, `stopWatching`, `close`, and `reset`.
- **Device identity and sink matching:** `InputDeviceCandidate.from(AudioDeviceInfo)` (`app/src/main/java/com/envi/wispr/audio/InputDevicePick.kt:53`) already normalizes `(id, type, productName?.toString().orEmpty(), isSource, isSink)`, and `InputDeviceResolver.communicationSinkFor` (`app/src/main/java/com/envi/wispr/audio/InputDeviceResolver.kt:74`) already owns `(isSink, type, name)` sink selection for `TakeRoute.resolve` (`TakeRoute.kt:97`). `TakeRoute.reset` reuses both directly (preferring an exact `id` match first, then falling back to `InputDeviceResolver.communicationSinkFor`) without modifying `InputDeviceResolver.kt` (outside this branch's file ownership).
- **Heartbeat transport and throttling:** `TakeEventPublisher.offerTick` (`TakeEventPublisher.kt:181`) already owns lock-free, allocation-free, 1 s throttled heartbeat publishing.
- **Warm-hold write loop:** `SilenceWriter` (`SilenceWriter.kt:15`) already owns the single `RUNNING`/`STOPPED`/`FAILED` state machine and failure callback.
- No new authority is proposed.

### 3. Read prior attempts and live direction

- `.claude/knowledge/bluetooth-capture-android.md` records founder decisions 2026-09-18: Bluetooth takes wait on `LiveGate` (`DEADLINE_MS = 3_500L`, `MAX_RESETS = 1`, reset once then force/refuse), never silently fall back to the phone while earbuds are connected, identify devices by `(type, productName)` rather than `id`, and keep the 30 s silent warm hold (`WarmHold`, `SilenceWriter` #241, `SilenceWriterWatch` #257).
- `TakeEventPublisher.kt:172` (#280) explicitly notes `offerTick` is atomic via `tickState.compareAndSet(TICK_IDLE, TICK_WRITING)` so overlapping callers cannot corrupt a heartbeat, and `TakeRoute.kt:277` (#327) ensures going live allocates nothing and takes no lock on `AudioCaptureThread`.
- `AudioServiceShapeTest.kt:79-145` pins an exact allowlist of `AudioCaptureService` methods, fields, `CaptureSession` fields, log templates, and thread names; none of those change.

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

- **Startup budget vs route deadline:** `CaptureSessionController.start` (`CaptureSessionController.kt:133`) starts the 8.0 s `LIVE_WAIT_BOUND_MS` clock BEFORE listener registration and recorder setup, whereas `TakeRoute.armDeadline` (`TakeRoute.kt:368`) starts its first 3.5 s clock AFTER setup and starts its second 3.5 s clock after `reset` returns. Waiting heartbeats re-arm ONLY `TAKE_SILENT_BOUND_MS` (3.0 s), never `LIVE_WAIT_BOUND_MS`; therefore the post-reset wait ends at the earlier of `TakeRoute`'s second 3.5 s deadline and `LIVE_WAIT_BOUND_MS` (e.g., after 2.0 s of setup and no admitted audio, reset runs at 5.5 s and `LIVE_WAIT_BOUND_MS` terminates cleanly as `LIVE_WAIT_DEADLINE` at 8.0 s).
- **`:audio` vs main process:** `TAKE_SILENT_BOUND_MS` runs on main; `AudioRecord.read` blocks on `AudioCaptureThread` in `:audio`; `TakeRoute` timers run on `AudioRouteThread` in `:audio`; `TakeEventPublisher` delivers oneway AIDL callbacks from its daemon worker thread.
- **Blocked `AudioRecord.read` vs truly wedged `:audio`:** Running the waiting heartbeat on `AudioRouteThread` and checking `stillWaiting()` inside `locked` (`sessionLock`) ensures a frozen `:audio` process, wedged `AudioRouteThread`, or deadlocked `sessionLock` stops ticking and still trips `TAKE_SILENT_BOUND_MS` in 3.0 s.
- **Blocked `AudioRecord.read` during Stop/Cancel (`PROCESSING`/`CANCELLING`):** When `endTakeLocked` runs, `claimEnding` clears `isRecording.set(false)`. Because `stillWaiting()` checks `isRecording.get()`, the waiting heartbeat self-cancels immediately and does NOT mask a wedged recorder close during `PROCESSING`/`CANCELLING`.
- **Single-threaded `AudioRouteThread` vs `AudioCaptureThread` (`releaseSession`):** `waitingTick` (proposed) and `announceLive` execute sequentially on `AudioRouteThread`; `waitingTick` (proposed) and `stopWatching()` serialize via `locked` (`sessionLock`) plus the identity guard `waitingTick !== this`, so a dequeued callback cannot re-post itself after `stopWatching()`/`close()`.
- **`AudioTrack.stop` racing zero-return failure in `SilenceWriter`:** `WarmHoldOwner.AudioTrackSilence.stop()` calls `writer?.stop()` before `t.stop()`, transitioning `RUNNING -> STOPPED`, so a concurrent zero-count failure loses the `RUNNING -> FAILED` CAS and never spuriously reports `END_TRACK_FAILED`.

### 5. Prove the high-risk premises

- API 36 `AudioManager` has a package-private constructor and `AudioDeviceInfo` is `final`, so JVM tests under `unitTests.isReturnDefaultValues = true` (`app/build.gradle.kts:143`) cannot subclass `AudioManager` or populate `AudioDeviceInfo` properties. Injecting a thin `CommunicationDeviceAccess` (proposed) platform boundary (`offeredSinks` (proposed), `describe`, `clear`, `select`) into `TakeRoute.resetWith` (proposed) lets JVM tests drive the production reset path directly with distinct old and current handles carrying real `(id, type, name, isSink)` values, asserting clear-before-set ordering, exact current-handle selection, and zero clear/set calls when no match is offered.
- `TakeEventPublisher.offerTick` (`TakeEventPublisher.kt:181-197`) takes zero locks, allocates zero objects, and uses `tickState.compareAndSet(TICK_IDLE, TICK_WRITING)`, making it safe to call from `AudioRouteThread` inside `locked` (`sessionLock`) without any lock-order inversion against `AudioCaptureThread` or `TakeEventPublisher`'s worker thread.
- Worst-case tick gap math with `WAITING_TICK_MS` (proposed) = `1_000L` and `TICK_INTERVAL_NANOS = 1_000_000_000L`: even if one beat lands slightly under 1.0 s after an earlier beat (due to ms/ns truncation or a prior capture-thread tick) and is throttled, the very next beat lands at `<= 2,001 ms` after the last accepted beat — leaving ~1,000 ms headroom below `TAKE_SILENT_BOUND_MS = 3_000L`.
- Zero `AudioCaptureService` fields, methods, log templates, or thread names are added, preserving `AudioServiceShapeTest` and `CaptureThreadPathTest`.

## 3. Design

### F-05 — Waiting liveness heartbeat in `TakeRoute`
1. Add `internal const val WAITING_TICK_MS = 1_000L` (`WAITING_TICK_MS` (proposed)) to `TakeRoute.Companion`.
2. Add `@Volatile private var waitingTick: Runnable? = null` (`waitingTick` (proposed)) and helper `private fun stopWaitingTick()` (`stopWaitingTick` (proposed)) to `TakeRoute`:
   ```kotlin
   private fun stopWaitingTick() {
       waitingTick?.let { runCatching { scheduler.removeCallbacks(it) } }
       waitingTick = null
   }
   ```
3. Extend `TakeRoute.armDeadline` with a required `onWaitingTick: () -> Unit` (`onWaitingTick` (proposed)) parameter (no default, per `validation-discipline.md` silent-empty-traps so no caller silently drops it):
   - Create `tick = object : Runnable`:
     ```kotlin
     override fun run() {
         locked {
             if (closed.get() || waitingTick !== this || !stillWaiting()) {
                 if (waitingTick === this) waitingTick = null
                 return@locked
             }
             onWaitingTick()
             scheduler.postDelayed(this, WAITING_TICK_MS)
         }
     }
     ```
   - Assign `waitingTick = tick` and call `scheduler.post(tick)` right after arming `deadline` (immediate first post ensures even a >2 s `setCommunicationDevice()` startup resets `TAKE_SILENT_BOUND_MS` immediately upon entering wait; subsequent beats fire every `WAITING_TICK_MS = 1_000L`).
   - Inside `deadline`'s `LiveGate.DeadlineAction.FORCE` branch, call `stopWaitingTick()` immediately before forcing or calling `onRefused()` (while `LiveGate.DeadlineAction.RESET` keeps `waitingTick` running across the second 3.5 s window).
   - Call `stopWaitingTick()` in `announceLive` and in `stopWatching()`.
4. In `AudioCaptureService.kt`, pass `onWaitingTick = { takeEvents.offerTick(takeId, 0L) }` to `takeRoute.armDeadline(...)`.

**Rejected alternative:** Raising `CaptureSessionController.TAKE_SILENT_BOUND_MS` above `3_500L` (e.g., to `4_500L`). Rejected because it would weaken frozen-`:audio` detection across all states (`RECORDING`, `PROCESSING`, `CANCELLING`) and across non-Bluetooth takes, and would violate our file-ownership boundary (`CaptureSessionController.kt`).

### F-07 — Fresh matched `AudioDeviceInfo` in `TakeRoute.reset`
1. Define a thin `internal interface CommunicationDeviceAccess<T>` (`CommunicationDeviceAccess` (proposed)) inside `TakeRoute.kt` (alongside `RouteScheduler`) with four operations: `offeredSinks(): List<T>`, `describe(device: T): InputDeviceCandidate`, `clear()`, and `select(device: T): Boolean`.
2. Implement `internal fun <T> resetWith(original: InputDeviceCandidate, access: CommunicationDeviceAccess<T>): Boolean` (`resetWith` (proposed)) on `TakeRoute`:
   - Reads `offered = access.offeredSinks()` and `candidates = offered.map(access::describe)` inside `runCatching`.
   - Matches exact `(isSink, id, type, name)` first; if not found (e.g., Samsung port ID re-enumeration), delegates to `InputDeviceResolver.communicationSinkFor(original, candidates)` so initial selection and reset share the exact same `(isSink, type, name)` matching authority.
   - If no offered sink matches, returns `false` without calling `access.clear()` or `access.select(...)`.
   - Otherwise calls `access.clear()`, then `access.select(current)` passing the live handle from `offered`, marks `hold.markCommunicationSet()` when `true`, and logs `"communication device reset threw: ${e.javaClass.simpleName}"` on exception.
3. Update `TakeRoute.reset(audioManager)` to wrap `audioManager` in `CommunicationDeviceAccess<AudioDeviceInfo>` (using `InputDeviceCandidate.from`) and delegate directly to `resetWith` (proposed). Add an `internal` `armDeadline` overload taking `performReset: () -> Boolean` (proposed) so JVM tests drive the full `armDeadline` -> `LiveGate.deadlinePassed()` -> `resetWith` (proposed) lifecycle end-to-end while production `armDeadline(audioManager, ...)` delegates with `performReset = { reset(audioManager) }`.

**Rejected alternative:** Matching only by `firstOrNull { it.type == original.type && it.productName == original.productName }` without `InputDeviceResolver.communicationSinkFor` or an injected reset boundary. Rejected because reusing `InputDeviceResolver.communicationSinkFor` consolidates sink matching onto one owner, and injecting `CommunicationDeviceAccess` (proposed) lets JVM tests exercise the production reset path directly without relying on unconstructible Android SDK subclasses.

### F-08 — Bounded consecutive zero returns in `SilenceWriter.run`
1. Add `internal const val MAX_CONSECUTIVE_ZEROS = 5` (`MAX_CONSECUTIVE_ZEROS` (proposed)) in `SilenceWriter.Companion`.
2. In `SilenceWriter.run()`, track `var consecutiveZeros = 0` (`consecutiveZeros` (proposed)):
   - `written < 0`: `fail(); return`
   - `written == 0`: increment `consecutiveZeros`; if `consecutiveZeros >= MAX_CONSECUTIVE_ZEROS`, `fail(); return`
   - `written > 0`: reset `consecutiveZeros = 0`

**Rejected alternative:** Failing on the very first `0` return. Rejected because `SilenceWriter`'s existing contract (`SilenceWriterTest.aNegativeWriteFailsOnceAfterZeroAndFullWrites`) explicitly tolerates a transient single `0` return documented as possible by Android's blocking `AudioTrack.write`.

## 3b. MANDATORY for placement-affecting plans — ownership justification

- Waiting heartbeat lives on `TakeRoute` because `TakeRoute` already owns the Bluetooth `LiveGate` deadline, `RouteScheduler`, `announceLive`, and `stopWatching`; the alternative was a parallel timer on `AudioCaptureService`, which would split BT wait lifecycle across two owners and bloat `AudioCaptureService` (violating `AudioServiceShapeTest`).
- `CommunicationDeviceAccess` (proposed) and `resetWith` (proposed) live in `TakeRoute.kt` (reusing `InputDeviceResolver.communicationSinkFor` without duplicating sink-matching logic or widening edits into `InputDeviceResolver.kt`); the alternative was duplicating a separate matcher or adding a test-only bypass.
- Consecutive-zero bound lives on `SilenceWriter` because `SilenceWriter` already owns the warm-hold write loop and `RUNNING`/`STOPPED`/`FAILED` latch.

## 4. MANDATORY — contract deltas

- `TakeRoute.armDeadline`: gains required parameter `onWaitingTick: () -> Unit` (proposed); invokes it on `AudioRouteThread` while the Bluetooth take is still waiting (`stillWaiting() == true` and not closed/stopped), immediately once and then every `WAITING_TICK_MS` (proposed) (`1_000L`), stopping automatically on `announceLive`, `FORCE`, `stopWatching`/`close`, or `!stillWaiting()`.
- `TakeRoute.reset`: semantically requires selecting the live `AudioDeviceInfo` currently offered in `audioManager.availableCommunicationDevices` matching `(type, name)` (preferring exact `id` when still present), never passing a stale snapshot handle to `setCommunicationDevice`.
- `SilenceWriter.run`: semantically treats `MAX_CONSECUTIVE_ZEROS` (proposed) (`5`) consecutive `0` returns as a non-progressing/stalled track failure identical to a negative write (`fail()` once and exit); any positive return resets the counter.

## 5. MANDATORY — end-to-end state and lifecycle audit

Enumerating async edge-case classes across all three changes:

- **Interrupted / cancelled while `WAITING`:** `endTakeLocked` clears `isRecording.set(false)` -> `stillWaiting()` becomes `false` immediately, so any queued `waitingTick` (proposed) exits without ticking or rescheduling; `releaseSession` calls `stopWatching()` under `sessionLock`, removing any pending runnable.
- **Deleted / earbuds removed while `WAITING`:** `watchSink` sets `sinkGone = true` (admitting phone audio on next read); if `AudioRecord.read` stays blocked until 3.5 s, `resetWith` (proposed) finds no matching sink and returns `false` without calling `clear()` or `select()`, and the wait ends at the earlier of `FORCE` (admissible -> `FORCED`) and `LIVE_WAIT_BOUND_MS` (8.0 s -> `LIVE_WAIT_DEADLINE`).
- **Mutated / Samsung headset ID re-enumerated while `WAITING`:** `resetWith` (proposed) misses exact `id`, falls back via `InputDeviceResolver.communicationSinkFor` to `(isSink, type, name)`, clears once, and passes the live handle to `select(current)`.
- **Long setup (> 1.0 s before `armDeadline`):** `CaptureSessionController.LIVE_WAIT_BOUND_MS` (8.0 s) started at `start()`; waiting heartbeats keep `TAKE_SILENT_BOUND_MS` alive through the 1st reset (e.g., at 5.5 s after 2.0 s setup), and if no admitted audio arrives after reset, `LIVE_WAIT_BOUND_MS` cleanly terminates the take as `LIVE_WAIT_DEADLINE` at 8.0 s (earlier than the 9.0 s second route deadline) and stops capture (`stillWaiting()` -> `false`, cancelling `waitingTick` (proposed)).
- **Concurrent `AudioRouteThread` vs `AudioCaptureThread`:**
  - `waitingTick` (proposed) vs `stopWatching()`/`close()`: serialized by `locked` (`sessionLock`) + `waitingTick !== this` identity check; zero post-close reschedules possible.
  - `waitingTick` (proposed) vs `announceLive`: same single-threaded `AudioRouteThread` looper; strictly sequential.
  - `waitingTick` (proposed) `offerTick` vs `captureLoop` `offerTick`: `TakeEventPublisher.offerTick` uses lock-free `tickState.compareAndSet(TICK_IDLE, TICK_WRITING)`; overlapping callers cannot tear or corrupt a heartbeat.
  - `SilenceWriter.stop()` vs 5th consecutive `0` write: `state.compareAndSet(RUNNING, STOPPED)` vs `state.compareAndSet(RUNNING, FAILED)` guarantees at most one winner; a stop that wins suppresses `onFailed()`.
- **Absent / null sink or empty device list:** `TakeRoute.reset` returns `false` without calling `clearCommunicationDevice` or `setCommunicationDevice`. Non-Bluetooth takes never call `armDeadline` and schedule zero waiting ticks.
- **Stale / post-`FORCE` or post-`READY` tick:** `FORCE` calls `stopWaitingTick` (proposed) synchronously before forcing/refusing; `announceLive` calls `stopWaitingTick` (proposed); even before `announceLive` runs, `stillWaiting()` checks `gate.state == LiveGate.State.WAITING` so a tick firing after `gate.offer` opens returns without ticking or rescheduling. If a pre-live `Tick(0L)` arrives on main after `onLive`, `DictationSessionCoordinator.onTakeTick(0L)` is a no-op on `lastElapsedSecond == 0` and only re-arms liveness.
- **Process death (`:audio` killed or frozen):** If `:audio` dies, `ServiceConnection.onServiceDisconnected` fires; if `:audio` freezes or `AudioRouteThread`/`sessionLock` deadlocks, `waitingTick` (proposed) cannot execute and `TAKE_SILENT_BOUND_MS` (3.0 s) still terminates the take as `AUDIO_PROCESS_UNRESPONSIVE`.

## 6. MANDATORY — downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| `TakeRoute.armDeadline` (`onWaitingTick` (proposed)) | `AudioCaptureService.startRecording` | Calls `armDeadline` without tick callback | Passes `{ takeEvents.offerTick(takeId, 0L) }` | Yes (1 line) | `LiveGateWiringTest`, `AudioServiceShapeTest` |
| `TakeRoute` waiting ticks -> `TakeEventPublisher.offerTick` | `CaptureSessionController.takeListener.onTick` | Re-arms `TAKE_SILENT_BOUND_MS` on any `onTick` for current `takeId` | Unchanged; receives waiting ticks `< 3_000 ms` apart while `WAITING` | No | `TakeRouteTest` (proposed) |
| `TakeRoute` waiting ticks -> `DictationSessionCoordinator.onTakeTick` | `DictationSessionCoordinator` | Ignores ticks while `state != RECORDING` | Unchanged | No | Existing `DictationSessionCoordinatorTest` |
| `TakeRoute.reset` fresh device | `AudioManager.setCommunicationDevice` | Received stale `sink` snapshot | Receives fresh `current` from `availableCommunicationDevices` | Yes (`TakeRoute.kt`) | `TakeRouteTest` (proposed), `LiveGateWiringTest` |
| `SilenceWriter.run` zero cap | `WarmHoldOwner` (`onPlaybackFailed`) | Never notified on sustained `0` writes; spins CPU up to 30 s | Notified once after 5 consecutive `0` writes; ends hold as `END_TRACK_FAILED` | Yes (`SilenceWriter.kt`) | `SilenceWriterTest` |
| `TakeRoute.armDeadline` test callers | `AudioLimbCloseTest` | Passes 4 args, expects 1 posted/removed callback | Passes `onWaitingTick`, expects both deadline and waiting tick armed & removed once | Yes (`AudioLimbCloseTest.kt`) | `AudioLimbCloseTest` |

## 7. MANDATORY — failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| BT SCO blocks `AudioRecord.read` > 3.0 s, recovers on 3.5 s reset before 8.0 s startup cap | BT HAL / SCO bring-up | `CaptureSessionController` -> `DictationSessionCoordinator` | Lips stay spinning until earbuds connect, then dictation starts normally (no premature "The microphone stopped answering. Try again.") | Normal take history on completion | Automatic 1x reset at 3.5 s |
| BT setup + post-reset wait reaches 8.0 s `LIVE_WAIT_BOUND_MS` before 2nd route deadline with no admitted audio | BT HAL / slow setup | `CaptureSessionController.liveDeadline` fires at 8.0 s | Existing `LIVE_WAIT_DEADLINE` failure copy; capture stopped cleanly | Existing failed-start handling | User taps to retry |
| BT SCO stays dead past 2nd route deadline (when < 8.0 s) and `admissible() == false` (phone would record) | BT HAL | `TakeRoute.armDeadline` -> `onRefused` | Existing "Earbuds could not be used." copy | Existing failed-start handling | User taps to retry |
| BT `AudioRecord.read` permanently wedged past `FORCE` (`admissible() == true`) | BT HAL | `TakeRoute` stops ticking at `FORCE`; `CaptureSessionController.liveDeadline` fires at 8.0 s | Existing live-wait timeout failure copy | Existing failed-start handling | User taps to retry |
| `:audio` process frozen or `AudioRouteThread`/`sessionLock` wedged | `:audio` | `CaptureSessionController.silenceBound` fires at 3.0 s | Existing "The microphone stopped answering. Try again." | Existing failure handling | User taps to retry |
| `AudioManager.setCommunicationDevice(current)` throws or returns `false` | Android `AudioService` (external) | `TakeRoute.reset` | Logged (`communication device reset threw: ...`); `resetDone = false`; second 3.5 s deadline still runs | Existing `EarbudFacts` telemetry | Falls through to 2nd deadline |
| `AudioTrack.write` returns `0` five times in a row during warm hold | AudioFlinger / HAL | `SilenceWriter` -> `WarmHoldOwner.onPlaybackFailed` | Nothing visible (warm hold ends silently as `END_TRACK_FAILED`, releases BT route, stops idle `:audio` service) | None | Next take opens link normally |

## 8. MANDATORY — caller-visible signals audit

- `ITakeListener.onTick(takeId, 0L)`: during `STARTING`, its presence re-arms `CaptureSessionController.silenceBound`; its absence for 3,000 ms signals an unresponsive `:audio` process. Stopped strictly when leaving `WAITING` so post-`WAITING` silence remains a truthful signal.
- `TakeRoute.earbudFacts().resetDone`: `true` only when `setCommunicationDevice(current)` returns `true` on the live matched device; `false` when the sink left `availableCommunicationDevices`, declined, or threw.
- `SilenceWriter` `onFailed`: fires at most once per `SilenceWriter` instance on negative write, thrown exception, or `MAX_CONSECUTIVE_ZEROS` (proposed) (`5`) consecutive zero returns; never fires after `stop()` wins.

## 9. MANDATORY — fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| `TakeRoute.reset` sink lookup | `resetWith` (proposed) over `offeredSinks()` + `InputDeviceResolver.communicationSinkFor` | Live `AudioManager` communication device list | Platform requires a currently offered `AudioDeviceInfo` handle; Samsung re-enumerates `id` across reads | Exact `(isSink, id, type, name)` match, else `InputDeviceResolver.communicationSinkFor` `(isSink, type, name)` match | Return `false` without clearing/setting communication device | `TakeRoute.armDeadline` (`resetDone`) |
| `SilenceWriter.run` zero loop | `consecutiveZeros >= MAX_CONSECUTIVE_ZEROS` (proposed) | Return value of `AudioTrack.write` | Blocking stream write returning `0` five consecutive times proves no audio consumption progress | `written > 0` resets counter; `written == 0` increments | `fail(); return` once | `WarmHoldOwner` (`END_TRACK_FAILED`) |

## 10. File-by-file changes

Production files:
- `app/src/main/java/com/envi/wispr/audio/TakeRoute.kt`: add `WAITING_TICK_MS` (proposed), `waitingTick` (proposed), `stopWaitingTick` (proposed), `onWaitingTick` (proposed) parameter on `armDeadline`, cancellation in `announceLive`/`FORCE`/`stopWatching`, `CommunicationDeviceAccess` (proposed), and `resetWith` (proposed) reusing `InputDeviceResolver.communicationSinkFor` so `reset` passes the live matched `AudioDeviceInfo` handle.
- `app/src/main/java/com/envi/wispr/audio/AudioCaptureService.kt`: pass `onWaitingTick = { takeEvents.offerTick(takeId, 0L) }` into `takeRoute.armDeadline(...)` (1-line wiring; strictly unavoidable because `TakeRoute` has no reference to `takeEvents` or `takeId`).
- `app/src/main/java/com/envi/wispr/audio/SilenceWriter.kt`: add `MAX_CONSECUTIVE_ZEROS` (proposed) (`5`) and consecutive-zero exit in `run()`.

Test files:
- `app/src/test/java/com/envi/wispr/audio/TakeRouteTest.kt` (proposed, new): deterministic shared-virtual-clock Product Outcome tests covering F-05 (including 2 s setup hitting `LIVE_WAIT_DEADLINE` at 8.0 s) and F-07 (driving `armDeadline` -> `resetWith` (proposed) with distinct typed old/current handles).
- `app/src/test/java/com/envi/wispr/audio/SilenceWriterTest.kt`: add Product Outcome tests for F-08 (5 consecutive zeros fail once and exit; transient 4 zeros + positive write resets counter and keeps running; `stop()` winning during zero streak suppresses `onFailed`).
- `app/src/test/java/com/envi/wispr/audio/AudioLimbCloseTest.kt`: pass `onWaitingTick` (proposed) to `armDeadline` and assert both `deadline` and `waitingTick` (proposed) are armed and removed once on double `close()`.
- `app/src/test/java/com/envi/wispr/audio/LiveGateWiringTest.kt`: update `reset` wiring assertion to pin `resetWith` (proposed), `InputDeviceResolver.communicationSinkFor`, `availableCommunicationDevices`, and `setCommunicationDevice(device)` (not stale `sink`), and pin `AudioCaptureService`'s `onWaitingTick = { takeEvents.offerTick(takeId, 0L) }` wiring.

## 11. Testing

1. **Class of every new test:**
   - `TakeRouteTest` (proposed): **Product Outcome** — when these fail, the user sees a recoverable Bluetooth dictation abort at 3.0 s before the 3.5 s reset, sees a re-enumerated Samsung headset fail its reset with `IllegalArgumentException`, or suffers idle background timers / masked stop hangs after leaving `WAITING`.
   - New rows in `SilenceWriterTest`: **Product Outcome** — when these fail, a stopped warm-hold track pins a CPU core at 100% for up to 30 s, or a transient single zero prematurely tears down a healthy warm hold.
   - Updates in `AudioLimbCloseTest` (**Harness Contract**) and `LiveGateWiringTest` (**Drift Guard**): pin double-close idempotency and production wiring.
2. **What revert would turn each red?**
   - Removing `waitingTick` (proposed) scheduling in `TakeRoute.armDeadline` turns the 3,600 ms blocked-read virtual-clock test red at `t = 3,000 ms`.
   - Removing `stopWaitingTick` (proposed) from `announceLive`, `FORCE`, or `stopWatching()` turns the post-live / post-force / post-close zero-tick assertions red when advancing the virtual clock.
   - Passing the stale handle instead of `current` to `access.select` turns the stale-handle rejection test red (`IllegalArgumentException` from the fake `CommunicationDeviceAccess` (proposed)).
   - Removing the `InputDeviceResolver.communicationSinkFor` fallback from `resetWith` (proposed) turns the Samsung re-enumeration test red.
   - Reverting the consecutive-zero cap in `SilenceWriter.run` causes the repeated-zero test to trip the finite script guard (`AssertionError("the loop wrote past its script")`).
3. **What is deliberately NOT tested, and why?**
   - On-demand hardware injection of a >3.0 s blocked SCO `AudioRecord.read`, within-take Samsung `AudioDeviceInfo` port ID re-enumeration, and non-blocking repeated `AudioTrack.write == 0` cannot be staged deterministically on an Android emulator or physical phone; those fault paths are proven by deterministic JVM unit tests and marked `NOT VERIFIED` on hardware if not organically observed during the pre-merge S26 Play internal pass.

### 11.1 Hardware UAT spec

- **Subsystem:** heart path (`:audio` capture)
- **Recipe:**
  1. **Rung 1 (Emulator, `@uat-verifier`):** Run general live microphone dictation & insertion UAT on `EnviousWispr_Android_17` via `wispr_eyes.py` (`dictate_emulator`), verifying audio capture -> `:asr` -> insertion succeeds cleanly with zero regressions or leftover capture timers.
  2. **Rung 2 -> Rung 3 (Pre-merge S26 Play internal-testing candidate, required before merge per `delivery.md`):** Enable **Keep earbuds ready** for the paired S26 takes and restore its prior setting afterward. Run a cold Bluetooth earbud take and an immediate second take into the same real third-party editor (e.g., Chrome / WhatsApp / Messages). Confirm the first take opened without adopting a warm hold, the hold started after it ended (`route hold start=`), and the second take adopted that hold (`route adopt=`). Verify the headset was the active recording input during speech in both takes using the observed route during capture (`route live=` / History device label, never `route start=` alone, which can show the phone before a cold BT take goes live). Record the pass only when both distinct phrases also appear once in the same editor, and record any observed reset or warm-hold failure. Mark the delayed SCO (>3.0 s blocked read), within-take port ID re-enumeration, and repeated-zero hardware fault cases `NOT VERIFIED` if they cannot be staged. Require the founder's phone pass before merge.
- **Expected observation:** Both dictated phrases appear once in the real third-party editor; take 1 opens cold without adopting a hold and starts a warm hold (`route hold start=`); take 2 adopts the hold (`route adopt=`); observed capture route (`route live=`) confirms the Bluetooth headset was active during speech in both takes, with no `AUDIO_PROCESS_UNRESPONSIVE` or warm-hold errors.
- **Phone state to restore afterwards:** Emulator state restored by `@uat-verifier` on `WISPR_SERIAL`; S26 tested through Play internal-testing without wiping user data (`delivery.md`), restoring the prior **Keep earbuds ready** setting afterward.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `TakeRouteTest.blockedBluetoothReadSurvivesPastSilenceBoundToResetAndGoLive` (proposed) | Product Outcome | Shared virtual clock driving `TakeRoute` + `TakeEventPublisher` + 3 s silence bound + 8 s startup cap proves a blocked read survives past 3,000 ms, resets at 3,500 ms, recovers live after reset, and stops ticking on `announceLive` | Remove `waitingTick` (proposed) scheduling or `announceLive` cancellation |
| `TakeRouteTest.slowSetupRecoveryEndsAtLiveWaitDeadlineAtEightSecondsWithoutPrematureSilenceAbort` (proposed) | Product Outcome | Shared virtual clock with 2,000 ms setup and no admitted audio proves heartbeats prevent a 3,000 ms silence abort, reset runs at 5,500 ms, and the 8,000 ms `LIVE_WAIT_BOUND_MS` cap terminates cleanly as `LIVE_WAIT_DEADLINE` before the 9,000 ms 2nd route deadline | Remove `waitingTick` (proposed) or fail to stop ticking once capture stops at 8,000 ms |
| `TakeRouteTest.waitingTicksContinueAcrossResetAndStopOnForceOrRefusal` (proposed) | Product Outcome | Ticks span 1st reset through 2nd 3,500 ms deadline (when < 8,000 ms) and cancel immediately on `FORCE` and `onRefused` | Cancel ticks at `RESET` or omit `stopWaitingTick` (proposed) at `FORCE` |
| `TakeRouteTest.waitingTickStopsImmediatelyWhenTakeStopsRecordingOrCloses` (proposed) | Product Outcome | `!stillWaiting()` and `stopWatching()`/`close()` emit zero further ticks so wedged stop/cancel still trips `TAKE_SILENT_BOUND_MS` | Remove `stillWaiting()` or `waitingTick !== this` guard |
| `TakeRouteTest.resetClearsBeforeSelectingFreshCurrentHandleAcrossReenumeration` (proposed) | Product Outcome | Drives production `armDeadline` -> `resetWith` (proposed) via `CommunicationDeviceAccess` (proposed): asserts `clear()` precedes `select(current)`, `select` receives exact current handle (rejecting stale handle), handles Samsung ID re-enumeration, prefers exact `id` when present, skips non-sinks/wrong type/name, makes zero clear/set calls when absent, and catches throws cleanly | Pass stale handle, invert clear/select order, drop `InputDeviceResolver.communicationSinkFor`, or call clear when absent |
| `SilenceWriterTest.repeatedZeroWritesFailOnceInsteadOfSpinning` (proposed) | Product Outcome | 5 consecutive `0` returns terminate loop and invoke `onFailed` once | Remove `MAX_CONSECUTIVE_ZEROS` (proposed) check |
| `SilenceWriterTest.positiveWriteResetsConsecutiveZeroCount` (proposed) | Product Outcome | Transient runs of 4 zeros separated by positive writes keep hold running | Fail on first zero or forget to reset `consecutiveZeros` (proposed) |
| `SilenceWriterTest.stopWinningDuringZeroStreakSuppressesFailure` (proposed) | Product Outcome | `stop()` racing the 5th zero return exits with `0` failures | Call `onFailed` outside `RUNNING -> FAILED` CAS |
| `AudioLimbCloseTest.closingTheRouteTwiceRemovesEachWatchAndReleasesTheHoldOnce` | Harness Contract | Double `close()` removes both deadline and waiting tick exactly once | Double-remove or omit `waitingTick` (proposed) removal |
| `LiveGateWiringTest.theDeadlineIsAClockOnTheRouteThreadAndResetsOnlyWhileTheSinkIsOffered` | Drift Guard | `AudioCaptureService` wires `onWaitingTick` (proposed) to `takeEvents.offerTick(takeId, 0L)` and `TakeRoute.reset` delegates to `resetWith` (proposed) with `availableCommunicationDevices` and `setCommunicationDevice(device)` | Drop wiring or revert to `setCommunicationDevice(sink)` |

## 12. Blast radius & rollback

- **Modules touched:** `:app` (`app/src/main/java/com/envi/wispr/audio/{TakeRoute,AudioCaptureService,SilenceWriter}.kt` and `app/src/test/java/com/envi/wispr/audio/**`) plus this plan doc.
- **Modules deliberately NOT touched:** `:llama-android`, `:mnn-android`, `:accelerator-benchmark`, `ui/`, `paste/`, `asr/`, `polish/`, `models/`, `providers/`, `history/`, `cleanup/`, `vocabulary/`, AIDL, Room schemas, AndroidManifest.
- **Rollback:** `git revert <commit>` restores all three files cleanly with zero persisted-state or schema migration impact.

## 13. Ship criteria specific to THIS change

**Target:** Pass if waiting heartbeats keep a blocked Bluetooth take alive past 3,000 ms through the 3,500 ms reset within the existing 8,000 ms `LIVE_WAIT_BOUND_MS` startup cap, `TakeRoute.reset` clears before selecting the exact current matched handle, 0 waiting ticks fire after live/force/close, `SilenceWriter` fails cleanly on 5 consecutive zero writes, and unit tests report 0 failures, 0 errors, and 0 skips | Verify: `scripts/measure-tests.sh`

- [ ] Deterministic shared-virtual-clock JVM tests prove F-05 (including 2 s setup hitting `LIVE_WAIT_DEADLINE` at 8.0 s), F-07, and F-08 end-to-end with zero `Thread.sleep` waits.
- [ ] `scripts/measure-tests.sh`, `scripts/check-visibility.py`, and `scripts/check-cited-symbols.py --base origin/main` all pass cleanly.
- [ ] Codex code review clears with `VERDICT: CLEAN` and `@uat-verifier` confirms Phase 3 + emulator capture UAT.
- [ ] Before merge (`delivery.md`): founder's phone pass on the Play internal-testing candidate on S26 with **Keep earbuds ready** enabled (restored afterward) covering a cold Bluetooth take (no hold adopted, warm hold started at end) and an immediate second take (adopting the hold) into the same real third-party editor, confirming observed capture route was the headset during speech in both takes and both distinct phrases appeared once, with unstageable fault-injection cases recorded `NOT VERIFIED`.

## 13b. Known limits

- The 8.0 s end-to-end startup cap (`CaptureSessionController.LIVE_WAIT_BOUND_MS`) starts before recorder setup; when setup consumes more than 1.0 s, the post-reset wait ends at `LIVE_WAIT_BOUND_MS` (8.0 s -> `LIVE_WAIT_DEADLINE`) rather than a full second 3.5 s route window.
- Deterministic fault injection of a >3.0 s blocked SCO `AudioRecord.read`, within-take Samsung `AudioDeviceInfo` ID re-enumeration, and repeated-zero `AudioTrack.write` cannot be staged on demand on emulator or phone; those paths are proven by JVM unit tests and recorded `NOT VERIFIED` on hardware unless organically observed during the pre-merge S26 Play internal pass.

## 14. Open questions

none.

## 15. Related

- Heart Path Audit report: `heart-audit.md` (sections F-05, F-07, F-08)
- Prior Bluetooth live gate and warm hold knowledge: `.claude/knowledge/bluetooth-capture-android.md`
- Prior issues: `#26`, `#115`, `#188`, `#241`, `#257`, `#280`, `#327`, `#656`
