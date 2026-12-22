# Issue #671 — Reach regular users with the Google Play rating request — 2026-12-21

GitHub issue: `#671`. Tier: MEDIUM. Status: APPROVED (founder, 2026-12-21).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code (`app/**`, plus this plan under `docs/`)

**PAR rows closed:** none. Google Play ratings have no macOS counterpart.

**Hardware UAT:** N. Nothing on trigger, capture, ASR, finalization or insertion changes: the delivery hook is an
History write that already runs after the words landed. The emulator covers visits, the notification and its tap. The
founder's phone checks dictation is unaffected; it was asked on 2026-12-04, so neither route can show there until
2027-03-04.

**Consolidation:** the dominant root is "when may we ask for a rating". Its one owner is the `about/` package.
Sites brought under it: cold-open admission and touch cancellation (today in `SettingsActivity`), the per-run failure
flag, and the 90-day cooldown, which the card, the notification and the Rate button now share.

## Preface — User Rubric

1. **Who:** the busy professional who dictates daily from the bubble into Gmail or WhatsApp and has not opened
   EnviousWispr itself for weeks.
2. **Why:** "I like this free app; I would say so if it took one tap."
3. **How invoked:** reactive. A silent notification found in the shade, or Google's card when they open the app.
4. **App:** any app when the notification arrives; EnviousWispr when the card shows.
5. **Natural input:** one tap, a swipe away, or nothing.
6. **Success:** they rate in a few seconds, or swipe it away and never see it again.
7. **Wrong, not broken:** it feels like nagging, or arrives while they are dictating.
8. **Workaround today:** finding the listing themselves, or the Rate button on What's New.
9. **Control:** once ever, silent, its own Android notification category they can switch off.

### Cross-persona check
Everyone below 20 delivered dictations on 5 days never gets the notification. A sideloaded copy is never asked.
People using another accessibility service never get the card, and can get the notification because they act on it
themselves. The privacy-minded persona is the tension: the wording says why, once, and nothing they dictated is
involved.

## 0. TL;DR

The #611 rating request reached 3 external users in two weeks while 47 qualify. Make a visit mean "opened or
came back to the app", wait for a quiet moment instead of giving up at the first touch, stop minor delivery outcomes
from holding the card for a whole process run, and report why an established visit ended without asking. Add one
silent notification, once ever, that opens the Play listing. Proof: 25 external users asked within 30 days.

## 1. Problem

PostHog, `app = enviouswispr-android`, `environment = production`, read 2026-12-21:

- `review_prompt.requested`: 4 rows, 4 installs, all `launch_called`; the first is an internal test build.
- Installs on build 364 or later, practice field, emulators and Test Lab excluded: 48 have 10 or more
  `committed`/`pasted` deliveries on 3 or more days. Active in the last 14 days: 43 at 10/3, 33 at 20 on 5 days. Each
  figure includes one internal install, the founder's.
- `dictation.terminal` since 2026-12-08: `asr_empty_despite_audio` hit 31 of 77 users in 43 process runs; every one
  held the card until that process ended.
- `insertion.terminal` since 2026-12-08: 19 users had a `clipboard` result and 17 a `copy_only`; each also held the
  card for the run.

Play Console, same day: 2 ratings all time, none in the last 28 days.

## 2. Goals & non-goals

### 2.1 Goals
- Returning to the app after at least 5 minutes counts as a visit, like a cold open.
- A touch or key postpones the card within the visit; it no longer ends the attempt.
- A clipboard delivery does not hold the card. A failed take holds it for 24 hours, not the process lifetime.
- Each established visit that ends without asking sends one closed-set reason.
- Regular users who were not asked get one silent notification, once ever.
- One shared 90-day cooldown across the card, the notification and the Rate button.

### 2.2 Non-goals
- No sentiment question, incentive, repeat reminder or badge.
- The card stays off while another accessibility service is enabled. `held` rows will show whether that matters.
- No change to the 10/3 card thresholds or the 90 days.
- No tracking of whether a user rated; Play never says.

