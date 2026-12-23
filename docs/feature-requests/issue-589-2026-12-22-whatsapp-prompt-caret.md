# Issue #589 — WhatsApp: a correction is not learned right after the box was emptied — 2026-12-22

GitHub issue: `#589`. Tier: LARGE (insertion path). Status: APPROVED.

## Preface — Lane + Hardware UAT declaration

**Lane:** Code

**PAR rows closed:** none

**Hardware UAT:** Y. On the S26, the user empties WhatsApp's box, dictates within 2 seconds, fixes a word, and
the fix can be learned. Today the take is inserted but never watched.

## Preface — User Rubric

1. **Who:** Diana Foster, replying in WhatsApp; she just sent (or cleared) a message and dictates the next one.
2. **Why:** "I fixed that name once, why does it still get it wrong?"
3. **Invoke:** her normal take; nothing new to do.
4. **App:** WhatsApp. Other apps only reach the changed rule if their node text sits beside an empty input connection.
5. **Input:** "Can you ping Saoirse about Thursday", "Running ten minutes late", "Send me the Nguyen deck",
   "Yes, Kairav is in", "Call you after standup".
6. **Success:** she notices nothing; the corrected name is right next time.
7. **Wrong-not-broken:** learning works only if she pauses a few seconds, so it looks random.
8. **Workaround:** leave the chat and reopen it, or add the word by hand in Dictionary.
9. **Control:** unchanged. The Self-Learning Dictionary switch stays the only control, off by default.

**Cross-persona:** Priya, Marcus, Aaron, Meera and Frank get the same fix with no new surface. Dr. Vasquez: nothing
new is read or sent; the watch reads the same field it already reads when the switch is on. No disagreement.

## 0. TL;DR

For a few seconds after WhatsApp's box is emptied, its node shows the "Message" prompt **with** a caret.
`placeholderOf` accepts a prompt only with no caret, so the prompt is read as a draft, `windowObservation`
refuses, and the take is not watched. Fix: stop requiring a caret-less node. The proofs that remain (empty input
connection before the write; after it, the node declaring the old text as its hint) are the ones that separate a
prompt from a draft. Proof: unit tests plus a timed S26 run.

## 1. Problem

S26, build 399, 2026-12-22, silent audio, own chat. Gap = delete key to `insertion api=`.

| Take | Gap | Watch |
|---|---|---|
| no emptying | none | watched |
| emptied | 2.18 to 2.23 s | refused |
| emptied | 1.43 to 1.47 s | refused |
| emptied | 1.71 to 1.74 s | refused |
| emptied | 3.70 to 3.72 s | refused |
| emptied, earlier run | 6 s or more | watched |

Every refusal: `window_does_not_cover_field nodeChars=7 nodeCaret=true hintFlag=false beforeStart=true
beforeChars=0+0+0 afterStart=true afterChars=39`. Every insertion was `outcome=VERIFIED`.

## 2. Goals & non-goals

### 2.1 Goals
- A take landing under 2 s and at about 4 s after emptying is watched.
- A real draft is still never treated as empty.
- Delivery (what is inserted and how it is verified) is unchanged.

### 2.2 Non-goals
- No delay, retry or WhatsApp-specific package check.
- No change to smart insertion, casing, the full-stop join or the paste route.
- The take-start pinning miss seen once under an adb-launched screen is not part of this.

## 2.5 Grounding brief

1. **Trace.** `prepareAndWrite` (`app/src/main/java/com/envi/wispr/paste/InsertionAttempt.kt:301`) calls
   `placeholderOf(target.read, target.selection, window)`; `writeCommit` (`:345`) stores it as
   `placeholderText`; `judge` (`:488-496`) builds the observation through `windowObservation` and then
   `nodeConfirmsPlaceholder` (`:550-555`). `grep -rn "placeholderOf\|placeholderText" app/src/main` finds only
   those lines and `AccessibilityInsertionRules.kt`. The observation feeds the Dictionary edit watch only.
2. **Existing authority.** `AccessibilityInsertionRules.placeholderOf` already owns "is this node text only a
   prompt". No new owner.
3. **Prior attempts.** PR #588 review rounds settled the after-write proof (node declares the text as its hint)
   after rejecting weaker ones. The caret-less condition rests on "real text always reports a caret", which shows
   that text implies a caret, not that a caret implies text. PR #591 added the counts line. That decision stands
   except for the caret condition.
4. **Boundaries.** Runs in the accessibility service on the take's own tick. No new process, thread, state or
   persistence. A dead node after the write already refuses (`node_unreadable_after_write`).
