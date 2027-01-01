# Dictionary and settings navigation, 2027-01-01

Direct product request. Tier: SMALL (Compose navigation, layout and copy only). Status: APPROVED.

## Preface | Lane and hardware

**Lane:** Code

mixed_pr: true

Code needs unit, visibility and review evidence. Docs/dev-tooling needs the citation check.

**PAR rows closed:** none. Exercise PAR-006, PAR-097 through PAR-103. This is a navigation revision.

**Hardware UAT:** Y

Limb only. On the tester build open Words and Snippets, a bubble setting and permission help. Check that Back works and saved content remains available. No audio, model, permission grant or insertion change.

## Preface — User Rubric

1. Priya Ramachandran just left Slack to fix a product spelling and save a recurring response.
2. “I want to teach it what to type without hunting through phone settings.”
3. Open Dictionary and explicitly choose Words or Snippets.
4. She writes in Slack, GitHub and Notion. She manages these lists in EnviousWispr.
5. Example intents are “Save GraphQL”, “Add a code review reply”, “Edit my signature”, “Hide the button in Slack” and “Use my headset”.
6. The right list, editor and saved choice are obvious on return.
7. Entering a whole reply as a spelling correction would be wrong.
8. Today she can search Settings for Snippets or paste a saved reply by hand.
9. Keep both lists explicit. No automatic conversion or new defaults.

Priya and Diana Foster value quick access. Marcus Weber needs exact saved text. Dr. Elena Vasquez needs clear visibility and permission choices. Aaron Wu and Frank Chen need readable controls. Meera Patel needs a simple one-handed menu. Keep four tabs, short groups and separate editors.

## 0. Summary

Use the approved Words / Snippets switch and blend the grouped settings cards and saved values with the simpler single access destination. Verify real navigation, search, and restoration.

## 1. Problem

The current menu treats a library as a preference. Appearance mixes app theme with the apps in which the floating button appears. Verified at 688dd866 against the source and compared using the same tasks in two interactive designs.

## 2. Goals and non-goals

Keep both libraries two taps or fewer from History. Make visibility and microphone preferences directly findable. Keep existing features, stored names and data. No schema, transfer format, dictation, permission policy, telemetry, SDK or dependency changes. No fifth tab or experimental rollout.

## 2.5 Grounding

1. From the repository root run the following in app/src/main/java/com/envi/wispr/ui.

       rg -n 'inDrawer|SettingsPageGroup.entries|Snippets|Appearance|onPick|onSelect =|onBack =' AppNavigation.kt AppShell.kt SettingsSearchCatalog.kt

   AppNavigation.kt:72-147 declares the tabs and pages. Lines 434-446 filter pages by group, visibility and drawer membership. AppShell.kt:87-137 resolves saved tab and page names and uses a single close action. Lines 165-181 connect drawer picks, 252-286 compose Dictionary, 324-353 dispatch settings including Snippets, and 392-424 dispatch search. SettingsSearchCatalog.kt:637-646 hardcodes “Settings · Output”. Keep one saved Snippets page route shared by direct, search and restored entry.
2. Existing authorities found with the following search.

       rg -n 'Where it appears|BubbleWhereItAppears|Hide in an app|Settings, Appearance|Smart insertion|Auto-paste access|Search snippets' app/src/main/java/com/envi/wispr/ui

   SettingsPages.kt:158-205 combines visibility and theme. BubbleWhereItAppears.kt:44-81 owns hide and restore. OnboardingDemoScript.kt:86 points to Appearance. SettingsPages.kt:454-475 and 612-711 own insertion settings and permission recovery independently. SnippetsPage.kt:24-119 owns library reads, search and transfers. DictionaryScreen.kt:845-918 owns word actions and search. Use those owners and the existing RecordingSoundPairing.title, ThemeMode.title, BubbleLook.title and InputDevicePick.parse with InputDeviceLabels.labelFor. Display saved choices, never infer an active audio route.
