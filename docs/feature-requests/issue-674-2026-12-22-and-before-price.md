# Issue #674 — Clean-up keeps "and" before a price or percentage — 2026-12-22

**Status:** APPROVED (Gate 2, oversight session, 2026-12-22) · **Tier:** SMALL (a cleanup rule)

## Preface — Lane + Hardware UAT declaration

**Lane:** Code

**PAR rows closed:** none.

**Hardware UAT:** Y. A take "He gave me a card and five dollars" lands in Messages as "He gave me a card and $5."

## Preface — User Rubric

1. **Who:** Meera Patel, one-handed, replying in Messages about something she just bought.
2. **Why:** "It should type what I said."
3. **Invoke:** ordinary dictation; nothing new to do.
4. **App:** Messages, WhatsApp, Gmail, Slack, Notes. Same behaviour in all.
5. **Input:** "He gave me a card and five dollars." "Milk was on sale and 20 percent cheaper." "And fifty dollars for the sitter." "We split it, ten dollars and five dollars." "It is a hundred and five dollars."
6. **Success:** she does not notice anything.
7. **Wrong-not-broken:** a missing "and" changes what the sentence says, and she sends it anyway.
8. **Power-user hack:** turn clean-up off or retype the word.
9. **Control:** unchanged.

### Cross-persona check

All seven want the spoken word kept; Marcus (minimal edits) most strongly. No tension.

## 0. TL;DR

Number clean-up lets a number start with "and", so the money and percent rules eat the word. Fix the one shared pattern so a number starts only with a number. Proof: unit rows, the macOS comparison corpora, and a spoken take.

## 1. Problem

On `03092e49`, the real clean-up step turns "He gave me a card and five dollars" into "He gave me a card $5". A spoken take on the emulator delivers the same with S1-mini and with EG-1 Micro: polish does not restore the word. The speech engine wrote "20%" itself in the percentage take, so that take kept its "and"; typed or word-form input loses it.

## 2. Goals & non-goals

### 2.1 Goals
"and" before an amount or percentage is delivered.

### 2.2 Non-goals
macOS code (saurabhav88/EnviousWispr#5610). "five and ten dollars" and "between five and ten percent", which are unchanged by this fix.

## 2.5 Grounding brief

1. **Trace:** `DeterministicCleanup.apply` → `normalizeStructured` → `decimals`, `moneyPercent`, `times`, `dates`, `ordinalNumbers`, `rangesAndDimensions`; every consumer of the cleaned text (model, insertion) takes it as is.
2. **Existing authority:** `numberNoAndAlt` already exists and `numberRunNoLeadingAnd` and `cardinals` already use it. Intended differences from macOS live in `app/src/test/resources/cleanup/current-mac-overlays.jsonl`.
3. **Prior work:** `plan-2026-12-21-text-quality-bundle.md` known limits lists this as #674.
4. **Boundaries:** none; pure text function.
5. **Premises run:** the fix was applied in a scratch trial: of 5,995 rows in the two shared corpora, exactly 4 change, all by keeping "and"; the 3,395 current-feature rows are in the same test class and passed.

## 3. Design

In `DeterministicCleanup.kt`:
- `numberRun` starts with `numberNoAndAlt` or digits; later tokens keep "and".
- In `times`, the optional minute capture becomes `((?:and[ -]+)*$numberRun)`, so the clock rule still accepts "and" after an hour it has already matched. Without it "five and ten p m" would become "five and 10:00 PM" (Codex plan round 1).
- Delete `numberRunNoLeadingAnd`, now identical to `numberRun`.
- Remove `and|` from `NOT_MID_AMOUNT`: a match can no longer start at "and".

This is the source fix: no rule downstream needs to add the word back.

Consolidation: none. One pattern in one file already owns how a number run starts; this removes its duplicate.

## 3b. Ownership justification

N/A, no coordinator.

## 4. Contract deltas

Output keeps a leading "and" the rules used to consume. No signature change.

## 5. State and lifecycle audit

N/A, pure function.

## 6. Downstream consumer matrix

| Consumer | Effect |
|---|---|
| S1-mini, EG-1 Micro, cloud polish | receive the word; no change needed |
| Insertion, History | receive the word |
| `LetterShape`, `CasualEnding` | unaffected |

## 7. Failure-mode × caller table

No new failure path.

## 8. Caller-visible signals audit

None.

## 9. Fallback source-of-truth audit

Unchanged.

## 10. File-by-file changes

- `app/src/main/java/com/envi/wispr/cleanup/DeterministicCleanup.kt`
- `app/src/test/java/com/envi/wispr/cleanup/DeterministicCleanupTest.kt` (rows below)
- `app/src/test/resources/cleanup/current-mac-overlays.jsonl` (4 intended differences)

## 11. Testing

Rows, before → after:

| Dictated | Before | After |
|---|---|---|
| I have a coupon and 20 percent off | I have a coupon 20% off | I have a coupon and 20% off |
| He gave me a card and five dollars | He gave me a card $5 | He gave me a card and $5 |
| a hundred and five dollars | $105 | $105 |
| two dollars and fifty cents | $2.50 | $2.50 |
| between five and ten percent | between 5-10 percent | between 5-10 percent |
| and five dollars more | $5 more | and $5 more |
| five dollars and ten dollars | $5 $10 | $5 and $10 |
| cats and fifteen percent | cats 15% | cats and 15% |
| and fifty thousand dollars | $50,000 | and $50,000 |
| Set the alarm for five and ten p m | Set the alarm for 5:10 PM | Set the alarm for 5:10 PM |

Changed macOS comparison inputs (measured here, `DeterministicMacParityTest`):

| Input | macOS | Android after |
|---|---|---|
| four united states dollars and sixty nine cents | four united states dollars $0.69 | four united states dollars and $0.69 |
| and seven thousand dollars per | $7,000 per | and $7,000 per |
| and two million dollars to | $2 million to | and $2 million to |
| and fifty thousand dollars | $50,000 | and $50,000 |

### 11.1 Hardware UAT spec
A silent-audio take on the emulator with default S1-mini (the S26 is off-limits without the founder's OK), "He gave me a card and five dollars" into an editor, read back whole. The same take's on-device detailed log must show "and five dollars" going into clean-up and "and $5" in `cleanup_structured`; if speech recognition already wrote "$5", the clean-up check is NOT VERIFIED.

### 11.2 Other obligations
Full `:app:testDebugUnitTest`, Codex code review, founder phone pass before merge.

## 12. Blast radius & rollback

English number clean-up only, only where "and" precedes a number. Rollback: revert the commit.

## 13. Ship criteria specific to THIS change

**Target:** Pass if every "After" row above is produced, both parity tests pass with the existing 77 overrides preserved, and the 5,995 historical rows change against today's Android output on exactly the 4 listed inputs | Verify: `./gradlew :app:testDebugUnitTest --tests '*DeterministicCleanupTest' --tests '*DeterministicMacParityTest'`

- [ ] "and" stays before a price or percentage.
- [ ] Confirmed by a spoken take into an editor.

## 13b. Known limits

- "five and ten dollars" and "page ten and twenty percent" stay in words, and "between five and ten percent" becomes "between 5-10 percent": existing behaviour, unchanged here.

- "May 5 and twenty twenty four" now reads "May 5 and 2024" (before: "May 5, 2024"): the spoken "and" is kept, so no date is formed.

## 14. Open questions

None.

## 15. Related

#674, saurabhav88/EnviousWispr#5610, `plan-2026-12-21-text-quality-bundle.md`.
