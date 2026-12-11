# Issue #622 — Learn why auto-paste keeps switching off, and help users who lose it — 2026-12-10

GitHub issue: `#622`. Tier: MEDIUM (telemetry and copy on a permission state; new runtime reads). Status: GATE 2 APPROVED 2026-12-10 (founder chose Granola's battery approach, then "yes build"; Codex grounded PROCEED-AS-PLANNED, round 7). The ready-row sentence (§3.3) was added in code review r5, after Gate 2.

## Preface — Lane + Hardware UAT declaration

**Lane:** Code

**PAR rows closed:** none. `PAR-003` (accessibility setup with live status) is touched, not closed: the
switched-off card gains a two-sentence addition, and both calm auto-paste cards gain a battery sentence and
an "App info" button when battery use is not Unrestricted (§3.4, founder 2026-12-10).

**Hardware UAT:** Y. On the S26, force-stop EnviousWispr from App info, then open it. The Permissions page shows
the "Auto-paste was switched off" card with the new two-sentence addition saying that Android may show a notice about full device
access after turning it back on, plus the battery sentence and the "App info" button, which opens
EnviousWispr's App info page (battery is Optimized by default).
Turning auto-paste back on returns the page to Ready. The `app.launched` row for that run reads
`auto_paste_state = switched_off` and `previous_exit_reason = user_requested`.

## Preface — User Rubric

1. **Who.** Diana Foster (senior PM, healthtech) on a Galaxy Z Fold: dictates replies in Slack and Gmail between
   meetings. This morning a red Android notice said EnviousWispr "can view your screen and perform actions on
   your device", for the fifth time this month, and she is deciding whether to uninstall it.
2. **Why.** "Why does this keep warning me? Is something wrong with this app?"
3. **How invoked.** Reactive: the notice appears hours after she turned auto-paste back on; she opens the app.
4. **Apps.** Android's own notification shade and Safety Center; our Permissions page; then Slack and Gmail.
5. **Natural input.** "why does it keep asking for accessibility", "is this app spying on me", "it turned
   itself off again", "do I have to turn this on every day", "why doesn't Wispr Flow do this".
6. **Success.** The card explains that Android may show its standard notice after re-enabling. This release
   does not prevent switch-offs or notice repeats. It samples auto-paste state at launch so the next release
   can target the cause; it does not count Android notices.
7. **Wrong-not-broken.** We tell her the notice is expected but auto-paste keeps going off, so she keeps
   seeing it and stops trusting us; or we blame Samsung or her when we cannot know the cause.
8. **Power-user hack.** Sets battery to Unrestricted, removes the app from sleeping lists, or stops using the
   floating accessibility button.
9. **Control.** None new: this is a status and a recovery path. Turning auto-paste off herself stays silent.

### Cross-persona check
Every persona wants the same thing: fewer scary notices and auto-paste that stays on. Dr. Elena Vasquez
(privacy-first) also wants to know what the notice means and that nothing leaves the phone; the sentence must
not argue the notice away. Frank Chen (72, arthritis) cannot dig through battery menus; any extra step must be
one button. No persona benefits from telemetry directly; Elena is served by the Privacy page naming the new
facts honestly (§3.3).

---

## 0. TL;DR

Android posts its "Review app with full device access" notice once per enabled accessibility service that is
not a disability tool, and re-arms it only when the service is turned off and on again (AOSP source, below).
14 of 89 real installs that ever turned auto-paste on later found it off, 5 of them repeatedly; each re-enable
brings the notice back. We know two causes that produce this state (a force-stop, #131; the accessibility
shortcut, #475) but our data cannot say which one users hit. This plan (1) adds nine device facts to the
existing `app.launched` row so the next release gives clues to why auto-paste goes off, (2) adds a two-sentence addition to the
existing switched-off card telling the user the Android notice is expected after turning it back on, and
(3) follows Granola's published approach: the calm cards tell the user to set battery use to Unrestricted and
open App info, with no special permission. Tier MEDIUM. Evidence: unit rows over the
facts' pure mappings and the copy, an emulator force-stop that produced `switched_off` + `user_requested` in PostHog (2026-12-10, Android 16), the S26 UAT, then a
PostHog read two weeks after release.

## 1. Problem

- Customer email 2026-12-11 (Galaxy Z Fold7, One UI 9): the Android notice keeps recurring; they asked whether
  we watch the screen when not dictating and how to stop it. Their screenshot shows the notice from
  `Security & privacy`.
- The notice is `com.google.android.permissioncontroller` (external)'s: on the emulator, `dumpsys notification` showed the
  same title and text from that package (2026-12-10).
- AOSP `PermissionController/src/com/android/permissioncontroller/privacysources/AccessibilitySourceService.kt` (external)
  (main, read 2026-12-10; local copy checked at line 495): it filters out tools
  (`enabledServices.filterNotNull().filter { !it.isAccessibilityTool }`), notifies each remaining service once,
  stores it in `already_notified_a11y_services` (external), and removes it from that set only when the service is turned
  off, "Remove access" runs, or the package is fully removed or data-cleared. App updates do not reset it.
  Default job interval one day.
- A second, Android-side cause of repeats (source-verified, not reproduced): in the same file
  `markServiceAsNotified` (external) (line 525) adds to the set returned by `getNotifiedServices` (external) (line 549,
  `getStringSet` without a copy) and puts the same object back. `SharedPreferences` documents that the returned
  set must not be modified; the editor sees an equal value and skips the disk write, so on a phone with two or
  more enabled non-tool services, a service notified after the first is not persisted and is notified again
  after the PermissionController process restarts, even with no switch-off. No app-side fix exists; this plan
  only avoids promising users the notice will not return. (Found by the parallel Antigravity analysis.)
- Wispr Flow 2.8.6 (manifest pulled from the S26, 2026-12-10) declares `isAccessibilityTool` true and requests
  `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` (external), `RECEIVE_BOOT_COMPLETED` (external) and
  `MY_PACKAGE_REPLACED` (external).
- PostHog `app.launched`, production, all history to 2026-12-10, test installs excluded
  (`telemetry.md` RULE: customer-counts-exclude-test-installs): 89 installs ever had
  `accessibility_granted = true`; 14 later launched with it `false`, 5 of those two or more times (7, 5, 4, 2, 2);
  Samsung 10 of 53, other makes 4 of 36; 29 losses, 4 with a build change between the two launches. The
  customer's install has no Sentry issues in 90 days.
- `app.launched` records only `accessibility_granted` at launch, so the data cannot separate a force-stop, the
  shortcut, Samsung deep sleep (which keeps the setting, `device-testing.md` FACT:
  samsung-deep-sleep-crashes-auto-paste) and the user turning it off.

## 2. Goals & non-goals

### 2.1 Goals
1. After release, PostHog carries, per launch: auto-paste's state, whether the service is bound, how the
   service last stopped, how the app last exited and how long ago, whether our accessibility shortcut was
   assigned, whether battery optimisation was off for us, whether background use is restricted, and the
   standby bucket. These are clues, not causes (§3.1 limits).
2. A user whose auto-paste was switched off unexpectedly reads, on the existing card, that Android may show a
   notice about full device access after they turn it back on, and that this is Android's standard check.
3. The Privacy page's telemetry sentence names the new facts.
4. A user whose auto-paste was switched off or is not connected, and whose battery use is not Unrestricted,
   is told to set it to Unrestricted and gets one button to App info (§3.4).

### 2.2 Non-goals
- Declaring `isAccessibilityTool="true"`: Google Play reserves it for apps whose primary purpose is helping
  people with disabilities; `content-brand.md` RULE: the-accessibility-disclosure-is-policy-not-copy forbids it.
- Requesting `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` (external): Google Play prohibits direct exemption requests outside
  listed use cases (developer.android.com doze-standby page), and dictation is not one.
- Re-enabling the service from the app (needs a privileged permission; #131 non-goal, unchanged).
- Suppressing or rewording Android's notice (not ours).
- A new PostHog event, or any change to readiness, insertion or the stop marker's writes.

## 2.5 Grounding brief

### 1. Producer → owner → consumer
- `app.launched` is built once per main-process run in `telemetry/Telemetry.kt` `startMainProcessWork`
  (`launchScope.launch { capture(AppLaunchFacts.read(app, freshInstall)) }`, off the main thread), from
  `telemetry/AppLaunchFacts.kt` `read`, into `AnalyticsEvent.AppLaunched.properties()`, through
  `telemetry/PayloadSanitizer.kt` (key allowlist, line 51) and `telemetry/PostHogSchema.kt` (value rules).
- Auto-paste state has one owner: `paste/AutoPasteAvailability.kt` `AutoPasteReadiness.evaluate(permission,
  lifecycle)`. Its inputs: `AccessibilityPermission.isGranted` and
  `PasteAccessibilityService.lifecycle` (a `PasteLifecycleSnapshot` whose marker is `Loading` until
  `loadStopMarker` reads SharedPreferences `paste_service_lifecycle` on an IO scope).
- The accessibility service runs in the default (main) process: the manifest gives it no `android:process`
  (`AndroidManifest.xml` lines 175-185), so its death is the main process's death and the next main-process
  start is the first `app.launched` after a force-stop.
- Shortcut fact: `paste/AccessibilityShortcut.kt` `assignedToUs` (readable from the app on Android 16,
  measured 2026-10-24).
- The switched-off card: `ui/SettingsPages.kt` `autoPasteNotice(autoPaste, shortcutOn)` and
  `AutoPasteNoticeCard`.

### 2. Existing authority
Readiness is owned by `AutoPasteReadiness`; this plan reads it, never re-derives it. No exit-reason, battery
or standby read exists in `app/src/main` (search for `ApplicationExitInfo|getHistoricalProcessExitReasons|
isIgnoringBatteryOptimizations|IGNORE_BATTERY|getAppStandbyBucket|lastUpdateTime` found only Sentry's ANR
fingerprint comment in `telemetry/SentrySchema.kt`): new reads proposed, inside `AppLaunchFacts`.

### 3. Prior attempts and direction
- #131 / plan `issue-131-2026-10-01-auto-paste-switched-off.md`: added `SWITCHED_OFF_UNEXPECTEDLY` and the card;
  deferred telemetry to "stage 2" (§2.2); rejected `ApplicationExitInfo` (external) as the READINESS authority because
  `REASON_USER_REQUESTED` (external) is not exclusive to a force-stop. This plan keeps that ruling: the exit reason is a
  telemetry fact only and never feeds readiness or copy.
- #131 §3.4: the founder declined (2026-10-01) adding Samsung's "Never auto sleeping apps" suggestion to the
  not-connected card. New evidence (14 of 89 installs, repeat Android notices) and the competitor survey led
  the founder on 2026-12-10 to choose Granola's approach (§3.4), which supersedes that decline.
- #475: the shortcut toggles the service; the card already names it when assigned.

### 4. Boundaries a naive design would miss
- Marker timing: at `app.launched` the marker may still be `Loading`; `evaluate` then cannot return
  `SWITCHED_OFF_UNEXPECTEDLY`. `read` starts `loadStopMarker` and waits, off the main thread, at most two
  seconds for a non-`Loading` marker. On timeout it uses the current snapshot; only revoked permission with an
  unread marker reports `unknown`. Other launch reads are outside this bound.
- Binding at cold start: a granted install is often not yet bound at launch. Report granted as `on` regardless
  of binding, so the cold-start connect window never reads as a fault.
- Exit records are per process name: `:asr`, `:polish`, `:audio` and others die independently. Only the main
  process's newest retained record (process name equal to the package name) is used, and it is a clue, not a
  link to the service's stop.
- `REASON_USER_REQUESTED` also meant updates before Android 14 (`UPSIDE_DOWN_CAKE`); our floor is Android 13, so
  the row carries `os_version` already and the analysis splits on it.
- A Gradle `connected` task uninstalls the app (validation-discipline FACT: silent-empty-traps); emulator checks
  use `am force-stop` and read values from a PostHog test row (the debug log lists keys only).

### 5. Premises to prove (chunk 1, emulator)
1. `getHistoricalProcessExitReasons(packageName, 0, 0)` returns our main process's force-stop as reason 10 on
   API 33+ without a permission (reference: only another UID needs `DUMP`); the newest exact main-process match
   is used. Its reason and age are clues, not proof that this exit cleared auto-paste or that Samsung caused it.
2. After `am force-stop`, the next launch's marker loads `UNCLEAN` within the bound and `evaluate` returns
   `SWITCHED_OFF_UNEXPECTEDLY`.
3. `UsageStatsManager.getAppStandbyBucket()` (external) and `PowerManager.isIgnoringBatteryOptimizations(packageName)`
   answer for our own package without a permission (reference lists none).
If 1 or 2 fails, the design returns to review.

## 3. Design

### 3.1 Nine facts on `app.launched` (chunk 1)
`AppLaunchFacts.read` adds, each in its own `runCatching` so one failure never drops the row:

| Key (proposed) | Values | Source |
|---|---|---|
| `auto_paste_state` (proposed) | `on`, `switched_off` (proposed), `off`, `unknown` | one `PasteAccessibilityService.lifecycle` snapshot and one permission read: granted → `on`, bound (`LIVE`) or not (`PERMITTED_NOT_RUNNING`); revoked with marker `Loading` or `Unavailable` → `unknown`; otherwise `AutoPasteReadiness.evaluate`, where only unbound plus `UNCLEAN` → `switched_off` and the rest → `off`. A permission read that throws omits the key (never `off`) |
| `service_bound` (proposed) | boolean | the same snapshot's binding |
| `last_service_stop` (proposed) | `never`, `clean`, `unclean` | the same snapshot's `LastServiceStop`, omitted while bound (a live service arms `UNCLEAN`) and while the marker is not `Available`; reported as the marker, not a cause |
| `previous_exit_reason` (proposed) | the 17 public reason constants of the pinned API 36 SDK as lowercase tokens (`user_requested` (proposed), `package_updated` (proposed), `low_memory`, `freezer` (proposed)...), `other_code` (proposed) for an unrecognised integer, `none` when no main-process record exists | `getHistoricalProcessExitReasons(packageName, 0, 0)` (all retained history; a positive limit applies before our filter), first record whose process name equals the package name (results are newest first) of `ApplicationExitInfo` (external) |
| `previous_exit_age_h` (proposed) | `lt1`, `lt24` (proposed), `lt168` (proposed), `older`, `unknown` | that record's timestamp against now; `unknown` when the clock moved back (code review r4); omitted with `none` |
| `a11y_shortcut_on` (proposed) | boolean | a tri-state read beside `AccessibilityShortcut.assignedToUs` reusing its keys and matcher: a match → `true`; a throw without a match → key omitted; otherwise `false` (a returned null cannot be told from an unset key). The existing boolean stays for the card |
| `battery_unrestricted` (proposed) | boolean | `PowerManager.isIgnoringBatteryOptimizations(packageName)` |
| `background_restricted` (proposed) | boolean | `ActivityManager.isBackgroundRestricted()` (external) |
| `standby_bucket` (proposed) | `active`, `working_set` (proposed), `frequent`, `rare`, `restricted`, `other` | `UsageStatsManager.getAppStandbyBucket()` (external) |

A read that throws leaves its key absent ("not measured", the `AnalyticsEvent` convention), never a default.
The reason mapping is a `when` over the integer into a proposed `ExitReason` enum; an integer it does not
know lands in `other_code` visibly. The permission is read once; the legacy `accessibility_granted` keeps its
`false` fallback on a throw while `auto_paste_state` is omitted. Every value is a closed token or a boolean: no user content crosses the network, so
the privacy test in `CLAUDE.md` passes; the sanitizer allowlists the nine keys and gains five closed string rules; the four booleans are nullable fields.

**The marker wait sits in front of other work.** `AppLaunchFacts.read` is already `suspend`, called as
`capture(AppLaunchFacts.read(app, freshInstall))` in `Telemetry.startMainProcessWork`'s IO coroutine when
PostHog is on; pending-defect conversion and take recovery follow in the same coroutine. `read` starts the
marker load (`PasteAccessibilityService.loadStopMarker`, one-shot, cannot overwrite a newer lifecycle update)
and awaits the first snapshot whose marker is not `Loading` inside `withTimeoutOrNull(2_000)`; on timeout
it takes `lifecycle.current.value` without waiting again, without cancelling the launch coroutine. That single
snapshot feeds all three state fields: granted stays `on`; revoked with `Loading` or `Unavailable` is
`unknown`; revoked with `UNCLEAN` is `switched_off` only when unbound. Separate tests stall the marker: `awaitMarker`
returns at two seconds of virtual time, and `afterMarker` reads the switch exactly once, at two seconds (Observability
Contract tests, code review r7, r14); that `read` and `startMainProcessWork` use them is not tested, nor that the later startup
jobs run, and it covers only the marker, not the other launch reads.

**Limits, stated so the analysis does not overclaim.**
- One sample per main-process run: a shortcut toggle off and on while the process lives is invisible; a toggle
  off then a relaunch reads `off` with `last_service_stop = clean`, not `switched_off`.
- Every fact is a clue, not a cause: `user_requested` also meant updates before Android 14; shortcut
  assignment does not prove it was tapped; battery readings at launch do not prove Samsung sleep-list
  membership.
- `a11y_shortcut_on` also reads Samsung's Side + Volume Up key (`accessibility_direct_access_target_service`,
  Samsung framework sources) on Samsung phones only; the card's shortcut wording gains the same coverage (code review r3).
- `standby_bucket` is read before the marker wait, but on a launcher start Android may already have promoted
  the app for this launch: a launch-time snapshot, never evidence of the bucket before the loss (code review r1).
- The permission is read AFTER the marker wait, with the latest snapshot, so a toggle during the wait cannot
  pair an old switch with a new binding (code review r1).
- `service_bound = false` while granted cannot separate a cold start (not yet connected) from persistent
  disconnection such as Samsung deep sleep, even across repeated launches.

### 3.2 A two-sentence addition to both switched-off card bodies (chunk 2)
`autoPasteNotice` for `SWITCHED_OFF_UNEXPECTEDLY` appends, in both shortcut branches (proposed copy, final
wording at Gate 2):
"After you turn it back on, Android may show a notice that EnviousWispr has full device access. That is
Android's standard check for accessibility apps." (Superseded: the shipped wording and layout are in §3.6.)
It claims no cause, does not argue the notice away, and does not promise the notice will not return (§1, the
Android-side repeat). Only switched-off gets this notice copy; both calm cards also get the conditional
battery help (§3.4), and both keep their existing recovery instructions and visibility rules. Limit: when core setup (microphone or model) is incomplete, the
calm card is hidden behind the red setup card (#131 §3.2), so those users do not see the sentence.

### 3.3 Privacy page and Play
`PrivacyDisclosures.TELEMETRY_SUMMARY` adds "whether auto-paste is on and connected, its recorded stop status, the
app's most recent recorded exit reason and approximate age, whether the accessibility shortcut is assigned,
and the app's battery and background status" to the list of what usage reports contain. The accessibility disclosure route is
unchanged; the card's button keeps using it, so prominent disclosure and consent are preserved. Play Data
Safety: `docs/play-data-safety-answers.md` already declares Diagnostics (collected, required, analytics);
these are diagnostics, so no new data type. Re-read the declaration before release and record the check in
the PR.

Production gate (code review r4): the public privacy policy (Mac repo `website/src/pages/privacy-policy.astro`,
published at enviouswispr.com/privacy-policy, Section 12) does not yet name the app's last exit reason and age or
its background status. Update it to match `TELEMETRY_SUMMARY` before the first Play build that sends these fields,
internal testing included, because internal builds carry the PostHog key (code review r5). Publishing the website
is public content: founder approval required; the PR lists this as an open release gate until it is published.

The ready auto-paste row also explains Android's notice, because that notice can arrive hours after auto-paste is
back on, when no card shows (code review r5). Its wording is in §3.6.

### 3.4 Battery: founder chose Granola's approach (2026-12-10)
Research (2026-12-10, sources in §15): Samsung documents three lists (Sleeping, Deep sleeping, Never sleeping)
and a public deep link to them: action `com.samsung.android.sm.ACTION_OPEN_CHECKABLE_LISTACTIVITY` (external),
package `com.samsung.android.lool`, extra `activity_type` (external) 2 for Never sleeping apps
(developer.samsung.com/mobile/app-management.html). No Samsung source says battery "Unrestricted" removes an app
from the sleep lists, and none says sleep is a force-stop. In AOSP, a force-stop removes the app's
accessibility service from the enabled list (`AccessibilityManagerService` (external) `onPackagesForceStoppedLocked` (external)), which
matches our 2026-09-06 measurement. Samsung documents "Optimize now" as closing background apps without saying how.
Norton's support pages recommend Never sleeping apps for their Android apps (Codex coverage round).

A. A Samsung "Never sleeping apps" button through that deep link: not chosen (no source says it prevents a
force-stop; a vendor-specific screen to maintain).
B. Request the battery exemption directly, as Wispr Flow does (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`). No
declaration form or pre-approval exists for it (Play policy answers 9888170, 16909972 and 16559646, read
2026-12-10): any app can declare it and Play enforces after the fact. Device and Network Abuse
(answer 16559646) lists as a violation "Apps that are not eligible for allowlisting and attempt to bypass
system power management", linking the doze-standby acceptable-use table (chat or VoIP without FCM, safety,
task automation, peripheral companion; no dictation, keyboard or accessibility row). The doze page allows it
when "the core function of the app is adversely affected". Our case for that is arguable, not listed. No
source says the exemption stops Samsung sleep or a force-stop, and AOSP clears the accessibility switch on
any force-stop. Founder asked 2026-12-10 why Wispr Flow can and we cannot; answer: nobody granted it, they
carry the risk.

Competitors (public sources, 2026-12-10; closed-source permission lists not readable): Wispr Flow's docs say
it requests the battery exemption on every phone (an in-app system dialog on Samsung, skippable) and keeps an
ongoing "Voice dictation is ready" notification (docs.wisprflow.ai/articles/8858845757). Granola tells users to
set battery to Unrestricted in App info by hand and to leave the accessibility shortcut off
(docs.granola.ai/help-center/voice-typing/android). Open-source Dictate, FUTO Keyboard, FUTO Voice Input, Flo
and Phone Whisper declare no exemption (GitHub manifests). Aqua Voice, Spokenly, DictaFlow and Typeless publish
no keep-alive guidance; their permissions are UNKNOWN.

**Decision (founder, 2026-12-10): mimic Granola.** B is declined (Play risk) and A is not built. Chunk 2 adds,
to both calm cards (`SWITCHED_OFF_UNEXPECTEDLY` and `PERMITTED_NOT_RUNNING`), shown only while battery use is
not Unrestricted:
- One battery step (final wording in §3.6).
- A second button, "App info": it opens `Settings.ACTION_APPLICATION_DETAILS_SETTINGS` for our package, the
  same intent `SettingsActivity` already sends (no permission). Both actions stack beneath the text,
  Accessibility settings first and App info second (the existing layout comment records title wrapping when a
  button sat beside the text).
- The fact comes from `PowerManager.isIgnoringBatteryOptimizations(packageName)`, read in
  `ReadinessViewModel.refreshPermissions` beside `accessibilityShortcutOn` and published through
  `AppReadiness.withPermissionFacts`; return from App info already runs `onResume` → `refreshReadiness` →
  `refreshPermissions`. Show both the sentence and App info only after a successful `false` read; hide both
  while unread or on failure. The API reports power allowlisting, not the OEM's displayed battery mode.
- Premise (chunk 2, emulator then S26, read-only): choosing Unrestricted in App info makes
  `isIgnoringBatteryOptimizations` (external) return true on Android 13+ and One UI. If the mapping fails,
  return to Gate 2.
- The shortcut half of Granola's advice is already on the switched-off card (#475).
- Not in this change: a battery step in first-run setup (Granola has one). Onboarding is untouched; listed
  under Known limits.
None of this promises auto-paste will stay on: no source says Unrestricted prevents a Samsung force-stop.

### 3.5 Rejected
- A new `auto_paste.switched_off` event: needs its own once-per-loss memory; the existing once-per-run row
  already lands at the first start after the death that cleared the switch.
- Feeding the exit reason into readiness or copy: #131 §3.3 ruling stands.
- A per-launch persisted "last known state" to detect the transition on device: the server-side sequence of
  `app.launched` rows already gives it.
- `ApplicationExitInfo` sub-reasons: not public API.

Consolidation: none. Readiness keeps its one owner (`AutoPasteReadiness`) and the card its one owner
(`autoPasteNotice`); this plan adds read-only facts to the existing once-per-run row and a two-sentence addition to an
existing card, so no second answer to any question is created and none exists to fold in.

### 3.6 Phone-pass amendment (founder, 2026-12-11)
The S26 phone pass on build 365 (old one-paragraph layout) found two things, both fixed in this PR; verification of the
revised layout is pending on the next internal build:
- The cards were one long paragraph. The founder asked for bullets people would read. Each calm card is now a
  title, one line on what happened (the #131 "can happen" wording, no cause claimed), and short steps shown as
  bullets: the recovery steps; on the switched-off card only, Android's notice ("After you turn EnviousWispr back
  on, Android may show a “full device access” notice. That is normal for accessibility apps."); then, on both calm
  cards and only on a read `false`, the battery step ("To help keep auto-paste on, set battery use to Unrestricted
  in App info."). The bullet glyph is hidden from TalkBack. The ready row's suffix is shortened to "A “full device
  access” notice from Android is normal for accessibility apps." The exact copy is owned by `PermissionsPageCopyTest`.
- The App info button's label had poor contrast on the dark card (the default label color on `tertiaryContainer`,
  1.03:1 dark, 4.57:1 light); it now uses `onTertiaryContainer` (6.07:1 dark, 6.08:1 light).

## 3b. Ownership
The facts live in `AppLaunchFacts` because it already owns the once-per-run device and permission facts;
the alternative, a reader inside `PasteAccessibilityService`, would put telemetry in the heart's service.

## 4. Contract deltas
- `AnalyticsEvent.AppLaunched`: nine optional properties; absent means not measured.
- `PayloadSanitizer` allowlist (nine keys) and `PostHogSchema` rules (five closed string rules; four nullable
  booleans). Nulls drop; strings cap at 100 characters; no property-count cap. Schema tests cover populated
  and omitted values.
- `autoPasteNotice`: the Android notice step on the `SWITCHED_OFF_UNEXPECTEDLY` card, both shortcut branches;
  both calm cards (`SWITCHED_OFF_UNEXPECTEDLY`, `PERMITTED_NOT_RUNNING`) get the conditional battery step
  and App info action; existing recovery instructions and visibility rules unchanged.
- `PrivacyDisclosures.TELEMETRY_SUMMARY`: names the new facts.

## 5. State and lifecycle audit
| Population | Answer |
|---|---|
| How `app.launched` can start | main-process start from the app, tile, assist, notification or a service-only cold start (`Telemetry.kt` comment): all run `AppLaunchFacts.read` once, only when PostHog is on |
| Marker states at read time | `Loading` (waited up to the bound, then `unknown` if revoked), `Unavailable` (`unknown` if revoked), `Available` (evaluated); granted is `on` in all three |
| Exit records | none (fresh install, or OS cleared history: `none`), main process (used), other processes (skipped), undocumented reason (`other_code`) |
| Permission at launch | read throws (key omitted), granted (`on`, bound or not), revoked and unbound with marker `UNCLEAN` (`switched_off`), revoked with `NEVER` or `CLEAN` (`off`), revoked with marker `Loading` or `Unavailable` (`unknown`) |
| How the switch goes off | force-stop (measured on the emulator 2026-12-10: `switched_off` + `unclean`), shortcut tap with the process alive (`off` + `clean` + shortcut assigned at the next launch; a warm off-and-on is invisible), user turn-off (`off` + `clean`), deep sleep (keeps the setting: `on`, possibly `service_bound = false`, indistinguishable from a cold start), upgrade (keeps the setting, #131 §2.5.4) |
| Android versions | API 33 (`user_requested` may be an update), API 34+ (`package_updated` separate); analysis splits on `os_version` |

## 6. Consumer matrix
| Delta | Consumer | Now | Required | Change | Verified by |
|---|---|---|---|---|---|
| nine keys | `PayloadSanitizer` / `PostHogSchema` | dropped | kept, closed | yes | `PostHogSchemaTest`: every token the producers return for the listed fixture inputs kept, a stray word rejected, launch rows for two full sets with opposite booleans, an empty set and each fact alone (other combinations not checked; exact allowed sets not pinned; booleans have no type rule) |
| nine keys | PostHog queries | absent | new columns | no | post-release read (§13) |
| bounded wait | `Telemetry.startMainProcessWork` later jobs | run after `app.launched` | the marker wait adds at most two seconds; other launch reads are outside this bound | no | stalled-marker tests over `awaitMarker` / `afterMarker` (their wiring into `read` is not tested) |
| card copy | `AutoPasteNoticeCard` | one paragraph | title, lead line and bullet steps, Android notice step on the switched-off card (§3.6) | yes | copy check: each exact notice (title, lead, steps) from `autoPasteNotice` in `PermissionsPageCopyTest` (the rendered card is checked on the phone, not unit-tested) |
| privacy sentence | Privacy page | lists usage facts | names the new ones | yes | copy check: a substring of `TELEMETRY_SUMMARY` in `PrivacyPageSentencesTest` (the rendered page is not unit-tested) |

## 7. Failure modes
| Failure | Origin | Caller | User sees | Persisted | Retry |
|---|---|---|---|---|---|
| exit-reason read throws | `ActivityManager` | `AppLaunchFacts` | nothing | none; key absent | next launch |
| marker never loads in bound | SharedPreferences | `AppLaunchFacts` | nothing | `unknown` if revoked; `last_service_stop` absent | next launch |
| permission read throws | `Settings.Secure` | `AppLaunchFacts` | nothing | `auto_paste_state` absent | next launch |
| a shortcut key throws and no key matches | `Settings.Secure` | `AppLaunchFacts` | nothing | `a11y_shortcut_on` absent (a match on another key still reports `true`) | next launch |
| battery, background or standby read throws | system service | `AppLaunchFacts` | nothing | key absent | next launch |
| `app.launched` capture fails | PostHog | `Telemetry` | nothing (existing warn log) | none | next launch |

## 8. Caller-visible signals
`auto_paste_state` absent = permission read threw; `unknown` = revoked but marker unread.
`last_service_stop` absent = bound or marker unread. `previous_exit_reason = none`
= no main-process record, which is not the same as "did not die". `a11y_shortcut_on` absent = could not rule
out assignment.

## 9. Fallback source of truth
None needed for the product: nothing here feeds a decision on the phone. Telemetry absence is reported as
absence.

## 10. File-by-file changes
- `telemetry/AppLaunchFacts.kt`: the nine reads; `ExitReason` (proposed) mapping; bounded marker wait.
- `paste/AccessibilityShortcut.kt`: a tri-state read beside `assignedToUs` (the card keeps the boolean).
- `telemetry/AnalyticsEvent.kt`: `AppLaunched` fields and properties.
- `telemetry/PayloadSanitizer.kt`, `telemetry/PostHogSchema.kt`: keys and rules.
- `ui/SettingsPages.kt`: the two-sentence addition in both switched-off card bodies; the battery sentence on
  both calm cards; the "App info" button in `AutoPasteNoticeCard`.
- `ui/ReadinessViewModel.kt`: a battery-unrestricted fact beside `accessibilityShortcutOn`, published through
  `AppReadiness.withPermissionFacts`.
- `ui/SettingsActivity.kt`: extract `openAppInfo` (proposed) from the existing App info intent and pass it separately
  through `PermissionActions`, `AppShell`, `PermissionsPage` and `AutoPasteNoticeCard`; leave
  `onOpenAccessibility` unchanged.
- `privacy/PrivacyDisclosure.kt`: the summary.
- Tests: extend `PostHogSchemaTest` (populated and omitted), a pure mapping test for
  `ExitReason`, the state and stop tokens and the tri-state shortcut read, a stalled-marker test over the
  launch ordering helper, both exact card bodies in `PermissionsPageCopyTest` with the two-sentence addition, copy fixtures for the battery help covering both calm states, both shortcut branches, and false / true /
  unknown (flag set only on false), a telemetry-summary assertion in
  `PrivacyPageSentencesTest`.
- Knowledge: `telemetry.md` FACT: the-rows (`app.launched` keys), `device-testing.md` (what Android's notice
  is and why it repeats, both mechanisms, one FACT).

## 11. Testing
1. **Classes.** The mapping, token, tri-state and wait tests are Observability Contracts over pure helpers: token
   mapping, the main-process pick from a supplied list, the shortcut tri-state over supplied read results, and the
   marker wait, as separate checks: on a stalled marker `awaitMarker` returns at two seconds of virtual time;
   `afterMarker` calls the switch reader at two seconds; a separate fixture changes the snapshot during the switch
   read and asserts `afterMarker` returns the newer one; and a failed load still reads the switch. The `state` and
   `stop` tests cover their whole input space against literal tables. They do not show what a phone reports, that `read` uses them, or that
   the startup jobs after it run (code review r8 to r11). The schema row is an Observability Contract and its
   key-count asserts are drift guards; the Samsung key-list test is a drift guard. Copy rows are product outcome
   over the copy helpers: the whole returned notice (copy and battery flag) from `autoPasteNotice` and from the
   three-argument `calmAutoPasteNotice` the Permissions page calls, in one ready, AI Polish Off fixture (cloud and
   on-device polish modes not checked); not the rendered card or button.
2. **Reverts.** Mapping `SWITCHED_OFF_UNEXPECTEDLY` to `off`; turning a permission read failure into `off` (for
   every bound and marker combination);
   dropping the process-name filter (a fake `:asr` record must not be chosen); treating an unreadable shortcut
   key as `false`; removing the wait bound; removing a key from the allowlist; deleting the card addition.
3. **Not tested.** Samsung's own kill paths and Android's notice timing (no emulator equivalent; read from
   production data and the S26 after release). Not unit-tested, but observed on the Android 16 emulator
   (2026-12-10, `EnviousWispr_Android_16`; PostHog rows read back): first launch `on` / bound / `user_requested` /
   `lt1`, bucket `restricted`; after a force-stop `switched_off` / `unclean` / `user_requested` / `lt1`; orderly
   turn-off then kill `off` / `clean`, battery unrestricted `true`; re-enable launch `on` / unbound / `clean` /
   `package_updated`; update over the connected service `on` / bound / `package_updated` / `lt1`. Only these
   paths of `read` were seen; on Android 13 the update kept the setting and rebound, but its rows never reached
   PostHog, so that exit token is unverified. Also observed: the switched-off card showing the Android notice sentence, the battery tip and the App info button; App info
   opening from it; the tip and button gone after setting Unrestricted (`ReadinessViewModel`'s battery read); the
   ready-row text. Not tested anywhere: `read`'s failure paths (`runCatching` to null) and the
   `accessibility_granted` fallback; `ReadinessViewModel`'s battery failure to null; the shortcut read itself (no emulator
   step asserted an `a11y_shortcut_on` value) and the Samsung key on a Samsung device (left to the S26 phone pass).

### 11.1 Hardware UAT
- Subsystem: limb (Permissions page and telemetry).
- Emulator first, PostHog enabled (values from the matching PostHog test row or an emulator test capture;
  the debug log lists keys only, `PostHogBootstrap`):
  1. Start enabled and bound; verify `UNCLEAN` in the debug app's on-disk preferences
     (`paste_service_lifecycle`; `apply()` writes memory before disk) before `am force-stop`. Open the app and
     verify the matching launch row (`switched_off`, `unclean`, `user_requested`, `lt1`) before re-enabling.
  2. Clean control: re-enable and bind, turn auto-paste off in Android Settings, verify `CLEAN` on disk,
     then restart the process without a force-stop (for example `am kill` after backgrounding).
     Verify a new process-run ID and `off` + `clean`.
  3. Install an update over a running enabled build on an API 33 and an API 34+ image (`on`; reason
     `user_requested` or `package_updated`).
- S26: `device-testing.md` FACT: force-stopping-the-app-CLEARS-the-accessibility-permission, unrepaired. Expect
  the card with the two-sentence addition. Battery check while the card is visible: with battery Optimized,
  the sentence and App info show; open App info, set Unrestricted, return; the same card and its Accessibility
  settings action remain while both battery controls disappear (check the stacked actions at large font).
  Then turn auto-paste back on through the card's button (the disclosure appears);
  dictate into Messages and see the words land. Note whether Android's notice appears within a day; do not
  call the recurrence fixed either way.
- Restore: auto-paste enabled and bound; battery back to its prior setting; no other setting changed.

### 11.2 Other obligations
Unit count through `scripts/measure-tests.sh`; `:app:assembleDebug`; Codex all-clear; Data Safety re-read (§3.3).

## 12. Blast radius & rollback
Touches telemetry, the two calm auto-paste cards (copy and an "App info" button), one privacy sentence, one
readiness fact and a read-only helper beside the shortcut check. Not touched: auto-paste readiness, insertion,
the stop marker's writes, the service, onboarding. Revert the PR.

## 13. Ship criteria
- [ ] After a force-stop, the Permissions card tells the user Android's notice may appear and is expected.
- [ ] Two weeks after release, a #622 comment reports: eligible real installs on the new build (test installs
      excluded), installs with an observed `on` → `switched_off` or `on` → `off` transition, expected
      omissions separately (stop marker while bound; exit age when the reason is `none`), other omissions by
      state, contract violations flagged (a missing stop marker on unbound `off` or `switched_off` rows; a
      missing age when a record was selected, including `other_code`), missing exit reads kept separate from
      `none`, and for those transitions the breakdown of `last_service_stop`, `previous_exit_reason` by
      `os_version`, `a11y_shortcut_on`, `battery_unrestricted`, `background_restricted` and `standby_bucket`,
      written as clues, including whether losses fall among installs that had set battery to Unrestricted.

## 14. Open questions
- Which Samsung paths (sleep, deep sleep, Optimize now, auto optimisation) are real force-stops: NOT VERIFIED
  by any source; §3.1 data gives clues for real users, not proof.
- Whether battery "Unrestricted" adds an app to Samsung's Never sleeping list (claimed by the parallel
  analysis, no source found): NOT VERIFIED; §3.1 `battery_unrestricted` against losses answers it in part.

## 15. Related
#131, #475, #402, `PAR-003`. Sources: AOSP `AccessibilitySourceService.kt` and `AccessibilityManagerService.java`
(android.googlesource.com, main); developer.android.com `ApplicationExitInfo`, `ActivityManager`,
`UsageStatsManager` (external), `PowerManager`, `Settings`, doze-standby; developer.samsung.com/mobile/app-management.html;
samsung.com/us/support/answer/ANS00088422; dontkillmyapp.com/samsung; Google Play policy answer 10964491.
