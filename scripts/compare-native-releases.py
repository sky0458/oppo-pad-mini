#!/usr/bin/env python3
"""Same-runner, same-driver direct Native production-policy comparisons.

Synthetic 4K decoder + begin/commit workloads, not physical FPS or ARM64.
No source modifications to the frozen releases except the benchmark driver.
"""
import contextlib
import csv
import hashlib
import os
import pathlib
import shutil
import statistics
import subprocess
import sys
import tempfile
import time

BASES = {"0190": "722961a968720f4885f125cd29777a560e0b0d9d",
         "0191": "017988ce6e76854786e085962c2ed5d9ecd2bacb",
         "0192": "5ada6773e508d7055f05465fc2d9645267bd7f91",
         "0193": "1e505fd1d354537443871ebb01238e25db4c04f3",
         "0194": "4a123f120360db02a096afc533f502d33512a641",
         "0195": "1a7855ed8e328200a903e18ba8eabd8ad488dc50"}
SCENES = ("hot", "conflict", "mixed", "dense", "match", "dct-short", "dct-long")
FIELDS = ("cpu_ns", "wall_ns", "p95_ns", "p99_ns", "crc",
          "hits", "misses", "packets", "decoded", "written_bytes", "cow_bytes", "changed_blocks")
LIMITS = {"cpu_ns": 1.02, "p95_ns": 1.03, "p99_ns": 1.05}
PAIRS = 20
AA_PAIRS = 10
EXACT_FIELDS = ("crc", "hits", "misses", "packets", "decoded", "written_bytes", "changed_blocks")

RELEASE_0201 = "80c3aa99dc6efce3959265d1bea9c69971e55c0b"


@contextlib.contextmanager
def timing(phase, detail="all"):
    start = time.monotonic_ns()
    try:
        yield
    finally:
        print(f"native_timing phase={phase} detail={detail} elapsed_ns={time.monotonic_ns()-start}", flush=True)


def validate_rows(path, schedule):
    """Replay the fixed schedule against the actual artifact, including order and identity."""
    with path.open(newline="") as source:
        rows = csv.DictReader(source)
        if rows.fieldnames != ["baseline", "scene", "trial", "version", "revision", *FIELDS]:
            raise ValueError("Invalid sample schema")
        for name, scene, trial, before, after in schedule:
            first = None
            order = [(name, before), ("candidate", after)]
            for version, revision in order[::1 if trial % 2 else -1]:
                row = next(rows, None)
                expected = dict(baseline=name, scene=scene, trial=str(trial), version=version, revision=revision)
                if not row or None in row or any(row[k] != v for k, v in expected.items()):
                    raise ValueError(f"Missing or mismatched observation {expected}")
                if (not row["crc"] or row["packets"] != "1024"
                        or any(int(row[k]) < 0 for k in FIELDS if k != "crc")
                        or any(int(row[k]) == 0 for k in LIMITS)):
                    raise ValueError(f"Invalid observation {expected}")
                if first and any(first[k] != row[k] for k in EXACT_FIELDS):
                    raise ValueError(f"Exact fields differ {expected}")
                first = row
        if next(rows, None) is not None:
            raise ValueError("Unexpected extra observation")


def build(root, revision, driver):
    root.mkdir()
    # Build every revision from the same absolute source and target paths,
    # with a fresh target directory. Preserve each executable separately.
    work = root.parent / "build"
    work.mkdir()
    try:
        archive = subprocess.check_output(["git", "archive", revision, "native"])
        subprocess.run(["tar", "-xf", "-", "-C", str(work)], input=archive, check=True)
        (work / "native/src/bin/native-cache-packet-compare.rs").write_bytes(driver)
        target = work / "target"
        subprocess.run(["cargo", "build", "--locked", "--release", "--manifest-path",
                        str(work / "native/Cargo.toml"), "--target-dir", str(target),
                        "--bin", "native-cache-packet-compare"], check=True)
        binary = root / "native-cache-packet-compare"
        shutil.copy2(target / "release/native-cache-packet-compare", binary)
        return binary
    finally:
        shutil.rmtree(work)


@contextlib.contextmanager
def pinned_cpu():
    # Linux host benchmark only. Fix the logical CPU before sampling, not
    # based on results. This does not reserve a physical core or remove
    # hypervisor interference. All child measurements inherit the mask.
    allowed = os.sched_getaffinity(0)
    cpu = max(allowed)
    os.sched_setaffinity(0, {cpu})
    try:
        print(f"benchmark_cpu={cpu} allowed_cpus={sorted(allowed)}", flush=True)
        yield
    finally:
        os.sched_setaffinity(0, allowed)


