"""Self-tests for scripts/verify-junit-xml.py."""
from __future__ import annotations

from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from xml.sax.saxutils import escape


SCRIPT_PATH = Path(__file__).resolve().parent / "verify-junit-xml.py"


def write_junit_xml(
    path: Path,
    suite_name: str,
    cases: list[tuple[str, str]],
    *,
    failures: int = 0,
    errors: int = 0,
    skipped: int = 0,
    disabled: int = 0,
    declared_tests: int | None = None,
    child_tag_on_first: str | None = None,
) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    tests_attr = len(cases) if declared_tests is None else declared_tests
    lines = [
        '<?xml version="1.0" encoding="UTF-8"?>',
        (
            f'<testsuite name="{escape(suite_name)}" tests="{tests_attr}" '
            f'failures="{failures}" errors="{errors}" skipped="{skipped}" disabled="{disabled}">'
        ),
    ]
    for index, (classname, name) in enumerate(cases):
        if index == 0 and child_tag_on_first is not None:
            lines.append(
                f'  <testcase classname="{escape(classname)}" name="{escape(name)}">'
                f"<{child_tag_on_first}/></testcase>"
            )
        else:
            lines.append(f'  <testcase classname="{escape(classname)}" name="{escape(name)}"/>')
    lines.append("</testsuite>")
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return path


def run_verifier(*args: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [sys.executable, str(SCRIPT_PATH), *args],
        capture_output=True,
        text=True,
        check=False,
    )


