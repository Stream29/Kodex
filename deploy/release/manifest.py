#!/usr/bin/env python3
"""H1.3 + HU39 §1 `kodex-release/v2` manifest builder, unified V/D validator, OSS normalizer, and OpenSSH CLI.

Provides stable Python & CLI interfaces consumed by H3 (`kodex_ops.py`, `kodex-deploy`):
- `ReleaseManifest` construction and strict closed-object validation aligned 1:1 with `release.schema.json`
  and HU39 §1: `Kodex/version.txt` is the sole unified product and business protocol version `V`
  (no independent `businessProtocol` input), and `release.postgresSchema` is structural-edge-chain `D`
  (never reading Kotlin integer constants and never guessing `D` from software ranges).
- Byte-strict `Kodex/version.txt` & `scripts/maintenance/to-*/edge.sql` structural chain resolution
  and promotion checks with sole `legacy33 -> 0.24.0` root edge and explicit H4 migration/data-action gating
  (no migration skips H4; same-D data actions cannot skip H4).
- Fail-closed signed-original verification for legacy integer `33` assets restricted strictly to
  `0.23.9` (adopt / prepare-l7 / first-roll-source), `0.23.10` (first-roll-target / maintenance /
  first-edge-source), and their corresponding isolated rehearsal counterparts (zero `0.23.2` cases,
  zero open version ranges).
- Canonical UTF-8 JSON encoding without trailing newline, float rejection, and external SHA-256 computation.
- OSS `objects` normalization (`normalize-oss`) producing `ossManifestSha256`.
- Fixed OpenSSH `ssh-keygen -Y` detached signing and verification for `release.json`, signed
  `legacy-33-whitelist.json` (`kodex-release-v2`), H3 `plan.json` (`kodex-operation-v3`), and
  H3 `recovery.json` (`kodex-operation-recovery-v3`), preserving S4 verify-only `kodex-evidence-v2` separation.
- Immutable archive directory path resolution (`<archive_root>/<version>/<buildId>/`).
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
from collections.abc import Sequence
from dataclasses import InitVar, dataclass
from pathlib import Path
from typing import Any

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
    from release._oci_types import (
        EXPECTED_JAVA_MAJOR,
        EXPECTED_PLATFORM,
        ImageDescriptorRecord,
        RuntimeDescriptorRecord,
        canonical_json_bytes,
        derive_repository,
        parse_strict_json,
        sha256_bytes,
        validate_build_id,
        validate_digest,
        validate_mode,
        validate_registry_prefix,
        validate_semver_version,
        validate_sha256_hex,
    )
    from release._openssh_sign import (
        LEGACY_33_WHITELIST_FILENAME,
        SignatureRecord,
        TrustRootPolicy,
        VerifiedSignature,
        sign_canonical_payload,
        verify_canonical_payload,
    )
    from release._oss_manifest import (
        NormalizedOssManifest,
        normalize_oss_receipt_bytes,
    )
else:
    from ._oci_types import (
        EXPECTED_JAVA_MAJOR,
        EXPECTED_PLATFORM,
        ImageDescriptorRecord,
        RuntimeDescriptorRecord,
        canonical_json_bytes,
        derive_repository,
        parse_strict_json,
        sha256_bytes,
        validate_build_id,
        validate_digest,
        validate_mode,
        validate_registry_prefix,
        validate_semver_version,
        validate_sha256_hex,
    )
    from ._openssh_sign import (
        LEGACY_33_WHITELIST_FILENAME,
        SignatureRecord,
        TrustRootPolicy,
        VerifiedSignature,
        sign_canonical_payload,
        verify_canonical_payload,
    )
    from ._oss_manifest import (
        NormalizedOssManifest,
        normalize_oss_receipt_bytes,
    )

RELEASE_MANIFEST_FORMAT: str = "kodex-release/v2"
OPERATION_PLAN_FORMAT: str = "kodex-operation/v3"
DEFAULT_RELEASE_ARCHIVE_ROOT: Path = Path("/Users/stream/kodex-cloud/ops/state/releases")
LEGACY_POSTGRES_SCHEMA_INT: int = 33
LEGACY_EDGE_SOURCE_TOKEN: str = "legacy33"
FIRST_CANONICAL_POSTGRES_SCHEMA: str = "0.24.0"
LEGACY_33_WHITELIST_FORMAT: str = "kodex-legacy-schema-33-whitelist/v1"
ALLOWED_LEGACY_33_VERSIONS: frozenset[str] = frozenset({"0.23.9", "0.23.10"})
ALLOWED_LEGACY_33_PURPOSES_BY_VERSION: dict[str, frozenset[str]] = {
    "0.23.9": frozenset({"adopt", "prepare-l7", "first-roll-source"}),
    "0.23.10": frozenset({"first-roll-target", "maintenance", "first-edge-source"}),
}
ALLOWED_LEGACY_33_PURPOSES: frozenset[str] = frozenset(
    purpose
    for purposes in ALLOWED_LEGACY_33_PURPOSES_BY_VERSION.values()
    for purpose in purposes
)
# Closed caseId -> (mode, purpose, exact_version). Zero 0.23.2 cases and zero open version ranges.
ALLOWED_LEGACY_33_CASES: dict[str, tuple[str, str, str]] = {
    "adopt-0.23.9": ("production", "adopt", "0.23.9"),
    "prepare-l7-0.23.9": ("production", "prepare-l7", "0.23.9"),
    "first-roll-source-0.23.9": ("production", "first-roll-source", "0.23.9"),
    "first-roll-target-0.23.10": ("production", "first-roll-target", "0.23.10"),
    "maintenance-0.23.10": ("production", "maintenance", "0.23.10"),
    "first-edge-source-0.23.10": ("production", "first-edge-source", "0.23.10"),
    "rehearsal-adopt-0.23.9": ("rehearsal", "adopt", "0.23.9"),
    "rehearsal-prepare-l7-0.23.9": ("rehearsal", "prepare-l7", "0.23.9"),
    "rehearsal-first-roll-source-0.23.9": ("rehearsal", "first-roll-source", "0.23.9"),
    "rehearsal-first-roll-target-0.23.10": ("rehearsal", "first-roll-target", "0.23.10"),
    "rehearsal-maintenance-0.23.10": ("rehearsal", "maintenance", "0.23.10"),
    "rehearsal-first-edge-source-0.23.10": ("rehearsal", "first-edge-source", "0.23.10"),
}
_INT32_MAX: int = 2_147_483_647
_EDGE_FILENAME: str = "edge.sql"
_EDGE_SOURCE_PREFIX_BYTES: bytes = b"\\set edge_source "
_EDGE_TARGET_PREFIX_BYTES: bytes = b"\\set edge_target "
_LEGACY33_BYTES: bytes = b"legacy33"

CHART_REPOSITORY_NAMES: dict[str, str] = {
    "infra": "kodex-infra",
    "app": "kodex-app",
    "migrate": "kodex-migrate",
}

_GIT_COMMIT_40_RE = re.compile(r"^[0-9a-f]{40}$")
_THREE_PART_VERSION_RE = re.compile(r"^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$", re.ASCII)
_CHART_SEMVER_RE = re.compile(
    r"^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)"
    r"(?:-[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?"
    r"(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?$"
)


class ReleaseManifestError(ValueError):
    """Raised when a `kodex-release/v2` manifest violates H1.3 schema or cross-field invariants."""


def release_schema_path() -> Path:
    """Returns the repository-local path to `release.schema.json`."""
    return Path(__file__).resolve().parent / "release.schema.json"


def validate_git_commit_40(value: str, label: str = "commit") -> str:
    if not isinstance(value, str) or not _GIT_COMMIT_40_RE.match(value):
        raise ReleaseManifestError(f"{label} must be full lowercase 40-hex git commit, got {value!r}.")
    return value


def validate_chart_semver(value: str, label: str = "chart.version") -> str:
    if not isinstance(value, str) or not _CHART_SEMVER_RE.match(value):
        raise ReleaseManifestError(f"{label} must be a valid SemVer string, got {value!r}.")
    return value


def _require_positive_int(value: Any, label: str) -> int:
    if type(value) is not int or value < 1:
        raise ReleaseManifestError(f"{label} must be a positive integer (booleans/floats forbidden), got {value!r}.")
    return value


def _reject_any_float(value: Any, label: str) -> None:
    if type(value) is float:
        raise ReleaseManifestError(f"{label} contains forbidden JSON floating-point value {value!r}.")
    if isinstance(value, dict):
        for key, item in value.items():
            _reject_any_float(item, f"{label}.{key}")
    elif isinstance(value, list):
        for idx, item in enumerate(value):
            _reject_any_float(item, f"{label}[{idx}]")


def parse_strict_three_part_version(value: Any, label: str = "version") -> tuple[int, int, int]:
    """Parses strict ASCII three-part Int32 version `X.Y.Z` (DBXYZ R4 §2, mirrors `GenerateKodexVersion.kt`)."""
    if type(value) is not str or not value or not value.isascii():
        raise ReleaseManifestError(f"{label} must be a strict ASCII X.Y.Z version string, got {value!r}.")
    match = _THREE_PART_VERSION_RE.match(value)
    if not match:
        raise ReleaseManifestError(
            f"{label} must match strict ASCII major.minor.patch without leading zeros or affixes, got {value!r}."
        )
    parts = tuple(int(group) for group in match.groups())
    for idx, part in enumerate(parts, start=1):
        if part < 0 or part > _INT32_MAX:
            raise ReleaseManifestError(f"{label} segment {idx} overflows Int32 (0..{_INT32_MAX}): {value!r}.")
    return (parts[0], parts[1], parts[2])


def parse_strict_version_file_bytes(
    raw: bytes,
    label: str = "version.txt",
    *,
    require_trailing_lf: bool = False,
    allow_single_trailing_lf: bool = True,
) -> tuple[str, tuple[int, int, int]]:
    """Parses raw version-file bytes strictly without trimming, BOM, CR, or extra newlines."""
    if not isinstance(raw, (bytes, bytearray)) or not raw:
        raise ReleaseManifestError(f"{label} must be non-empty bytes.")
    data = bytes(raw)
    if data.startswith(b"\xef\xbb\xbf") or b"\r" in data or b"\x00" in data:
        raise ReleaseManifestError(f"{label} contains forbidden BOM, CR, or NUL byte.")
    if require_trailing_lf:
        if not data.endswith(b"\n"):
            raise ReleaseManifestError(f"{label} must terminate with a single LF newline.")
        body = data[:-1]
    elif allow_single_trailing_lf and data.endswith(b"\n"):
        body = data[:-1]
    else:
        body = data
    if not body or b"\n" in body:
        raise ReleaseManifestError(f"{label} must contain a single strict ASCII X.Y.Z line.")
    try:
        text = body.decode("ascii")
    except UnicodeDecodeError as exc:
        raise ReleaseManifestError(f"{label} must be strict ASCII: {exc}") from exc
    return text, parse_strict_three_part_version(text, label)


def read_kodex_version_file(version_file: Path) -> tuple[str, tuple[int, int, int]]:
    """Reads `Kodex/version.txt` as the sole source of truth for application version A."""
    if version_file.is_symlink() or not version_file.is_file():
        raise ReleaseManifestError(f"version.txt must be a regular non-symlink file: {version_file}")
    return parse_strict_version_file_bytes(
        version_file.read_bytes(),
        label="version.txt",
        require_trailing_lf=False,
        allow_single_trailing_lf=True,
    )


def validate_postgres_schema_version(
    value: Any,
    *,
    application_version: str | None = None,
    allow_legacy_33: bool = False,
    label: str = "release.postgresSchema",
) -> str | int:
    """Validates `release.postgresSchema` under DBXYZ R4 §1-2, §5.

    Canonical releases require a strict ASCII three-part `X.Y.Z` string with `D <= A`.
    Legacy JSON integer `33` is rejected unless explicitly authorized via verified legacy-33 whitelist;
    all other integers, string `'33'`, `'legacy33'`, booleans, and floats are always forbidden.
    """
    if type(value) is str:
        schema_tuple = parse_strict_three_part_version(value, label)
        if application_version is not None:
            app_tuple = parse_strict_three_part_version(application_version, "release.version")
            if schema_tuple > app_tuple:
                raise ReleaseManifestError(
                    f"{label}={value!r} exceeds release.version={application_version!r} (D must be <= A)."
                )
        return value
    if type(value) is int:
        if value != LEGACY_POSTGRES_SCHEMA_INT:
            raise ReleaseManifestError(
                f"{label}={value!r} is forbidden; canonical releases require strict X.Y.Z string derived from "
                f"the structural edge chain, and only explicitly whitelisted legacy integer {LEGACY_POSTGRES_SCHEMA_INT} "
                f"is permitted for {sorted(ALLOWED_LEGACY_33_VERSIONS)}."
            )
        if not allow_legacy_33:
            raise ReleaseManifestError(
                f"{label}={LEGACY_POSTGRES_SCHEMA_INT} requires an explicit signed legacy-33 whitelist entry "
                "matching exact asset identity (never allowed by default or by software version range)."
            )
        if application_version is not None and application_version not in ALLOWED_LEGACY_33_VERSIONS:
            raise ReleaseManifestError(
                f"{label}={LEGACY_POSTGRES_SCHEMA_INT} is forbidden for release.version={application_version!r}; "
                f"legacy integer {LEGACY_POSTGRES_SCHEMA_INT} is strictly restricted to "
                f"{sorted(ALLOWED_LEGACY_33_VERSIONS)}."
            )
        return value
    raise ReleaseManifestError(
        f"{label} must be a canonical X.Y.Z string (or explicitly whitelisted legacy int {LEGACY_POSTGRES_SCHEMA_INT}), "
        f"got {value!r}."
    )


@dataclass(frozen=True)
class StructuralSchemaEdge:
    """One validated structural edge from `scripts/maintenance/to-X-Y-Z/edge.sql`."""

    dir_name: str
    source: str
    target: str
    edge_sha256: str

    def to_dict(self) -> dict[str, Any]:
        return {
            "dirName": self.dir_name,
            "source": self.source,
            "target": self.target,
            "edgeSha256": self.edge_sha256,
        }


@dataclass(frozen=True)
class ResolvedSchemaChain:
    """Validated DBXYZ R4 §2 structural edge chain resolving terminal D without reading Kotlin integers."""

    application_version: str
    postgres_schema: str
    direct_predecessor: str
    edges: tuple[StructuralSchemaEdge, ...]
    version_txt_sha256: str

    def to_dict(self) -> dict[str, Any]:
        return {
            "applicationVersion": self.application_version,
            "postgresSchema": self.postgres_schema,
            "directPredecessor": self.direct_predecessor,
            "versionTxtSha256": self.version_txt_sha256,
            "edges": [edge.to_dict() for edge in self.edges],
        }


def parse_strict_edge_sql_bytes(dir_name: str, raw: bytes) -> StructuralSchemaEdge:
    """Parses `scripts/maintenance/to-X-Y-Z/edge.sql` raw bytes 1:1 with `GenerateKodexPersistenceVersions.kt`."""
    label = f"scripts/maintenance/{dir_name}/{_EDGE_FILENAME}"
    if not isinstance(raw, (bytes, bytearray)) or not raw:
        raise ReleaseManifestError(f"{label} must not be empty.")
    data = bytes(raw)
    lf_positions: list[int] = []
    for idx, byte_val in enumerate(data):
        if byte_val == 0x0A:
            if len(lf_positions) >= 2:
                raise ReleaseManifestError(f"{label} must contain exactly two ASCII lines each terminated by LF.")
            lf_positions.append(idx)
        elif not (0x20 <= byte_val <= 0x7E):
            raise ReleaseManifestError(
                f"{label} contains illegal byte 0x{byte_val:02x} at index {idx}; "
                "expected strict ASCII without BOM, CR, tabs, or non-ASCII bytes."
            )
    if len(lf_positions) != 2 or lf_positions[1] != len(data) - 1:
        raise ReleaseManifestError(f"{label} must contain exactly two ASCII lines each terminated by LF.")

    line1 = data[: lf_positions[0]]
    line2 = data[lf_positions[0] + 1 : lf_positions[1]]
    if len(line1) <= len(_EDGE_SOURCE_PREFIX_BYTES) or not line1.startswith(_EDGE_SOURCE_PREFIX_BYTES):
        raise ReleaseManifestError(f"{label} line 1 must start with '\\set edge_source '.")
    if len(line2) <= len(_EDGE_TARGET_PREFIX_BYTES) or not line2.startswith(_EDGE_TARGET_PREFIX_BYTES):
        raise ReleaseManifestError(f"{label} line 2 must start with '\\set edge_target '.")

    source_bytes = line1[len(_EDGE_SOURCE_PREFIX_BYTES) :]
    if source_bytes == _LEGACY33_BYTES:
        source = LEGACY_EDGE_SOURCE_TOKEN
    else:
        source_text = source_bytes.decode("ascii")
        parse_strict_three_part_version(source_text, f"{label} edge_source")
        source = source_text

    target_bytes = line2[len(_EDGE_TARGET_PREFIX_BYTES) :]
    target_text = target_bytes.decode("ascii")
    target_tuple = parse_strict_three_part_version(target_text, f"{label} edge_target")
    if source == LEGACY_EDGE_SOURCE_TOKEN and target_text != FIRST_CANONICAL_POSTGRES_SCHEMA:
        raise ReleaseManifestError(
            f"{label}: {LEGACY_EDGE_SOURCE_TOKEN} root structural edge must target exact "
            f"{FIRST_CANONICAL_POSTGRES_SCHEMA!r}, got {target_text!r}."
        )
    expected_dir_name = f"to-{target_tuple[0]}-{target_tuple[1]}-{target_tuple[2]}"
    if dir_name != expected_dir_name:
        raise ReleaseManifestError(
            f"Structural edge directory {dir_name!r} does not match canonical edge_target {expected_dir_name!r} ({target_text})."
        )
    return StructuralSchemaEdge(
        dir_name=dir_name,
        source=source,
        target=target_text,
        edge_sha256=sha256_bytes(data),
    )


def resolve_postgres_schema_chain(
    kodex_repo_root: Path,
    *,
    expected_application_version: str | None = None,
) -> ResolvedSchemaChain:
    """Resolves A (`version.txt`) and terminal D (`scripts/maintenance/to-*/edge.sql`) strictly without Kotlin ints."""
    if kodex_repo_root.is_symlink() or not kodex_repo_root.is_dir():
        raise ReleaseManifestError(f"Kodex repository root must be an existing non-symlink directory: {kodex_repo_root}")
    version_file = kodex_repo_root / "version.txt"
    if version_file.is_symlink() or not version_file.is_file():
        raise ReleaseManifestError(f"version.txt must be a regular non-symlink file: {version_file}")
    version_bytes = version_file.read_bytes()
    app_version, app_tuple = parse_strict_version_file_bytes(
        version_bytes,
        label="version.txt",
        require_trailing_lf=False,
        allow_single_trailing_lf=True,
    )
    if expected_application_version is not None:
        parse_strict_three_part_version(expected_application_version, "expected_application_version")
        if app_version != expected_application_version:
            raise ReleaseManifestError(
                f"version.txt={app_version!r} does not match expected application version {expected_application_version!r}."
            )

    scripts_dir = kodex_repo_root / "scripts"
    if scripts_dir.is_symlink() or not scripts_dir.is_dir():
        raise ReleaseManifestError(f"scripts must be a regular non-symlink directory: {scripts_dir}")
    maintenance_dir = scripts_dir / "maintenance"
    if maintenance_dir.is_symlink() or not maintenance_dir.is_dir():
        raise ReleaseManifestError(f"scripts/maintenance must be a regular non-symlink directory: {maintenance_dir}")

    to_names = sorted(entry.name for entry in maintenance_dir.iterdir() if entry.name.startswith("to-"))
    if not to_names:
        raise ReleaseManifestError(
            "Structural edge chain under scripts/maintenance/to-* must not be empty "
            "(refusing to guess D from version.txt or Kotlin constants)."
        )

    parsed_edges: list[StructuralSchemaEdge] = []
    for dir_name in to_names:
        edge_dir = maintenance_dir / dir_name
        if edge_dir.is_symlink():
            raise ReleaseManifestError(f"Symlink is forbidden for structural edge entry: scripts/maintenance/{dir_name}")
        if not edge_dir.is_dir():
            raise ReleaseManifestError(f"scripts/maintenance/{dir_name} must be a regular directory.")
        edge_file = edge_dir / _EDGE_FILENAME
        if edge_file.is_symlink():
            raise ReleaseManifestError(
                f"Symlink is forbidden for structural edge file: scripts/maintenance/{dir_name}/{_EDGE_FILENAME}"
            )
        if not edge_file.is_file():
            raise ReleaseManifestError(
                f"Missing required structural edge file: scripts/maintenance/{dir_name}/{_EDGE_FILENAME}"
            )
        parsed_edges.append(parse_strict_edge_sql_bytes(dir_name, edge_file.read_bytes()))

    seen_targets: set[tuple[int, int, int]] = set()
    edge_by_source: dict[str, StructuralSchemaEdge] = {}
    root_edge: StructuralSchemaEdge | None = None
    for edge in parsed_edges:
        target_tuple = parse_strict_three_part_version(edge.target, f"{edge.dir_name}.edge_target")
        if target_tuple in seen_targets:
            raise ReleaseManifestError(f"Duplicate structural edge target {edge.target!r}.")
        seen_targets.add(target_tuple)
        if target_tuple > app_tuple:
            raise ReleaseManifestError(
                f"Structural edge {edge.dir_name} target {edge.target!r} exceeds application version {app_version!r}."
            )
        if edge.source == LEGACY_EDGE_SOURCE_TOKEN:
            if root_edge is not None:
                raise ReleaseManifestError(
                    f"Multiple legacy33 root structural edges found: {root_edge.dir_name!r} and {edge.dir_name!r}."
                )
            root_edge = edge
        else:
            source_tuple = parse_strict_three_part_version(edge.source, f"{edge.dir_name}.edge_source")
            if not (source_tuple < target_tuple):
                raise ReleaseManifestError(
                    f"Structural edge {edge.dir_name} must strictly increase ({edge.source} -> {edge.target})."
                )
        if edge.source in edge_by_source:
            raise ReleaseManifestError(
                f"Fork detected in structural edge chain at source {edge.source!r}: "
                f"{edge_by_source[edge.source].dir_name!r} and {edge.dir_name!r}."
            )
        edge_by_source[edge.source] = edge

    if root_edge is None:
        raise ReleaseManifestError("Structural edge chain must start with a single edge whose edge_source is 'legacy33'.")
    if root_edge.target != FIRST_CANONICAL_POSTGRES_SCHEMA:
        raise ReleaseManifestError(
            f"Root structural edge from {LEGACY_EDGE_SOURCE_TOKEN!r} must target exact "
            f"{FIRST_CANONICAL_POSTGRES_SCHEMA!r}, got {root_edge.target!r}."
        )

    ordered: list[StructuralSchemaEdge] = []
    visited_targets: set[tuple[int, int, int]] = set()
    cursor = LEGACY_EDGE_SOURCE_TOKEN
    while cursor in edge_by_source:
        nxt = edge_by_source[cursor]
        nxt_tuple = parse_strict_three_part_version(nxt.target, f"{nxt.dir_name}.edge_target")
        if nxt_tuple in visited_targets:
            raise ReleaseManifestError(f"Cycle detected in structural edge chain at {nxt.target!r}.")
        visited_targets.add(nxt_tuple)
        if ordered:
            prev_tuple = parse_strict_three_part_version(ordered[-1].target, f"{ordered[-1].dir_name}.edge_target")
            if not (prev_tuple < nxt_tuple):
                raise ReleaseManifestError(
                    f"Structural edge chain must strictly increase ({ordered[-1].target} -> {nxt.target})."
                )
        ordered.append(nxt)
        cursor = nxt.target

    if len(ordered) != len(parsed_edges):
        orphans = sorted(
            edge.dir_name
            for edge in parsed_edges
            if parse_strict_three_part_version(edge.target, f"{edge.dir_name}.edge_target") not in visited_targets
        )
        raise ReleaseManifestError(f"Disconnected or orphaned structural edge(s) outside legacy33 chain: {orphans}.")

    return ResolvedSchemaChain(
        application_version=app_version,
        postgres_schema=ordered[-1].target,
        direct_predecessor=ordered[-1].source,
        edges=tuple(ordered),
        version_txt_sha256=sha256_bytes(version_bytes),
    )


@dataclass(frozen=True)
class LegacySchema33WhitelistEntry:
    """Explicit signed legacy-asset entry authorizing `release.postgresSchema = 33` (HU39 §1).

    Restricted strictly to `0.23.9` (`adopt`, `prepare-l7`, `first-roll-source`), `0.23.10`
    (`first-roll-target`, `maintenance`, `first-edge-source`), and their corresponding isolated
    rehearsal counterparts; zero `0.23.2` special cases and zero open version ranges.
    """

    case_id: str
    mode: str
    purpose: str
    version: str
    product_commit: str
    build_kodex_commit: str
    cloud_jar_sha256: str
    admin_jar_sha256: str | None = None
    postgres_schema: int = LEGACY_POSTGRES_SCHEMA_INT

    def __post_init__(self) -> None:
        if type(self.case_id) is not str or self.case_id not in ALLOWED_LEGACY_33_CASES:
            raise ReleaseManifestError(
                f"legacy33 whitelist caseId must be one of {sorted(ALLOWED_LEGACY_33_CASES)}, got {self.case_id!r}."
            )
        expected_mode, expected_purpose, exact_version = ALLOWED_LEGACY_33_CASES[self.case_id]
        try:
            validate_mode(self.mode)
        except ValueError as exc:
            raise ReleaseManifestError(str(exc)) from exc
        if self.mode != expected_mode:
            raise ReleaseManifestError(
                f"legacy33 whitelist case {self.case_id!r} requires mode={expected_mode!r}, got {self.mode!r}."
            )
        if type(self.purpose) is not str or self.purpose != expected_purpose:
            raise ReleaseManifestError(
                f"legacy33 whitelist case {self.case_id!r} requires purpose={expected_purpose!r}, got {self.purpose!r}."
            )
        parse_strict_three_part_version(self.version, "legacy33.version")
        if self.version != exact_version or self.version not in ALLOWED_LEGACY_33_VERSIONS:
            raise ReleaseManifestError(
                f"legacy33 whitelist case {self.case_id!r} requires exact version {exact_version!r}, got {self.version!r}."
            )
        if self.purpose not in ALLOWED_LEGACY_33_PURPOSES_BY_VERSION[self.version]:
            raise ReleaseManifestError(
                f"legacy33 whitelist purpose {self.purpose!r} is not permitted for version {self.version!r}."
            )
        validate_git_commit_40(self.product_commit, "legacy33.productCommit")
        validate_git_commit_40(self.build_kodex_commit, "legacy33.buildKodexCommit")
        try:
            validate_sha256_hex(self.cloud_jar_sha256, "legacy33.cloudJarSha256")
            if self.admin_jar_sha256 is not None:
                validate_sha256_hex(self.admin_jar_sha256, "legacy33.adminJarSha256")
        except ValueError as exc:
            raise ReleaseManifestError(str(exc)) from exc
        if type(self.postgres_schema) is not int or self.postgres_schema != LEGACY_POSTGRES_SCHEMA_INT:
            raise ReleaseManifestError(
                f"legacy33 whitelist postgresSchema must be exact integer {LEGACY_POSTGRES_SCHEMA_INT}, "
                f"got {self.postgres_schema!r}."
            )

    def matches(
        self,
        mode: str,
        release: ReleaseIdentityRecord,
        images: ReleaseImagesRecord,
        *,
        expected_purpose: str,
    ) -> bool:
        if type(expected_purpose) is not str or expected_purpose not in ALLOWED_LEGACY_33_PURPOSES:
            raise ReleaseManifestError(
                f"LegacySchema33WhitelistEntry.matches requires explicit expected_purpose in "
                f"{sorted(ALLOWED_LEGACY_33_PURPOSES)}, got {expected_purpose!r}."
            )
        admin_sha = images.admin.jar_sha256 if images.admin is not None else None
        return (
            self.mode == mode
            and self.purpose == expected_purpose
            and self.version == release.version
            and self.product_commit == release.product_commit
            and self.build_kodex_commit == release.build_kodex_commit
            and self.cloud_jar_sha256 == images.cloud.jar_sha256
            and self.admin_jar_sha256 == admin_sha
            and type(release.postgres_schema) is int
            and release.postgres_schema == LEGACY_POSTGRES_SCHEMA_INT
        )

    def matches_role_asset(
        self,
        *,
        mode: str,
        purpose: str,
        role: str,
        version: str,
        product_commit: str,
        build_kodex_commit: str,
        jar_sha256: str,
    ) -> bool:
        if (
            self.mode != mode
            or self.purpose != purpose
            or self.version != version
            or self.product_commit != product_commit
            or self.build_kodex_commit != build_kodex_commit
        ):
            return False
        if role == "cloud":
            return self.cloud_jar_sha256 == jar_sha256
        if role == "admin":
            return self.admin_jar_sha256 == jar_sha256
        return False

    def to_dict(self) -> dict[str, Any]:
        return {
            "caseId": self.case_id,
            "mode": self.mode,
            "purpose": self.purpose,
            "version": self.version,
            "productCommit": self.product_commit,
            "buildKodexCommit": self.build_kodex_commit,
            "cloudJarSha256": self.cloud_jar_sha256,
            "adminJarSha256": self.admin_jar_sha256,
            "postgresSchema": self.postgres_schema,
        }

    @classmethod
    def from_dict(cls, raw: Any, label: str = "legacy33Entry") -> LegacySchema33WhitelistEntry:
        obj = _require_exact_keys(
            raw,
            {
                "caseId",
                "mode",
                "purpose",
                "version",
                "productCommit",
                "buildKodexCommit",
                "cloudJarSha256",
                "adminJarSha256",
                "postgresSchema",
            },
            label,
        )
        return cls(
            case_id=obj["caseId"],
            mode=obj["mode"],
            purpose=obj["purpose"],
            version=obj["version"],
            product_commit=obj["productCommit"],
            build_kodex_commit=obj["buildKodexCommit"],
            cloud_jar_sha256=obj["cloudJarSha256"],
            admin_jar_sha256=obj["adminJarSha256"],
            postgres_schema=obj["postgresSchema"],
        )


@dataclass(frozen=True)
class LegacySchema33Whitelist:
    """Strictly closed, signable legacy-33 whitelist document bound to a single mode."""

    mode: str
    entries: tuple[LegacySchema33WhitelistEntry, ...]
    format: str = LEGACY_33_WHITELIST_FORMAT

    def __post_init__(self) -> None:
        if self.format != LEGACY_33_WHITELIST_FORMAT:
            raise ReleaseManifestError(
                f"legacy-33 whitelist format must be {LEGACY_33_WHITELIST_FORMAT!r}, got {self.format!r}."
            )
        try:
            validate_mode(self.mode)
        except ValueError as exc:
            raise ReleaseManifestError(str(exc)) from exc
        if not self.entries:
            raise ReleaseManifestError("legacy-33 whitelist entries must not be empty.")
        seen: set[LegacySchema33WhitelistEntry] = set()
        for idx, entry in enumerate(self.entries):
            if not isinstance(entry, LegacySchema33WhitelistEntry):
                raise ReleaseManifestError(f"legacy33.entries[{idx}] must be LegacySchema33WhitelistEntry.")
            if entry.mode != self.mode:
                raise ReleaseManifestError(
                    f"legacy33.entries[{idx}] mode {entry.mode!r} conflicts with whitelist top-level mode {self.mode!r}."
                )
            if entry in seen:
                raise ReleaseManifestError(f"Duplicate legacy-33 whitelist entry at index {idx} ({entry.case_id}).")
            seen.add(entry)

    def to_dict(self) -> dict[str, Any]:
        return {
            "format": self.format,
            "mode": self.mode,
            "entries": [entry.to_dict() for entry in self.entries],
        }

    def canonical_bytes(self) -> bytes:
        return canonical_json_bytes(self.to_dict())

    def sha256(self) -> str:
        return sha256_bytes(self.canonical_bytes())

    @classmethod
    def from_dict(cls, raw: Any) -> LegacySchema33Whitelist:
        obj = _require_exact_keys(raw, {"format", "mode", "entries"}, "legacy-33 whitelist")
        if obj["format"] != LEGACY_33_WHITELIST_FORMAT:
            raise ReleaseManifestError(
                f"legacy-33 whitelist format must be {LEGACY_33_WHITELIST_FORMAT!r}, got {obj['format']!r}."
            )
        raw_entries = obj["entries"]
        if not isinstance(raw_entries, list) or not raw_entries:
            raise ReleaseManifestError("legacy-33 whitelist entries must be a non-empty list.")
        parsed_entries = tuple(
            LegacySchema33WhitelistEntry.from_dict(item, f"legacy33.entries[{idx}]")
            for idx, item in enumerate(raw_entries)
        )
        return cls(format=obj["format"], mode=obj["mode"], entries=parsed_entries)


def parse_legacy_33_whitelist_bytes(
    raw: bytes | str,
    *,
    require_canonical: bool = True,
) -> tuple[LegacySchema33Whitelist, bytes, str]:
    """Strictly parses raw `legacy-33-whitelist.json` bytes without trusting unsigned usage."""
    raw_bytes = raw.encode("utf-8") if isinstance(raw, str) else bytes(raw)
    if raw_bytes.startswith(b"\xef\xbb\xbf"):
        raise ReleaseManifestError("legacy-33 whitelist must not contain a UTF-8 BOM.")
    try:
        parsed = parse_strict_json(raw_bytes, "legacy-33 whitelist")
    except ValueError as exc:
        raise ReleaseManifestError(str(exc)) from exc
    _reject_any_float(parsed, "legacy-33 whitelist")
    whitelist = LegacySchema33Whitelist.from_dict(parsed)
    canonical = whitelist.canonical_bytes()
    if require_canonical and raw_bytes != canonical:
        raise ReleaseManifestError(
            "legacy-33-whitelist.json bytes are not in H1.3 canonical JSON form (sorted keys, compact separators, UTF-8, no trailing LF)."
        )
    return whitelist, canonical, sha256_bytes(canonical)


def write_canonical_legacy_33_whitelist_exclusive(
    whitelist: LegacySchema33Whitelist,
    output_path: Path,
) -> str:
    """Writes canonical `legacy-33-whitelist.json` exclusively (`O_EXCL`, `0600`)."""
    if output_path.name != LEGACY_33_WHITELIST_FILENAME:
        raise ReleaseManifestError(
            f"Expected legacy-33 whitelist filename {LEGACY_33_WHITELIST_FILENAME!r}, got {output_path.name!r}."
        )
    if output_path.is_symlink():
        raise ReleaseManifestError(f"Refusing symlink legacy-33 whitelist output path: {output_path}")
    if output_path.exists():
        raise ReleaseManifestError(f"Refusing to overwrite existing legacy-33 whitelist: {output_path}")
    output_path.parent.mkdir(parents=True, exist_ok=True)
    canonical = whitelist.canonical_bytes()
    fd = os.open(output_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "wb") as handle:
        handle.write(canonical)
    os.chmod(output_path, 0o600)
    return sha256_bytes(canonical)


def sign_legacy_33_whitelist(
    *,
    whitelist_path: Path,
    mode: str,
    identity_key_path: Path,
    ssh_keygen_bin: str = "ssh-keygen",
) -> SignatureRecord:
    """Validates canonical `legacy-33-whitelist.json` and signs under fixed `kodex-release-v2`."""
    if whitelist_path.is_symlink() or not whitelist_path.is_file():
        raise ReleaseManifestError(f"legacy-33 whitelist must be an existing regular non-symlink file: {whitelist_path}")
    if whitelist_path.name != LEGACY_33_WHITELIST_FILENAME:
        raise ReleaseManifestError(
            f"Expected filename {LEGACY_33_WHITELIST_FILENAME!r} for legacy-33 whitelist, got {whitelist_path.name!r}."
        )
    whitelist, canonical, _ = parse_legacy_33_whitelist_bytes(whitelist_path.read_bytes(), require_canonical=True)
    if whitelist.mode != mode:
        raise ReleaseManifestError(
            f"legacy-33 whitelist mode {whitelist.mode!r} does not match requested signing mode {mode!r}."
        )
    return sign_canonical_payload(
        kind="release",
        mode=mode,
        payload_path=whitelist_path,
        identity_key_path=identity_key_path,
        canonical_bytes=canonical,
        write_payload=False,
        ssh_keygen_bin=ssh_keygen_bin,
    )


def verify_legacy_33_whitelist_file(
    *,
    whitelist_path: Path,
    signature_path: Path,
    policy: TrustRootPolicy,
    ssh_keygen_bin: str = "ssh-keygen",
) -> tuple[LegacySchema33Whitelist, VerifiedSignature]:
    """Cryptographically verifies signed canonical `legacy-33-whitelist.json` against `policy` (fail-closed)."""
    if policy.kind != "release":
        raise ReleaseManifestError(
            f"verify_legacy_33_whitelist_file requires kind='release' policy, got {policy.kind!r}."
        )
    if whitelist_path.is_symlink() or not whitelist_path.is_file():
        raise ReleaseManifestError(f"legacy-33 whitelist must be a regular non-symlink file: {whitelist_path}")
    whitelist, canonical, _ = parse_legacy_33_whitelist_bytes(whitelist_path.read_bytes(), require_canonical=True)
    if whitelist.mode != policy.mode:
        raise ReleaseManifestError(
            f"legacy-33 whitelist mode {whitelist.mode!r} does not match trust-root policy mode {policy.mode!r}."
        )
    verified = verify_canonical_payload(
        policy=policy,
        canonical_bytes=canonical,
        signature_path=signature_path,
        ssh_keygen_bin=ssh_keygen_bin,
        payload_label=LEGACY_33_WHITELIST_FILENAME,
    )
    return whitelist, verified


def load_legacy_33_whitelist_file(
    path: Path,
    *,
    signature_path: Path,
    policy: TrustRootPolicy,
    ssh_keygen_bin: str = "ssh-keygen",
) -> tuple[LegacySchema33WhitelistEntry, ...]:
    """Loads legacy-33 whitelist entries strictly after verifying detached OpenSSH signature against `policy`."""
    whitelist, _ = verify_legacy_33_whitelist_file(
        whitelist_path=path,
        signature_path=signature_path,
        policy=policy,
        ssh_keygen_bin=ssh_keygen_bin,
    )
    return whitelist.entries


def _require_exact_keys(obj: Any, expected: set[str], label: str) -> dict[str, Any]:
    if not isinstance(obj, dict):
        raise ReleaseManifestError(f"{label} must be a JSON object, got {type(obj).__name__}.")
    actual = set(obj.keys())
    if actual != expected:
        missing = sorted(expected - actual)
        extra = sorted(actual - expected)
        raise ReleaseManifestError(
            f"{label} keys mismatch (strict closed object): missing={missing}, extra={extra}."
        )
    return obj


def derive_chart_reference(registry: str, chart_key: str, mode: str) -> str:
    """Derives fixed H2.4 OCI chart coordinate `oci://<registry>/charts/kodex-{infra|app|migrate}`."""
    clean_registry = validate_registry_prefix(registry, mode)
    if chart_key not in CHART_REPOSITORY_NAMES:
        raise ReleaseManifestError(
            f"chart_key must be one of {sorted(CHART_REPOSITORY_NAMES)}, got {chart_key!r}."
        )
    return f"oci://{clean_registry}/charts/{CHART_REPOSITORY_NAMES[chart_key]}"


@dataclass(frozen=True)
class ReleaseIdentityRecord:
    version: str
    product_commit: str
    build_kodex_commit: str
    build_id: str
    postgres_schema: str | int
    allow_legacy_33: InitVar[bool] = False

    def __post_init__(self, allow_legacy_33: bool) -> None:
        parse_strict_three_part_version(self.version, "release.version")
        validate_semver_version(self.version)
        validate_git_commit_40(self.product_commit, "release.productCommit")
        validate_git_commit_40(self.build_kodex_commit, "release.buildKodexCommit")
        validate_build_id(self.build_id)
        validate_postgres_schema_version(
            self.postgres_schema,
            application_version=self.version,
            allow_legacy_33=allow_legacy_33,
            label="release.postgresSchema",
        )

    def to_dict(self) -> dict[str, Any]:
        return {
            "version": self.version,
            "productCommit": self.product_commit,
            "buildKodexCommit": self.build_kodex_commit,
            "buildId": self.build_id,
            "postgresSchema": self.postgres_schema,
        }

    @classmethod
    def from_dict(cls, raw: Any, *, allow_legacy_33: bool = False) -> ReleaseIdentityRecord:
        obj = _require_exact_keys(
            raw,
            {"version", "productCommit", "buildKodexCommit", "buildId", "postgresSchema"},
            "release",
        )
        return cls(
            version=obj["version"],
            product_commit=obj["productCommit"],
            build_kodex_commit=obj["buildKodexCommit"],
            build_id=obj["buildId"],
            postgres_schema=obj["postgresSchema"],
            allow_legacy_33=allow_legacy_33,
        )


@dataclass(frozen=True)
class ChartDescriptorRecord:
    version: str
    oci_digest: str
    package_sha256: str

    def __post_init__(self) -> None:
        validate_chart_semver(self.version, "chart.version")
        validate_digest(self.oci_digest, "chart.ociDigest")
        validate_sha256_hex(self.package_sha256, "chart.packageSha256")

    def to_dict(self) -> dict[str, Any]:
        return {
            "version": self.version,
            "ociDigest": self.oci_digest,
            "packageSha256": self.package_sha256,
        }

    @classmethod
    def from_dict(cls, raw: Any, label: str) -> ChartDescriptorRecord:
        obj = _require_exact_keys(raw, {"version", "ociDigest", "packageSha256"}, label)
        return cls(
            version=obj["version"],
            oci_digest=obj["ociDigest"],
            package_sha256=obj["packageSha256"],
        )


@dataclass(frozen=True)
class ChartsRecord:
    infra: ChartDescriptorRecord
    app: ChartDescriptorRecord
    migrate: ChartDescriptorRecord

    def to_dict(self) -> dict[str, Any]:
        return {
            "infra": self.infra.to_dict(),
            "app": self.app.to_dict(),
            "migrate": self.migrate.to_dict(),
        }

    @classmethod
    def from_dict(cls, raw: Any) -> ChartsRecord:
        obj = _require_exact_keys(raw, {"infra", "app", "migrate"}, "charts")
        return cls(
            infra=ChartDescriptorRecord.from_dict(obj["infra"], "charts.infra"),
            app=ChartDescriptorRecord.from_dict(obj["app"], "charts.app"),
            migrate=ChartDescriptorRecord.from_dict(obj["migrate"], "charts.migrate"),
        )


@dataclass(frozen=True)
class ReleaseImagesRecord:
    cloud: ImageDescriptorRecord
    admin: ImageDescriptorRecord | None

    def to_dict(self) -> dict[str, Any]:
        return {
            "cloud": self.cloud.to_dict(),
            "admin": self.admin.to_dict() if self.admin is not None else None,
        }


@dataclass(frozen=True)
class ReleaseAssetsRecord:
    github_release_id: int
    oss_manifest_sha256: str

    def __post_init__(self) -> None:
        _require_positive_int(self.github_release_id, "assets.githubReleaseId")
        validate_sha256_hex(self.oss_manifest_sha256, "assets.ossManifestSha256")

    def to_dict(self) -> dict[str, Any]:
        return {
            "githubReleaseId": self.github_release_id,
            "ossManifestSha256": self.oss_manifest_sha256,
        }

    @classmethod
    def from_dict(cls, raw: Any) -> ReleaseAssetsRecord:
        obj = _require_exact_keys(raw, {"githubReleaseId", "ossManifestSha256"}, "assets")
        return cls(
            github_release_id=obj["githubReleaseId"],
            oss_manifest_sha256=obj["ossManifestSha256"],
        )


def _image_descriptor_from_dict(raw: Any, label: str) -> ImageDescriptorRecord:
    obj = _require_exact_keys(raw, {"repository", "digest", "childDigest", "configDigest", "jarSha256"}, label)
    try:
        return ImageDescriptorRecord(
            repository=obj["repository"],
            digest=obj["digest"],
            child_digest=obj["childDigest"],
            config_digest=obj["configDigest"],
            jar_sha256=obj["jarSha256"],
        )
    except ValueError as exc:
        raise ReleaseManifestError(f"{label}: {exc}") from exc


def _runtime_descriptor_from_dict(raw: Any) -> RuntimeDescriptorRecord:
    obj = _require_exact_keys(
        raw,
        {"platform", "java", "baseImageDigest", "dockerfileSha256", "passwdSha256", "groupSha256"},
        "runtime",
    )
    if obj["platform"] != EXPECTED_PLATFORM:
        raise ReleaseManifestError(f"runtime.platform must be {EXPECTED_PLATFORM!r}, got {obj['platform']!r}.")
    if type(obj["java"]) is not int or obj["java"] != EXPECTED_JAVA_MAJOR:
        raise ReleaseManifestError(f"runtime.java must be integer {EXPECTED_JAVA_MAJOR}, got {obj['java']!r}.")
    try:
        return RuntimeDescriptorRecord(
            platform=obj["platform"],
            java=obj["java"],
            base_image_digest=obj["baseImageDigest"],
            dockerfile_sha256=obj["dockerfileSha256"],
            passwd_sha256=obj["passwdSha256"],
            group_sha256=obj["groupSha256"],
        )
    except ValueError as exc:
        raise ReleaseManifestError(f"runtime: {exc}") from exc


@dataclass(frozen=True)
class ReleaseManifest:
    """Strictly validated `kodex-release/v2` target artifact manifest."""

    mode: str
    registry: str
    release: ReleaseIdentityRecord
    runtime: RuntimeDescriptorRecord
    images: ReleaseImagesRecord
    charts: ChartsRecord
    assets: ReleaseAssetsRecord | None
    format: str = RELEASE_MANIFEST_FORMAT
    legacy_33_whitelist: InitVar[tuple[LegacySchema33WhitelistEntry, ...] | None] = None
    legacy_33_purpose: InitVar[str | None] = None

    def __post_init__(
        self,
        legacy_33_whitelist: tuple[LegacySchema33WhitelistEntry, ...] | None,
        legacy_33_purpose: str | None,
    ) -> None:
        if self.format != RELEASE_MANIFEST_FORMAT:
            raise ReleaseManifestError(f"format must be {RELEASE_MANIFEST_FORMAT!r}, got {self.format!r}.")
        try:
            validate_mode(self.mode)
            validate_registry_prefix(self.registry, self.mode)
            expected_cloud_repo = derive_repository(self.registry, "cloud", self.mode)
            expected_admin_repo = derive_repository(self.registry, "admin", self.mode)
        except ValueError as exc:
            raise ReleaseManifestError(str(exc)) from exc

        if self.images.cloud.repository != expected_cloud_repo:
            raise ReleaseManifestError(
                f"images.cloud.repository must be {expected_cloud_repo!r}, got {self.images.cloud.repository!r}."
            )
        if self.images.admin is not None and self.images.admin.repository != expected_admin_repo:
            raise ReleaseManifestError(
                f"images.admin.repository must be {expected_admin_repo!r}, got {self.images.admin.repository!r}."
            )
        if self.mode == "production" and self.assets is None:
            raise ReleaseManifestError("production mode requires non-null assets ({githubReleaseId, ossManifestSha256}).")
        if type(self.release.postgres_schema) is int:
            if self.release.postgres_schema != LEGACY_POSTGRES_SCHEMA_INT:
                raise ReleaseManifestError(
                    f"release.postgresSchema={self.release.postgres_schema!r} is forbidden."
                )
            if self.release.version not in ALLOWED_LEGACY_33_VERSIONS:
                raise ReleaseManifestError(
                    f"Legacy integer release.postgresSchema={LEGACY_POSTGRES_SCHEMA_INT} is forbidden for "
                    f"version {self.release.version!r} (only {sorted(ALLOWED_LEGACY_33_VERSIONS)} permitted)."
                )
            if type(legacy_33_purpose) is not str or legacy_33_purpose not in ALLOWED_LEGACY_33_PURPOSES:
                raise ReleaseManifestError(
                    f"Legacy integer release.postgresSchema={LEGACY_POSTGRES_SCHEMA_INT} requires explicit "
                    f"legacy_33_purpose in {sorted(ALLOWED_LEGACY_33_PURPOSES)}, got {legacy_33_purpose!r}."
                )
            entries = tuple(legacy_33_whitelist) if legacy_33_whitelist else ()
            if not any(
                entry.matches(
                    self.mode,
                    self.release,
                    self.images,
                    expected_purpose=legacy_33_purpose,
                )
                for entry in entries
            ):
                raise ReleaseManifestError(
                    f"Legacy integer release.postgresSchema={LEGACY_POSTGRES_SCHEMA_INT} is rejected: "
                    "no explicit signed legacy-33 whitelist entry matches (mode, purpose, version, commits, JAR SHA-256)."
                )
        elif legacy_33_purpose is not None:
            raise ReleaseManifestError(
                f"legacy_33_purpose={legacy_33_purpose!r} is only permitted for legacy integer "
                f"{LEGACY_POSTGRES_SCHEMA_INT}, but release.postgresSchema={self.release.postgres_schema!r}."
            )

    def to_dict(self) -> dict[str, Any]:
        return {
            "format": self.format,
            "mode": self.mode,
            "registry": self.registry,
            "release": self.release.to_dict(),
            "runtime": self.runtime.to_dict(),
            "images": self.images.to_dict(),
            "charts": self.charts.to_dict(),
            "assets": self.assets.to_dict() if self.assets is not None else None,
        }

    def canonical_bytes(self) -> bytes:
        return canonical_json_bytes(self.to_dict())

    def sha256(self) -> str:
        return sha256_bytes(self.canonical_bytes())

    def chart_coordinates(self) -> dict[str, str]:
        return {
            key: derive_chart_reference(self.registry, key, self.mode)
            for key in ("infra", "app", "migrate")
        }

    @classmethod
    def from_dict(
        cls,
        raw: Any,
        *,
        legacy_33_whitelist: Sequence[LegacySchema33WhitelistEntry] | None = None,
        expected_legacy_33_purpose: str | None = None,
    ) -> ReleaseManifest:
        obj = _require_exact_keys(
            raw,
            {"format", "mode", "registry", "release", "runtime", "images", "charts", "assets"},
            "release.json",
        )
        if obj["format"] != RELEASE_MANIFEST_FORMAT:
            raise ReleaseManifestError(f"format must be {RELEASE_MANIFEST_FORMAT!r}, got {obj['format']!r}.")
        images_obj = _require_exact_keys(obj["images"], {"cloud", "admin"}, "images")
        cloud_img = _image_descriptor_from_dict(images_obj["cloud"], "images.cloud")
        admin_raw = images_obj["admin"]
        admin_img = None if admin_raw is None else _image_descriptor_from_dict(admin_raw, "images.admin")
        assets_raw = obj["assets"]
        assets_rec = None if assets_raw is None else ReleaseAssetsRecord.from_dict(assets_raw)
        whitelist_tuple = tuple(legacy_33_whitelist) if legacy_33_whitelist is not None else ()
        release_raw = _require_exact_keys(
            obj["release"],
            {"version", "productCommit", "buildKodexCommit", "buildId", "postgresSchema"},
            "release",
        )
        raw_schema = release_raw["postgresSchema"]
        allow_legacy_33 = (
            type(raw_schema) is int
            and raw_schema == LEGACY_POSTGRES_SCHEMA_INT
            and bool(whitelist_tuple)
            and expected_legacy_33_purpose is not None
        )

        return cls(
            format=obj["format"],
            mode=obj["mode"],
            registry=obj["registry"],
            release=ReleaseIdentityRecord.from_dict(release_raw, allow_legacy_33=allow_legacy_33),
            runtime=_runtime_descriptor_from_dict(obj["runtime"]),
            images=ReleaseImagesRecord(cloud=cloud_img, admin=admin_img),
            charts=ChartsRecord.from_dict(obj["charts"]),
            assets=assets_rec,
            legacy_33_whitelist=whitelist_tuple if whitelist_tuple else None,
            legacy_33_purpose=expected_legacy_33_purpose,
        )


def validate_release_manifest_bytes(
    raw: bytes | str,
    *,
    require_canonical: bool = True,
    legacy_33_whitelist: Sequence[LegacySchema33WhitelistEntry] | None = None,
    expected_legacy_33_purpose: str | None = None,
) -> tuple[ReleaseManifest, bytes, str]:
    """Pure format/schema parser for raw `release.json` bytes (NOT a formal release admission gate).

    Formal build, signing, and admission paths MUST use `sign_release_manifest` /
    `verify_signed_release_original` / `verify_release_manifest_binding`.
    """
    raw_bytes = raw.encode("utf-8") if isinstance(raw, str) else bytes(raw)
    if raw_bytes.startswith(b"\xef\xbb\xbf"):
        raise ReleaseManifestError("release.json must not contain a UTF-8 BOM.")
    try:
        parsed = parse_strict_json(raw_bytes, "release.json")
    except ValueError as exc:
        raise ReleaseManifestError(str(exc)) from exc
    _reject_any_float(parsed, "release.json")
    manifest = ReleaseManifest.from_dict(
        parsed,
        legacy_33_whitelist=legacy_33_whitelist,
        expected_legacy_33_purpose=expected_legacy_33_purpose,
    )
    canonical = manifest.canonical_bytes()
    if require_canonical and raw_bytes != canonical:
        raise ReleaseManifestError(
            "release.json bytes are not in H1.3 canonical JSON form (sorted keys, compact separators, UTF-8, no trailing LF)."
        )
    return manifest, canonical, sha256_bytes(canonical)


@dataclass(frozen=True)
class MigrationGateDecision:
    """Fail-closed H1/HU39 §1 decision governing whether H4 migration execution is required or forbidden."""

    source_schema: str | int
    target_schema: str | int
    has_data_action: bool
    run_h4: bool
    migration_kind: str  # "none" | "same-schema-data-action" | "structural-edge"

    def to_dict(self) -> dict[str, Any]:
        return {
            "sourceSchema": self.source_schema,
            "targetSchema": self.target_schema,
            "hasDataAction": self.has_data_action,
            "runH4": self.run_h4,
            "migrationKind": self.migration_kind,
        }


def evaluate_h4_migration_gate(
    *,
    source_schema: str | int,
    target_schema: str | int,
    has_data_action: bool,
    migration_steps: Sequence[Any] | None = None,
    schema_chain: ResolvedSchemaChain | None = None,
) -> MigrationGateDecision:
    """Evaluates HU39 §1 H4 execution gate: no migration skips H4; same-D data actions cannot skip H4; 33->0.24.0 only."""
    if type(has_data_action) is not bool:
        raise ReleaseManifestError(f"has_data_action must be bool, got {has_data_action!r}.")

    validate_postgres_schema_version(
        source_schema,
        allow_legacy_33=(type(source_schema) is int and source_schema == LEGACY_POSTGRES_SCHEMA_INT),
        label="source_schema",
    )
    validate_postgres_schema_version(
        target_schema,
        allow_legacy_33=(type(target_schema) is int and target_schema == LEGACY_POSTGRES_SCHEMA_INT),
        label="target_schema",
    )

    if source_schema == target_schema:
        if not has_data_action:
            if migration_steps is not None and len(migration_steps) > 0:
                raise ReleaseManifestError(
                    "No schema change and no data action: H4 migration must not run (migration_steps must be empty)."
                )
            return MigrationGateDecision(
                source_schema=source_schema,
                target_schema=target_schema,
                has_data_action=False,
                run_h4=False,
                migration_kind="none",
            )
        if migration_steps is not None and len(migration_steps) == 0:
            raise ReleaseManifestError(
                f"Same-schema data action on D={source_schema!r} requires H4 migration and cannot be skipped."
            )
        return MigrationGateDecision(
            source_schema=source_schema,
            target_schema=target_schema,
            has_data_action=True,
            run_h4=True,
            migration_kind="same-schema-data-action",
        )

    if type(target_schema) is int:
        raise ReleaseManifestError(
            f"Cannot migrate schema downward to legacy integer {target_schema!r} from {source_schema!r}."
        )
    target_tuple = parse_strict_three_part_version(target_schema, "target_schema")

    if source_schema == LEGACY_POSTGRES_SCHEMA_INT:
        if target_schema != FIRST_CANONICAL_POSTGRES_SCHEMA:
            raise ReleaseManifestError(
                f"Legacy integer {LEGACY_POSTGRES_SCHEMA_INT} structural edge must target exact "
                f"{FIRST_CANONICAL_POSTGRES_SCHEMA!r}, got {target_schema!r}."
            )
        if schema_chain is not None:
            if (
                not schema_chain.edges
                or schema_chain.edges[0].source != LEGACY_EDGE_SOURCE_TOKEN
                or schema_chain.edges[0].target != FIRST_CANONICAL_POSTGRES_SCHEMA
                or schema_chain.postgres_schema != FIRST_CANONICAL_POSTGRES_SCHEMA
            ):
                raise ReleaseManifestError(
                    f"schema_chain does not match the sole {LEGACY_EDGE_SOURCE_TOKEN} -> "
                    f"{FIRST_CANONICAL_POSTGRES_SCHEMA} structural edge."
                )
    else:
        assert type(source_schema) is str
        source_tuple = parse_strict_three_part_version(source_schema, "source_schema")
        if not (source_tuple < target_tuple):
            raise ReleaseManifestError(
                f"Structural schema transition must strictly increase: {source_schema!r} -> {target_schema!r}."
            )
        if schema_chain is not None:
            if schema_chain.postgres_schema != target_schema:
                raise ReleaseManifestError(
                    f"schema_chain terminal D={schema_chain.postgres_schema!r} != target_schema={target_schema!r}."
                )
            ordered_targets = [edge.target for edge in schema_chain.edges]
            if source_schema not in ordered_targets or target_schema not in ordered_targets:
                raise ReleaseManifestError(
                    f"Structural transition {source_schema!r} -> {target_schema!r} is absent from resolved schema_chain."
                )
            if ordered_targets.index(source_schema) >= ordered_targets.index(target_schema):
                raise ReleaseManifestError(
                    f"source_schema={source_schema!r} does not precede target_schema={target_schema!r} in schema_chain."
                )

    if migration_steps is not None and len(migration_steps) == 0:
        raise ReleaseManifestError(
            f"Structural schema transition {source_schema!r} -> {target_schema!r} requires H4 migration and cannot be skipped."
        )
    return MigrationGateDecision(
        source_schema=source_schema,
        target_schema=target_schema,
        has_data_action=has_data_action,
        run_h4=True,
        migration_kind="structural-edge",
    )


def validate_schema_chain_promotion(
    *,
    previous_release: ReleaseManifest,
    current_chain: ResolvedSchemaChain | None,
    schema_changed: bool,
    has_data_action: bool = False,
    previous_chain: ResolvedSchemaChain | None = None,
    current_application_version: str | None = None,
) -> MigrationGateDecision:
    """Validates HU39 §1 / DBXYZ R4 release chain promotion (f -> t) and returns the H4 migration gate decision."""
    if type(schema_changed) is not bool:
        raise ReleaseManifestError(f"schema_changed must be bool, got {schema_changed!r}.")
    if type(has_data_action) is not bool:
        raise ReleaseManifestError(f"has_data_action must be bool, got {has_data_action!r}.")

    prev_version = previous_release.release.version
    prev_app_tuple = parse_strict_three_part_version(prev_version, "previous_release.version")
    prev_schema = previous_release.release.postgres_schema

    if current_chain is None:
        if schema_changed:
            raise ReleaseManifestError("schema_changed=True requires a non-null resolved structural schema chain.")
        if prev_schema != LEGACY_POSTGRES_SCHEMA_INT:
            raise ReleaseManifestError(
                f"Canonical predecessor D={prev_schema!r} requires a resolved structural schema chain."
            )
        if current_application_version is None:
            raise ReleaseManifestError(
                "Legacy-33 non-schema-change promotion requires explicit current_application_version."
            )
        parse_strict_three_part_version(current_application_version, "current_application_version")
        if prev_version != "0.23.9" or current_application_version != "0.23.10":
            raise ReleaseManifestError(
                f"Legacy integer {LEGACY_POSTGRES_SCHEMA_INT} -> {LEGACY_POSTGRES_SCHEMA_INT} promotion is strictly "
                f"limited to 0.23.9 -> 0.23.10, got {prev_version!r} -> {current_application_version!r}."
            )
        return evaluate_h4_migration_gate(
            source_schema=LEGACY_POSTGRES_SCHEMA_INT,
            target_schema=LEGACY_POSTGRES_SCHEMA_INT,
            has_data_action=has_data_action,
        )

    if current_application_version is not None and current_application_version != current_chain.application_version:
        raise ReleaseManifestError(
            f"current_application_version={current_application_version!r} != "
            f"current_chain.application_version={current_chain.application_version!r}."
        )
    cur_app_tuple = parse_strict_three_part_version(current_chain.application_version, "current_chain.applicationVersion")
    if cur_app_tuple < prev_app_tuple:
        raise ReleaseManifestError(
            f"Release application version regressed: previous={prev_version!r} > "
            f"current={current_chain.application_version!r}."
        )

    if previous_chain is not None:
        if type(prev_schema) is not str or previous_chain.postgres_schema != prev_schema:
            raise ReleaseManifestError(
                f"previous_chain.postgres_schema={previous_chain.postgres_schema!r} "
                f"does not match previous_release.postgresSchema={prev_schema!r}."
            )
        if len(current_chain.edges) < len(previous_chain.edges):
            raise ReleaseManifestError(
                "Structural edge chain shrank across promotion (deleting prior published edges is forbidden)."
            )
        if current_chain.edges[: len(previous_chain.edges)] != previous_chain.edges:
            raise ReleaseManifestError(
                "Previously published structural edges were modified or reordered across promotion."
            )

    if not schema_changed:
        if type(prev_schema) is not str:
            raise ReleaseManifestError(
                f"Non-schema-change promotion cannot produce a canonical structural chain from legacy schema {prev_schema!r}."
            )
        if current_chain.postgres_schema != prev_schema:
            raise ReleaseManifestError(
                f"schema_changed=False requires postgresSchema to remain {prev_schema!r}, "
                f"but structural edge chain ends at {current_chain.postgres_schema!r}."
            )
        if previous_chain is not None and current_chain.edges != previous_chain.edges:
            raise ReleaseManifestError(
                "schema_changed=False forbids adding or modifying structural edges under scripts/maintenance/to-*."
            )
        return evaluate_h4_migration_gate(
            source_schema=prev_schema,
            target_schema=current_chain.postgres_schema,
            has_data_action=has_data_action,
            schema_chain=current_chain,
        )

    if current_chain.postgres_schema != current_chain.application_version:
        raise ReleaseManifestError(
            f"schema_changed=True requires terminal D == V ({current_chain.application_version!r}), "
            f"got D={current_chain.postgres_schema!r}."
        )
    if prev_schema == LEGACY_POSTGRES_SCHEMA_INT:
        if prev_version != "0.23.10":
            raise ReleaseManifestError(
                f"First structural edge from legacy integer {LEGACY_POSTGRES_SCHEMA_INT} requires predecessor "
                f"version '0.23.10', got {prev_version!r}."
            )
        if (
            current_chain.application_version != FIRST_CANONICAL_POSTGRES_SCHEMA
            or current_chain.postgres_schema != FIRST_CANONICAL_POSTGRES_SCHEMA
            or len(current_chain.edges) != 1
            or current_chain.direct_predecessor != LEGACY_EDGE_SOURCE_TOKEN
        ):
            raise ReleaseManifestError(
                f"First structural edge from legacy integer {LEGACY_POSTGRES_SCHEMA_INT} must be the sole "
                f"{LEGACY_EDGE_SOURCE_TOKEN} -> {FIRST_CANONICAL_POSTGRES_SCHEMA} edge."
            )
        return evaluate_h4_migration_gate(
            source_schema=LEGACY_POSTGRES_SCHEMA_INT,
            target_schema=FIRST_CANONICAL_POSTGRES_SCHEMA,
            has_data_action=has_data_action,
            schema_chain=current_chain,
        )

    if type(prev_schema) is not str:
        raise ReleaseManifestError(f"Unsupported previous_release.postgresSchema={prev_schema!r}.")
    prev_schema_tuple = parse_strict_three_part_version(prev_schema, "previous_release.postgresSchema")
    if not (prev_schema_tuple < cur_app_tuple):
        raise ReleaseManifestError(
            f"schema_changed=True requires Vt > Df ({current_chain.application_version!r} > {prev_schema!r})."
        )
    if current_chain.direct_predecessor != prev_schema:
        raise ReleaseManifestError(
            f"schema_changed=True requires new terminal edge source Df={prev_schema!r}, "
            f"got direct_predecessor={current_chain.direct_predecessor!r}."
        )
    if previous_chain is not None and len(current_chain.edges) != len(previous_chain.edges) + 1:
        raise ReleaseManifestError(
            f"schema_changed=True must append exactly one structural edge ({prev_schema} -> "
            f"{current_chain.application_version}); got {len(current_chain.edges) - len(previous_chain.edges)} added."
        )
    return evaluate_h4_migration_gate(
        source_schema=prev_schema,
        target_schema=current_chain.postgres_schema,
        has_data_action=has_data_action,
        schema_chain=current_chain,
    )


def verify_release_manifest_binding(
    *,
    manifest: ReleaseManifest,
    kodex_repo_root: Path,
    cloud_jar_path: Path,
    expected_mode: str,
    expected_version: str,
    expected_product_commit: str,
    expected_build_kodex_commit: str,
    admin_jar_path: Path | None = None,
    require_all_declared_jars: bool = True,
    forbid_aot_train: bool = True,
    legacy_33_whitelist: Sequence[LegacySchema33WhitelistEntry] | None = None,
    expected_legacy_33_purpose: str | None = None,
    oss_receipt_path: Path | None = None,
) -> dict[str, Any]:
    """Formal HU39 §1 binding verifier: mandates mode, V, both commits, Kodex repo chain, all declared role JARs, and signed PG33 purpose/whitelist."""
    if expected_mode is None:
        raise ReleaseManifestError("expected_mode is required for formal release binding verification.")
    try:
        validate_mode(expected_mode)
    except ValueError as exc:
        raise ReleaseManifestError(str(exc)) from exc
    if manifest.mode != expected_mode:
        raise ReleaseManifestError(
            f"release.json mode {manifest.mode!r} does not match expected mode {expected_mode!r}."
        )
    if expected_version is None:
        raise ReleaseManifestError("expected_version is required for formal release binding verification.")
    parse_strict_three_part_version(expected_version, "expected_version")
    if manifest.release.version != expected_version:
        raise ReleaseManifestError(
            f"release.version={manifest.release.version!r} != expected {expected_version!r}."
        )
    if expected_product_commit is None:
        raise ReleaseManifestError("expected_product_commit is required for formal release binding verification.")
    validate_git_commit_40(expected_product_commit, "expected_product_commit")
    if manifest.release.product_commit != expected_product_commit:
        raise ReleaseManifestError(
            f"release.productCommit={manifest.release.product_commit!r} != expected {expected_product_commit!r}."
        )
    if expected_build_kodex_commit is None:
        raise ReleaseManifestError("expected_build_kodex_commit is required for formal release binding verification.")
    validate_git_commit_40(expected_build_kodex_commit, "expected_build_kodex_commit")
    if manifest.release.build_kodex_commit != expected_build_kodex_commit:
        raise ReleaseManifestError(
            f"release.buildKodexCommit={manifest.release.build_kodex_commit!r} != expected {expected_build_kodex_commit!r}."
        )
    if kodex_repo_root is None:
        raise ReleaseManifestError("kodex_repo_root is required to verify Kodex/version.txt and sparse D chain.")
    if not require_all_declared_jars:
        raise ReleaseManifestError(
            "require_all_declared_jars=False is forbidden on formal release binding verification."
        )
    if cloud_jar_path is None:
        raise ReleaseManifestError("Missing required cloud_jar_path for complete per-role JAR verification.")
    if manifest.images.admin is not None and admin_jar_path is None:
        raise ReleaseManifestError(
            "Missing required admin_jar_path for declared images.admin role in release.json."
        )
    if admin_jar_path is not None and manifest.images.admin is None:
        raise ReleaseManifestError("admin_jar_path supplied, but release.json images.admin is null.")

    report: dict[str, Any] = {
        "mode": manifest.mode,
        "version": manifest.release.version,
        "productCommit": manifest.release.product_commit,
        "buildKodexCommit": manifest.release.build_kodex_commit,
        "postgresSchema": manifest.release.postgres_schema,
    }
    schema_val = manifest.release.postgres_schema
    if type(schema_val) is int:
        if type(expected_legacy_33_purpose) is not str or expected_legacy_33_purpose not in ALLOWED_LEGACY_33_PURPOSES:
            raise ReleaseManifestError(
                f"Legacy integer postgresSchema={schema_val} requires explicit expected_legacy_33_purpose in "
                f"{sorted(ALLOWED_LEGACY_33_PURPOSES)}, got {expected_legacy_33_purpose!r}."
            )
        entries = tuple(legacy_33_whitelist) if legacy_33_whitelist else ()
        matched_entries = [
            entry
            for entry in entries
            if entry.matches(
                manifest.mode,
                manifest.release,
                manifest.images,
                expected_purpose=expected_legacy_33_purpose,
            )
        ]
        if not matched_entries:
            raise ReleaseManifestError(
                f"Legacy integer postgresSchema={schema_val} rejected: no matching signed legacy-33 whitelist entry "
                f"for mode={manifest.mode!r}, purpose={expected_legacy_33_purpose!r}, "
                f"version={manifest.release.version!r}, commits and per-role JAR hashes."
            )
        report["legacy33MatchedCases"] = [
            {"caseId": entry.case_id, "purpose": entry.purpose}
            for entry in matched_entries
        ]
    elif expected_legacy_33_purpose is not None:
        raise ReleaseManifestError(
            f"expected_legacy_33_purpose={expected_legacy_33_purpose!r} is only valid for legacy integer "
            f"{LEGACY_POSTGRES_SCHEMA_INT}, but release.postgresSchema={schema_val!r}."
        )

    if type(schema_val) is str:
        chain = resolve_postgres_schema_chain(
            kodex_repo_root,
            expected_application_version=manifest.release.version,
        )
        if chain.postgres_schema != schema_val:
            raise ReleaseManifestError(
                f"release.postgresSchema={schema_val!r} does not match structural edge chain terminal "
                f"D={chain.postgres_schema!r}."
            )
        report["schemaChain"] = chain.to_dict()
    else:
        if kodex_repo_root.is_symlink() or not kodex_repo_root.is_dir():
            raise ReleaseManifestError(
                f"Kodex repository root must be an existing non-symlink directory: {kodex_repo_root}"
            )
        app_ver, _ = read_kodex_version_file(kodex_repo_root / "version.txt")
        if app_ver != manifest.release.version:
            raise ReleaseManifestError(
                f"Legacy-33 source version.txt={app_ver!r} != release.version={manifest.release.version!r}."
            )
        maintenance_dir = kodex_repo_root / "scripts" / "maintenance"
        if maintenance_dir.is_dir() and not maintenance_dir.is_symlink():
            to_entries = sorted(p.name for p in maintenance_dir.iterdir() if p.name.startswith("to-"))
            if to_entries:
                raise ReleaseManifestError(
                    f"Legacy-33 manifest contradicts canonical structural edge directories {to_entries} in source."
                )
        report["schemaChain"] = {"legacyWhitelistedInt": LEGACY_POSTGRES_SCHEMA_INT}

    # Lazy import preserves 4-file core loading in H3 `operation_plan.py` without `_oci_audit.py`.
    if __package__ in (None, ""):
        from release._oci_audit import OciAuditError, audit_production_fat_jar
    else:
        from ._oci_audit import OciAuditError, audit_production_fat_jar

    try:
        cloud_audit = audit_production_fat_jar(
            jar_path=cloud_jar_path,
            role="cloud",
            expected_version=manifest.release.version,
            expected_jar_sha256=manifest.images.cloud.jar_sha256,
            forbid_aot_train=forbid_aot_train,
            expected_postgres_schema=schema_val,
        )
    except (OciAuditError, ValueError) as exc:
        raise ReleaseManifestError(f"Cloud JAR verification failed: {exc}") from exc
    report["cloudJarVerified"] = {
        "jarSha256": cloud_audit.jar_sha256,
        "version": cloud_audit.version,
        "webRelease": cloud_audit.web_release,
        "postgresSchema": cloud_audit.postgres_schema,
    }

    if admin_jar_path is not None:
        assert manifest.images.admin is not None
        try:
            admin_audit = audit_production_fat_jar(
                jar_path=admin_jar_path,
                role="admin",
                expected_version=manifest.release.version,
                expected_jar_sha256=manifest.images.admin.jar_sha256,
                forbid_aot_train=forbid_aot_train,
                expected_postgres_schema=schema_val,
            )
        except (OciAuditError, ValueError) as exc:
            raise ReleaseManifestError(f"Admin JAR verification failed: {exc}") from exc
        report["adminJarVerified"] = {
            "jarSha256": admin_audit.jar_sha256,
            "version": admin_audit.version,
            "postgresSchema": admin_audit.postgres_schema,
        }

    if oss_receipt_path is not None:
        if manifest.assets is None:
            raise ReleaseManifestError("oss_receipt_path supplied, but release.json assets is null.")
        if oss_receipt_path.is_symlink() or not oss_receipt_path.is_file():
            raise ReleaseManifestError(f"OSS receipt must be a regular non-symlink file: {oss_receipt_path}")
        oss_norm = normalize_oss_receipt_bytes(
            oss_receipt_path.read_bytes(),
            expected_version=manifest.release.version,
        )
        if oss_norm.oss_manifest_sha256 != manifest.assets.oss_manifest_sha256:
            raise ReleaseManifestError(
                f"OSS receipt ossManifestSha256={oss_norm.oss_manifest_sha256} != "
                f"release.json assets.ossManifestSha256={manifest.assets.oss_manifest_sha256}."
            )
        report["ossReceiptVerified"] = {
            "objectCount": oss_norm.object_count,
            "ossManifestSha256": oss_norm.oss_manifest_sha256,
        }

    return report


def resolve_release_archive_dir(
    version: str,
    build_id: str,
    archive_root: Path = DEFAULT_RELEASE_ARCHIVE_ROOT,
) -> Path:
    """Computes `<archive_root>/<version>/<buildId>` with strict path validation."""
    parse_strict_three_part_version(version, "version")
    clean_version = validate_semver_version(version)
    clean_build_id = validate_build_id(build_id)
    return archive_root / clean_version / clean_build_id


def write_canonical_manifest_exclusive(manifest: ReleaseManifest, output_path: Path) -> str:
    """Writes canonical `release.json` without overwriting an existing archive file (`O_EXCL`, `0600`)."""
    if output_path.is_symlink():
        raise ReleaseManifestError(f"Refusing symlink manifest output path: {output_path}")
    if output_path.exists():
        raise ReleaseManifestError(f"Refusing to overwrite existing release manifest: {output_path}")
    output_path.parent.mkdir(parents=True, exist_ok=True)
    canonical = manifest.canonical_bytes()
    fd = os.open(output_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "wb") as handle:
        handle.write(canonical)
    os.chmod(output_path, 0o600)
    return sha256_bytes(canonical)


# H3-facing convenience wrappers binding fixed namespaces and principals.


def sign_release_manifest(
    *,
    manifest_path: Path,
    mode: str,
    identity_key_path: Path,
    expected_version: str,
    expected_product_commit: str,
    expected_build_kodex_commit: str,
    kodex_repo_root: Path,
    cloud_jar_path: Path,
    admin_jar_path: Path | None = None,
    forbid_aot_train: bool = True,
    oss_receipt_path: Path | None = None,
    ssh_keygen_bin: str = "ssh-keygen",
    legacy_33_whitelist: Sequence[LegacySchema33WhitelistEntry] | None = None,
    expected_legacy_33_purpose: str | None = None,
) -> SignatureRecord:
    """Validates full HU39 §1 artifact & sparse-chain bindings on immutable bytes and signs under fixed `kodex-release-v2`."""
    if manifest_path.is_symlink() or not manifest_path.is_file():
        raise ReleaseManifestError(f"release.json must be an existing regular non-symlink file: {manifest_path}")
    raw_bytes = manifest_path.read_bytes()
    manifest, canonical, _ = validate_release_manifest_bytes(
        raw_bytes,
        require_canonical=True,
        legacy_33_whitelist=legacy_33_whitelist,
        expected_legacy_33_purpose=expected_legacy_33_purpose,
    )
    if manifest.mode != mode:
        raise ReleaseManifestError(
            f"release.json mode {manifest.mode!r} does not match requested signing mode {mode!r}."
        )
    verify_release_manifest_binding(
        manifest=manifest,
        kodex_repo_root=kodex_repo_root,
        cloud_jar_path=cloud_jar_path,
        admin_jar_path=admin_jar_path,
        require_all_declared_jars=True,
        forbid_aot_train=forbid_aot_train,
        legacy_33_whitelist=legacy_33_whitelist,
        expected_legacy_33_purpose=expected_legacy_33_purpose,
        expected_mode=mode,
        expected_version=expected_version,
        expected_product_commit=expected_product_commit,
        expected_build_kodex_commit=expected_build_kodex_commit,
        oss_receipt_path=oss_receipt_path,
    )
    return sign_canonical_payload(
        kind="release",
        mode=mode,
        payload_path=manifest_path,
        identity_key_path=identity_key_path,
        canonical_bytes=canonical,
        write_payload=False,
        ssh_keygen_bin=ssh_keygen_bin,
    )


def verify_release_manifest(
    *,
    manifest_path: Path,
    signature_path: Path,
    policy: TrustRootPolicy,
    ssh_keygen_bin: str = "ssh-keygen",
    legacy_33_whitelist: Sequence[LegacySchema33WhitelistEntry] | None = None,
    legacy_33_whitelist_path: Path | None = None,
    legacy_33_whitelist_signature_path: Path | None = None,
    expected_legacy_33_purpose: str | None = None,
) -> tuple[ReleaseManifest, VerifiedSignature]:
    """Internal helper verifying `release.json` format & detached `.sig` on one immutable byte snapshot.

    NOT a standalone formal release admission gate; formal callers MUST call
    `verify_signed_release_original` to bind V, sparse D chain, both commits, and per-role JARs.
    """
    if policy.kind != "release":
        raise ReleaseManifestError(f"verify_release_manifest requires kind='release' policy, got {policy.kind!r}.")
    if manifest_path.is_symlink() or not manifest_path.is_file():
        raise ReleaseManifestError(f"release.json must be an existing regular non-symlink file: {manifest_path}")
    resolved_whitelist = legacy_33_whitelist
    if legacy_33_whitelist_path is not None or legacy_33_whitelist_signature_path is not None:
        if legacy_33_whitelist is not None:
            raise ReleaseManifestError(
                "Pass either pre-verified legacy_33_whitelist or (legacy_33_whitelist_path, legacy_33_whitelist_signature_path), not both."
            )
        if legacy_33_whitelist_path is None or legacy_33_whitelist_signature_path is None:
            raise ReleaseManifestError(
                "Both legacy_33_whitelist_path and legacy_33_whitelist_signature_path are required together."
            )
        resolved_whitelist = load_legacy_33_whitelist_file(
            legacy_33_whitelist_path,
            signature_path=legacy_33_whitelist_signature_path,
            policy=policy,
            ssh_keygen_bin=ssh_keygen_bin,
        )
    manifest, canonical, _ = validate_release_manifest_bytes(
        manifest_path.read_bytes(),
        require_canonical=True,
        legacy_33_whitelist=resolved_whitelist,
        expected_legacy_33_purpose=expected_legacy_33_purpose,
    )
    if manifest.mode != policy.mode:
        raise ReleaseManifestError(
            f"release.json mode {manifest.mode!r} does not match trust-root policy mode {policy.mode!r}."
        )
    verified = verify_canonical_payload(
        policy=policy,
        canonical_bytes=canonical,
        signature_path=signature_path,
        ssh_keygen_bin=ssh_keygen_bin,
        payload_label="release.json",
    )
    return manifest, verified


def verify_signed_release_original(
    *,
    manifest_path: Path,
    signature_path: Path,
    policy: TrustRootPolicy,
    expected_version: str,
    expected_product_commit: str,
    expected_build_kodex_commit: str,
    kodex_repo_root: Path,
    cloud_jar_path: Path,
    admin_jar_path: Path | None = None,
    ssh_keygen_bin: str = "ssh-keygen",
    legacy_33_whitelist: Sequence[LegacySchema33WhitelistEntry] | None = None,
    legacy_33_whitelist_path: Path | None = None,
    legacy_33_whitelist_signature_path: Path | None = None,
    expected_legacy_33_purpose: str | None = None,
    require_all_declared_jars: bool = True,
    forbid_aot_train: bool = True,
    oss_receipt_path: Path | None = None,
) -> tuple[ReleaseManifest, VerifiedSignature, dict[str, Any]]:
    """Formal HU39 §1 signed-original admission verifier (single immutable read; full V/D/commits/JARs/PG33 purpose binding)."""
    resolved_whitelist = legacy_33_whitelist
    if legacy_33_whitelist_path is not None or legacy_33_whitelist_signature_path is not None:
        if legacy_33_whitelist is not None:
            raise ReleaseManifestError(
                "Pass either pre-verified legacy_33_whitelist or (legacy_33_whitelist_path, legacy_33_whitelist_signature_path), not both."
            )
        if legacy_33_whitelist_path is None or legacy_33_whitelist_signature_path is None:
            raise ReleaseManifestError(
                "Both legacy_33_whitelist_path and legacy_33_whitelist_signature_path are required together."
            )
        resolved_whitelist = load_legacy_33_whitelist_file(
            legacy_33_whitelist_path,
            signature_path=legacy_33_whitelist_signature_path,
            policy=policy,
            ssh_keygen_bin=ssh_keygen_bin,
        )

    manifest, verified = verify_release_manifest(
        manifest_path=manifest_path,
        signature_path=signature_path,
        policy=policy,
        ssh_keygen_bin=ssh_keygen_bin,
        legacy_33_whitelist=resolved_whitelist,
        expected_legacy_33_purpose=expected_legacy_33_purpose,
    )
    binding = verify_release_manifest_binding(
        manifest=manifest,
        kodex_repo_root=kodex_repo_root,
        cloud_jar_path=cloud_jar_path,
        admin_jar_path=admin_jar_path,
        require_all_declared_jars=require_all_declared_jars,
        forbid_aot_train=forbid_aot_train,
        legacy_33_whitelist=resolved_whitelist,
        expected_legacy_33_purpose=expected_legacy_33_purpose,
        expected_mode=policy.mode,
        expected_version=expected_version,
        expected_product_commit=expected_product_commit,
        expected_build_kodex_commit=expected_build_kodex_commit,
        oss_receipt_path=oss_receipt_path,
    )
    return manifest, verified, binding


def sign_operation_plan(
    *,
    plan_path: Path,
    mode: str,
    identity_key_path: Path,
    ssh_keygen_bin: str = "ssh-keygen",
) -> SignatureRecord:
    """Signs canonical H3 `plan.json` under fixed `kodex-operation-v3` over one immutable byte snapshot."""
    if plan_path.is_symlink() or not plan_path.is_file():
        raise ReleaseManifestError(f"plan.json must be an existing regular non-symlink file: {plan_path}")
    raw = plan_path.read_bytes()
    if raw.startswith(b"\xef\xbb\xbf"):
        raise ReleaseManifestError("plan.json must not contain a UTF-8 BOM.")
    parsed = parse_strict_json(raw, "plan.json")
    _reject_any_float(parsed, "plan.json")
    if not isinstance(parsed, dict) or parsed.get("format") != OPERATION_PLAN_FORMAT:
        raise ReleaseManifestError(
            f"plan.json format must be {OPERATION_PLAN_FORMAT!r}, got {parsed.get('format') if isinstance(parsed, dict) else None!r}."
        )
    if parsed.get("mode") != mode:
        raise ReleaseManifestError(
            f"plan.json mode {parsed.get('mode')!r} != signing mode {mode!r}."
        )
    if canonical_json_bytes(parsed) != raw:
        raise ReleaseManifestError("plan.json bytes are not in H1.3 canonical UTF-8 JSON form (no trailing LF).")
    return sign_canonical_payload(
        kind="operation",
        mode=mode,
        payload_path=plan_path,
        identity_key_path=identity_key_path,
        canonical_bytes=raw,
        write_payload=False,
        ssh_keygen_bin=ssh_keygen_bin,
    )


def verify_operation_plan(
    *,
    plan_path: Path,
    signature_path: Path,
    policy: TrustRootPolicy,
    ssh_keygen_bin: str = "ssh-keygen",
) -> VerifiedSignature:
    """Verifies detached H3 `plan.json.sig` against fixed `kodex-operation-v3` `TrustRootPolicy`."""
    if policy.kind != "operation":
        raise ReleaseManifestError(f"verify_operation_plan requires kind='operation' policy, got {policy.kind!r}.")
    if plan_path.is_symlink() or not plan_path.is_file():
        raise ReleaseManifestError(f"plan.json must be an existing regular non-symlink file: {plan_path}")
    raw = plan_path.read_bytes()
    if raw.startswith(b"\xef\xbb\xbf"):
        raise ReleaseManifestError("plan.json must not contain a UTF-8 BOM.")
    parsed = parse_strict_json(raw, "plan.json")
    _reject_any_float(parsed, "plan.json")
    if not isinstance(parsed, dict) or parsed.get("format") != OPERATION_PLAN_FORMAT:
        raise ReleaseManifestError(
            f"plan.json format must be {OPERATION_PLAN_FORMAT!r}, got {parsed.get('format') if isinstance(parsed, dict) else None!r}."
        )
    if parsed.get("mode") != policy.mode:
        raise ReleaseManifestError(
            f"plan.json mode {parsed.get('mode')!r} != policy mode {policy.mode!r}."
        )
    if canonical_json_bytes(parsed) != raw:
        raise ReleaseManifestError("plan.json bytes are not in H1.3 canonical UTF-8 JSON form (no trailing LF).")
    return verify_canonical_payload(
        policy=policy,
        canonical_bytes=raw,
        signature_path=signature_path,
        ssh_keygen_bin=ssh_keygen_bin,
        payload_label="plan.json",
    )


def _emit_report(payload: dict[str, Any], output_path: Path | None = None) -> None:
    raw = (json.dumps(payload, indent=2, sort_keys=True, ensure_ascii=False, allow_nan=False) + "\n").encode("utf-8")
    if output_path is not None:
        if output_path.is_symlink():
            raise ReleaseManifestError(f"Refusing symlink report path: {output_path}")
        output_path.parent.mkdir(parents=True, exist_ok=True)
        fd = os.open(output_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "wb") as handle:
            handle.write(raw)
        os.chmod(output_path, 0o600)
    else:
        sys.stdout.buffer.write(raw)


def _policy_from_args(kind: str, mode: str, rehearsal_allowed_signers: str | None) -> TrustRootPolicy:
    if mode == "production":
        if rehearsal_allowed_signers is not None:
            raise ReleaseManifestError(
                "production mode forbids overriding the fixed /etc/kodex-deploy/allowed_signers trust root."
            )
        return TrustRootPolicy.production(kind)
    if not rehearsal_allowed_signers:
        raise ReleaseManifestError("rehearsal mode requires --rehearsal-allowed-signers.")
    return TrustRootPolicy.rehearsal(kind, Path(rehearsal_allowed_signers))


def _load_signed_legacy_33_whitelist_from_args(
    args: argparse.Namespace,
    *,
    mode_hint: str | None = None,
) -> tuple[LegacySchema33WhitelistEntry, ...] | None:
    wl_raw: str | None = getattr(args, "legacy_33_whitelist", None)
    sig_raw: str | None = getattr(args, "legacy_33_whitelist_signature", None)
    if wl_raw is None and sig_raw is None:
        return None
    if wl_raw is None or sig_raw is None:
        raise ReleaseManifestError(
            "Signed legacy-33 verification requires both --legacy-33-whitelist and --legacy-33-whitelist-signature."
        )
    wl_path = Path(wl_raw)
    if wl_path.is_symlink() or not wl_path.is_file():
        raise ReleaseManifestError(f"legacy-33 whitelist must be a regular non-symlink file: {wl_path}")
    parsed_wl, _, _ = parse_legacy_33_whitelist_bytes(wl_path.read_bytes(), require_canonical=True)
    effective_mode = mode_hint if mode_hint is not None else parsed_wl.mode
    if parsed_wl.mode != effective_mode:
        raise ReleaseManifestError(
            f"legacy-33 whitelist mode {parsed_wl.mode!r} != expected mode {effective_mode!r}."
        )
    policy = _policy_from_args("release", effective_mode, getattr(args, "rehearsal_allowed_signers", None))
    return load_legacy_33_whitelist_file(
        wl_path,
        signature_path=Path(sig_raw),
        policy=policy,
        ssh_keygen_bin=getattr(args, "ssh_keygen_bin", "ssh-keygen"),
    )


def _cmd_normalize_oss(args: argparse.Namespace) -> int:
    src = Path(args.input)
    if src.is_symlink() or not src.is_file():
        raise ReleaseManifestError(f"OSS receipt input must be a regular non-symlink file: {src}")
    result: NormalizedOssManifest = normalize_oss_receipt_bytes(
        src.read_bytes(),
        expected_version=args.expected_version,
        expected_object_count=args.expected_object_count,
    )
    _emit_report(result.to_dict(), Path(args.report) if args.report else None)
    return 0


def _cmd_build(args: argparse.Namespace) -> int:
    src = Path(args.input)
    if src.is_symlink() or not src.is_file():
        raise ReleaseManifestError(f"Manifest input JSON must be a regular non-symlink file: {src}")
    whitelist = _load_signed_legacy_33_whitelist_from_args(args)
    manifest, _, sha = validate_release_manifest_bytes(
        src.read_bytes(),
        require_canonical=False,
        legacy_33_whitelist=whitelist,
        expected_legacy_33_purpose=args.legacy_33_purpose,
    )
    binding = verify_release_manifest_binding(
        manifest=manifest,
        kodex_repo_root=Path(args.kodex_repo),
        cloud_jar_path=Path(args.cloud_jar),
        admin_jar_path=Path(args.admin_jar) if args.admin_jar else None,
        require_all_declared_jars=True,
        forbid_aot_train=not bool(args.allow_legacy_0239_aot_train),
        legacy_33_whitelist=whitelist,
        expected_legacy_33_purpose=args.legacy_33_purpose,
        expected_mode=manifest.mode,
        expected_version=args.expected_version,
        expected_product_commit=args.expected_product_commit,
        expected_build_kodex_commit=args.expected_build_kodex_commit,
        oss_receipt_path=Path(args.oss_receipt) if args.oss_receipt else None,
    )
    output_path = Path(args.output)
    written_sha = write_canonical_manifest_exclusive(manifest, output_path)
    if written_sha != sha:
        raise ReleaseManifestError("Written release.json SHA-256 did not match validated canonical digest.")
    _emit_report(
        {
            "manifestPath": str(output_path),
            "manifestSha256": written_sha,
            "format": manifest.format,
            "mode": manifest.mode,
            "version": manifest.release.version,
            "buildId": manifest.release.build_id,
            "postgresSchema": manifest.release.postgres_schema,
            "binding": binding,
        },
        Path(args.report) if args.report else None,
    )
    return 0


def _cmd_validate(args: argparse.Namespace) -> int:
    target = Path(args.manifest)
    if target.is_symlink() or not target.is_file():
        raise ReleaseManifestError(f"release.json must be a regular non-symlink file: {target}")
    whitelist = _load_signed_legacy_33_whitelist_from_args(args)
    manifest, _, sha = validate_release_manifest_bytes(
        target.read_bytes(),
        require_canonical=not args.allow_non_canonical,
        legacy_33_whitelist=whitelist,
        expected_legacy_33_purpose=args.legacy_33_purpose,
    )
    binding: dict[str, Any] | None = None
    if args.kodex_repo or args.cloud_jar or args.expected_version or args.expected_product_commit or args.expected_build_kodex_commit:
        if not (args.kodex_repo and args.cloud_jar and args.expected_version and args.expected_product_commit and args.expected_build_kodex_commit):
            raise ReleaseManifestError(
                "Partial binding arguments supplied to validate; provide --kodex-repo, --cloud-jar, "
                "--expected-version, --expected-product-commit, and --expected-build-kodex-commit together."
            )
        binding = verify_release_manifest_binding(
            manifest=manifest,
            kodex_repo_root=Path(args.kodex_repo),
            cloud_jar_path=Path(args.cloud_jar),
            admin_jar_path=Path(args.admin_jar) if args.admin_jar else None,
            require_all_declared_jars=True,
            forbid_aot_train=not bool(args.allow_legacy_0239_aot_train),
            legacy_33_whitelist=whitelist,
            expected_legacy_33_purpose=args.legacy_33_purpose,
            expected_mode=manifest.mode,
            expected_version=args.expected_version,
            expected_product_commit=args.expected_product_commit,
            expected_build_kodex_commit=args.expected_build_kodex_commit,
            oss_receipt_path=Path(args.oss_receipt) if args.oss_receipt else None,
        )
    _emit_report(
        {
            "valid": True,
            "formalReleaseAdmission": False,
            "manifestPath": str(target),
            "manifestSha256": sha,
            "mode": manifest.mode,
            "registry": manifest.registry,
            "version": manifest.release.version,
            "buildId": manifest.release.build_id,
            "postgresSchema": manifest.release.postgres_schema,
            "chartCoordinates": manifest.chart_coordinates(),
            "binding": binding,
        },
        Path(args.report) if args.report else None,
    )
    return 0


def _cmd_resolve_schema_chain(args: argparse.Namespace) -> int:
    chain = resolve_postgres_schema_chain(
        Path(args.kodex_repo),
        expected_application_version=args.expected_version,
    )
    _emit_report(chain.to_dict(), Path(args.report) if args.report else None)
    return 0


def _parse_cli_schema_token(raw: str, label: str) -> str | int:
    if raw == str(LEGACY_POSTGRES_SCHEMA_INT):
        return LEGACY_POSTGRES_SCHEMA_INT
    parse_strict_three_part_version(raw, label)
    return raw


def _cmd_check_migration_gate(args: argparse.Namespace) -> int:
    source_schema = _parse_cli_schema_token(args.source_schema, "source_schema")
    target_schema = _parse_cli_schema_token(args.target_schema, "target_schema")
    chain = (
        resolve_postgres_schema_chain(Path(args.kodex_repo), expected_application_version=args.expected_version)
        if args.kodex_repo
        else None
    )
    decision = evaluate_h4_migration_gate(
        source_schema=source_schema,
        target_schema=target_schema,
        has_data_action=bool(args.has_data_action),
        schema_chain=chain,
    )
    _emit_report(decision.to_dict(), Path(args.report) if args.report else None)
    return 0


def _cmd_sign_legacy_33_whitelist(args: argparse.Namespace) -> int:
    rec = sign_legacy_33_whitelist(
        whitelist_path=Path(args.whitelist),
        mode=args.mode,
        identity_key_path=Path(args.identity),
        ssh_keygen_bin=args.ssh_keygen_bin,
    )
    _emit_report(rec.to_dict(), Path(args.report) if args.report else None)
    return 0


def _cmd_verify_legacy_33_whitelist(args: argparse.Namespace) -> int:
    policy = _policy_from_args("release", args.mode, args.rehearsal_allowed_signers)
    whitelist, verified = verify_legacy_33_whitelist_file(
        whitelist_path=Path(args.whitelist),
        signature_path=Path(args.signature),
        policy=policy,
        ssh_keygen_bin=args.ssh_keygen_bin,
    )
    payload = verified.to_dict()
    payload["format"] = whitelist.format
    payload["entryCount"] = len(whitelist.entries)
    payload["cases"] = [entry.case_id for entry in whitelist.entries]
    _emit_report(payload, Path(args.report) if args.report else None)
    return 0


def _cmd_sign_release(args: argparse.Namespace) -> int:
    whitelist = _load_signed_legacy_33_whitelist_from_args(args, mode_hint=args.mode)
    rec = sign_release_manifest(
        manifest_path=Path(args.manifest),
        mode=args.mode,
        identity_key_path=Path(args.identity),
        expected_version=args.expected_version,
        expected_product_commit=args.expected_product_commit,
        expected_build_kodex_commit=args.expected_build_kodex_commit,
        kodex_repo_root=Path(args.kodex_repo),
        cloud_jar_path=Path(args.cloud_jar),
        admin_jar_path=Path(args.admin_jar) if args.admin_jar else None,
        forbid_aot_train=not bool(args.allow_legacy_0239_aot_train),
        oss_receipt_path=Path(args.oss_receipt) if args.oss_receipt else None,
        ssh_keygen_bin=args.ssh_keygen_bin,
        legacy_33_whitelist=whitelist,
        expected_legacy_33_purpose=args.legacy_33_purpose,
    )
    _emit_report(rec.to_dict(), Path(args.report) if args.report else None)
    return 0


def _cmd_verify_release(args: argparse.Namespace) -> int:
    policy = _policy_from_args("release", args.mode, args.rehearsal_allowed_signers)
    manifest, verified, binding = verify_signed_release_original(
        manifest_path=Path(args.manifest),
        signature_path=Path(args.signature),
        policy=policy,
        expected_version=args.expected_version,
        expected_product_commit=args.expected_product_commit,
        expected_build_kodex_commit=args.expected_build_kodex_commit,
        kodex_repo_root=Path(args.kodex_repo),
        cloud_jar_path=Path(args.cloud_jar),
        admin_jar_path=Path(args.admin_jar) if args.admin_jar else None,
        ssh_keygen_bin=args.ssh_keygen_bin,
        legacy_33_whitelist_path=Path(args.legacy_33_whitelist) if args.legacy_33_whitelist else None,
        legacy_33_whitelist_signature_path=(
            Path(args.legacy_33_whitelist_signature) if args.legacy_33_whitelist_signature else None
        ),
        expected_legacy_33_purpose=args.legacy_33_purpose,
        require_all_declared_jars=True,
        forbid_aot_train=not bool(args.allow_legacy_0239_aot_train),
        oss_receipt_path=Path(args.oss_receipt) if args.oss_receipt else None,
    )
    payload = verified.to_dict()
    payload["version"] = manifest.release.version
    payload["buildId"] = manifest.release.build_id
    payload["postgresSchema"] = manifest.release.postgres_schema
    payload["binding"] = binding
    _emit_report(payload, Path(args.report) if args.report else None)
    return 0


def _cmd_sign_plan(args: argparse.Namespace) -> int:
    rec = sign_operation_plan(
        plan_path=Path(args.plan),
        mode=args.mode,
        identity_key_path=Path(args.identity),
        ssh_keygen_bin=args.ssh_keygen_bin,
    )
    _emit_report(rec.to_dict(), Path(args.report) if args.report else None)
    return 0


def _cmd_verify_plan(args: argparse.Namespace) -> int:
    policy = _policy_from_args("operation", args.mode, args.rehearsal_allowed_signers)
    verified = verify_operation_plan(
        plan_path=Path(args.plan),
        signature_path=Path(args.signature),
        policy=policy,
        ssh_keygen_bin=args.ssh_keygen_bin,
    )
    _emit_report(verified.to_dict(), Path(args.report) if args.report else None)
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="manifest.py",
        description="Kodex H1.3 release.json validator, OSS normalizer, and OpenSSH ssh-keygen -Y client.",
    )
    sub = parser.add_subparsers(dest="command", required=True)

    p_oss = sub.add_parser("normalize-oss", help="Normalize OSS objects receipt and compute ossManifestSha256.")
    p_oss.add_argument("--input", required=True)
    p_oss.add_argument("--expected-version")
    p_oss.add_argument("--expected-object-count", type=int)
    p_oss.add_argument("--report")
    p_oss.set_defaults(func=_cmd_normalize_oss)

    p_build = sub.add_parser("build", help="Validate full HU39 §1 bindings and write canonical release.json exclusively.")
    p_build.add_argument("--input", required=True)
    p_build.add_argument("--output", required=True)
    p_build.add_argument("--kodex-repo", required=True)
    p_build.add_argument("--expected-version", required=True)
    p_build.add_argument("--expected-product-commit", required=True)
    p_build.add_argument("--expected-build-kodex-commit", required=True)
    p_build.add_argument("--cloud-jar", required=True)
    p_build.add_argument("--admin-jar")
    p_build.add_argument("--allow-legacy-0239-aot-train", action="store_true")
    p_build.add_argument("--oss-receipt")
    p_build.add_argument("--legacy-33-whitelist")
    p_build.add_argument("--legacy-33-whitelist-signature")
    p_build.add_argument("--legacy-33-purpose", choices=sorted(ALLOWED_LEGACY_33_PURPOSES))
    p_build.add_argument("--rehearsal-allowed-signers")
    p_build.add_argument("--ssh-keygen-bin", default="ssh-keygen")
    p_build.add_argument("--report")
    p_build.set_defaults(func=_cmd_build)

    p_val = sub.add_parser("validate", help="Format/diagnostic validation of release.json (non-admission; formal sign-off uses verify-release).")
    p_val.add_argument("--manifest", required=True)
    p_val.add_argument("--allow-non-canonical", action="store_true")
    p_val.add_argument("--kodex-repo")
    p_val.add_argument("--expected-version")
    p_val.add_argument("--expected-product-commit")
    p_val.add_argument("--expected-build-kodex-commit")
    p_val.add_argument("--cloud-jar")
    p_val.add_argument("--admin-jar")
    p_val.add_argument("--allow-legacy-0239-aot-train", action="store_true")
    p_val.add_argument("--oss-receipt")
    p_val.add_argument("--legacy-33-whitelist")
    p_val.add_argument("--legacy-33-whitelist-signature")
    p_val.add_argument("--legacy-33-purpose", choices=sorted(ALLOWED_LEGACY_33_PURPOSES))
    p_val.add_argument("--rehearsal-allowed-signers")
    p_val.add_argument("--ssh-keygen-bin", default="ssh-keygen")
    p_val.add_argument("--report")
    p_val.set_defaults(func=_cmd_validate)

    p_chain = sub.add_parser(
        "resolve-schema-chain",
        help="Resolve V from version.txt and terminal D from scripts/maintenance/to-*/edge.sql.",
    )
    p_chain.add_argument("--kodex-repo", required=True)
    p_chain.add_argument("--expected-version")
    p_chain.add_argument("--report")
    p_chain.set_defaults(func=_cmd_resolve_schema_chain)

    p_gate = sub.add_parser(
        "check-migration-gate",
        help="Evaluate HU39 §1 H4 migration/data-action gate (no migration skips H4; same-D data action runs H4; 33->0.24.0 only).",
    )
    p_gate.add_argument("--source-schema", required=True)
    p_gate.add_argument("--target-schema", required=True)
    p_gate.add_argument("--has-data-action", action="store_true")
    p_gate.add_argument("--kodex-repo")
    p_gate.add_argument("--expected-version")
    p_gate.add_argument("--report")
    p_gate.set_defaults(func=_cmd_check_migration_gate)

    p_swl = sub.add_parser(
        "sign-legacy-33-whitelist",
        help="Sign canonical legacy-33-whitelist.json with fixed namespace kodex-release-v2.",
    )
    p_swl.add_argument("--whitelist", required=True)
    p_swl.add_argument("--mode", choices=("production", "rehearsal"), required=True)
    p_swl.add_argument("--identity", required=True)
    p_swl.add_argument("--ssh-keygen-bin", default="ssh-keygen")
    p_swl.add_argument("--report")
    p_swl.set_defaults(func=_cmd_sign_legacy_33_whitelist)

    p_vwl = sub.add_parser(
        "verify-legacy-33-whitelist",
        help="Verify legacy-33-whitelist.json.sig against fixed trust-root policy.",
    )
    p_vwl.add_argument("--whitelist", required=True)
    p_vwl.add_argument("--signature", required=True)
    p_vwl.add_argument("--mode", choices=("production", "rehearsal"), required=True)
    p_vwl.add_argument("--rehearsal-allowed-signers")
    p_vwl.add_argument("--ssh-keygen-bin", default="ssh-keygen")
    p_vwl.add_argument("--report")
    p_vwl.set_defaults(func=_cmd_verify_legacy_33_whitelist)

    p_sr = sub.add_parser("sign-release", help="Verify full HU39 §1 artifact/chain bindings and sign canonical release.json under fixed namespace kodex-release-v2.")
    p_sr.add_argument("--manifest", required=True)
    p_sr.add_argument("--mode", choices=("production", "rehearsal"), required=True)
    p_sr.add_argument("--identity", required=True)
    p_sr.add_argument("--expected-version", required=True)
    p_sr.add_argument("--expected-product-commit", required=True)
    p_sr.add_argument("--expected-build-kodex-commit", required=True)
    p_sr.add_argument("--kodex-repo", required=True)
    p_sr.add_argument("--cloud-jar", required=True)
    p_sr.add_argument("--admin-jar")
    p_sr.add_argument("--allow-legacy-0239-aot-train", action="store_true")
    p_sr.add_argument("--oss-receipt")
    p_sr.add_argument("--ssh-keygen-bin", default="ssh-keygen")
    p_sr.add_argument("--legacy-33-whitelist")
    p_sr.add_argument("--legacy-33-whitelist-signature")
    p_sr.add_argument("--legacy-33-purpose", choices=sorted(ALLOWED_LEGACY_33_PURPOSES))
    p_sr.add_argument("--rehearsal-allowed-signers")
    p_sr.add_argument("--report")
    p_sr.set_defaults(func=_cmd_sign_release)

    p_vr = sub.add_parser(
        "verify-release",
        help="Formal admission verification of signed release.json original (signature, mode, V, sparse D chain, commits, all declared JARs, PG33 purpose/whitelist).",
    )
    p_vr.add_argument("--manifest", required=True)
    p_vr.add_argument("--signature", required=True)
    p_vr.add_argument("--mode", choices=("production", "rehearsal"), required=True)
    p_vr.add_argument("--expected-version", required=True)
    p_vr.add_argument("--expected-product-commit", required=True)
    p_vr.add_argument("--expected-build-kodex-commit", required=True)
    p_vr.add_argument("--kodex-repo", required=True)
    p_vr.add_argument("--cloud-jar", required=True)
    p_vr.add_argument("--admin-jar")
    p_vr.add_argument("--rehearsal-allowed-signers")
    p_vr.add_argument("--ssh-keygen-bin", default="ssh-keygen")
    p_vr.add_argument("--legacy-33-whitelist")
    p_vr.add_argument("--legacy-33-whitelist-signature")
    p_vr.add_argument("--legacy-33-purpose", choices=sorted(ALLOWED_LEGACY_33_PURPOSES))
    p_vr.add_argument("--allow-legacy-0239-aot-train", action="store_true")
    p_vr.add_argument("--oss-receipt")
    p_vr.add_argument("--report")
    p_vr.set_defaults(func=_cmd_verify_release)

    p_sp = sub.add_parser("sign-plan", help="Sign canonical H3 plan.json with fixed namespace kodex-operation-v3.")
    p_sp.add_argument("--plan", required=True)
    p_sp.add_argument("--mode", choices=("production", "rehearsal"), required=True)
    p_sp.add_argument("--identity", required=True)
    p_sp.add_argument("--ssh-keygen-bin", default="ssh-keygen")
    p_sp.add_argument("--report")
    p_sp.set_defaults(func=_cmd_sign_plan)

    p_vp = sub.add_parser("verify-plan", help="Verify H3 plan.json.sig against fixed trust-root policy.")
    p_vp.add_argument("--plan", required=True)
    p_vp.add_argument("--signature", required=True)
    p_vp.add_argument("--mode", choices=("production", "rehearsal"), required=True)
    p_vp.add_argument("--rehearsal-allowed-signers")
    p_vp.add_argument("--ssh-keygen-bin", default="ssh-keygen")
    p_vp.add_argument("--report")
    p_vp.set_defaults(func=_cmd_verify_plan)

    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    return int(args.func(args))


if __name__ == "__main__":
    raise SystemExit(main())
