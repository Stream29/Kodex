"""Trusted base-image `/etc/passwd` and `/etc/group` extraction and minimal `kodex` generation.

Implements H1.2:
- Creates an unstarted `linux/amd64` container from the locked base image digest (`docker create`),
  never `start` or `run`.
- Copies only `/etc/passwd` and `/etc/group` via `docker cp <cid>:<path> -`, enforcing a single
  regular file <= 1 MiB and rejecting symlinks, hardlinks, extra members, and host reads.
- Always removes the temporary container by its exact container ID and fails loudly if cleanup
  cannot be confirmed.
- Preserves original lines and order, ensures trailing LF, checks `kodex` / UID 10001 / GID 10001 /
  supplementary group conflicts, and appends `kodex` only when absent (reusing one exact match).
"""

from __future__ import annotations

import io
import os
import re
import subprocess
import tarfile
from dataclasses import dataclass
from pathlib import Path

from ._oci_types import (
    EXPECTED_PLATFORM,
    KODEX_GID,
    KODEX_GROUP_LINE,
    KODEX_PASSWD_LINE,
    KODEX_UID,
    KODEX_USERNAME,
    sha256_bytes,
    split_pinned_image_reference,
)

MAX_ACCOUNT_FILE_BYTES: int = 1024 * 1024
_MAX_CP_TAR_BYTES: int = MAX_ACCOUNT_FILE_BYTES + 128 * 1024
_CONTAINER_ID_RE = re.compile(r"^[0-9a-f]{12,64}$")
_POSIX_NAME_RE = re.compile(r"^[A-Za-z0-9._-]+$")


class AccountExtractionError(RuntimeError):
    """Raised when extracting, validating, or cleaning up base-image account files fails."""


@dataclass(frozen=True)
class AccountMaterial:
    """Generated `passwd` and `group` file payloads and SHA-256 digests."""

    passwd_bytes: bytes
    group_bytes: bytes
    passwd_sha256: str
    group_sha256: str
    source_base_reference: str
    container_id: str | None
    reused_passwd_entry: bool
    reused_group_entry: bool

    def write_to_context(self, context_dir: Path) -> tuple[Path, Path]:
        """Writes `passwd` and `group` as regular files with mode 0644 into `context_dir`."""
        passwd_path = context_dir / "passwd"
        group_path = context_dir / "group"
        for target, payload in ((passwd_path, self.passwd_bytes), (group_path, self.group_bytes)):
            if target.exists() or target.is_symlink():
                raise AccountExtractionError(f"Refusing to overwrite existing context file: {target}")
            fd = os.open(target, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o644)
            try:
                with os.fdopen(fd, "wb") as handle:
                    handle.write(payload)
            except BaseException:
                try:
                    os.unlink(target)
                except OSError:
                    pass
                raise
            os.chmod(target, 0o644)
        return passwd_path, group_path


def _extract_single_regular_file_from_tar(raw_tar: bytes, expected_basename: str) -> bytes:
    if len(raw_tar) > _MAX_CP_TAR_BYTES:
        raise AccountExtractionError(
            f"docker cp archive for {expected_basename!r} exceeds maximum allowed size ({len(raw_tar)} bytes)."
        )
    try:
        with tarfile.open(fileobj=io.BytesIO(raw_tar), mode="r:") as archive:
            members = archive.getmembers()
            if len(members) != 1:
                raise AccountExtractionError(
                    f"Expected exactly 1 tar member for {expected_basename!r}, got {len(members)}."
                )
            member = members[0]
            clean_name = member.name.lstrip("./")
            if clean_name != expected_basename or "/" in clean_name or ".." in member.name.split("/"):
                raise AccountExtractionError(
                    f"Unexpected tar member name {member.name!r}; expected {expected_basename!r}."
                )
            if not member.isreg() or member.issym() or member.islnk():
                raise AccountExtractionError(
                    f"Base image {expected_basename!r} must be a regular file (type={member.type!r})."
                )
            if member.size < 0 or member.size > MAX_ACCOUNT_FILE_BYTES:
                raise AccountExtractionError(
                    f"Base image {expected_basename!r} size {member.size} exceeds 1 MiB limit."
                )
            extracted = archive.extractfile(member)
            if extracted is None:
                raise AccountExtractionError(f"Could not read regular file bytes for {expected_basename!r}.")
            data = extracted.read(MAX_ACCOUNT_FILE_BYTES + 1)
            if len(data) != member.size or len(data) > MAX_ACCOUNT_FILE_BYTES:
                raise AccountExtractionError(
                    f"Base image {expected_basename!r} read length {len(data)} did not match header size {member.size}."
                )
            return data
    except tarfile.TarError as exc:
        raise AccountExtractionError(f"Corrupt tar stream while reading {expected_basename!r}: {exc}") from exc


