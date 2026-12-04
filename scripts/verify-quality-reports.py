#!/usr/bin/env python3
"""Enforce coverage modules and compare concrete PMD findings with their reviewed baseline."""
import argparse
import collections
import json
import os
from pathlib import Path
import subprocess
import sys
from xml.etree import ElementTree


def coverage(report, output, modules):
    classes = {item.attrib["name"]: item for item in ElementTree.parse(report).findall("./package/class")}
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
                totals[0] += int(counter.attrib["covered"])
                totals[1] += int(counter.attrib["missed"])
        line, branch = counters["LINE"], counters["BRANCH"]
        instruction_covered += counters["INSTRUCTION"][0]
        instruction_missed += counters["INSTRUCTION"][1]
        line_ok = sum(line) > 0 and line[0] * 10 >= sum(line) * 9
        branch_ok = sum(branch) == 0 or branch[0] * 10 >= sum(branch) * 9
        passed = line_ok and branch_ok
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


def pmd(report, exceptions):
    current = pmd_findings(report)
    allowed = collections.Counter(
        line for line in exceptions.read_text(encoding="utf-8").splitlines()
        if line and not line.startswith("#")
    )
    unexpected = current - allowed
    for issue in sorted(unexpected.elements()):
        print(issue, file=sys.stderr)
    print(f"PMD findings: {sum(current.values())} total, {sum(unexpected.values())} outside the baseline")
    return int(bool(unexpected))


def metadata(output, gradle_version, apk):
    artifact = json.loads(apk.read_text(encoding="utf-8"))
    version = artifact["elements"][0]
    commit = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    expected = os.environ.get("GITHUB_SHA")
    if expected and commit != expected:
        raise ValueError("The checked-out SHA differs from the workflow SHA")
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
        "branch": os.environ.get("GITHUB_HEAD_REF") or os.environ.get("GITHUB_REF_NAME")
        or subprocess.check_output(["git", "branch", "--show-current"], text=True).strip(),
        "workflowRunId": run,
        "workflowRunUrl": f"{server}/{repository}/actions/runs/{run}" if run else None,
        "javaVersion": java, "gradleVersion": gradle_version,
        "applicationId": artifact["applicationId"], "versionName": version["versionName"],
        "versionCode": version["versionCode"],
    }
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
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
    args = parser.parse_args()
    if args.command == "coverage":
        return coverage(args.report, args.output, args.modules)
    if args.command == "pmd":
        return pmd(args.report, args.exceptions)
    return metadata(args.output, args.gradle_version, args.apk)


if __name__ == "__main__":
    sys.exit(main())
