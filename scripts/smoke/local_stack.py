"""U1 + U2 + 1C local real-process stack, isolated PG17/Redis lifecycle, shared identity, and 1C probes.

Closes P1-04 (bounded pipe draining), P1-06 (PG17 preflight + single-tx locked DROP + parse_pg_bool),
P1-07 (Redis exclusivity + mandatory ACL + derived families), P1-08 (`business_protocol` on /readyz),
P1-09 (strict unixCommand + dual-cred auth.yml + real `status` & `ref`/`lifecycle` contracts),
P1-10 (real dual-tenant `AgentSqlQueryResult` + structured ACP probe failure), and P2-02 (explicit cwd
and role-scoped clean env for every subprocess).
"""

from __future__ import annotations

import json
import os
import re
import secrets
import shlex
import subprocess
import threading
import time
import urllib.error
import urllib.request
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable, Mapping, Sequence

from .config import (
    RUN_ID_RE,
    ArtifactSpec,
    PostgresConfigSpec,
    RedisConfigSpec,
    RunDirectoryLayout,
    SmokeConfig,
    build_clean_env,
    read_secret_file,
    validate_target_bin_path,
)
from .ledger import (
    DeadlineExceededError,
    LedgerStore,
    MonotonicDeadline,
    ProcessSupervisor,
    ResourceEntry,
    RunLedger,
    sanitize_error_code,
    verify_resource_ownership,
)

MIN_REDIS_EXEC_BUDGET_SECONDS: float = 0.05
MAX_REDIS_SOCKET_TIMEOUT_SECONDS: float = 5.0

RUNTIME_INSTANCE_PREFIX = b"kodex:runtime:instances:"

PROTECTED_SHARED_REDIS_FAMILIES: tuple[bytes, ...] = (
    b"v24:kodex:turn",
    b"v24:kodex:turn:env-terminal:v30",
    b"kodex:frontend-command-admission:v1:default",
    b"kodex:env-connect:default:v30",
    b"kodex:turn",
)

BOUND_PORT_RE = re.compile(r"listening on http://127\.0\.0\.1:(\d+)")
AGENT_SQL_QUERY_MODEL_VERSION = 4

# Non-probe ACP failure codes that must NEVER be accepted as a real bounded ACP probe failure (P1-10).
ACP_NON_PROBE_ERROR_CODES: frozenset[str] = frozenset(
    {
        "invalid_usage",
        "usage_error",
        "unauthorized",
        "unauthenticated",
        "forbidden",
        "acp_client_not_found",
        "unknown_environment",
        "environment_offline",
        "environment_revoked",
        "unavailable",
        "connection_refused",
        "upgrade_required",
    }
)


class StackError(RuntimeError):
    """Raised on local stack, PG, Redis, U2 identity, or 1C assertion failure."""


def schema_name_for_run(run_id: str) -> str:
    if not RUN_ID_RE.match(run_id):
        raise ValueError("invalid_run_id")
    return f"e2e_{run_id}"


def schema_ownership_marker(run_id: str, host_id: str) -> str:
    if not RUN_ID_RE.match(run_id):
        raise ValueError("invalid_run_id")
    safe_host = re.sub(r"[^A-Za-z0-9._-]", "_", host_id)
    return f"kodex-e2e40:run={run_id}:host={safe_host}"


def expected_redis_families(run_id: str) -> tuple[bytes, ...]:
    ns = schema_name_for_run(run_id).encode("ascii")
    return (
        ns,
        b"kodex:env-connect:" + ns + b":v30",
        b"kodex:frontend-command-admission:v1:" + ns,
    )


def redis_key_matches_family(key: bytes, family_prefix: bytes) -> bool:
    if not isinstance(key, (bytes, bytearray)) or not isinstance(family_prefix, (bytes, bytearray)):
        raise TypeError("redis_keys_must_be_bytes")
    prefix = bytes(family_prefix).rstrip(b":")
    if not prefix:
        return False
    raw = bytes(key)
    return raw == prefix or raw.startswith(prefix + b":")


def classify_redis_key(
    key: bytes,
    *,
    owned_families: Sequence[bytes],
    protected_shared_families: Sequence[bytes] = PROTECTED_SHARED_REDIS_FAMILIES,
) -> str:
    raw = bytes(key)
    if raw.startswith(RUNTIME_INSTANCE_PREFIX) and len(raw) > len(RUNTIME_INSTANCE_PREFIX):
        return "runtime_instance"
    for shared in protected_shared_families:
        if redis_key_matches_family(raw, shared):
            return "shared_protected"
    for owned in owned_families:
        if redis_key_matches_family(raw, owned):
            return "owned"
    return "unknown"


# ---------------------------------------------------------------------------
# Pure PG17 preflight, boolean codec, & locked DROP SQL builders (P1-06)
# ---------------------------------------------------------------------------


def parse_pg_bool(raw: Any) -> bool:
    """Parse PostgreSQL boolean text (`t`/`f`/`true`/`false`) or native bool strictly (closes P1-06)."""
    if isinstance(raw, bool):
        return raw
    if isinstance(raw, str):
        token = raw.strip().lower()
        if token in ("t", "true"):
            return True
        if token in ("f", "false"):
            return False
    raise StackError("invalid_pg_boolean_value")


def verify_pg_ro_role_row(row: Mapping[str, Any]) -> list[str]:
    """Pure verifier for `PostgresAgentSqlImpl.kt:365-410` RO role invariants (P1-06)."""
    errors: list[str] = []
    if row.get("rolname") != "kodex_sql_ro":
        errors.append("ro_role_name_mismatch")
    if row.get("rolcanlogin") is not True:
        errors.append("ro_role_missing_login")
    for priv in ("rolsuper", "rolcreaterole", "rolcreatedb", "rolreplication", "rolbypassrls"):
        if row.get(priv) is not False:
            errors.append(f"ro_role_forbidden_priv:{priv}")
    mc = row.get("member_count")
    if isinstance(mc, bool) or not isinstance(mc, int) or mc != 0:
        errors.append("ro_role_nonzero_memberships")
    if str(row.get("default_transaction_read_only", "")).lower() != "on":
        errors.append("ro_role_default_ro_not_on")
    if row.get("has_db_create") is not False:
        errors.append("ro_role_must_not_have_db_create")
    if row.get("has_schema_create") is not False:
        errors.append("ro_role_must_not_have_schema_create")
    return errors


def parse_pg_oid_text(raw: Any) -> int | None:
    """Strictly parse PostgreSQL `oid::text` canonical positive decimal string (closes P1-06)."""
    if not isinstance(raw, str) or not re.fullmatch(r"[1-9][0-9]{0,18}", raw.strip()):
        return None
    return int(raw.strip())


def verify_pg_preflight_snapshot(
    meta: Mapping[str, Any],
    *,
    expected_system_identifier: str,
    expected_db_oid: int,
    expected_database: str,
    expected_maint_user: str,
    expected_app_user: str,
) -> list[str]:
    """Pure verifier for full U1 PG17 preflight JSON snapshot (closes P1-06)."""
    errors: list[str] = []
    ver_num = meta.get("server_version_num")
    if isinstance(ver_num, bool) or not isinstance(ver_num, int) or not (170000 <= ver_num < 180000):
        errors.append("pg_version_not_17")
    if meta.get("is_in_recovery") is not False:
        errors.append("pg_instance_in_recovery_not_primary")
    if str(meta.get("system_identifier", "")) != expected_system_identifier:
        errors.append("pg_system_identifier_drift")
    if meta.get("current_database") != expected_database:
        errors.append("pg_database_name_drift")
    parsed_db_oid = parse_pg_oid_text(meta.get("db_oid"))
    if parsed_db_oid is None or parsed_db_oid != expected_db_oid:
        errors.append("pg_db_oid_drift")
    if meta.get("non_system_schema_count") != 0:
        errors.append("pg_database_not_empty_schemas")
    pub_obj_cnt = meta.get("public_user_object_count")
    if isinstance(pub_obj_cnt, bool) or not isinstance(pub_obj_cnt, int) or pub_obj_cnt != 0:
        errors.append("pg_public_schema_not_empty")
    if meta.get("other_sessions") != 0:
        errors.append("pg_database_not_exclusive_sessions")
    if meta.get("prepared_xacts") != 0:
        errors.append("pg_database_prepared_xacts_present")

    maint_row = meta.get("maint_role")
    if not isinstance(maint_row, Mapping):
        errors.append("pg_maint_role_missing")
    else:
        if maint_row.get("rolname") != expected_maint_user:
            errors.append("pg_maint_role_name_mismatch")
        if maint_row.get("rolsuper") is not False:
            errors.append("pg_maint_role_forbids_superuser")
        if maint_row.get("rolbypassrls") is not True:
            errors.append("pg_maint_role_missing_force_rls_visibility")
        if maint_row.get("has_db_create") is not True:
            errors.append("pg_maint_role_missing_db_create")

    app_row = meta.get("app_role")
    if not isinstance(app_row, Mapping):
        errors.append("pg_app_role_missing")
    else:
        if app_row.get("rolname") != expected_app_user:
            errors.append("pg_app_role_name_mismatch")
        if app_row.get("rolsuper") is not False or app_row.get("rolbypassrls") is not False:
            errors.append("pg_app_role_overprivileged")
        if app_row.get("has_db_create") is not False:
            errors.append("pg_app_role_must_not_have_db_create")

    ro_row = meta.get("ro_role")
    if not isinstance(ro_row, Mapping):
        errors.append("pg_ro_role_missing")
    else:
        errors.extend(verify_pg_ro_role_row(ro_row))
    return errors


def b_aux_schemas_for_run(run_id: str) -> dict[str, str]:
    """Derive the ONLY two approved B-class (V0240M38 R2b) auxiliary PG schemas for `run_id` (P1-06)."""
    if not RUN_ID_RE.match(run_id):
        raise ValueError("invalid_run_id")
    return {
        "r8_stage": f"kodex_smoke_r8_stage_{run_id}",
        "r8_view": f"kodex_smoke_r8_view_{run_id}",
    }


# P1-06: B-class migration (V0240M38 R2b) is NOT delivered yet; auto-drop of `pg_aux_schema` MUST remain unconditionally closed!
B_CLASS_MIGRATION_DELIVERED: bool = False


def verify_pg_drop_authority(
    entry: ResourceEntry,
    *,
    ledger_run_id: str,
    ledger_host_id: str,
    expected_endpoint: str,
    expected_system_identifier: str,
    expected_db_oid: int,
    expected_maint_user: str,
    allow_b_aux_schemas: bool = False,
    approved_b_aux_schemas: Sequence[str] | None = None,
    expected_b_view_owner_role: str | None = None,
) -> tuple[bool, str, dict[str, Any]]:
    """Re-derive permitted PG schema name & ownership marker from trusted run identity; unconditionally refuse B aux schemas while B is undelivered (P1-06)."""
    if entry.target_endpoint != expected_endpoint:
        return False, "pg_endpoint_mismatch", {}
    if not entry.oid_or_uid or parse_pg_oid_text(entry.oid_or_uid) is None:
        return False, "recorded_schema_oid_missing", {}
    schema_oid = int(entry.oid_or_uid)

    expected_owner = expected_maint_user
    if entry.kind == "pg_schema":
        derived_schema = schema_name_for_run(ledger_run_id)
        if entry.name != derived_schema:
            return False, "pg_schema_name_not_derived_from_run_id", {}
    elif entry.kind == "pg_aux_schema":
        if not B_CLASS_MIGRATION_DELIVERED:
            return False, "pg_aux_schema_disabled_b_undelivered", {}
        if not allow_b_aux_schemas:
            return False, "pg_aux_schema_forbidden_without_b_class", {}
        if entry.extra_identity.get("migration_class") != "b":
            return False, "pg_aux_schema_missing_b_migration_class", {}
        allowed_aux = b_aux_schemas_for_run(ledger_run_id)
        aux_role = entry.extra_identity.get("aux_role")
        if aux_role not in allowed_aux or entry.name != allowed_aux[aux_role]:
            return False, "pg_aux_schema_not_in_approved_pair", {}
        if approved_b_aux_schemas is not None and entry.name not in set(approved_b_aux_schemas):
            return False, "pg_aux_schema_not_approved_in_config", {}
        if aux_role == "r8_view":
            if not expected_b_view_owner_role or not expected_b_view_owner_role.strip():
                return False, "pg_aux_schema_missing_view_owner_role", {}
            expected_owner = expected_b_view_owner_role.strip()
    else:
        return False, "pg_drop_invalid_resource_kind", {}

    derived_marker = schema_ownership_marker(ledger_run_id, ledger_host_id)
    if entry.ownership_marker != derived_marker:
        return False, "pg_schema_marker_not_derived_from_run_identity", {}

    for req_key in ("owner", "db_oid", "system_identifier"):
        if not entry.extra_identity.get(req_key):
            return False, f"pg_recorded_identity_missing:{req_key}", {}

    rec_owner = entry.extra_identity["owner"]
    rec_db_oid = parse_pg_oid_text(entry.extra_identity["db_oid"])
    rec_sys_id = entry.extra_identity["system_identifier"]
    if rec_owner != expected_owner:
        return False, "pg_recorded_owner_mismatch", {}
    if rec_db_oid is None or rec_db_oid != expected_db_oid:
        return False, "pg_recorded_db_oid_mismatch", {}
    if rec_sys_id != expected_system_identifier:
        return False, "pg_recorded_system_identifier_mismatch", {}

    return (
        True,
        "verified",
        {
            "schema_name": entry.name,
            "schema_oid": schema_oid,
            "owner": rec_owner,
            "db_oid": rec_db_oid,
            "system_identifier": rec_sys_id,
            "marker": derived_marker,
        },
    )


