# Other-Language Text Cleanup Parity — 2026-12-26

No GitHub issue yet (agreed follow-up from `docs/feature-requests/plan-2026-12-21-text-quality-bundle.md`). Tier: MEDIUM. Status: APPROVED (founder autopilot 2026-12-26).

Evidence folder (outside the repo): `/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/12/20261226-123823-android-5h-swarm-sprint-ac86/lang-cleanup/`. Code read at `origin/main` (754b594c, Android) and macOS `origin/main` (b60e49a3be1d, 2026-12-25).

Consolidation: none. Android's `cleanup/` package is already the single deterministic text cleanup owner. This plan extends `cleanup/` in place with one owner per concern matching macOS, and consolidates macOS's `LanguageRuleRegistry` (external) + `LanguagePassCatalog` (external) into a single `LanguagePassCatalog` (proposed) map from language code to ordered passes.

## Preface — Lane + Hardware UAT declaration

**Lane:** Code
mixed_pr: true

Detected lanes: `Code` (`app/src/main/java/com/envi/wispr/cleanup/**`, `app/src/main/assets/cleanup/**`, `app/src/test/java/com/envi/wispr/cleanup/**`, `app/src/test/resources/cleanup/**`) and `Docs/dev-tooling` (`docs/feature-requests/plan-2026-12-26-other-language-cleanup.md`).

**PAR rows closed:** none closed outright. Advances `PAR-042` (number/address/time/phone formatting) and `PAR-044` (spoken punctuation) for non-English dictations from macOS pin 214e5500 (2026-10-02) to macOS b60e49a3be1d (2026-12-25). Full closure of start-word Settings help copy/picker (`ui/`) and saved-address propagation (`vocabulary/`) remains follow-up work outside `cleanup/`.

**Hardware UAT:** Y. Stage-specific verification with AI polish off, comparing the local take log (`raw_arrived`) against cleanup output and the inserted field text (§11.1): PR 1 verifies a Spanish ready-dotted email and a German spoken period with Casual mode on/off; PR 2 verifies German postcodes, German/Spanish clock idioms, and combined German clock + spoken punctuation; PR 3 verifies a French international phone number and a German domestic phone number with device region DE.

## Preface — User Rubric

1. **Who is this user in this moment?** Marcus Weber (bilingual German/English writer with early RSI) replying to a German editor in Gmail, and Diana Foster (senior PM) messaging a Spanish partner in WhatsApp. Thirty seconds ago they read a message asking for a meeting time, phone number, and contact email; thirty seconds from now they want to hit Send without fixing raw words by hand.
2. **Why would they want this?** "When I dictate in German or Spanish, emails with arroba, times like halb sieben or 8 y cuarto, international phone numbers, and spoken punctuation commands should format as cleanly as English does — without mangling ordinary German or Spanish words."
3. **How would they invoke it?** Automatically on every non-English dictation once ML Kit identifies the language; spoken punctuation runs only when the existing Spoken punctuation switch is already turned on and the user says the language's default start word ("Diktiere", "Place", "Añade", "Metti", "Dyktuj", "Вставить", "Escreva").
4. **What app are they in?** Gmail, WhatsApp, Messages, Slack, Notion, and Google Docs. Errors in chat look sloppy; corrupted ordinary words in prose destroy trust immediately.
5. **What is their natural input?** "Escribe a ventas arroba verbena.com" · "Wir treffen uns um halb sieben Diktiere Punkt" · "La reunión empieza a las 8 y cuarto de la mañana." · "Meine Adresse ist Hauptstraße 12 10.115 Berlin." · "Vous pouvez me joindre au plus 33 612 34 56 78."
6. **What does success feel like?** The address, time, postcode, phone number, or punctuation mark lands formatted cleanly so they tap Send without reaching for the keyboard.
7. **What does wrong-not-broken look like?** An ordinary word turning into punctuation ("der springende Punkt" becoming "der springende."), a count turning into a phone number ("São mais 1.000.000 de pessoas."), or French typography losing its space or Danish "jeg tror at northwind.com er nede" becoming an email.
8. **What would a power user hack around this to get?** Switch to typing addresses/times/punctuation manually on Gboard, or turn off Spoken punctuation altogether when dictating outside English.
9. **What level of control would they want?** Spoken punctuation stays opt-in behind the existing toggle and safe behind a start word by default; automatic address/time/postcode/phone formatting stays conservative and fail-closed on ambiguity so users do not need per-rule toggles.

### Cross-persona check

- **Marcus Weber:** most sensitive to accidental rewrites of ordinary prose ("Punkt", "halb voll", "vijf voor twaalf"); start-word punctuation and reviewed refusal guards protect his rhythm.
- **Priya Ramachandran & Aaron Wu:** benefit from multilingual emails, dotted hosts, Czech/Spanish addresses, and international plus phone numbers in Slack/GitHub/email.
- **Diana Foster:** benefits from clean German/French/Spanish/Italian/Portuguese meeting times and email addresses across Gmail and WhatsApp with zero extra toggles.
- **Dr. Elena Vasquez:** all rules and bundled tables (`ordinary-words.txt` (proposed), `first-names.txt` (proposed), `phone-number-metadata.json` (proposed)) run 100% on-device with zero network access.
- **Meera Patel & Frank Chen:** zero new settings or UI complexity; existing Spoken punctuation toggle simply starts working in 7 more languages (start-word copy on the Spoken punctuation toggle is routed as an explicit `ui/` follow-up).

---

## 0. TL;DR

Port macOS's other-language deterministic text cleanup (b60e49a3be1d, 2026-12-25) into Android's `cleanup/` package across **four cleanly stacked PRs** (each under 1,500 production lines and 14 files, respecting the 20-file / 1,500-prod-line PR guardrail):
- **PR 1a (`feat/other-language-cleanup-p1`)**: Neutral and other-language email/address parity (ready-dotted "arroba"/"arobase"/"chiocciola"/"apenstaartje"/"собака"/"zavináč", full-name addresses, joined "at"/"ät", lost "@" repair, glued "małpa"/"sobaka"/"zavináč"/"chiocciola") + byte-preserving whitespace on non-English takes.
- **PR 1b (`feat/other-language-cleanup-p1b`)**: Start-word spoken punctuation for 7 languages (de, fr, es, it, pl, ru, pt, including localized symbols, recognizer-mark absorption, repeated-command merging, Portuguese "escreva-" join, and Casual-mode `spokenFinalFullStop` provenance).
- **PR 2 (`feat/other-language-cleanup-p2`)**: Shared immutable snapshot/editor/protected-spans foundation (`LanguagePassCatalog` (proposed), `LanguageTextSnapshot` (proposed), `LanguageProtectedSpans` (proposed), `LanguageNumberGrammar` (proposed), `LanguageNumberParser` (proposed)) + `LanguageNumberStylePass` (proposed) (de percent & postcodes) + `LanguageClockIdiomPass` (proposed) (de, nl) + `LanguageHourFirstClockPass` (proposed) (fr, es, it, pt). Unwired `LanguageOrdinalPass` (external) is omitted; ordinal forms stay in `LanguageNumberGrammar` (proposed) only where `LanguageClockIdiomPass` (proposed) checks number continuations.
- **PR 3 (`feat/other-language-cleanup-p3`)**: Pure-Kotlin `LanguagePhoneMetadata` (proposed) over macOS's exact pinned `phone-number-metadata.json` (proposed) (including domestic trunk-prefix parsing and national `$NP`/`$FG` formatting) + `LanguagePhonePrefixPass` (proposed) (de signed + unsigned + domestic; fr, es, it, pt, nl, pl, sv, uk signed-only).

## 1. Problem

