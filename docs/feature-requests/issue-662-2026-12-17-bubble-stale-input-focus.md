# Issue #662 — The floating button stays hidden while another app's box holds the keyboard — 2026-12-17

GitHub issue: `#662`. Tier: MEDIUM (a service's runtime behaviour: the bubble's field discovery in the paste
accessibility service; insertion and the pin are not changed). Status: APPROVED (founder, Gate 2, 2026-12-17; Codex plan rounds 1 and 2 adopted).

Gate 1: the founder sent this straight to Gate 2 ("wfp process ... meet me at gate 2", then "go ahead with
the plan", 2026-12-17). No separate Gate 1 stop.

## Preface — Lane + Hardware UAT declaration

**Lane:** Code

**PAR rows closed:** none. The floating bubble is an Android-only surface with no macOS counterpart; the
catalog lookup (Tier 1) was skipped for that reason: this is a platform question (how Android reports input
focus to an accessibility service), not a product question.

**Hardware UAT:** Y. On the S26, in the Claude app (`com.anthropic.claude` 1.261216.19), the founder's
daily flows (tap the box, a reply finishing, a fresh chat, a screenshot shared into Claude, a side-button
take, returning from another app) leave the idle lips button visible and tappable whenever the message box
holds the keyboard, and WhatsApp, Messages and Claude Duet behave as before.

## Preface — User Rubric

1. **Who.** Priya Ramachandran, in the Claude app on her phone, mid-conversation: she has just pasted a
   screenshot or dictated a reply and wants to dictate the next message. Thirty seconds from now she wants
   that message sent.
2. **Why.** "The mic button is just gone in Claude, I have to tap around until it comes back."
3. **How.** She expects the bubble on the box the moment the keyboard is up; she taps the bubble or
   double-presses the side button.
4. **Apps.** Claude, ChatGPT, Slack, Gmail, WhatsApp, Messages: any app whose editor can take input focus
   without announcing it to accessibility services.
5. **Natural input.** "can you check the logs again", "ok ship it", "what does this error mean",
   "summarise that thread for me", "send the deck tomorrow morning".
6. **Success.** She notices nothing: the bubble is just there whenever she could type.
7. **Wrong-not-broken.** The bubble appears on a box that does NOT hold the keyboard (a stale field),
   and a tap starts a take aimed at the wrong place; she stops trusting the bubble.
8. **Power-user hack.** Tap the box again, or switch apps and back, until an event makes the bubble look
   again. That is exactly the workaround the founder used.
9. **Control.** Unchanged: "Hide in an app" and "Show on password boxes" stay the user's ladder. This
   change only fixes WHEN the bubble notices a box; it adds no setting.

### Cross-persona check

All seven want the same thing here (the bubble shows when typing is possible). Marcus, Aaron and Frank
lean on the bubble most (fewer hardware-button habits), so a missing bubble costs them the primary trigger.
Elena's concern (nothing new leaves the phone) is met: the change reads the screen the same way and logs
codes, never content. No tension to resolve.

Consolidation: the dominant root is "the bubble's `FOCUS_INPUT` search can be answered by a stale cached
node". Its one owner is `EditorTargetTracker` (the only class that searches for the focused editor). This
change touches one site, the bubble search; the pin's searches are listed in §13b and wait for evidence.

## 0. TL;DR

Two failures on 2026-12-17 left the bubble hidden in Claude while the box held the keyboard. Today the
bubble's search records only `found=false`, so the failed step is unknown. This change:
1. makes every failed bubble search log which step refused (codes only);
2. starts a bubble search when the keyboard connects to another app (an event, zero idle cost);
3. refreshes the search's first `FOCUS_INPUT` answer live before judging it; if that node no longer
   holds focus, drops it from our cache (`clearCachedSubtree` (external)) and asks once more on the same
   root, verifying the second answer live too, under the existing admission checks.
No connection-wide cache toggle is added. The exact cause stays NOT VERIFIED until the trace catches a miss;
the plan says how that evidence decides what stays.

## 1. Problem

Founder, S26, Play 0.5.1, 2026-12-17: the bubble stayed hidden in Claude with the message box focused and
the keyboard up (two screenshots, 21:45 and 21:55). Our log showed `Bubble discovery found=false` 14 times
(21:45:44 to 21:46:03) and 30 times (21:55:09 to 21:55:30) in that state, no `Remembered editable target`
for Claude in either window, and `Input started on the pipe: package=com.anthropic.claude` at 21:45:44.8.
A later search at 21:46:56 found the box. Full evidence: issue #662.

## 2. Goals & non-goals

### 2.1 Goals
- The bubble shows whenever another app's editable box holds the keyboard, even if that app sent no focus
  event.
- A failed bubble search records which step refused, without content.

### 2.2 Non-goals
- The dictation pin (`EditorTargetTracker.pinTarget`), insertion and #592's insertion window check are
  not changed.
- No connection-wide cache toggle from the bubble's background thread (it could re-enable the cache during
  insertion's final window check; Codex round 1).
- No new accessibility event types (no `TYPE_WINDOW_CONTENT_CHANGED` subscription).
- No per-app special case for Claude.

## 2.5 Grounding brief

### 1. Producer → owner → consumer
- Producer: Android's `AccessibilityInteractionClient.findFocus` (external) returns
  `AccessibilityCache.getFocus` (external) when it holds a focus record (a copied snapshot), and calls the
  app only on a cache miss (AOSP android16-release, read 2026-12-17).
- Owner: `EditorTargetTracker.fieldProbe` → private `findFocusedEditableTarget` → per-root
  `root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)` → `editorRejection` → focused-window check. Runs off
  main in `BubbleFieldChecks`, begun by `AccessibilityBubbleHost.beginFieldCheck`.
- Consumer: `AccessibilityBubbleHost.finishFieldCheck` → `activateField` → `BubbleVisibility.decide`.

### 2. Existing authority
- Live per-node reads already exist: `EditorTargetTracker.inputFocusIsOn` refreshes a private copy because
  "a cached `findFocus` can still name the field focus just left". The recovery reuses that refresh idiom.
- #592's `uncachedWindowFocused` owns the insertion window check and is untouched.
- The pin already writes a content-free search trace (`Pin search found no editor ... search=[...]`); the
  bubble search takes the same `trace` builder.
- No production `clearCache()` or `clearCachedSubtree()` call exists (Codex grep, round 1).

### 3. Prior attempts
#561 (bubble checks off main), #592 (uncached window focus), #589 (Telegram focus blink), #577 (Samsung
Notes body). None covered input focus moving without an event.

