# Fix: Transactional `keepRescuedWords` on `TranscriptDao` — 2026-12-26

No GitHub issue (verified audit finding P1-2 from `privacy-app-audit.md`, 2026-12-26; follows `#288` and `#43`). Tier: MEDIUM (dictation History durability and concurrent Room transaction contract; zero Room schema change). Status: APPROVED (founder autopilot 2026-12-26). Codex: PROCEED-AS-PLANNED, round 2.

Evidence folder (outside repo): `/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/12/20261226-123823-android-5h-swarm-sprint-ac86/fix-history-race/`. Code read at `origin/main` `1d96cc53`.

Consolidation: one site. All transactional read-check-write mutations on `TranscriptEntity` and `DeletedTake` belong on `TranscriptDao` (`deleteForGood`, `discardTakeForGood`, `deleteAllForGood`, `deleteAllForGoodWithSnapshot`, `insertUnlessDeleted`, `saveRecovered`, `recoverStaleReadyRowsReturningIds`). `TranscriptRepository.keepRescuedWords` was the sole remaining non-transactional read-then-write mutation living in `TranscriptRepository`; moving its transaction body into `TranscriptDao.keepRescuedWords` and reusing the existing `updateRecovered` DAO method (matching `saveRecovered`) consolidates the rescue-write invariant on one owner without adding any new SQL method or touching any out-of-scope test double.

## Preface — Lane + Hardware UAT declaration

**Lane:** Code

**PAR rows closed:** none (reliability and data-integrity fix for existing `#288` rescued-words recovery on Android; does not alter user-visible parity contract).

**Hardware UAT:** Y (emulator). History is a limb rather than the audio/ASR/insertion heart path, and this change modifies Room `@Transaction` execution (`TranscriptDao.kt` / `TranscriptRepository.kt`) with zero Room schema bump. Success on the Android 17 emulator (`EnviousWispr_Android_17`, verified by `@uat-verifier`): real-Room instrumentation tests (`TranscriptRepositoryTest`) prove that the stale-read overwrite interleaving, already-committed preservation, and concurrent discard/tombstone checks pass on real SQLite, and a baseline dictation into Google Messages commits cleanly and lands in History with `STATUS_COMPLETED` / `COMMITTED`.

## Preface — User Rubric

1. **Who is this user in this moment?** Priya Ramachandran (staff SWE) dictating quick Slack replies and GitHub comments on her Android phone while switching between apps, after a busy stretch where storage I/O briefly slowed down History writes past 1 second. Thirty seconds ago she finished dictating a reply that pasted cleanly into Slack; thirty seconds from now she opens History to copy an earlier note or check her recent dictations.
2. **Why would they want this?** "The app pasted my reply into Slack just fine, why does History mark it as failed/interrupted, offer an Insert button that could paste it twice, and wipe out what I originally said?"
3. **How would they invoke it?** Reactive/automatic — they never invoke rescue directly. `HistoryRecoveryCoordinator.recover()` runs automatically when they open History or start the next take.
4. **What app are they in?** Slack, GitHub, Notion (Priya, Aaron); Gmail and Outlook (Diana, Elena); Messages and WhatsApp (Meera, Frank); notes and documents (Marcus). History records dictations from every app.
5. **What is their natural input?** "Let's ship the hotfix after lunch and tag the release." · "Can you pick up milk on the way back?" · "Patient declined follow-up imaging today." · "Update the sprint board before three." · "Check the webhook signature before retrying."
6. **What does success feel like?** Invisible reliability: a dictation that already pasted stays cleanly completed in History with its original raw text, polish metadata, and timings intact; a dictation whose History save truly failed is still rescued once into its blank draft or a new row; a deleted take stays deleted forever.
7. **What does wrong-not-broken look like?** A cleanly delivered dictation flips to failed/interrupted in History, loses its original raw text, shows a spurious re-insert button that invites accidental double-pasting, and stops counting toward Play review eligibility (`deliveredCreatedAtMs`) — or a take the user deleted resurfaces into a lingering draft row.
8. **What would a power user hack around this to get?** Manually delete broken-looking duplicate/failed History cards or stop trusting History as a record of delivered dictations.
9. **What level of control would they want?** Zero user-facing settings or prompts — atomic database integrity is an unconditional baseline expectation.

### Cross-persona check

- **Priya, Aaron, Diana:** High dictation volume with quick app switches makes slow-queue overlap with `HistoryRecoveryCoordinator` most likely; they also rely on History being accurate and never prompting duplicate pastes.
- **Dr. Elena Vasquez:** Demands that deleting a dictation (or Delete all) guarantees the words never come back — closing the missing `isTakeDeleted` tombstone check on `existing != null` directly protects her privacy contract.
- **Marcus:** Cares that `originalText` and polish facts are never clobbered by rescue text.
- **Meera, Frank:** Want History to "just work" without confusing failed badges on messages that already sent.
- **Tension:** None — every persona agrees that committed dictations must never be downgraded and deleted takes must never be resurrected, while genuine lost saves must still be rescued.

---

## 0. TL;DR

`TranscriptRepository.keepRescuedWords` currently performs a non-transactional `findByTakeId` followed by an unconditional `dao.finalize` (`WHERE id = :id`) and skips `isTakeDeleted` when `existing != null`. When `HistoryWriteQueue` stalls past `RescuedWords`'s 1-second `trackingBoundMs`, `HistoryRecoveryCoordinator` can read an unfinalized draft (`finalText == ""`), race `HistoryWriteQueue`'s `finalize` + `finalizeInsertionOutcome(COMPLETED, COMMITTED)`, and overwrite the committed dictation with `STATUS_INSERTION_INTERRUPTED` / `INSERTION_FAILED` while clobbering `originalText`. This MEDIUM fix moves `keepRescuedWords` into a single Room `@Transaction` method on `TranscriptDao` (matching `saveRecovered`), checks `isTakeDeleted(takeId)` first, keeps `existing.finalText.isNotBlank()`, updates a blank row in-transaction via `updateRecovered(existing.copy(...))` (preserving non-rescue columns and falling back to `existing.speechEngine` when `speechEngine == null`), and keeps `insertUnlessDeleted` when absent. Zero Room schema changes and zero edits outside `history/`. Proved by a deterministic stale-read delegate trap on real Room in `TranscriptRepositoryTest`, JVM race/delegation/drift tests in `KeepRescuedWordsConcurrencyTest`, full `scripts/measure-tests.sh` green, and emulator verification.

## 1. Problem

Audit finding P1-2 (`privacy-app-audit.md`, 2026-12-26) verified a reproducible single-fault concurrency bug in `TranscriptRepository.keepRescuedWords` (`app/src/main/java/com/envi/wispr/history/TranscriptRepository.kt:125-169`):

