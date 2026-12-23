# Issue #622 — Permissions screen follows the auto-paste switch while open — 2026-12-22

GitHub issue: `#622` (one slice; Part of #622). Tier: MEDIUM. Status: APPROVED.

## Preface — Lane + Hardware UAT declaration

**Lane:** Code

**PAR rows closed:** none

**Hardware UAT:** Y. On the S26: with the Permissions screen open, turn auto-paste off and on with the
accessibility shortcut; the row changes within about a second, without leaving the screen.

## Preface — User Rubric

1. Persona: a daily dictation user (brand guide persona) whose auto-paste switch just went off, looking at
   Permissions to fix it.
2. "Is it on or not?"
3. Opens Permissions or first-run setup; flips the switch with the accessibility shortcut.
4. EnviousWispr's own screens, over Android's shortcut.
5. No speech input on this screen.
6. The label changes as the switch changes.
7. It says on when it is off, or asks for access already given.
8. Leaves and reopens the app.
9. No control needed.

Cross-persona: all seven only want the label to be true; no tension.

## 0. TL;DR

The screen receives the service's bound state live but reads the Android permission only on resume. Observe
the Android setting while the settings activity is visible and call the existing refresh. About 25 lines.

## 1. Problem

Reproduced 2026-12-22 on `main` 03092e49, Android 16 emulator, both directions, on the Permissions page and
first-run setup. Off while open: "Turned on but not connected". On while open: "Needs accessibility
permission" (page) and "Grant" (setup) although the service is bound. Leaving and returning corrects it.
Evidence: `~/Developer/AgentArtifacts/enviouswispr-android/runs/2026/12/20261222-203421-ew-622-permissions-live-8e24`.

## 2. Goals & non-goals

### 2.1 Goals
- Both screens show the right auto-paste state while visible, in both directions.

### 2.2 Non-goals
Why the switch goes off, notifications, recovery cards, wording, polling, the shortcut-assigned fact,
`AccessibilityGuideActivity`.

## 2.5 Grounding brief

1. Producer to consumer: Android writes `ENABLED_ACCESSIBILITY_SERVICES` (external) →
   `AccessibilityPermission.isGranted` → `ReadinessViewModel.refreshPermissions` (called from
   `SettingsActivity` resume and permission results only) → `AutoPasteReadiness.observe`, combined with
   `PasteAccessibilityService.lifecycle` (pushed live) → `SettingsPages` and `OnboardingScreen`.
2. Existing authority: `AccessibilityPermission` is the one reader of the fact. No observer of this setting
   exists (`grep -rn "ContentObserver\|registerContentObserver" app/src/main/java` finds only the
   reduced-motion one in `ui/OnboardingLips.kt`).
3. Prior work: #16 and #131 require permission and liveness to stay separate facts. Kept.
4. Boundaries: the service and activity share the app process. An orderly stop publishes
   `withdrawing` (bound false, marker unavailable) before the clean mark lands, so a refresh cannot show
   "switched off unexpectedly" for an ordinary off.
5. Premises: the setting notifies a `ContentObserver` in our app. Proven with a temporary probe
   (`signal-probe.txt` in the evidence folder), not committed.

## 3. Design

Consolidation: none

`AccessibilityPermission` gains `changes(context)` (proposed): a `callbackFlow` that registers a
`ContentObserver` on the setting's URI, emits once after registering (closes the gap between resume and
registration) and unregisters on close. `SettingsActivity` collects it under
`repeatOnLifecycle(STARTED)` and calls `readinessViewModel.refreshPermissions()`.

**Which signal.** Both candidates are available at minSdk 33. Measured 2026-12-22 on the Android 16
emulator, with a probe logging each callback beside the permission read:
- The settings observer fired on every write of the setting, before any other signal, and the read inside it
  matched the new value.
- `addAccessibilityServicesStateChangeListener` (external) on `AccessibilityManager`, API 33, fired 0 to 45 ms
  later, and again on connect. Its documented subject is service info changes, not this setting.
The observer is chosen: it watches the exact value `isGranted` reads. The listener's extra connect callback
is already covered by the pushed bound state.

**Why the bound push is not enough.** `isBound` is a `StateFlow<Boolean>`. If the switch is turned off while
the service is not connected, bound stays false and nothing is emitted, so nothing would re-read the
permission. When bound does change, the push re-evaluates with the permission value read earlier; on a switch
on, that leaves "needs permission" (reproduced).