## 2.5 Grounding brief

### 1. Producer → owner → consumer
- **Open.** `SettingsActivity.onCreate` checks `isFreshLauncherOpen` and calls `PlayReviewPrompt.start`
  (`ui/SettingsActivity.kt:127-147`). It is the only call site. A warm return runs `onStart`, which never asks.
- **Touch.** `SettingsActivity.onUserInteraction` cancels the job and clears it (`ui/SettingsActivity.kt:296-300`).
- **Delivery.** Session owner and accessibility service → `TakeDeliveryObserver.onTerminal(takeId, result)`
  (`ui/OnboardingPolicy.kt:561`), in the main process → `onDelivery` → `ReviewRunLedger.RUN`
  (`models/ModelBootstrapApplication.kt:134`). Wordless endings arrive as `RESULT_NOT_DELIVERED`.
- **Ending.** The take journal → `ReviewRunLedger.RUN::ended` (`telemetry/Telemetry.kt:136`).
- **Use.** `TranscriptDao.deliveredCreatedAtMs` returns committed and pasted rows only.
- **Cooldown.** `AppPreferences.readReviewPromptPrefs` and `setReviewPromptLastAskedMs`, key
  `review_prompt_last_asked_ms`.

### 2. Existing authority
- `ReviewPolicy`, `ReviewRunLedger`, `PlayReviewAttempt` and `PlayStoreLink.open` stay the owners and are extended.
- WorkManager 2.10.5 is already a dependency (`app/build.gradle.kts:278`) and runs `ModelDeliveryWorker`.
- `DictationNotificationController` owns session notifications (ids 1001 and 1003). A rating request is not a session
  surface, so it does not go there.
- No existing one-time or promotional notification: `grep -rnE 'NotificationChannel\(' app/src/main/java` finds the
  model delivery, active dictation and polish problem channels only (2026-12-21).

### 3. Prior attempts and binding decisions
- Issue #611 and PR #613. Binding: no pre-question, no card right after a dictation, no claim that a card appeared.
- Founder 2026-12-04: ask only "when they open the app". Changed by the founder 2026-12-21, Gate 1 of this plan:
  one quiet notification is approved, along with loosening the in-app rules.
- Google's in-app review guide (read 2026-12-21): no question before the card, and no button may trigger the review
  API; send the user to the Play listing instead. The notification therefore opens the listing.
- Google's ratings policy (read 2026-12-21): a clear, non-deceptive prompt is allowed; incentives, forced and
  deceptive pop-ups are not. It does not mention notifications by name.

### 4. Boundaries a naive design would miss
- **Process death.** The bubble user's process can die before the notification is due: WorkManager owns the delay.
- **Restored activity.** Rotation and a return after process death both give a non-null bundle. Only elapsed time
  away separates them, so the stop time is saved in the bundle and compared on `elapsedRealtime`.
- **Reboot.** A saved stop time later than now means the clock restarted: not a visit.
- **Other entrances.** The microphone redirect, polish notice and accessibility guide start `SettingsActivity` with
  an explicit intent and no action, so those instances never qualify, cold or warm.
- **Permission round trips** leave and return within seconds: the 5-minute floor excludes them.
- **Notification trampolines.** Android 12 blocks opening an activity from a service or receiver after a tap, so the
  tap targets an activity directly.
- **Notification permission** may be off: `areNotificationsEnabled` (external) and the channel are checked first.

### 5. High-risk premises
| Premise | Evidence |
|---|---|
| Tapping the icon with the app already open reaches `onStart` with no new intent | `SettingsActivity` declares no `launchMode` (`AndroidManifest.xml:55-63`). NOT YET EXECUTED: run on the emulator first in chunk 1 |
| `onSaveInstanceState` (external) runs after `onStop` | Platform contract from API 28; our floor is 33 |
| The delivery observer runs only in the main process | `takeDelivery` callers: `DictationSessionService`, `InsertionOutcomeRecorder`, `OnboardingViewModel`. Re-checked 2026-12-21: the session and accessibility services declare no `android:process` |
| Samsung's launcher passes the home-app check | Samsung devices are among the 4 `launch_called` rows |

