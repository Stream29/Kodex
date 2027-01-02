"""U0 read-only pre-provisioned configuration validation, trusted paths, and role-scoped clean env.

Closes P1-01, P1-08 (layout), P1-15 (strict approval typing), and P2-02 (role-scoped env allowlists):
- Locks `--config` to an immutable trusted root directory (`/etc/kodex-smoke` by default), rejecting
  symlinks, non-root/writable ancestors, and configs writable by the dedicated smoke account.
- Requires mandatory SHA-256 locks on ALL configured tools, JARs, Native CLI, SQL samples, and
  2B executor/CA/kubeconfig artifacts, verified upfront before ANY resource allocation.
- Hard-enforces Linux amd64 + host network-isolation proof for all Layer 1 modes (cannot be turned off).
- Exposes canonical `compute_run_layout(private_root, run_id)` shared by `run.py`, `local_stack.py`,
  and unit tests so `target-bin-<r>` and `tmp-<r>` are always verified direct siblings of `private_root`.
- Enforces strict per-role environment variable allowlists (`cli`, `psql`, `backend`, `stub`,
  `static_2a`, `cluster_2b`, `systemd_wrapper`).
"""

from __future__ import annotations

import gzip
import hashlib
import ipaddress
import json
import os
import re
import socket
import stat
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Iterable, Mapping, Sequence
from urllib.parse import urlparse

from . import VALID_MODES

TRUSTED_CONFIG_ROOT = Path("/etc/kodex-smoke")
DEFAULT_SAMPLE_A_DIR = Path(__file__).resolve().parent / "samples" / "rmf38_private_table"
REQUIRED_SAMPLE_A_SQL_FILES: tuple[str, ...] = (
    "seed_prior_snapshot.sql",
    "expand.sql",
    "rollback-expand.sql",
    "contract.sql",
)
SEMVER_RE = re.compile(r"^(0|[1-9][0-9]{0,9})\.(0|[1-9][0-9]{0,9})\.(0|[1-9][0-9]{0,9})$")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
RUN_ID_RE = re.compile(r"^[0-9a-f]{32}$")
IDENT_RE = re.compile(r"^[a-zA-Z_][a-zA-Z0-9_-]{0,62}$")
K8S_PREFIX_RE = re.compile(r"^kodex-smoke-$")
REQUIRED_CLI_TARGETS = ("linux-x64", "linux-arm64", "macos-arm64", "windows-x64")

LOOPBACK_HOSTS = frozenset({"127.0.0.1", "localhost", "::1", "[::1]"})

FORBIDDEN_HOST_TOKENS = (
    "xiaoxin",
    "小新",
    "prod",
    "production",
    "kodex.stream0.top",
    "assets.kodex.stream0.top",
    "ghcr.io/stream29",
)

FORBIDDEN_CREDENTIAL_KEY_NAMES = frozenset(
    {
        "password",
        "passwd",
        "token",
        "secret",
        "api_key",
        "apikey",
        "authorization",
        "cookie",
        "private_key",
        "pgpassword",
        "redis_password",
        "kubeconfig_inline",
    }
)

# Strict per-role environment variable allowlists (P2-02: zero ambient leakage or arbitrary extra override).
BASE_ALLOWED_ENV_KEYS: frozenset[str] = frozenset(
    {
        "PATH",
        "LANG",
        "LC_ALL",
        "TZ",
        "HOME",
        "KODEX_HOME",
        "KODEX_AUTH_CONFIG",
        "XDG_CONFIG_HOME",
        "XDG_CACHE_HOME",
        "XDG_DATA_HOME",
        "TMPDIR",
    }
)

ROLE_EXTRA_ALLOWED_ENV_KEYS: dict[str, frozenset[str]] = {
    "cli": frozenset({"KODEX_ALLOW_INSECURE_LOOPBACK"}),
    "psql": frozenset({"PGPASSWORD", "PGSSLMODE", "PGOPTIONS"}),
    "backend": frozenset(
        {
            "KODEX_PG_HOST",
            "KODEX_PG_PORT",
            "KODEX_PG_DATABASE",
            "KODEX_PG_SCHEMA",
            "KODEX_PG_USER",
            "KODEX_PG_PASSWORD",
            "KODEX_PG_RO_USER",
            "KODEX_PG_RO_PASSWORD",
            "KODEX_PG_SSL_MODE",
            "KODEX_REDIS_URI",
            "KODEX_REDIS_PASSWORD",
            "KODEX_MIGRATION_DIRECTIVE_DIR",
        }
    ),
    "stub": frozenset(),
    "static_2a": frozenset(
        {
            "HELM_DRIVER",
            "HELM_PLUGINS",
            "HELM_REPOSITORY_CONFIG",
            "HELM_REPOSITORY_CACHE",
        }
    ),
    "cluster_2b": frozenset({"KUBECONFIG"}),
    "systemd_wrapper": frozenset({"XDG_RUNTIME_DIR", "DBUS_SESSION_BUS_ADDRESS"}),
}

FORBIDDEN_ENV_PREFIXES = (
    "AWS_",
    "GCP_",
    "GOOGLE_",
    "AZURE_",
    "DOCKER_",
    "HELM_",
    "KUBE",
    "PG",
    "REDIS",
    "KODEX_",
    "ALL_PROXY",
    "HTTP_PROXY",
    "HTTPS_PROXY",
    "NO_PROXY",
    "FTP_PROXY",
    "SSH_",
    "GIT_",
    "GH_",
    "GITHUB_",
    "OPENAI_",
    "GEMINI_",
    "DEEPSEEK_",
    "ANTHROPIC_",
)

FORBIDDEN_ENV_EXACT = frozenset(
    {
        "http_proxy",
        "https_proxy",
        "all_proxy",
        "no_proxy",
        "ftp_proxy",
        "KUBECONFIG",
        "PYTHONSTARTUP",
        "PYTHONPATH",
        "PYTHONHOME",
        "PYTHONUSERBASE",
        "LD_PRELOAD",
        "LD_LIBRARY_PATH",
        "DYLD_INSERT_LIBRARIES",
        "DYLD_LIBRARY_PATH",
        "JAVA_TOOL_OPTIONS",
        "_JAVA_OPTIONS",
        "GRADLE_OPTS",
        "CURL_HOME",
        "NETRC",
    }
)

# Default budgets from E2E40 R2a Task State (seconds).
DEFAULT_BUDGETS: dict[str, tuple[int, int, int]] = {
    "local": (90, 90, 60),
    "1a": (30, 90, 60),
    "1b": (30, 90, 60),
    "1c": (30, 90, 60),
    "2a": (3, 10, 5),
    "2b": (120, 180, 90),
}


class ConfigError(ValueError):
    """Raised when pre-provisioned configuration or host boundary validation fails."""


@dataclass(frozen=True)
class HostIdentity:
    """Observed execution host identity used to enforce U0 host/account locks."""

    hostname: str
    machine_id: str
    username: str
    uid: int
    os_name: str
    arch: str


@dataclass(frozen=True)
class RunDirectoryLayout:
    """Canonical direct-sibling directory layout under `private_root` for run `r` (closes P1-08)."""

    private_root: Path
    run_id: str
    run_root: Path
    tmp_dir: Path
    target_bin_dir: Path
    work_cwd: Path
    jvm_home: Path
    jvm_tmp: Path


def compute_run_layout(private_root: Path, run_id: str) -> RunDirectoryLayout:
    """Compute canonical per-run paths ensuring `tmp_dir` and `target_bin_dir` are direct siblings."""
    if not RUN_ID_RE.match(run_id):
        raise ConfigError(f"Invalid 128-bit hex run_id: {run_id!r}")
    if not private_root.is_absolute() or ".." in private_root.parts:
        raise ConfigError(f"private_root must be canonical absolute path: {private_root}")
    run_root = private_root / f"run-{run_id}"
    tmp_dir = private_root / f"tmp-{run_id}"
    target_bin_dir = private_root / f"target-bin-{run_id}"
    return RunDirectoryLayout(
        private_root=private_root,
        run_id=run_id,
        run_root=run_root,
        tmp_dir=tmp_dir,
        target_bin_dir=target_bin_dir,
        work_cwd=run_root / "workspace",
        jvm_home=run_root / "jvm_home",
        jvm_tmp=run_root / "jvm_tmp",
    )


@dataclass(frozen=True)
class NetworkIsolationProofSpec:
    """Root-provisioned immutable proof that Layer 1 test host is loopback-only and isolated (P1-01)."""

    proof_file: Path
    expected_sha256: str
    loopback_only_enforced: bool
    forbid_container_sockets: bool = True


@dataclass(frozen=True)
class BudgetSpec:
    target_seconds: int
    work_deadline_seconds: int
    cleanup_deadline_seconds: int

    @property
    def total_deadline_seconds(self) -> int:
        return self.work_deadline_seconds + self.cleanup_deadline_seconds


@dataclass(frozen=True)
class ToolSpec:
    name: str
    path: Path
    expected_version: str
    sha256: str


@dataclass(frozen=True)
class ArtifactSpec:
    path: Path
    version: str
    protocol: str
    sha256: str
    cli_assets_dir: Path | None = None
    embedded_cli_jar: bool = False


@dataclass(frozen=True)
class PostgresConfigSpec:
    host: str
    port: int
    database: str
    expected_system_identifier: str
    expected_db_oid: int
    maint_user: str
    maint_password_file: Path
    app_user: str
    app_password_file: Path
    ro_user: str
    ro_password_file: Path
    b_view_owner_role: str | None = None


@dataclass(frozen=True)
class RedisConfigSpec:
    uri: str
    expected_run_id: str
    acl_user: str
    password_file: Path | None


@dataclass(frozen=True)
class MigrationConfigSpec:
    mode: str  # "a" or "b"
    sample_dir: Path | None
    sample_file_sha256s: Mapping[str, str]
    source_jar: ArtifactSpec | None
    b_bundle_dir: Path | None = None
    b_bundle_sha256: str | None = None
    b_h3_directive_generator: Path | None = None
    b_h3_directive_generator_sha256: str | None = None
    b_projection_dir: Path | None = None
    b_edge_sql_path: Path | None = None
    b_all_jar_projection_enabled: bool = False
    b_r8_aux_schemas: tuple[str, ...] = ()


