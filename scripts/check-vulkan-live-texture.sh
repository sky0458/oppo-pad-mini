#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
bash scripts/build-vulkan-shaders.sh "$work"
for file in probe wsi_resources desktop_pipeline live_texture live_wsi live_texture_xcb_test; do
    cc -std=c11 -O2 -Wall -Wextra -Werror -DEVNC_LIVE_TEST -I"$work" -c "native/vulkan/$file.c" -o "$work/$file.o"
done
rustc +1.85.1 --edition=2021 --crate-type staticlib -C opt-level=3 native/vulkan/live_budget_test.rs -o "$work/libbudget.a"
cc "$work"/*.o "$work/libbudget.a" -ldl -lxcb -lpthread -lm -o "$work/live"
icd=$(find /usr/share/vulkan/icd.d -name '*lvp*json' -print -quit)
test -n "$icd" && test -f "$icd"
layer=$(find /usr/share/vulkan/explicit_layer.d -iname '*khronos*validation*json' -print -quit)
test -n "$layer" && test -f "$layer"
VK_DRIVER_FILES="$icd" VK_INSTANCE_LAYERS=VK_LAYER_KHRONOS_validation \
 VK_LAYER_ENABLES=VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT \
 timeout 180s xvfb-run -a -s '-screen 0 3840x2160x24' "$work/live" 2>&1 | tee "$work/validation.log"
if grep -Ei 'Validation Error|VUID-|SYNC-HAZARD|failed to load.*validation|layer.*not found' "$work/validation.log"; then
 exit 1
fi
