# Issue #771: a laid-out email reads "Hi Priya," and "Maya" (2026-12-29)

GitHub issue: `#771`. Tier: SMALL (one cleanup rule after polish). Status: APPROVED (founder 2026-12-29 chose the Android rule over an Android plus Mac change and over retraining EG-1).

## Preface: Lane + Hardware UAT declaration

**Lane:** Code

**PAR rows closed:** none. The same outcome ships on macOS as `EmailEnvelope` (external) for the sign-off name.

**Hardware UAT:** Y. With EG-1 Micro as the polish model and Casual mode off, dictate an email with a pause after "Hi Priya" that ends "Talk soon, Maya". The text box shows `Hi Priya,` on the first line and `Maya` on the last.

**Consolidation:** none. One new rule with one call site; it reuses the word lists `LetterShape` owns instead of adding a second copy.

## Preface — User Rubric

1. **Who:** Meera Patel answers a colleague's email on her phone between meetings, one-handed.
2. **Why:** "I want to say the email and send it, not fix the first and last line."
3. **How invoked:** the floating bubble, once per email. Nothing new to switch on.
4. **App:** Gmail, Outlook, Samsung Email; also a long message in WhatsApp or Slack.
5. **Natural input:** "Hi Priya. Yes, we're right on track. Talk soon, Maya." / "Good morning Marcus. The delivery is late. Best regards, Elena." / "Hi team. The office is closed Friday. Thanks, Sam." / "Hey, what's up?" / "Hi Dr. Smith, the results are in. Regards, John Smith Jr."
6. **Success:** she notices nothing and taps Send.
7. **Wrong, not broken:** a full stop that belongs there disappears, or a chat line gets an email comma.
8. **Power user hack:** switching Casual mode on to lose the last full stop, and speaking the greeting without a pause.
9. **Control:** none needed. It acts only on text the polish model already laid out as an email.

**Cross-persona check:** Marcus Weber dislikes rewrites of his words; no word changes, only a mark. Priya Ramachandran's one-line Slack messages have no email layout, so they stay as they are.

---

## 0. TL;DR

The speech engine writes a full stop after the greeting when the speaker pauses, and ends a take with one. S1-mini corrects both when it lays out an email; EG-1 Micro copies them. A pure rule after polish corrects the marks around the names of an email that is already laid out in lines.

## 1. Problem, measured 2026-12-29

On the Mac, with the shipped Parakeet Ultra files (hashes equal `ModelManifest`) through the app's own `TdtRecipe`, on 17 synthetic voice clips of one email:

- The transcript opened "Hi Priya." in 5 of 17 and ended "Maya." in 17 of 17. Adding silence after the name turned the comma into a full stop in 2 of 4 clips; the other 2 already had one.
- S1-mini with email context wrote `Hi Priya,` and `Maya` in all 17. EG-1 Micro kept the full stop in 5 of 5 greetings and 17 of 17 last lines. It also wrote the sign-off line as "Talk soon." when it heard a stop there.
- EG-1 Micro ran from its Q4_K_M file in llama.cpp, not the phone's MNN file.

## 2. Goals and non-goals

- G1. First line is only a greeting and who it greets, and ends in one full stop: the full stop becomes a comma.
- G2. Last line is only a name and the line before it is a sign-off: the full stop after the name goes.
- G3. That sign-off line ends in a full stop: it becomes a comma, because a name follows.
- G4. Every other text is returned unchanged.
- Non-goals: new line breaks, text with no email layout, languages other than English, the Mac app, retraining EG-1.

## 2.5 Grounding

