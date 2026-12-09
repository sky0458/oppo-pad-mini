#!/usr/bin/env python3
"""Analyze retained VNC telemetry without treating overlapping quantiles as raw samples."""
import argparse
import csv
import json
import math
import re
import statistics
import sys
from collections import defaultdict
from pathlib import Path

SCHEMA = 1
CATEGORIES = {"NATIVE_PLANE", "NATIVE_MVS", "NATIVE_MVS_PROFILE", "INPUT_PERFORMANCE", "INPUT_ACTIVITY", "INPUT_FEEDBACK"}
IDENTITY = ("buildSha", "runId", "session", "epoch", "generation")
ENVELOPE = re.compile(r"^(?:\[LEGACY\] )?(\S+) \[(?:DEBUG|INFO|WARN|ERROR)\] \[([A-Z_]+)\] (.*)$")
KV = re.compile(r"(?:^|\s)([A-Za-z][A-Za-z0-9_]*)=([^\s]+)")
NUMBER = re.compile(r"-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?")
SAFE_ID = re.compile(r"[A-Za-z0-9_.:-]{1,128}")
COUNTERS = (
    "surfacePosts", "surfaceUploadBytes", "surfaceFailures", "surfaceUnchanged",
    "nativeLeaseAcquired", "nativeLeaseApplied", "nativeLeaseFailed", "nativeLeaseRejected",
    "nativeWorkerRoutes", "uiNativePreparationCalls", "ordinaryUiNativePreparationCalls",
    "nativeCommittedVersions", "nativeAbortedUpdates", "nativeTransactions", "legacyCaptureAttempts",
    "surfaceRequestedDamagePixels", "surfaceExpandedDamagePixels", "nativeMvsPackets",
    "packetAttempts", "nativePayloadBytes", "completedWireBytes", "decodeFailures",
    "invalidCacheRefs", "decodedTiles", "changedTiles", "dctTiles", "fullUpdates", "partialUpdates",
    "quantUpdates", "cacheRefs", "renderCacheHits", "renderCacheMisses",
    "storeWrittenBytes", "storeCowBytes", "storeChangedBlocks", "profileEligiblePackets",
    "profileSelectedTiles", "profileSelectedPackets",
) + tuple(stage + suffix for stage in ("fullPacket", "partialPacket", "quantPacket", "invalidPacket",
    "coeffDecode", "dctRender", "cacheLoad", "cacheInsert", "storeWrite", "storeCopy")
    for suffix in ("Samples", "SampleNs", "SampleMaxNs"))
GAUGES = (
    "javaCanonicalBytes", "nativeReservedBytes", "nativePeakBytes", "surfacePeakLockedBufferBytes",
    "outstandingLeaseCount", "peakOutstandingLeaseCount", "codecStateBytes", "peakCodecStateBytes",
    "baselineSlabs", "baselineSlabBytes", "cacheSlots", "quantGeneration", "lastPostOutputRevision",
    "pendingWheel", "surfaceExpansionRatio", "surfacePostFps", "logicalAckFps",
    "profileEnabled", "profilePacketStride", "profileTileStride",
)
TIMINGS = (
    "nativePresentation", "presentationWorkerQueue", "leaseAcquire", "leaseAgeAtPostReturn",
    "damagePlan", "windowOpen", "windowAcquire", "windowLock", "pixelConvertCopy", "windowPost",
    "postReturnInterval", "targetRetireWait", "windowRelease", "packetRead", "jniDecode",
)
INPUT_STAGES = ("CAPTURE_AGE", "CONVERSION", "ADMISSION", "WRITER_WAIT", "WRITE", "FLUSH", "CURSOR_CALLBACK")
INPUT_FIELDS = tuple(stage + suffix for stage in INPUT_STAGES
                     for suffix in ("P95Ms", "Samples", "Overflow")) + ("WRITER_WAITP99Ms",)
PROXY_FIELDS = ("inputProxyFlushSerial", "inputProxyMatched", "inputProxyReplaced", "inputProxyExpired",
                "inputProxyInvalidated", "inputProxyPending") + tuple(
    "inputProxy" + kind + stage + suffix
    for kind in ("KEY", "CLICK", "BUTTON", "WHEEL", "DRAG", "TOUCHPAD_WHEEL")
    for stage in ("Decode", "Post") for suffix in ("Samples", "P95Ms", "P99Ms"))