def validate_schema_drop_preconditions(
    *,
    expected_system_identifier: str,
    observed_system_identifier: str,
    expected_db_oid: int,
    observed_db_oid: int,
    expected_schema_name: str,
    observed_schema_name: str,
    expected_schema_oid: int,
    observed_schema_oid: int,
    expected_owner: str,
    observed_owner: str,
    expected_marker: str,
    observed_marker: str | None,
    active_connections: int,
    open_transactions: int,
    prepared_transactions: int,
    cross_schema_dependencies: int,
) -> tuple[bool, list[str]]:
    reasons: list[str] = []
    if observed_system_identifier != expected_system_identifier:
        reasons.append("system_identifier_mismatch")
    if observed_db_oid != expected_db_oid:
        reasons.append("db_oid_mismatch")
    if observed_schema_name != expected_schema_name:
        reasons.append("schema_name_mismatch")
    if observed_schema_oid != expected_schema_oid:
        reasons.append("schema_oid_mismatch")
    if observed_owner != expected_owner:
        reasons.append("schema_owner_mismatch")
    if observed_marker != expected_marker:
        reasons.append("schema_marker_mismatch")
    if active_connections != 0:
        reasons.append("active_connections_nonzero")
    if open_transactions != 0:
        reasons.append("open_transactions_nonzero")
    if prepared_transactions != 0:
        reasons.append("prepared_transactions_nonzero")
    if cross_schema_dependencies != 0:
        reasons.append("cross_schema_dependencies_nonzero")
    return (len(reasons) == 0), reasons


def build_locked_schema_drop_sql(
    *,
    expected_system_identifier: str,
    expected_database: str,
    expected_db_oid: int,
    schema_name: str,
    expected_schema_oid: int,
    expected_owner: str,
    expected_marker: str,
) -> str:
    """Build single-transaction locked DROP SCHEMA SQL verifying full identity & full pg_depend closure (P1-06)."""
    for label, ident in (("schema_name", schema_name), ("expected_owner", expected_owner), ("expected_database", expected_database)):
        if not re.match(r"^[a-zA-Z_][a-zA-Z0-9_-]{0,62}$", ident):
            raise StackError(f"invalid_sql_identifier:{label}")
    if not re.match(r"^[0-9]{1,30}$", expected_system_identifier):
        raise StackError("invalid_system_identifier")
    if any(bad in expected_marker for bad in ("'", ";", "\n", "\r", "\x00")):
        raise StackError("invalid_ownership_marker")

    return f"""
    BEGIN;
    SET LOCAL search_path = pg_catalog, pg_temp;
    SELECT pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtext('kodex.schema.init'), {int(expected_schema_oid)}::int4);
    DO $$
    DECLARE
        v_sys_id text;
        v_db_oid oid;
        v_oid oid;
        v_owner text;
        v_marker text;
        v_other_sessions bigint;
        v_open_tx bigint;
        v_prepared bigint;
        v_cross_deps bigint;
    BEGIN
        IF pg_catalog.pg_is_in_recovery() THEN
            RAISE EXCEPTION 'drop_refused:instance_in_recovery';
        END IF;
        SELECT system_identifier::text INTO v_sys_id FROM pg_catalog.pg_control_system();
        SELECT oid INTO v_db_oid FROM pg_catalog.pg_database WHERE datname = pg_catalog.current_database();
        IF v_sys_id IS DISTINCT FROM '{expected_system_identifier}'
           OR pg_catalog.current_database() IS DISTINCT FROM '{expected_database}'
           OR v_db_oid IS DISTINCT FROM {int(expected_db_oid)}::oid THEN
            RAISE EXCEPTION 'drop_refused:instance_or_database_drift';
        END IF;

        SELECT count(*) INTO v_other_sessions
          FROM pg_catalog.pg_stat_activity
         WHERE datname = pg_catalog.current_database() AND pid <> pg_catalog.pg_backend_pid();
        SELECT count(*) INTO v_open_tx
          FROM pg_catalog.pg_stat_activity
         WHERE datname = pg_catalog.current_database() AND pid <> pg_catalog.pg_backend_pid() AND xact_start IS NOT NULL;
        SELECT count(*) INTO v_prepared
          FROM pg_catalog.pg_prepared_xacts
         WHERE database = pg_catalog.current_database();
        IF v_other_sessions <> 0 OR v_open_tx <> 0 OR v_prepared <> 0 THEN
            RAISE EXCEPTION 'drop_refused:active_sessions_or_prepared_xacts';
        END IF;

        SELECT oid, pg_catalog.pg_get_userbyid(nspowner), pg_catalog.obj_description(oid, 'pg_namespace')
          INTO v_oid, v_owner, v_marker
          FROM pg_catalog.pg_namespace
         WHERE nspname = '{schema_name}';
        IF v_oid IS NULL THEN
            RETURN;
        END IF;
        IF v_oid <> {int(expected_schema_oid)}::oid
           OR v_owner IS DISTINCT FROM '{expected_owner}'
           OR v_marker IS DISTINCT FROM '{expected_marker}' THEN
            RAISE EXCEPTION 'drop_refused:schema_identity_or_marker_mismatch';
        END IF;

        -- Complete RECURSIVE cross-schema pg_depend closure with exact internal pg_toast distinction (P1-06).
        WITH RECURSIVE
        internal_toast_rels AS (
            SELECT c.reltoastrelid AS oid
              FROM pg_catalog.pg_class c
             WHERE c.relnamespace = {int(expected_schema_oid)}::oid
               AND c.reltoastrelid <> 0
            UNION
            SELECT i.indexrelid AS oid
              FROM pg_catalog.pg_class c
              JOIN pg_catalog.pg_index i ON i.indrelid = c.reltoastrelid
             WHERE c.relnamespace = {int(expected_schema_oid)}::oid
               AND c.reltoastrelid <> 0
        ),
        internal_toast_types AS (
            SELECT tc.reltype AS oid
              FROM internal_toast_rels tr
              JOIN pg_catalog.pg_class tc ON tc.oid = tr.oid
             WHERE tc.reltype <> 0
        ),
        seed_objs AS (
            SELECT 'pg_catalog.pg_namespace'::regclass AS cid, {int(expected_schema_oid)}::oid AS oid
            UNION SELECT 'pg_catalog.pg_class'::regclass, c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = {int(expected_schema_oid)}::oid
            UNION SELECT 'pg_catalog.pg_class'::regclass, tr.oid FROM internal_toast_rels tr
            UNION SELECT 'pg_catalog.pg_type'::regclass, tt.oid FROM internal_toast_types tt
            UNION SELECT 'pg_catalog.pg_proc'::regclass, p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = {int(expected_schema_oid)}::oid
            UNION SELECT 'pg_catalog.pg_type'::regclass, t.oid FROM pg_catalog.pg_type t WHERE t.typnamespace = {int(expected_schema_oid)}::oid
            UNION SELECT 'pg_catalog.pg_operator'::regclass, o.oid FROM pg_catalog.pg_operator o WHERE o.oprnamespace = {int(expected_schema_oid)}::oid
            UNION SELECT 'pg_catalog.pg_opfamily'::regclass, f.oid FROM pg_catalog.pg_opfamily f WHERE f.opfnamespace = {int(expected_schema_oid)}::oid
            UNION SELECT 'pg_catalog.pg_opclass'::regclass, oc.oid FROM pg_catalog.pg_opclass oc WHERE oc.opcnamespace = {int(expected_schema_oid)}::oid
            UNION SELECT 'pg_catalog.pg_collation'::regclass, co.oid FROM pg_catalog.pg_collation co WHERE co.collnamespace = {int(expected_schema_oid)}::oid
            UNION SELECT 'pg_catalog.pg_conversion'::regclass, cv.oid FROM pg_catalog.pg_conversion cv WHERE cv.connamespace = {int(expected_schema_oid)}::oid
            UNION SELECT 'pg_catalog.pg_ts_config'::regclass, tc.oid FROM pg_catalog.pg_ts_config tc WHERE tc.cfgnamespace = {int(expected_schema_oid)}::oid
            UNION SELECT 'pg_catalog.pg_ts_dict'::regclass, td.oid FROM pg_catalog.pg_ts_dict td WHERE td.dictnamespace = {int(expected_schema_oid)}::oid
            UNION SELECT 'pg_catalog.pg_ts_parser'::regclass, tp.oid FROM pg_catalog.pg_ts_parser tp WHERE tp.prsnamespace = {int(expected_schema_oid)}::oid
            UNION SELECT 'pg_catalog.pg_ts_template'::regclass, tt.oid FROM pg_catalog.pg_ts_template tt WHERE tt.tmplnamespace = {int(expected_schema_oid)}::oid
            UNION SELECT 'pg_catalog.pg_statistic_ext'::regclass, s.oid FROM pg_catalog.pg_statistic_ext s WHERE s.stxnamespace = {int(expected_schema_oid)}::oid
        ),
        dep_closure(cid, oid) AS (
            SELECT cid, oid FROM seed_objs
            UNION
            SELECT d.classid, d.objid
              FROM pg_catalog.pg_depend d
              JOIN dep_closure dc ON dc.cid = d.refclassid AND dc.oid = d.refobjid
             WHERE d.deptype IN ('n', 'a', 'i')
        ),
        classified AS (
            SELECT dc.cid, dc.oid,
                   CASE
                       WHEN dc.cid = 'pg_catalog.pg_namespace'::regclass THEN dc.oid
                       WHEN dc.cid = 'pg_catalog.pg_class'::regclass AND EXISTS (SELECT 1 FROM internal_toast_rels tr WHERE tr.oid = dc.oid) THEN {int(expected_schema_oid)}::oid
                       WHEN dc.cid = 'pg_catalog.pg_type'::regclass AND EXISTS (SELECT 1 FROM internal_toast_types tt WHERE tt.oid = dc.oid) THEN {int(expected_schema_oid)}::oid
                       WHEN dc.cid = 'pg_catalog.pg_class'::regclass THEN (SELECT c.relnamespace FROM pg_catalog.pg_class c WHERE c.oid = dc.oid)
                       WHEN dc.cid = 'pg_catalog.pg_proc'::regclass THEN (SELECT p.pronamespace FROM pg_catalog.pg_proc p WHERE p.oid = dc.oid)
                       WHEN dc.cid = 'pg_catalog.pg_type'::regclass THEN (SELECT t.typnamespace FROM pg_catalog.pg_type t WHERE t.oid = dc.oid)
                       WHEN dc.cid = 'pg_catalog.pg_rewrite'::regclass THEN (SELECT c.relnamespace FROM pg_catalog.pg_rewrite r JOIN pg_catalog.pg_class c ON c.oid = r.ev_class WHERE r.oid = dc.oid)
                       WHEN dc.cid = 'pg_catalog.pg_trigger'::regclass THEN (SELECT c.relnamespace FROM pg_catalog.pg_trigger tg JOIN pg_catalog.pg_class c ON c.oid = tg.tgrelid WHERE tg.oid = dc.oid)
                       WHEN dc.cid = 'pg_catalog.pg_constraint'::regclass THEN (SELECT co.connamespace FROM pg_catalog.pg_constraint co WHERE co.oid = dc.oid)
                       WHEN dc.cid = 'pg_catalog.pg_attrdef'::regclass THEN (SELECT c.relnamespace FROM pg_catalog.pg_attrdef a JOIN pg_catalog.pg_class c ON c.oid = a.adrelid WHERE a.oid = dc.oid)
                       WHEN dc.cid = 'pg_catalog.pg_policy'::regclass THEN (SELECT c.relnamespace FROM pg_catalog.pg_policy pl JOIN pg_catalog.pg_class c ON c.oid = pl.polrelid WHERE pl.oid = dc.oid)
                       WHEN dc.cid = 'pg_catalog.pg_operator'::regclass THEN (SELECT o.oprnamespace FROM pg_catalog.pg_operator o WHERE o.oid = dc.oid)
                       WHEN dc.cid = 'pg_catalog.pg_opfamily'::regclass THEN (SELECT f.opfnamespace FROM pg_catalog.pg_opfamily f WHERE f.oid = dc.oid)
                       WHEN dc.cid = 'pg_catalog.pg_opclass'::regclass THEN (SELECT oc.opcnamespace FROM pg_catalog.pg_opclass oc WHERE oc.oid = dc.oid)
                       WHEN dc.cid = 'pg_catalog.pg_statistic_ext'::regclass THEN (SELECT s.stxnamespace FROM pg_catalog.pg_statistic_ext s WHERE s.oid = dc.oid)
                       WHEN dc.cid = 'pg_catalog.pg_collation'::regclass THEN (SELECT co.collnamespace FROM pg_catalog.pg_collation co WHERE co.oid = dc.oid)
                       WHEN dc.cid = 'pg_catalog.pg_conversion'::regclass THEN (SELECT cv.connamespace FROM pg_catalog.pg_conversion cv WHERE cv.oid = dc.oid)
                       WHEN dc.cid = 'pg_catalog.pg_ts_config'::regclass THEN (SELECT tc.cfgnamespace FROM pg_catalog.pg_ts_config tc WHERE tc.oid = dc.oid)
                       WHEN dc.cid = 'pg_catalog.pg_ts_dict'::regclass THEN (SELECT td.dictnamespace FROM pg_catalog.pg_ts_dict td WHERE td.oid = dc.oid)
                       WHEN dc.cid = 'pg_catalog.pg_ts_parser'::regclass THEN (SELECT tp.prsnamespace FROM pg_catalog.pg_ts_parser tp WHERE tp.oid = dc.oid)
                       WHEN dc.cid = 'pg_catalog.pg_ts_template'::regclass THEN (SELECT tt.tmplnamespace FROM pg_catalog.pg_ts_template tt WHERE tt.oid = dc.oid)
                       ELSE NULL::oid
                   END AS dep_ns
              FROM dep_closure dc
        )
        SELECT count(*) INTO v_cross_deps
          FROM classified
         WHERE dep_ns IS NULL OR dep_ns <> {int(expected_schema_oid)}::oid;

        IF v_cross_deps <> 0 THEN
            RAISE EXCEPTION 'drop_refused:cross_schema_or_unmapped_dependencies';
        END IF;

        EXECUTE format('DROP SCHEMA %I CASCADE', '{schema_name}');
    END $$;
    COMMIT;
    """


# ---------------------------------------------------------------------------
# Pure Redis cleanup authority & preflight verifiers (P1-07)
# ---------------------------------------------------------------------------


