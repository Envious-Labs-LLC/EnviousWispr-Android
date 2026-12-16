# Issue #641 — Polish long dictations in parts — 2026-12-16

GitHub issue: `#641`. Tier: MEDIUM. Status: DRAFT.

Built under the founder's "operate on auto pilot" (2026-12-16) after two Codex plan rounds; the founder has not signed off this
design, so his review is the phone check before merge.

Consolidation: whether an answer is complete had two readings (the backend check read `GenerationEnd`, dictation only logged it).
The one owner is now `GenerationEnd.cutOff`, read by `PolishParts.judge` for dictation and by the backend check.

## Preface — Lane + Hardware UAT declaration

**Lane:** Code — `app/**`

**PAR rows closed:** none. Strengthens `PAR-046` (unsafe polish output) and `PAR-066` (polish must not block dictation).

**Hardware UAT:** Y. A person dictates for about 90 seconds and gets the whole text: polished from the start, with
every word of the ending present, and no longer wait than today.

## Preface — User Rubric

1. **Who:** the brand guide's long-form dictator, thinking aloud into Notes or an email for one to two minutes.
2. **Why:** "I talked for two minutes and it made me wait, then gave me the messy version."
3. **How invoked:** the ordinary dictation; nothing new to press.
4. **Apps:** Gmail, Messages, WhatsApp, Notes, ChatGPT or Claude prompts.
5. **Natural input:** a project update; a long email; a prompt with background; a note to self on several topics; a list inside a longer thought.
6. **Success:** the text arrives polished and complete; nothing to notice.
7. **Wrong, not broken:** the ending is missing, or a paragraph break disappears at a join.
8. **Hack:** dictating in shorter bursts.
9. **Control:** none added. Off, on-phone and cloud polish stay as they are.