def _decode_account_lines(raw: bytes, label: str) -> list[str]:
    if len(raw) > MAX_ACCOUNT_FILE_BYTES:
        raise AccountExtractionError(f"{label} exceeds 1 MiB limit ({len(raw)} bytes).")
    if b"\x00" in raw or b"\r" in raw:
        raise AccountExtractionError(f"{label} contains forbidden NUL or CR bytes.")
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError as exc:
        raise AccountExtractionError(f"{label} is not valid UTF-8: {exc}") from exc
    if not text:
        raise AccountExtractionError(f"{label} must not be empty.")
    lines = text[:-1].split("\n") if text.endswith("\n") else text.split("\n")
    for idx, line in enumerate(lines, start=1):
        if not line:
            raise AccountExtractionError(f"{label} contains an empty line at line {idx}.")
        if any(ord(ch) < 0x20 or ord(ch) == 0x7F for ch in line):
            raise AccountExtractionError(f"{label} contains control characters at line {idx}.")
    return lines


def _parse_non_negative_id(raw: str, label: str, line_no: int) -> int:
    if not raw.isdigit():
        raise AccountExtractionError(f"{label} line {line_no}: expected non-negative integer ID, got {raw!r}.")
    return int(raw)


def build_passwd_bytes(base_passwd_raw: bytes) -> tuple[bytes, bool]:
    """Validates base `/etc/passwd` (7 columns) and returns `(output_bytes, reused_existing)`."""
    lines = _decode_account_lines(base_passwd_raw, "/etc/passwd")
    seen_names: set[str] = set()
    seen_uids: set[int] = set()
    exact_matches = 0

    for idx, line in enumerate(lines, start=1):
        fields = line.split(":")
        if len(fields) != 7:
            raise AccountExtractionError(f"/etc/passwd line {idx} must have 7 fields, got {len(fields)}.")
        name, _pw, uid_raw, gid_raw, _gecos, home, shell = fields
        if not _POSIX_NAME_RE.match(name):
            raise AccountExtractionError(f"/etc/passwd line {idx} has invalid username {name!r}.")
        uid = _parse_non_negative_id(uid_raw, "/etc/passwd", idx)
        gid = _parse_non_negative_id(gid_raw, "/etc/passwd", idx)
        if not home.startswith("/"):
            raise AccountExtractionError(f"/etc/passwd line {idx} home must be absolute, got {home!r}.")
        if shell and not shell.startswith("/"):
            raise AccountExtractionError(f"/etc/passwd line {idx} shell must be absolute or empty, got {shell!r}.")
        if name in seen_names:
            raise AccountExtractionError(f"/etc/passwd contains duplicate username {name!r}.")
        if uid in seen_uids:
            raise AccountExtractionError(f"/etc/passwd contains duplicate UID {uid}.")
        seen_names.add(name)
        seen_uids.add(uid)

        if line == KODEX_PASSWD_LINE:
            exact_matches += 1
            continue
        if name == KODEX_USERNAME or uid == KODEX_UID or gid == KODEX_GID:
            raise AccountExtractionError(
                f"/etc/passwd line {idx} conflicts with reserved kodex identity (10001:10001): {line!r}."
            )

    if exact_matches > 1:
        raise AccountExtractionError(f"/etc/passwd contains {exact_matches} duplicate kodex entries.")

    output_lines = list(lines)
    reused = exact_matches == 1
    if not reused:
        output_lines.append(KODEX_PASSWD_LINE)
    output_bytes = ("\n".join(output_lines) + "\n").encode("utf-8")
    if len(output_bytes) > MAX_ACCOUNT_FILE_BYTES:
        raise AccountExtractionError("Generated /etc/passwd exceeds 1 MiB limit.")
    return output_bytes, reused


def build_group_bytes(base_group_raw: bytes) -> tuple[bytes, bool]:
    """Validates base `/etc/group` (4 columns) and returns `(output_bytes, reused_existing)`."""
    lines = _decode_account_lines(base_group_raw, "/etc/group")
    seen_names: set[str] = set()
    seen_gids: set[int] = set()
    exact_matches = 0

    for idx, line in enumerate(lines, start=1):
        fields = line.split(":")
        if len(fields) != 4:
            raise AccountExtractionError(f"/etc/group line {idx} must have 4 fields, got {len(fields)}.")
        name, _pw, gid_raw, members_raw = fields
        if not _POSIX_NAME_RE.match(name):
            raise AccountExtractionError(f"/etc/group line {idx} has invalid group name {name!r}.")
        gid = _parse_non_negative_id(gid_raw, "/etc/group", idx)
        if name in seen_names:
            raise AccountExtractionError(f"/etc/group contains duplicate group name {name!r}.")
        if gid in seen_gids:
            raise AccountExtractionError(f"/etc/group contains duplicate GID {gid}.")
        seen_names.add(name)
        seen_gids.add(gid)

        members = [m for m in members_raw.split(",") if m] if members_raw else []
        if members_raw and (members_raw.startswith(",") or members_raw.endswith(",") or ",," in members_raw):
            raise AccountExtractionError(f"/etc/group line {idx} has malformed member list {members_raw!r}.")
        for member in members:
            if not _POSIX_NAME_RE.match(member):
                raise AccountExtractionError(f"/etc/group line {idx} has invalid group member {member!r}.")
            if member == KODEX_USERNAME:
                raise AccountExtractionError(
                    f"/etc/group line {idx} lists {KODEX_USERNAME!r} in supplementary group {name!r}."
                )

        if line == KODEX_GROUP_LINE:
            exact_matches += 1
            continue
        if name == KODEX_USERNAME or gid == KODEX_GID:
            raise AccountExtractionError(
                f"/etc/group line {idx} conflicts with reserved kodex group (10001): {line!r}."
            )

    if exact_matches > 1:
        raise AccountExtractionError(f"/etc/group contains {exact_matches} duplicate kodex entries.")

    output_lines = list(lines)
    reused = exact_matches == 1
    if not reused:
        output_lines.append(KODEX_GROUP_LINE)
    output_bytes = ("\n".join(output_lines) + "\n").encode("utf-8")
    if len(output_bytes) > MAX_ACCOUNT_FILE_BYTES:
        raise AccountExtractionError("Generated /etc/group exceeds 1 MiB limit.")
    return output_bytes, reused


