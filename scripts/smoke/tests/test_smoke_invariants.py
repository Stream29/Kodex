"""Pure-invariant unit tests for `scripts/smoke/` (E2E40 R2a, zero external deps).

Every test exercises the ACTUAL shared pure functions called by the production harness using
sanitized minimal payloads matching real Kotlin CloudBackend / Native CLI / PG33 / HU39 wire
contracts. Every negative test flips ONE single fact (missing field, wrong type, missing proof,
identity drift, wrong order, timeout, truncation, unknown result, raw secret leakage).
"""

from __future__ import annotations

import base64
import hashlib
import json
import os
import re
import signal
import socket
import stat
import subprocess
import sys
import tempfile
import time
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any
from unittest import mock

SMOKE_PARENT = Path(__file__).resolve().parents[2]
if str(SMOKE_PARENT) not in sys.path:
    sys.path.insert(0, str(SMOKE_PARENT))

from smoke import (
    config,
    ledger,
    lifecycle_smoke,
    local_stack,
    migration_smoke,
    rolling_cluster,
    run,
    static_gate,
    stub_server,
)

SMOKE_DIR = Path(__file__).resolve().parents[1]
SAMPLES_DIR = SMOKE_DIR / "samples" / "rmf38_private_table"
VALID_RUN_ID = "a1b2c3d4e5f60718293a4b5c6d7e8f90"
VALID_SHA_A = "a" * 64
VALID_SHA_B = "b" * 64
VALID_SHA_C = "c" * 64
VALID_SHA_D = "d" * 64


