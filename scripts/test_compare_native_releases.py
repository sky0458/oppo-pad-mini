import importlib.util
import pathlib
import os
import subprocess
import tempfile
from unittest.mock import patch
import unittest
from contextlib import redirect_stdout
from io import StringIO

spec = importlib.util.spec_from_file_location("release_gate", pathlib.Path(__file__).with_name("compare-native-releases.py"))
gate = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gate)

class ReleaseGateTest(unittest.TestCase):
    def test_0200_keeps_every_frozen_baseline_and_adds_exact_released_0195(self):
        self.assertEqual(
            ["0190", "0191", "0192", "0193", "0194", "0195"], list(gate.BASES))
        self.assertEqual("1a7855ed8e328200a903e18ba8eabd8ad488dc50", gate.BASES["0195"])
        self.assertEqual(126, len(gate.BASES) * len(gate.SCENES) * len(gate.LIMITS))
        self.assertEqual({"cpu_ns": 1.02, "p95_ns": 1.03, "p99_ns": 1.05}, gate.LIMITS)
        self.assertEqual(20, gate.PAIRS)

    def test_direct_threshold_and_insufficient_pairs(self):
        baseline = {"cpu_ns": 1000, "p95_ns": 1000, "p99_ns": 1000}
        candidate = {"cpu_ns": 1020, "p95_ns": 1030, "p99_ns": 1050}
        with redirect_stdout(StringIO()):
            self.assertEqual([], gate.compare([(baseline, candidate)] * 5))
            self.assertEqual(["cpu_ns"], gate.compare([(baseline, dict(candidate, cpu_ns=1021))] * 5))
        with self.assertRaises(ValueError):
            gate.compare([(baseline, candidate)] * 4)

    def test_combined_evidence_cannot_discard_first_batch(self):
        baseline = dict.fromkeys(gate.LIMITS, 1000)
        worse = dict(baseline, cpu_ns=1100)
        with redirect_stdout(StringIO()):
            self.assertEqual(["cpu_ns"], gate.compare(
                [(baseline, worse)] * 6 + [(baseline, baseline)] * 4))
            self.assertEqual([], gate.compare(
                [(baseline, worse)] * 3 + [(baseline, baseline)] * 7))

    def test_three_regressions_are_inconclusive_not_pass(self):
        baseline = dict.fromkeys(gate.LIMITS, 1000)
        worse = dict(baseline, cpu_ns=1100)
        output = StringIO()
        with redirect_stdout(output):
            self.assertEqual(["cpu_ns"], gate.compare([(baseline, worse)] * 3 + [(baseline, baseline)] * 2))
        self.assertIn("INCONCLUSIVE", output.getvalue())

class BenchmarkIsolationTest(unittest.TestCase):
    @unittest.skipUnless(hasattr(os, "sched_getaffinity") and hasattr(os, "sched_setaffinity"),
                         "requires Linux CPU affinity")
    def test_affinity_inherited_and_restored_after_failure(self):
        allowed = os.sched_getaffinity(0)
        with self.assertRaisesRegex(RuntimeError, "test"):
            with gate.pinned_cpu():
                self.assertEqual(os.sched_getaffinity(0), {max(allowed)})
                out = subprocess.check_output(
                    ["python3", "-c", "import os; print(sorted(os.sched_getaffinity(0)))"], text=True)
                self.assertEqual(out.strip(), str([max(allowed)]))
                raise RuntimeError("test")
        self.assertEqual(os.sched_getaffinity(0), allowed)

    def test_controls_use_separate_csv_and_never_rescore_the_gate(self):
        import csv
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            samples = root / "controls.csv"
            row = dict.fromkeys(gate.FIELDS, 1)
            with patch.object(gate, "build", return_value=root / "old"), \
                    patch.object(gate, "binary_layout"), patch.object(gate, "sample", return_value=row), \
                    patch.object(gate.subprocess, "check_output", return_value="phases"), \
                    patch.object(gate, "compare") as score, redirect_stdout(StringIO()):
                gate.stage_controls(root, b"driver", root / "candidate", "head", samples)
                score.assert_not_called()
            with samples.open() as source:
                rows = list(csv.DictReader(source))
            self.assertEqual(3 * 4 * 20 * 2, len(rows))
            self.assertEqual({"a9n", "a10a", "a10c"}, {r["baseline"] for r in rows})
            self.assertEqual({"conflict", "match", "hot", "dense"}, {r["scene"] for r in rows})
            self.assertEqual(["a9n", "candidate", "candidate", "a9n"], [r["version"] for r in rows[:4]])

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

            with patch.object(gate.subprocess, "check_output", return_value=b"archive"), \
                    patch.object(gate.subprocess, "run", side_effect=fake_run):
                a = gate.build(parent / "0193", "a", b"driver")
                b = gate.build(parent / "candidate", "b", b"driver")
            self.assertEqual(paths[:2], paths[2:])
            self.assertNotEqual(a.read_bytes(), b.read_bytes())
            self.assertTrue(os.access(a, os.X_OK))
            self.assertFalse((parent / "build").exists())

    def test_build_failure_cleans(self):
        with tempfile.TemporaryDirectory() as tmp:
            parent = pathlib.Path(tmp)
            with patch.object(gate.subprocess, "check_output", side_effect=RuntimeError("archive failed")):
                with self.assertRaises(RuntimeError):
                    gate.build(parent / "0193", "a", b"driver")
            self.assertFalse((parent / "build").exists())

