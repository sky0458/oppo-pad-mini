"""Revalidate immutable Android CI evidence and the operator-tested APK before publication."""
import hashlib
import io
import json
import os
from pathlib import Path
import re
import subprocess
import zipfile
from dataclasses import dataclass

REPO = "sky0458/oppo-pad-mini"
BRANCH = "feat/pipeline-performance-v0.20.2"
TAG = "v0.20.2"
APK = f"external-vnc-{TAG}.apk"
SUMS = "SHA256SUMS.txt"
CERT = "b9f68f0f383440448b14e5419d60e3850caf61edb5b6b028692c8cdd1ace0078"
FULL = set("""plan native-preflight presentation-smoke native-differential native-ownership
arm64-idct arm64-core arm64-packets arm64-tests native-jni frozen-loopback zlib-damage
native-release release-loopback-0190 release-loopback-0192 release-loopback-0193
release-loopback-0194 android-quality release-apk vulkan-budget vulkan-host-probe
vulkan-android-probe vulkan-texture-oracle vulkan-wsi vulkan-sampled-wsi vulkan-live-wsi
vulkan-live-texture vulkan-compute-upload native-compare-0201 sign-test-apk""".split())
DEEP = {"native-stage-controls"} | {"native-release-diagnostic-" + scene for scene in
                                   ("hot", "mixed", "match", "conflict", "dense", "dct-short", "dct-long")}
SKIPS = {"cleanup-obsolete", "publish-release-0195", "publish-release-0200",
         "publish-release-0201", "publish-release-0202"}


@dataclass(frozen=True)
class ReleaseIdentity:
    branch: str
    version: str
    code: int

    @property
    def tag(self):
        return f"v{self.version}"

    @property
    def apk(self):
        return f"external-vnc-{self.tag}.apk"

    @property
    def directory(self):
        return "build/release-" + self.version.replace(".", "")


UVPP = ReleaseIdentity(BRANCH, "0.20.2", 39)
INTERACTION = ReleaseIdentity("feat/extreme-interaction-v0.20.3", "0.20.3", 40)
EFFICIENCY = ReleaseIdentity("feat/extreme-efficiency-v0.20.4", "0.20.4", 41)
RDP_PLATFORM = ReleaseIdentity("feat/rdp-platform-v0.21.0", "0.21.0", 42)
RELEASE_REFS = {f"refs/heads/{r.branch}": r for r in (UVPP, INTERACTION, EFFICIENCY, RDP_PLATFORM)}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def parse_run(value):
    require(re.fullmatch(r"[1-9]\d*\.[1-9]\d*", value), "Expected run_id.attempt")
    return tuple(map(int, value.split(".")))


def api(path):
    return json.loads(subprocess.check_output(["gh", "api", f"repos/{REPO}/{path}"]))


def validate_run(run, page, expected, sha, deep, release=UVPP):
    run_id, attempt = expected
    require((run["id"], run["run_attempt"]) == expected and run["workflow_id"] == 418378780
            and run["path"] == ".github/workflows/android.yml" and run["repository"]["full_name"] == REPO
            and run["head_repository"]["full_name"] == REPO and run["head_branch"] == release.branch
            and run["head_sha"] == sha and run["event"] in ("push", "workflow_dispatch")
            and run["status"] == "completed" and run["conclusion"] == "success", "Invalid source run")
    jobs = page["jobs"]
    require(page["total_count"] == len(jobs) == len({job["name"] for job in jobs}), "Incomplete job list")
    passed = {}
    for job in jobs:
        require(job["run_id"] == run_id and job["run_attempt"] == attempt and job["head_sha"] == sha,
                "Mixed job provenance")
        if job["name"] in SKIPS and job["conclusion"] == "skipped":
            continue
        require(job["conclusion"] == "success" and job["status"] == "completed", "Unsuccessful job")
        passed[job["name"]] = job
    require(set(passed) == FULL | DEEP or (not deep and set(passed) == FULL), "Incomplete validation matrix")
    return passed


def evidence(expected, sha, deep, release=UVPP):
    run_id, attempt = expected
    url = f"actions/runs/{run_id}"
    passed = validate_run(api(url), api(f"{url}/attempts/{attempt}/jobs?per_page=100"), expected, sha, deep, release)
    page = api(f"{url}/artifacts?per_page=100")
    items = page["artifacts"]
    require(len(items) == page["total_count"], "Incomplete artifact list")
    active = {item["name"]: item for item in items if not item["expired"]}
    for task in ({"native-compare-0201", "native-release", "android-quality"} | (DEEP if deep else set())):
        entry = active[f"evidence-{task}-{attempt}"]
        require(entry["size_in_bytes"] > 0 and entry["workflow_run"]["head_sha"] == sha, "Missing CI evidence")
    artifact = active[f"external-vnc-test-{release.tag}"]
    signing = passed["sign-test-apk"]
    require(artifact["workflow_run"]["id"] == run_id and artifact["workflow_run"]["head_sha"] == sha
            and signing["started_at"] <= artifact["created_at"] <= signing["completed_at"],
            "Signing attempt mismatch")
    return artifact


