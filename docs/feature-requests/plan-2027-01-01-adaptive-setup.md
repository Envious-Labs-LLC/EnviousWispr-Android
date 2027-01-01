# Android offline setup for the language and phone

Tier: LARGE. Status: APPROVED.

## Preface | Lane and hardware

**Lane:** Code
mixed_pr: true

Code covers behavior, review and device testing. Docs/dev-tooling covers this plan and cited symbols.

**PAR rows closed:** none. Preserve PAR-001, PAR-004, PAR-005, PAR-030, PAR-031, PAR-032, PAR-034 and PAR-039.
**Hardware UAT:** Y. After a fresh setup, speak twice in an editor and see both results with the chosen models. Preserve existing installs.

## Preface — User Rubric

1. Marcus Weber has just installed the app between drafts in Gmail. He wants to dictate the next paragraph.
2. "I want it to understand me without having to research models."
3. He opens the app, watches the welcome and taps Get Started.
4. He practices in setup before returning to Gmail or Docs.
5. "Send it Thursday." "Actually, make that Friday." "Can we lose the second paragraph?" "I liked the first title better." "I'll get a clean draft over by lunch."
6. He sees his language, knows the download size and gets the words into his email.
7. The download looks successful but Practice uses a different model.
8. He would find the language lists in Settings and download another engine.
9. Suggest a pair, allow compatible changes, keep automatic recognition and preserve explicit settings.

Marcus and Frank want quick setup. Priya wants the exact model names. Diana and Meera care about time. Dr. Elena wants local processing. Aaron needs clear touch targets. Use a single recommendation with optional changes and the existing setup controls.

**Consolidation:** Saved settings feed both setup and recording through one calculation of required files.

## 0. TL;DR

Recommend offline files after Welcome. Use one language and existing device facts. Verify the selection through downloads, a restart, practice and external dictation.

## 1. Problem

Get Started queues Parakeet and S1-mini for every new install. A person speaking a Cohere-only language can download both and reach practice without an engine covering their language. The existing policy tests require Parakeet even with Cohere ready.

## 2. Goals & non-goals

Keep welcome, permissions, disclosure, demo and practice. Add the approved choice, one risk sentence when needed and accurate download and storage estimates. Preserve upgrades. Exclude engine imports, prompts, recognition language locks, new benchmarks, analytics changes and cloud configuration.

## 2.5 Grounding brief

### 1. Trace producer, owner and consumers

At 0aa543bb run the following in app/src/main/java/com/envi/wispr.

    rg -n 'startSetup|ModelManifest.ONBOARDING|enqueueSetup|setupModelsReady|onboardingStage\('
    rg -n 'speechEngine = preferences|sessionPreferences.speechEngine|readAppReadiness|observeProcessingUpdates|loadPolicy\('
    rg -n 'remainingBytes\(|LOW_STORAGE_THRESHOLD_BYTES|memorySaverOn\(|fun languages\('

- ui/OnboardingScreen.kt:287 calls ui/OnboardingViewModel.kt:176. Step write precedes unique worker admission at :185. Its flows at :152 and :169 observe work, file verification and network. Lines 193, 211 and 215 address the same fixed list. The card at ui/OnboardingScreen.kt:177 labels by position. After #775 at 65589e18 the actions are at :231 and :340 and the cards at :175 and :260.
- settings/AppPreferences.kt:239 restores version 2 ordinals. ui/AppShell.kt:71 passes the step. ui/ReadinessViewModel.kt:221 checks installed engine IDs and both polish files. ui/OnboardingPolicy.kt:336 and :500 require Parakeet plus S1. A separate route at :659 checks the application callback in models/ModelBootstrapApplication.kt:130 after delivery.
- settings/AppPreferences.kt:173 reads the speech ID. ui/SessionPreferencesSource.kt:238 snapshots it and ui/DictationSessionCoordinator.kt:623 binds it. models/EngineBindings.kt:253 supplies the startup extra. ui/EngineWarmUp.kt:115 omits the choice. Its polish callback at :73 loads the provider policy. providers/ProviderConfigurationRepository.kt:525 maps Off and local modes. The listener at :235 feeds providers/ui/PolishSettingsViewModel.kt:189 and ui/SettingsActivity.kt:127 observes the model.

- ui/DictationSessionService.kt:265,316 and ui/TakeStartPreparer.kt:108 read speech and policy independently. A provider commit is immediately visible. ui/OnboardingScreen.kt:356 allows dismissal and ui/AppShell.kt:368 allows returning after changing settings.
- Run rg -n 'enqueueSetup|KIND_SETUP|ModelDeliveryWorker.resume' under that same directory. models/SpeechModelUpgrade.kt:38 and vocabulary/ui/DictionaryViewModel.kt:146 also submit setup work. models/ModelDeliveryWorker.kt:643,746,765,823,842 share model names, preserve kind on a network change, and pause by name. models/ModelDeliveryNotification.kt:244 passes a work ID to the worker.

