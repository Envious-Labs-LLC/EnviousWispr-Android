# Text quality bundle: 2026-12-21

No GitHub issue yet. Tier: LARGE (Part B writes into other apps; A, C and D alone are SMALL). Status: APPROVED (founder, 2026-12-22, including the 20-word email rule in Part C).

Evidence folder (outside the repo): `artifact:enviouswispr/20261221-234526-text-quality-bundle-plan-b977`. Code read at `6be15f14` (Android) and macOS `origin/main` on 2026-12-21.

Consolidation: none. These are four independent text defects with four owners. They share a plan because the founder asked for them as one bundle, and they ship as four PRs.

## Preface: Lane + Hardware UAT declaration

**Lane:** Code

**PAR rows closed:** none closed outright. PAR-042 (number formatting) and PAR-044 (spoken punctuation) move from the macOS pin of 2026-10-02 to macOS as of 2026-12-21, for English. PAR-065 gains automatic email layout.

**Hardware UAT:** Y. On the S26, in Messages, WhatsApp and Gmail, with Casual mode on: the user dictates "see you at five", then "bring the charger", and the box reads "See you at five. Bring the charger". They dictate a short email with a greeting and "thanks, Alex", and it arrives laid out as an email. They say "this 40, 20, 10 percent" and get "40, 20, 10%".

## Preface — User Rubric

1. **Who is this user in this moment?** Meera, one-handed in Messages, sending two thoughts in a row while walking to the car. Thirty seconds ago she read a text; thirty seconds from now she wants it sent.
2. **Why would they want this?** "I talk in bursts. I don't want to go back and put the dots in."
3. **How would they invoke it?** They do not. They dictate again in the same box. Email layout happens because they spoke a greeting. Brackets are spoken on purpose.
4. **What app are they in?** Messages and WhatsApp (Meera, Frank), Gmail and Outlook (Diana, Elena), Slack, GitHub and Notion (Priya, Aaron), notes and documents (Marcus).
5. **What is their natural input?** "see you at five" then "bring the charger" · "hi Priya the client wants the revised numbers by Thursday can you send me the latest sheet when you get a minute thanks Diana" · "we tried 5, 10, 15 percent" · "send it to the team open paren urgent close paren" · "hey what's up".
6. **What does success feel like?** Two dictations read like one person typed them. The email needs no line breaks added by hand.
7. **What does wrong-not-broken look like?** "Hey," on its own line in a WhatsApp chat. Or a full stop added after a sentence they had already edited.
8. **What would a power user hack around this to get?** Turn Casual mode off before a long message, or switch the writing style to Email and back.
9. **What level of control would they want?** Casual mode and Spoken punctuation keep their own switches. Email layout gets Automatic, General (never) and Email (always).

### Cross-persona check

- **Meera, Frank:** gain most from Part B; must never see a chat split across lines. This is why Part C has a length rule.
- **Diana, Elena:** gain email layout with no setup.
- **Marcus:** wants minimal edits. He can pick General.
- **Priya, Aaron:** gain brackets, quotes and correct number lists. They opt in to Spoken punctuation.

---

## 0. TL;DR

Four independent text fixes, shipped as four small PRs. **A:** English cleanup catches up with macOS, including lists of numbers being added together. **B:** in Casual mode, the next dictation puts back the full stop the last one left off. **C:** email layout becomes automatic in every app for messages of 20 words or more. **D:** spoken brackets, quotes and symbols. Mid-sentence capitals and other-language rules are out (founder, 2026-12-21) and get their own plans. Evidence: the refreshed macOS test rows pass with 0 differences, and the S26 run above succeeds.

## 1. Problem

- **A.** Android turns "this 40, 20, 10 percent" into "this 70%". It also glues digits onto names: "seat 2 O'Neil" becomes "seat 20'Neil", and "3 o’clock" with a curly apostrophe becomes "30’clock". Run on 2026-12-21 against the current macOS rows through Android's compiled classes.
- **B.** Casual mode removes the last full stop. The next dictation then runs on: "See you at five Bring the charger". Read from code: `CasualEnding` returns only text, and nothing remembers the removed mark.
- **C.** Email layout exists but is a manual pick, off by default. With it off, the default polish model lays out 0 of 84 test emails. With it on, 66 of 84.
- **D.** "open paren urgent close paren" stays as words. 21 of 21 macOS symbol rows differ on Android.