## 3. Design

### 3.1 What a visit is
A pure function in `PlayReviewPrompt.kt` replaces `isFreshLauncherOpen`. `SettingsActivity` calls it once per
`onStart`:

- Never on `DeviceTier.BLOCKED`.
- **Verified entry:** the launcher intent with no data, and either `openedByHomeApp` or
  `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY` (external). Decided at a cold start and kept in the saved state, so an instance
  opened from Android's App info page, a redirect or a notification never qualifies later either.
- **Cold open:** no saved state and a verified entry.
- **Return:** a verified entry and a known stop time at least 5 minutes ago on `elapsedRealtime`.

Everything else is not a visit and sends nothing.

### 3.2 Waiting for a quiet moment
The attempt starts at a visit's `onStart` and is cancelled at `ON_PAUSE`. Once the screen is loaded and usage allows
asking, it needs one continuous 3-second window in which the window has focus, the keyboard is closed,
`blocker` returns null and there was no touch or key.

All of these are re-read when a window ends, and a failed window starts the next one. So a take, insertion or History
recovery that finishes with the screen untouched is picked up within 3 seconds. A touch, key or focus change restarts
the window at once. The wait ends 2 minutes after it began, so it checks at most about 40 times and never in the
background.

**Model question.** `ModelUpdatePromptDecision` latches true for the activity today, which would block every later
warm visit. It will expose "checked" and "dialog visible now". A dialog seen during a visit ends that visit's attempt;
the next admitted visit starts clear.

Once Play has been asked, today's rules stand: a touch, pause or focus loss before the launch ends the attempt as
`not_resumed` and nothing retries in that visit. The reserve, recheck and launch order in `PlayReviewAttempt` does not
change.

### 3.3 What holds the card
`ReviewRunLedger` keeps the time of the last failure instead of a permanent flag:

- `clipboard`, `copy_only`, `copy_only_unverified`: neutral. They neither count towards use nor hold.
- Every other result that did not land, and every failed ending: holds for 24 hours on `elapsedRealtime`.
- A completed take still waiting for its delivery: holds, as today.

It remains process-local: a restart clears it, as today.

### 3.4 Why an established visit did not ask
`review_prompt.held` (proposed) with a closed `reason`, all proposed: `left_early` (proposed),
`never_quiet` (proposed), `other_service` (proposed), `failed_take` (proposed), `busy` (proposed),
`model_question` (proposed), `play_request_open` (proposed). At most one per visit, and only when setup, install
source, cooldown and usage all allow asking, so ordinary new users send nothing. No content, count or timing.

### 3.5 The one-time notification
`RatingNotice` (proposed) in `about/` owns the channel, scheduling and posting. `RatingNoticeWorker` (proposed) is a
thin `CoroutineWorker`. `ReviewPolicy` owns eligibility for both routes: setup, strict Play install check, cooldown and
use, with 10 dictations on 3 days for the card and 20 on 5 days for the notice.

1. **Schedule.** `InsertionOutcomeRecorder` tells the notice after its History update for a `committed` or `pasted`
   take succeeded, so the row that crosses the threshold is already countable. The immediate delivery observer is too
   early: it runs before that write is queued. The check runs off the History queue. Preferences are read first, so a
   user who was asked or notified costs no History query. An ineligible check changes nothing, so it can never
   suppress a later one. Eligible: enqueue unique one-time work with `ExistingWorkPolicy.KEEP`, 30 minutes later. No
   periodic work exists, so idle cost stays zero.
2. **Check again when due.** Every condition in step 1 is read afresh. If a take or insertion is active, or
   `SettingsActivity` is started, return `Result.retry()` with a 10-minute linear backoff, at most 6 attempts; then
   finish, and a later delivery may schedule it again.
3. **Notifications off.** Mark the notice used, report `notifications_off` (proposed), leave the cooldown untouched so
   the card can still ask.