@dataclass(frozen=True)
class StaticGateConfigSpec:
    helm_chart_root: Path
    local_schema_dir: Path
    k8s_version: str
    helm_tool: ToolSpec
    kubeconform_tool: ToolSpec
    caddy_tool: ToolSpec
    openssl_tool: ToolSpec | None
    isolated_namespace: str
    release_matrices: tuple[dict[str, Any], ...] = field(default_factory=tuple)
    forbidden_markers: tuple[str, ...] = field(default_factory=tuple)
    expected_isolated_sni: str = ""
    expected_isolated_trusted_proxy_cidr: str = ""
    expected_isolated_public_host: str = ""
    expected_isolated_public_port: int = 443
    expected_upstream_port: int = 8443


@dataclass(frozen=True)
class RollingClusterConfigSpec:
    explicit_approved: bool
    approval_id: str | None
    approved_operator: str | None
    approval_expires_utc: str | None
    approval_one_time_nonce: str | None
    approval_material_sha256: str | None
    approved_quota_max_pods: int | None
    approved_quota_max_memory_mib: int | None
    kubeconfig_path: Path
    kubeconfig_sha256: str
    expected_api_server: str
    expected_ca_sha256: str
    expected_kube_user: str
    expected_cluster_anchor_uid: str
    namespace_prefix: str
    h3_executor_path: Path
    h3_executor_sha256: str
    h3_host_policy_path: Path | None
    h3_plan_sha256: str | None
    source_version: str
    source_runtime: str  # "frozen-aot" | "jvm"
    source_image_digest: str
    source_archive_sha256: str | None
    target_version: str
    target_runtime: str  # "jvm"
    target_image_digest: str
    trusted_edge_url: str
    edge_ca_cert_path: Path
    edge_ca_cert_sha256: str
    probe_interval_seconds: float
    projection_upper_seconds: float
    validate_upper_seconds: float
    reload_upper_seconds: float
    clock_skew_upper_seconds: float
    h3_host_policy_sha256: str | None = None
    h3_kubeconfig_path: Path | None = None
    h3_kubeconfig_sha256: str | None = None
    expected_h3_kube_user: str | None = None
    edge_ws_bearer_token_file: Path | None = None


@dataclass(frozen=True)
class SmokeConfig:
    config_path: Path | None
    config_sha256: str | None
    allowed_hostnames: tuple[str, ...]
    allowed_machine_ids: tuple[str, ...]
    allowed_user: str
    allowed_uid: int | None
    private_root: Path
    require_linux_amd64: bool
    systemd_unit_prefix: str
    network_isolation: NetworkIsolationProofSpec | None
    budgets: Mapping[str, BudgetSpec]
    java_tool: ToolSpec | None
    psql_tool: ToolSpec | None
    sh_tool: ToolSpec | None
    systemd_run_tool: ToolSpec | None
    systemctl_tool: ToolSpec | None
    target_jar: ArtifactSpec | None
    target_native_cli: ArtifactSpec | None
    postgres: PostgresConfigSpec | None
    redis: RedisConfigSpec | None
    migration: MigrationConfigSpec | None
    static_gate: StaticGateConfigSpec | None
    rolling_cluster: RollingClusterConfigSpec | None


def detect_host_identity() -> HostIdentity:
    """Collect current host identity without spawning external processes."""
    hostname = socket.gethostname().strip()
    machine_id = ""
    for candidate in ("/etc/machine-id", "/var/lib/dbus/machine-id"):
        p = Path(candidate)
        if p.is_file():
            try:
                machine_id = p.read_text(encoding="utf-8").strip()
                if machine_id:
                    break
            except OSError:
                pass
    uid = os.getuid()
    username = os.environ.get("USER", "")
    try:
        import pwd

        username = pwd.getpwuid(uid).pw_name
    except Exception:
        pass
    uname = os.uname()
    return HostIdentity(
        hostname=hostname,
        machine_id=machine_id,
        username=username,
        uid=uid,
        os_name=uname.sysname.lower(),
        arch=uname.machine.lower(),
    )


def is_forbidden_target_value(value: str) -> str | None:
    """Return matched forbidden marker if value points at Xiaoxin, prod, or real user home."""
    lower = value.strip().lower()
    if not lower:
        return None
    for token in FORBIDDEN_HOST_TOKENS:
        if token in lower:
            return token
    if "/.kodex" in lower or lower.endswith("/.local/bin/kodex"):
        return "real_user_kodex_path"
    if re.search(r"(^|[:/._-])(prod|production)([:/._-]|$)", lower):
        return "production_marker"
    return None


def _reject_inline_secrets(obj: Any, path: str = "config") -> None:
    """Fail closed if pre-provisioned config embeds raw secrets instead of secret file refs."""
    if isinstance(obj, Mapping):
        for key, val in obj.items():
            key_lower = str(key).lower()
            child = f"{path}.{key}"
            if key_lower in FORBIDDEN_CREDENTIAL_KEY_NAMES and not key_lower.endswith("_file"):
                if isinstance(val, str) and val.strip():
                    raise ConfigError(f"inline_secret_forbidden:{child}")
            _reject_inline_secrets(val, child)
    elif isinstance(obj, (list, tuple)):
        for idx, item in enumerate(obj):
            _reject_inline_secrets(item, f"{path}[{idx}]")


def _require_strict_bool(mapping: Mapping[str, Any], key: str, ctx: str, *, default: bool | None = None) -> bool:
    if key not in mapping or mapping[key] is None:
        if default is not None:
            return default
        raise ConfigError(f"missing_bool:{ctx}.{key}")
    val = mapping[key]
    if not isinstance(val, bool):
        raise ConfigError(f"expected_strict_bool:{ctx}.{key}")
    return val


def _require_strict_int(
    mapping: Mapping[str, Any],
    key: str,
    ctx: str,
    *,
    min_val: int | None = None,
    max_val: int | None = None,
) -> int:
    val = mapping.get(key)
    if isinstance(val, bool) or not isinstance(val, int):
        raise ConfigError(f"expected_strict_int:{ctx}.{key}")
    if min_val is not None and val < min_val:
        raise ConfigError(f"int_below_min:{ctx}.{key}")
    if max_val is not None and val > max_val:
        raise ConfigError(f"int_above_max:{ctx}.{key}")
    return val


def _require_non_empty_str(mapping: Mapping[str, Any], key: str, ctx: str) -> str:
    val = mapping.get(key)
    if not isinstance(val, str) or not val.strip():
        raise ConfigError(f"missing_string:{ctx}.{key}")
    return val.strip()


def _require_semver(value: str, label: str) -> str:
    if not SEMVER_RE.match(value):
        raise ConfigError(f"invalid_semver:{label}")
    return value


def _require_sha256(value: str, label: str) -> str:
    if not SHA256_RE.match(value):
        raise ConfigError(f"invalid_sha256:{label}")
    return value


def _require_abs_path(raw: str, label: str, *, allow_prod_tokens: bool = False) -> Path:
    if not raw or not os.path.isabs(raw):
        raise ConfigError(f"path_must_be_absolute:{label}")
    if ".." in Path(raw).parts:
        raise ConfigError(f"path_contains_parent_traversal:{label}")
    if not allow_prod_tokens:
        hit = is_forbidden_target_value(raw)
        if hit:
            raise ConfigError(f"forbidden_target_path:{label}:{hit}")
    return Path(raw)


def check_no_symlinks_in_ancestors(path: Path, *, stop_at: Path | None = None) -> None:
    """Reject any symlink along path (or down from stop_at)."""
    current = path
    checked: list[Path] = []
    while True:
        checked.append(current)
        if stop_at is not None and current == stop_at:
            break
        parent = current.parent
        if parent == current:
            break
        current = parent
    for candidate in reversed(checked):
        if candidate.is_symlink():
            raise ConfigError(f"symlink_component_rejected:{candidate}")


def verify_root_immutable_file(
    path: Path,
    *,
    label: str,
    trusted_root: Path | None = None,
    require_root_owned: bool = True,
    forbid_current_user_write: bool = True,
    max_bytes: int = 2 * 1024 * 1024,
) -> tuple[bytes, os.stat_result]:
    """Verify a root-provisioned read-only file and all its ancestors (closes P1-01)."""
    if not path.is_absolute() or ".." in path.parts:
        raise ConfigError(f"untrusted_path:{label}")
    if trusted_root is not None:
        if not trusted_root.is_absolute() or ".." in trusted_root.parts:
            raise ConfigError(f"invalid_trusted_root:{label}")
        try:
            path.relative_to(trusted_root)
        except ValueError as exc:
            raise ConfigError(f"config_outside_trusted_root:{label}") from exc
    check_no_symlinks_in_ancestors(path)
    try:
        st = os.lstat(path)
    except OSError as exc:
        raise ConfigError(f"unreadable_file:{label}") from exc
    if not stat.S_ISREG(st.st_mode):
        raise ConfigError(f"not_regular_file:{label}")
    if st.st_nlink != 1:
        raise ConfigError(f"hardlinked_file_rejected:{label}")
    if st.st_size <= 0 or st.st_size > max_bytes:
        raise ConfigError(f"file_size_out_of_bounds:{label}")
    mode = stat.S_IMODE(st.st_mode)
    if mode & (stat.S_IWGRP | stat.S_IWOTH):
        raise ConfigError(f"file_group_or_world_writable:{label}")
    if require_root_owned and st.st_uid != 0:
        raise ConfigError(f"file_not_root_owned:{label}")
    if forbid_current_user_write and os.getuid() != 0:
        if st.st_uid == os.getuid() and (mode & stat.S_IWUSR):
            raise ConfigError(f"file_writable_by_dedicated_user:{label}")
        if os.access(path, os.W_OK):
            raise ConfigError(f"file_writable_by_current_process:{label}")

    # Verify every ancestor directory up to `/` is non-group/world-writable and trusted owner.
    cur = path.parent
    while True:
        ast = os.lstat(cur)
        amode = stat.S_IMODE(ast.st_mode)
        if amode & (stat.S_IWGRP | stat.S_IWOTH):
            raise ConfigError(f"untrusted_writable_ancestor:{label}")
        if require_root_owned and ast.st_uid != 0:
            raise ConfigError(f"ancestor_not_root_owned:{label}")
        if forbid_current_user_write and os.getuid() != 0 and ast.st_uid == os.getuid() and (amode & stat.S_IWUSR):
            raise ConfigError(f"ancestor_writable_by_dedicated_user:{label}")
        if cur.parent == cur:
            break
        cur = cur.parent

    return path.read_bytes(), st


