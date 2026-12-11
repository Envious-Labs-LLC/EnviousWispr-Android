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

toolchain_toml="$project_root/native/dictionary-tokenizer/rust-toolchain.toml"
if [[ ! -f "$toolchain_toml" ]]; then
    echo "Missing Rust toolchain manifest: $toolchain_toml" >&2
    exit 1
fi
pinned_rust="$(sed -n 's/^[[:space:]]*channel[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' "$toolchain_toml" | head -n1)"
if [[ -z "$pinned_rust" ]]; then
    echo "Could not parse toolchain channel from $toolchain_toml" >&2
    exit 1
fi

# Enforce pinned Rust from rust-toolchain.toml even inside non-interactive Gradle daemons without ~/.cargo/bin on PATH.
if ! command -v rustup >/dev/null 2>&1; then
    for rust_bin in /opt/homebrew/opt/rustup/bin /opt/homebrew/bin "$HOME/.cargo/bin"; do
        if [[ -x "$rust_bin/rustup" ]]; then
            export PATH="$rust_bin:$PATH"
            break
        fi
    done
fi

if command -v rustup >/dev/null 2>&1; then
    if ! rustup toolchain list | awk -v tc="$pinned_rust" '($1 == tc || index($1, tc "-") == 1) {found=1} END{exit !found}' ||
       ! rustup target list --installed --toolchain "$pinned_rust" 2>/dev/null | grep -q '^aarch64-linux-android$'; then
        if ! rustup toolchain install "$pinned_rust" --profile minimal --target aarch64-linux-android --no-self-update; then
            echo "Pinned Rust toolchain $pinned_rust with target aarch64-linux-android is required. Install with: rustup toolchain install $pinned_rust --target aarch64-linux-android" >&2
            exit 1
        fi
    fi
    export RUSTUP_TOOLCHAIN="$pinned_rust"
    if ! rustc_path="$(rustup which rustc --toolchain "$pinned_rust" 2>/dev/null)" ||
       ! cargo_path="$(rustup which cargo --toolchain "$pinned_rust" 2>/dev/null)"; then
        echo "Pinned Rust toolchain $pinned_rust cargo/rustc binaries missing." >&2
        exit 1
    fi
    export PATH="$(dirname "$cargo_path"):$(dirname "$rustc_path"):$PATH"
else
    found_toolchain_bin=""
    # Same root Gradle's DictionaryToolchainIdentity fingerprints: RUSTUP_HOME when set, else ~/.rustup.
    rustup_home="${RUSTUP_HOME:-$HOME/.rustup}"
    for candidate in "$rustup_home"/toolchains/"$pinned_rust" "$rustup_home"/toolchains/"$pinned_rust"-*; do
        if [[ -x "$candidate/bin/cargo" && -x "$candidate/bin/rustc" ]]; then
            found_toolchain_bin="$candidate/bin"
            break
        fi
    done
    if [[ -n "$found_toolchain_bin" ]]; then
        export PATH="$found_toolchain_bin:$PATH"
    fi
fi

if ! command -v cargo >/dev/null 2>&1 || ! command -v rustc >/dev/null 2>&1; then
    echo "Pinned Rust $pinned_rust cargo/rustc unavailable. Install with: rustup toolchain install $pinned_rust --target aarch64-linux-android" >&2
    exit 1
fi

rustc_version="$(rustc --version)"
case "$rustc_version" in
    "rustc $pinned_rust"|"rustc $pinned_rust "*|"rustc $pinned_rust-"*) ;;
    *)
        echo "Expected pinned Rust $pinned_rust (from $toolchain_toml), found: $rustc_version" >&2
        exit 1
        ;;
esac

# Resolve any relative CARGO_HOME before changing directory into native/dictionary-tokenizer,
# keeping Cargo's shared .package-cache lock together with its registry and git caches.
if [[ -n "${CARGO_HOME:-}" ]]; then
    mkdir -p "$CARGO_HOME"
    export CARGO_HOME="$(cd "$CARGO_HOME" && pwd)"
fi

cd "$project_root/native/dictionary-tokenizer"
unset RUSTFLAGS CARGO_ENCODED_RUSTFLAGS CARGO_BUILD_RUSTFLAGS \
    CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS CARGO_TARGET_AARCH64_APPLE_DARWIN_RUSTFLAGS \
    RUSTC RUSTC_WRAPPER RUSTC_WORKSPACE_WRAPPER \
    CARGO_BUILD_RUSTC CARGO_BUILD_RUSTC_WRAPPER CARGO_BUILD_RUSTC_WORKSPACE_WRAPPER \
    CARGO_INCREMENTAL \
    CARGO_PROFILE_RELEASE_OPT_LEVEL CARGO_PROFILE_RELEASE_LTO CARGO_PROFILE_RELEASE_CODEGEN_UNITS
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
