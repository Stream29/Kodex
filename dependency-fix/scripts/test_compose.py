import hashlib
import io
import json
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

import compose


def make_klib(unique_name, builtins_platform="WASM"):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as archive:
        manifest = f"unique_name={unique_name}\nbuiltins_platform={builtins_platform}\n"
        archive.writestr("default/manifest", manifest)
    return buf.getvalue()


def make_pom(module, version, extra_dep=""):
    return (
        '<?xml version="1.0" encoding="UTF-8"?>\n'
        '<project xmlns="http://maven.apache.org/POM/4.0.0">\n'
        "  <modelVersion>4.0.0</modelVersion>\n"
        f"  <groupId>{compose.GROUP}</groupId>\n"
        f"  <artifactId>{module}</artifactId>\n"
        f"  <version>{version}</version>\n"
        f"  <dependencies>{extra_dep}</dependencies>\n"
        "</project>\n"
    ).encode("utf-8")


def make_module(spec, version, file_map, component_url=None, extra_variant=None, dep_version="1.11.1"):
    stem = f"{spec['module']}-{version}"
    def file_entry(filename, logical_name=None):
        data = file_map[filename]
        return {
            "name": logical_name or filename,
            "url": filename,
            "size": len(data),
            "sha256": hashlib.sha256(data).hexdigest(),
            "sha1": hashlib.sha1(data).hexdigest(),
            "md5": hashlib.md5(data).hexdigest(),
            "sha512": hashlib.sha512(data).hexdigest(),
        }

    component = {
        "group": compose.GROUP,
        "module": spec["module"],
        "version": version,
    }
    if component_url is not None:
        component["url"] = component_url

    variants = [
        {
            "name": "wasmJsApiElements-published",
            "attributes": {
                "org.gradle.category": "library",
                "org.gradle.usage": "kotlin-api",
                "org.jetbrains.kotlin.platform.type": "wasm",
                "org.jetbrains.kotlin.wasm.target": "js",
            },
            "dependencies": [
                {"group": compose.GROUP, "module": "ui-graphics", "version": {"requires": dep_version}},
            ],
            "files": [file_entry(f"{stem}.klib")],
        },
        {
            "name": "wasmJsRuntimeElements-published",
            "attributes": {
                "org.gradle.category": "library",
                "org.gradle.usage": "kotlin-runtime",
                "org.jetbrains.kotlin.platform.type": "wasm",
                "org.jetbrains.kotlin.wasm.target": "js",
            },
            "files": [file_entry(f"{stem}.klib")],
        },
        {
            "name": "wasmJsSourcesElements-published",
            "attributes": {
                "org.gradle.category": "documentation",
                "org.gradle.docstype": "sources",
                "org.gradle.usage": "kotlin-runtime",
                "org.jetbrains.kotlin.platform.type": "wasm",
                "org.jetbrains.kotlin.wasm.target": "js",
            },
            "files": [file_entry(f"{stem}-sources.jar")],
        },
    ]
    if spec["leaf"] == "ui":
        variants.append(
            {
                "name": "wasmJsResourcesElements-published",
                "attributes": {
                    "org.gradle.category": "library",
                    "org.gradle.usage": "kotlin-multiplatformresourcesjs",
                    "org.jetbrains.kotlin.platform.type": "wasm",
                    "org.jetbrains.kotlin.wasm.target": "js",
                },
                "files": [
                    file_entry(
                        f"{stem}-kotlin_resources.kotlin_resources.zip",
                        logical_name=f"ui-{version}.kotlin_resources.zip",
                    )
                ],
            }
        )
    if extra_variant is not None:
        variants.append(extra_variant)
    return json.dumps({"formatVersion": "1.1", "component": component, "variants": variants}, indent=2).encode("utf-8")


