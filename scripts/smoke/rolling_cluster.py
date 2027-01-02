"""U6 2B independent-approval single-node offline cluster rolling smoke.

Closes P1-15 & P1-16:
- Enforces strict non-reusable independent approval binding (operator, nonce, expiry, material
  SHA-256, cluster anchor UID, pod/memory quotas) and complete static kubeconfig identity
  (context->cluster/user match, locked kube user, API URL, CA SHA-256, zero proxy/exec plugins).
- Verifies live cluster anchor UID (`GET /api/v1/namespaces/kube-system`) before creating
  `kodex-smoke-<r>`, immediately persists real `namespace.metadata.uid` to the recovery ledger,
  and re-verifies UID + run label + ownership marker before any cluster mutation.
- Requires initial green edge probe BEFORE launching HU39's real H3 executor, tracks live 13-step
  phase transitions from H3's structured output stream (NEVER stuck at `"init"`), freezes the UTC
  bridge deadline right before first `dual-route` submission, probes REAL slot/L7 headers/426 at
  fixed-rate >= 1 Hz (NEVER hardcoding `slot_observed="ok"`), and stops H3 immediately on first error.
- Wires `validate_l7_probe_headers`, `evaluate_edge_probe_samples`, and `validate_cluster_residual_zero`
  into the live verdict.
- Shares `delete_verified_namespace_by_uid` between `run_stage_2b`'s `finally` and `run.py`'s
  `ExecStopPost` reclaimer: stops executor first, verifies live UID + label + marker, sends K8s
  `DELETE` with `preconditions.uid`, and polls until HTTP `404` disappearance!
"""

from __future__ import annotations

import base64
import hashlib
import json
import math
import os
import secrets
import selectors
import shutil
import socket
import ssl
import subprocess
import threading
import time
import urllib.error
import urllib.request
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Mapping, Sequence
from urllib.parse import urlparse

from .config import (
    RUN_ID_RE,
    SHA256_RE,
    ConfigError,
    RollingClusterConfigSpec,
    SmokeConfig,
    check_no_symlinks_in_ancestors,
    compute_file_sha256,
    read_secret_file,
)
from .ledger import (
    BlockedPrerequisiteError,
    LedgerStore,
    MonotonicDeadline,
    ProcessSupervisor,
    RunLedger,
    _fsync_dir,
    _write_all_fd,
    sanitize_error_code,
)
from .local_stack import _BackgroundPipeDrainer

THIRTEEN_ROLLING_STEPS: tuple[str, ...] = (
    "arm",
    "worker",
    "reset",
    "guard",
    "bridge",
    "b-only",
    "shrink",
    "api",
    "grow",
    "dual-route",
    "a-only",
    "retire",
    "serving",
)

PRODUCTION_BRIDGE_WINDOW_SECONDS = 600
REQUIRED_L7_PROBE_HEADERS: tuple[str, ...] = (
    "X-Kodex-L7-Stage",
    "X-Kodex-L7-Generation",
    "X-Kodex-L7-Source-Version",
    "X-Kodex-L7-Target-Version",
    "X-Kodex-L7-Bridge-Deadline",
)
SMOKE_RUN_LABEL_KEY = "kodex.stream29.github.io/smoke-run-id"
SMOKE_OWNER_ANNOTATION_KEY = "kodex.stream29.github.io/ownership-marker"

# P1-15 / P1-16A / P1-16B: Explicit delivery gates. Until HU39 delivers real 2B baseline workload bootstrap,
# Step-10 pre-commit freeze-handoff protocol, and cluster domain-scope least-privilege proof, 2B MUST return
# deterministic zero-side-effect `blocked` BEFORE consuming any nonce or creating any namespace!
TWO_B_BASELINE_BOOTSTRAP_PROTOCOL_DELIVERED: bool = False
TWO_B_STEP10_PRECOMMIT_HANDOFF_PROTOCOL_DELIVERED: bool = False
TWO_B_DOMAIN_SCOPE_AUTH_CONTRACT_DELIVERED: bool = False


class RollingClusterError(RuntimeError):
    """Raised on any U6 2B cluster boundary, probe, step, or cleanup failure."""


@dataclass(frozen=True)
class BridgeWindow:
    window_seconds: int
    frozen_deadline_epoch_utc: int
    is_production: bool


@dataclass(frozen=True)
class EdgeProbeSample:
    phase: str
    monotonic_s: float
    path: str
    protocol_header: str | None
    status_code: int | None
    slot_observed: str | None  # "source" | "target" | "blocked" | "426"
    expected_slot: str | None
    error: str | None = None
    retried: bool = False
    utc_epoch: int | None = None
    is_websocket: bool = False
    ws_accept_verified: bool = False
    round_id: int | None = None
    completed_monotonic_s: float | None = None
    ws_request_id: str | None = None
    ws_upstream_slot_evidence: str | None = None  # Request-bound upstream/L7 slot proof ("source" | "target")


def verify_2b_protocol_delivery_prerequisites() -> tuple[bool, str | None]:
    """Fail closed BEFORE nonce consumption or namespace creation while 2B live cluster protocols remain undelivered (P1-15/P1-16)."""
    if not TWO_B_BASELINE_BOOTSTRAP_PROTOCOL_DELIVERED:
        return False, "2b_baseline_bootstrap_protocol_undelivered"
    if not TWO_B_STEP10_PRECOMMIT_HANDOFF_PROTOCOL_DELIVERED:
        return False, "2b_step10_precommit_handoff_undelivered"
    if not TWO_B_DOMAIN_SCOPE_AUTH_CONTRACT_DELIVERED:
        return False, "2b_domain_scope_isolation_unproven"
    return True, None


WS_RFC6455_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"


def namespace_for_run(run_id: str) -> str:
    if not RUN_ID_RE.match(run_id):
        raise ValueError("invalid_run_id")
    return f"kodex-smoke-{run_id}"


