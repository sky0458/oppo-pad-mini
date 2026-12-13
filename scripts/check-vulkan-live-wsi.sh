#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
bash scripts/build-vulkan-shaders.sh "$work"
bash scripts/build-vulkan-compute-shader.sh "$work"
cc -I"$work" -std=c11 -O2 -Wall -Wextra -Werror -DEVNC_LIVE_TEST -Inative/vulkan \
 native/vulkan/probe.c native/vulkan/wsi_resources.c native/vulkan/desktop_pipeline.c native/vulkan/compute_upload.c native/vulkan/live_texture.c native/vulkan/live_wsi.c native/vulkan/live_wsi_xcb_test.c \
 -ldl -lxcb -o "$work/live"
icd=$(find /usr/share/vulkan/icd.d -name '*lvp*json' -print -quit)
test -n "$icd" && test -f "$icd"
layer=$(find /usr/share/vulkan/explicit_layer.d -iname '*khronos*validation*json' -print -quit)
test -n "$layer" && test -f "$layer"
VK_DRIVER_FILES="$icd" VK_INSTANCE_LAYERS=VK_LAYER_KHRONOS_validation \
 VK_LAYER_ENABLES=VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT \
 timeout 120s xvfb-run -a -s '-screen 0 1920x1080x24' "$work/live" 2>&1 | tee "$work/validation.log"
if grep -Ei 'Validation Error|VUID-|SYNC-HAZARD|failed to load.*validation|layer.*not found' "$work/validation.log"; then
 exit 1
fi
