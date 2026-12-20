# Issue #668 — General input-session editor detection and Samsung Notes checklist fix — 2026-12-20

GitHub issue: `#668`. Tier: LARGE. Status: DRAFT.

> **Prior context for #668:** Customer feedback `ENVIOUSWISPR-ANDROID-Z` (Sentry `7908529026`, `2026-12-19`, Galaxy S26 Ultra Android 17 `0.5.2+387`) reported the floating dictation bubble never appears inside a Samsung Notes body in typing mode while Wispr Flow detects and triggers there. Hardware reproduction on S26 Ultra (`Notes 4.4.48.15`) isolated PR `#581` (`#577`)'s `SamsungNotesBody` (removed) limit (`MAX_DIRECT_CHILDREN = 4`): a blank note already has 3 direct children under `ScrollView` (external), so adding 2 checklist items produces 5 children (`notes_body_missing` (removed)) and hides the bubble. Wispr Flow (`2.8.4` / `2.8.6`) has zero Samsung Notes special cases and instead uses the Android 13+ `InputMethod` (external) keyboard pipe (`EditorInfo` (external)) plus `TYPE_INPUT_METHOD` (external) visibility when no direct editable node holds focus. Existing contracts `#141`, `#192`, `#201`, `#523`, `#540` (`#11`), `#561`, `#574`, `#577`, `#589`, `#592`, and `#662` remain binding alongside `PAR-076`, `PAR-077`, `PAR-080`, `PAR-081`, and `catalog.db` decisions (`android-bubble-visibility-defaults`, `no-sensitive-field-guard`, `macos-2705-paste-must-haves`).

## Preface — Lane + Hardware UAT declaration

**Lane:** Code

**PAR rows closed:** none (no entire `PAR-###` row is newly closed; governs and preserves `PAR-076`, `PAR-077`, `PAR-080`, `PAR-081` across multi-element Samsung Notes bodies and custom-canvas editors).

**Hardware UAT:** Y. On the physical Galaxy S26 Ultra delivered through Google Play `internal-testing`, the user opens Samsung Notes with a blank note, a note containing 2+ checklist items, a multi-page note, and an existing note, sees the floating lips bubble immediately whenever the keyboard is open in the body, dictates back-to-back sentences via the bubble, and confirms each sentence lands once at the cursor with spacing intact and no text in the title; then switches to the Title, Reading mode, Handwriting mode, or another note mid-take and confirms the bubble updates (shows on Title, hides on Reading/Handwriting) and wrong-destination insertion is refused with words kept in History/clipboard. Ordinary focused editors (Messages, Chrome, WhatsApp) and Samsung Keyboard vs Gboard continue working identically.

## Preface — User Rubric

1. **Who is this user in this moment?** Diana Foster, senior PM, in Samsung Notes on her Galaxy S26 Ultra during a working session with a meeting checklist open and Gboard visible. Thirty seconds ago she finished talking through an action item; thirty seconds from now she wants the follow-up bullet sitting cleanly inside her note without switching apps.
2. **Why would they want this?** *"The floating mic disappears as soon as I use checklists in Samsung Notes, even though my keyboard is open and the cursor is blinking."*
3. **How would they invoke it?** Voluntarily by tapping or holding the floating lips bubble inside the note body, with the Samsung side button as backup.
4. **What app are they in?** Samsung Notes (blank notes, checklist notes, rich/multi-page notes, titles), plus custom-canvas editors (e.g., rich text/canvas editors whose `FOCUS_INPUT` sits on a container `ScrollView` (external) or returns `null`), alongside Messages, Chrome, WhatsApp, and Gmail.
5. **What is their natural input?** *"Call Sam tomorrow"*, *"Move the demo to Friday"*, *"Who owns the follow-up?"*, *"Add Lee to the invite"*, *"Send the deck before lunch"*.
6. **What does success feel like?** She notices nothing: whenever typing into a note is possible and the keyboard is open, the bubble is ready above the keyboard and her words appear once at the cursor.
7. **What does wrong-not-broken look like?** Either the bubble reappears on a read-only/handwriting screen so tapping it fails to paste, or switching to a different note/title mid-dictation silently dumps the words into the wrong note or title.
8. **What would a power user hack around this to get?** Ask for a manual *"Always show"* overlay toggle (which the Sentry feedback explicitly requested) or dictate in another app / Gboard voice typing and copy-paste back into Samsung Notes.
9. **What level of control would they want?** Existing controls unchanged: automatic contextual detection paired with `"Hide in an app"` and `"Show on password boxes"` in Appearance settings; no extra manual `"Always show"` setting needed once contextual detection covers custom editors automatically.

### Cross-persona check

- **Priya Ramachandran / Aaron Wu / Marcus Weber:** Want instant bubble appearance in non-standard editors without losing text when switching chats/panes or breaking cursor seam spacing.
- **Dr. Elena Vasquez:** Demands the privacy boundary holds (`CLAUDE.md` Privacy section) — no new data leaves the phone, diagnostics log codes and counts only, and learning opt-outs (`IME_FLAG_NO_PERSONALIZED_LEARNING` (external) and `isPasswordField`) stay enforced.
- **Meera Patel / Frank Chen:** Benefit directly from keeping zero new toggles or settings clutter instead of adding a confusing `"Always show"` override switch.
- **Tension resolved:** Reliability in custom/rich editors vs destination safety (`PAR-080`). Resolved by keeping Tier 1 direct focused editable nodes strictly first, gating Tier 2 fallback on BOTH an active external `EditorInputSession` in non-null text/number/phone/datetime input mode AND a visible soft keyboard in the focused app window, and retaining `SessionPin` (proposed) generation + uncached window-focus lock so focus/note changes fail safe to History/clipboard.

Consolidation: The dominant root is `SamsungNotesBody` (removed) gating bubble discovery and insertion on a fragile package-specific view-tree shape (`childCount in 1..4` and `View`-only siblings under `ScrollView`). Its one owner is `EditorTargetTracker` (backed by pure policy in `InputSessionEditor` (proposed), consuming `EditorInputSession` and `OwnFieldAdmission`), and the consolidation sites are `EditorTargetTracker.kt`, `AccessibilityBubbleHost.kt`, `AccessibilityInsertionRunner.kt`, `InsertionAttempt.kt`, `EditorInputSession.kt`, `OwnFieldAdmission.kt`, and deleting `SamsungNotesBody.kt` (removed).

---

## 0. TL;DR

Replace the brittle `SamsungNotesBody` (removed) structural heuristic with a general, zero-idle-cost Two-Tier Editor Target Model in `EditorTargetTracker`. Tier 1 keeps direct focused editable nodes (`EditorRule`) strictly first for both bubble discovery and pinning (preserving hardware keyboards, `#589` focus-blink recovery, `#201` sibling refocus, and `PASTE` fallback). Tier 2 falls back to any active external `EditorInputSession` (`currentInputStarted`, non-null `InputType` (external) class, matching focused application window package, and visible onscreen soft keyboard) paired with an optional unbounded-sibling companion editable node lookup (`CompanionEditableNode` (proposed)). `SessionPin` (proposed) preserves strict destination lock (`generation`, window focus via `#592` uncached checks, `onFinishInput` / `onStartInput` departure latches) and uses single-write `COMMIT` verification without `PASTE` fallback. Hardware UAT on Galaxy S26 Ultra via Play internal testing plus JVM unit tests prove checklists, rich notes, ordinary editors, and mid-take destination switches all behave safely. Tier: LARGE (modifies session target tracking and insertion path).

## 1. Problem

