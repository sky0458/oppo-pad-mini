"""Negative cases for the Android release evidence checks."""
import collections
from contextlib import redirect_stdout
import importlib.util
import json
from io import StringIO
from pathlib import Path
import tempfile
import unittest
import zipfile
from xml.etree import ElementTree

spec = importlib.util.spec_from_file_location(
    "verify_quality_reports", Path(__file__).with_name("verify-quality-reports.py"))
quality = importlib.util.module_from_spec(spec)
spec.loader.exec_module(quality)


class VerifyQualityReportsTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)

    def coverage(self, body, modules=("example.Core",)):
        source = self.root / "jacoco.xml"
        source.write_text(f'<report><package name="example">{body}</package></report>', encoding="utf-8")
        return quality.coverage(source, self.root / "summary.md", modules)

    @staticmethod
    def clazz(name, covered, missed):
        counters = "".join(f'<counter type="{kind}" covered="{covered}" missed="{missed}"/>'
                           for kind in ("LINE", "BRANCH", "INSTRUCTION"))
        return f'<class name="example/{name}">{counters}</class>'

    def test_threshold_uses_exact_counters(self):
        self.assertEqual(1, self.coverage(self.clazz("Core", 8999, 1001)))
        self.assertEqual(0, self.coverage(self.clazz("Core", 90, 10)))

    def test_missing_module_and_nested_branches(self):
        self.assertEqual(1, self.coverage(self.clazz("Different", 100, 0)))
        self.assertEqual(1, self.coverage(self.clazz("Core", 90, 0) + self.clazz("Core$Nested", 0, 20)))
        self.assertEqual(0, self.coverage(self.clazz("Core", 90, 0) + self.clazz("Core$Nested", 0, 10)))
        self.assertEqual(1, self.coverage(""))

    def test_malformed_or_empty_report(self):
        invalid = self.root / "bad.xml"
        for content in ("", "<report>"):
            invalid.write_text(content, encoding="utf-8")
            with self.assertRaises(ElementTree.ParseError):
                quality.coverage(invalid, self.root / "summary.md", ("example.Core",))

    def test_apk_provenance_matches_version_and_checkout(self):
        apk = self.root / "candidate.apk"
        manifest = {"applicationId": "io.github.externalvnc", "versionName": "0.16.1",
                    "versionCode": 23, "commitSha": "a" * 40, "worktree": "CLEAN",
                    "buildType": "debug", "buildTime": "2026-12-05T01:00:00Z"}
        with zipfile.ZipFile(apk, "w") as archive:
            archive.writestr("assets/external-vnc-build.json", json.dumps(manifest))
        self.assertEqual(manifest, quality.apk_identity(apk, manifest))
        with self.assertRaisesRegex(ValueError, "commitSha"):
            quality.apk_identity(apk, {**manifest, "commitSha": "b" * 40})
        with self.assertRaisesRegex(ValueError, "versionCode"):
            quality.apk_identity(apk, {**manifest, "versionCode": 22})

    def test_pmd_lower_metrics_keep_identity_without_increasing_count(self):
        prefix = "example/Core.java\tCyclomaticComplexity\tCore\twork\t"
        current = prefix + "The method 'work()' has a cyclomatic complexity of 12."
        reviewed = prefix + "The method 'work()' has a cyclomatic complexity of 14."
        historical = prefix + "The method 'work()' has a cyclomatic complexity of 13."
        different = current.replace("work()", "work(int)")
        worse = reviewed.replace("14.", "15.")
        allowed = collections.Counter([reviewed, historical])
        self.assertFalse(quality.regressions(collections.Counter([current]), allowed))
        self.assertEqual(collections.Counter([current, different, worse]),
                         quality.regressions(collections.Counter([current, current, different, worse]), allowed))

    def test_workflow_summary_includes_early_gradle_failure_when_junit_is_absent(self):
        log = self.root / "quality.log"
        log.write_text(
            "FAILURE: Build failed with an exception.\n\n* What went wrong:\n"
            "Could not resolve platform from https://user:secret@example.test/repo?token=secret\n"
            "* Try:\nRun with --info.\n",
            encoding="utf-8",
        )
        summary = self.root / "summary"
        with redirect_stdout(StringIO()):
            self.assertEqual(0, quality.workflow_summary(log, self.root, summary))
        result = summary.read_text(encoding="utf-8")
        self.assertIn("https://[redacted]@example.test/repo", result)
        self.assertNotIn("secret", result)
        self.assertNotIn("--info", result)

    def test_required_reports_and_artifact_provenance(self):
        for name in quality.REQUIRED:
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("report", encoding="utf-8")
        junit = self.root / quality.REQUIRED[0]
        junit.write_text('<testsuite tests="1" failures="0" errors="0" skipped="0"/>', encoding="utf-8")
        output = self.root / "outputs/apk/debug/output-metadata.json"
        output.write_text('{"applicationId":"example","elements":[{"versionCode":21,"versionName":"0.15.2"}]}',
                          encoding="utf-8")
        apk = output.with_name("app-debug.apk")
        identity = {"applicationId": "example", "versionCode": 21, "versionName": "0.15.2",
                    "commitSha": "a", "buildType": "debug", "worktree": "CLEAN", "buildTime": "2026-12-05T00:00:00Z"}
        with zipfile.ZipFile(apk, "w") as archive:
            archive.writestr("assets/external-vnc-build.json", json.dumps(identity))
        metadata = self.root / "reports/quality/build-metadata.json"
        metadata.write_text(json.dumps({**identity, "workflowRunId": "2", "apkBuildIdentity": identity,
                                        "apkSize": apk.stat().st_size, "apkSha256": quality.sha256(apk)}),
                            encoding="utf-8")
        self.assertEqual(0, quality.verify_build(self.root, "a", "2"))
        with self.assertRaisesRegex(ValueError, "different commit"):
            quality.verify_build(self.root, "b", "2")
        junit.write_text('<testsuite tests="1" failures="0" errors="0" skipped="1"/>', encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "unaccounted skips"):
            quality.verify_build(self.root, "a", "2")
        output.unlink()
        with self.assertRaisesRegex(ValueError, "Missing or empty"):
            quality.verify_build(self.root, "a", "2")
