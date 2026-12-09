# Issue #620 — Release Onboarding Demo Icons and Welcome Video Buffers When Hidden — 2026-12-09

GitHub issue: `#620`. Tier: SMALL (onboarding UI and `OnboardingViewModel` bitmap/media lifecycle hygiene). Status: DRAFT.

## Preface — Lane + Hardware UAT declaration

**Lane:** Code
`mixed_pr: true` — `Code` (`ui/OnboardingViewModel.kt`, `ui/OnboardingScreen.kt`, `ui/OnboardingWelcomeStory.kt`, unit tests): `tests`, `codex-review`, `hardware-uat`; `Docs/dev-tooling` (`docs/feature-requests/issue-620-2026-12-09-onboarding-bitmap-hygiene.md`): `cited-symbols`.

**PAR rows closed:** `none`. Memory hygiene for Google Play February 15, 2027 Bitmap Memory Usage Optimization compliance; no user-facing feature change.

**Hardware UAT:** Y (limb — onboarding UI, not heart path). Using an isolated `-PonboardingPreview=true` (`onboardingPreview` (external)) debug install on `emulator-5556`, user walks `WELCOME` (backgrounds via Home / `ON_STOP` and returns via `ON_START` (external)), advances to `PERMISSIONS`/`DEMO`, backgrounds again, advances to `PRACTICE`, and finishes onboarding (`onComplete`). Success is welcome playback resuming cleanly on `ON_START`, demo icon wall rendering cleanly on `DEMO`, and `dumpsys meminfo` showing decoded onboarding bitmaps/media buffers released while backgrounded (`ON_STOP`) and after leaving `DEMO` or completing onboarding.

## Preface — User Rubric

1. **Who is this user in this moment?** Meera Patel, a time-pressed parent setting up EnviousWispr for the first time on her 6 GB phone, switching out to Android Settings to grant Accessibility permission and then returning to finish onboarding. Thirty seconds ago she tapped "Get Started!" or "See how it works"; thirty seconds from now she wants onboarding smooth and her phone responsive after setup finishes.
2. **Why would they want this?** "Once I finish setup or switch apps, the setup pictures shouldn't sit in memory slowing my phone down."
3. **How would they invoke it?** Never directly; it triggers automatically on onboarding stage transitions, `ON_STOP`/`ON_START` lifecycle events, and leaving onboarding (`onComplete`/`onDismiss`).
4. **What app are they in?** `SettingsActivity` (`OnboardingScreen` / `OnboardingWelcomeStory` / `OnboardingDemo`), switching briefly to Android System Settings and back during `PERMISSIONS`, then moving into `History` / other apps (`Messages`, `WhatsApp`).
5. **What is their natural input?** Tapping "Get Started!", granting Microphone/Accessibility, watching the welcome story and app-icon demo, pressing Home or switching apps mid-setup, and tapping "Finish setup" or "Set up later".
6. **What does success feel like?** Welcome cards and app-icon demo look identical when visible, resume cleanly after switching apps, and release their bitmaps and video buffers immediately when hidden or finished.
7. **What does wrong-not-broken look like?** Returning from Android Settings during `WELCOME` leaves a blank/black video box or frozen poster, or an in-flight `loadDemoIcons()` IO job finishes after `DEMO` and quietly repopulates 120 `ImageBitmap`s in `SettingsActivity`'s retained `ViewModelStore`.
8. **What would a power user hack around this to get?** Force-closing `SettingsActivity` after onboarding to reclaim cached UI bitmaps.
9. **What level of control would they want?** None; memory release on hide/exit is automatic hygiene with no user toggle.

### Cross-persona check

Frank Chen and Meera Patel benefit from reduced bitmap/surface memory on 4–6 GB phones while backgrounded; Priya Ramachandran and Aaron Wu care that returning from `ON_STOP` to `WELCOME` or `DEMO` re-prepares smoothly without stale black frames; Dr. Elena Vasquez, Diana Foster, and Marcus Weber see no change to privacy, permissions, or dictation behavior. No persona conflicts.

---

## 0. TL;DR

The Google Play February 15, 2027 memory audit identified two onboarding bitmap/media retainers (`memory-and-bitmap-audit.md:59-60,68-73`): (1) `OnboardingViewModel` is scoped to `SettingsActivity`'s `ViewModelStore` (`OnboardingScreen.kt:58`) and holds up to `DEMO_ICON_LIMIT = 120` launcher `ImageBitmap`s (~17.7 MB at 3x / ~31.5 MB at 4x) indefinitely after leaving `DEMO`, across `ON_STOP`, and after onboarding finishes; (2) `OnboardingWelcomeStory` (`OnboardingWelcomeStory.kt:57-161`) decodes full `1280×720` ARGB_8888 poster PNGs (~3.69 MB each) without downsampling or `RGB_565` and only pauses `MediaPlayer` on `ON_STOP` without releasing `TextureView`/`Surface`/`MediaPlayer` or clearing `bitmap`. This SMALL plan moves demo icons and welcome posters into clearable owners (`ClearableIconWall` (proposed) and `ClearablePosterHolder` (proposed), drawn via `Canvas` rather than retained in Compose snapshot state or `Image` `BitmapPainter` (external)), adds `OnboardingViewModel.clearDemoIcons()` (proposed) with IO job cancellation + synchronous `onStopOrDispose` clearing, switches welcome posters to container-bounded `inSampleSize` + `RGB_565` cleared synchronously (`posterHolder.clear()`) on `ON_STOP`, reads latest `paused`/`reduced` via `rememberUpdatedState` (external) while tearing down `WelcomeVideoHost` `current` and `outgoing` clips synchronously on `ON_STOP` and re-preparing on `ON_START`, and gates ship readiness on JVM + device lifecycle tests (`OnboardingBitmapHygieneTest` (proposed) and `OnboardingBitmapHygieneDeviceTest` (proposed)).

---

## 1. Problem