5. **Premises.** Caret present and connection empty: the trace in §1. WhatsApp declares "Message" as its hint
   after a write: the watched no-emptying control goes through that check today. That it also does so after
   emptying is not yet observed; the S26 run in §11.1 decides it.

## 3. Design

In `placeholderOf`, drop the `selection != null` refusal and the now-unused `selection` parameter, and rewrite its
KDoc. A prompt is then: unflagged, non-empty node text while the input connection, read at the same write, reports
an empty document from its start. It still only lets an observation start, and the observation is kept only if the
node afterwards holds what the connection read and declares the old text as its hint.

This is the source of the refusal, not a catch added later.

Rejected:
- Accept a caret only at position 0: the trace does not record the position, and position adds no proof the hint
  check does not already give.
- Wait and re-read the node until the caret goes: adds latency to insertion for a learning limb.
- Special-case WhatsApp's package or the word "Message": translated per language.

**Consolidation:** none. One condition is removed from the one existing owner; no logic is moved or merged.

**What still refuses a draft, both proofs kept.**
- *Stale node text* (the node still holds the just-deleted draft while the connection is already empty): a
  placeholder is set, and after the write either the node still shows the draft (`node_disagrees_after_write`) or
  it shows the new words and declares "Message", not the draft, as its hint (`placeholder_not_declared_hint`).
- *Connection wrongly empty over real text:* the node afterwards holds more than the connection read
  (`node_disagrees_after_write`), or declares no matching hint.

**Other apps newly watched.** Only one whose node shows unflagged text with a caret beside an empty connection and
then declares that same text as its hint, which is a prompt by the app's own account. No trace of another such app
found in `.claude/knowledge/`, `docs/internal/` or `docs/feature-requests/`.

**Who reads the value.** `placeholderText` is read only by `judge`'s observation branch and `windowObservation`.
`attempt.observation` is read only by `AccessibilityInsertionRunner.kt:284`, for the Dictionary edit watch. The
payload is composed from the connection window (`InsertionAttempt.kt:302`), not this value: delivery and casing do
not change. In the refused takes the composer saw an empty field (`beforeChars=0+0+0`), and `continuationSeam`
returns null for empty text, so no lowercase "the" and no leading space (`afterChars=39`, as in the control).

**The changed test and comment.** `InsertionAttemptTest.kt:252` asserts that a caret on the node refuses the
prompt. That is the defect, so it now asserts the prompt is accepted. The KDoc above `placeholderOf` stops saying
"no caret at all" marks a prompt.

## 3b. Ownership justification

Not placement-affecting: the rule stays where it lives.

## 4. Contract deltas

`placeholderOf(read, window)`: returns the node text when the connection proves the field empty, whether or not the
node reports a caret. Callers must still treat it as unproved until the after-write hint check.
`Verification.placeholderText`: same meaning, set in more cases.

## 5. End-to-end state and lifecycle audit

- **Take states** (waiting, written, verified, expired): placeholder is computed before the single write and read
  after `VERIFIED`; no new state.
- **Join path** (`InsertionAttempt.kt:298-299`): passes `placeholder = null`; enumerated, unchanged.
- **Paste route:** never calls `placeholderOf`; enumerated, unchanged.
- **Window MISS rescued by the node** (`rescueCommitMissWithNode`): uses `nodeObservation`, not the placeholder;
  enumerated, unchanged.
