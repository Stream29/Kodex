#!/usr/bin/env python3
"""Validate and publish the committed Compose Wasm leaf through main CI."""
import argparse
import hashlib
import hmac
import io
import json
import os
import re
import shlex
import shutil
import subprocess
import zipfile
from pathlib import Path
from xml.etree import ElementTree as ET

from contract import digest, encoded, require
from pipeline import live_main, require_trusted_event
from publisher import ENDPOINT, MavenHTTP, publish

SOURCE = "dependency-fix/compose-ui"
REPOSITORY = "Stream29/compose-multiplatform-core"
GROUP = "org.jetbrains.compose.ui"
PINNED_UI_WASM_VERSION = "1.11.1-kodex.f055e1ea6835"
PINNED_UI_TEXT_WASM_VERSION = "1.11.1-kodex.6e550fd2196e"

AX_REGRESSIONS = {
    "clickableControlsKeepTheirExplicitRoleAndExportCurrentCheckedOrSelectedState",
    "reusedLayoutCannotRetargetAnOldDomActionToANewSemanticsIdentity",
    "nestedOwnersRestoreAndLastRemovalClearsTheMirror",
    "retainedDomUsesCurrentActionAndDisabledAdmissionRatherThanCapturedConfig",
}
TEXT_REGRESSIONS = {
    "preparedTypefaceResolvesMultipleWeightsAndStylesWithoutRegressingDefaultFamilies",
    "preparedTypefaceMixedScriptShapesDistinctRunsGlyphsWidthsAndPixels",
    "preparedTypefaceValidatesAllAliasesBeforeRegisteringAnyFaceAndRejectsEmptyOrBlank",
    "preparedTypefaceHandlesDuplicateRegistrationAcrossWeightsFamiliesAndResolvers",
    "preparedTypefaceSurvivesDataCloseAndFollowsSafeSceneDisposalAndOwnerIsolationOrder",
}
WEBGL_REGRESSIONS = {
    "lossIsCancelledAndCollectorSurvives",
    "sameSizeRestoreRebinds",
    "fiveRecoveriesKeepPixels",
    "lostResizeUsesLatestBox",
    "visibleAndPageShowRedraw",
    "zeroBoxDefersAttachment",
    "queuedFrameCannotRetargetScene",
}
FOCUS_HYGIENE_REGRESSIONS = {
    "clipTargetReturnsCanvasOnlyWhenStillFocused",
    "clipTargetFallbackCleansUpWithoutClipboardEvent",
    "clipTargetDoesNotStealFocusMovedToExternalTextarea",
    "backingDomInputDisposeReturnsFocusToCanvasAndIsIdempotent",
    "backingDomInputFocusRafCancelledOnDisposeOrBlur",
}
# Legacy alias preserved for callers referencing the original 4 AX regressions.
REGRESSIONS = AX_REGRESSIONS

LEAVES = {
    "ui": {
        "leaf": "ui",
        "module": "ui-wasm-js",
        "groupPath": "org/jetbrains/compose/ui/ui-wasm-js",
        "gradleTask": ":publishWasmJsPublicationToForkStagingRepository",
        "klibUniqueName": "org.jetbrains.compose.ui:ui",
        "payloadSuffixes": (
            ".pom",
            ".module",
            ".klib",
            "-sources.jar",
            "-kotlin_resources.kotlin_resources.zip",
        ),
        "allowedUsages": ("kotlin-api", "kotlin-runtime", "kotlin-multiplatformresourcesjs"),
        "requiredTests": AX_REGRESSIONS | TEXT_REGRESSIONS | WEBGL_REGRESSIONS | FOCUS_HYGIENE_REGRESSIONS,
    },
    "ui-text": {
        "leaf": "ui-text",
        "module": "ui-text-wasm-js",
        "groupPath": "org/jetbrains/compose/ui/ui-text-wasm-js",
        "gradleTask": ":ui-text:publishWasmJsPublicationToForkStagingRepository",
        "klibUniqueName": "org.jetbrains.compose.ui:ui-text",
        "payloadSuffixes": (".pom", ".module", ".klib", "-sources.jar"),
        "allowedUsages": ("kotlin-api", "kotlin-runtime"),
        "requiredTests": AX_REGRESSIONS | TEXT_REGRESSIONS,
    },
}