1. **Retained launcher icons (`OnboardingViewModel.kt:86-88,162-175`, `OnboardingScreen.kt:58,98`):**
   - `OnboardingScreen` obtains `OnboardingViewModel` via `viewModel()`, binding its lifetime to `SettingsActivity` rather than `OnboardingScreen`'s composition (`AppShell.kt:70-85`).
   - `OnboardingScreen.kt:98` launches `model.loadDemoIcons()` when `stage` enters `PERMISSIONS` or `DEMO`, decoding up to `120` launcher icons (`DEMO_ICON_PX = 64` dp -> `192×192` px at 3x = ~17.7 MB) into `icons` (`MutableStateFlow<List<ImageBitmap>>`).
   - `iconsLoading` (removed) is set `true` and never reset, the `viewModelScope.launch(Dispatchers.IO)` job is not tracked or cancelled, and `icons` is never cleared when advancing to `PRACTICE`, navigating back to `WELCOME`/`DOWNLOADS`, backgrounding (`ON_STOP`), or leaving onboarding (`onComplete`/`onDismiss`).
2. **Oversized posters and retained video buffers (`OnboardingWelcomeStory.kt:57-64,67,85-161`):**
   - `produceState<Bitmap?>(null, index)` decodes `assets/onboarding/{on_device,offline,polished,free}.png` (`1280×720` 8-bit RGB PNGs) via `BitmapFactory.decodeStream` in full `ARGB_8888` (external) (~3.69 MB each) regardless of container pixel width and retains the `Bitmap` while backgrounded.
   - `LifecycleEventObserver` (`OnboardingWelcomeStory.kt:61`) sets `foregrounded = false` on `ON_STOP`, which only calls `current?.player?.pause()` (`OnboardingWelcomeStory.kt:98`), keeping `TextureView`, `Surface`, `MediaPlayer`, and `outgoing` clips allocated until `onDispose` (`OnboardingWelcomeStory.kt:63`).

---

## 2. Goals & non-goals

### 2.1 Goals

- **G1.** Add `OnboardingViewModel.clearDemoIcons()` (proposed) cancelling any in-flight icon-loading coroutine (preventing late IO completion from repopulating `icons`), resetting loading state so re-entry reloads cleanly, and clearing `icons` to `emptyList()`, plus calling it in `onCleared()`.
- **G2.** Release demo icons in `OnboardingScreen` whenever `stage` leaves `{PERMISSIONS, DEMO}`, on `ON_STOP`, and when `OnboardingScreen` leaves composition (`onComplete`/`onDismiss`), without redundantly clearing and re-decoding on `PERMISSIONS -> DEMO`.
- **G3.** Decode `OnboardingWelcomeStory` poster PNGs with `Bitmap.Config.RGB_565` (external) and container-bounded power-of-two `inSampleSize` (external) only while `foregrounded == true` and container bounds are known, clearing `Bitmap?` to `null` when `foregrounded == false`.
- **G4.** Release `WelcomeVideoHost` `MediaPlayer`, `Surface`, and `TextureView` clips (both `current` and `outgoing`) on `ON_STOP` while preserving the active scene `index`, and re-prepare on `ON_START` (`foregrounded == true`).
- **G5.** Add unit tests proving IO cancellation/non-repopulation, icon cleanup, `inSampleSize` + `RGB_565` decoding, and `WelcomeVideoHost` release/re-prepare semantics.

### 2.2 Non-goals

- Changing `OnboardingViewModel`'s `ViewModelStore` owner (`SettingsActivity`) or breaking saved `practiceComplete` / `holdComplete` / `draft` state (`SavedStateHandle`).
- Modifying `OnboardingDemo` rendering logic, `EngineWarmUp`, or `enterPractice` / `leavePractice` (addressed separately for Phase 3 `#621`).
- Changing `OnboardingWelcomeStory` composable signature (`OnboardingWelcomeStory(surface, foreground, muted, accent)`), which `WhatsNewBadgeAndReduceMotionDeviceTest.kt:134` calls directly.

---

## 2.5 Grounding brief — MANDATORY before §3

### 1. Trace producer → owner → consumer, end to end

1. **Demo icons path:**
   - Producer: `OnboardingViewModel.loadDemoIcons()` (`OnboardingViewModel.kt:162-175`) queries `PackageManager.queryIntentActivities` on `Dispatchers.IO`, rasterizes drawables with `toBitmap(size, size).asImageBitmap()`, and assigns `icons.value = loaded`.
   - Owner: `OnboardingViewModel` (`OnboardingViewModel.kt:61`), retained in `SettingsActivity`'s `ViewModelStore` via `viewModel()` (`OnboardingScreen.kt:58`).
   - Consumer: `OnboardingScreen` collects `model.demoIcons.collectAsStateWithLifecycle()` (`OnboardingScreen.kt:99`) and passes `demoIcons` to `OnboardingDemo` (`OnboardingScreen.kt:117`) when `stage == OnboardingStage.DEMO`.
   - Exit paths: `AppShell.kt:70-85` removes `OnboardingScreen` from composition when `state.shouldShowOnboarding` turns `false` (`onComplete`/`onDismiss`), while `SettingsActivity` remains alive and continues holding `OnboardingViewModel` in its `ViewModelStore` until `SettingsActivity.finish()`.
2. **Welcome story path:**
   - Poster producer: `OnboardingWelcomeStory` (`OnboardingWelcomeStory.kt:57-59`) runs `produceState<Bitmap?>(null, index)` on `Dispatchers.IO` decoding `context.assets.open("onboarding/${welcomeScenes[index].poster}")`.
   - Video owner: `WelcomeVideoHost` (`OnboardingWelcomeStory.kt:85-162`) extends `FrameLayout`, creates `Clip(TextureView, MediaPlayer?, Surface?, prepared)`, and holds `current` and `outgoing` clips.
   - Lifecycle observer: `DisposableEffect(owner)` (`OnboardingWelcomeStory.kt:60-64`) updates `foregrounded = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)` and only calls `host?.release()` on `onDispose`. `AndroidView.update` (`OnboardingWelcomeStory.kt:69`) calls `it.setPlaying(foregrounded && !paused)`.

