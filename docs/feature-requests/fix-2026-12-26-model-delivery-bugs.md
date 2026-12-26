# Model Delivery Audit Fixes (F5, F6, F8, F10, F12) — 2026-12-26

GitHub issue: none (engines audit findings F5, F6, F8, F10, F12). Tier: LARGE. Status: APPROVED (founder autopilot 2026-12-26).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code
mixed_pr: true

Detected lanes from `git diff --name-only $(git merge-base origin/main HEAD)..HEAD`:
- `Code` (`app/src/main/java/com/envi/wispr/models/**`, `app/src/main/java/com/envi/wispr/ui/TranscriptionScreen.kt`, `app/src/test/java/com/envi/wispr/models/**`): obligations `tests`, `visibility`, `codex-review`, `hardware-uat`.
- `Docs/dev-tooling` (`docs/feature-requests/fix-2026-12-26-model-delivery-bugs.md`): obligation `cited-symbols`.

**PAR rows closed:** none (reliability, storage hygiene, responsiveness, and display consistency fixes on Android model delivery).

**Hardware UAT:** Y

On the Android emulator or phone, the user opens Transcription, starts downloading an optional speech model, checks the Android download notification shade to confirm the progress size matches the decimal MB shown on the in-app model card, taps Pause on the Transcription screen without UI freeze or StrictMode disk-write violation, and resumes or updates cleanly to Ready with no leftover `.quarantine-*` folders in app-private storage.

## Preface — User Rubric

1. **Who is this user in this moment?** **Priya Ramachandran** (staff SWE dictating on Android in Slack/GitHub/Notion) updating Parakeet Ultra or downloading Cohere Small on battery while also dictating between messages, and **Meera Patel** (time-pressed parent on a tight-storage phone) tapping Pause in Transcription when stepping off Wi-Fi or retrying an interrupted model update.
2. **Why would they want this?** "Don't burn my battery and flash storage re-checking a 668 MB file every second, don't leave a hidden 668 MB broken update eating my phone's storage forever, don't freeze the screen when I tap Pause, don't let a bad download fill my storage, and show me the same download size in the notification as in the app."
3. **How would they invoke it?** Reactive during ordinary model setup, optional speech engine download (Cohere Small), background model revision updates, or tapping Pause/Cancel on the Transcription screen.
4. **What app are they in?** Inside EnviousWispr's Transcription screen, Android's notification shade (download progress), and third-party apps (Slack, WhatsApp, Gmail, Chrome) while a background model update waits for idle admission.
5. **What is their natural input?** Not a spoken text transform; the triggers are tapping "Get & use" or "Update" on Parakeet Ultra / Cohere Small, tapping "Pause" during a download, or retrying an update after a flaky network corruption.
6. **What does success feel like?** The phone stays cool when a staged update waits to apply, retrying a failed update leaves zero hidden 668 MB clutter on disk, Pause responds instantaneously, an oversized bad server stream fails cleanly at the manifest size limit, and the notification reads `484.2 MB` / `667.8 MB` matching the card.
7. **What does wrong-not-broken look like?** The model eventually finishes installing, so nothing looks crashed, yet the user silently lost 668 MB of phone storage to an orphaned `.quarantine-*` directory or lost 10% battery to a 1-second SHA-256 spin loop.
8. **What would a power user hack around this to get?** Clearing all app data or uninstalling and reinstalling EnviousWispr to reclaim "unclaimed" storage shown on the Storage page, or force-stopping the app when the phone heats up during a deferred model swap.
9. **What level of control would they want?** Zero new settings. These are internal reliability, storage hygiene, and consistency invariants that must simply hold automatically.

### Cross-persona check

- **Priya Ramachandran** and **Aaron Wu** benefit directly from non-blocking Pause and eliminating the 1-second 668 MB SHA-256 spin loop while switching between dictation and model updates.
- **Meera Patel** and **Frank Chen** (tighter phone storage, less tolerant of storage leaks or confusing numbers) benefit most from reclaiming 484 to 668 MB `.quarantine-*` folders, capping oversized downloads before `ENOSPC` (external), and showing consistent decimal MB in both the card and notification.
- **Dr. Elena Vasquez** (privacy-first, verifiable local integrity) requires that skipping redundant re-hashing during in-process swap retries never weakens on-device SHA-256 verification or admits unverified/tampered files.
- **Marcus Weber** and **Diana Foster** see no UX churn and keep uninterrupted dictation while updates wait for idle admission.

There is no persona conflict: every persona wants verified, bounded, storage-clean, non-blocking model delivery.

---

## 0. TL;DR

Fix five verified reproducible Model Delivery defects from the 2026-12-26 engines audit (F5, F6, F8, F10, F12) in one LARGE-tier PR strictly scoped to `ModelDelivery.kt`, `ModelDeliveryWorker.kt`, `ModelDeliveryNotification.kt`, and line 97 of `TranscriptionScreen.kt`: (1) decouple download/verification from idle swap retries (`admitVerifiedStaging`) with per-store verified staging stamps and exponential backoff in `awaitIdleSwap` so deferred swaps stop re-hashing 484 to 668 MB every second; (2) explicitly clean up `.${model.id}.download.quarantine-*` via `ModelTree.delete` on new quarantine, successful `admitStaged`, and `reconcileLocked` promotion so failed updates never leak 484 to 668 MB permanently; (3) make `ModelDeliveryWorker.pause`, `cancel`, `enqueueRemove`, and `cancelCaptured` `suspend` functions executing on `Dispatchers.IO` and launch `pause` asynchronously in `TranscriptionScreen.kt`; (4) enforce `entry.expectedBytes` inside `ModelDeliveryStore.download`'s read loop before `output.write` so oversized responses stop within one 64 KiB buffer and quarantine as `INTEGRITY_MISMATCH`; and (5) switch `ModelDeliveryNotification.formatBytes` from binary `1_024` / `Locale.US` to decimal `1_000` / default locale matching `formatModelBytes`. Verified with deterministic JVM Product Outcome, concurrency, and byte-cap tests, `scripts/measure-tests.sh`, Codex review, and emulator UAT.

---

## 1. Problem

All five findings were reproduced by source inspection against current `origin/main` (`1d96cc53`):

1. **F5 (P1, battery & flash I/O spin loop):** `ModelDeliveryWorker.kt:170-198` wraps `store.download(...)` inside `whenIdle { ... }`. When `ModelSwapGate.main.idle` is `true` yet `guardedSwap` returns `null` (e.g., `EngineBindings.revokeAll` returns `null`, `ModelSwap.stopEngines` hits its 5 s deadline, or `DictionaryModelLock.withExclusive` hits its 2 s deadline), `whenIdle` (`ModelDeliveryWorker.kt:317-327`) delays 1 s, sees `idle == true`, and immediately re-invokes `store.download(...)`, which runs `verifies(staging, model)` (`ModelDelivery.kt` (`verifies`)) — re-reading and SHA-256 hashing 484 to 668 MB on disk every 1 to 3 s for up to `IDLE_WAIT_MS` (10 min). Additionally, `reconcileLocked(model, admitFinished = false)` (`ModelDelivery.kt:232`) hashes `final` even when `.old` does not exist (`!oldPresent && !admitFinished`), and `hasVerifiedDownload(model)` (`ModelDeliveryWorker.kt:148`) hashes `staging` right before `store.download` hashes it again.
2. **F6 (P1, permanent 484 to 668 MB quarantine leak):** When an update fails checksum verification, `ModelDeliveryStore.download` (`ModelDelivery.kt:396`) calls `quarantine(staging, now())`, renaming `.${model.id}.download` to `.${model.id}.download.quarantine-<stamp>`. Because `staleInstalled == true`, `modelUiState` (`ModelDeliveryUi.kt:99-103`) intentionally offers `ModelUiAction.UPDATE` rather than `REPAIR` (preserving the working model still dictating, `#108`). When the user retries Update and `admitStaged` (`ModelDelivery.kt:419-437`) promotes the new revision, `.quarantine-*` is never deleted (`cleanupArtifacts` is only called from `remove()`). Repeated failed attempts also accumulate multiple timestamped `.quarantine-*` directories permanently.
3. **F8 (P2, main-thread lock & disk I/O block):** `ModelDeliveryWorker.pause` (`ModelDeliveryWorker.kt:716`), `cancel` (`ModelDeliveryWorker.kt:700`), `enqueueRemove` (`ModelDeliveryWorker.kt:685`), and `cancelCaptured` (`ModelDeliveryWorker.kt:616`) are non-suspend functions acquiring `synchronized(dictionarySubmissions)` (which `submit`, `enqueueDictionary`, `enqueueRemove`, and `cancel` hold across blocking WorkManager `.result.get()` SQLite writes) and performing synchronous filesystem writes (`ModelDeliveryControlStore.write`). `TranscriptionScreen.kt:97` calls `ModelDeliveryWorker.pause(context, model)` directly on the Compose UI main thread (the only action in that `when` block not wrapped in `ModelDeliveryWorker.launch`).
4. **F10 (P2, unbounded streaming write before post-EOF size check):** `ModelDeliveryStore.download` (`ModelDelivery.kt:369-394`) writes every chunk from `input.read(buffer)` to `FileOutputStream` until EOF before checking `offset != entry.expectedBytes`. A misconfigured mirror or proxy returning an oversized or unbounded body writes until the data partition hits `ENOSPC` (external) (`DISK_FULL`) instead of stopping at `entry.expectedBytes` and quarantining as `INTEGRITY_MISMATCH`.
5. **F12 (P2, binary vs decimal size mismatch in notification):** `ModelDeliveryNotification.formatBytes` (`ModelDeliveryNotification.kt:141-147`) divides by binary `1_024` and hardcodes `Locale.US`, contradicting `.claude/knowledge/model-delivery.md` (`FACT: the-ui-states`) and `ui/ModelCards.kt:183-188` (`formatModelBytes`, decimal `1_000` in default locale), showing `461.8 MB` instead of `484.2 MB` for S1-mini and `636.9 MB` instead of `667.8 MB` for Parakeet Ultra.