## 2. Goals & non-goals

### 2.1 Goals

- G1. Every English cleanup row in the refreshed macOS corpus gives the macOS answer.
- G2. In Casual mode, a second dictation placed right after the first in the same field adds the missing full stop, a space and a capital.
- G3. When G2's conditions are not proven, the text is delivered exactly as today.
- G4. With no setup, a dictated English message of 20 or more words with a greeting or a sign-off is laid out as an email, in every app.
- G5. Shorter messages keep today's layout.
- G6. With Spoken punctuation on, the English symbol commands macOS has work on Android.

### 2.2 Non-goals

- Mid-sentence capitals. Android has no safe way yet to tell a name from an ordinary word.
- Other-language clock times, phone numbers and spoken punctuation.
- Email layout for own-key cloud polish, or with polish off. EG-1 Micro already asks for it.
- The macOS fixed-rule email formatter, `EmailEnvelope` (external), in macOS PR 5597. It is unmerged and below its own bar.
- Detecting which app is an email app. The founder chose every app.

## 2.5 Grounding brief

### 1. Producer → owner → consumer

**A and D.** Speech text enters `DeterministicCleanup.apply`. The structured stage uses `numberRun` (`cleanup/DeterministicCleanup.kt:184`) and `wordsToLong` (`:720`). `wordsToLong` has further callers in `ListMarkers.kt`, `SpokenIdentifiers.kt` and `StreetAddresses.kt`. The spoken punctuation block starts at `:296`, followed by `SpokenSlash.apply` at `:302`. Each stage passes `TextSafety.isDeterministicSafe` before it is kept. Output goes to local or cloud polish, or straight to delivery.

**B.** For a dictation being delivered, the final full stop is removed in two places, both in `TakePolishController`: the polished answer (`ui/TakePolishController.kt:382`) and the fallback (`:499`, through `finalizeCasualFallback`). Every other caller of `CasualEnding` (`PolishPipeline`, `PolishFallback`, recovered takes in `cleanup/DeterministicText.kt`) does not lead to this delivery path with Casual mode on. The result travels as `PreparedText` to `ui/DictationSessionCoordinator.kt:1188`, then `ui/SessionFinalizer.kt:408`, which copies a per-take value onto `ClipboardInsertionPolicy`. `AccessibilityInsertionRunner.requestInsertion` builds one `InsertionAttempt`. `InsertionAttempt.prepareAndWrite` reads the text around the caret, asks `InsertionText.smartPayloadPlan` for the payload, writes once, then judges.

**C.** `ProviderConfigurationRepository.decodeS1Control` (`:507`) → `PolishPolicy.LocalS1` → parcel to `:polish` → `PolishService.promptFor` → `S1PromptBuilder.buildUserPrompt` → `S1ControlSettings.controlLine`. `controlLine` has one other caller, a log line at `PolishService.kt:963`. The picker renders `S1Context.entries` (`ui/PolishLocalControls.kt:491`), with labels in `ui/PolishLadder.kt:435`.

### 2. Existing authority

- Number reading: `wordsToLong` and `numberRun`. Extended in place.
- Text composed against the field: `InsertionText`. The join composes there.
- "Was our text written?": `AccessibilityInsertionRules`. It stays the owner and gains one stricter check for a join (§3 B).
- Per-take values on the delivery policy: `snippetWordSpacing` is the precedent.
- Email decision: `PolishService` is the last place that sees both the whole cleaned text and the setting. New authority proposed: one pure rule it calls.
- Memory of the last delivery: none exists. New authority proposed.

### 3. Prior attempts and live direction

- Issue 413 pinned Android cleanup to macOS `214e5500`. A and D refresh that pin for English.
- Catalog, 2026-09-04: automatic choice is "a later upgrade over the pickers, not a replacement for them". C keeps the pickers.
- Founder, 2026-12-21: email layout in every app; the first update ships these four and does not wait for capitals.
- macOS shipped B on 2026-12-21 (`6f452a509`). Its design is ported with one change (§3 B).
- Catalog, 2026-10-05: spoken punctuation outside English needs a start word. D is English only.

