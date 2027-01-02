#!/usr/bin/env python3
"""H1.2 + HU39 §1 zero-RUN Java 25 OCI image packaging, unified V/D auditing, and Distribution API CLI.

Supports:
- `inspect-base`: resolve/verify a locked `linux/amd64` Java 25 base image manifest (no fabricated digests).
- `extract-accounts`: extract `/etc/passwd` & `/etc/group` from an unstarted base container and add `kodex`.
- `build-candidate`: build `candidate.oci.tar` in a private 0700 dir via locked Buildx and audit unified V/D, Web R, & BIN17.
- `audit-candidate`: audit an existing `candidate.oci.tar` + production Fat JAR (unified V/D, Web R, & BIN17) prior to publication.
- `publish`: re-audit and publish exact raw blobs/manifest/index bytes via OCI Distribution HTTP API.
- `reconcile`: read-only reconciliation of an interrupted upload by original `buildId` and digest.
- `verify-readback`: zero-credential anonymous read-back of published manifest, child, config, and layers
  (never infers postgresSchema D from image tags).
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import sys
from pathlib import Path
from typing import Any

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
    from release._accounts import (
        AccountMaterial,
        extract_and_build_accounts,
        verify_generated_group_bytes,
        verify_generated_passwd_bytes,
    )
    from release._oci_audit import audit_oci_candidate, build_oci_candidate, verify_dockerfile_jvm
    from release._oci_distribution import (
        PublicationAmbiguousError,
        TagConflictError,
        inspect_base_image,
        publish_oci_candidate,
        reconcile_publication,
        verify_remote_readback,
    )
    from release._oci_types import (
        APPROVED_BASE_IMAGE_HOSTS,
        APPROVED_BASE_IMAGE_REPO_PATH,
        DEFAULT_BASE_IMAGE_HOST,
        DEFAULT_BASE_IMAGE_NAME,
        DEFAULT_BASE_IMAGE_TAG,
        LockedBaseImage,
        canonical_json_bytes,
        parse_strict_json,
        sha256_bytes,
    )
    from release._openssh_sign import TrustRootPolicy
    from release.manifest import (
        ALLOWED_LEGACY_33_PURPOSES,
        LEGACY_POSTGRES_SCHEMA_INT,
        LegacySchema33WhitelistEntry,
        load_legacy_33_whitelist_file,
        read_kodex_version_file,
        resolve_postgres_schema_chain,
    )
else:
    from ._accounts import (
        AccountMaterial,
        extract_and_build_accounts,
        verify_generated_group_bytes,
        verify_generated_passwd_bytes,
    )
    from ._oci_audit import audit_oci_candidate, build_oci_candidate, verify_dockerfile_jvm
    from ._oci_distribution import (
        PublicationAmbiguousError,
        TagConflictError,
        inspect_base_image,
        publish_oci_candidate,
        reconcile_publication,
        verify_remote_readback,
    )
    from ._oci_types import (
        APPROVED_BASE_IMAGE_HOSTS,
        APPROVED_BASE_IMAGE_REPO_PATH,
        DEFAULT_BASE_IMAGE_HOST,
        DEFAULT_BASE_IMAGE_NAME,
        DEFAULT_BASE_IMAGE_TAG,
        LockedBaseImage,
        canonical_json_bytes,
        parse_strict_json,
        sha256_bytes,
    )
    from ._openssh_sign import TrustRootPolicy
    from .manifest import (
        ALLOWED_LEGACY_33_PURPOSES,
        LEGACY_POSTGRES_SCHEMA_INT,
        LegacySchema33WhitelistEntry,
        load_legacy_33_whitelist_file,
        read_kodex_version_file,
        resolve_postgres_schema_chain,
    )


def _default_dockerfile_path() -> Path:
    return Path(__file__).resolve().parent.parent / "docker" / "Dockerfile.jvm"


def _load_locked_base(path: Path) -> LockedBaseImage:
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"locked base JSON must be a regular file: {path}")
    data = parse_strict_json(path.read_bytes(), "locked base JSON")
    if not isinstance(data, dict):
        raise ValueError("locked base JSON must be a JSON object.")
    return LockedBaseImage.from_dict(data)


def _read_secret_file(path: Path) -> str:
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"Credential file must be a regular file: {path}")
    st = path.stat()
    if st.st_mode & 0o077:
        raise ValueError(f"Credential file {path} must not be group/world readable (mode={oct(st.st_mode & 0o777)}).")
    secret = path.read_text(encoding="utf-8").strip()
    if not secret:
        raise ValueError(f"Credential file {path} is empty.")
    return secret


def _resolve_push_secret(args: argparse.Namespace) -> str | None:
    if getattr(args, "token_file", None) is not None:
        return _read_secret_file(Path(args.token_file))
    token_env = getattr(args, "token_env", None)
    if token_env:
        val = os.environ.get(token_env)
        if not val:
            raise ValueError(f"Environment variable {token_env!r} is unset or empty.")
        return val
    return None


def _emit_json(payload: dict[str, Any], output_path: Path | None = None, canonical: bool = False) -> None:
    if canonical:
        raw = canonical_json_bytes(payload)
    else:
        raw = (json.dumps(payload, indent=2, sort_keys=True, ensure_ascii=False, allow_nan=False) + "\n").encode("utf-8")
    if output_path is not None:
        if output_path.is_symlink():
            raise ValueError(f"Refusing to write JSON to symlink: {output_path}")
        output_path.parent.mkdir(parents=True, exist_ok=True)
        fd = os.open(output_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "wb") as handle:
            handle.write(raw)
        os.chmod(output_path, 0o600)
    else:
        sys.stdout.buffer.write(raw)
        if not raw.endswith(b"\n"):
            sys.stdout.buffer.write(b"\n")


def _read_verified_account_bytes(path: Path, kind: str) -> bytes:
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"{kind} file must be a regular non-symlink file: {path}")
    raw = path.read_bytes()
    if kind == "passwd":
        return verify_generated_passwd_bytes(raw)
    return verify_generated_group_bytes(raw)


def _legacy_policy_from_args(args: argparse.Namespace) -> TrustRootPolicy:
    mode: str | None = getattr(args, "mode", None)
    rehearsal_signers: str | None = getattr(args, "rehearsal_allowed_signers", None)
    if mode == "production":
        if rehearsal_signers is not None:
            raise ValueError(
                "production mode forbids overriding the fixed /etc/kodex-deploy/allowed_signers trust root."
            )
        return TrustRootPolicy.production("release")
    if mode == "rehearsal":
        if not rehearsal_signers:
            raise ValueError("rehearsal legacy-33 verification requires --rehearsal-allowed-signers.")
        return TrustRootPolicy.rehearsal("release", Path(rehearsal_signers))
    raise ValueError("--legacy-postgres-schema-33 requires explicit --mode (production or rehearsal).")


def _resolve_expected_postgres_schema_args(
    args: argparse.Namespace,
) -> tuple[str | int, tuple[LegacySchema33WhitelistEntry, ...] | None]:
    """Resolves trusted unified V (`Kodex/version.txt`) and explicit DBXYZ sparse D (`to-*/edge.sql`) or signed PG33.

    Never returns `(None, None)`: omitting both canonical `--expected-postgres-schema` and
    signed `--legacy-postgres-schema-33` is strictly rejected, and `--version` must match `Kodex/version.txt`.
    """
    kodex_repo_raw: str | None = getattr(args, "kodex_repo", None)
    if not kodex_repo_raw:
        raise ValueError("--kodex-repo is required to verify Kodex/version.txt (V) and sparse schema chain (D).")
    kodex_repo = Path(kodex_repo_raw)
    if kodex_repo.is_symlink() or not kodex_repo.is_dir():
        raise ValueError(f"--kodex-repo must be an existing non-symlink directory: {kodex_repo}")

    repo_version, _ = read_kodex_version_file(kodex_repo / "version.txt")
    if args.version != repo_version:
        raise ValueError(
            f"--version={args.version!r} does not match Kodex/version.txt={repo_version!r} "
            "(Kodex/version.txt is the sole unified version V)."
        )

    schema_str: str | None = getattr(args, "expected_postgres_schema", None)
    legacy_33: bool = bool(getattr(args, "legacy_postgres_schema_33", False))
    whitelist_raw: str | None = getattr(args, "legacy_33_whitelist", None)
    whitelist_sig_raw: str | None = getattr(args, "legacy_33_whitelist_signature", None)
    purpose_raw: str | None = getattr(args, "legacy_33_purpose", None)
    if schema_str is not None and legacy_33:
        raise ValueError("--expected-postgres-schema and --legacy-postgres-schema-33 are mutually exclusive.")
    if schema_str is None and not legacy_33:
        raise ValueError(
            "Explicit schema identity is required: pass either --expected-postgres-schema <X.Y.Z> matching "
            "scripts/maintenance/to-*/edge.sql or signed --legacy-postgres-schema-33 (omitting both is forbidden)."
        )
    if (whitelist_raw is not None or whitelist_sig_raw is not None or purpose_raw is not None) and not legacy_33:
        raise ValueError(
            "--legacy-33-whitelist, --legacy-33-whitelist-signature, and --legacy-33-purpose require "
            "--legacy-postgres-schema-33."
        )
    if legacy_33:
        if not whitelist_raw or not whitelist_sig_raw:
            raise ValueError(
                "--legacy-postgres-schema-33 requires signed --legacy-33-whitelist and "
                "--legacy-33-whitelist-signature (legacy integer 33 is never enabled unsigned or by version range)."
            )
        if not purpose_raw or not getattr(args, "product_commit", None) or not getattr(args, "build_kodex_commit", None):
            raise ValueError(
                "--legacy-postgres-schema-33 requires explicit --legacy-33-purpose, --product-commit, "
                "and --build-kodex-commit matching the signed legacy-33 whitelist original."
            )
        maintenance_dir = kodex_repo / "scripts" / "maintenance"
        if maintenance_dir.is_dir() and not maintenance_dir.is_symlink():
            to_entries = sorted(p.name for p in maintenance_dir.iterdir() if p.name.startswith("to-"))
            if to_entries:
                raise ValueError(
                    f"--legacy-postgres-schema-33 contradicts canonical structural edge directories {to_entries} in {kodex_repo}."
                )
        policy = _legacy_policy_from_args(args)
        whitelist = load_legacy_33_whitelist_file(
            Path(whitelist_raw),
            signature_path=Path(whitelist_sig_raw),
            policy=policy,
            ssh_keygen_bin=getattr(args, "ssh_keygen_bin", "ssh-keygen"),
        )
        return LEGACY_POSTGRES_SCHEMA_INT, whitelist

    assert schema_str is not None
    chain = resolve_postgres_schema_chain(kodex_repo, expected_application_version=repo_version)
    if schema_str != chain.postgres_schema:
        raise ValueError(
            f"--expected-postgres-schema={schema_str!r} does not match structural edge chain terminal "
            f"D={chain.postgres_schema!r} in {kodex_repo}."
        )
    return chain.postgres_schema, None


def _require_legacy_33_whitelist_match(
    whitelist: tuple[LegacySchema33WhitelistEntry, ...],
    *,
    role: str,
    version: str,
    jar_sha256: str,
    mode: str,
    purpose: str,
    product_commit: str,
    build_kodex_commit: str,
) -> LegacySchema33WhitelistEntry:
    """Verifies a signed legacy-33 whitelist entry matches mode, purpose, version, both commits, and role JAR SHA-256."""
    for entry in whitelist:
        if entry.matches_role_asset(
            mode=mode,
            purpose=purpose,
            role=role,
            version=version,
            product_commit=product_commit,
            build_kodex_commit=build_kodex_commit,
            jar_sha256=jar_sha256,
        ):
            return entry
    raise ValueError(
        f"Legacy integer postgresSchema={LEGACY_POSTGRES_SCHEMA_INT} rejected for role={role!r}, "
        f"mode={mode!r}, purpose={purpose!r}, version={version!r}, productCommit={product_commit!r}, "
        f"buildKodexCommit={build_kodex_commit!r}, jarSha256={jar_sha256}: "
        "no signed legacy-33 whitelist entry matches."
    )


def _cmd_inspect_base(args: argparse.Namespace) -> int:
    locked = inspect_base_image(
        base_host=args.base_host,
        base_repo_path=args.base_repo,
        reference=args.reference,
        expected_amd64_digest=args.expected_amd64_digest,
        allow_insecure_http=args.allow_insecure_http,
        trusted_auth_hosts=frozenset(args.trusted_auth_host) if args.trusted_auth_host else None,
        ca_bundle_path=Path(args.ca_bundle) if args.ca_bundle else None,
    )
    _emit_json(locked.to_dict(), Path(args.output) if args.output else None, canonical=args.canonical)
    return 0


def _cmd_extract_accounts(args: argparse.Namespace) -> int:
    locked = _load_locked_base(Path(args.locked_base))
    material = extract_and_build_accounts(locked.reference, docker_bin=args.docker_bin)
    out_dir = Path(args.output_dir)
    if out_dir.is_symlink():
        raise ValueError(f"Output directory must not be a symlink: {out_dir}")
    out_dir.mkdir(parents=True, exist_ok=True)
    os.chmod(out_dir, 0o700)
    passwd_path, group_path = material.write_to_context(out_dir)
    _emit_json(
        {
            "sourceBaseReference": material.source_base_reference,
            "passwdPath": str(passwd_path),
            "groupPath": str(group_path),
            "passwdSha256": material.passwd_sha256,
            "groupSha256": material.group_sha256,
            "reusedPasswdEntry": material.reused_passwd_entry,
            "reusedGroupEntry": material.reused_group_entry,
        },
        Path(args.report) if args.report else None,
    )
    return 0


def _cmd_build_candidate(args: argparse.Namespace) -> int:
    locked = _load_locked_base(Path(args.locked_base))
    dockerfile_path = Path(args.dockerfile) if args.dockerfile else _default_dockerfile_path()
    private_dir = Path(args.private_dir)
    expected_schema, legacy_whitelist = _resolve_expected_postgres_schema_args(args)

    if args.passwd_file and args.group_file:
        passwd_bytes = _read_verified_account_bytes(Path(args.passwd_file), "passwd")
        group_bytes = _read_verified_account_bytes(Path(args.group_file), "group")
        accounts = AccountMaterial(
            passwd_bytes=passwd_bytes,
            group_bytes=group_bytes,
            passwd_sha256=sha256_bytes(passwd_bytes),
            group_sha256=sha256_bytes(group_bytes),
            source_base_reference=locked.reference,
            container_id=None,
            reused_passwd_entry=False,
            reused_group_entry=False,
        )
    elif args.passwd_file or args.group_file:
        raise ValueError("Both --passwd-file and --group-file must be supplied together.")
    else:
        accounts = extract_and_build_accounts(locked.reference, docker_bin=args.docker_bin)

    try:
        audited = build_oci_candidate(
            role=args.role,
            version=args.version,
            dockerfile_path=dockerfile_path,
            jar_path=Path(args.jar),
            locked_base=locked,
            accounts=accounts,
            private_output_dir=private_dir,
            builder_name=args.builder,
            expected_postgres_schema=expected_schema,
            expected_base_digest=args.expected_base_digest,
            expected_jar_sha256=args.expected_jar_sha256,
            forbid_aot_train=not bool(args.allow_legacy_0239_aot_train),
            docker_bin=args.docker_bin,
        )
        if legacy_whitelist is not None:
            _require_legacy_33_whitelist_match(
                legacy_whitelist,
                role=args.role,
                version=args.version,
                jar_sha256=audited.jar_sha256,
                mode=args.mode,
                purpose=args.legacy_33_purpose,
                product_commit=args.product_commit,
                build_kodex_commit=args.build_kodex_commit,
            )
    except BaseException:
        if args.cleanup_private_dir_on_abort and private_dir.exists() and not private_dir.is_symlink():
            shutil.rmtree(private_dir, ignore_errors=True)
        raise

    # Persist exact verified passwd/group bytes in the private dir for standalone re-audit before publish.
    for fname, raw, src_arg in (
        ("passwd", accounts.passwd_bytes, args.passwd_file),
        ("group", accounts.group_bytes, args.group_file),
    ):
        dest = private_dir / fname
        if src_arg is not None and dest.exists() and dest.resolve() == Path(src_arg).resolve():
            os.chmod(dest, 0o600)
            continue
        fd = os.open(dest, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "wb") as handle:
            handle.write(raw)
        os.chmod(dest, 0o600)

    _emit_json(
        audited.to_summary_dict(registry=args.registry, mode=args.mode),
        Path(args.report) if args.report else None,
    )
    return 0


def _cmd_audit_candidate(args: argparse.Namespace) -> int:
    locked = _load_locked_base(Path(args.locked_base))
    dockerfile_path = Path(args.dockerfile) if args.dockerfile else _default_dockerfile_path()
    _, dockerfile_sha256 = verify_dockerfile_jvm(dockerfile_path)
    expected_schema, legacy_whitelist = _resolve_expected_postgres_schema_args(args)
    audited = audit_oci_candidate(
        candidate_path=Path(args.candidate),
        role=args.role,
        version=args.version,
        locked_base=locked,
        dockerfile_sha256=dockerfile_sha256,
        expected_passwd_bytes=_read_verified_account_bytes(Path(args.passwd_file), "passwd"),
        expected_group_bytes=_read_verified_account_bytes(Path(args.group_file), "group"),
        expected_jar_sha256=args.expected_jar_sha256,
        expected_postgres_schema=expected_schema,
        expected_base_digest=args.expected_base_digest,
        forbid_aot_train=not bool(args.allow_legacy_0239_aot_train),
    )
    if legacy_whitelist is not None:
        _require_legacy_33_whitelist_match(
            legacy_whitelist,
            role=args.role,
            version=args.version,
            jar_sha256=audited.jar_sha256,
            mode=args.mode,
            purpose=args.legacy_33_purpose,
            product_commit=args.product_commit,
            build_kodex_commit=args.build_kodex_commit,
        )
    _emit_json(
        audited.to_summary_dict(registry=args.registry, mode=args.mode),
        Path(args.report) if args.report else None,
    )
    return 0


def _cmd_publish(args: argparse.Namespace) -> int:
    locked = _load_locked_base(Path(args.locked_base))
    dockerfile_path = Path(args.dockerfile) if args.dockerfile else _default_dockerfile_path()
    _, dockerfile_sha256 = verify_dockerfile_jvm(dockerfile_path)
    expected_schema, legacy_whitelist = _resolve_expected_postgres_schema_args(args)
    audited = audit_oci_candidate(
        candidate_path=Path(args.candidate),
        role=args.role,
        version=args.version,
        locked_base=locked,
        dockerfile_sha256=dockerfile_sha256,
        expected_passwd_bytes=_read_verified_account_bytes(Path(args.passwd_file), "passwd"),
        expected_group_bytes=_read_verified_account_bytes(Path(args.group_file), "group"),
        expected_jar_sha256=args.expected_jar_sha256,
        expected_postgres_schema=expected_schema,
        expected_base_digest=args.expected_base_digest,
        forbid_aot_train=not bool(args.allow_legacy_0239_aot_train),
    )
    if legacy_whitelist is not None:
        _require_legacy_33_whitelist_match(
            legacy_whitelist,
            role=args.role,
            version=args.version,
            jar_sha256=audited.jar_sha256,
            mode=args.mode,
            purpose=args.legacy_33_purpose,
            product_commit=args.product_commit,
            build_kodex_commit=args.build_kodex_commit,
        )
    if args.mode == "production" and args.publish_lock_dir is not None:
        raise ValueError(
            "production mode forbids --publish-lock-dir (production uses fixed externally pre-provisioned "
            "/var/lib/kodex-deploy/publish-locks)."
        )
    secret = _resolve_push_secret(args)
    try:
        pub = publish_oci_candidate(
            candidate=audited,
            registry=args.registry,
            mode=args.mode,
            build_id=args.build_id,
            kodex_repo_root=Path(args.kodex_repo),
            expected_postgres_schema=expected_schema,
            expected_base_digest=args.expected_base_digest,
            username=args.username,
            password_or_token=secret,
            allow_insecure_http=args.allow_insecure_http,
            trusted_auth_hosts=frozenset(args.trusted_auth_host) if args.trusted_auth_host else None,
            ca_bundle_path=Path(args.ca_bundle) if args.ca_bundle else None,
            legacy_33_whitelist=legacy_whitelist,
            legacy_33_purpose=args.legacy_33_purpose,
            product_commit=args.product_commit,
            build_kodex_commit=args.build_kodex_commit,
            publish_lock_dir=Path(args.publish_lock_dir) if args.publish_lock_dir else None,
        )
    except TagConflictError as exc:
        _emit_json(
            {
                "status": "tag_conflict",
                "reason": str(exc),
                "reconciliation": exc.reconciliation,
            },
            Path(args.report) if args.report else None,
        )
        return 3
    except PublicationAmbiguousError as exc:
        # Unknown external effect: preserve candidate and emit reconciliation record instead of cleaning up.
        _emit_json(exc.to_reconciliation_record(), Path(args.report) if args.report else None)
        return 2

    payload = pub.to_dict()
    payload["runtime"] = audited.to_runtime_descriptor().to_dict()
    _emit_json(payload, Path(args.report) if args.report else None)
    return 0


def _cmd_reconcile(args: argparse.Namespace) -> int:
    secret = _resolve_push_secret(args)
    result = reconcile_publication(
        registry=args.registry,
        role=args.role,
        mode=args.mode,
        version=args.version,
        build_id=args.build_id,
        expected_digest=args.expected_digest,
        username=args.username,
        password_or_token=secret,
        allow_insecure_http=args.allow_insecure_http,
        trusted_auth_hosts=frozenset(args.trusted_auth_host) if args.trusted_auth_host else None,
        ca_bundle_path=Path(args.ca_bundle) if args.ca_bundle else None,
    )
    _emit_json(result, Path(args.report) if args.report else None)
    return 0


def _cmd_verify_readback(args: argparse.Namespace) -> int:
    result = verify_remote_readback(
        registry=args.registry,
        role=args.role,
        mode=args.mode,
        version=args.version,
        build_id=args.build_id,
        expected_digest=args.expected_digest,
        expected_child_digest=args.expected_child_digest,
        expected_config_digest=args.expected_config_digest,
        verify_layer_bytes=not args.head_layers_only,
        allow_insecure_http=args.allow_insecure_http,
        trusted_auth_hosts=frozenset(args.trusted_auth_host) if args.trusted_auth_host else None,
        ca_bundle_path=Path(args.ca_bundle) if args.ca_bundle else None,
    )
    _emit_json(result.to_dict(), Path(args.report) if args.report else None)
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="image.py",
        description="Kodex H1.2 zero-RUN Java 25 OCI image builder, auditor, publisher, and anonymous verifier.",
    )
    sub = parser.add_subparsers(dest="command", required=True)

    p_base = sub.add_parser(
        "inspect-base",
        help="Resolve/verify approved Eclipse Temurin 25 JRE linux/amd64 base image manifest.",
    )
    p_base.add_argument("--base-host", default=DEFAULT_BASE_IMAGE_HOST, choices=sorted(APPROVED_BASE_IMAGE_HOSTS))
    p_base.add_argument("--base-repo", default=DEFAULT_BASE_IMAGE_NAME, choices=(APPROVED_BASE_IMAGE_REPO_PATH,))
    p_base.add_argument("--reference", default=DEFAULT_BASE_IMAGE_TAG)
    p_base.add_argument("--expected-amd64-digest")
    p_base.add_argument("--trusted-auth-host", action="append")
    p_base.add_argument("--allow-insecure-http", action="store_true")
    p_base.add_argument("--ca-bundle")
    p_base.add_argument("--canonical", action="store_true")
    p_base.add_argument("--output")
    p_base.set_defaults(func=_cmd_inspect_base)

    p_acct = sub.add_parser("extract-accounts", help="Extract /etc/passwd & /etc/group from unstarted base container.")
    p_acct.add_argument("--locked-base", required=True)
    p_acct.add_argument("--output-dir", required=True)
    p_acct.add_argument("--docker-bin", default="docker")
    p_acct.add_argument("--report")
    p_acct.set_defaults(func=_cmd_extract_accounts)

    p_build = sub.add_parser("build-candidate", help="Build and strictly audit private candidate.oci.tar.")
    p_build.add_argument("--role", choices=("cloud", "admin"), required=True)
    p_build.add_argument("--version", required=True)
    p_build.add_argument("--kodex-repo", required=True)
    p_build.add_argument("--jar", required=True)
    p_build.add_argument("--expected-jar-sha256")
    p_build.add_argument("--expected-postgres-schema")
    p_build.add_argument("--legacy-postgres-schema-33", action="store_true")
    p_build.add_argument("--legacy-33-whitelist")
    p_build.add_argument("--legacy-33-whitelist-signature")
    p_build.add_argument("--legacy-33-purpose", choices=sorted(ALLOWED_LEGACY_33_PURPOSES))
    p_build.add_argument("--product-commit")
    p_build.add_argument("--build-kodex-commit")
    p_build.add_argument("--rehearsal-allowed-signers")
    p_build.add_argument("--ssh-keygen-bin", default="ssh-keygen")
    p_build.add_argument("--locked-base", required=True)
    p_build.add_argument("--expected-base-digest", required=True)
    p_build.add_argument("--private-dir", required=True)
    p_build.add_argument("--builder", required=True)
    p_build.add_argument("--dockerfile")
    p_build.add_argument("--passwd-file")
    p_build.add_argument("--group-file")
    p_build.add_argument("--registry")
    p_build.add_argument("--mode", choices=("production", "rehearsal"))
    p_build.add_argument("--forbid-aot-train", action="store_true", default=True)
    p_build.add_argument("--allow-legacy-0239-aot-train", action="store_true")
    p_build.add_argument("--cleanup-private-dir-on-abort", action="store_true")
    p_build.add_argument("--docker-bin", default="docker")
    p_build.add_argument("--report")
    p_build.set_defaults(func=_cmd_build_candidate)

    p_audit = sub.add_parser("audit-candidate", help="Audit an existing candidate.oci.tar before publication.")
    p_audit.add_argument("--candidate", required=True)
    p_audit.add_argument("--role", choices=("cloud", "admin"), required=True)
    p_audit.add_argument("--version", required=True)
    p_audit.add_argument("--kodex-repo", required=True)
    p_audit.add_argument("--expected-jar-sha256", required=True)
    p_audit.add_argument("--expected-postgres-schema")
    p_audit.add_argument("--legacy-postgres-schema-33", action="store_true")
    p_audit.add_argument("--legacy-33-whitelist")
    p_audit.add_argument("--legacy-33-whitelist-signature")
    p_audit.add_argument("--legacy-33-purpose", choices=sorted(ALLOWED_LEGACY_33_PURPOSES))
    p_audit.add_argument("--product-commit")
    p_audit.add_argument("--build-kodex-commit")
    p_audit.add_argument("--rehearsal-allowed-signers")
    p_audit.add_argument("--ssh-keygen-bin", default="ssh-keygen")
    p_audit.add_argument("--locked-base", required=True)
    p_audit.add_argument("--expected-base-digest", required=True)
    p_audit.add_argument("--passwd-file", required=True)
    p_audit.add_argument("--group-file", required=True)
    p_audit.add_argument("--dockerfile")
    p_audit.add_argument("--registry")
    p_audit.add_argument("--mode", choices=("production", "rehearsal"))
    p_audit.add_argument("--forbid-aot-train", action="store_true", default=True)
    p_audit.add_argument("--allow-legacy-0239-aot-train", action="store_true")
    p_audit.add_argument("--report")
    p_audit.set_defaults(func=_cmd_audit_candidate)

    p_pub = sub.add_parser("publish", help="Audit and publish exact raw OCI bytes via Distribution HTTP API.")
    p_pub.add_argument("--candidate", required=True)
    p_pub.add_argument("--role", choices=("cloud", "admin"), required=True)
    p_pub.add_argument("--version", required=True)
    p_pub.add_argument("--kodex-repo", required=True)
    p_pub.add_argument("--build-id", required=True)
    p_pub.add_argument("--registry", required=True)
    p_pub.add_argument("--mode", choices=("production", "rehearsal"), required=True)
    p_pub.add_argument("--expected-jar-sha256", required=True)
    p_pub.add_argument("--expected-postgres-schema")
    p_pub.add_argument("--legacy-postgres-schema-33", action="store_true")
    p_pub.add_argument("--legacy-33-whitelist")
    p_pub.add_argument("--legacy-33-whitelist-signature")
    p_pub.add_argument("--legacy-33-purpose", choices=sorted(ALLOWED_LEGACY_33_PURPOSES))
    p_pub.add_argument("--product-commit")
    p_pub.add_argument("--build-kodex-commit")
    p_pub.add_argument("--rehearsal-allowed-signers")
    p_pub.add_argument("--ssh-keygen-bin", default="ssh-keygen")
    p_pub.add_argument("--locked-base", required=True)
    p_pub.add_argument("--expected-base-digest", required=True)
    p_pub.add_argument("--passwd-file", required=True)
    p_pub.add_argument("--group-file", required=True)
    p_pub.add_argument("--dockerfile")
    p_pub.add_argument("--username")
    p_pub.add_argument("--token-file")
    p_pub.add_argument("--token-env")
    p_pub.add_argument("--trusted-auth-host", action="append")
    p_pub.add_argument("--allow-insecure-http", action="store_true")
    p_pub.add_argument("--ca-bundle")
    p_pub.add_argument(
        "--publish-lock-dir",
        help=(
            "Rehearsal-only isolated 0700 directory for single-writer OCI publish lockfiles "
            "(FORBIDDEN in production mode, which uses fixed externally pre-provisioned "
            "/var/lib/kodex-deploy/publish-locks)."
        ),
    )
    p_pub.add_argument("--forbid-aot-train", action="store_true", default=True)
    p_pub.add_argument("--allow-legacy-0239-aot-train", action="store_true")
    p_pub.add_argument("--report")
    p_pub.set_defaults(func=_cmd_publish)

    p_rec = sub.add_parser("reconcile", help="Read-only reconciliation of an interrupted publication.")
    p_rec.add_argument("--registry", required=True)
    p_rec.add_argument("--role", choices=("cloud", "admin"), required=True)
    p_rec.add_argument("--mode", choices=("production", "rehearsal"), required=True)
    p_rec.add_argument("--version", required=True)
    p_rec.add_argument("--build-id", required=True)
    p_rec.add_argument("--expected-digest", required=True)
    p_rec.add_argument("--username")
    p_rec.add_argument("--token-file")
    p_rec.add_argument("--token-env")
    p_rec.add_argument("--trusted-auth-host", action="append")
    p_rec.add_argument("--allow-insecure-http", action="store_true")
    p_rec.add_argument("--ca-bundle")
    p_rec.add_argument("--report")
    p_rec.set_defaults(func=_cmd_reconcile)

    p_rb = sub.add_parser("verify-readback", help="Zero-credential anonymous read-back of published OCI artifact.")
    p_rb.add_argument("--registry", required=True)
    p_rb.add_argument("--role", choices=("cloud", "admin"), required=True)
    p_rb.add_argument("--mode", choices=("production", "rehearsal"), required=True)
    p_rb.add_argument("--version", required=True)
    p_rb.add_argument("--build-id", required=True)
    p_rb.add_argument("--expected-digest", required=True)
    p_rb.add_argument("--expected-child-digest")
    p_rb.add_argument("--expected-config-digest")
    p_rb.add_argument("--head-layers-only", action="store_true")
    p_rb.add_argument("--trusted-auth-host", action="append")
    p_rb.add_argument("--allow-insecure-http", action="store_true")
    p_rb.add_argument("--ca-bundle")
    p_rb.add_argument("--report")
    p_rb.set_defaults(func=_cmd_verify_readback)

    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    return int(args.func(args))


if __name__ == "__main__":
    raise SystemExit(main())
