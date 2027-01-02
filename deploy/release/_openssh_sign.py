"""Fixed OpenSSH `ssh-keygen -Y` detached signing and verification client for H1.3, H3, and S4 §2.

Implements H1.3, H3.1, and R4-§3.1 (S4 §2.1 & §2.3) trust-root rules:
- Signable purposes (`SIGNABLE_KINDS = {"release", "operation", "recovery"}`):
  - Signing: `ssh-keygen -Y sign -f <approved_identity> -n <fixed_namespace>` over an
    executor-private `0700`/`0600` immutable byte snapshot, producing `<canonical_file>.sig`
    (`release.json.sig`, `legacy-33-whitelist.json.sig`, `plan.json.sig`, or `recovery.json.sig`).
  - Evidence roles/purposes are strictly hard-rejected by `validate_signing_kind` and all signing entrypoints.
- Verify-only external evidence purposes (`VERIFY_ONLY_EVIDENCE_ROLES`, namespace `kodex-evidence-v2`):
  - `cluster-admin` -> `kodex-evidence-admin-prod` / `kodex-evidence-admin-rehearsal`
  - `host-admin` -> `kodex-evidence-host-prod` / `kodex-evidence-host-rehearsal`
  - `observer` -> `kodex-evidence-observer-prod` / `kodex-evidence-observer-rehearsal`
  - Exposed exclusively via trusted pre-locked `verify_evidence_bytes(expected_role, mode, ...)` and
    FD-anchored slot reader `read_evidence_slot_pair(...)`.
- Full-file closed `allowed_signers` verification (`verify_allowed_signers_trust_root`):
  - Parses every non-blank, non-comment line strictly (single fixed mode principal, exact
    `namespaces="<fixed_ns>"` for `release`/`evidence` principals or exact dual-namespace set
    `namespaces="kodex-operation-v3,kodex-operation-recovery-v3"` for `kodex-operation` principals,
    canonical decoded OpenSSH public key with type/blob parity and file-wide zero key reuse, all 5
    required principals of the active mode present).
  - Rejects wildcards, negation, comma-separated principals, unexpected or unapproved namespaces,
    extra options, unknown or cross-mode principals, duplicate entries, and malformed/weak keys.
- Same-byte snapshot verification:
  - Never passes external `allowed_signers` or external `.sig` paths directly to `ssh-keygen -Y verify`.
  - Writes the exact parsed `allowed_signers` bytes and exact bounded-read signature bytes into an
    executor-private `0700` temporary directory as exclusive `0600` non-symlink snapshots, executes
    `ssh-keygen -Y verify` with scrubbed environment and bounded timeout, checks snapshot stability
    and exact key type/fingerprint match, re-checks trust-root non-rotation before returning, and
    always cleans up in `finally`.
"""

from __future__ import annotations

import base64
import hashlib
import math
import os
import re
import stat
import struct
import subprocess
import tempfile
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable

from ._oci_types import (
    canonical_json_bytes,
    parse_strict_json,
    sha256_bytes,
    validate_mode,
)

PRODUCTION_TRUST_ROOT_DIR: Path = Path("/etc/kodex-deploy")
PRODUCTION_ALLOWED_SIGNERS_PATH: Path = PRODUCTION_TRUST_ROOT_DIR / "allowed_signers"
DEFAULT_LOCKED_SSH_KEYGEN_BIN: Path = Path("/usr/bin/ssh-keygen")

SIGNABLE_KINDS: frozenset[str] = frozenset({"release", "operation", "recovery"})
NAMESPACE_BY_KIND: dict[str, str] = {
    "release": "kodex-release-v2",
    "operation": "kodex-operation-v3",
    "recovery": "kodex-operation-recovery-v3",
}
PRINCIPAL_BY_KIND_AND_MODE: dict[tuple[str, str], str] = {
    ("release", "production"): "kodex-release-prod",
    ("operation", "production"): "kodex-operation-prod",
    ("recovery", "production"): "kodex-operation-prod",
    ("release", "rehearsal"): "kodex-release-rehearsal",
    ("operation", "rehearsal"): "kodex-operation-rehearsal",
    ("recovery", "rehearsal"): "kodex-operation-rehearsal",
}
EXPECTED_FILENAME_BY_KIND: dict[str, str] = {
    "release": "release.json",
    "operation": "plan.json",
    "recovery": "recovery.json",
}
LEGACY_33_WHITELIST_FILENAME: str = "legacy-33-whitelist.json"
ALLOWED_FILENAMES_BY_KIND: dict[str, frozenset[str]] = {
    "release": frozenset({"release.json", LEGACY_33_WHITELIST_FILENAME}),
    "operation": frozenset({"plan.json"}),
    "recovery": frozenset({"recovery.json"}),
}
EXPECTED_FORMAT_BY_FILENAME: dict[str, str] = {
    "release.json": "kodex-release/v2",
    LEGACY_33_WHITELIST_FILENAME: "kodex-legacy-schema-33-whitelist/v1",
    "plan.json": "kodex-operation/v3",
    "recovery.json": "kodex-operation-recovery/v3",
}

EVIDENCE_SIGNING_NAMESPACE: str = "kodex-evidence-v2"
EVIDENCE_ENVELOPE_FILENAME: str = "receipt.json"
EVIDENCE_SIGNATURE_FILENAME: str = "receipt.json.sig"
EVIDENCE_ISSUER_ROLES: frozenset[str] = frozenset({"cluster-admin", "host-admin", "observer"})
VERIFY_ONLY_EVIDENCE_ROLES: dict[str, dict[str, str]] = {
    "cluster-admin": {
        "production": "kodex-evidence-admin-prod",
        "rehearsal": "kodex-evidence-admin-rehearsal",
    },
    "host-admin": {
        "production": "kodex-evidence-host-prod",
        "rehearsal": "kodex-evidence-host-rehearsal",
    },
    "observer": {
        "production": "kodex-evidence-observer-prod",
        "rehearsal": "kodex-evidence-observer-rehearsal",
    },
}
EVIDENCE_PRINCIPAL_BY_ROLE_AND_MODE: dict[tuple[str, str], str] = {
    (role, mode): principal
    for role, by_mode in VERIFY_ONLY_EVIDENCE_ROLES.items()
    for mode, principal in by_mode.items()
}

EXPECTED_PRINCIPAL_NAMESPACE_BY_MODE: dict[str, dict[str, str]] = {
    "production": {
        "kodex-release-prod": "kodex-release-v2",
        "kodex-operation-prod": "kodex-operation-v3,kodex-operation-recovery-v3",
        "kodex-evidence-admin-prod": EVIDENCE_SIGNING_NAMESPACE,
        "kodex-evidence-host-prod": EVIDENCE_SIGNING_NAMESPACE,
        "kodex-evidence-observer-prod": EVIDENCE_SIGNING_NAMESPACE,
    },
    "rehearsal": {
        "kodex-release-rehearsal": "kodex-release-v2",
        "kodex-operation-rehearsal": "kodex-operation-v3,kodex-operation-recovery-v3",
        "kodex-evidence-admin-rehearsal": EVIDENCE_SIGNING_NAMESPACE,
        "kodex-evidence-host-rehearsal": EVIDENCE_SIGNING_NAMESPACE,
        "kodex-evidence-observer-rehearsal": EVIDENCE_SIGNING_NAMESPACE,
    },
}

_MAX_EVIDENCE_ENVELOPE_BYTES: int = 1024 * 1024  # 1 MiB (S4 §2.3 item 2)
_MAX_SIGNATURE_FILE_BYTES: int = 64 * 1024       # 64 KiB (S4 §2.3 item 2)
_MAX_ALLOWED_SIGNERS_BYTES: int = 256 * 1024     # 256 KiB (S4 §2.3 item 2)
_DEFAULT_VERIFY_TIMEOUT_SECONDS: float = 30.0
_MAX_VERIFY_TIMEOUT_SECONDS: float = 60.0
_READ_CHUNK_BYTES: int = 64 * 1024

_O_NOFOLLOW: int = getattr(os, "O_NOFOLLOW", 0)
_O_DIRECTORY: int = getattr(os, "O_DIRECTORY", 0)
_O_CLOEXEC: int = getattr(os, "O_CLOEXEC", 0)

_SSH_SIG_BEGIN: str = "-----BEGIN SSH SIGNATURE-----"
_SSH_SIG_END: str = "-----END SSH SIGNATURE-----"
_PRINCIPAL_TOKEN_RE = re.compile(r"^[a-z0-9-]+$")
_ASCII_TOKEN_SPLIT_RE = re.compile(r"[ \t]+")
_VERIFY_GOOD_LINE_RE = re.compile(
    r'^Good "([^"]+)" signature for ([a-z0-9-]+) with ([A-Z0-9-]+) key (SHA256:[A-Za-z0-9+/]{43})$'
)
_OP_ID_RE = re.compile(r"^[a-z0-9][a-z0-9-]{1,30}[a-z0-9]$")
_FORBIDDEN_OP_IDS: frozenset[str] = frozenset({"active", "lock"})
_SLOT_NAME_RE = re.compile(r"^[1-9][0-9]*-[a-z][a-z0-9-]{1,62}$")

_SUPPORTED_OPENSSH_KEY_TYPES: frozenset[str] = frozenset(
    {
        "ssh-ed25519",
        "sk-ssh-ed25519@openssh.com",
        "ecdsa-sha2-nistp256",
        "ecdsa-sha2-nistp384",
        "ecdsa-sha2-nistp521",
        "sk-ecdsa-sha2-nistp256@openssh.com",
        "ssh-rsa",
    }
)
_ECDSA_CURVE_AND_POINT_LEN: dict[str, tuple[str, int]] = {
    "ecdsa-sha2-nistp256": ("nistp256", 65),
    "ecdsa-sha2-nistp384": ("nistp384", 97),
    "ecdsa-sha2-nistp521": ("nistp521", 133),
    "sk-ecdsa-sha2-nistp256@openssh.com": ("nistp256", 65),
}
_EXPECTED_SSH_KEYGEN_DISPLAY_TYPE: dict[str, str] = {
    "ssh-ed25519": "ED25519",
    "sk-ssh-ed25519@openssh.com": "ED25519-SK",
    "ecdsa-sha2-nistp256": "ECDSA",
    "ecdsa-sha2-nistp384": "ECDSA",
    "ecdsa-sha2-nistp521": "ECDSA",
    "sk-ecdsa-sha2-nistp256@openssh.com": "ECDSA-SK",
    "ssh-rsa": "RSA",
}


