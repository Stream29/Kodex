"""U0 single-slot lock, atomic non-secret recovery ledger, verified systemd service guard,
monotonic deadlines, full-subtree process supervision, and error-code-only persistence.

Closes P1-02, P1-03, P1-04, P1-05, and P1-14 (full machine payload capture):
- Real systemd service identity verification (`/proc/self/cgroup` + `systemctl --user show`
  properties + 32-hex `INVOCATION_ID`; never trusts env vars alone).
- `ExecStopPost` passes `--reclaim-active-ledger --reclaim-mode <mode>` against the sole trusted
  slot ledger (never an arbitrary path).
- Strict ledger typing (`isinstance(x, bool)`, full-write `os.write` loop, host/uid/mode/unit
  binding check on load, exact directory `dev:ino` + owner + marker verification on reclaim).
- Complete process-group supervision (`_children` never drops a live child on signal/timeout;
  `terminate_all` verifies full process-group death via `os.killpg(pgid, 0)` -> `ESRCH`, returning
  explicit failures that BLOCK destructive cleanup when any writer remains alive!).
- Strict error-code sanitization: ledger & final summary NEVER persist raw `str(exc)`, stderr,
  SQL text, request bodies, arbitrary paths, or unknown tokens!
- Separate `run_capture_payload` for full machine payloads (e.g. `helm template` YAML) that fails
  closed on overflow instead of silently truncating at 32 KiB.
"""

from __future__ import annotations

import ctypes
import fcntl
import json
import math
import os
import re
import secrets
import shlex
import signal
import stat
import struct
import subprocess
import sys
import time
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable, Iterable, Mapping, Sequence

from . import SYSTEMD_MANAGED_MODES, VALID_MODES
from .config import FORBIDDEN_CREDENTIAL_KEY_NAMES, RUN_ID_RE, ConfigError, check_no_symlinks_in_ancestors

LEDGER_SCHEMA_VERSION = 1
INVOCATION_ID_RE = re.compile(r"^[0-9a-f]{32}$")
SAFE_ERROR_CODE_RE = re.compile(r"^[a-zA-Z0-9][a-zA-Z0-9_.:-]{0,127}$")

FORBIDDEN_LEDGER_KEYS = FORBIDDEN_CREDENTIAL_KEY_NAMES | frozenset(
    {
        "raw_output",
        "stdout",
        "stderr",
        "body",
        "request_body",
        "response_body",
        "prompt",
        "private_dir_contents",
        "auth_yml",
    }
)

RESOURCE_KINDS = frozenset(
    {
        "pg_schema",
        "pg_aux_schema",
        "redis_family",
        "k8s_namespace",
        "private_dir",
        "target_bin",
    }
)

LEDGER_STATES = frozenset({"INTENT", "ACTIVE", "CLEANING", "CLEANED", "QUARANTINED"})
RESOURCE_STATES = frozenset({"INTENT", "ACQUIRED", "CLEANED", "UNKNOWN_QUARANTINED"})


class LedgerError(RuntimeError):
    """Base error for recovery ledger integrity or lifecycle violations."""


class QuarantinedLedgerError(LedgerError):
    """Raised when an unsettled ledger has unknown/drifted ownership and blocks new runs."""


class SlotBusyError(LedgerError):
    """Raised when the single-slot exclusive lock is already held."""


class DeadlineExceededError(TimeoutError):
    """Raised when the monotonic work or cleanup deadline is exceeded."""


class InterruptedRunError(RuntimeError):
    """Raised when SIGTERM/SIGINT aborts active smoke work cleanly."""


class BlockedPrerequisiteError(RuntimeError):
    """Raised when an honest prerequisite (e.g. U3-B All+JAR projection or 2B approval) is absent."""


class PayloadTruncatedError(RuntimeError):
    """Raised when a full machine payload exceeds its configured byte budget (closes P1-14)."""


def generate_run_id() -> str:
    """Generate a random 128-bit lowercase hexadecimal run identifier `r`."""
    return secrets.token_hex(16)


def enforce_private_umask() -> int:
    """Enforce umask 077 for the smoke process and return previous umask."""
    return os.umask(0o077)