---

## 2. Goals & non-goals

### 2.1 Goals
- **F5:** Download/verify staging at most once per `ModelDeliveryWorker.doWork` run; retry only lightweight swap admission (`admitVerifiedStaging`) with per-store verified file-identity stamps (falling back to full SHA-256 verification on any stamp mismatch) and exponential backoff (`1 s -> 2 s -> 4 s -> 8 s -> 10 s`) when `ModelSwapGate.main.idle` is `true` while swap admission returns `null`. Skip redundant `reconcileLocked` hashing of `final` when `!oldPresent && !admitFinished`.
- **F6:** Explicitly delete `.${model.id}.download.quarantine-*` entries via `ModelTree.delete` (never blind recursive delete) under the store's model lock at the start of an active download/update/adoption attempt **before** `StatFs` space preflight (so a failed update never blocks its own retry with false `DISK_FULL`), when creating a new quarantine (keeping at most one diagnostic quarantine prior to recovery), after `admitStaged` successfully promotes a verified model, and after `reconcileLocked` promotes a verified staged/adopted model.
- **F8:** Make `ModelDeliveryWorker.pause`, `cancel`, `enqueueRemove`, and `cancelCaptured` `suspend` functions explicitly switching to `Dispatchers.IO` before acquiring `dictionarySubmissions` or touching disk/WorkManager, and wrap `TranscriptionScreen.kt:97` in `ModelDeliveryWorker.launch { ModelDeliveryWorker.pause(context, model) }`.
- **F10:** Enforce `count > entry.expectedBytes - offset` inside `ModelDeliveryStore.download`'s streaming read loop before `output.write`, closing both streams cleanly, quarantining `staging`, and returning `DownloadState.REPAIR_NEEDED` with `DeliveryFailureReason.INTEGRITY_MISMATCH` without writing a single byte past `entry.expectedBytes`.
- **F12:** Format notification byte progress in `ModelDeliveryNotification.formatBytes` using decimal `1_000` / `1_000_000` / `1_000_000_000` units and default locale matching `formatModelBytes`, with unit tests pinning every boundary and notification text output.

### 2.2 Non-goals
- Do **not** touch `EngineBindings.kt` (F1 is owned by a separate PR), `ModelSwap.kt`, `EgOneMnnRuntime.kt`, `PolishService.kt`, `SettingsPages.kt`, `DictionaryScreen.kt`, `ModelCards.kt`, `OnboardingViewModel.kt`, `PolishLocalControls.kt`, `DictionaryConsent.kt`, or `DictionaryViewModel.kt`.
- Do **not** change `ModelDeliveryUi.kt` hiding `REPAIR` when `staleInstalled == true` (that `#108` behavior protects the installed working model).
- Do **not** change `ModelDeliveryWorker.bytesBucket` telemetry buckets (pinned by `PostHogSchemaTest` and `DeliveryFailureReasonTest`) or internal `128 MiB` headroom / `1 MiB` progress throttle constants.
- Do **not** add new user-facing settings, copy changes outside decimal unit alignment, or background polls.

---

## 2.5 Grounding brief — MANDATORY before §3

### 1. Trace producer -> owner -> consumer, end to end

Command run:
```bash
/usr/bin/grep -rn -E 'ModelDeliveryWorker\.(pause|cancel|enqueueRemove|resume|cancelCaptured|isPausedTransfer)' app/src/
/usr/bin/grep -rn -E 'formatModelBytes|formatBytes' app/src/
/usr/bin/grep -rn 'quarantine' app/src/
```

- **F5 (Download -> Staging -> Swap Retry):**
  - `ModelDeliveryWorker.doWork` (`ModelDeliveryWorker.kt:144-211`) creates one `store = ModelStorage.deliveryStore(applicationContext)` (`ModelDeliveryWorker.kt:36`), checks `store.hasVerifiedDownload(model)` (`ModelDeliveryWorker.kt:148`), then runs `whenIdle { store.download(...) }` (`ModelDeliveryWorker.kt:170`).
  - `ModelDeliveryStore.download` (`ModelDelivery.kt:283-416`) acquires `synchronized(lock(model))`, calls `reconcileLocked(model, admitFinished = false)` (`ModelDelivery.kt:288`), checks `verifies(staging, model)` (`ModelDelivery.kt` (`verifies`)), streams and hashes each file (`ModelDelivery.kt:311-403`), writes `.verified-receipt`, deletes `.staging-revision`, and calls `admitStaged(model, staging, stagedFilesHashed = true, admission)` (`ModelDelivery.kt:411`).
  - `admission` delegates to `ModelDeliveryWorker.gatedAdmission` (`ModelDeliveryWorker.kt:269-276`) -> `guardedSwap` (`ModelDeliveryWorker.kt:309`) -> `ModelSwap.exclusive` (`ModelSwap.kt:33-47`) + `DictionaryModelLock.withExclusive` (`DICTIONARY_LOCK_WAIT_MS = 2_000L`).
  - When `gatedAdmission` returns `null` (gate busy, `EngineBindings.revokeAll` null, `stopEngines` 5 s timeout, or `DictionaryModelLock` 2 s timeout) or `false` (`isStopped || controls.read(model) != ACTIVE`), `admitStaged` returns `DownloadState.STAGED`.
  - `ModelDeliveryWorker.whenIdle` (`ModelDeliveryWorker.kt:317-327`) loops `delay(1_000)` only `while (!ModelSwapGate.main.idle)` and immediately retries `attempt()` when `idle == true`.
- **F6 (Integrity Mismatch -> Quarantine -> Recovery / Footprint):**
  - Producer: `ModelDeliveryStore.quarantine` (`ModelDelivery.kt:556-559`) called on checksum/length mismatch (`ModelDelivery.kt:396`) creates `File(root, ".${model.id}.download.quarantine-$stamp")`.
  - Consumers reading the directory: `ModelDeliveryStore.hasArtifacts` (`ModelDelivery.kt:203`, used by `DictionaryConsent.filesRetained` at `DictionaryConsent.kt:107`), `ModelDeliveryStore.cleanupArtifacts` (`ModelDelivery.kt:541-544`, called only by `remove` -> `repair`), and `ModelFootprint.measureFolder` (`ModelFootprint.kt:116-127`, reports quarantines as `unclaimed` space on `StoragePage.kt:107`).
  - Promotion paths: `admitStaged` (`ModelDelivery.kt:419-437`, used by `download` and `adoptExisting`) and `reconcileLocked` (`ModelDelivery.kt:228-248`, used by `ModelBootstrapApplication.kt:211-233` and `ModelDeliveryWorker.settleInterruptedAdmission`).