1. **Production user feedback (`ENVIOUSWISPR-ANDROID-Z` / Sentry `7908529026`, `2026-12-19`):** On Galaxy S26 Ultra (`SM-S948U1`), Android 17 (`CP4A.261205.010`), build `0.5.2+387`, the floating dictation bubble never appears inside a Samsung Notes body with the keyboard open and cursor blinking, while Messages, Chrome, and Wispr Flow in the same Samsung Notes editor work.
2. **Reproduced live on founder's Galaxy S26 Ultra (`Notes 4.4.48.15`, `2026-12-20`):**
   - A blank Samsung Notes body exposes 3 direct children under focused non-editable `ScrollView` (`EditText` (external), `View` `"Page 1 of 1"`, empty `View` (external)).
   - Adding **2 checklist items** raises `ScrollView` direct child count to **5** (`EditText`, `View` `"Checklist"`, `View` `"Checklist"`, `View` `"Page 1 of 1"`, empty `View` — captured in artifact `t1-two-checklists.xml`).
   - `SamsungNotesBody.kt:15,24` enforces `MAX_DIRECT_CHILDREN = 4` and rejects every non-`View` decorative/rich child (`SamsungNotesBody.kt:33`). Consequently `PasteAccessibilityService` logged `Bubble discovery found=false windows=4 search=[active=3367:notes_body_missing ...]` (artifact `t1g2-logcat.txt`) and hid the bubble permanently while typing remained active.
   - Multi-page views, images, text boxes, and any custom-canvas editors without an exposed `EditText` child fail the same way.
3. **Why Wispr Flow (`2.8.4` / `2.8.6`) succeeds without special cases:** Inspected in artifact runs `wispr-flow-2.8.4` and `20261220-010429-wispr-flow-2-8-6-study-9b0f`: Wispr Flow has zero references to `com.samsung.android.app.notes`. When `FocusedNodeFinder` (external) finds no focused editable view and `TYPE_INPUT_METHOD` is visible, `InputAccessibilityService.evaluateCurrentState()` (external) reads `WisprInputMethod` (external) (`InputMethod.getCurrentInputEditorInfo` (external)) + focused app package to show the bubble and commit through `AccessibilityInputConnection` (external). However, Wispr Flow runs a 10–40 s `ImeConnectionKeepAlive` (external) polling loop, drops hardware-keyboard non-IME detection if `findFocus` fails, and checks only `packageName` at commit time (allowing wrong-note / wrong-field writes if focus moves mid-take).

## 2. Goals & non-goals

### 2.1 Goals
- Floating bubble appears reliably inside Samsung Notes regardless of note contents (blank, 1+ checklists, multiple pages, images/rich blocks) and in custom-canvas editors whose `EditorInputSession` is active alongside a visible soft keyboard.
- Zero idle cost: completely event-driven via existing `onAccessibilityEvent`, `onStartInput`, and `onFinishInput` callbacks; no timers or background polling.
- Tier 1 direct focused editable nodes (`EditorRule`) stay strictly first everywhere so standard editors, hardware keyboards, `#201` sibling refocus, `#589` focus-blink waits, and `ACTION_PASTE` fallback are completely preserved.
- Strict destination identity (`PAR-080`): tapping Title, switching notes, switching to Reading/Handwriting mode, dismissing the keyboard, or leaving the window invalidates the Tier-2 offer/pin cleanly and keeps undelivered words in History/clipboard.
- Password, hidden-app, and lock-screen rules (`BubbleVisibility`) apply cleanly to Tier-2 targets using `EditorInfo` (external) input type and window package.

### 2.2 Non-goals
- No `"Always show"` overlay toggle (fixing automatic editor detection removes the user pain without cluttering settings or creating false-show frustration on non-text screens).
- No background keep-alive probing timer (`architecture-rules.md` `RULE: no-idle-cost`).
- No `SYSTEM_ALERT_WINDOW` permission (`LipsBubbleWiringTest.kt:135`).
- No blocking of dictation insertion into password/payment fields (`architecture-rules.md` `FACT: there-is-no-sensitive-field-guard-and-that-is-decided`).
- No `ACTION_SET_TEXT` (external) or `ACTION_PASTE` fallback for Tier-2 session pins, and no History recovery reuse of closed sessions (`EditorTargetTracker.pinTargetForRecovery`).
- No copying of Wispr Flow code.

## 2.5 Grounding brief

### 1. Trace producer -> owner -> consumer, end to end

- **Producer 1 (Accessibility tree & window events):** `PasteAccessibilityService.onAccessibilityEvent` (`PasteAccessibilityService.kt:570`) receives `BASE_EVENT_TYPES` (`PasteAccessibilityService.kt:64-67`: `TYPE_VIEW_FOCUSED`, `TYPE_VIEW_CLICKED`, `TYPE_WINDOW_STATE_CHANGED`, `TYPE_WINDOWS_CHANGED`). Calls `tracker.observeNotesDeparture(event)` (`PasteAccessibilityService.kt:576`), `tracker.observeRefocusWindow(event)` (`PasteAccessibilityService.kt:577`), `tracker.rememberEditableTarget(event)` (`PasteAccessibilityService.kt:578`), `bubble.updateBubbleFromEvent(event, remembered)` (`PasteAccessibilityService.kt:579`), and `runner.onAccessibilityEvent(...)` (`PasteAccessibilityService.kt:580`).
- **Producer 2 (IME session events on accessibility pipe):** `PasteAccessibilityService.onCreateInputMethod` (`PasteAccessibilityService.kt:565`) creates `EditorInputSession` (`EditorInputSession.kt:20`), backed by `FLAG_INPUT_METHOD_EDITOR` (`PasteAccessibilityService.kt:557`, `accessibility_service_config.xml:8`). Framework calls `onStartInput` (`EditorInputSession.kt:80`) and `onFinishInput` (`EditorInputSession.kt:96`), bumping `generation` (`EditorInputSession.kt:33,85,99`). `onStartInput` triggers `bubble::discoverOnInputStart` (`PasteAccessibilityService.kt:565`, `AccessibilityBubbleHost.kt:231`); **gap today:** `onFinishInput` does NOT notify `tracker` or `bubble` directly (`EditorInputSession.kt:96-102`).
- **Owner (`EditorTargetTracker` & `AccessibilityBubbleHost`):**
  - Off-main worker (`BubbleFieldChecks.kt:27`, `AccessibilityBubbleHost.kt:138-147`) runs `AccessibilityBubbleHost.beginFieldCheck` (`AccessibilityBubbleHost.kt:490`) -> `tracker.fieldProbe()` (`EditorTargetTracker.kt:611`) -> `findFocusedEditableTarget` (`EditorTargetTracker.kt:930`) -> today only falls back to `SamsungNotesBody.find` (`EditorTargetTracker.kt:1019-1020`, `SamsungNotesBody.kt:19`).
  - `AccessibilityBubbleHost.finishFieldCheck` (`AccessibilityBubbleHost.kt:514`) checks `startedRevision == checkRevision`, calls `probed.adoption.adopt()` -> `EditorTargetTracker.adoptFieldProbe` (`EditorTargetTracker.kt:653`) -> emits `FieldTraits` to `PasteAccessibilityService.observedField` (`PasteAccessibilityService.kt:99,357-359`) -> `activateField` (`AccessibilityBubbleHost.kt:410`) -> `BubbleVisibility.decide` (`BubbleVisibility.kt:20`) -> `RecordingAccessibilityOverlay.fieldActivated` (`RecordingAccessibilityOverlay.kt:145`) or `fieldSuppressed` (`RecordingAccessibilityOverlay.kt:160`).
- **Pin -> Write -> Verify -> Watch Consumers:**
  - `DictationSessionCoordinator.beginSession` (`DictationSessionCoordinator.kt:503`) -> `InsertionGateway` -> `PasteAccessibilityService.pinTargetForDictation` -> `EditorTargetTracker.pinTarget` (`EditorTargetTracker.kt:468`) -> `pinResolvedTarget` (`EditorTargetTracker.kt:550`). Note `pinTarget` today searches `allowNotesBody = true` (`EditorTargetTracker.kt:496`) OR reuses `notesOffer` (`EditorTargetTracker.kt:482-485`), whereas `pinTargetForRecovery` (`EditorTargetTracker.kt:529,923`) passes `allowNotesBody = false`.
  - `SessionFinalizer.deliver` (`SessionFinalizer.kt:408`) -> `PasteAccessibilityService.pasteWhenTargetReturns` -> `AccessibilityInsertionRunner.requestInsertion` -> `ServiceEditor` (`AccessibilityInsertionRunner.kt:379`) -> `InsertionAttempt` (`InsertionAttempt.kt:145`).
  - Today, `ServiceEditor.requiresVerifiedCommit` (`AccessibilityInsertionRunner.kt:380`) conflates two distinct rules: (a) commit-only without `PASTE` fallback (`InsertionAttempt.kt:244`), and (b) banning `commitLandedButUnreadable` (`InsertionAttempt.kt:543`). Moreover, `ServiceEditor.locateTarget` (`AccessibilityInsertionRunner.kt:382`) unconditionally calls `tracker.withPinnedNode`, and `EditorTargetTracker.withPinnedNode` (`EditorTargetTracker.kt:698-705`) returns `null` unless `SamsungNotesBody.find` finds a non-null `EditText` child.
  - On `Tick.Verified(InsertionRoute.COMMIT)`, `armDictionaryWatch` (`PasteAccessibilityService.kt:529`) calls `tracker.pinnedObservationTarget()` (`EditorTargetTracker.kt:363`) for `DictionaryEditWatch`.

