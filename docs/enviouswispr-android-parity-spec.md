# EnviousWispr Android Parity Contract

## Reference

- macOS source: EnviousWispr `main` at `544dae8be7ff07e7c1d7a5c2656d353711aaeed2`
- Android source: this repository, verified against `origin/main` (`1d96cc53`); V1 is live worldwide on Google Play (current release: [maintenance guide](maintenance.md))
- Product rule: parity means the same user outcome. A macOS-only mechanism must become the closest native Android mechanism, not a literal imitation.
- Runtime rule: recording, transcription, text finalization, and insertion are the heart. Optional features must fail open to the last successful text.
- Privacy rule: audio stays on the phone. Text reaches a cloud provider only when the user selects that provider and supplies their own key. Envious Labs receives metadata only.

Current baseline on `origin/main` (`1d96cc53`): two offline speech engines (Parakeet Ultra and optional Cohere Small), two on-device polish models (EG-1 Micro and S1-mini), optional own-key cloud polish, a structured local Dictionary with opt-in learning, Snippets, History with encrypted crash recovery, and Accessibility insertion with clipboard fallback. Each requirement below records the current Android behavior where implemented, partial, or mapped differently, or the remaining parity target where not yet built (streaming and live preview in PAR-033 and PAR-068 through PAR-070; pinned language selection and suggestions in PAR-035 and PAR-037), unless explicitly marked decided against.

## 1. Setup and app shell

| ID | Required user outcome | Android expression |
|---|---|---|
| PAR-001 | Guided first-run setup with saved progress | Full-screen Compose onboarding with resumable steps |
| PAR-002 | Explain and request microphone access | Android runtime permission step with live status |
| PAR-003 | Explain and enable system-wide text insertion | Accessibility guide with a Settings deep link, floating picture-in-picture walkthrough, and live status; setup practice copy notes the bubble appears just above the user's keyboard, with no separate keyboard-unchanged confirmation |
| PAR-004 | Download, verify, pause, resume, retry, and remove required models | Manifest-pinned WorkManager downloads with checksum verification |
| PAR-005 | Complete a real practice dictation before setup finishes | Editable practice field driven by the real mic, ASR, polish, and insertion path |
| PAR-006 | Open into a useful home with visible readiness and record action | Opens on the History tab of a four-tab Material 3 phone shell (History, Dictionary, Transcription, AI Polish) with a top-bar Start dictation button; readiness checks live on the Permissions page (uses a bottom navigation bar, not an adaptive layout) |
| PAR-007 | See release changes and whether they are unread | In-app What's New screen and unread badge |
| PAR-008 | See version, open-source license, and third-party notices | About and licenses screen |
| PAR-009 | Check for updates using the platform's supported delivery path | What's New links to the Google Play listing (Play Store app first, browser fallback) where Play shows Update, shows a non-Play installer notice when the phone reports another install source, and notes if Google Play cannot be opened; the app uses no Play SDK and reads no update status itself |

## 2. Native Android dictation controls