class FixedReleaseSamplingTest(unittest.TestCase):
    def test_artifact_must_match_the_whole_ordered_schedule(self):
        import csv
        schedule = [("0201", "match", n, gate.RELEASE_0201, "head") for n in (1, 2)]
        with tempfile.TemporaryDirectory() as tmp:
            path = pathlib.Path(tmp) / "pairs.csv"
            row = dict.fromkeys(gate.FIELDS, 1)
            row["packets"] = 1024
            with path.open("w") as out, patch.object(gate, "sample", return_value=row):
                writer = csv.DictWriter(out, fieldnames=["baseline", "scene", "trial", "version", "revision", *gate.FIELDS])
                writer.writeheader()
                for name, scene, trial, old, new in schedule:
                    binaries = {name: old, "candidate": new}
                    gate.collect_pair(binaries, binaries, name, scene, trial, writer, out)
            gate.validate_rows(path, schedule)
            lines = path.read_text().splitlines(keepends=True)
            for invalid in (lines[:-1], lines + lines[-1:], lines[:1] + lines[1:3][::-1] + lines[3:],
                            [s.replace("head", "stale") for s in lines],
                            [s.replace("match", "dense") for s in lines]):
                path.write_text("".join(invalid))
                with self.assertRaises(ValueError):
                    gate.validate_rows(path, schedule)

    def test_fixed_count_balanced_order_and_all_rows_retained(self):
        row = dict.fromkeys(gate.FIELDS, 1)
        row["packets"] = 1024
        writer = unittest.mock.Mock()
        out = StringIO()
        with patch.object(gate, "sample", return_value=row) as sample:
            pairs = gate.collect_pairs({"0192": "A", "candidate": "B"},
                                       {"0192": "old", "candidate": "new"},
                                       "0192", "mixed", writer, out)
        self.assertEqual(len(pairs), gate.PAIRS)
        self.assertEqual(writer.writerow.call_count, gate.PAIRS * 2)
        self.assertEqual([c.args[0] for c in sample.call_args_list],
                         ["A", "B", "B", "A"] * (gate.PAIRS // 2))
        self.assertEqual([c.args[0]["trial"] for c in writer.writerow.call_args_list],
                         [n for n in range(1, gate.PAIRS + 1) for _ in range(2)])

    def test_block_rotation_keeps_all_references_pairs_and_orientations(self):
        refs = tuple(gate.BASES)
        schedule = list(gate.scene_schedule())
        self.assertEqual(len(refs) * gate.PAIRS, len(schedule))
        self.assertEqual(len(schedule), len(set(schedule)))
        for trial in range(1, gate.PAIRS + 1, 2):
            first = [ref for n, ref in schedule if n == trial]
            second = [ref for n, ref in schedule if n == trial + 1]
            self.assertEqual(set(refs), set(first))
            self.assertEqual(first, second)
            self.assertEqual(first[0], refs[((trial - 1) // 2) % len(refs)])
        row = dict.fromkeys(gate.FIELDS, 1)
        writer = unittest.mock.Mock()
        binaries = {ref: ref for ref in (*refs, "candidate")}
        with patch.object(gate, "sample", return_value=row):
            result = gate.collect_scene_pairs(binaries, binaries, "hot", writer, StringIO())
        self.assertEqual(set(refs), set(result))
        self.assertEqual(2 * len(schedule), writer.writerow.call_count)
        rows = [call.args[0] for call in writer.writerow.call_args_list]
        for ref in refs:
            self.assertEqual(gate.PAIRS, len(result[ref]))
            selected = [r for r in rows if r["baseline"] == ref]
            self.assertEqual([n for n in range(1, gate.PAIRS + 1) for _ in range(2)],
                             [r["trial"] for r in selected])
            self.assertEqual([ref, "candidate", "candidate", ref] * (gate.PAIRS // 2),
                             [r["version"] for r in selected])

    def test_interleaved_correctness_mismatch_remains_fatal(self):
        row = dict.fromkeys(gate.FIELDS, 1)
        binaries = {ref: ref for ref in (*gate.BASES, "candidate")}
        with patch.object(gate, "sample", side_effect=[row, dict(row, crc=2)]):
            with self.assertRaisesRegex(ValueError, "crc differs"):
                gate.collect_scene_pairs(binaries, binaries, "hot", unittest.mock.Mock(), StringIO())

    def test_correctness_mismatch_cannot_be_sampled_away(self):
        row = dict.fromkeys(gate.FIELDS, 1)
        with patch.object(gate, "sample", side_effect=[row, dict(row, crc=2)]):
            with self.assertRaisesRegex(ValueError, "crc differs"):
                gate.collect_pairs({"0192": "A", "candidate": "B"},
                                   {"0192": "old", "candidate": "new"},
                                   "0192", "mixed", unittest.mock.Mock(), StringIO())

    def test_twenty_pairs_still_reject_regression(self):
        a = dict.fromkeys(gate.LIMITS, 1000)
        b = dict(a, p99_ns=1051)
        with redirect_stdout(StringIO()):
            self.assertEqual(["p99_ns"], gate.compare([(a, b)] * gate.PAIRS))
            self.assertEqual(["p99_ns"], gate.compare(
                [(a, b)] * 11 + [(a, a)] * 9))
        with self.assertRaises(ValueError):
            gate.compare([(a, b)] * (gate.PAIRS - 1))

    def test_aa_is_separate_and_checks_exact_fields(self):
        row = dict.fromkeys(gate.FIELDS, 1)
        with patch.object(gate, "sample", return_value=row) as sample:
            with redirect_stdout(StringIO()) as output:
                gate.diagnose_aa("B", "mixed")
        self.assertEqual(sample.call_count, gate.AA_PAIRS * 2)
        self.assertIn("not a release gate", output.getvalue())
        with patch.object(gate, "sample", side_effect=[row, dict(row, crc=2)]):
            with self.assertRaisesRegex(ValueError, "A/A mixed"):
                gate.diagnose_aa("B", "mixed")


if __name__ == "__main__":
    unittest.main()