class SignatureError(RuntimeError):
    """Raised on trust-root, canonicalization, signing, or OpenSSH verification failure."""


class TrustRootError(SignatureError):
    """Raised on trust-root path, permission, or closed `allowed_signers` parsing failure."""


class TrustRootRotatedError(TrustRootError):
    """Raised when the pre-provisioned trust root rotated between snapshot capture and consumption."""


class EvidenceSlotError(SignatureError):
    """Raised when an external evidence delivery slot fails FD-anchored boundary or stability checks."""


def validate_signing_kind(kind: str) -> str:
    """Validates signable H1/H3 kinds strictly against `SIGNABLE_KINDS`; hard-rejects evidence roles."""
    if not isinstance(kind, str):
        raise SignatureError(f"Signing kind must be str, got {type(kind).__name__}.")
    if kind in EVIDENCE_ISSUER_ROLES or kind in ("evidence", "receipt", EVIDENCE_SIGNING_NAMESPACE):
        raise SignatureError(
            f"External evidence kind/role {kind!r} is verify-only and permanently forbidden in signing entrypoints."
        )
    if kind not in SIGNABLE_KINDS:
        raise SignatureError(f"Signing kind must be one of {sorted(SIGNABLE_KINDS)}, got {kind!r}.")
    return kind


def validate_evidence_role(expected_role: str) -> str:
    """Validates an external evidence issuerRole against the closed three-role verify-only table."""
    if not isinstance(expected_role, str) or expected_role not in EVIDENCE_ISSUER_ROLES:
        raise SignatureError(
            f"Evidence issuerRole must be one of {sorted(EVIDENCE_ISSUER_ROLES)}, got {expected_role!r}."
        )
    return expected_role


def derive_evidence_principal(expected_role: str, mode: str) -> str:
    """Derives the unique fixed verify-only OpenSSH principal from `(expected_role, mode)`."""
    validate_evidence_role(expected_role)
    validate_mode(mode)
    return VERIFY_ONLY_EVIDENCE_ROLES[expected_role][mode]


@dataclass(frozen=True)
class FileIdentitySnapshot:
    """Immutable POSIX file identity captured via `fstat` for same-byte stability and rotation checks."""

    dev: int
    ino: int
    size: int
    mtime_ns: int
    ctime_ns: int
    mode: int
    uid: int
    gid: int
    nlink: int
    sha256: str


@dataclass(frozen=True)
class AllowedSignerEntry:
    """Strictly parsed single-principal entry from `allowed_signers` with canonical OpenSSH public key identity."""

    line_no: int
    principal: str
    namespace: str
    key_type: str
    canonical_key_blob: bytes
    fingerprint_sha256: str


@dataclass(frozen=True)
class VerifiedTrustRootSnapshot:
    """Validated same-byte snapshot of an `allowed_signers` trust root for verify & rotation detection."""

    mode: str
    allowed_signers_path: Path
    require_root_owned_trust_root: bool
    raw_bytes: bytes
    allowed_signers_sha256: str
    file_identity: FileIdentitySnapshot
    entries_by_principal: dict[str, AllowedSignerEntry]


@dataclass(frozen=True)
class EvidenceSlotSnapshot:
    """Bounded, FD-anchored atomic read of `<evidence_root>/<OP_ID>/<slot>/{receipt.json,receipt.json.sig}`."""

    evidence_root: Path
    operation_id: str
    slot_name: str
    receipt_bytes: bytes
    signature_bytes: bytes
    receipt_sha256: str
    signature_sha256: str
    receipt_identity: FileIdentitySnapshot
    signature_identity: FileIdentitySnapshot


@dataclass(frozen=True)
class TrustRootPolicy:
    """Closed verification policy for signable H1/H3 payloads (`release`, `operation`, and `recovery`)."""

    kind: str
    mode: str
    principal: str
    namespace: str
    allowed_signers_path: Path
    require_root_owned_trust_root: bool

    def __post_init__(self) -> None:
        validate_signing_kind(self.kind)
        validate_mode(self.mode)
        if type(self.require_root_owned_trust_root) is not bool:
            raise TrustRootError("require_root_owned_trust_root must be bool.")
        expected_ns = NAMESPACE_BY_KIND[self.kind]
        expected_principal = PRINCIPAL_BY_KIND_AND_MODE[(self.kind, self.mode)]
        if self.namespace != expected_ns:
            raise SignatureError(
                f"Namespace {self.namespace!r} does not match fixed {expected_ns!r} for kind {self.kind!r}."
            )
        if self.principal != expected_principal:
            raise SignatureError(
                f"Principal {self.principal!r} does not match fixed {expected_principal!r} "
                f"for ({self.kind!r}, {self.mode!r})."
            )
        if not isinstance(self.allowed_signers_path, Path) or not self.allowed_signers_path.is_absolute():
            raise TrustRootError(
                f"allowed_signers_path must be an absolute Path, got {self.allowed_signers_path!r}."
            )
        if self.mode == "production":
            if self.allowed_signers_path != PRODUCTION_ALLOWED_SIGNERS_PATH:
                raise TrustRootError(
                    f"production mode requires fixed trust root {PRODUCTION_ALLOWED_SIGNERS_PATH}, "
                    f"got {self.allowed_signers_path}."
                )
            if not self.require_root_owned_trust_root:
                raise TrustRootError("production mode must enforce root-owned trust root permissions.")
        else:
            if _is_same_or_inside(self.allowed_signers_path, PRODUCTION_TRUST_ROOT_DIR):
                raise TrustRootError(
                    f"rehearsal mode must not share production trust root {PRODUCTION_TRUST_ROOT_DIR}."
                )

    @classmethod
    def production(cls, kind: str) -> TrustRootPolicy:
        validate_signing_kind(kind)
        return cls(
            kind=kind,
            mode="production",
            principal=PRINCIPAL_BY_KIND_AND_MODE[(kind, "production")],
            namespace=NAMESPACE_BY_KIND[kind],
            allowed_signers_path=PRODUCTION_ALLOWED_SIGNERS_PATH,
            require_root_owned_trust_root=True,
        )

    @classmethod
    def rehearsal(
        cls,
        kind: str,
        allowed_signers_path: Path,
        *,
        require_root_owned_trust_root: bool = False,
    ) -> TrustRootPolicy:
        validate_signing_kind(kind)
        return cls(
            kind=kind,
            mode="rehearsal",
            principal=PRINCIPAL_BY_KIND_AND_MODE[(kind, "rehearsal")],
            namespace=NAMESPACE_BY_KIND[kind],
            allowed_signers_path=allowed_signers_path,
            require_root_owned_trust_root=require_root_owned_trust_root,
        )


@dataclass(frozen=True)
class EvidenceTrustRootPolicy:
    """Verify-only trust-root policy for external evidence (`kodex-evidence-v2`, S4 §2.1 & §2.2).

    Enforces `require_root_owned_trust_root=True` in both production and rehearsal modes and
    cannot be passed to any signing entrypoint.
    """

    issuer_role: str
    mode: str
    principal: str
    namespace: str
    allowed_signers_path: Path
    require_root_owned_trust_root: bool = True

    def __post_init__(self) -> None:
        validate_evidence_role(self.issuer_role)
        validate_mode(self.mode)
        if type(self.require_root_owned_trust_root) is not bool:
            raise TrustRootError("require_root_owned_trust_root must be bool.")
        if not self.require_root_owned_trust_root:
            raise TrustRootError(
                "External evidence verification requires require_root_owned_trust_root=True in all modes (S4 §2.2)."
            )
        expected_principal = derive_evidence_principal(self.issuer_role, self.mode)
        if self.namespace != EVIDENCE_SIGNING_NAMESPACE:
            raise SignatureError(
                f"Evidence namespace must be fixed {EVIDENCE_SIGNING_NAMESPACE!r}, got {self.namespace!r}."
            )
        if self.principal != expected_principal:
            raise SignatureError(
                f"Evidence principal {self.principal!r} does not match fixed {expected_principal!r} "
                f"for ({self.issuer_role!r}, {self.mode!r})."
            )
        if not isinstance(self.allowed_signers_path, Path) or not self.allowed_signers_path.is_absolute():
            raise TrustRootError(
                f"allowed_signers_path must be an absolute Path, got {self.allowed_signers_path!r}."
            )
        if self.mode == "production":
            if self.allowed_signers_path != PRODUCTION_ALLOWED_SIGNERS_PATH:
                raise TrustRootError(
                    f"production evidence verification requires fixed trust root {PRODUCTION_ALLOWED_SIGNERS_PATH}, "
                    f"got {self.allowed_signers_path}."
                )
        else:
            if _is_same_or_inside(self.allowed_signers_path, PRODUCTION_TRUST_ROOT_DIR):
                raise TrustRootError(
                    f"rehearsal evidence verification must not share production trust root {PRODUCTION_TRUST_ROOT_DIR}."
                )

    @classmethod
    def for_role(
        cls,
        expected_role: str,
        mode: str,
        *,
        allowed_signers_path: Path | None = None,
        require_root_owned_trust_root: bool = True,
    ) -> EvidenceTrustRootPolicy:
        validate_evidence_role(expected_role)
        validate_mode(mode)
        if mode == "production":
            resolved_path = PRODUCTION_ALLOWED_SIGNERS_PATH if allowed_signers_path is None else allowed_signers_path
        else:
            if allowed_signers_path is None:
                raise TrustRootError("rehearsal evidence verification requires pre-provisioned allowed_signers_path.")
            resolved_path = allowed_signers_path
        return cls(
            issuer_role=expected_role,
            mode=mode,
            principal=derive_evidence_principal(expected_role, mode),
            namespace=EVIDENCE_SIGNING_NAMESPACE,
            allowed_signers_path=resolved_path,
            require_root_owned_trust_root=require_root_owned_trust_root,
        )