NUMERIC_FIELDS = set(COUNTERS + GAUGES + INPUT_FIELDS + PROXY_FIELDS + (
    "sampledAtNs", "rateWindowNs", "schemaVersion", "windowMaxMs",
    "capturedSamples", "WHEEL_QUEUED", "WHEEL_SENT", "WHEEL_CANCELLED", "WHEEL_EXPIRED",
    "WHEEL_REJECTED", "WHEEL_PREEMPTED", "MERGED", "REJECTED",
))
MAX_GAP_NS = 6_000_000_000


def numeric(value):
    if isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value if value >= 0 else None
    if isinstance(value, float):
        return value if math.isfinite(value) and value >= 0 else None
    if isinstance(value, str) and NUMBER.fullmatch(value):
        try:
            return numeric(float(value) if any(c in value for c in ".eE") else int(value))
        except (ValueError, OverflowError):
            return None
    return None


def quantile_tuple(value):
    """A reported sample-window summary, not a reconstructed distribution."""
    if isinstance(value, str):
        value = value.split("/")
    if not isinstance(value, list) or len(value) != 4:
        return None
    values = [numeric(v) for v in value]
    if any(v is None or not isinstance(v, int) for v in values):
        return None
    count, p50, p95, p99 = values
    return values if 0 < count <= 256 and p50 <= p95 <= p99 else None


def safe_identity(values):
    result = {}
    for name in IDENTITY:
        val = values.get(name)
        val = str(val) if val is not None else ""
        result[name] = val if SAFE_ID.fullmatch(val) else "UNKNOWN"
    return result


def normalize(category, identity, metrics):
    if not isinstance(category, str) or category not in CATEGORIES or not isinstance(metrics, dict):
        return None
    schema = metrics.get("schemaVersion")
    if schema is not None and numeric(schema) != SCHEMA:
        return None
    normalized = {k: n for k, v in metrics.items() if k in NUMERIC_FIELDS
                  if (n := numeric(v)) is not None}
    normalized.update({k: q for k, v in metrics.items() if k in TIMINGS
                       if (q := quantile_tuple(v)) is not None})
    # A terminal report may race final lease retirement. Keep the evidence,
    # but never promote an outstanding lease alone to a proved leak.
    normalized["finalReport"] = str(metrics.get("finalReport", "")).lower() == "true"
    if not any(k != "finalReport" for k in normalized):
        return None
    return {"schemaVersion": SCHEMA, "category": category,
            "identity": safe_identity(identity), "metrics": normalized}


def parse_line(line):
    line = line.strip()
    if line.startswith("{"):
        try:
            record = json.loads(line)
        except (ValueError, RecursionError):
            return None
        if not isinstance(record, dict) or record.get("schemaVersion") != SCHEMA:
            return None
        identity = record.get("identity", {})
        if not isinstance(identity, dict):
            return None
        return normalize(record.get("category"), identity, record.get("metrics"))
    match = ENVELOPE.match(line)
    if not match:
        return None
    _, category, rest = match.groups()
    if category not in CATEGORIES:
        return None
    header, sep, payload = rest.partition(" | ")
    if not sep:
        payload, header = rest, ""
    fields = dict(KV.findall(payload))
    envelope = dict(KV.findall(header))
    identity = {k: envelope.get(k, fields.get(k)) for k in IDENTITY}
    # The reader's explicitly scoped values are more precise than an asynchronous UI envelope.
    identity["epoch"] = fields.get("transportEpoch", identity["epoch"])
    identity["generation"] = fields.get("frameGeneration", identity["generation"])
    return normalize(category, identity, fields)