### 4. Boundaries a naive design would miss

- **Process.** The last-delivery memory lives in the main process with the accessibility service. Service death clears it, and the next dictation is delivered as today.
- **Chrome web fields** return no surrounding text, so the join never fires there.
- **Two editor calls.** The join selects one space, then writes. Both go through the same input connection, in order. If the write never lands, one trailing space is left selected and no word is at risk.
- **Long dictations** are polished in parts, and each part builds its own prompt (`PolishService.kt:963-979`). A rule applied per part would miss a short closing part, so the email rule runs once, on the whole cleaned take, before the split.
- **Gmail reports its caret as 0/0**, so the ordinary check accepts new text anywhere in the field. That is too loose for a join.
- **A keyboard may hold a half-typed word.** The input connection writes over it. `EditorInputSession.onUpdateSelection` is told its bounds.
- **A blank right side may be a cut-off read.** Only the field's own text length proves the caret is at the end.
- **Stored picks.** All three style picks are saved together, so a stored "general" is usually not a choice (§3 C).

### 5. High-risk premises

| Premise | Evidence |
|---|---|
| Android can select text in another app's field through the input connection | The android-36 SDK class file, read with javap: `setSelection(int, int)` is public on the class already used for `commitText`; minSdk is 33 |
| Android's default polish file is the one tested | SHA-256 `3b41ebe2…` equals the entry in `ModelManifest.kt:106`. The NPU file `s1-mini-q4_0.gguf` was NOT tested |
| Email layout in every app splits short chats | 20 of 25 chat messages written for this test were split, including "Hey, what's up?" |
| A 20-word rule fixes that without losing emails | Same run: 0 of 25 chats split, 66 of 84 emails right (unchanged), 0 of 272 other texts wrongly split. The shortest tenth of the test emails has 22 words, so the set says little about emails of 12 to 19 words |
| Layout can change words | 27 of 112 takes the rule turned on differ by a word or two from layout off, mostly the spelling of a name. One lost its sign-off word "best" |
| Spoken symbols survive polish | 12 sentences through the default model: all brackets and quotes kept; one "&" became "and" |
| Selecting one space and writing over it works in real apps | NOT PROVEN. Part B starts with this test and stops if it fails (§11.1) |

## 3. Design

### A. English cleanup catches up

Port the macOS fixes made since the pin: number lists (macOS commit 65e3f40cc), digit hour before "o'clock" (8b763fb83), comma after a localhost port (bc562d47e), space before a leading-dot decimal (c44c038bb), and the spoken-link rows that differ today. A comma joins digits only as a thousands separator, and digit tokens obey the same order rules as number words. "100 and 5 dollars" stays $105.

The refresh showed one more gap in the same file, so it is part of A. With Spoken punctuation on, the recogniser's own marks beside a spoken command were left in ("things.: eggs., milk."), and "new line" left stray spaces. Android now follows the macOS rules for both.

The macOS fixtures are refreshed and the pin in `current-mac-reference.json` moves. The refreshed English rows are the specification.

Rejected: patching only the percent and dollar patterns. The adding-up happens in `wordsToLong`, which every number pattern shares.

### B. Casual mode joins back-to-back dictations

1. `TakePolishController` compares the text before and after `CasualEnding` in its two places and records the mark that was removed. The mark rides on `PreparedText` and then on `ClipboardInsertionPolicy`, as `snippetWordSpacing` does.
2. After a confirmed direct write (the COMMIT route, with a readable window), the runner keeps a `PendingFullStop` (proposed): the mark, the field, where the caret should be, the length of the last word, and a digest of the last 64 characters. It is in memory only and never holds the words. Every delivery attempt replaces or clears it.
3. The next dictation joins only if all of these hold: Casual mode is on; it is not a snippet; smart insertion is on; the route is COMMIT; the field is the same; nothing is selected and no half-typed word is held by the keyboard; the caret's exact position is known; the read is proven to reach the end of the field, with only blank space after the caret; the caret is within one character of where it was left; and the ending matches the digest and word length. Anything missing means today's insertion.
4. The payload is composed by `InsertionText` against the old text without its trailing space and with the mark restored. That gives the space and the capital with no new rule.
5. The write selects the one trailing space, if there is one, and commits ". Bring the charger " over it. Both calls sit behind one liveness check in one port method.
6. The write is judged by a stricter rule than an ordinary one. The attempt records the original text and the exact range being replaced, both from the input connection. It counts as landed only when a later read shows the payload at exactly that range with the text around it unchanged (one trimmed trailing space is allowed). A read that cannot show this is inconclusive. A join is never assumed to have landed, unlike an ordinary write into an unreadable field, and it is never sent twice.

