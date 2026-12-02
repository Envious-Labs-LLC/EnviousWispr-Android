# Issue #574 — Self-Learning Dictionary pilot through Google Play internal testing — 2026-11-29

GitHub issue: `#574`. Tier: LARGE (model delivery, insertion path, release build configuration, CI). Status: DRAFT, revision 1 (after Codex coverage + grounded round 1, PROCEED-WITH-REVISIONS, 14 findings; audit in the run folder `20261129-213321-android-574-play-route-plan-review-504a`).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code
mixed_pr: true — Code (app, native tokenizer, model manifest) and CI/workflow (`.github/workflows/play-internal.yml`, `.github/workflows/pr-check.yml`). Each lane carries its own obligations under the lanes fact in `review-loop.md`.

**PAR rows closed:** none. Catalog row `learn-from-transcripts` / android moves from `absent` to `partial` only after a tester build is verified, with the Play build number as evidence.

**Hardware UAT:** Y. Success: Saurabh updates EnviousWispr from the Play internal track on his S26, turns on Learn from my edits in Dictionary, the files download over Wi-Fi, he dictates "Run basil on the build target" into Messages, edits Basil to Bazel, sees the Undo notice, and Dictionary shows "Bazel, heard as Basil". Ordinary dictation keeps working the whole time, including while the files download. Applying the spelling on the next dictation is NOT a ship criterion for this build (known cold-start timeout, §1); it is measured and reported.

## Preface — User Rubric

Persona: the founder as first pilot tester, then enrolled internal testers. Benefit: Android learns names and jargon from the user's own fixes, as the Mac app does. Cost: an opt-in switch, a one-time Wi-Fi download of 404,794,619 bytes (four files), plus the 484,219,808-byte local polish model if it is not installed (889,014,427 bytes together), and no change for anyone who leaves the switch off.

### Cross-persona check
Testers who never turn the switch on see no prompt, no download and no behaviour change. Production users are unaffected by this build (internal track only); §12 covers promotion.

## 0. TL;DR

Today the self-learning code runs only in a lab build: a debug-only switch turns it on, its word reader (a small Rust library) is wired only into debug builds, and its four model files are copied onto lab phones by hand. This plan ships the same code in the Play build behind the existing opt-in consent: the four files download from our model host through the existing verified delivery store, both GitHub builds compile the word reader from source and the release check asserts it is in the bundle, and one build property replaces the lab switch. Dictation keeps working during the download; applying the files causes the same brief "A model is updating" pause the polish model already causes. Speed and quality work follows in a separate plan that reuses the macOS self-learning test corpus (inventory saved in the run folder, `macos-learning-test-inventory.md`).

## 1. Problem

Saurabh wants to test self-learning on his own phone, and the only accepted delivery path to his phone is Google Play (`delivery.md` RULE: every-reviewed-change-goes-to-the-phone-through-play-at-once). Three gaps block that:
1. `DICTIONARY_QUALIFICATION` is `false` in every non-debug build (`app/build.gradle.kts:14–19,44–45,58–62` on `qualify/577-dictionary-notes`), so all 15 read sites return early in a Play bundle.
2. `buildDictionaryTokenizer` runs only when `-PdictionaryQualification=true` and only before `preDebugBuild`; its output is wired into the debug source set only. The script already supports Linux (`scripts/build-dictionary-tokenizer.sh:14–37`), but neither workflow installs Rust.
3. `QualificationDictionaryAsset` (`DictionaryConsent.kt:118–122`) hard-codes four files in `filesDir/dictionary-qualification` with no source URL.

