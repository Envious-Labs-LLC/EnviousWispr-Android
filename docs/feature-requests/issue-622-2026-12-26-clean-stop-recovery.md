# Issue #622 Part 2 — Calm Recovery Card for Clean-Stop Auto-Paste Losses — 2026-12-26

GitHub issue: `#622` (Part 2). Tier: MEDIUM (Permissions page readiness presentation and recovery copy; new UI-only derivation from existing stop-marker state). Status: APPROVED (founder autopilot 2026-12-26; Codex plan review round 2 PROCEED-AS-PLANNED).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code

**PAR rows closed:** none. `PAR-003` (accessibility setup with live status) is touched, not closed: the Permissions page's calm recovery card and auto-paste row subtitle now cover verified clean stops on already-connected installs, while first-time setup and all other states stay unchanged.

**Hardware UAT:** Y. On the emulator (via `@uat-verifier`, light and dark mode) and then on the S26 phone pass:
1. **Live shortcut path (same process):** Enable auto-paste (`PasteAccessibilityService` bound, `stop_was_clean = false`), assign the accessibility shortcut to EnviousWispr, open Permissions, and turn auto-paste off using the shortcut while Permissions stays open. Verify the red `"Setup needs attention"` card does NOT show, and the calm `"Auto-paste is off"` card with the shortcut-assigned lead, `"Turn the EnviousWispr shortcut off."` step, Android `"full device access"` notice explanation, battery step + `"App info"` button (when battery is Optimized), and `"Off. Turn it back on in Accessibility settings."` row appear without leaving the page.
2. **Cold-process persisted-marker path (new process):** Verify `stop_was_clean = true` on disk (`paste_service_lifecycle.xml`), remove the shortcut (to also verify the non-shortcut branch), background the app, end its process cleanly with `am kill`, confirm a new PID on relaunch, and open Permissions. Verify the calm `"Auto-paste is off"` card (non-shortcut branch), `"Off. Turn it back on in Accessibility settings."` row, and light/dark contrast and layout render from the persisted `LastServiceStop.CLEAN` marker loaded off disk.
3. **Battery toggle and recovery:** From the clean-stop card with battery Optimized, tap `"App info"`, set battery use to Unrestricted, and return. Verify the battery step and `"App info"` button disappear while the calm card and `"Accessibility settings"` button remain. Tap `"Accessibility settings"` (verifying `AccessibilityGuideActivity` prominent disclosure appears), re-enable EnviousWispr, and verify the page returns to Ready.
4. **First-time setup control:** On a fresh install / `LastServiceStop.NEVER`, verify Permissions still shows the red `"Setup needs attention"` card and `"Needs accessibility permission"` row, and `OnboardingScreen` is unaffected.
5. **S26 phone pass:** Re-enable through the card and confirm one dictation lands in a third-party text field. Record all outcomes in the UAT receipt before delivery.

## Preface — User Rubric

1. **Who.** Returning daily users who already set up EnviousWispr and rely on auto-paste (e.g., installs with 487–2,055 committed insertions in the two-week telemetry window) who later find auto-paste off after an orderly service stop (`off` + `clean`).
2. **Why.** "Auto-paste stopped working and Android showed a warning about full device access. Why is this screen telling me to finish first-time setup?"
3. **How invoked.** Reactive: the user opens the app and visits Permissions after noticing words are no longer pasting directly into text boxes, or after interacting with Android's accessibility notice or shortcut.
4. **Apps.** EnviousWispr Permissions page, `AccessibilityGuideActivity`, Android Accessibility settings, and Android App info.
5. **Natural input.** "auto paste is off again", "why does Android say full device access", "how do I keep auto paste on".
6. **Success.** Calm, non-accusatory guidance that explains what is off, how to turn it back on, that Android's "full device access" notice is normal, what to do with the accessibility shortcut, and (when battery is not Unrestricted) one button to App info to set battery use to Unrestricted.
7. **Wrong-not-broken.** Accusing Android, Samsung, or the user ("Android turned it off", "this happened because the app was force-stopped"), flashing the red first-time setup card for an already-connected user, or changing telemetry/insertion semantics so `clean` and `unclean` stops are conflated.
8. **Power-user hack.** Sets battery to Unrestricted in App info and leaves the accessibility shortcut off.
9. **Control.** None new: status and recovery guidance on the existing Permissions page only. No background or push notification is added here.

---

## 0. TL;DR

Mature two-week telemetry for `#622` (`2026-12-12` to `2026-12-26`, 109 eligible Play installs on build `>= 368`) recorded **6 of 9** launch-only losses (**6 of 10** insertion-assisted losses) as `auto_paste_state = off` with `last_service_stop = clean`, rather than `switched_off` + `unclean`. These are observed losses by installation at process start; Permissions-page card exposure itself is unmeasured. Today, whenever a user in that `off` + `clean` state opens Permissions, `SettingsPages.kt` returns `null` from `autoPasteNotice` and shows the red `"Setup needs attention"` card with `"Needs accessibility permission"`, omitting the recovery steps, Android `"full device access"` notice explanation, shortcut guidance, and the `"App info"` Unrestricted battery tip (0 of 9–10 loss installs changed `battery_unrestricted` from `false` to `true`; prevention of clean-stop losses via Unrestricted battery use is NOT VERIFIED).

This change adds a UI-only clean-stop presentation path on the Permissions page for verified clean stops (`AccessibilityPermissionCheck.REVOKED` + `!lifecycle.bound` + `StopMarkerState.Available(LastServiceStop.CLEAN)`), derived live in `ReadinessViewModel` from its existing `PasteAccessibilityService.lifecycle.current` input and rendered by `SettingsPages.kt`. `AutoPasteReadiness.evaluate`, `AutoPasteAvailability`, `PasteAccessibilityService`, `AutoPasteLaunchFacts`, `InsertionOutcomeMessages`, `DictionaryEditWatch`, and `OnboardingScreen` are NOT modified: telemetry (`off`/`clean` vs `switched_off`/`unclean`), insertion announcements, and first-time onboarding (`LastServiceStop.NEVER`) remain 100% unchanged.