| ID | Required user outcome | Android expression |
|---|---|---|
| PAR-010 | Start dictation from any app | Floating lips bubble accessibility overlay appears beside the focused text field in any app and starts dictation on tap or hold (primary since #135); alternates are Samsung side-button double-press (ASSIST to the floating recorder), Quick Settings tile, notification, and the in-app button |
| PAR-011 | Start dictation without switching keyboards | Transparent floating recorder with Gboard or the user's chosen keyboard left unchanged |
| PAR-012 | Start dictation from a hardware or system shortcut | Floating lips bubble is primary; secondary shortcuts are Samsung side-button double-press via "Open app" (ASSIST to the floating recorder) and a fixed, non-configurable Quick Settings tile that starts or stops dictation |
| PAR-013 | Choose push-to-talk or toggle behavior | No push-to-talk vs toggle setting; on the lips bubble, tapping starts a hands-free take and pressing and holding is push-to-talk (releasing finishes), while the side button, Quick Settings tile, and notification toggle |
| PAR-014 | Lock a push-to-talk session hands-free | No lock gesture or lock haptic; hands-free recording starts by tapping the bubble instead of holding, and slide-after-hold gestures are deliberately not supported |
| PAR-015 | Cancel immediately without transcribing | Cancel action on the tap recorder pill, active notification, and floating recorder, plus lost touch cancels a held take; the Quick Settings tile can only start or stop |
| PAR-016 | Optionally recover an accidental cancel | Decided against 2026-12-23 (#30), revisit if users ask |
| PAR-017 | Add the currently selected word to vocabulary | Selection-aware Quick Add action with editable confirmation |
| PAR-018 | Know the current phase | Starting, recording, and one combined processing phase across the overlay pill, Quick Settings tile, and notification, followed by outcome and advisory notices (time limit, copy-only fallback, polish failure); no separate transcribing vs polishing phase on active surfaces |
| PAR-019 | Receive accessible non-color-only feedback | TalkBack labels, state announcements, large targets, and reduced-motion support |
| PAR-020 | Receive tactile confirmation without noise | Haptics for start/stop, cancel, insertion result, and failure; session transition and cancel cues follow the app's Recording vibration switch by design while result and failure cues honour the system touch-feedback setting, with no lock cue |

## 3. Audio capture and recording behavior

| ID | Required user outcome | Android expression |
|---|---|---|
| PAR-021 | Choose Auto or a specific input microphone | Audio-device picker using Android communication-device APIs where supported |
| PAR-022 | Record reliably from built-in, wired, USB, Bluetooth, and headset inputs | Route resolution with clear fallback and route-change handling |
| PAR-023 | Reduce first-word clipping | No pre-roll audio buffer; `LiveGate` opens a take only once the audio route delivers sound (the lips spin while Bluetooth opens), and optional 30-second Bluetooth warm hold keeps the earbud link open between back-to-back takes |
| PAR-024 | Choose microphone readiness duration | Single on/off "Keep earbuds ready after dictating" toggle (default on, Bluetooth only) with a fixed 30-second window and a music call-quality note; no Off/10/30/60/Always duration picker |
| PAR-025 | Automatically stop after silence | Neural VAD switch with adjustable pause duration |
| PAR-026 | Survive microphone removal or interruption | Salvage captured audio and mark the History item as interrupted |
| PAR-027 | Hear optional exact-once start and stop cues | Master switch, selectable sound pairs, safe preview, and audio-focus handling |
| PAR-028 | Understand Bluetooth cold-start behavior | Permanent "When using Bluetooth" guide on the Microphone page plus in-take notices when earbuds send no sound; no dismissible education card |
| PAR-029 | Record up to the product's graceful long-dictation cap | Foreground microphone service, elapsed time, and explicit limit notice |

## 4. Offline transcription and language

| ID | Required user outcome | Android expression |
|---|---|---|
| PAR-030 | Choose between a fastest engine and a broad-language engine | Two offline ASR adapters behind one session coordinator |
| PAR-031 | See honest speed, language, size, and hardware tradeoffs | Selectable speech engine list showing language counts, download/storage sizes, and a "Compare languages" sheet; measured speed and hardware tradeoffs are not shown on the cards |
| PAR-032 | Download, verify, repair, pause, resume, and remove each ASR model | Shared model-delivery layer with per-model state |
| PAR-033 | Transcribe while the user is still speaking | Optional streaming ASR for every capable engine |
| PAR-034 | Auto-detect language | Auto-detect only, with no stored language mode or observed-language UI; each speech engine detects language itself, and on-device ML Kit detection (`MlKitLanguageDetector`) feeds deterministic cleanup, EG-1 Micro's 17-language prompt, 12-language continuation casing, Snippets word-spacing, and Self-Learning Dictionary edit watch |
| PAR-035 | Lock dictation to one supported language | Searchable language picker, recents, native names, and an Auto escape route |
| PAR-036 | Keep a language choice when switching engines and disclose incompatibility | No stored language selection to preserve across engines; the Speech engine list shows each engine's language coverage ("Compare languages") and states how many languages removing an engine loses |
| PAR-037 | Reset dismissed language suggestions | Reset action for suggestion state |
| PAR-038 | Unload an idle model on the user's schedule | Never, immediately, 2, 5, 10, 15, and 60 minute policies |
| PAR-039 | Avoid simultaneous heavy-model residency | Independent `:audio`, `:vad`, `:asr`, and `:polish` processes; the Memory saver switch (`MemorySaver`, #639) enforces unload-before-swap (speech unloads before local polish loads) by default below 6,800 MiB total RAM (or when unreadable), and defaults off at 6,800 MiB and above (or when Unload speech model is Never) so both stay loaded for speed |
| PAR-040 | Continue with raw transcription when an optional engine feature fails | Last-successful-text fallback on every limb failure |

## 5. Deterministic text cleanup

| ID | Required user outcome | Android expression |
|---|---|---|
| PAR-041 | Remove filler words when enabled | Deterministic filler-removal step with unchanged-text fallback |
| PAR-042 | Format spoken numbers, ordinals, money, dates, times, phone numbers, emails, and URLs | Deterministic inverse text normalization before AI polish covering numbers, ordinals, money, dates, times, phone numbers, emails, URLs, addresses, and spoken symbols; English-first today (#675), with non-English cleanup rules not yet built |
| PAR-043 | Convert explicit spoken emoji commands | Toggleable phrase-to-emoji formatter and post-polish restoration |
| PAR-044 | Convert explicit spoken punctuation commands | Separate opt-in punctuation command toggle |
| PAR-045 | Preserve dictated meaning and never silently drop text | Output validation and fallback to the last successful stage |
| PAR-046 | Protect against hallucinated or structurally unsafe polish output | Safety classifier, retry policy, and raw-text fallback |

## 6. Dictionary and vocabulary

| ID | Required user outcome | Android expression |
|---|---|---|
| PAR-047 | Enable or disable custom-word correction | Decided against 2026-08-31 (catalog decision android-dictionary-no-vocabulary-toggle): no master switch exists, and saved Dictionary terms always apply |
| PAR-048 | Add, edit, delete, search, and bulk-delete terms | Structured local vocabulary database and Compose editor |
| PAR-049 | Store exact spelling, aliases, category, priority, force-replace, and case sensitivity | Full custom-term schema, not a string-only list |
| PAR-050 | Suggest useful spoken aliases | Decided against 2026-12-22 (#31), revisit if users ask |
| PAR-051 | Show usage frequency | Per-term usage count is stored and incremented in Room, but is not yet rendered in the Dictionary term list |
| PAR-052 | Import names from Contacts with preview and confirmation | Opt-in Android Contacts permission with an add-only preview of single-word names and confirmation (#551); re-running import re-scans and skips existing terms, with no remove-imported action or launch sync |
| PAR-053 | Import vocabulary from files, pasted text, and supported rival exports | One Import picker (Contacts, Paste Words, Open a file) detecting EnviousWispr v1/v2, macOS JSON backups, and plain text with limits, collision preview, and atomic Room commit; rival-app export formats are not supported |
| PAR-054 | Export user-authored terms for backup and migration | Saves a round-trip verified enviouswispr-vocabulary-v2 file through Android's system Save dialog (`CreateDocument`), without using a share sheet or overwriting the clipboard |
| PAR-055 | Install, inspect, search, enable, and disable vocabulary packs | Decided against 2026-12-22 (#31), revisit if users ask |
| PAR-056 | Add a selected word from another app | Text-selection menu Quick Add (`ACTION_PROCESS_TEXT`) with editable confirmation and ranked related existing terms; reads the selection directly with no clipboard fallback or clipboard restoration |
| PAR-057 | Keep concurrent vocabulary writes safe | Transactional database mutations and cross-process invalidation |

## 7. AI Polish

| ID | Required user outcome | Android expression |
|---|---|---|
| PAR-058 | Turn AI Polish off without disabling dictation | Three-way Rung 1 selector (Off, This phone, Cloud) on the AI Polish tab rather than a toggle switch; selecting Off skips AI models and returns deterministic cleanup |
| PAR-059 | Use a first-party offline polish model | Two selectable on-device polish models under This phone: Envious Labs' own EG-1 Micro on MNN (#533) and S1-mini (Superwhisper, Apache 2.0) on Qualcomm GenieX GPU/CPU or the portable llama.cpp CPU runtime (#449) |
| PAR-060 | Download, verify, pause, resume, retry, update, and remove the offline model | Shared model-delivery state and integrity checks |
| PAR-061 | Use OpenAI, Gemini, or Claude with a personal key | Encrypted Android Keystore-backed key setup, validation, model discovery, refresh, and clear |
| PAR-062 | Use a self-hosted OpenAI-compatible or Ollama endpoint | Fresh self-hosted setup is not offered as a UI tile (decision 2026-09-01); previously saved OpenAI-compatible or Ollama configurations still run with a privacy line and Remove control, with no key check, model listing, or health probe |
| PAR-063 | Select among discovered models with sensible recommendations | Provider-specific model picker with selected-model persistence |
| PAR-064 | See whether the selected provider is ready and why it is not | Provider rail or adaptive list with actionable status |
| PAR-065 | Send active-app context, surrounding text, custom vocabulary, and formatting intent when allowed | Cloud prompts include up to 50 custom words and aliases (2,000-character cap, #543) with per-provider privacy disclosure, EG-1 Micro receives an ML Kit detected non-English language directive (17 languages, #528), and S1-mini picks email or general layout per take under Context Automatic (`LetterShape`, #677); active-app context and surrounding text are not sent |
| PAR-066 | Keep polish from blocking the dictation heart | Isolated process, timeout, cancellation, crash recovery, and unchanged-text fallback |
| PAR-067 | See original and polished text in History | Both versions stored with provider and model metadata |

## 8. Live preview and active overlay

| ID | Required user outcome | Android expression |
|---|---|---|
| PAR-068 | Optionally see words while speaking | Live partial transcript in the floating recording overlay |
| PAR-069 | Choose a preview engine where more than one is available | Capability-backed engine selector |
| PAR-070 | Manage optional preview language packs | Searchable installed/available catalog with download state |
| PAR-071 | Choose compact, level-rail, or words-visible active designs | Three visual looks (Bare, Clear, Smoke) style the bubble and recorder pills together, with a compact pill while holding and a full pill (timer, level rail, cancel, accept) while tapped; no compact, level-rail, or words-visible design selector |
| PAR-072 | Place the floating overlay at the top or bottom | Drag-docked on the left or right edge of the active editor window at a persisted vertical fraction, clamped clear of system bars, cutouts, multi-window insets, and a docked keyboard; no top/bottom placement option |
| PAR-073 | Show an honest live level history | Live pitch-band spectrum meter driven by the real microphone signal with eased bars, not a rolling loudness history and not decorative random animation |
| PAR-074 | Stay usable in portrait, landscape, split screen, and with the existing keyboard visible | Window-relative recording controls and adaptive panes that account for system bars, keyboards and resizing |

## 9. Clipboard and insertion

| ID | Required user outcome | Android expression |
|---|---|---|
| PAR-075 | Copy completed text automatically when enabled | Auto-copy toggle |
| PAR-076 | Insert directly into the current editor | Accessibility target tracking plus bounded retries after the floating recorder closes |
| PAR-077 | Paste into an editor without changing keyboards | One route, one write: on API 33+ with an eligible field, commit through the accessibility input connection (no clipboard); otherwise `ACTION_PASTE`; otherwise copy-only. No `ACTION_SET_TEXT`. Success is judged by the editor, not the caret |
| PAR-078 | Preserve and restore the previous clipboard | Guarded snapshot with change detection before restoration |
| PAR-079 | Match spacing, capitalization, trailing space, and seam words to cursor context | Smart insertion using bounded Accessibility node text and selection, with unsafe-context fallback (no sensitive-field insertion divert since PR #540; password boxes only hide the idle bubble by default). A dictation that continues a sentence loses its first capital in 12 languages when the on-device word list and context model agree (`casing/ContinuationCasing.kt`); names, Dictionary words and unsure cases keep it |
| PAR-080 | Keep the target field stable from recording start through insertion | Editor identity snapshot and guarded retargeting |
| PAR-081 | Tell the user when insertion cannot happen | Copy-only success state with a clear action, never silent failure |

## 10. History and recovery

| ID | Required user outcome | Android expression |
|---|---|---|
| PAR-082 | Persist and search transcript history | Room database with case-insensitive in-memory search over final and original text, kept items pinned first, and single-column expandable cards; no FTS index, no stats, and no adaptive list/detail layout |
| PAR-083 | Copy, paste, keep, or delete one transcript | Card actions for Copy, Keep/Unkeep, confirmed Delete, and Insert (Re-insert recovery, #549) shown only when delivery failed or was uncertain, with an "Insert again?" duplicate-insert warning |
| PAR-084 | Delete all transcripts with an exact confirmation count | Destructive confirmation sourced from the database snapshot |
| PAR-085 | Distinguish polished, recovered, interrupted, and engine states | Plain-text metadata lines on each card showing speech engine beside the timestamp, recovery line, failure/interrupted status line, polish summary, and capture microphone; no icon chips |
| PAR-086 | Recover audio after an app or process crash | Encrypted recovery spool, replay on next launch, delete on success |
| PAR-087 | Salvage a take when the ASR process dies | Rebind, reload, and retry from the captured audio once |
| PAR-088 | Keep Escape Recovery text temporarily or permanently | Decided against 2026-12-23 (#30), revisit if users ask |

## 11. Diagnostics, privacy, and reliability

| ID | Required user outcome | Android expression |
|---|---|---|
| PAR-089 | See microphone, insertion, model, provider, and storage readiness | Microphone, accessibility, speech model, polish/provider, and storage readiness live on the Permissions page; content-free diagnostics can be previewed inside voluntary Feedback before sending, with no standalone Diagnostics screen or copy-report button |
| PAR-090 | Enable local debug logging deliberately | Hidden Developer page (unlocked by tapping the version number seven times) with a Detailed log switch, size-bounded rotation, Share log ZIP, and Delete shared log ZIPs; no log-level picker |
| PAR-091 | Keep optional dictation audio only when explicitly enabled | "Keep recordings" switch on the hidden Developer page (available in release builds too; defaults off in release and on in debug) archiving up to a fixed cap of 10 local takes, with no user retention controls |
| PAR-092 | Understand what leaves the device | Per-provider privacy copy and a central privacy screen |
| PAR-093 | Send metadata-only telemetry when enabled by product policy | Content-free events with stable session and failure identities |
| PAR-094 | Avoid background battery drain | No polling or model residency at rest, bounded foreground services, WorkManager constraints |
| PAR-095 | Recover from partial model downloads and integrity failures | Atomic admission, checksum validation, quarantine, and retry |
| PAR-096 | Remain functional when any optional feature fails | Heart-and-limbs failure isolation across every feature above |

## 12. Material 3 Expressive quality bar

| ID | Required user outcome | Android expression |
|---|---|---|
| PAR-097 | Feel native to the user's Galaxy theme | Envious purple theme by default, opt-in "Use Galaxy colours" dynamic wallpaper color, and System/Light/Dark theme mode (#555) under Appearance; no dedicated high-contrast scheme |
| PAR-098 | Use the whole display safely | Edge-to-edge layouts with status, navigation, IME, and cutout insets |
| PAR-099 | Navigate the full product without a desktop-style settings dump | Four destinations in a bottom bar for compact windows and a side rail when space permits (History, Dictionary, Transcription, AI Polish), Words and Snippets inside Dictionary, grouped settings drawer (Recording, Text, Setup and data, App) with a Floating button page, and local keyword/typo-tolerant Settings Search (#558) |
| PAR-100 | Understand tap, press, loading, success, and failure instantly | Expressive motion, shapes, state layers, progress, haptics, and semantic color |
| PAR-101 | Retain state through rotation and process recreation | Saved state plus repository-backed settings and workflows |
| PAR-102 | Work with TalkBack, large text, switch access, and reduced motion | Semantics, focus order, scalable layouts, and motion alternatives |
| PAR-103 | Avoid visual defects across portrait and landscape | Screenshot and physical-device review at supported font and display sizes |

## 13. Release proof

Parity is proven only when all of these receipts exist together:

1. Every requirement above is implemented or mapped to a documented Android-native equivalent.
2. Automated tests cover deterministic transformations, persistence, routing, lifecycle, and failure fallbacks.
3. A physical-phone run crosses the real microphone, shipped ASR model, selected polish model, and a real target editor.
4. Insertion is proven in representative plain-text, rich-text, browser, terminal, chat, and unsupported fields.
5. Portrait, landscape, split screen, dark theme, dynamic color, large text, and TalkBack passes have no unresolved visual or interaction defects.
6. Battery and memory are measured for idle, repeated short dictation, and a long dictation. No service, wake lock, model, or polling loop remains active without a user-visible reason.
7. The critic pass reports no missing feature, unsafe fallback, stale target insertion, or dated/unpolished surface.
