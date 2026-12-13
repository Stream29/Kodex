"""Require nonempty, successful JUnit XML in every expected test-task directory.

Supports exact leaf-case manifest verification (--expected-cases), diagnostic
suite verification (--expected-suites), scoped deduplication (--no-duplicates
scoped to (task, target, lane, classname, name)), and pairwise disjoint slice
plus union auditing (--disjoint-groups).

Manifest formats (UTF-8; blank lines and lines starting with '#' are ignored):
  --expected-cases:  <classname><TAB><name>
  --expected-suites: <suite-name>
"""
from __future__ import annotations

import argparse
from collections import Counter
from dataclasses import dataclass
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET


_KNOWN_TARGET_PREFIXES = (
    "iosSimulatorArm64",
    "macosArm64",
    "macosX64",
    "linuxArm64",
    "linuxX64",
    "mingwX64",
    "wasmWasi",
    "wasmJs",
    "iosArm64",
    "iosX64",
    "androidUnit",
    "jvm",
    "js",
)

_KGP_TARGET_SUFFIX_RE = re.compile(
    r"\s*\[(?:"
    + "|".join(_KNOWN_TARGET_PREFIXES)
    + r")(?:,\s*[^\]]+)?\]$"
)


@dataclass(frozen=True)
class ExecutedCase:
    classname: str
    name: str
    suite: str
    report: Path


@dataclass(frozen=True)
class DedupScope:
    task: str
    target: str
    lane: str


def normalize_identifier(value: str) -> str:
    return value.replace("\u00a0", " ").replace("\r\n", "\n").replace("\r", "\n").strip()


def normalize_case_or_suite_name(value: str) -> str:
    normalized = normalize_identifier(value)
    stripped = _KGP_TARGET_SUFFIX_RE.sub("", normalized).strip()
    return stripped or normalized


def infer_target(task_dir_name: str) -> str:
    if task_dir_name == "test" or task_dir_name.endswith("JvmTest") or task_dir_name in (
        "storageIntegrationTest",
        "staticWebTest",
        "staticWebStorageTest",
    ):
        return "jvm"
    for prefix in _KNOWN_TARGET_PREFIXES:
        if task_dir_name == prefix:
            return prefix
        if task_dir_name.startswith(prefix) and len(task_dir_name) > len(prefix):
            next_char = task_dir_name[len(prefix)]
            if next_char.isupper() or next_char in ("-", "_"):
                return prefix
    return task_dir_name


def derive_scope(report_path: Path, lane: str) -> DedupScope:
    report_dir = report_path.resolve().parent
    parts = report_dir.parts
    for idx in range(len(parts) - 2):
        if parts[idx] == "build" and parts[idx + 1] == "test-results":
            module_prefix = str(Path(*parts[:idx])) if idx > 0 else "."
            task_parts = parts[idx + 2 :]
            task_name = "/".join(task_parts)
            target = infer_target(task_parts[0])
            return DedupScope(
                task=f"{module_prefix}:{task_name}",
                target=target,
                lane=lane,
            )
    return DedupScope(
        task=str(report_dir),
        target=infer_target(report_dir.name),
        lane=lane,
    )


def _iter_cases_with_suite(element: ET.Element, enclosing_suite: str, report: Path) -> list[ExecutedCase]:
    results: list[ExecutedCase] = []
    current_suite = enclosing_suite
    if element.tag == "testsuite":
        suite_name = normalize_case_or_suite_name(element.get("name", ""))
        if suite_name:
            current_suite = suite_name
    if element.tag == "testcase":
        raw_name = normalize_case_or_suite_name(element.get("name", ""))
        if not raw_name:
            raise ValueError("testcase is missing a non-empty name attribute")
        raw_classname = normalize_case_or_suite_name(element.get("classname", "")) or current_suite
        if not raw_classname:
            raise ValueError(f"testcase {raw_name!r} is missing both classname and enclosing testsuite name")
        results.append(
            ExecutedCase(
                classname=raw_classname,
                name=raw_name,
                suite=current_suite or raw_classname,
                report=report,
            )
        )
        return results
    for child in element:
        results.extend(_iter_cases_with_suite(child, current_suite, report))
    return results


