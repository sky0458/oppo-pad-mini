"""Telemetry parser/aggregation negative and round-trip tests."""
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest

spec = importlib.util.spec_from_file_location(
    "analyze_performance", Path(__file__).with_name("analyze-performance.py"))
analysis = importlib.util.module_from_spec(spec)
spec.loader.exec_module(analysis)


def line(posts, time, generation=1, extra="", build="abcdef", epoch=2):
    return ("2026-12-08T12:00:00.000Z [INFO] [NATIVE_PLANE] @v1 "
            f"buildSha={build} runId=run-1 session=1 epoch={epoch} generation={generation} | "
            f"schemaVersion=1 sampledAtNs={time} surfacePosts={posts} "
            f"nativePresentation=256/1000/3000/4000 {extra}")


class PerformanceAnalyzerTest(unittest.TestCase):
    def test_round_trip_whitelist_and_scope(self):
        row = analysis.parse_line(line(10, 2_000_000_000,
                                       extra="transportEpoch=8 frameGeneration=9 password=secret javaCanonicalBytes=0"))
        self.assertEqual(row["identity"]["epoch"], "8")
        self.assertEqual(row["identity"]["generation"], "9")
        self.assertNotIn("secret", json.dumps(row))
        self.assertEqual(row, analysis.parse_line(json.dumps(row)))

    def test_median_rate_windows_and_quantiles_not_pooled(self):
        rows = [analysis.parse_line(line(n, i * 2_000_000_000))
                for i, n in enumerate([100, 180, 280, 340], 1)]
        group = analysis.report(rows)["groups"][0]
        self.assertEqual(3, group["surfacePostRateWindows"])
        self.assertEqual(40, group["surfacePostFpsMedian"])
        self.assertEqual(3000, group["reportedWindowQuantiles"]["nativePresentation"]["medianReportedValue"])
        self.assertEqual("UNKNOWN", analysis.report(rows)["actualPresentedFps"])

    def test_reset_gap_unknown_identity_and_mixed_generation(self):
        rows = [analysis.parse_line(line(n, t))
                for n, t in [(100, 1), (5, 2_000_000_001), (10, 20_000_000_001)]]
        rows.append(analysis.parse_line(line(20, 22_000_000_001, generation=2)))
        groups = analysis.report(rows)["groups"]
        self.assertEqual(2, len(groups))
        self.assertIn("COUNTER_RESET", groups[0]["flags"])
        self.assertIn("SAMPLE_GAP", groups[0]["flags"])
        self.assertIsNone(groups[0]["surfacePostFpsMedian"])
        old = analysis.parse_line("2026-01-01T00:00:00.000Z [INFO] [NATIVE_PLANE] surfacePosts=4")
        self.assertIn("UNKNOWN_IDENTITY", analysis.report([old])["groups"][0]["flags"])

    def test_invalid_and_unknown_data_not_zero(self):
        self.assertIsNone(analysis.parse_line('{"schemaVersion":2}'))
        self.assertIsNone(analysis.parse_line('{"schemaVersion":1,"category":[]}'))
        record = analysis.parse_line(line(2, 1, extra="leaseAcquire=0/-1/-1/-1 surfacePostFps=NaN"))
        self.assertNotIn("leaseAcquire", record["metrics"])
        self.assertNotIn("surfacePostFps", record["metrics"])
        self.assertIsNone(analysis.quantile_tuple("256/1/0/3"))
        self.assertIsNone(analysis.quantile_tuple("257/1/2/3"))

    def test_comparison_needs_matching_workload_and_complete_groups(self):
        rows = [analysis.parse_line(line(i * 80, i * 2_000_000_000)) for i in range(1, 7)]
        summary = analysis.report(rows)
        self.assertEqual("INSUFFICIENT_EVIDENCE", analysis.compare(summary, summary, None, None)["status"])
        self.assertEqual("INSUFFICIENT_EVIDENCE", analysis.compare(summary, summary, "A", "B")["status"])
        self.assertEqual("DESCRIPTIVE_ONLY", analysis.compare(summary, summary, "A", "A")["status"])
        self.assertEqual("INSUFFICIENT_EVIDENCE", analysis.compare(summary, analysis.report(rows, True), "A", "A")["status"])

    def test_retention_and_pending_lease_are_not_leak_claims(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "log.txt"
            path.write_text("Evicted Segments This Run: 2\n" +
                            line(10, 1, extra="finalReport=true outstandingLeaseCount=1") + "\n",
                            encoding="utf-8")
            records, rotated = analysis.read_file(path)
        summary = analysis.report(records, rotated)
        self.assertIn("ROTATION_OR_EVICTION_REPORTED", summary["flags"])
        self.assertIn("TERMINAL_LEASE_PENDING_NOT_PROOF_OF_LEAK", summary["groups"][0]["flags"])


if __name__ == "__main__":
    unittest.main()