- **F8 (UI Action -> Worker Control -> Disk/WorkManager):**
  - All callers of `pause`, `cancel`, `enqueueRemove`, `cancelCaptured` enumerated via grep across `app/src/`:
    - `TranscriptionScreen.kt:97` -> `ModelDeliveryWorker.pause(context, model)` (**ONLY non-coroutine main-thread caller!**)
    - `TranscriptionScreen.kt:105` -> `ModelDeliveryWorker.launch { ModelDeliveryWorker.enqueueRemove(context, engine.descriptor) }` (already `suspend` IO)
    - `OnboardingViewModel.kt:155` -> inside `downloadAction { ... }` (`withContext(Dispatchers.IO)` `suspend` lambda)
    - `PolishLocalControls.kt:206, 237` -> inside `request(...) { ... }` (`ModelDeliveryWorker.launch`, `suspend` IO)
    - `ModelDeliveryNotification.kt:174-176` -> inside `ModelDeliveryWorker.launch { ... }` (`goAsync`, `suspend` IO)
    - `DictionaryViewModel.kt:137` -> inside `ModelDeliveryWorker.launch { ... }` (`suspend` IO)
    - `DictionaryConsent.kt:228` -> inside `withContext(Dispatchers.IO) { runCatching { ModelDeliveryWorker.cancelCaptured(app, ids) } }` (`suspend` IO)
    - `app/src/test/` and `app/src/androidTest/`: zero direct calls to `ModelDeliveryWorker.pause`, `cancel`, `enqueueRemove`, or `cancelCaptured`.
- **F10 (HTTP Stream -> Disk -> Integrity Check):**
  - `HttpsRangeTransport.open` (`ModelDeliveryWorker.kt:405-445`) returns a `FilterInputStream` whose `close()` disconnects `HttpURLConnection`.
  - `ModelDeliveryStore.download` (`ModelDelivery.kt:369-400`) reads into a `ByteArray(64 * 1024)` and writes to `FileOutputStream(part, offset > 0)` without checking `entry.expectedBytes` inside the loop.
- **F12 (Progress Bytes -> Notification Text):**
  - `ModelDeliveryNotification.build` (`ModelDeliveryNotification.kt:60`) formats `"${formatBytes(bytes)} of ${formatBytes(total)}"` using `ModelDeliveryNotification.formatBytes` (`ModelDeliveryNotification.kt:141`).
  - All in-app UI surfaces (`ModelCards.kt:93, 231-232`, `PolishLocalControls.kt:112, 163, 229, 595`, `StoragePage.kt:98, 107, 111`, `SpeechEngineCard.kt:88, 164, 221`, `ReadinessDiagnostics.kt:250, 261, 266`, `ModelUpdatePrompt.kt:39`, `OnboardingScreen.kt:174, 177`) use `ui/ModelCards.kt:183-188` (`formatModelBytes`).

### 2. Find the existing authority before proposing one

- **Directory deletion:** `ModelTree.delete` (`ModelTree.kt:21-43`) is the sole approved tree-deletion authority (`RULE: never-unattended-recursive-delete`, non-link-following walk, checks `Files.notExists(..., NOFOLLOW_LINKS)`). We reuse it directly for `cleanupQuarantines`.
- **File identity stamping:** `ModelDeliveryStore.stampOf` (`ModelDelivery.kt:252-265`) and `Checked` (`ModelDelivery.kt:165`) already implement the `BasicFileAttributes` `(fileKey, lastModifiedTime, size)` + receipt verification pattern for `finalDirectory`. We generalize `stampOf` into `directoryStamp` using `LinkOption.NOFOLLOW_LINKS` on both receipt and files.
- **Background control dispatch:** `ModelDeliveryWorker.launch` (`ModelDeliveryWorker.kt:556-565`) is the existing authority for UI buttons invoking suspending `ModelDeliveryWorker` actions on `Dispatchers.IO`.
- **Decimal size formatting:** `ui/ModelCards.kt:183-188` (`formatModelBytes`) is in `com.envi.wispr.ui`, which `com.envi.wispr.models` cannot import without violating `RULE: architecture-definition-of-done` (no upward dependency from `models/` to `ui/`). `ModelDeliveryNotification.formatBytes` remains the models-layer notification formatter aligned to the exact same decimal formula, and unit tests assert parity between `ModelDeliveryNotification.formatBytes` and `formatModelBytes`.
- **Consolidation:** `ModelDeliveryStore.directoryStamp` consolidates `stampOf(model)` and staging-stamp computation into one single helper; `ModelDeliveryNotification.contentText` consolidates notification text generation into one testable helper. `ModelDeliveryWorker` control methods (`pause`, `cancel`, `enqueueRemove`, `cancelCaptured`) are consolidated onto the same `suspend` + `withContext(Dispatchers.IO)` contract as `submit`, `enqueueDictionary`, and `reapplyNetwork`.

### 3. Read prior attempts and live direction

- `.claude/knowledge/model-delivery.md` (`FACT: the-ui-states`, `RULE: downloads-are-unique-work-that-verifies-before-admitting`):
  - Decimal units are binding since `#89`, pinned by `PolishLadderTest.sizesAreInTheDecimalUnitsTheRestOfThePhoneUses`.
  - Updates keep the previous revision dictating (`#108`) and apply via `ModelSwap.exclusive`; `ModelDeliveryUi` must never offer Repair over `staleInstalled` (`ModelDeliveryUiTest.aFailedUpdateNeverOffersRepairOverTheInstalledModel`).
  - `ModelSwapGateTest.everyEngineBindAndFolderWriteGoesThroughTheSwap` (`ModelSwapGateTest.kt:97-115`) is a source-level drift guard asserting exact call counts for `admission = { mutation -> gatedAdmission(model, controls, mutation) }` (currently `2`) and `ModelSwap.exclusive(` (`1`) in `ModelDeliveryWorker.kt`. Updating it to `3` when adding `admitVerifiedStaging` keeps the guard honest and stronger.
  - `ComponentMemberVisibilityTest.kt` and `scripts/check-visibility.py` enforce `internal`/`private` on all top-level and `ModelDeliveryWorker` companion declarations.

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

- **Main process vs `:asr` / `:polish` / `:dictionary`:** Only the main process runs `ModelDeliveryWorker` and `ModelSwap.exclusive`. Engines read `finalDirectory` and perform their own full SHA-256 `usableDescriptor` check before loading; they never touch `.download` or `.quarantine-*`.
- **Per-worker-attempt vs cross-restart trust (F5):** An in-memory staging stamp (`verifiedStaging`) on a `ModelDeliveryStore` instance must NEVER be persisted to disk or shared across `ModelDeliveryStore` instances. A fresh worker attempt or restarted process constructs a fresh `ModelDeliveryStore` and performs one full SHA-256 verification before reusing staging.
- **WorkManager `isStopped` vs user Pause/Cancel (F5):** During `whenIdle`, WorkManager stopping the worker (e.g., Wi-Fi loss or Doze) sets `isStopped == true`, which must return `null` -> `Result.retry()` rather than permanently failing as `DownloadState.CANCELLED`. Only explicit `ModelDeliveryControlState.PAUSED` / `CANCELLED` in `ModelDeliveryControlStore` terminate `admitVerifiedStaging` with `PAUSED` / `CANCELLED`.
- **Swap gate hold duration (F6):** Deleting a 668 MB `.quarantine-*` folder must run AFTER `admission { ... }` exits `ModelSwap.exclusive` (while still holding `synchronized(lock(model))`), so `ModelSwapGate.main` reopens immediately and dictation is not blocked by flash unlink latency.
- **Stream close before rename (F10):** On byte-cap overrun, `output.use` and `input.use` must close (disconnecting `HttpURLConnection` and closing `.part`) BEFORE `quarantine` renames `staging`.
- **Main thread vs `Dispatchers.IO` (F8):** `synchronized(dictionarySubmissions)` is held across blocking WorkManager `.result.get()` SQLite transactions; calling `pause` on main can deadlock or ANR the UI. Making control methods `suspend` with `withContext(Dispatchers.IO)` enforces off-main execution at compile time.

