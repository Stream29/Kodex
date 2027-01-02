"""Shared constants, immutable descriptors, and strict validators for H1.2 OCI delivery."""

from __future__ import annotations

import hashlib
import json
import math
import re
from dataclasses import dataclass
from pathlib import Path
from typing import Any

# Fixed runtime & image contract constants (H1.2 / H1.3).
EXPECTED_PLATFORM_OS: str = "linux"
EXPECTED_PLATFORM_ARCH: str = "amd64"
EXPECTED_PLATFORM: str = f"{EXPECTED_PLATFORM_OS}/{EXPECTED_PLATFORM_ARCH}"
EXPECTED_JAVA_MAJOR: int = 25

DEFAULT_BASE_IMAGE_HOST: str = "registry-1.docker.io"
DEFAULT_BASE_IMAGE_NAME: str = "library/eclipse-temurin"
DEFAULT_BASE_IMAGE_TAG: str = "25-jre-noble"
APPROVED_BASE_IMAGE_HOSTS: frozenset[str] = frozenset({
    "registry-1.docker.io",
    "index.docker.io",
    "docker.io",
})
APPROVED_BASE_IMAGE_REPO_PATH: str = "library/eclipse-temurin"
APPROVED_BASE_IMAGE_REPOSITORIES: frozenset[str] = frozenset({
    "docker.io/library/eclipse-temurin",
})
EXPECTED_TEMURIN_JAVA_HOME: str = "/opt/java/openjdk"
_APPROVED_TEMURIN_25_JRE_TAG_RE = re.compile(
    r"^25(?:\.[0-9]+(?:\.[0-9]+)?(?:_[0-9]+)?)?-jre-(?:noble|jammy)$",
    re.ASCII,
)

EXPECTED_DOCKERFILE_LABEL_SOURCE: str = "https://github.com/Stream29/Kodex"
EXPECTED_DOCKERFILE_ENV_HOME: str = "HOME=/var/lib/kodex"
EXPECTED_DOCKERFILE_WORKDIR: str = "/var/lib/kodex"
EXPECTED_DOCKERFILE_USER: str = "10001:10001"
EXPECTED_DOCKERFILE_ENTRYPOINT: tuple[str, ...] = (
    "java",
    "-Duser.home=/var/lib/kodex",
    "-Djava.io.tmpdir=/tmp",
)
EXPECTED_DOCKERFILE_CMD: tuple[str, ...] = (
    "-jar",
    "/opt/kodex/app.jar",
    "--help",
)

KODEX_USERNAME: str = "kodex"
KODEX_UID: int = 10001
KODEX_GID: int = 10001
KODEX_PASSWD_LINE: str = "kodex:x:10001:10001:Kodex:/var/lib/kodex:/usr/sbin/nologin"
KODEX_GROUP_LINE: str = "kodex:x:10001:"

PRODUCTION_REGISTRY_PREFIX: str = "ghcr.io/stream29"
ROLE_REPOSITORY_NAMES: dict[str, str] = {
    "cloud": "kodex-cloud-backend",
    "admin": "kodex-admin-backend",
}
ALLOWED_MODES: frozenset[str] = frozenset({"production", "rehearsal"})

# Closed OCI/Docker mediaType whitelists (rejects attestations, SBOMs, unknown referrers).
OCI_IMAGE_INDEX_MEDIA_TYPE: str = "application/vnd.oci.image.index.v1+json"
OCI_IMAGE_MANIFEST_MEDIA_TYPE: str = "application/vnd.oci.image.manifest.v1+json"
DOCKER_MANIFEST_LIST_MEDIA_TYPE: str = "application/vnd.docker.distribution.manifest.list.v2+json"
DOCKER_MANIFEST_V2_MEDIA_TYPE: str = "application/vnd.docker.distribution.manifest.v2+json"
OCI_IMAGE_CONFIG_MEDIA_TYPE: str = "application/vnd.oci.image.config.v1+json"
DOCKER_IMAGE_CONFIG_MEDIA_TYPE: str = "application/vnd.docker.container.image.v1+json"

