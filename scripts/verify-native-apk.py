"""Check actual packaged native libraries (ABI and 16 KiB PT_LOAD alignment)."""
import struct
import sys
import zipfile

ABIS = {"arm64-v8a": (2, 183), "armeabi-v7a": (1, 40), "x86": (1, 3), "x86_64": (2, 62)}

def verify(data, expected_class, expected_machine):
    assert data[:4] == b"\x7fELF" and data[4] == expected_class and data[5] == 1
    assert struct.unpack_from("<H", data, 18)[0] == expected_machine
    if expected_class == 2:
        offset = struct.unpack_from("<Q", data, 32)[0]
        size, count = struct.unpack_from("<HH", data, 54)
        alignment_at, fmt = 48, "<Q"
    else:
        offset = struct.unpack_from("<I", data, 28)[0]
        size, count = struct.unpack_from("<HH", data, 42)
        alignment_at, fmt = 28, "<I"
    loads = 0
    for i in range(count):
        start = offset + i * size
        if struct.unpack_from("<I", data, start)[0] == 1:
            loads += 1
            assert struct.unpack_from(fmt, data, start + alignment_at)[0] >= 16384
    assert loads

with zipfile.ZipFile(sys.argv[1]) as apk:
    from pathlib import Path
    expect_vulkan = Path("native/jni/vulkan_session.c").is_file()
    if expect_vulkan:
        for abi, (elf_class, machine) in ABIS.items():
            verify(apk.read(f"lib/{abi}/libexternal_vnc_vulkan.so"), elf_class, machine)
            print(f"PASS {abi}: packaged Vulkan ELF ABI and 16 KiB PT_LOAD alignment")
    for abi, (elf_class, machine) in ABIS.items():
        verify(apk.read(f"lib/{abi}/libexternal_vnc_core.so"), elf_class, machine)
        print(f"PASS {abi}: packaged ELF ABI and 16 KiB PT_LOAD alignment")