def validate_target_bin_path(
    target_bin: Path,
    tmp_dir: Path,
    private_root: Path,
    *,
    expected_uid: int | None = None,
    check_fs: bool = True,
) -> None:
    """Enforce U2 target-bin isolation rules (sibling of `tmp_dir` directly under `private_root`)."""
    for label, p in (("target_bin", target_bin), ("tmp_dir", tmp_dir), ("private_root", private_root)):
        if not p.is_absolute() or ".." in p.parts:
            raise ConfigError(f"non_canonical_path:{label}")

    forbidden_roots = (
        Path("/tmp"),
        Path("/var/tmp"),
        Path("/private/tmp"),
        Path("/usr/local/bin"),
        Path("/usr/bin"),
    )
    if target_bin in forbidden_roots:
        raise ConfigError("target_bin_forbidden_shared_root")
    if str(target_bin).endswith("/.local/bin") or str(target_bin).endswith("/.local/bin/kodex"):
        raise ConfigError("target_bin_touches_user_local_bin")

    if target_bin.parent != private_root or tmp_dir.parent != private_root:
        raise ConfigError("target_bin_and_tmp_dir_must_be_direct_siblings_under_private_root")
    if target_bin == tmp_dir:
        raise ConfigError("target_bin_equals_tmp_dir")
    try:
        target_bin.relative_to(tmp_dir)
        raise ConfigError("target_bin_inside_tmp_dir")
    except ValueError:
        pass
    try:
        tmp_dir.relative_to(target_bin)
        raise ConfigError("tmp_dir_inside_target_bin")
    except ValueError:
        pass

    if not check_fs:
        return

    check_no_symlinks_in_ancestors(target_bin)
    if not target_bin.exists():
        raise ConfigError("target_bin_missing")
    st = os.lstat(target_bin)
    if not stat.S_ISDIR(st.st_mode):
        raise ConfigError("target_bin_not_directory")
    if stat.S_IMODE(st.st_mode) != 0o700:
        raise ConfigError("target_bin_mode_not_0700")
    uid_check = os.getuid() if expected_uid is None else expected_uid
    if st.st_uid != uid_check:
        raise ConfigError("target_bin_owner_uid_mismatch")

    cur = target_bin.parent
    while True:
        ast = os.lstat(cur)
        mode = stat.S_IMODE(ast.st_mode)
        if mode & (stat.S_IWGRP | stat.S_IWOTH):
            raise ConfigError("target_bin_untrusted_writable_ancestor")
        if ast.st_uid not in (0, uid_check):
            raise ConfigError("target_bin_untrusted_ancestor_owner")
        if cur.parent == cur:
            break
        cur = cur.parent


def read_secret_file(path: Path, *, max_bytes: int = 8192) -> str:
    """Read a secret from a regular, non-symlink, owner-only (0400/0600) file."""
    if not path.is_absolute():
        raise ConfigError("secret_file_not_absolute")
    check_no_symlinks_in_ancestors(path)
    st = os.lstat(path)
    if not stat.S_ISREG(st.st_mode):
        raise ConfigError("secret_file_not_regular")
    mode = stat.S_IMODE(st.st_mode)
    if mode & (stat.S_IRWXG | stat.S_IRWXO):
        raise ConfigError("secret_file_group_or_world_accessible")
    if st.st_size <= 0 or st.st_size > max_bytes:
        raise ConfigError("secret_file_size_out_of_bounds")
    raw = path.read_text(encoding="utf-8")
    value = raw[:-1] if raw.endswith("\n") else raw
    if not value:
        raise ConfigError("secret_file_empty")
    return value


def redact_secrets(text: str, secrets_list: Iterable[str]) -> str:
    """Replace any non-empty secret value in diagnostic output with <redacted>."""
    out = text
    for secret in sorted({s for s in secrets_list if s and len(s) >= 4}, key=len, reverse=True):
        out = out.replace(secret, "<redacted>")
    return out


def compute_file_sha256(path: Path) -> str:
    check_no_symlinks_in_ancestors(path)
    st = os.lstat(path)
    if not stat.S_ISREG(st.st_mode):
        raise ConfigError(f"sha256_target_not_regular:{path.name}")
    h = hashlib.sha256()
    with path.open("rb") as fh:
        while True:
            chunk = fh.read(65536)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def resolve_sample_a_dir(migration: MigrationConfigSpec) -> Path:
    """Resolve the authoritative Sample-A SQL directory (never allowing `_rolling-template`)."""
    resolved = migration.sample_dir if migration.sample_dir is not None else DEFAULT_SAMPLE_A_DIR
    if not resolved.is_absolute() or ".." in resolved.parts:
        raise ConfigError("migration_sample_dir_not_canonical")
    if "_rolling-template" in str(resolved):
        raise ConfigError("migration_forbids_rolling_template")
    return resolved


def _read_regular_file_once_nofollow(
    path: Path,
    *,
    label: str,
    max_bytes: int = 2 * 1024 * 1024,
    forbid_current_user_write: bool = True,
) -> tuple[bytes, os.stat_result]:
    """Open regular non-symlink file ONCE via O_NOFOLLOW, audit fstat, and return immutable bytes (P1-01)."""
    check_no_symlinks_in_ancestors(path)
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0)
    try:
        fd = os.open(str(path), flags)
    except OSError as exc:
        raise ConfigError(f"migration_sample_missing:{label}") from exc
    try:
        st = os.fstat(fd)
        if not stat.S_ISREG(st.st_mode):
            raise ConfigError(f"migration_sample_not_regular:{label}")
        if st.st_nlink != 1:
            raise ConfigError(f"migration_sample_hardlinked:{label}")
        if st.st_size <= 0 or st.st_size > max_bytes:
            raise ConfigError(f"migration_sample_empty:{label}")
        mode = stat.S_IMODE(st.st_mode)
        if mode & (stat.S_IWGRP | stat.S_IWOTH):
            raise ConfigError(f"migration_sample_group_or_world_writable:{label}")
        if forbid_current_user_write and os.getuid() != 0:
            if st.st_uid == os.getuid() and (mode & stat.S_IWUSR):
                raise ConfigError(f"migration_sample_writable_by_dedicated_user:{label}")
            if os.access(path, os.W_OK):
                raise ConfigError(f"migration_sample_writable_by_dedicated_user:{label}")
        chunks: list[bytes] = []
        total = 0
        while True:
            chunk = os.read(fd, 65536)
            if not chunk:
                break
            total += len(chunk)
            if total > max_bytes:
                raise ConfigError(f"file_size_out_of_bounds:{label}")
            chunks.append(chunk)
        return b"".join(chunks), st
    finally:
        os.close(fd)


def verify_sample_a_sql_bundle(
    migration: MigrationConfigSpec,
    *,
    require_non_writable: bool = True,
) -> dict[str, bytes]:
    """Read, immutability-audit, and SHA-256-verify ALL 4 Sample-A SQL files ONCE into immutable bytes (P1-01).

    Callers feed the returned verified bytes directly to `psql -f -` over stdin and NEVER re-open
    the SQL path on disk, eliminating TOCTOU replacement after digest verification.
    """
    if migration.mode != "a":
        raise ConfigError("sample_a_bundle_only_for_mode_a")
    sdir = resolve_sample_a_dir(migration)
    check_no_symlinks_in_ancestors(sdir)
    if not sdir.exists() or sdir.is_symlink() or not sdir.is_dir():
        raise ConfigError("migration_sample_dir_invalid")
    sdir_st = os.lstat(sdir)
    sdir_mode = stat.S_IMODE(sdir_st.st_mode)
    if sdir_mode & (stat.S_IWGRP | stat.S_IWOTH):
        raise ConfigError("migration_sample_dir_group_or_world_writable")
    if require_non_writable:
        cur_dir = sdir
        while True:
            dst = os.lstat(cur_dir)
            dmode = stat.S_IMODE(dst.st_mode)
            if dmode & (stat.S_IWGRP | stat.S_IWOTH):
                raise ConfigError("migration_sample_dir_group_or_world_writable")
            if os.getuid() != 0:
                if dst.st_uid == os.getuid() and (dmode & stat.S_IWUSR):
                    raise ConfigError("migration_sample_dir_writable_by_dedicated_user")
                if cur_dir == sdir and os.access(cur_dir, os.W_OK):
                    raise ConfigError("migration_sample_dir_writable_by_dedicated_user")
            if cur_dir.parent == cur_dir:
                break
            cur_dir = cur_dir.parent

    provided_keys = set(migration.sample_file_sha256s.keys())
    required_keys = set(REQUIRED_SAMPLE_A_SQL_FILES)
    missing = sorted(required_keys - provided_keys)
    if missing:
        raise ConfigError(f"migration_sample_sha256_missing:{missing[0]}")
    extra = sorted(provided_keys - required_keys)
    if extra:
        raise ConfigError(f"migration_sample_sha256_unexpected:{extra[0]}")

    verified_bytes: dict[str, bytes] = {}
    for fname in REQUIRED_SAMPLE_A_SQL_FILES:
        expected_sha = migration.sample_file_sha256s[fname]
        _require_sha256(expected_sha, f"migration.sample_file_sha256s.{fname}")
        fpath = sdir / fname
        raw_bytes, _st = _read_regular_file_once_nofollow(
            fpath,
            label=fname,
            forbid_current_user_write=require_non_writable,
        )
        actual = hashlib.sha256(raw_bytes).hexdigest()
        if actual != expected_sha:
            raise ConfigError(f"migration_sample_sha256_mismatch:{fname}")
        verified_bytes[fname] = raw_bytes
    return verified_bytes


_WHEEL_TAG_RE = re.compile(r"^[A-Za-z0-9._]+$")
_WHEEL_DIST_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.]*$")
_WHEEL_VER_RE = re.compile(r"^[0-9][A-Za-z0-9._+!]*$")


def normalize_distribution_name(name: str) -> str:
    """PEP 503 canonical package name normalization."""
    return re.sub(r"[-_.]+", "-", name.strip()).lower()


def parse_wheel_filename(filename: str) -> tuple[str, str]:
    """Strictly parse a PEP 427 wheel filename into `(normalized_pkg, version)` (closes P2-03)."""
    base = Path(filename).name
    if not base.endswith(".whl") or "/" in filename or "\\" in filename:
        raise ConfigError("wheel_filename_invalid")
    stem = base[:-4]
    parts = stem.split("-")
    if len(parts) not in (5, 6):
        raise ConfigError("wheel_filename_invalid_segment_count")
    dist_raw, ver_raw = parts[0], parts[1]
    if not _WHEEL_DIST_RE.fullmatch(dist_raw) or not _WHEEL_VER_RE.fullmatch(ver_raw):
        raise ConfigError("wheel_filename_invalid_dist_or_version")
    if len(parts) == 6 and not re.fullmatch(r"^[0-9][A-Za-z0-9_.]*$", parts[2]):
        raise ConfigError("wheel_filename_invalid_build_tag")
    for tag in parts[-3:]:
        if not _WHEEL_TAG_RE.fullmatch(tag):
            raise ConfigError("wheel_filename_invalid_compat_tag")
    return normalize_distribution_name(dist_raw), ver_raw