def unpack(raw, artifact, sha, accepted, release=UVPP):
    require("sha256:" + hashlib.sha256(raw).hexdigest() == artifact["digest"], "Artifact digest mismatch")
    with zipfile.ZipFile(io.BytesIO(raw)) as archive:
        require(sorted(archive.namelist()) == sorted([release.apk, SUMS]), "Unexpected artifact contents")
        data, sums = archive.read(release.apk), archive.read(SUMS)
    require(hashlib.sha256(data).hexdigest() == accepted
            and sums == f"{accepted}  {release.apk}\n".encode(), "APK differs from device-tested file")
    with zipfile.ZipFile(io.BytesIO(data)) as apk:
        identity = json.loads(apk.read("assets/external-vnc-build.json"))
        expected = dict(applicationId="io.github.externalvnc", versionName=release.version, versionCode=release.code,
                        buildType="release", commitSha=sha, worktree="CLEAN")
        require(all(identity[k] == v for k, v in expected.items()), "Wrong APK identity")
    return data, sums


def check_certificate(report):
    digests = re.findall(r"^Signer #\d+ certificate SHA-256 digest: (\S+)$", report, re.MULTILINE)
    require(digests == [CERT], "Unexpected signer")


def check_head(sha, release=UVPP):
    require(api(f"git/ref/heads/{release.branch}")["object"]["sha"] == sha, "Stale branch HEAD")
    refs = api(f"git/matching-refs/tags/{release.tag}")
    if any(item["ref"] == f"refs/tags/{release.tag}" for item in refs):
        require(api(f"commits/{release.tag}")["sha"] == sha, "Tag belongs to another revision")


def main():
    env = os.environ
    sha = env["SOURCE_SHA"]
    release = RELEASE_REFS.get(env["GITHUB_REF"])
    require(re.fullmatch("[0-9a-f]{40}", sha) and sha == env["GITHUB_SHA"]
            and env["GITHUB_REPOSITORY"] == REPO and release is not None
            and env["GITHUB_EVENT_NAME"] == "workflow_dispatch" and env["DEVICE_ACCEPTED"] == "true"
            and subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip() == sha,
            "Manual acceptance for exact branch HEAD required")
    check_head(sha, release)
    candidate = parse_run(env["CANDIDATE_RUN"])
    audit = parse_run(env["AUDIT_RUN"])
    artifact = evidence(candidate, sha, candidate == audit, release)
    if candidate != audit:
        evidence(audit, sha, True, release)
    require(str(artifact["id"]) == env["SIGNED_ARTIFACT"], "Wrong artifact ID")
    raw = subprocess.check_output(["gh", "api", f"repos/{REPO}/actions/artifacts/{artifact['id']}/zip"])
    data, sums = unpack(raw, artifact, sha, env["ACCEPTED_SHA256"], release)
    out = Path(release.directory)
    out.mkdir(parents=True, exist_ok=False)
    apk = out / release.apk
    apk.write_bytes(data)
    (out / SUMS).write_bytes(sums)
    tools = Path(env["ANDROID_HOME"]) / "build-tools/35.0.0"
    check_certificate(subprocess.check_output([tools / "apksigner", "verify", "--print-certs", apk], text=True))
    subprocess.run([tools / "zipalign", "-c", "-P", "16", "4", apk], check=True)
    badging = subprocess.check_output([tools / "aapt", "dump", "badging", apk], text=True)
    require(badging.startswith("package: name='io.github.externalvnc' "
                               f"versionCode='{release.code}' versionName='{release.version}'"),
            "Manifest mismatch")
    subprocess.run(["python3", "scripts/verify-native-apk.py", apk], check=True)
    if release == RDP_PLATFORM:
        readelf = (Path(env["ANDROID_HOME"]) / "ndk/27.2.12479018/toolchains/llvm/prebuilt"
                   / "linux-x86_64/bin/llvm-readelf")
        subprocess.run(["python3", "scripts/verify-rdp-apk.py", apk, "--readelf", readelf], check=True)
    check_head(sha, release)
    print(f"{release.tag} approved by {env['GITHUB_ACTOR']} for {sha}, candidate {candidate}, audit {audit}, "
          f"artifact {artifact['id']}, SHA256 {env['ACCEPTED_SHA256']}")


if __name__ == "__main__":
    main()
