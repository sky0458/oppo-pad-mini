"""Tests for benchmark isolation; no performance samples are synthesized for CI gates."""
import importlib.util
import os
import pathlib
import subprocess
import tempfile
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location(
    "compare_native_releases", pathlib.Path(__file__).with_name("compare-native-releases.py"))
bench = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bench)


class BenchmarkIsolationTest(unittest.TestCase):
    def test_affinity_inherited_and_restored_after_failure(self):
        allowed = os.sched_getaffinity(0)
        with self.assertRaisesRegex(RuntimeError, "test"):
            with bench.pinned_cpu():
                self.assertEqual(os.sched_getaffinity(0), {max(allowed)})
                out = subprocess.check_output(
                    ["python3", "-c", "import os; print(sorted(os.sched_getaffinity(0)))"], text=True)
                self.assertEqual(out.strip(), str([max(allowed)]))
                raise RuntimeError("test")
        self.assertEqual(os.sched_getaffinity(0), allowed)

    def test_clean_same_path_independent_artifacts(self):
        with tempfile.TemporaryDirectory() as tmp:
            parent = pathlib.Path(tmp)
            paths = []

            def fake_run(args, **kwargs):
                if args[0] == "tar":
                    path = pathlib.Path(args[-1])
                    paths.append(path)
                    (path / "native/src/bin").mkdir(parents=True)
                    (path / "native/Cargo.toml").touch()
                elif args[0] == "cargo":
                    path = pathlib.Path(args[args.index("--target-dir") + 1])
                    paths.append(path)
                    self.assertFalse(path.exists())
                    (path / "release").mkdir(parents=True)
                    binary = path / "release/native-cache-packet-compare"
                    binary.write_bytes(str(len(paths)).encode())
                    binary.chmod(0o755)
                else:
                    self.fail(args)

            with patch.object(bench.subprocess, "check_output", return_value=b"archive"), \
                    patch.object(bench.subprocess, "run", side_effect=fake_run):
                a = bench.build(parent / "0193", "a", b"driver")
                b = bench.build(parent / "candidate", "b", b"driver")
            self.assertEqual(paths[:2], paths[2:])
            self.assertNotEqual(a.read_bytes(), b.read_bytes())
            self.assertTrue(os.access(a, os.X_OK))
            self.assertFalse((parent / "build").exists())

    def test_build_failure_cleans(self):
        with tempfile.TemporaryDirectory() as tmp:
            parent = pathlib.Path(tmp)
            with patch.object(bench.subprocess, "check_output", side_effect=RuntimeError("archive failed")):
                with self.assertRaises(RuntimeError):
                    bench.build(parent / "0193", "a", b"driver")
            self.assertFalse((parent / "build").exists())