An edit the user makes earlier in the draft does not cancel the join. The mark belongs to the last sentence, and that sentence is still theirs and still unfinished.

**Difference from macOS.** macOS selects the last word and retypes it, because replacing a space alone failed in its Messages app. Android writes through the input connection and does not paste, so it should not need to touch a word. The first build step proves or disproves this.

History, the clipboard and the PASTE route keep today's text. A joined take does not teach the dictionary, because its inserted text starts with a mark the user did not speak.

Rejected: leaving no trailing space in Casual mode. It needs no selection, but anyone who types after dictating would have to add the space.

### C. Automatic email layout

`S1Context` gains `AUTO` (proposed), shown as "Automatic", and it becomes the default. `PolishService` resolves it once per take, from the whole cleaned text and before the split, so only the two trained values ever reach the model or the log, and every part of the take uses the same value. The backend self-check is pinned to General, so existing speed and safety results stay valid. A pure rule, `LetterShape` (proposed), returns email when the text has 20 or more words and opens with a greeting or ends with a sign-off (optionally followed by up to three words, for a name). Otherwise it returns general. A take known to be in another language also returns general, because the rule reads English words. General and Email keep their present meaning.

**The 20-word rule narrows the founder's "every app" choice.** It applies in every app, but not to short messages. It needs his explicit yes at Gate 2.

**Existing users.** The pick is stored under a new key. A stored "email" stays Email. A stored "general" becomes Automatic, because changing Tone or Structure also saved "general" without the user choosing it. Anyone who wants no layout can pick General.

Rejected: choosing by app, which the founder declined; and requiring both a greeting and a sign-off, which loses 7 of the 66 correct emails and is not needed once the length rule is in.

### D. Spoken symbols

A new `SpokenSymbols` (proposed) ports the macOS English table and its spacing kinds (opens, closes, joins, spaced). It runs inside the existing Spoken punctuation switch and before the punctuation marks are written, as on macOS, so a spoken "comma" is still a word and is not mistaken for the engine's pause comma. The spaces that "comma", "slash" and "backslash" need around them are kept until those commands have run. A command after "a", "the", "my" and similar words stays as words ("use an asterisk"). It drops a single comma the speech engine writes at the pause beside a symbol. The switch's example text gains a bracket example.

## 3b. Ownership justification

*The last-delivery memory will live on `AccessibilityInsertionRunner` because it alone knows the field, the route and whether the write was confirmed. The alternative was `DictationSessionCoordinator`, but it never sees the caret, so it could not tell a sent message from an unsent one.*

*The email rule will be a pure function in `polish/`, called once by `PolishService`, because that is where the whole cleaned text and the setting meet. The alternatives were `S1PromptBuilder`, which sees only one part of a long take, and the settings snapshot taken when recording starts, when no words exist.*

## 4. Contract deltas

- `PreparedText` and `ClipboardInsertionPolicy`: gain the left-off mark and whether Casual mode was on. Absent means "today's behaviour".
- `EditorWrites`: gains one method that replaces a known single separator before the caret. `commit` is unchanged.
- `S1Context`: is now the user's pick, not the trained word. The trained word comes only from resolving the pick against a text.
- `S1ControlSettings.controlLine`: accepts only a resolved value, so an unresolved pick cannot compile into a prompt.
- `Verification`: gains the exact range of a join. Absent means an ordinary write, judged as today.
- `EditorInputSession`: also answers whether the keyboard holds a half-typed word.
- `CasualEnding`: unchanged.

