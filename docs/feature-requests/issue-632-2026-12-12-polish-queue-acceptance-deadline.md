# Issue #632 — Local polish answers within 12 s of acceptance, even behind a cold model load — 2026-12-12

GitHub issue: `#632`. Tier: MEDIUM. Status: APPROVED.

## Preface — Lane + Hardware UAT declaration

**Lane:** Code

mixed_pr: true. Lanes detected: `Code` (`app/src/main/java/com/envi/wispr/polish/PolishService.kt`,
`app/src/main/java/com/envi/wispr/polish/EngineDeadline.kt`, unit and instrumented tests; obligations `tests`,
`codex-review`) and `Docs/dev-tooling` (this plan under `docs/feature-requests/`; obligation `cited-symbols`).
Knowledge owners (`.claude/knowledge/polish-engines.md`, `telemetry.md`, `device-testing.md`) are gitignored in
this repository and are updated in the main checkout at ship time, not carried in the PR diff.

Consolidation: none. The change adds one deadline to an existing owner (`EngineDeadline` callers in `PolishService`) and consolidates no duplicated mechanism; the request count already has one owner and gains a once-only release, not a second home.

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
(1) a deadline armed at acceptance answers `LOCAL_NOT_READY` at 12 s, without poisoning or ending the process, if
the generation timer has not been armed (queued behind a load, or still preparing); (2) just before generation the elapsed time
is deducted and the existing poisoning generation deadline takes over with the same absolute expiry; (3) if less
than a minimum generation budget is left, native generation is skipped and the take answers `LOCAL_NOT_READY`. Tier MEDIUM (one engine, new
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
- G4. `activeLocalRequests` is decremented exactly once on every exit path, including a not-ready expiry whose queued
  `work` runnable drains later (one `OnceRelease` (proposed) per request). Verified by `EngineDeadlineTest` ownership rows.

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
| Worker vs deadline thread | generation timer armed in `work` | acceptance timer armed in `accept`, non-poisoning; at native entry the worker claims it (`cancel()`), then arms the generation timer (claim-then-arm hand-off) |
| Success vs expiry vs cancellation | `deliverOnce` first-wins | unchanged; not-ready expiry also goes through `deliverOnce` |
| Queued vs generating request | indistinguishable to destruction (both counted) | not-ready expiry retires the count; a still-queued `work` returns at start; a preparing `work` loses the hand-off and generates nothing |
| Healthy load vs wedged load | load has a 60 s kill deadline | unchanged; not-ready expiry never poisons, so a healthy load can finish |
| Owner unbind after the answer | `onDestroy` kills while `modelLoading` | unchanged (§13b limit 1) |
| Orderly destroy shuts `deadlineScheduler` (`PolishService.kt:623`) | `arm` after shutdown throws `RejectedExecutionException` | arming sits inside `accept`'s existing rollback; the request is released and the call throws, as an executor refusal does today |

### 5. Prove the high-risk premises

- **Single worker.** `PolishService.kt:90-92` `Executors.newSingleThreadExecutor`. `loadModel`, `work`, `qualify`
  and the destroy-time close all queue on it (`:256`, `:300`, `:624`, `:659`).
- **The request's timer starts at worker start.** `PolishService.kt:341-343`.
- **Counter sites (closed set).** `activeLocalRequests`: `++` `:252`; `--` `:261` (submission rollback) and `:350`
  (worker `releaseLocal`, guarded by `localReleased` (removed)). Hard expiry does not decrement (the process ends). Read by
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

**Chosen: one acceptance-anchored deadline that is non-poisoning through preparation up to the generation arm
(immediately before `polishWithS1`), then hands off to
the existing poisoning generation deadline; queue and preparation time are deducted; generation needs a minimum
budget.** This is deadline propagation (Google SRE book, "Addressing Cascading Failures", deadline propagation;
gRPC deadline guide): one deadline set at acceptance, elapsed time deducted at each hand-off, the remainder checked
before each stage.

1. **Acceptance deadline (`accept`).** For a local request, inside the existing `try` and before
   `executor.execute`, arm `deadline.arm(LocalPolishBudget.forModel(policy.model).hardMs)` (12 000 ms; shipped
   constant, no file read, #291 holds) whose expiry runs `expireNotReady` (proposed). Until generation takes over,
   this handle decides who answers: the worker's ordinary deliveries already go through `if (armed == null ||
   armed.cancel())` (`PolishService.kt:364`, `:372`), and `armed` now starts as this acceptance handle instead of
   null for local requests.
   - The request's count is released through one `OnceRelease` (proposed) per request (an `AtomicBoolean`-guarded
     `activeLocalRequests.decrementAndGet()`), used by the worker's `releaseLocal`, the submission rollback and the
     expiry. Exactly once by construction, whoever runs first; no path reasons about who decremented.
   - **`expireNotReady` (proposed), on `S1DeadlineThread`:** captures the fire time and `selectedRuntime`; releases
     the count; if `entry.cancellation.isCancelled`, releases the entry and stops (the owner already closed its
     ledger); otherwise `fallbackLane.answer(requestId, raw, options, PolishReason.LOCAL_NOT_READY, log)` whose sink
     rechecks `entry.cancellation`, then `entry.deliverOnce { deliver(callback, outcome.copy(diagnostics = …), log) }`
     and releases the entry. Diagnostics: `queueMs` = fire time minus `acceptedAtMs` (the worker may or may not have
     started), `generationMs` absent, runtime, last-load fields absent. No poison, no `endProcess`; an in-flight
     load continues under its own 60 s deadline.
   - **Submission failure** (arm or `executor.execute` throws): `settleSubmissionFailure` (proposed) returns true
     when no handle was armed or `handle.cancel()` returns true; then `release.release()`, release the entry and
     rethrow, as today. When it returns false the expiry already owns the answer, the count and the entry: return
     without throwing, so the owner receives one answer, not an answer plus a call failure.
2. **Worker start (`work`).** If the acceptance handle is already `EXPIRED` (read of `Handle.current`, not a
   claim), return at once without touching the entry, the count or the callback: the expiry owns all three. The
   budget-file read, configuration, ML Kit detection and deterministic cleanup then run under the still-armed,
   non-poisoning acceptance deadline, so a stall anywhere before the generation arm answers `LOCAL_NOT_READY` at
   acceptance + 12 s and never kills the process. The poisoning boundary is the generation arm in item 3, placed
   immediately before `polishWithS1`: from that arm on, prompt build, `debugStall` and `runtime.generate` are
   under the poisoning generation deadline, and `polishWithS1` re-checks `handle.current` immediately before
   `runtime.generate` and returns null without generating if it is `EXPIRED`.
3. **Native entry hand-off and minimum budget (`run`'s local adapter, after the existing `modelReady` check and
   before `polishWithS1`).** With a fresh clock reading `elapsed = now - acceptedAtMs`,
   `budget.generationBudgetAt(elapsed)` (proposed) returns the remaining pair `(cooperativeMs - elapsed,
   hardMs - elapsed)` or null when generation is refused:
   - Refused when `budget.cooperativeMs >= MIN_GENERATION_MS` (proposed, 2 000 ms) and the remaining cooperative
     budget is below `MIN_GENERATION_MS`. A budget already below the minimum (only the debug override can produce
     one, e.g. `polish-deadline-ms = 1`, budget (1, 2 001)) is never refused; its remainder is floored at 1 ms so the
     staged cooperative timeout (recipe step 1 and
     `PolishServiceDeviceTest.localTimingsFollowBackToBackRequestsAndTimeoutRecovery`) still reaches
     `LOCAL_TIMEOUT` whatever the queue was.
   - On refusal the adapter answers `LOCAL_NOT_READY` (the same attempt value the unloaded branch at
     `PolishService.kt:512-514` uses, so `run` builds the same `ProcessingUsage`: no attempted backend,
     `usedModel = false`) and logs `Local polish generation skipped: <n> ms left after <q> ms`. The answer then
     goes through the acceptance handle as an ordinary delivery. No poison, no exit.
   - Otherwise `enterGeneration` (proposed), claim-then-arm: `cancel()` the acceptance handle first. If that fails,
     the not-ready expiry already owns settlement: return `Lost` without generating (`work` delivers nothing). If it
     succeeds, the worker owns settlement from that instant: `work` sets `ownsSettlement` (proposed) and `armed =
     null` through the helper's `onClaimed` (proposed) callback, before any recompute or scheduling. With a second fresh clock
     reading the helper then requires BOTH the shipped acceptance deadline (`acceptedAtMs +
     LocalPolishBudget.forModel(model).hardMs`) and the effective generation hard deadline (`acceptedAtMs +
     budget.hardMs`) to be in the future and the cooperative gate to pass; otherwise `Refused` (a late scheduler can
     let `cancel()` win after the due time, so the claim alone proves nothing about time). A refusal delivers
     `LOCAL_NOT_READY` through the `armed == null` branch, non-poisoning. Otherwise it arms the generation deadline
     with the remaining hard budget (absolute expiry acceptance + hardMs); an arm that throws is caught inside the
     helper and returned as `ArmFailed` (proposed), which `work` delivers as one `UNEXPECTED` fallback through the
     `armed == null` branch, skipping native work. On `Armed(handle, cooperativeMs)` the handle becomes `armed`,
     whose expiry is the existing `expireLocal` (poison, answer `LOCAL_TIMEOUT`, end the process, #75); immediately
     before `polishWithS1` the adapter skips native work if `handle.current` is already `EXPIRED` (the expiry owns
     the answer). `polishWithS1` runs with the remaining cooperative budget (1 ms floor applies to the cooperative
     value only). Exactly one timer can ever act
     on a request: the acceptance timer only while its handle is unclaimed, the generation timer only after the claim.
     Between the claim and the arm the worker runs only arithmetic and `ScheduledExecutorService.schedule`, no
     native or blocking call, and no native call precedes the arm. (Round 2 rejected arm-then-cancel: both timers
     could fire across the hand-off and the speculative generation timer could poison before native entry.)
     `debugStall` stays inside `polishWithS1`, so a staged wedge is still under the poisoning hard timer as recipe
     steps 2-3 expect.
   - Why 2 000 ms, provisionally: S26 medians were 199 ms (GPU) and 435 ms (CPU) for the short fixture, 1,218 ms CPU
     for medium, and long dictation polish took 2.5-3.5 s (`polish-engines.md` FACT: measured-numbers-2026-08-28,
     FACT: residency-measured-2026-09-01). 2 s covers short and medium takes. A 3.5 s threshold would cover the long
     range but moves the shipped cutoff from 8 s to 6.5 s of elapsed time, giving up generation in that 1.5 s band.
     Broader device impact is NOT VERIFIED; §8 makes it observable and §13b records it.
4. **Absolute expiry vs delivery.** 12 s is when the request becomes eligible for expiry. Scheduler delay, the
   fallback lane's queue and its cleanup can delay delivery by their own durations; §13 bounds the measured delivery
   at 12 800 ms after the request call. The debug cooperative override above the shipped pair (recipe step 3,
   hard 22 s) applies only after the hand-off; before it, the shipped 12 s acceptance deadline applies.
5. **Debug staging (`loadModel`).** `debugLoadStall` (proposed) reads `files/debug/polish-load-stall-ms`
   (proposed), debuggable builds only, bounded like `debugStall` (1..`MAX_OVERRIDE_MS`), stretches a real successful
   load to that total duration from its start (logs `Debug load stall: load held to <n>ms`), sleeping on the worker
   inside the load's own 60 s deadline. It is the only way to stage a slow load on a phone or emulator whose load is
   fast; a release build never reads it.

**Rejected alternatives.**

- *One timer armed at acceptance whose action branches on phase at expiry (queued → not ready; generating → poison +
  exit).* Its duration must be known at acceptance, and the debug cooperative override is a file read that #291
  forbids on the binder thread; a phase flag read by the action also races the native entry. Two handles with an
  claim-then-arm hand-off give each timer one meaning and keep #291 intact.
- *A separate queue timer cancelled at worker start (round-1 draft).* Leaves configuration, detection and cleanup
  between worker start and native entry outside any non-poisoning bound, and arming the generation timer later than
  the queue sample shifts its absolute expiry (Codex grounded r1, P1).
- *Deduct queue time only (no acceptance timer).* Does not bound a load that itself exceeds 12-15 s: `work` never
  runs before the owner's watchdog.
- *Kill `:polish` on not-ready expiry.* Throws away a load that is healthy and bounded by its own 60 s deadline, and
  makes every slow-loading phone reload from scratch on every take.
- *Enter generation with any positive remainder.* The 50 ms case: a guaranteed cooperative timeout, `LOCAL_TIMEOUT`
  defect, process kill, cold reload on the next take.
- *Do not kill on a cooperative timeout after a shortened budget.* Contradicts #75's binding rule that a runtime is
  never reused after a cancelled generation.
- *Raise `PolishWatchdogBudget.LOCAL_MS`.* Violates the founder's 15 s ceiling (#510).
- *Move the load back to connect.* Reverses #621's memory decision.

## 3b. MANDATORY for placement-affecting plans — ownership justification

The acceptance deadline lives in `PolishService.accept` because acceptance is the only point that observes every local
request before the single worker, which may be busy loading, reaches it; the alternative was the session owner
(`TakePolishController`), but it already has the 15 s watchdog and cannot tell a queued request from a generating
one, so it could only shorten its own watchdog (violating the engine-first ordering #75 relies on). The budget
arithmetic and minimum threshold live on `LocalPolishBudget` in `polish/EngineDeadline.kt` because that type
already owns the local budget values and is pure, so JVM tests pin them; `OnceRelease` (proposed) and
`enterGeneration` (proposed) live beside `expireOnce` in the same file for the same reason. No coordinator and
no new file; `OnceRelease` is a three-line value type, not a manager.

## 4. MANDATORY — contract deltas

- **Engine reply contract (`IPolishService` local requests).** Before: answer within `hardMs` of WORKER START. After:
  answer within `hardMs` of ACCEPTANCE (plus fallback-lane cleanup time), whatever is queued ahead. Binder
  signatures unchanged.
- **`PolishReason.LOCAL_NOT_READY` producers.** Before: model not loaded or configuration mismatch at generation
  time. After: also (a) acceptance deadline expired before the worker reached the request, (b) less than
  `MIN_GENERATION_MS` (proposed) of cooperative budget left at native entry. Meaning to every consumer is unchanged:
  "the on-phone model could not serve this take; the text is deterministic". Channel stays `BREADCRUMB`.
- **`LocalPolishDiagnostics.queueMs` / `polish_queue_ms`.** Before: acceptance to worker start, always.
  After: the acceptance timer covers worker preparation through the generation hand-off. On an acceptance expiry,
  `queueMs` ends at timer fire even if preparation had started (then `polish_generation_ms` is absent and
  `polish_reason = LOCAL_NOT_READY`); on every other outcome it ends at worker start. Field shape and name
  unchanged; the meaning is documented in `telemetry.md` at ship.
- **`LocalPolishBudget`.** Gains `MIN_GENERATION_MS` (proposed) and `generationBudgetAt` (proposed). Existing `SHIPPED`,
  `forModel`, `fromOverride` unchanged.
- **`activeLocalRequests`.** Before: "accepted and not finished, queued or running". After: "accepted and not yet
  answered or released, queued or running"; a queue-expired request stops counting when the timer answers it.

## 5. MANDATORY — end-to-end state and lifecycle audit

| Population | Enumeration and answer |
|---|---|
| Every entry into `accept` | `polishRequest` :192, `polishRequestForTake` :204, `polishRequestWithCleanupForTake` :213. All local ones get the acceptance deadline. Early exits before registration (blank :227, null policy :233, poisoned :239, duplicate id :246) never count and never arm. |
| Every task that can sit ahead of a request on `executor` | `loadModel` (:659; 60 s deadline; sets `modelLoading`), another `work` (:256; its own generation deadline; counted), `qualify` (:300; `ProcessingQualificationTask` deadline; counted in `activeQualifications`), destroy-time close (:624; queued only after `destroyed`). For each, the queued request is either answered by its acceptance timer at 12 s or reached earlier by the worker. Enumerated, none unbounded. |
| Every decrement path of the request count | (a) submission rollback :261, (b) worker `releaseLocal` :347-351 and its `finally` :377, (c) NEW not-ready expiry. All three call the request's one `OnceRelease` (proposed), so the count drops exactly once whatever order they run in. The hard generation expiry still releases nothing itself (the process ends), as today. Rollback after a timer win does not rethrow (§3 item 1). |
| Every outcome path of `work` | NEW expired-at-start return; cancelled :353, poisoned :355, `run` result :358 (NEW: refusal inside the adapter; NEW: lost hand-off), cooperative timeout :360-363, healthy :364-367, exception :369-375 (NEW: now also setup throws), hard-expiry-owned :368. Each ordinary delivery claims the current handle (`armed.cancel()`), so a not-ready expiry and a worker delivery never both deliver; `deliverOnce` remains the second gate. |
| `onDestroy` in each interval (`PolishService.kt:596-617`) | Queued behind load, before timer: count > 0 and `modelLoading` → kill (unchanged). After not-ready expiry, load still running: count 0, `modelLoading` → kill (unchanged, §13b limit 1). Behind another local generation: that request is counted → kill. Behind qualification: `activeQualifications` > 0 → kill. Queue lost, `work` drained, nothing else: orderly close. After a gate refusal: `releaseLocal` ran before delivery, not loading → orderly close; the freshly loaded model is closed with the process as on every take. |
| Late completions | Worker reaching an expired request: returns at start, or loses the hand-off and generates nothing. Late acceptance timer after the hand-off: `expire()` refused. Late generation timer after a healthy delivery: refused as today. Late fallback-lane answer after owner cancel: sink rechecks `entry.cancellation`, and `cancel` also settles the lane token. Late answer after owner watchdog: owner ledger refuses it. |
| Async edge classes (code-design-rules RULE: async-edge-case-enumeration) | Interrupted: `:polish` killed mid-queue → owner `SERVICE_DIED` path, unchanged. Deleted: entry released by both timer and `work`; `release` is conditional and idempotent. Mutated: policy is frozen per request. Concurrent: CAS on the handle; `deliverOnce`. Absent: no model installed → load fails fast, `work` answers not-ready as today. Stale: a acceptance timer from an earlier request touches only its own entry and handle. |
| Model and warm variants | S1-mini and EG-1 Micro share `LocalPolishBudget.SHIPPED` (`polish/EngineDeadline.kt:18-21`), so the acceptance deadline and gate are identical. Warm-at-connect (`TakePolishController.kt:186-195`): the load usually finishes before the request; queue near 0, no behaviour change. Load-at-request (#621 default): the case this fixes. A local request queued behind Cloud/Off/CloudUnconfigured work (policy changed between takes on one live process, rare): cloud work bounds itself at 30 s, so the acceptance deadline answers at 12 s. |
| Pre-generation stages inside the worker | Budget-file read (`localBudget`, `:427-433`, debug only), `configuration`/`installedS1Sha256` (`:329-339`), ML Kit detection and cleanup (`:506-511`), prompt build (`:847-861`). All except the prompt build run before the generation arm under the still-armed, non-poisoning acceptance deadline: a stall in any of them answers `LOCAL_NOT_READY` at acceptance + 12 s without a kill. From the generation arm onward, prompt build, `debugStall` and native generation are covered by the poisoning timer; the handle is checked again immediately before `runtime.generate`. |
| Deadline-thread backlog | `S1DeadlineThread` is single (`:154-157`). A not-ready expiry can wait behind another expiry action (`expireLocal` runs the fallback cleanup synchronously, `:406-412`); that only happens when another request has already poisoned the process, which ends 300 ms later. Fallback-lane answers are FIFO behind earlier lane cleanups (`PolishFallbackLane.kt:64-80`); each is bounded by cleanup time. Destruction with a pending lane answer: `onDestroy` closes the lane behind its answers and bounds the close at 5 s (`:620`, `:637-643`). |
| Cancellation and id reuse | Owner cancel before expiry: `registry.cancel` signals the entry's token (`PolishRequestRegistry.kt:37-39`); the timer still retires the count and skips the answer. Cancel after the lane answer is queued: `fallbackLane.cancel(requestId)` settles the token (`PolishFallbackLane.kt:95-100`). Id reuse: owner ids come from `PolishRequestIdSource` and are unique per process; a stale expiry touches only its own `entry` and callback, and `registry.release` is conditional on the same entry. |
| Load failures | Configuration throw (`:704`), selection null (`:720-725`), init failure (`:758-765`): `loadModel` returns fast; the worker reaches the request, which answers `LOCAL_NOT_READY` through the existing unloaded branch. Release failure (`:761`, `:767`): process ends; owner sees `SERVICE_DIED`. The gate path carries the same `ProcessingUsage` as today's unloaded branch (`attemptedBackend` null, load evidence from `lastLoadObservation` when it matches). |
| Debug override interplay | `fromOverride` changes the cooperative and hard pair read in `work`; the acceptance deadline uses the shipped hard budget. With an override above the shipped pair (staging recipe step 3) the acceptance deadline only matters if native entry has not happened by 12 s; after the hand-off the generation phase keeps the override minus elapsed time. With an override below the minimum (step 1), generation is never refused and its remainder floors at 1 ms. Recorded in §13b. |

## 6. MANDATORY — downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| Reply within 12 s of acceptance | `TakePolishController` listener `:346-394` | claims first answer | same; now wins before the watchdog | No | device test outcome timing |
| `LOCAL_NOT_READY` new producers | `TelemetryChannels.of` `:77-91` | BREADCRUMB | same | No | existing `TelemetryChannelsTest` |
| `LOCAL_NOT_READY` user notice | `PolishFailure` mapping (`PolishFailureTest.kt:46, :120`) | "isn't ready yet. Try again in a moment." | same | No | existing test |
| `processing = null` on not-ready expiry | `ProviderConfigurationRepository.recordProcessing` `:273` | writes nothing for null local usage | same | No | §2.5 Q5 evidence |
| `polish_queue_ms` endpoint on not-ready expiry | `LocalPolishDiagnostics.properties` → PostHog/Sentry | acceptance→worker start | acceptance→timer fire, generation absent | No (doc in `telemetry.md`) | device test asserts `queueMs >= 12 000` and `generationMs == null` |
| `activeLocalRequests` meaning | `onDestroy` / `mustKillEngineOnDestroy` | kill when > 0 | same rule, count retired by timer | No | `EngineDeadlineTest` ownership rows |
| `LocalPolishBudget` additions | `PolishService.work`/`run`, `EngineDeadlineTest` | n/a | use `generationBudgetAt`, `MIN_GENERATION_MS` | Yes | budget rows |

## 7. MANDATORY — failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| Load still running at 12 s | `loadModel` slow | acceptance timer | deterministic text at ~12 s, "the on-phone model isn't ready yet. Try again in a moment." | History row with deterministic text; no qualification write | next take loads again |
| Load done, < 2 s left | slow load | `work` gate | deterministic text right after the load, same notice | usage with no attempted backend (as today's not-ready) | next take |
| Load done, ≥ 2 s left, generation slow | runtime | cooperative/hard timer with remaining budget | deterministic text by 12 s, `LOCAL_TIMEOUT` defect, process ends (unchanged #75) | unchanged | fresh process next take |
| Load wedged > 60 s | vendor | load deadline | already answered not-ready at 12 s; process ends later | unchanged | fresh process |
| Scheduler shut down at accept | orderly destroy race | `accept` rollback | owner `CALL_FAILED` fallback (as an executor refusal today) | none | next take |
| Fallback lane closed | destroy | `PolishFallbackLane` refusal | raw words from the refusal thread (existing lane contract) | none | n/a |
| Owner cancels a queued take | user Cancel / take ends | `registry.cancel`, acceptance timer | nothing (take cancelled); timer retires the count silently | none | n/a |

Caller-level outcome (the only external caller is `TakePolishController`'s listener): every row above reaches it as
one `PolishOutcome`; it claims, restores vocabulary, applies casual ending and snippet restore, and publishes
(`TakePolishController.kt:346-394`, `:442-462`). A snippet marker lost in the deterministic text still downgrades to
`OUTPUT_REJECTED` there, unchanged.

User-facing copy is the existing `LOCAL_NOT_READY` sentence; no new string, so `content-brand.md` and macOS copy
are not affected.

## 8. MANDATORY — caller-visible signals audit

- `PolishOutcome.reason = LOCAL_NOT_READY` with `diagnostics.generationMs == null` and `queueMs >= hardMs`: the
  acceptance deadline answered. With `queueMs < hardMs`, `generationMs == null` and a non-zero `latencyMs`: the
  gate refused at native entry (worker-start queue time plus preparation exceeded the cut-off; the local log line
  names both). Both are readable in PostHog `dictation.terminal`
  (`polish_reason`, `polish_queue_ms`, `polish_generation_ms`).
- `polish_wait_ms` (owner side) on these takes is < 15 000; the absence of `WATCHDOG_TIMEOUT` defects on cold
  loads is the production signal for §13.
- `PolishOutcome.processing`: null on not-ready expiry (no evidence), usual not-ready usage on gate refusal.
- `latencyMs`: 0 on not-ready expiry (fallback-lane outcome), elapsed in `run` on gate refusal. Not a new meaning.
- Log lines: `Local polish acceptance deadline expired for request <id>; answering not-ready` and `Local polish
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
   - `LocalPolishBudget`: add `MIN_GENERATION_MS` (proposed) `= 2_000L` and `generationBudgetAt(elapsedMs: Long):
     LocalPolishBudget?` (proposed) implementing §3 item 3 (refusal rule, 1 ms floor for sub-minimum budgets).
   - Add `OnceRelease` (proposed): `class OnceRelease(private val action: () -> Unit) { fun release() }`, runs
     `action` at most once (CAS on an `AtomicBoolean`).
   - Add `enterGeneration(acceptance: EngineDeadline.Handle?, budget: LocalPolishBudget, acceptedAtMs: Long, nowMs: () -> Long,
     arm: (Long) -> EngineDeadline.Handle, onClaimed: () -> Unit)` (proposed) returning a sealed result `Lost | Refused |
     ArmFailed | Armed(handle, cooperativeMs)` per §3 item 3 (claim, `onClaimed`, recompute against both deadlines,
     gate, arm with the throw caught).
   - Add `settleSubmissionFailure(acceptance: EngineDeadline.Handle?): Boolean` (proposed) and
     `expireNotReadyOnce(cancelled: () -> Boolean, release: OnceRelease, retire: () -> Unit, answer: () -> Unit)`
     (proposed: release the count; if cancelled, `retire()` the entry and stop; else `answer()`), the production
     branches the service calls, so JVM rows drive them directly.
   - Add `beginLocalWork(acceptance: EngineDeadline.Handle?): Boolean` (proposed): false when the handle is
     `EXPIRED`.
2. `app/src/main/java/com/envi/wispr/polish/PolishService.kt`
   - `accept`: for `tracksLocal`, create the request's `OnceRelease` (proposed) after the increment; inside the
     existing `try`, arm the acceptance deadline (expiry = `expireNotReady`) before `executor.execute`; pass the
     handle and the release to `work`. Catch: `if (settleSubmissionFailure(acceptance)) { release?.release();
     registry.release(entry); throw failure }`, else return. `accept` gains no `localBudget(` and no
     `fallbackLane.answer(…) { deliver(callback, it, log) }` text; the executor lambda passes a supplier
     `{ localBudget(effectivePolicy) }` to `work`, so the lambda still holds exactly one `localBudget(effectivePolicy)`
     and `DeterministicFallbackTest` holds unchanged.
   - New private `expireNotReady` (proposed) per §3 item 1, built on `expireNotReadyOnce` (proposed); the lane sink rechecks
     cancellation and releases the entry in its `finally`; if submitting to the lane throws before the sink takes
     ownership, the same cancellation-checked sink runs with the raw words and `LOCAL_NOT_READY` and retires the
     entry in its `finally` (`PolishFallbackLane.answer` catches `RejectedExecutionException` itself today, so this
     is a trivial guard).
   - `work`: new parameters `acceptance: EngineDeadline.Handle?`, `release: OnceRelease?` and the budget supplier;
     first statement returns when `!beginLocalWork(acceptance)`; `armed` starts as `acceptance`
     (`var`, replacing today's `val armed = … deadline.arm(budget.hardMs)` at `:341-343`); `releaseLocal` calls
     `release?.release()`; a local `ownsSettlement` (proposed) flag starts false for local requests (true for
     non-local ones), turns true when the worker claims the acceptance handle (`armed.cancel()` at delivery, or the
     `onClaimed` callback of `enterGeneration`), and turns false again as soon as the generation handle is installed
     in `armed`; once generation is armed, only a successful `cancel()` of that handle restores worker ownership.
     The cooperative-timeout branch calls `expireLocal` only after that successful claim (today `armed?.cancel()` is
     ignored and `deliverOnce` alone arbitrates). In the `finally`, `releaseLocal()` and `registry.release(entry)`
     both run only when `ownsSettlement`: a hard-timer winner retains the count and the entry until the process
     exits (an explicit owner cancel may still remove the entry), so `onDestroy` cannot see zero active requests
     while the expiry is between winning its handle and setting `poisoned` (Codex r4; the same window exists today
     because the current `finally` releases unconditionally). Test row: expiry wins the handle and pauses before
     poison, the worker exits, the count and the entry remain.
     Setup (`configuration`, `installedS1Sha256`, the budget supplier) moves inside the existing `try`, after the
     start check, so a throw there is delivered as `UNEXPECTED` through the handle instead of escaping with the
     count held.
   - `run` / local adapter: receives `acceptedAtMs` and a hand-off callback that performs §3 item 3 and replaces
     `armed`; the existing generation `expireLocal` closure is built in `work` and passed in.
   - `loadModel`: call `debugLoadStall` (proposed) after the 60 s stall deadline is armed and before
     `S1ModelSelector.resolve`; new private `debugLoadStall` mirroring `debugStall` with
     `files/debug/polish-load-stall-ms` (proposed).

Tests (2 files):

3. `app/src/test/java/com/envi/wispr/polish/EngineDeadlineTest.kt` — new rows (§11).
4. `app/src/androidTest/java/com/envi/wispr/polish/PolishServiceDeviceTest.kt` — new staged-load cases (§11).

Docs (1 file in PR): this plan. At ship, in the main checkout: `.claude/knowledge/polish-engines.md` FACT:
the-polish-budgets (acceptance-anchored contract, minimum generation budget), `.claude/knowledge/telemetry.md`
(`polish_queue_ms` endpoint on not-ready expiry), `.claude/knowledge/device-testing.md` FACT: the-staged-polish-timeout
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
   For every device case A-D the test first confirms the staged load ran (the `Debug load stall of <n>ms before
   model load` stall-entry log line for that run) and reads the outcome's `queueMs`, so a slow real load that lands
   a case on the wrong branch fails as "wrong branch", never as a pass.
   - R1: remove the acceptance arm in `accept` → device case A's 12 800 ms callback bound fails (the owner-side
     watchdog would win); source row red.
   - R2: `beginLocalWork` returns true for an expired handle → JVM row "an expired request never begins" red; the
     service calls this helper, so the row drives the production branch.
   - R3: `generationBudgetAt` returns the unmodified budget → arithmetic row red; device case D (6 s load + 30 s
     generation stall; the test verifies the hand-off happened via the `queueMs` and the `LOCAL_TIMEOUT` reason)
     answers at ~18 s instead of ≤ 12 800 ms. Case C is the success control, not a revert catcher.
   - R4: refusal disabled → gate row red; device case B (8.5 s staged load plus a 30 s `polish-stall-ms`). Baseline
     oracle: the `Local polish generation skipped` log for that request, `isLocalModelReady()` true, the same pid
     answers a follow-up. Under R4: the `Debug stall of 30000ms before local generation` log, `LOCAL_TIMEOUT`, and a
     new pid.
   - R4b: the sub-minimum floor removed → JVM gate row at elapsed 1 ms with a 1 ms override red. (A device run can
     still hit elapsed 0, so the existing recovery device test is a corroborating control, not the catcher.)
   - R5: the CAS guard inside `OnceRelease` removed → row "timer, worker and rollback all release, count drops by
     one" red.
   - R6: `settleSubmissionFailure` returns true unconditionally → row driving it after a timer win (expect false)
     red.
   - R7: `expireNotReadyOnce` ignores `cancelled` → row asserting zero `answer()` calls after cancel red.
   - R8: `enterGeneration` arms before claiming → row firing the acceptance timer between the two steps (via
     `ManualDeadlineScheduler`) asserts the generation timer never exists for a lost claim and the losing timer
     neither answers nor poisons; red.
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
     Expect `Local polish acceptance deadline expired`, `reason=LOCAL_NOT_READY`, owner `polish_wait_ms` < 15 000, no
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
| `EngineDeadlineTest.aQueuedRequestIsAnsweredNotReadyAtItsAcceptanceDeadline` (proposed) | Product Outcome | timer first: one release, one answer, worker's later `cancel()` false | R5 |
| `EngineDeadlineTest.anExpiredRequestNeverReachesTheWorkersPreparation` (proposed) | Product Outcome | expired handle: zero preparation, zero count change | R2 |
| `EngineDeadlineTest.elapsedTimeIsDeductedFromBothBudgets` (proposed) | Product Outcome | `generationBudgetAt` arithmetic at 0, 5 000, 8 500, 11 900 ms | R3 |
| `EngineDeadlineTest.generationNeedsTheMinimumBudget` (proposed) | Product Outcome | refusal boundary at `MIN_GENERATION_MS`; 1 ms override never refused at elapsed 0 and 1 | R4, R4b |
| `EngineDeadlineTest.eachRequestReleasesItsCountOnce` (proposed) | Product Outcome | `OnceRelease` under timer + worker + rollback | R5 |
| `EngineDeadlineTest.aRefusedSubmissionAfterTheTimerWonLeavesTheAnswerToTheExpiry` (proposed) | Product Outcome | rollback branch after timer win | R6 |
| `EngineDeadlineTest.aCancelledQueuedRequestIsRetiredSilently` (proposed) | Product Outcome | count released, zero callbacks | R7 |
| `EngineDeadlineTest.generationStartsOnlyAfterTheWorkerClaimsTheRequest` (proposed) | Product Outcome | claim-then-arm; acceptance expiry before the claim → `Lost`, no generation handle, no poison | R8 |
| `EngineDeadlineTest.aThrowingGenerationArmAfterTheClaimIsSettledOnce` (proposed) | Product Outcome | `onClaimed` ran, `ArmFailed` returned, no native start | R9: arm throw propagates out of `enterGeneration` |
| `EngineDeadlineTest.aLateClaimPastEitherDeadlineIsRefused` (proposed) | Product Outcome | claim wins after acceptance + 12 s (late scheduler) or after the override's hard deadline → `Refused`, no arm | R10: drop the post-claim deadline check |
| `EngineDeadlineTest.aHardTimerWinnerKeepsTheCountUntilTheProcessEnds` (proposed) | Product Outcome | generation expiry wins its handle and pauses before poison; worker exits; count and entry remain, so destruction still takes the kill path | R11: `finally` releases the count unconditionally |
| `EngineDeadlineTest.theAcceptanceDeadlineIsWiredIntoAcceptAndWork` (proposed) | Drift Guard | source wiring in `accept`, `work`, adapter | R1 |
| `PolishServiceDeviceTest.aSlowLoadIsAnsweredNotReadyBeforeTheWatchdog` (proposed) | Product Outcome | case A, 13 s staged load: `LOCAL_NOT_READY` ≤ 12 800 ms after the call, `generationMs == null`, a follow-up request on the same connection is answered | R1 |
| `PolishServiceDeviceTest.aShortRemainderSkipsGenerationAndKeepsTheProcess` (proposed) | Product Outcome | case B, 8.5 s load + 30 s generation stall: not-ready with `queueMs` < 12 000 and model ready, same pid answers a follow-up | R4 |
| `PolishServiceDeviceTest.aModestLoadStillPolishesWithinTheAcceptanceBudget` (proposed) | Product Outcome | case C, 3 s load: POLISHED, total < 12 s (success control) | none alone |
| `PolishServiceDeviceTest.aWedgedGenerationAfterAQueueStillExpiresAtTheAcceptanceDeadline` (proposed) | Product Outcome | case D, 6 s load + 30 s `polish-stall-ms`: `LOCAL_TIMEOUT` ≤ 12 800 ms after the call, process replaced, next request healthy | R3 |
| `PolishServiceDeviceTest.localTimingsFollowBackToBackRequestsAndTimeoutRecovery` (existing) | Product Outcome | 1 ms override still reaches `LOCAL_TIMEOUT` and recovers | R4b |
| `DeterministicFallbackTest` (existing) | Drift Guard | #291 shape of `accept` still holds | n/a |

## 12. Blast radius & rollback

- Touched: `:app` `polish` package, `:polish` process only (2 production files).
- Deliberately not touched: AIDL, the session owner, telemetry routing, watchdog values, load deadline, destroy
  rule, cloud polish (acceptance deadline is local-only), qualification.
- Revert: `git revert <merge sha>`; no schema, preference or persisted-state change, so a revert needs no migration.

## 13. Ship criteria specific to THIS change

**Target:** Pass if a local request staged behind a 13 000 ms model load receives `LOCAL_NOT_READY` from the engine at most 12 800 ms after the request call with `generationMs` absent, an 8 500 ms load receives `LOCAL_NOT_READY` with 0 process exits, and a 3 000 ms load receives `POLISHED` within 12 000 ms | Verify: `~/Android/sdk/platform-tools/adb -s emulator-5556 shell am instrument -w -e class com.envi.wispr.polish.PolishServiceDeviceTest com.envi.wispr.test/androidx.test.runner.AndroidJUnitRunner`

- [ ] A slow first polish on a phone hands Meera her words at about 12 s with the "isn't ready yet" notice, not 15 s.
- [ ] Confirmed on the Android 16 emulator with the staged-load recipe (§11.1), plus `./gradlew :app:testDebugUnitTest`
      green with the count reported.

## 13b. Known limits

1. **The model still leaves after each take.** The owner unbinds `:polish` at take end and `onDestroy` kills the
   process while a load is still running (#344). On a phone whose load exceeds about 12 s, every take answers
   not-ready and the load never completes inside a take. Today the same kill happens at 15 s after the watchdog;
   this change makes the answer earlier and honest but does not make such a phone polish. A narrow band gets
   worse (Codex code r1): a load finishing between about 12 s and 14 s followed by a short generation could still
   polish before the 15 s watchdog on `origin/main`; now the take answers not-ready at 12 s, the owner unbinds and
   the load is killed, so on a phone whose loads sit in that band every take falls back. Fixing it needs a
   residency or destroy-rule decision (outside #632's scope; owned by #621's memory design).
2. **`MIN_GENERATION_MS` is a prediction.** 2 000 ms is based on S26 generation times. A short take with 1.5 s left
   that would have polished now gets deterministic text. Observable through `polish_queue_ms` and
   `polish_generation_ms`; revisit with field data.
3. **Durations, not absolute expiry.** The engine's 12 s is measured from acceptance, after the owner's watchdog
   was armed and the warm-up and request binder calls ran. A Binder stall above about 3 s can still let the
   watchdog win (pre-existing, `polish-engines.md` FACT: the-polish-budgets).
4. **The debug cooperative override does not move the acceptance deadline.** It uses the shipped hard budget so `accept`
   keeps #291's no-file-read rule.
5. **Admission racing destruction is unchanged.** `accept` does not take `loadLock`, so a request admitted while
   `onDestroy` is deciding can miss the kill check, as today. The new arm cannot make it worse: after the orderly
   branch's `deadlineScheduler.shutdownNow()` the arm throws and the request rolls back through
   `settleSubmissionFailure`. Ordering admission against destruction is a pre-existing lifecycle question, not #632's.
6. **The not-ready answer still runs language detection.** It comes from the fallback lane, whose deterministic
   cleanup uses the ML Kit detector. If the worker is stalled inside a cold detector initialization that holds the
   detector's lock, the lane answer waits behind it and the 15 s watchdog can still win (Codex code r1, HYPOTHETICAL:
   needs a multi-second detector initialization overlapping the 12 s expiry; it fails loudly as `WATCHDOG_TIMEOUT`
   with the deterministic text). Device case A measures the lane answer with a cold detector.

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
- [x] Self-reviewed to all-clear before any reviewer saw it
