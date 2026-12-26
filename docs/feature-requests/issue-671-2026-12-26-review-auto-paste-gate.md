# Issue #671 — Gate Google Play Rating Prompt and Notice on Healthy Auto-Paste — 2026-12-26

GitHub issue: `#671`. Tier: SMALL. Status: APPROVED (founder autopilot 2026-12-26).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code (`app/**`, plus this plan under `docs/feature-requests/`)
mixed_pr: true

- `Code` (`app/**`): `tests`, `codex-review`, `hardware-uat` (skipped as non-heart-path; emulator UAT verifies the auto-paste gate and rating notice path)
- `Docs/dev-tooling` (`docs/feature-requests/**`): `cited-symbols`

**PAR rows closed:** none. Google Play ratings have no macOS counterpart.

**Hardware UAT:** N. Nothing on trigger, capture, ASR, text finalization, insertion, or model loading changes; this change only tightens the rating-prompt and rating-notification gates in `about/` (plus replacing the duplicate inline ledger lambda in `SettingsActivity.startReviewVisit`), verified by JVM unit tests and emulator UAT.

## Preface — User Rubric

1. **Who is this user in this moment?** **Diana Foster** (senior PM) just tried to dictate a quick reply in Gmail, realized auto-paste stopped working, and tapped the EnviousWispr launcher icon to see why and turn it back on. Thirty seconds ago her words went to the clipboard instead of Gmail; thirty seconds from now she wants auto-paste back on and working.
2. **Why would they want this?** "Don't ask me to rate your app on Google Play at the exact moment I opened it to fix a broken permission or right after a dictation failed."
3. **How would they invoke it?** Reactive. Google Play's in-app review card fires after a quiet window in `SettingsActivity`; the one-time silent rating notification (`RatingNotice`) fires 30 minutes after the 20th delivered dictation via `RatingNoticeWorker`.
4. **What app are they in?** EnviousWispr (`SettingsActivity`) when opening the app to recover auto-paste; any app (Gmail, WhatsApp, Slack) when `RatingNoticeWorker` runs in the background.
5. **What is their natural input?** Opening EnviousWispr to read the auto-paste recovery card, tapping "Turn auto-paste back on", pressing the Android Accessibility Shortcut (Samsung Side + Volume Up) while reading the Permissions screen, or pausing after a failed dictation.
6. **What does success feel like?** She reads the recovery instructions and turns auto-paste back on with zero rating pop-up interrupting her; later, on a healthy visit (or after healthy dictations when auto-paste is live and no take recently failed), the rating request still reaches her calmly.
7. **What does wrong-not-broken look like?** Google Play's rating dialog pops up 1–4 seconds after she opens a screen telling her auto-paste is switched off, or a rating notification arrives 20 minutes after a failed take — turning a happy regular user into a 1-star reviewer or silent churn.
8. **What would a power user hack around this to get?** Dismissing the Play card immediately, turning off notifications for the app, or leaving a frustrated rating before fixing auto-paste.
9. **What level of control would they want?** Automatic suppression when auto-paste is unhealthy or a recent take failed; the manual "Rate EnviousWispr on Google Play" button on What's New remains available whenever the user chooses it.

### Cross-persona check

- **Diana Foster**, **Meera Patel**, **Frank Chen**: never ambushed by a rating dialog while reading recovery instructions for broken auto-paste or right after a failed take.
- **Priya Ramachandran**, **Marcus Weber**: power users who dictate daily via the bubble and occasionally toggle the accessibility shortcut in-place on `SettingsActivity` are not prompted during a broken-permission visit, while healthy cold starts where `PasteAccessibilityService` binds within the quiet window still work.
- **Dr. Elena Vasquez**: privacy-first; adding one closed-set hold reason (`auto_paste_unavailable`) under existing `review_prompt.held` sends no user content, text, or personal data.
- **Aaron Wu**: users with another assistive accessibility service enabled keep their existing `OTHER_SERVICE` precedence on `PlayReviewPrompt` and retain the settled #671 behavior on `RatingNotice`.

---

## 0. TL;DR

`PlayReviewPrompt` currently never checks `AutoPasteReadiness`, and `RatingNotice` checks neither `AutoPasteReadiness` nor `ReviewRunLedger.RUN.hold`. Production telemetry read on 2026-12-26 (corroborating process-start `app.launched` rows 0.8–4.3 s before `review_prompt.requested` `launch_called`) motivated closing this gap: a user opening the app when auto-paste is off or switched off can be shown Google Play's rating flow right over the recovery screen, and the 30-minute delayed rating notification can fire while auto-paste is off or minutes after a failed take in the same process. This SMALL change gates both `PlayReviewPrompt` and `RatingNotice` on live auto-paste (`AutoPasteAvailability.LIVE` via `AutoPasteReadiness.evaluate`), captures revoked initial visit state synchronously in `PlayReviewPrompt.start`, adds a closed `ReviewHeldReason.AUTO_PASTE_UNAVAILABLE` hold reason (`auto_paste_unavailable`), re-checks the notice runtime gate after the DataStore claim write before posting, and consolidates `reviewLedgerHold` as the single owner of `ReviewRunLedger.RUN.hold` + `Telemetry.journal == null` across both rating paths.

## 1. Problem

1. **In-app Play review fires on broken-auto-paste opens:**
   - `PlayReviewPrompt.start` (`app/src/main/java/com/envi/wispr/about/PlayReviewPrompt.kt:475`) checks `assistiveServiceOn`, `RecordingOverlayState`, `PasteAccessibilityService.insertionPending`, `PasteAccessibilityService.undoNoticeShowing`, `historyRecovery.busy`, and `ledger()`, but never checked `AutoPasteReadiness`.
   - In the 2026-12-26 telemetry report (unverified independently by this plan; based on `app.launched` snapshots preceding `review_prompt.requested` `launch_called` by 0.8–4.3 s across builds `371`, `390`, `393`, `405`), 4 of 6 `launch_called` events followed launches whose `auto_paste_state` was `off` or `switched_off`. Because established bubble users rarely tap the launcher icon unless something broke, opening EnviousWispr to fix auto-paste trips the 3-second quiet window over the recovery screen.
