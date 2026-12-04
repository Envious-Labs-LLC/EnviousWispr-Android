# Issue #611 — Ask established users for a Google Play rating — 2026-12-04

## Preface — Lane + Hardware UAT declaration

- Tier: MEDIUM (new runtime behaviour in the main app; no heart-path, process, AIDL or Room schema change).
- Hardware UAT: N. Nothing on trigger, capture, ASR, finalization or insertion changes. Emulator UAT verifies
  the Rate link; JVM tests cover the attempt orchestration; the founder's Play-installed phone pass (rung 2)
  verifies whether the card appears.

## Preface — User Rubric

Persona: the busy professional who dictates daily through the side button (brand-guide persona "daily
dictator"). Does this interrupt them? No: nothing appears while they dictate in another app; Google's own
card appears at most once per 90 days, only when they open EnviousWispr themselves, after real use. Does it
cost them anything? One dismissible system card. Does it help reach 100k? Ratings are the store's trust
signal; a listing with ~0 ratings converts worse than one with dozens.

### Cross-persona check
New user in setup: never asked (onboarding must be complete and use must span 3 days). Sideloaded copy:
never asked (Play cannot take a rating from it). User who never opens the app after setup: never sees the
card; the What's New button remains.

## 0. TL;DR

Use Google Play's In-App Review (`com.google.android.play:review:2.0.2`). When an established user opens
EnviousWispr (the main `SettingsActivity`, fresh open only), ask Play to show its rating card. Established
means: onboarding complete, installed from Play, at least 10 completed dictations in History on at least 3
distinct local days, and not asked in the last 90 days. Add "Rate EnviousWispr on Google Play" to What's
New. Two new PostHog rows.

## 1. Problem

Play shows almost no ratings while PostHog shows ~182 monthly / 95 weekly / 37 daily active production
installs (2026-12-04). The app never asks. The only Play link is What's New's "Check for updates"
(`about/PlayStoreLink`).

## 2. Goals & non-goals

### 2.1 Goals
- Google's rating card reaches established Play users at a calm moment, at most once per 90 days.
- A permanent, user-initiated "Rate" button.
- Measurement of how often we ask (Play never says whether the user rated).

### 2.2 Non-goals
- No prompt right after a dictation (founder decision 2026-12-04, Gate 1: "When they open the app"). Doing
  so would need our Activity over the app the user is typing in.
- No custom "Do you like EnviousWispr?" pre-question (Play policy forbids gating or soliciting ratings).
- No Galaxy Store rating.

## 2.5 Grounding brief

### 1. Producer → owner → consumer
- Completed dictations: `history/TranscriptEntity` rows with `status = STATUS_COMPLETED` and `createdAtMs`,
  written by the session owner (`DictationSessionService` via `HistoryWriteQueue`). Read-only consumer added
  here: one new DAO query returning recent completed `createdAtMs` values. No new producer on the session
  path.
- Onboarding: `AppPreferencesState.onboardingComplete` (DataStore `enviouswispr_settings`).
- Install source: `telemetry/InstallSource.of(context)`; `PLAY` is the only value that can be rated
  (precedent: `InstallReferralReporter` gates on `InstallSource.PLAY`).
- Last asked: NEW DataStore key `review_prompt_last_asked_ms` in `AppPreferences` (its owner for app-level
  persisted choices).
- Telemetry: `telemetry/AnalyticsEvent` (closed sealed set), `AnalyticsEvent.NAMES`, `PostHogSchema` and
  `PayloadSanitizer` allowlists, `AnalyticsEventTest` / `TelemetryContractsTest`.

### 2. Existing authority
- `about/PlayStoreLink.open` already opens the listing (Play app first, browser fallback). Reused for the
  Rate button.
- No existing review or rating code (grep `ReviewManager|requestReviewFlow|rating` in `app/src`, 2026-12-04).

### 3. Prior attempts
None in issues, session log or knowledge (grep 2026-12-04).

### 4. Boundaries a naive design misses
- The recorder never has a visible Activity (`VoiceInputActivity` is a windowless trampoline), so the card
  can only show from `SettingsActivity`.
- `SettingsActivity` is recreated on rotation/theme change: only a fresh creation (`savedInstanceState ==
  null`) may start an attempt.
- The onboarding screen is rendered inside the same activity; asking requires `onboardingComplete`.
- `VoiceInputActivity` opens `SettingsActivity` when the microphone permission is missing, and such a user
  can still have History. The launcher intent gate (§3.3) excludes that redirect regardless of History.
- Play's own quota may silently show nothing; `launchReviewFlow` completes the same either way.
- Pausing does not cancel `lifecycleScope`; an attempt must be cancelled explicitly on pause (§3.4).

### 5. High-risk premises
- `com.google.android.play:review:2.0.2` is the current artifact (Google Maven `maven-metadata.xml` and the
  Kotlin integration guide, read 2026-12-04). It pulls `play-services-basement` / `play-services-tasks`;
  APK size delta measured at build.
- Data Safety (Google's in-app review guide, Data Safety section, read 2026-12-04): the rating and review text
  are collected by Google Play for the store; Google leaves each app's form answers to the developer. Compared
  with `docs/play-data-safety-answers.md` (2026-12-04): the two new PostHog rows fall under the declared "App
  interactions / Analytics"; the rating never reaches Envious Labs. Form unchanged.
- Testing: the guide lists the prerequisites (enrolled internal tester, primary account selected in Play, app
  in that account's library, no existing review) and removes quota for internal-track installs; it does not
  guarantee display.

## 3. Design

Revised after Codex plan rounds 1 and 2 (all findings adopted).

### 3.1 Eligibility source
Eligibility is defined over retained History. A row counts when `status = STATUS_COMPLETED` AND
`interrupted = 0` AND `createdAtMs <= now` AND `insertionResult` is `committed` or `pasted` (an allowlist, from
code review rounds 1 and 2: a history-only audio recovery is stored `completed` and must not count; a clipboard
copy is stored `insertion_interrupted` whether the clipboard was the designed destination or a fallback, so no
clipboard row counts). Accepted limit: a clipboard-only user is never asked automatically and keeps the Rate
button. Telling the two copies apart would change what the session writer records, outside this change. This excludes the stale-unrouted recovery
(`TranscriptDao.recoverStaleUnroutedRows` writes `completed` with `interrupted = 1` and `delivery_unknown`).
A verified manual recovery (`TranscriptRepository.markRecoveredInsertion`, `interrupted = false`) counts once
at the take's original `createdAtMs`: the user did get those words. Onboarding practice rows are not
distinguishable in the entity and may contribute to both thresholds (count and days); History is a proxy.
Eligibility uses the retained History snapshot at query time; a later deletion affects only the next attempt.

New DAO read: `SELECT createdAtMs FROM transcripts WHERE status = 'completed' AND interrupted = 0 AND
createdAtMs <= :nowMs AND insertionResult IN (...)` returning `List<Long>`; no LIMIT, so older days are never hidden (one-shot, on `IO`).
Day grouping happens in pure Kotlin with ONE `nowMs` and ONE `ZoneId` snapshot taken at the start of the
attempt.

### 3.2 Policy (pure)
New file `about/PlayReviewPrompt.kt`:

```kotlin
internal enum class ReviewHold { ONBOARDING, NOT_PLAY, ASKED_RECENTLY, TOO_FEW_DICTATIONS, TOO_FEW_DAYS }
internal sealed interface ReviewEligibility {
    data object Ask : ReviewEligibility
    data class Hold(val reason: ReviewHold) : ReviewEligibility
}
internal object ReviewPolicy {
    const val MIN_COMPLETED = 10
    const val MIN_DAYS = 3
    val COOLDOWN_MS: Long = TimeUnit.DAYS.toMillis(90)
    fun gate(prefs: ReviewPromptPrefs, source: InstallSource, nowMs: Long): ReviewHold?
    fun decide(prefs: ReviewPromptPrefs, source: InstallSource, completedAtMs: List<Long>, nowMs: Long, zone: ZoneId): ReviewEligibility
}
```
Order: onboarding, install source, cooldown (a `lastAskedMs` after `now` holds), then count and days.
`gate` runs before the Room read so a held user costs no query.

### 3.3 Admission (which opens may ask)
Play means Play both recorded and started the install (`reviewInstallSource`: the installer of record can be
set by hand, the initiating installer cannot; telemetry's own `InstallSource.of` is unchanged; confirming review 2).
Never on a blocked phone (`DeviceTier.BLOCKED`: the unsupported-phone screen is the only surface; confirming
review). Only a FRESH launcher open: `SettingsActivity.onCreate` with `savedInstanceState == null` AND
`intent.action == Intent.ACTION_MAIN` AND `intent.hasCategory(Intent.CATEGORY_LAUNCHER)` AND
`intent.data == null` AND the sender is the default home app (`openedByHomeApp`: the activity's referrer
against the resolved `CATEGORY_HOME` package, with a manifest `<queries>` entry for it; Android Settings'
"App info, Open" sends the same launcher intent; code review round 15; a referrer the sender wrote itself in
`EXTRA_REFERRER` or `EXTRA_REFERRER_NAME` is refused, so only Android's record of the caller counts; round 17) AND the intent does not carry `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY` (a cold return from
Recents after the process died replays the launcher intent with a null bundle; code review round 4). Every other sender in the tree uses an explicit intent with no action and is excluded
by construction: the microphone redirect (`VoiceInputActivity`), the polish-notice notification
(`DictationNotificationController.showPolishNotice`), the accessibility guide return
(`AccessibilityGuideActivity`). Restoration, Recents and warm resumes never reach `onCreate` with a null
bundle, so they never ask; this misses some calm opens and is accepted (fails closed). The predicate is a
pure function (`isFreshLauncherOpen`) so it is unit-tested.

### 3.4 Attempt
`PlayReviewPrompt(prefs: AppPreferences, history: TranscriptRepository, gateway: ReviewGateway, clock, zone)`,
where `ReviewGateway` is a small internal interface over Play's `ReviewManager` (external) (the real one wraps
`ReviewManagerFactory.create`; JVM tests use a double). One admitted launch starts ONE `Job` in
`lifecycleScope`; a `LifecycleEventObserver` cancels that job on the first `ON_PAUSE` and a window-focus
listener cancels it on the first focus loss. It is never restarted on resume or focus return.

1. In-flight guard: a companion `AtomicBoolean`, `compareAndSet(false, true)` before any read, released
   exactly once in the attempt's `finally` (which also detaches both listeners on every exit) and never by
   the Play Task's completion. It prevents two simultaneous attempts in one process; it is never a permanent
   latch.
2. Wait until the screen is past its loading view (the same four states as `AppUiState.loading`: shell,
   History, Dictionary and readiness loaded; code review round 18) with onboarding not showing, then `delay(1_500)`.
   The user's first touch or key in the app (`SettingsActivity.onUserInteraction`) cancels the attempt for
   this open: someone typing a History search is busy, and before the reservation that costs no cooldown
   (code review round 6). The card therefore asks only someone who opened the app and paused.
   Before requesting, require the activity RESUMED with window focus AND no take in progress
   (`RecordingOverlayState.snapshots.value.phase == IDLE`, the session owner's own state, read only; a
   bubble-started take can be recording while the app opens; code review round 4).
3. Authoritative read: new `AppPreferences.readReviewPromptPrefs(): ReviewPromptPrefs?` reading
   `dataStore.data.first()` once; an exception returns null and ends the attempt (never `state`, which emits
   defaults on an I/O error).
4. `gate`, then, off main, the attempt waits for the model-update question's own decision for this visit
   (`ModelUpdatePromptDecision`, activity-scoped, set by `ModelUpdatePrompt` once it has checked); a visit that
   shows that question never shows the card (rounds 22 and 25),
   then the DAO read (exception ends the attempt), then `decide`. A `Hold` ends silently: holds are
   the normal case on every open and send no row.
5. Play's manager is built only here, after every hold passed (an ineligible visit never touches Play; a build
   failure is `request_failed`; confirming review). At most one Play request open per process: our timeout ends only our wait, so a Play that never answers is
   asked nothing more until it does, a silent hold with no row since Play was not asked (`PlayRequestStillOpen`;
   code review rounds 13 and 14). `requestReviewFlow()` awaited with `withTimeoutOrNull(5_000)`; cancellation propagates. Failure, timeout or
   synchronous exception: row `request_failed`, nothing written. From this step on, a cancellation before the
   launch call emits `not_resumed` exactly once (in a `NonCancellable` block).
6. Recheck every step-7 condition first (Play may have taken seconds; a take started meanwhile ends the attempt
   as `not_resumed` with NO cooldown spent; code review round 11). Then reserve the cooldown: `AppPreferences.setReviewPromptLastAskedMs(clock())`. Failure: row
   `cooldown_write_failed`, no launch.
7. On main, recheck RESUMED, window focus, a clean run (`ReviewRunLedger`, issue #611's "no failed take in that run": a completed take counts only once
   its words LANDED, committed or pasted; any other delivery of it, any ending but a delivery, cancel, discard or
   silence, or a completed take still awaiting delivery holds the card. The journal writer reports each ending and
   `TakeDeliveryObserver` each delivery the moment they happen; no journal also holds. Fail closed, so a mixed
   clipboard user loses the ask for that run only; code review rounds 7 to 10; checked before the request too), an idle take and no insertion waiting for its editor
   (`PasteAccessibilityService.insertionPending`; a split-screen History retry keeps our app focused; code
   review round 5) and no dictionary Undo notice on screen (`PasteAccessibilityService.undoNoticeShowing`, a
   non-focusable overlay; code review round 6) and no assistive service on: touch exploration
   (`AccessibilityManager.isTouchExplorationEnabled`) no History recovery running (`HistoryRecoveryCoordinator.busy`: an audio replay started by
   `SettingsActivity.onStart` is cancelled if the card stops the activity; code review round 13), or ANY accessibility service but ours ENABLED in the setting, not only bound, so one reconnecting
   still counts (`AccessibilityPermission.othersEnabled`; code review round 12) (Switch Access,
   Voice Access, braille; their actions reach no touch callback, so their users are never asked and keep the Rate
   button; fails closed on non-assistive services too; code review rounds 7 and 11); if any is lost (or the job was cancelled after step 6), keep the
   reservation and send `not_resumed`.
8. After the final foreground check, on main and without suspending: detach the pause and focus listeners (the
   card itself takes focus), then `launchReviewFlow(activity, info)`. A synchronous exception: `launch_failed`.
   The call returning sends `launch_called` at once; nothing listens for Play's completion, which can be lost when
   the task is removed from Recents with the card up (code review round 5).
   Completion reveals neither display nor submission, so no row claims either.

### 3.5 Rate button
`WhatsNewPage`: an `OutlinedButton` "Rate EnviousWispr on Google Play" under the update button, calling
`PlayStoreLink.open` and capturing `review_link.opened` with boolean `opened` (intent dispatched, including
the browser fallback). Its failure reuses "Google Play could not be opened on this phone." Google's guide
says a button must not call the review API; it opens the listing instead.

## 3b. Ownership justification
The prompt lives in `about/` beside `PlayStoreLink`: both are our relationship with the Play listing. It is
UI-process, activity-scoped and holds no state beyond one DataStore key. The alternative was
`EnviousWisprViewModel`; rejected because the Play API needs an `Activity` and the view model must not hold
one. `SettingsActivity` gains the admission check and one call, no logic.

## 4. Contract deltas
- DataStore: new key `review_prompt_last_asked_ms` (Long). Absent = never asked. No migration.
- DAO: new read `deliveredCreatedAtMs(nowMs)`; no schema change (Room version stays 12).
- PostHog: `AnalyticsEvent.ReviewPromptRequested(result: ReviewPromptResult)` (`review_prompt.requested`) and
  `AnalyticsEvent.ReviewLinkOpened(opened: Boolean)` (`review_link.opened`); both names join
  `AnalyticsEvent.NAMES`. `ReviewPromptResult` wire tokens: `launch_called`, `request_failed`,
  `cooldown_write_failed`, `not_resumed`, `launch_failed`; they join the closed `result` value rule in
  `PostHogSchema`. `opened` joins `PayloadSanitizer`'s allowed keys as a boolean. One row per attempt that
  reached step 5; holds and pre-request cancellations send nothing.
- Data Safety form: unchanged; compared with the submitted answers (§2.5.5).

## 5. State and lifecycle audit (six classes)
| Class | Case | Answer |
|---|---|---|
| Interrupted | Pause or focus loss during the delay or the request | The attempt job is cancelled at once and never restarted; no row before step 5, `not_resumed` once from step 5 until the launch call; the card's own focus change after launch cannot cancel (listeners detached) |
| Deleted | User deletes History | Deleted before the query: fewer rows, may hold. After the query: affects only the next attempt |
| Mutated | Rotation or theme change | Pause cancels the job; the recreated activity has a bundle and starts nothing |
| Concurrent | Two fresh launcher creations | In-flight `AtomicBoolean`; a later attempt reads the reserved timestamp |
| Absent | DataStore or Room read throws; Play Store missing | Reads end silently; Play failure is `request_failed` |
| Stale | Clock moved backward | Future rows ignored; future `lastAskedMs` holds; one `now`/zone snapshot per attempt |

## 6. Downstream consumers
History screen, recovery and journal: unaffected (read-only query). `app.launched` settings projection:
not extended (the timestamp is not a setting).

## 7. Failure mode × caller
| Failure | Result |
|---|---|
| Play Store missing, disabled or slow | `request_failed` (timeout 5 s), nothing written, retried on a later eligible open |
| Cooldown write fails | `cooldown_write_failed`, no launch |
| Focus lost after reservation | `not_resumed`, reservation kept (next try in 90 days) |
| Play quota suppresses the card | Indistinguishable from shown; `launch_called`, reservation kept |
| `launchReviewFlow` fails | `launch_failed`, reservation kept |
| `PlayStoreLink.open` fails | Existing "Google Play could not be opened on this phone." line, `opened = false` |

## 8. Caller-visible signals
Only Google's card and the new button. No toast, no notification, no copy of ours around the card.

## 9. Fallback source of truth
History rows are the source of truth for use; the DataStore key for the cooldown. No second home.

## 10. File-by-file changes
- `app/build.gradle.kts`: `implementation("com.google.android.play:review:2.0.2")`.
- `about/PlayReviewPrompt.kt` (new): `ReviewHold`, `ReviewEligibility`, `ReviewPolicy`, `ReviewPromptPrefs`,
  `ReviewGateway` + Play implementation, `PlayReviewPrompt`.
- `history/TranscriptDao.kt`: `deliveredCreatedAtMs(nowMs: Long): List<Long>`; `TranscriptRepository` passes
  it through.
- `settings/AppPreferences.kt`: key `review_prompt_last_asked_ms`, `readReviewPromptPrefs()`,
  `setReviewPromptLastAskedMs()`.
- `ui/SettingsActivity.kt`: admission check and one call; no logic.
- `ui/AppActions.kt`: `ShellActions.onRatedOnPlay: (opened: Boolean) -> Unit`.
- `ui/SettingsActivity.kt`: wires it to `Telemetry.capture(AnalyticsEvent.ReviewLinkOpened(opened))`.
- `ui/AppShell.kt`: the `SettingsPage.WhatsNew` route passes `actions.shell.onRatedOnPlay`.
- `ui/SettingsPages.kt`: Rate button on `WhatsNewPage(onSeen, onRatedOnPlay)`; one callback per tap.
- `telemetry/AnalyticsEvent.kt`, `PostHogSchema.kt`, `PayloadSanitizer.kt`: rows above.
- Local `.claude/knowledge/telemetry.md` rows table.

## 11. Testing
- `PlayReviewGatewayDeviceTest` (device): the production adapter `playReviewGateway` over Play's
  `FakeReviewManager` (external) launches the very card Play prepared (code review round 9).
- `PlayReviewPromptTest` (JVM, decision): each `ReviewHold`; boundaries 9/10 rows, 2/3 days, 90 days minus/plus
  one millisecond; a day split by timezone; future rows and future `lastAskedMs`; old days beyond any recent
  window still count.
- `PlayReviewPromptTest` (JVM, orchestration with a `ReviewGateway` double and fake prefs): request failure,
  timeout and synchronous throw write nothing; write failure skips launch; pause between reservation and
  launch keeps the reservation and sends `not_resumed`; pause-then-resume during the delay and while the
  request is pending ends the attempt, sends `not_resumed` once if the request had started, and never restarts
  it; the launch's own focus change does not cancel or change the row; the guard is released once, and an old Play
  Task completing cannot release a newer attempt's guard; concurrent admission runs one attempt; cancellation
  propagates; the guard is released after every path.
- `SettingsActivity` admission predicate extracted as a pure function and tested for launcher, explicit
  (mic redirect, notification, guide), with-data and restored cases.
- DAO (`androidTest`, beside `TranscriptRouteDaoTest`): interrupted, delivery-unknown and non-completed rows
  excluded; recovered-insertion row included; future rows excluded.
- `AnalyticsEventTest`, `PostHogSchemaTest`, `TelemetryContractsTest`: both rows and every result token.
- Emulator UAT: the Rate button opens the listing (or the browser); an emulator copy is not from Play, so the
  card path is covered by the JVM tests, not by the emulator.
- Founder phone (internal test track): with the enrolled primary account selected in Play, the app in its
  library and no existing review, record whether the card appears, separately from the API result row.

### 11.1 Hardware UAT
Not required (no heart path).

### 11.2 Other obligations
`./gradlew :app:testDebugUnitTest` count, `:app:assembleDebug`, APK size delta.

## 12. Blast radius & rollback
Main-process UI only. Worst case: the card appears more often than intended (bounded by Play's quota) or
never. Rollback: revert the commit; the DataStore key is inert.

## 13. Ship criteria
Unit tests green; emulator UAT receipt; Codex all-clear with confirming re-run; founder phone pass.

## 14. Open questions
None for the founder. Thresholds 10 / 3 days / 90 days are the plan's defaults, changeable in one place.

## 15. Related
#38 (What's New update button), #468 (install source), #176 (telemetry).