def _utc_now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _fsync_dir(directory: Path) -> None:
    fd = os.open(str(directory), os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def _write_all_fd(fd: int, data: bytes) -> None:
    """Write every byte to `fd` or fail closed on short/zero write (closes P1-03)."""
    view = memoryview(data)
    total = 0
    while total < len(view):
        written = os.write(fd, view[total:])
        if written <= 0:
            raise LedgerError("short_write_zero_bytes")
        total += written
    if total != len(data):
        raise LedgerError("short_write_incomplete")


CONTROLLED_HARNESS_EXCEPTION_TYPES: frozenset[str] = frozenset(
    {
        "ConfigError",
        "LedgerError",
        "SlotBusyError",
        "QuarantinedLedgerError",
        "DeadlineExceededError",
        "PayloadTruncatedError",
        "InterruptedRunError",
        "BlockedPrerequisiteError",
        "StackError",
        "MigrationError",
        "MigrationFenceError",
        "LifecycleSmokeError",
        "StaticGateError",
        "RollingClusterError",
        "StubServerError",
    }
)

ALLOWED_STDLIB_EXCEPTION_NAMES: frozenset[str] = frozenset(
    {
        "RuntimeError",
        "ValueError",
        "TypeError",
        "KeyError",
        "OSError",
        "TimeoutError",
        "PermissionError",
        "FileNotFoundError",
        "ConnectionError",
        "BrokenPipeError",
        "EOFError",
        "UnicodeDecodeError",
        "JSONDecodeError",
    }
)

ALLOWED_RESOURCE_ENTRY_IDS: frozenset[str] = frozenset(
    {
        "pg_primary_schema",
        "pg_aux_r8_stage",
        "pg_aux_r8_view",
        "redis_owned_families",
        "k8s_smoke_namespace",
        "private_run_dir",
        "private_tmp_dir",
        "private_target_bin",
        "reclaim_tls_dir",
    }
)

# Closed finite error-code enum (P1-05): ZERO open prefixes, ZERO arbitrary colon suffixes!
ALLOWED_ERROR_EXACT_CODES: frozenset[str] = frozenset(
    {
        "internal_error",
        "primary_error",
        "cleanup_error",
        "residual_error",
        "redacted_error_code",
        "unknown_err",
        "blocked",
        "quarantined",
        "quarantined_unknown",
        "reclaim_failed",
        "reclaim_exception",
        "reclaim_refused",
        "reclaim_incomplete",
        "uncleaned_resources_remain",
        "slot_busy",
        "smoke_slot_already_locked",
        "symlink_slot_lock_refused",
        "namespace_leak",
        "unsettled_ledger_present",
        "unsettled_ledger_blocks_slot",
        "unsettled_ledger_reclaim_failed",
        "previous_ledger_quarantined",
        "corrupt_unsettled_ledger",
        "symlink_ledger_file",
        "malformed_ledger_root",
        "invalid_ledger_schema",
        "ledger_not_retired",
        "ledger_host_id_mismatch",
        "ledger_owner_uid_mismatch",
        "ledger_mode_mismatch",
        "ledger_run_id_mismatch",
        "ledger_systemd_unit_mismatch",
        "ledger_child_pgids_missing",
        "ledger_child_pgids_invalid",
        "ledger_executor_pid_invalid",
        "child_pgid_persist_failed",
        "reclaim_tls_dir_unverified_existing_entry",
        "live_children_remain",
        "child_group_still_alive",
        "stop_child_failed",
        "process_group_refused_exit",
        "backend_stop_failed",
        "backend_drain_timeout",
        "backend_unclean_exit",
        "stub_stop_failed",
        "stub_thread_still_alive",
        "outer_cleanup_error",
        "unsupported_resource_kind",
        "dir_removed",
        "dir_already_absent",
        "dir_parent_mismatch",
        "dir_exact_name_mismatch",
        "dir_is_symlink",
        "dir_ancestor_symlink",
        "dir_not_directory",
        "dir_owner_uid_mismatch",
        "dir_owner_marker_missing",
        "dir_owner_marker_untrusted",
        "dir_outside_private_root",
        "refusing_takeover_existing_dir",
        "writers_verified_stopped",
        "writers_stop_proof_missing",
        "writers_still_alive_skipping_destructive_reclaim",
        "quarantined_ledger_requires_fresh_writer_stop_proof",
        "quarantined_ledger_ownership_or_drift_blocks_recovery",
        "cleanup_deadline_exceeded",
        "cleanup_budget_exhausted",
        "cleanup_clock_anomaly_refused",
        "work_deadline_exceeded",
        "recorded_executor_pid_missing",
        "recorded_executor_pid_alive",
        "recorded_child_pgid_alive",
        "systemd_unit_still_active_for_prior_run",
        "systemctl_show_failed",
        "unmanaged_systemd_launch",
        "unmanaged_launch_missing_proc_cgroup",
        "pg_other_writers_still_connected",
        "pg_writer_check_failed",
        "pg_instance_or_db_identity_mismatch",
        "pg_config_unavailable_for_reclaim",
        "pg_endpoint_mismatch",
        "pg_preflight_failed",
        "pg_schema_name_not_derived_from_run_id",
        "pg_aux_schema_disabled_b_undelivered",
        "pg_aux_schema_missing_view_owner_role",
        "pg_aux_schema_forbidden_without_b_class",
        "pg_aux_schema_missing_b_migration_class",
        "pg_aux_schema_not_in_approved_pair",
        "pg_aux_schema_not_approved_in_config",
        "pg_drop_invalid_resource_kind",
        "pg_schema_marker_not_derived_from_run_identity",
        "pg_recorded_identity_missing",
        "pg_recorded_owner_mismatch",
        "pg_recorded_db_oid_mismatch",
        "pg_recorded_system_identifier_mismatch",
        "recorded_schema_oid_missing",
        "locked_schema_drop_refused",
        "post_drop_db_identity_drift",
        "schema_still_exists_after_drop",
        "dropped_and_verified",
        "redis_config_unavailable_for_reclaim",
        "redis_preflight_failed",
        "redis_config_run_id_mismatch",
        "redis_ledger_config_run_id_mismatch",
        "redis_acl_user_mismatch",
        "redis_ownership_refused",
        "redis_identity_drifted_mid_cleanup",
        "protected_shared_redis_keys_present",
        "unknown_residual_redis_keys",
        "runtime_instance_keys_not_expired",
        "redis_post_cleanup_failed",
        "redis_not_empty_after_cleanup",
        "redis_socket_timeout_failed",
        "redis_verified_empty",
        "rolling_cluster_config_unavailable",
        "recorded_namespace_uid_missing",
        "namespace_name_not_derived_from_run_id",
        "namespace_marker_not_derived_from_run_id",
        "recorded_cluster_anchor_uid_mismatch",
        "k8s_api_endpoint_mismatch",
        "tls_work_root_required_for_k8s_reclaim",
        "tls_work_root_missing",
        "tls_work_root_missing_ledger_owner_marker",
        "tls_work_root_owner_uid_mismatch",
        "kubeconfig_missing_for_reclaim",
        "pyyaml_missing_for_k8s_reclaim",
        "kubeconfig_invalid",
        "cluster_anchor_uid_drift",
        "namespace_already_absent",
        "namespace_delete_refused",
        "namespace_deleted_and_verified_absent",
        "namespace_still_terminating_at_cleanup_deadline",
        "no_budget_before_subprocess",
        "subprocess_timeout",
        "stdout_payload_exceeds_budget",
        "received_signal",
        "empty_oid_or_uid",
        "verified",
        "short_write_zero_bytes",
        "short_write_incomplete",
        "unsafe_raw_error_text",
        "unsafe_raw_error_item",
        "forbidden_persisted_field",
        "b_class_prerequisites_missing",
        "b_class_directive_missing",
        "b_class_directive_invalid_json",
        "b_class_directive_invalid",
        "b_class_not_enabled_for_execution_without_verified_bundle_contract",
        "u3_b_blocked",
        "u3_b_missing_directive_json",
        "u3_b_projection_rejected",
        "u3_b_awaits_colanded_0_24_0_artifact_and_r2b_orchestration",
        "2a_manifest_violation",
        "2a_caddyfile_invalid",
        "2a_helm_lint_failed",
        "2a_helm_template_failed",
        "2a_kubeconform_failed",
        "2a_caddy_validate_failed",
        "2a_unverified_leftovers",
        "2a_tmp_cleanup_failed",
        "2a_primary_and_cleanup_failed",
        "2b_not_explicitly_approved",
        "2b_approval_expired",
        "2b_approval_operator_mismatch",
        "2b_approval_material_sha256_mismatch",
        "2b_approval_nonce_already_consumed",
        "2b_nonce_store_symlink_rejected",
        "2b_nonce_store_corrupt",
        "2b_nonce_store_malformed",
        "2b_server_identity_check_failed",
        "2b_server_identity_not_distinct",
        "2b_domain_scope_isolation_unproven",
        "2b_baseline_bootstrap_protocol_undelivered",
        "2b_step10_precommit_handoff_undelivered",
        "2b_step10_deadline_drifted",
        "2b_step10_missing_h3_bridge_deadline_epoch",
        "2b_step10_h3_bridge_deadline_out_of_bounds",
        "2b_missing_required_execution_materials",
        "2b_h3_executor_or_policy_missing",
        "2b_h3_executor_sha256_mismatch",
        "2b_kubeconfig_missing",
        "2b_h3_preflight_invalid_json",
        "2b_h3_preflight_not_object",
        "2b_pre_rolling_baseline_not_green",
        "2b_pre_rolling_ws_baseline_not_green",
        "2b_missing_l7_probe_headers_evidence",
        "2b_missing_residual_evidence",
        "2b_ws_slot_evidence_unbound",
        "2b_clock_skew_inconsistent",
        "2b_first_hop_blocked",
        "2b_h3_preflight_failed",
        "2b_h3_preflight_binding_rejected",
        "2b_ssar_rejected",
        "2b_h3_ssar_rejected",
        "2b_cluster_anchor_uid_drift",
        "2b_edge_probe_failed_aborted_h3",
        "2b_edge_probe_invalid",
        "2b_h3_executor_failed",
        "2b_h3_bridge_deadline_mismatch",
        "2b_l7_headers_invalid",
        "2b_cluster_residuals_nonzero",
        "2b_probe_thread_still_alive",
        "2b_step10_window_never_frozen",
        "2b_prewrite_artifact_digest_drift",
        "2b_prewrite_namespace_drift",
        "2b_host_and_h3_kube_identities_must_be_distinct",
        "1a_source_baseline_seed_verification_failed",
        "1a_post_rollback_data_mismatch",
        "1a_prior_config_mismatch",
        "1a_rebind_failed",
        "1b_autocompact_invalid",
        "1b_sse_truncation_invalid",
        "1b_handoff_invalid",
        "1b_stub_anomaly",
        "1c_tenant_isolation_failed",
        "1c_acp_probe_invalid",
        "1c_reconnect_auth_identity_drift",
        "1c_reconnect_environment_id_drifted",
        "1c_missing_enrolled_environment_id",
        "dry_run_validate_mutually_exclusive_with_wrap_and_reclaim",
        "reclaim_mutually_exclusive_with_wrap",
        "reclaim_requires_reclaim_mode",
        "reclaim_forbids_positional_mode",
        "reclaim_mode_requires_reclaim_active_ledger",
        "missing_execution_mode",
        "tool_sha256_mismatch",
        "target_jar_sha256_mismatch",
        "target_native_cli_sha256_mismatch",
        "source_jar_sha256_mismatch",
        "network_isolation_proof_sha256_mismatch",
        "migration_sample_sha256_mismatch",
        "h3_executor_sha256_mismatch",
        "h3_host_policy_sha256_mismatch",
        "kubeconfig_sha256_mismatch",
        "h3_kubeconfig_sha256_mismatch",
        "edge_ca_cert_sha256_mismatch",
    }
)

ALLOWED_ERROR_ENUM_VALUES: frozenset[str] = (
    ALLOWED_ERROR_EXACT_CODES | CONTROLLED_HARNESS_EXCEPTION_TYPES | ALLOWED_STDLIB_EXCEPTION_NAMES
)


@dataclass(frozen=True)
class StructuredErrorMetadata:
    """Strictly typed fixed-enum error metadata with ZERO arbitrary string suffixes (closes P1-05)."""

    code: str
    exception_type: str | None = None

    def to_dict(self) -> dict[str, str | None]:
        if self.code not in ALLOWED_ERROR_ENUM_VALUES:
            raise LedgerError("unsafe_raw_error_text")
        if self.exception_type is not None and self.exception_type not in (
            CONTROLLED_HARNESS_EXCEPTION_TYPES | ALLOWED_STDLIB_EXCEPTION_NAMES
        ):
            raise LedgerError("unsafe_raw_error_text")
        return {
            "code": self.code,
            "exception_type": self.exception_type,
        }


def is_controlled_error_code(code: str, *, secrets_to_redact: Iterable[str] = ()) -> bool:
    """Return True ONLY if `code` is an exact member of the closed fixed error-code enum (closes P1-05).

    Arbitrary string suffixes (e.g. `pg_error:sk-unknown-99999` or `pg_preflight_failed:sk-unknown-99999`)
    and open prefixes are UNCONDITIONALLY rejected.
    """
    if not isinstance(code, str) or not code or len(code) > 128:
        return False
    if ":" in code:
        return False
    for sec in secrets_to_redact:
        if sec and len(sec) >= 4 and sec in code:
            return False
    return code in ALLOWED_ERROR_ENUM_VALUES


def sanitize_error_code(
    raw: str | BaseException | None,
    *,
    fallback: str = "internal_error",
    secrets_to_redact: Iterable[str] = (),
) -> str:
    """Project ANY exception or error detail into an exact fixed-enum code with ZERO arbitrary suffixes (P1-05)."""
    safe_fallback = fallback if is_controlled_error_code(fallback) else "internal_error"
    if raw is None:
        return safe_fallback
    if isinstance(raw, BaseException):
        exc_type = type(raw).__name__
        if exc_type in CONTROLLED_HARNESS_EXCEPTION_TYPES:
            text = str(raw).strip()
            if text and is_controlled_error_code(text, secrets_to_redact=secrets_to_redact):
                return text
            if ":" in text:
                head = text.split(":", 1)[0].strip()
                if head and is_controlled_error_code(head, secrets_to_redact=secrets_to_redact):
                    return head
            return exc_type
        if exc_type in ALLOWED_STDLIB_EXCEPTION_NAMES:
            return exc_type
        return safe_fallback
    token = str(raw).strip()
    if token and is_controlled_error_code(token, secrets_to_redact=secrets_to_redact):
        return token
    return safe_fallback


def build_error_metadata(
    raw: str | BaseException | None,
    *,
    fallback: str = "internal_error",
    secrets_to_redact: Iterable[str] = (),
) -> StructuredErrorMetadata | None:
    if raw is None:
        return None
    exc_type: str | None = None
    if isinstance(raw, BaseException):
        tname = type(raw).__name__
        if tname in (CONTROLLED_HARNESS_EXCEPTION_TYPES | ALLOWED_STDLIB_EXCEPTION_NAMES):
            exc_type = tname
    code = sanitize_error_code(raw, fallback=fallback, secrets_to_redact=secrets_to_redact)
    return StructuredErrorMetadata(code=code, exception_type=exc_type)


def assert_no_secret_fields(payload: Any, path: str = "ledger") -> None:
    """Reject secret/body keys AND any non-enum raw text in persisted error fields (closes P1-05)."""
    if isinstance(payload, Mapping):
        for k, v in payload.items():
            kl = str(k).lower()
            child = f"{path}.{k}"
            if kl in FORBIDDEN_LEDGER_KEYS:
                raise LedgerError("forbidden_persisted_field")
            if kl in ("last_error", "quarantine_reason", "first_error") and v is not None:
                if not isinstance(v, str) or not is_controlled_error_code(v):
                    raise LedgerError("unsafe_raw_error_text")
            if kl == "first_error_meta" and v is not None:
                if not isinstance(v, Mapping):
                    raise LedgerError("unsafe_raw_error_text")
                cval = v.get("code")
                etval = v.get("exception_type")
                if not isinstance(cval, str) or not is_controlled_error_code(cval):
                    raise LedgerError("unsafe_raw_error_text")
                if etval is not None and (
                    not isinstance(etval, str)
                    or etval not in (CONTROLLED_HARNESS_EXCEPTION_TYPES | ALLOWED_STDLIB_EXCEPTION_NAMES)
                ):
                    raise LedgerError("unsafe_raw_error_text")
            if kl in ("cleanup_errors", "residuals") and isinstance(v, (list, tuple)):
                for item in v:
                    if not isinstance(item, str) or not is_controlled_error_code(item):
                        raise LedgerError("unsafe_raw_error_item")
            assert_no_secret_fields(v, child)
    elif isinstance(payload, (list, tuple)):
        for idx, item in enumerate(payload):
            assert_no_secret_fields(item, f"{path}[{idx}]")


@dataclass
class ResourceEntry:
    """One tracked temporary resource in the single non-secret recovery ledger."""

    entry_id: str
    kind: str
    target_endpoint: str
    name: str
    intent: str
    ownership_marker: str
    oid_or_uid: str | None = None
    extra_identity: dict[str, str] = field(default_factory=dict)
    status: str = "INTENT"
    verified_clean: bool = False
    last_error: str | None = None

    def to_dict(self) -> dict[str, Any]:
        return {
            "entry_id": self.entry_id,
            "kind": self.kind,
            "target_endpoint": self.target_endpoint,
            "name": self.name,
            "intent": self.intent,
            "ownership_marker": self.ownership_marker,
            "oid_or_uid": self.oid_or_uid,
            "extra_identity": dict(self.extra_identity),
            "status": self.status,
            "verified_clean": self.verified_clean,
            "last_error": self.last_error,
        }

    @classmethod
    def from_dict(cls, data: Mapping[str, Any]) -> "ResourceEntry":
        if not isinstance(data, Mapping):
            raise LedgerError("resource_entry_not_mapping")
        kind = data.get("kind")
        if not isinstance(kind, str) or kind not in RESOURCE_KINDS:
            raise LedgerError("unknown_resource_kind")
        status = data.get("status")
        if not isinstance(status, str) or status not in RESOURCE_STATES:
            raise LedgerError("unknown_resource_status")
        verified_clean = data.get("verified_clean")
        if not isinstance(verified_clean, bool):
            raise LedgerError("verified_clean_must_be_strict_bool")
        if verified_clean and status != "CLEANED":
            raise LedgerError("verified_clean_requires_cleaned_status")
        extra = data.get("extra_identity")
        if extra is None:
            extra = {}
        if not isinstance(extra, Mapping) or not all(isinstance(k, str) and isinstance(v, str) for k, v in extra.items()):
            raise LedgerError("extra_identity_must_be_str_mapping")
        for req in ("entry_id", "target_endpoint", "name", "intent", "ownership_marker"):
            val = data.get(req)
            if not isinstance(val, str) or not val:
                raise LedgerError(f"resource_missing_str:{req}")
        oid_raw = data.get("oid_or_uid")
        if oid_raw is not None and (not isinstance(oid_raw, str) or not oid_raw):
            raise LedgerError("resource_oid_or_uid_invalid")
        if status == "ACQUIRED" and oid_raw is None:
            raise LedgerError("acquired_resource_missing_oid_or_uid")
        last_err = data.get("last_error")
        if last_err is not None and (not isinstance(last_err, str) or not is_controlled_error_code(last_err)):
            raise LedgerError("resource_last_error_not_safe_code")
        return cls(
            entry_id=data["entry_id"],
            kind=kind,
            target_endpoint=data["target_endpoint"],
            name=data["name"],
            intent=data["intent"],
            ownership_marker=data["ownership_marker"],
            oid_or_uid=oid_raw,
            extra_identity=dict(extra),
            status=status,
            verified_clean=verified_clean,
            last_error=last_err,
        )


@dataclass
class RunLedger:
    """Single non-secret recovery ledger persisted atomically with fsync."""

    run_id: str
    mode: str
    host_id: str
    owner_uid: int
    systemd_unit: str | None
    state: str = "INTENT"
    created_utc: str = field(default_factory=_utc_now_iso)
    updated_utc: str = field(default_factory=_utc_now_iso)
    writes_may_start: bool = False
    quarantine_reason: str | None = None
    executor_pid: int | None = None
    child_pgids: list[int] = field(default_factory=list)
    cleanup_boot_id: str | None = None
    cleanup_deadline_monotonic: float | None = None
    cleanup_deadline_epoch_utc: float | None = None
    cleanup_recorded_epoch_utc: float | None = None
    cleanup_budget_exhausted: bool = False
    resources: list[ResourceEntry] = field(default_factory=list)

    def validate(self) -> None:
        if not RUN_ID_RE.match(self.run_id):
            raise LedgerError("invalid_run_id")
        if self.mode not in VALID_MODES:
            raise LedgerError("invalid_mode")
        if self.state not in LEDGER_STATES:
            raise LedgerError("invalid_ledger_state")
        if isinstance(self.owner_uid, bool) or not isinstance(self.owner_uid, int) or self.owner_uid <= 0:
            raise LedgerError("invalid_owner_uid")
        if not isinstance(self.writes_may_start, bool):
            raise LedgerError("writes_may_start_must_be_bool")
        if self.quarantine_reason is not None and not is_controlled_error_code(self.quarantine_reason):
            raise LedgerError("invalid_quarantine_reason_code")
        if self.executor_pid is not None and (
            isinstance(self.executor_pid, bool) or not isinstance(self.executor_pid, int) or self.executor_pid <= 0
        ):
            raise LedgerError("invalid_executor_pid")
        if not isinstance(self.child_pgids, list) or any(
            isinstance(p, bool) or not isinstance(p, int) or p <= 0 for p in self.child_pgids
        ):
            raise LedgerError("invalid_child_pgids")
        if self.cleanup_boot_id is not None and (not isinstance(self.cleanup_boot_id, str) or not self.cleanup_boot_id.strip()):
            raise LedgerError("invalid_cleanup_boot_id")
        if self.cleanup_deadline_monotonic is not None and (
            isinstance(self.cleanup_deadline_monotonic, bool)
            or not isinstance(self.cleanup_deadline_monotonic, (int, float))
            or not math.isfinite(float(self.cleanup_deadline_monotonic))
            or float(self.cleanup_deadline_monotonic) < 0.0
        ):
            raise LedgerError("invalid_cleanup_deadline_monotonic")
        if self.cleanup_deadline_epoch_utc is not None and (
            isinstance(self.cleanup_deadline_epoch_utc, bool)
            or not isinstance(self.cleanup_deadline_epoch_utc, (int, float))
            or not math.isfinite(float(self.cleanup_deadline_epoch_utc))
            or float(self.cleanup_deadline_epoch_utc) <= 0.0
        ):
            raise LedgerError("invalid_cleanup_deadline_epoch_utc")
        if self.cleanup_recorded_epoch_utc is not None and (
            isinstance(self.cleanup_recorded_epoch_utc, bool)
            or not isinstance(self.cleanup_recorded_epoch_utc, (int, float))
            or not math.isfinite(float(self.cleanup_recorded_epoch_utc))
            or float(self.cleanup_recorded_epoch_utc) <= 0.0
        ):
            raise LedgerError("invalid_cleanup_recorded_epoch_utc")
        if not isinstance(self.cleanup_budget_exhausted, bool):
            raise LedgerError("cleanup_budget_exhausted_must_be_bool")

    def to_dict(self) -> dict[str, Any]:
        self.validate()
        payload = {
            "schema_version": LEDGER_SCHEMA_VERSION,
            "run_id": self.run_id,
            "mode": self.mode,
            "host_id": self.host_id,
            "owner_uid": self.owner_uid,
            "systemd_unit": self.systemd_unit,
            "state": self.state,
            "created_utc": self.created_utc,
            "updated_utc": self.updated_utc,
            "writes_may_start": self.writes_may_start,
            "quarantine_reason": self.quarantine_reason,
            "executor_pid": self.executor_pid,
            "child_pgids": list(self.child_pgids),
            "cleanup_boot_id": self.cleanup_boot_id,
            "cleanup_deadline_monotonic": self.cleanup_deadline_monotonic,
            "cleanup_deadline_epoch_utc": self.cleanup_deadline_epoch_utc,
            "cleanup_recorded_epoch_utc": self.cleanup_recorded_epoch_utc,
            "cleanup_budget_exhausted": self.cleanup_budget_exhausted,
            "resources": [r.to_dict() for r in self.resources],
        }
        assert_no_secret_fields(payload)
        return payload

    @classmethod
    def from_dict(cls, data: Mapping[str, Any]) -> "RunLedger":
        assert_no_secret_fields(data)
        if data.get("schema_version") != LEDGER_SCHEMA_VERSION or isinstance(data.get("schema_version"), bool):
            raise LedgerError("unsupported_ledger_schema_version")
        resources_raw = data.get("resources")
        if not isinstance(resources_raw, list):
            raise LedgerError("ledger_resources_not_list")
        owner_uid = data.get("owner_uid")
        if isinstance(owner_uid, bool) or not isinstance(owner_uid, int) or owner_uid <= 0:
            raise LedgerError("ledger_owner_uid_invalid")
        wms = data.get("writes_may_start")
        if not isinstance(wms, bool):
            raise LedgerError("ledger_writes_may_start_not_bool")
        for req in ("run_id", "mode", "host_id", "state"):
            if not isinstance(data.get(req), str) or not data[req]:
                raise LedgerError(f"ledger_missing_str:{req}")
        unit = data.get("systemd_unit")
        if unit is not None and not isinstance(unit, str):
            raise LedgerError("ledger_systemd_unit_invalid")
        q_reason = data.get("quarantine_reason")
        if q_reason is not None and not isinstance(q_reason, str):
            raise LedgerError("ledger_quarantine_reason_invalid")
        exec_pid = data.get("executor_pid")
        if exec_pid is not None and (isinstance(exec_pid, bool) or not isinstance(exec_pid, int) or exec_pid <= 0):
            raise LedgerError("ledger_executor_pid_invalid")
        if "child_pgids" not in data or data.get("child_pgids") is None:
            raise LedgerError("ledger_child_pgids_missing")
        child_pgids_raw = data.get("child_pgids")
        if not isinstance(child_pgids_raw, list) or any(
            isinstance(p, bool) or not isinstance(p, int) or p <= 0 for p in child_pgids_raw
        ):
            raise LedgerError("ledger_child_pgids_invalid")
        child_pgids = list(child_pgids_raw)
        cboot = data.get("cleanup_boot_id")
        if cboot is not None and (not isinstance(cboot, str) or not cboot.strip()):
            raise LedgerError("invalid_cleanup_boot_id")
        cd_mono_raw = data.get("cleanup_deadline_monotonic")
        cd_mono: float | None = None
        if cd_mono_raw is not None:
            if isinstance(cd_mono_raw, bool) or not isinstance(cd_mono_raw, (int, float)) or not math.isfinite(float(cd_mono_raw)) or float(cd_mono_raw) < 0.0:
                raise LedgerError("invalid_cleanup_deadline_monotonic")
            cd_mono = float(cd_mono_raw)
        cd_raw = data.get("cleanup_deadline_epoch_utc")
        cd_utc: float | None = None
        if cd_raw is not None:
            if isinstance(cd_raw, bool) or not isinstance(cd_raw, (int, float)) or not math.isfinite(float(cd_raw)) or float(cd_raw) <= 0.0:
                raise LedgerError("invalid_cleanup_deadline_epoch_utc")
            cd_utc = float(cd_raw)
        crec_raw = data.get("cleanup_recorded_epoch_utc")
        crec_utc: float | None = None
        if crec_raw is not None:
            if isinstance(crec_raw, bool) or not isinstance(crec_raw, (int, float)) or not math.isfinite(float(crec_raw)) or float(crec_raw) <= 0.0:
                raise LedgerError("invalid_cleanup_recorded_epoch_utc")
            crec_utc = float(crec_raw)
        cbe = data.get("cleanup_budget_exhausted", False)
        if not isinstance(cbe, bool):
            raise LedgerError("cleanup_budget_exhausted_must_be_bool")
        ledger = cls(
            run_id=data["run_id"],
            mode=data["mode"],
            host_id=data["host_id"],
            owner_uid=owner_uid,
            systemd_unit=unit,
            state=data["state"],
            created_utc=str(data.get("created_utc", "")),
            updated_utc=str(data.get("updated_utc", "")),
            writes_may_start=wms,
            quarantine_reason=q_reason,
            executor_pid=exec_pid,
            child_pgids=child_pgids,
            cleanup_boot_id=cboot,
            cleanup_deadline_monotonic=cd_mono,
            cleanup_deadline_epoch_utc=cd_utc,
            cleanup_recorded_epoch_utc=crec_utc,
            cleanup_budget_exhausted=cbe,
            resources=[ResourceEntry.from_dict(r) for r in resources_raw],
        )
        ledger.validate()
        return ledger

    def get_resource(self, entry_id: str) -> ResourceEntry:
        for entry in self.resources:
            if entry.entry_id == entry_id:
                return entry
        raise LedgerError(f"resource_entry_not_found:{entry_id}")

    def uncleaned_resources(self) -> list[ResourceEntry]:
        return [r for r in self.resources if not (r.status == "CLEANED" and r.verified_clean)]


def verify_ledger_host_binding(
    ledger: RunLedger,
    *,
    expected_host_id: str,
    expected_owner_uid: int,
    expected_mode: str | None = None,
    expected_unit_prefix: str | None = None,
    expected_run_id: str | None = None,
) -> tuple[bool, str]:
    """Verify loaded ledger belongs to this exact host, dedicated account, mode, unit allowlist, and run_id (P1-02/03)."""
    if ledger.host_id != expected_host_id:
        return False, "ledger_host_id_mismatch"
    if ledger.owner_uid != expected_owner_uid:
        return False, "ledger_owner_uid_mismatch"
    if expected_mode is not None and ledger.mode != expected_mode:
        return False, "ledger_mode_mismatch"
    if expected_run_id is not None and ledger.run_id != expected_run_id:
        return False, "ledger_run_id_mismatch"
    if expected_unit_prefix is not None and ledger.mode in SYSTEMD_MANAGED_MODES:
        expected_unit = f"{expected_unit_prefix}{ledger.mode}.service"
        if ledger.systemd_unit != expected_unit:
            return False, "ledger_systemd_unit_mismatch"
    return True, "verified"


def verify_resource_ownership(
    entry: ResourceEntry,
    *,
    run_id: str,
    observed_endpoint: str | None,
    observed_name: str | None,
    observed_oid_or_uid: str | None,
    observed_marker: str | None,
    observed_extra: Mapping[str, str] | None = None,
) -> tuple[bool, str]:
    """Pure U0 ownership verification gate before destructive cleanup."""
    if not RUN_ID_RE.match(run_id):
        return False, "invalid_run_id"
    if not observed_endpoint or observed_endpoint != entry.target_endpoint:
        return False, "endpoint_mismatch"
    if not observed_name or observed_name != entry.name:
        return False, "name_mismatch"
    if entry.kind in ("pg_schema", "k8s_namespace", "private_dir", "target_bin"):
        if run_id not in entry.name:
            return False, "name_missing_run_id"
    if not entry.oid_or_uid:
        return False, "recorded_oid_or_uid_missing"
    if not observed_oid_or_uid or observed_oid_or_uid != entry.oid_or_uid:
        return False, "oid_or_uid_mismatch"
    if not entry.ownership_marker or observed_marker != entry.ownership_marker:
        return False, "ownership_marker_mismatch"
    if entry.extra_identity:
        obs_extra = observed_extra or {}
        for key, expected_val in entry.extra_identity.items():
            if obs_extra.get(key) != expected_val:
                return False, f"extra_identity_mismatch:{key}"
    return True, "verified"


def verify_dir_reclaim_identity(
    entry: ResourceEntry,
    *,
    ledger_run_id: str,
    ledger_owner_uid: int,
    private_root: Path,
    expected_exact_dir_names: frozenset[str],
) -> tuple[bool, str]:
    """Verify exact directory path, dev:ino, owner UID, non-symlink, and `.e2e40-owner` before rmtree (P1-03)."""
    target = Path(entry.name)
    if target.parent != private_root:
        return False, "dir_parent_mismatch"
    if target.name not in expected_exact_dir_names:
        return False, "dir_exact_name_mismatch"
    if target.is_symlink():
        return False, "dir_is_symlink"
    try:
        check_no_symlinks_in_ancestors(target.parent)
    except ConfigError:
        return False, "dir_ancestor_symlink"
    if not target.exists():
        return True, "dir_already_absent"
    st = os.lstat(target)
    if not stat.S_ISDIR(st.st_mode):
        return False, "dir_not_directory"
    if st.st_uid != ledger_owner_uid:
        return False, "dir_owner_uid_mismatch"
    marker_file = target / ".e2e40-owner"
    if marker_file.is_symlink() or not marker_file.is_file():
        return False, "dir_owner_marker_missing"
    mst = os.lstat(marker_file)
    if mst.st_uid != ledger_owner_uid or not stat.S_ISREG(mst.st_mode):
        return False, "dir_owner_marker_untrusted"
    observed_marker = marker_file.read_text(encoding="utf-8").strip()
    return verify_resource_ownership(
        entry,
        run_id=ledger_run_id,
        observed_endpoint="localfs",
        observed_name=str(target),
        observed_oid_or_uid=f"{st.st_dev}:{st.st_ino}",
        observed_marker=observed_marker,
        observed_extra={"owner_uid": str(st.st_uid), "dir_name": target.name},
    )


def create_owned_private_dir_exclusive(
    path: Path,
    *,
    private_root: Path,
    expected_uid: int,
    marker: str,
) -> tuple[str, dict[str, str]]:
    """Exclusively create 0700 directory (`os.mkdir`, NEVER `exist_ok=True`) and write marker (closes P1-03)."""
    if path.parent != private_root:
        raise LedgerError("dir_outside_private_root")
    check_no_symlinks_in_ancestors(private_root)
    if path.exists() or path.is_symlink():
        raise LedgerError("refusing_takeover_existing_dir")
    os.mkdir(str(path), 0o700)
    st = os.lstat(path)
    if not stat.S_ISDIR(st.st_mode) or stat.S_ISREG(st.st_mode) or st.st_uid != expected_uid:
        raise LedgerError("created_dir_identity_unexpected")
    marker_path = path / ".e2e40-owner"
    fd = os.open(str(marker_path), os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        _write_all_fd(fd, (marker + "\n").encode("utf-8"))
        os.fsync(fd)
    finally:
        os.close(fd)
    _fsync_dir(path)
    return f"{st.st_dev}:{st.st_ino}", {"owner_uid": str(st.st_uid), "dir_name": path.name}


class LedgerStore:
    """Atomic fsync-backed persistence manager for the single recovery ledger."""

    def __init__(self, ledger_path: Path) -> None:
        self.ledger_path = ledger_path

    def exists(self) -> bool:
        return self.ledger_path.exists() or self.ledger_path.is_symlink()

    def load(
        self,
        *,
        expected_host_id: str | None = None,
        expected_owner_uid: int | None = None,
        expected_mode: str | None = None,
        expected_unit_prefix: str | None = None,
        expected_run_id: str | None = None,
    ) -> RunLedger:
        if self.ledger_path.is_symlink():
            raise QuarantinedLedgerError("symlink_ledger_file")
        check_no_symlinks_in_ancestors(self.ledger_path.parent)
        try:
            raw = json.loads(self.ledger_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            raise QuarantinedLedgerError("corrupt_unsettled_ledger") from exc
        if not isinstance(raw, Mapping):
            raise QuarantinedLedgerError("malformed_ledger_root")
        try:
            ledger = RunLedger.from_dict(raw)
        except LedgerError as exc:
            raise QuarantinedLedgerError(sanitize_error_code(exc, fallback="invalid_ledger_schema")) from exc
        if expected_host_id is not None and expected_owner_uid is not None:
            ok_bind, reason = verify_ledger_host_binding(
                ledger,
                expected_host_id=expected_host_id,
                expected_owner_uid=expected_owner_uid,
                expected_mode=expected_mode,
                expected_unit_prefix=expected_unit_prefix,
                expected_run_id=expected_run_id,
            )
            if not ok_bind:
                raise QuarantinedLedgerError(reason)
        return ledger

    def save_atomic(self, ledger: RunLedger) -> None:
        """Atomically write all bytes and fsync the ledger file (mode 0600) plus parent directory."""
        ledger.updated_utc = _utc_now_iso()
        payload = ledger.to_dict()
        encoded = (json.dumps(payload, indent=2, sort_keys=True) + "\n").encode("utf-8")
        parent = self.ledger_path.parent
        check_no_symlinks_in_ancestors(parent)
        if not parent.exists():
            os.mkdir(str(parent), 0o700)
        os.chmod(parent, 0o700)
        tmp_path = parent / f".{self.ledger_path.name}.{os.getpid()}.{secrets.token_hex(4)}.tmp"
        fd = os.open(str(tmp_path), os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        try:
            _write_all_fd(fd, encoded)
            os.fsync(fd)
        except BaseException:
            os.close(fd)
            try:
                os.unlink(str(tmp_path))
            except OSError:
                pass
            raise
        os.close(fd)
        os.replace(str(tmp_path), str(self.ledger_path))
        _fsync_dir(parent)

    def record_intent(
        self,
        ledger: RunLedger,
        *,
        entry_id: str,
        kind: str,
        target_endpoint: str,
        name: str,
        intent: str,
        ownership_marker: str,
        extra_identity: Mapping[str, str] | None = None,
    ) -> ResourceEntry:
        if kind not in RESOURCE_KINDS:
            raise LedgerError("invalid_resource_kind")
        if any(r.entry_id == entry_id for r in ledger.resources):
            raise LedgerError("duplicate_resource_entry_id")
        entry = ResourceEntry(
            entry_id=entry_id,
            kind=kind,
            target_endpoint=target_endpoint,
            name=name,
            intent=intent,
            ownership_marker=ownership_marker,
            extra_identity=dict(extra_identity or {}),
            status="INTENT",
            verified_clean=False,
        )
        ledger.resources.append(entry)
        if ledger.state == "INTENT":
            ledger.state = "ACTIVE"
        self.save_atomic(ledger)
        return entry

    def record_acquired(
        self,
        ledger: RunLedger,
        entry_id: str,
        *,
        oid_or_uid: str,
        extra_identity: Mapping[str, str] | None = None,
    ) -> ResourceEntry:
        if not oid_or_uid:
            raise LedgerError("empty_oid_or_uid")
        entry = ledger.get_resource(entry_id)
        entry.oid_or_uid = oid_or_uid
        if extra_identity:
            entry.extra_identity.update({str(k): str(v) for k, v in extra_identity.items()})
        entry.status = "ACQUIRED"
        self.save_atomic(ledger)
        return entry

    def record_writes_may_start(self, ledger: RunLedger) -> None:
        ledger.writes_may_start = True
        self.save_atomic(ledger)

    def mark_cleaned(self, ledger: RunLedger, entry_id: str) -> None:
        entry = ledger.get_resource(entry_id)
        entry.status = "CLEANED"
        entry.verified_clean = True
        entry.last_error = None
        self.save_atomic(ledger)

    def mark_quarantined(self, ledger: RunLedger, entry_id: str | None, reason: str) -> None:
        safe_reason = sanitize_error_code(reason, fallback="quarantined_unknown")
        if entry_id is not None:
            entry = ledger.get_resource(entry_id)
            entry.status = "UNKNOWN_QUARANTINED"
            entry.verified_clean = False
            entry.last_error = safe_reason
        ledger.state = "QUARANTINED"
        ledger.quarantine_reason = safe_reason
        self.save_atomic(ledger)

    def try_retire(self, ledger: RunLedger) -> bool:
        remaining = ledger.uncleaned_resources()
        if remaining or ledger.state == "QUARANTINED":
            ledger.state = "QUARANTINED"
            if not ledger.quarantine_reason:
                ledger.quarantine_reason = "uncleaned_resources_remain" if remaining else "quarantined"
            self.save_atomic(ledger)
            return False
        ledger.state = "CLEANED"
        self.save_atomic(ledger)
        if self.ledger_path.exists():
            os.unlink(str(self.ledger_path))
            _fsync_dir(self.ledger_path.parent)
        return True


RECOVERABLE_QUARANTINE_REASONS: frozenset[str] = frozenset(
    {
        "writers_still_alive_skipping_destructive_reclaim",
        "recorded_executor_pid_alive",
        "recorded_child_pgid_alive",
        "systemd_unit_still_active_for_prior_run",
        "pg_other_writers_still_connected",
        "cleanup_deadline_exceeded",
        "cleanup_budget_exhausted",
        "reclaim_incomplete",
    }
)


def detect_host_boot_id() -> str:
    """Return stable kernel boot identity for cross-process monotonic deadline comparison (closes P1-04).

    - Linux: `/proc/sys/kernel/random/boot_id`
    - macOS: `sysctlbyname("kern.boottime")` via pure-stdlib ctypes (zero subprocesses)
    """
    linux_boot_id = Path("/proc/sys/kernel/random/boot_id")
    if linux_boot_id.is_file():
        try:
            raw = linux_boot_id.read_text(encoding="utf-8").strip()
            if raw:
                return f"linux-boot:{raw}"
        except OSError:
            pass
    if sys.platform == "darwin":
        try:
            libc = ctypes.CDLL("/usr/lib/libc.dylib")
            libc.sysctlbyname.argtypes = [
                ctypes.c_char_p,
                ctypes.c_void_p,
                ctypes.POINTER(ctypes.c_size_t),
                ctypes.c_void_p,
                ctypes.c_size_t,
            ]
            libc.sysctlbyname.restype = ctypes.c_int
            buf = ctypes.create_string_buffer(16)
            sz = ctypes.c_size_t(16)
            if libc.sysctlbyname(b"kern.boottime", buf, ctypes.byref(sz), None, 0) == 0 and sz.value >= 12:
                sec, usec = struct.unpack("@qi", buf.raw[:12])
                if sec > 0:
                    return f"darwin-boottime:{sec}.{usec:06d}"
        except Exception:
            pass
    return ""


def compute_effective_cleanup_remaining(
    ledger: RunLedger,
    *,
    local_remaining_seconds: float,
    now_epoch_utc: float | None = None,
    now_monotonic: float | None = None,
    current_boot_id: str | None = None,
    enforce_shared_run_budget: bool = True,
) -> tuple[float, str | None]:
    """Compute remaining cleanup budget shared across normal teardown & same-run ExecStopPost using boot-bound monotonic + UTC anomaly detection (closes P1-04)."""
    rem = max(0.0, float(local_remaining_seconds))
    if enforce_shared_run_budget:
        if ledger.cleanup_budget_exhausted:
            return 0.0, "cleanup_budget_exhausted"

        mono_rem: float | None = None
        if ledger.cleanup_deadline_monotonic is not None:
            boot_now = detect_host_boot_id() if current_boot_id is None else current_boot_id
            if not ledger.cleanup_boot_id or not boot_now or ledger.cleanup_boot_id != boot_now:
                return 0.0, "cleanup_clock_anomaly_refused"
            now_m = time.monotonic() if now_monotonic is None else float(now_monotonic)
            mono_rem = ledger.cleanup_deadline_monotonic - now_m
            if mono_rem <= 0.0:
                return 0.0, "cleanup_deadline_exceeded"
            rem = min(rem, mono_rem)

        if ledger.cleanup_deadline_epoch_utc is not None:
            now_u = time.time() if now_epoch_utc is None else float(now_epoch_utc)
            # Detect wall-clock rollback directly against the recorded UTC timestamp or monotonic clock!
            if ledger.cleanup_recorded_epoch_utc is not None and now_u < (ledger.cleanup_recorded_epoch_utc - 1.0):
                return 0.0, "cleanup_clock_anomaly_refused"
            utc_rem = ledger.cleanup_deadline_epoch_utc - now_u
            if utc_rem <= 0.0:
                return 0.0, "cleanup_deadline_exceeded"
            if mono_rem is not None and (utc_rem - mono_rem) > 2.0:
                return 0.0, "cleanup_clock_anomaly_refused"
            rem = min(rem, utc_rem)

    if rem <= 0.0:
        return 0.0, "cleanup_deadline_exceeded"
    return rem, None


def _pid_alive(pid: int) -> bool:
    try:
        os.kill(pid, 0)
        return True
    except ProcessLookupError:
        return False
    except PermissionError:
        return True


def probe_recorded_writers_dead(
    ledger: RunLedger,
    *,
    current_pid: int | None = None,
    pid_alive_fn: Callable[[int], bool] | None = None,
    pgid_alive_fn: Callable[[int], bool] | None = None,
) -> tuple[bool, list[str]]:
    """Prove recorded executor PID (REQUIRED) and every recorded child PGID have exited (closes P1-03/P1-04)."""
    check_pid = _pid_alive if pid_alive_fn is None else pid_alive_fn
    check_pgid = _process_group_alive if pgid_alive_fn is None else pgid_alive_fn
    errors: list[str] = []
    # P1-03/P1-04: Missing executor_pid MUST NOT be treated as "no live writers"! Refuse destructive recovery.
    if ledger.executor_pid is None:
        errors.append("recorded_executor_pid_missing")
        return False, errors
    if ledger.executor_pid != current_pid and check_pid(ledger.executor_pid):
        errors.append("recorded_executor_pid_alive")
    for pgid in ledger.child_pgids:
        if check_pgid(pgid):
            errors.append("recorded_child_pgid_alive")
            break
    return len(errors) == 0, errors


def reconcile_unsettled_ledger(
    store: LedgerStore,
    reclaimer: Callable[[RunLedger, ResourceEntry], tuple[bool, str]],
    *,
    expected_host_id: str | None = None,
    expected_owner_uid: int | None = None,
    expected_mode: str | None = None,
    expected_unit_prefix: str | None = None,
    expected_run_id: str | None = None,
    writers_stopped_cleanly: bool | None = None,
    verify_writers_stopped: Callable[[RunLedger], tuple[bool, str]] | None = None,
    cleanup_deadline_fn: Callable[[], float] | None = None,
    enforce_shared_cleanup_budget: bool | None = None,
    now_epoch_utc_fn: Callable[[], float] | None = None,
    now_monotonic_fn: Callable[[], float] | None = None,
    current_boot_id: str | None = None,
) -> tuple[bool, list[str]]:
    """Reconcile an unsettled ledger with mandatory writer identity, external-before-dir order & shared hard deadline (P1-02..05)."""
    if not store.exists():
        return True, []
    ledger = store.load(
        expected_host_id=expected_host_id,
        expected_owner_uid=expected_owner_uid,
        expected_mode=expected_mode,
        expected_unit_prefix=expected_unit_prefix,
        expected_run_id=expected_run_id,
    )
    share_budget = (expected_run_id is not None) if enforce_shared_cleanup_budget is None else enforce_shared_cleanup_budget
    _now_utc = time.time if now_epoch_utc_fn is None else now_epoch_utc_fn
    _now_mono = time.monotonic if now_monotonic_fn is None else now_monotonic_fn
    _boot_id = detect_host_boot_id() if current_boot_id is None else current_boot_id

    def _effective_cleanup_remaining() -> tuple[float, str | None]:
        local_rem = float(cleanup_deadline_fn()) if cleanup_deadline_fn is not None else float("inf")
        return compute_effective_cleanup_remaining(
            ledger,
            local_remaining_seconds=local_rem,
            now_epoch_utc=float(_now_utc()),
            now_monotonic=float(_now_mono()),
            current_boot_id=_boot_id,
            enforce_shared_run_budget=share_budget,
        )

    if ledger.state == "QUARANTINED":
        if ledger.quarantine_reason not in RECOVERABLE_QUARANTINE_REASONS:
            return False, ["quarantined_ledger_ownership_or_drift_blocks_recovery"]
        if verify_writers_stopped is None:
            return False, ["quarantined_ledger_requires_fresh_writer_stop_proof"]

    # P1-04: Same-run ExecStopPost MUST honor exhausted or expired original cleanup budget BEFORE any reclaim!
    if share_budget:
        _rem0, _err0 = _effective_cleanup_remaining()
        if _err0 is not None:
            ledger.cleanup_budget_exhausted = True
            store.mark_quarantined(ledger, None, _err0)
            return False, [_err0]

    if verify_writers_stopped is None and writers_stopped_cleanly is None:
        store.mark_quarantined(ledger, None, "writers_stop_proof_missing")
        return False, ["writers_stop_proof_missing"]

    if writers_stopped_cleanly is False:
        store.mark_quarantined(ledger, None, "writers_still_alive_skipping_destructive_reclaim")
        return False, ["writers_still_alive_skipping_destructive_reclaim"]

    # P1-03/P1-04: Refuse destructive reclaim if writer identity (`executor_pid`) is missing!
    if ledger.uncleaned_resources() and ledger.executor_pid is None:
        store.mark_quarantined(ledger, None, "recorded_executor_pid_missing")
        return False, ["recorded_executor_pid_missing"]

    if verify_writers_stopped is not None:
        try:
            stopped_ok, stop_reason = verify_writers_stopped(ledger)
        except Exception as exc:
            stopped_ok, stop_reason = False, sanitize_error_code(exc, fallback="writers_stop_proof_missing")
        if not stopped_ok:
            safe_reason = sanitize_error_code(stop_reason, fallback="writers_still_alive_skipping_destructive_reclaim")
            if safe_reason in ("cleanup_deadline_exceeded", "cleanup_budget_exhausted"):
                ledger.cleanup_budget_exhausted = True
            store.mark_quarantined(ledger, None, safe_reason)
            return False, [safe_reason]

    _rem_pre, _err_pre = _effective_cleanup_remaining()
    if _err_pre is not None:
        ledger.cleanup_budget_exhausted = True
        store.mark_quarantined(ledger, None, _err_pre)
        return False, [_err_pre]

    if share_budget and cleanup_deadline_fn is not None:
        init_rem = max(0.0, float(cleanup_deadline_fn()))
        if ledger.cleanup_deadline_epoch_utc is None:
            now_u_init = float(_now_utc())
            ledger.cleanup_deadline_epoch_utc = now_u_init + init_rem
            ledger.cleanup_recorded_epoch_utc = now_u_init
        if ledger.cleanup_deadline_monotonic is None and _boot_id:
            ledger.cleanup_boot_id = _boot_id
            ledger.cleanup_deadline_monotonic = float(_now_mono()) + init_rem

    ledger.state = "CLEANING"
    ledger.quarantine_reason = None
    store.save_atomic(ledger)
    errors: list[str] = []

    def _entry_priority(ent: ResourceEntry) -> tuple[int, str]:
        # Reclaim external PG/Redis/K8s resources FIRST, then run dirs, and reclaim_tls_dir/private_tmp_dir LAST (P1-05).
        if ent.kind in ("pg_schema", "pg_aux_schema", "redis_family", "k8s_namespace"):
            return (0, ent.entry_id)
        if ent.entry_id in ("private_tmp_dir", "reclaim_tls_dir"):
            return (2, ent.entry_id)
        return (1, ent.entry_id)

    attempted: set[str] = set()
    aborted_on_deadline = False
    while not aborted_on_deadline:
        pending = [
            e
            for e in ledger.resources
            if not (e.status == "CLEANED" and e.verified_clean) and e.entry_id not in attempted
        ]
        if not pending:
            break
        pending.sort(key=_entry_priority)
        entry = pending[0]
        attempted.add(entry.entry_id)

        _rem_b, _err_b = _effective_cleanup_remaining()
        if _err_b is not None:
            ledger.cleanup_budget_exhausted = True
            store.mark_quarantined(ledger, entry.entry_id, _err_b)
            errors.append(_err_b)
            aborted_on_deadline = True
            break
        try:
            ok, detail = reclaimer(ledger, entry)
        except DeadlineExceededError:
            ok, detail = False, "cleanup_deadline_exceeded"
        except Exception as exc:
            ok, detail = False, sanitize_error_code(exc, fallback="reclaim_exception")

        # P1-04: Re-check hard deadline AFTER resource reclaim returns (even if it reported ok!).
        _rem_a, _err_a = _effective_cleanup_remaining()
        if _err_a is not None:
            ledger.cleanup_budget_exhausted = True
            store.mark_quarantined(ledger, entry.entry_id, _err_a)
            errors.append(_err_a)
            aborted_on_deadline = True
            break

        if ok:
            store.mark_cleaned(ledger, entry.entry_id)
        else:
            safe_detail = sanitize_error_code(detail, fallback="reclaim_refused")
            if safe_detail in ("cleanup_deadline_exceeded", "cleanup_budget_exhausted"):
                ledger.cleanup_budget_exhausted = True
            store.mark_quarantined(ledger, entry.entry_id, safe_detail)
            errors.append(safe_detail)
            if safe_detail in ("cleanup_deadline_exceeded", "cleanup_budget_exhausted"):
                aborted_on_deadline = True
                break

    # P1-04: Final hard-deadline check RIGHT BEFORE retiring ledger (never retire past deadline!).
    if not aborted_on_deadline:
        _rem_f, _err_f = _effective_cleanup_remaining()
        if _err_f is not None:
            ledger.cleanup_budget_exhausted = True
            store.mark_quarantined(ledger, None, _err_f)
            errors.append(_err_f)
            return False, errors

    retired = store.try_retire(ledger)
    if not retired and not errors:
        errors.append(sanitize_error_code(ledger.quarantine_reason, fallback="ledger_not_retired"))
    return retired, errors


class SingleSlotLock:
    """Non-blocking exclusive slot lock under private_root (mode 0600, umask 077)."""

    def __init__(self, private_root: Path) -> None:
        self.private_root = private_root
        self.lock_path = private_root / "slot.lock"
        self._fd: int | None = None

    def acquire(self) -> None:
        check_no_symlinks_in_ancestors(self.private_root)
        if not self.private_root.exists():
            os.mkdir(str(self.private_root), 0o700)
        os.chmod(self.private_root, 0o700)
        if self.lock_path.is_symlink():
            raise SlotBusyError("symlink_slot_lock_refused")
        fd = os.open(str(self.lock_path), os.O_RDWR | os.O_CREAT, 0o600)
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as exc:
            os.close(fd)
            raise SlotBusyError("smoke_slot_already_locked") from exc
        os.ftruncate(fd, 0)
        _write_all_fd(fd, f"pid={os.getpid()} utc={_utc_now_iso()}\n".encode("utf-8"))
        os.fsync(fd)
        self._fd = fd

    def release(self) -> None:
        if self._fd is not None:
            try:
                fcntl.flock(self._fd, fcntl.LOCK_UN)
            finally:
                os.close(self._fd)
                self._fd = None

    def __enter__(self) -> "SingleSlotLock":
        self.acquire()
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.release()


def build_systemd_transient_command(
    *,
    systemd_run_path: Path,
    unit_prefix: str,
    mode: str,
    run_id: str,
    runtime_max_seconds: int,
    python_executable: Path,
    run_py_path: Path,
    config_path: Path,
) -> list[str]:
    """Build U0 systemd transient service command (strictly service, NEVER --scope; closes P1-02)."""
    if mode not in SYSTEMD_MANAGED_MODES:
        raise ConfigError(f"mode_not_systemd_managed:{mode}")
    if not RUN_ID_RE.match(run_id):
        raise ConfigError("invalid_run_id_for_systemd")
    if runtime_max_seconds <= 0:
        raise ConfigError("invalid_runtime_max_seconds")
    unit_name = f"{unit_prefix}{mode}.service"
    # P1-02: ExecStopPost uses fixed slot ledger (--reclaim-active-ledger) and passes original mode!
    exec_stop_post = (
        f"{python_executable} -I -B {run_py_path} "
        f"--reclaim-active-ledger --reclaim-mode {mode} --config {config_path}"
    )
    return [
        str(systemd_run_path),
        "--user",
        "--wait",
        "--collect",
        "--pipe",
        "--service-type=exec",
        f"--unit={unit_name}",
        f"--property=RuntimeMaxSec={runtime_max_seconds}",
        "--property=KillMode=control-group",
        "--property=UMask=0077",
        "--property=PrivateTmp=no",
        f"--property=ExecStopPost={exec_stop_post}",
        "--setenv=KODEX_SMOKE_SYSTEMD_MANAGED=1",
        f"--setenv=KODEX_SMOKE_SYSTEMD_UNIT={unit_name}",
        f"--setenv=KODEX_SMOKE_RUN_ID={run_id}",
        "--",
        str(python_executable),
        "-I",
        "-B",
        str(run_py_path),
        mode,
        "--config",
        str(config_path),
    ]


def parse_systemd_exec_stop_post_argv(raw: str) -> tuple[str | None, list[str]] | None:
    """Strictly parse a SINGLE `ExecStopPost` command (systemd `{ path=... ; argv[]=... }` OR plain argv) (P1-02)."""
    text = raw.strip()
    if not text:
        return None
    if text.startswith("{"):
        # Forbid multiple `{ ... }` blocks or trailing garbage outside the single block.
        if not text.endswith("}") or text.count("{") != 1 or text.count("}") != 1:
            return None
        inner = text[1:-1]
        fields: dict[str, str] = {}
        for part in inner.split(";"):
            p = part.strip()
            if not p or "=" not in p:
                continue
            k, v = p.split("=", 1)
            fields[k.strip()] = v.strip()
        argv_raw = fields.get("argv[]")
        if not argv_raw:
            return None
        try:
            argv = shlex.split(argv_raw)
        except ValueError:
            return None
        if not argv:
            return None
        path_val = fields.get("path")
        if path_val is not None and path_val != argv[0]:
            return None
        return path_val, argv

    if any(bad in text for bad in (";", "&&", "||", "|", "`", "$(", "\n", "\r")):
        return None
    try:
        argv = shlex.split(text)
    except ValueError:
        return None
    if not argv:
        return None
    return argv[0], argv


def validate_systemd_unit_command(
    argv: Sequence[str],
    *,
    unit_prefix: str,
    mode: str | None = None,
    expected_python_executable: Path | None = None,
    expected_run_py_path: Path | None = None,
    expected_config_path: Path | None = None,
) -> list[str]:
    """Pure validator ensuring a systemd-run invocation satisfies every U0 requirement with exact ExecStopPost argv (P1-02)."""
    errors: list[str] = []
    if not argv or not os.path.isabs(argv[0]):
        errors.append("systemd_run_path_not_absolute")
    if "--scope" in argv:
        errors.append("systemd_scope_forbidden")
    if "--service-type=exec" not in argv:
        errors.append("missing_service_type_exec")
    if "--property=KillMode=control-group" not in argv:
        errors.append("missing_kill_mode_control_group")
    if "--property=UMask=0077" not in argv:
        errors.append("missing_umask_0077")
    unit_args = [a for a in argv if a.startswith("--unit=")]
    expected_unit = f"--unit={unit_prefix}{mode}.service" if mode else None
    if len(unit_args) != 1 or not unit_args[0].startswith(f"--unit={unit_prefix}") or not unit_args[0].endswith(".service"):
        errors.append("unit_not_in_allowlist")
    elif expected_unit and unit_args[0] != expected_unit:
        errors.append("unit_mode_mismatch")
    if not any(a.startswith("--property=RuntimeMaxSec=") for a in argv):
        errors.append("missing_runtime_max_sec")
    stop_posts = [a for a in argv if a.startswith("--property=ExecStopPost=")]
    if len(stop_posts) != 1:
        errors.append("exec_stop_post_invalid")
    else:
        parsed_sp = parse_systemd_exec_stop_post_argv(stop_posts[0][len("--property=ExecStopPost=") :])
        if parsed_sp is None:
            errors.append("exec_stop_post_invalid")
        else:
            _sp_path, sp_argv = parsed_sp
            if (
                len(sp_argv) != 9
                or not os.path.isabs(sp_argv[0])
                or sp_argv[1:3] != ["-I", "-B"]
                or not os.path.isabs(sp_argv[3])
                or sp_argv[4:6] != ["--reclaim-active-ledger", "--reclaim-mode"]
                or sp_argv[6] not in VALID_MODES
                or sp_argv[7] != "--config"
                or not os.path.isabs(sp_argv[8])
            ):
                errors.append("exec_stop_post_invalid")
            else:
                if mode is not None and sp_argv[6] != mode:
                    errors.append("exec_stop_post_mode_mismatch")
                if expected_python_executable is not None and sp_argv[0] != str(expected_python_executable):
                    errors.append("exec_stop_post_python_mismatch")
                if expected_run_py_path is not None and sp_argv[3] != str(expected_run_py_path):
                    errors.append("exec_stop_post_entry_mismatch")
                if expected_config_path is not None and sp_argv[8] != str(expected_config_path):
                    errors.append("exec_stop_post_config_mismatch")
    if "-I" not in argv or "-B" not in argv:
        errors.append("inner_python_missing_isolated_flags")
    return errors


def parse_systemctl_show_properties(stdout: str) -> dict[str, str]:
    props: dict[str, str] = {}
    for line in stdout.splitlines():
        if "=" in line:
            k, v = line.split("=", 1)
            props[k.strip()] = v.strip()
    return props


_SYSTEMD_DURATION_PART_RE = re.compile(r"(\d+(?:\.\d+)?)\s*(us|ms|s|min|h|d)\b")
_SYSTEMD_UNIT_MULT: dict[str, float] = {
    "us": 1e-6,
    "ms": 1e-3,
    "s": 1.0,
    "min": 60.0,
    "h": 3600.0,
    "d": 86400.0,
}


def parse_systemd_duration_seconds(raw: str) -> float | None:
    """Parse systemd `RuntimeMaxUSec` human/usec strings (e.g. `10min`, `2min 30s`, `600s`, `600000000us`)."""
    text = raw.strip().lower()
    if not text or text == "infinity":
        return None
    if text.isdigit():
        val = int(text)
        return float(val) if val > 0 else None
    pos = 0
    total = 0.0
    matched_any = False
    for m in _SYSTEMD_DURATION_PART_RE.finditer(text):
        if text[pos : m.start()].strip():
            return None
        total += float(m.group(1)) * _SYSTEMD_UNIT_MULT[m.group(2)]
        pos = m.end()
        matched_any = True
    if not matched_any or text[pos:].strip():
        return None
    return total if total > 0.0 else None


def verify_systemd_service_identity(
    *,
    mode: str,
    unit_prefix: str,
    env: Mapping[str, str],
    cgroup_text: str,
    unit_props: Mapping[str, str],
    expected_runtime_max_seconds: int | None = None,
    expected_python_executable: Path | None = None,
    expected_run_py_path: Path | None = None,
    expected_config_path: Path | None = None,
) -> list[str]:
    """Pure P1-02 verifier proving real systemd transient service cgroup, budget, entry, config & runtime properties."""
    if mode not in SYSTEMD_MANAGED_MODES:
        return []
    errors: list[str] = []
    expected_unit = f"{unit_prefix}{mode}.service"
    if env.get("KODEX_SMOKE_SYSTEMD_MANAGED") != "1":
        errors.append("missing_managed_marker")
    if env.get("KODEX_SMOKE_SYSTEMD_UNIT") != expected_unit:
        errors.append("env_unit_mismatch")
    inv_id = env.get("INVOCATION_ID", "")
    if not INVOCATION_ID_RE.fullmatch(inv_id):
        errors.append("invalid_invocation_id")
    run_id = env.get("KODEX_SMOKE_RUN_ID", "")
    if not RUN_ID_RE.fullmatch(run_id):
        errors.append("invalid_managed_run_id")

    # Verify `/proc/self/cgroup` places this process inside the exact `.service` cgroup (never `.scope`!).
    cgroup_paths = [line.split(":", 2)[2].strip() for line in cgroup_text.splitlines() if line.count(":") >= 2]
    if not any(p.endswith(f"/{expected_unit}") for p in cgroup_paths):
        errors.append("cgroup_not_in_expected_service")
    if any(p.endswith(".scope") for p in cgroup_paths):
        errors.append("cgroup_is_forbidden_scope")

    # Verify `systemctl --user show` live properties for this invocation.
    if unit_props.get("Id") != expected_unit:
        errors.append("systemd_prop_id_mismatch")
    if unit_props.get("Type") != "exec":
        errors.append("systemd_prop_type_not_exec")
    if unit_props.get("KillMode") != "control-group":
        errors.append("systemd_prop_killmode_not_control_group")
    if unit_props.get("InvocationID") != inv_id:
        errors.append("systemd_prop_invocation_id_mismatch")
    rt_raw = unit_props.get("RuntimeMaxUSec", "")
    rt_secs = parse_systemd_duration_seconds(rt_raw)
    if rt_secs is None or rt_secs <= 0.0:
        errors.append("systemd_prop_runtime_max_unset")
    elif expected_runtime_max_seconds is not None and abs(rt_secs - float(expected_runtime_max_seconds)) > 1e-6:
        # P1-02: Require EXACT RuntimeMaxUSec binding (neither longer NOR shorter than locked budget!).
        errors.append("systemd_prop_runtime_max_mismatch")

    stop_post = unit_props.get("ExecStopPost", "")
    parsed_sp = parse_systemd_exec_stop_post_argv(stop_post)
    if parsed_sp is None:
        errors.append("systemd_prop_exec_stop_post_invalid")
    else:
        sp_path, sp_argv = parsed_sp
        if (
            len(sp_argv) != 9
            or not os.path.isabs(sp_argv[0])
            or sp_argv[1:3] != ["-I", "-B"]
            or not os.path.isabs(sp_argv[3])
            or sp_argv[4:7] != ["--reclaim-active-ledger", "--reclaim-mode", mode]
            or sp_argv[7] != "--config"
            or not os.path.isabs(sp_argv[8])
        ):
            errors.append("systemd_prop_exec_stop_post_argv_invalid")
        else:
            if expected_python_executable is not None and (
                sp_argv[0] != str(expected_python_executable)
                or (sp_path is not None and sp_path != str(expected_python_executable))
            ):
                errors.append("systemd_prop_exec_stop_post_python_mismatch")
            if expected_run_py_path is not None and sp_argv[3] != str(expected_run_py_path):
                errors.append("systemd_prop_exec_stop_post_entry_mismatch")
            if expected_config_path is not None and sp_argv[8] != str(expected_config_path):
                errors.append("systemd_prop_exec_stop_post_config_mismatch")

    return errors


def assert_inside_systemd_service(
    mode: str,
    unit_prefix: str,
    *,
    systemctl_path: Path,
    supervisor: "ProcessSupervisor",
    cwd: Path,
    expected_runtime_max_seconds: int | None = None,
    expected_python_executable: Path | None = None,
    expected_run_py_path: Path | None = None,
    expected_config_path: Path | None = None,
    env: Mapping[str, str] | None = None,
    cgroup_path: Path = Path("/proc/self/cgroup"),
) -> tuple[str | None, str | None]:
    """Verify real systemd service identity via env + `/proc/self/cgroup` + `systemctl --user show` (closes P1-02).

    Returns `(unit_name, managed_run_id)`.
    """
    if mode not in SYSTEMD_MANAGED_MODES:
        return None, None
    env_map = os.environ if env is None else env
    expected_unit = f"{unit_prefix}{mode}.service"
    try:
        cgroup_text = cgroup_path.read_text(encoding="utf-8")
    except OSError as exc:
        raise ConfigError("unmanaged_launch_missing_proc_cgroup") from exc

    from .config import build_systemd_wrapper_env

    rc, out, _err = supervisor.run_bounded(
        [
            str(systemctl_path),
            "--user",
            "show",
            expected_unit,
            "--property=Id,Type,KillMode,InvocationID,RuntimeMaxUSec,ExecStopPost",
        ],
        env=build_systemd_wrapper_env(env_map),
        cwd=cwd,
        timeout_seconds=5.0,
    )
    if rc != 0:
        raise ConfigError("systemctl_show_failed")
    unit_props = parse_systemctl_show_properties(out)
    errors = verify_systemd_service_identity(
        mode=mode,
        unit_prefix=unit_prefix,
        env=env_map,
        cgroup_text=cgroup_text,
        unit_props=unit_props,
        expected_runtime_max_seconds=expected_runtime_max_seconds,
        expected_python_executable=expected_python_executable,
        expected_run_py_path=expected_run_py_path,
        expected_config_path=expected_config_path,
    )
    if errors:
        raise ConfigError(f"unmanaged_systemd_launch:{errors[0]}")
    return expected_unit, env_map["KODEX_SMOKE_RUN_ID"]


class MonotonicDeadline:
    """Strict monotonic clock budget enforcer (never uses wall clock for timeouts)."""

    def __init__(
        self,
        *,
        target_seconds: float,
        work_seconds: float,
        cleanup_seconds: float,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        self._clock = clock
        self.start = clock()
        self.target_seconds = target_seconds
        self.work_deadline = self.start + work_seconds
        self.cleanup_seconds = cleanup_seconds
        self.cleanup_deadline = self.work_deadline + cleanup_seconds

    def elapsed(self) -> float:
        return max(0.0, self._clock() - self.start)

    def remaining_work(self) -> float:
        return max(0.0, self.work_deadline - self._clock())

    def remaining_cleanup(self, cleanup_started: float | None = None) -> float:
        cap = self.cleanup_deadline
        if cleanup_started is not None:
            cap = min(cap, cleanup_started + self.cleanup_seconds)
        return max(0.0, cap - self._clock())

    def check_work(self, stage: str) -> float:
        rem = self.remaining_work()
        if rem <= 0.0:
            raise DeadlineExceededError(f"work_deadline_exceeded:{stage}")
        return rem

    def check_cleanup(self, stage: str, cleanup_started: float) -> float:
        rem = self.remaining_cleanup(cleanup_started)
        if rem <= 0.0:
            raise DeadlineExceededError(f"cleanup_deadline_exceeded:{stage}")
        return rem

    def over_target(self) -> bool:
        return self.elapsed() > self.target_seconds


@dataclass(frozen=True)
class RunOutcome:
    """Minimal non-secret structured summary merging primary error, cleanup errors, and residuals."""

    run_id: str
    mode: str
    status: str  # "passed" | "validated" | "failed" | "blocked" | "quarantined"
    exit_code: int
    stage: str
    duration_ms: int
    target_ms: int
    over_target: bool
    versions: dict[str, str]
    first_error: str | None
    cleanup_errors: tuple[str, ...]
    residuals: tuple[str, ...]
    verification_limits: tuple[str, ...]
    first_error_meta: StructuredErrorMetadata | None = None

    def to_dict(self) -> dict[str, Any]:
        payload = {
            "run_id": self.run_id,
            "mode": self.mode,
            "status": self.status,
            "exit_code": self.exit_code,
            "stage": self.stage,
            "duration_ms": self.duration_ms,
            "target_ms": self.target_ms,
            "over_target": self.over_target,
            "versions": dict(self.versions),
            "first_error": self.first_error,
            "first_error_meta": self.first_error_meta.to_dict() if self.first_error_meta is not None else None,
            "cleanup_errors": list(self.cleanup_errors),
            "residuals": list(self.residuals),
            "verification_limits": list(self.verification_limits),
        }
        assert_no_secret_fields(payload)
        return payload


def merge_errors(
    *,
    run_id: str,
    mode: str,
    stage: str,
    duration_ms: int,
    target_ms: int,
    versions: Mapping[str, str],
    primary_error: BaseException | str | None,
    cleanup_errors: Sequence[str],
    residuals: Sequence[str],
    verification_limits: Sequence[str] = (),
    secrets_to_redact: Iterable[str] = (),
    dry_run_only: bool = False,
) -> RunOutcome:
    """Merge primary failure and cleanup/residual errors into strict error codes (closes P1-05).

    Exit code contract:
    - 0: primary succeeded AND zero cleanup_errors AND zero residuals.
    - 1: primary failed, cleanup clean.
    - 2: primary succeeded, cleanup or residual verification failed.
    - 3: BOTH primary failed AND cleanup/residual verification failed.
    - 4: config/guard/quarantine/prerequisite blocked.
    """
    secrets_tuple = tuple(s for s in secrets_to_redact if isinstance(s, str) and len(s) >= 4)

    def _safe_str(val: BaseException | str, fb: str) -> str:
        code = sanitize_error_code(val, fallback=fb, secrets_to_redact=secrets_tuple)
        for sec in secrets_tuple:
            if sec in code:
                return "redacted_error_code"
        return code

    safe_primary: str | None = None
    safe_primary_meta: StructuredErrorMetadata | None = None
    is_blocked = isinstance(primary_error, (ConfigError, BlockedPrerequisiteError, SlotBusyError))
    is_quarantined = isinstance(primary_error, QuarantinedLedgerError)
    if primary_error is not None:
        safe_primary = _safe_str(primary_error, "primary_error")
        safe_primary_meta = build_error_metadata(
            primary_error, fallback="primary_error", secrets_to_redact=secrets_tuple
        )

    safe_cleanup = tuple(_safe_str(e, "cleanup_error") for e in cleanup_errors)
    safe_residuals = tuple(_safe_str(r, "residual_error") for r in residuals)
    safe_limits = tuple(
        ("redacted_error_code" if any(sec in str(lim) for sec in secrets_tuple) else str(lim))
        for lim in verification_limits
    )
    has_cleanup_problem = bool(safe_cleanup or safe_residuals)

    if is_quarantined or (safe_residuals and not safe_primary):
        status = "quarantined"
    elif is_blocked and not has_cleanup_problem:
        status = "blocked"
    elif safe_primary is None and not has_cleanup_problem:
        status = "validated" if dry_run_only else "passed"
    else:
        status = "failed"

    if safe_primary is None and not has_cleanup_problem:
        exit_code = 0
    elif is_quarantined or (is_blocked and not has_cleanup_problem):
        exit_code = 4
    elif safe_primary is not None and has_cleanup_problem:
        exit_code = 3
    elif safe_primary is not None:
        exit_code = 1
    else:
        exit_code = 2

    return RunOutcome(
        run_id=run_id,
        mode=mode,
        status=status,
        exit_code=exit_code,
        stage=stage,
        duration_ms=max(0, int(duration_ms)),
        target_ms=max(0, int(target_ms)),
        over_target=duration_ms > target_ms,
        versions=dict(versions),
        first_error=safe_primary,
        cleanup_errors=safe_cleanup,
        residuals=safe_residuals,
        verification_limits=safe_limits,
        first_error_meta=safe_primary_meta,
    )


def _process_group_alive(pgid: int) -> bool:
    """Return True if ANY process in process group `pgid` still exists."""
    try:
        os.killpg(pgid, 0)
        return True
    except ProcessLookupError:
        return False
    except PermissionError:
        return True


class ProcessSupervisor:
    """Foreground child-process and signal supervisor with verified full-subtree termination (P1-04)."""

    def __init__(self, *, max_log_bytes: int = 32768) -> None:
        self.max_log_bytes = max_log_bytes
        self.interrupted_signal: int | None = None
        self._children: list[subprocess.Popen[bytes]] = []
        self._prev_handlers: dict[int, Any] = {}
        self._on_register: Callable[[int], None] | None = None

    def set_on_register(self, callback: Callable[[int], None] | None) -> None:
        self._on_register = callback

    def install_signal_handlers(self) -> None:
        def _on_signal(signum: int, _frame: Any) -> None:
            self.interrupted_signal = signum
            raise InterruptedRunError(f"received_signal:{signum}")

        for sig in (signal.SIGTERM, signal.SIGINT):
            self._prev_handlers[sig] = signal.getsignal(sig)
            signal.signal(sig, _on_signal)

    def restore_signal_handlers(self) -> None:
        for sig, prev in self._prev_handlers.items():
            signal.signal(sig, prev)
        self._prev_handlers.clear()

    def register(
        self,
        proc: subprocess.Popen[bytes],
        *,
        deadline_at: float | None = None,
    ) -> subprocess.Popen[bytes]:
        """Register child process & persist PGID synchronously; if persistence fails, stop group strictly within deadline (P1-03/P1-04)."""
        self._children.append(proc)
        if self._on_register is not None and proc.pid > 0:
            try:
                self._on_register(proc.pid)
            except BaseException:
                rem = (
                    max(0.0, min(2.0, deadline_at - time.monotonic()))
                    if deadline_at is not None
                    else 2.0
                )
                try:
                    self._terminate_process_group(proc, grace_seconds=rem, deadline_at=deadline_at)
                except Exception:
                    pass
                if proc.poll() is not None and not _process_group_alive(proc.pid):
                    for pipe in (proc.stdin, proc.stdout, proc.stderr):
                        if pipe is not None:
                            try:
                                pipe.close()
                            except OSError:
                                pass
                    if proc in self._children:
                        self._children.remove(proc)
                raise
        return proc

    def active_pgids(self) -> list[int]:
        return sorted({p.pid for p in self._children if p.pid > 0})

    def live_children_count(self) -> int:
        return sum(1 for p in self._children if p.poll() is None or _process_group_alive(p.pid))

    def _run_subprocess(
        self,
        argv: Sequence[str],
        *,
        env: Mapping[str, str],
        cwd: Path,
        stdin_bytes: bytes | None,
        timeout_seconds: float,
        max_stdout_bytes: int,
        fail_on_stdout_overflow: bool,
        deadline_at: float | None = None,
    ) -> tuple[int, bytes, bytes]:
        now = time.monotonic()
        call_deadline = now + float(timeout_seconds)
        effective_deadline = min(call_deadline, deadline_at) if deadline_at is not None else call_deadline
        if effective_deadline - now <= 0.0:
            raise DeadlineExceededError("no_budget_before_subprocess")
        proc = subprocess.Popen(
            list(argv),
            cwd=str(cwd),
            env=dict(env),
            stdin=subprocess.PIPE if stdin_bytes is not None else subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            start_new_session=True,
        )
        # P1-03/P1-04: ALL child processes (including short commands) pass through unified persistent `register()`!
        self.register(proc, deadline_at=effective_deadline)
        exited_cleanly = False
        try:
            # P1-04: Recalculate strict remaining budget AFTER `Popen` + synchronous `register()` + ledger `fsync`!
            rem_after_register = effective_deadline - time.monotonic()
            if rem_after_register <= 0.0:
                try:
                    self._terminate_process_group(proc, grace_seconds=0.0, deadline_at=effective_deadline)
                except Exception:
                    pass
                exited_cleanly = (proc.poll() is not None) and (not _process_group_alive(proc.pid))
                raise DeadlineExceededError("subprocess_timeout")
            # Reserve a bounded termination slice strictly inside remaining budget; NEVER inflate with a minimum floor!
            term_reserve = min(0.35, rem_after_register * 0.25)
            wait_timeout = rem_after_register - term_reserve
            if wait_timeout <= 0.0:
                try:
                    self._terminate_process_group(
                        proc,
                        grace_seconds=max(0.0, effective_deadline - time.monotonic()),
                        deadline_at=effective_deadline,
                    )
                except Exception:
                    pass
                exited_cleanly = (proc.poll() is not None) and (not _process_group_alive(proc.pid))
                raise DeadlineExceededError("subprocess_timeout")
            out_b, err_b = proc.communicate(input=stdin_bytes, timeout=wait_timeout)
            exited_cleanly = (proc.poll() is not None) and (not _process_group_alive(proc.pid))
        except subprocess.TimeoutExpired:
            rem_term = max(0.0, effective_deadline - time.monotonic())
            try:
                self._terminate_process_group(proc, grace_seconds=rem_term, deadline_at=effective_deadline)
            except Exception:
                pass
            exited_cleanly = (proc.poll() is not None) and (not _process_group_alive(proc.pid))
            raise DeadlineExceededError("subprocess_timeout")
        except DeadlineExceededError:
            raise
        except BaseException:
            # P1-04: On SIGTERM/SIGINT during communicate(), stop the group strictly inside `effective_deadline`!
            rem_term = max(0.0, min(2.0, effective_deadline - time.monotonic()))
            try:
                self._terminate_process_group(proc, grace_seconds=rem_term, deadline_at=effective_deadline)
            except Exception:
                pass
            exited_cleanly = (proc.poll() is not None) and (not _process_group_alive(proc.pid))
            raise
        finally:
            if exited_cleanly:
                for pipe in (proc.stdin, proc.stdout, proc.stderr):
                    if pipe is not None:
                        try:
                            pipe.close()
                        except OSError:
                            pass
                if proc in self._children:
                    self._children.remove(proc)

        if fail_on_stdout_overflow and len(out_b) > max_stdout_bytes:
            raise PayloadTruncatedError("stdout_payload_exceeds_budget")
        return proc.returncode, out_b, err_b

    def run_bounded(
        self,
        argv: Sequence[str],
        *,
        env: Mapping[str, str],
        cwd: Path,
        stdin_bytes: bytes | None = None,
        timeout_seconds: float,
        secrets_to_redact: Iterable[str] = (),
        deadline_at: float | None = None,
    ) -> tuple[int, str, str]:
        """Run a short-lived command with bounded diagnostic stdout/stderr under an un-extendable deadline."""
        _ = secrets_to_redact
        rc, out_b, err_b = self._run_subprocess(
            argv,
            env=env,
            cwd=cwd,
            stdin_bytes=stdin_bytes,
            timeout_seconds=timeout_seconds,
            max_stdout_bytes=self.max_log_bytes,
            fail_on_stdout_overflow=False,
            deadline_at=deadline_at,
        )
        out_s = out_b[: self.max_log_bytes].decode("utf-8", errors="replace")
        err_s = err_b[: self.max_log_bytes].decode("utf-8", errors="replace")
        return rc, out_s, err_s

    def run_capture_payload(
        self,
        argv: Sequence[str],
        *,
        env: Mapping[str, str],
        cwd: Path,
        stdin_bytes: bytes | None = None,
        timeout_seconds: float,
        max_stdout_bytes: int = 8 * 1024 * 1024,
        deadline_at: float | None = None,
    ) -> tuple[int, str, str]:
        """Run command capturing FULL machine stdout (up to `max_stdout_bytes`); fails closed on overflow (P1-14)."""
        rc, out_b, err_b = self._run_subprocess(
            argv,
            env=env,
            cwd=cwd,
            stdin_bytes=stdin_bytes,
            timeout_seconds=timeout_seconds,
            max_stdout_bytes=max_stdout_bytes,
            fail_on_stdout_overflow=True,
            deadline_at=deadline_at,
        )
        out_s = out_b.decode("utf-8", errors="replace")
        err_s = err_b[: self.max_log_bytes].decode("utf-8", errors="replace")
        return rc, out_s, err_s

    @staticmethod
    def _close_proc_pipes(proc: subprocess.Popen[bytes]) -> None:
        for pipe in (proc.stdin, proc.stdout, proc.stderr):
            if pipe is not None:
                try:
                    pipe.close()
                except OSError:
                    pass

    def terminate_all(self, *, grace_seconds: float = 10.0, deadline_at: float | None = None) -> list[str]:
        """Stop all registered child process groups strictly within ONE un-extendable hard deadline (P1-04)."""
        errors: list[str] = []
        now = time.monotonic()
        abs_deadline = min(now + max(0.0, grace_seconds), deadline_at) if deadline_at is not None else (now + max(0.0, grace_seconds))
        if abs_deadline <= now:
            for proc in list(reversed(self._children)):
                if proc.poll() is None or _process_group_alive(proc.pid):
                    try:
                        os.killpg(proc.pid, signal.SIGKILL)
                    except OSError:
                        pass
                    if proc.poll() is None or _process_group_alive(proc.pid):
                        errors.append("child_group_still_alive")
                if proc.poll() is not None and not _process_group_alive(proc.pid):
                    self._close_proc_pipes(proc)
                    if proc in self._children:
                        self._children.remove(proc)
            return errors
        for proc in list(reversed(self._children)):
            rem = max(0.0, abs_deadline - time.monotonic())
            try:
                self._terminate_process_group(proc, grace_seconds=rem, deadline_at=abs_deadline)
                if proc.poll() is None or _process_group_alive(proc.pid):
                    errors.append("child_group_still_alive")
                else:
                    self._close_proc_pipes(proc)
                    if proc in self._children:
                        self._children.remove(proc)
            except Exception as exc:
                if proc.poll() is None or _process_group_alive(proc.pid):
                    errors.append("child_group_still_alive")
                else:
                    self._close_proc_pipes(proc)
                    if proc in self._children:
                        self._children.remove(proc)
                    errors.append(sanitize_error_code(exc, fallback="stop_child_failed"))
        return errors

    @staticmethod
    def _terminate_process_group(
        proc: subprocess.Popen[bytes],
        *,
        grace_seconds: float,
        deadline_at: float | None = None,
    ) -> None:
        pgid = proc.pid
        now = time.monotonic()
        hard_cap = (
            min(now + max(0.0, grace_seconds), deadline_at)
            if deadline_at is not None
            else (now + max(0.0, grace_seconds))
        )
        # Only attempt graceful SIGTERM if enough budget remains strictly inside hard_cap to leave >= 0.08s for SIGKILL reaping.
        if (proc.poll() is None or _process_group_alive(pgid)) and (hard_cap - now) > 0.08:
            try:
                os.killpg(pgid, signal.SIGTERM)
            except ProcessLookupError:
                pass
            except OSError:
                if proc.poll() is None:
                    proc.terminate()
            sigkill_reserve = min(0.5, max(0.08, (hard_cap - time.monotonic()) * 0.5))
            sigterm_end = hard_cap - sigkill_reserve
            while True:
                if proc.poll() is not None and not _process_group_alive(pgid):
                    return
                rem_term = sigterm_end - time.monotonic()
                if rem_term <= 0.0:
                    break
                if proc.poll() is None:
                    try:
                        proc.wait(timeout=min(0.05, rem_term))
                    except subprocess.TimeoutExpired:
                        pass
                else:
                    time.sleep(min(0.02, rem_term))

        if proc.poll() is None or _process_group_alive(pgid):
            try:
                os.killpg(pgid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            except OSError:
                if proc.poll() is None:
                    proc.kill()
            # P1-04: SIGTERM, SIGKILL, and synchronous reap strictly share the original un-extendable `hard_cap`!
            # NEVER extend `hard_cap` (not even by 1ms). When `now >= hard_cap`, perform ONLY non-blocking `proc.poll()`!
            kill_end = hard_cap
            while True:
                if proc.poll() is not None and not _process_group_alive(pgid):
                    return
                rem_kill = kill_end - time.monotonic()
                if rem_kill <= 0.0:
                    break
                if proc.poll() is None:
                    try:
                        proc.wait(timeout=min(0.05, rem_kill))
                    except subprocess.TimeoutExpired:
                        pass
                else:
                    time.sleep(min(0.02, rem_kill))
        if proc.poll() is None or _process_group_alive(pgid):
            raise RuntimeError("process_group_refused_exit")