1. Take `T` inserts a blank draft row (`id = 5`, `finalText = ""`, `status = STATUS_DRAFT`) via `HistoryWriteQueue`, finishes ASR/polish, writes `T.words` via `RescuedWords.keep` (starting `trackingBoundMs = 1_000L` ms from `HistorySaveObserver.HISTORY_SAVE_BOUND_MS`), and enqueues `repository.finalize(5, originalText = raw, finalText = polished, status = STATUS_SAVED_UNROUTED, ...)` followed by `repository.finalizeInsertionOutcome(5, STATUS_COMPLETED, InsertionResults.COMMITTED)` on `HistoryWriteQueue`.
2. Under slow flash storage or queued History writes (>1,000 ms), `RescuedWords.keep`'s timeout expires and removes `T` from `tracked` (`ui/RescuedWords.kt:107-113`), while `T.words` remains on disk until `SaveSlot` answers `Saved`.
3. Opening History or starting the next take triggers `HistoryRecoveryCoordinator.recover()` on the application IO scope (separate from `HistoryWriteQueue`), which calls `RescuedWords.recover(repository)` -> `TranscriptRepository.keepRescuedWords(T, polished, ...)`.
4. `keepRescuedWords` runs outside any Room transaction:
   - Line 126 calls `dao.findByTakeId(T)` and reads draft row `id = 5` (`finalText = ""`).
   - Before line 129 executes, `HistoryWriteQueue` commits `dao.finalize(5, ...)` and `dao.finalizeInsertionOutcome(5, STATUS_COMPLETED, InsertionResults.COMMITTED)`.
   - Line 129 calls `dao.finalize(id = 5, originalText = text, finalText = text, insertionResult = InsertionResults.INSERTION_FAILED, status = TranscriptEntity.STATUS_INSERTION_INTERRUPTED, interrupted = true, ...)` whose SQL (`TranscriptDao.kt:85-95`) has an unconditional `WHERE id = :id`.
5. Result:
   - The cleanly `COMPLETED` / `COMMITTED` row is overwritten to `STATUS_INSERTION_INTERRUPTED` / `INSERTION_FAILED` with `interrupted = true`.
   - `originalText` is clobbered with `finalText`, and `polishEngine`/`polishLatencyMs`/`durationMs`/`polishReason`/`polishStatus`/`polishContext`/`captureDevice`/`snippetWordSpacing` are overwritten with stale draft-snapshot values.
   - If `finalize` landed before `keepRescuedWords` and `finalizeInsertionOutcome` lands after, `keepRescuedWords` flips `status` away from `STATUS_SAVED_UNROUTED` and `insertionResult` away from `"pending"`, causing `finalizeInsertionOutcome`'s conditional `WHERE` to match 0 rows and silently drop insertion outcome and telemetry.
   - `TranscriptDao.deliveredCreatedAtMs` stops counting the delivered dictation.
   - Separately, on the `existing != null` branch (`TranscriptRepository.kt:127-149`), `keepRescuedWords` never checks `isTakeDeleted(takeId)`, so a tombstone already present for a deleted take is ignored if a blank draft row is seen.

## 2. Goals & non-goals

### 2.1 Goals

- G1. `keepRescuedWords` decides tombstone status (`isTakeDeleted`), existing-row state (`findByTakeId`), and blank-row update or guarded insert atomically inside ONE Room `@Transaction` on `TranscriptDao` (matching `saveRecovered`).
- G2. Updating a blank row inside that write transaction reuses `updateRecovered(existing.copy(...))`, mutating only rescue-owned fields (`originalText`, `finalText`, `speechEngine = speechEngine ?: existing.speechEngine`, `insertionResult`, `stateChangedAtMs`, `snippetWordSpacing`, `status`, `interrupted`) while preserving every other column from `existing` and avoiding any new DAO SQL query or fake-DAO interface churn.
- G3. `isTakeDeleted(takeId)` is checked BEFORE inspecting `existing` so a deleted take's tombstone always wins on both `existing != null` and `existing == null` paths.
- G4. Zero Room schema version change (`EnviousWisprDatabase` remains version 13; `app/schemas/` unchanged) and zero changes to `keepRescuedWords`'s public Kotlin signature or return contract on `TranscriptRepository`.
- G5. A deterministic stale-read trap test on real Room (`TranscriptRepositoryTest`) plus JVM race, tombstone, field-preservation, and delegation/drift tests (`KeepRescuedWordsConcurrencyTest`) prove the bug fails red on revert and passes green with the fix.

### 2.2 Non-goals

- Changing `ui/RescuedWords.kt`, `ui/SessionFinalizer.kt`, `ui/DictationSessionCoordinator.kt`, `paste/`, `cleanup/`, `casing/`, `about/`, or any test double outside `history/` (`DictationSessionRig.kt`, `InsertionOutcomeRecorderTest.kt`, `HistoryWriteQueueTest.kt`).
- Modifying `EnviousWisprDatabase` schema or migrations.
- Modifying `TranscriptDao.finalize` (still used by `SessionFinalizer` and `TranscriptRouteDaoTest` to upgrade a draft or rescue row with full publication metadata).
- Adding user-visible UI copy, notifications, or telemetry events.

## 2.5 Grounding brief — MANDATORY before §3

### 1. Trace producer → owner → consumer, end to end

Command run:
```bash
/usr/bin/grep -rn -E "keepRescuedWords|saveRecovered|finalize\(|rowIdForTake" app/src/main/
```

Trace:
1. **Producer (rescue write-ahead):** `SessionFinalizer.enqueueSave` (`app/src/main/java/com/envi/wispr/ui/SessionFinalizer.kt:339`) calls `rescuedWords.keep(takeId, publication.finalText, saved, publication.snippetWordSpacing, SpeechEngine.ofHistoryName(publication.speechEngine))` before enqueueing `"finalize"` on `HistoryWriteQueue`.
2. **Concurrent live writer (History queue):** On `HistoryWriteQueue`'s single IO worker (`app/src/main/java/com/envi/wispr/history/HistoryWriteQueue.kt:67-80`), `SessionFinalizer.enqueueSave` (`ui/SessionFinalizer.kt:345-366`) calls `repository.finalize(existingId, ...)` (which calls `dao.finalize` with `WHERE id = :id`), followed by `InsertionOutcomeRecorder.record` (`paste/InsertionOutcomeRecorder.kt:121`) or `SessionFinalizer.keepOnClipboard`/`keepInHistoryOnly` (`ui/SessionFinalizer.kt:533, 583`) calling `repository.finalizeInsertionOutcome(...)` (guarded `WHERE id = :id AND status IN ('ready_for_insertion', 'saved_unrouted') AND insertionResult = 'pending'`).
3. **Concurrent recovery caller:** After `trackingBoundMs` (1,000 ms) removes `takeId` from `RescuedWords.tracked` (`ui/RescuedWords.kt:107-113`), `HistoryRecoveryCoordinator.recover()` (`history/HistoryRecoveryCoordinator.kt:112`) calls `rescuedWords.recover(repository)` (`ui/RescuedWords.kt:246-306`) on the application IO scope (independent of `HistoryWriteQueue`).
4. **Target write owner:** `RescuedWords.recover` (`ui/RescuedWords.kt:292`) calls `repository.keepRescuedWords(takeId, text, createdAtMs, snippetWordSpacing, engine?.historyName)` (`history/TranscriptRepository.kt:125-169`).
5. **Concurrent delete writers:** `ProtectedHistoryDeletion.delete` / `deleteAll` (`history/ProtectedHistoryDeletion.kt:21-40`) and `HistoryWriteQueue.discardTakeForGood` (`history/HistoryWriteQueue.kt:90-92`) run `TranscriptDao.deleteForGood`, `deleteAllForGood`, `deleteAllForGoodWithSnapshot`, and `discardTakeForGood` (all `@Transaction`).
6. **Downstream consumers:**
   - `RescuedWords.recover` (`ui/RescuedWords.kt:299-304`): deletes `$takeId.words` and records `RescueOutcome.KEPT` iff `keepRescuedWords` returns `true`; retains file if `false` or exception.
   - `TranscriptDao.observeAll` -> `HistoryViewModel` / `HistoryScreen`: displays `finalText`, `originalText`, `status`, `insertionResult`, `interrupted`, and History re-insert controls.
   - `TranscriptDao.deliveredCreatedAtMs` (`history/TranscriptDao.kt:52-57`): counts rows where `status = 'completed' AND interrupted = 0 AND insertionResult IN ('committed', 'pasted')`.