### 2. Existing authority

Use ui/SpeechEngineCard.kt:58 for supported languages, settings/MemorySaver.kt for total memory and existing preferences, ui/SettingsPages.kt:542 for cache accounting, ui/ReadinessDiagnostics.kt:34 for reserve and models/ModelStorage.kt:15 for current versus usable revisions. The fixed list is defined at models/ModelManifest.kt:187. Its production consumers are the setup view model and application settlement above. No new delivery or settings service.

### 3. Prior decisions

Keep #150's flow, #642's notification and permission behavior, #639's Memory Saver and #644's speech choice. Adopt the Mac setup pattern of explaining a recommendation while keeping Android automatic detection. The paired English timings behind #418 inform a conservative preference for longer messages on the sampled processors. They do not establish universal speed or language quality.

### 4. Boundaries

Setup runs in the app process. Workers can outlive the activity. Service bindings in speech and polish processes can die. Startup adoption is separate from user downloads. Accessibility must still be live. No language, transcript or hardware report is added. No writes to provider credentials.

### 5. Premises checked

The problem-only trace confirmed independent stores, fixed download and completion paths and the gap between committing navigation and starting work. Reproduce the key predicates with the commands above. Current storage accepts a compatible verified revision for use. Settings can offer its update separately. The ordinal sequence in ui/OnboardingPolicy.kt:28 is WELCOME, DOWNLOADS, PERMISSIONS, DEMO, PRACTICE.

## 3. Design

- Open the approved choice within Welcome on compact and wide layouts. Back returns to the story. Use the first system language only. If unsupported, ask for a supported choice. Put the current selection first, then alphabetical alternatives with native names. No regional guesses. Keep only eligible overrides after changes.
- Prefer Cohere Small wherever listed, otherwise Parakeet Ultra. Offer Change only for real alternatives. Read the current descriptors and availability, including the installed compatible revision. No import or hardcoded model sizes.
- Prefer EG-1 Micro. Offer S1-mini for English only. Prefer it on MID or the measured processor families (case-insensitive s5e8835, SM6475, s5e8855, Tensor G3), if EG cannot fit or is unavailable, or if Memory Saver is on with known limited RAM and less than another reserve left after EG. Keep eligible EG on a standard low-memory device with room. Never change Memory Saver. Preserve the unsupported-device gate.
- Count remaining transfers and remaining working files separately on the model volume, with the existing reserve. Exclude installed files and credit only resumable bytes. If no eligible polish fits, show Basic cleanup and select Off. Block an impossible speech download. Recheck on resume and confirmation. If a selection must change, show the revised offer before accepting. Unknown capacity leaves final checks with delivery. Give one warning in priority order of tight storage, slower processor, constrained memory, unknown speed.
- Draft edits are local. Derive the required files from saved speech and polish settings. Local mode adds the selected polish model. Off or a user-configured cloud policy requires speech alone. Unconfigured legacy installs keep the shipped defaults and step. Preserve later Settings changes on return. Keep an existing cloud choice visible and unchanged. No second persisted list of required files. Only the last confirmed advisory language survives separately.
- Serialize confirmation and recovery with one process mutex. Record the requested choices and previous affected provider values (mode, local model and pending local activation only) in a pending DataStore edit. Compare before writing. Use the protected provider write for local polish or Off and clear obsolete pending activation. Commit speech, advisory language and Downloads while clearing pending in one DataStore edit. Preserve ordinals and report only real transitions.
- On failure or restart before that final edit, restore the affected provider values only if the attempted values are still present under the provider write lock. Keep the requested draft available for explicit retry. Use the same recovery before rendering setup and before reading policy for a take, even when the editor opens first. Run off main within the existing bounded policy read. A failed recovery keeps setup on retry and treats policy as unavailable for a take. Keep prior settings if nothing was applied. No changes to capture, deadlines or insertion.
- Use that single live requirements calculation for admission, progress by ID, navigation, Finish, Skip and external settlement. Wait for loaded settings, recheck the applicable choices at completion and reject pending saves. Pass the saved speech engine to practice warm-up. Refresh mode and model together. A compatible installed revision counts for setup. Settings retains its current-revision update check.
- Give guided requests their own work kind, preserving unique work and its network constraint updates. Observe any work that can satisfy setup. Under the submission lock check kind and current request ID before pausing, resuming or retiring guided work. Preserve the guided kind on a notification resume by checking its captured work ID. Leave manual, dictionary, upgrade, adoption and ambiguous earlier requests alone. Hide inapplicable controls on shared transfers. A missing job allows an explicit new request. Retain staged files and existing network policy.
- One cohesive change in two usable chunks. First add the policy, persistence and readiness consumers with legacy defaults. Then connect choice UI, worker controls and practice. Avoid a half-enabled new download path.