### 2. Find the existing authority before proposing one

- `OnboardingScreen.kt:85-89` already establishes the pattern for gating an `OnboardingViewModel` resource on both stage membership and `ON_START`/`ON_STOP`/dispose via `LifecycleStartEffect`:
  ```kotlin
  val warming = stage == OnboardingStage.PERMISSIONS || stage == OnboardingStage.DEMO || stage == OnboardingStage.PRACTICE
  LifecycleStartEffect(warming) {
      if (warming) model.warmEngines()
      onStopOrDispose { if (warming) model.coolEngines() }
  }
  ```
- No existing poster downsampling helper or `WelcomeVideoHost` suspend/resume helper exists (`grep -rn "inSampleSize\|RGB_565" app/src/` — `new authority proposed`: `clearDemoIcons` (proposed) on `OnboardingViewModel`, `decodeWelcomePoster` (proposed) / `calculatePosterInSampleSize` (proposed) and `WelcomeVideoHost.setForegrounded` (proposed)).

### 3. Read prior attempts and live direction

- `plan-2026-09-12-android-onboarding.md` established the 4-stage onboarding flow and `OnboardingWelcomeStory` / `OnboardingDemo` extraction.
- `memory-and-bitmap-audit.md:59-60,68-73` (`2026-12-09`) verified all source lines and asset dimensions (`1280×720` 8-bit RGB PNGs, `248–759 KB` on disk) and documented the exact remediation direction captured in Issue `#620`.

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

- **IO race on `clearDemoIcons()` (proposed):** `loadDemoIcons()` runs `queryIntentActivities` + `toBitmap()` on `Dispatchers.IO`. Calling `clearDemoIcons()` on main while `loadDemoIcons()` is mid-loop will fail to keep `icons` empty if the coroutine ignores cancellation and assigns `icons.value = loaded` at the end! The coroutine MUST check `isActive` / `ensureActive()` during decoding AND commit `icons.value = loaded` only if this job is still the active `iconsJob` (e.g., on `Dispatchers.Main.immediate` or under job-identity check `if (iconsJob === currentJob && isActive)`), clearing `iconsLoading` safely.
- **`PERMISSIONS -> DEMO` transition:** Keying `LifecycleStartEffect` on `stage` itself would fire `onStopOrDispose { clearDemoIcons() }` right when advancing `PERMISSIONS -> DEMO`, discarding pre-loaded icons and forcing a re-decode. Keying `LifecycleStartEffect(needsDemoIcons)` where `needsDemoIcons = stage == OnboardingStage.PERMISSIONS || stage == OnboardingStage.DEMO` keeps icons intact across `PERMISSIONS -> DEMO` while releasing them on `ON_STOP`, `DEMO -> PRACTICE`, `PERMISSIONS -> WELCOME`, and `OnboardingScreen` dispose.
- **`WelcomeVideoHost` `released` vs `suspended` state:** `WelcomeVideoHost.release()` (`OnboardingWelcomeStory.kt:161`) sets `released = true`, permanently disabling `select()` (`if (released) return` at `:104`). Using `release()` on `ON_STOP` would break `ON_START` recovery! Separate `suspendForBackground()` (proposed) (clears `current`/`outgoing` clips via `releaseClip`, keeps `released = false` and `index`) from terminal `release()` (`released = true` on `onDispose`).
- **Manual pause vs background stop:** When `foregrounded == true` and `paused == true` (user tapped Pause or `reduced == true`), `MediaPlayer` should pause in place keeping the current rendered frame (`setPlaying(false)`), NOT destroy clips. Only `!foregrounded` (`ON_STOP`) triggers `releaseClips()` (proposed). When returning from `ON_STOP` with `paused == true`, `select(index)` prepares the clip and `setOnPreparedListener` seeks to `1` ms (`OnboardingWelcomeStory.kt:127`) without starting playback, while `MEDIA_INFO_VIDEO_RENDERING_START` (`:130`) reveals the first frame (or the downsampled `RGB_565` poster shows underneath).
- **Frame-independent `ON_STOP` teardown with zero Compose snapshot or `BitmapPainter` retention:** During `Activity.onStop()` (`ON_STOP`), AndroidX pauses the window's Compose frame clock, so **neither** `collectAsStateWithLifecycle(minActiveState = Lifecycle.State.CREATED)` (which holds `List<ImageBitmap>` in Compose snapshot state and only clears on recomposition) **nor** Compose `Image(bitmap = ...)` (whose remembered `BitmapPainter` (external) caches the last rendered `ImageBitmap` inside the `Image` node slot even after `posterBitmap = null`!) releases rendered bitmaps immediately on `ON_STOP`! Therefore:
  1. **Demo icons (`ClearableIconWall` (proposed) — no `collectAsStateWithLifecycle`):** `OnboardingViewModel` exposes `internal val iconWall: ClearableIconWall` (proposed) (`AtomicReference<List<ImageBitmap>>(emptyList())` (external) plus a plain `Int` invalidation tick (`wallVersion` (proposed), zero bitmap payload in Compose state!)). `OnboardingDemo` draws from `iconWall.snapshot()` inside its `Canvas` (reading `wallVersion` only as a draw-invalidation key), so Compose snapshot slots hold **zero** `ImageBitmap` references. Inside `LifecycleStartEffect.onStopOrDispose`, `OnboardingScreen` calls `model.clearDemoIcons()` synchronously, dropping the sole strong reference to all 120 icons immediately on the main thread.
  2. **Welcome poster (`ClearablePosterHolder` (proposed) — `Canvas`, NOT `Image`!):** Replace `Image(bitmap = bitmap.asImageBitmap(), ...)` (`OnboardingWelcomeStory.kt:65-69`) with a `Canvas` reading `posterHolder.snapshot()` (`ClearablePosterHolder` (proposed), backed by `AtomicReference<Bitmap?>` + a plain `Int` draw tick `posterVersion` (proposed)), so Compose never wraps the `Bitmap` in a remembered `BitmapPainter`. On `ON_STOP`, `LifecycleEventObserver` synchronously cancels `posterJob` (proposed), calls `posterHolder.clear()` (`AtomicReference.set(null)`), and invokes `host?.updatePlayback(foregrounded = false, paused = latestPaused)` directly on the main thread. Any in-flight `decodeWelcomePoster` result must switch to `Dispatchers.Main.immediate` and verify `foregrounded && isActive && posterJob === currentJob` before calling `posterHolder.set(...)` (rejecting stale decode results cleanly).