@dataclass(frozen=True)
class SignatureRecord:
    """Metadata produced when signing canonical `release.json`, `legacy-33-whitelist.json`, `plan.json`, or `recovery.json` with `ssh-keygen -Y sign`."""

    kind: str
    mode: str
    namespace: str
    principal: str
    payload_path: Path
    payload_sha256: str
    signature_path: Path
    signature_sha256: str

    def to_dict(self) -> dict[str, Any]:
        return {
            "kind": self.kind,
            "mode": self.mode,
            "namespace": self.namespace,
            "principal": self.principal,
            "payloadPath": str(self.payload_path),
            "payloadSha256": self.payload_sha256,
            "signaturePath": str(self.signature_path),
            "signatureSha256": self.signature_sha256,
        }


@dataclass(frozen=True)
class VerifiedSignature:
    """Outcome of a strict `ssh-keygen -Y verify` over canonical `release.json`, `legacy-33-whitelist.json`, `plan.json`, or `recovery.json` raw bytes."""

    kind: str
    mode: str
    namespace: str
    principal: str
    allowed_signers_path: Path
    payload_sha256: str
    signature_sha256: str
    key_type: str | None
    key_fingerprint: str | None

    def to_dict(self) -> dict[str, Any]:
        return {
            "verified": True,
            "kind": self.kind,
            "mode": self.mode,
            "namespace": self.namespace,
            "principal": self.principal,
            "allowedSignersPath": str(self.allowed_signers_path),
            "payloadSha256": self.payload_sha256,
            "signatureSha256": self.signature_sha256,
            "keyType": self.key_type,
            "keyFingerprint": self.key_fingerprint,
        }


@dataclass(frozen=True)
class VerifiedEvidenceSignature:
    """Outcome of a strict verify-only `kodex-evidence-v2` signature check bound to same-byte snapshots."""

    issuer_role: str
    mode: str
    namespace: str
    principal: str
    allowed_signers_path: Path
    allowed_signers_sha256: str
    receipt_sha256: str
    signature_sha256: str
    key_type: str
    key_fingerprint: str

    def to_dict(self) -> dict[str, Any]:
        return {
            "verified": True,
            "issuerRole": self.issuer_role,
            "mode": self.mode,
            "namespace": self.namespace,
            "principal": self.principal,
            "allowedSignersPath": str(self.allowed_signers_path),
            "allowedSignersSha256": self.allowed_signers_sha256,
            "receiptSha256": self.receipt_sha256,
            "signatureSha256": self.signature_sha256,
            "keyType": self.key_type,
            "keyFingerprint": self.key_fingerprint,
        }


def _is_same_or_inside(candidate: Path, base: Path) -> bool:
    for path_a, path_b in ((candidate, base), (candidate.resolve(), base.resolve())):
        try:
            path_a.relative_to(path_b)
            return True
        except ValueError:
            continue
    return False


def _ensure_canonical_json_bytes(raw: bytes, label: str, *, max_bytes: int | None = None) -> bytes:
    if not isinstance(raw, (bytes, bytearray)) or not raw:
        raise SignatureError(f"{label} must be non-empty UTF-8 bytes.")
    raw_bytes = bytes(raw)
    if max_bytes is not None and len(raw_bytes) > max_bytes:
        raise SignatureError(f"{label} size {len(raw_bytes)} exceeds limit {max_bytes}.")
    if raw_bytes.startswith(b"\xef\xbb\xbf"):
        raise SignatureError(f"{label} must not carry a UTF-8 BOM.")
    if raw_bytes.endswith(b"\n") or raw_bytes.endswith(b"\r"):
        raise SignatureError(f"{label} must not carry a trailing newline (H1.3 canonical JSON).")
    try:
        parsed = parse_strict_json(raw_bytes, label)
    except Exception as exc:
        raise SignatureError(f"{label} failed strict JSON parsing ({type(exc).__name__}).") from exc
    if not isinstance(parsed, dict):
        raise SignatureError(f"{label} must be a top-level JSON object.")
    expected = canonical_json_bytes(parsed)
    if raw_bytes != expected:
        raise SignatureError(
            f"{label} is not in H1.3 canonical JSON byte form (sha256={sha256_bytes(raw_bytes)[:16]})."
        )
    return raw_bytes


def _validate_signature_bytes(raw: bytes, label: str) -> bytes:
    if not isinstance(raw, (bytes, bytearray)) or not raw:
        raise SignatureError(f"{label} must be non-empty bytes.")
    raw_bytes = bytes(raw)
    if len(raw_bytes) > _MAX_SIGNATURE_FILE_BYTES:
        raise SignatureError(f"{label} size {len(raw_bytes)} exceeds limit {_MAX_SIGNATURE_FILE_BYTES}.")
    if raw_bytes.startswith(b"\xef\xbb\xbf") or b"\x00" in raw_bytes:
        raise SignatureError(f"{label} contains forbidden BOM or NUL byte.")
    try:
        text = raw_bytes.decode("utf-8", errors="strict")
    except UnicodeDecodeError as exc:
        raise SignatureError(f"{label} is not valid UTF-8.") from exc
    if _SSH_SIG_BEGIN not in text or _SSH_SIG_END not in text:
        raise SignatureError(f"{label} is not a valid OpenSSH armored signature.")
    return raw_bytes


def _validate_timeout_seconds(timeout_seconds: float | int) -> float:
    if type(timeout_seconds) is bool or not isinstance(timeout_seconds, (int, float)):
        raise SignatureError("timeout_seconds must be a positive finite number.")
    value = float(timeout_seconds)
    if not math.isfinite(value) or value <= 0.0:
        raise SignatureError("timeout_seconds must be positive and finite.")
    if value > _MAX_VERIFY_TIMEOUT_SECONDS:
        raise SignatureError(f"timeout_seconds exceeds cap {_MAX_VERIFY_TIMEOUT_SECONDS}.")
    return value


def _require_o_nofollow_support() -> None:
    if _O_NOFOLLOW == 0:
        raise SignatureError("Operating system does not expose O_NOFOLLOW; refusing unsafe file opens.")


def _stat_to_identity(st: os.stat_result, raw_bytes: bytes) -> FileIdentitySnapshot:
    return FileIdentitySnapshot(
        dev=st.st_dev,
        ino=st.st_ino,
        size=st.st_size,
        mtime_ns=st.st_mtime_ns,
        ctime_ns=st.st_ctime_ns,
        mode=stat.S_IMODE(st.st_mode),
        uid=st.st_uid,
        gid=st.st_gid,
        nlink=st.st_nlink,
        sha256=sha256_bytes(raw_bytes),
    )


def _stat_identity_tuple(st: os.stat_result) -> tuple[int, ...]:
    return (
        st.st_dev,
        st.st_ino,
        st.st_size,
        st.st_mtime_ns,
        st.st_ctime_ns,
        stat.S_IMODE(st.st_mode),
        st.st_uid,
        st.st_gid,
        st.st_nlink,
    )


def _open_dir_fd_stepwise(
    target_dir: Path,
    *,
    require_no_symlink_ancestors: bool,
    require_root_owned_ancestors: bool,
    label: str,
    error_cls: type[SignatureError] = TrustRootError,
) -> tuple[int, os.stat_result]:
    """Opens `target_dir` as a directory FD without following symlinks and verifies ancestor ownership."""
    _require_o_nofollow_support()
    if not isinstance(target_dir, Path) or not target_dir.is_absolute():
        raise error_cls(f"{label} must be an absolute directory Path.")
    if any(part in ("", ".", "..") or "\x00" in part for part in target_dir.parts[1:]):
        raise error_cls(f"{label} contains illegal path component.")

    if not require_no_symlink_ancestors:
        try:
            fd = os.open(str(target_dir), os.O_RDONLY | _O_DIRECTORY | _O_NOFOLLOW | _O_CLOEXEC)
        except OSError as exc:
            raise error_cls(f"Unable to open {label} without symlink traversal ({type(exc).__name__}).") from exc
        try:
            st = os.fstat(fd)
            if not stat.S_ISDIR(st.st_mode):
                raise error_cls(f"{label} is not a directory.")
            return fd, st
        except Exception:
            os.close(fd)
            raise

    cur_fd = -1
    try:
        cur_fd = os.open(target_dir.anchor, os.O_RDONLY | _O_DIRECTORY | _O_CLOEXEC)
        cur_st = os.fstat(cur_fd)
        if not stat.S_ISDIR(cur_st.st_mode):
            raise error_cls(f"Root anchor for {label} is not a directory.")
        if require_root_owned_ancestors:
            if cur_st.st_uid != 0 or (stat.S_IMODE(cur_st.st_mode) & 0o022) != 0:
                raise error_cls(f"Root anchor permissions invalid for {label}.")

        parts = target_dir.parts[1:]
        for idx, part in enumerate(parts):
            try:
                next_fd = os.open(
                    part,
                    os.O_RDONLY | _O_DIRECTORY | _O_NOFOLLOW | _O_CLOEXEC,
                    dir_fd=cur_fd,
                )
            except OSError as exc:
                raise error_cls(
                    f"Path component failed O_NOFOLLOW directory open for {label} at depth {idx + 1} "
                    f"({type(exc).__name__})."
                ) from exc
            os.close(cur_fd)
            cur_fd = next_fd
            cur_st = os.fstat(cur_fd)
            if not stat.S_ISDIR(cur_st.st_mode):
                raise error_cls(f"Path component for {label} at depth {idx + 1} is not a directory.")
            # Verify every strict ancestor (excluding final dir checked by caller's exact mode rule) is root-managed.
            if require_root_owned_ancestors and idx < len(parts) - 1:
                ancestor_mode = stat.S_IMODE(cur_st.st_mode)
                if cur_st.st_uid != 0 or (ancestor_mode & 0o022) != 0:
                    raise error_cls(
                        f"Ancestor directory at depth {idx + 1} for {label} must be root-owned and non-group/world-writable "
                        f"(got uid={cur_st.st_uid}, mode={oct(ancestor_mode)})."
                    )
        return cur_fd, cur_st
    except Exception:
        if cur_fd >= 0:
            os.close(cur_fd)
        raise