# Committed deterministic target leaf recipe consumed by CI and local seal/publish.
# Never republish already pinned ui-wasm-js or ui-text-wasm-js coordinates.
# Before any main gitlink push that authorizes remote publication, populate
# authorizedCommit, authorizedFiles (sorted repo-relative path -> {"size": int, "sha256": hex})
# and authorizedPayloadSha256 with the independently authorized candidate digests.
# Leaving them None fails closed in BOTH `seal` and `publish` before any remote write.
ACTIVE_RECIPE = {
    "leaf": "ui",
    "pinnedUiWasmVersion": PINNED_UI_WASM_VERSION,
    "pinnedUiTextWasmVersion": PINNED_UI_TEXT_WASM_VERSION,
    "authorizedCommit": "b4093f1e8807a9f38207a060c1c85c462806e038",
    "authorizedFiles": {
        "org/jetbrains/compose/ui/ui-wasm-js/1.11.1-kodex.b4093f1e8807/ui-wasm-js-1.11.1-kodex.b4093f1e8807-kotlin_resources.kotlin_resources.zip": {
            "size": 342,
            "sha256": "ed05e3212875af365fb5ad391fd3ec04864c3d79e868d038f683ff58551dcbaa",
        },
        "org/jetbrains/compose/ui/ui-wasm-js/1.11.1-kodex.b4093f1e8807/ui-wasm-js-1.11.1-kodex.b4093f1e8807-sources.jar": {
            "size": 855793,
            "sha256": "fac9b60060865a1c906418980c608c3e509c7bb42047db1e52be2b82c75d3bcd",
        },
        "org/jetbrains/compose/ui/ui-wasm-js/1.11.1-kodex.b4093f1e8807/ui-wasm-js-1.11.1-kodex.b4093f1e8807.klib": {
            "size": 2471473,
            "sha256": "eb0426f87951138fd2a700e0b0305defc68d797179fc34d4c894f99185a1c748",
        },
        "org/jetbrains/compose/ui/ui-wasm-js/1.11.1-kodex.b4093f1e8807/ui-wasm-js-1.11.1-kodex.b4093f1e8807.module": {
            "size": 15189,
            "sha256": "c399d4b861ff16987bf172ac12cf5bfda459c70059459cbadbb537d63265db29",
        },
        "org/jetbrains/compose/ui/ui-wasm-js/1.11.1-kodex.b4093f1e8807/ui-wasm-js-1.11.1-kodex.b4093f1e8807.pom": {
            "size": 6142,
            "sha256": "1cbdd6954267a0c3b9f57bd69b1bad16ba1230b0acf7f6e4252588fa6972c9da",
        },
    },
    "authorizedPayloadSha256": "7c5b30a81da6583b213a8f5dc2fccaec999e490ade21200550e1ebab818debed",
}


def git(root, *arguments):
    return subprocess.check_output(["git", "-C", str(root), *arguments], text=True).strip()


def resolve_recipe(recipe=None):
    selected = ACTIVE_RECIPE if recipe is None else recipe
    require(isinstance(selected, dict), "Recipe must be a mapping")
    leaf = selected.get("leaf")
    require(leaf in LEAVES, f"Unsupported Compose Wasm leaf in recipe: {leaf}")
    require(
        selected.get("pinnedUiWasmVersion") == PINNED_UI_WASM_VERSION,
        "Recipe must retain the pinned ui-wasm-js coordinate",
    )
    require(
        selected.get("pinnedUiTextWasmVersion") == PINNED_UI_TEXT_WASM_VERSION,
        "Recipe must retain the pinned ui-text-wasm-js coordinate",
    )
    return selected, LEAVES[leaf]