## 5. End-to-end state and lifecycle audit

| Population | Answer |
|---|---|
| Events between two dictations that must cancel a join | Message sent (field empties: digest fails). Caret moved (position fails). Text edited (digest or word length fails). Another field (identity fails). Text selected (refused). Text after the caret, or a read not proven complete (refused). Half-typed word (refused). Service restarted (memory gone). A failed, pasted or unconfirmed delivery in between (memory cleared) |
| Ways a dictation reaches the field | COMMIT with a readable window (joins). COMMIT with no window, as in Chrome (no join). PASTE (no join). Clipboard only (no join, clears the memory). History "insert again" (no join, clears the memory) |
| Ways Casual mode is applied | Polished answer, fallback answer, recovered take. A recovered take is not inserted by this path, so it carries no mark |
| Stops in the middle of a join | Session changed before the calls: nothing sent, tick again. Session changed after the selection: one space stays selected. Deadline passed: judged as today |
| Prompts built per take | One for a short take, one per part for a long take, all with the value resolved once. Warm-up sends only the system prompt. The backend self-check (`PolishService.kt:926`) is pinned to General |
| Stored style values | Absent, "general", "email", unknown. Absent and unknown become Automatic |

## 6. Downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| Left-off mark | `DictationSessionCoordinator`, `SessionFinalizer`, `AccessibilityInsertionRunner` | Carry snippet spacing | Carry the mark the same way | Yes | Unit tests |
| Mark on the policy | `AppShell` History insert | Builds its own policy | No mark, no join | No | Unit test |
| Joined payload | `AccessibilityInsertionRules` judges | Accept the text anywhere when the caret is unknown | Accept a join only at its exact range | Yes | `InsertionAttemptTest` |
| Joined payload | Trust of an unreadable write | Reports it as delivered after 250 ms | Never for a join | Yes | `InsertionAttemptTest` |
| Joined payload | Dictionary edit watching | Watches inserted text | Not watched for a joined take | Yes | Unit test |
| `S1Context` as a pick | Picker, labels, parcel, stored value, control-line log | Two values | Three values; the log shows the resolved line | Yes | Unit tests |
| `S1ControlSettings.DEFAULT` | Backend self-check; device tests; `DictionaryPipelineBench` | General | Self-check and benchmark pinned to General | Yes | Unit tests |
| New number answers | Local and cloud polish, History | Receive the wrong total | Receive the list | No | Refreshed corpus |
| Symbols in text | Casual ending | Removes a final full stop | Unchanged; a final bracket is not a full stop | No | Unit test |

## 7. Failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| Join conditions not proven | Runner | `InsertionAttempt` | Today's text, no full stop | None | None needed |
| App ignores the selection | Target app | Join write | "See you at five . Bring the charger" (a stray space) | None | Found by the first build step; such an app fails Part B's gate |
| Write dropped after the selection, or a join that cannot be confirmed | Session change, or an unreadable field | Join write | Today's "copied, paste it yourself" message; the words are on the clipboard | History row as today | The user pastes |
| Email rule fires on a message that is not an email | `LetterShape` | Prompt builder | A long chat with its greeting on its own line | None | Pick General |
| Cleanup throws | `DeterministicCleanup` | Pipeline | Last good text | None | None |

No new sentence is shown to the user in any of these.

## 8. Caller-visible signals audit

- **Absence of a pending full stop** means "no join". It never means "nothing was delivered".
- **`changesDictatedText`** is true for a joined take, as for any seam repair.
- **`allowsTrimmedTrailingSpace`** keeps its meaning: the joined payload can still end with a space the app trims.
- **Stored style value "general"** changes meaning under the old key only: "not chosen".
- **Control-line log** shows the resolved value, so a phone log proves which layout ran. It contains no words.

## 9. Fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Join not proven | Existing smart payload | `InsertionText.smartPayloadPlan` | It is today's delivery | Always available | n/a | `InsertionAttempt` |
| Email rule cannot decide | General | `LetterShape` | It is today's default | Always available | n/a | Local polish |
| Unsafe cleanup result | Last good stage | `DeterministicCleanup` | Existing rule | `TextSafety` | Raw text | Pipeline |