### 2. Find the existing authority before proposing one

`TranscriptDao` (`app/src/main/java/com/envi/wispr/history/TranscriptDao.kt`) already owns every transactional database invariant for `transcripts` and `deleted_takes`, AND already exposes `updateRecovered` (`TranscriptDao.kt:21-22`) for in-transaction row replacement:
- `updateRecovered` (`TranscriptDao.kt:21-22`, `@Update(onConflict = OnConflictStrategy.ABORT)`)
- `deleteForGood` (`TranscriptDao.kt:195-199`, `@Transaction`)
- `discardTakeForGood` (`TranscriptDao.kt:202-206`, `@Transaction`)
- `saveRecovered` (`TranscriptDao.kt:209-224`, `@Transaction` — the exact precedent for tombstone check + existing-row check + `updateRecovered` / `insertUnlessDeleted` in one transaction)
- `deleteAllForGood` (`TranscriptDao.kt:230-233`, `@Transaction`)
- `deleteAllForGoodWithSnapshot` (`TranscriptDao.kt:236-243`, `@Transaction`)
- `insertUnlessDeleted` (`TranscriptDao.kt:246-251`, `@Transaction`)
- `recoverStaleReadyRowsReturningIds` (`TranscriptDao.kt:253-258`, `@Transaction`)

**Sibling-method audit of ALL methods in `TranscriptRepository.kt` and `TranscriptDao.kt` (enumerating the full non-transactional read-then-write class):**
- `observeAll`, `deliveredCreatedAtMs`, `isTakeDeleted`, `hasSavedWords`, `rowIdForTake`: single read-only queries (no write).
- `setKept`, `deleteById`, `deleteWordlessRows`, `updateStatus`, `markRecoveredInsertion`, `markRecoveryUnverified`, `finalize`, `promoteUnroutedToReady`, `finalizeInsertionOutcome`, `recoverStaleDrafts`, `recoverStaleProcessingRows`, `recoverStaleUnroutedRows`: single atomic SQL statements (`promoteUnroutedToReady`, `finalizeInsertionOutcome`, and the `recoverStale*` queries are each conditional on source status).
- `insert` (`insertUnlessDeleted`), `delete` (`deleteForGood`), `deleteAll` (`deleteAllForGood`), `deleteAllWithSnapshot` (`deleteAllForGoodWithSnapshot`), `discardTakeForGood`, `saveRecovered`, `recoverStaleReadyRowsReturningIds`: already `@Transaction` on `TranscriptDao`.
- `recoverStaleOpenRows` (`TranscriptRepository.kt:194-198`): 4 intentionally ordered conditional status transitions (`draft` -> `processing` -> `saved_unrouted` -> `ready_for_insertion`), pinned by `HistoryNeverHoldsTheWordsTest.recoveryScansDraftsThenNeutralThenReady`.
- **`keepRescuedWords` (`TranscriptRepository.kt:125-169`):** THE ONLY non-transactional read-then-write method in `TranscriptRepository.kt` / `TranscriptDao.kt`.
- *(Out-of-scope note)* `SessionFinalizer.kt:345-366` calls `rowIdForTake(takeId)` then `finalize`/`insertSavedTranscript` on the no-draft path; `SessionFinalizer.kt` is outside file ownership and is documented in §13b Known limits.

**All implementations of `TranscriptDao` across the repo** (found via `/usr/bin/grep -rn "TranscriptDao" app/src/`):
1. Room KSP generated `TranscriptDao_Impl` (external) (from `app/src/main/java/com/envi/wispr/history/TranscriptDao.kt`)
2. `DictationSessionRig.FakeTranscriptDao` (`app/src/test/java/com/envi/wispr/ui/DictationSessionRig.kt:1057`) — already implements `updateRecovered` (`rows.replace(transcript.id, transcript)`) and inherits interface `@Transaction` bodies cleanly.
3. `HistoryWriteQueueTest.RecordingDao` (`app/src/test/java/com/envi/wispr/history/HistoryWriteQueueTest.kt:30`) — already implements `updateRecovered`.
4. `InsertionOutcomeRecorderTest.OutcomeDao` (`app/src/test/java/com/envi/wispr/paste/InsertionOutcomeRecorderTest.kt:30`) — already implements `updateRecovered`.
5. Anonymous Kotlin delegate `object : TranscriptDao by rig.dao` (`app/src/test/java/com/envi/wispr/ui/HistoryNeverHoldsTheWordsTest.kt:378`).

Because `keepRescuedWords` is a Kotlin interface default `@Transaction` method reusing existing `updateRecovered` and `insertUnlessDeleted`, NONE of the existing test doubles need any edits.

### 3. Read prior attempts and live direction

- `docs/feature-requests/issue-288-2026-09-24-words-never-lost.md`: Established `RescuedWords`, unique `takeId` index, `DeletedTake` tombstones, and transactional `deleteForGood` / `deleteAllForGood` / `insertUnlessDeleted`. Round 3 & 4 closed deleted-take resurrection on inserts, leaving `keepRescuedWords`'s `existing != null` branch non-transactional and unguarded.
- `docs/feature-requests/issue-43-2026-11-06-protected-crash-recovery.md`: Added `TranscriptDao.saveRecovered` inside `@Transaction` with tombstone check first, existing-row check second, and `insertUnlessDeleted` / `updateRecovered` third.
- `docs/feature-requests/issue-346-2026-09-24-recovery-owner.md`: Consolidated recovery into `HistoryRecoveryCoordinator`, bounded by `RESCUE_RECOVERY_BOUND_MS = 5_000L` and running concurrently with `HistoryWriteQueue`.
- Settled decisions preserved: `RescuedWords` remains application-owned outside `HistoryWriteQueue` (so a stalled queue never blocks rescue); `SessionFinalizer.finalize` remains authoritative to upgrade a rescued row if rescue committed before `SessionFinalizer` ran; Room schema stays at v13.

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

