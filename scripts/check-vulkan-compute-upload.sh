#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
bash scripts/build-vulkan-compute-shader.sh "$work"
rustc +1.85.1 --edition=2021 --crate-type staticlib -C opt-level=3 native/vulkan/live_budget_test.rs -o "$work/libbudget.a"
cc -std=c11 -O2 -Wall -Wextra -Werror -I"$work" native/vulkan/probe.c native/vulkan/compute_upload.c native/vulkan/compute_upload_test.c "$work/libbudget.a" -ldl -lpthread -lm -o "$work/oracle"
icd=$(find /usr/share/vulkan/icd.d -name '*lvp*json' -print -quit)
test -n "$icd" && test -f "$icd"
layer=$(find /usr/share/vulkan/explicit_layer.d -iname '*khronos*validation*json' -print -quit)
test -n "$layer" && test -f "$layer"
export VK_DRIVER_FILES="$icd"
export VK_INSTANCE_LAYERS=VK_LAYER_KHRONOS_validation
export VK_LAYER_ENABLES=VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT
timeout 180s "$work/oracle" 2>&1 | tee "$work/validation.log"
# Same resources and independent RGBA oracle; no production mode or fallback.
bash scripts/build-vulkan-compute-shader.sh "$work/tiled" tiled-test
cc -std=c11 -O2 -Wall -Wextra -Werror -DEVNC_TEST_TILED_STAGING=1 -I"$work/tiled" native/vulkan/probe.c native/vulkan/compute_upload.c native/vulkan/compute_upload_test.c "$work/libbudget.a" -ldl -lpthread -lm -o "$work/tiled-oracle"
timeout 180s "$work/tiled-oracle" 2>&1 | tee -a "$work/validation.log"
if grep -Ei 'Validation Error|VUID-|SYNC-HAZARD|failed to load.*validation|layer.*not found' "$work/validation.log"; then exit 1; fi
