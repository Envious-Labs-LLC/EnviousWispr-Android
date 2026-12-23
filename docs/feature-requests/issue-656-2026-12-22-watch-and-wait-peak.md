# Issue #656: Auto skips a watch; record how loud the wait got (2026-12-22)

GitHub issue: `#656` (Part of). Tier: MEDIUM. Status: DRAFT.

**Lane:** Code

**PAR rows closed:** none (touches PAR-022's route resolution; no row closes).

**Hardware UAT:** Y. Success: with a smartwatch connected and no earbuds, a dictation records on the phone and
the words arrive. The phone is held by another worker and no real watch is at hand; oversight arranges that
check. This plan claims no real-watch result.

Consolidation: "is this a watch" has one owner, `EarbudFamily` (`audio/EarbudFacts.kt`), read by both the
resolver and the telemetry family. No other consolidation.

## Preface — User Rubric

Persona: Marcus Weber, a sales director who dictates between calls with a watch on his wrist and no earbuds in.
1. Just out of a call, in a messaging app, wants a three line reply sent. 2. "I talk, it types."
3. Lips bubble, voluntary, already in the app. 4. Messaging and email.
5. "Running ten late." "Send me the deck tonight." "Let's move to Thursday." "Call you at four." "Approved, go ahead."
6. He notices nothing: the words land. 7. It records from a microphone he was not speaking into.
8. Picks Phone by hand in Settings. 9. Auto by default; an explicit watch pick stays available.

Cross-persona: all seven want Auto to use a device they speak into. No disagreement. A person who does want
the watch microphone picks it by hand.

## 0. TL;DR

Auto treats a smartwatch's Bluetooth microphone as earbuds; on the reported takes the phone never routed to
it and the start was refused. Auto will skip a Bluetooth input whose name says it is a watch. Separately, on
earbud takes where the first live deadline passes, record one bucketed "loudest sample during the wait" so the
2027-01-05 read can tell a silent link from a quiet one.

## 1. Problem

Public builds 384 to 393, 2026-12-18 to 12-23, test installs excluded: 119 earbud takes, 19 installs.
3 refusals, all `earbud_family = watch`, request accepted, communication device read back `phone`. 8 takes on
3 installs reached the forced start; 5 then produced words. Data:
`artifact:enviouswispr-android/20261222-221250-earbud-data-656-1aab/`.

## 2. Goals and non-goals

Goals: (a) Auto never chooses a Bluetooth microphone named as a watch; (b) the earbuds that live inside a
watch (Huawei's) are still chosen; (c) a forced earbud take carries `earbud_wait_peak` when its route gave at
least one countable sample.

Non-goals: any change to the gate, its bar or its timings; car kits; recognising a renamed watch; the
no-phone-fallback rule.

## 2.5 Grounding brief

1. **Producer to consumer.** `InputDeviceResolver.resolve` is the one decision. Readers: `TakeRoute.resolve`
   (`audio/TakeRoute.kt:96`), `InputDeviceRows.build` (`ui/InputDeviceRows.kt:28`),
   `InputDeviceResolver.earbudsAreTheMicrophone` via `paste/AccessibilityBubbleHost.kt:375`. Warm hold starts
   only for `targetBluetooth` routes (`audio/WarmHoldOwner.kt:65`), so it follows. The loudness value:
   `LiveGate.offer` (capture thread) -> `TakeRoute.earbudFacts` -> `EarbudFacts.encode` ->
   `ITakeListener.onEarbudFacts(String, int[])` -> `TakeOutcomeRecorder.earbuds` -> `AnalyticsEvent` ->
   `PostHogSchema` / `PayloadSanitizer`. **The AIDL signature does not change:** the value is one more code in
   the existing array, and `decode` already reads a short array as not measured.
2. **Existing authority.** "Is this a watch" already exists as `EarbudFamily.WATCH` (`audio/EarbudFacts.kt:20`).
   It stays the one owner.
3. **Prior work.** The #26 plan names the "watch trap" (V10, never measured). `bluetooth-capture-android.md`
   FACT: design-direction: Auto excludes "watches where they can be told apart". Founder 2026-09-15: Auto uses
   earbuds; 2026-09-18: no phone fallback while earbuds are connected. Catalog
   `decision.android.bt-auto-uses-connected-earbuds`. Android Telecom skips watches for automatic routing by
   device class or watch metadata (AOSP bug 294378768), neither of which this app can read without a new
   permission. macOS has no watch rule.
4. **Boundaries.** Resolver runs in `:audio` and in the main process (picker, colour); it stays pure. The gate
   runs on the capture thread: no lock, no allocation, no log added.
5. **Premises.** `AudioDeviceInfo` has no watch type (types listed in `InputRouteKind.of`); the Bluetooth
   device class needs `BLUETOOTH_CONNECT`, which the app does not hold. So the name is the only signal.
   NOT verified: how many watches expose a microphone, or what each names itself.

## 3. Design

**Watch.** `EarbudFamily.WATCH`'s pattern stays `watch`. Add `EarbudFamily.isWatch(productName)` (proposed) =
`of(productName, "") == WATCH`. In `InputDeviceResolver.auto`, drop a candidate from `eligible` when
`needsBluetoothRoute(it) && isWatch(it.name)`. Wired, USB and built-in inputs are never name-matched.

**No "buds" exception.** Huawei's WATCH Buds pairs as two Bluetooth devices: the earbuds as "HUAWEI W Buds"
(no "watch" in it, so already eligible) and the watch as "HUAWEI WATCH Buds-XXX"
(https://consumer.huawei.com/ca/support/content/en-us15933312/ and the user guide, p. 13: "HUAWEI W Buds
(which is the Bluetooth name of the earbuds)"). An exception for "buds" would let the watch entry back in.
NOT verified: what Android reports as `productName` for either.

**Which way a wrong match fails.** Earbuds read as a watch would put the phone microphone in use with earbuds
connected, which is worse than today's refusal. So the list stays one word and nothing broader is added. A watch we fail to recognise behaves as today.

Rejected: a name check in `TakeRoute` (the picker and colour would disagree); falling back to the phone after
a refusal (breaks the founder rule).

**Loudest moment.** `LiveGate` keeps `waitPeak` (proposed): the largest absolute sample among admissible reads
while waiting, or none when no sample was countable (a local in the loop, one `@Volatile` write per read).
Buckets, closed: `zero` (0), `below_bar` (1 to 9, under `LIVE_PEAK`), `over_bar` (10 and above). Filled only
when the gate ended `FORCED`, so every value belongs to a take whose whole wait ran out. None stays absent,
never `zero`.

What it can and cannot say: `zero` = no audio arrived; `below_bar` = the link was open and near silent;
`over_bar` = isolated sound that never held (a connection click reaches 155, so this does not mean speech). It
cannot by itself prove noise suppression.

**Privacy copy** (user-facing, Gate 2). `TELEMETRY_SUMMARY` gains, after "how they connected":
"how loud their microphone got while the app waited for it". The value is one of four words, not audio. The
website privacy policy sentence needs the same words; it lives in the Mac repo and deploys, so it is a
separate change for oversight to route, live before the public build that carries the field.

## 3b. MANDATORY — ownership justification

The watch rule lives on `EarbudFamily` because it already names watches from the product name; the alternative
was a second list in the resolver. The peak lives on `LiveGate` because it already reads every waiting sample.

## 4. MANDATORY — contract deltas

- Auto no longer means "any Bluetooth microphone": a watch is pickable but never automatic.
- `EarbudFacts` gains `waitPeak` (proposed, type `WaitPeak` (proposed)): null = not forced, no countable
  sample, or an older capture process.

## 5. MANDATORY — state and lifecycle audit

- Entry points: all five reach `AudioCaptureService.startRecording`; none resolves itself. Enumerated, none found.
- Watch connects or leaves mid-take: the target is frozen at start (`TakeRoute.resolve`). Unchanged.
- Warm hold on a watch: cannot start under Auto after this; an explicit watch pick keeps today's behaviour.
- Deadline fires as the gate opens: `onDeadline` runs only while `WAITING` (`audio/TakeRoute.kt:373`).
- Refused and cancelled takes: the ending publishes facts (`audio/AudioCaptureService.kt:915`).
- Process death of `:audio`: no facts, as today.

## 6. MANDATORY — downstream consumer matrix

| Delta | Consumer | Required | Code | Verified by |
|---|---|---|---|---|
| Auto skips watch | `TakeRoute.resolve` | phone or earbuds | inherits | resolver tests |
| same | Picker rows | watch only: Auto reads "Using Phone", watch row still listed | none | `InputDeviceRowsTest` |
| same | Lips colour | brand colour with watch only | none | `earbudsAreTheMicrophone` test |
| same | Missing explicit pick | Auto skips the watch | inherits | resolver test |
| same | Warm hold | not started on a phone route | none | existing route test |
| `earbud_wait_peak` (proposed) | event, schema, sanitizer | closed tokens only | yes | schema and facts tests |
| same | Privacy page | names it | yes | `PrivacyPageSentencesTest` |

## 7. MANDATORY — failure modes

| Failure | Sees | Persisted | Retry |
|---|---|---|---|
| Watch with a name we do not match | today's "Earbuds could not be used." | history as today | pick Phone |
| Earbuds wrongly matched as a watch | phone records; the card says Phone | history | pick the earbuds |
| Peak not measured | nothing | field absent | none |

## 8. MANDATORY — signals

`earbud_wait_peak` absent is "not measured", never silence. Watch-only takes now carry no `earbud_*`
fields, so the watch refusal count falls by itself; that says nothing about explicit watch picks.

## 9. MANDATORY — fallback source of truth

Watch excluded -> built-in microphone, the existing last step of `auto`. No other new fallback.

## 10. File-by-file changes

Commit 1 (watch): `app/src/main/java/com/envi/wispr/audio/EarbudFacts.kt`,
`app/src/main/java/com/envi/wispr/audio/InputDeviceResolver.kt`; tests `InputDeviceResolverTest.kt`,
`InputDeviceRowsTest.kt`.

Commit 2 (peak): `app/src/main/java/com/envi/wispr/audio/LiveGate.kt`,
`app/src/main/java/com/envi/wispr/audio/TakeRoute.kt`, `app/src/main/java/com/envi/wispr/audio/EarbudFacts.kt`,
`app/src/main/java/com/envi/wispr/telemetry/AnalyticsEvent.kt`,
`app/src/main/java/com/envi/wispr/telemetry/PostHogSchema.kt`,
`app/src/main/java/com/envi/wispr/telemetry/PayloadSanitizer.kt`,
`app/src/main/java/com/envi/wispr/privacy/PrivacyDisclosure.kt`; tests `LiveGateTest.kt`,
`EarbudFactsTest.kt`, `TakeFactsTest.kt`, `PostHogSchemaTest.kt`, `PrivacyPageSentencesTest.kt`.

Knowledge (main checkout, gitignored): `bluetooth-capture-android.md`, `telemetry.md`.

## 11. Testing

Class: resolver, rows and gate cases are Product Outcome (wrong microphone records); telemetry and privacy
cases are Observability Contract or Drift Guard. Not tested: a real watch; a real slow link.

Resolver cases: watch only (classic and LE) -> phone; watch plus earbuds in both list orders -> earbuds;
watch plus wired -> wired; explicit watch pick -> watch; missing pick with a watch -> phone; blank name ->
still eligible; name equal to the phone model -> still eligible; "Galaxy Watch7 (ABCD)" -> skipped;
"HUAWEI WATCH Buds-XXX" -> skipped; "HUAWEI W Buds" -> chosen.

| Test | Revert that turns it red |
|---|---|
| resolver watch cases | remove the filter in `auto` |
| gate peak buckets; no countable sample stays absent | stop updating the peak / drop the admissible check |
| binder and event round trip | drop the code from `encode` |

### 11.1 Hardware UAT spec

Heart path. Here: emulator only, one dictation on the phone route and the Input Device page, no plain
`restore()`. The emulator cannot stage a Bluetooth microphone. Real watch: oversight. Physical phone: not
touched.

## 12. Blast radius and rollback

`:app` audio and telemetry. Gate decisions, timings, AIDL and Room unchanged. Rollback: revert either commit.

## 13. Ship criteria

**Target:** Pass if Auto resolves a watch-only input list to the phone and every existing resolver and gate
test still passes | Verify: `./gradlew :app:testDebugUnitTest`

- [ ] With only a watch connected, Settings shows Auto "Using Phone".
- [ ] A forced earbud take's row carries `earbud_wait_peak`.
- [ ] Real watch, arranged by oversight. Before the takes, confirm Android lists the watch as a Bluetooth
      microphone whose input name matches the watch rule. With only that watch connected, Auto records through
      the built-in microphone and the phrase lands in another app. With the same watch and earbuds connected,
      Auto records through the earbuds and the phrase lands. Record the observed input during each take. If the
      watch is unavailable or never appears as a matching microphone: NOT VERIFIED.

## 13b. Known limits

A renamed watch, or a watch whose name lacks "watch" as its own word, is not recognised. Earbuds whose
Bluetooth name contains "watch" would be skipped. No real watch was
tested. With only a watch connected, Auto uses the phone. The bucket cannot alone tell noise suppression from
a muted link.

## 14. Open questions

The privacy sentence and the website line (Gate 2).

## 15. Related

#26, #658, catalog `decision.android.bt-auto-uses-connected-earbuds`.