def verify_wheelhouse_against_requirements(
    wheel_filenames: Sequence[str],
    requirements_text: str,
) -> list[str]:
    """Verify staged offline wheel filenames match the closed approved `requirements-lock.txt` set (P2-03)."""
    expected: dict[str, str] = {}
    for raw_line in requirements_text.splitlines():
        line = raw_line.split("#", 1)[0].strip()
        if not line:
            continue
        if "==" not in line:
            return ["requirements_lock_unpinned_entry"]
        pkg_raw, ver_raw = line.split("==", 1)
        pkg_norm = normalize_distribution_name(pkg_raw)
        ver = ver_raw.strip()
        if not pkg_norm or not ver:
            return ["requirements_lock_invalid_entry"]
        expected[pkg_norm] = ver

    observed: dict[str, set[str]] = {}
    errors: list[str] = []
    for fname in wheel_filenames:
        try:
            pkg, ver = parse_wheel_filename(fname)
        except ConfigError as exc:
            errors.append(str(exc))
            continue
        observed.setdefault(pkg, set()).add(ver)

    if errors:
        return errors
    for pkg, exp_ver in sorted(expected.items()):
        obs_vers = observed.get(pkg)
        if not obs_vers:
            errors.append(f"wheelhouse_missing_package:{pkg}")
        elif obs_vers != {exp_ver}:
            errors.append(f"wheelhouse_version_mismatch:{pkg}")
    for pkg in sorted(set(observed.keys()) - set(expected.keys())):
        errors.append(f"wheelhouse_unexpected_package:{pkg}")
    return errors


def verify_locked_tool_and_artifact_digests(
    cfg: SmokeConfig,
    mode: str,
    *,
    require_root_owned_proof: bool = True,
) -> None:
    """Upfront P1-01 preflight verifying ALL tool, JAR, Native, SQL, and isolation proof digests BEFORE any allocation."""
    # 1. Verify host network-isolation proof for Layer 1 before touching PG/Redis/files.
    if mode in ("local", "1a", "1b", "1c"):
        if cfg.network_isolation is None or not cfg.network_isolation.loopback_only_enforced:
            raise ConfigError("missing_host_network_isolation_proof")
        proof_bytes, _ = verify_root_immutable_file(
            cfg.network_isolation.proof_file,
            label="network_isolation.proof_file",
            require_root_owned=require_root_owned_proof,
            forbid_current_user_write=require_root_owned_proof,
        )
        actual_proof_sha = hashlib.sha256(proof_bytes).hexdigest()
        if actual_proof_sha != cfg.network_isolation.expected_sha256:
            raise ConfigError("network_isolation_proof_sha256_mismatch")
        if cfg.network_isolation.forbid_container_sockets:
            for sock in (Path("/var/run/docker.sock"), Path("/run/containerd/containerd.sock")):
                if sock.exists():
                    raise ConfigError("forbidden_container_socket_present_on_l1_host")

    # 2. Verify every required pinned tool binary SHA-256 upfront.
    tools_to_check: list[ToolSpec] = []
    if mode in ("local", "1a", "1b", "1c"):
        for t in (cfg.java_tool, cfg.psql_tool, cfg.sh_tool, cfg.systemd_run_tool, cfg.systemctl_tool):
            if t is not None:
                tools_to_check.append(t)
    elif mode == "2a" and cfg.static_gate is not None:
        for t in (
            cfg.static_gate.helm_tool,
            cfg.static_gate.kubeconform_tool,
            cfg.static_gate.caddy_tool,
            cfg.static_gate.openssl_tool,
        ):
            if t is not None:
                tools_to_check.append(t)
    elif mode == "2b":
        for t in (cfg.systemd_run_tool, cfg.systemctl_tool):
            if t is not None:
                tools_to_check.append(t)

    for tool in tools_to_check:
        actual = compute_file_sha256(tool.path)
        if actual != tool.sha256:
            raise ConfigError(f"tool_sha256_mismatch:{tool.name}")

    # 3. Verify target/source JARs, Native CLI, cli_assets_dir, and migration SQL samples upfront.
    if mode in ("local", "1a", "1b", "1c"):
        assert cfg.target_jar is not None and cfg.target_native_cli is not None
        if compute_file_sha256(cfg.target_jar.path) != cfg.target_jar.sha256:
            raise ConfigError("target_jar_sha256_mismatch")
        if compute_file_sha256(cfg.target_native_cli.path) != cfg.target_native_cli.sha256:
            raise ConfigError("target_native_cli_sha256_mismatch")
        if cfg.target_jar.cli_assets_dir is not None:
            validate_cli_assets_dir(
                cfg.target_jar.cli_assets_dir,
                expected_version=cfg.target_jar.version,
                expected_protocol=cfg.target_jar.protocol,
                expected_host_sha256=cfg.target_native_cli.sha256,
            )
        if mode in ("local", "1a") and cfg.migration is not None:
            if cfg.migration.source_jar is not None:
                if compute_file_sha256(cfg.migration.source_jar.path) != cfg.migration.source_jar.sha256:
                    raise ConfigError("source_jar_sha256_mismatch")
            if cfg.migration.mode == "a":
                verify_sample_a_sql_bundle(cfg.migration, require_non_writable=require_root_owned_proof)
            elif (
                cfg.migration.mode == "b"
                and cfg.migration.b_h3_directive_generator is not None
                and cfg.migration.b_h3_directive_generator_sha256 is not None
            ):
                if compute_file_sha256(cfg.migration.b_h3_directive_generator) != cfg.migration.b_h3_directive_generator_sha256:
                    raise ConfigError("b_h3_directive_generator_sha256_mismatch")

    # 4. Verify 2B artifacts upfront (host kubeconfig, distinct H3 kubeconfig, H3 policy SHA-256, CA & WS token file).
    if mode == "2b" and cfg.rolling_cluster is not None:
        rc = cfg.rolling_cluster
        if compute_file_sha256(rc.h3_executor_path) != rc.h3_executor_sha256:
            raise ConfigError("h3_executor_sha256_mismatch")
        if compute_file_sha256(rc.kubeconfig_path) != rc.kubeconfig_sha256:
            raise ConfigError("kubeconfig_sha256_mismatch")
        if rc.h3_kubeconfig_path is None or rc.h3_kubeconfig_sha256 is None:
            raise ConfigError("2b_missing_h3_kubeconfig")
        if compute_file_sha256(rc.h3_kubeconfig_path) != rc.h3_kubeconfig_sha256:
            raise ConfigError("h3_kubeconfig_sha256_mismatch")
        if compute_file_sha256(rc.edge_ca_cert_path) != rc.edge_ca_cert_sha256:
            raise ConfigError("edge_ca_cert_sha256_mismatch")
        if rc.h3_host_policy_path is None or rc.h3_host_policy_sha256 is None:
            raise ConfigError("2b_missing_h3_host_policy_or_sha256")
        if compute_file_sha256(rc.h3_host_policy_path) != rc.h3_host_policy_sha256:
            raise ConfigError("h3_host_policy_sha256_mismatch")
        if rc.edge_ws_bearer_token_file is None:
            raise ConfigError("2b_missing_edge_ws_bearer_token_file")
        read_secret_file(rc.edge_ws_bearer_token_file)


def validate_cli_assets_dir(
    assets_dir: Path,
    *,
    expected_version: str,
    expected_protocol: str,
    expected_host_sha256: str,
    host_target: str = "linux-x64",
) -> dict[str, Any]:
    """Validate staged CLI assets dir matching CloudEnvironmentConnect.kt:339-489."""
    _require_semver(expected_version, "expected_version")
    _require_semver(expected_protocol, "expected_protocol")
    _require_sha256(expected_host_sha256, "expected_host_sha256")
    if host_target not in REQUIRED_CLI_TARGETS:
        raise ConfigError(f"unsupported_host_target:{host_target}")

    if not assets_dir.is_dir() or assets_dir.is_symlink():
        raise ConfigError("cli_assets_dir_not_real_directory")
    check_no_symlinks_in_ancestors(assets_dir)

    for entry in assets_dir.iterdir():
        if entry.is_symlink():
            raise ConfigError(f"cli_assets_symlink_rejected:{entry.name}")

    manifest_path = assets_dir / "manifest.json"
    if not manifest_path.is_file():
        raise ConfigError("cli_assets_manifest_missing")

    try:
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise ConfigError("cli_assets_manifest_invalid_json") from exc

    if not isinstance(manifest, dict):
        raise ConfigError("cli_assets_manifest_not_object")
    if manifest.get("schema_version") != 2 and manifest.get("schemaVersion") != 2:
        raise ConfigError("cli_assets_manifest_schema_not_2")
    ver = manifest.get("version")
    proto = manifest.get("business_protocol") or manifest.get("businessProtocol")
    if ver != expected_version:
        raise ConfigError("cli_assets_manifest_version_mismatch")
    if proto != expected_protocol:
        raise ConfigError("cli_assets_manifest_protocol_mismatch")
    static_url = manifest.get("static_base_url") or manifest.get("staticBaseUrl")
    if static_url:
        raise ConfigError("cli_assets_manifest_forbids_static_base_url")

    targets = manifest.get("targets")
    if not isinstance(targets, dict) or set(targets.keys()) != set(REQUIRED_CLI_TARGETS):
        raise ConfigError("cli_assets_manifest_targets_incomplete")

    for label in REQUIRED_CLI_TARGETS:
        spec = targets[label]
        if not isinstance(spec, dict):
            raise ConfigError(f"cli_assets_target_invalid:{label}")
        suffix = ".exe" if label == "windows-x64" else ""
        canonical = f"kodex-{expected_version}-{label}{suffix}"
        expected_path = f"/downloads/cli/{canonical}"
        if spec.get("path") != expected_path:
            raise ConfigError(f"cli_assets_target_path_mismatch:{label}")
        size = spec.get("size")
        if isinstance(size, bool) or not isinstance(size, int) or size <= 0 or size > 256 * 1024 * 1024:
            raise ConfigError(f"cli_assets_target_size_invalid:{label}")
        sha = spec.get("sha256")
        if not isinstance(sha, str) or not SHA256_RE.match(sha):
            raise ConfigError(f"cli_assets_target_sha_invalid:{label}")

        variants = [
            assets_dir / name
            for name in (canonical, f"{canonical}.gz", f"{canonical}.zst")
            if (assets_dir / name).exists()
        ]
        if len(variants) > 1:
            raise ConfigError(f"cli_assets_multi_variant_rejected:{label}")

    host_suffix = ".exe" if host_target == "windows-x64" else ""
    host_canonical = f"kodex-{expected_version}-{host_target}{host_suffix}"
    host_variants = [
        assets_dir / name
        for name in (host_canonical, f"{host_canonical}.gz", f"{host_canonical}.zst")
        if (assets_dir / name).exists()
    ]
    if len(host_variants) != 1:
        raise ConfigError(f"cli_assets_host_binary_count_invalid:{len(host_variants)}")
    host_file = host_variants[0]
    if host_file.name.endswith(".zst"):
        raise ConfigError("cli_assets_zst_unsupported_offline")
    hasher = hashlib.sha256()
    decoded_size = 0
    if host_file.name.endswith(".gz"):
        with gzip.open(host_file, "rb") as fh:
            while True:
                chunk = fh.read(65536)
                if not chunk:
                    break
                decoded_size += len(chunk)
                hasher.update(chunk)
    else:
        with host_file.open("rb") as fh:
            while True:
                chunk = fh.read(65536)
                if not chunk:
                    break
                decoded_size += len(chunk)
                hasher.update(chunk)
    actual_sha = hasher.hexdigest()
    manifest_target = targets[host_target]
    if decoded_size != manifest_target["size"]:
        raise ConfigError("cli_assets_decoded_size_mismatch")
    if actual_sha != manifest_target["sha256"] or actual_sha != expected_host_sha256:
        raise ConfigError("cli_assets_decoded_sha256_mismatch")
    return manifest