2. **Delayed rating notification ignores auto-paste health and recent failed takes (`audit-privacy-app` P2-6):**
   - `RatingNotice.check` (`app/src/main/java/com/envi/wispr/about/RatingNotice.kt:181`) checks `busy` (`RecordingOverlayState`, `insertionPending`, `SettingsActivity.onScreen`), prefs, install source, and `deliveredCreatedAtMs`, but never checked `AutoPasteReadiness` or `ReviewRunLedger.RUN.hold`.
   - If auto-paste goes off or a take fails during the 30-minute `DELAY_MINUTES` window after the 20th delivery (or while the DataStore claim write suspends), `RatingNoticeWorker` posts `"Rate EnviousWispr on Google Play"` over a broken experience.

## 2. Goals & non-goals

### 2.1 Goals

- `PlayReviewPrompt` never requests or launches Google Play's rating flow unless `AutoPasteReadiness.evaluate` returns `AutoPasteAvailability.LIVE` and auto-paste was not revoked when the visit started.
- `PlayReviewPrompt.start` captures whether auto-paste is revoked (`NOT_PERMITTED` or `SWITCHED_OFF_UNEXPECTEDLY`) at visit creation (before waiting for `screenReady`). After eligibility, `MODEL_QUESTION`, and `OTHER_SERVICE` precedence checks, a visit that started revoked (or becomes revoked mid-visit) holds immediately with `ReviewHeldReason.AUTO_PASTE_UNAVAILABLE` even if the user flips auto-paste back on in-place via the Accessibility Shortcut.
- Established visits starting in `PERMITTED_NOT_RUNNING` (normal cold-start bind window) wait in `waitForQuiet` so a binding service reaches `LIVE` and still asks, while a crashed/unbound service holds with `AUTO_PASTE_UNAVAILABLE` on leave or 2-minute timeout.
- `RatingNotice` shares one `reviewLedgerHold` owner with `SettingsActivity.startReviewVisit`, refuses to schedule or post when auto-paste is `NOT_PERMITTED` or `SWITCHED_OFF_UNEXPECTEDLY` (without claiming `noticeUsed`, spending the 90-day cooldown, or wasting WorkManager retries), defers via WorkManager retry (`MAX_ATTEMPTS`) when `PERMITTED_NOT_RUNNING` or ledger `BUSY`, aborts cleanly without claiming on `FAILED_TAKE` or missing `Telemetry.journal`, and re-checks the runtime gate immediately after `claim` succeeds before posting.
- Update `RatingNoticeDeviceTest` so the emulator test stages real `PasteAccessibilityService` binding and proves both the auto-paste-off block and the healthy-live post.

### 2.2 Non-goals

- No change to `AutoPasteReadiness`, `PasteAccessibilityService`, `AccessibilityPermission`, `SettingsPages`, `SettingsActivity.onCreate`, or insertion delivery.
- No change to the manual What's New "Rate" button (`PlayStoreLink.open` / `SettingsActivity.ratedOnPlay`): explicit user taps are always honored.
- No change to `RatingNotice` regarding `OTHER_SERVICE` (settled in `docs/feature-requests/issue-671-2026-12-21-rating-reach.md`: other-service users can still receive the notification because they act on it themselves).
- No change to `ReviewUse` thresholds (10/3 card, 20/5 notice) or 90-day cooldown.

## 2.5 Grounding brief

### 1. Trace producer → owner → consumer, end to end

Verified via `/usr/bin/grep -rn "PlayReviewPrompt\|RatingNotice\|ReviewRunLedger\|ReviewHeldReason" app/src/main/java/`:

- **Auto-paste permission & liveness producer:** `AccessibilityPermission.isGranted` (`app/src/main/java/com/envi/wispr/paste/AccessibilityPermission.kt:21`) reads `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES`; `PasteAccessibilityService.lifecycle` (`app/src/main/java/com/envi/wispr/paste/PasteAccessibilityService.kt:112`) publishes `PasteLifecycle` (`bound` + `marker`) from `publishBinding` on `onServiceConnected`, `onUnbind`, `onDestroy`. `AutoPasteReadiness.evaluate` (`app/src/main/java/com/envi/wispr/paste/AutoPasteAvailability.kt:99`) combines both into `AutoPasteAvailability` (`LIVE` iff `GRANTED && lifecycle.bound`).
- **Run-ledger producer:** `Telemetry.bootstrap` -> `startMainProcessWork` wires `TakeJournalWriter(..., onEnding = ReviewRunLedger.RUN::ended)` (`app/src/main/java/com/envi/wispr/telemetry/Telemetry.kt:136`). `ModelBootstrapApplication.takeDeliveryObserver` wires `onDelivery = ReviewRunLedger.RUN::delivered` (`app/src/main/java/com/envi/wispr/models/ModelBootstrapApplication.kt:134`). `ReviewRunLedger.hold` (`app/src/main/java/com/envi/wispr/about/ReviewRunLedger.kt:58`) returns `FAILED_TAKE` for 24 hours after a failure, `BUSY` while `awaitingDelivery` is non-empty, else `null`.
- **In-app review owner & consumer:** `SettingsActivity.onStart` -> `startReviewVisit()` (`app/src/main/java/com/envi/wispr/ui/SettingsActivity.kt:340`) calls `PlayReviewPrompt.start` (`app/src/main/java/com/envi/wispr/about/PlayReviewPrompt.kt:456`), which synchronously constructs `PlayReviewAttempt` before launching the coroutine that waits on `screenReady.first { it }` (`app/src/main/java/com/envi/wispr/about/PlayReviewPrompt.kt:494`). `SettingsActivity.kt:349` passes `ledger = ::reviewLedgerHold`. `PlayReviewAttempt.run` checks eligibility, calls `waitForQuiet` (`app/src/main/java/com/envi/wispr/about/PlayReviewPrompt.kt:406`), requests Play, re-checks foreground/blocker before and after `reserve`, and emits `AnalyticsEvent.ReviewPromptRequested` or `AnalyticsEvent.ReviewPromptHeld`.
- **Rating notification owner & consumer:** `InsertionOutcomeRecorder.forProcess` (`app/src/main/java/com/envi/wispr/paste/InsertionOutcomeRecorder.kt:158`) invokes `RatingNotice.deliverySaved(context)` after a winning `COMMITTED`/`PASTED` History write -> `RatingNotice.scheduleIfDue` enqueues unique `RatingNoticeWorker` (`app/src/main/java/com/envi/wispr/about/RatingNotice.kt:230`) delayed 30 minutes -> `RatingNotice.run` -> `RatingNoticeCheck.run` (`app/src/main/java/com/envi/wispr/about/RatingNotice.kt:43`), which calls suspending `claimRatingNotice` (`app/src/main/java/com/envi/wispr/settings/AppPreferences.kt:311`) before `post()`.
- **Telemetry sanitizer consumer:** `PostHogSchema.values["reason"]` (`app/src/main/java/com/envi/wispr/telemetry/PostHogSchema.kt:115`) dynamically includes `ReviewHeldReason.entries.map { it.wire }`, so adding an enum entry to `ReviewHeldReason` automatically updates the PostHog allowlist without modifying `PostHogSchema.kt`.

