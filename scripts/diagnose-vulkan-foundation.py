#!/usr/bin/env python3
"""Fixed-count diagnostic; never overrides the original release gate."""
import csv
import hashlib
import importlib.util
import pathlib
import subprocess
import sys
import tempfile

spec = importlib.util.spec_from_file_location(
    "native_release", pathlib.Path(__file__).with_name("compare-native-releases.py"))
gate = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gate)

RELEASE = "1a7855ed8e328200a903e18ba8eabd8ad488dc50"
PRIOR_A0 = "64429d3d6aaca4bca2c1887368610d42aef89e5f"
SCENES = ("mixed", "match")
# Fixed 20 AB/BA pairs for each reference and each scene; all observations retained.
def main():
    head = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    driver = pathlib.Path("native/src/bin/native-cache-packet-compare.rs").read_bytes()
    revisions = {"0195": RELEASE, "prior-a0": PRIOR_A0, "candidate": head}
    with tempfile.TemporaryDirectory(prefix="evnc-a0-diagnostic-") as tmp, open(sys.argv[1], "w", newline="") as out:
        root = pathlib.Path(tmp)
        binaries = {name: gate.build(root / name, revision, driver)
                    for name, revision in revisions.items()}
        for name, path in binaries.items():
            print(f"binary {name} sha={revisions[name]} digest={hashlib.sha256(path.read_bytes()).hexdigest()}", flush=True)
        writer = csv.DictWriter(out, fieldnames=["baseline", "scene", "trial", "version", "revision", *gate.FIELDS])
        writer.writeheader()
        with gate.pinned_cpu():
            for scene in SCENES:
                for baseline in ("0195", "prior-a0"):
                    pairs = gate.collect_pairs(binaries, revisions, baseline, scene, writer, out)
                    print(f"diagnostic baseline={baseline} scene={scene} pairs={len(pairs)}", flush=True)
                    # Results are diagnostic, not substitutes for the unchanged 105 metrics.
                    gate.compare(pairs)
                    for name in (baseline, "candidate"):
                        phases = subprocess.check_output([str(binaries[name]), "--release-breakdown", scene], text=True).strip()
                        print(f"phase_diagnostic version={name} scene={scene} {phases}", flush=True)
                gate.diagnose_aa(binaries["candidate"], scene)

if __name__ == "__main__":
    main()
