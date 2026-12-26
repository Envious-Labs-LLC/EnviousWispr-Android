# Issue #602 — Self-Learning Dictionary watch gaps (LinkedIn, DuckDuckGo web boxes, Chrome/Brave address bars) — 2026-12-26

GitHub issue: `#602` (folding `#495` and `#606`). Tier: MEDIUM. Status: APPROVED (founder autopilot 2026-12-26; Codex Plan Review R1 + R2 completed, zero P0/P1, R2 P2 adopted verbatim).

> **Prior context for #602:** On Play build 348–350 (S26 Ultra, 2026-12-03 to 2026-12-04), insertion delivery was fixed for LinkedIn (`#602`), Chrome/Brave address bars (`#495`, PR `#609`, PR `#610`), and DuckDuckGo web page boxes (`#606`), while self-learning dictionary observation still missed corrections in all three. An earlier 14-round branch `fix/574-watch-rearm` (`9a4dcb4e`, 2026-12-04, parked unmerged) grew to ~1,700 production lines (3,419 insertions across 11 files) and regressed Samsung Notes learning. Four days later, PR `#617` (`98deb86c`, 2026-12-08) shipped a much leaner reconnect + phone finish-signal model in `DictionaryEditWatch` (handling `onFinishInput` -> `NO_INPUT` -> `onStartInput` text-tied reconnect via `reconnectTiesToField` and off-main `focusIsOn`, plus `pinnedEditorShowsText` and strict `editorStillAgrees`). PR `#669` (`#668`, 2026-12-20) replaced `SamsungNotesBody` (removed) with `InputSessionEditor` + `CompanionEditableNode`. On `origin/main` today (2026-12-26), three bounded watch gaps remain.

## Preface — Lane + Hardware UAT declaration

**Lane:** Code
`mixed_pr: true` — detected lanes: `Code` (`app/**`) requiring `tests`, `codex-review`, `hardware-uat`; `Docs/dev-tooling` (`docs/**`) requiring `cited-symbols`.

**PAR rows closed:** none (enhances the Self-Learning Dictionary limb without altering insertion delivery contracts `PAR-079` or `PAR-080`).

**Hardware UAT:** Y. Before closing `#602`, run normal dictation takes on each claimed surface (Chrome, Brave, LinkedIn, DuckDuckGo) and record the verified write, observed correction, finish result, judge-approved saved Dictionary entry, reuse on the next dictation, and Undo on a supported device (plus Samsung Notes and Messages/WhatsApp regression checks). For this PR (`Part of #602`), emulator UAT on `EnviousWispr_Android_17` verifies Chrome `url_bar` (external) edit detection (including highlighted inline autocomplete refusal) and Google Messages control; physical Galaxy S26 Ultra pass gates closing `#602` per surface.

## Preface — User Rubric

1. **Who is this user in this moment?** Diana Foster, senior PM, drafting a quick LinkedIn post or searching in Chrome's address bar on her Galaxy S26 Ultra between meetings. Thirty seconds ago she dictated a sentence containing a product or colleague's name; thirty seconds from now she wants to fix the spelling once and move on, expecting EnviousWispr to remember that spelling next time.
2. **Why would they want this?** *"I turned on Self-Learning Dictionary and fixed the name right in the box — why does it remember my fixes in WhatsApp and Gmail, but never when I fix a word in Chrome's search bar, LinkedIn, or DuckDuckGo?"*
3. **How would they invoke it?** Passively during her normal edit workflow right after dictation lands; nothing extra to tap or configure.
4. **What app are they in?** LinkedIn post composer (`com.linkedin.android` (external)), DuckDuckGo web page boxes (`com.duckduckgo.mobile.android` (external)), and Chrome/Brave address bars (`com.android.chrome` (external), `com.brave.browser` (external)), plus unchanged existing apps (WhatsApp, Messages, Gmail, Samsung Notes, Samsung Internet).
5. **What is their natural input?** *"Check WisprEyes docs today"*, *"Met Kairav at the summit"*, *"Deploying to EnviousStaging tonight"*, *"Ping Saoirse about the Q1 launch"*, *"Search Parakeet Ultra Android"*.
6. **What does success feel like?** She corrects the misheard word, sees the subtle `Added to Dictionary` notice with Undo when the judge approves, and the word is spelled right on her next dictation.
7. **What does wrong-not-broken look like?** Learning either triggers from Chrome's inline autocomplete suggestion (not text she typed), saves a fix she already undid after starting a next dictation, learns from an incognito / `IME_FLAG_NO_PERSONALIZED_LEARNING` (external) box, or breaks learning or insertion in Samsung Notes.
8. **What would a power user hack around this to get?** Open the EnviousWispr app and manually type the word into the Dictionary screen, or dictate into Messages first just to train the word.
9. **What level of control would they want?** Existing control only: the single Self-Learning Dictionary switch (off by default) and the Undo pill on every learned word. No new setting or per-app toggle.

### Cross-persona check

- **Priya Ramachandran / Aaron Wu:** Search technical terms and library names in Chrome/Brave address bars and web forms constantly; silent watch misses there feel arbitrary.
- **Marcus Weber:** Edits LinkedIn drafts after dictating; wants corrections learned without losing his draft or triggering spurious learning on rewrites.
- **Dr. Elena Vasquez:** Requires strict privacy boundaries: zero new data leaves the phone, no text logged to logcat, `IME_FLAG_NO_PERSONALIZED_LEARNING` (external) and password/sensitive fields (`isLearningProtected`) MUST stay unconditionally refused — including on `PASTE`-armed watches where `EditorInfo` (external) is not yet available at write time.
- **Meera Patel / Frank Chen:** Benefit directly from zero new settings or UX changes and zero impact on insertion delivery speed or reliability.
- **Design tension resolved:** Expanding watch coverage to `PASTE`-delivered boxes and `TYPE_VIEW_TEXT_CHANGED` (external)-silent address bars vs. privacy/opt-out safety, autocomplete safety, and zero bloat. Resolved by (a) one consolidated `AwaitingBind` (proposed) path reusing PR `#617`'s `reconnectTiesToField` + off-main `focusIsOn`, with an `awaitingSession` (proposed) barrier for `PASTE` that drops pre-bind text events unread until a non-opt-out `onStartInput` binds; (b) reading text and selection together from one refreshed pinned-node copy on collapsed-caret `onUpdateSelection` callbacks (cancelling/discarding whenever a range selection arrives, and enforcing an exact refreshed-node check ahead of `NEXT_TAKE` and `sent` shortcuts before saving); and (c) leaving delegated editors (Samsung Notes) and core insertion delivery untouched.

---

## 0. TL;DR

Self-Learning Dictionary on `origin/main` already handles post-arm keyboard restarts (PR `#617`). This change adds one consolidated, surgical fix (~185 production lines across four edit-watch files) closing three code-verified watch gaps tracked in `#602`: (1) **Chrome/Brave address bars** emit zero `TYPE_VIEW_TEXT_CHANGED` (external) and zero `TYPE_VIEW_TEXT_SELECTION_CHANGED` (external) events during user edits, while firing `EditorInputSession.onUpdateSelection` on every keystroke with fresh text and selection readable via `target.node.refresh()` (proven live on `EnviousWispr_Android_17`, Chrome `149.0.7827.5`); we add a coalesced off-main `selectionRead` (proposed) fallback gated to `!sawTextEvent` (proposed), non-delegated live sessions, collapsed selection validated on the same refreshed node snapshot (blocking highlighted autocomplete), and an unconditional exact-text node recheck before saving (ahead of `NEXT_TAKE` and `sent` shortcuts). (2) **DuckDuckGo web boxes** land by `Evidence.NODE`-verified `PASTE` with an unambiguous `ObservedInsertion`, yet `AccessibilityInsertionRunner.tryPendingInsertion` refuses to arm (`route_not_commit` (removed)); we arm through one shared `AwaitingBind` (proposed) path with `awaitingSession = true` so zero edit text is read until a non-opt-out, text-tied, focus-proven `onStartInput` binds. (3) **Pre-verification `COMMIT` finish/restart** (code-verified gap in `EditorInputSession.observationGeneration` when a `COMMIT` field finishes or restarts before `Tick.Verified`) reuses the exact same `AwaitingBind(awaitingSession = false)` path; whether LinkedIn on current `origin/main` hits this stage or already works via PR `#617` is **not yet verified on S26**, so LinkedIn closure awaits an S26 trace and this PR uses `Part of #602`. Zero changes to `EditorTargetTracker.kt`, `InputSessionEditor.kt`, `InsertionAttempt.kt`, `AccessibilityInsertionRules.kt`, or Samsung Notes.