### 2. Find the existing authority before proposing one

- **Auto-paste readiness authority:** `AutoPasteReadiness.evaluate` (`app/src/main/java/com/envi/wispr/paste/AutoPasteAvailability.kt:99`) is the single authoritative combinator of permission + liveness (pinned by `.claude/rules/code-gotchas.md` RULE: `auto-paste-readiness-is-liveness-not-the-setting-string`). `DictationSessionService` already evaluates it synchronously via `AccessibilityPermissionCheck.of(AccessibilityPermission.isGranted(...))` and `PasteAccessibilityService.lifecycle.current.value`. No new readiness authority is proposed.
- **Process failure-hold authority:** `ReviewRunLedger.RUN` (`app/src/main/java/com/envi/wispr/about/ReviewRunLedger.kt:74`) paired with the `Telemetry.journal == null` fail-closed guard moved out of `SettingsActivity.kt:349` into one shared helper `reviewLedgerHold` used by both `SettingsActivity.startReviewVisit` and `RatingNotice.check`.
- **Rating policy & held-reason authority:** `about/PlayReviewPrompt.kt` (`ReviewHeldReason`, `PlayReviewAttempt`, `PlayReviewPrompt`) and `about/RatingNotice.kt` (`RatingNoticeCheck`, `RatingNotice`).

### 3. Read prior attempts and live direction

- Original `#671` plan (`docs/feature-requests/issue-671-2026-12-21-rating-reach.md`, shipped in PR `#672`) introduced the warm-visit rule, quiet wait, `review_prompt.held`, and `RatingNotice`.
- Settled decisions preserved: no sentiment pre-question, shared 90-day cooldown, silent once-ever notification, `OTHER_SERVICE` applies only to the in-app card, clipboard-only users do not reach `deliveredCreatedAtMs` (`app/src/main/java/com/envi/wispr/history/TranscriptDao.kt:57`).

### 4. Lifecycle, trust and process boundaries a naive design would miss

- **Main process only:** `SettingsActivity`, `PasteAccessibilityService`, `RatingNoticeWorker`, `Telemetry.journal`, and `ReviewRunLedger.RUN` all live in the main process (no `android:process` declaration).
- **Setting string vs. liveness (`PERMITTED_NOT_RUNNING`):** Checking only `AccessibilityPermission.isGranted` misses a crashed/unbound accessibility service (where Permissions shows "Auto-paste is not connected"). Conversely, rejecting `PERMITTED_NOT_RUNNING` immediately without waiting would break normal cold starts while Android finishes binding `PasteAccessibilityService`.
  - In `PlayReviewAttempt`: `NOT_PERMITTED` and `SWITCHED_OFF_UNEXPECTEDLY` hold immediately (permission is synchronously off); `PERMITTED_NOT_RUNNING` waits inside `waitForQuiet` so a binding service reaches `LIVE` and asks, while a crashed service never passes `activeBlocker() == null` and holds with `AUTO_PASTE_UNAVAILABLE`.
  - In `RatingNoticeCheck.run`: `NOT_PERMITTED` and `SWITCHED_OFF_UNEXPECTEDLY` return `false` immediately (no claim, no wasted retries; a later `COMMITTED`/`PASTED` delivery re-schedules once auto-paste is fixed); `PERMITTED_NOT_RUNNING` returns `true` (`Result.retry()` in 10 minutes, capped at `MAX_ATTEMPTS = 6`) if the user is otherwise eligible, so a cold-start WorkManager wake whose service binds moments later still delivers the notice while a permanently unbound service never posts or claims `noticeUsed`.
- **In-place Accessibility Shortcut flip before `screenReady` or during waits:** As noted in `app/src/main/java/com/envi/wispr/ui/SettingsActivity.kt:119`, the hardware Accessibility Shortcut can toggle auto-paste while `SettingsActivity` remains in the foreground without pausing. A visit starts at `SettingsActivity.onStart` (`app/src/main/java/com/envi/wispr/ui/SettingsActivity.kt:318`), before `screenReady`, `readPrefs`, `delivered`, and `modelUpdateQuestion` finish. Capturing `revokedAtStart` synchronously when `PlayReviewPrompt.start` constructs `PlayReviewAttempt` (before `screenReady.first { it }`) ensures that recovering auto-paste during those waits still holds that visit for `AUTO_PASTE_UNAVAILABLE`.
- **Suspension window during `RatingNoticeCheck.run` (DataStore/Room reads AND `claim` write):** Checking the runtime gate before `policyAndUseEligible` skips History reads when blocked; checking again right before `claim` prevents claiming when a blocker appeared during Room reads; checking a final time immediately after `claim` succeeds (before `post()`) guarantees that turning auto-paste off or hitting a failure while `claimRatingNotice` suspends in DataStore never posts a notification. Under the existing once-only policy, the committed reservation stands without posting, reporting `posted`, or retrying.
- **`ReviewRunLedger.RUN` fail-closed parity:** `Telemetry.bootstrap` creates `Telemetry.journal` synchronously in `ModelBootstrapApplication.onCreate` even in debug builds with empty telemetry keys (`app/src/main/java/com/envi/wispr/telemetry/Telemetry.kt:132`). If `Telemetry.journal` is null, no take endings reach `ReviewRunLedger.RUN`, so `reviewLedgerHold` returns `FAILED_TAKE` rather than guessing clean.

### 5. Prove high-risk premises

