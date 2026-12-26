# Speech Process Retirement, Engine Recovery, and Single-Pass VAD (2026-12-26)

No GitHub issue (`speech-recovery-audit.md` verified findings P1-1, P1-4, P2-5). Tier: MEDIUM. Status: APPROVED (founder autopilot 2026-12-26). Codex: PROCEED-AS-PLANNED, round 3.

Evidence and Codex review artifacts (outside the repository): `/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/12/20261226-123823-android-5h-swarm-sprint-ac86/fix-asr-resilience`. Code read at `origin/main` commit `1d96cc53e0b0df38706b6092a51731f0221cdfbd`.

Consolidation: Speech engine availability probing and refusal recording (`canRun`, `openEngine`, `LoadedRecognizer.serve`) consolidate into one worker-confined `SpeechEngineOpener` so transient `OPEN_FAILED` and pre-download `NOT_INSTALLED` states share one source of truth without permanent blacklisting; VAD asset verification and reading (`modelIsExactlyOurs` (removed) and `assets.open` `readBytes`) consolidate into one single-pass `readVerifiedModelBytes` inside `SileroVadSession` without extra service-layer caching classes; and `RecognizerOwner.close` defers `AsrBounds.RETIREMENT_GRACE_MS` to post-release pending registrations while `AsrRequest.cancel` uses `AsrBounds.CANCEL_GRACE_MS`.

## Preface — Lane + Hardware UAT declaration

**Lane:** Code
mixed_pr: true

Code (`app/**`): `tests`, `visibility`, `codex-review`, `hardware-uat`. Docs/dev-tooling (`docs/feature-requests/plan-2026-12-26-asr-retirement-and-vad.md`): `cited-symbols`.

**PAR rows closed:** none (hardening fixes for verified audit findings P1-1, P1-4, and P2-5).

**Hardware UAT:** Y

On `EnviousWispr_Android_17`, when subscribed through `AsrProbeEvents` before Setup warm-up, observing `model_opening`, leaving Setup while cold loading is in progress, and immediately dictating into an editor shows `owner_retired` for the old generation before `model_opening` for a replacement generation on the same `:asr` PID with exact text inserted (or is explicitly recorded as `NOT STAGED` if the overlap cannot be staged); back-to-back spoken dictation lands cleanly, `:asr` engine selection/fallback works cleanly, and `SilenceDetectorDeviceTest` plus `SpeechCallbackDeviceTest` pass against the real `:vad` and `:asr` processes.

## Preface — User Rubric

1. **Who is this user in this moment?** Diana Foster (senior PM) leaving Setup early or cancelling a mistaken take in Slack/Messages to start the next dictation immediately; Marcus Weber (writer) switching between `Parakeet` and `Cohere Small` in Transcription settings during a keep-alive session; and Frank Chen (arthritis, relies on auto-stop) starting back-to-back short messages.
2. **Why would they want this?** "When I cancel or leave setup and immediately tap the mic again, it shouldn't stall reloading the whole speech model; if an optional speech engine glitched once, it shouldn't stay stuck on the wrong engine until I force-stop the app; and auto-stop shouldn't drop out when I start taking notes back to back."
3. **How would they invoke it?** Involuntary resilience behind normal triggers: the floating lips bubble, side button (`VoiceInputActivity`), Quick Settings tile, notification, or Onboarding Practice (`EngineWarmUp`).
4. **What app are they in?** Messages, WhatsApp, Gmail, Slack, Chrome, Samsung Notes, and Onboarding / Transcription settings.
5. **What is their natural input?** Cancelling mid-sentence ("Actually wait let me check Tuesday...") and re-dictating immediately; switching `SpeechEngine` from Parakeet Ultra to Cohere Small and speaking Japanese or English; starting consecutive takes with auto-stop enabled.
6. **What does success feel like?** Dictation stays instant and invisible: leaving onboarding or cancelling does not kill `:asr` mid-load or mid-release, a transiently unavailable or failed `SpeechEngine` runs on the next take once healthy, and `:vad` reads and verifies its model once instead of twice under its 2,000 ms deadline.
7. **What does wrong-not-broken look like?** `:asr` survives at the cost of hanging forever on a genuinely wedged ONNX call, or auto-stop fails silently after a bad asset read.
8. **What would a power user hack around this to get?** Force-stopping the app to reset `:asr`'s stuck engine blacklist, turning off `SpeechModelKeepAlive` ("Unload model after: Immediately"), or disabling auto-stop on silence.
9. **What level of control would they want?** Zero new settings or toggles; keep the existing "Unload model after", Speech engine choice, and Auto-stop on silence controls working predictably.

### Cross-persona check

Priya Ramachandran, Diana Foster, and Aaron Wu benefit from uninterrupted `:asr` lifecycle across rapid cancels and back-to-back takes. Marcus Weber gets reliable `SpeechEngine` recovery across `Parakeet` and `Cohere Small` switches without restarting the app. Dr. Elena Vasquez retains 100% on-device execution and strict pinned SHA-256 verification of `silero_vad.onnx` and speech models. Meera Patel and Frank Chen see faster `:vad` startup and fewer 4-7 s cold `:asr` reloads. No persona conflicts; no UI surface or settings behavior changes.

---

## 0. TL;DR

Fix three verified audit defects inside `asr/**` and `vad/**`:
1. **P1-1 (`asr/`):** Stop arming `AsrBounds.RETIREMENT_GRACE_MS` (`1_000L`) at the top of `RecognizerOwner.close` ahead of queued `attempt` loads (`LOAD_BOUND_MS = 60_000L`), active request cancellation, and `release` (`RELEASE_BOUND_MS = 10_000L`); defer `"speech owner close"` to `release` only when unretired registrations remain after `free(current)` completes, move `loader.fits(current)` inside `watchdog.guard(loader.boundMs, ...)` after `mayOpen()`, and give active cooperative cancellation in `AsrRequest.cancel` a provisional `AsrBounds.CANCEL_GRACE_MS` (`5_000L`, matching `DECODE_GRACE_MS`).
2. **P1-4 (`asr/`):** Remove permanent `AsrService.unusable` (removed) blacklisting across takes so pre-download `NOT_INSTALLED` probes and transient `OPEN_FAILED` opens do not lock out a `SpeechEngine` for the lifetime of a kept-alive `:asr` process, while keeping the open fallback when `loaded.engine == chosen || !canRun(chosen)` and reporting exact `SpeechRunFacts.Fallback`.
3. **P2-5 (`vad/`):** Consolidate `SileroVadSession` asset verification and loading into a single read-and-SHA256 pass (`readVerifiedModelBytes`) with no double `AssetManager.open`, keeping `SileroVadSession` as the sole model owner and one session per take.