def summarize_group(records):
    flags = set()
    identity = records[0]["identity"]
    if "UNKNOWN" in identity.values():
        flags.add("UNKNOWN_IDENTITY")
    if len(records) < 2:
        flags.add("INSUFFICIENT_EVIDENCE")
    per_window = defaultdict(list)
    peaks = {}
    latest = {}
    fps, ack_fps = [], []
    previous = None
    reset_count, gap_count = 0, 0
    for rec in records:
        values = rec["metrics"]
        for name in TIMINGS:
            if name in values:
                per_window[name].append(values[name][2])
        for name in INPUT_FIELDS + PROXY_FIELDS:
            if name.endswith(("P95Ms", "P99Ms")) and name in values:
                per_window[name].append(values[name])
        for name in GAUGES:
            if name in values:
                peaks[name] = max(peaks.get(name, 0), values[name])
        # Absent fields must not silently inherit a previous report's current value.
        latest = dict(values)
        if previous is not None:
            common = [k for k in COUNTERS if k in values and k in previous]
            reset = any(values[k] < previous[k] for k in common)
            if reset:
                reset_count += 1
                flags.add("COUNTER_RESET")
            now, before = values.get("sampledAtNs"), previous.get("sampledAtNs")
            if now is not None and before is not None:
                elapsed = now - before
                if elapsed <= 0:
                    flags.add("NON_MONOTONIC_SAMPLE_TIME")
                elif elapsed > MAX_GAP_NS:
                    gap_count += 1
                    flags.add("SAMPLE_GAP")
                elif not reset and "UNKNOWN_IDENTITY" not in flags:
                    for counter, rates in (("surfacePosts", fps), ("nativeLeaseApplied", ack_fps)):
                        if counter in common:
                            rates.append((values[counter] - previous[counter]) * 1e9 / elapsed)
            else:
                flags.add("MISSING_MONOTONIC_SAMPLE_TIME")
        previous = values
    if peaks.get("javaCanonicalBytes", 0) > 0:
        flags.add("JAVA_CANONICAL_BYTES_PRESENT")
    if peaks.get("peakOutstandingLeaseCount", 0) > 1:
        flags.add("LEASE_COUNT_EXCEEDS_ONE")
    if latest.get("finalReport") and latest.get("outstandingLeaseCount", 0) > 0:
        flags.add("TERMINAL_LEASE_PENDING_NOT_PROOF_OF_LEAK")
    if latest.get("ordinaryUiNativePreparationCalls", 0) > 0:
        flags.add("ORDINARY_UI_PREPARATION_OBSERVED_REQUIRES_CONTEXT")
    def median_or_none(items):
        return statistics.median(items) if items else None
    return {
        "category": records[0]["category"], "identity": identity,
        "reports": len(records), "counterResets": reset_count, "sampleGaps": gap_count,
        "surfacePostFpsMedian": median_or_none(fps), "surfacePostRateWindows": len(fps),
        "logicalAckFpsMedian": median_or_none(ack_fps), "logicalAckRateWindows": len(ack_fps),
        "reportedWindowQuantiles": {
            name: {"reports": len(items), "medianReportedValue": statistics.median(items),
                   "maxReportedValue": max(items), "unit": "ms" if name.endswith("Ms") else "us"}
            for name, items in sorted(per_window.items())},
        "peakObservedGauges": peaks, "lastReport": latest, "flags": sorted(flags),
    }


def report(records, rotated=False):
    grouped = defaultdict(list)
    for record in records:
        identity = record["identity"]
        grouped[(record["category"], *(identity[k] for k in IDENTITY))].append(record)
    flags = []
    if not records:
        flags.append("INSUFFICIENT_EVIDENCE")
    if rotated:
        flags.append("ROTATION_OR_EVICTION_REPORTED")
    if len({r["identity"]["buildSha"] for r in records}) > 1:
        flags.append("MIXED_BUILDS")
    return {
        "schemaVersion": SCHEMA, "reports": len(records), "flags": flags,
        "actualPresentedFps": "UNKNOWN", "causalInputToDisplay": "UNKNOWN",
        "scope": "transport counters; generation labels identify report-time geometry; output attribution is not exact",
        "quantilePolicy": "median/max of reported overlapping window quantiles; never pooled percentiles",
        "groups": [summarize_group(group) for _, group in sorted(grouped.items())],
    }


