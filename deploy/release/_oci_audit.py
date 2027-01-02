"""Minimal build context staging, zero-RUN Buildx OCI packaging, and pre-publication auditing.

Implements H1.2:
- Enforces the exact 4-file minimal context (`Dockerfile.jvm`, `app.jar`, `passwd`, `group`).
- Audits production Fat JAR manifest, required embedded assets, and public-content rules before build.
- Runs locked local Buildx with `--platform=linux/amd64 --provenance=false --sbom=false
  --output type=oci,dest=<private_dir>/candidate.oci.tar` (parent 0700, archive 0600, outside context).
- Audits the standard OCI Image Layout tar directly without extracting to disk, verifying all
  descriptors, sizes, SHA-256 digests, whitelisted mediaTypes, absence of unreferenced blobs or
  attestations, `linux/amd64` config, zero-RUN history, base-layer prefix relationship, and every
  added layer file's path, ownership, mode, and content SHA-256.
- Treats local `index.json` solely as a layout pointer and identifies the verified publishable
  OCI manifest (or compliant OCI index) raw bytes and dependency-ordered blobs.
"""

from __future__ import annotations

import gzip
import hashlib
import io
import json
import os
import re
import shutil
import stat
import subprocess
import tarfile
import tempfile
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from ._accounts import AccountMaterial
from ._oci_types import (
    ALLOWED_CONFIG_MEDIA_TYPES,
    ALLOWED_INDEX_MEDIA_TYPES,
    ALLOWED_LAYER_MEDIA_TYPES,
    ALLOWED_MANIFEST_MEDIA_TYPES,
    EXPECTED_DOCKERFILE_CMD,
    EXPECTED_DOCKERFILE_ENTRYPOINT,
    EXPECTED_DOCKERFILE_ENV_HOME,
    EXPECTED_DOCKERFILE_LABEL_SOURCE,
    EXPECTED_DOCKERFILE_USER,
    EXPECTED_DOCKERFILE_WORKDIR,
    EXPECTED_PLATFORM,
    EXPECTED_PLATFORM_ARCH,
    EXPECTED_PLATFORM_OS,
    EXPECTED_TEMURIN_JAVA_HOME,
    KODEX_GID,
    KODEX_UID,
    ImageDescriptorRecord,
    LockedBaseImage,
    RuntimeDescriptorRecord,
    derive_repository,
    digest_hex,
    parse_strict_json,
    sha256_bytes,
    sha256_digest,
    sha256_file,
    validate_approved_base_image_source,
    validate_digest,
    validate_role,
    validate_semver_version,
    validate_sha256_hex,
)

EXPECTED_DOCKERFILE_LINES: tuple[str, ...] = (
    "ARG JAVA_IMAGE",
    "FROM ${JAVA_IMAGE}",
    'LABEL org.opencontainers.image.source="https://github.com/Stream29/Kodex"',
    "COPY --chown=0:0 --chmod=0644 passwd /etc/passwd",
    "COPY --chown=0:0 --chmod=0644 group /etc/group",
    "COPY --chown=10001:10001 --chmod=0444 app.jar /opt/kodex/app.jar",
    "ENV HOME=/var/lib/kodex",
    "WORKDIR /var/lib/kodex",
    "USER 10001:10001",
    'ENTRYPOINT ["java","-Duser.home=/var/lib/kodex","-Djava.io.tmpdir=/tmp"]',
    'CMD ["-jar","/opt/kodex/app.jar","--help"]',
)

_ROLE_JAR_EXPECTATIONS: dict[str, tuple[str, str]] = {
    "cloud": (
        "io.github.stream29.kodex.app.cloudbackend.CloudBackendMainKt",
        "kodex-cloud-backend",
    ),
    "admin": (
        "io.github.stream29.kodex.app.adminbackend.AdminBackendMainKt",
        "kodex-admin-backend",
    ),
}
_REQUIRED_CLOUD_CLI_PLATFORMS: tuple[str, ...] = (
    "linux-x64",
    "linux-arm64",
    "macos-arm64",
    "windows-x64",
)
_CLI_MANIFEST_SCHEMA_VERSION: int = 2
_CLI_DOWNLOAD_PREFIX: str = "/downloads/cli"
_CLI_STATIC_PREFIX: str = "static/cli/"
_CLI_MANIFEST_ENTRY: str = f"{_CLI_STATIC_PREFIX}manifest.json"
_MAX_CLI_BINARY_BYTES: int = 256 * 1024 * 1024
_MAX_CLI_MANIFEST_BYTES: int = 64 * 1024
_MAX_CLI_SUMS_BYTES: int = 64 * 1024
_CLI_MANIFEST_REQUIRED_KEYS: frozenset[str] = frozenset({
    "schema_version",
    "version",
    "business_protocol",
    "targets",
})
_CLI_MANIFEST_ALLOWED_KEYS: frozenset[str] = _CLI_MANIFEST_REQUIRED_KEYS | frozenset({
    "static_base_url",
})
_CLI_TARGET_REQUIRED_KEYS: frozenset[str] = frozenset({
    "path",
    "size",
    "sha256",
    "gzip_available",
})
_CLI_SUMS_LINE_RE = re.compile(r"^([0-9a-f]{64})  ([^\s/]+)$")
_INT32_MAX: int = 2_147_483_647
_LEGACY_POSTGRES_SCHEMA_INT: int = 33
_ALLOWED_LEGACY_33_VERSIONS: frozenset[str] = frozenset({"0.23.9", "0.23.10"})
_THREE_PART_VERSION_RE = re.compile(r"^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$", re.ASCII)
_CLOUD_VERSION_ENTRY: str = "kodex-cloud-version.txt"
_ADMIN_VERSION_ENTRY: str = "kodex-admin-version.txt"
_POSTGRES_VERSION_ENTRY: str = "kodex-postgres-version.txt"
_WEB_STATIC_PREFIX: str = "static/web/"
_WEB_MANIFEST_SCHEMA_VERSION: int = 1
_MAX_WEB_MANIFEST_BYTES: int = 4 * 1024 * 1024
_MAX_WEB_INDEX_BYTES: int = 4 * 1024 * 1024
_MAX_WEB_VERSION_BYTES: int = 256
_WEB_MANIFEST_REQUIRED_KEYS: frozenset[str] = frozenset({"release", "model", "indexSha256"})
_WEB_MODEL_REQUIRED_KEYS: frozenset[str] = frozenset({
    "schema",
    "rendererVersion",
    "protocol",
    "assets",
    "templateHash",
    "workerHash",
})
_WEB_ASSET_REQUIRED_KEYS: frozenset[str] = frozenset({
    "role",
    "path",
    "url",
    "sha256",
    "bytes",
    "mime",
    "policy",
})

_FORBIDDEN_JAR_BASENAMES: frozenset[str] = frozenset({
    ".env",
    ".netrc",
    ".npmrc",
    ".git-credentials",
    "allowed_signers",
    "kubeconfig",
    "app.kubeconfig",
    "infra.kubeconfig",
    "shadow",
    "gshadow",
    "id_rsa",
    "id_ed25519",
    "id_ecdsa",
    "smtp.json",
    "smtp-config.json",
    "release.json.sig",
    "plan.json.sig",
})
_FORBIDDEN_JAR_EXTENSIONS: tuple[str, ...] = (
    ".pem",
    ".key",
    ".p12",
    ".pfx",
    ".jks",
    ".keystore",
    ".kdbx",
    ".sig",
    ".aot",
)
_FORBIDDEN_SCRIPT_EXTENSIONS: tuple[str, ...] = (
    ".sh",
    ".bash",
    ".zsh",
    ".bat",
    ".cmd",
    ".ps1",
)
_FORBIDDEN_PATH_SEGMENTS: frozenset[str] = frozenset({
    ".git",
    ".ssh",
    ".aws",
    ".kube",
    ".kodex",
})
_FORBIDDEN_PATH_SUBSTRINGS: tuple[str, ...] = (
    "kodex-cloud/ops/",
    "etc/kodex-deploy/",
    "run/kodex-deploy/",
    "private/tmp/",
)
_FORBIDDEN_HOST_ROOT_PREFIXES: tuple[str, ...] = (
    "Users/",
    "home/",
)
_TEXT_SCAN_EXTENSIONS: tuple[str, ...] = (
    ".properties",
    ".json",
    ".yml",
    ".yaml",
    ".xml",
    ".txt",
    ".conf",
    ".cfg",
    ".ini",
    ".toml",
)
_MAX_TEXT_SCAN_BYTES: int = 256 * 1024
_SECRET_CONTENT_PATTERNS: tuple[re.Pattern[str], ...] = (
    re.compile(r"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----"),
    re.compile(r"\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}\b"),
    re.compile(r"\bgithub_pat_[A-Za-z0-9_]{20,}\b"),
    re.compile(r"\bAKIA[0-9A-Z]{16}\b"),
)
_FORBIDDEN_ANNOTATION_KEYS: frozenset[str] = frozenset({
    "vnd.docker.reference.type",
    "vnd.docker.reference.digest",
    "in-toto.io/predicate-type",
})
_APPROVED_ADDED_FILES: dict[str, tuple[int, int, int]] = {
    "etc/passwd": (0, 0, 0o644),
    "etc/group": (0, 0, 0o644),
    "opt/kodex/app.jar": (KODEX_UID, KODEX_GID, 0o444),
}
_APPROVED_PARENT_DIRS: frozenset[str] = frozenset({
    "etc",
    "opt",
    "opt/kodex",
    "var",
    "var/lib",
    "var/lib/kodex",
})
_TAR_BLOB_RE = re.compile(r"^blobs/sha256/([0-9a-f]{64})$")


class OciAuditError(RuntimeError):
    """Raised when a JAR, Dockerfile, build context, or OCI candidate fails auditing."""


@dataclass(frozen=True)
class JarAuditResult:
    """Verified production Fat JAR metadata."""

    role: str
    version: str
    jar_sha256: str
    jar_size: int
    main_class: str
    implementation_title: str
    entry_count: int
    web_release: str | None = None
    postgres_schema: str | None = None


@dataclass(frozen=True)
class AuditedBlob:
    """One verified OCI blob ready for dependency-ordered upload."""

    digest: str
    media_type: str
    size: int
    raw_bytes: bytes


