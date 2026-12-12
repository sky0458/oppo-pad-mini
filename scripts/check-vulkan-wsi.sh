#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
ulimit -c 0
cc -std=c11 -O2 -Wall -Wextra -Werror -Inative/vulkan \
  native/vulkan/probe.c native/vulkan/wsi_resources.c native/vulkan/wsi.c native/vulkan/wsi_xcb_test.c \
  -ldl -lxcb -o "$work/wsi"
icd=$(find /usr/share/vulkan/icd.d -name '*lvp*json' -print -quit)
test -n "$icd" && test -f "$icd"
layer=$(find /usr/share/vulkan/explicit_layer.d -iname '*khronos*validation*json' -print -quit)
test -n "$layer" && test -f "$layer"
echo "Software ICD: $icd; validation manifest: $layer"
VK_DRIVER_FILES="$icd" VK_INSTANCE_LAYERS=VK_LAYER_KHRONOS_validation \
  VK_LAYER_ENABLES=VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT \
  timeout 180s xvfb-run -a -s '-screen 0 1920x1080x24' "$work/wsi" 2>&1 | tee "$work/validation.log"
if grep -Ei 'Validation Error|VUID-|SYNC-HAZARD|failed to load.*validation|layer.*not found' "$work/validation.log"; then
  echo "Vulkan WSI validation failed" >&2
  exit 1
fi
