#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
ulimit -c 0
cc -std=c11 -O2 -Wall -Wextra -Werror -c native/vulkan/probe.c -o "$work/probe.o"
cc -std=c11 -O2 -Wall -Wextra -Werror -c native/vulkan/verify.c -o "$work/verify.o"
ar rcs "$work/libevnc_vulkan_oracle.a" "$work/probe.o" "$work/verify.o"
rustc +1.85.1 --edition=2021 -C opt-level=3 native/vulkan/verify_main.rs \
  -L "native=$work" -l static=evnc_vulkan_oracle -l dl -o "$work/verify"
icd=$(find /usr/share/vulkan/icd.d -name '*lvp*json' -print -quit)
test -n "$icd" && test -f "$icd"
layer=$(find /usr/share/vulkan/explicit_layer.d -iname '*khronos*validation*json' -print -quit)
test -n "$layer" && test -f "$layer"
echo "Software ICD: $icd; validation manifest: $layer"
VK_DRIVER_FILES="$icd" VK_INSTANCE_LAYERS=VK_LAYER_KHRONOS_validation \
  VK_LAYER_ENABLES=VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT \
  timeout 180s "$work/verify" 2>&1 | tee "$work/validation.log"
if grep -Ei 'Validation Error|VUID-|SYNC-HAZARD|failed to load.*validation|layer.*not found' "$work/validation.log"; then
  echo "Vulkan validation failed" >&2
  exit 1
fi