@dataclass(frozen=True)
class AuditedOciCandidate:
    """Complete pre-publication audit outcome for one `candidate.oci.tar`."""

    candidate_path: Path
    role: str
    version: str
    dockerfile_sha256: str
    passwd_sha256: str
    group_sha256: str
    jar_sha256: str
    base_image: LockedBaseImage
    top_digest: str
    top_media_type: str
    top_is_index: bool
    top_raw_bytes: bytes
    child_digest: str
    child_media_type: str
    child_raw_bytes: bytes
    config_digest: str
    config_media_type: str
    layer_digests: tuple[str, ...]
    added_layer_digests: tuple[str, ...]
    blobs_to_upload: tuple[AuditedBlob, ...]
    web_release: str | None = None
    postgres_schema: str | None = None

    def to_image_descriptor(self, registry: str, mode: str) -> ImageDescriptorRecord:
        return ImageDescriptorRecord(
            repository=derive_repository(registry, self.role, mode),
            digest=self.top_digest,
            child_digest=self.child_digest,
            config_digest=self.config_digest,
            jar_sha256=self.jar_sha256,
        )

    def to_runtime_descriptor(self) -> RuntimeDescriptorRecord:
        return RuntimeDescriptorRecord(
            base_image_digest=self.base_image.manifest_digest,
            dockerfile_sha256=self.dockerfile_sha256,
            passwd_sha256=self.passwd_sha256,
            group_sha256=self.group_sha256,
        )

    def to_summary_dict(self, registry: str | None = None, mode: str | None = None) -> dict[str, Any]:
        payload: dict[str, Any] = {
            "candidatePath": str(self.candidate_path),
            "role": self.role,
            "version": self.version,
            "webRelease": self.web_release,
            "postgresSchema": self.postgres_schema,
            "topIsIndex": self.top_is_index,
            "topMediaType": self.top_media_type,
            "childMediaType": self.child_media_type,
            "digest": self.top_digest,
            "childDigest": self.child_digest,
            "configDigest": self.config_digest,
            "jarSha256": self.jar_sha256,
            "layerDigests": list(self.layer_digests),
            "addedLayerDigests": list(self.added_layer_digests),
            "runtime": self.to_runtime_descriptor().to_dict(),
        }
        if registry is not None and mode is not None:
            payload["image"] = self.to_image_descriptor(registry, mode).to_dict()
        return payload


def _require_regular_non_symlink(path: Path, label: str) -> Path:
    if path.is_symlink():
        raise OciAuditError(f"{label} must not be a symlink: {path}")
    if not path.is_file():
        raise OciAuditError(f"{label} must be an existing regular file: {path}")
    return path


def _parse_strict_three_part_version(value: Any, label: str = "version") -> tuple[int, int, int]:
    """Parses strict ASCII three-part Int32 version `X.Y.Z` (DBXYZ R4 §2)."""
    if type(value) is not str or not value or not value.isascii():
        raise OciAuditError(f"{label} must be a strict ASCII X.Y.Z version string, got {value!r}.")
    match = _THREE_PART_VERSION_RE.match(value)
    if not match:
        raise OciAuditError(
            f"{label} must match strict ASCII major.minor.patch without leading zeros or affixes, got {value!r}."
        )
    parts = tuple(int(group) for group in match.groups())
    for idx, part in enumerate(parts, start=1):
        if part < 0 or part > _INT32_MAX:
            raise OciAuditError(f"{label} segment {idx} overflows Int32 (0..{_INT32_MAX}): {value!r}.")
    return (parts[0], parts[1], parts[2])


def _parse_strict_version_resource_bytes(raw: bytes, label: str) -> tuple[str, tuple[int, int, int]]:
    """Parses exact `<X.Y.Z>\\n` JAR resource bytes without trimming or BOM/CR tolerance (DBXYZ R4 §2)."""
    if not raw:
        raise OciAuditError(f"JAR {label} must not be empty.")
    if raw.startswith(b"\xef\xbb\xbf") or b"\r" in raw or b"\x00" in raw:
        raise OciAuditError(f"JAR {label} contains forbidden BOM, CR, or NUL byte.")
    if not raw.endswith(b"\n"):
        raise OciAuditError(f"JAR {label} must end with exactly one LF newline.")
    body = raw[:-1]
    if not body or b"\n" in body:
        raise OciAuditError(f"JAR {label} must contain a single '<X.Y.Z>\\n' line.")
    try:
        text = body.decode("ascii")
    except UnicodeDecodeError as exc:
        raise OciAuditError(f"JAR {label} must be strict ASCII: {exc}") from exc
    parsed = _parse_strict_three_part_version(text, f"JAR {label}")
    return text, parsed


def _validate_expected_postgres_schema(
    value: str | int | None,
    application_version: str,
    label: str = "expected_postgres_schema",
    *,
    allow_none: bool = False,
) -> str | int | None:
    if value is None:
        if allow_none:
            return None
        raise OciAuditError(
            f"{label} is required (must be explicit canonical X.Y.Z derived from structural edge chain "
            f"or signed whitelisted legacy integer {_LEGACY_POSTGRES_SCHEMA_INT}; omitting D is forbidden)."
        )
    app_tuple = _parse_strict_three_part_version(application_version, "expected_version")
    if type(value) is str:
        schema_tuple = _parse_strict_three_part_version(value, label)
        if schema_tuple > app_tuple:
            raise OciAuditError(
                f"{label}={value!r} must not exceed application version {application_version!r}."
            )
        return value
    if type(value) is int:
        if value != _LEGACY_POSTGRES_SCHEMA_INT:
            raise OciAuditError(
                f"{label}={value!r} is forbidden; only canonical X.Y.Z strings or explicitly whitelisted "
                f"legacy integer {_LEGACY_POSTGRES_SCHEMA_INT} are supported."
            )
        if application_version not in _ALLOWED_LEGACY_33_VERSIONS:
            raise OciAuditError(
                f"{label}={_LEGACY_POSTGRES_SCHEMA_INT} is forbidden for version {application_version!r}; "
                f"legacy integer {_LEGACY_POSTGRES_SCHEMA_INT} is strictly limited to "
                f"{sorted(_ALLOWED_LEGACY_33_VERSIONS)}."
            )
        return value
    raise OciAuditError(
        f"{label} must be canonical X.Y.Z string or whitelisted legacy int {_LEGACY_POSTGRES_SCHEMA_INT}; "
        f"got {value!r}."
    )


def verify_dockerfile_jvm(dockerfile_path: Path) -> tuple[bytes, str]:
    """Verifies `Dockerfile.jvm` matches the exact H1.2 zero-RUN template and returns `(bytes, sha256)`."""
    _require_regular_non_symlink(dockerfile_path, "Dockerfile.jvm")
    raw = dockerfile_path.read_bytes()
    if b"\r" in raw or b"\x00" in raw:
        raise OciAuditError("Dockerfile.jvm must use LF line endings without NUL bytes.")
    expected_bytes = ("\n".join(EXPECTED_DOCKERFILE_LINES) + "\n").encode("utf-8")
    if raw != expected_bytes:
        raise OciAuditError(
            "Dockerfile.jvm does not match the locked H1.2 zero-RUN template verbatim."
        )
    return raw, sha256_bytes(raw)


def _parse_jar_manifest(raw: bytes) -> dict[str, str]:
    text = raw.decode("utf-8")
    unfolded: list[str] = []
    for line in text.splitlines():
        if not line:
            break
        if line.startswith(" "):
            if not unfolded:
                raise OciAuditError("Malformed MANIFEST.MF continuation line.")
            unfolded[-1] += line[1:]
        else:
            unfolded.append(line)
    attrs: dict[str, str] = {}
    seen_lower: set[str] = set()
    for line in unfolded:
        if ":" not in line:
            raise OciAuditError(f"Malformed MANIFEST.MF header line: {line!r}.")
        key, value = line.split(":", 1)
        clean_key = key.strip()
        lower_key = clean_key.lower()
        if not clean_key or lower_key in seen_lower:
            raise OciAuditError(f"MANIFEST.MF contains empty or duplicate header key: {clean_key!r}.")
        seen_lower.add(lower_key)
        attrs[clean_key] = value.strip()
    return attrs


def _expected_cli_binary_name(version: str, platform_label: str) -> str:
    """Returns canonical BIN17 single-binary name matching `environmentCliBinaryName`."""
    suffix = ".exe" if platform_label == "windows-x64" else ""
    return f"kodex-{version}-{platform_label}{suffix}"


def _expected_cli_zst_name(version: str, platform_label: str) -> str:
    """Returns canonical BIN17 compressed filename embedded under `static/cli/`."""
    return f"{_expected_cli_binary_name(version, platform_label)}.zst"


def _expected_cli_sums_name(version: str) -> str:
    """Returns canonical BIN17 checksums filename matching `environmentCliChecksumsName`."""
    return f"kodex-{version}-SHA256SUMS.txt"


def _stream_zip_entry_sha256_and_size(
    archive: zipfile.ZipFile,
    info: zipfile.ZipInfo,
    chunk_size: int = 1024 * 1024,
) -> tuple[str, int]:
    """Streams one ZIP entry to compute compressed-artifact SHA-256 and byte length without full buffering."""
    hasher = hashlib.sha256()
    total = 0
    with archive.open(info, mode="r") as handle:
        while True:
            chunk = handle.read(chunk_size)
            if not chunk:
                break
            hasher.update(chunk)
            total += len(chunk)
    if total != info.file_size:
        raise OciAuditError(
            f"JAR entry {info.filename!r} byte length mismatch: header={info.file_size}, actual={total}."
        )
    return hasher.hexdigest(), total


