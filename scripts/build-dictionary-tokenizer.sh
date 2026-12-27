#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 3 ]]; then
    echo 'Usage: build-dictionary-tokenizer.sh <ndk-dir> <cargo-output-dir> <jni-output-dir>' >&2
    exit 2
fi

project_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ndk_dir="$1"
cargo_output="$2"
jni_output="$3"

case "$(uname -s)" in
    Darwin)
        host_linker="$(xcrun --find clang)"
        export CARGO_TARGET_AARCH64_APPLE_DARWIN_LINKER="$host_linker"
        host_tag=darwin-x86_64
        ;;
    Linux) host_tag=linux-x86_64 ;;
    *) echo 'Dictionary tokenizer build needs macOS or Linux.' >&2; exit 2 ;;
esac

android_linker="$ndk_dir/toolchains/llvm/prebuilt/$host_tag/bin/aarch64-linux-android33-clang"
if [[ ! -x "$android_linker" ]]; then
    echo 'Android NDK arm64 linker unavailable.' >&2
    exit 1
fi

# Explicit 16 KB ELF max-page-size for Android 15+ devices (#126).
android_rustflags="${RUSTFLAGS:+$RUSTFLAGS }-C link-arg=-Wl,-z,max-page-size=16384"

cd "$project_root/native/dictionary-tokenizer"
CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$android_linker" \
    CC_aarch64_linux_android="$android_linker" \
    CARGO_TARGET_DIR="$cargo_output" \
    RUSTFLAGS="$android_rustflags" \
    cargo build --locked --release --target aarch64-linux-android
mkdir -p "$jni_output/arm64-v8a"
install -m 644 "$cargo_output/aarch64-linux-android/release/libwispr_dictionary_tokenizer.so" \
    "$jni_output/arm64-v8a/libwispr_dictionary_tokenizer.so"