Android's non-English deterministic cleanup is still pinned to macOS 214e5500 (2026-10-02, verified in `app/src/test/resources/cleanup/current-mac-reference.json`), while English cleanup was updated to 37cd10e6 in PRs #675/#678 (`plan-2026-12-21-text-quality-bundle.md`). Concrete failures on Android today (`DeterministicCleanup.kt:252-315`, `NeutralAddresses.kt:1-168`):

1. **Ready-dotted non-English emails fail without a cue:** "ventas arroba verbena.com", "claire arobase solaris.fr", "marco chiocciola verbena.it", "Jan zavináč seznam.cz", "john punkt smith at example.com", "schick das an info at birkwald.de", "schick das an priya ät birkwald.de", "Escribe a Juan Pérez arroba gmail.com", and "Mon adresse est juliemartin.gmail.com." all come back unconverted.
2. **Spoken punctuation is completely disabled outside English:** `DeterministicCleanup.kt:299` gates spoken punctuation on `!skipEnglishRewrites`, so "Wir treffen uns morgen Diktiere Punkt" stays literal even with Spoken punctuation turned on.
3. **English trim and `formatText` mutate non-English prose:** `DeterministicCleanup.kt:252` trims leading/trailing whitespace before checking the language route, and `DeterministicCleanup.kt:313` runs `formatText(value)` unconditionally on non-English takes, collapsing intentional spaces and stripping spaces before French punctuation (" ?", " :", " ;").
4. **No per-language deterministic passes exist:** German "48 Prozent", "Hauptstraße 12 10.115 Berlin", "um halb sieben", Dutch "om kwart over tien", Spanish "a las 8 y cuarto", French "vers 8h moins le quart", Italian "alle 7 e mezza", Portuguese "às sete e meia", and international/domestic phone numbers "plus 33 612 34 56 78" / "más 34612 34 56 78" / "plus 49 176 9087654" / "030 86 0800" all stay unconverted.

## 2. Goals & non-goals

### 2.1 Goals

- **G1 (PR 1a):** Match macOS b60e49a3be1d on all neutral/non-English address, link, and code rows (including `InverseTextNormalizerNeutralAddressesTests.swift` (external), `InverseTextNormalizerNeutralAddressesMoreLanguagesTests.swift` (external), `InverseTextNormalizerJoinedNeutralAddressTests.swift` (external), `InverseTextNormalizerFullNameAddressTests.swift` (external) non-English rows, `InverseTextNormalizerLostAtSignTests.swift` (external) non-English rows, and `InverseTextNormalizerSpokenCodesTests.swift` (external) neutral rows).
- **G2 (PR 1b):** Port macOS start-word spoken punctuation for de, fr, es, it, pl, ru, and pt (all 8 marks/breaks + 6 localized symbols, default start words, recognizer-mark handling, repeated-command merge, Portuguese "escreva-" hyphen separation, and `spokenFinalFullStop` propagation to Casual mode).
- **G3 (PR 1a):** Resolve the language route before trimming and skip English `formatText` on known non-English takes so untouched non-English text (including leading indentation and French punctuation spacing) returns byte-for-byte identical, while all 9,390 existing rows in `DeterministicMacParityTest` remain green.
- **G4 (PR 2):** Port macOS's immutable UTF-16 snapshot/editor/protected-spans engine, consolidated `LanguagePassCatalog` (proposed), German & Dutch number grammar/parser, German number-style pass (percent and dotted postcodes), German & Dutch minute-first clock idiom pass, and French/Spanish/Italian/Portuguese hour-first clock pass.
- **G5 (PR 3):** Port macOS's international and German domestic phone-prefix pass (de full; fr, es, it, pt, nl, pl, sv, uk signed-only) backed by a pure-Kotlin `LanguagePhoneMetadata` (proposed) reading the exact pinned `phone-number-metadata.json` (proposed) (including domestic trunk-prefix parsing and national `$NP`/`$FG` formatting) with zero new Gradle dependencies.

### 2.2 Non-goals

