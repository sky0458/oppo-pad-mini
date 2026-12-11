import importlib.util
import json
from pathlib import Path
import tempfile
import unittest

spec = importlib.util.spec_from_file_location("ci_stage", Path(__file__).with_name("ci-stage.py"))
ci = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ci)


class CheckpointTest(unittest.TestCase):
    def test_key_changes_only_with_effective_inputs(self):
        args = ["native-release", "tree", {"cpu": "A"}, "gate", "report.csv", "2026-W50", ci.TRUSTED_REF]
        key = ci.make_key(*args)
        self.assertEqual(key, ci.make_key(*args))
        for i, value in enumerate(["other-stage", "changed-tree", {"cpu": "B"}, "changed-gate",
                                   "other.csv", "2026-W51", "other-ref"]):
            changed = args.copy()
            changed[i] = value
            self.assertNotEqual(key, ci.make_key(*changed))

    def test_only_trusted_development_push_or_dispatch_reuses(self):
        env = {"GITHUB_REPOSITORY": "sky0458/oppo-pad-mini", "GITHUB_REF": ci.TRUSTED_REF,
               "GITHUB_EVENT_NAME": "push", "CI_FORCE": "false"}
        self.assertTrue(ci.eligible(env))
        self.assertTrue(ci.eligible(dict(env, GITHUB_EVENT_NAME="workflow_dispatch")))
        for change in ({"GITHUB_EVENT_NAME": "pull_request"}, {"GITHUB_REF": "refs/heads/main"},
                       {"GITHUB_REPOSITORY": "fork/oppo-pad-mini"}, {"CI_FORCE": "true"}):
            self.assertFalse(ci.eligible(dict(env, **change)))

    def test_receipt_requires_success_matching_inputs_and_verified_reports(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "stage.log").write_text("passed\n")
            (root / "report.csv").write_text("result\nPASS\n")
            receipt = {"policy": ci.POLICY, "stage": "a", "key": "key", "inputs": "tree",
                       "result": "PASS", "origin_sha": "a" * 40, "origin_run": "1",
                       "files": {name: ci.file_digest(root / name) for name in ("stage.log", "report.csv")}}
            def write():
                (root / "receipt.json").write_text(json.dumps(receipt))
            write()
            self.assertIsNotNone(ci.validate(root, "a", "key", "tree", "report.csv"))
            self.assertIsNone(ci.validate(root, "a", "key", "changed", "report.csv"))
            self.assertIsNone(ci.validate(root, "a", "key", "tree", "missing.csv"))
            receipt["result"] = "FAIL"
            write()
            self.assertIsNone(ci.validate(root, "a", "key", "tree", "report.csv"))
            receipt["result"] = "PASS"
            write()
            (root / "report.csv").write_text("corrupted")
            self.assertIsNone(ci.validate(root, "a", "key", "tree", "report.csv"))

    def test_report_path_escape_is_rejected(self):
        with self.assertRaises(ValueError):
            list(ci.report_patterns("../secret"))
        self.assertEqual([("optional.csv", True), ("required.csv", False)],
                         list(ci.report_patterns("?optional.csv\nrequired.csv")))


if __name__ == "__main__":
    unittest.main()
