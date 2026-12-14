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
CATEGORIES = {"NATIVE_PLANE", "NATIVE_MVS", "NATIVE_MVS_PROFILE", "INPUT_PERFORMANCE", "INPUT_ACTIVITY", "INPUT_FEEDBACK", "FRAME_PERFORMANCE", "PRESENTER_CPU", "NATIVE_SOAK"}
IDENTITY = ("buildSha", "runId", "session", "epoch", "generation")
ENVELOPE = re.compile(r"^(?:\[LEGACY\] )?(\S+) \[(?:DEBUG|INFO|WARN|ERROR)\] \[([A-Z_]+)\] (.*)$")
KV = re.compile(r"(?:^|\s)([A-Za-z][A-Za-z0-9_]*)=([^\s]+)")
NUMBER = re.compile(r"-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?")
SAFE_ID = re.compile(r"[A-Za-z0-9_.:-]{1,128}")
BLOCK_COUNTERS = ("largeFullTiles", "blockTiles", "mixedBlockTiles", "blockBatches")
COUNTERS = BLOCK_COUNTERS + (
    "surfacePosts", "surfaceUploadBytes", "surfaceFailures", "surfaceUnchanged",
    "nativeLeaseAcquired", "nativeLeaseApplied", "nativeLeaseFailed", "nativeLeaseRejected",
    "nativeWorkerRoutes", "uiNativePreparationCalls", "ordinaryUiNativePreparationCalls",
    "ordinaryUiBaselinePending", "ordinaryUiOutputUnbound", "nativeFailedBeforeRoute",
    "nativeFailedAfterUiRoute", "nativeFailedAfterWorkerRoute",
    "nativeCommittedVersions", "nativeAbortedUpdates", "nativeTransactions", "legacyCaptureAttempts",
    "surfaceRequestedDamagePixels", "surfaceExpandedDamagePixels", "nativeMvsPackets",
    "packetAttempts", "nativePayloadBytes", "completedWireBytes", "decodeFailures",
    "invalidCacheRefs", "decodedTiles", "changedTiles", "dctTiles", "fullUpdates", "partialUpdates",
    "quantUpdates", "cacheRefs", "renderCacheHits", "renderCacheMisses",
    "storeWrittenBytes", "storeCowBytes", "storeChangedBlocks", "profileEligiblePackets",
    "profileSelectedTiles", "profileSelectedPackets",
    "changedNativeCommits", "observedStripeUpdates", "heldStripeUpdates", "completedStripeGroups", "stripeTimeouts",
    "overlappingStripPairs", "inlineStripPairs",
    "uvppDirectProofs", "gpuRendererProofs", "gpuSeedProofs", "gpuDeltaProofs", "gpuAcceptedSubmissions",
    "gpuAcceptedUnchanged", "gpuRejectedLeases", "gpuAcceptedUploadBytes", "gpuUploadChunks",
    "gpuDamageProofs", "gpuDamageSourceBytes", "gpuDamagePlannedBytes", "gpuDamageBoundingBytes",
    "gpuDamageRegions", "fullType5", "largeRectangles",
    "gpuPreviousPolls", "gpuStandalonePolls", "gpuWsiPolls",
    "gpuPreviousWakeNs", "gpuStandaloneWakeNs", "gpuWsiWakeNs",
    "gpuBusyPolls", "gpuFusedUploadProofs", "gpuRecordCacheHits", "gpuRecordCacheBuilds",
    "gpuApiToTransferCalls", "gpuApiCopyCalls", "gpuApiToSampleCalls", "gpuComputeChunks", "gpuComputeFixedDraws", "gpuTransferChunks",
) + tuple(stage + suffix for stage in ("fullPacket", "partialPacket", "quantPacket", "invalidPacket",
    "coeffDecode", "dctRender", "cacheLoad", "cacheInsert", "storeWrite", "storeCopy",
    "fullCoeffDecode", "fullDctRender", "partialCoeffDecode", "partialDctRender")
    for suffix in ("Samples", "SampleNs", "SampleMaxNs"))
# These cumulative counters reset with the Store, not simply the transport.
# Preserve the individual snapshot but do not derive transport-wide deltas.
POOL_GEOMETRY_SNAPSHOT = ("storeV",) + tuple(
    caller + "Dispatch" + suffix for caller in ("mvs", "staging")
    for suffix in ("Eligible", "Parallel", "BusyInline", "ParallelWallNs", "BusyInlineWallNs"))