def _read_regular_file_bounded_at(
    dir_fd: int,
    filename: str,
    *,
    max_bytes: int,
    label: str,
    check_stat: Callable[[os.stat_result], None] | None = None,
    error_cls: type[SignatureError] = SignatureError,
) -> tuple[bytes, FileIdentitySnapshot]:
    """Reads a single regular non-symlink file (`st_nlink == 1`) from `dir_fd` with pre/post stability check."""
    _require_o_nofollow_support()
    if not filename or "/" in filename or "\x00" in filename or filename in (".", ".."):
        raise error_cls(f"Illegal filename for {label}.")

    fd = -1
    try:
        try:
            fd = os.open(filename, os.O_RDONLY | _O_NOFOLLOW | _O_CLOEXEC, dir_fd=dir_fd)
        except OSError as exc:
            raise error_cls(f"Unable to open {label} without symlink traversal ({type(exc).__name__}).") from exc

        st_before = os.fstat(fd)
        if not stat.S_ISREG(st_before.st_mode):
            raise error_cls(f"{label} must be a regular file.")
        if st_before.st_nlink != 1:
            raise error_cls(f"{label} must have st_nlink == 1 (got {st_before.st_nlink}).")
        if st_before.st_size <= 0 or st_before.st_size > max_bytes:
            raise error_cls(f"{label} size {st_before.st_size} is out of bounds (1..{max_bytes}).")
        if check_stat is not None:
            check_stat(st_before)

        chunks: list[bytes] = []
        total_read = 0
        while True:
            to_read = min(_READ_CHUNK_BYTES, (max_bytes + 1) - total_read)
            if to_read <= 0:
                break
            chunk = os.read(fd, to_read)
            if not chunk:
                break
            chunks.append(chunk)
            total_read += len(chunk)
            if total_read > max_bytes:
                raise error_cls(f"{label} exceeded bounded read cap {max_bytes}.")

        raw_bytes = b"".join(chunks)
        if len(raw_bytes) != st_before.st_size:
            raise error_cls(f"{label} size changed during bounded read.")

        st_after = os.fstat(fd)
        if _stat_identity_tuple(st_before) != _stat_identity_tuple(st_after):
            raise error_cls(f"{label} metadata changed during bounded read.")

        try:
            st_entry = os.lstat(filename, dir_fd=dir_fd)
        except OSError as exc:
            raise error_cls(f"{label} directory entry disappeared during read ({type(exc).__name__}).") from exc
        if not stat.S_ISREG(st_entry.st_mode) or (st_entry.st_dev, st_entry.st_ino) != (
            st_before.st_dev,
            st_before.st_ino,
        ):
            raise error_cls(f"{label} directory entry swapped during bounded read.")

        return raw_bytes, _stat_to_identity(st_before, raw_bytes)
    finally:
        if fd >= 0:
            os.close(fd)


def _read_ssh_string(blob: bytes, offset: int, label: str) -> tuple[bytes, int]:
    if offset + 4 > len(blob):
        raise TrustRootError(f"{label}: truncated OpenSSH wire length field.")
    length = struct.unpack(">I", blob[offset : offset + 4])[0]
    end = offset + 4 + length
    if end > len(blob):
        raise TrustRootError(f"{label}: truncated OpenSSH wire string.")
    return blob[offset + 4 : end], end


def _validate_positive_ssh_mpint(raw: bytes, label: str) -> int:
    if not raw:
        raise TrustRootError(f"{label}: empty OpenSSH mpint.")
    if raw[0] & 0x80:
        raise TrustRootError(f"{label}: negative OpenSSH mpint is invalid for RSA public key.")
    if raw[0] == 0x00 and (len(raw) == 1 or (raw[1] & 0x80) == 0):
        raise TrustRootError(f"{label}: non-canonical leading zero in OpenSSH mpint.")
    return int.from_bytes(raw, byteorder="big", signed=False)


def _decode_canonical_openssh_public_key(key_type: str, key_b64: str, line_no: int) -> tuple[bytes, str]:
    """Strictly decodes OpenSSH public key blob, confirms type/blob parity, and computes SHA256 fingerprint."""
    label = f"allowed_signers line {line_no}"
    if key_type not in _SUPPORTED_OPENSSH_KEY_TYPES:
        raise TrustRootError(f"{label}: unsupported or forbidden OpenSSH key type {key_type!r}.")
    if not key_b64 or not key_b64.isascii():
        raise TrustRootError(f"{label}: public key blob must be non-empty ASCII base64.")
    try:
        blob = base64.b64decode(key_b64.encode("ascii"), validate=True)
    except Exception as exc:
        raise TrustRootError(f"{label}: invalid base64 public key data.") from exc
    if base64.b64encode(blob).decode("ascii") != key_b64:
        raise TrustRootError(f"{label}: non-canonical base64 public key encoding.")

    embedded_type_bytes, offset = _read_ssh_string(blob, 0, label)
    try:
        embedded_type = embedded_type_bytes.decode("ascii")
    except UnicodeDecodeError as exc:
        raise TrustRootError(f"{label}: non-ASCII key type inside OpenSSH blob.") from exc
    if embedded_type != key_type:
        raise TrustRootError(
            f"{label}: key type mismatch between column ({key_type!r}) and decoded blob ({embedded_type!r})."
        )

    if key_type == "ssh-ed25519":
        pk, offset = _read_ssh_string(blob, offset, label)
        if len(pk) != 32:
            raise TrustRootError(f"{label}: ssh-ed25519 public key must be 32 bytes (got {len(pk)}).")
    elif key_type == "sk-ssh-ed25519@openssh.com":
        pk, offset = _read_ssh_string(blob, offset, label)
        if len(pk) != 32:
            raise TrustRootError(f"{label}: sk-ssh-ed25519 public key must be 32 bytes (got {len(pk)}).")
        app_bytes, offset = _read_ssh_string(blob, offset, label)
        if not app_bytes or not app_bytes.isascii():
            raise TrustRootError(f"{label}: sk-ssh-ed25519 application string must be non-empty ASCII.")
    elif key_type in _ECDSA_CURVE_AND_POINT_LEN:
        expected_curve, expected_point_len = _ECDSA_CURVE_AND_POINT_LEN[key_type]
        curve_bytes, offset = _read_ssh_string(blob, offset, label)
        if curve_bytes.decode("ascii", errors="replace") != expected_curve:
            raise TrustRootError(f"{label}: ECDSA curve identifier mismatches {expected_curve!r}.")
        point, offset = _read_ssh_string(blob, offset, label)
        if len(point) != expected_point_len or point[0] != 0x04:
            raise TrustRootError(f"{label}: invalid uncompressed ECDSA point encoding.")
        if key_type == "sk-ecdsa-sha2-nistp256@openssh.com":
            app_bytes, offset = _read_ssh_string(blob, offset, label)
            if not app_bytes or not app_bytes.isascii():
                raise TrustRootError(f"{label}: sk-ecdsa application string must be non-empty ASCII.")
    elif key_type == "ssh-rsa":
        e_bytes, offset = _read_ssh_string(blob, offset, label)
        n_bytes, offset = _read_ssh_string(blob, offset, label)
        exponent = _validate_positive_ssh_mpint(e_bytes, f"{label} rsa.e")
        modulus = _validate_positive_ssh_mpint(n_bytes, f"{label} rsa.n")
        if exponent < 3 or (exponent & 1) == 0:
            raise TrustRootError(f"{label}: invalid RSA public exponent.")
        if modulus.bit_length() < 2048:
            raise TrustRootError(f"{label}: RSA key below 2048 bits is forbidden.")
    else:
        raise TrustRootError(f"{label}: unsupported key type {key_type!r}.")

    if offset != len(blob):
        raise TrustRootError(f"{label}: trailing bytes after decoded OpenSSH public key.")

    fp_b64 = base64.b64encode(hashlib.sha256(blob).digest()).decode("ascii").rstrip("=")
    return blob, f"SHA256:{fp_b64}"


def _parse_allowed_signers_strict(
    raw_bytes: bytes,
    *,
    mode: str,
    signers_path: Path,
) -> dict[str, AllowedSignerEntry]:
    """Closed whole-file parser for `allowed_signers` enforcing S4 §2.3 item 1 invariants."""
    validate_mode(mode)
    if raw_bytes.startswith(b"\xef\xbb\xbf") or b"\x00" in raw_bytes or b"\r" in raw_bytes:
        raise TrustRootError(f"Trust root {signers_path} contains forbidden BOM, CR, or NUL byte.")
    try:
        raw_text = raw_bytes.decode("utf-8", errors="strict")
    except UnicodeDecodeError as exc:
        raise TrustRootError(f"Trust root {signers_path} is not valid UTF-8.") from exc

    expected_by_principal = EXPECTED_PRINCIPAL_NAMESPACE_BY_MODE[mode]
    other_mode = "rehearsal" if mode == "production" else "production"
    other_mode_principals = set(EXPECTED_PRINCIPAL_NAMESPACE_BY_MODE[other_mode].keys())

    entries_by_principal: dict[str, AllowedSignerEntry] = {}
    seen_key_blobs: dict[bytes, str] = {}
    seen_fingerprints: dict[str, str] = {}

    for line_no, raw_line in enumerate(raw_text.split("\n"), start=1):
        if any((ord(ch) < 0x20 and ch != "\t") or ord(ch) == 0x7F for ch in raw_line):
            raise TrustRootError(f"Trust root {signers_path} line {line_no} contains forbidden control character.")
        stripped = raw_line.strip(" \t")
        if not stripped or stripped.startswith("#"):
            continue
        if not stripped.isascii():
            raise TrustRootError(f"Trust root {signers_path} line {line_no} contains non-ASCII characters.")

        tokens = _ASCII_TOKEN_SPLIT_RE.split(stripped)
        if len(tokens) != 4:
            raise TrustRootError(
                f"Trust root {signers_path} line {line_no} must contain exactly 4 fields "
                f"(principal, namespaces option, key_type, key_blob); got {len(tokens)}."
            )
        principal, options_field, key_type, key_b64 = tokens

        if any(ch in principal for ch in ("*", "?", "!", ",", '"', "'")):
            raise TrustRootError(
                f"Trust root {signers_path} line {line_no} forbids wildcards, negation, or multi-principal lists."
            )
        if not _PRINCIPAL_TOKEN_RE.match(principal):
            raise TrustRootError(f"Trust root {signers_path} line {line_no} has invalid principal syntax.")
        if principal in other_mode_principals:
            raise TrustRootError(
                f"Trust root {signers_path} line {line_no} mixes cross-mode principal {principal!r} into {mode!r} mode."
            )
        if principal not in expected_by_principal:
            raise TrustRootError(
                f"Trust root {signers_path} line {line_no} contains unknown principal {principal!r}."
            )
        if principal in entries_by_principal:
            raise TrustRootError(
                f"Trust root {signers_path} line {line_no} duplicates principal {principal!r}."
            )

        expected_ns = expected_by_principal[principal]
        expected_ns_list = expected_ns.split(",")
        if not (options_field.startswith('namespaces="') and options_field.endswith('"')):
            raise TrustRootError(
                f"Trust root {signers_path} line {line_no} for {principal!r} must specify exact namespaces={expected_ns!r} "
                "with no extra options or additional namespaces."
            )
        actual_ns_list = options_field[len('namespaces="'):-1].split(",")
        if len(actual_ns_list) != len(set(actual_ns_list)) or set(actual_ns_list) != set(expected_ns_list):
            raise TrustRootError(
                f"Trust root {signers_path} line {line_no} for {principal!r} must specify exact namespaces={expected_ns!r} "
                f"with no extra options or additional namespaces."
            )

        canonical_blob, fingerprint = _decode_canonical_openssh_public_key(key_type, key_b64, line_no)
        prev_blob_owner = seen_key_blobs.get(canonical_blob)
        if prev_blob_owner is not None:
            raise TrustRootError(
                f"Trust root {signers_path} line {line_no} reuses public key across {prev_blob_owner!r} and {principal!r}."
            )
        prev_fp_owner = seen_fingerprints.get(fingerprint)
        if prev_fp_owner is not None:
            raise TrustRootError(
                f"Trust root {signers_path} line {line_no} collides key fingerprint across {prev_fp_owner!r} and {principal!r}."
            )

        seen_key_blobs[canonical_blob] = principal
        seen_fingerprints[fingerprint] = principal
        entries_by_principal[principal] = AllowedSignerEntry(
            line_no=line_no,
            principal=principal,
            namespace=expected_ns,
            key_type=key_type,
            canonical_key_blob=canonical_blob,
            fingerprint_sha256=fingerprint,
        )

    missing_principals = sorted(set(expected_by_principal.keys()) - set(entries_by_principal.keys()))
    if missing_principals:
        raise TrustRootError(
            f"Trust root {signers_path} for {mode!r} mode is missing required principal(s): {missing_principals}."
        )

    return entries_by_principal