- Spoken punctuation toggle help copy or custom start-word Settings UI (`ui/TranscriptionScreen.kt`, `settings/`, `recovery/` are outside this plan's exclusive `cleanup/` ownership; routed as an explicit `ui/` follow-up to `@coordinator` sourcing examples from `SpokenPunctuationRules` (proposed)).
- Saved user email-address propagation from `vocabulary/` into `DeterministicCleanup` (`vocabulary/` and `polish/` are outside this plan's scope; the internal address passes accept `savedAddresses` (proposed) defaulting to empty so future wiring is a one-line pass-through).
- English `joinedAddresses` (external) / English `fullNameAddresses` (external) / English `lostAtSignAddresses` (external) (English cleanup already passed its own parity bundle in PR #675/#678 and stays untouched so all 9,279 English rows keep exact parity).
- Porting the unwired `LanguageOrdinalPass` (external) (macOS omits it from production pending German calendar, fixed-phrase, and proper-name authorities; ordinal parsing stays inside `LanguageNumberGrammar` (proposed) solely for `LanguageClockIdiomPass` (proposed) continuation refusal).
- Changing `CleanupLanguagePolicy.MIN_CONFIDENCE` (0.90f) or ML Kit language detection.
- Touching `paste/`, `insertion/`, `vocabulary/`, `ui/`, `settings/`, `polish/`, or `build.gradle.kts`.

## 2.5 Grounding brief

### 1. Trace producer → owner → consumer, end to end

Verified via `/usr/bin/grep -rn "DeterministicCleanup\|PolishPipeline\|CleanupLanguage" app/src/main/java/com/envi/wispr/`:
- Speech transcript arrives in `PolishService.kt:614` (`val language = detectLanguage(raw)` via `MlKitLanguageDetector` → `CleanupLanguagePolicy.resolve(...)`), or in `PolishFallback.kt:36` (`PolishPipeline.run(rawText, options, CleanupLanguagePolicy.resolve(detector.detect(rawText)))`), or during recovery in `DeterministicText.kt:55` (`recoverDeterministicText`). Raw ASR text is recorded in the local take log at `DictationSessionCoordinator.kt:1038-1041` (`raw_arrived`).
- `PolishPipeline.kt:41` calls `DeterministicCleanup.apply(rawText, options, language, trace)` and reads `cleanup.text`, `cleanup.recovered`, and `cleanup.spokenFinalFullStop`.
- Inside `DeterministicCleanup.kt:251-322`:
  - `val original = raw.trim()` (`DeterministicCleanup.kt:252`) currently runs BEFORE `skipEnglishRewrites = CleanupLanguagePolicy.skipsEnglishRewrites(language)` (`DeterministicCleanup.kt:256`).
  - Fillers run on all languages (`DeterministicCleanup.kt:259-265`).
  - Emoji and English structured passes run only when `!skipEnglishRewrites` (`DeterministicCleanup.kt:267-293`).
  - Spoken punctuation currently runs only when `options.spokenPunctuation && !skipEnglishRewrites` (`DeterministicCleanup.kt:299-303`).
  - Non-English currently executes one line (`DeterministicCleanup.kt:307`): `SpokenIdentifiers.normalize(NeutralAddresses.normalize(value, neutral = true), english = false)`.
  - `TextSafety.isDeterministicSafe` checks both stage and final results (`DeterministicCleanup.kt:308`, `DeterministicCleanup.kt:316`); `formatText(value)` currently runs unconditionally (`DeterministicCleanup.kt:313`); `BritishSpelling.convert` already returns unchanged for non-English (`DeterministicCleanup.kt:314`).
- `PolishPipeline.kt:45-123` carries `cleanup.spokenFinalFullStop` and `languageCode` into `CasualEnding.applyWithProvenance` and returns `PolishPipelineResult`, which `PolishService.kt:705` parcels into `PolishOutcome` and `TakePolishController.kt:391` reads for Casual mode.
- Asset loading: `ModelBootstrapApplication.kt:164` installs `CleanupResources.installAssetReader { name -> assets.open("cleanup/$name") }`, and `app/build.gradle.kts:150` mounts `src/main/assets` on the JVM test classpath, so any asset placed in `app/src/main/assets/cleanup/` loads identically in production and JVM tests without touching `ModelBootstrapApplication` or Gradle.

### 2. Find the existing authority before proposing one

- Language decision: `CleanupLanguage` and `CleanupLanguagePolicy` (`cleanup/CleanupLanguage.kt`). Extended in place for canonical base-code aliases ("nb"/"nn" → "no", "cmn"/"yue" → "zh").
- Bundled cleanup data loading: `CleanupResources` (`cleanup/CleanupResources.kt`). Extended in place with lazy fail-open loaders for `ordinary-words.txt` (proposed), `first-names.txt` (proposed), and `phone-number-metadata.json` (proposed).
- Reference word tables: `CleanupReferenceTables` (`cleanup/CleanupReferenceTables.kt`). Extended in place.
- Neutral addresses & links: `NeutralAddresses` (`cleanup/NeutralAddresses.kt`) and `NeutralLinks` (`cleanup/NeutralLinks.kt`). Extended in place; helper passes split into focused `internal` files under `cleanup/` so no file becomes a god object.
- Start-word spoken punctuation: none exists on Android (grep for StartWord/Diktiere/Añade under `app/src/` returned 0 hits). New authority proposed: `SpokenPunctuationRules` (proposed) + `StartWordPunctuation` (proposed).
- Language-specific pass framework & passes (`LanguagePassCatalog` (proposed), `LanguageTextEdit` (proposed), `LanguageProtectedSpans` (proposed), `LanguageNumberGrammar` (proposed), `LanguageNumberParser` (proposed), `LanguageNumberStylePass` (proposed), `LanguageClockIdiomPass` (proposed), `LanguageHourFirstClockPass` (proposed), `LanguagePhoneMetadata` (proposed), `LanguagePhonePrefixPass` (proposed)): none exists on Android (grep under `app/src/` returned 0 hits). New authorities proposed under `cleanup/`.

### 3. Read prior attempts and live direction

- `plan-2026-12-21-text-quality-bundle.md` explicitly deferred other-language rules to this follow-up plan ("Agreed later plan, not built: other-language clean-up rules", recorded in `.claude/knowledge/current-state.md`).
- Catalog decision `android-language-gate-asks-from-the-english-side` (2026-09-03): unknown language (`CleanupLanguage.Unknown`) keeps English behaviour; established non-English (`CleanupLanguage.Known`) skips English rewrites. This plan preserves that decision verbatim.
- Catalog `cleanup_language` (external) rows: macOS ships start-word spoken punctuation for de/fr/es/it/pl/ru/pt (deliberately omitting nl because Parakeet writes "dicteerpunt" glued), `LanguageNumberStylePass` (external) for de, `LanguageClockIdiomPass` (external) for de/nl, `LanguageHourFirstClockPass` (external) for fr/es/it/pt, `LanguagePhonePrefixPass` (external) full for de and signed-only for fr/es/it/pt/nl/pl/sv/uk, and keeps `LanguageOrdinalPass` (external) unwired until German calendar/fixed-phrase/name authorities land.
- `DeterministicMacParityTest.kt:81` currently feeds `CleanupLanguage.Known("de")` for "neutral" rows because previously all non-English codes ran identical neutral-only passes; once German gains de-specific rules ("at"/"ät", percent, postcodes, clocks, phones), "neutral" rows must run under a registered-pass-free non-English code (e.g., `CleanupLanguage.Known("fi")`) while "de", "fr", "es", etc. run under their own `CleanupLanguage.Known(code)`.

### 4. Lifecycle, trust, and process boundaries

- **Process boundary:** `DeterministicCleanup.apply` runs both in `:polish` (`PolishService`) and in the default app process (`PolishFallback` / `recoverDeterministicText` recovery). Every new table in `CleanupResources` is immutable, lazily loaded, and fail-open (`null` if unreadable), so both processes initialize safely without shared mutable state or `ContentProvider` assumptions.
- **Locale boundary:** German domestic unsigned phone formatting reads `Locale.getDefault().country` only when the caller does not pass an explicit `homeRegion` (proposed) (normalized to 2 uppercase ASCII letters, else `null` = domestic formatting disabled). No Contacts or network reads.
- **Safety & crash boundary:** Every pass runs inside `DeterministicCleanup.apply`'s existing `TextSafety.isDeterministicSafe` + `RuntimeException`/`StackOverflowError` fail-open wrapper (`kotlin-patterns.md` RULE: fail-open-to-the-last-good-text). In PR 2/3, each language pass proposes edits against a fresh `LanguageTextSnapshot` (proposed) and `LanguageTextEditor` (proposed) applies all edits atomically or refuses the whole set — a pass failure never corrupts an earlier stage.
- **Visibility & exhaustive `when` boundary:** `scripts/check-visibility.py` requires all new top-level types under `app/src/main/java` to be `internal` or `private` and forbids `else ->` in `when` expressions over app enums/sealed types.

### 5. High-risk premises

| Premise | Evidence |
|---|---|
| `app/src/main/assets/cleanup/` files load in both Android APK and JVM unit tests with zero Gradle/Application edits | `ModelBootstrapApplication.kt:164` opens `cleanup/$name`; `app/build.gradle.kts:150` mounts `src/main/assets` as test resources; `CleaningParityOutcomeTest.kt:35` proves `CleanupResources.emoji` loads in JVM tests |
| No external `libphonenumber` (external) dependency exists in `app/build.gradle.kts`, and `phone-number-metadata.json` carries all territory "nationalPrefix", "nationalPrefixForParsing", "nationalPrefixTransformRule", type patterns, and "availableFormats" (`$NP`, `$FG`) needed for both international and domestic formatting | Read `app/build.gradle.kts:232-279` (no libphonenumber; `build.gradle.kts` and `THIRD-PARTY-NOTICES.txt` are outside exclusive `cleanup/` ownership); inspected macOS `phone-number-metadata.json` (254 territories, Apache-2.0, SHA-256 76d69e03...) |
| `ordinary-words.txt` (1.15 MB raw / 323 KB gzipped, SCOWL 2020.12.07) and `first-names.txt` (~20 KB raw) stay compact and compliant | Measured with `gzip -c \| wc -c`; SCOWL 2020.12.07 already in `app/src/main/assets/THIRD_PARTY_NOTICES.txt:1692`; `scowl-LICENSE.txt` and `libphonenumber-LICENSE.txt` ship alongside assets in `assets/cleanup/` |
| Existing `DeterministicCleanupTest` and `DeterministicCleanupLanguageTest` rows stay green with non-English start-word punctuation enabled | Read `DeterministicCleanupTest.kt:183`, `DeterministicCleanupTest.kt:361`, and `DeterministicCleanupLanguageTest.kt:139`: all three test English bare commands under `CleanupLanguage.Known("de")` ("comma", "open paren", "new line"), none carry German start word "Diktiere" |
| `DeterministicMacParityTest.kt:81` maps "neutral" to `CleanupLanguage.Known("de")` today | Read `DeterministicMacParityTest.kt:81`; verified "Wir sind 300 Leute ... um halb 10" and "Ich arbeite at example dot com" sit in macOS neutral controls and require a non-German neutral code ("fi") once German rules exist |
| Splitting into 4 stacked PRs keeps every PR well under the 20-file / 1,500-prod-line guardrail | Measured/estimated prod line counts: PR 1a ~1,250 lines (6 prod files), PR 1b ~850 lines (3 prod files), PR 2 ~900 lines (9 prod files), PR 3 ~750 lines (5 prod files) |

## 3. Design

### Generalization gate (`RULE: matcher-set-adversarial-tests`)

Every word list in this port (start-word forms, per-language refused email names, German/Dutch clock anchors and reviewed refusals, German number-style postcode suffixes, phone trigger tokens, and unsigned-number word classes) comes verbatim from macOS's empirically measured and panel-reviewed tables (b60e49a3be1d), never invented ad hoc. Direction of error: falsely rewriting ordinary prose destroys user-authored words (unrecoverable), whereas refusing a borderline case merely leaves spoken words intact; therefore every new pass fails closed on ambiguity, preserves protected spans, and carries paired positive + adversarial near-miss tests in every meaning-changing class.

### Stacked PR structure

#### PR 1a (`feat/other-language-cleanup-p1`): Neutral Addresses Parity + Route-First Whitespace Preservation

1. **Bundled reference lists (`app/src/main/assets/cleanup/`):**
   - Add `ordinary-words.txt` (proposed) + `scowl-LICENSE.txt` (proposed) (exact copy from macOS b60e49a3be1d, binary-searchable sorted ASCII list loaded lazily in `CleanupResources` as `OrdinaryEnglishWords` (proposed) with fail-open `null` → treats words as ordinary so nothing falsely joins).
   - Add `first-names.txt` (proposed) (the exact 2,826 lowercase names from macOS `InverseTextNormalizer+FirstNames.swift` (external), loaded lazily as `firstNames` (proposed) in `CleanupResources`).
   - Update `app/src/main/assets/cleanup/reference.json` with SHA-256 hashes and provenance for the new files.
2. **Neutral & other-language email/address parity (`CleanupReferenceTables.kt`, `NeutralAddresses.kt`, `NeutralLinks.kt`, `NeutralJoinedAddresses.kt` (proposed)):**
   - Port macOS `neutralSubset` (external) exact pass ordering for non-English takes (`language is CleanupLanguage.Known && language.code != "en"`, passing `german = language.code == "de"`), with one shared candidate-boundary guard rejecting written URL spans (schemes, `www.`, or scheme-less hosts with path/query/fragment) and spoken dot/dash/underscore/plus-tag prefixes across all email passes including saved-address overrides:
     1. `NeutralJoinedAddresses.fullNameAddresses` (proposed) (non-English full names like "Escribe a Juan Pérez arroba gmail.com" → "Escribe a juanperez@gmail.com", "Schreib mir an Lena Weber at birkwald.de" → "Schreib mir an lenaweber@birkwald.de", with sentinel `\u0001` protecting refused full names like "Mario di Rossi chiocciola verbena.it" and "Das Team Berlin at birkwald.de").
     2. `emails(..., neutral = true)` (updated with Czech/Slovak "zavináč", Ukrainian "собачка" + "точка", per-language talk-word refusals, and spoken dash/underscore/plus prefix refusal).
     3. `unicodeEmails` (updated with non-website at-words, wider joined TLD list on ready-dotted hosts, joined-host refusal, single-char/digit tail guard, full-name ending guard, and Portuguese "é" refusal).
     4. `gluedEmails` (updated with one-side-glued "chiocciola" without cue, Czech "zavináč" glued on one/both sides without cue, Polish "małpa"/"malpa" + Russian "sobaka" glued to dotted names, Italian "scrivimi" cue, and full-name ending check).
     5. `NeutralJoinedAddresses.joinedNeutralAddresses` (proposed) ("name at host.tld" on non-English takes + German "at"/"ät" with German cues/determiners/function/command refusals).
     6. Strip `\u0001` full-name sentinel marks.
     7. `NeutralLinks.normalizeSchemes` (proposed) (runs before lost-at-sign recovery so spoken protocol links win).
     8. `NeutralJoinedAddresses.lostAtSignAddresses` (proposed) (restores "@" written as "." or "-" for personal mail hosts or cued company hosts, never websites like "mail.google.com", "info.verbena.es" without cue, "marie-claire.fr", or query/path substrings of written URLs).
     9. `NeutralLinks.normalizeRest` (proposed) (paths, www hosts, and localhost ports).
     10. `SpokenIdentifiers.normalize(text, english = false)`.
   - Keep English `NeutralAddresses.normalize(text, neutral = false)` unchanged so all English rows retain exact parity.
3. **Route-first whitespace preservation in `DeterministicCleanup.kt`:**
   - Resolve `skipEnglishRewrites = CleanupLanguagePolicy.skipsEnglishRewrites(language)` BEFORE trimming `raw`.
   - Keep the current initial `raw.trim()` and final `formatText` on the English route (`!skipEnglishRewrites`).
   - On the known non-English route (`skipEnglishRewrites`), start with `val original = raw` and preserve its whitespace outside matched edits (no initial trim and no `formatText`, so `"\tVous êtes là ?"` stays byte-for-byte identical with fillers and Spoken punctuation off; if fillers removed a trailing token leaving a trailing space only where a filler sat, filler removal already consumes adjacent whitespace).
   - Run neutral subset (passing `german = language.code == "de"`).

#### PR 1b (`feat/other-language-cleanup-p1b`, stacked on PR 1a): Start-Word Spoken Punctuation

1. **Start-word spoken punctuation (`SpokenPunctuationRules.kt` (proposed), `StartWordPunctuation.kt` (proposed)):**
   - Port `SpokenPunctuationCommand` (proposed), `SpokenPunctuationRole` (proposed), `SpokenSymbolSpacing` (proposed), `SpokenPunctuationRule` (proposed), and the 7 language tables (de, fr, es, it, pl, ru, pt) + default start words ("Diktiere", "Place", "Añade", "Metti", "Dyktuj", "Вставить", "Escreva").
   - Port `StartWordPunctuation.apply` (proposed) faithfully:
     - Portuguese default start-word hyphen separation ("escreva-vírgula", "escreva-ponto", U+2010, standalone bounds).
     - Symbol pass first (opens, closes, joins, spaced; pause comma absorption; French guillemet no-break space preservation).
     - Repeated-command merging.
     - Longest-form-first horizontal-whitespace matching with NFC/NFD canonical equivalence without normalizing surrounding text.
     - Preceding recognizer-mark removal with per-language protected-dot abbreviations (common, de, fr, es, it), digit ordinals ("1. Diktiere Komma"), initials, and adjacent-command stacking protection.
     - French guillemet no-break space before marks (excluding Russian bare `«`).
     - Post-rewrite sentence capitalization skipping whitespace, opening punctuation (`¿`, `¡`, `«`, `<`, `#`, `~`, Unicode Ps/Pi), and protected sentinels.
     - Returns `StartWordPunctuationResult` (proposed) carrying `text`, `rulesFired` (proposed), and `spokenFinalFullStop`.
2. **Wiring in `DeterministicCleanup.kt`:**
   - After the neutral subset on `skipEnglishRewrites`, when `options.spokenPunctuation` is `true` and `SpokenPunctuationRules.defaultStartWord(language.code)` (proposed) is non-null, run `StartWordPunctuation.apply` (proposed) with the language's default start word, propagate `spokenFinalFullStop` into `punctuationFinalFullStop` (so Casual mode preserves spoken final periods), and emit `trace("punctuation", value)`.
   - Keep `TextSafety.isDeterministicSafe` enforcing non-blank output (so a lone "Diktiere neue Zeile" safely retains its words, matching Android's English "new line" behaviour).

#### PR 2 (`feat/other-language-cleanup-p2`, stacked on PR 1b): Language-Pass Foundation + Number Style + Clocks

1. **Shared immutable pass engine (consolidated owner):**
   - `LanguagePassCatalog.kt` (proposed): consolidates macOS's `LanguageRuleRegistry` (external) and `LanguagePassCatalog` (external) into one immutable owner mapping canonical non-English base language code to ordered passes (`passes(forBaseCode)` and `apply(text, baseCode, homeRegion)`). In PR 2 it registers `de`, `nl`, `fr`, `es`, `it`, `pt` (the 6 languages with active PR 2 passes); PR 3 adds `pl`, `sv`, `uk` when phone passes arrive. Builds passes lazily once and fails closed if any rule table fails validation.
   - `LanguageProtectedSpans.kt` (proposed): UTF-16 chunking on Unicode whitespace, address/number/money/measurement classification, unit and temperature/percent unit predicates.
   - `LanguageTextEdit.kt` (proposed): `LanguageTextSnapshot` (proposed) (UTF-16 offsets, FNV-1a content identity, `BreakIterator` extended grapheme boundaries), `LanguageTextEdit` (proposed) with permission variants (`Plain` (proposed), `RegroupsDigits` (proposed), `ReplacesClockChunks` (proposed), `RewritesNumberAndUnit` (proposed)), and atomic `LanguageTextEditor.apply` (proposed) re-verifying every permission and protected span.
   - `LanguageNumberData.kt` (proposed), `LanguageNumberGrammar.kt` (proposed), `LanguageNumberParser.kt` (proposed): German (0..99 cardinals, 1..31 ordinals in base/"-n"/"-r" retained solely for `LanguageClockIdiomPass` (proposed) continuation checks, 1..12 clock hours) and Dutch (0..99 cardinals, "een" article form) lexicons + complete-span parser with exact UTF-16 (128) and token (8) bounds.
2. **Shipped passes:**
   - `LanguageNumberStylePass.kt` (proposed): German "Prozent" → "%" and dotted 5-digit postcodes after street+house or "PLZ"/"Postleitzahl" before a capitalized city.
   - `LanguageClockIdiomPass.kt` (proposed): German (":" separator, 7 templates, 5 anchors, 3 reviewed literal refusals, capitalized noun gate, glued anchors like "bishalb sechs") and Dutch ("." separator, 7 templates, 11 anchors, "een" article-hour guard, "vijf voor twaalf" excluded).
   - `LanguageHourFirstClockPass.kt` (proposed): Spanish (":"), Italian (":", glued "all'"/"dall'"/"l'"), French ("h", required hour markers "heure"/"heures"/"8h", "midi"/"minuit"), Portuguese ("h", "meio-dia"/"meia-noite"), plus minute-first "a un cuarto para las 8" / "às 20 para as 4".
3. **Wiring in `DeterministicCleanup.kt`:**
   - On `skipEnglishRewrites` (`language is CleanupLanguage.Known`), run `LanguagePassCatalog.apply` (proposed) between neutral addresses/identifiers and `StartWordPunctuation` (proposed), matching macOS `InverseTextNormalizer+Language.swift` (external) order (neutral subset → number style → phone (PR 3) → minute-first clock → hour-first clock → start-word punctuation).

#### PR 3 (`feat/other-language-cleanup-p3`, stacked on PR 2): International & German Domestic Phone Prefixes

1. **Bundled metadata asset (`app/src/main/assets/cleanup/`):**
   - Copy macOS's exact `phone-number-metadata.json` (proposed) (SHA-256 76d69e03de3b98f8c365c802365e786726aa48be93551f4ea9bbc8df62be1944, Google libphonenumber v9.0.40) and `libphonenumber-LICENSE.txt` (proposed), pinned in `app/src/main/assets/cleanup/reference.json`.
2. **Pure-Kotlin metadata adapter (`LanguagePhoneMetadata.kt` (proposed)):**
   - Because `app/build.gradle.kts` and `THIRD-PARTY-NOTICES.txt` are outside exclusive `cleanup/` ownership (zero new Maven dependencies allowed in this stack), implement a self-contained, thread-safe adapter directly over the pinned v9.0.40 `phone-number-metadata.json` (proposed) loaded lazily via `CleanupResources` + `kotlinx.serialization.json`, probing "+4930123456" on load so undecodable JSON reports unavailable.
   - **International parsing (`international(digits)`):** Accept 2..15 ASCII digits only. After extracting the exact assigned calling code, validate the unchanged national digits across the territories that share that code: use territory "leadingDigits" where present and check the remaining territories' number-type patterns (fixed-line, mobile, toll-free, premium-rate, shared-cost, personal, VoIP, pager, UAN, voicemail) and possible lengths before refusing the number (e.g., `16047291846` matches Canada even though Canada has no territory-level "leadingDigits" and US patterns reject `6047291846`). If the unchanged national digits match no territory for the calling code, check whether stripping a sharing territory's "nationalPrefixForParsing"/"nationalPrefix" (with optional "nationalPrefixTransformRule") produces a valid NSN (e.g., British `4402070313000` where stripping trunk `0` yields valid `2070313000`): if so, return `DigitsChanged` (proposed); otherwise return `NotANumber` (proposed). Use the calling code's "mainCountryForCode" territory for international formatting (or its sole territory for an unshared code), applying "intlFormat" when present and not `"NA"` else "format", converting hyphens to spaces after `"+<cc> "`, and assert every emitted ASCII digit equals `digits` verbatim.
   - **Domestic national parsing (`national(digits, region)`):** Accept 2..15 ASCII digits and 2-letter uppercase ISO 3166 `region`. Look up that single region's territory; strip its "nationalPrefixForParsing" (or "nationalPrefix", applying "nationalPrefixTransformRule" when present) to derive the NSN; validate that the NSN belongs to that region's general + type patterns and possible lengths (never falling back to another region). Format using the matching "numberFormat" rule, expanding `$NP` (the territory's "nationalPrefix") and `$FG` (`$1`) in "nationalPrefixFormattingRule" (falling back to the territory-level default "nationalPrefixFormattingRule", or prepending "nationalPrefix" when a trunk prefix was stripped and the rule carries no `$NP`), keeping the region's verbatim punctuation (spaces, hyphens, brackets). Assert every emitted ASCII digit equals `digits` verbatim (e.g., `030 86 0800` → `030 860800` for `DE`, unchanged when `homeRegion` is `null`; `(02) 9374 4000` for `AU`; `(212) 555-1234` for `US`), else return `DigitsChanged` (proposed).
   - **Verification gate:** Validate the adapter against every single case in macOS `LanguagePhoneMetadataTests.swift` (external), `LanguagePhonePrefixPassTests.swift` (external), and `LanguagePhoneSignedLanguagesTests.swift` (external) — specifically requiring `16047291846` → `"+1 604 729 1846"`, `030 86 0800` → `030 860800` for DE, unchanged with no home region, and `4402070313000` refused as `DigitsChanged` (proposed).
3. **Phone prefix pass (`LanguagePhonePrefixPass.kt` (proposed)):**
   - Ports `LanguagePhonePrefixRules` (proposed) (German full signed + unsigned + domestic; signed-only for es, fr, it, nl, pl, pt, sv, uk) and `LanguagePhonePrefixPass` (proposed) (spoken trigger, glued trigger, written "+" with non-space separators, thousands-grouped amount guard #3503, 7-15 digit sign-only fallback, and German unsigned international + domestic gates).
   - Wired into `LanguagePassCatalog` (proposed) right after number style and before minute-first clock, adding `pl`, `sv`, `uk` to the catalog.

### Rejected alternatives

- **Single monolithic PR (~2,450 prod lines):** Violates the 1,500-prod-line / 20-file PR guardrail and makes Codex review noisy. Stacked PRs land value incrementally and keep each diff small.
- **Adding Google libphonenumber Maven dependency to `app/build.gradle.kts`:** Outside exclusive `cleanup/` file ownership, adds a new Maven supply-chain dependency + `THIRD-PARTY-NOTICES.txt` churn + R8/ProGuard surface. Parsing the exact pinned 365 KB `phone-number-metadata.json` (proposed) with full trunk-prefix and `$NP`/`$FG` support keeps dependencies zero and matches macOS's exact v9.0.40 pin.
- **Porting unwired `LanguageOrdinalPass` (external):** Converts 0 ordinals in production on macOS pending German calendar/fixed-phrase/name authorities; omitting dead code shrinks PR 2 cleanly.
- **Running non-English rules when `language == CleanupLanguage.Unknown`:** Violates catalog decision `android-language-gate-asks-from-the-english-side` and would corrupt English prose containing foreign words ("plus", "point", "at").

## 3b. Ownership justification

*All new neutral-address, start-word spoken-punctuation, and per-language normalization passes will live in `app/src/main/java/com/envi/wispr/cleanup/` behind `DeterministicCleanup.apply` because `DeterministicCleanup` is already the single deterministic text-cleanup owner consumed by both `:polish` (`PolishService`) and the app process (`PolishFallback` / `recoverDeterministicText`). The alternative was wiring separate steps inside `PolishPipeline` or `PolishService`, which would split cleanup provenance (`spokenFinalFullStop`, `TextSafety`, `trace`) across multiple layers and risk divergence between live polish and fallback recovery.*

## 4. Contract deltas

- `DeterministicCleanup.apply`: semantic behaviour expands for `language is CleanupLanguage.Known` (non-English): resolves language route before trimming; preserves original whitespace outside matched edits (skips English initial trim and final `formatText`); runs updated neutral addresses (with `german = code == "de"`), language-specific passes via `LanguagePassCatalog` (proposed) (de, nl, fr, es, it, pt in PR 2; plus pl, sv, uk in PR 3), and opt-in start-word spoken punctuation (de, fr, es, it, pl, ru, pt, reporting `spokenFinalFullStop = true` when a spoken period ends the take). Signature remains backward-compatible (optional `homeRegion` (proposed) defaulted to `Locale.getDefault().country` in PR 3).
- `CleanupResources`: gains lazy fail-open properties `ordinaryEnglishWords` (proposed), `firstNames` (proposed) (PR 1), and `phoneNumberMetadataStream` (proposed) (PR 3). Existing `emoji` and `british` contracts are unchanged.
- `NeutralAddresses.normalize`: gains `german: Boolean = false` and `savedAddresses` (proposed) (`Set<String> = emptySet()`) parameters with backward-compatible defaults; internal callers on the English route (`neutral = false`) keep exact prior behaviour.
- `NeutralLinks`: splits `normalize` into `normalizeSchemes` (proposed) and `normalizeRest` (proposed) (keeping `normalize` delegating both) so lost-at-sign recovery runs between protocol links and path/www/port links, matching macOS.
- All new types in `cleanup/` are `internal`.

## 5. End-to-end state and lifecycle audit

| Population | Answer |
|---|---|
| `CleanupLanguage` states entering `DeterministicCleanup.apply` | `CleanupLanguage.Unknown` (English route, unchanged); `CleanupLanguage.Known("en")` (English route + extra English fillers, unchanged); `CleanupLanguage.Known(code)` for code in {de, fr, es, it, pt, nl, pl, sv, uk} (neutral subset + language passes + start-word punctuation if supported & enabled); `CleanupLanguage.Known(other)` e.g. ru, cs, fi, ja (neutral subset + start-word punctuation for ru if enabled). |
| Processes calling `DeterministicCleanup.apply` | `:polish` (`PolishService.kt:618`, `PolishService.kt:619`, `PolishService.kt:644` via `PolishPipeline.run`), default process (`PolishFallback.kt:36`, `DeterministicText.kt:55`, `CasualEnding.kt:63`). Both processes install `CleanupResources.installAssetReader` in `ModelBootstrapApplication.kt:164` (`onCreate` runs in every process). |
| Bundled asset load states (`CleanupResources`) | Loaded & valid; missing/IO error (returns `null`, fail-open); malformed JSON in `phone-number-metadata.json` (probed on "+4930123456", latched to unavailable, pass skips conversions). |
| `spokenFinalFullStop` producers | English bare period/full stop (`DeterministicCleanup.kt:301`) and non-English start-word period (`StartWordPunctuation.kt` (proposed) in PR 1). Casual mode (`CasualEnding.kt:20`) preserves the final period for both. |
| `LanguageTextEditor` edit-set outcomes | Empty edits (no-op); valid disjoint edits within bounds & grapheme boundaries respecting permissions (applied atomically); any stale/out-of-bounds/split-grapheme/overlapping/protected-span/digit-changed/invalid-clock edit (whole pass refused, previous stage output kept). |
| `TextSafety` interactions | Large legitimate contractions from start-word punctuation ("alpha Diktiere Fragezeichen" → "alpha?") pass because `punctuationChanged` passes `allowLargeContraction = true`; lone break commands ("Diktiere neue Zeile" → newline) are blank and safely rejected by `TextSafety.isDeterministicSafe`, keeping original words. |

## 6. Downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| Non-English `DeterministicCleanup.apply` | `PolishPipeline.run` (`PolishPipeline.kt:41`) | Receives old neutral text, `spokenFinalFullStop = false` | Receives updated neutral/language/start-word text and accurate `spokenFinalFullStop` | No | `PolishPipelineTest`, new multilingual tests |
| Non-English `spokenFinalFullStop` | `CasualEnding` (`CasualEnding.kt:20`, `CasualEnding.kt:63`), `TakePolishController.kt:391` | Always stripped final period on non-English takes unless ordinal/abbr | Keeps final period when user said "Diktiere Punkt" / "Añade punto" / etc. | No | Unit test through `PolishPipeline.run` + `CasualEnding` |
| Non-English `trace` punctuation event | `PolishService.kt:616` | Never emitted for non-English | Emitted to local `TakeLog` when start-word punctuation runs (zero logcat/telemetry) | No | Unit test with `trace` observer |
| `NeutralAddresses` neutral vs English | `DeterministicCleanup.kt:279`, `DeterministicCleanup.kt:307` | Calls `normalize(value, neutral = false)` on English, `true` on neutral | Passes `german = language.code == "de"` on neutral; English untouched | Yes | `DeterministicMacParityTest`, `OtherLanguageNeutralAddressesTest` (proposed) |
| `DeterministicMacParityTest` "neutral" rows | `DeterministicMacParityTest.kt:81` | Mapped "neutral" to `CleanupLanguage.Known("de")` | Maps "neutral" to `CleanupLanguage.Known("fi")`, explicit codes ("de", "es", etc.) to `Known(code)` | Yes | `DeterministicMacParityTest` |
| `CleanupResources` new assets | `ModelBootstrapApplication.kt:164` | Reads `assets.open("cleanup/$name")` | Unchanged; automatically serves new files under `assets/cleanup/` | No | Asset-load unit tests |

## 7. Failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| New bundled asset missing or unreadable | `CleanupResources` | `NeutralJoinedAddresses` / `LanguagePhoneMetadata` | Conservative fallback: ordinary-word check treats all words as ordinary; phone pass skips regrouping; user gets uncorrupted dictated text | None | None needed |
| `LanguageTextEditor` refuses an edit set | Any PR 2/3 language pass | `LanguagePassCatalog` (proposed) | Output of previous completed stage (neutral subset or earlier pass) | None | None |
| Regex `RuntimeException` or `StackOverflowError` | Any pass | `DeterministicCleanup.apply` | `lastGood` completed stage (`recovered = true`) | None | None |
| `TextSafety` rejects output (e.g. lone break command producing blank) | `TextSafety.isDeterministicSafe` | `DeterministicCleanup.apply` | `lastGood` (original spoken words preserved) | None | None |
| ML Kit abstains (confidence below 0.90f) on short 2-3 word foreign phrase | `CleanupLanguagePolicy` | `PolishService` / `PolishFallback` | Existing `CleanupLanguage.Unknown` path (known limit, unchanged) | None | None |

No new user-facing error copy is introduced.

## 8. Caller-visible signals audit

- `CleanupResult.spokenFinalFullStop`: now `true` when non-English start-word punctuation converts a final period command (followed only by whitespace or break commands), matching English bare period/full stop.
- `CleanupResult.changed`: `true` whenever any neutral, language, or start-word pass modifies the text.
- `CleanupResult.recovered`: unchanged (`true` only on exception or `TextSafety` refusal).
- Internal full-name sentinel (`\u0001`): strictly internal to `NeutralAddresses`/`NeutralJoinedAddresses`, always stripped before returning (and guarded by `TextSafety.isDeterministicSafe` control-char check).

## 9. Fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Missing `ordinary-words.txt` | Treat word as ordinary (`true`) | `OrdinaryEnglishWords` (proposed) | Matches macOS fail-closed default | Always safe | n/a | `NeutralJoinedAddresses` (proposed) |
| Missing `first-names.txt` | `emptySet()` | `CleanupResources` | Prevents unverified full-name joins | Always safe | n/a | `NeutralAddresses` |
| Missing/corrupt `phone-number-metadata.json` | Unavailable | `LanguagePhoneMetadata` (proposed) | Prevents unvalidated digit rewrites | Probe "+4930123456" succeeds | Pass skips edits | `LanguagePhonePrefixPass` (proposed) |
| Refused language-pass edit set | Previous output | `LanguageTextEditor` (proposed) | Atomic all-or-nothing guarantee | `LanguageEditOutcome.Applied` (proposed) | Keep prior stage text | `LanguagePassCatalog` (proposed) |
| Unsafe or throwing stage | `lastGood` | `DeterministicCleanup.apply` | Heart-and-limbs floor | `TextSafety.isDeterministicSafe` | `original` | `PolishPipeline` |

## 10. File-by-file changes

All production Kotlin paths are under `app/src/main/java/com/envi/wispr/cleanup/`; assets under `app/src/main/assets/cleanup/`; tests under `app/src/test/java/com/envi/wispr/cleanup/` and `app/src/test/resources/cleanup/`.

**PR 1a (`feat/other-language-cleanup-p1`):**
- `app/src/main/assets/cleanup/ordinary-words.txt` (proposed), `scowl-LICENSE.txt` (proposed), `first-names.txt` (proposed), `reference.json`
- `app/src/main/java/com/envi/wispr/cleanup/CleanupResources.kt`
- `app/src/main/java/com/envi/wispr/cleanup/CleanupReferenceTables.kt`
- `app/src/main/java/com/envi/wispr/cleanup/NeutralLinks.kt`
- `app/src/main/java/com/envi/wispr/cleanup/NeutralAddresses.kt`
- `app/src/main/java/com/envi/wispr/cleanup/NeutralJoinedAddresses.kt` (proposed)
- `app/src/main/java/com/envi/wispr/cleanup/DeterministicCleanup.kt`
- Tests: `DeterministicMacParityTest.kt`, `OtherLanguageNeutralAddressesTest.kt` (proposed)

**PR 1b (`feat/other-language-cleanup-p1b`, stacked on PR 1a):**
- `app/src/main/java/com/envi/wispr/cleanup/SpokenPunctuationRules.kt` (proposed)
- `app/src/main/java/com/envi/wispr/cleanup/StartWordPunctuation.kt` (proposed)
- `app/src/main/java/com/envi/wispr/cleanup/DeterministicCleanup.kt`
- Tests: `StartWordPunctuationTest.kt` (proposed)

**PR 2 (`feat/other-language-cleanup-p2`, stacked on PR 1b):**
- `app/src/main/java/com/envi/wispr/cleanup/CleanupLanguage.kt` (canonical "nb"/"nn" → "no", "cmn"/"yue" → "zh")
- `app/src/main/java/com/envi/wispr/cleanup/LanguagePassCatalog.kt` (proposed)
- `app/src/main/java/com/envi/wispr/cleanup/LanguageProtectedSpans.kt` (proposed)
- `app/src/main/java/com/envi/wispr/cleanup/LanguageTextEdit.kt` (proposed)
- `app/src/main/java/com/envi/wispr/cleanup/LanguageNumberData.kt` (proposed)
- `app/src/main/java/com/envi/wispr/cleanup/LanguageNumberGrammar.kt` (proposed)
- `app/src/main/java/com/envi/wispr/cleanup/LanguageNumberParser.kt` (proposed)
- `app/src/main/java/com/envi/wispr/cleanup/LanguageNumberStylePass.kt` (proposed)
- `app/src/main/java/com/envi/wispr/cleanup/LanguageClockIdiomPass.kt` (proposed)
- `app/src/main/java/com/envi/wispr/cleanup/LanguageHourFirstClockPass.kt` (proposed)
- `app/src/main/java/com/envi/wispr/cleanup/DeterministicCleanup.kt`
- Tests: `LanguageProtectedSpansAndEditorTest.kt` (proposed), `LanguageNumberAndStyleTest.kt` (proposed), `LanguageClockPassesTest.kt` (proposed), `DeterministicMacParityTest.kt`

**PR 3 (`feat/other-language-cleanup-p3`, stacked on PR 2):**
- `app/src/main/assets/cleanup/phone-number-metadata.json` (proposed), `libphonenumber-LICENSE.txt` (proposed), `reference.json`
- `app/src/main/java/com/envi/wispr/cleanup/CleanupResources.kt`
- `app/src/main/java/com/envi/wispr/cleanup/LanguagePhoneMetadata.kt` (proposed)
- `app/src/main/java/com/envi/wispr/cleanup/LanguagePhonePrefixPass.kt` (proposed)
- `app/src/main/java/com/envi/wispr/cleanup/LanguagePassCatalog.kt` (proposed)
- `app/src/main/java/com/envi/wispr/cleanup/DeterministicCleanup.kt`
- Tests: `LanguagePhoneMetadataTest.kt` (proposed), `LanguagePhonePrefixPassTest.kt` (proposed), `DeterministicMacParityTest.kt`

## 11. Testing

1. **Class of every new test:** Product Outcome for every user-visible formatting/punctuation/address/clock/phone row (when it fails, a non-English speaker gets unformatted addresses/times/phones/punctuation or mangled prose); Drift Guard for `LanguagePassCatalog` (proposed) membership and asset SHA-256 pins.
2. **Reverts that turn tests red:** Named per row in §11.2.
3. **Deliberately NOT tested here:** Live ASR recognition accuracy of foreign speech or ML Kit confidence calibration on physical hardware (owned by emulator/phone UAT and previous #107 qualification).

### 11.1 Hardware UAT spec

- **Subsystem:** limb (deterministic text cleanup).
- **Recipe:** Hand off each reviewed PR branch to `@uat-verifier` for Phase 3 + emulator verification; founder phone pass runs with **AI polish off** and Detailed local take log enabled, comparing the local `raw_arrived` transcript (`DictationSessionCoordinator.kt:1038-1041`), cleanup output, and exact text inserted in the target editor:
  - **PR 1a:** Spanish ready-dotted email ("Escribe a ventas arroba verbena.com") and French whitespace control ("Comment ça va ?") with AI polish off.
  - **PR 1b:** German spoken period on a sentence ending in a word, with Spoken punctuation on and off; with Casual mode on, "Wir treffen uns morgen Diktiere Punkt" lands as "Wir treffen uns morgen." and recognizer-only "Wir treffen uns morgen." lands as "Wir treffen uns morgen".
  - **PR 2:** German postcode ("Meine Adresse ist Hauptstraße 12 10.115 Berlin."), German and Spanish clock idioms ("Wir treffen uns um halb sieben", "La reunión empieza a las 8 y cuarto"), including the combined German clock + spoken punctuation case ("Wir treffen uns um halb sieben Diktiere Punkt" → "Wir treffen uns um 6:30.").
  - **PR 3:** French international number ("Vous pouvez me joindre au plus 33 612 34 56 78.") and German domestic number ("030 86 0800" in a natural German sentence) with device region DE.
  - If `raw_arrived` already contains the expected target formatting from ASR, record that trial as inconclusive for cleanup and re-run with a natural utterance whose raw transcript still carries the spoken words. Use a longer natural utterance if language detection abstains.
- **Expected observation:** `raw_arrived` carries the spoken form, cleanup transforms it cleanly, and the exact formatted text lands in the target field; ordinary prose controls ("der springende Punkt", "jeg tror at northwind.com er nede", "São mais 1.000.000 de pessoas.") stay untouched.
- **Phone state to restore afterwards:** Spoken punctuation toggle, Casual mode toggle, AI polish toggle, Detailed local log toggle, and device region (if altered).

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `DeterministicMacParityTest` (all 9,390+ rows + refreshed neutral rows) | Product outcome | English and neutral parity with macOS b60e49a3be1d | Revert `NeutralAddresses` or `DeterministicCleanup` changes |
| `OtherLanguageNeutralAddressesTest` (proposed) | Product outcome | Ready-dotted "arroba"/"arobase"/"chiocciola"/"apenstaartje"/"собака"/"zavináč", full-name, German "at"/"ät", lost "@", leading whitespace byte-identity (`"\tVous êtes là ?"`), and adversarial prose controls | Revert any of the 4 address passes, whitespace preservation, or talk-word refusals |
| `StartWordPunctuationTest` (proposed) | Product outcome | All 7 languages (de/fr/es/it/pl/ru/pt) marks, breaks, symbols, recognizer marks, repeated merge, Portuguese "escreva-", NFC/NFD preservation, non-ASCII safety, Casual-mode `spokenFinalFullStop`, and bare-word prose controls | Remove start-word wiring or Portuguese separator or drop-mark logic |
| `LanguageProtectedSpansAndEditorTest` (proposed) | Product outcome | Grapheme boundaries, stale/overlap/protected-span/digit-change refusals, atomic rollback | Remove `LanguageTextEditor` permission re-check |
| `LanguageNumberAndStyleTest` (proposed) | Product outcome | German & Dutch cardinals/clock hours/ordinals, German percent and dotted postcode fixes + prose controls | Revert `LanguageNumberStylePass` or grammar |
| `LanguageClockPassesTest` (proposed) | Product outcome | German/Dutch minute-first clocks and fr/es/it/pt hour-first clocks + noon/midnight/duration/noun-gate/idiom ("vijf voor twaalf") controls | Revert `LanguageClockIdiomPass` or `LanguageHourFirstClockPass` |
| `LanguagePhoneMetadataTest` (proposed) & `LanguagePhonePrefixPassTest` (proposed) | Product outcome | Pinned v9.0.40 metadata SHA-256, international & domestic formatting (`16047291846` → `"+1 604 729 1846"`, `030 86 0800` → `030 860800` for DE, unchanged with no home region, AU/US national formats), digit-preservation guard ("4402070313000" refused as `DigitsChanged`), #3503 thousands amount guard, 9 languages | Revert `LanguagePhoneMetadata` shared-calling-code / trunk-prefix handling or `LanguagePhonePrefixPass` |

## 12. Blast radius & rollback

- **Touched:** `app/src/main/java/com/envi/wispr/cleanup/**`, `app/src/main/assets/cleanup/**`, `app/src/test/java/com/envi/wispr/cleanup/**`, `app/src/test/resources/cleanup/**`, and this plan file.
- **Deliberately NOT touched:** `paste/`, `insertion/`, `vocabulary/`, `ui/`, `settings/`, `polish/`, `audio/`, `asr/`, `recovery/`, `build.gradle.kts`, AIDL interfaces, Room schema.
- **Rollback:** Revert PR 3, PR 2, PR 1b, and/or PR 1a cleanly in reverse order; no persisted user data, database schema, or preference keys are altered.

## 13. Ship criteria specific to THIS change

**Target:** Pass if 0 failures across the refreshed macOS other-language parity suite and full unit-test suite (0 failures, 0 errors, 0 skips) | Verify: `scripts/measure-tests.sh`

- [ ] Spanish/French/Italian/Dutch/Polish/Russian/Czech/German spoken and ready-dotted emails format cleanly while ordinary sentences, websites, and leading/French whitespace stay untouched (PR 1a).
- [ ] Spoken punctuation with default start words works in German, French, Spanish, Italian, Polish, Russian, and Portuguese without touching ordinary prose or stripping Casual-mode spoken final full stops (PR 1b).
- [ ] German percent/postcodes, German/Dutch minute-first clock times, and French/Spanish/Italian/Portuguese hour-first clock times format cleanly while durations, counts, and idioms stay untouched (PR 2).
- [ ] International plus phone numbers in 9 languages and German unsigned/domestic phone numbers (`030 86 0800` → `030 860800` for DE) format cleanly with zero digits added or lost (PR 3).

## 13b. Known limits

- Spoken punctuation toggle copy (`ui/TranscriptionScreen.kt`) currently shows only English examples, and custom start-word Settings UI / bare-command overrides are not exposed yet (`ui/` and `settings/` are outside this plan's exclusive `cleanup/` ownership). Routed to `@coordinator` as a follow-up UI change sourcing examples directly from `SpokenPunctuationRules` (proposed).
- User saved-email addresses from `vocabulary/` are not yet wired into `NeutralAddresses` (`savedAddresses` defaults to empty; parameter is ready for a follow-up wiring PR).
- `LanguageOrdinalPass` (external) is omitted from this stack, matching macOS #1677 (unwired in production pending German month, fixed-phrase, and proper-name authorities).
- A dictation consisting solely of a non-English line/paragraph break command (e.g. "Diktiere neue Zeile") keeps its spoken words under Android's `TextSafety.isDeterministicSafe` blank-output guard, matching Android's English "new line" behaviour (`plan-2026-12-21-text-quality-bundle.md` §13b).
- Very short non-English utterances (roughly 2-3 words) that score below ML Kit's 0.90f confidence floor abstain to `CleanupLanguage.Unknown` and take the English route, unchanged from #107.
- Languages without a number grammar (fr, es, it, pt, pl, sv, uk) refuse written operands before the spoken plus word ("2 plus 48 ..."), not spelled-out operands ("dwa plus 48 ..."), matching macOS #1677 known limit; every digit is kept.
- Dutch spoken punctuation is deliberately not offered (matching macOS #1677: Parakeet writes "dicteerpunt" glued).
- Root `THIRD-PARTY-NOTICES.txt` / `app/src/main/assets/THIRD_PARTY_NOTICES.txt` mention for `phone-number-metadata.json` (Apache-2.0) is routed to `@coordinator` as a follow-up because those files sit outside `cleanup/` ownership; `app/src/main/assets/cleanup/libphonenumber-LICENSE.txt` ships beside the asset in PR 3.

## 14. Open questions

None. Scope, stacked PR split, and non-goals are grounded directly in `plan-2026-12-21-text-quality-bundle.md`, macOS b60e49a3be1d, and Round-1 Codex plan review.

## 15. Related

`docs/feature-requests/plan-2026-12-21-text-quality-bundle.md`, `PAR-042`, `PAR-044`, macOS #1677, #2450, #3226, #3233, #3503, #3594, #3737, #3738, #5065, #5620, #5632, #5643.