def verify_redis_preflight_snapshot(
    *,
    observed_run_id: str,
    expected_run_id: str,
    observed_role: str,
    observed_acl_user: str,
    expected_acl_user: str,
    connected_clients: int,
    pubsub_channels: int,
    pubsub_numpat: int,
    keyspace_total_keys_all_dbs: int,
    current_dbsize: int,
) -> list[str]:
    """Pure U1 verifier for Redis instance exclusivity, ACL, Pub/Sub isolation, and full-instance emptiness (P1-07)."""
    errors: list[str] = []
    if observed_run_id != expected_run_id:
        errors.append("redis_run_id_drift")
    if observed_role != "master":
        errors.append("redis_role_not_master")
    if observed_acl_user != expected_acl_user:
        errors.append("redis_acl_user_drift")
    if connected_clients != 1:
        errors.append("redis_not_exclusive_clients")
    if pubsub_channels != 0 or pubsub_numpat != 0:
        errors.append("redis_pubsub_not_isolated")
    if keyspace_total_keys_all_dbs != 0 or current_dbsize != 0:
        errors.append("redis_instance_not_empty")
    return errors


def verify_redis_cleanup_authority(
    entry: ResourceEntry,
    *,
    ledger_run_id: str,
    expected_uri: str,
    expected_run_id: str,
    expected_acl_user: str,
    observed_run_id: str,
    observed_acl_user: str,
) -> tuple[bool, str, tuple[bytes, ...]]:
    """Verify ledger, config lock, and live Redis instance ALL match and derive owned families strictly (P1-07)."""
    if not expected_run_id or observed_run_id != expected_run_id:
        return False, "redis_config_run_id_mismatch", ()
    if entry.oid_or_uid != expected_run_id:
        return False, "redis_ledger_config_run_id_mismatch", ()
    if observed_acl_user != expected_acl_user:
        return False, "redis_acl_user_mismatch", ()
    derived = expected_redis_families(ledger_run_id)
    derived_name = ",".join(f.decode("ascii") for f in derived)
    expected_marker = f"kodex-e2e40:redis:{ledger_run_id}"
    ok, reason = verify_resource_ownership(
        entry,
        run_id=ledger_run_id,
        observed_endpoint=expected_uri,
        observed_name=derived_name,
        observed_oid_or_uid=observed_run_id,
        observed_marker=expected_marker,
        observed_extra={"run_id": observed_run_id, "acl_user": observed_acl_user},
    )
    if not ok:
        return False, f"redis_ownership_refused:{reason}", ()
    return True, "verified", derived


# ---------------------------------------------------------------------------
# Pure `/readyz`, U2 `unixCommand`, `auth.yml`, `environment list`, `script`,
# `agent sql`, and ACP probe parsers matching REAL Kotlin contracts (P1-08..10)
# ---------------------------------------------------------------------------


def parse_readyz_payload(body: Mapping[str, Any], *, expected_version: str) -> list[str]:
    """Verify real `CloudBackendAuthAndPlugins.kt:117-122` `/readyz` JSON (`business_protocol`, closes P1-08)."""
    errors: list[str] = []
    if not isinstance(body, Mapping):
        return ["readyz_not_object"]
    if body.get("status") != "ready":
        errors.append("readyz_status_not_ready")
    # Exact wire key is `business_protocol` (@SerialName("business_protocol")).
    proto = body.get("business_protocol")
    if not isinstance(proto, str) or proto != expected_version:
        errors.append("readyz_business_protocol_mismatch")
    for dep in ("postgres", "redis", "turn_wakeup_worker"):
        if dep in body and body[dep] is not True:
            errors.append(f"readyz_dependency_not_ready:{dep}")
    return errors


@dataclass(frozen=True)
class ParsedConnectCommand:
    connect_script_url: str
    token: str
    name: str | None
    scope: str | None
    foreground: bool


# Real `EnvironmentInventory.kt:312` emits `curl -fsSL '<url>/connect.sh' | sh -s -- --token ... [--name ...] [--foreground]`.
# We accept the printed `-fsSL` flag from the server while NEVER executing `curl` (download uses `_NoRedirect`).
_ALLOWED_CURL_FLAGS: frozenset[str] = frozenset({"-fsSL", "-qfsS", "-fsS", "-sS", "-f", "-s", "-S", "-q"})


def parse_connect_unix_command(
    unix_command: str,
    expected_origin: str,
    *,
    expected_name: str | None = None,
    expected_scope: str | None = None,
    require_foreground: bool = True,
) -> ParsedConnectCommand:
    """Strictly parse real `EnvironmentInventory.kt:303-312` `unixCommand` without `eval` (closes P1-09)."""
    if not unix_command or "\n" in unix_command or "\r" in unix_command:
        raise StackError("unix_command_multiline")
    if any(bad in unix_command for bad in (";", "&&", "||", "`", "$(", ">", "<")):
        raise StackError("unix_command_forbidden_shell_meta")
    parts = unix_command.split("|")
    if len(parts) != 2:
        raise StackError("unix_command_must_be_single_pipe")
    curl_tokens = shlex.split(parts[0].strip())
    sh_tokens = shlex.split(parts[1].strip())

    if not curl_tokens or curl_tokens[0] != "curl":
        raise StackError("unix_command_missing_curl")

    expected_url = f"{expected_origin.rstrip('/')}/connect.sh"
    expected_proto = "=http" if expected_url.startswith("http://") else "=https"
    urls: list[str] = []
    seen_proto = False
    i = 1
    while i < len(curl_tokens):
        tok = curl_tokens[i]
        if tok == "--proto":
            if seen_proto or i + 1 >= len(curl_tokens):
                raise StackError("unix_command_invalid_curl_proto")
            if curl_tokens[i + 1] != expected_proto:
                raise StackError("unix_command_curl_proto_mismatch")
            seen_proto = True
            i += 2
        elif tok in ("-L", "--location", "-k", "--insecure", "-x", "--proxy", "--noproxy"):
            raise StackError("unix_command_forbidden_curl_flag")
        elif tok in _ALLOWED_CURL_FLAGS:
            i += 1
        elif tok.startswith("http://") or tok.startswith("https://"):
            urls.append(tok)
            i += 1
        else:
            raise StackError("unix_command_unexpected_curl_token")
    if urls != [expected_url]:
        raise StackError("unix_command_url_origin_mismatch")

    if len(sh_tokens) < 3 or sh_tokens[0] != "sh" or sh_tokens[1] != "-s" or sh_tokens[2] != "--":
        raise StackError("unix_command_missing_sh_prefix")

    token: str | None = None
    name: str | None = None
    scope: str | None = None
    foreground = False
    seen_install_dir = False
    idx = 3
    while idx < len(sh_tokens):
        arg = sh_tokens[idx]
        if arg == "--token":
            if token is not None or idx + 1 >= len(sh_tokens):
                raise StackError("unix_command_duplicate_or_missing_token")
            token = sh_tokens[idx + 1]
            idx += 2
        elif arg == "--name":
            if name is not None or idx + 1 >= len(sh_tokens):
                raise StackError("unix_command_duplicate_or_missing_name")
            name = sh_tokens[idx + 1]
            idx += 2
        elif arg == "--scope":
            if scope is not None or idx + 1 >= len(sh_tokens):
                raise StackError("unix_command_duplicate_or_missing_scope")
            scope = sh_tokens[idx + 1]
            idx += 2
        elif arg == "--foreground":
            if foreground:
                raise StackError("unix_command_duplicate_foreground")
            foreground = True
            idx += 1
        elif arg == "--install-dir":
            if seen_install_dir or idx + 1 >= len(sh_tokens):
                raise StackError("unix_command_duplicate_or_missing_install_dir")
            seen_install_dir = True
            idx += 2
        else:
            raise StackError("unix_command_unexpected_sh_arg")

    if not token or not re.match(r"^[A-Za-z0-9._~+/=-]{16,512}$", token):
        raise StackError("unix_command_malformed_token")
    if expected_name is not None and name != expected_name:
        raise StackError("unix_command_name_mismatch")
    if expected_scope is not None and scope != expected_scope:
        raise StackError("unix_command_scope_mismatch")
    if require_foreground and not foreground:
        raise StackError("unix_command_missing_foreground")

    return ParsedConnectCommand(
        connect_script_url=expected_url,
        token=token,
        name=name,
        scope=scope,
        foreground=foreground,
    )


def _parse_simple_auth_yaml(auth_text: str) -> dict[str, Any]:
    """Parse `ClientAgentConfigStoreImpl.kt:416-433` `auth.yml` preserving top-level vs nested `daemon:` scope."""
    try:
        import yaml

        loaded = yaml.safe_load(auth_text)
        if not isinstance(loaded, Mapping):
            raise StackError("auth_yml_not_mapping")
        return dict(loaded)
    except ImportError:
        pass

    root: dict[str, Any] = {}
    current_section: dict[str, Any] | None = None
    for raw_line in auth_text.splitlines():
        if not raw_line.strip() or raw_line.lstrip().startswith("#"):
            continue
        indent = len(raw_line) - len(raw_line.lstrip(" "))
        if "\t" in raw_line[:indent]:
            raise StackError("auth_yml_invalid_indent")
        stripped = raw_line.strip()
        if ":" not in stripped:
            raise StackError("auth_yml_invalid_syntax")
        k, v = stripped.split(":", 1)
        key = k.strip()
        val_raw = v.strip()
        if val_raw and ((val_raw[0] == val_raw[-1] == '"') or (val_raw[0] == val_raw[-1] == "'")):
            val: Any = val_raw[1:-1]
        elif val_raw == "":
            val = {}
        else:
            val = val_raw
        if indent == 0:
            if isinstance(val, dict):
                root[key] = val
                current_section = val
            else:
                root[key] = val
                current_section = None
        else:
            if current_section is None:
                raise StackError("auth_yml_unexpected_nested_key")
            current_section[key] = val
    return root


def parse_and_verify_redeemed_auth_yml(
    auth_text: str,
    *,
    expected_backend_url: str,
    expected_env_name: str | None = None,
) -> tuple[list[str], str | None]:
    """Structurally verify `ClientAgentConfigStoreImpl.kt:416-433` `auth.yml` (closes P1-09).

    Requires BOTH top-level `client_token` AND distinct nested `daemon.token` + `daemon.environment_id`.
    Returns `(errors, daemon_environment_id)`.
    """
    if not auth_text.strip():
        return ["auth_yml_empty"], None
    try:
        doc = _parse_simple_auth_yaml(auth_text)
    except StackError as exc:
        return [str(exc)], None

    errors: list[str] = []
    backend_url = doc.get("backend_url")
    if not isinstance(backend_url, str) or backend_url.strip().rstrip("/") != expected_backend_url.rstrip("/"):
        errors.append("auth_yml_backend_url_mismatch")

    client_token = doc.get("client_token")
    if not isinstance(client_token, str) or not client_token.strip():
        errors.append("auth_yml_missing_client_token")

    daemon_sec = doc.get("daemon")
    env_id: str | None = None
    if not isinstance(daemon_sec, Mapping):
        errors.append("auth_yml_missing_daemon_section")
    else:
        daemon_token = daemon_sec.get("token")
        if not isinstance(daemon_token, str) or not daemon_token.strip():
            errors.append("auth_yml_missing_daemon_token")
        elif isinstance(client_token, str) and client_token.strip() == daemon_token.strip():
            errors.append("auth_yml_client_and_daemon_tokens_must_be_distinct")

        raw_env_id = daemon_sec.get("environment_id")
        if not isinstance(raw_env_id, str) or not raw_env_id.strip():
            errors.append("auth_yml_missing_daemon_environment_id")
        else:
            env_id = raw_env_id.strip()

        if expected_env_name is not None:
            disp = daemon_sec.get("display_name")
            if not isinstance(disp, str) or disp.strip() != expected_env_name:
                errors.append("auth_yml_daemon_display_name_mismatch")
    return errors, env_id


def verify_redeemed_auth_yml(
    auth_text: str,
    *,
    expected_backend_url: str,
    expected_env_name: str | None = None,
) -> list[str]:
    errs, _env_id = parse_and_verify_redeemed_auth_yml(
        auth_text,
        expected_backend_url=expected_backend_url,
        expected_env_name=expected_env_name,
    )
    return errs


def parse_environment_list_entry(payload: Mapping[str, Any], env_name: str) -> tuple[str, str | None] | None:
    """Parse real `CliOutputProjectionsImpl.kt:118-142` returning `(status, environment_id)` for `env_name`."""
    res = payload.get("result") if isinstance(payload.get("result"), Mapping) else payload
    items = res.get("items") if isinstance(res, Mapping) else None
    if not isinstance(items, list):
        raise StackError("environment_list_missing_items")
    matched: list[tuple[str, str | None]] = []
    for row in items:
        if not isinstance(row, Mapping):
            continue
        if row.get("env_name") == env_name:
            st = row.get("status")
            if st not in ("online", "offline", "revoked"):
                raise StackError("environment_list_invalid_status")
            eid = row.get("environment_id") or row.get("env_id") or row.get("id")
            matched.append((st, str(eid).strip() if isinstance(eid, str) and eid.strip() else None))
    if len(matched) > 1:
        raise StackError("environment_list_ambiguous_name")
    return matched[0] if matched else None


def parse_environment_list_status(payload: Mapping[str, Any], env_name: str) -> str | None:
    entry = parse_environment_list_entry(payload, env_name)
    return entry[0] if entry is not None else None


def parse_script_spawn_ref(
    payload: Mapping[str, Any],
    *,
    expected_env_id: str | None = None,
    expected_env_name: str | None = None,
) -> str:
    """Parse real `EnvironmentTerminalSummary` (`ref`, `environmentId`, `environmentName`, closes P1-09)."""
    res = payload.get("result") if isinstance(payload.get("result"), Mapping) else payload
    if not isinstance(res, Mapping):
        raise StackError("script_spawn_not_object")
    ref = res.get("ref")
    if not isinstance(ref, str) or not ref.strip():
        raise StackError("script_spawn_missing_ref")
    if expected_env_id is not None:
        obs_eid = res.get("environmentId")
        if not isinstance(obs_eid, str) or obs_eid.strip() != expected_env_id:
            raise StackError("script_spawn_env_id_mismatch")
    if expected_env_name is not None:
        obs_ename = res.get("environmentName")
        if not isinstance(obs_ename, str) or obs_ename.strip() != expected_env_name:
            raise StackError("script_spawn_env_name_mismatch")
    return ref.strip()


