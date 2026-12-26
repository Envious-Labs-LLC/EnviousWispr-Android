# Audit Fixes F3, F7, F11 — Cloud Providers Keystore Recovery, OkHttp Call Cancellation, and Idle Thread Expiry — 2026-12-26

GitHub issue: none (verified `engines-audit.md` findings F3, F7, F11). Tier: MEDIUM. Status: APPROVED (founder autopilot 2026-12-26).

> **Consolidation:** Consolidates confirmed Keystore/ciphertext unreadability classification into one owner (`UnreadableProviderSecretException` (proposed) and `isConfirmedKeyLoss` (proposed) in `AndroidKeystoreSecretStore`), consolidates rollback secret reading into one helper `readPreviousKeyForRollback` (proposed) on `ProviderConfigurationRepository`, consolidates HTTP call cancellation onto pinned OkHttp 4.12 `Call` (removing hand-rolled `ActiveConnection` (removed) and `HttpURLConnection` (removed) from `HttpProviderTransport`), and consolidates idle-expiring provider thread-pool creation into one helper `newIdleExpiringExecutor` (proposed) on `HttpProviderTransport` shared by `REQUEST_EXECUTOR` and `ProviderModelDiscoveryClient.PROBE_EXECUTOR`.

## Preface — Lane + Hardware UAT declaration

**Lane:** Code
mixed_pr: true

Detected lanes from the planned change set:
- `Code`: `app/src/main/java/com/envi/wispr/providers/{AndroidKeystoreSecretStore,ProviderConfigurationRepository,HttpProviderTransport,ProviderModelDiscoveryClient}.kt`, `app/src/test/java/com/envi/wispr/providers/**`, and `app/src/androidTest/java/com/envi/wispr/providers/AndroidKeystoreSecretStoreTest.kt` (`tests`, `visibility`, `codex-review`, `hardware-uat`).
- `Docs/dev-tooling`: `docs/feature-requests/fix-2026-12-26-providers-keystore-http.md` (`cited-symbols`).

**PAR rows closed:** none (verified audit hardening on existing cloud polish transport, Keystore secret storage, and thread-pool idle lifecycle).

**Hardware UAT:** N — Cloud polish is an optional limb off the dictation heart path; real Android Keystore alias-loss and retained-ciphertext recovery is verified on a disposable emulator via `AndroidKeystoreSecretStoreTest` (required before ship via `@uat-verifier`), while OkHttp cancellation concurrency, Keystore error classification, and idle thread expiry are verified by deterministic JVM tests. Hardware-specific TEE invalidation remains `NOT VERIFIED`.

## Preface — User Rubric

1. **Who is this user in this moment?** **Priya Ramachandran** (staff SWE, fintech), dictating into GitHub and Slack on Android with cloud polish enabled under her own OpenAI/Claude API key. Thirty seconds ago she received an Android security update or switched back to Settings -> AI Polish after a failed cloud take; thirty seconds from now she wants her replacement API key saved cleanly without wiping app data, and her next cancelled dictation never sent to a third-party API.
2. **Why would they want this?** "If my phone's keystore drops my saved key, let me paste a new one instead of forcing me to wipe the whole app; never wipe my other keys during a transient keystore hiccup; and when I hit Cancel on a dictation, don't still send those words to OpenAI or leave background threads sitting around when I'm not dictating."
3. **How would they invoke it?** Reactive when pasting a replacement key into Settings -> AI Polish (`KeyRung.FIELD`) after Keystore alias loss/invalidation or ciphertext corruption (F3); reactive when tapping Cancel mid-take during cloud polish (F7); passive throughout the day while idle between dictations (F11).
4. **What app are they in?** EnviousWispr Settings -> AI Polish tab for replacement key setup (F3), and floating recorder over Slack, GitHub, Gmail, or Notion during dictation cancel and idle periods (F7, F11).
5. **What is their natural input?**
   - Pasting a freshly generated OpenAI or Claude API key into AI Polish (`KeyRung.FIELD`) after an OS security patch dropped or invalidated the Keystore entry.
   - Switching to on-device polish or clearing a broken provider configuration without getting stuck in an unrecoverable storage exception.
   - Dictating a sensitive PR comment, immediately realizing she misspoke, and hitting Cancel as polish begins.
   - Checking available models once in Settings, then switching back to on-device polish for the rest of the week.
   - Dictating back-to-back Slack messages while cloud polish is selected, then leaving the phone idle in her pocket.
