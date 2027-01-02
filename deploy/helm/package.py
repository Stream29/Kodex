#!/usr/bin/env python3
"""H2.3 / H2.4 / H4 whitelist Helm chart packager, archive auditor, and OCI publisher.

Implements the root packaging entry point for `deploy/helm/`:
- Enforces the pinned Helm 3.20.2 binary with mode-bound path isolation (`production` strictly
  host-locked to `PINNED_HELM_PATHS[platform]`; `rehearsal` requiring an externally pre-provisioned
  or bundle-locked isolated path without production fallback or request-selected executables),
  mandatory SHA-256 verification, `HELM_DRIVER=configmap`, zero plugins, and zero PATH fallback.
- Stages `kodex-infra` observation originals strictly from the closed 14-file H2.3 whitelist
  (`deploy/otel/*` and optional `deploy/k8s/capacity/*`) into a private `0700` staging
  workspace, verifying byte size and SHA-256 at source, staging, and `.tgz` member levels
  without ever polluting the repository `kodex-infra/files/` directory.
- Enforces the H4 handoff gate on `kodex-migrate`: refuses to package or push the H2 skeleton
  and requires H4's finalized runtime templates and closed file manifest.
- Rejects secrets, `environments/`, `access/`, subcharts (`charts/`), symlinks, special files,
  non-whitelisted files, Helm hooks, `lookup`/`tpl` calls, `kind: Secret` templates, and
  same-version-different-content overwrites locally and in OCI registries.
- Publishes exact pre-audited `.tgz` bytes (never repacking on push) to
  `oci://<registry>/charts` and verifies OCI manifest digest, Helm OCI config/layer mediaTypes,
  `.tgz` SHA-256, and actual `.tgz` members via zero-credential anonymous read-back.
"""

from __future__ import annotations

import argparse
import base64
from contextlib import contextmanager
import fcntl
import hashlib
import http.client
import io
import json
import math
import os
import platform
import re
import shutil
import ssl
import stat
import subprocess
import sys
import tarfile
import tempfile
from collections.abc import Iterator, Mapping
from dataclasses import dataclass
from pathlib import Path
from typing import Any
from urllib.parse import urlencode, urljoin, urlparse

PACKAGING_MANIFEST_FORMAT: str = "kodex-helm-packaging/v1"
H4_MANIFEST_FORMAT: str = "kodex-migrate-h4-manifest/v1"

PINNED_HELM_VERSION: str = "3.20.2"
PINNED_HELM_DRIVER: str = "configmap"
PINNED_HELM_PATHS: dict[str, Path] = {
    "darwin/arm64": Path("/Users/stream/.local/lib/kodex-deploy/bin/helm-3.20.2"),
    "linux/amd64": Path("/home/stream/.local/lib/kodex-deploy/bin/helm-3.20.2"),
}
FORBIDDEN_AMBIENT_BIN_DIRS: frozenset[Path] = frozenset(
    {
        Path("/bin"),
        Path("/sbin"),
        Path("/usr/bin"),
        Path("/usr/sbin"),
        Path("/usr/local/bin"),
        Path("/usr/local/sbin"),
        Path("/opt/homebrew/bin"),
        Path("/opt/homebrew/sbin"),
    }
)
FORBIDDEN_ESCALATION_BINARIES: frozenset[str] = frozenset(
    {"sudo", "su", "doas", "pkexec", "run0"}
)
FORBIDDEN_HELM_SHELL_WRAPPERS: frozenset[str] = frozenset(
    {"env", "sh", "bash", "zsh", "dash", "ksh", "csh", "tcsh", "fish"}
)
_FORBIDDEN_HELM_FILENAMES: frozenset[str] = frozenset(
    {
        "lock",
        "active",
        "before.json",
        "events.jsonl",
        "status.json",
        "plan.json",
        "plan.json.sig",
        "release.json",
        "release.json.sig",
        "allowed_signers",
        "kubeconfig",
        "app.kubeconfig",
        "infra.kubeconfig",
        "auth.yml",
        "smtp.json",
        "smtp-config.json",
        "env",
        "oss-static.env",
        "aot-image.json",
        "oss-published.json",
        "verified.json",
        "k8s_cutover.py",
        "values-prod.yaml",
        "values-rehearsal.yaml",
        "release-values.yaml",
        "registry.json",
        "config.json",
        ".env",
        ".netrc",
        ".npmrc",
        ".git-credentials",
        ".ds_store",
        ".gitignore",
        ".helmignore",
        "shadow",
        "gshadow",
        "id_rsa",
        "id_ed25519",
        "id_ecdsa",
    }
)
_FORBIDDEN_HELM_EXTENSIONS: tuple[str, ...] = (
    ".kubeconfig",
    ".pem",
    ".key",
    ".p12",
    ".pfx",
    ".jks",
    ".keystore",
    ".kdbx",
    ".sig",
    ".env",
    ".pyc",
    ".pyo",
    ".pyd",
    ".so",
    ".dylib",
    ".swp",
    ".bak",
    ".tmp",
    ".orig",
    ".tar",
    ".tgz",
    ".zip",
    ".jar",
    ".log",
    ".jsonl",
    ".sqlite",
    ".db",
)
PRODUCTION_PUBLISH_LOCK_DIR: Path = Path("/var/lib/kodex-deploy/publish-locks")
_FORBIDDEN_PUBLISH_LOCK_ENV_VARS: tuple[str, ...] = (
    "KODEX_HELM_PUBLISH_LOCK_DIR",
    "KODEX_OCI_PUBLISH_LOCK_DIR",
)
_PROTECTED_PRODUCTION_ROOTS: tuple[tuple[str, Path], ...] = (
    ("production executor tool_lib_root", Path("/home/stream/.local/lib/kodex-deploy")),
    ("production sender tool_lib_root", Path("/Users/stream/.local/lib/kodex-deploy")),
    ("production state_root", Path("/home/stream/.local/state/kodex-deploy")),
    ("production app kubeconfig dir", Path("/home/stream/.config/kodex-deploy")),
    ("production infra lease root", Path("/run/kodex-deploy")),
    ("production trust root", Path("/etc/kodex-deploy")),
    ("production publish lock root", PRODUCTION_PUBLISH_LOCK_DIR),
    ("live production ops root", Path("/Users/stream/kodex-cloud/ops")),
)
_SAFE_ABS_POSIX_PATH_RE = re.compile(r"^/[A-Za-z0-9._/-]+$")
_NOFOLLOW_FLAG: int = getattr(os, "O_NOFOLLOW", 0)

PRODUCTION_REGISTRY_PREFIX: str = "ghcr.io/stream29"
CHART_PATH_PREFIX: str = "charts"
EXPECTED_SOURCE_ANNOTATION_KEY: str = "org.opencontainers.image.source"
EXPECTED_SOURCE_ANNOTATION_VALUE: str = "https://github.com/Stream29/Kodex"

OCI_IMAGE_MANIFEST_MEDIA_TYPE: str = "application/vnd.oci.image.manifest.v1+json"
HELM_CONFIG_MEDIA_TYPE: str = "application/vnd.cncf.helm.config.v1+json"
HELM_CHART_LAYER_MEDIA_TYPE: str = "application/vnd.cncf.helm.chart.content.v1.tar+gzip"

CHART_KEYS: tuple[str, ...] = ("infra", "app", "migrate")
CHART_NAME_BY_KEY: dict[str, str] = {
    "infra": "kodex-infra",
    "app": "kodex-app",
    "migrate": "kodex-migrate",
}
CHART_KEY_BY_NAME: dict[str, str] = {v: k for k, v in CHART_NAME_BY_KEY.items()}

_ALLOWED_MODES: frozenset[str] = frozenset({"production", "rehearsal"})
MAX_INT32_VERSION_PART: int = 2_147_483_647
LEGACY_WHITELISTED_POSTGRES_SCHEMA_VERSION: int = 33
ALLOWED_APP_RELEASE_RUNTIMES: frozenset[str] = frozenset({"jvm", "frozen-aot"})
_EXPECTED_APP_RELEASE_KEYS: frozenset[str] = frozenset(
    {"version", "postgresSchema", "runtime", "images", "turnKeys", "jvm", "frozenAot", "presealMount"}
)
_EXPECTED_APP_PHASES: tuple[str, ...] = (
    "adopt",
    "prepare-l7",
    "arm",
    "worker",
    "reset",
    "guard",
    "bridge",
    "b-only",
    "shrink",
    "api",
    "grow",
    "dual-route",
    "a-only",
    "retire",
    "serving",
    "admin",
    "stop-worker",
    "maintenance",
    "stopped",
    "start-worker",
    "start-app",
)
_SHA256_HEX_RE = re.compile(r"^[0-9a-f]{64}$")
_DIGEST_RE = re.compile(r"^sha256:([0-9a-f]{64})$")
_THREE_PART_VERSION_RE = re.compile(r"^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$")
_SEMVER_RE = re.compile(
    r"^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)"
    r"(?:-[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?"
    r"(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?$"
)
_REGISTRY_PREFIX_RE = re.compile(
    r"^[a-z0-9](?:[a-z0-9._-]*[a-z0-9])?(?::[0-9]{1,5})?(?:/[a-z0-9]+(?:[._-][a-z0-9]+)*)*$"
)
_HELM_PUSH_DIGEST_RE = re.compile(r"(?m)^Digest:\s*(sha256:[0-9a-f]{64})\s*$")
_WWW_AUTH_PARAM_RE = re.compile(r'([a-zA-Z_][a-zA-Z0-9_-]*)="([^"]*)"')
_APPROVED_DEFAULT_AUTH_HOSTS: dict[str, frozenset[str]] = {
    "ghcr.io": frozenset({"ghcr.io"}),
}

_GO_TEMPLATE_COMMENT_RE = re.compile(r"\{\{-?\s*/\*.*?\*/\s*-?\}\}", re.DOTALL)
_SECRET_CONTENT_PATTERNS: tuple[tuple[str, re.Pattern[str]], ...] = (
    ("private-key-block", re.compile(r"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----")),
    ("github-classic-token", re.compile(r"\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}\b")),
    ("github-fine-grained-token", re.compile(r"\bgithub_pat_[A-Za-z0-9_]{20,}\b")),
    ("aws-access-key", re.compile(r"\bAKIA[0-9A-Z]{16}\b")),
)
_FORBIDDEN_TEMPLATE_PATTERNS: tuple[tuple[str, re.Pattern[str]], ...] = (
    ("helm-hook-annotation", re.compile(r"helm\.sh/hook")),
    ("kubernetes-secret-kind", re.compile(r"(?m)^\s*kind\s*:\s*['\"]?Secret['\"]?\s*$")),
    ("helm-lookup-call", re.compile(r"\{\{[^}]*\blookup\b")),
    ("helm-tpl-call", re.compile(r"\{\{[^}]*\btpl\b")),
)
_FORBIDDEN_MIGRATE_TEMPLATE_PATTERNS: tuple[tuple[str, re.Pattern[str]], ...] = (
    ("job-ttl-after-finished", re.compile(r"(?m)^\s*ttlSecondsAfterFinished\s*:")),
    ("obsolete-await-decision", re.compile(r"\bawait-decision\b|\brollbackAuthRef\b|\bwaitingSeq\b")),
    ("forbidden-pods-exec", re.compile(r"pods/exec")),
)
_MAX_CHART_MEMBER_BYTES: int = 8 * 1024 * 1024
_MAX_OCI_RESPONSE_BYTES: int = 32 * 1024 * 1024


class HelmPackagingError(RuntimeError):
    """Base error for H2.3 / H2.4 / H4 chart packaging, auditing, and OCI operations."""


class HelmToolLockError(HelmPackagingError):
    """Raised when the pinned Helm 3.20.2 binary or its digest verification fails."""


class ChartWhitelistError(HelmPackagingError):
    """Raised when a source file, staged copy, or `.tgz` member violates the closed whitelist."""


class H4HandoffIncompleteError(HelmPackagingError):
    """Raised when `kodex-migrate` is still an H2 skeleton or lacks H4 finalization inputs."""


class ChartTagConflictError(HelmPackagingError):
    """Raised when a target local `.tgz` or OCI chart `<version>` holds different bytes."""


class ChartOciError(HelmPackagingError):
    """Raised on OCI Distribution protocol, trust, or read-back integrity errors."""


class ChartPublicationAmbiguousError(ChartOciError):
    """Raised when push completion cannot be confirmed; caller must reconcile without repacking."""

    def __init__(
        self,
        message: str,
        *,
        chart_name: str,
        version: str,
        repository: str,
        expected_package_sha256: str,
        package_path: Path,
        stage: str,
        reconciliation_status: str = "unreconciled",
        observed_digest: str | None = None,
    ) -> None:
        super().__init__(message)
        self.chart_name = chart_name
        self.version = version
        self.repository = repository
        self.expected_package_sha256 = expected_package_sha256
        self.package_path = package_path
        self.stage = stage
        self.reconciliation_status = reconciliation_status
        self.observed_digest = observed_digest

    def to_reconciliation_record(self) -> dict[str, Any]:
        return {
            "status": "unknown_external_effect",
            "chartName": self.chart_name,
            "version": self.version,
            "repository": self.repository,
            "expectedPackageSha256": self.expected_package_sha256,
            "packagePath": str(self.package_path),
            "stage": self.stage,
            "reconciliationStatus": self.reconciliation_status,
            "observedDigest": self.observed_digest,
            "policy": "preserve_audited_tgz_and_reconcile_without_repackaging",
            "reason": str(self),
        }


@dataclass(frozen=True)
class StagedSourceEntry:
    group: str
    source: str
    target: str
    size: int
    sha256: str

    def to_dict(self) -> dict[str, Any]:
        return {
            "group": self.group,
            "source": self.source,
            "target": self.target,
            "size": self.size,
            "sha256": self.sha256,
        }


@dataclass(frozen=True)
class ChartMetadata:
    api_version: str
    name: str
    chart_type: str
    version: str
    app_version: str | None
    annotations: dict[str, str]

    def to_dict(self) -> dict[str, Any]:
        return {
            "apiVersion": self.api_version,
            "name": self.name,
            "type": self.chart_type,
            "version": self.version,
            "appVersion": self.app_version,
            "annotations": dict(sorted(self.annotations.items())),
        }


@dataclass(frozen=True)
class ChartMemberRecord:
    path: str
    size: int
    sha256: str

    def to_dict(self) -> dict[str, Any]:
        return {
            "path": self.path,
            "size": self.size,
            "sha256": self.sha256,
        }


@dataclass(frozen=True)
class AuditedChartPackage:
    chart_key: str
    chart_name: str
    version: str
    package_path: Path | None
    package_sha256: str
    package_size: int
    metadata: ChartMetadata
    members: tuple[ChartMemberRecord, ...]
    staged_sources: tuple[StagedSourceEntry, ...]
    reused_existing_local: bool = False

    def to_dict(self) -> dict[str, Any]:
        return {
            "chartKey": self.chart_key,
            "chartName": self.chart_name,
            "version": self.version,
            "packagePath": str(self.package_path) if self.package_path is not None else None,
            "packageSha256": self.package_sha256,
            "packageSize": self.package_size,
            "reusedExistingLocalPackage": self.reused_existing_local,
            "chartMetadata": self.metadata.to_dict(),
            "memberCount": len(self.members),
            "members": [m.to_dict() for m in self.members],
            "stagedSources": [s.to_dict() for s in self.staged_sources],
        }


@dataclass(frozen=True)
class ChartPushResult:
    chart_key: str
    chart_name: str
    version: str
    oci_reference: str
    oci_digest: str
    package_sha256: str
    already_published: bool
    member_count: int
    reconciled_from_ambiguous: bool = False
    single_writer_lock_root: str | None = None
    single_writer_lock_path: str | None = None
    single_writer_lock_scope: str | None = None
    post_push_anonymous_readback_verified: bool = False

    def to_release_chart_descriptor(self) -> dict[str, Any]:
        """Matches H1.3 `release.schema.json` `charts.<key>` object exactly."""
        return {
            "version": self.version,
            "ociDigest": self.oci_digest,
            "packageSha256": self.package_sha256,
        }

    def to_dict(self) -> dict[str, Any]:
        return {
            "chartKey": self.chart_key,
            "chartName": self.chart_name,
            "ociReference": self.oci_reference,
            "alreadyPublished": self.already_published,
            "reconciledFromAmbiguous": self.reconciled_from_ambiguous,
            "memberCount": self.member_count,
            "singleWriterLockRoot": self.single_writer_lock_root,
            "singleWriterLockPath": self.single_writer_lock_path,
            "singleWriterLockScope": self.single_writer_lock_scope,
            "postPushAnonymousReadbackVerified": self.post_push_anonymous_readback_verified,
            "registrySideImmutabilityVerifiedByClient": False,
            "immutabilityAssurance": (
                "local_fixed_single_writer_lock+post_push_anonymous_readback_only;"
                "sole_writer_identity_and_registry_immutability_require_external_evidence"
            ),
            "chart": self.to_release_chart_descriptor(),
        }


@dataclass(frozen=True)
class ChartReadbackResult:
    chart_key: str
    chart_name: str
    version: str
    oci_reference: str
    oci_digest: str
    config_digest: str
    layer_digest: str
    package_sha256: str
    package_size: int
    member_count: int
    anonymous: bool

    def to_release_chart_descriptor(self) -> dict[str, Any]:
        return {
            "version": self.version,
            "ociDigest": self.oci_digest,
            "packageSha256": self.package_sha256,
        }

    def to_dict(self) -> dict[str, Any]:
        return {
            "chartKey": self.chart_key,
            "chartName": self.chart_name,
            "ociReference": self.oci_reference,
            "configDigest": self.config_digest,
            "layerDigest": self.layer_digest,
            "packageSize": self.package_size,
            "memberCount": self.member_count,
            "anonymous": self.anonymous,
            "chart": self.to_release_chart_descriptor(),
        }


@dataclass(frozen=True)
class HttpResponse:
    status: int
    headers: dict[str, str]
    body: bytes


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_digest(data: bytes) -> str:
    return f"sha256:{sha256_bytes(data)}"


def sha256_file(path: Path, chunk_size: int = 1024 * 1024) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        while True:
            chunk = handle.read(chunk_size)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def canonical_json_bytes(obj: Any) -> bytes:
    """H1.3 canonical UTF-8 JSON without trailing newline, rejecting non-finite floats."""
    return json.dumps(
        obj,
        sort_keys=True,
        ensure_ascii=False,
        separators=(",", ":"),
        allow_nan=False,
    ).encode("utf-8")


