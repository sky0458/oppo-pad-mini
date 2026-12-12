#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
ulimit -c 0
bash scripts/build-vulkan-shaders.sh "$work"
for file in probe verify wsi_resources wsi desktop_pipeline sample sample_xcb; do
    cc -std=c11 -O2 -Wall -Wextra -Werror -I"$work" -c "native/vulkan/$file.c" -o "$work/$file.o"
done
ar rcs "$work/libevnc_vulkan_oracle.a" "$work"/*.o
rustc +1.85.1 --edition=2021 --cfg evnc_sample -C opt-level=3 native/vulkan/verify_main.rs \
    -L "native=$work" -l static=evnc_vulkan_oracle -l dl -l xcb -o "$work/verify"
icd=$(find /usr/share/vulkan/icd.d -name '*lvp*json' -print -quit)
test -n "$icd" && test -f "$icd"
layer=$(find /usr/share/vulkan/explicit_layer.d -iname '*khronos*validation*json' -print -quit)
test -n "$layer" && test -f "$layer"
VK_DRIVER_FILES="$icd" VK_INSTANCE_LAYERS=VK_LAYER_KHRONOS_validation \
    VK_LAYER_ENABLES=VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT \
    timeout 180s xvfb-run -a -s '-screen 0 1920x1080x24' "$work/verify" 2>&1 | tee "$work/validation.log"
if grep -Ei 'Validation Error|VUID-|SYNC-HAZARD|failed to load.*validation|layer.*not found' "$work/validation.log"; then
    exit 1
fi
