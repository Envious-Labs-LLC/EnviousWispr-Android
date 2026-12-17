# Issue #644: Cohere Small as an optional second dictation engine: 2026-12-16

GitHub issue: `#644`. Tier: LARGE. Status: APPROVED (founder, 2026-12-16: build, name, model upload, with a mockup step and full telemetry).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code

`mixed_pr: true`. `Code` (`app/**`): `tests`, `codex-review`, `hardware-uat`. `Docs/dev-tooling` (this plan, `.claude/knowledge`): `cited-symbols`.

**PAR rows closed:** PAR-030 (two offline engines, one coordinator: an in-app take on each engine). PAR-031 (honest cards: the measured numbers in §1). PAR-032 for this model only (download, pause, repair, remove on the emulator). PAR-034 and PAR-035 stay open: no language picker here.

**Hardware UAT:** Y. On a Play internal build, the founder opens Transcription, picks Cohere Small, keeps dictating on Parakeet while it downloads, then dictates English and one other language into Messages. History names Cohere Small. He switches back to Parakeet and dictates again.

## Preface — User Rubric

1. **Who.** Marcus Weber, a writer whose sources speak Japanese and Greek. He has just finished a call and wants a note in Japanese in his notes app.
2. **Why.** "It doesn't understand my other language."
3. **Invocation.** Chosen once in settings, then the same side button, tile or bubble.
4. **Apps.** All of them: Messages, WhatsApp, Slack, Gmail, Chrome, Samsung Notes.
5. **Natural input.** "明日の会議は三時に変更になりました" / "Στείλε μου το αρχείο όταν μπορείς" / "quick note the interview moved to Friday" / "no no no, not that one" / a 60 s memo.
6. **Success.** His language comes out right, with the same button and no new step.
7. **Wrong-not-broken.** He speaks Russian with Cohere Small on and gets confident nonsense, because it does not know Russian.
8. **Power-user hack.** Today: switch to Google's keyboard for that one language.
9. **Control.** One choice between two named engines. Language stays automatic on both.

### Cross-persona check

Priya and Aaron gain slightly better English and faster long takes on most phones. Elena: audio still stays on the phone. Diana, Meera and Frank never need to see it: Parakeet stays the default and Setup does not change. Tension: more choice against simplicity. Resolved by one choice on an existing page, with no language picker and no prompt.

---

**Consolidation:** the dominant root is "which speech engine is this", today answered by `ModelManifest.parakeet`, `ParakeetEngine.RECIPE_ID` and the literal "Parakeet" in about a dozen files. Its one owner becomes `SpeechEngine` (proposed); the sites are §6's rows.

## 0. TL;DR

