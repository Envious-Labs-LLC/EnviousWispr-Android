# Fix — Accessibility, TalkBack, Contrast & 200% Font-Scale Navigation/Demo/Chips — 2026-12-26

GitHub issue: none (sprint PR from verified `accessibility-ui-audit.md` findings `A11Y-P0-4`, `A11Y-P1-1`, `A11Y-P1-6`, `A11Y-P1-8` partial, `A11Y-P1-9`, `A11Y-P1-11` partial, `A11Y-P2-1`, `A11Y-P2-2` `DemoBubble` slice, `A11Y-P2-4` `SettingsSliderRow` slice, `A11Y-P2-7` `MicrophoneGlyph` slice). Tier: MEDIUM. Status: APPROVED (founder autopilot 2026-12-26).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code
mixed_pr: true

Detected lanes: `Code` (`app/**`) and `Docs/dev-tooling` (`docs/feature-requests/fix-2026-12-26-a11y-nav-demo-chips.md`). Obligations: `tests`, `visibility`, `codex-review`, `cited-symbols`, plus `hardware-uat` skipped with explicit reason below (`Compose` UI/semantics/contrast/200%-scale verification executed by `@uat-verifier` on the API 36 Android emulator).

**PAR rows closed:** `PAR-019`, `PAR-098`, `PAR-102` (UI shell, navigation, readiness chips, status badge, welcome story, and onboarding demo slice — partial across product alongside sibling accessibility PRs; `PAR-098` keyboard clearance on packaged `SettingsActivity` also requires the sibling `AndroidManifest.xml` `adjustResize` (external) change). Verified by Compose semantics assertions, 200%-font-scale layout tests, contrast unit checks, and emulator light/dark visual verification.

**Hardware UAT:** N — Pure Compose UI semantics, contrast, 200%-font-scale layout, and IME inset fixes across `OnboardingDemo.kt`, `OnboardingWelcomeStory.kt`, `PolishStatusChip.kt`, `AppNavigation.kt`, and `SettingsComponents.kt` with zero heart-path, audio, ASR, model, or insertion-service changes; verified by JVM unit tests, Compose instrumented tests on the API 36 emulator, and light/dark 200%-scale visual inspection.

Consolidation: consolidates TalkBack touch-exploration state observation into one shared `onboardingTouchExplorationEnabled` / `isTouchExplorationEnabled` / `LocalTouchExplorationOverride` owner in `OnboardingDemo.kt` reused by `OnboardingWelcomeStory.kt` instead of duplicating `TouchExplorationStateChangeListener` (external) observers; reuses `EnviousWisprTheme.kt`'s `brandReadyTextColor()` directly in `PolishStatusChip.kt` (converting `SettingsSearchDeviceTest.kt:200` to `EnviousWisprTheme` instead of adding a production color fallback); updates `OnboardingBitmapHygieneDeviceTest.kt:1031` to tap slide 2 by accessible name so `"●"`/`"○"` can drop text semantics completely; and extends existing UI suites (`PolishStatusChipTest`, `WhatsNewBadgeAndReduceMotionDeviceTest`, `SettingsSearchDeviceTest`, `OnboardingBitmapHygieneDeviceTest`) rather than creating a new test fixture.

## Preface — User Rubric

1. **Who is this user in this moment?** **Aaron Wu** (front-end engineer using TalkBack and Switch Access) and **Frank Chen** (72-year-old retired teacher with arthritis using Android 200% font scale and high-contrast light mode). Thirty seconds ago they installed EnviousWispr or opened Settings on a 360 dp phone to configure AI Polish and Permissions. Thirty seconds from now they want to pause or step through onboarding at their own pace without fake keyboard nodes hijacking TalkBack or timed scenes jumping to Practice, read every tab label and the AI Polish status badge without clipping or washed-out green dots, and jump between settings groups by headings.
2. **Why would they want this?** In Aaron's words: *"With TalkBack or Switch Access on, the onboarding demo shouldn't trap me inside 50 fake Gmail keys or advance to Practice before I finish reading, and the bottom tabs shouldn't say 'History, History'."* In Frank's words: *"At 200% text size I should be able to read 'Transcription', 'AI Polish', and the status chip without words getting cut off or disappearing into a faint green dot."*
3. **How would they invoke it?** Passive and continuous during ordinary onboarding (`OnboardingWelcomeStory`, `OnboardingDemo`) and main shell navigation (`AppScaffold`, `SettingsDrawerSheet`, `PolishStatusBadge`, `SettingsGroup`, `ReadinessChip`), plus tapping `Pause`/`Play` in `OnboardingDemo` before timed scenes advance.
4. **What app are they in?** EnviousWispr's `SettingsActivity` (`OnboardingScreen` and main `EnviousWisprApp` shell).
5. **What is their natural input?** TalkBack swipe/focus traversal, Switch Access scanning onto `Pause`/`Back`/`Next`, and double-tap on onboarding controls, bottom bar tabs, drawer items, readiness chips, and version row; system settings with `fontScale = 2.0f` (`200%`) and `isTouchExplorationEnabled = true`; tapping search/input fields in tabs while the IME is open.
6. **What does success feel like?** `Pause` sits cleanly at the top of `OnboardingDemo` before the timed scenes so Switch Access users can stop auto-advance immediately; TalkBack users enter `OnboardingDemo` already paused with zero fake Gmail/keyboard stops; Welcome carousel dots are `>= 48.dp` targets announcing `"Slide 1 of 4: ..., Selected"` instead of `"Black circle"`, and slide selection survives recreation into `WelcomeVideoHost`; bottom tabs speak `"History"` once and wrap into a clean 2x2 grid at high font scale so `"Transcription"` never splits mid-word; `"AI Polish"` stays readable beside `PolishStatusBadge` with crisp light/dark contrast and accurate `"Not active"` / `"Not ready"` / `"Needs setup"` / `"Ready"` semantics; `SettingsGroup` and drawer headings support TalkBack heading navigation; `ReadinessChip` reads as one merged stop; and `AppScaffold` passes `consumeWindowInsets(padding).imePadding()` for keyboard clearance.
7. **What does wrong-not-broken look like?** Pages technically render, yet Switch Access users get auto-advanced to Practice mid-scan, TalkBack wastes 50 swipes on fake QWERTY keys, doubles every tab name, hits unlabeled `"●"` dots or unmerged `10.dp` `StatusDot`s, hears `"Not active"` when Cloud simply isn't configured, or misses `"AI Polish"` because the badge crushes the title.
8. **What would a power user hack around this to get?** Disable TalkBack/Switch Access during onboarding, guess clipped tab icons, or force portrait-only 100% font size in Developer Options just to configure EnviousWispr.
9. **What level of control would they want?** Automatic adaptation to the user's system accessibility settings (`isTouchExplorationEnabled`, `ANIMATOR_DURATION_SCALE == 0f`, `fontScale`, IME insets), plus explicit `Pause`/`Play`, `Back`, `Next`, and `Practice` controls accessible to every user.

### Cross-persona check

- **Aaron Wu (TalkBack / Switch Access):** directly relies on clean focus traversal (no fake Gmail/keyboard nodes, merged `ReadinessChip`, single-read tab labels, drawer/section `heading()`, non-color-only badge semantics, `>= 48.dp` dot and version targets, reachable `Pause` before timed demo content, and automatic pause under TalkBack).
- **Frank Chen (72, 200% font scale):** directly relies on unclipped `PolishStatusBadge` monogram, preserved `"AI Polish"` title, readable 2x2 tab labels at 200% scale, non-colliding `SettingsSliderRow` headers, and `>= 48.dp` touch targets.
- **Priya Ramachandran / Marcus Weber / Diana Foster:** unaffected on normal 100% font scale `>= 380.dp` phones (single-row bottom `NavigationBar` and inline `TopAppBar` badge keep the exact visual layout), while benefiting from `imePadding()` when entering API keys or searching Dictionary/History (paired with sibling `AndroidManifest.xml` `adjustResize` (external)).
- **Dr. Elena Vasquez / Meera Patel:** calmer, clearer onboarding and status contrast without losing any existing state or privacy guarantees.

