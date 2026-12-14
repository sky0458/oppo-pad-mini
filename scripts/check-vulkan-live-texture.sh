#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
bash scripts/build-vulkan-shaders.sh "$work"
bash scripts/build-vulkan-compute-shader.sh "$work"
for file in probe wsi_resources desktop_pipeline compute_upload live_texture unified_arena unified_decode live_wsi sparse_lease live_texture_xcb_test; do
    cc -std=c11 -O2 -Wall -Wextra -Werror -DEVNC_LIVE_TEST -I"$work" -c "native/vulkan/$file.c" -o "$work/$file.o"
done
rustc +1.85.1 --edition=2021 --crate-type staticlib -C opt-level=3 native/vulkan/live_budget_test.rs -o "$work/libbudget.a"
# The real Rust frame registry stays in a separate DSO, exactly as on Android.
# Test DSO exposes fixture creation functions too; shipping core hides Rust.
cargo +1.85.1 build --locked --release --lib --manifest-path native/Cargo.toml
# Fixed paired staging observation; correctness is mandatory, timing is
# diagnostic only. Run after compiling the same production Lease walker.
cargo +1.85.1 test --locked --release --lib --manifest-path native/Cargo.toml \
    staging_copy_paired_host_diagnostic -- --ignored --nocapture --test-threads=1
java_home="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}"
cat > "$work/core.exports" <<'MAP'
{
    global:
        evnc_gpu_lease_copy_v1;
        evnc_gpu_lease_plan_v1;
        evnc_gpu_lease_ack_v1;
        evnc_gpu_lease_plan_v4;
        evnc_gpu_lease_peek_v4;
        evnc_gpu_lease_copy_v4;
        evnc_gpu_lease_ack_v4;
        evnc_frame_required;
        evnc_frame_create;
        evnc_frame_begin;
        evnc_frame_raw;
        evnc_frame_commit_auto;
        evnc_frame_acquire;
        evnc_frame_finish;
        evnc_frame_surface_plan;
        evnc_frame_close;
    local: *;
};
MAP
cc -D_DEFAULT_SOURCE -std=c11 -O3 -fPIC -shared -Wall -Wextra -Werror \
    -I"$java_home/include" -I"$java_home/include/linux" native/jni/frame_session.c \
    native/target/release/libmvs_idct_prototype.a -Wl,--no-undefined -Wl,--version-script="$work/core.exports" -ldl -lpthread -lm -lrt -lutil \
    -o "$work/libexternal_vnc_core.so"
cc "$work"/*.o "$work/libbudget.a" -L"$work" -lexternal_vnc_core -ldl -lxcb -lpthread -lm -o "$work/live"
icd=$(find /usr/share/vulkan/icd.d -name '*lvp*json' -print -quit)
test -n "$icd" && test -f "$icd"
layer=$(find /usr/share/vulkan/explicit_layer.d -iname '*khronos*validation*json' -print -quit)
test -n "$layer" && test -f "$layer"
VK_DRIVER_FILES="$icd" VK_INSTANCE_LAYERS=VK_LAYER_KHRONOS_validation \
 VK_LAYER_ENABLES=VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT \
 LD_LIBRARY_PATH="$work${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" \
 timeout 180s xvfb-run -a -s '-screen 0 3840x2160x24' "$work/live" 2>&1 | tee "$work/validation.log"
if grep -Ei 'Validation Error|VUID-|SYNC-HAZARD|failed to load.*validation|layer.*not found' "$work/validation.log"; then
 exit 1
fi