def parse_report(report: Path) -> tuple[list[ExecutedCase], set[str]]:
    root = ET.parse(report).getroot()
    if root.tag not in ("testsuite", "testsuites"):
        raise ValueError(f"unexpected XML root {root.tag!r}")
    for suite in root.iter():
        if suite.tag not in ("testsuite", "testsuites"):
            continue
        for attr in ("failures", "errors", "skipped", "disabled"):
            if int(suite.get(attr, "0")) != 0:
                raise ValueError(f"{suite.get('name', suite.tag)} reports {attr}={suite.get(attr)}")
    cases = list(root.iter("testcase"))
    for case in cases:
        for status in ("failure", "error", "skipped", "disabled"):
            if case.find(status) is not None:
                raise ValueError(f"{case.get('name', 'testcase')} has <{status}>")
    for suite in root.iter():
        if suite.tag in ("testsuite", "testsuites") and "tests" in suite.attrib:
            if int(suite.attrib["tests"]) != sum(1 for _ in suite.iter("testcase")):
                raise ValueError(f"{suite.get('name', suite.tag)} test count does not match its testcase elements")
    executed = _iter_cases_with_suite(root, "", report)
    suites = {case.suite for case in executed}
    return executed, suites


def executed_cases(report: Path) -> int:
    cases, _ = parse_report(report)
    return len(cases)


def load_expected_cases(manifest_path: Path) -> Counter[tuple[str, str]]:
    if not manifest_path.is_file():
        raise ValueError(f"expected cases manifest does not exist: {manifest_path}")
    expected: Counter[tuple[str, str]] = Counter()
    for line_no, raw_line in enumerate(manifest_path.read_text(encoding="utf-8").splitlines(), start=1):
        stripped = raw_line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        if "\t" not in raw_line:
            raise ValueError(
                f"{manifest_path}:{line_no}: expected '<classname><TAB><name>' entry, got {raw_line!r}"
            )
        raw_classname, raw_name = raw_line.split("\t", 1)
        classname = normalize_case_or_suite_name(raw_classname)
        name = normalize_case_or_suite_name(raw_name)
        if not classname or not name:
            raise ValueError(
                f"{manifest_path}:{line_no}: both classname and name must be non-empty, got {raw_line!r}"
            )
        expected[(classname, name)] += 1
    if not expected:
        raise ValueError(f"expected cases manifest is empty: {manifest_path}")
    return expected


def load_expected_suites(manifest_path: Path) -> set[str]:
    if not manifest_path.is_file():
        raise ValueError(f"expected suites manifest does not exist: {manifest_path}")
    suites: set[str] = set()
    for raw_line in manifest_path.read_text(encoding="utf-8").splitlines():
        stripped = raw_line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        normalized = normalize_case_or_suite_name(stripped)
        if normalized:
            suites.add(normalized)
    if not suites:
        raise ValueError(f"expected suites manifest is empty: {manifest_path}")
    return suites


def format_case(case_key: tuple[str, str]) -> str:
    return f"{case_key[0]}\t{case_key[1]}"


def audit_source(
    source: Path,
    lane: str,
    problems: list[str],
    seen_scoped_cases: Counter[tuple[str, str, str, str, str]],
) -> tuple[Counter[tuple[str, str]], set[str], int]:
    reports = sorted(source.glob("TEST-*.xml")) if source.is_dir() else [source] if source.is_file() else []
    source_cases: Counter[tuple[str, str]] = Counter()
    source_suites: set[str] = set()
    count = 0
    for report in reports:
        try:
            cases, suites = parse_report(report)
        except (OSError, ET.ParseError, ValueError) as error:
            problems.append(f"{report}: {error}")
            continue
        scope = derive_scope(report, lane)
        for case in cases:
            source_cases[(case.classname, case.name)] += 1
            seen_scoped_cases[(scope.task, scope.target, scope.lane, case.classname, case.name)] += 1
        source_suites.update(suites)
        count += len(cases)
    if not count:
        problems.append(f"{source}: no executed tests")
    return source_cases, source_suites, count


