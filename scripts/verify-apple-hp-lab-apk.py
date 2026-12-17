#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Check exact lab identity, ABI, export surface and real ELF alignment."""
import argparse
import hashlib
import json
import re
import subprocess
import tempfile
import zipfile
from pathlib import Path

ABIS = {"arm64-v8a": "AArch64", "armeabi-v7a": "ARM", "x86": "Intel 80386", "x86_64": "Advanced Micro Devices X86-64"}
PACKAGE = "io.github.externalvnc.applehp.lab.v4"
VERSION_CODE = 44
VERSION_NAME = "0.21.0-apple-hp-lab-v4"
FIXTURE = "579453d68a801c586ecb6e8b789cb4db98a938dc8b8be4ed112a0af0450dba42"
PREFIX = "Java_io_github_externalvnc_hpbridge_HpNative_"
JNI = {"JNI_OnLoad"} | {PREFIX + m for m in (
    "open", "status", "choose", "cancel", "retire", "poll", "csd", "bind", "submit",
    "releaseOutput", "rendered", "reveal", "current", "retireCodec", "badFormat",
    "openFixture", "feedFixture",
)}


def output(*cmd):
    return subprocess.run(cmd, text=True, capture_output=True, check=True).stdout


def checked_elf(library, machine, readelf, nm):
    head = output(readelf, "-h", str(library))
    got = re.search(r"^\s*Machine:\s*(.+)$", head, flags=re.MULTILINE)
    if not got or got.group(1).strip() != machine:
        raise ValueError(f"Wrong ELF machine, expected {machine}")
    program = output(readelf, "-W", "-l", str(library))
    loads = [line.split() for line in program.splitlines() if line.strip().startswith("LOAD ")]
    if not loads or any(
        int(row[-1], 16) < 16384 or
        (int(row[1], 16) - int(row[2], 16)) % 16384
        for row in loads
    ):
        raise ValueError(f"{machine} LOAD alignment not suitable for 16 KiB")
    dynamic = output(readelf, "-W", "-d", str(library))
    if re.search(r"\b(TEXTREL|RPATH|RUNPATH)\b", dynamic):
        raise ValueError(f"{machine} contains an unsafe dynamic loader flag")
    dependencies = set(re.findall(r"\(NEEDED\).*\[(.*?)\]", dynamic))
    if dependencies - {"libc.so", "libdl.so", "libm.so", "liblog.so", "libandroid.so"}:
        raise ValueError(f"{machine} unexpected native dependencies: {dependencies}")
    exports = {line.split()[-1].split("@")[0] for line in output(nm, "-D", "--defined-only", str(library)).splitlines() if line.split()}
    if exports - {"PAD_APPLE_HP_1"} != JNI:
        raise ValueError(f"{machine} JNI exports differ: {sorted((exports - {'PAD_APPLE_HP_1'}) ^ JNI)}")
    print(f"{machine}: {len(loads)} LOAD sections, {len(JNI)} expected Android exports")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("apk", type=Path)
    parser.add_argument("--sha", required=True)
    parser.add_argument("--readelf", required=True)
    parser.add_argument("--nm", required=True)
    parser.add_argument("--aapt", required=True)
    parser.add_argument("--require-unsigned", action="store_true")
    args = parser.parse_args()
    badging = output(args.aapt, "dump", "badging", str(args.apk))
    manifests = output(args.aapt, "dump", "xmltree", str(args.apk), "AndroidManifest.xml")
    if f"package: name='{PACKAGE}' versionCode='{VERSION_CODE}' versionName='{VERSION_NAME}'" not in badging:
        raise ValueError("APK must carry the isolated V4 maintenance identity")
    launches = re.findall(r"^launchable-activity: name='([^']+)'", badging, re.MULTILINE)
    if launches != ["io.github.externalvnc.hpbridge.AppleHpActivity"]:
        raise ValueError(f"Unexpected inherited launcher: {launches}")
    for forbidden in (
        "android.permission.INTERNET", "android.permission.ACCESS_NETWORK_STATE",
        "android.permission.WRITE_EXTERNAL_STORAGE", "android.permission.BIND_ACCESSIBILITY_SERVICE",
        "VncKeyboardAccessibilityService", "VncApplication", "MainActivity", "ViewerActivity", "com.tailscale.ipn",
    ):
        if forbidden in manifests:
            raise ValueError(f"Offline package includes inherited path: {forbidden}")
    with zipfile.ZipFile(args.apk) as apk, tempfile.TemporaryDirectory() as p:
        names = apk.namelist()
        if args.require_unsigned:
            # An APK Signing Block immediately precedes the ZIP central directory.
            # Also reject JAR signer files, including v1-only APKs.
            if any(re.fullmatch(r"META-INF/[^/]+\.(?:SF|RSA|DSA|EC)", n, re.IGNORECASE) for n in names):
                raise ValueError("Staging APK has a JAR signer")
            with args.apk.open("rb") as raw:
                raw.seek(apk.start_dir - 16)
                if raw.read(16) == b"APK Sig Block 42":
                    raise ValueError("Staging APK has an APK Signing Block")
        if len(names) != len(set(names)):
            raise ValueError("APK has ambiguous duplicate file names")
        fixtures = [i for i in names if i.endswith("/hp_offline_720p_v2.mp4")]
        if any(i.endswith("/hp_codec_proof.mp4") for i in names) or len(fixtures) != 1 or hashlib.sha256(apk.read(fixtures[0])).hexdigest() != FIXTURE:
            raise ValueError("Offline v2 self-generated fixture mismatch")
        ident = json.loads(apk.read("assets/external-vnc-build.json"))
        for key, value in {"commitSha": args.sha, "applicationId": PACKAGE, "worktree": "CLEAN",
                           "buildType": "appleHpLab", "versionCode": VERSION_CODE, "versionName": VERSION_NAME}.items():
            if ident.get(key) != value:
                raise ValueError(f"Incorrect lab build {key}: {ident.get(key)!r}")
        expected = {f"lib/{abi}/libpad_apple_hp.so" for abi in ABIS}
        actual = {i for i in names if i.startswith("lib/") and i.endswith(".so")}
        if actual != expected:
            raise ValueError(f"Expected precisely the four approved APK native libs: {actual}")
        for abi, machine in ABIS.items():
            path = f"lib/{abi}/libpad_apple_hp.so"
            lib = Path(p) / f"{abi}.so"
            lib.write_bytes(apk.read(path))
            checked_elf(lib, machine, args.readelf, args.nm)
    print(f"Android lab identity matches {args.sha}; only intended test and Rust/JNI contents")


if __name__ == "__main__":
    main()
