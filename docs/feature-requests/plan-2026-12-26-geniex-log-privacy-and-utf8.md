# GenieX Native Stdout/Stderr Logcat Silencing (F-01) and Verification of Falsified Audit Claims — 2026-12-26

GitHub issue: none (Native, Onboarding & Entry-Points Audit findings F-01 and F-07). Tier: MEDIUM. Status: APPROVED (founder autopilot 2026-12-26).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code (`app/src/main/cpp/geniex_log_silencer.cpp`, `app/src/main/java/com/envi/wispr/polish/S1NativeLog.kt`, `app/build.gradle.kts`, and tests under `app/src/test/**` and `app/src/androidTest/**`).
`mixed_pr: true` (also adds this plan document under `docs/feature-requests/`, activating the `Docs/dev-tooling` `cited-symbols` check).

**PAR rows closed:** none (closes the verified native `stdout`/`stderr` logcat bypass in `libnpu_jni.so` `JNI_OnLoad` (external) under the existing `geniex_log_silencer.cpp` privacy enforcer in `CLAUDE.md` and `#194`).

**Hardware UAT:** Y

Plain-English success on the S26 / emulator:
1. On the arm64 emulator (`S1NativeLogDeviceTest`), loading the shipped `libnpu_jni.so` via `GenieXSdk.getInstance()` reproduces the vendor `pipe:[...]` hijack of FDs 1 and 2, and calling `S1NativeLog.installContentFreeLogger()` restores `/proc/self/fd/1` and `/proc/self/fd/2` to `/dev/null` and delivers immediate EOF to pipe readers so both detached vendor redirect threads terminate.
2. On the Galaxy S26 (`GenieXPrivacyHardwareDeviceTest`), an accepted S1-mini dictation served by `geniex-0.4.0-llama_cpp` (`S1RuntimeKind.GENIEX`) containing a distinctive synthetic canary phrase and a spoken thumbs-up emoji (`"thumbs up emoji"` -> `👍`) succeeds, preserves the canary phrase and `👍`, keeps `/proc/<pid>/fd/1` and `/proc/<pid>/fd/2` of `:polish` resolved to `/dev/null` (vs `pipe:[...]` on the unpatched control build), preserves `/dev/null` on both descriptors after switching to EG-1 Micro (`S1RuntimeKind.MNN_CPU`) in the same `:polish` PID, and leaves zero occurrences of the canary phrase across all logcat tags (including `GenieXSdk`).

## Preface — User Rubric

1. **Who is this user in this moment?** **Dr. Elena Vasquez** (privacy-first clinician running 100% on-device local polish on a Galaxy S26) and **Meera Patel** / **Priya Ramachandran** (users switching between S1-mini and EG-1 Micro in Settings within the same `:polish` process).
2. **Why would they want this?** In their words: "I picked on-device polish so nothing from the local engines leaks into system logs, even when I switch between S1-mini and EG-1 Micro."
3. **How would they invoke it?** Automatically during `S1GenieXRuntime.initializeSdk()` before any GenieX inference or subsequent MNN runtime switch inside `:polish` — zero user taps or settings.
4. **What app are they in?** EHR/notes apps, Slack, GitHub, Gmail, WhatsApp, and EnviousWispr Settings when switching local polish models.
5. **What is their natural input?**
   - "Patient reports mild fatigue after starting the new dosage on Tuesday morning."
   - "Sounds great, see you soon, thumbs up emoji."
   - "Please review the emerald falcon ledger tomorrow morning, thumbs up emoji."
   - Switching AI Polish from S1-mini to EG-1 Micro and dictating a follow-up sentence in the same `:polish` process.
   - Running an S1-mini take on a Qualcomm phone followed by an EG-1 Micro take under `MNN_USE_LOGCAT=OFF`.
6. **What does success feel like?** Local polish runs cleanly across model switches while `:polish`'s native `stdout`/`stderr` stay sealed to `/dev/null`, matching Android's standard app-process descriptor state, with zero dictated content in logcat.
7. **What does wrong-not-broken look like?** Both S1-mini and EG-1 Micro polish text cleanly while `libnpu_jni.so`'s hidden pipe threads silently funnel every native `printf`/`fprintf` (external) line (including MNN output that `MNN_USE_LOGCAT=OFF` intended to suppress) into Android logcat under tag `GenieXSdk`.
8. **What would a power user hack around this to get?** Force-stopping the app after switching away from S1-mini to kill the `:polish` process and its redirected file descriptors.
9. **What level of control would they want?** Zero controls — sealing native process stdio after vendor library load is an unconditional privacy invariant.

### Cross-persona check

- **Dr. Elena Vasquez / Priya Ramachandran / Aaron Wu / Marcus Weber / Meera Patel / Diana Foster / Frank Chen:** All benefit from restoring `:polish`'s `stdout`/`stderr` to `/dev/null` and releasing the two idle 1 MiB redirect pipe buffers/threads; keeping `LlmWrapper.generateStreamFlow` and Android ART's native 4-byte UTF-8 handling avoids introducing untested S26 regressions or breaking valid supplementary Unicode input such as `𠮟`. No persona tension exists.

---

## 0. TL;DR

