# Issue #639 — Keep local polish ready on phones whose Play memory limit allows it — 2026-12-15

GitHub issue: `#639`. Tier: LARGE. Status: DRAFT.

## Preface — Lane + Hardware UAT declaration

**Lane:** Code

**PAR rows closed:** `none`.

**Hardware UAT:** Y. On the S26, with the default "Unload model after" setting, the user dictates one sentence into
Messages and the polished text lands about as fast as it did on 0.4.0, three times in a row, with no dictation lost.

## Preface — User Rubric

1. **Who:** Priya Ramachandran, staff engineer, replying in Slack from a recent 12 GB Galaxy. She just stopped talking and is
   looking at the text box.
2. **Why:** "It used to appear right away. Now I sit and wait."
3. **How invoked:** the side button or bubble, many times a day, already in the target app.
4. **Apps:** Slack, Gmail, Messages, Chrome, WhatsApp.
5. **Natural input:** "ship it after lunch"; "can you move the sync to three"; "I'll review the PR tonight"; "tell them we're
   good on the rollout"; "thanks, that worked".
6. **Success:** she notices nothing; the text is there.
7. **Wrong, not broken:** text arrives correct but three seconds late, so she goes back to typing short replies.
8. **Power-user hack:** choosing "Never", which fixes the wait but keeps the speech model loaded all day.
9. **Control:** automatic. The "Unload model after" setting stays; no new setting.

**Cross-persona:** Priya, Aaron and Marcus want speed. Meera and Frank, on 6 GB phones, need other apps to stay alive and
keep today's behaviour. Dr. Vasquez is unaffected: nothing new leaves the phone. Resolution: decide by the phone's own limit.

## 0. TL;DR