## 3b. Ownership justification

Use the existing onboarding view model because it owns taps, progress and retry. A separate coordinator would duplicate worker and lifecycle ownership. Keep a pure policy for deterministic choices and the existing settings as the single source of current choices.

## 4. Contract deltas

Absent settings retain Parakeet plus S1. Explicit settings determine the required speech and optional polish files. Pending confirmation cannot advance. The provider repository commits a single cleanup choice. Activation after download cannot resurrect an older pending choice. Worker controls accept selected identities. Settlement rechecks the active requirements at completion.

## 5. End-to-end state and lifecycle audit

| Population | Existing example | Handling |
|---|---|---|
| Fresh, dismissed, upgraded, completed | settings/AppPreferences.kt:256 | Draft only until confirmed. Old progress follows saved settings. Never enroll completed users. |
| Rotation, Back, death before and after confirmation | ui/OnboardingViewModel.kt:176 | Recover owned writes before first take or setup, reopen draft, offer retry for missing jobs. |
| Pending, paused, running, replaced, removed, failed | ui/OnboardingViewModel.kt:193 | Check guided kind and request ID, retain staged data and ignore obsolete progress. Never cancel manual work. |
| Installed, compatible, missing, deleted | models/ModelStorage.kt:15 | Recheck usable files on return. Missing requirements lead back to downloads. |
| Permission loss, dead binding, external insertion | ui/OnboardingPolicy.kt:500,659 | Preserve permission guards and best effort warm-up. Only landed outcomes with current requirements settle. |

## 6. Downstream consumer matrix

| Contract | Consumer | Today | Required | Change | Proof |
|---|---|---|---|---|---|
| Choice | Setup and worker | Fixed | Active settings | Yes | Device run |
| Requirements | Stage and settlement | Fixed | Same files | Yes | Policy and settlement tests |
| Active engine | Warm-up and session | Default bind, saved take | Saved for both | Warm-up | First and second take |
| Cleanup | Settings and policy | Separate mode and model | Consistent saved choice | Observer and write | Provider test and Settings |

## 7. Failure-mode × caller table

| Failure | Origin | Caller | Visible result | Stored state | Retry |
|---|---|---|---|---|---|
| Unsupported language | System | Welcome | Choose language | Unchanged | Pick one |
| Space or availability | Storage or manifest | Choice | Smaller option, basic cleanup or free space | Unchanged | Return |
| Interrupted save | Either store | Confirm | Retry on choice | Restore previous values if still owned | Confirm again |
| Network or lost work | Worker | Downloads | Waiting, resume or retry | Saved settings | Existing controls |
| Stale completion | Different files | Stage or external take | Stay in setup | Current pair | Finish current downloads |

## 8. Caller-visible signals audit

Unknown memory and space differ from zero. An unchecked file differs from a missing one. Default Settings differ from explicit Off or cloud. A pending confirmation blocks advancement. Identify progress by model ID. Keep actual transfer state for notification prompts. Preserve existing stage and outcome events.

## 9. Fallback source-of-truth audit

| Failure | Candidate | Source | Authority | Accept | Otherwise | Consumer |
|---|---|---|---|---|---|---|
| Language | First locale | System | Explicit preference | Listed | Ask | Choice |
| EG unavailable | S1 | Descriptor and storage | Deliverable | English and fits | Basic | Confirm |
| No explicit settings | Original pair | Settings defaults | Existing progress | No pending save | Recover | Stage |
| Missing work | Current selection | Settings | Current IDs | Still missing | Continue | Downloads |

## 10. File-by-file changes