def parse_script_details_lifecycle(
    payload: Mapping[str, Any],
    *,
    expected_ref: str | None = None,
    expected_env_name: str | None = None,
    expected_env_id: str | None = None,
) -> tuple[str, int | None]:
    """Parse real `EnvironmentTerminalDetails` (`ref`, `environmentId`, `environmentName`, `lifecycle`, closes P1-09)."""
    res = payload.get("result") if isinstance(payload.get("result"), Mapping) else payload
    if not isinstance(res, Mapping):
        raise StackError("script_details_not_object")
    if expected_ref is not None and res.get("ref") != expected_ref:
        raise StackError("script_details_ref_mismatch")
    if expected_env_name is not None and res.get("environmentName") != expected_env_name:
        raise StackError("script_details_env_mismatch")
    if expected_env_id is not None:
        obs_eid = res.get("environmentId")
        if not isinstance(obs_eid, str) or obs_eid.strip() != expected_env_id:
            raise StackError("script_details_env_id_mismatch")
    lc = res.get("lifecycle")
    if not isinstance(lc, Mapping):
        raise StackError("script_details_missing_lifecycle")
    lc_type = lc.get("type")
    if lc_type == "running":
        return "running", None
    if lc_type == "killed":
        return "killed", None
    if lc_type == "exited":
        ec = lc.get("exitCode")
        if isinstance(ec, bool) or not isinstance(ec, int):
            raise StackError("script_details_exited_missing_exit_code")
        return "exited", ec
    raise StackError("script_details_unknown_lifecycle_type")


def verify_agent_sql_schema(
    payload: Mapping[str, Any],
    *,
    expected_query_model_version: int = AGENT_SQL_QUERY_MODEL_VERSION,
) -> list[str]:
    """Verify real `AgentSqlSchemaResult` (`query_model_version`, `engine`, `relations`, closes P1-10)."""
    res = payload.get("result") if isinstance(payload.get("result"), Mapping) else payload
    if not isinstance(res, Mapping):
        return ["agent_sql_schema_not_object"]
    errors: list[str] = []
    if res.get("engine") != "postgresql":
        errors.append("agent_sql_schema_engine_not_postgresql")
    qmv = res.get("query_model_version")
    if isinstance(qmv, bool) or not isinstance(qmv, int) or qmv != expected_query_model_version:
        errors.append("agent_sql_schema_query_model_version_mismatch")
    rels = res.get("relations")
    if not isinstance(rels, list) or not rels:
        errors.append("agent_sql_schema_relations_empty")
    else:
        names = {r.get("name") for r in rels if isinstance(r, Mapping)}
        for req_rel in ("agents", "agent_commits"):
            if req_rel not in names:
                errors.append(f"agent_sql_schema_missing_relation:{req_rel}")
    return errors


def _extract_sql_cell_str(cell: Any) -> str:
    if isinstance(cell, Mapping):
        if "value" in cell:
            return str(cell["value"])
        if "base64" in cell:
            return str(cell["base64"])
    return "" if cell is None else str(cell)


def verify_agent_sql_tenant_isolation(
    t1_payload: Mapping[str, Any],
    t2_payload: Mapping[str, Any],
    *,
    t1_marker: str,
    t2_marker: str,
    expected_query_model_version: int = AGENT_SQL_QUERY_MODEL_VERSION,
) -> list[str]:
    """Verify real `AgentSqlQueryResult` dual-tenant visibility & isolation (closes P1-10)."""
    errors: list[str] = []
    for label, payload, own_marker, foreign_marker in (
        ("tenant1", t1_payload, t1_marker, t2_marker),
        ("tenant2", t2_payload, t2_marker, t1_marker),
    ):
        res = payload.get("result") if isinstance(payload.get("result"), Mapping) else payload
        if not isinstance(res, Mapping):
            errors.append(f"{label}_query_not_object")
            continue
        if res.get("error") is not None:
            errors.append(f"{label}_query_returned_error")
            continue
        if res.get("truncated") is not False:
            errors.append(f"{label}_query_truncated_or_missing")
            continue
        qmv = res.get("query_model_version")
        if isinstance(qmv, bool) or not isinstance(qmv, int) or qmv != expected_query_model_version:
            errors.append(f"{label}_query_model_version_mismatch")
        cols = res.get("columns")
        rows = res.get("rows")
        if not isinstance(cols, list) or not isinstance(rows, list) or not rows:
            errors.append(f"{label}_query_empty_rows")
            continue
        all_cells = [_extract_sql_cell_str(cell) for row in rows if isinstance(row, list) for cell in row]
        if not any(own_marker in c for c in all_cells):
            errors.append(f"{label}_cannot_see_own_nonempty_marker")
        if any(foreign_marker in c for c in all_cells):
            errors.append(f"{label}_observed_foreign_tenant_marker")
    return errors


# Strict allowlist of real public Kodex CLI / BusinessErrorCode probe failure classes
# (`CloudRequestValidation.kt:112-118`, `CliResourcesBusinessLeaves.kt:142-177, 623-682`).
# Excludes `deadline_exceeded`, `not_sent`, `unconfirmed`, `cancelled`, `internal`, etc.
ACP_ALLOWED_PROBE_FAILURE_CODES: frozenset[str] = frozenset(
    {
        "unavailable",
        "provider_failed",
        "acp_probe_failed",
    }
)

_ACP_FORBIDDEN_TRANSPORT_OR_CANCEL_MARKERS: tuple[str, ...] = (
    "environment is offline",
    "was not found",
    "connection was interrupted",
    "could not be sent",
    "outcome is unknown",
    "disconnected during probe",
    "probe timed out",
    "timed out",
    "cancelled",
    "canceled",
)


def verify_acp_probe_bounded_failure(
    *,
    rc: int,
    stdout: str,
    stderr: str,
    expected_client_id: str,
    elapsed_seconds: float,
    max_seconds: float = 15.0,
    expected_stderr_sentinel: str | None = None,
    expected_exit_code: int | None = None,
) -> list[str]:
    """Verify real bounded ACP client failure, rejecting `outcome=unknown`, cancels, disconnects & bare EOF (P1-10)."""
    errors: list[str] = []
    if rc == 0:
        return ["acp_probe_unexpectedly_succeeded"]
    if elapsed_seconds > max_seconds:
        errors.append("acp_probe_exceeded_time_bound")
    parsed: dict[str, Any] | None = None
    for candidate in (stdout.strip(), stderr.strip()):
        if candidate.startswith("{"):
            try:
                obj = json.loads(candidate)
                if isinstance(obj, dict):
                    parsed = obj
                    break
            except json.JSONDecodeError:
                pass
    if parsed is None:
        errors.append("acp_probe_missing_structured_failure_json")
        return errors
    if parsed.get("ok") is not False:
        errors.append("acp_probe_expected_ok_false")
    err_obj = parsed.get("error") if isinstance(parsed.get("error"), Mapping) else parsed

    # P1-10: MUST prove definite failure `outcome == "failed"` (reject missing, `unknown`, `cancelled`, `rejected`).
    outcome = str(err_obj.get("outcome") or parsed.get("outcome") or "").strip().lower()
    if outcome != "failed":
        errors.append("acp_probe_outcome_not_failed")

    code = str(err_obj.get("code") or "").strip().lower()
    if not code:
        errors.append("acp_probe_missing_error_code")
    elif code not in ACP_ALLOWED_PROBE_FAILURE_CODES:
        errors.append("acp_probe_wrong_failure_class")

    phase = str(err_obj.get("phase") or parsed.get("phase") or "").strip().lower()
    if phase != "probe":
        errors.append("acp_probe_wrong_phase")

    # Require explicit structured client_id match from `details` (`type=="acp_probe"`, `data.client_id`, `data.saved`).
    details_raw = err_obj.get("details") if err_obj.get("details") is not None else parsed.get("details")
    observed_client_ids: list[str] = []
    observed_detail_exit_code: int | None = None
    if isinstance(err_obj.get("client_id"), str) and err_obj["client_id"].strip():
        observed_client_ids.append(err_obj["client_id"].strip())
    if isinstance(details_raw, list):
        for item in details_raw:
            if isinstance(item, Mapping) and item.get("type") == "acp_probe":
                data = item.get("data")
                if isinstance(data, Mapping):
                    cid_val = data.get("client_id")
                    if isinstance(cid_val, str) and cid_val.strip():
                        observed_client_ids.append(cid_val.strip())
                    if "saved" in data and data.get("saved") is not True:
                        errors.append("acp_probe_client_not_saved")
                    det_ec = data.get("exit_code")
                    if isinstance(det_ec, int) and not isinstance(det_ec, bool):
                        observed_detail_exit_code = det_ec
    if not observed_client_ids:
        errors.append("acp_probe_missing_structured_client_id")
    elif any(cid != expected_client_id for cid in observed_client_ids):
        errors.append("acp_probe_client_id_mismatch")

    # Reject transport/disconnect/cancel/timeout/offline errors; NEVER accept bare `"EOF"` keyword as exit proof!
    msg = str(err_obj.get("message") or "").strip()
    msg_lower = msg.lower()
    if any(bad in msg_lower for bad in _ACP_FORBIDDEN_TRANSPORT_OR_CANCEL_MARKERS):
        errors.append("acp_probe_transport_cancel_or_offline_failure")

    raw_exit = err_obj.get("exit_code") if "exit_code" in err_obj else observed_detail_exit_code
    has_structured_exit = isinstance(raw_exit, int) and not isinstance(raw_exit, bool) and raw_exit != 0
    if has_structured_exit and expected_exit_code is not None and raw_exit != expected_exit_code:
        errors.append("acp_probe_exit_code_mismatch")

    if expected_stderr_sentinel is not None:
        if not expected_stderr_sentinel or expected_stderr_sentinel not in msg:
            errors.append("acp_probe_missing_stderr_sentinel")
    else:
        if not has_structured_exit:
            errors.append("acp_probe_missing_structured_exit_proof")
    return errors


def parse_launcher_status(stdout: str) -> dict[str, str]:
    parsed: dict[str, str] = {}
    lines = [line.strip() for line in stdout.splitlines() if line.strip()]
    if lines:
        parsed["_header"] = lines[0]
    for line in lines[1:]:
        if ":" not in line:
            continue
        k, v = line.split(":", 1)
        parsed[k.strip()] = v.strip()
    return parsed


def verify_launcher_status(
    parsed: Mapping[str, str],
    *,
    expected_origin: str,
    expected_install_dir: Path,
    expected_version: str,
    expected_protocol: str,
    expected_sha256: str,
) -> list[str]:
    errors: list[str] = []
    expected_entry = str(expected_install_dir / "kodex")
    expected_release_origin = f"{expected_origin.rstrip('/')} (allow_insecure_loopback=true)"

    if parsed.get("install_dir") != str(expected_install_dir):
        errors.append("launcher_install_dir_mismatch")
    if parsed.get("entry") != expected_entry:
        errors.append("launcher_entry_mismatch")
    if parsed.get("eligibility") != "ready (custom)":
        errors.append("launcher_eligibility_not_ready_custom")

    entry_status = parsed.get("entry_status", "")
    if not (
        entry_status.startswith("regular (")
        and f"sha256={expected_sha256}" in entry_status
        and "executable=true" in entry_status
        and "owner_verified=true" in entry_status
    ):
        errors.append("launcher_entry_status_invalid")

    receipt = parsed.get("receipt", "")
    if not (receipt.startswith("valid (schema=2,") and "phase=committed)" in receipt):
        errors.append("launcher_receipt_not_v2_committed")

    if parsed.get("volume_domain") != "linux_ext4_uuid":
        errors.append("launcher_volume_domain_not_linux_ext4_uuid")
    if parsed.get("volume_evidence") != "ext4_uuid_verified":
        errors.append("launcher_volume_evidence_unverified")

    if parsed.get("installation_kind") != "custom_self_hosted":
        errors.append("launcher_installation_kind_mismatch")
    if parsed.get("release_origin") != expected_release_origin:
        errors.append("launcher_release_origin_mismatch")
    if parsed.get("installed_version") != expected_version:
        errors.append("launcher_installed_version_mismatch")
    if parsed.get("installed_protocol") != expected_protocol:
        errors.append("launcher_installed_protocol_mismatch")
    if parsed.get("installed_sha256") != expected_sha256:
        errors.append("launcher_installed_sha256_mismatch")
    if parsed.get("running_version") != expected_version:
        errors.append("launcher_running_version_mismatch")

    running_image = parsed.get("running_image", "")
    if not running_image.startswith(f"linux_proc_self_exe (sha256={expected_sha256},"):
        errors.append("launcher_running_image_mismatch")
    if parsed.get("running_matches_installed") != "true":
        errors.append("launcher_running_not_matching_installed")
    if parsed.get("reconciliation_required") != "false":
        errors.append("launcher_reconciliation_required")
    if parsed.get("rescue_required") != "false":
        errors.append("launcher_rescue_required")
    return errors


def parse_cli_json_output(stdout: str, label: str) -> dict[str, Any]:
    raw = stdout.strip()
    if not raw:
        raise StackError(f"cli_empty_stdout:{label}")
    try:
        parsed = json.loads(raw)
    except json.JSONDecodeError as exc:
        raise StackError(f"cli_non_json_stdout:{label}") from exc
    if not isinstance(parsed, dict):
        raise StackError(f"cli_stdout_not_object:{label}")
    if "ok" in parsed and parsed.get("ok") is not True:
        raise StackError(f"cli_envelope_not_ok:{label}")
    return parsed


# ---------------------------------------------------------------------------
# Background Pipe Drainer (closes P1-04 PIPE deadlock & blocking readline)
# ---------------------------------------------------------------------------


class _BackgroundPipeDrainer:
    """Continuously drains a child's stdout PIPE in a daemon thread to prevent buffer stalls."""

    def __init__(self, stream: Any, *, on_line: Callable[[str], None] | None = None) -> None:
        self._stream = stream
        self._on_line = on_line
        self._done = threading.Event()
        self._thread = threading.Thread(target=self._drain, name="kodex-smoke-pipe-drain", daemon=True)
        self._thread.start()

    def _drain(self) -> None:
        try:
            while True:
                line_b = self._stream.readline()
                if not line_b:
                    break
                if self._on_line is not None:
                    self._on_line(line_b.decode("utf-8", errors="replace"))
        except Exception:
            pass
        finally:
            self._done.set()

    def join(self, timeout_seconds: float = 2.0) -> None:
        self._thread.join(timeout=timeout_seconds)


# ---------------------------------------------------------------------------
# Live PostgresHarness, RedisHarness, BackendProcess, U2, and 1C
# ---------------------------------------------------------------------------