def check_expected_cases(
    expected: Counter[tuple[str, str]],
    actual: Counter[tuple[str, str]],
    problems: list[str],
) -> None:
    missing = expected - actual
    extra = actual - expected
    if missing:
        details = ", ".join(
            f"{format_case(key)} (missing {qty}, actual={actual[key]}, expected={expected[key]})"
            for key, qty in sorted(missing.items())
        )
        problems.append(f"missing expected cases ({sum(missing.values())}): {details}")
    if extra:
        duplicates = {key: qty for key, qty in extra.items() if key in expected}
        unexpected = {key: qty for key, qty in extra.items() if key not in expected}
        if duplicates:
            details = ", ".join(
                f"{format_case(key)} (actual={actual[key]}, expected={expected[key]})"
                for key, _ in sorted(duplicates.items())
            )
            problems.append(f"duplicate expected cases ({sum(duplicates.values())}): {details}")
        if unexpected:
            details = ", ".join(
                f"{format_case(key)} (count={qty})"
                for key, qty in sorted(unexpected.items())
            )
            problems.append(f"unexpected cases ({sum(unexpected.values())}): {details}")


def check_expected_suites(
    expected_suites: set[str],
    actual_suites: set[str],
    problems: list[str],
) -> None:
    missing_suites = sorted(expected_suites - actual_suites)
    unexpected_suites = sorted(actual_suites - expected_suites)
    if missing_suites:
        problems.append(f"missing expected suites ({len(missing_suites)}): {', '.join(missing_suites)}")
    if unexpected_suites:
        problems.append(f"unexpected suites ({len(unexpected_suites)}): {', '.join(unexpected_suites)}")


def check_scoped_duplicates(
    seen_scoped_cases: Counter[tuple[str, str, str, str, str]],
    problems: list[str],
) -> None:
    duplicates = [
        (scoped_key, count)
        for scoped_key, count in sorted(seen_scoped_cases.items())
        if count > 1
    ]
    for (task, target, lane, classname, name), count in duplicates:
        problems.append(
            f"duplicate testcase in scope (task={task}, target={target}, lane={lane}): "
            f"{classname}\t{name} (count={count})"
        )


