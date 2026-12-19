# Android release and maintenance

## Release status

[EnviousWispr is available on Google Play](https://play.google.com/store/apps/details?id=com.envi.wispr).
The first worldwide release was October 18, 2026. Google confirmed publication of version
0.5.1 (build 384) on December 18, 2026. See the [release history](../app/src/main/java/com/envi/wispr/about/ReleaseNotes.kt)
for what changed.

For each update, match the production submission to the Play Console publication record or
Google’s publication email. Track internal testing and installation on a particular phone separately.

## Ongoing priorities

Protect dictation delivery, first-run setup, upgrades, user data and privacy on supported phones.
Investigate actual customer crashes, failed downloads and lost text before optional parity or tuning.
Use release/build-specific evidence; do not treat emulator output as broad-device or acoustic proof.
Keep the accepted device sample and limitations explicit.

| Work | Owner |
|---|---|
| Signed tester updates and receipts | [Release procedure](releasing.md) |
| Nominal support and actual store filter | [Device support](device-support-decision.md) |
| Submitted listing and claims | [Listing](play-listing/store-listing.md) |
| Data Safety and declarations | [Data Safety](play-data-safety-answers.md), [declarations](play-listing/console-declarations.md) |
| Optional test repeatability and API lint | Issue440 |
| More device qualification and speed work | Issues418 and433 |
| Model replacement and interruption recovery | Issues108 and43 |

## Safe update workflow

Use an isolated worktree, relevant validation, explicit review, PR/required checks, merge and main
synchronization. Application changes reach the founder through the existing signed Play pipeline;
never overwrite the Play app with a debug APK or wipe installed data. Verify source, publication,
installation and actual behavior separately. Documentation-only changes need documentation checks,
not a new tester release.

A tester publish never cancels a production review (#447): the publisher commits with
`changesInReviewBehavior=ERROR_IF_IN_REVIEW`, so while a review is in progress the run fails with
Google's reason; push again after the review clears. It also refuses to run while another track holds
a draft release or a release saved ready but not sent for review, either of which the commit could
send for review. Store-listing and declaration changes are not visible to those checks, so inspect
Console before a tester publish while such changes are saved but not submitted.

For later production updates, confirm in Play Console that `versionName` in `app/build.gradle.kts` and `ReleaseNotes.kt` were bumped past the live `production` release before building the candidate, confirm the selected bundle's `versionCode` and signed SHA256 match `published.json`, and copy and verify the exact `en-US` `release_notes` from `published.json` into Play Console's **Release notes** field (confirming they differ from the live `production` notes) before submitting. Inspect Play validation, confirm
the intended countries and release behavior, then submit the reviewed candidate. Preserve settings,
history, vocabulary, keys and models across upgrades. Qualify an intentional required-model replacement
before changing its manifest. The Parakeet Ultra swap (#458) accepted that an upgraded phone cannot
dictate until the new model lands over Wi-Fi (founder-approved, 2026-10-20); Issue108 owns removing
that gap before the next replacement.

## Historical material

September launch checklists and proposals are dated history, not current instructions. See
[the archived launch checklist](play-listing/archive/launch-checklist-2026-09-17.md) for that record.
Do not copy old privacy claims, CPU-only assumptions, US-only recommendations or old review videos
into the next submission. Current declaration and listing owners above supersede those drafts.