- **Process boundary:** All `TranscriptDao` writers (`HistoryWriteQueue`, `HistoryRecoveryCoordinator`, `ProtectedHistoryDeletion`, `HistoryViewModel`) run in the main app process against one `EnviousWisprDatabase` instance (Room WAL mode).
- **Concurrency & SQLite transaction isolation boundary:** `HistoryWriteQueue` serializes per-take writes against each other, but `HistoryRecoveryCoordinator.recover()` and `ProtectedHistoryDeletion` run on separate `Dispatchers.IO` coroutines. Verified via `javap -c` on `room-runtime-android:2.8.4` (`performInTransactionSuspending` (external)): Room `@Transaction` runs with `SQLiteTransactionType.IMMEDIATE` (external) (and `RoomDatabase.beginTransaction()` (external) in compat mode), acquiring SQLite's write lock BEFORE `isTakeDeleted` and `findByTakeId` execute, so no concurrent writer can modify or delete `existing` between `findByTakeId` and `updateRecovered`.
- **Nested `@Transaction`:** `keepRescuedWords` (`@Transaction`) calls `insertUnlessDeleted` (`@Transaction`), matching `saveRecovered` (`TranscriptDao.kt:216`) and keeping `FakeTranscriptDao.beforeGuardedInsert` wired for `HistoryRecoveryCoordinatorTest.aStalledRescuePassNeverHoldsANewTakesWords`.
- **`originalText` check trap:** Unlike `saveRecovered`, `keepRescuedWords` MUST check `existing.finalText.isNotBlank()` only (not `originalText`), because `RescuedWordsTest.rescuedWordsNameTheEngineThatRan` (`ui/RescuedWordsTest.kt:283`) explicitly clears only `finalText = ""` on an existing row to simulate a blank draft with a different draft engine; every real finalized row in production has non-blank `finalText`.
- **Validation & annotation-retention boundary:** Verified via `javap -v` on `room-common` that `@Transaction` and `@Query` carry `RetentionPolicy.CLASS`, not `RUNTIME`. Runtime reflection cannot read `@Transaction`, and a simultaneous-start thread race alone can spuriously pass against the old buggy code depending on scheduling. Therefore: (a) real-Room `TranscriptRepositoryTest` uses a test-only `TranscriptDao` delegate over real Room that deterministically traps any non-transactional `findByTakeId` stale read and commits authoritative `finalize` + `finalizeInsertionOutcome(COMPLETED, COMMITTED)` before releasing it, proving red-on-revert and green-with-fix; (b) `KeepRescuedWordsConcurrencyTest` runs the same stale-read delegate trap + multi-threaded races on JVM plus a source drift guard pinning `@Transaction` on `TranscriptDao.keepRescuedWords` and `isTakeDeleted` before `findByTakeId`.

### 5. Prove the high-risk premises

| Premise | Evidence |
|---|---|
| `TranscriptRepository.keepRescuedWords` is non-transactional and calls unconditional `dao.finalize` | `TranscriptRepository.kt:125-149` calls `dao.findByTakeId(takeId)` then `dao.finalize(...)`; `TranscriptDao.kt:85-95` has `WHERE id = :id` with no `finalText` predicate. |
| `TranscriptRepository.keepRescuedWords` skips `isTakeDeleted` when `existing != null` | `TranscriptRepository.kt:126-149` checks `if (existing != null)` before reaching `insert(...)` (line 151), which is the only site checking `isTakeDeleted`. |
| Room 2.8.4 `@Transaction` acquires an `IMMEDIATE` (external) write lock before the first read | `javap -c` on `room-runtime-android:2.8.4` `performInTransactionSuspending` (external) confirms `SQLiteTransactionType.IMMEDIATE` (external) / `RoomDatabase.beginTransaction()` (external). |
| Every real draft row starts with `finalText = ""`, and every real finalized/recovered row has non-blank `finalText` | `/usr/bin/grep -rn -A 15 "TranscriptEntity(" app/src/main/` confirms all 4 producers: `TakeHistory.insertDraft` (`SessionFinalizer.kt:69`: `finalText = ""`), `SessionFinalizer.insertSavedTranscript` (`SessionFinalizer.kt:494`: non-blank publication), `AudioHistoryRecovery` (`AudioHistoryRecovery.kt:159`: `final.text.ifBlank { result.rawText }` after `if (result.rawText.isBlank()) return`), `RecoveryWordsCodec` (`RecoveryWordsCodec.kt:100`: rejects `row.finalText.isBlank()`). |
| `HistoryRecoveryCoordinatorTest` depends on `keepRescuedWords` routing `existing == null` through `insertUnlessDeleted` | `HistoryRecoveryCoordinatorTest.kt:120` sets `dao.beforeGuardedInsert = { stalled.await() }` which hooks `FakeTranscriptDao.insertUnlessDeleted` (`DictationSessionRig.kt:1100-1103`). |
| `RescuedWordsTest` expects `finalText = ""` alone to qualify for rescue fill even when `originalText` is non-empty | `RescuedWordsTest.kt:283` mutates `dao.rows[row.id] = row.copy(finalText = "", speechEngine = "Cohere Small")` and asserts `store.recover(repository) == 1` updates `speechEngine`. |
| `@Transaction` and `@Query` use `RetentionPolicy.CLASS` | `javap -v` on `room-common` jar printed `RetentionPolicy.CLASS` for both `androidx.room.Transaction` and `androidx.room.Query`. |
| All legal serializations of `keepRescuedWords` racing `finalize` + `finalizeInsertionOutcome(COMPLETED, COMMITTED)` converge to the exact same committed row | (1) Rescue first -> `SessionFinalizer.finalize` overwrites with authoritative publication (`STATUS_SAVED_UNROUTED`, `pending`, raw `originalText`) -> `finalizeInsertionOutcome` commits `STATUS_COMPLETED`/`COMMITTED`. (2) `finalize` first -> `keepRescuedWords` sees `finalText.isNotBlank()`, no-ops -> `finalizeInsertionOutcome` commits `STATUS_COMPLETED`/`COMMITTED`. (3) `finalize` + `finalizeInsertionOutcome` first -> `keepRescuedWords` sees `finalText.isNotBlank()`, no-ops. |

## 3. Design