## 1. Problem

From the `#622` two-week production telemetry report (`2026-12-12 11:25 UTC` to `2026-12-26 17:35 UTC`, build `>= 368`, known test installs excluded):
- **Launch-only history:** 75 observable installs, 9 loss installs / 9 losses (12.0%):
  - **6 of 9 (66.7%)** were recorded as `auto_paste_state = off` + `last_service_stop = clean` (exits: `other` 4, `low_memory` 2, `user_requested` 0).
  - **3 of 9 (33.3%)** were recorded as `auto_paste_state = switched_off` + `last_service_stop = unclean`.
- **Insertion-assisted history (separate):** 79 observable installs, 10 loss installs / 10 losses (12.7%):
  - **6 of 10 (60.0%)** were recorded as `off` + `clean`; **4 of 10 (40.0%)** were `switched_off` + `unclean`.
- **Observed install behavior and telemetry limits:** These are observed losses by installation on `app.launched` (which emits on process start, even without opening Settings); actual Permissions-page card exposure is unmeasured. Four of the 6 clean-stop installs later re-enabled auto-paste and 3 of 6 attempted dictations while off (including heavy daily users with 487 and 2,055 committed insertions). Two of the 6 clean-stop losses occurred with `battery_unrestricted = true` (4 of 6 had `battery_unrestricted = false`), whereas 4 of 4 unclean `switched_off` losses had `battery_unrestricted = false` (0 of 67 Unrestricted opportunities). Prevention of clean-stop losses through Unrestricted battery use is NOT VERIFIED; 0 of the 9–10 loss installs changed `battery_unrestricted` from `false` to `true` during the window.
- **Root cause in UI presentation (`app/src/main/java/com/envi/wispr/ui/SettingsPages.kt`):**
  - `setupCardShows` treats every `AutoPasteAvailability.NOT_PERMITTED` as unfinished first-time setup and shows the red `"Setup needs attention"` card.
  - `autoPasteNotice` returns `null` for `AutoPasteAvailability.NOT_PERMITTED`, hiding `AutoPasteNoticeCard`, `AUTO_PASTE_ANDROID_NOTICE`, shortcut guidance, and `AUTO_PASTE_BATTERY_HELP` / `"App info"` whenever an `off` + `clean` user visits Permissions.
  - `autoPasteRowSubtitle` returns `"Needs accessibility permission"` for all `NOT_PERMITTED` states.

## 2. Goals & non-goals

### 2.1 Goals
1. When an already-connected install visits the Permissions page with verified `AccessibilityPermissionCheck.REVOKED`, `!lifecycle.bound`, and `StopMarkerState.Available(LastServiceStop.CLEAN)` (so `AutoPasteReadiness` evaluates to `AutoPasteAvailability.NOT_PERMITTED`):
   - When core setup is ready (microphone granted and required speech/polish models ready for the active polish mode), suppress the red `"Setup needs attention"` card and show the calm `AutoPasteNoticeCard` with non-accusatory `"Auto-paste is off"` copy.
   - Include: how to turn EnviousWispr back on in Accessibility settings, shortcut guidance (explicit warning when `accessibilityShortcutOn == true`; `"Leave the EnviousWispr shortcut off."` when `false`), `AUTO_PASTE_ANDROID_NOTICE`, and the founder-approved Granola battery tip (`AUTO_PASTE_BATTERY_HELP`) + `"App info"` button only when `batteryUnrestricted == false`.
   - Show a calm, actionable auto-paste row subtitle (`"Off. Turn it back on in Accessibility settings."`) on the Permissions page (even when core setup is unfinished and the red setup card suppresses the calm card).
   - Keep `"Accessibility settings"` routed through `onOpenAccessibility` (`AccessibilityGuideActivity`, preserving prominent disclosure and affirmative consent).
2. Leave first-time setup (`LastServiceStop.NEVER`) and unreadable/loading/bound/unchecked states (`StopMarkerState.Loading`, `StopMarkerState.Unavailable`, `AccessibilityPermissionCheck.UNCHECKED`, `lifecycle.bound == true`) 100% identical to today.
3. Preserve strict separation between `clean` (`off`) and `unclean` (`switched_off`) in telemetry, readiness classification, and insertion announcements.

### 2.2 Non-goals
- Do NOT modify `AutoPasteReadiness.evaluate`, `AutoPasteReadiness.observe`, `AutoPasteAvailability`, `PasteAccessibilityService.kt`, `AutoPasteLaunchFacts.kt`, `InsertionOutcomeMessages.kt`, `DictionaryEditWatch.kt`, or `OnboardingScreen.kt`.
- Do NOT add a new background or push notification for clean stops (founder decision remains deferred).
- Do NOT add or change any telemetry fields, privacy disclosures, or Play Data Safety answers.
- Do NOT modify `AppShell.kt` (`architecture-rules.md` RULE: `keep-central-types-thin`).
- Do NOT weaken or modify `AutoPasteWiringTest.kt` or `AppShellShapeTest.kt`.

## 2.5 Grounding brief

### 1. Producer -> owner -> consumer
- Stop marker & binding producer: `paste/PasteAccessibilityService.kt` `lifecycle` (`PasteLifecycleSnapshot`), loaded off main thread via `PasteAccessibilityService.loadStopMarker(appContext)` and updated atomically on connect, withdrawal, and marker writes (`LastServiceStop.NEVER`, `CLEAN`, `UNCLEAN`).
- Readiness owner: `ui/ReadinessViewModel.kt` owns `AppReadiness`, `ReadinessUiState`, `refreshPermissions()`, and `state`, combining `readiness`, `AutoPasteReadiness.observe(permission = readiness.map { it.accessibility }, lifecycle = PasteAccessibilityService.lifecycle.current)`, and (added here) `PasteAccessibilityService.lifecycle.current` for the UI-only clean-stop predicate.
- Consumer: `ui/SettingsPages.kt` `PermissionsPage`, `setupCardShows`, `calmAutoPasteNotice`, `autoPasteNotice`, `autoPasteRowSubtitle`, and `AutoPasteNoticeCard`.

