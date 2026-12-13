#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
out=${1:?shader output directory}
mkdir -p "$out"
src=native/vulkan/shaders/upload.comp
defines=()
case "${2:-production}" in
    production) ;;
    tiled-test) defines+=(-DEVNC_TEST_TILED_STAGING=1) ;;
    *) echo "unknown compute shader test variant" >&2; exit 2 ;;
esac
glslangValidator -V --target-env vulkan1.1 -S comp "${defines[@]}" -o "$out/upload.comp.spv" "$src"
spirv-val --target-env vulkan1.1 "$out/upload.comp.spv"
glslangValidator -V --target-env vulkan1.1 -S comp "${defines[@]}" -o "$out/upload.comp.repeat" "$src"
cmp "$out/upload.comp.spv" "$out/upload.comp.repeat"
python3 - "$out" <<'PY'
import pathlib, struct, sys
out = pathlib.Path(sys.argv[1])
data = (out / "upload.comp.spv").read_bytes()
assert len(data) % 4 == 0 and data[:4] == b"\x03\x02\x23\x07"
words = struct.unpack(f"<{len(data)//4}I", data)
with (out / "compute_spirv.h").open("w") as header:
    header.write("#include <stdint.h>\nstatic const uint32_t upload_comp[] = {\n")
    for i in range(0, len(words), 8):
        header.write(",".join(f"0x{x:08x}u" for x in words[i:i+8]) + ",\n")
    header.write("};\n")
PY
sha256sum "$out/upload.comp.spv"