0.4.1 (#621) loads local polish only after speech is released, on every phone. The load now sits inside the user's wait: 0.8
to 3.3 s per dictation. Google's limit rises with phone memory and the cost of polish depends on the engine, so many phones
can hold both. This change decides once per take, from total memory, engine and dictionary use, whether both fit. If they
fit, polish loads while the user speaks, as in 0.4.0. Otherwise nothing changes. Proof: measured private memory under the
limit on each admitted combination, and a polish queue time near zero.

## 1. Problem

Production PostHog, 30 days to 2026-12-15, known test installs excluded, successful local polish, medians:

| Engine | 364 wait / queue | 368 wait / queue | 371 wait / queue |
|---|---|---|---|
| S1-mini GenieX | 513 / 0 ms (n=597) | 4,961 / 3,338 ms (n=35) | 3,342 / 2,552 ms (n=37) |
| S1-mini portable CPU | 1,287 / 0 ms (n=105) | 7,329 / 3,101 ms (n=14) | 6,112 / 2,647 ms (n=9) |
| EG-1 Micro MNN | 2,204 / 0 ms (n=200) | 3,413 / 756 ms (n=5) | 2,732 / 908 ms (n=64) |

20 of 21 installs present before and after got slower. These counts are small after the change.

## 2. Goals & non-goals

### 2.1 Goals
- **G1.** On an admitted take, local polish is warmed at connect and speech is not released for it.
- **G2.** Admit only combinations whose measured summed `RssAnon` + `VmSwap` (external) stays under the phone's Play limit.
- **G3.** Every other take behaves as on 0.4.2, including every 6 GB phone.
- **G4.** Production data can tell the two modes apart.

### 2.2 Non-goals
- Speeding up phones that cannot hold both. They keep the 0.4.2 wait.
- Reducing the speech model's own memory (#627), the 12 s acceptance deadline (#632), or engine speed.
- Changing the "Unload model after" choices, default or copy.

## 2.5 Grounding brief

### 1. Producer → owner → consumer
- Setting: `SpeechModelUnload.keepsModelsLoaded`, held by `SpeechModelKeepAlive`, read through
  `SessionHost.speechModelKeepsModelsLoaded` (implemented in `DictationSessionService`).
- Decision point 1: `DictationSessionCoordinator.onPolishConnected` passes `warm` to `TakePolishController.connected`.
- Decision point 2: the speech result handler in `DictationSessionCoordinator` calls `speechModelReleaseForLocalPolish` and
  `PipelineBindings.releaseSpeech`.
- Consequence: `TakePolishController` sends `warmUpWithPolicy` at the request's turn when `warmedAtConnect` is false. The
  load then queues ahead of the request on the single worker in `PolishService`.
- Setup's `EngineWarmUp` reads the same setting. It holds its own bindings through Practice and stays as it is.
- `SpeechModelKeepAlive.releaseForLocalPolish` and `SpeechModelKeepAlive.backgrounded` also read the setting.

### 2. Existing authority
No code in `app/src/main` reads total memory (`grep -rn totalMem app/src` hits test sources only). `DictionaryMemoryAdmission`
admits by free memory, a different question. `DeviceTier` classifies processors, not memory. New authority proposed.

### 3. Prior attempts and binding decisions
- #72: warming at connect was the fastest of four measured moments.
- #621 (founder 2026-12-11): phone performance is the default; Never is the opt-in for both models loaded. Still binding
  as a setting. This plan narrows how phone performance is applied, on new evidence (§1) and the published limits.
- #621 plan recorded the same limits for 12 GB and 16 GB phones but applied the 6 GB answer everywhere.

### 4. Boundaries
- The decision is made in the main process. The engine runs in `:polish`, speech in `:asr`, dictionary in `:dictionary`.
- The setting can change mid-take, so the decision is frozen per take.
- `loadFirstS1Backend` tries CPU at once when GPU fails, in the same load, which costs about 450 MiB more.
- `IPolishService.isLocalModelReady` is process-wide and names no backend, and setup's binding can leave a CPU fallback
  resident for the next take, so it cannot approve an early load. Binder calls never run on main.

### 5. High-risk premises
- Limits, read 2026-12-15 from Play Console Help answer 18852573, by total memory in MB, lower bound included:
  4800 to 6800: 1.25 GB; 6800 to 9216: 1.5 GB; 9216 to 14336: 1.75 GB; 14336 to 18432: 2 GB. Above 18432 the page prints N/A.
  Decimal GB is assumed, the stricter reading: 1,192, 1,430, 1,668 and 1,907 MiB.
- The page does not say whether processes are summed. Summing is the stricter reading and is kept.
- S26 (EG-1 Micro, dictionary on, 0.4.0+367, 1,803 samples): peak 1,553 MiB = main 86, `:asr` 1,054, `:audio` 63, idle
  `:polish` 85, `:dictionary` 265. `:polish` with EG-1 loaded peaked at 174. Speech without dictionary peaked at 1,288.
- Polish private memory, 2026-12-13 bench process: EG-1 187 to 212 MiB, S1 GPU 361, S1 GenieX CPU 819, S1 portable 721.
- EG-1's first load builds its weight cache with a temporary private peak near 830 MiB (2026-12-13 bench).
- NOT VERIFIED: how Google sums processes for enforcement. Our sum is a conservative lab budget, not Play's own number.
- NOT VERIFIED: the sum on a real phone with both loaded, for any engine. Chunk 1 measures it before any rule ships.

## 3. Design

One pure decision, `ModelResidency` (proposed), with two answers: both models, or one at a time.

Inputs: the user's setting, total memory, the take's local model and expected backend, and whether a learned-word checker
will warm for this take. Rule: Never gives both. Otherwise both only if
`speech baseline + polish cost + dictionary cost <= Play limit for this memory size`, else one at a time.

- Costs are named constants, each the highest reading from chunk 1, with the receipt cited beside it.
- Polish cost comes from an exhaustive `when` over `S1RuntimeKind` and expected backend, so a new engine does not compile
  until someone gives it a cost.
- The early load tries only the first backend the frozen policy allows, so it can never load more than was budgeted. A
  new appended call, `warmUpFirstBackend` (proposed), does this; the stored configuration stays the full one, so the later
  request matches it. A failed early load leaves nothing resident.
- Automatic admission keeps speech only after the early attempt reports readiness for the frozen model configuration and
  the exact backend used to calculate its budget. A second appended call, `isLocalModelReadyOn` (proposed), answers that;
  the process-wide ready flag is not used. The early path reuses a resident model only if that backend matches.
- `TakePolishController` asks at the transcript, off the main thread, bounded at 250 ms. An unfinished, failed, mismatched
  or late answer follows the one-at-a-time route: both speech bindings go, then the ordinary full-order warm-up runs.
- A take frozen with Never uses the existing full-order warm-up at connect and keeps speech bound through transcript
  delivery. The first-backend load and the ready check apply only to automatic memory-based admission.
- EG-1 with no finished weight cache: one at a time, so the cache build never runs beside speech.
- Unreadable or zero total memory, or under 6800 MB: one at a time. Above 18432 MB: the 16 GB limit is used.

Expected result from today's readings, to be confirmed or corrected by chunk 1:

| Phone memory | EG-1 | S1 GPU | S1 CPU | With dictionary checker |
|---|---|---|---|---|
| 6 GB | one | one | one | one |
| 8 GB | measure, about 1,377 of 1,430 | one | one | one |
| 12 GB | both | both, about 1,564 of 1,668 | one | EG-1 only if measured, about 1,642 |
| 16 GB | both | both | one unless measured | EG-1 and S1 GPU |

The coordinator freezes the answer beside the take's polish policy, before polish connects. Both decision points use it.

**Bucket or pipe:** pipe. The wait is created by a rule that ignores memory size and engine. Fixing that rule removes the
wait where it is avoidable.

**Rejected:**
- Restore 0.4.0 for everyone: breaks the limit on 6 GB and 8 GB phones.
- A phone-memory cut-off alone: S1 on a CPU would exceed the 12 GB limit.
- Start the load at Stop: still overlaps speech, and hides only part of the load.
- Tell users to choose Never: leaves the default slow.

## 3b. Ownership justification

The decision lives in `settings`, beside `SpeechModelUnload`, because it refines what that setting means on this phone; the
alternative was `DeviceTier`, but that answers a processor question and is fixed per process, while this varies per take.

## 4. Contract deltas

- `SessionHost.speechModelKeepsModelsLoaded` (removed) becomes `modelResidency` (proposed): "for this take, may speech and
  polish be loaded together", no longer "did the user pick Never".
- `SpeechModelKeepAlive.releaseForLocalPolish`: checks the active take and releases without rereading the setting, so a
  mid-take switch to Never cannot keep speech beside polish. The setting still controls idle retention.
- `IPolishService` gains two appended methods; nothing above them changes.
- `SpeechModelKeepAlive.backgrounded`: unchanged. The default still lets idle speech go in the background.
- `dictation.terminal` gains `model_residency` (proposed), closed values `both` and `one`.

## 5. State and lifecycle audit

- **Setting changed mid-take:** frozen answer is used; the hold still follows the new setting at once.
- **Cancel, no speech, failure before a transcript:** polish was warmed and is unbound with the take, as in 0.4.0.
- **Polish dies while speech runs:** existing loss latch; deterministic text is published.
- **Speech dies while polish is loading:** existing speech failure path; unbind releases polish.
- **After an admitted take:** polish leaves with its binding; speech stays for the user's "Unload model after" time.
- **Early load fails or is unfinished at the transcript:** the take becomes one at a time, as designed in §3.
- **Recovery replay and setup:** both unchanged.
- **Model swap revokes a binding:** unchanged, owned by `EngineBindings`.
- **Low memory signal mid-take:** hold goes; the take keeps its own binding, as today.

## 6. Downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| Frozen residency | `DictationSessionCoordinator.onPolishConnected` | warms only for Never | warms when both fit | Yes | `OneHeavyModelAtATimeTest` |
| Frozen residency | speech result handler | releases unless Never | releases only for one at a time | Yes | same |
| Early load | `TakePolishController` | full warm-up at connect | first backend only, then a ready check | Yes | `OneHeavyModelAtATimeTest` |
| Release contract | `SpeechModelKeepAlive` | rereads the setting | obeys the frozen take | Yes | `SpeechModelKeepAliveTest` |
| Appended call | `PolishService` | absent | loads the first candidate only | Yes | `PolishServiceDeviceTest` |
| `model_residency` | telemetry allowlists | absent | closed set | Yes | `PostHogSchemaTest` |

## 7. Failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| Total memory unreadable | `ActivityManager` (external) | coordinator | 0.4.2 wait | none | next take |
| GPU load fails on an admitted phone | `:polish` load | controller | 0.4.2 wait, polished text | as today | speech released, full order |
| Android kills `:polish` for memory | system | controller | cleaned text without polish | History as today | next take |
| Android kills `:asr` for memory | system | coordinator | existing speech failure and recovery | recovery audio | existing |

## 8. Caller-visible signals audit

- `model_residency` absent means the take did not use local polish, or an older build.
- `polish_queue_ms` near zero is expected for `both`; a high value there is a defect.

## 9. Fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Memory unreadable | one at a time | constant | behaviour already in production | always | n/a | coordinator |
| Early load not ready | `isLocalModelReadyOn` | `PolishService` | the process that owns the model | yes for the frozen configuration and budgeted backend within 250 ms | one at a time | controller |

## 10. File-by-file changes

Production:
- `app/src/main/java/com/envi/wispr/settings/ModelResidency.kt` (proposed): limits, costs, pure decision.
- `app/src/main/java/com/envi/wispr/ui/SessionHost.kt`, `app/src/main/java/com/envi/wispr/ui/DictationSessionService.kt`:
  replace the old question; read total memory.
- `app/src/main/java/com/envi/wispr/ui/DictationSessionCoordinator.kt`: ask once, use the frozen answer twice.
- `app/src/main/java/com/envi/wispr/ui/TakePolishController.kt`: early first-backend load and the ready check.
- `app/src/main/java/com/envi/wispr/asr/SpeechModelKeepAlive.kt`: the release contract in §4.
- `app/src/main/aidl/com/envi/wispr/polish/IPolishService.aidl`, `app/src/main/java/com/envi/wispr/polish/PolishService.kt`:
  the two appended calls.
- `app/src/main/java/com/envi/wispr/ui/PipelineLinks.kt` and `app/src/main/java/com/envi/wispr/ui/PipelineBindings.kt` expose
  and forward both calls through the existing polish link and proxy.
- `app/src/main/java/com/envi/wispr/telemetry/TakeFacts.kt`, `app/src/main/java/com/envi/wispr/telemetry/PostHogSchema.kt`,
  `app/src/main/java/com/envi/wispr/telemetry/PayloadSanitizer.kt`: the one new property.
- `app/src/main/java/com/envi/wispr/settings/SpeechModelUnload.kt`: correct the class comment.

Tests: `SustainedDictationDeviceTest` (limit by memory size, a warmed-while-speaking mode), `OneHeavyModelAtATimeTest`,
`DictationSessionRig`, `ModelResidencyTest` (proposed), `SpeechModelKeepAliveTest`, `PolishServiceDeviceTest`, `PostHogSchemaTest`.

**Chunks.** 1: extend the device test and measure; no product change. 2: decision, wiring and telemetry with measured costs.
**Stop rule:** a combination whose measured peak is over its limit is not admitted. If no S1 GPU or EG-1 combination passes
on 12 GB, stop and re-plan.

## 11. Testing

1. `ModelResidencyTest` is a product-outcome test: when it fails, a user waits for a needless reload or a small phone holds
   both models. `OneHeavyModelAtATimeTest` stays a harness contract. The device test is a product-outcome test.
2. Reverts: ignore engine cost (S1 CPU on 12 GB turns red); ignore memory size (6 GB turns red); re-read the setting at the
   transcript or in the hold (the timed-to-Never row turns red); always release (the admitted row turns red); skip the ready
   check (the failed early load row turns red); ignore the backend in the ready check (a repeat take against a shared service
   with CPU already resident turns red); apply the ready check to Never (a Never take whose transcript arrives first turns red).
3. Not tested: Google's own P90 calculation, which only Play Console reports.

### 11.1 Hardware UAT spec
- **Subsystem:** heart path.
- **Recipe, screening:** `SustainedDictationDeviceTest` on an 8 GB phone, a 12 GB Snapdragon and a 16 GB phone, each engine
  it can run, at least 12 takes. Confirm the actual model and backend from the service result.
- **Recipe, admission:** measure the whole app from capture start through insertion on the real dictation path, first load
  and repeat takes, with "Stop on silence" on and, where admitted, a confirmed learned-word checker warm-up. Summed
  `RssAnon` and `VmSwap`, no fixed allowances. Record total memory and tier per phone. An unmeasured combination stays one
  at a time.
- **Recipe, speed:** the S26 through Wispr Eyes, 0.4.2 against the candidate, same model, same Messages editor, default
  setting: Stop to visible text on the first take and on repeats.
- **Expected observation:** peak at or under the budget; the measured load wait gone; each take lands once with its words.
- **Phone state to restore:** recording vibration, "Unload model after", any test message draft.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `ModelResidencyTest` | Product outcome | each memory size, engine and dictionary row | drop any one cost |
| `OneHeavyModelAtATimeTest` | Harness contract | order and frozen answer | re-read at the transcript |
| `PostHogSchemaTest` | Drift guard | closed values only | add an undeclared value |

## 12. Blast radius & rollback

Touched: session wiring, the speech hold, two appended polish calls, one telemetry property. Not touched: `:asr`, setup
warm-up, engines, stored settings, models, insertion. Rollback: revert the merge; nothing is migrated.

## 13. Ship criteria specific to THIS change

**Target:** Pass if every admitted combination's peak summed private memory is at or under its lab budget (1,668 MiB on 12 GB) and the S26's median Stop-to-text on repeat takes is at least 700 ms faster than 0.4.2 | Verify: `SustainedDictationDeviceTest`, then the admission and speed recipes in §11.1

- [ ] On the S26 at the default setting, polished text arrives without the load wait; `polish_queue_ms` is reported beside it.
- [ ] On the 6 GB emulator, the 0.4.2 memory result is unchanged.
- [ ] After rollout, Android vitals P90 by memory tier and app state over seven days; too little data is NOT VERIFIED.

## 13b. Known limits

- Phones whose measured budget cannot hold both models, and unmeasured combinations, keep the 0.4.2 wait by default.
- Play's own way of adding up an app's processes is not published, so our budget is a conservative stand-in.
- Codex round 3 left one P2, the two files above missing from §10. It is applied; the three-round ceiling allows no re-run.

## 14. Open questions

None for the founder beyond approval. 8 GB and dictionary rows are settled by measurement, not preference.

## 15. Related

#621, #627, #632, #72, #37.