3. Direct request after comparing prototypes, no linked issue. Prior work #558 indexed settings and #618 added spoken shortcuts. PAR-099 keeps a four-tab shell, distinct from the Mac settings list. The cross-platform catalog keeps separate word and snippet semantics. The new direction unifies navigation only.
4. App process only. No service, worker or session state changes. Keep saved page resolution, Developer gating, pending earbud recovery, and support for large text. Keep dialog dismissal before page Back. Existing async writes stay with the respective editors.
5. Evidence from the producer and consumers.

       rg -n 'chunked|360.dp|1.35f|inDrawer = false' app/src/main/java/com/envi/wispr/ui/AppNavigation.kt
       rg -n 'SettingsPage.entries|inDrawer|Settings, Appearance' app/src/test
       rg -n 'PAGES =|def _reach|def nav' scripts/uat/wispr_eyes.py

   AppNavigation.kt:282-295 uses two columns at narrow width or large text, so five items would require three rows. The existing exception is Memory and processing. AppNavigationShapeTest.kt:29 checks exceptions. SettingsSearchTest.kt:213 checks coverage. Automation uses exact text for Storage, Permissions, Sounds and Clipboard. Preserve these labels as distinct text nodes and retain the page titles. Add separate context for downloads, setup, vibration and insertion. Update the automation page inventory for Floating button.

## 3. Design

Dictionary opens on Words with a visible two-way selector and short guidance. Snippets shows the same selector with its own existing editor, command, transfers and search. Show an example derived from an actual trigger and chosen keyword only when available. Keep word learning and Contacts. Match the approved segmented styling, grouped rows and outlined controls. Do not crowd the gear or clip labels. Snippets remains a page reached via Dictionary, search or restored state. Back returns to the underlying tab. Explicit Words always opens Dictionary. No competing drawer row. Preserve the old search vocabulary.

