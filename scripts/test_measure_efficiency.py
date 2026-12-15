import importlib.util
import json
import tempfile
import unittest
from datetime import datetime, timezone
from pathlib import Path

SPEC = importlib.util.spec_from_file_location("efficiency", Path(__file__).with_name("measure-efficiency.py"))
MODULE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MODULE)


def utc(seconds):
    return datetime.fromtimestamp(seconds, timezone.utc).isoformat().replace("+00:00", "Z")


class EfficiencyTest(unittest.TestCase):
    def setUp(self):
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.manifest = Path(scratch.name) / "record.json"
        self.data = {"kind": "synthetic", "sha": {"base": "a" * 40, "candidate": "b" * 40},
                     "max_gap_s": 10, "meter_uncertainty_pct": 1, "scenes": {}}
        now = 100
        for scene, seconds in (("static", 1800), ("full", 7200)):
            self.data["scenes"][scene] = []
            for index, arms in enumerate((("base", "candidate"), ("candidate", "base"), ("base", "candidate"))):
                pair = []
                for arm in arms:
                    trace = f"{scene}-{index}-{arm}.csv"
                    power = 10 if arm == "base" else 8
                    (self.manifest.parent / trace).write_text("utc,watts\n" + "".join(
                        f"{utc(t)},{power}\n" for t in range(now, now + seconds + 1, 10)), encoding="utf-8")
                    pair.append(dict(arm=arm, sha=self.data["sha"][arm], condition=scene,
                                     start=utc(now), end=utc(now + seconds), work=7000, trace=trace))
                    now += seconds + 20
                self.data["scenes"][scene].append(pair)

    def analyze(self):
        self.manifest.write_text(json.dumps(self.data), encoding="utf-8")
        return MODULE.analyze(self.manifest)

    def test_synthetic_never_returns_pass(self):
        scenes = self.analyze()["scenes"]
        self.assertAlmostEqual(scenes["full"]["median_savings_pct"], 20)
        self.assertIsNone(scenes["full"]["energy_threshold_met"])

    def test_gaps_and_nonchronological_samples(self):
        trace = self.manifest.parent / "test.csv"
        trace.write_text(f"utc,watts\n{utc(0)},0\n{utc(20)},20\n", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "meter gap"):
            MODULE.measure(trace, 5, 15, 5)
        self.assertAlmostEqual(MODULE.measure(trace, 5, 15, 20), 100 / 3600)

    def test_unmatched_work_or_conditions_rejected(self):
        self.data["scenes"]["full"][0][1]["work"] += 1
        with self.assertRaisesRegex(ValueError, "work counts"):
            self.analyze()
        self.data["scenes"]["full"][0][1]["work"] -= 1
        for run in self.data["scenes"]["full"][1]:
            run["condition"] = "different"
        with self.assertRaisesRegex(ValueError, "unmatched condition"):
            self.analyze()

    def test_non_exact_artifact_rejected(self):
        self.data["scenes"]["static"][0][0]["sha"] = "a" * 12
        with self.assertRaisesRegex(ValueError, "source SHA"):
            self.analyze()