Re-verification of pinned `com.qualcomm.qti:geniex-android:0.4.0` (`libnpu_jni.so` ARM64 disassembly and AOSP ART JNI source) narrowed audit findings F-01 and F-07 to one real, verified native privacy defect and two falsified static premises:
- **Verified defect (fixed here — F-01 Part B):** `GenieXSdk.<clinit>` loads `libnpu_jni.so`, whose `JNI_OnLoad` (`0x313d4`) calls `jniutils::setup_redirect_stdout_stderr()` (`setup_redirect_stdout_stderr` (external), `0x35ad4`), redirecting `STDOUT_FILENO` (external) (1) and `STDERR_FILENO` (external) (2) into two 1 MiB pipes drained by detached threads to `__android_log_print`. Those streams stay hijacked when `:polish` switches from GenieX S1-mini to MNN EG-1 Micro, defeating `MNN_USE_LOGCAT=OFF` (`printf`). We fix this inside the existing JNI entry point `S1NativeLog.installContentFreeLogger()` in `app/src/main/cpp/geniex_log_silencer.cpp` by `dup2` (external)-ing `/dev/null` onto FDs 1 and 2 (closing the sole pipe write ends so both detached reader threads immediately receive EOF and exit) and flushing C stdio buffers into `/dev/null`.
- **Falsified static premise (retracted, guarded by S26 canary test — F-01 Part A):** On pinned GenieX `0.4.0`, `Java_com_geniex_sdk_jni_Llm_generate` (external) (`0x373c0..0x37590`) delivers `LlmGenerateResult` (external) to `callback.onComplete` (`0x373cc`), frees `output.text`, jumps to `0x37564` (`mov x21, xzr`), and returns `null` to `LlmWrapper.generateStreamFlow()`. Thus `Log.d("GenieXSdk", "llm result:" + result)` receives `null`, not dictated text. We keep `LlmWrapper.generateStreamFlow` (avoiding unverified JNI wrapper churn on S26) and add a real-device canary logcat sweep in `GenieXPrivacyHardwareDeviceTest`.
- **Falsified static premise (retracted, verified by S26 emoji take — F-07):** Unlike Oracle OpenJDK's JNI spec, Android ART's `GetStringUTFChars` emits standard 4-byte UTF-8 for valid surrogate pairs (`kUtfUse4ByteSequence = true`) and CheckJNI's `CheckUtfBytes` (external) explicitly accepts 4-byte UTF-8 in `NewStringUTF`. We do not strip emojis or block supplementary characters in `S1GenieXRuntime`; `PolishPipeline.kt:114` (`EmojiRestorer.restore`) remains the single emoji restoration owner, and `GenieXPrivacyHardwareDeviceTest` verifies user-visible `👍` survival without CheckJNI abort on S26.

Consolidation: both GenieX native log defenses (replacing `geniex_set_log` and restoring `stdout`/`stderr` to `/dev/null`) live behind the single existing `S1NativeLog.installContentFreeLogger()` entry point in `app/src/main/cpp/geniex_log_silencer.cpp`, with zero edits to `PolishService.kt`, `S1GenieXRuntime.kt`, `EmojiRestorer.kt`, or `app/proguard-rules.pro`.

---

## 1. Problem

Verified directly from `com.qualcomm.qti:geniex-android:0.4.0` (`jni/arm64-v8a/libnpu_jni.so` via NDK 29 `llvm-objdump` / `llvm-readelf`, `jars/classes.jar` via `javap -c -p`) and AOSP ART:

1. **Verified defect — `libnpu_jni.so` `JNI_OnLoad` redirects `:polish` `stdout`/`stderr` to logcat (F-01 Part B):**
   - `GenieXSdk.<clinit>` calls `System.loadLibrary("npu_jni")`.
   - `libnpu_jni.so` `JNI_OnLoad` (`0x313d4`) unconditionally calls `jniutils::setup_redirect_stdout_stderr()` (`0x35ad4`), which allocates two 1 MiB pipes (`fcntl` `F_SETPIPE_SZ` (external) = `1048576`), `dup2`s `stdout_pipe[1]` -> `1` and `stderr_pipe[1]` -> `2`, immediately closes both temporary write FDs (`0x35b48`, `0x35bf0`), and detaches two `std::thread` loops (`redirect_output_to_logcat` (external), `0x35964`) that `read()` each pipe and pass lines to `__android_log_print`.
   - `app/src/main/cpp/geniex_log_silencer.cpp` only overwrites `libgeniex.so`'s `geniex_set_log` callback and leaves FDs 1 and 2 connected to Qualcomm's logcat pipes.
   - Because `PolishService.runtimeFor()` (`PolishService.kt:116-137`) reuses the same `:polish` process when switching from `S1RuntimeKind.GENIEX` (S1-mini) to `S1RuntimeKind.MNN_CPU` (EG-1 Micro), `MNN_USE_LOGCAT=OFF` (`mnn-android/src/main/cpp/CMakeLists.txt:23`, which maps `MNN_PRINT` (external) / `MNN_ERROR` (external) to `printf`) is defeated for the remainder of `:polish`'s lifetime, and any native `stdout`/`stderr` output from MNN, llama.cpp, or vendor libraries flows to logcat.
2. **Audit premises falsified during grounding (documented to prevent regressions):**
   - *F-01 Part A (`LlmWrapper.generateStreamFlow` `Log.d`):* `Java_com_geniex_sdk_jni_Llm_generate` (`0x373c0..0x37590`) checks `cbz x20, 0x375b4` (`callback == null`). When `callback != null` (always true in `LlmWrapper.generateStreamFlow`), it calls `jni_cb_call_complete` (external) (`0x373cc`), frees `output.text` (`0x37478`), branches to `0x37564` (`mov x21, xzr`), and returns `null` (`0x37590`). The wrapper's `Log.d("GenieXSdk", "llm result:" + result)` receives `null` on pinned GenieX `0.4.0`. Its exception catch block (`Log.d("GenieXSdk", "llm generate failed code:" + e.getMessage())`) receives `RuntimeException("LLM generate failed: <static error>")` from `geniex_get_error_message` (external); whether any other exception message could expose dictated text is unverified and will be tested with a real-device canary.
   - *F-07 (`GetStringUTFChars`/`NewStringUTF` Modified UTF-8 on GenieX):* Calling `GetStringUTFChars` (`0x31984`) and `NewStringUTF` (`0x37340`) in `libnpu_jni.so` does not demonstrate 6-byte CESU-8 encoding or CheckJNI `SIGABRT` (external) on Android 13+ (`minSdk = 33`), because AOSP ART emits 4-byte UTF-8 for valid surrogate pairs in `GetStringUTFChars` (`jni_internal.cc`) and accepts 4-byte UTF-8 in CheckJNI `CheckUtfBytes` (`check_jni.cc`). Stripping emojis or rejecting supplementary characters such as `𠮟` in `S1GenieXRuntime` would degrade valid inputs without a reproduced failure.

---

## 2. Goals & non-goals