## 1. Problem

Verified in `speech-recovery-audit.md` against `origin/main` (`1d96cc53`) (line numbers updated where files moved in this branch):
1. **P1-1:** Previously, `RecognizerOwner.close` (`app/src/main/java/com/envi/wispr/asr/RecognizerOwner.kt:139`) immediately armed `AsrBounds.RETIREMENT_GRACE_MS` (`1_000L` ms) while queuing `generation.seal { release(close) }` behind any in-flight `TdtModel.open` / `CohereModel.open` cold load (`LOAD_BOUND_MS = 60_000L`) and wrapping `releaseBoundMs` (`RELEASE_BOUND_MS = 10_000L`). Any cold load or model teardown taking `> 1_000 ms` across `onDestroy()` triggered `AsrWatchdog` `Process.killProcess`, killing `:asr` (and any replacement `AsrService` generation queued on `processResources.lane`). Likewise, `AsrRequest.cancel` (`app/src/main/java/com/envi/wispr/asr/AsrRequest.kt:97`) armed `1_000L` ms for `"cancelled transcription retirement"`, leaving zero margin beyond 1 s when single native operators exceed 1 s on slower supported phones.
2. **P1-4:** Previously, `AsrService.unusable` (removed) permanently cached `OPEN_FAILED` and `NOT_INSTALLED` for the `:asr` process lifetime. When `SpeechModelKeepAlive` keeps `:asr` alive (5m / 30m / Never), `canRun` short-circuited on `engine in unusable` forever, silently routing all future takes to the fallback engine across Settings switches. Additionally, `RecognizerOwner.attempt` (`RecognizerOwner.kt:88`) evaluated `loader.fits(current)` (`ModelStorage.usable`) before `mayOpen()` and outside `watchdog.guard(loader.boundMs, ...)`.
3. **P2-5:** Previously, `SileroVadSession.open` (`app/src/main/java/com/envi/wispr/vad/SileroVadSession.kt:109`) opened and read all `643,854` bytes of `silero_vad.onnx` in `modelIsExactlyOurs` (removed), then opened and read all `643,854` bytes a second time via `readBytes()` inside `:vad`'s `2,000 ms` `CALL_DEADLINE_MS` (`SilenceVadService.kt:211`).

## 2. Goals & non-goals

### 2.1 Goals
- G1: `RecognizerOwner.close` never arms a 1,000 ms watchdog timer ahead of in-flight `attempt(loader)` (`LOAD_BOUND_MS`), active `AsrRequest` cancellation (`CANCEL_GRACE_MS`), or `free(current)` (`RELEASE_BOUND_MS`); it preserves the 1,000 ms post-release tail bound when unretired `Preparing` requests still remain after `free(current)`.
- G2: `RecognizerOwner.attempt` runs `loader.fits(current)` inside `watchdog.guard(loader.boundMs, "the model load")` after `life == Life.Open && mayOpen()`, so cancelled requests never trigger model-storage hashing and all verification/load work is deadline-bounded.
- G3: `AsrRequest.cancel` bounds active cooperative native retirement with provisional `AsrBounds.CANCEL_GRACE_MS` (`5_000L` ms) without extending the request's original `task` deadline.
- G4: `AsrService` never blacklists `SpeechEngine` permanently on transient `OPEN_FAILED` or pre-download `NOT_INSTALLED`; subsequent explicit requests for a non-loaded `chosen` engine re-probe `ModelStorage.usable` and retry opening it, keeping the loaded fallback whenever `loaded.engine == chosen || !canRun(chosen)` and reporting exact `SpeechRunFacts.Fallback`.
- G5: `SileroVadSession` opens, reads, and SHA-256 verifies `silero_vad.onnx` in one pass (`readVerifiedModelBytes`), keeping `SileroVadSession` as the sole model owner and one session per take.
- G6: All edits remain strictly inside `app/src/main/java/com/envi/wispr/asr/**`, `app/src/main/java/com/envi/wispr/vad/**`, tests, and this plan doc, with zero conflict against parallel sprint PRs or `P2-2` recovery lines.

### 2.2 Non-goals
- Do NOT edit `EngineBindings.kt`, `EngineWarmUp.kt`, `PolishService.kt`, `DictationSessionCoordinator.kt`, `DictationSessionService.kt`, `RecoveryAudioPrefix.kt`, or `AsrService.kt` recovery lines (`transcribeRecovery` / `doTranscribe` owned by `P2-2`).
- Do NOT modify `ModelDeliveryStore`, `ModelSwap`, `DetectorFeed`, AIDL interfaces, or `SpeechModelKeepAlive` retention policy.
- Do NOT change `SilenceVadService.CALL_DEADLINE_MS` (`2_000L`), `SilenceStopDetector` thresholds, or `AsrBounds.LOAD_BOUND_MS` / `RELEASE_BOUND_MS` / `requestBoundMs`.
- Do NOT add cross-take `OrtSession` caching in `:vad` before measuring single-pass `start` latency on sequential unbind/rebind takes (§13b).

## 2.5 Grounding brief

### 1. Trace producer -> owner -> consumer, end to end