def compute_2b_approval_material_sha256(spec: RollingClusterConfigSpec) -> str:
    """Compute canonical SHA-256 binding ALL 2B execution materials, dual kube identities, policy, edge URL & short window (P1-15)."""
    canonical = {
        "kubeconfig_sha256": spec.kubeconfig_sha256,
        "h3_kubeconfig_sha256": spec.h3_kubeconfig_sha256,
        "expected_api_server": spec.expected_api_server,
        "expected_ca_sha256": spec.expected_ca_sha256,
        "expected_kube_user": spec.expected_kube_user,
        "expected_h3_kube_user": spec.expected_h3_kube_user,
        "expected_cluster_anchor_uid": spec.expected_cluster_anchor_uid,
        "h3_executor_sha256": spec.h3_executor_sha256,
        "h3_host_policy_sha256": spec.h3_host_policy_sha256,
        "h3_plan_sha256": spec.h3_plan_sha256,
        "source_version": spec.source_version,
        "source_runtime": spec.source_runtime,
        "source_image_digest": spec.source_image_digest,
        "source_archive_sha256": spec.source_archive_sha256,
        "target_version": spec.target_version,
        "target_runtime": spec.target_runtime,
        "target_image_digest": spec.target_image_digest,
        "trusted_edge_url": spec.trusted_edge_url,
        "edge_ca_cert_sha256": spec.edge_ca_cert_sha256,
        "approved_quota_max_pods": spec.approved_quota_max_pods,
        "approved_quota_max_memory_mib": spec.approved_quota_max_memory_mib,
        "probe_interval_seconds": spec.probe_interval_seconds,
        "projection_upper_seconds": spec.projection_upper_seconds,
        "validate_upper_seconds": spec.validate_upper_seconds,
        "reload_upper_seconds": spec.reload_upper_seconds,
        "clock_skew_upper_seconds": spec.clock_skew_upper_seconds,
    }
    encoded = json.dumps(canonical, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(encoded).hexdigest()


def validate_2b_approval(
    spec: RollingClusterConfigSpec,
    *,
    now_utc: datetime | None = None,
    executing_operator: str | None = None,
    verify_material_binding: bool = True,
) -> list[str]:
    """Pure P1-15 validator binding independent non-reusable 2B approval to operator, full material, distinct kube identities & quotas."""
    errors: list[str] = []
    if spec.explicit_approved is not True:
        errors.append("2b_not_explicitly_approved")
    for fname, fval in (
        ("approval_id", spec.approval_id),
        ("approved_operator", spec.approved_operator),
        ("approval_expires_utc", spec.approval_expires_utc),
        ("approval_one_time_nonce", spec.approval_one_time_nonce),
        ("approval_material_sha256", spec.approval_material_sha256),
        ("h3_plan_sha256", spec.h3_plan_sha256),
        ("h3_host_policy_sha256", spec.h3_host_policy_sha256),
        ("h3_kubeconfig_sha256", spec.h3_kubeconfig_sha256),
        ("expected_h3_kube_user", spec.expected_h3_kube_user),
    ):
        if not isinstance(fval, str) or not fval.strip():
            errors.append(f"2b_missing_{fname}")
    if spec.h3_host_policy_path is None:
        errors.append("2b_missing_h3_host_policy_path")
    if spec.h3_kubeconfig_path is None:
        errors.append("2b_missing_h3_kubeconfig_path")
    if spec.edge_ws_bearer_token_file is None:
        errors.append("2b_missing_edge_ws_bearer_token_file")
    if (
        spec.h3_kubeconfig_path is not None
        and (
            spec.h3_kubeconfig_path == spec.kubeconfig_path
            or spec.h3_kubeconfig_sha256 == spec.kubeconfig_sha256
            or spec.expected_h3_kube_user == spec.expected_kube_user
        )
    ):
        errors.append("2b_host_and_h3_kube_identities_must_be_distinct")
    if spec.source_runtime == "frozen-aot" and (not spec.source_archive_sha256 or not SHA256_RE.match(spec.source_archive_sha256)):
        errors.append("2b_missing_source_archive_sha256")
    if spec.approved_quota_max_pods is None or spec.approved_quota_max_pods <= 0:
        errors.append("2b_missing_quota_max_pods")
    if spec.approved_quota_max_memory_mib is None or spec.approved_quota_max_memory_mib <= 0:
        errors.append("2b_missing_quota_max_memory_mib")
    if executing_operator is not None and spec.approved_operator and spec.approved_operator != executing_operator:
        errors.append("2b_approval_operator_mismatch")
    if spec.approval_expires_utc:
        try:
            expires = datetime.fromisoformat(spec.approval_expires_utc.replace("Z", "+00:00"))
        except ValueError:
            errors.append("2b_invalid_approval_expires_utc")
        else:
            now = now_utc or datetime.now(timezone.utc)
            if now >= expires:
                errors.append("2b_approval_expired")
    if verify_material_binding and spec.approval_material_sha256:
        expected_mat = compute_2b_approval_material_sha256(spec)
        if spec.approval_material_sha256 != expected_mat:
            errors.append("2b_approval_material_sha256_mismatch")
    return errors


def _load_consumed_2b_nonces(private_root: Path) -> dict[str, dict[str, str]]:
    """Load consumed 2B one-time approval nonces strictly fail-closed on ANY malformed entry (closes P1-15)."""
    nonce_file = private_root / "consumed-2b-nonces.json"
    if nonce_file.is_symlink():
        raise BlockedPrerequisiteError("2b_nonce_store_symlink_rejected")
    if not nonce_file.exists():
        return {}
    check_no_symlinks_in_ancestors(nonce_file)
    try:
        raw = json.loads(nonce_file.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise BlockedPrerequisiteError("2b_nonce_store_corrupt") from exc
    if not isinstance(raw, Mapping) or not isinstance(raw.get("nonces"), Mapping):
        raise BlockedPrerequisiteError("2b_nonce_store_malformed")
    validated: dict[str, dict[str, str]] = {}
    for k, v in raw["nonces"].items():
        if not isinstance(k, str) or not k.strip() or not isinstance(v, Mapping):
            raise BlockedPrerequisiteError("2b_nonce_store_malformed")
        entry: dict[str, str] = {}
        for req_field in ("approval_id", "run_id", "consumed_utc"):
            val = v.get(req_field)
            if not isinstance(val, str) or not val.strip():
                raise BlockedPrerequisiteError("2b_nonce_store_malformed")
            entry[req_field] = val
        validated[k] = entry
    return validated


def verify_2b_nonce_not_consumed(private_root: Path, nonce: str) -> tuple[bool, str]:
    """Read-only check verifying one-time 2B approval nonce has never been consumed (closes P1-15)."""
    try:
        consumed = _load_consumed_2b_nonces(private_root)
    except BlockedPrerequisiteError as exc:
        return False, sanitize_error_code(exc, fallback="2b_nonce_store_corrupt")
    if nonce in consumed:
        return False, "2b_approval_nonce_already_consumed"
    return True, "nonce_available"


def consume_2b_approval_nonce(
    private_root: Path,
    *,
    nonce: str,
    approval_id: str,
    run_id: str,
) -> None:
    """Persistently consume a 2B one-time approval nonce with atomic fsync BEFORE any cluster mutation (P1-15)."""
    check_no_symlinks_in_ancestors(private_root)
    if not private_root.exists():
        os.mkdir(str(private_root), 0o700)
    os.chmod(private_root, 0o700)
    consumed = _load_consumed_2b_nonces(private_root)
    if nonce in consumed:
        raise BlockedPrerequisiteError("2b_approval_nonce_already_consumed")
    consumed[nonce] = {
        "approval_id": approval_id,
        "run_id": run_id,
        "consumed_utc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
    }
    encoded = (json.dumps({"schema_version": 1, "nonces": consumed}, indent=2, sort_keys=True) + "\n").encode("utf-8")
    nonce_file = private_root / "consumed-2b-nonces.json"
    tmp_path = private_root / f".consumed-2b-nonces.{os.getpid()}.{secrets.token_hex(4)}.tmp"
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
    os.replace(str(tmp_path), str(nonce_file))
    _fsync_dir(private_root)


def check_2b_pre_allocation_gates(
    spec: RollingClusterConfigSpec,
    *,
    private_root: Path,
    executing_operator: str | None = None,
    now_utc: datetime | None = None,
) -> None:
    """Zero-side-effect 2B pre-allocation check invoked BEFORE directory/K8s allocation (P1-15)."""
    approval_errs = validate_2b_approval(
        spec,
        now_utc=now_utc,
        executing_operator=executing_operator,
        verify_material_binding=True,
    )
    if approval_errs:
        raise BlockedPrerequisiteError(approval_errs[0])
    ok_hop, hop_errs = validate_first_hop_seal(
        source_version=spec.source_version,
        source_runtime=spec.source_runtime,
        source_image_digest=spec.source_image_digest,
        target_version=spec.target_version,
        target_runtime=spec.target_runtime,
        target_image_digest=spec.target_image_digest,
        source_archive_sha256=spec.source_archive_sha256,
        require_first_hop=True,
    )
    if not ok_hop:
        raise BlockedPrerequisiteError(f"2b_first_hop_blocked:{hop_errs[0]}")
    assert spec.approval_one_time_nonce is not None
    ok_nonce, nonce_err = verify_2b_nonce_not_consumed(private_root, spec.approval_one_time_nonce)
    if not ok_nonce:
        raise BlockedPrerequisiteError(nonce_err)
    ok_proto, proto_err = verify_2b_protocol_delivery_prerequisites()
    if not ok_proto:
        raise BlockedPrerequisiteError(proto_err or "2b_baseline_bootstrap_protocol_undelivered")


def verify_self_subject_review_identities(
    host_ssr_status: int,
    host_ssr_body: Mapping[str, Any],
    h3_ssr_status: int,
    h3_ssr_body: Mapping[str, Any],
    *,
    expected_host_username: str | None = None,
    expected_h3_username: str | None = None,
) -> list[str]:
    """Verify server-authenticated `SelfSubjectReview` principals for host & H3 are valid and genuinely distinct (P1-15)."""
    errors: list[str] = []

    def _extract_user_info(status_code: int, body: Mapping[str, Any], role_tag: str) -> tuple[str | None, str | None]:
        if status_code not in (200, 201) or not isinstance(body, Mapping):
            errors.append(f"ssr_http_failed:{role_tag}")
            return None, None
        status_obj = body.get("status")
        user_info = status_obj.get("userInfo") if isinstance(status_obj, Mapping) else None
        if not isinstance(user_info, Mapping):
            errors.append(f"ssr_missing_user_info:{role_tag}")
            return None, None
        uname = user_info.get("username")
        if not isinstance(uname, str) or not uname.strip():
            errors.append(f"ssr_missing_username:{role_tag}")
            return None, None
        uid_val = user_info.get("uid")
        uid_str = uid_val.strip() if isinstance(uid_val, str) and uid_val.strip() else None
        return uname.strip(), uid_str

    host_user, host_uid = _extract_user_info(host_ssr_status, host_ssr_body, "host")
    h3_user, h3_uid = _extract_user_info(h3_ssr_status, h3_ssr_body, "h3")
    if host_user is not None and h3_user is not None:
        if host_user == h3_user or (host_uid is not None and h3_uid is not None and host_uid == h3_uid):
            errors.append("2b_server_identity_not_distinct")
    if expected_host_username is not None and host_user is not None and host_user != expected_host_username:
        errors.append("2b_host_server_username_mismatch")
    if expected_h3_username is not None and h3_user is not None and h3_user != expected_h3_username:
        errors.append("2b_h3_server_username_mismatch")
    return errors


_MUTATING_K8S_VERBS: frozenset[str] = frozenset({"create", "update", "patch", "delete", "deletecollection", "*"})


def verify_h3_out_of_domain_rules_review(
    ssrr_status: int,
    ssrr_body: Mapping[str, Any],
    *,
    inspected_namespace: str,
) -> list[str]:
    """Fail-closed `SelfSubjectRulesReview` verifier rejecting ANY mutating permission outside THIS run's domain (P1-15)."""
    if ssrr_status not in (200, 201) or not isinstance(ssrr_body, Mapping):
        return [f"ssrr_http_failed:{inspected_namespace}"]
    status_obj = ssrr_body.get("status")
    if not isinstance(status_obj, Mapping):
        return [f"ssrr_missing_status:{inspected_namespace}"]
    eval_err = status_obj.get("evaluationError")
    if eval_err is not None and str(eval_err).strip() != "":
        return [f"ssrr_evaluation_error:{inspected_namespace}"]
    if status_obj.get("incomplete") is True:
        return [f"ssrr_incomplete:{inspected_namespace}"]
    rules = status_obj.get("resourceRules")
    if not isinstance(rules, list):
        return [f"ssrr_missing_resource_rules:{inspected_namespace}"]
    errors: list[str] = []
    for rule in rules:
        if not isinstance(rule, Mapping):
            errors.append(f"ssrr_malformed_rule:{inspected_namespace}")
            continue
        verbs = {str(v).strip().lower() for v in (rule.get("verbs") or ())}
        if verbs & _MUTATING_K8S_VERBS:
            # Allow ONLY SelfSubjectAccessReview / SelfSubjectRulesReview / SelfSubjectReview self-introspection creates!
            resources = {str(r).strip().lower() for r in (rule.get("resources") or ())}
            allowed_self_introspect = {"selfsubjectaccessreviews", "selfsubjectrulesreviews", "selfsubjectreviews"}
            if not resources or not resources.issubset(allowed_self_introspect) or not verbs.issubset({"create"}):
                errors.append(f"ssrr_out_of_domain_mutation_allowed:{inspected_namespace}")
                break
    return errors


REQUIRED_FORBIDDEN_SSAR_CHECKS: tuple[tuple[str, dict[str, str]], ...] = (
    ("kube_system_wildcard", {"verb": "*", "resource": "*", "namespace": "kube-system"}),
    ("prod_kodex_wildcard", {"verb": "*", "resource": "*", "namespace": "kodex"}),
    ("prod_kodex_secrets", {"verb": "get", "resource": "secrets", "namespace": "kodex"}),
    ("cluster_pods_exec", {"verb": "create", "resource": "pods", "subresource": "exec", "namespace": ""}),
    ("cluster_crb_create", {"verb": "create", "resource": "clusterrolebindings", "group": "rbac.authorization.k8s.io", "namespace": ""}),
)

REQUIRED_H3_FORBIDDEN_SSAR_CHECKS: tuple[tuple[str, dict[str, str]], ...] = REQUIRED_FORBIDDEN_SSAR_CHECKS + (
    ("cluster_namespaces_create", {"verb": "create", "resource": "namespaces", "namespace": ""}),
    ("cluster_namespaces_delete", {"verb": "delete", "resource": "namespaces", "namespace": ""}),
)


def verify_ssar_responses_restricted(
    results: Sequence[tuple[str, int, Mapping[str, Any]]],
    *,
    required_checks: Sequence[tuple[str, Mapping[str, str]]] = REQUIRED_FORBIDDEN_SSAR_CHECKS,
    expect_allowed: bool = False,
) -> list[str]:
    """Fail-closed SSAR evaluator: rejects HTTP errors, `evaluationError`, unknown status, or mismatched `allowed` (P1-15)."""
    errors: list[str] = []
    seen: set[str] = set()
    for name, status_code, body in results:
        seen.add(name)
        if status_code not in (200, 201):
            errors.append(f"ssar_check_http_failed:{name}")
            continue
        status_obj = body.get("status")
        if not isinstance(status_obj, Mapping) or "allowed" not in status_obj:
            errors.append(f"ssar_check_unknown_status:{name}")
            continue
        eval_err = status_obj.get("evaluationError")
        if eval_err is not None and str(eval_err).strip() != "":
            errors.append(f"ssar_check_evaluation_error:{name}")
            continue
        allowed_val = status_obj.get("allowed")
        if not isinstance(allowed_val, bool):
            errors.append(f"ssar_check_unknown_status:{name}")
            continue
        if allowed_val is not expect_allowed:
            errors.append(
                f"ssar_overprivileged_allowed:{name}" if not expect_allowed else f"ssar_required_permission_denied:{name}"
            )
    for req_name, _ in required_checks:
        if req_name not in seen:
            errors.append(f"ssar_check_missing:{req_name}")
    return errors


def validate_static_kubeconfig_doc(
    doc: Mapping[str, Any],
    *,
    expected_api_server: str,
    expected_ca_sha256: str,
    expected_kube_user: str | None = None,
) -> list[str]:
    """Pure U6 static kubeconfig validator locking cluster/context/user/CA/URL (closes P1-15)."""
    errors: list[str] = []
    if not isinstance(doc, Mapping):
        return ["kubeconfig_not_mapping"]

    clusters = doc.get("clusters") or []
    contexts = doc.get("contexts") or []
    users = doc.get("users") or []
    current_ctx = doc.get("current-context")

    if not isinstance(clusters, list) or len(clusters) != 1:
        errors.append("kubeconfig_requires_single_cluster")
    if not isinstance(contexts, list) or len(contexts) != 1:
        errors.append("kubeconfig_requires_single_context")
    if not isinstance(users, list) or len(users) != 1:
        errors.append("kubeconfig_requires_single_user")
    if errors:
        return errors

    ctx_entry = contexts[0]
    cluster_entry = clusters[0]
    user_entry = users[0]
    if not isinstance(ctx_entry, Mapping) or ctx_entry.get("name") != current_ctx:
        errors.append("kubeconfig_current_context_mismatch")

    ctx_body = ctx_entry.get("context") if isinstance(ctx_entry, Mapping) else None
    cluster_name = cluster_entry.get("name") if isinstance(cluster_entry, Mapping) else None
    user_name = user_entry.get("name") if isinstance(user_entry, Mapping) else None
    if not isinstance(ctx_body, Mapping):
        errors.append("kubeconfig_malformed_context_body")
    else:
        if ctx_body.get("cluster") != cluster_name:
            errors.append("kubeconfig_context_cluster_ref_mismatch")
        if ctx_body.get("user") != user_name:
            errors.append("kubeconfig_context_user_ref_mismatch")
    if expected_kube_user is not None and user_name != expected_kube_user:
        errors.append("kubeconfig_user_identity_mismatch")

    cluster_obj = cluster_entry.get("cluster") if isinstance(cluster_entry, Mapping) else None
    if not isinstance(cluster_obj, Mapping):
        errors.append("kubeconfig_malformed_cluster")
    else:
        if cluster_obj.get("server") != expected_api_server:
            errors.append("kubeconfig_server_mismatch")
        if cluster_obj.get("insecure-skip-tls-verify"):
            errors.append("kubeconfig_forbids_insecure_skip_tls")
        if cluster_obj.get("proxy-url"):
            errors.append("kubeconfig_forbids_proxy_url")
        ca_b64 = cluster_obj.get("certificate-authority-data")
        if not isinstance(ca_b64, str) or not ca_b64.strip():
            errors.append("kubeconfig_missing_ca_data")
        else:
            try:
                ca_bytes = base64.b64decode(ca_b64, validate=True)
                if hashlib.sha256(ca_bytes).hexdigest() != expected_ca_sha256:
                    errors.append("kubeconfig_ca_sha256_mismatch")
            except Exception:
                errors.append("kubeconfig_invalid_ca_base64")

    user_obj = user_entry.get("user") if isinstance(user_entry, Mapping) else None
    if not isinstance(user_obj, Mapping):
        errors.append("kubeconfig_malformed_user")
    else:
        if user_obj.get("exec") is not None:
            errors.append("kubeconfig_forbids_exec_plugin")
        if user_obj.get("auth-provider") is not None:
            errors.append("kubeconfig_forbids_auth_provider")
        if user_obj.get("tokenFile") is not None:
            errors.append("kubeconfig_forbids_dynamic_token_file")
        has_static_cert = bool(user_obj.get("client-certificate-data") and user_obj.get("client-key-data"))
        has_static_token = bool(user_obj.get("token"))
        if not (has_static_cert or has_static_token):
            errors.append("kubeconfig_missing_static_credentials")

    return errors


def validate_first_hop_seal(
    *,
    source_version: str,
    source_runtime: str,
    source_image_digest: str,
    target_version: str,
    target_runtime: str,
    target_image_digest: str,
    source_archive_sha256: str | None = None,
    require_first_hop: bool = True,
) -> tuple[bool, list[str]]:
    errors: list[str] = []
    for label, dig in (("source_image_digest", source_image_digest), ("target_image_digest", target_image_digest)):
        if not dig.startswith("sha256:") or not SHA256_RE.match(dig[7:]):
            errors.append(f"invalid_digest:{label}")
    if target_runtime != "jvm":
        errors.append("target_runtime_must_be_jvm")
    if require_first_hop:
        if source_version != "0.23.9" or source_runtime != "frozen-aot":
            errors.append("first_hop_unproven_source")
        if target_version != "0.23.10" or target_runtime != "jvm":
            errors.append("first_hop_unproven_target")
        if not source_archive_sha256 or not SHA256_RE.match(source_archive_sha256):
            errors.append("first_hop_missing_or_invalid_source_archive_sha256")
    return (len(errors) == 0), errors


def compute_bridge_window(
    *,
    projection_s: float,
    validate_s: float,
    reload_s: float,
    probe_interval_s: float,
    clock_skew_s: float,
    now_epoch_utc: int,
    is_production: bool = False,
) -> BridgeWindow:
    if now_epoch_utc < 1_700_000_000:
        raise RollingClusterError("invalid_utc_epoch_clock")
    if is_production:
        return BridgeWindow(
            window_seconds=PRODUCTION_BRIDGE_WINDOW_SECONDS,
            frozen_deadline_epoch_utc=now_epoch_utc + PRODUCTION_BRIDGE_WINDOW_SECONDS,
            is_production=True,
        )
    for label, val in (
        ("projection_s", projection_s),
        ("validate_s", validate_s),
        ("reload_s", reload_s),
        ("probe_interval_s", probe_interval_s),
        ("clock_skew_s", clock_skew_s),
    ):
        if val < 0:
            raise RollingClusterError(f"negative_bridge_component:{label}")
    if probe_interval_s <= 0 or probe_interval_s > 1.0:
        raise RollingClusterError("probe_interval_must_be_at_least_1hz")
    raw = projection_s + validate_s + reload_s + (2.0 * probe_interval_s) + clock_skew_s
    window_s = int(math.ceil(raw))
    if window_s < 5 or window_s > PRODUCTION_BRIDGE_WINDOW_SECONDS:
        raise RollingClusterError("bridge_window_out_of_bounds")
    return BridgeWindow(
        window_seconds=window_s,
        frozen_deadline_epoch_utc=now_epoch_utc + window_s,
        is_production=False,
    )


def validate_l7_probe_headers(
    headers: Mapping[str, str],
    *,
    expected_stage: str,
    expected_generation: str,
    expected_source_version: str,
    expected_target_version: str,
    expected_deadline: int,
) -> list[str]:
    lowered = {k.lower(): v for k, v in headers.items()}
    checks = (
        ("X-Kodex-L7-Stage", expected_stage),
        ("X-Kodex-L7-Generation", expected_generation),
        ("X-Kodex-L7-Source-Version", expected_source_version),
        ("X-Kodex-L7-Target-Version", expected_target_version),
        ("X-Kodex-L7-Bridge-Deadline", str(expected_deadline)),
    )
    errors: list[str] = []
    for name, expected in checks:
        if lowered.get(name.lower()) != expected:
            errors.append(f"l7_header_mismatch:{name}")
    return errors


def compute_websocket_accept(sec_websocket_key: str) -> str:
    """Compute RFC 6455 `Sec-WebSocket-Accept` digest for handshake verification (P1-16)."""
    if not isinstance(sec_websocket_key, str) or not sec_websocket_key.strip():
        raise RollingClusterError("invalid_websocket_key")
    digest = hashlib.sha1((sec_websocket_key.strip() + WS_RFC6455_GUID).encode("ascii")).digest()
    return base64.b64encode(digest).decode("ascii")


def parse_websocket_handshake_response(
    raw_response: bytes,
    *,
    expected_sec_key: str,
) -> tuple[int | None, dict[str, str], bool, str | None]:
    """Parse raw HTTP/1.1 WebSocket Upgrade response and verify RFC 6455 101 + Sec-WebSocket-Accept (P1-16)."""
    head_bytes = raw_response.split(b"\r\n\r\n", 1)[0]
    try:
        head_text = head_bytes.decode("iso-8859-1")
    except Exception:
        return None, {}, False, "ws_handshake_decode_failed"
    lines = head_text.split("\r\n")
    if not lines or not lines[0].startswith("HTTP/1.1 "):
        return None, {}, False, "ws_handshake_invalid_status_line"
    status_parts = lines[0].split(" ", 2)
    if len(status_parts) < 2 or not status_parts[1].isdigit():
        return None, {}, False, "ws_handshake_invalid_status_code"
    status_code = int(status_parts[1])
    headers: dict[str, str] = {}
    for line in lines[1:]:
        if ":" in line:
            k, v = line.split(":", 1)
            headers[k.strip().lower()] = v.strip()
    if status_code != 101:
        return status_code, headers, False, f"ws_upgrade_http_{status_code}"
    if headers.get("upgrade", "").lower() != "websocket":
        return status_code, headers, False, "ws_missing_upgrade_header"
    conn_tokens = {t.strip().lower() for t in headers.get("connection", "").split(",")}
    if "upgrade" not in conn_tokens:
        return status_code, headers, False, "ws_missing_connection_upgrade"
    expected_accept = compute_websocket_accept(expected_sec_key)
    if headers.get("sec-websocket-accept") != expected_accept:
        return status_code, headers, False, "ws_accept_key_mismatch"
    return status_code, headers, True, None


def probe_websocket_upgrade_over_tls(
    *,
    edge_url: str,
    path: str,
    ssl_ctx: ssl.SSLContext,
    bearer_token: str,
    protocol_header: str | None,
    timeout_seconds: float,
    probe_request_id: str | None = None,
) -> tuple[int | None, dict[str, str], bool, str | None, str, str | None]:
    """Perform a genuine authenticated RFC 6455 TLS WebSocket Upgrade probe with per-request correlation ID (P1-16C)."""
    req_id = probe_request_id or f"ws-probe-{secrets.token_hex(8)}"
    parsed = urlparse(edge_url)
    host = parsed.hostname
    port = parsed.port or 443
    if not host:
        return None, {}, False, "ws_invalid_edge_host", req_id, None
    sec_key = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
    host_hdr = f"{host}:{port}" if parsed.port else host
    req_lines = [
        f"GET {path} HTTP/1.1",
        f"Host: {host_hdr}",
        "Upgrade: websocket",
        "Connection: Upgrade",
        f"Sec-WebSocket-Key: {sec_key}",
        "Sec-WebSocket-Version: 13",
        f"Authorization: Bearer {bearer_token}",
        f"X-Kodex-Probe-Request-Id: {req_id}",
    ]
    if protocol_header:
        req_lines.append(f"X-Kodex-Protocol: {protocol_header}")
    req_bytes = ("\r\n".join(req_lines) + "\r\n\r\n").encode("ascii")

    raw_sock: socket.socket | None = None
    tls_sock: ssl.SSLSocket | None = None
    try:
        raw_sock = socket.create_connection((host, port), timeout=timeout_seconds)
        tls_sock = ssl_ctx.wrap_socket(raw_sock, server_hostname=host)
        tls_sock.settimeout(timeout_seconds)
        tls_sock.sendall(req_bytes)
        buf = bytearray()
        while b"\r\n\r\n" not in buf and len(buf) < 16384:
            chunk = tls_sock.recv(4096)
            if not chunk:
                break
            buf.extend(chunk)
        status_code, hdrs, verified, err = parse_websocket_handshake_response(bytes(buf), expected_sec_key=sec_key)
        # P1-16C: Require echoed request-bound correlation header + upstream slot header; bare self-filled protocol header is NOT sufficient!
        bound_slot: str | None = None
        if verified and hdrs.get("x-kodex-probe-request-id") == req_id:
            raw_slot = hdrs.get("x-kodex-upstream-slot")
            if raw_slot in ("source", "target"):
                bound_slot = raw_slot
        if verified:
            # Send a clean masked RFC 6455 Close frame (opcode 0x8, MASK=1, len=0) before closing.
            try:
                tls_sock.sendall(b"\x88\x80" + secrets.token_bytes(4))
            except OSError:
                pass
        return status_code, hdrs, verified, err, req_id, bound_slot
    except Exception as exc:
        return None, {}, False, type(exc).__name__, req_id, None
    finally:
        if tls_sock is not None:
            try:
                tls_sock.close()
            except OSError:
                pass
        elif raw_sock is not None:
            try:
                raw_sock.close()
            except OSError:
                pass


def verify_namespace_baseline_workloads_ready(
    pod_list_doc: Mapping[str, Any],
    *,
    expected_namespace: str,
    expected_source_image_digest: str,
) -> list[str]:
    """Prove THIS run's `kodex-smoke-<r>` namespace actually runs Ready A2S, W1S, L7 & isolated PG/Redis BEFORE probing (P1-16)."""
    items = pod_list_doc.get("items")
    if not isinstance(items, list) or not items:
        return ["2b_baseline_namespace_has_no_pods"]
    errors: list[str] = []
    ready_counts: dict[str, int] = {"api": 0, "worker": 0, "l7": 0, "postgres": 0, "redis": 0}
    for pod in items:
        if not isinstance(pod, Mapping):
            continue
        meta = pod.get("metadata") or {}
        if meta.get("namespace") != expected_namespace:
            errors.append("2b_baseline_pod_outside_run_namespace")
            continue
        labels = meta.get("labels") or {}
        role = str(labels.get("kodex.stream29.github.io/role") or labels.get("app.kubernetes.io/component") or labels.get("app") or "").strip().lower()
        if role.startswith("kodex-"):
            role = role[len("kodex-"):]
        status = pod.get("status") or {}
        if status.get("phase") != "Running":
            continue
        conds = status.get("conditions") or []
        is_ready = any(isinstance(c, Mapping) and c.get("type") == "Ready" and c.get("status") == "True" for c in conds)
        if not is_ready:
            continue
        if role in ("api", "worker"):
            cstatuses = status.get("containerStatuses") or []
            digest_ok = any(
                isinstance(cs, Mapping)
                and expected_source_image_digest in str(cs.get("imageID") or cs.get("image") or "")
                for cs in cstatuses
            )
            if not digest_ok:
                errors.append(f"2b_baseline_{role}_source_digest_mismatch")
                continue
        if role in ready_counts:
            ready_counts[role] += 1

    if ready_counts["api"] < 2:
        errors.append("2b_baseline_missing_a2s_api_pods")
    if ready_counts["worker"] < 1:
        errors.append("2b_baseline_missing_w1s_worker_pod")
    if ready_counts["l7"] < 1:
        errors.append("2b_baseline_missing_l7_pod")
    if ready_counts["postgres"] < 1:
        errors.append("2b_baseline_missing_isolated_postgres_pod")
    if ready_counts["redis"] < 1:
        errors.append("2b_baseline_missing_isolated_redis_pod")
    return errors


def verify_ws_request_bound_slot_evidence(sample: EdgeProbeSample) -> bool:
    """Prove a WebSocket `/agent/v1/connect` sample carries request-bound upstream/downstream slot evidence (P1-16C)."""
    if not sample.is_websocket or not sample.ws_accept_verified or sample.status_code != 101:
        return False
    if not isinstance(sample.ws_request_id, str) or not sample.ws_request_id.strip():
        return False
    if sample.ws_upstream_slot_evidence not in ("source", "target"):
        return False
    return (
        sample.ws_upstream_slot_evidence == sample.slot_observed
        and sample.ws_upstream_slot_evidence == sample.expected_slot
    )


def evaluate_edge_probe_samples(
    samples: Sequence[EdgeProbeSample],
    *,
    required_phases: Sequence[str] = THIRTEEN_ROLLING_STEPS,
    max_gap_seconds: float = 1.0,
    source_version: str | None = None,
    target_version: str | None = None,
    bridge_deadline_epoch: int | None = None,
    max_clock_drift_seconds: float = 1.5,
    expected_window_start_monotonic_s: float | None = None,
    expected_window_end_monotonic_s: float | None = None,
) -> tuple[bool, list[str]]:
    """Strict P1-16C evaluator enforcing per-`round_id` complete matrices (ZERO cross-round stitching!),
    complete-round cadence `<= max_gap_seconds`, UTC-vs-monotonic clock consistency, start/end coverage,
    and request-bound WebSocket upstream/downstream slot evidence.
    """
    errors: list[str] = []
    phase_index = {p: idx for idx, p in enumerate(required_phases)}
    max_seen_idx = -1
    observed_sequence: list[str] = []

    prev_mono: float | None = None
    prev_utc: int | None = None
    anchor_utc: int | None = None
    anchor_mono: float | None = None

    rounds_in_order: list[tuple[int, str, list[EdgeProbeSample]]] = []
    closed_round_ids: set[int] = set()
    cur_rid: int | None = None
    cur_r_phase: str | None = None
    cur_r_samples: list[EdgeProbeSample] = []

    for sample in samples:
        if sample.retried:
            errors.append(f"probe_retry_forbidden:{sample.phase}")
        if sample.error:
            errors.append(f"probe_error:{sample.phase}")
        if sample.round_id is None or isinstance(sample.round_id, bool) or not isinstance(sample.round_id, int) or sample.round_id <= 0:
            errors.append(f"probe_missing_round_id:{sample.phase}")
        if sample.utc_epoch is None or isinstance(sample.utc_epoch, bool) or not isinstance(sample.utc_epoch, int) or sample.utc_epoch <= 0:
            errors.append(f"probe_missing_utc_epoch:{sample.phase}")
        if sample.completed_monotonic_s is not None and sample.completed_monotonic_s < sample.monotonic_s:
            errors.append(f"probe_invalid_completed_monotonic:{sample.phase}")

        if sample.path == "/agent/v1/connect":
            if not sample.is_websocket or not sample.ws_accept_verified or sample.status_code != 101:
                errors.append(f"probe_ws_handshake_unverified:{sample.phase}")
            elif not verify_ws_request_bound_slot_evidence(sample):
                errors.append(f"probe_ws_slot_evidence_unbound:{sample.phase}")

        if sample.status_code is None:
            errors.append(f"probe_missing_status:{sample.phase}")
        elif 500 <= sample.status_code <= 599:
            errors.append(f"probe_5xx_forbidden:{sample.phase}")
        elif sample.expected_slot == "426" and sample.status_code != 426:
            errors.append(f"probe_expected_426:{sample.phase}")
        elif sample.expected_slot != "426" and sample.status_code not in (200, 101):
            errors.append(f"probe_unexpected_status:{sample.phase}")

        if not sample.expected_slot or not sample.slot_observed or sample.slot_observed not in ("source", "target", "blocked", "426"):
            errors.append(f"probe_invalid_slot:{sample.phase}")
        elif sample.slot_observed != sample.expected_slot:
            errors.append(f"probe_wrong_slot:{sample.phase}")

        if prev_mono is not None and sample.monotonic_s < prev_mono:
            errors.append(f"probe_monotonic_regressed:{sample.phase}")
        prev_mono = sample.monotonic_s

        if isinstance(sample.utc_epoch, int) and not isinstance(sample.utc_epoch, bool) and sample.utc_epoch > 0:
            if prev_utc is not None and sample.utc_epoch < prev_utc:
                errors.append(f"probe_utc_regressed:{sample.phase}")
            prev_utc = sample.utc_epoch
            if anchor_utc is None or anchor_mono is None:
                anchor_utc = sample.utc_epoch
                anchor_mono = sample.monotonic_s
            else:
                utc_delta = float(sample.utc_epoch - anchor_utc)
                mono_delta = float(sample.monotonic_s - anchor_mono)
                if abs(utc_delta - mono_delta) > max_clock_drift_seconds:
                    errors.append(f"probe_clock_skew_inconsistent:{sample.phase}")

        if sample.phase in phase_index:
            pidx = phase_index[sample.phase]
            if pidx < max_seen_idx:
                errors.append(f"probe_phase_order_regressed:{sample.phase}")
            else:
                max_seen_idx = pidx
            if not observed_sequence or observed_sequence[-1] != sample.phase:
                observed_sequence.append(sample.phase)

        if isinstance(sample.round_id, int) and not isinstance(sample.round_id, bool) and sample.round_id > 0:
            rid = sample.round_id
            if cur_rid is None:
                cur_rid = rid
                cur_r_phase = sample.phase
                cur_r_samples = [sample]
            elif rid == cur_rid:
                if sample.phase != cur_r_phase:
                    errors.append(f"probe_round_mixed_phases:{sample.phase}")
                cur_r_samples.append(sample)
            else:
                if rid in closed_round_ids or rid < cur_rid:
                    errors.append(f"probe_round_order_invalid:{sample.phase}")
                assert cur_r_phase is not None
                rounds_in_order.append((cur_rid, cur_r_phase, cur_r_samples))
                closed_round_ids.add(cur_rid)
                cur_rid = rid
                cur_r_phase = sample.phase
                cur_r_samples = [sample]

    if cur_rid is not None and cur_r_phase is not None:
        rounds_in_order.append((cur_rid, cur_r_phase, cur_r_samples))

    # Validate EVERY individual round independently (ZERO cross-round stitching!) & complete-round cadence!
    complete_rounds_by_phase: dict[str, int] = {p: 0 for p in required_phases}
    dual_pre_complete_rounds = 0
    dual_post_complete_rounds = 0
    complete_round_windows: list[tuple[str, float, float]] = []

    def _round_has_src_healthz(rs: Sequence[EdgeProbeSample]) -> bool:
        return any(
            s.path == "/healthz"
            and s.status_code == 200
            and s.slot_observed == "source"
            and (source_version is None or s.protocol_header == source_version)
            for s in rs
        )

    def _round_has_tgt_healthz(rs: Sequence[EdgeProbeSample]) -> bool:
        return any(
            s.path == "/healthz"
            and s.status_code == 200
            and s.slot_observed == "target"
            and (target_version is None or s.protocol_header == target_version)
            for s in rs
        )

    def _round_has_426(rs: Sequence[EdgeProbeSample]) -> bool:
        return any(
            s.path == "/api/v1/protocol-probe"
            and s.status_code == 426
            and s.slot_observed == "426"
            and (source_version is None or s.protocol_header == source_version)
            for s in rs
        )

    def _round_has_headerless_ws(rs: Sequence[EdgeProbeSample], expected_slot: str) -> bool:
        return any(
            s.path == "/agent/v1/connect"
            and s.protocol_header is None
            and s.slot_observed == expected_slot
            and verify_ws_request_bound_slot_evidence(s)
            for s in rs
        )

    for _rid, r_phase, r_samples in rounds_in_order:
        if r_phase not in complete_rounds_by_phase:
            continue
        r_start = min(s.monotonic_s for s in r_samples)
        r_end = max((s.completed_monotonic_s if s.completed_monotonic_s is not None else s.monotonic_s) for s in r_samples)
        if (r_end - r_start) > max_gap_seconds:
            errors.append(f"probe_round_duration_exceeded:{r_phase}")

        round_ok = False
        if r_phase in ("arm", "worker", "reset", "guard", "bridge", "b-only", "shrink", "api", "grow"):
            round_ok = _round_has_src_healthz(r_samples)
            if not round_ok:
                errors.append(f"round_incomplete_matrix:{r_phase}")
        elif r_phase == "dual-route":
            if bridge_deadline_epoch is None or bridge_deadline_epoch <= 0:
                errors.append("dual_route_missing_bridge_deadline_epoch")
            else:
                pre_in_round = [s for s in r_samples if isinstance(s.utc_epoch, int) and s.utc_epoch < bridge_deadline_epoch]
                post_in_round = [s for s in r_samples if isinstance(s.utc_epoch, int) and s.utc_epoch >= bridge_deadline_epoch]
                if len(pre_in_round) == len(r_samples) and pre_in_round:
                    round_ok = (
                        _round_has_src_healthz(pre_in_round)
                        and _round_has_tgt_healthz(pre_in_round)
                        and _round_has_headerless_ws(pre_in_round, "source")
                    )
                    if round_ok:
                        dual_pre_complete_rounds += 1
                    else:
                        errors.append("round_incomplete_matrix:dual-route:pre")
                elif len(post_in_round) == len(r_samples) and post_in_round:
                    round_ok = (
                        _round_has_426(post_in_round)
                        and _round_has_tgt_healthz(post_in_round)
                        and _round_has_headerless_ws(post_in_round, "target")
                    )
                    if round_ok:
                        dual_post_complete_rounds += 1
                    else:
                        errors.append("round_incomplete_matrix:dual-route:post")
                else:
                    errors.append("round_incomplete_matrix:dual-route:mixed_deadline")
        elif r_phase in ("a-only", "retire", "serving"):
            require_426 = (source_version is None or target_version is None or source_version != target_version)
            round_ok = _round_has_tgt_healthz(r_samples) and ((not require_426) or _round_has_426(r_samples))
            if not round_ok:
                errors.append(f"round_incomplete_matrix:{r_phase}")

        if round_ok:
            complete_rounds_by_phase[r_phase] += 1
            complete_round_windows.append((r_phase, r_start, r_end))

    # Measure cadence strictly between adjacent COMPLETE successful rounds (prevents slow-round masking!).
    for idx in range(1, len(complete_round_windows)):
        _prev_p, prev_start, prev_end = complete_round_windows[idx - 1]
        curr_p, curr_start, curr_end = complete_round_windows[idx]
        if (curr_start - prev_start) > max_gap_seconds or (curr_end - prev_end) > max_gap_seconds:
            errors.append(f"probe_gap_exceeded:{curr_p}")

    if complete_round_windows:
        if expected_window_start_monotonic_s is not None and (complete_round_windows[0][1] - expected_window_start_monotonic_s) > max_gap_seconds:
            errors.append("probe_window_start_uncovered")
        if expected_window_end_monotonic_s is not None and (expected_window_end_monotonic_s - complete_round_windows[-1][2]) > max_gap_seconds:
            errors.append("probe_window_end_uncovered")

    for phase in required_phases:
        if complete_rounds_by_phase[phase] == 0:
            errors.append(f"phase_missing_probe_evidence:{phase}")
        elif phase == "dual-route":
            if bridge_deadline_epoch is None or bridge_deadline_epoch <= 0:
                if "dual_route_missing_bridge_deadline_epoch" not in errors:
                    errors.append("dual_route_missing_bridge_deadline_epoch")
            else:
                if dual_pre_complete_rounds == 0:
                    errors.append("dual_route_missing_pre_deadline_samples")
                if dual_post_complete_rounds == 0:
                    errors.append("dual_route_missing_post_deadline_samples")

    if not errors and observed_sequence != list(required_phases):
        errors.append("probe_phase_sequence_mismatch")

    return (len(errors) == 0), errors


def validate_cluster_residual_zero(
    *,
    old_a_pods: int,
    old_b_pods: int,
    old_w_pods: int,
    terminating_pods: int,
    residual_connections: int,
    target_a_readyz_ok: bool,
    target_w_readyz_ok: bool,
    observed_target_version: str,
    expected_target_version: str,
    endpoint_slice_ready_matches_target: bool = True,
    same_pod_dual_get_verified: bool = True,
    replicaset_uids_target_only: bool = True,
    upstream_downstream_match: bool = True,
) -> list[str]:
    errors: list[str] = []
    for name, count in (
        ("old_a_pods", old_a_pods),
        ("old_b_pods", old_b_pods),
        ("old_w_pods", old_w_pods),
        ("terminating_pods", terminating_pods),
        ("residual_connections", residual_connections),
    ):
        if count != 0:
            errors.append(f"{name}_nonzero")
    if not target_a_readyz_ok:
        errors.append("target_api_readyz_not_green")
    if not target_w_readyz_ok:
        errors.append("target_worker_readyz_not_green")
    if observed_target_version != expected_target_version:
        errors.append("target_version_mismatch")
    if not endpoint_slice_ready_matches_target:
        errors.append("residual_endpoint_slice_not_target_only")
    if not same_pod_dual_get_verified:
        errors.append("residual_same_pod_dual_get_unverified")
    if not replicaset_uids_target_only:
        errors.append("residual_old_replicaset_uids_present")
    if not upstream_downstream_match:
        errors.append("residual_upstream_downstream_mismatch")
    return errors


def validate_namespace_delete_preconditions(
    *,
    namespace: str,
    run_id: str,
    expected_uid: str,
    observed_uid: str | None,
    observed_run_label: str | None,
    expected_marker: str | None = None,
    observed_marker: str | None = None,
) -> tuple[bool, list[str]]:
    """Precondition gate before deleting `kodex-smoke-<r>` using Kubernetes `preconditions.uid` (P1-16)."""
    reasons: list[str] = []
    expected_ns = namespace_for_run(run_id)
    if namespace != expected_ns:
        reasons.append("namespace_name_mismatch")
    if not expected_uid:
        reasons.append("expected_uid_missing")
    if not observed_uid or observed_uid != expected_uid:
        reasons.append("uid_mismatch")
    if observed_run_label != run_id:
        reasons.append("run_label_mismatch")
    if expected_marker is not None and observed_marker != expected_marker:
        reasons.append("ownership_marker_mismatch")
    return (len(reasons) == 0), reasons


def build_namespace_delete_request(
    *,
    namespace: str,
    run_id: str,
    expected_uid: str,
    observed_uid: str | None,
    observed_run_label: str | None,
    expected_marker: str,
    observed_marker: str | None,
) -> tuple[str, dict[str, Any]]:
    """Pure builder producing exact K8s DELETE path and `DeleteOptions.preconditions.uid` body (P1-16)."""
    ok, reasons = validate_namespace_delete_preconditions(
        namespace=namespace,
        run_id=run_id,
        expected_uid=expected_uid,
        observed_uid=observed_uid,
        observed_run_label=observed_run_label,
        expected_marker=expected_marker,
        observed_marker=observed_marker,
    )
    if not ok:
        raise RollingClusterError(f"namespace_delete_refused:{reasons[0]}")
    path = f"/api/v1/namespaces/{namespace}"
    body = {
        "apiVersion": "v1",
        "kind": "DeleteOptions",
        "propagationPolicy": "Foreground",
        "preconditions": {"uid": expected_uid},
    }
    return path, body


def build_h3_cli_argv(
    *,
    h3_executor_path: Path,
    subcommand: str,
    host_policy_path: Path,
    operation_id: str,
    plan_sha256: str,
) -> list[str]:
    """Build exact HU39 `kodex-deploy` CLI argv (no invented flags; matches `kodex_deploy.py:640-650`)."""
    if subcommand not in ("preflight", "status", "execute-unit"):
        raise RollingClusterError(f"unsupported_h3_subcommand:{subcommand}")
    return [
        str(h3_executor_path),
        subcommand,
        "--mode",
        "rehearsal",
        "--host-policy",
        str(host_policy_path),
        "--operation-id",
        operation_id,
        "--plan-sha256",
        plan_sha256,
    ]


def parse_h3_status_phase(status_payload: Mapping[str, Any]) -> str | None:
    """Extract canonical ACTIVE 13-step phase from HU39 `kodex-deploy status` or event line (NEVER `lastCompletedPhase`!, P1-16B)."""
    for key in ("phase", "currentPhase", "current_phase", "activePhase"):
        val = status_payload.get(key)
        if isinstance(val, str) and val in THIRTEEN_ROLLING_STEPS:
            return val
    return None


def freeze_or_validate_step10_deadline(
    current_frozen: BridgeWindow | None,
    reported_deadline_epoch: int | None,
    *,
    expected_deadline_epoch: int,
    window_seconds: int,
) -> BridgeWindow:
    """Freeze exact Step-10 UTC deadline before first dual-route submission, or immediately reject ANY drift (P1-16B)."""
    if reported_deadline_epoch is None or isinstance(reported_deadline_epoch, bool) or not isinstance(reported_deadline_epoch, int):
        raise RollingClusterError("2b_step10_missing_h3_bridge_deadline_epoch")
    if current_frozen is not None:
        if reported_deadline_epoch != current_frozen.frozen_deadline_epoch_utc:
            raise RollingClusterError("2b_step10_deadline_drifted")
        return current_frozen
    if reported_deadline_epoch != expected_deadline_epoch:
        raise RollingClusterError("2b_step10_h3_bridge_deadline_out_of_bounds")
    return BridgeWindow(
        window_seconds=window_seconds,
        frozen_deadline_epoch_utc=reported_deadline_epoch,
        is_production=False,
    )


def verify_h3_preflight_binding(
    preflight_payload: Mapping[str, Any],
    *,
    expected_namespace: str,
    expected_source_version: str,
    expected_target_version: str,
    expected_source_digest: str,
    expected_target_digest: str,
    expected_cluster_anchor_uid: str | None = None,
    expected_source_archive_sha256: str | None = None,
    approved_quota_max_pods: int | None = None,
    approved_quota_max_memory_mib: int | None = None,
    expected_h3_kube_user: str | None = None,
) -> list[str]:
    """Verify HU39 `preflight` binds namespace, digests, anchor UID, archive, quotas, step-10 window handoff & baseline bootstrap (P1-15/16)."""
    errors: list[str] = []
    if preflight_payload.get("ok") is not True:
        errors.append("h3_preflight_not_ok")
    if preflight_payload.get("mode") != "rehearsal":
        errors.append("h3_preflight_mode_not_rehearsal")
    plan = preflight_payload.get("plan") if isinstance(preflight_payload.get("plan"), Mapping) else preflight_payload
    if plan.get("namespace") != expected_namespace:
        errors.append("h3_preflight_namespace_mismatch")
    if plan.get("sourceVersion") != expected_source_version:
        errors.append("h3_preflight_source_version_mismatch")
    if plan.get("targetVersion") != expected_target_version:
        errors.append("h3_preflight_target_version_mismatch")
    if plan.get("sourceImageDigest") != expected_source_digest:
        errors.append("h3_preflight_source_digest_mismatch")
    if plan.get("targetImageDigest") != expected_target_digest:
        errors.append("h3_preflight_target_digest_mismatch")
    if expected_cluster_anchor_uid is not None and plan.get("clusterAnchorUid") != expected_cluster_anchor_uid:
        errors.append("h3_preflight_cluster_anchor_uid_mismatch")
    if expected_source_archive_sha256 is not None and plan.get("sourceArchiveSha256") != expected_source_archive_sha256:
        errors.append("h3_preflight_source_archive_sha256_mismatch")
    if approved_quota_max_pods is not None:
        q_pods = plan.get("quotaMaxPods")
        if isinstance(q_pods, bool) or not isinstance(q_pods, int) or q_pods <= 0 or q_pods > approved_quota_max_pods:
            errors.append("h3_preflight_quota_pods_mismatch")
    if approved_quota_max_memory_mib is not None:
        q_mem = plan.get("quotaMaxMemoryMib")
        if isinstance(q_mem, bool) or not isinstance(q_mem, int) or q_mem <= 0 or q_mem > approved_quota_max_memory_mib:
            errors.append("h3_preflight_quota_memory_mismatch")
    if expected_h3_kube_user is not None and plan.get("h3KubeUser") != expected_h3_kube_user:
        errors.append("h3_preflight_kube_user_mismatch")
    if expected_cluster_anchor_uid is not None:
        if plan.get("bridgeDeadlineBindingSupported") is not True:
            errors.append("h3_preflight_missing_bridge_deadline_binding")
        if plan.get("bridgeDeadlineHandoffMode") != "step10_window_handoff":
            errors.append("h3_preflight_missing_step10_window_handoff")
        if plan.get("baselineWorkloadBootstrapSupported") is not True:
            errors.append("h3_preflight_missing_baseline_workload_bootstrap")
    return errors


def verify_h3_final_result(
    final_h3_doc: Mapping[str, Any],
    *,
    expected_operation_id: str,
    expected_plan_sha256: str,
    expected_namespace: str,
    expected_bridge_deadline_epoch: int,
) -> list[str]:
    """Verify HU39 final result explicitly proves operation_id, plan_sha256, namespace, deadline & terminal success (P1-16)."""
    errors: list[str] = []
    if final_h3_doc.get("ok") is not True:
        errors.append("2b_h3_final_result_not_ok")
    if str(final_h3_doc.get("status") or "").strip().lower() not in ("succeeded", "upgraded", "completed"):
        errors.append("2b_h3_final_result_not_terminal_success")
    if final_h3_doc.get("operation_id") != expected_operation_id:
        errors.append("2b_h3_final_result_operation_id_mismatch")
    if final_h3_doc.get("plan_sha256") != expected_plan_sha256:
        errors.append("2b_h3_final_result_plan_sha256_mismatch")
    if final_h3_doc.get("namespace") != expected_namespace:
        errors.append("2b_h3_final_result_namespace_mismatch")
    rep_dl = final_h3_doc.get("bridge_deadline_epoch")
    if isinstance(rep_dl, bool) or not isinstance(rep_dl, int) or rep_dl != expected_bridge_deadline_epoch:
        errors.append("2b_h3_bridge_deadline_mismatch")
    return errors


def plan_edge_probe_requests(
    phase: str,
    *,
    source_version: str,
    target_version: str,
    now_epoch_utc: int,
    bridge_deadline_epoch: int | None,
) -> list[tuple[str, str | None]]:
    """Plan real edge probe matrix covering S/T slots, headerless `/agent/v1/connect`, and `/api/*` 426 gates (P1-16)."""
    if phase in ("baseline", "arm", "worker", "reset", "guard", "bridge", "b-only", "shrink", "api", "grow"):
        return [("/healthz", source_version)]
    if phase == "dual-route":
        past_deadline = bridge_deadline_epoch is not None and now_epoch_utc >= bridge_deadline_epoch
        if past_deadline:
            return [
                ("/api/v1/protocol-probe", source_version),
                ("/healthz", target_version),
                ("/agent/v1/connect", None),
            ]
        return [
            ("/healthz", source_version),
            ("/healthz", target_version),
            ("/agent/v1/connect", None),
        ]
    # `a-only`, `retire`, `serving`: prove target serves AND old protocol on `/api/*` gets 426!
    reqs: list[tuple[str, str | None]] = [("/healthz", target_version)]
    if source_version != target_version:
        reqs.append(("/api/v1/protocol-probe", source_version))
    return reqs


def classify_edge_response_slot(
    *,
    phase: str,
    protocol_header: str | None,
    status_code: int,
    response_headers: Mapping[str, str],
    response_body: Mapping[str, Any] | None,
    source_version: str,
    target_version: str,
    now_epoch_utc: int,
    bridge_deadline_epoch: int | None,
    path: str = "/healthz",
) -> tuple[str, str]:
    """Derive `(observed_slot, expected_slot)` from REAL L7/backend wire headers, path, and phase (closes P1-16)."""
    lowered = {k.lower(): v for k, v in response_headers.items()}
    resp_proto = (
        (response_body or {}).get("business_protocol")
        or lowered.get("x-kodex-protocol")
        or lowered.get("x-kodex-slot-version")
    )
    if status_code == 426:
        observed = "426"
    elif resp_proto == source_version:
        observed = "source"
    elif resp_proto == target_version:
        observed = "target"
    else:
        observed = "unknown"

    # Expected slot by HU39 §3 13-step table (including explicit `baseline` phase and headerless `/agent/v1/connect`):
    if phase in ("baseline", "arm", "worker", "reset", "guard", "bridge", "b-only", "shrink", "api", "grow"):
        expected = "source"
    elif phase == "dual-route":
        past_deadline = bridge_deadline_epoch is not None and now_epoch_utc >= bridge_deadline_epoch
        if protocol_header == target_version:
            expected = "target"
        elif path == "/agent/v1/connect" and protocol_header is None:
            expected = "target" if past_deadline else "source"
        elif past_deadline:
            expected = "426"
        else:
            expected = "source"
    else:
        # `a-only`, `retire`, `serving`: only target slot serves; old protocol header gets 426.
        expected = "426" if (protocol_header == source_version and source_version != target_version) else "target"
    return observed, expected


# ---------------------------------------------------------------------------
# Direct static-kubeconfig K8s API helper (zero ambient kubeconfig / proxy)
# ---------------------------------------------------------------------------


class _StaticKubeApiClient:
    """Minimal stdlib HTTPS Kubernetes API client writing temp TLS material ONLY inside ledger-owned `tls_work_root` (P1-05)."""

    def __init__(
        self,
        kube_doc: Mapping[str, Any],
        *,
        expected_api_server: str,
        tls_work_root: Path,
        expected_owner_uid: int | None = None,
    ) -> None:
        if not tls_work_root.is_absolute() or ".." in tls_work_root.parts:
            raise RollingClusterError("tls_work_root_not_canonical")
        check_no_symlinks_in_ancestors(tls_work_root)
        if not tls_work_root.is_dir() or tls_work_root.is_symlink():
            raise RollingClusterError("tls_work_root_missing")
        # P1-05: `tls_work_root` MUST be a ledger-tracked owned directory carrying `.e2e40-owner` (never bare private_root!).
        owner_marker = tls_work_root / ".e2e40-owner"
        if owner_marker.is_symlink() or not owner_marker.is_file():
            raise RollingClusterError("tls_work_root_missing_ledger_owner_marker")
        uid_chk = os.getuid() if expected_owner_uid is None else expected_owner_uid
        if os.lstat(tls_work_root).st_uid != uid_chk or os.lstat(owner_marker).st_uid != uid_chk:
            raise RollingClusterError("tls_work_root_owner_uid_mismatch")
        self.base_url = expected_api_server.rstrip("/")
        cluster_obj = kube_doc["clusters"][0]["cluster"]
        user_obj = kube_doc["users"][0]["user"]
        self._tls_dir = tls_work_root / f"k8s-tls-{os.getpid()}-{secrets.token_hex(6)}"
        os.mkdir(str(self._tls_dir), 0o700)
        try:
            ca_path = self._write_private_file("ca.crt", base64.b64decode(cluster_obj["certificate-authority-data"]))
            self._ssl_ctx = ssl.create_default_context(cafile=str(ca_path))
            self._token: str | None = None
            if user_obj.get("client-certificate-data") and user_obj.get("client-key-data"):
                cert_p = self._write_private_file("client.crt", base64.b64decode(user_obj["client-certificate-data"]))
                key_p = self._write_private_file("client.key", base64.b64decode(user_obj["client-key-data"]))
                self._ssl_ctx.load_cert_chain(certfile=str(cert_p), keyfile=str(key_p))
            elif user_obj.get("token"):
                self._token = str(user_obj["token"])
            self._opener = urllib.request.build_opener(
                urllib.request.ProxyHandler({}),
                urllib.request.HTTPSHandler(context=self._ssl_ctx),
            )
        except BaseException:
            self.close()
            raise

    def _write_private_file(self, filename: str, data: bytes) -> Path:
        fpath = self._tls_dir / filename
        fd = os.open(str(fpath), os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        try:
            _write_all_fd(fd, data)
            os.fsync(fd)
        finally:
            os.close(fd)
        return fpath

    def close(self) -> None:
        if self._tls_dir.exists() and not self._tls_dir.is_symlink():
            shutil.rmtree(self._tls_dir, ignore_errors=False)

    def request_json(
        self,
        method: str,
        path: str,
        *,
        body: Mapping[str, Any] | None = None,
        timeout_seconds: float = 10.0,
    ) -> tuple[int, dict[str, Any]]:
        headers = {"Accept": "application/json"}
        data: bytes | None = None
        if self._token:
            headers["Authorization"] = f"Bearer {self._token}"
        if body is not None:
            headers["Content-Type"] = "application/json"
            data = json.dumps(body).encode("utf-8")
        req = urllib.request.Request(f"{self.base_url}{path}", data=data, headers=headers, method=method)
        try:
            with self._opener.open(req, timeout=timeout_seconds) as resp:
                raw = resp.read(2 * 1024 * 1024).decode("utf-8", errors="replace")
                return resp.status, (json.loads(raw) if raw.strip().startswith("{") else {})
        except urllib.error.HTTPError as herr:
            raw = herr.read(65536).decode("utf-8", errors="replace")
            return herr.code, (json.loads(raw) if raw.strip().startswith("{") else {})


def delete_verified_namespace_by_uid(
    *,
    rc_spec: RollingClusterConfigSpec,
    ledger: RunLedger,
    entry_id: str = "k8s_smoke_namespace",
    timeout_seconds: float = 60.0,
    deadline_at: float | None = None,
    tls_work_root: Path | None = None,
) -> tuple[bool, str]:
    """Shared UID-precondition namespace deletion under ONE absolute hard deadline & ledger-owned TLS dir (P1-04/P1-05/P1-16)."""
    abs_deadline = deadline_at if deadline_at is not None else (time.monotonic() + timeout_seconds)
    rem = abs_deadline - time.monotonic()
    if rem <= 0.0:
        return False, "cleanup_deadline_exceeded"
    entry = ledger.get_resource(entry_id)
    if not entry.oid_or_uid:
        return False, "recorded_namespace_uid_missing"
    expected_ns = namespace_for_run(ledger.run_id)
    if entry.name != expected_ns:
        return False, "namespace_name_not_derived_from_run_id"
    expected_marker = f"kodex-e2e40:k8s:{ledger.run_id}"
    if entry.ownership_marker != expected_marker:
        return False, "namespace_marker_not_derived_from_run_id"
    if entry.extra_identity.get("cluster_anchor_uid") != rc_spec.expected_cluster_anchor_uid:
        return False, "recorded_cluster_anchor_uid_mismatch"
    if entry.target_endpoint != rc_spec.expected_api_server:
        return False, "k8s_api_endpoint_mismatch"
    if tls_work_root is None:
        return False, "tls_work_root_required_for_k8s_reclaim"
    if not rc_spec.kubeconfig_path.is_file():
        return False, "kubeconfig_missing_for_reclaim"
    try:
        import yaml
    except ImportError:
        return False, "pyyaml_missing_for_k8s_reclaim"
    kube_doc = yaml.safe_load(rc_spec.kubeconfig_path.read_text(encoding="utf-8"))
    kube_errs = validate_static_kubeconfig_doc(
        kube_doc,
        expected_api_server=rc_spec.expected_api_server,
        expected_ca_sha256=rc_spec.expected_ca_sha256,
        expected_kube_user=rc_spec.expected_kube_user,
    )
    if kube_errs:
        return False, f"kubeconfig_invalid:{kube_errs[0]}"

    client = _StaticKubeApiClient(
        kube_doc,
        expected_api_server=rc_spec.expected_api_server,
        tls_work_root=tls_work_root,
        expected_owner_uid=ledger.owner_uid,
    )
    try:
        # 1. Verify live cluster anchor UID matches BOTH config AND ledger recorded anchor UID BEFORE trusting 404!
        rem = abs_deadline - time.monotonic()
        if rem <= 0.0:
            return False, "cleanup_deadline_exceeded"
        ks_status, ks_obj = client.request_json("GET", "/api/v1/namespaces/kube-system", timeout_seconds=min(10.0, rem))
        if ks_status != 200 or (ks_obj.get("metadata") or {}).get("uid") != rc_spec.expected_cluster_anchor_uid:
            return False, "cluster_anchor_uid_drift"

        # 2. Read live target namespace using run-derived exact name under the SAME absolute deadline.
        rem = abs_deadline - time.monotonic()
        if rem <= 0.0:
            return False, "cleanup_deadline_exceeded"
        ns_path = f"/api/v1/namespaces/{expected_ns}"
        status, ns_obj = client.request_json("GET", ns_path, timeout_seconds=min(10.0, rem))
        if status == 404:
            if abs_deadline - time.monotonic() <= 0.0:
                return False, "cleanup_deadline_exceeded"
            return True, "namespace_already_absent"
        if status != 200:
            return False, f"namespace_get_http_{status}"

        meta = ns_obj.get("metadata") or {}
        labels = meta.get("labels") or {}
        annotations = meta.get("annotations") or {}
        try:
            del_path, del_body = build_namespace_delete_request(
                namespace=expected_ns,
                run_id=ledger.run_id,
                expected_uid=entry.oid_or_uid,
                observed_uid=meta.get("uid"),
                observed_run_label=labels.get(SMOKE_RUN_LABEL_KEY),
                expected_marker=expected_marker,
                observed_marker=annotations.get(SMOKE_OWNER_ANNOTATION_KEY),
            )
        except RollingClusterError as exc:
            return False, sanitize_error_code(exc, fallback="namespace_delete_refused")

        # 3. Issue UID-precondition DELETE and poll strictly under the SAME `abs_deadline` (NEVER restart poll_end!, P1-04).
        rem = abs_deadline - time.monotonic()
        if rem <= 0.0:
            return False, "cleanup_deadline_exceeded"
        del_status, _ = client.request_json("DELETE", del_path, body=del_body, timeout_seconds=min(15.0, rem))
        if del_status not in (200, 202, 404):
            return False, f"namespace_delete_http_{del_status}"

        while True:
            rem = abs_deadline - time.monotonic()
            if rem <= 0.0:
                return False, "cleanup_deadline_exceeded"
            chk_status, _ = client.request_json("GET", ns_path, timeout_seconds=min(5.0, rem))
            if chk_status == 404:
                if abs_deadline - time.monotonic() <= 0.0:
                    return False, "cleanup_deadline_exceeded"
                return True, "namespace_deleted_and_verified_absent"
            rem_sleep = abs_deadline - time.monotonic()
            if rem_sleep <= 0.0:
                return False, "cleanup_deadline_exceeded"
            time.sleep(min(0.5, rem_sleep))
    finally:
        client.close()


def run_stage_2b(
    *,
    cfg: SmokeConfig,
    ledger: RunLedger,
    store: LedgerStore,
    clean_env: Mapping[str, str],
    cwd: Path,
    tls_work_root: Path,
    executing_operator: str | None = None,
    supervisor: ProcessSupervisor,
    deadline: MonotonicDeadline,
) -> dict[str, Any]:
    """Execute U6 2B rolling smoke on the pre-provisioned isolated single-node offline cluster."""
    if cfg.rolling_cluster is None:
        raise ConfigError("missing_required_config:rolling_cluster")
    rc_spec = cfg.rolling_cluster

    check_2b_pre_allocation_gates(
        rc_spec,
        private_root=cfg.private_root,
        executing_operator=executing_operator,
    )

    if (
        rc_spec.h3_host_policy_path is None
        or rc_spec.h3_host_policy_sha256 is None
        or rc_spec.h3_plan_sha256 is None
        or rc_spec.h3_kubeconfig_path is None
        or rc_spec.h3_kubeconfig_sha256 is None
        or rc_spec.expected_h3_kube_user is None
        or rc_spec.edge_ws_bearer_token_file is None
    ):
        raise BlockedPrerequisiteError("2b_missing_required_execution_materials")
    if not rc_spec.h3_executor_path.is_file() or not rc_spec.h3_host_policy_path.is_file():
        raise BlockedPrerequisiteError("2b_h3_executor_or_policy_missing")
    if compute_file_sha256(rc_spec.h3_executor_path) != rc_spec.h3_executor_sha256:
        raise RollingClusterError("2b_h3_executor_sha256_mismatch")
    if compute_file_sha256(rc_spec.h3_host_policy_path) != rc_spec.h3_host_policy_sha256:
        raise RollingClusterError("h3_host_policy_sha256_mismatch")

    if not rc_spec.kubeconfig_path.is_file() or not rc_spec.h3_kubeconfig_path.is_file():
        raise BlockedPrerequisiteError("2b_kubeconfig_missing")
    if compute_file_sha256(rc_spec.kubeconfig_path) != rc_spec.kubeconfig_sha256:
        raise RollingClusterError("kubeconfig_sha256_mismatch")
    if compute_file_sha256(rc_spec.h3_kubeconfig_path) != rc_spec.h3_kubeconfig_sha256:
        raise RollingClusterError("h3_kubeconfig_sha256_mismatch")

    ws_bearer_token = read_secret_file(rc_spec.edge_ws_bearer_token_file)

    try:
        import yaml
    except ImportError as exc:
        raise RollingClusterError("pyyaml_required_for_2b") from exc
    host_kube_doc = yaml.safe_load(rc_spec.kubeconfig_path.read_text(encoding="utf-8"))
    host_kube_errs = validate_static_kubeconfig_doc(
        host_kube_doc,
        expected_api_server=rc_spec.expected_api_server,
        expected_ca_sha256=rc_spec.expected_ca_sha256,
        expected_kube_user=rc_spec.expected_kube_user,
    )
    if host_kube_errs:
        raise RollingClusterError(f"2b_kubeconfig_invalid:{host_kube_errs[0]}")

    h3_kube_doc = yaml.safe_load(rc_spec.h3_kubeconfig_path.read_text(encoding="utf-8"))
    h3_kube_errs = validate_static_kubeconfig_doc(
        h3_kube_doc,
        expected_api_server=rc_spec.expected_api_server,
        expected_ca_sha256=rc_spec.expected_ca_sha256,
        expected_kube_user=rc_spec.expected_h3_kube_user,
    )
    if h3_kube_errs:
        raise RollingClusterError(f"2b_h3_kubeconfig_invalid:{h3_kube_errs[0]}")

    ns_name = namespace_for_run(ledger.run_id)
    op_id = f"smoke-{ledger.run_id[:16]}"
    marker = f"kodex-e2e40:k8s:{ledger.run_id}"
    # P1-15: H3 receives ONLY its own domain-scoped least-privilege kubeconfig (NEVER host namespace creator kubeconfig!).
    h3_env = dict(clean_env)
    h3_env["KUBECONFIG"] = str(rc_spec.h3_kubeconfig_path)

    # 0. Verify HU39 real `preflight` contract BEFORE consuming nonce or touching the cluster at all (P1-15/P1-16).
    preflight_argv = build_h3_cli_argv(
        h3_executor_path=rc_spec.h3_executor_path,
        subcommand="preflight",
        host_policy_path=rc_spec.h3_host_policy_path,
        operation_id=op_id,
        plan_sha256=rc_spec.h3_plan_sha256,
    )
    pf_rc, pf_out, _pf_err = supervisor.run_capture_payload(
        preflight_argv,
        env=h3_env,
        cwd=cwd,
        timeout_seconds=min(30.0, deadline.check_work("2b_h3_preflight")),
        max_stdout_bytes=512 * 1024,
    )
    if pf_rc != 0:
        raise BlockedPrerequisiteError(f"2b_h3_preflight_failed:rc_{pf_rc}")
    try:
        pf_doc = json.loads(pf_out)
    except json.JSONDecodeError as exc:
        raise BlockedPrerequisiteError("2b_h3_preflight_invalid_json") from exc
    if not isinstance(pf_doc, Mapping):
        raise BlockedPrerequisiteError("2b_h3_preflight_not_object")
    pf_errs = verify_h3_preflight_binding(
        pf_doc,
        expected_namespace=ns_name,
        expected_source_version=rc_spec.source_version,
        expected_target_version=rc_spec.target_version,
        expected_source_digest=rc_spec.source_image_digest,
        expected_target_digest=rc_spec.target_image_digest,
        expected_cluster_anchor_uid=rc_spec.expected_cluster_anchor_uid,
        expected_source_archive_sha256=rc_spec.source_archive_sha256,
        approved_quota_max_pods=rc_spec.approved_quota_max_pods,
        approved_quota_max_memory_mib=rc_spec.approved_quota_max_memory_mib,
        expected_h3_kube_user=rc_spec.expected_h3_kube_user,
    )
    if pf_errs:
        raise BlockedPrerequisiteError(f"2b_h3_preflight_binding_rejected:{pf_errs[0]}")

    kube_client = _StaticKubeApiClient(
        host_kube_doc,
        expected_api_server=rc_spec.expected_api_server,
        tls_work_root=tls_work_root,
        expected_owner_uid=ledger.owner_uid,
    )
    h3_ssar_client = _StaticKubeApiClient(
        h3_kube_doc,
        expected_api_server=rc_spec.expected_api_server,
        tls_work_root=tls_work_root,
        expected_owner_uid=ledger.owner_uid,
    )

    try:
        # 1. Verify live cluster anchor UID, server-authenticated distinct identities (SelfSubjectReview),
        # out-of-domain SelfSubjectRulesReview & fail-closed SSAR on BOTH host creator AND H3 identity (P1-15).
        ks_status, ks_obj = kube_client.request_json("GET", "/api/v1/namespaces/kube-system", timeout_seconds=10.0)
        if ks_status != 200 or (ks_obj.get("metadata") or {}).get("uid") != rc_spec.expected_cluster_anchor_uid:
            raise RollingClusterError("2b_cluster_anchor_uid_drift")

        ssr_body = {"apiVersion": "authentication.k8s.io/v1", "kind": "SelfSubjectReview"}
        host_ssr_st, host_ssr_doc = kube_client.request_json(
            "POST", "/apis/authentication.k8s.io/v1/selfsubjectreviews", body=ssr_body, timeout_seconds=10.0
        )
        h3_ssr_st, h3_ssr_doc = h3_ssar_client.request_json(
            "POST", "/apis/authentication.k8s.io/v1/selfsubjectreviews", body=ssr_body, timeout_seconds=10.0
        )
        ssr_errs = verify_self_subject_review_identities(host_ssr_st, host_ssr_doc, h3_ssr_st, h3_ssr_doc)
        if ssr_errs:
            raise BlockedPrerequisiteError(
                "2b_server_identity_not_distinct" if "2b_server_identity_not_distinct" in ssr_errs else "2b_server_identity_check_failed"
            )

        for out_ns in ("kodex", "default", "kube-system"):
            rr_st, rr_doc = h3_ssar_client.request_json(
                "POST",
                "/apis/authorization.k8s.io/v1/selfsubjectrulesreviews",
                body={
                    "apiVersion": "authorization.k8s.io/v1",
                    "kind": "SelfSubjectRulesReview",
                    "spec": {"namespace": out_ns},
                },
                timeout_seconds=10.0,
            )
            rr_errs = verify_h3_out_of_domain_rules_review(rr_st, rr_doc, inspected_namespace=out_ns)
            if rr_errs:
                raise BlockedPrerequisiteError("2b_domain_scope_isolation_unproven")

        host_ssar_results: list[tuple[str, int, Mapping[str, Any]]] = []
        for chk_name, res_attrs in REQUIRED_FORBIDDEN_SSAR_CHECKS:
            s_code, s_obj = kube_client.request_json(
                "POST",
                "/apis/authorization.k8s.io/v1/selfsubjectaccessreviews",
                body={
                    "apiVersion": "authorization.k8s.io/v1",
                    "kind": "SelfSubjectAccessReview",
                    "spec": {"resourceAttributes": dict(res_attrs)},
                },
                timeout_seconds=10.0,
            )
            host_ssar_results.append((chk_name, s_code, s_obj))
        host_ssar_errs = verify_ssar_responses_restricted(host_ssar_results, required_checks=REQUIRED_FORBIDDEN_SSAR_CHECKS)
        if host_ssar_errs:
            raise BlockedPrerequisiteError(f"2b_ssar_rejected:{host_ssar_errs[0]}")

        h3_ssar_results: list[tuple[str, int, Mapping[str, Any]]] = []
        for chk_name, res_attrs in REQUIRED_H3_FORBIDDEN_SSAR_CHECKS:
            s_code, s_obj = h3_ssar_client.request_json(
                "POST",
                "/apis/authorization.k8s.io/v1/selfsubjectaccessreviews",
                body={
                    "apiVersion": "authorization.k8s.io/v1",
                    "kind": "SelfSubjectAccessReview",
                    "spec": {"resourceAttributes": dict(res_attrs)},
                },
                timeout_seconds=10.0,
            )
            h3_ssar_results.append((chk_name, s_code, s_obj))
        h3_ssar_errs = verify_ssar_responses_restricted(h3_ssar_results, required_checks=REQUIRED_H3_FORBIDDEN_SSAR_CHECKS)
        if h3_ssar_errs:
            raise BlockedPrerequisiteError(f"2b_h3_ssar_rejected:{h3_ssar_errs[0]}")
    finally:
        h3_ssar_client.close()

    # 1b. P1-15: Re-verify approval expiry, material binding & on-disk file digests RIGHT BEFORE first cluster write!
    recheck_errs = validate_2b_approval(
        rc_spec,
        now_utc=datetime.now(timezone.utc),
        executing_operator=executing_operator,
        verify_material_binding=True,
    )
    if recheck_errs:
        kube_client.close()
        raise BlockedPrerequisiteError(recheck_errs[0])
    if (
        compute_file_sha256(rc_spec.h3_executor_path) != rc_spec.h3_executor_sha256
        or compute_file_sha256(rc_spec.h3_host_policy_path) != rc_spec.h3_host_policy_sha256
        or compute_file_sha256(rc_spec.kubeconfig_path) != rc_spec.kubeconfig_sha256
        or compute_file_sha256(rc_spec.h3_kubeconfig_path) != rc_spec.h3_kubeconfig_sha256
        or compute_file_sha256(rc_spec.edge_ca_cert_path) != rc_spec.edge_ca_cert_sha256
    ):
        kube_client.close()
        raise RollingClusterError("2b_prewrite_artifact_digest_drift")

    # 1c. Persistently consume one-time approval nonce BEFORE creating ANY cluster resource (closes P1-15).
    assert rc_spec.approval_one_time_nonce is not None and rc_spec.approval_id is not None
    consume_2b_approval_nonce(
        cfg.private_root,
        nonce=rc_spec.approval_one_time_nonce,
        approval_id=rc_spec.approval_id,
        run_id=ledger.run_id,
    )

    # 2. Record intent -> create isolated namespace -> IMMEDIATELY persist real namespace UID!
    store.record_intent(
        ledger,
        entry_id="k8s_smoke_namespace",
        kind="k8s_namespace",
        target_endpoint=rc_spec.expected_api_server,
        name=ns_name,
        intent=f"create_isolated_smoke_namespace:{ns_name}",
        ownership_marker=marker,
        extra_identity={"cluster_anchor_uid": rc_spec.expected_cluster_anchor_uid},
    )
    cr_status, cr_obj = kube_client.request_json(
        "POST",
        "/api/v1/namespaces",
        body={
            "apiVersion": "v1",
            "kind": "Namespace",
            "metadata": {
                "name": ns_name,
                "labels": {SMOKE_RUN_LABEL_KEY: ledger.run_id},
                "annotations": {SMOKE_OWNER_ANNOTATION_KEY: marker},
            },
        },
        timeout_seconds=15.0,
    )
    if cr_status not in (200, 201):
        kube_client.close()
        raise RollingClusterError(f"2b_namespace_create_http_{cr_status}")
    ns_uid = str((cr_obj.get("metadata") or {}).get("uid") or "")
    if not ns_uid:
        kube_client.close()
        raise RollingClusterError("2b_namespace_create_missing_uid")
    store.record_acquired(ledger, "k8s_smoke_namespace", oid_or_uid=ns_uid)

    samples: list[EdgeProbeSample] = []
    probe_stop = threading.Event()
    probe_first_error = threading.Event()
    phase_lock = threading.Lock()
    current_phase_ref = ["baseline"]
    # P1-16: Bridge window MUST NOT freeze before Step 10 (`dual-route`) submission!
    frozen_window_ref: list[BridgeWindow | None] = [None]
    bridge_window_path = tls_work_root / "bridge-window.json"

    ssl_ctx = ssl.create_default_context(cafile=str(rc_spec.edge_ca_cert_path))
    edge_opener = urllib.request.build_opener(
        urllib.request.ProxyHandler({}),
        urllib.request.HTTPSHandler(context=ssl_ctx),
    )

    def _probe_once(phase: str, path: str, proto_header: str | None, *, round_id: int | None = None) -> EdgeProbeSample:
        ts = time.monotonic()
        now_utc_ep = int(time.time())
        win = frozen_window_ref[0]
        dl_epoch = win.frozen_deadline_epoch_utc if win else None
        probe_timeout = min(0.9, rc_spec.probe_interval_seconds)

        # P1-16C: `/agent/v1/connect` MUST use genuine authenticated RFC 6455 WebSocket Upgrade with request-bound slot evidence!
        if path == "/agent/v1/connect":
            ws_status, ws_hdrs, ws_ok, ws_err, ws_req_id, ws_bound_slot = probe_websocket_upgrade_over_tls(
                edge_url=rc_spec.trusted_edge_url,
                path=path,
                ssl_ctx=ssl_ctx,
                bearer_token=ws_bearer_token,
                protocol_header=proto_header,
                timeout_seconds=probe_timeout,
            )
            done_ts = time.monotonic()
            obs_slot, exp_slot = classify_edge_response_slot(
                phase=phase,
                protocol_header=proto_header,
                status_code=ws_status or 0,
                response_headers=ws_hdrs,
                response_body=None,
                source_version=rc_spec.source_version,
                target_version=rc_spec.target_version,
                now_epoch_utc=now_utc_ep,
                bridge_deadline_epoch=dl_epoch,
                path=path,
            )
            effective_obs = ws_bound_slot if (ws_ok and ws_bound_slot in ("source", "target")) else "unknown"
            return EdgeProbeSample(
                phase=phase,
                monotonic_s=ts,
                completed_monotonic_s=done_ts,
                path=path,
                protocol_header=proto_header,
                status_code=ws_status,
                slot_observed=effective_obs,
                expected_slot=exp_slot,
                error=ws_err or (None if ws_bound_slot else "2b_ws_slot_evidence_unbound"),
                utc_epoch=now_utc_ep,
                is_websocket=True,
                ws_accept_verified=ws_ok,
                round_id=round_id,
                ws_request_id=ws_req_id,
                ws_upstream_slot_evidence=ws_bound_slot,
            )

        url = f"{rc_spec.trusted_edge_url.rstrip('/')}{path}"
        hdrs = {"X-Kodex-Protocol": proto_header} if proto_header else {}
        req = urllib.request.Request(url, headers=hdrs, method="GET")
        try:
            with edge_opener.open(req, timeout=probe_timeout) as resp:
                raw_b = resp.read(65536).decode("utf-8", errors="replace")
                done_ts = time.monotonic()
                body = json.loads(raw_b) if raw_b.strip().startswith("{") else {}
                obs_slot, exp_slot = classify_edge_response_slot(
                    phase=phase,
                    protocol_header=proto_header,
                    status_code=resp.status,
                    response_headers=dict(resp.headers.items()),
                    response_body=body,
                    source_version=rc_spec.source_version,
                    target_version=rc_spec.target_version,
                    now_epoch_utc=now_utc_ep,
                    bridge_deadline_epoch=dl_epoch,
                    path=path,
                )
                return EdgeProbeSample(
                    phase=phase,
                    monotonic_s=ts,
                    completed_monotonic_s=done_ts,
                    path=path,
                    protocol_header=proto_header,
                    status_code=resp.status,
                    slot_observed=obs_slot,
                    expected_slot=exp_slot,
                    utc_epoch=now_utc_ep,
                    round_id=round_id,
                )
        except urllib.error.HTTPError as herr:
            done_ts = time.monotonic()
            obs_slot, exp_slot = classify_edge_response_slot(
                phase=phase,
                protocol_header=proto_header,
                status_code=herr.code,
                response_headers=dict(herr.headers.items()) if herr.headers else {},
                response_body=None,
                source_version=rc_spec.source_version,
                target_version=rc_spec.target_version,
                now_epoch_utc=now_utc_ep,
                bridge_deadline_epoch=dl_epoch,
                path=path,
            )
            err_tag = None if (herr.code == 426 and exp_slot == "426") else f"http_{herr.code}"
            return EdgeProbeSample(
                phase=phase,
                monotonic_s=ts,
                completed_monotonic_s=done_ts,
                path=path,
                protocol_header=proto_header,
                status_code=herr.code,
                slot_observed=obs_slot,
                expected_slot=exp_slot,
                error=err_tag,
                utc_epoch=now_utc_ep,
                round_id=round_id,
            )
        except Exception as exc:
            return EdgeProbeSample(
                phase=phase,
                monotonic_s=ts,
                completed_monotonic_s=time.monotonic(),
                path=path,
                protocol_header=proto_header,
                status_code=None,
                slot_observed=None,
                expected_slot="source",
                error=type(exc).__name__,
                utc_epoch=now_utc_ep,
                round_id=round_id,
            )

    h3_proc: subprocess.Popen[bytes] | None = None
    probe_thread: threading.Thread | None = None

    def _edge_probe_loop() -> None:
        next_tick = time.monotonic()
        round_seq = 0
        while not probe_stop.is_set():
            round_seq += 1
            with phase_lock:
                phase = current_phase_ref[0]
            win = frozen_window_ref[0]
            dl_epoch = win.frozen_deadline_epoch_utc if win else None
            probe_matrix = plan_edge_probe_requests(
                phase,
                source_version=rc_spec.source_version,
                target_version=rc_spec.target_version,
                now_epoch_utc=int(time.time()),
                bridge_deadline_epoch=dl_epoch,
            )
            failed = False
            for path, proto_hdr in probe_matrix:
                sample = _probe_once(phase, path, proto_hdr, round_id=round_seq)
                samples.append(sample)
                if (
                    sample.error
                    or (sample.status_code is not None and 500 <= sample.status_code <= 599)
                    or sample.slot_observed != sample.expected_slot
                    or (path == "/agent/v1/connect" and not verify_ws_request_bound_slot_evidence(sample))
                ):
                    failed = True
                    probe_first_error.set()
                    if h3_proc is not None and h3_proc.poll() is None:
                        try:
                            h3_proc.terminate()
                        except OSError:
                            pass
                    break
            if failed:
                break
            next_tick += rc_spec.probe_interval_seconds
            sleep_for = max(0.0, next_tick - time.monotonic())
            probe_stop.wait(timeout=sleep_for)

    def _freeze_and_persist_step10_window(reported_deadline_epoch: int | None) -> None:
        """Freeze exact Step-10 (`dual-route`) bridge window once and reject ANY subsequent drift with ZERO tolerance (P1-16B)."""
        enter_utc = int(time.time())
        expected_win = compute_bridge_window(
            projection_s=rc_spec.projection_upper_seconds,
            validate_s=rc_spec.validate_upper_seconds,
            reload_s=rc_spec.reload_upper_seconds,
            probe_interval_s=rc_spec.probe_interval_seconds,
            clock_skew_s=rc_spec.clock_skew_upper_seconds,
            now_epoch_utc=enter_utc,
            is_production=False,
        )
        was_frozen = frozen_window_ref[0] is not None
        frozen = freeze_or_validate_step10_deadline(
            frozen_window_ref[0],
            reported_deadline_epoch,
            expected_deadline_epoch=expected_win.frozen_deadline_epoch_utc,
            window_seconds=expected_win.window_seconds,
        )
        if was_frozen:
            return
        bw_fd = os.open(str(bridge_window_path), os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        try:
            _write_all_fd(
                bw_fd,
                (
                    json.dumps(
                        {
                            "run_id": ledger.run_id,
                            "step": "dual-route",
                            "frozen_at_utc": enter_utc,
                            "window_seconds": frozen.window_seconds,
                            "frozen_deadline_epoch_utc": frozen.frozen_deadline_epoch_utc,
                        },
                        sort_keys=True,
                    )
                    + "\n"
                ).encode("utf-8"),
            )
            os.fsync(bw_fd)
        finally:
            os.close(bw_fd)
        frozen_window_ref[0] = frozen

    try:
        # 3. Prove THIS run's newly created namespace actually has Ready A2S/W1S/L7/PG/Redis BEFORE baseline probe (P1-16)!
        pods_st, pods_doc = kube_client.request_json("GET", f"/api/v1/namespaces/{ns_name}/pods", timeout_seconds=10.0)
        if pods_st != 200:
            raise RollingClusterError(f"2b_baseline_pods_get_http_{pods_st}")
        wl_errs = verify_namespace_baseline_workloads_ready(
            pods_doc,
            expected_namespace=ns_name,
            expected_source_image_digest=rc_spec.source_image_digest,
        )
        if wl_errs:
            raise RollingClusterError(wl_errs[0])

        # 3b. Require initial green baseline on BOTH /healthz AND authenticated WS /agent/v1/connect BEFORE launching H3!
        baseline_sample = _probe_once("baseline", "/healthz", rc_spec.source_version)
        if baseline_sample.error or baseline_sample.status_code != 200 or baseline_sample.slot_observed != "source":
            raise RollingClusterError("2b_pre_rolling_baseline_not_green")
        baseline_ws = _probe_once("baseline", "/agent/v1/connect", rc_spec.source_version)
        if baseline_ws.error or not baseline_ws.ws_accept_verified or baseline_ws.slot_observed != "source":
            raise RollingClusterError("2b_pre_rolling_ws_baseline_not_green")

        # 4. Pre-write re-check of live namespace UID & marker before invoking H3.
        chk_st, chk_ns = kube_client.request_json("GET", f"/api/v1/namespaces/{ns_name}", timeout_seconds=10.0)
        chk_meta = chk_ns.get("metadata") or {}
        ok_pre, pre_errs = validate_namespace_delete_preconditions(
            namespace=ns_name,
            run_id=ledger.run_id,
            expected_uid=ns_uid,
            observed_uid=chk_meta.get("uid") if chk_st == 200 else None,
            observed_run_label=(chk_meta.get("labels") or {}).get(SMOKE_RUN_LABEL_KEY),
            expected_marker=marker,
            observed_marker=(chk_meta.get("annotations") or {}).get(SMOKE_OWNER_ANNOTATION_KEY),
        )
        if not ok_pre:
            raise RollingClusterError(f"2b_prewrite_namespace_drift:{pre_errs[0]}")

        h3_argv = build_h3_cli_argv(
            h3_executor_path=rc_spec.h3_executor_path,
            subcommand="execute-unit",
            host_policy_path=rc_spec.h3_host_policy_path,
            operation_id=op_id,
            plan_sha256=rc_spec.h3_plan_sha256,
        )
        h3_status_argv = build_h3_cli_argv(
            h3_executor_path=rc_spec.h3_executor_path,
            subcommand="status",
            host_policy_path=rc_spec.h3_host_policy_path,
            operation_id=op_id,
            plan_sha256=rc_spec.h3_plan_sha256,
        )
        h3_proc = supervisor.register(
            subprocess.Popen(
                h3_argv,
                cwd=str(cwd),
                env=h3_env,
                stdin=subprocess.DEVNULL,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                start_new_session=True,
            )
        )
        h3_stderr_drainer = _BackgroundPipeDrainer(h3_proc.stderr)
        probe_window_start = time.monotonic()
        probe_thread = threading.Thread(target=_edge_probe_loop, name="kodex-smoke-2b-probe", daemon=True)
        probe_thread.start()

        assert h3_proc.stdout is not None
        final_h3_doc: dict[str, Any] = {}
        stdout_buf = bytearray()
        sel = selectors.DefaultSelector()
        sel.register(h3_proc.stdout, selectors.EVENT_READ)
        last_status_poll = 0.0

        def _apply_phase_update(phase_val: str, ev_doc: Mapping[str, Any]) -> None:
            if phase_val == "dual-route":
                raw_dl = ev_doc.get("bridge_deadline_epoch")
                if raw_dl is None:
                    raw_dl = ev_doc.get("bridgeDeadlineEpoch")
                _freeze_and_persist_step10_window(raw_dl if isinstance(raw_dl, int) and not isinstance(raw_dl, bool) else None)
            with phase_lock:
                current_phase_ref[0] = phase_val

        try:
            while True:
                deadline.check_work("2b_h3_rolling")
                if probe_first_error.is_set():
                    raise RollingClusterError("2b_edge_probe_failed_aborted_h3")
                events = sel.select(timeout=0.5)
                if events:
                    chunk = os.read(h3_proc.stdout.fileno(), 65536)
                    if not chunk:
                        break
                    stdout_buf.extend(chunk)
                    while b"\n" in stdout_buf:
                        nl = stdout_buf.index(b"\n")
                        line_b = bytes(stdout_buf[:nl])
                        del stdout_buf[: nl + 1]
                        text = line_b.decode("utf-8", errors="replace").strip()
                        if text.startswith("{"):
                            try:
                                ev = json.loads(text)
                            except json.JSONDecodeError:
                                continue
                            if isinstance(ev, Mapping):
                                phase_val = parse_h3_status_phase(ev)
                                if phase_val is not None:
                                    _apply_phase_update(phase_val, ev)
                                if ev.get("event") == "result" or "l7_probe_headers" in ev or "residuals" in ev:
                                    final_h3_doc = dict(ev)
                else:
                    now_m = time.monotonic()
                    if h3_proc.poll() is not None:
                        break
                    if now_m - last_status_poll >= 1.0:
                        last_status_poll = now_m
                        st_rc, st_out, _st_err = supervisor.run_capture_payload(
                            h3_status_argv,
                            env=h3_env,
                            cwd=cwd,
                            timeout_seconds=min(5.0, deadline.check_work("2b_h3_status")),
                            max_stdout_bytes=256 * 1024,
                        )
                        if st_rc == 0:
                            try:
                                st_doc = json.loads(st_out)
                            except json.JSONDecodeError:
                                st_doc = None
                            if isinstance(st_doc, Mapping):
                                phase_val = parse_h3_status_phase(st_doc)
                                if phase_val is not None:
                                    _apply_phase_update(phase_val, st_doc)
                                if "l7_probe_headers" in st_doc or "residuals" in st_doc:
                                    final_h3_doc = dict(st_doc)
            if stdout_buf:
                rem_text = stdout_buf.decode("utf-8", errors="replace").strip()
                if rem_text.startswith("{"):
                    try:
                        rem_doc = json.loads(rem_text)
                        if isinstance(rem_doc, Mapping):
                            final_h3_doc = dict(rem_doc)
                    except json.JSONDecodeError:
                        pass
        finally:
            sel.close()
            h3_stderr_drainer.join(timeout_seconds=2.0)

        rc_h3 = h3_proc.wait(timeout=min(10.0, deadline.check_work("2b_h3_wait")))

        # P1-16: STOP & JOIN probe thread COMPLETELY before running the single final verdict (zero trailing race!).
        probe_window_end = time.monotonic()
        probe_stop.set()
        if probe_thread is not None:
            probe_thread.join(timeout=5.0)
            if probe_thread.is_alive():
                raise RollingClusterError("2b_probe_thread_still_alive")
            probe_thread = None

        if probe_first_error.is_set():
            raise RollingClusterError("2b_edge_probe_failed_aborted_h3")
        if rc_h3 != 0:
            raise RollingClusterError(f"2b_h3_executor_failed:rc_{rc_h3}")
        if frozen_window_ref[0] is None:
            raise RollingClusterError("2b_step10_window_never_frozen")

        # 5. Single final verdict AFTER probe thread has fully drained!
        ok_probe, probe_errs = evaluate_edge_probe_samples(
            samples,
            required_phases=THIRTEEN_ROLLING_STEPS,
            max_gap_seconds=rc_spec.probe_interval_seconds,
            source_version=rc_spec.source_version,
            target_version=rc_spec.target_version,
            bridge_deadline_epoch=frozen_window_ref[0].frozen_deadline_epoch_utc,
            expected_window_start_monotonic_s=probe_window_start,
            expected_window_end_monotonic_s=probe_window_end,
        )
        if not ok_probe:
            raise RollingClusterError(f"2b_edge_probe_invalid:{probe_errs[0]}")

        final_errs = verify_h3_final_result(
            final_h3_doc,
            expected_operation_id=op_id,
            expected_plan_sha256=rc_spec.h3_plan_sha256,
            expected_namespace=ns_name,
            expected_bridge_deadline_epoch=frozen_window_ref[0].frozen_deadline_epoch_utc,
        )
        if final_errs:
            raise RollingClusterError(final_errs[0])

        l7_headers = final_h3_doc.get("l7_probe_headers")
        if not isinstance(l7_headers, Mapping):
            raise RollingClusterError("2b_missing_l7_probe_headers_evidence")
        hdr_errs = validate_l7_probe_headers(
            {str(k): str(v) for k, v in l7_headers.items()},
            expected_stage="a-only",
            expected_generation=str(final_h3_doc.get("config_generation") or ""),
            expected_source_version=rc_spec.source_version,
            expected_target_version=rc_spec.target_version,
            expected_deadline=0,
        )
        if hdr_errs:
            raise RollingClusterError(f"2b_l7_headers_invalid:{hdr_errs[0]}")

        res_doc = final_h3_doc.get("residuals")
        if not isinstance(res_doc, Mapping):
            raise RollingClusterError("2b_missing_residual_evidence")
        # P1-16C: Require per-WS-request upstream/downstream slot correlation (never trust bare global boolean alone!).
        ws_slot_map = res_doc.get("observed_ws_request_slots")
        ws_samples = [s for s in samples if s.path == "/agent/v1/connect"]
        per_req_ws_match = (
            isinstance(ws_slot_map, Mapping)
            and bool(ws_samples)
            and all(
                s.ws_request_id is not None
                and ws_slot_map.get(s.ws_request_id) == s.slot_observed
                for s in ws_samples
            )
        )
        res_errs = validate_cluster_residual_zero(
            old_a_pods=int(res_doc.get("old_a_pods", -1)),
            old_b_pods=int(res_doc.get("old_b_pods", -1)),
            old_w_pods=int(res_doc.get("old_w_pods", -1)),
            terminating_pods=int(res_doc.get("terminating_pods", -1)),
            residual_connections=int(res_doc.get("residual_connections", -1)),
            target_a_readyz_ok=res_doc.get("target_a_readyz_ok") is True,
            target_w_readyz_ok=res_doc.get("target_w_readyz_ok") is True,
            observed_target_version=str(res_doc.get("observed_target_version") or ""),
            expected_target_version=rc_spec.target_version,
            endpoint_slice_ready_matches_target=res_doc.get("endpoint_slice_ready_matches_target") is True,
            same_pod_dual_get_verified=res_doc.get("same_pod_dual_get_verified") is True,
            replicaset_uids_target_only=res_doc.get("replicaset_uids_target_only") is True,
            upstream_downstream_match=(res_doc.get("upstream_downstream_match") is True and per_req_ws_match),
        )
        if res_errs:
            raise RollingClusterError(f"2b_cluster_residuals_nonzero:{res_errs[0]}")

        return {
            "namespace": ns_name,
            "namespace_uid": ns_uid,
            "bridge_window_seconds": frozen_window_ref[0].window_seconds,
            "probe_samples": len(samples),
            "steps": list(THIRTEEN_ROLLING_STEPS),
            "verification_limits": [
                "2b_isolated_rehearsal_is_not_production_onboarding_backup_entry_signoff_capacity_recovery_or_h6_evidence"
            ],
        }
    finally:
        probe_stop.set()
        probe_alive_after_join = False
        if probe_thread is not None:
            probe_thread.join(timeout=5.0)
            probe_alive_after_join = probe_thread.is_alive()
        if h3_proc is not None and h3_proc.poll() is None:
            supervisor.terminate_all(grace_seconds=5.0)
        kube_client.close()
        if probe_alive_after_join:
            raise RollingClusterError("2b_probe_thread_still_alive")