### 5. Prove the high-risk premises

- **Premise 1 (every caller of `pause`/`cancel`/`enqueueRemove`/`cancelCaptured` is already in a `suspend` context except `TranscriptionScreen.kt:97`):** Verified by `/usr/bin/grep -rn -E 'ModelDeliveryWorker\.(pause|cancel|enqueueRemove|resume|cancelCaptured|isPausedTransfer)' app/src/` — all 7 remaining call sites live inside `ModelDeliveryWorker.launch`, `OnboardingViewModel.downloadAction`, or `DictionaryConsent`'s `withContext(Dispatchers.IO)`.
- **Premise 2 (`reconcileLocked(model, admitFinished = false)` has zero side effects when `!oldPresent`):** Verified at `ModelDelivery.kt:228-248`: line 232 returns `false` without calling `ModelTree.delete(old)`; line 233 yields `finished = null`; line 243 returns `false` if `finalPresent`; line 246 returns `false` because `!oldPresent` implies `!Files.isDirectory(old, NOFOLLOW_LINKS)`.
- **Premise 3 (quarantine prefix `.${model.id}.download.quarantine-` cannot collide across models):** `ModelDescriptor.isAvailable` guarantees `id` has no path separators or `..`; the literal `.download.quarantine-` suffix delimits `model.id`, separating e.g. `demo` from `demo-shards`.

---

## 3. Design

### F5: Decouple Verification from Swap Retry + Exponential Backoff

1. **`ModelDelivery.kt` (`ModelDeliveryStore`):**
   - Extract `private fun directoryStamp(directory: File, model: ModelDescriptor): String?` checking `!Files.isSymbolicLink(directory.toPath())`, exact entry name set (`model.files + RECEIPT`), non-symlink `receipt` matching `receiptText(model)`, and `Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)` confirming `isRegularFile && size() == entry.expectedBytes` and recording `${entry.name}:${attributes.fileKey()}:${attributes.lastModifiedTime()}:${attributes.size()}`. Delegate `stampOf(model)` to `directoryStamp(finalDirectory(model), model)`.
   - Add per-instance `private val verifiedStaging = HashMap<String, Checked>()` (accessed strictly under `synchronized(lock(model))`), plus helpers `matchesVerifiedStaging(staging, model)` and `rememberVerifiedStaging(staging, model, before)`.
   - In `reconcileLocked(model, admitFinished)`: short-circuit `if (!oldPresent && !admitFinished) return false` before hashing `final`. Invalidate `verifiedStaging.remove(model.id)` whenever `finished` is moved.
   - In `hasVerifiedDownload(model)`: capture `before = directoryStamp(staging, model)`, run `verifies(staging, model)`, and if true call `rememberVerifiedStaging(staging, model, before)` (avoiding a redundant second 668 MB hash when `download()` runs immediately after on the same `store`).
   - In `download(...)`:
     - On the fast path (`staging` already complete): check `matchesVerifiedStaging(staging, model) || verifies(staging, model)` (recording `rememberVerifiedStaging` when `verifies` runs). Before calling `admitStaged`, check `control.isCancelled()` / `control.isPaused()` so paused/cancelled controls exit without stopping engines.
     - Before modifying/deleting `staging` for transfer: `verifiedStaging.remove(model.id)`.
     - After writing `RECEIPT` and deleting `.staging-revision`: check `control.isCancelled()` / `control.isPaused()`; then call `rememberVerifiedStaging(staging, model, directoryStamp(staging, model))` and `admitStaged(...)`.
   - Add `internal fun admitVerifiedStaging(model: ModelDescriptor, control: DownloadControl = object : DownloadControl {}, admission: (mutation: () -> Boolean) -> Boolean? = { it() }): DownloadStatus`:
     - Under `synchronized(lock(model))`: validate `model.isAvailable`, check `control.isCancelled()` -> `CANCELLED`, `control.isPaused()` -> `PAUSED` (never converting `control.isStopped()` to `CANCELLED`, so WorkManager stops still trigger `Result.retry()`).
     - Call `reconcileLocked(model, admitFinished = false)`: if it changed anything and `verifies(finalDirectory(model), model)`, clear `verifiedStaging` and return `READY`.
     - If `!matchesVerifiedStaging(staging, model)`: clear `verifiedStaging.remove(model.id)`, fall back to `before = directoryStamp(staging, model)` + `verifies(staging, model)`. If valid, remember it; otherwise if `verifies(finalDirectory(model), model)` return `READY`, else return `DownloadStatus(DownloadState.FAILED, stagedBytes(model).coerceAtMost(total), total, message = "staged model is unavailable", reason = DeliveryFailureReason.STAGING_FAILED)`.
     - Call `admitStaged(model, staging, stagedFilesHashed = true, admission)`; clear `verifiedStaging` on `READY` or `IOException`, keep on `STAGED`.
   - In `remove(model)` and `quarantine(...)`: clear `verifiedStaging.remove(model.id)`.
2. **`ModelDeliveryWorker.kt`:**
   - Extract `internal suspend fun <T : Any> awaitIdleSwap(...)` with parameters (`isStopped`, `isIdle`, `nowMs`, `sleep`, `timeoutMs`, `initialBackoffMs` = `1_000L`, `maxBackoffMs` = `10_000L`, `attempt`):
     - When `attempt()` returns `null` and `isIdle()` is `true`: sleep `minOf(idleBackoffMs, remaining)` (`idleBackoffMs`) and double `idleBackoffMs` up to `maxBackoffMs` (`1s -> 2s -> 4s -> 8s -> 10s`). If `!isIdle()` becomes true afterwards, wait in `initialBackoffMs` ticks until idle and reset `idleBackoffMs = initialBackoffMs`.
     - When `attempt()` returns `null` and `isIdle()` is `false`: reset `idleBackoffMs = initialBackoffMs` and wait in `initialBackoffMs` ticks until `isIdle()` is `true`, stopped, or timed out.
   - Delegate `whenIdle(attempt)` to `awaitIdleSwap(...)`.
   - Extract `internal suspend fun runDeliveryPreflightAndTransfer(...)` so `doWork()` calls the exact production sequence from quarantine reclamation and storage preflight (`reclaimQuarantines` -> `resumableBytes` -> `hasVerifiedDownload` -> `availableBytes` check -> single `store.download(...)` -> if `STAGED`, publish `STAGED` progress + ongoing notification with Pause/Cancel/workId and loop `awaitIdleSwap` over `store.admitVerifiedStaging(...)`), allowing JVM tests to drive the full worker path end to end without Android `WorkManager` scaffolding.
   - Add a read-only `onFileHashed: () -> Unit = {}` observer parameter on `ModelDeliveryStore` (cannot bypass or weaken verification; solely counts invocations of `sha256`) so JVM tests measure exact SHA-256 invocations across preflight + download + deferred admission retries.

*Alternatives rejected:*
- Using a global process-wide static verified-staging cache across `ModelDeliveryStore` instances: rejected because a fresh worker retry should re-verify on disk once rather than trusting an older attempt's memory state.
- Passing an opaque token between `download` and `admitVerifiedStaging`: unnecessary API surface when a single `ModelDeliveryStore` instance already owns both calls in `doWork` and already uses the `Checked` pattern.
- Moving `formatModelBytes` out of `ui/ModelCards.kt` into `models/`: rejected for this PR because `ui/ModelCards.kt` is outside our exclusive file ownership; kept as a non-blocking follow-up in §13b while pinning exact parity in `ModelDeliveryNotificationTest`.

### F6: Explicit Quarantine Cleanup via `ModelTree.delete`