def verify_generated_passwd_bytes(raw: bytes) -> bytes:
    """Validates an already-generated `passwd` file containing the exact `kodex` 10001:10001 record."""
    normalized, reused = build_passwd_bytes(raw)
    if not reused or normalized != raw:
        raise AccountExtractionError(
            "Supplied passwd file does not contain the exact normalized kodex (10001:10001) record."
        )
    return raw


def verify_generated_group_bytes(raw: bytes) -> bytes:
    """Validates an already-generated `group` file containing the exact `kodex` 10001 record."""
    normalized, reused = build_group_bytes(raw)
    if not reused or normalized != raw:
        raise AccountExtractionError(
            "Supplied group file does not contain the exact normalized kodex (10001) record."
        )
    return raw


def _run_docker_cp_file(docker_bin: str, container_id: str, container_path: str, basename: str) -> bytes:
    proc = subprocess.run(
        [docker_bin, "cp", f"{container_id}:{container_path}", "-"],
        check=False,
        capture_output=True,
        timeout=60,
    )
    if proc.returncode != 0:
        err = proc.stderr.decode("utf-8", errors="replace").strip()
        raise AccountExtractionError(f"docker cp {container_path} failed (exit {proc.returncode}): {err}")
    return _extract_single_regular_file_from_tar(proc.stdout, basename)


def extract_and_build_accounts(
    locked_base_reference: str,
    docker_bin: str = "docker",
) -> AccountMaterial:
    """Extracts `/etc/passwd` and `/etc/group` from an unstarted base container and appends `kodex`.

    Never starts or runs the container and never reads host account files or `/etc/shadow`.
    Removes the exact temporary container ID before returning.
    """
    split_pinned_image_reference(locked_base_reference)
    create_proc = subprocess.run(
        [docker_bin, "create", f"--platform={EXPECTED_PLATFORM}", locked_base_reference],
        check=False,
        capture_output=True,
        text=True,
        timeout=120,
    )
    if create_proc.returncode != 0:
        raise AccountExtractionError(
            f"docker create failed for {locked_base_reference} (exit {create_proc.returncode}): "
            f"{create_proc.stderr.strip()}"
        )
    container_id = create_proc.stdout.strip()
    if not _CONTAINER_ID_RE.match(container_id):
        raise AccountExtractionError(f"Unexpected container ID returned by docker create: {container_id!r}.")

    primary_error: BaseException | None = None
    passwd_bytes = b""
    group_bytes = b""
    reused_passwd = False
    reused_group = False

    try:
        base_passwd = _run_docker_cp_file(docker_bin, container_id, "/etc/passwd", "passwd")
        base_group = _run_docker_cp_file(docker_bin, container_id, "/etc/group", "group")
        passwd_bytes, reused_passwd = build_passwd_bytes(base_passwd)
        group_bytes, reused_group = build_group_bytes(base_group)
    except BaseException as exc:
        primary_error = exc
    finally:
        rm_proc = subprocess.run(
            [docker_bin, "rm", "-f", container_id],
            check=False,
            capture_output=True,
            text=True,
            timeout=60,
        )
        if rm_proc.returncode != 0:
            rm_err = rm_proc.stderr.strip()
            cleanup_exc = AccountExtractionError(
                f"Failed to remove temporary base container {container_id} (exit {rm_proc.returncode}): {rm_err}"
            )
            if primary_error is not None:
                raise cleanup_exc from primary_error
            raise cleanup_exc

    if primary_error is not None:
        raise primary_error

    return AccountMaterial(
        passwd_bytes=passwd_bytes,
        group_bytes=group_bytes,
        passwd_sha256=sha256_bytes(passwd_bytes),
        group_sha256=sha256_bytes(group_bytes),
        source_base_reference=locked_base_reference,
        container_id=container_id,
        reused_passwd_entry=reused_passwd,
        reused_group_entry=reused_group,
    )