def verify_allowed_signers_trust_root(
    policy: TrustRootPolicy | EvidenceTrustRootPolicy,
) -> VerifiedTrustRootSnapshot:
    """Validates pre-provisioned `allowed_signers` via FD-anchored `O_NOFOLLOW` open and whole-file closed parsing."""
    if not isinstance(policy, (TrustRootPolicy, EvidenceTrustRootPolicy)):
        raise TrustRootError("policy must be TrustRootPolicy or EvidenceTrustRootPolicy.")

    signers_path = policy.allowed_signers_path
    parent_path = signers_path.parent
    require_root = policy.require_root_owned_trust_root
    is_prod = policy.mode == "production"

    parent_fd, parent_st = _open_dir_fd_stepwise(
        parent_path,
        require_no_symlink_ancestors=require_root,
        require_root_owned_ancestors=require_root,
        label=f"trust-root parent ({parent_path})",
        error_cls=TrustRootError,
    )
    try:
        parent_mode = stat.S_IMODE(parent_st.st_mode)
        if require_root:
            if is_prod:
                if parent_st.st_uid != 0 or parent_st.st_gid != 0 or parent_mode != 0o755:
                    raise TrustRootError(
                        f"Production trust-root directory {parent_path} must be root:root 0755, "
                        f"got {parent_st.st_uid}:{parent_st.st_gid} {oct(parent_mode)}."
                    )
            else:
                if parent_st.st_uid != 0 or (parent_mode & 0o022) != 0:
                    raise TrustRootError(
                        f"Root-owned rehearsal trust-root directory {parent_path} must be uid=0 with no group/world write, "
                        f"got uid={parent_st.st_uid} {oct(parent_mode)}."
                    )
            if os.geteuid() != 0 and os.access(parent_path, os.W_OK):
                raise TrustRootError(f"Executor must not have write permission to trust-root directory {parent_path}.")
        else:
            if parent_mode & 0o022:
                raise TrustRootError(
                    f"Rehearsal trust-root directory {parent_path} must not be group/world writable ({oct(parent_mode)})."
                )

        def _check_file_stat(file_st: os.stat_result) -> None:
            file_mode = stat.S_IMODE(file_st.st_mode)
            if require_root:
                if is_prod:
                    if file_st.st_uid != 0 or file_st.st_gid != 0 or file_mode != 0o644:
                        raise TrustRootError(
                            f"Production allowed_signers {signers_path} must be root:root 0644, "
                            f"got {file_st.st_uid}:{file_st.st_gid} {oct(file_mode)}."
                        )
                else:
                    if file_st.st_uid != 0 or (file_mode & 0o022) != 0:
                        raise TrustRootError(
                            f"Root-owned rehearsal allowed_signers {signers_path} must be uid=0 with no group/world write, "
                            f"got uid={file_st.st_uid} {oct(file_mode)}."
                        )
                if os.geteuid() != 0 and os.access(signers_path, os.W_OK):
                    raise TrustRootError(f"Executor must not have write permission to trust root {signers_path}.")
            else:
                if file_mode & 0o022:
                    raise TrustRootError(
                        f"Rehearsal allowed_signers {signers_path} must not be group/world writable ({oct(file_mode)})."
                    )

        raw_bytes, file_identity = _read_regular_file_bounded_at(
            parent_fd,
            signers_path.name,
            max_bytes=_MAX_ALLOWED_SIGNERS_BYTES,
            label=f"allowed_signers ({signers_path})",
            check_stat=_check_file_stat,
            error_cls=TrustRootError,
        )
    finally:
        os.close(parent_fd)

    entries_by_principal = _parse_allowed_signers_strict(
        raw_bytes,
        mode=policy.mode,
        signers_path=signers_path,
    )
    entry = entries_by_principal.get(policy.principal)
    if entry is None or policy.namespace not in entry.namespace.split(","):
        raise TrustRootError(
            f"Trust root {signers_path} has no matching entry for {policy.principal!r} / {policy.namespace!r}."
        )

    return VerifiedTrustRootSnapshot(
        mode=policy.mode,
        allowed_signers_path=signers_path,
        require_root_owned_trust_root=require_root,
        raw_bytes=raw_bytes,
        allowed_signers_sha256=file_identity.sha256,
        file_identity=file_identity,
        entries_by_principal=entries_by_principal,
    )


def assert_trust_root_unchanged(
    policy: TrustRootPolicy | EvidenceTrustRootPolicy,
    expected_snapshot: VerifiedTrustRootSnapshot,
) -> VerifiedTrustRootSnapshot:
    """Re-verifies `allowed_signers` and rejects any trust-root rotation since `expected_snapshot` (S4 §2.3.4)."""
    if not isinstance(expected_snapshot, VerifiedTrustRootSnapshot):
        raise TrustRootRotatedError("expected_snapshot must be VerifiedTrustRootSnapshot.")
    current = verify_allowed_signers_trust_root(policy)
    if (
        current.mode != expected_snapshot.mode
        or current.allowed_signers_path != expected_snapshot.allowed_signers_path
        or current.file_identity != expected_snapshot.file_identity
        or current.allowed_signers_sha256 != expected_snapshot.allowed_signers_sha256
        or current.raw_bytes != expected_snapshot.raw_bytes
    ):
        raise TrustRootRotatedError(
            f"Trust root {policy.allowed_signers_path} rotated during wait/verification "
            f"(before={expected_snapshot.allowed_signers_sha256[:16]}, after={current.allowed_signers_sha256[:16]})."
        )
    return current