- **P1-1 (`RecognizerOwner` & `AsrRequest`):**
  - Bind/load/take/unbind producers: `EngineWarmUp.stop` (`EngineWarmUp.kt:100`), `PipelineBindings.releaseSpeech` (`PipelineBindings.kt:131`), `SpeechModelKeepAlive.release` (`SpeechModelKeepAlive.kt:151`), and `RecoverySpeechClient.close` call `EngineBindings.unbind` (`EngineBindings.kt:88`), causing Android to call `AsrService.onDestroy` (`AsrService.kt:623`), which invokes `owner.close { ... }`.
  - Cancel producers: `SpeechWait` / `PreparedSpeechSubmission` / `DeathRecipient` call `IAsrService.cancelTranscription` -> `AsrService.binder` -> `AsrRequest.cancel` (`AsrRequest.kt:88`), or `owner.close` calls `pending.forEach { it.cancel() }`.
  - Consumers: `RecognizerOwner.attempt` (`RecognizerOwner.kt:80`), `RecognizerOwner.use` (`RecognizerOwner.kt:118`), `RecognizerOwner.release` (`RecognizerOwner.kt:150`), `RecognizerOwner.finishCloseIfReady` (`RecognizerOwner.kt:190`), and `RecognizerLane` (`RecognizerLane.kt:32`).
  - Grep verification: `/usr/bin/grep -rnE "RETIREMENT_GRACE_MS|speech owner close|cancelled transcription retirement" app/src/` hits `AsrBounds.kt:37`, `AsrRequest.kt:97` (`CANCEL_GRACE_MS`), and `RecognizerOwner.kt:173`.
- **P1-4 (`AsrService` engine selection & facts):**
  - Request producer: `AsrService.onBind` (`AsrService.kt:613`), `transcribeFileWithEngine` (`AsrService.kt:317`), `transcribeRecoveryWithEngine` (`AsrService.kt:349`) pass `chosen` to `demand(chosen)` (`AsrService.kt:203`).
  - Probing & loading: `RecognizerOwner.attempt` evaluates `loader.fits(current)` (`RecognizerOwner.kt:88`) -> `canRun(chosen)` (`SpeechEngineOpener.kt:40`), then runs `openEngine(chosen)` (`AsrService.kt:634` -> `SpeechEngineOpener.kt:53`) -> `open` (`SpeechEngineOpener.kt:70`).
  - Consumer of fallback facts: `AsrService.transcribeFromFile` (`AsrService.kt:404`) reads `rec?.serve(chosen, ...)` / `opener.fallbackFor(chosen)` (replacing `lastRefused` (removed)), sends `EngineReporter.facts` / `deliverResult` (`AsrService.kt:81`) across `IAsrCallback.onEngineResult` / `onEngineFailure` -> `PipelineBindings.SpeechProxy` -> `SpeechRunFacts`.
  - Grep verification: `/usr/bin/grep -rn "unusable" app/src/main/java/com/envi/wispr/asr/` hits zero occurrences (`unusable` (removed)).
- **P2-5 (`SileroVadSession` & `SilenceVadService`):**
  - Producers: `DetectorFeed.start` (`DetectorFeed.kt:171`) binds `SilenceVadService` (`BIND_AUTO_CREATE`), `DetectorFeed.feederLoop` (`DetectorFeed.kt:201`) calls `ISilenceVadService.start` / `startForTake`, `processBlock`, and `finish`, then `unbindVad()` (`DetectorFeed.kt:301`), triggering `SilenceVadService.onDestroy` (`SilenceVadService.kt:119`). Production binds per take and unbinds at feeder exit (`DetectorFeed.kt:54-60, 179-183, 304-306`), so Android destroys `SilenceVadService` between ordinary sequential takes.
  - Service & model consumers: `SilenceVadService.startTake` (`SilenceVadService.kt:71`) calls `releaseLocked()` + `SileroVadSession.open(assets, pauseSeconds)` (`SileroVadSession.kt:109`) inside `guarded(STATUS_UNAVAILABLE, "start")` (`CALL_DEADLINE_MS = 2_000L`, `SilenceVadService.kt:211`).
  - Grep verification: `/usr/bin/grep -rnE "SileroVadSession|SilenceVadService" app/src/` hits only `vad/`, `audio/DetectorFeed.kt`, `SilenceDetectorDeviceTest.kt`, `SileroVadSessionTest.kt`, `SilenceVadServiceShapeTest.kt`, and `AndroidManifest.xml`.

### 2. Find the existing authority before proposing one

- `AsrBounds`, `AsrWatchdog`, `RecognizerOwner`, and `AsrRequest` own ASR timeouts and retirement; extend them cleanly rather than adding a second watchdog or timer.
- `ModelStorage.usable` owns model disk verification; `SpeechEngineOpener` encapsulates only `AsrService`'s worker-side engine resolution, `verified` handoff, and refusal reason for callback facts so it can be unit-tested on the JVM without duplicating `ModelStorage`.
- `SileroVadSession` owns ONNX VAD verification and loading; consolidate `modelIsExactlyOurs` (removed) + `readBytes` inside `SileroVadSession` rather than adding extra classes.

### 3. Read prior attempts and live direction

- `issue-357-2026-09-24-asr-watchdog.md`: introduced `AsrWatchdog`, `LOAD_BOUND_MS = 60_000L`, `RELEASE_BOUND_MS = 10_000L`, and `DECODE_GRACE_MS = 5_000L`; established that every worker task runs inside `AsrWatchdog` and `EngineDeadline` cannot leak across completions.
- `issue-43-2026-11-05-cancellable-asr-foundation.md`: added `RETIREMENT_GRACE_MS = 1_000L` for both `"speech owner close"` and `"cancelled transcription retirement"`, and `ParakeetCancellationDeviceTest` / `AsrQualificationIpc` verified healthy cancellation latency <= 1,000 ms on S26/A26, while warning that uninterruptible loads use `LOAD_BOUND_MS` and that `1_000 ms` was never a measured kernel guarantee.
- `issue-644-2026-12-16-cohere-nano-engine.md`: added `SpeechEngine`, `CohereModel`, `AsrService.demand`, and `AsrService.unusable` (removed) assuming `ModelSwap` always restarts `:asr` before a missing model becomes usable (`ModelSwap.kt:32-42, 55-66`) and overlooking transient `OPEN_FAILED` recovery. Measured full-decode timings (`~6.8 s` per Cohere 35s part / `~3.0 s` per Parakeet 15s chunk on A15), which indicate single native `encoder.run()` calls can exceed 1 s on slower devices, though actual cancel-to-retired latency on slower phones has not yet been measured separately.
- `SilenceVadService.kt`: `#374` moved Silero VAD from sherpa-onnx to `OrtSession` with pinned `EXPECTED_BYTES = 643_854L` and `EXPECTED_SHA256`, retaining the `2,000 ms` `CALL_DEADLINE_MS` aligned with `DetectorFeed.RING_BLOCKS = 8` (`2.048 s`).

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