### 4. Boundaries
- Thread: the probe runs on the `BubbleFieldChecks` thread; `clearCachedSubtree` and `refresh` are
  per-node and touch no shared setting, so main-thread pin and insertion reads keep their cache behaviour.
- Process: `PasteAccessibilityService` and its `EditorInputSession` (`onCreateInputMethod`) share one process.

### 5. High-risk premises
- P1 (executed, AOSP source): a cached focus hit is a copied snapshot; the record moves on
  `TYPE_VIEW_FOCUSED` or when a focused node is added, and clears on most window changes.
- P2 (executed, phone, other connection): UiAutomation with its cache cleared found Claude's
  `android.widget.EditText` focused and editable at 21:47 and 22:20 while our searches had returned nothing.
  Different connection, so this does not prove our cache was stale.
- P3 (NOT VERIFIED): which step refused at 21:45 and 21:55. Six driven flows (tap during a reply, reply end,
  app switch and return, fresh chat, image shared into Claude, a silent take) all showed the bubble.
- **Evidence rule, declared now.** Early probe misses are normal (the host already retries them); they are
  diagnostics only. A *user-visible miss* is the idle bubble still missing after the whole discovery
  sequence while the editor holds focus. A *recovery* is a live check disproving the first answer and the
  second answer supplying an admitted editor (`recovered=yes`). After the founder's first user-visible
  miss, or one week of normal use:
  - recoveries logged and no user-visible miss: keep all three parts.
  - no recoveries logged and no user-visible miss: part 3 is unproven; remove it in a follow-up and keep
    parts 1 and 2.
  - any user-visible miss: reopen #662 with its logged `search=` codes.