### 2. Existing authority
- `AutoPasteReadiness.evaluate` / `AutoPasteReadiness.observe` remain the single owner of `AutoPasteAvailability` (untouched by this change).
- `PasteAccessibilityService.lifecycle.current` remains the single in-memory source of `(bound, marker)` (untouched; never read from storage or in two separate reads).
- `SettingsPages.kt` remains the single owner of Permissions-page recovery copy, reusing `AUTO_PASTE_ANDROID_NOTICE` and `AUTO_PASTE_BATTERY_HELP`.
- `paste/AutoPasteWiringTest.kt` pins exact wiring invariants:
  - `ReadinessViewModel.kt` must call `AutoPasteReadiness.observe(...)` once with `lifecycle = PasteAccessibilityService.lifecycle.current` and no chained `.` operator after the call, must not call `AutoPasteReadiness.evaluate(`, and must not name `AutoPasteAvailability` enum members.
  - `SettingsPages.kt` must preserve the exact call expression `calmAutoPasteNotice(readiness, autoPaste, providerSettings)?.let { notice ->` and the existing `PERMITTED_NOT_RUNNING`, `SWITCHED_OFF_UNEXPECTEDLY`, `LIVE`, and `StatusDot` evidence literals.
- `ui/AppStateOwnershipShapeTest.kt` pins that `ReadinessViewModel.kt` names only `PasteAccessibilityService` and `AccessibilityPermission`, wires `AutoPasteReadiness.observe(...PasteAccessibilityService.lifecycle...)`, and references `autoPaste` in `val state`'s initializer before `.stateIn(`.

### 3. Prior attempts and direction
- `#131` added `SWITCHED_OFF_UNEXPECTEDLY` for `REVOKED` + `!bound` + `LastServiceStop.UNCLEAN`, leaving `CLEAN` as `NOT_PERMITTED` so intentional user turn-offs would not trigger clipboard fallback announcements or "switched off" blame.
- `#475` added `accessibilityShortcutOn` naming to the switched-off card.
- `#622` Part 1 (PR `#623`) added launch telemetry, `AUTO_PASTE_ANDROID_NOTICE` on the switched-off card, `AUTO_PASTE_READY_NOTICE` on the ready row, and Granola's founder-approved `AUTO_PASTE_BATTERY_HELP` + `"App info"` button on both calm cards (`SWITCHED_OFF_UNEXPECTEDLY` and `PERMITTED_NOT_RUNNING`, explicitly noting that Unrestricted is not proven to prevent a force-stop or Samsung sleep).
- `#622` live-state slice (`docs/feature-requests/issue-622-2026-12-22-permissions-live-state.md`) added `AccessibilityPermission.changes(applicationContext)` collection in `SettingsActivity` so shortcut toggles update Permissions while the page stays open.
- Mature `#622` two-week telemetry now shows 60–67% of losses are `off` + `clean`, motivating calm non-accusatory Permissions-page recovery for `LastServiceStop.CLEAN` while keeping `#131`'s telemetry and fallback-announcement boundaries intact.

### 4. Boundaries a naive design would miss
- **Cold-start `UNCHECKED` permission:** Before `refreshPermissions()` answers, `readiness.accessibility` is `AccessibilityPermissionCheck.UNCHECKED` and `autoPaste` is `NOT_PERMITTED`. If the stop marker loads `CLEAN` first, `isCleanAutoPasteStop` (proposed) MUST return `false` so an unread default never flashes the clean-stop card.
- **Stale binding (`bound == true`):** Between `onServiceConnected()` (`connected()`) and `reportPreviousStop()` (`writeStopMarker(clean = false)`), `lifecycle` can momentarily hold `PasteLifecycle(bound = true, marker = StopMarkerState.Available(LastServiceStop.CLEAN))`. Requiring `!lifecycle.bound` prevents a bound service from ever matching clean-stop recovery.
- **Marker `Loading` / `Unavailable` / `NEVER` / `UNCLEAN`:** Only `StopMarkerState.Available(LastServiceStop.CLEAN)` qualifies. `NEVER` keeps first-time setup untouched; `Loading`/`Unavailable` fail safe to existing behavior; `UNCLEAN` is handled by `SWITCHED_OFF_UNEXPECTEDLY`.
- **Core setup unfinished:** When microphone is revoked or a required speech/local polish model is missing, `setupCardShows` MUST stay `true` and `calmAutoPasteNotice` MUST return `null` so the page never shows two alert cards at once. The row subtitle still reflects clean-stop status (matching `SWITCHED_OFF_UNEXPECTEDLY`).
- **Models not yet checked (`modelsChecked == false`):** Mirrors `SWITCHED_OFF_UNEXPECTEDLY`: when microphone is granted, `modelsChecked == false`, and `autoPasteStoppedCleanly` (proposed) is `true`, `setupCardShows` returns `false` and `calmAutoPasteNotice` returns `null` until model checks answer, avoiding a red-card flash on cold open (`#403`).
- **No destination claimed on the card:** `AutoPasteNoticeCard` does not read `autoCopyToClipboard`, so its lead never claims words went to the clipboard (matching `PERMITTED_NOT_RUNNING`).
- **Prominent disclosure compliance:** `"Accessibility settings"` on `AutoPasteNoticeCard` and tapping the `"Auto-paste access"` row both invoke `onOpenAccessibility` -> `AccessibilityGuideActivity`.
- **No em/en dashes (`GR-NO-DASHES`):** All user-facing copy uses only plain punctuation and hyphens.