- **`DisposableEffect(owner)` capturing stale `paused` (`OnboardingWelcomeStory.kt:48-63`):** Wrap `paused` (`val paused = manualPause ?: reduced`, letting explicit user Play override reduced motion!) in `val latestPaused by rememberUpdatedState(paused)` (`latestPaused` (proposed), `rememberUpdatedState` (external)) outside `DisposableEffect(owner)`, and pass **only** `latestPaused` (never `latestPaused || reduced`) to `host?.updatePlayback(foregrounded = ..., paused = latestPaused)` in both `ON_STOP` and `ON_START` while keeping `reduced` separate for animation! This matches `AndroidView` `update` and preserves explicit Play under `reduced == true` across stop/start.
- **Idempotent `current` + `outgoing` teardown, stale callback guards, & `select()` stopped guard (`WelcomeVideoHost`):** `OnboardingWelcomeStory.kt:124-143` registers `setOnPreparedListener`, `setOnInfoListener`, `setOnCompletionListener`, and `setOnErrorListener`, plus `onSurfaceTextureAvailable` / `onSurfaceTextureDestroyed` (`onSurfaceTextureDestroyed` (external)) (`:116`). Adding `var retired: Boolean = false` (`retired` (proposed)) on `Clip`, marking `clip.retired = true` first inside an idempotent `releaseClip` (`if (clip == null || clip.retired) return`), calling `releaseClip` on BOTH `current` and `outgoing` inside `releaseClips()` and `onSurfaceTextureDestroyed` (for either `current` or `outgoing`), guarding every listener with `!released && !clip.retired && current === clip && clip.player === expectedPlayer` (`expectedPlayer` (proposed)), and guarding `select()` with `if (released || !activeForeground) return` (`activeForeground` (proposed)) prevents stale callbacks, `outgoing` leaks, or allocations while stopped.

### 5. Prove the high-risk premises

- **Premise 1 (All 4 welcome poster PNGs are opaque 8-bit RGB without alpha):** Verified in `memory-and-bitmap-audit.md:63` (`assets/onboarding/{free,offline,on_device,polished}.png`: `1280 × 720`, 8-bit RGB PNG), so `Bitmap.Config.RGB_565` incurs zero alpha loss while halving memory (`4 B/px -> 2 B/px`).
- **Premise 2 (`LifecycleStartEffect` fires `onStopOrDispose` on both `ON_STOP` and composable disposal):** Standard `androidx.lifecycle.compose.LifecycleStartEffect` contract (`OnboardingScreen.kt:86-89` already uses this exact mechanism for `coolEngines()`).
- **Premise 3 (`WhatsNewBadgeAndReduceMotionDeviceTest.kt:134` calls `OnboardingWelcomeStory(surface, foreground, muted, accent)`):** Verified verbatim at `WhatsNewBadgeAndReduceMotionDeviceTest.kt:134-139`; keeping default/internal state inside `OnboardingWelcomeStory` keeps all existing callers compiling unchanged.

---

## 3. Design

1. **`OnboardingViewModel.kt`:**
   - Replace `private var iconsLoading = false` with `private var iconsJob: Job? = null` (`iconsJob` (proposed)) (or pair `iconsJob` with `isActive` check; inject optional `iconLoader: suspend () -> List<ImageBitmap>` or dispatcher/icon source constructor or internal helper so unit tests can drive slow/cancellable IO directly on the JVM!).
   - Wait: `OnboardingViewModel(application: Application, private val saved: SavedStateHandle)` is instantiated by Compose `viewModel()` (`OnboardingScreen.kt:58`) using AndroidX `SavedStateViewModelFactory` (external). Keep the primary `(Application, SavedStateHandle)` signature intact, and extract pure/injectable icon-loading controller logic (e.g., an internal `DemoIconLoader` (proposed) or secondary/default-arg helper, or `internal class` collaborator initialized with default `PackageManager` loader and testable directly with fake slow loaders in JVM unit tests!).
   - In `loadDemoIcons()`:
     - If `icons.value.isNotEmpty() || iconsJob?.isActive == true` return.
     - Launch `val job = viewModelScope.launch { ... }` on `Dispatchers.IO`: check `ensureActive()` per icon during decode; switch to `Dispatchers.Main.immediate` (or check `isActive` + `iconsJob === currentCoroutineContext()[Job]`) before setting `icons.value = loaded`.
   - Add `fun clearDemoIcons()` (proposed):
     - Cancels `iconsJob`, sets `iconsJob = null`, sets `icons.value = emptyList()`.
   - Call `clearDemoIcons()` inside `onCleared()`.
2. **`OnboardingScreen.kt` & `OnboardingDemo.kt`:**
   - Remove `collectAsStateWithLifecycle()` for `demoIcons` (`OnboardingScreen.kt:99`)! Expose `internal val iconWall: ClearableIconWall` (proposed) (`AtomicReference<List<ImageBitmap>>(emptyList())` + `wallVersion: StateFlow<Int>` (`wallVersion` (proposed))) directly on `OnboardingViewModel` (`clearDemoIcons()` cancels `iconsJob`, clears `iconWall.clear()`, bumps `wallVersion`, and empties `demoIcons`).
   - Replace `LaunchedEffect(stage)` (`OnboardingScreen.kt:98`) with:
     ```kotlin
     val needsDemoIcons = stage == OnboardingStage.PERMISSIONS || stage == OnboardingStage.DEMO
     val wallVersion by model.wallVersion.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.CREATED)
     LifecycleStartEffect(needsDemoIcons) {
         if (needsDemoIcons) model.loadDemoIcons()
         else model.clearDemoIcons()
         onStopOrDispose { model.clearDemoIcons() }
     }
     ```
     Pass `iconWall` (proposed) (plus `wallVersion` only as a scalar `Int` redraw trigger!) into `OnboardingDemo`, whose `Canvas` reads `iconWall.snapshot()` at draw time (keeping a thin adapter overload for preview/tests). Neither `OnboardingScreen` nor Compose slots retain any `List<ImageBitmap>` reference across `ON_STOP`.
