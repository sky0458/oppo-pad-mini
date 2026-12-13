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
SCENES = ("mixed", "match", "conflict")
PRIOR_PASSED = "79931b1ff0e532f99504600dca310a0efa10e468"
DENSE_REFERENCE = gate.BASES["0194"]
FAILED_CANDIDATE = "5692f941940486a19aab81ba14af901aa660e9a3"
PRE_OPTIMIZATION = "e783f9fb1f5421c4ebfd065eba95910b1f0d49fb"
PACKED_CANDIDATE = "d4c817735280676b031033b00b59dc1bf1d440fc"
PRE_DCT = "fd74abc50df8e9823f8cf225dae93306d9d0e9f7"
PRE_PARTIAL = "93455846cf18ad17af3ec1115c76211dc5486ea3"
PRE_ISOLATION = "e1792b6b68dde4a12967c57e516e4bdaedc5faa0"
PRE_COLOR_RESTORE = "c676b99711382316e035a70a870995561e17c99f"
PRE_HOT_COMPARE = "68e9521918d51ab09900818354f8c0df002e3fe3"
PRE_BAND_COMPARE = "53eb6ce59185704475ca9f5d117dab7603433a4a"
PASS_A4D6 = "f1de98d7df44341ac881986b238616eaecd6b761"
SPARSE_TEST_ONLY = "066702c3b6a717d10c6f9887bef06140d2129aee"
BATCH_TEST_ONLY = "9e9f21a6b21b21e91a8e42ece3aff1e4045d77c0"
PRE_MATCH_64 = "952c1bc9112e5370d9298cf1d3e5d8cf32c963d6"
PRE_FULL_PREFIX = "84980b4cd0997209d4973cb4c7e1c3c9e90b656b"
FULL_PREFIX_EXPERIMENT = "19b823d5f5182ba98239335439818559db03b933"
FULL_SCALAR_CHROMA_EXPERIMENT = "beaa6a6f98e58e49adbdd9df0ae4202fd1513be6"
PRE_0201_NEON = "f43ea93f86cc8db4cc3988ecb451ce8b20002e93"
PASS_0201_FORMAL = "9ea3d0e049433616f6b99929a8ecbb5c3febef06"
PASS_0201_NEON = "afad8d53d10a135a2aca6907fd1307c606ff6822"
PRE_COUNTER = "5bc2157b643e672b8c5ff1a69715d1d0be81e542"
COUNTER_ONLY = "8c71e1c939b083f3cb1a5e65cda8b235ea8f80f9"
COW_RECT = "78f6e0583d6f27342277b54a949bd4cc66a86d8a"
A8C_PASSED = "164aea54170efbdb52c6a77c2e5ea70295ff954f"
A8D_PREFIX = "15209cd2a3ecc7de16e669d5b7973027da81ec93"
A8E_CHROMA = "252bf4971137fc5effc94f16d5ca8bc0467f0403"
A8F_COPY = "492e026c23c68980169807770fe4f8d1c5dd0d00"
A9A_PASSED = "7203c34c5cd7e29e33129ec8272c3bcd4359ff87"
A9B_TEST_ONLY = "b9642fb56e2aca395bec82715307c8b034c26dd0"
A9D_PASSED = "e407800ef4c89ada18831eb90c296fbdc0c0ca07"
A9E_PROOF = "bffb82d4535298784d1ceb5c9daaa5d2e795b949"
A9G_PASSED = "483b0c920e55561976658b1cf4e6c7bd0c25baaa"
A9L_NATIVE_MISS = "2df5d2585c734f6525e96d78227a81b430f75ca1"
A9N_PASSED = "ea5b1d254c3f90fa4733c434d57aef470d658687"
A10A_FUSION = "cbbcb625fc8d416657b2dff7749203db5ba6a606"
# Fixed 20 AB/BA pairs for each reference and each scene; all observations retained.
def text_digest(binary):
    # Observational code-section digest, not a comparison override.
    # Keep the original executable immutable and use a separate raw output.
    with tempfile.TemporaryDirectory(prefix="evnc-text-digest-") as tmp:
        raw = pathlib.Path(tmp) / "text.bin"
        try:
            subprocess.run(["objcopy", "-O", "binary", "--only-section=.text",
                            str(binary), str(raw)], check=True, capture_output=True)
            return hashlib.sha256(raw.read_bytes()).hexdigest()
        except (OSError, subprocess.CalledProcessError):
            return "unavailable"