### 5. Premises
- Already verified on emulator in `#131` (2026-10-01), `#622` Part 1 (2026-12-10), and `#622` live-state (2026-12-22): turning off EnviousWispr in Accessibility settings or via the shortcut writes `stop_was_clean = true` (`LastServiceStop.CLEAN`), fresh installs have no key (`LastServiceStop.NEVER`), and choosing Unrestricted in App info flips `PowerManager.isIgnoringBatteryOptimizations` to `true`.
- Prevention of clean-stop losses through Unrestricted battery use is **NOT VERIFIED** (2 of 6 clean-stop losses occurred with `battery_unrestricted = true`, while 0 of 67 Unrestricted opportunities had an unclean `switched_off` loss). The battery step therefore makes no guarantee and follows the founder's `#622` §3.4/§3.6 Granola approach only when `batteryUnrestricted == false`.
- Both the live shortcut toggle while Permissions stays open and the cold-process persisted-marker relaunch (`am kill` -> new PID) + light/dark visual contrast will be verified on the emulator by `@uat-verifier` before S26 phone delivery.

## 3. Design

### 3.1 Clean-stop predicate and readiness wiring (`ui/ReadinessViewModel.kt`)
1. Add a pure, exhaustive helper `isCleanAutoPasteStop` (proposed):
   ```kotlin
   internal fun isCleanAutoPasteStop(
       accessibility: AccessibilityPermissionCheck,
       lifecycle: PasteLifecycle,
   ): Boolean = when (accessibility) {
       AccessibilityPermissionCheck.UNCHECKED,
       AccessibilityPermissionCheck.GRANTED,
       -> false
       AccessibilityPermissionCheck.REVOKED ->
           !lifecycle.bound && when (val marker = lifecycle.marker) {
               StopMarkerState.Loading,
               StopMarkerState.Unavailable,
               -> false
               is StopMarkerState.Available -> when (marker.stop) {
                   LastServiceStop.NEVER,
                   LastServiceStop.UNCLEAN,
                   -> false
                   LastServiceStop.CLEAN -> true
               }
           }
   }
   ```
2. Add `val autoPasteStoppedCleanly: Boolean = false` (proposed) to `AppReadiness`.
   - Default `false` preserves every existing `AppReadiness(...)` constructor call and `readAppReadiness(...)` snapshot without change.
   - Never populated by `readAppReadiness` or `refreshPermissions` alone; always derived live in `ReadinessViewModel.state` from `currentReadiness.accessibility` and `PasteAccessibilityService.lifecycle.current` so it cannot go stale when the stop marker loads asynchronously or updates in-process.
3. Extract a pure testable flow join `observeReadinessState` (proposed) used by `ReadinessViewModel.state`:
   ```kotlin
   internal fun observeReadinessState(
       readiness: Flow<AppReadiness>,
       autoPaste: Flow<AutoPasteAvailability>,
       lifecycle: Flow<PasteLifecycle>,
   ): Flow<ReadinessUiState> = combine(readiness, autoPaste, lifecycle) { currentReadiness, autoPasteStatus, currentLifecycle ->
       ReadinessUiState(
           loaded = true,
           readiness = currentReadiness.copy(
               autoPasteStoppedCleanly = isCleanAutoPasteStop(currentReadiness.accessibility, currentLifecycle),
           ),
           autoPaste = autoPasteStatus,
       )
   }
   ```
   And wire `ReadinessViewModel.state` as:
   ```kotlin
   val state: StateFlow<ReadinessUiState> = observeReadinessState(
       readiness = readiness,
       autoPaste = autoPaste,
       lifecycle = PasteAccessibilityService.lifecycle.current,
   ).stateIn(
       scope = viewModelScope,
       started = SharingStarted.WhileSubscribed(5_000),
       initialValue = ReadinessUiState(),
   )
   ```
   `private val autoPaste = AutoPasteReadiness.observe(...)` stays verbatim and `ReadinessViewModel.kt` never references any `AutoPasteAvailability` enum member or `AutoPasteReadiness.evaluate(`.

### 3.2 Permissions page cards and row copy (`ui/SettingsPages.kt`)
1. **Setup card suppression (`setupCardShows`):**
   Extract private helper `autoPasteNeedsFirstTimeSetup(readiness, autoPaste) = autoPaste == AutoPasteAvailability.NOT_PERMITTED && !readiness.autoPasteStoppedCleanly`, used by both the 2-arg and 3-arg `setupCardShows` overloads.
   - `NOT_PERMITTED` + `autoPasteStoppedCleanly == false` -> red setup card still shows (first-time setup untouched).
   - `NOT_PERMITTED` + `autoPasteStoppedCleanly == true` -> red setup card shows ONLY when microphone or required model is missing (same as `SWITCHED_OFF_UNEXPECTEDLY`).
2. **Calm card wiring (`calmAutoPasteNotice`):**
   Keep exact 2-arg and 3-arg signatures and exact `PermissionsPage` call `calmAutoPasteNotice(readiness, autoPaste, providerSettings)?.let { notice ->`, passing `stoppedCleanly = readiness.autoPasteStoppedCleanly` to `autoPasteNotice(...)`.
3. **Clean-stop recovery notice (`autoPasteNotice` / `baseAutoPasteNotice`):**
   Add `stoppedCleanly: Boolean = false` parameter to `autoPasteNotice` (and `baseAutoPasteNotice`).
   For `AutoPasteAvailability.NOT_PERMITTED`:
   - When `stoppedCleanly == false`: return `null` (unchanged).
   - When `stoppedCleanly == true`: return `AutoPasteNotice`:
     - `title`: `"Auto-paste is off"`
     - `lead`:
       - `shortcutOn == false`: `"Your words will not go into the field until auto-paste is back on."`
       - `shortcutOn == true`: `"The EnviousWispr accessibility shortcut is on, and using it can turn auto-paste off."`
     - `steps`:
       - `shortcutOn == false`:
         1. `"Turn EnviousWispr back on in Accessibility settings."`
         2. `"Leave the EnviousWispr shortcut off."`
         3. `AUTO_PASTE_ANDROID_NOTICE` (`"After you turn EnviousWispr back on, Android may show a “full device access” notice. That is normal for accessibility apps."`)
       - `shortcutOn == true`:
         1. `"Turn the EnviousWispr shortcut off."`
         2. `"Turn EnviousWispr back on in Accessibility settings."`
         3. `AUTO_PASTE_ANDROID_NOTICE`
     - When `batteryUnrestricted == false`: `autoPasteNotice` appends the founder-approved `AUTO_PASTE_BATTERY_HELP` (`"To help keep auto-paste on, set battery use to Unrestricted in App info."`) and sets `batteryHelp = true`, rendering the stacked `"App info"` `OutlinedButton` with `onTertiaryContainer` text contrast in `AutoPasteNoticeCard`. Reusing `AUTO_PASTE_BATTERY_HELP` keeps one shared constant across all three calm cards, names the exact control (`Unrestricted` in `App info` per `content-brand.md`), makes no guarantee that Unrestricted prevents clean stops (prevention of clean-stop losses is NOT VERIFIED), and hides completely when `batteryUnrestricted` is `true` or `null`.