1. **Add `@Transaction suspend fun keepRescuedWords(...)` on `TranscriptDao` (`app/src/main/java/com/envi/wispr/history/TranscriptDao.kt`, beside `saveRecovered`):**
   ```kotlin
   /**
    * Writes a take's rescued words into History (#288) in one database transaction: tombstone check,
    * existing-row lookup, and blank-row update or insert cannot interleave with concurrent
    * finalization or deletion. Returns true when the rescue is no longer needed (History holds the
    * words or the user deleted the take).
    */
   @Transaction
   suspend fun keepRescuedWords(
       takeId: String,
       text: String,
       createdAtMs: Long,
       stateChangedAtMs: Long,
       snippetWordSpacing: Boolean?,
       speechEngine: String?,
   ): Boolean {
       if (isTakeDeleted(takeId)) return true
       val existing = findByTakeId(takeId)
       if (existing != null) {
           if (existing.finalText.isNotBlank()) return true
           return updateRecovered(
               existing.copy(
                   originalText = text,
                   finalText = text,
                   // The draft names the engine asked for; the rescue names the one that ran (#644).
                   speechEngine = speechEngine ?: existing.speechEngine,
                   insertionResult = InsertionResults.INSERTION_FAILED,
                   stateChangedAtMs = stateChangedAtMs,
                   snippetWordSpacing = snippetWordSpacing,
                   status = TranscriptEntity.STATUS_INSERTION_INTERRUPTED,
                   interrupted = true,
               ),
           ) == 1
       }
       // Never for a take the user deleted: insertUnlessDeleted returns 0 then, and the rescue is done all the same.
       insertUnlessDeleted(
           TranscriptEntity(
               originalText = text,
               finalText = text,
               snippetWordSpacing = snippetWordSpacing,
               createdAtMs = createdAtMs,
               durationMs = 0L,
               // A rescue written before it named its engine leaves that unknown (#644).
               speechEngine = speechEngine ?: PolishEngineLabels.NOT_RECORDED,
               polishEngine = PolishEngineLabels.NOT_RECORDED,
               polishLatencyMs = 0L,
               insertionResult = InsertionResults.INSERTION_FAILED,
               interrupted = true,
               status = TranscriptEntity.STATUS_INSERTION_INTERRUPTED,
               stateChangedAtMs = stateChangedAtMs,
               takeId = takeId,
           ),
       )
       return true
   }
   ```
   - `isTakeDeleted(takeId)` runs first inside the `@Transaction` write lock, before reading `existing`, preventing writes into a blank draft for a deleted take.
   - Keeps `existing.finalText.isNotBlank()` so an existing finalized/recovered row is never overwritten and blank drafts (including whitespace-only edge cases) are handled consistently.
   - Reuses `updateRecovered(existing.copy(...))` (matching `saveRecovered` at `TranscriptDao.kt:219`), updating only the 8 rescue fields while preserving `id`, `createdAtMs`, `durationMs`, `polishEngine`, `polishLatencyMs`, `polishReason`, `polishStatus`, `polishContext`, `captureDevice`, `kept`, `recovered`, `takeId`, `liveAfterMs`, `asrMs`, `insertionMs`, `endToEndMs`, and recovery provenance fields, and falling back to `existing.speechEngine` when `speechEngine == null`.
   - Returns `== 1` on the existing blank-row path (`true` when the in-transaction update wrote 1 row; `false` fail-closed otherwise).
   - `existing == null` delegates to `insertUnlessDeleted` with `stateChangedAtMs = stateChangedAtMs`, matching `saveRecovered` and preserving `beforeGuardedInsert` in `HistoryRecoveryCoordinatorTest`.

2. **Simplify `TranscriptRepository.keepRescuedWords` (`app/src/main/java/com/envi/wispr/history/TranscriptRepository.kt`):**
   Delegate directly to `dao.keepRescuedWords(takeId = takeId, text = text, createdAtMs = createdAtMs, stateChangedAtMs = clock(), snippetWordSpacing = snippetWordSpacing, speechEngine = speechEngine)`. Keep method signature and KDoc contract identical.

**Rejected alternatives:**
- *Add a new abstract `@Query` method (`WHERE id = :id AND finalText = ''`) on `TranscriptDao`:* Rejected after Plan Review Round 1 simplification — Room's `@Transaction` (`SQLiteTransactionType.IMMEDIATE`) already excludes concurrent writers between `findByTakeId` and `updateRecovered`, reusing `updateRecovered` matches `saveRecovered` directly, avoids SQL/Kotlin whitespace divergence, and eliminates 3 out-of-scope test-double edits (including `paste/InsertionOutcomeRecorderTest.kt` and `ui/DictationSessionRig.kt`).
- *Guard `TranscriptDao.finalize` with `AND finalText = ''`:* Rejected because `SessionFinalizer.enqueueSave` intentionally calls `repository.finalize` to upgrade a previously rescued row (`finalText != ''`) with authoritative `originalText`, polish metadata, timings, and `STATUS_SAVED_UNROUTED` (`SessionFinalizer.kt:344-362`).
- *Route `RescuedWords.recover` through `HistoryWriteQueue`:* Rejected because `HistoryWriteQueue` itself is the stalled/full component that `#288` rescues around (`ui/RescuedWords.kt:39`).

## 3b. Ownership justification

This will live on `TranscriptDao` (`@Transaction keepRescuedWords`, reusing `updateRecovered` and `insertUnlessDeleted`) because Room transactions are owned by the DAO (already the home of `saveRecovered`, `deleteForGood`, `discardTakeForGood`, `deleteAllForGood`, and `insertUnlessDeleted`); the alternative was keeping read-then-write orchestration in `TranscriptRepository` or routing recovery through `HistoryWriteQueue`, but `TranscriptRepository` cannot execute an atomic Room transaction without exposing `RoomDatabase` and routing through `HistoryWriteQueue` defeats `#288`'s isolation from a stalled write queue.

## 4. Contract deltas

- `TranscriptDao.keepRescuedWords`: new `internal` `@Transaction` default method on `TranscriptDao` encapsulating tombstone check, blank-row rescue update (`updateRecovered`), and guarded insert (`insertUnlessDeleted`) in one Room write transaction. Returns `true` iff rescue is no longer needed (words are in History or take is deleted); `false` if `updateRecovered` does not update 1 row; throws on storage/SQL failure so `RescuedWords.recover` retains the file.
- `TranscriptRepository.keepRescuedWords`: signature and return contract unchanged; now delegates atomically to `TranscriptDao.keepRescuedWords` instead of executing non-transactional `findByTakeId` + `dao.finalize`.

## 5. End-to-end state and lifecycle audit

Enumerated against all 6 async edge-case classes (`code-design-rules.md` RULE: async-edge-case-enumeration):