def main():
    head = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    driver = pathlib.Path("native/src/bin/native-cache-packet-compare.rs").read_bytes()
    revisions = {"0195": RELEASE, "prior-a0": PRIOR_A0, "prior-passed": PRIOR_PASSED,
                 "0194": DENSE_REFERENCE, "0190": gate.BASES["0190"],
                 "0192": gate.BASES["0192"], "0193": gate.BASES["0193"], "failed-candidate": FAILED_CANDIDATE,
                 "pre-optimization": PRE_OPTIMIZATION, "packed-candidate": PACKED_CANDIDATE,
                 "0191": gate.BASES["0191"], "pre-dct": PRE_DCT, "pre-partial": PRE_PARTIAL, "pre-isolation": PRE_ISOLATION, "pre-color-restore": PRE_COLOR_RESTORE, "pre-hot-compare": PRE_HOT_COMPARE, "pre-band-compare": PRE_BAND_COMPARE, "pass-a4d6": PASS_A4D6, "sparse-test-only": SPARSE_TEST_ONLY, "batch-test-only": BATCH_TEST_ONLY, "pre-match-64": PRE_MATCH_64, "pre-full-prefix": PRE_FULL_PREFIX, "full-prefix-experiment": FULL_PREFIX_EXPERIMENT, "full-scalar-chroma-experiment": FULL_SCALAR_CHROMA_EXPERIMENT, "pre-0201-neon": PRE_0201_NEON, "pass-0201-formal": PASS_0201_FORMAL, "pass-0201-neon": PASS_0201_NEON,
                 "pre-counter": PRE_COUNTER, "counter-only": COUNTER_ONLY,
                 "cow-rect": COW_RECT, "a8c-passed": A8C_PASSED, "a8d-prefix": A8D_PREFIX,
                 "a8e-chroma": A8E_CHROMA, "a8f-copy": A8F_COPY,
                 "a9a-passed": A9A_PASSED, "a9b-test-only": A9B_TEST_ONLY,
                 "a9d-passed": A9D_PASSED, "a9e-proof": A9E_PROOF,
                 "a9g-passed": A9G_PASSED, "a9l-native-miss": A9L_NATIVE_MISS,
                 "a9n-passed": A9N_PASSED, "a10a-fusion": A10A_FUSION, "candidate": head}
    print(subprocess.check_output(["rustc", "-vV"], text=True), flush=True)
    print(subprocess.check_output(["lscpu"], text=True), flush=True)
    with tempfile.TemporaryDirectory(prefix="evnc-a0-diagnostic-") as tmp, open(sys.argv[1], "w", newline="") as out:
        root = pathlib.Path(tmp)
        binaries = {name: gate.build(root / name, revision, driver)
                    for name, revision in revisions.items()}
        for name, path in binaries.items():
            tree = subprocess.check_output(["git", "rev-parse", f"{revisions[name]}:native"], text=True).strip()
            print(f"binary {name} sha={revisions[name]} native_tree={tree} digest={hashlib.sha256(path.read_bytes()).hexdigest()} text_digest={text_digest(path)}", flush=True)
            # Observational code-layout evidence, not a replacement for paired timing.
            if name in ("0195", "pre-dct", "pre-partial", "pre-isolation", "pre-color-restore",
                        "pass-a4d6", "sparse-test-only", "batch-test-only", "pre-full-prefix", "full-prefix-experiment", "full-scalar-chroma-experiment",
                        "a9n-passed", "a10a-fusion", "candidate"):
                symbols = subprocess.run(["nm", "-S", "--demangle", str(path)], capture_output=True, text=True, check=False)
                for line in symbols.stdout.splitlines():
                    if any(key in line for key in ("mvs::packet::full", "mvs::packet::partial", "FullDctState", "mvs::state::Cache",
                                                   "pixel_store::Lease::damage_bounds", "pixel_store::Lease::apply_region")):
                        print(f"symbol {name} {line}", flush=True)
        writer = csv.DictWriter(out, fieldnames=["baseline", "scene", "trial", "version", "revision", *gate.FIELDS])
        writer.writeheader()
        with gate.pinned_cpu():
            # #338 passed, #339 missed three hot P99 limits. Retain a direct
            # control on this CPU alongside both comparisons to the candidate.
            stage = "a9d-passed-to-a9e-proof"
            pairs = gate.collect_pairs(
                {stage: binaries["a9d-passed"], "candidate": binaries["a9e-proof"]},
                {stage: A9D_PASSED, "candidate": A9E_PROOF}, stage, "hot", writer, out)
            print(f"exact_stage before=a9d-passed after=a9e-proof scene=hot pairs={len(pairs)}", flush=True)
            gate.compare(pairs)
            # #341 passed all formal metrics; #343 missed mixed P95 and dense
            # CPU on AMD, while #344 passed on Intel with exactly #343's Native
            # tree. Compare exact revisions on this CPU and keep all raw pairs.
            # #346 missed conflict and mixed after #345 passed. Observe the
            # exact ARM-only change on the host, including both Full DCT cases.
            fusion_scenes = ("conflict", "mixed", "dense", "dct-short", "dct-long")
            for before, after, scenes in (
                    ("a9g-passed", "a9l-native-miss", ("mixed", "dense")),
                    ("a9l-native-miss", "candidate", ("mixed", "dense")),
                    ("a9n-passed", "a10a-fusion", fusion_scenes),
                    ("a10a-fusion", "candidate", fusion_scenes)):
                stage = f"{before}-to-{after}"
                pair_binaries = {stage: binaries[before], "candidate": binaries[after]}
                pair_revisions = {stage: revisions[before], "candidate": revisions[after]}
                for scene in scenes:
                    print(f"exact_stage before={before} after={after} scene={scene} "
                          f"before_sha={revisions[before]} after_sha={revisions[after]}", flush=True)
                    pairs = gate.collect_pairs(pair_binaries, pair_revisions, stage, scene, writer, out)
                    gate.compare(pairs)
                    for name in (before, after):
                        phases = subprocess.check_output([str(binaries[name]), "--release-breakdown", scene],
                                                         text=True).strip()
                        print(f"exact_stage_phase version={name} scene={scene} {phases}", flush=True)
            # Isolate exact successive Native changes on the same runner.
            # Do not infer the counter cost from a different historical binary.
            # Every raw pair retains both immutable revisions in the CSV.
            for before, after in (("pre-counter", "counter-only"),
                                  ("counter-only", "cow-rect"),
                                  ("pre-counter", "candidate")):
                stage = f"{before}-to-{after}"
                pair_binaries = {stage: binaries[before], "candidate": binaries[after]}
                pair_revisions = {stage: revisions[before], "candidate": revisions[after]}
                for scene in ("mixed", "dense", "conflict", "hot"):
                    print(f"exact_stage before={before} after={after} scene={scene} "
                          f"before_sha={revisions[before]} after_sha={revisions[after]}", flush=True)
                    pairs = gate.collect_pairs(pair_binaries, pair_revisions, stage, scene, writer, out)
                    gate.compare(pairs)
                    for name in (before, after):
                        phases = subprocess.check_output([str(binaries[name]), "--release-breakdown", scene],
                                                         text=True).strip()
                        print(f"exact_stage_phase version={name} scene={scene} {phases}", flush=True)
            # Isolate the exact A8d and A8e revisions from the fully passed A8c.
            # These observations never waive an original failed formal gate.
            for before, after in (("a8c-passed", "a8d-prefix"),
                                  ("a8d-prefix", "a8e-chroma"),
                                  ("a8c-passed", "candidate")):
                stage = f"{before}-to-{after}"
                pair_binaries = {stage: binaries[before], "candidate": binaries[after]}
                pair_revisions = {stage: revisions[before], "candidate": revisions[after]}
                for scene in ("conflict", "mixed", "match", "dct-short", "dct-long"):
                    print(f"exact_stage before={before} after={after} scene={scene} "
                          f"before_sha={revisions[before]} after_sha={revisions[after]}", flush=True)
                    pairs = gate.collect_pairs(pair_binaries, pair_revisions, stage, scene, writer, out)
                    gate.compare(pairs)
                    for name in (before, after):
                        phases = subprocess.check_output([str(binaries[name]), "--release-breakdown", scene],
                                                         text=True).strip()
                        print(f"exact_stage_phase version={name} scene={scene} {phases}", flush=True)
            # #333 Native tree exactly equals #330; isolate the GPU-only A8f
            # change and this test-only candidate against their exact parent.
            for before, after in (("a8c-passed", "a8f-copy"), ("a8f-copy", "candidate")):
                stage = f"{before}-to-{after}"
                pair_binaries = {stage: binaries[before], "candidate": binaries[after]}
                pair_revisions = {stage: revisions[before], "candidate": revisions[after]}
                for scene in ("match", "hot", "conflict"):
                    print(f"exact_stage before={before} after={after} scene={scene} "
                          f"before_sha={revisions[before]} after_sha={revisions[after]}", flush=True)
                    pairs = gate.collect_pairs(pair_binaries, pair_revisions, stage, scene, writer, out)
                    gate.compare(pairs)
                    for name in (before, after):
                        phases = subprocess.check_output([str(binaries[name]), "--release-breakdown", scene],
                                                         text=True).strip()
                        print(f"exact_stage_phase version={name} scene={scene} {phases}", flush=True)
            # The A9b module was cfg(test) only, but its formal gate still
            # failed. Compare it to the exact passed A9a on the same CPU.
            for before, after in (("a9a-passed", "a9b-test-only"), ("a9a-passed", "candidate")):
                stage = f"{before}-to-{after}"
                pair_binaries = {stage: binaries[before], "candidate": binaries[after]}
                pair_revisions = {stage: revisions[before], "candidate": revisions[after]}
                for scene in ("hot", "mixed", "conflict"):
                    print(f"exact_stage before={before} after={after} scene={scene} "
                          f"before_sha={revisions[before]} after_sha={revisions[after]}", flush=True)
                    pairs = gate.collect_pairs(pair_binaries, pair_revisions, stage, scene, writer, out)
                    gate.compare(pairs)
            for scene in ("hot", *SCENES, "dense", "dct-short", "dct-long"):
                references = {
                    "hot": ("0195", "pre-color-restore", "pre-hot-compare", "pre-band-compare", "pass-a4d6", "pre-match-64", "pre-full-prefix"),
                    "mixed": ("0195", "0194", "0191", "prior-a0", "prior-passed", "0190", "pre-dct", "pre-partial", "pre-isolation", "pre-color-restore", "pre-hot-compare", "pre-band-compare", "pre-full-prefix"),
                    "match": ("0195", "prior-a0", "0193", "0194", "pass-a4d6", "pre-match-64", "pre-full-prefix"),
                    "dense": ("0195", "prior-passed", "0194", "pre-optimization", "pre-dct", "pre-partial", "pre-hot-compare", "pre-band-compare", "pre-full-prefix"),
                    "dct-short": ("pre-dct", "pre-partial", "pre-isolation", "pre-color-restore", "pre-full-prefix", "full-prefix-experiment", "full-scalar-chroma-experiment"),
                    "dct-long": ("pre-dct", "pre-partial", "pre-isolation", "pre-color-restore", "pre-full-prefix", "full-prefix-experiment", "full-scalar-chroma-experiment"),
                    "conflict": ("0190", "0191", "0192", "0193", "0194", "0195", "failed-candidate", "pre-optimization", "packed-candidate", "pre-dct", "pre-partial", "pre-isolation", "pre-color-restore", "pre-hot-compare", "pre-band-compare", "pass-a4d6", "sparse-test-only", "batch-test-only", "pre-match-64", "pre-full-prefix", "full-prefix-experiment", "full-scalar-chroma-experiment"),
                }[scene]
                # Exact parent attribution for the #314 hot/mixed/match failures;
                # NEON is ARM-only, and the later damage visitor is GPU-only.
                # Do not conflate any host binary layout changes with ARM speed.
                if scene in ("hot", "mixed", "match", "dct-short", "dct-long"):
                    references += ("pre-0201-neon",)
                if scene == "hot":
                    # #318 missed two historical P99 limits. Attribute against
                    # the exact #317 passing source on the same runner.
                    references += ("0192", "0193", "pass-0201-neon", "a9d-passed", "a9e-proof")
                if scene == "conflict":
                    # Compare the exact formally passing #315, not a waiver.
                    references += ("pre-0201-neon", "pass-0201-formal")
                for baseline in references:
                    pairs = gate.collect_pairs(binaries, revisions, baseline, scene, writer, out)
                    print(f"diagnostic baseline={baseline} scene={scene} pairs={len(pairs)}", flush=True)
                    # Results are diagnostic, not substitutes for the unchanged 126 metrics.
                    gate.compare(pairs)
                    for name in (baseline, "candidate"):
                        phases = subprocess.check_output([str(binaries[name]), "--release-breakdown", scene], text=True).strip()
                        print(f"phase_diagnostic version={name} scene={scene} {phases}", flush=True)
                gate.diagnose_aa(binaries["candidate"], scene)

if __name__ == "__main__":
    main()