def expected_payload_paths(spec, version):
    base = f"{spec['groupPath']}/{version}"
    stem = f"{spec['module']}-{version}"
    return {f"{base}/{stem}{suffix}" for suffix in spec["payloadSuffixes"]}


def sorted_payload_entries(files_metadata):
    return {
        path: {"size": int(files_metadata[path]["size"]), "sha256": files_metadata[path]["sha256"]}
        for path in sorted(files_metadata)
    }


def sorted_payload_digests(files_metadata):
    return {path: files_metadata[path]["sha256"] for path in sorted(files_metadata)}


def canonical_payload_sha256(files_metadata):
    lines = "".join(
        f"{files_metadata[path]['sha256']}  {path}\n"
        for path in sorted(files_metadata)
    )
    return digest(lines.encode("utf-8"))


def verify_authorized_digests(wanted_identity, files_metadata, recipe=None):
    selected, spec = resolve_recipe(recipe)
    require(wanted_identity.get("leaf") == spec["leaf"], "Identity leaf mismatch with committed recipe")
    require(wanted_identity.get("module") == spec["module"], "Identity module mismatch with committed recipe")
    version = wanted_identity["version"]
    if spec["leaf"] == "ui":
        require(
            version != PINNED_UI_WASM_VERSION,
            "Refusing to republish already pinned ui-wasm-js coordinate",
        )
    elif spec["leaf"] == "ui-text":
        require(
            version != PINNED_UI_TEXT_WASM_VERSION,
            "Refusing to republish already pinned ui-text-wasm-js coordinate",
        )
    authorized_commit = selected.get("authorizedCommit")
    authorized_files = selected.get("authorizedFiles")
    authorized_aggregate = selected.get("authorizedPayloadSha256")
    require(
        isinstance(authorized_commit, str)
        and re.fullmatch(r"[0-9a-f]{40}", authorized_commit) is not None
        and isinstance(authorized_files, dict)
        and bool(authorized_files)
        and isinstance(authorized_aggregate, str)
        and re.fullmatch(r"[0-9a-f]{64}", authorized_aggregate) is not None,
        "Missing authorized payload SHA-256 digests in committed recipe; refusing to seal or publish",
    )
    require(
        hmac.compare_digest(authorized_commit, wanted_identity["commit"]),
        "Producer commit does not match authorized recipe commit",
    )
    expected_paths = expected_payload_paths(spec, version)
    require(
        set(authorized_files) == expected_paths,
        "Authorized file digest set does not match expected leaf closure",
    )
    require(
        set(files_metadata) == expected_paths,
        "Rebuilt file set does not match expected leaf closure",
    )
    authorized_sorted = {}
    for path in sorted(expected_paths):
        entry = authorized_files[path]
        require(
            isinstance(entry, dict)
            and set(entry) == {"size", "sha256"}
            and isinstance(entry["size"], int)
            and not isinstance(entry["size"], bool)
            and entry["size"] > 0
            and isinstance(entry["sha256"], str)
            and re.fullmatch(r"[0-9a-f]{64}", entry["sha256"]) is not None,
            f"Invalid authorized size/SHA-256 entry for {path}",
        )
        authorized_sorted[path] = {"size": entry["size"], "sha256": entry["sha256"]}
    expected_aggregate = canonical_payload_sha256(authorized_sorted)
    require(
        hmac.compare_digest(authorized_aggregate, expected_aggregate),
        "Committed authorizedPayloadSha256 is inconsistent with authorizedFiles",
    )
    size_mismatched = [
        path for path in sorted(expected_paths)
        if files_metadata[path].get("size") != authorized_sorted[path]["size"]
    ]
    require(
        not size_mismatched,
        "Rebuilt payload size mismatch against authorized entries: " + ", ".join(size_mismatched),
    )
    actual_digests = sorted_payload_digests(files_metadata)
    mismatched = [
        path for path in sorted(expected_paths)
        if not hmac.compare_digest(actual_digests[path], authorized_sorted[path]["sha256"])
    ]
    require(
        not mismatched,
        "Rebuilt payload SHA-256 mismatch against authorized digests: " + ", ".join(mismatched),
    )
    actual_aggregate = canonical_payload_sha256(files_metadata)
    require(
        hmac.compare_digest(actual_aggregate, authorized_aggregate),
        "Rebuilt canonical sorted payload SHA-256 mismatch against authorized digest",
    )
    return actual_aggregate