### 2.1 Goals
- Extend the existing `Java_com_envi_wispr_polish_S1NativeLog_installContentFreeLogger` JNI function in `app/src/main/cpp/geniex_log_silencer.cpp` (preserving `-Wl,-z,max-page-size=16384` 16 KB ELF alignment) to atomically redirect `STDOUT_FILENO` (1) and `STDERR_FILENO` (2) back to `/dev/null` via `EINTR` (external)-safe `dup2`, close the temporary descriptor, and `fflush` (external) `stdout`/`stderr` after `dup2` so any buffered bytes go to `/dev/null` and both `libnpu_jni.so` pipe reader threads terminate immediately on EOF.
- Run stdio restoration unconditionally inside `installContentFreeLogger()` even if `dlopen`/`dlsym` fails, while preserving fail-closed negative return codes (`-1` / `-2` / vendor error / `-10`..`-12`) so `S1GenieXRuntime.initializeSdk()` still refuses inference if either guard fails.
- Prove the real `libnpu_jni.so` hijack-and-restore on the arm64 emulator (`S1NativeLogDeviceTest`) — loading real `libnpu_jni.so` via `GenieXSdk.getInstance()`, asserting FDs 1 and 2 became `pipe:[...]`, calling `S1NativeLog.installContentFreeLogger()`, asserting both resolve to `/dev/null`, and independently proving immediate pipe EOF via `Os.pipe()`.
- Add a JVM Drift Guard (`S1NativeLogShapeTest`) with a two-way positive/allowed control verifying `geniex_log_silencer.cpp`, `app/src/main/cpp/CMakeLists.txt`, and `S1GenieXRuntime.kt` preserve both silencing defenses and 16 KB alignment, and register `geniex_log_silencer.cpp` + `CMakeLists.txt` as test task inputs in `app/build.gradle.kts`.
- Add a dedicated S26 `:polish` hardware instrumentation test class (`GenieXPrivacyHardwareDeviceTest.kt`, matching `Eg1MicroHardwareDeviceTest.kt` so general portable-CPU `PolishServiceDeviceTest` runs stay unaffected) verifying on S26: (a) an accepted S1-mini result served by `geniex-0.4.0-llama_cpp` (`S1RuntimeKind.GENIEX`) preserves a synthetic canary phrase and user-visible `👍`, resolves `:polish` FDs 1 and 2 to `/dev/null` (failing if unreadable), and leaks zero canary words across all logcat tags (after asserting a non-canary sweep marker); and (b) switching from GenieX S1-mini to MNN EG-1 Micro in the same `:polish` PID keeps both FDs on `/dev/null` with zero canary leaks.

### 2.2 Non-goals
- Keep `LlmWrapper.generateStreamFlow` in `S1GenieXRuntime.kt` on pinned GenieX `0.4.0`; do NOT replace `LlmWrapper` with a direct `com.geniex.sdk.jni.Llm` (external) bridge unless a real-device canary reproduces dictated content in any Java SDK log (including exception paths) or GenieX is upgraded past `0.4.0`.
- Do NOT add a Kotlin prompt UTF-8 guard or modify `EmojiRestorer.kt` for F-07; reopen F-07 only if a supported-device (S26) run reproduces JNI corruption or a CheckJNI abort on valid supplementary Unicode input.
- Do NOT edit `PolishService.kt`, `EgOneMnnRuntime.kt`, `EngineBindings.kt`, `EngineCache.kt`, `EngineWarmUp.kt`, or `mnn_jni.cpp` (owned by PR `#713`).
- Do NOT modify `app/proguard-rules.pro` (`S1NativeLog` `native <methods>;` and `com.geniex.sdk.**` are already kept and verified by `R8ProguardContractTest`).

---

## 2.5 Grounding brief — MANDATORY before §3

### 1. Trace producer → owner → consumer, end to end

Command used to trace all GenieX and silencer references:
```text
grep -rn "S1GenieXRuntime\|S1NativeLog\|LlmWrapper\|com\.geniex" app/src/ llama-android/src/ mnn-android/src/
```
Verified call chain:
1. `PolishService.kt:126` -> `S1Runtime.create(kind, applicationContext, deadlineScheduler)` (`S1Runtime.kt:35`) -> `S1GenieXRuntime(context)`.
2. `PolishService.kt:854` -> `S1GenieXRuntime.load()` -> `S1GenieXRuntime.initializeSdk()` (`S1GenieXRuntime.kt:158-184`):
   - Sets `GENIEX_LOG=none`, `GGML_HEXAGON_ARCH=75`, `GGML_HEXAGON_NDEV=0`.
   - Calls `GenieXSdk.getInstance()` -> `<clinit>` calls `System.loadLibrary("npu_jni")` -> `libnpu_jni.so` `JNI_OnLoad` (`0x313d4`) calls `setup_redirect_stdout_stderr()` (`0x35ad4`), prints two static startup banner lines, sets `geniex_set_log(0x31458)`, calls `geniex_init` (external).
   - Calls `check(S1NativeLog.installContentFreeLogger() == 0)` (`S1GenieXRuntime.kt:172`, `S1NativeLog.kt:9`, `geniex_log_silencer.cpp:15-25`) -> now silences BOTH `stdout`/`stderr` (restoring FDs 1 and 2 to `/dev/null` and ending both detached pipe reader threads on EOF) AND `libgeniex.so`'s `geniex_set_log(content_free_log)`.
   - Calls `sdk.init(context.applicationContext, callback)`.
3. Runtime switch in `:polish` (`PolishService.kt:116-137`): switching from `S1RuntimeKind.GENIEX` (S1-mini) to `S1RuntimeKind.MNN_CPU` (EG-1 Micro) closes `S1GenieXRuntime` and constructs `EgOneMnnRuntime` in the same `:polish` process. Because `installContentFreeLogger()` already restored FDs 1 and 2 to `/dev/null`, MNN's `MNN_USE_LOGCAT=OFF` (`printf`) stays silent across the switch with zero edits to `PolishService.kt`.
4. `S1GenieXRuntime.generate()` (`S1GenieXRuntime.kt:101-147`) continues to use `LlmWrapper.generateStreamFlow()` with `PolishPipeline.kt:114` (`EmojiRestorer.restore`) owning post-polish emoji restoration.

### 2. Find the existing authority before proposing one