---

## 0. TL;DR

Fixes all five exclusively owned UI files from the verified accessibility audit without overlapping active PRs: (1) `OnboardingDemo.kt` hides decorative fake Gmail, QWERTY keyboard, bubble-pill, and `AppsScene` filler nodes from TalkBack (`clearAndSetSemantics {}` / `hideFromAccessibility` (external)), clears `DemoBubble`'s nested `< 48.dp` decorative `OnboardingLips` click target from accessibility semantics, exposes a `>= 48.dp` `Pause`/`Play` button before the timed demo content for every user (stopping scene and Practice auto-advance and exposing `Back`/`Next`/`Practice`), keeps automatic pause under `AccessibilityManager.isTouchExplorationEnabled` and Reduce Motion, and saves `elapsed` and `manualPause` with `rememberSaveable`; (2) `OnboardingWelcomeStory.kt` enlarges carousel dot buttons to `>= 48.dp`, adds slide `contentDescription` + `selected` semantics while hiding `"●"`/`"○"` glyphs from accessibility (`clearAndSetSemantics {}` + updated `OnboardingBitmapHygieneDeviceTest` selector), pauses video auto-advance under `isTouchExplorationEnabled`, seeds `WelcomeVideoHost` with the restored slide `index`, and wraps controls in `FlowRow`; (3) `PolishStatusChip.kt` derives spoken `statusDescription` inside `polishStatusChip()` (`"Not active"` for `PolishMode.OFF`, `"Not ready"` for unconfigured cloud & neutral local, `"Needs setup"` for `RED`, `"Ready"` for `GREEN`), replaces `#5CC99A` with `brandReadyTextColor()` (`0xFF006B42` light -> 5.23:1 / `0xFF5CC99A` dark -> 7.53:1, updating `SettingsSearchDeviceTest.kt:200` to `EnviousWisprTheme`), adds non-color visual indicators plus merged `stateDescription`, and lets the monogram scale freely at 200% scale; (4) `AppNavigation.kt` removes duplicate `DestinationIcon` `contentDescription`, adapts bottom tabs to a 2x2 `NavigationBarItem` grid at narrow/200%-scale sizes and moves `topBarBadge` to a clean strip below `TopAppBar` so `"AI Polish"` never starves, applies `consumeWindowInsets(padding).imePadding()` on `AppScaffold` content, passes `decorative = true` to top-bar `MicrophoneGlyph`, adds `heading()` to drawer group titles, and gives the drawer version row a `>= 48.dp` target; (5) `SettingsComponents.kt` adds `heading()` to `SettingsGroup`, merges `ReadinessChip` semantics, adds `decorative: Boolean = false` to `MicrophoneGlyph`, and fixes `SettingsSliderRow` header crowding at 200% scale.

## 1. Problem

Verified in `accessibility-ui-audit.md` against `origin/main` (`1d96cc53`):
1. `OnboardingDemo.kt:441-489, 560-655` exposes ~50 non-interactive fake Gmail header, recipient, body, and QWERTY key `Text` nodes to TalkBack; `DemoBubble` (`OnboardingDemo.kt:248-260`) wraps `OnboardingLips` (`38–42.dp` `.clickable`) exposing a `< 48.dp` clickable node; `OnboardingDemo.kt:112-170` only offers pause/manual stepping under `onboardingReducedMotion()`, leaving Switch Access users and TalkBack users on the timed `onFinished()` path into Practice.
2. `OnboardingWelcomeStory.kt:331-336` restricts carousel dot `TextButton`s to `.width(34.dp)` (`< 48.dp`), emits unlabeled `"●"`/`"○"` glyphs, only checks `onboardingReducedMotion()` (`OnboardingWelcomeStory.kt:149`), and constructs `WelcomeVideoHost` starting at slide `0` (`OnboardingWelcomeStory.kt:308, 386`) instead of any restored slide index.
3. `PolishStatusChip.kt:105` hardcodes `WorkingGreen = Color(0xFF5CC99A)` (1.62:1 contrast on light `surfaceVariant` `#E8E2F5`); `polishStatusChip` (`PolishStatusChip.kt:58-72`) sets `PolishStatusKind.OFF + PolishStatusDot.NEUTRAL` for both `PolishMode.OFF` and unconfigured cloud without distinct spoken status; `PolishStatusBadge` (`PolishStatusChip.kt:122-166`) conveys status via dot color alone, clamps the monogram container to `.size(18.dp)` (clipping at 200% font scale), and uses `widthIn(max = 120.dp)` inside `TopAppBar.actions` (`AppNavigation.kt:228`), starving `"AI Polish"` on 320–360 dp phones and at 200% scale.
4. `AppNavigation.kt:390` sets `contentDescription = destination.label` on `DestinationIcon`, causing `NavigationBarItem` (`AppNavigation.kt:249`) to read `"History, History"`; `AppNavigation.kt:253` squeezes 4 tabs in one row so `"Transcription"` / `"Dictionary"` wrap mid-word at 200% scale; `AppNavigation.kt:283` passes `Modifier.padding(padding)` without `imePadding()`, letting IME cover lower inputs under `SettingsActivity`'s `enableEdgeToEdge()`; `AppNavigation.kt:348` omits `heading()` on `SettingsPageGroup` headers; `AppNavigation.kt:238` inherits `"Microphone"` inside `"Start dictation"`; `AppNavigation.kt:372-378` gives `"Version ..."` a ~16–20 dp clickable height (`< 48.dp`).
5. `SettingsComponents.kt:95` omits `heading()` on `SettingsGroup`; `SettingsComponents.kt:301-318` leaves `ReadinessChip` unmerged (exposing a standalone `10.dp` `StatusDot` stop); `SettingsComponents.kt:272` always emits `"Microphone"` on `MicrophoneGlyph`; `SettingsComponents.kt:149-163` leaves `SettingsSliderRow` left `Text` unweighted.

## 2. Goals & non-goals

### 2.1 Goals
1. Zero fake Gmail, QWERTY keyboard, `BubbleScene` look-pill, or `AppsScene` filler nodes are important or visible to TalkBack in `OnboardingDemo.kt`; `DemoBubble` exposes no `< 48.dp` clickable accessibility node; a `>= 48.dp` `Pause`/`Play` button sits before the timed demo content for all users (stopping scene and Practice auto-advance and exposing `Back`/`Next`/`Practice`), while TalkBack (`isTouchExplorationEnabled`) and Reduce Motion auto-pause immediately.
2. `OnboardingWelcomeStory.kt` carousel dot buttons measure `>= 48.dp` in both dimensions, announce `"Slide X of 4: <title>"` + `selected` state (with `"●"`/`"○"` hidden from accessibility via `clearAndSetSemantics {}`), pause video auto-advance when `isTouchExplorationEnabled` is true, and seed `WelcomeVideoHost` with the restored slide index across recreation.
3. `polishStatusChip()` distinguishes `"Not active"` (`PolishMode.OFF`), `"Not ready"` (unconfigured cloud & neutral local), `"Needs setup"` (`RED`), and `"Ready"` (`GREEN`); `PolishStatusBadge` uses `brandReadyTextColor()` (`5.23:1` light / `7.53:1` dark), renders non-color visual indicators plus merged `stateDescription`, scales its monogram at 200% font scale without clipping, and never starves `"AI Polish"` in `AppScaffold`.
4. `AppScaffold` speaks each bottom tab label once (no `"History, History"`), keeps all 4 tab labels readable without mid-word breaks at 200% font scale on 320–360 dp widths, applies `consumeWindowInsets(padding).imePadding()` to `content`, marks drawer group headers as `heading()`, suppresses `"Microphone"` inside `"Start dictation"`, and expands the drawer version tap target to `>= 48.dp`.
5. `SettingsGroup` sets `heading()`, `ReadinessChip` merges descendants into one focus stop, `MicrophoneGlyph` supports `decorative: Boolean = false`, and `SettingsSliderRow` avoids title/value collision at 200% scale.

