# Issue #632 — Local polish answers within 12 s of acceptance, even behind a cold model load — 2026-12-12

GitHub issue: `#632`. Tier: MEDIUM. Status: DRAFT.

## Preface — Lane + Hardware UAT declaration

**Lane:** Code

mixed_pr: true. Lanes detected: `Code` (`app/src/main/java/com/envi/wispr/polish/PolishService.kt`,
`app/src/main/java/com/envi/wispr/polish/EngineDeadline.kt`, unit and instrumented tests; obligations `tests`,
`codex-review`) and `Docs/dev-tooling` (this plan under `docs/feature-requests/`; obligation `cited-symbols`).
Knowledge owners (`.claude/knowledge/polish-engines.md`, `telemetry.md`, `device-testing.md`) are gitignored in
this repository and are updated in the main checkout at ship time, not carried in the PR diff.

**PAR rows closed:** none. This restores an Android-internal reply contract (#75); no macOS parity row covers the
`:polish` worker queue.

**Hardware UAT:** Y

Local polish is a limb, not the heart, but the change has a runtime surface, so it is exercised on a real
runtime. Success in plain English: with This phone polish selected and a staged slow model load, Meera dictates
"running ten minutes late, start without me" into Messages; her cleaned words land at about 12 seconds, not 15,
with the "on-phone model isn't ready yet" notice instead of a silent watchdog, and no crash report is raised. With
a staged 8.5 second load, the words land right after the load without the engine starting a doomed generation
and killing itself. With a 5 second load, the take is still polished.

## Preface — User Rubric

Persona: **Meera Patel**, time-pressed parent, one-handed, on a mid-tier Android phone (the two production
events were an Infinix X6880, MID tier, and a Galaxy S25 SM-S931U, STANDARD tier), local S1-mini polish on.

1. **Who, in this moment?** Meera is in the school pickup line, thumb-typing a reply in WhatsApp. Thirty seconds
   ago she tapped the bubble and spoke; thirty seconds from now she wants the message sent and the phone down.
2. **Why would she want this?** "When I talk, I want the words there right away. If the fancy cleanup isn't ready,
   fine, just give me my words."
3. **How does she invoke it?** Bubble tap beside her keyboard, already in the right app. Reactive, mid-conversation.
4. **What app?** WhatsApp, Messages, Gmail, the school's parent app (a web view in Chrome). All short, casual text
   where a three-second extra wait is noticed and a slightly less polished sentence is not.
5. **Natural input:** "running ten minutes late start without me"; "can you grab milk on the way home"; "um yes
   that works for thursday"; "tell coach she has a dentist thing at four"; "ok so the permission slip is in her
   blue folder".
6. **Success feels like:** she notices nothing. The words land a few seconds sooner than today on the slow first
   take, and the next takes are polished as usual.
7. **Wrong-not-broken:** today, after a cold load the words always arrive at exactly 15 seconds; she starts to
   believe the app "freezes for a bit" and quietly turns polish off.
8. **Power-user hack:** she would turn polish to Off, or switch to cloud polish, to get her words back fast. That
   says she values fast words over polish on a slow take.
9. **Control ladder:** Off / This phone / Cloud already exists on the AI Polish tab, plus Automatic or Custom
   compute priority. This change adds no control: the deadline is a contract, not a preference.

### Cross-persona check

- **Priya** (sub-second, technical): wants the 12 s ceiling kept; never wants a slow load to cost 15 s. Agrees.
- **Marcus** (preserve voice): deterministic cleanup keeps his words; he loses polish only on the slow take. Agrees.
- **Diana** (zero app switching): unaffected; the text still lands in the focused app. Agrees.
- **Dr. Elena** (on-device only): nothing leaves the phone; fallback is on-device. Agrees.
- **Aaron** (no modal interruptions): the existing in-recorder notice only; no new dialog. Agrees.
- **Frank** (simple): sees "the on-phone model isn't ready yet" once, then polish works. Agrees.
- Tension: a take that loads in 8-9 s could have produced a short polish in the last 1-2 s. Meera and Priya prefer
  the words now; Marcus would accept either. Resolved in §3 by a minimum generation budget: below it the take
  answers with the deterministic text rather than risk a timeout that ends the engine process.

---

## 0. TL;DR

The local polish engine promises an answer within 12 s so the session's 15 s watchdog is only a last line. Since
#621 the model load is queued on the engine's single worker right before the request, and the request's 12 s
timer starts only when the worker reaches it. A slow load therefore eats the whole budget and the session watchdog
wins (`WATCHDOG_TIMEOUT`, a Sentry defect, two production events on 2026-12-12). Fix, inside `:polish` only:
(1) a non-poisoning queue deadline armed at acceptance answers `LOCAL_NOT_READY` at 12 s if the worker has not
reached the request; (2) when the worker does reach it, the time already spent queued is deducted from both the
cooperative and hard budgets; (3) if less than a minimum generation budget is left, native generation is skipped
and the take answers `LOCAL_NOT_READY` without poisoning or ending the process. Tier MEDIUM (one engine, new
runtime behaviour). Proof: JVM tests over the timer and budget helpers with revert controls, plus an instrumented
test and emulator UAT that stage a slow load through a new debug-only file.

## 1. Problem

Production Sentry `ENVIOUSWISPR-ANDROID-S` (issue `7862503849`, `polish.watchdog_timeout`), 2026-12-12:

- 18:50:40Z, build `0.4.1+368`, Infinix X6880, tier MID, `polish_wait_ms = 15005`, `polish_ms = 0`, no service
  diagnostics.
- 19:24:35Z, build `0.4.0+364`, SM-S931U, tier STANDARD, `polish_wait_ms = 15001`, `polish_ms = 0`, no service
  diagnostics.

"No service diagnostics" means the engine never answered: the owner's watchdog published the deterministic text.
The user lost no words but waited 15 s and a defect was raised for a contract the engine owns
(`LocalPolishBudget.HARD_MS` 12 s < `PolishWatchdogBudget.LOCAL_MS` 15 s). The 0.4.0 event shows the window predates
#621's default change; #621 made it routine by moving the load to the request's turn.

## 2. Goals & non-goals

### 2.1 Goals

- G1. For every accepted local request, the engine sends its one outcome no later than about
  `LocalPolishBudget.forModel(model).hardMs` after acceptance plus fallback-lane cleanup time, whatever is queued
  ahead of it on the worker. Verified by `EngineDeadlineTest` (timer) and `PolishServiceDeviceTest` (staged load).
- G2. A queue-phase expiry never poisons the engine and never ends the process; the in-flight load keeps its own
  60 s deadline. Verified by the device test (same pid answers the next request).
- G3. Queue time is deducted from the generation budget; generation never starts with less than
  `MIN_GENERATION_MS` (proposed) of cooperative budget, so a slow load cannot turn into `LOCAL_TIMEOUT` plus a
  process kill. Verified by `EngineDeadlineTest` budget rows and the device test.
- G4. `activeLocalRequests` is decremented exactly once on every exit path, including a queue expiry whose queued
  `work` runnable drains later. Verified by `EngineDeadlineTest` ownership rows.

### 2.2 Non-goals

- No change to `IPolishService.aidl`, `TelemetryChannels.kt` (`WATCHDOG_TIMEOUT` and `LOCAL_TIMEOUT` stay
  `Channel.DEFECT`), `PolishWatchdogBudget`, `TakePolishController`, the 60 s load deadline, or `onDestroy`'s kill
  rule (`mustKillEngineOnDestroy`).
- No change to when the model loads (#621's phone-performance choice stays) or to its residency after a take.
- Not making the load itself faster.

## 2.5 Grounding brief — MANDATORY before §3

### 1. Trace producer → owner → consumer, end to end

Command: `grep -n "timeout.await\|warmUpWithPolicy\|polishRequestWithCleanupForTake\|warmedAtConnect\|localOpenedAtMs" app/src/main/java/com/envi/wispr/ui/TakePolishController.kt` and
`grep -n "activeLocalRequests\|modelLoading\|deadline.arm\|acceptedAtMs\|workerStartedAtMs\|budget.cooperativeMs\|executor.execute" app/src/main/java/com/envi/wispr/polish/PolishService.kt`.

| Hop | Thread / mechanism | Evidence |
|---|---|---|
| Owner opens ledger, records `localOpenedAtMs`, launches the 15 s watchdog coroutine | owner scope | `TakePolishController.kt:255-268` (`timeout.await` at :261, `PolishTimeout.kt:16` = `delay(PolishWatchdogBudget.forPolicy)`) |
| Owner sends `warmUpWithPolicy` when `warmedAtConnect` is false (the #621 default) | synchronous binder call | `TakePolishController.kt:287-289` |
| `warmUpWithPolicy` → `ensureModelLoaded`: `activeModelLoads++`, `modelLoading = true`, queues `loadModel` | binder thread → `executor` (`S1PolishThread`, single thread) | `PolishService.kt:267-271`, `:651-664` |
| Owner sends `polishRequestWithCleanupForTake` → `accept`: registers entry, `activeLocalRequests++` (:252), `acceptedAtMs` (:253), queues `work` behind `loadModel` (:256-259) | binder thread | `PolishService.kt:206-265` |
| `loadModel` runs, own 60 s stall deadline (:712-717), publishes `modelReady`, `finishWarm` | `S1PolishThread` | `PolishService.kt:700-772` |
| `work` starts: `workerStartedAtMs`, reads `localBudget` (debug file), builds `LocalPolishTiming(queueMs=…)`, THEN arms `deadline.arm(budget.hardMs)` (:342) | `S1PolishThread`, timer on `S1DeadlineThread` | `PolishService.kt:256-258`, `:328-343` |
| `run` → `PolishPipeline.run` → adapter → `polishWithS1(…, budget.cooperativeMs, …)` → `runtime.generate(…, timeoutMs)` | `S1PolishThread` | `PolishService.kt:509-520`, `:835-870`, `S1Runtime.kt:28` |
| Outcome delivered once via `entry.deliverOnce` → `callback.onOutcome` | worker or deadline thread | `PolishService.kt:360-367`, `:479-486` |
| Owner listener claims ledger, hands back on IO then main; watchdog claims at 15 s otherwise and publishes `WATCHDOG_TIMEOUT` | owner main / IO | `TakePolishController.kt:346-394`, `:260-268` |

The queue-phase gap: from `accept` (:253) to `deadline.arm` (:342) nothing bounds the request. A deadline armed
in `work` cannot observe the queue phase at all, because `work` does not run until `loadModel` returns; the only
point that observes every request at acceptance is `accept` itself. Every polish entry (`polishRequest`,
`polishRequestForTake`, `polishRequestWithCleanupForTake`) funnels through the one private `accept`
(`PolishService.kt:192, :204, :213`), so a deadline armed there covers all three.

### 2. Find the existing authority before proposing one

Capability: "bound native work on an uninterruptible worker with a first-wins timer". Existing owner:
`com.envi.wispr.process.EngineDeadline` (`process/EngineDeadline.kt:18-49`), a per-`Handle` `ARMED → CANCELLED |
EXPIRED` CAS. Callers (`grep -rn "deadline.arm\|EngineDeadline(" app/src/main`): `PolishService.kt:342` (generation),
`:713` (load), `ProcessingQualificationTask` via `:786-791`, and the speech engine (#357). The plan adds one more
caller of `arm`; it does not wrap or change `EngineDeadline`. First-wins delivery: `PolishRequestRegistry.Entry.deliverOnce`
(`PolishRequestRegistry.kt:22-26`). Off-worker deterministic answers: `PolishFallbackLane.answer`
(`PolishFallbackLane.kt:64-89`), already used by `accept` for three failure answers. Budgets:
`LocalPolishBudget` (`polish/EngineDeadline.kt:10-29`). No queue-time deduction exists today
(`grep -n "queueMs" app/src/main/java/com/envi/wispr/polish/*.kt` hits only diagnostics in
`LocalPolishDiagnostics.kt` and `PolishService.kt:332`): new behaviour, no new authority.

Known fix (Codex problem trace, web): deadline propagation, one deadline set at the origin with queue time
deducted and the remainder checked before each stage (Google SRE book, "Addressing Cascading Failures", deadline
propagation; gRPC deadlines guide). We do not do it today: queue time is measured for diagnostics only.

### 3. Read prior attempts and live direction

- #75 (2026-09-01): engine cooperative 10 s / hard 12 s, poison + process exit on `LOCAL_TIMEOUT`, owner watchdog
  armed before the binder call. Binding: generation timeout ends the process (the runtime is never reused after a
  cancelled generation, `PolishService.kt:382-388`).
- #291: `accept` performs no cleanup and no budget-file read on the binder thread; failure answers go through the
  fallback lane. Pinned by `DeterministicFallbackTest.theRequestEntryPreparesNothingOnItsBinderThread`
  (`DeterministicFallbackTest.kt:182-196`). Binding.
- #344: 60 s load deadline; destruction kills while a load is queued or running (`mustKillEngineOnDestroy`). Binding.
- #510 (2026-11-14): founder ceiling, no local polish holds text past 15 s. Binding.
- #559: a generation timeout must not strike qualified routes; `LOCAL_NOT_READY` is how a struck route shows up.
- #621 (2026-12-12, 0.4.1): phone performance skips warm-at-connect and loads before the request
  (`TakePolishController.kt:285-289`). Binding product choice, not revisited here.
- Session log tail (2026-12-04, 2026-12-08): no prior attempt on this window. Issue #632 has no comments.
- Cross-platform catalog: feature `polish-fallback` (verified), behaviour `macos.polish.silent-skip` ("any EG-1
  skipped condition or timeout" delivers the deterministic text). Same user outcome here: deterministic text when
  the local model cannot serve the take in time. Android keeps its existing `LOCAL_NOT_READY` notice; no new copy,
  no parity row changes. Query: `sqlite3 ~/.claude/knowledge/enviouswispr/catalog.db "select * from behavior where feature_slug='polish-fallback'"`.
- Issue body proposes the same two-part fix; this plan corrects one premise: it claims the queue path keeps the
  freshly loaded model resident "for the next take". The session owner unbinds `:polish` at the end of every take
  (`PipelineBindings.kt:116-126`, called from `DictationSessionCoordinator.kt:1542, :1639`), so residency is not
  carried across takes either way; see §5 and §13b.

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

| Boundary | Current | Planned |
|---|---|---|
| Binder thread vs worker | `accept` queues; budget file read on worker (#291) | `accept` also arms one timer from shipped constants only; no file read |
| Worker vs deadline thread | generation timer armed in `work` | plus a queue timer armed in `accept`; `work` claims it with `Handle.cancel()` before anything else |
| Success vs expiry vs cancellation | `deliverOnce` first-wins | unchanged; queue expiry also goes through `deliverOnce` |
| Queued vs generating request | indistinguishable to destruction (both counted) | queue expiry retires the count; a still-queued `work` drains as a no-op |
| Healthy load vs wedged load | load has a 60 s kill deadline | unchanged; queue expiry never poisons, so a healthy load can finish |
| Owner unbind after the answer | `onDestroy` kills while `modelLoading` | unchanged (§13b limit 1) |
| Orderly destroy shuts `deadlineScheduler` (`PolishService.kt:623`) | `arm` after shutdown throws `RejectedExecutionException` | arming sits inside `accept`'s existing rollback; the request is released and the call throws, as an executor refusal does today |

### 5. Prove the high-risk premises

- **Single worker.** `PolishService.kt:90-92` `Executors.newSingleThreadExecutor`. `loadModel`, `work`, `qualify`
  and the destroy-time close all queue on it (`:256`, `:300`, `:624`, `:659`).
- **The request's timer starts at worker start.** `PolishService.kt:341-343`.
- **Counter sites (closed set).** `activeLocalRequests`: `++` `:252`; `--` `:261` (submission rollback) and `:350`
  (worker `releaseLocal`, guarded by `localReleased`). Hard expiry does not decrement (the process ends). Read by
  `onDestroy` `:605, :610`. `activeModelLoads`/`modelLoading`: `:654-655`, `:672-674`. `activeQualifications`:
  `:299`, `:302`, `:790`.
- **Short budget kills.** A cooperative `null` from `generate` records `LOCAL_TIMEOUT` (`:868-870`); `work` routes
  it to `expireLocal` (`:360-363`), which poisons, answers, and schedules `endProcess` 300 ms later (`:400-415`,
  `EXIT_GRACE_MS` `:87`). The hard timer covers ML Kit detection and `PolishPipeline` work before generation
  (`:341-358`, `:506-511`), so a tiny hard budget could kill the process during deterministic cleanup.
- **`LOCAL_NOT_READY` is a breadcrumb** and has no defect: `TelemetryChannels.kt:79`, `:101`. User copy exists:
  "the on-phone model isn't ready yet. Try again in a moment." (`PolishFailureTest.kt:120`).
- **`processing = null` writes no qualification evidence**: `ProviderConfigurationRepository.recordProcessing`
  reads `observation.local?.let` (`ProviderConfigurationRepository.kt:273`), so a queue-timer answer cannot strike
  a route (#559).
- **Owner tolerates any outcome reason**: the listener only validates id and non-blank text
  (`TakePolishController.kt:351-372`).
- Problem-only Codex trace: run folder `problem-trace.txt.last` (session `01a26bcd-ffd1-7322-8ca2-d64b69f61a7b`).
  Its traps are each answered in §3/§5: early reply plus load-driven kill on unbind; winning delivery alone leaving
  native work eligible to run; reusing generation expiry for the queue (would poison a healthy load); the fallback
  lane's separate settlement token; `polish_queue_ms` endpoint change.

## 3. Design

**Chosen: acceptance-anchored queue deadline + queue-deducted generation budget + minimum generation gate.**

1. **Queue deadline at acceptance (`accept`).** For a local request, after the count increment and before
   `executor.execute`, arm `armQueueDeadline` (proposed) on the existing `deadline` with
   `LocalPolishBudget.forModel(policy.model).hardMs` (12 000 ms; shipped constant, no file read, #291 holds). The
   returned `EngineDeadline.Handle` is the single owner of the request's `activeLocalRequests` count while the
   request is queued:
   - **Timer wins** (`Handle.expire()` succeeds on `S1DeadlineThread`): decrement `activeLocalRequests` first, then
     `expireQueued` (proposed), which skips the answer when `entry.cancellation.isCancelled` (the owner already
     closed its ledger) and otherwise calls `fallbackLane.answer(requestId, raw, options, PolishReason.LOCAL_NOT_READY, log)`
     whose sink is `entry.deliverOnce { deliver(callback, outcome.copy(diagnostics = …), log) }`, then
     `registry.release(entry)`. Diagnostics: `queueMs` = timer fire minus `acceptedAtMs`, `generationMs` absent,
     runtime = `selectedRuntime`, last-load fields absent. No poison, no `endProcess`, the in-flight load continues
     under its own 60 s deadline.
   - **Worker wins** (`work` calls `queueDeadline.cancel()` as its first statement and it returns true): `work`
     owns the count exactly as today (`localReleased` / `releaseLocal`).
   - **Worker loses** (`cancel()` returns false): the timer already owns the count and the answer; `work` calls
     `registry.release(entry)` and returns without touching the count, the runtime or the callback.
   - Arming failure (scheduler shut down) or executor refusal: inside the existing `try`/`catch` in `accept`; the
     catch cancels the handle if one exists (so a late timer cannot double-decrement) and then rolls back the count
     and entry as today.
2. **Queue-deducted budget (`work`).** `queueMs = (workerStartedAtMs - acceptedAtMs).coerceAtLeast(0)`.
   `remaining = budget.afterQueue(queueMs)` (proposed) = `LocalPolishBudget(cooperativeMs - queueMs, hardMs - queueMs)`.
   The generation hard timer is armed with `remaining.hardMs`, and `run`/`polishWithS1` receive
   `remaining.cooperativeMs`. With the shipped pair and a winning worker, `queueMs < 12 000`, so the engine's
   answer is bounded by acceptance + 12 s on every path.
3. **Minimum generation gate (`work`/`run`).** `MIN_GENERATION_MS` (proposed) = 2 000 ms on `LocalPolishBudget`.
   The gate is `allowsGenerationAfter(original)` (proposed): `cooperativeMs > 0 && cooperativeMs >=
   minOf(MIN_GENERATION_MS, original.cooperativeMs)`. The `minOf` keeps the debug cooperative override below 2 s
   working with no queue (staging recipe step 1 and `PolishServiceDeviceTest.localTimingsFollowBackToBackRequestsAndTimeoutRecovery`
   write `polish-deadline-ms = 1`, budget (1, 2 001), and must still reach `LOCAL_TIMEOUT`), while any queue that
   eats into a shipped budget is gated. If the gate refuses, the generation hard timer is NOT armed (so deterministic cleanup
   cannot trip a kill) and the local adapter in `run` answers `LOCAL_NOT_READY` at the same branch that already
   answers it for an unloaded model (`PolishService.kt:512-514`), so `run` builds the usual `ProcessingUsage`
   (no attempted backend, `usedModel = false`) and the take gets the engine's deterministic text and diagnostics
   (`queueMs` set, freshly recorded load timing, `generationMs` absent). No poison, no exit.
   Why 2 000 ms: measured S1 generations on the S26 are 0.2-2.4 s short and 1.1-3.5 s long
   (`polish-engines.md` FACT: measured-numbers-2026-08-28, FACT: residency-measured-2026-09-01); slower CPU-tier
   phones are slower still. Below 2 s a dictation-length take is more likely to time out, and a timeout ends the
   process and forces the next take to reload cold. Above it, the existing cooperative/hard pair still bounds the
   answer. The value is a prediction tuned on S26 data; §13b records it and §8 makes it observable
   (`polish_queue_ms` against `polish_generation_ms` absent).
4. **Debug staging (`loadModel`).** `debugLoadStall` (proposed) reads `files/debug/polish-load-stall-ms`
   (proposed), debuggable builds only, bounded like `debugStall` (1..`MAX_OVERRIDE_MS`), and sleeps on the worker
   inside the load's own 60 s deadline. It is the only way to stage a slow load on a phone or emulator whose load is
   fast; a release build never reads it.

**Rejected alternatives.**

- *One deadline armed at acceptance that branches on phase at expiry (queued → not ready; generating → poison +
  exit).* Exact, but its duration must be known at acceptance, and the debug cooperative override is a file read
  that #291 forbids on the binder thread. Two handles keep each timer's meaning single and keep #291 intact.
- *Deduct queue time only (no acceptance timer).* Does not bound a load that itself exceeds 12-15 s: `work` never
  runs before the owner's watchdog.
- *Kill `:polish` on queue expiry.* Throws away a load that is healthy and bounded by its own 60 s deadline, and
  makes every slow-loading phone reload from scratch on every take.
- *Enter generation with any positive remainder.* The 50 ms case: a guaranteed cooperative timeout, `LOCAL_TIMEOUT`
  defect, process kill, cold reload on the next take.
- *Do not kill on a cooperative timeout after a shortened budget.* Contradicts #75's binding rule that a runtime is
  never reused after a cancelled generation.
- *Raise `PolishWatchdogBudget.LOCAL_MS`.* Violates the founder's 15 s ceiling (#510).
- *Move the load back to connect.* Reverses #621's memory decision.

## 3b. MANDATORY for placement-affecting plans — ownership justification

The queue deadline lives in `PolishService.accept` because acceptance is the only point that observes every local
request before the single worker, which may be busy loading, reaches it; the alternative was the session owner
(`TakePolishController`), but it already has the 15 s watchdog and cannot tell a queued request from a generating
one, so it could only shorten its own watchdog (violating the engine-first ordering #75 relies on). The budget
arithmetic and minimum threshold live on `LocalPolishBudget` in `polish/EngineDeadline.kt` because that type
already owns the local budget values and is pure, so JVM tests pin them; the timer-ownership helper lives beside
`expireOnce` in the same file for the same reason. No new class, coordinator or file.

## 4. MANDATORY — contract deltas

- **Engine reply contract (`IPolishService` local requests).** Before: answer within `hardMs` of WORKER START. After:
  answer within `hardMs` of ACCEPTANCE (plus fallback-lane cleanup time), whatever is queued ahead. Binder
  signatures unchanged.
- **`PolishReason.LOCAL_NOT_READY` producers.** Before: model not loaded or configuration mismatch at generation
  time. After: also (a) queue deadline expired before the worker reached the request, (b) less than
  `MIN_GENERATION_MS` (proposed) of cooperative budget left after the queue. Meaning to every consumer is unchanged:
  "the on-phone model could not serve this take; the text is deterministic". Channel stays `BREADCRUMB`.
- **`LocalPolishDiagnostics.queueMs` / `polish_queue_ms`.** Before: acceptance to worker start, always.
  After: acceptance to worker start when the worker reached the request; acceptance to queue-deadline fire when it
  did not (then `polish_generation_ms` is absent and `polish_reason = LOCAL_NOT_READY`). Field shape and name
  unchanged; the meaning is documented in `telemetry.md` at ship.
- **`LocalPolishBudget`.** Gains `MIN_GENERATION_MS` (proposed) and `afterQueue` (proposed). Existing `SHIPPED`,
  `forModel`, `fromOverride` unchanged.
- **`activeLocalRequests`.** Before: "accepted and not finished, queued or running". After: "accepted and not yet
  answered or released, queued or running"; a queue-expired request stops counting when the timer answers it.

## 5. MANDATORY — end-to-end state and lifecycle audit

| Population | Enumeration and answer |
|---|---|
| Every entry into `accept` | `polishRequest` :192, `polishRequestForTake` :204, `polishRequestWithCleanupForTake` :213. All local ones get the queue deadline. Early exits before registration (blank :227, null policy :233, poisoned :239, duplicate id :246) never count and never arm. |
| Every task that can sit ahead of a request on `executor` | `loadModel` (:659; 60 s deadline; sets `modelLoading`), another `work` (:256; its own generation deadline; counted), `qualify` (:300; `ProcessingQualificationTask` deadline; counted in `activeQualifications`), destroy-time close (:624; queued only after `destroyed`). For each, the queued request is either answered by its queue timer at 12 s or reached earlier by the worker. Enumerated, none unbounded. |
| Every decrement path of the request count | (a) submission rollback :261, (b) worker `releaseLocal` :347-351, (c) NEW queue expiry. Exactly one of (b)/(c) runs, decided by the queue handle's CAS; (a) runs only when `executor.execute` or the arm threw, and then cancels the handle first, so (c) cannot follow. Counterexample searched: timer fires between arm and a throwing `execute` — the catch's `cancel()` returns false, so the catch must not decrement in that case; §10 specifies `if (queueDeadline == null \|\| queueDeadline.cancel()) activeLocalRequests.decrementAndGet()`. |
| Every outcome path of `work` | cancelled :353, poisoned :355, `run` result :358, cooperative timeout :360-363, healthy :364-367, exception :369-375, hard-expiry-owned :368. NEW: queue lost (return before all of them), gate refusal (inside `run`). Each delivers through `deliverOnce`. |
| `onDestroy` in each interval (`PolishService.kt:596-617`) | Queued behind load, before timer: count > 0 and `modelLoading` → kill (unchanged). After queue expiry, load still running: count 0, `modelLoading` → kill (unchanged, §13b limit 1). Behind another local generation: that request is counted → kill. Behind qualification: `activeQualifications` > 0 → kill. Queue lost, `work` drained, nothing else: orderly close. After a gate refusal: `releaseLocal` ran before delivery, not loading → orderly close; the freshly loaded model is closed with the process as on every take. |
| Late completions | Late `work` after queue expiry: no-op (handle CANCELLED is refused). Late queue timer after the worker claimed: `expire()` refused, nothing runs. Late fallback-lane answer after owner cancel: `fallbackLane.cancel(requestId)` in `cancel` settles the token. Late answer after owner watchdog: owner ledger refuses it. |
| Async edge classes (code-design-rules RULE: async-edge-case-enumeration) | Interrupted: `:polish` killed mid-queue → owner `SERVICE_DIED` path, unchanged. Deleted: entry released by both timer and `work`; `release` is conditional and idempotent. Mutated: policy is frozen per request. Concurrent: CAS on the handle; `deliverOnce`. Absent: no model installed → load fails fast, `work` answers not-ready as today. Stale: a queue timer from an earlier request touches only its own entry and handle. |
| Model and warm variants | S1-mini and EG-1 Micro share `LocalPolishBudget.SHIPPED` (`polish/EngineDeadline.kt:18-21`), so the queue deadline and gate are identical. Warm-at-connect (`TakePolishController.kt:186-195`): the load usually finishes before the request; queue near 0, no behaviour change. Load-at-request (#621 default): the case this fixes. A local request queued behind Cloud/Off/CloudUnconfigured work (policy changed between takes on one live process, rare): cloud work bounds itself at 30 s, so the queue deadline answers at 12 s. |
| Pre-generation stages inside the worker | Budget-file read (`localBudget`, `:427-433`, debug only), `configuration`/`installedS1Sha256` (`:329-339`), ML Kit detection and cleanup (`:506-511`), prompt build (`:847-861`). All run after the queue claim and are covered by the generation hard timer (armed with `remaining.hardMs` from `workerStartedAtMs`) when the gate allows generation; when it refuses they run unbounded by a kill timer, as today's non-local paths do, because none of them is native generation. |
| Deadline-thread backlog | `S1DeadlineThread` is single (`:154-157`). A queue expiry can wait behind another expiry action (`expireLocal` runs the fallback cleanup synchronously, `:406-412`); that only happens when another request has already poisoned the process, which ends 300 ms later. Fallback-lane answers are FIFO behind earlier lane cleanups (`PolishFallbackLane.kt:64-80`); each is bounded by cleanup time. Destruction with a pending lane answer: `onDestroy` closes the lane behind its answers and bounds the close at 5 s (`:620`, `:637-643`). |
| Cancellation and id reuse | Owner cancel before expiry: `registry.cancel` signals the entry's token (`PolishRequestRegistry.kt:37-39`); the timer still retires the count and skips the answer. Cancel after the lane answer is queued: `fallbackLane.cancel(requestId)` settles the token (`PolishFallbackLane.kt:95-100`). Id reuse: owner ids come from `PolishRequestIdSource` and are unique per process; a stale expiry touches only its own `entry` and callback, and `registry.release` is conditional on the same entry. |
| Load failures | Configuration throw (`:704`), selection null (`:720-725`), init failure (`:758-765`): `loadModel` returns fast; the worker reaches the request, which answers `LOCAL_NOT_READY` through the existing unloaded branch. Release failure (`:761`, `:767`): process ends; owner sees `SERVICE_DIED`. The gate path carries the same `ProcessingUsage` as today's unloaded branch (`attemptedBackend` null, load evidence from `lastLoadObservation` when it matches). |
| Debug override interplay | `fromOverride` changes the cooperative and hard pair read in `work`; the queue deadline uses the shipped hard budget. With an override above the shipped pair (staging recipe step 3) the queue deadline only matters if the worker is still busy at 12 s; the generation phase keeps the override minus queue time. Recorded in §13b. |

## 6. MANDATORY — downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| Reply within 12 s of acceptance | `TakePolishController` listener `:346-394` | claims first answer | same; now wins before the watchdog | No | device test outcome timing |
| `LOCAL_NOT_READY` new producers | `TelemetryChannels.of` `:77-91` | BREADCRUMB | same | No | existing `TelemetryChannelsTest` |
| `LOCAL_NOT_READY` user notice | `PolishFailure` mapping (`PolishFailureTest.kt:46, :120`) | "isn't ready yet. Try again in a moment." | same | No | existing test |
| `processing = null` on queue expiry | `ProviderConfigurationRepository.recordProcessing` `:273` | writes nothing for null local usage | same | No | §2.5 Q5 evidence |
| `polish_queue_ms` endpoint on queue expiry | `LocalPolishDiagnostics.properties` → PostHog/Sentry | acceptance→worker start | acceptance→timer fire, generation absent | No (doc in `telemetry.md`) | device test asserts `queueMs >= 12 000` and `generationMs == null` |
| `activeLocalRequests` meaning | `onDestroy` / `mustKillEngineOnDestroy` | kill when > 0 | same rule, count retired by timer | No | `EngineDeadlineTest` ownership rows |
| `LocalPolishBudget` additions | `PolishService.work`, `EngineDeadlineTest` | n/a | use `afterQueue`, `MIN_GENERATION_MS` | Yes | budget rows |

## 7. MANDATORY — failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| Load still running at 12 s | `loadModel` slow | queue timer | deterministic text at ~12 s, "the on-phone model isn't ready yet. Try again in a moment." | History row with deterministic text; no qualification write | next take loads again |
| Load done, < 2 s left | slow load | `work` gate | deterministic text right after the load, same notice | usage with no attempted backend (as today's not-ready) | next take |
| Load done, ≥ 2 s left, generation slow | runtime | cooperative/hard timer with remaining budget | deterministic text by 12 s, `LOCAL_TIMEOUT` defect, process ends (unchanged #75) | unchanged | fresh process next take |
| Load wedged > 60 s | vendor | load deadline | already answered not-ready at 12 s; process ends later | unchanged | fresh process |
| Scheduler shut down at accept | orderly destroy race | `accept` rollback | owner `CALL_FAILED` fallback (as an executor refusal today) | none | next take |
| Fallback lane closed | destroy | `PolishFallbackLane` refusal | raw words from the refusal thread (existing lane contract) | none | n/a |
| Owner cancels a queued take | user Cancel / take ends | `registry.cancel`, queue timer | nothing (take cancelled); timer retires the count silently | none | n/a |

Caller-level outcome (the only external caller is `TakePolishController`'s listener): every row above reaches it as
one `PolishOutcome`; it claims, restores vocabulary, applies casual ending and snippet restore, and publishes
(`TakePolishController.kt:346-394`, `:442-462`). A snippet marker lost in the deterministic text still downgrades to
`OUTPUT_REJECTED` there, unchanged.

User-facing copy is the existing `LOCAL_NOT_READY` sentence; no new string, so `content-brand.md` and macOS copy
are not affected.

## 8. MANDATORY — caller-visible signals audit

- `PolishOutcome.reason = LOCAL_NOT_READY` with `diagnostics.generationMs == null` and `queueMs >= hardMs`: the
  queue deadline answered. With `queueMs` between `cooperativeMs - MIN_GENERATION_MS` and `hardMs` and
  `generationMs == null`: the gate answered. Both are readable in PostHog `dictation.terminal`
  (`polish_reason`, `polish_queue_ms`, `polish_generation_ms`).
- `polish_wait_ms` (owner side) on these takes is < 15 000; the absence of `WATCHDOG_TIMEOUT` defects on cold
  loads is the production signal for §13.
- `PolishOutcome.processing`: null on queue expiry (no evidence), usual not-ready usage on gate refusal.
- `latencyMs`: 0 on queue expiry (fallback-lane outcome), elapsed in `run` on gate refusal. Not a new meaning.
- Log lines: `Local polish queue deadline expired for request <id>; answering not-ready` and `Local polish
  generation skipped: <n> ms left after <q> ms queued` (local log only, no words).

## 9. MANDATORY — fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Queue expiry | `fallbackDetails(raw, options, log)` via `PolishFallbackLane.answer` | engine deterministic pipeline | same text every engine failure exit uses (`PolishService.kt:465-468`) | non-blank | raw words (lane contract) | owner listener |
| Gate refusal | `PolishPipeline.run` result with adapter `null` | `run` | identical to today's unloaded-model answer | non-blank | owner `CALL_FAILED` floor on blank | owner listener |
| Owner watchdog (still possible on Binder delay) | `preparedFallback` | owner | unchanged last line | non-blank | raw | owner |
| Generation timeout (unchanged) | `fallbackOutcome(…, LOCAL_TIMEOUT)` in `expireLocal` | engine | #75 | non-blank | raw | owner listener |
| Lane closed / cleanup throws | raw words | `PolishFallbackLane` refusal / `getOrElse` | lane contract (#291) | any | none | owner listener (blank guard) |
| Scheduler or executor refused at accept | none from engine; owner `CALL_FAILED` fallback | owner | `TakePolishController.kt:299-308` | non-blank | raw | owner |

## 10. File-by-file changes

Production (2 files):

1. `app/src/main/java/com/envi/wispr/polish/EngineDeadline.kt`
   - `LocalPolishBudget`: add `MIN_GENERATION_MS` (proposed) `= 2_000L`; add `afterQueue(queueMs: Long)` (proposed)
     returning `LocalPolishBudget(cooperativeMs - q, hardMs - q)` with `q = queueMs.coerceAtLeast(0)`; add
     `allowsGenerationAfter(original: LocalPolishBudget)` (proposed) `= cooperativeMs > 0 && cooperativeMs >=
     minOf(MIN_GENERATION_MS, original.cooperativeMs)`.
   - Add `armQueueDeadline(deadline: EngineDeadline, budgetMs: Long, release: () -> Unit, answer: () -> Unit)`
     (proposed): `deadline.arm(budgetMs) { release(); answer() }`, KDoc stating the handle owns the count while
     queued and the worker claims it with `cancel()`.
2. `app/src/main/java/com/envi/wispr/polish/PolishService.kt`
   - `accept`: for `tracksLocal`, arm `armQueueDeadline` (proposed) inside the existing `try` before
     `executor.execute`, `release = { activeLocalRequests.decrementAndGet() }`, `answer = { expireQueued(…) }`;
     pass the handle to `work`. Catch: `if (queueDeadline == null || queueDeadline.cancel()) { if (tracksLocal)
     activeLocalRequests.decrementAndGet() }`, then `registry.release(entry)` and rethrow. No `localBudget(` and no
     new `fallbackLane.answer(…) { deliver(callback, it, log) }` text inside `accept`, so
     `DeterministicFallbackTest` holds unchanged.
   - New private `expireQueued` (proposed): log line, `fallbackLane.answer(requestId, raw, options,
     PolishReason.LOCAL_NOT_READY, log) { outcome -> entry.deliverOnce { deliver(callback, outcome.copy(diagnostics
     = LocalPolishTiming(firedAt - acceptedAtMs, selectedRuntime, null, SystemClock::elapsedRealtime).snapshotOrNull()), log) } }`,
     `registry.release(entry)`.
   - `work`: new parameter `queueDeadline: EngineDeadline.Handle?`; first statement `if (queueDeadline != null &&
     !queueDeadline.cancel()) { registry.release(entry); return }`; compute `remaining = budget.afterQueue(queueMs)`;
     arm the generation deadline only when local, not poisoned and `remaining.allowsGenerationAfter(budget)`, with
     `remaining.hardMs`; pass `remaining` to `run`.
   - `run`: new parameter `generationAllowed: Boolean`; local adapter answers `LOCAL_NOT_READY` (and logs the skip) when it is false, before
     the existing `modelReady` check's generation branch; generation uses `budget.cooperativeMs` as today (now the
     remaining value).
   - `loadModel`: call `debugLoadStall` (proposed) after the 60 s stall deadline is armed and before
     `S1ModelSelector.resolve`; new private `debugLoadStall` mirroring `debugStall` with
     `files/debug/polish-load-stall-ms` (proposed).

Tests (2 files):

3. `app/src/test/java/com/envi/wispr/polish/EngineDeadlineTest.kt` — new rows (§11).
4. `app/src/androidTest/java/com/envi/wispr/polish/PolishServiceDeviceTest.kt` — new staged-load cases (§11).

Docs (1 file in PR): this plan. At ship, in the main checkout: `.claude/knowledge/polish-engines.md` FACT:
the-polish-budgets (acceptance-anchored contract, minimum generation budget), `.claude/knowledge/telemetry.md`
(`polish_queue_ms` endpoint on queue expiry), `.claude/knowledge/device-testing.md` FACT: the-staged-polish-timeout
(new load-stall step).

Not touched: `IPolishService.aidl`, `TelemetryChannels.kt`, `TakePolishController.kt`, `PolishWatchdogBudget.kt`,
`process/EngineDeadline.kt`, `LocalPolishDiagnostics.kt`, `PolishFallbackLane.kt`, `PolishRequestRegistry.kt`.

Size estimate: about 60-90 production lines, 150-220 test lines.

## 11. Testing

1. **Classes.** `EngineDeadlineTest` new rows are **Product Outcome**: when they fail, the user waits 15 s for a
   slow-load take, or the engine kills itself after a slow load, or a destroyed engine is left resident because
   the request count leaked. `PolishServiceDeviceTest` staged-load cases are **Product Outcome** across the real
   Binder and runtime boundary. The source-shape row is a **Drift Guard** (wiring of the helper into
   `accept`/`work`), labelled as such.
2. **Reverts that turn them red** (each performed, watched red, restored, on a committed checkpoint per
   `review-loop.md`):
   - R1: remove the queue deadline arm in `accept` → device case A (13 s load) gets no answer before 15 s; source
     row red.
   - R2: `work` ignores `queueDeadline.cancel()` result → ownership row "worker loses" double-decrements; device
     case A sees a second outcome attempt (asserted none).
   - R3: `afterQueue` returns the unmodified budget → budget row red; device case C exceeds acceptance + hardMs.
   - R4: `allowsGenerationAfter` always true → gate row red; device case B ends the process (`LOCAL_TIMEOUT`, new pid).
   - R4b: `allowsGenerationAfter` drops the `minOf` → the existing
     `localTimingsFollowBackToBackRequestsAndTimeoutRecovery` (1 ms override) no longer reaches `LOCAL_TIMEOUT`;
     gate row "override below the minimum with no queue still generates" red.
   - R6: the rollback in `accept` decrements unconditionally → ownership row "refused submission after the timer
     won releases once" red.
   - R7: `expireQueued` ignores cancellation → ownership row "a cancelled queued request is retired silently" red.
   - R5: timer path omits `release()` → ownership row red (count stays 1).
3. **Not tested, and why.** The Binder transit and owner scheduling between watchdog arm and acceptance (durations,
   not absolute expiry; unchanged since #75). The 60 s load-kill path (unchanged, #344 tests). Real customer phones
   whose loads exceed 12 s (not available; staged by the debug file instead).

### 11.1 Hardware UAT spec

- **Subsystem:** limb (local polish).
- **Recipe:** Rung 1 per `workflow-process.md` is the emulator below; rung 2 is the founder's S26 through Play
  internal testing (a normal This-phone take must still polish; the staged files are debug-only and cannot be
  written on a Play build). `device-testing.md` FACT: the-staged-polish-timeout, new step "slow load", on the Android 16
  emulator (`sdk_gphone64_arm64`, portable CPU runtime) with This phone selected and phone performance (no warm at
  connect), `scripts/uat/dictate-once.sh`:
  1. `run-as com.envi.wispr sh -c 'mkdir -p files/debug && printf 13000 > files/debug/polish-load-stall-ms'`.
     Expect `Local polish queue deadline expired`, `reason=LOCAL_NOT_READY`, owner `polish_wait_ms` < 15 000, no
     `Polish watchdog fired`, no `Ending the polish engine process` before the take publishes.
  2. `printf 8500`. Expect `Local polish generation skipped`, `reason=LOCAL_NOT_READY`, no `engine process will end`.
  3. `printf 3000`. Expect `reason=POLISHED` and `polish_queue_ms` ≥ 3000.
  Remove the file.
- **Expected observation / oracle:** the owner-side `Polish outcome <id>: reason=LOCAL_NOT_READY` line and the
  absence of `Polish watchdog fired` (the buggy code prints the watchdog line, the fixed code does not).
- **Phone state to restore:** delete `files/debug/polish-load-stall-ms` and `files/debug/polish-stall-ms`; set
  the AI Polish choice and the phone performance ("Unload model after") choice back to the values read before the
  run.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `EngineDeadlineTest.aQueuedRequestIsAnsweredNotReadyAtItsAcceptanceDeadline` (proposed) | Product Outcome | timer first: release once, answer once, later `cancel()` false | R5 |
| `EngineDeadlineTest.aWorkerReachingTheRequestFirstOwnsItsCount` (proposed) | Product Outcome | worker first: timer never releases or answers | R2 |
| `EngineDeadlineTest.queueTimeIsDeductedFromBothBudgets` (proposed) | Product Outcome | `afterQueue` arithmetic, 0 and negative queue | R3 |
| `EngineDeadlineTest.generationNeedsTheMinimumBudget` (proposed) | Product Outcome | gate boundary at `MIN_GENERATION_MS` | R4 |
| `EngineDeadlineTest.theQueueDeadlineIsArmedAtAcceptanceAndClaimedFirstByTheWorker` (proposed) | Drift Guard | source wiring in `accept` and `work` | R1, R2 |
| `PolishServiceDeviceTest.aSlowLoadIsAnsweredNotReadyBeforeTheWatchdog` (proposed) | Product Outcome | case A, 13 s staged load, answer < 12.8 s from request, `generationMs == null` | R1 |
| `PolishServiceDeviceTest.aShortRemainderSkipsGenerationAndKeepsTheProcess` (proposed) | Product Outcome | case B, 8.5 s load, not-ready with `queueMs` below 12 000 (gate path, not the timer), same pid answers a follow-up | R4 |
| `PolishServiceDeviceTest.aModestLoadStillPolishesWithinTheAcceptanceBudget` (proposed) | Product Outcome | case C, 3 s load, POLISHED, total < 12 s | none alone (a fast success passes R3); paired with case D |
| `PolishServiceDeviceTest.aWedgedGenerationAfterAQueueStillExpiresAtTheAcceptanceDeadline` (proposed) | Product Outcome | case D, 6 s load + 30 s `polish-stall-ms`: `LOCAL_TIMEOUT` arrives at most 12 800 ms after the request (not ~18 s), process replaced, next request healthy | R3 |
| `PolishServiceDeviceTest.localTimingsFollowBackToBackRequestsAndTimeoutRecovery` (existing) | Product Outcome | 1 ms cooperative override with no queue still reaches `LOCAL_TIMEOUT` and recovers | R4b |
| `EngineDeadlineTest.aRefusedSubmissionAfterTheTimerWonReleasesOnce` (proposed) | Product Outcome | rollback guard | R6 |
| `EngineDeadlineTest.aCancelledQueuedRequestIsRetiredSilently` (proposed) | Product Outcome | count released, no answer | R7 |
| `DeterministicFallbackTest` (existing) | Drift Guard | #291 shape of `accept` still holds | n/a |

## 12. Blast radius & rollback

- Touched: `:app` `polish` package, `:polish` process only (2 production files).
- Deliberately not touched: AIDL, the session owner, telemetry routing, watchdog values, load deadline, destroy
  rule, cloud polish (queue deadline is local-only), qualification.
- Revert: `git revert <merge sha>`; no schema, preference or persisted-state change, so a revert needs no migration.

## 13. Ship criteria specific to THIS change

**Target:** Pass if a local request staged behind a 13 000 ms model load receives `LOCAL_NOT_READY` from the engine at most 12 800 ms after the request call with `generationMs` absent, an 8 500 ms load receives `LOCAL_NOT_READY` with 0 process exits, and a 3 000 ms load receives `POLISHED` within 12 000 ms | Verify: `./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.envi.wispr.polish.PolishServiceDeviceTest`

- [ ] A slow first polish on a phone hands Meera her words at about 12 s with the "isn't ready yet" notice, not 15 s.
- [ ] Confirmed on the Android 16 emulator with the staged-load recipe (§11.1), plus `./gradlew :app:testDebugUnitTest`
      green with the count reported.

## 13b. Known limits

1. **The model still leaves after each take.** The owner unbinds `:polish` at take end and `onDestroy` kills the
   process while a load is still running (#344). On a phone whose load exceeds about 12 s, every take answers
   not-ready and the load never completes inside a take. Today the same kill happens at 15 s after the watchdog;
   this change makes the answer earlier and honest but does not make such a phone polish. Fixing it needs a
   residency or destroy-rule decision (outside #632's scope; owned by #621's memory design).
2. **`MIN_GENERATION_MS` is a prediction.** 2 000 ms is based on S26 generation times. A short take with 1.5 s left
   that would have polished now gets deterministic text. Observable through `polish_queue_ms` and
   `polish_generation_ms`; revisit with field data.
3. **Durations, not absolute expiry.** The engine's 12 s is measured from acceptance, after the owner's watchdog
   was armed and the warm-up and request binder calls ran. A Binder stall above about 3 s can still let the
   watchdog win (pre-existing, `polish-engines.md` FACT: the-polish-budgets).
4. **The debug cooperative override does not move the queue deadline.** It uses the shipped hard budget so `accept`
   keeps #291's no-file-read rule.

## 14. Open questions

None at Gate 2 draft. The minimum generation budget value is the one judgement call; Codex grounded review is asked
to challenge it.

## 15. Related

#75, #291, #344, #510, #559, #621; Sentry `7862503849`; `polish-engines.md` FACT: the-polish-budgets;
`device-testing.md` FACT: the-staged-polish-timeout; `telemetry.md` local polish diagnostics.

---

## Checklist for the plan author

- [x] Gate 0 prior context posted before this file was written (board #4)
- [x] User Rubric answered against named personas
- [x] §2.5 grounded in real code before §3 was written
- [x] §4-9 answered
- [x] Lane declared and matching detection
- [ ] Self-reviewed to all-clear before any reviewer saw it
