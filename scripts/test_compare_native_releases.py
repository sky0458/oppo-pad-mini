import importlib.util
import pathlib
import unittest
from contextlib import redirect_stdout
from io import StringIO

spec = importlib.util.spec_from_file_location("release_gate", pathlib.Path(__file__).with_name("compare-native-releases.py"))
gate = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gate)

class ReleaseGateTest(unittest.TestCase):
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

if __name__ == "__main__":
    unittest.main()