### 2.2 Non-goals
- Do NOT touch `SettingsActivity.kt`, `AndroidManifest.xml`, `SettingsPages.kt`, `DictionaryScreen.kt`, `HistoryScreen.kt`, `PolishScreen.kt`, `PolishCloudRungs.kt`, `BubbleViews.kt`, `RecordingAccessibilityOverlay.kt`, `OnboardingLips.kt`, `AccessibilityGuideActivity.kt`, or `EnviousWisprTheme.kt` (owned by parallel PRs / out of exclusive file ownership).
- Out-of-scope audit items (`A11Y-P0-1..3`, `A11Y-P1-2..5`, `A11Y-P1-7`, `A11Y-P1-10`, `A11Y-P1-12`, `A11Y-P2-6`, `A11Y-P2-8`, `AccessibilityGuideActivity.kt` under `A11Y-P1-9`, `AndroidManifest.xml` `adjustResize` (external) under `A11Y-P1-11`) are excluded to maintain zero overlap with sibling sprint PRs.

## 2.5 Grounding brief — MANDATORY before §3

### 1. Trace producer -> owner -> consumer, end to end

Command run: `grep -rnE "OnboardingDemo|OnboardingWelcomeStory|PolishStatusChip|PolishStatusBadge|AppNavigation|AppScaffold|DestinationIcon|SettingsComponents|SettingsGroup|ReadinessChip|StatusDot|WorkingGreen|DemoBubble|GmailCard|GmailKeyboard" app/src/`
Command run: `grep -rnE "isTouchExplorationEnabled|AccessibilityManager|AppShellNavigationTest" app/src/`

- **Demo & Welcome Story:** `OnboardingScreen.kt:148` calls `OnboardingDemo(model.iconWall, wallVersion, look, demoPalette, ...)`, and `OnboardingScreen.kt:157` calls `OnboardingWelcomeStory(surface, foreground, muted, accent)`. `OnboardingDemo.kt:112` and `OnboardingWelcomeStory.kt:149` read `onboardingReducedMotion()` (`OnboardingLips.kt:50`), and `OnboardingWelcomeStory.kt:157` reads `isReducedMotionEnabled(context)` (`OnboardingLips.kt:43`) synchronously for `ON_START`/`ON_STOP`/button updates via `WelcomeVideoHost`.
- **Top-bar Status Badge:** `AppShell.kt:192` passes `{ PolishStatusBadge(polishStatusChip(providerSettings, activePolishState)) }` as `topBarBadge` into `AppScaffold` (`AppNavigation.kt:164`), which invokes `topBarBadge?.invoke()` inside `TopAppBar` `actions` (`AppNavigation.kt:228`).
- **Bottom Navigation, Drawer & Content Insets:** `AppShell.kt:171` hosts `ModalNavigationDrawer` with `SettingsDrawerSheet` (`AppNavigation.kt:282`) and `AppScaffold` (`AppNavigation.kt:164`), passing `AppScaffold`'s `contentModifier` (`AppNavigation.kt:280`) straight to `AnimatedContent(modifier = contentModifier)` (`AppShell.kt:200`), which bounds every tab and settings page (`HistoryScreen`, `DictionaryScreen`, `TranscriptionScreen`, `PolishScreen`, and `ScreenContainer`).
- **Shared Settings Components:** `SettingsGroup` (`SettingsComponents.kt:95`), `SettingsSliderRow` (`SettingsComponents.kt:138`), `MicrophoneGlyph` (`SettingsComponents.kt:272`), `ReadinessChip` (`SettingsComponents.kt:301`), and `StatusDot` (`SettingsComponents.kt:338`) are consumed by `SettingsPages.kt`, `TranscriptionScreen.kt`, `MicrophonePage.kt`, `SoundsPage.kt`, `MemoryAndProcessingPage.kt`, `StoragePage.kt`, `DeveloperPage.kt`, `BubbleWhereItAppears.kt`, `SpeechEngineCard.kt`, `OnboardingPermissionIcon.kt`, and `AppNavigation.kt`.

### 2. Find the existing authority before proposing one

- **Reduce-motion observation pattern:** `OnboardingLips.kt:43-65` (`isReducedMotionEnabled`, `onboardingReducedMotion`, `LocalReducedMotionOverride`) is the existing pattern for live-observing system accessibility/motion state with a `CompositionLocal` (external) test override. Because `OnboardingLips.kt` is outside exclusive file ownership, `OnboardingDemo.kt` will host the parallel `isTouchExplorationEnabled`, `onboardingTouchExplorationEnabled`, and `LocalTouchExplorationOverride` authority shared with `OnboardingWelcomeStory.kt`.
- **Accessible brand colors:** `EnviousWisprTheme.kt:279-281, 344, 353-357` (`LocalBrandGreen`, `brandReadyTextColor()`) explicitly guard against calling theme tokens outside `EnviousWisprTheme` rather than using silent plausible-value fallbacks. `PolishStatusBadge` will call `brandReadyTextColor()` directly, and `SettingsSearchDeviceTest.kt:200` will wrap its 360 dp badge test in `EnviousWisprTheme` instead of `MaterialTheme`.
- **Accessibility hiding in Compose UI 1.10.4 (`androidx.compose:compose-bom:2026.02.01`):** Inspected `SemanticsOwnerKt` (external) and `AndroidComposeViewAccessibilityDelegateCompat` (external) bytecode in `ui-android/1.10.4/ui.aar`: `hideFromAccessibility` (external) (replacing deprecated `invisibleToUser` (external)) sets `isHidden` (external) -> `setImportantForAccessibility(false)` and `setVisibleToUser(false)` for TalkBack while keeping `SemanticsNode` (external) present in `SemanticsOwner` (external) for existing `ComposeTestRule` (external) `onNodeWithTag` / `onNodeWithText` matchers (`OnboardingBitmapHygieneDeviceTest.kt:113-116, 1624, 1637`, `WhatsNewBadgeAndReduceMotionDeviceTest.kt:118`). `clearAndSetSemantics {}` removes the subtree from `getReplacedChildren$ui` completely.

### 3. Read prior attempts and live direction

- `MockupStyleTest.kt:116-129` verifies `StatusPill` contains `StatusDot(ready = ready, decorative = true)` and `brandReadyTextColor()`, and `AutoPasteWiringTest.kt:388-425` inspects `SettingsComponents.kt` and `SettingsPages.kt` for `StatusDot` and `AutoPasteAvailability` arms. Neither forbids `mergeDescendants = true` on `ReadinessChip` or `heading()` on `SettingsGroup`.
- `AppNavigationShapeTest.kt:16-30` pins `SettingsPageGroup.entries.forEach { group ->` and `SettingsPage.entries.filter { it.group == group && it.visible(developerUnlocked) && it.inDrawer }` verbatim in `AppNavigation.kt`.
- `OnboardingDemoScriptTest.kt:38-49` asserts exact lines in `OnboardingDemo.kt` (`MAX_FRAME_SECONDS`, `GMAIL_MIN_HEIGHT`, `keyboardHeight`, `wrapContentSize`, `requiredSize`).
- `OnboardingBitmapHygieneTest.kt:549-585` asserts exact structural tokens in `OnboardingDemo.kt` (`iconWall.snapshot()`) and `OnboardingWelcomeStory.kt` (`ClearablePosterHolder`, `manualPauseRef`, `foregroundGeneration`, etc.).
- `WhatsNewBadgeAndReduceMotionDeviceTest.kt:94-187` asserts `DemoScript.TAP_EMAIL`, `"Works in compatible apps with a text box."`, `"Pause"`, `"Play"`, and `"New release notes"` `stateDescription`.
- `OnboardingBitmapHygieneDeviceTest.kt:1031` clicks `compose.onAllNodesWithText("○")[0]` on `OnboardingWelcomeStoryContent` (which we update to `"Slide 2 of 4: Offline. Still ready."` so the decorative dot can clear text semantics).
- `SettingsSearchDeviceTest.kt:200-225` mounts `AppScaffold` + `PolishStatusBadge` at `360.dp` width and asserts `"AI Polish"` and `"Start dictation"` are displayed (which we update from `MaterialTheme` to `EnviousWisprTheme`).
- `OnboardingLayoutDeviceTest.kt:49-51` sets `SOFT_INPUT_ADJUST_RESIZE` on its `ComponentActivity` fixture; `AndroidManifest.xml:54-63` lacks `adjustResize` (external) on `SettingsActivity` (`SettingsActivity.kt:109-111` calls `enableEdgeToEdge()`).

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

