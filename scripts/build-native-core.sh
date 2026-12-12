#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
output=${1:?Output directory required}
sdk_root="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
ndk="$sdk_root/ndk/27.2.12479018"
case "$(uname -s)" in
    Linux) host=linux-x86_64 ;;
    Darwin) host=darwin-x86_64 ;;
    *) echo "Run Native candidate build on Linux/macOS" >&2; exit 2 ;;
esac
toolchain="$ndk/toolchains/llvm/prebuilt/$host/bin"
export RUSTUP_TOOLCHAIN=1.85.1
for entry in 'arm64-v8a aarch64-linux-android aarch64-linux-android' \
             'armeabi-v7a armv7-linux-androideabi armv7a-linux-androideabi' \
             'x86 i686-linux-android i686-linux-android' \
             'x86_64 x86_64-linux-android x86_64-linux-android'; do
    read -r abi target clang_target <<< "$entry"
    clang="$toolchain/${clang_target}26-clang"
    test -x "$clang"
    rustup target add --toolchain "$RUSTUP_TOOLCHAIN" "$target"
    linker="CARGO_TARGET_$(printf '%s' "$target" | tr '[:lower:]-' '[:upper:]_')_LINKER"
    env "$linker=$clang" cargo build --locked --release --lib --target "$target" --manifest-path native/Cargo.toml
    mkdir -p "$output/$abi"
    "$clang" -std=c11 -O3 -fPIC -shared -Wall -Wextra -Werror \
        native/jni/pixel_bridge.c native/jni/zlib_stream.c native/jni/frame_session.c native/jni/socket_receive.c "native/target/$target/release/libmvs_idct_prototype.a" \
        -Wl,--no-undefined -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384 \
        -Wl,-z,common-page-size=16384 -ldl -llog -lm -latomic -lz -ljnigraphics -landroid \
        -o "$output/$abi/libexternal_vnc_core.so"
done

# Separate library deliberately preserves the CPU crate and core link inputs.
bash scripts/build-native-vulkan.sh "$output"