- **GenieX native log silencing:** `S1NativeLog` (`app/src/main/java/com/envi/wispr/polish/S1NativeLog.kt`) and `app/src/main/cpp/geniex_log_silencer.cpp` (`libenviouswispr-geniex-log.so`, linked with `-Wl,-z,max-page-size=16384` in `app/src/main/cpp/CMakeLists.txt`). Both operations stay behind `installContentFreeLogger()`.
- **App logcat diagnostics & crash reporting:** `DebugLogger` (`app/src/main/java/com/envi/wispr/debug/DebugLogger.kt`) writes directly through `android.util.Log.d/i/w/e` and `LocalLog` — never `stdout`/`stderr`. Sentry (`SentryBootstrap.kt`, `ModelBootstrapApplication.kt`) uses Java/NDK exception & signal capture — never `stdout`/`stderr`.
- **Emoji restoration:** `EmojiRestorer.restore` called from `PolishPipeline.kt:114` remains the sole owner.
- **Device polish fixture:** `PolishServiceDeviceTest.kt` (`polishPid()` at line `214`, `FirebaseModelFixture.stageS1IfRequested` / `stageEg1IfRequested`) already owns real `:polish` binder tests.

### 3. Read prior attempts and live direction

- `#194` (`DiagnosticsShapeTest.kt`): locks `:app` Kotlin logging to `DebugLogger.kt` and `s1_jni.cpp`'s `llama_log_callback` to an empty body; `app/build.gradle.kts:245-256` registers shape-test source inputs so Gradle never replays stale cache on edits to those files.
- `#449` (`S1RuntimeKind.kt`, `S1RuntimeKindTest.kt`): pins `GENIEX_VERSION = "0.4.0"` against `app/build.gradle.kts`.
- `#473` (`S1GenieXRuntime.kt:166-170`): sets `GGML_HEXAGON_ARCH=75` and `GGML_HEXAGON_NDEV=0` before `GenieXSdk.getInstance()` for Galaxy S22; unchanged.
- `#532` (`native/jni_utf8.hpp`, `S1NativeDeviceTest.kt`): standard UTF-8 JNI conversion in first-party `s1_jni.cpp` and `mnn_jni.cpp`; unchanged.
- Active PR `#713` (`fix/engine-bindings-and-polish-mnn`): edits `PolishService.kt`, `EgOneMnnRuntime.kt`, `EngineBindings.kt`, `EngineCache.kt`, `EngineWarmUp.kt`, `mnn_jni.cpp` — zero file overlap with this PR.

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

- **Process boundary (`:polish` vs main):** `S1NativeLog.installContentFreeLogger()` runs in `:polish` (only when `S1GenieXRuntime` initializes). Redirecting FDs 1 and 2 to `/dev/null` affects only `:polish`, restoring Android Zygote's standard `/dev/null` bindings for app processes.
- **Native library load order and emulator executability:** `llvm-readelf -d` proves `libgeniex.so` needs only `[libm.so, libdl.so, libc.so]` and `libnpu_jni.so` needs only `[liblog.so, libgeniex.so, libm.so, libdl.so, libc.so]` (no `libOpenCL.so` or Qualcomm hardware dependency). Thus `S1NativeLogDeviceTest` can load the real `libnpu_jni.so` via `GenieXSdk.getInstance()` on the arm64 emulator and observe the real `pipe:[...]` hijack and `/dev/null` restoration.
- **Error-path ordering inside `installContentFreeLogger()`:** `GenieXSdk.getInstance()` has ALREADY run `JNI_OnLoad` (`setup_redirect_stdout_stderr()`) before `installContentFreeLogger()` is called. Running `silence_native_stdio()` unconditionally before early error returns on `dlopen`/`dlsym` ensures that even if `libgeniex.so` fails to expose `geniex_set_log`, `:polish` does not retain redirected `stdout`/`stderr` when falling back or switching to MNN — while still returning the negative error code (`-1`/`-2`) to fail `initializeSdk()` closed.
- **Flushing order:** `fflush(stdout)` and `fflush(stderr)` MUST execute AFTER `dup2` (never before), so any buffered bytes drain into `/dev/null` rather than into Qualcomm's logcat pipes.
- **Same-UID `/proc/<pid>/fd` verification:** On debuggable builds, instrumentation and `:polish` share the app UID (`Eg1MicroHardwareDeviceTest.kt:423`). Reading `/proc/<pid>/fd/1` and `/proc/<pid>/fd/2` via `Os.readlink` (`readlink` (external), failing explicitly if unreadable) avoids silently passing on portable CPU or unreadable descriptors.

### 5. Prove the high-risk premises

1. **`libnpu_jni.so` `JNI_OnLoad` -> `setup_redirect_stdout_stderr()` (`llvm-objdump -d -C`):**
   - `0x313e0`: `bl setup_redirect_stdout_stderr`
   - `0x35b38` / `0x35b48`: `dup2(stdout_pipe[1], 1)` followed immediately by `close(stdout_pipe[1])` — FD 1 is the sole remaining write end.
   - `0x35be0` / `0x35bf0`: `dup2(stderr_pipe[1], 2)` followed immediately by `close(stderr_pipe[1])` — FD 2 is the sole remaining write end.
   - `0x359ac..0x359f4` -> `0x35a90`: `redirect_output_to_logcat` exits its `read()` loop on `<= 0` (EOF), calls `close(fd)`, and returns (terminating the detached thread).
2. **`libnpu_jni.so` `Java_com_geniex_sdk_jni_Llm_generate` streaming return value (`llvm-objdump -d -C`):**
   - `0x373c0: cbz x20, 0x375b4` (`callback == null` returns `LlmGenerateResult`).
   - When `callback != null`: `0x373cc` calls `jni_cb_call_complete`, `0x37478` frees `output.text`, `0x3747c` branches to `0x37564: mov x21, xzr`, and `0x37590` returns `null`. Every streaming path (success, error, C++ catch) returns `null` to `LlmWrapper.generateStreamFlow()`.
3. **All other `.so` files in `geniex-android:0.4.0` (`llvm-nm -D`):**
   - Only `libnpu_jni.so` imports `__android_log_print`; `libgeniex.so`, `libgeniex_core.so`, `libgeniex_plugin_llama_cpp.so`, `libllama.so`, and `libggml*.so` do not. `libgeniex_plugin_llama_cpp.so` `create_plugin` (external) (`0x3c970`) routes `llama_log_set` through `geniex_log` (external), which `geniex_set_log(content_free_log)` silences.
4. **AOSP ART JNI UTF-8 behavior (`jni_internal.cc`, `check_jni.cc`):**
   - `GetStringUTFChars` emits standard 4-byte UTF-8 for valid surrogate pairs (`kUtfUse4ByteSequence = true`).
   - CheckJNI `CheckUtfBytes` accepts 4-byte UTF-8 sequences in `NewStringUTF` (`"We also accept 4-byte UTF sequences in place of encoded surrogate pairs"`).

