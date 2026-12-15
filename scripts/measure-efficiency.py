#!/usr/bin/env python3
"""Integrate external meter traces; never attest device, display or release gates."""
import argparse
import csv
import json
import math
import re
import statistics
from datetime import datetime
from pathlib import Path


def require(condition, message):
    if not condition:
        raise ValueError(message)


def utc(value):
    require(isinstance(value, str) and value.endswith("Z"), "timestamps must be ISO UTC (Z)")
    return datetime.fromisoformat(value[:-1] + "+00:00").timestamp()


def measure(path, start, end, maximum_gap):
    with path.open(newline="", encoding="utf-8") as stream:
        rows = csv.DictReader(stream)
        require(rows.fieldnames == ["utc", "watts"], f"{path}: expected utc,watts")
        points = [(utc(row["utc"]), float(row["watts"])) for row in rows]
    require(len(points) >= 2 and points[0][0] <= start < end <= points[-1][0],
            f"{path}: trace does not bracket window")
    require(all(math.isfinite(w) and w >= 0 for _, w in points), f"{path}: invalid watts")
    joules = 0
    for (left, watts_left), (right, watts_right) in zip(points, points[1:]):
        gap = right - left
        require(gap > 0, f"{path}: timestamps must increase")
        low, high = max(left, start), min(right, end)
        if low >= high:
            continue
        require(gap <= maximum_gap, f"{path}: meter gap {gap:g} s exceeds limit")
        change = watts_right - watts_left
        joules += (high - low) * (watts_left + change * ((low + high) / 2 - left) / gap)
    require(joules > 0, f"{path}: zero measured energy")
    return joules / 3600


def analyze(manifest_path):
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    require(manifest["kind"] in {"meter", "synthetic"}, "kind must be meter or synthetic")
    revisions = manifest["sha"]
    require(all(re.fullmatch(r"[0-9a-f]{40}", revisions[k]) for k in ("base", "candidate"))
            and revisions["base"] != revisions["candidate"], "distinct exact source SHAs required")
    gap, uncertainty = manifest["max_gap_s"], manifest["meter_uncertainty_pct"] / 100
    require(0 < gap <= 10 and 0 < uncertainty < .2, "invalid gap or meter uncertainty")
    result = {"kind": manifest["kind"], "scope": "energy only; never a release verdict", "scenes": {}}
    all_windows = []
    for scene, goal in (("static", .10), ("full", .05)):
        pairs = manifest["scenes"][scene]
        require(len(pairs) >= 3, f"{scene}: at least three pairs required")
        ratios, details = [], []
        last_end, previous, condition = 0, None, None
        for pair in pairs:
            require(len(pair) == 2, f"{scene}: two runs per pair required")
            arms = tuple(run["arm"] for run in pair)
            require(set(arms) == {"base", "candidate"} and arms != previous,
                    f"{scene}: alternate AB and BA")
            previous = arms
            condition = pair[0]["condition"] if condition is None else condition
            require(condition and pair[0]["condition"] == pair[1]["condition"] == condition,
                    f"{scene}: unmatched condition records")
            if scene == "full":
                require(type(pair[0]["work"]) is int and pair[0]["work"] > 0
                        and pair[0]["work"] == pair[1]["work"], "full: source work counts must match")
            values = {}
            duration = None
            for run in pair:
                arm = run["arm"]
                require(run["sha"] == revisions[arm], f"{scene}: mismatched source SHA")
                start, end = utc(run["start"]), utc(run["end"])
                seconds = end - start
                require(start >= last_end and seconds >= (7200 if scene == "full" else 1800),
                        f"{scene}: runs must be chronologically disjoint and long enough")
                require(duration is None or duration == seconds, f"{scene}: run durations differ")
                duration, last_end = seconds, end
                all_windows.append((start, end))
                wh = measure(manifest_path.parent / run["trace"], start, end, gap)
                values[arm] = {"Wh": wh, "meanW": wh * 3600 / seconds}
            metric = "meanW" if scene == "static" else "Wh"
            ratio = values["candidate"][metric] / values["base"][metric]
            ratios.append(ratio)
            details.append({"order": arms, "seconds": duration, "measurements": values, "ratio": ratio})
        median = statistics.median(ratios)
        worst = max(ratios)
        upper = worst * (1 + uncertainty) / (1 - uncertainty)
        calculated = upper <= 1 - goal
        result["scenes"][scene] = {"pairs": details, "median_savings_pct": 100 * (1 - median),
                                  "conservative_savings_pct": 100 * (1 - upper),
                                  "energy_threshold_met": calculated if manifest["kind"] == "meter" else None}
    ordered = sorted(all_windows)
    require(all(a[1] <= b[0] for a, b in zip(ordered, ordered[1:])), "windows overlap across scenes")
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    args = parser.parse_args()
    try:
        print(json.dumps(analyze(args.manifest), indent=2, allow_nan=False))
    except (ValueError, KeyError, TypeError, OSError) as error:
        parser.exit(2, f"invalid measurement: {error}\n")


if __name__ == "__main__":
    main()