def build_clean_env(
    base_env: Mapping[str, str] | None,
    *,
    home_dir: Path,
    kodex_home: Path,
    auth_config: Path,
    xdg_config: Path,
    xdg_cache: Path,
    xdg_data: Path,
    tmp_dir: Path,
    role: str = "cli",
    path_dirs: Sequence[str] = ("/usr/bin", "/bin"),
    allow_insecure_loopback: bool = True,
    extra: Mapping[str, str] | None = None,
) -> dict[str, str]:
    """Construct a strict per-role allowlisted environment (P2-02: zero ambient or cross-role leakage)."""
    _ = base_env
    if role not in ROLE_EXTRA_ALLOWED_ENV_KEYS:
        raise ConfigError(f"unknown_env_role:{role}")
    for p_dir in path_dirs:
        if not os.path.isabs(p_dir):
            raise ConfigError("path_entry_must_be_absolute")
    env: dict[str, str] = {
        "PATH": ":".join(path_dirs),
        "LANG": "C.UTF-8",
        "LC_ALL": "C.UTF-8",
        "TZ": "UTC",
        "HOME": str(home_dir),
        "KODEX_HOME": str(kodex_home),
        "KODEX_AUTH_CONFIG": str(auth_config),
        "XDG_CONFIG_HOME": str(xdg_config),
        "XDG_CACHE_HOME": str(xdg_cache),
        "XDG_DATA_HOME": str(xdg_data),
        "TMPDIR": str(tmp_dir),
    }
    allowed_extra = ROLE_EXTRA_ALLOWED_ENV_KEYS[role]
    if allow_insecure_loopback:
        if "KODEX_ALLOW_INSECURE_LOOPBACK" not in allowed_extra:
            raise ConfigError(f"loopback_env_forbidden_for_role:{role}")
        env["KODEX_ALLOW_INSECURE_LOOPBACK"] = "1"
    if extra:
        for k, v in extra.items():
            if k not in allowed_extra:
                raise ConfigError(f"env_key_not_allowlisted_for_role:{role}:{k}")
            env[k] = str(v)
    return env


def build_systemd_wrapper_env(ambient_env: Mapping[str, str] | None = None) -> dict[str, str]:
    """Build minimal clean environment for outer `systemd-run --user` (closes P1-01)."""
    src = os.environ if ambient_env is None else ambient_env
    env: dict[str, str] = {
        "PATH": "/usr/bin:/bin",
        "LANG": "C.UTF-8",
        "LC_ALL": "C.UTF-8",
        "TZ": "UTC",
    }
    for key in ("XDG_RUNTIME_DIR", "DBUS_SESSION_BUS_ADDRESS"):
        val = src.get(key)
        if val and isinstance(val, str):
            env[key] = val
    return env


def verify_env_is_clean(env: Mapping[str, str], *, role: str = "cli") -> list[str]:
    """Strict allowlist audit verifying ONLY base + role-permitted keys exist in `env` (closes P2-02)."""
    if role not in ROLE_EXTRA_ALLOWED_ENV_KEYS:
        return [f"unknown_role:{role}"]
    allowed = BASE_ALLOWED_ENV_KEYS | ROLE_EXTRA_ALLOWED_ENV_KEYS[role]
    violations: list[str] = []
    for k in env:
        if k in allowed:
            continue
        if k in FORBIDDEN_ENV_EXACT or k.lower() in FORBIDDEN_ENV_EXACT:
            violations.append(f"forbidden_env:{k}")
        elif any(k.upper().startswith(pref) for pref in FORBIDDEN_ENV_PREFIXES):
            violations.append(f"forbidden_prefix_env:{k}")
        else:
            violations.append(f"non_allowlisted_env:{k}")
    return sorted(violations)


def _parse_tool(raw: Any, name: str) -> ToolSpec:
    if not isinstance(raw, Mapping):
        raise ConfigError(f"tool_not_object:{name}")
    path = _require_abs_path(
        _require_non_empty_str(raw, "path", f"tools.{name}"),
        f"tools.{name}.path",
        allow_prod_tokens=True,
    )
    version = _require_non_empty_str(raw, "expected_version", f"tools.{name}")
    sha = _require_sha256(_require_non_empty_str(raw, "sha256", f"tools.{name}"), f"tools.{name}.sha256")
    return ToolSpec(name=name, path=path, expected_version=version, sha256=sha)


def _parse_artifact(raw: Any, ctx: str) -> ArtifactSpec:
    if not isinstance(raw, Mapping):
        raise ConfigError(f"artifact_not_object:{ctx}")
    path = _require_abs_path(_require_non_empty_str(raw, "path", ctx), f"{ctx}.path")
    version = _require_semver(_require_non_empty_str(raw, "version", ctx), f"{ctx}.version")
    protocol = _require_semver(_require_non_empty_str(raw, "protocol", ctx), f"{ctx}.protocol")
    if protocol != version:
        raise ConfigError(f"version_protocol_mismatch:{ctx}")
    sha256 = _require_sha256(_require_non_empty_str(raw, "sha256", ctx), f"{ctx}.sha256")
    cli_assets_raw = raw.get("cli_assets_dir")
    cli_assets_dir = (
        _require_abs_path(cli_assets_raw, f"{ctx}.cli_assets_dir")
        if isinstance(cli_assets_raw, str) and cli_assets_raw.strip()
        else None
    )
    embedded_cli_jar = _require_strict_bool(raw, "embedded_cli_jar", ctx, default=False)
    return ArtifactSpec(
        path=path,
        version=version,
        protocol=protocol,
        sha256=sha256,
        cli_assets_dir=cli_assets_dir,
        embedded_cli_jar=embedded_cli_jar,
    )


def _parse_postgres(raw: Any) -> PostgresConfigSpec:
    if not isinstance(raw, Mapping):
        raise ConfigError("postgres_not_object")
    host = _require_non_empty_str(raw, "host", "postgres")
    if host not in LOOPBACK_HOSTS:
        raise ConfigError("postgres_host_not_loopback")
    port = _require_strict_int(raw, "port", "postgres", min_val=1, max_val=65535)
    database = _require_non_empty_str(raw, "database", "postgres")
    if not IDENT_RE.match(database):
        raise ConfigError("postgres_database_invalid")
    hit = is_forbidden_target_value(database)
    if hit or database.lower() == "kodex":
        raise ConfigError("postgres_database_forbidden_shared_or_prod")
    sys_id = _require_non_empty_str(raw, "expected_system_identifier", "postgres")
    db_oid = _require_strict_int(raw, "expected_db_oid", "postgres", min_val=1)
    maint_user = _require_non_empty_str(raw, "maint_user", "postgres")
    app_user = _require_non_empty_str(raw, "app_user", "postgres")
    ro_user = _require_non_empty_str(raw, "ro_user", "postgres")
    if len({maint_user, app_user, ro_user}) != 3:
        raise ConfigError("postgres_roles_must_be_distinct")
    if ro_user != "kodex_sql_ro":
        raise ConfigError("postgres_ro_user_must_be_kodex_sql_ro")
    if maint_user.lower() in ("postgres", "root", "admin"):
        raise ConfigError("postgres_maint_user_forbids_superuser")
    maint_pw = _require_abs_path(_require_non_empty_str(raw, "maint_password_file", "postgres"), "postgres.maint_password_file")
    app_pw = _require_abs_path(_require_non_empty_str(raw, "app_password_file", "postgres"), "postgres.app_password_file")
    ro_pw = _require_abs_path(_require_non_empty_str(raw, "ro_password_file", "postgres"), "postgres.ro_password_file")
    b_view_owner = raw.get("b_view_owner_role")
    if b_view_owner is not None:
        if not isinstance(b_view_owner, str) or not IDENT_RE.match(b_view_owner.strip()):
            raise ConfigError("postgres_b_view_owner_role_invalid")
        b_view_owner = b_view_owner.strip()
    return PostgresConfigSpec(
        host=host,
        port=port,
        database=database,
        expected_system_identifier=sys_id,
        expected_db_oid=db_oid,
        maint_user=maint_user,
        maint_password_file=maint_pw,
        app_user=app_user,
        app_password_file=app_pw,
        ro_user=ro_user,
        ro_password_file=ro_pw,
        b_view_owner_role=b_view_owner,
    )


