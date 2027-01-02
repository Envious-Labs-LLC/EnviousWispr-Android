# Store screenshots, v3 (2026-12-29)

Eight 1080x1920 Play phone screenshots plus the 1024x500 feature graphic in the same look. Each one shows a benefit
with the app doing it, in the order Play shows them. [store-listing.md](../../store-listing.md) records what is
submitted and live.

- Copy, order and positions: `shots.json`. Layouts: `frame.html`. Drawn phone: `phone.js`. Feature graphic: `feature.html`.
- Render: `node docs/play-listing/screenshots/v3/render.mjs [shot name ... | feature]`.
- Look at the set at 150 px wide before shipping a change: that is its size in Play search.

## The headlines are the founder's (2026-12-29)

One plain line each, never a two-part phrase: Fast transcription with AI polishing, Keep your keyboard, 11 ways to
automatically format, Works offline, Self-Learning Dictionary, Multilingual support, Snippets, Works in any app. The banner
and the video's end card reuse the first one.

## The logo never changes shape

The lips mark is `lips()` in `phone.js`, bar for bar the official thick lips, `assets/brand/lips/lips.svg` in the
EnviousWispr repo. Never stretch or animate single bars: a paused frame then shows a crooked logo.

## What is real and what is drawn

- Every "You say" and "You get" text is a real take: Parakeet Ultra plus EG-1 Micro on the emulator, 2026-12-29. "You say"
  shows the words as spoken, 04 was dictated in airplane mode, and 01 with Casual mode on (no full stop after the
  sign-off name). Run a greeting straight into the next words, or the app ends it with a full stop. Quote the app exactly; never tidy a result.
- The 11 rows in 03 are the exact output of the app's own `DeterministicCleanup` for the words shown, default settings,
  no AI polish. Run a changed row through it before it ships.
- Dictionary, Languages and Snippets are captures of the app. Android leaves the bubble, the recorder and the learned-word
  notice out of screen captures, so those are drawn from the app's own sizes and colours, over generic chat, mail and note
  screens (no other company's app is shown). The "You correct a word" card in 05 and the two model cards in 04 are drawn too.
- Capture Dictionary from a build made with `-PdictionaryLearning=true`, as `scripts/release/build.sh` does. Without it the
  settings gear customers see is missing.
- 08 is a page of app types with drawn icons. Google's Intellectual Property policy asks for permission before another
  company's logo goes in a store listing, so real app logos stay out unless the founder decides otherwise.
- Illustrations are the stills from the app's own How it works films.

## Claims and where they come from

| Shot | Claim | Source |
|---|---|---|
| 01 | Filler words, a self-correction, a list and paragraphs handled in one take | the take shown |
| 02 | Tap to talk, tap the check to finish | `docs/mockups/android-onboarding-demo-v1`, the bubble and recorder |
| 03 | 11 ways to format, with or without AI polish | `cleanup/DeterministicCleanup.kt`; the app's How it works page says 12+ types |
| 04 | Dictation and AI polish run on the phone once both models are downloaded | the Transcription and AI Polish pages |
| 05 | Self-Learning is turned on once, then learns from corrections | off by default, `ui/DictionaryScreen.kt` |
| 06 | 30 languages across two offline models | the app's Languages sheet: 5 Cohere Small only, 9 both, 16 Parakeet Ultra only |
| 08 | Works in any app | types into the focused text field, clipboard when a field cannot take it (`paste/`) |

## Alt text (Play Console, 140 characters at most)

1. A woman talks to her phone. Her email appears with paragraphs, a list, the corrected time of 9:30 and no filler words.
2. The EnviousWispr recorder floats over an email while the usual keyboard stays in place below it.
3. A list of 11 formats with spoken words and results, such as eighteen dollars to $18 and fifteen percent to 15%.
4. A woman on a train dictates a chat message in airplane mode. The dictation and AI polish models are both downloaded.
5. A corrected name, Saoirse, is added to the dictionary by itself, above the Dictionary screen with saved words.
6. A man talks to his phone at a night market. Below, the app's list of 30 supported languages.
7. Saying backslash my calendar inserts a full booking link. Below, a list of saved snippets.
8. The EnviousWispr logo in the middle of a page of 20 kinds of apps, such as email, chat, notes, browser and documents.