## 3. Design

1. **Search reason.** Discovery in `fieldProbe` passes a trace into `findFocusedEditableTarget` and logs
   `Bubble discovery found=<bool> windows=<n> search=[<codes>]`. Codes name the
   first refusal per root: `no_focused_window` (proposed), `root_null`, `no_input_focus`, the existing
   `focus_<rejection>`, `window_not_focused` (proposed), `exception`. Window ids and codes only.
2. **Look when the keyboard connects.** `EditorInputSession.onStartInput` for a package other than ours
   posts to the bubble host on main, which runs `discoverFieldWithRetry()` (the entry a window-state change
   uses); the host logs `Bubble discovery trigger=input package=<P>` when it does.
3. **Live check of the focus answer, inside the existing search (bubble call only).** Refresh a private
   copy of the root's first same-package, same-window `FOCUS_INPUT` answer before judging it (as
   `inputFocusIsOn` does). If it still holds focus, judge its refreshed traits. If it lost focus or refresh
   fails, call `clearCachedSubtree` on it and ask `FOCUS_INPUT` once more on the same root; refresh that
   answer too and adopt it only if it holds focus and passes the existing package, window and editor
   checks. Logs `recovered=yes|no` when the first answer is disproved. At most one refresh, one eviction
   and one extra lookup per root per search. Covers both shapes: a stale non-editor answer, and a stale
   editor A that lost focus to editor B in the same window.

## 3b. Ownership

`EditorTargetTracker` already owns "which editor is focused"; recovery lives inside its search so every
caller gets one answer. The keyboard signal stays in `EditorInputSession` and only triggers the existing
discovery queue. Rejected: a connection-wide cache toggle (insertion race, Codex round 1); clearing the whole
cache on every input start (costs every app a rebuild).

## 4. Contract deltas
- `EditorInputSession` gains a main-thread "input started in package P" callback, wired by
  `PasteAccessibilityService`.
- `findFocusedEditableTarget` gains the one-node recovery; its signature is unchanged except the trace the
  bubble now passes.
- Debug log fields `search=[...]` (with `stale_focus`, `recovered=`) and a `trigger=input` line. No telemetry, preference, manifest or Room
  change.

## 5. State and lifecycle audit
| Population | Case | Answer |
|---|---|---|
| Recovery lookup | Interrupted (service unbind) | `BubbleFieldChecks.cancel` abandons the answer as today. |
| | Concurrent (main-thread pin or insertion read) | The bubble worker can evict a subtree from the shared service cache; Android may clear the full cache if the subtree is incomplete. Concurrent reads may then make live calls (same lock, correct answers). The cache's enabled state and insertion's final window check remain unchanged. |
| | Stale (focus moved again during recovery) | The adoption epoch check in `adoptFieldProbe` drops answers whose remembered editor changed. |
| | Absent (refresh or clear throws or returns false) | Counted as `recovered=no`; result as today. |
| Input-start trigger | Our own package | Excluded. |
| | Rapid restarts (`restarting=true` pairs) | `discoverFieldWithRetry` coalesces through the one-waiting check queue. |
| | Locked phone | `BubbleVisibility.decide` hides on keyguard first. |

## 6. Downstream consumers
The bubble probe's answer goes only to `AccessibilityBubbleHost.finishFieldCheck`. The pin shares
`findFocusedEditableTarget` but only reaches recovery if it opts in; this change passes the flag from the
bubble call site only. `DictionaryEditWatch` and insertion are unaffected apart from evicted cache entries (a subtree, or the full cache if Android finds it incomplete), which only turn their next reads into live calls.

## 7. Failure mode × caller
| Failure | Caller | What the user sees |
|---|---|---|
| Recovery throws | bubble probe | Today's behaviour: no bubble until the next event (logged). |
| Recovery finds a box that is not the keyboard's | bubble probe | Same admission, focused-window and epoch checks apply as for any found box. |
| Input-start callback after teardown | host | `recordingOverlay == null` returns early, as every host entry does. |