def _reject_duplicate_json_keys(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    out: dict[str, Any] = {}
    for key, value in pairs:
        if key in out:
            raise HelmPackagingError(f"Duplicate JSON object key: {key!r}.")
        out[key] = value
    return out


def _reject_non_finite_constant(token: str) -> Any:
    raise HelmPackagingError(f"Non-finite JSON constant is forbidden: {token!r}.")


def _reject_non_finite_float(raw: str) -> float:
    val = float(raw)
    if not math.isfinite(val):
        raise HelmPackagingError(f"Non-finite JSON float is forbidden: {raw!r}.")
    return val


def parse_strict_json(raw: bytes | str, label: str = "JSON") -> Any:
    text = raw.decode("utf-8") if isinstance(raw, (bytes, bytearray)) else raw
    try:
        return json.loads(
            text,
            object_pairs_hook=_reject_duplicate_json_keys,
            parse_constant=_reject_non_finite_constant,
            parse_float=_reject_non_finite_float,
        )
    except HelmPackagingError:
        raise
    except Exception as exc:
        raise HelmPackagingError(f"Failed to parse strict {label}: {exc}") from exc


def validate_sha256_hex(value: Any, label: str = "sha256") -> str:
    if not isinstance(value, str) or not _SHA256_HEX_RE.match(value):
        raise HelmPackagingError(f"{label} must be lowercase 64-hex SHA-256, got {value!r}.")
    return value


def validate_digest(value: Any, label: str = "digest") -> str:
    if not isinstance(value, str) or not _DIGEST_RE.match(value):
        raise HelmPackagingError(f"{label} must match sha256:<64-hex>, got {value!r}.")
    return value


def validate_semver(value: Any, label: str = "version") -> str:
    if not isinstance(value, str) or not _SEMVER_RE.match(value):
        raise HelmPackagingError(f"{label} must be a valid SemVer string, got {value!r}.")
    return value


def parse_three_part_version(value: Any, label: str = "version") -> tuple[int, int, int]:
    """Parses canonical DBXYZ R4 three-part ASCII X.Y.Z (`0..2147483647` per segment)."""
    if not isinstance(value, str) or not value.isascii():
        raise HelmPackagingError(f"{label} must be a canonical ASCII X.Y.Z string, got {value!r}.")
    match = _THREE_PART_VERSION_RE.match(value)
    if not match:
        raise HelmPackagingError(
            f"{label} must match canonical ASCII X.Y.Z without leading zeros, whitespace, or suffix, got {value!r}."
        )
    parts = tuple(int(group) for group in match.groups())
    for idx, part in enumerate(parts):
        if part < 0 or part > MAX_INT32_VERSION_PART:
            raise HelmPackagingError(
                f"{label} segment #{idx + 1} ({part}) exceeds int32 range 0..{MAX_INT32_VERSION_PART}."
            )
    return parts[0], parts[1], parts[2]


def validate_three_part_version(value: Any, label: str = "version") -> str:
    parse_three_part_version(value, label=label)
    return value


def compare_three_part_versions(left: str, right: str) -> int:
    left_tuple = parse_three_part_version(left, label="left version")
    right_tuple = parse_three_part_version(right, label="right version")
    if left_tuple < right_tuple:
        return -1
    if left_tuple > right_tuple:
        return 1
    return 0


def validate_app_postgres_schema(
    value: Any,
    *,
    app_version: str,
    runtime: str,
    allow_legacy_33: bool | None = None,
    label: str = "postgresSchema",
) -> str | int:
    """Validates HU39 R3 / DBXYZ R4 `kodex-app` `postgresSchema` (D) against `runtime` and `version` (V).

    - Canonical sparse schema string `X.Y.Z`: allowed ONLY when `runtime == 'jvm'` and `D <= V`.
    - Whitelisted legacy integer `33`:
      * under `runtime == 'frozen-aot'`: ONLY integer `33` is permitted (rejected if `allow_legacy_33 is False`);
      * under `runtime == 'jvm'`: permitted ONLY when caller explicitly passes `allow_legacy_33=True`
        for verified PG33 assets (e.g. `0.23.10` first rolling target on PG33); never opened by version range.
    - All other integers, booleans, floats, `'33'`, `'legacy33'`, `D > V`, and unknown types are rejected.
    """
    if not isinstance(runtime, str) or runtime not in ALLOWED_APP_RELEASE_RUNTIMES:
        raise HelmPackagingError(
            f"runtime must be one of {sorted(ALLOWED_APP_RELEASE_RUNTIMES)}, got {runtime!r}."
        )
    app_tuple = parse_three_part_version(app_version, label="version")
    if app_version == "0.23.9" and runtime != "frozen-aot":
        raise HelmPackagingError(
            f"version '0.23.9' is permitted ONLY as frozen source with runtime='frozen-aot' and {label}=33 "
            f"(JVM 0.23.9 is forbidden; got runtime={runtime!r})."
        )

    if isinstance(value, bool):
        raise HelmPackagingError(f"{label} must not be a boolean, got {value!r}.")
    if isinstance(value, int):
        if value != LEGACY_WHITELISTED_POSTGRES_SCHEMA_VERSION:
            raise HelmPackagingError(
                f"{label} integer form is restricted strictly to whitelisted legacy "
                f"{LEGACY_WHITELISTED_POSTGRES_SCHEMA_VERSION}, got {value!r}."
            )
        if runtime == "frozen-aot":
            if app_version != "0.23.9":
                raise HelmPackagingError(
                    f"{label}=33 under runtime='frozen-aot' is whitelisted ONLY for version '0.23.9', "
                    f"got {app_version!r}."
                )
            if allow_legacy_33 is False:
                raise HelmPackagingError(
                    f"{label}=33 was explicitly disallowed for runtime='frozen-aot'."
                )
            return value
        if app_version != "0.23.10":
            raise HelmPackagingError(
                f"{label}=33 under runtime='jvm' is whitelisted ONLY for version '0.23.10', "
                f"got {app_version!r}."
            )
        if allow_legacy_33 is not True:
            raise HelmPackagingError(
                f"{label}=33 on runtime='jvm' requires explicit verified PG33 whitelist "
                f"(allow_legacy_33=True); never open integer exceptions implicitly or by version range."
            )
        return value
    if isinstance(value, str):
        if runtime != "jvm":
            raise HelmPackagingError(
                f"{label} canonical string {value!r} is forbidden under runtime={runtime!r}; "
                f"frozen-aot only permits whitelisted legacy integer {LEGACY_WHITELISTED_POSTGRES_SCHEMA_VERSION}."
            )
        schema_tuple = parse_three_part_version(value, label=label)
        if schema_tuple < (0, 24, 0):
            raise HelmPackagingError(
                f"{label} canonical string {value!r} must be >= '0.24.0' (use integer 33 ONLY for whitelisted PG33)."
            )
        if schema_tuple > app_tuple:
            raise HelmPackagingError(
                f"{label} ({value!r}) must not exceed version ({app_version!r})."
            )
        return value
    raise HelmPackagingError(
        f"{label} must be a canonical X.Y.Z string or whitelisted legacy integer "
        f"{LEGACY_WHITELISTED_POSTGRES_SCHEMA_VERSION}, got {type(value).__name__}."
    )


def validate_app_release_identity(
    release: Mapping[str, Any],
    *,
    allow_legacy_33: bool | None = None,
    label: str = "release",
) -> dict[str, Any]:
    """Validates closed HU39 R3 `kodex-app` release identity (sole V from Kodex/version.txt, no businessProtocol)."""
    if not isinstance(release, Mapping):
        raise HelmPackagingError(f"{label} must be a mapping, got {type(release).__name__}.")
    if "businessProtocol" in release:
        raise HelmPackagingError(
            f"{label}.businessProtocol is forbidden under HU39 R3 (Kodex/version.txt is the sole V)."
        )
    version = validate_three_part_version(release.get("version"), label=f"{label}.version")
    runtime = release.get("runtime")
    if not isinstance(runtime, str) or runtime not in ALLOWED_APP_RELEASE_RUNTIMES:
        raise HelmPackagingError(
            f"{label}.runtime must be one of {sorted(ALLOWED_APP_RELEASE_RUNTIMES)}, got {runtime!r}."
        )
    schema = validate_app_postgres_schema(
        release.get("postgresSchema"),
        app_version=version,
        runtime=runtime,
        allow_legacy_33=allow_legacy_33,
        label=f"{label}.postgresSchema",
    )
    return {
        "version": version,
        "runtime": runtime,
        "postgresSchema": schema,
    }


def validate_mode(mode: str) -> str:
    if mode not in _ALLOWED_MODES:
        raise HelmPackagingError(f"mode must be one of {sorted(_ALLOWED_MODES)}, got {mode!r}.")
    return mode


def validate_registry_prefix(registry: str, mode: str) -> str:
    validate_mode(mode)
    if not isinstance(registry, str) or not _REGISTRY_PREFIX_RE.match(registry):
        raise HelmPackagingError(f"Invalid OCI registry prefix: {registry!r}.")
    if mode == "production":
        if registry != PRODUCTION_REGISTRY_PREFIX:
            raise HelmPackagingError(
                f"production mode requires registry {PRODUCTION_REGISTRY_PREFIX!r}, got {registry!r}."
            )
    else:
        if registry == PRODUCTION_REGISTRY_PREFIX or registry.startswith(f"{PRODUCTION_REGISTRY_PREFIX}/"):
            raise HelmPackagingError(
                f"rehearsal mode must use an isolated registry prefix, never {PRODUCTION_REGISTRY_PREFIX!r}."
            )
    return registry


def derive_chart_oci_coords(registry: str, chart_key: str, mode: str) -> tuple[str, str, str]:
    """Returns `(push_base_oci_url, oci_repo_full, chart_name)` under H2.4/H1.3 rules."""
    clean_registry = validate_registry_prefix(registry, mode)
    if chart_key not in CHART_NAME_BY_KEY:
        raise HelmPackagingError(f"Unknown chart key {chart_key!r}; expected one of {CHART_KEYS}.")
    chart_name = CHART_NAME_BY_KEY[chart_key]
    push_base = f"oci://{clean_registry}/{CHART_PATH_PREFIX}"
    oci_repo_full = f"{clean_registry}/{CHART_PATH_PREFIX}/{chart_name}"
    return push_base, oci_repo_full, chart_name


def default_helm_root() -> Path:
    return Path(__file__).resolve().parent


def default_repo_root(helm_root: Path | None = None) -> Path:
    root = (helm_root or default_helm_root()).resolve()
    if root.name != "helm" or root.parent.name != "deploy":
        raise HelmPackagingError(
            f"Expected packaging entry point under <repo>/deploy/helm/, got {root}."
        )
    return root.parent.parent


def default_whitelist_path(helm_root: Path | None = None) -> Path:
    return (helm_root or default_helm_root()) / "whitelist.json"


def current_host_platform_key() -> str:
    sys_name = platform.system().lower()
    machine = platform.machine().lower()
    if sys_name == "darwin" and machine in ("arm64", "aarch64"):
        return "darwin/arm64"
    if sys_name == "linux" and machine in ("x86_64", "amd64"):
        return "linux/amd64"
    raise HelmToolLockError(
        f"Unsupported host platform ({sys_name}/{machine}); H2.4 locks only darwin/arm64 (MacBook) "
        f"and linux/amd64 (Xiaoxin)."
    )


def _assert_no_symlink_components(root: Path, rel_path: str) -> Path:
    """Resolves `rel_path` strictly under `root`, rejecting symlinks on every component."""
    clean = normalize_rel_posix_path(rel_path)
    cur = root
    if cur.is_symlink():
        raise ChartWhitelistError(f"Root directory must not be a symlink: {cur}")
    for part in clean.split("/"):
        cur = cur / part
        if cur.is_symlink():
            raise ChartWhitelistError(f"Symlink component is forbidden: {cur}")
    resolved_root = root.resolve()
    resolved_target = cur.resolve()
    try:
        resolved_target.relative_to(resolved_root)
    except ValueError as exc:
        raise ChartWhitelistError(f"Path {rel_path!r} escapes root {resolved_root}.") from exc
    return cur


def normalize_rel_posix_path(raw_path: str, label: str = "path") -> str:
    if not isinstance(raw_path, str) or not raw_path:
        raise ChartWhitelistError(f"{label} must be a non-empty relative path.")
    if "\x00" in raw_path or "\\" in raw_path:
        raise ChartWhitelistError(f"{label} contains forbidden backslash or NUL byte: {raw_path!r}.")
    if raw_path.startswith("/") or re.match(r"^[A-Za-z]:", raw_path):
        raise ChartWhitelistError(f"{label} must be relative, not absolute: {raw_path!r}.")
    parts = raw_path.split("/")
    cleaned: list[str] = []
    for part in parts:
        if part in ("", ".", ".."):
            raise ChartWhitelistError(f"{label} contains illegal segment {part!r}: {raw_path!r}.")
        cleaned.append(part)
    return "/".join(cleaned)


def load_whitelist_manifest(path: Path | None = None) -> dict[str, Any]:
    target = path or default_whitelist_path()
    if target.is_symlink() or not target.is_file():
        raise ChartWhitelistError(f"Whitelist manifest must be a regular non-symlink file: {target}")
    data = parse_strict_json(target.read_bytes(), f"whitelist manifest {target}")
    if not isinstance(data, dict):
        raise ChartWhitelistError("Whitelist manifest must be a JSON object.")
    if data.get("format") != PACKAGING_MANIFEST_FORMAT:
        raise ChartWhitelistError(
            f"Whitelist manifest format must be {PACKAGING_MANIFEST_FORMAT!r}, got {data.get('format')!r}."
        )
    pinned = data.get("pinnedHelm")
    if not isinstance(pinned, dict) or pinned.get("version") != PINNED_HELM_VERSION:
        raise HelmToolLockError(f"Whitelist manifest must pin Helm version {PINNED_HELM_VERSION!r}.")
    if pinned.get("driver") != PINNED_HELM_DRIVER:
        raise HelmToolLockError(f"Whitelist manifest must pin HELM_DRIVER={PINNED_HELM_DRIVER!r}.")
    charts = data.get("charts")
    if not isinstance(charts, dict) or set(charts.keys()) != set(CHART_KEYS):
        raise ChartWhitelistError(f"Whitelist manifest charts keys must be exactly {list(CHART_KEYS)}.")
    return data


_ALLOWED_CHART_YAML_KEYS: frozenset[str] = frozenset(
    {
        "apiVersion",
        "name",
        "description",
        "type",
        "version",
        "appVersion",
        "home",
        "sources",
        "keywords",
        "annotations",
    }
)
_YAML_SIMPLE_ESCAPES: dict[str, str] = {
    "0": "\x00",
    "a": "\a",
    "b": "\b",
    "t": "\t",
    "\t": "\t",
    "n": "\n",
    "v": "\v",
    "f": "\f",
    "r": "\r",
    "e": "\x1b",
    " ": " ",
    '"': '"',
    "/": "/",
    "\\": "\\",
    "N": "\x85",
    "_": "\xa0",
    "L": "\u2028",
    "P": "\u2029",
}
_YAML_BLOCK_HEADER_RE = re.compile(r"^([|>])([1-9])?([+-])?(?:([1-9]))?$")


def _strip_yaml_inline_comment(value: str) -> str:
    in_single = False
    in_double = False
    escaped = False
    for idx, ch in enumerate(value):
        if in_double:
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == '"':
                in_double = False
            continue
        if in_single:
            if ch == "'":
                if idx + 1 < len(value) and value[idx + 1] == "'":
                    continue
                in_single = False
            continue
        if ch == '"':
            in_double = True
        elif ch == "'":
            in_single = True
        elif ch == "#" and (idx == 0 or value[idx - 1] in (" ", "\t")):
            return value[:idx].rstrip()
    return value.rstrip()


def _decode_yaml_double_quoted(raw: str, label: str) -> str:
    if len(raw) < 2 or not (raw.startswith('"') and raw.endswith('"')):
        raise ChartWhitelistError(f"Unterminated double-quoted YAML scalar in {label}.")
    body = raw[1:-1]
    out: list[str] = []
    i = 0
    n = len(body)
    while i < n:
        ch = body[i]
        if ch == "\\":
            i += 1
            if i >= n:
                raise ChartWhitelistError(f"Trailing backslash in double-quoted YAML scalar in {label}.")
            esc = body[i]
            if esc in (" ", "\t"):
                # Check for escaped line break (`\<spaces>\n`) vs escaped space (`\ `).
                j = i
                while j < n and body[j] in (" ", "\t"):
                    j += 1
                if j < n and body[j] == "\n":
                    i = j + 1
                    while i < n and body[i] in (" ", "\t"):
                        i += 1
                    continue
                out.append(esc)
                i += 1
            elif esc == "\n":
                i += 1
                while i < n and body[i] in (" ", "\t"):
                    i += 1
            elif esc in _YAML_SIMPLE_ESCAPES:
                decoded = _YAML_SIMPLE_ESCAPES[esc]
                if decoded == "\x00":
                    raise ChartWhitelistError(f"NUL escape is forbidden in {label}.")
                out.append(decoded)
                i += 1
            elif esc in ("x", "u", "U"):
                width = {"x": 2, "u": 4, "U": 8}[esc]
                hex_part = body[i + 1 : i + 1 + width]
                if len(hex_part) != width or not re.fullmatch(r"[0-9A-Fa-f]+", hex_part):
                    raise ChartWhitelistError(f"Invalid \\{esc} escape in {label}.")
                cp = int(hex_part, 16)
                if cp == 0 or (0xD800 <= cp <= 0xDFFF) or cp > 0x10FFFF:
                    raise ChartWhitelistError(f"Invalid Unicode code point U+{cp:04X} in {label}.")
                out.append(chr(cp))
                i += 1 + width
            else:
                raise ChartWhitelistError(f"Unknown YAML escape \\{esc} in {label}.")
        elif ch == "\n":
            # YAML 1.2 line folding inside double-quoted scalar: trim trailing spaces before newline
            # and leading spaces after newline; 1 break -> single space, k+1 breaks -> k newlines.
            while out and out[-1] in (" ", "\t"):
                out.pop()
            breaks = 0
            while i < n:
                if body[i] == "\n":
                    breaks += 1
                    i += 1
                    while i < n and body[i] in (" ", "\t"):
                        i += 1
                else:
                    break
            if breaks == 1:
                out.append(" ")
            else:
                out.append("\n" * (breaks - 1))
        else:
            out.append(ch)
            i += 1
    return "".join(out)


def _decode_yaml_single_quoted(raw: str, label: str) -> str:
    if len(raw) < 2 or not (raw.startswith("'") and raw.endswith("'")):
        raise ChartWhitelistError(f"Unterminated single-quoted YAML scalar in {label}.")
    body = raw[1:-1]
    out: list[str] = []
    i = 0
    n = len(body)
    while i < n:
        ch = body[i]
        if ch == "'":
            if i + 1 < n and body[i + 1] == "'":
                out.append("'")
                i += 2
            else:
                raise ChartWhitelistError(f"Unescaped single quote in {label}.")
        elif ch == "\n":
            while out and out[-1] in (" ", "\t"):
                out.pop()
            breaks = 0
            while i < n:
                if body[i] == "\n":
                    breaks += 1
                    i += 1
                    while i < n and body[i] in (" ", "\t"):
                        i += 1
                else:
                    break
            if breaks == 1:
                out.append(" ")
            else:
                out.append("\n" * (breaks - 1))
        else:
            out.append(ch)
            i += 1
    return "".join(out)


def _reject_unsafe_yaml_prefix(token: str, label: str) -> None:
    if token.startswith(("&", "*", "!")):
        raise ChartWhitelistError(f"Unsupported YAML anchor/alias/tag construct in {label}: {token!r}.")


def _split_yaml_mapping_line(text: str, label: str) -> tuple[str, str] | None:
    """Splits `<key>: <value>` outside quotes, returning `(raw_key, raw_rest)` or None."""
    in_single = False
    in_double = False
    escaped = False
    i = 0
    n = len(text)
    while i < n:
        ch = text[i]
        if in_double:
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == '"':
                in_double = False
            i += 1
            continue
        if in_single:
            if ch == "'":
                if i + 1 < n and text[i + 1] == "'":
                    i += 2
                    continue
                in_single = False
            i += 1
            continue
        if ch == '"':
            in_double = True
        elif ch == "'":
            in_single = True
        elif ch == "#" and (i == 0 or text[i - 1] in (" ", "\t")):
            return None
        elif ch == ":" and (i + 1 == n or text[i + 1] in (" ", "\t")):
            return text[:i].strip(), text[i + 1 :]
        i += 1
    return None


def _parse_yaml_scalar_token(raw: str, label: str) -> Any:
    cleaned = _strip_yaml_inline_comment(raw.strip())
    if not cleaned:
        return None
    _reject_unsafe_yaml_prefix(cleaned, label)
    if cleaned.startswith('"'):
        return _decode_yaml_double_quoted(cleaned, label)
    if cleaned.startswith("'"):
        return _decode_yaml_single_quoted(cleaned, label)
    if cleaned in ("null", "Null", "NULL", "~"):
        return None
    if cleaned in ("true", "True", "TRUE"):
        return True
    if cleaned in ("false", "False", "FALSE"):
        return False
    return cleaned


class _StrictChartYamlParser:
    """Complete stdlib-only YAML 1.2 parser for Helm v2 `Chart.yaml` metadata.

    Handles all legal constructs emitted by Go `sigs.k8s.io/yaml` / `gopkg.in/yaml.v2|v3`
    (key reordering, plain multi-line folded scalars, single/double-quoted multi-line scalars,
    literal `|` and folded `>` block scalars with chomping/indent indicators, same-indent or
    indented block sequences, nested block mappings, and flow lists/maps), while strictly
    rejecting anchors, aliases, custom tags, merge keys, duplicate keys, tabs in indentation,
    and multi-document streams.
    """

    def __init__(self, text: str) -> None:
        self.lines: list[str] = text.replace("\r\n", "\n").replace("\r", "\n").split("\n")
        self.pos: int = 0
        self.total: int = len(self.lines)

    def _indent_of(self, lineno_0: int) -> int:
        raw = self.lines[lineno_0]
        idx = 0
        while idx < len(raw) and raw[idx] == " ":
            idx += 1
        if idx < len(raw) and raw[idx] == "\t":
            raise ChartWhitelistError(f"Chart.yaml line {lineno_0 + 1}: tab indentation is forbidden.")
        return idx

    def _skip_blank_and_comments(self) -> None:
        while self.pos < self.total:
            raw = self.lines[self.pos]
            stripped = raw.strip()
            if not stripped or stripped.startswith("#"):
                self.pos += 1
                continue
            break

    def parse_document(self) -> dict[str, Any]:
        saw_doc_start = False
        while self.pos < self.total:
            self._skip_blank_and_comments()
            if self.pos >= self.total:
                raise ChartWhitelistError("Chart.yaml is empty.")
            stripped = self.lines[self.pos].strip()
            if stripped == "---":
                if saw_doc_start:
                    raise ChartWhitelistError(f"Chart.yaml line {self.pos + 1}: multi-document YAML is forbidden.")
                saw_doc_start = True
                self.pos += 1
                continue
            break
        self._skip_blank_and_comments()
        if self.pos >= self.total:
            raise ChartWhitelistError("Chart.yaml has no document content.")
        root_indent = self._indent_of(self.pos)
        first = self.lines[self.pos][root_indent:]
        if first.startswith("{"):
            root = self._parse_flow_value(self._collect_flow_text(root_indent), f"line {self.pos + 1}")
        else:
            root = self._parse_block_mapping(root_indent)

        while self.pos < self.total:
            self._skip_blank_and_comments()
            if self.pos >= self.total:
                break
            stripped = self.lines[self.pos].strip()
            if stripped == "...":
                self.pos += 1
                self._skip_blank_and_comments()
                if self.pos < self.total:
                    raise ChartWhitelistError(
                        f"Chart.yaml line {self.pos + 1}: trailing content or second document is forbidden."
                    )
                break
            raise ChartWhitelistError(
                f"Chart.yaml line {self.pos + 1}: unexpected trailing content {stripped!r}."
            )
        if not isinstance(root, dict):
            raise ChartWhitelistError("Chart.yaml root document must be a YAML mapping.")
        return root

    def _collect_quoted_multiline(self, start_text: str, quote_ch: str, label: str) -> str:
        """Collects a single- or double-quoted scalar that may span multiple lines."""
        buf_lines = [start_text]

        def is_closed(joined: str) -> tuple[bool, int]:
            # Returns (closed, index_after_closing_quote)
            i = 1
            n = len(joined)
            escaped = False
            while i < n:
                c = joined[i]
                if quote_ch == '"':
                    if escaped:
                        escaped = False
                    elif c == "\\":
                        escaped = True
                    elif c == '"':
                        return True, i + 1
                else:
                    if c == "'":
                        if i + 1 < n and joined[i + 1] == "'":
                            i += 2
                            continue
                        return True, i + 1
                i += 1
            return False, -1

        while True:
            joined = "\n".join(buf_lines)
            closed, end_idx = is_closed(joined)
            if closed:
                trailing = _strip_yaml_inline_comment(joined[end_idx:].strip())
                if trailing:
                    raise ChartWhitelistError(f"Unexpected trailing text after quoted scalar in {label}: {trailing!r}.")
                return joined[:end_idx]
            if self.pos >= self.total:
                raise ChartWhitelistError(f"Unterminated quoted YAML scalar in {label}.")
            buf_lines.append(self.lines[self.pos])
            self.pos += 1

    def _collect_flow_text(self, min_indent: int) -> str:
        start_line = self.pos + 1
        first_raw = self.lines[self.pos].strip()
        self.pos += 1
        buf = [first_raw]
        while True:
            joined = "\n".join(buf)
            depth = 0
            in_single = False
            in_double = False
            escaped = False
            done_idx = -1
            i = 0
            n = len(joined)
            while i < n:
                ch = joined[i]
                if in_double:
                    if escaped:
                        escaped = False
                    elif ch == "\\":
                        escaped = True
                    elif ch == '"':
                        in_double = False
                elif in_single:
                    if ch == "'":
                        if i + 1 < n and joined[i + 1] == "'":
                            i += 2
                            continue
                        in_single = False
                else:
                    if ch == '"':
                        in_double = True
                    elif ch == "'":
                        in_single = True
                    elif ch == "#" and (i == 0 or joined[i - 1] in (" ", "\t", "\n")):
                        nl = joined.find("\n", i)
                        if nl < 0:
                            break
                        i = nl + 1
                        continue
                    elif ch in ("[", "{"):
                        depth += 1
                    elif ch in ("]", "}"):
                        depth -= 1
                        if depth == 0:
                            done_idx = i + 1
                            break
                        if depth < 0:
                            raise ChartWhitelistError(f"Unbalanced flow collection delimiter at line {start_line}.")
                i += 1
            if done_idx >= 0:
                trailing = _strip_yaml_inline_comment(joined[done_idx:].strip())
                if trailing:
                    raise ChartWhitelistError(
                        f"Unexpected trailing text after flow collection at line {start_line}: {trailing!r}."
                    )
                return joined[:done_idx]
            if self.pos >= self.total:
                raise ChartWhitelistError(f"Unterminated flow collection starting at line {start_line}.")
            raw_next = self.lines[self.pos]
            if raw_next.strip():
                ind = self._indent_of(self.pos)
                if ind < min_indent:
                    raise ChartWhitelistError(f"Invalid indentation in flow collection at line {self.pos + 1}.")
            buf.append(raw_next)
            self.pos += 1

    def _parse_flow_value(self, text: str, label: str) -> Any:
        s = text.strip()
        n = len(s)
        idx = 0

        def skip_ws_and_comments() -> None:
            nonlocal idx
            while idx < n:
                ch = s[idx]
                if ch in (" ", "\t", "\n"):
                    idx += 1
                elif ch == "#" and (idx == 0 or s[idx - 1] in (" ", "\t", "\n")):
                    nl = s.find("\n", idx)
                    idx = n if nl < 0 else nl + 1
                else:
                    break

        def parse_node() -> Any:
            nonlocal idx
            skip_ws_and_comments()
            if idx >= n:
                raise ChartWhitelistError(f"Unexpected end of flow YAML in {label}.")
            ch = s[idx]
            _reject_unsafe_yaml_prefix(s[idx:], label)
            if ch == "[":
                idx += 1
                items: list[Any] = []
                skip_ws_and_comments()
                if idx < n and s[idx] == "]":
                    idx += 1
                    return items
                while True:
                    items.append(parse_node())
                    skip_ws_and_comments()
                    if idx < n and s[idx] == ",":
                        idx += 1
                        skip_ws_and_comments()
                        if idx < n and s[idx] == "]":
                            idx += 1
                            return items
                        continue
                    if idx < n and s[idx] == "]":
                        idx += 1
                        return items
                    raise ChartWhitelistError(f"Expected ',' or ']' in flow sequence in {label}.")
            if ch == "{":
                idx += 1
                mapping: dict[str, Any] = {}
                skip_ws_and_comments()
                if idx < n and s[idx] == "}":
                    idx += 1
                    return mapping
                while True:
                    k_val = parse_node()
                    if not isinstance(k_val, str) or not k_val:
                        raise ChartWhitelistError(f"Flow mapping key must be a non-empty string in {label}.")
                    if k_val == "<<":
                        raise ChartWhitelistError(f"YAML merge key '<<' is forbidden in {label}.")
                    if k_val in mapping:
                        raise ChartWhitelistError(f"Duplicate key {k_val!r} in flow mapping in {label}.")
                    skip_ws_and_comments()
                    if idx >= n or s[idx] != ":":
                        raise ChartWhitelistError(f"Expected ':' after flow mapping key {k_val!r} in {label}.")
                    idx += 1
                    mapping[k_val] = parse_node()
                    skip_ws_and_comments()
                    if idx < n and s[idx] == ",":
                        idx += 1
                        skip_ws_and_comments()
                        if idx < n and s[idx] == "}":
                            idx += 1
                            return mapping
                        continue
                    if idx < n and s[idx] == "}":
                        idx += 1
                        return mapping
                    raise ChartWhitelistError(f"Expected ',' or '}}' in flow mapping in {label}.")
            if ch == '"':
                start = idx
                idx += 1
                escaped = False
                while idx < n:
                    c = s[idx]
                    if escaped:
                        escaped = False
                    elif c == "\\":
                        escaped = True
                    elif c == '"':
                        idx += 1
                        return _decode_yaml_double_quoted(s[start:idx], label)
                    idx += 1
                raise ChartWhitelistError(f"Unterminated double-quoted string in flow YAML in {label}.")
            if ch == "'":
                start = idx
                idx += 1
                while idx < n:
                    if s[idx] == "'":
                        if idx + 1 < n and s[idx + 1] == "'":
                            idx += 2
                            continue
                        idx += 1
                        return _decode_yaml_single_quoted(s[start:idx], label)
                    idx += 1
                raise ChartWhitelistError(f"Unterminated single-quoted string in flow YAML in {label}.")
            start = idx
            while idx < n:
                c = s[idx]
                if c in (",", "]", "}", "\n"):
                    break
                if c == ":" and (idx + 1 == n or s[idx + 1] in (" ", "\t", "\n", ",", "]", "}")):
                    break
                if c == "#" and idx > start and s[idx - 1] in (" ", "\t"):
                    break
                idx += 1
            raw_tok = s[start:idx].strip()
            return _parse_yaml_scalar_token(raw_tok, label)

        result = parse_node()
        skip_ws_and_comments()
        if idx < n:
            raise ChartWhitelistError(f"Trailing tokens in flow YAML in {label}: {s[idx:]!r}.")
        return result

    def _parse_block_scalar(self, header: str, parent_indent: int, label: str) -> str:
        m = _YAML_BLOCK_HEADER_RE.match(header)
        if not m:
            raise ChartWhitelistError(f"Invalid YAML block scalar header {header!r} in {label}.")
        style = m.group(1)  # '|' or '>'
        explicit_ind_s = m.group(2) or m.group(4)
        chomp = m.group(3) or ""  # '', '-', '+'
        if m.group(2) and m.group(4):
            raise ChartWhitelistError(f"Duplicate indentation indicator in block scalar header {header!r} in {label}.")
        block_indent: int | None = (parent_indent + int(explicit_ind_s)) if explicit_ind_s else None

        raw_block_lines: list[tuple[int, str]] = []
        while self.pos < self.total:
            line = self.lines[self.pos]
            if not line.strip():
                raw_block_lines.append((len(line), ""))
                self.pos += 1
                continue
            ind = self._indent_of(self.pos)
            if block_indent is None:
                if ind <= parent_indent:
                    break
                block_indent = ind
            elif ind < block_indent:
                break
            raw_block_lines.append((ind, line[block_indent:]))
            self.pos += 1

        # Separate trailing empty lines for chomping.
        trailing_empty = 0
        while raw_block_lines and raw_block_lines[-1][1] == "":
            # An all-space line longer than block_indent in literal/folded content is still empty if stripped.
            raw_block_lines.pop()
            trailing_empty += 1

        if not raw_block_lines:
            if chomp == "+":
                return "\n" * trailing_empty
            return ""

        assert block_indent is not None
        content_lines = [content for _, content in raw_block_lines]
        if style == "|":
            body = "\n".join(content_lines)
        else:
            # YAML 1.2 folded scalar rules: normal lines fold with single space; empty lines and
            # more-indented lines (starting with space/tab) keep line breaks.
            parts: list[str] = []
            prev_more_indented = False
            empty_run = 0
            for idx_line, cl in enumerate(content_lines):
                if cl == "":
                    empty_run += 1
                    continue
                is_more_indented = cl.startswith((" ", "\t"))
                if not parts:
                    if empty_run > 0:
                        parts.append("\n" * empty_run)
                    parts.append(cl)
                else:
                    if empty_run > 0:
                        if prev_more_indented or is_more_indented:
                            parts.append("\n" * (empty_run + 1))
                        else:
                            parts.append("\n" * empty_run)
                    elif prev_more_indented or is_more_indented:
                        parts.append("\n")
                    else:
                        parts.append(" ")
                    parts.append(cl)
                empty_run = 0
                prev_more_indented = is_more_indented
            body = "".join(parts)

        if chomp == "-":
            return body
        if chomp == "+":
            return body + "\n" + ("\n" * trailing_empty)
        return body + "\n"

    def _collect_plain_multiline(self, first_part: str, parent_indent: int, label: str) -> Any:
        lines_buf: list[str] = [first_part]
        empty_run = 0
        while self.pos < self.total:
            raw = self.lines[self.pos]
            stripped = raw.strip()
            if not stripped:
                empty_run += 1
                self.pos += 1
                continue
            if stripped.startswith("#") or stripped in ("---", "..."):
                break
            ind = self._indent_of(self.pos)
            if ind <= parent_indent:
                break
            cont = _strip_yaml_inline_comment(raw[ind:]).strip()
            if not cont:
                break
            if empty_run > 0:
                lines_buf.append("\n" * empty_run + cont)
                empty_run = 0
            else:
                lines_buf.append(" " + cont)
            self.pos += 1
        combined = "".join(lines_buf).strip()
        if len(lines_buf) == 1:
            return _parse_yaml_scalar_token(combined, label)
        _reject_unsafe_yaml_prefix(combined, label)
        return combined

    def _parse_inline_or_multiline_value(self, raw_rest: str, parent_indent: int, label: str) -> Any:
        trimmed = raw_rest.strip()
        no_comment = _strip_yaml_inline_comment(trimmed)
        if not no_comment:
            # Nested block value on subsequent lines (or null).
            self._skip_blank_and_comments()
            if self.pos >= self.total:
                return None
            next_stripped = self.lines[self.pos].strip()
            if next_stripped in ("---", "..."):
                return None
            next_indent = self._indent_of(self.pos)
            next_content = self.lines[self.pos][next_indent:]
            # YAML permits block sequences at the SAME indent as their parent mapping key!
            if next_indent == parent_indent and (next_content == "-" or next_content.startswith("- ")):
                return self._parse_block_sequence(next_indent)
            if next_indent <= parent_indent:
                return None
            if next_content == "-" or next_content.startswith("- "):
                return self._parse_block_sequence(next_indent)
            if next_content.startswith(("[", "{")):
                return self._parse_flow_value(self._collect_flow_text(next_indent), f"line {self.pos + 1}")
            if _split_yaml_mapping_line(next_content, f"line {self.pos + 1}") is not None:
                return self._parse_block_mapping(next_indent)
            raise ChartWhitelistError(
                f"Chart.yaml line {self.pos + 1}: unexpected nested block syntax {next_content!r}."
            )

        if no_comment[0] in ("|", ">"):
            return self._parse_block_scalar(no_comment, parent_indent, label)
        if no_comment[0] in ("[", "{"):
            # Rewind so _collect_flow_text can parse from inline remainder if multi-line.
            saved_line = self.lines[self.pos - 1]
            self.lines[self.pos - 1] = (" " * parent_indent) + trimmed
            self.pos -= 1
            try:
                flow_txt = self._collect_flow_text(parent_indent)
            finally:
                self.lines[self.pos - 1 if self.pos > 0 and self.lines[self.pos - 1].endswith(trimmed) else self.pos] = (
                    saved_line if self.pos > 0 and self.lines[self.pos - 1].endswith(trimmed) else self.lines[self.pos - 1 if self.pos > 0 else 0]
                )
            return self._parse_flow_value(flow_txt, label)
        if no_comment[0] in ('"', "'"):
            collected = self._collect_quoted_multiline(trimmed, no_comment[0], label)
            if no_comment[0] == '"':
                return _decode_yaml_double_quoted(collected, label)
            return _decode_yaml_single_quoted(collected, label)
        _reject_unsafe_yaml_prefix(no_comment, label)
        return self._collect_plain_multiline(no_comment, parent_indent, label)

    def _parse_block_sequence(self, seq_indent: int) -> list[Any]:
        items: list[Any] = []
        while self.pos < self.total:
            self._skip_blank_and_comments()
            if self.pos >= self.total:
                break
            stripped = self.lines[self.pos].strip()
            if stripped in ("---", "..."):
                break
            ind = self._indent_of(self.pos)
            if ind < seq_indent:
                break
            if ind > seq_indent:
                raise ChartWhitelistError(
                    f"Chart.yaml line {self.pos + 1}: unexpected indentation inside sequence."
                )
            content = self.lines[self.pos][ind:]
            if not (content == "-" or content.startswith("- ")):
                break
            lineno = self.pos + 1
            rest = content[2:] if content.startswith("- ") else ""
            self.pos += 1
            items.append(self._parse_inline_or_multiline_value(rest, seq_indent, f"line {lineno} sequence item"))
        return items

    def _parse_block_mapping(self, map_indent: int) -> dict[str, Any]:
        result: dict[str, Any] = {}
        while self.pos < self.total:
            self._skip_blank_and_comments()
            if self.pos >= self.total:
                break
            stripped = self.lines[self.pos].strip()
            if stripped in ("---", "..."):
                break
            ind = self._indent_of(self.pos)
            if ind < map_indent:
                break
            if ind > map_indent:
                raise ChartWhitelistError(
                    f"Chart.yaml line {self.pos + 1}: unexpected indentation ({ind} > {map_indent})."
                )
            lineno = self.pos + 1
            content = self.lines[self.pos][ind:]
            split = _split_yaml_mapping_line(content, f"line {lineno}")
            if split is None:
                raise ChartWhitelistError(f"Chart.yaml line {lineno}: invalid mapping syntax {content!r}.")
            raw_key, raw_rest = split
            key_val = _parse_yaml_scalar_token(raw_key, f"line {lineno} key")
            if not isinstance(key_val, str) or not key_val:
                raise ChartWhitelistError(f"Chart.yaml line {lineno}: mapping key must be a non-empty string.")
            if key_val == "<<":
                raise ChartWhitelistError(f"Chart.yaml line {lineno}: YAML merge key '<<' is forbidden.")
            if key_val in result:
                raise ChartWhitelistError(f"Chart.yaml line {lineno}: duplicate key {key_val!r}.")
            self.pos += 1
            result[key_val] = self._parse_inline_or_multiline_value(raw_rest, map_indent, f"line {lineno} ({key_val})")
        return result


def parse_chart_yaml_canonical(raw: bytes, expected_name: str) -> tuple[ChartMetadata, dict[str, Any]]:
    """Strictly parses Helm v2 `Chart.yaml` into `(ChartMetadata, canonical_semantic_dict)`."""
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError as exc:
        raise ChartWhitelistError(f"Chart.yaml must be valid UTF-8: {exc}") from exc
    if "\x00" in text:
        raise ChartWhitelistError("Chart.yaml must not contain NUL bytes.")

    doc = _StrictChartYamlParser(text).parse_document()

    if "dependencies" in doc:
        raise ChartWhitelistError(
            "Chart.yaml must not declare `dependencies` (H2.1 forbids external/library subcharts)."
        )
    unknown_keys = sorted(set(doc.keys()) - _ALLOWED_CHART_YAML_KEYS)
    if unknown_keys:
        raise ChartWhitelistError(
            f"Chart.yaml contains unexpected/unapproved field(s): {unknown_keys}."
        )

    api_version = doc.get("apiVersion")
    name = doc.get("name")
    chart_type = doc.get("type")
    version = doc.get("version")
    app_version = doc.get("appVersion")

    if api_version != "v2":
        raise ChartWhitelistError(f"Chart.yaml apiVersion must be 'v2', got {api_version!r}.")
    if name != expected_name:
        raise ChartWhitelistError(f"Chart.yaml name must be {expected_name!r}, got {name!r}.")
    if chart_type != "application":
        raise ChartWhitelistError(f"Chart.yaml type must be 'application', got {chart_type!r}.")
    if not isinstance(version, str):
        raise ChartWhitelistError(f"Chart.yaml version must be a SemVer string, got {version!r}.")
    validate_semver(version, f"{expected_name}/Chart.yaml version")
    if app_version is not None and not isinstance(app_version, str):
        raise ChartWhitelistError(f"Chart.yaml appVersion must be a string if set, got {app_version!r}.")

    raw_annotations = doc.get("annotations")
    if not isinstance(raw_annotations, dict):
        raise ChartWhitelistError("Chart.yaml annotations must be a string-to-string mapping.")
    annotations: dict[str, str] = {}
    for k, v in sorted(raw_annotations.items()):
        if not isinstance(k, str) or not isinstance(v, str):
            raise ChartWhitelistError(f"Chart.yaml annotation {k!r} must map string to string, got {v!r}.")
        annotations[k] = v

    source_ann = annotations.get(EXPECTED_SOURCE_ANNOTATION_KEY)
    if source_ann != EXPECTED_SOURCE_ANNOTATION_VALUE:
        raise ChartWhitelistError(
            f"Chart.yaml annotations[{EXPECTED_SOURCE_ANNOTATION_KEY!r}] must be "
            f"{EXPECTED_SOURCE_ANNOTATION_VALUE!r}, got {source_ann!r}."
        )

    canonical: dict[str, Any] = {
        "annotations": annotations,
        "apiVersion": api_version,
        "name": name,
        "type": chart_type,
        "version": version,
    }
    for str_field in ("description", "appVersion", "home"):
        if str_field in doc and doc[str_field] is not None:
            val = doc[str_field]
            if not isinstance(val, str):
                raise ChartWhitelistError(f"Chart.yaml {str_field} must be a string, got {val!r}.")
            canonical[str_field] = val
    for list_field in ("sources", "keywords"):
        if list_field in doc and doc[list_field] is not None:
            val = doc[list_field]
            if not isinstance(val, list) or not all(isinstance(item, str) for item in val):
                raise ChartWhitelistError(f"Chart.yaml {list_field} must be a list of strings, got {val!r}.")
            canonical[list_field] = list(val)

    metadata = ChartMetadata(
        api_version=api_version,
        name=name,
        chart_type=chart_type,
        version=version,
        app_version=app_version,
        annotations=annotations,
    )
    return metadata, canonical


def parse_chart_yaml(raw: bytes, expected_name: str) -> ChartMetadata:
    """Strictly parses Helm v2 `Chart.yaml` without external YAML libraries."""
    metadata, _ = parse_chart_yaml_canonical(raw, expected_name=expected_name)
    return metadata


def _strip_comments_for_template_scan(text: str) -> str:
    no_go_comments = _GO_TEMPLATE_COMMENT_RE.sub("", text)
    lines: list[str] = []
    for line in no_go_comments.splitlines():
        if line.lstrip().startswith("#"):
            continue
        lines.append(line)
    return "\n".join(lines)


def _check_path_rejection_rules(rel_path: str, rejection_rules: dict[str, Any], label: str) -> None:
    clean = normalize_rel_posix_path(rel_path, label=label)
    parts = clean.split("/")
    lower_parts = [p.lower() for p in parts]
    forbidden_subtrees = {s.lower() for s in rejection_rules.get("forbiddenSubtrees", [])}
    for segment in lower_parts[:-1]:
        if segment in forbidden_subtrees:
            raise ChartWhitelistError(
                f"{label} {clean!r} is inside forbidden directory {segment!r}."
            )
    if lower_parts[0] in forbidden_subtrees:
        raise ChartWhitelistError(
            f"{label} {clean!r} targets forbidden subtree {parts[0]!r}."
        )

    basename = parts[-1]
    lower_base = basename.lower()
    forbidden_names = {n.lower() for n in rejection_rules.get("forbiddenFileNames", [])}
    if lower_base in forbidden_names:
        raise ChartWhitelistError(f"{label} {clean!r} uses forbidden filename {basename!r}.")
    for ext in rejection_rules.get("forbiddenExtensions", []):
        if lower_base.endswith(ext.lower()):
            raise ChartWhitelistError(f"{label} {clean!r} uses forbidden extension {ext!r}.")


def _scan_member_content(
    chart_key: str,
    rel_path: str,
    raw: bytes,
    *,
    is_template: bool,
) -> None:
    if len(raw) > _MAX_CHART_MEMBER_BYTES:
        raise ChartWhitelistError(
            f"{chart_key}/{rel_path} exceeds maximum chart member size ({len(raw)} > {_MAX_CHART_MEMBER_BYTES})."
        )
    if b"\x00" in raw:
        raise ChartWhitelistError(f"{chart_key}/{rel_path} contains binary NUL bytes (non-text artifact forbidden).")
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError as exc:
        raise ChartWhitelistError(f"{chart_key}/{rel_path} is not valid UTF-8: {exc}") from exc

    for pat_name, pattern in _SECRET_CONTENT_PATTERNS:
        if pattern.search(text):
            raise ChartWhitelistError(
                f"{chart_key}/{rel_path} matched forbidden secret pattern {pat_name!r}."
            )

    if is_template:
        effective = _strip_comments_for_template_scan(text)
        for pat_name, pattern in _FORBIDDEN_TEMPLATE_PATTERNS:
            if pattern.search(effective):
                raise ChartWhitelistError(
                    f"{chart_key}/{rel_path} matched forbidden template construct {pat_name!r}."
                )
        if chart_key == "migrate":
            for pat_name, pattern in _FORBIDDEN_MIGRATE_TEMPLATE_PATTERNS:
                if pattern.search(effective):
                    raise ChartWhitelistError(
                        f"{chart_key}/{rel_path} matched forbidden migration template construct {pat_name!r}."
                    )


def load_source_digest_overrides(path: Path | None) -> dict[str, str]:
    if path is None:
        return {}
    if path.is_symlink() or not path.is_file():
        raise ChartWhitelistError(f"Source digest override file must be a regular non-symlink file: {path}")
    data = parse_strict_json(path.read_bytes(), f"source digest file {path}")
    if not isinstance(data, dict):
        raise ChartWhitelistError("Source digest override file must be a JSON object mapping source path -> sha256.")
    overrides: dict[str, str] = {}
    for key, val in data.items():
        clean_key = normalize_rel_posix_path(key, label="source digest key")
        overrides[clean_key] = validate_sha256_hex(val, label=f"source digest[{clean_key}]")
    return overrides


def load_h4_migrate_manifest(path: Path) -> tuple[list[str], dict[str, str]]:
    """Loads H4's finalized closed file manifest for `kodex-migrate`.

    Expected JSON object:
    {
      "format": "kodex-migrate-h4-manifest/v1",
      "chartName": "kodex-migrate",
      "files": [{"path": "Chart.yaml", "sha256": "<64-hex>"}, ...]
    }
    """
    if path.is_symlink() or not path.is_file():
        raise H4HandoffIncompleteError(f"H4 manifest must be a regular non-symlink file: {path}")
    data = parse_strict_json(path.read_bytes(), f"H4 manifest {path}")
    if not isinstance(data, dict):
        raise H4HandoffIncompleteError("H4 manifest must be a JSON object.")
    allowed_top_keys = {"format", "chartName", "files"}
    if set(data.keys()) != allowed_top_keys:
        raise H4HandoffIncompleteError(
            f"H4 manifest keys must be exactly {sorted(allowed_top_keys)}, got {sorted(data.keys())}."
        )
    if data["format"] != H4_MANIFEST_FORMAT:
        raise H4HandoffIncompleteError(
            f"H4 manifest format must be {H4_MANIFEST_FORMAT!r}, got {data['format']!r}."
        )
    if data["chartName"] != "kodex-migrate":
        raise H4HandoffIncompleteError(
            f"H4 manifest chartName must be 'kodex-migrate', got {data['chartName']!r}."
        )
    raw_files = data["files"]
    if not isinstance(raw_files, list) or not raw_files:
        raise H4HandoffIncompleteError("H4 manifest files must be a non-empty list.")
    paths: list[str] = []
    digests: dict[str, str] = {}
    for idx, entry in enumerate(raw_files):
        if not isinstance(entry, dict) or set(entry.keys()) != {"path", "sha256"}:
            raise H4HandoffIncompleteError(
                f"H4 manifest files[{idx}] must have exact keys ['path', 'sha256']."
            )
        rel = normalize_rel_posix_path(entry["path"], label=f"H4 manifest files[{idx}].path")
        if rel in digests:
            raise H4HandoffIncompleteError(f"H4 manifest contains duplicate path {rel!r}.")
        digests[rel] = validate_sha256_hex(entry["sha256"], label=f"H4 manifest files[{idx}].sha256")
        paths.append(rel)
    return sorted(paths), digests


def _verify_h4_finalization_gate(
    chart_spec: dict[str, Any],
    metadata: ChartMetadata,
    validate_yaml_bytes: bytes,
    chart_files: list[str],
) -> None:
    gate = chart_spec.get("h4FinalizationGate")
    if not isinstance(gate, dict):
        raise H4HandoffIncompleteError("Missing h4FinalizationGate definition for kodex-migrate.")

    ann_key = gate["handoffAnnotationKey"]
    ann_val = metadata.annotations.get(ann_key)
    if ann_val is not None:
        lower_val = ann_val.lower()
        for token in gate["forbiddenHandoffTokens"]:
            if token.lower() in lower_val:
                raise H4HandoffIncompleteError(
                    f"kodex-migrate is still an H2 skeleton ({ann_key}={ann_val!r}); "
                    f"final packaging requires H4 to take exclusive ownership and replace the skeleton."
                )

    try:
        validate_text = validate_yaml_bytes.decode("utf-8")
    except UnicodeDecodeError as exc:
        raise H4HandoffIncompleteError(f"kodex-migrate/templates/validate.yaml is not valid UTF-8: {exc}") from exc
    for stub in gate["forbiddenValidateSubstrings"]:
        if stub in validate_text:
            raise H4HandoffIncompleteError(
                f"kodex-migrate/templates/validate.yaml still contains H2 skeleton refusal ({stub!r}); "
                f"cannot package or push before H4 handoff completes."
            )

    required_base = set(gate["requiredBaseFiles"])
    file_set = set(chart_files)
    missing_base = sorted(required_base - file_set)
    if missing_base:
        raise H4HandoffIncompleteError(
            f"kodex-migrate H4 finalized chart is missing required base files: {missing_base}."
        )

    extra_templates = [
        p
        for p in chart_files
        if p.startswith("templates/")
        and p not in ("templates/_helpers.tpl", "templates/validate.yaml")
        and p.endswith((".yaml", ".yml"))
    ]
    min_extra = int(gate.get("requiredAdditionalTemplateMinCount", 1))
    if len(extra_templates) < min_extra:
        raise H4HandoffIncompleteError(
            f"kodex-migrate requires at least {min_extra} H4 runtime Job/ConfigMap template(s) "
            f"beyond _helpers.tpl and validate.yaml; found {extra_templates}."
        )


def _verify_kodex_app_sparse_schema_contract(
    metadata: ChartMetadata,
    chart_bytes_map: Mapping[str, bytes],
) -> None:
    """Enforces HU39 R3 single-table phase, sole-V, and sparse-D contract on `kodex-app`."""
    if metadata.app_version is not None:
        raise ChartWhitelistError(
            f"kodex-app/Chart.yaml must not hardcode an appVersion anchor (got {metadata.app_version!r}); "
            f"bind releases.{{source,target}}.version exclusively in Layer 3 release-values.yaml."
        )

    schema_raw = chart_bytes_map.get("values.schema.json")
    if schema_raw is None:
        raise ChartWhitelistError("kodex-app is missing values.schema.json.")
    schema_text = schema_raw.decode("utf-8")
    for retired in ("legacy0231", "businessProtocol", '"compat"'):
        if retired in schema_text:
            raise ChartWhitelistError(
                f"kodex-app/values.schema.json still contains retired symbol {retired!r}."
            )
    schema_doc = parse_strict_json(schema_raw, "kodex-app/values.schema.json")
    if not isinstance(schema_doc, dict) or schema_doc.get("additionalProperties") is not False:
        raise ChartWhitelistError("kodex-app/values.schema.json must be a closed JSON object.")

    defs = schema_doc.get("definitions")
    if not isinstance(defs, dict):
        raise ChartWhitelistError("kodex-app/values.schema.json is missing definitions object.")
    expected_tpv_pattern = r"^(0|[1-9][0-9]{0,9})\.(0|[1-9][0-9]{0,9})\.(0|[1-9][0-9]{0,9})$"
    if defs.get("threePartVersion") != {"type": "string", "pattern": expected_tpv_pattern}:
        raise ChartWhitelistError(
            "kodex-app/values.schema.json definitions.threePartVersion does not match canonical X.Y.Z."
        )
    if defs.get("legacyPostgresSchema33") != {
        "type": "integer",
        "const": LEGACY_WHITELISTED_POSTGRES_SCHEMA_VERSION,
    }:
        raise ChartWhitelistError(
            "kodex-app/values.schema.json definitions.legacyPostgresSchema33 must restrict integer schema strictly to 33."
        )
    if defs.get("sparsePostgresSchema") != {
        "oneOf": [
            {"$ref": "#/definitions/threePartVersion"},
            {"$ref": "#/definitions/legacyPostgresSchema33"},
        ]
    }:
        raise ChartWhitelistError(
            "kodex-app/values.schema.json definitions.sparsePostgresSchema must allow only threePartVersion or legacyPostgresSchema33."
        )

    rel_spec = defs.get("releaseSpec")
    if not isinstance(rel_spec, dict) or rel_spec.get("additionalProperties") is not False:
        raise ChartWhitelistError("kodex-app/values.schema.json definitions.releaseSpec must close additionalProperties.")
    if set((rel_spec.get("properties") or {}).keys()) != _EXPECTED_APP_RELEASE_KEYS:
        raise ChartWhitelistError(
            f"kodex-app/values.schema.json definitions.releaseSpec.properties must be {sorted(_EXPECTED_APP_RELEASE_KEYS)}."
        )
    if not {"version", "postgresSchema", "runtime", "images"}.issubset(set(rel_spec.get("required") or [])):
        raise ChartWhitelistError(
            "kodex-app/values.schema.json definitions.releaseSpec.required must include version, postgresSchema, runtime, images."
        )

    props = schema_doc.get("properties")
    op_schema = props.get("operation") if isinstance(props, dict) else None
    phase_enum = (
        op_schema.get("properties", {}).get("phase", {}).get("enum")
        if isinstance(op_schema, dict)
        else None
    )
    if tuple(phase_enum or ()) != _EXPECTED_APP_PHASES:
        raise ChartWhitelistError(
            f"kodex-app/values.schema.json operation.phase enum mismatch: expected {list(_EXPECTED_APP_PHASES)}, got {phase_enum!r}."
        )

    values_raw = chart_bytes_map.get("values.yaml")
    if values_raw is None:
        raise ChartWhitelistError("kodex-app is missing values.yaml.")
    values_text = values_raw.decode("utf-8")
    in_releases = False
    release_defaults: dict[str, str] = {}
    for raw_line in values_text.splitlines():
        stripped = raw_line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        indent = len(raw_line) - len(raw_line.lstrip(" "))
        if indent == 0:
            top_k, top_sep, top_rest = stripped.partition(":")
            if top_sep and top_k.strip() == "releases":
                if _strip_yaml_inline_comment(top_rest.strip()):
                    raise ChartWhitelistError(
                        f"kodex-app/values.yaml releases section must use block mapping, got {stripped!r}."
                    )
                if release_defaults:
                    raise ChartWhitelistError("kodex-app/values.yaml has duplicate top-level releases section.")
                in_releases = True
            else:
                in_releases = False
            continue
        if in_releases:
            k, sep, rest = stripped.partition(":")
            if not sep:
                raise ChartWhitelistError(f"kodex-app/values.yaml invalid releases entry: {stripped!r}.")
            key_name = k.strip()
            if key_name in release_defaults:
                raise ChartWhitelistError(
                    f"kodex-app/values.yaml duplicate key under releases: {key_name!r}."
                )
            release_defaults[key_name] = _strip_yaml_inline_comment(rest.strip())
    if set(release_defaults.keys()) != {"source", "target"} or any(v != "null" for v in release_defaults.values()):
        raise ChartWhitelistError(
            f"kodex-app/values.yaml must keep Layer 1 releases.{{source,target}} defaults strictly null, got {release_defaults!r}."
        )

    helpers_raw = chart_bytes_map.get("templates/_helpers.tpl")
    if helpers_raw is None:
        raise ChartWhitelistError("kodex-app is missing templates/_helpers.tpl.")
    helpers_text = helpers_raw.decode("utf-8")
    for retired in ("legacy0231", "businessProtocol"):
        if retired in helpers_text:
            raise ChartWhitelistError(
                f"kodex-app/templates/_helpers.tpl still contains retired symbol {retired!r}."
            )
    if 'define "kodex-app.validateThreePartVersion"' not in helpers_text:
        raise ChartWhitelistError(
            "kodex-app/templates/_helpers.tpl is missing kodex-app.validateThreePartVersion validator."
        )


def _resolve_expected_chart_files(
    chart_key: str,
    chart_spec: dict[str, Any],
    h4_manifest_path: Path | None,
) -> tuple[list[str], dict[str, str]]:
    """Returns `(sorted_expected_chart_files, expected_per_file_sha256_map)`.

    P2-5: For `kodex-migrate`, `--h4-manifest` may ONLY supply/verify original file digests for
    the exact closed path set declared in `whitelist.json` `charts.migrate.h4FinalizedChartFiles`
    (strict set equality; never expands or substitutes the deliverable file set).
    """
    if chart_key != "migrate":
        raw_list = chart_spec.get("chartFiles")
        if not isinstance(raw_list, list) or not raw_list:
            raise ChartWhitelistError(f"Whitelist chartFiles for {chart_key!r} is missing or empty.")
        return sorted(normalize_rel_posix_path(p) for p in raw_list), {}

    finalized = chart_spec.get("h4FinalizedChartFiles")
    if finalized is None:
        raise H4HandoffIncompleteError(
            "kodex-migrate requires H4 handoff finalization: whitelist.json `charts.migrate.h4FinalizedChartFiles` "
            "is null. Final packaging consumes H4's closed deliverable set."
        )
    if not isinstance(finalized, list) or not finalized:
        raise H4HandoffIncompleteError("charts.migrate.h4FinalizedChartFiles must be a non-empty list.")
    finalized_paths = sorted(normalize_rel_posix_path(p) for p in finalized)

    if h4_manifest_path is not None:
        manifest_paths, manifest_digests = load_h4_migrate_manifest(h4_manifest_path)
        if set(manifest_paths) != set(finalized_paths):
            extra = sorted(set(manifest_paths) - set(finalized_paths))
            missing = sorted(set(finalized_paths) - set(manifest_paths))
            raise ChartWhitelistError(
                f"kodex-migrate --h4-manifest path set must strictly equal whitelist.json "
                f"h4FinalizedChartFiles (extra={extra}, missing={missing})."
            )
        return finalized_paths, manifest_digests

    return finalized_paths, {}


def _resolve_staged_source_entries(
    chart_key: str,
    chart_spec: dict[str, Any],
    source_digest_overrides: dict[str, str],
) -> tuple[StagedSourceEntry, ...]:
    raw_entries = chart_spec.get("stagedSourceFiles", [])
    if not isinstance(raw_entries, list):
        raise ChartWhitelistError(f"stagedSourceFiles for {chart_key!r} must be a list.")
    if chart_key != "infra" and raw_entries:
        raise ChartWhitelistError(f"Only kodex-infra may stage external source files, not {chart_key!r}.")

    seen_sources: set[str] = set()
    seen_targets: set[str] = set()
    entries: list[StagedSourceEntry] = []
    for idx, item in enumerate(raw_entries):
        if not isinstance(item, dict):
            raise ChartWhitelistError(f"stagedSourceFiles[{idx}] must be an object.")
        group = item.get("group")
        if group not in ("base", "optional_tls", "optional_capacity"):
            raise ChartWhitelistError(f"stagedSourceFiles[{idx}] has invalid group {group!r}.")
        source = normalize_rel_posix_path(item.get("source"), label=f"stagedSourceFiles[{idx}].source")
        target = normalize_rel_posix_path(item.get("target"), label=f"stagedSourceFiles[{idx}].target")
        if not target.startswith("files/"):
            raise ChartWhitelistError(
                f"stagedSourceFiles[{idx}].target must reside under 'files/', got {target!r}."
            )
        if source in seen_sources or target in seen_targets:
            raise ChartWhitelistError(f"Duplicate staged source/target entry: {source!r} -> {target!r}.")
        seen_sources.add(source)
        seen_targets.add(target)

        expected_sha = source_digest_overrides.get(source) or validate_sha256_hex(
            item.get("sha256"), label=f"stagedSourceFiles[{idx}].sha256"
        )
        size_val = item.get("size")
        if type(size_val) is not int or size_val < 1:
            raise ChartWhitelistError(f"stagedSourceFiles[{idx}].size must be a positive integer.")
        # When an explicit digest override is supplied for an authorized update, size is recomputed from verified bytes.
        expected_size = -1 if source in source_digest_overrides else size_val
        entries.append(
            StagedSourceEntry(
                group=group,
                source=source,
                target=target,
                size=expected_size,
                sha256=expected_sha,
            )
        )

    unknown_overrides = sorted(set(source_digest_overrides.keys()) - seen_sources)
    if unknown_overrides:
        raise ChartWhitelistError(
            f"--source-digests contains non-whitelisted source path(s): {unknown_overrides}."
        )
    return tuple(entries)


def verify_chart_sources(
    chart_key: str,
    *,
    helm_root: Path | None = None,
    repo_root: Path | None = None,
    whitelist_path: Path | None = None,
    source_digests_path: Path | None = None,
    h4_manifest_path: Path | None = None,
) -> tuple[ChartMetadata, dict[str, bytes], tuple[StagedSourceEntry, ...], dict[str, bytes]]:
    """Audits a chart's source tree and H2.3 whitelisted observation originals without mutating disk.

    Returns `(metadata, chart_file_bytes_by_relpath, verified_staged_entries, staged_bytes_by_target)`.
    """
    if chart_key not in CHART_NAME_BY_KEY:
        raise ChartWhitelistError(f"Unknown chart key {chart_key!r}; expected one of {CHART_KEYS}.")
    h_root = (helm_root or default_helm_root()).resolve()
    r_root = (repo_root or default_repo_root(h_root)).resolve()
    manifest = load_whitelist_manifest(whitelist_path or default_whitelist_path(h_root))
    rejection_rules = manifest["rejectionRules"]
    chart_spec = manifest["charts"][chart_key]
    chart_name = CHART_NAME_BY_KEY[chart_key]
    chart_dir = _assert_no_symlink_components(h_root, chart_spec["dir"])
    if not chart_dir.is_dir():
        raise ChartWhitelistError(f"Chart directory does not exist: {chart_dir}")

    # First check H2 skeleton markers on kodex-migrate even before checking H4 manifest so the error is exact.
    chart_yaml_path = _assert_no_symlink_components(chart_dir, "Chart.yaml")
    if not chart_yaml_path.is_file():
        raise ChartWhitelistError(f"Missing Chart.yaml in {chart_dir}")
    metadata = parse_chart_yaml(chart_yaml_path.read_bytes(), expected_name=chart_name)

    if chart_key == "migrate":
        validate_path = _assert_no_symlink_components(chart_dir, "templates/validate.yaml")
        if not validate_path.is_file():
            raise H4HandoffIncompleteError("kodex-migrate is missing templates/validate.yaml.")
        validate_bytes = validate_path.read_bytes()
        expected_chart_files, h4_digests = _resolve_expected_chart_files(
            chart_key, chart_spec, h4_manifest_path
        )
        _verify_h4_finalization_gate(chart_spec, metadata, validate_bytes, expected_chart_files)
    else:
        expected_chart_files, h4_digests = _resolve_expected_chart_files(
            chart_key, chart_spec, h4_manifest_path
        )

    allowed_repo_only = {
        normalize_rel_posix_path(p) for p in chart_spec.get("allowedNonPackagedRepoFiles", [])
    }
    expected_set = set(expected_chart_files)
    allowed_dirs: set[str] = set()
    for rel_file in expected_chart_files:
        parts = rel_file.split("/")[:-1]
        for depth in range(1, len(parts) + 1):
            allowed_dirs.add("/".join(parts[:depth]))

    # Walk chart directory strictly without following symlinks.
    actual_files: set[str] = set()
    for dirpath, dirnames, filenames in os.walk(chart_dir, followlinks=False):
        cur_dir = Path(dirpath)
        rel_dir = cur_dir.relative_to(chart_dir).as_posix()
        if rel_dir != ".":
            first_seg = rel_dir.split("/", 1)[0]
            if first_seg == "files":
                raise ChartWhitelistError(
                    f"Source tree {chart_dir / 'files'} must not contain pre-populated or committed files "
                    f"(H2.3: files/ is temporary packaging staging only)."
                )
            if first_seg.lower() in {s.lower() for s in rejection_rules.get("forbiddenSubtrees", [])}:
                raise ChartWhitelistError(
                    f"Forbidden directory {rel_dir!r} found inside chart source tree {chart_dir}."
                )
            if rel_dir not in allowed_dirs:
                raise ChartWhitelistError(
                    f"Unlisted directory {rel_dir!r} found inside {chart_name} source tree."
                )
        for dname in list(dirnames):
            dpath = cur_dir / dname
            if dpath.is_symlink():
                raise ChartWhitelistError(f"Symlink directory is forbidden inside chart tree: {dpath}")
        for fname in filenames:
            fpath = cur_dir / fname
            st = os.lstat(fpath)
            if stat.S_ISLNK(st.st_mode) or not stat.S_ISREG(st.st_mode):
                raise ChartWhitelistError(f"Non-regular or symlink file is forbidden in chart tree: {fpath}")
            rel = fpath.relative_to(chart_dir).as_posix()
            actual_files.add(rel)

    unlisted = sorted(actual_files - expected_set - allowed_repo_only)
    if unlisted:
        raise ChartWhitelistError(
            f"Unlisted or forbidden file(s) present in {chart_name} source tree: {unlisted}."
        )
    missing = sorted(expected_set - actual_files)
    if missing:
        raise ChartWhitelistError(f"Missing required chart file(s) in {chart_name}: {missing}.")

    chart_bytes_map: dict[str, bytes] = {}
    for rel in expected_chart_files:
        _check_path_rejection_rules(rel, rejection_rules, label=f"{chart_name} chart file")
        fpath = _assert_no_symlink_components(chart_dir, rel)
        raw = fpath.read_bytes()
        if rel in h4_digests:
            actual_sha = sha256_bytes(raw)
            if actual_sha != h4_digests[rel]:
                raise H4HandoffIncompleteError(
                    f"kodex-migrate/{rel} SHA-256 mismatch vs H4 manifest: "
                    f"expected {h4_digests[rel]}, got {actual_sha}."
                )
        _scan_member_content(
            chart_key,
            rel,
            raw,
            is_template=rel.startswith("templates/") and rel.endswith((".yaml", ".yml", ".tpl")),
        )
        chart_bytes_map[rel] = raw

    if chart_key == "app":
        _verify_kodex_app_sparse_schema_contract(metadata, chart_bytes_map)

    # Verify H2.3 observation originals for kodex-infra.
    overrides = load_source_digest_overrides(source_digests_path)
    staged_specs = _resolve_staged_source_entries(chart_key, chart_spec, overrides)
    verified_staged: list[StagedSourceEntry] = []
    staged_bytes_map: dict[str, bytes] = {}

    for entry in staged_specs:
        _check_path_rejection_rules(entry.target, rejection_rules, label=f"{chart_name} staged target")
        src_path = _assert_no_symlink_components(r_root, entry.source)
        if not src_path.is_file():
            raise ChartWhitelistError(f"Whitelisted observation source file is missing: {src_path}")
        st = os.lstat(src_path)
        if stat.S_ISLNK(st.st_mode) or not stat.S_ISREG(st.st_mode):
            raise ChartWhitelistError(f"Whitelisted observation source must be a regular file: {src_path}")
        raw = src_path.read_bytes()
        if not raw:
            raise ChartWhitelistError(f"Whitelisted observation source file is empty: {src_path}")
        actual_sha = sha256_bytes(raw)
        if actual_sha != entry.sha256:
            raise ChartWhitelistError(
                f"Observation source digest mismatch for {entry.source}: "
                f"expected {entry.sha256}, got {actual_sha}. "
                f"Update whitelist.json or pass an approved --source-digests lockfile."
            )
        if entry.size >= 0 and len(raw) != entry.size:
            raise ChartWhitelistError(
                f"Observation source byte size mismatch for {entry.source}: "
                f"expected {entry.size}, got {len(raw)}."
            )
        _scan_member_content(chart_key, entry.target, raw, is_template=False)
        verified_staged.append(
            StagedSourceEntry(
                group=entry.group,
                source=entry.source,
                target=entry.target,
                size=len(raw),
                sha256=actual_sha,
            )
        )
        staged_bytes_map[entry.target] = raw

    return metadata, chart_bytes_map, tuple(verified_staged), staged_bytes_map


def _sanitized_helm_env(private_root: Path, registry_config: Path | None = None) -> dict[str, str]:
    plugins_dir = private_root / "empty-plugins"
    plugins_dir.mkdir(parents=True, exist_ok=True)
    os.chmod(plugins_dir, 0o500)

    env_home = private_root / "home"
    cache_dir = private_root / "cache"
    config_dir = private_root / "config"
    data_dir = private_root / "data"
    tmp_dir = private_root / "tmp"
    for d in (env_home, cache_dir, config_dir, data_dir, tmp_dir):
        d.mkdir(parents=True, exist_ok=True)
        os.chmod(d, 0o700)

    if registry_config is not None:
        if registry_config.is_symlink() or not registry_config.is_file():
            raise HelmToolLockError(f"Helm registry config must be a regular non-symlink file: {registry_config}")
        reg_cfg_path = registry_config
    else:
        reg_cfg_path = config_dir / "registry.json"
        if not reg_cfg_path.exists():
            fd = os.open(reg_cfg_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            with os.fdopen(fd, "wb") as handle:
                handle.write(b"{}\n")

    return {
        "PATH": "/usr/bin:/bin",
        "HOME": str(env_home),
        "TMPDIR": str(tmp_dir),
        "HELM_DRIVER": PINNED_HELM_DRIVER,
        "HELM_PLUGINS": str(plugins_dir),
        "HELM_CACHE_HOME": str(cache_dir),
        "HELM_CONFIG_HOME": str(config_dir),
        "HELM_DATA_HOME": str(data_dir),
        "HELM_REGISTRY_CONFIG": str(reg_cfg_path),
        "HELM_DISABLE_PLUGINS": "1",
    }


def _is_same_or_inside(candidate: Path, base: Path) -> bool:
    c_norm = Path(os.path.normpath(str(candidate)))
    b_norm = Path(os.path.normpath(str(base)))
    try:
        c_norm.relative_to(b_norm)
        return True
    except ValueError:
        return False


def _validate_clean_abs_posix_path(path: Path, label: str) -> Path:
    if not isinstance(path, Path):
        raise HelmToolLockError(f"{label} must be a Path, got {type(path).__name__}.")
    raw = str(path)
    if not path.is_absolute() or ".." in path.parts or not _SAFE_ABS_POSIX_PATH_RE.fullmatch(raw):
        raise HelmToolLockError(
            f"{label} must be a clean absolute POSIX path without '..' (PATH fallback is forbidden): {path}"
        )
    norm_path = Path(os.path.normpath(raw))
    if raw != str(norm_path) or not norm_path.name:
        raise HelmToolLockError(f"{label} must be a normalized absolute binary file path: {path}")
    return norm_path


def _ensure_no_symlink_components_abs(path: Path, *, label: str) -> None:
    _validate_clean_abs_posix_path(path, label)
    cur = Path("/")
    for part in path.parts[1:]:
        cur = cur / part
        try:
            st = os.lstat(cur)
        except FileNotFoundError as exc:
            raise HelmToolLockError(f"{label} path component missing at {cur}: {exc}") from exc
        except OSError as exc:
            raise HelmToolLockError(f"Unable to lstat {label} component {cur}: {exc}") from exc
        if stat.S_ISLNK(st.st_mode):
            raise HelmToolLockError(f"Refusing symlink component in {label}: {cur}")


def validate_pinned_helm_binary_path(
    binary_path: Path,
    *,
    mode: str,
    platform_key: str,
    tool_root: Path | None = None,
    label: str = "pinnedHelm.binaryPath",
) -> Path:
    """Validates pinned Helm `3.20.2` binary path strictly by `mode` (parity with `operation_bundle.py`).

    - `production`: strictly locks `binary_path` to `PINNED_HELM_PATHS[platform_key]`.
    - `rehearsal`: requires a normalized clean absolute POSIX path isolated from ambient system PATH
      directories, escalation/shell wrappers, `tool_root`, ALL production Helm paths/dirs, and ALL
      protected production host roots (never falling back to production).
    """
    if not isinstance(mode, str) or mode not in _ALLOWED_MODES:
        raise HelmToolLockError(f"{label}.mode must be one of {sorted(_ALLOWED_MODES)}, got {mode!r}.")
    if not isinstance(platform_key, str) or platform_key not in PINNED_HELM_PATHS:
        raise HelmToolLockError(f"Unsupported Helm platform {platform_key!r}.")

    norm_path = _validate_clean_abs_posix_path(binary_path, label)
    lower_name = norm_path.name.lower()
    if lower_name in FORBIDDEN_ESCALATION_BINARIES or lower_name in FORBIDDEN_HELM_SHELL_WRAPPERS:
        raise HelmToolLockError(f"Forbidden escalation or shell wrapper binary in {label}: {norm_path}")
    if lower_name in _FORBIDDEN_HELM_FILENAMES or any(
        lower_name.endswith(ext) for ext in _FORBIDDEN_HELM_EXTENSIONS
    ):
        raise HelmToolLockError(f"Forbidden non-binary filename or extension in {label}: {norm_path}")

    norm_parent = Path(os.path.normpath(str(norm_path.parent)))
    if norm_parent in FORBIDDEN_AMBIENT_BIN_DIRS:
        raise HelmToolLockError(
            f"{label} forbids ambient system PATH directory {norm_parent} (H2.4 no PATH fallback): {norm_path}"
        )

    if tool_root is not None:
        clean_tool_root = _validate_clean_abs_posix_path(tool_root, "tool_root")
        if _is_same_or_inside(norm_path, clean_tool_root):
            raise HelmToolLockError(
                f"{label} {norm_path} must not reside inside closed versioned tool_root {clean_tool_root}."
            )

    if mode == "production":
        expected_path = PINNED_HELM_PATHS[platform_key]
        if norm_path != expected_path:
            raise HelmToolLockError(
                f"Production H2.4 locks Helm {PINNED_HELM_VERSION} on {platform_key} to {expected_path}; "
                f"refusing non-pinned path {norm_path}."
            )
        return expected_path

    for prod_platform, prod_helm_path in sorted(PINNED_HELM_PATHS.items()):
        if norm_path == prod_helm_path or _is_same_or_inside(norm_path, prod_helm_path.parent):
            raise HelmToolLockError(
                f"Rehearsal {label} must not reuse or fall back to production Helm path "
                f"({prod_platform}: {prod_helm_path}): {norm_path}"
            )
    for root_label, prod_root in _PROTECTED_PRODUCTION_ROOTS:
        if _is_same_or_inside(norm_path, prod_root):
            raise HelmToolLockError(
                f"Rehearsal {label} must not overlap {root_label} ({prod_root}): {norm_path}"
            )
    return norm_path


def resolve_pinned_helm_spec(
    *,
    mode: str = "production",
    helm_bin: Path | None = None,
    helm_sha256: str | None = None,
    whitelist_path: Path | None = None,
    expected_pinned_helm_path: Path | None = None,
    tool_root: Path | None = None,
) -> tuple[Path, str, str]:
    """Resolves `(pinned_helm_path, expected_sha256, host_platform)` strictly under H2.4 / H3.2 rules.

    - `production`: locks strictly to `PINNED_HELM_PATHS[host_platform]` (aligned with `whitelist.json`).
    - `rehearsal`: requires a pre-provisioned isolated `expected_pinned_helm_path` sourced from a
      fixed versioned external policy or verified co-packaged bundle lock; refuses to fall back to
      production paths or let an unanchored request/CLI `helm_bin` select an executable.
    """
    if not isinstance(mode, str) or mode not in _ALLOWED_MODES:
        raise HelmToolLockError(f"mode must be one of {sorted(_ALLOWED_MODES)}, got {mode!r}.")
    host_platform = current_host_platform_key()

    manifest = load_whitelist_manifest(whitelist_path)
    pinned = manifest["pinnedHelm"]
    if pinned.get("forbidPathFallback") is not True or pinned.get("forbidPlugins") is not True:
        raise HelmToolLockError(
            "Whitelist manifest must enforce pinnedHelm.forbidPathFallback=true and forbidPlugins=true."
        )
    paths_map = pinned.get("paths")
    if not isinstance(paths_map, dict) or paths_map.get(host_platform) != str(PINNED_HELM_PATHS[host_platform]):
        raise HelmToolLockError(
            f"Whitelist manifest pinnedHelm.paths[{host_platform!r}] does not match locked "
            f"{str(PINNED_HELM_PATHS[host_platform])!r}."
        )

    if mode == "production":
        locked_path = PINNED_HELM_PATHS[host_platform]
        if expected_pinned_helm_path is not None:
            validate_pinned_helm_binary_path(
                expected_pinned_helm_path,
                mode="production",
                platform_key=host_platform,
                tool_root=tool_root,
                label="expected_pinned_helm_path",
            )
        if helm_bin is not None:
            validate_pinned_helm_binary_path(
                helm_bin,
                mode="production",
                platform_key=host_platform,
                tool_root=tool_root,
                label="helm_bin",
            )
        chosen_path = locked_path
    else:
        if expected_pinned_helm_path is None:
            raise HelmToolLockError(
                f"Rehearsal mode requires an externally pre-provisioned or bundle-locked "
                f"expected_pinned_helm_path for {host_platform}; refusing to fall back to "
                f"production {PINNED_HELM_PATHS[host_platform]} or let request/CLI --helm-bin "
                f"select an unlocked executable."
            )
        locked_path = validate_pinned_helm_binary_path(
            expected_pinned_helm_path,
            mode="rehearsal",
            platform_key=host_platform,
            tool_root=tool_root,
            label="expected_pinned_helm_path",
        )
        if helm_bin is not None:
            candidate_path = validate_pinned_helm_binary_path(
                helm_bin,
                mode="rehearsal",
                platform_key=host_platform,
                tool_root=tool_root,
                label="helm_bin",
            )
            if candidate_path != locked_path:
                raise HelmToolLockError(
                    f"Requested helm_bin {candidate_path} mismatches locked rehearsal pinned Helm "
                    f"path {locked_path}."
                )
        chosen_path = locked_path

    sha_map = pinned.get("officialBinarySha256")
    if not isinstance(sha_map, dict):
        raise HelmToolLockError("Whitelist manifest is missing pinnedHelm.officialBinarySha256 map.")
    manifest_sha = sha_map.get(host_platform)
    if manifest_sha is not None:
        try:
            validate_sha256_hex(manifest_sha, label=f"pinnedHelm.officialBinarySha256[{host_platform}]")
        except HelmPackagingError as exc:
            raise HelmToolLockError(str(exc)) from exc
    if helm_sha256 is not None:
        try:
            validate_sha256_hex(helm_sha256, label=f"helm_sha256[{host_platform}]")
        except HelmPackagingError as exc:
            raise HelmToolLockError(str(exc)) from exc
        if manifest_sha is not None and helm_sha256 != manifest_sha:
            raise HelmToolLockError(
                f"Supplied helm_sha256 {helm_sha256} contradicts whitelist.json "
                f"pinnedHelm.officialBinarySha256[{host_platform!r}] {manifest_sha}."
            )
    expected_sha = helm_sha256 if helm_sha256 is not None else manifest_sha
    if expected_sha is None:
        raise HelmToolLockError(
            f"Official Helm {PINNED_HELM_VERSION} SHA-256 for {host_platform} is not locked yet. "
            f"Verify the official upstream release checksum out of band and supply a locked digest "
            f"(or populate whitelist.json pinnedHelm.officialBinarySha256[{host_platform!r}])."
        )
    return chosen_path, expected_sha, host_platform


def verify_pinned_helm_binary(
    *,
    mode: str = "production",
    helm_bin: Path | None = None,
    helm_sha256: str | None = None,
    whitelist_path: Path | None = None,
    expected_pinned_helm_path: Path | None = None,
    tool_root: Path | None = None,
) -> dict[str, Any]:
    """Verifies pinned Helm 3.20.2 path binding, file safety, SHA-256 digest, zero plugins, and version."""
    chosen_path, expected_sha, host_platform = resolve_pinned_helm_spec(
        mode=mode,
        helm_bin=helm_bin,
        helm_sha256=helm_sha256,
        whitelist_path=whitelist_path,
        expected_pinned_helm_path=expected_pinned_helm_path,
        tool_root=tool_root,
    )
    _ensure_no_symlink_components_abs(chosen_path, label="pinned Helm binary")
    try:
        st = os.lstat(chosen_path)
    except OSError as exc:
        raise HelmToolLockError(f"Pinned Helm binary missing or inaccessible at {chosen_path}: {exc}") from exc
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISREG(st.st_mode):
        raise HelmToolLockError(f"Pinned Helm binary must exist as a regular non-symlink file: {chosen_path}")
    if st.st_nlink > 1:
        raise HelmToolLockError(f"Pinned Helm binary must not be a hardlink: {chosen_path}")
    if st.st_mode & 0o022:
        raise HelmToolLockError(
            f"Pinned Helm binary {chosen_path} must not be group/world writable (mode={oct(st.st_mode & 0o777)})."
        )
    if not (st.st_mode & 0o100):
        raise HelmToolLockError(f"Pinned Helm binary {chosen_path} is not owner-executable.")
    if st.st_uid not in (0, os.geteuid()):
        raise HelmToolLockError(
            f"Pinned Helm binary {chosen_path} owner uid {st.st_uid} mismatches root / current euid {os.geteuid()}."
        )

    try:
        fd = os.open(chosen_path, os.O_RDONLY | _NOFOLLOW_FLAG)
    except OSError as exc:
        raise HelmToolLockError(f"Unable to open pinned Helm binary safely at {chosen_path}: {exc}") from exc
    try:
        fst = os.fstat(fd)
        if (
            not stat.S_ISREG(fst.st_mode)
            or fst.st_nlink > 1
            or fst.st_dev != st.st_dev
            or fst.st_ino != st.st_ino
            or stat.S_IMODE(fst.st_mode) != stat.S_IMODE(st.st_mode)
            or fst.st_uid != st.st_uid
        ):
            raise HelmToolLockError(f"Pinned Helm binary changed during open (TOCTOU rejected): {chosen_path}")
        digest = hashlib.sha256()
        with os.fdopen(fd, "rb") as handle:
            fd = -1
            while True:
                chunk = handle.read(1024 * 1024)
                if not chunk:
                    break
                digest.update(chunk)
    finally:
        if fd >= 0:
            os.close(fd)
    actual_sha = digest.hexdigest()
    if actual_sha != expected_sha:
        raise HelmToolLockError(
            f"Pinned Helm binary SHA-256 mismatch at {chosen_path}: "
            f"expected {expected_sha}, got {actual_sha}."
        )

    private_dir = Path(tempfile.mkdtemp(prefix="kodex-helm-ver-"))
    os.chmod(private_dir, 0o700)
    try:
        env = _sanitized_helm_env(private_dir)
        proc = subprocess.run(
            [str(chosen_path), "version", "--template={{.Version}}"],
            env=env,
            stdin=subprocess.DEVNULL,
            capture_output=True,
            text=True,
            timeout=30,
            check=False,
        )
        if proc.returncode != 0:
            raise HelmToolLockError(
                f"Pinned Helm version check failed (rc={proc.returncode}): {proc.stderr.strip()}"
            )
        reported = proc.stdout.strip()
        expected_v = f"v{PINNED_HELM_VERSION}"
        if reported != expected_v:
            raise HelmToolLockError(
                f"Pinned Helm binary at {chosen_path} reported version {reported!r}, expected {expected_v!r}."
            )
    finally:
        shutil.rmtree(private_dir, ignore_errors=True)

    return {
        "mode": mode,
        "platform": host_platform,
        "path": str(chosen_path),
        "version": PINNED_HELM_VERSION,
        "driver": PINNED_HELM_DRIVER,
        "sha256": actual_sha,
        "pluginsDisabled": True,
    }


def audit_chart_package_bytes(
    tgz_bytes: bytes,
    *,
    chart_key: str,
    whitelist_path: Path | None = None,
    expected_chart_bytes: dict[str, bytes] | None = None,
    expected_staged_entries: tuple[StagedSourceEntry, ...] | None = None,
    source_digests_path: Path | None = None,
    h4_manifest_path: Path | None = None,
    package_path: Path | None = None,
) -> AuditedChartPackage:
    """Audits a Helm `.tgz` chart archive directly in memory against the closed whitelist."""
    if chart_key not in CHART_NAME_BY_KEY:
        raise ChartWhitelistError(f"Unknown chart key {chart_key!r}; expected one of {CHART_KEYS}.")
    chart_name = CHART_NAME_BY_KEY[chart_key]
    manifest = load_whitelist_manifest(whitelist_path)
    rejection_rules = manifest["rejectionRules"]
    chart_spec = manifest["charts"][chart_key]

    if not tgz_bytes:
        raise ChartWhitelistError("Chart package archive is empty.")
    pkg_sha256 = sha256_bytes(tgz_bytes)

    members_by_rel: dict[str, bytes] = {}
    member_records: list[ChartMemberRecord] = []
    seen_raw_names: set[str] = set()
    dir_rels: set[str] = set()
    forbidden_subtrees = {s.lower() for s in rejection_rules.get("forbiddenSubtrees", [])}

    try:
        with tarfile.open(fileobj=io.BytesIO(tgz_bytes), mode="r:gz") as tf:
            for member in tf.getmembers():
                raw_name = member.name
                if raw_name in seen_raw_names:
                    raise ChartWhitelistError(f"Duplicate tar member in {chart_name} package: {raw_name!r}.")
                seen_raw_names.add(raw_name)

                if member.issym() or member.islnk():
                    raise ChartWhitelistError(f"Symlink/hardlink member is forbidden in {chart_name} package: {raw_name!r}.")
                if member.isdir():
                    clean_dir = normalize_rel_posix_path(raw_name.rstrip("/"), label="tar directory")
                    if clean_dir != chart_name and not clean_dir.startswith(f"{chart_name}/"):
                        raise ChartWhitelistError(
                            f"Directory member {raw_name!r} escapes top-level chart prefix {chart_name!r}."
                        )
                    if clean_dir != chart_name:
                        rel_dir = clean_dir[len(chart_name) + 1:]
                        for seg in rel_dir.split("/"):
                            if seg.lower() in forbidden_subtrees:
                                raise ChartWhitelistError(
                                    f"Forbidden directory member {clean_dir!r} found in {chart_name} package."
                                )
                        dir_rels.add(rel_dir)
                    continue
                if not member.isfile():
                    raise ChartWhitelistError(
                        f"Special non-regular member (type={member.type!r}) is forbidden: {raw_name!r}."
                    )

                clean_full = normalize_rel_posix_path(raw_name, label="tar member")
                prefix = f"{chart_name}/"
                if not clean_full.startswith(prefix):
                    raise ChartWhitelistError(
                        f"Tar member {clean_full!r} does not start with expected prefix {prefix!r}."
                    )
                rel = clean_full[len(prefix):]
                if rel in members_by_rel:
                    raise ChartWhitelistError(f"Duplicate normalized member {rel!r} in {chart_name} package.")
                _check_path_rejection_rules(rel, rejection_rules, label=f"{chart_name} package member")

                extracted = tf.extractfile(member)
                if extracted is None:
                    raise ChartWhitelistError(f"Unable to read regular member {clean_full!r}.")
                raw = extracted.read(_MAX_CHART_MEMBER_BYTES + 1)
                if len(raw) > _MAX_CHART_MEMBER_BYTES:
                    raise ChartWhitelistError(
                        f"Member {clean_full!r} exceeds maximum allowed size ({_MAX_CHART_MEMBER_BYTES} bytes)."
                    )
                if len(raw) != member.size:
                    raise ChartWhitelistError(
                        f"Member {clean_full!r} byte length mismatch (tar header={member.size}, read={len(raw)})."
                    )
                members_by_rel[rel] = raw
                member_records.append(
                    ChartMemberRecord(path=clean_full, size=len(raw), sha256=sha256_bytes(raw))
                )
    except ChartWhitelistError:
        raise
    except Exception as exc:
        raise ChartWhitelistError(f"Failed to read gzipped tar archive for {chart_name}: {exc}") from exc

    if "Chart.yaml" not in members_by_rel:
        raise ChartWhitelistError(f"{chart_name} package is missing Chart.yaml.")
    metadata, packaged_chart_yaml_doc = parse_chart_yaml_canonical(
        members_by_rel["Chart.yaml"], expected_name=chart_name
    )

    if chart_key == "migrate":
        if "templates/validate.yaml" not in members_by_rel:
            raise H4HandoffIncompleteError("kodex-migrate package is missing templates/validate.yaml.")
        expected_chart_files, h4_digests = _resolve_expected_chart_files(
            chart_key, chart_spec, h4_manifest_path
        )
        _verify_h4_finalization_gate(
            chart_spec, metadata, members_by_rel["templates/validate.yaml"], expected_chart_files
        )
    else:
        expected_chart_files, h4_digests = _resolve_expected_chart_files(
            chart_key, chart_spec, h4_manifest_path
        )

    if expected_staged_entries is not None:
        staged_entries = expected_staged_entries
    else:
        overrides = load_source_digest_overrides(source_digests_path)
        staged_entries = _resolve_staged_source_entries(chart_key, chart_spec, overrides)

    staged_by_target = {entry.target: entry for entry in staged_entries}
    allowed_all = set(expected_chart_files) | set(staged_by_target.keys())
    actual_all = set(members_by_rel.keys())
    allowed_tar_dirs: set[str] = set()
    for rel_file in allowed_all:
        parts = rel_file.split("/")[:-1]
        for depth in range(1, len(parts) + 1):
            allowed_tar_dirs.add("/".join(parts[:depth]))
    extra_dirs = sorted(dir_rels - allowed_tar_dirs)
    if extra_dirs:
        raise ChartWhitelistError(
            f"{chart_name} package contains non-whitelisted directory member(s): {extra_dirs}."
        )

    extra_members = sorted(actual_all - allowed_all)
    if extra_members:
        raise ChartWhitelistError(
            f"{chart_name} package contains non-whitelisted member(s): {extra_members}."
        )
    missing_members = sorted(allowed_all - actual_all)
    if missing_members:
        raise ChartWhitelistError(
            f"{chart_name} package is missing required whitelisted member(s): {missing_members}."
        )

    verified_staged: list[StagedSourceEntry] = []
    for rel in sorted(members_by_rel.keys()):
        raw = members_by_rel[rel]
        is_template = rel.startswith("templates/") and rel.endswith((".yaml", ".yml", ".tpl"))
        _scan_member_content(chart_key, rel, raw, is_template=is_template)

        if expected_chart_bytes is not None and rel in expected_chart_bytes:
            if rel == "Chart.yaml":
                # P1-3: Helm 3 re-serializes Chart.yaml (key order / line wrapping / quoting).
                # Verify strict canonical semantic equality (rejecting extra keys, dependencies,
                # or any identity/field drift) while keeping raw byte equality for all other files.
                _, source_chart_yaml_doc = parse_chart_yaml_canonical(
                    expected_chart_bytes["Chart.yaml"], expected_name=chart_name
                )
                if packaged_chart_yaml_doc != source_chart_yaml_doc:
                    raise ChartWhitelistError(
                        f"{chart_name} package Chart.yaml semantic content drifted from source "
                        f"(expected {canonical_json_bytes(source_chart_yaml_doc).decode('utf-8')}, "
                        f"got {canonical_json_bytes(packaged_chart_yaml_doc).decode('utf-8')})."
                    )
            else:
                exp_sha = sha256_bytes(expected_chart_bytes[rel])
                got_sha = sha256_bytes(raw)
                if got_sha != exp_sha:
                    raise ChartWhitelistError(
                        f"{chart_name} package member {rel!r} differs from source file "
                        f"(expected {exp_sha}, got {got_sha})."
                    )
        if rel in h4_digests:
            got_sha = sha256_bytes(raw)
            if rel == "Chart.yaml" and got_sha != h4_digests[rel]:
                # Helm 3 re-serializes Chart.yaml inside `.tgz`; accept ONLY if the source Chart.yaml
                # matching h4_digests["Chart.yaml"] has identical canonical semantic metadata.
                src_chart_raw: bytes | None = (
                    expected_chart_bytes.get("Chart.yaml") if expected_chart_bytes is not None else None
                )
                if src_chart_raw is None:
                    h_root_fallback = (whitelist_path.parent if whitelist_path is not None else default_helm_root()).resolve()
                    candidate_src = h_root_fallback / chart_spec["dir"] / "Chart.yaml"
                    if candidate_src.is_file() and not candidate_src.is_symlink():
                        src_chart_raw = candidate_src.read_bytes()
                if src_chart_raw is None or sha256_bytes(src_chart_raw) != h4_digests[rel]:
                    raise H4HandoffIncompleteError(
                        f"kodex-migrate package member 'Chart.yaml' SHA-256 mismatch vs H4 manifest "
                        f"(expected {h4_digests[rel]}, got {got_sha}, and no matching source Chart.yaml available)."
                    )
                _, src_doc = parse_chart_yaml_canonical(src_chart_raw, expected_name=chart_name)
                if packaged_chart_yaml_doc != src_doc:
                    raise H4HandoffIncompleteError(
                        "kodex-migrate package Chart.yaml semantic content differs from H4-verified source Chart.yaml."
                    )
            elif got_sha != h4_digests[rel]:
                raise H4HandoffIncompleteError(
                    f"kodex-migrate package member {rel!r} SHA-256 mismatch vs H4 manifest "
                    f"(expected {h4_digests[rel]}, got {got_sha})."
                )
        if rel in staged_by_target:
            spec_entry = staged_by_target[rel]
            got_sha = sha256_bytes(raw)
            if got_sha != spec_entry.sha256:
                raise ChartWhitelistError(
                    f"{chart_name} staged observation member {rel!r} SHA-256 mismatch: "
                    f"expected {spec_entry.sha256}, got {got_sha}."
                )
            if spec_entry.size >= 0 and len(raw) != spec_entry.size:
                raise ChartWhitelistError(
                    f"{chart_name} staged observation member {rel!r} size mismatch: "
                    f"expected {spec_entry.size}, got {len(raw)}."
                )
            verified_staged.append(
                StagedSourceEntry(
                    group=spec_entry.group,
                    source=spec_entry.source,
                    target=spec_entry.target,
                    size=len(raw),
                    sha256=got_sha,
                )
            )

    if chart_key == "app":
        _verify_kodex_app_sparse_schema_contract(metadata, members_by_rel)

    member_records.sort(key=lambda r: r.path)
    return AuditedChartPackage(
        chart_key=chart_key,
        chart_name=chart_name,
        version=metadata.version,
        package_path=package_path,
        package_sha256=pkg_sha256,
        package_size=len(tgz_bytes),
        metadata=metadata,
        members=tuple(member_records),
        staged_sources=tuple(verified_staged),
    )


def audit_chart_package(
    package_path: Path,
    *,
    chart_key: str,
    whitelist_path: Path | None = None,
    source_digests_path: Path | None = None,
    h4_manifest_path: Path | None = None,
) -> AuditedChartPackage:
    if package_path.is_symlink() or not package_path.is_file():
        raise ChartWhitelistError(f"Chart package must be a regular non-symlink file: {package_path}")
    raw = package_path.read_bytes()
    return audit_chart_package_bytes(
        raw,
        chart_key=chart_key,
        whitelist_path=whitelist_path,
        source_digests_path=source_digests_path,
        h4_manifest_path=h4_manifest_path,
        package_path=package_path.resolve(),
    )


def package_chart(
    chart_key: str,
    *,
    output_dir: Path,
    mode: str = "production",
    helm_bin: Path | None = None,
    helm_sha256: str | None = None,
    expected_pinned_helm_path: Path | None = None,
    tool_root: Path | None = None,
    helm_root: Path | None = None,
    repo_root: Path | None = None,
    whitelist_path: Path | None = None,
    source_digests_path: Path | None = None,
    h4_manifest_path: Path | None = None,
) -> AuditedChartPackage:
    """Stages verified chart & H2.3 observation files in a private dir, runs Helm 3.20.2, and audits `.tgz`."""
    validate_mode(mode)
    h_root = (helm_root or default_helm_root()).resolve()
    r_root = (repo_root or default_repo_root(h_root)).resolve()
    wl_path = whitelist_path or default_whitelist_path(h_root)

    if output_dir.is_symlink():
        raise ChartWhitelistError(f"Output directory must not be a symlink: {output_dir}")
    try:
        output_dir.resolve().relative_to(h_root)
        raise ChartWhitelistError(
            f"Refusing to write packaged .tgz archives inside chart source tree {h_root}; "
            f"choose an external private output directory."
        )
    except ValueError:
        pass

    helm_info = verify_pinned_helm_binary(
        mode=mode,
        helm_bin=helm_bin,
        helm_sha256=helm_sha256,
        whitelist_path=wl_path,
        expected_pinned_helm_path=expected_pinned_helm_path,
        tool_root=tool_root,
    )
    metadata, chart_bytes_map, verified_staged, staged_bytes_map = verify_chart_sources(
        chart_key,
        helm_root=h_root,
        repo_root=r_root,
        whitelist_path=wl_path,
        source_digests_path=source_digests_path,
        h4_manifest_path=h4_manifest_path,
    )

    chart_name = CHART_NAME_BY_KEY[chart_key]
    private_work = Path(tempfile.mkdtemp(prefix=f"kodex-helm-pkg-{chart_key}-"))
    os.chmod(private_work, 0o700)
    try:
        staged_chart_dir = private_work / "stage" / chart_name
        staged_chart_dir.mkdir(parents=True, exist_ok=True)
        os.chmod(private_work / "stage", 0o700)
        os.chmod(staged_chart_dir, 0o700)

        for rel, raw in sorted(chart_bytes_map.items()):
            dest = staged_chart_dir / rel
            dest.parent.mkdir(parents=True, exist_ok=True)
            fd = os.open(dest, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o644)
            with os.fdopen(fd, "wb") as handle:
                handle.write(raw)
            if sha256_file(dest) != sha256_bytes(raw):
                raise ChartWhitelistError(f"Staged chart file integrity mismatch: {rel}")

        for entry in verified_staged:
            raw = staged_bytes_map[entry.target]
            dest = staged_chart_dir / entry.target
            dest.parent.mkdir(parents=True, exist_ok=True)
            fd = os.open(dest, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o644)
            with os.fdopen(fd, "wb") as handle:
                handle.write(raw)
            staged_sha = sha256_file(dest)
            if staged_sha != entry.sha256:
                raise ChartWhitelistError(
                    f"Staged observation file SHA-256 mismatch for {entry.target}: "
                    f"expected {entry.sha256}, got {staged_sha}."
                )

        private_out = private_work / "out"
        private_out.mkdir(parents=True, exist_ok=True)
        os.chmod(private_out, 0o700)

        env = _sanitized_helm_env(private_work / "helm-env")
        proc = subprocess.run(
            [helm_info["path"], "package", str(staged_chart_dir), "--destination", str(private_out)],
            env=env,
            stdin=subprocess.DEVNULL,
            capture_output=True,
            text=True,
            timeout=120,
            check=False,
        )
        if proc.returncode != 0:
            raise HelmPackagingError(
                f"helm package failed for {chart_name} (rc={proc.returncode}): "
                f"{proc.stderr.strip() or proc.stdout.strip()}"
            )

        expected_filename = f"{chart_name}-{metadata.version}.tgz"
        produced = sorted(p.name for p in private_out.iterdir())
        if produced != [expected_filename]:
            raise ChartWhitelistError(
                f"helm package produced unexpected output(s): {produced}, expected {[expected_filename]}."
            )

        raw_tgz = (private_out / expected_filename).read_bytes()
        audited = audit_chart_package_bytes(
            raw_tgz,
            chart_key=chart_key,
            whitelist_path=wl_path,
            expected_chart_bytes=chart_bytes_map,
            expected_staged_entries=verified_staged,
            source_digests_path=source_digests_path,
            h4_manifest_path=h4_manifest_path,
        )

        output_dir.mkdir(parents=True, exist_ok=True)
        final_path = output_dir / expected_filename
        if final_path.is_symlink():
            raise ChartWhitelistError(f"Destination package path must not be a symlink: {final_path}")

        reused_existing = False
        if final_path.exists():
            if not final_path.is_file():
                raise ChartWhitelistError(f"Destination package path is not a regular file: {final_path}")
            existing_sha = sha256_file(final_path)
            if existing_sha != audited.package_sha256:
                raise ChartTagConflictError(
                    f"Refusing to overwrite {final_path} with different bytes for same version "
                    f"{metadata.version} (existing={existing_sha}, new={audited.package_sha256})."
                )
            reused_existing = True
        else:
            fd = os.open(final_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            with os.fdopen(fd, "wb") as handle:
                handle.write(raw_tgz)
            os.chmod(final_path, 0o600)

        return AuditedChartPackage(
            chart_key=audited.chart_key,
            chart_name=audited.chart_name,
            version=audited.version,
            package_path=final_path.resolve(),
            package_sha256=audited.package_sha256,
            package_size=audited.package_size,
            metadata=audited.metadata,
            members=audited.members,
            staged_sources=audited.staged_sources,
            reused_existing_local=reused_existing,
        )
    finally:
        shutil.rmtree(private_work, ignore_errors=True)


def _split_registry_and_repo(repository: str) -> tuple[str, str]:
    if "/" not in repository:
        raise ChartOciError(f"Repository must include host and path, got {repository!r}.")
    host, repo_path = repository.split("/", 1)
    if not host or not repo_path or "//" in repo_path or repo_path.startswith("/") or repo_path.endswith("/"):
        raise ChartOciError(f"Invalid OCI repository coordinate: {repository!r}.")
    return host, repo_path


def _origin_of(url: str) -> tuple[str, str, int]:
    parsed = urlparse(url)
    scheme = parsed.scheme.lower()
    if scheme not in ("https", "http"):
        raise ChartOciError(f"Unsupported URL scheme {scheme!r} in {url!r}.")
    host = (parsed.hostname or "").lower()
    if not host:
        raise ChartOciError(f"URL missing hostname: {url!r}.")
    port = parsed.port or (443 if scheme == "https" else 80)
    return scheme, host, port


def _parse_www_auth_bearer(header_value: str) -> dict[str, str] | None:
    stripped = header_value.strip()
    if not stripped.lower().startswith("bearer "):
        return None
    params = dict(_WWW_AUTH_PARAM_RE.findall(stripped[7:]))
    if "realm" not in params:
        return None
    return params


class _ChartOciHttpClient:
    """Minimal OCI Distribution HTTP client for chart tag checks and zero-credential read-back."""

    def __init__(
        self,
        registry_host: str,
        *,
        allow_insecure_http: bool = False,
        username: str | None = None,
        secret: str | None = None,
        trusted_auth_hosts: frozenset[str] | None = None,
        ca_bundle_path: Path | None = None,
        timeout_seconds: float = 60.0,
    ) -> None:
        self.registry_host = registry_host.lower()
        self.scheme = "http" if allow_insecure_http else "https"
        self.allow_insecure_http = allow_insecure_http
        self.username = username
        self.secret = secret
        self.timeout_seconds = timeout_seconds
        self.ssl_context = (
            ssl.create_default_context(cafile=str(ca_bundle_path))
            if ca_bundle_path is not None
            else ssl.create_default_context()
        )
        host_only = self.registry_host.split(":", 1)[0]
        default_hosts = _APPROVED_DEFAULT_AUTH_HOSTS.get(host_only, frozenset({host_only}))
        self.trusted_auth_hosts = frozenset(h.lower() for h in (trusted_auth_hosts or default_hosts))
        self._base_origin = _origin_of(f"{self.scheme}://{self.registry_host}/")
        self._tokens: dict[tuple[str, str], str] = {}

    def _raw_request(
        self,
        method: str,
        url: str,
        headers: dict[str, str],
        *,
        max_redirects: int = 5,
    ) -> HttpResponse:
        cur_url = url
        cur_headers = dict(headers)
        for _ in range(max_redirects + 1):
            scheme, host, port = _origin_of(cur_url)
            if scheme == "http" and not self.allow_insecure_http:
                raise ChartOciError(f"Refusing insecure HTTP request to {cur_url!r}.")
            parsed = urlparse(cur_url)
            path_and_query = parsed.path or "/"
            if parsed.query:
                path_and_query = f"{path_and_query}?{parsed.query}"
            conn: http.client.HTTPConnection
            if scheme == "https":
                conn = http.client.HTTPSConnection(
                    host, port, timeout=self.timeout_seconds, context=self.ssl_context
                )
            else:
                conn = http.client.HTTPConnection(host, port, timeout=self.timeout_seconds)
            try:
                conn.request(method, path_and_query, headers=cur_headers)
                resp = conn.getresponse()
                body = resp.read(_MAX_OCI_RESPONSE_BYTES + 1)
                if len(body) > _MAX_OCI_RESPONSE_BYTES:
                    raise ChartOciError(f"OCI response exceeded {_MAX_OCI_RESPONSE_BYTES} bytes for {cur_url}.")
                resp_headers = {k.lower(): v for k, v in resp.getheaders()}
            finally:
                conn.close()

            if resp.status in (301, 302, 303, 307, 308) and "location" in resp_headers:
                next_url = urljoin(cur_url, resp_headers["location"])
                next_origin = _origin_of(next_url)
                if scheme == "https" and next_origin[0] != "https":
                    raise ChartOciError(f"Refusing HTTPS->HTTP redirect to {next_url!r}.")
                if next_origin != (scheme, host, port):
                    # Never leak registry credentials across redirect origins.
                    cur_headers.pop("Authorization", None)
                cur_url = next_url
                continue
            return HttpResponse(status=resp.status, headers=resp_headers, body=body)
        raise ChartOciError(f"Exceeded redirect limit for {url!r}.")

    def _fetch_bearer_token(self, challenge: dict[str, str]) -> str:
        realm = challenge["realm"]
        r_scheme, r_host, _ = _origin_of(realm)
        if r_scheme != "https" and not self.allow_insecure_http:
            raise ChartOciError(f"Refusing non-HTTPS auth realm {realm!r}.")
        if r_host not in self.trusted_auth_hosts:
            raise ChartOciError(
                f"Untrusted OCI auth realm host {r_host!r}; allowed={sorted(self.trusted_auth_hosts)}."
            )
        query_params: dict[str, str] = {}
        if "service" in challenge:
            query_params["service"] = challenge["service"]
        if "scope" in challenge:
            query_params["scope"] = challenge["scope"]
        sep = "&" if "?" in realm else "?"
        token_url = f"{realm}{sep}{urlencode(query_params)}" if query_params else realm

        headers: dict[str, str] = {"Accept": "application/json"}
        if self.secret is not None:
            user = self.username if self.username is not None else "token"
            basic = base64.b64encode(f"{user}:{self.secret}".encode("utf-8")).decode("ascii")
            headers["Authorization"] = f"Basic {basic}"
        resp = self._raw_request("GET", token_url, headers=headers)
        if resp.status != 200:
            raise ChartOciError(f"OCI token exchange at {r_host} failed with HTTP {resp.status}.")
        payload = parse_strict_json(resp.body, "OCI token response")
        if not isinstance(payload, dict):
            raise ChartOciError("OCI token response must be a JSON object.")
        token = payload.get("token") or payload.get("access_token")
        if not isinstance(token, str) or not token:
            raise ChartOciError("OCI token response omitted token/access_token.")
        return token

    def request_registry(
        self,
        method: str,
        path: str,
        *,
        accept: str | None = None,
    ) -> HttpResponse:
        url = f"{self.scheme}://{self.registry_host}{path}"
        headers: dict[str, str] = {}
        if accept:
            headers["Accept"] = accept
        cache_key = (self.registry_host, path.split("/manifests/", 1)[0].split("/blobs/", 1)[0])
        if cache_key in self._tokens:
            headers["Authorization"] = f"Bearer {self._tokens[cache_key]}"
        resp = self._raw_request(method, url, headers=headers)
        if resp.status == 401 and "www-authenticate" in resp.headers:
            challenge = _parse_www_auth_bearer(resp.headers["www-authenticate"])
            if challenge is None:
                raise ChartOciError(
                    f"Unsupported WWW-Authenticate challenge from {self.registry_host}: "
                    f"{resp.headers['www-authenticate']!r}."
                )
            token = self._fetch_bearer_token(challenge)
            self._tokens[cache_key] = token
            headers["Authorization"] = f"Bearer {token}"
            resp = self._raw_request(method, url, headers=headers)
        return resp


def _extract_explicit_registry_config_auth(
    registry_config: Path,
    reg_host: str,
) -> tuple[str | None, str | None]:
    """Reads exact-host Basic auth from an explicitly passed Helm registry.json (never ambient files)."""
    if registry_config.is_symlink() or not registry_config.is_file():
        raise HelmToolLockError(f"Registry config must be a regular non-symlink file: {registry_config}")
    st = os.lstat(registry_config)
    if st.st_mode & 0o077:
        raise HelmToolLockError(
            f"Registry config {registry_config} must not be group/world accessible "
            f"(mode={oct(st.st_mode & 0o777)})."
        )
    data = parse_strict_json(registry_config.read_bytes(), f"registry config {registry_config}")
    if not isinstance(data, dict):
        raise HelmToolLockError("Registry config must be a JSON object.")
    auths = data.get("auths")
    if not isinstance(auths, dict):
        return None, None
    entry = auths.get(reg_host) or auths.get(f"https://{reg_host}") or auths.get(f"https://{reg_host}/")
    if not isinstance(entry, dict):
        return None, None
    raw_auth = entry.get("auth")
    if not isinstance(raw_auth, str) or not raw_auth:
        return None, None
    try:
        decoded = base64.b64decode(raw_auth.encode("ascii"), validate=True).decode("utf-8")
    except Exception as exc:
        raise HelmToolLockError(f"Invalid base64 auth entry for {reg_host} in {registry_config}: {exc}") from exc
    if ":" not in decoded:
        raise HelmToolLockError(f"Decoded auth entry for {reg_host} must be 'username:password'.")
    user, pwd = decoded.split(":", 1)
    return (user or None), (pwd or None)


def _verify_remote_chart_manifest_and_layer(
    client: _ChartOciHttpClient,
    *,
    repo_path: str,
    chart_key: str,
    version: str,
    expected_oci_digest: str | None = None,
    expected_package_sha256: str | None = None,
    whitelist_path: Path | None = None,
    source_digests_path: Path | None = None,
    h4_manifest_path: Path | None = None,
) -> tuple[str, str, str, AuditedChartPackage] | None:
    """Fetches remote chart OCI manifest + config + `.tgz` layer; returns `None` on HTTP 404."""
    chart_name = CHART_NAME_BY_KEY[chart_key]
    manifest_resp = client.request_registry(
        "GET",
        f"/v2/{repo_path}/manifests/{version}",
        accept=OCI_IMAGE_MANIFEST_MEDIA_TYPE,
    )
    if manifest_resp.status == 404:
        return None
    if manifest_resp.status != 200:
        raise ChartOciError(
            f"Remote manifest GET for {repo_path}:{version} failed with HTTP {manifest_resp.status}."
        )

    actual_manifest_digest = sha256_digest(manifest_resp.body)
    header_digest = manifest_resp.headers.get("docker-content-digest")
    if header_digest is not None:
        validate_digest(header_digest, "Docker-Content-Digest")
        if header_digest != actual_manifest_digest:
            raise ChartOciError(
                f"Remote Docker-Content-Digest {header_digest} != manifest sha256 {actual_manifest_digest}."
            )
    if expected_oci_digest is not None:
        validate_digest(expected_oci_digest, "expected ociDigest")
        if actual_manifest_digest != expected_oci_digest:
            raise ChartOciError(
                f"Remote manifest digest {actual_manifest_digest} != expected {expected_oci_digest}."
            )

    manifest_obj = parse_strict_json(manifest_resp.body, "remote chart OCI manifest")
    if not isinstance(manifest_obj, dict):
        raise ChartOciError("Remote chart OCI manifest must be a JSON object.")
    if manifest_obj.get("schemaVersion") != 2:
        raise ChartOciError(f"Remote chart manifest schemaVersion must be 2, got {manifest_obj.get('schemaVersion')!r}.")
    top_mt = manifest_obj.get("mediaType")
    if top_mt is not None and top_mt != OCI_IMAGE_MANIFEST_MEDIA_TYPE:
        raise ChartOciError(
            f"Remote chart manifest mediaType {top_mt!r} != {OCI_IMAGE_MANIFEST_MEDIA_TYPE!r}."
        )

    config_desc = manifest_obj.get("config")
    if not isinstance(config_desc, dict):
        raise ChartOciError("Remote chart manifest missing config descriptor.")
    if config_desc.get("mediaType") != HELM_CONFIG_MEDIA_TYPE:
        raise ChartOciError(
            f"Remote chart config mediaType {config_desc.get('mediaType')!r} != {HELM_CONFIG_MEDIA_TYPE!r}."
        )
    config_digest = validate_digest(config_desc.get("digest"), "remote config.digest")
    config_size = config_desc.get("size")
    if type(config_size) is not int or config_size < 1:
        raise ChartOciError(f"Remote config.size must be a positive integer, got {config_size!r}.")

    config_resp = client.request_registry("GET", f"/v2/{repo_path}/blobs/{config_digest}")
    if config_resp.status != 200:
        raise ChartOciError(
            f"Remote config blob GET {config_digest} failed with HTTP {config_resp.status}."
        )
    if len(config_resp.body) != config_size or sha256_digest(config_resp.body) != config_digest:
        raise ChartOciError(f"Remote config blob {config_digest} failed size/digest integrity check.")
    config_obj = parse_strict_json(config_resp.body, "remote Helm chart config")
    if not isinstance(config_obj, dict):
        raise ChartOciError("Remote Helm chart config must be a JSON object.")
    if config_obj.get("name") != chart_name or config_obj.get("version") != version:
        raise ChartOciError(
            f"Remote Helm config identity mismatch: got name={config_obj.get('name')!r}, "
            f"version={config_obj.get('version')!r}; expected {chart_name!r}/{version!r}."
        )
    cfg_annotations = config_obj.get("annotations")
    if (
        not isinstance(cfg_annotations, dict)
        or cfg_annotations.get(EXPECTED_SOURCE_ANNOTATION_KEY) != EXPECTED_SOURCE_ANNOTATION_VALUE
    ):
        raise ChartOciError(
            f"Remote Helm config missing required source annotation "
            f"{EXPECTED_SOURCE_ANNOTATION_KEY}={EXPECTED_SOURCE_ANNOTATION_VALUE!r}."
        )

    layers = manifest_obj.get("layers")
    if not isinstance(layers, list) or len(layers) != 1 or not isinstance(layers[0], dict):
        raise ChartOciError("Remote Helm chart manifest must contain exactly one chart content layer.")
    layer_desc = layers[0]
    if layer_desc.get("mediaType") != HELM_CHART_LAYER_MEDIA_TYPE:
        raise ChartOciError(
            f"Remote chart layer mediaType {layer_desc.get('mediaType')!r} != {HELM_CHART_LAYER_MEDIA_TYPE!r}."
        )
    layer_digest = validate_digest(layer_desc.get("digest"), "remote layers[0].digest")
    layer_size = layer_desc.get("size")
    if type(layer_size) is not int or layer_size < 1:
        raise ChartOciError(f"Remote layers[0].size must be a positive integer, got {layer_size!r}.")

    layer_resp = client.request_registry("GET", f"/v2/{repo_path}/blobs/{layer_digest}")
    if layer_resp.status != 200:
        raise ChartOciError(
            f"Remote chart layer GET {layer_digest} failed with HTTP {layer_resp.status}."
        )
    if len(layer_resp.body) != layer_size or sha256_digest(layer_resp.body) != layer_digest:
        raise ChartOciError(f"Remote chart layer {layer_digest} failed size/digest integrity check.")

    remote_pkg_sha256 = sha256_bytes(layer_resp.body)
    if expected_package_sha256 is not None:
        validate_sha256_hex(expected_package_sha256, "expected packageSha256")
        if remote_pkg_sha256 != expected_package_sha256:
            raise ChartTagConflictError(
                f"Remote OCI chart {repo_path}:{version} layer SHA-256 ({remote_pkg_sha256}) differs "
                f"from expected packageSha256 ({expected_package_sha256}); same-version different content is forbidden."
            )

    audited = audit_chart_package_bytes(
        layer_resp.body,
        chart_key=chart_key,
        whitelist_path=whitelist_path,
        source_digests_path=source_digests_path,
        h4_manifest_path=h4_manifest_path,
    )
    if audited.version != version:
        raise ChartOciError(
            f"Remote chart .tgz Chart.yaml version {audited.version!r} != tag {version!r}."
        )
    return actual_manifest_digest, config_digest, layer_digest, audited


def _is_same_or_inside_path(candidate: Path, root: Path) -> bool:
    try:
        candidate.resolve(strict=False).relative_to(root.resolve(strict=False))
        return True
    except ValueError:
        return False


@contextmanager
def _acquire_chart_publish_lock(
    full_repo: str,
    version: str,
    *,
    mode: str,
    lock_dir: Path | None = None,
) -> Iterator[tuple[Path, Path, str]]:
    """Host-level single-writer exclusive flock mutex keyed to exact OCI `(full_repo, version)` (P2-2).

    - `mode == "production"`: enforces the single fixed externally pre-provisioned lock root
      `PRODUCTION_PUBLISH_LOCK_DIR` (`/var/lib/kodex-deploy/publish-locks`), rejecting CLI
      `--publish-lock-dir`, environment-variable overrides, and `/tmp` fallbacks.
    - `mode == "rehearsal"`: requires an explicit isolated `lock_dir` outside all production roots
      and outside the chart source tree (no ambient env or `/tmp` fallback).
    """
    validate_mode(mode)
    if mode == "production":
        if lock_dir is not None:
            raise ChartOciError(
                f"production mode forbids overriding the fixed externally pre-provisioned single-writer "
                f"lock root {PRODUCTION_PUBLISH_LOCK_DIR} via publish_lock_dir ({lock_dir})."
            )
        for env_key in _FORBIDDEN_PUBLISH_LOCK_ENV_VARS:
            if os.environ.get(env_key, "").strip():
                raise ChartOciError(
                    f"production mode forbids overriding {PRODUCTION_PUBLISH_LOCK_DIR} via environment "
                    f"variable {env_key}."
                )
        base_dir = PRODUCTION_PUBLISH_LOCK_DIR
        lock_scope = "fixed_production_host_lock_root"
    else:
        if lock_dir is None:
            raise ChartOciError(
                "rehearsal mode requires an explicit isolated --publish-lock-dir "
                "(ambient /tmp and environment-variable fallbacks are forbidden)."
            )
        if not lock_dir.is_absolute():
            raise ChartOciError(f"rehearsal publish_lock_dir must be an absolute path, got {lock_dir}.")
        for root_label, protected_root in _PROTECTED_PRODUCTION_ROOTS:
            if _is_same_or_inside_path(lock_dir, protected_root):
                raise ChartOciError(
                    f"rehearsal publish_lock_dir {lock_dir} must not overlap {root_label} ({protected_root})."
                )
        if lock_dir.resolve(strict=False) == Path(tempfile.gettempdir()).resolve(strict=False):
            raise ChartOciError(
                f"rehearsal publish_lock_dir must be a dedicated isolated directory, never shared {lock_dir}."
            )
        base_dir = lock_dir
        lock_scope = "rehearsal_isolated_host_lock_root"

    if base_dir.is_symlink():
        raise ChartOciError(f"Publish lock directory must not be a symlink: {base_dir}")
    h_root = default_helm_root().resolve()
    if _is_same_or_inside_path(base_dir, h_root):
        raise ChartOciError(f"Publish lock directory must not reside inside chart source tree {h_root}.")

    if mode == "production":
        if not base_dir.exists():
            raise ChartOciError(
                f"Fixed production publish lock root {base_dir} does not exist; "
                "host-admin must pre-provision it as a non-symlink 0700 directory owned by the sole publisher."
            )
        for tmp_root in (Path(tempfile.gettempdir()), Path("/tmp"), Path("/var/tmp")):
            if _is_same_or_inside_path(base_dir, tmp_root):
                raise ChartOciError(
                    f"production publish lock root {base_dir} must not reside under temporary directory {tmp_root}."
                )
    else:
        base_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
        os.chmod(base_dir, 0o700)

    st_dir = os.lstat(base_dir)
    if (
        stat.S_ISLNK(st_dir.st_mode)
        or not stat.S_ISDIR(st_dir.st_mode)
        or st_dir.st_uid != os.geteuid()
        or stat.S_IMODE(st_dir.st_mode) != 0o700
    ):
        raise ChartOciError(
            f"Publish lock directory {base_dir} must be a non-symlink directory owned by UID "
            f"{os.geteuid()} with exact mode 0700."
        )

    coord_key = sha256_bytes(f"{full_repo}:{version}".encode("utf-8"))[:32]
    lock_path = base_dir / f"oci-chart-{coord_key}.lock"
    if lock_path.is_symlink():
        raise ChartOciError(f"Refusing symlink publish lock file: {lock_path}")
    cloexec = getattr(os, "O_CLOEXEC", 0)
    fd = os.open(lock_path, os.O_CREAT | os.O_RDWR | _NOFOLLOW_FLAG | cloexec, 0o600)
    try:
        st_dir_after = os.lstat(base_dir)
        if (st_dir_after.st_dev, st_dir_after.st_ino) != (st_dir.st_dev, st_dir.st_ino):
            raise ChartOciError(f"Publish lock directory {base_dir} changed identity during lock open.")
        st_file = os.fstat(fd)
        if not stat.S_ISREG(st_file.st_mode) or st_file.st_uid != os.geteuid():
            raise ChartOciError(f"Publish lock file {lock_path} failed regular-file/owner check.")
        os.fchmod(fd, 0o600)
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as exc:
            raise ChartTagConflictError(
                f"Concurrent chart publication already holds single-writer lock for {full_repo}:{version} "
                f"({lock_path}); wait for the active writer to finish and reconcile the coordinate."
            ) from exc
        os.ftruncate(fd, 0)
        os.write(fd, f"pid={os.getpid()} mode={mode} coord={full_repo}:{version}\n".encode("utf-8"))
        os.fsync(fd)
        yield base_dir, lock_path, lock_scope
    finally:
        try:
            fcntl.flock(fd, fcntl.LOCK_UN)
        finally:
            os.close(fd)


def push_audited_chart(
    package_path: Path,
    *,
    chart_key: str,
    registry: str,
    mode: str,
    helm_bin: Path | None = None,
    helm_sha256: str | None = None,
    expected_pinned_helm_path: Path | None = None,
    tool_root: Path | None = None,
    registry_config: Path | None = None,
    whitelist_path: Path | None = None,
    source_digests_path: Path | None = None,
    h4_manifest_path: Path | None = None,
    username: str | None = None,
    secret: str | None = None,
    allow_insecure_http: bool = False,
    trusted_auth_hosts: frozenset[str] | None = None,
    ca_bundle_path: Path | None = None,
    publish_lock_dir: Path | None = None,
) -> ChartPushResult:
    """Re-audits an existing `.tgz` verbatim, locks single-writer mutex, pushes via pinned Helm 3.20.2,
    and reconciles conflicts or uncertain responses via anonymous read-back against the exact coordinate (P2-2).
    """
    validate_mode(mode)
    if allow_insecure_http and mode == "production":
        raise ChartOciError("production mode forbids --allow-insecure-http.")

    wl_path = whitelist_path or default_whitelist_path()
    audited = audit_chart_package(
        package_path,
        chart_key=chart_key,
        whitelist_path=wl_path,
        source_digests_path=source_digests_path,
        h4_manifest_path=h4_manifest_path,
    )
    helm_info = verify_pinned_helm_binary(
        mode=mode,
        helm_bin=helm_bin,
        helm_sha256=helm_sha256,
        whitelist_path=wl_path,
        expected_pinned_helm_path=expected_pinned_helm_path,
        tool_root=tool_root,
    )
    push_base_oci, full_repo, chart_name = derive_chart_oci_coords(registry, chart_key, mode)
    reg_host, repo_path = _split_registry_and_repo(full_repo)
    oci_ref = f"oci://{full_repo}:{audited.version}"

    http_username = username
    http_secret = secret
    if http_secret is None and registry_config is not None:
        cfg_user, cfg_secret = _extract_explicit_registry_config_auth(registry_config, reg_host)
        if cfg_secret is not None:
            http_username = http_username or cfg_user
            http_secret = cfg_secret

    client = _ChartOciHttpClient(
        reg_host,
        allow_insecure_http=allow_insecure_http,
        username=http_username,
        secret=http_secret,
        trusted_auth_hosts=trusted_auth_hosts,
        ca_bundle_path=ca_bundle_path,
    )
    anon_client = _ChartOciHttpClient(
        reg_host,
        allow_insecure_http=allow_insecure_http,
        username=None,
        secret=None,
        trusted_auth_hosts=trusted_auth_hosts,
        ca_bundle_path=ca_bundle_path,
    )

    def _reconcile_after_uncertain_push(
        stage: str,
        reason: str,
        *,
        lock_root: Path,
        lock_path: Path,
        lock_scope: str,
    ) -> ChartPushResult:
        """Anonymous read-back reconciliation on push conflict or uncertain response (P2-2)."""
        reconcile_client = anon_client if mode == "production" else client
        try:
            remote_state = _verify_remote_chart_manifest_and_layer(
                reconcile_client,
                repo_path=repo_path,
                chart_key=chart_key,
                version=audited.version,
                expected_package_sha256=audited.package_sha256,
                whitelist_path=wl_path,
                source_digests_path=source_digests_path,
                h4_manifest_path=h4_manifest_path,
            )
        except ChartTagConflictError:
            raise
        except Exception as rec_exc:
            raise ChartPublicationAmbiguousError(
                f"{reason}; anonymous coordinate reconciliation also failed: {rec_exc}",
                chart_name=chart_name,
                version=audited.version,
                repository=full_repo,
                expected_package_sha256=audited.package_sha256,
                package_path=package_path.resolve(),
                stage=stage,
                reconciliation_status="readback_failed",
            ) from rec_exc
        if remote_state is None:
            raise ChartPublicationAmbiguousError(
                f"{reason}; read-back reconciliation confirmed {full_repo}:{audited.version} is currently absent (404).",
                chart_name=chart_name,
                version=audited.version,
                repository=full_repo,
                expected_package_sha256=audited.package_sha256,
                package_path=package_path.resolve(),
                stage=stage,
                reconciliation_status="remote_absent",
            )
        manifest_digest, _, _, remote_audited = remote_state
        return ChartPushResult(
            chart_key=chart_key,
            chart_name=chart_name,
            version=audited.version,
            oci_reference=oci_ref,
            oci_digest=manifest_digest,
            package_sha256=audited.package_sha256,
            already_published=True,
            member_count=len(remote_audited.members),
            reconciled_from_ambiguous=True,
            single_writer_lock_root=str(lock_root),
            single_writer_lock_path=str(lock_path),
            single_writer_lock_scope=lock_scope,
            post_push_anonymous_readback_verified=(mode == "production"),
        )

    with _acquire_chart_publish_lock(
        full_repo, audited.version, mode=mode, lock_dir=publish_lock_dir
    ) as (lock_root, lock_path, lock_scope):
        existing = _verify_remote_chart_manifest_and_layer(
            anon_client if mode == "production" else client,
            repo_path=repo_path,
            chart_key=chart_key,
            version=audited.version,
            expected_package_sha256=audited.package_sha256,
            whitelist_path=wl_path,
            source_digests_path=source_digests_path,
            h4_manifest_path=h4_manifest_path,
        )
        if existing is not None:
            manifest_digest, _, _, remote_audited = existing
            return ChartPushResult(
                chart_key=chart_key,
                chart_name=chart_name,
                version=audited.version,
                oci_reference=oci_ref,
                oci_digest=manifest_digest,
                package_sha256=audited.package_sha256,
                already_published=True,
                member_count=len(remote_audited.members),
                single_writer_lock_root=str(lock_root),
                single_writer_lock_path=str(lock_path),
                single_writer_lock_scope=lock_scope,
                post_push_anonymous_readback_verified=(mode == "production"),
            )

        private_work = Path(tempfile.mkdtemp(prefix=f"kodex-helm-push-{chart_key}-"))
        os.chmod(private_work, 0o700)
        try:
            env = _sanitized_helm_env(private_work, registry_config=registry_config)
            cmd = [helm_info["path"], "push", str(package_path.resolve()), push_base_oci]
            if registry_config is not None:
                cmd.extend(["--registry-config", str(registry_config.resolve())])
            if ca_bundle_path is not None:
                cmd.extend(["--ca-file", str(ca_bundle_path.resolve())])
            if allow_insecure_http:
                cmd.append("--plain-http")

            try:
                proc = subprocess.run(
                    cmd,
                    env=env,
                    stdin=subprocess.DEVNULL,
                    capture_output=True,
                    text=True,
                    timeout=180,
                    check=False,
                )
            except Exception as exc:
                return _reconcile_after_uncertain_push(
                    "helm-push",
                    f"helm push invocation failed with uncertain remote state: {exc}",
                    lock_root=lock_root,
                    lock_path=lock_path,
                    lock_scope=lock_scope,
                )

            combined = f"{proc.stdout}\n{proc.stderr}"
            if proc.returncode != 0:
                return _reconcile_after_uncertain_push(
                    "helm-push-nonzero",
                    f"helm push exited with rc={proc.returncode}: {combined.strip()}",
                    lock_root=lock_root,
                    lock_path=lock_path,
                    lock_scope=lock_scope,
                )

            digest_match = _HELM_PUSH_DIGEST_RE.search(combined)
            if not digest_match:
                return _reconcile_after_uncertain_push(
                    "helm-push-parse-digest",
                    f"helm push succeeded but omitted 'Digest: sha256:...' line: {combined.strip()}",
                    lock_root=lock_root,
                    lock_path=lock_path,
                    lock_scope=lock_scope,
                )
            pushed_digest = digest_match.group(1)

            readback_client = anon_client if mode == "production" else client
            verified = _verify_remote_chart_manifest_and_layer(
                readback_client,
                repo_path=repo_path,
                chart_key=chart_key,
                version=audited.version,
                expected_oci_digest=pushed_digest,
                expected_package_sha256=audited.package_sha256,
                whitelist_path=wl_path,
                source_digests_path=source_digests_path,
                h4_manifest_path=h4_manifest_path,
            )
            if verified is None:
                raise ChartPublicationAmbiguousError(
                    f"Post-push read-back returned 404 for {full_repo}:{audited.version}.",
                    chart_name=chart_name,
                    version=audited.version,
                    repository=full_repo,
                    expected_package_sha256=audited.package_sha256,
                    package_path=package_path.resolve(),
                    stage="post-push-readback",
                    reconciliation_status="remote_absent",
                )
            manifest_digest, _, _, remote_audited = verified
            return ChartPushResult(
                chart_key=chart_key,
                chart_name=chart_name,
                version=audited.version,
                oci_reference=oci_ref,
                oci_digest=manifest_digest,
                package_sha256=audited.package_sha256,
                already_published=False,
                member_count=len(remote_audited.members),
                single_writer_lock_root=str(lock_root),
                single_writer_lock_path=str(lock_path),
                single_writer_lock_scope=lock_scope,
                post_push_anonymous_readback_verified=(mode == "production"),
            )
        finally:
            shutil.rmtree(private_work, ignore_errors=True)


def verify_chart_readback(
    *,
    chart_key: str,
    version: str,
    registry: str,
    mode: str,
    expected_oci_digest: str | None = None,
    expected_package_sha256: str | None = None,
    whitelist_path: Path | None = None,
    source_digests_path: Path | None = None,
    h4_manifest_path: Path | None = None,
    allow_insecure_http: bool = False,
    trusted_auth_hosts: frozenset[str] | None = None,
    ca_bundle_path: Path | None = None,
) -> ChartReadbackResult:
    """Zero-credential anonymous OCI read-back verifying manifest digest, `.tgz` SHA-256, and members."""
    validate_semver(version, "chart version")
    if allow_insecure_http and mode == "production":
        raise ChartOciError("production mode forbids --allow-insecure-http.")
    wl_path = whitelist_path or default_whitelist_path()
    _, full_repo, chart_name = derive_chart_oci_coords(registry, chart_key, mode)
    reg_host, repo_path = _split_registry_and_repo(full_repo)
    oci_ref = f"oci://{full_repo}:{version}"

    # Strictly zero credentials (never sends user tokens or ambient registry config).
    anon_client = _ChartOciHttpClient(
        reg_host,
        allow_insecure_http=allow_insecure_http,
        username=None,
        secret=None,
        trusted_auth_hosts=trusted_auth_hosts,
        ca_bundle_path=ca_bundle_path,
    )
    verified = _verify_remote_chart_manifest_and_layer(
        anon_client,
        repo_path=repo_path,
        chart_key=chart_key,
        version=version,
        expected_oci_digest=expected_oci_digest,
        expected_package_sha256=expected_package_sha256,
        whitelist_path=wl_path,
        source_digests_path=source_digests_path,
        h4_manifest_path=h4_manifest_path,
    )
    if verified is None:
        raise ChartOciError(f"Anonymous read-back returned 404 for {oci_ref}.")
    manifest_digest, config_digest, layer_digest, audited = verified
    return ChartReadbackResult(
        chart_key=chart_key,
        chart_name=chart_name,
        version=version,
        oci_reference=oci_ref,
        oci_digest=manifest_digest,
        config_digest=config_digest,
        layer_digest=layer_digest,
        package_sha256=audited.package_sha256,
        package_size=audited.package_size,
        member_count=len(audited.members),
        anonymous=True,
    )


def _read_secret_file(path: Path) -> str:
    if path.is_symlink() or not path.is_file():
        raise HelmPackagingError(f"Credential file must be a regular non-symlink file: {path}")
    st = os.lstat(path)
    if st.st_mode & 0o077:
        raise HelmPackagingError(
            f"Credential file {path} must not be group/world accessible (mode={oct(st.st_mode & 0o777)})."
        )
    text = path.read_text(encoding="utf-8").strip()
    if not text:
        raise HelmPackagingError(f"Credential file {path} is empty.")
    return text


def _emit_json(payload: dict[str, Any], output_path: Path | None = None, canonical: bool = False) -> None:
    if canonical:
        raw = canonical_json_bytes(payload)
    else:
        raw = (
            json.dumps(payload, indent=2, sort_keys=True, ensure_ascii=False, allow_nan=False) + "\n"
        ).encode("utf-8")
    if output_path is not None:
        if output_path.is_symlink():
            raise HelmPackagingError(f"Refusing to write report to symlink: {output_path}")
        output_path.parent.mkdir(parents=True, exist_ok=True)
        fd = os.open(output_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "wb") as handle:
            handle.write(raw)
        os.chmod(output_path, 0o600)
    else:
        sys.stdout.buffer.write(raw)
        if not raw.endswith(b"\n"):
            sys.stdout.buffer.write(b"\n")


def _expand_chart_selection(raw_selection: str) -> list[str]:
    if raw_selection == "all":
        return list(CHART_KEYS)
    chosen: list[str] = []
    for token in raw_selection.split(","):
        key = token.strip()
        if key in CHART_KEY_BY_NAME:
            key = CHART_KEY_BY_NAME[key]
        if key not in CHART_NAME_BY_KEY:
            raise HelmPackagingError(
                f"Unknown chart selector {token!r}; expected infra, app, migrate, or all."
            )
        if key not in chosen:
            chosen.append(key)
    if not chosen:
        raise HelmPackagingError("At least one chart must be selected.")
    return chosen


def _resolve_single_chart(raw_value: str) -> str:
    val = raw_value.strip()
    if val in CHART_KEY_BY_NAME:
        return CHART_KEY_BY_NAME[val]
    if val in CHART_NAME_BY_KEY:
        return val
    raise HelmPackagingError(
        f"Expected a single chart name/key (infra, app, migrate), got {raw_value!r}."
    )


def _cmd_verify_sources(args: argparse.Namespace) -> int:
    selected = _expand_chart_selection(args.charts)
    results: dict[str, Any] = {}
    for key in selected:
        metadata, chart_bytes, staged_entries, _ = verify_chart_sources(
            key,
            helm_root=Path(args.helm_root) if args.helm_root else None,
            repo_root=Path(args.repo_root) if args.repo_root else None,
            whitelist_path=Path(args.whitelist) if args.whitelist else None,
            source_digests_path=Path(args.source_digests) if args.source_digests else None,
            h4_manifest_path=Path(args.h4_manifest) if args.h4_manifest else None,
        )
        results[key] = {
            "chartName": CHART_NAME_BY_KEY[key],
            "metadata": metadata.to_dict(),
            "chartFiles": [
                {"path": rel, "size": len(raw), "sha256": sha256_bytes(raw)}
                for rel, raw in sorted(chart_bytes.items())
            ],
            "stagedSources": [s.to_dict() for s in staged_entries],
        }
    _emit_json({"charts": results}, Path(args.report) if args.report else None, canonical=args.canonical)
    return 0


def _cmd_verify_helm(args: argparse.Namespace) -> int:
    info = verify_pinned_helm_binary(
        mode=args.mode,
        helm_bin=Path(args.helm_bin) if args.helm_bin is not None else None,
        helm_sha256=args.helm_sha256,
        whitelist_path=Path(args.whitelist) if args.whitelist else None,
    )
    _emit_json(info, Path(args.report) if args.report else None, canonical=args.canonical)
    return 0


def _cmd_package(args: argparse.Namespace) -> int:
    selected = _expand_chart_selection(args.charts)
    out_dir = Path(args.output_dir)
    packaged: dict[str, Any] = {}
    for key in selected:
        res = package_chart(
            key,
            output_dir=out_dir,
            mode=args.mode,
            helm_bin=Path(args.helm_bin) if args.helm_bin is not None else None,
            helm_sha256=args.helm_sha256,
            helm_root=Path(args.helm_root) if args.helm_root else None,
            repo_root=Path(args.repo_root) if args.repo_root else None,
            whitelist_path=Path(args.whitelist) if args.whitelist else None,
            source_digests_path=Path(args.source_digests) if args.source_digests else None,
            h4_manifest_path=Path(args.h4_manifest) if args.h4_manifest else None,
        )
        packaged[key] = res.to_dict()
    _emit_json({"packaged": packaged}, Path(args.report) if args.report else None, canonical=args.canonical)
    return 0


def _cmd_audit_package(args: argparse.Namespace) -> int:
    key = _resolve_single_chart(args.chart)
    audited = audit_chart_package(
        Path(args.package),
        chart_key=key,
        whitelist_path=Path(args.whitelist) if args.whitelist else None,
        source_digests_path=Path(args.source_digests) if args.source_digests else None,
        h4_manifest_path=Path(args.h4_manifest) if args.h4_manifest else None,
    )
    _emit_json(audited.to_dict(), Path(args.report) if args.report else None, canonical=args.canonical)
    return 0


def _cmd_push(args: argparse.Namespace) -> int:
    key = _resolve_single_chart(args.chart)
    if args.mode == "production" and args.publish_lock_dir is not None:
        raise ChartOciError(
            f"production mode forbids --publish-lock-dir (production uses fixed externally pre-provisioned "
            f"{PRODUCTION_PUBLISH_LOCK_DIR})."
        )
    secret: str | None = None
    if args.token_file:
        secret = _read_secret_file(Path(args.token_file))
    elif args.token_env:
        secret = os.environ.get(args.token_env)
        if not secret:
            raise HelmPackagingError(f"Environment variable {args.token_env!r} is unset or empty.")

    res = push_audited_chart(
        Path(args.package),
        chart_key=key,
        registry=args.registry,
        mode=args.mode,
        helm_bin=Path(args.helm_bin) if args.helm_bin is not None else None,
        helm_sha256=args.helm_sha256,
        registry_config=Path(args.registry_config) if args.registry_config else None,
        whitelist_path=Path(args.whitelist) if args.whitelist else None,
        source_digests_path=Path(args.source_digests) if args.source_digests else None,
        h4_manifest_path=Path(args.h4_manifest) if args.h4_manifest else None,
        username=args.username,
        secret=secret,
        allow_insecure_http=args.allow_insecure_http,
        trusted_auth_hosts=frozenset(args.trusted_auth_host) if args.trusted_auth_host else None,
        ca_bundle_path=Path(args.ca_bundle) if args.ca_bundle else None,
        publish_lock_dir=Path(args.publish_lock_dir) if args.publish_lock_dir else None,
    )
    _emit_json(res.to_dict(), Path(args.report) if args.report else None, canonical=args.canonical)
    return 0


def _cmd_verify_readback(args: argparse.Namespace) -> int:
    key = _resolve_single_chart(args.chart)
    res = verify_chart_readback(
        chart_key=key,
        version=args.version,
        registry=args.registry,
        mode=args.mode,
        expected_oci_digest=args.expected_oci_digest,
        expected_package_sha256=args.expected_package_sha256,
        whitelist_path=Path(args.whitelist) if args.whitelist else None,
        source_digests_path=Path(args.source_digests) if args.source_digests else None,
        h4_manifest_path=Path(args.h4_manifest) if args.h4_manifest else None,
        allow_insecure_http=args.allow_insecure_http,
        trusted_auth_hosts=frozenset(args.trusted_auth_host) if args.trusted_auth_host else None,
        ca_bundle_path=Path(args.ca_bundle) if args.ca_bundle else None,
    )
    _emit_json(res.to_dict(), Path(args.report) if args.report else None, canonical=args.canonical)
    return 0


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="package.py",
        description="H2.3 / H2.4 / H4 strict whitelist Helm 3.20.2 chart packager, auditor, and OCI publisher.",
    )
    sub = parser.add_subparsers(dest="command", required=True)

    def add_common_whitelist_args(p: argparse.ArgumentParser) -> None:
        p.add_argument("--whitelist", help="Override path to whitelist.json.")
        p.add_argument("--source-digests", help="Approved JSON lockfile overriding H2.3 observation SHA-256 digests.")
        p.add_argument("--h4-manifest", help="H4 finalized closed file manifest JSON for kodex-migrate.")
        p.add_argument("--report", help="Write JSON report to this path (mode 0600).")
        p.add_argument("--canonical", action="store_true", help="Emit H1.3 canonical JSON without trailing newline.")

    def add_helm_lock_args(p: argparse.ArgumentParser) -> None:
        p.add_argument(
            "--helm-bin",
            help=(
                "Assertion-only pinned Helm 3.20.2 path cross-checked against the mode lock "
                "(production: host-pinned path; rehearsal: requires verified external policy/bundle lock; "
                "PATH lookup and request-selected binaries are forbidden)."
            ),
        )
        p.add_argument("--helm-sha256", help="Official Helm 3.20.2 binary SHA-256 (required until locked in whitelist.json).")

    p_src = sub.add_parser("verify-sources", help="Read-only static audit of chart sources and H2.3 observation digests.")
    p_src.add_argument("--charts", default="infra,app", help="Comma-separated charts (infra,app,migrate) or 'all'.")
    p_src.add_argument("--helm-root", help="Path to deploy/helm/ root.")
    p_src.add_argument("--repo-root", help="Path to Kodex repository root.")
    add_common_whitelist_args(p_src)
    p_src.set_defaults(func=_cmd_verify_sources)

    p_helm = sub.add_parser("verify-helm", help="Verify pinned Helm 3.20.2 binary path, SHA-256, and version.")
    p_helm.add_argument("--mode", default="production", choices=sorted(_ALLOWED_MODES))
    add_helm_lock_args(p_helm)
    p_helm.add_argument("--whitelist", help="Override path to whitelist.json.")
    p_helm.add_argument("--report", help="Write JSON report to this path (mode 0600).")
    p_helm.add_argument("--canonical", action="store_true")
    p_helm.set_defaults(func=_cmd_verify_helm)

    p_pkg = sub.add_parser("package", help="Stage whitelisted files, package via Helm 3.20.2, and audit .tgz.")
    p_pkg.add_argument("--charts", required=True, help="Comma-separated charts (infra,app,migrate) or 'all'.")
    p_pkg.add_argument("--output-dir", required=True, help="Private output directory outside deploy/helm/.")
    p_pkg.add_argument("--mode", default="production", choices=sorted(_ALLOWED_MODES))
    p_pkg.add_argument("--helm-root", help="Path to deploy/helm/ root.")
    p_pkg.add_argument("--repo-root", help="Path to Kodex repository root.")
    add_helm_lock_args(p_pkg)
    add_common_whitelist_args(p_pkg)
    p_pkg.set_defaults(func=_cmd_package)

    p_audit = sub.add_parser("audit-package", help="Audit an existing .tgz chart archive against closed whitelists.")
    p_audit.add_argument("--chart", required=True, help="Chart selector: infra, app, or migrate.")
    p_audit.add_argument("--package", required=True, help="Path to existing .tgz chart archive.")
    add_common_whitelist_args(p_audit)
    p_audit.set_defaults(func=_cmd_audit_package)

    p_push = sub.add_parser("push", help="Re-audit existing .tgz verbatim and push to oci://<registry>/charts.")
    p_push.add_argument("--chart", required=True, help="Chart selector: infra, app, or migrate.")
    p_push.add_argument("--package", required=True, help="Path to pre-audited .tgz (never repacked).")
    p_push.add_argument("--registry", required=True, help="OCI registry prefix (production: ghcr.io/stream29).")
    p_push.add_argument("--mode", required=True, choices=sorted(_ALLOWED_MODES))
    p_push.add_argument("--registry-config", help="Explicit Helm registry auth JSON file for `helm push`.")
    p_push.add_argument("--username", help="Username for OCI Distribution pre-push/post-push check.")
    p_push.add_argument("--token-file", help="Mode 0600 file containing OCI token for pre/post-push HTTP check.")
    p_push.add_argument("--token-env", help="Env var name containing OCI token for pre/post-push HTTP check.")
    p_push.add_argument("--trusted-auth-host", action="append", help="Additional trusted OCI Bearer token host (rehearsal).")
    p_push.add_argument("--ca-bundle", help="Custom CA bundle path (rehearsal).")
    p_push.add_argument("--allow-insecure-http", action="store_true", help="Rehearsal-only plain HTTP registry.")
    p_push.add_argument(
        "--publish-lock-dir",
        help=(
            "Rehearsal-only isolated 0700 directory for single-writer OCI publish lockfiles "
            "(FORBIDDEN in production mode, which uses fixed externally pre-provisioned "
            "/var/lib/kodex-deploy/publish-locks)."
        ),
    )
    add_helm_lock_args(p_push)
    add_common_whitelist_args(p_push)
    p_push.set_defaults(func=_cmd_push)

    p_rb = sub.add_parser("verify-readback", help="Zero-credential anonymous OCI chart read-back and member audit.")
    p_rb.add_argument("--chart", required=True, help="Chart selector: infra, app, or migrate.")
    p_rb.add_argument("--version", required=True, help="Published chart SemVer version.")
    p_rb.add_argument("--registry", required=True, help="OCI registry prefix (production: ghcr.io/stream29).")
    p_rb.add_argument("--mode", required=True, choices=sorted(_ALLOWED_MODES))
    p_rb.add_argument("--expected-oci-digest", help="Expected remote OCI manifest digest (sha256:...).")
    p_rb.add_argument("--expected-package-sha256", help="Expected `.tgz` layer SHA-256 (64-hex).")
    p_rb.add_argument("--trusted-auth-host", action="append", help="Additional trusted OCI Bearer token host (rehearsal).")
    p_rb.add_argument("--ca-bundle", help="Custom CA bundle path (rehearsal).")
    p_rb.add_argument("--allow-insecure-http", action="store_true", help="Rehearsal-only plain HTTP registry.")
    add_common_whitelist_args(p_rb)
    p_rb.set_defaults(func=_cmd_verify_readback)

    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)
    try:
        return int(args.func(args))
    except ChartPublicationAmbiguousError as exc:
        sys.stderr.write(json.dumps(exc.to_reconciliation_record(), indent=2, sort_keys=True) + "\n")
        return 75
    except HelmPackagingError as exc:
        sys.stderr.write(f"ERROR: {exc}\n")
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