### 2. Find the existing authority before proposing one

Searched capability synonyms across `app/src/main/java/com/envi/wispr/paste/`:
- `EditorInputSession` (`EditorInputSession.kt:20`) already owns `InputMethod` lifecycle, `generation`, `capture()`, `isLive()`, `currentInputEditorInfo`, and `withInputStarted`.
- `EditorTargetTracker` (`EditorTargetTracker.kt:229`) already owns remembered field state, off-main `fieldProbe()`, main-thread `adoptFieldProbe()`, `pinTarget()`, `pinnedWindowFocused()` (`#592` `uncachedWindowFocused` at `EditorTargetTracker.kt:186,1169`), and departure tracking. `PasteServiceShapeTest.kt:88-92` enforces that ONLY `EditorTargetTracker` assigns `pinnedTarget` and searches for focus.
- `PasswordFieldRule` (`PasswordFieldRule.kt:11`) ALREADY exposes pure `isPasswordInputType(inputType: Int)` (`PasswordFieldRule.kt:18`), alongside `isPasswordField(node)`.
- `OwnFieldAdmission` (`OwnFieldAdmission.kt:16`) owns self-app admission.
- `AccessibilityInsertionRules` (`AccessibilityInsertionRules.kt:15`) owns pure `SurroundingWindow` / `EditorRead` / `judgeWindow` / `judge` verification.
- Reusing `EditorTargetTracker` + pure `InputSessionEditor` (proposed) helper object requires **zero** new services or coordinators (`workflow-process.md` / `RULE: own-state-locally`).

### 3. Read prior attempts and live direction

- **`#577` (PR `#581`, merged `2026-11-28`, `docs/feature-requests/issue-577-2026-11-28-samsung-notes-body.md`):** Established that Samsung Notes delegates focus from `ScrollView` to `EditText`, `ACTION_PASTE` on that child was refused after Stop on device, `commitText` via `EditorInputSession` works reliably, and Notes may append `\n` instead of a trailing seam space (`548f8476`, `InsertionAttempt.kt:478-490`). Left `MAX_DIRECT_CHILDREN = 4` + `com.samsung.android.app.notes` package coupling, breaking with 2 checklists.
- **`#589` (`PinRefocusWaitTest.kt`):** Telegram drops node focus briefly during launcher blink; `armRefocusWait` handles focus recovery when `lastTarget` failed solely on `NOT_FOCUSED`.
- **`#592` (PR `#598`, `UncachedWindowFocusTest.kt`):** Every pin type must verify uncached `isInFocusedWindowUncached` at `locateTarget`, `commitEligible`, `commit`, and `paste`, while off-main `fieldProbe` must never toggle `setCacheEnabled`.
- **`#662` (PR `#663`, `StaleFocusStepTest.kt`):** Added `liveFocusAnswer` on Tier-1 bubble search and `EditorInputSession.withInputStarted(bubble::discoverOnInputStart)`. Note that `liveFocusAnswer` deliberately runs ONLY on `fieldProbe` (`liveCheck = true`), NOT `pinTarget`.
- **`catalog.db` & `competitor-insertion-study.md`:** `android-bubble-visibility-defaults` (hide on lock + password by default, no extra toggle); `no-sensitive-field-guard` (never block password insertion); `macos-2705-paste-must-haves` (one writer per dictation, never write to wrong cursor).

### 4. Lifecycle, trust, and process boundaries

- **Process boundary:** `PasteAccessibilityService`, `DictationSessionCoordinator` / `DictationSessionService`, and `EditorInputSession` all run in the default `:main` process (`PasteServiceProcessManifestTest`). No new AIDL is needed.
- **Thread boundary (`#561`):** `AccessibilityBubbleHost.beginFieldCheck` -> `EditorTargetTracker.fieldProbe` -> `adoptFieldProbe` splits state snapshotting (main thread) from accessibility IPC (`probeExecutor` background thread) and adoption (main thread). Crucially, `InputMethod` (external) getters (`currentInputStarted`, `currentInputEditorInfo`, `currentInputConnection`) are main-thread state; capturing an immutable `EditorInputSession` snapshot ON MAIN inside `fieldProbe()` before dispatching to `probeExecutor`, and re-checking `session.isLive()` on MAIN inside `adoptFieldProbe()`, avoids any cross-thread read of `InputMethod` internals.
- **Service bind / teardown boundary:** `EditorInputSession` starts fresh per `onCreateInputMethod()`; `onUnbind` / `onDestroy` call `cancelDiscoveryRetries()`, `fieldChecks.close()`, `runner.close()`, `tracker.close()`. `pinTarget` checks `service.inputMethod === pin.session`.

### 5. Prove high-risk premises

- **P1 — Hardware reproduction (`t1-two-checklists.xml`, `t1g2-logcat.txt`, S26 Ultra `2026-12-20`):** Focused `ScrollView` had `childCount = 5`: `[0] EditText`, `[1] View "Checklist"`, `[2] View "Checklist"`, `[3] View "Page 1 of 1"`, `[4] View ""`. `PasteService` logged `Bubble discovery found=false windows=4 search=[active=3367:notes_body_missing w3367:skipped_as_active focusedWindows=1]`.
- **P2 — `EditorInfo` signals differentiate editing vs non-editing (`notes-body-ime.txt`, S26 Ultra):** In Samsung Notes typing mode body: `inputType=0x4001 imeOptions=0x10000001 packageName=com.samsung.android.app.notes`; non-editing views: `inputType=0x0` (`TYPE_NULL` (external)).
- **P3 — Samsung Keyboard vs Gboard window presentation (`t1-samsung-kb-initial.xml`, `EditorTargetTracker.kt:1039-1045`):** Both Gboard and Samsung Keyboard expose `TYPE_INPUT_METHOD` (`type=2`) during normal typing on S26 Ultra (`[0,1332][1080,2340]` and `[0,1374][1080,2340]`). Samsung Keyboard can temporarily appear as a non-focused `TYPE_APPLICATION` window (`com.samsung.android.honeyboard`) while an overlay/recorder redraws (`EditorTargetTracker.kt:1039-1042`); retaining that fallback ONLY for revalidating an already-qualified offer or holding an already-pinned session matches `#577`.
- **P4 — Surrounding text & trailing `\n` (`InsertionAttemptTest.kt:245-308`, `#577`):** Samsung Notes can satisfy either `getSurroundingText` or full-node verification with `\n` instead of trailing `' '` when appending at document end; existing `nodeRecord` (`InsertionAttempt.kt:478`) verifies the node text, while extending `AccessibilityInsertionRules.judgeWindow` for document-end `\n` allows immediate `SURROUNDING` verification too. Pure custom-canvas editors with no companion readable `EditText` can return `null` from `getSurroundingText`; allowing `commitLandedButUnreadable()` (`250 ms` unbroken `UNREADABLE` with `returned == VOID`, `!sawMiss`, live session, and focused window) prevents false `"Copied"` banners on canvas editors, while keeping strict readable-node verification when `companionBody != null` (`!allowUnreadableCommitTrust`).
- **P5 — Existing shape & drift guards:** `PasteServiceShapeTest.kt`, `UncachedWindowFocusTest.kt`, `LipsBubbleWiringTest.kt`, `BubbleVisibilityWiringTest.kt`, `PinRefocusWaitTest.kt`, and `StaleFocusStepTest.kt` enforce exact invariants via `codeOnly` source matching (including `allowNotesBody = false` at `LipsBubbleWiringTest.kt:321`, `SamsungNotesBody.isDiscoveryClick` at `LipsBubbleWiringTest.kt:105`, `beginNotesCommit` / `requiresVerifiedCommit` at `UncachedWindowFocusTest.kt:190-213`, and `FieldProbe { discover, windows ->` lambda isolation at `LipsBubbleWiringTest.kt:308`). Every affected drift-guard test must be updated in lockstep with the production refactor.