def sample(binary, scene):
    values = subprocess.check_output([str(binary), "--release-pair", scene], text=True).strip().split(",")
    if len(values) != len(FIELDS):
        raise ValueError(f"Malformed sample {values}")
    row = dict(zip(FIELDS, values))
    for field in FIELDS:
        if field != "crc":
            row[field] = int(row[field])
    if min(row[k] for k in LIMITS) <= 0 or row["packets"] != 1024:
        raise ValueError(f"Invalid sample {row}")
    return row

def compare(pairs):
    if len(pairs) not in (5, 10, PAIRS):
        raise ValueError("Expected five, ten or the fixed release pair count")
    failures = []
    for metric, limit in LIMITS.items():
        ratios = [candidate[metric] / baseline[metric] for baseline, candidate in pairs]
        median = statistics.median(ratios)
        outside = sum(ratio > limit for ratio in ratios)
        status = "PASS" if median <= limit else "FAIL" if outside * 5 >= len(pairs) * 4 else "INCONCLUSIVE"
        if status != "PASS":
            failures.append(metric)
        print(f"{metric} median_ratio={median:.4f} min={min(ratios):.4f} max={max(ratios):.4f} "
              f"outside={outside}/{len(ratios)} limit={limit:.4f} {status}", flush=True)
    return failures

def collect_pair(binaries, revisions, baseline, scene, trial, writer, out):
    order = (baseline, "candidate") if trial % 2 else ("candidate", baseline)
    results = {}
    for name in order:
        row = sample(binaries[name], scene)
        results[name] = row
        writer.writerow({"baseline": baseline, "scene": scene, "trial": trial,
                         "version": name, "revision": revisions[name], **row})
        out.flush()
    a, b = results[baseline], results["candidate"]
    for key in EXACT_FIELDS:
        if a[key] != b[key]:
            raise ValueError(f"{baseline} {scene} trial={trial}: {key} differs: {a[key]} != {b[key]}")
    return a, b


def collect_pairs(binaries, revisions, baseline, scene, writer, out):
    # Keep the single-reference diagnostic API and its fixed AB/BA order.
    return [collect_pair(binaries, revisions, baseline, scene, trial, writer, out)
            for trial in range(1, PAIRS + 1)]


