# Fix: Recovery 2-Slot Reclamation, Attempt Reservation, Delete-All Unbrick, and Bounded Prefix Allocation — 2026-12-26

No GitHub issue (verified audit findings P1-2 and P2-2 from `/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/12/20261226-123823-android-5h-swarm-sprint-ac86/audit/speech-recovery-audit.md`, 2026-12-26; follows `#43` and `#288`). Tier: MEDIUM. Status: APPROVED (founder autopilot 2026-12-26).

> **Consolidation:** Consolidates orphan and terminal slot reclamation onto one shared claimed cleanup path in `RecoveryStoreCore` behind `RecoveryStore` (wrapped exclusively by `RecoveryAudioStore` with `AndroidRecoveryStoreBackend` in production), sequences `AudioHistoryRecovery.Pass.replay` through `admit` -> `reserveAttemptOnWorker` -> `bind` on `RecoverySpeechClient` so `ATTEMPT_RESERVED` precedes `EngineBindings.bind` model load while skips before admission never burn the nonce, consolidates `RecordingProtection`'s terminal-mark vs physical-cleanup settlement tracking in `RecordingProtectionOwner`, and eliminates the unconditional `19.2 MB` allocation inside `RecoveryAudioPrefix.read` without touching `asr/**` or `TranscriptDao`/`TranscriptRepository`.

## Preface — Lane + Hardware UAT declaration

**Lane:** Code
mixed_pr: true

Detected lanes from the planned change set:
- `Code`: `app/src/main/java/com/envi/wispr/recovery/**`, `app/src/main/java/com/envi/wispr/history/{AudioHistoryRecovery,ProtectedHistoryDeletion}.kt`, `app/src/main/java/com/envi/wispr/ui/{RecordingProtection,RecoverySpeechClient}.kt`, `app/src/recoveryQualification/java/com/envi/wispr/recovery/RecoveryStorageDeviceTest.kt`, and `app/src/test/java/com/envi/wispr/{recovery,history,ui}/**` (`tests`, `visibility`, `codex-review`, `hardware-uat`).
- `Docs/dev-tooling`: `docs/feature-requests/plan-2026-12-26-recovery-slot-reclamation.md` (`cited-symbols`).

**PAR rows closed:** none (hardening existing `#43` protected crash recovery and `#288` History deletion reliability without altering the parity contract).

**Hardware UAT:** N — Protected crash-recovery storage and History deletion are optional limbs off the live dictation heart path (heart-path audio capture, ASR decode, polish, and editor insertion are unchanged), and sprint coordination routes this PR through `@release-r8-verifier` for Phase 3 strict validation + Release/R8 verification (`scripts/measure-tests.sh`, `:app:compileDebugAndroidTestKotlin`, `-PrecoveryQualification=true` `:app:assembleRelease` + `:app:assembleReleaseAndroidTest`, `check-visibility.py`, `check-cited-symbols.py`); on-device `RecoveryStorageDeviceTest` execution is recorded in §13b Known limits for the combined release qualification pass.

## Preface — User Rubric

1. **Who is this user in this moment?** **Diana Foster** (senior PM, healthtech), dictating project updates into Slack and Gmail throughout the day on her Android phone while switching between meetings. Thirty seconds ago she took two quick dictations back to back or reopened the app after Android killed it under memory pressure; thirty seconds from now she expects her next dictation to stay crash-protected or her interrupted audio to recover cleanly, and if she taps "Delete all" in History she expects her History cleared immediately.
2. **Why would they want this?** "Don't silently stop protecting my recordings after two dictations or a single app kill, don't throw away my interrupted recording just because I switched screens right as recovery started, and never lock me out of deleting my own History."
3. **How would they invoke it?** Passive/automatic for slot reclamation (`reserveOnWorker`, `AudioHistoryRecovery.requestCleanup`, `AudioHistoryRecovery` foreground/History pass) and explicit user tap on `History -> Delete all` (`ProtectedHistoryDeletion.deleteAll`).
4. **What app are they in?** EnviousWispr floating recorder over Slack/Gmail/Messages during consecutive dictations, and Settings / History tab during recovery and `Delete all`.
5. **What is their natural input?**
   - Dictating three consecutive messages into Slack outside Settings ("Move our review to Tuesday.", "Please send the revised draft.", "Call starts at nine.").
   - Reopening EnviousWispr after Android OOM-killed the app or `:asr` mid-take or mid-recovery, then dictating immediately from the floating bubble.
   - Tapping the floating bubble or leaving Settings just as foreground recovery checks a prior orphan.
   - Opening Settings -> History -> Delete all after a quarantined store, incomplete initialization directory, or pre-key/corrupt recovery slot.
   - Recovering a short 2-second interrupted snippet on a 6 GB phone without triggering a `19.2 MB` heap spike.
6. **What does success feel like?** Consecutive dictations stay crash-protected, the very first dictation after a restart reclaims dead slots automatically, interrupted recordings aren't destroyed if the user switches screens before ASR starts, `Delete all` clears History on the first tap, and short recovery replays run cleanly without memory pressure.
7. **What does wrong-not-broken look like?** Ordinary dictation continues, but behind the scenes both recovery slots are permanently wedged (`CAPACITY`), unplayed crash audio was silently deleted (`NO_REPLAY`), or `Delete all` repeatedly shows `"Couldn't delete history. Please try again."` forever.
8. **What would a power user hack around this to get?** Clearing app storage in Android System Settings (losing custom words, settings, and downloaded models) just to unbrick `Delete all` or restore crash recovery.
9. **What level of control would they want?** Zero new settings or toggles — automatic reclamation and reliable deletion are baseline correctness invariants.

### Cross-persona check

- **Diana Foster, Priya Ramachandran, Aaron Wu:** Rapid consecutive dictations and quick app switches hit the `RecordingProtection.finish()` `Busy` leak and the premature `replay()` nonce burn most frequently.
- **Dr. Elena Vasquez:** Demands that `Delete all` strictly clears Room `transcripts` and `RescuedWords`, tombstones all known/identifiable take IDs in `deleted_takes`, refuses rather than hides an unreadable store that could replay an unknown recording later, and never guesses/deletes unknown Keystore aliases (`QUARANTINED` / `CREATE_MAY_HAVE_RUN` remain intact without bricking user deletion).
- **Meera Patel, Frank Chen:** Expect recovery to work automatically without getting stuck in `"Couldn't delete history"` loops or `:asr` OOM spikes on 6 GB devices.
- **Marcus Weber:** Needs recoverable interrupted speech preserved whenever ASR never actually began decoding it.
- **Tension:** None — every persona agrees that dead intermediate slots should be reclaimed, unstarted replay skips should preserve audio, `Delete all` must not brick on identifiable broken recovery metadata while failing safe on truly unreadable replayable stores, and Keystore / encryption invariants must never be weakened.

---

## 0. TL;DR