- **Synchronous `ON_START`/`ON_STOP` & `Reduce Motion` races in `OnboardingWelcomeStoryContent`:** `OnboardingBitmapHygieneDeviceTest.kt:1270-1435` verifies that `host.animate` tracks Reduce Motion ONLY (`!liveReduced`), that `ON_START` reads live system settings before Compose recomposes, and that tapping `Play`/`Pause` mid-toggle preserves explicit user intent (`manualPauseRef`). Therefore `syncLiveReducedState` must track `liveAutoPaused = liveReduced || liveTouchExploration` separately from `host.animate = !liveReduced`.
- **Welcome slide restoration across activity recreation (`WelcomeVideoHost`):** `WelcomeVideoHost` starts with `index = 0` (`OnboardingWelcomeStory.kt:308, 386`) and emits `onScene(index)` back into Compose when `updatePlayback` starts a clip. Seeding `WelcomeVideoHost(..., initialIndex = index)` before its first `updatePlayback(...)` keeps the restored slide index intact when tapping `Play` after recreation.
- **`clearAndSetSemantics {}` vs `hideFromAccessibility` (external) on existing test selectors:** Putting `clearAndSetSemantics {}` on `AppsScene`'s parent `Box` or `TAP_EMAIL` would break `OnboardingBitmapHygieneDeviceTest` (`onNodeWithTag`, `"99+ apps. One button."`) and `WhatsNewBadgeAndReduceMotionDeviceTest` (`TAP_EMAIL`). Using `clearAndSetSemantics {}` on untested decorative chrome (`GmailBar`, `GmailRow`, `GmailKeyboard`, `DemoBubble`, `DemoPill`, `BubbleScene` pills, `AppsScene` `"ANY TEXT BOX"`/`"Start here"`, `YoursScene` fading `GmailScene`) and `hideFromAccessibility` (external) on `TAP_EMAIL`/`HOLD_EMAIL` & `AppsScene` test-tagged nodes hides every decorative node from TalkBack (`isImportantForAccessibility == false`, `isVisibleToUser == false`) while keeping existing test matchers intact.
- **`Scaffold` `consumeWindowInsets` (external) & manifest `adjustResize` boundary:** `AppScaffold` passes `padding` (including `NavigationBar` + `navigationBars` height) to `content`. Chaining `Modifier.padding(padding).consumeWindowInsets(padding).imePadding()` prevents double-padding above the keyboard, while packaged `SettingsActivity` IME delivery still depends on the sibling `AndroidManifest.xml` `adjustResize` (external) change outside this PR's ownership.

### 5. Prove the high-risk premises

- **Measured WCAG 2.1 contrast ratios on `EnviousLightColors` (`surfaceVariant = #E8E2F5`) and `EnviousDarkColors` (`surfaceVariant = #282232`):**
  - Light `0xFF006B42` (`brandReadyTextColor()`): **5.23:1** (clears both 4.5:1 and 3.0:1).
  - Light `0xFFB41340` (`error`): **5.35:1**.
  - Light `0xFF856E98` (`outline`): **3.55:1** (>= 3.0:1 non-text UI indicator).
  - Dark `0xFF5CC99A` (`brandReadyTextColor()`): **7.53:1**.
  - Dark `0xFFFF6E84` (`error`): **5.73:1**.
  - Dark `0xFF846C96` (`outline`): **3.35:1** (>= 3.0:1 non-text UI indicator).
- **Verified `NavigationBarItem` & `AppBar` (external) behavior in `material3-android/1.4.0/material3.aar`:** `DefaultNavigationBarOverride` (external) uses `defaultMinSize` (external) (`minHeight = NavigationBarHeight`, `80.dp`), while `NavigationBarItem` sizes vertically to its icon + wrapped label with no hard `maxHeight` clamp; placing 4 tabs in 2 rows of 2 `NavigationBarItem`s inside a `NavigationBarDefaults` (external)-styled `Surface` gives `160–205.dp` per tab on `320–411.dp` widths so `"Transcription"` fits cleanly at 200% scale.

## 3. Design