Known gap carried into the pilot: the later-use check returns no decision inside 800 ms on a cold start (S26+ physical, emulator; #574 comments 2026-11-28), so a saved spelling is often not applied on the next dictation. The prepared text lands unchanged.

## 2. Goals & non-goals

### 2.1 Goals
- A Play internal-testing bundle in which an opted-in tester downloads the dictionary files and learns from edits, with Undo and removal, as the Nov 28 candidate behaves in the lab.
- The four files are delivered by `ModelDeliveryWorker`/`ModelDeliveryStore` under a pinned descriptor `ModelManifest.dictionaryLearning` (proposed), with the same size, SHA-256 and source checks as speech and polish.
- Dictionary files install through the same path as S1, so dictation behaves during install and removal exactly as it does for S1 today, and no file is changed while the judge has it open.
- The tokenizer library is built from source in both workflows and the release check fails if it is absent.
- One build property drives both `BuildConfig` and the manifest placeholder, so a signed fix-forward can turn the pilot off while keeping learned rows and consent.
- Latest `main` (#581 Samsung Notes, #582 release checks) merged under the candidate, keeping main's insertion behaviour.

### 2.2 Non-goals
- Making later use meet 800 ms (follow-up plan, §15).
- Public production release.
- WhatsApp/ChatGPT cross-app qualification and the 27-app sweep.
- Changing thresholds, prompts or models.
- Introducing R8/minify (release builds do not shrink today).

## 2.5 Grounding brief

### 1. Trace producer → owner → consumer
- Opt-in: `DictionaryScreen` switch → `DictionaryViewModel` confirmation (`DictionaryViewModel.kt:97`) → `DictionaryConsent.setRequested` → `AppPreferences.setDictionaryConsent` → `verify` (pinned S1 via `ModelStorage.isReady`, `DictionaryUseJudge.baseFile`, the four lab assets) → `State.READY`.
- Learning: only observed, verified commits arm the watch (`AccessibilityInsertionRunner.kt:174,241–245`) → `PasteAccessibilityService.armDictionaryWatch` → `DictionaryEditWatch` reads before/after text (`DictionaryEditWatch.kt:94–113`) → bounded candidate over same-app Binder → `DictionaryEngineService` in `:dictionary` → `DictionaryTokenizer` + `DictionaryEditJudge` (ONNX) → learned pair stored apart from manual words (`CustomTermRepository.kt:22–29,44–53`) → `DictionaryUndoNotice`.
- Later use: runs after ordinary polish and before publication, 800 ms deadline, prepared-text fallback (`DictationSessionCoordinator.kt:1079–1122,1183–1198`) → `DictionaryUseJudge` (S1 base + `s1c-d5-f16.gguf` + optional `dictionary-prefix.bin`; a rejected prefix falls back to full decoding, `s1_jni.cpp:614–627`).
- Delivery: `ModelManifest` descriptors → `ModelDeliveryWorker` unique work (store lock spans transfer, full SHA-256) → `ModelDeliveryStore` admission inside `ModelSwap.exclusive`, which revokes all engine bindings and can wait up to 5 s (`ModelSwap.kt:31–68`, `ModelSwapGate.kt:29–49`); new takes are refused while closed (`DictationSessionCoordinator.kt:383–391`).

### 2. Existing authority
- Downloads and verification: `ModelDeliveryWorker`, `ModelDeliveryStore`, `validateModelSource` (`ModelDelivery.kt:565–581`): our host path `/<prefix>/<revision>/<file>`, revision a full 40-hex hash except the existing `eg1` exception.
- UI state for downloads: `ModelWorkViewModel.workUiState` (`ModelWorkViewModel.kt:64–90,108–128`) and `ModelCards`.
- Network policy: `ModelDownloadPolicy` (Wi-Fi default, global mobile-data setting overrides).
- Model host: shared R2 bucket behind `models.enviouslabs.co` and `models.enviouswispr.com` (`~/.claude/knowledge/infra/cloudflare.md`); on 2026-11-29 `https://models.enviouslabs.co/s1/checker/s1c-d5/s1c-d5-f16.gguf` returned HTTP 200, 80,767,264 bytes, from this Mac.
- Notices: `scripts/generate-notices.py` reads Maven licences plus an explicit `BUNDLED` list (no Cargo discovery); the in-app model notice asset is checked by `ThirdPartyNoticesTest`.
- Release: `play-internal.yml` build job → `scripts/release/build.sh`; publish job → `scripts/release/publish.py` (`require_bundle` checks non-debuggable, package, version, AArch64 and 16 KB alignment, but not specific libraries).

### 3. Prior attempts and live direction
- plan-2026-11-20-self-learning-dictionary.md: opt-in, English-context pilot, one build-level availability setting; "An explicitly approved internal candidate enables the setting." Approval receipt: Saurabh in this Claude session on 2026-11-29 chose "Build the Play route" for Play internal testing; quoted in the #574 Gate 2 comment.
- macOS delivers the same adapter and tokenizer (hashes match Android) from `models.enviouswispr.com/s1/checker/s1c-d5/` and `models.enviouswispr.com/edit-judge/dbc928ac-668f45b8/`; macOS's classifier is Core ML, Android's is a recovered ONNX export, and the prefix is Android-only. Neither Mac path fits the Android validator.

### 4. Lifecycle, trust and process boundaries
- Dictionary admission must not use the global gate (finding 1). Dictionary readers are only the `:dictionary` service and `DictionaryConsent.verify`.
- `DictionaryConsent.sharedModelChanged` fires from a store callback BEFORE mutation; readiness must be re-verified after the mutation settles, for both S1 and dictionary files, including repair, removal and rollback.
- S1 is shared with onboarding and AI Polish and keeps its existing owner.
- Persisted WorkManager jobs and notification Resume can run after an app upgrade or after consent was withdrawn.

### 5. High-risk premises, each proven in the chunk that depends on it
- P1: Rust 1.91.1 (`native/dictionary-tokenizer/rust-toolchain.toml`) with target `aarch64-linux-android` builds on `ubuntu-24.04` with the pinned NDK, and the Linux-built library gives the same token IDs as the Mac-built one on the existing fixtures. Not verified.
- P2: (corrected) release builds do not run R8 (`isMinifyEnabled`/`proguardFiles` absent from Gradle on both refs). JNI exports and both Binder directions must still be proven in a release APK. Not verified.
- P3: a 281,519,483-byte ONNX file downloads with a `206` range resume and admits on the emulator; a fresh dictionary transfer needs 539,012,347 bytes free under the worker's headroom rule. Not verified.

## 3. Design

**Chunk 1 — Rebase the candidate.** Branch `feat/574-dictionary-play-route` from `qualify/577-dictionary-notes`, merge `origin/main`. Conflicts (reproduced twice): `ModelBootstrapApplication.kt` (2 hunks), `InsertionAttempt.kt`, `PasteAccessibilityService.kt`, `InsertionAttemptTest.kt`; clean overlaps to inspect in `AccessibilityInsertionRunner.kt` and `EditorTargetTracker.kt`. Rule: keep `origin/main`'s code, including the healthy-startup fast path (`origin/main:ModelBootstrapApplication.kt:189–207`) and the Samsung Notes append-after-paragraph-break verification (`origin/main:InsertionAttempt.kt:407–419`); re-apply only the dictionary observation hooks. Gate: all unit tests pass; back-to-back dictation into Samsung Notes on the emulator matches main.

**Chunk 2 — Rights, then hosting.**
- Record the origin and redistribution terms of each file in the plan appendix and the in-app model notice: `edit-judge-recovered-fp16-storage.onnx` (Envious Labs weights, base mmBERT-small, Apache-2.0, per the macOS edit-judge manifest licence field; ONNX recovered by us, run `20261120-075709-android-edit-classifier-recovery-7737`), `tokenizer.json` (mmBERT-small tokenizer, Apache-2.0, byte-identical to macOS), `s1c-d5-f16.gguf` (Envious Labs LoRA on S1 mini, Apache-2.0, byte-identical to macOS), `dictionary-prefix.bin` (generated by us from S1 + adapter + prompt, run `20261120-143306-android-dictionary-reuse-latency-22f6`).
- Upload to `models.enviouslabs.co/dictionary/<revision>/<file>`, `<revision>` = SHA-1 (40 lowercase hex) of the four `filename sha256` lines sorted, recorded in `ModelManifestTest`. Mint-use-revoke bucket token per `cloudflare.md`; write only the new `dictionary/` prefix.
- Verify each final URL with a full GET (size + SHA-256) and a ranged GET returning `206`.

**Chunk 3 — Descriptor and delivery (install, consent and file safety per §3a D1–D4).**
- Add `ModelManifest.dictionaryLearning` (four files, no Hugging Face fallback). Delete `QualificationDictionaryAsset` and the `dictionary-qualification` folder in the same change (`GR-MIGRATION-COMPLETE`); `DictionaryConsent.verify`, `DictionaryEngineService` and `DictionaryUseJudge` read through `ModelStorage` for the new descriptor. The prefix is bound to the adapter, prompt and pinned llama.cpp runtime by living in the same descriptor revision.
- S1 when missing: the Dictionary prompt states the polish model is also needed and its size; confirming queues S1 through its existing owner. If the user had removed or paused S1, nothing is queued without that confirmation.
- `ModelManifest.all` dispositions (11 production sites, 10 test sites, list in finding 2 of the round-1 audit): worker lookup includes the descriptor but enforces eligibility; network reapply, notification actions, startup recovery, automatic updates and update prompts handle it by purpose (update prompt must not call it a polish model); Storage measurement and rows include it; telemetry ID enums add a closed `dictionary` value; it stays out of `ONBOARDING`, `LOCAL_POLISH`, `SpeechModelUpgrade` and `LegacyModelSweep`. Tests updated: `ModelManifestTest`, `ThirdPartyNoticesTest`, `LegacyModelSweepTest`, `ModelDeliveryNotificationTest`, `ModelUpdatePromptCopyTest`.

**Chunk 4 — Word reader in both CI builds.** In both build jobs, before Gradle: `dtolnay/rust-toolchain` pinned to 1.91.1 with target `aarch64-linux-android`, `Swatinem/rust-cache` keyed on `Cargo.lock`, Rust version, NDK version and target. Gradle: `buildDictionaryTokenizer` becomes unconditional, its output registered as a task-backed generated JNI source for every variant (so a release bundle cannot be built without it). Keep `--locked` and the existing script. Release check: `publish.py` (and a CI step in the build job) asserts the exact entry `base/lib/arm64-v8a/libwispr_dictionary_tokenizer.so` and its JNI export names; `bundletool` reports compressed download size in the job summary. Notices: generate Cargo licences from the locked graph (`cargo about` or `cargo license` pinned) into the notices generator's `BUNDLED` input, including transitive crates and licence texts.

**Chunk 5 — One build property.** Gradle property `dictionaryLearning` (proposed), default `true` for this pilot, drives `BuildConfig.DICTIONARY_LEARNING_AVAILABLE` (proposed) and the `dictionaryEngineEnabled` placeholder from the same value. The 15 read sites (`DictionaryConsent.kt:47,57,100`, `DictionaryEngineService.kt:38,63,105`, `PasteAccessibilityService.kt:237,301,304,312`, `DictationSessionService.kt:268`, `DictionaryScreen.kt:592`, `DictionaryVocabularyRevision.kt:20`, `DictionaryViewModel.kt:57`, `DebugInsertReceiver.kt:27`) move to the new name, except `DebugInsertReceiver` which stays behind the lab-only `dictionaryQualification` property with the `dictionaryQualificationTest` source set. Verify the merged manifest: service non-exported, in `:dictionary`, present only when enabled. Test: a disabled build stops observation, reuse and queued delivery while keeping rows and consent.

**Chunk 6 — Disclosure, privacy, scope.**
- Update the Accessibility disclosure (`AccessibilityGuideActivity.kt:155–166`) to say the app reads the field after a dictation to learn corrections when the user turns that on; bump the Dictionary consent `NOTICE_VERSION` so existing lab opt-ins re-confirm. Check `docs/play-listing/console-declarations.md` against Play's AccessibilityService policy and update the Console declaration text if the use changed (Saurabh confirms any Console declaration change; it is an account setting).
- Privacy proof with synthetic text: field context and learned pairs never appear in cloud-polish requests, app logs, Sentry events or PostHog; add `dictionary` to the allowed Sentry process tags (`SentrySchema.kt:123–128`) so native crashes there are scrubbed like other processes. Engine-unavailable reporting, if added, uses a closed reason enum through `PayloadSanitizer`.
- English-context scope carried forward: learning and reuse run only when the existing text language detector says English; otherwise they abstain.
- Release notes: amend the existing `0.3.0` entry in `ReleaseNotes.kt` within the 500-character Play limit (no new entry, no `versionName` bump).

**Chunk 7 — Validate and deliver.** §11 checks, Codex code review to an explicit all-clear with a confirming rerun, push branch, open PR, merge the reviewed commit into `internal-testing` (no force), confirm the publishing job's Play readback, tell Saurabh the build number. Merge to `main` only after his phone pass.

## 3a. Settled decisions after review rounds 2-5 and an independent design review (these replace chunk 3 delivery text and the matching chunk 4-6 text where they differ)

Review rounds 2-5 kept finding concurrency defects in a dictionary-only admission path (scoped lock, command lock, per-generation staging, transport cancellation, replay). A fresh reviewer given only the requirements ranked three options and recommended reusing the S1 installer (run folder `design-review.txt`). That design replaces the dictionary-only path.

D1 Shared installer (replaces chunk 3's dictionary-scoped admission). `ModelManifest.dictionaryLearning` is installed exactly like S1: same `ModelDeliveryWorker` unique work, network policy, resumable staging, size and SHA-256 checks, and `ModelSwap.exclusive` final swap. During the swap a new recording is refused with the existing "A model is updating" message and an active take finishes first, as for S1 today (`ModelSwap.kt:31–68`, `DictationSessionCoordinator.kt:381–391`). The `:dictionary` judge is one more binding `ModelSwap` already revokes. If exact S1 weights are missing, Dictionary offers the existing S1 download without selecting S1 for polish. Learning is enabled only after both verify. Progress and Retry show in Dictionary via `workUiState`; an interrupted enqueue surfaces as Retry (no startup replay in the pilot).

D2 Consent token owned by Dictionary. `DictionaryConsent`'s request counter becomes a persisted token stored with consent in `AppPreferences`; each dictionary download carries the token in its WorkManager input. Off: closes learning at once, cancels observation and pending judge calls, invalidates in-flight results before they can save a word or change inserted text, persists Off, then cancels the transfer (which stops at its next cancellation check). The worker checks the token at entry, during transfer at its existing stop checks, and inside the existing admission callback; a mismatch abandons without admitting. Only the Dictionary switch writes consent; admitted files never turn learning on by themselves. Off keeps verified files; a separate Remove deletes them through the shared installer.

D3 Open-file protection. One cross-process file lock (proposed `DictionaryModelLock`, the `ProcessLogLock` pattern): the judge holds it shared from before opening any file (dictionary files and S1) through native cleanup; every writer of dictionary or S1 files, including startup recovery, takes it exclusive and defers on contention. Startup recovery promotes dictionary staging only when persisted consent and the stored token match; otherwise it discards the staging. Automatic updates and generic update prompts skip `dictionary-learning` in this pilot; telemetry uses the descriptor id.

D4 `ModelManifest.all` dispositions: as chunk 3, with startup recovery included under D3 and the update prompt not calling it a polish model. `ModelSwapGateTest` gains the dictionary route under the same global path.

D5 Prefix compatibility. The descriptor records, and `DictionaryUseJudge` checks before using the prefix: the exact S1 base SHA-256, a hash of the fixed prompt and token contract, and the llama.cpp submodule pin (`ca3d5a3e` today). On mismatch the prefix is skipped and the full-decode fallback runs.

D6 Runnable release and parity checks. Lab suite runs with `-PdictionaryQualification=true -PdictionaryLearning=true`; a disabled-build check runs with `-PdictionaryLearning=false`. Fixtures: `fixtures.json` and seven packet binaries from run `20261120-085329-android-dictionary-runtime-build-3681` (its `mac-reference/*.bin` staged as `reference/*.bin`), Mac logits JSON from `20261120-075709-android-edit-classifier-recovery-7737`, PCM from `20261120-143306-android-dictionary-reuse-latency-22f6`; SHA-256 recorded before staging and checked after (`adb push` + `run-as` on the debug lab build). The 16 KB check installs release-derived splits from `bundletool build-apks` signed with a local test key on a 16 KB-page emulator and drives the normal UI. Pinned bundletool is installed in the build job for the size report.

D7 Reproducible builds. Gradle default `dictionaryLearning=false`; `play-internal.yml` passes `-PdictionaryLearning=true` explicitly for this candidate and the build receipt records the value. Disabled means the `:dictionary` service stays declared with `android:enabled="false"`. The lab door is a separate debug-only field `DICTIONARY_LAB` (proposed) from `dictionaryQualification`, used by `DebugInsertReceiver` and the lab source set.

D8 Privacy and Play review. Four synthetic markers: field context, stored learned pair, manual vocabulary, published text. Field context and the stored pair never appear in cloud-polish requests, Sentry events or PostHog. Manual vocabulary in cloud polish (`PolishService.kt:522–532`) and published text in the app-private Detailed log (`LocalLog.kt:97–108`) are existing permitted behaviour, confirmed unchanged. Before the tester push, compare the Accessibility declaration, demo video and track review needs in `docs/play-listing/console-declarations.md` against the learning read; a needed Console change is prepared and approved by Saurabh first.

D9 Approval and physical evidence. The #574 comment of 2026-11-29 records scope approval; Gate 2 sign-off is separate. One physical run with normal speech retention on a disposable or rented device exercises an edit decision and a later-use attempt, records memory, and confirms the next dictation lands exactly once. Later-use latency and replacement success are report-only.

D10 Licences, before upload. `tokenizer.json` and the edit judge base: `jhu-clsp/mmBERT-small` at `abc32620dd4f6ab06f5fbe905dc25f310618e09f` (cited in `judge1-v3/HANDOFF-0925.md` and `dbc928ac/parity-receipt.json`), licence MIT per the Hugging Face API for that revision (read 2026-11-29). `edit-judge-recovered-fp16-storage.onnx`, `s1c-d5-f16.gguf` and `dictionary-prefix.bin` are Envious Labs derivatives redistributed only inside EnviousWispr, with attribution (mmBERT-small MIT; S1 mini Apache-2.0 with its naming term as in the existing S1 notice). Saurabh approves these terms at Gate 2. The macOS manifest's Apache-2.0 label is saurabhav88/EnviousWispr#5116.

D11 English only, inside deadlines. Learning and reuse require a confident `Known("en")`. The edit path detects off the main thread on the bounded edit context; later use reuses the resolved language already on `PolishOutcome.languageCode`, carried through `PreparedText` and the `PolishFallback` result. Fresh detection is charged to the existing 2 s and 800 ms deadlines; unknown, failure or timeout abstains. Both routes tested with English and unknown input.

## 3a-2. Decisions after the fresh review (round 6; these replace D2 and D3 where they differ)

E1 Files are not permission (source fix for round-6 findings 1, 2 and 5). Consent and file presence are independent. Installed dictionary files never enable learning; only the Dictionary switch does, and learning runs only when saved consent is on, build availability is on, and both descriptors verify. Therefore a download that completes after Off is harmless: learning stays off and Dictionary shows the files as kept, with Remove. This removes the need to bind a consent token to queued work, to make Off atomic with the rename, and to tag staging with a token. What remains: before any dictionary enqueue (switch, notification Resume, Retry, network reapply) the caller checks build availability and saved consent; Off cancels dictionary work by name, best effort; Remove is shown complete only after the worker confirms deletion. Stale or untagged staging is handled by the store's existing revision checks.

E2 Late judge results (round-6 finding 3). Each judge dispatch captures the consent token (`DictionaryConsent`'s request counter, persisted with consent). Off bumps the token, cancels pending judge calls, and stops observation. The learned-pair save checks the captured token inside its Room transaction and discards on mismatch; later-use publication checks it at the existing vocabulary-revision check and sends the original prepared text on mismatch. Test: Off then On while an edit callback, a claimed save, and a later-use call are pending.

E3 One lock order for every S1 and dictionary file mutation (round-6 finding 4). Order: `ModelSwap` gate → per-model store monitor → `DictionaryModelLock` exclusive. Download, adoption (including the early `.old` restore), repair, removal (reordered to match) and rollback all follow it. Startup recovery keeps `origin/main`'s healthy fast path; when recovery must mutate S1 or dictionary files it takes the file lock with a non-blocking try and, if held (a judge from the previous main process), leaves files untouched and defers to the next start or the next worker run. The judge holds the shared lock from before its first file open through native cleanup. Test: recovery while a previous-process judge holds the lock.

E4 Readiness transitions (round-6 finding 6). Immediate invalidation before any S1 or dictionary mutation (extend the existing store notification to `dictionary-learning`), re-verify both after the mutation settles (install, repair, removal, rollback, recovery). An active S1 job is reused; a paused or removed S1 is restarted only after the user confirms. A mismatched S1 base makes learning abstain; an incompatible prefix alone falls back to full decoding. The worker's existing free-space check applies to the 539,012,347-byte fresh dictionary requirement and is tested.

E5 CI and parity runnable (round-6 finding 7). Actions pinned by commit SHA (`dtolnay/rust-toolchain`, `Swatinem/rust-cache` with `workspaces: native/dictionary-tokenizer -> ../../app/build/dictionary-cargo-target`). Lab APK command: `./gradlew :app:assembleDebug :app:assembleDebugAndroidTest -PdictionaryQualification=true -PdictionaryLearning=true`. Packet and logit parity run on a device or emulator with the CI-built library; the 800 ms reuse assertion in `DictionaryEditJudgeDeviceTest` becomes a reported measurement, not a pass condition, for this pilot.

E6 Release gate and enablement (round-6 finding 8). One validator (in `publish.py`, also called by the build job before artifact upload) requires the exact entry `base/lib/arm64-v8a/libwispr_dictionary_tokenizer.so`, all three JNI exports defined in `native/dictionary-tokenizer/src/lib.rs`, and the packaged `:dictionary` service enabled state matching the build receipt's `dictionaryLearning` value. `build.sh` takes the value from the workflow and records it. Return to `false`: a later commit changes the one workflow line, and the receipt shows the value for every build. On the 16 KB emulator, the enabled release splits must produce a real edit decision and a saved pair.

E7 Pilot scope and privacy test (round-6 finding 9). Supported scope for this internal pilot, approved at Gate 2: English, any editor where the existing verified-insertion and protected-field checks pass, no editor allowlist; Google Messages and Samsung Notes are the qualified editors; other editors are best effort and reported. §11's privacy test uses D8's four markers: manual vocabulary in cloud requests and published text in the app-private Detailed log are allowed; raw field context and stored learned pairs must be absent from all outgoing payloads. The 15 flag reads in §1 are gates on feature paths; the §2.5 sentence about the global gate is superseded by D1.

## 3a-3. Decisions after round 7 (these replace E1-E3 where they differ)

F1 Queued work. Download work rechecks saved consent and build availability when it starts (worker entry) and again just before it asks for the swap; if either is off it ends as finished, without retry and without entering the swap, so Off never causes an unneeded engine stop. Once a swap is underway the narrow race is accepted: files may land, learning stays off (E1). Off cancels only the dictionary download work it observed (by WorkManager id captured at enqueue), never by the shared unique name, so a delayed Off cannot cancel a newer request.

F2 Remove wins. Remove persists a pending-remove flag before it enqueues; a download enqueue checks the flag and does not replace pending Remove work; the flag clears only after the worker confirms deletion. Dictionary shows Remove complete only then.

F3 Ordering Off against the save. The learned-pair save and `DictionaryConsent` Off share one in-process mutex (proposed `DictionaryWriteMutex`): the save takes it, checks the captured token, performs the insert and commits, then releases; Off takes it to bump the token. So Off either lands before the check (save discarded) or after commit (the saved pair is the user's last action before Off and stays visible with Remove). Test: Off then On between the last check and the commit.

F4 Lock order kept out of transfer and hashing (replaces E3's order). Transfer and verification run under the store monitor only, never under the `ModelSwap` gate or `DictionaryModelLock`. The short mutation step (rename into place, `.old` restore, delete for repair or removal, rollback) runs: `ModelSwap` gate → `DictionaryModelLock` exclusive → mutation, entered only after transfer and hashing are done; Remove follows the same short order. Startup recovery runs under the already-closed startup gate and takes the file lock with a non-blocking try (defer if held). Test: a deliberately stalled dictionary transfer still allows a new take.

F5 Off acceptance test (replaces "Off across a finishing install keeps learning off and shows retained files, then Remove deletes them (§3a-3 F5)" in §11 and the matching rows in §§5 and 7). Force a verified install to finish across Off, restart, assert learning stays off and Dictionary shows the retained files accurately; then tap Remove and assert the files are gone. The report-only timing rule applies to both bound reuse cases in `DictionaryEditJudgeDeviceTest`, including retained speech.

## 3a-4. Decisions after round 8 (these replace F2 and F4 where they differ)

G1 Remove wins, without a flag (replaces F2). All dictionary WorkManager submissions (download enqueue from any caller, and Remove) go through one in-process mutex in the existing delivery owner `ModelDeliveryWorker`'s enqueue helpers. Inside it, a download submission reads the unique work's current `WorkInfo`; if a Remove is enqueued or running it does not submit. Remove first cancels the captured download id, then submits with `REPLACE`. Because the check and the submission are inside the same mutex, a delayed download cannot slip in after Remove. No persisted pending-remove flag exists, so nothing can be stranded: if the process dies before WorkManager accepts Remove, nothing was requested, the files are still shown, and the user taps Remove again; once accepted, WorkManager persists it. Test the interleaving (download check, Remove, download submit) and process death before and after the Remove enqueue. A rejected download ends through the worker's terminal path, never by returning `false` from the admission callback.

G2 One order on every path (replaces F4). Store monitor → `ModelSwap` gate → `DictionaryModelLock` exclusive → mutation. Transfer and hashing run under the store monitor with the gate open. Remove takes the store monitor before the swap, after cancelling any captured download, so it never closes the dictation gate while waiting for a transfer. Startup recovery: already-closed startup gate plus a non-blocking file-lock try. Test: stalled transfer, request Remove, then start a take; the take is admitted.

G3 Off closes learning first (extends F3). Off publishes `STOPPING`, cancels observation and pending judge calls, then waits for `DictionaryWriteMutex` to bump the token.

## 3a-5. Decisions after round 9

H1 Remove is a tagged kind. Remove work carries an explicit work-kind tag (proposed `kind:remove`; transfer work `kind:transfer`). Network reapply rebuilds only `kind:transfer` work. Dictionary notification Pause and Cancel target the captured transfer work id, never the shared unique name. Test Pause, Cancel and a network change against a queued Remove: Remove still runs.

H2 Off intent is visible to verification at once. Off bumps an in-memory intent counter (separate from the persisted save token) in the same step that publishes `STOPPING`, before waiting on `DictionaryWriteMutex`; `verify` checks that counter before publishing `READY` and drops its result on mismatch. The persisted token is still bumped under the mutex, ordered against Room commit. Test: verification completes while Off waits on a held save; state ends `OFF`.

H3 Pause and Cancel own only their transfer. Under G1's mutex, a Pause or Cancel from a notification first confirms its captured transfer id is still the active dictionary transfer; if not, it does nothing (no WorkManager call, no control-state write). Test: a delayed action from an old notification after a new download starts leaves the new download running.

H4 The Off test asserts the window, not just the end. Hold `DictionaryWriteMutex`, let verification finish with each outcome (ready and models-missing), assert state is still `STOPPING` and learning is disallowed, then release and assert `OFF`.

## 3a-6. Two checkers (2026-12-01, quality plan revision 9 §B6-R9; these replace the single four-file descriptor)

I1 Three descriptors on the same shared installer (D1 unchanged in every other respect):
- `dictionaryLearning`: `edit-judge-recovered-fp16-storage.onnx`, `tokenizer.json` (both routes; 315,882,671 bytes).
- `dictionaryCheckS1`: `s1c-d5-f16.gguf`, `dictionary-prefix.bin` (S1 route; 88,911,948 bytes). D5 prefix binding lives here.
- `dictionaryCheckMicro`: `lora.mnn` (Micro route; 45,591,320 bytes, sha256 `ce912a44…fc4fcb`), bound to the EG-1 Micro
  revision it was exported against (all five base hashes recorded in the descriptor test).
Each has its own `models.enviouslabs.co/<prefix>/<revision>/<file>` path with `<revision>` = SHA-1 of its sorted
`filename sha256` lines, uploaded with the same mint-use-revoke token flow and full plus ranged GET checks.
I2 Route-driven enqueue: the Dictionary switch enqueues `dictionaryLearning` plus the saved local model's checker descriptor
(and offers that model's base if missing, without selecting it for polish). Changing the saved local model while consent is on
enqueues the other checker only after the user confirms its download size on the Dictionary screen; until it verifies, learning
for the new route reports models-missing and later use abstains (learning from edits keeps working, it needs only `dictionaryLearning`).
I3 Locks and swaps (round 4): `DictionaryModelLock` covers all three descriptors' files, the S1 base, the EG-1 Micro base and
the dictionary-owned EG-1 Micro engine cache (quality plan B6-R9; the polish engine cache is not shared). `:dictionary` holds it
shared from before its first open of any of them through native cleanup, and exclusive while it builds and publishes its cache.
Every other writer (delivery adoption, repair, removal, rollback, engine-cache removal on model removal) runs store monitor →
`ModelSwap` gate (which revokes `:dictionary`) → lock exclusive → mutation (G2 order), deferring on contention. Remove, Off,
Pause and Cancel (G1, H1-H3) apply per descriptor; Remove of `dictionaryCheckMicro` also removes the dictionary engine cache.
I4 Storage and update dispositions as D4 for all three ids; telemetry adds closed values `dictionary`, `dictionary_check_s1`,
`dictionary_check_micro`.

## 3b. Ownership justification
No new downloader or coordinator. Delivery stays on `ModelDeliveryWorker`, `ModelDeliveryStore` and `ModelSwap`, the same path S1 uses; consent stays on `DictionaryConsent`. The rejected alternative, a dictionary-only admission path, removed a brief swap pause the pilot permits at the cost of five new concurrency mechanisms (review rounds 2-5).

## 3c. Single authority
§3c-answer: consolidated to ModelManifest.dictionaryLearning on the existing ModelDeliveryWorker and ModelSwap path; deletes QualificationDictionaryAsset and the dictionary-qualification folder, and replaces the 15 DICTIONARY_QUALIFICATION reads with one build property.

## 4. Contract deltas
- `ModelManifest.dictionaryLearning` (proposed) and a closed `dictionary` model telemetry ID.
- `BuildConfig.DICTIONARY_QUALIFICATION` replaced by `BuildConfig.DICTIONARY_LEARNING_AVAILABLE` (proposed) for product code; lab door unchanged.
- Release bundle gains `libwispr_dictionary_tokenizer.so` and the `:dictionary` service.
- Room schema 12 ships in a release build for the first time; signed upgrade from schema 11 is tested.
- Dictionary consent notice version increments.

## 5. State and lifecycle audit
Consent OFF → PREPARING (download queued, progress) → READY | MODELS_MISSING (with Retry); STOPPING on Off (cancels work). File removal or S1 removal → MODELS_MISSING after re-verify. Process death mid-download resumes via WorkManager only with consent; mid-admission, dictionary-only reconcile after the startup fast path.

## 6. Downstream consumer matrix
The 11 production and 10 test `ModelManifest.all` sites with dispositions in chunk 3; Dictionary screen; AI Polish S1 removal; Storage page; notices screen and asset; telemetry schemas; both workflows; `publish.py`.

## 7. Failure-mode × caller table
| Failure | Caller | Result |
|---|---|---|
| Download fails / no Wi-Fi | Dictionary switch | MODELS_MISSING with Retry; dictation unchanged |
| Hash mismatch | ModelDeliveryStore | quarantined, never loaded |
| Consent withdrawn while queued | Worker | job ends at its next consent check; if a swap already started, files land and learning stays off |
| Dictionary admission while dictating | ModelSwap | active take finishes; a new take during the swap gets the existing "A model is updating" message, as for S1 |
| Tokenizer library missing in bundle | CI release check | build fails, no publish |
| JNI load fails on device | DictionaryEngineService | no decision; dictation unchanged |
| Later-use timeout (known) | DictationSessionService | prepared text lands |
| Edit judge timeout (2 s) | DictionaryEditWatch | nothing learned |
| Rust build fails | build job | no bundle, no publish |

## 8. Caller-visible signals
Dictionary switch state, download progress, Waiting for Wi-Fi, Retry, Remove; Undo notice; learned list "heard as". No new notifications beyond existing download notifications.

## 9. Fallback source of truth
The last successful dictation text always lands; the learned-row store is the only learned-state truth.

## 10. File-by-file changes
`app/build.gradle.kts`; `.github/workflows/play-internal.yml`; `.github/workflows/pr-check.yml`; `scripts/release/publish.py`; `scripts/generate-notices.py` inputs; `scripts/build-dictionary-tokenizer.sh` (unchanged unless CI needs it); `ModelManifest.kt`; `ModelDelivery.kt`/`ModelDeliveryWorker.kt` (eligibility, dictionary lock); `ModelBootstrapApplication.kt`; `ModelUpdates.kt`; `ModelUpdatePrompt.kt`; `ModelDeliveryNotification.kt`; `StoragePage.kt`; `PostHogSchema.kt`; `SentrySchema.kt`; `EngineBindings.kt`; `DictionaryConsent.kt`; `DictionaryEngineService.kt`; `DictionaryUseJudge.kt`; `DictionaryScreen.kt`; `DictionaryViewModel.kt`; the 15 flag read sites; `AccessibilityGuideActivity.kt`; `dictionary_learning.xml`; `ReleaseNotes.kt`; `FirebaseModelFixture.kt`; `DictionaryEditJudgeDeviceTest.kt`; model notice asset; listed tests; the six merge files.

## 11. Testing
- Unit: `ModelManifestTest` pins the descriptor (sizes, hashes, URL shape, revision); consent-gated enqueue/resume/admission; Off cancels; Remove beats admission; disabled build preserves rows; update prompt copy; notices inventory. Full suite count via `scripts/measure-tests.sh`.
- Lab suite migrated: `FirebaseModelFixture` stages the four manifest files through its verified staging; reference data stays outside the model folder; the `dictionaryQualificationTest` source set compiles and its packet/logit comparisons run against the CI-built library.
- Release artifact: CI asserts the library entry and exports; a release split APK from `bundletool` installed on a 16 KB-page emulator runs the Binder path (judge decision via `DictionaryEngineService`, not direct JNI).
- Emulator UAT (Play AVD): opt in → download from `models.enviouslabs.co` with a forced interruption and resume → admit → back-to-back dictation during the download → learn Basil→Bazel in Messages → Undo → Off persists across restart → S1 removal shows models-needed → Off across a finishing install keeps learning off and shows retained files, then Remove deletes them (§3a-3 F5). Signed upgrade from the current internal build (schema 11) keeps history and words.
- Privacy: synthetic marker text in the field and a learned pair; grep app log, Sentry debug envelope and PostHog debug output for the markers (must be absent); cloud polish request bodies contain only the dictated text.

### 11.1 Hardware UAT spec
On the founder's S26 through the Play internal build: the Preface scenario. Reported, not gating: whether the next dictation applies Bazel, and the decision time.

### 11.2 Other obligations
The workflow change runs green on the PR before the `internal-testing` push.

## 12. Blast radius & rollback
- Internal testers: only those who opt in download files or get learning. Everyone gets the tokenizer library, the `:dictionary` service declaration, schema 12, and the updated Accessibility disclosure.
- Ordinary dictation: same brief swap pause as an S1 install today; consent-gated jobs; open-file lock.
- **Production risk:** Play Console promotes internal bundles to production. Any bundle built with `dictionaryLearning=true` would bring opt-in self-learning to the public if promoted. Before the next production promotion, Saurabh decides whether the pilot ships; if not, a fix-forward with the property `false` is built, and the eligible bundle is identified by signed hash and version. Stated in the PR body and release receipt.
- Rollback: a build with the property `false`; rows and consent kept.

## 13. Ship criteria for this change
Unit tests green; both workflows green with the Rust step and the library assertion; files verified on the host (full and ranged GET); emulator UAT and privacy checks pass; Codex all-clear with confirming rerun; Play readback names the build; Saurabh's phone pass on learning and Undo.

## 14. Open questions
- Cloud spend: 404,794,619 bytes of new objects in the existing R2 bucket. R2 storage is about $0.015 per GB-month, so under $0.01 per month; R2 egress is free. Needs Saurabh's approval at Gate 2 (`GR-NO-CLOUD-SPEND`).
- Play Accessibility declaration: if Play's policy needs an updated declaration for the learning read, Saurabh approves the Console change.

## 15. Related
#574; plan-2026-11-20-self-learning-dictionary.md; #581; #572. Follow-up plan (to be written after this ships): later-use speed and quality, porting the macOS checker exam and scorer, the edit-judge fresh bench, the everyday-word safety test, the paired timing method, and the learning-memory/claim/candidate-filter unit specs (inventory: `macos-learning-test-inventory.md` in the run folder).