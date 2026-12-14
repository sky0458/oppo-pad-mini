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
    def test_provisional_stripe_observations_are_distinct_from_holds(self):
        legacy = analysis.parse_line(line(1, 1, extra="heldStripeUpdates=3 stripeTimeouts=2"))
        row = analysis.parse_line(line(1, 2, extra=("observedStripeUpdates=9 heldStripeUpdates=3 "
                                                  "completedStripeGroups=1 stripeTimeouts=2")))
        self.assertNotIn("observedStripeUpdates", legacy["metrics"])
        self.assertEqual(9, row["metrics"]["observedStripeUpdates"])
        self.assertEqual(3, row["metrics"]["heldStripeUpdates"])
        self.assertEqual(row, analysis.parse_line(json.dumps(row)))

    def test_profile_keeps_legacy_and_per_packet_kind_samples(self):
        extra = "coeffDecodeSamples=5 fullCoeffDecodeSamples=3 partialCoeffDecodeSamples=2 " \
                "fullDctRenderSampleMaxNs=111 partialDctRenderSampleNs=220"
        row = analysis.parse_line(line(1, 1, extra=extra).replace("[NATIVE_PLANE]", "[NATIVE_MVS_PROFILE]"))
        for field in extra.split():
            name, number = field.split("=")
            self.assertEqual(int(number), row["metrics"][name])
        self.assertEqual(row, analysis.parse_line(json.dumps(row)))

    def test_pool_competition_kept_as_geometry_snapshot_not_transport_delta(self):
        fields = dict(zip(analysis.POOL_GEOMETRY_SNAPSHOT, (2, 12, 8, 4, 12345, 321, 10, 2, 8, 2345, 432)))
        extra = " ".join(f"{key}={value}" for key, value in fields.items())
        row = analysis.parse_line(line(1, 1, extra=extra).replace("[NATIVE_PLANE]", "[NATIVE_MVS_PROFILE]"))
        for key, value in fields.items():
            self.assertEqual(row["metrics"][key], value)
            self.assertNotIn(key, analysis.COUNTERS)
        self.assertEqual(row, analysis.parse_line(json.dumps(row)))

    def test_large_full_uses_adjacent_valid_counts_and_keeps_legacy_coverage_unknown(self):
        def row(t, fields):
            extra = " ".join(f"{k}={v}" for k, v in zip(analysis.BLOCK_COUNTERS, fields))
            return analysis.parse_line(line(1, t * 1_000_000_000, extra=extra)
                                       .replace("[NATIVE_PLANE]", "[NATIVE_MVS_PROFILE]"))
        rows = [row(1, ()), row(2, (20, 10, 2, 1)), row(3, (120, 90, 62, 3)),
                row(4, (3, 2, 0, 1)), row(5, (4, 20, 0, 2)), row(15, (99, 30, 0, 5))]
        self.assertNotIn("blockEvidence", analysis.report(rows[:2])["groups"][0])
        data = analysis.report(rows)["groups"][0]["blockEvidence"]
        self.assertEqual(1, data["windows"])
        self.assertEqual(80, data["blockCoveragePercent"])
        self.assertEqual(60, data["mixedBlockTiles"])
        self.assertEqual(2, data["blockBatches"])

    def test_render_profile_and_cap_are_scoped_to_stable_gpu_windows(self):
        def row(t, profile, fps=60):
            return analysis.parse_line(line(0, t * 1_000_000_000, extra=(
                f"renderProfile={profile} presentationLimitFps={fps} outputRevision=2 "
                f"gpuUploadChunks={t} gpuComputeChunks={t} gpuComputeFixedDraws={t} gpuTransferChunks=0 "
                f"gpuRecordCacheHits=0 gpuRecordCacheBuilds=0 gpuAcceptedSubmissions={t} gpuRejectedLeases=0")))
        rows = [row(1, "ORIGINAL"), row(2, "SMOOTH"), row(3, "SMOOTH"), row(4, "SMOOTH", 30)]
        self.assertEqual(rows[2], analysis.parse_line(json.dumps(rows[2])))
        self.assertNotIn("renderProfile", row(5, "untrusted")["metrics"])
        evidence = analysis.report(rows)["groups"][0]["gpuRouteEvidence"]
        self.assertEqual(2, evidence["excluded"]["renderSettingsChange"])
        route, = evidence["routes"]
        self.assertEqual(("SMOOTH", 60, 1), (route["renderProfile"], route["presentationLimitFps"], route["windows"]))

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
        rows = [analysis.parse_line(line(i * 80, i * 2_000_000_000, extra="lastPostOutputRevision=1"))
                for i in range(1, 7)]
        summary = analysis.report(rows)
        self.assertEqual("INSUFFICIENT_EVIDENCE", analysis.compare(summary, summary, None, None)["status"])
        self.assertEqual("INSUFFICIENT_EVIDENCE", analysis.compare(summary, summary, "A", "B")["status"])
        self.assertEqual("DESCRIPTIVE_ONLY", analysis.compare(summary, summary, "A", "A")["status"])
        self.assertEqual("INSUFFICIENT_EVIDENCE", analysis.compare(summary, analysis.report(rows, True), "A", "A")["status"])

    def test_comparison_rejects_missing_time_and_unknown_or_mixed_output_revision(self):
        rows = [analysis.parse_line(line(i * 80, i * 2_000_000_000, extra="lastPostOutputRevision=1"))
                for i in range(1, 9)]
        baseline = analysis.report(rows)
        for field, value, flag in (
                ("sampledAtNs", None, "MISSING_MONOTONIC_SAMPLE_TIME"),
                ("lastPostOutputRevision", None, "OUTPUT_REVISION_UNKNOWN"),
                ("lastPostOutputRevision", 0, "OUTPUT_REVISION_UNKNOWN"),
                ("lastPostOutputRevision", 2, "MIXED_OUTPUT_REVISIONS")):
            modified = [dict(row, metrics=dict(row["metrics"])) for row in rows]
            if value is None:
                del modified[0]["metrics"][field]
            else:
                modified[0]["metrics"][field] = value
            summary = analysis.report(modified)
            self.assertGreaterEqual(summary["groups"][0]["surfacePostRateWindows"], 5)
            self.assertIn(flag, summary["groups"][0]["flags"])
            self.assertEqual("INSUFFICIENT_EVIDENCE", analysis.compare(summary, baseline, "A", "A")["status"])
        # Revision numbers are local to an export, not cross-device identifiers.
        other = [dict(row, metrics=dict(row["metrics"], lastPostOutputRevision=7)) for row in rows]
        self.assertEqual("DESCRIPTIVE_ONLY", analysis.compare(analysis.report(other), baseline, "A", "A")["status"])

    def test_sampled_rate_rejects_overlong_or_zero_report_windows(self):
        rows = [analysis.parse_line(line(i, i * 2_000_000_000,
                                        extra=f"surfacePostFps={fps} rateWindowNs={window}"))
                for i, (fps, window) in enumerate([(100, 0), (99, 6_000_000_001), (55, 2_000_000_000)], 1)]
        group = analysis.report(rows)["groups"][0]
        self.assertEqual(1, group["sampledPostRateReports"])
        self.assertEqual(55, group["sampledPostFpsMedian"])

    def test_sparse_soak_does_not_claim_continuous_performance(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "soak.txt"
            path.write_text("Capture Status: state=COMPLETE elapsedMs=7200000 requestedMs=7200000 "
                            "mode=SOAK sampleIntervalMs=120000 filteredRecords=500 "
                            "eventOmittedRecords=2 appWideDroppedSinceStart=0\n" +
                            "\n".join(line(i * 6000, i * 120_000_000_000,
                                           extra="surfacePostFps=55 rateWindowNs=2000000000")
                                      for i in range(1, 7)), encoding="utf-8")
            rows, rotated, capture = analysis.read_capture(path)
        summary = analysis.report(rows, rotated, capture)
        self.assertIn("SPARSE_SOAK_NOT_CONTINUOUS", summary["flags"])
        self.assertIn("SOAK_EVENT_OMISSIONS", summary["flags"])
        self.assertEqual("NOT_ESTABLISHED", summary["deviceAcceptance"])
        g = summary["groups"][0]
        self.assertEqual(0, g["surfacePostRateWindows"])
        self.assertEqual(55, g["sampledPostFpsMedian"])
        self.assertEqual(4000, g["reportedWindowP99"]["nativePresentation"]["maxReportedUs"])
        self.assertEqual("INSUFFICIENT_EVIDENCE", analysis.compare(summary, summary, "A", "A")["status"])

    def test_soak_phase_windows_are_relative_sparse_and_require_three_reports(self):
        minute = 60_000_000_000
        rows = [analysis.parse_line(line(i * 100, (m + 100) * minute,
                extra=f"surfacePostFps={fps} rateWindowNs=2000000000 lastPostOutputRevision={revision}"))
                for i, (m, fps, revision) in enumerate(
                    [(0, 99, 1), (2, 55, 1), (4, 57, 1), (6, 56, 1),
                     (25, 99, 1), (27, 51, 1), (29, 49, 1), (31, 50, 2),
                     (57, 40, 2), (59, 42, 2)])]
        phase = analysis.report(rows, capture={"mode": "SOAK"})["groups"][0]["sampledSoakPhases"]
        self.assertEqual("firstRetainedMonotonicSample", phase["origin"])
        self.assertEqual(56, phase["phases"]["early"]["medianPostFps"])
        self.assertEqual(50, phase["phases"]["minute30"]["medianPostFps"])
        self.assertIsNone(phase["phases"]["minute30"]["outputRevision"])
        self.assertIsNone(phase["phases"]["minute60"]["medianPostFps"])
        self.assertEqual(0, phase["phases"]["minute120"]["reports"])
        reset = rows + [analysis.parse_line(line(0, 200 * minute))]
        self.assertEqual("INELIGIBLE_IDENTITY_OR_RESET",
                         analysis.report(reset, capture={"mode": "SOAK"})["groups"][0]["sampledSoakPhases"]["status"])

    def test_feedback_schema_groups_never_pool_legacy_and_per_kind(self):
        prefix = ("2026-12-08T12:00:00.000Z [INFO] [INPUT_FEEDBACK] @v1 "
                  "buildSha=abc runId=r session=1 epoch=2 generation=1 | ")
        rows = [analysis.parse_line(prefix + "inputProxyKEYPostP95Ms=90"),
                analysis.parse_line(prefix + "inputFeedbackSchema=2 inputProxyKEYPostP95Ms=20")]
        result = analysis.report(rows)
        self.assertIn("MIXED_INPUT_FEEDBACK_SCHEMAS", result["flags"])
        groups = {g["inputFeedbackSchema"]: g for g in result["groups"]}
        self.assertEqual(90, groups["UNKNOWN"]["reportedWindowQuantiles"]["inputProxyKEYPostP95Ms"]["medianReportedValue"])
        self.assertEqual(20, groups[2]["reportedWindowQuantiles"]["inputProxyKEYPostP95Ms"]["medianReportedValue"])

    def test_budget_flags_and_partial_capture_are_explicit(self):
        rows = [analysis.parse_line(line(1, 1, extra="nativePeakBytes=167772161 peakCodecStateBytes=67108865 "
                                                   "ordinaryUiNativePreparationCalls=1")),
                analysis.parse_line(line(2, 2_000_000_001))]
        summary = analysis.report(rows, capture={"state": "COMPLETE", "elapsedMs": 1000, "requestedMs": 30000})
        self.assertIn("CAPTURE_INCOMPLETE", summary["flags"])
        flags = summary["groups"][0]["flags"]
        self.assertIn("NATIVE_PIXEL_BUDGET_EXCEEDED", flags)
        self.assertIn("CODEC_BUDGET_EXCEEDED", flags)
        self.assertIn("ORDINARY_UI_PREPARATION_OBSERVED_REQUIRES_CONTEXT", flags)
        self.assertEqual("NOT_ESTABLISHED", summary["deviceAcceptance"])

    def test_wide_budget_evidence_cannot_raise_a_different_owners_limit(self):
        wide = ("gpuImageAllocationBytes=33316864 gpuStagingAllocationBytes=33554432 "
                "gpuAppAllocationBytes=66871296 gpuStagingCapacityBytes=33553408 "
                "gpuAppBudgetLimitBytes=79691776 gpuCombinedLimitBytes=247463936")
        rows = [analysis.parse_line(line(1, 1, extra=wide))]
        self.assertNotIn("GPU_APP_BUDGET_EXCEEDED", analysis.report(rows)["groups"][0]["flags"])
        rows.append(analysis.parse_line(line(2, 2, extra=wide.replace("33553408", "16776192"))))
        self.assertIn("GPU_APP_BUDGET_EXCEEDED", analysis.report(rows)["groups"][0]["flags"])

    def test_configured_target_and_sampled_limit_are_independent(self):
        prefix = ("2026-12-08T12:00:00.000Z [DEBUG] [FRAME_PERFORMANCE] @v1 "
                  "buildSha=abc runId=r session=1 epoch=2 generation=1 | ")
        row = analysis.parse_line(prefix + "configuredPresentationFixedFps=0 "
                                  "configuredPresentationMaximumFps=0 configuredPresentationAutoCapFps=60 "
                                  "presentationTargetFps=45 sampledEffectivePresentationLimitFps=30")
        metrics = row["metrics"]
        self.assertEqual(0, metrics["configuredPresentationFixedFps"])
        self.assertEqual(0, metrics["configuredPresentationMaximumFps"])
        self.assertEqual(60, metrics["configuredPresentationAutoCapFps"])
        self.assertEqual(45, metrics["presentationTargetFps"])
        self.assertEqual(30, metrics["sampledEffectivePresentationLimitFps"])
        old = analysis.parse_line(prefix + "liveHeapBytes=123")
        group = analysis.report([row, old])["groups"][0]
        self.assertNotIn("sampledEffectivePresentationLimitFps", group["lastReport"])
        self.assertEqual("UNKNOWN", analysis.report([row])["actualPresentedFps"])

    def test_presenter_cpu_requires_complete_consistent_sample(self):
        prefix = ("2026-12-08T12:00:00.000Z [DEBUG] [PRESENTER_CPU] @v1 "
                  "buildSha=abc runId=r session=1 epoch=2 generation=1 | ")
        row = analysis.parse_line(prefix + "sampledAtNs=10 sampledPostCpuNs=3 "
                                  "sampledPostWallNs=8 sampledPostOffCpuNs=5")
        self.assertIsNotNone(row)
        self.assertEqual(row, analysis.parse_line(json.dumps(row)))
        evidence = analysis.report([row])["groups"][0]["sampledPostCpuEvidence"]
        self.assertEqual(3, evidence["medianCpuNs"])
        self.assertEqual(5, evidence["medianOffCpuNs"])
        self.assertIsNone(analysis.parse_line(prefix + "sampledPostCpuNs=9 "
                                             "sampledPostWallNs=8 sampledPostOffCpuNs=0"))
        self.assertIsNone(analysis.parse_line(prefix + "sampledPostCpuNs=3"))
        self.assertIsNone(analysis.parse_line(prefix + "sampledPostCpuNs=0 "
                                             "sampledPostWallNs=0 sampledPostOffCpuNs=0"))

    def test_device_telemetry_fields_are_whitelisted(self):
        row = analysis.parse_line("2026-12-08T12:00:00.000Z [DEBUG] [FRAME_PERFORMANCE] @v1 "
                                  "buildSha=abc runId=r session=1 epoch=2 generation=1 | "
                                  "FramePerformance[liveHeapBytes=123, heapBudgetBytes=456] "
                                  "deviceSampleNs=1000 thermalStatus=2 processCpuMs=100 secret=abc")
        self.assertEqual(123, row["metrics"]["liveHeapBytes"])
        self.assertEqual(456, row["metrics"]["heapBudgetBytes"])
        self.assertEqual(2, row["metrics"]["thermalStatus"])
        self.assertNotIn("secret", row["metrics"])

    def test_gpu_telemetry_and_cpu_comparison_remain_separate(self):
        rows = [analysis.parse_line(line(i * 80, i * 2_000_000_000,
                extra=f"lastPostOutputRevision=1 rateWindowNs=2000000000 gpuAcceptedSubmissions={i * 12} "
                      "gpuAcceptedSubmitFps=6 gpuRecordThreadCpu=256/1000/2000/3000 "
                      "gpuUploadNativeRecordHost=256/10000/149000/160000 gpuAppAllocationBytes=58720257"))
                for i in range(1, 7)]
        result = analysis.report(rows)
        group = result["groups"][0]
        self.assertEqual(6, group["sampledGpuSubmitFpsMedian"])
        self.assertEqual(6, group["sampledGpuSubmitRateReports"])
        self.assertEqual(149000, group["reportedWindowQuantiles"]["gpuUploadNativeRecordHost"]["medianReportedValue"])
        self.assertEqual(2000, group["reportedWindowQuantiles"]["gpuRecordThreadCpu"]["medianReportedValue"])
        self.assertIn("GPU_APP_BUDGET_EXCEEDED", group["flags"])
        self.assertEqual("UNKNOWN", result["actualPresentedFps"])
        self.assertEqual("INSUFFICIENT_EVIDENCE", analysis.compare(result, result, "A", "A")["status"])
        self.assertEqual(rows[0], analysis.parse_line(json.dumps(rows[0])))

    def test_cadence_fields_preserve_units_and_exclude_empty_buckets(self):
        row = analysis.parse_line(line(0, 1, extra="gpuCadenceRevision=7 gpuCadenceGeneration=1 "
              "gpuAcceptedInterval=256/14567/16667/18789 gpuComputeFillUnder4MiB=0/-1/-1/-1 "
              "gpuComputeFill16To32MiB=2/1200/2700/2700"))
        self.assertEqual(7, row["metrics"]["gpuCadenceRevision"])
        self.assertNotIn("gpuComputeFillUnder4MiB", row["metrics"])
        group = analysis.report([row])["groups"][0]
        self.assertEqual(18789, group["reportedWindowP99"]["gpuAcceptedInterval"]["maxReportedUs"])
        self.assertEqual(2700, group["reportedWindowQuantiles"]["gpuComputeFill16To32MiB"]["medianReportedValue"])

    def test_fullscreen_cuts_keep_unknown_gaps_distinct_from_zero(self):
        header = ("Capture Scene: sampledAtNs=1 scene=FULLSCREEN_CUTS\n"
                  "2026-12-12T12:00:00Z [INFO] [NATIVE_SOAK] @v1 "
                  "buildSha=abc runId=r session=1 epoch=2 generation=1 | schemaVersion=1 "
                  "visibleAtEnd=true observedIdentityOrVisibilityChanges=0 outputRevision=7 "
                  "gpuSoak=transport elapsedNs=1000000000 gpuSubmitsDelta=50 sampledAtNs=2000000000 ")
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "cuts"
            for extra, expected in [("", None), ("gpuIntervalsDelta=50 gpuOver50msDelta=0", 0),
                                    ("gpuIntervalsDelta=50 gpuOver50msDelta=2", 4),
                                    ("gpuIntervalsDelta=50 gpuOver50msDelta=51", None)]:
                path.write_text(header + extra + "\n")
                row = next(analysis.gpu_windows([path]))
                self.assertEqual("FULLSCREEN_CUTS", row["scene"])
                self.assertEqual(expected, row["gpuOver50msPercent"])

    def test_scene_windows_merge_exact_duplicates_but_never_infer_player_state(self):
        prefix = ("2026-12-12T12:00:00Z [INFO] [NATIVE_SOAK] @v1 "
                  "buildSha=abc runId=r session=1 epoch=2 generation=1 | schemaVersion=1 "
                  "visibleAtEnd=true observedIdentityOrVisibilityChanges=0 outputRevision=7 "
                  "gpuSoak=transport elapsedNs=1000000000 gpuSubmitsDelta=59 sampledAtNs=")
        samples = "\n".join(prefix + str(i * 10**9) for i in range(1, 5))
        marks = ("Capture Scene: sampledAtNs=1000000000 scene=WINDOWED_VIDEO\n"
                 "Capture Scene: sampledAtNs=2500000000 scene=FULLSCREEN_VIDEO\n")
        with tempfile.TemporaryDirectory() as temp:
            old, new = Path(temp) / "old", Path(temp) / "new"
            old.write_text(samples)
            new.write_text(marks + samples)
            rows = list(analysis.gpu_windows([new, old]))
            self.assertEqual(rows, list(analysis.gpu_windows([old, new])))
            self.assertEqual(["UNLABELLED", "WINDOWED_VIDEO", "TRANSITION", "FULLSCREEN_VIDEO"],
                             [row["scene"] for row in rows])
            self.assertEqual([59, 59, None, 59], [row["gpuAcceptedPerSecond"] for row in rows])
            new.write_text(samples.replace("Delta=59", "Delta=1"))
            with self.assertRaises(ValueError):
                list(analysis.gpu_windows([old, new]))
            new.write_text(marks.replace("WINDOWED_VIDEO", "UNKNOWN_VALUE"))
            with self.assertRaises(ValueError):
                analysis.read_capture(new)

    def test_soak_windows_reject_overlap_visibility_and_missing_gpu_evidence(self):
        prefix = ("2026-12-12T12:00:00Z [INFO] [NATIVE_SOAK] @v1 "
                  "buildSha=abc runId=r session=1 epoch=2 generation=1 | schemaVersion=1 ")
        def row(now, extra):
            return analysis.parse_line(prefix + f"sampledAtNs={now} elapsedNs=30000000000 "
                                       "outputRevision=1 surfacePostsDelta=0 " + extra)
        stable = "visibleAtEnd=true observedIdentityOrVisibilityChanges=0 "
        rows = [row(30_000_000_000, stable + "gpuSoak=transport gpuSubmitsDelta=180"),
                row(31_000_000_000, stable + "gpuSoak=transport gpuSubmitsDelta=3000"),
                row(60_000_000_000, "visibleAtEnd=false observedIdentityOrVisibilityChanges=1 gpuSoak=transport gpuSubmitsDelta=1"),
                row(90_000_000_000, stable + "gpuSoak=unavailable"),
                row(120_000_000_000, stable + "gpuSoak=transport gpuSubmitsDelta=240")]
        group = analysis.report(rows)["groups"][0]
        evidence = group["soakWindows"]
        self.assertEqual(3, evidence["eligibleVisibleWindows"])
        self.assertEqual(1, evidence["overlapRejectedWindows"])
        self.assertEqual(2, evidence["gpuSubmitWindows"])
        self.assertEqual(7, evidence["gpuSubmitFpsMedian"])
        self.assertEqual(0, evidence["cpuPostFpsMedian"])
        self.assertEqual(rows[0], analysis.parse_line(json.dumps(rows[0])))
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "soak.txt"
            path.write_text("Capture Status: state=COMPLETE elapsedMs=7200000 requestedMs=7200000 "
                            "mode=SOAK summaryOmittedRecords=1\n", encoding="utf-8")
            records, rotated, capture = analysis.read_capture(path)
        self.assertTrue(rotated)
        self.assertIn("SOAK_SUMMARY_OMISSIONS", analysis.report(records, rotated, capture)["flags"])

    def test_soak_cadence_uses_window_length_and_separates_output_revisions(self):
        prefix = ("2026-12-12T12:00:00Z [INFO] [NATIVE_SOAK] @v1 "
                  "buildSha=abc runId=r session=1 epoch=2 generation=1 | schemaVersion=1 ")
        def row(now, revision, cpu, gpu):
            return analysis.parse_line(prefix + f"sampledAtNs={now} elapsedNs=30000000000 "
                                       f"outputRevision={revision} surfacePostsDelta={cpu} gpuSubmitsDelta={gpu} "
                                       "visibleAtEnd=true observedIdentityOrVisibilityChanges=0 gpuSoak=transport")
        rows = [row(30_000_000_000, 1, 0, 180), row(60_000_000_000, 1, 0, 240),
                row(90_000_000_000, 2, 1500, 0)]
        group = analysis.report(rows)["groups"][0]
        self.assertNotIn("SAMPLE_GAP", group["flags"])
        self.assertEqual(0, group["sampleGaps"])
        revisions = group["soakWindows"]["byOutputRevision"]
        self.assertEqual(7, revisions["1"]["gpuSubmitFpsMedian"])
        self.assertEqual(50, revisions["2"]["cpuPostFpsMedian"])
        self.assertEqual(0, revisions["2"]["gpuSubmitFpsMedian"])
        gap = analysis.report(rows + [row(150_000_000_000, 2, 1500, 0)])["groups"][0]
        self.assertEqual(1, gap["sampleGaps"])
        self.assertIn("SAMPLE_GAP", gap["flags"])

    def test_soak_weights_by_elapsed_time_and_excludes_unobserved_gpu_windows(self):
        prefix = ("2026-12-12T12:00:00Z [INFO] [NATIVE_SOAK] @v1 "
                  "buildSha=abc runId=r session=1 epoch=2 generation=1 | schemaVersion=1 "
                  "outputRevision=3 visibleAtEnd=true observedIdentityOrVisibilityChanges=0 ")
        rows = [analysis.parse_line(prefix + "sampledAtNs=30000000000 elapsedNs=30000000000 "
                                    "gpuSoak=transport gpuSubmitsDelta=1200"),
                analysis.parse_line(prefix + "sampledAtNs=40000000000 elapsedNs=10000000000 "
                                    "gpuSoak=transport gpuSubmitsDelta=600"),
                analysis.parse_line(prefix + "sampledAtNs=50000000000 elapsedNs=10000000000 gpuSoak=unavailable")]
        revision = analysis.soak_window_evidence(rows)["byOutputRevision"]["3"]
        self.assertEqual(50, revision["gpuSubmitFpsMedian"])
        self.assertEqual(45, revision["weightedGpuSubmitFps"])
        self.assertEqual(1800, revision["gpuSubmits"])
        self.assertEqual(40_000_000_000, revision["gpuElapsedNs"])

    def test_gpu_rate_or_soak_evidence_blocks_cpu_only_comparison(self):
        rows = [analysis.parse_line(line(i * 80, i * 2_000_000_000, extra="lastPostOutputRevision=1"))
                for i in range(1, 7)]
        baseline = analysis.report(rows)
        gpu = [dict(row, metrics=dict(row["metrics"], gpuAcceptedSubmitFps=6)) for row in rows]
        self.assertEqual("INSUFFICIENT_EVIDENCE", analysis.compare(analysis.report(gpu), baseline, "A", "A")["status"])
        soak = analysis.parse_line("2026-12-12T12:00:00Z [INFO] [NATIVE_SOAK] @v1 "
                                   "buildSha=abcdef runId=run-1 session=1 epoch=2 generation=1 | "
                                   "schemaVersion=1 gpuSoak=transport gpuSubmitsDelta=60")
        self.assertEqual("INSUFFICIENT_EVIDENCE",
                         analysis.compare(analysis.report(rows + [soak]), baseline, "A", "A")["status"])

    def test_gpu_replay_proxy_uses_weighted_nonoverlapping_deltas(self):
        def row(t, chunks, hits, builds):
            return analysis.parse_line(line(0, t, extra=f"gpuUploadChunks={chunks} "
                f"gpuRecordCacheHits={hits} gpuRecordCacheBuilds={builds}"))
        rows = [row(1, 100, 40, 10), row(2, 120, 50, 12),
                row(2, 120, 50, 12), row(3, 150, 80, 12),
                row(2, 120, 50, 12), row(4, 150, 80, 12)]
        evidence = analysis.report(rows)["groups"][0]["gpuReplayEvidence"]
        self.assertEqual(2, evidence["eligibleWindows"])
        self.assertEqual(2, evidence["nonMonotonicReports"])
        self.assertEqual(1, evidence["idleWindows"])
        self.assertEqual(50, evidence["reportedProofChunks"])
        self.assertEqual(40, evidence["reportedCacheHits"])
        self.assertEqual(0.8, evidence["hitsPerReportedProofChunk"])
        self.assertEqual(0.04, evidence["buildsPerReportedProofChunk"])

    def test_gpu_replay_proxy_rejects_missing_reset_race_and_gap(self):
        def row(t, extra):
            return analysis.parse_line(line(0, t, extra=extra))
        rows = [row(1, "gpuUploadChunks=100 gpuRecordCacheHits=40 gpuRecordCacheBuilds=10"),
                row(2, "gpuUploadChunks=101 gpuRecordCacheHits=42 gpuRecordCacheBuilds=10"),
                row(3, "gpuUploadChunks=1 gpuRecordCacheHits=0 gpuRecordCacheBuilds=0"),
                row(4, "gpuUploadChunks=2"),
                row(5, "gpuUploadChunks=3 gpuRecordCacheHits=1 gpuRecordCacheBuilds=0"),
                row(8_000_000_005, "gpuUploadChunks=30 gpuRecordCacheHits=20 gpuRecordCacheBuilds=1")]
        evidence = analysis.report(rows)["groups"][0]["gpuReplayEvidence"]
        self.assertEqual(0, evidence["eligibleWindows"])
        self.assertEqual(2, evidence["inconsistentWindows"])
        self.assertEqual(2, evidence["missingWindows"])
        self.assertEqual(1, evidence["gapWindows"])
        self.assertIsNone(evidence["hitsPerReportedProofChunk"])
        self.assertIsNone(evidence["buildsPerReportedProofChunk"])
        legacy = analysis.report([row(1, ""), row(2, "")])["groups"][0]["gpuReplayEvidence"]
        self.assertIsNone(legacy["hitsPerReportedProofChunk"])
        self.assertEqual(1, legacy["missingWindows"])

    def test_unified_requires_zero_upload_exact_proofs_and_one_physical_charge(self):
        def row(i, proofs, byte_count=0):
            return analysis.parse_line(line(0, i * 1_000_000_000, extra=(
                "outputRevision=7 gpuUploadChunks=0 gpuComputeChunks=0 gpuComputeFixedDraws=0 "
                "gpuTransferChunks=0 gpuRecordCacheHits=0 gpuRecordCacheBuilds=0 "
                "gpuRejectedLeases=0 gpuStagingCapacityBytes=0 gpuExclusiveBytes=0 "
                "gpuCanonicalPhysicalBytes=100356096 gpuSharedAccessibleBytes=100356096 uvppCpuAccessibleBytes=100356096 "
                "gpuCombinedLimitBytes=167772160 nativeReservedBytes=125829120 "
                "uvppTablePublishHost=5/30/40/60 uvppGraphicsDevice=5/123/200/300 "
                f"gpuAcceptedSubmissions={i * 4} uvppDirectProofs={proofs} gpuAcceptedUploadBytes={byte_count}")))
        rows = [row(1, 4), row(2, 8), row(3, 8), row(4, 12, 64)]
        metrics = rows[0]["metrics"]
        self.assertFalse(analysis.gpu_budget_exceeded(metrics))
        for bad in ({"gpuExclusiveBytes": 4}, {"gpuSharedAccessibleBytes": 44},
                    {"gpuStagingAllocationBytes": 32}, {"nativeReservedBytes": 100}):
            self.assertTrue(analysis.gpu_budget_exceeded({**metrics, **bad}))
        self.assertEqual(200, metrics["uvppGraphicsDevice"][2])
        evidence = analysis.report(rows)["groups"][0]["gpuRouteEvidence"]
        self.assertEqual(2, evidence["excluded"]["mixedOrUnconfirmed"])
        self.assertEqual(1, len(evidence["routes"]))
        route = evidence["routes"][0]
        self.assertEqual("DIRECT_SSBO", route["route"])
        self.assertEqual(0, route["stagingCapacityBytes"])
        self.assertEqual(0, route["chunksPerAcceptedSubmit"])
        self.assertEqual(4, route["submits"])

    def test_compute_damage_uses_its_own_proofs_and_separates_admitted_payloads(self):
        def row(i, cap, source, waits):
            return analysis.parse_line(line(0, i * 2_000_000_000, extra=(
                f"outputRevision=3 gpuUploadChunks={i * 6} gpuComputeChunks={i * 6} "
                f"gpuComputeFixedDraws={i * 4} gpuTransferChunks=0 gpuRecordCacheHits=0 gpuRecordCacheBuilds=0 "
                f"gpuAcceptedSubmissions={i * 4} gpuRejectedLeases=0 gpuStagingCapacityBytes={cap} "
                f"gpuDamageProofs={i * 3} gpuDamageSourceBytes={source} gpuDamagePlannedBytes={i * 100} "
                f"gpuDamageBoundingBytes={i * 120} gpuDamageRegions={i * 5} "
                f"gpuPreviousPolls={waits} gpuPreviousWakeNs={i * 1000} gpuPreviousWakeGap=1/1/1/1 "
                "gpuStandalonePolls=0 gpuStandaloneWakeNs=0 gpuWsiPolls=0 gpuWsiWakeNs=0")))
        rows = [row(1, 16776192, 80, 1), row(2, 16776192, 160, 2),
                row(3, 33553408, 240, 3), row(4, 33553408, 320, 4),
                row(5, 33553408, 460, 3), row(6, 33553408, 0, 3)]
        evidence = analysis.report(rows)["groups"][0]["gpuRouteEvidence"]
        self.assertEqual(1, evidence["excluded"]["stagingChange"])
        small, wide = evidence["routes"]
        self.assertEqual(1.5, small["chunksPerAcceptedSubmit"])
        self.assertEqual(33553408, wide["stagingCapacityBytes"])
        self.assertEqual(1, wide["damage"]["windows"])
        self.assertEqual(2, wide["damage"]["inconsistent"])
        self.assertEqual(0.2, wide["damage"]["extraFractionOfPlan"])
        self.assertAlmostEqual(100 / 3, wide["damage"]["plannedBytesPerProof"])
        self.assertEqual(1000, wide["waits"]["gpuPreviousWakeNs"])
        self.assertEqual(2, wide["waits"]["inconsistent"])
        self.assertEqual(rows[0], analysis.parse_line(json.dumps(rows[0])))

    def test_gpu_route_proof_requires_same_revision_and_excludes_mixed_or_racing_windows(self):
        def row(t, revision, chunks, compute, fixed, hits, builds, submits, failures=0, transfer=None):
            if transfer is None:
                transfer = chunks - compute
            return analysis.parse_line(line(0, t * 2_000_000_000, extra=(
                f"outputRevision={revision} gpuUploadChunks={chunks} gpuComputeChunks={compute} "
                f"gpuComputeFixedDraws={fixed} gpuTransferChunks={transfer} gpuRecordCacheHits={hits} gpuRecordCacheBuilds={builds} "
                f"gpuAcceptedSubmissions={submits} gpuRejectedLeases={failures}")))
        rows = [row(1, 1, 10, 0, 0, 1, 1, 5),
                row(2, 1, 30, 0, 0, 11, 1, 15),
                row(3, 2, 30, 0, 0, 11, 1, 15),
                row(4, 2, 50, 20, 10, 11, 1, 25),
                row(5, 2, 70, 40, 20, 11, 1, 35),
                row(6, 2, 90, 50, 25, 11, 1, 45),
                row(7, 2, 91, 53, 26, 11, 1, 46, transfer=40),
                row(8, 2, 101, 63, 31, 11, 1, 51, 1, transfer=40)]
        evidence = analysis.report(rows)["groups"][0]["gpuRouteEvidence"]
        transfer, compute = evidence["routes"]
        self.assertEqual("TRANSFER", transfer["route"])
        self.assertEqual(0.5, transfer["transferCacheHitProxy"])
        self.assertEqual("COMPUTE", compute["route"])
        self.assertEqual(2, compute["windows"])
        self.assertEqual(5, compute["weightedAcceptedSubmitFps"])
        self.assertIsNone(compute["transferCacheHitProxy"])
        self.assertEqual({"revision": 1, "mixedOrUnconfirmed": 1, "inconsistent": 1, "leaseRejected": 1},
                         evidence["excluded"])
        legacy = [analysis.parse_line(line(0, i, extra="outputRevision=1 gpuUploadChunks=1"))
                  for i in (1, 2)]
        self.assertEqual([], analysis.report(legacy)["groups"][0]["gpuRouteEvidence"]["routes"])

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
