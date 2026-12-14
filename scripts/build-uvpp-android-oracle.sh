#!/usr/bin/env bash
# Build an isolated arm64 executable; never install an APK or change a device.
set -euo pipefail
cd "$(dirname "$0")/.."
out=${1:?output directory}
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
case "$(uname -s)" in
    Linux) host=linux-x86_64 ;;
    Darwin) host=darwin-x86_64 ;;
    *) exit 2 ;;
esac
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$sdk/ndk/27.2.12479018/toolchains/llvm/prebuilt/$host/bin/aarch64-linux-android26-clang"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$out"
bash scripts/build-vulkan-shaders.sh "$work"
cargo +1.85.1 run --locked --quiet --manifest-path native/Cargo.toml --bin uvpp-oracle > "$work/vectors"
cargo +1.85.1 build --locked --manifest-path native/Cargo.toml --release --lib --target aarch64-linux-android
"$CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER" -I"$work" -std=c11 -DEVNC_UVPP_ORACLE -DEVNC_UVPP_RUST \
    -Wall -Wextra -Werror -O2 native/vulkan/{probe,unified_arena,unified_decode,desktop_pipeline,unified_oracle}.c \
    "${CARGO_TARGET_DIR:-native/target}/aarch64-linux-android/release/libmvs_idct_prototype.a" \
    -ldl -lm -llog -latomic -landroid -o "$work/uvpp-oracle"
mv "$work/uvpp-oracle" "$work/vectors" "$out/"
sha256sum "$out/uvpp-oracle" "$out/vectors"