---

## 3. Design

### 3.1 Silence native `stdout`/`stderr` inside `geniex_log_silencer.cpp`
- In `app/src/main/cpp/geniex_log_silencer.cpp`:
  - Include `<cerrno>`, `<cstdio>`, `<fcntl.h>`, `<unistd.h>`.
  - Add file-local `int silence_native_stdio()`:
    - Open `/dev/null` with `open("/dev/null", O_WRONLY | O_CLOEXEC)`; return `-10` if `< 0`.
    - Loop `dup2(devnull, STDOUT_FILENO)` while `< 0 && errno == EINTR`; on non-`EINTR` error record `-11`.
    - Loop `dup2(devnull, STDERR_FILENO)` while `< 0 && errno == EINTR`; on non-`EINTR` error record `-12` (still closing `devnull` cleanly before returning).
    - If `devnull != STDOUT_FILENO && devnull != STDERR_FILENO`, call `close(devnull)`.
    - If `rc == 0`, call `fflush(stdout)` and `fflush(stderr)` so any buffered stdio data drains to `/dev/null`.
    - Return `rc` (`0` on success, `-10`/`-11`/`-12` on failure).
  - In `Java_com_envi_wispr_polish_S1NativeLog_installContentFreeLogger`:
    - Call `const int stdio_rc = silence_native_stdio();` first.
    - Keep `dlopen("libgeniex.so", RTLD_NOW | RTLD_NOLOAD)` -> fallback `dlopen("libgeniex.so", RTLD_NOW)` (`return -1` if null), `dlsym(handle, "geniex_set_log")` (`return -2` if null), `const int32_t log_rc = set_log(content_free_log);`, returning `log_rc` if non-zero.
    - Return `stdio_rc`.
- Update `app/src/main/java/com/envi/wispr/polish/S1NativeLog.kt` KDoc to document both responsibilities of `installContentFreeLogger()`.
- Register `src/main/cpp/geniex_log_silencer.cpp` and `src/main/cpp/CMakeLists.txt` in `app/build.gradle.kts` `tasks.withType<Test>()` inputs so JVM Drift Guard runs never replay stale cache on C++/CMake edits.

### 3.2 Rejected alternatives
- **Replacing `LlmWrapper.generateStreamFlow` with direct `com.geniex.sdk.jni.Llm`:** Rejected on pinned GenieX `0.4.0` because `libnpu_jni.so` (`0x37564`) clears the JNI return value to `null` on every streaming call; replacing the shipped wrapper adds unexecuted S26 JNI risk without fixing an active leak. Reopen if S26 canary testing reproduces dictated content in any Java SDK log or on a GenieX SDK upgrade.
- **Stripping non-BMP emojis / refusing supplementary characters in `S1GenieXRuntime`:** Rejected because AOSP ART (`jni_internal.cc` / `check_jni.cc`) handles valid 4-byte UTF-8 surrogate pairs natively, and stripping/refusing would regress valid supplementary Unicode (`𠮟`) and unnecessarily perturb emoji prompts. Reopen only if S26 reproduces JNI encoding corruption or CheckJNI abort.
- **Recycling `:polish` inside `PolishService.runtimeFor()` on model switch:** Rejected because it leaves `stdout`/`stderr` redirected during S1-mini execution, leaves two idle 1 MiB pipe threads running, and collides with PR `#713` in `PolishService.kt`.

---

## 3b. Ownership justification

*Restoring native `stdout`/`stderr` to `/dev/null` lives inside `app/src/main/cpp/geniex_log_silencer.cpp` behind `S1NativeLog.installContentFreeLogger()` because `S1NativeLog` is already the single fail-closed privacy gate called right after `GenieXSdk.getInstance()` loads `libnpu_jni.so`; the alternative was adding a second JNI method or recycling `:polish` in `PolishService.kt`, which would split one vendor-load privacy invariant across two call sites and collide with PR `#713`.*

---

## 4. MANDATORY — contract deltas

- `S1NativeLog.installContentFreeLogger(): Int`: keeps the exact same signature (`0` = success, negative = failure), and now guarantees BOTH (a) `libgeniex.so`'s log callback is replaced with `content_free_log` AND (b) process `STDOUT_FILENO` (1) and `STDERR_FILENO` (2) are restored to `/dev/null` (returning `-10`/`-11`/`-12` if `/dev/null` open or `dup2` fails, while still sealing stdio before any `-1`/`-2` error return).
- No Kotlin API, AIDL, ProGuard, or `S1GenieXRuntime` public/internal signature changes.

---

## 5. MANDATORY — end-to-end state and lifecycle audit

- **Async & lifecycle matrix (Interrupted, Deleted, Mutated, Concurrent, Absent, Stale):**
  - *Interrupted (`EINTR` during `dup2`):* retried in a bounded loop until success or non-`EINTR` `errno`.
  - *Interrupted (`:polish` process death):* OS reclaims FDs; next `:polish` launch re-runs `S1GenieXRuntime.initializeSdk()` -> `S1NativeLog.installContentFreeLogger()`.
  - *Deleted (`/dev/null` unavailable or `libgeniex.so` missing):* returns negative error code (`-10`/`-1`), causing `S1GenieXRuntime.initializeSdk()` to throw `S1RuntimeInitializationException` (`initializationFailed = true`) and fail open to deterministic cleanup.
  - *Mutated (S1-mini -> EG-1 Micro runtime switch in same `:polish` process):* FDs 1 and 2 remain bound to `/dev/null` after `S1GenieXRuntime.close()`, so MNN under `MNN_USE_LOGCAT=OFF` stays silent without restarting `:polish`.
  - *Concurrent (`S1PolishThread` serialization):* `PolishService` serializes all `S1Runtime` loads/switches on `S1PolishThread`; `installContentFreeLogger()` is idempotent on repeat loads (re-applying `dup2(/dev/null, 1/2)` and `geniex_set_log(content_free_log)` safely).
  - *Absent (FD 1 or FD 2 previously closed so `open("/dev/null")` returns `1` or `2`):* `if (devnull != STDOUT_FILENO && devnull != STDERR_FILENO) close(devnull)` avoids closing FD 1 or FD 2; `dup2(devnull, 1)` and `dup2(devnull, 2)` both succeed.
  - *Stale (buffered C stdio data prior to `dup2`):* `fflush(stdout)` and `fflush(stderr)` run strictly AFTER `dup2`, draining buffers to `/dev/null` instead of Qualcomm's pipes.