4. **Row subtitle (`autoPasteRowSubtitle`):**
   Add constant `AUTO_PASTE_CLEAN_STOP_ROW = "Off. Turn it back on in Accessibility settings."` (proposed) and `stoppedCleanly: Boolean = false` parameter to `autoPasteRowSubtitle`:
   - `AutoPasteAvailability.NOT_PERMITTED -> if (stoppedCleanly) AUTO_PASTE_CLEAN_STOP_ROW else "Needs accessibility permission"`
   - Pass `readiness.autoPasteStoppedCleanly` at `PermissionsPage`'s `SettingsActionRow(title = "Auto-paste access", ...)`.
   - All other `AutoPasteAvailability` arms (`LIVE`, `PERMITTED_NOT_RUNNING`, `SWITCHED_OFF_UNEXPECTEDLY`) remain verbatim.

### 3.3 Rejected alternatives
- **Adding a 5th `AutoPasteAvailability` enum member (e.g., an off-after-clean-stop member):** Rejected. It would modify `AutoPasteReadiness.evaluate` and cross into `AutoPasteLaunchFacts`, `InsertionOutcomeMessages`, `OnboardingScreen`, and `AutoPasteWiringTest`, risking conflation of telemetry/announcement contracts that must remain strictly distinct.
- **Adding a projection overload to `AutoPasteReadiness.observe` in `paste/AutoPasteAvailability.kt`:** Rejected for this slice. `paste/AutoPasteAvailability.kt` and `paste/AutoPasteReadinessObserveTest.kt` are explicitly outside this change's file-ownership boundary (`#622` Part 2 strictly keeps `paste/` untouched), and `AutoPasteWiringTest.kt` already pins `ReadinessViewModel`'s single `AutoPasteReadiness.observe(...)` call shape. Keeping `observeReadinessState` in `ui/ReadinessViewModel.kt` follows the exact `combine(readiness, autoPaste)` pattern already shipped on `origin/main` while keeping `paste/` immutable (accepted single-dispatch intermediate state documented in §14).
- **Gating clean-stop recovery on `onboardingComplete` inside `AppReadiness`:** Rejected. `onboardingComplete` is owned by `AppPreferencesState` (`EnviousWisprViewModel`); copying it into `AppReadiness` violates `architecture-rules.md` RULE: `own-state-locally`. Moreover, `LastServiceStop.CLEAN` already proves `PasteAccessibilityService` previously connected on this install, `OnboardingScreen` (shown whenever `shouldShowOnboarding` is true) does not consume `PermissionsPage` helpers, and neither `SWITCHED_OFF_UNEXPECTEDLY` nor `PERMITTED_NOT_RUNNING` gates on `onboardingComplete`. Even if a user dismissed onboarding after enabling auto-paste once, the `"Continue guided setup"` row still remains visible below whenever `!onboardingComplete`.
- **Adding a 4th parameter to `calmAutoPasteNotice` at the `PermissionsPage` call site:** Rejected. `AutoPasteWiringTest` explicitly pins `calmAutoPasteNotice(readiness, autoPaste, providerSettings)?.let { notice ->`; keeping `autoPasteStoppedCleanly` derived on `AppReadiness` keeps `AppShell.kt` untouched and preserves the drift guard intact.

## 3b. Ownership

`ReadinessViewModel` owns the derived `autoPasteStoppedCleanly` (proposed) readiness fact because it already owns `AppReadiness` and already observes `PasteAccessibilityService.lifecycle.current`. `SettingsPages.kt` owns the calm recovery notice and row copy because it already owns every other Permissions-page auto-paste card and subtitle.

## 4. Contract deltas

- `ui/ReadinessViewModel.kt`:
  - `AppReadiness` gains `val autoPasteStoppedCleanly: Boolean = false` (proposed).
  - New `internal fun isCleanAutoPasteStop(accessibility: AccessibilityPermissionCheck, lifecycle: PasteLifecycle): Boolean` (proposed).
  - New `internal fun observeReadinessState(readiness: Flow<AppReadiness>, autoPaste: Flow<AutoPasteAvailability>, lifecycle: Flow<PasteLifecycle>): Flow<ReadinessUiState>` (proposed).
- `ui/SettingsPages.kt`:
  - `autoPasteNotice` gains default parameter `stoppedCleanly: Boolean = false`.
  - `autoPasteRowSubtitle` gains default parameter `stoppedCleanly: Boolean = false` and constant `AUTO_PASTE_CLEAN_STOP_ROW` (proposed).
  - `setupCardShows` and `calmAutoPasteNotice` keep identical signatures and read `readiness.autoPasteStoppedCleanly`.
- No telemetry, storage, AIDL, manifest, service, or onboarding contract changes.

## 5. State and lifecycle audit