def _parse_redis(raw: Any) -> RedisConfigSpec:
    if not isinstance(raw, Mapping):
        raise ConfigError("redis_not_object")
    uri = _require_non_empty_str(raw, "uri", "redis")
    parsed = urlparse(uri)
    if parsed.scheme not in ("redis", "rediss"):
        raise ConfigError("redis_uri_scheme_invalid")
    if parsed.hostname not in LOOPBACK_HOSTS:
        raise ConfigError("redis_host_not_loopback")
    if parsed.password is not None:
        raise ConfigError("redis_uri_inline_password_forbidden")
    run_id = _require_non_empty_str(raw, "expected_run_id", "redis")
    # P1-07: ACL user is mandatory for dedicated smoke Redis exclusivity.
    acl_user = _require_non_empty_str(raw, "acl_user", "redis")
    pw_raw = raw.get("password_file")
    pw_file = _require_abs_path(pw_raw, "redis.password_file") if isinstance(pw_raw, str) and pw_raw.strip() else None
    return RedisConfigSpec(uri=uri, expected_run_id=run_id, acl_user=acl_user, password_file=pw_file)


def _parse_static_gate(raw: Any) -> StaticGateConfigSpec:
    if not isinstance(raw, Mapping):
        raise ConfigError("static_gate_not_object")
    chart_root = _require_abs_path(_require_non_empty_str(raw, "helm_chart_root", "static_gate"), "static_gate.helm_chart_root")
    schema_dir = _require_abs_path(_require_non_empty_str(raw, "local_schema_dir", "static_gate"), "static_gate.local_schema_dir")
    k8s_version = _require_semver(_require_non_empty_str(raw, "k8s_version", "static_gate"), "static_gate.k8s_version")
    tools = raw.get("tools")
    if not isinstance(tools, Mapping):
        raise ConfigError("static_gate_tools_not_object")
    helm_tool = _parse_tool(tools.get("helm"), "helm")
    kubeconform_tool = _parse_tool(tools.get("kubeconform"), "kubeconform")
    caddy_tool = _parse_tool(tools.get("caddy"), "caddy")
    if caddy_tool.expected_version != "2.11.7":
        raise ConfigError("static_gate_caddy_version_must_be_2_11_7")
    openssl_raw = tools.get("openssl")
    openssl_tool = _parse_tool(openssl_raw, "openssl") if isinstance(openssl_raw, Mapping) else None
    iso_ns = _require_non_empty_str(raw, "isolated_namespace", "static_gate")
    if iso_ns == "kodex" or is_forbidden_target_value(iso_ns):
        raise ConfigError("static_gate_namespace_not_isolated")
    matrices_raw = raw.get("release_matrices") or []
    if not isinstance(matrices_raw, list):
        raise ConfigError("static_gate_release_matrices_not_list")
    forbidden_raw = raw.get("forbidden_markers") or [
        "kodex.stream0.top",
        "assets.kodex.stream0.top",
        "ghcr.io/stream29",
        "xiaoxin",
    ]
    if not isinstance(forbidden_raw, list) or not all(isinstance(x, str) and x for x in forbidden_raw):
        raise ConfigError("static_gate_forbidden_markers_invalid")

    exp_sni = _require_non_empty_str(raw, "expected_isolated_sni", "static_gate")
    if is_forbidden_target_value(exp_sni) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9.-]{1,252}", exp_sni):
        raise ConfigError("static_gate_isolated_sni_invalid")
    exp_proxy_cidr = _require_non_empty_str(raw, "expected_isolated_trusted_proxy_cidr", "static_gate")
    try:
        ipaddress.ip_network(exp_proxy_cidr, strict=False)
    except ValueError as exc:
        raise ConfigError("static_gate_isolated_trusted_proxy_cidr_invalid") from exc
    pub_host_raw = raw.get("expected_isolated_public_host")
    if pub_host_raw is None:
        exp_pub_host = exp_sni
    elif isinstance(pub_host_raw, str) and pub_host_raw.strip():
        exp_pub_host = pub_host_raw.strip()
    else:
        raise ConfigError("static_gate_isolated_public_host_invalid")
    if is_forbidden_target_value(exp_pub_host) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9.-]{1,252}", exp_pub_host):
        raise ConfigError("static_gate_isolated_public_host_invalid")

    pub_port_raw = raw.get("expected_isolated_public_port", 443)
    if isinstance(pub_port_raw, bool) or not isinstance(pub_port_raw, int) or not (1 <= pub_port_raw <= 65535):
        raise ConfigError("static_gate_isolated_public_port_invalid")
    up_port_raw = raw.get("expected_upstream_port", 8443)
    if isinstance(up_port_raw, bool) or not isinstance(up_port_raw, int) or not (1 <= up_port_raw <= 65535):
        raise ConfigError("static_gate_upstream_port_invalid")

    return StaticGateConfigSpec(
        helm_chart_root=chart_root,
        local_schema_dir=schema_dir,
        k8s_version=k8s_version,
        helm_tool=helm_tool,
        kubeconform_tool=kubeconform_tool,
        caddy_tool=caddy_tool,
        openssl_tool=openssl_tool,
        isolated_namespace=iso_ns,
        release_matrices=tuple(matrices_raw),
        forbidden_markers=tuple(forbidden_raw),
        expected_isolated_sni=exp_sni,
        expected_isolated_trusted_proxy_cidr=exp_proxy_cidr,
        expected_isolated_public_host=exp_pub_host,
        expected_isolated_public_port=pub_port_raw,
        expected_upstream_port=up_port_raw,
    )


def _parse_rolling_cluster(raw: Any) -> RollingClusterConfigSpec:
    if not isinstance(raw, Mapping):
        raise ConfigError("rolling_cluster_not_object")
    approved = _require_strict_bool(raw, "explicit_approved", "rolling_cluster", default=False)
    kubeconfig = _require_abs_path(_require_non_empty_str(raw, "kubeconfig_path", "rolling_cluster"), "rolling_cluster.kubeconfig_path")
    kubeconfig_sha = _require_sha256(_require_non_empty_str(raw, "kubeconfig_sha256", "rolling_cluster"), "rolling_cluster.kubeconfig_sha256")
    api_server = _require_non_empty_str(raw, "expected_api_server", "rolling_cluster")
    if is_forbidden_target_value(api_server):
        raise ConfigError("rolling_cluster_api_server_forbidden")
    ca_sha = _require_sha256(_require_non_empty_str(raw, "expected_ca_sha256", "rolling_cluster"), "rolling_cluster.expected_ca_sha256")
    kube_user = _require_non_empty_str(raw, "expected_kube_user", "rolling_cluster")
    anchor_uid = _require_non_empty_str(raw, "expected_cluster_anchor_uid", "rolling_cluster")
    ns_prefix = _require_non_empty_str(raw, "namespace_prefix", "rolling_cluster")
    if not K8S_PREFIX_RE.match(ns_prefix):
        raise ConfigError("rolling_cluster_namespace_prefix_must_be_kodex_smoke")
    h3_path = _require_abs_path(_require_non_empty_str(raw, "h3_executor_path", "rolling_cluster"), "rolling_cluster.h3_executor_path")
    h3_sha = _require_sha256(_require_non_empty_str(raw, "h3_executor_sha256", "rolling_cluster"), "rolling_cluster.h3_executor_sha256")
    h3_pol_raw = raw.get("h3_host_policy_path")
    h3_pol = _require_abs_path(h3_pol_raw, "rolling_cluster.h3_host_policy_path") if isinstance(h3_pol_raw, str) and h3_pol_raw.strip() else None
    h3_pol_sha_raw = raw.get("h3_host_policy_sha256")
    h3_pol_sha = _require_sha256(h3_pol_sha_raw.strip(), "rolling_cluster.h3_host_policy_sha256") if isinstance(h3_pol_sha_raw, str) and h3_pol_sha_raw.strip() else None
    h3_plan_raw = raw.get("h3_plan_sha256")
    h3_plan = _require_sha256(h3_plan_raw.strip(), "rolling_cluster.h3_plan_sha256") if isinstance(h3_plan_raw, str) and h3_plan_raw.strip() else None

    h3_kc_raw = raw.get("h3_kubeconfig_path")
    h3_kc = _require_abs_path(h3_kc_raw, "rolling_cluster.h3_kubeconfig_path") if isinstance(h3_kc_raw, str) and h3_kc_raw.strip() else None
    h3_kc_sha_raw = raw.get("h3_kubeconfig_sha256")
    h3_kc_sha = _require_sha256(h3_kc_sha_raw.strip(), "rolling_cluster.h3_kubeconfig_sha256") if isinstance(h3_kc_sha_raw, str) and h3_kc_sha_raw.strip() else None
    h3_user_raw = raw.get("expected_h3_kube_user")
    h3_kube_user = h3_user_raw.strip() if isinstance(h3_user_raw, str) and h3_user_raw.strip() else None
    ws_tok_raw = raw.get("edge_ws_bearer_token_file")
    ws_tok_file = _require_abs_path(ws_tok_raw, "rolling_cluster.edge_ws_bearer_token_file") if isinstance(ws_tok_raw, str) and ws_tok_raw.strip() else None

    src_ver = _require_semver(_require_non_empty_str(raw, "source_version", "rolling_cluster"), "rolling_cluster.source_version")
    src_rt = _require_non_empty_str(raw, "source_runtime", "rolling_cluster")
    if src_rt not in ("frozen-aot", "jvm"):
        raise ConfigError("rolling_cluster_source_runtime_invalid")
    src_dig = _require_non_empty_str(raw, "source_image_digest", "rolling_cluster")
    src_arch_raw = raw.get("source_archive_sha256")
    src_arch = _require_sha256(src_arch_raw.strip(), "rolling_cluster.source_archive_sha256") if isinstance(src_arch_raw, str) and src_arch_raw.strip() else None
    if src_rt == "frozen-aot" and src_arch is None:
        raise ConfigError("rolling_cluster_missing_source_archive_sha256")
    tgt_ver = _require_semver(_require_non_empty_str(raw, "target_version", "rolling_cluster"), "rolling_cluster.target_version")
    tgt_rt = _require_non_empty_str(raw, "target_runtime", "rolling_cluster")
    if tgt_rt != "jvm":
        raise ConfigError("rolling_cluster_target_runtime_must_be_jvm")
    tgt_dig = _require_non_empty_str(raw, "target_image_digest", "rolling_cluster")
    for label, dig in (("source_image_digest", src_dig), ("target_image_digest", tgt_dig)):
        if not dig.startswith("sha256:") or not SHA256_RE.match(dig[7:]):
            raise ConfigError(f"rolling_cluster_invalid_digest:{label}")
    edge_url = _require_non_empty_str(raw, "trusted_edge_url", "rolling_cluster")
    if is_forbidden_target_value(edge_url) or not edge_url.startswith("https://"):
        raise ConfigError("rolling_cluster_edge_url_invalid")
    edge_ca = _require_abs_path(_require_non_empty_str(raw, "edge_ca_cert_path", "rolling_cluster"), "rolling_cluster.edge_ca_cert_path")
    edge_ca_sha = _require_sha256(_require_non_empty_str(raw, "edge_ca_cert_sha256", "rolling_cluster"), "rolling_cluster.edge_ca_cert_sha256")

    def _pos_float(key: str, default: float) -> float:
        v = raw.get(key, default)
        if isinstance(v, bool) or not isinstance(v, (int, float)) or v <= 0:
            raise ConfigError(f"rolling_cluster_invalid_float:{key}")
        return float(v)

    def _opt_str(key: str) -> str | None:
        v = raw.get(key)
        if v is None:
            return None
        if not isinstance(v, str) or not v.strip():
            raise ConfigError(f"rolling_cluster_invalid_str:{key}")
        return v.strip()

    def _opt_pos_int(key: str) -> int | None:
        v = raw.get(key)
        if v is None:
            return None
        if isinstance(v, bool) or not isinstance(v, int) or v <= 0:
            raise ConfigError(f"rolling_cluster_invalid_int:{key}")
        return v

    mat_sha = _opt_str("approval_material_sha256")
    if mat_sha is not None:
        _require_sha256(mat_sha, "rolling_cluster.approval_material_sha256")

    return RollingClusterConfigSpec(
        explicit_approved=approved,
        approval_id=_opt_str("approval_id"),
        approved_operator=_opt_str("approved_operator"),
        approval_expires_utc=_opt_str("approval_expires_utc"),
        approval_one_time_nonce=_opt_str("approval_one_time_nonce"),
        approval_material_sha256=mat_sha,
        approved_quota_max_pods=_opt_pos_int("approved_quota_max_pods"),
        approved_quota_max_memory_mib=_opt_pos_int("approved_quota_max_memory_mib"),
        kubeconfig_path=kubeconfig,
        kubeconfig_sha256=kubeconfig_sha,
        expected_api_server=api_server,
        expected_ca_sha256=ca_sha,
        expected_kube_user=kube_user,
        expected_cluster_anchor_uid=anchor_uid,
        namespace_prefix=ns_prefix,
        h3_executor_path=h3_path,
        h3_executor_sha256=h3_sha,
        h3_host_policy_path=h3_pol,
        h3_plan_sha256=h3_plan,
        source_version=src_ver,
        source_runtime=src_rt,
        source_image_digest=src_dig,
        source_archive_sha256=src_arch,
        target_version=tgt_ver,
        target_runtime=tgt_rt,
        target_image_digest=tgt_dig,
        trusted_edge_url=edge_url,
        edge_ca_cert_path=edge_ca,
        edge_ca_cert_sha256=edge_ca_sha,
        probe_interval_seconds=_pos_float("probe_interval_seconds", 1.0),
        projection_upper_seconds=_pos_float("projection_upper_seconds", 5.0),
        validate_upper_seconds=_pos_float("validate_upper_seconds", 2.0),
        reload_upper_seconds=_pos_float("reload_upper_seconds", 3.0),
        clock_skew_upper_seconds=_pos_float("clock_skew_upper_seconds", 2.0),
        h3_host_policy_sha256=h3_pol_sha,
        h3_kubeconfig_path=h3_kc,
        h3_kubeconfig_sha256=h3_kc_sha,
        expected_h3_kube_user=h3_kube_user,
        edge_ws_bearer_token_file=ws_tok_file,
    )