- **Populations enumerated:**
  - All callers of `S1NativeLog`: `S1GenieXRuntime.kt:172` and `R8ProguardContractTest.kt:173`; enumerated, none else found.
  - All callers of `GenieXSdk`: `S1GenieXRuntime.kt:171` only; enumerated, none else found.
  - All `.so` files in `geniex-android:0.4.0` calling `setup_redirect_stdout_stderr` or importing `dup2` + `__android_log_print`: `libnpu_jni.so` only; enumerated, none else found.

---

## 6. MANDATORY — downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| `S1NativeLog.installContentFreeLogger()` seals FDs 1 & 2 to `/dev/null` | `S1GenieXRuntime.initializeSdk` (`S1GenieXRuntime.kt:172`) | Checks `== 0`, silences `geniex_set_log` only | Checks `== 0`, silences both `geniex_set_log` and `stdout`/`stderr` | No | `S1NativeLogShapeTest`, `S1NativeLogDeviceTest` |
| `:polish` FDs 1 & 2 stay `/dev/null` after GenieX load | `EgOneMnnRuntime` / `MnnNative` after model switch (`PolishService.kt:116-137`) | MNN `MNN_USE_LOGCAT=OFF` (`printf`) leaks to logcat via GenieX pipes | MNN `printf` goes to `/dev/null`, zero logcat leak | No | `GenieXPrivacyHardwareDeviceTest` (S26) |
| `libenviouswispr-geniex-log.so` native binary | Android 15+ 16 KB page-size devices | Built with `-Wl,-z,max-page-size=16384` | Retains `0x4000` ELF `LOAD` alignment | No | `S1NativeLogShapeTest` + `llvm-readelf -l` |

---

## 7. MANDATORY — failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| `/dev/null` open or `dup2` fails (`-10`/`-11`/`-12`) | `geniex_log_silencer.cpp` | `S1GenieXRuntime.initializeSdk` -> `PolishService.loadModel` | Deterministic cleaned text lands normally (`initializationFailed = true`, no crash, no log leak) | Existing fallback/qualification state only | Next `:polish` load |
| `libgeniex.so` or `geniex_set_log` missing (`-1`/`-2`) | `geniex_log_silencer.cpp` | `S1GenieXRuntime.initializeSdk` -> `PolishService.loadModel` | Deterministic cleaned text lands normally; FDs 1 & 2 already restored to `/dev/null` | Existing fallback/qualification state only | Next `:polish` load |
| Unreadable `/proc/<pid>/fd/1` or `/proc/<pid>/fd/2` during device test | `GenieXPrivacyHardwareDeviceTest` | Device test runner | Test fails loudly (never silently passes as verified) | None | Re-run on debuggable target |

---

## 8. MANDATORY — caller-visible signals audit

- `S1NativeLog.installContentFreeLogger()` return code: `0` means both `geniex_set_log` and `stdout`/`stderr` are silenced; any non-zero value (`-1`, `-2`, vendor error code, `-10`, `-11`, `-12`) fails `check(... == 0)` in `S1GenieXRuntime.initializeSdk()` and prevents GenieX inference.
- `S1GenieXRuntime.initializationFailed`, `activeComputeUnit`, `lastGeneration`: unchanged.

---

## 9. MANDATORY — fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| `installContentFreeLogger() != 0` | `cleaned` | `DeterministicCleanup` (`PolishPipeline.kt:41`) | Last completed stage before local polish | Non-blank deterministic text | Raw ASR text | `PolishService.run` |

---

## 10. File-by-file changes

Production files:
- `app/src/main/cpp/geniex_log_silencer.cpp`: add `silence_native_stdio()` (`open("/dev/null", O_WRONLY | O_CLOEXEC)`, `EINTR`-safe `dup2` onto `STDOUT_FILENO` and `STDERR_FILENO`, close temp FD, `fflush(stdout)`/`fflush(stderr)` after `dup2`) and call it unconditionally inside `Java_com_envi_wispr_polish_S1NativeLog_installContentFreeLogger`.
- `app/src/main/java/com/envi/wispr/polish/S1NativeLog.kt`: update KDoc to document both `geniex_set_log` silencing and `stdout`/`stderr` restoration to `/dev/null`.
- `app/build.gradle.kts`: declare `src/main/cpp/geniex_log_silencer.cpp` and `src/main/cpp/CMakeLists.txt` as `tasks.withType<Test>()` inputs alongside the existing `DiagnosticsShapeTest` native inputs.

Test files:
- `app/src/test/java/com/envi/wispr/polish/S1NativeLogShapeTest.kt`: Drift Guard with two-way positive/allowed control fixtures checking `geniex_log_silencer.cpp` (empty `content_free_log`, `geniex_set_log`, `/dev/null` `dup2` on `STDOUT_FILENO` & `STDERR_FILENO`, `fflush` after `dup2`, fail-closed return), `app/src/main/cpp/CMakeLists.txt` (`-Wl,-z,max-page-size=16384`), and `S1GenieXRuntime.kt` (`installContentFreeLogger() == 0` after `GenieXSdk.getInstance()` and before `sdk.init`).
- `app/src/androidTest/java/com/envi/wispr/polish/S1NativeLogDeviceTest.kt`: Product Outcome instrumented test running on arm64 emulator and S26:
  1. Loads the real shipped `libnpu_jni.so` via `GenieXSdk.getInstance()`, asserts `/proc/self/fd/1` and `/proc/self/fd/2` were hijacked to `pipe:[...]`, calls `S1NativeLog.installContentFreeLogger()`, asserts return `0` and both descriptors resolve to `/dev/null` (plus idempotent second call).
  2. Redirects FDs 1 and 2 to `Os.pipe()` write ends, confirms pipe delivery, calls `S1NativeLog.installContentFreeLogger()`, asserts both descriptors resolve to `/dev/null` and both pipe read ends immediately return `0` (EOF).