- Add `private fun cleanupQuarantines(model: ModelDescriptor): Boolean` and `internal fun reclaimQuarantines(model: ModelDescriptor): Boolean = synchronized(lock(model)) { cleanupQuarantines(model) }` in `ModelDeliveryStore`: enumerates `root.listFiles()` matching `".${model.id}.download.quarantine-"` and deletes each entry explicitly via `ModelTree.delete(it)`.
- Call `store.reclaimQuarantines(model)` at the start of an active download/update/adoption attempt in `ModelDeliveryWorker.doWork()` (after `PAUSED`/`CANCELLED` checks, **before** sampling `StatFs(root.path).availableBytes < required`), and also on the already-verified fast path (`if (store.isVerified(model))`). This preserves both the installed `finalDirectory` and resumable `.${model.id}.download` staging while freeing failed-update quarantine bytes before the storage preflight decides whether the retry fits.
- Update `quarantine(model: ModelDescriptor, staging: File, stamp: Long)`: clear `verifiedStaging.remove(model.id)`, call `cleanupQuarantines(model)` first (bounding disk usage to at most one diagnostic quarantine per model across repeated failures and avoiding same-millisecond rename collisions), then rename `staging` to `File(root, "${staging.name}.quarantine-$stamp")`; if `renameTo` returns `false`, delete `staging` via `ModelTree.delete(staging)` so corrupt bytes cannot be resumed.
- In `admitStaged(...)`: after `admission { ... }` returns `true` (so `ModelSwapGate.main` is already open again, while `synchronized(lock(model))` is still held), call `cleanupQuarantines(model)`.
- In `reconcileLocked(model, admitFinished)`: after `finished.renameTo(final)` promotes a verified model, call `cleanupQuarantines(model)`.

### F8: Off-Main `ModelDeliveryWorker` Controls

- Change `ModelDeliveryWorker.pause`, `cancel`, `enqueueRemove`, and `cancelCaptured` to `internal suspend fun` wrapped in `withContext(Dispatchers.IO) { synchronized(dictionarySubmissions) { ... } }`.
- Update `TranscriptionScreen.kt:97` from `ModelDeliveryWorker.pause(context, model)` to `ModelDeliveryWorker.launch { ModelDeliveryWorker.pause(context, model) }`.

### F10: Streaming Byte Cap Inside `ModelDeliveryStore.download()`

- Inside `ModelDeliveryStore.download()` read loop, immediately after `val count = input.read(buffer); if (count < 0) break`, check:
  ```kotlin
  if (count > entry.expectedBytes - offset) {
      exceededExpectedBytes = true
      break
  }
  ```
- Loop invariant `0L <= offset <= entry.expectedBytes` guarantees `entry.expectedBytes - offset >= 0L` without `Long` overflow.
- Breaking exits both `output.use` and `input.use` cleanly (closing `.part` and calling `HttpURLConnection.disconnect()`).
- Immediately after `response.stream.use`, if `exceededExpectedBytes`, call `quarantine(model, staging, now())` and return `DownloadStatus(DownloadState.REPAIR_NEEDED, verifiedBytes + offset, total, "model integrity check failed", DeliveryFailureReason.INTEGRITY_MISMATCH)` without running `sha256(part)`.

### F12 & F5 Notification Controls in `ModelDeliveryNotification`

- Change `ModelDeliveryNotification.formatBytes(bytes: Long): String` to `internal`, clamp negative inputs via `coerceAtLeast(0L)`, divide by `1_000_000_000.0` (`>= 1_000_000_000L`), `1_000_000.0` (`>= 1_000_000L`), or `1_000L`, and use `"%.1f GB".format(...)` / `"%.1f MB".format(...)` in the default locale (matching `ui/ModelCards.kt:183-188`). Remove unused `java.util.Locale` import.
- Extract `internal fun contentText(bytes: Long, total: Long, state: DownloadState, reason: String? = null): String`, `internal fun isOngoing(state: DownloadState): Boolean`, and `internal fun transferActionSpec(model: ModelDescriptor, state: DownloadState): Pair<String, String>?` (returning label + action constant `ACTION_PAUSE` / `ACTION_RESUME`) called by `build(...)`.
- For `DownloadState.STAGED` (while the worker is still active waiting for idle admission): keep `.setOngoing(true)` and preserve the exact same Pause eligibility (`"Pause" to ACTION_PAUSE` for speech and dictionary models, `null` for `LocalPolishModel`) + Cancel + `workId` (`EXTRA_WORK_ID` and `envi-transfer://$workId/$action` data URI) as `DownloadState.DOWNLOADING` / `DownloadState.VERIFYING`, so tapping Pause on the staged notification carries the active `workId` through to `ModelDeliveryCancelReceiver` and reaches Paused before admission.

---

## 3b. MANDATORY for placement-affecting plans — ownership justification

`admitVerifiedStaging` and `cleanupQuarantines` live on `ModelDeliveryStore` because it owns `synchronized(lock(model))`, staging verification, and all model directory mutations; the alternative was putting staging-stamp checks or quarantine deletion in `ModelDeliveryWorker`, which would split filesystem locking across two classes and race with `reconcile`/`remove`. `awaitIdleSwap` lives in `ModelDeliveryWorker.kt` because `ModelDeliveryWorker` owns `whenIdle` and `ModelSwapGate.main` waiting; the alternative was modifying `ModelSwap.kt` (outside our exclusive file ownership and mixes sync swap execution with coroutine backoff policy).

---

## 4. MANDATORY — contract deltas

- `ModelDeliveryStore.reclaimQuarantines(model)`: new `internal` method that deletes `.${model.id}.download.quarantine-*` via `ModelTree.delete` under `synchronized(lock(model))` without touching `finalDirectory` or `.${model.id}.download`, called by `ModelDeliveryWorker` before sampling `StatFs` available space so a failed update never blocks its own retry.
- `ModelDeliveryStore.admitVerifiedStaging(model, control, admission)`: new `internal` method that retries admission of a staged download using a per-instance verified file-identity stamp (falling back to full SHA-256 verification if the stamp is absent or changed), honoring user `PAUSED`/`CANCELLED` controls without converting `isStopped` into `CANCELLED`.
- `ModelDeliveryStore.download`: now caps bytes written per file at `entry.expectedBytes` during streaming (never writing past `entry.expectedBytes`; closing stream + file and quarantining immediately as `REPAIR_NEEDED` / `INTEGRITY_MISMATCH`), cleans up prior quarantines upon promotion (`READY`) or new quarantine, and avoids redundant hashing of `final` when `.old` is absent.
- `ModelDeliveryWorker.pause`, `cancel`, `enqueueRemove`, `cancelCaptured`: now `internal suspend fun` executing on `Dispatchers.IO`; synchronous non-coroutine invocation from the main thread is rejected at compile time.
- `ModelDeliveryWorker` `awaitIdleSwap` & `runDeliveryPreflightAndTransfer`: `internal suspend` helpers backing `whenIdle` and `doWork`, adding exponential backoff (`1 s -> 2 s -> 4 s -> 8 s -> 10 s`) when `ModelSwapGate.main.idle == true` while `attempt()` returns `null`, reclaiming quarantines prior to the free-space check, and calling `store.download` once followed by `admitVerifiedStaging` retries.
- `ModelDeliveryNotification.formatBytes`, `contentText`, `isOngoing`, & `transferActionSpec`: `internal` helpers formatting byte sizes in decimal (`1_000`) units in the default locale matching `formatModelBytes`, and keeping `DownloadState.STAGED` ongoing with the same Pause (`ACTION_PAUSE`) / Cancel / `workId` controls as `VERIFYING`.

---

## 5. MANDATORY — end-to-end state and lifecycle audit

Enumerating async edge cases across the six mandatory classes (`RULE: async-edge-case-enumeration`):

1. **Interrupted (WorkManager stops worker mid-download or mid-`whenIdle`, or process death during swap/cleanup):**
   - Mid-`whenIdle` with `isStopped == true`: `awaitIdleSwap` checks `isStopped()` before/after sleep and returns `null`; `admitVerifiedStaging` does not map `isStopped` to `CANCELLED`; `doWork()` clears notification and returns `Result.retry()`. Verified in `ModelDeliveryWorker.kt:170-211`.
   - Process death between `admission` succeeding and `cleanupQuarantines`: `final` is already atomically promoted; any leftover quarantine is cleaned on the next `quarantine`, `remove`, or `reconcileLocked` promotion.
   - Process death mid-streaming before byte cap: existing `.part` stays `<= entry.expectedBytes` and resumes cleanly on next attempt (`ModelDelivery.kt:349-362`).