class PostgresHarness:
    """Dedicated PG17 schema manager using pinned `psql -X -qAt -v ON_ERROR_STOP=1`."""

    def __init__(
        self,
        spec: PostgresConfigSpec,
        *,
        psql_path: Path,
        base_env: Mapping[str, str],
        cwd: Path,
        supervisor: ProcessSupervisor,
    ) -> None:
        self.spec = spec
        self.psql_path = psql_path
        self.base_env = dict(base_env)
        self.cwd = cwd
        self.supervisor = supervisor
        self.maint_password = read_secret_file(spec.maint_password_file)
        self.app_password = read_secret_file(spec.app_password_file)
        self.ro_password = read_secret_file(spec.ro_password_file)

    @property
    def endpoint_label(self) -> str:
        return f"pg://{self.spec.host}:{self.spec.port}/{self.spec.database}"

    @property
    def secrets(self) -> tuple[str, ...]:
        return (self.maint_password, self.app_password, self.ro_password)

    def run_psql(
        self,
        sql: str | None = None,
        *,
        sql_file: Path | None = None,
        role: str = "maint",
        schema: str | None = None,
        psql_vars: Mapping[str, str] | None = None,
        timeout_seconds: float = 30.0,
        deadline_at: float | None = None,
    ) -> str:
        if (sql is None) == (sql_file is None):
            raise ValueError("specify_sql_or_sql_file")
        user, pw = {
            "maint": (self.spec.maint_user, self.maint_password),
            "app": (self.spec.app_user, self.app_password),
            "ro": (self.spec.ro_user, self.ro_password),
        }[role]
        extra_env: dict[str, str] = {"PGPASSWORD": pw, "PGSSLMODE": "disable"}
        if schema:
            extra_env["PGOPTIONS"] = f"-c search_path={schema},pg_catalog"
        env = build_clean_env(
            None,
            home_dir=Path(self.base_env["HOME"]),
            kodex_home=Path(self.base_env["KODEX_HOME"]),
            auth_config=Path(self.base_env["KODEX_AUTH_CONFIG"]),
            xdg_config=Path(self.base_env["XDG_CONFIG_HOME"]),
            xdg_cache=Path(self.base_env["XDG_CACHE_HOME"]),
            xdg_data=Path(self.base_env["XDG_DATA_HOME"]),
            tmp_dir=Path(self.base_env["TMPDIR"]),
            role="psql",
            allow_insecure_loopback=False,
            extra=extra_env,
        )
        argv = [
            str(self.psql_path),
            "-X",
            "-qAt",
            "-v",
            "ON_ERROR_STOP=1",
            "-h",
            self.spec.host,
            "-p",
            str(self.spec.port),
            "-U",
            user,
            "-d",
            self.spec.database,
        ]
        if psql_vars:
            for k, v in sorted(psql_vars.items()):
                argv.extend(["-v", f"{k}={v}"])
        stdin_bytes: bytes | None = None
        if sql_file is not None:
            argv.extend(["-f", str(sql_file)])
        else:
            # P1-05: Never place inline SQL (which may contain synthetic API keys/markers) in process argv!
            argv.extend(["-f", "-"])
            stdin_bytes = (sql or "").encode("utf-8")
        rc, out, _err = self.supervisor.run_bounded(
            argv,
            env=env,
            cwd=self.cwd,
            stdin_bytes=stdin_bytes,
            timeout_seconds=timeout_seconds,
            secrets_to_redact=self.secrets,
            deadline_at=deadline_at,
        )
        if rc != 0:
            raise StackError(f"psql_failed:{role}:rc_{rc}")
        return out.strip()

    def verify_no_other_writers(
        self,
        *,
        timeout_seconds: float = 10.0,
        deadline_at: float | None = None,
    ) -> tuple[bool, str]:
        """Prove primary DB identity and zero other connected sessions or prepared xacts before reclaim (P1-04)."""
        if deadline_at is not None and deadline_at - time.monotonic() <= 0.0:
            return False, "cleanup_deadline_exceeded"
        try:
            raw = self.run_psql(
                """
                SELECT json_build_object(
                    'is_in_recovery', pg_catalog.pg_is_in_recovery(),
                    'system_identifier', (SELECT system_identifier::text FROM pg_catalog.pg_control_system()),
                    'current_database', pg_catalog.current_database(),
                    'db_oid', (SELECT oid::text FROM pg_catalog.pg_database WHERE datname = pg_catalog.current_database()),
                    'other_sessions', (
                        SELECT count(*) FROM pg_catalog.pg_stat_activity
                        WHERE datname = pg_catalog.current_database() AND pid <> pg_catalog.pg_backend_pid()
                    ),
                    'prepared_xacts', (
                        SELECT count(*) FROM pg_catalog.pg_prepared_xacts
                        WHERE database = pg_catalog.current_database()
                    )
                )::text;
                """,
                timeout_seconds=timeout_seconds,
                deadline_at=deadline_at,
            )
            obs = json.loads(raw)
        except DeadlineExceededError:
            return False, "cleanup_deadline_exceeded"
        except Exception:
            return False, "pg_writer_check_failed"
        if (
            obs.get("is_in_recovery") is not False
            or str(obs.get("system_identifier", "")) != self.spec.expected_system_identifier
            or obs.get("current_database") != self.spec.database
            or parse_pg_oid_text(obs.get("db_oid")) != self.spec.expected_db_oid
        ):
            return False, "pg_instance_or_db_identity_mismatch"
        if obs.get("other_sessions") != 0 or obs.get("prepared_xacts") != 0:
            return False, "pg_other_writers_still_connected"
        return True, "writers_verified_stopped"

    def verify_instance_and_roles(self, *, timeout_seconds: float = 20.0) -> None:
        meta_json = self.run_psql(
            f"""
            SELECT json_build_object(
                'server_version_num', current_setting('server_version_num')::int,
                'is_in_recovery', pg_catalog.pg_is_in_recovery(),
                'system_identifier', (SELECT system_identifier::text FROM pg_catalog.pg_control_system()),
                'current_database', pg_catalog.current_database(),
                'db_oid', (SELECT oid::text FROM pg_catalog.pg_database WHERE datname = pg_catalog.current_database()),
                'non_system_schema_count', (
                    SELECT count(*) FROM pg_catalog.pg_namespace
                    WHERE nspname NOT IN ('public', 'information_schema')
                      AND nspname NOT LIKE 'pg\\_%'
                ),
                'public_user_object_count', (
                    (SELECT count(*) FROM pg_catalog.pg_class c
                       JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                      WHERE n.nspname = 'public'
                        AND NOT EXISTS (
                            SELECT 1 FROM pg_catalog.pg_depend d
                            WHERE d.classid = 'pg_catalog.pg_class'::regclass AND d.objid = c.oid AND d.deptype = 'e'
                        ))
                    + (SELECT count(*) FROM pg_catalog.pg_proc p
                         JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
                        WHERE n.nspname = 'public'
                          AND NOT EXISTS (
                              SELECT 1 FROM pg_catalog.pg_depend d
                              WHERE d.classid = 'pg_catalog.pg_proc'::regclass AND d.objid = p.oid AND d.deptype = 'e'
                          ))
                    + (SELECT count(*) FROM pg_catalog.pg_type t
                         JOIN pg_catalog.pg_namespace n ON n.oid = t.typnamespace
                        WHERE n.nspname = 'public'
                          AND NOT EXISTS (
                              SELECT 1 FROM pg_catalog.pg_depend d
                              WHERE d.classid = 'pg_catalog.pg_type'::regclass AND d.objid = t.oid AND d.deptype = 'e'
                          ))
                ),
                'other_sessions', (
                    SELECT count(*) FROM pg_catalog.pg_stat_activity
                    WHERE datname = pg_catalog.current_database() AND pid <> pg_catalog.pg_backend_pid()
                ),
                'prepared_xacts', (
                    SELECT count(*) FROM pg_catalog.pg_prepared_xacts
                    WHERE database = pg_catalog.current_database()
                ),
                'maint_role', (
                    SELECT json_build_object(
                        'rolname', r.rolname,
                        'rolsuper', r.rolsuper,
                        'rolbypassrls', r.rolbypassrls,
                        'has_db_create', pg_catalog.has_database_privilege(r.rolname, pg_catalog.current_database(), 'CREATE')
                    ) FROM pg_catalog.pg_roles r WHERE r.rolname = '{self.spec.maint_user}'
                ),
                'app_role', (
                    SELECT json_build_object(
                        'rolname', r.rolname,
                        'rolsuper', r.rolsuper,
                        'rolbypassrls', r.rolbypassrls,
                        'has_db_create', pg_catalog.has_database_privilege(r.rolname, pg_catalog.current_database(), 'CREATE')
                    ) FROM pg_catalog.pg_roles r WHERE r.rolname = '{self.spec.app_user}'
                ),
                'ro_role', (
                    SELECT json_build_object(
                        'rolname', r.rolname,
                        'rolcanlogin', r.rolcanlogin,
                        'rolsuper', r.rolsuper,
                        'rolcreaterole', r.rolcreaterole,
                        'rolcreatedb', r.rolcreatedb,
                        'rolreplication', r.rolreplication,
                        'rolbypassrls', r.rolbypassrls,
                        'member_count', (SELECT count(*) FROM pg_catalog.pg_auth_members m WHERE m.member = r.oid),
                        'default_transaction_read_only', (
                            SELECT split_part(cfg, '=', 2)
                            FROM unnest(coalesce(r.rolconfig, ARRAY[]::text[])) cfg
                            WHERE cfg LIKE 'default_transaction_read_only=%'
                            LIMIT 1
                        ),
                        'has_db_create', pg_catalog.has_database_privilege(r.rolname, pg_catalog.current_database(), 'CREATE'),
                        'has_schema_create', pg_catalog.has_schema_privilege(r.rolname, 'public', 'CREATE')
                    ) FROM pg_catalog.pg_roles r WHERE r.rolname = 'kodex_sql_ro'
                )
            )::text;
            """,
            timeout_seconds=timeout_seconds,
        )
        meta = json.loads(meta_json)
        errors = verify_pg_preflight_snapshot(
            meta,
            expected_system_identifier=self.spec.expected_system_identifier,
            expected_db_oid=self.spec.expected_db_oid,
            expected_database=self.spec.database,
            expected_maint_user=self.spec.maint_user,
            expected_app_user=self.spec.app_user,
        )
        if errors:
            raise StackError(f"pg_preflight_failed:{errors[0]}")

    def create_isolated_schema(
        self,
        ledger: RunLedger,
        store: LedgerStore,
        *,
        host_id: str,
        schema_name: str | None = None,
        entry_id: str = "pg_primary_schema",
        kind: str = "pg_schema",
        timeout_seconds: float = 20.0,
    ) -> tuple[str, int]:
        sname = schema_name or schema_name_for_run(ledger.run_id)
        marker = schema_ownership_marker(ledger.run_id, host_id)
        store.record_intent(
            ledger,
            entry_id=entry_id,
            kind=kind,
            target_endpoint=self.endpoint_label,
            name=sname,
            intent=f"create_isolated_pg_schema:{sname}",
            ownership_marker=marker,
            extra_identity={
                "system_identifier": self.spec.expected_system_identifier,
                "db_oid": str(self.spec.expected_db_oid),
                "owner": self.spec.maint_user,
            },
        )
        oid_raw = self.run_psql(
            f"""
            BEGIN;
            CREATE SCHEMA "{sname}" AUTHORIZATION "{self.spec.maint_user}";
            COMMENT ON SCHEMA "{sname}" IS '{marker}';
            SELECT oid::text FROM pg_catalog.pg_namespace WHERE nspname = '{sname}';
            COMMIT;
            """,
            timeout_seconds=timeout_seconds,
        )
        oid = int(oid_raw.splitlines()[-1].strip())
        store.record_acquired(ledger, entry_id, oid_or_uid=str(oid))
        return sname, oid

    def drop_verified_schema(
        self,
        ledger: RunLedger,
        entry_id: str,
        *,
        timeout_seconds: float = 30.0,
        deadline_at: float | None = None,
        allow_b_aux_schemas: bool = False,
        approved_b_aux_schemas: Sequence[str] | None = None,
    ) -> tuple[bool, str]:
        """Single-tx locked derived-identity+recursive-closure DROP under ONE hard deadline (P1-04/P1-06)."""
        abs_deadline = deadline_at if deadline_at is not None else (time.monotonic() + timeout_seconds)
        rem = abs_deadline - time.monotonic()
        if rem <= 0.0:
            return False, "cleanup_deadline_exceeded"

        entry = ledger.get_resource(entry_id)
        ok_auth, auth_reason, derived = verify_pg_drop_authority(
            entry,
            ledger_run_id=ledger.run_id,
            ledger_host_id=ledger.host_id,
            expected_endpoint=self.endpoint_label,
            expected_system_identifier=self.spec.expected_system_identifier,
            expected_db_oid=self.spec.expected_db_oid,
            expected_maint_user=self.spec.maint_user,
            allow_b_aux_schemas=allow_b_aux_schemas,
            approved_b_aux_schemas=approved_b_aux_schemas,
            expected_b_view_owner_role=self.spec.b_view_owner_role,
        )
        if not ok_auth:
            return False, auth_reason

        drop_sql = build_locked_schema_drop_sql(
            expected_system_identifier=derived["system_identifier"],
            expected_database=self.spec.database,
            expected_db_oid=derived["db_oid"],
            schema_name=derived["schema_name"],
            expected_schema_oid=derived["schema_oid"],
            expected_owner=derived["owner"],
            expected_marker=derived["marker"],
        )
        rem = abs_deadline - time.monotonic()
        if rem <= 0.0:
            return False, "cleanup_deadline_exceeded"
        try:
            self.run_psql(drop_sql, timeout_seconds=min(30.0, rem), deadline_at=abs_deadline)
        except DeadlineExceededError:
            return False, "cleanup_deadline_exceeded"
        except StackError:
            return False, "locked_schema_drop_refused"

        # Recompute remaining time from the SAME absolute deadline (never reuse full timeout_seconds, P1-04).
        rem_post = abs_deadline - time.monotonic()
        if rem_post <= 0.0:
            return False, "cleanup_deadline_exceeded"

        # Independent verification confirming exact primary DB identity AND schema absence.
        try:
            verify_json = self.run_psql(
                f"""
                SELECT json_build_object(
                    'is_in_recovery', pg_catalog.pg_is_in_recovery(),
                    'system_identifier', (SELECT system_identifier::text FROM pg_catalog.pg_control_system()),
                    'current_database', pg_catalog.current_database(),
                    'db_oid', (SELECT oid::text FROM pg_catalog.pg_database WHERE datname = pg_catalog.current_database()),
                    'still_exists', EXISTS(SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = '{derived["schema_name"]}')
                )::text;
                """,
                timeout_seconds=min(15.0, rem_post),
                deadline_at=abs_deadline,
            )
        except DeadlineExceededError:
            return False, "cleanup_deadline_exceeded"
        if abs_deadline - time.monotonic() <= 0.0:
            return False, "cleanup_deadline_exceeded"
        ver = json.loads(verify_json)
        if (
            ver.get("is_in_recovery") is not False
            or str(ver.get("system_identifier")) != derived["system_identifier"]
            or ver.get("current_database") != self.spec.database
            or parse_pg_oid_text(ver.get("db_oid")) != derived["db_oid"]
        ):
            return False, "post_drop_db_identity_drift"
        if parse_pg_bool(ver.get("still_exists")):
            return False, "schema_still_exists_after_drop"
        return True, "dropped_and_verified"