- `app/src/androidTest/java/com/envi/wispr/polish/GenieXPrivacyHardwareDeviceTest.kt`: dedicated S26 real `:polish` verification class (`s1GenieXRestoresStdioAcrossModelSwitchAndLeaksNoCanary`) requiring an accepted S1-mini result served by `S1RuntimeKind.GENIEX` (`geniex-0.4.0-llama_cpp`) with a synthetic canary phrase + spoken `"thumbs up emoji"` (`👍`), asserting `/proc/<pid>/fd/1` and `/proc/<pid>/fd/2` resolve to `/dev/null` (failing if unreadable), switching to `LocalPolishModel.EG1_MICRO` (`S1RuntimeKind.MNN_CPU`) in the same `:polish` PID and re-asserting both descriptors resolve to `/dev/null`, verifying logcat capture via a sweep marker, and scanning all logcat tags for zero occurrences of the canary phrase or individual words.

---

## 11. Testing

1. **Classes:**
   - `S1NativeLogShapeTest`: **Drift Guard** (two-way control over `geniex_log_silencer.cpp`, `CMakeLists.txt`, and `S1GenieXRuntime.kt`).
   - `S1NativeLogDeviceTest`: **Product Outcome** (loads the real shipped `libnpu_jni.so` and `libenviouswispr-geniex-log.so` on arm64 emulator/device, reproducing the real `pipe:[...]` hijack and proving `/dev/null` restoration + pipe EOF).
   - `GenieXPrivacyHardwareDeviceTest.s1GenieXRestoresStdioAcrossModelSwitchAndLeaksNoCanary`: **Product Outcome** (dedicated S26 `:polish` class across GenieX S1-mini -> MNN EG-1 Micro model switch with descriptor checks, user-visible `👍` survival check, and full-logcat canary sweep).
2. **Reverts that turn them red:**
   - Removing `silence_native_stdio()` or either `dup2` call from `geniex_log_silencer.cpp` turns both `S1NativeLogShapeTest` and `S1NativeLogDeviceTest` red (`Os.readlink("/proc/self/fd/1")` stays `pipe:[...]`).
   - Removing `-Wl,-z,max-page-size=16384` from `CMakeLists.txt` or removing `installContentFreeLogger() == 0` from `S1GenieXRuntime.kt` turns `S1NativeLogShapeTest` red.
   - Running the unpatched build on S26 turns `GenieXPrivacyHardwareDeviceTest`'s `/proc/<pid>/fd/1` & `/proc/<pid>/fd/2` `/dev/null` assertion red (`pipe:[...]`).
3. **Deliberately NOT tested on emulator:** Live GenieX OpenCL S1-mini inference and the S1-mini -> EG-1 Micro `:polish` model switch require a physical Qualcomm device (Galaxy S26) with both models staged; the arm64 emulator tests the real `libnpu_jni.so` `JNI_OnLoad` hijack + `S1NativeLog.installContentFreeLogger()` restore directly via `S1NativeLogDeviceTest`, while S26 hardware verification covers live GenieX inference, model switch, spoken `👍`, and full-logcat canary sweep.

### 11.1 Hardware UAT spec

- **Subsystem:** limb (`:polish` GenieX native log silencer and GenieX -> MNN model switch)
- **Recipe:**
  1. **Arm64 emulator (`@uat-verifier`):** Run `S1NativeLogDeviceTest` (`adb shell am instrument -w -e class com.envi.wispr.polish.S1NativeLogDeviceTest com.envi.wispr.test/androidx.test.runner.AndroidJUnitRunner`).
  2. **Dedicated Galaxy S26 test device (debuggable control and candidate builds):** Run `GenieXPrivacyHardwareDeviceTest` (`adb shell am instrument -w -e class com.envi.wispr.polish.GenieXPrivacyHardwareDeviceTest com.envi.wispr.test/androidx.test.runner.AndroidJUnitRunner`), requiring an accepted S1-mini result and confirming that `geniex-0.4.0-llama_cpp` served it (using a distinctive synthetic canary phrase with spoken `"thumbs up emoji"`, e.g. `"please review the emerald falcon ledger tomorrow morning thumbs up emoji"`). Check that descriptors 1 and 2 in that `:polish` PID (`/proc/<pid>/fd/1` and `/proc/<pid>/fd/2`) resolve to `/dev/null`. Switch to EG-1 Micro, require an accepted result from MNN (`mnn-b6a3216-cpu`) in the same PID, and check both descriptors again. Use the unpatched build as the control for the descriptor check (where both descriptors resolve to `pipe:[...]`). Treat an unreadable descriptor as unverified. Scan all logcat tags (`adb logcat -d`) for the distinctive synthetic marker that survives cleanup and appears in the accepted result, and inspect the accepted S1-mini result to confirm `👍` survived without JNI corruption or CheckJNI abort. Use the Play build for the founder's normal acceptance pass.
- **Expected observation:**
  - Emulator `S1NativeLogDeviceTest`: real `libnpu_jni.so` `JNI_OnLoad` hijacks FDs 1 and 2 to `pipe:[...]`, `S1NativeLog.installContentFreeLogger()` returns `0`, restores both to `/dev/null`, and delivers immediate EOF to `Os.pipe()` readers.
  - S26: S1-mini served by `geniex-0.4.0-llama_cpp` preserves the canary marker and `👍`; `:polish` FDs 1 and 2 resolve to `/dev/null` (vs `pipe:[...]` on unpatched control); switching to EG-1 Micro in the same `:polish` PID serves via MNN and keeps both FDs on `/dev/null`; full logcat scan across all tags shows `0` hits for the canary marker.
- **Phone state to restore afterwards:** Restore the active local polish model choice in Settings if switched during the EG-1 check.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `S1NativeLogShapeTest.silencerRestoresBothStdioDescriptorsAndKeepsCallbackEmpty` | Drift Guard | `geniex_log_silencer.cpp` keeps empty `content_free_log`, `geniex_set_log`, `/dev/null` `dup2` on `STDOUT_FILENO` & `STDERR_FILENO`, and `fflush` after `dup2` (two-way fixture control) | Remove `dup2` or move `fflush` before `dup2` |
| `S1NativeLogShapeTest.cmakeKeeps16KbAlignmentAndRuntimeCallsSilencerBeforeInit` | Drift Guard | `CMakeLists.txt` keeps `-Wl,-z,max-page-size=16384`; `S1GenieXRuntime.kt` enforces `installContentFreeLogger() == 0` after `getInstance()` and before `sdk.init()` | Drop alignment flag or remove `check` |
| `S1NativeLogDeviceTest.realGenieXLoadHijacksStdioAndSilencerRestoresDevNull` | Product Outcome | Real `libnpu_jni.so` `JNI_OnLoad` redirects FDs 1 & 2 to `pipe:[...]`; `S1NativeLog.installContentFreeLogger()` returns `0` and restores both to `/dev/null` | Remove `silence_native_stdio()` |
| `S1NativeLogDeviceTest.silencerDeliversImmediatePipeEof` | Product Outcome | Replacing FDs 1 & 2 closes the sole pipe write ends so `redirect_output_to_logcat` threads receive EOF and exit | Omit closing/replacing FD 1 or FD 2 |
| `GenieXPrivacyHardwareDeviceTest.s1GenieXRestoresStdioAcrossModelSwitchAndLeaksNoCanary` | Product Outcome | On S26: GenieX S1-mini -> MNN EG-1 Micro in one `:polish` PID keeps FDs 1 & 2 on `/dev/null`, preserves `👍`, and leaks `0` canary words to logcat | Revert `geniex_log_silencer.cpp` |

