# EnviousWispr for Android

[Install EnviousWispr on Google Play](https://play.google.com/store/apps/details?id=com.envi.wispr)

Dictate into the app you’re using and keep your keyboard. EnviousWispr turns speech into text
and tidies the wording on your phone. Both work offline after setup, with no account or subscription.

## Try your first dictation

1. Open EnviousWispr and download the two setup models. Allow about 1.2 GB of storage.
2. Grant microphone access to record your voice. Enable Accessibility to show the floating
   bubble and insert text at your cursor.
3. Tap a text box, then tap the bubble. Speak and tap the check mark to finish.
   You can also hold the bubble while you speak and release it to finish.

If the words don’t appear, check the clipboard or open **History** to copy the text or
try inserting it again.

## What you can customize

- **Transcription** uses Parakeet Ultra by default. You can also download Cohere Small.
- **AI Polish** can tidy your text on the phone with S1-mini or EG-1 Micro.
- **Dictionary** lets you add names and aliases and turn on learning from corrections.
- **Snippets** lets you insert saved text with a spoken shortcut.
- You can also start a recording from the Quick Settings tile, a notification, the app or a
  configured Samsung side button.

## Privacy

**Your audio stays on your phone.** Transcription runs locally. If you enable cloud polish, selected text and saved custom
words used as spelling hints go directly to your chosen provider under your own API key.
Those hints can include names you import from Contacts.

Automatic usage and crash reports exclude dictated content. If you send feedback, Envious Labs
receives your message, optional reply email and any diagnostics you choose to include through
Sentry. [Read the privacy policy](https://enviouswispr.com/privacy-policy/).

## Supported phones

Use a 64-bit ARM phone with Android 13 or later and at least 6 GB of memory. Android Go and
some older processors are excluded. Check [device support](docs/device-support-decision.md)
for the Google Play filters and tested devices.

## Build from source

Use JDK 21, the Android SDK and Rust through rustup on macOS or Linux. Make sure Cargo is
on your path. From the repository root, fetch both native dependencies and install the
Rust toolchain for the dictionary tokenizer.

```bash
git submodule update --init --depth 1 third_party/llama.cpp third_party/MNN
rustup toolchain install 1.91.1 --target aarch64-linux-android
```

For a fresh checkout with Android command-line tools installed, set `ANDROID_HOME` to your
SDK directory. [The setup script](scripts/ci/setup-android-deps.sh) installs the pinned
Android tools, accepts their licenses and writes `local.properties`. If you already have
a local setup, check the script before replacing that file.

```bash
scripts/ci/setup-android-deps.sh
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
```

The app targets above exclude the experimental accelerator benchmarks.
See the [development workflow](docs/development-workflow.md) and
[release and maintenance guide](docs/maintenance.md).

## Repository layout

| Path | What it contains |
|---|---|
| `app/` | Android application and tests |
| `llama-android/` | Native integration for llama.cpp |
| `mnn-android/` | Native integration for MNN |
| `native/dictionary-tokenizer/` | Rust tokenizer for dictionary learning |
| `accelerator-benchmark/` | Experimental CPU, GPU and NPU benchmarks |
| `docs/` | Architecture, platform parity and benchmark results |

## License

EnviousWispr for Android is open source under the [GNU General Public License v3](LICENSE) (GPLv3), an
OSI-approved license. You can read, build, modify, and redistribute the code under the terms of the GPL,
including for commercial purposes; distributed derivative works must also be licensed under the GPLv3 with
their source available.

Copyright (C) 2026 Envious Labs LLC.

The app depends on third-party components under their own licenses, including the Qualcomm GenieX runtime,
NVIDIA Parakeet (CC-BY-4.0), S1-mini (Apache 2.0), ONNX Runtime, onnx-asr, and llama.cpp. The full list is in
`THIRD-PARTY-NOTICES.txt`.
