# Issue #711 — EG-1 Micro Cold Weight-Cache Completion Hold & Memory Saver Exit Barrier — 2026-12-26

GitHub issue: `#711`. Tier: REFACTOR. Status: APPROVED (founder autopilot 2026-12-26).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code (`app/src/main/aidl/com/envi/wispr/polish/**`, `app/src/main/java/com/envi/wispr/models/**`, `app/src/main/java/com/envi/wispr/polish/**`, `app/src/main/java/com/envi/wispr/ui/**`, `app/src/main/java/com/envi/wispr/dictionary/DictionaryJudgeClient.kt`, and tests under `app/src/test/**` and `app/src/androidTest/**`).
`mixed_pr: true` (also adds this plan document under `docs/feature-requests/`, activating the `Docs/dev-tooling` `cited-symbols` obligation).

**PAR rows closed:** none (hardens `#37`, `#108`, `#344`, `#531`, `#632`, and `#639` across short-take teardown while building EG-1 Micro's cold weight cache).

**Hardware UAT:** Y

Plain-English success on the S26 / emulator:
1. When a user with EG-1 Micro selected makes a short dictation during EG-1 Micro's first-time weight-cache build (`!cacheBuilt`) and pauses long enough for the build to finish (~10-20s), the first take delivers cleaned text without waiting, `:polish` stays bound only until the build completes (`<= 60 s`) and releases cleanly with zero idle memory held, and the next take starts polishing with EG-1 Micro immediately instead of restarting the weight-cache build from scratch.
2. When a user on a 6 GB Memory Saver phone starts a new dictation (or background History recovery needs `:asr`) while the cold EG-1 Micro hold or its runtime retirement is still active, the hold is immediately revoked and `:polish` exit is confirmed off the main thread (`linkToDeath` or `onOrderlyRuntimeClosed`) before `:asr` binds (keeping audio capture immediate); if retirement wait expires without confirmation, the conflicting speech bind fails cleanly through its existing failure path (`ASR_BIND_FAILED` / recovery deferral) and retirement remains tracked until release is confirmed so `:asr` and `:polish` never overlap (`#639`). Under Memory Saver, speech takes priority so continuous short replies started before cache completion may postpone `*sync.static` completion until the next pause.
3. Steady-state takes (once `*sync.static` exists or with S1-mini / Cloud / Off) and onboarding exit (`EngineWarmUp.stop()`) never hold `:polish` alive across teardown, preserving `#344` process kill on unbind during unrelated loads and zero idle memory.

## Preface — User Rubric

1. **Who is this user in this moment?** **Meera Patel** (time-pressed parent on a 6 GB Android phone with Memory Saver on by default) and **Priya Ramachandran** (staff SWE on a 12 GB phone with Memory Saver off), both switching to EG-1 Micro and making quick 5-to-10-second dictations in WhatsApp or Slack while EG-1 Micro is performing its initial ~10-20s weight-cache build.
2. **Why would they want this?** In their words: "When I switch to EG-1 Micro and send a short message, it falls back because setup wasn't finished, and when I come back a minute later I want EG-1 Micro ready without killing my phone's battery or crashing."
3. **How would they invoke it?** Automatically during ordinary short dictations whenever EG-1 Micro has not finished building its `*sync.static` weight cache yet, with zero user taps or extra controls.
4. **What app are they in?** WhatsApp, Slack, Messages, Gmail, Chrome, and EnviousWispr's own Settings / Onboarding screens.
5. **What is their natural input?**
   - "Hey, grab milk on your way home, thanks."
   - "Can you push that PR after standup?"
   - "I am running five minutes late."
   - "Sounds good, see you at four."
   - "Let's test this build and check the logs."
6. **What does success feel like?** The first quick dictation delivers cleaned words fast (`LOCAL_NOT_READY` by 12s or earlier if cancelled/short), EG-1 Micro finishes building its cache in the background right after Take 1 once there is a brief pause, subsequent dictations polish promptly with EG-1 Micro with zero idle residency afterwards, and starting another dictation earlier under Memory Saver immediately prioritizes speech without OOM.
7. **What does wrong-not-broken look like?** A single quick dictation kills the 700 MB cache build mid-write at 5s even though nothing else needed the memory, OR on a 6 GB phone Take 2 / background recovery starts loading `:asr` (488-668 MB) while `:polish` is still closing its 700 MB runtime and triggers an OOM/LMK kill or silent `ASR_BIND_FAILED` stall.
8. **What would a power user hack around this to get?** Dictating artificial 25-second filler pauses just to keep `:polish` alive long enough for `*sync.static` to finish writing.
9. **What level of control would they want?** Zero new switches — this preserves existing Memory Saver (`#639`), Unload model after (`#37`), and `#344` process lifecycle guarantees automatically.

### Cross-persona check

- **Meera Patel / Frank Chen (6 GB phones, Memory Saver on):** Speech always takes priority over background polish warming (`#639`). If they pause long enough after a short take for `*sync.static` to land, Take 2 reuses the built cache; if they fire another reply sooner while EG-1 is still building or retiring, `:polish` is revoked and confirmed exited before `:asr` binds (or speech fails safely if retirement hangs), leaving deterministic cleanup on that take without overlapping heavy models.
- **Priya Ramachandran / Aaron Wu (12 GB phones, Memory Saver off):** Benefit from EG-1 Micro finishing its cache build across short takes without interrupting Take 2 audio/ASR (while still gating behind `retiring` once `:polish` starts closing).
- **Marcus Weber / Diana Foster:** Keep their words immediately on Take 1 (`LOCAL_NOT_READY` / deterministic cleanup) while later takes after completion get full EG-1 polish.
- **Dr. Elena Vasquez:** Keeps 100% on-device execution, strict `#344` cleanup on `ModelSwap`/`onTrimMemory`/completion, and zero idle residency once the build ends.
- **Tension:** Keeping `:polish` alive across Take 1 teardown vs. `#639` Memory Saver single-heavy-model isolation and `#344` process teardown hygiene. Resolved in §3 by confining cold-cache admission to `PolishService.warmUpAndObserveColdCache`, tracking `:polish` retirement (`retiring`) from the moment the held/tracked binding drops until confirmed death or orderly close, capping holds at `MODEL_LOAD_DEADLINE_MS`, and gating all shared speech admission (dictation takes + History recovery) behind confirmed release.

Consolidation: this plan consolidates cold-cache admission into one AIDL call (`warmUpAndObserveColdCache` on `IPolishService` / `PolishService`) and consolidates the completion hold, retirement tracking, and shared speech/`POLISH` admission barrier directly into `EngineBindings`, with no main-thread cache-directory scan on teardown.

---

## 0. TL;DR

Solve issue `#711` (Engines Audit F2 Part 2, stacked on `fix/engine-bindings-and-polish-mnn`) so EG-1 Micro's cold weight-cache build (~10-20s) completes across short-take teardown without violating `#639` Memory Saver or `#344` kill invariants:
1. **Atomic cold-cache admission & bounded hold (`PolishService` + `EngineBindings`):** `IPolishService` appends `warmUpAndObserveColdCache` taking a `oneway` `IPolishLoadObserver`. Inside `loadLock`, `PolishService` checks `!EgOneMnnRuntime.cacheBuilt`, calls `ensureModelLoaded`, and registers the observer atomically — returning `true` only for an admitted cold EG-1 Micro load (`PipelineBindings` calls `EngineBindings.armColdCacheBuild`; zero disk check in `EngineBindings`). When that take unbinds while `finishWarm()` hasn't signalled completion yet, `EngineBindings.unbind()` transfers the connected `:polish` wrapper and `IBinder` into `coldHold` bounded by `PolishService.MODEL_LOAD_DEADLINE_MS` (`60_000L` from load start) instead of calling `unbindService()`.
2. **Continuous retirement tracking & retained observer:** `finishWarm()` (`onColdCacheLoadFinished`) and `PolishService.onTrimMemory` notify observers **without clearing them**; observers are retained until `PolishService.onDestroy()` runs `activeRuntime?.close()` and fires `onOrderlyRuntimeClosed()`. Whenever `coldHold` (or a tracked last `POLISH` binding) drops — including ordinary `finishWarm()` completion, `onTrimMemory`, deadline expiry, `ModelSwap`, or a conflicting speech request — `EngineBindings` tracks `retiring` (`IBinder.linkToDeath` / `isBinderAlive` / `onOrderlyRuntimeClosed`) from the exact moment of drop until release is confirmed. `EngineWarmUp.stop()`, `ProcessingCheckClient`, and steady-state takes (`cacheBuilt == true` or non-EG-1) never arm a hold, and `PolishService.onDestroy()` keeps `#344` `mustKillEngineOnDestroy` intact.
3. **Shared speech admission barrier + fail-closed timeout + clean cancellation:** When any `Engine.SPEECH` caller (`PipelineBindings`, `RecoverySpeechClient`, `EngineWarmUp`, `SpeechModelKeepAlive`) or `Engine.POLISH` take bind runs while `retiring` is active (or `Engine.SPEECH` runs with Memory Saver policy revoking `coldHold` -> `retiring`), `EngineBindings` keeps `:audio` binding synchronous on main and queues `SPEECH`/`POLISH` behind `retiring` (`BindResult.DEFERRED` in `PipelineBindings`), waiting off-main up to `EXIT_WAIT_MS` (`PolishService.ORDERLY_CLOSE_BOUND_MS + 1_000L`, `6_000L` ms) for confirmed `binderDied` (external) or `onOrderlyRuntimeClosed()`. If the wait expires without confirmation, `EngineBindings` **fails the waiting request** (`ASR_BIND_FAILED` / `onRevoked`) **without binding `:asr`** and keeps `retiring` active until release is confirmed (`#639`). `PipelineBindings.unbind()` and `releaseSpeech()` unconditionally unbind both handles so cancelling a queued take prevents `bindService` from ever running. Also hardens `DictionaryJudgeClient` to accept `ComponentName?`.

Tier: REFACTOR (appends one AIDL observer method and extends `EngineBindings` / `PipelineController` / `DictationSessionCoordinator`). Proved by deterministic JVM unit tests (`scripts/measure-tests.sh`), `:app:compileDebugAndroidTestKotlin`, `check-visibility.py`, `check-cited-symbols.py`, Codex plan+code clearance, and `@uat-verifier` Android 17 emulator UAT.

---

## 1. Problem

On `origin/fix/engine-bindings-and-polish-mnn` (`3193e629`), F2 Part 1 prevents torn `.static` files from causing false `"not enough storage for the engine cache"` failures, but a short dictation while EG-1 Micro is building its cold weight cache (~10-20s) still kills the build mid-write:
1. Take 1 starts `warmUpWithPolicy(eg1Policy)` (either on connect when Memory Saver is off, or after ASR when Memory Saver is on). `PolishService.loadModel` sets `modelLoading = true` and starts `MnnNative.loadModel`, which takes ~10-20s to build ~700 MB of `.static` files and finish with `*sync.static`.
2. When Take 1 cancels early or hits the 12s `expireNotReady` (`LOCAL_NOT_READY`) acceptance deadline, `DictationSessionCoordinator.finishSession()` calls `pipeline.unbind()`, which calls `EngineBindings.unbind(polishConnection)`.
3. `EngineBindings.unbind()` sees `State.SETTLED` and immediately calls `context.unbindService(record.wrapper)`. Because `polishConnection` is the last binding to `PolishService`, Android invokes `PolishService.onDestroy()`.
4. `PolishService.onDestroy()` checks `mustKillEngineOnDestroy(..., loading = true)` (`PolishService.kt:749`) and immediately calls `Process.killProcess(myPid())`, killing `:polish` before `*sync.static` lands. Repeated short takes restart the cache build on every dictation.
5. Simply deferring `unbindService` inside `EngineBindings` alone breaks `#639` Memory Saver and synchronous `ASR_BIND_FAILED` delivery (established in PR #713 Codex Plan Review R1-R3 and recorded in `#711`): Take 2 under Memory Saver would load `:asr` (488-668 MB) while `:polish` is still alive/unloading, and deferring `EngineBindings.bind(SPEECH)` off-main requires async `ASR_BIND_FAILED` and `POLISH` bind-refusal propagation into `PipelineBindings` / `DictationSessionCoordinator` plus `DictionaryJudgeClient` nullability safety (`NullPointerException` (external) if `onNullBinding` receives null).

---

## 2. Goals & non-goals

### 2.1 Goals
- Hold `:polish` across take teardown ONLY when a dictation take initiated an EG-1 Micro `warmUpWithPolicy` while `!EgOneMnnRuntime.cacheBuilt(cache)` and that load has not yet completed/failed (`<= PolishService.MODEL_LOAD_DEADLINE_MS` from load start).
- Release any active hold immediately with zero idle cost upon load completion/failure (`finishWarm()`), `ModelSwap` (`revokeAll`), `onTrimMemory` (`ModelBootstrapApplication` and `PolishService`), unexpected `:polish` death/disconnect, deadline expiry, or a conflicting speech request (`MemorySaver` take or `RecoverySpeechClient`).
- Keep `EngineWarmUp.stop()` (onboarding teardown), `ProcessingCheckClient`, and steady-state takes (`cacheBuilt == true` or non-EG-1 models) 100% exempt from holding `:polish`, and keep `PolishService.onDestroy()`'s `#344` kill invariant intact whenever the last binding drops.
- Track `:polish` retirement (`retiring`) from the exact moment the held/tracked `:polish` binding drops until `linkToDeath`/`!isBinderAlive` OR `onOrderlyRuntimeClosed()` confirms release. Gate all conflicting `Engine.SPEECH` admissions (`PipelineBindings`, `RecoverySpeechClient`, `EngineWarmUp`, `SpeechModelKeepAlive`) and take `Engine.POLISH` binds off-main behind `retiring` (while keeping `:audio` synchronous); if `EXIT_WAIT_MS` (`6_000L` ms) expires without confirmation, **fail the speech request** via its existing failure path (`TerminalReason.ASR_BIND_FAILED` / `onRevoked`) **without starting `:asr`** and keep `retiring` tracked until release is confirmed.
- Cancel queued deferred binds cleanly on `PipelineBindings.unbind()` / `releaseSpeech()` (unconditionally unbinding both handles) so an early user cancel never reaches `context.bindService()`.
- Call `host.speechModelTakeStarted` only after `:asr`'s `bindService` actually succeeded so `SpeechModelKeepAlive` can never race ahead of `:polish` retirement or start on a refused `:asr` bind.

### 2.2 Non-goals
- Do NOT edit `DictationSessionService.kt` (pinned by `SessionOwnerShapeTest.serviceOwnsOnlyItsAdapters`), `ModelDeliveryWorker.kt`, `TakePolishController.kt`, `AsrService.kt`, `EgOneMnnRuntime.kt`, `EngineCache.kt`, `EngineWarmUp.kt` (`OnboardingWiringTest` exact call-site check), or `third_party/MNN`.
- Do NOT poll `isLocalModelReady()` or run background timers when no cold-cache hold is active (`RULE: no-idle-cost`).
- Do NOT touch PR #709's ServiceConnection `onBindingDied` / `onNullBinding` or cancel-close (commitCancelledTake) code paths so PR #709 and this PR merge cleanly.

---

## 2.5 Grounding brief — MANDATORY before §3

### 1. Trace producer -> owner -> consumer, end to end

Commands executed:
- `/usr/bin/grep -rn "EngineBindings" app/src/`
- `/usr/bin/grep -rn "PipelineController\|pipeline\.bind(" app/src/`
- `/usr/bin/grep -rnE "MODEL_LOAD_DEADLINE_MS|finishWarm|cacheBuilt|onTrimMemory" app/src/`

Trace:
- **Hold trigger producer (dictation take only):** `DictationSessionCoordinator.onPolishConnected` (`DictationSessionCoordinator.kt:706`) -> `TakePolishController.connected` (`TakePolishController.kt:187-197`) OR `TakePolishController.prepare` (`TakePolishController.kt:270`) -> calls `PolishLink.warmUpWithPolicy` on `Dispatchers.IO` -> `PipelineBindings.PolishProxy.warmUpWithPolicy` (`PipelineBindings.kt:280`) -> `IPolishService.warmUpWithPolicy` (`PolishService.kt:302-306`) -> `PolishService.ensureModelLoaded` (`PolishService.kt:796-808`) -> queues `loadModel` (`PolishService.kt:835-916`) on single-thread `executor`.
- **Cache completion / load end producer (`:polish`):** `PolishService.loadModel` calls `EgOneMnnRuntime.load` (`EgOneMnnRuntime.kt:44-81`) -> `MnnNative.loadModel` writes `*sync.static` (`EgOneMnnRuntime.kt:148`), then `warmPrefix`, `modelReady = true`, and `finally { stall?.cancel(); finishWarm() }` (`PolishService.kt:912-915`). `finishWarm()` (`PolishService.kt:816-818`) decrements `activeModelLoads` and sets `modelLoading = activeModelLoads.decrementAndGet() > 0`. In `onDestroy()` (`PolishService.kt:744-792`), if `mustKillEngineOnDestroy` is false, `executor.execute { try { activeRuntime?.close() } finally { ... } }` closes MNN synchronously on `executor`.
- **Main-process binding owner (`EngineBindings.kt:19-150`):**
  - Callers of `EngineBindings.bind(..., Engine.POLISH, ...)`: `PipelineBindings.kt:113` (dictation take), `EngineWarmUp.kt:95` (onboarding setup), `ProcessingCheckClient.kt:61` (Settings qualification).
  - Callers of `EngineBindings.bind(..., Engine.SPEECH, ...)`: `PipelineBindings.kt:110`, `EngineWarmUp.kt:91`, `SpeechModelKeepAlive.kt:183`, `RecoverySpeechClient.kt:75`.
  - Swap revocation consumer: `ModelSwap.exclusive` (`ModelSwap.kt:30-46`) -> `EngineBindings.revokeAll` (`EngineBindings.kt:139-149`).
  - Memory trim producer: `ModelBootstrapApplication.onTrimMemory` (`ModelBootstrapApplication.kt:256-260`).
- **Take pipeline consumers (`PipelineBindings.kt` -> `DictationSessionCoordinator.kt`):**
  - `DictationSessionCoordinator.bindPipelineServices()` (`DictationSessionCoordinator.kt:615-633`) calls `pipeline.bind(this, sessionPreferences.speechEngine)` (`PipelineBindings.kt:100-117`), immediately calls `host.speechModelTakeStarted(take.takeId)` when `BindResult.BOUND`, handles `AUDIO_BIND_FAILED` / `ASR_BIND_FAILED`, and calls `polish?.bindRefused()` when `!outcome.polishBound`.
  - `DictationSessionCoordinator.finishSession()` (`DictationSessionCoordinator.kt:1530-1565`) and `destroy()` (`DictationSessionCoordinator.kt:1630-1645`) call `pipeline.unbind()` -> `EngineBindings.unbind(asrConnection)` + `EngineBindings.unbind(polishConnection)`.

### 2. Find the existing authority before proposing one

- **Binding lifecycle & swap exclusion:** `EngineBindings` (`models/EngineBindings.kt`) + `ModelSwapGate.main` (`models/ModelSwapGate.kt`) already own every main-process engine binding and swap exclusion (`ModelSwapGateTest.everyEngineBindAndFolderWriteGoesThroughTheSwap`). Extending `EngineBindings` keeps one binding owner.
- **Process death confirmation (`linkToDeath` / `isBinderAlive`):** `ModelSwap.stopEngines` (`models/ModelSwap.kt:48-55`) and `EditJudgeLiveness.sent` (`dictionary/DictionaryJudgeClient.kt:54-60`) already use `binder.linkToDeath(..., 0)` + `isBinderAlive` (treating `linkToDeath` throw as already dead).
- **Load deadline constant:** `PolishService.MODEL_LOAD_DEADLINE_MS` (`polish/PolishService.kt:101`, `60_000L`) already bounds `loadModel`.
- **Memory trim handling:** `ModelBootstrapApplication.onTrimMemory` (`models/ModelBootstrapApplication.kt:256-260`) already routes `TRIM_MEMORY_*` notifications on main.
- **Async ASR / polish failure delivery:** `DictationSessionCoordinator.handleServiceFailure(TerminalReason.ASR_BIND_FAILED)` (`DictationSessionCoordinator.kt:632,1475`) and `TakePolishController.bindRefused()` (`TakePolishController.kt:155`) already implement the terminal failure and fail-open fallback paths.

### 3. Read prior attempts and live direction

- Issue `#711` and `followup-f2-issue.md` capture the exact lessons from PR #713's 3-round Codex Plan Review:
  - Deferring `:asr` bind off-main behind a `:polish` exit barrier cannot pretend to be a synchronous `Boolean` success without wiring async `ASR_BIND_FAILED` and polish-refusal delivery into `PipelineBindings` / `DictationSessionCoordinator`.
  - Faking `connection.onNullBinding(null)` throws `NullPointerException` in `DictionaryJudgeClient.kt:149` because `DictionaryJudgeClient` declares `name: ComponentName` non-null.
- `#344` (`docs/feature-requests/issue-344-2026-09-24-warmup-teardown.md`, pinned by `EngineDeadlineTest.theLoadIsBoundedAndDestructionSeesIt` and `theOrderlyCloseIsBoundedWhateverTheWorkerHolds`): `PolishService.onDestroy` MUST still invoke `endProcess` when `mustKillEngineOnDestroy` is true (`poisoned || activeLocalRequests > 0 || modelLoading`). Keeping the hold as a real `EngineBindings` binding on `main` preserves `#344` verbatim when the last binding drops.
- `#639` (`docs/feature-requests/issue-639-2026-12-15-polish-ready-when-memory-allows.md`): Memory Saver (`memorySaver == true`) forbids `:asr` and local `:polish` resident together.
- `#37` (`SpeechModelKeepAlive.kt:18`, `DictationSessionCoordinator.kt:620`): `host.speechModelTakeStarted` must only run after the take's own `:asr` bind succeeded, so `SpeechModelKeepAlive` never starts `:asr` itself or races an exit barrier.
- `catalog.db`: `polish-fallback` (`macos.polish.silent-skip`) confirms deterministic cleanup delivers words when local polish cannot serve in time; no Android-user copy or parity table row changes.

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

- **Main process vs `:polish` process (`loadModel` completion & retirement tracking):** Scanning `EngineCache` on main during `unbind()` duplicates ownership and misses failures or post-completion orderly close. Waiting only when `coldHold != null` misses takes arriving in the 10-5,000 ms window AFTER `finishWarm()` dropped `coldHold` while `PolishService.onDestroy()` is still closing `activeRuntime` (`ORDERLY_CLOSE_BOUND_MS = 5_000L` ms, `PolishService.kt:770-780`). Solution: `PolishService.warmUpAndObserveColdCache` admits the load and registers the `oneway` `IPolishLoadObserver` atomically under `loadLock`; `finishWarm()` fires `onColdCacheLoadFinished` **without draining the observer**, and `onDestroy()`'s orderly close fires `onOrderlyRuntimeClosed()` **after** `activeRuntime?.close()`. `EngineBindings` begins `retiring` tracking the moment any held/cold-tracked `:polish` binding is dropped until `binderDied` OR `onOrderlyRuntimeClosed` confirms release — failing conflicting speech binds on `EXIT_WAIT_MS` timeout without ever overlapping `:asr` and `:polish` (`#639`).
- **Main thread non-blocking rule (`never-block-a-binder-or-ui-thread`, `SessionOwnerShapeTest`):** `warmUpAndObserveColdCache` runs only inside `PolishProxy.warmUpWithPolicy` which already runs on `Dispatchers.IO` (`WarmUpOffMainTest`), never on main. The retirement wait runs on an idle-expiring single-thread off-main executor (`ThreadPoolExecutor(1, 1, 15L, TimeUnit.SECONDS, ...)` with `allowCoreThreadTimeOut(true)`, `no-idle-cost`), created only when a bind queues behind `retiring`, posting completion back to main (`Handler(Looper.getMainLooper())`).
- **Shared speech admission + `POLISH` bind ordering:** Every `Engine.SPEECH` caller (`PipelineBindings`, `RecoverySpeechClient`, `EngineWarmUp`, `SpeechModelKeepAlive`) shares `EngineBindings` speech admission (`bindForResult` / `bind`), gating behind `retiring` (and auto-revoking `coldHold` when `coldHold.memorySaver` is true if the caller didn't supply `revokeColdPolishHold`), and take `Engine.POLISH` binds also queue behind `retiring` so Take 2's `POLISH` bind never hits a dying `PolishService`.
- **Take cancellation / `unbind()` while deferred binds wait on `retiring`:** `PipelineBindings.unbind()` and `releaseSpeech()` unconditionally invoke `EngineBindings.unbind()` on `asrConnection` and `polishConnection` (removing any `if`-guard around unbind), so cancelling Take 2 while `DEFERRED` immediately moves queued records to `State.RELEASING` and drops them from `held` before `context.bindService()` ever runs (while post-submit `CONNECTING` binds stay in `held` until their callback unbinds Android's service).
- **Non-pipeline `Engine.SPEECH` callers (`SpeechModelKeepAlive`, `EngineWarmUp`, `RecoverySpeechClient`):** `host.speechModelTakeStarted` is deferred until `onSpeechBindSucceeded()` runs on main (while `onSpeechBindFailed` / `onPolishBindFailed` handle failures), and shared admission gates any `Engine.SPEECH` / `Engine.POLISH` bind behind `retiring` so even `EngineWarmUp` or `RecoverySpeechClient` cannot bypass confirmed `:polish` release.
- **`onTrimMemory` level granularity:** `ModelBootstrapApplication.onTrimMemory` receives `TRIM_MEMORY_UI_HIDDEN` (external) (`20`) simply when Settings/Practice closes. Revoking `coldHold` only on `level >= TRIM_MEMORY_BACKGROUND || level == TRIM_MEMORY_RUNNING_CRITICAL || level == TRIM_MEMORY_RUNNING_LOW` (external) releases on background/memory pressure without prematurely killing a hold when a UI activity closes; similarly `PolishService.onTrimMemory` notifies observers on `TRIM_MEMORY_BACKGROUND` / `TRIM_MEMORY_RUNNING_CRITICAL` / `TRIM_MEMORY_RUNNING_LOW` (external) and `EngineBindings` ignores that revocation for active takes (only releasing post-take `coldHold`).
- **Drift Guard compatibility (`EngineDeadlineTest`, `OnboardingWiringTest`, `WarmUpOffMainTest`, `SessionOwnerShapeTest`, `ComponentMemberVisibilityTest`):**
  - `EngineDeadlineTest.theLoadIsBoundedAndDestructionSeesIt` and `theOrderlyCloseIsBoundedWhateverTheWorkerHolds` check exact substrings in `PolishService.kt` (`mustKillEngineOnDestroy`, `modelLoading = activeModelLoads.decrementAndGet() > 0`, `executor.shutdown()` before `awaitTermination`, `\n    /**` delimiter after `onDestroy()`). Preserve every pattern verbatim.
  - `OnboardingWiringTest` asserts `EngineBindings.bind(context, EngineBindings.Engine.SPEECH, speech, Context.BIND_AUTO_CREATE)` and `POLISH` closing `)` verbatim. Keeping `onBindFailed: (() -> Unit)? = null` before `onRevoked: () -> Unit = {}` (defaulting failed deferred binds to `onRevoked` when `onBindFailed == null`) keeps `EngineWarmUp.kt` untouched and `OnboardingWiringTest` green.
  - `SessionOwnerShapeTest.serviceOwnsOnlyItsAdapters` pins `DictationSessionService.kt`'s exact 5 fields and bans locks/states in `DictationSessionService.kt`. `DictationSessionService.kt` is untouched.
  - `ModelSwapGateTest.everyEngineBindAndFolderWriteGoesThroughTheSwap` forbids `bindService(Intent(...(AsrService|PolishService)::class` outside `EngineBindings.kt`. All `bindService` calls stay inside `EngineBindings.kt`.

### 5. Prove the high-risk premises

- `PipelineController.Listener` has only one production implementer (`DictationSessionCoordinator.kt:139`) and one test fake (`DictationSessionRig.kt:976`). Verified by `/usr/bin/grep -rn "PipelineController" app/src/`.
- `PipelineBindings.polishProxy(service, post)` has external 2-arg callers in `CleanupTransportTest.kt:32` and `PolishServiceCleanupOptionsDeviceTest.kt:100,120,139`. Verified by `/usr/bin/grep -rn "polishProxy" app/src/`. Keeping the 2-arg `polishProxy` factory preserves all callers.
- `PolishService.warmUpWithPolicy` is the ONLY production trigger for `PolishService.loadModel()` (`PolishService.kt:304,611`); `PolishService.run()` never loads a model on demand.
- `ModelBootstrapApplication.onCreate()` returns early at `line 175` (`if (!isMain) return`) in `:polish`, so `ModelBootstrapApplication` in `:polish` has `speechKeepAlive == null` and cannot directly access main's `EngineBindings`. Verified at `ModelBootstrapApplication.kt:175`.
- `IPolishService.Stub` has only 1 test subclass (`CleanupTransportTest.kt:15`) and 1 production implementation (`PolishService.kt:205`); all `androidTest` suites use `IPolishService.Stub.asInterface(binder)`. Verified by `/usr/bin/grep -rn "IPolishService.Stub" app/src/`.

---

## 3. Design

### A. `IPolishLoadObserver` & `PolishService.kt`
1. Add `app/src/main/aidl/com/envi/wispr/polish/IPolishLoadObserver.aidl`:
   ```aidl
   package com.envi.wispr.polish;

   oneway interface IPolishLoadObserver {
       void onColdCacheLoadFinished();
       void onOrderlyRuntimeClosed();
   }
   ```
   Append ONE method to `app/src/main/aidl/com/envi/wispr/polish/IPolishService.aidl`:
   ```aidl
   // Appended for #711: admits a cold EG-1 Micro load and notifies completion + orderly runtime close.
   boolean warmUpAndObserveColdCache(in PolishPolicy policy, IPolishLoadObserver observer);
   ```
2. In `PolishService.kt`:
   - Change `MODEL_LOAD_DEADLINE_MS` (`60_000L`) and `ORDERLY_CLOSE_BOUND_MS` (`5_000L`) visibility from `private` to `internal` (single shared ceilings).
   - Remove `@Synchronized` from `ensureModelLoaded` so `loadLock` is the sole admission lock across both `warmUpWithPolicy` (`ensureModelLoaded`) and `warmUpAndObserveColdCache`, eliminating AB-BA lock-order inversion between `EngineWarmUp` and a Practice take (`loadLock`).
   - Under `loadLock`, maintain `coldCacheObservers = mutableListOf<IPolishLoadObserver>()` (pruning dead binders on insert).
   - `warmUpAndObserveColdCache(policy, observer)`: under `synchronized(loadLock)`, if `destroyed || poisoned.get()` return `false`. If `policy !is PolishPolicy.LocalS1` return `false`. Check `val coldEg1 = policy.model == LocalPolishModel.EG1_MICRO && !eg1CacheBuilt()`. Admit the load via `ensureModelLoaded(policy)` under the same `loadLock`. Return `true` (and add non-null `observer` to `coldCacheObservers`) only if `coldEg1 && modelLoading`; otherwise return `false`.
   - `finishWarm()`: under `synchronized(loadLock)`:
     `modelLoading = activeModelLoads.decrementAndGet() > 0`
     If `!modelLoading`, snapshot `coldCacheObservers.toList()` (**retaining** the observers so later `onDestroy()` still notifies `onOrderlyRuntimeClosed()`!), then outside `loadLock` invoke `observer.onColdCacheLoadFinished()` (`runCatching`).
   - `onDestroy()`: inside the orderly `executor.execute { ... }` worker: close `activeRuntime?.close()` tracking whether close returned without throwing (closedCleanly); clear `activeRuntime = null; activeRuntimeKind = null; modelReady = false` in `finally`; **only when closedCleanly is true**, drain (`clear()`) `coldCacheObservers` under `loadLock` and invoke `onOrderlyRuntimeClosed()` (`runCatching`). If `activeRuntime?.close()` throws, do NOT emit `onOrderlyRuntimeClosed()` — invoke `endProcess` so Binder death (`binderDied`) confirms process termination instead!
   - Override `onTrimMemory(level: Int)`: if `level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW` (external), snapshot `coldCacheObservers.toList()` under `loadLock` (without clearing!) and invoke `onColdCacheLoadFinished()` (`runCatching`, outside lock) so `EngineBindings` revokes any post-take `coldHold` while preserving close notification and leaving active takes' `held` connections untouched.

### B. `EngineBindings.kt` — Cold-Cache Hold, Continuous Retirement & Shared Speech Admission
Add a cohesive cold-hold + retirement state machine inside `EngineBindings`:
1. **`Held` updates:**
   - Add `val onBindFailed: () -> Unit`, `val onDeferredBound: () -> Unit`, `val engine: Engine`, `@Volatile var binder: IBinder? = null`, `coldBuildStartedAtMs` (`Long? = null`), `@Volatile var coldBuildMemorySaver: Boolean = false`, and `@Volatile var coldCacheTracked: Boolean = false`.
   - Extend existing `State { QUEUED, CONNECTING, RELEASING, SETTLED }`: `QUEUED` distinguishes waits still in `retiring.pending` (`bindService` not yet called) from `CONNECTING` (submitted to Android), eliminating stale boolean flags across `unbind` and `revokeAll`. Wrapper `onServiceConnected` stores binder on record alongside adding it to observed set.
2. **Arming / clearing cold build (dictation takes only, off-main when `warmUpAndObserveColdCache` returns `true`):**
   - `createColdCacheObserver` (`(connection: ServiceConnection): IPolishLoadObserver?`): handles `onColdCacheLoadFinished` -> clears `coldBuildStartedAtMs` on `held[connection]` if active or revokes matching `coldHold` into `retiring`, and `onOrderlyRuntimeClosed` -> confirms retirement on matching entry.
   - `armColdCacheBuild` (`(connection: ServiceConnection, memorySaver: Boolean): Boolean`):
     Under `holdLock` + `synchronized(record)`: if `held[connection] !== record` or `record.state != State.SETTLED` or `record.engine != Engine.POLISH` or `record.binder == null`, return `false`. Sets `record.coldBuildStartedAtMs = clock()` (only if null), marks coldBuildMemorySaver and coldCacheTracked, and returns `true`. (Zero `EgOneMnnRuntime.cacheBuilt` call in `EngineBindings`!)
   - `clearColdCacheBuild` (`(connection: ServiceConnection)`): clears `coldBuildStartedAtMs` on `held[connection]` (and coldCacheTracked if `warmUpAndObserveColdCache` threw before admission); if already in `coldHold` for that connection, calls `revokeColdCacheHold("warm-aborted")`.
3. **Promoting `unbind(connection)` to `coldHold` OR tracking `retiring`:**
   - In `unbind(connection)` (under `holdLock` -> `synchronized(record)`):
     - If `record.state == State.QUEUED`: transition `record.state = State.RELEASING`, drop from `retiring.pending` and `held.remove(connection, record)`, return immediately (never called `bindService`, never delays `ModelSwap`).
     - If `record.state == State.CONNECTING`: transition `record.state = State.RELEASING`, keep in `held` so callback invokes `unbindService`.
     - If `record.state == State.SETTLED` and no other `Engine.POLISH` record remains in `held`:
       - Compute `remainingMs` BEFORE removing from `held`: if `coldBuildStartedAtMs` is non-null AND `remainingMs > 0L` AND `coldHold == null` AND `retiring == null` AND `record.binder?.isBinderAlive == true`:
         `held.remove(connection, record)` (Take 1's `ServiceConnection` is detached!). Store `coldHold` (`record.context`, `record.wrapper`, binder, bounded deadline timer, memorySaver). Return WITHOUT calling `context.unbindService(record.wrapper)`.
     - Otherwise run `forget(connection, record)`: under `holdLock` after removing `connection`, if coldCacheTracked is true, binder is non-null, and no other `Engine.POLISH` binding remains in `held`, call `beginRetiringLocked` BEFORE calling `context.unbindService(record.wrapper)`, so even a take unbinding 1 ms after `finishWarm()` tracks `activeRuntime?.close()` completion!
4. **Immediate revocation & retirement lifecycle (`retiring`):**
   - `revokeColdCacheHold` `(reason: String = "revoked")`: under `holdLock`, extracts `coldHold`, clears it, cancels timer, calls `beginRetiringLocked` on `hold.binder`, then outside `holdLock` calls `hold.context.unbindService(hold.wrapper)`.
   - `beginRetiringLocked`: if existing `retiring` matches binder, returns it; creates retirement tracker (keeping binder in observed set), links `IBinder.DeathRecipient` -> `confirmRetired`, checks `!binder.isBinderAlive` or `linkToDeath` throw -> immediately marks retired without storing `retiring`! Otherwise keeps `retiring` tracked passively (zero polling threads while idle!) until `binderDied` OR `onOrderlyRuntimeClosed` invokes `confirmRetired`.
   - `confirmRetired`: unlinks `DeathRecipient`, counts down signal latch; under `holdLock`, clears `retiring` and drains queued `PendingBind`s to main.
   - `ModelSwap`: `revokeAll(post)` stays blocked (`null`) while any record is `CONNECTING` or `RELEASING` (including submitted deferred binds awaiting callback), revokes `coldHold` into `retiring`, cancels `QUEUED` records (`State.QUEUED` -> `RELEASING`, `post { record.onRevoked() }`), unbinds remaining `SETTLED` records, returns observed binders (including `coldHold` / `retiring` binders), and **keeps `retiring` attached** until `binderDied` or `onOrderlyRuntimeClosed` confirms release (even if `ModelSwap.stopEngines` times out and reopens the gate).
   - `ModelBootstrapApplication.onTrimMemory`: on `>= TRIM_MEMORY_BACKGROUND || TRIM_MEMORY_RUNNING_CRITICAL || TRIM_MEMORY_RUNNING_LOW`, calls `EngineBindings.revokeColdCacheHold("trim-memory")`.
   - Unexpected disconnect/death while in `coldHold`: `wrapper` `onServiceDisconnected` / `onBindingDied` / `onNullBinding` clears `coldHold` -> `beginRetiringLocked`, cancels timer, unbinds `wrapper`, and never notifies Take 1's detached `connection`.
5. **Shared speech admission (`BindDisposition` + `retiring` barrier + fail-closed timeout):**
   - `BindDisposition` (`BOUND_IMMEDIATE`, `DEFERRED`, `REFUSED`).
   - `bindForResult` `(context, engine, connection, flags, speechEngine = null, revokeColdPolishHold: Boolean? = null, onDeferredBound: () -> Unit = {}, onBindFailed: (() -> Unit)? = null, onRevoked: () -> Unit = {}): BindDisposition`, with existing `fun bind(...)` delegating `!= BindDisposition.REFUSED`:
     - Under `holdLock`: when `engine == Engine.SPEECH`, if `(revokeColdPolishHold ?: (coldHold?.memorySaver == true)) && coldHold != null`, revoke `coldHold` -> starts `retiring` (`beginRetiringLocked`) and unbinds `hold.wrapper` outside `holdLock`!
     - Under `ModelSwapGate.main.ifOpen`:
       Check activeRetiring (`if (engine == Engine.SPEECH || engine == Engine.POLISH) currentRetiring() else null`).
       - If activeRetiring is null: run existing synchronous `context.bindService(intent, wrapper, flags)` -> returns `BOUND_IMMEDIATE` or `REFUSED`.
       - If activeRetiring is non-null: create `Held(..., initialState = State.QUEUED, engine = engine, onDeferredBound = onDeferredBound, onBindFailed = onBindFailed ?: onRevoked)`, store in `held[connection]`, enqueue `PendingBind` onto activeRetiring, launch single `awaitRetirement` watchdog task on `defaultExitExecutor` if `!activeRetiring.waiting`, and return `DEFERRED` (`bind(...)` returns `true`!).
   - `awaitRetirement(r)`:
     - Waits `r.signal.await(exitWaitMs, TimeUnit.MILLISECONDS)` (default `EXIT_WAIT_MS = PolishService.ORDERLY_CLOSE_BOUND_MS + 1_000L` = `6_000L` ms).
     - If signal satisfied (`confirmRetired` ran from `binderDied` or `onOrderlyRuntimeClosed`): `confirmRetired` drains `PendingBind`s (`expired = false`), atomically transitioning `State.QUEUED -> State.CONNECTING` before calling `context.bindService`, firing `onDeferredBound()` on success or `onBindFailed()` on refusal/`ModelSwapGate` closed!
     - If wait **expires** (`false`): log `DebugLogger.warn`, **DO NOT clear `retiring`** (`r.waiting = false` under `holdLock`, drain only currently queued `PendingBind`s into `timedOut`), post to main (`drainPending(timedOut, expired = true)`): transition each to `State.RELEASING`, remove from `held`, **never call `bindService`**, and invoke `record.onBindFailed()`! `retiring` stays active until `binderDied` or `onOrderlyRuntimeClosed` confirms release!

### C. `PipelineLinks.kt`, `PipelineBindings.kt`, `DictationSessionCoordinator.kt`, `DictionaryJudgeClient.kt`
- `PipelineLinks.kt`:
  - `PipelineController.BindResult`: add `DEFERRED`.
  - `PipelineController.Listener`: add `fun onSpeechBindSucceeded()`, `fun onSpeechBindFailed()`, `fun onPolishBindFailed()`.
  - `PipelineController.bind(listener: Listener, engine: SpeechEngine, memorySaver: Boolean = false): BindOutcome`.
- `PipelineBindings.kt`:
  - Keep `polishProxy(service, post)` compatible while routing take `EG1_MICRO` warm-ups through `warmUpAndObserveColdCache` + `armColdCacheBuild`.
  - In `bind(listener, engine, memorySaver)`:
    1. Binds `:audio` synchronously (`AUDIO_BIND_FAILED` if false).
    2. Calls `EngineBindings.bindForResult` for `SPEECH` (`revokeColdPolishHold = memorySaver`, `onDeferredBound = { listener.onSpeechBindSucceeded() }`, `onBindFailed = { clearSpeech(); EngineBindings.unbind(polishConnection); listener.onSpeechBindFailed() }`). If `REFUSED`, returns `BindOutcome(ASR_BIND_FAILED, polishBound = false)`.
    3. Calls `EngineBindings.bindForResult` for `POLISH` (`onDeferredBound = { deferredPolishBound = true }`, `onBindFailed = { polish = null; listener.onPolishBindFailed() }`), computing local `polishBound = (polishDisp == BOUND_IMMEDIATE) || deferredPolishBound`.
    4. If `speechDisp == DEFERRED` or `polishDisp == DEFERRED`: if `speechDisp == BOUND_IMMEDIATE`, posts `listener.onSpeechBindSucceeded()`; if `polishDisp == REFUSED`, posts `listener.onPolishBindFailed()`; returns `BindOutcome(BindResult.DEFERRED, polishBound)`.
    5. Else (`speechDisp == BOUND_IMMEDIATE` and `polishDisp != DEFERRED`): returns `BindOutcome(BindResult.BOUND, polishBound)`.
  - In `unbind()` and `releaseSpeech()`: **unconditionally** call `EngineBindings.unbind(asrConnection)` and (in `unbind()`) `EngineBindings.unbind(polishConnection)` without local bound-flag guards so deferred queued binds are immediately cancelled on early take cancel!
- `DictationSessionCoordinator.kt`:
  - `bindPipelineServices()` passes `memorySaver = sessionPreferences.memorySaver`, calls `host.speechModelTakeStarted(take.takeId)` only on `BOUND`, and waits cleanly on `DEFERRED`.
  - Implements `onSpeechBindSucceeded()` (`host.speechModelTakeStarted(take.takeId)` while live), `onSpeechBindFailed()` (`ASR_BIND_FAILED` across `STARTING`, `RECORDING`, `PROCESSING`), and `onPolishBindFailed()` (`polish?.bindRefused()` while live).
- `DictionaryJudgeClient.kt`:
  - Change `ComponentName` to `ComponentName?` on `onServiceConnected`, `onServiceDisconnected`, `onBindingDied`, `onNullBinding` (`DictionaryJudgeClient.kt:139-150`).

## 3b. MANDATORY for placement-affecting plans — ownership justification

*This cold-cache completion hold, continuous `:polish` retirement tracking, and shared speech admission barrier live on `EngineBindings` (`models/EngineBindings.kt`), paired with one atomic warm-up admission method (`warmUpAndObserveColdCache`) on `PolishService`, because `EngineBindings` already owns every main-process engine `ServiceConnection`, `IBinder` inventory (`observed`), and `ModelSwap` revocation (`revokeAll`), while `PolishService` already owns `loadLock` and the cache directory; the alternative was introducing a standalone cold-cache hold manager with duplicate `bindService` / `observed` state and main-thread directory scans.*

---

## 4. MANDATORY — contract deltas

| Type / Method | Semantic contract delta |
|---|---|
| `IPolishService.warmUpAndObserveColdCache` + `IPolishLoadObserver` | Appended `IPolishService` method checks `!cacheBuilt`, admits load under unified `loadLock` (with `@Synchronized` removed from `ensureModelLoaded`), and retains a `oneway` observer across `finishWarm()` (`onColdCacheLoadFinished`) and `onTrimMemory` until `activeRuntime?.close()` succeeds in orderly `onDestroy()` (`onOrderlyRuntimeClosed`, or triggers `endProcess` -> `binderDied` on close throw), returning `true` iff a cold EG-1 load is active. |
| `PolishService.MODEL_LOAD_DEADLINE_MS` / `ORDERLY_CLOSE_BOUND_MS` | Exposed `internal` (`60_000L` and `5_000L`) as single shared ceilings (`coldHold` deadline and `EXIT_WAIT_MS`). |
| `EngineBindings.bind` / `bindForResult` | Adds optional `revokeColdPolishHold`, `onDeferredBound`, `onBindFailed` (defaults to `onRevoked`) + `BindDisposition` (`BOUND_IMMEDIATE` / `DEFERRED` / `REFUSED`); revokes `coldHold` on conflicting `Engine.SPEECH` and queues `SPEECH`/`POLISH` behind `retiring`, failing queued requests if `EXIT_WAIT_MS` expires while keeping `retiring` tracked. |
| `EngineBindings.unbind` | Drops deferred `CONNECTING` records immediately (`RELEASING`, never binds); promotes `SETTLED` EG-1 cold-build bindings (`remainingMs > 0` and no other `POLISH` bind) to `coldHold`; starts `retiring` whenever the last tracked `POLISH` binding drops so orderly close is tracked even after `finishWarm()`. |
| `EngineBindings.revokeAll` | Also revokes any active `coldHold` (into `retiring`) and queued deferred binds, keeps `retiring` attached across timed-out swaps until confirmed death/close, and returns observed binders (including `coldHold`/`retiring`) for `ModelSwap`. |
| `EngineBindings.revokeColdCacheHold` / `retiring` | Moves `coldHold` to `retiring` (`linkToDeath` + `onOrderlyRuntimeClosed`) before calling `unbindService(wrapper)`, keeping `retiring` alive until confirmed exit even if `EXIT_WAIT_MS` expires on a caller. |
| `PipelineController.BindResult.DEFERRED` & `Listener` bind callbacks | `PipelineController.bind` takes `memorySaver: Boolean = false`, unconditionally unbinds both handles in `unbind()` / `releaseSpeech()`, and delivers async bind results on main via `onSpeechBindSucceeded` / `onSpeechBindFailed` / `onPolishBindFailed`. |
| `DictationSessionCoordinator` | Defers `host.speechModelTakeStarted` until `onSpeechBindSucceeded` on `DEFERRED` binds, settles `ASR_BIND_FAILED` across `STARTING`/`RECORDING`/`PROCESSING`, and routes `onPolishBindFailed` to `polish?.bindRefused()`. |
| `DictionaryJudgeClient` | Accepts nullable `ComponentName?` on `ServiceConnection` callbacks (`onServiceConnected`, `onServiceDisconnected`, `onBindingDied`, `onNullBinding`). |

---

## 5. MANDATORY — end-to-end state and lifecycle audit

| Edge Class | Enumerated Population & Handling |
|---|---|
| **Interrupted (`ModelSwap` / Take Cancel / `onDestroy`)** | 1) `ModelSwap.exclusive()` calls `EngineBindings.revokeAll()`, immediately releasing `coldHold` + queued deferred binds and waiting for `:polish` death via `observed`. 2) Take 1 cancelled while loading EG-1 cold cache promotes to `coldHold` only if Take 1 already armed cold-build tracking; Take 2 cancelled while `DEFERRED` calls unconditional `EngineBindings.unbind(asrConnection)` & `unbind(polishConnection)`, immediately moving queued records to `State.RELEASING` so `context.bindService()` never runs. 3) `PolishService.onDestroy()` hits `#344` `mustKillEngineOnDestroy` when `loading == true`, and invokes `onOrderlyRuntimeClosed()` after `activeRuntime?.close()` when orderly. |
| **Deleted (`*sync.static` / model files)** | `PolishService.warmUpAndObserveColdCache` checks `EgOneMnnRuntime.cacheBuilt(cache)` under `loadLock`; if `*sync.static` is missing at load end, `finishWarm()` fires `onColdCacheLoadFinished()` and moves `coldHold` into `retiring` until orderly close completes. F2 Part 1 (`clearIncompleteFiles`) cleans partial `.static` files on next load. |
| **Mutated / Concurrent (`MemorySaver` switch / rapid takes / Recovery)** | Any conflicting `Engine.SPEECH` (`PipelineBindings` with `memorySaver == true`, `RecoverySpeechClient`, `EngineWarmUp`) revokes `coldHold` -> `retiring` and queues behind `retiring`, and any take arriving AFTER `finishWarm()` while `:polish` is still closing `activeRuntime` ALSO sees `retiring != null` and waits for `onOrderlyRuntimeClosed` / `binderDied` before binding `:asr`. |
| **Absent (`onColdCacheLoadFinished` missed / binder dead / `linkToDeath` throws / timeout)** | Unexpected disconnect clears `coldHold` -> `retiring`; missed load end expires at `MODEL_LOAD_DEADLINE_MS` (`60_000L` -> `retiring`); if `linkToDeath` throws or `!isBinderAlive`, `retiring` satisfies immediately; if wait exceeds `EXIT_WAIT_MS` (`6_000L` ms), conflicting `SPEECH`/`POLISH` requests **fail cleanly (`ASR_BIND_FAILED` / `onRevoked`) without binding `:asr`**, and `retiring` stays tracked until confirmed release! |
| **Stale (`ServiceConnection` callbacks after `unbind` / `coldHold` promotion / old barrier)** | Detaching `polishConnection` from `held` when promoting to `coldHold` ensures Take 1's `ServiceConnection` receives zero callbacks after `unbind()`. Late `onColdCacheLoadFinished` from an older load or `clearColdCacheBuild` checks identity matching against `coldHold`. `DictationSessionCoordinator` checks `state` and `destroyed` in `onSpeechBindSucceeded` / `onSpeechBindFailed` / `onPolishBindFailed`. |
| **Boundary exclusions (`EngineWarmUp.stop()`, `ProcessingCheckClient`, steady-state takes)** | `EngineWarmUp` and `ProcessingCheckClient` never call `armColdCacheBuild`, so `unbind()` always unbinds immediately. `S1_MINI`, `Off`, `Cloud`, and built EG-1 caches (`cacheBuilt == true`) never arm `coldHold`. |

---

## 6. MANDATORY — downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| `EngineBindings` `coldHold` promotion + `IPolishLoadObserver` | `PipelineBindings` / `PolishService` | `unbind()` drops `:polish` immediately -> `#344` kills cold EG-1 build | Atomic admission via `warmUpAndObserveColdCache`; holds `:polish` (`<= MODEL_LOAD_DEADLINE_MS`) until `finishWarm()` / revoke / trim / deadline; zero hold when built or non-EG-1 | Yes | `EngineBindingsTest`, `PipelineBindingsTest` |
| `EngineBindings.revokeColdCacheHold` on trim | `ModelBootstrapApplication.onTrimMemory` / `PolishService.onTrimMemory` | Only `speechKeepAlive` notified | Moves `coldHold` to `retiring` immediately on memory pressure (`>= TRIM_MEMORY_BACKGROUND`, `TRIM_MEMORY_RUNNING_CRITICAL`, `TRIM_MEMORY_RUNNING_LOW`) while retaining close observer | Yes | `EngineBindingsTest` |
| `EngineBindings.revokeAll` | `ModelSwap.exclusive` | Revokes `held` | Revokes `coldHold` + deferred binds and keeps `coldHold`/`retiring` binders in `observed` for death wait | Yes | `EngineBindingsTest` |
| `EngineBindings` `retiring` + shared speech admission | `PipelineBindings` (`memorySaver = true`), `RecoverySpeechClient`, `EngineWarmUp`, `SpeechModelKeepAlive` | Binds `SPEECH` and `POLISH` synchronously on main | Tracks `retiring` from hold/tracked drop; queues conflicting `SPEECH` & `POLISH` until `binderDied` / `onOrderlyRuntimeClosed`, failing requests without opening `:asr` if `EXIT_WAIT_MS` expires (`:audio` stays immediate) | Yes | `EngineBindingsTest`, `PipelineBindingsTest` |
| `BindResult.DEFERRED` + async callbacks + unconditional unbind | `DictationSessionCoordinator` & `PipelineBindings` | Calls `speechModelTakeStarted` & `ASR_BIND_FAILED` synchronously; `unbind()` checks local bound flags | Waits for `onSpeechBindSucceeded` before `speechModelTakeStarted`; settles `ASR_BIND_FAILED` / `polish.bindRefused()` async; unconditionally unbinds both handles so cancelled `DEFERRED` takes never call `bindService` | Yes | `PipelineBindingsTest`, `DictationSessionCoordinatorTest`, `OneHeavyModelAtATimeTest` |
| `EngineWarmUp.stop()` exemption | `EngineWarmUp` (`OnboardingScreen`) | Immediate `EngineBindings.unbind` | Unchanged — never arms `coldHold`, always releases on onboarding exit | No | `EngineWarmUpTest`, `OnboardingWiringTest` |
| `DictionaryJudgeClient` nullability | `DictionaryJudgeClient.engineReply` | Non-null `ComponentName` param | Accepts `ComponentName?` safely | Yes | Existing dictionary tests |

---

## 7. MANDATORY — failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| Short Take 1 ends before cold EG-1 build completes (followed by pause) | `:polish` `loadModel` > take duration / 12s | `PipelineBindings.unbind` -> `EngineBindings` | Cleaned text on Take 1 (`LOCAL_NOT_READY`); next take after pause gets EG-1 polish without restarting build | `*sync.static` completes on disk | Automatic |
| Continuous short reply arrives mid-build under Memory Saver | Take 2 / `RecoverySpeechClient` while EG-1 still building | `EngineBindings` (`#639` speech priority) | Immediate recording (`:audio`), brief off-main wait (<50 ms) as `:polish` kills/exits, normal dictation (`LOCAL_NOT_READY` / cleanup on that take) | Partial `.static` cleared next EG-1 load | Automatic after pause |
| Cold EG-1 build stalls up to 60s without completing | `:polish` wedge / stalled native load | `EngineBindings` hold timer / `PolishService` `MODEL_LOAD_DEADLINE_MS` | Hold releases at `<= 60s` into `retiring`, `:polish` exits (`#344`), F2 Part 1 cleans partial `.static` on next load | Clean cache on next load | Next take rebuilds |
| Memory Saver Take 2 (or `RecoverySpeechClient`) arrives right after `finishWarm()` while closing | `activeRuntime?.close()` queued in `onDestroy()` | `EngineBindings` (`retiring`) | `:audio` starts immediately; `:asr` waits until `onOrderlyRuntimeClosed()` / `binderDied` confirms MNN freed (<50 ms typical, <= 5s bound) | `*sync.static` preserved | Automatic |
| `:polish` retirement wait hits `EXIT_WAIT_MS` (`6_000L` ms) timeout | Hung `:polish` / unconfirmed release | `EngineBindings.awaitRetirement` | Conflicting speech request fails cleanly (`ASR_BIND_FAILED`: `"Speech service could not be connected"` or `RecoverySpeechClient` defers cleanly) **without** opening `:asr`; `retiring` stays tracked until release confirmed | Cache cleaned next load; History marked `asr_error` if `PROCESSING` | User / recovery can retry once `:polish` exits |
| Take 2 cancelled while queued behind `retiring` (`DEFERRED`) | User cancels before barrier opens | `PipelineBindings.unbind` -> `EngineBindings.unbind` | Take cancels cleanly; queued `SPEECH` & `POLISH` requests drop in `RELEASING` and never call `bindService` | Discarded / protected-rule safe | User can dictate again |
| Deferred `:asr` or `:polish` `bindService` returns `false`, throws, or `ModelSwapGate` closed | OS / `ModelSwapGate` | `PipelineBindings` -> `DictationSessionCoordinator` | `"Speech service could not be connected"` (`ASR_BIND_FAILED`) or deterministic cleaned words (`SERVICE_UNAVAILABLE`) | History `asr_error` or saved row | Next take |

---

## 8. MANDATORY — caller-visible signals audit

- `PipelineController.BindResult.DEFERRED`: signals to `DictationSessionCoordinator` that `:audio` is bound while `:asr` and `:polish` are queued behind the `:polish` exit barrier; `speechModelTakeStarted` and `polish.bindRefused()` must wait for the async outcome callbacks (`onSpeechBindSucceeded` / `onSpeechBindFailed` / `onPolishBindFailed`).
- `EngineBindings.revokeAll` returning `null` vs `List<IBinder>`: unchanged (`null` ONLY while a real post-`bindService` record is `CONNECTING`/`RELEASING`; cancelled pre-`bindService` deferred records do not block swaps, and an active `coldHold` returns its `IBinder` in `observed`).
- `IPolishLoadObserver` (`onColdCacheLoadFinished` / `onOrderlyRuntimeClosed`): internal cross-process completion signals; idempotent and ignored if `coldHold` already released.

---

## 9. MANDATORY — fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Deferred `:asr` bind fails | `TerminalReason.ASR_BIND_FAILED` | `DictationSessionCoordinator` | Same failure path as synchronous `BindResult.ASR_BIND_FAILED` (`TakeNotices.line`) | `onSpeechBindFailed()` while live (`STARTING`/`RECORDING`/`PROCESSING`) | Ignore if already cancelled/destroyed | `DictationSessionCoordinator` |
| Deferred `:polish` bind fails | `polish?.bindRefused()` (`SERVICE_UNAVAILABLE`) | `TakePolishController` | Limb fails open to deterministic cleaned text (`FACT: heart-and-limbs`) | `onPolishBindFailed()` while live and uncommitted | Ignore if already ended | `DictationSessionCoordinator` |
| Cold-cache hold exit signal lost | Hold deadline `MODEL_LOAD_DEADLINE_MS` | `PolishService.MODEL_LOAD_DEADLINE_MS` | Matches `PolishService`'s own maximum load deadline (`60_000L`) | `remainingMs <= 0` or `isBinderAlive == false` | Unbind unconditionally at timer expiry | `EngineBindings` |

---

## 10. File-by-file changes

Production files:
- `app/src/main/aidl/com/envi/wispr/polish/IPolishLoadObserver.aidl`: `oneway` observer with `onColdCacheLoadFinished()` and `onOrderlyRuntimeClosed()`.
- `app/src/main/aidl/com/envi/wispr/polish/IPolishService.aidl`: append `boolean warmUpAndObserveColdCache(in PolishPolicy policy, IPolishLoadObserver observer);` at the end (`aidl-is-append-only`).
- `app/src/main/java/com/envi/wispr/polish/PolishService.kt`: make `MODEL_LOAD_DEADLINE_MS` and `ORDERLY_CLOSE_BOUND_MS` `internal`; remove `@Synchronized` from `ensureModelLoaded` so `loadLock` is the sole admission lock; store `coldCacheObservers` under `loadLock`; implement `warmUpAndObserveColdCache`; retain observers across `finishWarm()` (`!modelLoading`) and `onTrimMemory(level)` (`TRIM_MEMORY_BACKGROUND`, `TRIM_MEMORY_RUNNING_CRITICAL`, `TRIM_MEMORY_RUNNING_LOW`); emit `onOrderlyRuntimeClosed()` in orderly `onDestroy()` only after `activeRuntime?.close()` returns cleanly (calling `endProcess` if close throws).
- `app/src/main/java/com/envi/wispr/models/EngineBindings.kt`: add `coldHold`, `retiring`, `armColdCacheBuild` / `clearColdCacheBuild` / `createColdCacheObserver`, `revokeColdCacheHold`, `bindForResult` / `BindDisposition`, bounded `MODEL_LOAD_DEADLINE_MS` timer, off-main `linkToDeath`/`isBinderAlive`/`onOrderlyRuntimeClosed` wait (`EXIT_WAIT_MS = PolishService.ORDERLY_CLOSE_BOUND_MS + 1_000L`), fail-closed timeout keeping `retiring` tracked, deferred `SPEECH`/`POLISH` binding with `onBindFailed`, and deterministic test hooks.
- `app/src/main/java/com/envi/wispr/models/ModelBootstrapApplication.kt`: call `EngineBindings.revokeColdCacheHold("trim-memory")` in `onTrimMemory(level)` for `>= TRIM_MEMORY_BACKGROUND`, `TRIM_MEMORY_RUNNING_CRITICAL`, or `TRIM_MEMORY_RUNNING_LOW`.
- `app/src/main/java/com/envi/wispr/ui/PipelineLinks.kt`: add `BindResult.DEFERRED`, `memorySaver: Boolean = false` on `PipelineController.bind`, and `onSpeechBindSucceeded()` / `onSpeechBindFailed()` / `onPolishBindFailed()` on `PipelineController.Listener`.
- `app/src/main/java/com/envi/wispr/ui/PipelineBindings.kt`: wire `EngineBindings.bindForResult` and async `onDeferredBound`/`onBindFailed` callbacks in `bind()`, unconditionally unbind both handles in `unbind()` / `releaseSpeech()`, keep `polishProxy(service, post)` compatible while routing take `EG1_MICRO` warm-ups through `warmUpAndObserveColdCache` + `armColdCacheBuild`.
- `app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt`: pass `sessionPreferences.memorySaver` to `pipeline.bind()`, handle `BindResult.DEFERRED`, implement `onSpeechBindSucceeded`, `onSpeechBindFailed`, and `onPolishBindFailed`.
- `app/src/main/java/com/envi/wispr/dictionary/DictionaryJudgeClient.kt`: make `ComponentName` nullable (`ComponentName?`) on `engineReply` `ServiceConnection` callbacks.

Test & plan files:
- `app/src/test/java/com/envi/wispr/models/EngineBindingsTest.kt`: add deterministic Product Outcome tests for cold-cache hold promotion, immediate revocation into `retiring` (`onColdCacheLoadFinished`, `ModelSwap` `revokeAll`, `onTrimMemory`, `MODEL_LOAD_DEADLINE_MS` ceiling), post-`finishWarm` unbind entering `retiring`, zero hold when non-cold-build or `EngineWarmUp`, off-main `retiring` barrier (`linkToDeath`, already-dead `isBinderAlive`, `onOrderlyRuntimeClosed` after `onColdCacheLoadFinished`), fail-closed `EXIT_WAIT_MS` timeout keeping `retiring` tracked, shared speech admission (`RecoverySpeechClient`-style `bind`), cancelled deferred binds never calling `bindService`, and deferred `onBindFailed`.
- `app/src/test/java/com/envi/wispr/ui/PipelineBindingsTest.kt` + `CleanupTransportTest.kt` + `DictationSessionRig.kt` + `DictationSessionCoordinatorTest.kt`: verify `PipelineBindings` returns `DEFERRED` with `:audio` immediate, cancels queued `SPEECH`/`POLISH` on `unbind()` before barrier opens (zero `bindService` calls!), propagates async `ASR_BIND_FAILED` across `STARTING`/`RECORDING`/`PROCESSING`, handles deferred `polish?.bindRefused()`, delays `speechModelTakeStarted` until `onSpeechBindSucceeded`, and `CleanupTransportTest` stub compiles with the appended AIDL method.
- `app/src/test/java/com/envi/wispr/polish/EngineDeadlineTest.kt`: add Drift Guard / Product Outcome rows verifying `PolishService` `onDestroy()` still enforces `#344` `mustKillEngineOnDestroy`, retains `coldCacheObservers` across `finishWarm()`/`onTrimMemory`, and emits `onOrderlyRuntimeClosed()` after `activeRuntime?.close()`.
- `app/src/androidTest/java/com/envi/wispr/polish/Eg1ColdCacheHoldDeviceTest.kt`: real-service verification against a disposable cold cache (without `*sync.static`) asserting `coldHold` acquisition, completion reuse, orderly release, and Memory Saver Take 2 `:polish` exit before `:asr` load.
- `docs/feature-requests/issue-711-2026-12-26-eg1-cold-cache-hold.md`: this plan.

---

## 11. Testing

1. **Class of every new test:**
   - `EngineBindingsTest` cold-cache hold & retirement-barrier tests: **Product Outcome** (when they fail, short takes kill EG-1 mid-cache-build, idle memory leaks past build completion/trim, swaps stall, post-`finishWarm` orderly close overlaps `:asr`, timed-out barrier loads both heavy models, or cancelled deferred takes leak `bindService`).
   - `DictationSessionCoordinatorTest` / `PipelineBindingsTest` deferred bind, cancel & `ASR_BIND_FAILED` tests: **Product Outcome** (when they fail, a refused deferred `:asr` bind leaves the user stuck waiting forever in Processing, `SpeechModelKeepAlive` starts `:asr` ahead of `:polish` exit, or a cancelled take calls `bindService` after teardown).
   - `EngineDeadlineTest` `#344` + observer checks: **Drift Guard** (prevents accidental weakening of `#344` process kill or dropping/draining observers before orderly `onDestroy`).
2. **What revert would turn each red?** Named per row in §11.2.
3. **What is deliberately NOT tested in JVM tests, and why?**
   - Real multi-process Android Binder death (`linkToDeath` across `:polish` `Process.killProcess`) and real `PolishService` + `AsrService` Memory Saver process isolation require Android OS binder/process execution (`@uat-verifier` Android 17 emulator UAT).

### 11.1 Hardware UAT spec

- **Subsystem:** limb (`:polish` completion hold + retirement) + heart trigger/ASR binding boundary (`:asr` Memory Saver exclusion)
- **Recipe:** Emulator UAT via `@uat-verifier` (plus combined internal phone verification):
  1. **Natural completion & cache reuse (disposable cold cache):** With EG-1 Micro selected and a disposable cold cache (`*sync.static` removed before Take 1), start a short dictation that cancels or finishes in `LOCAL_NOT_READY` (`<= 12s`). Assert `*sync.static` is absent and the cold build is active at Take 1 teardown, assert `coldHold` was acquired, verify Take 1 inserts cleaned words cleanly, pause for the cold build to finish (`<= 60s`), verify `:polish` closes runtime & unbinds cleanly with zero idle residency, and verify Take 2 polishes using the completed cache.
  2. **Memory Saver Take 2 confirmed `:polish` release before `:asr` load (both exit paths):** With a disposable cold cache (`*sync.static` absent) and Memory Saver ON (`< 6.8 GB` emulator or toggle ON), verify both release paths on the real service:
     - *Kill path (mid-build):* Start Take 2 while the cold build is held (`coldHold` active) and verify Binder death (`:polish` PID exits) before the `:asr` bind runs.
     - *Orderly-close path (post-build):* In a second run, start Take 2 after the build finishes while orderly close (`activeRuntime?.close()`) is pending, and verify `:asr` remains queued until `onOrderlyRuntimeClosed` arrives, then binds.
     In both runs, verify Take 2 transcribes and inserts cleanly. (Honest product note: continuous short replies under Memory Saver prioritize speech and can postpone `*sync.static` completion until the next pause.)
  3. **Exemption checks:** Verify steady-state EG-1 takes (with `*sync.static` present) and onboarding exit (`EngineWarmUp.stop()`) immediately unbind `:polish` (`#344` preserved when loading without a take cold-cache hold).
- **Expected observation:** Short Take 1 delivers words without waiting; pausing lets the cold cache finish and release `:polish`; Memory Saver Take 2 confirms Binder death before `:asr` binds on mid-build revocation AND waits for `onOrderlyRuntimeClosed` before `:asr` binds on post-build orderly close, completing dictation cleanly in both cases; steady-state takes and setup exit leave zero idle `:polish` retention.
- **Phone state to restore afterwards:** Restore original Memory Saver preference, active polish model, and disposable cache directory state.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `EngineBindingsTest` cold-cache hold promotion & deadline ceiling | Product Outcome | Unbinding `POLISH` after `armColdCacheBuild` keeps `wrapper` bound up to `<= MODEL_LOAD_DEADLINE_MS` and detaches Take 1's `ServiceConnection` | Unbinding `wrapper` immediately when `coldBuildStartedAtMs != null`, or ignoring `MODEL_LOAD_DEADLINE_MS` |
| `EngineBindingsTest` immediate revocation (`finishWarm`, failure, `ModelSwap`, `onTrimMemory`, shared speech) | Product Outcome | `onColdCacheLoadFinished`, `revokeAll`, `revokeColdCacheHold`, and `RecoverySpeechClient`-style `bind(SPEECH)` transition `coldHold` / last tracked `POLISH` into `retiring`; `SPEECH` stays queued through `finishWarm()` until `binderDied` / `onOrderlyRuntimeClosed` | Clearing observer at `finishWarm()`, creating barrier only when `coldHold != null`, or bypassing barrier in `bind(SPEECH)` |
| `EngineBindingsTest` fail-closed `EXIT_WAIT_MS` timeout | Product Outcome | Expiring retirement wait fails queued `SPEECH`/`POLISH` via `onBindFailed` **without** calling `bindService` and keeps `retiring` tracked until `binderDied` / `onOrderlyRuntimeClosed` | Calling `bindService` on timeout, or clearing `retiring` before release is confirmed |
| `PipelineBindingsTest` + `EngineBindingsTest` deferred cancel & `DictationSessionCoordinatorTest` | Product Outcome | `PipelineBindings.bind` returns `DEFERRED` with `:audio` immediate; cancelling Take 2 calls unconditional `unbind`, then opening the barrier invokes zero `bindService` calls (while cancelling post-submit `CONNECTING` still unbinds on arrival); `speechModelTakeStarted` waits for `onSpeechBindSucceeded`; deferred refusal ends in `ASR_BIND_FAILED` across `STARTING`/`RECORDING`/`PROCESSING` and `polish.bindRefused()` | Guarding `unbind` behind a local bound flag, keeping `deferred = true` across submit, calling `speechModelTakeStarted` on `DEFERRED`, or dropping `onSpeechBindFailed`/`onPolishBindFailed` |
| `EngineDeadlineTest` `#344` + unified `loadLock` & verified-close observer wiring | Drift Guard | `PolishService.onDestroy` preserves `mustKillEngineOnDestroy`, `ensureModelLoaded` uses `loadLock` without `@Synchronized` deadlock risk, `coldCacheObservers` are retained across `finishWarm()`/`onTrimMemory`, and `onOrderlyRuntimeClosed()` fires only on clean `activeRuntime?.close()` return (calling `endProcess` on throw) | Dropping `mustKillEngineOnDestroy`, re-adding `@Synchronized` on `ensureModelLoaded`, clearing observers in `finishWarm()`, or firing `onOrderlyRuntimeClosed` in `finally` on close throw |

---

## 12. Blast radius & rollback

- **Modules touched:** `:app` only (`aidl/com/envi/wispr/polish/`, `models/EngineBindings.kt`, `models/ModelBootstrapApplication.kt`, `polish/PolishService.kt`, `ui/PipelineLinks.kt`, `ui/PipelineBindings.kt`, `ui/DictationSessionCoordinator.kt`, `dictionary/DictionaryJudgeClient.kt`, unit & android tests).
- **Modules/areas deliberately NOT touched:** `:mnn-android`, `:llama-android`, `:accelerator-benchmark`, `third_party/MNN`, `DictationSessionService.kt`, `TakePolishController.kt`, `EngineWarmUp.kt`, `EngineCache.kt`, `EgOneMnnRuntime.kt`, `ModelDeliveryWorker.kt`, `AsrService.kt`, `AudioHistoryRecovery.kt`, `RecoverySpeechClient.kt`.
- **Rollback:** `git revert <commit>` cleanly restores all touched files on top of `fix/engine-bindings-and-polish-mnn`; appended AIDL method is binary-safe to revert within the app.

---

## 13. Ship criteria specific to THIS change

**Target:** Pass if `PolishService.warmUpAndObserveColdCache` atomically admits cold EG-1 builds and retains its observer through orderly close, `EngineBindings` holds `:polish` up to `<= MODEL_LOAD_DEADLINE_MS` and tracks `retiring` from hold/tracked drop until confirmed exit/close, shared `Engine.SPEECH` and take `Engine.POLISH` binds wait off-main behind `retiring` and fail cleanly without opening `:asr` on `EXIT_WAIT_MS` timeout, cancelled `DEFERRED` binds never reach `bindService`, Memory Saver gives priority to speech (letting pauses complete `*sync.static`), `#344` and `EngineWarmUp.stop()` exemptions hold, and `scripts/measure-tests.sh` + `:app:compileDebugAndroidTestKotlin` + `check-visibility.py` + `check-cited-symbols.py --base origin/fix/engine-bindings-and-polish-mnn` all pass with 0 failures/errors/skipped | Verify: `scripts/measure-tests.sh && ./gradlew :app:compileDebugAndroidTestKotlin --console=plain && python3 scripts/check-visibility.py && python3 scripts/check-cited-symbols.py --base origin/fix/engine-bindings-and-polish-mnn`

- [ ] Short dictations during EG-1 Micro's cold weight-cache build keep `:polish` alive (`<= 60 s`) so a brief pause finishes `*sync.static` for immediate reuse on subsequent takes instead of killing the build at take teardown.
- [ ] Under `#639` Memory Saver, speech always takes priority (continuous rapid replies can postpone cache completion until the next pause); any conflicting speech request (new take or History recovery) waits off-main for confirmed `:polish` death or orderly close and fails safely (`ASR_BIND_FAILED`) without opening `:asr` if retirement wait expires.
- [ ] Steady-state takes, onboarding exit (`EngineWarmUp.stop()`), `ModelSwap`, `onTrimMemory`, and cancelled queued takes leave zero idle `:polish` retention and preserve `#344` process kill.

## 13b. Known limits

- If `:polish` fails to confirm binder exit or orderly close within `EXIT_WAIT_MS` (`6_000L` ms, above `ORDERLY_CLOSE_BOUND_MS = 5_000L`), `EngineBindings.awaitRetirement` logs a content-free warning, fails the queued speech request (`ASR_BIND_FAILED` / `onRevoked`) **without starting `:asr`**, and keeps `retiring` tracked until `binderDied` or `onOrderlyRuntimeClosed` confirms release (`#639` invariant preserved over best-effort overlap).
- Under `#639` Memory Saver, continuous short replies launched faster than the ~10-20s cold EG-1 build revoke the hold in favor of speech; cache completion requires a pause longer than the remaining build window (if persistent background cache building during active rapid-fire Memory Saver chats is later desired, that warrants a separate cache-preparation track outside take teardown).
- Cross-PR merge note: PR #709 (`fix/heart-session-lifecycle`) also edits `PipelineLinks.kt`, `PipelineBindings.kt`, and `DictationSessionCoordinator.kt`; our changes use distinct callbacks (`onSpeechBindSucceeded`, `onSpeechBindFailed`, `onPolishBindFailed`, `BindResult.DEFERRED`) so PR #709's onSpeechBindingDied and cancel-close paths remain orthogonal.

## 14. Open questions

None.

## 15. Related

- Issue `#711`, `#632`, `#639`, `#531`, `#344`, `#108`, `#37`
- Stacked base: PR `#713` (`fix/engine-bindings-and-polish-mnn`, `docs/feature-requests/fix-2026-12-26-engine-bindings-and-polish.md`)
- Sibling PR: PR `#709` (`fix/heart-session-lifecycle`)