3. **`OnboardingWelcomeStory.kt`:**
   - Measure the 16:9 poster `Box` pixel dimensions via `Modifier.onSizeChanged { containerSize = it }` (`containerSize` (proposed), `IntSize`).
   - Extract `internal fun calculatePosterInSampleSize(srcWidth: Int, srcHeight: Int, reqWidth: Int, reqHeight: Int): Int` (proposed) returning the largest power of two `>= 1` such that `(srcHeight / sample) >= reqHeight` and `(srcWidth / sample) >= reqWidth` (or standard `halfHeight / inSampleSize >= reqHeight && halfWidth / inSampleSize >= reqWidth`), with `1` when bounds are invalid.
   - Extract `internal fun decodeWelcomePoster(openStream: () -> java.io.InputStream, reqWidth: Int, reqHeight: Int): Bitmap?` (proposed) performing pass 1 (`inJustDecodeBounds = true`), computing `inSampleSize`, and pass 2 (`inSampleSize = sampleSize`, `inPreferredConfig = Bitmap.Config.RGB_565`) — closing both streams cleanly.
   - Hold the decoded poster inside `posterHolder = remember { ClearablePosterHolder() }` (`ClearablePosterHolder` (proposed): `AtomicReference<Bitmap?>(null)` + scalar `Int` `posterVersion` (`posterVersion` (proposed)) tick) and render it via `Canvas` (`drawImage(bitmap.asImageBitmap(), ...)`) instead of Compose `Image(...)` (preventing `BitmapPainter` node retention). Track `latestPaused by rememberUpdatedState(paused)` (where `paused = manualPause ?: reduced`) outside `DisposableEffect(owner)`:
     - On `ON_STOP`, `LifecycleEventObserver` synchronously sets `foregrounded = false`, cancels `posterJob` (proposed), calls `posterHolder.clear()` (`AtomicReference.set(null)`), and invokes `host?.updatePlayback(foregrounded = false, paused = latestPaused)` immediately on the main thread.
     - On `ON_START`, `LifecycleEventObserver` synchronously sets `foregrounded = true` and invokes `host?.updatePlayback(foregrounded = true, paused = latestPaused)` (exact same effective `paused` value as `AndroidView` `update`, keeping `reduced` strictly for animation so explicit Play overrides `reduced`).
     - `LaunchedEffect(index, foregrounded, containerSize)` cancels any prior decode when keys change, clears `posterHolder.clear()` when `!foregrounded || containerSize.width <= 0 || containerSize.height <= 0`, otherwise decodes on `Dispatchers.IO`, hops to `Dispatchers.Main.immediate`, and rejects stale decode results unless `foregrounded && isActive && posterJob === currentJob` before writing `posterHolder` (proposed).
   - Update `WelcomeVideoHost` (`OnboardingWelcomeStory.kt:85-162`):
     - Track `activeForeground: Boolean` (proposed) and guard `select()` with `if (released || !activeForeground) return`.
     - Add `var retired: Boolean = false` on `Clip`, make `releaseClip(clip)` idempotent (`if (clip == null || clip.retired) return`; set `clip.retired = true` first, then stop/release `MediaPlayer`, release `Surface`, and null player/surface refs), and release BOTH `current` and `outgoing` in `releaseClips()`.
     - Guard `onSurfaceTextureAvailable` (`!released && !clip.retired && activeForeground && (current === clip || outgoing === clip)`), `onSurfaceTextureDestroyed` (if `!clip.retired`, clear matching `current`/`outgoing` ref and call `releaseClip(clip)`, always returning `true`), and `setOnPreparedListener` / `setOnInfoListener` / `setOnCompletionListener` / `setOnErrorListener` (`if (released || clip.retired || current !== clip || clip.player !== expectedPlayer) return`).
     - Replace `setPlaying(value: Boolean)` with idempotent `updatePlayback(foregrounded: Boolean, paused: Boolean)` (proposed):
       - Set `activeForeground = foregrounded`.
       - When `!foregrounded`: set `playing = false`, call `releaseClips()` (leaves `released = false`, preserves `index`).
       - When `foregrounded`: set `playing = !paused`. If `failed`, return. If `!playing`: if `current == null || ended` call `select(index)` (preparing the paused frame at `seekTo(1)`), else `current?.player?.pause()`. If `playing`: if `current == null || ended`, call `select(if (ended) (index + 1) % welcomeScenes.size else index)` else if `current?.prepared == true` `start()`. (Calling `updatePlayback` with identical already-active state from `AndroidView` `update` is a safe no-op.)
     - In `release()`, set `activeForeground = false`, `released = true`, and call `releaseClips()`.

## 3b. MANDATORY for placement-affecting plans — ownership justification

- *Icon retention ownership stays on `OnboardingViewModel` with lifecycle triggers in `OnboardingScreen`, and poster/video buffer ownership stays inside `OnboardingWelcomeStory`/`WelcomeVideoHost`, because `OnboardingScreen` already owns `LifecycleStartEffect` for `OnboardingViewModel` (`OnboardingScreen.kt:86-89`) and `OnboardingWelcomeStory` already owns `produceState` and `WelcomeVideoHost`; the alternative was splitting `OnboardingViewModel` across stage-scoped `ViewModelStoreOwner` (external) s, which would fragment `SavedStateHandle` practice progress across stages for zero added benefit.*

