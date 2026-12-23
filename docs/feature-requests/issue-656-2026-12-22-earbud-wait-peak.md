# Issue #656: record how loud the earbud wait got (2026-12-22)

GitHub issue: `#656` (Part of). Tier: MEDIUM. Status: APPROVED (oversight, 2026-12-22; founder yes to the field and its wording).

**Lane:** Code

**PAR rows closed:** none.

**Hardware UAT:** Y. Success: a forced earbud take's row carries `earbud_wait_peak`. An emulator cannot show a
Bluetooth microphone, so this is proven by tests only here.

Consolidation: none. The value joins the existing `EarbudFacts` path.

## Preface — User Rubric

Persona: Marcus Weber, a sales director dictating between calls with earbuds in.
1. Wants a three line reply sent. 2. "I talk, it types." 3. Lips bubble, voluntary.
4. Messaging and email. 5. "Running ten late." "Send me the deck tonight." "Call you at four." "Approved." "Thursday works."
6. He notices nothing new. 7. A report that carries more than the privacy page says.
8. Turns telemetry questions to the privacy page. 9. The page names the value in plain words.

Cross-persona: no disagreement; nothing on screen changes except the privacy sentence.

## 0. TL;DR

On earbud takes where the live deadline passes and the take is forced, record one bucketed "loudest sample
during the wait" so the 2027-01-05 read can tell a silent link from a quiet one.

## 1. Problem

Public builds 384 to 393: 8 earbud takes on 3 installs reached the forced start and nothing says whether any
audio arrived. Data: `artifact:enviouswispr-android/20261222-221250-earbud-data-656-1aab/`.

## 2. Goals and non-goals

Goal: a forced earbud take carries `earbud_wait_peak` when its route gave at least one countable sample.
Non-goals: any change to the gate, its bar or its timings.

## 2.5 Grounding brief

`LiveGate.offer` (capture thread) -> `TakeRoute.earbudFacts` -> `EarbudFacts.encode` ->
`ITakeListener.onEarbudFacts(String, int[])` -> `AnalyticsEvent` -> `PostHogSchema` / `PayloadSanitizer`.
The AIDL signature does not change: the value is one more code in the existing array, and `decode` reads a
short array as not measured. The gate runs on the capture thread: no lock, no allocation, no log added.

## 3. Design

`LiveGate.waitPeak` (proposed): the largest absolute sample among admissible reads while waiting, or -1 when
none was countable (a local in the loop, one `@Volatile` write per read). `WaitPeak` (proposed), closed:
`zero` (0), `below_bar` (1 to 9, under `LIVE_PEAK`), `over_bar` (10 and above). `TakeRoute` fills it only when
the gate ended `FORCED`. None stays absent, never `zero`.

`zero` = no audio arrived; `below_bar` = link open, near silent; `over_bar` = isolated sound that never held (a
connection click reaches 155, so not speech). It cannot by itself prove noise suppression.

`TELEMETRY_SUMMARY` gains, after "how they connected": "how loud their microphone got while the app waited for
it". The website privacy policy (Mac repo) gets the same words in its own PR, live before the public build that
carries the field.

## 3b. MANDATORY — ownership justification

The peak lives on `LiveGate` because it already reads every waiting sample.

## 4. MANDATORY — contract deltas

`EarbudFacts` gains `waitPeak` (proposed): null = not forced, no countable sample, or an older capture process.

## 5. MANDATORY — state and lifecycle audit

Deadline fires as the gate opens: `onDeadline` runs only while `WAITING`. Refused and cancelled takes are not
`FORCED`, so they carry no value. Process death of `:audio`: no facts, as today.

## 6. MANDATORY — downstream consumer matrix

| Delta | Consumer | Required | Code | Verified by |
|---|---|---|---|---|
| `earbud_wait_peak` (proposed) | event, schema, sanitizer | closed tokens only | yes | schema and facts tests |
| same | Privacy page | names it | yes | `PrivacyPageSentencesTest` |

## 7. MANDATORY — failure modes

| Failure | Sees | Persisted | Retry |
|---|---|---|---|
| Peak not measured | nothing | field absent | none |

## 8. MANDATORY — signals

Absent is "not measured", never silence.

## 9. MANDATORY — fallback source of truth

none.

## 10. File-by-file changes

`app/src/main/java/com/envi/wispr/audio/LiveGate.kt`, `app/src/main/java/com/envi/wispr/audio/TakeRoute.kt`,
`app/src/main/java/com/envi/wispr/audio/EarbudFacts.kt`,
`app/src/main/java/com/envi/wispr/telemetry/AnalyticsEvent.kt`,
`app/src/main/java/com/envi/wispr/telemetry/PostHogSchema.kt`,
`app/src/main/java/com/envi/wispr/telemetry/PayloadSanitizer.kt`,
`app/src/main/java/com/envi/wispr/privacy/PrivacyDisclosure.kt`; tests `LiveGateTest.kt`,
`EarbudFactsTest.kt`, `TakeFactsTest.kt`, `PostHogSchemaTest.kt`, `PrivacyPageSentencesTest.kt`.

## 11. Testing

Gate cases are Product Outcome of the signal; telemetry and privacy cases are Observability Contract. Cases:
zeros -> `zero`; 6 -> `below_bar`; a lone click -> `over_bar`; refused route only -> absent; binder round trip;
only the three tokens pass the schema.

### 11.1 Hardware UAT spec

No new emulator reachability: a forced earbud take needs a Bluetooth microphone. Physical phone not touched.

## 12. Blast radius and rollback

`:app` audio and telemetry. Gate decisions, timings, AIDL and Room unchanged. Rollback: revert.

## 13. Ship criteria

**Target:** Pass if a forced earbud take's row carries `earbud_wait_peak` as one of three closed values and existing tests pass | Verify: `./gradlew :app:testDebugUnitTest`

## 13b. Known limits

The bucket cannot alone tell noise suppression from a muted link. No forced take on real earbuds was run.

## 14. Open questions

none.

## 15. Related

#658, Android PR #689, EnviousWispr#5450.