def identity(root, recipe=None):
    _, spec = resolve_recipe(recipe)
    source = root / SOURCE
    commit = git(source, "rev-parse", "HEAD")
    require(re.fullmatch(r"[0-9a-f]{40}", commit), "Invalid producer commit")
    pin = git(root, "ls-tree", "HEAD", "--", SOURCE).split()
    require(
        len(pin) == 4 and pin[:2] == ["160000", "commit"] and pin[2] == commit,
        "Producer differs from the reviewed product gitlink",
    )
    require(
        not git(source, "status", "--porcelain", "--untracked-files=normal"),
        "Producer must be clean",
    )
    require(
        git(source, "remote", "get-url", "origin") in {
            f"https://github.com/{REPOSITORY}.git",
            f"git@github.com:{REPOSITORY}.git",
        },
        "Unexpected producer repository",
    )
    version = "1.11.1-kodex." + commit[:12]
    if spec["leaf"] == "ui":
        require(
            version != PINNED_UI_WASM_VERSION,
            "Refusing to republish already pinned ui-wasm-js coordinate",
        )
    elif spec["leaf"] == "ui-text":
        require(
            version != PINNED_UI_TEXT_WASM_VERSION,
            "Refusing to republish already pinned ui-text-wasm-js coordinate",
        )
    return {
        "sourcePath": SOURCE,
        "repository": REPOSITORY,
        "leaf": spec["leaf"],
        "module": spec["module"],
        "commit": commit,
        "tree": git(source, "rev-parse", "HEAD^{tree}"),
        "version": version,
    }


def verify_regressions(report_directory, required_tests=None):
    wanted = AX_REGRESSIONS if required_tests is None else set(required_tests)
    found = set()
    reports = list(report_directory.glob("*.xml"))
    require(reports, "Missing binary-only browser regression reports")
    for path in reports:
        report = ET.parse(path).getroot()
        for test in report.iter("testcase"):
            require(
                not any(test.find(name) is not None for name in ("failure", "error", "skipped")),
                "Failed or skipped binary regression",
            )
            name = test.attrib.get("name", "").split("[", 1)[0].strip()
            if name in wanted:
                require(name not in found, "Duplicate binary regression")
                found.add(name)
    missing = sorted(wanted - found)
    require(not missing, f"All {len(wanted)} required binary regressions must execute; missing: {missing}")
    return {p.name: digest(p.read_bytes()) for p in sorted(reports)}


def verify_pom(pom_bytes, spec, version):
    require(b"<!DOCTYPE" not in pom_bytes and b"<!ENTITY" not in pom_bytes, "Unsafe POM XML")
    pom = ET.fromstring(pom_bytes)
    ns = {"m": "http://maven.apache.org/POM/4.0.0"}
    for field, value in (("groupId", GROUP), ("artifactId", spec["module"]), ("version", version)):
        require(pom.findtext("m:" + field, namespaces=ns) == value, "Unexpected POM identity")
    for dep in pom.findall("m:dependencies/m:dependency", ns):
        require(
            "-kodex." not in (dep.findtext("m:version", namespaces=ns) or ""),
            "POM dependency closure must remain official",
        )