**Order of events.** The screen's answer is `combine(permission, lifecycle)`, recomputed whenever either side
changes, so the last arrival of either wins in any order. Each observer callback reads the current setting
rather than carrying a value, and the last write has its own notification, so a fast off then on ends on
"on" (probe: off and on 18 ms apart read false then true, then bound true). Turning off, the permission
arrives first (revoked, still bound: `NOT_PERMITTED`), then `withdrawing`; neither step shows a wrong label.

**Hidden screen.** `repeatOnLifecycle(STARTED)` cancels the collection at stop and `awaitClose` unregisters
the observer. Checked on the emulator with `dumpsys content`.

Rejected: polling (ruled out); refreshing when `isBound` changes (the setting can change with no binding
change, and the order of the two is not guaranteed); observing inside `ReadinessViewModel` (its lifetime
is not the screen's visibility).

## 3b. Ownership

This lives on `AccessibilityPermission` because it already owns the permission fact; the activity owns
visibility. The alternative was a composable effect, but then each screen would need its own.

## 4. Contract deltas

`AccessibilityPermission.changes` (proposed): "the setting may have changed, read it again". Carries no value.

## 5. State and lifecycle audit

- Activity stopped: collection cancelled, observer unregistered; `onResume` still reads on return.
- Recreation: a new collection registers its own observer.
- Another service toggled: one extra refresh, same answer.
- Off then on quickly: each notification reads the current value, so the last read wins.
- Picture-in-picture: the guide is a separate activity; unaffected.
- Dictation processes: `DictationSessionService` reads the fact itself at use time; unaffected.

## 6. Consumer matrix

| Contract delta | Consumer | Current | Required | Code change? | Verified by |
|---|---|---|---|---|---|
| Permission refreshed live | Permissions page, setup, Home and Dictionary auto-paste state | stale until resume | current | activity only | emulator script |
| same | setup stage (`onboardingStage`) | advances only after resume | advances or returns live | no | emulator script |
| same | setup permission report | reads possibly stale state | reads current state | no | unit tests unchanged |

## 7. Failure modes

| Failure | Origin | Caller | User sees | Persisted | Retry |
|---|---|---|---|---|---|
| Observer registration throws | platform | activity | today's behaviour (correct on return) | none | next start |

## 8. Caller-visible signals

not present in this change

## 9. Fallback source of truth

| Failure branch | Candidate | Source | Why authoritative | Predicate | If none | Consumer |
|---|---|---|---|---|---|---|
| registration fails | resume read | Android setting | same fact | screen resumed | stale until resume | both screens |

## 10. File-by-file changes

- `app/src/main/java/com/envi/wispr/paste/AccessibilityPermission.kt`: add `changes`.
- `app/src/main/java/com/envi/wispr/ui/SettingsActivity.kt`: collect it.

## 11. Testing

No new unit test: the change is Android observer wiring with no JVM seam (no Robolectric), and a test that
fakes the observer would pass with the wiring removed. The product outcome is proven on the emulator.

### 11.1 Hardware UAT spec

- Subsystem: limb (status display).
- Emulator, flipping the switch with the real accessibility shortcut (the floating accessibility button
  assigned to EnviousWispr), screen kept open through each flip, on the baseline and the candidate APK:
  1. Permissions page, off: the row says "Needs accessibility permission".
  2. Permissions page, on: "Ready for side-button dictation".
  3. First-run setup, off: Accessibility shows "Grant" with its normal description; "See how it works"
     is disabled.
  4. First-run setup, on: "Granted"; "See how it works" is enabled.
  The baseline must fail at least one of the four and the candidate must pass all four.
- Setup demo step (candidate only): enter Demo, turn the switch off and on; setup returns to Permissions and
  then restores Demo without leaving the app.
- Fast off then on with `adb shell settings put` (two writes in one shell call): the screen ends on "Ready".
- After Home: `dumpsys content` lists no observer of the setting from our process added by this change.
- S26: the Permissions page check with the shortcut, when oversight grants a phone turn.
- Restore: the accessibility setting and shortcut as found.

### 11.2 Other obligations

Before and after screenshots of each changed state go with the PR message. Unit suite green.

## 12. Blast radius & rollback

Two files in `app`. Dictation, insertion and the service are untouched. Rollback: revert the commit.

## 13. Ship criteria

**Target:** Pass if all four states in §11.1 read correctly on the candidate after a shortcut flip with the screen left open | Verify: `python3 shortcut_uat.py . app/build/outputs/apk/debug/app-debug.apk /tmp/622-uat after demo`

- [ ] Turning the switch off or on with the screen open changes what the screen says.

## 13b. Known limits

The "accessibility shortcut is on" sentence still refreshes on resume only.

## 14. Open questions

none

## 15. Related

#622, #16, #131.
