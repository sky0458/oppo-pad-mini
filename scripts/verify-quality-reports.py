#!/usr/bin/env python3
"""Enforce coverage modules and compare concrete PMD findings with their reviewed baseline."""
import argparse
import collections
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
from xml.etree import ElementTree
import zipfile


def coverage(report, output, modules):
    root = ElementTree.parse(report).getroot()
    if root.tag != "report":
        raise ValueError("Expected a JaCoCo report")
    items = root.findall("./package/class")
    classes = {item.attrib["name"]: item for item in items}
    if len(classes) != len(items):
        raise ValueError("JaCoCo report contains duplicate classes")
    lines = ["| Module | Line | Branch | Missed branches | Gate |",
             "| --- | ---: | ---: | ---: | --- |"]
    failed = False
    instruction_covered, instruction_missed = 0, 0
    for module in modules:
        name = module.replace(".", "/")
        if name not in classes:
            lines.append(f"| {module} | — | — | — | MISSING |")
            failed = True
            continue
        counters = collections.defaultdict(lambda: [0, 0])
        for qualified, item in classes.items():
            if qualified != name and not qualified.startswith(name + "$"):
                continue
            for counter in item.findall("counter"):
                totals = counters[counter.attrib["type"]]
                covered, missed = int(counter.attrib["covered"]), int(counter.attrib["missed"])
                if min(covered, missed) < 0:
                    raise ValueError("Negative JaCoCo coverage counter")
                totals[0] += covered
                totals[1] += missed
        line, branch = counters["LINE"], counters["BRANCH"]
        instruction_covered += counters["INSTRUCTION"][0]
        instruction_missed += counters["INSTRUCTION"][1]
        line_ok = sum(line) > 0 and line[0] * 10 >= sum(line) * 9
        branch_ok = sum(branch) == 0 or branch[0] * 10 >= sum(branch) * 9
        passed = line_ok and branch_ok and sum(counters["INSTRUCTION"]) > 0
        failed |= not passed
        line_text = f"{line[0] * 100 / sum(line):.2f}%" if sum(line) else "—"
        branch_text = f"{branch[0] * 100 / sum(branch):.2f}%" if sum(branch) else "N/A"
        lines.append(f"| {module.rsplit('.', 1)[-1]} | {line_text} | {branch_text} | {branch[1]} | "
                     f"{'PASS' if passed else 'FAIL'} |")
    total_instructions = instruction_covered + instruction_missed
    if total_instructions:
        instruction_ok = instruction_covered * 10 >= total_instructions * 9
        failed |= not instruction_ok
        lines += ["", f"Core instructions {100 * instruction_covered / total_instructions:.2f}% "
                  f"({instruction_covered}/{total_instructions}) · {'PASS' if instruction_ok else 'FAIL'}"]
    output.parent.mkdir(parents=True, exist_ok=True)
    result = "\n".join(lines) + "\n"
    output.write_text(result, encoding="utf-8")
    print(result, end="")
    return int(failed)


def pmd_findings(report):
    tree = ElementTree.parse(report)
    if tree.getroot().tag.rsplit("}", 1)[-1] != "pmd":
        raise ValueError("Expected a PMD report")
    findings = collections.Counter()
    errors = tree.findall(".//{*}error") + tree.findall(".//{*}configerror")
    if errors:
        raise ValueError("PMD diagnostics contain analysis or configuration errors")
    for source in tree.findall("{*}file"):
        filename = source.attrib["name"].replace("\\", "/").split("/src/main/java/")[-1]
        for issue in source.findall("{*}violation"):
            key = (filename, issue.attrib["rule"], issue.get("class", ""),
                   issue.get("method", ""), " ".join("".join(issue.itertext()).split()))
            findings["\t".join(key)] += 1
    return findings


COMPLEXITY_METRIC = re.compile(
    r"(?<=complexity of )\d+|(?<=line count of )\d+|(?<=highest )\d+|(?<=Highest = )\d+"
)


def complexity_member(finding):
    path, rule, class_name, method, message = finding.split("\t", 4)
    metrics = tuple(int(value) for value in COMPLEXITY_METRIC.findall(message))
    return (path, rule, class_name, method, COMPLEXITY_METRIC.sub("?", message)), metrics


def regressions(current, allowed):
    historical = collections.defaultdict(dict)
    for finding, count in allowed.items():
        member, limits = complexity_member(finding)
        historical[member][limits] = count
    grouped = collections.defaultdict(list)
    for finding in current.elements():
        member, metrics = complexity_member(finding)
        grouped[member].append((finding, metrics))
    unexpected = collections.Counter()
    for member, findings in grouped.items():
        limits = historical.get(member, {})
        # Previous measurements of the same member describe one reviewed finding.
        # Reductions stay within its limits. Increasing the number of occurrences still fails.
        allowed_count = max(limits.values(), default=0)
        acceptable = 0
        for finding, metrics in findings:
            if any(all(actual <= maximum for actual, maximum in zip(metrics, cap)) for cap in limits):
                acceptable += 1
                if acceptable <= allowed_count:
                    continue
            unexpected[finding] += 1
    return unexpected