class ComposePublicationTest(unittest.TestCase):
    def test_committed_recipe_targets_ui_text_only_and_binds_authorized_digests(self):
        self.assertEqual(compose.ACTIVE_RECIPE["leaf"], "ui-text")
        self.assertEqual(compose.ACTIVE_RECIPE["pinnedUiWasmVersion"], "1.11.1-kodex.f055e1ea6835")
        self.assertEqual(
            compose.ACTIVE_RECIPE["authorizedCommit"],
            "a1c29f20343b7bebd358949b3debd541872e0ead",
        )
        expected_version = "1.11.1-kodex.a1c29f20343b"
        authorized_files = compose.ACTIVE_RECIPE["authorizedFiles"]
        self.assertEqual(
            set(authorized_files),
            compose.expected_payload_paths(compose.LEAVES["ui-text"], expected_version),
        )
        self.assertEqual(
            compose.ACTIVE_RECIPE["authorizedPayloadSha256"],
            compose.canonical_payload_sha256(
                {path: {"sha256": digest} for path, digest in authorized_files.items()}
            ),
        )

        rendered_sh = compose.render_recipe(compose.ACTIVE_RECIPE, fmt="sh")
        self.assertIn("COMPOSE_LEAF=ui-text", rendered_sh)
        self.assertIn("COMPOSE_MODULE=ui-text-wasm-js", rendered_sh)
        self.assertIn(
            "COMPOSE_GRADLE_TASK=:ui-text:publishWasmJsPublicationToForkStagingRepository",
            rendered_sh,
        )
        self.assertIn("COMPOSE_PINNED_UI_VERSION=1.11.1-kodex.f055e1ea6835", rendered_sh)

        unauth_recipe = {
            "leaf": "ui-text",
            "pinnedUiWasmVersion": compose.PINNED_UI_WASM_VERSION,
            "authorizedCommit": None,
            "authorizedFiles": None,
            "authorizedPayloadSha256": None,
        }
        with tempfile.TemporaryDirectory() as temporary:
            root, identity, _, _ = self.build_bundle(Path(temporary), leaf="ui-text")
            with self.assertRaisesRegex(ValueError, "Missing authorized payload SHA-256"):
                compose.payload(root, identity, recipe=unauth_recipe)

    def test_refuses_republishing_pinned_ui_wasm_coordinate(self):
        pinned_commit = "f055e1ea6835" + "0" * 28
        recipe = {
            "leaf": "ui",
            "pinnedUiWasmVersion": compose.PINNED_UI_WASM_VERSION,
            "authorizedCommit": pinned_commit,
            "authorizedFiles": {},
            "authorizedPayloadSha256": "0" * 64,
        }
        wanted = {
            "sourcePath": compose.SOURCE,
            "repository": compose.REPOSITORY,
            "leaf": "ui",
            "module": "ui-wasm-js",
            "commit": pinned_commit,
            "tree": "b" * 40,
            "version": compose.PINNED_UI_WASM_VERSION,
        }
        with self.assertRaisesRegex(ValueError, "Refusing to republish"):
            compose.verify_authorized_digests(wanted, {}, recipe=recipe)

    def test_requires_all_ax_and_text_regressions_for_ui_text(self):
        required = compose.LEAVES["ui-text"]["requiredTests"]
        self.assertEqual(len(compose.AX_REGRESSIONS), 4)
        self.assertEqual(len(compose.TEXT_REGRESSIONS), 5)
        self.assertEqual(len(required), 9)
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.write_report(root, required)
            self.assertEqual({"tests.xml"}, set(compose.verify_regressions(root, required)))
            # Missing even one PreparedTypefaceTest probe must fail.
            self.write_report(root, compose.AX_REGRESSIONS)
            with self.assertRaisesRegex(ValueError, "required binary regressions"):
                compose.verify_regressions(root, required)
            # Missing one AX regression must fail.
            missing_one_ax = required - {next(iter(compose.AX_REGRESSIONS))}
            self.write_report(root, missing_one_ax)
            with self.assertRaisesRegex(ValueError, "required binary regressions"):
                compose.verify_regressions(root, required)

    def test_rejects_failures_skips_and_duplicates(self):
        required = compose.LEAVES["ui-text"]["requiredTests"]
        for failure in ("failure", "error", "skipped"):
            with self.subTest(failure=failure), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                self.write_report(root, required, f"<{failure}/>")
                with self.assertRaisesRegex(ValueError, "Failed or skipped"):
                    compose.verify_regressions(root, required)
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.write_report(root, [*required, next(iter(compose.TEXT_REGRESSIONS))])
            with self.assertRaisesRegex(ValueError, "Duplicate"):
                compose.verify_regressions(root, required)

    def test_ui_text_bundle_enforces_exact_four_file_closure_and_unique_name(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, identity, recipe, _ = self.build_bundle(Path(temporary), leaf="ui-text")
            expected, marker = compose.payload(root, identity, recipe=recipe)
            # 4 payloads + 1 marker = 5 files, each with 4 checksum sidecars => 25 entries.
            self.assertEqual(25, len(expected))
            self.assertIn(marker, expected)
            self.assertEqual(compose.digest(expected[marker]).encode(), expected[marker + ".sha256"])

        # Legacy 5-file ui leaf remains supported for explicit multi-leaf recipes.
        with tempfile.TemporaryDirectory() as temporary:
            root, identity, recipe, _ = self.build_bundle(Path(temporary), leaf="ui")
            expected, marker = compose.payload(root, identity, recipe=recipe)
            self.assertEqual(30, len(expected))
            self.assertIn(marker, expected)

    def test_ui_text_rejects_kotlin_resources_fifth_file_and_wrong_klib_unique_name(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, identity, recipe, _ = self.build_bundle(Path(temporary), leaf="ui-text")
            version = identity["version"]
            extra = (
                root / "repo" / "org/jetbrains/compose/ui/ui-text-wasm-js"
                / version / f"ui-text-wasm-js-{version}-kotlin_resources.kotlin_resources.zip"
            )
            extra.write_bytes(b"unexpected-5th-file")
            with self.assertRaisesRegex(ValueError, "Unexpected bundle files"):
                compose.payload(root, identity, recipe=recipe)

        # Wrong KLIB unique_name (ui instead of ui-text) must be rejected.
        with tempfile.TemporaryDirectory() as temporary:
            root, identity, recipe, _ = self.build_bundle(
                Path(temporary),
                leaf="ui-text",
                klib_unique_name=r"org.jetbrains.compose.ui\:ui",
            )
            with self.assertRaisesRegex(ValueError, "KLIB unique_name mismatch"):
                compose.payload(root, identity, recipe=recipe)

        # Missing builtins_platform=WASM must be rejected.
        with tempfile.TemporaryDirectory() as temporary:
            root, identity, recipe, _ = self.build_bundle(
                Path(temporary),
                leaf="ui-text",
                builtins_platform="JVM",
            )
            with self.assertRaisesRegex(ValueError, "Not a Wasm KLIB"):
                compose.payload(root, identity, recipe=recipe)

    def test_rejects_source_mismatch_root_redirect_and_fork_dependency(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, identity, recipe, _ = self.build_bundle(Path(temporary), leaf="ui-text")
            with self.assertRaisesRegex(ValueError, "identity mismatch"):
                compose.payload(root, {**identity, "commit": "b" * 40}, recipe=recipe)

        with tempfile.TemporaryDirectory() as temporary:
            root, identity, recipe, _ = self.build_bundle(
                Path(temporary),
                leaf="ui-text",
                component_url="../../ui-text/unpublished.module",
            )
            with self.assertRaisesRegex(ValueError, "self-contained"):
                compose.payload(root, identity, recipe=recipe)

        with tempfile.TemporaryDirectory() as temporary:
            root, identity, recipe, _ = self.build_bundle(
                Path(temporary),
                leaf="ui-text",
                dep_version="1.11.1-kodex.f055e1ea6835",
            )
            with self.assertRaisesRegex(ValueError, "dependency closure must remain official"):
                compose.payload(root, identity, recipe=recipe)

    def test_seal_verifies_authorized_four_file_digests_and_blocks_any_byte_drift(self):
        with tempfile.TemporaryDirectory() as temporary:
            workspace = Path(temporary) / "workspace"
            commit = "1234567890ab" + "c" * 28
            tree = "d" * 40
            recipe, wanted, files_meta = self.prepare_producer_workspace(workspace, commit, tree)

            def fake_git(root, *args):
                if args == ("rev-parse", "HEAD"):
                    return commit
                if args == ("rev-parse", "HEAD^{tree}"):
                    return tree
                if args == ("ls-tree", "HEAD", "--", compose.SOURCE):
                    return f"160000 commit {commit}\t{compose.SOURCE}"
                if args[:1] == ("status",):
                    return ""
                if args == ("remote", "get-url", "origin"):
                    return f"https://github.com/{compose.REPOSITORY}.git"
                raise AssertionError(f"Unexpected git call: {args}")

            with patch("compose.git", side_effect=fake_git):
                # 1. Exact matching authorized 4-file digests => seal succeeds.
                bundle_ok = Path(temporary) / "bundle-ok"
                compose.seal(workspace, bundle_ok, recipe=recipe)
                expected, marker = compose.payload(bundle_ok, wanted, recipe=recipe)
                self.assertEqual(25, len(expected))
                self.assertIn(marker, expected)

                # 2. Missing authorization => seal aborts without creating bundle.
                unauth_recipe = {
                    **compose.ACTIVE_RECIPE,
                    "authorizedCommit": None,
                    "authorizedFiles": None,
                    "authorizedPayloadSha256": None,
                }
                bundle_unauth = Path(temporary) / "bundle-unauth"
                with self.assertRaisesRegex(ValueError, "Missing authorized payload SHA-256"):
                    compose.seal(workspace, bundle_unauth, recipe=unauth_recipe)
                self.assertFalse(bundle_unauth.exists())

                # 3. Single-byte drift in rebuilt klib (even with matching publication.json) => blocked!
                klib_rel = next(p for p in sorted(files_meta) if p.endswith(".klib"))
                klib_file = workspace / compose.SOURCE / "build/verified-maven" / klib_rel
                drifted_klib = make_klib(r"org.jetbrains.compose.ui\:ui-text") + b"\x00"
                klib_file.write_bytes(drifted_klib)
                receipt_path = workspace / compose.SOURCE / "build/publication.json"
                receipt = json.loads(receipt_path.read_text())
                receipt["files"][klib_rel] = {
                    "size": len(drifted_klib),
                    "sha256": compose.digest(drifted_klib),
                }
                receipt["payloadSha256"] = compose.canonical_payload_sha256(receipt["files"])
                receipt_path.write_text(json.dumps(receipt, indent=2))

                bundle_drift = Path(temporary) / "bundle-drift"
                with self.assertRaisesRegex(ValueError, "Rebuilt payload SHA-256 mismatch"):
                    compose.seal(workspace, bundle_drift, recipe=recipe)
                self.assertFalse(bundle_drift.exists())

                # 4. Authorized commit mismatch => blocked!
                bundle_bad_commit = Path(temporary) / "bundle-bad-commit"
                bad_commit_recipe = {**recipe, "authorizedCommit": "e" * 40}
                with self.assertRaisesRegex(ValueError, "does not match authorized recipe commit"):
                    compose.seal(workspace, bundle_bad_commit, recipe=bad_commit_recipe)
                self.assertFalse(bundle_bad_commit.exists())

    def test_workflow_permissions_and_deterministic_recipe_boundaries(self):
        repo_root = Path(__file__).resolve().parents[2]
        workflow = (repo_root / ".github/workflows/fork-packages-compose-ui.yml").read_text()
        self.assertIn("compose.py recipe --format sh", workflow)
        self.assertIn("compose.py seal --bundle", workflow)
        self.assertIn("compose.py publish --bundle", workflow)
        self.assertIn("publication.py prepare --leaf", workflow)
        self.assertEqual(workflow.count("packages: write"), 1)
        build_job = workflow.split("\n  build:\n")[1].split("\n  publish:\n")[0]
        publish_job = workflow.split("\n  publish:\n")[1]
        self.assertIn("packages: read", build_job)
        self.assertIn("GITHUB_TOKEN: ${{ github.token }}", build_job)
        self.assertNotIn("packages: write", build_job)
        self.assertIn("packages: write", publish_job)
        # Workflow dispatch must not expose an ad-hoc leaf override parameter.
        on_section = workflow.split("\npermissions:\n")[0]
        self.assertNotIn("leaf:", on_section)

    @staticmethod
    def write_report(root, methods, child=""):
        cases = "".join(f'<testcase name="{name}[Chrome]">{child}</testcase>' for name in methods)
        (root / "tests.xml").write_text(f"<testsuite>{cases}</testsuite>")

    @classmethod
    def build_leaf_payload_bytes(
        cls,
        leaf,
        version,
        klib_unique_name=None,
        builtins_platform="WASM",
        component_url=None,
        dep_version="1.11.1",
    ):
        spec = compose.LEAVES[leaf]
        stem = f"{spec['module']}-{version}"
        unique = klib_unique_name or spec["klibUniqueName"].replace(":", r"\:")
        data = {
            f"{stem}.pom": make_pom(spec["module"], version),
            f"{stem}.klib": make_klib(unique, builtins_platform=builtins_platform),
            f"{stem}-sources.jar": b"fixture-sources",
        }
        if leaf == "ui":
            data[f"{stem}-kotlin_resources.kotlin_resources.zip"] = b"fixture-resources"
        data[f"{stem}.module"] = make_module(
            spec,
            version,
            data,
            component_url=component_url,
            dep_version=dep_version,
        )
        return data

    @classmethod
    def build_bundle(
        cls,
        root,
        leaf="ui-text",
        klib_unique_name=None,
        builtins_platform="WASM",
        component_url=None,
        dep_version="1.11.1",
    ):
        spec = compose.LEAVES[leaf]
        commit = "a" * 40
        version = "1.11.1-kodex." + commit[:12]
        identity = {
            "sourcePath": compose.SOURCE,
            "repository": compose.REPOSITORY,
            "leaf": leaf,
            "module": spec["module"],
            "commit": commit,
            "tree": "b" * 40,
            "version": version,
        }
        base = root / "repo" / spec["groupPath"] / version
        base.mkdir(parents=True)
        data = cls.build_leaf_payload_bytes(
            leaf,
            version,
            klib_unique_name=klib_unique_name,
            builtins_platform=builtins_platform,
            component_url=component_url,
            dep_version=dep_version,
        )
        files = {}
        for name, content in data.items():
            path = base / name
            path.write_bytes(content)
            files[path.relative_to(root / "repo").as_posix()] = {
                "size": len(content),
                "sha256": compose.digest(content),
            }
        payload_sha = compose.canonical_payload_sha256(files)
        (root / "bundle.json").write_text(
            json.dumps(
                {
                    "identity": identity,
                    "files": files,
                    "payloadSha256": payload_sha,
                    "regressions": {"tests.xml": "fixture"},
                    "testMethods": sorted(spec["requiredTests"]),
                }
            )
        )
        recipe = {
            "leaf": leaf,
            "pinnedUiWasmVersion": compose.PINNED_UI_WASM_VERSION,
            "authorizedCommit": commit,
            "authorizedFiles": compose.sorted_payload_digests(files),
            "authorizedPayloadSha256": payload_sha,
        }
        return root, identity, recipe, files

    @classmethod
    def prepare_producer_workspace(cls, workspace, commit, tree, leaf="ui-text"):
        spec = compose.LEAVES[leaf]
        version = "1.11.1-kodex." + commit[:12]
        source = workspace / compose.SOURCE
        verified_dir = source / "build/verified-maven" / spec["groupPath"] / version
        verified_dir.mkdir(parents=True)
        data = cls.build_leaf_payload_bytes(leaf, version)
        files = {}
        for name, content in data.items():
            path = verified_dir / name
            path.write_bytes(content)
            rel = path.relative_to(source / "build/verified-maven").as_posix()
            files[rel] = {"size": len(content), "sha256": compose.digest(content)}
        payload_sha = compose.canonical_payload_sha256(files)
        (source / "build/publication.json").write_text(
            json.dumps(
                {
                    "leaf": leaf,
                    "group": compose.GROUP,
                    "module": spec["module"],
                    "commit": commit,
                    "tree": tree,
                    "version": version,
                    "patchSha256": "f" * 64,
                    "payloadSha256": payload_sha,
                    "files": files,
                },
                indent=2,
            )
        )
        reports_dir = source / "binary-probe/build/test-results/wasmJsBrowserTest"
        reports_dir.mkdir(parents=True)
        cls.write_report(reports_dir, spec["requiredTests"])
        wanted = {
            "sourcePath": compose.SOURCE,
            "repository": compose.REPOSITORY,
            "leaf": leaf,
            "module": spec["module"],
            "commit": commit,
            "tree": tree,
            "version": version,
        }
        recipe = {
            "leaf": leaf,
            "pinnedUiWasmVersion": compose.PINNED_UI_WASM_VERSION,
            "authorizedCommit": commit,
            "authorizedFiles": compose.sorted_payload_digests(files),
            "authorizedPayloadSha256": payload_sha,
        }
        return recipe, wanted, files


if __name__ == "__main__":
    unittest.main()
