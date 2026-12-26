#!/bin/sh
# Builds native Rust components for Antigravity Android Terminal:
#   1. localdesktop/proot-rs (`libproot_rs.so`, `libproot_rs_loader.so` for arm64-v8a)
#   2. antigravity-pty-rs (`libantigravity_pty_rs.so` across Android ABIs)
# Applies 16 KB ELF page alignment (`-Wl,-z,max-page-size=16384`) for Android 15-17 devices.

set -eu

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
MODULE_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
ROOT_DIR="$(cd "$MODULE_DIR/.." && pwd)"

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
PTY_MANIFEST="$MODULE_DIR/src/main/rust/antigravity-pty-rs/Cargo.toml"
PROOT_MANIFEST="${PROOT_RS_MANIFEST:-/Users/mohan/.gemini/antigravity/brain/408dd534-6257-4ba4-8427-866c566dd9a5/scratch/refs/proot-rs/Cargo.toml}"

build_pty_for_abi() {
    local rust_target="$1"
    local abi="$2"
    local clang_prefix="$3"
    local upper_target
    upper_target="$(printf '%s' "$rust_target" | tr '[:lower:]-' '[:upper:]_')"
    local lower_target
    lower_target="$(printf '%s' "$rust_target" | tr '-' '_')"

    local cc="$TOOLCHAIN_BIN/${clang_prefix}26-clang"
    [ -x "$cc" ] || cc="$TOOLCHAIN_BIN/${clang_prefix}-clang"
    local ar="$TOOLCHAIN_BIN/llvm-ar"

    echo "Building antigravity-pty-rs for $abi ($rust_target)..."
    env \
        "CARGO_TARGET_${upper_target}_LINKER=$cc" \
        "CARGO_TARGET_${upper_target}_RUSTFLAGS=-C link-arg=-Wl,-z,max-page-size=16384" \
        "CC_${lower_target}=$cc" \
        "AR_${lower_target}=$ar" \
        cargo build --release --manifest-path "$PTY_MANIFEST" --target "$rust_target"

    local target_dir
    target_dir="$(dirname "$PTY_MANIFEST")/target/$rust_target/release"
    mkdir -p "$JNI_LIBS/$abi"
    cp "$target_dir/libantigravity_pty_rs.so" "$JNI_LIBS/$abi/libantigravity_pty_rs.so"
    "$TOOLCHAIN_BIN/llvm-strip" "$JNI_LIBS/$abi/libantigravity_pty_rs.so" 2>/dev/null || true
}

build_pty_for_abi "aarch64-linux-android" "arm64-v8a" "aarch64-linux-android"
build_pty_for_abi "armv7-linux-androideabi" "armeabi-v7a" "armv7a-linux-androideabi"
build_pty_for_abi "x86_64-linux-android" "x86_64" "x86_64-linux-android"
build_pty_for_abi "i686-linux-android" "x86" "i686-linux-android"

if [ -f "$PROOT_MANIFEST" ]; then
    echo "Building proot-rs & proot-rs-loader for arm64-v8a..."
    cc="$TOOLCHAIN_BIN/aarch64-linux-android26-clang"
    ar="$TOOLCHAIN_BIN/llvm-ar"
    env \
        "CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$cc" \
        "CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS=-C link-arg=-Wl,-z,max-page-size=16384" \
        "CC_aarch64_linux_android=$cc" \
        "AR_aarch64_linux_android=$ar" \
        cargo build --release --manifest-path "$PROOT_MANIFEST" --target aarch64-linux-android \
        --bin proot-rs --bin proot-rs-loader

    proot_out="$(dirname "$PROOT_MANIFEST")/target/aarch64-linux-android/release"
    mkdir -p "$JNI_LIBS/arm64-v8a"
    cp "$proot_out/proot-rs" "$JNI_LIBS/arm64-v8a/libproot_rs.so"
    cp "$proot_out/proot-rs-loader" "$JNI_LIBS/arm64-v8a/libproot_rs_loader.so"
fi

echo "Native Rust artifacts ready under $JNI_LIBS:"
ls -lh "$JNI_LIBS"/arm64-v8a/ || true