- **Interrupted (coroutine cancellation / `RESCUE_RECOVERY_BOUND_MS` 5 s timeout):** `HistoryRecoveryCoordinator.runOnce` (`HistoryRecoveryCoordinator.kt:112`) cancels via `withTimeoutOrNull(rescueBoundMs)`. If cancelled before Room commits `@Transaction`, SQLite rolls back the transaction cleanly; `RescuedWords.recover` rethrows `CancellationException` (`RescuedWords.kt:294`) without deleting `$takeId.words`, so the next recovery retries safely.
- **Deleted (concurrent `deleteForGood` / `discardTakeForGood` / `deleteAllForGood` / `deleteAllForGoodWithSnapshot`):** All delete methods and `keepRescuedWords` are `@Transaction` on `TranscriptDao`. If delete commits first, `isTakeDeleted(takeId)` returns `true` at line 1 of `keepRescuedWords` (including when a blank draft somehow exists) and writes nothing. If `keepRescuedWords` commits first, the delete transaction deletes the row (`deleteForGood` by PK `id`, `discardTakeForGood` via `findByTakeId`, `deleteAllForGood*` via `deleteAll`) and records `DeletedTake(takeId)`. No resurrection in either order.
- **Mutated (concurrent `SessionFinalizer.finalize` + `finalizeInsertionOutcome` or `saveRecovered`):** Serialized by Room `@Transaction` (`SQLiteTransactionType.IMMEDIATE`). All three serializations of rescue vs `finalize` + `finalizeInsertionOutcome(COMPLETED, COMMITTED)` converge to the committed row (`originalText = raw`, `status = STATUS_COMPLETED`, `insertionResult = InsertionResults.COMMITTED`, `interrupted = false`, timings and polish facts preserved, counted by `deliveredCreatedAtMs`). If `saveRecovered` already wrote non-blank `finalText`, `keepRescuedWords` leaves it untouched and returns `true`.
- **Concurrent (two `keepRescuedWords` calls, or `keepRescuedWords` racing `recoverStaleDrafts`/`recoverStaleProcessingRows`):** `RescuedWords.recover` holds `RescuedWords.lock` mutex (`RescuedWords.kt:246`), serializing rescue calls. If `recoverStaleDrafts` or `recoverStaleProcessingRows` already marked a blank draft `STATUS_INTERRUPTED` (`finalText = ""`), `keepRescuedWords` still sees `finalText.isBlank()` and fills it with rescued words (`STATUS_INSERTION_INTERRUPTED`, `INSERTION_FAILED`).
- **Absent (no draft row exists):** When `findByTakeId` returns `null` and `!isTakeDeleted`, `insertUnlessDeleted` inserts one row with `stateChangedAtMs = clock()` inside the same transaction.
- **Stale (rescue file left behind after `trackingBoundMs` expired while `HistoryWriteQueue` succeeded later, or after process crash post-delete):** `keepRescuedWords` sees either `isTakeDeleted(takeId) == true` or `existing.finalText.isNotBlank() == true`, mutates nothing, and returns `true`, allowing `RescuedWords.recover` to delete the stale `.words` file.

## 6. Downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| `TranscriptRepository.keepRescuedWords` atomic `@Transaction` | `RescuedWords.recover` (`ui/RescuedWords.kt:292`) | Deletes `.words` file iff return is `true`; retains on `false` or exception | Identical; now deletes `.words` cleanly without clobbering committed rows or deleted-take drafts | No | `RescuedWordsTest`, `KeepRescuedWordsConcurrencyTest` |
| Atomic `TranscriptDao.keepRescuedWords` | `HistoryWriteQueue` / `SessionFinalizer` / `InsertionOutcomeRecorder` | Finalized/committed row could be clobbered to `INSERTION_FAILED` by racing rescue | Committed row and `originalText`/timings/polish metadata never clobbered; `finalizeInsertionOutcome` still wins `STATUS_SAVED_UNROUTED`/`pending` | No | `TranscriptRepositoryTest`, `KeepRescuedWordsConcurrencyTest` |
| Atomic `TranscriptDao.keepRescuedWords` | `TranscriptDao.deliveredCreatedAtMs` (Play review prompt `#611`) | Clobbered row dropped from delivered count | Delivered dictations retain `STATUS_COMPLETED`, `interrupted = false`, `COMMITTED`/`PASTED` and remain counted | No | `TranscriptRepositoryTest`, `KeepRescuedWordsConcurrencyTest` |
| Default method on `TranscriptDao` reusing `updateRecovered` | Test doubles (`FakeTranscriptDao`, `RecordingDao`, `OutcomeDao`) | Already implement `updateRecovered` and `insertUnlessDeleted` | Inherit default `keepRescuedWords` unchanged | No | `./gradlew :app:testDebugUnitTest` |

## 7. Failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| SQLite I/O or disk-full error inside `@Transaction` | `TranscriptDao.keepRescuedWords` | `RescuedWords.recover` | Nothing (silent background recovery; log warns by exception class only, no words) | Transaction rolled back; existing row unchanged; `.words` file kept on disk | Next `HistoryRecoveryCoordinator.recover()` (History open or next take) |
| Recovery cut off at `RESCUE_RECOVERY_BOUND_MS` (5 s) | `HistoryRecoveryCoordinator.runOnce` | `HistoryViewModel` / `DictationSessionCoordinator` | Nothing (bounded so new takes are never blocked) | Uncommitted transaction rolled back; `.words` file kept | Next recovery pass |
| Concurrent `SessionFinalizer.finalize` + `COMMITTED` wins race | `HistoryWriteQueue` | `RescuedWords.recover` | Clean completed History card with original raw text and no spurious Insert button | `STATUS_COMPLETED`, `COMMITTED`, `interrupted = false`, raw `originalText` + polish facts + timings preserved; `.words` file deleted | None needed (`true`) |
| Concurrent `deleteForGood` / `discardTakeForGood` / `deleteAllForGood` wins race | `ProtectedHistoryDeletion` / `HistoryWriteQueue` | `RescuedWords.recover` | Deleted take stays absent from History | `DeletedTake(takeId)` persisted; zero row in `transcripts`; `.words` file deleted | None needed (`true`) |
| `updateRecovered` returns `0` unexpectedly | `TranscriptDao.keepRescuedWords` | `RescuedWords.recover` | Nothing immediate; file retained for retry | `.words` file retained on disk (`false`) | Next recovery pass |

## 8. Caller-visible signals audit

- `TranscriptRepository.keepRescuedWords` return `Boolean`: `true` signals "rescue is settled (words in History OR take deleted by user) — safe to delete `.words` file"; `false` signals "rescue did not settle — keep `.words` file for retry". Unchanged.
- `TranscriptEntity.finalText`: blank string signals an unfinalized draft eligible for rescue fill; any non-blank string signals saved words that rescue must never overwrite.
- `DeletedTake(takeId)` in `deleted_takes`: presence signals permanent user deletion; now consulted unconditionally before `findByTakeId` inside `keepRescuedWords`.
- `TranscriptEntity.status` (`STATUS_INSERTION_INTERRUPTED` vs `STATUS_COMPLETED` / `STATUS_SAVED_UNROUTED`), `insertionResult` (`INSERTION_FAILED` vs `COMMITTED` / `"pending"`), `interrupted`: read by `HistoryScreen` (re-insert button eligibility) and `deliveredCreatedAtMs` (Play rating count); no longer clobbered on committed takes.
- `speechEngine: String?` parameter: `null` signals "rescue file predates `#644` engine field — preserve `existing.speechEngine` (or `PolishEngineLabels.NOT_RECORDED` when inserting)"; non-null signals "engine that ran — override draft's requested engine".

