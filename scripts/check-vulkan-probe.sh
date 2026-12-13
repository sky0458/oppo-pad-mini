#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cc -std=c11 -O2 -Wall -Wextra -Werror -Inative/vulkan \
  native/vulkan/probe.c native/vulkan/probe_test.c -ldl -o "$work/probe"
cc -std=c11 -O2 -Wall -Wextra -Werror -DEVNC_TEST_MISSING_LOADER -Inative/vulkan \
  native/vulkan/probe.c native/vulkan/probe_test.c -ldl -o "$work/missing"
# Missing loader must fail closed without affecting the CPU backend.
timeout 30s "$work/missing" --missing-loader
# Missing ICD is different from missing loader; do not silently use hardware.
VK_DRIVER_FILES="$work/nonexistent-icd.json" timeout 30s "$work/probe" --missing-driver
icd=$(find /usr/share/vulkan/icd.d -name '*lvp*json' -print -quit)
test -n "$icd" && test -f "$icd"
layer=$(find /usr/share/vulkan/explicit_layer.d -iname '*khronos*validation*json' -print -quit)
test -n "$layer" && test -f "$layer"
echo "Software ICD: $icd; validation manifest: $layer"
VK_DRIVER_FILES="$icd" VK_INSTANCE_LAYERS=VK_LAYER_KHRONOS_validation \
  timeout 60s "$work/probe" 2>&1 | tee "$work/validation.log"
if grep -Ei 'Validation Error|VUID-|failed to load.*validation|layer.*not found' "$work/validation.log"; then
  echo "Vulkan validation failed" >&2
  exit 1
fi
