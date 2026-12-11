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

# Enforce pinned Rust 1.91.1 even inside non-interactive Gradle daemons without ~/.cargo/bin on PATH.
if ! command -v rustup >/dev/null 2>&1; then
    for rust_bin in /opt/homebrew/opt/rustup/bin /opt/homebrew/bin "$HOME/.cargo/bin"; do
        if [[ -x "$rust_bin/rustup" ]]; then
            export PATH="$rust_bin:$PATH"
            break
        fi
    done
fi

if command -v rustup >/dev/null 2>&1; then
    if ! rustup toolchain list | grep -q '^1\.91\.1\b' ||
       ! rustup target list --installed --toolchain 1.91.1 2>/dev/null | grep -q '^aarch64-linux-android$'; then
        echo 'Pinned Rust toolchain 1.91.1 with target aarch64-linux-android is required. Install with: rustup toolchain install 1.91.1 --target aarch64-linux-android' >&2
        exit 1
    fi
    export RUSTUP_TOOLCHAIN=1.91.1
    if ! rustc_path="$(rustup which rustc --toolchain 1.91.1 2>/dev/null)" ||
       ! cargo_path="$(rustup which cargo --toolchain 1.91.1 2>/dev/null)"; then
        echo 'Pinned Rust toolchain 1.91.1 cargo/rustc binaries missing.' >&2
        exit 1
    fi
    export PATH="$(dirname "$cargo_path"):$(dirname "$rustc_path"):$PATH"
else
    found_toolchain_bin=""
    for candidate in "$HOME"/.rustup/toolchains/1.91.1-*/bin; do
        if [[ -x "$candidate/cargo" && -x "$candidate/rustc" ]]; then
            found_toolchain_bin="$candidate"
            break
        fi
    done
    if [[ -n "$found_toolchain_bin" ]]; then
        export PATH="$found_toolchain_bin:$PATH"
    fi
fi

if ! command -v cargo >/dev/null 2>&1 || ! command -v rustc >/dev/null 2>&1; then
    echo 'Pinned Rust 1.91.1 cargo/rustc unavailable. Install with: rustup toolchain install 1.91.1 --target aarch64-linux-android' >&2
    exit 1
fi

rustc_version="$(rustc --version)"
case "$rustc_version" in
    "rustc 1.91.1"|"rustc 1.91.1 "*|"rustc 1.91.1-"*) ;;
    *)
        echo "Expected pinned Rust 1.91.1, found: $rustc_version" >&2
        exit 1
        ;;
esac

cd "$project_root/native/dictionary-tokenizer"
# Isolate CARGO_HOME (sharing only registry/git for Swatinem/rust-cache) and pin RUSTC so ambient
# ~/.cargo/config.toml or RUSTFLAGS cannot alter cached or fresh compiler outputs.
real_cargo_home="${CARGO_HOME:-$HOME/.cargo}"
isolated_cargo_home="$cargo_output/.cargo-home"
mkdir -p "$real_cargo_home/registry" "$real_cargo_home/git" "$isolated_cargo_home"
ln -sfn "$real_cargo_home/registry" "$isolated_cargo_home/registry"
ln -sfn "$real_cargo_home/git" "$isolated_cargo_home/git"

unset RUSTFLAGS CARGO_ENCODED_RUSTFLAGS CARGO_BUILD_RUSTFLAGS \
    CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS CARGO_TARGET_AARCH64_APPLE_DARWIN_RUSTFLAGS \
    RUSTC RUSTC_WRAPPER RUSTC_WORKSPACE_WRAPPER \
    CARGO_BUILD_RUSTC CARGO_BUILD_RUSTC_WRAPPER CARGO_BUILD_RUSTC_WORKSPACE_WRAPPER \
    CARGO_INCREMENTAL \
    CARGO_PROFILE_RELEASE_OPT_LEVEL CARGO_PROFILE_RELEASE_LTO CARGO_PROFILE_RELEASE_CODEGEN_UNITS
CARGO_HOME="$isolated_cargo_home" \
    RUSTC="$(command -v rustc)" \
    RUSTC_WRAPPER="" \
    RUSTC_WORKSPACE_WRAPPER="" \
    CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$android_linker" \
    CC_aarch64_linux_android="$android_linker" \
    CARGO_TARGET_DIR="$cargo_output" \
    cargo build --locked --release --target aarch64-linux-android
mkdir -p "$jni_output/arm64-v8a"
install -m 644 "$cargo_output/aarch64-linux-android/release/libwispr_dictionary_tokenizer.so" \
    "$jni_output/arm64-v8a/libwispr_dictionary_tokenizer.so"
