# Keep the period between consecutive Casual dictations in Practice

Tier: LARGE. Status: APPROVED.

## Preface | Lane and hardware

**Lane:** Code
mixed_pr: true

Code covers release checks, tests and device validation. Docs/dev-tooling covers cited identifiers.

**PAR rows closed:** none. Protect PAR-005, PAR-076, PAR-079 and PAR-080.
**Hardware UAT:** Y. Two successive sentences in Practice and an external editor must keep one separating full stop and no automatic final stop.

## Preface — User Rubric

Marcus Weber has just installed the app and is trying two ideas in Practice before going back to Gmail and Docs. "I want to keep talking without fixing the previous sentence." He taps the bubble then speaks again in the same box. Typical input includes "This is sentence one", "This is sentence two", "Call me later", "Is that okay?" and "Bring the notes". He wants clean sentences, including when he holds the bubble for the second one. He loses trust if two sentences run together or a period appears in a draft he has edited. He would type a period or disable Casual. Keep the existing Casual and Smart insertion controls. Leave an edited or uncertain ending alone.

Priya and Dr. Elena value leaving edits intact. Frank, Diana and Meera want a clear result on the first try. Aaron needs the practice actions reachable above the keyboard. Use the same guarded join as in external editors.

**Consolidation:** Reuse the insertion attempt's existing verified window and pending full stop. No new state owner.

## 0. TL;DR

Use the exact verified append to recover an unknown position when a complete pre-write field is known and its accessibility read has yet to update. Bring the last practice action into view in short windows. Stack on #781. Prove it with paired controls and a real editor.

## 1. Problem

Build 424 inserted two sentences into Practice with no separator beyond a space. Both deliveries verified. The same first sentence joined in a different app. The short-window success screen also showed only part of Finish setup above the keyboard.

## 2. Goals & non-goals

Restore only a period already owed by the first take. Keep all model output, first-run settings, permission handling, field identity, clipboard, dictionary decisions, final punctuation, and the one-write rule unchanged. No benchmark, ship-time diagnostic or new UI design.

## 2.5 Grounding brief

1. Run the following in app/src/main/java/com/envi/wispr.

       rg -n 'CasualDelivery.resolve|rememberFullStop|pendingFullStop|landedWindow|judgeWindow|pinnedFieldKey|isCompleteDocumentEndCommitWindow'
       rg -n 'practiceLanded|wholePageScroll|Finish setup|bringIntoView' ui

   ui/TakePolishController.kt:415-445 carries the removed mark, ui/SessionFinalizer.kt:443 hands the policy to the accessibility service, paste/AccessibilityInsertionRunner.kt:200-202 gates by field and mode and :299-301,361-362 use the result. paste/InsertionAttempt.kt:330-355 anchors the first read, :572-590 verifies the second, :550-569 falls back to the accessibility node. paste/PendingFullStop.kt:51-72,88-98 requires a recognised ending and proof at the next caret.
2. paste/AccessibilityInsertionRules.kt:114-140,267-307,426-436 own anchoring, delivery proof and the complete end check. Keep that authority. A verified suffix alone cannot identify an absolute position.
3. The cross-platform Casual decision drops the final stop. #676 and #749 added same-field restoration and unknown-offset recovery with a current node. Existing paste/InsertionAttemptTest.kt:1814 exercises the latter. PAR-005 uses a real editor.
4. The app and accessibility service share the main process. Speech and polish cross service boundaries before insertion. The connection and the accessibility snapshot can update at different times. A rotation, field switch, cursor move or intervening edit invalidates any assumption of a matching current ending. The next attempt still makes its own decision.
5. A problem-only trace and local paired control found a reproducible mechanism. Phone data showed two verified commits with no absolute offsets, pre-read lengths 0 then 21 and post-read lengths 21 then 42. The period was present before Casual removed it. With only the first node read held back, the real insertion attempt produced the missing period. With a fresh node the same inputs passed. The shipped log does not record that exact node answer. ui/OnboardingScreen.kt:172-185,355-365,395-404 shows the success actions below the focused text field on a scrollable page. ui/PrivacyPage.kt:93-101 already reveals an action after layout.

## 3. Design

- On a verified ordinary COMMIT with an unknown post-write offset, check for stale baseline text before accepting node suffix recovery. Only use existing node suffix recovery for a changed non-hint node. If the node still reports the old baseline or is unavailable, use the connection only when the pre-read covers the whole known document through an unselected end caret, agrees with the baseline, and the post-read equals that entire prior text plus the actual payload. Require a non-null baseline, no selection or suffix, and no truncated prefix. Reject a reliable node caret outside the end, including a collapsed mid-field caret. Use existing space folding. Recover offset zero for the ending only. Never infer from length alone or change the delivery judgement.
- Continue to check current field, exact prior ending, fresh position, no composing word, matching gap and no selection before any join. Keep existing join verification and single-write behavior. Never teach a join to the dictionary. No period is invented for an unpunctuated first result.
- For a short, scrolling practice page after success, attach the existing bring-into-view requester to the footer buttons above the trailing spacer. After layout reveal them when Finish is enabled and the completed Practice page is short. Do not refocus the field, change text, hide the keyboard, or repeatedly force scroll. Keep existing layout and style.
- Internal phone test only: carry forward the existing separate replay utility for the next internal test build. No replay entry in the merge to main. Sync the tested app fixes back to main after phone acceptance.

