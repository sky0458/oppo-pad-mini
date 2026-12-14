#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
sdk_root="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
test -n "$sdk_root"
toolchain="$sdk_root/ndk/27.2.12479018/toolchains/llvm/prebuilt/linux-x86_64/bin"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
bash scripts/build-vulkan-shaders.sh "$work"
bash scripts/build-vulkan-compute-shader.sh "$work"
for entry in 'arm64-v8a aarch64-linux-android' 'armeabi-v7a armv7a-linux-androideabi' \
             'x86 i686-linux-android' 'x86_64 x86_64-linux-android'; do
  read -r abi target <<< "$entry"
  lib="$work/$abi.so"
  "$toolchain/${target}26-clang" -std=c11 -O2 -fPIC -shared -Wall -Wextra -Werror -I"$work" \
    native/vulkan/probe.c native/vulkan/compute_upload.c native/vulkan/verify.c native/vulkan/wsi_resources.c native/vulkan/wsi.c native/vulkan/wsi_android.c native/vulkan/desktop_pipeline.c native/vulkan/sample.c native/vulkan/live_texture.c native/vulkan/unified_arena.c native/vulkan/unified_decode.c native/vulkan/live_wsi.c native/vulkan/live_wsi_android.c -Wl,--no-undefined -Wl,-z,max-page-size=16384 \
    -Wl,-z,common-page-size=16384 -ldl -landroid -o "$lib"
  "$toolchain/llvm-readelf" -h -l -d -W "$lib"
  # The Vulkan loader remains optional at runtime. A DT_NEEDED dependency
  # would make loading the core fail on unsupported devices.
  if "$toolchain/llvm-readelf" -d -W "$lib" | grep -F 'libvulkan'; then
    echo "Unexpected hard Vulkan dependency: $abi" >&2
    exit 1
  fi
  "$toolchain/llvm-readelf" -l -W "$lib" | awk '
    $1 == "LOAD" { n++; if ($NF != "0x4000") bad=1 }
    END { if (!n || bad) exit 1 }'
  echo "PASS $abi API26 dynamic loader and 16 KiB ELF alignment"
done