## 9. Fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Take deleted before or while rescue runs | `isTakeDeleted(takeId)` | `deleted_takes` table in Room (inside same `@Transaction`) | Durable user-delete tombstone written atomically with delete (`#288`) | `true` -> return `true` without writing | Proceed to `findByTakeId` | `RescuedWords.recover` |
| Row already finalized before rescue runs | `existing.finalText.isNotBlank()` | `transcripts` table in Room (inside same `@Transaction`) | Durable History row keyed by unique `takeId` | `true` -> return `true` without mutating | Update blank draft via `updateRecovered` | `RescuedWords.recover` |
| Existing blank draft with `speechEngine == null` | `speechEngine ?: existing.speechEngine` | In-transaction `existing` snapshot | Draft recorded requested engine when `#644` rescue field absent | Non-null `existing.speechEngine` | N/A (`speechEngine` is non-null) | `HistoryScreen` |
| Absent row with `speechEngine == null` | `speechEngine ?: PolishEngineLabels.NOT_RECORDED` | Constant in `PolishEngineLabels` | Established `#644` sentinel for unknown engine | Exact constant | N/A | `HistoryScreen` |

## 10. File-by-file changes

Production files (2 files, ~48 lines net):
- `app/src/main/java/com/envi/wispr/history/TranscriptDao.kt` — add `@Transaction suspend fun keepRescuedWords(...)` (beside `saveRecovered`) checking `isTakeDeleted(takeId)` first, preserving non-blank `finalText`, reusing `updateRecovered(existing.copy(...))` for blank drafts, and calling `insertUnlessDeleted(...)` when absent.
- `app/src/main/java/com/envi/wispr/history/TranscriptRepository.kt` — delegate `keepRescuedWords` directly to `dao.keepRescuedWords(..., stateChangedAtMs = clock(), ...)`.

Test & plan files (strictly inside `history/` and `docs/feature-requests/`):
- `app/src/test/java/com/envi/wispr/history/KeepRescuedWordsConcurrencyTest.kt` (proposed) — JVM stale-read delegate trap, concurrent multi-threaded race tests, tombstone-on-blank-draft test, field-preservation / engine-fallback test, and delegation + `@Transaction` drift guard.
- `app/src/androidTest/java/com/envi/wispr/history/TranscriptRepositoryTest.kt` — real-Room test-only DAO delegate stale-read trap test (for both racing commit and already-committed row, asserting raw `originalText`, polish facts, timings, `STATUS_COMPLETED`/`COMMITTED`, and `deliveredCreatedAtMs`), plus real-Room tombstone-on-blank-draft, concurrent `discardTakeForGood`, and blank-draft field-preservation tests.
- `docs/feature-requests/fix-2026-12-26-history-rescue-race.md` — this plan.

## 11. Testing