ALLOWED_INDEX_MEDIA_TYPES: frozenset[str] = frozenset({
    OCI_IMAGE_INDEX_MEDIA_TYPE,
})
ALLOWED_BASE_INDEX_MEDIA_TYPES: frozenset[str] = frozenset({
    OCI_IMAGE_INDEX_MEDIA_TYPE,
    DOCKER_MANIFEST_LIST_MEDIA_TYPE,
})
ALLOWED_MANIFEST_MEDIA_TYPES: frozenset[str] = frozenset({
    OCI_IMAGE_MANIFEST_MEDIA_TYPE,
    DOCKER_MANIFEST_V2_MEDIA_TYPE,
})
ALLOWED_CONFIG_MEDIA_TYPES: frozenset[str] = frozenset({
    OCI_IMAGE_CONFIG_MEDIA_TYPE,
    DOCKER_IMAGE_CONFIG_MEDIA_TYPE,
})
ALLOWED_LAYER_MEDIA_TYPES: frozenset[str] = frozenset({
    "application/vnd.oci.image.layer.v1.tar+gzip",
    "application/vnd.oci.image.layer.v1.tar",
    "application/vnd.oci.image.layer.v1.tar+zstd",
    "application/vnd.docker.image.rootfs.diff.tar.gzip",
})

_INT32_MAX: int = 2_147_483_647
_SHA256_HEX_RE = re.compile(r"^[0-9a-f]{64}$")
_DIGEST_RE = re.compile(r"^sha256:([0-9a-f]{64})$")
_SEMVER_THREE_PART_RE = re.compile(r"^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$", re.ASCII)
_BUILD_ID_RE = re.compile(r"^[a-z0-9](?:[a-z0-9-]{0,38}[a-z0-9])?$")
_REGISTRY_PREFIX_RE = re.compile(
    r"^[a-z0-9](?:[a-z0-9._-]*[a-z0-9])?(?::[0-9]{1,5})?(?:/[a-z0-9]+(?:[._-][a-z0-9]+)*)*$"
)
_REPO_REF_WITH_DIGEST_RE = re.compile(
    r"^([a-z0-9](?:[a-z0-9._-]*[a-z0-9])?(?::[0-9]{1,5})?(?:/[a-z0-9]+(?:[._-][a-z0-9]+)*)+)@(sha256:[0-9a-f]{64})$"
)


def sha256_bytes(data: bytes) -> str:
    """Returns lowercase 64-hex SHA-256 of raw bytes."""
    return hashlib.sha256(data).hexdigest()


def sha256_digest(data: bytes) -> str:
    """Returns canonical `sha256:<64-hex>` digest of raw bytes."""
    return f"sha256:{sha256_bytes(data)}"


def sha256_file(path: Path, chunk_size: int = 1024 * 1024) -> str:
    """Streams a regular file and returns lowercase 64-hex SHA-256."""
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        while True:
            chunk = handle.read(chunk_size)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def validate_sha256_hex(value: str, label: str = "sha256") -> str:
    if not isinstance(value, str) or not _SHA256_HEX_RE.match(value):
        raise ValueError(f"{label} must be lowercase 64-hex SHA-256, got {value!r}.")
    return value


def validate_digest(value: str, label: str = "digest") -> str:
    if not isinstance(value, str) or not _DIGEST_RE.match(value):
        raise ValueError(f"{label} must match sha256:<64-hex>, got {value!r}.")
    return value


def digest_hex(digest: str, label: str = "digest") -> str:
    validate_digest(digest, label=label)
    return digest.split(":", 1)[1]


def validate_role(role: str) -> str:
    if role not in ROLE_REPOSITORY_NAMES:
        raise ValueError(f"role must be one of {sorted(ROLE_REPOSITORY_NAMES)}, got {role!r}.")
    return role


def validate_mode(mode: str) -> str:
    if mode not in ALLOWED_MODES:
        raise ValueError(f"mode must be one of {sorted(ALLOWED_MODES)}, got {mode!r}.")
    return mode


def validate_semver_version(version: str) -> str:
    if type(version) is not str or not version.isascii():
        raise ValueError(f"version must be a strict ASCII three-part numeric SemVer (X.Y.Z), got {version!r}.")
    match = _SEMVER_THREE_PART_RE.match(version)
    if not match:
        raise ValueError(f"version must be a three-part numeric SemVer (X.Y.Z), got {version!r}.")
    for idx, part in enumerate(match.groups(), start=1):
        val = int(part)
        if val < 0 or val > _INT32_MAX:
            raise ValueError(f"version segment {idx} overflows Int32 (0..{_INT32_MAX}): {version!r}.")
    return version