---

## 4. MANDATORY — contract deltas

1. **`OnboardingViewModel`:** Adds `clearDemoIcons()` (proposed); cancels active `loadDemoIcons()` work and resets `demoIcons` to `emptyList()`. Calling `loadDemoIcons()` again after `clearDemoIcons()` loads icons cleanly (no stuck `iconsLoading = true`).
2. **`OnboardingScreen`:** Holds demo icons only while started (`ON_START`..`ON_STOP`) AND `stage in {PERMISSIONS, DEMO}`; releases on `ON_STOP`, stage exit, or screen disposal.
3. **`OnboardingWelcomeStory` / `WelcomeVideoHost`:** Poster bitmaps are `RGB_565` downsampled to container size and `null` whenever `!foregrounded`; `WelcomeVideoHost` tears down `MediaPlayer`/`Surface`/`TextureView` clips on `!foregrounded` (`ON_STOP`) and re-prepares on `ON_START`, preserving `WhatsNewBadgeAndReduceMotionDeviceTest` compatibility.

---

## 5. MANDATORY — end-to-end state and lifecycle audit

- **Every `OnboardingStage` (5 enumerated: `WELCOME`, `DOWNLOADS`, `PERMISSIONS`, `DEMO`, `PRACTICE`):**
  - `WELCOME`: `OnboardingWelcomeStory` visible; demo icons empty.
  - `DOWNLOADS`: welcome story disposed (`release()`), demo icons empty.
  - `PERMISSIONS`: demo icons load on `ON_START`; cleared on `ON_STOP` (e.g., jumping to Android Settings for Accessibility) and reloaded on `ON_START`.
  - `DEMO`: inherits warm demo icons from `PERMISSIONS` without re-decoding; cleared on `ON_STOP` or transition to `PRACTICE` / `WELCOME`.
  - `PRACTICE`: demo icons empty.
- **Every `OnboardingScreen` exit path (3 enumerated):**
  - `onComplete` -> `AppShell` switches out of `OnboardingScreen` -> `onStopOrDispose` clears demo icons.
  - `onDismiss` ("Set up later") -> `AppShell` switches out of `OnboardingScreen` -> `onStopOrDispose` clears demo icons.
  - `SettingsActivity` destroyed -> `OnboardingViewModel.onCleared()` calls `clearDemoIcons()`.
- **Every `OnboardingWelcomeStory` clip slot (2 enumerated):** `current` and `outgoing` — both released by `releaseClips()` on `ON_STOP` and `release()` on dispose.
- **In-flight async races (2 enumerated):**
  - `loadDemoIcons()` IO finishes after `clearDemoIcons()`: job cancellation + job-identity check prevents late `icons.value = loaded`.
  - `LaunchedEffect` poster decode finishes after `foregrounded` flips `false`: `posterJob` cancels and `Dispatchers.Main.immediate` checks `foregrounded && isActive && posterJob === currentJob` before writing `posterHolder` (`ClearablePosterHolder` (proposed)).
- **Paused + backgrounded transition:** `foregrounded == true, paused == true` -> pauses `MediaPlayer` in place; `ON_STOP` -> releases clips; `ON_START` while still `paused == true` -> re-prepares clip at frame `1` (`seekTo(1)`) without auto-playing (`manualPauseSurvivesReduceMotionToggleInWelcomeStory` stays green).

---

## 6. MANDATORY — downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| `OnboardingViewModel.clearDemoIcons()` (proposed) | `OnboardingScreen`, `OnboardingDemo` | `icons` stays populated (`~17.7 MB`) forever | Empty outside `PERMISSIONS`/`DEMO`, on `ON_STOP`, and after onboarding exit | Yes (`OnboardingScreen.kt`, `OnboardingViewModel.kt`) | New `OnboardingBitmapHygieneTest` (proposed) |
| `OnboardingWelcomeStory` `RGB_565` + `inSampleSize` + `!foregrounded` clear | `OnboardingWelcomeStory` poster `Canvas` + `ClearablePosterHolder` (proposed) | Full `1280×720` `ARGB_8888` in `Image` `BitmapPainter` retained in background | Container-sized `RGB_565` while started; `posterHolder.clear()` (`null`) on `ON_STOP` without painter/slot retention | Yes (`OnboardingWelcomeStory.kt`) | `OnboardingBitmapHygieneTest` + `OnboardingBitmapHygieneDeviceTest` (proposed) |
| `WelcomeVideoHost` clip teardown on `ON_STOP`, re-prepare on `ON_START` | `OnboardingWelcomeStory` `AndroidView`, `WhatsNewBadgeAndReduceMotionDeviceTest` | `MediaPlayer`/`Surface`/`TextureView` kept in background | Clips released on `ON_STOP`, re-prepared on `ON_START`; Pause/Play preserved | Yes (`OnboardingWelcomeStory.kt`) | Unit test + `WhatsNewBadgeAndReduceMotionDeviceTest` + emulator preview UAT |

---

## 7. MANDATORY — failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| `BitmapFactory.decodeStream` returns `null` or throws | `decodeWelcomePoster` (proposed) | `OnboardingWelcomeStory` | Solid `surface` background behind video (existing fallback) | None | Next scene / `ON_START` |
| `MediaPlayer` error on `ON_START` re-prepare | `WelcomeVideoHost.select` | `OnboardingWelcomeStory` | `failed = true`; static downsampled `RGB_565` poster remains visible | None | Scene dot tap resets `failed = false` |
| `clearDemoIcons()` called while `loadDemoIcons()` is mid-decode | `OnboardingScreen` `ON_STOP` or `DEMO -> PRACTICE` | `OnboardingViewModel` | `demoIcons` stays empty; re-entering `DEMO` triggers fresh load | None | Automatic on `ON_START` in `PERMISSIONS`/`DEMO` |

---

## 8. MANDATORY — caller-visible signals audit