GAUGES = POOL_GEOMETRY_SNAPSHOT + (
    "gpuCadenceRevision", "gpuCadenceGeneration", "presentationLimitFps",
    "lastSourceSequence", "lastAcknowledgedSource",
    "javaCanonicalBytes", "nativeReservedBytes", "nativePeakBytes", "surfacePeakLockedBufferBytes",
    "outstandingLeaseCount", "peakOutstandingLeaseCount", "codecStateBytes", "peakCodecStateBytes",
    "baselineSlabs", "baselineSlabBytes", "cacheSlots", "quantGeneration", "lastPostOutputRevision",
    "pendingWheel", "surfaceExpansionRatio", "surfacePostFps", "logicalAckFps",
    "nativeCommitRate", "nativeUnchangedRate", "outputRevision", "pixelCommitSequence",
    "pixelCommitFrameSequence", "pixelCommitDecodedAtNs", "pixelCommitAtNs",
    "lastPixelDecodeAgeMs", "pixelCommitAgeMs", "logicalDrawAgeMs", "pendingPixelAgeMs", "pendingPixelCount",
    "profileEnabled", "profilePacketStride", "profileTileStride",
    "thermalStatus", "processCpuMs", "liveHeapBytes", "heapBudgetBytes", "mvsDecoderEstimatedBytes",
    "configuredPresentationFixedFps", "configuredPresentationMaximumFps", "configuredPresentationAutoCapFps",
    "presentationTargetFps", "sampledEffectivePresentationLimitFps",
    "sampledPostCpuNs", "sampledPostWallNs", "sampledPostOffCpuNs",
    "gpuAcceptedSubmitFps", "gpuLogicalAckFps", "gpuImageAllocationBytes",
    "gpuStagingAllocationBytes", "gpuStagingCapacityBytes", "gpuAppAllocationBytes", "gpuTextureFormat",
    "uvppCpuAccessibleBytes", "gpuSharedAccessibleBytes", "gpuCanonicalPhysicalBytes", "gpuExclusiveBytes",
    "gpuAppBudgetLimitBytes", "gpuCombinedLimitBytes", "peakNativeBytes", "peakLease",
)
TIMINGS = (
    "nativePresentation", "presentationWorkerQueue", "leaseAcquire", "leaseAgeAtPostReturn",
    "damagePlan", "windowOpen", "windowAcquire", "windowLock", "pixelConvertCopy", "windowPost",
    "postReturnInterval", "targetRetireWait", "windowRelease", "packetRead", "jniDecode",
    "largeRead", "largeDecode",
    "gpuPreviousWakeGap", "gpuStandaloneWakeGap", "gpuWsiWakeGap",
    "gpuAcceptedInterval", "gpuComputeFillUnder4MiB", "gpuComputeFill4To16MiB", "gpuComputeFill16To32MiB",
    "gpuPlanHost", "gpuBeginHost", "gpuUploadHost", "gpuCommitHost", "gpuPresentHost", "gpuAckHost",
    "gpuLogicalSubmitElapsed", "gpuBusyWakeGap", "gpuAcceptedLeaseAge", "gpuUploadNativeFillHost",
    "gpuUploadNativeFlushHost", "gpuUploadNativeRecordHost", "gpuUploadNativeSubmitHost",
    "gpuUploadFenceObservedElapsed", "gpuRecordResetHost", "gpuRecordBeginHost", "gpuRecordTransferHost",
    "gpuRecordDrawHost", "gpuRecordEndHost", "gpuRecordThreadCpu", "gpuSoakLeaseAge", "gpuSoakRecordHost",
    "gpuApiToTransferHost", "gpuApiCopyHost", "gpuApiToSampleHost",
    "uvppTablePublishHost", "uvppGraphicsDevice",
)
INPUT_STAGES = ("CAPTURE_AGE", "CONVERSION", "ADMISSION", "WRITER_WAIT", "WRITE", "FLUSH", "CURSOR_CALLBACK")
INPUT_FIELDS = tuple(stage + suffix for stage in INPUT_STAGES
                     for suffix in ("P95Ms", "Samples", "Overflow")) + ("WRITER_WAITP99Ms",)
PROXY_FIELDS = ("inputProxyFlushSerial", "inputProxyMatched", "inputProxyReplaced", "inputProxyExpired",
                "inputProxyInvalidated", "inputProxyPending", "inputProxyDropped",
                "inputProxyFirstTruncated", "inputFeedbackSchema") + tuple(
    "inputProxy" + kind + stage + suffix
    for kind in ("KEY", "CLICK", "BUTTON", "WHEEL", "DRAG", "TOUCHPAD_WHEEL")
    for stage in ("Decode", "Post", "FirstPost") for suffix in ("Samples", "P95Ms", "P99Ms")) + tuple(
    "inputProxy" + kind + suffix
    for kind in ("KEY", "CLICK", "BUTTON", "WHEEL", "DRAG", "TOUCHPAD_WHEEL")
    for suffix in ("FlushSerial", "Replaced"))
SOAK_FIELDS = ("elapsedNs", "observedIdentityOrVisibilityChanges", "surfacePostsDelta",
               "commitsDelta", "noDamageSkippedDelta", "uploadBytesDelta", "failuresDelta",
               "gpuSubmitsDelta", "gpuSubmitFps", "gpuUnchangedDelta", "gpuRejectedDelta", "gpuUploadBytesDelta",
               "gpuIntervalsDelta", "gpuOver50msDelta")
NUMERIC_FIELDS = set(COUNTERS + GAUGES + INPUT_FIELDS + PROXY_FIELDS + SOAK_FIELDS + (
    "sampledAtNs", "rateWindowNs", "schemaVersion", "windowMaxMs", "deviceSampleNs",
    "capturedSamples", "WHEEL_QUEUED", "WHEEL_SENT", "WHEEL_CANCELLED", "WHEEL_EXPIRED",
    "WHEEL_REJECTED", "WHEEL_PREEMPTED", "MERGED", "REJECTED",
))
MAX_GAP_NS = 6_000_000_000
MAX_SOAK_WINDOW_NS = 60_000_000_000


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
                  if (n := numeric(v.rstrip(",]") if isinstance(v, str) and category == "FRAME_PERFORMANCE" else v)) is not None}
    if category in ("NATIVE_PLANE", "NATIVE_SOAK") and metrics.get("renderProfile") in ("ORIGINAL", "SMOOTH"):
        normalized["renderProfile"] = metrics["renderProfile"]
    normalized.update({k: q for k, v in metrics.items() if k in TIMINGS
                       if (q := quantile_tuple(v)) is not None})
    # A terminal report may race final lease retirement. Keep the evidence,
    # but never promote an outstanding lease alone to a proved leak.
    if category == "PRESENTER_CPU":
        cpu, wall, off = (normalized.get(k) for k in
                          ("sampledPostCpuNs", "sampledPostWallNs", "sampledPostOffCpuNs"))
        if cpu is None or wall is None or off is None or wall <= 0 or cpu + off != wall:
            return None
    if category == "NATIVE_SOAK":
        # Explicit state only; missing visibility is not false or steady.
        visibility = str(metrics.get("visibleAtEnd", "")).lower()
        if visibility in ("true", "false"):
            normalized["visibleAtEnd"] = visibility == "true"
        if metrics.get("gpuSoak") in ("transport", "unavailable"):
            normalized["gpuSoak"] = metrics["gpuSoak"]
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
    # Java record toString places its first field immediately after '['.
    # Keep this normalization restricted to the known telemetry category.
    fields = dict(KV.findall(payload.replace("[", " ") if category == "FRAME_PERFORMANCE" else payload))
    envelope = dict(KV.findall(header))
    identity = {k: envelope.get(k, fields.get(k)) for k in IDENTITY}
    # The reader's explicitly scoped values are more precise than an asynchronous UI envelope.
    identity["epoch"] = fields.get("transportEpoch", identity["epoch"])
    identity["generation"] = fields.get("frameGeneration", identity["generation"])
    return normalize(category, identity, fields)