| Premise | Evidence |
|---|---|
| `AutoPasteReadiness.evaluate` returns `LIVE` without needing `loadStopMarker` disk read | `app/src/main/java/com/envi/wispr/paste/AutoPasteAvailability.kt:111-112`: `GRANTED -> if (lifecycle.bound) LIVE else PERMITTED_NOT_RUNNING`; `marker` is read only on `REVOKED`. |
| `PlayReviewPrompt.start` constructs `PlayReviewAttempt` synchronously before `screenReady.first { it }` | `app/src/main/java/com/envi/wispr/about/PlayReviewPrompt.kt:465` constructs `PlayReviewAttempt`; `screenReady.first { it }` runs inside `lifecycleScope.launch(start = CoroutineStart.LAZY)` at line `494`. |
| `PostHogSchema.values["reason"]` admits any new `ReviewHeldReason` automatically | `app/src/main/java/com/envi/wispr/telemetry/PostHogSchema.kt:115`: `com.envi.wispr.about.ReviewHeldReason.entries.map { it.wire }`. |
| `Telemetry.journal` is initialized synchronously in debug/emulator runs even without PostHog keys | `app/src/main/java/com/envi/wispr/telemetry/Telemetry.kt:132-139`: `journalWriter = writer` runs unconditionally inside `startMainProcessWork` outside `if (postHogOn)`. |
| `AutoPasteWiringTest` does not forbid `about/` from calling `AutoPasteReadiness.evaluate` | Verified `app/src/test/java/com/envi/wispr/paste/AutoPasteWiringTest.kt`: assertions scope strictly to `ReadinessViewModel.kt`, `DictationSessionService.kt`, `PasteAccessibilityService.kt`, `AppShell.kt`, `SettingsPages.kt`, `SettingsComponents.kt`, and `OnboardingScreen.kt`. |
| `RatingNoticeDeviceTest` previously did not enable `PasteAccessibilityService` | `app/src/androidTest/java/com/envi/wispr/about/RatingNoticeDeviceTest.kt:67-125`: only granted `POST_NOTIFICATIONS`; must stage real binding (`PasteAccessibilityService.isBound.first { it }`) and restore settings in `finally`, matching `app/src/androidTest/java/com/envi/wispr/paste/FocusBlinkInsertionDeviceTest.kt:102-164`. |

## 3. Design

### 3.1 Shared helpers and new `ReviewHeldReason` (`about/PlayReviewPrompt.kt`)

1. Add `AUTO_PASTE_UNAVAILABLE("auto_paste_unavailable")` to `ReviewHeldReason`.
2. Add internal helpers in `about/PlayReviewPrompt.kt`:
   - `readAutoPasteAvailability`: reads `AccessibilityPermission.isGranted(context)` inside `runCatching` (falling back to `AccessibilityPermissionCheck.UNCHECKED` so a read error fails closed to `NOT_PERMITTED`) and calls `AutoPasteReadiness.evaluate(permission, PasteAccessibilityService.lifecycle.current.value)`.
   - `reviewLedgerHold`: `if (Telemetry.journal == null) ReviewHeldReason.FAILED_TAKE else ReviewRunLedger.RUN.hold` — the single owner used by both `SettingsActivity.startReviewVisit` (`app/src/main/java/com/envi/wispr/ui/SettingsActivity.kt:349`) and `RatingNotice.check`.
   - `RatingAutoPasteState` (`READY`, `CONNECTING`, `REVOKED`) + `ratingAutoPasteState`: single exhaustive `when (availability)` over `AutoPasteAvailability` shared by both `PlayReviewAttempt` and `RatingNoticeCheck` (`LIVE -> READY`, `PERMITTED_NOT_RUNNING -> CONNECTING`, `NOT_PERMITTED | SWITCHED_OFF_UNEXPECTEDLY -> REVOKED`).

### 3.2 `PlayReviewAttempt` and `PlayReviewPrompt` (`about/PlayReviewPrompt.kt`, `ui/SettingsActivity.kt`)

1. Add required constructor parameter `private val autoPaste: () -> AutoPasteAvailability` and property `private val revokedAtStart: Boolean = ratingAutoPasteState(autoPaste()) == RatingAutoPasteState.REVOKED` to `PlayReviewAttempt`. Because `PlayReviewPrompt.start` constructs `PlayReviewAttempt` synchronously before `screenReady.first { it }` (`app/src/main/java/com/envi/wispr/about/PlayReviewPrompt.kt:465`), `revokedAtStart` captures whether auto-paste was revoked at visit creation before screen loading, preferences, History, or `modelUpdateQuestion` suspend.
2. Add `private fun activeBlocker(): ReviewHeldReason?` (`activeBlocker`):
   - Evaluates `blocker()`; if `OTHER_SERVICE`, returns `OTHER_SERVICE` (preserves screen-reader precedence).
   - If `revokedAtStart` is `true` or `ratingAutoPasteState(autoPaste()) != RatingAutoPasteState.READY`, returns `ReviewHeldReason.AUTO_PASTE_UNAVAILABLE` even if auto-paste has since become `LIVE`.
   - Otherwise returns `current`.
3. Replace direct `blocker()` calls in `PlayReviewAttempt` (`run()` post-request check, post-reserve check, `CancellationException` catch, and `waitForQuiet()` timeout/quiet check) with `activeBlocker()`.
4. Inside `waitForQuiet()`, right after `if (modelUpdateQuestion())`, check `if (revokedAtStart || ratingAutoPasteState(autoPaste()) == RatingAutoPasteState.REVOKED)`:
   - Set `outcome = blocker().takeIf { it == ReviewHeldReason.OTHER_SERVICE } ?: ReviewHeldReason.AUTO_PASTE_UNAVAILABLE` and `break` immediately.
   - `PERMITTED_NOT_RUNNING` at visit start leaves `revokedAtStart` `false` and does not break early: it loops on the 3-second window so a cold-start bind that transitions to `LIVE` succeeds cleanly, while a crashed service never passes `activeBlocker() == null` and holds with `AUTO_PASTE_UNAVAILABLE` on leave or `MAX_WAIT_MS`.
5. Wire `autoPaste = { readAutoPasteAvailability(activity) }` in `PlayReviewPrompt.start`, and replace the inline journal lambda in `SettingsActivity.startReviewVisit` (`app/src/main/java/com/envi/wispr/ui/SettingsActivity.kt:349`) with `ledger = ::reviewLedgerHold` (touching zero lines in `onCreate`).

### 3.3 `RatingNoticeCheck` and `RatingNotice` (`about/RatingNotice.kt`)

1. Add required constructor parameters `private val autoPaste: () -> AutoPasteAvailability` and `private val ledgerHold: () -> ReviewHeldReason?` (`ledgerHold`) to `RatingNoticeCheck` (no silent defaults).
2. Define private `enum class NoticeGate` (`ALLOW`, `DEFER`, `BLOCK`) and two small exhaustive helpers reused by both `due()` and `run()`:
   - `autoPasteGate`: delegates to `ratingAutoPasteState(availability)` (`READY -> ALLOW`, `CONNECTING -> DEFER`, `REVOKED -> BLOCK`).
   - `ledgerGate`: `null -> ALLOW`, `ReviewHeldReason.BUSY -> DEFER`, `ReviewHeldReason.FAILED_TAKE` and every other non-transient `ReviewHeldReason` -> `BLOCK`.
   - `runtimeGate`: returns `BLOCK` if `autoPasteGate` or `ledgerGate` is `BLOCK`; else `DEFER` if either is `DEFER` or `busy()` is `true`; else `ALLOW`.
