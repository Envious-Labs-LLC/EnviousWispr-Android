# Self-Learning Dictionary for Android

Status: Gate 2 approved November 20, 2026. First build slice in progress. Tier: REFACTOR for a new process and Binder interface. Source baseline: Android main 087cd85a.

## Lane and hardware UAT

**Lane:** Code. Plan and release disclosures accompany it in Docs/dev-tooling. **Hardware UAT:** Y. Confirm real insertion, a finished correction, the saved item, reuse in a new sentence, and working Undo on approved hardware.

**PAR rows closed:** None. PAR-048, PAR-049, PAR-056 and PAR-057 cover manual terms, aliases, Quick Add and transactions. Preserve those contracts. The catalog tracks learning separately as learn-from-transcripts. Update the Android row when the new flow has shipped and been verified.

## User rubric

1. Priya Ramachandran is between meetings and dictating a Slack handoff. She wants to fix a tool name and send the message.
2. “I want it to get Bazel right next time.”
3. She opts in once in Dictionary, then edits the text in the app where she dictated it.
4. Her contexts include Slack, a Gmail draft, Messages and a Chrome work form. The test matrix includes these and other destinations observed in Android telemetry. Each editor and keyboard combination needs its own evidence.
5. Natural inputs include “Run Bazel on that target,” “Send Priyanka the build notes,” “Can we move the review to Thursday,” “Check the Q-Flux logs before standup,” and “Add basil to the sauce.”
6. She sees the spelling saved, keeps typing and later gets the name right in a fresh sentence.
7. The app quietly turns a valid word into a technical term and she stops trusting it.
8. She uses the existing Quick Add or manually teaches a spelling and sound-alike.
9. Let her choose manual-only or automatic learning with immediate Undo and later removal.

**Cross-persona check.** Marcus wants rewrites left alone. Diana wants to stay in the editor. Elena wants a disclosed local workflow. Aaron needs an accessible Undo that leaves his keyboard working. Meera wants one opt-in and predictable behavior. Frank wants an obvious Off and Remove. Priya wants names and terms remembered. Keep automatic scope narrow and the manual path available.

## 0. Summary

Bring the Mac's product loop to Android. Teach from a clear, finished edit, save locally with Undo, and check the sentence before applying the spelling later. Start with a complete opt-in pilot. Qualify actual Android editors, both model paths, and phone resource use before exposure.

## 1. Problem

Android users can add a spelling manually. The live insertion service currently releases its editor pin when delivery completes. It has no production path from a finished edit to an automatic save. A user who corrects a name twice has to keep fixing it or create a dictionary entry manually.

## 2. Goals and scope

- Complete one automatic save and later reuse per eligible take, with immediate Undo and persistent removal.
- Leave ordinary dictation responsive when the feature is off, declines or fails. Keep manual vocabulary usable.
- Keep learning data on the phone. Apply learned corrections after the normal polish step, including user-selected cloud polish.
- Pilot in qualified editors, devices and English contexts. Abstain when evidence is weak. Defer cross-app edits, repeated-refusal shortcuts, auto-learned import/export and sync. Issue #31 continues to own manual Quick Add and alias suggestions.

## 2.5 Grounding brief

### Producer, owner and consumer trace