Add Cohere Transcribe 2 Nano, shown as "Cohere Small" (the Mac's name for it), as a second engine in `:asr` on the ONNX Runtime the app already ships. Parakeet stays the default. The user picks on the Transcription screen; the 490 MB model downloads only then, and Parakeet keeps dictating until it is ready. Tier LARGE, two stacked PRs. Proof: the recipe matches the Mac reference, no lost endings, in-app speed and memory on three phones, and a founder phone pass.

## 1. Problem

Parakeet Ultra cannot transcribe Arabic, Japanese, Korean, Vietnamese or Chinese, and it is weak in Greek (33.0 errors per 100 words).

Measured 2026-12-16 with the phone version of the model (4-bit encoder, int8 decoder) on a Mac, through the Mac benchmark's frozen scorer. Errors per 100 words, automatic language unless marked:

| Set | Cohere Small | Parakeet Ultra |
|---|---|---|
| Accented conversational English, 1,076 clips | 12.23 | 12.72 |
| Long clips 36 to 90 s, 100 clips (language given) | 11.70 | 12.18 |
| 13 other languages, 1,200 clips | 5.80 | not comparable: 5 unsupported |
| Noise set, 250 clips | 13.49 | 16.04 |
| Lost endings, 288 takes | 1 flagged, 0 real | 0 (measured in #458) |
| Error rate on those 288 takes | 2.0 | 2.8 (measured in #458) |

- English: 3.9% of mistakes removed, 98.75% interval 0.4 to 7.1.
- Eight shared languages: 18.4% removed on average. Greek 72, Italian 25, German 25, Dutch 20, Portuguese 9, Polish 8, French 1, Spanish 12 worse.
- The flagged ending is a mishearing ("stirs not" written "stirsnacht"), not a dropped word.
- With the language given, 2 of 250 noise clips repeated a word until the output limit. With automatic language, none did.
- Very short clips, 520 per length in 13 languages, unusable results (half the letters or more wrong), automatic against language given: 1.5 s 54 against 34, 2.5 s 11 against 11, 5 s 2 against 2. Of the 20 extra failures at 1.5 s, 15 are Greek, written in another language.

Speed on Firebase Test Lab phones, separate test program, 8 s clip:

| Phone | Cohere Small | Parakeet |
|---|---|---|
| Galaxy S25 | 264 to 364 ms | 433 to 497 ms |
| Pixel 8 | 601 to 751 ms | 704 to 1,340 ms |
| Galaxy A15 | 1,804 to 1,917 ms | 1,828 to 2,146 ms |

A 2 s clip on the A15 is slower: 0.93 to 1.17 s against 0.61 to 0.67. Peak resident memory is 0.82 to 0.88 GB against 1.16 to 1.24 GB.

## 2. Goals & non-goals

### 2.1 Goals
1. A user can choose Cohere Small, and the next take after it is ready uses it.
2. Parakeet keeps dictating while Cohere Small downloads, and a chosen engine that cannot run falls back to the other installed one. The short pause while any model update is applied stays as it is today.
3. Only one speech model is in memory at a time.
4. The result, History, recovery and telemetry name the engine that really ran.
5. A runaway repeat ends early and never fills the text box.
6. Chinese and Japanese text gets no added spaces at joins.

### 2.2 Non-goals
- Changing the default or Setup. Parakeet's CPU path stays as it is; PR C may add other chips beside it (§3.11).
- A language picker, "clean" mode, live text.
- Other Cohere sizes, Whisper (#571), the long-take polish timeout (#641), or Parakeet's own memory peak (#627).

## 2.5 Grounding brief

### 1. Producer, owner, consumer
- **Take:** `DictationSessionCoordinator` (`ui/DictationSessionCoordinator.kt:1025`) calls `prepareFileForTake` on `SpeechLink`; `SpeechProxy` (`ui/PipelineBindings.kt:181`) issues `IAsrService.transcribeFileForTake`; `AsrService.transcribeFromFile` runs on `RecognizerLane`'s one worker; `IAsrCallback.onResult(String)` returns text only.
- **Load:** `AsrService.onCreate` calls `owner.load` with `initRecognizer`, which opens `ParakeetEngine` before any request is seen.
- **Who creates `:asr`:** every bind goes through `EngineBindings.bind`: `PipelineBindings`, `EngineWarmUp`, `SpeechModelKeepAlive`, `RecoverySpeechClient`.
- **Files:** `ModelDeliveryWorker` admits a model inside `ModelSwap.exclusive`, which stops `:asr`. So a finished download always means a fresh speech process.
- **Names:** History's engine is the literal "Parakeet" in `ui/SessionFinalizer.kt:70,345,491` and `history/TranscriptRepository.kt:156`.
- **Recovery:** `ui/RecordingProtection.kt:84` freezes `ParakeetEngine.RECIPE_ID`; `history/AudioHistoryRecovery.kt:120,126` requires Parakeet installed and that recipe; `RecoveryModelIdentity.isCompatible` accepts only Parakeet.

### 2. Existing authority
`RecognizerOwner` owns model life and `SpeechModelKeepAlive` the idle hold; both are extended, not duplicated. `ModelDeliveryWorker`, `ModelStorage.usable` and `ModelCard` already work per descriptor. `LocalPolishModel` is the pattern for a closed choice. New authority proposed: `SpeechEngine`. `grep -rn "speech_engine" app/src/main/java` finds none today.

### 3. Prior attempts and live direction
- #36 closed 2026-09-27 with "a second worldwide engine only after demand". The founder's request of 2026-12-16 replaces that.
- #571 (Whisper, 99 languages) stays open; its CPU candidate took 7 s on a Pixel 8.
- #458 and #460: a speech model must pass the lost-endings gate. Done above.
- #627: Play's limit on a 6 GB phone is 1,192 MiB of private memory, and Parakeet alone comes close. Cohere Small must not be worse.
- macOS #5414 ships the same model as "Cohere Small", reversing its earlier decision against Cohere.

### 4. Boundaries a naive design would miss
- `:asr` cannot read the main process's DataStore safely, so the choice must travel with the bind and the request.
- `onBind` runs once per service instance for the same Intent. A held `:asr` with Parakeet loaded never sees a new choice, so the request is the authority.
- A download that finishes mid-take waits: the swap gate refuses while a take holds a permit.
- A recovery replay can meet a different engine than the one frozen with the recording.
- An older installed test client uses the existing AIDL methods, which must keep working.

### 5. High-risk premises and evidence
- **The packed files give identical output:** graph files renamed into one folder with external-data names rewritten; token ids identical to the source files on all five sample clips.
- **Android matches the Mac:** the 4-bit version gave the same text on the emulator as on the Mac for 5 of 5 clips.
- **The guard is safe:** §3.4.
- **Cleanup is safe for the new languages:** 457 real outputs in five languages through `DeterministicCleanup`, language known and unknown: one changed, a capital letter after initials in Vietnamese.
- **Not proven:** speed and memory inside `:asr`; the non-English languages on a physical phone. Both are gates in §11.

## 3. Design

### 3.1 One engine list
`SpeechEngine` (proposed) is a closed enum: Parakeet and Cohere Small. Each entry names its stored value, its `ModelDescriptor` and its recipe id. The manifest gains one descriptor, id `cohere-small` (proposed), engine `onnxruntime`.

### 3.2 The choice and the fallback
- `AppPreferences` stores `speech_engine` (proposed). Missing or unknown means Parakeet.
- `SessionPreferencesSource` freezes it with the take.
- The speech service resolves the engine that can run: the chosen one if `ModelStorage.usable`, else the other if usable, else none. One pure function, used by the service, general readiness and recovery.
- So choosing first and downloading after is safe: Parakeet dictates until Cohere Small is ready.
- Removing the chosen engine's files sets the choice back to the other engine, so a later download never switches by surprise.

### 3.3 Carrying the choice to `:asr`
- `EngineBindings.bind` adds the choice to the bind Intent for speech. `AsrService` moves its first load from `onCreate` to `onBind`. This is only a head start, through the same loader as the request. Without it a cold first take would load Parakeet only to throw it away; Parakeet's cold first takes measured 2.3 to 8.8 s including the decode.
- The request is the authority. New appended AIDL: `transcribeFileWithEngine` (proposed) and `transcribeRecoveryWithEngine` (proposed) on `IAsrService`, and `onEngineResult` (proposed) on `IAsrCallback`, carrying the text and the model id. Existing methods keep their behaviour and use the loaded engine.
- On the worker, before a decode, the owner compares the loaded model with the resolved one. If they differ it closes the old model, then opens the new one, inside the existing load bound. Two models are never open together.
- The idle hold and its unload setting are untouched: a held process with the old engine switches inside the next request.

### 3.4 The engine
- `SpeechRecognizer` (proposed): transcribe and close. `ParakeetEngine` implements it unchanged.
- `CohereModel` (proposed): three ONNX sessions (encoder, cache setup, decoder), four threads, no memory arena on the encoder, as tested. It copies `TdtModel`'s rules for cancellation, run options, observers and cleanup failure.
- `CohereRecipe` (proposed), pure Kotlin behind a runner interface, as `TdtRecipe` is: audio features, splitting, decoding, text.
- **Splitting:** at most 35 s per part, cut at the quietest 0.1 s in the last 5 s. Audio is read part by part through `FloatSampleSource`, so long takes stay off the heap.
- **Language:** always automatic. It costs 0.16 errors per 100 words in English and 0.02 elsewhere, and makes no difference from 2.5 s up. Below about 2 s, Greek often comes out in another language (§1); that is a known limit, and a language lock stays with PAR-035.
- **Repeat guard:** stop when the last tokens are 12 or more repeats of a pattern of 1 to 8 tokens, at least 24 tokens long; keep three repeats. Over every benchmark output of real speech it cut none. It cut both endless loops, taking that noise score from 25.4 to 14.9.
- **Output limit:** 506 tokens per part, as in the reference. A hit is logged as a count, never as words.
- **Joins:** parts join with a space, except between Chinese or Japanese characters.

### 3.5 Files
One flat folder, names unique, weights byte-identical to the source:

| File | Bytes |
|---|---|
| Encoder graph + weights | 531,124 + 339,908,608 |
| Cache setup graph + weights | 12,135 + 4,874,240 |
| Decoder graph + weights | 235,738 + 142,659,584 |
| Audio feature table | 133,184 |
| Vocabulary, one piece per line | 118,276 |

Total about 490 MB. Hosted in our bucket under `cohere-small/`. The revision is the SHA-1 of the sorted `name sha256` lines, as the dictionary models do. No Hugging Face fallback, because the graph files are ours. Licence Apache 2.0 for the model, the 4-bit conversion and the decoder conversion; all three are credited in the notices.

### 3.6 Recovery
- The recipe frozen with a recording may be either engine's. A replay needs any usable engine and follows the user's current choice, read when the replay starts.
- The choice travels with the existing authorization through `AudioHistoryRecovery`, `RecoverySpeechClient` and `PipelineBindings` to the new recovery request. The engine is opened before the authorized audio is consumed. Recordings made before this change stay accepted.
- The result names the model that ran. `isCompatible` checks engine, model, revision and recipe together against the engine list.

### 3.7 Screens
- The whole Transcription page is rebuilt to the reviewed prototype (`ux/` in the run folder): one Speech engine list, Recording, Text cleanup, then "Memory and processing" and "How it works" one tap away. Every setting on today's page stays reachable, except that Processing follows §3.11.
- The "English spelling" setting is renamed **English preference**, with the choices **American** and **British** (founder, 2026-12-16). The stored value and `EnglishSpelling` behaviour do not change. Settings search keeps "spelling" as a keyword.
- Each engine row has one select target and one action. "Compare languages" lists what only one engine knows and what both know.
- "How it works" is six cards: Works offline, Automatic languages, Text cleanup, Casual mode, English preference and Smart formatting. They are cards the user flips or swipes through, each with a short looping animation of the feature and one line of text. Each card plays a short film in the onboarding art style: a person talking, then their hand holding the phone with our recorder and the result in a made-up app. The app draws the title, the captions that follow the film, and the buttons, so they stay sharp, translatable and readable by a screen reader. Every card has Back and Next buttons.
- Film limits, so the cards never slow a phone: H.264, 720x960, 24 fps, no sound, at most 1.2 Mbps and 1.5 MB each, 10 MB for all six (5.9 MB as made). The onboarding films already shipped are 1280x720 at 30 fps and 2.1 to 4.8 Mbps. One film plays at a time, on the phone's video hardware, through the player onboarding already uses. The still picture shows first; the film loads only when its card is open, and the player is released when the card or the app leaves the screen. Films do not play while a take is recording or polishing, in Battery Saver, or with system animations off: the still picture and all captions show instead. The dimmed background uses no live blur.
- Film pass bar, on the slowest test phone (A15 class): opening, flipping all six cards twice and closing shows no frozen frame (over 700 ms), at most 5% slow frames, memory back within 10 MB of the start after closing, and dictation speed right after closing within 5% of normal. A miss means lighter films or still pictures on that phone class.
- Removing the engine in use names the one it switches to and the languages lost. Removing the last engine asks first.
- General readiness means either engine can dictate. Setup still checks Parakeet and S1-mini.
- No superlatives. Card claims come from §1.

### 3.8 Spacing
`InsertionText` adds no space at a join when either side is a Chinese or Japanese character or full-width mark.

### 3.9 Telemetry: speed and errors
Names, numbers and closed tokens only. No audio, words or spoken language. Absent means not measured. All new names below are proposed.

| Question | Field or report | Where |
|---|---|---|
| Who chose it, who switched back | `speech_engine` (proposed) | `app.launched`, `settings.changed` |
| Which engine was asked for and which ran | `asr_model_requested` (proposed), `asr_model_id` (proposed) | `dictation.terminal` |
| Why another engine ran | `asr_fallback` (proposed): `not_installed` (proposed), `open_failed` (proposed) | `dictation.terminal` |
| Was the model already loaded | `asr_start` (proposed): `warm` (proposed), `cold` (proposed), `switched` (proposed) | `dictation.terminal` |
| Where the time went | `asr_load_ms` (proposed), `asr_decode_ms` (proposed), beside today's `asr_ms` and `recording_s` | `dictation.terminal` |
| Runaway output | `asr_repeat_stops` (proposed), `asr_limit_hits` (proposed), counts | `dictation.terminal` |
| Download trouble | Existing `model_delivery.terminal`, with the new model id | PostHog |
| A decode that threw | Existing `asr_decode_failed` defect, now with the engine's model id | Sentry |
| A verified model that would not open | New defect `asr_engine_open_failed` (proposed), with the model id | Sentry |
| A crash inside the speech process | Tag `asr.model` (proposed) on that process's reports | Sentry |

- The engine request answers with these facts, for success and for failure: `onEngineResult` (proposed) and `onEngineFailure` (proposed), both appended.
- A take that ends with no answer (process died, timed out) still carries `asr_model_requested` (proposed), so failure rates can be split by engine.
- An older request or a recovery replay leaves the new fields absent.
- Same fields on both engines, so Parakeet is the comparison. First readout: failure rate, median and slowest-tenth `asr_decode_ms` (proposed) per second of audio, fallback rate and switch-back rate, by engine and device tier.

### 3.10 Mockup before the screen is built
The founder sees both cards before, during and after the download, and approves them before PR B's screen is written.

### 3.11 Speech on the graphics chip and the AI chip
Added by the founder on 2026-12-16: make the processing order real for speech, with rows the user can drag. This takes in #430.

**Today:** `ProcessingEnvironment.speechBackends` is CPU only, so Custom order has nothing to reorder. The saved order, its fallback and its qualification record already exist and serve S1; speech reuses them.

**Order of work:**
1. **Proof, first, before the Transcription page is built.** A throwaway probe runs the shipped CPU path against each candidate on one phone per matrix. It records which chip ran each part of the model, not which one was asked for.
   - Graphics: ONNX Runtime's WebGPU provider. The Android package we ship exposes the call but no working GPU provider has been shown in it, so this probably needs our own build.
   - AI chip: Qualcomm's QNN package for ONNX Runtime. It covers Qualcomm phones only, and its published version (1.29.0) is older than ours (1.30.0). Our models use `MatMulNBits`, `MatMulInteger` and changing input lengths, so they probably need a fixed-length export.
   - NNAPI is not a candidate: Android has deprecated it.
2. **PR C**, stacked on PR B, holds only the paths that pass.
3. **Release** A, B and C together.

**A path passes, per engine and phone family, if:** it is at least 15% faster than CPU on the median warm 8 s take; peak private memory, including graphics memory, is no higher than §13 allows; errors per 100 words are within 0.1 of CPU on the benchmark clips; the endings gate holds; and a failed start falls back to CPU without losing the take.

**Screen:** the Processing row appears only when the engine in use has two or more passing paths on this phone. Its sheet is one list of those paths with drag handles, plus move up and move down for screen readers. Automatic stays the default. With one path, the page shows "Runs on CPU" and no control.

**If nothing passes:** PR C is dropped, the page shows "Runs on CPU", and #430 records the numbers.

**Result, 2026-12-16: nothing passes, so PR C is dropped.** Matrix `matrix-2fommmqupi9sf`, ONNX Runtime 1.30.0 as shipped, which does contain a working WebGPU provider.

| Path | Galaxy S25 | Pixel 8 | Verdict |
|---|---|---|---|
| CPU, 10 s clip, warm | 343 to 367 ms | 678 to 800 ms | Baseline, no graphics memory |
| Encoder on graphics chip | 281 to 289 ms, same words, 970 MB of graphics memory | Fails on the first clip, both rounds (`Failed to wait for the operation`) | Fails memory and reliability |
| Whole model on graphics chip | 983 to 1,254 ms, same words, 1,049 MB | Same failure | Fails speed, memory and reliability |
| AI chip (Qualcomm) | Not measured | Not a Qualcomm phone | Needs a fixed-length export and a second, larger download; not attempted |

The placement report also failed on the Pixel 8, so no per-operation table exists for it. The 8 s median in the bar was read from the 10 s clip.

### Alternatives rejected
| Alternative | Why not |
|---|---|
| transcribe.cpp | Slower on the same phones, and a new native library |
| int8 encoder | More memory, slower load, about 150 MB larger |
| A file both processes read for the choice | A second source of truth that can disagree with the take |
| A separate process per engine | Two models could be in memory together |
| A language picker | Automatic scored about the same except on very short Greek; it adds a setting and a way to be wrong |
| Make Cohere Small the default | 17 of Parakeet's 25 languages would be lost |

## 3b. Ownership justification
The engine choice lives on `AppPreferences` because it is a user setting frozen per take; the alternative was `ProviderConfigurationRepository`, which owns polish only. The loaded model stays with `RecognizerOwner`, because a second owner could hold a second model.

## 4. Contract deltas
| Type | New meaning |
|---|---|
| `IAsrService` | Appended ordinary and recovery requests that name the engine wanted. Not a promise that it runs |
| `IAsrCallback` | Appended result that names the model that ran |
| `AsrService` | Its loaded recognizer can be either engine, not only Parakeet |
| `RecognizerOwner` | May replace its model between requests, never during one |
| `AppReadiness` | `speechModelReady` means "an engine can dictate". A separate fact says whether Parakeet itself is installed, for its card and Setup |
| `RecoveryModelIdentity` | Valid for either engine, with matching recipe |

## 5. End-to-end state and lifecycle audit
| Population | Answer |
|---|---|
| Binders of `:asr` | Four, all through `EngineBindings.bind`: `PipelineBindings`, `EngineWarmUp`, `SpeechModelKeepAlive`, `RecoverySpeechClient` |
| Choice changes while idle and held | The next request closes the old engine and opens the new one |
| Choice changes during a take | The take keeps its frozen choice |
| Download finishes during a take | The swap waits for the take's permit |
| Take started while a download is being applied | Today's model-update notice, as for any model |
| Model removed while chosen | Swap stops `:asr`; choice moves to the other engine |
| Both models removed | Today's "speech model isn't ready" path |
| Open of the chosen engine fails | Close it, then try the other usable engine once in the same request |
| Cancel during encoder, decoder, or a switch | Run options terminate; the close-then-open switch checks cancellation between steps |
| Process death mid-take | Today's recovery, with whichever engine is usable |
| App downgraded | The old app ignores the unknown setting and folder; Parakeet runs if installed |

## 6. Downstream consumer matrix
| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| Result names model | `SessionFinalizer`, `TranscriptRepository` | Literal "Parakeet" | Name of the model that ran | Yes | Finalizer test, UAT |
| Either engine | `RecordingProtection`, `AudioHistoryRecovery`, `RecoveryResultCodec` | Parakeet only | Either, paired checks | Yes | Codec tests, kill-and-recover UAT |
| Ready means any engine | `ReadinessViewModel`, `ReadinessDiagnostics`, `AppLaunchFacts` | Parakeet installed | Either engine usable | Yes | Readiness tests |
| Parakeet's own files | `ModelWorkViewModel`, `ui/OnboardingPolicy.kt` | Read `speechModelReady` | Each card and Setup read their own model's files | Yes | Cohere-only state: Parakeet card offers Download, and a take works |
| Engine facts in telemetry | `TakeFacts`, `AnalyticsEvent`, `PostHogSchema`, `SentrySchema`, `AppDefect` | No engine field | §3.9, from the accepted answer | Yes | A Cohere request served by Parakeet reports both ids and the reason; every value passes the schema |
| New descriptor | `StoragePage`, `ModelUpdates`, `ModelDeliveryNotification`, `PostHogSchema`, `SentrySchema` | Iterate `ModelManifest.all` | Include it; own notification id | Notification only | Manifest and notification tests |
| New card | `ModelWorkViewModel`, `TranscriptionScreen`, `SettingsSearchCatalog` | One speech model | Two, one in use | Yes | View-model tests, emulator screenshots |
| Observed run line | `ProcessingObservation` | "Parakeet used CPU" | Names the engine | Yes | Unit test |
| Legacy sweep and upgrade | `LegacyModelSweep`, `SpeechModelUpgrade` | After any ordinary result | Only after a Parakeet result | Yes | Sweep test |
| Setup | `OnboardingViewModel` | Parakeet and S1-mini | Same downloads | No | Existing tests |

## 7. Failure-mode × caller table
| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| Chosen model missing | `ModelStorage.usable` | Speech service | Text from the other engine; History names it | Choice kept while downloading | Next take |
| Chosen model fails to open | ONNX Runtime | Speech service | Text from the other engine | Unchanged | Next take |
| No engine usable | Both missing | Coordinator | Today's message | Audio protected as today | After download |
| Decode error | Engine | Coordinator | Today's failure path and retry | Audio protected as today | Today's rule |
| Endless repeat | Model | Recipe | Text up to the loop | Count in the local log | None |
| Download fails or pauses | Worker | Card | Today's card states | Partial files | Today's buttons |

## 8. Caller-visible signals audit
- The model id in a result: present means the model that ran. The older methods carry none, and only older test clients use them.
- A missing stored choice means never chosen, so Parakeet.
- Empty text means no speech, the same as today.
- Choice and engine in use can differ while a download runs. The card must say "Parakeet is in use until this is ready."

## 9. Fallback source-of-truth audit
| Failure branch | Candidate | Source | Why authoritative | Acceptance | If none | Consumer |
|---|---|---|---|---|---|---|
| Chosen engine not usable | The other engine | `ModelStorage.usable` in `:asr` at load | Same check that gates loading | Verified receipt | Typed `MODEL_NOT_LOADED` | Coordinator |
| Unknown stored choice | Parakeet | The engine list's default | Shipping default | Always | Not applicable | All |
| Recovery engine differs | Current resolved engine | Same function | Any engine can read the audio | Recipe known | Keep the recording | History |

## 10. File-by-file changes

Two stacked PRs, because the whole change passes 20 files.

**PR A: the engine, with no way for a user to choose it.**
- New (all proposed): the engine list, the recognizer interface, the Cohere model, its recipe and its text decoder, all in `asr/`.
- Changed: `asr/ParakeetEngine.kt`, `asr/AsrService.kt`, `asr/RecognizerOwner.kt`, `IAsrService.aidl`, `IAsrCallback.aidl`, `models/ModelManifest.kt`, `models/EngineBindings.kt`, `ui/PipelineBindings.kt`, `ui/PipelineLinks.kt`, `ui/PreparedSpeechSubmission.kt`, `ui/DictationSessionCoordinator.kt`, `ui/SessionPreferencesSource.kt`, `ui/SessionFinalizer.kt`, `settings/AppPreferences.kt`, `history/TranscriptRepository.kt`, `recovery/RecoveryResultCodec.kt`, `history/AudioHistoryRecovery.kt`, `ui/RecoverySpeechClient.kt`, `ui/RecordingProtection.kt`, `telemetry/TakeFacts.kt`, `telemetry/AnalyticsEvent.kt`, `telemetry/PostHogSchema.kt`, `telemetry/SentrySchema.kt`, `telemetry/DefectIdentity.kt`, `THIRD_PARTY_NOTICES.txt`.

**PR B: choosing, downloading and describing it.**
- Changed: `ui/TranscriptionScreen.kt`, `ui/ModelCards.kt`, `ui/ModelWorkViewModel.kt`, `ui/ReadinessViewModel.kt`, `ui/ReadinessDiagnostics.kt`, `ui/SettingsPages.kt`, `ui/SettingsSearchCatalog.kt`, `ui/AppViewModel.kt`, `ui/AppShell.kt`, `ui/OnboardingPolicy.kt`, `models/ModelDeliveryWorker.kt`, `models/ModelDeliveryNotification.kt`, `models/ModelBootstrapApplication.kt`, `insertion/InsertionText.kt`, `processing/ProcessingObservation.kt`, `telemetry/AppLaunchFacts.kt`.

**PR C: speech on other chips, only if §3.11's proof passes.**
- Changed: `processing/ProcessingEnvironment.kt`, `processing/ProcessingObservation.kt`, `ui/ProcessingPreferenceCard.kt`, `asr/TdtModel.kt`, `asr/CohereModel.kt`, `asr/AsrService.kt`, `app/build.gradle.kts`, the telemetry files of PR A (the chip that ran, and why it fell back).

PR A does not merge to `main` before PR B is ready, so no release carries a hidden half.

**Delivered as one PR, 2026-12-16.** PR C was dropped, A and B could never merge apart, and the review fixes touch both halves, so splitting would only have left a base with known defects.

## 11. Testing

1. **Class:** product outcome for the recipe, choice, recovery and spacing tests; drift guard for the AIDL order and manifest.
2. **Reverts that must go red:** remove the guard; resolve without fallback; open before close; return the literal "Parakeet".
3. **Not tested:** accuracy in unit tests (the benchmark owns it); speech in languages outside the 14.

### 11.1 Hardware UAT spec
- **Subsystem:** heart path.
- **Recipe:** the emulator dictation recipe in `device-testing.md` on each engine, then the founder's phone pass through Play.
- **Expected observation:** the dictated words in Messages, and History naming Cohere Small.
- **Restore afterwards:** engine choice back to Parakeet. No history, words, keys or models removed.

### 11.2 Other obligations
| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| Recipe parity | Outcome | On the benchmark clips, Kotlin token ids match the Mac reference on at least 9 in 10 and errors per 100 words are within 0.1 | Any feature or prompt change |
| Guard | Outcome | Both recorded loops stop; "no" said ten times survives | Remove the guard |
| Endings gate | Outcome | No real lost ending in 288 takes through the Kotlin code | Break the splitter |
| Resolve | Outcome | Every mix of choice and installed models | Remove fallback |
| Switch | Outcome | Old model closed before the new one opens; cancel between | Reverse the order |
| Recovery codec | Outcome | Either engine accepted; mixed recipe refused | Drop the pair check |
| Recovery replay | Outcome | A Parakeet recording with Cohere Small chosen, and the reverse; History names the engine that ran | Replay on whatever is loaded |
| Download stages | Outcome | Take during transfer uses Parakeet; take in progress finishes first; first take after uses Cohere Small | Skip the permit |
| Telemetry facts | Outcome | Warm, cold, switched, both fallbacks, a decode error and a dead process each send the right fields, and no words | Drop a field or send text |
| Spacing | Outcome | No added space around Chinese and Japanese | Remove the rule |
| In-app speed and memory | Outcome | §13 target, three phones, through the shipped service | Not applicable |
| 14 languages on a phone | Outcome | Two clips each, one under 3 s and one of 4 s or more, automatic, graded against a human transcript; wrong-language output counted separately; same text as the Mac | Not applicable |

Every model run reports peak resident, private and file-backed memory. Test Lab runs use the personal project, inside the daily free allowance where possible.

## 12. Blast radius & rollback
- **Touched:** speech service, its interface, delivery, Transcription screen, recovery, readiness.
- **Not touched:** audio capture, polish, Setup, Parakeet's recipe and files, History's schema.
- **Rollback:** a release that hides the card and treats the stored choice as Parakeet. Keep the new model id known, so old History rows and recordings still open.

## 13. Ship criteria specific to THIS change

**Target:** Pass if, through the new production request on the Galaxy S25, Pixel 8 and Galaxy A15, the median warm 8 s take on Cohere Small is no slower than 1.15 times Parakeet on the same phone, and peak private memory during load and decode, for the speech process and the whole app, is no higher than Parakeet's | Verify: `AsrSpeedDeviceTest`, extended, in one Test Lab matrix

Measurement rules:
- Both pinned models are staged on each phone. A sample fails if the model that answered is not the one asked for.
- Cold and warm times are reported separately. A cold first take fails if it misses `AsrBounds.requestBoundMs`, counted from where the app arms `SpeechWait`.
- Private memory is `RssAnon` plus `VmSwap`, sampled throughout load and decode.
- `SustainedDictationDeviceTest` is extended to run Cohere Small through the new request with on-phone polish on a 6 GB phone in its default (Memory saver) mode. It asserts the model that answered, and holds the whole app under our own 1,192 MiB guardrail in both the speech and the polish phase.

- [ ] A user on Parakeet picks Cohere Small and keeps dictating during the download. A take in progress finishes before the new model is applied, a start at that moment gets today's model-update notice, and the first take after it uses Cohere Small.
- [ ] Japanese, Chinese, Korean, Arabic and Vietnamese text lands correctly in Messages on the emulator.
- [ ] Switching back to Parakeet works without a restart.
- [ ] A take killed mid-way is recovered with Cohere Small in use.
- [ ] Parakeet's speed, text and memory are unchanged on the same three phones.
- [ ] If PR C ships: dragging a path to the top makes the next take run on it, the last-run line names the chip that really ran, and a forced failure finishes on CPU.
- [ ] The founder's phone pass.

**Result on Test Lab phones, 2026-12-16** (`SpeechEnginesDeviceTest`, matrix `matrix-2054coun3yaay`, production request, 12 warm 8 s takes per engine on each phone). All three pass.

| Phone | Parakeet median | Cohere Small median | Peak private memory of `:asr`, Parakeet / Cohere Small |
|---|---|---|---|
| Galaxy S25 | 390 ms | 287 ms | 1,066 / 821 MB |
| Pixel 8 | 780 ms | 752 ms | 1,053 / 817 MB |
| Galaxy A15 | 1,674 ms | 1,616 ms | 1,130 / 894 MB |

A Parakeet recording replayed through Cohere Small on the minified release build on the emulator (`RecoveryStorageDeviceTest`, case f).

**Long takes, 2026-12-16** (`SpeechEnginesDeviceTest.longDictationsComeBackWhole`, `matrix-2j4pfmjy54h66`, synthetic voice). Takes of 2, 5, 10, 10 and 10 minutes in a row on each engine pass on all three phones. Both engines return 1,757 of 1,773 script words on the 10 minute script, with no part hitting its length limit.

| Phone | 10 min decode, Cohere Small | 10 min decode, Parakeet | Peak speech memory in 10 min takes, Cohere Small / Parakeet |
|---|---|---|---|
| Galaxy S25 | 28 to 31 s | 44 to 45 s | 619 / 989 MB |
| Pixel 8 | 54 to 66 s | 91 to 93 s | 586 / 972 MB |
| Galaxy A15 | 123 to 124 s | 136 to 137 s | 578 / 1,049 MB |

Real speech on the Mac with the app's own engine code: ten English conversations of 9 to 10 minutes score 12.11 errors per 100 words, against 12.02 for the same clips one at a time.

**Dictation plus on-phone polish, Memory saver, 9 takes** (`SustainedDictationDeviceTest`, limit 1,192 MiB). Both engines pass on the Pixel 8 (8 GB), with a polish peak of 1,007 MiB for Cohere Small and 1,019 for Parakeet. Both fail on the Galaxy A15, which reports 3,559 MB and is below the 6 GB this test targets: Parakeet reached 1,642 MiB during polish, Cohere Small 1,116 (1,249 during speech), and polish timed out on 4 takes with each engine.

The supported low end is 6 GB (4 GB phones are excluded in the Play device catalog), so the A15 does not gate. On a 6 GB Sony Xperia 10 VI, Cohere Small passes with a 976 MiB peak and all 9 takes polished.

**Whole app, 10 minute take on the emulator:** Cohere Small decoded it in 13.5 s and all 9,855 characters were inserted into Google Messages, verified in the message box. On-phone polish with EG-1 Micro failed on it and the cleaned words went in, because EG-1 Micro still gets long text in one piece (#641).

**Part length kept at 35 s.** Parts of 12, 16 and 20 s fixed most losses when the language changes inside one take, but 12 and 16 s roughly doubled stray full stops in English conversation, and 20 s still lost 21 words in a row.

## 13b. Known limits
- Changing language every sentence inside one take can lose whole sentences with Cohere Small: 13.5 errors per 100 words on a Spanish and German recording, 52 words lost in a row. Parakeet scored 7.1 and lost none. Separate takes are fine.
- In long takes Cohere Small can rarely lose a sentence: one of 15 words in Greek and one of 13 in Korean, in about 10 minutes each.
- If the app stops between download and install, then restarts offline, the engine can stay unselectable until the screen refreshes.
- A model file damaged in place while the app runs still shows as ready until the app restarts. The engine checks the files in full and refuses it.
- Cohere Small writes confident nonsense in languages outside its 14. "Compare languages" says which it knows.
- In takes under about 2 s, Greek often comes out in another language, and Vietnamese, Korean and Portuguese sometimes do. Parakeet was not measured on these clips.
- Both engines can write a few words on pure noise: 2 of 50 clips for Cohere Small, 5 of 50 for Parakeet.
- On slow phones very short takes are slower: about 0.4 s more on a Galaxy A15.
- On-phone AI Polish can put spaces around a digit in Japanese (`午後3時` became `午後 3 時` on the emulator). The engine, cleanup and insertion add none. Polish is out of scope here.
- On-phone polish names 17 languages. Greek, Arabic, Korean and Vietnamese are not among them, so they are polished without a language hint.
- Already in the app, not changed here: "seven thirty p.m." (dots in p.m., hour in words) stays in words, and "at eleven fifty p.m. tonight" comes out with a capital T on "Tonight".
- The Text cleanup film shows EG-1 turning a self-corrected list into bullets, and the English preference film relies on the line being detected as English. Run both exact sentences in the app before release.
- If someone really repeats one phrase 12 or more times, the rest of that 35 s part is lost.

## 14. Open questions
For Gate 2:
1. The name: "Cohere Small", matching the Mac app.
2. Uploading the 490 MB model to our own download server. Storage is about 1 US cent a month.

## 15. Related
#644, #430, #571, #36, #458, #460, #627, #641. macOS #5414. PAR-030, PAR-031, PAR-032.
