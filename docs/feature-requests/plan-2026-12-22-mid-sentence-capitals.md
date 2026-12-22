# No capital in the middle of a sentence: 2026-12-22

No GitHub issue (searched, none found). Tier: LARGE (the insertion path). Status: APPROVED (founder, 2026-12-22, Gate 2). Codex: PROCEED-AS-PLANNED, round 3.

Evidence folder (outside the repo): `artifact:enviouswispr-android/20261222-111438-mid-sentence-capitals-plan-bed0`. It holds scripts and counts only, never dictated text. Code read at main commit ebd48924. macOS and Windows read on 2026-12-22.

Consolidation: one small site. The dominant root is a missing rule, not a duplicated one: Smart insertion can add a capital and cannot remove one. Its one owner stays `InsertionText`. The only thing consolidated is "does this position start a sentence or a list item", which `BritishSpelling` already answers privately; it moves to one shared owner instead of being written a second time.

## Preface: Lane + Hardware UAT declaration

**Lane:** Code

**PAR rows closed:** none closed outright. PAR-079 (match capitalization to cursor context) gains its missing half: today Android can only add a capital, never remove one.

**Hardware UAT:** Y. With "and maybe" already typed in Messages, the user dictates "call me later" and the box reads "and maybe call me later". They dictate "Mark said yes" after "I think" and Mark keeps the capital. In this plan's scope the run is on the emulator only. A run on the S26 needs a new request from the founder.

## Preface — User Rubric

1. **Who is this user in this moment?** Meera, one-handed in Messages. She typed "and maybe", gave up on the keyboard, and pressed the microphone. In thirty seconds she wants it sent.
2. **Why would they want this?** "It keeps putting a capital in the middle of my sentence and I have to go back and fix it."
3. **How would they invoke it?** They do not. They dictate with the caret after some words.
4. **What app are they in?** Messages and WhatsApp (Meera, Frank), Gmail and Outlook (Diana, Elena), Slack, GitHub and Notion (Priya, Aaron), notes and documents (Marcus).
5. **What is their natural input?** "and maybe" + "call me later" · "I spoke with" + "Dr. Alvarez about the dosage" · "we should move this to" + "Kubernetes next sprint" · "Ich möchte" + "morgen früh anrufen" · "the meeting is on" + "Tuesday at four".
6. **What does success feel like?** Nothing. The sentence reads as if one person typed it.
7. **What does wrong-not-broken look like?** "I spoke with mark today". A name in lowercase is worse than a stray capital, so doubt keeps the capital.
8. **What would a power user hack around this to get?** Add the name to the Dictionary, or turn Smart insertion off.
9. **What level of control would they want?** The Smart insertion switch they already have. Its description already promises this ("Match spacing and capitalization to the text around your cursor"), so no new setting and no new words on screen.

### Cross-persona check

- **Meera, Frank:** gain most; short chat text; must never think about it.
- **Elena:** names of people and medicines matter most to her. She sets the rule "when unsure, keep the capital".
- **Priya, Aaron:** product names are often ordinary words (Slack, Linear, Rust). Some will be lowered unless they are in the Dictionary. Stated as a known limit.
- **Marcus:** wants minimal edits. This removes an edit the app itself introduced.
- **Diana:** neutral to positive.
- **The tension** is fixing more capitals (Meera) against never harming a name (Elena). Resolved for Elena: §3 step 5 uses a stricter bar for any word that can also be a name.

---

## 0. TL;DR

The speech engine and polish start every dictation with a capital. When the dictation continues a sentence, Smart insertion leaves that capital in place because it has only one casing rule, and that rule adds capitals. This plan adds the opposite rule for the 12 languages Windows covers. It lowers the first letter only when the text before the caret proves the sentence is continuing and an on-device check says the word is an ordinary one. Everything uncertain stays exactly as today. Two stacked PRs: the word data and the decision, then the wiring. Evidence: public test sentences per language, a hard test of names, and a real run in Messages on the emulator.

## 1. Problem