def _audit_cloud_cli_distribution(
    archive: zipfile.ZipFile,
    cli_entries: dict[str, zipfile.ZipInfo],
    expected_version: str,
) -> None:
    """Audits BIN17 §1 embedded `static/cli/` distribution inside a Cloud production Fat JAR.

    Enforces exact same-version `AssembleCliDistribution.kt` / `EnvironmentEnrollment.kt` contract:
    - Closed 6-entry set under `static/cli/`: `manifest.json`, `kodex-<version>-SHA256SUMS.txt`,
      and the 4 exact `.zst` compressed single-binary assets (including Windows `.exe.zst`).
      Rejects legacy launchers, `kodex-core-*`, bare `SHA256SUMS.txt`, wrong versions, or extras.
    - Strict `manifest.json` schema v2 identity (`schema_version == 2`, `version == V`,
      `business_protocol == V` with zero independent protocol divergence, closed 4-target map
      with exact `/downloads/cli/...` paths, positive bounded decoded sizes, lowercase 64-hex
      raw digests, `gzip_available is True`, no non-null embedded `static_base_url`).
    - Exact 4-entry sorted `kodex-<version>-SHA256SUMS.txt` matching the actual compressed `.zst`
      SHA-256 digests in the JAR, while refusing any substitution of compressed digest for raw digest
      and leaving formal decompression, binary arch, and codesign checks to the release verifier.
    """
    expected_zst_by_platform: dict[str, str] = {
        label: _expected_cli_zst_name(expected_version, label)
        for label in _REQUIRED_CLOUD_CLI_PLATFORMS
    }
    expected_sums_name = _expected_cli_sums_name(expected_version)
    expected_sums_entry = f"{_CLI_STATIC_PREFIX}{expected_sums_name}"
    expected_zst_entries: dict[str, str] = {
        f"{_CLI_STATIC_PREFIX}{zst_name}": label
        for label, zst_name in expected_zst_by_platform.items()
    }
    expected_all_entries: set[str] = {
        _CLI_MANIFEST_ENTRY,
        expected_sums_entry,
        *expected_zst_entries.keys(),
    }

    actual_all_entries = set(cli_entries.keys())
    unexpected = sorted(actual_all_entries - expected_all_entries)
    if unexpected:
        raise OciAuditError(
            f"Cloud JAR contains unapproved/legacy static/cli/ entries (BIN17 v2 closed set violated): {unexpected}."
        )
    missing = sorted(expected_all_entries - actual_all_entries)
    if missing:
        raise OciAuditError(
            f"Cloud JAR is missing required BIN17 v2 static/cli/ entries: {missing}."
        )

    # 1. Strict manifest.json (schema_version == 2) validation.
    manifest_info = cli_entries[_CLI_MANIFEST_ENTRY]
    if manifest_info.file_size <= 0 or manifest_info.file_size > _MAX_CLI_MANIFEST_BYTES:
        raise OciAuditError(
            f"Cloud JAR {_CLI_MANIFEST_ENTRY} size {manifest_info.file_size} is outside (0, {_MAX_CLI_MANIFEST_BYTES}]."
        )
    manifest_raw = archive.read(manifest_info)
    if len(manifest_raw) != manifest_info.file_size:
        raise OciAuditError(
            f"Cloud JAR {_CLI_MANIFEST_ENTRY} truncated: header={manifest_info.file_size}, actual={len(manifest_raw)}."
        )
    if b"\x00" in manifest_raw:
        raise OciAuditError(f"Cloud JAR {_CLI_MANIFEST_ENTRY} contains NUL byte.")
    try:
        manifest_obj = parse_strict_json(manifest_raw, _CLI_MANIFEST_ENTRY)
    except ValueError as exc:
        raise OciAuditError(f"Invalid Cloud JAR {_CLI_MANIFEST_ENTRY}: {exc}") from exc
    if not isinstance(manifest_obj, dict):
        raise OciAuditError(f"Cloud JAR {_CLI_MANIFEST_ENTRY} must be a JSON object.")

    manifest_keys = set(manifest_obj.keys())
    missing_keys = sorted(_CLI_MANIFEST_REQUIRED_KEYS - manifest_keys)
    extra_keys = sorted(manifest_keys - _CLI_MANIFEST_ALLOWED_KEYS)
    if missing_keys or extra_keys:
        raise OciAuditError(
            f"Cloud JAR {_CLI_MANIFEST_ENTRY} key set mismatch "
            f"(missing={missing_keys}, extra={extra_keys})."
        )

    schema_version = manifest_obj["schema_version"]
    if type(schema_version) is not int or schema_version != _CLI_MANIFEST_SCHEMA_VERSION:
        raise OciAuditError(
            f"Cloud JAR {_CLI_MANIFEST_ENTRY} requires schema_version={_CLI_MANIFEST_SCHEMA_VERSION}, "
            f"got {schema_version!r}."
        )
    manifest_version = manifest_obj["version"]
    if type(manifest_version) is not str or manifest_version != expected_version:
        raise OciAuditError(
            f"Cloud JAR {_CLI_MANIFEST_ENTRY} version={manifest_version!r} != expected {expected_version!r}."
        )
    cli_business_protocol = manifest_obj["business_protocol"]
    if type(cli_business_protocol) is not str or cli_business_protocol != expected_version:
        raise OciAuditError(
            f"Cloud JAR {_CLI_MANIFEST_ENTRY} business_protocol={cli_business_protocol!r} "
            f"!= unified version {expected_version!r} (Kodex/version.txt is the sole product & protocol version V)."
        )
    if "static_base_url" in manifest_obj and manifest_obj["static_base_url"] is not None:
        raise OciAuditError(
            f"Embedded Cloud JAR {_CLI_MANIFEST_ENTRY} must not hardcode non-null static_base_url: "
            f"{manifest_obj['static_base_url']!r}."
        )

    targets_obj = manifest_obj["targets"]
    if not isinstance(targets_obj, dict):
        raise OciAuditError(f"Cloud JAR {_CLI_MANIFEST_ENTRY} targets must be a JSON object.")
    expected_labels_set = set(_REQUIRED_CLOUD_CLI_PLATFORMS)
    actual_labels_set = set(targets_obj.keys())
    if actual_labels_set != expected_labels_set:
        raise OciAuditError(
            f"Cloud JAR {_CLI_MANIFEST_ENTRY} targets mismatch: "
            f"missing={sorted(expected_labels_set - actual_labels_set)}, "
            f"extra={sorted(actual_labels_set - expected_labels_set)}."
        )

    manifest_raw_sha256_by_label: dict[str, str] = {}
    for label in _REQUIRED_CLOUD_CLI_PLATFORMS:
        target_obj = targets_obj[label]
        if not isinstance(target_obj, dict):
            raise OciAuditError(f"Cloud JAR {_CLI_MANIFEST_ENTRY} targets.{label} must be a JSON object.")
        if set(target_obj.keys()) != _CLI_TARGET_REQUIRED_KEYS:
            raise OciAuditError(
                f"Cloud JAR {_CLI_MANIFEST_ENTRY} targets.{label} keys {sorted(target_obj.keys())} "
                f"!= required {sorted(_CLI_TARGET_REQUIRED_KEYS)}."
            )
        expected_path = f"{_CLI_DOWNLOAD_PREFIX}/{_expected_cli_binary_name(expected_version, label)}"
        actual_path = target_obj["path"]
        if type(actual_path) is not str or actual_path != expected_path:
            raise OciAuditError(
                f"Cloud JAR {_CLI_MANIFEST_ENTRY} targets.{label}.path={actual_path!r} "
                f"!= expected {expected_path!r}."
            )
        decoded_size = target_obj["size"]
        if type(decoded_size) is not int or decoded_size < 1 or decoded_size > _MAX_CLI_BINARY_BYTES:
            raise OciAuditError(
                f"Cloud JAR {_CLI_MANIFEST_ENTRY} targets.{label}.size={decoded_size!r} "
                f"is outside [1, {_MAX_CLI_BINARY_BYTES}]."
            )
        raw_sha256 = target_obj["sha256"]
        try:
            validate_sha256_hex(raw_sha256, f"{_CLI_MANIFEST_ENTRY}:targets.{label}.sha256")
        except ValueError as exc:
            raise OciAuditError(str(exc)) from exc
        gzip_available = target_obj["gzip_available"]
        if type(gzip_available) is not bool or gzip_available is not True:
            raise OciAuditError(
                f"Cloud JAR {_CLI_MANIFEST_ENTRY} targets.{label}.gzip_available must be true, "
                f"got {gzip_available!r}."
            )
        manifest_raw_sha256_by_label[label] = raw_sha256

    # 2. Strict kodex-<version>-SHA256SUMS.txt (4 compressed .zst digests) validation.
    sums_info = cli_entries[expected_sums_entry]
    if sums_info.file_size <= 0 or sums_info.file_size > _MAX_CLI_SUMS_BYTES:
        raise OciAuditError(
            f"Cloud JAR {expected_sums_entry} size {sums_info.file_size} is outside (0, {_MAX_CLI_SUMS_BYTES}]."
        )
    sums_raw = archive.read(sums_info)
    if len(sums_raw) != sums_info.file_size:
        raise OciAuditError(
            f"Cloud JAR {expected_sums_entry} truncated: header={sums_info.file_size}, actual={len(sums_raw)}."
        )
    if b"\r" in sums_raw or b"\x00" in sums_raw:
        raise OciAuditError(f"Cloud JAR {expected_sums_entry} must use LF line endings without NUL bytes.")
    try:
        sums_text = sums_raw.decode("utf-8", errors="strict")
    except UnicodeDecodeError as exc:
        raise OciAuditError(f"Cloud JAR {expected_sums_entry} is not valid UTF-8: {exc}") from exc
    if not sums_text.endswith("\n"):
        raise OciAuditError(f"Cloud JAR {expected_sums_entry} must end with a single LF newline.")

    sums_lines = sums_text.split("\n")[:-1]
    if len(sums_lines) != len(_REQUIRED_CLOUD_CLI_PLATFORMS):
        raise OciAuditError(
            f"Cloud JAR {expected_sums_entry} must contain exactly {len(_REQUIRED_CLOUD_CLI_PLATFORMS)} entries, "
            f"got {len(sums_lines)}."
        )

    sums_by_zst_name: dict[str, str] = {}
    ordered_sums_names: list[str] = []
    for idx, line in enumerate(sums_lines, start=1):
        match = _CLI_SUMS_LINE_RE.match(line)
        if not match:
            raise OciAuditError(
                f"Cloud JAR {expected_sums_entry} line {idx} has invalid format (expected '<64-hex>  <file>'): {line!r}."
            )
        digest_val, filename = match.group(1), match.group(2)
        if filename in sums_by_zst_name:
            raise OciAuditError(f"Cloud JAR {expected_sums_entry} has duplicate entry for {filename!r}.")
        sums_by_zst_name[filename] = digest_val
        ordered_sums_names.append(filename)

    expected_zst_names_sorted = sorted(expected_zst_by_platform.values())
    if set(sums_by_zst_name.keys()) != set(expected_zst_names_sorted):
        raise OciAuditError(
            f"Cloud JAR {expected_sums_entry} filenames mismatch: "
            f"expected {expected_zst_names_sorted}, got {sorted(sums_by_zst_name.keys())}."
        )
    if ordered_sums_names != expected_zst_names_sorted:
        raise OciAuditError(
            f"Cloud JAR {expected_sums_entry} entries must be sorted by filename: "
            f"expected {expected_zst_names_sorted}, got {ordered_sums_names}."
        )

    # 3. Verify each embedded .zst compressed artifact digest against SHA256SUMS.txt
    #    without ever substituting compressed digest for decoded raw digest in manifest.json.
    for label in _REQUIRED_CLOUD_CLI_PLATFORMS:
        zst_name = expected_zst_by_platform[label]
        entry_name = f"{_CLI_STATIC_PREFIX}{zst_name}"
        zst_sha256, zst_size = _stream_zip_entry_sha256_and_size(archive, cli_entries[entry_name])
        if zst_size <= 0:
            raise OciAuditError(f"Cloud JAR compressed CLI artifact {entry_name!r} is empty.")
        expected_zst_sha256 = sums_by_zst_name[zst_name]
        if zst_sha256 != expected_zst_sha256:
            raise OciAuditError(
                f"Cloud JAR {entry_name!r} compressed SHA-256 mismatch: "
                f"{expected_sums_name}={expected_zst_sha256}, actual={zst_sha256}."
            )
        if manifest_raw_sha256_by_label[label] == zst_sha256:
            raise OciAuditError(
                f"Cloud JAR {_CLI_MANIFEST_ENTRY} targets.{label}.sha256 equals compressed .zst SHA-256 "
                f"({zst_sha256}); refusing to accept compressed digest in place of decoded raw binary digest."
            )