# Relative to the first retained monotonic sample in this identity, not capture start.
# Half-open windows avoid overlapping evidence. These are sampled summaries, not
# continuous workload measurements or pooled frame percentiles.
SOAK_PHASES = (("early", 0, 10), ("minute30", 25, 35),
               ("minute60", 55, 65), ("minute120", 110, 121))


def sampled_soak_phases(records):
    points = []
    origin = None
    previous = None
    for record in records:
        values = record["metrics"]
        now = values.get("sampledAtNs")
        if now is None:
            continue
        if origin is None:
            origin = now
        if previous is not None and now <= previous:
            return {"status": "NON_MONOTONIC", "phases": {}}
        previous = now
        elapsed = values.get("rateWindowNs", 0)
        if 0 < elapsed <= MAX_GAP_NS and "surfacePostFps" in values and now - elapsed >= origin:
            points.append((now - origin, elapsed, values["surfacePostFps"],
                           values.get("lastPostOutputRevision")))
    phases = {}
    for name, start, end in SOAK_PHASES:
        lower, upper = start * 60_000_000_000, end * 60_000_000_000
        # Require the complete reported rate window to lie inside its phase.
        selected = [p for p in points if p[0] - p[1] >= lower and p[0] < upper]
        revisions = {p[3] for p in selected}
        phases[name] = {
            "reports": len(selected),
            "medianPostFps": statistics.median(p[2] for p in selected) if len(selected) >= 3 else None,
            "outputRevision": next(iter(revisions)) if len(revisions) == 1 and None not in revisions else None,
        }
    return {"status": "DESCRIPTIVE_ONLY", "origin": "firstRetainedMonotonicSample",
            "phases": phases}


def soak_window_evidence(records):
    """Independent transport windows, never infer renderer activity or display FPS."""
    selected, gpu_rates, cpu_rates = [], [], []
    revisions = defaultdict(lambda: {"cpu": [], "gpu": [], "windows": 0, "submits": 0, "gpuNs": 0})
    previous_end = None
    overlap = invalid = 0
    for record in records:
        v = record["metrics"]
        now, elapsed = v.get("sampledAtNs"), v.get("elapsedNs", 0)
        if now is None or not 0 < elapsed <= MAX_SOAK_WINDOW_NS or now < elapsed:
            invalid += 1
            continue
        if previous_end is not None and now - elapsed < previous_end:
            overlap += 1
            continue
        previous_end = now
        if v.get("visibleAtEnd") is not True or v.get("observedIdentityOrVisibilityChanges") != 0:
            continue
        if v.get("outputRevision", 0) <= 0:
            continue
        selected.append(v)
        revision = revisions[str(v["outputRevision"])]
        revision["windows"] += 1
        if "surfacePostsDelta" in v:
            rate = v["surfacePostsDelta"] * 1e9 / elapsed
            cpu_rates.append(rate)
            revision["cpu"].append(rate)
        if v.get("gpuSoak") == "transport" and "gpuSubmitsDelta" in v:
            rate = v["gpuSubmitsDelta"] * 1e9 / elapsed
            gpu_rates.append(rate)
            revision["gpu"].append(rate)
            revision["submits"] += v["gpuSubmitsDelta"]
            revision["gpuNs"] += elapsed
    return {
        "scope": "observed stable visible transport windows; renderer activity and physical display not established",
        "eligibleVisibleWindows": len(selected), "overlapRejectedWindows": overlap,
        "invalidWindows": invalid,
        "cpuPostWindows": len(cpu_rates), "cpuPostFpsMedian": statistics.median(cpu_rates) if cpu_rates else None,
        "gpuSubmitWindows": len(gpu_rates), "gpuSubmitFpsMedian": statistics.median(gpu_rates) if gpu_rates else None,
        "byOutputRevision": {
            key: {"windows": v["windows"],
                  "cpuPostWindows": len(v["cpu"]),
                  "cpuPostFpsMedian": statistics.median(v["cpu"]) if v["cpu"] else None,
                  "gpuSubmitWindows": len(v["gpu"]),
                  "gpuSubmits": v["submits"] if v["gpu"] else None,
                  "gpuElapsedNs": v["gpuNs"] if v["gpu"] else None,
                  "weightedGpuSubmitFps": v["submits"] * 1e9 / v["gpuNs"] if v["gpuNs"] else None,
                  "gpuSubmitFpsMedian": statistics.median(v["gpu"]) if v["gpu"] else None}
            for key, v in sorted(revisions.items())
        },
    }


def gpu_replay_evidence(records):
    """Descriptive transport-counter proxy; independently sampled, not exact hit rate."""
    keys = ("gpuUploadChunks", "gpuRecordCacheHits", "gpuRecordCacheBuilds")
    counts = {"eligibleWindows": 0, "idleWindows": 0, "missingWindows": 0,
              "inconsistentWindows": 0, "gapWindows": 0, "nonMonotonicReports": 0}
    totals = [0, 0, 0]
    previous = None
    high_water = -1
    known_identity = "UNKNOWN" not in records[0]["identity"].values()
    for record in records:
        values = record["metrics"]
        now = values.get("sampledAtNs")
        if not isinstance(now, int):
            previous = None
            counts["missingWindows"] += 1
            continue
        if now <= high_water:
            counts["nonMonotonicReports"] += 1
            continue
        high_water = now
        before, previous = previous, values
        if before is None:
            continue
        if now - before["sampledAtNs"] > MAX_GAP_NS:
            counts["gapWindows"] += 1
            continue
        if not known_identity or any(not isinstance(v.get(k), int)
                                     for v in (before, values) for k in keys):
            counts["missingWindows"] += 1
            continue
        chunks, hits, builds = (values[k] - before[k] for k in keys)
        # Counters are separately read, so a racing snapshot can violate
        # this relationship. Preserve the rejection; never clamp to 100%.
        if min(chunks, hits, builds) < 0 or hits + builds > chunks:
            counts["inconsistentWindows"] += 1
            continue
        if chunks == 0:
            counts["idleWindows"] += 1
            continue
        counts["eligibleWindows"] += 1
        for i, delta in enumerate((chunks, hits, builds)):
            totals[i] += delta
    chunks, hits, builds = totals
    return {
        **counts, "reportedProofChunks": chunks, "reportedCacheHits": hits,
        "reportedCacheBuilds": builds,
        "hitsPerReportedProofChunk": hits / chunks if chunks else None,
        "buildsPerReportedProofChunk": builds / chunks if chunks else None,
        "scope": "adjacent retained transport snapshots; numerator validated native timing proofs; "
                 "denominator all renderer proof chunks; independently read, not exact cache-hit rate "
                 "or physical presentation evidence",
    }