def _parse_migration(raw: Any) -> MigrationConfigSpec:
    if not isinstance(raw, Mapping):
        raise ConfigError("migration_not_object")
    mode = _require_non_empty_str(raw, "mode", "migration").lower()
    if mode not in ("a", "b"):
        raise ConfigError("migration_mode_invalid")
    sample_raw = raw.get("sample_dir")
    sample_dir = _require_abs_path(sample_raw, "migration.sample_dir") if isinstance(sample_raw, str) and sample_raw.strip() else None
    if sample_dir is not None and "_rolling-template" in str(sample_dir):
        raise ConfigError("migration_forbids_rolling_template")
    shas_raw = raw.get("sample_file_sha256s")
    if mode == "a":
        if not isinstance(shas_raw, Mapping) or not shas_raw:
            raise ConfigError("migration_sample_file_sha256s_required")
    elif shas_raw is None:
        shas_raw = {}
    if not isinstance(shas_raw, Mapping):
        raise ConfigError("migration_sample_file_sha256s_not_mapping")
    sample_shas = {
        str(k): _require_sha256(str(v).strip(), f"migration.sample_file_sha256s.{k}")
        for k, v in shas_raw.items()
    }
    if mode == "a":
        missing = sorted(set(REQUIRED_SAMPLE_A_SQL_FILES) - set(sample_shas.keys()))
        if missing:
            raise ConfigError(f"migration_sample_sha256_missing:{missing[0]}")
        extra = sorted(set(sample_shas.keys()) - set(REQUIRED_SAMPLE_A_SQL_FILES))
        if extra:
            raise ConfigError(f"migration_sample_sha256_unexpected:{extra[0]}")
    source_jar = _parse_artifact(raw["source_jar"], "migration.source_jar") if raw.get("source_jar") else None
    b_bundle_dir = (
        _require_abs_path(raw["b_bundle_dir"], "migration.b_bundle_dir")
        if isinstance(raw.get("b_bundle_dir"), str) and raw["b_bundle_dir"].strip()
        else None
    )
    b_bundle_sha = raw.get("b_bundle_sha256")
    if b_bundle_sha is not None:
        b_bundle_sha = _require_sha256(str(b_bundle_sha).strip(), "migration.b_bundle_sha256")
    b_gen = (
        _require_abs_path(raw["b_h3_directive_generator"], "migration.b_h3_directive_generator")
        if isinstance(raw.get("b_h3_directive_generator"), str) and raw["b_h3_directive_generator"].strip()
        else None
    )
    b_gen_sha_raw = raw.get("b_h3_directive_generator_sha256")
    b_gen_sha = (
        _require_sha256(str(b_gen_sha_raw).strip(), "migration.b_h3_directive_generator_sha256")
        if isinstance(b_gen_sha_raw, str) and b_gen_sha_raw.strip()
        else None
    )
    b_proj = (
        _require_abs_path(raw["b_projection_dir"], "migration.b_projection_dir")
        if isinstance(raw.get("b_projection_dir"), str) and raw["b_projection_dir"].strip()
        else None
    )
    b_edge = (
        _require_abs_path(raw["b_edge_sql_path"], "migration.b_edge_sql_path")
        if isinstance(raw.get("b_edge_sql_path"), str) and raw["b_edge_sql_path"].strip()
        else None
    )
    aux_raw = raw.get("b_r8_aux_schemas") or []
    if not isinstance(aux_raw, list) or not all(isinstance(s, str) and IDENT_RE.match(s) for s in aux_raw):
        raise ConfigError("migration_b_r8_aux_schemas_invalid")
    return MigrationConfigSpec(
        mode=mode,
        sample_dir=sample_dir,
        sample_file_sha256s=sample_shas,
        source_jar=source_jar,
        b_bundle_dir=b_bundle_dir,
        b_bundle_sha256=b_bundle_sha,
        b_h3_directive_generator=b_gen,
        b_h3_directive_generator_sha256=b_gen_sha,
        b_projection_dir=b_proj,
        b_edge_sql_path=b_edge,
        b_all_jar_projection_enabled=_require_strict_bool(raw, "b_all_jar_projection_enabled", "migration", default=False),
        b_r8_aux_schemas=tuple(aux_raw),
    )


def _parse_network_isolation(raw: Any) -> NetworkIsolationProofSpec:
    if not isinstance(raw, Mapping):
        raise ConfigError("network_isolation_not_object")
    proof_file = _require_abs_path(_require_non_empty_str(raw, "proof_file", "host.network_isolation"), "host.network_isolation.proof_file")
    expected_sha = _require_sha256(_require_non_empty_str(raw, "expected_sha256", "host.network_isolation"), "host.network_isolation.expected_sha256")
    loopback_enforced = _require_strict_bool(raw, "loopback_only_enforced", "host.network_isolation")
    if not loopback_enforced:
        raise ConfigError("network_isolation_loopback_only_must_be_true")
    forbid_sock = _require_strict_bool(raw, "forbid_container_sockets", "host.network_isolation", default=True)
    return NetworkIsolationProofSpec(
        proof_file=proof_file,
        expected_sha256=expected_sha,
        loopback_only_enforced=loopback_enforced,
        forbid_container_sockets=forbid_sock,
    )