def validate_build_id(build_id: str) -> str:
    if not isinstance(build_id, str) or not _BUILD_ID_RE.match(build_id):
        raise ValueError(
            f"buildId must be 1..40 lowercase alphanumeric chars with internal hyphens only, got {build_id!r}."
        )
    return build_id


def validate_registry_prefix(registry: str, mode: str) -> str:
    validate_mode(mode)
    if not isinstance(registry, str) or not _REGISTRY_PREFIX_RE.match(registry):
        raise ValueError(f"Invalid registry prefix: {registry!r}.")
    if mode == "production":
        if registry != PRODUCTION_REGISTRY_PREFIX:
            raise ValueError(
                f"production mode requires registry {PRODUCTION_REGISTRY_PREFIX!r}, got {registry!r}."
            )
    else:
        if registry == PRODUCTION_REGISTRY_PREFIX or registry.startswith(f"{PRODUCTION_REGISTRY_PREFIX}/"):
            raise ValueError(
                f"rehearsal mode must use an isolated registry prefix, never production {PRODUCTION_REGISTRY_PREFIX!r}."
            )
    return registry


def derive_repository(registry: str, role: str, mode: str) -> str:
    """Derives `<registry>/<fixed-role-repo>` under strict H1.3 mode rules."""
    clean_registry = validate_registry_prefix(registry, mode)
    clean_role = validate_role(role)
    return f"{clean_registry}/{ROLE_REPOSITORY_NAMES[clean_role]}"


def format_image_tag(version: str, build_id: str) -> str:
    """Formats immutable H1.2 image tag `<version>-<buildId>`."""
    return f"{validate_semver_version(version)}-{validate_build_id(build_id)}"


def split_pinned_image_reference(reference: str) -> tuple[str, str]:
    """Splits a pinned `<registry>/<name>@sha256:<hex>` reference into `(repository, digest)`.

    Rejects unpinned tags or bare digests so a base image digest is never guessed or omitted.
    """
    if not isinstance(reference, str):
        raise ValueError(f"Pinned image reference must be a string, got {type(reference).__name__}.")
    match = _REPO_REF_WITH_DIGEST_RE.match(reference)
    if not match:
        raise ValueError(
            f"Image reference must be explicitly pinned as <registry>/<repo>@sha256:<64-hex>, got {reference!r}."
        )
    return match.group(1), match.group(2)


def validate_approved_base_image_source(
    repository: str,
    *,
    allowed_repositories: frozenset[str] = APPROVED_BASE_IMAGE_REPOSITORIES,
) -> str:
    """Enforces that a Java 25 base image originates strictly from an approved Eclipse Temurin JRE repository."""
    if not isinstance(repository, str) or repository not in allowed_repositories:
        raise ValueError(
            f"Base image repository {repository!r} is not in approved Temurin 25 JRE repositories "
            f"{sorted(allowed_repositories)}."
        )
    return repository


def validate_approved_base_image_reference(reference: str) -> str:
    """Validates an Eclipse Temurin 25 JRE manifest reference (approved 25-jre tag or pinned sha256 digest)."""
    if not isinstance(reference, str) or not reference:
        raise ValueError(f"Base image reference must be a non-empty string, got {reference!r}.")
    if reference.startswith("sha256:"):
        return validate_digest(reference, "base image reference digest")
    if not _APPROVED_TEMURIN_25_JRE_TAG_RE.match(reference):
        raise ValueError(
            f"Base image tag {reference!r} is not an approved Eclipse Temurin 25 JRE tag "
            "(expected e.g. '25-jre-noble' or '25.x.y_z-jre-noble', or an explicit sha256:<64-hex> digest)."
        )
    return reference