2. **Deleted (staging or final deleted externally or by concurrent `remove` between `whenIdle` retries):**
   - `directoryStamp(staging, model)` returns `null` -> `matchesVerifiedStaging` is `false` -> `verifies(staging, model)` is `false` -> checks `verifies(finalDirectory(model), model)` (returns `READY` if another path admitted it) else returns `FAILED` (`STAGING_FAILED`). Enumerated, guarded.
3. **Mutated (file in staging modified, replaced, truncated, or swapped to a symlink between `download` and `admitVerifiedStaging`):**
   - `directoryStamp` checks `NOFOLLOW_LINKS` on directory, receipt, and every file plus `(fileKey, lastModifiedTime, size)` and exact directory file set; any mutation invalidates `matchesVerifiedStaging` and triggers full `verifies(staging, model)` which refuses tampered bytes.
4. **Concurrent (two models downloading simultaneously, UI `pause` racing `enqueueDictionary`/`enqueueRemove`, or `installedDescriptor` reading during download):**
   - Per-model `MODEL_OPERATION_LOCKS` preserves cross-model concurrency (`ModelDelivery.kt:88-90`).
   - `verifiedStaging` is accessed strictly inside `synchronized(lock(model))`.
   - `pause`/`cancel`/`enqueueRemove`/`cancelCaptured` acquire `synchronized(dictionarySubmissions)` exclusively on `Dispatchers.IO`, never blocking the main UI thread (`TranscriptionScreen.kt:97` now calls `ModelDeliveryWorker.launch`).
5. **Absent (staging missing, quarantine list empty, `listFiles()` returning null, `total == 0` in notification):**
   - `cleanupQuarantines` returns `true` if `root.listFiles()` is `null` or empty (fail-safe no-op).
   - `admitVerifiedStaging` returns `FAILED` (`STAGING_FAILED`) if staging is absent and final is unverified (fail-closed, never admits).
   - `ModelDeliveryNotification.contentText` renders `"Preparing download"` when `total <= 0`.
6. **Stale (stale `workId` on dictionary notification Pause/Cancel, stale `ModelDeliveryStore` instance, or previous revision installed during update):**
   - Dictionary `ownsActiveTransfer` / `isPausedTransfer` checks in `pause`/`cancel` remain unchanged inside `synchronized(dictionarySubmissions)`.
   - A new `ModelDeliveryWorker.doWork()` creates a fresh `ModelDeliveryStore` with an empty `verifiedStaging`, so a new run never trusts a prior attempt's cache.
   - When `staleInstalled == true`, a failed update still leaves `final` untouched and offers `UPDATE` (`ModelDeliveryUi.kt:99-103`), and the subsequent successful update cleans up the quarantine.

Other populations checked:
- All callers of `ModelDeliveryWorker.pause`, `cancel`, `enqueueRemove`, `cancelCaptured` in `app/src/`: 7 files enumerated in §2.5.1; only `TranscriptionScreen.kt:97` was non-suspend on main.
- All user-visible byte formatters in `app/src/main/`: `ui/ModelCards.kt` (`formatModelBytes`, already decimal) and `ModelDeliveryNotification.kt` (`formatBytes`, fixed here); enumerated, none else found.
- All `ModelDeliveryWorker` `whenIdle` call sites: 5 sites (`remove`, `repair`, `adoptExisting`, `download` staged retry, `settleInterruptedAdmission`); all inherit `awaitIdleSwap` backoff.

---

## 6. MANDATORY — downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| `ModelDeliveryWorker.pause` becomes `suspend` on `Dispatchers.IO` | `TranscriptionScreen.kt:97` | Calls `pause` synchronously on UI main thread | Launch via `ModelDeliveryWorker.launch { ModelDeliveryWorker.pause(context, model) }` | Yes | Compile + `ModelDeliveryWorkerTest` drift/suspend guard |
| `ModelDeliveryWorker.pause` becomes `suspend` | `OnboardingViewModel.kt:155`, `ModelDeliveryNotification.kt:174` | Called inside `suspend` IO lambdas | Identical runtime behavior, guaranteed IO dispatcher | No | Compile + unit tests |
| `ModelDeliveryWorker.cancel` / `enqueueRemove` / `cancelCaptured` become `suspend` | `PolishLocalControls.kt:206,237`, `TranscriptionScreen.kt:105`, `DictionaryViewModel.kt:137`, `ModelDeliveryNotification.kt:176`, `DictionaryConsent.kt:228` | Called inside `suspend` IO lambdas | Identical runtime behavior, guaranteed IO dispatcher | No | Compile + unit tests |
| `ModelDeliveryStore.admitVerifiedStaging` + `awaitIdleSwap` | `ModelDeliveryWorker.doWork` | Re-runs `store.download` (668 MB SHA-256) every 1 s when `idle == true` & swap returns `null` | Runs `store.download` once, retries `admitVerifiedStaging` with 1s..10s backoff and zero re-hashing | Yes | `ModelDeliveryStoreTest`, `ModelSwapGateTest`, `ModelDeliveryWorkerTest` |
| `cleanupQuarantines` on `quarantine` / `admitStaged` / `reconcileLocked` | `ModelFootprint.measureFolder`, `StoragePage`, `DictionaryConsent.filesRetained` | Quarantines leak forever as `unclaimed` space after update retries | At most one quarantine prior to recovery; zero quarantines after promotion | No (store-internal) | `ModelDeliveryStoreTest` |
| Streaming byte cap in `ModelDeliveryStore.download` | `ModelDeliveryWorker`, `DeliveryFailureReason` | Writes unbounded bytes until `ENOSPC` (`DISK_FULL`) | Stops within 1 buffer, writes `<= expectedBytes`, quarantines as `INTEGRITY_MISMATCH` | No (store-internal) | `ModelDeliveryStoreTest` |
| Decimal `ModelDeliveryNotification.formatBytes` | Android notification shade (`ModelDeliveryNotification.build`) | Displays binary MiB (~5% smaller, `Locale.US`) | Displays decimal MB/GB in default locale matching `formatModelBytes` | Yes | `ModelDeliveryNotificationTest` |

---

## 7. MANDATORY — failure-mode x caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| Swap returns `null` while `idle == true` | `EngineBindings` / `ModelSwap.stopEngines` / `DictionaryModelLock` | `ModelDeliveryWorker.doWork` | Notification: `"Downloaded. Applies when dictation is idle"`; card stays active | Complete verified files remain in `.${model.id}.download` | `awaitIdleSwap` backs off 1s..10s up to 10 min, then `Result.retry()` |
| Staged files missing or tampered during `whenIdle` | External deletion / corruption | `ModelDeliveryStore.admitVerifiedStaging` | `"model download failed"` / Retry | Unverified staging never promoted | User Retry re-downloads cleanly |
| Oversized stream (`> expectedBytes`) | Misconfigured CDN / proxy | `ModelDeliveryStore.download` | `"Repair needed"` (fresh) or `"Update failed"` (stale installed); reason `"model integrity check failed"` | Staging quarantined (`.part <= expectedBytes`); existing `final` untouched | User Repair or Update |
| Repeated checksum failures on update | Corrupt transport | `ModelDeliveryStore.quarantine` | `"Update failed"` (`ModelUiAction.UPDATE`) | Previous quarantine deleted before new one created (at most 1 quarantine on disk) | Next successful Update deletes quarantine |
| `quarantine` `renameTo` fails | Filesystem error | `ModelDeliveryStore.quarantine` | `"Repair needed"` / `"Update failed"` | Corrupt `staging` deleted via `ModelTree.delete` so corrupt `.part` is never resumed | User Retry/Repair/Update |
| `pause` fails on IO thread | Storage error writing `.state` | `TranscriptionScreen.kt:97` via `ModelDeliveryWorker.launch` | Logged via `DebugLogger.warn`, UI never freezes or crashes | Previous control state unchanged | User can tap Pause again |

---

## 8. MANDATORY — caller-visible signals audit

