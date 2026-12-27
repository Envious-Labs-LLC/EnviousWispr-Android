> **Historical target architecture (August 2026), updated against `origin/main` (`1d96cc53`).** This document records the original migration target alongside live updates for processes, packages, entry points, storage, UI structure, and insertion policy. For operator architecture notes, see `.claude/knowledge/architecture.md` and [the synced parity contract](enviouswispr-android-parity-spec.md).

# EnviousWispr Android Architecture

## Decision

Build one offline-first Android product with one dictation heart and several native control surfaces. The floating lips bubble, Samsung side-button app shortcut, Quick Settings tile, persistent notification, and in-app button all send commands to the same session owner (`DictationSessionService` / `DictationSessionCoordinator`). EnviousWispr never replaces the user's keyboard. None of those surfaces owns recording, transcription, cleanup, polish, history, or insertion logic.

This design targets the outcomes in [the synced parity contract](enviouswispr-android-parity-spec.md), which tracks macOS parity goals. Implementation status lives in the codebase and [the maintenance guide](maintenance.md).

## Product boundaries

- Audio is local. It never leaves the phone.
- Offline transcription and deterministic cleanup work without an account or network.
- Text reaches a cloud polish provider only after the user selects it, enters a personal key, and sees the privacy boundary.
- Recording, transcription, safe text finalization, and insertion are the heart. Every optional feature fails open to the last successful text.
- App UI state survives rotation. User data and active recovery state survive process death.
- Heavy models are never loaded in the app UI process and are not left resident without a visible reason.
- Model files live in app-private storage. The prototype's broad external-storage permission is removed after migration.

## Runtime shape

```text
Lips Bubble / Side Button / Floating Recorder / Tile / Notification / App
                         |
                         v
              DictationSessionService
                         |
                         v
             DictationSessionCoordinator
       +-----------------+------------------+
       |                 |                  |
       v                 v                  v
CaptureSessionController  TakePolishController  AccessibilityInsertionRunner
(:audio + :vad)           (:asr -> :polish)     (PasteAccessibilityService)
       |                 |                     |
       +------> RecoveryAudioStore + Room <----+
                         |
                         v
                AutoPasteReadiness
```

### Process policy

| Process | Owns | Lifetime |
|---|---|---|
| Main app | Compose UI, repositories, Room (v13), Preferences DataStore, `DictationSessionService` / `DictationSessionCoordinator`, `PasteAccessibilityService` | While a visible surface, accessibility binding, or active session needs it |
| `:audio` | `AudioCaptureService`: microphone routing, Bluetooth warm hold, live gate, PCM spool | Bound while capturing or holding a Bluetooth route |
| `:vad` | `SilenceVadService`: Silero VAD on ONNX Runtime for end-of-take silence stop | Bound while silence stop is active |
| `:asr` | `AsrService`: Parakeet Ultra and optional Cohere Small on ONNX Runtime | Bound while warm or decoding, then unload by policy |
| `:polish` | `PolishService`: EG-1 Micro (MNN CPU), S1-mini (GenieX GPU/CPU or portable llama.cpp CPU), and cloud polish calls | Bound only while warm or polishing, then unload by policy |
| `:dictionary` | `DictionaryEngineService`: opt-in Self-Learning Dictionary candidate inference (`#574`, enabled when `dictionaryLearning` is true) | Bound only when learning checks run |
| `:dictionaryEdit` | `DictionaryEditService`: opt-in post-dictation edit watcher (`#574`, enabled when `dictionaryLearning` is true) | Bound only during post-dictation edit watch |

Both local and cloud polish calls run inside `:polish` (`PolishService`) under the policy snapshot passed per request. Provider keys stay behind `AndroidKeystoreSecretStore` and never enter logs, Room, DataStore, saved state, or intents.

## Dictation state machine

`DictationSessionCoordinator` drives the session state machine (`IDLE`, `STARTING`, `RECORDING`, `PROCESSING`, `CANCELLING`, `FINISHING`, `ERROR`) and publishes active surface phase (`DictationSurfaceState.Phase`: `IDLE`, `LISTENING`, `PROCESSING`). Commands are serialized on the coordinator owner and every take gets an immutable session context and monotonic take identity.

```text
IDLE
  -> STARTING
  -> RECORDING
  -> PROCESSING (ASR -> cleanup / vocabulary -> optional polish)
  -> FINISHING (History persistence + target insertion)
  -> IDLE

Active take -> CANCELLING -> IDLE
Any limb failure -> last successful text -> FINISHING
Fatal heart failure -> ERROR with protected recovery audio retained where eligible
```

Rules:

