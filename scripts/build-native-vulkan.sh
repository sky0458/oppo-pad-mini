#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
output=${1:?Output directory required}
sdk_root="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
case "$(uname -s)" in
    Linux) host=linux-x86_64 ;;
    Darwin) host=darwin-x86_64 ;;
    *) exit 2 ;;
esac
toolchain="$sdk_root/ndk/27.2.12479018/toolchains/llvm/prebuilt/$host/bin"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
bash scripts/build-vulkan-shaders.sh "$work"
bash scripts/build-vulkan-compute-shader.sh "$work"
for entry in 'arm64-v8a aarch64-linux-android aarch64-linux-android' \
             'armeabi-v7a armv7-linux-androideabi armv7a-linux-androideabi' \
             'x86 i686-linux-android i686-linux-android' \
             'x86_64 x86_64-linux-android x86_64-linux-android'; do
    read -r abi target clang_target <<< "$entry"
    clang="$toolchain/${clang_target}26-clang"
    rustup target add --toolchain 1.85.1 "$target"
    rustc +1.85.1 --edition=2021 --crate-type staticlib --target "$target" \
        -C opt-level=3 -C codegen-units=1 native/vulkan/gpu_budget_owner.rs -o "$work/budget-$abi.a"
    mkdir -p "$output/$abi"
    lib="$output/$abi/libexternal_vnc_vulkan.so"
    "$clang" -std=c11 -O3 -fPIC -shared -Wall -Wextra -Werror -I"$work" \
        native/vulkan/probe.c native/vulkan/wsi_resources.c native/vulkan/desktop_pipeline.c \
        native/vulkan/compute_upload.c native/vulkan/live_texture.c native/vulkan/unified_arena.c native/vulkan/unified_decode.c native/vulkan/live_wsi.c native/vulkan/sparse_lease.c native/vulkan/live_wsi_android.c \
        native/jni/vulkan_session.c "$work/budget-$abi.a" \
        -Wl,--no-undefined -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384 \
        -Wl,-z,common-page-size=16384 -ldl -llog -lm -latomic -landroid -o "$lib"
    "$toolchain/llvm-readelf" -d -W "$lib" > "$work/dynamic-$abi.txt"
    if grep -F 'libvulkan' "$work/dynamic-$abi.txt"; then exit 1; fi
    "$toolchain/llvm-readelf" -Ws "$lib" > "$work/symbols-$abi.txt"
    for symbol in Version ArenaBytes Open Begin Upload UploadLease PlanLease PlanSparse BeginSparse AdvanceSparse AckLease Step Stats; do
        grep -F "Java_io_github_externalvnc_controller_VulkanSurfaceSession_native$symbol" "$work/symbols-$abi.txt" >/dev/null
    done
    if grep -E 'evnc_vk_live_test_|evnc_vk_wsi_diagnostic|evnc_vk_verify_texture' "$work/symbols-$abi.txt"; then exit 1; fi
    "$toolchain/llvm-readelf" --dyn-syms -W "$output/$abi/libexternal_vnc_core.so" > "$work/core-$abi.txt"
    for symbol in copy plan ack snapshot unpin plan_direct; do
        awk -v name="evnc_gpu_lease_${symbol}_v1" '$5 == "GLOBAL" && $6 == "DEFAULT" && $7 ~ /^[0-9]+$/ && $8 == name {found=1} END {exit !found}' "$work/core-$abi.txt"
    done
    for symbol in ArenaVersion RequiredUvpp CreateUvpp SharedArenaBytes; do
        name="Java_io_github_externalvnc_repo_manager_rfb_codec_NativeFrameSession_00024ArenaSelection_native$symbol"
        awk -v name="$name" '$5 == "GLOBAL" && $6 == "DEFAULT" && $7 ~ /^[0-9]+$/ && $8 == name {found=1} END {exit !found}' "$work/core-$abi.txt"
    done
    for symbol in plan peek copy ack; do
        awk -v name="evnc_gpu_lease_${symbol}_v4" '$5 == "GLOBAL" && $6 == "DEFAULT" && $7 ~ /^[0-9]+$/ && $8 == name {found=1} END {exit !found}' "$work/core-$abi.txt"
    done
    if grep -E 'evnc_gpu_lease_(plan|peek|copy|ack)_v[23]([[:space:]]|$)' "$work/core-$abi.txt"; then exit 1; fi
    echo "PASS $abi: packaged Vulkan worker ABI, dynamic loader, V1/V4 and direct UVPP lease bridges, no diagnostic entry points"
done