---

## 1. Problem

Issue `#602` tracks three surfaces where dictated words land and verify, yet corrections were missed:

1. **Chrome and Brave address bars (`com.android.chrome` (external), `com.brave.browser` (external), `#495` Build 350 on S26 + live Android 17 emulator probe 2026-12-26):**
   - Build 350 S26: words land `VERIFIED` via `COMMIT` and the watch arms (`Watching edits fieldChars=47 insertedChars=47`), then expires `deadline_passed state=no_candidate` with zero text events logged.
   - Live probe on `EnviousWispr_Android_17` (API 37.2, Chrome `149.0.7827.5`, Gboard, `origin/main` `1d96cc53`, 2026-12-26, both `uiautomator events` (external) and a `TYPES_ALL_MASK` (external) / `notificationTimeout=0` `PasteAccessibilityService` probe, with Google Messages as positive control):
     - **ZERO** `TYPE_VIEW_TEXT_CHANGED` (external) and **ZERO** `TYPE_VIEW_TEXT_SELECTION_CHANGED` (external) events fired during commit, `input keyevent` (external) deletion/typing (`Check wispr today` -> `Check whisper today`), or Gboard taps (Messages control fired both on every keystroke).
     - Only `TYPE_WINDOW_CONTENT_CHANGED` (external) / `TYPE_VIEW_SCROLLED` (external) / `TYPE_VIEW_ACCESSIBILITY_FOCUSED` (external) fired, all from `omnibox_suggestions_dropdown` (external), zero from `url_bar` (external).
     - **`EditorInputSession.onUpdateSelection` fired on 100% of keystrokes** (6 cursor moves, 5 deletes, 7 keyevent letters, 4 Gboard taps) on the same `generation` with exact `old`/`new`/`cand` indices.
     - **100% of `onUpdateSelection` callbacks** showed `pinnedUrlBarNode.refresh() == true` (`cachedRefresh=true`) with the exact updated `text` and `sel` immediately. Note: the probe exercised collapsed-caret edits only; highlighted inline autocomplete suffixes (`start != end`) must be refused directly from the refreshed node snapshot and verified explicitly.
     - During Gboard taps, `service.findFocus(FOCUS_INPUT)` frequently returned a Gboard node rather than `url_bar` (external), confirming that refreshing the pinned node copy (not calling `findFocus`) is the reliable read.
2. **DuckDuckGo web page boxes (`com.duckduckgo.mobile.android` (external), `#606` Build 348–349 on S26):**
   - Stop window ends WebView's input session (`Commit route not eligible: input not started`).
   - Delivery succeeds via `PASTE` (`Insertion completed via PASTE after 2 attempt(s)`, `evidence=NODE`) and `InsertionAttempt.judge` (`InsertionAttempt.kt:511-513`) already computes an unambiguous `attempt.observation`.
   - `AccessibilityInsertionRunner.tryPendingInsertion` (`AccessibilityInsertionRunner.kt:286-296`) requires `tick.route == InsertionRoute.COMMIT` and logs `Not watching: check=route_not_commit route=PASTE`.
3. **LinkedIn post composer (`com.linkedin.android` (external), `#602` Build 348–349 on S26 — current `main` failure stage unverified):**
   - Build 349 (Dec 4, pre-PR `#617`) recorded `route=COMMIT evidence=NODE outcome=VERIFIED attempts=2` with LinkedIn finishing its input session ~2 ms after commit; the issue comment notes the restart came *after* arming and ended the pre-`#617` watch with `input_session_changed`.
   - PR `#617` (`98deb86c`, Dec 8) already added post-arm `inputFinished` -> `NO_INPUT` -> `inputStarted` reconnect support. However, `EditorInputSession.observationGeneration` (`EditorInputSession.kt:76-82`) still returns `null` (`no_input_generation`) if a `COMMIT` field finishes or restarts *before* `Tick.Verified` runs (for example, Build 348 saw `Input finished on the pipe` ~0.1 s after commit while multi-attempt verification ran).
   - **Honest status:** Whether LinkedIn on current `origin/main` already learns via PR `#617`, fails at pre-verification `no_input_generation`, or fails at reconnect (`not_tied` / `focus_not_on_field`) is **NOT VERIFIED** on S26 yet. Because pre-verification `COMMIT` recovery shares the exact same `AwaitingBind` (proposed) path as `PASTE` (~12 lines in `resolveWatchStart` (proposed)), we include it cleanly here and require an S26 LinkedIn reproduction recording verified route, watch-arm result, input-session generations, and reconnect result before claiming LinkedIn fixed or closing `#602`.

---

## 2. Goals & non-goals

### 2.1 Goals
- Observe edits in non-delegated, live-session fields that suppress `TYPE_VIEW_TEXT_CHANGED` (external) (Chrome/Brave address bars) via a coalesced off-main `selectionRead` (proposed) triggered by `EditorInputSession.onUpdateSelection` only while `sawTextEvent` (proposed) is false, validating a known collapsed selection on the same refreshed node snapshot (blocking highlighted autocomplete) and enforcing an unconditional exact-text refreshed-node check immediately before saving (ahead of `NEXT_TAKE` and `sent` shortcuts).
- Arm `DictionaryEditWatch` through one shared `AwaitingBind` (proposed) path for (a) non-delegated `Evidence.NODE`-verified `PASTE` with an unambiguous `ObservedInsertion` (DuckDuckGo web boxes), held in `awaitingSession` (proposed) so zero edit text is read until a non-opt-out, text-tied, focus-proven `onStartInput` binds, and (b) non-delegated `COMMIT` whose captured non-opt-out session finished or restarted before `Tick.Verified`.
- Keep production diff small (`<= 350` lines; target ~185 lines), zero changes to core insertion delivery, zero changes to Samsung Notes / delegated `InputSessionEditor` behavior, and zero idle timers or background polling (`no-idle-cost`).

### 2.2 Non-goals
- No changes to insertion routing, `commitText` (external), `ACTION_PASTE` (external), clipboard staging/restore, `InsertionAttempt`, `AccessibilityInsertionRules`, `EditorTargetTracker`, `InputSessionEditor`, or `CompanionEditableNode`.
- No package-name allowlists or hardcoded checks for LinkedIn, DuckDuckGo, Chrome, or Brave.
- No refocus or delivery changes for DuckDuckGo's address bar (decided 2026-12-04 in `#606`: stays clipboard fallback).
- No change to WhatsApp's prompt caret rule (`#589`, already merged in PR `#688`).
- No change to `DictionaryEditWatch`'s existing active `COMMIT` watch path when `TYPE_VIEW_TEXT_CHANGED` (external) arrives normally.

---

## 2.5 Grounding brief — MANDATORY before §3

### 1. Trace producer → owner → consumer, end to end

Command run: `/usr/bin/grep -rn -E '(onObservedInsertion|armDictionaryWatch|observationGeneration|DictionaryEditWatch|DictionaryEditTarget|keepsWatchOnInputChange|reconnectTiesToField|pinnedObservationTarget)' app/src/`