3. `due()` (for scheduling): returns `false` immediately unless `autoPasteGate(autoPaste()) == NoticeGate.ALLOW` and `ledgerGate(ledgerHold()) != NoticeGate.BLOCK` (so scheduling requires live auto-paste and no hard ledger block), then runs `policyAndUseEligible` (prefs -> gate -> History).
4. `run()` (for WorkManager execution):
   - If `runtimeGate() == NoticeGate.BLOCK` return `false` immediately (0 History reads, 0 retries, 0 claims/posts).
   - If `!policyAndUseEligible()` return `false` (never retries an ineligible user).
   - Re-evaluate `runtimeGate()` right before `claim`:
     - `BLOCK -> false`
     - `DEFER -> true` (WorkManager retries up to `MAX_ATTEMPTS`)
     - `ALLOW ->` read `val posting = notificationsOn()`; call `if (!claim(clock(), posting)) return false`; then **if `posting`, re-check `runtimeGate()` immediately before posting**: if `runtimeGate() != NoticeGate.ALLOW`, finish silently (`return false`) without calling `post()`, without calling `report(...)`, and without retrying (keeping the committed once-only reservation). Otherwise call `if (posting) post()`, call `report(if (posting) RatingNoticeResult.POSTED else RatingNoticeResult.NOTIFICATIONS_OFF)`, and return `false`.
5. Wire `autoPaste = { readAutoPasteAvailability(context) }` and `ledgerHold = ::reviewLedgerHold` in `RatingNotice.check`.

### 3.4 Rejected alternatives

- **Checking only `AccessibilityPermission.isGranted`:** Rejected because `code-gotchas.md` explicitly warns that the setting string stays populated for a crashed/unbound service (`PERMITTED_NOT_RUNNING`), where Permissions displays the "Auto-paste is not connected" card.
- **Deferring the first revoked check until `waitForQuiet()`:** Rejected because a user opening with auto-paste off can toggle the Accessibility Shortcut on while `screenReady`, preferences, History, or `modelUpdateQuestion` are still running, and would then be prompted on that same recovery visit.
- **Posting unconditionally after `claim()` succeeds:** Rejected because `claimRatingNotice` suspends on DataStore `edit`; a blocker appearing during that write would otherwise post a notification after auto-paste went off or a take failed.
- **Retrying `RatingNoticeWorker` when `autoPaste` is `NOT_PERMITTED` / `SWITCHED_OFF_UNEXPECTEDLY` or `FAILED_TAKE`:** Rejected because WorkManager's 6 retries (60 min) cannot outwait a 24-hour failure hold and violate `no-idle-cost` for revoked permissions; finishing cleanly without claiming `noticeUsed` lets the next healthy `COMMITTED`/`PASTED` delivery re-schedule naturally.

## 3b. Ownership justification

Both gates live in `about/` (`PlayReviewPrompt.kt` and `RatingNotice.kt`) because `about/` already owns rating eligibility, quiet-wait blocking, and the rating notification (`docs/feature-requests/issue-671-2026-12-21-rating-reach.md` §3b). Moving the inline `Telemetry.journal == null` check out of `SettingsActivity.kt:349` into `reviewLedgerHold` in `about/PlayReviewPrompt.kt` gives the failure-hold predicate one owner across both rating routes.

## 4. Contract deltas

| Item | Means now |
|---|---|
| `ReviewHeldReason.AUTO_PASTE_UNAVAILABLE` | Wire string `auto_paste_unavailable` on `review_prompt.held`: established visit did not ask because `AutoPasteAvailability` was not `LIVE` (`NOT_PERMITTED`, `SWITCHED_OFF_UNEXPECTEDLY`, or `PERMITTED_NOT_RUNNING`) or was revoked when the visit started. |
| `PlayReviewAttempt` | Requires `autoPaste: () -> AutoPasteAvailability`; captures `revokedAtStart` at visit creation before `screenReady`; never requests or launches Play unless `LIVE` and not revoked at visit start. |
| `RatingNoticeCheck` | Requires `autoPaste: () -> AutoPasteAvailability` and `ledgerHold: () -> ReviewHeldReason?`; schedules only when `LIVE` and not hard-blocked; at run time blocks without claiming on revoked auto-paste or `FAILED_TAKE`, defers (`true`) on `PERMITTED_NOT_RUNNING`, ledger `BUSY`, or screen/dictation `busy`, and re-checks before `post()` after a successful `claim` (suppressing silently if a blocker arrived during the claim write). |
| `reviewLedgerHold` | Single owner of the `Telemetry.journal == null` fail-closed guard + `ReviewRunLedger.RUN.hold`, replacing the inline lambda in `SettingsActivity.startReviewVisit` and shared with `RatingNotice.check`. |

Room schema, DataStore keys, and Play Data Safety declarations are unchanged.

## 5. End-to-end state and lifecycle audit

