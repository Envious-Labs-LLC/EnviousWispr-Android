# Model Delivery Terminal Notifications & Tight-Storage Coordination (F-06, F-09) - 2026-12-26

GitHub issue: none (native & onboarding audit findings F-06, F-09). Tier: LARGE. Status: APPROVED (founder autopilot 2026-12-26).

## Preface - Lane + Hardware UAT declaration

**Lane:** Code
mixed_pr: true

Detected lanes from `git diff --name-only $(git merge-base origin/fix/model-delivery-audit-fixes HEAD)..HEAD`:
- `Code` (`app/src/main/java/com/envi/wispr/models/ModelDelivery.kt`, `app/src/main/java/com/envi/wispr/models/ModelDeliveryNotification.kt`, `app/src/main/java/com/envi/wispr/models/ModelDeliveryWorker.kt`, `app/src/test/java/com/envi/wispr/models/ModelDeliveryNotificationTest.kt`, `app/src/test/java/com/envi/wispr/models/ModelDeliveryStoreTest.kt`, `app/src/test/java/com/envi/wispr/models/ModelDeliveryWorkerTest.kt`, `app/src/androidTest/java/com/envi/wispr/models/ModelDeliveryNotificationDeviceTest.kt`): obligations `tests`, `visibility`, `codex-review`, `hardware-uat`.
- `Docs/dev-tooling` (`docs/feature-requests/plan-2026-12-26-model-delivery-alerts-storage.md`): obligation `cited-symbols`.