1. **Class of every new test:**
   - **Product Outcome:**
     - Real-Room `TranscriptRepositoryTest`:
       1. `rescuedWordsNeverClobberAConcurrentlyCommittedDictation` (test-only `TranscriptDao` delegate over real Room: traps any non-transactional `findByTakeId` stale blank-draft read, commits authoritative `finalize` + `finalizeInsertionOutcome(STATUS_COMPLETED, COMMITTED)` asserting `== 1`, then releases the stale read; with the fixed code, rescue delegates directly to `realDao.keepRescuedWords` inside Room's `@Transaction`, finishes first, and the live writes commit on top; also covers an already-committed row and verifies `originalText`, polish facts, timings, `STATUS_COMPLETED`/`COMMITTED`, `interrupted == false`, and `deliveredCreatedAtMs`!).
       2. `tombstoneBlocksRescuedWordsOnExistingBlankDraftAndConcurrentDiscard` (real Room: verifies existing `DeletedTake` blocks rescue fill on an existing blank draft, and concurrent `keepRescuedWords` vs `discardTakeForGood` over bounded `CountDownLatch`/`CompletableDeferred` never resurrects words).
       3. `blankDraftRescuePreservesExistingRowFactsAndEngineFallback` (real Room: verifies `updateRecovered(existing.copy(...))` preserves `kept`, `captureDevice`, `liveAfterMs`, `durationMs`, `polishEngine`, `createdAtMs`, and `speechEngine` when rescue passes `null`, while overriding `speechEngine` when non-null).
     - JVM `KeepRescuedWordsConcurrencyTest`:
       1. `staleReadDelegateTrapNeverClobbersAConcurrentlyCommittedDictation` (same delegate trap against a mutex-serialized `TransactionalFakeDao` + already-committed check + multi-threaded `Dispatchers.IO` race, proving `STATUS_COMPLETED`, `COMMITTED`, raw `originalText`, polish facts, timings, and `deliveredCreatedAtMs` survive).
       2. `tombstoneBlocksRescuedWordsEvenWhenBlankDraftExistsAndConcurrentDeleteNeverResurrects` (verifies tombstone-before-existing on blank draft and concurrent `deleteForGood`/`discardTakeForGood` never resurrect).
       3. `blankDraftRescuePreservesExistingRowFactsAndEngineFallback` (verifies non-rescue column preservation, engine fallback/override, and `stateChangedAtMs = clock()` on both draft-fill and no-row insert).
   - **Drift Guard:**
     - `KeepRescuedWordsConcurrencyTest.repositoryKeepRescuedWordsDelegatesToDaoTransaction` — verifies via a recording `TranscriptDao` delegate that `TranscriptRepository.keepRescuedWords` calls `TranscriptDao.keepRescuedWords` once (never calling `findByTakeId` or `finalize` directly), and verifies `TranscriptDao.kt` keeps `@Transaction` on `suspend fun keepRescuedWords(` with `isTakeDeleted(takeId)` before `findByTakeId(takeId)`.
2. **What revert would turn it red?**
   - Restoring the original non-transactional `TranscriptRepository.keepRescuedWords` (`dao.findByTakeId` + `dao.finalize`) turns BOTH `TranscriptRepositoryTest.rescuedWordsNeverClobberAConcurrentlyCommittedDictation` (real Room) AND `KeepRescuedWordsConcurrencyTest.staleReadDelegateTrapNeverClobbersAConcurrentlyCommittedDictation` (JVM) deterministically RED (recorded via actual revert receipt!).
   - Removing `if (isTakeDeleted(takeId)) return true` before `findByTakeId` turns the tombstone-on-blank-draft tests (real Room and JVM) and the drift guard RED.
   - Removing `@Transaction` from `TranscriptDao.keepRescuedWords` turns the drift guard RED.
3. **What is deliberately NOT tested, and why?**
   - Room schema migration test is not modified because `EnviousWisprDatabase` schema version 13 is completely unchanged (`EnviousWisprDatabaseMigrationTest` stays untouched and green).
   - Physical S26 hardware dictation is not required here because History persistence is a limb tested on real Android SQLite via `androidTest` on `EnviousWispr_Android_17` by `@uat-verifier`, and the audio/ASR/insertion heart path is untouched.

### 11.1 Hardware UAT spec

- **Subsystem:** limb (History persistence & recovery).
- **Recipe:** Run `connectedDebugAndroidTest` (or `am instrument`) on `EnviousWispr_Android_17` (`WISPR_SERIAL=emulator-5554`) targeting `com.envi.wispr.history.TranscriptRepositoryTest` (and `TranscriptRouteDaoTest`), plus one baseline `dictate_emulator` smoke check via `wispr_eyes.py` into Google Messages confirming normal History persistence.
- **Expected observation:** All instrumented tests in `TranscriptRepositoryTest` and `TranscriptRouteDaoTest` pass with fresh XML timestamp (`failures="0"`, `errors="0"`, `skipped="0"`), and smoke dictation commits into Google Messages with clean History row.
- **Phone state to restore afterwards:** Restore emulator settings via `wispr_eyes.py` on `WISPR_SERIAL` only (never `--all-devices`).

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `TranscriptRepositoryTest.rescuedWordsNeverClobberAConcurrentlyCommittedDictation` | Product Outcome | Real-Room delegate stale-read trap + already-committed row preserve `STATUS_COMPLETED`, `COMMITTED`, raw `originalText`, polish facts, timings, and `deliveredCreatedAtMs` | Restoring original non-transactional `TranscriptRepository.keepRescuedWords` |
| `TranscriptRepositoryTest.tombstoneBlocksRescuedWordsOnExistingBlankDraftAndConcurrentDiscard` | Product Outcome | Real-Room `DeletedTake` blocks blank-draft fill and concurrent `discardTakeForGood` leaves zero resurrected rows | Removing `isTakeDeleted` before `findByTakeId` or removing `@Transaction` |
| `TranscriptRepositoryTest.blankDraftRescuePreservesExistingRowFactsAndEngineFallback` | Product Outcome | Real-Room `updateRecovered(existing.copy(...))` keeps non-rescue columns and handles `speechEngine = null` vs non-null | Dropping `existing.copy(...)` field preservation |
| `KeepRescuedWordsConcurrencyTest.staleReadDelegateTrapNeverClobbersAConcurrentlyCommittedDictation` | Product Outcome | JVM deterministic stale-read trap + concurrent race preserve committed row and `deliveredCreatedAtMs` | Restoring original non-transactional `TranscriptRepository.keepRescuedWords` |
| `KeepRescuedWordsConcurrencyTest.tombstoneBlocksRescuedWordsEvenWhenBlankDraftExistsAndConcurrentDeleteNeverResurrects` | Product Outcome | JVM tombstone-on-draft and concurrent delete/discard race leave zero resurrected words | Removing `isTakeDeleted` before `findByTakeId` |
| `KeepRescuedWordsConcurrencyTest.blankDraftRescuePreservesExistingRowFactsAndEngineFallback` | Product Outcome | JVM preservation of draft facts, engine fallback/override, and `stateChangedAtMs = clock()` | Breaking `existing.copy(...)` or `stateChangedAtMs` |
| `KeepRescuedWordsConcurrencyTest.repositoryKeepRescuedWordsDelegatesToDaoTransaction` | Drift Guard | `TranscriptRepository.keepRescuedWords` delegates directly to `TranscriptDao.keepRescuedWords`, which carries `@Transaction` and tombstone-first order | Removing `@Transaction`, reordering `isTakeDeleted`, or bypassing `dao.keepRescuedWords` |

## 12. Blast radius & rollback

- **Touched:** `app/src/main/java/com/envi/wispr/history/{TranscriptDao.kt,TranscriptRepository.kt}`, `app/src/test/java/com/envi/wispr/history/KeepRescuedWordsConcurrencyTest.kt` (proposed), `app/src/androidTest/java/com/envi/wispr/history/TranscriptRepositoryTest.kt`, and this plan.
- **Deliberately NOT touched:** `EnviousWisprDatabase.kt` / `app/schemas/` (schema v13 unchanged), `ui/RescuedWords.kt`, `ui/SessionFinalizer.kt`, `ui/DictationSessionCoordinator.kt`, `paste/`, `cleanup/`, `casing/`, `about/`, `models/`, `asr/`, `polish/`, and all test doubles outside `history/`.
- **Exact rollback:** Revert the PR commit (`git revert <sha>`); zero database migration or data format changes to unwind.

## 13. Ship criteria specific to THIS change

**Target:** Pass if stale-read delegate trap and concurrent races against `finalize` + `finalizeInsertionOutcome(COMPLETED, COMMITTED)` and `deleteForGood`/`discardTakeForGood` preserve 100% of committed rows, raw `originalText`, polish facts, timings, `deliveredCreatedAtMs`, and delete tombstones with 0 failures across `KeepRescuedWordsConcurrencyTest`, `TranscriptRepositoryTest`, and full `scripts/measure-tests.sh` | Verify: `scripts/measure-tests.sh && ./gradlew :app:testDebugUnitTest --tests 'com.envi.wispr.history.KeepRescuedWordsConcurrencyTest' --console=plain`

- [ ] A dictation whose History save lands past 1 second and races startup/History recovery keeps its `STATUS_COMPLETED` / `COMMITTED` state, raw `originalText`, polish facts, timings, and `deliveredCreatedAtMs` count.
- [ ] A take the user deleted stays deleted even if a blank draft row existed when rescue ran.
- [ ] Confirmed in JVM concurrency tests (`KeepRescuedWordsConcurrencyTest`) with verified revert-red receipt and in real SQLite instrumentation tests (`TranscriptRepositoryTest`) on `EnviousWispr_Android_17`.

## 13b. Known limits

- **No-draft `SessionFinalizer` upsert race (`ui/SessionFinalizer.kt:345-366`, out of scope):** If a take's initial draft insert failed (`draftId == 0L`), `SessionFinalizer.enqueueSave` reads `repository.rowIdForTake(takeId)` and then calls `insertSavedTranscript`. If `keepRescuedWords` inserts a row for `takeId` in that narrow gap, `insertSavedTranscript` hits the unique `takeId` index (`SQLiteConstraintException` (external)) and marks `SaveOutcome.Failed`, while the rescued words are already safely stored in History (no word loss, no clobbering of a committed row). Closing that window requires modifying `ui/SessionFinalizer.kt` (explicitly outside this fix's exclusive ownership) to perform an atomic upsert-or-finalize transaction; tracked as a potential low-priority follow-up rather than touched here.

## 14. Open questions

None.

## 15. Related

- Audit source: `/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/12/20261226-123823-android-5h-swarm-sprint-ac86/audit/privacy-app-audit.md` (Section P1-2)
- Precedent plans: `docs/feature-requests/issue-288-2026-09-24-words-never-lost.md`, `docs/feature-requests/issue-43-2026-11-06-protected-crash-recovery.md`, `docs/feature-requests/issue-346-2026-09-24-recovery-owner.md`