def _read_unique_web_asset(
    archive: zipfile.ZipFile,
    web_entries: dict[str, zipfile.ZipInfo],
    logical_rel_path: str,
    *,
    max_bytes: int,
    required: bool,
) -> bytes | None:
    """Reads one unique `static/web/<path>` or `.gz` entry with bounded decompression."""
    raw_entry = f"{_WEB_STATIC_PREFIX}{logical_rel_path}"
    gz_entry = f"{raw_entry}.gz"
    has_raw = raw_entry in web_entries
    has_gz = gz_entry in web_entries
    if has_raw and has_gz:
        raise OciAuditError(
            f"Cloud JAR contains duplicate representations for {logical_rel_path!r}: {raw_entry!r} and {gz_entry!r}."
        )
    if not has_raw and not has_gz:
        if required:
            raise OciAuditError(f"Cloud JAR is missing required web asset {raw_entry!r} (or {gz_entry!r}).")
        return None

    chosen_name = gz_entry if has_gz else raw_entry
    info = web_entries[chosen_name]
    if info.file_size <= 0 or info.file_size > max_bytes:
        raise OciAuditError(
            f"Cloud JAR {chosen_name} size {info.file_size} is outside (0, {max_bytes}]."
        )
    compressed_or_raw = archive.read(info)
    if len(compressed_or_raw) != info.file_size:
        raise OciAuditError(
            f"Cloud JAR {chosen_name} truncated: header={info.file_size}, actual={len(compressed_or_raw)}."
        )
    if not has_gz:
        return compressed_or_raw

    try:
        with gzip.GzipFile(fileobj=io.BytesIO(compressed_or_raw), mode="rb") as gz:
            decompressed = gz.read(max_bytes + 1)
    except OSError as exc:
        raise OciAuditError(f"Cloud JAR {chosen_name} is corrupt gzip: {exc}") from exc
    if len(decompressed) > max_bytes:
        raise OciAuditError(f"Cloud JAR {chosen_name} decompressed size exceeds {max_bytes} bytes.")
    return decompressed


def _encode_web_shell_canonical_model(model: dict[str, Any]) -> str:
    """Encodes `WebShellBuildSupport.encodeCanonicalModel` verbatim for Web `R` digest verification."""
    assets_parts: list[str] = []
    for asset in model["assets"]:
        assets_parts.append(
            "{"
            f'"role":{json.dumps(asset["role"], ensure_ascii=False)},'
            f'"path":{json.dumps(asset["path"], ensure_ascii=False)},'
            f'"url":{json.dumps(asset["url"], ensure_ascii=False)},'
            f'"sha256":{json.dumps(asset["sha256"], ensure_ascii=False)},'
            f'"bytes":{asset["bytes"]},'
            f'"mime":{json.dumps(asset["mime"], ensure_ascii=False)},'
            f'"policy":{json.dumps(asset["policy"], ensure_ascii=False)}'
            "}"
        )
    return (
        "{"
        f'"schema":{model["schema"]},'
        f'"rendererVersion":{json.dumps(model["rendererVersion"], ensure_ascii=False)},'
        f'"protocol":{json.dumps(model["protocol"], ensure_ascii=False)},'
        f'"assets":[{",".join(assets_parts)}],'
        f'"templateHash":{json.dumps(model["templateHash"], ensure_ascii=False)},'
        f'"workerHash":{json.dumps(model["workerHash"], ensure_ascii=False)}'
        "}"
    )


def _audit_cloud_web_distribution(
    archive: zipfile.ZipFile,
    web_entries: dict[str, zipfile.ZipInfo],
    expected_version: str,
) -> str:
    """Audits embedded `static/web/` asset-manifest.json (Web R, unified protocol V), index.html, and version.txt."""
    if not web_entries:
        raise OciAuditError("Cloud JAR is missing embedded static/web/ assets (dev JAR is forbidden).")

    manifest_raw = _read_unique_web_asset(
        archive,
        web_entries,
        "asset-manifest.json",
        max_bytes=_MAX_WEB_MANIFEST_BYTES,
        required=True,
    )
    assert manifest_raw is not None
    if b"\x00" in manifest_raw:
        raise OciAuditError("Cloud JAR static/web/asset-manifest.json contains NUL byte.")
    try:
        manifest_obj = parse_strict_json(manifest_raw, "static/web/asset-manifest.json")
    except ValueError as exc:
        raise OciAuditError(f"Invalid Cloud JAR static/web/asset-manifest.json: {exc}") from exc
    if not isinstance(manifest_obj, dict) or set(manifest_obj.keys()) != _WEB_MANIFEST_REQUIRED_KEYS:
        raise OciAuditError(
            f"Cloud JAR static/web/asset-manifest.json must have exact keys {sorted(_WEB_MANIFEST_REQUIRED_KEYS)}."
        )

    try:
        web_release = validate_sha256_hex(manifest_obj["release"], "static/web/asset-manifest.json:release")
        index_sha256 = validate_sha256_hex(manifest_obj["indexSha256"], "static/web/asset-manifest.json:indexSha256")
    except ValueError as exc:
        raise OciAuditError(str(exc)) from exc

    model = manifest_obj["model"]
    if not isinstance(model, dict) or set(model.keys()) != _WEB_MODEL_REQUIRED_KEYS:
        raise OciAuditError(
            f"Cloud JAR static/web/asset-manifest.json model must have exact keys {sorted(_WEB_MODEL_REQUIRED_KEYS)}."
        )
    if type(model["schema"]) is not int or model["schema"] != _WEB_MANIFEST_SCHEMA_VERSION:
        raise OciAuditError(
            f"Cloud JAR static/web/asset-manifest.json model.schema must be {_WEB_MANIFEST_SCHEMA_VERSION}, "
            f"got {model['schema']!r}."
        )
    if type(model["rendererVersion"]) is not str or not model["rendererVersion"]:
        raise OciAuditError("Cloud JAR static/web/asset-manifest.json model.rendererVersion must be non-empty string.")
    if type(model["protocol"]) is not str or model["protocol"] != expected_version:
        raise OciAuditError(
            f"Cloud JAR static/web/asset-manifest.json model.protocol={model['protocol']!r} "
            f"!= unified version {expected_version!r}."
        )
    try:
        validate_sha256_hex(model["templateHash"], "static/web/asset-manifest.json:model.templateHash")
        validate_sha256_hex(model["workerHash"], "static/web/asset-manifest.json:model.workerHash")
    except ValueError as exc:
        raise OciAuditError(str(exc)) from exc

    assets = model["assets"]
    if not isinstance(assets, list) or not assets:
        raise OciAuditError("Cloud JAR static/web/asset-manifest.json model.assets must be a non-empty list.")
    seen_paths: set[str] = set()
    prev_sort_key: tuple[bytes, bytes] | None = None
    version_text_assets: list[dict[str, Any]] = []
    for idx, asset in enumerate(assets):
        if not isinstance(asset, dict) or set(asset.keys()) != _WEB_ASSET_REQUIRED_KEYS:
            raise OciAuditError(
                f"Cloud JAR static/web/asset-manifest.json model.assets[{idx}] must have exact keys "
                f"{sorted(_WEB_ASSET_REQUIRED_KEYS)}."
            )
        for str_key in ("role", "path", "url", "mime", "policy"):
            if type(asset[str_key]) is not str or not asset[str_key]:
                raise OciAuditError(
                    f"Cloud JAR static/web/asset-manifest.json model.assets[{idx}].{str_key} must be non-empty string."
                )
        try:
            validate_sha256_hex(asset["sha256"], f"static/web/asset-manifest.json:model.assets[{idx}].sha256")
        except ValueError as exc:
            raise OciAuditError(str(exc)) from exc
        if type(asset["bytes"]) is not int or asset["bytes"] < 0:
            raise OciAuditError(
                f"Cloud JAR static/web/asset-manifest.json model.assets[{idx}].bytes must be a non-negative int."
            )
        asset_path = asset["path"]
        if asset_path in seen_paths:
            raise OciAuditError(f"Cloud JAR static/web/asset-manifest.json duplicates asset path {asset_path!r}.")
        seen_paths.add(asset_path)
        sort_key = (asset["role"].encode("utf-8"), asset_path.encode("utf-8"))
        if prev_sort_key is not None and sort_key < prev_sort_key:
            raise OciAuditError("Cloud JAR static/web/asset-manifest.json model.assets is not UTF-8 (role, path) sorted.")
        prev_sort_key = sort_key
        if asset["role"] == "version-text" or asset_path == "version.txt":
            version_text_assets.append(asset)

    canonical_model_json = _encode_web_shell_canonical_model(model)
    recomputed_release = sha256_bytes(canonical_model_json.encode("utf-8"))
    if recomputed_release != web_release:
        raise OciAuditError(
            f"Cloud JAR static/web/asset-manifest.json release mismatch: "
            f"declared={web_release}, recomputed={recomputed_release}."
        )

    index_raw = _read_unique_web_asset(
        archive,
        web_entries,
        "index.html",
        max_bytes=_MAX_WEB_INDEX_BYTES,
        required=True,
    )
    assert index_raw is not None
    actual_index_sha = sha256_bytes(index_raw)
    if actual_index_sha != index_sha256:
        raise OciAuditError(
            f"Cloud JAR static/web/index.html SHA-256 mismatch: declared={index_sha256}, actual={actual_index_sha}."
        )

    web_version_raw = _read_unique_web_asset(
        archive,
        web_entries,
        "version.txt",
        max_bytes=_MAX_WEB_VERSION_BYTES,
        required=False,
    )
    if expected_version != "0.23.9" or version_text_assets or web_version_raw is not None:
        if len(version_text_assets) != 1 or web_version_raw is None:
            raise OciAuditError(
                "Cloud JAR static/web/version.txt(.gz) and asset-manifest.json version-text entry must both be "
                f"present for version {expected_version!r}."
            )
        vt_asset = version_text_assets[0]
        if (
            vt_asset["role"] != "version-text"
            or vt_asset["path"] != "version.txt"
            or vt_asset["url"] != "version.txt"
            or vt_asset["mime"] != "text/plain"
            or vt_asset["policy"] != "entry"
        ):
            raise OciAuditError(f"Cloud JAR asset-manifest.json has invalid version-text entry: {vt_asset!r}.")
        if len(web_version_raw) != vt_asset["bytes"] or sha256_bytes(web_version_raw) != vt_asset["sha256"]:
            raise OciAuditError("Cloud JAR static/web/version.txt bytes/SHA-256 do not match asset-manifest.json.")
        embedded_web_ver, _ = _parse_strict_version_resource_bytes(web_version_raw, "static/web/version.txt")
        if embedded_web_ver != expected_version:
            raise OciAuditError(
                f"Cloud JAR static/web/version.txt={embedded_web_ver!r} != unified version {expected_version!r}."
            )

    return web_release