## 8. Caller-visible signals
Only the debug log line changes. No toast, notification, haptic or History change.

## 9. Fallback source of truth
The remembered editor stays the tracker's own; a failed recovery keeps today's `FieldAdoptionStep.NO_FIELD`
path.

## 10. File-by-file changes
- `app/src/main/java/com/envi/wispr/paste/EditorTargetTracker.kt`: trace and trigger in discovery;
  one-node recovery in `findFocusedEditableTarget`, enabled for the bubble call only; the recovery decision
  as a pure function `staleFocusStep` (proposed).
- `app/src/main/java/com/envi/wispr/paste/AccessibilityBubbleHost.kt`: input-start entry, trigger tag.
- `app/src/main/java/com/envi/wispr/paste/EditorInputSession.kt`: input-start callback.
- `app/src/main/java/com/envi/wispr/paste/PasteAccessibilityService.kt`: wiring.
- Tests: new `app/src/test/java/com/envi/wispr/paste/StaleFocusStepTest.kt`; the drift guard in
  `app/src/test/java/com/envi/wispr/paste/LipsBubbleWiringTest.kt` follows the new discovery call.

## 11. Testing
- When this fails, the user sees: no bubble on a box that holds the keyboard.
- `StaleFocusStepTest` drives the real `liveFocusAnswer` over fake nodes (the JVM stub service cannot stage
  real focus; `EditorTargetTrackerProbeTest` documents the same limit). Rows: an answer still focused after
  refresh is kept with no eviction or second lookup; (a) a stale non-editor answer is evicted and the real
  box found (`recovered=yes`); (b) stale editor A that lost focus to editor B: B is offered, and with no
  second answer A is declined, never offered; an answer that cannot be refreshed is evicted and asked again;
  a second answer is checked live too, out-of-scope answers are refused, and there is no third lookup;
  (c) drift guard: only the bubble probe passes `liveCheck = true`.
- Removal control (run 2026-12-17): with `liveFocusAnswer` returning its first answer unchecked, 4 of 7 rows
  turn red.

### 11.1 Hardware UAT
18 Claude regression runs (the six Preface flows × 3) on the Play internal build. For each, mark when the
Claude editor holds focus with the keyboard shown; within 1 s check the idle lips button is visible and
tappable, told apart from the recorder pill by `overlay()` and the idle window dimensions, and confirmed visible
and tappable directly on the S26 (the harness screenshot can omit the overlay). The side-button
row is judged after the take ends and the box is ready for the next message. WhatsApp, Messages and Claude
Duet once each. Any reproduced miss is recorded separately: read `search=`, `recovered=`, then tap the
bubble and check a silent take lands in that Claude box.

### 11.2 Other obligations
`./gradlew :app:testDebugUnitTest` count reported; `./gradlew :app:assembleDebug`.

## 12. Blast radius & rollback
Bubble visibility only; trigger, capture, ASR, insertion and the pin are untouched. Cost: one live refresh per bubble search
(searches run only on events); when disproved, one eviction (possibly the full cache) and one extra lookup. Rollback: revert the commit.

## 13. Ship criteria
**Target:** Pass if the idle lips button is visible and tappable within 1 s of the Claude editor holding
focus with the keyboard shown in 18 of 18 driven runs, and every `Bubble discovery found=false` line carries
`search=[...]` | Verify: `scripts/uat/wispr_eyes.py` `overlay()` with the idle window dimensions, confirmed on the S26;
`adb logcat` grep for `Bubble discovery`.

## 13b. Known limits
- The founder's 21:45 and 21:55 states were not reproduced on demand; the cause is NOT VERIFIED and the
  §2.5 evidence rule decides what stays.
- The pin's `FOCUS_INPUT` searches can take the same stale answer; it succeeded in every observed Claude
  take, so it waits for trace evidence (follow-up, insertion path).
- A silent-injection take on 2026-12-17 22:22 transcribed room audio instead of the fixture
  (`scripts/uat/silent-audio/run.py`): the seed take used the real microphone. Harness defect, out of scope.

## 14. Open questions
None for the founder.

## 15. Related
#592, #561, #589, #577, #523.
