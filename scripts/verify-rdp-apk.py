"""Verify the opt-in APK contains only the intended native RDP library and notices."""

import argparse
import collections
import hashlib
import re
import subprocess
import tempfile
import zipfile
from pathlib import Path

ABIS = {
    "armeabi-v7a": "ARM",
    "arm64-v8a": "AArch64",
    "x86": "Intel 80386",
    "x86_64": "Advanced Micro Devices X86-64",
}
NAME = "libevnc_rdp.so"
JNI_PREFIX = "Java_io_github_externalvnc_repo_manager_rdp_RdpNativeBridge_native"
JNI = {JNI_PREFIX + suffix for suffix in (
    "Version", "Open", "Connect", "Await", "Describe", "Snapshot", "Input",
    "Wake", "Abort", "Close", "OpenWindow", "PostWindow", "CloseWindow",
)}
JNI_LIFECYCLE = {"JNI_OnLoad", "JNI_OnUnload"}
SYSTEM = {"libandroid.so", "liblog.so", "libm.so", "libdl.so", "libc.so"}
UPSTREAM_NOTICES = {
    "FreeRDP-LICENSE.txt": "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30",
    "OpenSSL-LICENSE.txt": "7d5450cb2d142651b8afa315b5f238efc805dad827d91ba367d8516bc9d49e7a",
    "Android-cpufeatures-LICENSE.txt": "4102cd5ae35cbdeb0638c350966185e028ea9da863859f70e231c3cb273118d1",
    "Android-cpufeatures-NOTICE.txt": "c870d52f42a8f93023b99a85fe68d02637d6b04e5f35bbcd7f98759adb4e4d49",
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def inspect(readelf, path):
    return subprocess.check_output(
        [readelf, "-W", "-h", "-l", "-d", "--dyn-syms", path], text=True
    )


def verify_elf(readelf, path, abi):
    report = inspect(readelf, path)
    machine = re.search(r"^\s*Machine:\s*(.+)$", report, re.MULTILINE)
    require(machine and machine[1] == ABIS[abi], f"{abi}: wrong ELF machine")
    require(re.search(r"^\s*Type:\s*DYN\b", report, re.MULTILINE), f"{abi}: not a shared ELF")
    loads = re.findall(r"^\s*LOAD\s+(0x[\da-f]+)\s+(0x[\da-f]+)\s+.*\s(0x[\da-f]+)\s*$", report, re.MULTILINE)
    require(loads, f"{abi}: no ELF load segments")
    for offset, vaddr, align in loads:
        alignment = int(align, 16)
        require(alignment >= 16384 and (int(vaddr, 16) - int(offset, 16)) % alignment == 0,
                f"{abi}: misaligned PT_LOAD")
    require(re.findall(r"\(SONAME\).*\[([^]]+)\]", report) == [NAME], f"{abi}: wrong SONAME")
    dependencies = set(re.findall(r"\(NEEDED\).*\[([^]]+)\]", report))
    require(dependencies and dependencies <= SYSTEM, f"{abi}: unexpected dependencies {dependencies - SYSTEM}")
    require(not re.search(r"\((TEXTREL|RPATH|RUNPATH)\)", report), f"{abi}: unexpected dynamic loader flags")
    exports = set()
    for line in report.splitlines():
        fields = line.split()
        if (len(fields) >= 8 and fields[0].endswith(":") and fields[0][:-1].isdigit()
                and fields[4] in {"GLOBAL", "WEAK", "UNIQUE"} and fields[6] != "UND"):
            name = fields[7]
            require(fields[3] == "FUNC" and fields[5] == "DEFAULT", f"{abi}: {name} is not a visible JNI function")
            exports.add(name)
    expected = JNI | JNI_LIFECYCLE
    require(exports == expected, f"{abi}: JNI export inventory differs: {exports ^ expected}")


def verify_apk(apk_path, readelf):
    with zipfile.ZipFile(apk_path) as apk, tempfile.TemporaryDirectory() as workspace:
        names = collections.Counter(apk.namelist())
        for notice in [*UPSTREAM_NOTICES, "THIRD_PARTY.md"]:
            name = "assets/rdp-licenses/" + notice
            require(names[name] == 1 and 0 < apk.getinfo(name).file_size < 64 * 1024, f"missing/invalid {name}")
            if notice in UPSTREAM_NOTICES:
                require(hashlib.sha256(apk.read(name)).hexdigest() == UPSTREAM_NOTICES[notice],
                        f"wrong upstream notice contents: {name}")
        duplicates = {name for name in names if name.startswith("lib/")
                      and re.fullmatch(r"lib(?:freerdp|winpr|ssl|crypto)[\w.-]*\.so(?:\.\d+)*", Path(name).name)}
        require(not duplicates, f"RDP dependencies must be statically isolated: {duplicates}")
        expected = {f"lib/{abi}/{NAME}" for abi in ABIS}
        observed = {name for name in names if name.startswith("lib/") and name.endswith("/" + NAME)}
        require(expected == observed, f"wrong RDP ABI set: {observed ^ expected}")
        for abi in ABIS:
            member = f"lib/{abi}/{NAME}"
            require(names[member] == 1, f"duplicate {member}")
            require(0 < apk.getinfo(member).file_size <= 64 * 1024**2, f"{abi}: implausible ELF size")
            path = Path(workspace, NAME)
            path.write_bytes(apk.read(member))
            verify_elf(readelf, path, abi)
            print(f"PASS {abi}: RDP packaged ELF, 16 KiB PT_LOAD and {len(JNI)} JNI methods plus OnLoad/OnUnload")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--readelf", required=True, type=Path, help="NDK llvm-readelf")
    args = parser.parse_args()
    try:
        verify_apk(args.apk, args.readelf)
    except (OSError, ValueError, subprocess.CalledProcessError, zipfile.BadZipFile) as error:
        parser.exit(1, f"RDP APK verification failed: {error}\n")


if __name__ == "__main__":
    main()