- Only one session can own the microphone.
- Start is idempotent. Stop and cancel resolve through a single terminal arbiter.
- Every long-running limb has a deadline and cancellation path.
- An editor snapshot is pinned once at admission and checked again before insertion.
- Protected recovery capture is admitted before capture failure can lose spoken words.
- Rescued words are saved ahead of delivery and reconciled with Room History.
- UI surfaces render coordinator and `DictationSurfaceState` updates; they never invent their own phase.

## Layers and package ownership

Gradle modules in `settings.gradle.kts`: `:app` (`com.envi.wispr`), `:llama-android` (portable `llama.cpp` JNI), `:mnn-android` (Alibaba MNN JNI for EG-1 Micro), and `:accelerator-benchmark` (experimental CPU/GPU/NPU benchmarks), plus the `native/dictionary-tokenizer/` Rust crate (`libwispr_dictionary_tokenizer.so`, `(external)`).

Top-level packages under `app/src/main/java/com/envi/wispr/`:

```text
com.envi.wispr
  about/         ReleaseNotes, Play review prompt, rating link
  asr/           AsrService, ParakeetEngine, CohereEngine, SpeechModelKeepAlive
  audio/         AudioCaptureService, TakeRoute, WarmHoldOwner, PCM spool
  casing/        12-language ContinuationCasing and capital context model
  cleanup/       DeterministicCleanup, PolishPipeline, TextSafety
  debug/         Content-free local logs, DeveloperLogProvider, ZIP export
  device/        DeviceTier capability classification and RAM tiers
  dictionary/    DictionaryEngineService, DictionaryEditService (#574)
  feedback/      Voluntary Sentry feedback UI, diagnostics preview, worker
  history/       EnviousWisprDatabase (Room v13), TranscriptRepository, recovery
  insertion/     Clipboard policy, smart seam and spacing planning
  models/        ModelManifest, ModelDeliveryWorker, storage, notifications
  paste/         PasteAccessibilityService, AccessibilityBubbleHost, insertion runner, overlay
  polish/        PolishService, EG-1 Micro (MNN), S1-mini (GenieX / llama.cpp)
  privacy/       PrivacyDisclosures copy and URL constants
  process/       EngineDeadline shared across :asr and :polish
  processing/    Automatic/Custom compute route candidates and evidence
  providers/     Cloud adapters, HttpProviderTransport, AndroidKeystoreSecretStore
  recovery/      RecoveryAudioStore encrypted spool and claims
  settings/      AppPreferences (Preferences DataStore), SpeechModelUnload, MemorySaver
  shortcuts/     DictationTileService, DictationNotificationController, BubbleRequests
  snippets/      SnippetStore, spoken shortcut matching, import/export
  telemetry/     PostHog and Sentry sanitizers, schema, TakeJournal
  text/          Shared text normalization and boundary helpers
  ui/            AppShell, AppNavigation, DictationSessionService, DictationSessionCoordinator, ViewModels, screens
  vad/           SilenceVadService (Silero VAD on ONNX Runtime)
  vocabulary/    CustomTermDao, StructuredTermRestorer, Contacts import, DictionaryViewModel
```

All top-level declarations under `com.envi.wispr` stay `internal` or `private` except the Android-instantiated manifest components and WorkManager workers explicitly listed in `scripts/visibility-allowlist.txt` (enforced by `scripts/check-visibility.py`).

## Sources of truth

| Data | Source of truth |
|---|---|
| Settings and onboarding progress | Preferences DataStore (`settings/AppPreferences.kt`) |
| Transcript history and take journal | Room v13 (`history/EnviousWisprDatabase.kt`: `transcripts`, `custom_terms`, `take_journal`, `deleted_takes`, `learned_dictionary_pairs`) |
| Custom terms and learned dictionary pairs | Room (`vocabulary/CustomTermDao.kt`, `vocabulary/LearnedDictionaryPair.kt`) |
| Spoken snippets | `snippets/SnippetStore.kt` |
| Provider secrets | `AndroidKeystoreSecretStore` (`providers/AndroidKeystoreSecretStore.kt`) |
| Model catalog | `models/ModelManifest.kt` (compiled manifest with pinned revisions, byte counts, SHA-256) |
| Model installation state | Verified app-private files plus stored metadata |
| Active dictation and rescued words | `DictationSessionCoordinator` state, `RescuedWords`, and `RecoveryAudioStore` (`no_backup/protected-recovery.v1`) |
| Editor context | Ephemeral Accessibility node identity and bounded selection context, never persisted as content |

No dictated content, surrounding text, API key, or contact data enters diagnostics or telemetry.

## Text pipeline

Every stage returns both text and an outcome. A stage may enrich text but may not erase the last valid result.