def pmd(report, exceptions):
    current = pmd_findings(report)
    allowed = collections.Counter(
        line for line in exceptions.read_text(encoding="utf-8").splitlines()
        if line and not line.startswith("#")
    )
    unexpected = regressions(current, allowed)
    for issue in sorted(unexpected.elements()):
        print(issue, file=sys.stderr)
    print(f"PMD findings: {sum(current.values())} total, {sum(unexpected.values())} outside the baseline")
    return int(bool(unexpected))


def apk_identity(apk, expected):
    try:
        with zipfile.ZipFile(apk) as archive:
            identity = json.loads(archive.read("assets/external-vnc-build.json"))
    except (zipfile.BadZipFile, KeyError) as invalid:
        raise ValueError("APK is missing its build identity asset") from invalid
    for field in ("applicationId", "versionCode", "versionName", "commitSha"):
        if identity[field] != expected[field]:
            raise ValueError(f"APK build identity differs in {field}")
    if not identity["buildTime"] or not identity["buildType"] or identity["worktree"] not in ("CLEAN", "DIRTY", "UNKNOWN"):
        raise ValueError("Incomplete APK build identity")
    return identity


def metadata(output, gradle_version, apk_metadata, source_sha=None):
    artifact = json.loads(apk_metadata.read_text(encoding="utf-8"))
    version = artifact["elements"][0]
    apk = apk_metadata.with_name(version["outputFile"])
    commit = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    control_sha = os.environ.get("GITHUB_SHA")
    # Selective jobs check out an explicitly planned immutable source, not
    # the control-branch commit that triggered the workflow.
    expected = source_sha if source_sha is not None else control_sha
    if source_sha is not None and (len(source_sha) != 40
            or any(c not in "0123456789abcdef" for c in source_sha)):
        raise ValueError("Expected a full immutable source SHA")
    if expected and commit != expected:
        raise ValueError("The checked-out SHA differs from the expected source SHA")
    java_output = subprocess.run(["java", "-version"], capture_output=True, text=True, check=True)
    version_lines = (java_output.stdout + java_output.stderr).splitlines()
    java = next((line for line in version_lines if line.startswith(("openjdk version ", "java version "))), None)
    if java is None:
        raise ValueError("Could not identify the Java runtime version")
    server = os.environ.get("GITHUB_SERVER_URL")
    repository = os.environ.get("GITHUB_REPOSITORY")
    run = os.environ.get("GITHUB_RUN_ID")
    data = {
        "commitSha": commit,
        "workflowCommitSha": control_sha,
        "branch": os.environ.get("GITHUB_HEAD_REF") or os.environ.get("GITHUB_REF_NAME")
        or subprocess.check_output(["git", "branch", "--show-current"], text=True).strip(),
        "workflowRunId": run,
        "workflowRunUrl": f"{server}/{repository}/actions/runs/{run}" if run else None,
        "javaVersion": java, "gradleVersion": gradle_version,
        "applicationId": artifact["applicationId"], "versionName": version["versionName"],
        "versionCode": version["versionCode"],
        "apkSize": apk.stat().st_size, "apkSha256": sha256(apk),
    }
    data["apkBuildIdentity"] = apk_identity(apk, data)
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
    return 0


def sha256(path):
    with path.open("rb") as artifact:
        return hashlib.file_digest(artifact, "sha256").hexdigest()


REQUIRED = (
    "test-results/testDebugUnitTest/TEST-io.github.externalvnc.ArchitectureRulesTest.xml",
    "reports/tests/testDebugUnitTest/index.html",
    "reports/jacoco/jacocoTestDebugUnitTestReport/html/index.html",
    "reports/jacoco/jacocoTestDebugUnitTestReport/jacocoTestDebugUnitTestReport.xml",
    "reports/checkstyle/main.html", "reports/checkstyle/main.xml",
    "reports/pmd/main.html", "reports/pmd/main.xml",
    "reports/pmd/complexityMain.html", "reports/pmd/complexityMain.xml",
    "reports/spotbugs/debug.html", "reports/spotbugs/debug.xml",
    "reports/lint-results-debug.html", "reports/lint-results-debug.xml",
    "reports/quality/core-coverage-summary.md", "reports/quality/build-metadata.json",
    "outputs/apk/debug/output-metadata.json", "outputs/apk/debug/app-debug.apk",
)