- **Shared process lane across `AsrService` generations:** `processResources.lane` (`AsrService.kt:117`) survives `onDestroy()` while `:asr` lives; a premature close-grace kill on Generation 1 kills Generation 2's replacement bind too.
- **Uninterruptible ONNX `createSession` vs cooperative `RunOptions.setTerminate(true)`:** model open and model close cannot be cancelled cooperatively; their watchdogs are `LOAD_BOUND_MS` (`60_000L`) and `RELEASE_BOUND_MS` (`10_000L`). Only `AsrRequest`'s post-`release` registration tail is pure JVM/IPC and safely bounded by `RETIREMENT_GRACE_MS` (`1_000L`).
- **`onDestroy` vs in-flight `Preparing` Binder `register()`:** `Entry.register()` adds `AsrRequest` to `RecognizerOwner.requests` before `linkToDeath`; if `close()` runs while `register()` is in flight and `registrationComplete()` finishes *after* `release()` finishes freeing the model, `FreedAwaitingRequests` must still arm `RETIREMENT_GRACE_MS` (`1_000L`) so a wedged `linkToDeath` cannot stall Generation 2 indefinitely.
- **Watchdog around `loader.fits(current)` in `RecognizerOwner.attempt`:** `AsrService.demand` calls `ModelStorage.usable` (`ModelDeliveryStore.usableDescriptor` takes `ModelDeliveryStore`'s lock and hashes model files). Moving `loader.fits(current)` inside `watchdog.guard(loader.boundMs, "the model load")` after `life == Life.Open && mayOpen()` ensures cancelled requests skip file verification and active probes remain bounded.
- **Worker-thread confinement of `SpeechEngineOpener`:** all `fits`, `openEngine`, `noteFreed`, and `LoadedRecognizer.serve` reads/writes happen sequentially on `AsrTranscriptionThread`. Removing `unusable` (removed) must still record the *current* refusal (`NOT_INSTALLED` or `OPEN_FAILED`) for callback `SpeechRunFacts.fallback` without short-circuiting the next take.

### 5. Prove the high-risk premises

- `RecognizerOwnerTest.everyWorkerTaskRunsWholeInsideTheBound` (`RecognizerOwnerTest.kt:329`) and `activeCancellationKeepsBothBoundsUntilTheBodyAndCleanupActuallyExit` (`RecognizerOwnerTest.kt:775`) previously asserted literal `1_000L` entries on `ManualDeadlineScheduler` because `RETIREMENT_GRACE_MS = 1_000L` was armed unconditionally on `close()` and `cancel()`. Updating those assertions alongside new tests proves the fix rather than relying on the buggy constant.
- `AsrWatchdogTest.everyWorkerTaskIsBoundedByTheOwner` (`AsrWatchdogTest.kt:71-106`) inspects `RecognizerOwner.kt`, `AsrRequest.kt`, and `AsrService.kt` source strings (`owner.load(demand(`, `RecognizerOwner.Loader<LoadedRecognizer>(AsrBounds.LOAD_BOUND_MS,`, `owner.use(transcriptionBoundMs(`, `watchdog.guard(releaseBoundMs, "the recognizer release") {`). Preserved verbatim.
- `SileroVadSessionTest` verifies `ASSET_NAME`, `EXPECTED_BYTES`, `EXPECTED_SHA256`, `decodeInto`, and `CALL_DEADLINE_MS = 2_000L`. `SilenceVadService` is untouched, so `SilenceVadServiceShapeTest` stays valid untouched.

## 3. Design

### 3.1 P1-1: Separate owner-close tail grace, native cancel grace, and guarded `fits` (`AsrBounds`, `RecognizerOwner`, `AsrRequest`)

1. **`AsrBounds.kt`:**
   - Keep `RETIREMENT_GRACE_MS = 1_000L` explicitly for post-release owner-close registration cleanup (`"speech owner close"`).
   - Add provisional `const val CANCEL_GRACE_MS = 5_000L` (`CANCEL_GRACE_MS`) matching `DECODE_GRACE_MS = 5_000L` for active cooperative cancellation (`"cancelled transcription retirement"`). Still leaves >= 15 s inside `BASE_MS = 20_000L` for process recovery if a native kernel truly hangs, while giving slower phones margin beyond 1 s; physical slower-phone measurement via `AsrQualificationIpc` / `ParakeetCancellationDeviceTest` will confirm or tune this provisional constant (§13b).
2. **`AsrRequest.kt`:**
   - In `AsrRequest.cancel`, use `AsrBounds.CANCEL_GRACE_MS` for `Work.Cancelling`. The original `task` scope stays armed in parallel, so cancellation never extends the request's decode bound.
3. **`RecognizerOwner.kt`:**
   - `Life.Closing` stores `val after: () -> Unit` without arming `RETIREMENT_GRACE_MS` at `close()` entry. Pre-seal work already carries `LOAD_BOUND_MS` (`60_000L`), request `task` + `CANCEL_GRACE_MS` (`5_000L`), and `releaseBoundMs` (`RELEASE_BOUND_MS = 10_000L`).
   - In `attempt(loader, mayOpen)`: keep `if (life != Life.Open || (current == null && loadsFinished != asked)) return@enqueue`, then enter `watchdog.guard(loader.boundMs, "the model load")`, check `if (life == Life.Open && mayOpen() && (current == null || !loader.fits(current)))`, and when switching (`current != null`) recheck `life == Life.Open && mayOpen()` immediately before calling `replace(current)` (so cancelling while `fits` hashes model files never unloads the warm fallback). Keep the existing check before assigning `recognizer = loader.open()`. Thus `loader.fits(current)` (`canRun` -> `ModelStorage.usable`) only executes for live uncancelled requests inside the load watchdog, and a mid-probe cancel keeps the open fallback alive.
   - In `release(after)`: after `watchdog.guard(releaseBoundMs, "the recognizer release") { ... }` completes:
     - If `!released || watchdog.wedged`, set `life = Life.Incomplete` and do not retire.
     - Else if `requests.isEmpty()`, set `life = Life.Retired` immediately (no post-free timer needed), call `generation.completeRetirement()` and `after()`.
     - Else (`requests` still holds an unretired `Preparing` registration), arm `watchdog.begin(AsrBounds.RETIREMENT_GRACE_MS, "speech owner close")` (setting `Life.Incomplete` if null or if `begin` throws) and set `life = Life.FreedAwaitingRequests(Close(grace, after))`. When the final request retires, `finishCloseIfReady` completes `grace`, sets `Life.Retired`, calls `generation.completeRetirement()`, and invokes `after()`.

### 3.2 P1-4: Remove permanent `SpeechEngine` blacklisting (`SpeechEngineOpener`, `AsrService`)

1. Extract `internal class SpeechEngineOpener` in `app/src/main/java/com/envi/wispr/asr/SpeechEngineOpener.kt`, invoked strictly on `AsrTranscriptionThread`:
   - Holds `refused = HashMap<SpeechEngine, SpeechRunFacts.Fallback>()` (used solely for callback `SpeechRunFacts.fallback` — NEVER consulted to skip `usable()` or `open()`), `verified: Pair<SpeechEngine, ModelDescriptor>?`, and `lastFreed: SpeechEngine?`.
   - `fits(loaded: SpeechEngine, chosen: SpeechEngine)`: returns `loaded == chosen || !canRun(chosen)`. That keeps the current recognizer whenever `loaded == chosen` (zero disk I/O) OR whenever `canRun(chosen)` returns `false` (chosen missing/unusable -> keep loaded fallback without reloading); returns `false` so `attempt` switches only when `loaded != chosen` AND `canRun(chosen)` returns `true`.
   - `canRun(engine)`: clears stale `verified = null`, calls `usable(engine)` (`ModelStorage.usable`). If `null`, sets `refused[engine] = SpeechRunFacts.Fallback.NOT_INSTALLED` and returns `false`. If non-null, removes `engine` from `refused`, caches `verified = engine to descriptor`, and returns `true`.
   - `openEngine(chosen)`: consumes `lastFreed`, tries `chosen` then `SpeechEngine.entries.filter { it != chosen }`. For each engine, uses `verified` if matching (clearing `verified = null`) else calls `usable(engine)`. Catches non-cleanup `Throwable` as `OPEN_FAILED`. On first success (or when all fail), replaces `refused` with this call's `failed` map so `fallbackFor(chosen)` reports the exact refusal for this take while the next explicit request for `chosen` still probes and retries cleanly.
2. **`AsrService.kt`:**
   - Replace `unusable` (removed), `lastFreed`, `lastRefused` (removed), `verified`, `canRun`, and `openEngine` with an instance of `SpeechEngineOpener`, wiring `free` to `opener.noteFreed(loaded.engine)` and `facts` in `transcribeFromFile` to `opener.fallbackFor(chosen)`. Keep `demand(chosen)` (`{ it.engine == chosen || !opener.canRun(chosen) }`) and `owner.load(demand(...))` intact for `AsrWatchdogTest` and `AsrServiceShapeTest`.
   - **Trade-off note:** If a verified model persistently throws `OPEN_FAILED` (e.g., corrupt graph weights that pass SHA-256 or persistent OOM) and the user leaves that engine selected while `:asr` stays warm, subsequent takes retry opening it once per take before falling back rather than permanently blacklisting it.

### 3.3 P2-5: Single-pass VAD asset verify and load (`SileroVadSession`)

1. **`SileroVadSession.kt`:**
   - Keep `SileroVadSession` as the sole model owner and keep one `OrtSession` per take with `SilenceVadService`'s existing `releaseLocked()` / `guarded` lifecycle untouched.
   - Replace `modelIsExactlyOurs` (removed) + second `assets.open(ASSET_NAME).use { it.readBytes() }` with `internal fun readVerifiedModelBytes(openAsset: () -> InputStream): ByteArray?` (`openAsset`, `readVerifiedModelBytes`):
     - Opens `ASSET_NAME` **once**.
     - Streams directly into one exact-sized `ByteArray(EXPECTED_BYTES.toInt())` while updating `MessageDigest("SHA-256")`.
     - Peeks 1 extra byte when `total == expected` to fail immediately on oversized assets without allocating beyond `EXPECTED_BYTES`.
     - Verifies `total == EXPECTED_BYTES` and `hash == EXPECTED_SHA256`, returning `null` on mismatch or `Exception`.
   - Pass that single verified `ByteArray` directly to `environment.createSession(bytes, options)`.

## 3b. Ownership justification

- Owner-close retirement, cancel grace, and guarded `fits` stay on `RecognizerOwner` / `AsrRequest` / `AsrBounds` because they already own generation admission and `AsrWatchdog` scopes; widening `RETIREMENT_GRACE_MS` to 60 s globally was rejected because a stuck `Preparing` Binder registration after `free()` should still fail in 1 s.
- Engine probing lives in `SpeechEngineOpener` inside `asr/` because `AsrService` runs in `:asr` and owns the loaded `SpeechRecognizer`; probing from main `PipelineBindings` was rejected because main does not own `:asr`'s active recognizer or `EngineBindings` preload state.
- Single-pass model verification stays inside `SileroVadSession` because `SilenceVadService` unbinds per ordinary take (`DetectorFeed.kt:304-306`), making extra service-level caching premature until single-pass timing is measured (§13b).

## 4. Contract deltas

| Type | Semantic delta |
|---|---|
| `AsrBounds` | Adds provisional `CANCEL_GRACE_MS` (`5_000L`) for active cooperative native cancellation; narrows `RETIREMENT_GRACE_MS` (`1_000L`) to post-free owner-close registration cleanup. |
| `RecognizerOwner` | `close` no longer preempts queued `LOAD_BOUND_MS`, `CANCEL_GRACE_MS`, or `RELEASE_BOUND_MS` with a 1 s timer; `"speech owner close"` bounds only remaining unretired requests after `free(current)`. `attempt` runs `loader.fits(current)` inside `watchdog.guard(loader.boundMs, ...)` after `mayOpen()`. |
| `AsrRequest` | `cancel` arms `CANCEL_GRACE_MS` instead of `RETIREMENT_GRACE_MS`; original `task` bound remains unchanged. |
| `AsrService` / `SpeechEngineOpener` | Replaces permanent `unusable` (removed) blacklist with current-refusal tracking (`refused`) for callback telemetry only, so explicit requests for a non-loaded `chosen` engine re-probe `ModelStorage.usable` and retry opening on subsequent takes. |
| `SileroVadSession` | Opens, reads, and hashes `silero_vad.onnx` once (`readVerifiedModelBytes`) rather than twice per take. |

## 5. End-to-end state and lifecycle audit

| Population enumerated | Disposition / counterexample |
|---|---|
| `RecognizerOwner.close` during cold `load`, active `use`, `release`, or `Preparing` registration | Cold `load` finishes under `LOAD_BOUND_MS`; active `use` cancels under `min(task, CANCEL_GRACE_MS)` (`AsrRequest.kt`); `release` runs under `RELEASE_BOUND_MS` (`10_000L`); only post-free pending `Preparing` registrations arm `RETIREMENT_GRACE_MS` (`1_000L`). Counterexample: stuck `linkToDeath` after `free()` triggers kill at 1,000 ms (`RecognizerOwner.release`). |
| `RecognizerOwner.attempt` `loader.fits(current)` vs `mayOpen()` and `LOAD_BOUND_MS` | `loader.fits(current)` runs strictly inside `watchdog.guard(loader.boundMs, ...)` after `life == Life.Open && mayOpen()`, and `life == Life.Open && mayOpen()` is rechecked before `replace(current)`. Cancelled/revoked requests skip `ModelStorage.usable` hashing or keep the warm fallback if cancelled mid-probe. |
| Queued `AsrRequest` across `close` or `cancel` | `Queued` moves immediately to `CleaningQueued` -> `Retired` in `cancel()`, `Preparing` moves to `CancelledPreparing` and retires in `registrationComplete()`. Counterexample: `use` queued behind `load` on `close` is inert at `claim()`. |
| Replacement `AsrService` generation queued on `processResources.lane` during old `close` | Waits for generation 1 `load`/`free`/`finishCloseIfReady` and loads cleanly without `:asr` kill at 1,000 ms. |
| `SpeechEngine` states (`loaded == chosen`, `NOT_INSTALLED` -> verified, `OPEN_FAILED` -> recovered, both unavailable) | `loaded == chosen` skips `usable()` (`0 ms`); `NOT_INSTALLED` keeps fallback warm (`NOT_INSTALLED`) and re-probes on next take; transient `OPEN_FAILED` reports `OPEN_FAILED` and retries on next take; both unavailable sets refusal facts and returns `null`. |
| Asset integrity faults in `readVerifiedModelBytes` | Truncated (`< EXPECTED_BYTES`), oversized (`> EXPECTED_BYTES`), corrupt SHA-256, or `IOException` all return `null` -> `STATUS_UNAVAILABLE`, keeping recording alive with auto-stop off. |

## 6. Downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| `close()` defers `RETIREMENT_GRACE_MS`; guarded `fits` | `AsrService.onDestroy`, replacement `AsrService`, `EngineWarmUp.stop`, `PipelineBindings.releaseSpeech` | `:asr` killed at 1,000 ms during cold load/release; `fits` unbounded | Old generation completes load/release under `LOAD_BOUND_MS`/`RELEASE_BOUND_MS`; replacement loads cleanly; `fits` inside `LOAD_BOUND_MS` | Yes (`RecognizerOwner.kt`, `AsrBounds.kt`) | `RecognizerOwnerTest`, `AsrWatchdogTest`, UAT |
| `CANCEL_GRACE_MS` on active cancel | `AsrRequest.cancel` (`SpeechWait`, `DeathRecipient`) | Kills `:asr` at 1,000 ms on slow single native operator | Allows provisional 5,000 ms cooperative unwind (bounded by original `task`) | Yes (`AsrBounds.kt`, `AsrRequest.kt`) | `RecognizerOwnerTest`, `AsrWatchdogTest` |
| Non-blacklisting `SpeechEngineOpener` | `AsrService.demand`, `transcribeFromFile`, `transcribeRecovery` | `unusable` (removed) locks out engine for `:asr` lifetime | Keeps fallback when `loaded == chosen || !canRun(chosen)`; retries `open(chosen)` on subsequent takes; reports `SpeechRunFacts.Fallback` | Yes (`AsrService.kt`, `SpeechEngineOpener.kt`) | `SpeechEngineOpenerTest`, `AsrServiceShapeTest`, UAT |
| Single-pass `SileroVadSession` | `SilenceVadService`, `DetectorFeed` | Reads/hashes 644 KB twice per take under 2,000 ms | Opens, reads, and hashes once per take into one exact buffer | Yes (`SileroVadSession.kt`) | `SileroVadSessionTest`, `SilenceDetectorDeviceTest` |

## 7. Failure-mode x caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| Cold load or release exceeds `60_000L` / `10_000L` | `AsrWatchdog` | `AsrService` / `SpeechWait` | Ordinary speech reconnect or failure copy | None | Existing `SpeechWait` single reconnect |
| `Preparing` request wedged post-free | `RETIREMENT_GRACE_MS` (`1_000L`) | `RecognizerOwner.release` | `:asr` ends; next take cold-starts fresh `:asr` | None | Next take / `SpeechWait` |
| Active native `OrtSession.run` hangs on cancel | `CANCEL_GRACE_MS` (`5_000L`) or `task` | `AsrRequest.cancel` | Cancelled take stays cancelled; fresh `:asr` on next take | None | Next take |
| Transient `OPEN_FAILED` or pre-download `NOT_INSTALLED` | `SpeechEngineOpener` | `AsrService` | Current take runs fallback engine; next healthy take uses chosen engine | History names engine that ran | Automatic on next take |
| `silero_vad.onnx` tamper / OOM / `OrtException` | `SileroVadSession` / `SilenceVadService` | `DetectorFeed` | Auto-stop off; user stops take manually; next take retries model open | None | Fresh open on next take |
| `:vad` `start` / `processBlock` > `2_000 ms` | `SilenceVadService.guarded` | `DetectorFeed` | Auto-stop off for that take; pending `AppDefect.VadCallWedged` | Pending defect file | Fresh `:vad` on next take |

## 8. Caller-visible signals audit

- `AsrService.isReady`: stays `false` once `close()` or `watchdog.wedged` becomes true; unaffected by `AsrService` retry logic (`owner.isReady && !watchdog.wedged`).
- `SpeechRunFacts.fallback`: continues reporting `NOT_INSTALLED` or `OPEN_FAILED` on takes served by the fallback engine (`chosen != loaded`), and clears to `null` as soon as `chosen` opens and runs (`SpeechEngineOpener`).
- `SilenceVadService` status codes (`STATUS_READY`, `STATUS_UNAVAILABLE`, `RESULT_CONTINUE`, `RESULT_SILENCE`, `RESULT_UNAVAILABLE`): unchanged.

## 9. Fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Chosen `SpeechEngine` unavailable or fails open | Other `SpeechEngine` via `SpeechEngineOpener` | `ModelStorage.usable` in `:asr` | Verifies pinned receipt + SHA-256 on disk | `ModelDescriptor != null` and `open` succeeds | `MODEL_NOT_LOADED` typed failure | `PipelineBindings` / `Coordinator` |
| `silero_vad.onnx` fails hash or `OrtException` | `null` session / `STATUS_UNAVAILABLE` | `readVerifiedModelBytes` | Single pinned SHA-256 over exact asset stream | `total == EXPECTED_BYTES && hash == EXPECTED_SHA256` | `DetectorFeed.abandon()`, manual stop | `AudioCaptureService` / user |
| Stuck native release / load / cancel | `Process.killProcess` | `AsrWatchdog` (`EngineDeadline`) | First-wins atomic expiry handle | `!watchdog.wedged` | Process termination | `SpeechWait` reconnect |

## 10. File-by-file changes

- `app/src/main/java/com/envi/wispr/asr/AsrBounds.kt`: add provisional `CANCEL_GRACE_MS = 5_000L` and clarify `RETIREMENT_GRACE_MS` KDoc as post-release registration tail.
- `app/src/main/java/com/envi/wispr/asr/AsrRequest.kt`: arm `AsrBounds.CANCEL_GRACE_MS` in `cancel`.
- `app/src/main/java/com/envi/wispr/asr/RecognizerOwner.kt`: move `RETIREMENT_GRACE_MS` arming from `close` into `release` only when unretired requests remain after `free(current)`, and move `loader.fits(current)` inside `watchdog.guard(loader.boundMs, ...)` after `mayOpen()`.
- `app/src/main/java/com/envi/wispr/asr/SpeechEngineOpener.kt`: extract worker-confined engine verification cache, non-blacklisting fallback probing, and current refusal facts.
- `app/src/main/java/com/envi/wispr/asr/AsrService.kt`: replace `unusable` (removed), `lastFreed`, `lastRefused` (removed), `verified`, `canRun`, and `openEngine` with `SpeechEngineOpener` (zero edits to `transcribeRecovery` / `doTranscribe` `P2-2` lines).
- `app/src/main/java/com/envi/wispr/vad/SileroVadSession.kt`: consolidate `modelIsExactlyOurs` (removed) and `readBytes()` into single-pass `readVerifiedModelBytes`.
- Tests:
  - `app/src/test/java/com/envi/wispr/asr/RecognizerOwnerTest.kt`
  - `app/src/test/java/com/envi/wispr/asr/AsrWatchdogTest.kt`
  - `app/src/test/java/com/envi/wispr/asr/SpeechEngineOpenerTest.kt`
  - `app/src/test/java/com/envi/wispr/vad/SileroVadSessionTest.kt`
- Plan doc: `docs/feature-requests/plan-2026-12-26-asr-retirement-and-vad.md`.

## 11. Testing

1. **Class of every new test:**
   - **Product Outcome:** `SpeechEngineOpenerTest` (missing chosen keeps fallback with `NOT_INSTALLED` and recovers when `usable()` returns descriptor; injected `OPEN_FAILED` reports `OPEN_FAILED` on that take and uses `chosen` on the next take) and `SileroVadSessionTest` (`readVerifiedModelBytes` opens asset once, accepts shipped `silero_vad.onnx`, and rejects truncated/oversized/tampered/throwing streams).
   - **Harness Contract / Drift Guard:** `RecognizerOwnerTest` and `AsrWatchdogTest` (close during cold load / slow release not preempted by `1_000L`, post-free `Preparing` registration still bounded by `RETIREMENT_GRACE_MS = 1_000L`, `loader.fits(current)` bounded inside `LOAD_BOUND_MS` and skipped when cancelled, cancelling while `fits` runs keeps the warm fallback via rechecked `mayOpen()` before `replace`, and `CANCEL_GRACE_MS` on active cancel bounded by original `task`).
2. **What revert would turn it red?**
   - Restoring `watchdog.begin(AsrBounds.RETIREMENT_GRACE_MS, "speech owner close")` in `RecognizerOwner.close` turns the cold-load and slow-release `RecognizerOwnerTest` rows red.
   - Moving `loader.fits(current)` back outside `watchdog.guard` turns the guarded-`fits` `RecognizerOwnerTest` row red.
   - Restoring `RETIREMENT_GRACE_MS` in `AsrRequest.cancel` turns the `CANCEL_GRACE_MS` `RecognizerOwnerTest` row red.
   - Restoring `unusable` (removed) memoization in `SpeechEngineOpener` / `AsrService` turns both `NOT_INSTALLED` recovery and `OPEN_FAILED` retry rows red.
   - Restoring two `openAsset` calls in `SileroVadSession` turns the single-open `SileroVadSessionTest` row (`openCount == 1`) red.
3. **What is deliberately NOT tested, and why?**
   - Physical slower-phone cancel-to-retired timing during confirmed native `encoder.run()` across `Parakeet` and `Cohere Small` (`AsrQualificationIpc` / `ParakeetCancellationDeviceTest`) cannot run on the emulator (emulator CPU speed is unrepresentative of slower physical phones; noted in §13b).
   - Cross-take `OrtSession` caching in `:vad` is explicitly excluded (§2.2, §13b).

### 11.1 Hardware UAT spec

- **Subsystem:** heart path (`:asr` and `:vad`).
- **Recipe:** On `EnviousWispr_Android_17` via `@uat-verifier` (`wispr_eyes.py`):
  1. **Close-during-cold-load check:** Subscribe through `AsrProbeEvents` before Setup warm-up. Observe the old generation's `model_opening`, leave Setup while that load is in progress, and immediately dictate into an editor. Require `owner_retired` for the old generation before `model_opening` for a different generation on the same `:asr` PID (with `0` `"Ending the speech process: speech owner close outlived its 1000 ms bound"` kills), then verify exact text insertion in the editor (`route=COMMIT`, `outcome=VERIFIED`). If the overlap or generation turnover cannot be staged, record the run as `NOT STAGED`.
  2. **Back-to-back spoken dictation smoke & `:asr` engine check:** Run two back-to-back spoken dictations (re-binding `:vad` sequentially across both takes and measuring `Detector ready` vs `start` timing in `logcat` alongside auto-stop silence delivery) and verify `:asr` engine check (`SpeechCallbackDeviceTest`) + `SilenceDetectorDeviceTest` pass cleanly.
- **Expected observation:** Exact spoken sentences commit cleanly; `AsrProbeEvents` records old `owner_retired` before replacement `model_opening` on the same `:asr` PID (when staged); zero `AppDefect.VadCallWedged` defects; `SilenceDetectorDeviceTest` and `SpeechCallbackDeviceTest` pass.
- **Phone state to restore afterwards:** Restore any modified emulator settings via `wispr_eyes.py restore`; preserve staged models and user data.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `RecognizerOwnerTest` close-during-load, slow-release, guarded-`fits` rows | Harness Contract | `close()` does not arm `1_000L` ahead of `LOAD_BOUND_MS`/`RELEASE_BOUND_MS`; post-free `Preparing` uses `1_000L`; `fits` runs inside `LOAD_BOUND_MS` after `mayOpen()`; mid-probe cancel keeps warm fallback | Move `watchdog.begin` back to `close()`, move `fits` outside `guard`, or drop pre-`replace` recheck |
| `RecognizerOwnerTest` cancel-grace & hung-work rows | Harness Contract | Active cancel arms `CANCEL_GRACE_MS` (`5_000L`) without extending `task`; hung work still ends at `CANCEL_GRACE_MS` / `task` | Revert `CANCEL_GRACE_MS` in `AsrRequest.kt` |
| `SpeechEngineOpenerTest` | Product Outcome | Missing chosen keeps fallback with `NOT_INSTALLED` & recovers when usable; injected `OPEN_FAILED` reports `OPEN_FAILED` once & retries/succeeds on next take; matching engine skips `usable()` | Restore `unusable` (removed) blacklist or invert `fits` |
| `SileroVadSessionTest` single-open & reject rows | Product Outcome | `readVerifiedModelBytes` opens asset once and rejects truncated/oversized/bad-hash/throwing streams | Open stream twice or relax length/hash check |

## 12. Blast radius & rollback

- **Touched:** `app/src/main/java/com/envi/wispr/asr/**`, `app/src/main/java/com/envi/wispr/vad/SileroVadSession.kt`, unit tests in `app/src/test/java/com/envi/wispr/{asr,vad}/`, and this plan doc.
- **Deliberately NOT touched:** `EngineBindings.kt`, `EngineWarmUp.kt`, `PolishService.kt`, `DictationSessionCoordinator.kt`, `DictationSessionService.kt`, `RecoveryAudioPrefix.kt`, `AsrService.kt` recovery decode lines (`P2-2`), `SilenceVadService.kt`, `ModelDelivery*`, `DetectorFeed.kt`, AIDL contracts, Room, UI.
- **Exact revert steps:** `git revert <commit-sha>` cleanly restores all `asr/**` and `vad/**` changes with zero schema, preference, or AIDL migration impact.

## 13. Ship criteria specific to THIS change

**Target:** Pass if unit suite reports `0` failures/errors/skips (`scripts/measure-tests.sh`), `:app:compileDebugAndroidTestKotlin`, `check-visibility.py`, and `check-cited-symbols.py` exit `0`, Codex Plan + Code Review clear `VERDICT: CLEAN`, and emulator UAT passes `AsrProbeEvents`-observed close-during-cold-load same-PID generation turnover (or explicitly records `NOT STAGED`) + back-to-back spoken dictation + `:asr` engine check + `SilenceDetectorDeviceTest` + `SpeechCallbackDeviceTest` | Verify: `scripts/measure-tests.sh && python3 scripts/check-visibility.py && python3 scripts/check-cited-symbols.py --base origin/main`

- [ ] Leaving cold load / slow release or cancelling an active decode does not kill `:asr` at 1,000 ms, while stuck post-release registrations and hung native calls remain bounded.
- [ ] A transient `OPEN_FAILED` or pre-download `NOT_INSTALLED` probe does not permanently lock out `SpeechEngine` in `:asr`.
- [ ] `SileroVadSession` reads and hashes `silero_vad.onnx` once per take inside `:vad`'s 2,000 ms deadline.

## 13b. Known limits

- `AsrBounds.CANCEL_GRACE_MS` (`5_000L`) is **provisional**: sized to match `DECODE_GRACE_MS` rather than measured cancel-to-retired latency on a slower physical phone. Confirm or tune with `AsrQualificationIpc` / `ParakeetCancellationDeviceTest` on a supported slower physical phone cancelling mid-`encoder.run()` on both `Parakeet` and `Cohere Small`.
- `:vad` still creates a new `OrtSession` per sequential take because `DetectorFeed` unbinds `SilenceVadService` on every take end (`DetectorFeed.kt:304-306`). If device measurements after single-pass verification still show `start` latency approaching `CALL_DEADLINE_MS` (`2_000L`), revisit service/process-scoped `OrtSession` caching as a dedicated follow-up.

## 14. Open questions

none (all scope and ownership boundaries fixed by sprint assignment).

## 15. Related

- `speech-recovery-audit.md` (`P1-1`, `P1-4`, `P2-5`)
- `docs/feature-requests/issue-357-2026-09-24-asr-watchdog.md`
- `docs/feature-requests/issue-43-2026-11-05-cancellable-asr-foundation.md`
- `docs/feature-requests/issue-644-2026-12-16-cohere-nano-engine.md`