4. **Claim, then post.** One DataStore `edit` re-checks the used mark and cooldown, then writes both. Only the caller
   that wrote them posts. A crash after the claim loses the notice; it can never show twice.


**Copy.** Channel: "Rating request". Title: "Rate EnviousWispr on Google Play". Text: "An honest rating helps other
people decide if it is right for them. You will only see this once." Low importance, no sound, no vibration, no
badge, cleared on tap.

**Tap.** `RatingLinkActivity` (proposed): not exported, invisible, excluded from Recents. It calls
`PlayStoreLink.open`, captures the outcome and finishes. If nothing could open, it shows the existing sentence
"Google Play could not be opened on this phone."

### 3.6 Shared cooldown
The notification claim and a successful Rate button tap both write `review_prompt_last_asked_ms`. Someone who has
just been sent to the listing is not asked again for 90 days.

### 3.7 Rejected
- **Looser in-app rules alone.** Misses people who never open the app, likely the majority (not measured: no row
  records an app open).
- **Google's card from the notification tap.** Google forbids a call to action that triggers the API: its quota can
  show nothing.
- **Relaxing the accessibility service hold now.** Which services can be told apart is unproven; `other_service` rows
  come first.
- **A repeat reminder.** Not approved.

## 3b. Ownership justification

*The visit rule, the shared policy and the notice live in `about/` because it already owns our relationship with the Play listing. The
alternative was the session notification controller and `SettingsActivity`; those would mix a promotional request into
heart-path surfaces and put policy in an activity.* `SettingsActivity` only forwards lifecycle and touches. Scheduling
hangs off the History outcome write because only that write knows the dictation is countable; the alternative, the
delivery observer, is simpler to reach but reads one row short.

## 4. Contract deltas

| Item | Means now |
|---|---|
| `ReviewRunLedger.hold` (was `clean`) | Null means "nothing failed in the last 24 hours of this process, and no completed take is undelivered", not "nothing ever failed in this process" |
| `review_prompt_last_asked_ms` | Last time any route asked or opened the listing, not only the card |
| `rating_notice_used` (proposed) | Boolean. Absent means never considered. True means posted, or due while notifications were off |
| `ModelUpdatePromptDecision` | Checked, plus whether the dialog is visible now, not "a question was shown in this activity" |
| `review_prompt.held{reason}` | An established visit ended without asking |
| `review_notice.result{result}` (proposed) | `posted` or `notifications_off` |
| `review_notice.opened{opened}` (proposed) | Tapped, and whether a store or browser accepted the link |

Room is unchanged. Data Safety is unchanged: the three rows are the already declared app interactions.

## 5. End-to-end state and lifecycle audit

| Class | Named case | Answer |
|---|---|---|
| Interrupted | Pause during the quiet wait | Job cancelled; `left_early` once |
| Interrupted | Process dies between claim and post | Notice lost, never repeated |
| Deleted | History cleared before the work is due | Usage re-read; finishes without posting |
| Mutated | Rotation during the wait | New instance has a stop time seconds old: not a visit. This visit is spent |
| Mutated | Model question answered, app left, user returns | Dialog no longer visible: the new visit may ask |
| Interrupted | History recovery busy at `onStart`, then ends with no touch | Next 3-second window passes |
| Concurrent | Card and notice due together | Worker retries while `SettingsActivity` is started; the claim re-checks the cooldown |
| Concurrent | Two deliveries schedule at once | Unique work with `KEEP` |
| Absent | DataStore or Room read throws | No ask, no row; a later delivery or visit tries again |
| Stale | Reboot, or wall clock moved back | A stop time after now is not a visit; a future last-asked time holds, as today |
| Restored | Return hours after process death | Bundle's stop time qualifies as a return |
| Upgrade | User asked in December by #611 | Existing timestamp holds both routes for 90 days |

