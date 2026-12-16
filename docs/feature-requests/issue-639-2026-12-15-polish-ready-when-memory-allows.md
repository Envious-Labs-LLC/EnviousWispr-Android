# Issue #639 — Fast dictation by default, with a Memory saver switch — 2026-12-15

GitHub issue: `#639`. Tier: LARGE. Status: SHIPPED as designed, speed target missed and accepted (founder, 2026-12-15; results in §16). Second design, the first budgeted memory per polish engine.

## Preface — Lane + Hardware UAT declaration

**Lane:** Code

**PAR rows closed:** `none`.

**Hardware UAT:** Y. On the S26 with untouched settings, the user dictates one sentence into Messages three times and the
polished text lands without the load wait. They then turn on Memory saver, dictate again, and the text still lands.

## Preface — User Rubric

1. **Who:** Priya Ramachandran, staff engineer, replying in Slack from a recent 12 GB Galaxy. She just stopped talking.
2. **Why:** "It used to appear right away. Now I sit and wait."
3. **How invoked:** side button or bubble, many times a day, already in the target app.
4. **Apps:** Slack, Gmail, Messages, Chrome, WhatsApp.
5. **Natural input:** "ship it after lunch"; "can you move the sync to three"; "I'll review the PR tonight"; "tell them we're
   good on the rollout"; "thanks, that worked".
6. **Success:** she notices nothing; the text is there.
7. **Wrong, not broken:** correct text three seconds late, so she types short replies instead.
8. **Power-user hack:** choosing "Never", which fixes the wait but keeps speech loaded all day.
9. **Control:** fast by default on phones with room, plus one visible switch, Memory saver.

**Cross-persona:** Priya, Aaron and Marcus want speed. Meera and Frank, on 6 GB phones, need other apps to stay alive: Memory
saver starts on for them. Dr. Vasquez is unaffected: nothing new leaves the phone but one closed telemetry word.

## 0. TL;DR