class RedisHarness:
    """Dedicated empty Redis instance manager with raw-byte SCAN, single connection, and derived families (P1-07)."""

    def __init__(self, spec: RedisConfigSpec) -> None:
        self.spec = spec
        self.password = read_secret_file(spec.password_file) if spec.password_file else None
        self._client: Any = None

    @property
    def secrets(self) -> tuple[str, ...]:
        return (self.password,) if self.password else ()

    def _connect(self, *, socket_timeout: float = 5.0) -> Any:
        if self._client is not None:
            return self._client
        try:
            import redis
        except ImportError as exc:
            raise StackError("redis_py_missing") from exc
        req_to = float(socket_timeout)
        if req_to < MIN_REDIS_EXEC_BUDGET_SECONDS:
            raise DeadlineExceededError("cleanup_deadline_exceeded")
        sock_to = min(MAX_REDIS_SOCKET_TIMEOUT_SECONDS, req_to)
        kwargs: dict[str, Any] = {
            "decode_responses": False,
            "socket_timeout": sock_to,
            "socket_connect_timeout": sock_to,
            "retry_on_timeout": False,
            "single_connection_client": True,
            "username": self.spec.acl_user,
        }
        if self.password:
            kwargs["password"] = self.password
        self._client = redis.Redis.from_url(self.spec.uri, **kwargs)
        return self._client

    @staticmethod
    def _apply_socket_timeout(client: Any, abs_deadline: float) -> float:
        """Strictly bound live Redis socket timeout to remaining cleanup budget without EVER inflating below floor (closes P1-04).

        - If remaining time `< MIN_REDIS_EXEC_BUDGET_SECONDS`, fail closed immediately (`DeadlineExceededError`).
        - If applying `settimeout()` / connection timeout fails or no timeout hook exists, fail closed (`StackError`).
        """
        rem = abs_deadline - time.monotonic()
        if rem < MIN_REDIS_EXEC_BUDGET_SECONDS:
            raise DeadlineExceededError("cleanup_deadline_exceeded")
        sock_to = min(MAX_REDIS_SOCKET_TIMEOUT_SECONDS, rem)
        applied_real_timeout = False

        setter = getattr(client, "set_socket_timeout", None)
        if callable(setter):
            try:
                setter(sock_to)
            except Exception as exc:
                raise StackError("redis_socket_timeout_failed") from exc
            applied_real_timeout = True

        pool = getattr(client, "connection_pool", None)
        pool_updated = False
        if pool is not None:
            ckw = getattr(pool, "connection_kwargs", None)
            if isinstance(ckw, dict):
                ckw["socket_timeout"] = sock_to
                ckw["socket_connect_timeout"] = sock_to
                pool_updated = True

        conn = getattr(client, "connection", None)
        if conn is not None:
            try:
                if hasattr(conn, "socket_timeout"):
                    conn.socket_timeout = sock_to
                if hasattr(conn, "socket_connect_timeout"):
                    conn.socket_connect_timeout = sock_to
            except Exception as exc:
                raise StackError("redis_socket_timeout_failed") from exc
            raw_sock = getattr(conn, "_sock", None)
            if raw_sock is not None:
                if not hasattr(raw_sock, "settimeout"):
                    raise StackError("redis_socket_timeout_failed")
                try:
                    raw_sock.settimeout(sock_to)
                except Exception as exc:
                    raise StackError("redis_socket_timeout_failed") from exc
                applied_real_timeout = True
            elif pool_updated and hasattr(conn, "socket_timeout") and hasattr(conn, "socket_connect_timeout"):
                # Unconnected single-connection redis-py client whose impending connect() reads these exact attributes.
                applied_real_timeout = True

        if not applied_real_timeout:
            raise StackError("redis_socket_timeout_failed")
        return rem

    def close(self) -> None:
        if self._client is not None:
            try:
                self._client.close()
            finally:
                self._client = None

    @staticmethod
    def _decode_str(val: Any) -> str:
        return val.decode("utf-8", errors="replace") if isinstance(val, (bytes, bytearray)) else str(val)

    def _read_identity(self, client: Any, *, abs_deadline: float | None = None) -> tuple[str, str]:
        if abs_deadline is not None:
            self._apply_socket_timeout(client, abs_deadline)
        info_srv = client.info("server")
        run_id = self._decode_str(info_srv.get("run_id") or info_srv.get(b"run_id") or "")
        if abs_deadline is not None:
            self._apply_socket_timeout(client, abs_deadline)
        who = self._decode_str(client.execute_command("ACL", "WHOAMI"))
        return run_id, who

    @staticmethod
    def _count_all_keyspace_keys(client: Any) -> int:
        ks = client.info("keyspace")
        total = 0
        for db_info in ks.values():
            if isinstance(db_info, Mapping):
                total += int(db_info.get("keys", db_info.get(b"keys", 0)))
        return total

    def verify_and_register(self, ledger: RunLedger, store: LedgerStore) -> tuple[bytes, ...]:
        client = self._connect()
        run_id, who = self._read_identity(client)
        repl = client.info("replication")
        role = self._decode_str(repl.get("role") or repl.get(b"role") or "")
        clients_info = client.info("clients")
        conn_clients = int(clients_info.get("connected_clients", clients_info.get(b"connected_clients", -1)))
        ps_channels = len(client.execute_command("PUBSUB", "CHANNELS") or [])
        ps_numpat = int(client.execute_command("PUBSUB", "NUMPAT") or 0)
        all_keys = self._count_all_keyspace_keys(client)
        dbsize = int(client.dbsize())

        errs = verify_redis_preflight_snapshot(
            observed_run_id=run_id,
            expected_run_id=self.spec.expected_run_id,
            observed_role=role,
            observed_acl_user=who,
            expected_acl_user=self.spec.acl_user,
            connected_clients=conn_clients,
            pubsub_channels=ps_channels,
            pubsub_numpat=ps_numpat,
            keyspace_total_keys_all_dbs=all_keys,
            current_dbsize=dbsize,
        )
        if errs:
            raise StackError(f"redis_preflight_failed:{errs[0]}")

        families = expected_redis_families(ledger.run_id)
        marker = f"kodex-e2e40:redis:{ledger.run_id}"
        store.record_intent(
            ledger,
            entry_id="redis_owned_families",
            kind="redis_family",
            target_endpoint=self.spec.uri,
            name=",".join(f.decode("ascii") for f in families),
            intent="exclusive_redis_key_families",
            ownership_marker=marker,
            extra_identity={"run_id": run_id, "acl_user": who},
        )
        store.record_acquired(ledger, "redis_owned_families", oid_or_uid=run_id)
        return families

    def cleanup_and_verify_empty(
        self,
        ledger: RunLedger,
        *,
        entry_id: str = "redis_owned_families",
        ttl_wait_seconds: float = 35.0,
        deadline_at: float | None = None,
    ) -> tuple[bool, str]:
        abs_deadline = deadline_at if deadline_at is not None else (time.monotonic() + max(0.0, ttl_wait_seconds))
        rem0 = abs_deadline - time.monotonic()
        if rem0 < MIN_REDIS_EXEC_BUDGET_SECONDS:
            return False, "cleanup_deadline_exceeded"

        entry = ledger.get_resource(entry_id)
        try:
            client = self._connect(socket_timeout=min(MAX_REDIS_SOCKET_TIMEOUT_SECONDS, rem0))
            obs_run_id, obs_who = self._read_identity(client, abs_deadline=abs_deadline)
            ok_auth, reason, owned_families = verify_redis_cleanup_authority(
                entry,
                ledger_run_id=ledger.run_id,
                expected_uri=self.spec.uri,
                expected_run_id=self.spec.expected_run_id,
                expected_acl_user=self.spec.acl_user,
                observed_run_id=obs_run_id,
                observed_acl_user=obs_who,
            )
            if not ok_auth:
                return False, reason

            unknown_keys: list[bytes] = []
            shared_keys: list[bytes] = []
            runtime_keys: list[bytes] = []

            cursor = 0
            while True:
                self._apply_socket_timeout(client, abs_deadline)
                cursor, batch = client.scan(cursor=cursor, count=200)
                to_unlink: list[bytes] = []
                for key in batch:
                    raw_key = bytes(key)
                    cls = classify_redis_key(raw_key, owned_families=owned_families)
                    if cls == "owned":
                        to_unlink.append(raw_key)
                    elif cls == "runtime_instance":
                        runtime_keys.append(raw_key)
                    elif cls == "shared_protected":
                        shared_keys.append(raw_key)
                    else:
                        unknown_keys.append(raw_key)
                if to_unlink:
                    # Re-check BOTH run_id AND ACL identity, then enforce real socket timeout & remaining floor RIGHT BEFORE EVERY UNLINK (P1-04/P1-07)!
                    mid_run_id, mid_who = self._read_identity(client, abs_deadline=abs_deadline)
                    if mid_run_id != self.spec.expected_run_id or mid_run_id != obs_run_id or mid_who != self.spec.acl_user:
                        return False, "redis_identity_drifted_mid_cleanup"
                    self._apply_socket_timeout(client, abs_deadline)
                    client.unlink(*to_unlink)
                    if abs_deadline - time.monotonic() <= 0.0:
                        return False, "cleanup_deadline_exceeded"
                if int(cursor) == 0:
                    break

            if shared_keys:
                return False, "protected_shared_redis_keys_present"
            if unknown_keys:
                return False, "unknown_residual_redis_keys"

            # P1-04: Wait for runtime_instance keys strictly under the SAME `abs_deadline` (never inflate past deadline!).
            while runtime_keys and (abs_deadline - time.monotonic()) >= MIN_REDIS_EXEC_BUDGET_SECONDS:
                still_alive: list[bytes] = []
                for k in runtime_keys:
                    self._apply_socket_timeout(client, abs_deadline)
                    if client.exists(k):
                        still_alive.append(k)
                if not still_alive:
                    runtime_keys = []
                    break
                runtime_keys = still_alive
                rem_wait = abs_deadline - time.monotonic()
                if rem_wait < MIN_REDIS_EXEC_BUDGET_SECONDS:
                    break
                time.sleep(min(0.5, rem_wait - MIN_REDIS_EXEC_BUDGET_SECONDS))

            if runtime_keys:
                return False, "runtime_instance_keys_not_expired"

            # Full-instance empty check followed by post-scan identity & exclusive-writer boundary proof (closes P1-07).
            remaining_any: list[bytes] = []
            cursor = 0
            while True:
                self._apply_socket_timeout(client, abs_deadline)
                cursor, batch = client.scan(cursor=cursor, count=200)
                remaining_any.extend(bytes(k) for k in batch)
                if int(cursor) == 0:
                    break
            self._apply_socket_timeout(client, abs_deadline)
            final_dbsize = int(client.dbsize())
            self._apply_socket_timeout(client, abs_deadline)
            final_all_dbs = self._count_all_keyspace_keys(client)

            end_run_id, end_who = self._read_identity(client, abs_deadline=abs_deadline)
            self._apply_socket_timeout(client, abs_deadline)
            repl = client.info("replication")
            end_role = self._decode_str(repl.get("role") or repl.get(b"role") or "")
            self._apply_socket_timeout(client, abs_deadline)
            clients_info = client.info("clients")
            end_clients = int(clients_info.get("connected_clients", clients_info.get(b"connected_clients", -1)))
            self._apply_socket_timeout(client, abs_deadline)
            end_ps_ch = len(client.execute_command("PUBSUB", "CHANNELS") or [])
            self._apply_socket_timeout(client, abs_deadline)
            end_ps_pat = int(client.execute_command("PUBSUB", "NUMPAT") or 0)
            if abs_deadline - time.monotonic() <= 0.0:
                return False, "cleanup_deadline_exceeded"
        except DeadlineExceededError:
            return False, "cleanup_deadline_exceeded"
        except StackError as exc:
            return False, sanitize_error_code(exc, fallback="redis_socket_timeout_failed")

        post_errs = verify_redis_preflight_snapshot(
            observed_run_id=end_run_id,
            expected_run_id=self.spec.expected_run_id,
            observed_role=end_role,
            observed_acl_user=end_who,
            expected_acl_user=self.spec.acl_user,
            connected_clients=end_clients,
            pubsub_channels=end_ps_ch,
            pubsub_numpat=end_ps_pat,
            keyspace_total_keys_all_dbs=final_all_dbs,
            current_dbsize=final_dbsize,
        )
        if post_errs:
            return False, f"redis_post_cleanup_failed:{post_errs[0]}"
        if remaining_any:
            return False, "redis_not_empty_after_cleanup"
        return True, "redis_verified_empty"