def verify_klib_manifest(klib_bytes, spec):
    unique_name = spec["klibUniqueName"]
    escaped_unique = unique_name.replace(":", r"\:")
    unique_pattern = re.compile(
        rf"(?m)^unique_name=(?:{re.escape(escaped_unique)}|{re.escape(unique_name)})$"
    )
    with zipfile.ZipFile(io.BytesIO(klib_bytes)) as archive:
        require(archive.testzip() is None, "Corrupt KLIB archive")
        require("default/manifest" in archive.namelist(), "Missing KLIB manifest")
        manifest = archive.read("default/manifest").decode("utf-8").replace("\r\n", "\n").replace("\r", "\n")
    require(unique_pattern.search(manifest) is not None, f"KLIB unique_name mismatch for {spec['module']}")
    require(re.search(r"(?m)^builtins_platform=WASM$", manifest) is not None, "Not a Wasm KLIB")


def verify_module_metadata(module_bytes, spec, version, raw_files):
    module = json.loads(module_bytes)
    require(module.get("formatVersion") == "1.1", "Unexpected GMM version")
    require(next(iter(module), None) == "formatVersion", "Gradle metadata requires formatVersion first")
    component = module.get("component", {})
    require(
        component.get("group") == GROUP
        and component.get("module") == spec["module"]
        and component.get("version") == version
        and "url" not in component,
        "Non-self-contained Wasm metadata",
    )
    base = f"{spec['groupPath']}/{version}"
    expected_names = {p.rsplit("/", 1)[-1] for p in expected_payload_paths(spec, version)}
    allowed_names = set(expected_names)
    if spec["leaf"] == "ui":
        allowed_names.add(f"ui-{version}.kotlin_resources.zip")
    roles = set()
    for variant in module.get("variants", []):
        require("available-at" not in variant, "Wasm leaf must not redirect")
        attrs = variant.get("attributes", {})
        require(
            attrs.get("org.jetbrains.kotlin.platform.type") == "wasm"
            and attrs.get("org.jetbrains.kotlin.wasm.target") == "js",
            "Unexpected Wasm variant platform",
        )
        usage = attrs.get("org.gradle.usage")
        require(usage in spec["allowedUsages"], f"Unexpected variant usage for {spec['module']}: {usage}")
        category = attrs.get("org.gradle.category")
        if category == "library" and usage in ("kotlin-api", "kotlin-runtime"):
            roles.add(usage)
        elif category == "library" and usage == "kotlin-multiplatformresourcesjs":
            roles.add(usage)
        elif category == "documentation":
            require(
                attrs.get("org.gradle.docstype") == "sources" and usage == "kotlin-runtime",
                "Unexpected documentation variant",
            )
            roles.add("sources")
        for item in variant.get("files", []):
            url = item.get("url")
            require(url in expected_names and item.get("name") in allowed_names, "Unexpected variant artifact")
            data = raw_files[f"{base}/{url}"]
            require(item.get("size") == len(data), "Module artifact size mismatch")
            for algorithm in ("md5", "sha1", "sha256", "sha512"):
                if algorithm in item:
                    require(
                        item[algorithm] == hashlib.new(algorithm, data).hexdigest(),
                        "Module artifact digest mismatch",
                    )
        for dependency in variant.get("dependencies", []) + variant.get("dependencyConstraints", []):
            require(
                "-kodex." not in dependency.get("version", {}).get("requires", ""),
                "Module dependency closure must remain official",
            )
    expected_roles = {"kotlin-api", "kotlin-runtime", "sources"}
    if spec["leaf"] == "ui":
        expected_roles.add("kotlin-multiplatformresourcesjs")
    require(roles == expected_roles, f"Missing required variant roles: expected {sorted(expected_roles)}, got {sorted(roles)}")