0.4.1 (#621) made every phone load local polish only after speech is released, which adds 0.8 to 3.3 s to each dictation. The
founder chose on 2026-12-15 to make the fast behaviour the default on phones of 8 GB and up and give everyone a memory
switch. Phones of 6 GB and below start in Memory saver, which is today's behaviour. Idle unloading is unchanged.

## 1. Problem

Production PostHog, 30 days to 2026-12-15, known test installs excluded, successful local polish, medians:

| Engine | 364 wait / queue | 368 wait / queue | 371 wait / queue |
|---|---|---|---|
| S1-mini GenieX | 513 / 0 ms (n=597) | 4,961 / 3,338 ms (n=35) | 3,342 / 2,552 ms (n=37) |
| S1-mini portable CPU | 1,287 / 0 ms (n=105) | 7,329 / 3,101 ms (n=14) | 6,112 / 2,647 ms (n=9) |
| EG-1 Micro MNN | 2,204 / 0 ms (n=200) | 3,413 / 756 ms (n=5) | 2,732 / 908 ms (n=64) |

20 of 21 installs present before and after got slower. Counts after the change are small.

## 2. Goals & non-goals

### 2.1 Goals
- **G1.** With Memory saver off, local polish loads at connect and speech is not released for it.
- **G2.** With Memory saver on, a take behaves exactly as on 0.4.2 at the default setting.
- **G3.** Until the user touches the switch, it is off at 8 GB and up and on below. A stored "Never" keeps its fast takes.
- **G4.** Idle behaviour does not change: "Unload model after", its 5 minute default, and release in the background.
- **G5.** Production data can tell the two modes apart.

### 2.2 Non-goals
- A memory budget per engine, backend or dictionary state.
- Reducing the speech model's own memory (#627), the 12 s acceptance deadline (#632), engine speed.
- A remote switch. Changing the default later takes a release.

## 2.5 Grounding brief

### 1. Producer → owner → consumer
- `AppPreferences` stores `SpeechModelUnload`. `ModelBootstrapApplication` forwards it to `SpeechModelKeepAlive`.
- `SpeechModelUnload.keepsModelsLoaded` (removed) (true only for Never) answers two different questions today: may both models load
  during a take, and may idle speech stay in the background.
- Take question, read live at three places: `DictationSessionCoordinator.onPolishConnected`, the speech result handler in the
  same file, and `SpeechModelKeepAlive.releaseForLocalPolish`. Setup reads it in `EngineWarmUp`.
- Idle question: `SpeechModelKeepAlive.backgrounded`.
- `SessionPreferencesSource` freezes a take's settings into `SessionPreferences` before the coordinator binds polish.
- `TakePolishController` sends the load just before the request when polish was not warmed at connect.

### 2. Existing authority
`SpeechModelUnload` keeps the idle question. No code in `app/src/main` reads total memory. `DictionaryMemoryAdmission` uses
free memory and `DeviceTier` classifies processors, so neither answers "how big is this phone".

### 3. Prior attempts and binding decisions
- #72: warming at connect was the fastest of four measured moments.
- #621 (founder 2026-12-11): one model at a time by default, Never as the opt-in. Superseded for the take question by the
  founder's decision of 2026-12-15; still binding for the idle question.

### 4. Boundaries
Engines run in `:asr` and `:polish`. The main process decides. No engine, AIDL or model file changes.

### 5. High-risk premises
- Play, from 2027-02-15: daily P90 of anonymous memory plus swap over seven days, for user-perceived services and background.
  By total memory: 4800 to 6800 MB 1.25 GB; 6800 to 9216 1.5 GB; 9216 to 14336 1.75 GB; 14336 to 18432 2 GB. Exceeding it
  "may affect" visibility and publishing. No credit for a user setting is stated (Play Console Help answer 18852573).
- Play breaks the metric down by process name and assigns state per process. Whether the limit is per process or summed is
  NOT VERIFIED; the pages do not say.
- Play Console, read 2026-12-15, 28 days: foreground P50 79 MB, P90 105 MB, about 161 sessions, no build breakdown. Services,
  background and cached: not enough data. So Play's own numbers cannot settle this today.
- S26, 12 GB, EG-1 Micro, 0.4.0+367: summed peak 1,553 MiB, largest process `:asr` at 1,054. 6 GB emulator, S1 portable,
  both loaded: 1,627 MiB or more summed, against 1,192.
- If Play sums processes, 8 GB and some 12 GB phones can exceed the limit during a take. The founder accepts that risk, with
  the check in §13.
- The line is 6,800 MiB (`6_800L * 1_024 * 1_024` bytes) of `MemoryInfo.totalMem`. Raw total memory and the resolved default
  are recorded on each phone tested.
- Setup holds its own speech binding through Practice, so a saver take there still loads polish beside speech, as today.

## 3. Design

Split the two questions. `SpeechModelUnload` answers only the idle one. A new `MemorySaver` (proposed) answers the take one.

- Stored as an optional yes or no. An explicit choice always wins. Unset: Never resolves to fast; otherwise fast when total
  memory is at least the line in §2.5; below it, or when the reading is missing or not positive, saver.
- The resolved answer is frozen into `SessionPreferences` with the take's other settings. The coordinator uses that one value
  at connect and at the transcript. `EngineWarmUp` resolves the same rule for setup.
- `SpeechModelKeepAlive.releaseForLocalPolish` stops rereading the setting. It checks the active take and releases, because
  the take already decided. This closes today's hole where a mid-take change to Never splits the decision.
- The switch sits first in the "Speech model" group on the Transcription page:
  - Title: "Memory saver". Subtitle: "Uses less memory by waiting to load on-phone AI Polish until transcription
    finishes. This can make dictation slower." Rendered with the existing `SettingsToggleRow`.
  - The Never line becomes "Keeps the speech model loaded between dictations, so the app uses more memory." With Memory saver
    on it adds "On-phone AI Polish still unloads it."

**Bucket or pipe:** pipe. One setting answered two questions, so saving memory for some phones slowed every phone.

**Rejected:**
- Fast on every phone: 6 GB phones measured well over the limit, and they lose other apps first.
- Never as the default: keeps about 1 GB loaded all day, the case a P90 over a day is most likely to catch.
- Budget per engine (first design): four more states, two new service calls, for a limit whose arithmetic is unpublished.
- Copy only, telling users to choose Never: leaves the default slow.

## 3b. Ownership justification

The rule lives in `settings`, beside `SpeechModelUnload`; the alternative was widening that setting with a new choice, but a
user may want fast takes and quick idle unloading at once, which one list cannot express.

## 4. Contract deltas

- `SpeechModelUnload.keepsModelsLoaded` (removed), renamed `keepsIdleModelLoaded`: "idle speech may stay loaded in the background", no longer about takes.
- `SessionHost.speechModelKeepsModelsLoaded` (removed) and the same getter on `SpeechModelKeepAlive`: removed; callers read the frozen
  take value.
- `SpeechModelKeepAlive.releaseForLocalPolish`: releases for the active take without consulting the setting.
- `dictation.terminal` gains `memory_mode` (proposed), closed values `fast` and `saver` (proposed). Recorded in `TakeFacts`
  when preferences freeze and the frozen policy is local, so failed and cancelled takes carry it too.

## 5. State and lifecycle audit

- **Switch or Never changed mid-take:** the take keeps its frozen mode; idle holding follows the new setting at once.
- **Fast take ends:** polish leaves with its binding; speech stays for the "Unload model after" time, or goes in the background.
- **Fast take with Immediately:** polish loads early; speech leaves at the end of the take.
- **Saver on with Never:** speech stays loaded between takes unless local polish ran.
- **Cancel, no speech, failure before a transcript:** polish was warmed and is unbound with the take, as in 0.4.0.
- **Polish or speech dies, or Android signals critical memory:** existing paths.
- **Upgrade:** no stored value, so the default rule applies. Never users see no change.
- **Model swap revokes a binding; recovery replay:** unchanged.

## 6. Downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| Frozen mode | `DictationSessionCoordinator.onPolishConnected` | warms local only for Never | warms when fast | Yes | `OneHeavyModelAtATimeTest` |
| Frozen mode | speech result handler | releases unless Never | releases when saver | Yes | same |
| Release contract | `SpeechModelKeepAlive` | rereads the setting | obeys the take | Yes | `SpeechModelKeepAliveTest` |
| Idle meaning | `SpeechModelKeepAlive.backgrounded` | Never stays | unchanged | No | existing suite |
| Mode rule | `EngineWarmUp` | reads Never | reads the same rule | Yes | `MemorySaverTest` |
| Switch | `SpeechModelUnloadGroup` | one list | switch plus list | Yes | `MemorySaverTest`, phone pass |
| `memory_mode` | telemetry allowlists | absent | closed set | Yes | `PostHogSchemaTest` |

## 7. Failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| Total memory unreadable | Android | mode rule | Memory saver on, unless chosen otherwise or Never | none | next read |
| Settings read fails at start | DataStore | `SessionPreferencesSource` | last read values, as today | none | next take |
| Android kills `:polish` for memory | system | controller | cleaned text without polish | History as today | next take |
| Android kills `:asr` for memory | system | coordinator | existing failure and recovery | recovery audio | existing |

## 8. Caller-visible signals audit

`memory_mode` absent means the frozen policy was not local, the take ended before freeze, or an older build. It names the
selected path, not a completed polish. A main-process death leaves only the existing interruption event. `polish_queue_ms` near zero is expected for `fast`.

## 9. Fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Memory unreadable | saver | constant | today's shipped behaviour | no explicit choice and not Never | the choice, or fast for Never | mode rule |

## 10. File-by-file changes

Production, under `app/src/main/java/com/envi/wispr/`:
- `settings/MemorySaver.kt` (proposed): the rule and the 6,800 MB line. `settings/AppPreferences.kt`: the optional value.
- `settings/SpeechModelUnload.kt`: class comment and the narrowed meaning.
- `ui/SessionPreferencesSource.kt`, `ui/DictationSessionCoordinator.kt`, `ui/SessionHost.kt`,
  `ui/DictationSessionService.kt`: freeze once, use twice, remove the live question.
- `asr/SpeechModelKeepAlive.kt`: the release contract. `ui/EngineWarmUp.kt`: the shared rule.
- `ui/TakePolishController.kt`, `ui/PipelineLinks.kt`, `models/ModelBootstrapApplication.kt`: comments and one log line.
- `ui/SpeechModelUnloadGroup.kt`, `ui/TranscriptionScreen.kt`, `ui/AppShell.kt`, `ui/AppActions.kt`, `ui/AppViewModel.kt`,
  `ui/SettingsActivity.kt`: the switch and copy.
- `ui/SettingsSearchCatalog.kt`: a "Memory saver" result beside idle unload, targeting Transcription with the section
  hint "Memory saver". `SettingsSearchTest` verifies that searching for "Memory saver" returns that setting with that target.
- `about/ReleaseNotes.kt`: for the release that ships this: "On phones with 8 GB of memory or more, on-phone AI Polish starts
  loading sooner by default. To use less memory, turn on Memory saver in Transcription."
- `telemetry/TakeFacts.kt`, `telemetry/TakeOutcomeRecorder.kt`, `telemetry/AnalyticsEvent.kt`, `telemetry/PostHogSchema.kt`, `telemetry/PayloadSanitizer.kt`: one property.

Tests: `MemorySaverTest` (proposed), `OneHeavyModelAtATimeTest`, `DictationSessionRig`, `SpeechModelKeepAliveTest`,
`SpeechModelUnloadTest`, `PostHogSchemaTest`, `TakeFactsTest`, `SettingsSearchTest`.
Docs: `.claude/knowledge/telemetry.md`, `.claude/rules/architecture-rules.md` and root `CLAUDE.md`, which still tie model
overlap to Never.

**Chunks.** 1: rule, wiring, release contract, telemetry, tests. 2: switch and copy. 3: measurements in §11.1.

## 11. Testing

1. `MemorySaverTest` is a product-outcome test: when it fails, a large phone waits or a small phone holds both models.
   `OneHeavyModelAtATimeTest` stays a harness contract.
2. `MemorySaverTest` rows: one byte below the line, the exact line, unreadable memory with and without Never, an explicit
   choice against Never. `TakeFactsTest` rows: speech failure with a frozen local mode; a cloud take with no mode.
   Reverts: ignore total memory (6 GB row red); ignore a stored Never (upgrade row red); ignore an explicit choice (choice row
   red); reread the setting in the hold (timed-to-Never row red); always release (fast row red).
3. Not tested: Play's P90 calculation, which only Play Console reports.

### 11.1 Hardware UAT spec
- **Subsystem:** heart path and Settings.
- **Recipe, speed:** S26 through Wispr Eyes, 0.4.2 against the candidate, same model, same Messages editor, default settings:
  Stop to visible text, first take and at least ten repeats. Then Memory saver on, three takes.
- **Recipe, memory:** on a physical 8 GB phone and the S26, Memory saver unset and unload at five minutes, real dictations
  through the recorder into an editor with on-phone polish. Confirm the polish load begins before the transcript. Sample
  anonymous memory plus swap from before the trigger through insertion; report each process's own maximum and the largest
  simultaneous sum. Record EG-1's first load with no cache on a disposable install. `SustainedDictationDeviceTest` stays a
  service soak and is not this evidence. The 6 GB emulator runs at its default.
- **Recipe, setup:** on a disposable install, fast mode warms local polish before Practice and saver skips it; one Practice
  dictation in each; leaving setup releases its bindings.
- **Every speed and memory take:** verify that the selected on-phone engine reports a successful polish result and that the
  target editor contains its output exactly once. A fallback or failed take fails the run.
- **Expected observation:** load wait gone; each take lands once with its words; no process killed for memory.
- **Phone state to restore:** recording vibration, Memory saver, "Unload model after", any test message draft.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `MemorySaverTest` | Product outcome | default by size, Never, explicit choice | drop any one input |
| `OneHeavyModelAtATimeTest` | Harness contract | order and one frozen answer | reread at the transcript |
| `PostHogSchemaTest` | Drift guard | closed values only | add an undeclared value |

## 12. Blast radius & rollback

Touched: session wiring, the speech hold, setup warm-up, one setting, one telemetry property. Not touched: engines, AIDL,
models, insertion, recovery. Rollback: revert the merge; a stored switch value is then ignored. To change only the default,
raise the 6,800 MB line in a release.

## 13. Ship criteria specific to THIS change

**Target:** Pass if the S26's median Stop-to-text on repeat takes is at least 700 ms faster than 0.4.2 at default settings, and no single process exceeds the phone's Play limit (1,668 MiB on 12 GB, 1,430 MiB on 8 GB) | Verify: the speed and memory recipes in §11.1

- [ ] The summed peak is reported beside the per-process one. Over the limit summed does not block; it goes to the founder.
- [ ] On the 6 GB emulator at its default, the 0.4.2 memory result is unchanged.
- [ ] By 2027-01-15, read Android vitals P90 for services and background by memory size. If a limit is exceeded, raise the
  default line in a release before 2027-02-15. If Play still has too little data, the founder decides on the lab numbers.

## 13b. Known limits

- Codex round 2 left two findings with exact wording. Both are applied verbatim and not re-reviewed.
- If Play sums an app's processes, some 8 GB and 12 GB phones can exceed its limit during a dictation.
- Phones in Memory saver keep the 0.4.2 wait.
- With storage completely full, changing most settings, Memory saver included, can close the app: the plain writes in
  `EnviousWisprViewModel` do not handle a refused save (Speech processing does). This predates the change and needs one app-wide fix, not a per-switch one.
- EG-1's first load on a phone builds a cache with a short private peak near 830 MiB, which in fast mode runs beside speech.

## 14. Open questions

None. The founder chose the 8 GB line and the switch on 2026-12-15.

## 15. Related

#621, #627, #632, #72, #37.

## 16. Results and decision (2026-12-15)

**Founder decision:** merge this change as built in Play internal 374 and drop the weight read-ahead experiment below. The 700 ms target in §13 was missed.

**S26 Ultra, 12 GB, EG-1 Micro, Stop to text, median:** 373 2,090 ms (n=10); 374 default 1,817 ms (n=37); 374 with Memory saver 2,228 ms (n=21).

**Rented Galaxy S25 Ultra (12 GB) and S24 (8 GB), median Stop to text with EG-1's weight pages proven absent from memory first:**

| Clip | n per mode | S25 saver | S25 default | S25 read-ahead | S24 saver | S24 default | S24 read-ahead |
|---|---|---|---|---|---|---|---|
| 1.5 s | 3 | 1,802 | 1,346 | 1,014 | 2,489 | 1,773 | 1,432 |
| 5 s | 10 | 2,998 | 2,018 | 1,768 | 3,402 | 2,542 | 2,244 |
| 11 s | 3 | 3,630 | 3,127 | 2,847 | 5,170 | 4,000 | 3,451 |
| 63 s | 2 | 14,770 | 14,646 | 14,741 | 15,399 | 15,144 | 15,330 |

- All 150 measured dictations (75 a phone, 25 a mode) were inserted once, and no process crashed or was killed for memory.
- Largest sum of private memory and swap across our processes in a measured take: 1,289 MiB on the S25 Ultra, 1,391 MiB on the S24. The load that first builds
  EG-1's weight cache reached 1,716 and 1,814 MiB as a sum; its largest single process was not measured.

**What is left of the wait.** MNN maps about 680 MiB of weights from storage on first use, after Stop.

**Tried and dropped: reading those weights while the user speaks.** It saved a further 250 ms (S25 Ultra) and 349 ms (S24) at the median of
15 matched 5 s takes, about the same at each shorter length and nothing at 63 s. It missed two of its own reliability gates: the S24's pooled median
Stop-to-transcript was 121 ms slower than default against a 50 ms limit (matched takes differed by 0 ms at the median), and the 63 s takes were not polished, in any mode. The founder judged the
gain too small for the added code and for reading about 700 MB earlier in every take. Code, tests and results: `artifact:enviouswispr-android/20261215-102429-polish-ready-639-689f/`
(`parked-helper/`, `testlab/`). Before reopening it, read those results.

**Found on the way, not caused by this change:** a 63 s dictation is never polished by EG-1 on either phone, in any mode. Generation reaches the 12 s hard limit, the basic cleanup is inserted about 15 s after Stop, and `:polish` is ended.