## 6. Downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| Ledger expiry | `PlayReviewPrompt` | One flag per run | Time-based hold | Yes | `ReviewRunLedgerTest` |
| Last-asked writers | `ReviewPolicy.gate` | Card only | Any route | No, same read | Policy tests |
| Outcome-saved signal | `InsertionOutcomeRecorder` | Emits telemetry when its write won | Also tells the notice, isolated and off the queue | Yes, one lambda | Recorder and notice tests |
| Dialog visibility | `ModelUpdatePrompt`, `PlayReviewPrompt` | Latched per activity | Current state | Yes | Model question test |
| Three rows | `AnalyticsEvent.NAMES`, `PostHogSchema`, `PayloadSanitizer` | Closed sets | Extended | Yes | `TelemetryContractsTest`, `PostHogSchemaTest` |
| `isFreshLauncherOpen` (removed) | `SettingsActivity`, `PlayReviewPromptTest` | Cold open only | Replaced by the visit rule | Yes | New visit tests |

## 7. Failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| History read fails | Room | Schedule, worker, attempt | Nothing | None | Next delivery or visit |
| Claim write fails | DataStore | Worker | Nothing | None | A later delivery |
| Scheduling throws | WorkManager | Outcome-saved hook | Nothing; dictation unaffected | None | A later delivery |
| Posting throws | Android | Worker | Nothing | Claimed | Never, by design |
| Listing cannot open | Play and browser | `RatingLinkActivity` | "Google Play could not be opened on this phone." | Claimed | Rate button |
| Play request fails | Play | Attempt | Nothing | None | Next visit |

## 8. Caller-visible signals audit

- Absence of a `held` row does not mean a visit asked: a process kill sends nothing.
- `rating_notice_used` true does not mean seen: it also covers notifications being off.
- `launch_called` still does not mean the card appeared.
- A null stop time means a first start, never "a long time away".

## 9. Fallback source-of-truth audit

| Failure branch | Candidate | Source | Why authoritative | Acceptance predicate | If none qualifies | Consumer |
|---|---|---|---|---|---|---|
| Usage unreadable | None | Room | Only record of use | Read succeeded | Do not ask | Both routes |
| Cooldown unreadable | None | DataStore | Only record of asking | Read succeeded | Do not ask | Both routes |

## 10. File-by-file changes

- `app/src/main/java/com/envi/wispr/about/PlayReviewPrompt.kt`: visit rule, shared policy, quiet wait, `held` reasons.
- `app/src/main/java/com/envi/wispr/about/ReviewRunLedger.kt`: §3.3.
- `app/src/main/java/com/envi/wispr/about/RatingNotice.kt` (new): channel, scheduling, posting, worker.
- `app/src/main/java/com/envi/wispr/about/RatingLinkActivity.kt` (new): the tap.
- `app/src/main/java/com/envi/wispr/settings/AppPreferences.kt`: the used mark and the claim.
- `app/src/main/java/com/envi/wispr/paste/InsertionOutcomeRecorder.kt`: the outcome-saved lambda.
- `app/src/main/java/com/envi/wispr/ui/ModelUpdatePrompt.kt`: current dialog visibility.
- `app/src/main/java/com/envi/wispr/ui/SettingsActivity.kt`: forwards start, stop, entry and interactions; the
  Rate button writes the cooldown.
- `app/src/main/java/com/envi/wispr/telemetry/AnalyticsEvent.kt`: the three rows.
- `app/src/main/java/com/envi/wispr/telemetry/PostHogSchema.kt`: their closed values.
- `app/src/main/AndroidManifest.xml`: `RatingLinkActivity`.
- `scripts/visibility-allowlist.txt`: the two classes Android constructs by name.
- Local `.claude/knowledge/telemetry.md`: the rows table.

Estimate: about 350 production lines in 12 files. One PR, two chunks: (1) visit, wait, ledger and `held`; (2) the
notification.

## 11. Testing

1. **Class.** Product outcome unless marked. "When this fails, the user sees a rating request mid-dictation, twice, or
   never."