def check_disjoint_groups(
    group_results: list[tuple[Path, Counter[tuple[str, str]]]],
    problems: list[str],
) -> None:
    for i in range(len(group_results)):
        path_a, cases_a = group_results[i]
        keys_a = set(cases_a.keys())
        for j in range(i + 1, len(group_results)):
            path_b, cases_b = group_results[j]
            overlap = sorted(keys_a & set(cases_b.keys()))
            if overlap:
                details = ", ".join(format_case(key) for key in overlap)
                problems.append(
                    f"disjoint groups overlap between {path_a} and {path_b} "
                    f"({len(overlap)} colliding cases): {details}"
                )


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument(
        "--minimum",
        type=int,
        default=1,
        help="minimum total executed tests (at least 1)",
    )
    parser.add_argument(
        "--expected-cases",
        type=Path,
        default=None,
        help="frozen leaf-case manifest (<classname><TAB><name> per line; '#' comments and blank lines ignored)",
    )
    parser.add_argument(
        "--expected-suites",
        type=Path,
        default=None,
        help="diagnostic suite manifest (one normalized suite name per line)",
    )
    parser.add_argument(
        "--no-duplicates",
        action="store_true",
        help="fail if any (task, target, lane, classname, name) executes more than once",
    )
    parser.add_argument(
        "--lane",
        type=str,
        default="default",
        help="lane label included in --no-duplicates scope (default: 'default')",
    )
    parser.add_argument(
        "--disjoint-groups",
        type=Path,
        nargs="*",
        default=None,
        help="require two or more slice report directories to be pairwise disjoint (pass paths after --disjoint-groups or as positional results); combine with --expected-cases for union check",
    )
    parser.add_argument(
        "results",
        type=Path,
        nargs="*",
        help="expected report directories or individual XML files",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)

    if args.minimum < 1:
        parser.error("--minimum must be at least 1")

    disjoint_mode = args.disjoint_groups is not None
    if disjoint_mode:
        if args.disjoint_groups and args.results:
            parser.error(
                "do not pass both paths after --disjoint-groups and separate positional results; "
                "use one style or combine with --expected-cases for union checks"
            )
        disjoint_paths = args.disjoint_groups if args.disjoint_groups else args.results
        if not disjoint_paths:
            parser.error("--disjoint-groups requires at least 2 report directories")
    else:
        disjoint_paths = []
        if not args.results:
            parser.error("at least one report path (or --disjoint-groups) is required")

    problems: list[str] = []
    expected_cases: Counter[tuple[str, str]] | None = None
    expected_suites: set[str] | None = None

    if args.expected_cases is not None:
        try:
            expected_cases = load_expected_cases(args.expected_cases)
        except (OSError, ValueError) as error:
            problems.append(f"--expected-cases: {error}")

    if args.expected_suites is not None:
        try:
            expected_suites = load_expected_suites(args.expected_suites)
        except (OSError, ValueError) as error:
            problems.append(f"--expected-suites: {error}")

    total = 0
    all_cases: Counter[tuple[str, str]] = Counter()
    all_suites: set[str] = set()
    seen_scoped_cases: Counter[tuple[str, str, str, str, str]] = Counter()

    if disjoint_mode:
        resolved_groups = [path.resolve() for path in disjoint_paths]
        if len(resolved_groups) < 2:
            problems.append("--disjoint-groups requires at least 2 report directories")
        elif len(set(resolved_groups)) != len(resolved_groups):
            problems.append("--disjoint-groups contains duplicate report paths")
        else:
            group_results: list[tuple[Path, Counter[tuple[str, str]]]] = []
            for group_path in resolved_groups:
                group_cases, group_suites, count = audit_source(
                    group_path,
                    args.lane,
                    problems,
                    seen_scoped_cases,
                )
                group_results.append((group_path, group_cases))
                all_cases.update(group_cases)
                all_suites.update(group_suites)
                total += count
            check_disjoint_groups(group_results, problems)
    else:
        for source in dict.fromkeys(path.resolve() for path in args.results):
            source_cases, source_suites, count = audit_source(
                source,
                args.lane,
                problems,
                seen_scoped_cases,
            )
            all_cases.update(source_cases)
            all_suites.update(source_suites)
            total += count

    if total < args.minimum:
        problems.append(f"executed {total} tests, expected at least {args.minimum}")
    if args.no_duplicates:
        check_scoped_duplicates(seen_scoped_cases, problems)
    if expected_cases is not None:
        check_expected_cases(expected_cases, all_cases, problems)
    if expected_suites is not None:
        check_expected_suites(expected_suites, all_suites, problems)

    if problems:
        print("\n".join(problems), file=sys.stderr)
        return 1

    details = [f"{total} executed", "0 failures, errors or skips", f"minimum {args.minimum}"]
    if expected_cases is not None:
        details.append(f"exact cases {sum(expected_cases.values())}")
    if expected_suites is not None:
        details.append(f"exact suites {len(expected_suites)}")
    if args.no_duplicates:
        details.append(f"no duplicates in lane={args.lane}")
    if disjoint_mode:
        details.append(f"{len(disjoint_paths)} disjoint groups")
    print(f"JUnit XML audit: {'; '.join(details)}.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