| Class | Named case (population) | Answer |
|---|---|---|
| Interrupted | User leaves `SettingsActivity` (`ON_PAUSE`) while `PERMITTED_NOT_RUNNING` | `job.cancel()` -> `CancellationException` -> `hold(activeBlocker() ?: LEFT_EARLY)` emits `AUTO_PASTE_UNAVAILABLE` once; `inFlight` cleared. |
| Interrupted | Process killed after `RatingNoticeWorker` enqueued; WorkManager cold-starts process while `PasteAccessibilityService` has not yet bound (`PERMITTED_NOT_RUNNING`) | `run()` sees `DEFER` (if eligible) -> returns `true` (`Result.retry()`, 10 min backoff, max 6 attempts). Once bound -> `LIVE` -> posts cleanly. |
| Deleted | History cleared while `RatingNoticeWorker` is pending and `autoPaste == PERMITTED_NOT_RUNNING` | `policyAndUseEligible()` returns `false` -> `run()` returns `false` (no retry). |
| Mutated | User opens `SettingsActivity` with `NOT_PERMITTED`/`SWITCHED_OFF_UNEXPECTEDLY` and toggles Accessibility Shortcut on before `screenReady` resolves or during waits (`app/src/main/java/com/envi/wispr/ui/SettingsActivity.kt:119`) | `revokedAtStart` captured `true` inside `PlayReviewPrompt.start` before `screenReady.first { it }`; after eligibility / `MODEL_QUESTION` / `OTHER_SERVICE`, `waitForQuiet()` breaks immediately with `AUTO_PASTE_UNAVAILABLE`, zero Play requests, zero cooldown writes. |
| Mutated | User opens `SettingsActivity` with `LIVE`, then revokes auto-paste via shortcut during `waitForQuiet` or while `gateway.request()` / `reserve()` suspends | During `waitForQuiet`: next loop breaks with `AUTO_PASTE_UNAVAILABLE`. During `gateway.request()`: post-request `activeBlocker()` check sends `NOT_RESUMED` with zero cooldown spent. During `reserve()`: post-reserve `activeBlocker()` check sends `NOT_RESUMED` without launching Play. |
| Mutated | Take #20 schedules `RatingNoticeWorker`; take #21 fails 10 minutes later in the same process | `ReviewRunLedger.RUN.hold` becomes `FAILED_TAKE`; when `RatingNoticeWorker` runs at t=30 min, `runtimeGate()` returns `BLOCK` -> `run()` returns `false` without claiming `noticeUsed` or starting cooldown. |
| Concurrent | Auto-paste revoked or take fails while `RatingNoticeCheck.run` suspends in DataStore/Room reads | Pre-claim `runtimeGate()` returns `BLOCK` -> `run()` returns `false` without claiming or posting. |
| Concurrent | Auto-paste revoked, take fails, or user becomes busy while `claimRatingNotice` suspends in DataStore | Post-claim `runtimeGate() != NoticeGate.ALLOW` check suppresses `post()` and `report(POSTED)` and returns `false` (no retry); committed once-only reservation stands. |
| Absent | `AccessibilityPermission.isGranted` throws | `readAutoPasteAvailability` catches and uses `AccessibilityPermissionCheck.UNCHECKED` -> `AutoPasteAvailability.NOT_PERMITTED` (fails closed). |
| Absent | `Telemetry.journal == null` | `reviewLedgerHold` returns `ReviewHeldReason.FAILED_TAKE` (fails closed on both `PlayReviewPrompt` and `RatingNotice`). |
| Stale | `PasteAccessibilityService` crashed while Android setting still lists it (`PERMITTED_NOT_RUNNING` indefinitely) | `PlayReviewAttempt` never passes `activeBlocker() == null` and holds `AUTO_PASTE_UNAVAILABLE`. `RatingNoticeWorker` retries up to `MAX_ATTEMPTS = 6` without claiming or posting, then finishes cleanly. |

## 6. Downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| `ReviewHeldReason.AUTO_PASTE_UNAVAILABLE` | `PostHogSchema.values["reason"]` (`app/src/main/java/com/envi/wispr/telemetry/PostHogSchema.kt:115`) | Dynamically reads `ReviewHeldReason.entries.map { it.wire }` | Admits `"auto_paste_unavailable"` automatically | No | `PostHogSchemaTest` literal assertion |
| `ReviewHeldReason.AUTO_PASTE_UNAVAILABLE` | `AnalyticsEvent.ReviewPromptHeld` (`app/src/main/java/com/envi/wispr/telemetry/AnalyticsEvent.kt:302`) | Emits `reason.wire` | Emits `"auto_paste_unavailable"` | No | `PostHogSchemaTest` |
| `reviewLedgerHold` | `SettingsActivity.startReviewVisit` (`app/src/main/java/com/envi/wispr/ui/SettingsActivity.kt:349`) | Inline `Telemetry.journal == null` lambda | Calls `::reviewLedgerHold` | Yes (1 line + imports) | `PlayReviewPromptTest` |
| `PlayReviewAttempt` required `autoPaste` + `revokedAtStart` | `PlayReviewPrompt.start`, `PlayReviewPromptTest` | No auto-paste check | Captures initial revoked state before `screenReady` and checks `readAutoPasteAvailability(activity)` live | Yes | `PlayReviewPromptTest` |
| `RatingNoticeCheck` required `autoPaste` and `ledgerHold` | `RatingNotice.check`, `RatingNoticeTest`, `RatingNoticeDeviceTest` | No auto-paste or ledger check | Passes `readAutoPasteAvailability(context)` and `::reviewLedgerHold`; re-checks post-claim before posting | Yes | `RatingNoticeTest`, `RatingNoticeDeviceTest` |
| Local `.claude/knowledge/telemetry.md` `review_prompt.held` list | Telemetry readers | Lists 7 reasons | Lists 8 reasons including `auto_paste_unavailable` | Local doc update (gitignored) | Manual check |

## 7. Failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| `AccessibilityPermission.isGranted` throws | Android `ContentResolver` | `PlayReviewPrompt`, `RatingNotice` | Nothing (no rating card or notice) | None (`noticeUsed` and cooldown untouched) | Next visit / next delivery |
| `Telemetry.journal == null` | Room/bootstrap failure | `PlayReviewPrompt`, `RatingNotice` | Nothing | None | Next process start |
| Auto-paste off / switched off at visit start, during wait, or at worker time | Android Settings / kill | `PlayReviewPrompt`, `RatingNotice` | Calm recovery screen only; zero rating dialog or notice | None (`noticeUsed` and cooldown untouched) | Next visit / next healthy delivery |
| Blocker appears while `claimRatingNotice` suspends | Concurrent toggle / take / screen open | `RatingNoticeWorker` | Nothing (notice suppressed silently; no `posted` event) | Committed once-only reservation stands | Never, by once-only policy |
| Auto-paste `PERMITTED_NOT_RUNNING` at worker time | Cold-start bind race or crashed service | `RatingNoticeWorker` | Nothing while unbound | None | WorkManager linear backoff (10 min × 6 max) |
| Recent failed take (`ReviewRunLedger.RUN.hold == FAILED_TAKE`) | `TakeJournalWriter` / `TakeDeliveryObserver` | `RatingNoticeWorker` | Nothing | None | After 24 h or process restart on next healthy delivery |

## 8. Caller-visible signals audit

