"""H1.3 canonical OSS object manifest normalization and SHA-256 computation.

Implements H1.3:
- Projects each raw OSS object entry strictly to
  `{key, rawSha256, wireSize, contentType, contentEncoding}` from either legacy receipt
  snake_case (`raw_sha256`, `wire_size`, `content_type`, `content_encoding`) or already-normalized
  camelCase keys, without including receipt timestamps, buckets, floating-point MB, or local paths.
- Requires `contentEncoding` to be explicitly present as `null` (`None`) or `"gzip"`.
- Rejects missing fields, mixed key spellings, duplicate keys, invalid SHA-256 digests, negative
  or non-integer sizes, dry-run receipts, and version or object-count mismatches.
- Sorts entries strictly by `key.encode("utf-8")` ascending and hashes the H1.3 canonical JSON
  array (`canonical_json_bytes`).
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any

from ._oci_types import (
    canonical_json_bytes,
    parse_strict_json,
    sha256_bytes,
    validate_semver_version,
    validate_sha256_hex,
)

ALLOWED_OSS_CONTENT_ENCODINGS: frozenset[str | None] = frozenset({None, "gzip"})


class OssManifestError(ValueError):
    """Raised when an OSS upload or read-back receipt violates H1.3 normalization rules."""


@dataclass(frozen=True)
class NormalizedOssObject:
    """Single canonical OSS object record participating in `ossManifestSha256`."""

    key: str
    raw_sha256: str
    wire_size: int
    content_type: str
    content_encoding: str | None

    def __post_init__(self) -> None:
        if not isinstance(self.key, str) or not self.key or any(ch in self.key for ch in ("\x00", "\r", "\n")):
            raise OssManifestError(f"OSS object key must be a non-empty single-line string, got {self.key!r}.")
        validate_sha256_hex(self.raw_sha256, f"OSS object {self.key!r} rawSha256")
        if type(self.wire_size) is not int or self.wire_size < 0:
            raise OssManifestError(
                f"OSS object {self.key!r} wireSize must be a non-negative integer, got {self.wire_size!r}."
            )
        if (
            not isinstance(self.content_type, str)
            or not self.content_type.strip()
            or any(ch in self.content_type for ch in ("\x00", "\r", "\n"))
        ):
            raise OssManifestError(
                f"OSS object {self.key!r} contentType must be a non-blank single-line string, got {self.content_type!r}."
            )
        if self.content_encoding not in ALLOWED_OSS_CONTENT_ENCODINGS:
            raise OssManifestError(
                f"OSS object {self.key!r} contentEncoding must be null or 'gzip', got {self.content_encoding!r}."
            )

    def to_dict(self) -> dict[str, Any]:
        return {
            "key": self.key,
            "rawSha256": self.raw_sha256,
            "wireSize": self.wire_size,
            "contentType": self.content_type,
            "contentEncoding": self.content_encoding,
        }


@dataclass(frozen=True)
class NormalizedOssManifest:
    """Canonical UTF-8 byte-sorted OSS object array and its SHA-256."""

    version: str | None
    objects: tuple[NormalizedOssObject, ...]
    canonical_bytes: bytes
    oss_manifest_sha256: str

    @property
    def object_count(self) -> int:
        return len(self.objects)

    def to_dict(self) -> dict[str, Any]:
        payload: dict[str, Any] = {
            "objectCount": self.object_count,
            "ossManifestSha256": self.oss_manifest_sha256,
            "objects": [entry.to_dict() for entry in self.objects],
        }
        if self.version is not None:
            payload["version"] = self.version
        return payload


def _extract_required_field(
    raw_entry: dict[str, Any],
    snake_key: str,
    camel_key: str,
    entry_label: str,
) -> Any:
    has_snake = snake_key in raw_entry
    has_camel = camel_key in raw_entry
    if has_snake and has_camel:
        if snake_key != camel_key:
            raise OssManifestError(
                f"{entry_label} specifies both {snake_key!r} and {camel_key!r}; refusing ambiguous input."
            )
        return raw_entry[snake_key]
    if has_snake:
        return raw_entry[snake_key]
    if has_camel:
        return raw_entry[camel_key]
    raise OssManifestError(f"{entry_label} is missing required field {snake_key!r} / {camel_key!r}.")


def normalize_oss_objects(
    source: dict[str, Any] | list[dict[str, Any]],
    *,
    expected_version: str | None = None,
    expected_object_count: int | None = None,
) -> NormalizedOssManifest:
    """Normalizes OSS upload/read-back objects and computes H1.3 `ossManifestSha256`.

    Accepts either an OSS receipt dict containing `objects` (and optional `dry_run`/`dryRun`,
    `version`, `object_count`/`objectCount`) or a raw list of object entries.
    """
    if expected_version is not None:
        validate_semver_version(expected_version)
    if expected_object_count is not None:
        if type(expected_object_count) is not int or expected_object_count <= 0:
            raise OssManifestError(
                f"expected_object_count must be a positive integer, got {expected_object_count!r}."
            )

    observed_version: str | None = None
    declared_count: int | None = None

    if isinstance(source, dict):
        for dry_key in ("dry_run", "dryRun"):
            if dry_key in source:
                dry_val = source[dry_key]
                if type(dry_val) is not bool:
                    raise OssManifestError(f"OSS receipt field {dry_key!r} must be a boolean, got {dry_val!r}.")
                if dry_val:
                    raise OssManifestError("Refusing dry-run OSS receipt for canonical manifest hash.")
        if "version" in source and source["version"] is not None:
            raw_ver = source["version"]
            if not isinstance(raw_ver, str):
                raise OssManifestError(f"OSS receipt version must be a string, got {raw_ver!r}.")
            observed_version = validate_semver_version(raw_ver)
            if expected_version is not None and observed_version != expected_version:
                raise OssManifestError(
                    f"OSS receipt version {observed_version!r} does not match expected {expected_version!r}."
                )
        for count_key in ("object_count", "objectCount"):
            if count_key in source and source[count_key] is not None:
                raw_count = source[count_key]
                if type(raw_count) is not int or raw_count < 0:
                    raise OssManifestError(f"OSS receipt {count_key!r} must be a non-negative integer.")
                if declared_count is not None and declared_count != raw_count:
                    raise OssManifestError("OSS receipt contains conflicting object_count and objectCount.")
                declared_count = raw_count
        if "objects" not in source or not isinstance(source["objects"], list):
            raise OssManifestError("OSS receipt must contain an 'objects' JSON array.")
        raw_objects = source["objects"]
    elif isinstance(source, list):
        raw_objects = source
    else:
        raise OssManifestError(f"OSS source must be a JSON object or array, got {type(source).__name__}.")

    if not raw_objects:
        raise OssManifestError("OSS objects list must not be empty.")

    if declared_count is not None and len(raw_objects) != declared_count:
        raise OssManifestError(
            f"OSS receipt object count mismatch: declared {declared_count}, actual {len(raw_objects)}."
        )
    if expected_object_count is not None and len(raw_objects) != expected_object_count:
        raise OssManifestError(
            f"OSS object count {len(raw_objects)} does not match expected {expected_object_count}."
        )

    normalized: list[NormalizedOssObject] = []
    seen_keys: set[str] = set()
    for idx, entry in enumerate(raw_objects):
        label = f"objects[{idx}]"
        if not isinstance(entry, dict):
            raise OssManifestError(f"{label} must be a JSON object.")
        key = _extract_required_field(entry, "key", "key", label)
        raw_sha = _extract_required_field(entry, "raw_sha256", "rawSha256", label)
        wire_size = _extract_required_field(entry, "wire_size", "wireSize", label)
        content_type = _extract_required_field(entry, "content_type", "contentType", label)
        content_encoding = _extract_required_field(entry, "content_encoding", "contentEncoding", label)

        record = NormalizedOssObject(
            key=key,
            raw_sha256=raw_sha,
            wire_size=wire_size,
            content_type=content_type,
            content_encoding=content_encoding,
        )
        if record.key in seen_keys:
            raise OssManifestError(f"Duplicate OSS object key: {record.key!r}.")
        seen_keys.add(record.key)
        normalized.append(record)

    normalized.sort(key=lambda item: item.key.encode("utf-8"))
    canonical = canonical_json_bytes([item.to_dict() for item in normalized])
    digest_hex = sha256_bytes(canonical)

    return NormalizedOssManifest(
        version=observed_version or expected_version,
        objects=tuple(normalized),
        canonical_bytes=canonical,
        oss_manifest_sha256=digest_hex,
    )


def normalize_oss_receipt_bytes(
    raw_json: bytes | str,
    *,
    expected_version: str | None = None,
    expected_object_count: int | None = None,
) -> NormalizedOssManifest:
    """Strictly parses an OSS receipt JSON payload and returns its canonical H1.3 normalization."""
    parsed = parse_strict_json(raw_json, "OSS receipt JSON")
    return normalize_oss_objects(
        parsed,
        expected_version=expected_version,
        expected_object_count=expected_object_count,
    )
