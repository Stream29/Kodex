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


def make_module(
    spec,
    version,
    file_map,
    component_url=None,
    extra_variant=None,
    dep_version="1.11.1",
    include_resources=True,
    resources_filename=None,
):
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
    if spec["leaf"] == "ui" and include_resources:
        res_file = resources_filename or f"{stem}-kotlin_resources.kotlin_resources.zip"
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
                        res_file,
                        logical_name=f"ui-{version}.kotlin_resources.zip",
                    )
                ],
            }
        )
    if extra_variant is not None:
        variants.append(extra_variant)
    return json.dumps({"formatVersion": "1.1", "component": component, "variants": variants}, indent=2).encode("utf-8")


class ComposePublicationTest(unittest.TestCase):
    def test_committed_recipe_targets_ui_and_fails_closed_until_step_f_authorization(self):
        self.assertEqual(compose.ACTIVE_RECIPE["leaf"], "ui")
        self.assertEqual(compose.ACTIVE_RECIPE["pinnedUiWasmVersion"], "1.11.1-kodex.f055e1ea6835")
        self.assertEqual(compose.ACTIVE_RECIPE["pinnedUiTextWasmVersion"], "1.11.1-kodex.6e550fd2196e")
        # Before Step F authorization, committed recipe MUST fail closed.
        if compose.ACTIVE_RECIPE["authorizedCommit"] is None:
            self.assertIsNone(compose.ACTIVE_RECIPE["authorizedFiles"])
            self.assertIsNone(compose.ACTIVE_RECIPE["authorizedPayloadSha256"])
            with tempfile.TemporaryDirectory() as temporary:
                root, identity, _, _ = self.build_bundle(Path(temporary), leaf="ui")
                with self.assertRaisesRegex(ValueError, "Missing authorized payload SHA-256"):
                    compose.payload(root, identity, recipe=compose.ACTIVE_RECIPE)
        else:
            commit = compose.ACTIVE_RECIPE["authorizedCommit"]
            expected_version = f"1.11.1-kodex.{commit[:12]}"
            authorized_files = compose.ACTIVE_RECIPE["authorizedFiles"]
            self.assertEqual(
                set(authorized_files),
                compose.expected_payload_paths(compose.LEAVES["ui"], expected_version),
            )
            self.assertEqual(
                compose.ACTIVE_RECIPE["authorizedPayloadSha256"],
                compose.canonical_payload_sha256(authorized_files),
            )

        rendered_sh = compose.render_recipe(compose.ACTIVE_RECIPE, fmt="sh")
        self.assertIn("COMPOSE_LEAF=ui", rendered_sh)
        self.assertIn("COMPOSE_MODULE=ui-wasm-js", rendered_sh)
        self.assertIn("COMPOSE_GRADLE_TASK=:publishWasmJsPublicationToForkStagingRepository", rendered_sh)
        self.assertIn("COMPOSE_PINNED_UI_VERSION=1.11.1-kodex.f055e1ea6835", rendered_sh)
        self.assertIn("COMPOSE_PINNED_UI_TEXT_VERSION=1.11.1-kodex.6e550fd2196e", rendered_sh)

    def test_refuses_republishing_pinned_ui_and_ui_text_coordinates(self):
        pinned_ui_commit = "f055e1ea6835" + "0" * 28
        recipe_ui = {
            "leaf": "ui",
            "pinnedUiWasmVersion": compose.PINNED_UI_WASM_VERSION,
            "pinnedUiTextWasmVersion": compose.PINNED_UI_TEXT_WASM_VERSION,
            "authorizedCommit": pinned_ui_commit,
            "authorizedFiles": {},
            "authorizedPayloadSha256": "0" * 64,
        }
        wanted_ui = {
            "sourcePath": compose.SOURCE,
            "repository": compose.REPOSITORY,
            "leaf": "ui",
            "module": "ui-wasm-js",
            "commit": pinned_ui_commit,
            "tree": "b" * 40,
            "version": compose.PINNED_UI_WASM_VERSION,
        }
        with self.assertRaisesRegex(ValueError, "Refusing to republish"):
            compose.verify_authorized_digests(wanted_ui, {}, recipe=recipe_ui)

        pinned_text_commit = "6e550fd2196e" + "0" * 28
        recipe_text = {
            "leaf": "ui-text",
            "pinnedUiWasmVersion": compose.PINNED_UI_WASM_VERSION,
            "pinnedUiTextWasmVersion": compose.PINNED_UI_TEXT_WASM_VERSION,
            "authorizedCommit": pinned_text_commit,
            "authorizedFiles": {},
            "authorizedPayloadSha256": "0" * 64,
        }
        wanted_text = {
            "sourcePath": compose.SOURCE,
            "repository": compose.REPOSITORY,
            "leaf": "ui-text",
            "module": "ui-text-wasm-js",
            "commit": pinned_text_commit,
            "tree": "b" * 40,
            "version": compose.PINNED_UI_TEXT_WASM_VERSION,
        }
        with self.assertRaisesRegex(ValueError, "Refusing to republish"):
            compose.verify_authorized_digests(wanted_text, {}, recipe=recipe_text)

    def test_requires_all_16_ax_text_and_webgl_regressions_for_ui(self):
        required = compose.LEAVES["ui"]["requiredTests"]
        self.assertEqual(len(compose.AX_REGRESSIONS), 4)
        self.assertEqual(len(compose.TEXT_REGRESSIONS), 5)
        self.assertEqual(len(compose.WEBGL_REGRESSIONS), 7)
        self.assertEqual(len(required), 16)
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.write_report(root, required)
            self.assertEqual({"tests.xml"}, set(compose.verify_regressions(root, required)))

            # Missing any single WebGL, Text, or AX regression must fail.
            for probe_name in (
                next(iter(compose.WEBGL_REGRESSIONS)),
                next(iter(compose.TEXT_REGRESSIONS)),
                next(iter(compose.AX_REGRESSIONS)),
            ):
                with self.subTest(missing=probe_name):
                    self.write_report(root, required - {probe_name})
                    with self.assertRaisesRegex(ValueError, "required binary regressions"):
                        compose.verify_regressions(root, required)

    def test_rejects_failures_skips_and_duplicates(self):
        required = compose.LEAVES["ui"]["requiredTests"]
        for failure in ("failure", "error", "skipped"):
            with self.subTest(failure=failure), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                self.write_report(root, required, f"<{failure}/>")
                with self.assertRaisesRegex(ValueError, "Failed or skipped"):
                    compose.verify_regressions(root, required)
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.write_report(root, [*required, next(iter(compose.WEBGL_REGRESSIONS))])
            with self.assertRaisesRegex(ValueError, "Duplicate"):
                compose.verify_regressions(root, required)

    def test_ui_bundle_enforces_exact_five_file_closure_and_exact_unique_name(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, identity, recipe, _ = self.build_bundle(Path(temporary), leaf="ui")
            expected, marker = compose.payload(root, identity, recipe=recipe)
            # 5 payloads + 1 marker = 6 files, each with 4 checksum sidecars => 30 entries.
            self.assertEqual(30, len(expected))
            self.assertIn(marker, expected)
            self.assertEqual(compose.digest(expected[marker]).encode(), expected[marker + ".sha256"])

        # Wrong-leaf KLIB unique_name (ui-text prefix match trap!) MUST be rejected when validating ui leaf.
        with tempfile.TemporaryDirectory() as temporary:
            root, identity, recipe, _ = self.build_bundle(
                Path(temporary),
                leaf="ui",
                klib_unique_name=r"org.jetbrains.compose.ui\:ui-text",
            )
            with self.assertRaisesRegex(ValueError, "KLIB unique_name mismatch"):
                compose.payload(root, identity, recipe=recipe)

        # Wrong-leaf KLIB unique_name (ui instead of ui-text) MUST be rejected when validating ui-text leaf.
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
                leaf="ui",
                builtins_platform="JVM",
            )
            with self.assertRaisesRegex(ValueError, "Not a Wasm KLIB"):
                compose.payload(root, identity, recipe=recipe)

    def test_ui_rejects_missing_or_wrong_resources_zip_and_extra_files(self):
        # Missing resources variant in .module must be rejected for ui leaf.
        with tempfile.TemporaryDirectory() as temporary:
            root, identity, recipe, _ = self.build_bundle(
                Path(temporary),
                leaf="ui",
                include_resources=False,
            )
            with self.assertRaisesRegex(ValueError, "Missing required variant roles"):
                compose.payload(root, identity, recipe=recipe)

        # Extra unexpected file in bundle repo must be rejected.
        with tempfile.TemporaryDirectory() as temporary:
            root, identity, recipe, _ = self.build_bundle(Path(temporary), leaf="ui")
            version = identity["version"]
            extra = root / "repo" / "org/jetbrains/compose/ui/ui-wasm-js" / version / "unexpected.zip"
            extra.write_bytes(b"rogue")
            with self.assertRaisesRegex(ValueError, "Unexpected bundle files"):
                compose.payload(root, identity, recipe=recipe)

        # ui-text rejects a 5th kotlin_resources file.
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

    def test_rejects_source_mismatch_root_redirect_and_fork_dependency(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, identity, recipe, _ = self.build_bundle(Path(temporary), leaf="ui")
            with self.assertRaisesRegex(ValueError, "identity mismatch"):
                compose.payload(root, {**identity, "commit": "b" * 40}, recipe=recipe)

        with tempfile.TemporaryDirectory() as temporary:
            root, identity, recipe, _ = self.build_bundle(
                Path(temporary),
                leaf="ui",
                component_url="../../ui/unpublished.module",
            )
            with self.assertRaisesRegex(ValueError, "self-contained"):
                compose.payload(root, identity, recipe=recipe)

        with tempfile.TemporaryDirectory() as temporary:
            root, identity, recipe, _ = self.build_bundle(
                Path(temporary),
                leaf="ui",
                dep_version="1.11.1-kodex.6e550fd2196e",
            )
            with self.assertRaisesRegex(ValueError, "dependency closure must remain official"):
                compose.payload(root, identity, recipe=recipe)

    def test_seal_and_payload_block_tampering_any_of_five_files_even_if_receipt_rewritten(self):
        with tempfile.TemporaryDirectory() as temporary:
            workspace = Path(temporary) / "workspace"
            commit = "1234567890ab" + "c" * 28
            tree = "d" * 40
            recipe, wanted, files_meta = self.prepare_producer_workspace(workspace, commit, tree, leaf="ui")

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
                # 1. Exact matching authorized 5-file sizes + SHA-256 digests => seal succeeds.
                bundle_ok = Path(temporary) / "bundle-ok"
                compose.seal(workspace, bundle_ok, recipe=recipe)
                expected, marker = compose.payload(bundle_ok, wanted, recipe=recipe)
                self.assertEqual(30, len(expected))
                self.assertIn(marker, expected)

                # 2. Missing authorization => seal aborts without creating bundle.
                unauth_recipe = {
                    **recipe,
                    "authorizedCommit": None,
                    "authorizedFiles": None,
                    "authorizedPayloadSha256": None,
                }
                bundle_unauth = Path(temporary) / "bundle-unauth"
                with self.assertRaisesRegex(ValueError, "Missing authorized payload SHA-256"):
                    compose.seal(workspace, bundle_unauth, recipe=unauth_recipe)
                self.assertFalse(bundle_unauth.exists())

                # 3. Tamper kotlin_resources.zip in bundle AND rewrite bundle.json self-receipt => payload() MUST reject!
                res_rel = next(p for p in sorted(files_meta) if p.endswith("-kotlin_resources.kotlin_resources.zip"))
                tampered_res = b"fixture-resources-tampered"
                (bundle_ok / "repo" / res_rel).write_bytes(tampered_res)
                # Also update .module inside bundle to stay internally consistent, then rewrite bundle.json!
                bundle_manifest = json.loads((bundle_ok / "bundle.json").read_text())
                mod_rel = next(p for p in sorted(files_meta) if p.endswith(".module"))
                mod_doc = json.loads((bundle_ok / "repo" / mod_rel).read_text())
                for variant in mod_doc["variants"]:
                    for item in variant["files"]:
                        if item["url"] == res_rel.rsplit("/", 1)[-1]:
                            item["size"] = len(tampered_res)
                            for alg in ("md5", "sha1", "sha256", "sha512"):
                                item[alg] = hashlib.new(alg, tampered_res).hexdigest()
                new_mod_bytes = json.dumps(mod_doc, indent=2).encode("utf-8")
                (bundle_ok / "repo" / mod_rel).write_bytes(new_mod_bytes)
                bundle_manifest["files"][res_rel] = {"size": len(tampered_res), "sha256": compose.digest(tampered_res)}
                bundle_manifest["files"][mod_rel] = {"size": len(new_mod_bytes), "sha256": compose.digest(new_mod_bytes)}
                bundle_manifest["payloadSha256"] = compose.canonical_payload_sha256(bundle_manifest["files"])
                (bundle_ok / "bundle.json").write_text(json.dumps(bundle_manifest, indent=2))
                with self.assertRaisesRegex(ValueError, "size mismatch|SHA-256 mismatch"):
                    compose.payload(bundle_ok, wanted, recipe=recipe)

                # 4. Tamper 1 of 5 files in producer verified-maven AND rewrite publication.json => seal() MUST reject!
                klib_rel = next(p for p in sorted(files_meta) if p.endswith(".klib"))
                klib_file = workspace / compose.SOURCE / "build/verified-maven" / klib_rel
                orig_klib = klib_file.read_bytes()
                # Same-size single-bit flip in trailing byte or append byte => blocked by SHA-256 / size check!
                drifted_klib = orig_klib[:-1] + bytes([orig_klib[-1] ^ 0x01])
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

                # Restore klib and verify wrong authorized size is also rejected.
                klib_file.write_bytes(orig_klib)
                receipt["files"][klib_rel] = {"size": len(orig_klib), "sha256": compose.digest(orig_klib)}
                receipt["payloadSha256"] = compose.canonical_payload_sha256(receipt["files"])
                receipt_path.write_text(json.dumps(receipt, indent=2))
                bad_size_files = {k: dict(v) for k, v in recipe["authorizedFiles"].items()}
                bad_size_files[klib_rel]["size"] += 1
                bad_size_recipe = {**recipe, "authorizedFiles": bad_size_files}
                bundle_bad_size = Path(temporary) / "bundle-bad-size"
                with self.assertRaisesRegex(ValueError, "Rebuilt payload size mismatch"):
                    compose.seal(workspace, bundle_bad_size, recipe=bad_size_recipe)
                self.assertFalse(bundle_bad_size.exists())

                # 5. Authorized commit mismatch => blocked!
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
        self.assertIn("COMPOSE_PINNED_UI_TEXT_VERSION", workflow)
        self.assertEqual(workflow.count("packages: write"), 1)
        build_job = workflow.split("\n  build:\n")[1].split("\n  publish:\n")[0]
        publish_job = workflow.split("\n  publish:\n")[1]
        self.assertIn("packages: read", build_job)
        self.assertIn("GITHUB_TOKEN: ${{ github.token }}", build_job)
        self.assertNotIn("packages: write", build_job)
        self.assertIn("packages: write", publish_job)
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
        include_resources=True,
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
            include_resources=include_resources,
        )
        return data

    @classmethod
    def build_bundle(
        cls,
        root,
        leaf="ui",
        klib_unique_name=None,
        builtins_platform="WASM",
        component_url=None,
        dep_version="1.11.1",
        include_resources=True,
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
            include_resources=include_resources,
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
            "pinnedUiTextWasmVersion": compose.PINNED_UI_TEXT_WASM_VERSION,
            "authorizedCommit": commit,
            "authorizedFiles": compose.sorted_payload_entries(files),
            "authorizedPayloadSha256": payload_sha,
        }
        return root, identity, recipe, files

    @classmethod
    def prepare_producer_workspace(cls, workspace, commit, tree, leaf="ui"):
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
            "pinnedUiTextWasmVersion": compose.PINNED_UI_TEXT_WASM_VERSION,
            "authorizedCommit": commit,
            "authorizedFiles": compose.sorted_payload_entries(files),
            "authorizedPayloadSha256": payload_sha,
        }
        return recipe, wanted, files


if __name__ == "__main__":
    unittest.main()