6. **What does success feel like?** Pasting a replacement key works on the first try without clearing app data; cancelling a take immediately cancels the OkHttp `Call` before any transcript bytes leave the phone; idle main-process provider thread count returns to zero after cloud activity stops.
7. **What does wrong-not-broken look like?** Mistaking a transient Android Keystore2 daemon outage for permanent key loss and deleting the shared alias (making other providers' saved keys unreadable), or reporting a cloud deadline timeout as user cancellation.
8. **What would a power user hack around this to get?** For F3 today, the only workaround is Android Settings -> Clear Storage (wiping History, Dictionary, Snippets, and >1 GB of downloaded speech/polish models). For F7, disabling cloud polish entirely because Cancel cannot be trusted.
9. **What level of control would they want?** Automatic, invisible reliability: recovery works through the existing Save field (and repository removal) with zero new toggles or modals, Cancel always honors the user's explicit tap, and thread expiry honors `no-idle-cost` automatically.

### Cross-persona check

- **Priya Ramachandran, Marcus Weber, Diana Foster, Aaron Wu (cloud BYO-key or mixed users):** Directly protected from permanent cloud lockout (F3), transient Keystore outage key-deletion (F3), and cancelled-transcript leakage (F7), plus lower idle thread footprint (F11).
- **Dr. Elena Vasquez (100% on-device privacy-first):** Zero permanent cloud worker threads remain alive after opening Settings or switching back to on-device polish (F11), and if she ever cancels a cloud call no bytes leave after cancel (F7).
- **Meera Patel, Frank Chen (on-device defaults):** Unchanged UI and zero new settings; lower idle thread cost if they ever inspect AI Polish settings. No cross-persona design tension exists across F3, F7, or F11.

---

## 0. TL;DR

This MEDIUM-tier fix resolves three verified audit findings from `engines-audit.md` in `app/src/main/java/com/envi/wispr/providers/`: (1) **F3 (P1)** stops permanent cloud-provider lockout after Android Keystore alias loss/invalidation or corrupt ciphertext while preventing transient Keystore outages from deleting the shared alias: `AndroidKeystoreSecretStore` never generates a key on reads, classifies ONLY malformed v1 data, failed GCM authentication (`AEADBadTagException`), confirmed null alias lookup, explicit `KeyPermanentlyInvalidatedException` (external), or `android.security.KeyStoreException` (external) with `!isTransientFailure && numericErrorCode in {ERROR_KEY_DOES_NOT_EXIST, ERROR_KEY_CORRUPTED}` into typed `UnreadableProviderSecretException` (proposed), regenerates the alias ONLY during `put` on those exact confirmed key-loss signals, and propagates all ambiguous/wrapped backend errors unmodified; `ProviderConfigurationRepository.readPreviousKeyForRollback` (proposed) catches ONLY `UnreadableProviderSecretException`; (2) **F7 (P2)** replaces `HttpURLConnection` (removed) and `ActiveConnection` (removed) in `HttpProviderTransport` with pinned OkHttp 4.12 (`com.squareup.okhttp3:okhttp:4.12.0`), creating the OkHttp `Call` and registering `Call.cancel()` before submitting to `REQUEST_EXECUTOR` so a call cancelled before execution sends zero requests and an in-flight call is aborted where possible; (3) **F11 (P2)** replaces fixed permanent thread pools in `HttpProviderTransport.REQUEST_EXECUTOR` (4 threads) and `ProviderModelDiscoveryClient.PROBE_EXECUTOR` (3 threads) with `allowCoreThreadTimeOut(true)` `ThreadPoolExecutor`s (`15 s` idle expiry) so zero idle provider threads remain resident. Proven by deterministic JVM unit tests, real-Keystore alias-loss instrumented tests in `AndroidKeystoreSecretStoreTest` on the disposable emulator, and `scripts/measure-tests.sh` (0 failures/errors/skips).

## 1. Problem

All three defects were verified directly in current `origin/main` source files and AOSP API 33–36 Keystore/HttpURLConnection behavior:

1. **F3 (P1) — Permanent cloud provider lockout after Keystore alias loss/invalidation or corrupt secret blob (without misclassifying transient Keystore outages):**
   - In `AndroidKeystoreSecretStore.kt:159-160`, `key()` calls `generateKey()` whenever `KeyStore.getKey(KEY_ALIAS, null)` returns `null`. Because `decrypt()` (`AndroidKeystoreSecretStore.kt:154`) calls `key()`, a read (`get()` or `storedProviders()`) after Keystore alias loss silently mints a brand-new AES-256 key as a side effect of reading and then fails GCM tag verification (`AEADBadTagException`).
   - In `ProviderConfigurationRepository.kt:365`, `saveProvider()` executes an unguarded `secrets.get(provider)` when `suppliedKey != null` to capture the `#81` rollback snapshot before validation/write. In `ProviderConfigurationRepository.kt:448`, `clearSelection()` executes an unguarded `secrets::get` before removing the key. Once `KEY_ALIAS` is lost/invalidated or a stored line in `provider-secrets.v1` is corrupt, both Save with a new key and `clearSelection()` throw and permanently lock the user out.
   - Simultaneously, on Android 13+ (API 33+), AOSP wraps transient Keystore2/KeyMint backend errors in `UnrecoverableKeyException` (external), `InvalidKeyException` (external), and `IllegalBlockSizeException` (external). Blindly catching those generic exception types or regenerating `KEY_ALIAS` on them would mistake a Keystore outage for permanent key loss and destroy other providers' valid keys.

2. **F7 (P2) — `HttpProviderTransport` cancel window before network I/O:**
   - In `HttpProviderTransport.kt:132-155`, `executeRequest` (removed) checked `ensureActive(cancellation, deadline)`, opened a `HttpURLConnection` (removed), sets `ActiveConnection` (removed), configures headers, and then touches `outputStream` / `responseCode`.
   - Even with a latched check before `outputStream`, cancellation can land after the last check and before Android's `HttpURLConnection` creates its underlying HTTP engine, where Android's `disconnect()` returns immediately as a no-op and the worker proceeds to open a socket and transmit the cancelled transcript.
   - Meanwhile, OkHttp 4.12 (`com.squareup.okhttp3:okhttp:4.12.0`) is already a pinned app dependency (`app/build.gradle.kts:282`, used by `FeedbackSender.kt:108-112`) whose `Call.cancel()` atomically cancels both pre-execution and in-flight calls.

3. **F11 (P2) — 7 permanent idle daemon threads in the main process:**
   - `HttpProviderTransport.kt:254` creates `REQUEST_EXECUTOR` via `Executors.newFixedThreadPool(4, ...)` and `ProviderModelDiscoveryClient.kt:314` creates `PROBE_EXECUTOR` via `Executors.newFixedThreadPool(3, ...)`.
   - Neither enables `allowCoreThreadTimeOut(true)`. Once Settings -> AI Polish runs key validation or model discovery, all 7 daemon threads stay resident permanently for the lifetime of the main process, violating `.claude/rules/architecture-rules.md` `RULE: no-idle-cost` (in contrast with `BackgroundCloser.kt:29-33`).

## 2. Goals & non-goals

### 2.1 Goals
- **G1 (F3 safe Keystore recovery):** `AndroidKeystoreSecretStore` never mints a key on reads, emits typed `UnreadableProviderSecretException` (proposed) ONLY for malformed v1 payloads, `AEADBadTagException`, confirmed null alias lookup, `KeyPermanentlyInvalidatedException`, or `android.security.KeyStoreException` with `!isTransientFailure && numericErrorCode in {ERROR_KEY_DOES_NOT_EXIST, ERROR_KEY_CORRUPTED}`, regenerates `KEY_ALIAS` ONLY during `put` on those confirmed key-loss signals, and propagates all ambiguous/wrapped backend errors unmodified without deleting `KEY_ALIAS`. `ProviderConfigurationRepository.saveProvider` and `clearSelection` recover cleanly on `UnreadableProviderSecretException` (proposed) while preserving `#81` aborts on every transient/ambiguous/I/O error.
- **G2 (F7 OkHttp `Call` cancellation):** `HttpProviderTransport` creates an OkHttp `Call` and registers `Call.cancel()` before submitting to `REQUEST_EXECUTOR`, cancels that same call on user cancellation, deadline, or caller interruption, and preserves redirect refusal, request/response byte caps, exact `Content-Type` headers, `observedStatus`, and provider-owned retry policy.
- **G3 (F11 zero idle provider threads):** Both `HttpProviderTransport.REQUEST_EXECUTOR` (cap 4) and `ProviderModelDiscoveryClient.PROBE_EXECUTOR` (cap 3) keep identical `corePoolSize` (`4` and `3`), unbounded FIFO queuing, and daemon naming while expiring all idle workers to `0` after `15 s` idle and respawning cleanly on next use.
- **G4 (Real-Keystore emulator coverage):** `AndroidKeystoreSecretStoreTest` proves real alias deletion with retained ciphertext on a disposable emulator: reads leave the alias absent, replacement `saveProvider` restores a readable credential, and restaged alias loss + `clearSelection` clears the retained entry.

### 2.2 Non-goals
- **Settings UI Remove button on `KeyRung.FIELD` (deferred follow-up):** Because `storedProviders()` omits unreadable credentials, `PolishLadder.keyRung` routes unreadable cloud tiles to `KeyRung.FIELD` where Settings renders the replacement key field (unblocking replacement Save immediately) and renders `Remove` only in `KeyRung.CONNECTED` (`PolishCloudRungs.kt:201-231`). Adding a Remove action to `KeyRung.FIELD` requires modifying `SecretStore.kt`, `PolishSettingsViewModel.kt`, `PolishLadder.kt`, and `PolishCloudRungs.kt` (`PolishCloudRungs.kt` is exclusively owned by `@fix-privacy-disclosure` in this sprint; the others are outside this PR's exclusive file set). That UI affordance is deliberately excluded here and tracked under §13b `Known limits`.
- Do not modify `SecretStore.kt`, `Provider.kt`, `PrivacyDisclosure.kt`, `PolishCloudRungs.kt`, `PrivacyPage.kt`, `PolishLadder.kt`, `PolishSettingsViewModel.kt`, or `PolishService.kt`.
- Do not add constructor seams, build flags, or alias overrides to `AndroidKeystoreSecretStore` (`keystore-security.md` `RULE: never-add-a-test-seam-to-the-store`).
- Do not alter the `v1` ciphertext format, AAD binding, `noBackupFilesDir`, or atomic temp/backup write protocol.

## 2.5 Grounding brief — MANDATORY before §3

### 1. Trace producer → owner → consumer, end to end

- **F3 (Provider secrets & configuration writes):**
  - UI callers (`PolishSettingsViewModel.saveProviderSettings` at `PolishSettingsViewModel.kt:329`, `removeProviderKey` at `PolishSettingsViewModel.kt:357`) run inside `providerSettingsMutex.withLock` on `Dispatchers.IO` and call `ProviderConfigurationRepository.saveProvider` (`ProviderConfigurationRepository.kt:345`) and `removeKey` (`ProviderConfigurationRepository.kt:436`) -> `clearSelection` (`ProviderConfigurationRepository.kt:443`).
  - `ProviderConfigurationRepository` delegates key storage to `SecretStore` (production: `AndroidKeystoreSecretStore` at `ProviderConfigurationRepository.kt:80`) and metadata to `SharedPreferences` (`envious_wispr_provider_configuration`).
  - `:polish` process consumer (`PolishService.kt:650,712`) instantiates its own `AndroidKeystoreSecretStore(this)` and calls `runCatching { secrets.get(policy.provider) }.getOrNull()`, coordinating file access across processes via `AndroidKeystoreSecretStore.withStorageLock` (process monitor + `FileChannel.lock()` on `provider-secrets.v1.lock`).
  - Grep command verified all callers: `/usr/bin/grep -rn -E 'REQUEST_EXECUTOR|PROBE_EXECUTOR|AndroidKeystoreSecretStore|SecretStore|HttpProviderTransport|InconsistentProviderStorageException|clearSelection|removeKey|saveProvider' app/src/`.

- **F7 (Cloud HTTP execution & cancellation):**
  - Producers: `ProviderPolishClient.attemptOnce` (`ProviderPolishClient.kt:94`) passes the session's `ProviderCancellation` into `transport.run(...)`; user Cancel during processing discards the take (`DictationSessionCoordinator.kt:1381-1404`), while a polish deadline falls back to the last successful text (`ui/TakePolishController.kt:267-276`). `ProviderModelDiscoveryClient.check` (`ProviderModelDiscoveryClient.kt:55`), `discoverModels` (`ProviderModelDiscoveryClient.kt:107`), and `probeOnce` (`ProviderModelDiscoveryClient.kt:267`) call `transport.run(...)` with fresh `ProviderCancellation()` instances and cancel in-flight probes via `Future.cancel(true)` (`ProviderModelDiscoveryClient.kt:179`), interrupting the caller inside `HttpProviderTransport.run` (`HttpProviderTransport.kt:100`).
  - Owner: `HttpProviderTransport` (`HttpProviderTransport.kt:72`), which will own the shared `OkHttpClient`, per-call `Call` creation/cancellation, `REQUEST_EXECUTOR` submission, response size caps, redirect refusal, and failure classification.

- **F11 (Provider executors):**
  - Owners: `HttpProviderTransport.REQUEST_EXECUTOR` (`HttpProviderTransport.kt:254`) and `ProviderModelDiscoveryClient.PROBE_EXECUTOR` (`ProviderModelDiscoveryClient.kt:314`).
  - Test consumers: `ProviderModelDiscoveryClientTest.kt:282,341,415,838` cast both executors to `java.util.concurrent.ThreadPoolExecutor` and read `pool.corePoolSize` and `pool.queue` in `drainWorkers` and `DeadlineRig`.

### 2. Find the existing authority before proposing one

- Keystore encryption & multi-process locking: owned by `AndroidKeystoreSecretStore` (`AndroidKeystoreSecretStore.kt:17`); no second secret store exists.
- Atomic preference + secret compensation (`#81`): owned by `ProviderConfigurationRepository` (`ProviderConfigurationRepository.kt:345-465`).
- HTTP client with atomic pre-execution and in-flight cancellation: pinned `com.squareup.okhttp3:okhttp:4.12.0` (`app/build.gradle.kts:282`), already used in `FeedbackSender.kt:71-75,108-112` for explicit call cancellation, whole-call timeout, and redirect refusal.
- Idle-expiring thread-pool precedent: `BackgroundCloser.kt:29-33` (`ThreadPoolExecutor` with finite keep-alive for `no-idle-cost`). Multi-worker pools backed by an unbounded `LinkedBlockingQueue` MUST keep `corePoolSize = maximumPoolSize = N` (`4` and `3`) with `allowCoreThreadTimeOut(true)` because `corePoolSize = 0` with `LinkedBlockingQueue` caps concurrency at 1 and breaks `ProviderModelDiscoveryClientTest.drainWorkers`.

### 3. Read prior attempts and live direction

- `#61` (`ProviderModelDiscoveryClient.check`): live key validation must run before any write; control characters refused before check.
- `#69` (`AndroidKeystoreSecretStore.withStorageLock`): process monitor + `FileChannel` lock serializes main process and `:polish` process against `provider-secrets.v1`.
- `#81` (`docs/feature-requests/issue-81-2026-09-02-ai-polish-ladder.md`): Keystore `put`/`remove` runs before `SharedPreferences.commit`; failed commit restores the previous key or throws `InconsistentProviderStorageException`; an unreadable snapshot aborts BEFORE any write (`anUnreadableKeySnapshotAbortsBeforeAnyWrite_failingFake`).
- `#84` / `#103` / `#110` (`ProviderModelDiscoveryClient`): max 3 probes in flight leaving 1 of 4 HTTP request workers free; `storedProviders()` proves decryption inside the lock and drops plaintext.
- `#189` (`docs/feature-requests/issue-189-2026-09-20-provider-client-split.md`): `HttpProviderTransport` is the sole network client under `providers/`; `ProviderClientShapeTest` pins that boundary.

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

- **AOSP wrapped Keystore2 backend errors vs confirmed key loss (F3):** Verified via `javap` (external) on `android-36/android.jar` (`android.security.KeyStoreException`, public since API 33 = `minSdk`): `android.security.KeyStoreException` exposes `getNumericErrorCode` (external), `isTransientFailure` (external), `ERROR_KEY_DOES_NOT_EXIST` (external), and `ERROR_KEY_CORRUPTED` (external), alongside service codes (`ERROR_KEYMINT_FAILURE` (external), `ERROR_KEYSTORE_FAILURE` (external), `ERROR_INTERNAL_SYSTEM_ERROR` (external), etc.). AOSP wraps these inside `UnrecoverableKeyException`, `InvalidKeyException`, and `IllegalBlockSizeException`. Treating the outer JDK exception as key loss would delete `KEY_ALIAS` during a transient Keystore outage, wiping every other provider's saved key. Only `AndroidKeystoreSecretStore` classifies failures at the operation that produced them, emitting `UnreadableProviderSecretException` (proposed) strictly for malformed v1 payloads, `AEADBadTagException`, confirmed null alias lookup, `KeyPermanentlyInvalidatedException`, or `android.security.KeyStoreException` with `!isTransientFailure && numericErrorCode in {ERROR_KEY_DOES_NOT_EXIST, ERROR_KEY_CORRUPTED}`.
- **Main process vs `:polish` process (F3):** Making `decrypt()` strictly read-only (never calling `generateKey()`) eliminates the race where `:polish` reading after an alias loss could mint a replacement key while the main process is saving.
- **OkHttp `Call` vs `HttpURLConnection` cancellation & idle cost (F7 + F11):** Creating `Call` and registering `Call.cancel()` before submitting to `REQUEST_EXECUTOR` closes the post-check / pre-engine gap in Android's `HttpURLConnectionImpl` (external). Using synchronous `call.execute()` inside `REQUEST_EXECUTOR` never initializes OkHttp's lazy `Dispatcher` (external) executor, and configuring `ConnectionPool` (external) (`4`, `IDLE_THREAD_KEEP_ALIVE_MS`, `TimeUnit.MILLISECONDS`) bounds idle socket retention to 15 s (while `baseClient.newBuilder()` shares that single pool across calls with zero per-call thread/pool creation).
- **Exact `Content-Type` header preservation in OkHttp (F7):** `ProviderPolishClientTest.kt:46` asserts exact `application/json` (no `; charset=utf-8`), and `ProviderModelDiscoveryClientTest.kt:34` asserts null `Content-Type` on GET. `ByteArray.toRequestBody("application/json".toMediaType())` preserves exact `application/json` without appending `; charset=utf-8` (unlike `String.toRequestBody`), and `method("GET", null)` sends no `Content-Type`.
- **OkHttp `callTimeout` vs absolute deadline & `503 Retry-After: 0` (F7):** In OkHttp 4.12, `callTimeout` starts at `execute()` rather than request admission, and its own timeout cancels the call (so `call.isCanceled()` cannot distinguish user cancel from timeout). Pinning the prepared call via `call.timeout().deadlineNanoTime(deadline)` (external), checking `deadline` after `beforeExecute()`, recomputing remaining budget immediately before `Future.get`, and mapping `InterruptedIOException` (external) to `TIMEOUT` unless `cancellation.isCancelled` (or pre-deadline caller interrupt) closes both queued-expiry and timeout-classification bugs. Additionally, OkHttp 4.12's `RetryAndFollowUpInterceptor` (external) still retries `503` responses carrying `Retry-After: 0` even when `retryOnConnectionFailure(false)` is set; marking POST bodies one-shot (`isOneShot() == true`) and stripping `Retry-After` from `503` responses in a network interceptor guarantees 1 transport call makes at most 1 HTTP request for both POST and GET.
- **Kotlin trailing-lambda compatibility (F7):** `ProviderModelDiscoveryClientTest.kt:288` constructs `HttpProviderTransport {}`. Keeping a 1-arg secondary constructor `constructor(logWarn: (String) -> Unit = ...)` ensures trailing-lambda callers bind to `logWarn`, never to the test-only `beforeExecute` (proposed) hook.

### 5. Prove the high-risk premises

- `app/build.gradle.kts:282`: `implementation("com.squareup.okhttp3:okhttp:4.12.0")` is already pinned and shipped in production (`FeedbackSender.kt:7-13,71-75`).
- `ProviderClientShapeTest.kt:33-39`: `onlyTheTransportOpensAConnection` scans `app/src/main/java/com/envi/wispr/providers/*.kt` for `import java.net.HttpURLConnection` (removed); updating it to assert zero `HttpURLConnection` imports and sole `okhttp3.OkHttpClient` / `okhttp3.Call` imports in `HttpProviderTransport.kt` preserves the exact boundary check.
- `ProviderConfigurationRepositoryTest.kt:179-186`: `anUnreadableKeySnapshotAbortsBeforeAnyWrite_failingFake` throws `IllegalStateException("keystore unavailable")`, which `readPreviousKeyForRollback` (proposed) does not catch.
- `AndroidKeystoreSecretStoreTest.kt:61-68`: `ciphertextIsBoundToItsProviderByAad` asserts `GeneralSecurityException`; `UnreadableProviderSecretException` (proposed) extends `GeneralSecurityException`, so existing assertions stay green.
- `ProviderModelDiscoveryClientTest.kt:838-849`: `drainWorkers` casts `REQUEST_EXECUTOR` and `PROBE_EXECUTOR` to `ThreadPoolExecutor` and reads `pool.corePoolSize`; keeping `corePoolSize` at `4` and `3` preserves compatibility.

## 3. Design

### F3 — Store-Owned Failure Classification, Safe Write Regeneration, and Typed Rollback Catch

1. **`AndroidKeystoreSecretStore.kt`:**
   - Declare `internal class UnreadableProviderSecretException(message: String, cause: Throwable? = null) : GeneralSecurityException(message, cause)` (proposed).
   - Add pure companion helpers so classification logic is unit-testable on the JVM without adding any test seam to the store constructor:
     - `internal fun isConfirmedKeyStoreError(numericErrorCode: Int, isTransientFailure: Boolean): Boolean` (proposed): returns `!isTransientFailure && (numericErrorCode == android.security.KeyStoreException.ERROR_KEY_DOES_NOT_EXIST || numericErrorCode == android.security.KeyStoreException.ERROR_KEY_CORRUPTED)`.
     - `internal fun isConfirmedKeyLoss(error: Throwable): Boolean` (proposed): walks `error` and its `cause` chain (bounded to 8 hops, guarded against cycles) and returns `true` ONLY if any throwable is `KeyPermanentlyInvalidatedException` OR an `android.security.KeyStoreException` satisfying `isConfirmedKeyStoreError(ks.numericErrorCode, ks.isTransientFailure)` (proposed). Every other error — including bare `UnrecoverableKeyException`, `InvalidKeyException`, `IllegalBlockSizeException`, `java.security.KeyStoreException`, `ProviderException`, `IOException`, `IllegalStateException`, and transient/service `android.security.KeyStoreException` codes — returns `false`.
     - `internal fun classifyDecryptFailure(error: Throwable): Throwable` (proposed): returns `UnreadableProviderSecretException("provider secret unreadable", error)` when `error is AEADBadTagException || isConfirmedKeyLoss(error)`, else returns `error` unmodified.
   - Replace `key()` with read-only `loadKey` (proposed): `KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }.getKey(KEY_ALIAS, null)`.
   - In `decrypt(provider, value)`:
     - Parse format version, Base64 payload, and minimum GCM length (`packed.size > NONCE_BYTES + TAG_BITS / Byte.SIZE_BITS`, i.e., 12-byte nonce + 16-byte authentication tag + at least 1 ciphertext byte) via `unpackEncryptedPayload` (proposed); throw `UnreadableProviderSecretException` (proposed) on malformed v1 prefix, invalid Base64 (`IllegalArgumentException`), or truncated payload so a truncated 13–28 byte blob never reaches Keystore as an ambiguous `IllegalBlockSizeException`.
     - Obtain the key via `loadKey()` (proposed): if `null`, throw `UnreadableProviderSecretException("provider secret key missing")`; if `loadKey()` throws `Throwable`, rethrow `classifyDecryptFailure(e)` (never calling `generateKey()`).
     - Run `cipher.init(Cipher.DECRYPT_MODE, ...)` and `cipher.doFinal(...)`; on failure, rethrow `classifyDecryptFailure(e)` (`AEADBadTagException` and confirmed key loss become `UnreadableProviderSecretException`; wrapped backend `InvalidKeyException`/`IllegalBlockSizeException`/`ProviderException` propagate unmodified).
   - In `encrypt(provider, value)`:
     - Call `initEncryptCipher()` (proposed):
       - Try `loadKey()` (proposed); if it throws `e`, rethrow `e` UNLESS `isConfirmedKeyLoss(e)` is `true` (in which case call `deleteKey()` and treat key as `null`).
       - If `existing != null`, try `Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, existing) }`; if it throws `e`, rethrow `e` UNLESS `isConfirmedKeyLoss(e)` is `true` (in which case call `deleteKey()` and fall through to `generateKey()`).
       - If no usable existing key remains (null lookup or confirmed key loss above), initialize a fresh `Cipher` with `generateKey()`.
   - In `deleteKey()`: check `store.containsAlias` (external) for `KEY_ALIAS` before `store.deleteEntry(KEY_ALIAS)`.
   - Zero constructor changes and zero test seams (`keystore-security.md`).

2. **`ProviderConfigurationRepository.kt`:**
   - Add `private fun readPreviousKeyForRollback(provider: Provider): String?` (proposed):
     ```kotlin
     private fun readPreviousKeyForRollback(provider: Provider): String? = try {
         secrets.get(provider)
     } catch (_: UnreadableProviderSecretException) {
         null
     }
     ```
   - Use `readPreviousKeyForRollback` (proposed) in `saveProvider()` (`if (suppliedKey != null) readPreviousKeyForRollback(provider) else runCatching { secrets.get(provider) }.getOrNull()`) and in `clearSelection()` (`selectedProvider?.takeIf { it.capabilities().requiresApiKey }?.let(::readPreviousKeyForRollback)`).
   - Every non-`UnreadableProviderSecretException` failure (`UnrecoverableKeyException`, `InvalidKeyException`, `IllegalBlockSizeException`, `KeyStoreException`, `ProviderException`, `IOException`, `IllegalStateException`) propagates immediately and aborts BEFORE `keyCheck`, `secrets.put`, `secrets.remove`, or `preferences.commit`.

### F7 — OkHttp `Call` Ownership of Pre-Execution & In-Flight Cancellation

- In `HttpProviderTransport.kt`:
  - Replace `HttpURLConnection` (removed) and `ActiveConnection` (removed) with pinned OkHttp 4.12 (`OkHttpClient`, `Call`, `Request`, `RequestBody`, `MediaType.Companion.toMediaType`, `HttpUrl.Companion.toHttpUrlOrNull` (external), `ConnectionPool`).
  - Keep a single shared `BASE_CLIENT` (proposed) in `companion object`:
    `OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).connectionPool(ConnectionPool(4, IDLE_THREAD_KEEP_ALIVE_MS, TimeUnit.MILLISECONDS)).addNetworkInterceptor { ... }.build()`, where the network interceptor strips `Retry-After` from `503` responses before OkHttp's follow-up logic inspects them (preserving original status and body; `Transport.Response` carries only status and body).
  - Mark POST request bodies one-shot via a private `OneShotRequestBody` (proposed) (`override fun isOneShot(): Boolean = true`) carrying exact `application/json` `MediaType` (or `null` `MediaType` if body is empty POST), and pass `null` body for `GET` so no `Content-Type` header is sent.
  - Keep 1-arg secondary constructor `constructor(logWarn: (String) -> Unit = { DebugLogger.warn(PROVIDER_LOG_TAG, it) })` delegating to 2-arg `internal constructor(logWarn, beforeExecute)` (`beforeExecute: () -> Unit = {}` (proposed), invoked right before `call.execute()` so concurrency tests gate a real OkHttp `Call` before execution with zero fakes).
  - In `run(...)`:
    1. Fast-path `if (cancellation.isCancelled) return Transport.Failed(ProviderFailureKind.CANCELLED)`.
    2. Validate `plan.body` UTF-8 bytes `<= MAX_REQUEST_BYTES` immediately (returns `INVALID_CONFIGURATION` without creating a call or submitting work).
    3. Convert `plan.url.toString().toHttpUrlOrNull() ?: return Transport.Failed(ProviderFailureKind.NETWORK)` and build `Request` with `plan.headers` and the one-shot POST body (or `null` for `GET`).
    4. Compute `remainingMs = ProviderDeadlines.remainingMillis(deadline)` (return `TIMEOUT` if `<= 0`), derive per-call client via `BASE_CLIENT.newBuilder().connectTimeout(...).readTimeout(...).writeTimeout(...).build()` (no relative `callTimeout`), create `val call = callClient.newCall(request)`, and pin `call.timeout().deadlineNanoTime(deadline)` to the existing absolute deadline **before** submitting to `REQUEST_EXECUTOR`.
    5. Wrap `executeCall(call, cancellation, deadline, callerInterrupted)` in a `FutureTask` (external) and register `cancellation.onCancel { call.cancel(); task.cancel(true) }` **before** submitting to `REQUEST_EXECUTOR`.
    6. Re-check `if (cancellation.isCancelled || call.isCanceled())` (where `call.isCanceled` (external) reflects pre-submit cancel) after registration; if true, close registration, call `call.cancel()`, and return `CANCELLED` without submitting to `REQUEST_EXECUTOR`.
    7. Submit via `REQUEST_EXECUTOR.execute(task)`.
    8. Recompute `val waitMs = ProviderDeadlines.remainingMillis(deadline)` immediately before `task.get`; if `waitMs <= 0`, cancel `call` and `task` and return `TIMEOUT`. Otherwise await `task.get(waitMs.toLong(), TimeUnit.MILLISECONDS)`; on `TimeoutException`, call `call.cancel()` and `task.cancel(true)` and return `TIMEOUT`; on `InterruptedException`, set `callerInterrupted.set(true)`, call `call.cancel()` and `task.cancel(true)`, restore thread interrupt flag, and return `CANCELLED`. In `finally`, close `cancelRegistration` and call `call.cancel()`.
  - In `executeCall(...)`:
    - Call `beforeExecute()` (proposed), then check the absolute `deadline`: if `System.nanoTime() >= deadline`, call `call.cancel()` and return `Transport.Failed(ProviderFailureKind.TIMEOUT)`. If `cancellation.isCancelled || callerInterrupted.get()`, call `call.cancel()` and return `Transport.Failed(ProviderFailureKind.CANCELLED)`.
    - Execute `call.execute().use { response -> ... }`, recording `observedStatus = response.code`.
    - If `status in 300..399`, return `Transport.Failed(ProviderFailureKind.REDIRECT_REJECTED, status)`.
    - Otherwise read bounded response body via `readResponse(response, cancellation, deadline, callerInterrupted)`: check `Content-Length` header `> MAX_RESPONSE_BYTES`, stream 4096-byte chunks checking `ensureActive(cancellation, deadline, callerInterrupted)` and `output.size() > MAX_RESPONSE_BYTES`, returning `Transport.Response(status, body)` (empty error body yields `""`).
    - On `InterruptedIOException` (covers `SocketTimeoutException` and OkHttp's deadline expiry): map to `CANCELLED` if `cancellation.isCancelled` (or `callerInterrupted.get() && System.nanoTime() < deadline`), else `TIMEOUT` (preserving `observedStatus`).
    - On other `IOException` / `RuntimeException`: log exception simple class name only via `logWarn`, classify via `failureKindAfter(cancellation, deadline, callerInterrupted)` (`cancellation.isCancelled -> CANCELLED`, `System.nanoTime() >= deadline -> TIMEOUT`, `callerInterrupted.get() -> CANCELLED`, else `NETWORK`), preserving `observedStatus`.

### F11 — Idle-Expiring Provider Thread Pools

- In `HttpProviderTransport.kt`:
  - Add `IDLE_THREAD_KEEP_ALIVE_MS` (proposed) (`15_000L`) and `newIdleExpiringExecutor` (proposed) accepting `poolSize`, `threadName`, and `keepAliveMs` (proposed) (default `IDLE_THREAD_KEEP_ALIVE_MS`), returning `ThreadPoolExecutor(poolSize, poolSize, keepAliveMs, TimeUnit.MILLISECONDS, LinkedBlockingQueue(), ThreadFactory { Thread(it, threadName).apply { isDaemon = true } }).apply { allowCoreThreadTimeOut(true) }` (so `allowsCoreThreadTimeOut` (external) is `true`).
  - Initialize `REQUEST_EXECUTOR = newIdleExpiringExecutor(4, "provider-polish")`.
- In `ProviderModelDiscoveryClient.kt`:
  - Initialize `PROBE_EXECUTOR = HttpProviderTransport.newIdleExpiringExecutor(3, "provider-probe")` and remove unused `Executors`/`ThreadFactory` imports.

## 3b. MANDATORY for placement-affecting plans — ownership justification

- `UnreadableProviderSecretException` (proposed) and `isConfirmedKeyLoss` (proposed) live in `AndroidKeystoreSecretStore.kt` because `AndroidKeystoreSecretStore` owns the Android Keystore calls and is the only layer that observes the raw operation and `android.security.KeyStoreException` cause; the alternative was catching broad JDK exceptions in `ProviderConfigurationRepository`, which conflates Keystore2 backend outages with permanent key loss.
- `readPreviousKeyForRollback` (proposed) lives on `ProviderConfigurationRepository` because that class owns `#81` rollback across `SecretStore` and `SharedPreferences`.
- OkHttp `Call` execution and `newIdleExpiringExecutor` (proposed) live in `HttpProviderTransport.kt` because `#189` made `HttpProviderTransport` the sole HTTP transport and executor owner in `providers/`; the alternative was hand-rolling `ActiveConnection` state around `HttpURLConnection`, which still leaves a gap before Android initializes `HttpEngine` (external).

## 4. MANDATORY — contract deltas

| Type / Member | Semantic Contract Delta |
|---|---|
| `UnreadableProviderSecretException` (proposed) | New `internal` subclass of `GeneralSecurityException` thrown by `AndroidKeystoreSecretStore` strictly for malformed v1 ciphertext, `AEADBadTagException`, confirmed null alias lookup, `KeyPermanentlyInvalidatedException`, or `android.security.KeyStoreException` with `!isTransientFailure && numericErrorCode in {ERROR_KEY_DOES_NOT_EXIST, ERROR_KEY_CORRUPTED}`. |
| `AndroidKeystoreSecretStore.get` / `storedProviders` | Never mints a Keystore key on read; `get` throws `UnreadableProviderSecretException` (proposed) on confirmed unreadability/key loss and propagates ambiguous/transient backend errors unmodified; `storedProviders` returns only readable providers without mutating Keystore. |
| `AndroidKeystoreSecretStore.put` | Deletes and regenerates `KEY_ALIAS` ONLY on null lookup or confirmed key loss (`isConfirmedKeyLoss` (proposed)); ambiguous/wrapped backend errors propagate unmodified without deleting `KEY_ALIAS`. |
| `AndroidKeystoreSecretStore.remove` | Checks `containsAlias(KEY_ALIAS)` before `deleteEntry(KEY_ALIAS)` when removing the last entry. |
| `ProviderConfigurationRepository.saveProvider` / `clearSelection` | Treats `UnreadableProviderSecretException` (proposed) from rollback snapshot read as `previousKey = null` so replacement Save and repository Remove succeed; every other failure (including wrapped `UnrecoverableKeyException`, `InvalidKeyException`, `IllegalBlockSizeException`, `KeyStoreException`, `ProviderException`, `IOException`, `IllegalStateException`) aborts before `keyCheck`, `put`, `remove`, or `commit`. |
| `HttpProviderTransport.run` | Uses OkHttp `Call` created and cancel-registered before `REQUEST_EXECUTOR.submit`; a call cancelled before execution sends zero requests, and an in-flight call is aborted via `Call.cancel()` on user cancel, deadline, or caller interruption. |
| `HttpProviderTransport.REQUEST_EXECUTOR` & `ProviderModelDiscoveryClient.PROBE_EXECUTOR` | Keep `ThreadPoolExecutor` with `corePoolSize == maximumPoolSize` (`4` and `3`), unbounded FIFO queue, and daemon naming, now with `allowCoreThreadTimeOut(true)` and `15_000 ms` idle expiry (`poolSize == 0` when idle). |

## 5. MANDATORY — end-to-end state and lifecycle audit

Enumerated populations:
1. **All `SecretStore.get` call sites in `ProviderConfigurationRepository.kt`:**
   - `load()` (`ProviderConfigurationRepository.kt:95`): `runCatching { ... }.getOrNull()`.
   - `discoverModelsWithStoredKey()` (`ProviderConfigurationRepository.kt:143`): `runCatching { ... }.getOrNull()`.
   - `saveProvider()` (`ProviderConfigurationRepository.kt:365`): `suppliedKey != null` uses `readPreviousKeyForRollback` (proposed); `suppliedKey == null` stays `runCatching { ... }.getOrNull()` and fails validation cleanly.
   - `clearSelection()` (`ProviderConfigurationRepository.kt:448`): uses `readPreviousKeyForRollback` (proposed).
   - Other sites: enumerated, none found.
2. **All `AndroidKeystoreSecretStore` key-access & crypto sites:**
   - `decrypt()` (`AndroidKeystoreSecretStore.kt:154`): `loadKey()` (proposed) + `classifyDecryptFailure` (proposed); never calls `generateKey()`.
   - `encrypt()` (`AndroidKeystoreSecretStore.kt:139`): `initEncryptCipher()` (proposed); regenerates alias ONLY on null lookup or `isConfirmedKeyLoss` (proposed).
   - `deleteKey()` (`AndroidKeystoreSecretStore.kt:162`): guarded with `containsAlias(KEY_ALIAS)`.
   - Other sites: enumerated, none found.
3. **All `Provider` enum members (`OPENAI`, `GEMINI`, `CLAUDE`, `SELF_HOSTED_POLISH`):**
   - Cloud providers (`requiresApiKey == true`): covered by `readPreviousKeyForRollback` (proposed) in `saveProvider` and `clearSelection`.
   - `SELF_HOSTED_POLISH` (`requiresApiKey == false`): optional key in `saveProvider` uses `readPreviousKeyForRollback` (proposed) when `suppliedKey != null`; `clearSelection` already skips snapshot read when `!requiresApiKey`.
4. **All abort paths in `HttpProviderTransport.run`:**
   - Pre-cancelled entry (`cancellation.isCancelled`): returns `CANCELLED` before creating a call or submitting work.
   - `cancellation.onCancel`: sets `aborted`, calls `call.cancel()`, cancels `future` if submitted.
   - `TimeoutException`: sets `aborted`, calls `call.cancel()`, cancels `future`.
   - `InterruptedException`: sets `aborted`, calls `call.cancel()`, cancels `future`, restores thread interrupt flag.
   - `finally`: closes cancel registration and calls `call.cancel()`.
   - Other paths: enumerated, none found.
5. **All thread pools in `app/src/main/java/com/envi/wispr/providers/`:**
   - `HttpProviderTransport.REQUEST_EXECUTOR` (`HttpProviderTransport.kt:254`): `newIdleExpiringExecutor(4, "provider-polish")` (proposed).
   - `ProviderModelDiscoveryClient.PROBE_EXECUTOR` (`ProviderModelDiscoveryClient.kt:314`): `newIdleExpiringExecutor(3, "provider-probe")` (proposed).
   - OkHttp `BASE_CLIENT` (proposed): uses synchronous `call.execute()` (lazy `Dispatcher` executor is never created) and `ConnectionPool(4, 15_000L, TimeUnit.MILLISECONDS)`.
   - Other `Executors.*` / `ThreadPoolExecutor` / `Thread(` sites in `app/src/main/java/com/envi/wispr/providers/`: enumerated, none found.
6. **Async edge-case 6-class matrix (F3, F7, F11):**
   - **Interrupted:** `InterruptedException` in `HttpProviderTransport.run` sets `aborted` and calls `call.cancel()` + `future.cancel(true)`; worker aborts via OkHttp `Call` without opening a socket.
   - **Deleted:** Keystore alias deleted externally -> `decrypt` throws `UnreadableProviderSecretException` (proposed) without minting a key; `put` generates a fresh key; `remove` checks `containsAlias` before `deleteEntry`.
   - **Mutated:** Malformed v1 / invalid Base64 / tampered GCM tag in `provider-secrets.v1` -> `UnreadableProviderSecretException` (proposed) -> `readPreviousKeyForRollback` (proposed) returns `null`; replacement `saveProvider` and `clearSelection` succeed.
   - **Concurrent:** Main process `put`/`remove` vs `:polish` `get` serialized by `AndroidKeystoreSecretStore.withStorageLock`; `HttpProviderTransport` cancel/timeout thread vs worker thread synchronized by OkHttp `RealCall.cancel()`.
   - **Absent:** Missing alias or missing file fails closed (`storedProviders` empty, blank-key edit refused, transient Keystore outages propagate unmodified before any write or alias deletion).
   - **Stale:** Worker entering `call.execute()` after `run()` returned `CANCELLED` or `TIMEOUT` hits already-cancelled OkHttp `Call` and transmits zero requests.

## 6. MANDATORY — downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| `saveProvider` recovers from `UnreadableProviderSecretException` (proposed) | `PolishSettingsViewModel.saveProviderSettings` (via `KeyRung.FIELD`) | Shows `"Could not update AI Polish settings"` permanently on every Save | Replacement key saves cleanly; provider becomes active and readable again | No | JVM recovery tests + emulator `AndroidKeystoreSecretStoreTest` |
| `clearSelection` / `removeKey` recover from `UnreadableProviderSecretException` (proposed) | Repository callers (Settings UI `KeyRung.FIELD` Remove is deferred to follow-up, see §2.2 / §13b) | Throws `AEADBadTagException` / `UnrecoverableKeyException` | Clears selection and deletes dead secret entry cleanly | No | JVM recovery tests + emulator `AndroidKeystoreSecretStoreTest` |
| Ambiguous/wrapped Keystore2 errors and I/O faults abort before write/remove/alias-delete | `ProviderConfigurationRepository` (`#81`) & `AndroidKeystoreSecretStore` | `IllegalStateException` aborts; wrapped backend errors untested | All wrapped backend errors from lookup, cipher init, and finalization abort without touching credential, alias, or preferences | Yes (`AndroidKeystoreSecretStore.kt`, `ProviderConfigurationRepository.kt`) | JVM negative-control tests + existing `ProviderConfigurationRepositoryTest` |
| `AndroidKeystoreSecretStore.get` / `storedProviders` leave missing alias absent | `PolishService` (`:polish`) & `ProviderConfigurationRepository` | Minted new key on missing alias then threw `AEADBadTagException` | Throws `UnreadableProviderSecretException` (proposed) and leaves `containsAlias == false` | Yes (`AndroidKeystoreSecretStore.kt`) | Emulator `AndroidKeystoreSecretStoreTest` |
| `HttpProviderTransport` cancels prepared OkHttp `Call` before/during execution | `ProviderPolishClient`, `ProviderModelDiscoveryClient` | Cancel before `HttpEngine` creation could still transmit cancelled transcript | Zero server requests when cancelled/expired before `call.execute()`; in-flight calls aborted via `Call.cancel()` | Yes (`HttpProviderTransport.kt`) | Deterministic two-thread OkHttp tests + uncancelled control |
| `REQUEST_EXECUTOR` / `PROBE_EXECUTOR` expire idle threads | `ProviderModelDiscoveryClientTest` (`drainWorkers`, `DeadlineRig`), main process | 7 permanent idle daemon threads | Same `corePoolSize` (`4`, `3`), concurrency, and queue; `allowsCoreThreadTimeOut() == true`, `poolSize == 0` after idle | Yes (`HttpProviderTransport.kt`, `ProviderModelDiscoveryClient.kt`) | Executor policy & `Thread.join` reclamation tests + existing `ProviderModelDiscoveryClientTest` |

## 7. MANDATORY — failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| Confirmed alias loss/corruption or corrupt v1 ciphertext | `AndroidKeystoreSecretStore` (`UnreadableProviderSecretException` (proposed)) | `saveProvider` with replacement key from `KeyRung.FIELD` | `"<Provider> saved"` (existing ViewModel copy) | Fresh key under `KEY_ALIAS` (if lost), new ciphertext in `provider-secrets.v1`, `SharedPreferences` updated | Succeeds immediately |
| Confirmed alias loss/corruption or corrupt v1 ciphertext | `AndroidKeystoreSecretStore` (`UnreadableProviderSecretException` (proposed)) | `clearSelection` / `removeKey` (repository callers; Settings UI `KeyRung.FIELD` Remove deferred per §13b) | Selection cleared to `OFFLINE_S1` | Dead entry removed (files + key deleted if last), `SharedPreferences` reset to `OFFLINE_S1` | Succeeds immediately |
| Corrupt ciphertext + blank key edit (`apiKey = null`) | `ProviderConfigurationRepository.saveProvider` | `PolishSettingsViewModel` | Existing validation error; nothing written | Unchanged | User pastes replacement key |
| Transient/wrapped Keystore2 outage (`UnrecoverableKeyException`, `InvalidKeyException`, `IllegalBlockSizeException` without confirmed key-loss cause; `KeyStoreException`; `ProviderException`; `IOException`; `IllegalStateException`) | `SecretStore` / Android Keystore2 | `saveProvider` / `clearSelection` / `AndroidKeystoreSecretStore.put` | `"Could not update AI Polish settings"` | Unchanged: credential, shared `KEY_ALIAS`, and `SharedPreferences` untouched | User retries after outage clears |
| User taps Cancel before or during cloud polish | `ProviderCancellation` -> `Call.cancel()` | `DictationSessionCoordinator` (`DictationSessionCoordinator.kt:1381-1404`) | Take is discarded cleanly; zero transcript bytes sent if cancelled before execution (in-flight aborted where possible) | None | User starts next dictation |
| Cloud polish deadline expires before or during request | `overallTimeoutMs` / `callTimeout` -> `Call.cancel()` | `TakePolishController` (`ui/TakePolishController.kt:267-276`) | Falls back to last successful local text (heart unaffected); zero requests sent if expired before execution | None | Next dictation starts clean |
| Idle period >15 s after cloud polish or model discovery | `REQUEST_EXECUTOR` / `PROBE_EXECUTOR` | Main process / `:polish` | Nothing visible; zero idle provider threads | None | Next request spawns worker automatically |

## 8. MANDATORY — caller-visible signals audit

- **`ProviderConfigurationRepository.storedProviders()`:** Returns readable providers only; unchanged, and now guaranteed read-only (never mints `KEY_ALIAS`).
- **`UnreadableProviderSecretException` (proposed):** Extends `GeneralSecurityException`; signals confirmed unreadability/key loss distinct from transient/ambiguous Keystore faults.
- **`InconsistentProviderStorageException`:** Thrown only when `SharedPreferences.commit()` fails AND rollback compensation fails; unchanged.
- **`Transport.Failed(ProviderFailureKind.CANCELLED)` vs `TIMEOUT` vs `NETWORK`:** Preserved cleanly; `InterruptedIOException` from OkHttp `callTimeout` maps to `TIMEOUT` (not `NETWORK`) with `observedStatus` preserved.
- **Idle pool visibility (`ThreadPoolExecutor.poolSize`, `allowsCoreThreadTimeOut()`):** `poolSize` drops to `0` after idle timeout while `corePoolSize` stays `4` / `3`.

## 9. MANDATORY — fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Confirmed unreadable prior secret in `saveProvider` (supplied key) or `clearSelection` | `previousKey = null` | `readPreviousKeyForRollback` (proposed) catching `UnreadableProviderSecretException` (proposed) | Only `AndroidKeystoreSecretStore` knows the exact operation and `android.security.KeyStoreException` code | Exception is `UnreadableProviderSecretException` (proposed) | Propagate unmodified and abort before check/write/remove | `ProviderConfigurationRepository` |
| Confirmed alias loss/invalidation during `AndroidKeystoreSecretStore.put` | `deleteKey(); generateKey()` | `initEncryptCipher` (proposed) | Shared alias cannot encrypt or decrypt again only after confirmed null lookup or `isConfirmedKeyLoss` (proposed) | `existing == null` or `isConfirmedKeyLoss(e) == true` | Propagate unmodified without deleting `KEY_ALIAS` | `AndroidKeystoreSecretStore.put` |
| Cancel / timeout / interrupt before or during HTTP call | `Call.cancel()` | OkHttp 4.12 `Call` created before `REQUEST_EXECUTOR.submit` | `RealCall.cancel()` atomically aborts both pre-execution and in-flight network exchanges | `call.isCanceled()` / `aborted` / `deadline` | Proceed with bounded response read | `ProviderPolishClient` / `ProviderModelDiscoveryClient` |

## 10. File-by-file changes

Production files (exact exclusive ownership):
1. `app/src/main/java/com/envi/wispr/providers/AndroidKeystoreSecretStore.kt` — Add `UnreadableProviderSecretException` (proposed), `isConfirmedKeyStoreError` (proposed), `isConfirmedKeyLoss` (proposed), `classifyDecryptFailure` (proposed), read-only `loadKey` (proposed), safe `initEncryptCipher` (proposed), and `containsAlias`-guarded `deleteKey()`.
2. `app/src/main/java/com/envi/wispr/providers/ProviderConfigurationRepository.kt` — Add `readPreviousKeyForRollback` (proposed) catching ONLY `UnreadableProviderSecretException` (proposed) and wire it into `saveProvider` and `clearSelection`.
3. `app/src/main/java/com/envi/wispr/providers/HttpProviderTransport.kt` — Migrate from `HttpURLConnection` (removed) / `ActiveConnection` (removed) to pinned OkHttp 4.12 (`BASE_CLIENT` (proposed), `Call` created and cancel-registered before `REQUEST_EXECUTOR.submit`, `beforeExecute` (proposed) 2-arg internal constructor preserving 1-arg default constructor), and replace `Executors.newFixedThreadPool(4, ...)` with `newIdleExpiringExecutor(4, "provider-polish")` (proposed, `IDLE_THREAD_KEEP_ALIVE_MS = 15_000L` (proposed) + `allowCoreThreadTimeOut(true)`).
4. `app/src/main/java/com/envi/wispr/providers/ProviderModelDiscoveryClient.kt` — Replace `Executors.newFixedThreadPool(3, ...)` with `HttpProviderTransport.newIdleExpiringExecutor(3, "provider-probe")` (proposed) and remove unused `Executors`/`ThreadFactory` imports.

Test and plan files:
5. `app/src/test/java/com/envi/wispr/providers/ProviderClientShapeTest.kt` — Update `onlyTheTransportOpensAConnection` to assert zero `java.net.HttpURLConnection` imports under `providers/` and sole `okhttp3.OkHttpClient` / `okhttp3.Call` imports in `HttpProviderTransport.kt`.
6. `app/src/test/java/com/envi/wispr/providers/ProviderKeystoreRecoveryTest.kt` (proposed) — JVM Product Outcome tests for F3 recovery on `UnreadableProviderSecretException` (proposed), `isConfirmedKeyStoreError` (proposed) / `isConfirmedKeyLoss` (proposed) / `classifyDecryptFailure` (proposed) classification, and negative controls proving wrapped backend errors from lookup (`UnrecoverableKeyException`), cipher init (`InvalidKeyException`), and finalization (`IllegalBlockSizeException`), plus `KeyStoreException`, `ProviderException`, `IOException`, and `IllegalStateException`, all abort Save and selected-provider Remove before changing credential, alias, or preferences.
7. `app/src/test/java/com/envi/wispr/providers/HttpProviderTransportCancelAndIdleTest.kt` (proposed) — JVM Product Outcome concurrency tests for F7 (real OkHttp `Call` gated before `call.execute()` with cancel, worker-released-after-deadline timeout before caller processes timeout, pre-cancelled, uncancelled control asserting 0 vs 1 server requests, and `503` with `Retry-After: 0` asserting exactly 1 request and 503 response for both POST and GET) and F11 (production pool config, live 4/3 parallelism, deterministic `Thread.join` reclamation to `poolSize == 0`, and post-expiry reuse).
8. `app/src/androidTest/java/com/envi/wispr/providers/AndroidKeystoreSecretStoreTest.kt` — Real-Keystore emulator tests staging alias deletion while retaining `provider-secrets.v1`: assert `get` throws `UnreadableProviderSecretException` (proposed), `storedProviders()` is empty, and `KeyStore.containsAlias` stays `false`; verify replacement `saveProvider` restores a readable credential; restage alias loss and verify `clearSelection` clears the retained entry.
9. `docs/feature-requests/fix-2026-12-26-providers-keystore-http.md` — This plan.

## 11. Testing

1. **Class of every new test:**
   - `ProviderKeystoreRecoveryTest` (proposed): **Product Outcome** — *"When this fails, a user whose Android Keystore alias was dropped/corrupted or whose secret blob corrupted cannot recover via replacement Save or repository Remove, OR a transient Keystore outage silently wipes valid keys or corrupts rollback safety."*
   - `HttpProviderTransportCancelAndIdleTest` (proposed): **Product Outcome** — *"When this fails, a cancelled or timed-out cloud request still sends the user's transcript to a cloud provider, or 7 idle provider threads remain permanently alive in the main process."*
   - New rows in `AndroidKeystoreSecretStoreTest`: **Product Outcome** — *"When this fails, real Android Keystore alias deletion with retained ciphertext either mints a spurious key on read or permanently locks out Save and Remove."*
2. **What revert would turn each red?**
   - Reverting `readPreviousKeyForRollback` (proposed) turns `ProviderKeystoreRecoveryTest` (proposed) and `AndroidKeystoreSecretStoreTest` alias-loss recovery rows red.
   - Widening `readPreviousKeyForRollback` (proposed) or `isConfirmedKeyLoss` (proposed) to catch raw `UnrecoverableKeyException` / `InvalidKeyException` / `IllegalBlockSizeException` / transient `KeyStoreException` / `IOException` turns the wrapped-backend negative-control tests red.
   - Reverting `loadKey` (proposed) back to `key()` turns the `AndroidKeystoreSecretStoreTest` assertion `assertFalse(keyStore.containsAlias(KEY_ALIAS))` after `get()` / `storedProviders()` red.
   - Reverting OkHttp `Call` creation/cancellation before `REQUEST_EXECUTOR.submit` turns the gated pre-execution cancel/timeout race tests red (real `ScriptedServer` receives 1 POST instead of 0).
   - Reverting `allowCoreThreadTimeOut(true)` or `keepAliveMs` turns the production executor assertions and `Thread.join` reclamation test red.
3. **What is deliberately NOT tested, and why?**
   - Hardware-specific TEE/Knox `KeyPermanentlyInvalidatedException` emission cannot be triggered on the host JVM or standard emulator without hardware-backed biometric/lock-screen TEE invalidation (`NOT VERIFIED`); its classification path is pinned on the JVM via `isConfirmedKeyLoss` (proposed) and `isConfirmedKeyStoreError` (proposed), while real `AndroidKeyStore` alias deletion + retained-ciphertext recovery runs on the disposable emulator in `AndroidKeystoreSecretStoreTest`.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `ProviderKeystoreRecoveryTest` (proposed) | Product Outcome | Recovery on `UnreadableProviderSecretException` (proposed), `isConfirmedKeyStoreError` (proposed) / `isConfirmedKeyLoss` (proposed) / `classifyDecryptFailure` (proposed) exact classification, failed-commit rollback, blank-key refusal, and abort-before-write/remove on wrapped `UnrecoverableKeyException`, `InvalidKeyException`, `IllegalBlockSizeException`, `KeyStoreException`, `ProviderException`, `IOException`, `IllegalStateException` | Removing `readPreviousKeyForRollback` (proposed) or widening classification |
| `HttpProviderTransportCancelAndIdleTest` (proposed) | Product Outcome | 0 requests sent when cancel/timeout fires while worker is gated before real `call.execute()` (including worker released after deadline before caller processes timeout), 1 request on uncancelled control, 1 request on `503` + `Retry-After: 0` for both POST and GET, pre-cancelled request skips executor, `REQUEST_EXECUTOR` (4) and `PROBE_EXECUTOR` (3) enable `allowCoreThreadTimeOut(true)`, run 4/3 concurrent tasks, reclaim threads to `poolSize == 0`, and respawn after expiry | Reverting OkHttp pre-submit `Call.cancel()`, deadline check, one-shot/503 guard, or `allowCoreThreadTimeOut(true)` |
| `AndroidKeystoreSecretStoreTest` (emulator, required for ship via `@uat-verifier`) | Product Outcome | Real Keystore alias deletion with retained ciphertext leaves alias absent on `get`/`storedProviders`, recovers via replacement `saveProvider`, and clears retained entry via `clearSelection` | Reverting `loadKey` (proposed) or `readPreviousKeyForRollback` (proposed) |
| `ProviderClientShapeTest` + `ProviderPolishClientTest` + `ProviderModelDiscoveryClientTest` | Drift Guard + Product Outcome | Only `HttpProviderTransport.kt` imports OkHttp and zero `HttpURLConnection` imports remain under `providers/`; existing HTTP polish, exact `Content-Type`, retry, redirect refusal, size cap, discovery, and `drainWorkers` behavior unbroken | Breaking transport boundary, headers, redirects, or pool contracts |
| `scripts/check-visibility.py` & `scripts/check-cited-symbols.py` | Drift Guard | No leaked public top-level declarations, exhaustive `when`, all plan citations resolve | Adding public top-level helper or stale citation |

## 12. Blast radius & rollback

- **Modules touched:** `:app` (`app/src/main/java/com/envi/wispr/providers/`, `app/src/test/java/com/envi/wispr/providers/`, `app/src/androidTest/java/com/envi/wispr/providers/AndroidKeystoreSecretStoreTest.kt`) and `docs/feature-requests/`.
- **Deliberately NOT touched:** `SecretStore.kt`, `Provider.kt`, `PrivacyDisclosure.kt`, `PolishCloudRungs.kt`, `PrivacyPage.kt`, `PolishLadder.kt`, `PolishSettingsViewModel.kt`, `PolishService.kt`, `:llama-android`, `:mnn-android`, `:accelerator-benchmark`, `AndroidManifest.xml`, AIDL, Room schemas.
- **Exact revert steps:** `git revert <commit-sha>` cleanly restores all 4 production files and test changes with zero data migration or schema impact.

## 13. Ship criteria specific to THIS change

**Target:** Pass if `ProviderKeystoreRecoveryTest`, `HttpProviderTransportCancelAndIdleTest`, `ProviderPolishClientTest`, `ProviderModelDiscoveryClientTest`, `ProviderClientShapeTest`, and the full JVM suite pass with 0 failures/errors/skips, `REQUEST_EXECUTOR` and `PROBE_EXECUTOR` report `allowsCoreThreadTimeOut() == true` and reclaim to `poolSize == 0`, gated pre-execution cancel/timeout sends 0 requests (with 1-request uncancelled control), and `AndroidKeystoreSecretStoreTest` passes alias-loss Save/Remove recovery on the disposable emulator | Verify: `scripts/measure-tests.sh`

- [ ] A confirmed unreadable or alias-lost cloud secret no longer blocks saving a replacement API key from Settings (`KeyRung.FIELD`) or clearing via `clearSelection()`, while transient/wrapped Keystore2 outages (`UnrecoverableKeyException`, `InvalidKeyException`, `IllegalBlockSizeException`, `KeyStoreException`, `ProviderException`) and I/O errors abort safely without deleting `KEY_ALIAS` or mutating preferences.
- [ ] Cancelling or timing out a prepared OkHttp `Call` before `call.execute()` sends 0 requests to the server (with an uncancelled control sending 1), and in-flight calls are cancelled via `Call.cancel()`.
- [ ] `REQUEST_EXECUTOR` (4) and `PROBE_EXECUTOR` (3) expire idle daemon threads to 0 after 15 s idle while preserving full 4-way and 3-way parallelism.
- [ ] `AndroidKeystoreSecretStoreTest` passes on the disposable emulator with real Keystore alias deletion while retaining `provider-secrets.v1`.

## 13b. Known limits

- **Settings UI `Remove` affordance on `KeyRung.FIELD` (deferred follow-up):** When a stored cloud secret becomes unreadable, `storedProviders()` omits it so `PolishLadder` displays `KeyRung.FIELD`, where the user can paste a replacement key (immediately unblocking cloud polish) or switch to "This phone" in Rung 1, while the `Remove` button currently appears only in `KeyRung.CONNECTED` (`PolishCloudRungs.kt:201-231`). Exposing `Remove` alongside the replacement field on `KeyRung.FIELD` requires coordinated changes in `SecretStore.kt`, `PolishSettingsViewModel.kt`, `PolishLadder.kt`, and `PolishCloudRungs.kt` (`PolishCloudRungs.kt` is exclusively owned by `@fix-privacy-disclosure` in this sprint) and is routed as a follow-up PR.
- **Hardware TEE/Knox invalidation (`NOT VERIFIED`):** Live hardware `KeyPermanentlyInvalidatedException` emission cannot be reproduced on the host JVM or standard emulator; the classification predicate is verified on the JVM and real alias loss with retained ciphertext is verified on the disposable emulator.
- **Multi-provider alias loss:** If `KEY_ALIAS` is lost while multiple providers have entries in `provider-secrets.v1`, saving a replacement key for provider A regenerates `KEY_ALIAS` and restores provider A; provider B's unrecoverable old ciphertext stays hidden by `storedProviders()` until the user replaces or removes provider B (not opportunistically purged during provider A's save).
- **`retryOnConnectionFailure(false)` on `BASE_CLIENT`:** Consistent with `FeedbackSender.kt:72`, OkHttp does not automatically fall back across secondary DNS IPs inside one transport attempt; `ProviderPolishClient` retains ownership of network retries (2 retries at 1 s then 3 s), while key check / model listing report unreachable immediately.

## 14. Open questions

None.

## 15. Related

- Audit source: `/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/12/20261226-123823-android-5h-swarm-sprint-ac86/audit/engines-audit.md` (F3, F7, F11)
- Prior plans: `docs/feature-requests/issue-81-2026-09-02-ai-polish-ladder.md`, `docs/feature-requests/issue-189-2026-09-20-provider-client-split.md`
- Rules: `.claude/rules/keystore-security.md`, `.claude/rules/architecture-rules.md` (`no-idle-cost`), `.claude/rules/code-design-rules.md` (`grep-the-dependency-before-hand-rolling`, `route-gaps-not-block-on-them`)