## 10. File-by-file changes

All production paths are under `app/src/main/java/com/envi/wispr/`. Four PRs, each from `main`, in this order.

**PR A, English cleanup.** `cleanup/DeterministicCleanup.kt`, `cleanup/SpokenIdentifiers.kt`, `cleanup/StreetAddresses.kt`, `cleanup/NeutralLinks.kt`. Test resources under `app/src/test/resources/cleanup/` and `DeterministicMacParityTest`.

**PR B, Casual join.** `ui/TakePolishController.kt`, `ui/DictationSessionCoordinator.kt`, `ui/SessionFinalizer.kt`, `insertion/ClipboardInsertionPolicy.kt`, `insertion/InsertionText.kt`, `paste/InsertionAttempt.kt`, `paste/AccessibilityInsertionRunner.kt`, `paste/AccessibilityInsertionRules.kt`, `paste/EditorInputSession.kt`, `paste/PendingFullStop.kt` (proposed).

**PR C, automatic email.** `polish/S1ControlSettings.kt`, `polish/S1PromptBuilder.kt`, `polish/LetterShape.kt` (proposed), `polish/PolishService.kt`, `providers/ProviderConfigurationRepository.kt`, `ui/PolishLadder.kt`.

**PR D, spoken symbols.** `cleanup/SpokenSymbols.kt` (proposed), `cleanup/DeterministicCleanup.kt`, `cleanup/SpokenSlash.kt`, `ui/TranscriptionScreen.kt`.

A and D both edit `cleanup/DeterministicCleanup.kt`, so D starts after A merges. B and C are independent of the others.

## 11. Testing

1. **Class.** Product outcome for all but one row below: when one fails, the user sees a wrong number, a missing or misplaced full stop, a split chat, or a spoken command left as words.
2. **Reverts.** Named per row in §11.2.
3. **Not tested.** The polish model's wording on email text (measured in the trial, not pinned). Chrome web fields for Part B, where the join cannot fire.

### 11.1 Hardware UAT spec

- **Subsystem:** heart path (Part B), limb (A, C, D).
- **Recipe, first build step of Part B:** on the emulator, then the S26, select one trailing space through the input connection and commit ". Next" over it, in Messages, WhatsApp, Gmail, Slack and Samsung Notes. The oracle is the text read back from the field. If any of the first three fails, stop Part B and bring the founder the macOS design (select the last word) as a changed plan.
- **Recipe, Part B:** in each app, dictate twice in a row. Then repeat with, in between: message sent, the last word edited, the caret moved, a different chat opened, and a half-typed word left in the keyboard. The first gives a joined sentence; the other five give today's text.
- **Recipe, Part C:** one email of 20 or more words and one short chat message in Gmail and in WhatsApp. The oracle is the text in the field plus the resolved control line in the log. Run once on the NPU model, which the trial did not cover.
- **Recipe, A and D:** "this 40, 20, 10 percent" and "open paren urgent close paren".
- **Phone state to restore afterwards:** Casual mode, Spoken punctuation, writing style, polish model.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| Refreshed macOS corpus | Product outcome | A: every English row matches macOS | Restore the old `numberRun` |
| Join in `InsertionAttemptTest`, driven by its fake editor | Product outcome | B: the joined text lands, is judged as verified, and is written once | Skip the separator selection |
| A join in a field reporting caret 0/0: landed, dropped, and landed in the wrong place; and a cut-off read | Product outcome | B: only a join in the right place is reported as delivered | Judge the join as an ordinary insertion |
| Each cancelling event in §5 | Product outcome | B: no full stop in the wrong place | Remove the matching condition |
| `LetterShape` rows on both sides of 20 words | Product outcome | C: a short chat is never split | Drop the length rule |
| A split email whose actual final part has 4 to 19 words: a body sentence, then a sign-off | Product outcome | C: the final part receives Email and the delivered text lays out the sign-off | Resolve per part |
| Stored style values, old key and new | Product outcome | C: Email picks survive the update | Read only the new key |
| Prompt never contains the Automatic value | Harness contract | C: the model sees only trained words | Emit the pick directly |
| macOS symbol rows, including "(,)", "(urgent)" with pause commas, and a backslash after an angle bracket | Product outcome | D: brackets and quotes land with correct spacing | Run symbols after the punctuation marks |

