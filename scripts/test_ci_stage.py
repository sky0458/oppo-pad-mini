import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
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

    def test_cross_commit_resume_and_failed_stage_do_not_create_pass_receipt(self):
        # Execute the real wrapper against a miniature Git repo. An unrelated
        # commit must keep the dependency tree; an input change must invalidate it.
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            repo = base / "repo"
            repo.mkdir()
            runner = base / "runner"
            runner.mkdir()
            def git(*args):
                return subprocess.check_output(["git", "-C", str(repo), *args], stderr=subprocess.DEVNULL,
                                               text=True).strip()
            git("init")
            git("config", "user.email", "ci@example.invalid")
            git("config", "user.name", "CI")
            for name in ("scripts/ci-stage.py", ".github/actions/ci-stage/action.yml", "native/input"):
                path = repo / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(name)
            git("add", ".")
            git("commit", "-m", "initial")
            env = dict(os.environ, CI_STAGE="fixture", CI_PATHS="native", GITHUB_SHA=git("rev-parse", "HEAD"),
                       CI_FORCE="true", CI_REPORTS="report.csv", CI_KEY="fixture-key",
                       CI_CACHE_HIT="false", GITHUB_RUN_ID="1", GITHUB_RUN_ATTEMPT="1",
                       RUNNER_TEMP=str(runner), GITHUB_OUTPUT=str(base / "output"),
                       GITHUB_STEP_SUMMARY=str(base / "summary"),
                       CI_COMMAND='echo run >> "$RUNNER_TEMP/count"; echo PASS > "$RUNNER_TEMP/report.csv"')
            script = Path(ci.__file__).resolve()
            def execute(check=True):
                return subprocess.run([sys.executable, str(script), "execute"], cwd=repo, env=env,
                                      stdout=subprocess.PIPE, stderr=subprocess.STDOUT, check=check)
            execute()
            receipt_path = runner / "ci-stage" / "fixture" / "receipt.json"
            first = json.loads(receipt_path.read_text())
            (repo / "unrelated").write_text("new")
            git("add", ".")
            git("commit", "-m", "unrelated")
            env.update(GITHUB_SHA=git("rev-parse", "HEAD"), CI_CACHE_HIT="true", GITHUB_RUN_ID="2")
            execute()
            self.assertEqual("run\n", (runner / "count").read_text())
            self.assertEqual(first, json.loads(receipt_path.read_text()))
            (repo / "native/input").write_text("changed")
            git("add", ".")
            git("commit", "-m", "native input")
            env.update(GITHUB_SHA=git("rev-parse", "HEAD"), CI_CACHE_HIT="true", GITHUB_RUN_ID="3")
            execute()
            second = json.loads(receipt_path.read_text())
            self.assertNotEqual(first["inputs"], second["inputs"])
            self.assertEqual("run\nrun\n", (runner / "count").read_text())
            env.update(CI_CACHE_HIT="false", CI_COMMAND="false")
            self.assertNotEqual(0, execute(check=False).returncode)
            self.assertFalse(receipt_path.exists())

    def test_report_path_escape_is_rejected(self):
        with self.assertRaises(ValueError):
            list(ci.report_patterns("../secret"))
        self.assertEqual([("optional.csv", True), ("required.csv", False)],
                         list(ci.report_patterns("?optional.csv\nrequired.csv")))


if __name__ == "__main__":
    unittest.main()