def payload(bundle, wanted_identity, recipe=None):
    selected, spec = resolve_recipe(recipe)
    manifest = json.loads((bundle / "bundle.json").read_text())
    require(manifest["identity"] == wanted_identity, "Bundle source identity mismatch")
    version = wanted_identity["version"]
    base = f"{spec['groupPath']}/{version}"
    stem = f"{spec['module']}-{version}"
    expected_names = expected_payload_paths(spec, version)
    require(set(manifest["files"]) == expected_names, "Unexpected Wasm publication closure")
    actual_names = {
        p.relative_to(bundle / "repo").as_posix()
        for p in (bundle / "repo").rglob("*")
        if p.is_file()
    }
    require(actual_names == expected_names, "Unexpected bundle files")
    require(
        not any(p.is_symlink() for p in (bundle / "repo").rglob("*")),
        "Publication cannot contain symlinks",
    )
    raw = {}
    recomputed_files = {}
    for path in sorted(expected_names):
        data = (bundle / "repo" / path).read_bytes()
        meta = {"size": len(data), "sha256": digest(data)}
        require(manifest["files"][path] == meta, "Bundle digest mismatch")
        raw[path] = data
        recomputed_files[path] = meta
    verify_pom(raw[f"{base}/{stem}.pom"], spec, version)
    verify_module_metadata(raw[f"{base}/{stem}.module"], spec, version, raw)
    verify_klib_manifest(raw[f"{base}/{stem}.klib"], spec)
    actual_aggregate = canonical_payload_sha256(recomputed_files)
    require(
        manifest.get("payloadSha256") == actual_aggregate,
        "Bundle canonical payloadSha256 mismatch",
    )
    # Independently verify against committed recipe (never trusting bundle.json self-attestation).
    verify_authorized_digests(wanted_identity, recomputed_files, selected)
    require(
        manifest["regressions"] and set(manifest["testMethods"]) == spec["requiredTests"],
        "Missing binary regression gate",
    )
    marker = f"{base}/{stem}-kodex-build.json"
    raw[marker] = encoded(manifest)
    expected = dict(raw)
    for path, data in raw.items():
        for algorithm in ("sha1", "sha256", "sha512", "md5"):
            expected[path + "." + algorithm] = hashlib.new(algorithm, data).hexdigest().encode()
    return expected, marker


def seal(root, output, recipe=None):
    selected, spec = resolve_recipe(recipe)
    wanted = identity(root, selected)
    source = root / SOURCE
    receipt = json.loads((source / "build/publication.json").read_text())
    require(
        all(receipt.get(name) == wanted[name] for name in ("leaf", "module", "commit", "tree", "version")),
        "Candidate does not match producer",
    )
    expected_paths = expected_payload_paths(spec, wanted["version"])
    require(set(receipt["files"]) == expected_paths, "Candidate file closure mismatch")

    rebuilt_bytes = {}
    actual_files = {}
    for path in sorted(expected_paths):
        require(
            path.startswith(f"{spec['groupPath']}/{wanted['version']}/")
            and ".." not in path.split("/")
            and "\\" not in path,
            "Unsafe payload path",
        )
        data = (source / "build/verified-maven" / path).read_bytes()
        meta = {"size": len(data), "sha256": digest(data)}
        require(receipt["files"][path] == meta, "Candidate changed")
        rebuilt_bytes[path] = data
        actual_files[path] = meta

    payload_sha = canonical_payload_sha256(actual_files)
    require(receipt.get("payloadSha256") == payload_sha, "Candidate payloadSha256 mismatch")

    # Enforce byte-for-byte size & SHA-256 comparison against committed authorized recipe BEFORE writing bundle.
    verify_authorized_digests(wanted, actual_files, selected)

    regression_reports = source / "binary-probe/build/test-results/wasmJsBrowserTest"
    reports = verify_regressions(regression_reports, spec["requiredTests"])
    require(not output.exists(), "Seal output must be fresh")
    output.mkdir(parents=True)
    repo = output / "repo"
    repo.mkdir()
    for path, data in rebuilt_bytes.items():
        target = repo / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
    manifest = {
        "identity": wanted,
        "files": actual_files,
        "payloadSha256": payload_sha,
        "patchSha256": receipt["patchSha256"],
        "regressions": reports,
        "testMethods": sorted(spec["requiredTests"]),
    }
    (output / "bundle.json").write_bytes(encoded(manifest))
    payload(output, wanted, selected)
    shutil.copytree(regression_reports, output / "binary-test-results")
    print(
        f"Sealed {spec['module']}:{wanted['version']}: "
        f"{len(actual_files)} payloads (sha256={payload_sha[:12]}), "
        f"{len(spec['requiredTests'])} executed regressions"
    )