1. **Observation production:** `InsertionAttempt.judge` (`InsertionAttempt.kt:488-514`) already builds `attempt.observation` for BOTH `COMMIT` (`windowObservation` at `:488`, `rescueCommitMissWithNode` at `:535`, `nodeObservation` at `:512`) and `PASTE` (`nodeObservation` at `:512`, strictly when `evidence == Evidence.NODE` and `judgement == Judgement.VERIFIED`).
2. **Handoff to service:** `AccessibilityInsertionRunner.tryPendingInsertion` (`AccessibilityInsertionRunner.kt:274-300`) runs on main on `Tick.Verified`. Today (`:286`), `val verifiedSession = pending.commitSession?.takeIf { tick.route == InsertionRoute.COMMIT }` blocks every `PASTE` verification (`route_not_commit`).
3. **Arming:** `PasteAccessibilityService.armDictionaryWatch` (`PasteAccessibilityService.kt:530-544`) checks `DictionaryConsent.allowed`, `dictionaryTakeId == takeId`, `tracker.pinnedObservationTarget()` (`EditorTargetTracker.kt:365-391`, which already rejects `isLearningProtected()` and sets `eventHost != null` for delegated Tier-2 editors), own-package exclusion, and `editorInputSession?.observationGeneration(packageName, captured)` (`EditorInputSession.kt:76-81`).
4. **Live watch & signals:** `DictionaryEditWatch` (`DictionaryEditWatch.kt:54-1335`) receives:
   - `onTextChanged(event)` from `PasteAccessibilityService.onAccessibilityEvent` (`PasteAccessibilityService.kt:582-585`),
   - `onSelection(generation, ...)` from `EditorInputSession.onUpdateSelection` (`EditorInputSession.kt:84-90`),
   - `inputStarted(packageName, generation, optsOutOfLearning, readField)` from `EditorInputSession.onStartInput` (`EditorInputSession.kt:92-106`),
   - `inputFinished()` from `EditorInputSession.onFinishInput` (`EditorInputSession.kt:108-117`),
   - `finishForNextTake()` from `PasteAccessibilityService.noteDictionaryTake` (`PasteAccessibilityService.kt:267-275`).
5. **Consumer:** Finished claims flow via `onFinished = ::learnDictionaryEdit` (`PasteAccessibilityService.kt:372,410-523`) -> language check -> `:dictionary` judge -> `DictionaryConsent.saveIfCurrent` -> `CustomTermRepository.saveLearned` -> `DictionaryUndoNotice.show`. No changes needed downstream of `DictionaryEditWatch`.

### 2. Find the existing authority before proposing one

- **Input session liveness & opt-out:** `EditorInputSession` (`EditorInputSession.kt`) + `InputSessionGate` (`InputSessionEditor.kt:43-97`) already own `generation`, `livePackage`, `currentInputEditorInfo`, `optsOutOfLearning`, and `getInitialSurroundingText`. Extended in place; no new manager class.
- **Edit observation & reconnect:** `DictionaryEditWatch` (`DictionaryEditWatch.kt`) already owns `NO_INPUT`, `reconnectTiesToField`, `reconnected`, `sourceSlot`, `queuedEvents`, `pinnedEditorShowsText`, and `editorStillAgrees`. Extended in place; no parallel `EditWatchRearm` (removed) class.
- **Target identity & focus check:** `EditorTargetTracker.pinnedObservationTarget` and `inputFocusIsOn` (`EditorTargetTracker.kt:354-391`) remain the single owner, untouched.
- **Observation eligibility:** `InsertionAttempt.observation` and `AccessibilityInsertionRules.observation` remain the single owner of span verification, untouched.

### 3. Read prior attempts and live direction

- **`fix/574-watch-rearm` (`9a4dcb4e`, 2026-12-04, parked unmerged):** Built before PR `#617` existed. Attempted to prove identity across restarts via a separate 726-line `EditWatchRearm` (removed) state machine, `ContinuityRecord` (removed) tracking across focus/window events, settle holds, re-proof loops, and a `CustomTermRepository` save-transaction veto hook. Grew to ~1,700 production lines over 14 rounds and regressed Samsung Notes' focus host.
- **PR `#617` (`98deb86c`, 2026-12-08, merged):** Settled the canonical reconnect proof on `origin/main` (commits `23608c43`, `6a4dcf4a`): tie `onStartInput` by `EditorInfo.getInitialSurroundingText` whole-field text equality (`reconnectTiesToField`, `<= 1,024` chars), verify focus off-main via `inputFocusIsOn` without toggling `AccessibilityCache`, require `pinnedEditorShowsText` at claim confirmation, and enforce strict `editorStillAgrees` at save.
- **Issue `#602` direction (2026-12-04 & 2026-12-16):** Keep the existing active watch untouched; add a small bounded wait-for-restart / verified-paste path without regressing Samsung Notes; confirm Chrome/Brave address-bar event silence with an event dump before adding selection-driven reads.
- **Catalog & `#606` settled decisions:** `macos-3101-grade-not-remove-routes` (weak vs strong evidence bars kept); `macos-2705-paste-must-haves` (zero paste regression); `#606` 2026-12-04 ruling (DuckDuckGo address bar keeps clipboard fallback — out of scope).

### 4. Name the lifecycle, trust and process boundaries a naive design would miss

- **Main thread vs off-main (`#561`):** `EditorInfo.getInitialSurroundingText` (external) is pure in-memory (no IPC) and safe on main; `AccessibilityNodeInfo.refresh()` and `findFocus` are blocking Binder IPC and MUST run off-main on `sourceScope` under `sourceSlot`.
- **Delegated editors (Samsung Notes, `#668`):** `target.eventHost != null` ties source checks to the exact captured `SessionPin` generation. Delegated targets MUST keep `Live`-only `COMMIT` arming and MUST NEVER enter `AwaitingBind` (proposed) or `selectionRead` (proposed).
- **Opt-out privacy boundary (`IME_FLAG_NO_PERSONALIZED_LEARNING` (external)):** On `PASTE`, no `EditorInfo` (external) has been vetted at write time. Under `awaitingSession = true`, `onTextChanged` drops events unread while `pendingGeneration == null` (and any edit to the target before `onStartInput` causes `reconnectTiesToField` to fail closed if `onStartInput` ever follows), and queues events unread only during `pendingGeneration != null` (after `onStartInput` already proved `!optsOutOfLearning` and `reconnectTiesToField`), draining them only after off-main `focusIsOn` confirms.
- **Race between `selectionRead` (proposed) and `TYPE_VIEW_TEXT_CHANGED` (external):** Discarding the `selectionRead` delivery whenever `sawTextEvent || queuedEvents.isNotEmpty()` ensures a real text event arriving mid-read never hits `before_text_mismatch`.
- **Chrome inline autocomplete (`start != end`):** A delayed `selectionRead` started on a collapsed caret could race a highlighted autocomplete suffix arriving right after. Cancelling any posted `selectionRead` on `start != end`, bumping `selectionSequence` (proposed) to discard any in-flight read superseded by a range selection, AND reading text + selection together from one refreshed `AccessibilityNodeInfo` copy (accepting only a known, collapsed selection `textSelectionStart >= 0 && textSelectionStart == textSelectionEnd && textSelectionStart <= foldedAfter.length`) closes both sides of this window.
- **Undo during judging on `TYPE_VIEW_TEXT_CHANGED` (external)-silent fields:** Because Chrome emits no text events, `guardFix` cannot observe an undo while the judge runs — including after a `NEXT_TAKE` finish. Running the refreshed unprotected exact-text check in `editorStillAgrees` AHEAD OF `current.sent || current.signal?.trigger == NEXT_TAKE || current.endedByNextTake`, and bypassing `clearSeen` / `current.sent` in `stillWanted` whenever `current.usedSelectionRead` is true, closes this hole completely.
- **Chrome `X` clear button vs chat Send:** On the selection-read path, an empty or hint-showing node cancels with `field_cleared_before_fix` instead of calling `finishSend`.
- **Service teardown / `no-idle-cost`:** `cancel()` removes `selectionRead` (proposed) callbacks alongside `expire`, `settle`, and `depart`. `onInterrupt`, `onUnbind`, and `onDestroy` already call `dictionaryWatch?.cancel(...)`.

### 5. Prove the high-risk premises

- **Premise 1 (Chrome `url_bar` (external) emits zero text events, 100% `onUpdateSelection` + fresh `node.refresh()`):** Proven empirically on `EnviousWispr_Android_17` (Chrome `149.0.7827.5`, Gboard) on 2026-12-26 (`chrome-urlbar-probe602-logcat.txt`): 0 `TYPE_VIEW_TEXT_CHANGED` (external), 0 `TYPE_VIEW_TEXT_SELECTION_CHANGED` (external), 22/22 `onUpdateSelection` callbacks on `gen=13` with `cachedRefresh=true` matching exact edited text and selection (`Check wispr today` -> `Check whisper today`).
- **Premise 2 (`InsertionAttempt` already builds `attempt.observation` on `PASTE`):** Verified at `InsertionAttempt.kt:511-513` and `AccessibilityInsertionRules.kt:279-307` (`observation()` does not gate on `Action.COMMIT`).
- **Premise 3 (`EditorInfo.getInitialSurroundingText` (external) is in-memory, no IPC):** Confirmed in Android framework design and already called on main in `EditorInputSession.kt:100-103` (PR `#617`).
- **Premise 4 (`EditorTargetTracker.pinnedObservationTarget` distinguishes delegated editors via `eventHost != null` and rejects protected fields):** Verified at `EditorTargetTracker.kt:365-391`.
- **Premise 5 (Drift guards checked before design):** `PasteServiceShapeTest`, `EditWatchKeepsWatchingTest`, `PhoneFinishSignalsTest`, `EditWatchSpacesTest`, `ComponentMemberVisibilityTest`, and `InputSessionEditorTest` all read and their exact invariants preserved.

