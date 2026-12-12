#!/usr/bin/env python3
"""Fixed-count diagnostic; never overrides the original release gate."""
import csv
import hashlib
import importlib.util
import pathlib
import re
import subprocess
import sys
import tempfile

spec = importlib.util.spec_from_file_location(
    "native_release", pathlib.Path(__file__).with_name("compare-native-releases.py"))
gate = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gate)

RELEASE = "1a7855ed8e328200a903e18ba8eabd8ad488dc50"
PRIOR_A0 = "64429d3d6aaca4bca2c1887368610d42aef89e5f"
SCENES = ("conflict", "dense")
PRIOR_PASSED = "79931b1ff0e532f99504600dca310a0efa10e468"
DENSE_REFERENCE = gate.BASES["0194"]
FAILED_CANDIDATE = "5692f941940486a19aab81ba14af901aa660e9a3"
# Fixed 20 AB/BA pairs for each reference and each scene; all observations retained.
def symbol_inventory(binary, label):
    # Multiple monomorphizations may have the same demangled name; preserve
    # addresses, symbol sizes and every instance. Layout evidence only.
    symbols = subprocess.check_output(["nm", "-S", "--defined-only", "-C", str(binary)], text=True)
    for line in symbols.splitlines():
        if re.search(r"(mvs_idct_prototype::(mvs|pixel_store|idct)|native_cache_packet_compare::(run|update))", line):
            print(f"layout_symbol version={label} {line}", flush=True)


def main():
    head = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    driver = pathlib.Path("native/src/bin/native-cache-packet-compare.rs").read_bytes()
    revisions = {"0193": gate.BASES["0193"], "0194": gate.BASES["0194"],
                 "0195": RELEASE, "failed-candidate": FAILED_CANDIDATE, "candidate": head}
    print(subprocess.check_output(["rustc", "-vV"], text=True), flush=True)
    print(subprocess.check_output(["lscpu"], text=True), flush=True)
    with tempfile.TemporaryDirectory(prefix="evnc-a0-diagnostic-") as tmp, open(sys.argv[1], "w", newline="") as out:
        root = pathlib.Path(tmp)
        binaries = {name: gate.build(root / name, revision, driver)
                    for name, revision in revisions.items()}
        for name, path in binaries.items():
            tree = subprocess.check_output(["git", "rev-parse", f"{revisions[name]}:native"], text=True).strip()
            print(f"binary {name} sha={revisions[name]} native_tree={tree} digest={hashlib.sha256(path.read_bytes()).hexdigest()}", flush=True)
            symbol_inventory(path, name)
        writer = csv.DictWriter(out, fieldnames=["baseline", "scene", "trial", "version", "revision", *gate.FIELDS])
        writer.writeheader()
        with gate.pinned_cpu():
            for scene in SCENES:
                gate.runner_evidence(f"{scene}:before")
                for baseline in ("0193", "0194", "0195", "failed-candidate"):
                    pairs = gate.collect_pairs(binaries, revisions, baseline, scene, writer, out)
                    print(f"diagnostic baseline={baseline} scene={scene} pairs={len(pairs)}", flush=True)
                    gate.compare(pairs)
                    # Fixed ten paired breakdown runs in balanced orientation,
                    # retained separately, not used for the release decision.
                    for trial in range(1, 11):
                        order = (baseline, "candidate") if trial % 2 else ("candidate", baseline)
                        for name in order:
                            phases = subprocess.check_output([str(binaries[name]), "--release-breakdown", scene], text=True).strip()
                            print(f"paired_phase baseline={baseline} scene={scene} trial={trial} version={name} {phases}", flush=True)
                gate.runner_evidence(f"{scene}:after")
                gate.diagnose_aa(binaries["candidate"], scene)


if __name__ == "__main__":
    main()
