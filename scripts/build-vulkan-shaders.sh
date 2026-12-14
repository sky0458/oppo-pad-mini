#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
out=${1:?shader output directory}
mkdir -p "$out"
for name in desktop.vert desktop.frag direct.frag mvs.comp; do
    stage="${name##*.}"
    src="native/vulkan/shaders/$name"
    glslangValidator -V --target-env vulkan1.1 -S "$stage" -o "$out/$name.spv" "$src"
    spirv-val --target-env vulkan1.1 "$out/$name.spv"
    glslangValidator -V --target-env vulkan1.1 -S "$stage" -o "$out/$name.repeat" "$src"
    cmp "$out/$name.spv" "$out/$name.repeat"
done
python3 - "$out" <<'PY'
import pathlib, struct, sys
out = pathlib.Path(sys.argv[1])
with (out / "desktop_spirv.h").open("w") as header:
    header.write("#include <stdint.h>\n")
    for name in ("desktop.vert", "desktop.frag", "direct.frag"):
        data = (out / f"{name}.spv").read_bytes()
        assert len(data) % 4 == 0 and data[:4] == b"\x03\x02\x23\x07"
        words = struct.unpack(f"<{len(data)//4}I", data)
        header.write(f"static const uint32_t {name.replace('.', '_')}[] = {{\n")
        for at in range(0, len(words), 8):
            header.write(",".join(f"0x{x:08x}u" for x in words[at:at+8]) + ",\n")
        header.write("};\n")
with (out / "mvs_spirv.h").open("w") as header:
    data = (out / "mvs.comp.spv").read_bytes()
    words = struct.unpack(f"<{len(data)//4}I", data)
    header.write("#include <stdint.h>\nstatic const uint32_t mvs_comp[] = {\n")
    for at in range(0, len(words), 8):
        header.write(",".join(f"0x{x:08x}u" for x in words[at:at+8]) + ",\n")
    header.write("};\n")
PY
sha256sum "$out"/desktop.*.spv "$out"/direct.frag.spv "$out"/mvs.comp.spv