def gpu_budget_exceeded(values):
    """Check each owner separately. Never grant a fallback the previous owner's cap."""
    mib = 1024 * 1024
    image = values.get("gpuImageAllocationBytes", 0)
    staging = values.get("gpuStagingAllocationBytes", 0)
    allocated = values.get("gpuAppAllocationBytes", 0)
    shared = values.get("gpuCanonicalPhysicalBytes")
    if shared is not None:
        # Canonical allocation already belongs to nativeReservedBytes. Never
        # add an accessible alias, or grant a second image/staging allowance.
        return (shared <= 0 or shared > 160 * mib or (image + staging + allocated) > 0
                or values.get("gpuExclusiveBytes") != 0
                or values.get("uvppCpuAccessibleBytes") != shared
                or values.get("gpuSharedAccessibleBytes") != shared
                or values.get("gpuCombinedLimitBytes") != 160 * mib
                or values.get("gpuStagingCapacityBytes") != 0
                or shared > values.get("nativeReservedBytes", 160 * mib))
    wide = (values.get("gpuStagingCapacityBytes") == 32 * mib - 1024
            and values.get("gpuAppBudgetLimitBytes") == 76 * mib
            and values.get("gpuCombinedLimitBytes") == 236 * mib
            and image >= 3840 * 2160 * 4 and staging >= 32 * mib
            and image + staging == allocated)
    return max(image + staging, allocated) > (76 if wide else 56) * mib


DAMAGE_FIELDS = ("gpuDamageProofs", "gpuDamageSourceBytes", "gpuDamagePlannedBytes",
                 "gpuDamageBoundingBytes", "gpuDamageRegions")
WAIT_FIELDS = ("gpuPreviousPolls", "gpuStandalonePolls", "gpuWsiPolls",
               "gpuPreviousWakeNs", "gpuStandaloneWakeNs", "gpuWsiWakeNs")


def accumulate_gpu_details(entry, old, current):
    """Damage proofs and scheduler accepts have independent sampling boundaries."""
    for group, fields in (("damage", DAMAGE_FIELDS), ("waits", WAIT_FIELDS)):
        counts = entry.setdefault(group, {"windows": 0, "missing": 0, "inconsistent": 0})
        if any(not isinstance(v.get(k), int) for k in fields for v in (old, current)):
            counts["missing"] += 1
            continue
        delta = [current[k] - old[k] for k in fields]
        if group == "damage":
            proofs, source, planned, bounding, regions = delta
            valid = (0 < proofs <= regions <= 32 * proofs
                     and 0 < source <= planned <= bounding <= 16_777_216 * 4 * proofs
                     and (source | planned | bounding) % 4 == 0)
        else:
            valid = min(delta) >= 0 and all(n or not gap for n, gap in zip(delta[:3], delta[3:]))
        if not valid:
            counts["inconsistent"] += 1
            continue
        counts["windows"] += 1
        for k, d in zip(fields, delta):
            counts[k] = counts.get(k, 0) + d


def gpu_route_evidence(records):
    """Use adjacent counters and current output revision, never CPU post identity.
    Independently sampled renderer and scheduler counters are descriptive only.
    Missing ABI-13 proof fields must not be inferred as the transfer route.
    """
    keys = ("gpuUploadChunks", "gpuComputeChunks", "gpuComputeFixedDraws", "gpuTransferChunks",
            "gpuRecordCacheHits", "gpuRecordCacheBuilds", "gpuAcceptedSubmissions", "gpuRejectedLeases")
    rejected = defaultdict(int)
    routes = defaultdict(lambda: {"windows": 0, "chunks": 0, "computeChunks": 0,
                                 "fixedDraws": 0, "transferChunks": 0, "cacheHits": 0, "cacheBuilds": 0,
                                 "submits": 0, "elapsedNs": 0, "fps": []})
    previous, high_water = None, -1
    known = "UNKNOWN" not in records[0]["identity"].values()
    for record in records:
        v = record["metrics"]
        now = v.get("sampledAtNs")
        if not isinstance(now, int):
            previous = None
            rejected["missing"] += 1
            continue
        if now <= high_water:
            rejected["nonMonotonic"] += 1
            continue
        high_water = now
        old, previous = previous, v
        if old is None:
            continue
        elapsed = now - old["sampledAtNs"]
        if elapsed > MAX_GAP_NS:
            rejected["gap"] += 1
            continue
        revision = v.get("outputRevision")
        if not isinstance(revision, int) or revision <= 0 or revision != old.get("outputRevision"):
            rejected["revision"] += 1
            continue
        if not known or any(not isinstance(x.get(k), int) for x in (v, old) for k in keys):
            rejected["missing"] += 1
            continue
        chunks, compute, fixed, transfer, hits, builds, submits, failures = (v[k] - old[k] for k in keys)
        if min(chunks, compute, fixed, transfer, hits, builds, submits, failures) < 0 \
                or compute + transfer > chunks or hits + builds > transfer or fixed > compute:
            rejected["inconsistent"] += 1
            continue
        if failures:
            rejected["leaseRejected"] += 1
            continue
        shared = v.get("gpuCanonicalPhysicalBytes")
        direct = shared is not None or old.get("gpuCanonicalPhysicalBytes") is not None
        if not submits or (not chunks and not direct):
            rejected["idle"] += 1
            continue
        if direct:
            # Counters are sampled independently. Require full, matched proof
            # deltas, not merely a missing upload or a selected backend name.
            if (not shared or shared != old.get("gpuCanonicalPhysicalBytes")
                    or gpu_budget_exceeded(v) or gpu_budget_exceeded(old)
                    or any(not isinstance(row.get(k), int) for row in (v, old)
                           for k in ("uvppDirectProofs", "gpuAcceptedUploadBytes"))
                    or v["uvppDirectProofs"] - old["uvppDirectProofs"] != submits
                    or v["gpuAcceptedUploadBytes"] != old["gpuAcceptedUploadBytes"] or chunks):
                rejected["mixedOrUnconfirmed"] += 1
                continue
            route = "DIRECT_SSBO"
        elif compute == chunks and fixed > 0 and fixed == submits:
            route = "COMPUTE"
        elif transfer == chunks and compute == fixed == 0:
            route = "TRANSFER"
        else:
            rejected["mixedOrUnconfirmed"] += 1
            continue
        capacity = v.get("gpuStagingCapacityBytes")
        if capacity != old.get("gpuStagingCapacityBytes") or (not direct and capacity is not None
                and (not isinstance(capacity, int) or capacity <= 0)):
            rejected["stagingChange"] += 1
            continue
        settings = ("renderProfile", "presentationLimitFps")
        if any(v.get(k) != old.get(k) for k in settings):
            rejected["renderSettingsChange"] += 1
            continue
        entry = routes[(revision, route, capacity or 0, v.get("renderProfile", "UNKNOWN"),
                        v.get("presentationLimitFps", 0))]
        accumulate_gpu_details(entry, old, v)
        entry["windows"] += 1
        for name, value in (("chunks", chunks), ("computeChunks", compute), ("fixedDraws", fixed), ("transferChunks", transfer),
                            ("cacheHits", hits), ("cacheBuilds", builds), ("submits", submits),
                            ("elapsedNs", elapsed)):
            entry[name] += value
        entry["fps"].append(submits * 1e9 / elapsed)
    result = []
    for (revision, route, capacity, profile, limit), entry in sorted(routes.items()):
        rates = entry.pop("fps")
        damage = entry["damage"]
        if damage["windows"]:
            proofs = damage["gpuDamageProofs"]
            planned = damage["gpuDamagePlannedBytes"]
            source = damage["gpuDamageSourceBytes"]
            damage.update(sourceBytesPerProof=source / proofs, plannedBytesPerProof=planned / proofs,
                          boundingBytesPerProof=damage["gpuDamageBoundingBytes"] / proofs,
                          regionsPerProof=damage["gpuDamageRegions"] / proofs,
                          extraFractionOfPlan=(planned - source) / planned)
        result.append({"outputRevision": revision, "route": route, **entry,
                       "renderProfile": profile, "presentationLimitFps": limit or None,
                       "stagingCapacityBytes": 0 if route == "DIRECT_SSBO" else capacity or None,
                       "chunksPerAcceptedSubmit": entry["chunks"] / entry["submits"],
                       "medianAcceptedSubmitFps": statistics.median(rates),
                       "weightedAcceptedSubmitFps": entry["submits"] * 1e9 / entry["elapsedNs"],
                       "transferCacheHitProxy": entry["cacheHits"] / entry["chunks"] if route == "TRANSFER" else None})
    return {"scope": "adjacent same-revision independently observed transport counters; "
                     "accepted submissions, not physical display or causal latency",
            "routes": result, "excluded": dict(rejected)}