---

## 3. Design

One consolidated pending-bind path + one selection-snapshot fallback across four edit-watch files (~185 production lines total):

### 3.1 `EditorInputSession` — `WatchStart` (proposed) & `observationStart` (proposed)
1. Add `val optsOutOfLearning: Boolean = false` to `EditorInputSession.Captured`, populated in `capture()` as `currentInputEditorInfo?.let(::optsOutOfLearning) ?: true` (fail-closed if null).
2. Add `private var lastOptOutGeneration: Long = 0L`, set to `generation` inside `onStartInput` whenever `optsOutOfLearning(attribute)` is true.
3. Extract `private fun initialSurrounding(info: EditorInfo): Pair<Int, String?>` sharing the exact `info.getInitialSurroundingText(RECONNECT_TEXT_CHARS, RECONNECT_TEXT_CHARS, 0)` call with `onStartInput`.
4. Add `internal data class PendingSessionStart(val generation: Long, val readField: () -> Pair<Int, String?>)` (proposed), `internal sealed interface WatchStart` (proposed) with **3 cases** (`Live(generation: Long)`, `AwaitingBind(awaitingSession: Boolean, currentStart: PendingSessionStart? = null)` (proposed), `Refused(check: String)`), and pure `internal fun resolveWatchStart(...)` (proposed), called by `EditorInputSession.observationStart(packageName, delegated, captured, writeGeneration)` (proposed):
   - **`delegated == true` (Samsung Notes):** ONLY returns `WatchStart.Live(generation)` when `captured != null` and `observationGeneration(packageName, captured) != null`, else `WatchStart.Refused("no_input_generation")`. Identical to today.
   - **`captured != null` (`COMMIT`):**
     - Live & non-opt-out -> `WatchStart.Live(generation)` (existing active watch untouched).
     - `captured.optsOutOfLearning || lastOptOutGeneration > captured.generation` -> `WatchStart.Refused("input_opts_out_of_learning")`.
     - No live session (`!currentInputStarted || livePackage == null`) -> `WatchStart.AwaitingBind(awaitingSession = false, currentStart = null)`.
     - Live session on `packageName`: if `currentEditorInfo == null || optsOutOfLearning(info)` -> `WatchStart.Refused("input_opts_out_of_learning")`; else -> `WatchStart.AwaitingBind(awaitingSession = false, currentStart = PendingSessionStart(generation, readField))`.
     - Live session on another package -> `WatchStart.Refused` with `input_session_in_other_app` (proposed).
   - **`captured == null` (`Evidence.NODE`-verified `PASTE`):**
     - `lastOptOutGeneration > writeGeneration` -> `WatchStart.Refused("input_opts_out_of_learning")`.
     - No live session -> `WatchStart.AwaitingBind(awaitingSession = true, currentStart = null)`.
     - Live session on `packageName`: if `currentEditorInfo == null || optsOutOfLearning(info)` -> `WatchStart.Refused("input_opts_out_of_learning")`; else -> `WatchStart.AwaitingBind(awaitingSession = true, currentStart = PendingSessionStart(generation, readField))`.
     - Live session on another package -> `WatchStart.Refused` with `input_session_in_other_app`.

### 3.2 `AccessibilityInsertionRunner` — observe `Evidence.NODE`-verified `PASTE`
1. Record `val startGeneration: Long` (proposed) on `PendingInsertion` in `requestInsertion` from `inputSession()?.generation ?: 0L` (zero changes to `ServiceEditor.send` or `ServiceEditor.paste`).
2. Extract pure `internal fun observationArmSkipReason(route, evidence, hasCommitSession, hasObservation)` (proposed) returning `null` when eligible (`COMMIT` with `commitSession` + `observation`, OR `PASTE` with `Evidence.NODE` + `observation`) and the exact content-free skip code otherwise (`paste_not_node_verified` (proposed), `no_verified_commit_session`, `no_observation`).
3. Pass `(owner, observed, tick.route, verifiedSession, pending.startGeneration)` to `onObservedInsertion`.

### 3.3 `PasteAccessibilityService.armDictionaryWatch`
Dispatch exhaustively (no `else`) over `WatchStart` (proposed):
- `WatchStart.Live` -> `dictionaryWatch.arm(evidence, target, start.generation, takeId)` (unchanged).
- `WatchStart.AwaitingBind` -> `dictionaryWatch.arm(evidence, target, DictionaryEditWatch.NO_INPUT, takeId, reconnected = true, awaitingSession = start.awaitingSession)`, and if `start.currentStart != null`, immediately feed `dictionaryWatch.inputStarted(packageName, start.currentStart.generation, optsOutOfLearning = false, start.currentStart.readField)` into the one existing bind path.
- `WatchStart.Refused` -> `skip(start.check)`.

### 3.4 `DictionaryEditWatch` — `awaitingSession` (proposed) barrier + `selectionRead` (proposed) fallback
1. **`awaitingSession` (proposed) on `Observation` (single pending-bind path):**
   - Added as default-false parameters on `arm(..., reconnected: Boolean = false, awaitingSession: Boolean = false)` so existing callers and active `COMMIT` behavior are unchanged. `NO_INPUT` becomes `internal const val`.
   - In `onTextChanged`, right after the early metadata filter (`eventTime`, `windowId`, `packageName`) and BEFORE `isFoldedNoOp` (so zero event text is inspected on main): if `current.awaitingSession`, handle via `handleAwaitingSessionTextEvent` (proposed):
     - If `current.pendingGeneration != null` (a non-opt-out, text-tied `inputStarted` is currently verifying `focusIsOn` off-main): queue the unread event copy into `current.queuedEvents` (bounded by `MAX_QUEUED_EVENTS = 16`, else `cancel("text_events_overflow")`).
     - Else (`pendingGeneration == null`, no qualifying `onStartInput` yet): drop the event unread (`once(current, "Ignored text event: check=awaiting_input_session")`, `awaiting_input_session` (proposed)) with zero source IPC and zero text read. (If the user edited the target field before `onStartInput`, any later `onStartInput` fails `reconnectTiesToField` closed against the original pasted `current.text`!)
   - In `inputStarted`, when `focusIsOn` returns `true` on main: clear `current.awaitingSession = false`, set `current.inputGeneration = generation` and `current.reconnected = true`, log `Kept watching: check=input_restarted_on_same_field`, and call `readNext(current)` so any edit queued during `focusIsOn` replays in exact arrival order.
   - If `inputFinished` or a superseding `inputStarted` arrives while `current.awaitingSession && current.queuedEvents.isNotEmpty()`, cancel with `edited_before_input_session` (proposed) (queued edits happened under an unproven session).
