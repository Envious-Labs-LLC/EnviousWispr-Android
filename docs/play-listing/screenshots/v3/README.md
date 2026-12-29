# Store screenshots, v3 (2026-12-29)

Eight 1080x1920 Play phone screenshots plus the 1024x500 feature graphic in the same look. Each one shows a benefit
with the app doing it, in the order Play shows them. [store-listing.md](../../store-listing.md) records what is
submitted and live.

- Copy, order and positions: `shots.json`. Layouts: `frame.html`. Drawn phone: `phone.js`. Feature graphic: `feature.html`.
- Render: `node docs/play-listing/screenshots/v3/render.mjs [shot name ... | feature]`.
- Look at the set at 150 px wide before shipping a change: that is its size in Play search.

## What is real and what is drawn

- Every "You say" and "You get" text is a real take: Parakeet Ultra plus EG-1 Micro on the emulator, 2026-12-29. "You say"
  is the app's own Original text (01 and 03 show the words as spoken; 01 only the correction), and 04 was dictated in airplane
  mode. Quote the app exactly; never tidy a result.
- Lead with emails, lists and self-corrections, never "um" and "uh" (founder, 2026-12-29).
- Dictionary, Languages, Snippets and History are captures of the app. Android leaves the bubble, the recorder
  and the learned-word notice out of screen captures, so those are drawn from the app's own sizes and colours, over
  generic chat, mail and note screens (no other company's app is shown).
- Capture Dictionary from a build made with `-PdictionaryLearning=true`, as `scripts/release/build.sh` does. Without it the
  settings gear customers see is missing.
- Illustrations are the stills from the app's own How it works films.

## Claims and where they come from

| Shot | Claim | Source |
|---|---|---|
| 01 | Lays out an email, builds the list, keeps the corrected time | the take shown |
| 02 | Tap to talk, tap the check to finish | `docs/mockups/android-onboarding-demo-v1`, the bubble and recorder |
| 03 | A spoken list comes out as a list, polished on the phone | the take shown, made with EG-1 Micro on the device |
| 05 | Self-Learning is something you turn on | off by default, `ui/DictionaryScreen.kt` |
| 06 | 30 languages across two speech models | the app's Languages sheet: 5 Cohere Small only, 9 both, 16 Parakeet Ultra only |
| 08 | Search and copy past dictations | `ui/HistoryScreen.kt` |

## Alt text (Play Console, 140 characters at most)

1. A woman talks to her phone. It types an email with a greeting, a bulleted list, the corrected time of 9:30 and a sign-off.
2. The EnviousWispr recorder floats over an email while the usual keyboard stays in place below it.
3. Three spoken to-dos for Saturday become a bulleted list in a note, above the usual keyboard.
4. A woman on a train dictates in airplane mode, and her message appears in the chat.
5. A notice says Saoirse was added to the dictionary, above the Dictionary screen with saved names and terms.
6. A man talks to his phone at a night market. Below, the app's list of 30 supported languages.
7. Saying backslash my calendar inserts a full booking link. Below, a list of saved snippets.
8. The History screen finds a past dictation by searching for the word samples and opens the finished email, with its list of three items.