## 12. Blast radius & rollback

- **Touched:** text cleanup, the local polish prompt, one setting, and the delivery path for Casual mode users only.
- **Not touched:** recording, speech recognition, model downloads, cloud polish, the PASTE route, History storage, the database, and AIDL method signatures.
- **Rollback:** revert the PR. Each stands alone. Reverting C leaves an unread stored value, and the old key still holds an older pick.

## 13. Ship criteria specific to THIS change

**Target:** Pass if the refreshed macOS English corpus has 0 differences, and in Messages, WhatsApp and Gmail on the S26 two back-to-back Casual dictations read as two punctuated sentences in 10 of 10 tries, with 0 wrong full stops across the five cancelling cases | Verify: `./gradlew :app:testDebugUnitTest --tests '*DeterministicMacParityTest' --tests '*InsertionAttemptTest'`

The phone half of the target is checked with the §11.1 recipe.

- [ ] A list of numbers stays a list.
- [ ] Two Casual dictations in a row read as two sentences.
- [ ] A dictated email of 20 or more words is laid out without changing a setting.
- [ ] "Hey, what's up?" stays on one line in WhatsApp.
- [ ] "Open paren urgent close paren" gives "(urgent)".

## 13b. Known limits

- Emails under 20 words keep today's layout. "Hi Priya, the build is green, you can merge now, thanks" stays on one line.
- About 1 in 5 test emails is still not laid out (66 of 84 right).
- Automatic layout covers S1-mini, the default polish. EG-1 Micro already lays out emails at any length. Own-key cloud polish and polish off do not.
- Email layout occasionally respells a name or changes a word, on 27 of 112 affected test takes. Without layout the model also misspells names.
- A long chat (20 or more words) with a greeting is laid out like an email.
- In a dictation long enough to be split, a final part of three words or fewer, such as "Thanks, Diana", keeps its original layout. The existing short-part safeguard (`PolishParts.kt:117`) stays. A short ending normally joins the part before it, so this is rare.
- The join does not work in web pages inside Chrome, or in apps that need the paste route.
- Edits made to a joined dictation do not teach the dictionary.
- 11 refreshed macOS inputs are left out of the corpus, each with its reason in `current-mac-reference.json`. (Before Part D it was 92.) Four are Swift format templates and two hold a lone combining accent, which speech cannot produce. A dictation of only "new line" or "new paragraph" keeps its words, where macOS writes nothing. After "period new line new paragraph." macOS leaves a second full stop that Android drops. In two, macOS loses the spoken line break before the recogniser's full stop, and Android keeps it.
- Android is deliberately better than macOS in two more places the code review found: "Option 1 new line .5" keeps its line break (macOS writes "1.5"), and "20 45 100 percent" stays a list (macOS writes "204-5100 percent"). Both still need fixing on macOS.
- Android is also deliberately better in some spoken-symbol cases the Part D review found. "Open quote I love that close quote" closes its quote, where macOS leaves "close quote" as words after "that", "this" or "the". "New line underscore total" keeps its line break, where macOS writes "new line_total". It also leaves everyday words alone that macOS turns into symbols ("the quote unquote expert", "close quotes by Friday", "plus sign up for it", "underscore.js"), and drops the full stop the engine writes at a pause just inside a bracket or quote. All of these still need fixing on macOS.
- "3 o'clock" now stays as the recogniser wrote it. It used to become "3:00". Spoken "three o'clock" still does.
- "I have a coupon and 20 percent off" loses its "and". It did before Part A, and macOS does the same. Tracked in #674.
- The macOS row "Escribe a juan.perez arroba gmail.com" needs the other-language rules and stays out of Part A.

## 14. Open questions

None. The founder accepted the 20-word rule at Gate 2 on 2026-12-22.

## 15. Related

Issue 413 (cleanup parity), issue 152 (style pickers), PAR-042, PAR-044, PAR-065. macOS 4632, 4991, 4635, 2049, 3738, 5556, 2655. Later plans: mid-sentence capitals; other-language rules.