### 5.1 Clean-stop predicate truth table (`AccessibilityPermissionCheck` x `bound` x `StopMarkerState`)
| `accessibility` | `lifecycle.bound` | `lifecycle.marker` | `AutoPasteReadiness.evaluate` | `isCleanAutoPasteStop` | Permissions page result (when `coreReady`) |
|---|---|---|---|---|---|
| `UNCHECKED` | `false` / `true` | any (5 states) | `NOT_PERMITTED` | `false` | Red setup card; `"Needs accessibility permission"` |
| `GRANTED` | `true` | any (5 states) | `LIVE` | `false` | Ready row + Android notice suffix; no card |
| `GRANTED` | `false` | any (5 states) | `PERMITTED_NOT_RUNNING` | `false` | Calm "not connected" card + optional battery tip |
| `REVOKED` | `true` | any (5 states) | `NOT_PERMITTED` | `false` | Red setup card (stale binding never claims clean stop) |
| `REVOKED` | `false` | `Loading` / `Unavailable` / `Available(NEVER)` | `NOT_PERMITTED` | `false` | Red setup card; `"Needs accessibility permission"` |
| `REVOKED` | `false` | `Available(UNCLEAN)` | `SWITCHED_OFF_UNEXPECTEDLY` | `false` | Calm "Auto-paste was switched off" card + `"Switched off..."` row |
| `REVOKED` | `false` | `Available(CLEAN)` | `NOT_PERMITTED` | **`true`** | **Calm "Auto-paste is off" card + `"Off. Turn it back on..."` row** |

### 5.2 Permissions page cross-product (`coreReady` x `modelsChecked` x `shortcutOn` x `batteryUnrestricted`) for `NOT_PERMITTED` + `autoPasteStoppedCleanly = true`
- `coreReady == false` (mic revoked or required speech/local polish model missing when `modelsChecked == true`): `setupCardShows = true`, `calmAutoPasteNotice = null`, row = `AUTO_PASTE_CLEAN_STOP_ROW`.
- `microphoneGranted == true`, `modelsChecked == false`: `setupCardShows = false`, `calmAutoPasteNotice = null` (waits for model check, matching `#403`), row = `AUTO_PASTE_CLEAN_STOP_ROW`.
- `coreReady == true` (including `PolishMode.OFF`, `PolishMode.PROVIDER` ready or missing key, or `PolishMode.OFFLINE_S1` with selected local model ready): `setupCardShows = false`, `calmAutoPasteNotice` returns `"Auto-paste is off"` card with shortcut branch (`false`/`true`), `AUTO_PASTE_ANDROID_NOTICE`, and `AUTO_PASTE_BATTERY_HELP` + `batteryHelp = true` iff `batteryUnrestricted == false`.

### 5.3 Async edge-case enumeration
- **Interrupted (Activity stopped/recreated):** `ReadinessViewModel.state` stays alive across config changes; `SharingStarted.WhileSubscribed(5_000)` resubscribes to `PasteAccessibilityService.lifecycle.current` on recreate; `onResume()` calls `refreshPermissions()`.
- **Deleted (app data cleared / reinstall):** `paste_service_lifecycle` SharedPreferences is removed -> `LastServiceStop.NEVER` -> `autoPasteStoppedCleanly = false` -> first-time setup.
- **Mutated (user toggles accessibility via Settings or shortcut while Permissions page is open):** `SettingsActivity` already collects `AccessibilityPermission.changes(applicationContext)` -> `readinessViewModel.refreshPermissions()`, and `PasteAccessibilityService.onUnbind`/`onDestroy` push `withdrawing()` then `recorded(CLEAN)` to `lifecycle.current`, updating `ReadinessViewModel.state` live.
- **Concurrent (marker initial load racing `refreshPermissions` or `onServiceConnected`):** `PasteLifecycleSnapshot` already ensures a newer lifecycle write beats a slower initial load. `ReadinessViewModel.state` combines `readiness`, `autoPaste`, and `lifecycle.current` (same sibling-`combine` shape already shipped on `origin/main` in `combine(readiness, autoPaste)`): see §14 Known limits for the accepted theoretical 1-dispatch intermediate emission on `REVOKED -> GRANTED`.
- **Absent (`StopMarkerState.Loading` / `Unavailable`, `batteryUnrestricted == null`):** Fails safe to `autoPasteStoppedCleanly = false` (no clean-stop claim) and `batteryHelp = false` (no battery prompt).
- **Stale (`REVOKED` while `bound == true`, or `UNCHECKED` with `Available(CLEAN)`):** Both explicitly return `false` in `isCleanAutoPasteStop`.

## 6. Consumer matrix

| Delta | Consumer | Now | Required | Change | Verified by |
|---|---|---|---|---|---|
| `autoPasteStoppedCleanly` | `ReadinessViewModel.state` | combines `readiness`, `autoPaste` | derives `autoPasteStoppedCleanly` live from `accessibility` + `lifecycle.current` | yes | `CleanStopReadinessTest` (proposed) + `AutoPasteWiringTest` + `AppStateOwnershipShapeTest` |
| `autoPasteStoppedCleanly` | `SettingsPages.setupCardShows` | true for all `NOT_PERMITTED` | false for `NOT_PERMITTED` + `autoPasteStoppedCleanly` when core setup is ready | yes | `PermissionsPageCopyTest`, `ReadinessDiagnosticsTest` |
| `autoPasteStoppedCleanly` | `SettingsPages.calmAutoPasteNotice` / `autoPasteNotice` | null for all `NOT_PERMITTED` | calm `"Auto-paste is off"` card when `stoppedCleanly == true` | yes | `PermissionsPageCopyTest`, `ReadinessDiagnosticsTest` |
| `autoPasteStoppedCleanly` | `SettingsPages.autoPasteRowSubtitle` | `"Needs accessibility permission"` for all `NOT_PERMITTED` | `"Off. Turn it back on in Accessibility settings."` when `stoppedCleanly == true` | yes | `PermissionsPageCopyTest` + Permissions wiring drift guard |
| untouched | `OnboardingScreen.kt` | `accessibilityRowCopy(autoPaste)` | unchanged | no | `OnboardingWiringTest`, `OnboardingPolicyTest` |
| untouched | `AutoPasteLaunchFacts.kt` | `off` + `clean` vs `switched_off` + `unclean` | unchanged | no | `AutoPasteLaunchFactsTest`, `PostHogSchemaTest` |
| untouched | `InsertionOutcomeMessages.kt` | silent on `NOT_PERMITTED`, announces on `SWITCHED_OFF_UNEXPECTEDLY` | unchanged | no | `InsertionOutcomeMessagesTest` |
| untouched | `AppShell.kt` | passes `readiness` and `autoPaste` to `PermissionsPage` | unchanged | no | `AppShellShapeTest` |