1. ASR (`AsrService`) produces raw text and observed language.
2. Spoken Snippets (`SnippetExpansion`) and structured vocabulary correction (`StructuredTermRestorer`) run before polish, and vocabulary correction restores custom spellings again after polish.
3. `DeterministicCleanup` applies enabled filler removal, inverse text normalization, spoken punctuation, and emoji rules inside `PolishPipeline`.
4. Optional polish (`PolishService`: local EG-1 Micro / S1-mini or cloud provider) runs under the session's policy snapshot and custom vocabulary hints.
5. `TextSafety` output validation rejects blank, truncated, duplicated, structurally unsafe, or meaning-shifted results and falls back to the deterministic result.
6. Smart insertion plans capitalization, continuation casing (`ContinuationCasing`), prefix/suffix spacing, trailing space, seam de-duplication, and replacement range.
7. Accessibility returns to the tracked editor and picks exactly one insertion route before it writes. On API 33+ with an eligible field it commits the text through the accessibility input connection, which needs no clipboard and shows no "Copied" toast. Otherwise it requests `ACTION_PASTE`. If neither route is eligible, copy-only is the final safe fallback with a clear Paste action. It writes once and judges success from the editor's own text, never from the caret. It never uses `ACTION_SET_TEXT` (external).

The selected target editor is represented by a non-content identity token. There is no sensitive-field insertion refusal by product decision (PR #540, 2026-11-17); password fields only hide the idle floating bubble by default (#523).

## Model delivery

Model downloads use unique WorkManager work keyed by model ID. Each download writes to a partial file, supports pause/resume through HTTP ranges where the host permits it, validates byte count and SHA-256, then atomically admits the model. Failed files are quarantined and never loaded.

The model manifest defines:

- stable model and engine IDs
- display name, creator, license and notice
- source URL and pinned revision
- exact file list, byte counts and checksums
- language and streaming capabilities
- recommended memory and storage headroom
- unload compatibility and process owner

The UI reports Downloading, Paused, Verifying, Ready, Update available, Repair needed, Failed, and Removing. A model is Ready only after on-device verification.

## Native control surfaces

### Floating lips bubble, Samsung side button, and overlay

- The primary user path is the floating lips bubble accessibility overlay beside the focused text field (primary since #135). Secondary paths are the Samsung side-button double-press (mapped to `VoiceInputActivity` via `ACTION_ASSIST`), the Quick Settings tile (`DictationTileService`), the active notification, and the in-app button.
- `VoiceInputActivity` launches a transparent trampoline over the current app while Gboard or the user's chosen keyboard remains unchanged.
- `RecordingAccessibilityOverlay` renders the compact hold pill or full tap pill (cancel/stop, live audio level rail, elapsed timer, and status/advisory notices; no hands-free lock gesture and no live partial transcript yet).
- `PasteAccessibilityService` remembers only the last focused editable node identity (and bounded direct child traversal for tier-2 editors such as Samsung Notes). It ignores EnviousWispr's own windows and never stores surrounding text in diagnostics.
- After capture finishes, bounded event-assisted retries in `AccessibilityInsertionRunner` wait for the original package, window, field, and cursor to return before inserting.
- There is no sensitive-field insertion refusal (PR #540); password fields hide the idle bubble by default (#523). A stale, missing or unsupported target keeps the transcript on the clipboard and shows a clear Paste action.
- Quick Settings and notification controls call the same `DictationSessionService` / `DictationSessionCoordinator` owner.

### Quick Settings and notification

- Both call the same start/stop/cancel commands as the floating bubble and side button.
- The microphone foreground notification exists only while a dictation session is active.
- The notification exposes Stop and Cancel during capture.
- Quick Settings (`DictationTileService`) reflects `DictationSurfaceState` readiness and recording state.

## App UI

The main app is a single edge-to-edge `ComponentActivity` holding a `ModalNavigationDrawer` around a `Scaffold` with a top app bar and a bottom navigation bar. Shipped 2026-08-31 for issue #47.

The four tabs in the bottom bar are:

1. History
2. Dictionary
3. Transcription
4. AI Polish

There is no Home destination. A hamburger in the top left opens a drawer holding every settings page, each of which opens full screen with a back control and the system back gesture. A microphone button in the top bar starts a dictation from inside the app; the floating lips bubble remains the primary entry point.

The drawer holds APP (What's New, Appearance), RECORD (Microphone, Sounds), OUTPUT (Snippets, Clipboard), and SYSTEM (Permissions, Privacy, Storage, Open Source Licenses, plus hidden Developer when unlocked), with Memory and processing reachable from the Transcription tab. Live Preview, Controls, and standalone Diagnostics/Updates pages remain unbuilt.

### Material 3 Expressive rules

- Use Material 3 through the pinned Compose BOM in `app/build.gradle.kts` (Material 3 Adaptive is not currently used).
- Dynamic color defaults OFF so the Envious purple palette ships by default, with an opt-in "Use Galaxy colours" toggle on Appearance.
- Draw edge-to-edge and consume status, navigation, cutout, gesture, and IME insets at the component that needs them.
- Use Material Symbols as local vector assets, not the retired all-icons library.
- Use expressive shapes, container transforms, emphasized motion, honest progress, and action-oriented system haptics.
- Respect the system haptic setting, animator duration scale, font scale, contrast, TalkBack, and switch access.
- Keep touch targets at least 48 dp and never communicate state through color alone.
- Validate portrait, landscape, split screen, keyboard-visible, large text, and dark/dynamic themes on the physical S26 Ultra.

## Battery and memory policy

- No periodic timer, amplitude poll, accessibility traversal, binder, wake lock, or resident model at idle.
- Audio levels are pushed from the capture process during an active session, not polled by each surface.
- Bluetooth warm hold (`WarmHoldOwner`) keeps the earbud link open for an opt-in 30 seconds after a take; speech model idle retention (`SpeechModelUnload` / `SpeechModelKeepAlive`) offers Never, Immediately, 2, 5, 10, 15, and 60 minutes, while `:polish` unloads with its process.
- Only one heavy inference process stays resident by default (`MemorySaver` releases `:asr` before loading local `:polish` below 6,800 MiB total RAM unless the user overrides it).
- WorkManager downloads require storage headroom and use user-visible progress. Optional constraints are deliberate, not silently surprising.
- Protected recovery audio has bounded retention and is deleted after success unless Developer audio retention is explicitly enabled.

## Migration slices

> **Historical rollout sequence (August 2026).** Slices 1 through 7 below describe the original incremental migration sequence; live parity tracking and current priorities live in [the parity contract](enviouswispr-android-parity-spec.md) and [the maintenance guide](maintenance.md).

Each slice must leave the current spoken POC usable.

1. Foundation: dependency baseline, theme, single app activity, adaptive shell, ViewModels, repositories, DataStore, Room, readiness model.
2. Native entry: Samsung side-button app shortcut, coordinator, overlay migration, accessibility target tracking, guarded insertion, tile and notification.
3. Audio: foreground service, routing, pre-roll, warm policy, VAD, interruptions and cues.
4. ASR: adapter registry, second engine, language system, streaming, model lifecycle.
5. Text: deterministic cleanup, structured Dictionary terms, contacts, import/export and Quick Add.
6. Polish: local model lifecycle, cloud/self-hosted providers, secrets, prompts and safety.
7. Product: live preview, history, recovery, diagnostics, privacy, onboarding, What's New and updates.
8. Critic: every parity ID, every target class, orientations/themes/accessibility, idle/repeat/long battery and memory.

## Proof gates

- Unit tests: state transitions, cleanup, vocabulary, safety, insertion seams, model manifests and settings migrations.
- Database tests: Room schema, migrations, FTS, concurrent vocabulary writes and recovery transactions.
- Integration tests: coordinator plus fake service adapters, deadlines, cancellation, process death and fallback.
- Compose tests: navigation, state restoration, large text, TalkBack semantics and adaptive window sizes.
- Physical phone: real side-button launch, microphone, shipped models, accessibility insertion, clipboard fallback, and plain/rich/browser/terminal/chat/unsupported targets while Gboard remains the default keyboard.
- Performance: idle baseline, ten short dictations, two-minute dictation, engine swap, model unload and overnight idle.
- Visual critic: portrait, landscape, split screen, light, dark, dynamic color, keyboard visible and supported font/display sizes.

Track parity against the 103 rows in [the parity contract](enviouswispr-android-parity-spec.md), noting rows explicitly marked decided against (`PAR-016`, `PAR-050`, `PAR-055`, `PAR-088`) and maintenance-mode priorities in [the maintenance guide](maintenance.md).

## Official implementation references

- [Android app architecture](https://developer.android.com/topic/architecture)
- [Material 3 in Compose](https://developer.android.com/develop/ui/compose/designsystems/material3)
- [Adaptive navigation](https://developer.android.com/develop/adaptive-apps/guides/build-adaptive-navigation)
- [Edge-to-edge in Compose](https://developer.android.com/develop/ui/compose/system/setup-e2e)
- [Accessibility services](https://developer.android.com/guide/topics/ui/accessibility/service)
- [Android haptics](https://developer.android.com/develop/ui/views/haptics)
- [DataStore](https://developer.android.com/topic/libraries/architecture/datastore)
- [Room](https://developer.android.com/training/data-storage/room)
