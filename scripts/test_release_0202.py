"""No network, write token, signing material or live release needed."""
import hashlib
import io
import json
import unittest
import zipfile
from unittest.mock import patch

if __package__:
    from . import release_0202 as release
else:
    import release_0202 as release


SHA = "a" * 40


def archive(files):
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w") as z:
        for name, data in files.items():
            z.writestr(name, data)
    return out.getvalue()


class ReleaseTest(unittest.TestCase):
    def setUp(self):
        repo = {"full_name": release.REPO}
        self.run_info = dict(id=42, run_attempt=2, workflow_id=418378780, path=".github/workflows/android.yml",
                             repository=repo, head_repository=repo, head_branch=release.BRANCH, head_sha=SHA,
                             event="push", status="completed", conclusion="success")
        self.jobs = [dict(name=name, run_id=42, run_attempt=2, head_sha=SHA, conclusion="success",
                          status="completed", started_at="01", completed_at="03")
                     for name in sorted(release.FULL | release.DEEP)]

    def check(self, jobs, deep=True, **changes):
        return release.validate_run(dict(self.run_info, **changes), dict(jobs=jobs, total_count=len(jobs)),
                                    (42, 2), SHA, deep)

    def test_complete_same_attempt_and_separate_audit(self):
        self.check(self.jobs)
        light = [j for j in self.jobs if j["name"] not in release.DEEP]
        self.check(light, False)
        with self.assertRaises(ValueError):
            self.check(light)
        self.assertEqual(release.parse_run("42.2"), (42, 2))
        for value in ("42", "42.0", "42.2/../jobs"):
            with self.assertRaises(ValueError):
                release.parse_run(value)

    def test_no_replay_fork_or_incomplete_attempt(self):
        for change in (dict(head_branch="ci/selective-validation"), dict(event="pull_request"),
                       dict(head_sha="b" * 40), dict(run_attempt=3), dict(id=88), dict(workflow_id=2),
                       dict(head_repository={"full_name": "other/test"}), dict(conclusion="cancelled")):
            with self.assertRaises(ValueError):
                self.check(self.jobs, **change)
        for jobs in (self.jobs[:-1], self.jobs + self.jobs[:1],
                     [dict(self.jobs[0], run_attempt=1)] + self.jobs[1:],
                     [dict(self.jobs[0], conclusion="failure")] + self.jobs[1:]):
            with self.assertRaises(ValueError):
                self.check(jobs)

    def test_expired_artifacts_and_stale_tag_or_branch(self):
        jobs = dict(jobs=self.jobs, total_count=len(self.jobs))
        artifact = dict(name="external-vnc-test-v0.20.2", expired=True)
        with patch.object(release, "api", side_effect=[self.run_info, jobs, dict(total_count=1, artifacts=[artifact])]):
            with self.assertRaises((KeyError, ValueError)):
                release.evidence((42, 2), SHA, True)
        with patch.object(release, "api", return_value={"object": {"sha": "old"}}):
            with self.assertRaises(ValueError):
                release.check_head(SHA)
        with patch.object(release, "api", side_effect=[{"object": {"sha": SHA}},
                                                       [{"ref": "refs/tags/v0.20.2"}], {"sha": "old"}]):
            with self.assertRaises(ValueError):
                release.check_head(SHA)

    def test_exact_accepted_bytes_and_clean_build(self):
        def make(**changes):
            identity = dict(applicationId="io.github.externalvnc", versionName="0.20.2", versionCode=39,
                            buildType="release", commitSha=SHA, worktree="CLEAN")
            identity.update(changes)
            apk = archive({"assets/external-vnc-build.json": json.dumps(identity)})
            digest = hashlib.sha256(apk).hexdigest()
            data = archive({release.APK: apk, release.SUMS: f"{digest}  {release.APK}\n"})
            return data, dict(digest="sha256:" + hashlib.sha256(data).hexdigest()), digest

        raw, artifact, digest = make()
        release.unpack(raw, artifact, SHA, digest)
        with self.assertRaises(ValueError):
            release.unpack(raw, artifact, SHA, "0" * 64)
        with self.assertRaises(ValueError):
            release.unpack(raw + b"corrupt", artifact, SHA, digest)
        for change in (dict(versionCode=38), dict(worktree="DIRTY"), dict(buildType="debug"),
                       dict(commitSha="old"), dict(applicationId="other.app")):
            raw, artifact, digest = make(**change)
            with self.assertRaises(ValueError):
                release.unpack(raw, artifact, SHA, digest)

    def test_single_signer(self):
        valid = "Signer #1 certificate SHA-256 digest: " + release.CERT
        release.check_certificate(valid)
        for report in ("", valid + "\n" + valid, valid[:-2]):
            with self.assertRaises(ValueError):
                release.check_certificate(report)

    def test_interaction_candidate_cannot_reuse_uvpp_branch_or_apk(self):
        target = release.INTERACTION
        self.assertIs(release.RELEASE_REFS[f"refs/heads/{target.branch}"], target)
        jobs = dict(jobs=self.jobs, total_count=len(self.jobs))
        with self.assertRaises(ValueError):
            release.validate_run(self.run_info, jobs, (42, 2), SHA, True, target)
        run = dict(self.run_info, head_branch=target.branch)
        release.validate_run(run, jobs, (42, 2), SHA, True, target)
        identity = dict(applicationId="io.github.externalvnc", versionName=target.version, versionCode=target.code,
                        buildType="release", commitSha=SHA, worktree="CLEAN")
        apk = archive({"assets/external-vnc-build.json": json.dumps(identity)})
        digest = hashlib.sha256(apk).hexdigest()
        raw = archive({target.apk: apk, release.SUMS: f"{digest}  {target.apk}\n"})
        artifact = dict(digest="sha256:" + hashlib.sha256(raw).hexdigest())
        release.unpack(raw, artifact, SHA, digest, target)
        with self.assertRaises(ValueError):
            release.unpack(raw, artifact, SHA, digest, release.UVPP)
        with self.assertRaises(ValueError):
            release.unpack(raw, artifact, SHA, digest, release.EFFICIENCY)
        self.assertIs(release.RELEASE_REFS[f"refs/heads/{release.EFFICIENCY.branch}"], release.EFFICIENCY)
        with self.assertRaises(ValueError):
            release.unpack(raw, artifact, SHA, digest, release.RDP_PLATFORM)
        self.assertEqual(release.RDP_PLATFORM.directory, "build/release-0210")


if __name__ == "__main__":
    unittest.main()