**Cross-persona check:** short dictators are unaffected (600 characters or fewer keeps today's path). People who care
about layout may lose some paragraph breaks above that; complete words outrank layout.

## 0. TL;DR

On-phone polish sends the whole dictation to the model in one call under a 10 s budget. Long takes time out and get the
basic cleanup, and above about 1,500 characters the output cap can cut the ending off, which is accepted and inserted.
This change rejects a cut-off answer, and polishes text over 600 characters in sentence-bounded parts inside the same
budget, keeping the cleaned words for any part there is no time for.

## 1. Problem

Field data, 2026-11-05 to 2026-12-15, test installs excluded; lab on an M5 Max CPU with the shipped S1-mini file.

- **Long takes rarely come back polished.** Of 43 on-phone takes over 1,200 characters, 4 were `POLISHED`, 29 `LOCAL_TIMEOUT`, 10 `OUTPUT_REJECTED`.
- On 0.4.x, 6 of 33 takes of 600 characters or more timed out, across 4 installs.
- **A cut-off answer is accepted.** `S1PromptBuilder.maxOutputTokens` reserves one token per input character, so a 1,605
  character take gets 283 output tokens. `GenerationEnd.reachedCap` is only logged in `PolishService.polishWithS1`;
  `TextSafety.refusal` refuses only under 40% of the words. In the lab, whole-text polish kept 76% and 85% of the words on
  two real dictations of 1,605 and 1,586 characters, ending mid-thought. Field exposure is small: one polished take over
  1,500 characters in the window, and whether it was cut is unknown.

## 2. Goals & non-goals

### 2.1 Goals
- An answer that stopped on the output cap is never inserted.
- Text over 600 characters is polished in parts within today's 10 s cooperative and 12 s hard budgets.
- Words outside the polished parts are the cleaned words, in order, none dropped.

### 2.2 Non-goals
- No change at 600 characters or fewer, to cloud polish, to the 15 s ceiling (#510), or to engine reuse after a timeout (#75).
- No prediction from past takes: a back-test wrongly skipped 8 good takes to catch 18 timeouts and missed 23.
- Timeouts at 600 characters or fewer (226 of 375) are not addressed.

## 2.5 Grounding brief

1. **Trace:** `PolishService.work` arms the hard deadline through `enterGeneration`, then `run` calls `PolishPipeline.run`,
   whose model lambda calls `polishWithS1` with the whole cleaned text; that makes one `S1Runtime.generate` call. Null becomes
   `LOCAL_TIMEOUT`, and `expireLocal` poisons the engine and ends `:polish`. Every local take passes through `polishWithS1`.
2. **Existing authority:** no splitter exists in `app/src/main/java` (searched `BreakIterator`, `sentence`, `chunk`). macOS has
   `TranscriptSplitter` (external), 200 words per on-device part, cut at sentences.
3. **Prior direction:** #510 fixes one 15 s ceiling; #385 added `GenerationEnd`; macOS (#2648) found chunking keeps 96-99% of
   words, that neighbour context must not be passed, and that a cut must not fall just before a spoken correction.
4. **Boundaries:** all work stays in `:polish` on the single worker under the one armed deadline. Each `generate` already resets
   the engine context, as it does between takes.
5. **Premises:** lab, 34 real dictations over 600 characters (one degenerate repeat excluded) and 15 topic-shift texts:

| Arm | Real: words kept, mean / min | Real: hit cap | Topic: words kept, mean / min | Topic: paragraph breaks, of 39 |
|---|---|---|---|---|
| Whole | 0.957 / 0.757 | 3 | 0.991 / 0.913 | 18 |
| 450 | 0.959 / 0.829 | 0 | 0.996 / 0.963 | 5 |
| **600** | 0.963 / 0.894 | 0 | 0.997 / 0.977 | 13 |
| 750 | 0.964 / 0.889 | 0 | 0.991 / 0.913 | 18 |

   At 750, 25 of these 49 texts did not split at all. Word retention is a proxy, not a quality grade.
   Peak resident memory on the Mac was 1,025 MB against 1,018-1,024 MB in the other runs. EG-1 was **not** tested in parts.
   Timing simulation only, on fixed 600-character slices of raw transcript length, for 39 failed takes over 600 characters
   with a known phone speed: 33 fully or partly polished at the phone's
   median speed, 13 at its 80th-percentile slow speed. A further 120 have no speed history, 110 of them from one install.

## 3. Design

1. **Cut-off guard.** An answer whose engine reported an output-limit stop is refused as `OUTPUT_REJECTED`, even when fewer
   tokens were generated than Kotlin asked for: `s1_jni.cpp` lowers the cap to the room left and reports that lower number, so
   `reachedCap` alone can miss it. A normal stop is complete even at the cap. `GenerationEnd` owns the one classification, used by
   `polishWithS1` and the backend check. This covers every local take, split or not.
2. **`PolishParts` (proposed)**, a pure object in `polish/`, returns ranges into the cleaned text. It cuts at sentence ends
   (`BreakIterator` (external)) and packs sentences up to 600 characters. A sentence opening with a spoken correction stays with
   the one before it while the pair fits in 1,000. A single sentence stays whole up to 1,000 characters, where the output cap
   still leaves 888 tokens; beyond that it is cut at the last word boundary that fits, then at a grapheme boundary. Text of 600
   characters or fewer is one part.
3. **Part loop** in `polishWithS1`, inside one `measureGeneration` call. Each part gets the cooperative time left. Before each
   part after the first, the loop stops if this take's measured time per character times 1.25 says the part will not fit, if the
   request was cancelled, or if the hard deadline expired. Parts not run keep their cleaned words.
4. **A refused part** (blank, capped or unsafe) keeps its cleaned words and the loop continues. If no part was accepted, the
   take is `OUTPUT_REJECTED`. A timeout or an engine error in any part behaves exactly as today.
5. **Joining:** the original separator between the two ranges (including newlines, and nothing where there was none), raised to
   a blank line when either side of the join is a list line. The joined text still passes the pipeline's `TextSafety.refusal`.
6. **Telemetry:** two numbers, `polish_parts` (proposed) and `polish_parts_done` (proposed). No text. Both go to PostHog and Sentry.

**Rejected:** a larger budget (#510); skipping by past speed (back-test above); keeping partial text after a timeout (GenieX
cannot prove it stopped, #75); 750 (leaves more takes whole); a hard
600-character cut inside a sentence (73 texts with their sentence marks removed kept the same share of words cut or whole, but
the cut produced false sentence breaks, for example "critical we get their Sign-off before").

## 3b. Ownership justification

Splitting lives in `PolishParts` because it is pure text logic; the alternative was inside `PolishService`, which is already
large. The loop stays in `polishWithS1` because only it holds the runtime, prompt and deadline.

## 4. Contract deltas

- `POLISHED` for a local take now means at least one part was polished; `polish_parts_done` below `polish_parts` marks a partial one.
- `polish_parts` is the number of planned parts once generation starts. `polish_parts_done` is the number of polished parts in the
  DELIVERED answer, so it is 0 whenever a started request delivers the full cleaned text (timeout, error, or the joined text refused).
- `OUTPUT_REJECTED` now includes a cut-off answer.
- `LocalPolishDiagnostics` gains two nullable counts.

## 5. End-to-end state and lifecycle audit

- **Interrupted:** hard deadline mid-part: `expireLocal` owns the answer, as today.
- **Deleted:** model removed mid-take: the loaded runtime is used, as today.
- **Mutated:** policy and options are latched per request; enumerated, none found.
- **Concurrent:** one worker thread; a second request queues up to the same 12 s as today.
- **Absent:** no sentence boundary: one part up to 1,000 characters, then word-boundary parts.
- **Stale:** `lastGeneration` is cleared by each `generate`, so a part never reads the previous part's end.

## 6. Downstream consumer matrix

| Contract delta | Consumer | Current | Required | Code change? | Verified by |
|---|---|---|---|---|---|
| Partial `POLISHED` | History, session owner | Shows engine and text | Same | No | unit test |
| Cut-off refused | `PolishReason.resolve` | `OUTPUT_REJECTED` | Same | No | unit test |
| Two counts | `PayloadSanitizer`, `SentrySchema`, parcel | Absent | Allowed, numeric only | Yes | schema and parcel tests |

## 7. Failure-mode × caller table

| Failure | Origin | Caller | User sees | Persisted | Retry |
|---|---|---|---|---|---|
| Cut-off answer | any engine | `polishWithS1` | That part in cleaned words | Final text | None |
| No time for a part | loop | `polishWithS1` | Polished start, cleaned remainder | Final text | None |
| Timeout in a part | engine | `work` | Cleaned text, as today | Final text | None |
| Engine error | engine | `polishWithS1` | Cleaned text, as today | Final text | None |

## 8. Caller-visible signals audit

`polish_parts` null: generation never started. 1: today's path. `polish_generation_ms` covers all parts together.

## 9. Fallback source-of-truth audit

| Branch | Candidate | Source | Why authoritative | Acceptance | If none | Consumer |
|---|---|---|---|---|---|---|
| Part refused or not run | that part's cleaned slice | `PolishPipeline` cleaned text | Last successful text | Always | n/a | join |
| No part accepted | whole cleaned text | pipeline fallback | As today | Always | n/a | History, insertion |

## 10. File-by-file changes

- `app/src/main/java/com/envi/wispr/polish/PolishParts.kt` (new)
- `app/src/main/java/com/envi/wispr/polish/PolishService.kt`
- `app/src/main/java/com/envi/wispr/polish/S1GenieXRuntime.kt` (`GenerationEnd` gains the cut-off test)
- `app/src/main/java/com/envi/wispr/polish/LocalPolishDiagnostics.kt`
- `app/src/main/java/com/envi/wispr/telemetry/PayloadSanitizer.kt`
- `app/src/main/java/com/envi/wispr/telemetry/SentrySchema.kt`

## 11. Testing

1. Product outcome: words lost, or a cut-off ending inserted. Schema and parcel rows are drift guards.
2. Reverts are named below and will be performed.
3. Not tested: partial text after a GenieX timeout, because it is not offered.

### 11.1 Hardware UAT spec
- **Subsystem:** limb, on the path to insertion.
- **Recipe:** the same clips through the 0.4.3 baseline and the candidate, on each enabled runtime (S1-mini on the S26 Ultra,
  the portable engine on an emulator for behaviour only, EG-1 Micro). At least one clip must fall back on the baseline.
- **Expected:** the candidate's EDITOR text holds a polished opening written down beforehand, the middle and ending content, and
  any cleaned remainder; parts counts agree. Record Stop-to-insertion time and memory for both builds.
- **Restore:** the polish model choice.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| An unpunctuated take over 1,000 characters splits | Product Outcome | Several parts, none over 1,000 by `String.length`, ranges and separators rebuild the input exactly | Remove the hard ceiling |
| A part of three words or fewer | Product Outcome | It is never sent to the model (#2) | Remove the too-short check |
| Cut-off answer refused | Product Outcome | An incomplete answer is not inserted | Remove the guard |
| Parts rebuild the input words in order | Product Outcome | No words dropped or repeated | Drop the last part |
| Portable engine stops at a native cap below the requested one | Product Outcome | The cleaned text is delivered | Compare tokens with the requested cap only |
| Joined text refused after a part was accepted | Observability Contract | Delivered parts read 0 | Report the loop's own count |
| Loop stops when the next part cannot fit | Product Outcome | Cleaned remainder is kept | Remove the estimate |
| List line at a join | Product Outcome | A sentence is not glued to a list | Join with a space |

## 12. Blast radius & rollback

Touches local polish above 600 characters, plus the cut-off guard for all local polish. Not touched: capture, speech, insertion,
cloud. Revert the one PR.

## 13. Ship criteria

**Target:** Pass if every long-text unit case returns all input words from unpolished parts and no answer that stopped on the cap is accepted | Verify: `./gradlew :app:testDebugUnitTest --tests '*PolishParts*'`

- [ ] On the S26 Ultra, a long clip that falls back on 0.4.3 arrives with a polished opening and its own ending.
- [ ] Against 0.4.3 build 374 on the same phone, runtime, memory mode and warm-up state, over repeated runs of each clip, the candidate passes the editor-text check and its median Stop-to-insertion time is no higher.
- [ ] EG-1 Micro is split only after it passes the same device comparison; until then its long takes keep one part.

## 13b. Known limits

- A slow phone can still time out on the first 600 characters and get the basic cleanup.
- Some paragraph breaks are lost at joins (13 of 39 found, against 18 whole).
- A sentence over 1,000 characters is cut at a word and may gain a false sentence break or a stray capital letter
  (seen once on the emulator, 2026-12-16, in one 1,247-character sentence).
- EG-1 Micro is still polished whole, and its output cap falls as the text grows: 318 tokens at 1,475 characters (316
  used), 1 token at 2,094 (emulator, 2026-12-16). Past that size its answer is refused and the full cleaned text is kept.
- Speed on a physical phone is not measured. Emulator timings are not evidence.

## 14. Open questions

None for the founder beyond the phone check.

## 15. Related

#385, #510, #632, #75, #33.