def validate_temurin_java_25_version(java_version: str, label: str = "java_version") -> str:
    """Validates a Temurin Java 25 version string (accepts e.g. '25', '25.0.1+8', or 'jdk-25.0.1+8')."""
    if not isinstance(java_version, str) or not java_version.strip():
        raise ValueError(f"{label} must be a non-empty Java {EXPECTED_JAVA_MAJOR} version string.")
    raw = java_version.strip()
    normalized = raw[4:] if raw.startswith("jdk-") else raw
    if not (
        normalized == str(EXPECTED_JAVA_MAJOR)
        or normalized.startswith(f"{EXPECTED_JAVA_MAJOR}.")
        or normalized.startswith(f"{EXPECTED_JAVA_MAJOR}+")
    ):
        raise ValueError(
            f"{label} must represent Java {EXPECTED_JAVA_MAJOR}, got {java_version!r}."
        )
    return raw


def split_registry_and_repo_path(repository: str) -> tuple[str, str]:
    """Splits `<host[:port]>/<repo/path>` into `(host_with_port, repo_path)`."""
    if "/" not in repository:
        raise ValueError(f"Repository must include explicit registry host and path, got {repository!r}.")
    host, repo_path = repository.split("/", 1)
    if not host or not repo_path or "//" in repo_path or repo_path.startswith("/") or repo_path.endswith("/"):
        raise ValueError(f"Invalid repository coordinate: {repository!r}.")
    return host, repo_path


def canonical_json_bytes(obj: Any) -> bytes:
    """Encodes H1.3 canonical UTF-8 JSON without trailing newline, rejecting non-finite numbers."""
    text = json.dumps(
        obj,
        sort_keys=True,
        ensure_ascii=False,
        separators=(",", ":"),
        allow_nan=False,
    )
    return text.encode("utf-8")


def _reject_duplicate_object_keys(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"Duplicate JSON object key: {key!r}.")
        result[key] = value
    return result


def _reject_non_finite_constant(token: str) -> Any:
    raise ValueError(f"Non-finite JSON numeric constant is forbidden: {token!r}.")


def _reject_non_finite_float(raw: str) -> float:
    value = float(raw)
    if not math.isfinite(value):
        raise ValueError(f"Non-finite JSON float is forbidden: {raw!r}.")
    return value


def parse_strict_json(raw: bytes | str, label: str = "JSON") -> Any:
    """Parses UTF-8 JSON while rejecting duplicate object keys and NaN/Infinity constants."""
    text = raw.decode("utf-8") if isinstance(raw, (bytes, bytearray)) else raw
    try:
        return json.loads(
            text,
            object_pairs_hook=_reject_duplicate_object_keys,
            parse_constant=_reject_non_finite_constant,
            parse_float=_reject_non_finite_float,
        )
    except ValueError as exc:
        raise ValueError(f"Invalid {label}: {exc}") from exc