- `OnboardingViewModel.demoIcons`: empty list when cleared/outside `PERMISSIONS`..`DEMO`..`ON_START`; populated list only while started in `PERMISSIONS`/`DEMO`.
- `OnboardingWelcomeStory` `bitmap`: `null` when `!foregrounded` or `containerSize` unmeasured; non-null `RGB_565` `Bitmap` only while `foregrounded && containerSize.width > 0`.

---

## 9. MANDATORY — fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Video clip fails or not yet rendered on `ON_START` | Downsampled `RGB_565` poster `Bitmap` | `assets/onboarding/*.png` | Bundled static asset for current `index` | `bitmap != null` while `foregrounded` | Blank `surface` box | `OnboardingWelcomeStory` |
| `loadDemoIcons()` cancelled or returns empty | `emptyList()` | `OnboardingViewModel.demoIcons` | `OnboardingDemo` already handles empty `icons` (draws placeholder wall tiles) | `icons.value` reflects latest active job only | Empty icon wall | `OnboardingDemo` |

---

## 10. File-by-file changes

- **`app/src/main/java/com/envi/wispr/ui/OnboardingViewModel.kt`**:
  - Replace `iconsLoading: Boolean` with `iconsJob: Job?` + extract internal testable icon-load helper (`DemoIconLoader` (proposed) or constructor/internal helper) so `loadDemoIcons()` supports cooperative cancellation, resets cleanly on completion/cancellation, and prevents late IO commits from repopulating `icons` after `clearDemoIcons()` (proposed).
  - Add `fun clearDemoIcons()` (proposed) and call it in `onCleared()`.
- **`app/src/main/java/com/envi/wispr/ui/OnboardingScreen.kt`** & **`OnboardingDemo.kt`**:
  - Remove `collectAsStateWithLifecycle()` for `demoIcons`; replace `LaunchedEffect(stage)` at `:98` with `LifecycleStartEffect(needsDemoIcons)` calling `model.loadDemoIcons()` / `model.clearDemoIcons()` synchronously on `onStopOrDispose`, and draw `OnboardingDemo` from `ClearableIconWall` (proposed) (`model.iconWall.snapshot()`) keyed only by scalar `wallVersion: Int` so Compose slots hold zero `ImageBitmap` references across `ON_STOP`.
- **`app/src/main/java/com/envi/wispr/ui/OnboardingWelcomeStory.kt`**:
  - Add `Modifier.onSizeChanged` on the 16:9 poster `Box`; replace `Image(...)` with `Canvas` reading `ClearablePosterHolder` (proposed) (`posterHolder.snapshot()`); read `latestPaused` via `rememberUpdatedState` (external) inside `LifecycleEventObserver` (using the same effective `paused = manualPause ?: reduced` rule on `ON_START`, keeping `reduced` strictly for animation); synchronously cancel `posterJob`, call `posterHolder.clear()`, and invoke `host?.updatePlayback(foregrounded = false, paused = latestPaused)` directly inside `ON_STOP` rather than waiting on Compose recomposition; decode with `calculatePosterInSampleSize` (proposed) + `Bitmap.Config.RGB_565` (external) and reject stale IO results on `Dispatchers.Main.immediate`.
  - Update `WelcomeVideoHost` with `activeForeground` guard on `select()`, idempotent `releaseClip` clearing both `current` and `outgoing` on `ON_STOP` and `onSurfaceTextureDestroyed`, player-identity + `retired` checks on all callbacks, and `ON_START` re-prepare preserving in-place pause when `foregrounded && paused`.
- **`app/src/test/java/com/envi/wispr/ui/OnboardingBitmapHygieneTest.kt` (proposed)** & **`app/src/androidTest/java/com/envi/wispr/ui/OnboardingBitmapHygieneDeviceTest.kt` (proposed)**:
  - JVM unit tests covering `DemoIconLoader` (proposed) / `clearDemoIcons()` cancellation + non-repopulation + reload, `ClearableIconWall` & `ClearablePosterHolder` synchronous clear + main-thread stale-decode rejection, `calculatePosterInSampleSize` (proposed) math, `OnboardingScreen` `LifecycleStartEffect` + non-bitmap Compose state wiring, and `WelcomeVideoHost` stopped `select()` guard / idempotent `current`+`outgoing` background release / `onSurfaceTextureDestroyed` / foreground re-prepare / stale-clip + player-identity callback invalidation.
  - Required device ship-gate test (`androidTest`) backgrounding a populated `OnboardingScreen` `DEMO` (`ON_STOP` while keeping `Activity` alive) and asserting **while stopped (before returning to `STARTED`)** via `WeakReference` (`WeakReference` (external)) + GC check + `iconWall.snapshot()`/`posterHolder.snapshot()` that Compose/Java slots and `OnboardingViewModel` hold zero pre-stop icon `ImageBitmap`s or poster `Bitmap`s (separately from the native `dumpsys meminfo` graphics check in §11.1/§13!); also verifying both **manual Pause** (`Pause -> Home -> Return`, never calling `start()` before next Compose update) AND **explicit Play under `reduced == true`** (`Play -> Home -> Return`, resuming playback), `ON_STOP` mid-`prepareAsync`, and clean `ON_START` reload.

---

## 11. Testing

1. **Class of every new test:** `OnboardingBitmapHygieneTest` (proposed) combines **Product Outcome** behavior tests for the icon loader/cancellation and `inSampleSize`/clip lifecycle state machine ("when this fails, 18 MB of icons stay pinned or posters/videos fail to release or reload") and a **Drift Guard** for `OnboardingScreen`'s `LifecycleStartEffect(needsDemoIcons)` wiring.
2. **What revert would turn it red?** Removing job-identity/cancellation protection in `loadDemoIcons`/`clearDemoIcons`, reverting `calculatePosterInSampleSize` to always return `1`, removing `RGB_565`, removing `releaseClips()` on `!foregrounded`, or reverting `OnboardingScreen.kt:98` back to `LaunchedEffect(stage)` turns the corresponding test red.
3. **What is deliberately NOT tested, and why?** Actual `MediaPlayer` hardware codec allocation inside `WelcomeVideoHost.onSurfaceTextureAvailable` cannot be instantiated on the JVM (`isReturnDefaultValues = true`); covered by emulator `-PonboardingPreview=true` UAT and `WhatsNewBadgeAndReduceMotionDeviceTest`.

