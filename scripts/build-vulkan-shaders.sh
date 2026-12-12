#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
out=${1:?shader output directory}
mkdir -p "$out"
for stage in vert frag; do
    src="native/vulkan/shaders/desktop.$stage"
    glslangValidator -V --target-env vulkan1.1 -S "$stage" -o "$out/desktop.$stage.spv" "$src"
    spirv-val --target-env vulkan1.1 "$out/desktop.$stage.spv"
    glslangValidator -V --target-env vulkan1.1 -S "$stage" -o "$out/desktop.$stage.repeat" "$src"
    cmp "$out/desktop.$stage.spv" "$out/desktop.$stage.repeat"
done
python3 - "$out" <<'PY'
import pathlib, struct, sys
out = pathlib.Path(sys.argv[1])
with (out / "desktop_spirv.h").open("w") as header:
    header.write("#include <stdint.h>\n")
    for stage in ("vert", "frag"):
        data = (out / f"desktop.{stage}.spv").read_bytes()
        assert len(data) % 4 == 0 and data[:4] == b"\x03\x02\x23\x07"
        words = struct.unpack(f"<{len(data)//4}I", data)
        header.write(f"static const uint32_t desktop_{stage}[] = {{\n")
        for at in range(0, len(words), 8):
            header.write(",".join(f"0x{x:08x}u" for x in words[at:at+8]) + ",\n")
        header.write("};\n")
PY
sha256sum "$out"/desktop.*.spv