def read_evidence_slot_pair(
    *,
    evidence_root: Path,
    operation_id: str,
    slot_name: str,
    expected_reader_gid: int,
    require_root_owned: bool = True,
) -> EvidenceSlotSnapshot:
    """FD-anchored `O_NOFOLLOW` bounded reader for `<evidence_root>/<OP_ID>/<slot>/{receipt.json,receipt.json.sig}`."""
    if not isinstance(operation_id, str) or not _OP_ID_RE.match(operation_id) or operation_id in _FORBIDDEN_OP_IDS:
        raise EvidenceSlotError(f"Invalid operation_id for evidence slot: {operation_id!r}.")
    if not isinstance(slot_name, str) or not _SLOT_NAME_RE.match(slot_name):
        raise EvidenceSlotError(f"Invalid evidence slot directory name: {slot_name!r}.")
    if type(expected_reader_gid) is not int or expected_reader_gid < 0:
        raise EvidenceSlotError("expected_reader_gid must be a non-negative integer.")
    if type(require_root_owned) is not bool or not require_root_owned:
        raise EvidenceSlotError("Evidence delivery root must require root ownership (S4 §2.2).")

    def _check_evidence_dir_stat(st: os.stat_result, label: str) -> None:
        mode = stat.S_IMODE(st.st_mode)
        if st.st_uid != 0 or st.st_gid != expected_reader_gid or mode != 0o750:
            raise EvidenceSlotError(
                f"{label} must be root:{expected_reader_gid} 0750, got {st.st_uid}:{st.st_gid} {oct(mode)}."
            )

    def _check_evidence_file_stat(st: os.stat_result, label: str) -> None:
        mode = stat.S_IMODE(st.st_mode)
        if st.st_uid != 0 or st.st_gid != expected_reader_gid or mode != 0o640:
            raise EvidenceSlotError(
                f"{label} must be root:{expected_reader_gid} 0640, got {st.st_uid}:{st.st_gid} {oct(mode)}."
            )

    root_fd = -1
    op_fd = -1
    slot_fd = -1
    try:
        root_fd, root_st = _open_dir_fd_stepwise(
            evidence_root,
            require_no_symlink_ancestors=True,
            require_root_owned_ancestors=True,
            label="evidence_root",
            error_cls=EvidenceSlotError,
        )
        _check_evidence_dir_stat(root_st, "evidence_root")

        try:
            op_fd = os.open(operation_id, os.O_RDONLY | _O_DIRECTORY | _O_NOFOLLOW | _O_CLOEXEC, dir_fd=root_fd)
        except OSError as exc:
            raise EvidenceSlotError(f"Unable to open evidence OP_ID directory ({type(exc).__name__}).") from exc
        _check_evidence_dir_stat(os.fstat(op_fd), "evidence OP_ID directory")

        try:
            slot_fd = os.open(slot_name, os.O_RDONLY | _O_DIRECTORY | _O_NOFOLLOW | _O_CLOEXEC, dir_fd=op_fd)
        except OSError as exc:
            raise EvidenceSlotError(f"Unable to open evidence slot directory ({type(exc).__name__}).") from exc
        slot_st_before = os.fstat(slot_fd)
        _check_evidence_dir_stat(slot_st_before, "evidence slot directory")

        expected_members = {EVIDENCE_ENVELOPE_FILENAME, EVIDENCE_SIGNATURE_FILENAME}
        members_before = set(os.listdir(slot_fd))
        if members_before != expected_members:
            raise EvidenceSlotError(
                f"Evidence slot must contain exactly {sorted(expected_members)}; "
                f"got {len(members_before)} member(s)."
            )

        receipt_bytes, receipt_identity = _read_regular_file_bounded_at(
            slot_fd,
            EVIDENCE_ENVELOPE_FILENAME,
            max_bytes=_MAX_EVIDENCE_ENVELOPE_BYTES,
            label=EVIDENCE_ENVELOPE_FILENAME,
            check_stat=lambda st: _check_evidence_file_stat(st, EVIDENCE_ENVELOPE_FILENAME),
            error_cls=EvidenceSlotError,
        )
        sig_bytes, sig_identity = _read_regular_file_bounded_at(
            slot_fd,
            EVIDENCE_SIGNATURE_FILENAME,
            max_bytes=_MAX_SIGNATURE_FILE_BYTES,
            label=EVIDENCE_SIGNATURE_FILENAME,
            check_stat=lambda st: _check_evidence_file_stat(st, EVIDENCE_SIGNATURE_FILENAME),
            error_cls=EvidenceSlotError,
        )

        members_after = set(os.listdir(slot_fd))
        slot_st_after = os.fstat(slot_fd)
        slot_lstat = os.lstat(slot_name, dir_fd=op_fd)
        if (
            members_after != expected_members
            or (slot_st_before.st_dev, slot_st_before.st_ino) != (slot_st_after.st_dev, slot_st_after.st_ino)
            or (slot_lstat.st_dev, slot_lstat.st_ino) != (slot_st_before.st_dev, slot_st_before.st_ino)
        ):
            raise EvidenceSlotError("Evidence slot directory mutated or switched during bounded read.")

        return EvidenceSlotSnapshot(
            evidence_root=evidence_root,
            operation_id=operation_id,
            slot_name=slot_name,
            receipt_bytes=receipt_bytes,
            signature_bytes=sig_bytes,
            receipt_sha256=receipt_identity.sha256,
            signature_sha256=sig_identity.sha256,
            receipt_identity=receipt_identity,
            signature_identity=sig_identity,
        )
    finally:
        for fd in (slot_fd, op_fd, root_fd):
            if fd >= 0:
                os.close(fd)


def _clean_verify_env() -> dict[str, str]:
    return {
        "PATH": "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        "LANG": "C.UTF-8",
        "LC_ALL": "C.UTF-8",
    }


def _validate_locked_ssh_keygen_bin(ssh_keygen_bin: Path | str, *, require_absolute_root_owned: bool) -> str:
    if isinstance(ssh_keygen_bin, Path):
        bin_str = str(ssh_keygen_bin)
    elif isinstance(ssh_keygen_bin, str):
        bin_str = ssh_keygen_bin
    else:
        raise SignatureError("ssh_keygen_bin must be Path or str.")
    if not bin_str or any(ch in bin_str for ch in ("\x00", "\r", "\n")) or bin_str != bin_str.strip():
        raise SignatureError("ssh_keygen_bin contains forbidden whitespace or control characters.")

    if not require_absolute_root_owned:
        return bin_str

    bin_path = Path(bin_str)
    if not bin_path.is_absolute() or not bin_path.name or bin_path.name in (".", ".."):
        raise SignatureError("Pre-locked evidence verification requires an absolute ssh_keygen_bin file path.")
    parent_fd, parent_st = _open_dir_fd_stepwise(
        bin_path.parent,
        require_no_symlink_ancestors=True,
        require_root_owned_ancestors=True,
        label="ssh_keygen_bin parent",
        error_cls=SignatureError,
    )
    try:
        parent_mode = stat.S_IMODE(parent_st.st_mode)
        if parent_st.st_uid != 0 or (parent_mode & 0o022) != 0:
            raise SignatureError(
                f"Locked ssh_keygen_bin parent directory must be root-owned without group/world write "
                f"(got uid={parent_st.st_uid}, mode={oct(parent_mode)})."
            )
        fd = -1
        try:
            fd = os.open(bin_path.name, os.O_RDONLY | _O_NOFOLLOW | _O_CLOEXEC, dir_fd=parent_fd)
            st = os.fstat(fd)
        except OSError as exc:
            raise SignatureError(f"Locked ssh_keygen_bin inaccessible ({type(exc).__name__}).") from exc
        finally:
            if fd >= 0:
                os.close(fd)
        bin_mode = stat.S_IMODE(st.st_mode)
        if not stat.S_ISREG(st.st_mode):
            raise SignatureError("Locked ssh_keygen_bin must be a regular non-symlink file.")
        if st.st_uid != 0 or (bin_mode & 0o022) != 0 or (bin_mode & 0o111) == 0:
            raise SignatureError(
                f"Locked ssh_keygen_bin must be root-owned executable without group/world write "
                f"(got uid={st.st_uid}, mode={oct(bin_mode)})."
            )
    finally:
        os.close(parent_fd)
    return str(bin_path)


def _write_exclusive_snapshot(dir_fd: int, filename: str, data: bytes) -> tuple[int, ...]:
    fd = os.open(filename, os.O_WRONLY | os.O_CREAT | os.O_EXCL | _O_NOFOLLOW | _O_CLOEXEC, 0o600, dir_fd=dir_fd)
    try:
        os.fchmod(fd, 0o600)
        view = memoryview(data)
        written = 0
        while written < len(data):
            n = os.write(fd, view[written:])
            if n <= 0:
                raise SignatureError(f"Short write while staging private verification snapshot {filename}.")
            written += n
        os.fsync(fd)
        st = os.fstat(fd)
        if not stat.S_ISREG(st.st_mode) or st.st_nlink != 1 or st.st_size != len(data):
            raise SignatureError(f"Private verification snapshot {filename} failed post-write stat check.")
        return _stat_identity_tuple(st)
    finally:
        os.close(fd)


def _sanitize_diag(raw: bytes, max_len: int = 160) -> str:
    text = raw.decode("utf-8", errors="replace").replace("\r", " ").replace("\n", " ").strip()
    cleaned = "".join(ch if 0x20 <= ord(ch) <= 0x7E else "?" for ch in text)
    return cleaned[:max_len]


def _run_ssh_keygen_verify_on_snapshots(
    *,
    trust_snapshot: VerifiedTrustRootSnapshot,
    expected_principal: str,
    expected_namespace: str,
    canonical_payload_bytes: bytes,
    signature_bytes: bytes,
    ssh_keygen_bin: str,
    timeout_seconds: float,
) -> tuple[str, str]:
    """Executes `ssh-keygen -Y verify` strictly against private `0700`/`0600` same-byte snapshots."""
    _require_o_nofollow_support()
    expected_entry = trust_snapshot.entries_by_principal.get(expected_principal)
    if expected_entry is None or expected_namespace not in expected_entry.namespace.split(","):
        raise TrustRootError(
            f"Trust-root snapshot missing entry for {expected_principal!r} / {expected_namespace!r}."
        )
    expected_display_type = _EXPECTED_SSH_KEYGEN_DISPLAY_TYPE[expected_entry.key_type]

    tmp_dir_str = tempfile.mkdtemp(prefix="kodex-ssh-verify-")
    tmp_dir = Path(tmp_dir_str)
    tmp_fd = -1
    signers_name = "allowed_signers.snapshot"
    sig_name = "signature.snapshot"
    try:
        os.chmod(tmp_dir, 0o700)
        tmp_fd = os.open(tmp_dir_str, os.O_RDONLY | _O_DIRECTORY | _O_NOFOLLOW | _O_CLOEXEC)
        dir_st_before = os.fstat(tmp_fd)
        if (
            not stat.S_ISDIR(dir_st_before.st_mode)
            or dir_st_before.st_uid != os.geteuid()
            or stat.S_IMODE(dir_st_before.st_mode) != 0o700
        ):
            raise SignatureError("Private verification snapshot directory failed owner/0700 check.")

        signers_ident = _write_exclusive_snapshot(tmp_fd, signers_name, trust_snapshot.raw_bytes)
        sig_ident = _write_exclusive_snapshot(tmp_fd, sig_name, signature_bytes)

        signers_snap_path = tmp_dir / signers_name
        sig_snap_path = tmp_dir / sig_name
        cmd = [
            ssh_keygen_bin,
            "-Y",
            "verify",
            "-f",
            str(signers_snap_path),
            "-I",
            expected_principal,
            "-n",
            expected_namespace,
            "-s",
            str(sig_snap_path),
        ]
        try:
            proc = subprocess.run(
                cmd,
                input=canonical_payload_bytes,
                check=False,
                capture_output=True,
                env=_clean_verify_env(),
                timeout=timeout_seconds,
            )
        except subprocess.TimeoutExpired as exc:
            raise SignatureError(f"ssh-keygen -Y verify timed out after {timeout_seconds:.2f}s.") from exc
        except OSError as exc:
            raise SignatureError(f"ssh-keygen -Y verify execution failed ({type(exc).__name__}).") from exc

        dir_st_after = os.fstat(tmp_fd)
        signers_st_after = os.lstat(signers_name, dir_fd=tmp_fd)
        sig_st_after = os.lstat(sig_name, dir_fd=tmp_fd)
        if (
            (dir_st_before.st_dev, dir_st_before.st_ino) != (dir_st_after.st_dev, dir_st_after.st_ino)
            or stat.S_IMODE(dir_st_after.st_mode) != 0o700
            or _stat_identity_tuple(signers_st_after) != signers_ident
            or _stat_identity_tuple(sig_st_after) != sig_ident
        ):
            raise SignatureError("Private verification snapshots mutated during ssh-keygen execution.")
    finally:
        if tmp_fd >= 0:
            for name in (signers_name, sig_name):
                try:
                    os.unlink(name, dir_fd=tmp_fd)
                except FileNotFoundError:
                    pass
                except OSError:
                    pass
            os.close(tmp_fd)
        try:
            os.rmdir(tmp_dir)
        except OSError:
            pass

    if proc.returncode != 0:
        detail = _sanitize_diag(proc.stderr or proc.stdout)
        raise SignatureError(
            f"ssh-keygen -Y verify rejected signature (exit={proc.returncode}, "
            f"principal={expected_principal}, namespace={expected_namespace}, detail={detail!r})."
        )

    stdout_text = proc.stdout.decode("utf-8", errors="replace").strip()
    match = _VERIFY_GOOD_LINE_RE.fullmatch(stdout_text)
    if match is None:
        raise SignatureError(
            f"ssh-keygen -Y verify output did not match strict single-line confirmation "
            f"(principal={expected_principal}, namespace={expected_namespace})."
        )
    verified_ns, verified_principal, verified_key_type, verified_fingerprint = match.groups()
    if verified_ns != expected_namespace or verified_principal != expected_principal:
        raise SignatureError(
            f"ssh-keygen -Y verify principal/namespace mismatch "
            f"(expected={expected_principal}/{expected_namespace}, observed={verified_principal}/{verified_ns})."
        )

    if verified_key_type != expected_display_type or verified_fingerprint != expected_entry.fingerprint_sha256:
        raise SignatureError(
            f"ssh-keygen -Y verify key identity mismatch for {expected_principal!r} "
            f"(expected={expected_display_type}/{expected_entry.fingerprint_sha256}, "
            f"observed={verified_key_type}/{verified_fingerprint})."
        )

    return verified_key_type, verified_fingerprint