## 7. Failure modes

| Failure | Origin | Caller | User sees | Persisted | Retry |
|---|---|---|---|---|---|
| Stop marker storage read throws | SharedPreferences | `PasteLifecycleSnapshot` -> `ReadinessViewModel` | `StopMarkerState.Unavailable` -> `autoPasteStoppedCleanly = false`; falls back to existing `"Setup needs attention"` / `"Needs accessibility permission"` | none | next process start or next service lifecycle write |
| Battery read throws | `PowerManager` | `ReadinessViewModel.refreshPermissions` | `batteryUnrestricted = null`; battery tip and `"App info"` button hidden on clean-stop card | none | next resume / permission refresh |
| Permission not yet checked | cold start before `onResume` | `ReadinessViewModel` | `UNCHECKED` -> `autoPasteStoppedCleanly = false`; no premature clean-stop card | none | `onResume()` `refreshPermissions()` |

## 8. Caller-visible signals

- `AppReadiness.autoPasteStoppedCleanly == true` means ONLY: verified `REVOKED`, unbound, and `StopMarkerState.Available(LastServiceStop.CLEAN)`.
- `AppReadiness.autoPasteStoppedCleanly == false` covers every other case (`NEVER`, `UNCLEAN`, `Loading`, `Unavailable`, `UNCHECKED`, `GRANTED`, `bound == true`).

## 9. Fallback source of truth

No new persistence is introduced. `PasteAccessibilityService.lifecycle.current` remains the sole in-memory source; failure degrades cleanly to the pre-change `NOT_PERMITTED` presentation.

## 10. File-by-file changes

- `app/src/main/java/com/envi/wispr/ui/ReadinessViewModel.kt`: add `autoPasteStoppedCleanly: Boolean = false` to `AppReadiness`, add `isCleanAutoPasteStop`, add `observeReadinessState`, and wire `ReadinessViewModel.state` through `observeReadinessState`.
- `app/src/main/java/com/envi/wispr/ui/SettingsPages.kt`: update `setupCardShows`, `calmAutoPasteNotice`, `autoPasteNotice`, `baseAutoPasteNotice`, `autoPasteRowSubtitle`, and `PermissionsPage`'s `autoPasteRowSubtitle` call; add `AUTO_PASTE_CLEAN_STOP_ROW`.
- `app/src/test/java/com/envi/wispr/ui/PermissionsPageCopyTest.kt`: add Product Outcome tests for clean-stop notice copy (shortcut off/on, battery false/true/null, 2-arg and 3-arg `calmAutoPasteNotice`), clean-stop row subtitle, mutual exclusion with red setup card when core setup is unfinished or models unchecked, `NEVER` unchanged, `GR-NO-DASHES` check over all notices/subtitles, and a Drift Guard verifying `PermissionsPage` passes `readiness.autoPasteStoppedCleanly` to `autoPasteRowSubtitle` and `ReadinessViewModel` wires `observeReadinessState` with `PasteAccessibilityService.lifecycle.current`.
- `app/src/test/java/com/envi/wispr/ui/ReadinessDiagnosticsTest.kt`: add mode-aware setup/calm-card rows for clean-stop across `PolishMode.OFF`, `PolishMode.PROVIDER` (ready & missing key), and `PolishMode.OFFLINE_S1` (ready & missing local model).
- `app/src/test/java/com/envi/wispr/ui/CleanStopReadinessTest.kt` (proposed): Product Outcome tests covering the full 30-cell `isCleanAutoPasteStop` (proposed) truth table (`AccessibilityPermissionCheck` x `bound` x `StopMarkerState`) and live `observeReadinessState` (proposed) flow transitions (cold start `Loading -> CLEAN` while `UNCHECKED`, `UNCHECKED -> REVOKED`, `CLEAN -> UNCLEAN`, `REVOKED -> GRANTED`, `bound = false -> true -> false`, `NEVER` staying false).
- `docs/feature-requests/issue-622-2026-12-26-clean-stop-recovery.md`: this plan.

## 11. Testing

1. **Classes:**
   - **Product Outcome (`CleanStopReadinessTest` (proposed), `PermissionsPageCopyTest`, `ReadinessDiagnosticsTest`):** full 30-cell truth table for `isCleanAutoPasteStop` (proposed); live `observeReadinessState` (proposed) flow transitions with one subscribed observer; exact literal assertions for clean-stop card title/lead/steps/batteryHelp across `shortcutOn` (`false`/`true`) and `batteryUnrestricted` (`false`/`true`/`null`); exact row subtitle for clean-stop vs never-connected vs switched-off; mutual exclusion with the red setup card across polish modes (`OFF`, `PROVIDER`, `OFFLINE_S1`) and `modelsChecked = false`; `GR-NO-DASHES` check across every notice and subtitle string.
   - **Drift Guard (`PermissionsPageCopyTest`, existing `AutoPasteWiringTest`, `AppShellShapeTest`, `AppStateOwnershipShapeTest`, `TriggerNameTest`, `OnboardingDemoScriptTest`):** verifies `PermissionsPage` forwards `readiness.autoPasteStoppedCleanly` into `autoPasteRowSubtitle` and `ReadinessViewModel` wires `observeReadinessState` with `PasteAccessibilityService.lifecycle.current`; verifies all existing wiring and shape guards remain green untouched.