class BackendProcess:
    """Real Kodex Cloud JVM backend (`serve --role all --host 127.0.0.1 --port 0 --insecure-http`)."""

    def __init__(
        self,
        *,
        java_path: Path,
        jar_spec: ArtifactSpec,
        pg: PostgresHarness,
        redis_spec: RedisConfigSpec,
        redis_password: str | None,
        schema_name: str,
        run_id: str,
        base_env: Mapping[str, str],
        cwd: Path,
        jvm_home: Path,
        jvm_tmp: Path,
        supervisor: ProcessSupervisor,
    ) -> None:
        self.java_path = java_path
        self.jar_spec = jar_spec
        self.pg = pg
        self.redis_spec = redis_spec
        self.redis_password = redis_password
        self.schema_name = schema_name
        self.run_id = run_id
        self.base_env = dict(base_env)
        self.cwd = cwd
        self.jvm_home = jvm_home
        self.jvm_tmp = jvm_tmp
        self.supervisor = supervisor
        self.proc: subprocess.Popen[bytes] | None = None
        self._drainer: _BackgroundPipeDrainer | None = None
        self.port: int | None = None

    @property
    def base_url(self) -> str:
        if self.port is None:
            raise StackError("backend_port_not_bound")
        return f"http://127.0.0.1:{self.port}"

    def _backend_env(self, *, role: str) -> dict[str, str]:
        extra: dict[str, str] = {
            "KODEX_PG_HOST": self.pg.spec.host,
            "KODEX_PG_PORT": str(self.pg.spec.port),
            "KODEX_PG_DATABASE": self.pg.spec.database,
            "KODEX_PG_SCHEMA": self.schema_name,
            "KODEX_PG_SSL_MODE": "disable",
        }
        if role == "maint":
            extra["KODEX_PG_USER"] = self.pg.spec.maint_user
            extra["KODEX_PG_PASSWORD"] = self.pg.maint_password
            extra["KODEX_PG_RO_USER"] = self.pg.spec.ro_user
        else:
            extra["KODEX_PG_USER"] = self.pg.spec.app_user
            extra["KODEX_PG_PASSWORD"] = self.pg.app_password
            extra["KODEX_PG_RO_USER"] = self.pg.spec.ro_user
            extra["KODEX_PG_RO_PASSWORD"] = self.pg.ro_password
            extra["KODEX_REDIS_URI"] = self.redis_spec.uri
            if self.redis_password:
                extra["KODEX_REDIS_PASSWORD"] = self.redis_password
        return build_clean_env(
            None,
            home_dir=Path(self.base_env["HOME"]),
            kodex_home=Path(self.base_env["KODEX_HOME"]),
            auth_config=Path(self.base_env["KODEX_AUTH_CONFIG"]),
            xdg_config=Path(self.base_env["XDG_CONFIG_HOME"]),
            xdg_cache=Path(self.base_env["XDG_CACHE_HOME"]),
            xdg_data=Path(self.base_env["XDG_DATA_HOME"]),
            tmp_dir=Path(self.base_env["TMPDIR"]),
            role="backend",
            allow_insecure_loopback=False,
            extra=extra,
        )

    def _java_prefix(self) -> list[str]:
        return [
            str(self.java_path),
            f"-Duser.home={self.jvm_home}",
            f"-Djava.io.tmpdir={self.jvm_tmp}",
            "-jar",
            str(self.jar_spec.path),
        ]

    def run_migrate(
        self,
        *,
        verify_only: bool = False,
        pg_pool_max_size: int | None = None,
        timeout_seconds: float = 45.0,
    ) -> None:
        argv = self._java_prefix() + [
            "migrate",
            "--pg-app-role",
            self.pg.spec.app_user,
            "--pg-ro-user",
            self.pg.spec.ro_user,
        ]
        if verify_only:
            argv.append("--verify-only")
        if pg_pool_max_size is not None:
            argv.extend(["--pg-pool-max-size", str(pg_pool_max_size)])
        rc, _out, _err = self.supervisor.run_bounded(
            argv,
            env=self._backend_env(role="maint"),
            cwd=self.cwd,
            timeout_seconds=timeout_seconds,
            secrets_to_redact=self.pg.secrets,
        )
        if rc != 0:
            raise StackError(f"backend_migrate_failed:rc_{rc}")

    def run_user_init(
        self,
        *,
        tenant_name: str,
        username: str,
        display_name: str,
        password: str,
        timeout_seconds: float = 20.0,
    ) -> None:
        argv = self._java_prefix() + [
            "user",
            "init",
            "--tenant-name",
            tenant_name,
            "--username",
            username,
            "--display-name",
            display_name,
            "--password-stdin",
        ]
        rc, _out, _err = self.supervisor.run_bounded(
            argv,
            env=self._backend_env(role="app"),
            cwd=self.cwd,
            stdin_bytes=(password + "\n").encode("utf-8"),
            timeout_seconds=timeout_seconds,
            secrets_to_redact=(*self.pg.secrets, password),
        )
        if rc != 0:
            raise StackError(f"user_init_failed:rc_{rc}")

    def start_serve(self, deadline: MonotonicDeadline) -> int:
        if not self.jar_spec.embedded_cli_jar and self.jar_spec.cli_assets_dir is None:
            raise StackError("dev_jar_missing_cli_assets_dir")
        ns = schema_name_for_run(self.run_id)
        argv = self._java_prefix() + [
            "serve",
            "--role",
            "all",
            "--host",
            "127.0.0.1",
            "--port",
            "0",
            "--insecure-http",
            "--turn-drain-timeout-ms",
            "5000",
            "--turn-key-prefix",
            f"{ns}:turn",
            "--command-admission-namespace",
            ns,
        ]
        if self.jar_spec.cli_assets_dir is not None:
            argv.extend(["--cli-assets-dir", str(self.jar_spec.cli_assets_dir)])

        port_ready = threading.Event()
        bound_port: list[int] = []

        def _on_line(line: str) -> None:
            if not port_ready.is_set():
                m = BOUND_PORT_RE.search(line)
                if m:
                    bound_port.append(int(m.group(1)))
                    port_ready.set()

        self.proc = self.supervisor.register(
            subprocess.Popen(
                argv,
                cwd=str(self.cwd),
                env=self._backend_env(role="app"),
                stdin=subprocess.DEVNULL,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        )
        assert self.proc.stdout is not None
        self._drainer = _BackgroundPipeDrainer(self.proc.stdout, on_line=_on_line)

        while not port_ready.is_set():
            rem = deadline.check_work("backend_start_bind")
            if self.proc.poll() is not None:
                raise StackError(f"backend_exited_before_bind:rc_{self.proc.returncode}")
            port_ready.wait(timeout=min(0.2, rem))

        self.port = bound_port[0]
        self.wait_ready(deadline)
        return self.port

    def wait_ready(self, deadline: MonotonicDeadline) -> dict[str, Any]:
        url = f"{self.base_url}/readyz"
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        while True:
            deadline.check_work("backend_readyz")
            if self.proc is not None and self.proc.poll() is not None:
                raise StackError(f"backend_exited_before_readyz:rc_{self.proc.returncode}")
            try:
                with opener.open(url, timeout=2.0) as resp:
                    if resp.status == 200:
                        body = json.loads(resp.read().decode("utf-8"))
                        if body.get("status") == "ready":
                            errs = parse_readyz_payload(body, expected_version=self.jar_spec.version)
                            if errs:
                                raise StackError(f"readyz_contract_failed:{errs[0]}")
                            return body
            except urllib.error.URLError:
                pass
            time.sleep(0.2)

    def stop_gracefully(self, *, timeout_seconds: float = 10.0) -> None:
        if self.proc is None:
            return
        if self.proc.poll() is None:
            self.proc.terminate()
            try:
                rc = self.proc.wait(timeout=max(0.5, timeout_seconds))
            except subprocess.TimeoutExpired as exc:
                self.supervisor.terminate_all(grace_seconds=2.0)
                raise StackError("backend_drain_timeout") from exc
            if rc not in (0, 143, -15):
                raise StackError(f"backend_unclean_exit:rc_{rc}")
        if self._drainer is not None:
            self._drainer.join(timeout_seconds=2.0)
            self._drainer = None
        self.proc = None


@dataclass
class TenantContext:
    tenant_name: str
    username: str
    password: str
    home_dir: Path
    kodex_home: Path
    auth_config: Path
    env: dict[str, str]


@dataclass
class SharedIdentityHandle:
    backend_url: str
    target_bin_dir: Path
    installed_kodex_bin: Path
    daemon_config_path: Path
    daemon_proc: subprocess.Popen[bytes] | None
    daemon_drainer: _BackgroundPipeDrainer | None
    env_name: str
    work_cwd: Path
    tenant1: TenantContext
    tenant2: TenantContext
    environment_id: str | None = None


def run_kodex_cli(
    kodex_bin: Path,
    args: Sequence[str],
    *,
    env: Mapping[str, str],
    cwd: Path,
    supervisor: ProcessSupervisor,
    stdin_text: str | None = None,
    timeout_seconds: float = 30.0,
    secrets_to_redact: Sequence[str] = (),
    expect_json: bool = True,
) -> tuple[int, str, str, dict[str, Any] | None]:
    argv = [str(kodex_bin), *args]
    rc, out, err = supervisor.run_bounded(
        argv,
        env=env,
        cwd=cwd,
        stdin_bytes=None if stdin_text is None else stdin_text.encode("utf-8"),
        timeout_seconds=timeout_seconds,
        secrets_to_redact=secrets_to_redact,
    )
    parsed = parse_cli_json_output(out, "_".join(args[:2])) if (rc == 0 and expect_json) else None
    return rc, out, err, parsed


def provision_shared_identity(
    *,
    cfg: SmokeConfig,
    backend: BackendProcess,
    ledger: RunLedger,
    store: LedgerStore,
    layout: RunDirectoryLayout,
    supervisor: ProcessSupervisor,
    deadline: MonotonicDeadline,
    tenant1_user: str,
    tenant1_pass: str,
    tenant2_user: str,
    tenant2_pass: str,
) -> SharedIdentityHandle:
    """Execute U2: isolated login -> connect.sh redeem -> `<target-bin>/kodex` -> `launcher status` v2 + ext4."""
    _ = store
    assert cfg.target_native_cli is not None and cfg.sh_tool is not None
    validate_target_bin_path(
        layout.target_bin_dir,
        layout.tmp_dir,
        cfg.private_root,
        expected_uid=cfg.allowed_uid,
        check_fs=True,
    )

    def _mk_tenant(idx: int, tname: str, uname: str, upass: str) -> TenantContext:
        base = layout.run_root / f"tenant{idx}"
        home = base / "home"
        khome = base / "kodex_home"
        xdg_cfg = base / "xdg_config"
        xdg_cache = base / "xdg_cache"
        xdg_data = base / "xdg_data"
        base.mkdir(mode=0o700, exist_ok=True)
        for d in (home, khome, xdg_cfg, xdg_cache, xdg_data):
            d.mkdir(mode=0o700, exist_ok=True)
            os.chmod(d, 0o700)
        auth_cfg = khome / "auth.yml"
        env = build_clean_env(
            None,
            home_dir=home,
            kodex_home=khome,
            auth_config=auth_cfg,
            xdg_config=xdg_cfg,
            xdg_cache=xdg_cache,
            xdg_data=xdg_data,
            tmp_dir=layout.tmp_dir,
            role="cli",
            allow_insecure_loopback=True,
        )
        return TenantContext(tname, uname, upass, home, khome, auth_cfg, env)

    t1 = _mk_tenant(1, f"smoke-t1-{ledger.run_id[:8]}", tenant1_user, tenant1_pass)
    t2 = _mk_tenant(2, f"smoke-t2-{ledger.run_id[:8]}", tenant2_user, tenant2_pass)
    layout.work_cwd.mkdir(mode=0o700, exist_ok=True)
    os.chmod(layout.work_cwd, 0o700)

    for t in (t1, t2):
        rc, _o, _err, _p = run_kodex_cli(
            cfg.target_native_cli.path,
            ["config", "login", "--backend-url", backend.base_url, "--login", t.username, "--stdin"],
            env=t.env,
            cwd=layout.work_cwd,
            supervisor=supervisor,
            stdin_text=t.password + "\n",
            timeout_seconds=min(20.0, deadline.check_work("u2_login")),
            secrets_to_redact=(t.password,),
            expect_json=False,
        )
        if rc != 0:
            raise StackError(f"u2_login_failed:rc_{rc}")

    env_name = f"smoke-env-{ledger.run_id[:8]}"
    rc, _o, _err, conn_json = run_kodex_cli(
        cfg.target_native_cli.path,
        ["environment", "connect", "--scope", "user", "--name", env_name, "--foreground"],
        env=t1.env,
        cwd=layout.work_cwd,
        supervisor=supervisor,
        timeout_seconds=min(20.0, deadline.check_work("u2_env_connect")),
        secrets_to_redact=(t1.password,),
        expect_json=True,
    )
    if rc != 0 or conn_json is None:
        raise StackError(f"u2_env_connect_failed:rc_{rc}")
    result_obj = conn_json.get("result") if isinstance(conn_json.get("result"), Mapping) else conn_json
    unix_cmd = str(result_obj.get("unix_command") or "")
    parsed_cmd = parse_connect_unix_command(
        unix_cmd,
        backend.base_url,
        expected_name=env_name,
        expected_scope=None,
        require_foreground=True,
    )

    class _NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, req: Any, fp: Any, code: int, msg: str, headers: Any, newurl: str) -> Any:
            raise StackError("connect_sh_redirect_forbidden")

    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), _NoRedirect())
    with opener.open(parsed_cmd.connect_script_url, timeout=10.0) as resp:
        if resp.status != 200:
            raise StackError(f"connect_sh_http_{resp.status}")
        connect_script_bytes = resp.read(256 * 1024)

    connect_sh_path = layout.run_root / "connect.sh"
    connect_sh_path.write_bytes(connect_script_bytes)
    os.chmod(connect_sh_path, 0o700)

    daemon_argv = [
        str(cfg.sh_tool.path),
        str(connect_sh_path),
        "--install-dir",
        str(layout.target_bin_dir),
        "--token",
        parsed_cmd.token,
        "--name",
        env_name,
        "--scope",
        "user",
        "--foreground",
    ]
    daemon_proc = supervisor.register(
        subprocess.Popen(
            daemon_argv,
            cwd=str(layout.work_cwd),
            env=t1.env,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
    )
    assert daemon_proc.stdout is not None
    daemon_drainer = _BackgroundPipeDrainer(daemon_proc.stdout)

    installed_bin = layout.target_bin_dir / "kodex"
    while True:
        deadline.check_work("u2_wait_daemon_online")
        if daemon_proc.poll() is not None:
            raise StackError(f"connect_sh_daemon_exited_early:rc_{daemon_proc.returncode}")
        if installed_bin.is_file() and os.access(installed_bin, os.X_OK):
            rc_l, _ol, _el, env_list = run_kodex_cli(
                installed_bin,
                ["environment", "list"],
                env=t1.env,
                cwd=layout.work_cwd,
                supervisor=supervisor,
                timeout_seconds=min(10.0, deadline.check_work("u2_env_list")),
                secrets_to_redact=(t1.password, parsed_cmd.token),
                expect_json=True,
            )
            if rc_l == 0 and env_list is not None:
                if parse_environment_list_status(env_list, env_name) == "online":
                    break
        time.sleep(0.25)

    rc_s, out_s, _err_s, _ = run_kodex_cli(
        installed_bin,
        ["launcher", "status"],
        env=t1.env,
        cwd=layout.work_cwd,
        supervisor=supervisor,
        timeout_seconds=min(15.0, deadline.check_work("u2_launcher_status")),
        secrets_to_redact=(t1.password, parsed_cmd.token),
        expect_json=False,
    )
    if rc_s != 0:
        raise StackError(f"launcher_status_failed:rc_{rc_s}")
    status_errors = verify_launcher_status(
        parse_launcher_status(out_s),
        expected_origin=backend.base_url,
        expected_install_dir=layout.target_bin_dir,
        expected_version=cfg.target_native_cli.version,
        expected_protocol=cfg.target_native_cli.protocol,
        expected_sha256=cfg.target_native_cli.sha256,
    )
    if status_errors:
        raise StackError(f"launcher_status_invalid:{status_errors[0]}")

    if not t1.auth_config.is_file():
        raise StackError("redeemed_auth_yml_missing")
    auth_errors, enrolled_env_id = parse_and_verify_redeemed_auth_yml(
        t1.auth_config.read_text(encoding="utf-8"),
        expected_backend_url=backend.base_url,
        expected_env_name=env_name,
    )
    if auth_errors or not enrolled_env_id:
        raise StackError(f"redeemed_auth_yml_invalid:{auth_errors[0] if auth_errors else 'missing_env_id'}")

    return SharedIdentityHandle(
        backend_url=backend.base_url,
        target_bin_dir=layout.target_bin_dir,
        installed_kodex_bin=installed_bin,
        daemon_config_path=t1.auth_config,
        daemon_proc=daemon_proc,
        daemon_drainer=daemon_drainer,
        env_name=env_name,
        work_cwd=layout.work_cwd,
        tenant1=t1,
        tenant2=t2,
        environment_id=enrolled_env_id,
    )


def _run_and_verify_script_roundtrip(
    *,
    kodex: Path,
    env_name: str,
    expected_env_id: str,
    work_cwd: Path,
    tenant: TenantContext,
    marker: str,
    stage_prefix: str,
    supervisor: ProcessSupervisor,
    deadline: MonotonicDeadline,
) -> str:
    """Spawn script, verify real `environmentId` on BOTH spawn & details, wait for `exited(0)`, then `script read` (P1-09)."""
    if not expected_env_id or not expected_env_id.strip():
        raise StackError("1c_missing_enrolled_environment_id")
    rc, _o, _err, spawn = run_kodex_cli(
        kodex,
        ["script", "spawn", "--env", env_name, "--cwd", str(work_cwd), f"printf '%s\\n' {marker}"],
        env=tenant.env,
        cwd=work_cwd,
        supervisor=supervisor,
        timeout_seconds=min(20.0, deadline.check_work(f"{stage_prefix}_spawn")),
        secrets_to_redact=(tenant.password,),
    )
    if rc != 0 or spawn is None:
        raise StackError(f"{stage_prefix}_spawn_failed:rc_{rc}")
    ref = parse_script_spawn_ref(spawn, expected_env_id=expected_env_id, expected_env_name=env_name)

    while True:
        deadline.check_work(f"{stage_prefix}_details")
        rc_d, _od, _ed, details = run_kodex_cli(
            kodex,
            ["script", "details", ref],
            env=tenant.env,
            cwd=work_cwd,
            supervisor=supervisor,
            timeout_seconds=min(10.0, deadline.check_work(f"{stage_prefix}_details")),
            secrets_to_redact=(tenant.password,),
        )
        if rc_d != 0 or details is None:
            raise StackError(f"{stage_prefix}_details_failed:rc_{rc_d}")
        lc_type, exit_code = parse_script_details_lifecycle(
            details,
            expected_ref=ref,
            expected_env_name=env_name,
            expected_env_id=expected_env_id,
        )
        if lc_type == "exited":
            if exit_code != 0:
                raise StackError(f"{stage_prefix}_nonzero_exit:rc_{exit_code}")
            break
        if lc_type == "killed":
            raise StackError(f"{stage_prefix}_killed")
        time.sleep(0.2)

    rc_r, out_r, _er, _ = run_kodex_cli(
        kodex,
        ["script", "read", ref],
        env=tenant.env,
        cwd=work_cwd,
        supervisor=supervisor,
        timeout_seconds=min(10.0, deadline.check_work(f"{stage_prefix}_read")),
        secrets_to_redact=(tenant.password,),
        expect_json=False,
    )
    if rc_r != 0 or marker not in out_r:
        raise StackError(f"{stage_prefix}_marker_missing")
    return ref


def run_stage_1c(
    *,
    handle: SharedIdentityHandle,
    supervisor: ProcessSupervisor,
    deadline: MonotonicDeadline,
    ensure_dual_tenant_seed: Callable[[], tuple[str, str]] | None = None,
    t1_contrast_marker: str | None = None,
    t2_contrast_marker: str | None = None,
) -> dict[str, Any]:
    """Execute U2 1C: script #1, stop->offline->reconnect->script #2 (both verified by environmentId), dual-tenant SQL, strict ACP failure."""
    kodex = handle.installed_kodex_bin
    t1 = handle.tenant1
    t2 = handle.tenant2
    if not handle.environment_id or not handle.environment_id.strip():
        raise StackError("1c_missing_enrolled_environment_id")
    enrolled_env_id = handle.environment_id.strip()

    # 1. Script #1 while original foreground daemon is alive (verifies real remote `environmentId`).
    marker1 = f"KDX1C_{secrets.token_hex(8)}"
    _run_and_verify_script_roundtrip(
        kodex=kodex,
        env_name=handle.env_name,
        expected_env_id=enrolled_env_id,
        work_cwd=handle.work_cwd,
        tenant=t1,
        marker=marker1,
        stage_prefix="1c_script1",
        supervisor=supervisor,
        deadline=deadline,
    )

    # 2. Stop foreground daemon -> verify real `status == "offline"` -> reconnect -> verify `status == "online"`.
    if handle.daemon_proc is not None:
        handle.daemon_proc.terminate()
        handle.daemon_proc.wait(timeout=min(10.0, deadline.check_work("1c_stop_daemon")))
        if handle.daemon_drainer is not None:
            handle.daemon_drainer.join(timeout_seconds=2.0)
            handle.daemon_drainer = None
        handle.daemon_proc = None

    while True:
        deadline.check_work("1c_wait_offline")
        rc_off, _oo, _eo, env_list_off = run_kodex_cli(
            kodex,
            ["environment", "list"],
            env=t1.env,
            cwd=handle.work_cwd,
            supervisor=supervisor,
            timeout_seconds=min(10.0, deadline.check_work("1c_wait_offline")),
            secrets_to_redact=(t1.password,),
            expect_json=True,
        )
        if rc_off == 0 and env_list_off is not None and parse_environment_list_status(env_list_off, handle.env_name) == "offline":
            break
        time.sleep(0.25)

    reconnected = supervisor.register(
        subprocess.Popen(
            [
                str(kodex),
                "daemon",
                "run",
                "--config",
                str(handle.daemon_config_path),
                "--allow-insecure-local",
            ],
            cwd=str(handle.work_cwd),
            env=t1.env,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
    )
    assert reconnected.stdout is not None
    handle.daemon_proc = reconnected
    handle.daemon_drainer = _BackgroundPipeDrainer(reconnected.stdout)

    while True:
        deadline.check_work("1c_wait_reconnect")
        rc_on, _oon, _eon, env_list_on = run_kodex_cli(
            kodex,
            ["environment", "list"],
            env=t1.env,
            cwd=handle.work_cwd,
            supervisor=supervisor,
            timeout_seconds=min(10.0, deadline.check_work("1c_wait_reconnect")),
            secrets_to_redact=(t1.password,),
            expect_json=True,
        )
        if rc_on == 0 and env_list_on is not None:
            entry_on = parse_environment_list_entry(env_list_on, handle.env_name)
            if entry_on is not None and entry_on[0] == "online":
                if entry_on[1] and entry_on[1] != enrolled_env_id:
                    raise StackError("1c_reconnect_environment_id_drifted")
                break
        time.sleep(0.25)

    # Re-verify auth.yml retains the SAME enrolled environment_id and dual credentials after reconnect (P1-09).
    post_auth_errs, post_env_id = parse_and_verify_redeemed_auth_yml(
        handle.daemon_config_path.read_text(encoding="utf-8"),
        expected_backend_url=handle.backend_url,
        expected_env_name=handle.env_name,
    )
    if post_auth_errs or post_env_id != enrolled_env_id:
        raise StackError(f"1c_reconnect_auth_identity_drift:{post_auth_errs[0] if post_auth_errs else 'env_id_mismatch'}")

    # 3. Script #2 after reconnect: MANDATORILY proves remote backend ran on the EXACT original `enrolled_env_id`!
    marker2 = f"KDX1C_RECONN_{secrets.token_hex(8)}"
    _run_and_verify_script_roundtrip(
        kodex=kodex,
        env_name=handle.env_name,
        expected_env_id=enrolled_env_id,
        work_cwd=handle.work_cwd,
        tenant=t1,
        marker=marker2,
        stage_prefix="1c_script2",
        supervisor=supervisor,
        deadline=deadline,
    )

    # 4. Dual-tenant non-empty `agent sql --schema` & `--query` isolation (closes P1-10).
    if ensure_dual_tenant_seed is not None:
        t1_contrast_marker, t2_contrast_marker = ensure_dual_tenant_seed()
    if not t1_contrast_marker or not t2_contrast_marker:
        raise StackError("1c_missing_dual_tenant_contrast_markers")

    rc_sch, _os, _es, sch_json = run_kodex_cli(
        kodex,
        ["agent", "sql", "--schema"],
        env=t1.env,
        cwd=handle.work_cwd,
        supervisor=supervisor,
        timeout_seconds=min(15.0, deadline.check_work("1c_agent_sql_schema")),
        secrets_to_redact=(t1.password,),
        expect_json=True,
    )
    if rc_sch != 0 or sch_json is None:
        raise StackError(f"1c_agent_sql_schema_failed:rc_{rc_sch}")
    sch_errs = verify_agent_sql_schema(sch_json)
    if sch_errs:
        raise StackError(f"1c_agent_sql_schema_invalid:{sch_errs[0]}")

    rc_q1, _oq1, _eq1, q1_json = run_kodex_cli(
        kodex,
        ["agent", "sql", "--query", "SELECT agent_id, name FROM agents ORDER BY agent_id"],
        env=t1.env,
        cwd=handle.work_cwd,
        supervisor=supervisor,
        timeout_seconds=min(15.0, deadline.check_work("1c_agent_sql_t1")),
        secrets_to_redact=(t1.password,),
        expect_json=True,
    )
    rc_q2, _oq2, _eq2, q2_json = run_kodex_cli(
        kodex,
        ["agent", "sql", "--query", "SELECT agent_id, name FROM agents ORDER BY agent_id"],
        env=t2.env,
        cwd=handle.work_cwd,
        supervisor=supervisor,
        timeout_seconds=min(15.0, deadline.check_work("1c_agent_sql_t2")),
        secrets_to_redact=(t2.password,),
        expect_json=True,
    )
    if rc_q1 != 0 or q1_json is None or rc_q2 != 0 or q2_json is None:
        raise StackError("1c_agent_sql_query_failed")
    iso_errs = verify_agent_sql_tenant_isolation(
        q1_json,
        q2_json,
        t1_marker=t1_contrast_marker,
        t2_marker=t2_contrast_marker,
    )
    if iso_errs:
        raise StackError(f"1c_tenant_isolation_failed:{iso_errs[0]}")

    # 5. ACP immediate-exit client bounded probe failure via real `--probe` contract + stderr sentinel (closes P1-10).
    acp_stderr_sentinel = f"KDX_ACP_EXIT42_{secrets.token_hex(6)}"
    failing_helper = handle.work_cwd / "acp_fail_fast.sh"
    failing_helper.write_text(
        f"#!/bin/sh\nprintf '%s\\n' '{acp_stderr_sentinel}' >&2\nexit 42\n",
        encoding="utf-8",
    )
    os.chmod(failing_helper, 0o700)
    acp_id = f"smoke-acp-fail-{secrets.token_hex(4)}"
    probe_start = time.monotonic()
    rc_probe, out_probe, err_probe, _ = run_kodex_cli(
        kodex,
        [
            "acp",
            "client",
            "add",
            "--id",
            acp_id,
            "--name",
            acp_id,
            "--env",
            handle.env_name,
            "--command",
            str(failing_helper),
            "--probe",
        ],
        env=t1.env,
        cwd=handle.work_cwd,
        supervisor=supervisor,
        timeout_seconds=min(15.0, deadline.check_work("1c_acp_probe")),
        secrets_to_redact=(t1.password,),
        expect_json=False,
    )
    probe_elapsed = time.monotonic() - probe_start
    acp_errs = verify_acp_probe_bounded_failure(
        rc=rc_probe,
        stdout=out_probe,
        stderr=err_probe,
        expected_client_id=acp_id,
        elapsed_seconds=probe_elapsed,
        max_seconds=15.0,
        expected_stderr_sentinel=acp_stderr_sentinel,
        expected_exit_code=42,
    )
    if acp_errs:
        raise StackError(f"1c_acp_probe_invalid:{acp_errs[0]}")

    return {
        "script_1_marker_verified": True,
        "reconnect_script_2_marker_verified": True,
        "enrolled_environment_id_verified": True,
        "dual_tenant_sql_isolated": True,
        "acp_bounded_failure_seconds": round(probe_elapsed, 3),
    }