- `review_prompt.held { reason: "auto_paste_unavailable" }`: emitted at most once per established visit when auto-paste was revoked at visit creation or not `LIVE` when checked (and neither `MODEL_QUESTION` nor `OTHER_SERVICE` applied first). Never emitted for new users or during cooldown.
- `review_prompt.requested { result: "not_resumed" }`: emitted when a blocker (including auto-paste drop) appears after `gateway.request()` started; indicates an aborted attempt with zero `launchReviewFlow` call, not a regression.
- `RatingNoticeCheck.run()` return value (`Boolean`): `true` strictly means "user is eligible and blocked only by a transient condition (`PERMITTED_NOT_RUNNING`, ledger `BUSY`, or active dictation/screen) — retry via WorkManager"; `false` means "done for now (either posted/recorded `notifications_off`, suppressed post-claim, ineligible, auto-paste revoked, or non-transient ledger hold)".
- `rating_notice_used` and `review_prompt_last_asked_ms`: never written when blocked or deferred before `claim`; if a blocker appears strictly during the suspending DataStore `claim` write while `posting == true`, the committed reservation is kept without posting, reporting `posted`, or retrying (matching the once-only crash-between-claim-and-post contract in `#671` §5).

## 9. Fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Permission read throws | `AccessibilityPermissionCheck.UNCHECKED` | `AutoPasteReadiness.evaluate` | Evaluates to `NOT_PERMITTED` (`initial`), matching `ReadinessViewModel` fail-closed contract | `AutoPasteAvailability.LIVE` only | Hold / do not ask | `PlayReviewPrompt`, `RatingNotice` |
| `Telemetry.journal == null` | `ReviewHeldReason.FAILED_TAKE` | `reviewLedgerHold` | Without a journal writer, failed takes never reach `ReviewRunLedger.RUN` | `Telemetry.journal != null && ReviewRunLedger.RUN.hold == null` | Hold / do not ask | `PlayReviewPrompt`, `RatingNotice` |

## 10. File-by-file changes

- `app/src/main/java/com/envi/wispr/about/PlayReviewPrompt.kt`: add `ReviewHeldReason.AUTO_PASTE_UNAVAILABLE`, `readAutoPasteAvailability`, `reviewLedgerHold`, `RatingAutoPasteState`, `ratingAutoPasteState`; gate `PlayReviewAttempt` on `autoPaste` + `revokedAtStart` and wire `autoPaste` in `PlayReviewPrompt.start`.
- `app/src/main/java/com/envi/wispr/ui/SettingsActivity.kt`: replace inline `Telemetry.journal == null` lambda in `startReviewVisit` (`line 349`) with `ledger = ::reviewLedgerHold` (and drop now-unused `ReviewHeldReason`/`ReviewRunLedger` imports).
- `app/src/main/java/com/envi/wispr/about/RatingNotice.kt`: add `autoPaste` and `ledgerHold` gates (`NoticeGate`, `autoPasteGate`, `ledgerGate`, `runtimeGate`) to `RatingNoticeCheck.due` and `RatingNoticeCheck.run` (including post-claim guard before `post()`), and wire `readAutoPasteAvailability` and `::reviewLedgerHold` in `RatingNotice.check`.
- `app/src/test/java/com/envi/wispr/about/PlayReviewPromptTest.kt`: update `Rig` to pass `autoPaste` and add Product Outcome tests for all 4 `AutoPasteAvailability` states, visit started revoked then turned `LIVE` before `screenReady` releases, cold-start `PERMITTED_NOT_RUNNING -> LIVE`, stuck `PERMITTED_NOT_RUNNING`, mid-request revocation, and `OTHER_SERVICE` / `MODEL_QUESTION` precedence.
- `app/src/test/java/com/envi/wispr/about/RatingNoticeTest.kt`: update `Rig` to pass `autoPaste` and `ledgerHold` and add Product Outcome tests for all 4 `AutoPasteAvailability` states, `ReviewRunLedger` `FAILED_TAKE` / `BUSY`, mid-`delivered` read race, suspended-`claim` race (auto-paste revoked during `claim` -> 0 posts, 0 `posted` reports, 0 retries), ineligible-user non-retry, and non-consumption of `noticeUsed` / cooldown when blocked pre-claim.
- `app/src/test/java/com/envi/wispr/telemetry/PostHogSchemaTest.kt`: add literal check that `"auto_paste_unavailable"` passes `PayloadSanitizer` under `review_prompt.held`.
- `app/src/androidTest/java/com/envi/wispr/about/RatingNoticeDeviceTest.kt`: stage `PasteAccessibilityService` via `PasteAccessibilityService.isBound` (saving and restoring secure settings in `finally`), verify auto-paste OFF prevents posting/claiming, and verify LIVE auto-paste schedules and posts once silently.
- Local `/Users/m4pro_sv/Developer/EnviousLabs/EnviousWispr-Android/.claude/knowledge/telemetry.md` (gitignored): append `auto_paste_unavailable` to `review_prompt.held` reasons.

Estimate: ~80 production lines across 3 production files (`PlayReviewPrompt.kt`, `RatingNotice.kt`, 1-line delegation in `SettingsActivity.kt`), 0 changes to `PostHogSchema.kt`.

## 11. Testing