2. **Not tested:** whether Google shows its card (Play never says), and Play's listing itself.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| Visit rule: cold, Recents, App info Open then a return, 5 minutes minus and plus 1 ms, rotation, reboot, explicit intents | Product outcome | Only real opens ask | Drop the time floor |
| Quiet wait: a touch at 2.9 s postpones, then asks; keyboard open waits; 2-minute cap | Product outcome | Never interrupts, still asks | Restore cancel on touch |
| Quiet wait: busy at the start, then idle with no further input, asks | Product outcome | The only quiet moment is not missed | Re-read only on touch |
| Model question answered, then a return after 5 minutes, asks | Product outcome | One question does not block later visits | Restore the latch |
| Schedule: the 20th delivery through the real recorder and History queue enqueues work; an ineligible 19th does not stop it | Product outcome | The notice is actually scheduled | Move the hook to the delivery observer |
| Ledger: clipboard results neutral; a failure holds at 24 h minus 1 ms and clears at 24 h | Product outcome | One failure is not permanent | Restore the flag |
| Held rows: one per visit, none for new users or in cooldown, exact reason | Drift guard | Reasons can be ranked | Remove the usage check |
| Notice policy: 19/20 dictations, 4/5 days, cooldown, used mark, non-Play copy | Product outcome | Only regular users | Lower a threshold |
| Two concurrent claims on a real DataStore: exactly one wins | Product outcome | Never twice | Split the check from the write |
| Worker: busy retries, notifications off marks used and leaves the cooldown | Product outcome | Never mid-dictation | Remove the busy check |
| Telemetry names, keys and closed values | Drift guard | Rows are not dropped | Remove a schema entry |

Emulator UAT: first confirm Home and Recents returns are visits, and App info Open and the redirects are not. Then an
instrumented test seeds 19 deliveries over 5 days, records the 20th through the real recorder, and runs the real worker
once while a take is active (it defers) and once idle (it posts once, silently, and the tap opens the listing or
browser). The emulator copy is not from Play, so the test passes the install source in; production has no switch.
Founder phone, Play internal build: normal dictation unaffected, and no notification while dictating.

## 12. Blast radius & rollback

Touched: the app's own screen, one delivery lambda, preferences, telemetry. Not touched: `:audio`, `:asr`, `:polish`,
AIDL, Room, insertion, session notifications. Rollback: revert the PR; both preference keys become inert, and a queued
work item whose class is gone fails without effect on the user.

## 13. Ship criteria specific to THIS change

**Target:** >= 25 distinct external Android installation IDs asked within 30 days of public release | Verify: `SELECT uniq(distinct_id) FROM events WHERE properties.app = 'enviouswispr-android' AND ((event = 'review_prompt.requested' AND properties.result = 'launch_called') OR (event = 'review_notice.result' AND properties.result = 'posted'))`

Run it in PostHog over the public builds containing #671, with the test-install exclusions of
`.claude/knowledge/telemetry.md` RULE: customer-counts-exclude-test-installs applied across all events. Report card dispatches, notice posts, their distinct union and successful notice taps separately. Compare new Play
Console ratings with the 30 days before release. Neither count proves the request was seen.

- [ ] Coming back to the app after a break can bring up Google's card once the screen is left alone.
- [ ] The notification appears silently, once, never during a dictation, and opens the Play page.

## 13b. Known limits

- Android's notification design guide advises against rating requests; Play's notification policy does not name them.
  Founder decision 2026-12-21: keep the notification. If Google objects, remove it and resubmit.
- The notification cannot know whether someone already rated.
- People with notifications off never get it, even if they turn them on later. They can still get the card.
- Clipboard-only users never reach the usage count, as in #611.
- A dictation that finishes while the phone reboots before its History write is not counted until the next one.
- The founder's phone cannot show either route before 2027-03-04 because it was asked on 2026-12-04.
- Ratings themselves are outside our control; the target counts people asked.

## 14. Open questions

None before Gate 2.

## 15. Related

#611, #613 (the original request), #521 (install source), #176 (telemetry).