def block_evidence(records):
    """Tile counts in adjacent reports of one transport and geometry."""
    if "UNKNOWN" in records[0]["identity"].values():
        return None
    totals = dict.fromkeys(BLOCK_COUNTERS, 0)
    windows = 0
    previous, high = None, -1
    for record in records:
        current = record["metrics"]
        now = current.get("sampledAtNs")
        if not isinstance(now, int) or now <= high:
            previous = None
            continue
        high = now
        old, previous = previous, current
        if not old or now - old["sampledAtNs"] > MAX_GAP_NS:
            continue
        if any(not isinstance(row.get(k), int) for row in (old, current) for k in BLOCK_COUNTERS):
            continue
        delta = [current[k] - old[k] for k in BLOCK_COUNTERS]
        large, blocks, mixed, batches = delta
        if not 0 <= mixed <= blocks <= large or not 0 <= batches <= blocks:
            continue
        for k, value in zip(BLOCK_COUNTERS, delta):
            totals[k] += value
        windows += 1
    if not windows:
        return None
    large = totals["largeFullTiles"]
    return {**totals, "windows": windows,
            "blockCoveragePercent": 100 * totals["blockTiles"] / large if large else None}


def summarize_group(records, sparse=False):
    flags = set()
    identity = records[0]["identity"]
    if "UNKNOWN" in identity.values():
        flags.add("UNKNOWN_IDENTITY")
    if len(records) < 2:
        flags.add("INSUFFICIENT_EVIDENCE")
    per_window = defaultdict(list)
    peaks = {}
    latest = {}
    fps, ack_fps, sampled_fps, sampled_gpu = [], [], [], []
    timing_p99 = defaultdict(list)
    previous = None
    reset_count, gap_count = 0, 0
    for rec in records:
        values = rec["metrics"]
        for name in TIMINGS:
            if name in values:
                per_window[name].append(values[name][2])
                timing_p99[name].append(values[name][3])
        if (0 < values.get("rateWindowNs", 0) <= MAX_GAP_NS and "surfacePostFps" in values
                and rec["category"] == "NATIVE_PLANE"):
            sampled_fps.append(values["surfacePostFps"])
        if (rec["category"] == "NATIVE_PLANE" and 0 < values.get("rateWindowNs", 0) <= MAX_GAP_NS
                and "gpuAcceptedSubmitFps" in values):
            sampled_gpu.append(values["gpuAcceptedSubmitFps"])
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
                elif rec["category"] == "NATIVE_SOAK":
                    # SOAK supplies its own exact window length; a normal
                    # 30s cadence is not a missing 2s performance sample.
                    window = values.get("elapsedNs", 0)
                    if not 0 < window <= MAX_SOAK_WINDOW_NS:
                        flags.add("SOAK_WINDOW_LENGTH_UNKNOWN_OR_UNSUPPORTED")
                    elif elapsed > window:
                        gap_count += 1
                        flags.add("SAMPLE_GAP")
                    elif elapsed < window:
                        flags.add("OVERLAPPING_SOAK_WINDOWS")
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
    if records[0]["category"] == "NATIVE_PLANE":
        revisions = {r["metrics"].get("lastPostOutputRevision") for r in records}
        if None in revisions or 0 in revisions:
            flags.add("OUTPUT_REVISION_UNKNOWN")
        if len(revisions - {None, 0}) > 1:
            flags.add("MIXED_OUTPUT_REVISIONS")
    if sparse:
        flags.add("SPARSE_SUMMARY_NOT_CONTINUOUS")
    if peaks.get("nativePeakBytes", 0) > 160 * 1024 * 1024:
        flags.add("NATIVE_PIXEL_BUDGET_EXCEEDED")
    if peaks.get("codecStateBytes", 0) > 64 * 1024 * 1024 or peaks.get("peakCodecStateBytes", 0) > 64 * 1024 * 1024:
        flags.add("CODEC_BUDGET_EXCEEDED")
    if any(gpu_budget_exceeded(r["metrics"]) for r in records):
        flags.add("GPU_APP_BUDGET_EXCEEDED")
    if peaks.get("peakNativeBytes", 0) > 160 * 1024 * 1024:
        flags.add("NATIVE_PIXEL_BUDGET_EXCEEDED")
    if peaks.get("peakLease", 0) > 1:
        flags.add("LEASE_COUNT_EXCEEDS_ONE")
    if peaks.get("javaCanonicalBytes", 0) > 0:
        flags.add("JAVA_CANONICAL_BYTES_PRESENT")
    if peaks.get("peakOutstandingLeaseCount", 0) > 1:
        flags.add("LEASE_COUNT_EXCEEDS_ONE")
    if latest.get("finalReport") and latest.get("outstandingLeaseCount", 0) > 0:
        flags.add("TERMINAL_LEASE_PENDING_NOT_PROOF_OF_LEAK")
    if any(r["metrics"].get("ordinaryUiNativePreparationCalls", 0) > 0 for r in records):
        flags.add("ORDINARY_UI_PREPARATION_OBSERVED_REQUIRES_CONTEXT")
    def median_or_none(items):
        return statistics.median(items) if items else None
    result = {
        "category": records[0]["category"], "identity": identity,
        "reports": len(records), "counterResets": reset_count, "sampleGaps": gap_count,
        "surfacePostFpsMedian": median_or_none(fps), "surfacePostRateWindows": len(fps),
        "logicalAckFpsMedian": median_or_none(ack_fps), "logicalAckRateWindows": len(ack_fps),
        "sampledPostFpsMedian": median_or_none(sampled_fps), "sampledPostRateReports": len(sampled_fps),
        "sampledGpuSubmitFpsMedian": median_or_none(sampled_gpu), "sampledGpuSubmitRateReports": len(sampled_gpu),
        "gpuSubmissionObserved": any(any(r["metrics"].get(key, 0) > 0 for key in
                                     ("gpuAcceptedSubmissions", "gpuAcceptedSubmitFps", "gpuSubmitsDelta"))
                                     for r in records),
        "reportedWindowP99": {name: {"reports": len(items), "medianReportedUs": statistics.median(items),
                                     "maxReportedUs": max(items)}
                              for name, items in sorted(timing_p99.items())},
        "reportedWindowQuantiles": {
            name: {"reports": len(items), "medianReportedValue": statistics.median(items),
                   "maxReportedValue": max(items), "unit": "ms" if name.endswith("Ms") else "us"}
            for name, items in sorted(per_window.items())},
        "peakObservedGauges": peaks, "lastReport": latest, "flags": sorted(flags),
    }
    if result["category"] == "NATIVE_MVS_PROFILE":
        evidence = block_evidence(records)
        if evidence:
            result["blockEvidence"] = evidence
    if sparse and result["category"] == "NATIVE_PLANE":
        if flags & {"COUNTER_RESET", "UNKNOWN_IDENTITY"}:
            result["sampledSoakPhases"] = {"status": "INELIGIBLE_IDENTITY_OR_RESET", "phases": {}}
        else:
            result["sampledSoakPhases"] = sampled_soak_phases(records)
    if result["category"] == "NATIVE_PLANE":
        result["gpuReplayEvidence"] = gpu_replay_evidence(records)
        result["gpuRouteEvidence"] = gpu_route_evidence(records)
    if result["category"] == "NATIVE_SOAK":
        result["soakWindows"] = soak_window_evidence(records)
    if result["category"] == "PRESENTER_CPU":
        result["sampledPostCpuEvidence"] = {
            "reports": len(records),
            "medianCpuNs": statistics.median(r["metrics"]["sampledPostCpuNs"] for r in records),
            "medianWallNs": statistics.median(r["metrics"]["sampledPostWallNs"] for r in records),
            "medianOffCpuNs": statistics.median(r["metrics"]["sampledPostOffCpuNs"] for r in records),
            "scope": "sampled positive ordinary post call; not worker utilization or lock wait",
        }
    if result["category"] == "INPUT_FEEDBACK":
        result["inputFeedbackSchema"] = records[0]["metrics"].get("inputFeedbackSchema", "UNKNOWN")
    return result