Keep search and the branded header with a restrained waveform, close control, rounded groups, leading icons and trailing values. Order Recording (Floating button, Microphone, Sounds), Text (Clipboard), Setup and data (Permissions, Storage, Privacy), App (Appearance, What's New, Open Source Licenses, unlocked Developer). Keep version and unread indicators. Give Floating button visibility controls first, followed by the three live look previews. Appearance retains theme and colours. Use one Permissions entry with an explicit auto-paste status when unexpectedly switched off, never during a transient disconnect. No extra History work. Never bypass disclosure. Keep links visible with large text and in dark mode.

## 3b. Ownership and consolidation

Derive the selected section from the current route. The shell passes state and navigation callbacks. The existing page enum drives order. Keep visual helpers out of the shell. A second navigation stack would duplicate saved routes and Back behavior.

## 4. Contract changes

A new Floating button page takes over the visibility and style actions. Snippets joins Memory and processing outside drawer enumeration. The saved name Snippets remains valid. Search results for bubble settings now land on Floating button. All other stored page names resolve as before.

## 5. Lifecycle audit

- Tabs: History, Dictionary, Transcription, AI Polish retain their order, selection and top actions. A restored page must win over tab content.
- Pages: the ten ordinary rows above, hidden Developer, Memory and processing and Snippets. Unknown or locked names fall back to their tab as at AppNavigation.kt:627-634.
- Entry: drawer, lookup, direct selector, restore and microphone notification use the current route owner. Close search and dialogs first. Cancel, rotation and return must not commit edits.
- No new asynchronous operation. Keep file pickers and writes attached to their existing screen lifetimes. No launch, background or capture side effects.

## 6. Consumers

| Change | Consumer | Required outcome | Evidence |
|---|---|---|---|
| Snippets placement | selector, shell, lookup, restore | same editor and words route | shell test and search test |
| Floating button | drawer, lookup, setup demo | all point to the right page | device navigation and caption test |
| Grouping | drawer, screen readers, automation | reachable named rows and readable values | emulator and shape guard |

## 7. Failure cases

| Trigger | Result and retry |
|---|---|
| Old saved Snippets name | Show the library. Back returns to the previous tab. |
| Empty or unreadable library | Retain existing empty or error treatment. Do not invent a sample or write data. |
| No microphone preference | Show Auto. A saved disconnected input remains a preference. |
| Unexpected access loss | Open the existing Permissions help. Leave normal reconnect alone. |
| Large text or long saved choices | Wrap or stack values and scroll vertically without hiding controls. |

## 8. Signals

Use saved choices, unread and developer flags, and existing auto-paste availability. Keep a missing trigger distinct from an example. No new telemetry, preferences or durable badges.

## 9. Fallbacks

Saved names resolve via AppRoutes. InputDevicePick handles missing preferences. The existing snippet store remains authoritative on errors. Permissions remains the single repair screen. No second store or service query.

## 10. File-by-file changes

Production in app/src/main/java/com/envi/wispr/ui/

- AppNavigation.kt for group order, page inventory and drawer.
- SettingsDrawerContent.kt (proposed) for presentation, values and glyphs.
- AppShell.kt for route dispatch and drawer inputs.
- DictionaryScreen.kt and SnippetsPage.kt for the paired controls and guidance.
- DictionarySections.kt (proposed) for the shared selector.
- SettingsPages.kt and BubbleWhereItAppears.kt for separation and order.
- SettingsSearchCatalog.kt for targets, hints and synonyms.
- OnboardingDemoScript.kt for the new instructions.

Update the tests below, scripts/uat/wispr_eyes.py page inventory and nav to reuse the existing scroll-aware _reach and docs/enviouswispr-android-parity-spec.md navigation row.

## 11. Testing

Product outcome tests protect search and visible navigation. Drift guards protect enumeration and demo copy. Reverting the page, selector or search target must fail its corresponding check. Do not retest speech quality for a layout change.

### 11.1 Hardware UAT

Limb. Use the emulator for both themes, large text and narrow layout with the existing app navigation fixture. On the internal build verify Dictionary, Settings, Back and search without altering personal data. Restore changed emulator settings.

Verify the automation command nav('Appearance') with the row initially below the fold. Consolidate it onto _reach, retaining the returned screen description.

In AppShellNavigationTest open Snippets from Dictionary with a disposable saved fixture entry, recreate the activity, check selected Snippets and that entry, then use system Back and assert Words. Verify search from History opens Snippets and Back restores History. Use an isolated emulator fixture and clean up only the added entry.

Use the drawer fixture in WhatsNewBadgeAndReduceMotionDeviceTest to verify an accessible Auto-paste off state only for SWITCHED_OFF_UNEXPECTEDLY, no off state during PERMITTED_NOT_RUNNING, and the existing Permissions target on tap. Verify the actual help page via the shell.

### 11.2 Other obligations

| Test | Outcome | Revert |
|---|---|---|
| AppRoutesTest, SettingsSearchTest | Saved name and new result target | old destination |
| AppNavigationShapeTest, OnboardingDemoScriptTest | Explicit non-drawer pages and current instructions | old menu or caption |
| AppShellNavigationTest | Words to Snippets, Back, visibility and search | remove switch or page |
| WhatsNewBadgeAndReduceMotionDeviceTest | Unread state and large targets including after scroll | remove badge semantics |

## 12. Blast radius and rollback

App navigation only. Revert the change as one commit. No model or user data migration.

## 13. Ship criteria

**Target:** Pass if Dictionary then Snippets opens the existing library and Settings then Floating button exposes Hide in an app. | Verify: `AppShellNavigationTest`

Both routes must also be findable from search. The existing theme and clipboard actions remain reachable.

## 13b. Known limits

No user study. Search retains its existing section hints. Actual Bluetooth routing cannot be established from a saved choice.

## 14. Open questions

None.

## 15. Related

PAR-006 and PAR-097 through PAR-103. Prior changes #558, #618 and #644.