1. **Class of every new test:** Product Outcome tests for `PlayReviewPromptTest`, `RatingNoticeTest`, and `RatingNoticeDeviceTest` (*"When this fails, the user gets prompted to rate EnviousWispr while auto-paste is broken or right after a failed dictation, or a healthy user is never asked after cold-start binding"*). Observability Contract / Drift Guard for the literal wire-string check in `PostHogSchemaTest`.
2. **What revert would turn each red:** Listed per row in §11.2.
3. **Deliberately NOT tested:** Whether Google Play renders its UI card after `launchReviewFlow` (Google Play never reports this); end-to-end WorkManager 30-minute wall-clock sleep (tested by driving `RatingNotice.scheduleIfDue` + `RatingNotice.run` directly in `RatingNoticeDeviceTest`, matching existing `#671` tests).

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `PlayReviewPromptTest`: visit constructed with `NOT_PERMITTED` or `SWITCHED_OFF_UNEXPECTEDLY`, with `screenReady` / run held while auto-paste is turned `LIVE`, then released: 0 Play requests, 0 cooldown writes, held with `AUTO_PASTE_UNAVAILABLE` | Product outcome | Capturing revoked state at visit creation prevents shortcut-recovery ambush during startup waits | Check `autoPaste` only inside `waitForQuiet()` instead of capturing `revokedAtStart` in `PlayReviewPrompt.start` / `PlayReviewAttempt` init |
| `PlayReviewPromptTest`: `PERMITTED_NOT_RUNNING -> LIVE` during quiet wait still asks (positive control); stuck `PERMITTED_NOT_RUNNING` holds with `AUTO_PASTE_UNAVAILABLE` on leave and on 2-minute timeout | Product outcome | Cold-start bind succeeds; crashed service never shows Play card | Reject `PERMITTED_NOT_RUNNING` at start, or treat `PERMITTED_NOT_RUNNING` as allowed |
| `PlayReviewPromptTest`: auto-paste revoked during `gateway.request()` sends `NOT_RESUMED` with 0 cooldown and 0 launches; `OTHER_SERVICE` and `MODEL_QUESTION` keep precedence over `AUTO_PASTE_UNAVAILABLE` | Product outcome | Mid-request revocation cancels safely; existing precedence preserved | Skip `activeBlocker()` re-check after `gateway.request()` or reorder precedence |
| `RatingNoticeTest`: `NOT_PERMITTED` / `SWITCHED_OFF_UNEXPECTEDLY` return `false` on `due()` and `run()` with 0 History reads, 0 claims, 0 posts, 0 retries; healthy `LIVE` + clean ledger posts once (positive control) | Product outcome | Notification never fires when auto-paste is off, preserves eligibility, and still reaches healthy users | Remove `autoPasteGate` from `RatingNoticeCheck` |
| `RatingNoticeTest`: `PERMITTED_NOT_RUNNING` blocks `due()`, returns `true` (retry) on `run()` for eligible user without claiming, returns `false` for ineligible user | Product outcome | Cold-start WorkManager wake retries cleanly; crashed service never posts | Return `false` or post on `PERMITTED_NOT_RUNNING`, or retry ineligible users |
| `RatingNoticeTest`: `ReviewRunLedger` `FAILED_TAKE` blocks `due()` and `run()` without claiming/retrying; `BUSY` defers `run()` for eligible user; blocker arriving mid-`delivered` read blocks before `claim` | Product outcome | Notification never fires after a failed take or during pending delivery | Remove `ledgerGate` or drop pre-claim `runtimeGate()` |
| `RatingNoticeTest`: suspend inside `claim`, flip `autoPaste` to `NOT_PERMITTED` (and test `FAILED_TAKE` / `busy`), complete `claim` returning `true`: assert 0 posts, 0 `posted` reports, returns `false` | Product outcome | Closing the DataStore claim-write window prevents posting after a concurrent state change | Remove post-claim `runtimeGate()` guard before `post()` |
| `PostHogSchemaTest`: literal `"auto_paste_unavailable"` passes `PayloadSanitizer` for `ReviewPromptHeld` | Observability contract | New hold reason is not dropped on the wire | Remove `AUTO_PASTE_UNAVAILABLE` or alter its wire string |
| `RatingNoticeDeviceTest` (emulator): auto-paste OFF refuses post/claim; auto-paste LIVE schedules on 20th delivery, defers while recording, posts once silently when idle | Product outcome | Real `AutoPasteReadiness` + `PasteAccessibilityService.isBound` + `Telemetry.journal` wiring works on Android 17 | Remove `readAutoPasteAvailability` from `RatingNotice.check` |

## 12. Blast radius & rollback

- **Touched:** `app/src/main/java/com/envi/wispr/about/{PlayReviewPrompt.kt,RatingNotice.kt}`, `app/src/main/java/com/envi/wispr/ui/SettingsActivity.kt` (`startReviewVisit` ledger delegation only), `app/src/test/java/com/envi/wispr/{about/{PlayReviewPromptTest.kt,RatingNoticeTest.kt},telemetry/PostHogSchemaTest.kt}`, `app/src/androidTest/java/com/envi/wispr/about/RatingNoticeDeviceTest.kt`, and this plan.
- **Not touched:** `paste/`, `insertion/`, `audio/`, `asr/`, `polish/`, `cleanup/`, `vocabulary/`, `history/`, `ui/SettingsActivity.kt:onCreate`, `ui/SettingsPages.kt`, `telemetry/PostHogSchema.kt`, Room schema, DataStore keys.
- **Rollback:** `git revert <commit>` cleanly restores prior gating; no persistent schema or preference migrations exist.

## 13. Ship criteria specific to THIS change

**Target:** Pass if controlled unit and emulator tests assert `0` Play requests for visits blocked before the request, `0` Play launches when a blocker appears after the request (`NOT_RESUMED` is an aborted attempt, not a regression), `0` notification posts while blocked (including mid-claim blockers), and healthy positive controls succeed on both routes, with `failures=0`, `errors=0`, `skipped=0` across the full JVM suite | Verify: `scripts/measure-tests.sh` and emulator `RatingNoticeDeviceTest` (`adb shell am instrument -w -e class com.envi.wispr.about.RatingNoticeDeviceTest com.envi.wispr.test/androidx.test.runner.AndroidJUnitRunner`)

- [ ] Opening EnviousWispr while auto-paste is off, switched off, or not connected never triggers Google Play's rating flow (even if auto-paste is toggled back on before `screenReady` finishes) and emits `review_prompt.held { reason: "auto_paste_unavailable" }` for established visits, while healthy `LIVE` and cold-start `PERMITTED_NOT_RUNNING -> LIVE` visits still request Play cleanly.
- [ ] `RatingNotice` never posts when auto-paste is off, switched off, not connected, or within 24 hours of a failed take in the same process (including if blocked while `claim` suspends), and still posts once silently when auto-paste is live and idle.
- [ ] In production telemetry, `review_prompt.requested` / `review_notice.result` track reach (`not_resumed` is an aborted attempt); `app.launched` samples process start and does not establish readiness at the rating decision.

## 13b. Known limits

- If a blocker appears strictly during the DataStore `claim` write in `RatingNoticeCheck.run` while `posting == true`, the notification is suppressed without reporting `posted` or retrying, and the committed once-only `rating_notice_used` / `review_prompt_last_asked_ms` reservation stands (matching `#671` §5's crash-between-claim-and-post once-only contract).
- Production PostHog rating events (`review_prompt.requested`, `review_prompt.held`, `review_notice.result`) do not carry decision-time readiness snapshots; `app.launched` reflects process start only.

## 14. Open questions

None.

## 15. Related

- `#671` (rating reach), `docs/feature-requests/issue-671-2026-12-21-rating-reach.md`
- `#611` / PR `#613` (original Play in-app review)
- `#622` (auto-paste switch-off telemetry and recovery)
- `#16` / `#131` (`AutoPasteReadiness` liveness vs. setting string)