- `DownloadState.STAGED`: emitted via `setProgressAsync` and now also `ModelDeliveryNotification.notify(..., DownloadState.STAGED, workId = id)` (using the existing `"Downloaded. Applies when dictation is idle"` copy at `ModelDeliveryNotification.kt:54`, keeping `ongoing = true` and the same Pause/Cancel/`workId` controls as `VERIFYING`) once `store.download` finishes staging and enters `whenIdle`.
- `DeliveryFailureReason.INTEGRITY_MISMATCH`: emitted on streaming byte-cap overrun (same signal and message `"model integrity check failed"` as post-EOF mismatch, replacing spurious `DISK_FULL`).
- `.${model.id}.download.quarantine-*` directory presence: still present immediately after a single failed download (`hasArtifacts == true`), bounded to at most 1 directory across repeated failures, and absent after successful `admitStaged` or `reconcileLocked` promotion.
- Notification progress text: `"${formatBytes(bytes)} of ${formatBytes(total)}"` now matches `formatModelBytes` decimal output.

---

## 9. MANDATORY — fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| `admitVerifiedStaging` stamp miss | `verifies(staging, model)` | On-disk staging files + `.verified-receipt` | Full byte-length + SHA-256 verification against compiled manifest | Exact file set, non-symlink, matching receipt and SHA-256 | Check `verifies(finalDirectory(model), model)`, else return `FAILED` (`STAGING_FAILED`) | `ModelDeliveryWorker` |
| Oversized download over installed model | Existing `finalDirectory(model)` | App-private verified previous revision | Never touched during download or quarantine | `usableDescriptor(model)` matches `previous` | Fresh install stays `REPAIR_NEEDED` | `AsrService`, `PolishService`, `ModelDeliveryUi` |
| `quarantine` rename failure | `ModelTree.delete(staging)` | Non-link-following `Files.walkFileTree` | Ensures corrupt `.part` cannot survive to be resumed | `Files.notExists(staging, NOFOLLOW_LINKS)` | Next `download` discards unstamped/corrupt staging | `ModelDeliveryStore` |

---

## 10. File-by-file changes

All files are within exclusive assignment ownership:

1. `app/src/main/java/com/envi/wispr/models/ModelDelivery.kt` — add `directoryStamp`, per-instance `verifiedStaging`, read-only `onFileHashed` observer, `admitVerifiedStaging`, `!oldPresent && !admitFinished` short-circuit in `reconcileLocked`, `cleanupQuarantines` / `reclaimQuarantines` called from preflight/`quarantine`/`admitStaged`/`reconcileLocked`, and streaming byte-cap guard inside `download()`'s read loop.
2. `app/src/main/java/com/envi/wispr/models/ModelDeliveryWorker.kt` — add `awaitIdleSwap` with 1 s -> 10 s exponential backoff on idle contention; extract `runDeliveryPreflightAndTransfer` reclaiming quarantines before the `StatFs` space check and decoupling single `store.download(...)` call from `whenIdle { store.admitVerifiedStaging(...) }`; make `pause`, `cancel`, `enqueueRemove`, and `cancelCaptured` `suspend` functions on `Dispatchers.IO`.
3. `app/src/main/java/com/envi/wispr/models/ModelDeliveryNotification.kt` — switch `formatBytes` to decimal `1_000` units in default locale (making it `internal`), extract `internal fun contentText`, `isOngoing`, and `transferActionSpec` keeping `STAGED` ongoing with Pause (`ACTION_PAUSE`)/Cancel/`workId`, and remove unused `Locale` import.
4. `app/src/main/java/com/envi/wispr/ui/TranscriptionScreen.kt` — line 97 only: wrap `ModelDeliveryWorker.pause(context, model)` in `ModelDeliveryWorker.launch { ... }`.
5. `app/src/test/java/com/envi/wispr/models/ModelDeliveryStoreTest.kt` — add Product Outcome tests for F5 (zero re-hashing on `admitVerifiedStaging` retries + tamper invalidation), F6 (quarantine cleanup on subsequent promotion and bounded single quarantine across repeated failures), and F10 (streaming byte cap on fresh, resumed, and +1 byte overruns).
6. `app/src/test/java/com/envi/wispr/models/ModelSwapGateTest.kt` — update drift guard for `admitVerifiedStaging` passing through `gatedAdmission` (3 admission sites) and add `awaitIdleSwap` backoff/idle-reset/stop-timeout tests (or in a new `ModelDeliveryWorkerTest.kt` under `app/src/test/java/com/envi/wispr/models/`).
7. `app/src/test/java/com/envi/wispr/models/ModelDeliveryNotificationTest.kt` — add Product Outcome tests pinning decimal units at every boundary, default-locale formatting, parity with `formatModelBytes`, and `contentText` output for S1-mini and Parakeet Ultra.
8. `app/src/test/java/com/envi/wispr/models/ModelDeliveryWorkerTest.kt` — add Product Outcome tests for `awaitIdleSwap` exponential backoff and busy-to-idle reset, plus a reflection/source Drift Guard verifying `pause`, `cancel`, `enqueueRemove`, and `cancelCaptured` are `suspend` functions using `Dispatchers.IO` and `TranscriptionScreen.kt` calls `pause` inside `ModelDeliveryWorker.launch`.

---

## 11. Testing

1. **Class of every new test:**
   - `ModelDeliveryStoreTest` additions (F5 no-rehash on `admitVerifiedStaging` + tamper fallback, F6 quarantine cleanup after update promotion & repeated failures, F10 streaming byte cap): **Product Outcome** — when these fail, the user sees battery/flash thrashing, 668 MB permanent storage leaks, or `ENOSPC` disk exhaustion on bad server streams.
   - `ModelDeliveryWorkerTest` `awaitIdleSwap` backoff tests: **Product Outcome** — when these fail, the user suffers 1-second spin loops on battery when a swap defers while idle.
   - `ModelDeliveryWorkerTest` `pause`/`cancel`/`enqueueRemove`/`cancelCaptured` suspend + `TranscriptionScreen` launch check: **Drift Guard** — pins the off-main IO boundary so a future edit cannot reintroduce main-thread disk writes.
   - `ModelDeliveryNotificationTest` decimal boundary & `contentText` tests: **Product Outcome** — when these fail, the user sees a ~5% wrong download size in the Android notification shade contradicting the in-app card.
   - `ModelSwapGateTest` updated count (`2 -> 3`): **Drift Guard** — pins that `admitVerifiedStaging` cannot bypass `gatedAdmission`.
2. **What revert would turn each red?**
   - Revert `matchesVerifiedStaging` or move `store.download` back inside `whenIdle` -> F5 hash-count test fails (`verifies` count > 1).
   - Revert `awaitIdleSwap` backoff -> F5 backoff test fails (delays remain flat `1_000L`).
   - Revert `cleanupQuarantines` in `admitStaged` or `quarantine` -> F6 tests fail (quarantine folder(s) remain on disk).
   - Revert `suspend` / `Dispatchers.IO` on `pause`/`cancel`/`enqueueRemove` or unwrap `TranscriptionScreen.kt:97` -> F8 reflection/source guard fails.
   - Revert `count > entry.expectedBytes - offset` in `download` -> F10 test fails (bytes written exceeds `expectedBytes` and stream reads past 1 buffer).
   - Revert `1_000` back to `1_024` or restore `Locale.US` in `ModelDeliveryNotification.formatBytes` -> F12 tests fail (`461.8 MB` instead of `484.2 MB`, Germany locale prints `.` instead of `,`).
3. **What is deliberately NOT tested in JVM unit tests, and why?**
   - Android `StrictMode` (external) disk-write violation on a real Compose click and live `NotificationManager` rendering in Android SystemUI require the Android runtime and are covered by emulator UAT in §11.1.

### 11.1 Hardware UAT spec