def audit_production_fat_jar(
    jar_path: Path,
    role: str,
    expected_version: str,
    expected_jar_sha256: str | None = None,
    forbid_aot_train: bool = True,
    *,
    expected_postgres_schema: str | int,
) -> JarAuditResult:
    """Audits a production Fat JAR for manifest identity, embedded assets, and public-content safety."""
    validate_role(role)
    validate_semver_version(expected_version)
    app_tuple = _parse_strict_three_part_version(expected_version, "expected_version")
    if not forbid_aot_train and expected_version != "0.23.9":
        raise OciAuditError(
            f"forbid_aot_train=False is only permitted for archived 0.23.9 artifacts; "
            f"version {expected_version!r} permanently retires CloudAotTrain."
        )
    clean_expected_schema = _validate_expected_postgres_schema(
        expected_postgres_schema,
        expected_version,
        "expected_postgres_schema",
    )
    _require_regular_non_symlink(jar_path, "app.jar")

    actual_sha256 = sha256_file(jar_path)
    if expected_jar_sha256 is not None:
        validate_sha256_hex(expected_jar_sha256, "expected_jar_sha256")
        if actual_sha256 != expected_jar_sha256:
            raise OciAuditError(
                f"JAR SHA-256 mismatch: expected {expected_jar_sha256}, got {actual_sha256}."
            )

    expected_main_class, expected_title = _ROLE_JAR_EXPECTATIONS[role]
    seen_names: set[str] = set()
    has_admin_assets = False
    cloud_web_entries: dict[str, zipfile.ZipInfo] = {}
    cloud_cli_entries: dict[str, zipfile.ZipInfo] = {}
    cloud_version_bytes: bytes | None = None
    admin_version_bytes: bytes | None = None
    postgres_version_bytes: bytes | None = None
    observed_web_release: str | None = None

    try:
        with zipfile.ZipFile(jar_path, mode="r") as archive:
            infos = archive.infolist()
            if not infos:
                raise OciAuditError("Production JAR is empty.")

            for info in infos:
                name = info.filename
                if name in seen_names:
                    raise OciAuditError(f"JAR contains duplicate ZIP entry: {name!r}.")
                seen_names.add(name)

                if name.startswith("/") or "\\" in name or ".." in name.split("/"):
                    raise OciAuditError(f"JAR contains unsafe entry path: {name!r}.")
                unix_mode = (info.external_attr >> 16) & 0o170000
                if unix_mode == stat.S_IFLNK:
                    raise OciAuditError(f"JAR contains forbidden symlink entry: {name!r}.")

                if info.is_dir():
                    if role == "cloud" and name.startswith(_CLI_STATIC_PREFIX) and name != _CLI_STATIC_PREFIX:
                        raise OciAuditError(
                            f"Cloud JAR contains unapproved nested directory under static/cli/: {name!r}."
                        )
                    continue

                parts = [p for p in name.split("/") if p]
                basename = parts[-1] if parts else ""
                lower_name = name.lower()
                lower_base = basename.lower()

                if any(seg in _FORBIDDEN_PATH_SEGMENTS for seg in parts):
                    raise OciAuditError(f"JAR contains forbidden private directory segment: {name!r}.")
                if any(sub in name for sub in _FORBIDDEN_PATH_SUBSTRINGS) or name.startswith(
                    _FORBIDDEN_HOST_ROOT_PREFIXES
                ) or any(f"/{prefix}" in name for prefix in _FORBIDDEN_HOST_ROOT_PREFIXES):
                    raise OciAuditError(f"JAR contains forbidden host/private path reference: {name!r}.")
                if lower_base in _FORBIDDEN_JAR_BASENAMES or lower_base.startswith(".env."):
                    raise OciAuditError(f"JAR contains forbidden credential/config filename: {name!r}.")
                if lower_base.endswith(_FORBIDDEN_JAR_EXTENSIONS):
                    raise OciAuditError(f"JAR contains forbidden key/signature/AOT artifact: {name!r}.")
                if lower_base.endswith(_FORBIDDEN_SCRIPT_EXTENSIONS):
                    raise OciAuditError(f"JAR contains unexpected executable script entry: {name!r}.")
                if forbid_aot_train and ("cloudaottrain" in lower_name or "aottraincommand" in lower_name):
                    raise OciAuditError(f"JAR unexpectedly retains retired CloudAotTrain class: {name!r}.")

                if name == _CLOUD_VERSION_ENTRY:
                    cloud_version_bytes = archive.read(info)
                elif name == _ADMIN_VERSION_ENTRY:
                    admin_version_bytes = archive.read(info)
                elif name == _POSTGRES_VERSION_ENTRY:
                    postgres_version_bytes = archive.read(info)
                elif name.startswith(_WEB_STATIC_PREFIX):
                    cloud_web_entries[name] = info
                elif name.startswith("static/admin/"):
                    has_admin_assets = True
                elif name.startswith(_CLI_STATIC_PREFIX):
                    cloud_cli_entries[name] = info

                if lower_base.endswith(_TEXT_SCAN_EXTENSIONS) and info.file_size <= _MAX_TEXT_SCAN_BYTES:
                    content_text = archive.read(info).decode("utf-8", errors="ignore")
                    for pattern in _SECRET_CONTENT_PATTERNS:
                        if pattern.search(content_text):
                            raise OciAuditError(
                                f"JAR entry {name!r} matched forbidden secret material pattern."
                            )

            if "META-INF/MANIFEST.MF" not in seen_names:
                raise OciAuditError("JAR is missing META-INF/MANIFEST.MF.")
            manifest = _parse_jar_manifest(archive.read("META-INF/MANIFEST.MF"))

            if role == "cloud":
                _audit_cloud_cli_distribution(
                    archive,
                    cloud_cli_entries,
                    expected_version,
                )
                observed_web_release = _audit_cloud_web_distribution(
                    archive,
                    cloud_web_entries,
                    expected_version,
                )
    except zipfile.BadZipFile as exc:
        raise OciAuditError(f"Invalid JAR ZIP structure: {exc}") from exc

    main_class = manifest.get("Main-Class", "")
    impl_title = manifest.get("Implementation-Title", "")
    impl_version = manifest.get("Implementation-Version", "")
    if main_class != expected_main_class:
        raise OciAuditError(
            f"JAR Main-Class mismatch for role {role!r}: expected {expected_main_class!r}, got {main_class!r}."
        )
    if impl_title != expected_title:
        raise OciAuditError(
            f"JAR Implementation-Title mismatch for role {role!r}: expected {expected_title!r}, got {impl_title!r}."
        )
    if impl_version != expected_version:
        raise OciAuditError(
            f"JAR Implementation-Version mismatch: expected {expected_version!r}, got {impl_version!r}."
        )

    if role == "cloud":
        if cloud_version_bytes is None:
            raise OciAuditError(f"Cloud production JAR is missing {_CLOUD_VERSION_ENTRY}.")
        if admin_version_bytes is not None:
            raise OciAuditError(f"Cloud production JAR unexpectedly contains {_ADMIN_VERSION_ENTRY}.")
        embedded_ver, _ = _parse_strict_version_resource_bytes(cloud_version_bytes, _CLOUD_VERSION_ENTRY)
        if embedded_ver != expected_version:
            raise OciAuditError(
                f"Cloud JAR {_CLOUD_VERSION_ENTRY}={embedded_ver!r} does not match expected {expected_version!r}."
            )
    else:
        if admin_version_bytes is None:
            raise OciAuditError(f"Admin production JAR is missing {_ADMIN_VERSION_ENTRY}.")
        if cloud_version_bytes is not None:
            raise OciAuditError(f"Admin production JAR unexpectedly contains {_CLOUD_VERSION_ENTRY}.")
        embedded_ver, _ = _parse_strict_version_resource_bytes(admin_version_bytes, _ADMIN_VERSION_ENTRY)
        if embedded_ver != expected_version:
            raise OciAuditError(
                f"Admin JAR {_ADMIN_VERSION_ENTRY}={embedded_ver!r} does not match expected {expected_version!r}."
            )
        if not has_admin_assets:
            raise OciAuditError("Admin JAR is missing embedded static/admin/ assets (dev JAR is forbidden).")

    observed_postgres_schema: str | None = None
    if postgres_version_bytes is not None:
        observed_postgres_schema, schema_tuple = _parse_strict_version_resource_bytes(
            postgres_version_bytes,
            _POSTGRES_VERSION_ENTRY,
        )
        if schema_tuple > app_tuple:
            raise OciAuditError(
                f"JAR {_POSTGRES_VERSION_ENTRY}={observed_postgres_schema!r} exceeds application version {expected_version!r}."
            )
        if clean_expected_schema == _LEGACY_POSTGRES_SCHEMA_INT:
            raise OciAuditError(
                f"Legacy-33 JAR must not embed canonical DBXYZ {_POSTGRES_VERSION_ENTRY} ({observed_postgres_schema!r})."
            )
        if type(clean_expected_schema) is str and observed_postgres_schema != clean_expected_schema:
            raise OciAuditError(
                f"JAR {_POSTGRES_VERSION_ENTRY}={observed_postgres_schema!r} != expected {clean_expected_schema!r}."
            )
    elif type(clean_expected_schema) is str:
        raise OciAuditError(
            f"Production JAR is missing required {_POSTGRES_VERSION_ENTRY} for canonical postgresSchema "
            f"{clean_expected_schema!r}."
        )

    return JarAuditResult(
        role=role,
        version=expected_version,
        jar_sha256=actual_sha256,
        jar_size=jar_path.stat().st_size,
        main_class=main_class,
        implementation_title=impl_title,
        entry_count=len(seen_names),
        web_release=observed_web_release,
        postgres_schema=observed_postgres_schema,
    )