2. **`selectionRead` (proposed) fallback for `TYPE_VIEW_TEXT_CHANGED` (external)-silent editors (Chrome/Brave address bars):**
   - Fields on `Observation`: `sawTextEvent` (proposed), `usedSelectionRead` (proposed), `selectionReadBefore` (proposed), `selectionReadDirty` (proposed), `selectionReadPending` (proposed), `selectionSequence` (proposed) (`Int = 0`), `selectionIsRange` (proposed) (`Boolean = false`), `lastSelectionCoords` (proposed) (`SelectionCoords?` (proposed)).
   - Whenever `accept()` accepts a target `TYPE_VIEW_TEXT_CHANGED` (external): set `current.sawTextEvent = true`, clear `selectionReadPending`/`selectionReadDirty`, and `main.removeCallbacks(selectionRead)` (normal apps immediately disable the fallback).
   - Inside `onSelection(...)`, BEFORE `val candidate = current.candidate ?: return`:
     - If `start != end`: set `current.selectionIsRange = true`, bump `++current.selectionSequence`, cancel any posted `selectionRead` (`main.removeCallbacks(selectionRead); current.selectionReadPending = false; current.selectionReadDirty = false`) — guaranteeing that a highlighted autocomplete suggestion cancels pending reads AND invalidates any in-flight read started from an earlier collapsed caret.
     - Else (`start == end`): set `current.selectionIsRange = false`, and if `!current.sawTextEvent && current.target.eventHost == null && !current.awaitingSession`: record `lastSelectionCoords`, and via `maybeScheduleSelectionRead` (proposed):
       - If `sourceReadInFlight`: set `current.selectionReadDirty = true` (coalesced follow-up read when the current read finishes in `readNext`).
       - Else if `!current.selectionReadPending`: set `current.selectionReadPending = true` and `main.postDelayed(selectionRead, SELECTION_READ_DELAY_MS)` (`50L` ms — gives normal apps' `notificationTimeout = 0` `TYPE_VIEW_TEXT_CHANGED` priority while keeping continuous typing in Chrome responsive).
   - `selectionRead` (proposed) runnable -> `readSelectionNode(current)` (proposed):
     - Captures `val seq = current.selectionSequence` and `val gen = current.inputGeneration` on main.
     - Runs off-main on `sourceScope` under the same `sourceSlot` + single-shot `deliver` atomic release pattern as `readSource`.
     - From **ONE** refreshed private copy `AccessibilityNodeInfo.obtain(current.target.node)` (`selectionReadNodeText` (proposed)): checks `authorized()` before and after `refresh()`, checks `!copy.isLearningProtected()` (if protected -> `cancel("protected_field")`), `copy.isEditable`, same `windowId` and `packageName`, `!copy.isShowingHintText`, reads `foldedAfter = foldSpaces(copy.text?.toString().orEmpty())` AND `selStart` (proposed) (`copy.textSelectionStart`) and `selEnd` (proposed) (`copy.textSelectionEnd`) together, and accepts ONLY a known, collapsed selection in that snapshot (`selStart >= 0 && selStart == selEnd && selStart <= foldedAfter.length`). Returns sealed `SelectionNodeRead` (proposed): `Protected`, `ShowingHint` (proposed), `RangeOrUnknown` (proposed), `Unavailable`, or `CollapsedText(foldedAfter, selStart)`.
   - Back on main (`acceptSelectionText` (proposed)):
     - Discard if `watch !== current || current.deciding || current.sawTextEvent || current.queuedEvents.isNotEmpty() || current.awaitingSession || current.selectionIsRange || seq != current.selectionSequence || gen != current.inputGeneration`.
     - If `!current.target.isCurrent()` -> `cancel("target_not_current")`.
     - If `Protected` -> `cancel("protected_field")`.
     - If `ShowingHint` or `after.isEmpty()` -> `cancel("field_cleared_before_fix")` (never treat Chrome's `X` clear button as Send).
     - If `RangeOrUnknown` or `Unavailable` -> ignore (never admit highlighted autocomplete or stale/missing node).
     - If `after.length > FinishedEditCandidate.MAX_FIELD_CHARS` -> `cancel("field_over_limit")`.
     - If `after != current.text`: record `current.selectionReadBefore = current.text`, `current.usedSelectionRead = true`, feed `(current.text, after, range = null)` through `trackRegion` + `FinishedEditCandidate.scan` + `FixAnchor` + `scheduleSettle`, and re-apply `lastSelectionCoords` (or `selStart`) against the updated text/candidate.
   - Late `TYPE_VIEW_TEXT_CHANGED` catch-up: if `accept()` receives a real `TYPE_VIEW_TEXT_CHANGED` where `current.usedSelectionRead && read.first == current.selectionReadBefore && read.second == current.text`, mark `current.sawTextEvent = true` and return cleanly instead of failing with `before_text_mismatch`.
   - **Unconditional exact-text save verification for selection-snapshot claims:**
     - In `editorStillAgrees(current)`, **AHEAD OF** `if (current.sent || current.signal?.trigger == NEXT_TAKE || current.endedByNextTake) return true`:
       if `current.usedSelectionRead`, require `current.target.isCurrent() && node.refresh() && !node.isLearningProtected() && !node.isShowingHintText && text.isNotEmpty() && text == current.text` (abstaining if the user undid the fix, started a next take that changed the field, or navigated away before save).
     - In `stillWanted`, right after `val editorAgrees = ...`: `if (current.usedSelectionRead) return@stillWanted clearOk() && standing() && editorAgrees` (bypassing both the `CLEAR_ARRIVAL_WAIT_MS` empty-editor wait and the `current.sent` fallback!).
   - Flush eligible pending/in-flight selection reads at next-take start and keyboard finish (`flushSelectionRead` (proposed)). On `inputFinished()`, drain the final read through `whenDrained` before changing `inputGeneration` to `NO_INPUT`, applying the deferred finish only if the same watch and generation still own it (`watch === current && !current.deciding && current.inputGeneration == liveGen && current.pendingGeneration == null`). Add a lifecycle test that queues the final character of a correction, finishes input before the read returns, and verifies that the final character reaches the correction candidate before the finish transition.
   - In `cancel()`: `main.removeCallbacks(selectionRead)` and clear `selectionReadPending`/`selectionReadDirty` (`no-idle-cost`).

### Alternatives rejected
- **Reusing `fix/574-watch-rearm`'s `ContinuityRecord` (removed) / settle-hold / Room veto architecture:** Rejected — 1,700 lines, 14 unmerged rounds, regressed Samsung Notes, and superseded by PR `#617`'s text-tied `reconnectTiesToField` + `pinnedEditorShowsText` + strict `editorStillAgrees` model.
- **Calling `currentInputConnection.getSurroundingText()` (external) on main inside `onUpdateSelection` for Chrome `url_bar` (external):** Rejected — synchronous Binder IPC on the accessibility service's main thread violates `#561` ANR discipline and does not verify the pinned node's protection flags. Off-main `target.node.refresh()` under `sourceSlot` is non-blocking and validates text, protection, and collapsed selection on one refreshed snapshot.
- **Hardcoding `com.android.chrome` / `com.brave.browser` / `url_bar` (external):** Rejected — violates `gate-on-capability-not-identity-literal`; gating on `!sawTextEvent && eventHost == null` with single-snapshot collapsed selection validation is general, capability-driven, and zero-cost for every normal editor.

---

## 3b. MANDATORY for placement-affecting plans — ownership justification

Not placement-affecting: every addition stays inside its existing owner (`EditorInputSession` owns session state and opt-out checks, `AccessibilityInsertionRunner` owns post-verification arming dispatch, `PasteAccessibilityService` owns watch wiring, and `DictionaryEditWatch` owns observation state and off-main node reads). Zero new coordinators, singletons, services, or processes.

---

## 4. MANDATORY — contract deltas

- **`EditorInputSession.Captured`:** gains `val optsOutOfLearning: Boolean = false` (populated fail-closed in `capture()` from `currentInputEditorInfo`). Semantic meaning: whether the input session opted out of personalized learning at capture time.
- **`EditorInputSession.WatchStart` (proposed) & `observationStart` (proposed):** replaces the single nullable `Long?` return of `observationGeneration` at `PasteAccessibilityService.armDictionaryWatch` (keeping `observationGeneration` intact for live/delegated checks). Semantic meaning: explicit 3-case sealed decision (`Live`, `AwaitingBind`, `Refused`).
- **`AccessibilityInsertionRunner` `onObservedInsertion`:** signature widens from `(String, ObservedInsertion, EditorInputSession.Captured)` to `(String, ObservedInsertion, InsertionRoute, EditorInputSession.Captured?, Long)`. Semantic meaning: now also fires for `Evidence.NODE`-verified `PASTE` takes with unambiguous `ObservedInsertion`, carrying `captured = null` and `startGeneration`.
- **`DictionaryEditWatch.arm`:** gains optional `reconnected: Boolean = false, awaitingSession: Boolean = false` (defaulting to existing live-`COMMIT` behavior). Semantic meaning: `awaitingSession = true` enforces a pre-session privacy barrier (zero text read until a tied non-opt-out `onStartInput` proves focus).

---

## 5. MANDATORY — end-to-end state and lifecycle audit

Population audit (every call site & state × async edge-case class):

1. **All callers of `EditorInputSession.capture()`:** `AccessibilityInsertionRunner.kt:445` (`ServiceEditor.commitEligible`) and `EditorTargetTracker.kt:525` (`pinResolvedTarget`). Both run on main with live `currentInputEditorInfo`; `capture()` sets `optsOutOfLearning` fail-closed. Enumerated; no other callers.
2. **All callers of `EditorInputSession.observationGeneration()`:** `PasteAccessibilityService.kt:541` (`armDictionaryWatch`). Now called inside `EditorInputSession.observationStart` (proposed) as the sole path for delegated editors and live `COMMIT`. Enumerated.
3. **All callers of `DictionaryEditWatch.arm()`:** `PasteAccessibilityService.kt:543` (`armDictionaryWatch`). Enumerated.
4. **All callers of `onObservedInsertion`:** `AccessibilityInsertionRunner.kt:288` (`tryPendingInsertion`), wired at `PasteAccessibilityService.kt:384`. Enumerated.
5. **All delegated (Samsung Notes) paths:** `EditorTargetTracker.kt:369-390` sets `eventHost = evidenceHost` iff `pinnedTarget?.session != null`. Checked at: (a) `observationStart` (`delegated = target.eventHost != null` -> `Live` only), (b) `keepsWatchOnInputChange` (`delegated == true -> false`), (c) `maybeScheduleSelectionRead` (`target.eventHost == null`). Enumerated; Samsung Notes cannot reach any new branch.
6. **Six async edge-case classes:**
   - **Interrupted (service interrupted/unbound/destroyed, consent toggled off):** `cancel()` removes `selectionRead` (proposed), `expire`, `settle`, `depart`, clears `queuedEvents` and `drainActions`; `authorized()` rechecked before and after off-main `refresh()` so revoked consent aborts before reading text.
   - **Deleted (pinned node gone / window closed):** `copy.refresh()` returns `false` -> `selectionRead` returns `Unavailable` (ignored); `pinnedEditorShowsText` / strict `editorStillAgrees` returns `false` -> claim refused cleanly.
   - **Mutated (field becomes password / `isAccessibilityDataSensitive` (external), or autocomplete highlights a suffix, or user undoes fix after `NEXT_TAKE`):** protection rechecked after `copy.refresh()` in `readSelectionNode`, `focusIsOn`, `pinnedEditorShowsText`, and `editorStillAgrees` -> immediate `cancel("protected_field")` or save refusal; range selection (`start != end`) cancels pending reads, bumps `selectionSequence` (proposed), and fails single-snapshot `selStart == selEnd`; undo during judging (even after `NEXT_TAKE` or `sent`) fails `editorStillAgrees` ahead of shortcuts.
   - **Concurrent (text event during `focusIsOn` while `awaitingSession`; `TYPE_VIEW_TEXT_CHANGED` (external) arriving during `selectionRead`; rapid `onSelection` burst):** all off-main reads share `sourceSlot` `AtomicBoolean` and single-shot `deliver` release on main; `awaitingSession` queues unread events only during `pendingGeneration` and drains on `focusIsOn == true`; `acceptSelectionText` yields when `queuedEvents.isNotEmpty() || sawTextEvent`; `selectionReadDirty` coalesces bursts to at most 1 follow-up read.
   - **Absent (`editorInputSession == null`, `currentInputEditorInfo == null`, `getInitialSurroundingText == null`):** fails closed (`Refused` / `reconnectTiesToField == false` -> no arm or cancel).
   - **Stale (old `focusIsOn` answer after newer `inputStarted`/`inputFinished`; old `selectionRead` after range selection, `watch` replaced, generation changed, or `deciding == true`):** guarded by `watch === current`, `pendingGeneration == generation`, `!current.deciding`, `!current.selectionIsRange`, `seq == current.selectionSequence`, and `gen == current.inputGeneration`.

---

## 6. MANDATORY — downstream consumer matrix

| Contract delta | Consumer | Current behaviour | Required behaviour | Code change? | Verified by |
|---|---|---|---|---|---|
| `Captured.optsOutOfLearning` | `EditorInputSession.observationStart` (proposed) | read `currentInputEditorInfo` at verify only | reads captured flag if session ended before verify | yes (`EditorInputSession.kt`) | `DictionaryWatchGapsTest` (proposed) |
| `Captured.optsOutOfLearning` | `EditorTargetTracker.SessionPin` | ignores field | ignores field (delegated still checks live `observationGeneration`) | no | `InputSessionEditorTest`, `DictionaryWatchGapsTest` (proposed) |
| `onObservedInsertion` 5-arg signature | `PasteAccessibilityService.armDictionaryWatch` | took 3 args (`COMMIT` only) | dispatches on 3-case `WatchStart` (proposed) | yes (`PasteAccessibilityService.kt`) | `DictionaryWatchGapsTest` (proposed), `PasteServiceShapeTest` |
| `DictionaryEditWatch.arm` default params | `PasteAccessibilityService.armDictionaryWatch` | 4 args (`Live` only) | passes `reconnected` & `awaitingSession` for `AwaitingBind` (proposed) | yes (`PasteAccessibilityService.kt`) | `EditWatchKeepsWatchingTest`, `DictionaryWatchGapsTest` (proposed) |
| `FinishedClaim` output | `PasteAccessibilityService.learnDictionaryEdit` | unchanged | unchanged — same judge, language check, consent mutex, Undo pill | no | `PhoneFinishSignalsTest`, emulator/S26 UAT |

---

## 7. MANDATORY — failure-mode × caller table

| Failure mode | Origin | Caller | What the user sees | Persisted state | Retry |
|---|---|---|---|---|---|
| Opt-out field on `PASTE` (`IME_FLAG_NO_PERSONALIZED_LEARNING` (external)) | target app `onStartInput` | `DictionaryEditWatch.inputStarted` | nothing (words already inserted; no learning) | none | no |
| Edit before `onStartInput` on `PASTE` (hardware keyboard) | target app `onTextChanged` | `DictionaryEditWatch.handleAwaitingSessionTextEvent` (proposed) | nothing (event dropped unread; any later `onStartInput` fails `reconnectTiesToField` closed) | none | no |
| Field > 1,024 chars or app omits initial surrounding text on restart | target app `onStartInput` | `DictionaryEditWatch.inputStarted` | nothing (watch cancels `not_tied`) | none | no |
| Chrome inline autocomplete highlighted (`start != end`) — before OR during `selectionRead` | Chrome `url_bar` (external) | `DictionaryEditWatch.onSelection` / `selectionReadNodeText` (proposed) | nothing (pending read cancelled, in-flight read discarded, snapshot `selStart != selEnd` rejected) | none | next collapsed selection |
| Chrome `X` clear button pressed | Chrome `url_bar` (external) | `DictionaryEditWatch.acceptSelectionText` (proposed) | nothing (watch cancels `field_cleared_before_fix`, never treated as Send) | none | no |
| User undoes fix in Chrome `url_bar` (external) while judge runs (including after `NEXT_TAKE` start) | Chrome `url_bar` (external) | `DictionaryEditWatch.editorStillAgrees` / `stillWanted` | nothing (unconditional exact-text node check refuses save ahead of `NEXT_TAKE`/`sent` shortcuts) | none | no |
| Node becomes protected mid-watch | target app | `readSelectionNode` (proposed) / `editorStillAgrees` | nothing (watch cancels `protected_field` or refuses save) | none | no |

---

## 8. MANDATORY — caller-visible signals audit

- **`WatchStart.Refused(check)` (proposed) & `observationArmSkipReason` (proposed):** content-free diagnostic log codes only (`DictionaryEdit` tag: `input_opts_out_of_learning`, `input_session_in_other_app`, `paste_not_node_verified`, `edited_before_input_session`, `awaiting_input_session`). Never shown to users, never sent over the network, never contain text.
- **`DictionaryEditWatch.Observation.awaitingSession` (proposed) & `usedSelectionRead` (proposed):** private watch-internal flags; affect only watch acceptance and unconditional save verification.
- UI / persistence / telemetry / History signals: `not present in this change` (unchanged).

---

## 9. MANDATORY — fallback source-of-truth audit

| Failure branch (§7) | Candidate expression | Source | Why authoritative here | Acceptance predicate | If none qualifies | Consumer (§6) |
|---|---|---|---|---|---|---|
| `TYPE_VIEW_TEXT_CHANGED` (external) absent during user edit (Chrome/Brave `url_bar` (external)) | `(foldedAfter, selStart, selEnd)` from ONE off-main `copy.refresh()` on `current.target.node` | pinned `AccessibilityNodeInfo` copy refreshed from target app | Proven 100% live & accurate on Android 17 Chrome `url_bar` (external) while `findFocus` bounces to Gboard; validates text, protection, and collapsed selection atomically on one snapshot | `authorized() && copy.refresh() && !copy.isLearningProtected() && copy.isEditable && sameScope && !copy.isShowingHintText && selStart >= 0 && selStart == selEnd && selStart <= foldedAfter.length && !selectionIsRange && seq == selectionSequence && !sawTextEvent && queuedEvents.isEmpty()` | discard read (or cancel `protected_field` / `field_cleared_before_fix`) | `DictionaryEditWatch` candidate/settle pipeline |
| `PASTE` with no input session at write (DuckDuckGo web boxes) | `Evidence.NODE` `ObservedInsertion` + next `onStartInput` | `InsertionAttempt.observation` + `EditorInputSession` | `observation` proves exact single splice on pinned node; `awaitingSession` (proposed) drops pre-bind text events unread until `onStartInput` proves `!optsOutOfLearning` + `reconnectTiesToField` + `focusIsOn` | `route == PASTE && evidence == NODE && observation != null` then `!optsOutOfLearning && reconnectTiesToField && focusIsOn` | refuse arm / cancel watch | `DictionaryEditWatch` |
| `COMMIT` session ended before `Tick.Verified` | `captured.optsOutOfLearning` + next `onStartInput` | `EditorInputSession` | `captured` proved `!optsOutOfLearning` at commit; next `onStartInput` proves exact field via `reconnectTiesToField` + off-main `focusIsOn` | `!captured.optsOutOfLearning && lastOptOutGeneration <= captured.generation` then `reconnectTiesToField && focusIsOn` | refuse arm / cancel watch | `DictionaryEditWatch` |

---

## 10. File-by-file changes

Production files (4 files, estimated ~185 added lines, well under the 350-line cap):
- `app/src/main/java/com/envi/wispr/paste/EditorInputSession.kt`: `Captured.optsOutOfLearning`, `lastOptOutGeneration` (proposed), `initialSurrounding` (proposed), `PendingSessionStart` (proposed), 3-case `WatchStart` (proposed), `resolveWatchStart` (proposed), `observationStart` (proposed).
- `app/src/main/java/com/envi/wispr/paste/AccessibilityInsertionRunner.kt`: `PendingInsertion.startGeneration` (proposed), `observationArmSkipReason` (proposed), widen `onObservedInsertion` to pass route, nullable captured session, and `startGeneration`.
- `app/src/main/java/com/envi/wispr/paste/PasteAccessibilityService.kt`: update `armDictionaryWatch` to dispatch exhaustively on 3-case `EditorInputSession.observationStart` (proposed).
- `app/src/main/java/com/envi/wispr/paste/DictionaryEditWatch.kt`: `NO_INPUT` visibility `internal`, optional `reconnected`/`awaitingSession` (proposed) on `arm`, `awaitingSession` pre-bind barrier (`handleAwaitingSessionTextEvent` (proposed)), `selectionRead` (proposed) fallback (`SelectionCoords` (proposed), `SelectionNodeRead` (proposed), `SelectionReadAction` (proposed), `selectionFallbackStep` (proposed), `maybeScheduleSelectionRead` (proposed), `readSelectionNode` (proposed), `acceptSelectionText` (proposed), `flushSelectionRead` (proposed), `applySelectionCoords` (proposed), `selectionReadNodeText` (proposed)), unconditional exact-text save check in `editorStillAgrees` & `stillWanted` for `usedSelectionRead` (proposed), and `selectionRead` cleanup in `cancel`.

Test files (1 new test suite, existing paste test suites preserved green):
- `app/src/test/java/com/envi/wispr/paste/DictionaryWatchGapsTest.kt` (proposed): Product Outcome + Concurrency/Lifecycle + Samsung Notes Regression + Drift Guard wiring tests covering every branch of `resolveWatchStart` (proposed), `observationArmSkipReason` (proposed), `awaitingSession` (proposed), `selectionFallbackStep` (proposed), Chrome `url_bar` (external) coalesced edit replay, highlighted inline autocomplete cancellation & snapshot rejection, `NEXT_TAKE` + Undo save refusal on selection-read claims, `X` clear refusal, and Samsung Notes isolation.

---

## 11. Testing

1. **Class of every new test:**
   - `resolveWatchStart` (proposed) matrix, `observationArmSkipReason` (proposed) matrix, `selectionFallbackStep` (proposed) + Chrome `url_bar` (external) replay, highlighted inline autocomplete refusal (both range-selection cancellation and snapshot `selStart != selEnd`), `NEXT_TAKE` + Undo save refusal, clear-button refusal, opt-out refusal, and Samsung Notes isolation tests -> **Product Outcome** (when they fail, a user's fix is missed, or an autocomplete/undo/opt-out/Samsung Notes regression occurs).
   - Multi-threaded `InputSessionGate` / `lastOptOutGeneration` / `sourceSlot` lifecycle & interleaving tests -> **Product Outcome**.
   - Source-order wiring assertions on `PasteAccessibilityService` / `DictionaryEditWatch` / `AccessibilityInsertionRunner` -> **Drift Guard** (explicitly labelled in KDoc, never counted as product coverage).
2. **What revert would turn it red?**
   - Reverting `observationArmSkipReason` (proposed) to `COMMIT`-only turns the DuckDuckGo `PASTE` test red.
   - Reverting `resolveWatchStart` (proposed) `AwaitingBind` handling turns the pre-verify restart & `PASTE` tests red.
   - Removing `captured.optsOutOfLearning` or `lastOptOutGeneration` checks turns the opt-out refusal tests red.
   - Removing range-selection cancellation or single-snapshot `selStart == selEnd` validation turns the highlighted inline-autocomplete tests red.
   - Moving `usedSelectionRead` below `NEXT_TAKE` / `sent` in `editorStillAgrees` or `stillWanted` turns the `NEXT_TAKE` + Undo save-refusal test red.
   - Removing `delegated` guards turns the Samsung Notes regression tests red.
3. **What is deliberately NOT tested in JVM, and why?**
   - Real Chrome `url_bar` (external) `AccessibilityNodeInfo.refresh()` + `InputMethod.onUpdateSelection` delivery and real highlighted omnibox suggestion behavior (Android framework Binder IPC; verified on `EnviousWispr_Android_17` emulator UAT).
   - Live LinkedIn, DuckDuckGo, and Brave apps and full judge-to-Dictionary end-to-end save/reuse/Undo on phone (verified on founder's Galaxy S26 Ultra pass before closing `#602`).

### 11.1 Hardware UAT spec

- **Subsystem:** limb (Self-Learning Dictionary edit watch).
- **Stage 1 — Emulator PR UAT (`EnviousWispr_Android_17` via `@uat-verifier`, `WISPR_SERIAL`):**
  1. Install debug APK, enable accessibility service, verify Google Messages baseline dictation + edit observation (positive control: `TYPE_VIEW_TEXT_CHANGED` (external) drives the watch normally).
  2. Drive Chrome `url_bar` (external): (a) verify editing `wispr` -> `whisper` is detected by `selectionRead` (proposed) when a real watch is armed, and (b) exercise a pending collapsed-caret read followed by a real highlighted Chrome omnibox autocomplete suggestion (e.g. typing a URL prefix that triggers inline completion) and confirm the highlighted suffix produces **zero** candidate and **zero** Dictionary entry.
- **Stage 2 — Release / `#602`-closure Hardware UAT (founder Galaxy S26 Ultra via Play `internal-testing`):**
  - Before closing `#602`, use a normal dictation take on each claimed surface — **Chrome**, **Brave**, **LinkedIn**, and **DuckDuckGo** — and record separately:
    1. Verified write (`route`, `evidence`, `outcome`), watch-arm result, input-session generations, and reconnect result.
    2. For **LinkedIn**: confirm on current `main` / this build whether the watch arms cleanly, binds across the composer's session restart, and observes a post-bind correction.
    3. For **DuckDuckGo**: require a `NODE`-verified `PASTE`, a same-field non-opt-out bind (`Kept watching: check=input_restarted_on_same_field`), and an observed post-bind correction. A verified `input_opts_out_of_learning` passes the privacy check and leaves positive DuckDuckGo learning unverified.
    4. For **Chrome/Brave**: verify both normal word correction AND highlighted omnibox autocomplete refusal AND Undo after starting a next dictation while judging is pending (asserting zero Dictionary entry saved).
    5. End-to-end customer outcome on each surface using a judge-approved correction: confirm a saved Dictionary entry, reuse on the next dictation, and Undo.
    6. Regression pass on **Samsung Notes** (checklist note) and **WhatsApp/Messages**: delivery and learning unchanged.
  - Keep `#602` open for any surface that has only intermediate logs or verified opt-out.
- **Phone state to restore afterwards:** Undo any test learned words in Dictionary; leave user data intact.

### 11.2 Other obligations

| Test | Class | Proves | Revert that turns it red |
|---|---|---|---|
| `DictionaryWatchGapsTest` (proposed): `resolveWatchStart` `AwaitingBind` for `COMMIT` finish/restart & `NODE`-verified `PASTE` + opt-out/other-app refusals | Product Outcome | Unified bind path arms safely; opt-out and other-app refuse | removing `AwaitingBind` or opt-out checks |
| `DictionaryWatchGapsTest` (proposed): `observationArmSkipReason` (`PASTE` + `NODE` allowed; `PASTE` without `NODE` refused; `COMMIT` without session refused) | Product Outcome | Only unambiguous verified observations arm | restoring `route_not_commit` |
| `DictionaryWatchGapsTest` (proposed): `selectionFallbackStep`, Chrome `url_bar` (external) coalesced replay, highlighted autocomplete cancellation & snapshot `selStart != selEnd` rejection, `X` clear refusal, late text-event catch-up | Product Outcome | Chrome edits yield `wispr -> whisper`; autocomplete never admitted; clear cancels without `finishSend`; normal `sawTextEvent` suppresses fallback | removing `selectionFallbackStep` or range checks |
| `DictionaryWatchGapsTest` (proposed): `NEXT_TAKE` + Undo save refusal on `usedSelectionRead` claims; deferred `inputFinished` flush lifecycle | Product Outcome | Unconditional refreshed-node save check runs ahead of `NEXT_TAKE` and `sent` shortcuts; final character read completes before `inputFinished` transitions to `NO_INPUT` | moving `usedSelectionRead` after shortcuts or dropping deferred `inputFinished` drain |
| `DictionaryWatchGapsTest` (proposed): Samsung Notes delegated isolation | Product Outcome | `delegated == true` refuses `AwaitingBind` and `selectionRead` | removing `delegated` / `eventHost == null` guards |
| `scripts/measure-tests.sh` full JVM unit suite (including `EditWatchKeepsWatchingTest`, `PhoneFinishSignalsTest`, `EditWatchSpacesTest`, `PasteServiceShapeTest`, `InputSessionEditorTest`, `ComponentMemberVisibilityTest`) | Product Outcome + Drift Guard | Zero regressions across entire `:app` suite (0 failures/errors/skips) | any broken invariant |
| `scripts/check-cited-symbols.py` | Drift Guard | Zero invented backticked symbols in plan | misspelled symbol |

---

## 12. Blast radius & rollback

- **Touched:** `EditorInputSession.kt`, `AccessibilityInsertionRunner.kt` (post-verification observation handoff only), `PasteAccessibilityService.kt` (`armDictionaryWatch` only), `DictionaryEditWatch.kt`, and `DictionaryWatchGapsTest.kt` (proposed) + this plan.
- **Deliberately NOT touched:** `EditorTargetTracker.kt`, `InputSessionEditor.kt`, `InsertionAttempt.kt`, `AccessibilityInsertionRules.kt`, `AccessibilityBubbleHost.kt`, `cleanup/`, `vocabulary/`, `dictionary/`, `ui/`, manifest, AIDL, Room schema, native code.
- **Rollback:** `git revert <merge-sha>` cleanly restores `origin/main` with zero migration or user-data impact.

---

## 13. Ship criteria specific to THIS change

**Target (PR merge gate — `Part of #602`):** Full JVM suite passes with 0 failures/errors/skips (`scripts/measure-tests.sh`), total production diff `<= 350` lines across the 4 edit-watch files, `codex-verdict --require-clean` passes on committed HEAD, and Android 17 emulator UAT verifies Chrome `url_bar` (external) edit detection + highlighted autocomplete refusal + Google Messages control. **Target (`#602` closure gate — S26 Ultra):** Normal dictation takes on each claimed surface (Chrome, Brave, LinkedIn, DuckDuckGo) pass Stage 2 of §11.1 (verified write, observed correction, judge-approved saved Dictionary entry, reuse on next dictation, and Undo, recorded separately per surface; keep `#602` open for any surface with only intermediate logs or verified opt-out). | Verify: `PATH="/Users/m4pro_sv/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$PATH" scripts/measure-tests.sh`, `@uat-verifier` Android 17 emulator UAT receipt, and founder S26 pass.

- [ ] Chrome address bar edit detection and highlighted inline autocomplete refusal verified on Android 17 emulator (plus Google Messages control).
- [ ] Pre-verification `COMMIT` restart and `NODE`-verified `PASTE` (`awaitingSession`) arming, opt-out refusal, `NEXT_TAKE` + Undo save refusal, and Samsung Notes isolation verified in JVM unit tests.
- [ ] Physical S26 Ultra Stage 2 pass recorded separately for Chrome, Brave, LinkedIn, and DuckDuckGo before closing `#602` (PR uses `Part of #602`).

## 13b. Known limits

- **LinkedIn current-`main` stage unverified until S26 pass:** PR `#617` already handles post-arm restarts, and `AwaitingBind(awaitingSession = false)` handles pre-verification finishes/restarts; exact LinkedIn runtime trace on current `main` awaits the founder's S26 pass.
- **DuckDuckGo WebView `IME_FLAG_NO_PERSONALIZED_LEARNING` (external):** If DuckDuckGo's WebView sets Android's no-personalized-learning IME flag on web boxes on a given version, our opt-out guard intentionally cancels the watch (`input_opts_out_of_learning`) rather than bypassing the app's privacy opt-out, leaving positive DuckDuckGo learning unverified.
- **DuckDuckGo address bar:** Keeps clipboard fallback per the 2026-12-04 `#606` decision.
- **Chrome/Brave navigation or next-take change before save:** Because `usedSelectionRead` claims require the refreshed pinned editor to still hold the exact accepted text immediately before save (ahead of `NEXT_TAKE` and `sent` shortcuts), navigating away or overwriting the field before save safely abstains rather than risking saving an undone edit.
- **Android selection-callback suppression on identical coordinates:** Android suppresses `onUpdateSelection` if an edit leaves selection and composition coordinates unchanged; the fallback covers edits that produce a callback.
- **Pre-`onStartInput` edits on `PASTE`-armed watches:** Editing a `PASTE`-delivered field before any `onStartInput` is dropped unread, and any later `onStartInput` fails `reconnectTiesToField` closed because `IME_FLAG_NO_PERSONALIZED_LEARNING` (external) cannot be checked without `EditorInfo` (external).
- **Fields > 1,024 characters on restart:** Unchanged PR `#617` limit (`RECONNECT_TIE_MAX_CHARS = 1024`).

## 14. Open questions

none

## 15. Related

- Issues: `#602`, `#495`, `#606`, `#574`, `#589`, `#668`.
- PRs: `#609`, `#610`, `#617`, `#669`, `#688`.
- Reference parked branch: `origin/fix/574-watch-rearm` (`9a4dcb4e`, pitfalls avoided).
- Android 17 emulator Chrome `url_bar` probe evidence: `/Users/m4pro_sv/Developer/AgentArtifacts/enviouswispr-android/runs/2026/12/20261226-123823-android-5h-swarm-sprint-ac86/uat/chrome-urlbar-probe602-logcat.txt`.