def compare(candidate, baseline, workload, baseline_workload):
    if not workload or workload != baseline_workload:
        return {"status": "INSUFFICIENT_EVIDENCE", "reason": "explicit matching workload labels required"}
    def eligible(summary):
        return [g for g in summary["groups"] if g["category"] == "NATIVE_PLANE"
                and g["surfacePostRateWindows"] >= 5 and not (
                    set(g["flags"]) & {"UNKNOWN_IDENTITY", "COUNTER_RESET", "SAMPLE_GAP",
                                      "NON_MONOTONIC_SAMPLE_TIME"})]
    new, old = eligible(candidate), eligible(baseline)
    if len(new) != 1 or len(old) != 1 or candidate["flags"] or baseline["flags"]:
        return {"status": "INSUFFICIENT_EVIDENCE", "reason": "need one complete comparable group per export"}
    if sum(g["category"] == "NATIVE_PLANE" for g in candidate["groups"]) != 1 or \
            sum(g["category"] == "NATIVE_PLANE" for g in baseline["groups"]) != 1:
        return {"status": "INSUFFICIENT_EVIDENCE", "reason": "mixed generation or transport groups"}
    before, after = old[0]["surfacePostFpsMedian"], new[0]["surfacePostFpsMedian"]
    return {"status": "DESCRIPTIVE_ONLY", "surfacePostFpsBefore": before,
            "surfacePostFpsAfter": after, "surfacePostFpsDelta": after - before,
            "reason": "operator-labelled workload; not proof of physical or causal latency improvement"}


def read_file(path):
    records, rotated = [], False
    with path.open(encoding="utf-8", errors="replace") as source:
        for line in source:
            if re.match(r"(?:Evicted Segments|Rotations) This Run:\s*[1-9]\d*", line):
                rotated = True
            if line.startswith("Capture Status: ") and re.search(
                    r"(?:omittedRecords|appWideDroppedSinceStart)=[1-9]\d*", line):
                rotated = True
            record = parse_line(line)
            if record:
                records.append(record)
    return records, rotated


def markdown(summary, out):
    print("# VNC performance report", file=out)
    print("\nActual presented FPS and causal input-to-display: UNKNOWN.", file=out)
    print("\n" + summary["quantilePolicy"] + ".", file=out)
    if summary["flags"]:
        print("\nFlags: " + ", ".join(summary["flags"]), file=out)
    print("\n| Category | Build | Session / Epoch / Gen | Reports | Post FPS median | Flags |", file=out)
    print("|---|---|---|---:|---:|---|", file=out)
    for group in summary["groups"]:
        ident = group["identity"]
        fps = group["surfacePostFpsMedian"]
        value = "UNKNOWN" if fps is None else f"{fps:.2f}"
        print(f"| {group['category']} | {ident['buildSha'][:12]} | "
              f"{ident['session']} / {ident['epoch']} / {ident['generation']} | "
              f"{group['reports']} | {value} | {', '.join(group['flags']) or 'none'} |", file=out)
    for group in summary["groups"]:
        print(f"\n## {group['category']} ({group['identity']['epoch']}/{group['identity']['generation']})", file=out)
        for name, q in group["reportedWindowQuantiles"].items():
            print(f"- {name}: median reported {q['medianReportedValue']} {q['unit']}, "
                  f"max reported {q['maxReportedValue']} {q['unit']} ({q['reports']} reports)", file=out)
        print("- Observed gauge peaks: " + json.dumps(group["peakObservedGauges"], sort_keys=True), file=out)
    if "comparison" in summary:
        print("\nComparison: " + json.dumps(summary["comparison"], sort_keys=True), file=out)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("log", type=Path)
    parser.add_argument("--baseline", type=Path)
    parser.add_argument("--workload", help="operator label including device/geometry/encoding/quality/network/FPS")
    parser.add_argument("--baseline-workload")
    parser.add_argument("--format", choices=("markdown", "json", "jsonl", "csv"), default="markdown")
    args = parser.parse_args()
    records, rotated = read_file(args.log)
    summary = report(records, rotated)
    if args.baseline:
        old, old_rotated = read_file(args.baseline)
        summary["comparison"] = compare(summary, report(old, old_rotated), args.workload, args.baseline_workload)
        if args.format not in ("markdown", "json"):
            parser.error("comparison requires markdown or json")
    if args.format == "jsonl":
        for record in records:
            print(json.dumps(record, sort_keys=True, allow_nan=False))
    elif args.format == "json":
        print(json.dumps(summary, indent=2, sort_keys=True, allow_nan=False))
    elif args.format == "csv":
        writer = csv.writer(sys.stdout)
        writer.writerow(["category", *IDENTITY, "reports", "postFpsMedian", "rateWindows", "flags"])
        for g in summary["groups"]:
            writer.writerow([g["category"], *(g["identity"][k] for k in IDENTITY), g["reports"],
                             g["surfacePostFpsMedian"], g["surfacePostRateWindows"], ";".join(g["flags"])])
    else:
        markdown(summary, sys.stdout)


if __name__ == "__main__":
    main()