def scene_schedule():
    """Predeclared blocked rotation, independent of all timing outcomes.

    Each two-round block uses the same rotated reference order and reverses
    AB/BA. Thus every reference has both orientations at each assigned position.
    No reference gets all its observations in a single time interval.
    """
    references = tuple(BASES)
    for trial in range(1, PAIRS + 1):
        offset = ((trial - 1) // 2) % len(references)
        for baseline in references[offset:] + references[:offset]:
            yield trial, baseline


def collect_scene_pairs(binaries, revisions, scene, writer, out):
    pairs = {baseline: [] for baseline in BASES}
    for trial, baseline in scene_schedule():
        pairs[baseline].append(collect_pair(
            binaries, revisions, baseline, scene, trial, writer, out))
    if any(len(group) != PAIRS for group in pairs.values()):
        raise ValueError("Incomplete fixed release sample")
    return pairs


def binary_layout(name, binary):
    """Record exact host sections and hot symbol layout without changing the executable."""
    with tempfile.TemporaryDirectory(prefix="evnc-sections-") as temp:
        for section in (".text", ".rodata"):
            raw = pathlib.Path(temp) / section
            subprocess.run(["objcopy", "-O", "binary", "--only-section=" + section,
                            str(binary), str(raw)], check=True, capture_output=True)
            data = raw.read_bytes()
            if not data:
                raise ValueError(f"Missing section {section} in {name}")
            print(f"section version={name} name={section} bytes={len(data)} "
                  f"sha256={hashlib.sha256(data).hexdigest()}", flush=True)
    symbols = subprocess.check_output(["nm", "-S", "--demangle", str(binary)], text=True)
    for line in symbols.splitlines():
        if any(key in line for key in ("mvs::packet::full", "mvs::packet::partial",
                                      "FullDctState", "mvs::state::Cache", "pixel_store::Store::")):
            print(f"symbol version={name} {line}", flush=True)


def stage_controls(root, driver, candidate, head, path):
    # Run only after all formal observations, on the same pinned CPU. Keep
    # timings in a separate file. Correctness mismatches are still fatal.
    controls = {
        "a9n": "ea5b1d254c3f90fa4733c434d57aef470d658687",
        "a10a": "cbbcb625fc8d416657b2dff7749203db5ba6a606",
        "a10c": "2cfa50c9092a4251153aa27e5952f2eb5fca35ce",
    }
    with path.open("w", newline="") as out:
        writer = csv.DictWriter(out, fieldnames=["baseline", "scene", "trial", "version", "revision", *FIELDS])
        writer.writeheader()
        for name, revision in controls.items():
            binary = build(root / name, revision, driver)
            binary_layout(name, binary)
            binaries = {name: binary, "candidate": candidate}
            revisions = {name: revision, "candidate": head}
            for scene in ("conflict", "match", "hot", "dense"):
                pairs = collect_pairs(binaries, revisions, name, scene, writer, out)
                print(f"stage_control baseline={name} scene={scene} pairs={len(pairs)}", flush=True)
                for metric in LIMITS:
                    ratios = [b[metric] / a[metric] for a, b in pairs]
                    print(f"control_metric {metric} median_ratio={statistics.median(ratios):.4f}", flush=True)
                for version, executable in binaries.items():
                    phases = subprocess.check_output([str(executable), "--release-breakdown", scene],
                                                     text=True).strip()
                    print(f"control_phase version={version} scene={scene} {phases}", flush=True)


def independent(mode, path, head, driver):
    with tempfile.TemporaryDirectory(prefix="evnc-control-") as tmp:
        root = pathlib.Path(tmp)
        print(f"head={head} driver_sha256={hashlib.sha256(driver).hexdigest()}", flush=True)
        print(subprocess.check_output(["rustc", "-vV"], text=True), flush=True)
        print(subprocess.check_output(["lscpu"], text=True), flush=True)
        candidate = build(root / "candidate", head, driver)
        binary_layout("candidate", candidate)
        with pinned_cpu(), timing(mode):
            if mode == "--stage-controls":
                stage_controls(root, driver, candidate, head, path)
                return
            revisions = {"0201": RELEASE_0201, "candidate": head}
            binaries = {"0201": build(root / "0201", RELEASE_0201, driver), "candidate": candidate}
            binary_layout("0201", binaries["0201"])
            with path.open("w", newline="") as out:
                writer = csv.DictWriter(out, fieldnames=["baseline", "scene", "trial", "version", "revision", *FIELDS])
                writer.writeheader()
                for scene in SCENES:
                    print(f"incremental baseline={RELEASE_0201} scene={scene}", flush=True)
                    compare(collect_pairs(binaries, revisions, "0201", scene, writer, out))
            validate_rows(path, (("0201", scene, trial, RELEASE_0201, head)
                                 for scene in SCENES for trial in range(1, PAIRS + 1)))


def runner_evidence(label):
    # Observational only: no filtering, reruns or gate overrides based on host state.
    cpu = max(os.sched_getaffinity(0))
    print(f"runner_evidence={label} cpu={cpu}", flush=True)
    paths = ("/proc/stat", "/sys/fs/cgroup/cpu.stat",
             f"/sys/devices/system/cpu/cpu{cpu}/cpufreq/scaling_governor",
             f"/sys/devices/system/cpu/cpu{cpu}/cpufreq/scaling_cur_freq")
    for path in paths:
        try:
            data = pathlib.Path(path).read_text().strip()
            if path == "/proc/stat":
                data = "\n".join(line for line in data.splitlines()
                                 if line.startswith(("cpu ", f"cpu{cpu} ")))
            print(f"runner_counter {path} {data!r}", flush=True)
        except OSError:
            print(f"runner_counter {path} unavailable", flush=True)


def diagnose_aa(binary, scene):
    # Separate noise control: never included in A/B observations and never
    # overrides a failed or inconclusive gate. Record both raw observations.
    pairs = []
    for trial in range(1, AA_PAIRS + 1):
        a, b = sample(binary, scene), sample(binary, scene)
        for key in EXACT_FIELDS:
            if a[key] != b[key]:
                raise ValueError(f"A/A {scene} trial={trial}: {key} differs")
        print(f"aa_sample scene={scene} trial={trial} first={a} second={b}", flush=True)
        pairs.append((a, b))
    print(f"aa_diagnostic scene={scene} pairs={len(pairs)} (same candidate binary; not a release gate)", flush=True)
    for metric in LIMITS:
        ratios = [b[metric] / a[metric] for a, b in pairs]
        print(f"aa_metric scene={scene} {metric} median_ratio={statistics.median(ratios):.4f} "
              f"min={min(ratios):.4f} max={max(ratios):.4f}", flush=True)


def loopback(paths, baseline=BASES["0190"]):
    failed = []
    for path in paths:
        with open(path, newline="") as source:
            rows = list(csv.DictReader(source))
        pairs = {}
        for row in rows:
            if row["correct"] != "PASS" or row["version"] not in ("D", "E"):
                raise ValueError(f"Invalid loopback row: {row}")
            key = (row["trial"], row["scene"])
            group = pairs.setdefault(key, {})
            if row["version"] in group:
                raise ValueError(f"Duplicate loopback version: {key}")
            group[row["version"]] = row
        if len(pairs) != 5:
            raise ValueError(f"Expected five pairs: {path}")
        ratios = []
        for pair in pairs.values():
            a, b = pair["D"], pair["E"]
            if a["revision"] != baseline or a["crc32"] != b["crc32"]:
                raise ValueError("Wrong reference or different final pixels")
            before, after = float(a["active_fps"]), float(b["active_fps"])
            if not 0 < before < float("inf") or not 0 < after < float("inf"):
                raise ValueError("Invalid loopback throughput")
            ratios.append(after / before)
        med = statistics.median(ratios)
        status = "PASS" if med >= 0.98 else "FAIL" if sum(x < 0.98 for x in ratios) >= 4 else "INCONCLUSIVE"
        print(f"{path} active_fps_ratio={med:.4f} {status}")
        if status != "PASS":
            failed.append(path)
    if failed:
        raise SystemExit("Loopback gate not passed: " + ", ".join(failed))

def main():
    if len(sys.argv) > 1 and sys.argv[1] in ("--loopback", "--loopback-0192", "--loopback-0193", "--loopback-0194"):
        if len(sys.argv) != 5:
            raise SystemExit("Expected three loopback CSV files")
        baseline = {"--loopback": "0190", "--loopback-0192": "0192", "--loopback-0193": "0193", "--loopback-0194": "0194"}[sys.argv[1]]
        loopback(sys.argv[2:], BASES[baseline])
        return
    head = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    driver = pathlib.Path("native/src/bin/native-cache-packet-compare.rs").read_bytes()
    if len(sys.argv) == 3 and sys.argv[1] in ("--stage-controls", "--compare-0201"):
        independent(sys.argv[1], pathlib.Path(sys.argv[2]), head, driver)
        return
    failures = []
    with tempfile.TemporaryDirectory(prefix="evnc-release-") as tmp, open(sys.argv[1], "w", newline="") as out:
        root = pathlib.Path(tmp)
        revisions = {**BASES, "candidate": head}
        with timing("build"):
            binaries = {name: build(root / name, sha, driver) for name, sha in revisions.items()}
        for name, sha in revisions.items():
            tree = subprocess.check_output(["git", "rev-parse", f"{sha}:native"], text=True).strip()
            digest = hashlib.sha256(binaries[name].read_bytes()).hexdigest()
            print(f"benchmark_binary version={name} revision={sha} native_tree={tree} sha256={digest}", flush=True)
        with pinned_cpu():
            writer = csv.DictWriter(out, fieldnames=["baseline", "scene", "trial", "version", "revision", *FIELDS])
            writer.writeheader()
            print(f"driver_sha256={hashlib.sha256(driver).hexdigest()}", flush=True)
            print(subprocess.check_output(["lscpu"], text=True), flush=True)
            print(subprocess.check_output(["rustc", "-vV"], text=True), flush=True)
            print("sampling_order=blocked-rotation-v1 pairs_per_reference=20", flush=True)
            for scene in SCENES:
                runner_evidence(f"{scene}:before")
                with timing("formal", scene):
                    collected = collect_scene_pairs(binaries, revisions, scene, writer, out)
                runner_evidence(f"{scene}:after")
                for baseline in BASES:
                    pairs = collected[baseline]
                    print(f"baseline={baseline} scene={scene} pairs={len(pairs)}", flush=True)
                    print("cow_bytes_median baseline={} candidate={} changed_blocks_median={}".format(
                        statistics.median(a["cow_bytes"] for a, _ in pairs),
                        statistics.median(b["cow_bytes"] for _, b in pairs),
                        statistics.median(b["changed_blocks"] for _, b in pairs)), flush=True)
                    missed = compare(pairs)
                    failures.extend(f"{baseline}:{scene}:{metric}" for metric in missed)
                    if missed:
                        # Diagnostic run after all gate samples, never an additional
                        # gate sample. It
                        # includes timing overhead and cannot rescue a failure.
                        with timing("breakdown", f"{scene}-{baseline}"):
                            for name in (baseline, "candidate"):
                                phases = subprocess.check_output(
                                    [str(binaries[name]), "--release-breakdown", scene], text=True).strip()
                                print(f"phase_diagnostic version={name} scene={scene} {phases}", flush=True)
                # Fixed A/A for every scene, including successful scenes.
                # Never substitute these samples for A/B or alter the outcome.
                with timing("aa", scene):
                    diagnose_aa(binaries["candidate"], scene)
            validate_rows(pathlib.Path(sys.argv[1]), (
                (name, scene, trial, BASES[name], head) for scene in SCENES for trial, name in scene_schedule()))
            for name, binary in binaries.items():
                binary_layout(name, binary)
            if len(sys.argv) == 3:
                with timing("stage_controls"):
                    stage_controls(root, driver, binaries["candidate"], head, pathlib.Path(sys.argv[2]))
    if failures:
        raise SystemExit("Release performance gate not passed: " + ", ".join(failures))
    print("PASS direct native release comparison (synthetic host only)")

if __name__ == "__main__":
    main()
