"""Exact-input CI checkpoints. Cache reports and receipts, never executable outputs."""
import datetime
import fnmatch
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys

POLICY = "stage-v1"
TRUSTED_REF = "refs/heads/feat/sustained-performance-v0.19.4"
HEX = re.compile(r"[0-9a-f]{40}")
NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]*")


def digest(data):
    return hashlib.sha256(data).hexdigest()


def file_digest(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def git(*args):
    return subprocess.check_output(["git", *args])


def version(*args):
    return subprocess.check_output(args, stderr=subprocess.STDOUT, text=True).strip()


def inputs():
    stage = os.environ["CI_STAGE"]
    if not NAME.fullmatch(stage):
        raise ValueError("Invalid stage name")
    paths = [p.strip() for p in os.environ["CI_PATHS"].splitlines() if p.strip()]
    paths += ["scripts/ci-stage.py", ".github/actions/ci-stage/action.yml"]
    if any(p.startswith(("/", "-", ":")) or ".." in Path(p).parts for p in paths):
        raise ValueError("Invalid dependency paths")
    sha = git("rev-parse", "HEAD").decode().strip()
    if sha != os.environ["GITHUB_SHA"] or not HEX.fullmatch(sha):
        raise ValueError("Checkout does not match this run")
    tree = git("ls-tree", "-r", "-z", "HEAD", "--", *paths)
    if not tree:
        raise ValueError("Empty dependency tree")
    git("diff", "--quiet", "HEAD", "--", *paths)
    if git("ls-files", "--others", "--exclude-standard", "--", *paths):
        raise ValueError("Untracked stage input")
    return stage, sha, digest(json.dumps(paths).encode() + b"\0" + tree)


def host_identity():
    # Compare the actual runner class, not merely the ubuntu-latest label.
    cpu = Path("/proc/cpuinfo").read_text().split("\n\n")[0]
    fields = [line for line in cpu.splitlines()
              if line.split(":", 1)[0].strip() in ("vendor_id", "model name", "cpu family",
                                                  "model", "stepping", "flags")]
    host = {
        "image_os": os.environ["ImageOS"], "image_version": os.environ["ImageVersion"],
        "kernel": version("uname", "-srm"), "cpu": fields,
        "affinity": len(os.sched_getaffinity(0)), "java": version("java", "-version"),
        "javac": version("javac", "-version"), "python": sys.version,
        "cc": version("cc", "--version"), "rust": version("rustup", "run", "1.85.1", "rustc", "-Vv"),
        "cargo": version("rustup", "run", "1.85.1", "cargo", "-V"),
    }
    if not fields or not host["image_os"] or not host["image_version"]:
        raise ValueError("Missing runner identity")
    if os.environ.get("CI_ENVIRONMENT") == "qemu":
        host.update(qemu=version("qemu-aarch64", "--version"),
                    cross_cc=version("aarch64-linux-gnu-gcc", "--version"),
                    packages=version("dpkg-query", "-W", "gcc-aarch64-linux-gnu",
                                     "libc6-dev-arm64-cross", "qemu-user"))
    # Never include secret-bearing arbitrary environment values in stored reports.
    host["build_env"] = {k: v for k, v in os.environ.items()
                         if k in ("RUSTFLAGS", "RUSTUP_TOOLCHAIN", "CARGO_ENCODED_RUSTFLAGS",
                                  "CC", "CFLAGS", "LDFLAGS", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS",
                                  "_JAVA_OPTIONS", "MVS_JAVA_REFERENCE", "EXTERNALVNC_MVS_STAGE_TIMING")
                         or k.startswith(("CARGO_PROFILE_", "CARGO_TARGET_", "CARGO_BUILD_"))}
    return host


def eligible(env):
    return (env.get("GITHUB_REPOSITORY") == "sky0458/oppo-pad-mini"
            and env.get("GITHUB_REF") in (TRUSTED_REF, "refs/heads/feat/native-network-rfb-v0.19.5")
            and env.get("GITHUB_EVENT_NAME") in ("push", "workflow_dispatch")
            and env.get("CI_FORCE") != "true")


def output(name, value):
    with open(os.environ["GITHUB_OUTPUT"], "a") as f:
        print(f"{name}={value}", file=f)


def summary(message):
    print(message, flush=True)
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as f:
        print(message, file=f)


def directory(stage):
    return Path(os.environ["RUNNER_TEMP"]) / "ci-stage" / stage


def make_key(stage, tree, host, command, reports, week, ref):
    identity = [POLICY, stage, tree, host, command, reports, week, ref]
    return POLICY + "-" + stage + "-" + digest(json.dumps(identity, sort_keys=True).encode())


def prepare():
    stage, sha, tree = inputs()
    root = directory(stage)
    if root.exists():
        shutil.rmtree(root)
    root.mkdir(parents=True)
    reuse = eligible(os.environ)
    key = ""
    if reuse:
        try:
            now = datetime.datetime.now(datetime.timezone.utc)
            key = make_key(stage, tree, host_identity(), os.environ["CI_COMMAND"],
                           os.environ["CI_REPORTS"], now.strftime("%G-W%V"), os.environ["GITHUB_REF"])
        except (KeyError, OSError, ValueError, subprocess.CalledProcessError) as exc:
            print(f"::warning::Runner fingerprint unavailable; running stage: {exc}")
            reuse = False
    output("enabled", str(reuse).lower())
    output("key", key)
    output("path", root)
    print(f"Stage {stage}: checkout={sha} inputs={tree} checkpoint={key or 'disabled'}")


def report_patterns(spec):
    for line in spec.splitlines():
        pattern = line.strip()
        if not pattern:
            continue
        optional = pattern.startswith("?")
        pattern = pattern.removeprefix("?")
        if not re.fullmatch(r"[A-Za-z0-9_.?*-]+", pattern) or pattern in (".", ".."):
            raise ValueError("Invalid report glob")
        yield pattern, optional


def validate(root, stage, key, tree, spec):
    """Return verified receipt or None. Cache content is data, never executed."""
    try:
        if (root / "receipt.json").is_symlink():
            return None
        receipt = json.loads((root / "receipt.json").read_text())
        if (receipt["policy"], receipt["stage"], receipt["key"], receipt["inputs"], receipt["result"]) != (
                POLICY, stage, key, tree, "PASS"):
            return None
        if not HEX.fullmatch(receipt["origin_sha"]) or not str(receipt["origin_run"]).isdigit():
            return None
        files = receipt["files"]
        if not isinstance(files, dict) or "stage.log" not in files:
            return None
        patterns = list(report_patterns(spec))
        for name, expected in files.items():
            if not NAME.fullmatch(name) or name == "receipt.json":
                return None
            if name != "stage.log" and not any(fnmatch.fnmatchcase(name, p) for p, _ in patterns):
                return None
            path = root / name
            if path.is_symlink() or not path.is_file() or file_digest(path) != expected:
                return None
        for pattern, optional in patterns:
            if not optional and not any(fnmatch.fnmatchcase(name, pattern) for name in files if name != "stage.log"):
                return None
        return receipt
    except (OSError, ValueError, KeyError, TypeError, AttributeError):
        return None


def collect(root, spec):
    files = {"stage.log": file_digest(root / "stage.log")}
    temp = Path(os.environ["RUNNER_TEMP"])
    for pattern, optional in report_patterns(spec):
        matches = sorted(p for p in temp.glob(pattern) if p.is_file() and not p.is_symlink())
        if not matches and not optional:
            raise ValueError(f"Stage did not produce required report: {pattern}")
        for path in matches:
            if path.stat().st_size == 0:
                raise ValueError(f"Empty stage report: {path.name}")
            shutil.copyfile(path, root / path.name)
            files[path.name] = file_digest(root / path.name)
    return files


def execute():
    stage, sha, tree = inputs()
    root = directory(stage)
    key = os.environ["CI_KEY"]
    spec = os.environ["CI_REPORTS"]
    receipt = None
    if os.environ["CI_CACHE_HIT"] == "true" and key:
        receipt = validate(root, stage, key, tree, spec)
        if receipt is None:
            print("::warning::Checkpoint invalid; executing the stage again")
    if receipt is not None:
        for name in receipt["files"]:
            if name != "stage.log":
                shutil.copyfile(root / name, Path(os.environ["RUNNER_TEMP"]) / name)
        # Keep original CSV revision; a reused gate is not a new measurement.
        summary(f"- REUSED {stage}: inputs {tree}; original commit {receipt['origin_sha']} "
                f"run {receipt['origin_run']}; current checkout {sha}")
        output("executed", "false")
        return 0
    if root.exists():
        shutil.rmtree(root)
    root.mkdir(parents=True)
    for pattern, _ in report_patterns(spec):
        for path in Path(os.environ["RUNNER_TEMP"]).glob(pattern):
            if path.is_file() and not path.is_symlink():
                path.unlink()
    summary(f"- RUN {stage}: checkout {sha}, inputs {tree}")
    with (root / "stage.log").open("wb") as log:
        with subprocess.Popen(["bash", "-e", "-o", "pipefail", "-c", os.environ["CI_COMMAND"]],
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as process:
            while chunk := process.stdout.read1(65536):
                log.write(chunk)
                sys.stdout.buffer.write(chunk)
                sys.stdout.buffer.flush()
            status = process.wait()
    if status:
        summary(f"- FAIL {stage}: exit {status}; no reusable checkpoint")
        return status if status > 0 else 1
    if inputs()[2] != tree:
        raise ValueError("Stage inputs changed during execution")
    files = collect(root, spec)
    receipt = {"policy": POLICY, "stage": stage, "key": key, "inputs": tree, "result": "PASS",
               "origin_sha": sha, "origin_run": os.environ["GITHUB_RUN_ID"],
               "origin_attempt": os.environ["GITHUB_RUN_ATTEMPT"], "files": files}
    (root / "receipt.json").write_text(json.dumps(receipt, indent=2, sort_keys=True) + "\n")
    summary(f"- PASS {stage}: origin run {receipt['origin_run']}")
    output("executed", "true")
    return 0


if __name__ == "__main__":
    if sys.argv[1:] == ["prepare"]:
        prepare()
    elif sys.argv[1:] == ["execute"]:
        sys.exit(execute())
    else:
        raise SystemExit("Usage: ci-stage.py prepare|execute")