def stage_minimal_build_context(
    context_dir: Path,
    dockerfile_path: Path,
    jar_path: Path,
    accounts: AccountMaterial,
) -> tuple[str, str]:
    """Stages the exact 4-file private build context (`Dockerfile.jvm`, `app.jar`, `passwd`, `group`)."""
    dockerfile_bytes, dockerfile_sha256 = verify_dockerfile_jvm(dockerfile_path)
    _require_regular_non_symlink(jar_path, "app.jar")
    jar_sha256 = sha256_file(jar_path)

    context_dir.mkdir(parents=True, exist_ok=True)
    os.chmod(context_dir, 0o700)
    if any(context_dir.iterdir()):
        raise OciAuditError(f"Build context directory must be empty before staging: {context_dir}")

    df_dest = context_dir / "Dockerfile.jvm"
    jar_dest = context_dir / "app.jar"
    fd = os.open(df_dest, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o644)
    with os.fdopen(fd, "wb") as handle:
        handle.write(dockerfile_bytes)
    os.chmod(df_dest, 0o644)

    shutil.copyfile(jar_path, jar_dest)
    os.chmod(jar_dest, 0o444)
    if sha256_file(jar_dest) != jar_sha256:
        raise OciAuditError("Staged app.jar SHA-256 verification failed after copy.")

    accounts.write_to_context(context_dir)

    actual_entries = sorted(p.name for p in context_dir.iterdir())
    expected_entries = ["Dockerfile.jvm", "app.jar", "group", "passwd"]
    if actual_entries != expected_entries:
        raise OciAuditError(
            f"Staged build context entries mismatch: expected {expected_entries}, got {actual_entries}."
        )
    return dockerfile_sha256, jar_sha256


def _ensure_outside_directory(candidate_path: Path, context_dir: Path) -> None:
    resolved_candidate = candidate_path.resolve()
    resolved_context = context_dir.resolve()
    try:
        resolved_candidate.relative_to(resolved_context)
    except ValueError:
        return
    raise OciAuditError(
        f"OCI candidate output path {candidate_path} must lie strictly outside build context {context_dir}."
    )


def build_oci_candidate(
    *,
    role: str,
    version: str,
    dockerfile_path: Path,
    jar_path: Path,
    locked_base: LockedBaseImage,
    accounts: AccountMaterial,
    private_output_dir: Path,
    builder_name: str,
    expected_postgres_schema: str | int,
    expected_base_digest: str,
    expected_jar_sha256: str | None = None,
    forbid_aot_train: bool = True,
    docker_bin: str = "docker",
    build_timeout_seconds: int = 600,
) -> AuditedOciCandidate:
    """Builds and immediately audits `candidate.oci.tar` via locked Buildx OCI exporter.

    Never passes arbitrary build args, secrets, SSH, extra contexts, `--load`, `--push`,
    provenance, or SBOM attestations. Enforces private directory `0700` and archive `0600`,
    explicit canonical D or signed PG33, and approved Temurin 25 JRE linux/amd64 base digest.
    """
    validate_role(role)
    validate_semver_version(version)
    try:
        locked_base.verify_trusted_amd64_digest(expected_base_digest)
    except ValueError as exc:
        raise OciAuditError(str(exc)) from exc
    if not builder_name or not builder_name.strip():
        raise OciAuditError("A locked local Buildx --builder name is required.")
    if accounts.source_base_reference != locked_base.reference:
        raise OciAuditError(
            f"AccountMaterial base reference {accounts.source_base_reference!r} "
            f"does not match locked_base.reference {locked_base.reference!r}."
        )

    jar_audit = audit_production_fat_jar(
        jar_path=jar_path,
        role=role,
        expected_version=version,
        expected_jar_sha256=expected_jar_sha256,
        forbid_aot_train=forbid_aot_train,
        expected_postgres_schema=expected_postgres_schema,
    )
    _, dockerfile_sha256 = verify_dockerfile_jvm(dockerfile_path)

    if private_output_dir.is_symlink():
        raise OciAuditError(f"Private output directory must not be a symlink: {private_output_dir}")
    private_output_dir.mkdir(parents=True, exist_ok=True)
    os.chmod(private_output_dir, 0o700)

    candidate_path = private_output_dir / "candidate.oci.tar"
    if candidate_path.exists() or candidate_path.is_symlink():
        raise OciAuditError(f"Candidate archive already exists; refusing to overwrite: {candidate_path}")

    context_dir = Path(tempfile.mkdtemp(prefix="kodex-oci-ctx-"))
    os.chmod(context_dir, 0o700)
    try:
        _ensure_outside_directory(candidate_path, context_dir)
        staged_df_sha, staged_jar_sha = stage_minimal_build_context(
            context_dir=context_dir,
            dockerfile_path=dockerfile_path,
            jar_path=jar_path,
            accounts=accounts,
        )
        if staged_df_sha != dockerfile_sha256 or staged_jar_sha != jar_audit.jar_sha256:
            raise OciAuditError("Staged input digests drifted prior to Buildx invocation.")

        cmd = [
            docker_bin,
            "buildx",
            "build",
            "--builder",
            builder_name.strip(),
            f"--platform={EXPECTED_PLATFORM}",
            "--provenance=false",
            "--sbom=false",
            "--build-arg",
            f"JAVA_IMAGE={locked_base.reference}",
            "--file",
            str(context_dir / "Dockerfile.jvm"),
            "--output",
            f"type=oci,dest={candidate_path}",
            str(context_dir),
        ]
        proc = subprocess.run(
            cmd,
            check=False,
            capture_output=True,
            text=True,
            timeout=build_timeout_seconds,
        )
        if proc.returncode != 0:
            raise OciAuditError(
                f"docker buildx build failed (exit {proc.returncode}): {proc.stderr.strip()}"
            )
    finally:
        shutil.rmtree(context_dir, ignore_errors=False)

    _require_regular_non_symlink(candidate_path, "candidate.oci.tar")
    os.chmod(candidate_path, 0o600)

    return audit_oci_candidate(
        candidate_path=candidate_path,
        role=role,
        version=version,
        locked_base=locked_base,
        dockerfile_sha256=dockerfile_sha256,
        expected_passwd_bytes=accounts.passwd_bytes,
        expected_group_bytes=accounts.group_bytes,
        expected_jar_sha256=jar_audit.jar_sha256,
        expected_postgres_schema=expected_postgres_schema,
        expected_base_digest=expected_base_digest,
        forbid_aot_train=forbid_aot_train,
    )


def _check_descriptor_annotations(descriptor: dict[str, Any], label: str) -> None:
    annotations = descriptor.get("annotations")
    if annotations is None:
        return
    if not isinstance(annotations, dict):
        raise OciAuditError(f"{label} annotations must be a JSON object.")
    for key in annotations:
        if key in _FORBIDDEN_ANNOTATION_KEYS or "attestation" in key.lower() or "sbom" in key.lower():
            raise OciAuditError(f"{label} carries forbidden attestation/reference annotation {key!r}.")


def _require_descriptor_blob(
    descriptor: dict[str, Any],
    blobs: dict[str, bytes],
    referenced: set[str],
    allowed_media_types: frozenset[str],
    label: str,
) -> tuple[str, str, bytes]:
    if not isinstance(descriptor, dict):
        raise OciAuditError(f"{label} must be a JSON object.")
    _check_descriptor_annotations(descriptor, label)

    media_type = descriptor.get("mediaType")
    if not isinstance(media_type, str) or media_type not in allowed_media_types:
        raise OciAuditError(f"{label} mediaType {media_type!r} is not in whitelist {sorted(allowed_media_types)}.")
    digest = descriptor.get("digest")
    validate_digest(digest, f"{label}.digest")
    size = descriptor.get("size")
    if type(size) is not int or size < 0:
        raise OciAuditError(f"{label}.size must be a non-negative integer, got {size!r}.")
    if "urls" in descriptor or "data" in descriptor:
        raise OciAuditError(f"{label} must not use external urls or inline data.")

    hex_part = digest_hex(digest, f"{label}.digest")
    if hex_part not in blobs:
        raise OciAuditError(f"{label} references missing blob {digest}.")
    raw = blobs[hex_part]
    if len(raw) != size:
        raise OciAuditError(f"{label} blob {digest} size mismatch: descriptor={size}, actual={len(raw)}.")
    actual_digest = sha256_digest(raw)
    if actual_digest != digest:
        raise OciAuditError(f"{label} blob digest mismatch: descriptor={digest}, actual={actual_digest}.")
    referenced.add(hex_part)
    return digest, media_type, raw


def _decompress_layer(raw: bytes, media_type: str, digest: str) -> bytes:
    if media_type == "application/vnd.oci.image.layer.v1.tar":
        return raw
    if media_type in (
        "application/vnd.oci.image.layer.v1.tar+gzip",
        "application/vnd.docker.image.rootfs.diff.tar.gzip",
    ):
        try:
            return gzip.decompress(raw)
        except OSError as exc:
            raise OciAuditError(f"Failed to gunzip layer {digest}: {exc}") from exc
    if media_type == "application/vnd.oci.image.layer.v1.tar+zstd":
        try:
            from compression import zstd as stdlib_zstd  # type: ignore[import-not-found]

            return stdlib_zstd.decompress(raw)
        except ImportError as exc:
            raise OciAuditError(
                f"Layer {digest} uses zstd ({media_type}), which requires Python stdlib compression.zstd "
                "(or gzip layers from Buildx OCI exporter) to audit uncompressed contents."
            ) from exc
    raise OciAuditError(f"Unsupported layer mediaType for audit: {media_type!r}.")