def verify_build(build, expected_sha, expected_run=None):
    for name in REQUIRED:
        report = build / name
        if not report.is_file() or report.stat().st_size == 0:
            raise ValueError(f"Missing or empty required build output {name}")
    metadata_file = build / "reports/quality/build-metadata.json"
    artifact = json.loads(metadata_file.read_text(encoding="utf-8"))
    if artifact["commitSha"] != expected_sha or artifact["workflowRunId"] != expected_run:
        raise ValueError("Build metadata has a different commit SHA or workflow run")
    output = json.loads((build / "outputs/apk/debug/output-metadata.json").read_text(encoding="utf-8"))
    for field, expected in (("applicationId", output["applicationId"]),
                            ("versionCode", output["elements"][0]["versionCode"]),
                            ("versionName", output["elements"][0]["versionName"])):
        if artifact[field] != expected:
            raise ValueError(f"Inconsistent APK metadata for {field}")
    apk = build / "outputs/apk/debug/app-debug.apk"
    if artifact["apkSize"] != apk.stat().st_size or artifact["apkSha256"] != sha256(apk):
        raise ValueError("APK contents differ from build metadata")
    identity = apk_identity(apk, artifact)
    if identity != artifact["apkBuildIdentity"] or (expected_run and identity["worktree"] != "CLEAN"):
        raise ValueError("APK build provenance differs from the expected clean build")
    suites = list((build / "test-results/testDebugUnitTest").glob("TEST-*.xml"))
    total_tests = 0
    for suite in suites:
        result = ElementTree.parse(suite).getroot()
        total_tests += int(result.attrib["tests"])
        if any(int(result.attrib[field]) for field in ("errors", "failures", "skipped")):
            raise ValueError(f"Test suite has failures, errors or unaccounted skips: {suite.name}")
    if total_tests <= 0:
        raise ValueError("JUnit reported no executed tests")
    return 0


def gradle_failure_details(log):
    """Extract the bounded Gradle cause when a build ends before test reports exist."""
    sections = log.split("* What went wrong:")[1:]
    details = []
    for section in sections:
        for line in section.split("* Try:", 1)[0].splitlines():
            if not line.strip():
                continue
            # Keep URL hosts and paths while dropping potential user-info and signed queries.
            line = re.sub(r"(https?://)[^/@\s]+@", r"\1[redacted]@", line)
            line = re.sub(r"(https?://[^?\s]+)\?[^\s]+", r"\1", line)
            details.append(line.strip()[:240])
            if len(details) >= 6:
                return details
    return details


def workflow_summary(log, build, destination):
    lines = ["## Android quality checks", ""]
    if log.is_file():
        log_text = log.read_text(errors="replace")
        failures = [line.removeprefix("> Task ").removesuffix(" FAILED")
                    for line in log_text.splitlines()
                    if line.startswith("> Task ") and line.endswith(" FAILED")]
        if failures:
            lines.append("Failed Gradle tasks · " + ", ".join(failures))
    files = sorted((build / "test-results/testDebugUnitTest").glob("TEST-*.xml"))
    if files:
        suites = [ElementTree.parse(source).getroot() for source in files]
        totals = {key: sum(int(suite.get(key, 0)) for suite in suites)
                  for key in ("tests", "failures", "errors", "skipped")}
        lines.append("JUnit · " + ", ".join(f"{count} {key}" for key, count in totals.items()))
        for suite in suites:
            for case in suite.findall("testcase"):
                if case.find("failure") is not None or case.find("error") is not None:
                    lines.append(f"Failed test · {case.get('classname')}.{case.get('name')}")
    else:
        lines.append("JUnit XML unavailable")
        if log.is_file():
            lines.extend(gradle_failure_details(log_text))
    table = build / "reports/quality/core-coverage-summary.md"
    lines.extend(["", table.read_text(encoding="utf-8").strip() if table.is_file()
                  else "JaCoCo core coverage summary unavailable"])
    summary = "\n".join(lines) + "\n"
    with destination.open("a", encoding="utf-8") as output:
        output.write(summary)
    annotation = summary.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
    print(f"::notice title=Android quality summary::{annotation}")
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    coverage_args = commands.add_parser("coverage")
    coverage_args.add_argument("report", type=Path)
    coverage_args.add_argument("output", type=Path)
    coverage_args.add_argument("modules", nargs="+")
    pmd_args = commands.add_parser("pmd")
    pmd_args.add_argument("report", type=Path)
    pmd_args.add_argument("exceptions", type=Path)
    metadata_args = commands.add_parser("metadata")
    metadata_args.add_argument("output", type=Path)
    metadata_args.add_argument("gradle_version")
    metadata_args.add_argument("apk", type=Path)
    metadata_args.add_argument("--source-sha")
    verify_args = commands.add_parser("verify-build")
    verify_args.add_argument("build", type=Path)
    verify_args.add_argument("expected_sha")
    verify_args.add_argument("--run")
    summary_args = commands.add_parser("workflow-summary")
    summary_args.add_argument("log", type=Path)
    summary_args.add_argument("build", type=Path)
    summary_args.add_argument("destination", type=Path)
    args = parser.parse_args()
    if args.command == "coverage":
        return coverage(args.report, args.output, args.modules)
    if args.command == "pmd":
        return pmd(args.report, args.exceptions)
    if args.command == "workflow-summary":
        return workflow_summary(args.log, args.build, args.destination)
    if args.command == "verify-build":
        return verify_build(args.build, args.expected_sha, args.run)
    return metadata(args.output, args.gradle_version, args.apk, args.source_sha)


if __name__ == "__main__":
    sys.exit(main())