2. **Reverts that turn tests red:**
   - Returning `true` from `isCleanAutoPasteStop` on `UNCHECKED`, `GRANTED`, `bound = true`, `NEVER`, `UNCLEAN`, `Loading`, or `Unavailable`.
   - Showing the red setup card on `NOT_PERMITTED` + `autoPasteStoppedCleanly = true` when core setup is ready, or hiding it when `autoPasteStoppedCleanly = false` (`NEVER`).
   - Dropping `AUTO_PASTE_ANDROID_NOTICE`, shortcut guidance, or conditional `AUTO_PASTE_BATTERY_HELP` / `batteryHelp` from the clean-stop card, or showing battery help on `batteryUnrestricted = null`/`true`.
   - Dropping `readiness.autoPasteStoppedCleanly` from `PermissionsPage`'s `autoPasteRowSubtitle(...)` call or from `calmAutoPasteNotice(...)`.
   - Introducing an em-dash or en-dash in any auto-paste notice or subtitle string.
3. **Device / emulator walkthrough (executed by `@uat-verifier` + S26 phone pass, not unit-tested):**
   - **Emulator live shortcut path:** Assign the accessibility shortcut to EnviousWispr, open Permissions, flip auto-paste off with the shortcut while Permissions stays open; verify the calm `"Auto-paste is off"` card with shortcut-assigned lead and `"Off. Turn it back on in Accessibility settings."` row appear without leaving the page.
   - **Emulator cold-process persisted-marker path:** Verify `stop_was_clean = true` in `paste_service_lifecycle.xml` on disk, background the app, end its process with `am kill`, confirm a new process PID on relaunch, open Permissions, and verify the calm card and `"Off..."` row load from the persisted marker (capture light and dark mode screenshots).
   - **Emulator battery & recovery check:** Tap `"App info"` from the card while battery is Optimized, set battery to Unrestricted, return and confirm the battery step and `"App info"` button disappear while the calm card stays; tap `"Accessibility settings"` -> `AccessibilityGuideActivity` -> re-enable and confirm Ready. Verify fresh-install (`LastServiceStop.NEVER`) control keeps the red `"Setup needs attention"` card and `"Needs accessibility permission"` row.
   - **S26 phone pass:** Re-enable through the card and confirm one dictation lands in a third-party text field.
4. **Commands:**
   - `./gradlew :app:testDebugUnitTest --console=plain`
   - `scripts/measure-tests.sh` (0 failures, 0 errors, 0 skips)

## 12. Blast radius & rollback

Touches only two production UI files (`ReadinessViewModel.kt` and `SettingsPages.kt`) and UI unit tests. Does not touch capture, ASR, polish, insertion, `PasteAccessibilityService`, `AutoPasteReadiness`, telemetry, or onboarding. Rollback is a single clean `git revert` of the PR.

## 13. Ship criteria

- [x] Grounded plan clears Codex Plan Review (`PROCEED-AS-PLANNED`).
- [ ] All JVM unit tests pass via `./gradlew :app:testDebugUnitTest --console=plain` and `scripts/measure-tests.sh` (0 failures, 0 errors, 0 skips), including untouched `AutoPasteWiringTest`, `AppShellShapeTest`, `AppStateOwnershipShapeTest`, `AutoPasteLaunchFactsTest`, and `InsertionOutcomeMessagesTest`.
- [ ] Clean candidate clears Pipe-First Codex Code Review (`codex-verdict --require-clean`).
- [ ] PR opened with `Part of #622` (`closingIssuesReferences` (external) verified empty).
- [ ] Emulator UAT receipt from `@uat-verifier` records: live shortcut-off on open Permissions page, cold-process (`am kill` -> new PID) persisted `CLEAN` marker load, light and dark mode screenshots of the calm card, battery Unrestricted hide/show toggle, fresh-install `NEVER` control, and Phase 3 validation; S26 phone pass confirms re-enable through the card and one dictation landing in a third-party text field before delivery.

## 14. Known limits

- **Accepted sibling-`combine` intermediate emission:** Because `ReadinessViewModel.state` combines `readiness`, `autoPaste` (which itself combines `readiness.map { it.accessibility }` and `lifecycle.current`), and `lifecycle.current` (the same pattern already used by `combine(readiness, autoPaste)` on `origin/main`), an upstream `REVOKED -> GRANTED` change can theoretically emit one intermediate `(autoPaste = NOT_PERMITTED, autoPasteStoppedCleanly = false)` value before `autoPaste` emits `PERMITTED_NOT_RUNNING` in the same `Dispatchers.Main.immediate` turn; Compose reads the settled `StateFlow` value on its next frame, though `StateFlow` itself does not guarantee skipping for an unconstrained fast collector. Eliminating the sibling join completely requires adding an overload to `AutoPasteReadiness.observe` in `paste/AutoPasteAvailability.kt`, which is intentionally kept out of scope so `paste/` and its drift guards remain untouched in this PR (candidate follow-up if `paste/` is later opened).
- **Unrestricted battery prevention unverified for clean stops:** Two of the six observed clean-stop losses had `battery_unrestricted = true` (while 0 of 67 Unrestricted opportunities had an unclean `switched_off` loss). The card offers the founder-approved Granola Unrestricted battery tip only when `batteryUnrestricted == false` and makes no guarantee that Unrestricted prevents clean stops.
- **Intentional user turn-off:** A user who deliberately turns EnviousWispr off in Accessibility settings and later opens Permissions will see the calm `"Auto-paste is off"` card rather than `"Setup needs attention"`. This is intentional: the wording is factual and non-accusatory ("is off", never claiming a fault or blaming Android/the user) and clipboard-only dictation announcements remain silent (`AutoPasteReadiness.evaluate` still returns `NOT_PERMITTED`).
- **Background clean-stop notification:** Not included; remains an optional follow-up for founder decision.

## 15. Related

- `#622`, `#131`, `#475`, `PAR-003`
- Prior plans: `docs/feature-requests/issue-131-2026-10-01-auto-paste-switched-off.md`, `docs/feature-requests/issue-622-2026-12-10-autopaste-switch-off.md`, `docs/feature-requests/issue-622-2026-12-22-permissions-live-state.md`