## 3b. Ownership justification

The verified insertion attempt sees both reads. Moving this into Practice would bypass the shared protections. The screen owns scrolling to its own controls.

## 4. Contract deltas

An exact verified append can provide a recognised landing even when Android omits the position and the node is still old. This feeds only the pending mark. The existing delivery status does not change.

## 5. End-to-end state and lifecycle audit

| Population | Trace and action |
|---|---|
| Fresh position, unknown position, stale and missing node | InsertionAttempt.kt:585-590. Keep known proof. Require exact whole-field evidence for the new path. |
| Edited field, selection, composing, changed pin | PendingFullStop.kt:51-72 and AccessibilityInsertionRunner.kt:200. Keep refusal. |
| Clipboard, failed write, uncertain delivery, cancellation | InsertionAttempt.kt:445,572-615,717. No new proof on these paths. |
| Repeated join and process death | AccessibilityInsertionRunner.kt:162,361. Consume once in memory. |
| Rotation, keyboard, practice success | OnboardingScreen.kt:173,395. Reveal the actions once per success or short layout. |

## 6. Downstream consumer matrix

| Delta | Consumer | Before | Required | Change | Verify |
|---|---|---|---|---|---|
| Landing | Pending mark | Lost on stale node | Recover exact match | Attempt | Paired fixture |
| Join | Editor | Ordinary append | One guarded replacement | Existing | Consecutive takes |
| Observation | Dictionary | No learning from joins | Same | None | Unit test |
| Visibility | Practice | Scroll manually | Show finish action | Screen | Short viewport |

## 7. Failure-mode × caller table

| Failure | Origin | Caller | Visible result | Stored state | Retry |
|---|---|---|---|---|---|
| Stale node, complete proof | Android | Attempt | Proper separation | Digest only | None |
| Incomplete or contradictory reads | Android | Attempt | Existing safe behavior | No new evidence | No extra write |
| Keyboard reduces height | Android | Practice | Scroll to actions | No change | Manual scroll remains |

## 8. Caller-visible signals audit

Unknown offset differs from zero. A verified suffix differs from a complete document. An absent mark differs from an unknown ending. Keep the selection and current editor proofs.

## 9. Fallback source-of-truth audit

| Failure | Candidate | Source | Authority | Accept | Otherwise | Consumer |
|---|---|---|---|---|---|---|
| Missing position | Complete append | Anchored pre-read, verified connection and original baseline | Exact content | Whole unchanged prefix and payload | Existing safe fallback | Pending mark |
| Unproved next caret | None | Current field | Live editor | Existing conditions | Ordinary insertion | Writer |

## 10. File-by-file changes

| Path | Change |
|---|---|
| `app/src/main/java/com/envi/wispr/paste/InsertionAttempt.kt` | Recover the verified ending, without changing delivery verification |
| `app/src/test/java/com/envi/wispr/paste/InsertionAttemptTest.kt` | Stale and fresh controls, refusal cases |
| `app/src/main/java/com/envi/wispr/ui/OnboardingScreen.kt` | Reveal the finish action in constrained height |
| `app/src/androidTest/java/com/envi/wispr/ui/OnboardingLayoutDeviceTest.kt` | Verify the action without manually scrolling |

## 11. Testing

Product outcomes. Reverting the recovery drops the separator. Reverting the visibility change hides part of the action. No model quality comparison. Test a stale baseline that itself ends in the payload, truncated post-read prefix with verified delivery, contradictory caret and unknown baseline. With the keyboard open verify the full enabled Finish button bounds inside the viewport before any scroll. Use the existing fixture and real app.

### 11.1 Hardware UAT spec

- **Subsystem:** heart path
- **Recipe:** Local Android emulator practice with keyboard. Internal Play update to S26. Use silent-audio injection with an idle device and no headset for two consecutive dictations in Practice and an external unsent editor. Never reset the installation or send a message.
- **Expected observation:** The whole editor contains one period between the sentences, no duplicates and no automatic final period. Check actual insertion results and the visible Finish action.
- **Restore:** Remove temporary test artifacts, restore sound, vibration and changed settings. Preserve existing data.

## 12. Blast radius & rollback

The only shared change is the temporary evidence used for a later Casual join. The UI adjustment is limited to Practice. Revert the stacked fix commits together to restore previous behavior.

## 13. Ship criteria

**Target:** Pass if two verified writes in the lagging-node fixture produce exactly one separating period and no trailing period | Verify: `InsertionAttemptTest`

## 13b. Known limits

The original post-write node response was not captured. External editors can withhold field identity or complete context, in which case insertion remains conservative.

## 14. Open questions

None. The requester authorized proceeding after plan clearance, device validation and merge.

## 15. Related

#676, #749 and #781. PAR-005, PAR-076, PAR-079 and PAR-080.