def validate_config(
    raw: Mapping[str, Any],
    mode: str,
    *,
    config_path: Path | None = None,
    config_sha256: str | None = None,
    host_identity: HostIdentity | None = None,
    enforce_host_match: bool = True,
) -> SmokeConfig:
    """Validate read-only pre-provisioned configuration against U0 invariants."""
    if mode not in VALID_MODES:
        raise ConfigError(f"unsupported_mode:{mode}")
    if not isinstance(raw, Mapping):
        raise ConfigError("config_root_not_mapping")

    _reject_inline_secrets(raw)

    if raw.get("schema_version") != 1 or isinstance(raw.get("schema_version"), bool):
        raise ConfigError("config_schema_version_must_be_1")

    host_block = raw.get("host")
    if not isinstance(host_block, Mapping):
        raise ConfigError("missing_host_block")

    allowed_hostnames_raw = host_block.get("allowed_hostnames")
    if not isinstance(allowed_hostnames_raw, list) or not allowed_hostnames_raw:
        raise ConfigError("allowed_hostnames_empty")
    allowed_hostnames = tuple(str(h).strip() for h in allowed_hostnames_raw if isinstance(h, str) and h.strip())
    if len(allowed_hostnames) != len(allowed_hostnames_raw):
        raise ConfigError("allowed_hostnames_invalid_element")
    for h in allowed_hostnames:
        hit = is_forbidden_target_value(h)
        if hit:
            raise ConfigError(f"forbidden_hostname:{hit}")

    allowed_machine_ids_raw = host_block.get("allowed_machine_ids")
    if not isinstance(allowed_machine_ids_raw, list) or not allowed_machine_ids_raw:
        raise ConfigError("allowed_machine_ids_empty")
    allowed_machine_ids = tuple(str(m).strip() for m in allowed_machine_ids_raw if isinstance(m, str) and m.strip())

    allowed_user = _require_non_empty_str(host_block, "dedicated_user", "host")
    if allowed_user.lower() in ("root", "stream", "administrator"):
        raise ConfigError("dedicated_user_forbids_privileged_or_personal_account")
    allowed_uid = host_block.get("dedicated_uid")
    if allowed_uid is not None:
        allowed_uid = _require_strict_int(host_block, "dedicated_uid", "host", min_val=1)

    private_root = _require_abs_path(_require_non_empty_str(host_block, "private_root", "host"), "host.private_root")
    if private_root in (Path("/"), Path("/tmp"), Path("/var/tmp"), Path("/private/tmp")):
        raise ConfigError("private_root_forbids_shared_temp")

    # P1-01: Layer 1 ALWAYS enforces offline Linux amd64; config cannot turn it off!
    is_layer1 = mode in ("local", "1a", "1b", "1c")
    if "require_linux_amd64" in host_block:
        cfg_linux_flag = _require_strict_bool(host_block, "require_linux_amd64", "host")
        if is_layer1 and not cfg_linux_flag:
            raise ConfigError("layer1_cannot_disable_require_linux_amd64")
        require_linux_amd64 = True if is_layer1 else cfg_linux_flag
    else:
        require_linux_amd64 = is_layer1

    net_iso = (
        _parse_network_isolation(host_block["network_isolation"])
        if host_block.get("network_isolation") is not None
        else None
    )
    if is_layer1 and net_iso is None:
        raise ConfigError("layer1_requires_host_network_isolation_proof")

    systemd_prefix = str(host_block.get("systemd_unit_prefix", "kodex-smoke-")).strip()
    if not re.match(r"^[a-z0-9][a-z0-9_-]{2,31}-$", systemd_prefix):
        raise ConfigError("invalid_systemd_unit_prefix")

    if enforce_host_match:
        obs = host_identity or detect_host_identity()
        if obs.uid == 0 or obs.username == "root":
            raise ConfigError("running_as_root_forbidden")
        if is_forbidden_target_value(obs.hostname):
            raise ConfigError("observed_hostname_forbidden_boundary")
        if obs.hostname not in allowed_hostnames:
            raise ConfigError("host_identity_hostname_drift")
        if obs.machine_id not in allowed_machine_ids:
            raise ConfigError("host_identity_machine_id_drift")
        if obs.username != allowed_user:
            raise ConfigError("host_identity_user_drift")
        if allowed_uid is not None and obs.uid != allowed_uid:
            raise ConfigError("host_identity_uid_drift")
        if require_linux_amd64 and (obs.os_name != "linux" or obs.arch not in ("x86_64", "amd64")):
            raise ConfigError("layer1_requires_linux_amd64")

    budgets_out: dict[str, BudgetSpec] = {}
    budgets_raw = raw.get("budgets") or {}
    if not isinstance(budgets_raw, Mapping):
        raise ConfigError("budgets_not_mapping")
    for m, (def_t, def_w, def_c) in DEFAULT_BUDGETS.items():
        b_raw = budgets_raw.get(m, {})
        if not isinstance(b_raw, Mapping):
            raise ConfigError(f"budget_not_mapping:{m}")
        t_s = _require_strict_int(b_raw, "target_seconds", f"budgets.{m}", min_val=1) if "target_seconds" in b_raw else def_t
        w_s = _require_strict_int(b_raw, "work_deadline_seconds", f"budgets.{m}", min_val=1, max_val=def_w) if "work_deadline_seconds" in b_raw else def_w
        c_s = _require_strict_int(b_raw, "cleanup_deadline_seconds", f"budgets.{m}", min_val=1, max_val=def_c) if "cleanup_deadline_seconds" in b_raw else def_c
        budgets_out[m] = BudgetSpec(t_s, w_s, c_s)

    tools_raw = raw.get("tools") or {}
    if not isinstance(tools_raw, Mapping):
        raise ConfigError("tools_not_mapping")
    java_tool = _parse_tool(tools_raw["java"], "java") if "java" in tools_raw else None
    psql_tool = _parse_tool(tools_raw["psql"], "psql") if "psql" in tools_raw else None
    sh_tool = _parse_tool(tools_raw["sh"], "sh") if "sh" in tools_raw else None
    systemd_run_tool = _parse_tool(tools_raw["systemd_run"], "systemd_run") if "systemd_run" in tools_raw else None
    systemctl_tool = _parse_tool(tools_raw["systemctl"], "systemctl") if "systemctl" in tools_raw else None

    artifacts_raw = raw.get("artifacts") or {}
    if not isinstance(artifacts_raw, Mapping):
        raise ConfigError("artifacts_not_mapping")
    target_jar = _parse_artifact(artifacts_raw["target_jar"], "artifacts.target_jar") if "target_jar" in artifacts_raw else None
    target_native = (
        _parse_artifact(artifacts_raw["target_native_cli"], "artifacts.target_native_cli")
        if "target_native_cli" in artifacts_raw
        else None
    )

    pg_spec = _parse_postgres(raw["postgres"]) if raw.get("postgres") is not None else None
    redis_spec = _parse_redis(raw["redis"]) if raw.get("redis") is not None else None
    mig_spec = _parse_migration(raw["migration"]) if raw.get("migration") is not None else None
    static_spec = _parse_static_gate(raw["static_gate"]) if raw.get("static_gate") is not None else None
    cluster_spec = _parse_rolling_cluster(raw["rolling_cluster"]) if raw.get("rolling_cluster") is not None else None

    if is_layer1:
        for req_name, req_val in (
            ("tools.java", java_tool),
            ("tools.psql", psql_tool),
            ("tools.sh", sh_tool),
            ("tools.systemd_run", systemd_run_tool),
            ("tools.systemctl", systemctl_tool),
            ("artifacts.target_jar", target_jar),
            ("artifacts.target_native_cli", target_native),
            ("postgres", pg_spec),
            ("redis", redis_spec),
        ):
            if req_val is None:
                raise ConfigError(f"missing_required_config:{req_name}")
        if target_jar and target_native and target_jar.version != target_native.version:
            raise ConfigError("target_jar_native_version_mismatch")
        if target_jar and not target_jar.embedded_cli_jar and target_jar.cli_assets_dir is None:
            raise ConfigError("dev_jar_requires_cli_assets_dir")
        if mode in ("local", "1a") and mig_spec is None:
            raise ConfigError("missing_required_config:migration")

    if mode == "2a" and static_spec is None:
        raise ConfigError("missing_required_config:static_gate")

    if mode == "2b":
        if cluster_spec is None:
            raise ConfigError("missing_required_config:rolling_cluster")
        if systemd_run_tool is None or systemctl_tool is None:
            raise ConfigError("missing_required_config:systemd_tools")
        if not cluster_spec.explicit_approved:
            raise ConfigError("2b_requires_explicit_approved_true")
        for f_name, f_val in (
            ("approval_id", cluster_spec.approval_id),
            ("approved_operator", cluster_spec.approved_operator),
            ("approval_expires_utc", cluster_spec.approval_expires_utc),
            ("approval_one_time_nonce", cluster_spec.approval_one_time_nonce),
            ("approval_material_sha256", cluster_spec.approval_material_sha256),
            ("approved_quota_max_pods", cluster_spec.approved_quota_max_pods),
            ("approved_quota_max_memory_mib", cluster_spec.approved_quota_max_memory_mib),
            ("h3_host_policy_path", cluster_spec.h3_host_policy_path),
            ("h3_host_policy_sha256", cluster_spec.h3_host_policy_sha256),
            ("h3_plan_sha256", cluster_spec.h3_plan_sha256),
            ("h3_kubeconfig_path", cluster_spec.h3_kubeconfig_path),
            ("h3_kubeconfig_sha256", cluster_spec.h3_kubeconfig_sha256),
            ("expected_h3_kube_user", cluster_spec.expected_h3_kube_user),
            ("edge_ws_bearer_token_file", cluster_spec.edge_ws_bearer_token_file),
        ):
            if not f_val:
                raise ConfigError(f"2b_missing_approval_field:{f_name}")
        if (
            cluster_spec.h3_kubeconfig_path == cluster_spec.kubeconfig_path
            or cluster_spec.h3_kubeconfig_sha256 == cluster_spec.kubeconfig_sha256
            or cluster_spec.expected_h3_kube_user == cluster_spec.expected_kube_user
        ):
            raise ConfigError("2b_host_and_h3_kube_identities_must_be_distinct")

    return SmokeConfig(
        config_path=config_path,
        config_sha256=config_sha256,
        allowed_hostnames=allowed_hostnames,
        allowed_machine_ids=allowed_machine_ids,
        allowed_user=allowed_user,
        allowed_uid=allowed_uid,
        private_root=private_root,
        require_linux_amd64=require_linux_amd64,
        systemd_unit_prefix=systemd_prefix,
        network_isolation=net_iso,
        budgets=budgets_out,
        java_tool=java_tool,
        psql_tool=psql_tool,
        sh_tool=sh_tool,
        systemd_run_tool=systemd_run_tool,
        systemctl_tool=systemctl_tool,
        target_jar=target_jar,
        target_native_cli=target_native,
        postgres=pg_spec,
        redis=redis_spec,
        migration=mig_spec,
        static_gate=static_spec,
        rolling_cluster=cluster_spec,
    )


def load_readonly_config(
    config_path: Path,
    mode: str,
    *,
    trusted_config_root: Path | None = TRUSTED_CONFIG_ROOT,
    require_root_owned: bool = True,
    host_identity: HostIdentity | None = None,
    enforce_host_match: bool = True,
) -> SmokeConfig:
    """Load and validate a root-owned immutable config inside `trusted_config_root` (closes P1-01)."""
    raw_bytes, _st = verify_root_immutable_file(
        config_path,
        label="smoke_config",
        trusted_root=trusted_config_root,
        require_root_owned=require_root_owned,
        forbid_current_user_write=require_root_owned,
    )
    cfg_sha = hashlib.sha256(raw_bytes).hexdigest()
    text = raw_bytes.decode("utf-8")
    if config_path.suffix.lower() in (".yaml", ".yml"):
        try:
            import yaml
        except ImportError as exc:
            raise ConfigError("pyyaml_required_for_yaml_config") from exc
        raw = yaml.safe_load(text)
    else:
        try:
            raw = json.loads(text)
        except json.JSONDecodeError as exc:
            raise ConfigError("invalid_config_json") from exc
    return validate_config(
        raw,
        mode,
        config_path=config_path,
        config_sha256=cfg_sha,
        host_identity=host_identity,
        enforce_host_match=enforce_host_match,
    )