- **Stale connection (Chrome web inputs):** an empty-looking connection over a real draft now sets a placeholder;
  the hint check refuses it (a draft is not its field's hint). Same outcome as today, different reason string.

## 6. Downstream consumer matrix

| Contract delta | Consumer | Current | Required | Code change? | Verified by |
|---|---|---|---|---|---|
| set with a caret | `windowObservation` | refuses the prompt as a draft | judges against empty | no | new unit test, S26 |
| set with a caret | `nodeConfirmsPlaceholder` | not reached | refuses anything not declared as hint | no | existing and new tests |
| signature | `InsertionAttempt.prepareAndWrite` | passes selection | does not | yes | compile |
| signature | `InsertionAttemptTest` | asserts caret refuses | asserts caret accepted | yes | the test |

`Verification.selection` still carries the node caret; `windowObservation` already replaces it with null on the
placeholder path, and the delivery judge does not read `placeholderText`.

## 7. Failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| node unreadable after write | app | `judge` | text inserted, nothing learned | none | no |
| node never declares the hint | app | `judge` | same | none | no |
| draft the connection misses | stale connection | `judge` | same | none | no |

## 8. Caller-visible signals audit

`placeholderText` non-null means "judge the observation against an empty field". A refusal line that today reads
`window_does_not_cover_field` for a connection-empty field will read `placeholder_not_declared_hint` or
`node_disagrees_after_write`. Both are log-only.

## 9. Fallback source-of-truth audit

not present in this change: no fallback is added.

## 10. File-by-file changes

- `app/src/main/java/com/envi/wispr/paste/AccessibilityInsertionRules.kt`: `placeholderOf` and its KDoc.
- `app/src/main/java/com/envi/wispr/paste/InsertionAttempt.kt`: the one call.
- `app/src/test/java/com/envi/wispr/paste/InsertionAttemptTest.kt`: fake editor gains a caret for the prompt;
  tests below.

## 11. Testing

1. The new tests are product outcome: when they fail, the user's correction after emptying the box is not learned,
   or old draft text is treated as part of what they dictated.
2. Restoring the `selection != null` refusal turns the first red. Removing the hint check turns the stale-draft
   test red; removing the node-agreement check turns the wrong-connection test red.
3. Not tested: how long WhatsApp keeps the caret; it no longer matters to the rule.

### 11.1 Hardware UAT spec

- **Subsystem:** limb (learning watch) on the heart path's write.
- **Recipe:** the timed silent run used for the trace (run folder `ew-android-589-phone-run`,
  `589-timed-run.py`), on the Play internal build carrying the fix, with a phone turn from oversight.
- **Expected:** `Watching edits` on the no-emptying control, two takes under 2 s and one at about 4 s; each take
  `outcome=VERIFIED`. Any `placeholder_not_declared_hint` there fails the change.
- **Editor text:** every take, the clear-then-dictate one included, must print `EDITOR_MATCH` and `outcome=VERIFIED`. A mismatch fails the run even when
  insertion reports `VERIFIED` (the trace script tolerated it; the acceptance script must not).
- **Customer order:** one more take that empties the draft first and then starts dictation in the same chat at
  once; record the delete-to-insertion gap.
- **To the judge:** on that take, change one ordinary word by key presses ("old" to "new", never a name), which the
  judge should turn down, and confirm the watch reports a finished candidate. Compare the whole Dictionary list
  before and after. If a pair is saved, press Undo, compare the list again and report it. The judge and the save are
  untouched by this change, so a learned pair is not required.
- **No refusal where watching is expected:** `Not watching` never appears on the control or any acceptance take.
- **Restore:** chimes and vibration as found, own History rows deleted, chat box empty, fixture removed.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| prompt with a caret is observed as empty | product outcome | the fix | caret refusal restored |
| stale draft with a caret, connection empty, is not observed | product outcome | draft safety | hint check removed |
| connection wrongly empty over real text is not observed | product outcome | draft safety | node-agreement check removed |
| the prompt-with-caret take inserts the sentence unchanged (capital kept, no leading space) | product outcome | delivery unchanged | composer reads the node text |
| full unit suite | drift guard | delivery unchanged | n/a |
| emulator: one take into Google Messages with an existing draft | product outcome | delivery unchanged | n/a |

## 12. Blast radius & rollback

Touched: the paste package's placeholder rule. Not touched: delivery judge, routes, casing, Dictionary judge,
services, manifest, storage. Rollback: revert the one commit.

## 13. Ship criteria specific to THIS change

**Target:** Pass hardware acceptance only when all checks in §11.1 pass. Record `outcome=VERIFIED`, `EDITOR_MATCH`,
and `Watching edits`, with no `Not watching`, for the control and all three qualifying timed takes. On the separate clear-then-dictate take,
record the clear-to-insertion gap and confirm `Finished candidate` for that take after correcting one word. If a pair
is saved, use Undo and confirm the Dictionary list is unchanged. A saved pair is optional. Use the trace runner to
collect timing evidence. Send remains unverified in §13b. | Verify: `python3 -u 589-timed-run.py <serial> <receipt-dir>`
extended to the §11.1 checks

- [ ] A fix made right after clearing a WhatsApp message can be learned.
- [ ] Confirmed in WhatsApp on the S26.

## 13b. Known limits

- Emptied by sending was not driven (nothing may be sent); deleting is the driven path.
- The trace read one phone, one WhatsApp version, English.
- If the connection cannot be read at all, the composer falls back to the node text and would treat "Message" as
  words before the cursor. Not observed; not changed here.
- That WhatsApp declares its hint after a write in the just-emptied state is not yet observed; the S26 run decides.

## 14. Open questions

none

## 15. Related

#589, #574, PR #588, PR #590, PR #591.