def _sha256_file(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _write_file(path: Path, data: bytes, mode: int = 0o444) -> str:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    os.chmod(path, mode)
    return hashlib.sha256(data).hexdigest()


def _fake_stat(*, mode: int, uid: int = 0, nlink: int = 1, size: int = 64) -> os.stat_result:
    return os.stat_result((mode, 12345, 1, nlink, uid, 0, size, 0, 0, 0))


def _make_linux_host() -> config.HostIdentity:
    return config.HostIdentity(
        hostname=socket.gethostname(),
        machine_id="0123456789abcdef0123456789abcdef",
        username="kodex-smoke",
        uid=os.getuid(),
        os_name="linux",
        arch="x86_64",
    )


def _make_base_l1_config_dict(root: Path) -> dict[str, Any]:
    """Build a complete, real-shape L1 config backed by actual files inside `root`."""
    bin_dir = root / "bin"
    art_dir = root / "artifacts"
    sec_dir = root / "secrets"
    priv_root = root / "slot-private"
    priv_root.mkdir(parents=True, exist_ok=True)
    os.chmod(priv_root, 0o700)

    def _tool(name: str) -> dict[str, Any]:
        p = bin_dir / name
        sha = _write_file(p, f"#!/bin/sh\necho {name}\n".encode("utf-8"), 0o555)
        return {"path": str(p), "expected_version": "1.0.0", "sha256": sha}

    jar_path = art_dir / "kodex-target.jar"
    jar_sha = _write_file(jar_path, b"PK\x03\x04fake-target-jar-bytes", 0o444)
    src_jar_path = art_dir / "kodex-source.jar"
    src_jar_sha = _write_file(src_jar_path, b"PK\x03\x04fake-source-jar-bytes", 0o444)

    native_path = art_dir / "kodex-linux-amd64"
    native_sha = _write_file(native_path, b"\x7fELFfake-linux-amd64-native-cli", 0o555)

    pg_maint_pw = sec_dir / "pg_maint.pw"
    pg_app_pw = sec_dir / "pg_app.pw"
    pg_ro_pw = sec_dir / "pg_ro.pw"
    redis_pw = sec_dir / "redis.pw"
    for sf in (pg_maint_pw, pg_app_pw, pg_ro_pw, redis_pw):
        _write_file(sf, b"secret-pw-123\n", 0o400)

    proof_file = root / "etc-smoke" / "network-isolation.proof"
    proof_sha = _write_file(proof_file, b"loopback-only-nftables-locked=1\n", 0o444)

    sample_shas = {
        fname: _sha256_file(SAMPLES_DIR / fname)
        for fname in ("seed_prior_snapshot.sql", "expand.sql", "rollback-expand.sql", "contract.sql")
    }

    return {
        "schema_version": 1,
        "host": {
            "allowed_hostnames": [socket.gethostname()],
            "allowed_machine_ids": ["0123456789abcdef0123456789abcdef"],
            "dedicated_user": "kodex-smoke",
            "dedicated_uid": os.getuid(),
            "private_root": str(priv_root),
            "systemd_unit_prefix": "kodex-e2e40-",
            "require_linux_amd64": True,
            "network_isolation": {
                "proof_file": str(proof_file),
                "expected_sha256": proof_sha,
                "loopback_only_enforced": True,
                "forbid_container_sockets": False,
            },
        },
        "tools": {
            "java": _tool("java"),
            "psql": _tool("psql"),
            "sh": _tool("sh"),
            "systemd_run": _tool("systemd-run"),
            "systemctl": _tool("systemctl"),
        },
        "artifacts": {
            "target_jar": {
                "path": str(jar_path),
                "version": "0.23.10",
                "protocol": "0.23.10",
                "sha256": jar_sha,
                "embedded_cli_jar": True,
            },
            "target_native_cli": {
                "path": str(native_path),
                "version": "0.23.10",
                "protocol": "0.23.10",
                "sha256": native_sha,
            },
        },
        "postgres": {
            "host": "127.0.0.1",
            "port": 5432,
            "database": "kodex_smoke_db",
            "expected_system_identifier": "7310000000000000001",
            "expected_db_oid": 16385,
            "maint_user": "kodex_smoke_maint",
            "maint_password_file": str(pg_maint_pw),
            "app_user": "kodex_smoke_app",
            "app_password_file": str(pg_app_pw),
            "ro_user": "kodex_sql_ro",
            "ro_password_file": str(pg_ro_pw),
        },
        "redis": {
            "uri": "redis://127.0.0.1:6379/0",
            "expected_run_id": "redis-run-id-slot-01",
            "acl_user": "kodex_smoke_redis",
            "password_file": str(redis_pw),
        },
        "migration": {
            "mode": "a",
            "source_jar": {
                "path": str(src_jar_path),
                "version": "0.23.9",
                "protocol": "0.23.9",
                "sha256": src_jar_sha,
                "embedded_cli_jar": True,
            },
            "sample_dir": str(SAMPLES_DIR),
            "sample_file_sha256s": sample_shas,
        },
    }


def _make_valid_kubeconfig(api_server: str, ca_pem: bytes, user_name: str = "kodex-smoke-2b-sa") -> dict[str, Any]:
    return {
        "apiVersion": "v1",
        "kind": "Config",
        "current-context": "smoke-ctx",
        "contexts": [{"name": "smoke-ctx", "context": {"cluster": "smoke-cluster", "user": user_name}}],
        "clusters": [
            {
                "name": "smoke-cluster",
                "cluster": {
                    "server": api_server,
                    "certificate-authority-data": base64.b64encode(ca_pem).decode("ascii"),
                },
            }
        ],
        "users": [{"name": user_name, "user": {"token": "static-scoped-sa-token"}}],
    }


# ---------------------------------------------------------------------------
# Class 1: U0 Config, Trusted Root, Digests, Real Layout & Role Env (P1-01/P1-08/P2-02)
# ---------------------------------------------------------------------------


class TestU0ConfigAndTrustedRootInvariants(unittest.TestCase):
    def test_trusted_root_and_immutable_file_single_fact_negatives(self) -> None:
        trusted = Path("/private/etc/kodex-smoke")
        cfg_file = trusted / "slot.json"
        dir_stat = _fake_stat(mode=stat.S_IFDIR | 0o755, uid=0, nlink=2)
        file_stat = _fake_stat(mode=stat.S_IFREG | 0o444, uid=0, nlink=1, size=2)

        def _make_lstat(overrides: dict[Path, os.stat_result]) -> Any:
            def _lstat(p: Any) -> os.stat_result:
                pp = Path(p)
                if pp in overrides:
                    return overrides[pp]
                if pp == cfg_file:
                    return file_stat
                return dir_stat

            return _lstat

        # Positive case: root-owned 0444 inside root-owned 0755 trusted root passes!
        with (
            mock.patch("os.lstat", side_effect=_make_lstat({})),
            mock.patch("os.access", return_value=False),
            mock.patch.object(Path, "read_bytes", return_value=b"{}"),
        ):
            data, _st = config.verify_root_immutable_file(
                cfg_file,
                label="config",
                trusted_root=trusted,
                require_root_owned=True,
                forbid_current_user_write=True,
            )
            self.assertEqual(data, b"{}")

        # Single-fact negative 1: path outside trusted root rejected.
        with self.assertRaisesRegex(config.ConfigError, "config_outside_trusted_root"):
            config.verify_root_immutable_file(Path("/private/tmp/slot.json"), label="config", trusted_root=trusted)

        # Single-fact negative 2: non-root owner rejected when require_root_owned=True.
        with (
            mock.patch("os.lstat", side_effect=_make_lstat({cfg_file: _fake_stat(mode=stat.S_IFREG | 0o444, uid=1001)})),
            mock.patch("os.access", return_value=False),
        ):
            with self.assertRaisesRegex(config.ConfigError, "file_not_root_owned"):
                config.verify_root_immutable_file(cfg_file, label="config", trusted_root=trusted, require_root_owned=True)

        # Single-fact negative 3: dedicated-user writable 0600 file rejected!
        with (
            mock.patch("os.lstat", side_effect=_make_lstat({cfg_file: _fake_stat(mode=stat.S_IFREG | 0o600, uid=os.getuid())})),
            mock.patch("os.access", return_value=True),
        ):
            with self.assertRaisesRegex(config.ConfigError, "file_writable_by_dedicated_user"):
                config.verify_root_immutable_file(
                    cfg_file, label="config", trusted_root=trusted, require_root_owned=False, forbid_current_user_write=True
                )

        # Single-fact negative 4: group-writable 0464 file rejected.
        with (
            mock.patch("os.lstat", side_effect=_make_lstat({cfg_file: _fake_stat(mode=stat.S_IFREG | 0o464, uid=0)})),
            mock.patch("os.access", return_value=False),
        ):
            with self.assertRaisesRegex(config.ConfigError, "file_group_or_world_writable"):
                config.verify_root_immutable_file(cfg_file, label="config", trusted_root=trusted, require_root_owned=True)

        # Single-fact negative 5: hardlinked file (`st_nlink=2`) rejected.
        with (
            mock.patch("os.lstat", side_effect=_make_lstat({cfg_file: _fake_stat(mode=stat.S_IFREG | 0o444, uid=0, nlink=2)})),
            mock.patch("os.access", return_value=False),
        ):
            with self.assertRaisesRegex(config.ConfigError, "hardlinked_file_rejected"):
                config.verify_root_immutable_file(cfg_file, label="config", trusted_root=trusted, require_root_owned=True)

        # Single-fact negative 6: symlink inside trusted root rejected (both real fs and stat check).
        with mock.patch("os.lstat", side_effect=_make_lstat({cfg_file: _fake_stat(mode=stat.S_IFLNK | 0o777, uid=0)})):
            with self.assertRaisesRegex(config.ConfigError, "not_regular_file|symlink_component_rejected"):
                config.verify_root_immutable_file(cfg_file, label="config", trusted_root=trusted, require_root_owned=True)

        # Single-fact negative 7: world-writable ancestor (e.g. `/tmp` 01777) rejected!
        with (
            mock.patch("os.lstat", side_effect=_make_lstat({trusted: _fake_stat(mode=stat.S_IFDIR | 0o1777, uid=0)})),
            mock.patch("os.access", return_value=False),
        ):
            with self.assertRaisesRegex(config.ConfigError, "untrusted_writable_ancestor"):
                config.verify_root_immutable_file(cfg_file, label="config", trusted_root=trusted, require_root_owned=True)

    def test_validate_config_single_fact_negatives(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            base = Path(td).resolve()
            raw = _make_base_l1_config_dict(base)
            host = _make_linux_host()
            cfg = config.validate_config(raw, "local", host_identity=host, enforce_host_match=True)
            self.assertEqual(cfg.allowed_uid, os.getuid())

            # Negative 1: require_linux_amd64=False rejected on L1.
            bad = json.loads(json.dumps(raw))
            bad["host"]["require_linux_amd64"] = False
            with self.assertRaisesRegex(config.ConfigError, "layer1_cannot_disable_require_linux_amd64"):
                config.validate_config(bad, "local", host_identity=host, enforce_host_match=True)

            # Negative 2: non-Linux host rejected on L1.
            mac_host = config.HostIdentity(
                hostname=socket.gethostname(),
                machine_id="0123456789abcdef0123456789abcdef",
                username="kodex-smoke",
                uid=os.getuid(),
                os_name="darwin",
                arch="arm64",
            )
            with self.assertRaisesRegex(config.ConfigError, "layer1_requires_linux_amd64"):
                config.validate_config(raw, "local", host_identity=mac_host, enforce_host_match=True)

            # Negative 3: string "false" where bool expected is rejected (NOT cast to True!).
            bad = json.loads(json.dumps(raw))
            bad["host"]["network_isolation"]["loopback_only_enforced"] = "false"
            with self.assertRaisesRegex(config.ConfigError, "expected_strict_bool"):
                config.validate_config(bad, "local", host_identity=host, enforce_host_match=True)

            # Negative 4: missing tool sha256 rejected.
            bad = json.loads(json.dumps(raw))
            del bad["tools"]["psql"]["sha256"]
            with self.assertRaisesRegex(config.ConfigError, "missing_string"):
                config.validate_config(bad, "local", host_identity=host, enforce_host_match=True)

            # Negative 5: missing mandatory redis.acl_user rejected.
            bad = json.loads(json.dumps(raw))
            del bad["redis"]["acl_user"]
            with self.assertRaisesRegex(config.ConfigError, "missing_string"):
                config.validate_config(bad, "local", host_identity=host, enforce_host_match=True)

            # Negative 6: inline secret field rejected.
            bad = json.loads(json.dumps(raw))
            bad["postgres"]["password"] = "inline-leak"
            with self.assertRaisesRegex(config.ConfigError, "inline_secret_forbidden"):
                config.validate_config(bad, "local", host_identity=host, enforce_host_match=True)

            # Negative 7: forbidden production domain rejected.
            bad = json.loads(json.dumps(raw))
            bad["host"]["allowed_hostnames"] = ["kodex.stream0.top"]
            with self.assertRaisesRegex(config.ConfigError, "forbidden_hostname"):
                config.validate_config(bad, "local", host_identity=host, enforce_host_match=False)

            # Negative 8 (P1-01): missing or partial sample_file_sha256s rejected in mode A!
            bad = json.loads(json.dumps(raw))
            del bad["migration"]["sample_file_sha256s"]
            with self.assertRaisesRegex(config.ConfigError, "migration_sample_file_sha256s_required"):
                config.validate_config(bad, "local", host_identity=host, enforce_host_match=True)

            bad = json.loads(json.dumps(raw))
            del bad["migration"]["sample_file_sha256s"]["contract.sql"]
            with self.assertRaisesRegex(config.ConfigError, "migration_sample_sha256_missing:contract.sql"):
                config.validate_config(bad, "local", host_identity=host, enforce_host_match=True)

            # Negative 9 (P1-01): default sample_dir (None) STILL verifies all 4 SQL SHA-256 digests!
            bad = json.loads(json.dumps(raw))
            bad["migration"]["sample_dir"] = None
            bad["migration"]["sample_file_sha256s"]["expand.sql"] = VALID_SHA_A
            cfg_default_dir = config.validate_config(bad, "local", host_identity=host, enforce_host_match=True)
            with mock.patch.object(
                config, "verify_root_immutable_file", side_effect=lambda p, **_kw: (p.read_bytes(), os.lstat(p))
            ):
                with self.assertRaisesRegex(config.ConfigError, "migration_sample_sha256_mismatch:expand.sql"):
                    config.verify_locked_tool_and_artifact_digests(
                        cfg_default_dir, "local", require_root_owned_proof=False
                    )

            # Negative 10 (P1-01): writable Sample-A SQL / dir is rejected when `require_non_writable=True`!
            cfg_valid = config.validate_config(raw, "local", host_identity=host, enforce_host_match=True)
            assert cfg_valid.migration is not None
            if os.getuid() != 0:
                with self.assertRaisesRegex(
                    config.ConfigError,
                    "(migration_sample_dir_group_or_world_writable|migration_sample_dir_writable_by_dedicated_user|migration_sample_writable_by_dedicated_user)",
                ):
                    config.verify_sample_a_sql_bundle(cfg_valid.migration, require_non_writable=True)
            # Single-open verification returns exact immutable bytes matching SHA-256 (zero re-open TOCTOU).
            loaded_bytes = config.verify_sample_a_sql_bundle(cfg_valid.migration, require_non_writable=False)
            self.assertEqual(set(loaded_bytes.keys()), set(config.REQUIRED_SAMPLE_A_SQL_FILES))
            for fn, raw_b in loaded_bytes.items():
                self.assertIsInstance(raw_b, bytes)
                self.assertEqual(hashlib.sha256(raw_b).hexdigest(), cfg_valid.migration.sample_file_sha256s[fn])

            # P2-03: PEP 427 wheel filename parsing & offline wheelhouse set verification!
            self.assertEqual(config.parse_wheel_filename("redis-5.2.1-py3-none-any.whl"), ("redis", "5.2.1"))
            self.assertEqual(
                config.parse_wheel_filename("aiohttp-3.11.18-cp311-cp311-manylinux_2_17_x86_64.manylinux2014_x86_64.whl"),
                ("aiohttp", "3.11.18"),
            )
            self.assertEqual(
                config.parse_wheel_filename("PyYAML-6.0.2-1-cp311-cp311-manylinux_2_17_x86_64.whl"),
                ("pyyaml", "6.0.2"),
            )
            for bad_whl in ("redis-5.2.1.whl", "redis-5.2.1-py3-none-any.tar.gz", "bad/redis-5.2.1-py3-none-any.whl"):
                with self.assertRaises(config.ConfigError):
                    config.parse_wheel_filename(bad_whl)

            req_lock_text = (SMOKE_DIR / "requirements-lock.txt").read_text(encoding="utf-8")
            good_wheels = [
                "aiohttp-3.11.18-cp311-cp311-manylinux_2_17_x86_64.manylinux2014_x86_64.whl",
                "aiohappyeyeballs-2.6.1-py3-none-any.whl",
                "aiosignal-1.3.2-py3-none-any.whl",
                "attrs-25.3.0-py3-none-any.whl",
                "frozenlist-1.5.0-cp311-cp311-manylinux_2_17_x86_64.whl",
                "multidict-6.4.3-cp311-cp311-manylinux_2_17_x86_64.whl",
                "propcache-0.3.1-cp311-cp311-manylinux_2_17_x86_64.whl",
                "yarl-1.19.0-cp311-cp311-manylinux_2_17_x86_64.whl",
                "idna-3.10-py3-none-any.whl",
                "redis-5.2.1-py3-none-any.whl",
                "PyYAML-6.0.2-cp311-cp311-manylinux_2_17_x86_64.whl",
            ]
            self.assertEqual(config.verify_wheelhouse_against_requirements(good_wheels, req_lock_text), [])
            wrong_ver_wheels = [w.replace("5.2.1", "5.2.0") for w in good_wheels]
            self.assertIn("wheelhouse_version_mismatch:redis", config.verify_wheelhouse_against_requirements(wrong_ver_wheels, req_lock_text))
            extra_wheels = good_wheels + ["requests-2.32.3-py3-none-any.whl"]
            self.assertIn("wheelhouse_unexpected_package:requests", config.verify_wheelhouse_against_requirements(extra_wheels, req_lock_text))

    def test_upfront_digest_preflight_catches_single_tampered_artifact(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            base = Path(td).resolve()
            raw = _make_base_l1_config_dict(base)
            cfg = config.validate_config(raw, "local", host_identity=_make_linux_host(), enforce_host_match=True)
            proof = Path(raw["host"]["network_isolation"]["proof_file"])

            def _read_proof(p: Path, **_kw: Any) -> tuple[bytes, os.stat_result]:
                return p.read_bytes(), os.lstat(p)

            with mock.patch.object(config, "verify_root_immutable_file", side_effect=_read_proof):
                config.verify_locked_tool_and_artifact_digests(cfg, "local", require_root_owned_proof=False)

                os.chmod(proof, 0o644)
                proof.write_bytes(b"tampered-proof\n")
                os.chmod(proof, 0o444)
                with self.assertRaisesRegex(config.ConfigError, "network_isolation_proof_sha256_mismatch"):
                    config.verify_locked_tool_and_artifact_digests(cfg, "local", require_root_owned_proof=False)

                os.chmod(proof, 0o644)
                proof.write_bytes(b"loopback-only-nftables-locked=1\n")
                os.chmod(proof, 0o444)
                jar = Path(raw["artifacts"]["target_jar"]["path"])
                os.chmod(jar, 0o644)
                jar.write_bytes(b"tampered-jar")
                os.chmod(jar, 0o444)
                with self.assertRaisesRegex(config.ConfigError, "target_jar_sha256_mismatch"):
                    config.verify_locked_tool_and_artifact_digests(cfg, "local", require_root_owned_proof=False)

                os.chmod(jar, 0o644)
                jar.write_bytes(b"PK\x03\x04fake-target-jar-bytes")
                os.chmod(jar, 0o444)
                psql_bin = Path(raw["tools"]["psql"]["path"])
                os.chmod(psql_bin, 0o755)
                psql_bin.write_bytes(b"#!/bin/sh\necho tampered\n")
                os.chmod(psql_bin, 0o555)
                with self.assertRaisesRegex(config.ConfigError, "tool_sha256_mismatch:psql"):
                    config.verify_locked_tool_and_artifact_digests(cfg, "local", require_root_owned_proof=False)

    def test_entry_compute_run_layout_passes_validator_and_nested_tmp_fails(self) -> None:
        """Closes P1-08 & Linux 1777 /tmp portability: real layout under priv + clean root ancestors."""
        with tempfile.TemporaryDirectory() as td:
            priv = Path(td).resolve() / "slot-private"
            priv.mkdir(mode=0o700)
            layout = config.compute_run_layout(priv, VALID_RUN_ID)
            layout.run_root.mkdir(mode=0o700)
            layout.tmp_dir.mkdir(mode=0o700)
            layout.target_bin_dir.mkdir(mode=0o700)

            real_lstat = os.lstat
            clean_ancestor_stat = _fake_stat(mode=stat.S_IFDIR | 0o755, uid=0, nlink=2)

            def _portable_lstat(p: Any) -> os.stat_result:
                pp = Path(p)
                try:
                    pp.relative_to(priv)
                    return real_lstat(pp)
                except ValueError:
                    return clean_ancestor_stat

            # Exact direct-sibling layout MUST pass check_fs=True on BOTH macOS and Linux (1777 /tmp).
            with mock.patch("os.lstat", side_effect=_portable_lstat):
                config.validate_target_bin_path(
                    layout.target_bin_dir,
                    layout.tmp_dir,
                    priv,
                    expected_uid=os.getuid(),
                    check_fs=True,
                )

            # Negative: world-writable sticky ancestor (`0o1777`, like Linux `/tmp`) MUST be rejected!
            def _world_writable_ancestor_lstat(p: Any) -> os.stat_result:
                pp = Path(p)
                if pp == priv.parent:
                    return _fake_stat(mode=stat.S_IFDIR | 0o1777, uid=0, nlink=2)
                return _portable_lstat(pp)

            with mock.patch("os.lstat", side_effect=_world_writable_ancestor_lstat):
                with self.assertRaisesRegex(config.ConfigError, "target_bin_untrusted_writable_ancestor"):
                    config.validate_target_bin_path(
                        layout.target_bin_dir,
                        layout.tmp_dir,
                        priv,
                        expected_uid=os.getuid(),
                        check_fs=True,
                    )

            # Regression lock for old P1-08 bug: nested `run-<r>/tmp` MUST fail!
            nested_tmp = layout.run_root / "tmp"
            nested_tmp.mkdir(mode=0o700)
            with self.assertRaisesRegex(
                config.ConfigError, "target_bin_and_tmp_dir_must_be_direct_siblings_under_private_root"
            ):
                config.validate_target_bin_path(
                    layout.target_bin_dir,
                    nested_tmp,
                    priv,
                    expected_uid=os.getuid(),
                    check_fs=False,
                )

    def test_per_role_clean_env_strict_allowlist(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            base = Path(td).resolve()
            common = dict(
                home_dir=base / "h",
                kodex_home=base / "kh",
                auth_config=base / "kh/auth.yml",
                xdg_config=base / "xc",
                xdg_cache=base / "xca",
                xdg_data=base / "xd",
                tmp_dir=base / "tmp",
            )
            cli_env = config.build_clean_env(os.environ, role="cli", allow_insecure_loopback=True, **common)
            self.assertEqual(config.verify_env_is_clean(cli_env, role="cli"), [])

            # Single-fact negative 1: PGPASSWORD forbidden in `cli` role.
            with self.assertRaisesRegex(config.ConfigError, "env_key_not_allowlisted_for_role:cli:PGPASSWORD"):
                config.build_clean_env(None, role="cli", extra={"PGPASSWORD": "x"}, **common)

            # Single-fact negative 2: loopback env forbidden in `psql` role.
            with self.assertRaisesRegex(config.ConfigError, "loopback_env_forbidden_for_role:psql"):
                config.build_clean_env(None, role="psql", allow_insecure_loopback=True, **common)

            # Single-fact negative 3: verify_env_is_clean catches unknown non-allowlisted key & proxy.
            polluted = dict(cli_env)
            polluted["RANDOM_UNLISTED_VAR"] = "1"
            self.assertEqual(config.verify_env_is_clean(polluted, role="cli"), ["non_allowlisted_env:RANDOM_UNLISTED_VAR"])

            proxied = dict(cli_env)
            proxied["HTTP_PROXY"] = "http://127.0.0.1:8888"
            self.assertIn("forbidden_env:HTTP_PROXY", config.verify_env_is_clean(proxied, role="cli"))

            # Wrapper env drops ambient secrets/proxies cleanly.
            wenv = config.build_systemd_wrapper_env(
                {
                    "XDG_RUNTIME_DIR": "/run/user/1001",
                    "DBUS_SESSION_BUS_ADDRESS": "unix:path=/run/user/1001/bus",
                    "HTTP_PROXY": "http://bad",
                    "KODEX_SMOKE_RUN_ID": "forged",
                    "OPENAI_API_KEY": "sk-secret",
                }
            )
            self.assertEqual(
                set(wenv.keys()), {"PATH", "LANG", "LC_ALL", "TZ", "XDG_RUNTIME_DIR", "DBUS_SESSION_BUS_ADDRESS"}
            )


# ---------------------------------------------------------------------------
# Class 2: U0 CLI, Systemd Identity, Exclusive Dir, Ledger, Supervision & Sanitization
# ---------------------------------------------------------------------------


class TestU0CliSystemdLedgerSupervisionInvariants(unittest.TestCase):
    def test_cli_mutual_exclusion_forbids_dry_run_with_wrap_or_reclaim(self) -> None:
        parser = run.build_arg_parser()

        self.assertEqual(run.validate_cli_args(parser.parse_args(["local", "--config", "/etc/kodex-smoke/s.json"])), "local")
        self.assertEqual(
            run.validate_cli_args(parser.parse_args(["local", "--config", "/etc/kodex-smoke/s.json", "--dry-run-validate"])),
            "local",
        )
        self.assertEqual(
            run.validate_cli_args(
                parser.parse_args(
                    ["--reclaim-active-ledger", "--reclaim-mode", "2b", "--config", "/etc/kodex-smoke/c.json"]
                )
            ),
            "2b",
        )

        # Negative 1: dry-run + wrap-systemd forbidden (closes P1-02!).
        with self.assertRaisesRegex(config.ConfigError, "dry_run_validate_mutually_exclusive_with_wrap_and_reclaim"):
            run.validate_cli_args(
                parser.parse_args(["local", "--config", "/etc/kodex-smoke/s.json", "--dry-run-validate", "--wrap-systemd"])
            )

        # Negative 2: dry-run + reclaim forbidden.
        with self.assertRaisesRegex(config.ConfigError, "dry_run_validate_mutually_exclusive_with_wrap_and_reclaim"):
            run.validate_cli_args(
                parser.parse_args(
                    [
                        "--reclaim-active-ledger",
                        "--reclaim-mode",
                        "local",
                        "--dry-run-validate",
                        "--config",
                        "/etc/kodex-smoke/s.json",
                    ]
                )
            )

        # Negative 3: reclaim without --reclaim-mode forbidden.
        with self.assertRaisesRegex(config.ConfigError, "reclaim_requires_reclaim_mode"):
            run.validate_cli_args(parser.parse_args(["--reclaim-active-ledger", "--config", "/etc/kodex-smoke/s.json"]))

        # Negative 4: reclaim + positional mode forbidden.
        with self.assertRaisesRegex(config.ConfigError, "reclaim_forbids_positional_mode"):
            run.validate_cli_args(
                parser.parse_args(
                    ["local", "--reclaim-active-ledger", "--reclaim-mode", "local", "--config", "/etc/kodex-smoke/s.json"]
                )
            )

    def test_systemd_transient_command_and_real_service_identity_verification(self) -> None:
        for mode in ("local", "2b"):
            argv = ledger.build_systemd_transient_command(
                systemd_run_path=Path("/usr/bin/systemd-run"),
                unit_prefix="kodex-e2e40-",
                mode=mode,
                run_id=VALID_RUN_ID,
                runtime_max_seconds=360,
                python_executable=Path("/usr/bin/python3"),
                run_py_path=Path("/opt/kodex/scripts/smoke/run.py"),
                config_path=Path("/etc/kodex-smoke/slot.json"),
            )
            self.assertEqual(ledger.validate_systemd_unit_command(argv, unit_prefix="kodex-e2e40-", mode=mode), [])
            self.assertNotIn("--scope", argv)

        unit_name = "kodex-e2e40-2b.service"
        good_env = {
            "KODEX_SMOKE_SYSTEMD_MANAGED": "1",
            "KODEX_SMOKE_SYSTEMD_UNIT": unit_name,
            "KODEX_SMOKE_RUN_ID": VALID_RUN_ID,
            "INVOCATION_ID": "0123456789abcdef0123456789abcdef",
        }
        good_cgroup = f"0::/user.slice/user-1001.slice/user@1001.service/app.slice/{unit_name}\n"
        good_props = {
            "Id": unit_name,
            "InvocationID": "0123456789abcdef0123456789abcdef",
            "Type": "exec",
            "KillMode": "control-group",
            "RuntimeMaxUSec": "6min",
            "ExecStopPost": "{ path=/usr/bin/python3 ; argv[]=/usr/bin/python3 -I -B /opt/run.py --reclaim-active-ledger --reclaim-mode 2b --config /etc/kodex-smoke/c.json }",
        }
        self.assertEqual(
            ledger.verify_systemd_service_identity(
                mode="2b",
                unit_prefix="kodex-e2e40-",
                env=good_env,
                cgroup_text=good_cgroup,
                unit_props=good_props,
                expected_runtime_max_seconds=360,
                expected_python_executable=Path("/usr/bin/python3"),
                expected_run_py_path=Path("/opt/run.py"),
                expected_config_path=Path("/etc/kodex-smoke/c.json"),
            ),
            [],
        )

        # Negative 5 (P1-02): BOTH longer AND shorter RuntimeMaxUSec rejected (exact budget binding!).
        over_budget_props = dict(good_props, RuntimeMaxUSec="15min")
        self.assertIn(
            "systemd_prop_runtime_max_mismatch",
            ledger.verify_systemd_service_identity(
                mode="2b",
                unit_prefix="kodex-e2e40-",
                env=good_env,
                cgroup_text=good_cgroup,
                unit_props=over_budget_props,
                expected_runtime_max_seconds=360,
            ),
        )
        under_budget_props = dict(good_props, RuntimeMaxUSec="3min")
        self.assertIn(
            "systemd_prop_runtime_max_mismatch",
            ledger.verify_systemd_service_identity(
                mode="2b",
                unit_prefix="kodex-e2e40-",
                env=good_env,
                cgroup_text=good_cgroup,
                unit_props=under_budget_props,
                expected_runtime_max_seconds=360,
            ),
        )

        # Negative 6 (P1-02): ExecStopPost exact argv check rejects wrong config, extra args, chained blocks & substring spoofs!
        wrong_cfg_props = dict(
            good_props,
            ExecStopPost="/usr/bin/python3 -I -B /opt/run.py --reclaim-active-ledger --reclaim-mode 2b --config /etc/kodex-smoke/other.json",
        )
        self.assertIn(
            "systemd_prop_exec_stop_post_config_mismatch",
            ledger.verify_systemd_service_identity(
                mode="2b",
                unit_prefix="kodex-e2e40-",
                env=good_env,
                cgroup_text=good_cgroup,
                unit_props=wrong_cfg_props,
                expected_config_path=Path("/etc/kodex-smoke/c.json"),
            ),
        )
        spoof_extra_arg_props = dict(
            good_props,
            ExecStopPost="{ path=/usr/bin/python3 ; argv[]=/usr/bin/python3 -I -B /opt/run.py --reclaim-active-ledger --reclaim-mode 2b --config /etc/kodex-smoke/c.json --extra-rogue }",
        )
        self.assertIn(
            "systemd_prop_exec_stop_post_argv_invalid",
            ledger.verify_systemd_service_identity(
                mode="2b",
                unit_prefix="kodex-e2e40-",
                env=good_env,
                cgroup_text=good_cgroup,
                unit_props=spoof_extra_arg_props,
                expected_python_executable=Path("/usr/bin/python3"),
                expected_run_py_path=Path("/opt/run.py"),
                expected_config_path=Path("/etc/kodex-smoke/c.json"),
            ),
        )
        multi_block_props = dict(
            good_props,
            ExecStopPost=good_props["ExecStopPost"] + " { path=/bin/sh ; argv[]=/bin/sh -c true }",
        )
        self.assertIn(
            "systemd_prop_exec_stop_post_invalid",
            ledger.verify_systemd_service_identity(
                mode="2b",
                unit_prefix="kodex-e2e40-",
                env=good_env,
                cgroup_text=good_cgroup,
                unit_props=multi_block_props,
            ),
        )

        # Negative 1: env-only forged launch inside `.scope` MUST fail!
        errs_scope = ledger.verify_systemd_service_identity(
            mode="2b",
            unit_prefix="kodex-e2e40-",
            env=good_env,
            cgroup_text="0::/user.slice/user-1001.slice/session-1.scope\n",
            unit_props=good_props,
        )
        self.assertIn("cgroup_not_in_expected_service", errs_scope)
        self.assertIn("cgroup_is_forbidden_scope", errs_scope)

        # Negative 2: non-32-hex INVOCATION_ID rejected.
        bad_env = dict(good_env, INVOCATION_ID="fake-non-hex")
        self.assertIn(
            "invalid_invocation_id",
            ledger.verify_systemd_service_identity(
                mode="2b", unit_prefix="kodex-e2e40-", env=bad_env, cgroup_text=good_cgroup, unit_props=good_props
            ),
        )

        # Negative 3: KillMode != control-group rejected.
        bad_props = dict(good_props, KillMode="process")
        self.assertIn(
            "systemd_prop_killmode_not_control_group",
            ledger.verify_systemd_service_identity(
                mode="2b", unit_prefix="kodex-e2e40-", env=good_env, cgroup_text=good_cgroup, unit_props=bad_props
            ),
        )

        # Negative 4: ExecStopPost missing matching `--reclaim-mode 2b` rejected.
        bad_props = dict(good_props, ExecStopPost="--reclaim-active-ledger --reclaim-mode local")
        self.assertIn(
            "systemd_prop_exec_stop_post_argv_invalid",
            ledger.verify_systemd_service_identity(
                mode="2b", unit_prefix="kodex-e2e40-", env=good_env, cgroup_text=good_cgroup, unit_props=bad_props
            ),
        )

    def test_exclusive_dir_creation_and_reclaim_identity_single_fact_negatives(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            priv = Path(td).resolve() / "slot"
            priv.mkdir(mode=0o700)
            layout = config.compute_run_layout(priv, VALID_RUN_ID)
            marker = f"kodex-e2e40:dir:{VALID_RUN_ID}:private_run_dir"
            dev_ino, extra = ledger.create_owned_private_dir_exclusive(
                layout.run_root,
                private_root=priv,
                expected_uid=os.getuid(),
                marker=marker,
            )

            # Negative 1: exclusive creation refuses pre-existing directory takeover!
            with self.assertRaisesRegex(ledger.LedgerError, "refusing_takeover_existing_dir"):
                ledger.create_owned_private_dir_exclusive(
                    layout.run_root,
                    private_root=priv,
                    expected_uid=os.getuid(),
                    marker=marker,
                )

            entry = ledger.ResourceEntry(
                entry_id="private_run_dir",
                kind="private_dir",
                target_endpoint="localfs",
                name=str(layout.run_root),
                intent="create_private_dir",
                ownership_marker=marker,
                status="ACQUIRED",
                oid_or_uid=dev_ino,
                extra_identity=extra,
            )
            exact_names = {layout.run_root.name, layout.tmp_dir.name, layout.target_bin_dir.name}
            ok, errs = ledger.verify_dir_reclaim_identity(
                entry,
                ledger_run_id=VALID_RUN_ID,
                ledger_owner_uid=os.getuid(),
                private_root=priv,
                expected_exact_dir_names=exact_names,
            )
            self.assertTrue(ok, errs)

            # Negative 2: inode drift fails.
            bad_ino = ledger.ResourceEntry(**{**entry.__dict__, "oid_or_uid": "999:999999"})
            ok2, err2 = ledger.verify_dir_reclaim_identity(
                bad_ino,
                ledger_run_id=VALID_RUN_ID,
                ledger_owner_uid=os.getuid(),
                private_root=priv,
                expected_exact_dir_names=exact_names,
            )
            self.assertFalse(ok2)
            self.assertEqual(err2, "oid_or_uid_mismatch")

            # Negative 3: unexpected dir name fails.
            ok3, err3 = ledger.verify_dir_reclaim_identity(
                entry,
                ledger_run_id=VALID_RUN_ID,
                ledger_owner_uid=os.getuid(),
                private_root=priv,
                expected_exact_dir_names=frozenset({"other-dir"}),
            )
            self.assertFalse(ok3)
            self.assertEqual(err3, "dir_exact_name_mismatch")

            # Negative 4: tampered marker fails.
            (layout.run_root / ".e2e40-owner").write_text("wrong-marker\n", encoding="utf-8")
            ok4, err4 = ledger.verify_dir_reclaim_identity(
                entry,
                ledger_run_id=VALID_RUN_ID,
                ledger_owner_uid=os.getuid(),
                private_root=priv,
                expected_exact_dir_names=exact_names,
            )
            self.assertFalse(ok4)
            self.assertEqual(err4, "ownership_marker_mismatch")

    def test_ledger_strict_types_short_write_and_writers_alive_quarantine(self) -> None:
        # Strict bool rejection on `"false"` string (closes P1-03!).
        raw_entry = {
            "entry_id": "e1",
            "kind": "pg_schema",
            "target_endpoint": "127.0.0.1:5432/db",
            "name": f"kodex_smoke_{VALID_RUN_ID}",
            "intent": "create",
            "ownership_marker": "m",
            "status": "ACQUIRED",
            "verified_clean": "false",
        }
        with self.assertRaisesRegex(ledger.LedgerError, "verified_clean_must_be_strict_bool"):
            ledger.ResourceEntry.from_dict(raw_entry)

        with tempfile.TemporaryDirectory() as td:
            priv = Path(td).resolve() / "slot"
            priv.mkdir(mode=0o700)
            store = ledger.LedgerStore(priv / "active-ledger.json")
            # Non-empty resource ledger so `called == []` GENUINELY proves reclaimer was blocked!
            non_empty_res = ledger.ResourceEntry(
                entry_id="pg_primary_schema",
                kind="pg_schema",
                target_endpoint="127.0.0.1:5432/kodex_smoke_db",
                name=local_stack.schema_name_for_run(VALID_RUN_ID),
                intent="create_isolated_pg_schema",
                ownership_marker=local_stack.schema_ownership_marker(VALID_RUN_ID, "h1"),
                status="ACQUIRED",
                oid_or_uid="42001",
                extra_identity={
                    "owner": "kodex_smoke_maint",
                    "db_oid": "16385",
                    "system_identifier": "7310000000000000001",
                },
            )
            lgr = ledger.RunLedger(
                run_id=VALID_RUN_ID,
                mode="local",
                host_id="h1",
                owner_uid=1001,
                systemd_unit="kodex-e2e40-local.service",
                state="ACTIVE",
                executor_pid=999999,
                child_pgids=[999998],
                resources=[non_empty_res],
            )
            store.save_atomic(lgr)
            before_bytes = (priv / "active-ledger.json").read_bytes()

            # Short-write failure (os.write returns 0) MUST raise and preserve previous ledger!
            with mock.patch("os.write", return_value=0):
                with self.assertRaisesRegex(ledger.LedgerError, "short_write_zero_bytes"):
                    store.save_atomic(lgr)
            self.assertEqual((priv / "active-ledger.json").read_bytes(), before_bytes)

            # Host binding & expected_run_id (ExecStopPost) mismatch fails.
            ok_hb, hb_err = ledger.verify_ledger_host_binding(
                lgr,
                expected_host_id="other-host",
                expected_owner_uid=1001,
                expected_mode="local",
                expected_unit_prefix="kodex-e2e40-",
            )
            self.assertFalse(ok_hb)
            self.assertEqual(hb_err, "ledger_host_id_mismatch")

            ok_rid, rid_err = ledger.verify_ledger_host_binding(
                lgr,
                expected_host_id="h1",
                expected_owner_uid=1001,
                expected_mode="local",
                expected_unit_prefix="kodex-e2e40-",
                expected_run_id=VALID_RUN_ID[::-1],
            )
            self.assertFalse(ok_rid)
            self.assertEqual(rid_err, "ledger_run_id_mismatch")

            # P1-04: writers_stopped_cleanly=False on NON-EMPTY resource ledger MUST refuse destructive reclaim!
            called: list[str] = []
            retired, errs = ledger.reconcile_unsettled_ledger(
                store,
                lambda _l, e: (called.append(e.entry_id), (True, "ok"))[1],
                expected_host_id="h1",
                expected_owner_uid=1001,
                expected_mode="local",
                expected_unit_prefix="kodex-e2e40-",
                writers_stopped_cleanly=False,
            )
            self.assertFalse(retired)
            self.assertEqual(called, [])
            self.assertIn("writers_still_alive_skipping_destructive_reclaim", errs)
            self.assertEqual(store.load().state, "QUARANTINED")

            # P1-04: Re-running WITHOUT fresh `verify_writers_stopped` MUST NOT lift QUARANTINED!
            retired2, errs2 = ledger.reconcile_unsettled_ledger(
                store,
                lambda _l, e: (called.append(e.entry_id), (True, "ok"))[1],
                expected_host_id="h1",
                expected_owner_uid=1001,
                expected_mode="local",
                expected_unit_prefix="kodex-e2e40-",
                writers_stopped_cleanly=True,
            )
            self.assertFalse(retired2)
            self.assertEqual(called, [])
            self.assertIn("quarantined_ledger_requires_fresh_writer_stop_proof", errs2)

            # P1-04: Fresh verifier reporting alive writer keeps QUARANTINED & skips reclaimer!
            retired3, errs3 = ledger.reconcile_unsettled_ledger(
                store,
                lambda _l, e: (called.append(e.entry_id), (True, "ok"))[1],
                expected_host_id="h1",
                expected_owner_uid=1001,
                expected_mode="local",
                expected_unit_prefix="kodex-e2e40-",
                verify_writers_stopped=lambda _l: (False, "recorded_executor_pid_alive"),
            )
            self.assertFalse(retired3)
            self.assertEqual(called, [])
            self.assertIn("recorded_executor_pid_alive", errs3)

            # P1-04: Expired cleanup deadline stops reclaim immediately without extending time!
            retired4, errs4 = ledger.reconcile_unsettled_ledger(
                store,
                lambda _l, e: (called.append(e.entry_id), (True, "ok"))[1],
                expected_host_id="h1",
                expected_owner_uid=1001,
                expected_mode="local",
                expected_unit_prefix="kodex-e2e40-",
                verify_writers_stopped=lambda _l: (True, "writers_verified_stopped"),
                cleanup_deadline_fn=lambda: 0.0,
            )
            self.assertFalse(retired4)
            self.assertEqual(called, [])
            self.assertIn("cleanup_deadline_exceeded", errs4)

            # Positive: once writers are proven dead AND deadline remains, reclaimer runs & retires ledger!
            retired5, errs5 = ledger.reconcile_unsettled_ledger(
                store,
                lambda _l, e: (called.append(e.entry_id), (True, "ok"))[1],
                expected_host_id="h1",
                expected_owner_uid=1001,
                expected_mode="local",
                expected_unit_prefix="kodex-e2e40-",
                verify_writers_stopped=lambda _l: (True, "writers_verified_stopped"),
                cleanup_deadline_fn=lambda: 15.0,
            )
            self.assertTrue(retired5, errs5)
            self.assertEqual(called, ["pg_primary_schema"])
            self.assertFalse(store.exists())

            # P1-03/P1-04: Missing `executor_pid` OR missing `child_pgids` key MUST refuse destructive recovery!
            no_pid_lgr = ledger.RunLedger(
                run_id=VALID_RUN_ID,
                mode="local",
                host_id="h1",
                owner_uid=1001,
                systemd_unit="kodex-e2e40-local.service",
                state="ACTIVE",
                executor_pid=None,
                child_pgids=[],
                resources=[non_empty_res],
            )
            ok_dead, dead_errs = ledger.probe_recorded_writers_dead(no_pid_lgr)
            self.assertFalse(ok_dead)
            self.assertIn("recorded_executor_pid_missing", dead_errs)
            store.save_atomic(no_pid_lgr)
            called_no_pid: list[str] = []
            ret_np, errs_np = ledger.reconcile_unsettled_ledger(
                store,
                lambda _l, e: (called_no_pid.append(e.entry_id), (True, "ok"))[1],
                expected_host_id="h1",
                expected_owner_uid=1001,
                expected_mode="local",
                expected_unit_prefix="kodex-e2e40-",
                writers_stopped_cleanly=True,
            )
            self.assertFalse(ret_np)
            self.assertEqual(called_no_pid, [])
            self.assertIn("recorded_executor_pid_missing", errs_np)

            raw_missing_pgids = lgr.to_dict()
            del raw_missing_pgids["child_pgids"]
            with self.assertRaisesRegex(ledger.LedgerError, "ledger_child_pgids_missing"):
                ledger.RunLedger.from_dict(raw_missing_pgids)

            # P1-04: Deadline expiring DURING the last resource's reclaim MUST block ledger retirement!
            store.save_atomic(lgr)
            ticks = iter([5.0, 5.0, 0.0, 0.0])  # pre-loop ok, pre-resource ok, post-resource EXPIRED!
            ret_exp, errs_exp = ledger.reconcile_unsettled_ledger(
                store,
                lambda _l, _e: (True, "ok"),
                expected_host_id="h1",
                expected_owner_uid=1001,
                expected_mode="local",
                expected_unit_prefix="kodex-e2e40-",
                verify_writers_stopped=lambda _l: (True, "writers_verified_stopped"),
                cleanup_deadline_fn=lambda: next(ticks, 0.0),
            )
            self.assertFalse(ret_exp)
            self.assertIn("cleanup_deadline_exceeded", errs_exp)
            self.assertTrue(store.exists())
            self.assertEqual(store.load().state, "QUARANTINED")

            # P1-05: External resources reclaimed FIRST; `reclaim_tls_dir` registered during reclaim is cleaned LAST!
            k8s_entry = ledger.ResourceEntry(
                entry_id="k8s_smoke_namespace",
                kind="k8s_namespace",
                target_endpoint="https://127.0.0.1:6443",
                name=rolling_cluster.namespace_for_run(VALID_RUN_ID),
                intent="create_ns",
                ownership_marker=f"kodex-e2e40:k8s:{VALID_RUN_ID}",
                status="ACQUIRED",
                oid_or_uid="uid-1",
            )
            run_dir_entry = ledger.ResourceEntry(
                entry_id="private_run_dir",
                kind="private_dir",
                target_endpoint="localfs",
                name=str(priv / f"run-{VALID_RUN_ID}"),
                intent="create_dir",
                ownership_marker=f"kodex-e2e40:dir:{VALID_RUN_ID}:private_run_dir",
                status="ACQUIRED",
                oid_or_uid="1:2",
            )
            order_lgr = ledger.RunLedger(
                run_id=VALID_RUN_ID,
                mode="2b",
                host_id="h1",
                owner_uid=1001,
                systemd_unit="kodex-e2e40-2b.service",
                state="ACTIVE",
                executor_pid=999999,
                child_pgids=[],
                resources=[run_dir_entry, k8s_entry],
            )
            store.save_atomic(order_lgr)
            reclaim_order: list[str] = []

            def _ordered_reclaim(cur_lgr: ledger.RunLedger, ent: ledger.ResourceEntry) -> tuple[bool, str]:
                reclaim_order.append(ent.entry_id)
                if ent.entry_id == "k8s_smoke_namespace":
                    store.record_intent(
                        cur_lgr,
                        entry_id="reclaim_tls_dir",
                        kind="private_dir",
                        target_endpoint="localfs",
                        name=str(priv / f"reclaim-tls-{VALID_RUN_ID}"),
                        intent="create_reclaim_tls_dir",
                        ownership_marker=f"kodex-e2e40:dir:{VALID_RUN_ID}:reclaim_tls_dir",
                    )
                    store.record_acquired(cur_lgr, "reclaim_tls_dir", oid_or_uid="1:99")
                return True, "verified"

            ret_ord, errs_ord = ledger.reconcile_unsettled_ledger(
                store,
                _ordered_reclaim,
                expected_host_id="h1",
                expected_owner_uid=1001,
                expected_mode="2b",
                expected_unit_prefix="kodex-e2e40-",
                verify_writers_stopped=lambda _l: (True, "writers_verified_stopped"),
                cleanup_deadline_fn=lambda: 15.0,
            )
            self.assertTrue(ret_ord, errs_ord)
            self.assertEqual(reclaim_order, ["k8s_smoke_namespace", "private_run_dir", "reclaim_tls_dir"])

            # Non-writer ownership/drift quarantine MUST stay permanently blocked even if writers are stopped!
            drift_lgr = ledger.RunLedger(
                run_id=VALID_RUN_ID,
                mode="local",
                host_id="h1",
                owner_uid=1001,
                systemd_unit="kodex-e2e40-local.service",
                state="QUARANTINED",
                quarantine_reason="pg_endpoint_mismatch",
                executor_pid=999999,
                child_pgids=[],
                resources=[non_empty_res],
            )
            store.save_atomic(drift_lgr)
            called_drift: list[str] = []
            retired_d, errs_d = ledger.reconcile_unsettled_ledger(
                store,
                lambda _l, e: (called_drift.append(e.entry_id), (True, "ok"))[1],
                expected_host_id="h1",
                expected_owner_uid=1001,
                expected_mode="local",
                expected_unit_prefix="kodex-e2e40-",
                verify_writers_stopped=lambda _l: (True, "writers_verified_stopped"),
                cleanup_deadline_fn=lambda: 15.0,
            )
            self.assertFalse(retired_d)
            self.assertEqual(called_drift, [])
            self.assertIn("quarantined_ledger_ownership_or_drift_blocks_recovery", errs_d)

    def test_sanitization_blocks_unknown_secret_sql_and_dry_run_never_says_passed(self) -> None:
        # P1-05: Strict closed fixed-enum error codes block BOTH bare unknown secrets AND prefixed secret suffixes!
        for secret_exc, expected_cls in (
            (RuntimeError("sk-unknown-99999"), "RuntimeError"),
            (ValueError("kdx_cli_abc123456789"), "ValueError"),
            (RuntimeError("ghp_1234567890abcdefghijkl"), "RuntimeError"),
            (RuntimeError("eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9"), "RuntimeError"),
            (local_stack.StackError("pg_error:sk-unknown-99999"), "StackError"),
            (local_stack.StackError("pg_preflight_failed:sk-unknown-99999"), "pg_preflight_failed"),
        ):
            code = ledger.sanitize_error_code(secret_exc, fallback="unknown_err")
            self.assertEqual(code, expected_cls)
            self.assertNotIn("sk-unknown-99999", code)

        for raw_secret_str in (
            "sk-unknown-99999",
            "pg_error:sk-unknown-99999",
            "pg_preflight_failed:sk-unknown-99999",
            "pg_arbitrary_unlisted_code",
            "ConfigError:sk-unknown-99999",
            "kdx_cli_987654321",
            "ghp_secret12345",
            "random_unlisted_token",
        ):
            self.assertFalse(ledger.is_controlled_error_code(raw_secret_str))
            self.assertEqual(ledger.sanitize_error_code(raw_secret_str, fallback="unknown_err"), "unknown_err")
            with self.assertRaisesRegex(ledger.LedgerError, "unsafe_raw_error_text"):
                ledger.assert_no_secret_fields({"last_error": raw_secret_str})

        raw_secret_exc = RuntimeError(
            'psql failed: Bearer sk-unknown-99999 SELECT password_hash FROM users /root/private/token.txt body={"api_key":"xyz"}'
        )
        code = ledger.sanitize_error_code(raw_secret_exc, fallback="unknown_err")
        self.assertEqual(code, "RuntimeError")
        self.assertNotIn("sk-unknown", code)
        self.assertNotIn("SELECT", code)
        self.assertNotIn("/root/", code)

        outcome = ledger.merge_errors(
            run_id=VALID_RUN_ID,
            mode="local",
            stage="1a",
            duration_ms=100,
            target_ms=90_000,
            versions={"target_jar": "0.23.10"},
            primary_error=RuntimeError("sk-unknown-99999"),
            cleanup_errors=["Bearer sk-another-secret-8888 /etc/shadow", "pg_error:sk-unknown-99999"],
            residuals=["raw SQL leak SELECT * FROM secrets", "pg_preflight_failed:ghp_residual_token"],
            secrets_to_redact=("sk-unknown-99999", "ghp_residual_token"),
        )
        out_dict = outcome.to_dict()
        self.assertEqual(out_dict["first_error_meta"], {"code": "RuntimeError", "exception_type": "RuntimeError"})
        blob = json.dumps(out_dict)
        self.assertNotIn("sk-unknown-99999", blob)
        self.assertNotIn("sk-another-secret-8888", blob)
        self.assertNotIn("ghp_residual_token", blob)
        self.assertNotIn("SELECT", blob)
        self.assertNotIn("/root/", blob)
        self.assertNotIn("/etc/shadow", blob)

        # Dry-run MUST report status="validated", NEVER "passed"!
        dry_ok = ledger.merge_errors(
            run_id=VALID_RUN_ID,
            mode="local",
            stage="dry_run_validate",
            duration_ms=10,
            target_ms=90_000,
            versions={},
            primary_error=None,
            cleanup_errors=(),
            residuals=(),
            dry_run_only=True,
        )
        self.assertEqual(dry_ok.status, "validated")
        self.assertEqual(dry_ok.exit_code, 0)

    def test_supervisor_capture_payload_enforces_overflow_limit_and_slot_lock(self) -> None:
        sup = ledger.ProcessSupervisor()
        recorded_pgids: list[int] = []
        sup.set_on_register(recorded_pgids.append)
        with tempfile.TemporaryDirectory() as td:
            base = Path(td).resolve()
            rc, out, _err = sup.run_capture_payload(
                [sys.executable, "-c", "import sys; sys.stdout.write('A' * 40000)"],
                env={"PATH": os.environ.get("PATH", "/usr/bin:/bin")},
                cwd=base,
                timeout_seconds=10.0,
                max_stdout_bytes=64 * 1024,
            )
            self.assertEqual(rc, 0)
            self.assertEqual(len(out), 40000)
            # P1-03/P1-04: Short commands MUST also pass through unified `on_register` PGID callback!
            self.assertEqual(len(recorded_pgids), 1)
            self.assertGreater(recorded_pgids[0], 0)

            # P1-03/P1-04: Persistence callback failure MUST abort subprocess, kill group & leave 0 live children!
            def _fail_persist(_pgid: int) -> None:
                raise ledger.LedgerError("child_pgid_persist_failed")

            sup_fail = ledger.ProcessSupervisor()
            sup_fail.set_on_register(_fail_persist)
            with self.assertRaisesRegex(ledger.LedgerError, "child_pgid_persist_failed"):
                sup_fail.run_bounded(
                    [sys.executable, "-c", "import time; time.sleep(30)"],
                    env={"PATH": os.environ.get("PATH", "/usr/bin:/bin")},
                    cwd=base,
                    timeout_seconds=5.0,
                )
            self.assertEqual(sup_fail.live_children_count(), 0)

            with self.assertRaises(ledger.PayloadTruncatedError):
                sup.run_capture_payload(
                    [sys.executable, "-c", "import sys; sys.stdout.write('B' * 50000)"],
                    env={"PATH": os.environ.get("PATH", "/usr/bin:/bin")},
                    cwd=base,
                    timeout_seconds=10.0,
                    max_stdout_bytes=16 * 1024,
                )

            lock1 = ledger.SingleSlotLock(base)
            lock2 = ledger.SingleSlotLock(base)
            lock1.acquire()
            try:
                with self.assertRaises(ledger.SlotBusyError):
                    lock2.acquire()
            finally:
                lock1.release()
            lock2.acquire()
            lock2.release()

    def test_supervisor_timeout_kills_process_group_and_leaves_zero_live_children(self) -> None:
        sup = ledger.ProcessSupervisor()
        with tempfile.TemporaryDirectory() as td:
            base = Path(td).resolve()
            with self.assertRaises(ledger.DeadlineExceededError):
                sup.run_bounded(
                    [sys.executable, "-c", "import time; time.sleep(30)"],
                    env={"PATH": os.environ.get("PATH", "/usr/bin:/bin")},
                    cwd=base,
                    timeout_seconds=0.3,
                )
            # Process group terminated cleanly, zero live children left behind (P1-04).
            self.assertEqual(sup.live_children_count(), 0)
            self.assertEqual(sup.terminate_all(grace_seconds=1.0), [])


# ---------------------------------------------------------------------------
# Class 3: U1 Postgres, Redis & Real `/readyz` (P1-06, P1-07, P1-08)
# ---------------------------------------------------------------------------


class TestU1PostgresRedisAndReadyzInvariants(unittest.TestCase):
    def test_pg_bool_and_preflight_snapshot_single_fact_negatives(self) -> None:
        self.assertTrue(local_stack.parse_pg_bool("t"))
        self.assertTrue(local_stack.parse_pg_bool("true"))
        self.assertFalse(local_stack.parse_pg_bool("f"))
        self.assertFalse(local_stack.parse_pg_bool("false"))
        with self.assertRaises(local_stack.StackError):
            local_stack.parse_pg_bool("maybe")

        good_meta: dict[str, Any] = {
            "server_version_num": 170004,
            "is_in_recovery": False,
            "system_identifier": "7310000000000000001",
            "current_database": "kodex_smoke_db",
            "db_oid": "16385",  # Canonical PG `oid::text` string (closes P1-06!).
            "non_system_schema_count": 0,
            "public_user_object_count": 0,
            "other_sessions": 0,
            "prepared_xacts": 0,
            "maint_role": {
                "rolname": "kodex_smoke_maint",
                "rolsuper": False,
                "rolbypassrls": True,
                "has_db_create": True,
            },
            "app_role": {"rolname": "kodex_smoke_app", "rolsuper": False, "rolbypassrls": False, "has_db_create": False},
            "ro_role": {
                "rolname": "kodex_sql_ro",
                "rolcanlogin": True,
                "rolsuper": False,
                "rolcreaterole": False,
                "rolcreatedb": False,
                "rolreplication": False,
                "rolbypassrls": False,
                "member_count": 0,
                "default_transaction_read_only": "on",
                "has_db_create": False,
                "has_schema_create": False,
            },
        }
        kw = dict(
            expected_system_identifier="7310000000000000001",
            expected_db_oid=16385,
            expected_database="kodex_smoke_db",
            expected_maint_user="kodex_smoke_maint",
            expected_app_user="kodex_smoke_app",
        )
        self.assertEqual(local_stack.verify_pg_preflight_snapshot(good_meta, **kw), [])

        for mutator, expected_err in (
            (lambda m: m.__setitem__("server_version_num", 160004), "pg_version_not_17"),
            (lambda m: m.__setitem__("is_in_recovery", True), "pg_instance_in_recovery_not_primary"),
            (lambda m: m.__setitem__("db_oid", 16385), "pg_db_oid_drift"),  # Hand-fabricated int MUST fail!
            (lambda m: m.__setitem__("non_system_schema_count", 1), "pg_database_not_empty_schemas"),
            (lambda m: m.__setitem__("public_user_object_count", 1), "pg_public_schema_not_empty"),
            (lambda m: m.__setitem__("other_sessions", 1), "pg_database_not_exclusive_sessions"),
            (lambda m: m["maint_role"].__setitem__("rolsuper", True), "pg_maint_role_forbids_superuser"),
            (lambda m: m["maint_role"].__setitem__("rolbypassrls", False), "pg_maint_role_missing_force_rls_visibility"),
            (lambda m: m["ro_role"].__setitem__("has_schema_create", True), "ro_role_must_not_have_schema_create"),
            (lambda m: m["ro_role"].__setitem__("default_transaction_read_only", "off"), "ro_role_default_ro_not_on"),
        ):
            m2 = json.loads(json.dumps(good_meta))
            mutator(m2)
            self.assertIn(expected_err, local_stack.verify_pg_preflight_snapshot(m2, **kw))

        # P1-06: verify_pg_drop_authority MUST re-derive schema & marker from trusted run identity and refuse missing fields!
        good_pg_entry = ledger.ResourceEntry(
            entry_id="pg_primary_schema",
            kind="pg_schema",
            target_endpoint="127.0.0.1:5432/kodex_smoke_db",
            name=local_stack.schema_name_for_run(VALID_RUN_ID),
            intent="create",
            ownership_marker=local_stack.schema_ownership_marker(VALID_RUN_ID, "smoke-host"),
            status="ACQUIRED",
            oid_or_uid="42001",
            extra_identity={
                "owner": "kodex_smoke_maint",
                "db_oid": "16385",
                "system_identifier": "7310000000000000001",
            },
        )
        ok_auth, auth_msg, derived = local_stack.verify_pg_drop_authority(
            good_pg_entry,
            ledger_run_id=VALID_RUN_ID,
            ledger_host_id="smoke-host",
            expected_endpoint="127.0.0.1:5432/kodex_smoke_db",
            expected_system_identifier="7310000000000000001",
            expected_db_oid=16385,
            expected_maint_user="kodex_smoke_maint",
        )
        self.assertTrue(ok_auth, auth_msg)
        self.assertEqual(derived["schema_oid"], 42001)

        # Tampered schema name (even if present in ledger) rejected!
        bad_name_entry = ledger.ResourceEntry(**{**good_pg_entry.__dict__, "name": "kodex_prod_schema"})
        ok_bn, err_bn, _ = local_stack.verify_pg_drop_authority(
            bad_name_entry,
            ledger_run_id=VALID_RUN_ID,
            ledger_host_id="smoke-host",
            expected_endpoint="127.0.0.1:5432/kodex_smoke_db",
            expected_system_identifier="7310000000000000001",
            expected_db_oid=16385,
            expected_maint_user="kodex_smoke_maint",
        )
        self.assertFalse(ok_bn)
        self.assertEqual(err_bn, "pg_schema_name_not_derived_from_run_id")

        # Missing `owner` in extra_identity MUST NOT fall back to config!
        missing_owner = ledger.ResourceEntry(
            **{**good_pg_entry.__dict__, "extra_identity": {"db_oid": "16385", "system_identifier": "7310000000000000001"}}
        )
        ok_mo, err_mo, _ = local_stack.verify_pg_drop_authority(
            missing_owner,
            ledger_run_id=VALID_RUN_ID,
            ledger_host_id="smoke-host",
            expected_endpoint="127.0.0.1:5432/kodex_smoke_db",
            expected_system_identifier="7310000000000000001",
            expected_db_oid=16385,
            expected_maint_user="kodex_smoke_maint",
        )
        self.assertFalse(ok_mo)
        self.assertEqual(err_mo, "pg_recorded_identity_missing:owner")

        # P1-05: PostgresHarness.run_psql passes inline SQL via stdin (`-f -`), NEVER `-c <sql>` in argv!
        with tempfile.TemporaryDirectory() as td:
            base = Path(td).resolve()
            pw = base / "pw"
            _write_file(pw, b"pw123\n", 0o400)
            pg_spec = config.PostgresConfigSpec(
                host="127.0.0.1",
                port=5432,
                database="kodex_smoke_db",
                expected_system_identifier="7310000000000000001",
                expected_db_oid=16385,
                maint_user="kodex_smoke_maint",
                maint_password_file=pw,
                app_user="kodex_smoke_app",
                app_password_file=pw,
                ro_user="kodex_sql_ro",
                ro_password_file=pw,
            )
            fake_sup = mock.MagicMock()
            fake_sup.run_bounded.return_value = (0, "ok", "")
            stub_env = config.build_clean_env(
                None,
                home_dir=base,
                kodex_home=base,
                auth_config=base / "auth.yml",
                xdg_config=base,
                xdg_cache=base,
                xdg_data=base,
                tmp_dir=base,
                role="stub",
                allow_insecure_loopback=False,
            )
            pg_h = local_stack.PostgresHarness(
                pg_spec, psql_path=Path("/usr/bin/psql"), base_env=stub_env, cwd=base, supervisor=fake_sup
            )
            pg_h.run_psql("INSERT INTO cloud_providers (api_key) VALUES ('sk-secret-value');")
            argv_passed = fake_sup.run_bounded.call_args.args[0]
            stdin_passed = fake_sup.run_bounded.call_args.kwargs["stdin_bytes"]
            self.assertNotIn("-c", argv_passed)
            self.assertEqual(argv_passed[-2:], ["-f", "-"])
            self.assertNotIn("sk-secret-value", " ".join(argv_passed))
            self.assertIn(b"sk-secret-value", stdin_passed)

    def test_single_tx_locked_schema_drop_sql_covers_full_identity_and_catalog_depend_closure(self) -> None:
        sql = local_stack.build_locked_schema_drop_sql(
            expected_system_identifier="7310000000000000001",
            expected_database="kodex_smoke_db",
            expected_db_oid=16385,
            schema_name=local_stack.schema_name_for_run(VALID_RUN_ID),
            expected_schema_oid=42001,
            expected_owner="kodex_smoke_maint",
            expected_marker=local_stack.schema_ownership_marker(VALID_RUN_ID, "smoke-host"),
        )
        self.assertIn("BEGIN;", sql)
        self.assertIn("COMMIT;", sql)
        self.assertIn("WITH RECURSIVE", sql)
        self.assertIn("internal_toast_rels", sql)
        self.assertIn("internal_toast_types", sql)
        self.assertIn("dep_closure(cid, oid)", sql)
        self.assertIn("reltoastrelid", sql)
        self.assertIn("pg_advisory_xact_lock", sql)
        self.assertIn("pg_is_in_recovery()", sql)
        self.assertIn("pg_control_system()", sql)
        self.assertIn("pg_stat_activity", sql)
        self.assertIn("pg_prepared_xacts", sql)
        for cat in ("pg_class", "pg_proc", "pg_type", "pg_rewrite", "pg_trigger", "pg_constraint", "pg_policy", "ELSE NULL::oid"):
            self.assertIn(cat, sql)
        self.assertIn("DROP SCHEMA", sql)
        self.assertIn("CASCADE", sql)

        # P1-06: While B-class is undelivered, ALL `pg_aux_schema` auto-drops are UNCONDITIONALLY refused (even if allow_b_aux_schemas=True!).
        aux_pair = local_stack.b_aux_schemas_for_run(VALID_RUN_ID)
        aux_entry_stage = ledger.ResourceEntry(
            entry_id="pg_aux_r8_stage",
            kind="pg_aux_schema",
            target_endpoint="pg://127.0.0.1:5432/kodex_smoke_db",
            name=aux_pair["r8_stage"],
            intent="create_aux",
            ownership_marker=local_stack.schema_ownership_marker(VALID_RUN_ID, "smoke-host"),
            status="ACQUIRED",
            oid_or_uid="42002",
            extra_identity={
                "owner": "kodex_smoke_maint",
                "db_oid": "16385",
                "system_identifier": "7310000000000000001",
                "migration_class": "b",
                "aux_role": "r8_stage",
            },
        )
        ok_no_b, reason_no_b, _ = local_stack.verify_pg_drop_authority(
            aux_entry_stage,
            ledger_run_id=VALID_RUN_ID,
            ledger_host_id="smoke-host",
            expected_endpoint="pg://127.0.0.1:5432/kodex_smoke_db",
            expected_system_identifier="7310000000000000001",
            expected_db_oid=16385,
            expected_maint_user="kodex_smoke_maint",
            allow_b_aux_schemas=False,
        )
        self.assertFalse(ok_no_b)
        self.assertEqual(reason_no_b, "pg_aux_schema_disabled_b_undelivered")

        # Even if caller passes allow_b_aux_schemas=True, undelivered B STILL refuses auto-drop!
        ok_still_blocked, reason_still_blocked, _ = local_stack.verify_pg_drop_authority(
            aux_entry_stage,
            ledger_run_id=VALID_RUN_ID,
            ledger_host_id="smoke-host",
            expected_endpoint="pg://127.0.0.1:5432/kodex_smoke_db",
            expected_system_identifier="7310000000000000001",
            expected_db_oid=16385,
            expected_maint_user="kodex_smoke_maint",
            allow_b_aux_schemas=True,
            approved_b_aux_schemas=tuple(aux_pair.values()),
        )
        self.assertFalse(ok_still_blocked)
        self.assertEqual(reason_still_blocked, "pg_aux_schema_disabled_b_undelivered")

        # And even if B delivery gate is enabled in future, `r8_view` MUST NOT fall back to maint owner when view owner is missing!
        aux_entry_view = ledger.ResourceEntry(
            entry_id="pg_aux_r8_view",
            kind="pg_aux_schema",
            target_endpoint="pg://127.0.0.1:5432/kodex_smoke_db",
            name=aux_pair["r8_view"],
            intent="create_aux",
            ownership_marker=local_stack.schema_ownership_marker(VALID_RUN_ID, "smoke-host"),
            status="ACQUIRED",
            oid_or_uid="42003",
            extra_identity={
                "owner": "kodex_smoke_maint",
                "db_oid": "16385",
                "system_identifier": "7310000000000000001",
                "migration_class": "b",
                "aux_role": "r8_view",
            },
        )
        with mock.patch.object(local_stack, "B_CLASS_MIGRATION_DELIVERED", True):
            ok_view_no_owner, reason_view_no_owner, _ = local_stack.verify_pg_drop_authority(
                aux_entry_view,
                ledger_run_id=VALID_RUN_ID,
                ledger_host_id="smoke-host",
                expected_endpoint="pg://127.0.0.1:5432/kodex_smoke_db",
                expected_system_identifier="7310000000000000001",
                expected_db_oid=16385,
                expected_maint_user="kodex_smoke_maint",
                allow_b_aux_schemas=True,
                approved_b_aux_schemas=tuple(aux_pair.values()),
                expected_b_view_owner_role=None,
            )
            self.assertFalse(ok_view_no_owner)
            self.assertEqual(reason_view_no_owner, "pg_aux_schema_missing_view_owner_role")

            wild_aux_entry = ledger.ResourceEntry(**{**aux_entry_stage.__dict__, "name": f"kodex_smoke_arbitrary_{VALID_RUN_ID}"})
            ok_wild, reason_wild, _ = local_stack.verify_pg_drop_authority(
                wild_aux_entry,
                ledger_run_id=VALID_RUN_ID,
                ledger_host_id="smoke-host",
                expected_endpoint="pg://127.0.0.1:5432/kodex_smoke_db",
                expected_system_identifier="7310000000000000001",
                expected_db_oid=16385,
                expected_maint_user="kodex_smoke_maint",
                allow_b_aux_schemas=True,
            )
            self.assertFalse(ok_wild)
            self.assertEqual(reason_wild, "pg_aux_schema_not_in_approved_pair")

    def test_redis_preflight_cleanup_authority_and_byte_boundaries(self) -> None:
        good_r = dict(
            observed_run_id="run-1",
            expected_run_id="run-1",
            observed_role="master",
            observed_acl_user="kodex_smoke_redis",
            expected_acl_user="kodex_smoke_redis",
            connected_clients=1,
            pubsub_channels=0,
            pubsub_numpat=0,
            keyspace_total_keys_all_dbs=0,
            current_dbsize=0,
        )
        self.assertEqual(local_stack.verify_redis_preflight_snapshot(**good_r), [])
        for k, v, err in (
            ("observed_role", "slave", "redis_role_not_master"),
            ("connected_clients", 2, "redis_not_exclusive_clients"),
            ("pubsub_channels", 1, "redis_pubsub_not_isolated"),
            ("keyspace_total_keys_all_dbs", 1, "redis_instance_not_empty"),
            ("observed_acl_user", "default", "redis_acl_user_drift"),
        ):
            bad = dict(good_r, **{k: v})
            self.assertIn(err, local_stack.verify_redis_preflight_snapshot(**bad))

        expected_fams = local_stack.expected_redis_families(VALID_RUN_ID)
        tampered_entry = ledger.ResourceEntry(
            entry_id="redis_isolated_keys",
            kind="redis_keyspace",
            target_endpoint="redis://127.0.0.1:6379/0",
            name=",".join([f.decode("utf-8") for f in expected_fams] + ["kodex:prod"]),
            intent="register",
            ownership_marker=f"kodex-e2e40:redis:{VALID_RUN_ID}",
            status="ACQUIRED",
            oid_or_uid="run-1",
            extra_identity={"acl_user": "kodex_smoke_redis"},
        )
        ok, errs, _fams = local_stack.verify_redis_cleanup_authority(
            tampered_entry,
            ledger_run_id=VALID_RUN_ID,
            expected_uri="redis://127.0.0.1:6379/0",
            expected_run_id="run-1",
            expected_acl_user="kodex_smoke_redis",
            observed_run_id="run-1",
            observed_acl_user="kodex_smoke_redis",
        )
        self.assertFalse(ok)
        self.assertEqual(errs, "redis_ownership_refused:name_mismatch")

        # P1-07: Config lock run_id mismatch MUST refuse cleanup even if ledger and live agree on another instance!
        valid_entry = ledger.ResourceEntry(
            entry_id="redis_owned_families",
            kind="redis_family",
            target_endpoint="redis://127.0.0.1:6379/0",
            name=",".join(f.decode("ascii") for f in expected_fams),
            intent="register",
            ownership_marker=f"kodex-e2e40:redis:{VALID_RUN_ID}",
            status="ACQUIRED",
            oid_or_uid="run-other",
            extra_identity={"run_id": "run-other", "acl_user": "kodex_smoke_redis"},
        )
        ok_inst, err_inst, _ = local_stack.verify_redis_cleanup_authority(
            valid_entry,
            ledger_run_id=VALID_RUN_ID,
            expected_uri="redis://127.0.0.1:6379/0",
            expected_run_id="run-1",
            expected_acl_user="kodex_smoke_redis",
            observed_run_id="run-other",
            observed_acl_user="kodex_smoke_redis",
        )
        self.assertFalse(ok_inst)
        self.assertEqual(err_inst, "redis_config_run_id_mismatch")

        fam = expected_fams[0]
        self.assertEqual(
            local_stack.classify_redis_key(fam + b":turn:1", owned_families=(fam,), protected_shared_families=()),
            "owned",
        )
        self.assertEqual(
            local_stack.classify_redis_key(fam + b"2:turn:1", owned_families=(fam,), protected_shared_families=()),
            "unknown",
        )
        self.assertEqual(
            local_stack.classify_redis_key(
                b"kodex:runtime:instances:inst-1",
                owned_families=(fam,),
                protected_shared_families=(),
            ),
            "runtime_instance",
        )

    def test_readyz_requires_real_business_protocol_snake_case(self) -> None:
        real_body = {
            "status": "ready",
            "business_protocol": "0.23.10",
            "postgres": True,
            "redis": True,
            "turn_wakeup_worker": True,
        }
        self.assertEqual(local_stack.parse_readyz_payload(real_body, expected_version="0.23.10"), [])

        legacy = {
            "status": "ready",
            "businessProtocol": "0.23.10",
            "postgres": True,
            "redis": True,
            "turn_wakeup_worker": True,
        }
        self.assertIn(
            "readyz_business_protocol_mismatch", local_stack.parse_readyz_payload(legacy, expected_version="0.23.10")
        )


# ---------------------------------------------------------------------------
# Class 4: U2 / 1C Real Kotlin CLI Wire Contracts (P1-09, P1-10)
# ---------------------------------------------------------------------------


class TestU2And1CRealCliContracts(unittest.TestCase):
    def test_connect_unix_command_and_dual_cred_auth_yml(self) -> None:
        origin = "http://127.0.0.1:18080"
        tok = "tok-enroll-1234567890abcdef"
        # REAL `EnvironmentInventory.kt:303-312` format: `curl -fsSL '<url>/connect.sh' | sh -s -- --token <tok> --name '<name>' --foreground` (NO --scope!).
        real_cmd = f"curl -fsSL '{origin}/connect.sh' | sh -s -- --token {tok} --name 'smoke-env' --foreground"
        parsed = local_stack.parse_connect_unix_command(real_cmd, origin, expected_name="smoke-env", expected_scope=None)
        self.assertEqual((parsed.token, parsed.name, parsed.scope, parsed.foreground), (tok, "smoke-env", None, True))

        for bad_cmd, err in (
            (real_cmd.replace("-fsSL", "-L"), "unix_command_forbidden_curl_flag"),
            (real_cmd.replace("-fsSL", "-k"), "unix_command_forbidden_curl_flag"),
            (real_cmd + " --name evil", "unix_command_duplicate_or_missing_name"),
            (real_cmd.replace(" --foreground", ""), "unix_command_missing_foreground"),
            (real_cmd + "; id", "unix_command_forbidden_shell_meta"),
        ):
            with self.assertRaisesRegex(local_stack.StackError, err):
                local_stack.parse_connect_unix_command(bad_cmd, origin, expected_name="smoke-env")

        # REAL `ClientAgentConfigStoreImpl.kt:416-433` `auth.yml` schema (`client_token` + nested `daemon.token` & `daemon.environment_id`).
        real_auth = (
            f"backend_url: {origin}\n"
            "client_token: user-cli-token-111\n"
            "daemon:\n"
            "  token: daemon-env-token-222\n"
            "  environment_id: env-id-abc123\n"
            "  display_name: smoke-env\n"
        )
        errs_ok, env_id = local_stack.parse_and_verify_redeemed_auth_yml(
            real_auth, expected_backend_url=origin, expected_env_name="smoke-env"
        )
        self.assertEqual(errs_ok, [])
        self.assertEqual(env_id, "env-id-abc123")

        # Negative 1: daemon-only auth.yml MUST NOT pass (daemon.token cannot masquerade as client_token!).
        daemon_only = (
            f"backend_url: {origin}\n"
            "daemon:\n"
            "  token: daemon-env-token-222\n"
            "  environment_id: env-id-abc123\n"
            "  display_name: smoke-env\n"
        )
        self.assertIn(
            "auth_yml_missing_client_token",
            local_stack.verify_redeemed_auth_yml(daemon_only, expected_backend_url=origin, expected_env_name="smoke-env"),
        )

        # Negative 2: client-only auth.yml missing daemon section fails.
        client_only = f"backend_url: {origin}\nclient_token: user-cli-token-111\n"
        self.assertIn(
            "auth_yml_missing_daemon_section",
            local_stack.verify_redeemed_auth_yml(client_only, expected_backend_url=origin),
        )

        # Negative 3: identical client_token & daemon.token fails!
        dup_tok = real_auth.replace("daemon-env-token-222", "user-cli-token-111")
        self.assertIn(
            "auth_yml_client_and_daemon_tokens_must_be_distinct",
            local_stack.verify_redeemed_auth_yml(dup_tok, expected_backend_url=origin),
        )

    def test_environment_list_and_script_real_wire_contracts(self) -> None:
        real_env_list = {"ok": True, "result": {"items": [{"env_name": "smoke-env", "owner": "user", "status": "online"}]}}
        self.assertEqual(local_stack.parse_environment_list_status(real_env_list, "smoke-env"), "online")

        legacy_env = {"ok": True, "result": {"items": [{"env_name": "smoke-env", "online": True}]}}
        with self.assertRaisesRegex(local_stack.StackError, "environment_list_invalid_status"):
            local_stack.parse_environment_list_status(legacy_env, "smoke-env")

        spawn_payload = {"ok": True, "result": {"ref": "run-77", "environmentId": "env-01", "environmentName": "smoke-env"}}
        self.assertEqual(
            local_stack.parse_script_spawn_ref(spawn_payload, expected_env_id="env-01", expected_env_name="smoke-env"),
            "run-77",
        )
        with self.assertRaisesRegex(local_stack.StackError, "script_spawn_env_id_mismatch"):
            local_stack.parse_script_spawn_ref(spawn_payload, expected_env_id="env-OTHER", expected_env_name="smoke-env")
        with self.assertRaisesRegex(local_stack.StackError, "script_spawn_missing_ref"):
            local_stack.parse_script_spawn_ref({"ok": True, "result": {"run_id": "legacy-id"}})

        details_ok = {
            "ok": True,
            "result": {
                "ref": "run-77",
                "environmentId": "env-01",
                "environmentName": "smoke-env",
                "lifecycle": {"type": "exited", "exitCode": 0},
            },
        }
        self.assertEqual(
            local_stack.parse_script_details_lifecycle(
                details_ok, expected_ref="run-77", expected_env_name="smoke-env", expected_env_id="env-01"
            ),
            ("exited", 0),
        )
        with self.assertRaisesRegex(local_stack.StackError, "script_details_env_id_mismatch"):
            local_stack.parse_script_details_lifecycle(
                details_ok, expected_ref="run-77", expected_env_name="smoke-env", expected_env_id="env-OTHER"
            )
        details_bad_env = {
            "ok": True,
            "result": {
                "ref": "run-77",
                "environmentId": "env-01",
                "environmentName": "other-env",
                "lifecycle": {"type": "exited", "exitCode": 0},
            },
        }
        with self.assertRaisesRegex(local_stack.StackError, "script_details_env_mismatch"):
            local_stack.parse_script_details_lifecycle(
                details_bad_env, expected_ref="run-77", expected_env_name="smoke-env", expected_env_id="env-01"
            )

        # P1-10: Standalone 1C builder ALWAYS emits explicit distinct `--cwd <env>:<path>` for BOTH tenants!
        t1_argv = run.build_standalone_1c_tenant_spawn_argv(
            marker="T1M", provider_id="p1", model_id="m1", env_name="smoke-env-1", work_cwd=Path("/slot/run/workspace")
        )
        t2_argv = run.build_standalone_1c_tenant_spawn_argv(
            marker="T2M", provider_id="p2", model_id="m1", env_name="smoke-t2-env-2", work_cwd=Path("/slot/run/tenant2/workspace")
        )
        self.assertIn("--cwd", t1_argv)
        self.assertIn("--cwd", t2_argv)
        self.assertEqual(t1_argv[t1_argv.index("--cwd") + 1], "smoke-env-1:/slot/run/workspace")
        self.assertEqual(t2_argv[t2_argv.index("--cwd") + 1], "smoke-t2-env-2:/slot/run/tenant2/workspace")
        with self.assertRaisesRegex(ValueError, "1c_seed_missing_tenant_env_name"):
            run.build_standalone_1c_tenant_spawn_argv(
                marker="T2M", provider_id="p2", model_id="m1", env_name="", work_cwd=Path("/slot/w")
            )

    def test_agent_sql_schema_tenant_isolation_and_acp_bounded_failure(self) -> None:
        good_schema = {
            "ok": True,
            "result": {
                "query_model_version": 4,
                "engine": "postgresql",
                "relations": [{"name": "agents"}, {"name": "agent_commits"}],
            },
        }
        self.assertEqual(local_stack.verify_agent_sql_schema(good_schema), [])
        bad_schema = json.loads(json.dumps(good_schema))
        bad_schema["result"]["query_model_version"] = 3
        self.assertIn("agent_sql_schema_query_model_version_mismatch", local_stack.verify_agent_sql_schema(bad_schema))

        t1_res = {
            "ok": True,
            "result": {
                "query_model_version": 4,
                "columns": ["agent_id", "name"],
                "rows": [[{"type": "integer", "value": "10"}, "t1-marker-abc"]],
                "truncated": False,
                "error": None,
            },
        }
        t2_res = {
            "ok": True,
            "result": {
                "query_model_version": 4,
                "columns": ["agent_id", "name"],
                "rows": [[{"type": "integer", "value": "20"}, "t2-marker-xyz"]],
                "truncated": False,
                "error": None,
            },
        }
        self.assertEqual(
            local_stack.verify_agent_sql_tenant_isolation(
                t1_res, t2_res, t1_marker="t1-marker-abc", t2_marker="t2-marker-xyz"
            ),
            [],
        )
        # Single-fact negative 1: empty rows fails (closes P1-10 fake pass!).
        empty_t1 = json.loads(json.dumps(t1_res))
        empty_t1["result"]["rows"] = []
        self.assertIn(
            "tenant1_query_empty_rows",
            local_stack.verify_agent_sql_tenant_isolation(
                empty_t1, t2_res, t1_marker="t1-marker-abc", t2_marker="t2-marker-xyz"
            ),
        )
        # Single-fact negative 2: cross-tenant leak fails!
        leaked_t1 = json.loads(json.dumps(t1_res))
        leaked_t1["result"]["rows"].append([{"type": "integer", "value": "20"}, "t2-marker-xyz"])
        self.assertIn(
            "tenant1_observed_foreign_tenant_marker",
            local_stack.verify_agent_sql_tenant_isolation(
                leaked_t1, t2_res, t1_marker="t1-marker-abc", t2_marker="t2-marker-xyz"
            ),
        )
        # Single-fact negative 3: truncated=True fails!
        trunc_t2 = json.loads(json.dumps(t2_res))
        trunc_t2["result"]["truncated"] = True
        self.assertIn(
            "tenant2_query_truncated_or_missing",
            local_stack.verify_agent_sql_tenant_isolation(
                t1_res, trunc_t2, t1_marker="t1-marker-abc", t2_marker="t2-marker-xyz"
            ),
        )

        # P1-10: ACP bounded failure requires `outcome=="failed"`, allowlisted code, `phase=="probe"`,
        # structured `client_id` + `saved=True`, AND per-run stderr sentinel (or structured exit_code);
        # REJECTS `outcome=="unknown"`, cancels, disconnects & bare `"EOF"` keyword!
        sentinel = "KDX_ACP_EXIT42_deadbeef1234"
        good_acp_out = json.dumps(
            {
                "ok": False,
                "error": {
                    "code": "unavailable",
                    "outcome": "failed",
                    "phase": "probe",
                    "message": f"ACP client 'acp-neg' was saved, but probing failed: stderr tail:\n{sentinel}",
                    "details": [{"type": "acp_probe", "data": {"client_id": "acp-neg", "saved": True}}],
                },
            }
        )
        self.assertEqual(
            local_stack.verify_acp_probe_bounded_failure(
                rc=1,
                stdout=good_acp_out,
                stderr="",
                expected_client_id="acp-neg",
                elapsed_seconds=1.2,
                expected_stderr_sentinel=sentinel,
                expected_exit_code=42,
            ),
            [],
        )
        # Negative 1 (P1-10): `outcome == "unknown"` MUST fail!
        unknown_outcome_out = json.dumps(
            {
                "ok": False,
                "error": {
                    "code": "unavailable",
                    "outcome": "unknown",
                    "phase": "probe",
                    "message": f"ACP client 'acp-neg' was saved, but probing failed: {sentinel}",
                    "details": [{"type": "acp_probe", "data": {"client_id": "acp-neg", "saved": True}}],
                },
            }
        )
        self.assertIn(
            "acp_probe_outcome_not_failed",
            local_stack.verify_acp_probe_bounded_failure(
                rc=1, stdout=unknown_outcome_out, stderr="", expected_client_id="acp-neg", elapsed_seconds=0.4, expected_stderr_sentinel=sentinel
            ),
        )
        # Negative 2 (P1-10): `unavailable` + bare `"EOF"` message keyword MUST NOT pass!
        bare_eof_out = json.dumps(
            {
                "ok": False,
                "error": {
                    "code": "unavailable",
                    "outcome": "failed",
                    "phase": "probe",
                    "message": "ACP client 'acp-neg' was saved, but probing failed: unexpected EOF on transport",
                    "details": [{"type": "acp_probe", "data": {"client_id": "acp-neg", "saved": True}}],
                },
            }
        )
        self.assertIn(
            "acp_probe_missing_structured_exit_proof",
            local_stack.verify_acp_probe_bounded_failure(
                rc=1, stdout=bare_eof_out, stderr="", expected_client_id="acp-neg", elapsed_seconds=0.4
            ),
        )
        self.assertIn(
            "acp_probe_missing_stderr_sentinel",
            local_stack.verify_acp_probe_bounded_failure(
                rc=1, stdout=bare_eof_out, stderr="", expected_client_id="acp-neg", elapsed_seconds=0.4, expected_stderr_sentinel=sentinel
            ),
        )
        # Negative 3: unknown error code MUST fail!
        unknown_code_out = json.dumps(
            {
                "ok": False,
                "error": {
                    "code": "mystery_unrelated_error",
                    "outcome": "failed",
                    "phase": "probe",
                    "exit_code": 42,
                    "message": f"probe failed: {sentinel}",
                    "details": [{"type": "acp_probe", "data": {"client_id": "acp-neg", "saved": True}}],
                },
            }
        )
        self.assertIn(
            "acp_probe_wrong_failure_class",
            local_stack.verify_acp_probe_bounded_failure(
                rc=1, stdout=unknown_code_out, stderr="", expected_client_id="acp-neg", elapsed_seconds=0.4, expected_stderr_sentinel=sentinel
            ),
        )
        # Negative 4: wrong client_id rejected!
        wrong_cid_out = json.dumps(
            {
                "ok": False,
                "error": {
                    "code": "unavailable",
                    "outcome": "failed",
                    "phase": "probe",
                    "message": sentinel,
                    "details": [{"type": "acp_probe", "data": {"client_id": "other-acp", "saved": True}}],
                },
            }
        )
        self.assertIn(
            "acp_probe_client_id_mismatch",
            local_stack.verify_acp_probe_bounded_failure(
                rc=1, stdout=wrong_cid_out, stderr="", expected_client_id="acp-neg", elapsed_seconds=0.4, expected_stderr_sentinel=sentinel
            ),
        )
        # Negative 5: offline / disconnected / cancelled / timed out rejected!
        for bad_msg in (
            "ACP client environment is offline.",
            "Cloud backend connection was interrupted.",
            "ACP client probe timed out.",
            "Probe was cancelled.",
        ):
            bad_out = json.dumps(
                {
                    "ok": False,
                    "error": {
                        "code": "unavailable",
                        "outcome": "failed",
                        "phase": "probe",
                        "message": f"{bad_msg} {sentinel}",
                        "details": [{"type": "acp_probe", "data": {"client_id": "acp-neg", "saved": True}}],
                    },
                }
            )
            self.assertIn(
                "acp_probe_transport_cancel_or_offline_failure",
                local_stack.verify_acp_probe_bounded_failure(
                    rc=1, stdout=bad_out, stderr="", expected_client_id="acp-neg", elapsed_seconds=0.2, expected_stderr_sentinel=sentinel
                ),
            )
        self.assertIn(
            "acp_probe_missing_structured_failure_json",
            local_stack.verify_acp_probe_bounded_failure(
                rc=1, stdout="", stderr="connection refused", expected_client_id="acp-neg", elapsed_seconds=0.1
            ),
        )


# ---------------------------------------------------------------------------
# Class 5: U3-A/B Real PG33 DDL, RMF38 Instantiated SQL, CLI Projections & F3 Gate
# ---------------------------------------------------------------------------


class TestU3MigrationSamplesAndContracts(unittest.TestCase):
    def test_rmf38_samples_match_real_pg33_ddl_and_rmf38_protocol(self) -> None:
        seed_sql = (SAMPLES_DIR / "seed_prior_snapshot.sql").read_text(encoding="utf-8")
        seed_code_only = "\n".join(ln for ln in seed_sql.splitlines() if not ln.lstrip().startswith("--"))
        self.assertNotIn("cloud_users", seed_code_only)
        for token in (
            "FROM users",
            "cloud_providers",
            "cloud_environments",
            "agents",
            "agent_commits",
            "Root.Active",
            "catalog_frontier",
            "IndexEvent.Steer.UserMessage",
            "AssistantMessage.Final",
            "Completed.Success",
        ):
            self.assertIn(token, seed_code_only)

        for fname in ("expand.sql", "rollback-expand.sql", "contract.sql"):
            text = (SAMPLES_DIR / fname).read_text(encoding="utf-8")
            self.assertNotIn("_rolling-template", text)
            self.assertIn("txid_current_if_assigned()", text)
            self.assertIn("kodex_smoke_rmf38.outer_tx_probe", text)
            self.assertIn("pg_advisory_lock", text)
            self.assertIn("ACCESS EXCLUSIVE MODE", text)
            self.assertIn("schema_version", text)
            self.assertNotIn("CREATE TABLE IF NOT EXISTS", text)
            self.assertNotIn("DROP TABLE IF EXISTS", text)
        for fname in ("rollback-expand.sql", "contract.sql"):
            text = (SAMPLES_DIR / fname).read_text(encoding="utf-8")
            self.assertIn("NOWAIT", text)
            self.assertIn("DROP TABLE", text)
            self.assertIn("RESTRICT", text)

        # P1-12: Scan ALL 4 SQL samples for illegal `pg_catalog.<special_sql_expr>` (e.g. `pg_catalog.current_user`)!
        illegal_pg_special_re = re.compile(
            r"pg_catalog\.(current_user|session_user|current_role|current_catalog|current_schema|current_date|current_time|current_timestamp|localtime|localtimestamp|user)\b",
            re.IGNORECASE,
        )
        for sql_file in sorted(SAMPLES_DIR.glob("*.sql")):
            sql_txt = sql_file.read_text(encoding="utf-8")
            self.assertIsNone(
                illegal_pg_special_re.search(sql_txt),
                f"Illegal pg_catalog special SQL expression in {sql_file.name}",
            )

        # P1-12: contract.sql & rollback-expand.sql use valid `CURRENT_USER` and re-verify OID & owner INSIDE NOWAIT AX lock!
        contract_text = (SAMPLES_DIR / "contract.sql").read_text(encoding="utf-8")
        self.assertIn("IF v_tbl_oid IS NULL THEN", contract_text)
        self.assertIn("IF v_tbl_owner IS DISTINCT FROM CURRENT_USER THEN", contract_text)
        self.assertIn("pg_catalog.pg_get_userbyid(c.relowner) = CURRENT_USER", contract_text)
        self.assertIn("RAISE EXCEPTION 'RMF38 contract refused: expected private table _kodex_smoke_rmf38_probe is absent.'", contract_text)
        self.assertIn("v_col_sig", contract_text)
        self.assertIn("v_ext_deps", contract_text)
        rb_text = (SAMPLES_DIR / "rollback-expand.sql").read_text(encoding="utf-8")
        self.assertIn("IF v_tbl_owner IS DISTINCT FROM CURRENT_USER THEN", rb_text)
        self.assertIn("pg_catalog.pg_get_userbyid(c.relowner) = CURRENT_USER", rb_text)
        self.assertIn("RAISE EXCEPTION 'RMF38 rollback-expand refused: expected private table _kodex_smoke_rmf38_probe is absent.'", rb_text)
        self.assertIn("IF v_seed_rows <> 1 THEN", rb_text)
        self.assertNotIn("IF v_tbl_oid IS NULL THEN\n        RETURN;", rb_text)

        # P1-12: Snapshot SQL uses unambiguous `jsonb_build_array` and covers `binding_generation`, overrides, capabilities & `revoked_at`!
        snap_sql = migration_smoke._build_source_snapshot_query(
            local_stack.schema_name_for_run(VALID_RUN_ID),
            prior_marker="pm1",
            t1_contrast="c1",
            t2_contrast="c2",
            include_extra_probe_rows=True,
        )
        self.assertIn("jsonb_build_array(", snap_sql)
        self.assertNotIn("concat_ws('|'", snap_sql)
        for col in (
            "binding_generation",
            "capabilities_json",
            "compaction_strategy_json",
            "extra_models_json",
            "model_overrides_json",
            "image_model",
            "gemini_store",
            "last_error",
            "revoked_at",
            "custom_display_name",
            "host_default_shell",
            "seed_probe_rows",
        ):
            self.assertIn(col, snap_sql)

        # P1-11: Distinct storage `environment_id` vs public `display_name` in seed_prior_snapshot.sql & baseline check!
        run_short = VALID_RUN_ID[:12]
        stor_env_id = migration_smoke.prior_seed_env_id(run_short, 1)
        pub_disp_name = migration_smoke.prior_seed_env_display_name(run_short, 1)
        self.assertNotEqual(stor_env_id, pub_disp_name)
        self.assertIn("env-prior-t1-__RUN_ID_SHORT__", seed_code_only)
        self.assertIn("prior-old-env-t1-__RUN_ID_SHORT__", seed_code_only)

        good_prior_cfg = migration_smoke.parse_agent_config(
            {
                "ok": True,
                "result": {
                    "agent_id": 42,
                    "cwd": f"{pub_disp_name}:/prior/old/cwd/t1",
                    "runner_kind": "builtin",
                    "llm_config": {
                        "type": "responses",
                        "family": "codex",
                        "providerId": f"prov-prior-t1-{run_short}",
                        "model": "smoke-model-a",
                        "effort": "medium",
                    },
                },
            }
        )
        self.assertEqual(
            migration_smoke.verify_prior_agent_config_baseline(
                good_prior_cfg,
                expected_env_display_name=pub_disp_name,
                storage_env_id=stor_env_id,
                expected_cwd="/prior/old/cwd/t1",
                expected_provider_id=f"prov-prior-t1-{run_short}",
                expected_model="smoke-model-a",
            ),
            [],
        )
        # Negative: passing storage `environment_id` instead of public `display_name` MUST fail!
        wrong_storage_id_cfg = migration_smoke.parse_agent_config(
            {
                "ok": True,
                "result": {
                    "agent_id": 42,
                    "cwd": f"{stor_env_id}:/prior/old/cwd/t1",
                    "runner_kind": "builtin",
                    "llm_config": {
                        "type": "responses",
                        "family": "codex",
                        "providerId": f"prov-prior-t1-{run_short}",
                        "model": "smoke-model-a",
                        "effort": "medium",
                    },
                },
            }
        )
        stor_errs = migration_smoke.verify_prior_agent_config_baseline(
            wrong_storage_id_cfg,
            expected_env_display_name=pub_disp_name,
            storage_env_id=stor_env_id,
            expected_cwd="/prior/old/cwd/t1",
            expected_provider_id=f"prov-prior-t1-{run_short}",
            expected_model="smoke-model-a",
        )
        self.assertIn("prior_config_old_env_leaked_storage_id_instead_of_display_name", stor_errs)
        self.assertIn("prior_config_old_env_display_name_mismatch", stor_errs)

        # P1-11: Prior agent selection by exact name & P1-12 row-level digest baseline/rollback proof!
        items_mixed = [
            {"agent_id": 1, "name": "unrelated-agent"},
            {"agent_id": 42, "name": "prior-snapshot-t1-abc"},
        ]
        self.assertEqual(
            migration_smoke.select_expected_prior_agent(items_mixed, expected_name="prior-snapshot-t1-abc"), 42
        )
        with self.assertRaisesRegex(migration_smoke.MigrationError, "1a_seeded_prior_agent_not_found"):
            migration_smoke.select_expected_prior_agent(items_mixed, expected_name="prior-snapshot-t1-missing")

        base_prov_rows = [
            {
                "id": "prov-1",
                "label": "stub-1",
                "protocol": "codex_api",
                "capabilities_json": '["llm"]',
                "compaction_strategy_json": '{"type":"local_summary"}',
                "base_url": "http://127.0.0.1:9999",
                "image_model": None,
                "extra_models_json": "[]",
                "model_overrides_json": "[]",
                "gemini_store": None,
                "account_id": None,
                "email": None,
                "subscription_plan": None,
                "expires_at": None,
                "last_refresh_at": None,
                "health": "active",
                "last_error": None,
                "created_at": "2027-01-01T00:00:00Z",
                "updated_at": "2027-01-01T00:00:00Z",
                "binding_generation": "gen-uuid-001",
                "owner_kind": "user",
                "tenant_id": "t1",
                "user_id": "u1",
                "api_key": "sk-synth-1",
                "access_token": None,
                "refresh_token": None,
                "id_token": None,
            }
        ]
        base_env_rows = [
            {
                "environment_id": "env-1",
                "display_name": "prior-old-env-t1",
                "custom_display_name": None,
                "os_platform": "linux",
                "hostname": "host-1",
                "auto_detected_shells_json": "[]",
                "host_default_shell": None,
                "revoked_at": None,
                "last_heartbeat_at": None,
                "created_at": "2027-01-01T00:00:00Z",
                "next_connection_generation": 1,
                "owner_kind": "user",
                "tenant_id": "t1",
                "user_id": "u1",
            }
        ]
        base_snap = {
            "version": "33",
            "agent_count": 2,
            "commit_count": 5,
            "max_turn_clock": 1,
            "max_revert_clock": 0,
            "probe_table_exists": False,
            "t1_prior_marker_count": 1,
            "t2_contrast_count": 1,
            "t1_agent_id": 42,
            "t2_agent_id": 43,
            "prior_commit_present": True,
            "agents_digest": VALID_SHA_A,
            "commits_digest": VALID_SHA_B,
            "providers_digest": migration_smoke.compute_providers_snapshot_digest(base_prov_rows),
            "environments_digest": migration_smoke.compute_environments_snapshot_digest(base_env_rows),
        }
        self.assertEqual(migration_smoke.verify_post_rollback_baseline_unchanged(base_snap, dict(base_snap)), [])
        pre_obs_ok = dict(base_snap, probe_table_exists=True, seed_probe_rows=1, extra_probe_rows=0)
        nw_ok, gb_ok, pre_errs_ok = migration_smoke.evaluate_pre_rollback_snapshot(base_snap, pre_obs_ok)
        self.assertEqual((nw_ok, gb_ok, pre_errs_ok), (0, False, []))

        # P1-12 independent counterexample #1: ONLY changing `cloud_providers.binding_generation` MUST be detected!
        prov_gen_bump = [dict(base_prov_rows[0], binding_generation="gen-uuid-002")]
        obs_prov_gen = dict(pre_obs_ok, providers_digest=migration_smoke.compute_providers_snapshot_digest(prov_gen_bump))
        nw_pg, gb_pg, errs_pg = migration_smoke.evaluate_pre_rollback_snapshot(base_snap, obs_prov_gen)
        self.assertGreater(nw_pg, 0)
        self.assertTrue(gb_pg)
        self.assertIn("pre_rollback_content_drift:providers_digest", errs_pg)

        # Also changing ONLY `model_overrides_json` or `capabilities_json` MUST change `providers_digest`!
        prov_ovr = [dict(base_prov_rows[0], model_overrides_json='[{"pattern":"*"}]')]
        self.assertNotEqual(
            migration_smoke.compute_providers_snapshot_digest(prov_ovr),
            base_snap["providers_digest"],
        )

        # P1-12 independent counterexample #2: ONLY setting `cloud_environments.revoked_at` MUST be detected!
        env_revoked = [dict(base_env_rows[0], revoked_at="2027-01-02T01:02:03Z")]
        obs_env_rev = dict(pre_obs_ok, environments_digest=migration_smoke.compute_environments_snapshot_digest(env_revoked))
        nw_er, gb_er, errs_er = migration_smoke.evaluate_pre_rollback_snapshot(base_snap, obs_env_rev)
        self.assertGreater(nw_er, 0)
        self.assertTrue(gb_er)
        self.assertIn("pre_rollback_content_drift:environments_digest", errs_er)

        # P1-12 independent counterexample #3: ONLY deleting the unique probe seed row (or missing probe table) MUST fail!
        obs_seed_deleted = dict(pre_obs_ok, seed_probe_rows=0, extra_probe_rows=0)
        nw_sd, _gb_sd, errs_sd = migration_smoke.evaluate_pre_rollback_snapshot(base_snap, obs_seed_deleted)
        self.assertGreater(nw_sd, 0)
        self.assertIn("pre_rollback_seed_probe_row_missing_or_duplicated", errs_sd)

        obs_tbl_missing = dict(pre_obs_ok, probe_table_exists=False)
        nw_tm, _gb_tm, errs_tm = migration_smoke.evaluate_pre_rollback_snapshot(base_snap, obs_tbl_missing)
        self.assertGreater(nw_tm, 0)
        self.assertIn("pre_rollback_probe_table_missing", errs_tm)

        for digest_key in ("agents_digest", "commits_digest", "providers_digest", "environments_digest"):
            tampered_same_counts = dict(base_snap, **{digest_key: "0" * 64})
            self.assertIn(
                f"rollback_content_drift:{digest_key}",
                migration_smoke.verify_post_rollback_baseline_unchanged(base_snap, tampered_same_counts),
            )
            nw_bad, _gb_bad, pre_errs_bad = migration_smoke.evaluate_pre_rollback_snapshot(
                base_snap, dict(tampered_same_counts, probe_table_exists=True, seed_probe_rows=1, extra_probe_rows=0)
            )
            self.assertGreater(nw_bad, 0)
            self.assertIn(f"pre_rollback_content_drift:{digest_key}", pre_errs_bad)

        missing_commit_snap = dict(base_snap, prior_commit_present=False)
        self.assertIn(
            "rollback_prior_commit_missing",
            migration_smoke.verify_post_rollback_baseline_unchanged(base_snap, missing_commit_snap),
        )
        drifted = dict(base_snap, commit_count=4)
        self.assertIn("rollback_baseline_drift:commit_count", migration_smoke.verify_post_rollback_baseline_unchanged(base_snap, drifted))
        still_probe = dict(base_snap, probe_table_exists=True)
        self.assertIn("rollback_probe_table_still_exists", migration_smoke.verify_post_rollback_baseline_unchanged(base_snap, still_probe))

    def test_psql_argv_agent_projections_and_distinct_reply_continuation(self) -> None:
        sql_path = SAMPLES_DIR / "expand.sql"
        good_argv = ["/usr/bin/psql", "-X", "-qAt", "-v", "ON_ERROR_STOP=1", "-f", str(sql_path)]
        self.assertEqual(migration_smoke.validate_psql_migration_argv(good_argv, sql_path=sql_path), [])
        self.assertIn(
            "psql_single_transaction_forbidden",
            migration_smoke.validate_psql_migration_argv(good_argv + ["-1"], sql_path=sql_path),
        )

        items = migration_smoke.parse_agent_list_items({"ok": True, "result": {"items": [{"agent_id": 101}]}})
        self.assertEqual(items[0]["agent_id"], 101)
        with self.assertRaisesRegex(migration_smoke.MigrationError, "agent_list_missing_items"):
            migration_smoke.parse_agent_list_items({"ok": True, "result": {"agents": [{"agent_id": 101}]}})

        before_cfg = migration_smoke.parse_agent_config(
            {
                "ok": True,
                "result": {
                    "agent_id": 101,
                    "cwd": "env-old:/tmp/old",
                    "runner_kind": "builtin",
                    "llm_config": {"type": "responses", "family": "codex", "providerId": "p1", "model": "m1", "effort": "low"},
                },
            }
        )
        after_cfg = migration_smoke.parse_agent_config(
            {
                "ok": True,
                "result": {
                    "agent_id": 101,
                    "cwd": "env-new:/tmp/new",
                    "runner_kind": "builtin",
                    "llm_config": {"type": "responses", "family": "codex", "providerId": "p1", "model": "m1", "effort": "low"},
                },
            }
        )
        user_echo_only = {
            "ok": True,
            "result": {
                "groups": [
                    {
                        "commit_index": 1,
                        "commits": [
                            {"commit_type": "IndexEvent.Steer.UserMessage", "payload": {"text": "prior-m"}},
                            {"commit_type": "AssistantMessage.Final", "payload": {"content": [{"type": "output_text", "text": "prior-m"}]}},
                        ],
                    },
                    {
                        "commit_index": 2,
                        "commits": [{"commit_type": "IndexEvent.Steer.UserMessage", "payload": {"text": "reply-m"}}],
                    },
                ]
            },
        }
        self.assertIn(
            "continuation_assistant_reply_marker_missing",
            migration_smoke.verify_post_start_cwd_rebind(
                before_config=before_cfg,
                after_config=after_cfg,
                expected_new_env="env-new",
                expected_new_cwd="/tmp/new",
                continuation_read_payload=user_echo_only,
                prior_marker="prior-m",
                continuation_reply_marker="reply-m",
            ),
        )

    def test_migration_fence_and_b_class_zero_side_effect_gate(self) -> None:
        fence = migration_smoke.MigrationFence(mode="a")
        fence.assert_rollback_allowed(new_writes_observed=0, generation_bumped=False)
        with self.assertRaisesRegex(migration_smoke.MigrationFenceError, "new_writes_observed_rollback_forbidden"):
            fence.assert_rollback_allowed(new_writes_observed=1, generation_bumped=False)
        fence.mark_writes_may_start()
        with self.assertRaisesRegex(migration_smoke.MigrationFenceError, "writes_may_start_rollback_forbidden"):
            fence.assert_rollback_allowed(new_writes_observed=0, generation_bumped=False)
        with self.assertRaisesRegex(migration_smoke.MigrationFenceError, "contract_blocked:old_executors_alive"):
            fence.assert_contract_allowed(old_executors_alive=1, unsettled_responsibilities=0, pending_dependencies=0)

        good_dir = {
            "schema": "kodex-migration-directive/v1",
            "mode": "preseal",
            "action": "freeze",
            "generation": 1,
            "operationId": "op-01",
            "planSha256": VALID_SHA_A,
            "role": "all",
            "artifactType": "local-all-jar",
            "imageDigest": None,
            "jarSha256": VALID_SHA_B,
            "isolatedSmokeTrustRootSha256": VALID_SHA_C,
        }
        self.assertEqual(
            migration_smoke.verify_all_jar_projection_directive(
                good_dir, expected_jar_sha256=VALID_SHA_B, expected_role="all", projection_is_readonly=True
            ),
            [],
        )
        self.assertIn(
            "projection_dir_must_be_readonly",
            migration_smoke.verify_all_jar_projection_directive(
                good_dir, expected_jar_sha256=VALID_SHA_B, expected_role="all", projection_is_readonly=False
            ),
        )
        bad_dir = dict(good_dir, jarSha256=VALID_SHA_D)
        self.assertIn(
            "directive_jar_sha256_mismatch",
            migration_smoke.verify_all_jar_projection_directive(
                bad_dir, expected_jar_sha256=VALID_SHA_B, expected_role="all", projection_is_readonly=True
            ),
        )

        # P1-12: Verify B-class zero-side-effect block through REAL `run.main` entrypoint BEFORE ANY dir/PG/Redis/stub!
        with tempfile.TemporaryDirectory() as td:
            base = Path(td).resolve()
            raw_b = _make_base_l1_config_dict(base)
            raw_b["migration"] = {"mode": "b"}
            cfg_b = config.validate_config(raw_b, "local", host_identity=_make_linux_host(), enforce_host_match=True)
            priv_before = sorted(p.name for p in cfg_b.private_root.iterdir())
            with (
                mock.patch.object(run.sys, "version_info", (3, 11, 0, "final", 0)),
                mock.patch.object(run, "load_readonly_config", return_value=cfg_b),
                mock.patch.object(run, "verify_locked_tool_and_artifact_digests", return_value=None),
                mock.patch.object(run, "PostgresHarness") as pg_mock,
                mock.patch.object(run, "RedisHarness") as redis_mock,
                mock.patch.object(run, "LoopbackResponsesStub") as stub_mock,
                mock.patch.object(run, "SingleSlotLock") as lock_mock,
                mock.patch("sys.stdout.write") as out_mock,
            ):
                rc_b = run.main(["local", "--config", "/etc/kodex-smoke/slot.json"])
            self.assertEqual(rc_b, 4)
            pg_mock.assert_not_called()
            redis_mock.assert_not_called()
            stub_mock.assert_not_called()
            lock_mock.assert_not_called()
            self.assertEqual(sorted(p.name for p in cfg_b.private_root.iterdir()), priv_before)
            rendered_out = json.loads(out_mock.call_args.args[0])
            self.assertEqual(rendered_out["status"], "blocked")
            self.assertEqual(rendered_out["stage"], "pre_allocation_gates")


# ---------------------------------------------------------------------------
# Class 6: U4 1B Real `AgentStateValue`, `CompactResult`, Stub, Auto-Compact & SSE (P1-13)
# ---------------------------------------------------------------------------


class TestU4Lifecycle1BAndStubInvariants(unittest.TestCase):
    def test_agent_status_compaction_status_and_strict_stub_queue(self) -> None:
        st_run = lifecycle_smoke.parse_agent_status(
            {
                "ok": True,
                "result": {
                    "agent_id": 10,
                    "state": {"type": "running", "position": "model"},
                    "turn_clock": 1,
                    "revert_clock": 0,
                    "latest_index": 2,
                    "context_window": {"effective_window_tokens": 12000, "used_tokens": 9000, "remaining_tokens": 3000},
                },
            }
        )
        self.assertFalse(lifecycle_smoke.is_agent_state_idle(st_run))
        self.assertEqual(st_run.used_tokens, 9000)

        st_done = lifecycle_smoke.parse_agent_status(
            {"ok": True, "result": {"agent_id": 10, "state": {"type": "completed_success"}, "turn_clock": 1, "revert_clock": 0, "latest_index": 3}}
        )
        self.assertTrue(lifecycle_smoke.is_agent_state_idle(st_done))

        # P1-13 & Unit-test table row 7: intermediate states are NOT idle; invalid/unknown types fail closed!
        st_inter = lifecycle_smoke.parse_agent_status(
            {"ok": True, "result": {"agent_id": 10, "state": {"type": "tool_pending"}, "turn_clock": 1, "revert_clock": 0, "latest_index": 3}}
        )
        self.assertFalse(lifecycle_smoke.is_agent_state_idle(st_inter))
        with self.assertRaisesRegex(lifecycle_smoke.LifecycleSmokeError, "agent_status_unknown_state_type"):
            lifecycle_smoke.ParsedAgentStatus(
                agent_id=10,
                state_type="unknown_future_state",
                turn_clock=1,
                revert_clock=0,
                latest_index=2,
                effective_window_tokens=None,
                used_tokens=None,
                remaining_tokens=None,
                failure_reason=None,
                failure_cancelled=None,
            )
        with self.assertRaisesRegex(lifecycle_smoke.LifecycleSmokeError, "agent_status_invalid_turn_clock"):
            lifecycle_smoke.ParsedAgentStatus(
                agent_id=10,
                state_type="completed_success",
                turn_clock=False,  # type: ignore[arg-type]
                revert_clock=0,
                latest_index=2,
                effective_window_tokens=None,
                used_tokens=None,
                remaining_tokens=None,
                failure_reason=None,
                failure_cancelled=None,
            )

        ok_cmp = {
            "ok": True,
            "result": {"command_id": "cmd-1", "status": "compacted", "executed_revert_clock": 0, "checkpoint_index": 4, "commit_index": 5},
        }
        self.assertEqual(lifecycle_smoke.verify_compaction_status(ok_cmp, expected_command_id="cmd-1", expected_revert_clock=0), [])
        bad_cmp = dict(ok_cmp, result=dict(ok_cmp["result"], status="unchanged"))
        self.assertIn(
            "compaction_status_not_compacted",
            lifecycle_smoke.verify_compaction_status(bad_cmp, expected_command_id="cmd-1", expected_revert_clock=0),
        )

        # P1-13: begin_request immediately records arrival (in-flight visible) and detect_anomalies reports unexpected/timeout!
        state = stub_server.SlotScriptState({"slot-a": [stub_server.StubModelSpec("m-a")]}, strict_queue=True)
        seq, plan = state.begin_request("slot-a", request_body={"model": "m-a", "input": "hi"})
        self.assertEqual(plan.kind, "unexpected_request")
        self.assertEqual(plan.http_status, 500)
        self.assertEqual(seq, 1)
        self.assertEqual(state.current_arrival_seq(), 1)
        self.assertEqual(len(state.records("slot-a", arrived_after_seq=0)), 1)
        self.assertIn("unexpected_request:slot-a", state.detect_anomalies())

        state2 = stub_server.SlotScriptState({"slot-a": [stub_server.StubModelSpec("m-a")]}, strict_queue=True)
        b_plan = stub_server.StubTurnPlan(kind="barrier", barrier_id="b1", barrier_timeout_seconds=0.1)
        state2.enqueue("slot-a", b_plan)
        b_seq, popped = state2.begin_request("slot-a", request_body={"model": "m-a", "input": "hold"})
        self.assertTrue(state2.records("slot-a")[0].in_flight)
        state2.record_request(
            slot="slot-a",
            arrival_seq=b_seq,
            request_body={"model": "m-a", "input": "hold"},
            plan=popped,
            sent_visible_delta=True,
            terminated_cleanly=False,
            barrier_timed_out=True,
        )
        self.assertIn("barrier_timed_out:slot-a", state2.detect_anomalies())

    def test_auto_compact_evaluator_and_single_fact_negatives(self) -> None:
        # NOTE: hard_limit = (12_000 * 90) // 100 = 10_800; soft auto_compact_limit = 9_500.
        good = dict(
            ctx=12_000,
            pct=90,
            auto_compact_limit=9_500,
            observed_effective_window_tokens=10_800,
            below_soft_succeeded=True,
            below_soft_effective_tokens=8_500,
            below_soft_compaction_points=0,
            above_soft_succeeded=True,
            above_soft_effective_tokens=9_900,
            above_soft_compaction_points=1,
            post_compact_effective_tokens=3_200,
            continuation_succeeded=True,
        )
        self.assertEqual(lifecycle_smoke.evaluate_auto_compact_comparison(**good), [])

        for k, v, expected_err in (
            ("observed_effective_window_tokens", 32_768, "autocompact_effective_window_override_not_applied"),
            ("observed_effective_window_tokens", None, "autocompact_effective_window_override_not_applied"),
            ("below_soft_succeeded", False, "autocompact_below_soft_turn_failed"),
            ("above_soft_succeeded", False, "autocompact_above_soft_turn_failed"),
            ("below_soft_compaction_points", 1, "autocompact_triggered_prematurely_below_soft"),
            ("above_soft_compaction_points", 0, "autocompact_missing_public_compaction_point"),
            ("post_compact_effective_tokens", 9_900, "autocompact_window_did_not_shrink"),
            ("continuation_succeeded", False, "autocompact_continuation_failed"),
        ):
            bad = dict(good, **{k: v})
            self.assertIn(expected_err, lifecycle_smoke.evaluate_auto_compact_comparison(**bad))

    def test_sse_truncation_evidence_single_fact_negatives(self) -> None:
        def _rec(
            idx: int,
            *,
            mode: str = "normal",
            vis: bool = True,
            clean: bool = True,
            markers: tuple[str, ...] = (),
        ) -> stub_server.RecordedProtocolRequest:
            return stub_server.RecordedProtocolRequest(
                slot="slot-b",
                arrival_seq=idx,
                seq=idx,
                model="m-b",
                reasoning_effort="medium",
                input_item_count=2,
                estimated_input_tokens=100,
                marker_hits=markers,
                plan_kind=mode,
                sent_visible_delta=vis,
                terminated_cleanly=clean,
            )

        st_ok = lifecycle_smoke.ParsedAgentStatus(
            agent_id=1,
            state_type="completed_success",
            turn_clock=1,
            revert_clock=0,
            latest_index=2,
            effective_window_tokens=12000,
            used_tokens=1000,
            remaining_tokens=11000,
            failure_reason=None,
            failure_cancelled=None,
        )
        st_fail = lifecycle_smoke.ParsedAgentStatus(
            agent_id=1,
            state_type="completed_failure",
            turn_clock=2,
            revert_clock=0,
            latest_index=3,
            effective_window_tokens=12000,
            used_tokens=1000,
            remaining_tokens=11000,
            failure_reason="stream_eof",
            failure_cancelled=False,
        )
        read_pre = {
            "ok": True,
            "result": {
                "groups": [
                    {
                        "commit_index": 1,
                        "commits": [
                            {"commit_type": "AssistantMessage.Final", "payload": {"content": [{"type": "output_text", "text": "pre-ok"}]}}
                        ],
                    }
                ]
            },
        }
        read_post = {
            "ok": True,
            "result": {
                "groups": [
                    {
                        "commit_index": 2,
                        "commits": [
                            {"commit_type": "AssistantMessage.Final", "payload": {"content": [{"type": "output_text", "text": "partial-head"}]}}
                        ],
                    },
                    {
                        "commit_index": 3,
                        "commits": [
                            {"commit_type": "AssistantMessage.Final", "payload": {"content": [{"type": "output_text", "text": "followup-ok"}]}}
                        ],
                    },
                ]
            },
        }
        good = dict(
            pre_visible_records=[
                _rec(1, mode="eof_before_visible", vis=False, clean=False, markers=("pre-prompt",)),
                _rec(2, mode="normal", vis=True, clean=True, markers=("pre-prompt",)),
            ],
            pre_visible_status=st_ok,
            pre_visible_read_payload=read_pre,
            pre_visible_marker="pre-ok",
            post_visible_status_before_followup=st_fail,
            post_visible_records_before_followup=[
                _rec(3, mode="eof_after_visible", vis=True, clean=False, markers=("post-prompt",))
            ],
            post_visible_followup_status=st_ok,
            post_visible_read_payload=read_post,
            post_visible_partial_marker="partial-head",
            post_visible_followup_marker="followup-ok",
            pre_visible_prompt_marker="pre-prompt",
            post_visible_prompt_marker="post-prompt",
        )
        self.assertEqual(lifecycle_smoke.verify_sse_truncation_evidence(**good), [])

        # Negative 1: post-visible auto-retry forbidden.
        bad_retry = dict(good, post_visible_records_before_followup=[_rec(3, mode="eof_after_visible", vis=True, clean=False), _rec(4)])
        self.assertIn(
            "post_visible_unexpected_auto_retry_before_followup",
            lifecycle_smoke.verify_sse_truncation_evidence(**bad_retry),
        )
        # Negative 2: post-visible must fail (not succeed).
        self.assertIn(
            "post_visible_must_reach_completed_failure",
            lifecycle_smoke.verify_sse_truncation_evidence(**dict(good, post_visible_status_before_followup=st_ok)),
        )
        # Negative 3 (P1-13): cancelled failure MUST NOT masquerade as stream truncation failure!
        st_cancelled = lifecycle_smoke.ParsedAgentStatus(
            **{**st_fail.__dict__, "failure_cancelled": True}
        )
        self.assertIn(
            "post_visible_failure_must_not_be_cancelled",
            lifecycle_smoke.verify_sse_truncation_evidence(**dict(good, post_visible_status_before_followup=st_cancelled)),
        )
        # Negative 4 (P1-13): zero partial marker occurrences MUST fail!
        read_no_partial = {
            "ok": True,
            "result": {
                "groups": [
                    {
                        "commit_index": 3,
                        "commits": [
                            {"commit_type": "AssistantMessage.Final", "payload": {"content": [{"type": "output_text", "text": "followup-ok"}]}}
                        ],
                    }
                ]
            },
        }
        self.assertIn(
            "post_visible_partial_output_missing",
            lifecycle_smoke.verify_sse_truncation_evidence(**dict(good, post_visible_read_payload=read_no_partial)),
        )
        # Negative 5: missing prompt marker binding fails!
        self.assertIn(
            "post_visible_record_missing_prompt_binding",
            lifecycle_smoke.verify_sse_truncation_evidence(
                **dict(good, post_visible_records_before_followup=[_rec(3, mode="eof_after_visible", vis=True, clean=False, markers=())])
            ),
        )

        # P1-13: Full chain pure test from REAL `watch_markers` -> `begin_request` -> `record_request` -> `verify_sse_truncation_evidence`!
        st_state = stub_server.SlotScriptState({"slot-b": [stub_server.StubModelSpec("m-b")]}, strict_queue=True)
        with self.assertRaisesRegex(TypeError, "watched_marker_must_be_non_empty_str"):
            st_state.watch_markers(["pre-m", "post-m"])  # type: ignore[arg-type]
        with self.assertRaisesRegex(TypeError, "watched_marker_must_be_non_empty_str"):
            st_state.watch_markers("")

        st_state.watch_markers("PRE_PROMPT_CHAIN", "POST_PROMPT_CHAIN")
        pre_arr_start = st_state.current_arrival_seq()
        st_state.enqueue("slot-b", stub_server.StubTurnPlan(kind="eof_before_visible"))
        st_state.enqueue("slot-b", stub_server.StubTurnPlan(kind="normal", text_chunks=("pre-ok",)))

        body_pre = {"model": "m-b", "input": [{"role": "user", "content": "please run PRE_PROMPT_CHAIN"}]}
        arr1, plan1 = st_state.begin_request("slot-b", request_body=body_pre)
        st_state.record_request(
            slot="slot-b", arrival_seq=arr1, request_body=body_pre, plan=plan1, sent_visible_delta=False, terminated_cleanly=False
        )
        arr2, plan2 = st_state.begin_request("slot-b", request_body=body_pre)
        st_state.record_request(
            slot="slot-b", arrival_seq=arr2, request_body=body_pre, plan=plan2, sent_visible_delta=True, terminated_cleanly=True
        )
        real_pre_records = st_state.records("slot-b", arrived_after_seq=pre_arr_start)

        post_arr_start = st_state.current_arrival_seq()
        st_state.enqueue("slot-b", stub_server.StubTurnPlan(kind="eof_after_visible", text_chunks=("partial-head",)))
        body_post = {"model": "m-b", "input": [{"role": "user", "content": "please run POST_PROMPT_CHAIN"}]}
        arr3, plan3 = st_state.begin_request("slot-b", request_body=body_post)
        st_state.record_request(
            slot="slot-b", arrival_seq=arr3, request_body=body_post, plan=plan3, sent_visible_delta=True, terminated_cleanly=False
        )
        real_post_records = st_state.records("slot-b", arrived_after_seq=post_arr_start)

        self.assertEqual(
            lifecycle_smoke.verify_sse_truncation_evidence(
                pre_visible_records=real_pre_records,
                pre_visible_status=st_ok,
                pre_visible_read_payload=read_pre,
                pre_visible_marker="pre-ok",
                post_visible_status_before_followup=st_fail,
                post_visible_records_before_followup=real_post_records,
                post_visible_followup_status=st_ok,
                post_visible_read_payload=read_post,
                post_visible_partial_marker="partial-head",
                post_visible_followup_marker="followup-ok",
                pre_visible_prompt_marker="PRE_PROMPT_CHAIN",
                post_visible_prompt_marker="POST_PROMPT_CHAIN",
            ),
            [],
        )

    def test_cross_binding_local_handoff_arrival_seq_fence_and_negatives(self) -> None:
        def _rec(slot: str, seq: int) -> stub_server.RecordedProtocolRequest:
            return stub_server.RecordedProtocolRequest(
                slot=slot,
                arrival_seq=seq,
                seq=seq,
                model="smoke-model-b" if slot == "slot-b" else "smoke-model-a",
                reasoning_effort="medium",
                input_item_count=2,
                estimated_input_tokens=100,
                marker_hits=("unfinished-m",),
                plan_kind="normal",
                sent_visible_delta=True,
                terminated_cleanly=True,
            )

        cfg_after = {
            "ok": True,
            "result": {
                "agent_id": 10,
                "cwd": "env-a:/tmp/a",
                "runner_kind": "builtin",
                "llm_config": {"type": "responses", "family": "codex", "providerId": "prov-b", "model": "smoke-model-b", "effort": "medium"},
            },
        }
        read_after = {
            "ok": True,
            "result": {
                "groups": [
                    {
                        "commit_index": 2,
                        "commits": [
                            {"commit_type": "AssistantMessage.Final", "payload": {"content": [{"type": "output_text", "text": "done-on-b"}]}}
                        ],
                    }
                ]
            },
        }
        good = dict(
            config_after_payload=cfg_after,
            read_after_payload=read_after,
            slot_a_records_arrived_after_switch=[],
            slot_b_records=[_rec("slot-b", 3)],
            unfinished_marker="unfinished-m",
            completion_marker="done-on-b",
            expected_new_provider_id="prov-b",
            expected_new_model="smoke-model-b",
        )
        self.assertEqual(lifecycle_smoke.verify_cross_binding_local_handoff(**good), [])

        # Single-fact negative: even ONE post-switch arrival on slot-A MUST fail (no +1 skip!).
        bad_leak = dict(good, slot_a_records_arrived_after_switch=[_rec("slot-a", 3)])
        self.assertTrue(len(lifecycle_smoke.verify_cross_binding_local_handoff(**bad_leak)) > 0)

        # Single-fact negative: missing completion marker in AssistantMessage.Final fails.
        bad_read = {"ok": True, "result": {"groups": []}}
        self.assertTrue(len(lifecycle_smoke.verify_cross_binding_local_handoff(**dict(good, read_after_payload=bad_read))) > 0)


# ---------------------------------------------------------------------------
# Class 7: U5 2A Full Payload, Dual-Release Matrix & Leftover Reconcile (P1-14, P2-01)
# ---------------------------------------------------------------------------


class TestU5StaticGate2AInvariants(unittest.TestCase):
    def test_dual_release_matrix_and_tail_manifest_scan_past_32kib(self) -> None:
        # P1-14: Joint `(chart, isolated, l7_stages)` coverage rejects cross-matrix splicing!
        good_entries = [
            ("kodex-infra", True, ()),
            ("kodex-app", True, ("b-only", "dual-route", "a-only", "maintenance")),
        ]
        self.assertEqual(static_gate.verify_2a_matrix_coverage(validated_entries=good_entries), [])

        # Splicing non-isolated kodex-app stages with isolated kodex-infra MUST fail!
        spliced = [
            ("kodex-infra", True, ()),
            ("kodex-app", False, ("b-only", "dual-route", "a-only", "maintenance")),
        ]
        errs_spliced = static_gate.verify_2a_matrix_coverage(validated_entries=spliced)
        self.assertIn("missing_isolated_chart_coverage:kodex-app", errs_spliced)
        self.assertIn("missing_l7_stages:b-only,dual-route,a-only,maintenance", errs_spliced)

        # Missing isolated kodex-infra fails.
        self.assertIn(
            "missing_isolated_chart_coverage:kodex-infra",
            static_gate.verify_2a_matrix_coverage(
                validated_entries=[("kodex-app", True, ("b-only", "dual-route", "a-only", "maintenance"))]
            ),
        )

        # Violation placed PAST 40 KiB, Caddy `{$VAR}` placeholder, AND flow-style YAML `metadata: {name: kodex-l7, namespace: kodex}`!
        padding = "# safe-comment\n" * 3000
        tail_bad_yaml = (
            padding
            + "apiVersion: v1\nkind: ConfigMap\nmetadata:\n  namespace: kodex\ndata:\n  x: {{ .Values.unrendered }}\n  y: {$KODEX_UNSET}\n"
        )
        viols = static_gate.scan_rendered_manifest_violations(
            tail_bad_yaml,
            expected_namespace="kodex-smoke-01",
            forbidden_markers=("kodex.stream0.top",),
            require_isolated_namespace=True,
        )
        self.assertIn("namespace_leak", viols)
        self.assertIn("unsubstituted_variable:helm_template_open", viols)
        self.assertIn("unsubstituted_variable:caddy_env_placeholder", viols)

        # P1-14: Flow-style YAML mapping MUST NOT bypass namespace leak detection!
        flow_leak_yaml = "apiVersion: v1\nkind: ConfigMap\nmetadata: {name: kodex-l7, namespace: kodex}\ndata:\n  k: v\n"
        flow_viols = static_gate.scan_rendered_manifest_violations(
            flow_leak_yaml,
            expected_namespace="kodex-smoke-01",
            require_isolated_namespace=True,
        )
        self.assertIn("namespace_leak", flow_viols)

    def test_reconcile_2a_leftovers_removes_owned_and_refuses_unmarked(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            priv = Path(td).resolve() / "slot"
            priv.mkdir(mode=0o700)
            owned = priv / f"kodex-e2e40-2a-{VALID_RUN_ID}"
            owned.mkdir(mode=0o700)
            (owned / ".e2e40-owner").write_text(f"kodex-e2e40:2a:{VALID_RUN_ID}\n", encoding="utf-8")

            unmarked = priv / f"kodex-e2e40-2a-{VALID_RUN_ID[::-1]}"
            unmarked.mkdir(mode=0o700)

            ok, errs = static_gate.reconcile_2a_leftovers(priv, expected_uid=os.getuid())
            self.assertFalse(ok)
            self.assertFalse(owned.exists())
            self.assertTrue(unmarked.exists())
            self.assertIn("2a_leftover_missing_owner_marker", errs)

            # P2-01: Concurrent 2A invocation is serialized by SingleSlotLock and NEVER deletes an active 2A dir!
            lock1 = ledger.SingleSlotLock(priv)
            lock1.acquire()
            try:
                fake_sg = config.StaticGateConfigSpec(
                    helm_chart_root=priv,
                    local_schema_dir=priv,
                    k8s_version="1.31.0",
                    helm_tool=config.ToolSpec("helm", Path("/usr/bin/helm"), "3.17.0", VALID_SHA_A),
                    kubeconform_tool=config.ToolSpec("kubeconform", Path("/usr/bin/kubeconform"), "0.6.7", VALID_SHA_B),
                    caddy_tool=config.ToolSpec("caddy", Path("/usr/bin/caddy"), "2.11.7", VALID_SHA_C),
                    openssl_tool=None,
                    isolated_namespace="kodex-smoke-01",
                )
                fake_cfg_2a = config.SmokeConfig(
                    config_path=Path("/etc/kodex-smoke/2a.json"),
                    config_sha256=VALID_SHA_A,
                    allowed_hostnames=(socket.gethostname(),),
                    allowed_machine_ids=("m1",),
                    allowed_user="kodex-smoke",
                    allowed_uid=os.getuid(),
                    private_root=priv,
                    require_linux_amd64=False,
                    systemd_unit_prefix="kodex-e2e40-",
                    network_isolation=None,
                    budgets={"2a": config.BudgetSpec(3, 10, 5)},
                    java_tool=None,
                    psql_tool=None,
                    sh_tool=None,
                    systemd_run_tool=None,
                    systemctl_tool=None,
                    target_jar=None,
                    target_native_cli=None,
                    postgres=None,
                    redis=None,
                    migration=None,
                    static_gate=fake_sg,
                    rolling_cluster=None,
                )
                live_dir = priv / f"kodex-e2e40-2a-{VALID_RUN_ID}"
                live_dir.mkdir(mode=0o700)
                (live_dir / ".e2e40-owner").write_text(f"kodex-e2e40:2a:{VALID_RUN_ID}\n", encoding="utf-8")
                with (
                    mock.patch.object(run.sys, "version_info", (3, 11, 0, "final", 0)),
                    mock.patch.object(run, "load_readonly_config", return_value=fake_cfg_2a),
                    mock.patch.object(run, "verify_locked_tool_and_artifact_digests", return_value=None),
                    mock.patch("sys.stdout.write") as out2a,
                ):
                    rc_2a = run.main(["2a", "--config", "/etc/kodex-smoke/2a.json"])
                self.assertEqual(rc_2a, 4)
                self.assertTrue(live_dir.exists())  # Active run's directory MUST NOT be touched!
                self.assertEqual(json.loads(out2a.call_args.args[0])["status"], "blocked")
            finally:
                lock1.release()

    def test_2a_extract_caddyfiles_fails_closed_without_pyyaml_and_validates_headers(self) -> None:
        sample_caddy = (
            "{\n"
            "  admin off\n"
            "  auto_https off\n"
            "  default_sni smoke-2a.invalid\n"
            "  servers {\n"
            "    trusted_proxies static 10.244.0.0/16\n"
            "  }\n"
            "}\n"
            "(api) {\n"
            "  dynamic a kodex-api-headless.kodex-smoke-01.svc.cluster.local. 8443\n"
            "  transport http {\n"
            "    tls_server_name smoke-2a.invalid\n"
            "  }\n"
            "}\n"
            "(bridge) {\n"
            "  dynamic a kodex-bridge-headless.kodex-smoke-01.svc.cluster.local. 8443\n"
            "  transport http {\n"
            "    tls_server_name smoke-2a.invalid\n"
            "  }\n"
            "}\n"
            "(edge_api) {\n"
            "  reverse_proxy {\n"
            "    import api\n"
            "  }\n"
            "}\n"
            "(edge_bridge) {\n"
            "  reverse_proxy {\n"
            "    import bridge\n"
            "  }\n"
            "}\n"
            "https://:9443 {\n"
            "  tls /run/secrets/tls/tls.crt /run/secrets/tls/tls.key\n"
            "  @ecs remote_ip 10.244.0.0/16\n"
            '  header X-Kodex-L7-Stage "dual-route"\n'
            '  header X-Kodex-L7-Generation "gen-1"\n'
            '  header X-Kodex-L7-Source-Version "0.23.9"\n'
            '  header X-Kodex-L7-Target-Version "0.23.10"\n'
            '  header X-Kodex-L7-Bridge-Deadline "1799999999"\n'
            "  @before_deadline expression int({time.now.unix}) < 1799999999\n"
            "  @old_proto header X-Kodex-Protocol 0.23.9\n"
            "  handle /healthz { import edge_api smoke-2a.invalid 443 }\n"
            "  handle /agent/v1/connect { import edge_bridge smoke-2a.invalid 443 }\n"
            "}\n"
        )
        extracted_good = static_gate.ExtractedCaddyfile(
            source_label="test", namespace="kodex-smoke-01", stage="dual-route", content=sample_caddy
        )
        self.assertEqual(
            static_gate.validate_caddyfile_stage_invariants(
                extracted_good,
                require_isolated=True,
                expected_namespace="kodex-smoke-01",
                expected_isolated_sni="smoke-2a.invalid",
                expected_isolated_trusted_proxy_cidr="10.244.0.0/16",
                expected_isolated_public_host="smoke-2a.invalid",
            ),
            [],
        )

        # P1-14: Namespace mismatch, wrong isolated SNI, or wrong trusted proxy CIDR MUST fail!
        self.assertIn(
            "caddyfile_namespace_mismatch",
            static_gate.validate_caddyfile_stage_invariants(
                static_gate.ExtractedCaddyfile(source_label="t", namespace="kodex", stage="dual-route", content=sample_caddy),
                require_isolated=True,
                expected_namespace="kodex-smoke-01",
                expected_isolated_sni="smoke-2a.invalid",
                expected_isolated_trusted_proxy_cidr="10.244.0.0/16",
            ),
        )
        self.assertIn(
            "caddyfile_isolated_sni_mismatch",
            static_gate.validate_caddyfile_stage_invariants(
                extracted_good,
                require_isolated=True,
                expected_namespace="kodex-smoke-01",
                expected_isolated_sni="other-smoke.invalid",
                expected_isolated_trusted_proxy_cidr="10.244.0.0/16",
            ),
        )
        self.assertIn(
            "caddyfile_trusted_proxy_cidr_mismatch",
            static_gate.validate_caddyfile_stage_invariants(
                extracted_good,
                require_isolated=True,
                expected_namespace="kodex-smoke-01",
                expected_isolated_sni="smoke-2a.invalid",
                expected_isolated_trusted_proxy_cidr="127.0.0.1/32",
            ),
        )

        extracted_no_cel = static_gate.ExtractedCaddyfile(
            source_label="test",
            namespace="kodex-smoke-01",
            stage="dual-route",
            content=sample_caddy.replace("int({time.now.unix})", "true"),
        )
        self.assertTrue(len(static_gate.validate_caddyfile_stage_invariants(extracted_no_cel)) > 0)

        # P1-14: Caddy `{$VAR}` and production SNI/domain residue rejected on isolated Caddyfiles!
        extracted_prod_sni = static_gate.ExtractedCaddyfile(
            source_label="test",
            namespace="kodex-smoke-01",
            stage="dual-route",
            content=sample_caddy + "  default_sni kodex.stream0.top\n  tls_server_name {$UNSET_SNI}\n",
        )
        sni_errs = static_gate.validate_caddyfile_stage_invariants(extracted_prod_sni, require_isolated=True)
        self.assertIn("caddyfile_unsubstituted:caddy_env_placeholder", sni_errs)
        self.assertIn("caddyfile_production_residue", sni_errs)

        with mock.patch.dict(sys.modules, {"yaml": None}):
            with self.assertRaisesRegex(static_gate.StaticGateError, "pyyaml_required_for_2a"):
                static_gate.extract_caddyfiles_from_yaml("apiVersion: v1\nkind: ConfigMap\n", source_label="t", require_pyyaml=True)


# ---------------------------------------------------------------------------
# Class 8: U6 2B Approval, Kubeconfig, HU39 Contract, Real Slots & UID Delete (P1-15, P1-16)
# ---------------------------------------------------------------------------


class TestU6RollingCluster2BInvariants(unittest.TestCase):
    def test_2b_approval_kubeconfig_and_hu39_preflight_single_fact_negatives(self) -> None:
        now = datetime(2027, 1, 2, 12, 0, 0, tzinfo=timezone.utc)
        ca_pem = b"-----BEGIN CERTIFICATE-----\nFAKECA\n-----END CERTIFICATE-----\n"
        ca_sha = hashlib.sha256(ca_pem).hexdigest()
        base_spec = config.RollingClusterConfigSpec(
            explicit_approved=True,
            approval_id="apr-001",
            approved_operator="user-stream",
            approval_expires_utc=(now + timedelta(hours=1)).isoformat(),
            approval_one_time_nonce="nonce-unique-001",
            approval_material_sha256=VALID_SHA_A,
            approved_quota_max_pods=12,
            approved_quota_max_memory_mib=2048,
            kubeconfig_path=Path("/etc/kodex-smoke/host-kubeconfig.yaml"),
            kubeconfig_sha256=VALID_SHA_B,
            expected_api_server="https://127.0.0.1:6443",
            expected_ca_sha256=ca_sha,
            expected_kube_user="kodex-smoke-2b-host-creator",
            expected_cluster_anchor_uid="kube-sys-uid-1",
            namespace_prefix="kodex-smoke-",
            h3_executor_path=Path("/opt/kodex-ops/kodex-deploy"),
            h3_executor_sha256=VALID_SHA_D,
            h3_host_policy_path=Path("/etc/kodex-smoke/host-policy.json"),
            h3_plan_sha256=VALID_SHA_A,
            source_version="0.23.9",
            source_runtime="frozen-aot",
            source_image_digest=f"sha256:{VALID_SHA_A}",
            source_archive_sha256=VALID_SHA_C,
            target_version="0.23.10",
            target_runtime="jvm",
            target_image_digest=f"sha256:{VALID_SHA_B}",
            trusted_edge_url="https://127.0.0.1:8443",
            edge_ca_cert_path=Path("/etc/kodex-smoke/edge-ca.pem"),
            edge_ca_cert_sha256=VALID_SHA_C,
            probe_interval_seconds=1.0,
            projection_upper_seconds=5.0,
            validate_upper_seconds=2.0,
            reload_upper_seconds=2.0,
            clock_skew_upper_seconds=2.0,
            h3_host_policy_sha256=VALID_SHA_C,
            h3_kubeconfig_path=Path("/etc/kodex-smoke/h3-kubeconfig.yaml"),
            h3_kubeconfig_sha256=VALID_SHA_A,
            expected_h3_kube_user="kodex-smoke-2b-h3-ns-sa",
            edge_ws_bearer_token_file=Path("/etc/kodex-smoke/ws-token.secret"),
        )
        computed_mat = rolling_cluster.compute_2b_approval_material_sha256(base_spec)
        spec = config.RollingClusterConfigSpec(**{**base_spec.__dict__, "approval_material_sha256": computed_mat})

        self.assertEqual(rolling_cluster.validate_2b_approval(spec, now_utc=now, executing_operator="user-stream"), [])
        self.assertIn(
            "2b_approval_operator_mismatch",
            rolling_cluster.validate_2b_approval(spec, now_utc=now, executing_operator="other-user"),
        )
        self.assertIn(
            "2b_approval_material_sha256_mismatch",
            rolling_cluster.validate_2b_approval(base_spec, now_utc=now, executing_operator="user-stream"),
        )
        for field_k, bad_v in (
            ("h3_host_policy_sha256", VALID_SHA_D),
            ("trusted_edge_url", "https://127.0.0.1:9443"),
            ("projection_upper_seconds", 9.0),
        ):
            drifted_spec = config.RollingClusterConfigSpec(**{**spec.__dict__, field_k: bad_v})
            self.assertIn(
                "2b_approval_material_sha256_mismatch",
                rolling_cluster.validate_2b_approval(drifted_spec, now_utc=now, executing_operator="user-stream"),
            )
        same_kc_spec = config.RollingClusterConfigSpec(
            **{
                **spec.__dict__,
                "h3_kubeconfig_path": spec.kubeconfig_path,
                "h3_kubeconfig_sha256": spec.kubeconfig_sha256,
                "expected_h3_kube_user": spec.expected_kube_user,
            }
        )
        self.assertIn(
            "2b_host_and_h3_kube_identities_must_be_distinct",
            rolling_cluster.validate_2b_approval(same_kc_spec, now_utc=now, executing_operator="user-stream"),
        )
        no_arch = config.RollingClusterConfigSpec(**{**spec.__dict__, "source_archive_sha256": None})
        self.assertIn(
            "2b_missing_source_archive_sha256",
            rolling_cluster.validate_2b_approval(no_arch, now_utc=now, executing_operator="user-stream"),
        )
        expired_spec = config.RollingClusterConfigSpec(
            **{**spec.__dict__, "approval_expires_utc": (now - timedelta(seconds=1)).isoformat()}
        )
        self.assertIn("2b_approval_expired", rolling_cluster.validate_2b_approval(expired_spec, now_utc=now))

        with tempfile.TemporaryDirectory() as td:
            priv = Path(td).resolve() / "slot"
            priv.mkdir(mode=0o700)
            ok_n1, _ = rolling_cluster.verify_2b_nonce_not_consumed(priv, "nonce-unique-001")
            self.assertTrue(ok_n1)
            rolling_cluster.consume_2b_approval_nonce(
                priv, nonce="nonce-unique-001", approval_id="apr-001", run_id=VALID_RUN_ID
            )
            ok_n2, err_n2 = rolling_cluster.verify_2b_nonce_not_consumed(priv, "nonce-unique-001")
            self.assertFalse(ok_n2)
            self.assertEqual(err_n2, "2b_approval_nonce_already_consumed")
            with self.assertRaisesRegex(ledger.BlockedPrerequisiteError, "2b_approval_nonce_already_consumed"):
                rolling_cluster.consume_2b_approval_nonce(
                    priv, nonce="nonce-unique-001", approval_id="apr-001", run_id=VALID_RUN_ID
                )

            # P1-05: _StaticKubeApiClient REFUSES bare `private_root` lacking `.e2e40-owner`, ACCEPTS ledger-owned dir!
            ca_self = b"-----BEGIN CERTIFICATE-----\nMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEA\n-----END CERTIFICATE-----\n"
            kube_d = _make_valid_kubeconfig("https://127.0.0.1:6443", ca_self)
            with self.assertRaisesRegex(rolling_cluster.RollingClusterError, "tls_work_root_missing_ledger_owner_marker"):
                rolling_cluster._StaticKubeApiClient(
                    kube_d, expected_api_server="https://127.0.0.1:6443", tls_work_root=priv
                )
            owned_tls_root = priv / f"tmp-{VALID_RUN_ID}"
            ledger.create_owned_private_dir_exclusive(
                owned_tls_root, private_root=priv, expected_uid=os.getuid(), marker=f"kodex-e2e40:dir:{VALID_RUN_ID}:private_tmp_dir"
            )
            with mock.patch("ssl.create_default_context", return_value=mock.MagicMock()):
                cli = rolling_cluster._StaticKubeApiClient(
                    kube_d, expected_api_server="https://127.0.0.1:6443", tls_work_root=owned_tls_root
                )
                self.assertEqual(cli._tls_dir.parent, owned_tls_root)
                self.assertTrue((cli._tls_dir / "ca.crt").is_file())
                tls_dir_path = cli._tls_dir
                cli.close()
                self.assertFalse(tls_dir_path.exists())

        # P1-15: Fail-closed multi-SSAR rejects HTTP error, `evaluationError`, unknown status, missing check, or allowed=True!
        good_ssar = [(name, 201, {"status": {"allowed": False}}) for name, _ in rolling_cluster.REQUIRED_FORBIDDEN_SSAR_CHECKS]
        self.assertEqual(rolling_cluster.verify_ssar_responses_restricted(good_ssar), [])
        good_h3_ssar = [(name, 201, {"status": {"allowed": False}}) for name, _ in rolling_cluster.REQUIRED_H3_FORBIDDEN_SSAR_CHECKS]
        self.assertEqual(
            rolling_cluster.verify_ssar_responses_restricted(good_h3_ssar, required_checks=rolling_cluster.REQUIRED_H3_FORBIDDEN_SSAR_CHECKS),
            [],
        )
        bad_ssar_eval_err = list(good_ssar)
        bad_ssar_eval_err[0] = (bad_ssar_eval_err[0][0], 201, {"status": {"allowed": False, "evaluationError": "webhook timeout"}})
        self.assertIn(
            f"ssar_check_evaluation_error:{bad_ssar_eval_err[0][0]}",
            rolling_cluster.verify_ssar_responses_restricted(bad_ssar_eval_err),
        )
        bad_ssar_http = list(good_ssar)
        bad_ssar_http[0] = (bad_ssar_http[0][0], 500, {})
        self.assertIn(f"ssar_check_http_failed:{bad_ssar_http[0][0]}", rolling_cluster.verify_ssar_responses_restricted(bad_ssar_http))
        bad_ssar_unknown = list(good_ssar)
        bad_ssar_unknown[1] = (bad_ssar_unknown[1][0], 200, {"status": {}})
        self.assertIn(f"ssar_check_unknown_status:{bad_ssar_unknown[1][0]}", rolling_cluster.verify_ssar_responses_restricted(bad_ssar_unknown))
        bad_ssar_allowed = list(good_ssar)
        bad_ssar_allowed[2] = (bad_ssar_allowed[2][0], 201, {"status": {"allowed": True}})
        self.assertIn(f"ssar_overprivileged_allowed:{bad_ssar_allowed[2][0]}", rolling_cluster.verify_ssar_responses_restricted(bad_ssar_allowed))

        doc = _make_valid_kubeconfig("https://127.0.0.1:6443", ca_pem)
        self.assertEqual(
            rolling_cluster.validate_static_kubeconfig_doc(
                doc, expected_api_server="https://127.0.0.1:6443", expected_ca_sha256=ca_sha, expected_kube_user="kodex-smoke-2b-sa"
            ),
            [],
        )
        bad_user_doc = _make_valid_kubeconfig("https://127.0.0.1:6443", ca_pem, user_name="cluster-admin")
        self.assertIn(
            "kubeconfig_user_identity_mismatch",
            rolling_cluster.validate_static_kubeconfig_doc(
                bad_user_doc,
                expected_api_server="https://127.0.0.1:6443",
                expected_ca_sha256=ca_sha,
                expected_kube_user="kodex-smoke-2b-sa",
            ),
        )

        # HU39 exact CLI argv has ZERO invented flags!
        argv = rolling_cluster.build_h3_cli_argv(
            h3_executor_path=Path("/opt/kodex-ops/kodex-deploy"),
            subcommand="execute-unit",
            host_policy_path=Path("/etc/kodex-smoke/hp.json"),
            operation_id="smoke-1234",
            plan_sha256=VALID_SHA_A,
        )
        self.assertEqual(
            argv,
            [
                "/opt/kodex-ops/kodex-deploy",
                "execute-unit",
                "--mode",
                "rehearsal",
                "--host-policy",
                "/etc/kodex-smoke/hp.json",
                "--operation-id",
                "smoke-1234",
                "--plan-sha256",
                VALID_SHA_A,
            ],
        )

        good_pf = {
            "ok": True,
            "mode": "rehearsal",
            "plan": {
                "namespace": rolling_cluster.namespace_for_run(VALID_RUN_ID),
                "sourceVersion": "0.23.9",
                "targetVersion": "0.23.10",
                "sourceImageDigest": f"sha256:{VALID_SHA_A}",
                "targetImageDigest": f"sha256:{VALID_SHA_B}",
                "clusterAnchorUid": "kube-sys-uid-1",
                "sourceArchiveSha256": VALID_SHA_C,
                "quotaMaxPods": 12,
                "quotaMaxMemoryMib": 2048,
                "h3KubeUser": "kodex-smoke-2b-h3-ns-sa",
                "bridgeDeadlineBindingSupported": True,
                "bridgeDeadlineHandoffMode": "step10_window_handoff",
                "baselineWorkloadBootstrapSupported": True,
            },
        }
        self.assertEqual(
            rolling_cluster.verify_h3_preflight_binding(
                good_pf,
                expected_namespace=rolling_cluster.namespace_for_run(VALID_RUN_ID),
                expected_source_version="0.23.9",
                expected_target_version="0.23.10",
                expected_source_digest=f"sha256:{VALID_SHA_A}",
                expected_target_digest=f"sha256:{VALID_SHA_B}",
                expected_cluster_anchor_uid="kube-sys-uid-1",
                expected_source_archive_sha256=VALID_SHA_C,
                approved_quota_max_pods=12,
                approved_quota_max_memory_mib=2048,
                expected_h3_kube_user="kodex-smoke-2b-h3-ns-sa",
            ),
            [],
        )
        bad_pf = json.loads(json.dumps(good_pf))
        bad_pf["plan"]["namespace"] = "kodex"
        self.assertIn(
            "h3_preflight_namespace_mismatch",
            rolling_cluster.verify_h3_preflight_binding(
                bad_pf,
                expected_namespace=rolling_cluster.namespace_for_run(VALID_RUN_ID),
                expected_source_version="0.23.9",
                expected_target_version="0.23.10",
                expected_source_digest=f"sha256:{VALID_SHA_A}",
                expected_target_digest=f"sha256:{VALID_SHA_B}",
            ),
        )
        over_quota_pf = json.loads(json.dumps(good_pf))
        over_quota_pf["plan"]["quotaMaxPods"] = 99
        self.assertIn(
            "h3_preflight_quota_pods_mismatch",
            rolling_cluster.verify_h3_preflight_binding(
                over_quota_pf,
                expected_namespace=rolling_cluster.namespace_for_run(VALID_RUN_ID),
                expected_source_version="0.23.9",
                expected_target_version="0.23.10",
                expected_source_digest=f"sha256:{VALID_SHA_A}",
                expected_target_digest=f"sha256:{VALID_SHA_B}",
                approved_quota_max_pods=12,
            ),
        )

    def test_2b_slot_classification_13_step_probe_and_uid_delete_preconditions(self) -> None:
        # P1-16: `baseline` phase expects `"source"` (NOT 426!).
        self.assertEqual(
            rolling_cluster.classify_edge_response_slot(
                phase="baseline",
                protocol_header="0.23.9",
                status_code=200,
                response_headers={},
                response_body={"business_protocol": "0.23.9"},
                source_version="0.23.9",
                target_version="0.23.10",
                now_epoch_utc=1000,
                bridge_deadline_epoch=1020,
            ),
            ("source", "source"),
        )

        # P1-16: Probe planner ACTUALLY schedules S-slot, T-slot, headerless `/agent/v1/connect`, & `/api/*` 426!
        dual_pre = rolling_cluster.plan_edge_probe_requests(
            "dual-route", source_version="0.23.9", target_version="0.23.10", now_epoch_utc=1000, bridge_deadline_epoch=1020
        )
        self.assertIn(("/healthz", "0.23.9"), dual_pre)
        self.assertIn(("/healthz", "0.23.10"), dual_pre)
        self.assertIn(("/agent/v1/connect", None), dual_pre)
        dual_post = rolling_cluster.plan_edge_probe_requests(
            "dual-route", source_version="0.23.9", target_version="0.23.10", now_epoch_utc=1025, bridge_deadline_epoch=1020
        )
        self.assertIn(("/api/v1/protocol-probe", "0.23.9"), dual_post)
        a_only_reqs = rolling_cluster.plan_edge_probe_requests(
            "a-only", source_version="0.23.9", target_version="0.23.10", now_epoch_utc=1030, bridge_deadline_epoch=1020
        )
        self.assertIn(("/api/v1/protocol-probe", "0.23.9"), a_only_reqs)
        self.assertIn(("/healthz", "0.23.10"), a_only_reqs)

        obs_pre, exp_pre = rolling_cluster.classify_edge_response_slot(
            phase="dual-route",
            protocol_header="0.23.9",
            status_code=200,
            response_headers={"X-Kodex-L7-Slot": "source"},
            response_body={"business_protocol": "0.23.9"},
            source_version="0.23.9",
            target_version="0.23.10",
            now_epoch_utc=1000,
            bridge_deadline_epoch=1020,
        )
        self.assertEqual((obs_pre, exp_pre), ("source", "source"))

        obs_post, exp_post = rolling_cluster.classify_edge_response_slot(
            phase="dual-route",
            protocol_header="0.23.9",
            status_code=426,
            response_headers={},
            response_body=None,
            source_version="0.23.9",
            target_version="0.23.10",
            now_epoch_utc=1025,
            bridge_deadline_epoch=1020,
            path="/api/v1/protocol-probe",
        )
        self.assertEqual((obs_post, exp_post), ("426", "426"))

        # P1-16: RFC 6455 WebSocket Upgrade response verifier!
        ws_key = "dGhlIHNhbXBsZSBub25jZQ=="
        ws_accept = rolling_cluster.compute_websocket_accept(ws_key)
        self.assertEqual(ws_accept, "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=")
        raw_101 = (
            f"HTTP/1.1 101 Switching Protocols\r\n"
            f"Upgrade: websocket\r\n"
            f"Connection: Upgrade\r\n"
            f"Sec-WebSocket-Accept: {ws_accept}\r\n"
            f"X-Kodex-Protocol: 0.23.9\r\n\r\n"
        ).encode("ascii")
        st_ws, hdrs_ws, ok_ws, err_ws = rolling_cluster.parse_websocket_handshake_response(raw_101, expected_sec_key=ws_key)
        self.assertEqual((st_ws, ok_ws, err_ws), (101, True, None))
        self.assertEqual(hdrs_ws.get("x-kodex-protocol"), "0.23.9")
        self.assertEqual(
            rolling_cluster.parse_websocket_handshake_response(b"HTTP/1.1 400 Bad Request\r\n\r\n", expected_sec_key=ws_key)[2],
            False,
        )
        bad_acc = raw_101.replace(ws_accept.encode("ascii"), b"WRONGACCEPT==")
        self.assertEqual(rolling_cluster.parse_websocket_handshake_response(bad_acc, expected_sec_key=ws_key)[3], "ws_accept_key_mismatch")

        # P1-16: Baseline workload readiness inside newly created namespace!
        ns = rolling_cluster.namespace_for_run(VALID_RUN_ID)
        src_dig = f"sha256:{VALID_SHA_A}"
        def _ready_pod(name: str, role: str, img: str) -> dict[str, Any]:
            return {
                "metadata": {"name": name, "namespace": ns, "labels": {"kodex.stream29.github.io/role": role}},
                "status": {
                    "phase": "Running",
                    "conditions": [{"type": "Ready", "status": "True"}],
                    "containerStatuses": [{"imageID": f"registry.local/kodex@{img}"}],
                },
            }
        good_pods = {
            "items": [
                _ready_pod("api-1", "api", src_dig),
                _ready_pod("api-2", "api", src_dig),
                _ready_pod("worker-1", "worker", src_dig),
                _ready_pod("l7-1", "l7", "sha256:0" + "1" * 63),
                _ready_pod("pg-1", "postgres", "sha256:0" + "2" * 63),
                _ready_pod("redis-1", "redis", "sha256:0" + "3" * 63),
            ]
        }
        self.assertEqual(
            rolling_cluster.verify_namespace_baseline_workloads_ready(good_pods, expected_namespace=ns, expected_source_image_digest=src_dig),
            [],
        )
        self.assertIn(
            "2b_baseline_namespace_has_no_pods",
            rolling_cluster.verify_namespace_baseline_workloads_ready({"items": []}, expected_namespace=ns, expected_source_image_digest=src_dig),
        )
        self.assertIn(
            "2b_baseline_missing_a2s_api_pods",
            rolling_cluster.verify_namespace_baseline_workloads_ready(
                {"items": good_pods["items"][1:]}, expected_namespace=ns, expected_source_image_digest=src_dig
            ),
        )

        # P1-16: 13 `/healthz`-only samples (even with valid round_ids & clocks!) MUST FAIL (closes Section III item 8!).
        incomplete_13_healthz_only = [
            rolling_cluster.EdgeProbeSample(
                phase=step,
                monotonic_s=float(idx) * 0.8,
                completed_monotonic_s=float(idx) * 0.8 + 0.05,
                path="/healthz",
                protocol_header="0.23.10" if step in ("dual-route", "a-only", "retire", "serving") else "0.23.9",
                status_code=200,
                slot_observed="target" if step in ("dual-route", "a-only", "retire", "serving") else "source",
                expected_slot="target" if step in ("dual-route", "a-only", "retire", "serving") else "source",
                utc_epoch=1000 + int(round(float(idx) * 0.8)),
                round_id=idx,
            )
            for idx, step in enumerate(rolling_cluster.THIRTEEN_ROLLING_STEPS, start=1)
        ]
        ok_inc, inc_errs = rolling_cluster.evaluate_edge_probe_samples(
            incomplete_13_healthz_only, source_version="0.23.9", target_version="0.23.10", bridge_deadline_epoch=1020
        )
        self.assertFalse(ok_inc)
        self.assertIn("round_incomplete_matrix:dual-route:pre", inc_errs)
        self.assertIn("round_incomplete_matrix:a-only", inc_errs)

        # Complete per-round 13-step matrix with strictly monotonic round_ids, consistent UTC/monotonic clock, and request-bound WS evidence PASSES!
        base_utc = 1_700_001_000
        dl_epoch = base_utc + 9
        good_samples: list[rolling_cluster.EdgeProbeSample] = []
        t_cur = 1.0
        rid = 0
        for step in rolling_cluster.THIRTEEN_ROLLING_STEPS:
            if step in ("arm", "worker", "reset", "guard", "bridge", "b-only", "shrink", "api", "grow"):
                rid += 1
                u = base_utc + int(t_cur)
                good_samples.append(
                    rolling_cluster.EdgeProbeSample(
                        phase=step, monotonic_s=t_cur, completed_monotonic_s=t_cur + 0.05,
                        path="/healthz", protocol_header="0.23.9",
                        status_code=200, slot_observed="source", expected_slot="source",
                        utc_epoch=u, round_id=rid,
                    )
                )
                t_cur += 0.8
            elif step == "dual-route":
                # Pre-deadline complete round (u = base_utc + 8 < dl_epoch = base_utc + 9)
                rid += 1
                u_pre = base_utc + int(t_cur)
                good_samples.extend([
                    rolling_cluster.EdgeProbeSample(
                        phase="dual-route", monotonic_s=t_cur, completed_monotonic_s=t_cur + 0.05,
                        path="/healthz", protocol_header="0.23.9",
                        status_code=200, slot_observed="source", expected_slot="source",
                        utc_epoch=u_pre, round_id=rid,
                    ),
                    rolling_cluster.EdgeProbeSample(
                        phase="dual-route", monotonic_s=t_cur + 0.1, completed_monotonic_s=t_cur + 0.15,
                        path="/healthz", protocol_header="0.23.10",
                        status_code=200, slot_observed="target", expected_slot="target",
                        utc_epoch=u_pre, round_id=rid,
                    ),
                    rolling_cluster.EdgeProbeSample(
                        phase="dual-route", monotonic_s=t_cur + 0.2, completed_monotonic_s=t_cur + 0.25,
                        path="/agent/v1/connect", protocol_header=None,
                        status_code=101, slot_observed="source", expected_slot="source",
                        utc_epoch=u_pre, is_websocket=True, ws_accept_verified=True,
                        round_id=rid, ws_request_id=f"ws-req-{rid}", ws_upstream_slot_evidence="source",
                    ),
                ])
                t_cur += 0.8
                # Post-deadline complete round (u = base_utc + 9 >= dl_epoch = base_utc + 9)
                rid += 1
                u_post = base_utc + int(t_cur)
                good_samples.extend([
                    rolling_cluster.EdgeProbeSample(
                        phase="dual-route", monotonic_s=t_cur, completed_monotonic_s=t_cur + 0.05,
                        path="/api/v1/protocol-probe", protocol_header="0.23.9",
                        status_code=426, slot_observed="426", expected_slot="426",
                        utc_epoch=u_post, round_id=rid,
                    ),
                    rolling_cluster.EdgeProbeSample(
                        phase="dual-route", monotonic_s=t_cur + 0.1, completed_monotonic_s=t_cur + 0.15,
                        path="/healthz", protocol_header="0.23.10",
                        status_code=200, slot_observed="target", expected_slot="target",
                        utc_epoch=u_post, round_id=rid,
                    ),
                    rolling_cluster.EdgeProbeSample(
                        phase="dual-route", monotonic_s=t_cur + 0.2, completed_monotonic_s=t_cur + 0.25,
                        path="/agent/v1/connect", protocol_header=None,
                        status_code=101, slot_observed="target", expected_slot="target",
                        utc_epoch=u_post, is_websocket=True, ws_accept_verified=True,
                        round_id=rid, ws_request_id=f"ws-req-{rid}", ws_upstream_slot_evidence="target",
                    ),
                ])
                t_cur += 0.8
            else:
                rid += 1
                u_after = base_utc + int(t_cur)
                good_samples.extend([
                    rolling_cluster.EdgeProbeSample(
                        phase=step, monotonic_s=t_cur, completed_monotonic_s=t_cur + 0.05,
                        path="/healthz", protocol_header="0.23.10",
                        status_code=200, slot_observed="target", expected_slot="target",
                        utc_epoch=u_after, round_id=rid,
                    ),
                    rolling_cluster.EdgeProbeSample(
                        phase=step, monotonic_s=t_cur + 0.1, completed_monotonic_s=t_cur + 0.15,
                        path="/api/v1/protocol-probe", protocol_header="0.23.9",
                        status_code=426, slot_observed="426", expected_slot="426",
                        utc_epoch=u_after, round_id=rid,
                    ),
                ])
                t_cur += 0.8

        ok_good, good_errs = rolling_cluster.evaluate_edge_probe_samples(
            good_samples, source_version="0.23.9", target_version="0.23.10", bridge_deadline_epoch=dl_epoch
        )
        self.assertTrue(ok_good, good_errs)

        # Ordinary HTTP GET 200 on `/agent/v1/connect` MUST fail!
        bad_ws_get = list(good_samples)
        ws_idx = next(i for i, s in enumerate(bad_ws_get) if s.path == "/agent/v1/connect")
        bad_ws_get[ws_idx] = rolling_cluster.EdgeProbeSample(
            **{**bad_ws_get[ws_idx].__dict__, "status_code": 200, "is_websocket": False, "ws_accept_verified": False}
        )
        ok_ws_bad, errs_ws_bad = rolling_cluster.evaluate_edge_probe_samples(
            bad_ws_get, source_version="0.23.9", target_version="0.23.10", bridge_deadline_epoch=dl_epoch
        )
        self.assertFalse(ok_ws_bad)
        self.assertIn("probe_ws_handshake_unverified:dual-route", errs_ws_bad)

        # Restored regression assertions: 5xx, retried, >1.0s gap, out-of-order!
        bad_5xx = list(good_samples)
        bad_5xx[3] = rolling_cluster.EdgeProbeSample(**{**bad_5xx[3].__dict__, "status_code": 503})
        ok_5xx, errs_5xx = rolling_cluster.evaluate_edge_probe_samples(
            bad_5xx, source_version="0.23.9", target_version="0.23.10", bridge_deadline_epoch=dl_epoch
        )
        self.assertFalse(ok_5xx)
        self.assertIn("probe_5xx_forbidden:guard", errs_5xx)

        bad_retry = list(good_samples)
        bad_retry[4] = rolling_cluster.EdgeProbeSample(**{**bad_retry[4].__dict__, "retried": True})
        ok_rt, errs_rt = rolling_cluster.evaluate_edge_probe_samples(
            bad_retry, source_version="0.23.9", target_version="0.23.10", bridge_deadline_epoch=dl_epoch
        )
        self.assertFalse(ok_rt)
        self.assertIn("probe_retry_forbidden:bridge", errs_rt)

        bad_gap = list(good_samples)
        bad_gap[5] = rolling_cluster.EdgeProbeSample(
            **{
                **bad_gap[5].__dict__,
                "monotonic_s": bad_gap[4].monotonic_s + 1.5,
                "completed_monotonic_s": bad_gap[4].monotonic_s + 1.55,
                "utc_epoch": (bad_gap[4].utc_epoch or base_utc) + 2,
            }
        )
        ok_gap, errs_gap = rolling_cluster.evaluate_edge_probe_samples(
            bad_gap, source_version="0.23.9", target_version="0.23.10", bridge_deadline_epoch=dl_epoch
        )
        self.assertFalse(ok_gap)
        self.assertIn("probe_gap_exceeded:b-only", errs_gap)

        bad_order = list(good_samples)
        bad_order[2], bad_order[3] = (
            rolling_cluster.EdgeProbeSample(
                **{
                    **bad_order[3].__dict__,
                    "monotonic_s": bad_order[2].monotonic_s,
                    "completed_monotonic_s": bad_order[2].completed_monotonic_s,
                    "utc_epoch": bad_order[2].utc_epoch,
                    "round_id": bad_order[2].round_id,
                }
            ),
            rolling_cluster.EdgeProbeSample(
                **{
                    **bad_order[2].__dict__,
                    "monotonic_s": bad_order[3].monotonic_s,
                    "completed_monotonic_s": bad_order[3].completed_monotonic_s,
                    "utc_epoch": bad_order[3].utc_epoch,
                    "round_id": bad_order[3].round_id,
                }
            ),
        )
        ok_ord, errs_ord = rolling_cluster.evaluate_edge_probe_samples(
            bad_order, source_version="0.23.9", target_version="0.23.10", bridge_deadline_epoch=dl_epoch
        )
        self.assertFalse(ok_ord)
        self.assertIn("probe_phase_order_regressed:reset", errs_ord)

        # P1-16: H3 final result verifier requires ok=True, terminal success, operation_id, plan_sha256, namespace & deadline!
        good_final = {
            "ok": True,
            "status": "upgraded",
            "operation_id": "smoke-1234",
            "plan_sha256": VALID_SHA_A,
            "namespace": ns,
            "bridge_deadline_epoch": dl_epoch,
        }
        self.assertEqual(
            rolling_cluster.verify_h3_final_result(
                good_final, expected_operation_id="smoke-1234", expected_plan_sha256=VALID_SHA_A, expected_namespace=ns, expected_bridge_deadline_epoch=dl_epoch
            ),
            [],
        )
        self.assertIn(
            "2b_h3_final_result_not_terminal_success",
            rolling_cluster.verify_h3_final_result(
                dict(good_final, status="in_progress"), expected_operation_id="smoke-1234", expected_plan_sha256=VALID_SHA_A, expected_namespace=ns, expected_bridge_deadline_epoch=dl_epoch
            ),
        )

        fake_ok_samples = [
            rolling_cluster.EdgeProbeSample(
                phase=step,
                monotonic_s=float(idx),
                path="/healthz",
                protocol_header="0.23.10",
                status_code=200,
                slot_observed="ok",
                expected_slot="ok",
            )
            for idx, step in enumerate(rolling_cluster.THIRTEEN_ROLLING_STEPS, start=1)
        ]
        ok_fake, fake_errs = rolling_cluster.evaluate_edge_probe_samples(fake_ok_samples)
        self.assertFalse(ok_fake)
        self.assertIn("probe_invalid_slot:arm", fake_errs)

        init_samples = [
            rolling_cluster.EdgeProbeSample(
                phase="init",
                monotonic_s=1.0,
                path="/healthz",
                protocol_header="0.23.9",
                status_code=200,
                slot_observed="source",
                expected_slot="source",
            )
        ]
        ok_init, init_errs = rolling_cluster.evaluate_edge_probe_samples(init_samples)
        self.assertFalse(ok_init)
        self.assertIn("phase_missing_probe_evidence:arm", init_errs)
        self.assertIn("phase_missing_probe_evidence:dual-route", init_errs)

        ns = rolling_cluster.namespace_for_run(VALID_RUN_ID)
        marker = f"kodex-e2e40:k8s:{VALID_RUN_ID}"
        del_path, del_body = rolling_cluster.build_namespace_delete_request(
            namespace=ns,
            run_id=VALID_RUN_ID,
            expected_uid="ns-uid-1234",
            observed_uid="ns-uid-1234",
            observed_run_label=VALID_RUN_ID,
            expected_marker=marker,
            observed_marker=marker,
        )
        self.assertEqual(del_path, f"/api/v1/namespaces/{ns}")
        self.assertEqual(del_body["preconditions"]["uid"], "ns-uid-1234")

        with self.assertRaisesRegex(rolling_cluster.RollingClusterError, "namespace_delete_refused:uid_mismatch"):
            rolling_cluster.build_namespace_delete_request(
                namespace=ns,
                run_id=VALID_RUN_ID,
                expected_uid="ns-uid-1234",
                observed_uid="ns-uid-OTHER",
                observed_run_label=VALID_RUN_ID,
                expected_marker=marker,
                observed_marker=marker,
            )

        # P1-16: delete_verified_namespace_by_uid refuses non-derived name & anchor UID mismatch BEFORE trusting 404!
        rc_dummy = config.RollingClusterConfigSpec(
            explicit_approved=True,
            approval_id="a",
            approved_operator="u",
            approval_expires_utc="2028-01-01T00:00:00Z",
            approval_one_time_nonce="n",
            approval_material_sha256=VALID_SHA_A,
            approved_quota_max_pods=10,
            approved_quota_max_memory_mib=1024,
            kubeconfig_path=Path("/etc/kodex-smoke/kc.yaml"),
            kubeconfig_sha256=VALID_SHA_B,
            expected_api_server="https://127.0.0.1:6443",
            expected_ca_sha256=VALID_SHA_C,
            expected_kube_user="sa",
            expected_cluster_anchor_uid="anchor-1",
            namespace_prefix="kodex-smoke-",
            h3_executor_path=Path("/opt/h3"),
            h3_executor_sha256=VALID_SHA_D,
            h3_host_policy_path=Path("/etc/kodex-smoke/hp.json"),
            h3_plan_sha256=VALID_SHA_A,
            source_version="0.23.9",
            source_runtime="frozen-aot",
            source_image_digest=f"sha256:{VALID_SHA_A}",
            source_archive_sha256=VALID_SHA_C,
            target_version="0.23.10",
            target_runtime="jvm",
            target_image_digest=f"sha256:{VALID_SHA_B}",
            trusted_edge_url="https://127.0.0.1:8443",
            edge_ca_cert_path=Path("/etc/kodex-smoke/ca.pem"),
            edge_ca_cert_sha256=VALID_SHA_C,
            probe_interval_seconds=1.0,
            projection_upper_seconds=5.0,
            validate_upper_seconds=2.0,
            reload_upper_seconds=2.0,
            clock_skew_upper_seconds=2.0,
        )
        bad_anchor_ledger = ledger.RunLedger(
            run_id=VALID_RUN_ID,
            mode="2b",
            host_id="h1",
            owner_uid=1001,
            systemd_unit="kodex-e2e40-2b.service",
            resources=[
                ledger.ResourceEntry(
                    entry_id="k8s_smoke_namespace",
                    kind="k8s_namespace",
                    target_endpoint="https://127.0.0.1:6443",
                    name=ns,
                    intent="create",
                    ownership_marker=marker,
                    status="ACQUIRED",
                    oid_or_uid="ns-uid-1234",
                    extra_identity={"cluster_anchor_uid": "wrong-anchor"},
                )
            ],
        )
        ok_del, err_del = rolling_cluster.delete_verified_namespace_by_uid(
            rc_spec=rc_dummy, ledger=bad_anchor_ledger, timeout_seconds=10.0, tls_work_root=Path("/tmp")
        )
        self.assertFalse(ok_del)
        self.assertEqual(err_del, "recorded_cluster_anchor_uid_mismatch")

    def test_2b_l7_headers_and_cluster_residuals_single_fact_negatives(self) -> None:
        good_hdrs = {
            "X-Kodex-L7-Stage": "a-only",
            "X-Kodex-L7-Generation": "gen-2",
            "X-Kodex-L7-Source-Version": "0.23.9",
            "X-Kodex-L7-Target-Version": "0.23.10",
            "X-Kodex-L7-Bridge-Deadline": "0",
        }
        self.assertEqual(
            rolling_cluster.validate_l7_probe_headers(
                good_hdrs,
                expected_stage="a-only",
                expected_generation="gen-2",
                expected_source_version="0.23.9",
                expected_target_version="0.23.10",
                expected_deadline=0,
            ),
            [],
        )
        bad_hdrs = dict(good_hdrs, **{"X-Kodex-L7-Stage": "dual-route"})
        self.assertTrue(
            len(
                rolling_cluster.validate_l7_probe_headers(
                    bad_hdrs,
                    expected_stage="a-only",
                    expected_generation="gen-2",
                    expected_source_version="0.23.9",
                    expected_target_version="0.23.10",
                    expected_deadline=0,
                )
            )
            > 0
        )

        good_res = dict(
            old_a_pods=0,
            old_b_pods=0,
            old_w_pods=0,
            terminating_pods=0,
            residual_connections=0,
            target_a_readyz_ok=True,
            target_w_readyz_ok=True,
            observed_target_version="0.23.10",
            expected_target_version="0.23.10",
            endpoint_slice_ready_matches_target=True,
            same_pod_dual_get_verified=True,
            replicaset_uids_target_only=True,
            upstream_downstream_match=True,
        )
        self.assertEqual(rolling_cluster.validate_cluster_residual_zero(**good_res), [])
        for k, v, expected_err in (
            ("old_b_pods", 1, "old_b_pods_nonzero"),
            ("target_w_readyz_ok", False, "target_worker_readyz_not_green"),
            ("endpoint_slice_ready_matches_target", False, "residual_endpoint_slice_not_target_only"),
            ("same_pod_dual_get_verified", False, "residual_same_pod_dual_get_unverified"),
            ("replicaset_uids_target_only", False, "residual_old_replicaset_uids_present"),
            ("upstream_downstream_match", False, "residual_upstream_downstream_mismatch"),
        ):
            self.assertIn(expected_err, rolling_cluster.validate_cluster_residual_zero(**dict(good_res, **{k: v})))

    def test_r3_sql_stdin_bytes_zero_toctou_hard_deadlines_and_reclaim_tls_ledger(self) -> None:
        """Regression proof for P1-01 stdin bytes, P1-04 single absolute cleanup deadlines & P1-05 ledger TLS root."""
        with tempfile.TemporaryDirectory() as td:
            base = Path(td).resolve()
            priv = base / "slot"
            priv.mkdir(mode=0o700)
            pw = base / "pw"
            pw.write_text("pg-secret\n", encoding="utf-8")
            os.chmod(pw, 0o600)

            pg_spec = config.PostgresConfigSpec(
                host="127.0.0.1",
                port=5432,
                database="kodex_smoke_db",
                expected_system_identifier="7310000000000000001",
                expected_db_oid=16385,
                maint_user="kodex_smoke_maint",
                maint_password_file=pw,
                app_user="kodex_smoke_app",
                app_password_file=pw,
                ro_user="kodex_sql_ro",
                ro_password_file=pw,
            )
            stub_env = config.build_clean_env(
                None,
                home_dir=base,
                kodex_home=base,
                auth_config=base / "auth.yml",
                xdg_config=base,
                xdg_cache=base,
                xdg_data=base,
                tmp_dir=base,
                role="stub",
                allow_insecure_loopback=False,
            )
            fake_sup = mock.MagicMock()
            fake_sup.run_bounded.return_value = (0, "rmf38_expand_ok", "")
            pg_h = local_stack.PostgresHarness(
                pg_spec, psql_path=Path("/usr/bin/psql"), base_env=stub_env, cwd=base, supervisor=fake_sup
            )

            # 1. P1-01: `_run_sql_bytes_verified` feeds immutable verified bytes via `-f -` stdin (ZERO path re-open!).
            sql_bytes = (SAMPLES_DIR / "expand.sql").read_bytes()
            sql_sha = hashlib.sha256(sql_bytes).hexdigest()
            migration_smoke._run_sql_bytes_verified(
                pg_h,
                sample_name="expand.sql",
                sql_bytes=sql_bytes,
                expected_sha256=sql_sha,
                schema=local_stack.schema_name_for_run(VALID_RUN_ID),
                timeout_seconds=10.0,
            )
            passed_argv = fake_sup.run_bounded.call_args.args[0]
            passed_stdin = fake_sup.run_bounded.call_args.kwargs["stdin_bytes"]
            self.assertEqual(passed_argv[-2:], ["-f", "-"])
            self.assertEqual(passed_stdin, sql_bytes)
            with self.assertRaisesRegex(migration_smoke.MigrationError, "migration_sample_sha256_mismatch:expand.sql"):
                migration_smoke._run_sql_bytes_verified(
                    pg_h,
                    sample_name="expand.sql",
                    sql_bytes=sql_bytes + b"\n-- tamper",
                    expected_sha256=sql_sha,
                    schema=local_stack.schema_name_for_run(VALID_RUN_ID),
                    timeout_seconds=10.0,
                )

            # 2. P1-04: PG drop_verified_schema checks ONE absolute deadline between drop and post-drop verification!
            pg_entry = ledger.ResourceEntry(
                entry_id="pg_primary_schema",
                kind="pg_schema",
                target_endpoint=pg_h.endpoint_label,
                name=local_stack.schema_name_for_run(VALID_RUN_ID),
                intent="create_pg",
                ownership_marker=local_stack.schema_ownership_marker(VALID_RUN_ID, "h1"),
                status="ACQUIRED",
                oid_or_uid="42001",
                extra_identity={
                    "owner": "kodex_smoke_maint",
                    "db_oid": "16385",
                    "system_identifier": "7310000000000000001",
                },
            )
            lgr_pg = ledger.RunLedger(
                run_id=VALID_RUN_ID,
                mode="local",
                host_id="h1",
                owner_uid=os.getuid(),
                systemd_unit="kodex-e2e40-local.service",
                state="ACTIVE",
                executor_pid=os.getpid(),
                child_pgids=[],
                resources=[pg_entry],
            )
            # Clock is 100.0 before drop SQL (5s left against deadline 105.0), then jumps to 106.0 before verify SQL!
            clock_vals = iter([100.0, 106.0, 106.0])
            with mock.patch.object(local_stack.time, "monotonic", side_effect=lambda: next(clock_vals)):
                ok_pg, err_pg = pg_h.drop_verified_schema(lgr_pg, "pg_primary_schema", deadline_at=105.0)
            self.assertFalse(ok_pg)
            self.assertEqual(err_pg, "cleanup_deadline_exceeded")

            # 3. P1-04: 2B `delete_verified_namespace_by_uid` refuses immediately if `deadline_at` is already expired!
            rc_min = config.RollingClusterConfigSpec(
                explicit_approved=True,
                approval_id="a",
                approved_operator="u",
                approval_expires_utc="2028-01-01T00:00:00Z",
                approval_one_time_nonce="n",
                approval_material_sha256=VALID_SHA_A,
                approved_quota_max_pods=10,
                approved_quota_max_memory_mib=1024,
                kubeconfig_path=base / "kc.yaml",
                kubeconfig_sha256=VALID_SHA_B,
                expected_api_server="https://127.0.0.1:6443",
                expected_ca_sha256=VALID_SHA_C,
                expected_kube_user="sa",
                expected_cluster_anchor_uid="anchor-1",
                namespace_prefix="kodex-smoke-",
                h3_executor_path=base / "h3",
                h3_executor_sha256=VALID_SHA_D,
                h3_host_policy_path=base / "hp.json",
                h3_plan_sha256=VALID_SHA_A,
                source_version="0.23.9",
                source_runtime="frozen-aot",
                source_image_digest=f"sha256:{VALID_SHA_A}",
                source_archive_sha256=VALID_SHA_C,
                target_version="0.23.10",
                target_runtime="jvm",
                target_image_digest=f"sha256:{VALID_SHA_B}",
                trusted_edge_url="https://127.0.0.1:8443",
                edge_ca_cert_path=base / "ca.pem",
                edge_ca_cert_sha256=VALID_SHA_C,
                probe_interval_seconds=1.0,
                projection_upper_seconds=5.0,
                validate_upper_seconds=2.0,
                reload_upper_seconds=2.0,
                clock_skew_upper_seconds=2.0,
                h3_host_policy_sha256=VALID_SHA_C,
                h3_kubeconfig_path=base / "h3-kc.yaml",
                h3_kubeconfig_sha256=VALID_SHA_A,
                expected_h3_kube_user="h3-sa",
                edge_ws_bearer_token_file=pw,
            )
            ok_dl, err_dl = rolling_cluster.delete_verified_namespace_by_uid(
                rc_spec=rc_min, ledger=lgr_pg, entry_id="pg_primary_schema", deadline_at=time.monotonic() - 1.0
            )
            self.assertFalse(ok_dl)
            self.assertEqual(err_dl, "cleanup_deadline_exceeded")

            # 4. P1-05: `run._ensure_ledger_owned_tls_root` creates & registers ledger-owned `reclaim-tls-<r>` with `.e2e40-owner`!
            store = ledger.LedgerStore(priv / "active-ledger.json")
            lgr_2b = ledger.RunLedger(
                run_id=VALID_RUN_ID,
                mode="2b",
                host_id="h1",
                owner_uid=os.getuid(),
                systemd_unit="kodex-e2e40-2b.service",
                state="ACTIVE",
                executor_pid=os.getpid(),
                child_pgids=[],
                resources=[],
            )
            store.save_atomic(lgr_2b)
            cfg_stub = config.SmokeConfig(
                config_path=Path("/etc/kodex-smoke/2b.json"),
                config_sha256=VALID_SHA_A,
                allowed_hostnames=("h1",),
                allowed_machine_ids=("m1",),
                allowed_user="kodex-smoke",
                allowed_uid=os.getuid(),
                private_root=priv,
                require_linux_amd64=False,
                systemd_unit_prefix="kodex-e2e40-",
                network_isolation=None,
                budgets={"2b": config.BudgetSpec(120, 180, 90)},
                java_tool=None,
                psql_tool=None,
                sh_tool=None,
                systemd_run_tool=None,
                systemctl_tool=None,
                target_jar=None,
                target_native_cli=None,
                postgres=None,
                redis=None,
                migration=None,
                static_gate=None,
                rolling_cluster=rc_min,
            )
            tls_root = run._ensure_ledger_owned_tls_root(cfg_stub, lgr_2b, store)
            self.assertNotEqual(tls_root, priv)
            self.assertEqual(tls_root, priv / f"reclaim-tls-{VALID_RUN_ID}")
            self.assertTrue((tls_root / ".e2e40-owner").is_file())
            reloaded = store.load()
            tls_entry = reloaded.get_resource("reclaim_tls_dir")
            self.assertEqual(tls_entry.status, "ACQUIRED")
            self.assertEqual(tls_entry.name, str(tls_root))

    def test_r4_p1_04_redis_no_unlink_after_identity_timeout_bounded_kill_and_shared_execstoppost_budget(self) -> None:
        """Closes P1-04: zero UNLINK after INFO/ACL WHOAMI exhausts deadline, bounded socket/kill timeout, & shared ExecStopPost budget."""
        # 1. Redis counterexample: deadline expires DURING mid-cleanup `ACL WHOAMI` -> ZERO `UNLINK` emitted!
        now_box = [100.0]
        abs_deadline = 102.0
        owned_fams = local_stack.expected_redis_families(VALID_RUN_ID)

        class _FakeClockRedisClient:
            def __init__(self) -> None:
                self.unlink_calls: list[tuple[bytes, ...]] = []
                self.socket_timeouts: list[float] = []
                self._whoami_count = 0

            def set_socket_timeout(self, timeout_s: float) -> None:
                self.socket_timeouts.append(timeout_s)

            def info(self, section: str) -> dict[bytes, Any]:
                if section == "server":
                    return {b"run_id": b"redis-run-1"}
                return {}

            def execute_command(self, *args: Any) -> Any:
                if args == ("ACL", "WHOAMI"):
                    self._whoami_count += 1
                    if self._whoami_count >= 2:
                        # Simulate `ACL WHOAMI` consuming the remainder of cleanup budget BEFORE `UNLINK`!
                        now_box[0] = abs_deadline + 0.25
                    return b"kodex_smoke_redis"
                return 0

            def scan(self, *, cursor: int = 0, count: int = 200) -> tuple[int, list[bytes]]:
                return 0, [owned_fams[0] + b":turn:1"]

            def unlink(self, *keys: bytes) -> int:
                self.unlink_calls.append(tuple(keys))
                return len(keys)

            def close(self) -> None:
                pass

        fake_client = _FakeClockRedisClient()
        r_spec = config.RedisConfigSpec(
            uri="redis://127.0.0.1:6379/0",
            expected_run_id="redis-run-1",
            acl_user="kodex_smoke_redis",
            password_file=None,
        )
        rh = local_stack.RedisHarness(r_spec)
        rh._client = fake_client
        lgr_r = ledger.RunLedger(
            run_id=VALID_RUN_ID,
            mode="local",
            host_id="h1",
            owner_uid=os.getuid(),
            systemd_unit="kodex-e2e40-local.service",
            state="ACTIVE",
            executor_pid=os.getpid(),
            child_pgids=[],
            resources=[
                ledger.ResourceEntry(
                    entry_id="redis_owned_families",
                    kind="redis_family",
                    target_endpoint=r_spec.uri,
                    name=",".join(f.decode("ascii") for f in owned_fams),
                    intent="redis",
                    ownership_marker=f"kodex-e2e40:redis:{VALID_RUN_ID}",
                    status="ACQUIRED",
                    oid_or_uid="redis-run-1",
                    extra_identity={"run_id": "redis-run-1", "acl_user": "kodex_smoke_redis"},
                )
            ],
        )
        with mock.patch.object(local_stack.time, "monotonic", side_effect=lambda: now_box[0]):
            ok_r, reason_r = rh.cleanup_and_verify_empty(lgr_r, deadline_at=abs_deadline)
        self.assertFalse(ok_r)
        self.assertEqual(reason_r, "cleanup_deadline_exceeded")
        self.assertEqual(fake_client.unlink_calls, [], "ZERO UNLINK may be issued once cleanup deadline expires!")
        self.assertTrue(fake_client.socket_timeouts)
        self.assertTrue(all(0.05 <= t <= 2.0 for t in fake_client.socket_timeouts))

        # 2. Subprocess timeout reaping strictly stays inside `deadline_at` (ZERO +5s extra wait even on SIGTERM-ignoring child!).
        sup = ledger.ProcessSupervisor()
        with tempfile.TemporaryDirectory() as td:
            base = Path(td).resolve()
            t0 = time.monotonic()
            with self.assertRaises(ledger.DeadlineExceededError):
                sup.run_bounded(
                    [sys.executable, "-c", "import signal, time; signal.signal(signal.SIGTERM, signal.SIG_IGN); time.sleep(30)"],
                    env={"PATH": os.environ.get("PATH", "/usr/bin:/bin")},
                    cwd=base,
                    timeout_seconds=0.45,
                    deadline_at=t0 + 0.45,
                )
            elapsed = time.monotonic() - t0
            self.assertLess(elapsed, 1.2, f"Timeout reaping exceeded bounded deadline: {elapsed:.3f}s")
            self.assertEqual(sup.live_children_count(), 0)

        # 3. Same-run ExecStopPost shares original run's cleanup budget from ledger (NEVER restarts a fresh 90s budget!).
        with tempfile.TemporaryDirectory() as td:
            priv = Path(td).resolve() / "slot"
            priv.mkdir(mode=0o700)
            store = ledger.LedgerStore(priv / "active-ledger.json")
            lgr_s = ledger.RunLedger(
                run_id=VALID_RUN_ID,
                mode="local",
                host_id="h1",
                owner_uid=os.getuid(),
                systemd_unit="kodex-e2e40-local.service",
                state="ACTIVE",
                executor_pid=os.getpid(),
                child_pgids=[],
                cleanup_deadline_epoch_utc=2_000_000_010.0,
                cleanup_budget_exhausted=False,
                resources=[
                    ledger.ResourceEntry(
                        entry_id="pg_primary_schema",
                        kind="pg_schema",
                        target_endpoint="pg://127.0.0.1:5432/db",
                        name=local_stack.schema_name_for_run(VALID_RUN_ID),
                        intent="create",
                        ownership_marker=local_stack.schema_ownership_marker(VALID_RUN_ID, "h1"),
                        status="ACQUIRED",
                        oid_or_uid="42001",
                    )
                ],
            )
            store.save_atomic(lgr_s)

            # First: normal teardown exhausts cleanup budget (persists cleanup_budget_exhausted=True).
            reclaim_calls_1: list[str] = []
            ret1, errs1 = ledger.reconcile_unsettled_ledger(
                store,
                lambda _l, e: (reclaim_calls_1.append(e.entry_id) or (False, "cleanup_deadline_exceeded")),
                expected_run_id=VALID_RUN_ID,
                verify_writers_stopped=lambda _l: (True, "writers_verified_stopped"),
                cleanup_deadline_fn=lambda: 0.0,
                now_epoch_utc_fn=lambda: 2_000_000_005.0,
            )
            self.assertFalse(ret1)
            self.assertEqual(errs1, ["cleanup_deadline_exceeded"])
            self.assertEqual(reclaim_calls_1, [])
            self.assertTrue(store.load().cleanup_budget_exhausted)

            # Second: same-run ExecStopPost wakes up with a fresh local 90s clock -> MUST STILL refuse with ZERO reclaim calls!
            reclaim_calls_2: list[str] = []
            ret2, errs2 = ledger.reconcile_unsettled_ledger(
                store,
                lambda _l, e: (reclaim_calls_2.append(e.entry_id) or (True, "ok")),
                expected_run_id=VALID_RUN_ID,
                verify_writers_stopped=lambda _l: (True, "writers_verified_stopped"),
                cleanup_deadline_fn=lambda: 90.0,
                now_epoch_utc_fn=lambda: 2_000_000_006.0,
            )
            self.assertFalse(ret2)
            self.assertEqual(errs2, ["cleanup_budget_exhausted"])
            self.assertEqual(reclaim_calls_2, [])

            # Also verify `compute_effective_cleanup_remaining` caps local 90s to remaining 4s from ledger deadline!
            lgr_partial = ledger.RunLedger(**{**lgr_s.__dict__, "cleanup_budget_exhausted": False})
            eff_rem, err_rem = ledger.compute_effective_cleanup_remaining(
                lgr_partial, local_remaining_seconds=90.0, now_epoch_utc=2_000_000_006.0, enforce_shared_run_budget=True
            )
            self.assertIsNone(err_rem)
            self.assertAlmostEqual(eff_rem, 4.0, places=3)

            # And P1-06: `run._make_reclaimer` unconditionally refuses `pg_aux_schema` even if all 3 B config booleans are enabled!
            pw = Path(td).resolve() / "pw"
            _write_file(pw, b"pw\n", 0o600)
            cfg_b = config.SmokeConfig(
                config_path=Path("/etc/kodex-smoke/local.json"),
                config_sha256=VALID_SHA_A,
                allowed_hostnames=("h1",),
                allowed_machine_ids=("m1",),
                allowed_user="kodex-smoke",
                allowed_uid=os.getuid(),
                private_root=priv,
                require_linux_amd64=False,
                systemd_unit_prefix="kodex-e2e40-",
                network_isolation=None,
                budgets={"local": config.BudgetSpec(90, 120, 60)},
                java_tool=None,
                psql_tool=config.ToolSpec("psql", Path("/usr/bin/psql"), VALID_SHA_A, "17"),
                sh_tool=None,
                systemd_run_tool=None,
                systemctl_tool=None,
                target_jar=None,
                target_native_cli=None,
                postgres=config.PostgresConfigSpec(
                    host="127.0.0.1", port=5432, database="db", expected_system_identifier="1", expected_db_oid=1,
                    maint_user="m", maint_password_file=pw, app_user="a", app_password_file=pw, ro_user="ro", ro_password_file=pw,
                ),
                redis=None,
                migration=config.MigrationConfigSpec(
                    mode="b",
                    sample_dir=SAMPLES_DIR,
                    sample_file_sha256s={},
                    source_jar=None,
                    b_all_jar_projection_enabled=True,
                    b_r8_aux_schemas=tuple(local_stack.b_aux_schemas_for_run(VALID_RUN_ID).values()),
                ),
                static_gate=None,
                rolling_cluster=None,
            )
            dl = ledger.MonotonicDeadline(target_seconds=60, work_seconds=60, cleanup_seconds=60)
            reclaimer_fn = run._make_reclaimer(cfg_b, store, sup, deadline=dl, cleanup_started=time.monotonic())
            aux_ent = ledger.ResourceEntry(
                entry_id="pg_aux_r8_stage",
                kind="pg_aux_schema",
                target_endpoint="pg://127.0.0.1:5432/db",
                name=local_stack.b_aux_schemas_for_run(VALID_RUN_ID)["r8_stage"],
                intent="aux",
                ownership_marker=local_stack.schema_ownership_marker(VALID_RUN_ID, "h1"),
                status="ACQUIRED",
                oid_or_uid="42002",
            )
            ok_b_rec, reason_b_rec = reclaimer_fn(lgr_s, aux_ent)
            self.assertFalse(ok_b_rec)
            self.assertEqual(reason_b_rec, "pg_aux_schema_disabled_b_undelivered")

    def test_r4_p1_14_p1_15_p1_16_multi_cidr_placeholders_corrupt_nonce_ssr_prewrite_blocked_and_per_round_matrix(self) -> None:
        """Closes P1-14, P1-15, P1-16A/B/C with exact single-fact counterexamples."""
        # --- P1-14: Multi-token CIDR append, quoted __TARGET_VERSION__, and empty upstream directives MUST fail! ---
        base_caddy = (
            "{\n"
            "  admin off\n"
            "  auto_https off\n"
            "  default_sni smoke-2a.invalid\n"
            "  servers {\n"
            "    trusted_proxies static 10.244.0.0/16\n"
            "  }\n"
            "}\n"
            "(api) {\n"
            "  dynamic a kodex-api-headless.kodex-smoke-01.svc.cluster.local. 8443\n"
            "  transport http { tls_server_name smoke-2a.invalid }\n"
            "}\n"
            "(bridge) {\n"
            "  dynamic a kodex-bridge-headless.kodex-smoke-01.svc.cluster.local. 8443\n"
            "  transport http { tls_server_name smoke-2a.invalid }\n"
            "}\n"
            "(edge_api) {\n"
            "  reverse_proxy {\n"
            "    import api\n"
            "  }\n"
            "}\n"
            "(edge_bridge) {\n"
            "  reverse_proxy {\n"
            "    import bridge\n"
            "  }\n"
            "}\n"
            "https://:9443 {\n"
            "  tls /run/secrets/tls/tls.crt /run/secrets/tls/tls.key\n"
            "  @ecs remote_ip 10.244.0.0/16\n"
            '  header X-Kodex-L7-Stage "dual-route"\n'
            '  header X-Kodex-L7-Generation "gen-1"\n'
            '  header X-Kodex-L7-Source-Version "0.23.9"\n'
            '  header X-Kodex-L7-Target-Version "0.23.10"\n'
            '  header X-Kodex-L7-Bridge-Deadline "1799999999"\n'
            "  @before_deadline expression int({time.now.unix}) < 1799999999\n"
            "  @old_proto header X-Kodex-Protocol 0.23.9\n"
            "  handle /healthz { import edge_api smoke-2a.invalid 443 }\n"
            "  handle /agent/v1/connect { import edge_bridge smoke-2a.invalid 443 }\n"
            "}\n"
        )
        kw_2a = dict(
            require_isolated=True,
            expected_namespace="kodex-smoke-01",
            expected_isolated_sni="smoke-2a.invalid",
            expected_isolated_trusted_proxy_cidr="10.244.0.0/16",
            expected_isolated_public_host="smoke-2a.invalid",
        )
        self.assertEqual(
            static_gate.validate_caddyfile_stage_invariants(
                static_gate.ExtractedCaddyfile("t", "kodex-smoke-01", "dual-route", base_caddy), **kw_2a
            ),
            [],
        )
        # Counterexample 14a: Extra address appended after isolated CIDR in `trusted_proxies static`!
        extra_proxy = base_caddy.replace("trusted_proxies static 10.244.0.0/16", "trusted_proxies static 10.244.0.0/16 100.81.135.60/32")
        self.assertIn(
            "caddyfile_trusted_proxy_cidr_mismatch",
            static_gate.validate_caddyfile_stage_invariants(
                static_gate.ExtractedCaddyfile("t", "kodex-smoke-01", "dual-route", extra_proxy), **kw_2a
            ),
        )
        # Counterexample 14b: Extra address appended on `@ecs remote_ip` OR sneaky `@compat remote_ip`!
        extra_ecs = base_caddy.replace("@ecs remote_ip 10.244.0.0/16", "@ecs remote_ip 10.244.0.0/16 100.78.192.58/32")
        self.assertIn(
            "caddyfile_remote_ip_cidr_mismatch",
            static_gate.validate_caddyfile_stage_invariants(
                static_gate.ExtractedCaddyfile("t", "kodex-smoke-01", "dual-route", extra_ecs), **kw_2a
            ),
        )
        extra_compat = base_caddy.replace("@ecs remote_ip 10.244.0.0/16", "@ecs remote_ip 10.244.0.0/16\n  @compat remote_ip 100.78.192.58/32")
        self.assertIn(
            "caddyfile_remote_ip_cidr_mismatch",
            static_gate.validate_caddyfile_stage_invariants(
                static_gate.ExtractedCaddyfile("t", "kodex-smoke-01", "dual-route", extra_compat), **kw_2a
            ),
        )
        # Counterexample 14c: Quoted `__TARGET_VERSION__` placeholder in directive MUST be caught!
        quoted_placeholder = base_caddy.replace('"0.23.10"', '"__TARGET_VERSION__"')
        self.assertIn(
            "caddyfile_unsubstituted:double_underscore_placeholder",
            static_gate.validate_caddyfile_stage_invariants(
                static_gate.ExtractedCaddyfile("t", "kodex-smoke-01", "dual-route", quoted_placeholder), **kw_2a
            ),
        )
        # Counterexample 14d: Missing upstream `dynamic a` directives MUST fail (not vacuously pass empty list)!
        no_dyn_a = re.sub(r"^\s*dynamic a .*$", "", base_caddy, flags=re.MULTILINE)
        self.assertIn(
            "caddyfile_missing_dynamic_upstream",
            static_gate.validate_caddyfile_stage_invariants(
                static_gate.ExtractedCaddyfile("t", "kodex-smoke-01", "dual-route", no_dyn_a), **kw_2a
            ),
        )
        # Counterexample 14e: Missing `import edge_*` directives MUST fail!
        no_edge_imp = base_caddy.replace("import edge_api smoke-2a.invalid 443", "respond 200").replace(
            "import edge_bridge smoke-2a.invalid 443", "respond 200"
        )
        self.assertIn(
            "caddyfile_missing_edge_import",
            static_gate.validate_caddyfile_stage_invariants(
                static_gate.ExtractedCaddyfile("t", "kodex-smoke-01", "dual-route", no_edge_imp), **kw_2a
            ),
        )

        # --- P1-15: Corrupt nonce entry fail-closed, SelfSubjectReview identical server identity, & SSRR out-of-domain mutation ---
        with tempfile.TemporaryDirectory() as td:
            priv = Path(td).resolve() / "slot"
            priv.mkdir(mode=0o700)
            nonce_path = priv / "consumed-2b-nonces.json"
            # Non-Mapping entry in consumed nonces MUST fail closed (NEVER dropped and treated as unused!).
            nonce_path.write_text(json.dumps({"schema_version": 1, "nonces": {"n1": "corrupted-string"}}), encoding="utf-8")
            ok_cn, err_cn = rolling_cluster.verify_2b_nonce_not_consumed(priv, "n1")
            self.assertFalse(ok_cn)
            self.assertEqual(err_cn, "2b_nonce_store_malformed")
            with self.assertRaisesRegex(ledger.BlockedPrerequisiteError, "2b_nonce_store_malformed"):
                rolling_cluster.consume_2b_approval_nonce(priv, nonce="n2", approval_id="apr", run_id=VALID_RUN_ID)

            # Truncated nonce entry missing `consumed_utc` MUST also fail closed!
            nonce_path.write_text(
                json.dumps({"schema_version": 1, "nonces": {"n1": {"approval_id": "a", "run_id": VALID_RUN_ID}}}),
                encoding="utf-8",
            )
            ok_cn2, err_cn2 = rolling_cluster.verify_2b_nonce_not_consumed(priv, "n3")
            self.assertFalse(ok_cn2)
            self.assertEqual(err_cn2, "2b_nonce_store_malformed")

        # Server-authenticated SelfSubjectReview rejects identical principal even across distinct local kubeconfig aliases!
        same_ssr = {"status": {"userInfo": {"username": "system:serviceaccount:ops:shared-admin", "uid": "uid-same"}}}
        self.assertIn(
            "2b_server_identity_not_distinct",
            rolling_cluster.verify_self_subject_review_identities(201, same_ssr, 201, same_ssr),
        )
        host_ssr = {"status": {"userInfo": {"username": "system:serviceaccount:ops:host-ns-creator", "uid": "uid-host"}}}
        h3_ssr = {"status": {"userInfo": {"username": "system:serviceaccount:ops:h3-domain-runner", "uid": "uid-h3"}}}
        self.assertEqual(rolling_cluster.verify_self_subject_review_identities(201, host_ssr, 201, h3_ssr), [])

        # Out-of-domain SelfSubjectRulesReview rejects Deployment patch in `default` & incomplete responses!
        bad_ssrr = {
            "status": {
                "incomplete": False,
                "resourceRules": [{"verbs": ["patch"], "resources": ["deployments"], "apiGroups": ["apps"]}],
            }
        }
        self.assertIn(
            "ssrr_out_of_domain_mutation_allowed:default",
            rolling_cluster.verify_h3_out_of_domain_rules_review(201, bad_ssrr, inspected_namespace="default"),
        )
        good_ssrr = {
            "status": {
                "incomplete": False,
                "resourceRules": [
                    {"verbs": ["create"], "resources": ["selfsubjectaccessreviews", "selfsubjectrulesreviews"], "apiGroups": ["authorization.k8s.io"]}
                ],
            }
        }
        self.assertEqual(rolling_cluster.verify_h3_out_of_domain_rules_review(201, good_ssrr, inspected_namespace="default"), [])

        # --- P1-16A/B: 2B blocks with ZERO side effects BEFORE nonce consumption or namespace creation while protocols undelivered! ---
        now = datetime(2027, 1, 2, 12, 0, 0, tzinfo=timezone.utc)
        ca_pem = b"-----BEGIN CERTIFICATE-----\nFAKECA\n-----END CERTIFICATE-----\n"
        ca_sha = hashlib.sha256(ca_pem).hexdigest()
        with tempfile.TemporaryDirectory() as td:
            priv = Path(td).resolve() / "slot"
            priv.mkdir(mode=0o700)
            rc_pre = config.RollingClusterConfigSpec(
                explicit_approved=True,
                approval_id="apr-r4",
                approved_operator="user-stream",
                approval_expires_utc=(now + timedelta(hours=1)).isoformat(),
                approval_one_time_nonce="nonce-r4-unconsumed",
                approval_material_sha256=VALID_SHA_A,
                approved_quota_max_pods=12,
                approved_quota_max_memory_mib=2048,
                kubeconfig_path=priv / "host.yaml",
                kubeconfig_sha256=VALID_SHA_B,
                expected_api_server="https://127.0.0.1:6443",
                expected_ca_sha256=ca_sha,
                expected_kube_user="host-creator",
                expected_cluster_anchor_uid="anchor-1",
                namespace_prefix="kodex-smoke-",
                h3_executor_path=priv / "kodex-deploy",
                h3_executor_sha256=VALID_SHA_D,
                h3_host_policy_path=priv / "hp.json",
                h3_plan_sha256=VALID_SHA_A,
                source_version="0.23.9",
                source_runtime="frozen-aot",
                source_image_digest=f"sha256:{VALID_SHA_A}",
                source_archive_sha256=VALID_SHA_C,
                target_version="0.23.10",
                target_runtime="jvm",
                target_image_digest=f"sha256:{VALID_SHA_B}",
                trusted_edge_url="https://127.0.0.1:8443",
                edge_ca_cert_path=priv / "edge.pem",
                edge_ca_cert_sha256=VALID_SHA_C,
                probe_interval_seconds=1.0,
                projection_upper_seconds=5.0,
                validate_upper_seconds=2.0,
                reload_upper_seconds=2.0,
                clock_skew_upper_seconds=2.0,
                h3_host_policy_sha256=VALID_SHA_C,
                h3_kubeconfig_path=priv / "h3.yaml",
                h3_kubeconfig_sha256=VALID_SHA_A,
                expected_h3_kube_user="h3-runner",
                edge_ws_bearer_token_file=priv / "ws.secret",
            )
            rc_valid = config.RollingClusterConfigSpec(
                **{**rc_pre.__dict__, "approval_material_sha256": rolling_cluster.compute_2b_approval_material_sha256(rc_pre)}
            )
            with self.assertRaisesRegex(ledger.BlockedPrerequisiteError, "2b_baseline_bootstrap_protocol_undelivered"):
                rolling_cluster.check_2b_pre_allocation_gates(
                    rc_valid, private_root=priv, executing_operator="user-stream", now_utc=now
                )
            # Direct `run_stage_2b` entry also blocks BEFORE kube client instantiation, nonce consumption, or namespace creation!
            cfg_2b = config.SmokeConfig(
                config_path=Path("/etc/kodex-smoke/2b.json"),
                config_sha256=VALID_SHA_A,
                allowed_hostnames=("h1",),
                allowed_machine_ids=("m1",),
                allowed_user="user-stream",
                allowed_uid=os.getuid(),
                private_root=priv,
                require_linux_amd64=False,
                systemd_unit_prefix="kodex-e2e40-",
                network_isolation=None,
                budgets={"2b": config.BudgetSpec(120, 180, 90)},
                java_tool=None,
                psql_tool=None,
                sh_tool=None,
                systemd_run_tool=None,
                systemctl_tool=None,
                target_jar=None,
                target_native_cli=None,
                postgres=None,
                redis=None,
                migration=None,
                static_gate=None,
                rolling_cluster=rc_valid,
            )
            store_2b = ledger.LedgerStore(priv / "active-ledger.json")
            lgr_2b = ledger.RunLedger(
                run_id=VALID_RUN_ID,
                mode="2b",
                host_id="h1",
                owner_uid=os.getuid(),
                systemd_unit="kodex-e2e40-2b.service",
                state="INTENT",
                executor_pid=os.getpid(),
                child_pgids=[],
            )
            store_2b.save_atomic(lgr_2b)
            with mock.patch.object(rolling_cluster, "_StaticKubeApiClient") as mock_kube_cls:
                with self.assertRaisesRegex(ledger.BlockedPrerequisiteError, "2b_baseline_bootstrap_protocol_undelivered"):
                    rolling_cluster.run_stage_2b(
                        cfg=cfg_2b,
                        ledger=lgr_2b,
                        store=store_2b,
                        clean_env={},
                        cwd=priv,
                        tls_work_root=priv,
                        executing_operator="user-stream",
                        supervisor=ledger.ProcessSupervisor(),
                        deadline=ledger.MonotonicDeadline(target_seconds=60, work_seconds=60, cleanup_seconds=30),
                    )
                mock_kube_cls.assert_not_called()
            # Nonce MUST remain untouched and zero namespace resource recorded!
            self.assertFalse((priv / "consumed-2b-nonces.json").exists())
            self.assertEqual(lgr_2b.resources, [])

            # `parse_h3_status_phase` NEVER accepts `lastCompletedPhase`!
            self.assertIsNone(rolling_cluster.parse_h3_status_phase({"lastCompletedPhase": "dual-route"}))
            self.assertEqual(rolling_cluster.parse_h3_status_phase({"activePhase": "dual-route"}), "dual-route")

            # `freeze_or_validate_step10_deadline`: zero tolerance on initial freeze & immediate rejection on subsequent drift!
            win = rolling_cluster.freeze_or_validate_step10_deadline(
                None, 1_700_000_020, expected_deadline_epoch=1_700_000_020, window_seconds=20
            )
            self.assertEqual(win.frozen_deadline_epoch_utc, 1_700_000_020)
            with self.assertRaisesRegex(rolling_cluster.RollingClusterError, "2b_step10_h3_bridge_deadline_out_of_bounds"):
                rolling_cluster.freeze_or_validate_step10_deadline(
                    None, 1_700_000_021, expected_deadline_epoch=1_700_000_020, window_seconds=20
                )
            with self.assertRaisesRegex(rolling_cluster.RollingClusterError, "2b_step10_deadline_drifted"):
                rolling_cluster.freeze_or_validate_step10_deadline(
                    win, 1_700_000_025, expected_deadline_epoch=1_700_000_020, window_seconds=20
                )

        # --- P1-16C: Cross-round stitching, slow complete round > 1s, UTC/monotonic jump & unbound WS slot MUST ALL FAIL! ---
        base_u = 1_700_002_000
        dl_u = base_u + 5
        # 16C-1: Cross-round stitching (Round 1 misses WS, Round 2 has only WS) MUST fail!
        stitched_samples = [
            rolling_cluster.EdgeProbeSample(
                phase="dual-route", monotonic_s=1.0, completed_monotonic_s=1.05,
                path="/healthz", protocol_header="0.23.9", status_code=200,
                slot_observed="source", expected_slot="source", utc_epoch=base_u + 1, round_id=1,
            ),
            rolling_cluster.EdgeProbeSample(
                phase="dual-route", monotonic_s=1.1, completed_monotonic_s=1.15,
                path="/healthz", protocol_header="0.23.10", status_code=200,
                slot_observed="target", expected_slot="target", utc_epoch=base_u + 1, round_id=1,
            ),
            rolling_cluster.EdgeProbeSample(
                phase="dual-route", monotonic_s=1.8, completed_monotonic_s=1.85,
                path="/agent/v1/connect", protocol_header=None, status_code=101,
                slot_observed="source", expected_slot="source", utc_epoch=base_u + 2,
                is_websocket=True, ws_accept_verified=True, round_id=2,
                ws_request_id="ws-stitch", ws_upstream_slot_evidence="source",
            ),
        ]
        ok_st, errs_st = rolling_cluster.evaluate_edge_probe_samples(
            stitched_samples, required_phases=("dual-route",), source_version="0.23.9", target_version="0.23.10", bridge_deadline_epoch=dl_u
        )
        self.assertFalse(ok_st)
        self.assertIn("round_incomplete_matrix:dual-route:pre", errs_st)

        # 16C-2: Slow complete round > 1.0s (requests spaced 0.6s apart -> round takes 1.3s > 1.0s!) MUST fail!
        slow_round = [
            rolling_cluster.EdgeProbeSample(
                phase="dual-route", monotonic_s=1.0, completed_monotonic_s=1.5,
                path="/healthz", protocol_header="0.23.9", status_code=200,
                slot_observed="source", expected_slot="source", utc_epoch=base_u + 1, round_id=1,
            ),
            rolling_cluster.EdgeProbeSample(
                phase="dual-route", monotonic_s=1.6, completed_monotonic_s=2.0,
                path="/healthz", protocol_header="0.23.10", status_code=200,
                slot_observed="target", expected_slot="target", utc_epoch=base_u + 2, round_id=1,
            ),
            rolling_cluster.EdgeProbeSample(
                phase="dual-route", monotonic_s=2.2, completed_monotonic_s=2.3,
                path="/agent/v1/connect", protocol_header=None, status_code=101,
                slot_observed="source", expected_slot="source", utc_epoch=base_u + 2,
                is_websocket=True, ws_accept_verified=True, round_id=1,
                ws_request_id="ws-slow", ws_upstream_slot_evidence="source",
            ),
        ]
        ok_slow, errs_slow = rolling_cluster.evaluate_edge_probe_samples(
            slow_round, required_phases=("dual-route",), max_gap_seconds=1.0,
            source_version="0.23.9", target_version="0.23.10", bridge_deadline_epoch=dl_u,
        )
        self.assertFalse(ok_slow)
        self.assertIn("probe_round_duration_exceeded:dual-route", errs_slow)

        # 16C-3: UTC jumps +15s while monotonic only advances +0.8s (reproducing R3 defect!) MUST fail!
        skew_samples = [
            rolling_cluster.EdgeProbeSample(
                phase="arm", monotonic_s=1.0, completed_monotonic_s=1.05,
                path="/healthz", protocol_header="0.23.9", status_code=200,
                slot_observed="source", expected_slot="source", utc_epoch=base_u + 1, round_id=1,
            ),
            rolling_cluster.EdgeProbeSample(
                phase="worker", monotonic_s=1.8, completed_monotonic_s=1.85,
                path="/healthz", protocol_header="0.23.9", status_code=200,
                slot_observed="source", expected_slot="source", utc_epoch=base_u + 16, round_id=2,
            ),
        ]
        ok_skew, errs_skew = rolling_cluster.evaluate_edge_probe_samples(
            skew_samples, required_phases=("arm", "worker"), source_version="0.23.9", target_version="0.23.10"
        )
        self.assertFalse(ok_skew)
        self.assertIn("probe_clock_skew_inconsistent:worker", errs_skew)

        # 16C-4: Unbound WS slot evidence (101 + accept OK, but no request-bound upstream slot proof) MUST fail!
        unbound_ws = [
            rolling_cluster.EdgeProbeSample(
                phase="dual-route", monotonic_s=1.0, completed_monotonic_s=1.05,
                path="/healthz", protocol_header="0.23.9", status_code=200,
                slot_observed="source", expected_slot="source", utc_epoch=base_u + 1, round_id=1,
            ),
            rolling_cluster.EdgeProbeSample(
                phase="dual-route", monotonic_s=1.1, completed_monotonic_s=1.15,
                path="/healthz", protocol_header="0.23.10", status_code=200,
                slot_observed="target", expected_slot="target", utc_epoch=base_u + 1, round_id=1,
            ),
            rolling_cluster.EdgeProbeSample(
                phase="dual-route", monotonic_s=1.2, completed_monotonic_s=1.25,
                path="/agent/v1/connect", protocol_header=None, status_code=101,
                slot_observed="source", expected_slot="source", utc_epoch=base_u + 1,
                is_websocket=True, ws_accept_verified=True, round_id=1,
                ws_request_id=None, ws_upstream_slot_evidence=None,
            ),
        ]
        ok_uws, errs_uws = rolling_cluster.evaluate_edge_probe_samples(
            unbound_ws, required_phases=("dual-route",), source_version="0.23.9", target_version="0.23.10", bridge_deadline_epoch=dl_u
        )
        self.assertFalse(ok_uws)
        self.assertIn("probe_ws_slot_evidence_unbound:dual-route", errs_uws)

        # 16C-5: Start/end window coverage gap > 1s MUST fail!
        ok_cov, errs_cov = rolling_cluster.evaluate_edge_probe_samples(
            [
                rolling_cluster.EdgeProbeSample(
                    phase="arm", monotonic_s=5.0, completed_monotonic_s=5.05,
                    path="/healthz", protocol_header="0.23.9", status_code=200,
                    slot_observed="source", expected_slot="source", utc_epoch=base_u + 5, round_id=1,
                )
            ],
            required_phases=("arm",),
            max_gap_seconds=1.0,
            source_version="0.23.9",
            expected_window_start_monotonic_s=1.0,
            expected_window_end_monotonic_s=9.0,
        )
        self.assertFalse(ok_cov)
        self.assertIn("probe_window_start_uncovered", errs_cov)
        self.assertIn("probe_window_end_uncovered", errs_cov)

    def test_r5_p1_04_p1_12_p1_14_strict_budget_monotonic_boot_commits_sql_and_block_remote_ip(self) -> None:
        """Closes Astra R5 remaining 3 P1s (P1-04, P1-12, P1-14) with all 10 required independent negative counterexamples."""
        # =====================================================================
        # P1-04 (4 counterexamples)
        # =====================================================================
        owned_fams = local_stack.expected_redis_families(VALID_RUN_ID)
        r_spec = config.RedisConfigSpec(
            uri="redis://127.0.0.1:6379/0",
            expected_run_id="redis-run-r5",
            acl_user="kodex_smoke_redis",
            password_file=None,
        )
        lgr_r5 = ledger.RunLedger(
            run_id=VALID_RUN_ID,
            mode="local",
            host_id="h1",
            owner_uid=os.getuid(),
            systemd_unit="kodex-e2e40-local.service",
            state="ACTIVE",
            executor_pid=os.getpid(),
            child_pgids=[],
            resources=[
                ledger.ResourceEntry(
                    entry_id="redis_owned_families",
                    kind="redis_family",
                    target_endpoint=r_spec.uri,
                    name=",".join(f.decode("ascii") for f in owned_fams),
                    intent="redis",
                    ownership_marker=f"kodex-e2e40:redis:{VALID_RUN_ID}",
                    status="ACQUIRED",
                    oid_or_uid="redis-run-r5",
                    extra_identity={"run_id": "redis-run-r5", "acl_user": "kodex_smoke_redis"},
                )
            ],
        )

        # P1-04 Counterexample 1: Remaining budget (1ms) < MIN_REDIS_EXEC_BUDGET_SECONDS (50ms) MUST fail closed (NO max(0.05, rem) inflation!) & ZERO UNLINK!
        now_box = [100.0]
        abs_dl = 102.0

        class _NearFloorRedisClient:
            def __init__(self) -> None:
                self.unlink_calls: list[tuple[bytes, ...]] = []
                self.timeouts: list[float] = []
                self._whoami_calls = 0

            def set_socket_timeout(self, t: float) -> None:
                self.timeouts.append(t)

            def info(self, section: str) -> dict[bytes, Any]:
                return {b"run_id": b"redis-run-r5"} if section == "server" else {}

            def execute_command(self, *args: Any) -> Any:
                if args == ("ACL", "WHOAMI"):
                    self._whoami_calls += 1
                    if self._whoami_calls >= 2:
                        # Leave ONLY 1ms (0.001s < 0.05s floor) right before UNLINK!
                        now_box[0] = abs_dl - 0.001
                    return b"kodex_smoke_redis"
                return 0

            def scan(self, *, cursor: int = 0, count: int = 200) -> tuple[int, list[bytes]]:
                return 0, [owned_fams[0] + b":turn:1"]

            def unlink(self, *keys: bytes) -> int:
                self.unlink_calls.append(tuple(keys))
                return len(keys)

            def close(self) -> None:
                pass

        c_floor = _NearFloorRedisClient()
        rh_floor = local_stack.RedisHarness(r_spec)
        rh_floor._client = c_floor
        with mock.patch.object(local_stack.time, "monotonic", side_effect=lambda: now_box[0]):
            ok_fl, reason_fl = rh_floor.cleanup_and_verify_empty(lgr_r5, deadline_at=abs_dl)
        self.assertFalse(ok_fl)
        self.assertEqual(reason_fl, "cleanup_deadline_exceeded")
        self.assertEqual(c_floor.unlink_calls, [])
        self.assertTrue(all(t >= local_stack.MIN_REDIS_EXEC_BUDGET_SECONDS for t in c_floor.timeouts))

        # Also entry with 1ms left MUST refuse immediately with ZERO commands issued!
        c_floor2 = _NearFloorRedisClient()
        rh_floor2 = local_stack.RedisHarness(r_spec)
        rh_floor2._client = c_floor2
        with mock.patch.object(local_stack.time, "monotonic", return_value=abs_dl - 0.001):
            ok_fl2, reason_fl2 = rh_floor2.cleanup_and_verify_empty(lgr_r5, deadline_at=abs_dl)
        self.assertFalse(ok_fl2)
        self.assertEqual(reason_fl2, "cleanup_deadline_exceeded")
        self.assertEqual(c_floor2.timeouts, [])
        self.assertEqual(c_floor2.unlink_calls, [])

        # P1-04 Counterexample 2: `raw_sock.settimeout()` raising OSError MUST fail closed (`redis_socket_timeout_failed`) with ZERO UNLINK!
        class _BrokenSock:
            def settimeout(self, _t: float) -> None:
                raise OSError("EBADF")

        class _BrokenConn:
            def __init__(self) -> None:
                self.socket_timeout = 5.0
                self.socket_connect_timeout = 5.0
                self._sock = _BrokenSock()

        class _BrokenSocketRedisClient:
            def __init__(self) -> None:
                self.connection = _BrokenConn()
                self.connection_pool = mock.MagicMock(connection_kwargs={})
                self.unlink_calls: list[tuple[bytes, ...]] = []

            def info(self, section: str) -> dict[bytes, Any]:
                return {b"run_id": b"redis-run-r5"}

            def execute_command(self, *args: Any) -> Any:
                return b"kodex_smoke_redis"

            def scan(self, *, cursor: int = 0, count: int = 200) -> tuple[int, list[bytes]]:
                return 0, [owned_fams[0] + b":turn:1"]

            def unlink(self, *keys: bytes) -> int:
                self.unlink_calls.append(tuple(keys))
                return len(keys)

            def close(self) -> None:
                pass

        c_broken = _BrokenSocketRedisClient()
        rh_broken = local_stack.RedisHarness(r_spec)
        rh_broken._client = c_broken
        ok_br, reason_br = rh_broken.cleanup_and_verify_empty(lgr_r5, deadline_at=time.monotonic() + 2.0)
        self.assertFalse(ok_br)
        self.assertEqual(reason_br, "redis_socket_timeout_failed")
        self.assertEqual(c_broken.unlink_calls, [])

        # P1-04 Counterexample 3: `_run_subprocess` recalculates remaining time AFTER `Popen` + `register()`/fsync; exhausted budget MUST NOT wait!
        sup_reg = ledger.ProcessSupervisor()
        with tempfile.TemporaryDirectory() as td:
            base = Path(td).resolve()
            t_start = time.monotonic()
            dl_reg = t_start + 0.15

            def _slow_register_exhausts_budget(_pgid: int) -> None:
                # Simulate slow synchronous ledger `fsync` consuming past `dl_reg`!
                time.sleep(0.20)

            sup_reg.set_on_register(_slow_register_exhausts_budget)
            with self.assertRaisesRegex(ledger.DeadlineExceededError, "subprocess_timeout"):
                sup_reg.run_bounded(
                    [sys.executable, "-c", "import time; time.sleep(30)"],
                    env={"PATH": os.environ.get("PATH", "/usr/bin:/bin")},
                    cwd=base,
                    timeout_seconds=10.0,
                    deadline_at=dl_reg,
                )
            elapsed_reg = time.monotonic() - t_start
            # Must abort right after slow register without adding ANY extra grace wait!
            self.assertLess(elapsed_reg, 0.8, f"Post-register budget exhaustion waited unexpectedly: {elapsed_reg:.3f}s")
            # Reap the already-SIGKILLed real child process cleanly in test teardown so no zombie lingers.
            sup_reg.terminate_all(grace_seconds=1.0)
            self.assertEqual(sup_reg.live_children_count(), 0)

        # P1-04 Counterexample 3b (R6 controlled monotonic clock): When original `hard_cap` is exhausted,
        # `_terminate_process_group`, `_run_subprocess`, and `terminate_all` MUST send SIGKILL and perform
        # ONLY non-blocking `poll()`, requesting ZERO positive wait/sleep time and retaining unconfirmed records!
        clock_now = [100.0]
        sleep_calls: list[float] = []
        killpg_calls: list[tuple[int, int]] = []
        wait_timeouts: list[float | None] = []

        class _StubbornPopen:
            def __init__(self, pid: int) -> None:
                self.pid = pid
                self.returncode: int | None = None
                self.stdin = None
                self.stdout = None
                self.stderr = None
                self.poll_calls = 0

            def poll(self) -> int | None:
                self.poll_calls += 1
                return None

            def wait(self, timeout: float | None = None) -> int:
                wait_timeouts.append(timeout)
                if timeout is not None and timeout > 0.0:
                    clock_now[0] += timeout
                raise subprocess.TimeoutExpired(["stubborn"], timeout or 0.0)

            def communicate(self, input: bytes | None = None, timeout: float | None = None) -> tuple[bytes, bytes]:
                raise AssertionError("communicate() must not be called once post-register budget is exhausted")

            def terminate(self) -> None:
                killpg_calls.append((self.pid, int(signal.SIGTERM)))

            def kill(self) -> None:
                killpg_calls.append((self.pid, int(signal.SIGKILL)))

        stubborn_direct = _StubbornPopen(pid=99001)
        with (
            mock.patch.object(ledger.time, "monotonic", side_effect=lambda: clock_now[0]),
            mock.patch.object(ledger.time, "sleep", side_effect=lambda s: sleep_calls.append(float(s))),
            mock.patch.object(ledger.os, "killpg", side_effect=lambda p, s: killpg_calls.append((p, int(s)))),
            mock.patch.object(ledger, "_process_group_alive", return_value=True),
        ):
            # Case A: `now == hard_cap` (0.0s left) -> SIGKILL + non-blocking poll ONLY, ZERO positive waits!
            with self.assertRaisesRegex(RuntimeError, "process_group_refused_exit"):
                ledger.ProcessSupervisor._terminate_process_group(
                    stubborn_direct,  # type: ignore[arg-type]
                    grace_seconds=0.0,
                    deadline_at=100.0,
                )
            self.assertEqual(killpg_calls, [(99001, int(signal.SIGKILL))])
            self.assertEqual(wait_timeouts, [])
            self.assertEqual(sleep_calls, [])
            self.assertGreaterEqual(stubborn_direct.poll_calls, 1)

            # Case B: `_run_subprocess` where `register()` pushes clock past `deadline_at` -> ZERO waits, child retained in supervisor!
            killpg_calls.clear()
            wait_timeouts.clear()
            sleep_calls.clear()
            clock_now[0] = 200.0
            sup_ctrl = ledger.ProcessSupervisor()
            stubborn_sub = _StubbornPopen(pid=99002)

            def _advance_past_deadline(_pgid: int) -> None:
                clock_now[0] = 200.20  # Exceeds deadline_at=200.15!

            sup_ctrl.set_on_register(_advance_past_deadline)
            with (
                mock.patch.object(ledger.subprocess, "Popen", return_value=stubborn_sub),
                tempfile.TemporaryDirectory() as td_ctrl,
            ):
                with self.assertRaisesRegex(ledger.DeadlineExceededError, "subprocess_timeout"):
                    sup_ctrl.run_bounded(
                        ["stubborn"],
                        env={},
                        cwd=Path(td_ctrl),
                        timeout_seconds=10.0,
                        deadline_at=200.15,
                    )
            self.assertEqual(killpg_calls, [(99002, int(signal.SIGKILL))])
            self.assertEqual(wait_timeouts, [])
            self.assertEqual(sleep_calls, [])
            # Unconfirmed child MUST remain in supervision record (never silently dropped)!
            self.assertEqual(sup_ctrl.live_children_count(), 1)
            self.assertEqual(sup_ctrl.active_pgids(), [99002])

            # Case C: `terminate_all` after `deadline_at` is already exhausted -> non-zero error, ZERO waits, record kept!
            killpg_calls.clear()
            term_errs = sup_ctrl.terminate_all(grace_seconds=5.0, deadline_at=200.15)
            self.assertEqual(term_errs, ["child_group_still_alive"])
            self.assertEqual(killpg_calls, [(99002, int(signal.SIGKILL))])
            self.assertEqual(wait_timeouts, [])
            self.assertEqual(sleep_calls, [])
            self.assertEqual(sup_ctrl.live_children_count(), 1)

            # Case D: Tiny positive budget (0.003s left) -> wait strictly bounded <= 0.003s (NEVER inflated to 0.005s or 0.2s)!
            killpg_calls.clear()
            wait_timeouts.clear()
            sleep_calls.clear()
            clock_now[0] = 300.0
            stubborn_tiny = _StubbornPopen(pid=99003)
            with self.assertRaisesRegex(RuntimeError, "process_group_refused_exit"):
                ledger.ProcessSupervisor._terminate_process_group(
                    stubborn_tiny,  # type: ignore[arg-type]
                    grace_seconds=5.0,
                    deadline_at=300.003,
                )
            self.assertEqual(killpg_calls, [(99003, int(signal.SIGKILL))])
            self.assertTrue(len(wait_timeouts) == 1)
            assert wait_timeouts[0] is not None
            self.assertGreater(wait_timeouts[0], 0.0)
            self.assertLessEqual(wait_timeouts[0], 0.003 + 1e-9)
            self.assertEqual(sleep_calls, [])

        # P1-04 Counterexample 4: Same-run ExecStopPost recovery with UTC clock rollback refuses to reopen budget!
        self.assertTrue(bool(ledger.detect_host_boot_id()))
        with tempfile.TemporaryDirectory() as td:
            priv = Path(td).resolve() / "slot"
            priv.mkdir(mode=0o700)
            store = ledger.LedgerStore(priv / "active-ledger.json")
            lgr_clk = ledger.RunLedger(
                run_id=VALID_RUN_ID,
                mode="local",
                host_id="h1",
                owner_uid=os.getuid(),
                systemd_unit="kodex-e2e40-local.service",
                state="ACTIVE",
                executor_pid=os.getpid(),
                child_pgids=[],
                cleanup_boot_id="boot-id-abc",
                cleanup_deadline_monotonic=1060.0,
                cleanup_deadline_epoch_utc=2_000_000_060.0,
                cleanup_recorded_epoch_utc=2_000_000_000.0,
                cleanup_budget_exhausted=False,
                resources=[
                    ledger.ResourceEntry(
                        entry_id="pg_primary_schema",
                        kind="pg_schema",
                        target_endpoint="pg://127.0.0.1:5432/db",
                        name=local_stack.schema_name_for_run(VALID_RUN_ID),
                        intent="create",
                        ownership_marker=local_stack.schema_ownership_marker(VALID_RUN_ID, "h1"),
                        status="ACQUIRED",
                        oid_or_uid="42001",
                    )
                ],
            )
            store.save_atomic(lgr_clk)

            # Case 4a: UTC rolled back by 120s (so UTC appears to have 180s left!), while monotonic already expired (1065 > 1060)!
            rem_exp, err_exp = ledger.compute_effective_cleanup_remaining(
                lgr_clk,
                local_remaining_seconds=90.0,
                now_epoch_utc=1_999_999_880.0,
                now_monotonic=1065.0,
                current_boot_id="boot-id-abc",
                enforce_shared_run_budget=True,
            )
            self.assertEqual((rem_exp, err_exp), (0.0, "cleanup_deadline_exceeded"))

            # Case 4b: Monotonic still has 10s (1050 < 1060), but UTC rolled back 120s -> anomaly refused with ZERO reclaim!
            reclaim_calls_rb: list[str] = []
            ret_rb, errs_rb = ledger.reconcile_unsettled_ledger(
                store,
                lambda _l, e: (reclaim_calls_rb.append(e.entry_id) or (True, "ok")),
                expected_run_id=VALID_RUN_ID,
                verify_writers_stopped=lambda _l: (True, "writers_verified_stopped"),
                cleanup_deadline_fn=lambda: 90.0,
                now_epoch_utc_fn=lambda: 1_999_999_880.0,
                now_monotonic_fn=lambda: 1050.0,
                current_boot_id="boot-id-abc",
            )
            self.assertFalse(ret_rb)
            self.assertEqual(errs_rb, ["cleanup_clock_anomaly_refused"])
            self.assertEqual(reclaim_calls_rb, [])

            # Case 4c: Different boot_id for same-run recovery -> refused as clock anomaly!
            rem_boot, err_boot = ledger.compute_effective_cleanup_remaining(
                lgr_clk,
                local_remaining_seconds=90.0,
                now_epoch_utc=2_000_000_010.0,
                now_monotonic=1010.0,
                current_boot_id="boot-id-DIFFERENT",
                enforce_shared_run_budget=True,
            )
            self.assertEqual((rem_boot, err_boot), (0.0, "cleanup_clock_anomaly_refused"))

        # =====================================================================
        # P1-12 (2 independent counterexamples bound directly to live SQL projection)
        # =====================================================================
        live_sql = migration_smoke._build_source_snapshot_query(
            local_stack.schema_name_for_run(VALID_RUN_ID),
            prior_marker="pm1",
            t1_contrast="c1",
            t2_contrast="c2",
            include_extra_probe_rows=True,
        )
        m_commits_sql = re.search(
            r"'commits_digest'.*?jsonb_build_array\(\s*([^)]+?)\s*\)::text,\s*E'\\n'\s*ORDER BY\s+([^\n)]+)",
            live_sql,
            flags=re.DOTALL,
        )
        self.assertIsNotNone(m_commits_sql, "Could not locate commits_digest projection in live snapshot SQL")
        assert m_commits_sql is not None
        sql_projected_cols = [c.strip() for c in m_commits_sql.group(1).split(",") if c.strip()]
        sql_order_cols = [c.strip() for c in m_commits_sql.group(2).split(",") if c.strip()]
        self.assertEqual(
            sql_projected_cols,
            ["id", "agent_id", "commit_index", "part_index", "commit_type", "source_event_id", "created_at", "payload"],
        )
        self.assertEqual(sql_order_cols, ["agent_id", "commit_index", "part_index", "id"])

        def _digest_from_live_sql_cols(rows: Sequence[Mapping[str, Any]]) -> str:
            ordered = sorted(rows, key=lambda r: tuple(r[k] for k in sql_order_cols))
            return migration_smoke.compute_canonical_rows_digest([[r[c] for c in sql_projected_cols] for r in ordered])

        base_commit_rows = [
            {
                "id": 101,
                "agent_id": 42,
                "commit_index": 1,
                "part_index": 0,
                "commit_type": "AssistantMessage.Final",
                "source_event_id": "evt-original-001",
                "created_at": "2027-01-01T00:00:00Z",
                "payload": '{"type":"AssistantMessage.Final"}',
            }
        ]
        base_commits_dig = _digest_from_live_sql_cols(base_commit_rows)
        self.assertEqual(base_commits_dig, migration_smoke.compute_commits_snapshot_digest(base_commit_rows))

        base_snap_c = {
            "version": "33",
            "agent_count": 2,
            "commit_count": 1,
            "max_turn_clock": 1,
            "max_revert_clock": 0,
            "probe_table_exists": False,
            "t1_prior_marker_count": 1,
            "t2_contrast_count": 1,
            "t1_agent_id": 42,
            "t2_agent_id": 43,
            "prior_commit_present": True,
            "agents_digest": VALID_SHA_A,
            "commits_digest": base_commits_dig,
            "providers_digest": VALID_SHA_C,
            "environments_digest": VALID_SHA_D,
        }
        pre_ok_c = dict(base_snap_c, probe_table_exists=True, seed_probe_rows=1, extra_probe_rows=0)
        self.assertEqual(migration_smoke.evaluate_pre_rollback_snapshot(base_snap_c, pre_ok_c), (0, False, []))

        # P1-12 Counterexample 1: ONLY changing commit primary key `id` (rebuilt identical row) MUST drift!
        rebuilt_id_rows = [dict(base_commit_rows[0], id=999)]
        rebuilt_id_dig = _digest_from_live_sql_cols(rebuilt_id_rows)
        self.assertNotEqual(rebuilt_id_dig, base_commits_dig)
        nw_id, _gb_id, errs_id = migration_smoke.evaluate_pre_rollback_snapshot(
            base_snap_c, dict(pre_ok_c, commits_digest=rebuilt_id_dig)
        )
        self.assertGreater(nw_id, 0)
        self.assertIn("pre_rollback_content_drift:commits_digest", errs_id)

        # P1-12 Counterexample 2: ONLY changing `source_event_id` MUST drift!
        changed_src_ev_rows = [dict(base_commit_rows[0], source_event_id="evt-rewritten-002")]
        changed_src_ev_dig = _digest_from_live_sql_cols(changed_src_ev_rows)
        self.assertNotEqual(changed_src_ev_dig, base_commits_dig)
        nw_se, _gb_se, errs_se = migration_smoke.evaluate_pre_rollback_snapshot(
            base_snap_c, dict(pre_ok_c, commits_digest=changed_src_ev_dig)
        )
        self.assertGreater(nw_se, 0)
        self.assertIn("pre_rollback_content_drift:commits_digest", errs_se)

        # =====================================================================
        # P1-14 (4 negative counterexamples: block remote_ip, wrong service in same ns, dual-route missing slot, wrong port)
        # =====================================================================
        dual_base = (
            "{\n"
            "  admin off\n"
            "  auto_https off\n"
            "  default_sni smoke-2a.invalid\n"
            "  servers {\n"
            "    trusted_proxies static 10.244.0.0/16\n"
            "  }\n"
            "}\n"
            "(api) {\n"
            "  dynamic a kodex-api-headless.kodex-smoke-01.svc.cluster.local. 8443\n"
            "  transport http { tls_server_name smoke-2a.invalid }\n"
            "}\n"
            "(bridge) {\n"
            "  dynamic a kodex-bridge-headless.kodex-smoke-01.svc.cluster.local. 8443\n"
            "  transport http { tls_server_name smoke-2a.invalid }\n"
            "}\n"
            "(edge_api) {\n"
            "  reverse_proxy {\n"
            "    import api\n"
            "  }\n"
            "}\n"
            "(edge_bridge) {\n"
            "  reverse_proxy {\n"
            "    import bridge\n"
            "  }\n"
            "}\n"
            "https://:9443 {\n"
            "  tls /run/secrets/tls/tls.crt /run/secrets/tls/tls.key\n"
            "  @ecs remote_ip 10.244.0.0/16\n"
            '  header X-Kodex-L7-Stage "dual-route"\n'
            '  header X-Kodex-L7-Generation "gen-1"\n'
            '  header X-Kodex-L7-Source-Version "0.23.9"\n'
            '  header X-Kodex-L7-Target-Version "0.23.10"\n'
            '  header X-Kodex-L7-Bridge-Deadline "1799999999"\n'
            "  @before_deadline expression int({time.now.unix}) < 1799999999\n"
            "  @old_proto header X-Kodex-Protocol 0.23.9\n"
            "  handle /healthz { import edge_api smoke-2a.invalid 443 }\n"
            "  handle /agent/v1/connect { import edge_bridge smoke-2a.invalid 443 }\n"
            "}\n"
        )
        kw_r5 = dict(
            require_isolated=True,
            expected_namespace="kodex-smoke-01",
            expected_isolated_sni="smoke-2a.invalid",
            expected_isolated_trusted_proxy_cidr="10.244.0.0/16",
            expected_isolated_public_host="smoke-2a.invalid",
            expected_isolated_public_port=443,
            expected_upstream_port=8443,
        )
        self.assertEqual(
            static_gate.validate_caddyfile_stage_invariants(
                static_gate.ExtractedCaddyfile("t", "kodex-smoke-01", "dual-route", dual_base), **kw_r5
            ),
            [],
        )

        # P1-14 Counterexample 1: Multi-line block matcher `@additional {\n  remote_ip 192.0.2.20/32\n}` MUST fail!
        block_extra_ip = dual_base.replace(
            "  @ecs remote_ip 10.244.0.0/16\n",
            "  @ecs remote_ip 10.244.0.0/16\n  @additional {\n    remote_ip 192.0.2.20/32\n  }\n",
        )
        errs_blk = static_gate.validate_caddyfile_stage_invariants(
            static_gate.ExtractedCaddyfile("t", "kodex-smoke-01", "dual-route", block_extra_ip), **kw_r5
        )
        self.assertIn("caddyfile_remote_ip_cidr_mismatch", errs_blk)

        # Also unsupported nested `not { remote_ip ... }` MUST fail closed (NOT silently skipped)!
        unsupported_rip = dual_base.replace(
            "  @ecs remote_ip 10.244.0.0/16\n",
            "  @ecs remote_ip 10.244.0.0/16\n  @sneaky {\n    not {\n      remote_ip 192.0.2.20/32\n    }\n  }\n",
        )
        errs_unsup = static_gate.validate_caddyfile_stage_invariants(
            static_gate.ExtractedCaddyfile("t", "kodex-smoke-01", "dual-route", unsupported_rip), **kw_r5
        )
        self.assertIn("caddyfile_unsupported_remote_ip_syntax", errs_unsup)

        # P1-14 Counterexample 2: Wrong upstream service inside the SAME isolated namespace MUST fail!
        wrong_svc = dual_base.replace(
            "kodex-bridge-headless.kodex-smoke-01.svc.cluster.local.",
            "other-service.kodex-smoke-01.svc.cluster.local.",
        )
        errs_wsvc = static_gate.validate_caddyfile_stage_invariants(
            static_gate.ExtractedCaddyfile("t", "kodex-smoke-01", "dual-route", wrong_svc), **kw_r5
        )
        self.assertIn("caddyfile_upstream_service_mismatch", errs_wsvc)
        self.assertIn("caddyfile_dual_route_missing_bridge_upstream", errs_wsvc)

        # P1-14 Counterexample 3: `dual-route` missing Bridge OR missing API slot (even if remaining slot is valid!) MUST fail!
        missing_bridge = dual_base.replace(
            "kodex-bridge-headless.kodex-smoke-01.svc.cluster.local.",
            "kodex-api-headless.kodex-smoke-01.svc.cluster.local.",
        )
        errs_mb = static_gate.validate_caddyfile_stage_invariants(
            static_gate.ExtractedCaddyfile("t", "kodex-smoke-01", "dual-route", missing_bridge), **kw_r5
        )
        self.assertIn("caddyfile_dual_route_missing_bridge_upstream", errs_mb)

        missing_api = dual_base.replace(
            "kodex-api-headless.kodex-smoke-01.svc.cluster.local.",
            "kodex-bridge-headless.kodex-smoke-01.svc.cluster.local.",
        )
        errs_ma = static_gate.validate_caddyfile_stage_invariants(
            static_gate.ExtractedCaddyfile("t", "kodex-smoke-01", "dual-route", missing_api), **kw_r5
        )
        self.assertIn("caddyfile_dual_route_missing_api_upstream", errs_ma)

        # P1-14 Counterexample 4: Wrong edge import port (e.g. 8443 instead of locked 443) AND wrong upstream port MUST fail!
        wrong_edge_port = dual_base.replace("import edge_api smoke-2a.invalid 443", "import edge_api smoke-2a.invalid 8443")
        errs_ep = static_gate.validate_caddyfile_stage_invariants(
            static_gate.ExtractedCaddyfile("t", "kodex-smoke-01", "dual-route", wrong_edge_port), **kw_r5
        )
        self.assertIn("caddyfile_edge_public_port_mismatch", errs_ep)

        wrong_up_port = dual_base.replace("kodex-api-headless.kodex-smoke-01.svc.cluster.local. 8443", "kodex-api-headless.kodex-smoke-01.svc.cluster.local. 9999")
        errs_up = static_gate.validate_caddyfile_stage_invariants(
            static_gate.ExtractedCaddyfile("t", "kodex-smoke-01", "dual-route", wrong_up_port), **kw_r5
        )
        self.assertIn("caddyfile_upstream_port_mismatch", errs_up)

        # P1-14 Counterexample 5 (R6): Swapping the TWO legal FQDNs between `(api)` and `(bridge)` while keeping
        # the global service set and ports 100% IDENTICAL MUST fail!
        swapped_fqdns = (
            dual_base.replace(
                "kodex-api-headless.kodex-smoke-01.svc.cluster.local.",
                "__TMP_BRIDGE_FQDN__",
            )
            .replace(
                "kodex-bridge-headless.kodex-smoke-01.svc.cluster.local.",
                "kodex-api-headless.kodex-smoke-01.svc.cluster.local.",
            )
            .replace(
                "__TMP_BRIDGE_FQDN__",
                "kodex-bridge-headless.kodex-smoke-01.svc.cluster.local.",
            )
        )
        errs_swap_fqdn = static_gate.validate_caddyfile_stage_invariants(
            static_gate.ExtractedCaddyfile("t", "kodex-smoke-01", "dual-route", swapped_fqdns), **kw_r5
        )
        self.assertIn("caddyfile_api_snippet_upstream_mismatch", errs_swap_fqdn)
        self.assertIn("caddyfile_bridge_snippet_upstream_mismatch", errs_swap_fqdn)

        # P1-14 Counterexample 6 (R6): Swapping ONLY `import api` and `import bridge` inside `(edge_api)` and
        # `(edge_bridge)` while keeping service set, ports, and snippet definitions 100% IDENTICAL MUST fail!
        swapped_edge_imports = (
            dual_base.replace("    import api\n", "    __TMP_IMPORT_BRIDGE__\n")
            .replace("    import bridge\n", "    import api\n")
            .replace("    __TMP_IMPORT_BRIDGE__\n", "    import bridge\n")
        )
        errs_swap_edge = static_gate.validate_caddyfile_stage_invariants(
            static_gate.ExtractedCaddyfile("t", "kodex-smoke-01", "dual-route", swapped_edge_imports), **kw_r5
        )
        self.assertIn("caddyfile_edge_api_binding_mismatch", errs_swap_edge)
        self.assertIn("caddyfile_edge_bridge_binding_mismatch", errs_swap_edge)

        # P1-14 Counterexample 7 (R6): Unrecognized/smuggled binding inside `(edge_api)` (e.g. `to` or extra import) MUST fail closed!
        smuggled_edge = dual_base.replace(
            "    import api\n",
            "    import api\n    import bridge\n",
        )
        errs_smug = static_gate.validate_caddyfile_stage_invariants(
            static_gate.ExtractedCaddyfile("t", "kodex-smoke-01", "dual-route", smuggled_edge), **kw_r5
        )
        self.assertIn("caddyfile_edge_api_binding_mismatch", errs_smug)

        # P1-14 Positive sanity: real `a-only` and `b-only` scoped snippet bindings pass, and cross-stage leaks fail!
        a_only_good = (
            "{\n"
            "  admin off\n"
            "  auto_https off\n"
            "  default_sni smoke-2a.invalid\n"
            "  servers { trusted_proxies static 10.244.0.0/16 }\n"
            "}\n"
            "(api) {\n"
            "  dynamic a kodex-api-headless.kodex-smoke-01.svc.cluster.local. 8443 { versions ipv4 }\n"
            "  transport http { tls_server_name smoke-2a.invalid }\n"
            "}\n"
            "(edge_api) {\n"
            "  reverse_proxy {\n"
            "    import api\n"
            "  }\n"
            "}\n"
            "https://:9443 {\n"
            "  tls /run/secrets/tls/tls.crt /run/secrets/tls/tls.key\n"
            "  @ecs remote_ip 10.244.0.0/16\n"
            '  header X-Kodex-L7-Stage "a-only"\n'
            '  header X-Kodex-L7-Bridge-Deadline "0"\n'
            "  handle @ecs { import edge_api smoke-2a.invalid 443 }\n"
            "}\n"
        )
        self.assertEqual(
            static_gate.validate_caddyfile_stage_invariants(
                static_gate.ExtractedCaddyfile("t", "kodex-smoke-01", "a-only", a_only_good), **kw_r5
            ),
            [],
        )
        b_only_good = (
            "{\n"
            "  admin off\n"
            "  auto_https off\n"
            "  default_sni smoke-2a.invalid\n"
            "  servers { trusted_proxies static 10.244.0.0/16 }\n"
            "}\n"
            "(bridge) {\n"
            "  dynamic a kodex-bridge-headless.kodex-smoke-01.svc.cluster.local. 8443 { versions ipv4 }\n"
            "  transport http { tls_server_name smoke-2a.invalid }\n"
            "}\n"
            "(edge_bridge) {\n"
            "  reverse_proxy {\n"
            "    import bridge\n"
            "  }\n"
            "}\n"
            "https://:9443 {\n"
            "  tls /run/secrets/tls/tls.crt /run/secrets/tls/tls.key\n"
            "  @ecs remote_ip 10.244.0.0/16\n"
            '  header X-Kodex-L7-Stage "b-only"\n'
            '  header X-Kodex-L7-Bridge-Deadline "0"\n'
            "  handle @ecs { import edge_bridge smoke-2a.invalid 443 }\n"
            "}\n"
        )
        self.assertEqual(
            static_gate.validate_caddyfile_stage_invariants(
                static_gate.ExtractedCaddyfile("t", "kodex-smoke-01", "b-only", b_only_good), **kw_r5
            ),
            [],
        )


if __name__ == "__main__":
    unittest.main(verbosity=2)
