# Issue #574 — Self-learning quality and speed on S1 mini and EG-1 Micro — 2026-11-30

GitHub issue: `#574`. Tier: LARGE (native inference on two engines, a new model artifact, the later-use check's process and timing, qualification harness). Status: revision 9 (B6-R9 EG-1 Micro checker build, 2026-12-01; Codex PROCEED-AS-PLANNED round 7, audit
`enviouswispr-android/runs/2026/12/20261201-173122-android-574-b6-r9-plan-review-a721/`; D-4 decided 2026-12-01). Gate 2 APPROVED 2026-11-30 (D-1, D-2, D-3 recorded in §3P); Codex PROCEED-AS-PLANNED (round 9), revision 8 (round 8 PROCEED-WITH-REVISIONS, 5 findings folded into B1, B2, B8, D-gates and the S1 core); revision 7 (round 7 PROCEED-WITH-REVISIONS, 10 findings folded into §3P and §12); revision 6 added Phase B design (§3P); revision 5 (round 5: 1 finding, Mac tie rule; round 4 PROCEED-WITH-REVISIONS, 2 findings folded into §13; round 3 PROCEED-WITH-REVISIONS, 5 findings folded into §13, A0, A1, A2, A4; round 1 PROCEED-WITH-REVISIONS, 13 findings; round 2 PROCEED-WITH-REVISIONS, 9 findings, folded into A0–A5 and §13; audit `AgentArtifacts/enviouswispr/runs/2026/11/20261130-102717-android-574-quality-plan-review-9c11/review-r1.txt`). Revision 1 splits the work: Phase A (this plan's build scope) is measurement, baselines and feasibility with no shipped-behaviour change; Phase B (the speed and placement design) is written as a revision of this plan from Phase A's receipts and reviewed again before any product-code change.

Founder decisions this plan implements (2026-11-30, #574 comments 7282781735 and 7282802476):
- Do not ship self-learning to Play until it works very well on BOTH local polish engines, S1 mini and EG-1 Micro.
- EG-1 Micro users must not need the S1 download for learning.
- Quality bar: Android matches macOS on the same tests, and the saved word is applied on the next dictation within 800 ms after a cold start (§13 defines each row exactly).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code
mixed_pr: false. Phase A adds androidTest/host bench code, native scoring entry points used only by the bench and the lab build, and run-folder receipts. Phase B scope is declared in its revision.

**PAR rows closed:** none.

**Hardware UAT:** Phase A: N (emulator plus a rented or disposable arm64 device for the packaged-scorer acceptance run, never Saurabh's personal S26). Phase B: Y, binding before Play (§13 row 6), on the merged, release-derived route.

## Preface — User Rubric

Persona: the founder and internal testers, then every Android user who turns on Learn from my edits. Benefit: a learned word is applied on the very next dictation, on whichever local polish model the user has, at the accuracy the Mac app has. Cost: decided in Phase B from measured memory and download size; Phase A changes nothing a user sees.

### Cross-persona check
Users who never turn learning on see no change in either phase. Phase A ships nothing to testers.

## 0. TL;DR

Phase A answers, with receipts, the five questions the speed and quality design depends on: (1) how good each Android judge is today when scored exactly as the Mac scores it, on pinned corpus files plus a fresh exploration set (a separate final holdout stays sealed until Phase B is locked); (2) where a cold later-use check spends its time, stage by stage, and how much of it can overlap the user's speech; (3) whether the S1 checker can run on S1's main phone route (GenieX) at all; (4) whether the shipped EG-1 Micro checker survives export to MNN with correct scores; (5) peak memory with learning on versus off. Phase B then picks the design from those numbers.

## 1. Problem

1. **Later use misses its deadline.** Each check binds `:dictionary`, loads `s1-polish`, loads the 484 MB S1 GGUF, inits the 80.8 MB LoRA, hashes the 8.1 MB prefix, restores it, decodes, and unloads (`DictionaryUseJudge.kt:20–34`, `DictionaryEngineService.kt:22`, `DictionaryConsent.kt:125–138`, `s1_jni.cpp:521–650` on 98a61858). Receipts: an app-bound fixture without ASR took 668–776 ms on the first check (`20261120-143306-…-22f6/README.md:13–17,41–43`); a bound S26+ run timed out at 801 ms (`20261128-100344-…-44e9/result.md:1–5`). Neither separates disk, scheduling, initialization and decode.
2. **Second miss path.** A pending learned inventory skips the check (`DictationSessionCoordinator.kt:1088`; load starts at take start, :409–421).
3. **The polish model is not resident across takes.** Polish binds per take and unbinds at finish (`origin/main:PipelineBindings.kt:97–125`, `DictationSessionCoordinator.kt:1397–1405`, `PolishService.kt:597–642`). First EG-1 Micro loads took 5.6–8.3 s on three phones including prefix build (#531 spike `RESULTS.md:123–129`).
4. **S1's main phone route cannot run the checker.** Eligible phones run S1 through GenieX (`origin/main:S1RuntimeKind.kt:21–65`, `S1Runtime.kt:34–37`), which exposes no adapter selection or token scores (`44e9/ready-model-finding.md`). Only the portable llama.cpp route can. The same finding recorded that the checker must not be routed through the active polish instance.
5. **No Judge 2 for EG-1 Micro on Android.** macOS ships `eg1c-micro-v1` (MLX LoRA on `eg1-micro-1.0-g3d` mlx-q6, threshold 0.20181324142004287). Android runs `eg1-micro-1.0-g3d-mnn-b32` on MNN `b6a32165`, which needs an MNN-exported split LoRA loaded as a child `Llm` (`llm.cpp:560–592`); our JNI has no LoRA or logits entry (`mnn_jni.cpp:293–371`).
6. **No Android accuracy receipt.** The lab harness covers 7 tokenizer fixtures, 3 Mac logit references, a bound positive, an ingredient negative, revocation during bind and one real-ASR mishearing (`DictionaryEditJudgeDeviceTest.kt:40–185`). No exam rows have run through Android.
7. **Reference numbers need exact definitions** (Codex r1 finding 7, recalculated from saved scores): Mac S1 research at 0.858 gives 76.25% caught / 1.51% wrong unweighted English (the 78.9% headline is a 70/30-weighted PC bf16 figure at 0.867); shipped Micro g3d gives 84.42% / 2.26% with an English-only tune cutoff (86.6% and 87.05% are pooled multilingual); Judge 1's 4.79% at 90% recall was the v30 finalist, while Android carries shipped v31 calibrated at 85% recall.
8. **Held-out sets are partly used.** The alias cutoff sweep read exam positives and everyday negatives (`tune_alias_cutoff.py:2–7,26–53`); the name library overlaps the exam.

## 2. Goals & non-goals

### 2.1 Goals (Phase A)
- Exact Android-vs-Mac baselines for Judge 1 and Judge 2 (S1) on pinned corpus files and the fresh-explore set (the only fresh set scored in Phase A). The final holdout is built and sealed in Phase A but scored only after the Phase B lock.
- A stage-by-stage cold-start timing receipt for the later-use check, and the overlap available from take start.
- A GenieX feasibility answer for the S1 checker.
- A qualified-or-not answer for the EG-1 Micro checker on MNN.
- Paired learning-On/Off memory receipts on an 8 GB-class device.

### 2.2 Non-goals
- Any change to shipped behaviour, the polish path, process placement or Play delivery (Phase B and the Play route plan).
- Retraining Judge 1 or `s1c-d5`. Retraining the Micro checker only by a Phase B decision.
- Languages other than English for the bar (other languages reported, not gated).
- Saurabh's personal S26.

## 2.5 Grounding brief

### 1. Trace producer → owner → consumer
- Learning: `DictionaryEditWatch` → `FinishedEditCandidate.from` (`FinishedEditCandidate.kt:28–57`) → Binder → `DictionaryEngineService` (`:dictionary`) → `DictionaryTokenizer` (Rust JNI) + `DictionaryEditJudge` (ONNX Runtime 1.30.0, `app/build.gradle.kts:193`; new session per call, `DictionaryEditJudge.kt:15–30`), approve at p ≥ 0.6803221702575684 (`DictionaryEngineService.kt:20,50–51`).
- Later use: `DictationSessionCoordinator.kt:1079–1122` (deadline :1092; rechecks take, vocabulary revision, consent and deadline before send and publish, :1084–1122,1183–1198) → `DictionaryJudgeClient` (`BIND_AUTO_CREATE`, :72) → `DictionaryEngineService.checkUse` (process-kill on timeout, :77–109) → `DictionaryUseJudge.decide` → `S1Native` (llama.cpp `ca3d5a3e`, top-20 A/B read, abstain when neither letter appears, `s1_jni.cpp:628–650`), approve at P(B) ≥ 0.858.
- Polish: per-take binding; S1 via GenieX or portable llama.cpp; EG-1 Micro via `EgOneMnnRuntime` → `MnnNative` (MNN `b6a32165`, prefix-cache handle patch, HTTP resources and logcat disabled, `mnn-android/src/main/cpp/CMakeLists.txt:15–41`).

### 2. Existing authority
- Mac scoring, two implementations: S1 `LlamaLearnedWordChecker.swift:90–114,151–156,187–206` (`n_probs: 20`, sums exact A/B entries); EG-1 `EnviousDecodeWordCheck.swift:218–248` and `EnviousDecodeWordChecker.swift:150–158` (full softmax, inclusive `>=`). Research scorers `score_j2.py`, `s1_mac_score.py:45–58`, `final_report.py:53–60`. Mac qualification runner `p3-c3/qualify.py:27–35,70–75` reads `pc/questions/sft-*`.
- Timing method: `Tests/RuntimeUAT/auto_dictionary_bench.py:141–174,213–229` (paired Off/On arms, cold take separate).
- Android device tests to reuse: `MnnNativeDeviceTest`, `Eg1MicroHardwareDeviceTest`, the S1 prefix probe, `DictionaryEditJudgeDeviceTest`.
- Upstream precedent: llama.cpp `llama-server` per-request LoRA and top-N probabilities; MNN split LoRA child models (`docs/transformers/llm.md`).

### 3. Prior attempts and live direction
- Nov 20 and Nov 28 runs (§1.1). The Nov 28 finding proposed an early connection to the isolated `:dictionary` worker after Stop, without loading weights until a candidate matches, and called that a scope decision (`44e9/ready-model-finding.md`). Phase A measures that option against warm-up at take start.

### 4. Lifecycle, trust and process boundaries
- Phase A adds no production path. Bench entry points are lab-only (`DICTIONARY_QUALIFICATION`) or androidTest-only.
- Bench inputs are public or founder-recorded corpora read from run folders; no user data. Outputs go to run folders.

### 5. High-risk premises, each proven in the step that depends on it
- P1 (A1): host and packaged-device scorers agree; acceptance numbers come from the packaged arm64 scorer only.
- P2 (A4): the MNN split export injects every expected tensor pair of the g3d adapter and leaves the base identity unchanged.
- P3 (A4): an MNN child `Llm` returns last-real-token logits without disturbing the base's polish output or prefix session.
- P4 (A3): GenieX 0.4.0 has (or lacks) adapter selection and token scores.

## 3. Design (Phase A)

### A0. Pin the corpora; build two fresh English sets
- **Pin** every historical input by path and SHA-256 in a run-folder manifest: Judge 2 `pc/questions/sft-*` tune/exam/everyday files read by `p3-c3/qualify.py`, Judge 1 `night-0925` tune/exam, everyday alias rows, name-library harm cases. The runner fails on missing, duplicate or invalid rows and counts valid abstentions separately from failed rows.
- **Exclusion inventory** before any fresh row is drawn: pin the Common Voice English release and its source manifests, and enumerate every accessible training, tune, exam, everyday and name-library input for both judges (Judge 1 also drew from separate Common Voice runs, podcasts, YouTube and YODAS; the everyday builder reused old fixes and manifests: `split.py:1–6,16–22`, `build_cv_bench.py:59–84`, `everyday_alias_test.py:43–77`). Audit overlap by clip, speaker, normalized sentence and alias family; record exclusion counts.
- **Fresh sets**, built from actual Parakeet output aligned to the reference text (speech slice), with generated pairs labelled as a separate slice. Slices: true fixes, real-name substitutions, ordinary-word collisions, partial edits. Label rules and minimum counts per slice are written before sealing. Fresh-explore and the final holdout are disjoint from each other as well as from historical inputs: a recorded cross-set check by clip, speaker or source group, normalized sentence and alias family runs before sealing.
  - **Fresh-explore set:** may inform Phase A and Phase B decisions.
  - **Final holdout:** sealed; its digest is posted on #574. It stays closed, with no scores computed, until Phase B locks scorer, model files, prompts, thresholds and eligibility rules and Codex gives the Phase B all-clear. I open it once, in one recorded run, and post the opening note on #574 before the run.
- All Phase A decisions use tune, historical sets and the fresh-explore set only.

### A1. Accuracy bench
- **Build to test:** a named lab variant, `dictionaryQualification` debug APK with both native modules built with the release CMake build type and flags, plus the instrumentation APK; locally signed. Fixtures are staged to app-private storage by `adb push` + `run-as`; results are pulled the same way. Every receipt records APK, native library and loaded asset SHA-256. The receipt records the effective native compile flags and test macros of the lab libraries (`llama-android/build.gradle.kts:41–46`, `mnn-android/build.gradle.kts:28–34`) and how they differ from release. A check confirms the ordinary release build exports none of the bench JNI symbols (`nm -D` on the release `.so` files).
- **Where:** arm64 emulator for smoke (the app and MNN are arm64-only, `app/build.gradle.kts:44–61`, `mnn-android/src/main/cpp/CMakeLists.txt:8–10`); a physical arm64 device for acceptance numbers. Host parity is optional, labelled as an iteration check, never acceptance.
- **Mac reference, measured fresh:** run the actual shipped Mac implementations on the same row IDs with pinned models, adapters, helper binaries, prompts and token contracts: S1 `LlamaLearnedWordChecker` (`/completion`, `n_probs: 20`), EG-1 Micro `EnviousDecodeWordChecker`, Judge 1 `CoreMLCorrectionJudge`. The historical research scorers are reported only as history.
- **Android arms:** S1 current path (top-20, abstain); S1 full-logit candidate (same Android inputs, scorer-only difference); Judge 1 current; EG-1 Micro after A4. Each row gets one of three outcomes: scored, valid abstention (neither letter in the list), or failed (native or malformed result); the lab entry returns them distinctly (today both abstention and failure return `-1`, `s1_jni.cpp:598–650`). Controls: rows known to yield A-only, B-only and neither letter, checked against the shipped Mac top-20 log-probability response (`LlamaLearnedWordChecker.swift:178–206`); a forced-failure control; Mac Judge 1 logit references (`DictionaryEditJudgeDeviceTest.kt:149–185`) reproduce first.
- **Memory** is sampled during these runs (A5).

### A2. Cold-start timing receipt
- **Lab stage markers on one monotonic clock:** Stop, bind requested, process up, library open, consent/model verification, prefix hash, base load, adapter load, prefix restore, inventory ready, prepared text ready, queue wait, decode, score returned, editor receipt.
- **Arms, each labelled with the actual polish route and the actual checker that ran:** (1) unmodified S1 baseline; (2) bind-only at Stop; (3) bind-only at take start; (4) bind plus S1 checker warm-up at take start in `:dictionary`; (5) MNN checker bound only after a prepared-text candidate match (cold MNN control); (6) and (7) the same as (2) and (4) with the MNN checker. Arms 5–7 run after A4 and are labelled "unavailable" until then.
- **Conditions:** process restart vs live process; existing disk cache vs first cache build; takes of 1–2 s and 10+ s; polish S1 (GenieX and portable), EG-1 Micro, cloud and off; candidate match and no match.
- **Report:** take start is stamped; per-stage times; the checker deadline outcome and the editor receipt as separate outcomes; prepared-text-to-editor time against 800 ms; total Stop-to-editor time, inventory skips, timeouts and no-match cost, each paired with learning Off under the same fixture, backend, ASR retention, cache and thermal state.

### A3. GenieX feasibility
- Preflight the rental: an actual GenieX S1 generation, with the GenieX SDK digest, selected runtime and compute unit recorded.
- Result is one of: **supported** (a real call with adapter on and off gives different A/B scores), **unsupported by the pinned public API** (cited from the pinned API surface, `44e9/geniex-public-model-api.txt`, `S1GenieXRuntime.kt:54–125`), or **probe blocked** (the device did not select GenieX).
- Portable S1 scoring in `:dictionary` stays an A2/A5 arm; Phase B decides placement.

### A4. EG-1 Micro checker on MNN
- First reproduce the no-adapter export with the pinned toolchain (MNN `b6a32165` llmexport, pinned merged g3d input, exporter and converter versions, shipped flags). Pin export and packaging as separate steps: compare the raw output with the archived raw export (`mnn-model-b32/`), then apply the recorded packaging step that produced the shipped package (`eg1-micro-mnn-b32-ship/`: `config.json` sampler `greedy`, `is_visual: false`, vision config removed; `llm_config.json` `is_visual`) and confirm all five admitted hashes of `ModelManifest.eg1Micro` (`ModelManifest.kt:96–101`).
- Then export `--lora_path <eg1-micro-wordcheck-g3d-c001 PEFT> --lora_split`. Gate: after the same packaging step, the five base files equal the admitted hashes; expected vs injected tensor pairs, shapes and scales (including `in_proj_qkv`, `in_proj_z`, `out_proj`); add-on size.
- Load proof on device against the exact admitted base files: graph/tensor coverage, prompt tokens (Mac `checker_prompt.py` form), A and B token ids, the selected logit row (last real token), finite scores, a base-only control that differs, repeatable child scores alone and interleaved with base polish.
- Stage an abort between the base's two prefix calls during polish; compare recovery with a base-only control. Report clone/load time, memory delta and file-descriptor growth.
- Score on A1's bench with the cutoff frozen on tune. Result: **qualified**, **failed** or **unresolved** under §13 rows 3–4. On failed or a changed base, stop and bring Saurabh the choice (new EG-1 Micro base with polish exam rerun, a merged 4-bit checker of about 600 MB, or a retrained checker).

### A5. Memory, inside the A1–A4 runs
- Reuse the existing sampler (`Eg1MicroHardwareDeviceTest.kt:422–464`) extended to timestamped per-process readings for the app, `:polish`, `:dictionary` and the ASR host, with same-time aggregate PSS, RSS, anonymous and file-backed memory, process restarts, missing samples, exit reasons and low-memory kills, marked at arm boundaries.
- Learning-On vs Off pairs as in A2. Judge 1 with and without a cached ONNX session. The headroom limit is set in Phase B.

### A6. Phase B revision
Write Phase B into this plan from A0–A5 receipts: placement and warm-up of Judge 2, Judge 1 session lifetime, inventory wait, scorer choice, the EG-1 Micro artifact, memory headroom limit, carrying forward the Play plan's Off/On ordering, file locks, absolute deadline, cancellable async request, local-only checker path with privacy probes (field context, learned pairs, manual vocabulary, final text), the English admission rule from the Play plan (D11: learning and later use only on a confident `Known("en")`), and the end-to-end drill (§13 row 6). Then Codex review to PROCEED-AS-PLANNED and Gate 2 with Saurabh.

## 3P. Phase B design (revision 7, from Phase A receipts; round 7 findings folded in)

Receipts: run folder `enviouswispr-android/runs/2026/11/20261130-121610-android-574-phase-a-dc63/` (README.md; a1 accuracy,
a2 timing, a3 GenieX, a4 export). "Phone" = physical Pixel 8 (shiba, API 35, Firebase Test Lab). Bench code: branch
`feat/574-dictionary-phase-a` (fb5350b1, 90717e66, 3a37923e, a1ee1de1, plus the round 7 code fixes).

### What Phase A established (platform and cutoff named per result)
- **Judge 1:** phone and emulator scores are identical (max difference 0); phone vs Mac median |ΔP| 2e-4. At the
  §13 90%-recall tune cutoff: phone exam 91.75% recall / 10.63% false learns, Mac 91.83% / 10.67%. At the shipped
  cutoff 0.6803: phone 86.36% / 5.23%, Mac 86.49% / 5.24%.
- **S1 checker:** shipped top-20 scorer and full-vocabulary arm gave the same decisions at the tested cutoffs
  (scores differ numerically on 7,116 of 17,020 rows). At 0.858, phone and Mac differ on 85 of 17,020 decisions
  (50 exam rows); two identical Mac runs differ on 30 decisions (exam catch rate 76.28% vs 76.30%). At its phone tune
  cutoff 0.8637 the phone exam gives 75.66% caught / 1.45% wrong, against the Mac comparison point 76.30% / 1.53%;
  everyday false changes 10.08% vs 10.55%.
- **EG-1 Micro checker:** the unpatched split export changes the base; the patched export injects 156/156 pairs,
  writes a 45,591,320-byte add-on, and leaves all five admitted base files matching their hashes after normalising the
  random `mnn_uuid` field of llm.mnn (the shipped llm.mnn is used byte for byte). Phone scoring of all 17,020 rows ran
  (median 1.21 s per row, child preloaded, no polish). Phone exam 84.00% caught / 2.70% wrong vs Mac comparison point
  83.08% / 1.99%; everyday 13.57% vs 12.99%. Emulator fresh-explore at the emulator tune cutoff: 2.97% wrong.
  Stricter predeclared tune caps on phone scores: 1.5% → exam 80.26% / 2.10%; 1% → 74.83% / 1.35%.
- **Name-harm slice (§13 row 4):** not yet scored on either platform; the rows still have to be built from the name
  library. Row 4 is therefore open for both engines.
- **Timing (simulated takes, polish idle):** the bench sleeps for the take and a fixed 700 ms preparation interval,
  then calls the shipped checker with one fixed sentence. Phone: shipped path 12/12 timeouts, bind-only arms 24/24
  timeouts (36/36 non-warm), base loaded at take start 666 and 683 ms medians, 12/12 within 800 ms. Stage split from
  traces: worker ~360 ms, S1 base load ~440 ms, adapter ~60–67 ms, prefix restore ~4 ms, decode ~470–482 ms.
- **GenieX 0.4.0:** the pinned public API has no adapter selection or token scores (A3); the S1 checker runs on
  portable llama.cpp in `:dictionary` on every phone.
- **Memory:** only post-decision snapshots exist (warmed `:dictionary` ~81 MB after unload; isolated phone scoring
  processes ~716 MiB S1 and ~994 MiB Micro). No peak measurement with ASR and polish live.
- **Not yet proven for MNN serving:** cold child creation timing, concurrent polish, prefix interleave, abort recovery,
  file-descriptor growth on the phone.

### B1. Take-scoped warm-up (S1 checker), owned and bounded
- **Trigger (text-free):** at take start, when consent is current, the checker files are admitted, the learned
  inventory for the active dictionary is non-empty, and memory admission (B3) passes, the coordinator asks the
  `:dictionary` worker to prewarm. Prewarming uses no text. Language admission (D11 `Known("en")`) is still required
  before any text is sent to the checker.
- **Owner and key:** the worker holds at most one warm state, keyed by the admitted base, adapter and prefix revisions,
  the consent generation and the take id. A check whose key differs gets no warm state (cold path).
- **Bounded:** prewarm is a registered operation with its own deadline and cancellation; it never blocks a judge call
  that already holds a deadline (a judge call cancels or waits on prewarm only within its own remaining budget). Worker
  `onDestroy` cancels prewarm and kills the process if native work is in flight, like a judge call.
- **Retire:** on the take's check, take cancel or failure, take end without a candidate, consent change, vocabulary
  revision change, and model or file change, the warm state is unloaded at once. No grace period until a back-to-back
  take receipt shows a measured benefit and correct teardown.
- **Deadline:** 800 ms from prepared text, absolute, re-checked before publish (unchanged).
- **Gate before build (B1 receipt):** on the phone, with real ASR, real polish (S1 portable, S1 GenieX, EG-1 Micro,
  cloud, off) and the editor handoff in the same take, warm arm, ≥30 eligible positive takes per polish route (the
  learned word misheard and correctable) plus no-match and ingredient controls. A positive take succeeds only when the
  editor receives the expected correction exactly once within 800 ms of prepared text; timeouts, skips and unchanged
  insertions of a positive are misses. Pass per route: ≥29/30 positives succeed, p95 prepared-text-to-editor ≤ 700 ms,
  zero wrong insertions on controls, no low-memory kill. A wrong insertion or unsafe memory result stops that route.
  A route that fails only on timing triggers B2.

### B2. Early decode (only if the B1 receipt requires it)
- Start the check on the raw-ASR proposal while polish runs. At prepared text, rerun the shipped matcher on the
  prepared text; accept the early decision only if the current proposal has the same exact checker input (word, A and
  B text) and replacement span, and the take, inventory revision, consent generation, language and editor checks are
  still valid at publication. The edit is applied to the prepared text.
- The early request carries its own request id and its own bounded deadline (it starts before prepared text exists);
  the final decision deadline stays anchored to prepared text. The worker reports when a request has stopped.
- Otherwise cancel the obsolete early request, and start the normal check only after the worker confirms it has
  stopped and while budget remains on the prepared-text deadline; if not, publish prepared text unchanged.

### B3. Memory admission
- Measure synchronized per-process and aggregate peaks on an 8 GB phone with ASR retained, real polish active, and
  cold and warm checker arms, separately for the S1 and EG-1 Micro checkers. Set one admission budget per checker from
  those peaks.
- When admission fails, the take publishes prepared text unchanged and starts no checker model load.

### B4. S1 scorer and cutoff
- Keep the shipped top-20 scorer. Android cutoff frozen on phone-scored tune: 0.8637. §13 row 2 is missed by 0.64 pt
  of catches with fewer wrong swaps; row 4 everyday met, name-harm open. Founder decision D-1.

### B5. Judge 1
- Runtime unchanged (one ONNX session per call inside the 2 s edit budget). Founder decision D-2.

### B6. EG-1 Micro checker
- Artifact path: the patched split export on the byte-identical shipped base. Quality is below the bar as exported.
  Candidate fix: retrain the checker LoRA against the 4-bit block-32 base (quantize-dequantize during training, same
  data and recipe as `eg1-micro-wordcheck-g3d-c001`) on the RTX PC, export with the patched exporter, requalify on
  tune and fresh-explore. Effort is not yet measured. Founder decision D-3.
- MNN serving proof (cold child creation, concurrent polish, prefix interleave, abort recovery, descriptor growth,
  memory) is a Phase B receipt before build.

### B6-R9. EG-1 Micro checker build (revision 9, 2026-12-01)

Receipts: run folder `enviouswispr-android/runs/2026/12/20261201-003000-android-574-b6-micro-checker-placement-944a/` (README.md).
Founder 2026-12-01: "I don't want to launch S1 without Micro"; D-3 option (c) is withdrawn; both checkers ship together.

**What the B6 receipts established (Pixel 8, Test Lab, prime-then-read)**
- Checker time is set by token count on the CPU; the split LoRA adds ~5% (host 180 vs 188 ms); no MNN runtime setting beats the
  shipped one (sweep inside a 21% heat drift).
- Instruction tokens (64) can be read at take start, off the deadline (scores identical to a full read, 400/400).
- Prompt: the Mac HelperWordCheck form with A and B trimmed around the changed spot (spot = common prefix and suffix of A and B):
  k = 6 words each side, narrowed one word at a time down to k = 1 until the rest (text after the system turn) is at most 49 tokens
  by the shipped MNN tokenizer (host HF count is exactly 48 on the same rows, 400/400). Product rule (r2 #5): a pair still over
  49 at k = 1 gets no check (abstains); qualification applies the same rule and counts those positives as misses (3 of 10,761
  exam rows).
- The existing add-on loses accuracy on capped prompts (exam wrong 2.76%), so the checker was retrained on capped prompts
  (`eg1-micro-wordcheck-g3d-capped-c001`, same data, recipe and hyperparameters as c001, data rewritten by
  `retrain/make_capped_data.py`) and exported with the A4 patched exporter: all five shipped base files match; add-on
  `lora.mnn` 45,591,320 bytes, sha256 `ce912a44ba6934c61137152fdc153d4e87f6d6c9d5ee8982760b194b49fc4fcb`.
- Host accuracy, retrained add-on on capped prompts (score_bar rules, host tune-frozen 0.8856): exam 81.66% caught / 2.02% wrong
  (Mac comparison point 83.08% / 1.99%), everyday 12.14% (Mac 12.99%), name-harm 36.1% (original add-on 38.1%).
  Phone accuracy is not yet measured for this add-on.
- Phone timing, retrained add-on, capped rows (rest only; instructions primed): matrix-83am5c74fhvoa 400/400 within 700 ms,
  median 401, p95 545, max 665. One unit (matrix-2h3wepk1fatlr) ran 1.6x slow on every part including the instruction prime
  (1210 vs 571-814 ms); a same-time control with the original add-on reproduced the earlier unit speed.

**Decided 2026-12-01, D-4:** "the variance is fine for now" (internal testing). Recorded §13 rule for EG-1 Micro row 3:
caught ≥ Mac comparison point − 1.5 pt, wrong swaps ≤ 2.8%, at the phone tune-frozen cutoff (tune cap 2%), exam and holdout;
row 4 unchanged (everyday ≤ 14.0%, name-harm ≤ 41.5%). Phone gate 1 (2026-12-01, `a1/bar/phone-micro-c48`): cutoff 0.8840,
exam 82.02% caught (Mac 83.08%, −1.06 pt) / 2.15% wrong, everyday 12.21%, name-harm 38.1%: all rows met.

**Final holdout (opened once 2026-12-01, run `enviouswispr-android/runs/2026/12/20261201-201015-android-574-final-holdout-9214/`):**
S1 met every row. Two fixed limits missed, with the phone equal to or better than Mac on both: Judge 1 false learns 9.14%
(Mac 9.14%, limit 5.5%) and EG-1 Micro everyday 16.28% (Mac 16.95%, limit 14.0%). Every other row met (Judge 1 recall
92.07%; S1 81.65% caught / 1.43% wrong / 14.77% everyday; Micro 88.70% caught / 2.49% wrong).
**Decided 2026-12-01, D-5:** the founder chose "Ship it": for this release those two rows read "no worse than the Mac app".

History (D-4 as asked): the retrained add-on misses §3P D-3's "caught ≥ Mac comparison point" by 1.4 pt at the
tune-frozen cutoff; no tune cap meets all four EG-1 rows (tune cap 2.3%: 83.61% caught, but name-harm 43.0%). Proposed rule:
EG-1 Micro caught ≥ Mac comparison point − 1.5 pt with D-3's wrong (≤ 2.8%), everyday (≤ 14.0%) and name-harm (≤ 41.5%) rows
unchanged, on phone-scored exam and holdout at the phone tune-frozen cutoff (tune cap 2%). Recorded in §13 before the holdout.

**Placement: `:dictionary`, beside the S1 checker** (round 3; replaces option A after two review rounds found lifetime,
queueing and teardown defects of one class inside `PolishService`, and an independent design review ranked `:dictionary`
first, A last: `20261201-173122-android-574-b6-r9-plan-review-a721/design-review.txt`)
- Owner: `DictionaryEngineService` and its single worker, with B1's owner, key, bounded warm-up, retire and kill-on-destroy rules
  unchanged. `DictionaryUseJudge` gains a Micro branch; `:dictionary` loads the MNN library itself. Its native state (`g_llm`,
  `g_checker`) is private to `:dictionary`; `:polish` and its worker are untouched, so a checker cannot delay, abort or kill polish.
- Base weights (r3 #1-#2, r4 #1-#2, #4): a private engine cache under its own root,
  `noBackupFilesDir/dictionary-cache/<eg1Micro id>/<revision>-<MNN_VERSION>` (outside `EngineCache.root`, so the polish load's
  `sweepExcept` and `sweepScratch` can never reach it; only `:dictionary` and model writers touch it). Built once at Dictionary
  prepare time, outside dictation, on the Micro worker (below), only when no take is active and memory admission (B3) passes
  (r5 #2). Order (r5 #1, #3): remove abandoned staging; check free space ≥ cache size + 128 MB; under a shared
  `DictionaryModelLock` lease (it only reads the installed base) build into staging with one full load and unload; release the
  lease; write `cache-manifest.json` (every cache file's name and size, base revision, engine build) into staging; take a short
  exclusive lease, recheck that the prepare generation captured at admission is still current (Remove, repair and model change
  bump it, r6 #1) and the verified inputs are unchanged, rename staging into place (this commits the generation) and bump the
  authorization generation; release. Micro readiness is derived from the
  committed folder itself: its name (base revision, engine build) and its manifest, whose every file must exist at the recorded
  size (r6 #3), so a death between rename and notification is recovered and a partial generation never reports Ready. A
  committed generation that still fails to load at warm is retired (only the generation that warm opened, under the exclusive
  lease, r6 #1) and Micro returns to PREPARING; the next prepare rebuilds it. The build has a 120 s bound;
  past it `:dictionary` ends, which also ends any in-flight edit decision: that edit is simply not learned (the existing edit
  judge failure path, nothing inserted or changed) and the next edit starts a fresh process. Prepare retries on the next consent
  on, model change or app start with consent on. A take loads only a committed generation, CPU only, no prefix folder. Cost: about 700 MB (699,969,536 bytes, the weight part of
  `eg1Micro.engineCacheBytes`) more storage for Micro learners, shown in the Dictionary download size and Storage; no page
  sharing with `:polish` is assumed.
- Workers (r4 #2): `:dictionary` gets a second single worker for EG-1 Micro native work (prepare, warm, score, cleanup). The edit
  judge and the S1 checker keep the existing worker, so a cache build never delays edit learning; a Micro take that arrives while
  the build runs abstains.
- Warm (at take start, B1 trigger): load the base from the cache, create the child from `lora.mnn`, prime the instruction tokens.
  Check (dispatched only when the remaining budget covers the measured p95 score, IPC, publication and editor handoff:
  provisionally 650 ms, derived from release-build timing and frozen before the 29/30 and 30/30 counts, where skips and
  timeouts of positives are misses; warm-ready rate recorded, r3 #5, r4 #5; the main deadline stays final): score only an
  already-primed child (one tokenization, exact primed prefix, single-token labels, rest ≤ 49 tokens, finite
  logits), once. Then retire: free the child, then the base, on the worker, within B1's existing teardown bound. A take whose warm
  has not finished when prepared text arrives abstains (no load inside the 800 ms budget).
- Operations (r3 #3, r4 #3): prepare, warm, score and retire are registered under one admission gate before they are queued;
  the gate also records resident native state (a loaded base or child, primed or not). Retire is keyed to its take; cleanup always
  runs on the Micro worker with its own bound (2 s); the next operation starts only after cleanup finished or the process died.
  `onDestroy` never runs native cleanup: when any operation is pending or native state is resident it ends the process, so no new
  service instance can reach the JNI globals. A decision is published before its cleanup starts. Drill: unbind and immediate
  rebind after warm-ready, during prepare, and during cleanup.
- Files: `DictionaryModelLock` (play-route D3/G2) is held shared by `:dictionary` from before it opens the EG-1 Micro base, its
  engine cache or `lora.mnn` through native cleanup, exactly as for S1. Every writer of those files (EG-1 Micro delivery adoption,
  repair, removal, engine-cache removal on model removal, `dictionaryCheckMicro` delivery) takes it exclusive after
  `ModelSwap.exclusive` has revoked `:dictionary` (play-route 3a-6 I3). `:polish`'s own cache build writes only a folder that has
  no build marker yet, which `:dictionary` never opens.
- Memory: a second MNN runtime, tokenizer and work buffers, the add-on's float weights (~46 MB) and child KV are private to
  `:dictionary`; base weights are clean file-backed pages of the private cache (reclaimable, not shared with `:polish`).

**Checker route and authorization** (r1 #4, #5)
- One take-start snapshot holds the polish policy and the saved local model; the checker route comes from that snapshot
  (EG-1 Micro → Micro checker; S1 mini → S1 checker; both in `:dictionary`). A saved-model change applies from the next take and invalidates the
  current take's optional check (no rerouting).
- Off or cloud polish with EG-1 Micro saved: identical to local polish (the checker never depends on `:polish` beyond the
  engine cache built at prepare time).
- The warm starts only after the learned inventory has loaded and is non-empty (awaited off the recording path), with consent,
  memory admission and D11 English admission still required before any text is sent.
- Readiness split: `learningReady` (edit judge files, B5) and `useReady(route)` (route's checker files and base; for EG-1 Micro also a published
  private cache for the verified base and engine build, otherwise PREPARING with Retry, r4 #4) under one opt-in;
  edit learning needs only the first. Later use binds a token {consent generation, route, a monotonically increasing authorization generation bumped by every S1, EG-1 Micro and dictionary file mutation, every
  saved-model (route) change and every engine-cache publication or invalidation, captured with the verified readiness snapshot
  (r2 #3, r3 #4), take id}
  captured at take start, carried through the warm and check calls and their result, and rechecked at dispatch, at worker entry
  (against the admitted warm), and at the publication reservation
  (`DictationSessionCoordinator.publishPreparedText`). `DictionaryConsent.sharedModelChanged` bumps the model revision before
  any mutation, synchronously, so a reservation after it fails the recheck and the prepared text lands unchanged.
- Coordinator: checker-side `CancellationException`, Binder death and rejection become abstention; a cancellation of the take
  itself still propagates (fixes the path where a checker cancellation could skip publication).

**Gates before Play (in order)** (r1 #3, #8)
1. Phone accuracy for the retrained add-on with the Kotlin prompt builder: tune, exam, everyday, name-harm on Test Lab Pixel 8;
   host/phone decision parity reported; §13 verdict with D-4 recorded in §13 first.
2. Pipeline receipt (B1 bench, Micro route, Micro checker in `:dictionary`; local, Off and cloud polish): ≥ 29/30 positives (B1 rule) with the expected text
   exactly once, p95 prepared-text-to-decision ≤ 700 ms; prime time per take recorded as unit speed.
3. B3 memory (r3 #6): on the release-derived build, checker-on against checker-off under retained-ASR memory pressure and
   sustained back-to-back takes: synchronized private and file-backed peaks, base plus child, warm and cold, no-candidate takes,
   warm overlapping the edit judge, and a take starting during a full cache build (r6 #2; if this fails, prepare stops when a take
   starts and resumes after it, dictation unaffected). Pass: zero low-memory kills, no wrong or duplicate editor writes on controls; Stop-to-editor
   latency reported against checker-off. Admission budget set from the peaks.
4. Serving proof: (a) private cache: interrupted and repeated prepare builds publish only complete generations; a take never loads an
   unpublished one; polish output and its prefix-cache hit unchanged with `:dictionary` active; teardown stall drilled too; (b) 30 alternating polish/check takes; (c) a real take and an edit during a cold build, then a forced prepare timeout: dictation normal, the edit
   abstains, the next edit is judged (if stop-and-resume ships, verify instead that prepare releases its resources without
   delaying dictation and restarts after the take, and run the forced-timeout edit drill separately, r7); low-space retry and an incomplete published generation rebuild (r5 #2, #3); death or stall
   injected during warm (base load, child creation, prime) and score: exactly one fallback insertion within
   the polish watchdog after a warm fault and within 800 ms of prepared text after a scoring fault; `:polish` stays alive; the next
   take checks normally; fd count flat; (d) Off/cloud with Micro saved, saved-model change mid-take,
   add-on replacement during a take; (e) a build with `dictionaryLearning=false` never warms the checker.
5. §13 row 6 drill (founder bar, unchanged): 30/30 cold-start runs per engine with the editor receiving exactly one corrected
   insertion within 800 ms, on the release-derived build, plus short cold takes and back-to-back takes.

### B7. Carried forward from the Play route plan
- Off/On ordering, file locks, absolute deadline, cancellable async request, D11 English admission, end-to-end drill
  (§13 row 6).
- **Privacy boundary (exact):** field context, learned pairs, checker prompts and any speculative checker output stay
  on the phone. The existing opt-in cloud polish request keeps its current inputs (cleaned transcript and permitted
  manual vocabulary) and gains none of the checker's inputs. Probes check the four markers on success, timeout and
  cancellation, including diagnostics and outgoing telemetry.

### B8. Order
1. Gate 2: D-1, D-2, D-3.
2. Phase B receipts: B1 (and B2 if required), B3 peaks, name-harm rows for §13 row 4; MNN serving proof and the
   EG-1 Micro retrain only when D-3 keeps EG-1 Micro in scope (under D-3 (c) they wait until Micro is enabled).
3. Build B1/B3 (+B2), wire the EG-1 Micro checker (only if its proof passes); `a1/score_bar.py` already rejects
   duplicate ids, unknown statuses, boolean and out-of-range scores, and prints PARTIAL until the name-harm slice is
   scored; it must read the name-harm slice and the Mac comparison before any full §13 verdict. Before the holdout is
   opened, the founder's Gate 2 choices are written into §13 as exact rules (cutoffs, recall floor, false-learn limit,
   tolerances); the holdout is then opened once after the lock and Codex all-clear (§13 row 5).
4. Drill (§13 row 6), then resume the Play route plan.

### Founder decisions for Gate 2 (each acceptance is an explicit waiver of the approved bar)
- **Decided 2026-11-30, D-3:** "I'm ok with 2.7 number to get it rolled out and tested." The current EG-1 Micro
  add-on (patched export, byte-identical shipped base) is accepted for internal rollout and testing with §13 row 3's
  2% wrong-swap cap waived; recorded rule: EG-1 Micro exam and holdout wrong swaps ≤ 2.8%, caught ≥ the Mac comparison
  point, at the phone tune-frozen cutoff. The 4-bit-aware retrain is not started. MNN serving proof (B6) stays binding.
- **Decided 2026-12-01, EG-1 Micro row 4:** "I accept" (asked: accept EG-1 Micro's slightly worse safety numbers
  for testing). Recorded §13 rule for EG-1 Micro row 4: everyday wrong swaps ≤ 14.0% (phone 13.57% vs Mac 12.99%) and
  name-harm ≤ 41.5% (phone 40.92% vs Mac 37.60%) on exam and holdout at the phone tune-frozen cutoff. S1 row 4 stays
  binding unchanged (phone 10.08% / 37.08% already within Mac). Rollout scope is internal testing only.
- **Decided 2026-11-30, D-1 and D-2:** "Acceptable range for mobile device." Recorded §13 rules for rows 1, 2 and 5:
  S1 checker exam and holdout caught ≥ Mac comparison point − 1.0 pt, wrong swaps ≤ 2% (phone tune-frozen cutoff);
  Judge 1 at cutoff 0.6803221702575684 on both platforms, exam and holdout recall ≥ 85% and false learns ≤ 5.5%, and
  not worse than Mac by more than 0.5 pt on either. Everyday and name-harm rows (row 4) and the drill (row 6) are
  unchanged.
- **D-1 S1 checker.** (a) Waive the tie rule for S1 catches within 1 point of Mac when wrong swaps and everyday changes
  are no worse than Mac (phone 75.66% vs 76.30%, wrong 1.45% vs 1.53%), still subject to name-harm and the holdout.
  (b) Keep the tie rule: S1 stays unqualified until a better cutoff rule or scorer is found and re-measured (no fix is
  known yet).
- **D-2 Judge 1.** (a) Waive the 5% cap and the 90% recall target: accept the shipped operating point (phone 86.36%
  recall / 5.23% false learns, Mac 86.49% / 5.24%). (b) Keep the gate closed until separate Judge 1 work reaches 5% at
  90% recall (outside this plan).
- **D-3 EG-1 Micro.** (a) Try the 4-bit-aware retrain on the PC (unproven, effort not measured), Play stays on hold.
  (b) Keep Play on hold and test the current Micro add-on further (for example a stricter predeclared cap: 1.5% tune
  gave 80.26% / 2.10% on the exam, still over 2%). (c) Reverse the both-engines-before-Play decision: ship learning
  for S1 users first; EG-1 Micro users get learning off (no S1 download required). The initial build is then scoped
  to S1 with every S1 gate binding; the EG-1 Micro checker is enabled only after its own proof and qualification.
- Whatever is chosen is recorded as an exact §13 rule before the holdout is opened (for D-2 (a): Judge 1 cutoff
  0.6803221702575684 on both platforms, exam and holdout recall ≥ 85% and false learns ≤ 5.5%, and not worse than Mac by more than 0.5 pt on
  either).

## 3b. Ownership justification
Phase A adds bench and lab-only probes; no production owner changes. Phase B states placement.

## 3c. Single authority
§3c-answer: Phase A introduces no new production authority; the bench reuses the shipped JNI scoring entry points, ONNX judge and Rust tokenizer, and all Phase B placement is decided from Phase A receipts in a reviewed revision.

## 4. Contract deltas
Lab/androidTest-only: native scoring entry points for the bench (`S1Native` scoring without unload, `MnnNative` child-LoRA scoring), stage timing markers behind `DICTIONARY_QUALIFICATION`.

## 5. State and lifecycle audit
Bench runners own their native instances for the run and release them at the end; no app state changes.

## 6. Downstream consumer matrix
None in production. The Play route plan consumes the Phase B outcome (§3.7 hand-off moves to Phase B).

## 7. Failure-mode × caller table
| Failure | Result |
|---|---|
| Corpus row missing/duplicate/invalid | runner fails, no partial score |
| Host and device scores disagree | acceptance uses device; host result discarded |
| GenieX lacks adapter/score API | S1 checker stays on portable llama.cpp in `:dictionary` |
| MNN export changes base or misses bar | stop; Saurabh chooses |

## 8. Caller-visible signals
None for users in Phase A.

## 9. Fallback source of truth
Unchanged: prepared text.

## 10. File-by-file changes
Phase A: `app/src/dictionaryQualificationTest/…` bench runner and timing tests; lab-only JNI scoring entries in `llama-android` and `mnn-android`; host runner under `tools/dictionary-bench/`. Exact files recorded in the PR.

## 11. Testing
Bench self-tests: known-present control rows (shipped Mac top-20 responses for S1, Mac reference logits for Judge 1) must reproduce within tolerance before any corpus run; base-only control for the Micro adapter; alternating polish/check test on MNN.

### 11.1 Hardware UAT spec
Phase A: rented arm64 device runs only. Phase B: declared in its revision.

### 11.2 Other obligations
Corpora, exports and receipts in run folders. PC export and rented device: local PC is free; a rented device or cloud device farm is cloud spend and needs Saurabh's approval with the amount (§14 Q3).

## 12. Blast radius & rollback
Phase A adds guarded lab behaviour plus shared refactoring: the native bench exports and stage timing compile only into debug libraries built with `-PdictionaryQualification=true`; the shipped S1 later-use entry now calls a shared scoring core (same tokenization, same top-20 formula, tokenized once); Judge 1 opens its ONNX session through a `Session` class (validation first, session per call unchanged); `warmUse` is an append-only AIDL method that refuses outside qualification builds. The ordinary build keeps `DICTIONARY_QUALIFICATION` false.

## 13. Ship criteria (founder bar 2026-11-30, defined exactly)
Scoring rules for every row:
- Scored on the packaged Android arm64 scorer (A1), English, unweighted per-row counts.
- "Mac" means the same row IDs scored by the shipped Mac implementation for that judge, run fresh in A1.
- **Android cutoff (gating):** frozen on tune before the exam is read. Judge 2: the cutoff with the most catches whose tune wrong-swap rate is ≤2%; among equal catches, the higher cutoff. Judge 1: the highest cutoff whose tune recall is ≥90%. The frozen cutoff is applied once to the exam (and later once to the final holdout), where Android must ALSO stay within the cap: Judge 2 exam wrong swaps ≤2%, Judge 1 exam false learns ≤5%.
- **Mac cutoff:** the same tune rule as Android, applied to the shipped Mac implementation's tune scores, frozen before the exam is read. This one Mac cutoff is used for every row, including the safety slices.
- **Mac comparison point:** the Mac tune-frozen cutoff on the scored split. If at that cutoff Mac exceeds the cap (Judge 2 wrong swaps >2%, Judge 1 false learns >5%), the comparison point becomes the Mac cutoff with the most catches (Judge 1: highest recall) whose error rate is within the cap; among cutoffs tied on catches or recall, the one with the fewest wrong swaps or false learns, then the higher cutoff; computed from Mac scores on the scored split (it ships nothing). If that point catches fewer than its tune-frozen catches minus 10 percentage points (Judge 1: recall), the row is **unresolved** and goes to Saurabh with both numbers; it does not pass.
- **Absolute floors**, independent of either side's result: Judge 2 exam caught ≥60%; Judge 1 exam recall ≥80%. A checker that rejects everything fails.
- **Report-only column:** each side at its shipped cutoff and at its tune-frozen cutoff.
- A valid abstention counts as "not changed" (not caught, not wrong). A failed or missing row fails the run. A tie with Mac passes.

| # | Check | Pass |
|---|---|---|
| 1 | Judge 1 | exam false learns ≤5% and ≤ Mac comparison point; exam recall ≥80% and ≥ Mac comparison point recall |
| 2 | Judge 2 S1 | exam wrong swaps ≤2%; exam caught ≥60% and ≥ Mac comparison point |
| 3 | Judge 2 EG-1 Micro | same as row 2, against Mac `eg1c-micro-v1` |
| 4 | Everyday false changes and name-harm false changes, separate slices, per engine | each ≤ Mac at the Mac tune-frozen cutoff (Android at its frozen cutoff) |
| 5 | Rows 1–4 on the final holdout, opened once after the Phase B lock (A0) | same pass rules |
| 6 | Saved word on next dictation (Phase B drill) | prepared text contains the heard form, the edit is saved, the editor then gets exactly one corrected insertion, within 800 ms of prepared text, 30/30 cold-start runs per engine on the arm64 emulator and the physical pass, with learning-Off, ingredient and no-match controls |

Historical figures, orientation only: Mac S1 research 76.25% / 1.51% at 0.858; Mac Micro g3d 84.42% / 2.26% (English tune cutoff) and 89.43% / 3.28% at its shipped cutoff; Judge 1 v31 per its calibration report.

## 14. Open questions
- Q1 (Phase B): when no local model is installed, which checker to offer.
- Q2 (A4 decision point): MNN export base change or score miss.
- Q3: renting an arm64 device (or device-farm minutes) for acceptance and memory runs; amount stated before booking.

## 15. Related
- Play route plan: `issue-574-2026-11-29-dictionary-play-route.md`.
- macOS inventory: `20261129-213321-android-574-play-route-plan-review-504a/macos-learning-test-inventory.md`.
- Micro checker: runs `20261109-014723-eg1-micro-checker-1fb8`, `20261109-223321-eg1-family-app-integration-9cd4`.
- Cold-start: `20261120-143306-android-dictionary-reuse-latency-22f6`, `20261128-100344-dictionary-reuse-800ms-44e9`.

## Review round 1 dispositions
| # | Finding | Disposition |
|---|---|---|
| 1 | polish per-take, cold timing unseparated | §1.3, A2 stage receipt |
| 2 | GenieX route | §1.4, A3 |
| 3 | second llama context safety | resident-polish design dropped; Phase B decides with A2/A3 |
| 4 | MNN child + prefix | A4 uncached child scoring, alternation test |
| 5 | export gate | A4 identity, tensor pairs, base-only control, size |
| 6 | S1 scorer variants | A1 three-way scoring, `nextUp` comparison dropped |
| 7 | reference numbers | §1.7, §13 same-row Mac comparison |
| 8 | used holdouts | A0 sealed fresh holdout, §13 row 5 |
| 9 | host vs packaged | A1 acceptance on packaged arm64 scorer, pinned rows |
| 10 | memory | A5, headroom limit in Phase B |
| 11 | deadline/authorization | A6 Phase B carries it |
| 12 | local-only, privacy probes, English gate | A6 Phase B carries it |
| 13 | drill causality | §13 row 6 |

## Review round 2 dispositions
| # | Finding | Disposition |
|---|---|---|
| 1 | exclusion inventory | A0 exclusion inventory, ASR-aligned speech slice, generated slice separate |
| 2 | holdout as selection set | A0 fresh-explore set vs final holdout opened once after Phase B lock |
| 3 | two pass rules | §13 gating vs report-only columns, abstentions, ties, reference unresolved, Judge 1 exam recall |
| 4 | runnable APK | A1 build, arm64 emulator smoke, physical acceptance, hashes, `nm` check |
| 5 | three S1 measurements | A1 fresh Mac runs of shipped implementations, Android scorer-only arms, letter controls |
| 6 | timing arms | A2 markers and six labelled arms |
| 7 | GenieX tri-state | A3 |
| 8 | MNN load proof | A4 no-adapter reproduction, load proof, abort on base polish |
| 9 | memory concurrent | A5 inside A1–A4 runs |

Round 2 also asked to carry the Play plan D11 English admission rule into A6: done.

## Review round 3 dispositions
| # | Finding | Disposition |
|---|---|---|
| 1 | exam wrong-swap cap | §13 Android cap on exam/holdout, deterministic tune rule, matched-error Mac point |
| 2 | shipped package configs | A4 export and packaging pinned separately, five hashes after packaging |
| 3 | two-set boundary | §0, §2.1, A0 cross-set check |
| 4 | build and outcome receipts | A1 flags/macros, three outcomes, Mac top-20 controls, forced failure; §11 |
| 5 | cold MNN control | A2 arm 5, separate deadline and editor outcomes |

## Review round 4 dispositions
| # | Finding | Disposition |
|---|---|---|
| 1 | reject-all passes | §13 absolute floors, Judge 1 exam recall, unresolved rule |
| 2 | safety cutoff unspecified | §13 one Mac tune-frozen cutoff for all rows incl. safety |

## Review round 5 dispositions
| # | Finding | Disposition |
|---|---|---|
| 1 | Mac recall tie | §13 tie rule: fewest errors, then higher cutoff |

## Review round 7 dispositions
| # | Finding | Disposition |
|---|---|---|
| 1 | timing counts, simulated takes | §3P established: 36/36 non-warm, simulated and polish idle; B1 receipt uses real takes, ≥30 per route, misses and p95 |
| 2 | parity and shipped-cutoff figures | §3P established: 7,116/85/30 figures, 0.03 pt, Judge 1 86.36/5.23 and 86.49/5.24 |
| 3 | scorer certification | name-harm open; platform and cutoff per result; scorer rejects duplicates, unknown statuses, invalid scores |
| 4 | export vs serving | uuid normalisation named; MNN serving proof is a Phase B receipt |
| 5 | warm owner and cleanup | B1 rewritten: text-free trigger, keyed state, bounded and cancellable, immediate retire, no grace period |
| 6 | early decode revalidation | B2 rewritten: rerun matcher, exact input and span, validity checks, cancel then remaining time |
| 7 | memory budget | B3 rewritten: measured peaks per checker, no cold load on admission failure |
| 8 | privacy boundary | B7 exact boundary and probes |
| 9 | founder trade-offs | D-1..D-3 rewritten as explicit waivers with hold options and tune-cap diagnostics |
| 10 | shared code changes | code: tokenize once, bench-only timing, validation before session, cleanup in finally; §12 reworded |

## Review round 8 dispositions
| # | Finding | Disposition |
|---|---|---|
| 1 | fast fallback passes timing gate | B1: success = exact correction once within 800 ms; ≥29/30 positives per route; misses counted; stop rules |
| 2 | early request bounds | B2: own request id and deadline; fallback only after confirmed stop with budget left, else unchanged |
| 3 | scorer partial PASS, booleans | scorer rejects booleans (negative control run) and prints PARTIAL without name-harm; B8 corrected |
| 4 | executable gates for waivers | B8 and D-gates: choices recorded as exact §13 rules before the holdout; S1-first scope stated; D-2 (a) rule drafted |
| 5 | full-vocabulary loop in timing call | code: full-vocabulary loop only in the bench accuracy entry |