---

## 12. Blast radius & rollback

- **Modules touched:** `:app` only (`app/src/main/cpp/geniex_log_silencer.cpp`, `app/src/main/java/com/envi/wispr/polish/S1NativeLog.kt`, `app/build.gradle.kts`, and unit/androidTest files).
- **Modules deliberately NOT touched:** `:llama-android`, `:mnn-android`, `:accelerator-benchmark`, `PolishService.kt`, `S1GenieXRuntime.kt`, `S1Runtime.kt`, `EmojiRestorer.kt`, `EgOneMnnRuntime.kt`, `app/proguard-rules.pro`, `AndroidManifest.xml`.
- **Rollback:** Clean `git revert <sha>`; no Room schema, DataStore, AIDL, or model-storage changes.

---

## 13. Ship criteria specific to THIS change

**Target:** Pass if `S1NativeLogDeviceTest` proves real `libnpu_jni.so` `pipe:[...]` FDs 1 and 2 are restored to `/dev/null` with immediate pipe EOF, `libenviouswispr-geniex-log.so` keeps 16 KB ELF alignment (`0x4000`), and unit/static gates report 0 failures/errors/skips | Verify: `scripts/measure-tests.sh && ./gradlew :app:compileDebugAndroidTestKotlin :app:compileReleaseUnitTestKotlin && python3 scripts/check-visibility.py && python3 scripts/check-cited-symbols.py`

- [ ] `S1NativeLog.installContentFreeLogger()` restores both `STDOUT_FILENO` and `STDERR_FILENO` to `/dev/null` (flushing C stdio after `dup2`) in `app/src/main/cpp/geniex_log_silencer.cpp`, keeping 16 KB ELF `LOAD` alignment.
- [ ] `S1NativeLogDeviceTest` passes on the arm64 emulator against the real shipped `libnpu_jni.so`.
- [ ] `GenieXPrivacyHardwareDeviceTest.s1GenieXRestoresStdioAcrossModelSwitchAndLeaksNoCanary` compiles cleanly and encodes the dedicated S26 GenieX -> EG-1 descriptor + canary + spoken `👍` acceptance gate for hardware UAT.
- [ ] Record a passing §11.1 descriptor check and canary sweep on a dedicated S26 using debuggable builds. If the device is unavailable or either descriptor is unreadable, record the hardware check as NOT VERIFIED. Use the Play build for the founder's normal acceptance pass.

## 13b. Known limits

- **Pinned GenieX `0.4.0` `LlmWrapper.generateStreamFlow`:** On pinned `0.4.0`, `Java_com_geniex_sdk_jni_Llm_generate` clears its JNI return register (`0x37564: mov x21, xzr`) on streaming calls so `Log.d("GenieXSdk", "llm result:" + result)` logs `null` rather than `fullText` (external). Its catch block still calls `Log.d("GenieXSdk", "llm generate failed code:" + e.getMessage())`; whether any exception path can carry user text is unverified on hardware and is covered by the S26 canary logcat check. Any future GenieX upgrade past `0.4.0` (which already breaks `S1RuntimeKindTest.theMasksAreRecordedAgainstTheGenieXVersionGradlePackages`) must re-verify both `LlmWrapper` bytecode and `libnpu_jni.so` streaming return behavior.
- **F-07 (Android ART `GetStringUTFChars`/`NewStringUTF`):** AOSP ART emits 4-byte UTF-8 for valid surrogate pairs in `GetStringUTFChars` and accepts 4-byte UTF-8 in CheckJNI `NewStringUTF`; reopened only if a real S26 run reproduces JNI corruption or a CheckJNI abort on valid supplementary input (recorded with exact input, Android build, and failing stage).
- **`JNI_OnLoad` startup banner:** Before `S1NativeLog.installContentFreeLogger()` executes, `libnpu_jni.so` `JNI_OnLoad` writes two fixed static banner strings (`=== GENIEX SDK: stdout/stderr redirection test ===`) and `GenieXSdk.init()` logs `Loading plugin: <nativeLibraryDir>/libgeniex_plugin_*.so`. None carry user content; `installContentFreeLogger()` seals FDs 1 and 2 before `sdk.init()` or any inference runs.
- **Emulator vs S26 scope:** The arm64 emulator verifies `libnpu_jni.so` loading, real `pipe:[...]` hijack reproduction, `/dev/null` restoration, and pipe EOF (`S1NativeLogDeviceTest`), but cannot run Qualcomm OpenCL GenieX S1-mini inference; live GenieX -> EG-1 `:polish` PID descriptor verification requires a dedicated S26 test device running debuggable control and candidate builds (recorded as NOT VERIFIED when unavailable), while the Play build serves the founder's normal acceptance pass (§11.1).

---

## 14. Open questions

None.

---

## 15. Related

- Audit report: `/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/12/20261226-123823-android-5h-swarm-sprint-ac86/audit/native-onboarding-audit.md` (F-01, F-07).
- Privacy enforcers: `CLAUDE.md`, `app/src/main/cpp/geniex_log_silencer.cpp`, `app/src/test/java/com/envi/wispr/debug/DiagnosticsShapeTest.kt` (`#194`).
- Standard UTF-8 JNI contract: `native/jni_utf8.hpp`, `llama-android/src/androidTest/java/com/envi/wispr/llama/S1NativeDeviceTest.kt` (`#532`).
