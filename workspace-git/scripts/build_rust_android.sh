#!/bin/sh
# Builds Antigravity native Rust workspace core (`libantigravity_workspace_rs.so`) across Android ABIs
# with 16 KB ELF page alignment (`-Wl,-z,max-page-size=16384`) for Android 15-17 devices.

set -eu

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
MODULE_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"

export PATH="/opt/homebrew/opt/rustup/bin:$HOME/.cargo/bin:$PATH"

NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Library/Android/sdk}/ndk/28.0.13004108}"
if [ ! -d "$NDK_HOME" ]; then
    NDK_HOME="$(ls -d "$HOME/Library/Android/sdk/ndk/"* 2>/dev/null | sort -V | tail -n 1 || true)"
fi
if [ -z "$NDK_HOME" ] || [ ! -d "$NDK_HOME" ]; then
    echo "Android NDK not found under ANDROID_NDK_HOME or ~/Library/Android/sdk/ndk" >&2
    exit 1
fi

HOST_TAG=""
for candidate in darwin-arm64 darwin-x86_64 linux-x86_64; do
    if [ -d "$NDK_HOME/toolchains/llvm/prebuilt/$candidate/bin" ]; then
        HOST_TAG="$candidate"
        break
    fi
done
if [ -z "$HOST_TAG" ]; then
    echo "Unsupported NDK host under $NDK_HOME" >&2
    exit 1
fi
TOOLCHAIN_BIN="$NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG/bin"

JNI_LIBS="$MODULE_DIR/src/main/jniLibs"
MANIFEST="$MODULE_DIR/src/main/rust/antigravity-workspace-rs/Cargo.toml"

build_for_abi() {
    local rust_target="$1"
    local abi="$2"
    local clang_prefix="$3"
    local upper_target
    upper_target="$(printf '%s' "$rust_target" | tr '[:lower:]-' '[:upper:]_')"
    local lower_target
    lower_target="$(printf '%s' "$rust_target" | tr '-' '_')"

    local cc="$TOOLCHAIN_BIN/${clang_prefix}26-clang"
    [ -x "$cc" ] || cc="$TOOLCHAIN_BIN/${clang_prefix}-clang"
    local cxx="$TOOLCHAIN_BIN/${clang_prefix}26-clang++"
    [ -x "$cxx" ] || cxx="$TOOLCHAIN_BIN/${clang_prefix}-clang++"
    local ar="$TOOLCHAIN_BIN/llvm-ar"

    echo "Building antigravity-workspace-rs for $abi ($rust_target)..."
    env \
        "CARGO_TARGET_${upper_target}_LINKER=$cc" \
        "CARGO_TARGET_${upper_target}_RUSTFLAGS=-C link-arg=-Wl,-z,max-page-size=16384" \
        "CC_${lower_target}=$cc" \
        "CXX_${lower_target}=$cxx" \
        "AR_${lower_target}=$ar" \
        cargo build --release --manifest-path "$MANIFEST" --target "$rust_target"

    local target_dir
    target_dir="$(dirname "$MANIFEST")/target/$rust_target/release"
    mkdir -p "$JNI_LIBS/$abi"
    cp "$target_dir/libantigravity_workspace_rs.so" "$JNI_LIBS/$abi/libantigravity_workspace_rs.so"
    "$TOOLCHAIN_BIN/llvm-strip" "$JNI_LIBS/$abi/libantigravity_workspace_rs.so" 2>/dev/null || true
    ls -lh "$JNI_LIBS/$abi/libantigravity_workspace_rs.so"
}

if [ "${1:-}" = "--host" ]; then
    echo "Building antigravity-workspace-rs for host tests..."
    cargo build --release --manifest-path "$MANIFEST"
    exit 0
fi

build_for_abi "aarch64-linux-android" "arm64-v8a" "aarch64-linux-android"
build_for_abi "armv7-linux-androideabi" "armeabi-v7a" "armv7a-linux-androideabi"
build_for_abi "x86_64-linux-android" "x86_64" "x86_64-linux-android"
build_for_abi "i686-linux-android" "x86" "i686-linux-android"

if [ "${1:-}" = "--with-host" ]; then
    echo "Building antigravity-workspace-rs for host..."
    cargo build --release --manifest-path "$MANIFEST"
fi

echo "Native workspace libraries ready under $JNI_LIBS"