def report(records, rotated=False, capture=None):
    grouped = defaultdict(list)
    for record in records:
        identity = record["identity"]
        # Legacy and per-kind markers have different semantics, including
        # replacement and pending counts. Never aggregate across schemas.
        feedback_schema = (str(record["metrics"].get("inputFeedbackSchema", "UNKNOWN"))
                           if record["category"] == "INPUT_FEEDBACK" else "")
        grouped[(record["category"], *(identity[k] for k in IDENTITY), feedback_schema)].append(record)
    flags = []
    if not records:
        flags.append("INSUFFICIENT_EVIDENCE")
    if rotated:
        flags.append("ROTATION_OR_EVICTION_REPORTED")
    if len({r["identity"]["buildSha"] for r in records}) > 1:
        flags.append("MIXED_BUILDS")
    capture = capture or {}
    sparse = capture.get("mode") == "SOAK"
    if sparse:
        flags.append("SPARSE_SOAK_NOT_CONTINUOUS")
    if capture and (capture.get("state") != "COMPLETE"
                    or capture.get("elapsedMs", 0) < capture.get("requestedMs", 0)):
        flags.append("CAPTURE_INCOMPLETE")
    if capture.get("eventOmittedRecords", 0):
        flags.append("SOAK_EVENT_OMISSIONS")
    if capture.get("summaryOmittedRecords", 0):
        flags.append("SOAK_SUMMARY_OMISSIONS")
    if len({r["metrics"].get("inputFeedbackSchema", "UNKNOWN")
            for r in records if r["category"] == "INPUT_FEEDBACK"}) > 1:
        flags.append("MIXED_INPUT_FEEDBACK_SCHEMAS")
    return {
        "schemaVersion": SCHEMA, "reports": len(records), "flags": flags,
        "actualPresentedFps": "UNKNOWN", "causalInputToDisplay": "UNKNOWN",
        "scope": "transport counters; generation labels identify report-time geometry; output attribution is not exact",
        "quantilePolicy": "median/max of reported overlapping window quantiles; never pooled percentiles",
        "capture": capture,
        "deviceAcceptance": "NOT_ESTABLISHED",
        "groups": [summarize_group(group, sparse) for _, group in sorted(grouped.items())],
    }


