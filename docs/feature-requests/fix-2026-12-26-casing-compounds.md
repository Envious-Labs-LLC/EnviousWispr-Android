# Fix mid-sentence capitals lowering English month compounds and possessives — 2026-12-26

No GitHub issue (verified audit finding P1-4 from `20261226-123823-android-5h-swarm-sprint-ac86`). Tier: MEDIUM (deterministic casing guard invoked from the insertion path). Status: APPROVED (founder autopilot 2026-12-26). Codex: PROCEED-AS-PLANNED, round 2.

Evidence folder (outside the repo): `/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/12/20261226-123823-android-5h-swarm-sprint-ac86/fix-casing-compounds/`. Code read at `origin/main` commit `1d96cc53`.

Consolidation: none. `ContinuationCasing` is already the single owner of mid-sentence continuation casing decisions. This change repairs an asymmetry inside its existing `Outcome.ENGLISH` guard (where pronoun "I" splits on `joiners` while `englishDates` checks only the whole token).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code
mixed_pr: true (detected lanes: `Code` for `app/src/**`, `Docs/dev-tooling` for `docs/feature-requests/fix-2026-12-26-casing-compounds.md`)

**PAR rows closed:** none (refines the mid-sentence continuation half of PAR-079 shipped in PRs #679 to #682).

**Hardware UAT:** Y. In Messages on the emulator, with "we are using " already typed, dictating "May-based figures now." keeps "May-based" capitalized ("we are using May-based figures now."); with "the deadline is " typed, dictating "March-end for everyone." keeps "March-end"; with "we are using " typed, dictating "May’s data is ready." keeps "May’s"; and ordinary controls ("and " + "Maybe we can go." and "please " + "Don't call me.") still lowercase ("and maybe we can go.", "please don't call me."). Each emulator row requires both the expected editor readback and a continuation-casing log from the same take with the expected reason, `lang=en`, and `in_time=true`. Handed off to `@uat-verifier` for emulator UAT; S26 run stays out of scope for this branch until combined internal delivery.

## Preface — User Rubric

1. **Who is this user in this moment?** Diana, writing a status update in Gmail or Slack on her phone. Thirty seconds ago she typed "we are using " and hit the microphone to finish the sentence; thirty seconds from now she wants to tap Send without backtracking to fix a lowercase month name.
2. **Why would they want this?** "It turned 'May-based' and 'March-end' into lowercase in the middle of my sentence, which looks sloppy in a work email."
3. **How would they invoke it?** Automatically during dictation after existing text when Smart insertion is on.
4. **What app are they in?** Gmail, Outlook, Slack, Messages, WhatsApp, Notion (any editable field reporting text before the caret).
5. **What is their natural input?** "we are using " + "May-based figures now." · "please finish " + "May-related tasks soon." · "the deadline is " + "March-end for everyone." · "we are using " + "May’s data is ready." · "they planned " + "August-only releases this year."
6. **What does success feel like?** Nothing to fix — the sentence reads as if typed cleanly, with "May-based", "March-end", and "May’s" keeping their capitals while ordinary words like "maybe" and "don't" still drop theirs.
7. **What does wrong-not-broken look like?** "we are using may-based figures now." or "we are using may’s data is ready." — or, in the opposite direction, breaking ordinary mid-sentence lowering on "don't", "can't", "in-app", or "check-in".
8. **What would a power user hack around this to get?** Manually re-capitalize the month, add individual compounds to Dictionary, or switch Smart insertion off.
9. **What level of control would they want?** None beyond the existing Smart insertion switch; English days and months are already guaranteed to keep their capital.

### Cross-persona check

- **Diana, Elena:** direct beneficiaries; calendar-anchored schedules, invoices, and clinical follow-ups rely on English months staying capitalized in hyphenated and possessive forms.
- **Meera, Frank:** benefit on casual messages ("May's plans", "May-only"); must keep lowering everyday contractions ("don't", "can't") and hyphenated words ("check-in", "long-term").
- **Priya, Aaron:** benefit on release milestones ("March-end", "May-based") while keeping technical lowercase hyphenated terms ("in-app", "cross-platform", "built-in") lowered.
- **Marcus:** minimal edits, consistent with standard English grammar.
- **Design tension:** protecting month compounds and possessives without causing recall regressions on everyday English contractions and hyphenated compounds whose leading word is also in `Entry.ALSO_A_NAME` (such as "don", "can", "he", "in", "long", "day", "cross"). Resolved in §3 by fixing `Outcome.ENGLISH` on the closed `englishDates` set rather than widening `Entry.ALSO_A_NAME` across `entry()`.

---

## 0. TL;DR

`ContinuationCasing.decide` splits on `joiners` (`-` and `'`, after folding curly `’` to `'`) when checking English pronoun "I", but checks whole-token `word in englishDates` for English weekdays and months. In the shipped `en.graph`, 16 of the 19 days and months are `Entry.ABSENT` (so their compounds and possessives stay capitalized via `Outcome.UNKNOWN_WORD`), while `march`, `may`, and `august` are `Entry.ALSO_A_NAME`. Consequently, hyphenated compounds ("May-based", "May-related", "May-only", "March-end", "August-only"), contractions ("May'll"), and curly-apostrophe possessives ("May’s", "March’s") leak past `Outcome.ENGLISH` into `entry()` and `ContextModel` and are wrongly lowercased mid-sentence. Checking the leading joiner segment (`head in englishDates`) inside the existing `language == "en"` guard fixes the entire closed English date class in one production file with zero new state and zero regression on ordinary English contractions/compounds or non-English languages.

## 1. Problem

Measured directly against the shipped `app/src/main/assets/casing/en.graph` and `app/src/main/assets/casing/context.weights` at `1d96cc53`:

- In `en.graph`, `march`, `may`, and `august` have entry `Entry.ALSO_A_NAME`, whereas all other 16 members of `englishDates` are `Entry.ABSENT`.
- `ContinuationCasing.kt:108` checks `word.split(*joiners).first() == "i" || word in englishDates`. Because `englishDates` is checked on the whole `word` instead of its leading joiner segment, joined forms of `May`, `March`, and `August` fall through to `entry()` (`ContinuationCasing.kt:137`) and `ContextModel.keepProbability` (`ContextModel.kt:23`).
- For hyphenated compounds and non-`'s` contractions, `entry()` downgrades `Entry.ALSO_A_NAME` to `Entry.WORD` (`KEEP_FROM = 0.10`), causing concrete lowercasing:
  - `"we are using " + "May-based figures now."` -> `p = 0.00130 < 0.10` -> `"may-based figures now."` (`Outcome.LOWERED`)
  - `"please finish " + "May-related tasks soon."` -> `p = 0.00507 < 0.10` -> `"may-related tasks soon."` (`Outcome.LOWERED`)
  - `"we have " + "May-only pricing now."` -> `p = 0.01298 < 0.10` -> `"may-only pricing now."` (`Outcome.LOWERED`)
  - `"they planned " + "August-only releases this year."` -> `p = 0.00661 < 0.10` -> `"august-only releases this year."` (`Outcome.LOWERED`)
  - `"the deadline is " + "March-end for everyone."` -> `p = 0.08621 < 0.10` -> `"march-end for everyone."` (`Outcome.LOWERED`)
  - `"we think " + "May'll be busy this year."` -> `p = 0.02095 < 0.10` -> `"may'll be busy this year."` (`Outcome.LOWERED`)
- For possessives with curly apostrophe `’` (emitted by polish and smart typography), `ContinuationCasing` folds `’` to `'` for `entry()` (returning `Entry.ALSO_A_NAME`, `KEEP_POSSIBLE_NAME_FROM = 0.02`), while `ContextModel.keepProbability` hashes raw `’` directly, dropping the score below `0.02`:
  - `"we are using " + "May’s data is ready."` -> `p = 0.00997 < 0.02` -> `"may’s data is ready."` (`Outcome.LOWERED`, reproduced in 47/546 sampled contexts)
  - `"we are using " + "March’s release went live."` -> `p = 0.01904 < 0.02` -> `"march’s release went live."` (`Outcome.LOWERED`)
- Straight-apostrophe month possessives ("May's", "March's", "August's") also bypass `Outcome.ENGLISH` and depend on `ContextModel` (`Outcome.CONTEXT`), whereas the other 16 days/months ("Monday's", "June's") stay protected by `Entry.ABSENT` (`Outcome.UNKNOWN_WORD`).

## 2. Goals & non-goals

### 2.1 Goals

- G1. Every English day and month in `englishDates` keeps its leading capital with `Outcome.ENGLISH` when followed by a joiner (`-`, `'`, `’`): hyphenated compounds ("May-based", "May-related", "May-only", "March-end", "August-only", "Monday-morning"), possessives ("May's", "May’s", "March's", "March’s", "August's", "Monday's"), and contractions ("May'll", "March'll", "August'd").
- G2. Unjoined English words that merely share a prefix with a day or month ("Maybe", "Mayhem", "Marching", "Marched") and ordinary English contractions and hyphenated compounds ("Don't", "Can't", "He'd", "It'll", "Check-in", "Built-in", "In-app", "Long-term", "Cross-platform", "Day-to-day", "Well-known") continue to lowercase as today.
- G3. All 11 non-English languages in `LANGUAGES` keep their exact current behavior, including non-English month compounds whose leading segment appears in `englishDates` (Danish `"August-september"`, Swedish `"April-maj"`).

### 2.2 Non-goals

- Changing `ContinuationCasing.language()` language-tag admission (`MlKitLanguageDetector` lists Romanized tags like `ru-Latn` separately from `ru`, so normalizing tags with `CleanupLanguagePolicy.baseCode` would admit `ru-Latn` into Cyrillic `ru.graph` where casing currently abstains).
- Changing `ContextModel` feature hashing, weights, thresholds (`KEEP_FROM`, `KEEP_POSSIBLE_NAME_FROM`), or any `.graph` / `context.weights` asset.
- Widening `entry()` for general `Entry.ALSO_A_NAME` hyphenated compounds or contractions (measured in §2.5 and shown to regress ordinary English contractions and compounds).
- Expanding `englishDates` to abbreviations ("Mar.", "Sat.", "Sun.", "Wed.") that collide with common lowercase words ("mar", "sat", "sun", "wed").
- Touching `InsertionText`, `InsertionAttempt`, `AccessibilityInsertionRunner`, `cleanup/`, `paste/`, `vocabulary/`, or `ui/`.

## 2.5 Grounding brief — MANDATORY before §3

### 1. Trace producer → owner → consumer, end to end

Command: `/usr/bin/grep -rn 'continuationSeam\|askCasing\|ContinuationCasing' app/src/main/java/com/envi/wispr/`

1. `InsertionAttempt.payloadFor` (`app/src/main/java/com/envi/wispr/paste/InsertionAttempt.kt:653`) calls `InsertionText.continuationSeam` (`app/src/main/java/com/envi/wispr/insertion/InsertionText.kt:24`). For `"we are using " + "May-based figures now."`, `firstWord` is `"May-based"` (one leading capital, no internal capitals), left anchor is `'g'`, so `continuationSeam` returns `ContinuationSeam("we are using ", "May-based figures now.")`.
2. `InsertionAttempt.askCasing` (`app/src/main/java/com/envi/wispr/paste/InsertionAttempt.kt:664`) calls `EditorWrites.askCasing` (`app/src/main/java/com/envi/wispr/paste/InsertionAttempt.kt:128`), implemented by `AccessibilityInsertionRunner.ServiceEditor.askCasing` (`app/src/main/java/com/envi/wispr/paste/AccessibilityInsertionRunner.kt:459`).
3. `AccessibilityInsertionRunner.decideCasing` (`app/src/main/java/com/envi/wispr/paste/AccessibilityInsertionRunner.kt:408`) launches on `workScope` (off main thread), opens `MlKitLanguageDetector` and `CasingResources.from`, and calls `ContinuationCasing.decide` (`app/src/main/java/com/envi/wispr/casing/ContinuationCasing.kt:86`).
4. `ContinuationCasing.decide` returns `ContinuationCasing.Answer(text, outcome, language)`. `AccessibilityInsertionRunner` posts `pending.attempt.casingAnswered(answer?.text)` to `mainHandler` (`app/src/main/java/com/envi/wispr/paste/AccessibilityInsertionRunner.kt:423`), logs the content-free diagnostic line (`reason=${answer.outcome.name.lowercase()} lang=${answer.language ?: "none"} ms=$elapsedMs in_time=$inTime`), and triggers the waiting retry.
5. On the next turn, `InsertionAttempt.payloadFor` (`app/src/main/java/com/envi/wispr/paste/InsertionAttempt.kt:656`) feeds the returned text into `InsertionText.smartPayloadPlan`, which commits or pastes once.
6. Only one other production/instrumentation caller exists: `ContinuationCasingScoreTest` (`app/src/androidTest/java/com/envi/wispr/casing/ContinuationCasingScoreTest.kt:35`).

### 2. Find the existing authority before proposing one

- Continuation casing guards and `englishDates` live in `ContinuationCasing` (`app/src/main/java/com/envi/wispr/casing/ContinuationCasing.kt:21`).
- No new authority is proposed.

### 3. Read prior attempts and live direction

- `docs/feature-requests/plan-2026-12-22-mid-sentence-capitals.md` (PRs #679 to #682, merged 2026-12-22) shipped 12-language mid-sentence continuation casing with the binding rule: "A name in lowercase is worse than a stray capital, so every doubt keeps the capital" and Goal G2: keep capitals on "I" and its short forms and days and months in English.
- In PR #680 Round 1 (`20261222-111438-mid-sentence-capitals-plan-bed0/pr1/adjudication.md`, row R1-1b), Codex found `"I’d’ve"` was lowered; the fix changed the pronoun check in `ContinuationCasing.kt:108` to `word.split(*joiners).first() == "i"` while leaving `word in englishDates` on whole-token match. That created the exact asymmetry reported in P1-4.
- Catalog decision `android-mid-sentence-capitals-german-included` (2026-12-22) remains binding: all 12 languages stay active.

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

- `ContinuationCasing.decide` is pure and stateless except for reading memory-mapped `CasingResources` and calling `LanguageDetector` off the main thread inside `AccessibilityInsertionRunner.workScope`. No new state, cache, thread, coroutine, binder call, or process boundary is introduced.
- Diagnostics boundary: `AccessibilityInsertionRunner.kt:428` logs `answer.outcome.name.lowercase()`, `answer.language`, and `in_time=$inTime`. No new `Outcome` enum member is added; joined English dates emit existing `"english"` instead of `"lowered"` / `"context"` / `"unknown_word"`, preserving content-free logging (`kotlin-patterns.md` RULE: no-content-in-diagnostics). Because the runner logs even when `casingAnswered` rejects a late answer, emulator checks require `in_time=true` on the same take.

### 5. Prove the high-risk premises

All measurements below were run directly against `app/src/main/assets/casing/*.graph` and `app/src/main/assets/casing/context.weights` at `1d96cc53`:

1. **None of the 12 shipped `.graph` files contain `-`, `'`, or `’` in their alphabet.** Every joined word gets `Entry.ABSENT` on whole-word lookup and routes through `entry()`'s joiner split (unless returned earlier by a deterministic guard).
2. **Exact partition of `englishDates` (19 members) in `en.graph`:** 16 members are `Entry.ABSENT`; only `march`, `may`, and `august` are `Entry.ALSO_A_NAME`.
3. **Why widening `entry()` to `found.first() == Entry.ALSO_A_NAME` or `Entry.ALSO_A_NAME in found` is REJECTED:**
   - First, it **fails to fix P1-4**: `"May-based"` (`p = 0.00130`), `"May-related"` (`p = 0.00507`), `"May-only"` (`p = 0.01298`), `"August-only"` (`p = 0.00661`), `"May’s"` (`p = 0.00997`), and `"March’s"` (`p = 0.01904`) are all already `< 0.02` (`KEEP_POSSIBLE_NAME_FROM`), so returning `Entry.ALSO_A_NAME` from `entry()` still lowers all six.
   - Second, `en.graph` contains 175 short (`<= 3`-letter) `Entry.ALSO_A_NAME` entries including `don`, `can`, `he`, `it`, `in`, `day`, `man`, `co`, `re`, plus `long`, `post`, `cross`, `best`. Across 15 realistic continuation left contexts, returning `Entry.ALSO_A_NAME` for `found.first() == Entry.ALSO_A_NAME` flips ordinary lowercase English words from `LOWERED` to `CONTEXT` (kept): `"Don't"` (5/15 contexts), `"Don’t"` (11/15), `"Can't"` (3/15), `"Can’t"` (6/15), `"He'd"` (9/15), `"He'll"` (3/15), `"It'll"` (10/15), `"In-app"` (10/15), `"Cross-platform"` (12/15), `"Day-to-day"` (7/15), `"Best-in-class"` (6/15), `"Post-war"` (3/15), `"Long-term"` (2/15), `"Man-made"` (2/15). Using `Entry.ALSO_A_NAME in found` additionally flips `"Check-in"` (`p = 0.06434`), `"Built-in"` (`p = 0.06009`), and `"Run-of-the-mill"` (`p = 0.02990`).
   - Therefore `entry()`'s narrow `parts.drop(1) == listOf("s")` rule for `Entry.ALSO_A_NAME` (e.g. `"Mark's"`) is deliberate and must stay intact.
4. **Non-English English-date-homograph controls:** In the shipped `da.graph` + `context.weights`, Danish `"det gælder i " + "August-september hvert år."` scores `p = 0.00195 < 0.10` (`Outcome.LOWERED`), and in `sv.graph` + `context.weights`, Swedish `"det händer i " + "April-maj varje år."` scores `p = 0.02001 < 0.10` (`Outcome.LOWERED`). Both start with a member of `englishDates` (`"august"`, `"april"`), so removing `language == "en"` immediately turns both controls red (`Outcome.ENGLISH`).
5. **Generalisation gate (`code-design-rules.md` RULE: matcher-set-adversarial-tests):**
   - *By what mechanism do we know the members for any user?* `englishDates` is a closed grammatical inventory of English (the 7 days of the week and 12 months of the year), not a sample tuned on our data.
   - *Why check the first joiner segment (`head`)?* `ContinuationCasing` only ever considers lowercasing the first letter of the first token. Whenever `head` (the leading segment before `-` or `'`, after folding `’` to `'`) is `"i"` or in `englishDates`, that leading letter is the mandatory capital of English pronoun "I" or an English day/month. Non-leading date segments (e.g. `"Mid-May"`, `"End-of-May"`, `"May-June"`) already carry an internal uppercase letter and keep their capital via `Outcome.MIXED_CASE`.
   - *Direction of error:* Lowercasing `"May-based"`, `"March-end"`, or `"May’s"` corrupts user text into ungrammatical lowercase; keeping a capital on ultra-rare `"March-past"` or colloquial `"May've"` (when bare `"May"` is already kept as `Outcome.ENGLISH`) only preserves the capital the speech engine already produced.

## 3. Design

One surgical change in `app/src/main/java/com/envi/wispr/casing/ContinuationCasing.kt:108`:

```kotlin
val head = word.split(*joiners).first()
if (language == "en" && (head == "i" || head in englishDates)) return keep(Outcome.ENGLISH, language)
```

- `bare.firstOrNull()?.isUpperCase() == true` has already been verified on line 98, so `word` is non-empty and never starts with a joiner; `head` is always the leading letter segment before the first `-` or `'` (with curly `’` already folded to `'`).
- Protects all 19 English days and months across every joiner class: bare (`"May"`), possessive straight and curly (`"May's"`, `"May’s"`, `"March's"`, `"March’s"`, `"August's"`, `"Monday's"`), hyphenated compounds (`"May-based"`, `"May-related"`, `"May-only"`, `"March-end"`, `"August-only"`, `"May-to-date"`, `"Monday-morning"`), contractions (`"May'll"`, `"March'll"`, `"August'd"`), and mixed/dangling joiners (`"May's-worth"`, `"May-"`).
- Leaves unjoined prefix lookalikes (`"Maybe"`, `"Mayhem"`, `"Marching"`, `"Marched"`) and all ordinary contractions/compounds (`"Don't"`, `"Can't"`, `"Check-in"`, `"Built-in"`, `"In-app"`, `"Long-term"`) untouched.
- Leaves all 11 non-English languages (`language != "en"`) and `ContinuationCasing.language()` completely untouched.
- Leaves `entry()` completely untouched (justified quantitatively in §2.5 item 3).
- Non-ASCII dashes/apostrophes (`–`, `—`, `‑`, `ʼ`) are outside `joiners` and outside every `.graph` alphabet, so they already fail closed to `Entry.ABSENT` (`Outcome.UNKNOWN_WORD`) and can never be lowered.

### Alternatives rejected

- **Widen `entry()` to `found.first() == Entry.ALSO_A_NAME` or `Entry.ALSO_A_NAME in found`:** Rejected because it still lowers `"May-based"`, `"May-related"`, `"May-only"`, `"August-only"`, `"May’s"`, and `"March’s"` (all `< 0.02`) while breaking lowering on `"Don't"`, `"Can't"`, `"He'd"`, `"It'll"`, `"In-app"`, `"Cross-platform"`, `"Day-to-day"`, `"Check-in"`, and `"Built-in"` (§2.5 item 3).
- **Normalize `together` tags via `CleanupLanguagePolicy.baseCode` in `ContinuationCasing.language()`:** Rejected (Codex Plan R1) because ML Kit emits Romanized tags such as `ru-Latn` separately from `ru`; normalizing `ru-Latn` to `ru` would admit Romanized Russian into the Cyrillic Russian graph and model where casing currently abstains.
- **Separate predicate checking only `-` and `'s`:** Rejected because it misses `"May'll"` (`p = 0.02095`, lowered today), `"May's-worth"`, and introduces an asymmetric special case beside `head == "i"`, whereas `head in englishDates` closes the entire joiner class in one expression.
- **Normalize `’` inside `ContextModel.keepProbability`:** Rejected because `ContextModel` is a bit-exact port of Windows `ArmBContextVeto` pinned by `CasingDataTest` against `vectors.tsv`; fixing `Outcome.ENGLISH` solves month possessives deterministically without disturbing cross-platform model parity.

## 3b. MANDATORY for placement-affecting plans — ownership justification

No placement changes: `ContinuationCasing` already owns English date protection for continuation casing, so repairing the single guard in `ContinuationCasing.kt:108` keeps one owner with zero new types, states, or dependencies.

## 4. MANDATORY — contract deltas

- `ContinuationCasing.decide`: semantic contract for `Outcome.ENGLISH` widens from `whole word in englishDates` to `leading joiner segment in englishDates` when `language == "en"`, matching the existing pronoun "I" rule on the same line. `Answer` shape, `Outcome` enum values, language admission, and method signature are unchanged.

## 5. MANDATORY — end-to-end state and lifecycle audit

| Population | Enumeration |
|---|---|
| Callers of `ContinuationCasing.decide` | `AccessibilityInsertionRunner.decideCasing` (`app/src/main/java/com/envi/wispr/paste/AccessibilityInsertionRunner.kt:413`), `ContinuationCasingScoreTest.answersEverySeam` (`app/src/androidTest/java/com/envi/wispr/casing/ContinuationCasingScoreTest.kt:35`), `ContinuationCasingTest` (`app/src/test/java/com/envi/wispr/casing/ContinuationCasingTest.kt:25,142`). Enumerated, none beyond these three. |
| Joiner characters in `ContinuationCasing` | `joiners = charArrayOf('-', '\'')` plus `'’'` folded to `'\''` on line 107. Other dashes/apostrophes (`–`, `—`, `‑`, `ʼ`) cannot split in `entry()` and are absent from all 12 `.graph` alphabets, so they always return `Entry.ABSENT` (`Outcome.UNKNOWN_WORD`). |
| Members of `englishDates` (19) | 7 weekdays (`monday`..`sunday`) and 12 months (`january`..`december`). 16 are `Entry.ABSENT` in `en.graph` (their joined forms shift from `UNKNOWN_WORD` to `ENGLISH`, text kept in both); 3 (`march`, `may`, `august`) are `Entry.ALSO_A_NAME` and previously leaked to `ContextModel`. |
| Languages in `LANGUAGES` (12) | `en` gains the joined-date `Outcome.ENGLISH` protection; `de`, `fr`, `it`, `es`, `pt`, `nl`, `da`, `sv`, `fi`, `ru`, `tr` are guarded out by `language == "en"` and completely unchanged. |
| Async / lifecycle / process state | Enumerated, none added or modified: `ContinuationCasing.decide` stays pure, synchronous on caller's worker coroutine, and holds zero mutable state across takes. |

## 6. MANDATORY — downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| Joined English dates return `Outcome.ENGLISH` (text unchanged) | `AccessibilityInsertionRunner.decideCasing` (`AccessibilityInsertionRunner.kt:413`) | Logs `"lowered reason=lowered"` (or `"kept reason=context"` / `"unknown_word"`) and passes returned text to `InsertionAttempt.casingAnswered` | Logs `"kept reason=english"` with `in_time=true` and preserves capital for month/day compounds, possessives, and contractions | No | `ContinuationCasingTest` + emulator UAT |
| Joined English dates return `Outcome.ENGLISH` | `ContinuationCasingScoreTest` (`ContinuationCasingScoreTest.kt:35`) | Records `answer.outcome` per seam | Same interface; month compounds/possessives record `ENGLISH` instead of `LOWERED`/`CONTEXT`/`UNKNOWN_WORD` | No | Compile + unit tests |

## 7. MANDATORY — failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| Unjoined word sharing a month prefix ("Maybe", "Marching") wrongly kept | Buggy prefix match instead of joiner split | `AccessibilityInsertionRunner.decideCasing` | Stray capital ("and Maybe we can go.") | None | Prevented by splitting on `joiners` (exact leading segment equality) and unit test controls |
| Non-English month compound whose head is in `englishDates` (Danish `"August-september"`, Swedish `"April-maj"`) wrongly kept | Missing `language == "en"` guard | `AccessibilityInsertionRunner.decideCasing` | Stray capital in Danish/Swedish | None | Prevented by `language == "en"` guard and Danish/Swedish homograph test rows |

## 8. MANDATORY — caller-visible signals audit

- `Answer.outcome`: joined forms of the 16 `Entry.ABSENT` dates ("Monday's", "Monday-morning", "June-based") now report `Outcome.ENGLISH` instead of `Outcome.UNKNOWN_WORD`, and straight-apostrophe `"May's"` / `"March's"` / `"August's"` report `Outcome.ENGLISH` instead of `Outcome.CONTEXT`. `AccessibilityInsertionRunner` logs `kept reason=english lang=en ms=<n> in_time=<true|false>` (existing enum value; no new token, no user text).

## 9. MANDATORY — fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Uncertain/unsupported language or guard match | `dictation` unchanged | Caller input to `ContinuationCasing.decide` | Preserves the exact text committed by the take | Always valid | Not applicable | `AccessibilityInsertionRunner` / `InsertionAttempt` |

## 10. File-by-file changes

- `app/src/main/java/com/envi/wispr/casing/ContinuationCasing.kt`:
  - Compute `val head = word.split(*joiners).first()` once and guard `if (language == "en" && (head == "i" || head in englishDates)) return keep(Outcome.ENGLISH, language)`.
- `app/src/test/java/com/envi/wispr/casing/ContinuationCasingTest.kt`:
  - Add Product Outcome and adversarial matcher-set test cases covering:
    - Positive hyphenated month & day compounds ("May-based", "May-related", "May-only", "March-end", "August-only", "May-to-date", "Monday-morning", "June-based") asserting both exact text and `Outcome.ENGLISH`.
    - Positive month & day possessives with both straight `'` and curly `’` ("May's", "May’s", "March's", "March’s", "August's", "August’s", "Monday's"), plus contractions ("May'll", "March'll", "August'd") and trailing punctuation ("May-based,", "May’s.").
    - Negative controls that MUST remain lowered: prefix lookalikes ("Maybe", "Mayhem", "Marching", "Marched"), ordinary contractions ("Don't", "Can't", "He'd", "It'll"), and ordinary hyphenated compounds ("Check-in", "Built-in", "In-app", "Long-term", "Cross-platform", "Day-to-day", "Well-known").
    - Non-English English-date-homograph controls in `everyLanguageLowersAnOrdinaryWordAndKeepsWhatMustStay` / dedicated test: Danish `"det gælder i " + "August-september hvert år."` -> `"august-september hvert år."` (`Outcome.LOWERED`) and Swedish `"det händer i " + "April-maj varje år."` -> `"april-maj varje år."` (`Outcome.LOWERED`), both of which fail immediately if `language == "en"` is removed.
- `docs/feature-requests/fix-2026-12-26-casing-compounds.md`: this plan.

## 11. Testing

1. **Class of every new test:** Product Outcome (`ContinuationCasingTest`). When any positive row fails, a user continuing a sentence sees a lowercase English month ("we are using may-based figures now." or "we are using may’s data is ready."). When any negative control fails, a user sees a stray capital on an ordinary mid-sentence word ("and Maybe we can go.", "please Don't call me.", "det gælder i August-september hvert år.").
2. **What revert would turn it red?** Named per row in §11.2, and verified directly by reverting each condition before commit and confirming red.
3. **What is deliberately NOT tested, and why?** Live ML Kit confidence calibration (already covered by `ContinuationCasingScoreTest` on held-out UD seams and `plan-2026-12-22-mid-sentence-capitals.md` §16) and S26 physical latency (no runtime timing or model change; emulator UAT runs via `@uat-verifier`).

### 11.1 Hardware UAT spec

- **Subsystem:** heart path (insertion continuation casing).
- **Recipe:** Emulator UAT run by `@uat-verifier` in Messages / editable field with Smart insertion on (`device-testing.md` FACT: the-insertion-uat-matrix).
- **Expected observation:** Each emulator row requires the expected editor readback and a continuation-casing log from the same take with the expected reason, `lang=en`, and `in_time=true`. A late (`in_time=false`) or absent answer leaves the row unverified:
  - `"we are using "` + `"May-based figures now."` -> `"we are using May-based figures now."` (`Continuation casing: kept reason=english lang=en ... in_time=true`).
  - `"the deadline is "` + `"March-end for everyone."` -> `"the deadline is March-end for everyone."` (`kept reason=english lang=en ... in_time=true`).
  - `"we are using "` + `"May’s data is ready."` -> `"we are using May’s data is ready."` (`kept reason=english lang=en ... in_time=true`).
  - `"and "` + `"Maybe we can go."` -> `"and maybe we can go."` (`lowered reason=lowered lang=en ... in_time=true`).
  - `"please "` + `"Don't call me."` -> `"please don't call me."` (`lowered reason=lowered lang=en ... in_time=true`).
- **Phone state to restore afterwards:** Clear draft text in Messages; preserve Smart insertion default.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `englishMonthAndDayCompoundsAndPossessivesKeepTheirCapital` | Product Outcome | G1: hyphenated month/day compounds, straight & curly possessives, contractions, and trailing punctuation keep capital with `Outcome.ENGLISH` | Revert `head in englishDates` back to `word in englishDates` |
| `prefixLookalikesOrdinaryCompoundsAndNonEnglishMonthsStillLower` | Product Outcome | G2 & G3: `"Maybe"`, `"Marching"`, `"Don't"`, `"Can't"`, `"Check-in"`, `"Built-in"`, `"In-app"`, `"Long-term"`, Danish `"August-september"`, Swedish `"April-maj"` stay lowered | Replace joiner check with prefix check, remove `language == "en"` (caught directly by Danish `"August-september"` and Swedish `"April-maj"`), or widen `entry()` to `ALSO_A_NAME` |
| Full JVM unit suite via `scripts/measure-tests.sh` | Product Outcome + Drift Guards | Zero regressions across `:app:testDebugUnitTest` (including existing 34-name hard test and `CasingDataTest`) | Any regression in `ContinuationCasing` |

## 12. Blast radius & rollback

- **Touched:** `app/src/main/java/com/envi/wispr/casing/ContinuationCasing.kt`, `app/src/test/java/com/envi/wispr/casing/ContinuationCasingTest.kt`, `docs/feature-requests/fix-2026-12-26-casing-compounds.md`.
- **Deliberately NOT touched:** `ContinuationCasing.language()`, `ContinuationCasing.entry()`, `WordGraph.kt`, `ContextModel.kt`, `CasingResources.kt`, `app/src/main/assets/casing/**`, `insertion/`, `paste/`, `cleanup/`, `vocabulary/`, `about/`, `ui/`.
- **Rollback:** Revert the single PR commit (`git revert <sha>`). Zero schema, preference, or asset changes.

## 13. Ship criteria specific to THIS change

**Target:** 0 failures, 0 errors, and 0 skips across all unit tests including 100% pass on English month/day compound, possessive, contraction, negative-control, and Danish/Swedish homograph non-English tests in `ContinuationCasingTest` | Verify: `scripts/measure-tests.sh`

- [ ] `"we are using " + "May-based figures now."`, `"please finish " + "May-related tasks soon."`, `"we have " + "May-only pricing now."`, `"the deadline is " + "March-end for everyone."`, `"they planned " + "August-only releases this year."`, and straight/curly `"May's"` / `"May’s"` / `"March’s"` / `"August's"` all keep their capital with `Outcome.ENGLISH`.
- [ ] `"Maybe"`, `"Marching"`, `"Don't"`, `"Can't"`, `"Check-in"`, `"Built-in"`, `"In-app"`, `"Long-term"`, Danish `"August-september"`, and Swedish `"April-maj"` continue to lowercase mid-sentence (`Outcome.LOWERED`).
- [ ] Confirmed on emulator by `@uat-verifier` in Messages/editable field: each emulator row requires the expected editor readback and a continuation-casing log from the same take with the expected reason, `lang=en`, and `in_time=true` (a late or absent answer leaves the row unverified).

## 13b. Known limits

- Rare lowercase English hyphenated words starting with a month name (e.g. `"March-past"`) and colloquial modal contraction `"May've"` keep their capital under `Outcome.ENGLISH`, matching existing bare `"May"` / `"March"` behavior where doubt keeps the capital.
- Hyphenated compounds starting with non-date `Entry.ALSO_A_NAME` brand or person names (e.g. `"Apple-based"`, `"Oracle-based"`) remain governed by `ContextModel` and the user's Dictionary (`plan-2026-12-22-mid-sentence-capitals.md` §13b); adding the brand/name to Dictionary protects its compounds via `startsWithWhole`.
- Physical S26 verification is deferred to the combined internal build pass handled by `@uat-verifier` / `@coordinator`.

## 14. Open questions

None.

## 15. Related

- Audit finding P1-4 (`20261226-123823-android-5h-swarm-sprint-ac86/audit/privacy-app-audit.md`)
- `docs/feature-requests/plan-2026-12-22-mid-sentence-capitals.md` (PRs #679 to #682, PAR-079)
- Catalog decision `android-mid-sentence-capitals-german-included` (2026-12-22)