`InsertionText.capitalizeAtSentenceStart` returns early when the first letter is already a capital, and nothing else in `InsertionText` changes case. Field "and maybe", dictation "Call me later." gives "and maybe Call me later." Seen on the S26 during the UAT of [PR 676](https://github.com/Envious-Labs-LLC/EnviousWispr-Android/pull/676), and the reason mid-sentence capitals were left out of that bundle: Android had no safe way to tell a name from an ordinary word.

## 2. Goals & non-goals

### 2.1 Goals

- G1. A dictation that continues a sentence starts with a lowercase letter when its first word is an ordinary word.
- G2. These keep their capital: "I" and its short forms, acronyms and mixed-case words, words with digits, days and months in English, German nouns, polite forms in German and Swedish, Dictionary words, and names when there is doubt.
- G3. After a full stop, question mark, exclamation mark, line break, list marker, opening quote or opening bracket, or in an empty field, the text is delivered as today.
- G4. With Smart insertion off, for a snippet, or when the app does not report the text before the caret, the text is delivered as today.
- G5. The Casual mode join from PR 676 is unchanged.
- G6. English, German, French, Italian, Spanish, Portuguese, Dutch, Danish, Swedish, Finnish, Russian and Turkish. Any other or unrecognised language is delivered as today.
- G7. No insertion fails or is lost because of this. The only added wait is one existing retry turn (125 ms at most, ended early by the answer), and only when a capital may be lowered.

### 2.2 Non-goals

- Changing case anywhere but the first word of the dictation.
- Terminal apps, and languages beyond the 12 (macOS parked both, catalog decision `macos-cursor-insertion-parked-2026-10-16`).
- History "insert again" and rescued words. They keep today's text (§13b).
- Learning names from contacts. It would need a new permission.
- Changing what History or the clipboard fallback stores.

## 2.5 Grounding brief

### 1. Producer → owner → consumer

1. Polish or the fallback produces text with a leading capital. `TakePolishController` hands it back on an IO worker as `PreparedText` (`ui/TakePolishController.kt:454`).
2. `DictationSessionCoordinator.publishResult` builds a `Publication`, commits, then calls `SessionFinalizer.deliver` on the main thread.
3. `deliver` copies per-take values onto `ClipboardInsertionPolicy` (`ui/SessionFinalizer.kt:411`), then `PasteAccessibilityService.pasteWhenTargetReturns` calls `AccessibilityInsertionRunner.requestInsertion`, which builds one `InsertionAttempt`.
4. `InsertionAttempt.prepareAndWrite` runs on the main thread. It reads the text around the caret. This is the first and only point where the take's text and the real field text are both known.
5. `payloadFor` (`paste/InsertionAttempt.kt:620`) calls `InsertionText.smartPayloadPlan`. The payload is written once by COMMIT or PASTE, then judged against `Verification.insertedText`.

Every caller of the composer (`grep -rn "smartPayload" app/src/main`): `InsertionAttempt.payloadFor` for both routes, and `PendingFullStop.joinWith` for the Casual join. There is no third.

Both routes pass through `payloadFor`, so a decision taken there sees every ordinary insertion. The join does not pass through it.

### 2. Existing authority

- Casing at a seam: `InsertionText`. Extended.
- "Does this position start a sentence or a list item": `BritishSpelling.sentenceStart` already handles openers, line breaks and list markers, and is private. It becomes shared.
- Language of a text: `MlKitLanguageDetector` with `CleanupLanguagePolicy.resolve` and its 0.90 floor. Reused; the field text and the dictation read together use their own lower floor (§16).
- Per-take values on the delivery policy: `snippetWordSpacing` and `casual` are the precedents.
- Dictionary spellings frozen per take: `PreferenceStart.terms.userSpellings`.
- "Is this an ordinary word": none. `grep -rniE "hunspell|spell.?check" app/src/main` returns nothing relevant. New authority proposed.

### 3. Prior attempts and live direction

- Founder, 2026-12-21: mid-sentence capitals get their own plan. Founder, 2026-12-22 (Gate 1): all 12 languages, names protected, keep the capital when unsure.
- macOS lowers with Apple's name detector and spell checker, which Android does not have. Its rules for when to lower, and its guards, are the reference here.
- Windows had the same gap and closed it without Apple services on 2026-11-28 (PR 429): 12 open dictionaries plus a small context model. On 56,420 public test sentences it went from 7.4% to 93.9% right, with 0.92% wrongly lowered.
- Catalog decision `smart-insertion-dash-list-marker-keeps-case` (2026-12-21) binds: a typed "- " at a proven line start keeps the capital; a dash in mid-sentence does not.
- macOS #5560 and the repeated-word order (case is decided before the repeated word is removed) also bind.

### 4. Boundaries a naive design would miss

- **Main thread.** The seam is read on the main thread and `MlKitLanguageDetector` must never run there. The answer has to be asked for and collected.
- **One write.** An attempt writes once. The question must be settled before the write; nothing is corrected afterwards.
- **The field can change while waiting.** `InsertionAttempt` re-reads everything on each turn. An answer is valid only for the exact text it was asked about.
- **Focus can leave while waiting.** The same re-read covers it, as for any waiting turn today.
- **Casual join with a half-typed word.** `joinWith` can recognise the earlier take and still not join because the keyboard holds a word (`join != null && !composing()` in `InsertionAttempt`). The left text is then a finished sentence without its full stop, so the capital must stay.
- **Service death.** Nothing is stored. A pending question dies with the service.
- **Idle cost.** `architecture-rules.md` RULE: no-idle-cost. The detector and the model weights are released when the job ends. Word lists are memory-mapped files, not heap.
- **Late answers.** An answer that arrives after its attempt ended must do nothing.

### 5. High-risk premises

Measured on 2026-12-22. "Local sentences" are multilingual test sentences already on this Mac, cut at a random word; the Turkish ones turned out not to be Turkish and are excluded.

| Premise | Evidence |
|---|---|
| The language of a short continuation can be recognised | From the dictation alone, 47% of 2 to 3 word phrases reach the 0.90 floor correctly (emulator, ML Kit, 11 languages). With up to 64 characters of field text in front: 90%. All lengths: 68% becomes 94%, with 0.4% wrong. This is why the decision is made at the seam |
| ML Kit is fast enough | 9,094 calls took 3.25 s on the emulator, 0.4 ms each. Starting it cold on the S26: 17 to 22 ms (recorded in `MlKitLanguageDetector`). Not re-measured on the S26 |
| The Windows method carries over | A Python port on 12,832 cuts of the founder's own English dictations (kept on this Mac): 95.2% of stray capitals fixed, 0.75% of changes wrong, but only 8 of 34 names kept in the hard test |
| Names can be protected better without a hand-made list | Words the dictionary lists both with and without a capital (mark/Mark, 1,393 in English) get a stricter bar: 93.9% fixed, 0.71% of changes wrong, 26 of 34 names kept |
| It works beyond English | Whole chain on local sentences, 11 languages: 2,313 of 2,653 stray capitals fixed (79% to 95% by language), 16 wrong changes (0.69%). Samples are small (9 to 67 real capitals per language) |
| Turkish works | NOT PROVEN. No usable local sentences. PR 1 decides it on public test sentences, and Turkish stays off if it fails |
| The word lists fit | Exact word graphs for all 12: 16.8 MB on the phone, 11.8 MB compressed. With the context model: about 12.5 MB more to download and 18 MB more on the phone |
| The dictionaries may be shipped | All 12 were approved by the founder for the GPL v3 Windows app on 2026-12-01, with notices. Android is GPL v3 as well. The approval names Windows, so Gate 2 asks for Android. The context model used only attribution and share-alike sources |
| A short extra turn does not disturb the attempt | From code: `Tick.Waiting` already repeats the whole preparation, and the deadline (2,500 ms) is checked on each turn. Proven in PR 2 by test |

## 3. Design

The seam decides, off the main thread, and only when there is something to decide.

1. **Is a decision needed?** `InsertionText` gains `continuationSeam` (proposed). It answers null unless all of these hold: the caret is not inside a word (today's rule); the dictation starts with a letter, that letter is a capital, and the rest of the word has none (an opening `IJ` is let through for step 5 to judge); the nearest character left of the caret, skipping spaces and tabs only, is a letter, a digit, a comma, a semicolon, a colon or a dash; and that position is not a sentence or list start by the shared `SentenceStart` (proposed) rule. A null answer costs nothing and changes nothing.
2. **Ask once.** Before staging or writing, `InsertionAttempt` hands the seam (left text up to 64 characters, and the dictation) through its editor port to one background job owned by the runner. The turn ends with today's `Tick.Waiting`. The runner keeps its one queued retry, and the answer moves that retry earlier. An attempt never asks twice.
3. **The next turn decides.** It re-reads the field and composes from scratch. If the answer is there and the seam is the same as the one asked about, it is used. In every other case (no answer yet, the field changed or went away, the job failed) the question is closed and today's text is delivered. There is no new timer: the wait is one existing retry turn. The ask is skipped when less than two retry turns are left before the insertion deadline, so a field that comes back late is written at once, as today. The 125 ms covers waiting for the answer. A busy main thread or a slow app can add to it, as they can on any turn today.
4. **Language.** The job identifies two texts within the same wait: the field text plus the dictation, and the dictation alone. The first names the language, from a confidence of 0.50; below that, or when it is not one of the 12, keep the capital. The second can only object: when it is confident (the shared 0.90 floor) of another language, keep the capital. (§16 records why this changed during the build.)
5. **Word.** `ContinuationCasing` (proposed) applies the reference order and stops at the first "keep": mixed case or digits (only Dutch may read an opening `IJ` as one letter, and only when more letters follow it, as in `IJs`); a Dictionary or built-in spelling starting here (whole words, several words allowed); "I" and anything joined to it, English days and months; German and Swedish polite forms; not in the language's word list as a lowercase word; the context model. A word the dictionary also lists with a capital must pass the stricter bar (0.02 against 0.10). German nouns are not in the lowercase list, so they keep their capital at the word step; a form that is both noun and verb is left to the model.
6. **Lower.** Only the first letter, by the language's own rule (Turkish `I` to `ı` and `İ` to `i`, Dutch `IJ` to `ij`).
7. **Compose.** The lowered first word is applied to the dictation before repeated-word removal, so "the" + "The Review is ready" gives "the Review is ready". Spacing rules are untouched.

The Casual join is tried first, writes at once and never asks. If the earlier take was recognised but could not be joined, no question is asked either.

**Data.** `scripts/build-casing-assets.py` (proposed) expands each open dictionary, keeps lowercase forms, marks words that also exist with a capital, and writes one compact exact word graph per language. The script runs by hand, its inputs are pinned by SHA-256, and the output is committed. The context model file is the Windows one, uncompressed, same SHA-256. Its own cut-offs (0.30 to 0.43) are not used (§16).

**Rejected:**

- **Decide during polish, with the language already carried on the take.** No extra turn, but the field text is unknown there, so recognition of short phrases falls from 90% to 47%, and the context model loses the words to the left.
- **Android's own spell checker.** It differs by phone, is often off, and sends words to another app.
- **A spelling engine on the phone.** It would add a runtime and either parse the dictionary text for each take or keep it in memory. The word graph answers the same yes or no from a mapped file.
- **English only first.** Smaller, but the founder chose 12.
- **Lower everything except known names.** No list of names is complete, and a lowered name is the worse error.

## 3b. Ownership justification

*The question "may this capital be lowered?" will live on the insertion attempt, with its background job owned by the runner, because the attempt is the only place that sees the real text left of the caret at the moment of writing; the alternative was the polish hand-back, off the main thread with no extra turn, but the trade-off is losing the field text and with it half of the short dictations.*

*The answer will live in a separate `ContinuationCasing` limb because it is pure and testable without a phone; the alternative was more rules in `InsertionText`, but that would put file loading and a model behind a function that today cannot fail.*

## 4. Contract deltas

- `InsertionAttempt.Tick` is unchanged. `Tick.Waiting` can now also mean "one casing answer is due".
- `EditorWrites` gains one call, `askCasing` (proposed), and one read of its answer. The runner's implementation starts the job; the default does nothing, so fakes and other users keep today's behaviour.
- `InsertionText.smartPayloadPlan` gains an optional lowered first word. Absent means exactly today's result.
- `ClipboardInsertionPolicy` gains `continuationSpellings` (proposed): the Dictionary spellings frozen with the take. Null means "do not touch case", which is the default for every caller that does not set it. `SessionPreferencesSource` sets it when it freezes the take, so the existing copy in `deliver` carries it and `Publication` is unchanged. It holds the user's words and the built-in ones (`structuredTerms`).
- `CleanupLanguagePolicy` and `MlKitLanguageDetector` are unchanged and gain one caller.
- `BritishSpelling` uses the shared `SentenceStart`; its results are unchanged.

## 5. End-to-end state and lifecycle audit

| Population | Enumeration |
|---|---|
| States of the question in one attempt | not asked; asked; closed. The next turn always closes it, whatever it finds. No path asks again |
| The turn after the ask | it takes any answer already posted and closes the question. Same seam and an answer: use it. No answer, or a changed seam: today's text. Field not found or not focused: the answer is dropped, and the insertion keeps waiting as today with today's text |
| Endings while the job runs | the terminal branches through `finish` (verified, rejected, staging failed, expired); `abandon` (service interrupted) and `close` (service destroyed) through `finalizePending`. All of them use one cleanup step: drop the answer, remove the wake-up, signal the job to stop. A new request during a pending insertion is refused, as today, and leaves the attempt alone |
| Late answer | the runner compares the attempt it was asked for with the current one and drops it when they differ |
| Process death | enumerated, none found: no state outlives the attempt |
| Takes that never ask | snippet; Smart insertion off; History insert again; no readable field; sentence start; lowercase start; Casual join; password fields follow their existing rule and are not special here |
| Shared resources | one mapped word list for the take's language and one language's weights (at most 256 KB). Opened and released by the job itself |
| Threads | the seam and the composer on main; files opened on IO; language, word list and model off main; the job closes its own detector in `finally`, off main; the answer is posted to the main handler. The main thread never waits for the job to stop |

## 6. Downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| Casing ask | `AccessibilityInsertionRunner.scheduleRetry` | ignores a second request while a retry is queued | keeps one queued retry and lets the answer move it earlier | Yes | `InsertionAttemptTest`, emulator |
| Lowered payload | `AccessibilityInsertionRules.judge` and the window and node judges | compare the field with `Verification.insertedText` | unchanged; the record holds the lowered payload | No | `InsertionAttemptTest` |
| Lowered payload | dictionary edit watch (verified COMMIT only) | observes the inserted text for the take that is still registered | unchanged; watches what was really inserted. A newer take started during the wait means no watch, as today | No | `InsertionAttemptTest` |
| Lowered payload | clipboard staging on the PASTE route | stages the composed payload | unchanged | No | `InsertionAttemptTest` |
| Lowered payload | History row | uses the take's final text | unchanged; keeps the capital | No | review |
| Lowered payload | clipboard fallback after a failed PASTE | writes the original dictation back when it can prove it owns the clipboard; otherwise the staged text stays | unchanged; in the second case the lowered text stays | No | a refused PASTE with an unreadable clipboard |
| `continuationSpellings` | `SessionPreferencesSource.freeze`, then `SessionFinalizer.deliver` | freezes the clipboard policy; copies it with two per-take values | the freeze also sets the spellings; `deliver` carries them with no change | Yes, in the freeze | a frozen-preferences test, and one normal dictation in the UAT |
| `continuationSpellings` | the debug text insertion used by the emulator harness | builds the default policy | sets an empty list, so the harness exercises casing | Yes, debug build only | emulator |
| `continuationSpellings` | `AppShell` History insert and device tests | build their own policy | null, so unchanged | No | compile default |
| Attempt count | `InsertionOutcomeLine`, the emulator harness | `attempts=1` for a direct write | may read 2 for a continued sentence | No | emulator |
| `SentenceStart` | `BritishSpelling` | private copy | same results | Yes | existing British spelling tests |

## 7. Failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| Word list or model missing, or damaged | asset load | `ContinuationCasing` | today's capital | none | next take |
| Language unknown, unsupported or in conflict | detector | `ContinuationCasing` | today's capital | none | next take |
| No answer by the next turn | slow phone, cold start | `InsertionAttempt` | today's capital, one turn later | none | next take |
| The job throws | any | the runner | today's capital | none | next take |
| Field changed while waiting | user typed | `InsertionAttempt` | today's capital, composed against the new text | none | next take |
| Field returns just before the deadline | user switched app | `InsertionAttempt` | written at once with today's capital | none | next take |
| Dictionary could not be read for this take | storage | `SessionPreferencesSource` | today's capital | none | next take |
| Focus left while waiting | user switched app | `InsertionAttempt` | today's behaviour for a field that went away, with today's capital if it returns | none | existing turns until the deadline |
| Name lowered by mistake | model | user | "with mark"; they fix it by hand or add it to the Dictionary | none | not applicable |

No new message is shown to the user in any row.

## 8. Caller-visible signals audit

- **`continuationSpellings` null or empty.** Null: never change case. Empty: the list was read and holds nothing, and casing is on. A read that failed or timed out gives null, because its empty list would hide the user's protected words.
- **Attempts above 1.** Today it hints at a slow or late field. It now also occurs on a normal continued sentence. The new log line below tells them apart.
- **New log line:** `Continuation casing: lowered|kept reason=<token> lang=<code> ms=<n>`. Shape only, never a word (`kotlin-patterns.md` RULE: no-content-in-diagnostics).
- **Staleness.** An answer carries the seam it was asked about. Any difference makes it void.
- **`changesDictatedText`** becomes true when only the case changed. Its only reader is the composer itself.

## 9. Fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Any | the dictation as delivered today | the attempt's `text` | it is the text the take committed | nonblank, as today | not applicable | the composer |

## 10. File-by-file changes

**PR 1: word data and the decision. No behaviour change.**

- `scripts/build-casing-assets.py` (proposed): dictionaries in, word graphs out, with pinned input hashes.
- `app/src/main/assets/casing/` (proposed): 12 word graphs and the context model. The licence texts are in the app's own notices, where a user can read them.
- `app/build.gradle.kts`: store the new file types uncompressed so they can be mapped.
- `casing/WordGraph.kt` (proposed), `casing/ContextModel.kt` (proposed), `casing/ContinuationCasing.kt` (proposed), `casing/CasingResources.kt` (proposed).
- `text/SentenceStart.kt` (proposed), `cleanup/BritishSpelling.kt`.
- `scripts/generate-notices.py`, `app/src/main/assets/THIRD_PARTY_NOTICES.txt`, `THIRD-PARTY-NOTICES.txt`. These three files are their own small PR that merges first: the licence texts are about 1,450 lines.
- `scripts/eval/casing/` (proposed): the scoring script, a second copy of the model and the vectors made from it; tests and small fixtures.

**PR 2: the wiring, stacked on PR 1.**

- `insertion/InsertionText.kt`, `insertion/ClipboardInsertionPolicy.kt`.
- `paste/InsertionAttempt.kt`, `paste/AccessibilityInsertionRunner.kt`, `paste/PasteAccessibilityService.kt` (hands the runner its worker scope).
- `ui/SessionPreferencesSource.kt`: the frozen spellings.
- The debug build's `DebugInsertReceiver`.
- Release note and the PAR-079 row.
- Tests.

Estimate: about 600 production lines in PR 1 and 200 in PR 2.

## 11. Testing

1. **Class of every new test.** Product outcome: the user sees a stray capital, or a name in lowercase. Drift guard: the Kotlin model and lists give the same answers as the reference.
2. **What revert would turn it red?** Named per row below, and performed once per row.
3. **Not tested, and why.** Dictation accuracy itself. Every app on the market: the seam is the same text API in all of them. The S26, until the founder asks.

### 11.1 Hardware UAT spec

- **Subsystem:** heart path.
- **Recipe:** `device-testing.md` FACT: the-insertion-uat-matrix, on the emulator, with injected speech and with inserted text. New rows are added there.
- **Expected observation:** the editor's whole text, read back, against a literal.
  - Messages: "and maybe" + "Call me later." reads "and maybe call me later." This row is a normal spoken take, so it proves the setting travels with a real dictation. The run records which route (COMMIT or PASTE) each app used.
  - Messages: "I think" + "Mark said yes." keeps "Mark".
  - Messages: "See you at five." + "Call me later." keeps the capital. So do a new line, "- " and "1. ".
  - Messages, Casual mode on, two dictations in a row: the full stop and the capital, as in PR 676.
  - Chrome text area and Gmail draft: the first case. Chrome is where the field text comes from the node.
  - German in Messages: "Ich möchte" + "Morgen früh anrufen." is lowered; "Das ist das" + "Haus am See." is not.
  - Smart insertion off: the first case keeps the capital.
- **Timing:** the log line's `ms`, 20 takes, first one cold. Emulator numbers are not speed evidence for the S26, and the result will say so.
- **State to restore afterwards:** Smart insertion, Casual mode, drafts, emulator microphone.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| Seam table: about 40 rows of left text and dictation | Product outcome | G1, G3 and the list, quote and dash cases | remove the `SentenceStart` check |
| Guard table: rows modelled on the 24 Windows rows, two confident languages that disagree, and English names | Product outcome | G2, G6 | remove any one guard |
| Hard name test, 34 rows | Product outcome | names kept at or above 26 | set the stricter bar equal to the normal one |
| Model parity, 164 vectors from the reference | Drift guard | same score to 0.00001 | change one hash constant |
| Word graph against its source list, sampled per language | Drift guard | the lists are exact | drop the last arc flag |
| Attempt: answer in time, late, never, for a changed field, after the attempt ended | Product outcome | G7, and one write only | wait again when there is no answer; remove the seam comparison |
| Attempt: the first retry finds no field; an answer that arrives later changes nothing when the same field returns | Product outcome | G7 | keep the answer past that turn |
| Attempt: a field that returns with little time left still gets one write | Product outcome | G7 | remove the deadline check before the ask |
| Attempt: a late pin that lost focus, and a Samsung Notes connection that ended, when the answer arrives | Product outcome | nothing is written to the wrong place; no PASTE for Notes | compose without the fresh read |
| Attempt: a verified lowered COMMIT gives the edit watch the inserted text | Drift guard | learning sees what is on screen | pass the original text |
| A newer take registers while the first waits for casing: the first lands once and starts no edit watch | Drift guard | learning never watches the wrong take | drop the registered-take check |
| Attempt: Casual join, and a recognised take that could not join: no ask in either | Product outcome | G5 | ask before the join |
| Frozen preferences: read, empty, failed and timed-out Dictionary | Product outcome | Dictionary words are never silently missing | copy the list without its read state |
| Snippet, switch off, unreadable field, History | Product outcome | G4 | default the spellings to empty |
| Per-language score on public test sentences (script, not in CI) | Harness contract | the release bar in §13 | not applicable |

**Files to download for the last row, with the founder's approval:** the Universal Dependencies r2.15 test files for the 12 languages from `github.com/UniversalDependencies`, 33 MB in total. They are used on this Mac to score only and are never shipped or committed. Two of them (Italian, Russian) carry noncommercial licences; they are listed so the founder can refuse them.

## 12. Blast radius & rollback

- **Touched:** the payload composer, the insertion attempt and its runner, the delivery policy, a shared sentence-start rule, assets and notices.
- **Not touched:** recording, speech, polish, History, the clipboard, permissions, the engine processes, settings screens, the Casual join, the judges that decide whether text landed.
- **Worst case:** a defect in the extra turn could delay or lose an insertion. It is bounded by asking once, by skipping the ask near the deadline, and by the existing 2,500 ms deadline, after which the words are on the clipboard as today.
- **Rollback:** revert PR 2. PR 1 is then unused data. The user can also turn Smart insertion off.
- **Size:** about 12.5 MB more to download and 18 MB more on the phone.

## 13. Ship criteria specific to THIS change

**Target:** on the public test sentences, each shipped language fixes at least 80% of stray capitals with at most 1.5% of its changes wrong, German nouns wrongly lowered at most 0.5%, and at least 26 of 34 names kept in the hard test | Verify: `python3 scripts/eval/casing/score.py` (proposed), result in §16

- [ ] "and maybe" + "call me later" reads "and maybe call me later" in Messages, Gmail and Chrome on the emulator.
- [ ] A name, "I", a day, an acronym and a Dictionary word keep their capital there.
- [ ] Casual mode's two-dictation join is unchanged.
- [ ] A language that misses the target stays off, and the founder is told which one before release.

## 13b. Known limits

- Product names that are also ordinary words (Slack, Linear, Rust, Ruby, Notion) are lowered unless they are in the Dictionary. macOS has the same limit.
- Some names that are also ordinary words (Hope, Lily) can be lowered. The hard test keeps 27 of 34.
- History "insert again" and rescued words keep their capital.
- Apps that do not report the text before the caret keep the capital.
- About 1 in 12 very short continuations (three words typed, three dictated) stay as today because the language is not certain. With them, about 74% of stray capitals are fixed in Portuguese and 77% in Danish; the other languages stay above 80%.
- Norwegian is often recognised as Swedish (174 of 215 local phrases, which were machine-made). Both write ordinary words in lowercase, so most results are still right, but no Norwegian word list was used to get there.
- After a Casual dictation whose join is refused because the user moved the caret, edited the text or dictated somewhere else in between, the next dictation can now start in lowercase with no full stop before it.
- S26 speed is not measured until the founder allows a phone run.

## 14. Open questions

None for the design. At Gate 2 the founder is asked for: the plan, reuse of the 12 dictionaries and the context model on Android, about 12.5 MB more download, and the 33 MB test download.

## 15. Related

PAR-079. [PR 676](https://github.com/Envious-Labs-LLC/EnviousWispr-Android/pull/676) (Casual join). `plan-2026-12-21-text-quality-bundle.md` (this was its first non-goal). macOS issue 1922 (European casing) and #5560 (dash list marker). Windows PR 429. Catalog feature `smart-insertion`.

## 16. What changed while building PR 1 (2026-12-22)

Measured on the approved public sentences, split in two halves. Every choice below was made on the tuning half; the other half was kept for the final score. (A 300-seam-per-language smoke run of the device test read the start of the final half before the language rule changed. No number was chosen on it.)

1. **One stricter cut-off for the context model: 0.10 for every language**, instead of the 0.30 to 0.43 in the Windows file. With those, Italian, Portuguese, Dutch and German nouns missed the target (1.54% to 2.13% wrong; nouns 1.15%). The Italian and Russian files are noncommercial and were not used for this choice.
2. **The field text and the dictation together name the language, from 0.50.** The planned rule lost 13% to 15% of Danish and Portuguese seams. The new one is right more often in every language and wrong less often overall. On very short phrases it fixes 84.7% instead of 78.8%, with the same share of wrong changes (0.67% against 0.66%).
3. **Dutch "ij".** The dictionary stores it as one letter, so "mijn" and "zijn" were unknown. The builder now writes two letters, and ignores the capital copies it lists of nearly every "ij" word.
4. **German "Arbeiten gehen" stays as today.** Windows lowers it. With the stricter cut-off a word that is also a noun needs more certainty.

**Final score, held-out half, the app's own code on the Android 16 emulator, 47,573 seams. All 12 languages pass and ship. The hard name test keeps 27 of 34.**

| Language | Stray capitals fixed | Changes that were wrong |
|---|---|---|
| Danish | 89.2% | 0.51% |
| Dutch | 89.7% | 0.99% |
| English | 87.9% | 0.75% |
| Finnish | 85.7% | 0.34% |
| French | 90.8% | 0.69% |
| German | 86.2% | 0.29% (nouns 0.32%) |
| Italian | 92.9% | 1.01% |
| Portuguese | 82.9% | 1.22% |
| Russian | 85.6% | 0.68% |
| Spanish | 88.6% | 0.65% |
| Swedish | 95.7% | 0.21% |
| Turkish | 86.8% | 0.62% |

## 17. What changed while building PR 2 (2026-12-22)

1. **No release note in this PR.** `ReleaseNotesTest` ties the newest note to the shipped version, so the note is written when the next version is prepared. Its text is in the PR description.
2. **The log line says whether the answer was in time:** `Continuation casing: lowered|kept reason=<token> lang=<code> ms=<n> in_time=<true|false>`. Without `in_time`, a late answer reads like a change the user saw.
3. **A line that starts with a long dash is a list item**, like one that starts with a hyphen. The shared rule did not know the two long dashes; British spelling follows it too.
4. **German "Morgen früh" keeps its capital** on the emulator, where §11.1 expected it lowered. "Morgen" is also a noun, and the stricter cut-off of §16 leaves those alone. "Später nach Hause" takes its place in the check.
5. **A Casual take that may still owe its full stop is not asked about either.** That is so when the field cannot be read, when the last take was pasted, when it could not be confirmed, and when it did not land at the end of the text. The full stop cannot be put back there (as before), so the capital is the only sign of a new sentence.
6. **An answer that came in time still counts when the field is gone for one turn and comes back unchanged.** §3 step 3 delivers today's text there. The text left of the caret and the dictation are the ones the question was asked about, so the answer is still right, and dropping it would put the stray capital back.