- **Subsystem:** limb (model delivery & settings UI; shares `ModelSwapGate` with heart path)
- **Recipe:** Run on the local emulator (`EnviousWispr_Android_17`) via `wispr-eyes` (`@uat-verifier` owns execution):
  1. Enable main-thread `StrictMode` (external) disk-write detection (`detectDiskWrites` (external)) in the debug build or verify via trace/StrictMode logcat tag on baseline vs candidate: confirm the baseline `TranscriptionScreen` Pause click reports the synchronous `ModelDeliveryControlStore.write` on the main thread, while the candidate produces zero main-thread disk-write violation on the same Pause click.
  2. Launch EnviousWispr, open Transcription, start downloading an optional speech model (Cohere Small), and inspect notification text (`dumpsys notification`) to confirm formatted size matches decimal MB shown on the card (`488.5 MB` for Cohere Small or `667.8 MB` for Parakeet Ultra, never binary MiB).
  3. Tap Pause on the Transcription screen during the active transfer -> confirm UI reaches Paused with zero StrictMode disk-write violation from that path -> tap Resume -> confirm model reaches Ready.
  4. Hold admission until a speech transfer publishes its `STAGED` notification: verify the posted notification is ongoing and includes Pause and Cancel, tap Pause in the notification shade while admission is held, require the Transcription card to show Paused and the model to remain unadmitted, and verify the staged dictionary Pause action carries the active `workId` (`EXTRA_WORK_ID` + data URI) through to `ModelDeliveryCancelReceiver`.
  5. Verify app-private `no_backup/models/` contains zero orphaned `.quarantine-*` folders once Ready.
- **Expected observation:** Decimal MB matches between notification and card, Pause transitions to Paused with zero main-thread StrictMode disk-write violation followed by Resume -> Ready, and `no_backup/models/` has zero leftover `.quarantine-*` directories once Ready.
- **Phone state to restore afterwards:** Disposable emulator only; remove test download if staged.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `ModelDeliveryStoreTest` F5 re-hash & tamper tests | Product Outcome | `admitVerifiedStaging` hashes 0 extra times on retries and still rejects mutated staging | Remove `matchesVerifiedStaging` or `directoryStamp` |
| `ModelDeliveryStoreTest` F6 quarantine cleanup tests | Product Outcome | Failed update leaves <= 1 quarantine, `reclaimQuarantines` frees space without touching final/staging, and successful promotion deletes all quarantines | Remove `cleanupQuarantines` / `reclaimQuarantines` calls |
| `ModelDeliveryStoreTest` F10 streaming byte-cap tests | Product Outcome | Oversized stream stops within 1 buffer, writes `<= expectedBytes`, closes stream, returns `INTEGRITY_MISMATCH` | Remove `count > entry.expectedBytes - offset` |
| `ModelDeliveryWorkerTest` worker preflight-to-admission sequence tests | Product Outcome | Full `runDeliveryPreflightAndTransfer` with pre-existing complete staging + 2 deferred idle swaps + 3rd succeeding asserts `store.download` is entered **1** time and retries enter `store.admitVerifiedStaging` (**3** times: 2 deferred + 1 succeeded) even with stamp reuse enabled, does **1** total full staging hash, 0 transport opens, backs off `[1s, 2s]`, reaches `READY`; pause from `STAGED` exits `PAUSED` before admission; tight-storage Update retry reclaims quarantine BEFORE space check and reaches `READY` | Re-route either retry through `download`, skip `hasVerifiedDownload` stamp reuse, move `reclaimQuarantines` after space check, or drop `PAUSED` check in `admitVerifiedStaging` |
| `ModelDeliveryWorkerTest` `awaitIdleSwap` tests | Product Outcome | Idle contention backs off `1s, 2s, 4s, 8s, 10s`; busy->idle resets backoff; stop/timeout exits promptly | Replace backoff with flat `1_000L` |
| `ModelDeliveryWorkerTest` F8 suspend/IO guard | Drift Guard | `pause`/`cancel`/`enqueueRemove`/`cancelCaptured` are `suspend` on `Dispatchers.IO`; `TranscriptionScreen` launches `pause` | Drop `suspend` or unwrap `TranscriptionScreen.kt:97` |
| `ModelDeliveryNotificationTest` F12 & F5 notification tests | Product Outcome | Notification formats decimal MB/GB in default locale matching `formatModelBytes`, and `STAGED` stays ongoing with the same Pause eligibility as `VERIFYING` | Restore `1_024`, `Locale.US`, or drop `STAGED` from ongoing/Pause |
| `ModelSwapGateTest` updated admission count | Drift Guard | All 3 admission calls in `ModelDeliveryWorker` go through `gatedAdmission` | Bypass `gatedAdmission` in `admitVerifiedStaging` |

---

## 12. Blast radius & rollback

- **Modules touched:** `:app` (`com.envi.wispr.models`, 1 line in `com.envi.wispr.ui.TranscriptionScreen`, and JVM tests under `app/src/test/java/com/envi/wispr/models/`) plus this plan doc.
- **Modules deliberately NOT touched:** `:llama-android`, `:mnn-android`, `:accelerator-benchmark`, `EngineBindings.kt`, `ModelSwap.kt`, `PolishService.kt`, `AsrService.kt`, `ModelDeliveryUi.kt`, `ModelCards.kt`, `AndroidManifest.xml`, Room schemas.
- **Exact revert steps:** `git revert <commit-sha>` cleanly restores all 4 production files and tests with zero schema or persisted-file format migration impact.

---

## 13. Ship criteria specific to THIS change

**Target:** Pass if 0 redundant SHA-256 hashes occur across deferred `admitVerifiedStaging` retries, 0 `.quarantine-*` folders remain after a successful update promotion, 0 bytes past `expectedBytes` are written on an oversized stream, `pause`/`cancel`/`enqueueRemove`/`cancelCaptured` execute strictly as `suspend` IO functions, and notification byte formatting equals decimal `formatModelBytes` across all boundaries with 0 unit test failures/errors/skips | Verify: `scripts/measure-tests.sh && scripts/check-visibility.py && scripts/check-cited-symbols.py --base origin/main`

- [ ] Deferred idle model swaps back off (`1s` to `10s`) and do not re-hash staged files on retries while still rejecting tampered staging.
- [ ] Failed updates keep at most one quarantine directory and successful update/adoption/reconcile promotion removes all `.quarantine-*` directories for that model.
- [ ] Tapping Pause on the Transcription screen never runs lock contention or disk I/O on the main UI thread.
- [ ] An oversized download stream aborts within one 64 KiB read buffer, writes at most `expectedBytes`, closes the stream, and quarantines as `INTEGRITY_MISMATCH`.
- [ ] Download notifications show decimal MB/GB in the device locale matching the in-app model cards.

## 13b. Known limits

- **Coarse filesystem timestamp granularity on in-place external tampering during a single worker attempt (F5):** `verifiedStaging` relies on `(fileKey, lastModifiedTime, size)` + exact file set + receipt text inside app-private storage (`no_backup/models/`), matching `ModelDeliveryStore.installedDescriptor`'s existing `stampOf` mechanism. An in-place same-size overwrite by an external root actor within the same filesystem clock tick during an active worker run would still be caught by `AsrService`/`PolishService` full SHA-256 `usableDescriptor` before loading.
- **Pre-existing orphaned `.quarantine-*` folders from earlier app versions where no further update/download/remove runs (F6):** Reclaimed automatically on the next update, download, repair, or remove for that model; no startup sweep of unrelated models is added to avoid unnecessary startup directory churn.
- **Root cause of `EngineBindings.revokeAll()` returning `null` after `onServiceDisconnected` (F1):** Tracked and fixed in a separate PR (`EngineBindings.kt` is outside this PR's file ownership).
- **Single-source consolidation of `ui/ModelCards.kt:formatModelBytes` and `ModelDeliveryNotification.formatBytes` (F12):** `ui/ModelCards.kt` is outside this PR's exclusive file ownership, so `ModelDeliveryNotification.formatBytes` adopts the identical decimal formula and `ModelDeliveryNotificationTest` pins exact parity with `formatModelBytes`. Consolidating `ModelCards.kt` onto a shared `models/` helper is a non-blocking follow-up.

## 14. Open questions

None.

## 15. Related

- Audit source: `20261226-123823-android-5h-swarm-sprint-ac86/audit/engines-audit.md` (F5, F6, F8, F10, F12)
- Knowledge owner: `.claude/knowledge/model-delivery.md`
- Related issues/PRs: `#89` (decimal model byte sizes), `#108` (staged updates & `ModelSwap`), `#461` (`ModelTree.delete`), `#492` (`reconcile`), `#493` (repair & staging stamps), `#644` (`TranscriptionScreen`, `installedDescriptor`)
