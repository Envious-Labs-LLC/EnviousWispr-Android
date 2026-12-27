# EnviousWispr for Android

**Free, open-source, offline voice-to-text for Android with on-device EG-1 Micro AI polish.** Keep your own keyboard, speak naturally, and put clean, finished text at your cursor in compatible text fields. No account, no ads, no subscription, and your voice never leaves your phone.

[Install on Google Play](https://play.google.com/store/apps/details?id=com.envi.wispr) · [Android Overview](https://enviouswispr.com/android/) · [Cleanup Benchmarks](https://enviouswispr.com/benchmarks/) · [Privacy Policy](https://enviouswispr.com/privacy-policy/)

## Why EnviousWispr

- **Keep your own keyboard:** Floats cleanly beside Gboard, Samsung Keyboard, or whichever keyboard you already use.
- **Our own EG-1 Micro AI polish (+ S1-mini):** Removes filler words, fixes punctuation and grammar, and formats your writing locally on your phone. Download and select our **EG-1 Micro** model, or use **S1-mini** (with Tone, Structure, and Context) or your own OpenAI, Gemini, or Claude key. In our 4,352-case paired head-to-head comparison, **EG-1 Micro** scored **91% on English** and **69% across 10 other languages** (ahead of S1-mini at 87% and 59%), and scored **92.4%** on the 1,462-case English public [cleanup benchmark](https://enviouswispr.com/benchmarks/).
- **On-device speech recognition:** Start with **Parakeet Ultra** (25 European languages), or download **Cohere Small** (14 languages, including Japanese, Chinese, Korean, and Arabic).
- **Self-Learning Dictionary:** Learns spelling corrections you make after dictating, supports custom terms and aliases, and can import contact names on-device.
- **Snippets and local History:** Say a spoken shortcut phrase to insert saved text, and search or re-insert past dictations from History.
- **Fast triggers:** Start from the floating bubble (tap or hold), a Samsung side-button double-press configured to open EnviousWispr, the Quick Settings tile, or inside the app.

## Try your first dictation

1. Open EnviousWispr and download the initial setup models (about 1.2 GB of storage).
2. Grant microphone access to record your voice. Enable Accessibility to show the floating bubble and insert text at your cursor.
3. Tap a text box, then tap the bubble. Speak and tap the check mark to finish (or hold the bubble while speaking and release).

If the words do not appear in a field, check the clipboard or open **History** to copy or re-insert the text.

## Privacy

**Your voice stays on your phone.** Audio capture and on-device speech recognition never leave your device, and local AI polish with **EG-1 Micro** or **S1-mini** runs offline on your phone.

If you connect your own OpenAI, Gemini, or Claude API key for cloud polish, only your dictated text and up to 50 saved custom words, along with their aliases (which can include names imported from Contacts), go directly to that provider under your key. Automatic usage and crash reports exclude audio, dictated words, entered names, file contents, and API keys. Voluntary feedback sends only your message, optional reply email, and any diagnostics you preview and choose to attach via Sentry.

See the [Android Privacy Guide](https://enviouswispr.com/help/android-privacy/) and full [Privacy Policy](https://enviouswispr.com/privacy-policy/).

## Supported phones

EnviousWispr requires a 64-bit ARM phone running Android 13 or later with at least 6 GB of memory (Android Go and some older processors are excluded) and about 1.2 GB of free storage for initial models.

See [Android Phone Requirements](https://enviouswispr.com/help/android-phone-requirements/) and [device support](docs/device-support-decision.md) for Google Play catalog filters and tested devices.

## Build from source

Use JDK 21, the Android SDK, and Rust through rustup on macOS or Linux. Make sure Cargo is on your path. From the repository root, fetch both native submodules and install the Rust toolchain for the dictionary tokenizer:

```bash
git submodule update --init --depth 1 third_party/llama.cpp third_party/MNN
rustup toolchain install 1.91.1 --target aarch64-linux-android
```

For a fresh checkout with Android command-line tools installed, set `ANDROID_HOME` to your SDK directory. [The setup script](scripts/ci/setup-android-deps.sh) installs the pinned Android tools, accepts their licenses, and writes `local.properties`. If you already have a local setup, check the script before replacing that file.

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
| `accelerator-benchmark/` | Experimental CPU, GPU, and NPU benchmarks |
| `docs/` | Architecture, platform parity, and benchmark results |

## License

EnviousWispr for Android's application code is open source under the [GNU General Public License v3](LICENSE) (GPLv3), an OSI-approved license. You can read, build, modify, and redistribute the code under the terms of the GPL, including for commercial purposes; distributed derivative works must also be licensed under the GPLv3 with their source available. Copyright (C) 2026 Envious Labs LLC.

**EG-1 Micro is not open source.** The GPLv3 covers the EnviousWispr application code only. EG-1 Micro and its learned-word adapter are Envious Labs' own free on-device models distributed separately under the [EG-1 Community Model License](EG-1-MODEL-LICENSE.txt) (Envious Labs proprietary model weights fine-tuned from Alibaba Cloud's Qwen3.5-0.8B under Apache 2.0).

The app also uses third-party models and runtime components under their own licenses, including **Parakeet Ultra** (CC-BY-4.0), **Cohere Small** (Cohere Transcribe 2 Nano, Apache 2.0), **S1-mini** by Superwhisper (Apache 2.0), **MNN** (Apache 2.0), **llama.cpp** (MIT), **ONNX Runtime** / **onnx-asr** (MIT), **Qualcomm GenieX**, and **mmBERT-small** (MIT). See [`THIRD-PARTY-NOTICES.txt`](THIRD-PARTY-NOTICES.txt) and [`app/src/main/assets/THIRD_PARTY_NOTICES.txt`](app/src/main/assets/THIRD_PARTY_NOTICES.txt) for complete notices.