@dataclass(frozen=True)
class LockedBaseImage:
    """Verified platform-locked `linux/amd64` Java 25 base image manifest & layer identity."""

    reference: str
    manifest_digest: str
    config_digest: str
    layer_digests: tuple[str, ...]
    diff_ids: tuple[str, ...]
    history_count: int
    java_version: str

    def __post_init__(self) -> None:
        ref_repo, ref_digest = split_pinned_image_reference(self.reference)
        validate_approved_base_image_source(ref_repo)
        validate_digest(self.manifest_digest, "manifest_digest")
        if ref_digest != self.manifest_digest:
            raise ValueError(
                f"LockedBaseImage reference digest {ref_digest} does not match manifest_digest {self.manifest_digest}."
            )
        validate_digest(self.config_digest, "config_digest")
        if not self.layer_digests:
            raise ValueError("LockedBaseImage.layer_digests must not be empty.")
        if len(self.layer_digests) != len(self.diff_ids):
            raise ValueError("LockedBaseImage layer_digests and diff_ids lengths must match.")
        for idx, d in enumerate(self.layer_digests):
            validate_digest(d, f"layer_digests[{idx}]")
        for idx, d in enumerate(self.diff_ids):
            validate_digest(d, f"diff_ids[{idx}]")
        if self.history_count < 0:
            raise ValueError("LockedBaseImage.history_count must be non-negative.")
        validate_temurin_java_25_version(self.java_version, "LockedBaseImage.java_version")

    @property
    def repository(self) -> str:
        ref_repo, _ = split_pinned_image_reference(self.reference)
        return ref_repo

    def verify_trusted_amd64_digest(self, expected_manifest_digest: str) -> None:
        """Verifies this locked base image matches the approved Temurin source and trusted linux/amd64 digest."""
        validate_approved_base_image_source(self.repository)
        clean_expected = validate_digest(expected_manifest_digest, "expected_base_digest")
        if self.manifest_digest != clean_expected:
            raise ValueError(
                f"LockedBaseImage linux/amd64 manifest digest {self.manifest_digest} "
                f"does not match trusted expected_base_digest {clean_expected}."
            )

    def to_dict(self) -> dict[str, Any]:
        return {
            "reference": self.reference,
            "manifestDigest": self.manifest_digest,
            "configDigest": self.config_digest,
            "layerDigests": list(self.layer_digests),
            "diffIds": list(self.diff_ids),
            "historyCount": self.history_count,
            "javaVersion": self.java_version,
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> LockedBaseImage:
        expected_keys = {
            "reference",
            "manifestDigest",
            "configDigest",
            "layerDigests",
            "diffIds",
            "historyCount",
            "javaVersion",
        }
        if not isinstance(data, dict) or set(data.keys()) != expected_keys:
            raise ValueError(f"LockedBaseImage JSON must have exact keys {sorted(expected_keys)}.")
        layer_digests = data["layerDigests"]
        diff_ids = data["diffIds"]
        history_count = data["historyCount"]
        if not isinstance(layer_digests, list) or not all(isinstance(x, str) for x in layer_digests):
            raise ValueError("LockedBaseImage.layerDigests must be a list of strings.")
        if not isinstance(diff_ids, list) or not all(isinstance(x, str) for x in diff_ids):
            raise ValueError("LockedBaseImage.diffIds must be a list of strings.")
        if type(history_count) is not int:
            raise ValueError("LockedBaseImage.historyCount must be an integer.")
        return cls(
            reference=data["reference"],
            manifest_digest=data["manifestDigest"],
            config_digest=data["configDigest"],
            layer_digests=tuple(layer_digests),
            diff_ids=tuple(diff_ids),
            history_count=history_count,
            java_version=data["javaVersion"],
        )


@dataclass(frozen=True)
class ImageDescriptorRecord:
    """H1.3 `images.{cloud|admin}` descriptor structure."""

    repository: str
    digest: str
    child_digest: str
    config_digest: str
    jar_sha256: str

    def __post_init__(self) -> None:
        split_registry_and_repo_path(self.repository)
        validate_digest(self.digest, "digest")
        validate_digest(self.child_digest, "child_digest")
        validate_digest(self.config_digest, "config_digest")
        validate_sha256_hex(self.jar_sha256, "jar_sha256")

    def to_dict(self) -> dict[str, Any]:
        return {
            "repository": self.repository,
            "digest": self.digest,
            "childDigest": self.child_digest,
            "configDigest": self.config_digest,
            "jarSha256": self.jar_sha256,
        }


@dataclass(frozen=True)
class RuntimeDescriptorRecord:
    """H1.3 `runtime` descriptor structure."""

    base_image_digest: str
    dockerfile_sha256: str
    passwd_sha256: str
    group_sha256: str
    platform: str = EXPECTED_PLATFORM
    java: int = EXPECTED_JAVA_MAJOR

    def __post_init__(self) -> None:
        if self.platform != EXPECTED_PLATFORM:
            raise ValueError(f"RuntimeDescriptorRecord.platform must be {EXPECTED_PLATFORM!r}.")
        if self.java != EXPECTED_JAVA_MAJOR:
            raise ValueError(f"RuntimeDescriptorRecord.java must be {EXPECTED_JAVA_MAJOR}.")
        validate_digest(self.base_image_digest, "base_image_digest")
        validate_sha256_hex(self.dockerfile_sha256, "dockerfile_sha256")
        validate_sha256_hex(self.passwd_sha256, "passwd_sha256")
        validate_sha256_hex(self.group_sha256, "group_sha256")

    def to_dict(self) -> dict[str, Any]:
        return {
            "platform": self.platform,
            "java": self.java,
            "baseImageDigest": self.base_image_digest,
            "dockerfileSha256": self.dockerfile_sha256,
            "passwdSha256": self.passwd_sha256,
            "groupSha256": self.group_sha256,
        }