def render_recipe(recipe=None, fmt="json"):
    selected, spec = resolve_recipe(recipe)
    view = {
        "leaf": spec["leaf"],
        "module": spec["module"],
        "group": GROUP,
        "groupPath": spec["groupPath"],
        "gradleTask": spec["gradleTask"],
        "klibUniqueName": spec["klibUniqueName"],
        "pinnedUiWasmVersion": selected["pinnedUiWasmVersion"],
        "pinnedUiTextWasmVersion": selected["pinnedUiTextWasmVersion"],
        "payloadCount": len(spec["payloadSuffixes"]),
        "authorizedCommit": selected.get("authorizedCommit"),
        "authorizedPayloadSha256": selected.get("authorizedPayloadSha256"),
    }
    if fmt == "json":
        return json.dumps(view, indent=2, sort_keys=True)
    if fmt == "sh":
        assignments = [
            ("COMPOSE_LEAF", spec["leaf"]),
            ("COMPOSE_MODULE", spec["module"]),
            ("COMPOSE_GRADLE_TASK", spec["gradleTask"]),
            ("COMPOSE_PINNED_UI_VERSION", selected["pinnedUiWasmVersion"]),
            ("COMPOSE_PINNED_UI_TEXT_VERSION", selected["pinnedUiTextWasmVersion"]),
        ]
        return "\n".join(f"{key}={shlex.quote(value)}" for key, value in assignments)
    raise ValueError(f"Unsupported recipe format: {fmt}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("recipe", "seal", "publish"))
    parser.add_argument("--root", type=Path, default=Path.cwd())
    parser.add_argument("--bundle", type=Path)
    parser.add_argument("--format", choices=("json", "sh"), default="json")
    args = parser.parse_args()
    if args.command == "recipe":
        print(render_recipe(ACTIVE_RECIPE, fmt=args.format))
        return
    require(args.bundle is not None, "--bundle is required")
    root = args.root.resolve()
    if args.command == "seal":
        seal(root, args.bundle.resolve(), ACTIVE_RECIPE)
        return
    require(
        os.environ.get("GITHUB_ACTIONS") == "true"
        and os.environ.get("GITHUB_REPOSITORY") == "Stream29/Kodex"
        and os.environ.get("GITHUB_REF") == "refs/heads/main"
        and os.environ.get("GITHUB_EVENT_NAME") in ("push", "workflow_dispatch"),
        "Only reviewed main CI can upload packages",
    )
    require_trusted_event()
    require(
        git(root, "rev-parse", "HEAD") == os.environ.get("GITHUB_SHA"),
        "Checkout differs from the reviewed CI event",
    )
    selected, spec = resolve_recipe(ACTIVE_RECIPE)
    wanted = identity(root, selected)
    expected, marker = payload(args.bundle.resolve(), wanted, selected)
    manifest = json.loads((args.bundle / "bundle.json").read_text())
    require(
        verify_regressions(args.bundle / "binary-test-results", spec["requiredTests"])
        == manifest["regressions"],
        "Regression receipts changed",
    )
    actor, token = os.environ.get("GITHUB_ACTOR"), os.environ.get("GITHUB_TOKEN")
    require(actor and token, "Missing CI package credentials")
    state = publish(
        MavenHTTP(ENDPOINT, actor, token),
        expected,
        marker,
        lambda: live_main(os.environ["GITHUB_SHA"]),
    )
    print(f"{state}: {spec['module']}:{wanted['version']}, {len(expected)} immutable files read back")


if __name__ == "__main__":
    main()