def _audit_added_layers(
    *,
    added_layers: list[tuple[str, str, bytes, str]],
    expected_passwd_bytes: bytes,
    expected_group_bytes: bytes,
    expected_jar_sha256: str,
    role: str,
    version: str,
    forbid_aot_train: bool,
    expected_postgres_schema: str | int | None = None,
) -> JarAuditResult:
    seen_files: dict[str, tuple[int, int, int, str]] = {}
    audited_jar_result: JarAuditResult | None = None
    for layer_digest, media_type, compressed_bytes, expected_diff_id in added_layers:
        tar_bytes = _decompress_layer(compressed_bytes, media_type, layer_digest)
        actual_diff_id = sha256_digest(tar_bytes)
        if actual_diff_id != expected_diff_id:
            raise OciAuditError(
                f"Added layer {layer_digest} diff_id mismatch: config={expected_diff_id}, actual={actual_diff_id}."
            )
        try:
            with tarfile.open(fileobj=io.BytesIO(tar_bytes), mode="r:") as layer_tar:
                for member in layer_tar.getmembers():
                    raw_name = member.name
                    if raw_name in (".", "./", ""):
                        continue
                    norm = raw_name
                    while norm.startswith("./"):
                        norm = norm[2:]
                    norm = norm.rstrip("/")
                    parts = norm.split("/")
                    if not norm or norm.startswith("/") or ".." in parts:
                        raise OciAuditError(f"Added layer {layer_digest} has unsafe path {raw_name!r}.")
                    if any(p.startswith(".wh.") for p in parts):
                        raise OciAuditError(f"Added layer {layer_digest} contains forbidden whiteout {raw_name!r}.")
                    if member.issym() or member.islnk() or member.isdev() or member.isfifo():
                        raise OciAuditError(
                            f"Added layer {layer_digest} contains forbidden special entry {raw_name!r} (type={member.type!r})."
                        )
                    perm = member.mode & 0o7777
                    if perm & 0o6000:
                        raise OciAuditError(f"Added layer {layer_digest} entry {norm!r} has setuid/setgid bit.")
                    if member.isdir():
                        if norm not in _APPROVED_PARENT_DIRS:
                            raise OciAuditError(f"Added layer {layer_digest} contains unapproved directory {norm!r}.")
                        if perm & 0o0002:
                            raise OciAuditError(f"Added layer {layer_digest} directory {norm!r} is world-writable.")
                        continue
                    if not member.isreg():
                        raise OciAuditError(f"Added layer {layer_digest} entry {norm!r} is not a regular file.")
                    if norm not in _APPROVED_ADDED_FILES:
                        raise OciAuditError(f"Added layer {layer_digest} contains unapproved file {norm!r}.")
                    if norm in seen_files:
                        raise OciAuditError(f"Added layers contain duplicate write to {norm!r}.")

                    exp_uid, exp_gid, exp_mode = _APPROVED_ADDED_FILES[norm]
                    if member.uid != exp_uid or member.gid != exp_gid or perm != exp_mode:
                        raise OciAuditError(
                            f"Added layer {layer_digest} file {norm!r} metadata mismatch: "
                            f"expected {exp_uid}:{exp_gid} {oct(exp_mode)}, "
                            f"got {member.uid}:{member.gid} {oct(perm)}."
                        )
                    extracted = layer_tar.extractfile(member)
                    if extracted is None:
                        raise OciAuditError(f"Unable to stream {norm!r} from layer {layer_digest}.")

                    if norm == "etc/passwd":
                        data = extracted.read()
                        if data != expected_passwd_bytes:
                            raise OciAuditError("Added layer etc/passwd bytes do not match generated passwd.")
                        seen_files[norm] = (member.uid, member.gid, perm, sha256_bytes(data))
                    elif norm == "etc/group":
                        data = extracted.read()
                        if data != expected_group_bytes:
                            raise OciAuditError("Added layer etc/group bytes do not match generated group.")
                        seen_files[norm] = (member.uid, member.gid, perm, sha256_bytes(data))
                    elif norm == "opt/kodex/app.jar":
                        # Stream JAR into a private 0600 temp file to compute SHA-256 and run full ZIP audit.
                        with tempfile.NamedTemporaryFile(prefix="kodex-jar-audit-", suffix=".jar", delete=False) as tmp:
                            tmp_path = Path(tmp.name)
                            os.chmod(tmp_path, 0o600)
                            hasher = _stream_copy_and_hash(extracted, tmp)
                        try:
                            actual_jar_sha = hasher
                            if actual_jar_sha != expected_jar_sha256:
                                raise OciAuditError(
                                    f"Layer opt/kodex/app.jar SHA-256 {actual_jar_sha} != expected {expected_jar_sha256}."
                                )
                            audited_jar_result = audit_production_fat_jar(
                                jar_path=tmp_path,
                                role=role,
                                expected_version=version,
                                expected_jar_sha256=expected_jar_sha256,
                                forbid_aot_train=forbid_aot_train,
                                expected_postgres_schema=expected_postgres_schema,
                            )
                        finally:
                            try:
                                os.unlink(tmp_path)
                            except OSError:
                                pass
                        seen_files[norm] = (member.uid, member.gid, perm, actual_jar_sha)
        except tarfile.TarError as exc:
            raise OciAuditError(f"Corrupt tar in added layer {layer_digest}: {exc}") from exc

    missing = sorted(set(_APPROVED_ADDED_FILES) - set(seen_files))
    if missing:
        raise OciAuditError(f"Added layers are missing required files: {missing}.")
    if audited_jar_result is None:
        raise OciAuditError("Added layers did not yield an audited opt/kodex/app.jar result.")
    return audited_jar_result


def _stream_copy_and_hash(src: Any, dst: Any, chunk_size: int = 1024 * 1024) -> str:
    hasher = hashlib.sha256()
    while True:
        chunk = src.read(chunk_size)
        if not chunk:
            break
        hasher.update(chunk)
        dst.write(chunk)
    dst.flush()
    return hasher.hexdigest()


def _audit_image_config(config_obj: dict[str, Any], locked_base: LockedBaseImage, layer_digests: tuple[str, ...]) -> tuple[str, ...]:
    if not isinstance(config_obj, dict):
        raise OciAuditError("Image config must be a JSON object.")
    if config_obj.get("os") != EXPECTED_PLATFORM_OS or config_obj.get("architecture") != EXPECTED_PLATFORM_ARCH:
        raise OciAuditError(
            f"Image config platform mismatch: os={config_obj.get('os')!r}, arch={config_obj.get('architecture')!r}."
        )
    if config_obj.get("variant"):
        raise OciAuditError(f"Unexpected platform variant in amd64 config: {config_obj.get('variant')!r}.")

    cfg = config_obj.get("config")
    if not isinstance(cfg, dict):
        raise OciAuditError("Image config.config must be a JSON object.")
    if cfg.get("User") != EXPECTED_DOCKERFILE_USER:
        raise OciAuditError(f"Image User mismatch: expected {EXPECTED_DOCKERFILE_USER!r}, got {cfg.get('User')!r}.")
    if cfg.get("WorkingDir") != EXPECTED_DOCKERFILE_WORKDIR:
        raise OciAuditError(
            f"Image WorkingDir mismatch: expected {EXPECTED_DOCKERFILE_WORKDIR!r}, got {cfg.get('WorkingDir')!r}."
        )
    entrypoint = cfg.get("Entrypoint")
    if not isinstance(entrypoint, list) or tuple(entrypoint) != EXPECTED_DOCKERFILE_ENTRYPOINT:
        raise OciAuditError(
            f"Image Entrypoint mismatch: expected {list(EXPECTED_DOCKERFILE_ENTRYPOINT)!r}, got {entrypoint!r}."
        )
    cmd = cfg.get("Cmd")
    if not isinstance(cmd, list) or tuple(cmd) != EXPECTED_DOCKERFILE_CMD:
        raise OciAuditError(
            f"Image Cmd mismatch: expected {list(EXPECTED_DOCKERFILE_CMD)!r}, got {cmd!r}."
        )
    labels = cfg.get("Labels")
    if not isinstance(labels, dict) or labels.get("org.opencontainers.image.source") != EXPECTED_DOCKERFILE_LABEL_SOURCE:
        raise OciAuditError("Image missing required org.opencontainers.image.source label.")
    env_list = cfg.get("Env")
    if not isinstance(env_list, list) or EXPECTED_DOCKERFILE_ENV_HOME not in env_list:
        raise OciAuditError(f"Image Env missing {EXPECTED_DOCKERFILE_ENV_HOME!r}.")
    expected_java_home_env = f"JAVA_HOME={EXPECTED_TEMURIN_JAVA_HOME}"
    if expected_java_home_env not in env_list:
        raise OciAuditError(
            f"Image Env missing approved Temurin JRE {expected_java_home_env!r}."
        )
    expected_java_ver_env = f"JAVA_VERSION={locked_base.java_version}"
    if expected_java_ver_env not in env_list:
        raise OciAuditError(
            f"Image Env missing locked Temurin {expected_java_ver_env!r}."
        )

    rootfs = config_obj.get("rootfs")
    if not isinstance(rootfs, dict) or rootfs.get("type") != "layers":
        raise OciAuditError("Image rootfs.type must be 'layers'.")
    diff_ids_raw = rootfs.get("diff_ids")
    if not isinstance(diff_ids_raw, list) or not all(isinstance(x, str) for x in diff_ids_raw):
        raise OciAuditError("Image rootfs.diff_ids must be a list of digests.")
    diff_ids = tuple(validate_digest(d, f"diff_ids[{i}]") for i, d in enumerate(diff_ids_raw))
    if len(diff_ids) != len(layer_digests):
        raise OciAuditError(
            f"Manifest layer count ({len(layer_digests)}) != config diff_ids count ({len(diff_ids)})."
        )

    base_len = len(locked_base.layer_digests)
    if len(layer_digests) <= base_len:
        raise OciAuditError("Candidate image has no added application layers on top of locked base image.")
    if layer_digests[:base_len] != locked_base.layer_digests:
        raise OciAuditError("Candidate manifest layers do not begin with the exact locked base-image layers.")
    if diff_ids[:base_len] != locked_base.diff_ids:
        raise OciAuditError("Candidate config diff_ids do not begin with the exact locked base-image diff_ids.")

    history = config_obj.get("history")
    if not isinstance(history, list) or len(history) < locked_base.history_count:
        raise OciAuditError("Candidate config history is missing or shorter than locked base image history.")
    added_history = history[locked_base.history_count :]
    allowed_instruction_prefixes = ("ARG ", "LABEL ", "COPY ", "ENV ", "WORKDIR ", "USER ", "ENTRYPOINT ", "CMD ")
    for idx, entry in enumerate(added_history):
        if not isinstance(entry, dict):
            raise OciAuditError(f"Added history entry {idx} is not a JSON object.")
        created_by = str(entry.get("created_by", "")).strip()
        upper = created_by.upper()
        if "RUN " in upper or "/BIN/SH -C" in upper or "RUN\t" in upper:
            raise OciAuditError(f"Zero-RUN violation: added history entry {idx} executed RUN: {created_by!r}.")
        if not upper.startswith(allowed_instruction_prefixes):
            raise OciAuditError(
                f"Added history entry {idx} uses unapproved Dockerfile instruction: {created_by!r}."
            )
        if not entry.get("empty_layer", False):
            if not upper.startswith(("COPY ", "WORKDIR ")):
                raise OciAuditError(
                    f"Added non-empty layer history entry {idx} must be COPY or WORKDIR: {created_by!r}."
                )

    return diff_ids