### 11.1 Hardware UAT spec

- **Subsystem:** limb (onboarding UI).
- **Recipe:** Install `-PonboardingPreview=true` debug APK (`com.envi.wispr.onboardingpreview` (`onboardingpreview` (external))) on `emulator-5556`, walk `WELCOME` -> background (`ON_STOP`) -> foreground (`ON_START`) -> `PERMISSIONS` -> `DEMO` -> background -> foreground -> `PRACTICE` -> `Finish setup`, inspecting `dumpsys meminfo com.envi.wispr.onboardingpreview` (`Graphics`, `Bitmap`, `Native Heap`) at each step.
- **Expected observation:** Video and demo icons render normally when visible. **Separately from the Java `WeakReference` check**, inspect `dumpsys meminfo com.envi.wispr.onboardingpreview` (`Graphics`, `Bitmap`, `Native Heap`) **while stopped (`ON_STOP`) BEFORE returning to `ON_START`**; native graphics/bitmap allocations must drop back to baseline (if display-list recording still pins native graphics memory after Java wrappers become collectible, invalidate/call `RenderNode.discardDisplayList` (`RenderNode` (external), `discardDisplayList` (external)) at the owning view/renderer until stopped `dumpsys meminfo` clears). `ON_START` smoothly restores playback/icons.
- **Phone state to restore afterwards:** Uninstall `com.envi.wispr.onboardingpreview` (`com.envi.wispr` untouched).

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `OnboardingBitmapHygieneTest` (proposed) — icon cancellation & reload | Product Outcome | `clearDemoIcons()` empties `icons`, cancels active IO so late completion does not repopulate, and subsequent `loadDemoIcons()` reloads | Remove `iconsJob` cancellation or active-job guard |
| `OnboardingBitmapHygieneTest` (proposed) — poster `inSampleSize` & `RGB_565` | Product Outcome | `calculatePosterInSampleSize` scales `1280×720` down for phone containers and selects `RGB_565` | Return `inSampleSize = 1` or drop `RGB_565` |
| `OnboardingBitmapHygieneTest` (proposed) — `OnboardingScreen` + `WelcomeVideoHost` wiring | Drift Guard + Product Outcome | `OnboardingScreen` clears icons and drops Compose/Canvas ownership on `ON_STOP`/stage exit; `WelcomeVideoHost` invalidates retired clips and separates background release from terminal `release()` | Revert `LifecycleStartEffect(needsDemoIcons)`, keep `List<ImageBitmap>`/`Bitmap` in Compose state or `Image`, drop `retired` clip guard, or set `released = true` on `ON_STOP` |
| `OnboardingBitmapHygieneDeviceTest` (proposed) | Product Outcome (Device) | While `ON_STOP` (before `ON_START`, `Activity` alive), `WeakReference` + owner assertions prove neither `OnboardingViewModel` nor Compose/Canvas/painter retains Java references to demo icons or poster `Bitmap`; both manual Pause AND explicit Play under `reduced == true` preserve pause/play state across stop/start before next Compose update; `prepareAsync`/reduced-motion recovery works | Retain `List<ImageBitmap>` in Compose state, render poster via `Image` `BitmapPainter`, override explicit Play with `reduced` on resume, or capture stale `paused` in `DisposableEffect` |
| `OnboardingWiringTest`, `OnboardingDemoScriptTest` | Drift Guard (existing) | Existing onboarding navigation & demo script invariants remain intact | Break `BackHandler` or `DEMO` transitions |

---

## 12. Blast radius & rollback

- **Modules touched:** `app/src/main/java/com/envi/wispr/ui/` (`OnboardingViewModel.kt`, `OnboardingScreen.kt`, `OnboardingDemo.kt`, `OnboardingWelcomeStory.kt`), `app/src/test/java/com/envi/wispr/ui/OnboardingBitmapHygieneTest.kt` (proposed), and `app/src/androidTest/java/com/envi/wispr/ui/OnboardingBitmapHygieneDeviceTest.kt` (proposed).
- **Modules NOT touched:** `:audio`, `:asr`, `:vad`, `:polish`, `:dictionary`, `DictationSessionCoordinator`, `AppPreferences`, Room schema, `llama-android`, `mnn-android`.
- **Exact revert steps:** `git revert` the single PR commit; zero persistent storage or preference keys are altered.

---

## 13. Ship criteria specific to THIS change

- [ ] Unit tests (`OnboardingBitmapHygieneTest`, `OnboardingWiringTest`, `OnboardingDemoScriptTest`, full `scripts/measure-tests.sh`) AND device lifecycle ship-gate test (`OnboardingBitmapHygieneDeviceTest` — proving stopped-window release while `ON_STOP` **before** returning to `ON_START` with `Activity` alive, plus `WhatsNewBadgeAndReduceMotionDeviceTest`) pass with zero failures/skips.
- [ ] Isolated `-PonboardingPreview=true` UAT on `emulator-5556` proves **separately while stopped (`ON_STOP`, before `ON_START`)** that `dumpsys meminfo` native `Graphics`/`Bitmap`/`Native Heap` drop to baseline (confirming no HWUI display-list retention beyond Java `WeakReference` release), and confirms smooth `WELCOME` background/foreground recovery, `DEMO` icon wall rendering, and release on `PRACTICE` transition and setup completion.

---

## 14. Open questions

None.

---

## 15. Related

- Issue `#620`, `memory-and-bitmap-audit.md`, `verified-compliance-synthesis.md`
- `docs/feature-requests/plan-2026-09-12-android-onboarding.md`
- `app/src/androidTest/java/com/envi/wispr/ui/WhatsNewBadgeAndReduceMotionDeviceTest.kt`