**PAR rows closed:** none (reliability, notification survival, and tight-storage safety fixes on Android model delivery stacked on PR #705).

**Hardware UAT:** Y

On the Android emulator or phone:
1. **With `POST_NOTIFICATIONS` granted** (post-onboarding downloads such as Cohere Small, EG-1 Micro, updates, repairs, dictionary learning, or when permission is granted): the user starts a model download, backgrounds EnviousWispr, and verifies in the notification shade that terminal and paused outcomes (`READY`, `PAUSED` with `Resume` and `Cancel`, explicit `CANCELLED` even while blocked in a network read, `FAILED` / `"Not enough storage"`, `REPAIR_NEEDED`) persist at `statusId` (`notificationId + 50_000`) after WorkManager tears down the foreground worker, and clear on Resume, Cancel-of-paused, or Remove.
2. **Tight storage (~950 MB free) with both onboarding models missing** (including a fresh install where `POST_NOTIFICATIONS` is denied): the user starts setup, one model downloads and makes real progress under the serialized transfer mutex while the second reports `"not enough storage for ..."` before writing model bytes (recording actual starting and ending free space, never hitting 0 bytes free); returning to the Downloads screen shows the failure reason and Retry even when notification permission was not yet offered, and any mid-transfer `ENOSPC` (external) deletes `.part` files rather than leaving storage pinned full.

## Preface — User Rubric

1. **Who is this user in this moment?** **Meera Patel** (time-pressed parent on a tight-storage phone with ~950 MB free setting up EnviousWispr or adding an optional model) and **Priya Ramachandran** (staff SWE who already granted notifications during setup and later downloads Cohere Small, EG-1 Micro, or a model update while reading Slack).
2. **Why would they want this?** "Tell me in the notification shade when my model is ready, paused, cancelled, or ran out of space instead of silently disappearing when I switch apps, and do not let two setup downloads race each other to zero bytes free with broken partial files."
3. **How would they invoke it?** Reactive during onboarding setup ("You can use other apps while this downloads"), optional model download from Transcription or AI Polish, background updates, or tapping Pause/Resume/Cancel in the notification shade or in-app card.
4. **What app are they in?** Android's notification shade while in WhatsApp, Slack, Gmail, or Chrome, and EnviousWispr's Onboarding, Transcription, or AI Polish screens.
5. **What is their natural input?** Not a spoken transform; user actions are tapping "Get Started" or "Get & use", switching to another app during download, tapping "Pause", "Resume", or "Cancel" in the notification shade, or retrying after freeing phone storage.
6. **What does success feel like?** Switching back to Slack while a model downloads ends with a clear `"<Model> ready"` notification waiting in the shade (when notifications are permitted); pausing or cancelling shows an immediate persistent status card that survives worker exit and clears cleanly on Resume/Remove; on a tight-storage phone with ~950 MB free, one onboarding model finishes cleanly while the second stops before writing a single byte with a clear `"Not enough storage"` message (visible in-app even on a fresh install before the Permissions step, and in the notification shade whenever notifications are granted).
7. **What does wrong-not-broken look like?** The download technically finishes, pauses, cancels, or fails for storage in WorkManager, yet the notification disappears milliseconds after the worker ends so the user has no idea what happened; or two concurrent setup downloads chew through the last gigabyte until Android storage drops to 0 bytes and Room/DataStore writes start failing.
8. **What would a power user hack around this to get?** Repeatedly switching back into EnviousWispr to babysit download progress, or manually opening Android App Info to clear storage after a failed tight-disk onboarding left ~900 MB of orphaned `.part` files on disk.
9. **What level of control would they want?** Zero new settings. Terminal notifications must simply survive worker completion, clear cleanly on action, and serialize storage checks/writes so concurrent transfers never exhaust disk space.

### Cross-persona check

- **Meera Patel** and **Frank Chen** (tighter phone storage, multitasking during setup) gain the largest benefit: on ~950 MB free, one onboarding model completes instead of both racing to 0 bytes free, and mid-transfer `ENOSPC` (external) deletes `.part` files cleanly; on a fresh install before `OnboardingStage.PERMISSIONS` offers `POST_NOTIFICATIONS`, the in-app Downloads card still shows `"not enough storage for ..."` and Retry (offering notification opt-in earlier on `DOWNLOADS` is routed to the companion onboarding owner in §13b).
- **Priya Ramachandran** and **Aaron Wu** (notifications granted post-onboarding) gain reliable background Ready/Paused/Cancelled/Failed/Repair notifications across all models with accurate titles, no terminal spinners, and zero false `"Download cancelled"` alerts on brief Wi-Fi drops.
- **Dr. Elena Vasquez** (privacy-first) sees zero change to privacy boundaries (notifications remain strictly content-free model lifecycle statuses) and gets visible repair alerts if an integrity check fails in the background.
- **Marcus Weber** and **Diana Foster** see quieter, cleaner setup when switching apps without stale notifications lingering after resume or removal.

There is no persona conflict: every persona expects persistent terminal download alerts that clear on action and downloads that never exhaust device storage.

---

## 0. TL;DR

Fix P1 **F-06** and P2 **F-09** from `native-onboarding-audit.md` in one LARGE-tier PR stacked directly on PR #705 (`origin/fix/model-delivery-audit-fixes`), touching only `ModelDeliveryNotification.kt`, `ModelDeliveryWorker.kt`, `ModelDelivery.kt`, and their unit tests (zero edits to `OnboardingScreen.kt`, `OnboardingViewModel.kt`, or `OnboardingPolicy.kt`): (1) route all non-ongoing terminal and paused notifications (`READY`, `PAUSED`, `FAILED`, `REPAIR_NEEDED`, `CANCELLED`, including preflight and mid-transfer `DISK_FULL`) to a strictly disjoint non-foreground `statusId` (`notificationId(model) + 50_000`) while keeping ongoing foreground notifications (`DOWNLOADING`, `VERIFYING`, `STAGED`) on `notificationId(model)`, generalizing and retiring `pausedId` (removed) / `notifyPaused` (removed) / `clearPaused` (removed), posting explicit `CANCELLED` cards from `ModelDeliveryWorker.cancel` after WorkManager accepts cancellation of an active transfer (clearing on Cancel-of-paused and deleting worker-exit `CANCELLED` posting), guarding `onProgress` to ongoing states only, posting accurate titles/progress/actions, and clearing `statusId` on enqueue, foreground entry, remove, or dictionary Off; and (2) serialize model delivery's free-space check and file-writing phase (including legacy adoption copies) under one shared coroutine `Mutex` (`storageTransferMutex`, released strictly before waiting for idle admission) while keeping each model's unique work name and controls, plus cleaning up `.part` files (and empty staging when `verifiedBytes == 0L`) via `ModelTree.delete` on mid-transfer `DeliveryFailureReason.DISK_FULL` (`ENOSPC` (external)) in `ModelDeliveryStore.download`.

---

## 1. Problem

Both findings were verified by inspecting current `HEAD` (`11c7a506`, stacked on PR #705) and pinned `work-runtime-2.10.5`:

1. **F-06 (P1, terminal notifications vanish immediately; `DISK_FULL` emits nothing):**
   - `ModelDeliveryWorker.enterForeground` (`ModelDeliveryWorker.kt:362`) passes `ModelDeliveryNotification.notificationId(model)` into `setForeground(ForegroundInfo(...))`.
   - When `doWork()` returns `READY`, `PAUSED`, `CANCELLED`, `REPAIR_NEEDED`, or `FAILED` (`ModelDeliveryWorker.kt:115, 237, 247, 259, 260, 264, 268`), `ModelDeliveryNotification.notify(...)` posts to that same foreground `notificationId(model)` (`ModelDeliveryNotification.kt:104`).
   - WorkManager 2.10.5's `SystemForegroundDispatcher` (external) `onExecuted` (external) cancels the worker's foreground `notificationId(model)` as soon as `doWork()` returns, immediately deleting the terminal notification.
   - Only `ModelManifest.DICTIONARY` pauses used a separate non-foreground ID (`pausedId` (removed) = `notificationId(model) + 5_000`, `ModelDeliveryNotification.kt:115`), which still overlapped the hash-derived `notificationId` range (`43_000 + (hashCode and 0x7fff)` = `43_000..75_767`) and did not cover core models or non-paused terminal outcomes.
   - `ModelDeliveryWorker.pause` (`ModelDeliveryWorker.kt:752`) only posted a paused card for `DICTIONARY` models before cancelling WorkManager, and `ModelDeliveryWorker.cancel` (`ModelDeliveryWorker.kt:737`) relied on worker-exit posting for `CANCELLED`, which never runs if a transfer is blocked in `InputStream.read` (`ModelDelivery.kt:429-440`) or cancelled before reaching its exit branch.
   - When preflight fails with `DeliveryTransferOutcome.InsufficientStorage` (`ModelDeliveryWorker.kt:214-218`), `doWork()` never calls `ModelDeliveryNotification.notify(...)` at all, so users with notifications granted receive no `"Not enough storage"` alert. (Note: on a fresh install, `OnboardingPolicy.kt:410-415` keeps users on `OnboardingStage.DOWNLOADS` before `OnboardingStage.PERMISSIONS` offers optional `POST_NOTIFICATIONS`, so fresh-install users without permission rely on `OnboardingScreen.kt:184`'s in-app failure reason + Retry until the companion onboarding flow offers opt-in earlier; see §13b.)
   - Moving terminal notifications to a persistent non-foreground ID also exposes three secondary defects previously masked by WorkManager deleting the card:
     - `ModelDeliveryNotification.build` (`ModelDeliveryNotification.kt:76-85`) always sets title `"Downloading ${model.displayName}"`, shows an indeterminate spinner when `total <= 0`, and attaches a `"Cancel"` button to `FAILED`, `REPAIR_NEEDED`, and `CANCELLED`.
     - `ModelDeliveryWorker.doWork` `onProgress` (`ModelDeliveryWorker.kt:195`) and worker-exit `CANCELLED` (`ModelDeliveryWorker.kt:260`) would post a false persistent `"Download cancelled"` alert when WorkManager stops an `ACTIVE` worker for Wi-Fi loss or Doze.
     - `ModelDeliveryWorker.doWork` `RetryLater` (`ModelDeliveryWorker.kt:224`) calling a full `clear()` after `pause()` cancelled a `STAGED` worker would erase the `PAUSED` card that `pause()` just posted.

2. **F-09 (P2, concurrent onboarding downloads exhaust tight storage to 0 bytes and retain `.part` files):**
   - `OnboardingViewModel.startSetup` (`OnboardingViewModel.kt:143`) and `resumeDownloads` (`OnboardingViewModel.kt:151`) enqueue `ModelManifest.parakeet` (~667.8 MB) and `ModelManifest.s1` (~484.2 MB) concurrently as separate unique WorkManager jobs; `DictionaryConsent.verify` (`DictionaryConsent.kt:247`) and `ModelBootstrapApplication` (`enqueueBootstrap` legacy adoptions) likewise enqueue concurrent storage writers.
   - `runDeliveryPreflightAndTransfer` (`ModelDeliveryWorker.kt:821-831`) and `KEY_ADOPT_ONLY` (`ModelDeliveryWorker.kt:129-139`) run independent `StatFs` (external) checks with no serialization across concurrent writers. On ~850 to 1,150 MB free, both onboarding workers pass preflight independently (`~802 MB` and `~618 MB`) and download in parallel until storage hits 0 bytes (`ENOSPC` (external)).
   - `ModelDeliveryStore.download` (`ModelDelivery.kt:412-417`) catches `IOException` and retains `.part` files even when `DeliveryFailureReason.of(e) == DeliveryFailureReason.DISK_FULL`, leaving up to ~1 GB of partial files pinning the filesystem at 0 bytes free and reporting generic `"model download interrupted"`.

---

## 2. Goals & non-goals

### 2.1 Goals
- **F-06 (Disjoint non-foreground status ID):** Route all non-ongoing states (`READY`, `PAUSED`, `FAILED`, `REPAIR_NEEDED`, `CANCELLED`) to `statusId` = `notificationId(model) + 50_000` (strictly disjoint from `notificationId` in `43_000..75_767`), while keeping ongoing foreground states (`DOWNLOADING`, `VERIFYING`, `STAGED`) on `notificationId(model)`.
- **F-06 (Complete terminal alert coverage & explicit Cancel ownership):** Emit persistent status notifications on `statusId` for `READY`, `PAUSED` (from `pause()` and paused worker exit), `FAILED` (including preflight `InsufficientStorage` and mid-transfer `DISK_FULL` with `"Not enough storage for ${model.displayName}"`), and `REPAIR_NEEDED`. Post explicit `CANCELLED` cards from `ModelDeliveryWorker.cancel` immediately after WorkManager accepts cancellation of an active transfer (even when blocked in `InputStream.read`), clear `statusId` when Cancel is tapped on a paused card, and delete worker-exit posting of `CANCELLED` cards so Remove and WorkManager system stops leave zero `CANCELLED` card. Guard `onProgress` to `isOngoing(status.state)` only. Use state-specific titles, disable spinners on paused/terminal cards, omit `Cancel` on `READY`/`FAILED`/`REPAIR_NEEDED`/`CANCELLED`, and clear only `notificationId(model)` on `RetryLater`.
- **F-06 (Consolidation):** Retire `pausedId` (removed), `notifyPaused` (removed), and `clearPaused` (removed), consolidating all callers onto `statusId`, `notify`, `clearStatus`, `clearForeground`, and `clear`.
- **F-09 (Serialized storage check & file-writing mutex):** Serialize model delivery's free-space check and file-writing phase (both `runDeliveryPreflightAndTransfer` and `KEY_ADOPT_ONLY` legacy adoption copies) under one shared coroutine `Mutex` (`storageTransferMutex`), releasing it strictly BEFORE waiting for idle admission (`awaitIdleSwap`), while keeping each model's unique work name and controls untouched. At ~950 MB free with both onboarding models missing, one model downloads cleanly and the second fails `InsufficientStorage` before writing a single byte, while a model waiting for Wi-Fi never blocks a mobile-approved model that fits.
- **F-09 (`DISK_FULL` `.part` cleanup):** On mid-transfer `DeliveryFailureReason.DISK_FULL` (`ENOSPC` (external)) in `ModelDeliveryStore.download`, delete `.part` files via non-link-following `ModelTree.delete` (and delete empty staging when `verifiedBytes == 0L`), returning `DownloadStatus(FAILED, verifiedBytes, total, "not enough storage", DISK_FULL)` while keeping `.part` retention unchanged for `TRANSPORT` / non-storage interruptions.

### 2.2 Non-goals
- Do **not** edit `OnboardingScreen.kt`, `OnboardingViewModel.kt`, `OnboardingPolicy.kt`, `SettingsActivity.kt`, or any UI screen (owned by `fix-onboarding-flow` and `fix-entry-points`). Offering optional `POST_NOTIFICATIONS` on `OnboardingStage.DOWNLOADS` is recorded in §13b and routed to the onboarding owner.
- Do **not** change unique work names (`downloadWorkName(model)` / `adoptionWorkName(model)`) or chain onboarding models into one WorkManager chain (would break per-model observation, pause, cancel, and `reapplyNetwork`).
- Do **not** preallocate `.part` files with `StorageManager` (external) `allocateBytes` (external) (preallocation extends file length, breaking `.part.length()` HTTP Range resume offsets at `ModelDelivery.kt:350-362`).
- Do **not** delete valid resumable `.part` files on **preflight** `InsufficientStorage` or on `TRANSPORT` interruptions.
- Do **not** change `DeliveryFailureReason` wire names, telemetry schemas (`PostHogSchema`, `SentrySchema`), `ModelSwap.exclusive` lock order, or `STAGED` ongoing notification controls introduced in PR #705.

---

## 2.5 Grounding brief - MANDATORY before §3

### 1. Trace producer -> owner -> consumer, end to end

Commands run:
```bash
/usr/bin/grep -rn "ModelDeliveryNotification\|pausedId\|clearPaused\|notifyPaused\|enqueueSetup\|KIND_SETUP\|ModelManifest.ONBOARDING" app/src/main/ app/src/test/ app/src/androidTest/
/usr/bin/grep -rn "NotificationManager\|\.notify(\|NOTIFICATION_\|notificationId\|ModelDeliveryCancelReceiver" app/src/main/
/usr/bin/grep -rn "stagedBytes\|resumableBytes\|KEY_REASON\|KEY_STATE\|KEY_BYTES\|KEY_TOTAL\|not enough storage" app/src/
```

- **F-06 (Worker / BroadcastReceiver -> `ModelDeliveryNotification` -> `NotificationManager` (external)):**
  - All notification IDs across the app: `DictationNotificationController.NOTIFICATION_ID = 1001`, `POLISH_NOTIFICATION_ID = 1003` (`DictationNotificationController.kt:21, 25`); `RatingNotice.NOTIFICATION_ID = 1010` (`RatingNotice.kt:84`); `ModelDeliveryNotification.NOTIFICATION_BASE = 43_000` (`ModelDeliveryNotification.kt:22`), giving `notificationId(model)` in `43_000..75_767` (`ModelDeliveryNotification.kt:24-28`) and legacy `pausedId` (removed) = `notificationId(model) + 5_000` (`ModelDeliveryNotification.kt:115`).
  - Foreground registration: `ModelDeliveryWorker.enterForeground` (`ModelDeliveryWorker.kt:362-378`) binds `ForegroundInfo(ModelDeliveryNotification.notificationId(model), ...)` with `FOREGROUND_SERVICE_TYPE_DATA_SYNC`, falling back to `ModelDeliveryNotification.notify` on `SecurityException` / `IllegalStateException`.
  - All `ModelDeliveryNotification.notify` / `notifyPaused` (removed) call sites: `ModelDeliveryWorker.kt:115` (entry `PAUSED`), `195` (`onProgress`), `205` (`onStaged`), `237` (`READY`), `247` (`PAUSED`), `259` (`CANCELLED` while `PAUSED`), `260` (`CANCELLED`), `264` (`REPAIR_NEEDED`), `268` (`FAILED`), `374/376` (`enterForeground` fallback), `757` (`pause` dictionary-only), and `ModelDeliveryNotification.kt:189` (`ModelDeliveryCancelReceiver` error fallback).
  - All `ModelDeliveryNotification.clear` / `clearPaused` (removed) call sites: `ModelDeliveryWorker.kt:75` (`KEY_REMOVE`), `106` (`isVerified` fast path), `132` / `140` (`KEY_ADOPT_ONLY`), `169` (`KEY_WIFI_ONLY` retry), `211` (`LearningOffAtAdmission`), `220` (`CompleteSilently`), `224` (`RetryLater`), `634` (`enqueueDictionary`), `646` (`cancelCaptured`), `721` (`enqueueRemove`), `743` (`cancel` dictionary-only).
  - Missing notification site: `ModelDeliveryWorker.kt:214-218` (`DeliveryTransferOutcome.InsufficientStorage`) calls `reportDelivery` and returns `failure(...)` with zero `ModelDeliveryNotification.notify` call.
  - Action receiver: `ModelDeliveryCancelReceiver.onReceive` (`ModelDeliveryNotification.kt:168-198`) handles `ACTION_PAUSE`, `ACTION_RESUME`, `ACTION_CANCEL` via `goAsync()` + `ModelDeliveryWorker.launch`, passing `workId` from `EXTRA_WORK_ID` (`envi-transfer://$workId/$action`).
  - Fresh-install permission ordering: `OnboardingPolicy.kt:410-415` gates `OnboardingStage.PERMISSIONS` behind `readiness.setupModelsReady()`, and `OnboardingScreen.kt:184` renders `state?.reason` on the `DOWNLOADS` card when a download fails before permissions are offered.
- **F-09 (Concurrent writers -> `ModelDeliveryWorker` -> `ModelDeliveryStore`):**
  - Concurrent enqueue callers: `OnboardingViewModel.kt:143, 151` (`ModelManifest.ONBOARDING`), `DictionaryConsent.kt:247` (`DictionaryFiles.downloadsFor`), `ModelBootstrapApplication.kt:190-191` (`enqueueBootstrap` for `parakeet` + `s1`), plus manual downloads from Transcription / Polish.
  - Free-space check + write boundaries: `runDeliveryPreflightAndTransfer` (`ModelDeliveryWorker.kt:800-858`) and `KEY_ADOPT_ONLY` (`ModelDeliveryWorker.kt:126-143`, calling `store.adoptExisting` at `ModelDeliveryWorker.kt:136`).
  - Mid-transfer write catch: `ModelDeliveryStore.download` (`ModelDelivery.kt:412-417`) catches `IOException`, classifies via `DeliveryFailureReason.of(e)` (`DeliveryFailureReason.kt:42-46`, matching `"ENOSPC"` -> `DISK_FULL`), and currently keeps `activePartial` on disk with `"model download interrupted"`.
  - UI progress readers: `ModelCards.kt:131-153` and `OnboardingViewModel.kt:125-130` read `KEY_STATE`, `KEY_BYTES`, `KEY_TOTAL`, `KEY_REASON`, and `store.stagedBytes(model)`.

### 2. Find the existing authority before proposing one

- **Notification construction and dispatch:** `ModelDeliveryNotification` (`ModelDeliveryNotification.kt`) is the sole owner of model delivery notifications. We consolidate `pausedId` (removed), `notifyPaused` (removed), and `clearPaused` (removed) into `statusId`, `notify`, `clearStatus`, and `clearForeground`.
- **Transfer serialization:** Kotlin coroutines' `kotlinx.coroutines.sync.Mutex` (`Mutex` (external), already used in `DictionaryConsent.kt`) in `ModelDeliveryWorker.kt` serializes the free-space check and file-writing phase across all concurrent `ModelDeliveryWorker` instances in the main process without blocking threads and while staying cooperatively cancellable on Pause/Cancel/WorkManager stop (`RULE: grep-the-dependency-before-hand-rolling`).
- **Explicit Pause & Cancel notification authority:** `ModelDeliveryWorker.pause` and `ModelDeliveryWorker.cancel` already serialize under `synchronized(dictionarySubmissions)` and own committing `ModelDeliveryControlStore` + `WorkManager.cancelUniqueWork(...).result.get()`, making them the authoritative sites for posting `PAUSED` / `CANCELLED` (active transfer) or clearing `statusId` (paused transfer).
- **File deletion:** `ModelTree.delete` (`ModelTree.kt:21-43`) is the sole non-link-following deletion authority; reused directly for `.part` / empty-staging cleanup on `DISK_FULL`.
- **Consolidation:** `pausedId` (removed) / `notifyPaused` (removed) / `clearPaused` (removed) consolidate into `statusId` / `targetNotificationId` / `clearStatus`; worker-exit `CANCELLED` notification posting is deleted and consolidated into `ModelDeliveryWorker.cancel`; worker-exit terminal notification decisions (`READY`, `PAUSED`, `REPAIR_NEEDED`, `FAILED`, `InsufficientStorage`) consolidate into `terminalNotificationFor`; duplicated `128L * 1024L * 1024L` headroom constants consolidate into `STORAGE_HEADROOM_BYTES`.

### 3. Read prior attempts and live direction

- **PR #705 (`fix/model-delivery-audit-fixes`, `11c7a506`):** Added `reclaimQuarantines`, `admitVerifiedStaging`, `runDeliveryPreflightAndTransfer`, `awaitIdleSwap`, decimal `formatBytes`, `isOngoing` (with `STAGED = true`), `transferActionSpec` (preserving Pause + Cancel + `workId` on `STAGED`), and startup `reconcileLocked` gating on `ACTIVE`. Our changes stack cleanly on PR #705 and keep every invariant intact (including `ModelSwapGateTest`'s `count == 2` for `admission = { mutation -> gatedAdmission(model, controls, mutation) }` and `ModelDeliveryWorkerTest`'s single-hash staged-admission guarantee).
- **#574 self-learning dictionary reviews (r6 #5, r7 #4, r8 #3, r9 #3):**
  - r6 #5: A Pause that lands as a WorkManager cancellation keeps its Paused card and Resume action (`controls.read(model) == PAUSED`).
  - r7 #4: First identified WorkManager cancelling `notificationId(model)` on exit and introduced `pausedId` (removed) for dictionary pauses only. F-06 generalizes this proven pattern wholesale (`RULE: port-proven-patterns-wholesale`) to all models and all non-ongoing states with a collision-free `+ 50_000` offset.
  - r8 #3: Tapping Cancel on a paused dictionary card acts on its paused transfer and clears the paused card (`clearStatus`).
  - r9 #3: Dictionary Resume validates `isPausedTransfer` under `synchronized(dictionarySubmissions)`; awaiting `cancelUniqueWork(...).result.get()` in `pause()` ensures cancellation commits before releasing `dictionarySubmissions`.

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

- **Foreground notification ID vs non-foreground status ID (`SystemForegroundDispatcher` (external)):** Any call to `notify(notificationId(model))` immediately before `doWork()` returns is cancelled by WorkManager. Conversely, a non-foreground `statusId` is NEVER cancelled by WorkManager, so failing to clear `statusId` on resume/enqueue/foreground-entry/remove/cancel-of-paused leaks stale cards, and calling `clear()` (instead of `clearForeground`) on `RetryLater` or worker-exit `CANCELLED` would erase a card that `pause()` or `cancel()` just posted.
- **Fallback non-foreground progress notification (`enterForeground` catch):** When `setForeground` throws `SecurityException` or `IllegalStateException`, `enterForeground` falls back to `notify(notificationId(model))`. Because WorkManager did not register that ID with `SystemForegroundService` (external), `notify()` on any non-ongoing state also cancels `notificationId(model)` so no orphaned progress card lingers beside `statusId`.
- **Blocked socket read on explicit Cancel:** A worker blocked inside `HttpsRangeTransport` / `InputStream.read` (up to `readTimeout = 60_000`) may not reach `doWork()`'s return branch when `cancelUniqueWork` fires. Posting `CANCELLED` from `ModelDeliveryWorker.cancel` right after `cancelUniqueWork(...).result.get()` guarantees immediate user feedback even when the transfer is blocked in a read.
- **Mutex release before idle admission (`storageTransferMutex`):** A worker whose download ends `STAGED` can wait up to `IDLE_WAIT_MS` (10 min) in `awaitIdleSwap`. Releasing `storageTransferMutex` immediately after `download(...)` (and in `KEY_ADOPT_ONLY`, releasing after each `adoptExisting` call before `awaitIdleSwap` sleeps) guarantees an idle-waiting model never blocks another model's download.
- **Already-staged fast path skips `storageTransferMutex`:** When `store.hasVerifiedDownload(model)` is already true, zero new bytes will be written, so the worker skips acquiring `storageTransferMutex` and goes directly to admission/idle wait.
- **No sleeping inside `storageTransferMutex` during `settleInterruptedAdmission`:** `settleInterruptedAdmission(model, store)` can wait for idle dictation (`whenIdle`); calling it before `runDeliveryPreflightAndTransfer` ensures `beforeTransfer()` never sleeps while holding `storageTransferMutex`.
- **WorkManager `isStopped` vs explicit user Cancel:** Constraint loss (Wi-Fi drop, Doze, preemption) sets `isStopped == true` while `controls.read(model) == ACTIVE`. Both `onProgress` (`isOngoing` gate) and deleting worker-exit `CANCELLED` posting ensure system stops never emit a false `"Download cancelled"` card.
- **Stream close & symlink safety on `DISK_FULL` `.part` cleanup:** `FileOutputStream.use` and `response.stream.use` close both descriptors before `catch (e: IOException)` runs, and `cleanupPartialsOnDiskFull` uses non-link-following `ModelTree.delete`.

### 5. Prove the high-risk premises

- **Premise 1 (Disjointness of `notificationId` and `statusId`):** `notificationId(model)` = `43_000 + offset` where `offset` is `1`, `2`, or `(id.hashCode() and 0x7fff)` (`0..32_767`), so `notificationId(model)` is strictly in `[43_000, 75_767]`. Adding `STATUS_ID_OFFSET = 50_000` places `statusId` strictly in `[93_000, 125_767]`. Zero overlap is possible for any string `model.id`, and all other app notifications are `1001`, `1003`, `1010`.
- **Premise 2 (Every caller of `pausedId` (removed), `notifyPaused` (removed), `clearPaused` (removed) is inside `ModelDeliveryNotification.kt` and `ModelDeliveryWorker.kt`):** Verified by `/usr/bin/grep -rn "pausedId\|clearPaused\|notifyPaused" app/src/`: hits exist ONLY at `ModelDeliveryNotification.kt:115, 117, 120, 124, 125` and `ModelDeliveryWorker.kt:634, 646, 721, 743, 757`.
- **Premise 3 (All `ModelDeliveryWorker` instances share one main process):** `AndroidManifest.xml` declares no `android:process` on WorkManager's `SystemForegroundService` (external) or `ModelDeliveryWorker`, so all model delivery workers execute in the main app process where `storageTransferMutex` serializes every download and legacy adoption copy.
- **Premise 4 (`ModelDeliveryStore` keeps per-model `MODEL_OPERATION_LOCKS`):** Serializing at the `ModelDeliveryWorker` coroutine `Mutex` layer leaves `ModelDeliveryStore`'s per-model locks intact (`ModelDeliveryStoreTest.anotherModelCanFinishWhileOneTransferIsBlocked` continues to pass), and a Kotlin `Mutex` suspends cooperatively without holding any OS monitor or thread, cancelling cleanly on Pause/Cancel/WorkManager stop.
- **Premise 5 (`awaitIdleSwap` accepting `attempt: suspend () -> T?` is backward-compatible):** Every existing caller in `ModelDeliveryWorker.kt` and `ModelDeliveryWorkerTest.kt` passes a lambda literal, which is directly assignable to `suspend () -> T?` in Kotlin, allowing `KEY_ADOPT_ONLY` to release `storageTransferMutex` before every idle wait while keeping `ModelSwapGateTest`'s `admission = { mutation -> gatedAdmission(model, controls, mutation) }` count at `2`.

---

## 3. Design

### F-06: Non-Foreground Status Notifications & Complete Terminal Lifecycle

1. **`ModelDeliveryNotification.kt`:**
   - Add `private const val STATUS_ID_OFFSET = 50_000` and `fun statusId(model: ModelDescriptor): Int = notificationId(model) + STATUS_ID_OFFSET`.
   - Add `internal fun targetNotificationId(model: ModelDescriptor, state: DownloadState): Int = if (isOngoing(state)) notificationId(model) else statusId(model)`.
   - Add exhaustive `internal fun contentTitle(model: ModelDescriptor, state: DownloadState): String`:
     - `DOWNLOADING`, `VERIFYING`, `STAGED` -> `"Downloading ${model.displayName}"`
     - `PAUSED` -> `"${model.displayName} paused"`
     - `READY` -> `"${model.displayName} ready"`
     - `FAILED` -> `"${model.displayName} download failed"`
     - `REPAIR_NEEDED` -> `"${model.displayName} needs repair"`
     - `CANCELLED` -> `"${model.displayName} cancelled"`
   - Update exhaustive `contentText(bytes, total, state, reason)` so `PAUSED` with `total <= 0` renders `"Download paused"` (instead of `"Preparing download"`), keeping `DOWNLOADING` with `total <= 0` as `"Preparing download"` and all other states unchanged.
   - Add `internal data class NotificationProgress(val max: Int, val progress: Int, val indeterminate: Boolean)` and exhaustive `internal fun progressSpec(bytes: Long, total: Long, state: DownloadState): NotificationProgress`:
     - `DOWNLOADING`, `VERIFYING`, `STAGED` -> `NotificationProgress(boundedTotal, boundedBytes, total <= 0)`
     - `PAUSED` -> if `total > 0` `NotificationProgress(boundedTotal, boundedBytes, false)` else `NotificationProgress(0, 0, false)`
     - `READY`, `FAILED`, `REPAIR_NEEDED`, `CANCELLED` -> `NotificationProgress(0, 0, false)`
   - Add exhaustive `internal fun showCancelAction(state: DownloadState): Boolean`: `true` for `DOWNLOADING`, `VERIFYING`, `STAGED`, `PAUSED`; `false` for `READY`, `FAILED`, `REPAIR_NEEDED`, `CANCELLED`.
   - Update `build(...)`: use `contentTitle`, `progressSpec`, `showCancelAction`, `stat_sys_download_done` (external) for `READY` (else `stat_sys_download`), `CATEGORY_PROGRESS` when `isOngoing(state)` else `CATEGORY_STATUS`, while keeping `transferActionSpec` + `actionPendingIntent` + `EXTRA_WORK_ID` + `envi-transfer://$it/$action` unchanged so `STAGED` ongoing notifications remain aligned with PR #705.
   - Update `notify(...)`: post to `targetNotificationId(model, state)`; when `!isOngoing(state)`, also call `manager.cancel(notificationId(model))` to clean up any fallback non-foreground progress notification.
   - Expose `clearForeground(context, model)` (cancels `notificationId(model)`), `clearStatus(context, model)` (cancels `statusId(model)`), and `clear(context, model)` (cancels both `notificationId(model)` and `statusId(model)`). Remove `pausedId` (removed), `notifyPaused` (removed), and `clearPaused` (removed).

2. **`ModelDeliveryWorker.kt`:**
   - Add `internal data class TerminalNotification(val state: DownloadState, val bytes: Long, val total: Long, val reason: String? = null)` and exhaustive `internal fun terminalNotificationFor(model: ModelDescriptor, result: DownloadStatus, reportedBytes: Long, totalBytes: Long, controlState: ModelDeliveryControlState): TerminalNotification?`:
     - `READY` -> `TerminalNotification(READY, totalBytes, totalBytes)`.
     - `PAUSED` -> `TerminalNotification(PAUSED, reportedBytes, totalBytes)` only when `controlState == PAUSED`; else `null`.
     - `CANCELLED` -> `TerminalNotification(PAUSED, reportedBytes, totalBytes)` only when `controlState == PAUSED` (Pause landed as cancel, review r6 #5); else `null` (**worker exit never posts `CANCELLED`** — explicit Cancel is posted by `ModelDeliveryWorker.cancel`, while Remove and WorkManager stops leave no Cancelled card).
     - `REPAIR_NEEDED` -> `TerminalNotification(REPAIR_NEEDED, reportedBytes, totalBytes, result.message)` when `ACTIVE`; `PAUSED` when `PAUSED`; `null` when `CANCELLED`.
     - `FAILED` -> when `ACTIVE`: `TerminalNotification(FAILED, reportedBytes, totalBytes, if (result.reason == DeliveryFailureReason.DISK_FULL) "Not enough storage for ${model.displayName}" else result.message)`; `PAUSED` when `PAUSED`; `null` when `CANCELLED`.
     - `DOWNLOADING`, `VERIFYING`, `STAGED` -> `null`.
   - In `ModelDeliveryWorker.cancel(...)`, use a direct branch inside `synchronized(dictionarySubmissions)` (no separate enum):
     - Keep `DICTIONARY` guard (`ownsActiveTransfer(manager, model, workId) || isPausedTransfer(context, model, workId)`).
     - Capture `val activeId = if (model in ModelManifest.DICTIONARY) workId.takeIf { ownsActiveTransfer(manager, model, workId) } else activeTransferId(manager, model)` BEFORE cancelling WorkManager work.
     - Write `ModelDeliveryControlState.CANCELLED`, await `manager.cancelUniqueWork(downloadWorkName(model)).result.get()` and `manager.cancelUniqueWork(adoptionWorkName(model)).result.get()`, and call `cancelLocalPolishDownload`.
     - Directly branch on `activeId != null`: post `DownloadState.CANCELLED` (`0L`, `0L`, `workId = activeId`, since Cancelled cards display no byte count) to `statusId(model)` via `ModelDeliveryNotification.notify(...)` (works even while the worker is blocked in `InputStream.read` or waiting on `storageTransferMutex`); otherwise call `ModelDeliveryNotification.clearStatus(context, model)` so cancelling a Paused card dismisses it cleanly.
   - In `ModelDeliveryWorker.pause(...)`:
     - Inside `synchronized(dictionarySubmissions)`:
       - Keep `DICTIONARY` guard (`ownsActiveTransfer`).
       - Capture `val activeWorkId = workId ?: activeTransferId(manager, model)`.
       - Write `ModelDeliveryControlState.PAUSED`.
       - If `activeWorkId != null || model in ModelManifest.DICTIONARY`: post `DownloadState.PAUSED` (`stagedBytes`, `totalBytes`, `workId = activeWorkId`) to `statusId(model)` via `ModelDeliveryNotification.notify(...)`.
       - Await `manager.cancelUniqueWork(downloadWorkName(model)).result.get()` and `manager.cancelUniqueWork(adoptionWorkName(model)).result.get()`.
   - In `ModelDeliveryWorker.doWork()`:
     - On `onProgress`: call `ModelDeliveryNotification.notify(...)` ONLY when `ModelDeliveryNotification.isOngoing(status.state)`.
     - On `DeliveryTransferOutcome.InsufficientStorage`: pass `DownloadStatus(DownloadState.FAILED, transferOutcome.partialBytes, totalBytes, reason = DeliveryFailureReason.DISK_FULL)` through `terminalNotificationFor(...)`, notifying `statusId` if non-null (else `clearForeground`), and return `failure("not enough storage for ${model.displayName}", DownloadState.FAILED, transferOutcome.partialBytes, totalBytes)`.
     - On `DeliveryTransferOutcome.RetryLater`: call `clear(applicationContext, model)` when `dictionaryOffAtAdmission` is true, else `clearForeground(applicationContext, model)` (preserving any concurrent `pause()` or `cancel()` card on `statusId`).
     - On `KEY_WIFI_ONLY` no-Wi-Fi retry, `KEY_ADOPT_ONLY` exits, and `completePolishDownload == false` retry: call `clearForeground(applicationContext, model)`.
     - On all terminal outcomes (`READY`, `PAUSED`, `CANCELLED`, `REPAIR_NEEDED`, `FAILED`): dispatch through `terminalNotificationFor(...)` (`notify` if non-null else `clearForeground`), and return `"not enough storage for ${model.displayName}"` as the `failure(...)` reason when `result.reason == DeliveryFailureReason.DISK_FULL`.
   - In `enterForeground(...)`: call `ModelDeliveryNotification.clearStatus(applicationContext, model)` before `setForeground(...)`.
   - In `submit(...)`: inside `synchronized(dictionarySubmissions)`, call `ModelDeliveryNotification.clearStatus(context, model)` when `policy == ExistingWorkPolicy.REPLACE` or no unfinished work exists for `downloadWorkName(model)`.
   - In `enqueueRemove(...)`, `enqueueDictionary(...)`, `cancelCaptured(...)`: migrate `clearPaused` (removed) -> `clearStatus`.

### F-09: Serialized Storage Check + Write Mutex & `DISK_FULL` `.part` Cleanup

1. **`ModelDeliveryWorker.kt`:**
   - Add `internal const val STORAGE_HEADROOM_BYTES = 128L * 1024L * 1024L` and `internal val storageTransferMutex = Mutex()` in `ModelDeliveryWorker.Companion`.
   - Update `awaitIdleSwap` and `whenIdle` so `attempt` is `suspend () -> T?` (backward-compatible with all existing callers).
   - In `KEY_ADOPT_ONLY` (`ModelDeliveryWorker.doWork()`), route through a testable `internal suspend fun runAdoptionWithStorageMutex(...)` helper:
     - Call `settleInterruptedAdmission(model, store)` BEFORE entering `runAdoptionWithStorageMutex`.
     - Inside `waitUntilIdle { transferMutex.withLock { ... } }`: reclaim quarantines (`store.reclaimQuarantines(model)`) AND reclaim any prior `.${model.id}.adopt` scratch directory under the store's model lock (`store.reclaimAdoptionStaging(model)`) BEFORE measuring `StatFs(root.path).availableBytes < required`, then run `store.adoptExisting(model, legacy, admission = { mutation -> gatedAdmission(model, controls, mutation) })`. Because `transferMutex.withLock` finishes before `awaitIdleSwap` sleeps on `STAGED`, the mutex is ALWAYS released before waiting for idle admission, and a deferred second copy attempt never fails its own storage check due to its own leftover `.adopt` scratch directory.
   - In `runDeliveryPreflightAndTransfer`:
     - Add `transferMutex` (`Mutex = storageTransferMutex`) parameter (default preserves all existing callers).
     - First call `store.reclaimQuarantines(model)`.
     - If `store.hasVerifiedDownload(model)` is ALREADY true: zero new file writes are needed, so skip `transferMutex`, run `beforeTransfer()` and `download(...)` (which reuses the cached verified staging stamp without opening transport), and enter `onStaged()` / `waitUntilIdle` if `STAGED`.
     - Otherwise, acquire `transferMutex.withLock`:
       - Re-check `control.isCancelled()` -> `Finished(CANCELLED)`, `control.isPaused()` -> `Finished(PAUSED)`, `control.isStopped()` -> `RetryLater` (handles stops arriving while queued on the mutex).
       - Call `store.reclaimQuarantines(model)` (in case a failed attempt ran while waiting), compute `partial = store.resumableBytes(model)`, compute `required = if (store.hasVerifiedDownload(model)) 0L else (total - partial).coerceAtLeast(0L) + remainingEngineCacheBytes + STORAGE_HEADROOM_BYTES`.
       - If `availableBytes() < required`, return `DeliveryTransferOutcome.InsufficientStorage(partial)` (releasing `transferMutex` immediately, 0 bytes written).
       - Call `beforeTransfer()` (Wi-Fi check + dictionary consent check + `HttpsRangeTransport` construction; `settleInterruptedAdmission` already ran BEFORE `runDeliveryPreflightAndTransfer`, so `beforeTransfer()` never sleeps inside the mutex).
       - Call `download(model, transport, control, onProgress, onSource, admission)`.
     - **Release `transferMutex` immediately after `download(...)` returns!**
     - Outside `transferMutex`: if `initial.state == DownloadState.STAGED`, handle `isCancelled` / `isPaused` / `isStopped`, publish `onStaged()`, and run `waitUntilIdle { admitStaged(...) }`.
   - In `ModelDeliveryWorker.doWork()`: run `if (!settleInterruptedAdmission(model, store)) { ModelDeliveryNotification.clearForeground(applicationContext, model); return@withContext Result.retry() }` BEFORE `runDeliveryPreflightAndTransfer` so `beforeTransfer()` inside the mutex is purely non-blocking.

2. **`ModelDelivery.kt` (`ModelDeliveryStore`):**
   - In `stagedBytes(model)`: before checking `STAGING_REVISION`, check `if (directoryStamp(staging, model) != null) return@runCatching model.files.sumOf { it.expectedBytes }` so pausing a fully downloaded `STAGED` model (which already replaced `.staging-revision` with `.verified-receipt`) reports full byte progress rather than `0 KB`.
   - Add `fun reclaimAdoptionStaging(model: ModelDescriptor): Boolean = synchronized(lock(model)) { ModelTree.delete(File(root, ".${model.id}.adopt")) }` so `KEY_ADOPT_ONLY` reclaims any prior deferred `.adopt` scratch folder under the model lock before checking `StatFs` (external) for a replacement copy.
   - In `ModelDeliveryStore.download` `catch (e: IOException)`:
     - Read `val reason = DeliveryFailureReason.of(e)`.
     - If `reason == DeliveryFailureReason.DISK_FULL`: call `cleanupPartialsOnDiskFull(model, staging, verifiedBytes)` — deletes `staging` via `ModelTree.delete(staging)` when `verifiedBytes == 0L`, or deletes each `File(staging, entry.name + ".part")` via `ModelTree.delete` when `verifiedBytes > 0L` — and return `DownloadStatus(DownloadState.FAILED, verifiedBytes, total, message = "not enough storage", reason = DeliveryFailureReason.DISK_FULL)`.
     - For all non-`DISK_FULL` `IOException`s, keep the existing `.part` preservation unchanged.

*Alternatives rejected:*
- Querying WorkManager sibling queues and charging queued siblings before they write: rejected (Codex Plan Review R1-1) because at 950 MB free either onboarding model fits on its own yet charging a queued sibling can refuse both, and a sibling waiting for Wi-Fi would falsely block a mobile-approved download that fits. One coroutine `Mutex` is simpler, covers legacy adoption too, and lets the first model finish cleanly while the second refuses before writing a byte.
- Preallocating `.part` with `StorageManager.allocateBytes`: rejected because preallocation extends `.part.length()`, which this downloader reads as its HTTP Range resume offset.
- Chaining `parakeet` -> `s1` into one WorkManager chain in `OnboardingViewModel`: rejected because `OnboardingViewModel.kt` is outside our file ownership and changing unique work names breaks per-model UI observation, pause, cancel, and `reapplyNetwork`.
- Posting `CANCELLED` from worker exit: rejected (Codex Plan Review R1-3) because a worker blocked in `InputStream.read` may never reach its exit branch after `cancelUniqueWork`; `ModelDeliveryWorker.cancel` owns explicit cancellation directly.
- Keeping `+ 5_000` offset from `pausedId` (removed): rejected because `notificationId` spans `43_000..75_767`; `+ 50_000` makes collisions impossible.

---

## 3b. MANDATORY for placement-affecting plans - ownership justification

- `statusId`, `targetNotificationId`, `contentTitle`, `progressSpec`, `showCancelAction`, `clearForeground`, and `clearStatus` live on `ModelDeliveryNotification` because it owns all notification IDs, PendingIntents, and `NotificationCompat` (external) building; the alternative was passing raw IDs from `ModelDeliveryWorker`, which splits routing across two classes.
- `storageTransferMutex`, `terminalNotificationFor`, and `runAdoptionWithStorageMutex` live in `ModelDeliveryWorker.kt` because `ModelDeliveryWorker` owns the free-space check, transfer/adoption orchestration, WorkManager lifecycle, and explicit Pause/Cancel actions; the alternative was putting a global lock inside `ModelDeliveryStore`, which would serialize unrelated store reads/tests and mix WorkManager lifecycle with filesystem primitives.
- `reclaimAdoptionStaging` and `cleanupPartialsOnDiskFull` live on `ModelDeliveryStore` because it owns staging directory layout (`.staging-revision`, `.adopt`, `.part`) and `ModelTree.delete` safety; the alternative was duplicating private staging filenames in `ModelDeliveryWorker`.

---

## 4. MANDATORY - contract deltas

- `ModelDeliveryNotification.notify`: now routes `isOngoing(state)` (`DOWNLOADING`, `VERIFYING`, `STAGED`) to `notificationId(model)` and non-ongoing states (`READY`, `PAUSED`, `FAILED`, `REPAIR_NEEDED`, `CANCELLED`) to `statusId` (`notificationId(model) + 50_000`), also cancelling `notificationId(model)` on non-ongoing posts.
- `ModelDeliveryNotification.clear` / `clearForeground` / `clearStatus`: `clear` cancels both IDs; `clearForeground` cancels only `notificationId(model)`; `clearStatus` cancels only `statusId`. `pausedId` (removed), `notifyPaused` (removed), and `clearPaused` (removed) are removed.
- `ModelDeliveryNotification.build`: terminal/paused states display state-specific titles (`contentTitle`), disable indeterminate/stuck progress bars (`progressSpec`), and omit `Cancel` on `READY`, `FAILED`, `REPAIR_NEEDED`, and `CANCELLED` (`showCancelAction`).
- `ModelDeliveryWorker.cancel` / `pause` / `submit`: `cancel` awaits `cancelUniqueWork(...).result.get()` and posts `CANCELLED` to `statusId` when cancelling an active transfer, or clears `statusId` when cancelling a paused card; `pause` posts `PAUSED` to `statusId` for all models when pausing an active transfer and awaits `cancelUniqueWork(...).result.get()`; `submit` clears `statusId` when replacing or starting fresh work.
- `ModelDeliveryWorker.doWork` / `runDeliveryPreflightAndTransfer`: serializes the free-space check and file-writing phase (including `KEY_ADOPT_ONLY` legacy adoption copies) under `storageTransferMutex`, releasing before idle admission; emits `"Not enough storage for ${model.displayName}"` to `statusId` on preflight `InsufficientStorage` and mid-transfer `DISK_FULL`; restricts `onProgress` notifications to `isOngoing`; removes worker-exit `CANCELLED` notification posting; clears only foreground on `RetryLater` (unless `dictionaryOffAtAdmission`).
- `ModelDeliveryStore.download`: on `IOException` classified as `DeliveryFailureReason.DISK_FULL`, deletes `.part` files (and the staging directory when `verifiedBytes == 0L`) via `ModelTree.delete`, returning `DownloadStatus(FAILED, verifiedBytes, total, "not enough storage", DISK_FULL)`.

---

## 5. MANDATORY - end-to-end state and lifecycle audit

### Async edge-case enumeration (6 mandatory classes)

1. **Interrupted (WorkManager stops worker for Wi-Fi loss, Doze, preemption, Pause, Cancel, or process death):**
   - `isStopped == true` while `controls == ACTIVE`: `onProgress` skips non-ongoing `CANCELLED`; `terminalNotificationFor` returns `null`; `doWork()` calls `clearForeground` -> zero false `"Download cancelled"` alert.
   - Explicit Cancel while blocked in `InputStream.read` or suspended on `storageTransferMutex`: `ModelDeliveryWorker.cancel` commits `cancelUniqueWork(...).result.get()` and posts `CANCELLED` to `statusId` directly; cancelling the coroutine wakes `Mutex.lock()` immediately without waiting for the active transfer; worker exit calls `clearForeground` only.
   - Explicit Pause while suspended on `storageTransferMutex` or `STAGED` `awaitIdleSwap`: `pause()` posts `PAUSED` to `statusId` and commits `cancelUniqueWork(...).result.get()`; `RetryLater` calls `clearForeground` only, never erasing `statusId`.
   - Process death while `PAUSED` card sits on `statusId`: `ModelDeliveryControlStore` persists `PAUSED`; tapping `"Resume"` runs `ModelDeliveryCancelReceiver` -> `ModelDeliveryWorker.resume` -> clears `statusId` and resumes cleanly.
2. **Deleted (staging deleted concurrently before `DISK_FULL` cleanup):**
   - `cleanupPartialsOnDiskFull` delegates to `ModelTree.delete`, which returns `true` when the path is already gone (`Files.notExists(..., NOFOLLOW_LINKS)`).
3. **Mutated (symlink planted inside staging):**
   - `cleanupPartialsOnDiskFull` uses non-link-following `ModelTree.delete`, unlinking symlinks without touching targets outside models root.
4. **Concurrent (onboarding `parakeet` + `s1` starting together at ~950 MB free; `KEY_ADOPT_ONLY` racing download; `STAGED` model waiting for idle while second model downloads; `resume()` racing exiting `PAUSED` worker; `enqueueRemove()` racing exiting `CANCELLED` worker):**
   - Two transfers at ~950 MB free: `storageTransferMutex` runs Worker 1's preflight + download to completion first (leaving ~282 MB or ~466 MB free), releases the mutex before idle admission, then Worker 2 acquires the mutex, samples live `StatFs` (external), and fails `InsufficientStorage` with 0 bytes written.
   - `KEY_ADOPT_ONLY` racing a download: shares the exact same `storageTransferMutex`, releasing before idle wait.
   - `STAGED` model waiting for idle: releases `storageTransferMutex` immediately after `download(...)` returns `STAGED` (and an already-staged retry skips `storageTransferMutex` altogether), so another model downloads immediately.
   - `resume()` racing exiting `PAUSED` worker: `controls` is already `ACTIVE`, so `terminalNotificationFor` returns `null` for `PAUSED` and never posts a stale Paused card over the active download.
   - `enqueueRemove()` racing exiting `CANCELLED` worker: `enqueueRemove` clears `statusId`, and worker exit never posts `CANCELLED` (`clearForeground` only).
5. **Absent (no active transfer on `pause()`/`cancel()`, `total == 0`, no legacy dir):**
   - `pause()` with `activeWorkId == null` on non-dictionary model posts no phantom Paused card.
   - `cancel()` with `activeId == null` (cancelling a paused card) calls `clearStatus`, dismissing the Paused card cleanly.
   - `total <= 0` on `PAUSED` shows `"Download paused"` with `NotificationProgress(0, 0, false)` (no spinner).
   - `KEY_ADOPT_ONLY` with `!legacy.isDirectory` returns `KEY_NO_LEGACY` before touching `storageTransferMutex`.
6. **Stale (stale `statusId` card after in-app resume/retry; stale `workId` on dictionary notification):**
   - `submit()`, `enqueueDictionary()`, and `enterForeground()` all call `clearStatus`, clearing any prior `statusId` card immediately.
   - Dictionary `ownsActiveTransfer` / `isPausedTransfer` guards remain unchanged under `synchronized(dictionarySubmissions)`.

### Complete `(DownloadState x ModelDeliveryControlState)` worker-exit notification matrix (`terminalNotificationFor`)

| `result.state` | `ACTIVE` | `PAUSED` | `CANCELLED` |
|---|---|---|---|
| `READY` | `READY` (`totalBytes`, `totalBytes`) on `statusId` | `READY` (controls cleared before notify) | `READY` (controls cleared before notify) |
| `PAUSED` | `null` (user already resumed; `clearForeground` only) | `PAUSED` (`reportedBytes`, `totalBytes`) on `statusId` | `null` (user already cancelled/removed; `clearForeground` only) |
| `CANCELLED` | `null` (WorkManager stop; `clearForeground` only) | `PAUSED` (`reportedBytes`, `totalBytes`) on `statusId` | `null` (`cancel()` already posted or cleared `statusId`; `clearForeground` only) |
| `REPAIR_NEEDED` | `REPAIR_NEEDED` (`result.message`) on `statusId` | `PAUSED` (`reportedBytes`, `totalBytes`) on `statusId` | `null` (`clearForeground` only) |
| `FAILED` | `FAILED` (`"Not enough storage for ..."` if `DISK_FULL`, else `result.message`) on `statusId` | `PAUSED` (`reportedBytes`, `totalBytes`) on `statusId` | `null` (`clearForeground` only) |
| `DOWNLOADING`, `VERIFYING`, `STAGED` | `null` (`clearForeground` only) | `null` | `null` |

Populations enumerated:
- All callers of `ModelDeliveryNotification.*` in `app/src/`: 22 call sites enumerated in §2.5.1; all updated.
- All file-writing entry points in `ModelDeliveryWorker`: 2 (`runDeliveryPreflightAndTransfer` download path and `KEY_ADOPT_ONLY` adoption path); both serialized under `storageTransferMutex`.
- All notification IDs in `app/src/main/`: 4 owners (`1001`, `1003`, `1010`, `43_000..75_767` + `93_000..125_767`); zero collisions.

---

## 6. MANDATORY - downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| Non-foreground `statusId` routing | Android `NotificationManager` (external) & `SystemForegroundDispatcher` (external) | Cancels terminal/paused notification on `notificationId(model)` when worker returns | Cancels foreground `notificationId(model)`; leaves terminal/paused card intact on `statusId` | Yes (`ModelDeliveryNotification.kt`) | `ModelDeliveryNotificationTest` + emulator UAT |
| `InsufficientStorage` / `DISK_FULL` notification & output | Notification shade + `ModelCards.kt` / `OnboardingViewModel` / `OnboardingScreen` | No notification on preflight `DISK_FULL`; `"model download interrupted"` on mid-transfer `ENOSPC` (external) | Persistent `"Not enough storage for <model>"` on `statusId` (when notifications permitted) + `KEY_REASON = "not enough storage for <model>"` on in-app card | Yes (`ModelDeliveryWorker.kt`, `ModelDelivery.kt`) | `ModelDeliveryWorkerTest`, `ModelDeliveryStoreTest`, emulator UAT |
| Explicit Cancel ownership in `ModelDeliveryWorker.cancel` | Notification Cancel action + UI Cancel + blocked socket transfers | Worker-exit `CANCELLED` missed blocked reads; non-dictionary Cancel-of-paused leaked card | Active transfer Cancel posts `CANCELLED` to `statusId` immediately after `cancelUniqueWork`; Paused card Cancel clears `statusId`; Remove/system stop post no Cancelled card | Yes (`ModelDeliveryWorker.kt`) | `ModelDeliveryWorkerTest`, emulator UAT |
| Retire `pausedId` (removed) / `notifyPaused` (removed) / `clearPaused` (removed) | `ModelDeliveryWorker.kt` (`enqueueDictionary`, `cancelCaptured`, `enqueueRemove`, `cancel`, `pause`) | Separate dictionary-only paused notification API | Unified `statusId`, `notify(..., PAUSED)`, `clearStatus` across all models | Yes (`ModelDeliveryWorker.kt`) | `ModelDeliveryNotificationTest`, `ModelDeliveryWorkerTest` |
| `storageTransferMutex` in `runDeliveryPreflightAndTransfer` & `KEY_ADOPT_ONLY` | Concurrent onboarding (`parakeet` + `s1`), dictionary downloads, manual downloads, legacy adoption | Independent `StatFs` (external) checks allow concurrent writes to fill disk to 0 bytes | Serializes space check + file write (released before idle admission); on ~950 MB free one model downloads and the second refuses with 0 bytes written | Yes (`ModelDeliveryWorker.kt`) | `ModelDeliveryWorkerTest`, emulator UAT |
| `.part` cleanup on `DISK_FULL` | `ModelDeliveryStore.download` + `ModelFootprint` + `OnboardingViewModel` | Leaves large `.part` files pinning disk at 0 bytes free | Deletes `.part` files (and empty staging when `verifiedBytes == 0L`) via `ModelTree.delete`; preserves `.part` on `TRANSPORT` | Yes (`ModelDelivery.kt`) | `ModelDeliveryStoreTest` |

---

## 7. MANDATORY - failure-mode x caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| Worker ends `READY` while user is in another app | Normal completion | `ModelDeliveryWorker.doWork` | Persistent `"<Model> ready"` / `"Model ready"` on `statusId` (when notifications permitted; no progress bar, no Cancel) | Verified model in `finalDirectory`; controls cleared | Not needed |
| User taps Pause on active/queued/staged transfer | Notification or in-app UI | `ModelDeliveryWorker.pause` / `doWork` | Persistent `"<Model> paused"` with decimal progress, `Resume`, and `Cancel` (no spinner) | `PAUSED` in `ModelDeliveryControlStore`; `.part` preserved | Tap `Resume` (clears `statusId`) |
| User taps Cancel on paused card | Notification shade | `ModelDeliveryWorker.cancel` | Paused card clears immediately | `CANCELLED` in `ModelDeliveryControlStore` | In-app `Retry` / `Download` |
| User taps Cancel on running transfer (incl. blocked read) | Notification or in-app UI | `ModelDeliveryWorker.cancel` | Immediate swipeable `"<Model> cancelled"` / `"Download cancelled"` on `statusId` (no actions, no spinner) | `CANCELLED` in `ModelDeliveryControlStore` | In-app `Retry` / `Download` (clears `statusId`) |
| User taps Remove while transfer runs | In-app UI | `ModelDeliveryWorker.enqueueRemove` | `statusId` cleared; zero Cancelled card | Model and artifacts removed | In-app `Download` |
| Wi-Fi drops or Doze stops running worker | WorkManager constraint loss | `ModelDeliveryWorker.doWork` (`isStopped`, `ACTIVE`) | Foreground progress disappears while waiting for Wi-Fi; zero false `"Download cancelled"` alert | `ACTIVE`; `.part` kept for resume | Automatic by WorkManager |
| Preflight `InsufficientStorage` (single or serialized second onboarding model) | `StatFs` (external) < required | `ModelDeliveryWorker.doWork` | Persistent `"<Model> download failed"` / `"Not enough storage for <Model>"` on `statusId` (when permitted) and in-app card reason + Retry | 0 new bytes written; prior paused partials intact | Free storage and tap Retry |
| Mid-transfer `ENOSPC` (external) (`DISK_FULL`) | `FileOutputStream.write` | `ModelDeliveryStore.download` -> `doWork` | Persistent `"<Model> download failed"` / `"Not enough storage for <Model>"` on `statusId` (when permitted) and in-app card reason + Retry | `.part` files deleted via `ModelTree.delete` (empty staging deleted if `verifiedBytes == 0L`); verified shards kept | Free storage and tap Retry |
| Mid-transfer network drop (`TRANSPORT`) | `InputStream.read` | `ModelDeliveryStore.download` -> `doWork` | Persistent `"<Model> download failed"` / `"model download interrupted"` on `statusId` | `.part` preserved for HTTP Range resume | Tap Retry |
| Integrity mismatch (`REPAIR_NEEDED`) | Byte cap or SHA-256 mismatch | `ModelDeliveryStore.download` -> `doWork` | Persistent `"<Model> needs repair"` / `"model integrity check failed"` on `statusId` | Staging quarantined (max 1 per model); installed previous revision untouched | Tap Repair or Update |
| `setForeground` throws `SecurityException` / `IllegalStateException` | Android FGS restriction / denied `POST_NOTIFICATIONS` | `ModelDeliveryWorker.enterForeground` | Fallback progress notification cancelled automatically when terminal card posts to `statusId`; in-app card still shows live status/reason | Unchanged | Automatic |

---

## 8. MANDATORY - caller-visible signals audit

- `statusId` notification presence: signals a terminal/paused outcome that outlives the worker; posted by `doWork` (`READY`, `PAUSED`, `FAILED`, `REPAIR_NEEDED`), `pause()` (`PAUSED`), and `cancel()` (`CANCELLED` when cancelling an active transfer); cleared immediately by `submit` (new/replaced work), `enqueueDictionary`, `enterForeground`, `cancel()` (when cancelling a paused card), `enqueueRemove`, `cancelCaptured`, `KEY_REMOVE` completion, and `isVerified` fast path.
- `KEY_REASON` / `KEY_BYTES` / `KEY_TOTAL` on `InsufficientStorage` and mid-transfer `DISK_FULL`: consistently emit `KEY_STATE = FAILED`, `KEY_REASON = "not enough storage for ${model.displayName}"`, `KEY_BYTES`, and `KEY_TOTAL` (`ModelCards.kt:131-153` and `OnboardingScreen.kt:184` render these even when `POST_NOTIFICATIONS` is denied).
- `ModelDeliveryStore.stagedBytes(model)` after mid-transfer `DISK_FULL`: drops to `verifiedBytes` (`0L` when no shard had completed), reflecting the deleted `.part` files.
- `ModelDeliveryControlStore` state: unchanged vocabulary (`ACTIVE`, `PAUSED`, `CANCELLED`).

---

## 9. MANDATORY - fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Distinguish user Pause/Cancel from WorkManager stop | `controls.read(model)` | `ModelDeliveryControlStore` (`<root>/.model-controls/<id>.state`) | Written synchronously before `cancelUniqueWork` by `pause`/`cancel`/`enqueueRemove`; untouched by WorkManager constraint stops | Exact enum match (`ACTIVE`, `PAUSED`, `CANCELLED`) | Default `ACTIVE` (fails safe: suppresses false `CANCELLED` / stale `PAUSED`) | `terminalNotificationFor` |
| Distinguish cancelling active transfer vs paused card | `activeTransferId(manager, model)` / `ownsActiveTransfer` | AndroidX `WorkManager` (external) Room DB inside `synchronized(dictionarySubmissions)` | Read synchronously before `cancelUniqueWork(...).result.get()` under the submission lock | Non-finished, non-remove `WorkInfo` exists | `null` -> `clearStatus` (clears paused card, never posts spurious Cancelled card) | `ModelDeliveryWorker.cancel` |
| Serialize storage preflight and file writing | `storageTransferMutex.withLock` | Main-process `kotlinx.coroutines.sync.Mutex` | All `ModelDeliveryWorker` instances run in the main process; cooperatively cancellable and released before idle wait | Single writer holds preflight + file write; live `StatFs` (external) reflects completed prior writer | Mid-transfer `ENOSPC` (external) deletes `.part` files | `runDeliveryPreflightAndTransfer`, `KEY_ADOPT_ONLY` |
| Mid-transfer `DISK_FULL` vs `TRANSPORT` | `DeliveryFailureReason.of(e)` | Exception type / `ENOSPC` (external) errno | Already pinned by `DeliveryFailureReasonTest` and telemetry schema | `reason == DeliveryFailureReason.DISK_FULL` | `TRANSPORT` (keeps `.part` for HTTP Range resume) | `ModelDeliveryStore.download` |

---

## 10. File-by-file changes

Production files (3 files, strictly inside model delivery ownership; zero edits to `OnboardingScreen.kt`, `OnboardingViewModel.kt`, or `OnboardingPolicy.kt`):
1. `app/src/main/java/com/envi/wispr/models/ModelDeliveryNotification.kt`: add `statusId` (`+ 50_000`), `targetNotificationId`, `contentTitle`, `NotificationProgress` / `progressSpec`, `showCancelAction`, `clearForeground`, `clearStatus`; update `build`, `notify`, `clear`, and `contentText` (`PAUSED` zero-total text); remove `pausedId` (removed), `notifyPaused` (removed), `clearPaused` (removed).
2. `app/src/main/java/com/envi/wispr/models/ModelDeliveryWorker.kt`: add `STORAGE_HEADROOM_BYTES`, `storageTransferMutex`, `TerminalNotification`, `terminalNotificationFor`, `runAdoptionWithStorageMutex`, `activeTransferId`; update `awaitIdleSwap` / `whenIdle` `attempt` to `suspend () -> T?`; serialize `runDeliveryPreflightAndTransfer` (skipping mutex when `hasVerifiedDownload` is already true, releasing strictly before `onStaged()` / `waitUntilIdle`) and `KEY_ADOPT_ONLY` (via `runAdoptionWithStorageMutex`, reclaiming `.adopt` scratch before `StatFs` check and releasing mutex before idle wait) under `storageTransferMutex`; move `settleInterruptedAdmission` before `runDeliveryPreflightAndTransfer`; wire `InsufficientStorage` notify, `onProgress` `isOngoing` gate, `RetryLater` `clearForeground`, `DISK_FULL` notification & failure output, `cancel` active-vs-paused direct branch, `pause` all-model notification + `.result.get()`, and `enterForeground`/`submit`/`enqueueRemove`/`enqueueDictionary`/`cancelCaptured` status clearing.
3. `app/src/main/java/com/envi/wispr/models/ModelDelivery.kt`: update `stagedBytes` with lock-free `directoryStamp(staging, model) != null` check for complete `STAGED` directories; add `reclaimAdoptionStaging` and `cleanupPartialsOnDiskFull`; update `ModelDeliveryStore.download` `catch (e: IOException)` to clean up `.part` files (and empty staging when `verifiedBytes == 0L`) on `DeliveryFailureReason.DISK_FULL`.

Test files (4 files):
4. `app/src/test/java/com/envi/wispr/models/ModelDeliveryNotificationTest.kt`: add Product Outcome + Drift Guard tests for disjoint `statusId` vs `notificationId` across all models, `targetNotificationId` routing for all 8 `DownloadState`s, `contentTitle`, `progressSpec`, `showCancelAction`, `PAUSED` zero-total copy, and `ModelDeliveryNotification.kt` cancel-foreground-on-terminal wiring.
5. `app/src/test/java/com/envi/wispr/models/ModelDeliveryWorkerTest.kt`: add Product Outcome tests for:
   - Full `(DownloadState x ModelDeliveryControlState)` `terminalNotificationFor` matrix (verifying `READY`, `PAUSED`, `FAILED`, `DISK_FULL`, `REPAIR_NEEDED`, worker-exit `CANCELLED` returning `null` for `ACTIVE` and `CANCELLED` while still mapping `PAUSED` -> `PAUSED`, and stale `PAUSED` suppressed on `ACTIVE`).
   - Concurrent `runDeliveryPreflightAndTransfer` under a shared `Mutex`: (a) on simulated 950 MB free with both `parakeet` (668 MB) and `s1` (484 MB) missing, Worker 1 completes to `READY` while Worker 2 returns `InsufficientStorage` with 0 transport opens and 0 bytes written; (b) when Worker 1 finishes transfer into `STAGED` (held in `waitUntilIdle`), `transferMutex` is released BEFORE idle admission so Worker 2 runs immediately without waiting on Worker 1's swap; (c) a paused/cancelled waiter on `transferMutex` exits immediately without opening transport.
   - Tight-storage `runAdoptionWithStorageMutex`: with space for one copy plus headroom, deferring the first admission leaves `.adopt` on disk, and the second attempt reclaims `.adopt` under the model lock before measuring free space, releases the mutex before idle wait, and reaches `READY`.
   - Drift Guard verifying `doWork()` wires `InsufficientStorage` through `terminalNotificationFor` -> `notify`, gates `onProgress` on `isOngoing`, uses `clearForeground` on `RetryLater`, routes `KEY_ADOPT_ONLY` through `runAdoptionWithStorageMutex` with `storageTransferMutex`, posts `CANCELLED` from `cancel` (not worker exit), and clears `statusId` on `enterForeground`/`submit`/`enqueueRemove`.
6. `app/src/test/java/com/envi/wispr/models/ModelDeliveryStoreTest.kt`: add Product Outcome tests for `download()` `ENOSPC` (external) `DISK_FULL` cleaning up `.part` files (and empty staging when `verifiedBytes == 0L`, preserving verified shard 1 on multi-file models, never following symlinks, and keeping `.part` intact on `TRANSPORT` `IOException`), `reclaimAdoptionStaging`, and `stagedBytes` reporting full expected bytes on complete `STAGED` staging after `.staging-revision` removal.
7. `app/src/androidTest/java/com/envi/wispr/models/ModelDeliveryNotificationDeviceTest.kt`: instrumented emulator test running against real AndroidX `WorkManager` (external) and Android `NotificationManager` (external) proving: (a) a controlled `InputStream` worker signals entry into `read()` and stays blocked until `finally`, invoking real `ModelDeliveryWorker.cancel` posts `CANCELLED` at `statusId` in `NotificationManager.activeNotifications` while `read()` is still blocked; (b) foreground worker exit (`SystemForegroundDispatcher.onExecuted`) removes `notificationId(model)` while `READY`, `PAUSED`, and `DISK_FULL` notifications survive at `statusId(model)`; and (c) explicit Cancel on a `PAUSED` card clears `statusId(model)`.

Plan file (1 file):
8. `docs/feature-requests/plan-2026-12-26-model-delivery-alerts-storage.md`.

---

## 11. Testing

1. **Class of every new test:**
   - **Product Outcome:** notification ID disjointness & routing (`targetNotificationId`, `statusId`), terminal titles/progress/actions, `terminalNotificationFor` full matrix, explicit Cancel posting to `statusId` while a controlled `InputStream.read` stays blocked (and clearing on paused card), concurrent `runDeliveryPreflightAndTransfer` mutex serialization (950 MB tight-storage test + `STAGED` mutex release before idle wait + waiter pause/cancel), tight-storage `runAdoptionWithStorageMutex` `.adopt` reclaim + deferred retry to `READY`, and `ModelDeliveryStore.download` `DISK_FULL` `.part` cleanup vs `TRANSPORT` `.part` retention. When any fails, a real user loses terminal download notifications, sees false `"Download cancelled"` alerts, misses Cancel feedback on a blocked read, fails a deferred adoption retry on tight storage, or exhausts tight storage with retained `.part` files.
   - **Drift Guard:** source-shape checks in `ModelDeliveryNotificationTest` and `ModelDeliveryWorkerTest` verifying `doWork()` wires `InsufficientStorage`, gates `onProgress` on `isOngoing`, uses `clearForeground` on `RetryLater`, routes `KEY_ADOPT_ONLY` through `runAdoptionWithStorageMutex` with `storageTransferMutex`, owns `CANCELLED` posting in `cancel()`, and clears `statusId` in `enterForeground`/`submit`/`enqueueRemove`.
2. **What revert would turn it red?** Named explicitly in each test's KDoc `REVERT:` line and §11.2.
3. **What is deliberately NOT tested in JVM unit tests, and why?** Android `SystemForegroundDispatcher` (external) `onExecuted` (external) cancellation behavior, real Android `StatFs` (external) tight-storage exhaustion, and live notification shade inspection require the Android runtime / WorkManager service; covered by required emulator UAT in §11.1 (`@uat-verifier`).

### 11.1 Hardware UAT spec

- **Subsystem:** limb (model delivery notifications & tight-storage serialization)
- **Recipe:** Required emulator UAT on `EnviousWispr_Android_17` (or `EnviousWispr_Android_16`) handed off to `@uat-verifier`:
  1. **Tight-storage onboarding (~950 MB free) — fresh install with `POST_NOTIFICATIONS` denied AND with `POST_NOTIFICATIONS` granted:**
     - Stage the emulator data partition to ~950 MB free (e.g., via a temporary disposable filler file in `/data/local/tmp` removed during restore) with both `parakeet-ultra` and `s1-mini` missing. Record actual starting free space (`df -k /data`).
     - Start onboarding Downloads and wait for one model to reach `READY` and the other to report `"not enough storage for ..."`.
     - On the fresh fixture, scan `no_backup/models` from its existing parent with `run-as` without suppressing stderr and require `find` to exit 0 (`run-as com.envi.wispr sh -c 'find no_backup/models -type f -exec ls -la {} +; echo RC=$?'`). Confirm `RC=0`, confirm the scan lists a manifest shard for the `READY` model (positive control proving the scan walked the real models root), and from that same scan confirm **zero payload bytes** in the refused model's `.download` and final directories. Record actual ending free space (`df -k /data`), confirming it stays well above 0 bytes (`>= 128 MiB` free).
     - Verify fresh-install denied-permission behavior: return to the Onboarding Downloads screen and confirm the failure reason and Retry button remain visible in-app.
     - Repeat with `POST_NOTIFICATIONS` granted (`pm grant com.envi.wispr android.permission.POST_NOTIFICATIONS`): confirm `adb shell dumpsys notification --noredact` shows `"Not enough storage for ..."` persisted at `statusId` (`93001` or `93002`) after the worker exits.
  2. **Instrumented emulator proof (`ModelDeliveryNotificationDeviceTest`) + live shade checks (`POST_NOTIFICATIONS` granted):**
     - Run `com.envi.wispr.models.ModelDeliveryNotificationDeviceTest` on the emulator (`am instrument -w -e class com.envi.wispr.models.ModelDeliveryNotificationDeviceTest com.envi.wispr.test/androidx.test.runner.AndroidJUnitRunner`): verifies real `WorkManager` + `NotificationManager` for (a) controlled blocked `InputStream.read()` Cancel posting `CANCELLED` at `statusId` while `read()` remains blocked, (b) `SystemForegroundDispatcher.onExecuted()` removing `notificationId` while `READY`/`PAUSED`/`DISK_FULL` survive at `statusId`, and (c) Cancel on a paused card clearing `statusId`.
     - Live shade checks: start a model download, background EnviousWispr, verify Pause (`statusId`, title `"<Model> paused"`, no spinner, `Resume` + `Cancel`), Resume (`statusId` cleared), Ready (`statusId` survives worker exit while `notificationId` disappears), and PR #705 `STAGED` alignment (ongoing on `notificationId` with Pause/Cancel/`workId`, pausing moves cleanly to `statusId` without `RetryLater` erasing it).
- **Expected observation:** At ~950 MB free, one onboarding model reaches `READY` while the second reports insufficient storage with 0 model payload bytes in both its `.download` and final directories (actual starting/ending free space recorded, `>= 128 MiB` free remaining); with `POST_NOTIFICATIONS` granted, terminal/paused cards persist at `statusId` after worker teardown and clear on Resume/Cancel-of-paused/Remove; with `POST_NOTIFICATIONS` denied, the in-app Downloads card still shows the failure reason and Retry.
- **Phone state to restore afterwards:** Delete any temporary `/data/local/tmp` filler file, restore original installed models, restore notification permission, and dismiss test notifications; never wipe user models on the founder's S26.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `ModelDeliveryNotificationTest.terminalAndPausedStatesRouteToDisjointStatusIdWithHonestPresentation` | Product Outcome | `statusId` never collides with `notificationId` for any model; all 8 `DownloadState`s route ongoing->`notificationId` and terminal/paused->`statusId`, with state-specific title, no terminal/paused spinner, and Cancel only on active/paused | Route terminal states back to `notificationId(model)` or restore `+ 5_000` / unconditional Cancel / spinner |
| `ModelDeliveryWorkerTest.terminalNotificationPlanCoversAllOutcomesDiskFullAndDeletesWorkerExitCancel` | Product Outcome | Exhaustive `terminalNotificationFor` matrix posts `READY`, `PAUSED`, `FAILED`, `DISK_FULL` (`"Not enough storage for ..."`), `REPAIR_NEEDED`; returns `null` on worker-exit `CANCELLED` for both `ACTIVE` (system stop) and `CANCELLED` (owned by `cancel()`) while keeping `PAUSED` -> `PAUSED`; suppresses stale `PAUSED` on `ACTIVE` | Reintroduce worker-exit `CANCELLED` posting or drop `DISK_FULL` notification text |
| `ModelDeliveryStoreTest.stagedBytesReportsFullExpectedBytesForVerifiedStagedDownloadAfterRevisionStampRemoval` | Product Outcome | Complete `STAGED` download (`.verified-receipt` present, `.staging-revision` removed) reports full expected bytes from `stagedBytes` so pausing shows full progress rather than `0 KB`; corrupted receipt returns `0L` | Remove `directoryStamp(staging, model) != null` check in `ModelDeliveryStore.stagedBytes` |
| `ModelDeliveryNotificationDeviceTest.cancelWhileReadIsBlockedPostsCancelledAtStatusIdAndTerminalNotificationsSurviveWorkerExit` | Product Outcome (Instrumented) | Real AndroidX `WorkManager` + `NotificationManager`: controlled `InputStream` stays blocked in `read()` until `finally`, real `ModelDeliveryWorker.cancel` posts `CANCELLED` at `statusId` while `read()` is still blocked; `SystemForegroundDispatcher.onExecuted()` cancels `notificationId` while `READY`/`PAUSED`/`DISK_FULL` survive at `statusId`; Cancel on paused card clears `statusId` | Post terminal cards to foreground `notificationId`, rely on worker-exit `CANCELLED`, or skip `clearStatus` on paused Cancel |
| `ModelDeliveryWorkerTest.serializedTransferMutexPreventsTightDiskOvercommitAndReleasesBeforeStagedIdleWait` | Product Outcome | Two concurrent `runDeliveryPreflightAndTransfer` calls sharing a `Mutex` on 950 MB free let Model 1 reach `READY` while Model 2 fails `InsufficientStorage` with 0 transport opens and 0 bytes written; when Model 1 enters `STAGED` idle wait, `Mutex` releases immediately so Model 2 proceeds; a paused/cancelled waiter exits without opening transport | Remove `transferMutex.withLock` or hold `transferMutex` across `waitUntilIdle` |
| `ModelDeliveryWorkerTest.tightStorageAdoptionReclaimsPriorAdoptScratchBeforeRetryAndReachesReady` | Product Outcome | `runAdoptionWithStorageMutex` with space for one copy plus headroom reclaims prior `.adopt` scratch under the model lock before measuring free space, releases the mutex before idle wait, and reaches `READY` when admission opens on retry | Skip `reclaimAdoptionStaging` before measuring free space in `KEY_ADOPT_ONLY` |
| `ModelDeliveryWorkerTest.workerWiresInsufficientStorageNotifyOngoingProgressGateMutexAndCancelOwnership` | Drift Guard | `doWork()` wires `InsufficientStorage`, gates `onProgress` on `isOngoing`, uses `clearForeground` on `RetryLater`, routes `KEY_ADOPT_ONLY` through `runAdoptionWithStorageMutex` with `storageTransferMutex`, owns `CANCELLED` posting in `cancel()`, and clears `statusId` on `enterForeground`/`submit`/`enqueueRemove` | Remove `notify` in `InsufficientStorage`, drop `isOngoing` gate, use `clear` in `RetryLater`, or drop `runAdoptionWithStorageMutex` on `KEY_ADOPT_ONLY` |
| `ModelDeliveryStoreTest.diskFullDeletesPartialFilesWhileTransportInterruptionPreservesPartForResume` | Product Outcome | Mid-transfer `ENOSPC` (`DISK_FULL`) deletes `.part` files (and empty staging when `verifiedBytes == 0L`, preserves verified shard 1 on multi-file models, does not follow symlinks), while `TRANSPORT` `IOException` still keeps `.part` for HTTP Range resume | Remove `cleanupPartialsOnDiskFull` from `catch (e: IOException)` |

---

## 12. Blast radius & rollback

- **Modules touched:** `:app` only (`models/ModelDelivery.kt`, `models/ModelDeliveryNotification.kt`, `models/ModelDeliveryWorker.kt`, and their unit tests).
- **Modules/files deliberately NOT touched:** `OnboardingScreen.kt`, `OnboardingViewModel.kt`, `OnboardingPolicy.kt`, `SettingsActivity.kt`, `VoiceInputActivity.kt`, `DictationTileService.kt`, `:asr`, `:polish`, `:audio`, `llama-android`, `mnn-android`, Room schema, AIDL, `AndroidManifest.xml`.
- **Rollback:** `git revert <commit-sha>` cleanly restores PR #705 (`origin/fix/model-delivery-audit-fixes`) with zero migration or persisted-state impact.

---

## 13. Ship criteria specific to THIS change

**Target:** 0 terminal/paused notifications posted to foreground `notificationId(model)` (all non-ongoing states route to disjoint `statusId` = `notificationId + 50_000`), `InsufficientStorage` & mid-transfer `DISK_FULL` post `"Not enough storage for <model>"` to `statusId`, explicit Cancel posts immediately from `cancel()` for active transfers (clears on paused), concurrent transfers serialize preflight+write under `storageTransferMutex` (releasing before idle admission so at ~950 MB free 1 model succeeds and the 2nd writes 0 bytes), 0 `.part` bytes retained after mid-transfer `ENOSPC`, and 0 failures/errors/skips in `scripts/measure-tests.sh` | Verify: `scripts/measure-tests.sh && ./gradlew :app:compileDebugAndroidTestKotlin && scripts/check-visibility.py && scripts/check-cited-symbols.py --base origin/fix/model-delivery-audit-fixes`

- [ ] With notifications permitted, background model downloads leave persistent Ready, Paused, explicit Cancelled, Failed (including Not enough storage), or Repair needed notifications at `statusId` after WorkManager finishes the worker, and clear cleanly on Resume, Cancel-of-paused, or Remove.
- [ ] On tight storage (~950 MB free) with both onboarding models missing, one model completes cleanly while the second refuses before writing bytes (verified via emulator UAT with actual starting/ending free space recorded), and mid-transfer `ENOSPC` cleans up `.part` files.
- [ ] Confirmed via unit tests, Codex Plan + Code Review CLEAN against `origin/fix/model-delivery-audit-fixes`, and `@uat-verifier` emulator verification.

## 13b. Known limits

- **Fresh-install `POST_NOTIFICATIONS` timing during onboarding (Codex Plan Review R1-2, routed to onboarding owner):** `OnboardingPolicy.kt:410-415` keeps users on `OnboardingStage.DOWNLOADS` until both models are ready, before `OnboardingStage.PERMISSIONS` offers optional `POST_NOTIFICATIONS`. On Android 13+, a fresh install that has not granted notification permission yet will not display system notifications during first-run setup; returning to the Downloads screen still displays the `"not enough storage for ..."` failure reason (`OnboardingScreen.kt:184`) and Retry button. Offering optional notification opt-in on `OnboardingStage.DOWNLOADS` touches `OnboardingScreen.kt` / `SettingsActivity.kt` (owned by `fix-onboarding-flow`, explicitly excluded from this PR) and is routed to `@fix-onboarding-flow` / a follow-up onboarding change.
- **Sequential rather than parallel file transfers across concurrent models:** Serializing preflight and file writes under `storageTransferMutex` trades simultaneous multi-model bandwidth saturation for deterministic tight-storage accounting while preserving per-model WorkManager jobs, independent controls, and unblocked transfers during `STAGED` idle admission.
- **External apps filling disk after preflight:** Another app can consume the last `128 MiB` headroom after preflight passes; mid-transfer `ENOSPC` (external) catches this, immediately deletes `.part` files, and posts `"Not enough storage for <model>"` to `statusId`.
- **Pre-existing verified shards on multi-file `ENOSPC` (external):** When shard 1 of a multi-file model is already verified and renamed and shard 2 hits `ENOSPC` (external), only `.part` files are deleted so the user keeps verified shard 1 progress for retry once they free space.

## 14. Open questions

None.

## 15. Related

- Audit source: `native-onboarding-audit.md` findings **F-06** (P1) and **F-09** (P2).
- Stacked base PR: PR #705 (`fix/model-delivery-audit-fixes` @ `11c7a506c0dcf10c20f6dc82ad2e53e4e378ca37`), plan `docs/feature-requests/fix-2026-12-26-model-delivery-bugs.md`.
- Companion PRs (disjoint file ownership): `fix-onboarding-flow` (F-04, F-05, F-08, F-10, F-11 in `OnboardingScreen.kt` / `OnboardingViewModel.kt` / `SettingsActivity.kt` / `AccessibilityGuideActivity.kt`, plus routed R1-2 follow-up for optional notification opt-in on `DOWNLOADS`).