def audit_oci_candidate(
    *,
    candidate_path: Path,
    role: str,
    version: str,
    locked_base: LockedBaseImage,
    dockerfile_sha256: str,
    expected_passwd_bytes: bytes,
    expected_group_bytes: bytes,
    expected_jar_sha256: str,
    expected_postgres_schema: str | int,
    expected_base_digest: str,
    forbid_aot_train: bool = True,
) -> AuditedOciCandidate:
    """Strictly audits a local `candidate.oci.tar` OCI Image Layout v1.1.1 before publication."""
    validate_role(role)
    validate_semver_version(version)
    _parse_strict_three_part_version(version, "version")
    _validate_expected_postgres_schema(expected_postgres_schema, version, "expected_postgres_schema")
    try:
        validate_approved_base_image_source(locked_base.repository)
        locked_base.verify_trusted_amd64_digest(expected_base_digest)
    except ValueError as exc:
        raise OciAuditError(str(exc)) from exc
    validate_sha256_hex(dockerfile_sha256, "dockerfile_sha256")
    validate_sha256_hex(expected_jar_sha256, "expected_jar_sha256")
    _require_regular_non_symlink(candidate_path, "candidate.oci.tar")

    oci_layout_raw: bytes | None = None
    index_json_raw: bytes | None = None
    blobs: dict[str, bytes] = {}
    seen_members: set[str] = set()

    try:
        with tarfile.open(candidate_path, mode="r:*") as archive:
            for member in archive.getmembers():
                raw_name = member.name
                norm = raw_name
                while norm.startswith("./"):
                    norm = norm[2:]
                norm = norm.rstrip("/")
                if not norm:
                    continue
                parts = norm.split("/")
                if norm.startswith("/") or ".." in parts:
                    raise OciAuditError(f"OCI archive contains path traversal member: {raw_name!r}.")
                if norm in seen_members:
                    raise OciAuditError(f"OCI archive contains duplicate member: {norm!r}.")
                seen_members.add(norm)

                if member.issym() or member.islnk() or member.isdev() or member.isfifo():
                    raise OciAuditError(f"OCI archive contains forbidden special member {raw_name!r}.")
                if member.isdir():
                    if norm not in ("blobs", "blobs/sha256"):
                        raise OciAuditError(f"OCI archive contains unexpected directory {norm!r}.")
                    continue
                if not member.isreg():
                    raise OciAuditError(f"OCI archive member {norm!r} is not a regular file.")

                extracted = archive.extractfile(member)
                if extracted is None:
                    raise OciAuditError(f"Could not read OCI archive member {norm!r}.")
                data = extracted.read()
                if len(data) != member.size:
                    raise OciAuditError(f"Truncated OCI archive member {norm!r}.")

                if norm == "oci-layout":
                    oci_layout_raw = data
                elif norm == "index.json":
                    index_json_raw = data
                else:
                    match = _TAR_BLOB_RE.match(norm)
                    if not match:
                        raise OciAuditError(f"OCI archive contains unexpected member outside layout spec: {norm!r}.")
                    blob_hex = match.group(1)
                    if sha256_bytes(data) != blob_hex:
                        raise OciAuditError(f"OCI blob {norm!r} SHA-256 does not match its filename.")
                    blobs[blob_hex] = data
    except tarfile.TarError as exc:
        raise OciAuditError(f"Corrupt OCI archive {candidate_path}: {exc}") from exc

    if oci_layout_raw is None or index_json_raw is None:
        raise OciAuditError("OCI archive is missing required oci-layout or index.json.")

    layout_obj = parse_strict_json(oci_layout_raw, "oci-layout")
    if not isinstance(layout_obj, dict) or layout_obj != {"imageLayoutVersion": "1.0.0"}:
        raise OciAuditError(f"Invalid oci-layout content: {layout_obj!r}.")

    # Local index.json is only the layout entry pointer, never an auto-published manifest.
    layout_index = parse_strict_json(index_json_raw, "index.json")
    if not isinstance(layout_index, dict) or layout_index.get("schemaVersion") != 2:
        raise OciAuditError("OCI layout index.json must have schemaVersion == 2.")
    top_manifests = layout_index.get("manifests")
    if not isinstance(top_manifests, list) or len(top_manifests) != 1:
        raise OciAuditError(
            f"OCI layout index.json must point to exactly 1 top-level artifact, got {len(top_manifests) if isinstance(top_manifests, list) else type(top_manifests).__name__}."
        )

    referenced_blobs: set[str] = set()
    top_desc = top_manifests[0]
    top_digest, top_media_type, top_raw = _require_descriptor_blob(
        top_desc,
        blobs,
        referenced_blobs,
        ALLOWED_MANIFEST_MEDIA_TYPES | ALLOWED_INDEX_MEDIA_TYPES,
        "index.json.manifests[0]",
    )

    if top_media_type in ALLOWED_INDEX_MEDIA_TYPES:
        top_is_index = True
        index_obj = parse_strict_json(top_raw, "top OCI index")
        if not isinstance(index_obj, dict) or index_obj.get("schemaVersion") != 2:
            raise OciAuditError("Top OCI index must have schemaVersion == 2.")
        if "subject" in index_obj or "artifactType" in index_obj:
            raise OciAuditError("Top OCI index must not carry subject or artifactType.")
        child_descs = index_obj.get("manifests")
        if not isinstance(child_descs, list) or len(child_descs) != 1:
            raise OciAuditError(
                f"Top OCI index must contain exactly 1 runnable linux/amd64 manifest (no attestations), "
                f"got {len(child_descs) if isinstance(child_descs, list) else type(child_descs).__name__}."
            )
        child_desc = child_descs[0]
        platform = child_desc.get("platform")
        if isinstance(platform, dict):
            if platform.get("os") != EXPECTED_PLATFORM_OS or platform.get("architecture") != EXPECTED_PLATFORM_ARCH:
                raise OciAuditError(f"Index child platform mismatch: {platform!r}.")
        child_digest, child_media_type, child_raw = _require_descriptor_blob(
            child_desc,
            blobs,
            referenced_blobs,
            ALLOWED_MANIFEST_MEDIA_TYPES,
            "index.manifests[0]",
        )
    else:
        top_is_index = False
        child_digest, child_media_type, child_raw = top_digest, top_media_type, top_raw

    manifest_obj = parse_strict_json(child_raw, "image manifest")
    if not isinstance(manifest_obj, dict) or manifest_obj.get("schemaVersion") != 2:
        raise OciAuditError("Image manifest must have schemaVersion == 2.")
    if "subject" in manifest_obj or "artifactType" in manifest_obj:
        raise OciAuditError("Image manifest must not carry subject or artifactType.")
    manifest_mt = manifest_obj.get("mediaType")
    if manifest_mt is not None and manifest_mt != child_media_type:
        raise OciAuditError(
            f"Manifest internal mediaType {manifest_mt!r} != descriptor mediaType {child_media_type!r}."
        )

    config_desc = manifest_obj.get("config")
    config_digest, config_media_type, config_raw = _require_descriptor_blob(
        config_desc,
        blobs,
        referenced_blobs,
        ALLOWED_CONFIG_MEDIA_TYPES,
        "manifest.config",
    )
    layers_raw = manifest_obj.get("layers")
    if not isinstance(layers_raw, list) or not layers_raw:
        raise OciAuditError("Image manifest must declare at least one layer.")

    layer_digests_list: list[str] = []
    layer_records: list[tuple[str, str, bytes]] = []
    blobs_to_upload: list[AuditedBlob] = [
        AuditedBlob(config_digest, config_media_type, len(config_raw), config_raw),
    ]
    for idx, layer_desc in enumerate(layers_raw):
        ldigest, lmt, lraw = _require_descriptor_blob(
            layer_desc,
            blobs,
            referenced_blobs,
            ALLOWED_LAYER_MEDIA_TYPES,
            f"manifest.layers[{idx}]",
        )
        layer_digests_list.append(ldigest)
        layer_records.append((ldigest, lmt, lraw))
        blobs_to_upload.append(AuditedBlob(ldigest, lmt, len(lraw), lraw))

    unreferenced = sorted(set(blobs.keys()) - referenced_blobs)
    if unreferenced:
        raise OciAuditError(f"OCI archive contains unreferenced blobs (possible hidden artifacts): {unreferenced}.")

    layer_digests = tuple(layer_digests_list)
    config_obj = parse_strict_json(config_raw, "image config")
    diff_ids = _audit_image_config(config_obj, locked_base, layer_digests)

    base_len = len(locked_base.layer_digests)
    added_layer_inputs = [
        (layer_records[i][0], layer_records[i][1], layer_records[i][2], diff_ids[i])
        for i in range(base_len, len(layer_records))
    ]
    jar_audit = _audit_added_layers(
        added_layers=added_layer_inputs,
        expected_passwd_bytes=expected_passwd_bytes,
        expected_group_bytes=expected_group_bytes,
        expected_jar_sha256=expected_jar_sha256,
        role=role,
        version=version,
        forbid_aot_train=forbid_aot_train,
        expected_postgres_schema=expected_postgres_schema,
    )

    return AuditedOciCandidate(
        candidate_path=candidate_path,
        role=role,
        version=version,
        dockerfile_sha256=dockerfile_sha256,
        passwd_sha256=sha256_bytes(expected_passwd_bytes),
        group_sha256=sha256_bytes(expected_group_bytes),
        jar_sha256=expected_jar_sha256,
        base_image=locked_base,
        top_digest=top_digest,
        top_media_type=top_media_type,
        top_is_index=top_is_index,
        top_raw_bytes=top_raw,
        child_digest=child_digest,
        child_media_type=child_media_type,
        child_raw_bytes=child_raw,
        config_digest=config_digest,
        config_media_type=config_media_type,
        layer_digests=layer_digests,
        added_layer_digests=tuple(layer_digests[base_len:]),
        blobs_to_upload=tuple(blobs_to_upload),
        web_release=jar_audit.web_release,
        postgres_schema=jar_audit.postgres_schema,
    )