class VerifyJunitXmlTests(unittest.TestCase):
    def test_exact_expected_cases_passes_with_comments_blank_lines_and_nbsp(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            report_dir = root / "app/web/renderer/build/test-results/wasmJsBrowserTest"
            suite = "io.github.stream29.kodex.app.webrenderersmoke.offscreenSessionLayoutTest"
            write_junit_xml(
                report_dir / "TEST-offscreenSessionLayoutTest.xml",
                suite,
                [
                    (suite, "workspace\u00a0draws\u00a0Files\u00a0and\u00a0Preview"),
                    (suite, "conversation Markdown file URI links"),
                    (suite, "600dp drawers, 900dp Composer rows"),
                    (suite, "browser draft grows and shrinks"),
                ],
            )
            manifest = root / "expected-4.txt"
            manifest.write_text(
                "\n".join(
                    [
                        "# Frozen manifest for offscreenSessionLayoutTest",
                        "",
                        f"{suite}\tworkspace draws Files and Preview",
                        f"{suite}\tconversation Markdown file URI links",
                        "   # inline indented comment",
                        f"{suite}\t600dp drawers, 900dp Composer rows",
                        f"{suite}\tbrowser draft grows and shrinks",
                        "",
                    ]
                ),
                encoding="utf-8",
            )
            result = run_verifier("--no-duplicates", "--expected-cases", str(manifest), str(report_dir))
            self.assertEqual(result.returncode, 0, msg=result.stderr)
            self.assertIn("4 executed", result.stdout)
            self.assertIn("exact cases 4", result.stdout)

    def test_rejects_whole_package_accidental_run(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            report_dir = root / "app/web/renderer/build/test-results/wasmJsBrowserTest"
            suite_a = "pkg.offscreenSessionLayoutTest"
            suite_b = "pkg.unrelatedWholePackageSuite"
            write_junit_xml(
                report_dir / "TEST-a.xml",
                suite_a,
                [(suite_a, "case 1"), (suite_a, "case 2")],
            )
            write_junit_xml(
                report_dir / "TEST-b.xml",
                suite_b,
                [(suite_b, "extra case")],
            )
            manifest = root / "expected.txt"
            manifest.write_text(f"{suite_a}\tcase 1\n{suite_a}\tcase 2\n", encoding="utf-8")

            result = run_verifier("--expected-cases", str(manifest), str(report_dir))
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("unexpected cases (1)", result.stderr)
            self.assertIn(f"{suite_b}\textra case", result.stderr)

    def test_rejects_missing_single_case_within_same_suite(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            report_dir = root / "app/web/renderer/build/test-results/wasmJsBrowserTest"
            suite = "pkg.offscreenSessionLayoutTest"
            write_junit_xml(
                report_dir / "TEST-layout.xml",
                suite,
                [(suite, "case 1"), (suite, "case 2"), (suite, "case 3")],
            )
            cases_manifest = root / "expected-cases.txt"
            cases_manifest.write_text(
                f"{suite}\tcase 1\n{suite}\tcase 2\n{suite}\tcase 3\n{suite}\tcase 4\n",
                encoding="utf-8",
            )
            suites_manifest = root / "expected-suites.txt"
            suites_manifest.write_text(f"{suite}\n", encoding="utf-8")

            # Suite-only check cannot catch 1 missing leaf inside the same suite,
            # whereas --expected-cases MUST reject it.
            suite_only = run_verifier("--expected-suites", str(suites_manifest), str(report_dir))
            self.assertEqual(suite_only.returncode, 0, msg=suite_only.stderr)

            leaf_check = run_verifier(
                "--expected-cases",
                str(cases_manifest),
                "--expected-suites",
                str(suites_manifest),
                str(report_dir),
            )
            self.assertNotEqual(leaf_check.returncode, 0)
            self.assertIn("missing expected cases (1)", leaf_check.stderr)
            self.assertIn(f"{suite}\tcase 4", leaf_check.stderr)

    def test_rejects_duplicate_leaf_in_same_scope_and_manifest(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            report_dir = root / "app/web/renderer/build/test-results/wasmJsBrowserTest"
            suite = "pkg.duplicateSuite"
            write_junit_xml(
                report_dir / "TEST-1.xml",
                suite,
                [(suite, "leaf A"), (suite, "leaf B")],
            )
            write_junit_xml(
                report_dir / "TEST-2.xml",
                suite,
                [(suite, "leaf A")],
            )
            manifest = root / "expected.txt"
            manifest.write_text(f"{suite}\tleaf A\n{suite}\tleaf B\n", encoding="utf-8")

            dup_flag = run_verifier("--no-duplicates", str(report_dir))
            self.assertNotEqual(dup_flag.returncode, 0)
            self.assertIn("duplicate testcase in scope", dup_flag.stderr)
            self.assertIn("target=wasmJs", dup_flag.stderr)

            manifest_check = run_verifier("--expected-cases", str(manifest), str(report_dir))
            self.assertNotEqual(manifest_check.returncode, 0)
            self.assertIn("duplicate expected cases (1)", manifest_check.stderr)
            self.assertIn("actual=2, expected=1", manifest_check.stderr)

    def test_cross_platform_same_name_allowed_under_no_duplicates(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            suite = "io.github.stream29.kodex.shared.CommonContractTest"
            jvm_dir = root / "utils/local-storage/build/test-results/jvmTest"
            native_dir = root / "utils/local-storage/build/test-results/macosArm64Test"
            wasm_dir = root / "utils/local-storage/build/test-results/wasmJsBrowserTest"

            for target_dir in (jvm_dir, native_dir, wasm_dir):
                write_junit_xml(
                    target_dir / "TEST-CommonContractTest.xml",
                    suite,
                    [(suite, "round trips state")],
                )

            ok = run_verifier(
                "--no-duplicates",
                "--lane",
                "crossPlatform",
                "--minimum",
                "3",
                str(jvm_dir),
                str(native_dir),
                str(wasm_dir),
            )
            self.assertEqual(ok.returncode, 0, msg=ok.stderr)
            self.assertIn("3 executed", ok.stdout)

            # Adding a duplicate inside wasm_dir alone MUST still fail.
            write_junit_xml(
                wasm_dir / "TEST-CommonContractTest-dup.xml",
                suite,
                [(suite, "round trips state")],
            )
            bad = run_verifier(
                "--no-duplicates",
                "--lane",
                "crossPlatform",
                str(jvm_dir),
                str(native_dir),
                str(wasm_dir),
            )
            self.assertNotEqual(bad.returncode, 0)
            self.assertIn("target=wasmJs", bad.stderr)
            self.assertIn("lane=crossPlatform", bad.stderr)

    def test_disjoint_groups_rejects_overlap_and_accepts_valid_union(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            slice_dirs = [
                root / "app/cloud-backend/build/test-results/test",
                root / "app/cloud-backend/build/test-results/storageIntegrationTest",
                root / "app/cloud-backend/build/test-results/staticWebTest",
                root / "app/cloud-backend/build/test-results/staticWebStorageTest",
            ]
            write_junit_xml(slice_dirs[0] / "TEST-s1.xml", "cloud.Unit", [("cloud.Unit", "unit 1")])
            write_junit_xml(slice_dirs[1] / "TEST-s2.xml", "cloud.Storage", [("cloud.Storage", "pg 1")])
            write_junit_xml(slice_dirs[2] / "TEST-s3.xml", "cloud.Static", [("cloud.Static", "font 1")])
            write_junit_xml(
                slice_dirs[3] / "TEST-s4.xml",
                "cloud.StaticStorage",
                [("cloud.StaticStorage", "https wasm 1")],
            )

            full_manifest = root / "cloud-union.txt"
            full_manifest.write_text(
                "\n".join(
                    [
                        "cloud.Unit\tunit 1",
                        "cloud.Storage\tpg 1",
                        "cloud.Static\tfont 1",
                        "cloud.StaticStorage\thttps wasm 1",
                    ]
                )
                + "\n",
                encoding="utf-8",
            )

            valid = run_verifier(
                "--no-duplicates",
                "--disjoint-groups",
                *(str(d) for d in slice_dirs),
                "--expected-cases",
                str(full_manifest),
            )
            self.assertEqual(valid.returncode, 0, msg=valid.stderr)
            self.assertIn("4 disjoint groups", valid.stdout)

            # Flag-style --disjoint-groups with positional slice directories after --expected-cases
            # must also work identically.
            valid_flag_style = run_verifier(
                "--no-duplicates",
                "--disjoint-groups",
                "--expected-cases",
                str(full_manifest),
                *(str(d) for d in slice_dirs),
            )
            self.assertEqual(valid_flag_style.returncode, 0, msg=valid_flag_style.stderr)
            self.assertIn("4 disjoint groups", valid_flag_style.stdout)

            # Missing one case from union manifest fails.
            extended_manifest = root / "cloud-union-missing.txt"
            extended_manifest.write_text(
                full_manifest.read_text(encoding="utf-8") + "cloud.Storage\tpg 2\n",
                encoding="utf-8",
            )
            missing_union = run_verifier(
                "--disjoint-groups",
                *(str(d) for d in slice_dirs),
                "--expected-cases",
                str(extended_manifest),
            )
            self.assertNotEqual(missing_union.returncode, 0)
            self.assertIn("missing expected cases (1)", missing_union.stderr)

            # Overlapping case between slice 2 and slice 3 fails disjointness.
            write_junit_xml(
                slice_dirs[2] / "TEST-collision.xml",
                "cloud.Storage",
                [("cloud.Storage", "pg 1")],
            )
            overlap = run_verifier(
                "--disjoint-groups",
                *(str(d) for d in slice_dirs),
            )
            self.assertNotEqual(overlap.returncode, 0)
            self.assertIn("disjoint groups overlap", overlap.stderr)
            self.assertIn("cloud.Storage\tpg 1", overlap.stderr)

    def test_rejects_empty_missing_and_zero_test_directories(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            empty_dir = root / "empty"
            empty_dir.mkdir()
            missing_dir = root / "does-not-exist"
            zero_dir = root / "zero"
            write_junit_xml(zero_dir / "TEST-empty.xml", "pkg.Empty", [])

            for target in (empty_dir, missing_dir, zero_dir):
                res = run_verifier(str(target))
                self.assertNotEqual(res.returncode, 0, msg=f"expected failure for {target}")
                self.assertIn("no executed tests", res.stderr)

    def test_legacy_cli_compatibility_and_xml_integrity_checks(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            dir_a = root / "mod-a/build/test-results/test"
            dir_b = root / "mod-b/build/test-results/test"
            xml_a = write_junit_xml(
                dir_a / "TEST-A.xml",
                "pkg.A",
                [("pkg.A", "t1"), ("pkg.A", "t2")],
            )
            write_junit_xml(
                dir_b / "TEST-B.xml",
                "pkg.B",
                [("pkg.B", "t3")],
            )

            # Legacy CLI: --minimum N dir1 dir2 (and duplicate path dedup).
            legacy_ok = run_verifier("--minimum", "3", str(dir_a), str(dir_b), str(dir_a))
            self.assertEqual(legacy_ok.returncode, 0, msg=legacy_ok.stderr)
            self.assertIn("3 executed", legacy_ok.stdout)

            # Legacy CLI: individual XML file + default minimum=1.
            single_ok = run_verifier(str(xml_a))
            self.assertEqual(single_ok.returncode, 0, msg=single_ok.stderr)

            # Below --minimum fails.
            below_min = run_verifier("--minimum", "4", str(dir_a), str(dir_b))
            self.assertNotEqual(below_min.returncode, 0)
            self.assertIn("executed 3 tests, expected at least 4", below_min.stderr)

            # Failure/skipped/count mismatch fail.
            bad_fail = root / "bad-fail/TEST-x.xml"
            write_junit_xml(bad_fail, "pkg.X", [("pkg.X", "t1")], failures=1)
            self.assertNotEqual(run_verifier(str(bad_fail)).returncode, 0)

            bad_child = root / "bad-child/TEST-x.xml"
            write_junit_xml(bad_child, "pkg.X", [("pkg.X", "t1")], child_tag_on_first="skipped")
            self.assertNotEqual(run_verifier(str(bad_child)).returncode, 0)

            bad_count = root / "bad-count/TEST-x.xml"
            write_junit_xml(bad_count, "pkg.X", [("pkg.X", "t1")], declared_tests=2)
            self.assertNotEqual(run_verifier(str(bad_count)).returncode, 0)

    def test_expected_suites_and_manifest_error_handling(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            report_dir = root / "mod/build/test-results/jvmTest"
            write_junit_xml(report_dir / "TEST-S1.xml", "pkg.S1", [("pkg.S1", "t1")])

            suites = root / "suites.txt"
            suites.write_text("# expected suites\npkg.S1\npkg.S2\n", encoding="utf-8")
            missing_suite = run_verifier("--expected-suites", str(suites), str(report_dir))
            self.assertNotEqual(missing_suite.returncode, 0)
            self.assertIn("missing expected suites (1): pkg.S2", missing_suite.stderr)

            malformed = root / "malformed-cases.txt"
            malformed.write_text("missing-tab-separator\n", encoding="utf-8")
            bad_manifest = run_verifier("--expected-cases", str(malformed), str(report_dir))
            self.assertNotEqual(bad_manifest.returncode, 0)
            self.assertIn("expected '<classname><TAB><name>'", bad_manifest.stderr)

            # Duplicate directory passed to --disjoint-groups must fail.
            dup_groups = run_verifier("--disjoint-groups", str(report_dir), str(report_dir))
            self.assertNotEqual(dup_groups.returncode, 0)
            self.assertIn("duplicate report paths", dup_groups.stderr)

    def test_normalizes_kgp_wasm_browser_and_jvm_target_suffixes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            wasm_dir = root / "app/web/renderer/build/test-results/wasmJsBrowserTest"
            suite = "wasmJsBrowserTest.offscreenSessionLayoutTest"
            write_junit_xml(
                wasm_dir / "TEST-wasmJsBrowserTest.offscreenSessionLayoutTest.xml",
                suite,
                [
                    (
                        suite,
                        "workspace draws Files and Preview[wasmJs, browser, ChromeHeadless158.0.0.0, MacOS10.15.7]",
                    ),
                    (
                        suite,
                        "browser draft grows and shrinks[wasmJs, browser, ChromeHeadless158.0.0.0, MacOS10.15.7]",
                    ),
                ],
            )
            manifest = root / "expected-wasm.txt"
            manifest.write_text(
                f"{suite}\tworkspace draws Files and Preview\n{suite}\tbrowser draft grows and shrinks\n",
                encoding="utf-8",
            )
            ok = run_verifier("--no-duplicates", "--expected-cases", str(manifest), str(wasm_dir))
            self.assertEqual(ok.returncode, 0, msg=ok.stderr)

            jvm_dir = root / "agent-storage/clean-models/build/test-results/jvmTest"
            jvm_suite = "suite_pkg.mySuite"
            write_junit_xml(
                jvm_dir / "TEST-mySuite.xml",
                "mySuite[jvm]",
                [(jvm_suite, "handles boundary[jvm]")],
            )
            jvm_manifest = root / "expected-jvm.txt"
            jvm_manifest.write_text(f"{jvm_suite}\thandles boundary\n", encoding="utf-8")
            jvm_suites = root / "expected-jvm-suites.txt"
            jvm_suites.write_text("mySuite\n", encoding="utf-8")
            ok_jvm = run_verifier(
                "--no-duplicates",
                "--expected-cases",
                str(jvm_manifest),
                "--expected-suites",
                str(jvm_suites),
                str(jvm_dir),
            )
            self.assertEqual(ok_jvm.returncode, 0, msg=ok_jvm.stderr)


if __name__ == "__main__":
    unittest.main(verbosity=2)
