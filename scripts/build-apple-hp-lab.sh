#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
set -euo pipefail
cd "$(dirname "$0")/.."
test "$(uname -s)" = Linux
output=$(realpath -m "${1:?Output directory required}")
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
toolchain="$sdk/ndk/27.2.12479018/toolchains/llvm/prebuilt/linux-x86_64/bin"
export RUSTUP_TOOLCHAIN=1.85.1
export CARGO_TARGET_DIR="$output/rust-target"
for entry in 'arm64-v8a aarch64-linux-android aarch64-linux-android' \
             'armeabi-v7a armv7-linux-androideabi armv7a-linux-androideabi' \
             'x86 i686-linux-android i686-linux-android' \
             'x86_64 x86_64-linux-android x86_64-linux-android'; do
    read -r abi target clang_target <<< "$entry"
    clang="$toolchain/${clang_target}26-clang"
    test -x "$clang"
    linker="CARGO_TARGET_$(printf '%s' "$target" | tr '[:lower:]-' '[:upper:]_')_LINKER"
    env "$linker=$clang" cargo build --locked --release --lib --target "$target" \
        --manifest-path native/apple-hp/android-ffi/Cargo.toml --features local-media-test
    mkdir -p "$output/jniLibs/$abi"
    "$clang" -std=c11 -O2 -fPIC -shared -Wall -Wextra -Werror -DPAD_HP_LOCAL_FIXTURE \
        native/apple-hp/android-ffi/jni/pad_hp.c "$CARGO_TARGET_DIR/$target/release/libapple_hp_android.a" \
        -Wl,--no-undefined -Wl,--exclude-libs,ALL -Wl,--gc-sections \
        -Wl,--version-script=native/apple-hp/android-ffi/jni/pad_hp.exports \
        -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 -Wl,-z,relro,-z,now \
        -latomic -ldl -llog -lm -o "$output/jniLibs/$abi/libpad_apple_hp.so"
done
