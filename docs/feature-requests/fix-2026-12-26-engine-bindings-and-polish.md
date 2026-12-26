# Engines Audit Fixes (F1, F2 Part 1, F4, F9) — Engine Bindings, EG-1 Cache Recovery & MNN Hardening — 2026-12-26

GitHub issue: none (Engines Audit findings F1, F2 Part 1, F4, F9). Tier: MEDIUM. Status: APPROVED (founder autopilot 2026-12-26; Option A scope).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code (`app/src/main/java/com/envi/wispr/models/**`, `app/src/main/java/com/envi/wispr/polish/**`, `app/src/main/java/com/envi/wispr/ui/EngineWarmUp.kt`, `mnn-android/src/main/cpp/mnn_jni.cpp`, and tests under `app/src/test/**` and `mnn-android/src/androidTest/**`).
`mixed_pr: true` (also adds this plan document under `docs/feature-requests/`, activating the `Docs/dev-tooling` `cited-symbols` check).

**PAR rows closed:** none (hardens existing shipped contracts for `#37` idle speech unload, `#108` atomic model swap, `#531` EG-1 Micro on MNN, `#559` qualification preservation, `#639` Memory Saver, and `#641` multi-part polish).

**Hardware UAT:** Y

Plain-English success on the S26 / emulator:
1. After an idle speech engine or polish engine process ends, the app does not restart it in the background and a model update or removal proceeds cleanly without stalling.
2. When an interrupted EG-1 Micro weight-cache build leaves partial `.static` files without `*sync.static`, the next load cleans those incomplete files entry-by-entry before checking free storage so the cache can rebuild without false low-storage errors.
3. Dictating a long dense or non-Latin sentence with EG-1 Micro clamps output tokens to the remaining context window instead of failing the whole take or disqualifying a healthy backend; true over-context parts fall back cleanly per part without marking the backend failed, and cold-start tight-storage prefix builds evict old entries before checking free space.

## Preface — User Rubric

1. **Who is this user in this moment?** **Meera Patel** (time-pressed parent on a 6 GB Android phone with Memory Saver on by default) using EG-1 Micro after an interrupted first build, **Priya Ramachandran** (staff SWE dictating dense technical or multilingual Slack/GitHub messages), and **Dr. Elena Vasquez** (privacy-first clinician running 100% on-device models who relies on predictable idle battery/RAM and reliable model updates).
2. **Why would they want this?** In their words: "It should not silently restart big models in the background after Android cleared them, a crashed setup cache should not lock me out with a fake storage error, and a long dense message should not break AI polish for my later messages."
3. **How would they invoke it?** Automatically on every ordinary dictation, idle memory reclaim, model update/remove, and EG-1 Micro polish pass — zero extra user taps or settings.
4. **What app are they in?** WhatsApp, Gmail, Slack, GitHub, Chrome, and EnviousWispr's own Settings/Onboarding screens.
5. **What is their natural input?**
   - "Hey, can you grab milk and diapers on your way home from daycare, I'm stuck in traffic."
   - "Quick update on the Q3 deployment: pods 104, 108, and 112 restarted after the kernel patch."
   - A 600-character non-Latin sentence in Russian, Ukrainian, Japanese, or Chinese spoken in one breath with EG-1 Micro active.
   - Switching to EG-1 Micro on a tight-storage phone after an interrupted weight-cache build or across a 5th language prefix.
   - Tapping Update or Remove on a model in Settings after an earlier polish timeout or low-memory reclaim.
6. **What does success feel like?** Dictation stays fast and predictable: model updates never wedge, idle memory stays reclaimed, torn EG-1 caches self-heal before storage checks, and dense/non-Latin sentences polish cleanly without turning local polish off.
7. **What does wrong-not-broken look like?** A working backend gets disqualified after one dense sentence, an interrupted EG-1 cache permanently fails with "not enough storage for the engine cache", or a killed idle `:asr` reloads 650 MB in the background.
8. **What would a power user hack around this to get?** Repeatedly tapping Repair/Reinstall on EG-1 Micro, clearing app data, or force-stopping the app to unwedge a model update.
9. **What level of control would they want?** Zero new settings — these are core reliability invariants beneath existing Memory Saver, Unload model after, and AI Polish controls.

### Cross-persona check

- **Priya Ramachandran / Aaron Wu:** Benefit from non-Latin/dense EG-1 clamping (F4) and non-wedging model swaps (F1).
- **Marcus Weber:** Benefits from multi-part takes preserving earlier polished parts when one dense part hits context limits (F4).
- **Diana Foster / Meera Patel / Frank Chen:** Benefit from torn EG-1 cache self-healing (F2 Part 1), tight-storage prefix eviction (F9), and zero background restarts after LMK (F1).
- **Dr. Elena Vasquez:** Benefits from strict on-device cache hygiene (F2 Part 1, F9) and zero idle background cost (F1).
- **Tension:** Keeping F2 Part 2 (`#632` post-take polish completion hold) inside `EngineBindings` alone vs. preserving synchronous `ASR_BIND_FAILED` delivery and `#639` Memory Saver single-heavy-model isolation (Codex Plan Review R1–R3). Resolved by narrowing this PR to Option A (F1 + F2 Part 1 + F4 + F9, all Codex-cleared) and tracking F2 Part 2 in a dedicated follow-up issue/stacked PR once sibling `PipelineBindings`/`DictationSessionCoordinator` work lands.

Consolidation: this plan consolidates engine-binding lifecycle state into one explicit 3-state machine on `EngineBindings` (removing nullable-binder conflation), consolidates incomplete EG-1 cache cleanup on `EngineCache`, and consolidates local native prompt-context refusal classification into one closed helper in `PolishService` shared across `mnn_jni.cpp` and `s1_jni.cpp`.

---

## 0. TL;DR