| Path | Work |
|---|---|
| `app/src/main/java/com/envi/wispr/ui/OnboardingRecommendation.kt` (proposed) | Pure recommendations, language mapping and remaining size calculation (new) |
| `app/src/main/java/com/envi/wispr/ui/OnboardingChoice.kt` (proposed) | Approved recommendation and single selection sheets (new) |
| `app/src/main/java/com/envi/wispr/ui/OnboardingScreen.kt` | Welcome actions, Back, truthful progress and initial preparation |
| `app/src/main/java/com/envi/wispr/ui/AppShell.kt` | Pass setup facts with the saved step |
| `app/src/main/java/com/envi/wispr/ui/OnboardingViewModel.kt` | Draft, confirmation, hardware snapshot, selected progress and controls |
| `app/src/main/java/com/envi/wispr/settings/AppPreferences.kt` | Save speech and progress, recover interrupted writes, guard completion |
| `app/src/main/java/com/envi/wispr/providers/ProviderConfigurationRepository.kt` | Commit setup polish through existing settings owner |
| `app/src/main/java/com/envi/wispr/providers/ui/PolishSettingsViewModel.kt` | Refresh mode with the saved model |
| `app/src/main/java/com/envi/wispr/models/ModelDeliveryWorker.kt` | Separate guided work and validate control ownership, including notification actions |
| `app/src/main/java/com/envi/wispr/ui/OnboardingPolicy.kt` | Readiness and settlement for the selected files |
| `app/src/main/java/com/envi/wispr/models/ModelBootstrapApplication.kt` | Verify setup files for a landed take |
| `app/src/main/java/com/envi/wispr/ui/DictationSessionService.kt` | Recover interrupted setup before the existing policy read |
| `app/src/main/java/com/envi/wispr/ui/EngineWarmUp.kt` | Supply the actual speech engine to the existing binding |
| `app/src/test/java/com/envi/wispr/ui/OnboardingRecommendationTest.kt` (proposed) | Language, device and space boundaries (new) |
| `app/src/test/java/com/envi/wispr/ui/OnboardingPolicyTest.kt` | Effective requirements and stage transitions |
| `app/src/test/java/com/envi/wispr/ui/OnboardingWiringTest.kt` | Adjust existing structural pins where signatures change |
| `app/src/test/java/com/envi/wispr/ui/SetupProvenByDictationTest.kt` | Persistence, interruption, stale and landed settlement |
| `app/src/androidTest/java/com/envi/wispr/providers/ProviderConfigurationRepositoryTest.kt` | Confirmed cleanup, interrupted provider write and pending worker intent |
| `app/src/androidTest/java/com/envi/wispr/ui/OnboardingLayoutDeviceTest.kt` | Real layout and choice navigation on disposable profiles |

## 11. Testing

New behavior uses product outcome tests. Exercise reversions of the default, the requirement predicate and the save. Keep the existing wiring guard separate. Skip performance and prompt comparisons because no engine changes are proposed.

### 11.1 Hardware UAT spec

- **Subsystem:** heart path
- **Recipe:** Use disposable fresh profiles for English, a Parakeet-only language and unsupported locale. Change models, interrupt downloads, resume and finish permissions, demo and practice. Check compact and tablet layouts. On a fresh Japanese profile accept Cohere and EG-1, verify only those files are requested, speak Japanese in Practice and twice in an external editor. Check each insertion once, Cohere in History and an actual EG-1 run. Use the real editor insertion recipe on the S26 through internal testing.
- **Expected observation:** Only confirmed files are requested. The names in Settings and History agree with the actual run. The external editor receives both spoken messages. Basic cleanup requires no local AI file. An existing install keeps its choices.
- **Phone state to restore afterwards:** Leave personal history, keys, files and settings intact. Discard only disposable test profiles.

- **Recovery and ownership:** Interrupt between provider commit and final save and start a take before reconfirming. Confirm previous choices. Dismiss, change Settings to Off, return, and verify no local polish requirement. Keep a manual transfer and a startup upgrade through a setup change. Pause and resume a guided transfer from its notification and check ownership after a network change.

### 11.2 Other obligations

| Test | Class | Proves | Revert |
|---|---|---|---|
| Recommendation | Product outcome | Every supported language, device and reserve boundaries | Prefer Parakeet or ignore cache |
| Stage and settlement | Product outcome | Selected files, legacy progress, interrupted confirmation | Restore fixed list |
| Provider | Product outcome | Saved model, Off and pending intent | Leave an old activation |
| Layout | Product outcome | Reach choice and change language | Bypass choice |
| Existing wiring | Drift guard | Lifecycle release | Remove release |

## 12. Blast radius & rollback

Android setup, model admission and selected settings only. Engine binaries, manifest revisions, provider keys, audio, insertion and prompts remain untouched. Revert the feature commits together in reverse order and build a forward update. Older code ignores new fields and can request its original files on unfinished installs. Keep all installed data.

## 13. Ship criteria

**Target:** Pass if a confirmed Cohere and EG-1 setup advances with only those two files ready and stays on Downloads when either is missing | Verify: `OnboardingPolicyTest`

- [ ] English on a slower phone recommends S1-mini with a single warning.
- [ ] Changing language and restarting leaves an eligible pair with matching progress, practice and saved settings.
- [ ] A phone with room for only speech can finish with basic cleanup.

## 13b. Known limits

Processor families are estimates. The earlier paired measurements covered English. Setup does not impose a recognition language.

## 14. Open questions

None for the approved experience.

## 15. Related

#418, #528, #639, #642, #644, #775 and #780. The EG-1 revision is maintained independently.
