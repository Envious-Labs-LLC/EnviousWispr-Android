# Issue #656: Auto skips a watch (2026-12-22)

GitHub issue: `#656` (Part of). Tier: MEDIUM. Status: APPROVED (oversight, Gate 2, 2026-12-22; this part only).

**Lane:** Code

**PAR rows closed:** none (touches PAR-022's route resolution; no row closes).

**Hardware UAT:** Y. Success: with a smartwatch connected and no earbuds, a dictation records on the phone and
the words arrive. The founder's watch is paired but not connected, and Android does not list it as a microphone
while disconnected. If it stays that way, merge carries "no real watch tested" as a known limit.

Consolidation: "is this a watch" has one owner, `EarbudFamily` (`audio/EarbudFacts.kt`), read by both the
resolver and the telemetry family.

## Preface — User Rubric

Persona: Marcus Weber, a sales director who dictates between calls with a watch on his wrist and no earbuds in.
1. Just out of a call, in a messaging app, wants a three line reply sent. 2. "I talk, it types."
3. Lips bubble, voluntary, already in the app. 4. Messaging and email.
5. "Running ten late." "Send me the deck tonight." "Let's move to Thursday." "Call you at four." "Approved, go ahead."
6. He notices nothing: the words land. 7. It records from a microphone he was not speaking into.
8. Picks Phone by hand in Settings. 9. Auto by default; an explicit watch pick stays available.

Cross-persona: all seven want Auto to use a device they speak into. A person who does want the watch
microphone picks it by hand.

## 0. TL;DR

Auto treats a smartwatch's Bluetooth microphone as earbuds; on the reported takes the phone never routed to it
and the start was refused. Auto will skip a Bluetooth input whose name says it is a watch.

## 1. Problem

Public builds 384 to 393, 2026-12-18 to 12-23, test installs excluded: 119 earbud takes, 19 installs. All 3
refusals were `earbud_family = watch`, request accepted, communication device read back `phone`. Data:
`artifact:enviouswispr-android/20261222-221250-earbud-data-656-1aab/`.

## 2. Goals and non-goals

Goals: Auto never chooses a Bluetooth microphone named as a watch; the earbuds that live inside a watch
(Huawei's) are still chosen.

Non-goals: car kits; recognising a renamed watch; the no-phone-fallback rule; the loudness field (held for the
founder, separate plan).

## 2.5 Grounding brief

1. **Producer to consumer.** `InputDeviceResolver.resolve` is the one decision. Readers: `TakeRoute.resolve`
   (`audio/TakeRoute.kt:96`), `InputDeviceRows.build` (`ui/InputDeviceRows.kt:28`),
   `InputDeviceResolver.earbudsAreTheMicrophone` via `paste/AccessibilityBubbleHost.kt:375`. Warm hold starts
   only for `targetBluetooth` routes (`audio/WarmHoldOwner.kt:65`), so it follows.
2. **Existing authority.** "Is this a watch" already exists as `EarbudFamily.WATCH` (`audio/EarbudFacts.kt:20`).
3. **Prior work.** The #26 plan names the "watch trap" (V10, never measured). `bluetooth-capture-android.md`
   FACT: design-direction: Auto excludes "watches where they can be told apart". Founder 2026-09-15: Auto uses
   earbuds; 2026-09-18: no phone fallback while earbuds are connected. Android Telecom skips watches for
   automatic routing by device class or watch metadata (AOSP bug 294378768), neither readable here without a
   new permission.
4. **Boundaries.** The resolver runs in `:audio` and in the main process (picker, colour); it stays pure.
5. **Premises.** `AudioDeviceInfo` has no watch type; the Bluetooth device class needs `BLUETOOTH_CONNECT`,
   which the app does not hold. So the name is the only signal. NOT verified: how many watches expose a
   microphone, or what each names itself.

## 3. Design

`EarbudFamily.WATCH`'s pattern stays `watch`. Add `EarbudFamily.isWatch(productName)` (proposed) =
`of(productName, "") == WATCH`. In `InputDeviceResolver.auto`, drop a candidate from `eligible` when
`needsBluetoothRoute(it) && isWatch(it.name)`. Wired, USB and built-in inputs are never name-matched.

**No "buds" exception.** Huawei's WATCH Buds pairs as two devices: the earbuds as "HUAWEI W Buds" (already
eligible) and the watch as "HUAWEI WATCH Buds-XXX"
(https://consumer.huawei.com/ca/support/content/en-us15933312/ and the user guide, p. 13). An exception would
let the watch entry back in. NOT verified: what Android reports as `productName` for either.

**Which way a wrong match fails.** Earbuds read as a watch would put the phone microphone in use with earbuds
connected, which is worse than today's refusal. So the list stays one word. A watch we fail to recognise
behaves as today.

Rejected: a name check in `TakeRoute` (picker and colour would disagree); falling back to the phone after a
refusal (breaks the founder rule).

## 3b. MANDATORY — ownership justification

The rule lives on `EarbudFamily` because it already names watches from the product name; the alternative was a
second list in the resolver.

## 4. MANDATORY — contract deltas

Auto no longer means "any Bluetooth microphone": a watch is pickable but never automatic.

## 5. MANDATORY — state and lifecycle audit

- Entry points: all five reach `AudioCaptureService.startRecording`; none resolves itself. Enumerated, none found.
- Watch connects or leaves mid-take: the target is frozen at start (`TakeRoute.resolve`). Unchanged.
- Warm hold on a watch: cannot start under Auto after this; an explicit watch pick keeps today's behaviour.
- Process death, cancel, deadline: unchanged, the change is before the route is opened.

## 6. MANDATORY — downstream consumer matrix

| Delta | Consumer | Required | Code | Verified by |
|---|---|---|---|---|
| Auto skips watch | `TakeRoute.resolve` | phone or earbuds | inherits | resolver tests |
| same | Picker rows | watch only: Auto reads "Using Phone", watch row still listed | none | `InputDeviceRowsTest` |
| same | Lips colour | brand colour with watch only | none | `earbudsAreTheMicrophone` test |
| same | Missing explicit pick | Auto skips the watch | inherits | resolver test |

## 7. MANDATORY — failure modes

| Failure | Sees | Persisted | Retry |
|---|---|---|---|
| Watch with a name we do not match | today's "Earbuds could not be used." | history as today | pick Phone |
| Earbuds wrongly matched as a watch | phone records; the card says Phone | history | pick the earbuds |

## 8. MANDATORY — signals

Watch-only takes now carry no `earbud_*` fields, so the watch refusal count falls by itself; that says nothing
about explicit watch picks.

## 9. MANDATORY — fallback source of truth

Watch excluded -> built-in microphone, the existing last step of `auto`.

## 10. File-by-file changes

`app/src/main/java/com/envi/wispr/audio/EarbudFacts.kt`,
`app/src/main/java/com/envi/wispr/audio/InputDeviceResolver.kt`; tests `InputDeviceResolverTest.kt`,
`InputDeviceRowsTest.kt`. Knowledge (main checkout): `bluetooth-capture-android.md`.

## 11. Testing

Product Outcome (wrong microphone records). Cases: watch only (classic and LE) -> phone; watch plus earbuds in
both list orders -> earbuds; watch plus wired -> wired; explicit watch pick -> watch; missing pick with a
watch -> phone; blank name -> eligible; name equal to the phone model -> eligible; "Galaxy Watch7 (ABCD)" ->
skipped; "HUAWEI WATCH Buds-XXX" -> skipped; "HUAWEI W Buds" -> chosen.

Revert that turns them red: remove the filter in `auto`. Not tested: a real watch.

### 11.1 Hardware UAT spec

Here: emulator only, one dictation on the phone route and the Input Device page, no plain `restore()`. The
emulator cannot show a watch, so "Using Phone with a watch connected" is proven by tests only. Physical phone:
not touched.

## 12. Blast radius and rollback

`:app` audio resolver. Gate, timings, AIDL, telemetry shape and Room unchanged. Rollback: revert the commit.

## 13. Ship criteria

**Target:** Pass if Auto resolves a watch-only input list to the phone and existing unit tests still pass | Verify: `./gradlew :app:testDebugUnitTest`

- [ ] With only a watch connected, Settings shows Auto "Using Phone" (tests only; no real watch).
- [ ] Real watch, arranged by oversight. Confirm Android lists the watch as a Bluetooth microphone whose input
      name matches the rule. With only that watch connected, Auto records through the built-in microphone and
      the phrase lands in another app; with earbuds too, through the earbuds. Record the observed input. If the
      watch never appears as a matching microphone: NOT VERIFIED.

## 13b. Known limits

A renamed watch, or a watch whose name lacks "watch" as its own word, is not recognised. Earbuds whose
Bluetooth name contains "watch" would be skipped. No real watch was tested. With only a watch connected, Auto
uses the phone.

## 14. Open questions

none.

## 15. Related

#26, #658, catalog `decision.android.bt-auto-uses-connected-earbuds`.
