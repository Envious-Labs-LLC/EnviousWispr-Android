#!/usr/bin/env bash
# Shared CI dependency setup: the exact SDK toolchain the native build needs, plus
# local.properties. (The sherpa-onnx AAR it used to fetch left with #374: speech and
# silence detection now run on the ONNX Runtime Maven dependency.)
#
# WHY THIS IS ITS OWN FILE. The PR check (pr-check.yml) and the release build
# (release/build.sh) must install IDENTICAL dependencies, or a PR could pass
# against a different toolchain than the one that ships. Extracting the setter
# here and sourcing it from both is the only way they cannot drift. release
# build.sh keeps its release-only steps (version code, bundleRelease, receipts);
# this file is exactly the part they share.
set -euo pipefail

: "${ANDROID_HOME:?Android SDK required}"

# Install only missing pinned toolchain packages so pre-populated SDKs skip redundant downloads.
missing_pkgs=()
[ -f "$ANDROID_HOME/platforms/android-36/android.jar" ] || missing_pkgs+=('platforms;android-36')
[ -x "$ANDROID_HOME/build-tools/36.0.0/aapt2" ] || missing_pkgs+=('build-tools;36.0.0')
[ -f "$ANDROID_HOME/ndk/29.0.13113456/source.properties" ] || missing_pkgs+=('ndk;29.0.13113456')
[ -x "$ANDROID_HOME/cmake/3.31.6/bin/cmake" ] || missing_pkgs+=('cmake;3.31.6')

if (( ${#missing_pkgs[@]} > 0 )); then
  # Accept SDK licences for the explicitly requested packages without a fixed-length 'y' count;
  # disable pipefail only in the subshell so SIGPIPE on `yes` does not mask sdkmanager's exit code.
  (set +o pipefail; yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "${missing_pkgs[@]}")
fi

printf 'sdk.dir=%s\ncmake.dir=%s/cmake/3.31.6\n' "$ANDROID_HOME" "$ANDROID_HOME" > local.properties

# #574: every variant links the dictionary word reader (native/dictionary-tokenizer), built from source with the
# pinned Rust toolchain in native/dictionary-tokenizer/rust-toolchain.toml. CI installs it with
# dtolnay/rust-toolchain; a local machine needs rustup. Fail here, with the fix, rather than mid-Gradle.
if ! command -v cargo >/dev/null 2>&1; then
  echo 'Rust is required: install rustup, then: rustup toolchain install 1.91.1 --target aarch64-linux-android' >&2
  exit 1
fi