def compare(candidate, baseline, workload, baseline_workload):
    if not workload or workload != baseline_workload:
        return {"status": "INSUFFICIENT_EVIDENCE", "reason": "explicit matching workload labels required"}
    def eligible(summary):
        return [g for g in summary["groups"] if g["category"] == "NATIVE_PLANE"
                and g["surfacePostRateWindows"] >= 5 and not g["gpuSubmissionObserved"] and not (
                    set(g["flags"]) & {"UNKNOWN_IDENTITY", "COUNTER_RESET", "SAMPLE_GAP",
                                      "NON_MONOTONIC_SAMPLE_TIME", "MISSING_MONOTONIC_SAMPLE_TIME",
                                      "OUTPUT_REVISION_UNKNOWN", "MIXED_OUTPUT_REVISIONS"})]
    new, old = eligible(candidate), eligible(baseline)
    if any(g["gpuSubmissionObserved"] for summary in (candidate, baseline) for g in summary["groups"]):
        return {"status": "INSUFFICIENT_EVIDENCE", "reason": "GPU submissions observed; CPU-only comparison ineligible"}
    if len(new) != 1 or len(old) != 1 or candidate["flags"] or baseline["flags"]:
        return {"status": "INSUFFICIENT_EVIDENCE", "reason": "need one complete comparable group per export"}
    if sum(g["category"] == "NATIVE_PLANE" for g in candidate["groups"]) != 1 or \
            sum(g["category"] == "NATIVE_PLANE" for g in baseline["groups"]) != 1:
        return {"status": "INSUFFICIENT_EVIDENCE", "reason": "mixed generation or transport groups"}
    before, after = old[0]["surfacePostFpsMedian"], new[0]["surfacePostFpsMedian"]
    return {"status": "DESCRIPTIVE_ONLY", "surfacePostFpsBefore": before,
            "surfacePostFpsAfter": after, "surfacePostFpsDelta": after - before,
            "reason": "operator-labelled workload and stable observed output revision within each export; "
                      "not proof of exact output attribution, physical or causal latency improvement"}


CAPTURE_FIELDS = ("elapsedMs", "requestedMs", "records", "omittedRecords", "appWideDroppedSinceStart",
                  "firstRecordMs", "lastRecordMs", "sampleIntervalMs", "filteredRecords", "eventRecords",
                  "eventOmittedRecords", "eventFirstMs", "eventLastMs", "totalOccupiedBytes",
                  "summaryRecords", "summaryOccupiedBytes", "summaryOmittedRecords", "summaryFirstMs", "summaryLastMs")


SCENES = {"MIXED", "FULLSCREEN_VIDEO", "FULLSCREEN_CUTS", "WINDOWED_VIDEO", "STATIC", "SCROLL", "INTERACTIVE"}


def scene_for(markers, start, end):
    """Do not assign a whole observation to the scene visible only at the end."""
    if not markers or start is None or end is None:
        return "UNLABELLED"
    scene = "UNLABELLED"
    for point, name in markers:
        if point <= start:
            scene = name
        elif point < end:
            return "TRANSITION"
    return scene


def gpu_windows(paths):
    """Merge overlapping exports by exact transport identity and monotonic timestamp."""
    unique = {}
    for path in paths:
        records, _, capture = read_capture(path)
        for row in records:
            if row["category"] != "NATIVE_SOAK":
                continue
            m = row["metrics"]
            identity = tuple(row["identity"][k] for k in IDENTITY)
            now, dt = m.get("sampledAtNs"), m.get("elapsedNs", 0)
            if ("UNKNOWN" in identity or now is None or not 0 < dt <= MAX_SOAK_WINDOW_NS or now < dt):
                continue
            key = identity, now
            scene = scene_for(capture.get("scenes"), now - dt, now)
            if key in unique:
                previous, old = unique[key]
                if previous != m:
                    raise ValueError("Conflicting observations at the same transport timestamp")
                if scene == "UNLABELLED":
                    scene = old
                elif old not in ("UNLABELLED", scene):
                    raise ValueError("Conflicting workload markers")
            unique[key] = m, scene
    last_end = {}
    for (identity, now), (m, scene) in sorted(unique.items()):
        dt = m["elapsedNs"]
        start = now - dt
        overlap = start < last_end.get(identity, 0)
        last_end[identity] = now
        submits, size = m.get("gpuSubmitsDelta"), m.get("gpuUploadBytesDelta")
        eligible = (not overlap and m.get("visibleAtEnd") is True and m.get("outputRevision", 0) > 0
                    and m.get("observedIdentityOrVisibilityChanges") == 0 and m.get("gpuSoak") == "transport"
                    and submits is not None and scene != "TRANSITION")
        gaps, long_gaps = m.get("gpuIntervalsDelta"), m.get("gpuOver50msDelta")
        valid_gaps = eligible and gaps is not None and gaps > 0 and long_gaps is not None and 0 <= long_gaps <= gaps
        yield {**dict(zip(IDENTITY, identity)), "outputRevision": m.get("outputRevision"),
               "renderProfileAtEnd": m.get("renderProfile", "UNKNOWN"),
               "presentationLimitFpsAtEnd": m.get("presentationLimitFps"),
               "gpuIntervals": gaps, "gpuOver50ms": long_gaps,
               "gpuOver50msPercent": 100 * long_gaps / gaps if valid_gaps else None,
               "scene": scene, "startNs": start, "endNs": now, "elapsedNs": dt, "eligible": eligible,
               "gpuSubmits": submits, "gpuAcceptedPerSecond": submits * 1e9 / dt if eligible else None,
               "gpuUploadBytes": size, "bytesPerSubmit": size / submits if submits and size is not None else None,
               "commits": m.get("commitsDelta"), "noDamage": m.get("noDamageSkippedDelta"),
               "failures": m.get("failuresDelta"), "rejected": m.get("gpuRejectedDelta")}


