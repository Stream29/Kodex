"""Require nonempty, successful JUnit XML in every expected test-task directory."""

import argparse
from pathlib import Path
import sys
import xml.etree.ElementTree as ET


def executed_cases(report):
    root = ET.parse(report).getroot()
    if root.tag not in ("testsuite", "testsuites"):
        raise ValueError(f"unexpected XML root {root.tag!r}")
    for suite in root.iter():
        if suite.tag not in ("testsuite", "testsuites"):
            continue
        for name in ("failures", "errors", "skipped", "disabled"):
            if int(suite.get(name, "0")) != 0:
                raise ValueError(f"{suite.get('name', suite.tag)} reports {name}={suite.get(name)}")
    cases = list(root.iter("testcase"))
    for case in cases:
        for status in ("failure", "error", "skipped", "disabled"):
            if case.find(status) is not None:
                raise ValueError(f"{case.get('name', 'testcase')} has <{status}>")
    for suite in root.iter():
        if suite.tag in ("testsuite", "testsuites") and "tests" in suite.attrib:
            if int(suite.attrib["tests"]) != sum(1 for _ in suite.iter("testcase")):
                raise ValueError(f"{suite.get('name', suite.tag)} test count does not match its testcase elements")
    return len(cases)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--minimum", type=int, default=1, help="minimum total executed tests (at least 1)")
    parser.add_argument("results", type=Path, nargs="+", help="expected report directories or individual XML files")
    args = parser.parse_args()
    if args.minimum < 1:
        parser.error("--minimum must be at least 1")

    total = 0
    problems = []
    for source in dict.fromkeys(path.resolve() for path in args.results):
        reports = sorted(source.glob("TEST-*.xml")) if source.is_dir() else [source] if source.is_file() else []
        count = 0
        for report in reports:
            try:
                count += executed_cases(report)
            except (OSError, ET.ParseError, ValueError) as error:
                problems.append(f"{report}: {error}")
        if not count:
            problems.append(f"{source}: no executed tests")
        total += count
    if total < args.minimum:
        problems.append(f"executed {total} tests, expected at least {args.minimum}")
    if problems:
        print("\n".join(problems), file=sys.stderr)
        return 1
    print(f"JUnit XML audit: {total} executed; 0 failures, errors or skips (minimum {args.minimum}).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