---

## 3. Design

### Two-Tier Editor Target Model (replacing `SamsungNotesBody` (removed))

1. **Tier 1 (Primary, strictly first everywhere):**
   - Directly focused, visible, editable, admitted node (`EditorRule`) in the input-focused application window.
   - Runs identically to today (`rememberEditableTarget`, `fieldProbe`, `pinTarget`, `pinTargetForRecovery`). Preserves `#662` live-focus eviction on bubble discovery, `#589` focus-blink wait when `lastTarget` failed solely on `NOT_FOCUSED`, `#201` sibling refocus, and `COMMIT` / `PASTE` routes.

2. **Tier 2 (`InputSessionEditor` (proposed) — General Keyboard-Session Fallback):**
   When Tier 1 finds no directly focused editable target in the focused application window:
   - **Preconditions (`InputSessionEditor.qualifies` (proposed)):**
     1. Live `EditorInputSession` captured on main (`currentInputStarted`, non-null `connection`).
     2. `editorPackage` (proposed) is external (`OwnFieldAdmission.acceptsSession(selfPackage, editorPackage)` (proposed)) — our own screens never activate via Tier 2 (`OwnFieldAdmission` covers our practice box via Tier 1, and delegating the own-package check to `OwnFieldAdmission` preserves `OwnFieldAdmissionTest`'s single-check rule across `PasteSources`).
     3. Active application window in `windows` has `isFocused == true`, `type != TYPE_INPUT_METHOD`, non-empty `rootPackage == editorPackage`, and matching `windowId`.
     4. Valid `InputType` class: `(inputType and InputType.TYPE_MASK_CLASS) != TYPE_NULL` (external) (accepts text, number, phone, datetime; excludes `TYPE_NULL` non-input canvases like handwriting/reading surfaces). Password variations still pass discovery so `BubbleVisibility` applies `showOnPasswords` consistently (`PasswordFieldRule.isPasswordInputType`).
     5. Soft keyboard is actually onscreen (`InputSessionEditor.isSoftKeyboardVisible` (proposed)): for fresh discovery, a `TYPE_INPUT_METHOD` window exists in `windows` whose bounds have `width() > 0 && height() > 0` and overlap display bounds (`screenBottom <= 0 || bounds.top < screenBottom`). For retaining an already-offered or pinned session across transient overlay transitions, a non-focused `TYPE_APPLICATION` window from `"com.samsung.android.honeyboard"` is also tolerated as before (`EditorTargetTracker.kt:1039-1042`).
   - **Host & Optional Companion Editable Node (`CompanionEditableNode.find` (proposed)):**
     - Inspects the focused application window's `FOCUS_INPUT` node (`hostNode` (proposed), nullable — if `FOCUS_INPUT` is `null`, Tier 2 STILL qualifies as a pure canvas!).
     - If `hostNode != null`, it must be in the same `(editorPackage, windowId)` and NOT editable itself (if it were editable/focused/visible/admitted, Tier 1 would already have picked it!).
     - Bounds-safe scan of `hostNode`'s direct children up to `MAX_DIRECT_CHILDREN = 256` (no `View`-only sibling restriction): collects visible `isEditable` direct children in `(editorPackage, windowId)`. If **exactly one** visible editable direct child exists, attaches it as `companionBody` (used for `beforeText`/`selection`, `smartPayloadPlan`, strict readable-node verification, and `DictionaryEditWatch` observation without changing `DictionaryEditWatch.kt`). If 0, 2+, or >256 children exist, `companionBody = null` and Tier 2 proceeds seamlessly as a pure keyboard-session target!
     - Revalidation on an offered `hostNode != null`: verifies `hostNode.refresh() && hostNode.isFocused` AND that `window`'s current `FOCUS_INPUT` (if readable) still resolves to `hostNode` (so tapping a different non-editable control or container inside the same app triggers fresh evaluation/key update). Also inside `rememberEditableTarget`, generalize the Samsung Notes unfocused `TYPE_VIEW_CLICKED` suppression (`EditorTargetTracker.kt:424`) to suppress unfocused `TYPE_VIEW_CLICKED` events whenever `hasLiveSessionFor(eventPackage)` holds, while still keeping `#589` unfocused clicks intact when no Tier-2 session owns that app.

3. **Field Identity, Bubble Visibility & Drag-to-Hide (`SessionFieldKey` (proposed)):**
   - Field key for Tier 2 is `SessionFieldKey(windowId: Int, packageName: String, hostHash: Int)` using `hostHash` (proposed) = `hostNode?.hashCode() ?: 0`.
   - Why NOT key on `captured.generation`? Because Samsung Notes (and custom editors) can emit `onStartInput(restarting = true)` when formatting or tapping within the SAME note body (`t1-samsung-kb-logcat.txt:10-15`); using `(windowId, packageName, hostHash)` ensures internal restarts do not repeatedly flash or undo the user's `"Drop to hide"` dismissal on that same note, while switching notes (`hostNode` or `windowId` changes) or tapping Title (switches to Tier-1 `FieldKey`) changes the key cleanly!
   - `FieldTraits` uses `packageName = editorPackage` and `passwordField = (companionBody != null && PasswordFieldRule.isPasswordField(companionBody)) || PasswordFieldRule.isPasswordInputType(sessionSnapshot.inputType)`.

4. **Zero-Idle-Cost Reactivity (Fixing Slow/Missed Transitions):**
   - `EditorInputSession` adds `withInputFinished` (proposed) (`withInputFinished(onFinished: () -> Unit)`) calling `onInputFinished` on `onFinishInput()`. `PasteAccessibilityService.onCreateInputMethod()` wires `.withInputFinished { tracker.observeInputSessionChanged(); bubble.onInputFinished() }` and calls `tracker.observeInputSessionChanged()` before `bubble::discoverOnInputStart` in `withInputStarted`.
   - `AccessibilityBubbleHost.discoverOnInputStart(packageName)` cancels any stale retry sequence waiting on `discoveryWindowId != null && discoveryAttempt > 0` before calling `discoverFieldWithRetry()`, so tapping into a note body after an earlier timeout probe triggers an immediate scan instead of coalescing onto a 2.25 s timer. `onInputFinished()` calls `refresh()`.
   - `AccessibilityBubbleHost.updateBubbleFromEvent` replaces `SamsungNotesBody.isDiscoveryClick(...)` with `tracker.hasLiveSessionFor(event.packageName?.toString())` (O(1) memory check, zero IPC on main).

5. **Pinning, Departure Lock & Verification (`SessionPin` (proposed)):**
   - Replaces `NotesPin` (removed) with `SessionPin` (proposed): holds `(windowId, packageName, hostNode?, companionBody?, session, captured, hasCompanionBody, departing/dispatched)`.
   - `pinTarget`: Tier 1 runs strictly first (including `lastTarget` check, Tier-1 `findFocusedEditableTarget` across focused windows, and `armRefocusWait` when `lastRejection == NOT_FOCUSED`). Only if no Tier-1 editor is available or armed, pins a live `sessionOffer` or calls `qualifySessionTarget` (proposed) freshly at `pinTarget`. Never steals from Tier 1, and `pinTargetForRecovery` continues to pass `allowInputSession = false` (History recovery while EnviousWispr is foregrounded keeps its existing external-editor behavior).
   - **Strict Departure Latch (`observeSessionDeparture` (proposed)):** Permanent `departed = true` on:
     - `session.generation != captured.generation` or `!session.isLive(captured)` (catches any note switch, Title tap, Reading/Handwriting toggle, app switch);
     - `!isInFocusedWindow(windowId)` or uncached `!pinnedWindowFocused()` (catches split-screen / popup focus changes `#592`);
     - `WINDOWS_CHANGE_REMOVED` on `windowId` or (before dispatch) loss of keyboard window;
     - `TYPE_VIEW_FOCUSED` in `windowId` onto any node `!= hostNode` and `!= companionBody` (when `hostNode != null`).
   - **Commit & Verification Split (`commitOnly` (proposed) vs `allowUnreadableCommitTrust` (proposed)):**
     - `EditorWrites` replaces `requiresVerifiedCommit` (removed) with two orthogonal booleans:
       - `val commitOnly: Boolean get() = false` (`true` for all Tier-2 `SessionPin`s: never falls through to `PASTE` or `refocusOriginal`);
       - `val allowUnreadableCommitTrust: Boolean get() = true` (`false` ONLY when `SessionPin` has `companionBody != null`, preserving `#577`'s strict refusal if a readable Samsung Notes body becomes unreadable; `true` for Tier-1 pins and pure-canvas `SessionPin`s where `companionBody == null` so chrome/canvas editors without readable text verify via `Evidence.COMMIT_TRUSTED` after `250 ms` if `!sawMiss && returned == VOID && commitSessionLive() && targetWindowFocused()`).
     - `AccessibilityInsertionRules.judgeWindow` adds support for the Samsung Notes document-end paragraph break (`actualTail == ""` and `before.after == ""` where `expected` ends with `' '` and `actual.before` ends with `expectedWithoutSpace + '\n'` and `!pre.endsWith(...)`), symmetric to `InsertionAttempt.nodeRecord` (`InsertionAttempt.kt:478`).

## 3b. Ownership justification

*This will live on `EditorTargetTracker` (backed by pure rule helpers in `InputSessionEditor` (proposed)) and the existing `EditorInputSession`, `AccessibilityBubbleHost`, `AccessibilityInsertionRunner`, and `InsertionAttempt` collaborators because `EditorTargetTracker` already owns target identity, off-main probing, pinning, and `UncachedWindowFocusTest` guarantees while `EditorInputSession` already owns framework `InputMethod` state and `generation`; the alternative was either widening `SamsungNotesBody` (removed) limits or creating a dedicated IME-bubble coordinator, which would break on rich multi-child/canvas editors (`ScrollView` layouts without a single direct `EditText` child) and violate `RULE: own-state-locally` and `PasteServiceShapeTest`.*

## 4. Contract deltas

| Type / Member | Prior contract | New semantic contract |
|---|---|---|
| `SamsungNotesBody` (removed) | Package-hardcoded `ScrollView` with 1..4 `View`/`EditText` children | Deleted; superseded by general `InputSessionEditor` (proposed) + `CompanionEditableNode` (proposed) |
| `InputSessionEditor` (proposed) | Did not exist | Pure stateless evaluator for Tier-2 eligibility, IME soft-keyboard visibility, `SessionFieldKey` (proposed), and bounded `CompanionEditableNode` (proposed) direct-child discovery |
| `OwnFieldAdmission` | Checked Tier-1 practice-box admission for own-package nodes only | Adds `acceptsSession` (proposed) (`acceptsSession(ownPackage, editorPackage)`) so own-app exclusion stays single-owned outside `PasteSources` |
| `EditorInputSession` | Exposed only `withInputStarted`, `capture()`, `isLive()`, `generation` | Adds immutable `SessionSnapshot` (proposed) captured on main for off-main probes, `withInputFinished` (proposed) / `onInputFinished` (proposed) notification hook, and `inputType` / `passwordField` helpers |
| `TargetToken` (`EditorTargetTracker`) | Held non-null `node: AccessibilityNodeInfo` plus optional `NotesPin` (removed) | `node` becomes nullable for pure-canvas `SessionPin` (proposed) (`companionBody == null`); replaces `NotesPin` (removed) with `SessionPin` (proposed) (`hostNode: AccessibilityNodeInfo?`, `hasCompanionBody: Boolean`, `windowId`, `packageName`, `session`, `captured`) |
| `EditorTargetTracker.pinTarget` | Checked `notesOffer` before `lastTarget`, searched `allowNotesBody = true` inline | Checks Tier 1 (`lastTarget`, Tier-1 search, `#589` `RefocusWait`) strictly before Tier 2 (`sessionOffer` / `qualifySessionTarget` (proposed)); `pinTargetForRecovery` continues to pass `allowInputSession = false` (proposed) |
| `EditorTargetTracker.withPinnedNode` | Presumed `pinnedTarget.node` non-null and ran `SamsungNotesBody.find` (removed) | Supports optional nullable companion body on `SessionPin` (proposed); adds `locateSessionTarget` (proposed), `hasLiveSessionFor` (proposed), `observeInputSessionChanged` (proposed), `beginSessionCommit` (proposed), and `sessionPinLive` (proposed) |
| `EditorWrites` (`InsertionAttempt.kt`) | Single `requiresVerifiedCommit` boolean conflated commit-only and banning `COMMIT_TRUSTED` | Splits into `commitOnly` (proposed) (disallow `PASTE`/`refocusOriginal`) and `allowUnreadableCommitTrust` (proposed) (`false` only when `companionBody != null`); `InsertionAttempt` passes `targetWindowFocused()` into `commitLandedButUnreadable()` |
| `AccessibilityInsertionRules.judgeWindow` | Only accepted exact trailing `' '` or trimmed document-end whitespace | Also accepts document-end `\n` paragraph substitution when smart insertion appended trailing `' '` and `before.after.isEmpty() && after.after.isEmpty()`, matching `nodeRecord` |

## 5. End-to-end state and lifecycle audit

| Population / Async edge class | Producer / Trigger | Transition & Guard | Ref / Owner |
|---|---|---|---|
| Interrupted (mid-take focus/note/mode switch) | `onStartInput` / `onFinishInput` / `TYPE_VIEW_FOCUSED` / `WINDOWS_CHANGE_FOCUSED` / uncached window check | `generation` changes or `observeSessionDeparture` (proposed) / `pinnedWindowFocused()` latches `departed = true` permanently; `commit` refuses (`SESSION_CHANGED`), runner falls back to History/clipboard | `EditorTargetTracker`, `UncachedWindowFocusTest.kt:177` |
| Interrupted (service unbound / interrupted / destroyed) | `onInterrupt`, `onUnbind`, `onDestroy` | `runner.abandon` / `close`, `tracker.close`, `bubble.close`; `session.isLive` & `instance` checks reject stale sessions | `PasteAccessibilityService.kt:602-652` |
| Deleted (node / host / window disappears after pin) | `companionBody` or `hostNode` removed; window closed (`WINDOWS_CHANGE_REMOVED`) | `hostNode.refresh()` or `CompanionEditableNode.find` returns null; pre-dispatch `beginSessionCommit` (proposed) refuses; post-dispatch `judge` tries `readSurrounding()` then if `allowUnreadableCommitTrust == false` fails to `UNVERIFIED`/clipboard | `EditorTargetTracker`, `InsertionAttempt.kt:542` |
| Mutated (note gains checklists/pages, switches to Title, toggles to Handwriting/Reading) | Child count exceeds 4, or `Title` gains Tier-1 focus, or mode drops keyboard / switches `inputType=0` | `CompanionEditableNode` (proposed) supports up to 256 direct children regardless of class; `Title` matches Tier 1 ahead of Tier 2; `inputType=0` or missing keyboard drops Tier 2 offer immediately | `InputSessionEditor` (proposed), `EditorTargetTracker` |
| Concurrent (`fieldProbe` off-main vs `pinTarget` / `onStartInput` / `onFinishInput` on main) | `probeExecutor` reads stale `windows` while IME session changes on main | Snapshot taken synchronously inside `fieldProbe()` on main; `observeInputSessionChanged` (proposed) bumps `targetEpoch`; `onStartInput` / `onFinishInput` supersede `checkRevision`; `adoptFieldProbe` rejects stale epoch or unlive session | `BubbleFieldChecks.kt:27`, `EditorTargetTrackerProbeTest.kt` |
| Concurrent (two bursts of `onStartInput` in 0 ms) | `onStartInput` firing 2-3x on same focus transition | `discoverOnInputStart` cancels prior retry only when `discoveryWindowId != null && discoveryAttempt > 0`, preventing burst starvation while eliminating stale 1.5s waits | `AccessibilityBubbleHost.kt:231` |
| Absent (IME window hidden/0-height/offscreen, or pure canvas with no `FOCUS_INPUT` / no `EditText`) | Soft keyboard closed (`rect.isEmpty()` or below screen) vs pure canvas editor | Missing soft keyboard hides Tier 2 (fail closed); pure canvas with active session + visible onscreen IME shows bubble, commits once, verifies via surrounding text or `250 ms` `COMMIT_TRUSTED` (`targetWindowFocused() == true`) | `InputSessionEditor` (proposed), `AccessibilityBubbleHost.kt` |
| Stale (cached `findFocus` on Tier 1; departed pane `windows`) | App moves focus without `TYPE_VIEW_FOCUSED`; split-screen focus transition | Tier 1 runs `#662` `liveFocusAnswer`; every pre-stage / pre-commit / trust gate enforces `#592` `uncachedWindowFocused` | `StaleFocusStepTest.kt`, `UncachedWindowFocusTest.kt` |

## 6. Downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| Tier-2 `SessionOffer` (proposed) field traits | `AccessibilityBubbleHost.activateField` (`AccessibilityBubbleHost.kt:410`) & `observedField` (`PasteAccessibilityService.kt:99`) | Reads `rememberedFieldTraits()` -> `packageName` + `PasswordFieldRule` | Same `FieldTraits` shape (`PasswordFieldRule` on `companionBody` OR `isPasswordInputType` on `EditorInfo`); lock screen, hidden apps, password switch work unchanged | No (stays compatible; fed by tracker) | `BubbleVisibilityTest`, `BubbleVisibilityWiringTest`, `InputSessionEditorTest` (proposed) |
| `SessionFieldKey` (proposed) identity | `RecordingAccessibilityOverlay` (`RecordingAccessibilityOverlay.kt:145,160`) | Clears `"Drop to hide"` only on `hiddenForKey != key` | `SessionFieldKey(windowId, packageName, hostHash)` (proposed) keeps `"Drop to hide"` across internal IME restarts in same note, clears when switching note/app/Tier-1 Title | Tracker only (`rememberedFieldKey()`) | `InputSessionEditorTest` (proposed), S26 UAT |
| `SessionPin` (proposed) optional node | `ServiceEditor` (`AccessibilityInsertionRunner.kt:379`) & `InsertionAttempt` (`InsertionAttempt.kt:145`) | Required non-null `companionBody` node (`withPinnedNode`) and forbade `COMMIT_TRUSTED` | Supports pure-canvas `SessionPin` (`companionBody == null`, `locateSessionTarget` (proposed)) with `allowUnreadableCommitTrust = true` (proposed), while keeping `allowUnreadableCommitTrust = false` when `companionBody != null` | Yes | `InsertionAttemptTest`, `UncachedWindowFocusTest` |
| Nullable `pinnedTarget.node` | `EditorTargetTracker.pinnedObservationTarget` (`EditorTargetTracker.kt:363`) -> `DictionaryEditWatch` | Observed `Notes` body using `eventHost` + `evidenceBody` | When `companionBody != null`, works unchanged (`DictionaryEditWatch.kt` untouched); when `companionBody == null`, returns `null` (`no_observation_target`) cleanly | Tracker only (`DictionaryEditWatch.kt` untouched) | `DictionaryObservationTest`, `EditWatchKeepsWatchingTest` |
| `allowInputSession = false` (proposed) | `EditorTargetTracker.pinTargetForRecovery` (`EditorTargetTracker.kt:529,923`) | Passed `allowNotesBody = false` | Preserves `allowInputSession = false` (proposed); History retry never consumes a live Tier-2 session | Tracker + `LipsBubbleWiringTest` | `LipsBubbleWiringTest` |
| Content-free telemetry / logs | `DebugLogger`, `InsertionOutcomeRecorder`, `SentrySchema`, `PostHogSchema` | Fixed log codes & package names only; no editor content | Only fixed diagnostic token changes (`notes_body_missing` (removed) -> `no_tier2_session` (proposed) / `companion_missing` (proposed)); zero schema or allowlist changes needed | Logger tokens only | `SentrySchemaTest`, `PayloadSanitizer` |
| Own app admission | `OwnFieldAdmission` (`OwnFieldAdmission.kt:16`) | Admits onboarding practice box only | Tier 2 delegates to `OwnFieldAdmission.acceptsSession` (`editorPackage != service.packageName`), so own-app boxes stay gated solely by Tier 1 + `OwnFieldAdmission` | `OwnFieldAdmission`, `InputSessionEditor` (proposed) | `OwnFieldAdmissionTest`, `InputSessionEditorTest` (proposed) |

## 7. Failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| Tier-2 session absent or keyboard closed on non-editable view | `InputSessionEditor.qualifies` (proposed) | `AccessibilityBubbleHost` | Bubble stays hidden cleanly (no false bubble on Reading/Handwriting views) | None | Event-driven discovery on next `onStartInput` / focus / window event |
| Side button or tile pressed while Tier-2 editor has active session | `EditorTargetTracker.pinTarget` | `DictationSessionCoordinator.beginSession` | Recording starts normally; words insert once into editor on stop | History row COMPLETED/COMMITTED | Existing runner ticks (2.5 s deadline) |
| Note/Title/mode switched mid-take on Tier-2 `SessionPin` (proposed) | `observeSessionDeparture` (proposed) / `beginSessionCommit` (proposed) | `ServiceEditor.commit` / `commitEligible` | Wrong destination untouched; calm fallback Toast `"Couldn't insert cleanly — kept in History"` / `"Copied. Tap Paste in your app."` (`InsertionOutcomeMessages.kt`) | History row saved with recovered text + clipboard (per auto-copy policy) | None on stale pin (safe fail closed) |
| `commitText` sent into pure-canvas editor (`companionBody == null`) with unreadable `getSurroundingText` | `InsertionAttempt.commitLandedButUnreadable` | `AccessibilityInsertionRunner.tryPendingInsertion` | No false `"Copied"` notice if session + focused window stayed live for 250 ms (`Evidence.COMMIT_TRUSTED`) | History `COMPLETED` / `COMMITTED` | Verification ticks every 125 ms up to 250 ms grace |
| `commitText` sent into readable Samsung Notes (`companionBody != null`) goes unreadable | `allowUnreadableCommitTrust == false` | `AccessibilityInsertionRunner.tryPendingInsertion` | Unverified fallback copy + notice (`#577` strict safety preserved) | History `INSERTION_INTERRUPTED` | Clipboard kept |
| Framework `findFocus` / `getWindows` throws or stalls off-main | `BubbleFieldChecks` / `EditorTargetTracker.fieldProbe` | `AccessibilityBubbleHost.fieldCheckFailed` | Main thread never freezes (`#561`); retry sequence advances cleanly | None | Next scheduled retry (`250/750/2250 ms`) |

## 8. Caller-visible signals audit

- `EditorTargetTracker.rememberedFieldKey()`: returns opaque `FieldKey` (`Tier 1`) or `SessionFieldKey` (`Tier 2`). Presence (`!= null`) activates bubble (`activateField`); value equality preserves `"Drop to hide"` across internal IME restarts (`restarting = true`) within the same note while clearing `"Drop to hide"` when switching notes (`windowId` or `hostHash` changes) or switching to a Tier-1 `EditText` (like Note Title).
- `PasteAccessibilityService.observedField` (`FieldTraits?`): null hides/clears traits; non-null carries `packageName` + `passwordField` (`PasswordFieldRule` or `EditorInfo.inputType` (external)) so `"Show on password boxes"` & `"Hide in an app"` continue to behave identically.
- `EditorWrites.commitOnly` (proposed) + `allowUnreadableCommitTrust` (proposed): `commitOnly == true` prevents ever escalating a Tier-2 session pin to clipboard `PASTE` or `refocusOriginal`; `allowUnreadableCommitTrust == false` signals that a readable `companionBody` was expected and unreadable post-commit state must not be blindly trusted.
- `PasteAccessibilityService.pinnedFieldId()`: returns `companionBody.viewIdResourceName` or `null` (external apps without viewId already return `null`; onboarding practice box uses Tier 1 and keeps `PRACTICE_FIELD_ID`).

## 9. Fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| Tier-2 bubble discovery when `FOCUS_INPUT` is non-editable or null | Active external `EditorInputSession` snapshot + onscreen keyboard window | `EditorInputSession.snapshot()` (proposed) + `AccessibilityService.windows` (external) | Android binds `InputMethod` directly to whichever view/canvas owns the real IME connection | `(inputType and TYPE_MASK_CLASS) != TYPE_NULL`, `editorPackage == focusedWindowPackage`, `editorPackage != self`, onscreen IME window | Return `null` (bubble stays hidden) | `AccessibilityBubbleHost.renderField` |
| Finding readable text & selection inside a focus-delegating container | Bounded direct-child scan up to 256 children of `hostNode` | `CompanionEditableNode.find(host)` (proposed) | Avoids fragile sibling-count/class assumptions while never walking arbitrary deep trees off-path | Unique `isEditable && isVisibleToUser` direct child matching `packageName` & `windowId` | `companionBody = null` (proceed as pure-canvas Tier 2) | `ServiceEditor.locateTarget`, `pinnedObservationTarget` |
| Pre-dispatch destination validity | Live `session.generation`, `session.isLive`, `pinnedWindowFocused()` (uncached), optional `hostNode`/`companionBody` match | `EditorTargetTracker.beginSessionCommit` (proposed) | Main-thread generation + uncached `system_server` check catches mid-take switches even when events lag | `!departed && captured === current && sessionPinLive && uncachedFocused && (host/body valid if present)` | Return `false` -> `SESSION_CHANGED` / History+clipboard fallback | `AccessibilityInsertionRunner`, `SessionFinalizer` |
| Post-commit landing judgement when `companionBody == null` | `getSurroundingText` delta first, else `250 ms` `COMMIT_TRUSTED` | `AccessibilityInsertionRunner.readSurrounding` + `commitLandedButUnreadable` | Canvas editors without a readable node expose text only via `InputConnection` (external) (or not at all) | `!sawMiss && returned == VOID && commitSessionLive() && targetWindowFocused()` | Keep words in History + clipboard (`UNVERIFIED`) | `InsertionOutcomeRecorder`, `SessionFinalizer` |

## 10. File-by-file changes

### Production files (`10` files: 1 deleted, 1 added, 8 edited)
1. **DELETE** `app/src/main/java/com/envi/wispr/paste/SamsungNotesBody.kt` (replaced by general Tier-2 mechanism).
2. **ADD** `app/src/main/java/com/envi/wispr/paste/InputSessionEditor.kt`: pure Tier-2 qualification (`InputSessionEditor` (proposed)), IME window onscreen check, `SessionFieldKey` (proposed), `CompanionEditableNode` (proposed) bounded direct-child scan (`MAX_DIRECT_CHILDREN = 256`), and session keyboard retention rules.
3. **EDIT** `app/src/main/java/com/envi/wispr/paste/OwnFieldAdmission.kt`: add `acceptsSession(ownPackage, editorPackage)` so Tier-2 own-package rejection stays single-owned outside `PasteSources`.
4. **EDIT** `app/src/main/java/com/envi/wispr/paste/EditorInputSession.kt`: add immutable `SessionSnapshot` (proposed) + `snapshot(ownPackage)` for race-free off-main probing, `isPasswordField()` helper, `withInputFinished` (proposed) callback invoking on `onFinishInput`, and call `endLive()` / `generation++` consistently before notifying listeners.
5. **EDIT** `app/src/main/java/com/envi/wispr/paste/PasteAccessibilityService.kt`: wire `.withInputFinished` on `onCreateInputMethod()` alongside `.withInputStarted` to notify `tracker.observeInputSessionChanged()` (proposed) + `bubble.onInputFinished()` (proposed); update `observeNotesDeparture` -> `observeSessionDeparture` (proposed) inside `onAccessibilityEvent` keeping `PasteServiceShapeTest` ordering.
6. **EDIT** `app/src/main/java/com/envi/wispr/paste/AccessibilityBubbleHost.kt`: update `discoverOnInputStart` to cancel stale already-missed retry sequences (`discoveryWindowId != null && discoveryAttempt > 0`), add `onInputFinished()` calling `refresh()`, pass screen-bottom bounds into `fieldProbe` / `windows`, and replace `SamsungNotesBody.isDiscoveryClick` in `updateBubbleFromEvent` with `tracker.hasLiveSessionFor(event.packageName?.toString())`.
7. **EDIT** `app/src/main/java/com/envi/wispr/paste/EditorTargetTracker.kt`: generalize `NotesPin` (removed) -> `SessionPin` (proposed), `notesOffer` (removed) -> `sessionOffer` (proposed), nullable `pinnedTarget.node`, `withPinnedNode` + `locateSessionTarget` (proposed), `pinTarget` Tier-1-first then Tier-2 order, `pinTargetForRecovery(allowInputSession = false)`, `beginSessionCommit` (proposed), `observeSessionDeparture` (proposed), `sessionPinLive` (proposed), generalize `rememberEditableTarget`'s unfocused `TYPE_VIEW_CLICKED` suppression via `hasLiveSessionFor`, and `fieldProbe` Tier-1 -> Tier-2 fallback using main-captured `SessionSnapshot` (proposed).
8. **EDIT** `app/src/main/java/com/envi/wispr/paste/AccessibilityInsertionRunner.kt`, `app/src/main/java/com/envi/wispr/paste/InsertionAttempt.kt`, `app/src/main/java/com/envi/wispr/paste/AccessibilityInsertionRules.kt`: split `requiresVerifiedCommit` (removed) into `commitOnly` (proposed) + `allowUnreadableCommitTrust` (proposed), support nullable-node `locateTarget` / `liveCommitSession` in `ServiceEditor`, add `targetWindowFocused()` gate in `commitLandedButUnreadable`, and support document-end `\n` paragraph break in `judgeWindow` (zero changes to `DictionaryEditWatch.kt`, `AppShell.kt`, `DictationSessionCoordinator.kt`, `SessionFinalizer.kt`, or telemetry schemas).

### Test files (`8` files: 1 added, 7 edited)
1. **ADD** `app/src/test/java/com/envi/wispr/paste/InputSessionEditorTest.kt` (`InputSessionEditorTest` (proposed)): Product Outcome tests for Tier-2 qualification (text/number/phone/datetime vs `TYPE_NULL`, own-package exclusion via `OwnFieldAdmission.acceptsSession`, package mismatch, onscreen IME bounds vs 0-height/offscreen IME window, Honeyboard retention vs discovery, password traits from `EditorInfo`, `SessionFieldKey` stability vs note/title switch), plus pure boundary bounds.
2. **EDIT** `app/src/test/java/com/envi/wispr/paste/OwnFieldAdmissionTest.kt`: add unit tests for `OwnFieldAdmission.acceptsSession` denying own package and blank packages while admitting external packages.
3. **EDIT** `app/src/test/java/com/envi/wispr/paste/BubbleFieldCheckTest.kt`: replace `SamsungNotesBody.isDiscoveryClick` test with `tracker` session click discovery contract test + discovery check tests.
4. **EDIT** `app/src/test/java/com/envi/wispr/paste/InsertionAttemptTest.kt`: migrate `requiresVerifiedCommit` -> `commitOnly` / `allowUnreadableCommitTrust`, preserve all Samsung Notes `\n` strict verification tests (`allowUnreadableCommitTrust = false`), and add pure-canvas `SessionPin` tests (`allowUnreadableCommitTrust = true`, unreadable trusts after 250ms only if window focused & session live, refuses if `sawMiss` or session lost).
5. **EDIT** `app/src/test/java/com/envi/wispr/paste/AccessibilityInsertionRulesTest.kt`: add `judgeWindow` tests covering document-end `\n` paragraph break substitution (verify when appended at end with no text after caret; miss when duplicate/partial).
6. **EDIT** `app/src/test/java/com/envi/wispr/paste/UncachedWindowFocusTest.kt`, `app/src/test/java/com/envi/wispr/paste/LipsBubbleWiringTest.kt`, and `app/src/test/java/com/envi/wispr/paste/PinRefocusWaitTest.kt`: update renamed Drift Guard symbols (`beginSessionCommit`, `commitOnly`, `allowInputSession = false`, `hasLiveSessionFor`, `onCreateInputMethod` fluent wiring) so every invariant stays strictly guarded.

## 11. Testing

1. **Class of every new test:**
   - `InputSessionEditorTest` (proposed), `AccessibilityInsertionRulesTest` (`judgeWindow` `\n` cases), and `InsertionAttemptTest` (`commitOnly` / `allowUnreadableCommitTrust` cases) are **Product Outcome** tests (*when this fails, the user either loses the bubble on a custom-canvas / checklist note, gets a false bubble on a read-only view or EnviousWispr settings screen, or loses dictated text / inserts into the wrong destination*).
   - Updates to `OwnFieldAdmissionTest`, `LipsBubbleWiringTest`, `UncachedWindowFocusTest`, and `PinRefocusWaitTest` are **Drift Guards** preserving existing architectural invariants.
2. **What revert would turn each red?**
   - Restoring `MAX_DIRECT_CHILDREN = 4` or requiring `companionBody != null` or dropping `allowUnreadableCommitTrust` turns `InputSessionEditorTest` / `InsertionAttemptTest` red immediately (performed before commit).
3. **What is deliberately NOT tested on the JVM, and why?**
   - Real binder calls to `AccessibilityWindowInfo`, `AccessibilityNodeInfo`, `InputMethod.onStartInput`, Samsung Notes virtual view trees, and Gboard/Honeyboard window layouts cannot be staged by Android's JVM stubs and are tested explicitly via Hardware UAT on the physical Galaxy S26 Ultra.

### 11.1 Hardware UAT spec

- **Subsystem:** Heart path (`paste/` bubble discovery + insertion).
- **Recipe:** Physical Galaxy S26 Ultra delivered via `internal-testing` Play pipeline (`device-testing.md`, driven via `scripts/uat/wispr_eyes.py` plus silent-audio / real dictation verification and restored afterwards):
  1. **Checklist regression (triggering bug):** Open a fresh Samsung Note, add 2+ checklist items and existing text -> bubble must appear within 1 s, stay visible with Gboard AND Samsung Keyboard. Dictate two back-to-back sentences via the bubble -> each appears once at cursor with clean spacing, zero `"Copied"` toast, title untouched.
  2. **Blank, multi-page & rich Samsung Notes body:** Verify blank body, reopened note, body-to-Title tap (Tier 1 updates key & dictates into Title), Reading mode toggle (bubble hides), Handwriting toggle (bubble hides), and back to Typing mode (bubble reappears).
  3. **Mid-take destination safety (`PAR-080`):** Start dictation in Note A body, tap Title or navigate to Note B or switch apps before stopping -> zero text inserted into Note A/B/Title; words preserved in History + clipboard per preference.
  4. **Ordinary editor control:** Verify Chrome address bar, Google Messages, and EnviousWispr Diagnostics/Settings screens (bubble never shows on non-admitted EnviousWispr screens).
- **Phone state to restore afterwards:** Delete temporary test notes in Samsung Notes, restore Gboard if changed, return foreground cleanly, confirm `wispr_eyes.restore()` / `stop_agent()` and `PasteAccessibilityService` bound.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `InputSessionEditorTest` (proposed) | Product Outcome | Tier-2 eligibility (`TYPE_MASK_CLASS`), own-app block, onscreen IME window check, `CompanionEditableNode` >4 children & `SessionFieldKey` stability | Require `childCount <= 4` or allow `TYPE_NULL` or allow own-app package |
| `InsertionAttemptTest` (`commitOnly` / `allowUnreadableCommitTrust` rows) | Product Outcome | Pure-canvas session pins verify on `COMMIT_TRUSTED` only when focused/live and refuse on `sawMiss`; readable-companion pins never trust unreadable reads | Flip `allowUnreadableCommitTrust` on either case |
| `AccessibilityInsertionRulesTest` | Product Outcome | Document-end `\n` paragraph substitution verifies via `judgeWindow` when inserted once at document end and rejects duplicates | Drop `\n` end check in `judgeWindow` |
| `LipsBubbleWiringTest`, `UncachedWindowFocusTest`, `PinRefocusWaitTest`, `PasteServiceShapeTest` | Drift Guard | Uncached window focus (`#592`), Tier-1-first search, no main-thread IPC (`#561`), collaborator boundaries (`#217`), and password/own-app rules stay intact | Bypass `pinnedWindowFocused()` or call `findFocus` on main |

## 12. Blast radius & rollback

- **Modules touched:** `:app` (`com.envi.wispr.paste` and `:app` unit tests only).
- **Modules NOT touched:** `:audio`, `:asr`, `:vad`, `:polish`, `:llama-android`, `history/`, `providers/`, `telemetry/`, `cleanup/`, `vocabulary/` (`DictionaryEditWatch.kt` untouched), `ui/` (`DictationSessionCoordinator`, `SessionFinalizer`, `AppShell`).
- **Rollback:** Revert the single PR/commit (`git revert <merge_sha>`) cleanly restores `SamsungNotesBody.kt` and prior `paste/` files with zero Room/DataStore migrations or setting changes.

## 13. Ship criteria specific to THIS change

**Target:** Pass if floating bubble appears and commits once into Samsung Notes with 2+ checklist items without losing destination lock on note/title switch, and 0 regressions across unit tests | Verify: `./gradlew :app:testDebugUnitTest`

- [ ] Floating bubble appears inside Samsung Notes with blank body, 2+ checklist items, and reopened/rich notes under both Gboard and Samsung Keyboard on Galaxy S26 Ultra.
- [ ] Dictations insert once at the cursor in Samsung Notes body and Title, and mid-take note/title/mode switches abort insertion safely to History/clipboard.
- [ ] `./gradlew :app:testDebugUnitTest` and `scripts/measure-tests.sh` report zero failures and zero skips.
- [ ] Physical S26 Ultra Play internal testing build passes Hardware UAT (Samsung Notes + Chrome + Messages + own-app negative check).

## 13b. Known limits

1. **Launcher-based `ACTION_ASSIST` on focus-delegated editors:** Launching `VoiceInputActivity` from the side button pauses the underlying Activity, which can cause Samsung Notes (or another editor) to call `onFinishInput()` / `onStartInput()` before or during the take. Exactly as documented in `#577`, when a launch Activity restart changes `EditorInputSession.generation`, the strict destination lock fails safe to History/clipboard rather than guessing the target. (The primary floating bubble uses direct foreground service start without pausing the app.)
2. **Hardware keyboard with no soft keyboard on pure canvas (`FOCUS_INPUT` non-editable and no `isEditable` node):** Tier 1 handles hardware keyboards on any standard `EditText` / WebView editable node; a custom canvas that refuses focus-node editability while the soft keyboard is completely dismissed has no onscreen IME window signal and stays excluded to avoid false bubbles on non-editing views.
3. **Sub-canvas focus moves inside one shared `InputConnection`:** If a custom canvas app lets a user move to a completely different sub-widget while reusing the exact same `InputConnection` (`onStartInput` never fires and `FOCUS_INPUT` node identity does not change), Android exposes no distinct cursor identity to separate them; `SessionPin` treats that shared `(windowId, packageName, hostNode, generation)` as one session.
4. **Pure-canvas editors without readable `EditText` or `DictionaryEditWatch`:** When `companionBody == null`, `DictionaryEditWatch` skips edit-based auto-learning cleanly (`no_observation_target`) because there is no readable accessibility text node to corroborate surrounding edits.

## 14. Open questions

None before Gate 2; S26 hardware verification will confirm Samsung Keyboard and Gboard behavior on the Play internal build before Rung 3 merge.

## 15. Related

- Issue `#668`, Feedback `ENVIOUSWISPR-ANDROID-Z` (Sentry `7908529026`)
- Prior work: `#577` (PR `#581`), `#589`, `#592` (PR `#598`), `#662` (PR `#663`), `#141`, `#11` (PR `#540`)
- Specs & docs: `docs/enviouswispr-android-parity-spec.md` (`PAR-076`, `PAR-077`, `PAR-080`, `PAR-081`), `docs/internal/competitor-insertion-study.md`