| Current producer | Existing authority and evidence | Implication |
|---|---|---|
| Record entry points and take publication | Android source ui/DictationSessionCoordinator.kt:428,499,1044–1059,1101–1148 pins once, freezes preferences, and makes one publication. Background loss and cancellation have existing claims. | Keep this owner. One optional application stage before the existing publication reserve. |
| Live text, fallback and retries | ui/SessionFinalizer.kt:387–453 chooses handoff/copy/History. Protected audio replay writes via history/AudioHistoryRecovery.kt. History re-insertion and debug entry share the runner through paste/PasteAccessibilityService.kt:144–203 and DebugInsertReceiver.kt:23–28. | Give live origin explicit metadata. Replays, debug inserts in release, clipboard and unqualified deliveries offer no learning opportunity. History retry sees the original saved text. |
| Verified insertion | paste/InsertionAttempt.kt:147,349,367,398,403–416 enumerates the read evidence, including trusted delivery without a readable target. paste/AccessibilityInsertionRunner.kt:231,291 releases its pin after delivery. paste/EditorTargetTracker.kt:230–259 checks exact node identity. | A successful insertion is eligible only with a separate attestation of the unique actual span, including smart spacing and case. |
| Text and composition | paste/PasteAccessibilityService.kt:46–49,302–330 owns the one event mask. paste/EditorInputSession.kt:35–55 tracks each live generation. Android reports before/after and source for text changes. Its additional composition event types are optional and API 37+. | Share the existing mask. Use API 33+ live input generation and composition evidence. Include independent fallbacks only if later evidence supports them. [Android text events](https://developer.android.com/reference/android/view/accessibility/AccessibilityEvent), [Android accessibility input method](https://developer.android.com/reference/android/accessibilityservice/InputMethod) |
| Dictionary and transfers | vocabulary/CustomTermRepository.kt:20–79,139–144 owns manual, import and Contacts transactions. vocabulary/StructuredTermRestorer.kt:64–106 applies exact/fuzzy rules. vocabulary/VocabularyExport.kt:51–63 verifies transfer. ui/DictationSessionService.kt:241 and ui/SessionPreferencesSource.kt:276–295 feed frozen vocabulary, including existing permitted cloud vocabulary. | Learned pairs need separate provenance and a context-gated consumer. Preserve all existing manual paths. |
| Native engine lifecycle | models/EngineBindings.kt:19–22,42 binds named engines. models/ModelSwap.kt:48–68 sweeps registered process suffixes and waits for death before changing files. asr/SpeechModelKeepAlive.kt:62–170 and settings/SpeechModelUnload.kt:25–29 allow speech to stay loaded indefinitely. polish/PolishService.kt:312–392,553–599 and process/EngineDeadline.kt:18 own native lifetimes and deadlines. | Register any new process with the existing binding and file-mutation authorities. Prove resource coexistence under the user's normal retention settings. |

Grounding searches were scoped to those source owners. The pre-design Codex trace independently checked live/retry paths, the difference between trusted delivery and exact readback, the publication boundary, and resource retirement. [Problem trace](/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/11/20261120-081152-android-self-learning-dictionary-gate2-77e1/problem.log.last)

### Prior decisions and observed limits

- Mac observes the pasted region, judges a finished edit, saves with Undo, remembers rejected pairs and separately judges later uses. The catalog carries its labels. Mac's real-name evaluation found wrong substitutions with ordinary alternate spellings. Retain conservative shape and name vetoes. Issue #31 covers manual features. The Android title search found no dedicated learning issue. [Mac observer](/Users/m4pro_sv/Developer/EnviousLabs/EnviousWispr/Sources/EnviousWisprAppKit/App/ObservedCorrectionWatcher.swift:501), [Mac application step](/Users/m4pro_sv/Developer/EnviousLabs/EnviousWispr/Sources/EnviousWisprPipeline/LearnedWordCheckStep.swift:155), [Mac name evidence](/Users/m4pro_sv/Developer/EnviousLabs/EnviousWispr/.claude/knowledge/edit-judge-human-speech-harvest.md:268), [Android #31](https://github.com/Envious-Labs-LLC/EnviousWispr-Android/issues/31)
- Emulator evidence covers Android 16 Messages and a Chrome textarea, and API 33 native editors. An apparent correction and first cursor move could still leave composition on the word. A sibling edit came from another node. This used a debug insertion and synthetic key events. No real speech or saved words were tested. [Editor trial](/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/11/20261120-000711-android-dictionary-editor-trial-03cb/trial.md)
- The recovered classifier runs through Android ONNX Runtime. Compact file 281.5 MB, tokenizer 34.4 MB, and the later-use checker adapter 80.8 MB, roughly 397 MB additional. The shared 484.2 MB S1 base is another download if missing. Three edit decisions matched the installed Mac model on pretokenized inputs. Two later-use examples produced the intended first token. Neither smoke proves confidence calibration, Android tokenizer parity, a normal take, phone timing or release readiness. [Classifier](/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/11/20261120-075709-android-edit-classifier-recovery-7737/README.md), [Later-use checker](/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/11/20261120-075442-android-dictionary-checker-smoke-9f53/README.md)

## 3. Design

### UX

| Step | Experience |
|---|---|
| Find it | **Self-Learning Dictionary** in Dictionary. “Fix a misheard word after dictation and EnviousWispr can remember it.” Starts off for every install. |
| Consent | A separate sheet says “After you dictate, EnviousWispr may briefly read text from that same field to recognize a correction. It saves the learned spelling on this phone and checks later dictation here before using it. Usage reports include counts and outcomes. Field text and learned entries stay out of those reports.” Actions **Turn on** and **Not now**. Show **Download and turn on** and actual pending bytes when assets are missing. Reuse existing download status and controls. |
| Ready or waiting | Show **Ready**, **Preparing**, **Waiting for Wi-Fi**, **Needs Auto-paste** or a specific unavailable state as appropriate. Keep Off actionable. Ready requires consent, verified assets, live Auto-paste and a qualified device configuration. Per-request low-memory or focus loss can still cause a skip. |
| Save | Quiet **Added to Dictionary** notice with the corrected word and **Undo**. Use the existing accessibility overlay host, theme and positioning where qualified. Keep input focus and keyboard where they are. Recorder wins. Use the Android recommended action timeout with text and controls, starting from 12 seconds. [Android timeout API](https://developer.android.com/reference/android/view/accessibility/AccessibilityManager#getRecommendedTimeoutMillis(int,int)) Show a success result only after the associated transaction. Dismissal keeps the word. |
| Control later | **Auto-learned** section shows saved spelling and sound-alike with Remove. Use existing manual editing/Quick Add when deliberate editing is wanted. Undo or Remove remembers a local refusal for that pair. **Forget dismissed corrections** clears that memory without restoring entries. Off stops observing and applying learned pairs and leaves them visible for removal. |

Existing Auto-paste consent stays separate and receives updated access disclosure when the feature is offered. Keep the affirmative Dictionary consent for existing permission holders. When the Accessibility API use changes, update the Play declaration, listing, video and any applicable Data Safety/privacy answers. Show the full disclosure, agreement, refusal and re-entry in the Play video. Confirm the required review for the intended track before enabling the changed use there. Learning reads are scoped to user-initiated dictation. The learner does not write to external editors. [Google Play Accessibility API policy](https://support.google.com/googleplay/android-developer/answer/10964491)

### Observation

Construct an in-memory receipt in the live insertion runner before it releases the pin. It carries explicit live origin, current consent, authenticated same window/editor/input generation, and the actual inserted payload's unique span and bounded anchors. Reuse raw before/after evidence already on hand to prove the exact inserted span uniquely reduced by the verified operation. Attestation must be tied to the event source, current input focus, node and input generation. Trusting a write or recognizing a matching string elsewhere in a repeated draft is insufficient. No synchronous extra read or wait in delivery. Skip trusted/unreadable, ambiguous ranges, own practice, clipboard, History retry, blank/cancelled takes, and protected fields. For learning only, use existing password detection plus explicit accessibility-sensitive and no-personalized-learning indicators when exposed. Missing source trust skips observation. [Android EditorInfo](https://developer.android.com/reference/android/view/inputmethod/EditorInfo#IME_FLAG_NO_PERSONALIZED_LEARNING)

One watch on the accessibility service main thread lasts at most 20 seconds end to end, including any judge request, and yields at most one completed candidate. Every admitted take advances the learning generation before capture or the pin result, including a short released hold or INSERTION_BUSY. Carry its generation through pending delivery as well as observation and judging. An older insertion can still complete normally but cannot arm a watch after a newer take is admitted. It requests edit events through the existing mask writer. Dispatch newly subscribed edit event types only to the watch, leaving baseline and insertion dispatch unchanged. Main checks event type, package, window, post-receipt time and watch generation. Resolve its exact source off main because source lookup can wait on the editor. Use one service/process-scoped in-flight slot across revocations, one owned event copy only after the coarse filter, and no new reads beyond source resolution. Use the node for source identity. Inspect text from the delivered event only after proving that identity. A newer potentially relevant event invalidates older evidence even if the slot is busy and the newer event is dropped. On return recheck generation, event order, owner and expiry. Expiry revokes acceptance. The shared source slot stays occupied until the call actually returns, without stalling a new take. Base, insertion-content and learning demands each keep their own lifetime. Read only events from the exact verified editor and generation. Align before/after to the uniquely inserted span. Fit one short word or joined name/term edit. Skip unrelated modifications, case/punctuation/number changes, broad rewrites, detectable send/clear transitions and ambiguous legitimate word/name variants. Editor APIs do not identify human edits universally. State that limitation in the support scope. Do not treat quiet time or the first caret move as completion. Use the latest matching delivered edit event as the fresh before/after evidence. Correlate it with a same-generation input update proving that composition no longer overlaps the changed word, from a previously overlapping range settling away or a corroborated non-composing move past it. The first caret movement alone is not completion. V1 adds no surrounding-text query, refresh, or tree traversal. Missing, stale, reordered or conflicting evidence ends in an abstention. Use the cross-app read proof in §11 as an early prerequisite for integrating automatic saves in slice 2. Then capture only the candidate and a bounded local sentence for the judge. Keep the one observation generation armed through the decision so a new edit cannot silently save the earlier candidate. Revoke on new recording, editor/input/window change, expiry, lock, setting off, model invalidation, or service teardown. A completed watch may yield no save.

### Model and persistence

One non-exported bound Dictionary service in a dedicated :dictionary process is proposed. Reuse existing ONNX loading patterns for the classifier, the existing portable S1 runtime and D5 adapter for later-use checks, and the existing verified download/storage workflow. Pin each asset, its input contract and runtime identity. Reuse a maintained tokenizer only after its real Android token IDs agree with the Mac tokenizer and packaged JSON on the same fixtures. Reuse the existing text language detector and fail safe for unknown eligibility. Initial pilot is English-context only. Freeze Android decision thresholds with a tuning set, then qualify against a separate held-out set. The Mac thresholds are starting references. Mac's later-use checker uses an A/B probability, while the current Android proof used the first token.

Keep learned rows separate from manual aliases. The vocabulary repository owns an additive Room relation with active pair, stable row identity and revision. At most one active correction can own a normalized heard form. Persist only the useful pair or its local refusal state. Recheck conflicts with manual/built-in claims and concurrent changes at commit. One ordered mutation authority linearizes save claims against revocation, Undo and removal. An invalidation that wins before the immutable save claim prevents that write. An already claimed ordered save may finish after revocation, with no stale notice, and its committed row remains available for explicit removal. Once a removal wins, no older request may recreate that revision. Keep I/O off the main thread. Serialize publication's final recheck with the corresponding Off/removal invalidation, without waiting on disk. Undo verifies the exact committed revision. Removal or Undo blocks immediate relearning of the rejected pair. A failed write offers no success notice. The editor itself receives no learner write.

### Safe reuse

Freeze learned vocabulary at take admission with the existing preference snapshot. The existing matcher owns manual and built-in claims, including canonical forms it leaves alone and every alias pass. A lack of text change is insufficient to prove lack of ownership. Expose or reuse the narrow read-only matching decision needed to skip those spans. If ownership cannot be established, skip that candidate. Authorize a replacement at the existing publication reservation, in the same brief ordering boundary as vocabulary changes. The exact checked immutable ownership inventory must carry its own revision. If its revision is stale, a term write is pending, or a completed write has yet to reach that inventory, choose the original prepared text for the reservation and History enqueue. Do not wait on Room. This process-wide owner is shared across repository instances. Start the pending interval before any add/edit/delete/bulk delete, file/paste/Contacts import, or legacy migration can write. End it on every failure, no-op and success, including overlapping writes, and keep a successfully newer revision ineligible until observed. Usage-only increments have no effect on existing claim ownership. Once ordinary preparation is done, a bounded optional step above the existing publication reserve can consider one exact, unique match at token boundaries. The judge compares the same sentence with and without the proposed change. It returns a typed verdict and request identity. Main substitutes the validated span only with approval, matching current text/revision and current take, consent and learned-row validity. Off, Undo and Remove can invalidate an in-flight apply before publication. An uncertain, unavailable, or late checker leaves the original prepared text. The resulting payload goes through the one existing reservation and save/rescue/delivery contract. It never edits a field later.

### Resource contract

Register the worker with EngineBindings and the existing ModelSwap process-death sweep. Use one verified dictionary-owned asset descriptor covering classifier, tokenizer and adapter. S1 base remains the existing shared descriptor. Under ModelSwap withdraw readiness before retryable optional-file cleanup so partial removal never leaves Ready. Removing Dictionary assets preserves shared S1. Removing S1 invalidates Dictionary readiness and pending jobs. Bind for a single operation. The classifier and checker never stay loaded together or when idle. Reuse the existing hard deadline and native retirement pattern with a worker-generation identity. No take waits for a previous learn job or for retirement. New recording revokes a background learn job. If actual worker retirement has not been acknowledged, decline another worker request. A later-use check starts only after normal preparation, never during recording, and is separately bounded before single publication. Preserve all user engine/retention settings. Refuse before binding unless the qualifying profile covers this engine residency, including default retained ASR, polish still potentially bound at prepared result, and the brief overlap when Record preempts learning. Unknown profile or unmeasurable residency uses the original text. Use existing engine/take facts to the extent they prove the state. Otherwise qualify the worst live coexistence slice or refuse. No new memory watcher. Do not evict, pause, or warm speech/polish for Dictionary. Fail open on low-memory or unqualified combinations.

Proposed budgets for the pilot are an 800 ms absolute added wait for later use including binding, model load and decision, and a 2 s background learn budget. Require observed p95 below the caller limit on each qualified hardware/configuration slice, a separate bound for model cleanup, and no material regression for a no-match take. Require evidence with default speech retention and actual polish combinations. Where a combination fails, hold exposure and bring back either a faster tested design or a narrower pilot decision. The existing feature settings remain under the user's control. Ordinary requests never pause admission or evict existing engines. Asset installation, repair, update and removal use the existing ModelSwap pause and engine retirement. A failed swap makes no file change. The next take may reload its normal engines. Qualify one asset change with speech retained.

### 3b. Ownership

The accessibility service has exact node identity when the insertion pin is released. History only has saved text. Vocabulary owns learned state, candidates and transaction precedence. The session coordinator owns take validity and publication. A dedicated process isolates optional native failures from the production speech and polish owners. Putting both models into the polish service would tie this feature to its provider and engine choices and still require model residency arbitration. Reusing the existing binding/mutation authority avoids a separate installation mechanism.

## 4. Contract changes

| Boundary | Change |
|---|---|
| Live insertion | Attestation of exact editor and inserted span authorizes observation. Delivery success alone is insufficient. |
| Accessibility | One combined event-mask writer. Baseline, insertion demand and observation demand have independent owners. |
| Setting | Consent version, requested enabled state and current readiness are separate. Pending never grants observation. |
| Vocabulary | Learned pair and refusal are local. Manual and learned values have distinct consumers. Exact committed revisions are undoable. |
| Native worker | Request carries model generation and monotonic deadline. Owner consumes one terminal result. Revocation invalidates response authority independently of native release. |
| Publication | One optional bounded adjustment before reservation. Prior prepared text is the fallback authority. |

## 5. Lifecycle and async audit

| Producers and transitions | Required disposition |
|---|---|
| Bubble, Assist/side button, tile, notification, app | One coordinator and one live take. Only an attested external delivery can admit a watch. |
| Verified surrounding/node, trusted recovery, unverified, clipboard, no field, practice, History retry and debug insert | Only surrounding/node-verified paths can admit with exact range and current focus, including a commit independently rescued by genuine node readback. COMMIT_TRUSTED and every other route are ineligible. Synthetic UAT uses a debug-only test door with explicit origin, never release replay. |
| Same node edits, sibling/window changes, composing update, selection move, app clear/send, expiry | Admit only before expiry and on matching owner/token. Refuse ambiguous or pending edits. Discard captured content on loss or expiry. |
| New take, switch off, input restart, activity recreation, lock, service interrupt or process death | Revoke live work by generation. Recreated activity gains no eligible editor on its own. No observation recovery on restart. Committed rows survive. |
| User add/edit/import/Contacts, Undo/delete, conflicting learned save | Recheck current claim before insertion in the same transaction. Manual wins. An in-flight result cannot re-teach a removed or changed pair. |
| Download/status, missing assets, verify, model removal/update and native failure | Use verified assets for new jobs, revoke on model identity change. Ordinary dictation continues. Later retries use a fresh eligible opportunity. |
| Preparation answered, duplicate result, cancel or timeout | Accept one same-take result. Cancellation and existing arbiter keep their current meaning. Publish one last-good value when check cannot help. |
| Notice dismissed, expired, overtaken, clicked twice or after item changed | Dismiss keeps the word. Consume one successful Undo on the committed revision. Persistent removal remains available. |

## 6. Consumers and verification

| Consumer | Contract | Verification |
|---|---|---|
| Editor, History, rescue and clipboard | One consistent finalized value, baseline insertion/fallback if learning fails. | Actual editor buffer, History item and duplicate/clipboard control. |
| Dictionary, manual aliases, imports, export and Quick Add | Learned items identifiable, manual ownership preserved. Learned pairs never become unconditional aliases or export fields. | Upgrade and overlap fixture, existing round trip. |
| Cloud polish and on-device logs | Existing opted-in cloud inputs stay governed by existing disclosure. Learning edit text, pair, context and native prompt stay local and out of logs, automatic reports, export and cloud payload. Normal final text retains existing local detailed-log treatment. | Synthetic sentinel checked through provider and telemetry paths. |
| Recorder, keyboard and notice | Recorder priority and keyboard focus. Reachable Undo and screen reader announcement. | UI and real-phone video with keyboard. |
| Telemetry and Play | Data minimization, named outcomes, accurate consent and declaration. | Accepted store disclosure and actual wire receipts. |

## 7. Failure paths

| Origin | User view and data | Retry |
|---|---|---|
| Setup missing, model invalid or memory capability unavailable | Show reason in Dictionary. Keep ordinary dictation and saved state. | Verified model flow or next eligible take. |
| Uncertain, incomplete or refused edit | No save notice. Keep editor as written. | Later eligible edit or manual addition. |
| Judge/checker cancellation, deadline, late answer or death | No late save and no partial replacement. Ordinary prepared text lands. | Fresh eligible user action only. |
| Collision, stale Undo or failed write | Current committed state wins. Announce no save on refusal. Explain an actionable Undo failure. | Explicit Dictionary action. |
| Notice cannot draw | Learned row remains visible. Do not interrupt the editor or queue a popup behind the recorder. | Open Dictionary. |

## 8. Signals and telemetry

The UI consumes consent, requested toggle, current capability, download state, committed row and exact Undo receipt. A shown/pending setting is not an observation authorization. A hidden notice has no storage meaning.

Reuse settings.changed and model_delivery.terminal. Add these proposed events through the existing PostHog allowlist and per-key schema in main. The watch/save owner, publication owner and Dictionary transaction owner each emit only at their unique winning terminal. Bound and validate numeric values at their producers. Use received eligible terminals as denominators and expose process-loss gaps. Use closed outcomes and bounded elapsed milliseconds. Reuse the existing anonymous take ID only for same-take joining. No editor/window IDs, text hashes, word or context content, prompt, full exceptions or local paths.

| Event | Denominator and outcomes |
|---|---|
| dictionary.learning_terminal | Once per opted-in, exact-span-attested live external insertion. Include watch-admission bypass after attestation, no eligible edit, judge refusal, save, cancel and owned technical failure. Record closed reason and optional watch/evaluation time. No rows for settings off, trusted/unreadable, ambiguous, practice or replay writes. Count only emitted learning opportunities in this denominator. |
| dictionary.application_terminal | Once per enabled live take with a candidate match. Applied, unchanged, unavailable, timeout or cancelled, plus bounded wait. Match attempts are the denominator. Preserve existing dictation/insertion event semantics. |
| dictionary.entry_action | One Undo, Remove or Forget invocation with the terminal action and committed, stale or failed outcome. No linkage to historical text or pair identity. |

Report feature usage by build and confirmed test exclusions. Existing insert/completion and speed supply baseline regression measures. Undo/Remove are user actions and cannot count as a measured false-learn rate. Process loss can leave no observation row. No new journal, analytics job or watcher. Use existing Sentry policy for owned faults and strip messages. Normal abstention and recoverable fallback are not errors. Verify the actual synthetic wire arrival once, using the sanctioned development telemetry path and test install exclusions. [Telemetry owner](/Users/m4pro_sv/Developer/EnviousLabs/EnviousWispr-Android/.claude/knowledge/telemetry.md)

## 9. Fallback truth

The prior prepared text survives every absent or failed application. Only an attested verified insertion authorizes a watch. No lookup of History or clipboard as an observation fallback. A committed learned row and its revision determine UI and Undo. Unknown times, readiness and telemetry are absent.

## 10. Build slices after approval

Add one build-level availability setting in app/build.gradle.kts and consume it in the shared Dictionary readiness policy, before either runtime branch or UI exposure. The first two slices stay closed on ordinary entry points. An explicitly approved internal candidate enables the setting. A signed fix-forward can close it again while retaining all learned rows and refusals. No runtime flag service.

1. **Make the model path real.** Add the proposed Dictionary worker, typed interface and registration through the existing binding, deadline and verified-download owners. Prove tokenizer and logits equivalence and actual phone capacity before exposing controls. Match asset hash and runtime identity.
2. **Capture and save.** Add the receipt in InsertionAttempt/AccessibilityInsertionRunner, subscription and generation ownership through PasteAccessibilityService/EditorInputSession, and learned storage through CustomTermRepository/EnviousWisprDatabase. Keep the feature hidden while testing.
3. **Complete the flow.** Wire one optional step before publishPrepared advances to publishResult. Add Dictionary enablement, notice/Undo, storage states, localized disclosures, and telemetry schema/producers. Internal Play candidate only after all functions work.
4. **Qualify and release.** Existing review and protected-branch workflow, approved device acceptance, correct Play declaration and confirmed internal delivery. Public exposure follows safety, performance and policy evidence.

## 11. UAT and quality

**Early cross-app read proof.** Use the existing synthetic insertion path and a real keyboard on approved physical hardware. Before wiring automatic saves, start with WhatsApp, ChatGPT, Google app, Claude, Google Messages, Chrome, Telegram, Gmail and DuckDuckGo. Prove exact before/after text in the same named field and a completion signal tied to that edit. Only Google Messages and one Chrome textarea have the earlier emulator readback evidence. Gmail and real-phone completion still require qualification. This check needs no microphone or model success and precedes full-flow UAT.

**Wider sweep.** Work through one named editable field in each of the 27 telemetry-selected apps before the cross-app pilot. Keep the primary device and keyboard fixed for the sweep. Repeat on another keyboard or phone only for representative editor families or a demonstrated difference. Reuse the existing native two-field and composing-edit controls. Use approved test accounts and unsent synthetic drafts. Record app version, field, phone, Android version, keyboard and disposition for every app. Use the report's proposed fields as test setups. [Telemetry and 27-app test matrix](/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/11/20261120-084749-android-dictionary-uat-telemetry-137e/README.md)

An editor with unreliable readback or completion evidence keeps ordinary dictation and skips learning. Record its specific field as unsupported. List unavailable apps as blocked with the reason. Neither an emulator pass nor a failed test authorizes a general app-wide claim. Hold the cross-app pilot until WhatsApp and ChatGPT have positive physical read proof and whole-flow acceptance because they lead observed use. Bring a blocked or failing lead app back as a pilot-scope decision rather than quietly dropping it.

| Check | Existing fixture or route | Evidence and negative control |
|---|---|---|
| Observe only an eligible finished edit | Native two-field editor through existing debug insertion door, API 33 and current emulator | Compare actual inserted/edited buffers. Move from partial to finished, then type in the sibling. Removing source or composition checks must turn the applicable row red. Include one busy source-resolution overrun on emulator to prove discarding newer edits invalidates older evidence while normal recording stays responsive. |
| Save, Undo, migration and concurrency | Existing Room/repository migration fixtures and one targeted race | Old History/terms survive. One learned save and exact Undo. A late answer cannot re-add a removed pair or overwrite manual ownership. Hold a real competing manual import between checker approval and publication and check the original prepared output. The ordering mutant must fail. |
| Tokenizer and decisions | Android tokenization and both phone runtimes with pinned assets | Token IDs/masks match Mac on accented text, non-Latin and truncation. Measure probability/threshold agreement on held-out Mac and Android examples, including actual Android Parakeet mishearings, same-alias ordinary phrases and legitimate alternative names. Use separate tune and exam. No new automated approval of the named safety controls. Freeze wider quality tolerances before reading exam outcomes. |
| Real customer path | WhatsApp and ChatGPT on approved physical hardware. Representative Messages, Chrome and Gmail fields that pass readback, using approved test accounts. Include approved Samsung and lower-headroom supported hardware across the representative set | Capture normal spoken take or approved silent fixture, edit the known mishearing with real keyboard, verify save notice and row, dictate a different sentence, observe exact final editor text, Undo and repeat. Test Gboard and representative Samsung input, then scope claims to proven combinations. Never send a draft or use personal-device data. |
| Keyboard, layout and notice | Existing overlay/UI UAT | Input keeps focus, no keyboard dismissal, touch and screen reader Undo, contrast/large text, new take wins over notice, removal after timeout, default off, disabled/revoked permission. Record whole take. |
| Resilience and resources | Same physical build, same spoken inputs, baseline vs opt-in with no match and a match | Cold/warm waits, p50/p95, resident/private/file-backed memory with retained ASR and actual polish configurations. Use controlled Off/local/cloud route or offline cloud fallback. Hard timeout, worker death and rapid re-recording preserve last-good text once. Clamp unused cases at representative branches. |
| Telemetry and disclosure | Existing sanitizer tests and one development wire receipt | Synthetic sentinel absent from outgoing events/crash surfaces/provider learning context, event arrives once where expected with categories and elapsed time, no test install counted as a customer. Verify screen copy and Play review with actual candidate. |

New tests are product outcome tests except the telemetry contract and asset shape checks. Apply the representative-branch testing rule and reuse the existing fixtures. No new CI lane or synthetic timing mechanism. No hard-coded “sleep then assume learned.” Restore changed settings, permissions, drafts and profile state. Personal S26 access requires separate explicit permission. Use Wispr Eyes on approved devices and follow the established real-editor and silent-audio recipes. An emulator or standalone model pass cannot clear a physical or app-level gate. [Device-testing owner](/Users/m4pro_sv/Developer/EnviousLabs/EnviousWispr-Android/.claude/knowledge/device-testing.md)

## 12. Blast radius and rollback

Affected editor event handling, ongoing dictation publication, Room vocabulary, native bindings and model delivery, UX and disclosures. Disable both paths with a fix-forward build using the same readiness owner to withdraw exposure. Main risks are a wrong permanent lesson, stale Undo and added wait/memory. Opt-in and worker revocation provide runtime fallback. Off or holding exposure stops optional work while keeping saved data. Keep additive schema on fix-forward rollback. Roll back UI exposure and app behavior without attempting to downgrade or wipe a database.

## 13. Ship criteria

The 27-app matrix has recorded field-level dispositions. WhatsApp and ChatGPT pass the complete flow on qualified physical hardware before cross-app exposure. Learned correction helps the next sentence and the ordinary same-sound word stays intact. Undo remains exact. No material baseline latency or memory regression, no data loss on upgrade, no feature interference with the keyboard. Data boundary, live telemetry and Play review verified for the exact candidate. Otherwise retain internal evidence and hold public exposure.

## 14. Open decision

Approve the opt-in local pilot, the two-step checks, the bounded first scope and the optional download. Tokenizer parity, device headroom, quality, and Play review are execution gates. Return to product scope if the measured design cannot support the proposed combination.

## 15. Related

[Research plan](/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/11/20261119-233352-android-self-learning-dictionary-7353/plan.md) · [Review folder](/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/11/20261120-081152-android-self-learning-dictionary-gate2-77e1) · [Android workflow](/Users/m4pro_sv/Developer/EnviousLabs/EnviousWispr-Android/.claude/rules/workflow-process.md)

[First runtime build evidence](/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/11/20261120-085329-android-dictionary-runtime-build-3681/README.md)

[Galaxy S26 physical field readback in six apps](/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/11/20261120-091742-android-dictionary-personal-s26-preflight-9156/README.md)

## November 28 integration and retained speech check

When a user says a learned name again, the 800 ms deadline can expire and the original mishearing is delivered. The existing real-speech case reproduced this in the November 20 emulator runs. Reuse that case on a disposable lab phone, with its actual speech service still bound. The assertion and deadline stay the same. The Android testing rule that places cases in the fixture that can reach the state points to the existing Firebase model staging helper. Use it to stage the fixed inputs before the timed call. This check covers one reuse request. A release still needs quality and latency distributions and the complete learn, reuse and Undo flow in real editors.

**Shared S1 base, November 28.** A qualified phone that already has S1 currently needs its identical 484,219,808-byte model staged twice. The checker then loses track of the user's Remove and Repair actions on the shared copy. Use ModelManifest.s1 and ModelStorage's admitted copy, pinned to the training hash, and keep the four dictionary-only assets in the qualification folder. Recheck after a shared-model change and after startup recovery. Withdraw consent readiness for work using the old files, preserve the saved opt-in and learned entries, and permit reuse again after verified reinstallation. Use the existing ModelSwap gate, Firebase model staging and packaged checker cases. Cover the real remove/reinstall path on a disposable device. This follows the existing single-owner file mutation rule and the rule to test a supported user action with the simplest existing fixture.

A late startup read can race an explicit opt-out. A failed install can also leave a verified shared model in the existing rollback folder, which a later worker may restore before normal admission. A stale Ready state could resume watching after opt-out; a stale Missing state would strand saved corrections. Keep the existing request counter authoritative over startup preference reads. Notify on actual installed-folder changes in the model store, including rollback restoration, rather than every attempted swap. Reuse the existing rollback test to verify notification and the existing device consent fixture for an explicit choice made before restore. Keep inactive work out of the cold-start path.

The first enabled on-device migration suite showed that its version-11 fixture reopened with no 11→12 migration, although production supplies the migration. Keep the old-row assertions, register the actual migration when reopening the fixture and run the whole-chain case through version 12. This checks that an existing customer's History and terms survive the new database version, using the existing Room migration suite.

**Cold reuse UAT, November 28.** The actual Galaxy S26+ service proposed the right word but missed 800 ms; the following Google Messages dictation also missed it. The lab log measured roughly 0.17 s before JNI load and another 0.34 s before the base-model-ready message. Keep the original 800 ms deadline, the separate worker, and zero model work on a no-match take. Use the already built Android two-context probe to compare four and six decoding threads on the S26 Ultra in alternating order; preserve both decisions and measure model opening and decoding separately. If more threads buy no repeatable headroom, stop thread tuning and target the measured dominant cost.