def _read_signature_file_bounded(signature_path: Path) -> bytes:
    if not isinstance(signature_path, Path):
        raise SignatureError("signature_path must be a Path.")
    resolved_parent = signature_path.parent if signature_path.is_absolute() else (Path.cwd() / signature_path).parent
    parent_fd, _ = _open_dir_fd_stepwise(
        resolved_parent,
        require_no_symlink_ancestors=False,
        require_root_owned_ancestors=False,
        label=f"signature parent ({resolved_parent})",
        error_cls=SignatureError,
    )
    try:
        raw, _ = _read_regular_file_bounded_at(
            parent_fd,
            signature_path.name,
            max_bytes=_MAX_SIGNATURE_FILE_BYTES,
            label=f"signature file ({signature_path.name})",
            error_cls=SignatureError,
        )
    finally:
        os.close(parent_fd)
    return _validate_signature_bytes(raw, f"signature file ({signature_path.name})")


def _clean_sign_env() -> dict[str, str]:
    env = _clean_verify_env()
    for passthrough in ("SSH_AUTH_SOCK", "SSH_ASKPASS", "SSH_ASKPASS_REQUIRE", "DISPLAY"):
        val = os.environ.get(passthrough)
        if val:
            env[passthrough] = val
    return env


def _read_payload_file_bounded(payload_path: Path) -> bytes:
    if not isinstance(payload_path, Path):
        raise SignatureError("payload_path must be a Path.")
    resolved_parent = payload_path.parent if payload_path.is_absolute() else (Path.cwd() / payload_path).parent
    parent_fd, _ = _open_dir_fd_stepwise(
        resolved_parent,
        require_no_symlink_ancestors=False,
        require_root_owned_ancestors=False,
        label=f"payload parent ({resolved_parent})",
        error_cls=SignatureError,
    )
    try:
        raw, _ = _read_regular_file_bounded_at(
            parent_fd,
            payload_path.name,
            max_bytes=_MAX_EVIDENCE_ENVELOPE_BYTES,
            label=f"payload file ({payload_path.name})",
            error_cls=SignatureError,
        )
    finally:
        os.close(parent_fd)
    return raw


def _run_ssh_keygen_sign_on_snapshot(
    *,
    canonical_payload_bytes: bytes,
    identity_key_path: Path,
    expected_namespace: str,
    ssh_keygen_bin: str,
    timeout_seconds: float = 60.0,
) -> bytes:
    """Signs exact immutable `canonical_payload_bytes` via private `0700`/`0600` snapshot (eliminating TOCTOU)."""
    _require_o_nofollow_support()
    tmp_dir_str = tempfile.mkdtemp(prefix="kodex-ssh-sign-")
    tmp_dir = Path(tmp_dir_str)
    tmp_fd = -1
    payload_name = "payload.snapshot"
    sig_name = f"{payload_name}.sig"
    try:
        os.chmod(tmp_dir, 0o700)
        tmp_fd = os.open(tmp_dir_str, os.O_RDONLY | _O_DIRECTORY | _O_NOFOLLOW | _O_CLOEXEC)
        dir_st_before = os.fstat(tmp_fd)
        if (
            not stat.S_ISDIR(dir_st_before.st_mode)
            or dir_st_before.st_uid != os.geteuid()
            or stat.S_IMODE(dir_st_before.st_mode) != 0o700
        ):
            raise SignatureError("Private signing snapshot directory failed owner/0700 check.")

        payload_ident = _write_exclusive_snapshot(tmp_fd, payload_name, canonical_payload_bytes)
        payload_snap_path = tmp_dir / payload_name
        cmd = [
            ssh_keygen_bin,
            "-Y",
            "sign",
            "-f",
            str(identity_key_path),
            "-n",
            expected_namespace,
            str(payload_snap_path),
        ]
        try:
            proc = subprocess.run(
                cmd,
                check=False,
                capture_output=True,
                env=_clean_sign_env(),
                timeout=timeout_seconds,
            )
        except subprocess.TimeoutExpired as exc:
            raise SignatureError(f"ssh-keygen -Y sign timed out after {timeout_seconds:.2f}s.") from exc
        except OSError as exc:
            raise SignatureError(f"ssh-keygen -Y sign execution failed ({type(exc).__name__}).") from exc

        if proc.returncode != 0:
            detail = _sanitize_diag(proc.stderr or proc.stdout)
            raise SignatureError(f"ssh-keygen -Y sign failed (exit {proc.returncode}): {detail}")

        dir_st_after = os.fstat(tmp_fd)
        payload_st_after = os.lstat(payload_name, dir_fd=tmp_fd)
        if (
            (dir_st_before.st_dev, dir_st_before.st_ino) != (dir_st_after.st_dev, dir_st_after.st_ino)
            or stat.S_IMODE(dir_st_after.st_mode) != 0o700
            or _stat_identity_tuple(payload_st_after) != payload_ident
        ):
            raise SignatureError("Private signing snapshot mutated during ssh-keygen execution.")

        sig_raw, _ = _read_regular_file_bounded_at(
            tmp_fd,
            sig_name,
            max_bytes=_MAX_SIGNATURE_FILE_BYTES,
            label="private signing snapshot signature",
            error_cls=SignatureError,
        )
        return _validate_signature_bytes(sig_raw, "private signing snapshot signature")
    finally:
        if tmp_fd >= 0:
            for name in (payload_name, sig_name):
                try:
                    os.unlink(name, dir_fd=tmp_fd)
                except FileNotFoundError:
                    pass
                except OSError:
                    pass
            os.close(tmp_fd)
        try:
            os.rmdir(tmp_dir)
        except OSError:
            pass


def _validate_canonical_payload_format_and_mode(
    verified_bytes: bytes,
    *,
    kind: str,
    mode: str,
    payload_label: str,
) -> dict[str, Any]:
    allowed_names = ALLOWED_FILENAMES_BY_KIND[kind]
    if payload_label == EVIDENCE_ENVELOPE_FILENAME or payload_label not in allowed_names:
        raise SignatureError(
            f"Expected payload filename in {sorted(allowed_names)} for kind {kind!r}, got {payload_label!r}."
        )
    expected_fmt = EXPECTED_FORMAT_BY_FILENAME.get(payload_label)
    if expected_fmt is None:
        raise SignatureError(f"Unsupported canonical payload label {payload_label!r}.")
    parsed_payload = parse_strict_json(verified_bytes, payload_label)
    if not isinstance(parsed_payload, dict) or parsed_payload.get("format") != expected_fmt:
        raise SignatureError(
            f"Payload {payload_label!r} format must be {expected_fmt!r}, "
            f"got {parsed_payload.get('format') if isinstance(parsed_payload, dict) else None!r}."
        )
    if "mode" in parsed_payload and parsed_payload.get("mode") != mode:
        raise SignatureError(
            f"Payload {payload_label!r} mode {parsed_payload.get('mode')!r} does not match expected mode {mode!r}."
        )
    return parsed_payload