This MEDIUM fix resolves all four verified P1-2 mechanisms and P2-2 in `recovery/`, `history/`, and `ui/` without touching `TranscriptDao.kt`, `TranscriptRepository.kt`, or `asr/**`:
1. **Reclaim dead intermediate and terminal slots (P1-2 #1):** Add `RecoveryStore.reclaimOrphanOnWorker` inside `RecoveryStoreCore` using the same claimed cleanup path as `cleanupOnWorker`: verify all three owner locks (`MAIN_0`/`MAIN_1`, `AUDIO_0`/`AUDIO_1`, `ASR_0`/`ASR_1`) are free, transition dead `RESERVED` (`NOT_ISSUED` -> `DISCARDED`, `SETTLED` -> `NO_REPLAY`), dead spent attempts (`ATTEMPT_RESERVED`, `NATIVE_CONSUMED`, `TEXT_PENDING` -> `NO_REPLAY`), and `TERMINAL` slots, delete any settled Keystore key (`DELETE_ACKNOWLEDGED`), remove slot files, and free the ledger slot — while keeping `CREATE_MAY_HAVE_RUN` capacity-bearing and never touching `ARMABLE`/`WRITING`/`SEALED` audio. Run one bounded pass across terminal and eligible abandoned intermediate slots inside `RecoveryStoreCore.reserveOnWorker` (outside metadata lock) before failing with `CAPACITY` so even the first floating-bubble dictation after a restart reclaims slots, and invoke the same cleanup from `AudioHistoryRecovery.Pass.run()` and `requestCleanup()`. Classify missing, out-of-bounds, and early-EOF/truncated `context` files as `MALFORMED` in `RecoveryStoreFiles.readContext` (avoiding false `IO_UNAVAILABLE` claim poisoning), and mark permanent context/key failures `NO_REPLAY` in `AudioHistoryRecovery.replay`.
2. **Eliminate premature attempt burn without triggering premature model load (P1-2 #2):** Split `RecoverySpeechClient` into `admit(wanted)` -> `bind(replay)` while retaining the existing `start(wanted)` constructor path for `RecoveryStorageDeviceTest`. `AudioHistoryRecovery.Pass.replay` checks `wanted()`, `gate.idle`, `transportDrained?.isCompleted != false`, and acquires `ModelSwapGate.admitTake` via `admit` first (leaving `SEALED` intact and triggering zero `:asr` bind/load if refused/skipped); only after `admit` succeeds and `live.get()` holds does `Pass.replay` call `lease.reserveAttemptOnWorker()`, set `disposition = RecoveryDisposition.NO_REPLAY`, and call `bind(authorization)` (`EngineBindings.bind` -> `AsrService.onBind`).
3. **Keep `RecordingProtection` in `pending` until physical cleanup succeeds (P1-2 #3):** Separate `markTerminalOnWorker` confirmation from `cleanupOnWorker` completion in `RecordingProtection.finish()` and `retryClosedOnWorker()`, treating `STALE_IDENTITY` as already disposed so entries stay in `pending` across `:audio` `Busy` races and retry cleanly later.
4. **Unbrick `ProtectedHistoryDeletion.deleteAll()` safely (P1-2 #4):** Add `snapshotForDeletionOnWorker()` to proceed on a complete readable slot census (whether `NOT_QUARANTINED` or `QUARANTINED`), a positively absent root, or a positively empty incomplete root (`!hasLedger() && !hasAnyDataFiles()`), while still preserving retryable `HistoryDeletionUnavailable()` on `Busy`, `IO_UNAVAILABLE`, or unreadable metadata/data files that could conceal an un-tombstoned replayable occupant. Keep preflight (`verifiedIdentities`) strictly read-only, collect all identifiable take IDs (`TERMINAL`, `RESERVED`, `NOT_ISSUED`, `CREATE_MAY_HAVE_RUN`, `DELETE_ACKNOWLEDGED`, and corrupt/keyless `SETTLED` slots), commit Room deletion + `deleted_takes` tombstones + `RescuedWords` clearing first, and reclaim/dispose slots only in `committed()`.
5. **Eliminate unconditional `19.2 MB` allocation (P2-2):** In `RecoveryAudioPrefix.read`, size the PCM buffer from `fileBytesHint` (supplied via `RecoveryStoreFiles.openAudioInput`) when reading files on disk, and use bounded frame-chunk accumulation when reading arbitrary `InputStream`s without a hint, zeroing all transient buffers on completion, failure, or cancellation.

---

## 1. Problem

From `speech-recovery-audit.md` (audited at `origin/main` `1d96cc53`):
1. **P1-2 #1 (2-slot leak):** `RecoveryLedger.SLOT_COUNT` is `2` (`RecoveryLedger.kt:34`). Previously, `AudioHistoryRecovery.Pass.run` only replayed `ARMABLE`/`WRITING`/`SEALED` and no-oped on `RESERVED`, `ATTEMPT_RESERVED`, `NATIVE_CONSUMED`, `TEXT_PENDING`, and `TERMINAL`; `settled()` skipped rows lacking Room words/tombstones/non-`TERMINAL` phase; `cleanupOnWorker` (`RecoveryStoreCore.kt:476-485`) rejected non-`TERMINAL` phases (`INELIGIBLE`). Two crashes in those intermediate phases permanently exhausted protection (`CAPACITY`). Additionally, missing/zero-byte/truncated `context` files failed in `RecoveryStoreFiles.readContext` as `IO_UNAVAILABLE` (poisoning `MAIN_0`/`MAIN_1` claims), codec/key failures in `replay()` left `disposition == null`, and `reserveOnWorker` (`RecoveryStoreCore.kt:95-145`) never reclaimed `TERMINAL` or abandoned intermediate slots before failing `CAPACITY`.
2. **P1-2 #2 (premature nonce burn):** Previously, `AudioHistoryRecovery.Pass.replay` called `lease.reserveAttemptOnWorker()` (`SEALED -> ATTEMPT_RESERVED`) and set `disposition = NO_REPLAY` before dispatching to main to check `wanted() && transportDrained?.isCompleted != false` and `RecoverySpeechClient.admit` / `start`. When skipped or preempted before `:asr` started, `finally` marked `TERMINAL(NO_REPLAY)` and deleted unplayed crash audio.
3. **P1-2 #3 (`finish()` `Busy` drop):** Previously, `RecordingProtection.finish()` removed `this` from `pending` in `finally` whenever `markTerminalOnWorker` (`STORE` lock only) succeeded, even when `store.cleanupOnWorker(held.ref)` returned `Busy` because `:audio`'s `RecoveryAudioWriter` was still draining PCM (`AudioCaptureService.kt:894`, `RecoveryAudioWriter.kt:98`). `retryClosedOnWorker()` also called `pending.remove` before `cleanupOnWorker` succeeded and ignored `STALE_IDENTITY`.
4. **P1-2 #4 (`deleteAll()` bricking):** Previously, `ProtectedHistoryDeletion.deleteAll()` threw `HistoryDeletionUnavailable()` if `store.allocation == QUARANTINED`, if `snapshotIfPresentOnWorker()` hit an incomplete root (`hasRoot() && !hasLedger()`), or if any slot was `NOT_ISSUED`, `CREATE_MAY_HAVE_RUN`, or `RESERVED` with missing/corrupt `context` (`authenticateTakeOnWorker` at `RecoveryStoreCore.kt:207-237` requires `SETTLED`).
5. **P2-2 (`19.2 MB` heap spike):** Previously, `RecoveryAudioPrefix.read` unconditionally allocated `ByteArray(RecordingLimits.MAX_AUDIO_BYTES.toInt())` (`19,200,000` bytes) regardless of actual audio length, inflating heap spikes in `:asr` (`AsrService.kt:383-388`) alongside `FloatArray` up to `57.6 MB`.

---

## 2. Goals & non-goals

### 2.1 Goals
- Reclaim orphaned `RESERVED` (`NOT_ISSUED` and `SETTLED`) and dead-run `ATTEMPT_RESERVED`, `NATIVE_CONSUMED`, and `TEXT_PENDING` slots when no live owner holds any slot lock (`MAIN_0`/`MAIN_1`, `AUDIO_0`/`AUDIO_1`, `ASR_0`/`ASR_1`).
- Reclaim `TERMINAL` and eligible abandoned intermediate slots inside `RecoveryStoreCore.reserveOnWorker` before returning `CAPACITY`, so even the first direct floating-bubble dictation after a restart succeeds without visiting Settings first.
- Preserve `SEALED` crash audio when `AudioHistoryRecovery.replay()` aborts/skips prior to `ModelSwapGate.admitTake` admission, while keeping `ATTEMPT_RESERVED` durably persisted before `EngineBindings.bind` triggers `AsrService.onBind` model loading.
- Classify missing, zero-byte, out-of-bounds, and confirmed early-EOF `context` files as `MALFORMED` (not `IO_UNAVAILABLE`) so claims are not poisoned and corrupt slots can be reclaimed in the same process.
- Keep `RecordingProtection` in `pending` until `cleanupOnWorker` succeeds or reports `STALE_IDENTITY`.
- Ensure `ProtectedHistoryDeletion.deleteAll()` succeeds across `QUARANTINED`, positively empty incomplete roots, `CREATE_MAY_HAVE_RUN`, `NOT_ISSUED`, `RESERVED`, and unrecoverable `SETTLED` slots while tombstoning every known take ID in `deleted_takes`, keeping preflight read-only, and failing closed when transient `Busy`/`IO_UNAVAILABLE`/unreadable metadata could conceal a replayable occupant.
- Eliminate the unconditional `19.2 MB` allocation in `RecoveryAudioPrefix.read` for short audio while capping at `MAX_AUDIO_BYTES` and avoiding extra full-buffer copies for max-length files.
- Provide deterministic JVM unit tests for every P1-2 sub-case and P2-2 plus a `RecoveryStorageDeviceTest` case in `src/recoveryQualification/` compiled cleanly with `-PrecoveryQualification=true`.

### 2.2 Non-goals
- Do NOT touch `TranscriptDao.kt` or `TranscriptRepository.kt` (owned by PR #702).
- Do NOT touch `asr/**` (`AsrService.kt` lines for P2-2 and `onBind` are explicitly skipped; `fix-asr-resilience` owns `asr/**`).
- Do NOT weaken `CREATE_MAY_HAVE_RUN` capacity retention (`RecoveryStorageDeviceTest.zUnknownCreationConsumesCapacityAndPositiveAnomalyPermanentlyBlocksAllocation`), `ensureInitialized()` incomplete-root refusal (`RecoveryStorageDeviceTest.aFirstPublicationCannotBePoisonedByAnEarlySnapshot`), or `RecoveryLedger` / `RecoveryContextCodec` / `RecoveryFrameCodec` / `RecoveryResultCodec` wire formats.
- Do NOT add constructor path/alias test seams onto `RecoveryAudioStore` or `RecoveryStoreFiles`.

---

## 2.5 Grounding brief — MANDATORY before §3

### 1. Trace producer -> owner -> consumer, end to end

Discovery command (run from repo root):
```text
/usr/bin/grep -rn -E 'RecordingProtection|recordingProtection|ordinaryEnded|AudioHistoryRecovery|ProtectedHistoryDeletion|RecoveryAudioPrefix|readPrefixOnWorker' app/src/
```
Verified call chains (all files read directly):
- **Protection lifecycle:** `DictationSessionCoordinator.beginSession` (`DictationSessionCoordinator.kt:468`) calls `recordingProtection?.begin(takeId, ...)` -> `RecordingProtection.arm()` (`RecordingProtection.kt:75-103`) calls `store.reserveOnWorker(context)` + `held.prepareOnWorker()`, then posts `capture.attachRecovery(ref)` (`DictationSessionCoordinator.kt:577`) -> `:audio` `RecoveryCaptureAttachment.request` (`RecoveryCaptureAttachment.kt:21-48`) opens `AudioWriterLease` -> `AudioCaptureService.releaseSession` (`AudioCaptureService.kt:894`) calls `active.recovery.get()?.finishOnCaptureClosed(...)` -> `RecoveryAudioWriter.runOnWorker` (`RecoveryAudioWriter.kt:49-100`) drains queued PCM, closes `AudioWriterLease` (`AUDIO_0`/`AUDIO_1`), and completes. On main, `TakeArbiter` (`DictationSessionCoordinator.kt:474-475`) calls `protection?.ended(reason)` -> `RecordingProtection.finish()` (`RecordingProtection.kt:147-177`) -> `store.markTerminalOnWorker` + `held.closeOnWorker()` + `store.cleanupOnWorker`, AND calls `historyRecovery.ordinaryEnded()` -> `AudioHistoryRecovery.requestCleanup()` (`AudioHistoryRecovery.kt:197-209`).
- **Foreground recovery lifecycle:** `SettingsActivity` `onStart` / History open -> `HistoryRecoveryCoordinator.foregroundStarted()` / `historyOpened()` -> `AudioHistoryRecovery.foregroundStarted()` / `historyOpened()` -> `Pass.run()` -> `Pass.replay()` -> `sealOrphanOnWorker` (`MAIN_0`/`MAIN_1`), `contextOnWorker`, `admit`, `reserveAttemptOnWorker` -> `RecoverySpeechClient.bind` -> `EngineBindings.bind` -> `AsrService.onBind` (`AsrService.kt:609-612`) -> `PipelineBindings.SpeechProxy.prepareRecovery` -> `AsrService.transcribeRecovery` (`AsrService.kt:369-389`) -> `consumeReplayOnWorker` (`ASR_0`/`ASR_1`) -> `input.readPrefixOnWorker` (`RecoveryStoreCore.kt:335-353`) -> `RecoveryAudioPrefix.read`.
- **History deletion lifecycle:** `HistoryViewModel.deleteAllHistory()` -> `ProtectedHistoryDeletion.deleteAll()` -> `verifiedIdentities()`, `words.clearingWithSnapshot`, `repository.deleteAllWithSnapshot`, `committed()`.

### 2. Find the existing authority before proposing one

- **Store allocation, claims & ledger:** `recovery/RecoveryAudioStore.kt` + `recovery/RecoveryStoreFiles.kt` + `recovery/RecoveryFileClaim.kt` + `recovery/RecoveryLedger.kt` (`RecoveryLedgerInventoryTest` pins fields/tags).
- **Audio frame reading:** `recovery/RecoveryAudioPrefix.kt` (`RecoveryAudioPrefix.read` is the sole frame-to-PCM prefix reader, called only from `RecoveryAudioStore.ReplayInputLease.readPrefixOnWorker` and unit/device tests).
- **Capture-side protection tracking:** `ui/RecordingProtection.kt` (`RecordingProtectionOwner`).
- **Foreground replay & cleanup:** `history/AudioHistoryRecovery.kt` (subordinate of `history/HistoryRecoveryCoordinator.kt`).
- **Protected History deletion:** `history/ProtectedHistoryDeletion.kt`.
- **No new coordinator or queue proposed:** all fixes remain inside existing authorities, introducing only an `internal` protocol split (`RecoveryStore` / `RecoveryStoreCore` / `RecoveryStoreBackend`) inside `recovery/` so the exact production store state machine runs on JVM without adding any path/alias test seam onto `RecoveryAudioStore` or `RecoveryStoreFiles`.

### 3. Read prior attempts and live direction

- `docs/feature-requests/issue-43-2026-11-06-protected-crash-recovery.md`: Established the two-slot ledger, per-take AEAD in `noBackupFilesDir/protected-recovery.v1`, nonblocking owner claims in fixed `MAIN -> AUDIO -> ASR` order, no crypto/key calls while holding `STORE`, `CREATE_MAY_HAVE_RUN` capacity retention, `ATTEMPT_RESERVED` before recovery-induced binding/load, read-only deletion preflight with rollback, and no constructor path/alias switches on `RecoveryAudioStore` / `RecoveryStoreFiles`.
- `RecoveryStorageDeviceTest.kt` and `VoicePipelineDeviceTest.kt`: Pin `RecoveryAudioStore(context)` 1-arg construction, `CREATE_MAY_HAVE_RUN` capacity retention (`test z`), `ATTEMPT_RESERVED`/`NATIVE_CONSUMED` non-renewal (`test e`, `VoicePipelineDeviceTest:780-795`), and `RecoveryAudioPrefix.read(input, identity, key) {}` signature (`test d`).
- `DiagnosticsShapeTest.kt` & `LocalLogShapeTest.kt` & `SessionOwnerShapeTest.kt`: Pin zero `.message`/`toString()`/`Log.*` in production code, zero blocking/polling in `DictationSessionCoordinator`, and `TakeContext` field count (`10`).
- `speech-recovery-audit.md` (P1-2 & P2-2): Directly grounds every change here.

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

- **Multi-process claims (`main` vs `:audio` vs `:asr`):** Only `RecoveryFileClaim` (`MAIN_0`/`MAIN_1`, `AUDIO_0`/`AUDIO_1`, `ASR_0`/`ASR_1`) proves no peer process owns a slot. Reclaiming an orphan (`RESERVED`, `ATTEMPT_RESERVED`, `NATIVE_CONSUMED`, `TEXT_PENDING`) MUST acquire all three owner claims BEFORE mutating the ledger to `TERMINAL`.
- **First take after restart without Settings:** A user starting directly from the floating bubble calls `RecordingProtection.arm()` -> `reserveOnWorker()` before `AudioHistoryRecovery` ever runs. Therefore `reserveOnWorker()` itself must trigger bounded reclamation over `TERMINAL` and eligible abandoned intermediate slots before returning `CAPACITY`.
- **`EngineBindings.bind` triggers `AsrService.onBind` model load:** `AsrService.onBind` (`AsrService.kt:609-610`) starts `owner.load()` on bind. Because `asr/**` is out of scope, `RecoverySpeechClient` must perform `ModelSwapGate.admitTake` (checking `wanted()`, `gate.idle`, `transportDrained`) BEFORE `reserveAttemptOnWorker()`, and call `EngineBindings.bind(...)` AFTER `reserveAttemptOnWorker()` persists `ATTEMPT_RESERVED`.
- **`STORE` lock discipline (`issue-43` §3.1):** Keystore `deleteEntry` and file deletion MUST NOT execute while holding `RecoveryLockName.STORE`. `reserveOnWorker` and `reclaimOrphanOnWorker` collect candidates/transition state under `withLedger`, release `STORE`, perform Keystore/file cleanup under owner claims, then re-acquire `STORE` to write `DELETE_ACKNOWLEDGED` and clear the ledger slot to `null`.
- **Zero-byte, missing, or truncated `context` vs `IO_UNAVAILABLE` claim poisoning:** In `RecoveryStoreFiles.readContext`, `ENOENT`, out-of-bounds length (`size !in OVERHEAD_BYTES..MAX_FRAME_BYTES`), and confirmed early EOF (`channel.read == -1`) currently fall into `IO_UNAVAILABLE`, poisoning file claims for the process lifetime and stranding `SEALED` slots. Classifying those three cases as `MALFORMED` keeps real I/O/close failures distinct and lets the same process reclaim corrupt slots.
- **Delete-all fail-closed census vs broken-metadata unbricking:** Returning `null` for ALL `Unavailable` snapshots would silently let an unread replayable slot survive `Delete all` if storage later recovered, and mutating slots during preflight would leave partial deletes if Room rolled back. Preflight must stay read-only, accept only readable ledgers (`NOT_QUARANTINED` or `QUARANTINED`), positively absent roots, or positively empty incomplete roots (`!hasLedger() && !hasAnyDataFiles()`), and fail with `HistoryDeletionUnavailable()` on `Busy`, `IO_UNAVAILABLE`, or unreadable metadata/data that could conceal a replayable occupant.

### 5. Prove the high-risk premises

- **Premise 1:** `openAudioWriterOnWorker` is the sole creator of `slot-N.audio` and strictly requires `phase == ARMABLE && keyStage == SETTLED`. Verified via grep: only `RecoveryCaptureAttachment.kt:34` and tests call `openAudioWriterOnWorker`, and `RecoveryStoreCore.kt:387-395` enforces `if (current.phase != RecoveryRecordPhase.ARMABLE || current.keyStage != RecoveryKeyStage.SETTLED) fail(RecoveryStoreFailure.INELIGIBLE)`. Therefore a `RESERVED` slot never has recoverable user audio.
- **Premise 2:** `RecoveryStoreFiles.openAudioInput` has only one production caller (`RecoveryStoreCore.kt:343`), verified via grep.
- **Premise 3:** `RecoveryLedgerInventoryTest` pins the exact fields and enum wire tags of `RecoveryLedger`, `RecoveryRecord`, `RecoveryKeyStage`, `RecoveryRecordPhase`, and `RecoveryDisposition`. Our fix changes zero fields or wire tags.
- **Premise 4:** `VoicePipelineDeviceTest.recordingDuringRecoveryKeepsOnlyTheNewWordsAndReleasesTheModelPermit` (`lines 781-795`) explicitly permits the preempted `NATIVE_CONSUMED` slot to either stay `NATIVE_CONSUMED`/`TEXT_PENDING`/`TERMINAL` with non-null `attempt` OR be cleaned up (`STALE_IDENTITY`), as long as `sealOrphanOnWorker(ref)` does not return `Busy` or allow a second replay. Reclaiming dead-run `NATIVE_CONSUMED` when all 3 locks are free preserves that test contract.

---

## 3. Design

### 3.1 `RecoveryStore` / `RecoveryStoreCore` & Slot Reclamation (P1-2 #1)
- Extract `internal interface RecoveryStore` and `internal class RecoveryStoreCore(private val backend: RecoveryStoreBackend) : RecoveryStore` in `recovery/RecoveryStoreCore.kt`.
- `RecoveryAudioStore(context: Context)` remains the sole Android entry point with **no** test-seam constructors, constructing `AndroidRecoveryStoreBackend(context)` backed by the exact unchanged `RecoveryStoreFiles(context)` and `RecoveryFileClaim` + `AndroidKeyStore`. Its existing nested classes (`Reservation`, `ReplayLease`, `ReplayInputLease`, `AudioWriterLease`) delegate directly to `RecoveryStoreCore` handles.
- **Shared orphan/terminal cleanup (`RecoveryStoreCore.reclaimOrphanOnWorker(ref)`):**
  1. Under `withLedger`: validate `current = record(ledger, ref)`. Eligible states:
     - `RESERVED + NOT_ISSUED` -> target disposition `DISCARDED`
     - `RESERVED + SETTLED` -> target disposition `NO_REPLAY`
     - `ATTEMPT_RESERVED`, `NATIVE_CONSUMED`, `TEXT_PENDING` (with `keyStage == SETTLED`) -> target disposition `NO_REPLAY`
     - `TERMINAL` with `keyStage != CREATE_MAY_HAVE_RUN` -> keeps existing disposition (`current.disposition`)
     - All other states (`CREATE_MAY_HAVE_RUN`, `ARMABLE`, `WRITING`, `SEALED`) -> `fail(RecoveryStoreFailure.INELIGIBLE)`.
  2. Acquire all three owner claims (`MAIN_0`/`MAIN_1`, `AUDIO_0`/`AUDIO_1`, `ASR_0`/`ASR_1`); if any is held, return `Busy` without mutating the ledger.
  3. If `current.phase != TERMINAL`, while holding `STORE` + all three claims, transition `current` in the ledger to `TERMINAL` with target disposition (preserving `DISCARDED` if already `DISCARDED`), release `STORE`, and immediately run the shared claimed cleanup sequence (`deleteKey` if `SETTLED` -> `settleLedger(DELETE_ACKNOWLEDGED)` -> `removeRecordFiles` -> release audio/ASR claims -> `withLedger` clear slot to `null`), releasing the main claim in `finally`.
- **Allocation reclamation in `reserveOnWorker`:** When `ledger.slots.indexOfFirst { it == null } == -1`, collect candidate slots where `record.keyStage != CREATE_MAY_HAVE_RUN` and `record.phase in {TERMINAL, RESERVED, ATTEMPT_RESERVED, NATIVE_CONSUMED, TEXT_PENDING}` (preferring `TERMINAL` first, then `RESERVED`, then spent attempt phases — never `ARMABLE`/`WRITING`/`SEALED`), release `STORE`, call `reclaimOrphanOnWorker(candidate)` until one frees a slot (`Ready`), then retry reservation once before failing with `CAPACITY`.
- **Missing, zero-byte, and truncated `context` handling:**
  - In `RecoveryStoreFiles.readContext(slot)`: throw `RecoveryStoreException(RecoveryStoreFailure.MALFORMED)` when `statOrMissing(dataFile(slot, "context")) == null`, `size !in RecoveryFrameLimits.OVERHEAD_BYTES.toLong()..RecoveryFrameLimits.MAX_FRAME_BYTES.toLong()`, confirmed early EOF (`channel.read(buffer) == -1`), or trailing data (`channel.read(ByteBuffer.allocate(1)) != -1`); keep `read == 0` / I/O / close errors as `IO_UNAVAILABLE`.
  - In `RecoveryAudioStore` (`authenticateTakeOnWorker` and `ReplayLease.contextOnWorker`): catch `RecoveryFrameException` and map `MALFORMED`, `WRONG_RECORD`, `AUTHENTICATION_FAILED` to `RecoveryStoreFailure.MALFORMED` (and `CRYPTO_UNAVAILABLE` to `RecoveryStoreFailure.CRYPTO_UNAVAILABLE`).

### 3.2 `AudioHistoryRecovery` & `RecoverySpeechClient` (P1-2 #1 + #2)
- **`AudioHistoryRecovery` constructors & defaults:** Keep production wiring unchanged in `ModelBootstrapApplication.kt`; accept `store: RecoveryStore` and test seams as optional constructor parameters with production defaults.
- **Reclamation in `Pass.run()` and `requestCleanup()`:**
  - In `Pass.run()` and `requestCleanup()`: after `settled(ref, record)` returns `false`, for `RESERVED`, `ATTEMPT_RESERVED`, `NATIVE_CONSUMED`, and `TEXT_PENDING`, call `reclaimIfOrphaned(ref, record)` when `takeId !in recordings.pendingTakeIds() && takeId !in authenticated && record.keyStage != RecoveryKeyStage.CREATE_MAY_HAVE_RUN` (and for spent attempts, `!words.hasPendingOrStoredWords(takeId)`).
- **Two-phase admit-then-reserve-then-bind in `Pass.replay(ref)`:**
  - In `contextOnWorker()`: if it fails permanently (`RecoveryStoreFailure.MALFORMED`, `RecoveryStoreFailure.KEY_UNAVAILABLE`), set `disposition = RecoveryDisposition.NO_REPLAY` so `finally` clears corrupt unrecoverable slots; on transient `IO_UNAVAILABLE`/`CRYPTO_UNAVAILABLE`/generic `Exception`, leave `disposition = null` and preserve audio.
  - On `RecoverySpeechClient`: extract `admit(wanted: () -> Boolean): Boolean` and `bind(replay: RecoveryReplayRef): Boolean` from `start(wanted: () -> Boolean)` (keeping the existing 1-step `start(wanted)` for `RecoveryStorageDeviceTest`). `admit` acquires `ModelSwapGate.admitTake { gate.idle && !closed.get() && wanted() }` on Main without calling `EngineBindings.bind` yet; `bind(replay)` stores the replay and calls `EngineBindings.bind` on Main.
  - In `Pass.replay(ref)`:
    1. On `mainDispatcher`: verify `wanted() && gate.idle && transportDrained?.isCompleted != false`, create transport, and call `transport.admit { wanted() }`. If `false`, return immediately (`SEALED` audio preserved, zero nonce burn, zero `:asr` bind/load).
    2. Check `if (!live.get()) return`, then call `val authorization = value(lease.reserveAttemptOnWorker()) ?: return` on `Dispatchers.IO` (persisting `ATTEMPT_RESERVED` **before** `:asr` bind/model load!).
    3. Set `disposition = RecoveryDisposition.NO_REPLAY`, then call `next.bind(authorization)` on `mainDispatcher`.

### 3.3 `RecordingProtection` `pending` Retention (P1-2 #3)
- In `RecordingProtection.finish()`:
  - Keep `confirmed = result is Ready || (result is Unavailable && result.reason == STALE_IDENTITY)` as the `Deferred<Boolean>` return value for `awaitConfirmedEnding()` (so transient `AUDIO_0`/`AUDIO_1` `Busy` during drain never triggers a false `"Couldn't confirm it was discarded"` notice).
  - Track `cleanedUp` separately: `true` only when `!cleanup`, OR `result` is `Unavailable(STALE_IDENTITY)`, OR `cleanupOnWorker(held.ref)` returned `Ready` or `Unavailable(STALE_IDENTITY)`.
  - Remove `this` from `pending` in `finally` **only if `cleanedUp` is true**.
- In `RecordingProtection.retryClosedOnWorker()`:
  - Remove `this` from `pending` only when `markTerminalOnWorker` returns `Unavailable(STALE_IDENTITY)` OR `cleanupOnWorker` returns `Ready` or `Unavailable(STALE_IDENTITY)`.

### 3.4 `ProtectedHistoryDeletion.deleteAll()` Unbricking (P1-2 #4)
- **Read-only deletion census (`RecoveryStore.snapshotForDeletionOnWorker()`):**
  - If `!files.hasRoot()`: return `Ready(null)`.
  - If `!files.hasLedger()`: check whether any `slot-*.context`, `slot-*.context.pending`, `slot-*.audio`, or unexpected files exist (`hasAnyDataFiles()`); if none exist (first initialization never completed and no recoverable occupant exists), return `Ready(null)`; if data/unexpected files exist, return `Unavailable(OWNERSHIP_UNCERTAIN)` so `deleteAll()` throws `HistoryDeletionUnavailable()` rather than silently masking an unread recording.
  - Otherwise read the ledger via `withLedger`: return `Ready(RecoveryStoreSnapshot(ledger, allocation))` for **both** `NOT_QUARANTINED` and `QUARANTINED`! Any `Busy` or `IO_UNAVAILABLE`/`MALFORMED`/`UNSUPPORTED_FORMAT` failure propagates so `snapshot()` throws `HistoryDeletionUnavailable()`.
- **`verifiedIdentities()` (strictly read-only preflight):**
  - If `record.phase == TERMINAL` or `record.phase == RESERVED` or `record.keyStage in {NOT_ISSUED, CREATE_MAY_HAVE_RUN, DELETE_ACKNOWLEDGED}`: add `record.identity.takeId.toString()` to `known` without mutating store state.
  - For `ARMABLE`, `WRITING`, `SEALED`, `ATTEMPT_RESERVED`, `NATIVE_CONSUMED`, `TEXT_PENDING` with `keyStage == SETTLED`, call `authenticateTakeOnWorker(ref)`: on `Ready(id)` add `id`; on `Unavailable(MALFORMED | UNSUPPORTED_FORMAT | KEY_UNAVAILABLE | INELIGIBLE | STALE_IDENTITY)` (permanently unrecoverable), add `record.identity.takeId.toString()` to `known`; on `Busy` or `Unavailable(IO_UNAVAILABLE | CRYPTO_UNAVAILABLE | OWNERSHIP_UNCERTAIN)`, throw `HistoryDeletionUnavailable()`.
- **`deleteAllWithSnapshot` & post-commit `committed(ids)`:**
  - Inside `deleteAllWithSnapshot`: any `RESERVED`/`TERMINAL`/non-`SETTLED` slot in `latest` not yet in `known` joins `known` tombstones; an unexpected new external `SETTLED` non-`RESERVED`/`TERMINAL` slot throws `HistoryDeletionUnavailable()`.
  - After Room commits, `committed(ids)` calls `recordings.discardCommitted(ids)`, `audio.deleted(ids)`, and for each matching slot calls `markTerminalOnWorker(ref, DISCARDED)` + `cleanupOnWorker(ref)`, keeping `allocation-blocked.v1` and `CREATE_MAY_HAVE_RUN` safety intact and calling `recordings.forgetDisposed(ref)` on `Ready` or `STALE_IDENTITY`.

### 3.5 `RecoveryAudioPrefix.read()` Bounded Allocation (P2-2)
- Add `internal class RecoveryAudioInput(val stream: InputStream, val sizeBytes: Long) : AutoCloseable` returned by `RecoveryStoreFiles.openAudioInput(slot)` using `channel.size()`, and pass `input.sizeBytes` from `RecoveryAudioStore.ReplayInputLease.readPrefixOnWorker` into `RecoveryAudioPrefix.read(input.stream, ref.identity, key, input.sizeBytes, checkpoint)`.
- Retain the 4-argument `RecoveryAudioPrefix.read(input, identity, key, checkpoint)` signature (`fileBytesHint = null`).
- When `fileBytesHint != null`: pre-size `pcm` to `if (fileBytesHint <= RecoveryFrameLimits.OVERHEAD_BYTES) 0 else minOf(fileBytesHint - RecoveryFrameLimits.OVERHEAD_BYTES, RecordingLimits.MAX_AUDIO_BYTES).toInt()` (returning `ByteArray(0)` when `bytes == 0`, or growing safely capped at `MAX_AUDIO_BYTES` if needed).
- When `fileBytesHint == null`: accumulate verified frames in `chunks`, clearing all chunks on error/cancellation; return `ByteArray(0)` when empty, the single chunk directly when `chunks.size == 1`, or concatenate into exact `ByteArray(bytes)` while immediately zeroing and nulling each consumed chunk.

---

## 3b. MANDATORY for placement-affecting plans — ownership justification

*`RecoveryStoreCore`, `RecoveryStore`, and `RecoveryStoreBackend` live in `app/src/main/java/com/envi/wispr/recovery/` because slot allocation, lock ordering, and ledger invariants belong to the `recovery` package and are wrapped exclusively by `RecoveryAudioStore(context)` with no external test-seam constructor; the alternative was keeping `RecoveryAudioStore` coupled directly to `android.system.Os` / `AndroidKeyStore`, which prevented JVM unit testing of the real ledger state machine without either bypassing guards or mocking out all production code under test.*

---

## 4. MANDATORY — contract deltas

| Symbol | Old contract | New contract |
|---|---|---|
| `RecoveryAudioStore` / `RecoveryStore` | No orphan reclamation for `RESERVED`/`ATTEMPT_RESERVED`/`NATIVE_CONSUMED`/`TEXT_PENDING`; `reserveOnWorker` fails `CAPACITY` on `TERMINAL`/orphan slots; `readContext` missing/zero-byte/EOF poisons claims via `IO_UNAVAILABLE`. | Adds `reclaimOrphanOnWorker(ref)` and `snapshotForDeletionOnWorker()`; `reserveOnWorker` reclaims `TERMINAL` and eligible abandoned intermediate slots before `CAPACITY`; missing/size-invalid/early-EOF `context` throws `MALFORMED`. |
| `AudioHistoryRecovery` | `Pass.run` ignores `RESERVED`/`ATTEMPT_RESERVED`/`NATIVE_CONSUMED`/`TEXT_PENDING`; `replay` burns `attempt` before Main/gate admission and leaves corrupt `context` `SEALED`. | `Pass.run` and `requestCleanup` reclaim dead intermediate slots; `replay` admits `ModelSwapGate` before `reserveAttemptOnWorker` and binds `:asr` after `reserveAttemptOnWorker`, while marking permanently corrupt/keyless `context` `NO_REPLAY`. |
| `RecoverySpeechClient` | Single `start(wanted)` coupling `admitTake` and `bindService`. | Retains `start(wanted)` for existing callers; separates `admit(wanted)` and `bind(replay)` so `ATTEMPT_RESERVED` sits strictly between admission and `EngineBindings.bind`. |
| `RecordingProtectionOwner` | Removes entry from `pending` once `markTerminalOnWorker` succeeds even if `cleanupOnWorker` returned `Busy`. | Retains entry in `pending` until `cleanupOnWorker` returns `Ready` or `STALE_IDENTITY`; `finish()` return value still confirms terminal mark. |
| `ProtectedHistoryDeletion` | Throws `HistoryDeletionUnavailable` on `QUARANTINED`, empty incomplete roots, `NOT_ISSUED`, `CREATE_MAY_HAVE_RUN`, or corrupt/keyless `context`. | Clears Room + `RescuedWords` and tombstones all known/identifiable slot IDs across `QUARANTINED`, empty incomplete roots, `NOT_ISSUED`, `CREATE_MAY_HAVE_RUN`, and corrupt/keyless slots; fails closed on `Busy`/`IO_UNAVAILABLE`/unreadable replayable store; keeps preflight read-only. |
| `RecoveryAudioPrefix.read` | Always allocates `ByteArray(19_200_000)`. | Allocates bounded capacity from `fileBytesHint` (when known) or exact `bytes` via frame chunks (when unknown); 0 bytes when empty. |

---

## 5. MANDATORY — end-to-end state and lifecycle audit

- **Every `RecoveryRecordPhase` x `RecoveryKeyStage` combination in `RecoveryLedger`:**
  - `RESERVED` + `NOT_ISSUED`: reclaimed by `reclaimOrphanOnWorker` (from `Pass.run`, `requestCleanup`, or `reserveOnWorker`) when all 3 locks free; read-only tombstoned in `deleteAll` preflight and cleaned up in `committed()`.
  - `RESERVED` + `CREATE_MAY_HAVE_RUN`: **never** reclaimed automatically (capacity-bearing per `RecoveryStorageDeviceTest.z`); tombstoned in `deleted_takes` by `deleteAll` without throwing `HistoryDeletionUnavailable`.
  - `RESERVED` + `SETTLED`: zero audio exists (`openAudioWriterOnWorker` requires `ARMABLE`); reclaimed (`NO_REPLAY` + key delete) when orphaned; read-only tombstoned in `deleteAll` preflight and cleaned up in `committed()`.
  - `ARMABLE` / `WRITING` / `SEALED` + `SETTLED`: recoverable audio! **Never** reclaimed by `reclaimOrphanOnWorker` or `reserveOnWorker`; replayed by `Pass.replay`; preserved as `SEALED` if skipped before `admit` + `reserveAttemptOnWorker`; reclaimed as `NO_REPLAY` only on permanent `context` corruption/lost key (`MALFORMED`, `WRONG_RECORD`, `AUTHENTICATION_FAILED`, `KEY_UNAVAILABLE`).
  - `ATTEMPT_RESERVED` / `NATIVE_CONSUMED` / `TEXT_PENDING` + `SETTLED`: checked by `settled()` first (`DISCARDED`/`TEXT_SAVED`); otherwise reclaimed by `reclaimOrphanOnWorker` (from `Pass.run`, `requestCleanup`, or `reserveOnWorker`) only when all 3 locks (`MAIN_0`/`MAIN_1`, `AUDIO_0`/`AUDIO_1`, `ASR_0`/`ASR_1`) are acquired (`Busy` while `ReplayLease` or `:asr` holds a claim).
  - `TERMINAL` (`NO_REPLAY` / `DISCARDED` / `TEXT_SAVED`) + `NOT_ISSUED`/`SETTLED`/`DELETE_ACKNOWLEDGED`: cleaned by `settled()`, `retryClosedOnWorker()`, and `reserveOnWorker` before `CAPACITY`. `TERMINAL` + `CREATE_MAY_HAVE_RUN` stays capacity-bearing.
- **Process death / crash windows:**
  - Crash between `createRootIfAbsent` and `writeLedger` (empty incomplete root): `ensureInitialized` still refuses new allocation (`OWNERSHIP_UNCERTAIN`), while `ProtectedHistoryDeletion.deleteAll()` succeeds cleanly via `snapshotForDeletionOnWorker()` proving zero data files exist.
  - Crash between `admit` and `reserveAttemptOnWorker`: no `ATTEMPT_RESERVED`, record stays `SEALED`.
  - Crash after `reserveAttemptOnWorker` (before/after `EngineBindings.bind`) or `:asr` death during `NATIVE_CONSUMED`: next `reserveOnWorker()`, `Pass.run()`, or `requestCleanup()` acquires all 3 locks (once `:asr` is gone/retired) and reclaims slot.
- **Enumerated non-touched areas:** `asr/**` (`AsrService.kt`), `history/TranscriptDao.kt`, `history/TranscriptRepository.kt`, `audio/**` (`AudioCaptureService.kt`, `RecoveryCaptureAttachment.kt`), `RecoveryLedger.kt` wire schema.

---

## 6. MANDATORY — downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| `reclaimOrphanOnWorker` + full `reserveOnWorker` reclamation | `RecordingProtectionOwner` | Fails `CAPACITY` on 1st post-crash or 3rd consecutive take if prior slots lingered | Reclaims `TERMINAL` and dead intermediate slots on reserve; retries `cleanupOnWorker` while `pending` | Yes (`RecoveryStoreCore.kt`, `RecoveryAudioStore.kt`, `RecordingProtection.kt`) | Unit tests in `RecoverySlotReclamationTest` + `RecoveryLifecycleFixesTest` + `RecoveryStorageDeviceTest` |
| Admit-then-reserve `RecoverySpeechClient` + `AudioHistoryRecovery` | `SettingsActivity` / `HistoryViewModel` / `AudioHistoryRecovery` | Burns nonce before `wanted()`/`admitTake`; leaks corrupt `context` | Preserves `SEALED` on pre-admission skip; persists `ATTEMPT_RESERVED` before bind; reclaims dead intermediate/corrupt slots | Yes (`AudioHistoryRecovery.kt`, `RecoverySpeechClient.kt`) | Unit tests in `RecoveryLifecycleFixesTest` |
| `RecoveryAudioPrefix.read` sizing | `RecoveryAudioStore.ReplayInputLease` -> `AsrService` (`asr/**` untouched) | Always allocates `19.2 MB` | Allocates `<= fileBytesHint` or exact chunked PCM bytes | Yes (`RecoveryAudioPrefix.kt`, `RecoveryStoreFiles.kt`, `RecoveryStoreCore.kt`) | `RecoveryAudioPrefixTest` |
| `ProtectedHistoryDeletion.deleteAll` read-only census & unbricking | `HistoryViewModel.deleteAllHistory` | Throws `HistoryDeletionUnavailable` on `QUARANTINED`/empty incomplete/`NOT_ISSUED`/`CREATE_MAY_HAVE_RUN` | Clears Room + `RescuedWords` + tombstones cleanly while failing closed on unreadable replayable stores | Yes (`ProtectedHistoryDeletion.kt`, `RecoveryStoreCore.kt`) | Unit tests in `RecoveryLifecycleFixesTest` |

---

## 7. MANDATORY — failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| Transient `Busy` on `cleanupOnWorker` | `:audio` or `:asr` still holds audio/ASR locks | `RecordingProtection.finish` | Ordinary delivery/cancel proceeds without false error | `TERMINAL` in ledger; stays in `pending` | `retryClosedOnWorker()` & `reserveOnWorker()` |
| Skip/preemption before `ModelSwapGate.admitTake` | `wanted()`/`gate.idle`/`transportDrained` false | `AudioHistoryRecovery.Pass.replay` | Recovery yields cleanly to dictation/navigation | Remains `SEALED` (`attempt == null`), audio preserved, no `:asr` bind | Next foreground/History open |
| `:asr` or main crash in `RESERVED`/`ATTEMPT_RESERVED`/`NATIVE_CONSUMED`/`TEXT_PENDING` | Process kill mid-arm/replay | `reserveOnWorker`, `Pass.run`, `requestCleanup` | Silent cleanup; next take (even direct bubble take) stays protected | Reclaimed once all 3 locks free (`slot = null`) | Automatic on reserve/pass/cleanup |
| Missing/zero-byte/truncated `context` on `SEALED` slot | Torn write / missing file | `AudioHistoryRecovery.Pass.replay` | Silent cleanup; no claim poisoning | `MALFORMED` -> `NO_REPLAY` -> cleaned (`slot = null`) | Immediate in same process |
| `QUARANTINED` or positively empty incomplete root on `Delete all` | Rogue alias or crash before first ledger | `HistoryViewModel.deleteAllHistory` | History clears cleanly | Room + `RescuedWords` cleared; `deleted_takes` updated; store metadata/quarantine preserved | Immediate success |
| `Busy`, `IO_UNAVAILABLE`, or unreadable ledger/unindexed data files on `Delete all` | Transient IO/lock or unreadable possible audio | `HistoryViewModel.deleteAllHistory` | Existing `"Couldn't delete history. Please try again."` banner | Room unchanged (rollback); zero lost tombstones | User retry |

---

## 8. MANDATORY — caller-visible signals audit

- `RecordingProtection.finish()` return (`Deferred<Boolean>`): `awaitConfirmedEnding()` reads this to decide whether to show `TakeNotices.DISCARD_UNCONFIRMED`. Separating `confirmed` (`markTerminalOnWorker` succeeded or `STALE_IDENTITY`) from `cleanedUp` (`cleanupOnWorker` succeeded or `STALE_IDENTITY`) prevents transient audio-claim `Busy` during drain from flashing a false unconfirmed-discard warning while keeping the entry in `pending` for physical slot cleanup.
- `AudioHistoryRecovery.authenticatedRefs()`: populated only after `contextOnWorker()` succeeds and removed in `finally`, so `ProtectedHistoryDeletion` recognizes active replay takes.
- `RecoveryStoreFiles.readContext()`: missing, zero-byte/out-of-bounds, confirmed early-EOF, and trailing-byte reads throw `MALFORMED` rather than `IO_UNAVAILABLE`, so `RecoveryFileClaim.poisonOnWorker()` triggers only on real I/O or close failures.

---

## 9. MANDATORY — fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| `replay()` skipped before admission | `wanted() && gate.idle && transportDrained` | `AudioHistoryRecovery` + `ModelSwapGate` + `RecoverySpeechClient` | Main-thread ownership of UI epoch, swap gate, and transport drain | `admit` returns `true` and `live.get()` holds | Keep `SEALED`, skip `reserveAttemptOnWorker` and bind | `Pass.replay` |
| Orphan reclamation safety | `ownerNames(slot)` file locks | `RecoveryFileClaim` | Kernel `FileLock` spans main/`:audio`/`:asr` processes | All 3 locks acquired | Defer (`Busy`) | `RecoveryStoreCore` / `AudioHistoryRecovery` |
| `deleteAll()` store census | `snapshotForDeletionOnWorker()` + `authenticateTakeOnWorker()` | `RecoveryStore` | Proves readable ledger, absent root, or empty incomplete root | Complete census (or positively empty root) | Throw `HistoryDeletionUnavailable()` (rollback Room) | `ProtectedHistoryDeletion` |

---

## 10. File-by-file changes

- `app/src/main/java/com/envi/wispr/recovery/RecoveryStoreFiles.kt`: return `RecoveryAudioInput` (stream + `sizeBytes`) from `openAudioInput`; add `hasAnyDataFiles()`; classify missing/size-invalid/early-EOF/trailing-byte `readContext` as `MALFORMED`.
- `app/src/main/java/com/envi/wispr/recovery/RecoveryAudioPrefix.kt`: replace unconditional `19.2 MB` allocation with `fileBytesHint`-bounded allocation when present and chunked exact-size accumulation when `fileBytesHint == null`, zeroing transient buffers.
- `app/src/main/java/com/envi/wispr/recovery/RecoveryStoreCore.kt` & `app/src/main/java/com/envi/wispr/recovery/RecoveryAudioStore.kt`: extract `RecoveryStore` + `RecoveryStoreCore` + `RecoveryStoreBackend` + `AndroidRecoveryStoreBackend` with zero test seams on `RecoveryAudioStore(context)`; implement `reclaimOrphanOnWorker`, bounded orphan+terminal reclamation inside `reserveOnWorker`, `snapshotForDeletionOnWorker()`, and `RecoveryFrameException` -> `MALFORMED`/`CRYPTO_UNAVAILABLE` mapping.
- `app/src/main/java/com/envi/wispr/ui/RecoverySpeechClient.kt`: extract `RecoverySpeechTransport` with `admit(wanted)` + `bind(replay)` while preserving `start(wanted)`.
- `app/src/main/java/com/envi/wispr/history/AudioHistoryRecovery.kt`: accept `RecoveryStore` + test seams (defaulting to production); run `admit` -> `reserveAttemptOnWorker` -> `bind`; reclaim dead `RESERVED`/`ATTEMPT_RESERVED`/`NATIVE_CONSUMED`/`TEXT_PENDING` orphans in `Pass.run()` and `requestCleanup()`; mark permanently corrupt `context`/lost-key failures `NO_REPLAY`.
- `app/src/main/java/com/envi/wispr/ui/RecordingProtection.kt`: accept `RecoveryStore` (defaulting to `RecoveryAudioStore(context)`); retain entry in `pending` until `cleanupOnWorker` returns `Ready` or `STALE_IDENTITY`.
- `app/src/main/java/com/envi/wispr/history/ProtectedHistoryDeletion.kt`: accept `RecoveryStore` (defaulting to `RecoveryAudioStore(context)`); keep preflight read-only via `snapshotForDeletionOnWorker()`, clear Room + `RescuedWords` across `QUARANTINED`/empty-incomplete/`NOT_ISSUED`/`CREATE_MAY_HAVE_RUN`/corrupt-keyless slots while failing closed on unreadable replayable stores, and dispose slots only in `committed()`.
- `app/src/recoveryQualificationApp/java/com/envi/wispr/recovery/RecoveryQualificationPeer.kt` & `app/src/recoveryQualification/java/com/envi/wispr/recovery/RecoveryStorageDeviceTest.kt`: add `RESERVE_ONLY` peer action and peer-held intermediate orphan refusal -> peer kill -> `reserveOnWorker` reuse test case (`hIntermediateOrphanRespectsLivePeerLockAndReclaimsSlotAfterPeerDeath`).
- `app/src/test/java/com/envi/wispr/recovery/RecoveryAudioPrefixTest.kt`: add P2-2 unit tests verifying non-`19.2 MB` allocation on short/empty streams and bounded file-hint reads.
- `app/src/test/java/com/envi/wispr/recovery/JvmRecoveryStoreBackend.kt`, `app/src/test/java/com/envi/wispr/recovery/RecoverySlotReclamationTest.kt`, and `app/src/test/java/com/envi/wispr/history/RecoveryLifecycleFixesTest.kt`: deterministic JVM unit tests using real `RecoveryStoreCore` + temp files + real AES-256-GCM keys covering every P1-2 sub-case including first-take `reserveOnWorker` reclamation, zero-byte/truncated `context` reuse without process restart, `admit`-before-`reserveAttemptOnWorker` preservation, `RecordingProtection.finish()` `Busy` retention, and `ProtectedHistoryDeletion.deleteAll()` across allowed + fail-closed cases.

---

## 11. Testing

1. **Class of every new test:** Product Outcome — when any of these fail, the user loses crash-audio protection across consecutive takes or on their first post-crash dictation (`CAPACITY`), loses unplayed crash audio on preempted/skipped recovery (`NO_REPLAY`), hits unrecoverable History `Delete all` failures or loses deletion guarantees, or experiences unnecessary `19.2 MB` memory spikes during crash recovery.
2. **What revert would turn it red?** Reverting any individual fix (removing `reclaimOrphanOnWorker`, reverting `reserveOnWorker` reclamation, moving `reserveAttemptOnWorker` above `admit`, removing `MALFORMED` classification in `readContext`, restoring premature `pending.remove` in `RecordingProtection.finish`, restoring `QUARANTINED`/empty-incomplete throws or removing fail-closed unreadable checks in `ProtectedHistoryDeletion`, or restoring `ByteArray(RecordingLimits.MAX_AUDIO_BYTES.toInt())` in `RecoveryAudioPrefix.read`) fails the corresponding deterministic unit test.
3. **What is deliberately NOT tested, and why?** Live execution of `RecoveryStorageDeviceTest` (`-PrecoveryQualification=true` nondebug release pair requiring `recoveryProbeNonce` and a fresh disposable install) is compiled and R8-packaged locally rather than executed on the shared emulator in this PR (per `#132` sprint routing; documented in §13b).

### 11.1 Hardware UAT spec

Not required (`Hardware UAT: N` per coordinator `#132` — pure recovery/storage logic + unit tests off the live heart path; `@release-r8-verifier` performs Phase 3 strict validation and Release/R8 verification, and `-PrecoveryQualification=true` release and androidTest APKs are built locally to prove `RecoveryStorageDeviceTest` compiles and shrinks cleanly).

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `RecoverySlotReclamationTest` | Product Outcome | Real `RecoveryStoreCore` reclaims `RESERVED`/`ATTEMPT_RESERVED`/`NATIVE_CONSUMED`/`TEXT_PENDING`/`TERMINAL` in `reserveOnWorker` + `reclaimOrphanOnWorker`, handles 0-byte/truncated `context` without poisoning, preserves `CREATE_MAY_HAVE_RUN` | Reverting `reclaimOrphanOnWorker`, `reserveOnWorker` cleanup, or `readContext` `MALFORMED` |
| `RecoveryLifecycleFixesTest` (replay + reclaim) | Product Outcome | Skipped/preempted `replay()` preserves `SEALED` audio with zero `:asr` bind; `ATTEMPT_RESERVED` precedes `bind` when admitted; dead intermediate & corrupt slots reclaim | Moving `reserveAttemptOnWorker` above `admit` or removing `reclaimIfOrphaned` |
| `RecoveryLifecycleFixesTest` (`RecordingProtection`) | Product Outcome | `finish()` retains `pending` when `cleanupOnWorker` returns `Busy`, still confirms `markTerminalOnWorker`, and `retryClosedOnWorker` clears on `Ready`/`STALE_IDENTITY` | Restoring premature `pending.remove` |
| `RecoveryLifecycleFixesTest` (`ProtectedHistoryDeletion`) | Product Outcome | `deleteAll()` succeeds on `QUARANTINED`, empty incomplete root, `NOT_ISSUED`, `CREATE_MAY_HAVE_RUN`, corrupt/keyless slots (tombstoning all IDs after commit), and fails closed when unreadable metadata/data could conceal replayable audio | Restoring `QUARANTINED` throw, mutating preflight, or dropping fail-closed unreadable check |
| `RecoveryAudioPrefixTest` (P2-2 rows) | Product Outcome | Short/empty inputs allocate `<= actual` bytes (never `19.2 MB`) while preserving multi-frame/torn-suffix behavior | Restoring unconditional `ByteArray(RecordingLimits.MAX_AUDIO_BYTES.toInt())` |
| `RecoveryStorageDeviceTest` (new intermediate-orphan case) | Product Outcome | Real `:audio` peer lock blocks reclamation while alive and `reserveOnWorker` reuses slot after confirmed peer kill | Reverting `reserveOnWorker` / `reclaimOrphanOnWorker` in `RecoveryAudioStore` |

---

## 12. Blast radius & rollback

- **Touched:** `recovery/` (`RecoveryAudioPrefix.kt`, `RecoveryStoreFiles.kt`, `RecoveryStoreCore.kt`, `RecoveryAudioStore.kt`), `history/` (`AudioHistoryRecovery.kt`, `ProtectedHistoryDeletion.kt`), `ui/` (`RecordingProtection.kt`, `RecoverySpeechClient.kt`), `src/recoveryQualificationApp/.../RecoveryQualificationPeer.kt`, `src/recoveryQualification/.../RecoveryStorageDeviceTest.kt`, and unit tests + this plan doc.
- **Deliberately NOT touched:** `TranscriptDao.kt`, `TranscriptRepository.kt` (owned by PR #702), `asr/**` (owned by `fix-asr-resilience`), `audio/**`, `paste/**`, `polish/**`, Room schema/migrations.
- **Rollback:** Revert the PR commit(s) on `fix/recovery-slot-reclamation` (`git revert <sha>`); no ledger format, database schema, or AIDL ABI changed.

---

## 13. Ship criteria specific to THIS change

**Target:** `0` unrecoverable slot leaks across crashed intermediate phases (`RESERVED`/`ATTEMPT_RESERVED`/`NATIVE_CONSUMED`/`TEXT_PENDING`) including on the 1st `reserveOnWorker` after restart, `0` attempt-nonce burns on skipped pre-admission `replay()`, `0` dropped `pending` entries on `Busy` `finish()`, `0` `HistoryDeletionUnavailable` failures on `QUARANTINED`/empty-incomplete/`NOT_ISSUED`/`CREATE_MAY_HAVE_RUN` `deleteAll()` (while failing closed on unreadable replayable stores), and short-clip `RecoveryAudioPrefix.read()` allocation `<= fileBytes` (`< 19,200,000` bytes) | Verify: `scripts/measure-tests.sh`

- [ ] All P1-2 sub-cases and P2-2 pass deterministic JVM unit tests (`scripts/measure-tests.sh` reports `failures=0 errors=0 skipped=0`).
- [ ] `:app:compileDebugAndroidTestKotlin`, `-PrecoveryQualification=true :app:assembleRelease :app:assembleReleaseAndroidTest`, `scripts/check-visibility.py`, and `scripts/check-cited-symbols.py --base origin/main` pass cleanly.
- [ ] Codex Plan Review (`PROCEED-AS-PLANNED`) and Codex Code Review (`VERDICT: CLEAN - no blocking findings`, verified via `codex-verdict --require-clean --require-committed`) pass cleanly.
- [ ] `@release-r8-verifier` confirms Phase 3 (`check-validation.sh --strict`) and Release/R8 PASS.

## 13b. Known limits

- Live multi-process `RecoveryStorageDeviceTest` (`-PrecoveryQualification=true` release instrumentation requiring `recoveryProbeNonce` and a fresh disposable app install) is compiled and R8-packaged in this PR rather than executed on the shared emulator (per `#132` sprint routing); real `:audio` peer kill + slot reuse execution remains queued for the combined release qualification pass.

## 14. Open questions

None.

## 15. Related

- Verified audit findings P1-2 and P2-2 in `/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/12/20261226-123823-android-5h-swarm-sprint-ac86/audit/speech-recovery-audit.md`.
- Parent feature plan: `docs/feature-requests/issue-43-2026-11-06-protected-crash-recovery.md` (`PAR-086`, `#43`, `#288`).
- Cross-platform catalog: `crash-audio-recovery`.
- Parallel sprint boundaries: PR #702 (`TranscriptDao.kt` / `TranscriptRepository.kt`), `fix-asr-resilience` (`asr/**` / `vad/**`).