Fix four Codex-cleared reproducible defects from the Engines Audit across `EngineBindings`, `EngineCache`, `PolishService`, `EgOneMnnRuntime`, `EngineWarmUp`, and `mnn_jni.cpp`:
- **F1 (P0):** Replace `record.binder == null` state conflation in `EngineBindings` with an explicit 3-state lifecycle (`CONNECTING` / `RELEASING` / `SETTLED` (proposed)) so `unbind()` and `revokeAll()` defer ONLY while awaiting the first callback (`CONNECTING`/`RELEASING`) and immediately unbind+forget once `SETTLED` (connected or disconnected, stopping background `:asr`/`:polish` restarts after LMK/death and unblocking `ModelSwap`); in `EngineWarmUp`, clear only the affected flag on terminal callbacks and bind each missing engine independently in `start()`.
- **F2 Part 1 (P1):** Add entry-by-entry incomplete-file cleanup `EngineCache.clearIncompleteFiles` (proposed) invoked before `EgOneMnnRuntime`'s `StatFs` check when `!cacheBuilt(cache)` (and on failed unbuilt loads), and tighten `cacheBuilt(cache)` against symlinks. (F2 Part 2 — `#632` post-take polish completion hold — is tracked as a stacked follow-up in §13b per Codex Plan Review R1–R3 and coordinator Option A decision.)
- **F4 (P1):** Clamp `maxTokens` to `contextLimit - ids.size()` in `mnn_jni.cpp` (porting `s1_jni.cpp`'s clamp) and map the closed set of native prompt-context refusals in `PolishService` to `PolishParts.Answer.Refused` so healthy backends never set `generationFailed = true` and prior polished parts are preserved.
- **F9 (P2):** In `EgOneMnnRuntime.prepareCacheForLoad` (proposed), reserve only `KV_SCRATCH_BYTES` (proposed) when `cacheBuilt(cache)` is true (keeping `requiredEngineCacheBytes` unchanged for Settings storage diagnostics), and call `makeRoomFor(key)` before `roomForEntry()` in `mnn_jni.cpp`'s `prepareEntry()` while guarding complete-entry eviction with `roomForEntry(reclaimable)` (`reclaimableEntryBytes` (proposed)) so tight-storage loads reclaim incomplete leftovers and only evict complete prefix entries when freeing them can cover the shortfall.

Tier: MEDIUM. Proved by JVM Product Outcome + lifecycle tests (`scripts/measure-tests.sh`), native `:mnn-android:assembleDebug` CMake/NDK build, Codex code review clearance, and emulator/hardware UAT.

---

## 1. Problem

All four defects were verified against `origin/main` (`1d96cc53`):

1. **F1 (P0) — `EngineBindings.kt:53-118`, `EngineWarmUp.kt:88-109`:** `onServiceDisconnected` previously cleared the nullable binder field on `Held`, making a previously connected dead service indistinguishable from a never-yet-connected bind. `unbind()` deferred release instead of calling `unbindService()`, so Android's `BIND_AUTO_CREATE` restarted an LMK-killed idle `:asr` (reloading 488–668 MB in the background) or a timeout-killed `:polish`. Meanwhile `revokeAll()` saw the cleared binder and returned `null`, wedging `ModelSwap.exclusive()` for model updates/removals/repairs. In `EngineWarmUp`, `start()` used one combined guard (`if (speechBound || polishBound) return`), so a terminal callback on one engine left the missing engine unbound while the other stayed bound.
2. **F2 Part 1 (P1) — `EgOneMnnRuntime.kt:48-70,146-150`, `EngineCache.kt:44-63`:** When `:polish` is killed mid-build during EG-1 Micro's first-time weight cache generation, partial `.static` files (up to ~699 MB) stay in `cache` without `*sync.static` (`cacheBuilt(cache) == false`). On the next load, `EngineCache.sweepScratch()` only deletes `[0-9A-Fa-f]{16}.[kv]` files, leaving the torn `.static` bytes occupying flash while `requiredEngineCacheBytes()` demands the full `840.5 MB + 128 MiB` on top, causing false `"not enough storage for the engine cache"` failures.
3. **F4 (P1) — `mnn_jni.cpp:358-360`, `PolishService.kt:637,692,1032-1035`:** `Java_com_envi_wispr_mnn_MnnNative_generate` hard-refuses `ids.size() + maxTokens > contextLimit` instead of clamping `maxTokens` to the remaining context room (unlike `s1_jni.cpp:425-427`). On dense/non-Latin 500–700 char sentences where `ids.size()` is ~1,250–1,650 and `EGOneNamedLanguagePromptBuilder.maxOutputTokens` requests 904, generation fails despite 400–800 free context tokens. Furthermore, `PolishService.generatePart()` treats every `"ERROR:"` string — including `"ERROR: prompt exceeds context"` and `"ERROR: S1 prompt exceeds the mobile context limit"` — as `Answer.Failed(LOCAL_FAILED)`, discarding earlier polished parts and setting `generationFailed = true` which disqualifies the healthy backend in `ProcessingQualification`.
4. **F9 (P2) — `mnn_jni.cpp:271-277`, `EgOneMnnRuntime.kt:65-71,137-150`:** Two coupled gates block prefix recovery on tight storage (151–175 MB free): (a) on cold start with already-built weights, `EgOneMnnRuntime.load()` checks `requiredEngineCacheBytes(cache) + MARGIN_BYTES` (`175,745,798` bytes = 128 MiB margin + 24.75 MB prefix + 16 MiB scratch), failing in Kotlin before MNN even opens so native prefix reuse or eviction can never run; (b) inside `mnn_jni.cpp`, `prepareEntry(key)` calls `roomForEntry()` before `makeRoomFor(key)`, so even on a warm process 4 prefix entries (~99 MB) or an incomplete ~24.7 MB leftover are not evicted before `statvfs` rejects the write with `Entry::REFUSED` -> `"ERROR: prefix session failed"` (`LOCAL_FAILED`).

---

## 2. Goals & non-goals

### 2.1 Goals
- `EngineBindings` distinguishes `CONNECTING`, `RELEASING`, and `SETTLED` atomically; `unbind()` and `revokeAll()` defer only while awaiting the first callback and immediately unbind+forget once connected or disconnected (`SETTLED`).
- `EngineWarmUp` clears only the affected flag and cancels polish `warming` on terminal callbacks (`onBindingDied`/`onNullBinding`), retains Android's reconnect path on non-terminal `onServiceDisconnected` (cancelling stale polish `warming`), and binds missing engines independently in `start()`.
- `EngineCache.clearIncompleteFiles` (proposed) deletes incomplete non-prefix regular files entry-by-entry (never following symlinks, never recursive delete) before `EgOneMnnRuntime`'s `StatFs` check whenever `!cacheBuilt(cache)` and after a failed unbuilt load.
- `mnn_jni.cpp` clamps `maxTokens` to remaining context room (`contextLimit - ids.size()`) and only refuses when zero output room remains; `PolishService` maps the closed set of native prompt-context refusals to `PolishParts.Answer.Refused` so prior polished parts stay intact and `generationFailed` stays `false`.
- `EgOneMnnRuntime.load()` reserves only `KV_SCRATCH_BYTES` (proposed) (`+ MARGIN_BYTES`) when `cacheBuilt(cache)` is true (leaving `requiredEngineCacheBytes` intact for Settings diagnostics), and `mnn_jni.cpp`'s `prepareEntry()` evicts via `makeRoomFor(key)` before checking `roomForEntry()` while preserving complete prefix entries whenever freeing them still cannot meet the space floor.

### 2.2 Non-goals
- Do NOT touch `ModelDeliveryWorker.kt`, `ModelDelivery.kt`, `ModelDeliveryUi.kt`, `ModelDeliveryNotification.kt`, `DictationSessionCoordinator.kt`, `PipelineBindings.kt`, `ModelBootstrapApplication.kt`, `TakePolishController.kt`, `IPolishService.aidl`, or `providers/` (owned by sibling swarm PRs or outside scope).
- F2 Part 2 (`#632` post-take polish completion hold across take end) is deliberately split out into a tracked follow-up issue/stacked PR (§13b) so it can wire cleanly into `DictationSessionCoordinator` / `PipelineBindings` after `@fix-heart-session` merges without breaking synchronous `ASR_BIND_FAILED` or Memory Saver isolation.
- Do NOT alter `PolishService.onDestroy()`'s `#344` kill invariant (`mustKillEngineOnDestroy`).
- Do NOT change `S1GenieXRuntime.kt`, `S1PortableRuntime.kt`, or `MnnNative.kt`.

---

## 2.5 Grounding brief — MANDATORY before §3

### 1. Trace producer -> owner -> consumer, end to end

- **F1 (`EngineBindings` + `EngineWarmUp` lifecycle):**
  - Producers of `EngineBindings.bind` / `unbind`: `SpeechModelKeepAlive.kt:173-188` (`SPEECH`), `PipelineBindings.kt:108-127` (`SPEECH`, `POLISH`), `EngineWarmUp.kt:90-109` (`SPEECH`, `POLISH`), `ProcessingCheckClient.kt:61,106,115,125,136` (`POLISH`), `DictionaryUseWarmup.kt:49,60` (`DICTIONARY`), `DictionaryJudgeClient.kt:153,172` (`DICTIONARY`, `DICTIONARY_EDIT`). Verified by `/usr/bin/grep -rn "EngineBindings" app/src/main/java/com/envi/wispr/`.
  - Owner: `EngineBindings` (`app/src/main/java/com/envi/wispr/models/EngineBindings.kt:19-120`), guarded by `ModelSwapGate.main` (`ModelSwapGate.kt:17-58`).
  - Consumer of `revokeAll`: `ModelSwap.exclusive` (`ModelSwap.kt:30-46`), invoked by `ModelDeliveryWorker.guardedSwap`.
  - Interception proof: Every main-process bind to `:asr` and `:polish` flows through `EngineBindings.bind` (enforced by `ModelSwapGateTest.everyEngineBindAndFolderWriteGoesThroughTheSwap`).
- **F2 Part 1 & F9 (EG-1 cache recovery + cold-start storage gate + native prefix eviction):**
  - Cache producer: `EgOneMnnRuntime.load` (`EgOneMnnRuntime.kt:44-81`) passes `cache.path` (`EngineCache.folder(context, ModelManifest.eg1Micro, MNN_VERSION)`) as `tmp_path` to `MnnNative.loadModel` (`mnn_jni.cpp:336`). MNN writes `.static` files and completes with `<prefix>sync.static` (`third_party/MNN/source/backend/cpu/CPUBackend.cpp:300`).
  - Cache consumers: `EgOneMnnRuntime.cacheBuilt` (`EgOneMnnRuntime.kt:146`), `EgOneMnnRuntime.requiredEngineCacheBytes` (`EgOneMnnRuntime.kt:149`, read by `SettingsPages.kt:458` and `ReadinessDiagnosticsTest.kt:271`), `EngineCache.remainingBytes` (`EngineCache.kt:44`, read by `ModelDeliveryWorker.kt:128,148` and `SettingsPages.kt:454,462`), and `DictionaryMicroJudge.kt:81,117` (calls `EgOneMnnRuntime.cacheBuilt`).
  - Prefix cache path: `Java_com_envi_wispr_mnn_MnnNative_generate` / `Java_com_envi_wispr_mnn_MnnNative_warmPrefix` -> `prefixSession` (`mnn_jni.cpp:308`) -> `prepareEntry` (`mnn_jni.cpp:292-298`) -> `makeRoomFor` (`mnn_jni.cpp:254`) and `roomForEntry` (`mnn_jni.cpp:231`).
- **F4 (`mnn_jni.cpp` clamping + `PolishService` error classification):**
  - Prompt producer: `PolishParts.split` (`PolishParts.kt:42,57`) -> `PolishService.promptFor` (`PolishService.kt:994-1010`) -> `EGOneNamedLanguagePromptBuilder.maxOutputTokens` (`EGOneNamedLanguagePromptBuilder.kt:80-85`) or `S1PromptBuilder.maxOutputTokens` (`S1PromptBuilder.kt:33-38`) -> `PolishService.generatePart` (`PolishService.kt:1015-1042`) -> `EgOneMnnRuntime.generate` (`EgOneMnnRuntime.kt:95-121`) -> `MnnNative.generate` (`mnn_jni.cpp:348-397`).
  - Failure consumer: `PolishService.generatePart` -> `PolishParts.polish` (`PolishParts.kt:116-139`) -> `PolishService.polishWithS1` (`PolishService.kt:981-989`) -> `PolishService.run` (`PolishService.kt:637,692`) -> `ProcessingUsage.failedBackendCodes` / `generationFailed` -> `ProviderConfigurationRepository.recordProcessing`.
  - Producer enumeration of native `"ERROR:"` strings (via `/usr/bin/grep -rn '"ERROR:' mnn-android/src/main/cpp/ llama-android/src/main/cpp/`):
    - Prompt-context refusals (exact closed set of 2): `"ERROR: prompt exceeds context"` (`mnn_jni.cpp:360`) and `"ERROR: S1 prompt exceeds the mobile context limit"` (`s1_jni.cpp:426`).
    - All other `"ERROR:"` strings are engine/load/decode/OOM/state errors and must remain `LOCAL_FAILED`.

### 2. Find the existing authority before proposing one

- **Binding registry & swap revocation:** `EngineBindings` (`EngineBindings.kt`) + `ModelSwapGate.main` (`ModelSwapGate.kt`) already own every engine binding and swap revocation; no new singleton or manager is added.
- **Entry-by-entry cache cleanup:** `EngineCache` (`EngineCache.kt:71-89`) already owns non-recursive, symlink-refusing cleanup for `model-cache/`.
- **Context token clamping:** `s1_jni.cpp:425-427` already implements clamping requested output tokens to remaining context room, and `GenerationEnd.cutOff` (`S1GenieXRuntime.kt:30`) already inspects `stopReason == "length"` when a clamped cap stops below `cap`.

### 3. Read prior attempts and live direction

- `#108` (`ModelSwapGate`, `EngineBindings`): established atomic swap gate + binding revocation; `EngineBindingsTest` only tested `CONNECTING` deferral and `onNullBinding`, missing `onServiceConnected -> onServiceDisconnected`.
- `#531` (EG-1 Micro on MNN): established `EngineCache` (weight cache + `prefix/`), `EgOneMnnRuntime.cacheBuilt`, and `mnn_jni.cpp` prefix sessions.
- `#559` (`localTimeoutUsage`): established that non-engine-failure stops must not strike qualified routes (`LocalTimeoutQualificationTest`).
- `#641` (`PolishParts`): splits long text into parts up to 700 chars for EG-1 and 1,000 for S1-mini; refused parts keep cleaned words while preserving earlier accepted parts.

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

- **Main thread vs. worker/binder threads on `EngineBindings`:** `onServiceConnected`/`Disconnected` run on main, `ProcessingCheckClient.finish` can call `unbind()` on a binder thread, and `ModelSwap.exclusive` calls `revokeAll()` on a WorkManager background thread. Transitions on `record.state` must be synchronized under `synchronized(record)`, with `observed.add(binder)` happening BEFORE `state = SETTLED` so `revokeAll()` never sees a `SETTLED` record whose binder is missing from `observed`, and `RELEASING` stays `RELEASING` until `forget()` removes it so `revokeAll()` never spuriously fires `onRevoked()`.
- **Cold-start storage boundary vs. native prefix eviction:** With built weights (`cacheBuilt(cache) == true`), `EgOneMnnRuntime.load()` writes no weights (at most `KV_SCRATCH_BYTES` = 16 MiB) while `mnn_jni.cpp`'s `prepareEntry()` owns prefix reuse (`entryTrusted`), eviction (`makeRoomFor`), and the final `roomForEntry()` (`175,745,798` bytes) check. Reserving `PREFIX_AND_SCRATCH_BYTES` inside `EgOneMnnRuntime.load()` blocked cold-start loads below `175,745,798` bytes before `prepareEntry()` could evict. Returning `KV_SCRATCH_BYTES` from `prepareCacheForLoad` (proposed) while keeping `requiredEngineCacheBytes` unchanged for Settings `ReadinessDiagnostics` UI warning lets cold-start loads reach native eviction cleanly while preserving the 128 MiB + 16 MiB scratch floor; in `makeRoomFor`, checking `roomForEntry(reclaimable)` before evicting complete entries ensures a failed warm-up or tight-storage build never deletes a reusable prefix entry when freeing it would still fail `roomForEntry()`.
- **Symlink / recursive-delete boundary:** `EngineCache.clearIncompleteFiles` (proposed) must inspect `Files.isSymbolicLink` per entry, delete only direct regular files, preserve `PREFIX_FOLDER`, and fail closed (`false`) on any symlink or unexpected directory (`RULE: never-unattended-recursive-delete`).
- **Signed/unsigned boundary in C++:** `mnn_jni.cpp` receives `jint contextLimit` and `jint maxTokens` alongside `size_t ids.size()`; checking `contextLimit <= 0 || ids.size() >= static_cast<size_t>(contextLimit)` before subtracting avoids signed overflow and unsigned underflow.

### 5. Prove the high-risk premises

- `EngineDeadlineTest.kt:91-112` asserts exact source substrings in `PolishService.kt` (`mustKillEngineOnDestroy`, `modelLoading = activeModelLoads.decrementAndGet() > 0`, `deadline.arm(MODEL_LOAD_DEADLINE_MS)`, `finishWarm()`). Verified by reading `EngineDeadlineTest.kt:1-342`.
- `WarmUpOffMainTest.kt:79-103` and `OnboardingWiringTest.kt:42-55` assert exact substrings in `PolishService.kt` and `EngineWarmUp.kt` (`EngineBindings.bind(context, EngineBindings.Engine.SPEECH, speech, Context.BIND_AUTO_CREATE)`, `EngineBindings.bind(context, EngineBindings.Engine.POLISH, polish, Context.BIND_AUTO_CREATE)`, `if (speechBound) EngineBindings.unbind(speech)`, `if (wasPolishBound) EngineBindings.unbind(polish)`). Verified by reading both test files.
- `ModelSwapGateTest.kt:99-115` asserts no `bindService(Intent(...(AsrService|PolishService)::class` exists outside `EngineBindings.kt` and `EngineBindings.kt` contains `ModelSwapGate.main.ifOpen {`. Verified by reading `ModelSwapGateTest.kt:1-119`.
- `ReadinessDiagnosticsTest.kt:265-296` asserts `EgOneMnnRuntime.requiredEngineCacheBytes(builtCacheDir)` returns `41,528,070` (`PREFIX_AND_SCRATCH_BYTES`). Verified by reading `ReadinessDiagnosticsTest.kt:250-307`.
- `third_party/MNN/source/backend/cpu/CPUBackend.cpp:289-307` confirms MNN treats `<prefix>sync.static` as its sole completion marker for `useCachedMmap`. Verified by reading `CPUBackend.cpp:280-340`.

---

## 3. Design

### F1 — Explicit 3-State Lifecycle on `EngineBindings.Held` + `EngineWarmUp` Independent Rebind
- In `EngineBindings.kt`:
  - Delete the unread nullable binder field and fold the old deferred-release boolean into one explicit 3-state enum `private enum class State { CONNECTING, RELEASING, SETTLED }` (proposed) with `@Volatile var state: State = State.CONNECTING` on `Held` (`observed` remains the sole owner of binder tracking for model swaps).
  - In `wrapper.onServiceConnected`: add `binder` to `observed` BEFORE updating `record` under `synchronized(record)`: if `record.state == State.RELEASING`, keep `RELEASING` and call `forget(connection, record)` without notifying `connection`; otherwise set `record.state = State.SETTLED` and notify `connection.onServiceConnected(name, binder)` only if `held[connection] === record`.
  - In `wrapper.onServiceDisconnected`: under `synchronized(record)`, if `record.state == State.RELEASING`, call `forget(connection, record)` without notifying; otherwise set `record.state = State.SETTLED` and notify `connection.onServiceDisconnected(name)` only if `held[connection] === record`.
  - In `wrapper.onBindingDied` / `onNullBinding`: read `val notify = synchronized(record) { record.state != State.RELEASING }`, call `forget(connection, record)`, and notify `connection` only when removed and `notify`.
  - In `unbind(connection)`: under `synchronized(record)`, transition `CONNECTING -> RELEASING` (deferring) and keep `RELEASING` deferred; on `SETTLED` (connected or disconnected), immediately call `forget(connection, record)` (`held.remove(connection, record)` + `context.unbindService(record.wrapper)`).
  - In `revokeAll(post)`: return `null` ONLY when `held.values.any { it.state != State.SETTLED }`. Otherwise remove all `SETTLED` records from `held` (both connected and disconnected), call `context.unbindService(record.wrapper)`, post `record.onRevoked()`, prune dead binders from `observed`, and return `observed.toList()`.
- In `EngineWarmUp.kt`:
  - Override `onBindingDied` and `onNullBinding` on `speech` (clearing `speechBound = false`) and on `polish` (clearing `polishBound = false`, cancelling `warming`, setting `warming = null`).
  - In `polish.onServiceDisconnected`, cancel `warming` and set `warming = null` while keeping `polishBound = true` so Android's reconnect path remains intact while setup stays on screen.
  - In `start()`, replace the combined `if (speechBound || polishBound) return` with independent `if (!speechBound)` and `if (!polishBound)` guards so a terminal failure on one engine re-binds only the missing engine on the next `start()`, keeping Drift Guard substrings in `OnboardingWiringTest` and `WarmUpOffMainTest` intact.

### F2 Part 1 & F9 — Torn EG-1 Micro Cache Cleanup + Cold-Start Storage Floor + Native Eviction Order
- In `EngineCache.kt`:
  - Add `fun clearIncompleteFiles(cacheFolder: File): Boolean` (proposed): if `!cacheFolder.isDirectory || Files.isSymbolicLink(cacheFolder.toPath())` return `!cacheFolder.exists()`. Otherwise iterate direct entries (`cacheFolder.listFiles().orEmpty()`): refuse symlinks (`clean = false`), delete regular files individually (`entry.delete() && clean`), leave `PREFIX_FOLDER` directory intact, and refuse any other subdirectory (`clean = false`).
- In `EgOneMnnRuntime.kt`:
  - Tighten `cacheBuilt(cache)` to also require `!Files.isSymbolicLink(it.toPath())`.
  - Add `internal const val KV_SCRATCH_BYTES = 16_777_216L` (proposed) and `internal fun prepareCacheForLoad(cache: File): Long` (proposed), keeping `requiredEngineCacheBytes(cache)` unchanged for `SettingsPages.kt:458` / `ReadinessDiagnosticsTest.kt:271`. In one `cacheBuilt(cache)` check, `prepareCacheForLoad(cache)` returns `KV_SCRATCH_BYTES` if built; otherwise calls `check(EngineCache.clearIncompleteFiles(cache))` and returns `ModelManifest.eg1Micro.engineCacheBytes`.
  - In `EgOneMnnRuntime.load()`, right after `cache.mkdirs()` / writable checks, call `val needed = prepareCacheForLoad(cache)` and check `StatFs(cache.path).availableBytes >= needed + MARGIN_BYTES`. Also, if `MnnNative.loadModel` returns a non-empty error or throws while `!cacheBuilt(cache)`, best-effort call `EngineCache.clearIncompleteFiles(cache)` before failing so an interrupted build leaves no torn `.static` files behind.
- In `mnn_jni.cpp:229-290` (`roomForEntry`, `reclaimableEntryBytes` (proposed), `makeRoomFor`, `prepareEntry`):
  - Swap `makeRoomFor(key)` ahead of `roomForEntry()` in `prepareEntry()` so incomplete leftovers are always reclaimed early and eviction can run before `statvfs` rejects a build.
  - Extend `roomForEntry(uint64_t reclaimable = 0)` and add `reclaimableEntryBytes(key)` (using `lstat`, regular single-link `st_blocks * 512` accounting) so `makeRoomFor()` refuses to unlink complete prefix entries when freeing the entries scheduled for eviction would still leave less than `ENTRY_BYTES + SCRATCH_BYTES + MARGIN_BYTES`, while preserving the post-deletion `roomForEntry()` check in `prepareEntry()`.

### F4 — `mnn_jni.cpp` Output Token Clamping + `PolishService` Prompt-Context Refusal Classification
- In `mnn_jni.cpp:355-390` (`Java_com_envi_wispr_mnn_MnnNative_generate`):
  - Check `if (contextLimit <= 0 || ids.size() >= static_cast<size_t>(contextLimit)) return toJava(env, "ERROR: prompt exceeds context");`.
  - Compute `effectiveMaxTokens` (proposed) as `static_cast<int32_t>(std::min<size_t>(static_cast<size_t>(maxTokens), static_cast<size_t>(contextLimit) - ids.size()))`.
  - Bound the decode loop with `if (context->gen_seq_len >= effectiveMaxTokens) { end = END_CAP; break; }`.
- In `PolishService.kt`:
  - Add closed set `PROMPT_CONTEXT_REFUSALS` (proposed) (`"ERROR: prompt exceeds context"`, `"ERROR: S1 prompt exceeds the mobile context limit"`) and pure helper `internal fun classifyLocalGenerationOutput(part: String, output: String, end: GenerationEnd?): PolishParts.Answer` (proposed):
    - If `output in PROMPT_CONTEXT_REFUSALS`, return `PolishParts.Answer.Refused("prompt exceeds context")`.
    - Else if `output.startsWith("ERROR:")`, return `PolishParts.Answer.Failed(PolishReason.LOCAL_FAILED)`.
    - Else strip `</think>` and delegate to `PolishParts.judge(part, cleaned, end)`.
  - Call `classifyLocalGenerationOutput` from `generatePart()`, logging `"S1 generation failed"` for `Failed(LOCAL_FAILED)` and `"Rejected unsafe S1 output: ${answer.why}"` for `Refused`.

## 3b. MANDATORY for placement-affecting plans — ownership justification

- **3-state binding lifecycle lives on `EngineBindings` (`models/EngineBindings.kt`)** because `EngineBindings` is the sole main-process registry for every engine binding and the sole target of `ModelSwap.exclusive()` -> `EngineBindings.revokeAll()`; the alternative was handling disconnected retries per caller (`SpeechModelKeepAlive`, `PipelineBindings`, `EngineWarmUp`, `ProcessingCheckClient`), which would leave `revokeAll()` broken and duplicate state across 6 callers.
- **Incomplete cache file cleanup lives on `EngineCache` (`models/EngineCache.kt`)** because `EngineCache` already owns all non-recursive, symlink-safe deletions under `model-cache/`; the alternative was deleting files inside `EgOneMnnRuntime`, duplicating filesystem safety rules.
- **Prompt-context refusal classification lives on `PolishService` (`polish/PolishService.kt`)** because `PolishService.generatePart()` is the single consumer of both `EgOneMnnRuntime` and `S1PortableRuntime` `"ERROR:"` strings; the alternative was changing `S1Runtime` return types across all three runtimes outside our owned files.

---

## 4. MANDATORY — contract deltas

| Type / Function | Semantic contract delta |
|---|---|
| `EngineBindings.Held` (`State` (proposed)) | Explicit 3-state machine (`CONNECTING`, `RELEASING`, `SETTLED`) replaces nullable-binder inference and the old deferred-release boolean. Only `CONNECTING`/`RELEASING` defer `unbind()` and cause `revokeAll()` to return `null`. |
| `EngineBindings.unbind` | Unchanged signature. Immediately unbinds+forgets on `SETTLED` (connected or disconnected); transitions `CONNECTING -> RELEASING` only while awaiting the first callback. |
| `EngineBindings.revokeAll` | Returns `null` only while any `held` record is `!= SETTLED`; revokes all `SETTLED` records (connected and disconnected) immediately. |
| `EngineWarmUp` | Clears affected binding flag on `onBindingDied`/`onNullBinding`, cancels stale `warming` on `polish.onServiceDisconnected` while keeping reconnect alive, and binds missing engines independently in `start()`. |
| `EngineCache.clearIncompleteFiles` (proposed) | Deletes direct regular non-symlink files inside a cache folder while preserving `PREFIX_FOLDER`; returns `false` without following links or deleting unknown directories. |
| `EgOneMnnRuntime.cacheBuilt` | Additionally excludes symlinks named `*sync.static`. |
| `EgOneMnnRuntime.prepareCacheForLoad` (proposed) | Single `cacheBuilt(cache)` check: returns `KV_SCRATCH_BYTES` (16 MiB) when built so cold-start reaches `mnn_jni.cpp`'s `prepareEntry()` eviction; otherwise reclaims incomplete non-prefix files via `EngineCache.clearIncompleteFiles` and returns full `engineCacheBytes`. `requiredEngineCacheBytes` stays unchanged for Settings diagnostics. |
| `EgOneMnnRuntime.load` | Calls `prepareCacheForLoad(cache)` before `StatFs` (and cleans incomplete files on failed unbuilt loads), checking `needed + MARGIN_BYTES`. |
| `PolishService.classifyLocalGenerationOutput` (proposed) | Maps exact native prompt-context refusals to `PolishParts.Answer.Refused("prompt exceeds context")` (`generationFailed = false`), keeping all other `"ERROR:"` outputs as `Answer.Failed(LOCAL_FAILED)`. |
| `mnn_jni.cpp` `prepareEntry` / `makeRoomFor` | Evicts via `makeRoomFor(key)` before `roomForEntry()` checks `statvfs`; refuses to unlink complete prefix entries if `reclaimableEntryBytes` (proposed) still cannot satisfy `roomForEntry(reclaimable)`. |
| `mnn_jni.cpp` `Java_com_envi_wispr_mnn_MnnNative_generate` | Clamps output decode cap to `min(maxTokens, contextLimit - ids.size())` and refuses only when `contextLimit <= 0 || ids.size() >= contextLimit`. |

---

## 5. MANDATORY — end-to-end state and lifecycle audit

| Lifecycle / Edge Class | Enumerated Population & Handling |
|---|---|
| **Process death (`:asr`, `:polish`, `:dictionary`, `:dictionaryEdit`)** | Enumerated all 4 `EngineBindings.Engine` entries. Once `SETTLED` (including after `onServiceDisconnected`), `unbind()` (`SpeechModelKeepAlive.kt:184`, `PipelineBindings.kt:120-121`, `EngineWarmUp.kt:107-108`, `ProcessingCheckClient.kt:115`) and `revokeAll()` (`ModelSwap.kt:36`) unbind immediately without restarting the dead process. |
| **Interrupted (`ModelSwap` during bind/disconnect)** | `ModelSwap.exclusive()` (`ModelSwap.kt:30-46`) closes `ModelSwapGate.main` then calls `EngineBindings.revokeAll()`. Only `CONNECTING`/`RELEASING` records return `null`; `SETTLED` (connected and disconnected) records revoke immediately. |
| **Deleted / Torn on-disk files** | Enumerated `EngineCache` folders: torn `.static` files without `*sync.static` are deleted entry-by-entry by `EngineCache.clearIncompleteFiles` (proposed) before `StatFs` (and after failed unbuilt loads); torn `prefix/` entries are deleted by `mnn_jni.cpp` `removeEntry`/`makeRoomFor` before `roomForEntry()`, while complete prefix entries are preserved if unlinking them still cannot satisfy `roomForEntry(reclaimable)`. |
| **Mutated / Concurrent** | Enumerated concurrent threads on `EngineBindings`: main thread (`onServiceConnected`/`Disconnected`, `unbind`), binder thread (`ProcessingCheckClient.finish`), WorkManager thread (`ModelSwap.exclusive` -> `revokeAll`). `record.state` transitions are synchronized under `synchronized(record)`, `observed.add(binder)` precedes `state = State.SETTLED` so `revokeAll()` never misses a connected binder, and `RELEASING` stays `RELEASING` until `forget()` removes it so `revokeAll()` never fires `onRevoked()` on an already-unbound record. |
| **Absent (fail open or closed?)** | Missing `*sync.static` fails CLOSED on partial files (deletes incomplete files before `StatFs`; refuses load if `clearIncompleteFiles` returns `false`). Zero remaining context tokens in `mnn_jni.cpp` refuses cleanly (`END_REFUSED`), and `PolishService` fails OPEN to the last good deterministic/partial text. |
| **Stale completion / late callback** | Late `onServiceConnected` or `onServiceDisconnected` after `forget` sees `held[connection] !== record` and drops notification; `onBindingDied`/`onNullBinding` only notifies when `forget` actually removed the live record and `record.state != State.RELEASING`. |

---

## 6. MANDATORY — downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| `EngineBindings` 3-state `DISCONNECTED` unbind | `SpeechModelKeepAlive.kt:184` | Defers `unbindService()` on LMK kill -> `:asr` restarts in background | Immediately unbinds `:asr`, no background restart | No (uses `EngineBindings.unbind`) | `EngineBindingsTest` |
| `EngineBindings` 3-state `DISCONNECTED` revoke | `ModelSwap.kt:36` (`ModelDeliveryWorker`) | `revokeAll()` returns `null` -> swap stalls / re-hash loop | `revokeAll()` unbinds dead record, returns `observed`, and notifies `onRevoked` once | No (uses `EngineBindings.revokeAll`) | `EngineBindingsTest` |
| `EngineBindings` `DISCONNECTED` + `EngineWarmUp` terminal flags | `EngineWarmUp.kt:88-109` | Dead `polish` stayed in `held`; `start()` skipped missing engine while other was bound | `stop()` removes record; terminal callbacks clear affected flag; `start()` binds each missing engine independently | Yes (`EngineWarmUp.kt`) | `EngineBindingsTest`, `EngineWarmUpTest` (proposed), `WarmUpOffMainTest`, `OnboardingWiringTest` |
| `EngineCache.clearIncompleteFiles` (proposed) + `prepareCacheForLoad` (proposed) | `EgOneMnnRuntime.kt:60-71` | Torn `.static` files survive and fail `StatFs`; built cache requires 175.7 MB before native eviction runs | Cleans incomplete non-prefix files before `StatFs`; built cache checks `KV_SCRATCH_BYTES + MARGIN_BYTES` (151 MB) so native `prepareEntry()` runs eviction | Yes (`EngineCache.kt`, `EgOneMnnRuntime.kt`) | `EngineCacheTest`, `EgOneMnnRuntimeTest` (proposed) |
| `EgOneMnnRuntime.cacheBuilt` symlink guard | `SettingsPages.kt:458`, `DictionaryMicroJudge.kt:81,117`, `ReadinessDiagnosticsTest.kt:271` | Checks `it.isFile && it.name.endsWith("sync.static")` | Rejects symlink `*sync.static`; real files and `requiredEngineCacheBytes` unchanged | No | `EgOneMnnRuntimeTest` (proposed), `ReadinessDiagnosticsTest` |
| `mnn_jni.cpp` clamped `maxTokens` + `prepareEntry` order | `EgOneMnnRuntime.kt:95-121` | Refuses `ids + maxTokens > contextLimit`; refuses prefix on tight storage | Clamps to remaining context; evicts before `statvfs` | Yes (`mnn_jni.cpp`) | `:mnn-android:assembleDebug`, `MnnNativeDeviceTest`, `PolishServiceRefusalTest` (proposed) |
| `PolishService.classifyLocalGenerationOutput` (proposed) | `PolishService.kt:637,692,1025-1042` -> `ProviderConfigurationRepository.recordProcessing` | Prompt-context error aborts multi-part take & sets `generationFailed = true` | Refuses only that part; `generationFailed = false`; real errors stay `LOCAL_FAILED` | Yes (`PolishService.kt`) | `PolishServiceRefusalTest` (proposed), `LocalTimeoutQualificationTest` |

---

## 7. MANDATORY — failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| `:asr` or `:polish` killed by LMK or timeout | OS LMK / `PolishService.endProcess` | `SpeechModelKeepAlive`, `PipelineBindings`, `EngineWarmUp`, `ModelSwap` | Idle phone stays quiet; next take cold-starts normally; model updates proceed | Unchanged | Next take or model swap runs cleanly |
| Torn EG-1 weight cache without `*sync.static` | Previous `:polish` crash/kill mid-build | `EgOneMnnRuntime.load` | Partial files reclaimed before `StatFs`; cache rebuilds cleanly (no false low-storage failure) | Clean rebuilt cache ending in `*sync.static` | Automatic on load |
| Non-Latin / dense 500–700 char sentence on EG-1 Micro (`ids + maxTokens > 2048` with `ids < 2048`) | `mnn_jni.cpp` `Java_com_envi_wispr_mnn_MnnNative_generate` | `EgOneMnnRuntime` -> `PolishService` | Polished text (clamped within remaining tokens); if clamped cap hits `END_CAP`, `PolishParts.judge` keeps cleaned text for that part only | Backend stays qualified (`generationFailed = false`) | Automatic per take |
| True over-context part (`ids >= 2048` on EG-1 or S1 portable) | `mnn_jni.cpp:360` / `s1_jni.cpp:426` | `PolishService.generatePart` | Other parts in multi-part take stay polished; oversized part falls back to deterministic cleaned text (no new user copy) | Backend stays qualified (`generationFailed = false`) | Automatic per take |
| Tight storage (151–175 MB free) with 4 prefix entries / incomplete leftover | `EgOneMnnRuntime.load` + `mnn_jni.cpp` `prepareEntry` | `Java_com_envi_wispr_mnn_MnnNative_generate` / `Java_com_envi_wispr_mnn_MnnNative_warmPrefix` | Cold-start enters MNN; prefix entry builds after evicting oldest/incomplete entry; take polishes normally | At most 4 valid prefix entries in `prefix/` | Automatic per take |

---

## 8. MANDATORY — caller-visible signals audit

- `EngineBindings.revokeAll` returning `null` vs. `List<IBinder>`: `null` signals `ModelSwap.exclusive()` to defer until a `CONNECTING` bind resolves. Previously `DISCONNECTED` falsely produced `null`; now ONLY `CONNECTING` produces `null`.
- `ProcessingUsage.generationFailed` / `failedBackendCodes`: remains `false` / omits `attemptedBackend` for prompt-context refusals (`OUTPUT_REJECTED` / per-part `Refused`), and remains `true` / includes `attemptedBackend` for genuine `"ERROR:"` engine failures (`LOCAL_FAILED`).
- `EgOneMnnRuntime.cacheBuilt(cache)`: presence of a regular non-symlink `*sync.static` file signals the weight cache is complete.

---

## 9. MANDATORY — fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Prompt exceeds context on one part of a multi-part take | `part.text` (deterministic cleaned words) | `PolishParts.polish` (`PolishParts.kt:127,151`) | Already cleaned by deterministic pipeline + vocabulary restore before local polish (`FACT: heart-and-limbs`) | `Answer.Refused` keeps cleaned `part.text` while keeping other `Answer.Accepted` parts | If `accepted == 0`, returns `Result.Failed(OUTPUT_REJECTED)` -> full cleaned text | `PolishService.run` -> `TakePolishController` |
| Torn EG-1 weight cache (`!cacheBuilt`) | Delete direct non-prefix regular files via `EngineCache.clearIncompleteFiles` (proposed) | `EngineCache` | MNN only trusts a cache with `*sync.static` (`CPUBackend.cpp:300`) | `clearIncompleteFiles(cache) == true` and `StatFs.availableBytes >= needed + MARGIN_BYTES` | Fail load cleanly -> deterministic cleaned fallback | `EgOneMnnRuntime.load` -> `PolishService` |

---

## 10. File-by-file changes

Production files (strictly within exclusive ownership):
- `app/src/main/java/com/envi/wispr/models/EngineBindings.kt`: remove the unread binder field and deferred-release boolean in favor of a single 3-state `CONNECTING`/`RELEASING`/`SETTLED` enum on `Held`, synchronized transitions, `observed.add` before `SETTLED`, immediate unbind+forget on `SETTLED` (connected and disconnected), non-blocking `revokeAll()` on `SETTLED`.
- `app/src/main/java/com/envi/wispr/models/EngineCache.kt`: add `clearIncompleteFiles(cacheFolder: File): Boolean` (proposed) deleting direct regular non-symlink files while preserving `PREFIX_FOLDER` and failing closed on links/unexpected directories.
- `app/src/main/java/com/envi/wispr/polish/PolishService.kt`: add `PROMPT_CONTEXT_REFUSALS` (proposed) and `classifyLocalGenerationOutput` (proposed) in `generatePart()` so prompt-context refusals return `Answer.Refused` with `generationFailed = false`.
- `app/src/main/java/com/envi/wispr/polish/EgOneMnnRuntime.kt`: tighten `cacheBuilt` against symlinks; add `KV_SCRATCH_BYTES` (proposed) + single-check `prepareCacheForLoad(cache)` (proposed) for `load()`'s `StatFs` gate and incomplete-file cleanup (plus cleanup on failed unbuilt loads), while keeping `requiredEngineCacheBytes(cache)` intact for Settings diagnostics.
- `app/src/main/java/com/envi/wispr/ui/EngineWarmUp.kt`: clear affected `speechBound`/`polishBound` on `onBindingDied`/`onNullBinding`, cancel stale `warming` on `polish.onServiceDisconnected` (keeping reconnect alive), and bind missing engines independently in `start()` while preserving Drift Guard shape.
- `mnn-android/src/main/cpp/mnn_jni.cpp`: swap `makeRoomFor(key)` ahead of `roomForEntry()` in `prepareEntry()` and guard complete-entry eviction in `makeRoomFor()` with `roomForEntry(reclaimable)` via `reclaimableEntryBytes` (proposed) (F9), and clamp `effectiveMaxTokens` to `min(maxTokens, contextLimit - ids.size())` in `Java_com_envi_wispr_mnn_MnnNative_generate` (F4).

Test & plan files:
- `app/src/test/java/com/envi/wispr/models/EngineBindingsTest.kt`: separate F1 cases for explicit `unbind` after `DISCONNECTED` AND direct `revokeAll()` on a still-registered `DISCONNECTED` record (asserting non-null binder list, 1 platform unbind, and 1 `onRevoked` callback), plus `onBindingDied` after `CONNECTED` and late callback suppression after `forget`.
- `app/src/test/java/com/envi/wispr/ui/EngineWarmUpTest.kt` (proposed): verify `onBindingDied` and `onNullBinding` on speech alone or polish alone leave the surviving engine bound and the next `start()` binds ONLY the missing engine, non-terminal `onServiceDisconnected` retains binding for Android reconnect, and `stop()` + `start()` rebinds cleanly after disconnect.
- `app/src/test/java/com/envi/wispr/models/EngineCacheTest.kt`: add `clearIncompleteFiles` tests (clears partial `.static`, preserves `prefix/`, refuses symlinks and nested dirs).
- `app/src/test/java/com/envi/wispr/polish/EgOneMnnRuntimeTest.kt` (proposed): test `cacheBuilt` (with/without `*sync.static`, symlink refusal), `requiredEngineCacheBytes` (unchanged for Settings diagnostics) vs `prepareCacheForLoad` (`KV_SCRATCH_BYTES` when built so cold-start reaches native `prepareEntry()`), and pre-`StatFs` incomplete-cache cleanup freeing torn bytes.
- `app/src/test/java/com/envi/wispr/polish/PolishServiceRefusalTest.kt` (proposed): test `classifyLocalGenerationOutput` (MNN & S1 prompt-context refusals -> `Answer.Refused`, preserving earlier parts in `PolishParts.polish` and keeping `generationFailed == false` in `ProviderConfigurationRepository`, while genuine `"ERROR:"` failures stay `Answer.Failed(LOCAL_FAILED)`), plus `mnn_jni.cpp` contract drift guard.
- `mnn-android/src/androidTest/java/com/envi/wispr/mnn/MnnNativeDeviceTest.kt`: add device-boundary test cases for F4 (prompt tokens < `contextLimit` with `prompt + maxTokens > contextLimit` generates within remaining room and stops at `END_CAP` if consumed; zero-room prompt returns `"ERROR: prompt exceeds context"` with `END_REFUSED`).
- `docs/feature-requests/fix-2026-12-26-engine-bindings-and-polish.md`: this plan.

---

## 11. Testing

1. **Class of every new test:**
   - `EngineBindingsTest` & `EngineWarmUpTest` (proposed) additions: **Product Outcome** (when these fail, idle `:asr` restarts after LMK, model swaps stall forever, or setup leaves an engine unbound after a single-engine terminal failure).
   - `EngineCacheTest` & `EgOneMnnRuntimeTest` (proposed) additions: **Product Outcome** (when these fail, torn EG-1 partial caches cause false low-storage errors or wipe valid `prefix/` entries / follow symlinks, or cold-start tight-storage EG-1 fails before native prefix eviction can run).
   - `PolishServiceRefusalTest` (proposed) behavioral rows: **Product Outcome** (when these fail, a dense/non-Latin EG-1 or S1 sentence discards polished parts and disqualifies a healthy backend).
   - `PolishServiceRefusalTest` (proposed) `mnn_jni.cpp` shape check: **Drift Guard** (names the C++ eviction order and clamp invariant alongside the real NDK `:mnn-android:assembleDebug` compile).
   - `MnnNativeDeviceTest` F4 cases: **Product Outcome** at the native MNN boundary.
2. **What revert would turn each red?** Listed per row in §11.2.
3. **What is deliberately NOT tested in JVM tests, and why?**
   - Running a real 607 MB EG-1 Micro model on MNN JNI (`MnnNative.generate` on arm64-v8a) and real multi-process Android Binder `onServiceDisconnected` require an Android device/emulator (`:mnn-android` builds arm64-v8a native `.so` via NDK); verified by `:mnn-android:assembleDebug` build + `@uat-verifier` emulator UAT and combined S26 phone build.

### 11.1 Hardware UAT spec

- **Subsystem:** limb (`:polish`, `:asr` binding lifecycle, EG-1 Micro cache & native MNN)
- **Recipe:** Emulator UAT via `@uat-verifier` plus disposable-device / S26 combined internal build verification:
  1. **F1 (idle kill + swap):** With the idle speech hold active (`SpeechModelKeepAlive`), kill idle `:asr`, verify via `pidof com.envi.wispr:asr` that no new `:asr` service starts before the next take, and verify a Settings model removal/mutation commits cleanly without stalling.
  2. **F2 Part 1 (torn cache recovery):** Stage an incomplete EG-1 weight cache (partial `.static` file without `*sync.static`) and verify the next EG-1 load reclaims the partial files via `EngineCache.clearIncompleteFiles` before `StatFs` and builds cleanly.
  3. **F4 (clamped context + zero-room refusal):** Run `MnnNativeDeviceTest` with a fixture whose measured prompt tokens are `< 2048` while `prompt + maxTokens > 2048` (assert generation succeeds within remaining room and reports `END_CAP` if consumed) plus a zero-room fixture returning `"ERROR: prompt exceeds context"` (`END_REFUSED`), and verify at the polish boundary that a refused part preserves earlier polished parts with `generationFailed == false`.
  4. **F9 (cold-start tight-storage prefix eviction):** On a disposable device with built EG-1 weights, 4 valid prefix entries, and free space in the `151–175 MB` band (below `175,745,798` bytes before eviction, above it after 1 eviction), cold-start EG-1 and request a 5th prefix; assert the oldest entry is evicted, the 5th is published, and the take polishes.
- **Expected observation:** No `:asr` restart after kill and model removal commits; torn `.static` caches are cleaned before `StatFs`; dense EG-1 prompts clamp instead of failing, zero-room prompts preserve `generationFailed == false`, and cold-start 5th-prefix builds evict and succeed on tight storage.
- **Phone state to restore afterwards:** Restore the founder's selected polish model/Memory Saver state and remove any temporary staged test fixtures.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `EngineBindingsTest` F1 disconnected explicit `unbind()` | Product Outcome | `onServiceConnected -> onServiceDisconnected -> unbind()` calls `unbindService()` immediately and allows rebind | Checking `record.binder == null` instead of `record.state == State.CONNECTING` in `unbind()` |
| `EngineBindingsTest` F1 disconnected direct `revokeAll()` | Product Outcome | Leaving a `DISCONNECTED` record registered and calling `revokeAll()` returns non-null binder list, invokes 1 platform unbind, and notifies `onRevoked` once | Checking `it.binder == null` instead of `it.state == State.CONNECTING` in `revokeAll()` |
| `EngineWarmUpTest` (proposed) | Product Outcome | `onBindingDied`/`onNullBinding` on speech alone or polish alone clears only that flag and next `start()` binds ONLY the missing engine; non-terminal `onServiceDisconnected` retains binding; `stop()` + `start()` recovers cleanly | Keeping combined `if (speechBound || polishBound) return` or omitting terminal callbacks |
| `EngineCacheTest` `clearIncompleteFiles` | Product Outcome | Deletes direct regular files, keeps `prefix/`, refuses symlinks and unknown subdirs | Deleting `prefix/`, following symlinks, or skipping `.static` files |
| `EgOneMnnRuntimeTest` (proposed) | Product Outcome | Torn `.static` without `*sync.static` is cleared before `StatFs`; built cache stays intact; symlink `*sync.static` is ignored; `prepareCacheForLoad` returns `KV_SCRATCH_BYTES` on built cache while `requiredEngineCacheBytes` stays `PREFIX_AND_SCRATCH_BYTES` | Omitting `clearIncompleteFiles` when `!cacheBuilt(cache)`, or keeping `PREFIX_AND_SCRATCH_BYTES` on `load()`'s cold-start gate |
| `PolishServiceRefusalTest` (proposed) | Product Outcome + Drift Guard | Prompt-context refusals preserve earlier parts and keep `generationFailed == false`; real `"ERROR:"` failures still disqualify; `mnn_jni.cpp` clamps `maxTokens`, runs `makeRoomFor` before `roomForEntry`, and checks `roomForEntry(reclaimable)` before evicting complete entries | Mapping all `"ERROR:"` to `LOCAL_FAILED`, or reverting `mnn_jni.cpp` clamp/eviction/reclaimable-guard order |
| `MnnNativeDeviceTest` F4 clamp + zero-room cases | Product Outcome (device) | Native MNN generation clamps output tokens when `ids < contextLimit < ids + maxTokens` (reporting `END_CAP` if consumed) and refuses zero-room prompts with `END_REFUSED` | Reverting `effectiveMaxTokens` clamp in `mnn_jni.cpp` |
| `./gradlew :mnn-android:assembleDebug` | Build / Native Compile | `mnn_jni.cpp` compiles and links cleanly against `third_party/MNN` with NDK 29 and `applyMnnPatches` | C++ syntax/type error in `mnn_jni.cpp` |

---

## 12. Blast radius & rollback

- **Modules touched:** `:app` (`models/EngineBindings.kt`, `models/EngineCache.kt`, `polish/PolishService.kt`, `polish/EgOneMnnRuntime.kt`, `ui/EngineWarmUp.kt`, unit tests) and `:mnn-android` (`src/main/cpp/mnn_jni.cpp`, `MnnNativeDeviceTest.kt`).
- **Modules/areas deliberately NOT touched:** `ModelDelivery*`, `DictationSessionCoordinator`, `PipelineBindings`, `providers/`, `audio/`, `paste/`, `history/`, `aidl/`, `:llama-android`, `:accelerator-benchmark`.
- **Rollback:** `git revert <commit>` cleanly restores all 6 production files and their tests with zero schema, preference, or AIDL migration impact.

---

## 13. Ship criteria specific to THIS change

**Target:** Pass if `EngineBindings` unbinds disconnected (`SETTLED`) bindings immediately (`revokeAll()` non-null with 1 unbind and 1 `onRevoked`), `EngineWarmUp` independently rebinds missing engines after terminal callbacks, `EngineCache.clearIncompleteFiles` reclaims torn `.static` files before `StatFs`, `EgOneMnnRuntime.prepareCacheForLoad` reserves `KV_SCRATCH_BYTES` on built weights, `PolishService` maps prompt-context refusals with `generationFailed = false`, `:mnn-android:assembleDebug` compiles cleanly, and unit tests report 0 failures, 0 errors, 0 skipped | Verify: `./gradlew :mnn-android:assembleDebug --console=plain && scripts/measure-tests.sh`

- [ ] Disconnected `:asr`/`:polish` bindings unbind immediately and never wedge model swaps; onboarding setup independently recovers a single dead engine.
- [ ] Torn EG-1 Micro partial weight caches are cleaned entry-by-entry before storage checks.
- [ ] Dense/non-Latin EG-1 Micro prompts clamp output tokens to remaining context room, true over-context parts never disqualify a healthy backend, and tight-storage cold-start prefix builds reach native eviction and evict stale entries before checking free space.

## 13b. Known limits

- **F2 Part 2 (`#632` post-take cold-load hold across take end) deferred to a stacked follow-up PR:** Codex Plan Review R1–R3 proved that holding `:polish` alive across take teardown while preserving `#639` Memory Saver single-heavy-model isolation requires waiting off-main for confirmed `:polish` process exit before starting the next take's speech load AND wiring async bind-refusal delivery (`ASR_BIND_FAILED`) in `PipelineBindings.kt` / `DictationSessionCoordinator.kt` (currently owned by sibling PR `@fix-heart-session`). Per coordinator Option A approval (2026-12-26), this PR ships torn-cache recovery (F2 Part 1) cleanly now and tracks F2 Part 2 in a standalone GitHub follow-up issue referencing `#632` once `@fix-heart-session` merges.

## 14. Open questions

None — Option A scope approved by coordinator after Codex Plan Review R1–R3.

## 15. Related

- Engines Audit: `/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/12/20261226-123823-android-5h-swarm-sprint-ac86/audit/engines-audit.md` (F1, F2, F4, F9)
- Related prior issues/plans: `#37`, `#108`, `#344`, `#531`, `#559`, `#632`, `#639`, `#641`