1. **Producer to consumer:** `TdtRecipe` text, `DeterministicCleanup`, the model answer, `TextSafety.refusal`, `BritishSpelling`, `EmojiRestorer`, `CasualEnding`, then `PolishOutcome` over the binder to `TakePolishController`, which restores custom words and snippets and applies `CasualEnding` for the take. Local and cloud polish both pass the accepted branch of `PolishPipeline.run`, the only place a model answer becomes final text (`PolishService.run` is its one production caller with a model).
2. **Existing authority:** `LetterShape` owns the greeting and sign-off words. It decides S1-mini's email context and is measured, so its behaviour stays the same; its word lists become shared constants. No code corrects these marks today.
3. **Prior direction:** macOS drops the full stop after the sign-off name and writes a comma after the sign-off. Casual mode (#3737) owns the last full stop when it is on.
4. **Boundaries:** the rule runs in `:polish`, on text only. A take whose polish failed never reaches it.

## 3. Design

`EmailMarks` (proposed) in `cleanup/`, called in `PolishPipeline.run` after `EmojiRestorer` and before `CasualEnding`. It splits the text into lines, looks at the first line, the last line and the line before the last, and changes at most three marks. It fails open to the text it was given.

*This will live in `PolishPipeline` because every accepted model answer passes there; the alternative was the prompt or the model, but a prompt change needs a full quality exam and does not cover cloud models.*

Who a name is: words that start with a capital, titles and initials ("Dr.", "J.R."), and a closed list of group words for the greeting ("team", "all"). A lowercase name is not recognised and keeps its full stop: a miss leaves today's text, a wrong match would remove a mark the user wants.

## 4 to 9. Contract, lifecycle, consumers, failures, signals, fallbacks

- **Contract delta:** `PolishPipelineResult.text` for `MODEL_ACCEPTED` may differ from the model's answer in up to three marks. No type or binder change.
- **Lifecycle:** pure function, no state, no coroutine, no process change. Enumerated, none found.
- **Consumers:** `PolishService.run` (delivers it) and `PolishFallback` (passes no model, so the rule never runs). `CasualDelivery` sees a last line with no full stop, as it does today with S1-mini.
- **Failure:** an exception returns the text unchanged. Nothing is shown or stored.
- **Signals:** a spoken "period" or "full stop" at the end (`spokenFinalFullStop`) keeps the last full stop, the same as Casual mode.
- **Fallback:** the accepted model answer is the last good text.

## 10. File-by-file changes

- `app/src/main/java/com/envi/wispr/cleanup/EmailMarks.kt` (proposed): the rule.
- `app/src/main/java/com/envi/wispr/cleanup/PolishPipeline.kt`: one call.
- `app/src/main/java/com/envi/wispr/polish/LetterShape.kt`: the two word lists become constants.
- Tests: `EmailMarksTest` (proposed), two rows in `PolishPipelineTest`.
- `.claude/knowledge/polish-engines.md`: one line on the rule.

## 11. Testing

1. **Class:** product outcome. When a row fails, the user sees `Hi Priya.` or `Maya.` in an email, or loses a full stop from an ordinary message.
2. **Revert that turns it red:** removing the call in `PolishPipeline` fails the pipeline rows; removing any of the three edits fails its row in `EmailMarksTest`.
3. **Not tested:** the shipped MNN model in a unit test; the app run below covers it.

### 11.1 Hardware UAT spec

- **Subsystem:** limb (polish).
- **Recipe:** `wispr-eyes`, an email dictated from a clip with a pause after the name, EG-1 Micro selected, Casual mode off.
- **Expected observation:** the editor's own text opens `Hi Priya,` and ends `Maya`, while the local take log shows the transcript opened "Hi Priya.".
- **State to restore:** the selected polish model and Casual mode.

## 12. Blast radius and rollback

Text from an accepted polish answer only. Not touched: capture, speech, insertion, prompts, S1-mini's email decision. Rollback: revert the squash commit.

## 13. Ship criteria

**Target:** Pass if an EG-1 Micro answer that opens `Hi Priya.` and ends `Talk soon,` / `Maya.` is delivered as `Hi Priya,` and `Maya`, 0 other characters changed | Verify: `./gradlew :app:testDebugUnitTest --tests '*EmailMarksTest' --tests '*PolishPipelineTest'`

- [ ] An email dictated with a pause after the name lands as `Hi Priya,` and `Maya` with Casual mode off.
- [ ] A one-line chat message that starts with "Hi" is unchanged.

## 13b. Known limits

- Emails under 20 words with S1-mini get no email layout, so both full stops stay.
- A misheard sign-off ("Talks soon") is not recognised; the full stop after the name stays.
- A dictation added straight after the name on the same line continues without a full stop between them, as it does today after an S1-mini email.
- "Hi Priya period" with Spoken punctuation on also becomes `Hi Priya,`: the engine does not report where a spoken full stop stood in the middle of a take.
- Unrelated to this change: `DetectorFeedTest` failed once in a full suite run on 2026-12-29 ("feeder woke via unpark and emitted onStatus") and passed 5 of 5 alone.

## 15. Related

#771, #770, #528, PR #677, EnviousWispr#5556.