def sign_canonical_payload(
    *,
    kind: str,
    mode: str,
    payload_path: Path,
    identity_key_path: Path,
    canonical_bytes: bytes | None = None,
    write_payload: bool | None = None,
    ssh_keygen_bin: str = "ssh-keygen",
) -> SignatureRecord:
    """Signs canonical `release.json`, `legacy-33-whitelist.json`, `plan.json`, or `recovery.json` via `ssh-keygen -Y sign`.

    Strictly restricted to `SIGNABLE_KINDS = {"release", "operation", "recovery"}`; external evidence
    purposes and `receipt.json` are permanently rejected. Always signs the exact immutable
    `verified_bytes` snapshot inside an executor-private `0700`/`0600` directory and computes both
    payload and signature SHA-256 over those same immutable bytes (zero TOCTOU re-read).
    """
    validate_signing_kind(kind)
    validate_mode(mode)
    allowed_names = ALLOWED_FILENAMES_BY_KIND[kind]
    if payload_path.name == EVIDENCE_ENVELOPE_FILENAME or payload_path.name not in allowed_names:
        raise SignatureError(
            f"Expected payload filename in {sorted(allowed_names)} for kind {kind!r}, got {payload_path.name!r}."
        )
    if payload_path.is_symlink():
        raise SignatureError(f"Refusing to sign symlink payload: {payload_path}")

    if identity_key_path.is_symlink() or not identity_key_path.is_file():
        raise SignatureError(f"Approved signing identity must be a regular non-symlink file: {identity_key_path}")
    if not identity_key_path.name.endswith(".pub"):
        key_mode = stat.S_IMODE(os.lstat(identity_key_path).st_mode)
        if key_mode & 0o077:
            raise SignatureError(
                f"Private signing identity {identity_key_path} must not be group/world accessible ({oct(key_mode)})."
            )

    if canonical_bytes is not None:
        verified_bytes = _ensure_canonical_json_bytes(canonical_bytes, payload_path.name)
    else:
        verified_bytes = _ensure_canonical_json_bytes(_read_payload_file_bounded(payload_path), payload_path.name)

    _validate_canonical_payload_format_and_mode(
        verified_bytes,
        kind=kind,
        mode=mode,
        payload_label=payload_path.name,
    )

    should_write_payload = (
        write_payload
        if write_payload is not None
        else (canonical_bytes is not None and not payload_path.exists())
    )
    if should_write_payload:
        payload_path.parent.mkdir(parents=True, exist_ok=True)
        fd = os.open(payload_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | _O_NOFOLLOW | _O_CLOEXEC, 0o600)
        try:
            os.fchmod(fd, 0o600)
            handle = os.fdopen(fd, "wb")
            fd = -1
            with handle:
                handle.write(verified_bytes)
                handle.flush()
                os.fsync(handle.fileno())
        finally:
            if fd >= 0:
                os.close(fd)

    sig_path = payload_path.with_name(f"{payload_path.name}.sig")
    if sig_path.is_symlink():
        raise SignatureError(f"Refusing symlink signature destination: {sig_path}")
    if sig_path.exists():
        raise SignatureError(f"Signature file already exists; refusing to overwrite: {sig_path}")

    namespace = NAMESPACE_BY_KIND[kind]
    principal = PRINCIPAL_BY_KIND_AND_MODE[(kind, mode)]
    keygen_cmd = _validate_locked_ssh_keygen_bin(ssh_keygen_bin, require_absolute_root_owned=False)
    sig_raw = _run_ssh_keygen_sign_on_snapshot(
        canonical_payload_bytes=verified_bytes,
        identity_key_path=identity_key_path,
        expected_namespace=namespace,
        ssh_keygen_bin=keygen_cmd,
        timeout_seconds=60.0,
    )

    sig_path.parent.mkdir(parents=True, exist_ok=True)
    sig_fd = os.open(sig_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | _O_NOFOLLOW | _O_CLOEXEC, 0o600)
    try:
        os.fchmod(sig_fd, 0o600)
        sig_handle = os.fdopen(sig_fd, "wb")
        sig_fd = -1
        with sig_handle:
            sig_handle.write(sig_raw)
            sig_handle.flush()
            os.fsync(sig_handle.fileno())
    finally:
        if sig_fd >= 0:
            os.close(sig_fd)

    return SignatureRecord(
        kind=kind,
        mode=mode,
        namespace=namespace,
        principal=principal,
        payload_path=payload_path,
        payload_sha256=sha256_bytes(verified_bytes),
        signature_path=sig_path,
        signature_sha256=sha256_bytes(sig_raw),
    )


def verify_canonical_payload(
    *,
    policy: TrustRootPolicy,
    canonical_bytes: bytes,
    signature_path: Path,
    ssh_keygen_bin: str = "ssh-keygen",
    timeout_seconds: float = _MAX_VERIFY_TIMEOUT_SECONDS,
    payload_label: str | None = None,
) -> VerifiedSignature:
    """Verifies detached `.sig` over canonical `release.json`/`legacy-33-whitelist.json`/`plan.json`/`recovery.json` bytes via same-byte snapshots."""
    if not isinstance(policy, TrustRootPolicy):
        raise SignatureError("verify_canonical_payload requires TrustRootPolicy (kind='release'|'operation'|'recovery').")
    bounded_timeout = _validate_timeout_seconds(timeout_seconds)
    keygen_cmd = _validate_locked_ssh_keygen_bin(ssh_keygen_bin, require_absolute_root_owned=False)

    trust_snapshot = verify_allowed_signers_trust_root(policy)
    label = payload_label if payload_label is not None else EXPECTED_FILENAME_BY_KIND[policy.kind]
    if label == EVIDENCE_ENVELOPE_FILENAME or label not in ALLOWED_FILENAMES_BY_KIND[policy.kind]:
        raise SignatureError(
            f"payload_label {label!r} is not permitted for kind {policy.kind!r} "
            f"(allowed={sorted(ALLOWED_FILENAMES_BY_KIND[policy.kind])})."
        )
    verified_bytes = _ensure_canonical_json_bytes(canonical_bytes, label)
    _validate_canonical_payload_format_and_mode(
        verified_bytes,
        kind=policy.kind,
        mode=policy.mode,
        payload_label=label,
    )
    sig_raw = _read_signature_file_bounded(signature_path)

    key_type, key_fingerprint = _run_ssh_keygen_verify_on_snapshots(
        trust_snapshot=trust_snapshot,
        expected_principal=policy.principal,
        expected_namespace=policy.namespace,
        canonical_payload_bytes=verified_bytes,
        signature_bytes=sig_raw,
        ssh_keygen_bin=keygen_cmd,
        timeout_seconds=bounded_timeout,
    )
    assert_trust_root_unchanged(policy, trust_snapshot)

    return VerifiedSignature(
        kind=policy.kind,
        mode=policy.mode,
        namespace=policy.namespace,
        principal=policy.principal,
        allowed_signers_path=policy.allowed_signers_path,
        payload_sha256=sha256_bytes(verified_bytes),
        signature_sha256=sha256_bytes(sig_raw),
        key_type=key_type,
        key_fingerprint=key_fingerprint,
    )


def verify_evidence_bytes(
    expected_role: str,
    mode: str,
    *,
    receipt_bytes: bytes,
    signature_bytes: bytes,
    allowed_signers_path: Path | None = None,
    expected_trust_root_snapshot: VerifiedTrustRootSnapshot | None = None,
    ssh_keygen_bin: Path | str = DEFAULT_LOCKED_SSH_KEYGEN_BIN,
    timeout_seconds: float = _DEFAULT_VERIFY_TIMEOUT_SECONDS,
    require_root_owned_trust_root: bool = True,
) -> VerifiedEvidenceSignature:
    """Verify-only external evidence signature check for trusted pre-locked H3 callers (`operation_evidence.py`).

    Derives the unique fixed `-I` principal and `-n kodex-evidence-v2` namespace strictly from
    `(expected_role, mode)` without trusting any field inside `receipt_bytes`. Runs `ssh-keygen -Y verify`
    exclusively on same-byte private `0700`/`0600` snapshots and rejects any trust-root rotation.
    """
    policy = EvidenceTrustRootPolicy.for_role(
        expected_role,
        mode,
        allowed_signers_path=allowed_signers_path,
        require_root_owned_trust_root=require_root_owned_trust_root,
    )
    bounded_timeout = _validate_timeout_seconds(timeout_seconds)
    keygen_cmd = _validate_locked_ssh_keygen_bin(ssh_keygen_bin, require_absolute_root_owned=True)

    verified_receipt_bytes = _ensure_canonical_json_bytes(
        receipt_bytes,
        EVIDENCE_ENVELOPE_FILENAME,
        max_bytes=_MAX_EVIDENCE_ENVELOPE_BYTES,
    )
    verified_sig_bytes = _validate_signature_bytes(signature_bytes, EVIDENCE_SIGNATURE_FILENAME)

    if expected_trust_root_snapshot is not None:
        trust_snapshot = assert_trust_root_unchanged(policy, expected_trust_root_snapshot)
    else:
        trust_snapshot = verify_allowed_signers_trust_root(policy)

    key_type, key_fingerprint = _run_ssh_keygen_verify_on_snapshots(
        trust_snapshot=trust_snapshot,
        expected_principal=policy.principal,
        expected_namespace=policy.namespace,
        canonical_payload_bytes=verified_receipt_bytes,
        signature_bytes=verified_sig_bytes,
        ssh_keygen_bin=keygen_cmd,
        timeout_seconds=bounded_timeout,
    )
    assert_trust_root_unchanged(policy, trust_snapshot)

    return VerifiedEvidenceSignature(
        issuer_role=policy.issuer_role,
        mode=policy.mode,
        namespace=policy.namespace,
        principal=policy.principal,
        allowed_signers_path=policy.allowed_signers_path,
        allowed_signers_sha256=trust_snapshot.allowed_signers_sha256,
        receipt_sha256=sha256_bytes(verified_receipt_bytes),
        signature_sha256=sha256_bytes(verified_sig_bytes),
        key_type=key_type,
        key_fingerprint=key_fingerprint,
    )


__all__ = [
    "ALLOWED_FILENAMES_BY_KIND",
    "DEFAULT_LOCKED_SSH_KEYGEN_BIN",
    "EVIDENCE_ENVELOPE_FILENAME",
    "EVIDENCE_ISSUER_ROLES",
    "EVIDENCE_PRINCIPAL_BY_ROLE_AND_MODE",
    "EVIDENCE_SIGNATURE_FILENAME",
    "EVIDENCE_SIGNING_NAMESPACE",
    "EXPECTED_FILENAME_BY_KIND",
    "EXPECTED_FORMAT_BY_FILENAME",
    "EXPECTED_PRINCIPAL_NAMESPACE_BY_MODE",
    "LEGACY_33_WHITELIST_FILENAME",
    "NAMESPACE_BY_KIND",
    "PRINCIPAL_BY_KIND_AND_MODE",
    "PRODUCTION_ALLOWED_SIGNERS_PATH",
    "PRODUCTION_TRUST_ROOT_DIR",
    "SIGNABLE_KINDS",
    "VERIFY_ONLY_EVIDENCE_ROLES",
    "AllowedSignerEntry",
    "EvidenceSlotError",
    "EvidenceSlotSnapshot",
    "EvidenceTrustRootPolicy",
    "FileIdentitySnapshot",
    "SignatureError",
    "SignatureRecord",
    "TrustRootError",
    "TrustRootPolicy",
    "TrustRootRotatedError",
    "VerifiedEvidenceSignature",
    "VerifiedSignature",
    "VerifiedTrustRootSnapshot",
    "assert_trust_root_unchanged",
    "derive_evidence_principal",
    "read_evidence_slot_pair",
    "sign_canonical_payload",
    "validate_evidence_role",
    "validate_signing_kind",
    "verify_allowed_signers_trust_root",
    "verify_canonical_payload",
    "verify_evidence_bytes",
]