1. **`OnboardingDemo.kt`:**
   - Add shared TalkBack observer (`LocalTouchExplorationOverride`, `isTouchExplorationEnabled`, `onboardingTouchExplorationEnabled`) using `AccessibilityManager.TouchExplorationStateChangeListener` (external) inside `DisposableEffect`, returning `LocalTouchExplorationOverride.current` when non-null.
   - Compute `val autoPaused = reduced || touchExploration`; track `var manualPause by rememberSaveable { mutableStateOf<Boolean?>(null) }` and reset `manualPause = null` via `newlyEnabledAccessibilityPause` whenever `reduced` or `touchExploration` transitions `false -> true` unless `manualPause == true`; `val paused = manualPause ?: autoPaused`. Save `elapsed` with `rememberSaveable`; if `elapsed >= DemoScript.total` when tapping `Play`, reset `elapsed = 0f` before playing.
   - In `LaunchedEffect(paused)`: when `paused` is true, snap `elapsed = DemoScript.staticStepFor(elapsed)` and `return@LaunchedEffect` (never calling `onFinished()` automatically); when `paused` is false, run the frame loop to `DemoScript.total` then call `onFinished()`.
   - Place a top header `Row` **before** `DemoCaption` and the timed scene `Box`: `DemoProgress(moment.scene, palette)` on the left and a `>= 48.dp` `TextButton` (`if (paused) "Play" else "Pause"`) on the right so Switch Access / keyboard / pointer users reach `Pause` before any timed content runs. Keep `FlowRow` at the bottom with `>= 48.dp` buttons: `Back` and `Next`/`Practice` whenever `paused` is true, plus `Skip to practice`.
   - Hide all decorative scene nodes from TalkBack:
     - `DemoBubble`: add `.clearAndSetSemantics {}` on its `56.dp` `Box` (removes nested `< 48.dp` `OnboardingLips` `.clickable` and `"EnviousWispr lips"` node from Android accessibility).
     - `DemoProgress`: `.clearAndSetSemantics { contentDescription = "Scene ${scene.ordinal + 1} of ${DemoScene.entries.size}" }`.
     - `AppsScene`: `.semantics { hideFromAccessibility() }` on `Canvas`, badge `Box`, `"99+ apps. One button."` `Text`, and overlay card `Box`; `.clearAndSetSemantics {}` on the `"ANY TEXT BOX"` / `"Start here"` `Column`.
     - `BubbleScene`: `.clearAndSetSemantics {}` on the `"Smoke"` / `"Clear"` / `"Bare"` pills `Row`.
     - `GmailBar`, `GmailRow`, `GmailKeyboard`, `DemoPill`, and `YoursScene`'s fading `GmailScene`: `.clearAndSetSemantics {}`.
     - `GmailCard` email body `Text`: `.semantics { hideFromAccessibility() }` (preserving `WhatsNewBadgeAndReduceMotionDeviceTest`'s `onNodeWithText(DemoScript.TAP_EMAIL)` while hiding from TalkBack).

2. **`OnboardingWelcomeStory.kt`:**
   - Observe `touchExploration = onboardingTouchExplorationEnabled()` and track `overrideTouchExplorationRef` + `lastReducedRef`/`lastTouchExplorationRef` alongside `reduced` in `syncLiveReducedState`, resetting any prior `Play` override via `newlyEnabledAccessibilityPause` so turning on either Reduce Motion or TalkBack pauses video auto-advance immediately (`paused = manualPause ?: (reduced || touchExploration)`) while `host.animate` stays `!liveReduced` and explicit `Pause` overrides survive cleanly.
   - Store `index` with `rememberSaveable`, and pass `initialIndex = index` to `WelcomeVideoHost` (`internal var index = initialIndex.coerceIn(0, welcomeScenes.lastIndex)`) inside `AndroidView(factory = ...)` so activity recreation never resets the host back to slide 0 on `Play`.
   - Replace `Row` + `.width(34.dp)` dot buttons with `FlowRow` + `Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics { contentDescription = "Slide ${scene + 1} of ${welcomeScenes.size}: ${welcomeScenes[scene].title}"; selected = index == scene }`, put `Modifier.clearAndSetSemantics {}` on `"●"`/`"○"` `Text` (updating `OnboardingBitmapHygieneDeviceTest.kt:1031` to tap `"Slide 2 of 4: Offline. Still ready."`), and give `"Pause"`/`"Play"` `heightIn(min = 48.dp)`.

3. **`PolishStatusChip.kt`:**
   - Add `val statusDescription: String = dot.defaultStatusDescription()` (`statusDescription`) on `PolishStatusChip`, computed inside `polishStatusChip(settings, s1State)` at the exact branch deciding `dot` and `label`: `PolishMode.OFF -> "Not active"`; `PolishMode.PROVIDER && !settings.configured -> "Not ready"`; `PolishMode.OFFLINE_S1` neutral states -> `"Not ready"`; `RED -> "Needs setup"`; `GREEN -> "Ready"`.
   - Resolve `GREEN` color directly from `brandReadyTextColor()` (`0xFF006B42` light -> 5.23:1 / `0xFF5CC99A` dark -> 7.53:1; deleting `WorkingGreen` (removed)), and update `SettingsSearchDeviceTest.kt:200` to wrap `AppScaffold` + `PolishStatusBadge` in `EnviousWisprTheme`.
   - Render a non-color-only `Canvas` indicator (`GREEN`: solid `8.dp` circle; `RED`: `12.dp` `error` circle with `onError` `!` glyph; `NEUTRAL`: `8.dp` `1.5.dp`-stroke ring) with `clearAndSetSemantics {}`.
   - Allow monogram `Box` to scale cleanly via `.defaultMinSize(minWidth = 18.dp, minHeight = 18.dp).padding(horizontal = 4.dp, vertical = 1.dp)` and `.clearAndSetSemantics {}`.
   - Accept optional `modifier: Modifier = Modifier` and use `Modifier.weight(1f, fill = false)` with adaptive `widthIn(max = ...)` on `PolishStatusBadge` and `Modifier.semantics(mergeDescendants = true) { stateDescription = chip.statusDescription }`.

4. **`AppNavigation.kt`:**
   - Remove `.semantics { contentDescription = destination.label }` from `DestinationIcon`.
   - Wrap `topBar` in `BoxWithConstraints`: when `page == null && topBarBadge != null` and `(maxWidth < 380.dp || LocalDensity.current.fontScale >= 1.3f)`, render `topBarBadge` in an end-aligned strip inside a `Column` directly beneath `TopAppBar` instead of inside `TopAppBar.actions`, preventing `"AI Polish"` title starvation; otherwise keep `topBarBadge` inline in `actions`.
   - Wrap `bottomBar` in `BoxWithConstraints`: when `maxWidth < 360.dp || LocalDensity.current.fontScale >= 1.35f`, render the 4 `NavigationBarItem`s as a 2x2 grid (2 rows of 2 items) inside a `NavigationBarDefaults` (external)-styled `Surface` with `windowInsetsPadding(NavigationBarDefaults.windowInsets).selectableGroup()`, and set `maxLines = 2, softWrap = true, textAlign = TextAlign.Center` on tab labels in both layouts so `"Transcription"` / `"Dictionary"` never break mid-word or clip at 200% scale.
   - Pass `Modifier.padding(padding).consumeWindowInsets(padding).imePadding()` to `AppScaffold`'s `content`.
   - Pass `decorative = true` to `MicrophoneGlyph` inside `"Start dictation"`.
   - Add `Modifier.semantics { heading() }` to `SettingsPageGroup` headers in `SettingsDrawerSheet`.
   - Replace bare `Text.clickable` on `"Version ${BuildConfig.VERSION_NAME}"` with a `>= 48.dp`-tall clickable container (`heightIn(min = 48.dp)`).

5. **`SettingsComponents.kt`:**
   - Add `Modifier.semantics { heading() }` to `SettingsGroup` header `Text`.
   - Add `Modifier.semantics(mergeDescendants = true) {}` on `ReadinessChip`'s `Surface`.
   - Add `decorative: Boolean = false` to `MicrophoneGlyph` so callers already labeling their button (`"Start dictation"`) omit the redundant `"Microphone"` description while existing callers remain unchanged.
   - Give `SettingsSliderRow`'s title `Text` `Modifier.weight(1f)` and `spacedBy(12.dp)` so title and value never overlap at 200% scale.

## 4. MANDATORY — contract deltas

- `OnboardingDemo`: adds optional `LocalTouchExplorationOverride` / `onboardingTouchExplorationEnabled` consumption, user `Pause`/`Play` toggle before timed scenes, `rememberSaveable` for `elapsed` and `manualPause`, and decorative TalkBack hiding while preserving `testTag` / `TAP_EMAIL` selectors.
- `OnboardingWelcomeStoryContent` & `WelcomeVideoHost`: `syncLiveReducedState` combines `liveReduced || liveTouchExploration` for `effectivePaused` while keeping `host.animate = !liveReduced`; `WelcomeVideoHost` takes `initialIndex: Int = 0`; carousel dot buttons expose `>= 48.dp` touch bounds, slide `contentDescription`, and `selected` state with decorative dot text cleared from semantics.
- `PolishStatusChip` & `PolishStatusBadge(chip: PolishStatusChip, modifier: Modifier = Modifier)`: adds `val statusDescription: String = dot.defaultStatusDescription()` populated inside `polishStatusChip()`, removes `WorkingGreen` (removed) in favor of `brandReadyTextColor()` (requiring `EnviousWisprTheme` as `EnviousWisprTheme.kt` specifies), and exposes `stateDescription = chip.statusDescription`.
- `MicrophoneGlyph(modifier: Modifier, color: Color = Color.Unspecified, decorative: Boolean = false)`: adds defaulted `decorative` parameter.
- `AppScaffold` / `SettingsDrawerSheet` / `SettingsGroup` / `ReadinessChip` / `SettingsSliderRow`: existing Kotlin signatures unchanged; semantics, adaptive layout, and inset modifiers upgraded.

## 5. MANDATORY — end-to-end state and lifecycle audit

- **Every Pause / TalkBack / Reduce Motion state transition in `OnboardingDemo`:**
  1. `reduced=false, touchExploration=false, manualPause=null` -> auto-advances; `Pause` shown before timed scenes; tapping `Pause` sets `manualPause=true`, settles current beat, stops `onFinished()` auto-advance, and reveals `Back`/`Next`/`Practice`.
  2. `reduced=false, touchExploration=true, manualPause=null` -> paused immediately (`Play` shown); manual stepping (`Back`/`Next`/`Practice`) active; tapping `Play` plays from `elapsed` (resetting to `0f` if at `DemoScript.total`).
  3. `reduced=true` -> existing Reduce Motion behavior unchanged (`Play`, `Back`, `Next`, `Practice`).
  4. Live toggle `autoPaused: false -> true` -> `manualPause` clears unless already `true`.
  5. Rotation -> `elapsed` and `manualPause` survive via `rememberSaveable`.
- **Every TalkBack / Reduce Motion / recreation transition in `OnboardingWelcomeStory`:**
  1. `reduced=false, touchExploration=true` -> paused immediately (`host.animate` stays `true`); tapping `Play` explicitly plays video.
  2. Select slide 2 -> rotate / recreate -> `rememberSaveable` restores `index = 1`, `WelcomeVideoHost(initialIndex = 1)` initializes at `1`, and tapping `Play` plays slide 2 without snapping back to slide 1.
- **Every `PolishStatusChip` dot × theme matrix cell:**
  - `PolishMode.OFF` -> `NEUTRAL`, `statusDescription = "Not active"`, hollow ring (`outline`, 3.55:1 / 3.35:1).
  - `PolishMode.PROVIDER && !configured` -> `NEUTRAL`, `statusDescription = "Not ready"`, hollow ring.
  - `PolishMode.OFFLINE_S1` (`NOT_READY`/`UNKNOWN`) -> `NEUTRAL`, `statusDescription = "Not ready"`, hollow ring.
  - `RED` (`BROKEN` local or cloud missing key) -> `RED`, `statusDescription = "Needs setup"`, `!` badge (`error`, 5.35:1 / 5.73:1).
  - `GREEN` (`READY` local or configured cloud) -> `GREEN`, `statusDescription = "Ready"`, solid circle (`brandReadyTextColor()`, 5.23:1 / 7.53:1).
- **Closed-world enumerations checked:** `DemoScene.entries`, `PolishStatusDot.entries`, `PolishStatusKind.entries`, `PolishMode.entries`, `AppDestination.entries`, `SettingsPageGroup.entries`. Enumerated, zero unhandled members (`check-visibility.py` Rule B clean).

## 6. MANDATORY — downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| `OnboardingDemo` semantics, `Pause` & touch exploration | `OnboardingScreen.kt:148`, `WhatsNewBadgeAndReduceMotionDeviceTest.kt:106`, `OnboardingBitmapHygieneDeviceTest.kt:448` | Exposes fake Gmail/keyboard to TalkBack; ignores Switch Access & `isTouchExplorationEnabled` | Hides decorative nodes from TalkBack; exposes `Pause` before timed content for all users; pauses under TalkBack & Reduce Motion; keeps existing selectors green | Extend `WhatsNewBadgeAndReduceMotionDeviceTest` | `WhatsNewBadgeAndReduceMotionDeviceTest` + `OnboardingBitmapHygieneDeviceTest` |
| `OnboardingWelcomeStory` dot targets, pause & host `initialIndex` | `OnboardingScreen.kt:157`, `WhatsNewBadgeAndReduceMotionDeviceTest.kt:134`, `OnboardingBitmapHygieneDeviceTest.kt:786, 1031` | `34.dp` `"●"`/`"○"` dots; ignores `isTouchExplorationEnabled`; recreated host starts at 0 | `>= 48.dp` targets with slide descriptions + `selected`; clears dot text semantics; pauses under TalkBack; `WelcomeVideoHost` seeded with restored index | Update `OnboardingBitmapHygieneDeviceTest.kt:1031` selector + extend `WhatsNewBadgeAndReduceMotionDeviceTest` | `OnboardingBitmapHygieneDeviceTest` + `WhatsNewBadgeAndReduceMotionDeviceTest` |
| `PolishStatusChip` / `PolishStatusBadge` | `AppShell.kt:192`, `SettingsSearchDeviceTest.kt:200`, `PolishStatusChipTest.kt` | `1.62:1` light green dot; `OFF` and unconfigured cloud share semantics; clipped `18.dp` monogram | `5.23:1` light green via `brandReadyTextColor()`; distinct `"Not active"` vs `"Not ready"` vs `"Needs setup"` vs `"Ready"`; scalable monogram | Update `SettingsSearchDeviceTest.kt:200` to `EnviousWisprTheme` + extend tests | `PolishStatusChipTest` + `SettingsSearchDeviceTest` |
| `AppScaffold` nav, badge placement, IME | `AppShell.kt:171`, `AppShellNavigationTest.kt`, `SettingsSearchDeviceTest.kt:81` | Doubled tab labels, mid-word wrap at 200%, starved `"AI Polish"`, no `imePadding()`, `< 48.dp` version tap, unheaded drawer groups | Single tab labels, 2x2 grid at narrow/200%, badge strip when needed, `consumeWindowInsets.imePadding`, `>= 48.dp` version target, drawer `heading()` | Extend `WhatsNewBadgeAndReduceMotionDeviceTest` + `SettingsSearchDeviceTest` | `AppNavigationShapeTest` + `AppShellNavigationTest` + `WhatsNewBadgeAndReduceMotionDeviceTest` + `SettingsSearchDeviceTest` |
| `SettingsComponents` headings & chips | `SettingsPages.kt:540`, `TranscriptionScreen.kt:109`, `OnboardingPermissionIcon.kt:20` | Unheaded `SettingsGroup`, unmerged `ReadinessChip`, unweighted slider header | `SettingsGroup` `heading()`, merged `ReadinessChip`, weighted `SettingsSliderRow`, `decorative` flag on `MicrophoneGlyph` | `AppNavigation.kt` passes `decorative = true`; extend `WhatsNewBadgeAndReduceMotionDeviceTest` | `MockupStyleTest` + `AutoPasteWiringTest` + `WhatsNewBadgeAndReduceMotionDeviceTest` |

## 7. MANDATORY — failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| `AccessibilityManager` system service unavailable in test/stub environment | `isTouchExplorationEnabled` | `OnboardingDemo`, `OnboardingWelcomeStoryContent` | Defaults cleanly to `false` (no crash) | None | Live listener when service present |
| `PolishStatusBadge` mounted outside `EnviousWisprTheme` | `EnviousWisprTheme.kt:279` (`LocalBrandGreen`) | Production `AppShell` uses `EnviousWisprTheme`; test fixture updated to `EnviousWisprTheme` | Fails loudly during development instead of silently rendering an uncalibrated color | None | N/A |
| `TopAppBar` width `< 380.dp` or `fontScale >= 1.3f` | `AppScaffold` `topBar` `BoxWithConstraints` | `AppShell.kt:192` | `"AI Polish"` stays unstarved in `TopAppBar`; badge sits cleanly below it | None | Automatic recomposition |
| Bottom `NavigationBar` width `< 360.dp` or `fontScale >= 1.35f` | `AppScaffold` `bottomBar` `BoxWithConstraints` | `AppShell.kt:171` | 4 tabs arrange into 2x2 `NavigationBarItem` rows with readable labels | Selected tab preserved | Automatic recomposition |

## 8. MANDATORY — caller-visible signals audit

- `PolishStatusChip.statusDescription` (`stateDescription` on `PolishStatusBadge`): `"Not active"` (`PolishMode.OFF`), `"Not ready"` (`Cloud, not set up` and local neutral states), `"Needs setup"` (`RED`), `"Ready"` (`GREEN`). Non-color visual cues mirror these three indicator states.
- `OnboardingWelcomeStoryContent` dot `TextButton`: `contentDescription = "Slide ${scene + 1} of ${welcomeScenes.size}: ${welcomeScenes[scene].title}"`, `selected = index == scene`.
- `OnboardingDemo` `DemoProgress`: `contentDescription = "Scene ${scene.ordinal + 1} of ${DemoScene.entries.size}"`.
- `SettingsGroup` and drawer `SettingsPageGroup` headers: `heading()`.
- `ReadinessChip`: `mergeDescendants = true` merges `StatusDot` label + chip title into one stop.

## 9. MANDATORY — fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| `AccessibilityManager` null | `false` | `context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true` | Touch exploration cannot be active if system accessibility manager is absent | Non-null `AccessibilityManager` | Fall back to `false` | `OnboardingDemo`, `OnboardingWelcomeStory` |

## 10. File-by-file changes

- `app/src/main/java/com/envi/wispr/ui/OnboardingDemo.kt` — `isTouchExplorationEnabled`, `onboardingTouchExplorationEnabled`, `LocalTouchExplorationOverride`, `manualPause` + `Pause`/`Play` button before timed scenes, `rememberSaveable` on `elapsed`/`manualPause`, `FlowRow` `48.dp` stepping buttons, `clearAndSetSemantics {}` on `DemoBubble`, `DemoPill`, `GmailBar`, `GmailRow`, `GmailKeyboard`, `BubbleScene` pills, `AppsScene` filler labels, `YoursScene` fading `GmailScene`, and `hideFromAccessibility` (external) on `TAP_EMAIL`/`HOLD_EMAIL` & `AppsScene` test-tagged nodes.
- `app/src/main/java/com/envi/wispr/ui/OnboardingWelcomeStory.kt` — `onboardingTouchExplorationEnabled` integration into `syncLiveReducedState` and playback state, `rememberSaveable` on `index` + `WelcomeVideoHost(..., initialIndex = index)`, `FlowRow` with `>= 48.dp` dot buttons (`sizeIn(minWidth = 48.dp, minHeight = 48.dp)`), slide `contentDescription` + `selected`, `clearAndSetSemantics {}` on `"●"`/`"○"`, and `heightIn(min = 48.dp)` on `"Pause"`/`"Play"`.
- `app/src/main/java/com/envi/wispr/ui/PolishStatusChip.kt` — `statusDescription` on `PolishStatusChip` computed per branch in `polishStatusChip()`, accessible green via `brandReadyTextColor()`, non-color shape indicator, scalable monogram `Box`, merged badge semantics, optional `modifier` + `weight(1f, fill = false)` layout.
- `app/src/main/java/com/envi/wispr/ui/AppNavigation.kt` — remove `contentDescription` from `DestinationIcon`, adaptive 2x2 `NavigationBarItem` layout at narrow/high-font-scale sizes, adaptive `topBarBadge` row below `TopAppBar` when narrow/high-font-scale, `consumeWindowInsets(padding).imePadding()` on `AppScaffold` content, `decorative = true` on `MicrophoneGlyph`, `heading()` on drawer group headings, `>= 48.dp` clickable box on drawer version row.
- `app/src/main/java/com/envi/wispr/ui/SettingsComponents.kt` — `heading()` on `SettingsGroup`, `mergeDescendants = true` on `ReadinessChip`, `decorative: Boolean = false` on `MicrophoneGlyph`, `Modifier.weight(1f)` + `spacedBy(12.dp)` on `SettingsSliderRow` header row.
- `app/src/test/java/com/envi/wispr/ui/PolishStatusChipTest.kt` — assert exact `statusDescription` for `"Not active"` (`PolishMode.OFF`), `"Not ready"` (unconfigured cloud + neutral local), `"Needs setup"` (`RED`), and `"Ready"` (`GREEN`), plus light/dark contrast verification.
- `app/src/androidTest/java/com/envi/wispr/ui/WhatsNewBadgeAndReduceMotionDeviceTest.kt` — extend with `OnboardingDemo` `Pause`/`Play` before timed content (verifying a Switch Access / unpaused path can pause and step to Practice without auto-advance), TalkBack `LocalTouchExplorationOverride` auto-pause & fake-node hiding (`DemoBubble`, fake Gmail/QWERTY nodes), `OnboardingWelcomeStory` TalkBack auto-pause + `>= 48.dp` dot bounds + slide `contentDescription`/`selected`, `AppScaffold` single tab labels + 2x2 tab bar at `200%` scale + `SettingsDrawerSheet` `heading()` & `>= 48.dp` version target, and `SettingsComponents` `SettingsGroup` `heading()` + merged `ReadinessChip`.
- `app/src/androidTest/java/com/envi/wispr/ui/SettingsSearchDeviceTest.kt` — switch `narrow360dpTopBarShowsNavigationActions` to `EnviousWisprTheme` and extend with 200%-font-scale `PolishStatusBadge` monogram non-clipping, `"AI Polish"` non-starvation, `stateDescription`, and `AppScaffold` `imePadding()` clearance under `SOFT_INPUT_ADJUST_RESIZE`.
- `app/src/androidTest/java/com/envi/wispr/ui/OnboardingBitmapHygieneDeviceTest.kt` — update `line 1031` dot tap to accessible name (`"Slide 2 of 4: Offline. Still ready."`), verify `>= 48.dp` dot bounds and zero raw `"●"`/`"○"` semantics, and verify restored slide 2 survives activity recreation into `WelcomeVideoHost` when tapping `Play`.

## 11. Testing

1. **Class of every new test:**
   - `PolishStatusChipTest` additions: **Product Outcome** ("when this fails, the user sees an unlabeled color-only badge or conflated `'Not active'` status on unconfigured cloud in the AI Polish app bar").
   - Extensions in `WhatsNewBadgeAndReduceMotionDeviceTest`, `SettingsSearchDeviceTest`, `OnboardingBitmapHygieneDeviceTest`: **Product Outcome** ("when this fails, Switch Access / TalkBack users hit fake keyboard nodes, get auto-advanced out of demo, hear doubled tab names, tap `< 48.dp` dots, lose their welcome slide on rotation, or 200%-scale users see clipped monograms, crushed titles, or mid-word-wrapped tabs").
2. **What revert would turn it red?**
   - Removing `Pause` from `OnboardingDemo` turns the Switch Access pause-and-step test red.
   - Removing `clearAndSetSemantics` / `hideFromAccessibility` (external) from `OnboardingDemo.kt` turns the fake-keyboard TalkBack-hidden assertion red.
   - Removing `touchExploration` from `paused` / `syncLiveReducedState` turns the TalkBack auto-advance pause tests red.
   - Reverting `WelcomeVideoHost(..., initialIndex = index)` turns the slide-2 recreation-then-`Play` test red.
   - Reverting `sizeIn(minWidth = 48.dp, minHeight = 48.dp)` or `width(34.dp)` turns the `>= 48.dp` bounds assertions red.
   - Reverting `PolishStatusChip.statusDescription` conflation or `WorkingGreen` (removed) turns `PolishStatusChipTest` and badge semantics tests red.
   - Reverting `DestinationIcon`, `ReadinessChip`, `SettingsGroup`, or `AppScaffold` 2x2 / `topBarBadge` strip turns single-label tab, merged chip, `heading()`, and 200%-scale tests red.
3. **What is deliberately NOT tested, and why?**
   - Packaged `SettingsActivity` live IME reachability across tabs/settings pages on API 33 and API 36 cannot pass until the sibling `AndroidManifest.xml` `windowSoftInputMode="adjustResize"` (external) change lands alongside `AppScaffold`'s `imePadding()`; standalone verification tests `AppScaffold` under `SOFT_INPUT_ADJUST_RESIZE` and tracks full packaged verification in §13 / §13b.
   - Out-of-ownership screens (`PolishScreen.kt`, `PolishCloudRungs.kt`, `BubbleViews.kt`, `AccessibilityGuideActivity.kt`) are verified in their own PRs.

### 11.1 Hardware UAT spec

Not applicable (`Hardware UAT: N` — no heart-path changes; emulator Compose + visual verification requested from `@uat-verifier`).

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `PolishStatusChipTest` | Product Outcome | Exact `statusDescription` (`"Not active"`, `"Not ready"`, `"Needs setup"`, `"Ready"`) and contrast ratios | Conflate `OFF` / unconfigured cloud or restore `WorkingGreen` (removed) |
| `WhatsNewBadgeAndReduceMotionDeviceTest` (extended) | Product Outcome | `OnboardingDemo` `Pause` before timed content (Switch Access path), TalkBack pause & fake-node hiding, `OnboardingWelcomeStory` TalkBack pause & `>= 48.dp` dots, single tab labels, 2x2 200% tabs, drawer/group `heading()`, `>= 48.dp` version target, merged `ReadinessChip` | Revert any of those 5-file accessibility fixes |
| `SettingsSearchDeviceTest` (extended) | Product Outcome | `EnviousWisprTheme` `PolishStatusBadge` 200% monogram non-clipping, `"AI Polish"` title visibility at `320–360.dp`, `stateDescription`, `AppScaffold` `imePadding()` under `SOFT_INPUT_ADJUST_RESIZE` | Revert badge sizing/strip or `AppScaffold` `imePadding()` |
| `OnboardingBitmapHygieneDeviceTest` (updated + extended) | Product Outcome | Slide selection by accessible name, zero `"●"`/`"○"` semantics, `>= 48.dp` dot bounds, slide-2 recreation into `WelcomeVideoHost` `Play` | Revert `WelcomeVideoHost` `initialIndex` or dot semantics |
| `AppNavigationShapeTest`, `MockupStyleTest`, `AutoPasteWiringTest`, `OnboardingDemoScriptTest`, `OnboardingBitmapHygieneTest`, `AppShellNavigationTest` | Drift Guard / Product Outcome | Zero regressions across existing shell, drawer, mockup, and onboarding contracts | Break any existing shape or onboarding contract |

## 12. Blast radius & rollback

- **Modules touched:** `:app` only (5 UI Kotlin files + 1 JVM unit test + 3 existing Compose `androidTest` files + this plan doc).
- **Deliberately NOT touched:** `SettingsActivity.kt`, `AndroidManifest.xml`, `SettingsPages.kt`, `DictionaryScreen.kt`, `HistoryScreen.kt`, `PolishScreen.kt`, `PolishCloudRungs.kt`, `BubbleViews.kt`, `RecordingAccessibilityOverlay.kt`, `OnboardingLips.kt`, `AccessibilityGuideActivity.kt`, `EnviousWisprTheme.kt`, `:llama-android`, `:mnn-android`, `:accelerator-benchmark`, Room schemas, AIDL.
- **Exact rollback:** `git revert <commit-sha>` cleanly reverts all UI and test changes with zero persisted data or schema impact.

## 13. Ship criteria specific to THIS change

**Target:** Pass if (1) `OnboardingDemo` exposes `>= 48.dp` `Pause` before timed content for all users, hides decorative fake Gmail/keyboard/pill/lips nodes from TalkBack (`0` important/visible decorative stops), and auto-pauses under `isTouchExplorationEnabled`; (2) `OnboardingWelcomeStory` dot buttons measure `>= 48.dp` with slide descriptions, pause under `isTouchExplorationEnabled`, and preserve slide index across recreation into `WelcomeVideoHost`; (3) `PolishStatusBadge` uses `brandReadyTextColor()` (`5.23:1` light / `7.53:1` dark), distinct `"Not active"` / `"Not ready"` / `"Needs setup"` / `"Ready"` `stateDescription`, scalable monogram at `2.0f` scale, and unstarved `"AI Polish"` title at `320–360.dp`; (4) `NavigationBarItem` speaks tab names once, wraps into 2x2 rows cleanly at `2.0f` scale, `SettingsDrawerSheet` version row measures `>= 48.dp`, `SettingsGroup` and drawer headers carry `heading()`, `ReadinessChip` merges descendants, and `AppScaffold` applies `consumeWindowInsets(padding).imePadding()`; (5) `scripts/measure-tests.sh` reports `0` failures/errors/skips, `:app:compileDebugAndroidTestKotlin`, `check-visibility.py`, `check-cited-symbols.py --base origin/main`, Codex Plan + Code Review, and `@uat-verifier` API 36 Compose + light/dark 200%-scale visual + Switch Access/TalkBack service checks pass; and (6) packaged `SettingsActivity` IME reachability across tabs/settings pages is verified on API 33 and API 36 on the combined candidate carrying both `AppNavigation.kt` and the sibling `AndroidManifest.xml` `adjustResize` (external) change | Verify: `scripts/measure-tests.sh`

- [ ] Standalone PR check: `scripts/measure-tests.sh` reports `0` failures, `0` errors, `0` skipped; `:app:compileDebugAndroidTestKotlin`, `check-visibility.py`, and `check-cited-symbols.py --base origin/main` pass cleanly.
- [ ] Standalone PR check: `@uat-verifier` confirms `WhatsNewBadgeAndReduceMotionDeviceTest`, `SettingsSearchDeviceTest`, and `OnboardingBitmapHygieneDeviceTest` pass on API 36 emulator and light/dark 200%-font-scale screenshots look clean.
- [ ] Standalone PR Switch Access & TalkBack runtime check (`@uat-verifier` on API 36 candidate): On the API 36 candidate, enable Switch Access with TalkBack and Reduce Motion off. Enter the demo, scan to Pause before it advances to Practice, use Back and Next to step through it, and confirm Practice opens only when selected. In a separate TalkBack pass, confirm the demo starts paused, traversal skips the decorative controls, and each welcome picker announces its slide and selection state.
- [ ] **Combined release gate (requires sibling `AndroidManifest.xml` `adjustResize` (external) PR merged):** on the combined candidate containing both `AppNavigation.kt` and `AndroidManifest.xml` `adjustResize` (external), launch packaged `SettingsActivity` on API 33 and API 36, open the real soft keyboard on a tab and a settings page, and verify the focused editor and lower content remain reachable (**pending** on standalone PR).

## 13b. Known limits

- **Combined keyboard-clearance gate (`AndroidManifest.xml` `adjustResize` (external)):** `AppScaffold` applies `consumeWindowInsets(padding).imePadding()`, while `SettingsActivity` (`AndroidManifest.xml:54-63`) is outside this PR's 5-file ownership and currently lacks `windowSoftInputMode="adjustResize"`. Standalone PR tests verify `AppScaffold` inset clearance under `SOFT_INPUT_ADJUST_RESIZE`, and full packaged `SettingsActivity` keyboard reachability on API 33 and API 36 remains pending until merged with the sibling manifest PR (see §13).
- **Out-of-ownership sibling surfaces:** `AccessibilityGuideActivity.kt` (`A11Y-P1-9` auto-advance pause & `A11Y-P2-6` PiP/header), `OnboardingLips.kt` (`A11Y-P2-2` clickable outside `DemoBubble`), `PolishScreen.kt`, `PolishCloudRungs.kt`, `SettingsPages.kt`, `DictionaryScreen.kt`, `HistoryScreen.kt`, `BubbleViews.kt`, and `RecordingAccessibilityOverlay.kt` belong to sibling PRs and are intentionally untouched here.

## 14. Open questions

none.

## 15. Related

- Audit source: `/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/12/20261226-123823-android-5h-swarm-sprint-ac86/audit/accessibility-ui-audit.md`
- Parity rows: `PAR-019`, `PAR-098`, `PAR-102` (`docs/enviouswispr-android-parity-spec.md`)
- Sibling UI/accessibility sprint PRs: `fix/a11y-polish-tiles` (`PolishScreen.kt`, `PolishCloudRungs.kt`), `fix/cloud-reactivation-disclosure` (PR #716), `fix/ui-perf-notices-dictionary` (PR #712), `fix/lifecycle-and-hygiene-p2` (PR #715).