def read_capture(path):
    records, rotated, capture = [], False, {}
    markers = []
    with path.open(encoding="utf-8", errors="replace") as source:
        for line in source:
            if re.match(r"(?:Evicted Segments|Rotations) This Run:\s*[1-9]\d*", line):
                rotated = True
            if line.startswith("Capture Scene: "):
                match = re.fullmatch(r"Capture Scene: sampledAtNs=(\d{1,19}) scene=([A-Z_]+)", line.strip())
                if not match or match[2] not in SCENES or len(markers) >= 64:
                    raise ValueError("Invalid capture scene")
                point = int(match[1])
                if markers and point < markers[-1][0]:
                    raise ValueError("Out of order scene markers")
                markers.append((point, match[2]))
            if line.startswith("Capture Status: "):
                fields = dict(KV.findall(line))
                capture = {key: n for key in CAPTURE_FIELDS
                           if (n := numeric(fields.get(key))) is not None}
                if fields.get("mode") == "SOAK":
                    capture["mode"] = "SOAK"
                if fields.get("state") in ("RUNNING", "COMPLETE", "EMPTY"):
                    capture["state"] = fields["state"]
                if any(capture.get(k, 0) > 0 for k in
                       ("omittedRecords", "eventOmittedRecords", "summaryOmittedRecords", "appWideDroppedSinceStart")):
                    rotated = True
            if re.match(r"Dropped This Run:\s*[1-9]\d*", line):
                rotated = True
            record = parse_line(line)
            if record:
                records.append(record)
    if markers:
        capture["scenes"] = markers
    return records, rotated, capture


def read_file(path):
    records, rotated, _ = read_capture(path)
    return records, rotated


def markdown(summary, out):
    print("# VNC performance report", file=out)
    print("\nActual presented FPS and causal input-to-display: UNKNOWN.", file=out)
    print("\n" + summary["quantilePolicy"] + ".", file=out)
    if summary["flags"]:
        print("\nFlags: " + ", ".join(summary["flags"]), file=out)
    print("\nDevice acceptance: NOT ESTABLISHED (requires controlled device evidence).", file=out)
    if summary["capture"]:
        print("\nCapture metadata: " + json.dumps(summary["capture"], sort_keys=True), file=out)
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
        if group["sampledPostRateReports"]:
            print(f"- Sampled reported Post rate median: {group['sampledPostFpsMedian']:.2f} FPS "
                  f"({group['sampledPostRateReports']} reports; not continuous active-workload FPS)", file=out)
        if group["sampledGpuSubmitRateReports"]:
            print(f"- Sampled GPU accepted submission median: {group['sampledGpuSubmitFpsMedian']:.2f} FPS "
                  f"({group['sampledGpuSubmitRateReports']} reports; not active-renderer or physical display FPS)", file=out)
        if "gpuReplayEvidence" in group:
            print("- GPU transfer replay evidence: " + json.dumps(group["gpuReplayEvidence"], sort_keys=True), file=out)
        if "blockEvidence" in group:
            print("- Large MVS Full tile coverage " + json.dumps(group["blockEvidence"], sort_keys=True), file=out)
        if "gpuRouteEvidence" in group:
            print("- GPU route evidence: " + json.dumps(group["gpuRouteEvidence"], sort_keys=True), file=out)
        if "soakWindows" in group:
            print("- Soak transport window evidence: " + json.dumps(group["soakWindows"], sort_keys=True), file=out)
        if group["category"] == "FRAME_PERFORMANCE":
            rates = {key: group["lastReport"][key] for key in (
                "configuredPresentationFixedFps", "configuredPresentationMaximumFps",
                "configuredPresentationAutoCapFps", "presentationTargetFps",
                "sampledEffectivePresentationLimitFps") if key in group["lastReport"]}
            if rates:
                print("- Last reported rate policy (0 configured = automatic; effective limit sampled): "
                      + json.dumps(rates, sort_keys=True), file=out)
        if "sampledSoakPhases" in group:
            print("- Sparse phase evidence (not continuous or paired): " +
                  json.dumps(group["sampledSoakPhases"], sort_keys=True), file=out)
        if "sampledPostCpuEvidence" in group:
            print("- Sampled Post CPU evidence: " +
                  json.dumps(group["sampledPostCpuEvidence"], sort_keys=True), file=out)
        if "inputFeedbackSchema" in group:
            print(f"- Input feedback schema: {group['inputFeedbackSchema']}", file=out)
        for name, q in group["reportedWindowP99"].items():
            print(f"- {name} P99: median reported {q['medianReportedUs']} us, "
                  f"max reported {q['maxReportedUs']} us ({q['reports']} reports)", file=out)
    if "comparison" in summary:
        print("\nComparison: " + json.dumps(summary["comparison"], sort_keys=True), file=out)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("log", type=Path)
    parser.add_argument("--overlap", action="append", type=Path, default=[],
                        help="additional export from the same experiment for --format windows")
    parser.add_argument("--baseline", type=Path)
    parser.add_argument("--workload", help="operator label including device/geometry/encoding/quality/network/FPS")
    parser.add_argument("--baseline-workload")
    parser.add_argument("--format", choices=("markdown", "json", "jsonl", "csv", "windows"), default="markdown")
    args = parser.parse_args()
    if args.format == "windows":
        if args.baseline:
            parser.error("window export cannot compare builds")
        windows = list(gpu_windows([args.log, *args.overlap]))
        if not windows:
            parser.error("no timestamped soak windows with complete identity")
        writer = csv.DictWriter(sys.stdout, fieldnames=list(windows[0]))
        writer.writeheader()
        writer.writerows(windows)
        return
    if args.overlap:
        parser.error("--overlap requires --format windows")
    records, rotated, capture = read_capture(args.log)
    summary = report(records, rotated, capture)
    if args.baseline:
        old, old_rotated, old_capture = read_capture(args.baseline)
        summary["comparison"] = compare(summary, report(old, old_rotated, old_capture), args.workload, args.baseline_workload)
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
