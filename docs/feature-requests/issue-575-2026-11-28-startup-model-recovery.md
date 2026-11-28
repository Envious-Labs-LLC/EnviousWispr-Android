# Skip redundant model recovery on healthy Android startup

Issue #575 • November 28, 2026 • LARGE (app startup). Reviewed plan approved November 28 for implementation and internal testing.

**Lane:** Code
mixed_pr: true

The plan is in the Docs/dev-tooling lane. PAR rows closed: none. PAR-004's download and integrity contract is a regression boundary. Hardware UAT: yes. Use a disposable Android device with installed models and a synthetic dictation. Engineering owns UAT. Public rollout requires the founder's later UAT.

## User rubric

Priya Ramachandran opens a Slack thread and starts dictation after Android reclaimed the app. She expects her installed models to work immediately. Typical inputs include “Ship the patch,” “I can review after lunch,” “The cache is ready,” “Push the Android build,” and “Can you check the logs?” She should get her text in the focused editor and keep working. Having to open settings or redownload a working model would break trust. A power user might keep the app open to avoid startup work. This routine maintenance belongs behind the existing Record control.

Marcus and Diana need their drafts preserved. Elena needs local processing. Aaron, Meera and Frank need reliable first-use dictation without an extra action. These needs favor automatic recovery when a model installation was interrupted.

## 0–2. Problem, evidence and goal

On main 297423bc the main process opens the model-use gate promptly after a clean check, then its background startup job still hashes the admitted models. Three Android 16 measurements with real Parakeet Ultra and S1-mini files read 1.15 GB each and took 461 to 1,681 ms. The prototype's conditional path did less than 1 ms of work in each trial. These times describe background recovery, not time to launch the app. [Measurements and prior context](https://github.com/Envious-Labs-LLC/EnviousWispr-Android/issues/575)

Remove that redundant pass. Preserve the first-run download, model-file integrity, interrupted recovery and the upgrade work which follows it. The branch contains no Dictionary or Snippets feature change.

## 2.5. Grounding before design

- The main-process check in ModelBootstrapApplication.kt:167 precedes the startup decision at lines 191–204. Search for “interruptedAdmission”, “reconcile” and “recovered” in the models package. The store checks for a rollback folder, a receipt in download staging, or a receipt in adoption staging. ModelManifest.kt enumerates Parakeet, S1 and EG-1. Missing, old and current installations all use the same startup path.
- ModelDelivery.kt:138 verifies receipts and hashes. At lines 183–201 a verified final folder alone cannot produce a recovery mutation. A completed staging folder can be promoted, a previous folder can be restored, and leftover rollback data can be removed. The existing store and per-model lock own these decisions. #492 and #108 cover the process-death and previous-revision cases.
- ModelSwapGate.kt protects admission to takes, engine binding and model-folder mutations. Worker download/adoption have their own reconciliation and gated promotion paths. Search the same package for “reconcileLocked”, “renameTo(final)” and “gatedAdmission”. Work started by a worker after a clean check stays with that worker.
- A thrown marker probe currently selects recovery. A marker is a reason to inspect files, not proof that a model is good. First load and download/adopt still require the existing integrity checks. Timing and rollback evidence from #574 are supporting baseline evidence; verify the standalone APK independently.

## 3–4. Design and contract

Use the existing interrupted-install result in ModelBootstrapApplication. Healthy startup opens the gate immediately. Run the background reconciliation loop and its subsequent gate opening only when the startup check selected recovery. Keep network policy reapplication, both specific upgrade tasks and general model updates after that conditional, in their current order on the existing I/O scope. Keep the exception fallback and per-model failure handling. No public API, new setting, coordinator, storage format or logging hook is needed.

Checking a second time inside the store after the gate has opened would allow a newly staged receipt to be handled by startup after normal engine use had begun. Use the decision that owns the startup gate.

## 5–9. Lifecycle, consumers, failures and signals

| Startup state or caller | Action, signal and fallback |
|---|---|
| First install, healthy installed files, or incomplete transfer without a receipt | The cheap check finds no recovery marker. Open the gate immediately and leave partial transfers to normal download resumption. |
| Rollback folder, download receipt or adoption receipt | Keep the gate closed, invoke existing recovery for the configured models, and open it after attempts finish. The store decides what to restore from verified files and the rollback folder. |
| Marker probe throws | Take the conservative recovery path. A recovery exception for one model retains the existing per-model handling. Later readiness still verifies the files. |
| Process dies during a rename or recovery | The next main process starts with a closed gate and reads the durable markers afresh. No new state survives process death. |
| An engine requests a bind or a take during recovery | Existing admission decides. Once open it admits ordinary work. Child engine processes return before main-process recovery. |
| Worker starts, pauses, repairs, removes or finishes a download after the initial probe | Normal worker controls, store locks and swap admission remain authoritative. Later upgrades run on both startup paths. |

Ready and verified retain their current meanings. No UI, history, telemetry or privacy contract changes.

## 10–11. Change and verification

Change the startup control flow in ModelBootstrapApplication.kt only. Use the existing model-store and gate suites, then run the complete unit suite. The project already exercises verified staging, incomplete staging, rollback, a damaged final folder, and corrupt or linked receipts. Reuse those tests. Add one small product-outcome case to ModelAdoptionTest: allow legacy-file copying to finish but defer admission through the existing callback. With only the adoption receipt present, require the marker scan to select recovery, reconcile the folder, and verify the admitted bytes. Omitting the adoption receipt from detection must turn this case red; this covers a real producer which the existing rollback and download fixtures cannot reach. Verify the conditional itself at the real launch entry point on a disposable emulator: observe the recovery method on healthy main, its absence on healthy candidate, and its presence on the interrupted candidate. Observe method entries on the debuggable standalone app using the emulator debugger and use entry to the later general update task as the completion signal. Recorded method presence and order establish control flow; measure bytes and elapsed time separately.

With the app stopped on the disposable device, move the verified S1 folder to its rollback name. Launch the candidate, compare the restored model digest and receipt, check the rollback folder is gone, and run a real prerecorded dictation into an unsent editor. Use the same installed bytes and device configuration for the healthy comparison. No new CI lane, public telemetry, or invalid-model repair mechanism. Do not extrapolate emulator timing to handsets; use the existing physical-device path for engine acceptance.

## 12–15. Delivery, rollback and decisions

Success requires a healthy launch bypassing startup recovery, a genuine interrupted launch restoring the original model, and ordinary dictation succeeding. Publish only to internal testers following review and checks. A revert restores the previous background pass and uses the same on-disk format. Related work: #108, #492, #574, #575.
