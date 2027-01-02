"""U3 1A migration smoke: RMF38 R4 instantiated private-table sample (A) and V0240M38 R2b gate (B).

Closes P1-11 & P1-12:
- Uses real PG33 DDL (`users`, `cloud_providers`, `cloud_environments`, `agents`, `agent_commits`)
  and real `CliOutputProjectionsImpl.kt` wire projections (`items`, `cwd: "<env>:<path>"`,
  `llm_config`, structured `agent read` `groups[].commits[]` `AssistantMessage.Final`).
- Continuation turn uses DISTINCT prompt vs assistant reply markers, waits for real idle
  `state.type == "completed_success"`, and proves the new `AssistantMessage.Final` commit holds
  the reply marker (never satisfied by mere user prompt echo!).
- Queries live PG before `rollback-expand` (real non-seed write & schema version observation) and
  before `contract` (real old connections, prepared xacts, open turns, outbox, and dependencies) —
  ZERO hardcoded zero constants!
- U3-B blocks BEFORE creating ANY auxiliary schema or mutating PG until full R2b bundle SHA-256,
  HU39 F3 `All+JAR` directive generator, and `.0` artifact are co-provisioned; NEVER falls back to A!
"""

from __future__ import annotations

import hashlib
import json
import os
import secrets
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Mapping, Sequence

from .config import (
    SHA256_RE,
    MigrationConfigSpec,
    PostgresConfigSpec,
    RunDirectoryLayout,
    SmokeConfig,
    compute_file_sha256,
)
from .ledger import (
    BlockedPrerequisiteError,
    LedgerStore,
    MonotonicDeadline,
    ProcessSupervisor,
    RunLedger,
)
from .lifecycle_smoke import (
    extract_assistant_final_texts,
    is_agent_state_idle,
    parse_agent_status,
    wait_agent_idle,
)
from .local_stack import (
    BackendProcess,
    PostgresHarness,
    SharedIdentityHandle,
    provision_shared_identity,
    run_kodex_cli,
)
from .stub_server import LoopbackResponsesStub, StubTurnPlan

RMF38_A_SEQUENCE: tuple[str, ...] = (
    "source_exact",
    "expand",
    "rollback_expand",
    "source_exact_after_rollback",
    "re_expand",
    "target_runtime_subset_start",
    "post_start_read_and_config_set",
    "contract",
    "target_verify_only_exact",
    "post_exact_reread",
)

V0240_B_SEQUENCE: tuple[str, ...] = (
    "source_exact",
    "expand",
    "rollback_expand",
    "source_exact_after_rollback",
    "re_expand",
    "drain_and_redis_zero_check",
    "s0_upgrade",
    "s0_rollback",
    "s0_re_upgrade",
    "persist_writes_may_start",
    "s1_switch_l0",
    "target_start_0_24_0",
    "pre_clean_read_write_and_r8_sql_v5",
    "online_clean_and_validate_l1",
    "contract_f",
    "target_verify_only_exact",
    "post_exact_reread_and_revoke",
)

REQUIRED_B_BUNDLE_FILES: tuple[str, ...] = (
    "edge.sql",
    "expand.sql",
    "rollback-expand.sql",
    "upgrade.sql",
    "rollback.sql",
    "switch.sql",
    "clean.sql",
    "contract.sql",
)

DEFAULT_SAMPLE_A_DIR = Path(__file__).resolve().parent / "samples" / "rmf38_private_table"
SOURCE_PG33_SCHEMA_VERSION = "33"


class MigrationError(RuntimeError):
    """Raised on migration step, fence, or verification failure."""


class MigrationFenceError(MigrationError):
    """Raised when an irreversible cutover or precondition fence forbids rollback or contract."""


def validate_psql_migration_argv(argv: Sequence[str], *, sql_path: Path | None = None) -> list[str]:
    """Pure U3 validator for migration psql invocation arguments."""
    errors: list[str] = []
    if not argv or not os.path.isabs(argv[0]):
        errors.append("psql_path_not_absolute")
    for required in ("-X", "-qAt"):
        if required not in argv:
            errors.append(f"psql_missing_flag:{required}")
    has_on_error_stop = False
    for idx, tok in enumerate(argv):
        if tok in ("-1", "--single-transaction"):
            errors.append("psql_single_transaction_forbidden")
        if tok == "-v" and idx + 1 < len(argv) and argv[idx + 1] == "ON_ERROR_STOP=1":
            has_on_error_stop = True
        if tok == "-vON_ERROR_STOP=1":
            has_on_error_stop = True
        if "_rolling-template" in tok:
            errors.append("rolling_template_forbidden")
    if not has_on_error_stop:
        errors.append("psql_missing_on_error_stop")
    if sql_path is not None and "_rolling-template" in str(sql_path):
        errors.append("rolling_template_forbidden")
    return errors


# ---------------------------------------------------------------------------
# Real Kotlin CLI wire parsers (`CliOutputProjectionsImpl.kt:787-817,930-950`)
# ---------------------------------------------------------------------------


def parse_agent_list_items(payload: Mapping[str, Any]) -> list[dict[str, Any]]:
    """Parse real `projectAgentListResult` (`items` list, closes P1-11)."""
    res = payload.get("result") if isinstance(payload.get("result"), Mapping) else payload
    items = res.get("items") if isinstance(res, Mapping) else None
    if not isinstance(items, list):
        raise MigrationError("agent_list_missing_items")
    return [dict(item) for item in items if isinstance(item, Mapping)]


@dataclass(frozen=True)
class ParsedAgentConfig:
    agent_id: int
    cwd_environment: str
    cwd_path: str
    runner_kind: str
    provider_id: str | None
    model: str | None
    effort: str | None


def parse_agent_config(payload: Mapping[str, Any]) -> ParsedAgentConfig:
    """Parse real `projectAgentConfigGetResult` (`agent_id`, `cwd`, `runner_kind`, `llm_config`, closes P1-11)."""
    res = payload.get("result") if isinstance(payload.get("result"), Mapping) else payload
    if not isinstance(res, Mapping):
        raise MigrationError("agent_config_not_object")
    aid = res.get("agent_id")
    if isinstance(aid, bool) or not isinstance(aid, int) or aid < 0:
        raise MigrationError("agent_config_invalid_agent_id")
    cwd = res.get("cwd")
    if not isinstance(cwd, str) or ":" not in cwd:
        raise MigrationError("agent_config_invalid_cwd")
    cwd_env, cwd_path = cwd.split(":", 1)
    if not cwd_env or not cwd_path:
        raise MigrationError("agent_config_empty_cwd_component")
    runner_kind = res.get("runner_kind")
    if not isinstance(runner_kind, str) or not runner_kind:
        raise MigrationError("agent_config_missing_runner_kind")
    llm_cfg = res.get("llm_config")
    if not isinstance(llm_cfg, Mapping):
        raise MigrationError("agent_config_missing_llm_config")
    # `RecordedLlmConfigSerializer` outputs `{"type":"responses","family":"codex","providerId":"...","model":"...","effort":"..."}`
    # or `{"value": {...}}` in Recorded wrapper forms.
    inner = llm_cfg.get("value") if isinstance(llm_cfg.get("value"), Mapping) else llm_cfg
    provider_id = inner.get("providerId") or inner.get("provider_id")
    model = inner.get("model")
    effort = inner.get("effort") or inner.get("thinkingLevel")
    return ParsedAgentConfig(
        agent_id=aid,
        cwd_environment=cwd_env,
        cwd_path=cwd_path,
        runner_kind=runner_kind,
        provider_id=str(provider_id) if isinstance(provider_id, str) else None,
        model=str(model) if isinstance(model, str) else None,
        effort=str(effort) if isinstance(effort, str) else None,
    )


def verify_post_start_cwd_rebind(
    *,
    before_config: ParsedAgentConfig,
    after_config: ParsedAgentConfig,
    expected_new_env: str,
    expected_new_cwd: str,
    continuation_read_payload: Mapping[str, Any],
    prior_marker: str,
    continuation_reply_marker: str,
) -> list[str]:
    """Pure U3 verifier using real CLI config & structured `agent read` (`AssistantMessage.Final`, P1-11)."""
    errors: list[str] = []
    if before_config.agent_id != after_config.agent_id:
        errors.append("agent_id_changed")
    if before_config.runner_kind != after_config.runner_kind:
        errors.append("runner_kind_mutated")
    if before_config.provider_id != after_config.provider_id or not after_config.provider_id:
        errors.append("provider_id_mutated_or_missing")
    if before_config.model != after_config.model or not after_config.model:
        errors.append("model_mutated_or_missing")
    if after_config.cwd_environment != expected_new_env:
        errors.append("new_cwd_environment_mismatch")
    if after_config.cwd_path != expected_new_cwd:
        errors.append("new_cwd_path_mismatch")

    assistant_texts = extract_assistant_final_texts(continuation_read_payload)
    if not any(prior_marker in txt for txt in assistant_texts):
        errors.append("prior_assistant_history_marker_missing")
    if not any(continuation_reply_marker in txt for txt in assistant_texts):
        errors.append("continuation_assistant_reply_marker_missing")
    return errors


@dataclass
class MigrationFence:
    """Pure state machine enforcing U3 rollback & contract irreversibility fences."""

    mode: str
    writes_may_start: bool = False
    state_unknown: bool = False
    executed_steps: list[str] = field(default_factory=list)

    def record_step(self, step: str) -> None:
        self.executed_steps.append(step)

    def mark_writes_may_start(self) -> None:
        self.writes_may_start = True

    def mark_unknown(self) -> None:
        self.state_unknown = True

    def assert_rollback_allowed(
        self,
        *,
        new_writes_observed: int,
        generation_bumped: bool,
    ) -> None:
        if self.state_unknown:
            raise MigrationFenceError("migration_state_unknown_rollback_forbidden")
        if self.writes_may_start:
            raise MigrationFenceError("writes_may_start_rollback_forbidden")
        if new_writes_observed != 0:
            raise MigrationFenceError("new_writes_observed_rollback_forbidden")
        if generation_bumped:
            raise MigrationFenceError("generation_bumped_rollback_forbidden")

    def assert_contract_allowed(
        self,
        *,
        old_executors_alive: int,
        unsettled_responsibilities: int,
        pending_dependencies: int,
    ) -> None:
        reasons: list[str] = []
        if old_executors_alive != 0:
            reasons.append("old_executors_alive")
        if unsettled_responsibilities != 0:
            reasons.append("unsettled_responsibilities")
        if pending_dependencies != 0:
            reasons.append("pending_dependencies")
        if reasons:
            raise MigrationFenceError(f"contract_blocked:{reasons[0]}")


def verify_all_jar_projection_directive(
    directive: Mapping[str, Any],
    *,
    expected_jar_sha256: str,
    expected_role: str = "all",
    projection_is_readonly: bool = True,
) -> list[str]:
    """Verify HU39 R3 §5 / E2E40 F3 `All + JAR SHA-256` isolated smoke directive contract."""
    errors: list[str] = []
    if not projection_is_readonly:
        errors.append("projection_dir_must_be_readonly")
    if directive.get("schema") != "kodex-migration-directive/v1":
        errors.append("directive_schema_invalid")
    if "podUid" in directive or "pod_uid" in directive:
        errors.append("directive_forbids_pod_uid_spoofing")
    if directive.get("artifactType") != "local-all-jar":
        errors.append("directive_artifact_type_must_be_local_all_jar")
    if directive.get("imageDigest") is not None:
        errors.append("directive_local_all_jar_must_have_null_image_digest")
    if directive.get("role") != expected_role:
        errors.append("directive_role_mismatch")
    jar_sha = directive.get("jarSha256")
    if not isinstance(jar_sha, str) or jar_sha != expected_jar_sha256 or not SHA256_RE.match(jar_sha):
        errors.append("directive_jar_sha256_mismatch")
    smoke_root = directive.get("isolatedSmokeTrustRootSha256")
    if not isinstance(smoke_root, str) or not SHA256_RE.match(smoke_root):
        errors.append("directive_missing_isolated_smoke_trust_root")
    gen = directive.get("generation")
    if isinstance(gen, bool) or not isinstance(gen, int) or gen < 1:
        errors.append("directive_generation_invalid")
    if not isinstance(directive.get("operationId"), str) or not directive["operationId"]:
        errors.append("directive_operation_id_missing")
    plan_sha = directive.get("planSha256")
    if not isinstance(plan_sha, str) or not SHA256_RE.match(plan_sha):
        errors.append("directive_plan_sha256_invalid")
    if directive.get("testBypass") or directive.get("allowFakePass"):
        errors.append("directive_backdoor_forbidden")
    return errors


def compute_b_bundle_sha256(bundle_dir: Path) -> str:
    """Deterministic SHA-256 over sorted required R2b bundle files."""
    h = hashlib.sha256()
    for fname in sorted(REQUIRED_B_BUNDLE_FILES):
        fpath = bundle_dir / fname
        file_sha = compute_file_sha256(fpath)
        h.update(f"{fname}:{file_sha}\n".encode("ascii"))
    return h.hexdigest()


def check_b_class_prerequisites(
    mig_spec: MigrationConfigSpec,
    pg_spec: PostgresConfigSpec | None,
    *,
    check_fs: bool = True,
) -> tuple[bool, list[str]]:
    """Evaluate U3-B (`V0240M38 R2b to-0-24-0`) prerequisites before ANY DB side effect (closes P1-12)."""
    missing: list[str] = []
    if not mig_spec.b_all_jar_projection_enabled:
        missing.append("missing_all_jar_identity_projection_contract")
    if mig_spec.b_projection_dir is None:
        missing.append("missing_b_projection_dir")
    elif check_fs and not mig_spec.b_projection_dir.is_dir():
        missing.append("b_projection_dir_not_found")
    if mig_spec.b_h3_directive_generator is None or mig_spec.b_h3_directive_generator_sha256 is None:
        missing.append("missing_b_h3_directive_generator_or_sha256")
    elif check_fs:
        if not mig_spec.b_h3_directive_generator.is_file():
            missing.append("b_h3_directive_generator_not_found")
        elif compute_file_sha256(mig_spec.b_h3_directive_generator) != mig_spec.b_h3_directive_generator_sha256:
            missing.append("b_h3_directive_generator_sha256_mismatch")
    if mig_spec.b_bundle_dir is None or mig_spec.b_bundle_sha256 is None:
        missing.append("missing_v0240m38_r2b_bundle_or_sha256")
    elif check_fs:
        if not mig_spec.b_bundle_dir.is_dir():
            missing.append("b_bundle_dir_not_found")
        else:
            missing_files = [f for f in REQUIRED_B_BUNDLE_FILES if not (mig_spec.b_bundle_dir / f).is_file()]
            if missing_files:
                missing.append(f"b_bundle_missing_file:{missing_files[0]}")
            elif compute_b_bundle_sha256(mig_spec.b_bundle_dir) != mig_spec.b_bundle_sha256:
                missing.append("b_bundle_sha256_mismatch")
    if mig_spec.b_edge_sql_path is None:
        missing.append("missing_b_edge_sql_path")
    elif check_fs and not mig_spec.b_edge_sql_path.is_file():
        missing.append("b_edge_sql_not_found")
    if pg_spec is None or not pg_spec.b_view_owner_role:
        missing.append("missing_r2b_nologin_view_owner_role")
    return (len(missing) == 0), missing


@dataclass
class Stage1AResult:
    migration_mode: str
    backend: BackendProcess
    shared_handle: SharedIdentityHandle
    migrated_agent_id: int
    t1_contrast_marker: str
    t2_contrast_marker: str
    executed_steps: tuple[str, ...]
    verification_limits: tuple[str, ...]


def _rmf38_psql_vars(pg: PostgresHarness, schema_name: str) -> dict[str, str]:
    return {
        "expected_db": pg.spec.database,
        "target_schema": schema_name,
        "app_role": pg.spec.app_user,
        "read_only_role": pg.spec.ro_user,
        "expected_source_version": SOURCE_PG33_SCHEMA_VERSION,
    }


def prior_seed_env_id(run_id_short: str, tenant_idx: int) -> str:
    """Stored `cloud_environments.environment_id` written by `seed_prior_snapshot.sql` (distinct from display name)."""
    return f"env-prior-t{tenant_idx}-{run_id_short}"


def prior_seed_env_display_name(run_id_short: str, tenant_idx: int) -> str:
    """Public `cloud_environments.display_name` projected by `CloudCliAgentSupport.kt:293-300` into `cwd` (P1-11)."""
    return f"prior-old-env-t{tenant_idx}-{run_id_short}"


def _run_sql_bytes_verified(
    pg: PostgresHarness,
    *,
    sample_name: str,
    sql_bytes: bytes,
    expected_sha256: str,
    schema: str,
    timeout_seconds: float,
) -> str:
    """Feed verified in-memory SQL bytes directly via `psql -f -` stdin without re-opening disk path (closes P1-01)."""
    if "_rolling-template" in sample_name:
        raise MigrationError("rolling_template_forbidden")
    if hashlib.sha256(sql_bytes).hexdigest() != expected_sha256:
        raise MigrationError(f"migration_sample_sha256_mismatch:{sample_name}")
    return pg.run_psql(
        sql=sql_bytes.decode("utf-8"),
        role="maint",
        schema=schema,
        psql_vars=_rmf38_psql_vars(pg, schema),
        timeout_seconds=timeout_seconds,
    )


def select_expected_prior_agent(items: Sequence[Mapping[str, Any]], *, expected_name: str) -> int:
    """Locate the EXACT seeded prior agent by name (never blind items[0]; closes P1-11)."""
    matched = [row for row in items if isinstance(row, Mapping) and row.get("name") == expected_name]
    if not matched:
        raise MigrationError("1a_seeded_prior_agent_not_found")
    if len(matched) > 1:
        raise MigrationError("1a_seeded_prior_agent_ambiguous")
    aid = matched[0].get("agent_id")
    if isinstance(aid, bool) or not isinstance(aid, int) or aid <= 0:
        raise MigrationError("1a_seeded_prior_agent_invalid_id")
    return aid


def verify_prior_agent_config_baseline(
    before_cfg: ParsedAgentConfig,
    *,
    expected_env_display_name: str,
    expected_cwd: str,
    expected_provider_id: str,
    expected_model: str,
    storage_env_id: str | None = None,
) -> list[str]:
    """Verify seeded prior agent's public `cwd` display_name (distinct from storage environment_id), provider & model (P1-11)."""
    errors: list[str] = []
    if storage_env_id is not None and storage_env_id != expected_env_display_name:
        if before_cfg.cwd_environment == storage_env_id:
            errors.append("prior_config_old_env_leaked_storage_id_instead_of_display_name")
    if before_cfg.cwd_environment != expected_env_display_name:
        errors.append("prior_config_old_env_display_name_mismatch")
    if before_cfg.cwd_path != expected_cwd:
        errors.append("prior_config_old_cwd_mismatch")
    if before_cfg.provider_id != expected_provider_id:
        errors.append("prior_config_provider_id_mismatch")
    if before_cfg.model != expected_model:
        errors.append("prior_config_model_mismatch")
    return errors


_REQUIRED_BASELINE_DIGEST_FIELDS: tuple[str, ...] = (
    "agents_digest",
    "commits_digest",
    "providers_digest",
    "environments_digest",
)

# Canonical column projections (aligned 1:1 with PG33 CloudTableContracts.kt) for P1-12 row-level digests.
PROVIDER_SNAPSHOT_NON_SECRET_COLUMNS: tuple[str, ...] = (
    "id",
    "label",
    "protocol",
    "capabilities_json",
    "compaction_strategy_json",
    "base_url",
    "image_model",
    "extra_models_json",
    "model_overrides_json",
    "gemini_store",
    "account_id",
    "email",
    "subscription_plan",
    "expires_at",
    "last_refresh_at",
    "health",
    "last_error",
    "created_at",
    "updated_at",
    "binding_generation",
    "owner_kind",
    "tenant_id",
    "user_id",
)

PROVIDER_SNAPSHOT_HASHED_SECRET_COLUMNS: tuple[str, ...] = (
    "api_key",
    "access_token",
    "refresh_token",
    "id_token",
)

ENVIRONMENT_SNAPSHOT_COLUMNS: tuple[str, ...] = (
    "environment_id",
    "display_name",
    "custom_display_name",
    "os_platform",
    "hostname",
    "auto_detected_shells_json",
    "host_default_shell",
    "revoked_at",
    "last_heartbeat_at",
    "created_at",
    "next_connection_generation",
    "owner_kind",
    "tenant_id",
    "user_id",
)

# Canonical column projection for `agent_commits` (aligned 1:1 with PG33 AgentTableContracts.kt:405-420, closes P1-12).
COMMIT_SNAPSHOT_COLUMNS: tuple[str, ...] = (
    "id",
    "agent_id",
    "commit_index",
    "part_index",
    "commit_type",
    "source_event_id",
    "created_at",
    "payload",
)


def compute_canonical_rows_digest(rows: Sequence[Sequence[Any]]) -> str:
    """Compute unambiguous SHA-256 hex digest over JSON-array-encoded canonical row tuples (closes P1-12)."""
    encoded_rows = [json.dumps(list(r), separators=(",", ":"), ensure_ascii=False) for r in rows]
    payload = "\n".join(encoded_rows).encode("utf-8")
    return hashlib.sha256(payload).hexdigest()


def compute_commits_snapshot_digest(commit_rows: Sequence[Mapping[str, Any]]) -> str:
    """Pure canonical digest for `agent_commits` using exact SQL projection `COMMIT_SNAPSHOT_COLUMNS` (incl. `id`, `source_event_id`)."""
    ordered = sorted(
        commit_rows,
        key=lambda r: (
            int(r.get("agent_id", 0)),
            int(r.get("commit_index", 0)),
            int(r.get("part_index", 0)),
            int(r.get("id", 0)),
        ),
    )
    tuples = [[row.get(col) for col in COMMIT_SNAPSHOT_COLUMNS] for row in ordered]
    return compute_canonical_rows_digest(tuples)


def compute_providers_snapshot_digest(provider_rows: Sequence[Mapping[str, Any]]) -> str:
    """Pure canonical digest for `cloud_providers` covering `binding_generation`, capabilities, overrides & hashed secrets (P1-12)."""
    ordered = sorted(provider_rows, key=lambda r: str(r.get("id") or ""))
    tuples: list[list[Any]] = []
    for row in ordered:
        vals = [row.get(col) for col in PROVIDER_SNAPSHOT_NON_SECRET_COLUMNS]
        for sec_col in PROVIDER_SNAPSHOT_HASHED_SECRET_COLUMNS:
            raw_sec = row.get(sec_col)
            vals.append(None if raw_sec is None else hashlib.sha256(str(raw_sec).encode("utf-8")).hexdigest())
        tuples.append(vals)
    return compute_canonical_rows_digest(tuples)


def compute_environments_snapshot_digest(env_rows: Sequence[Mapping[str, Any]]) -> str:
    """Pure canonical digest for `cloud_environments` covering `revoked_at`, `next_connection_generation` & all metadata (P1-12)."""
    ordered = sorted(env_rows, key=lambda r: str(r.get("environment_id") or ""))
    tuples = [[row.get(col) for col in ENVIRONMENT_SNAPSHOT_COLUMNS] for row in ordered]
    return compute_canonical_rows_digest(tuples)


def evaluate_pre_rollback_snapshot(
    baseline: Mapping[str, Any],
    observed: Mapping[str, Any],
) -> tuple[int, bool, list[str]]:
    """Pure P1-12 pre-rollback verifier proving probe table + unique seed row, zero new writes & zero generation drift."""
    drift_reasons: list[str] = []
    new_writes = 0
    gen_bumped = False

    if observed.get("probe_table_exists") is not True:
        new_writes += 1
        drift_reasons.append("pre_rollback_probe_table_missing")

    seed_probe = observed.get("seed_probe_rows")
    if isinstance(seed_probe, bool) or not isinstance(seed_probe, int) or seed_probe != 1:
        new_writes += 1
        drift_reasons.append("pre_rollback_seed_probe_row_missing_or_duplicated")

    extra_probe = observed.get("extra_probe_rows")
    if isinstance(extra_probe, bool) or not isinstance(extra_probe, int) or extra_probe < 0:
        new_writes += 1
        drift_reasons.append("pre_rollback_invalid_extra_probe_rows")
    elif extra_probe > 0:
        new_writes += extra_probe
        drift_reasons.append("pre_rollback_extra_probe_writes")

    if baseline.get("prior_commit_present") is not True or observed.get("prior_commit_present") is not True:
        new_writes += 1
        drift_reasons.append("pre_rollback_prior_commit_missing")

    for field_name in (
        "agent_count",
        "commit_count",
        "t1_prior_marker_count",
        "t2_contrast_count",
        "t1_agent_id",
        "t2_agent_id",
    ):
        if baseline.get(field_name) != observed.get(field_name):
            new_writes += 1
            drift_reasons.append(f"pre_rollback_drift:{field_name}")

    for digest_field in _REQUIRED_BASELINE_DIGEST_FIELDS:
        b_dig = baseline.get(digest_field)
        o_dig = observed.get(digest_field)
        if not isinstance(b_dig, str) or not SHA256_RE.match(b_dig) or not isinstance(o_dig, str) or not SHA256_RE.match(o_dig):
            new_writes += 1
            drift_reasons.append(f"pre_rollback_missing_digest:{digest_field}")
        elif b_dig != o_dig:
            new_writes += 1
            drift_reasons.append(f"pre_rollback_content_drift:{digest_field}")
            if digest_field in ("environments_digest", "providers_digest"):
                gen_bumped = True

    if str(observed.get("version", "")) != SOURCE_PG33_SCHEMA_VERSION or str(baseline.get("version", "")) != str(observed.get("version", "")):
        gen_bumped = True
        drift_reasons.append("pre_rollback_version_drift")
    if (
        observed.get("max_turn_clock") != baseline.get("max_turn_clock")
        or observed.get("max_revert_clock") != baseline.get("max_revert_clock")
    ):
        gen_bumped = True
        drift_reasons.append("pre_rollback_clock_drift")

    return new_writes, gen_bumped, drift_reasons


def verify_post_rollback_baseline_unchanged(
    before: Mapping[str, Any],
    after: Mapping[str, Any],
) -> list[str]:
    """Verify rollback-expand preserved exact source snapshot identity, row-level digests, clocks & generations (P1-12)."""
    errors: list[str] = []
    if after.get("probe_table_exists") is not False:
        errors.append("rollback_probe_table_still_exists")
    if before.get("prior_commit_present") is not True or after.get("prior_commit_present") is not True:
        errors.append("rollback_prior_commit_missing")
    for field_name in (
        "version",
        "agent_count",
        "commit_count",
        "max_turn_clock",
        "max_revert_clock",
        "t1_prior_marker_count",
        "t2_contrast_count",
        "t1_agent_id",
        "t2_agent_id",
    ):
        if before.get(field_name) != after.get(field_name):
            errors.append(f"rollback_baseline_drift:{field_name}")
    for digest_field in _REQUIRED_BASELINE_DIGEST_FIELDS:
        b_dig = before.get(digest_field)
        a_dig = after.get(digest_field)
        if not isinstance(b_dig, str) or not SHA256_RE.match(b_dig) or not isinstance(a_dig, str) or not SHA256_RE.match(a_dig):
            errors.append(f"rollback_missing_digest:{digest_field}")
        elif b_dig != a_dig:
            errors.append(f"rollback_content_drift:{digest_field}")
    if int(after.get("t1_prior_marker_count", 0)) != 1:
        errors.append("rollback_missing_t1_prior_marker")
    if int(after.get("t2_contrast_count", 0)) != 1:
        errors.append("rollback_missing_t2_contrast_row")
    return errors


def _build_source_snapshot_query(
    schema: str,
    *,
    prior_marker: str,
    t1_contrast: str,
    t2_contrast: str,
    include_extra_probe_rows: bool,
) -> str:
    extra_probe_field = (
        f""",
            'seed_probe_rows', (
                SELECT count(*) FROM "{schema}"._kodex_smoke_rmf38_probe
                WHERE id = 1 AND marker = 'rmf38_expanded'
            ),
            'extra_probe_rows', (
                SELECT count(*) FROM "{schema}"._kodex_smoke_rmf38_probe
                WHERE id <> 1 OR marker <> 'rmf38_expanded'
            )"""
        if include_extra_probe_rows
        else ""
    )
    return f"""
        SELECT json_build_object(
            'version', (SELECT version::text FROM "{schema}".schema_version WHERE singleton = TRUE),
            'agent_count', (SELECT count(*) FROM "{schema}".agents),
            'commit_count', (SELECT count(*) FROM "{schema}".agent_commits),
            'max_turn_clock', COALESCE((SELECT max(turn_clock) FROM "{schema}".agents), 0),
            'max_revert_clock', COALESCE((SELECT max(revert_clock) FROM "{schema}".agents), 0),
            'probe_table_exists', EXISTS (
                SELECT 1 FROM pg_catalog.pg_class c
                JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = '{schema}' AND c.relname = '_kodex_smoke_rmf38_probe' AND c.relkind = 'r'
            ),
            't1_prior_marker_count', (
                SELECT count(*) FROM "{schema}".agents
                WHERE name = 'prior-snapshot-t1-{t1_contrast}'
            ),
            't2_contrast_count', (
                SELECT count(*) FROM "{schema}".agents
                WHERE name = 'prior-snapshot-t2-{t2_contrast}'
            ),
            't1_agent_id', (
                SELECT min(agent_id) FROM "{schema}".agents
                WHERE name = 'prior-snapshot-t1-{t1_contrast}'
            ),
            't2_agent_id', (
                SELECT min(agent_id) FROM "{schema}".agents
                WHERE name = 'prior-snapshot-t2-{t2_contrast}'
            ),
            'prior_commit_present', EXISTS (
                SELECT 1 FROM "{schema}".agent_commits
                WHERE commit_type = 'AssistantMessage.Final'
                  AND payload::text LIKE '%{prior_marker}%'
            ),
            'agents_digest', pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(COALESCE((
                SELECT string_agg(
                    jsonb_build_array(
                        agent_id, parent_agent_id, session_type, name,
                        tenant_id, owner_user_id, created_at, updated_at, archived_at,
                        revert_clock, ask_clock, terminal_session_clock, terminal_auth_floor,
                        turn_clock, turn_open, cwd_environment,
                        cwd_path, provider_config, catalog_frontier
                    )::text,
                    E'\\n' ORDER BY agent_id
                ) FROM "{schema}".agents
            ), ''), 'UTF8')), 'hex'),
            'commits_digest', pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(COALESCE((
                SELECT string_agg(
                    jsonb_build_array(
                        {", ".join(COMMIT_SNAPSHOT_COLUMNS)}
                    )::text,
                    E'\\n' ORDER BY agent_id, commit_index, part_index, id
                ) FROM "{schema}".agent_commits
            ), ''), 'UTF8')), 'hex'),
            'providers_digest', pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(COALESCE((
                SELECT string_agg(
                    jsonb_build_array(
                        id, label, protocol, capabilities_json, compaction_strategy_json,
                        base_url, image_model, extra_models_json, model_overrides_json,
                        gemini_store, account_id, email, subscription_plan,
                        expires_at, last_refresh_at, health, last_error,
                        created_at, updated_at, binding_generation,
                        owner_kind, tenant_id, user_id,
                        CASE WHEN api_key IS NULL THEN NULL ELSE pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(api_key, 'UTF8')), 'hex') END,
                        CASE WHEN access_token IS NULL THEN NULL ELSE pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(access_token, 'UTF8')), 'hex') END,
                        CASE WHEN refresh_token IS NULL THEN NULL ELSE pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(refresh_token, 'UTF8')), 'hex') END,
                        CASE WHEN id_token IS NULL THEN NULL ELSE pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(id_token, 'UTF8')), 'hex') END
                    )::text,
                    E'\\n' ORDER BY id
                ) FROM "{schema}".cloud_providers
            ), ''), 'UTF8')), 'hex'),
            'environments_digest', pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(COALESCE((
                SELECT string_agg(
                    jsonb_build_array(
                        environment_id, display_name, custom_display_name, os_platform,
                        hostname, auto_detected_shells_json, host_default_shell,
                        revoked_at, last_heartbeat_at, created_at,
                        next_connection_generation, owner_kind, tenant_id, user_id
                    )::text,
                    E'\\n' ORDER BY environment_id
                ) FROM "{schema}".cloud_environments
            ), ''), 'UTF8')), 'hex'){extra_probe_field}
        )::text;
        """


def _observe_source_baseline(
    pg: PostgresHarness,
    schema: str,
    *,
    prior_marker: str,
    t1_contrast: str,
    t2_contrast: str,
    timeout_seconds: float,
) -> dict[str, Any]:
    raw = pg.run_psql(
        _build_source_snapshot_query(
            schema,
            prior_marker=prior_marker,
            t1_contrast=t1_contrast,
            t2_contrast=t2_contrast,
            include_extra_probe_rows=False,
        ),
        role="maint",
        timeout_seconds=timeout_seconds,
    )
    return dict(json.loads(raw))


def _observe_rollback_expand_preconditions(
    pg: PostgresHarness,
    schema: str,
    *,
    baseline: Mapping[str, Any],
    prior_marker: str,
    t1_contrast: str,
    t2_contrast: str,
    timeout_seconds: float,
) -> tuple[int, bool]:
    """Query live PG for full row-level snapshot & probe writes before rollback-expand (closes P1-12)."""
    raw = pg.run_psql(
        _build_source_snapshot_query(
            schema,
            prior_marker=prior_marker,
            t1_contrast=t1_contrast,
            t2_contrast=t2_contrast,
            include_extra_probe_rows=True,
        ),
        role="maint",
        timeout_seconds=timeout_seconds,
    )
    obs = json.loads(raw)
    new_writes, gen_bumped, _reasons = evaluate_pre_rollback_snapshot(baseline, obs)
    return new_writes, gen_bumped


def _observe_contract_preconditions(pg: PostgresHarness, schema: str, timeout_seconds: float) -> tuple[int, int, int]:
    """Query live PG for active old writers, unsettled turns/outbox, and pending dependencies (P1-12)."""
    raw = pg.run_psql(
        f"""
        SELECT json_build_object(
            'old_executors_alive', (
                SELECT count(*) FROM pg_catalog.pg_stat_activity
                WHERE datname = pg_catalog.current_database()
                  AND pid <> pg_catalog.pg_backend_pid()
                  AND usename = '{pg.spec.maint_user}'
            ),
            'unsettled_responsibilities', (
                (SELECT count(*) FROM "{schema}".agents WHERE turn_open = TRUE)
                + (SELECT count(*) FROM "{schema}".pg_wakeup_outbox WHERE dead_letter_error IS NULL)
                + (SELECT count(*) FROM pg_catalog.pg_prepared_xacts WHERE database = pg_catalog.current_database())
            ),
            'pending_dependencies', (
                SELECT count(*)
                FROM pg_catalog.pg_depend d
                JOIN pg_catalog.pg_class c ON c.oid = d.refobjid
                JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = '{schema}'
                  AND c.relname = '_kodex_smoke_rmf38_probe'
                  AND d.deptype = 'n'
                  AND d.classid <> 'pg_catalog.pg_type'::regclass
                  AND d.objid <> c.oid
            )
        )::text;
        """,
        role="maint",
        timeout_seconds=timeout_seconds,
    )
    obs = json.loads(raw)
    return int(obs["old_executors_alive"]), int(obs["unsettled_responsibilities"]), int(obs["pending_dependencies"])


def run_stage_1a(
    *,
    cfg: SmokeConfig,
    pg: PostgresHarness,
    stub: LoopbackResponsesStub,
    stub_api_key: str,
    ledger: RunLedger,
    store: LedgerStore,
    schema_name: str,
    layout: RunDirectoryLayout,
    base_env: Mapping[str, str],
    supervisor: ProcessSupervisor,
    deadline: MonotonicDeadline,
    redis_password: str | None,
    tenant1_user: str,
    tenant1_pass: str,
    tenant2_user: str,
    tenant2_pass: str,
) -> Stage1AResult:
    """Execute U3 1A (A-class RMF38 instantiated sample or strictly gated zero-side-effect B-class gate)."""
    assert cfg.migration is not None and cfg.java_tool is not None and cfg.target_jar is not None and cfg.redis is not None
    mig = cfg.migration

    if mig.mode == "b":
        # P1-12: Verify ALL B-class prerequisites BEFORE touching DB or creating ANY auxiliary schema!
        ok_b, missing_b = check_b_class_prerequisites(mig, cfg.postgres, check_fs=True)
        if not ok_b:
            raise BlockedPrerequisiteError(f"u3_b_blocked:{missing_b[0]}")
        assert mig.b_projection_dir is not None
        directive_file = mig.b_projection_dir / "directive.json"
        if not directive_file.is_file():
            raise BlockedPrerequisiteError("u3_b_missing_directive_json")
        directive_doc = json.loads(directive_file.read_text(encoding="utf-8"))
        is_ro = not os.access(mig.b_projection_dir, os.W_OK)
        proj_errors = verify_all_jar_projection_directive(
            directive_doc,
            expected_jar_sha256=cfg.target_jar.sha256,
            expected_role="all",
            projection_is_readonly=is_ro,
        )
        if proj_errors:
            raise BlockedPrerequisiteError(f"u3_b_projection_rejected:{proj_errors[0]}")
        # Zero DB mutations until co-landed 0.24.0 All+JAR artifact and R2b orchestrator are provisioned.
        raise BlockedPrerequisiteError("u3_b_awaits_colanded_0_24_0_artifact_and_r2b_orchestration")

    # U3-A: Read and SHA-256-verify ALL 4 immutable Sample-A SQL files ONCE into memory (zero TOCTOU, P1-01).
    from .config import verify_sample_a_sql_bundle

    verified_samples = verify_sample_a_sql_bundle(mig, require_non_writable=True)
    expand_bytes = verified_samples["expand.sql"]
    rollback_expand_bytes = verified_samples["rollback-expand.sql"]
    contract_bytes = verified_samples["contract.sql"]
    seed_bytes = verified_samples["seed_prior_snapshot.sql"]

    source_jar = mig.source_jar or cfg.target_jar
    for d in (layout.jvm_home, layout.jvm_tmp, layout.work_cwd):
        d.mkdir(mode=0o700, exist_ok=True)
        os.chmod(d, 0o700)

    source_backend = BackendProcess(
        java_path=cfg.java_tool.path,
        jar_spec=source_jar,
        pg=pg,
        redis_spec=cfg.redis,
        redis_password=redis_password,
        schema_name=schema_name,
        run_id=ledger.run_id,
        base_env=base_env,
        cwd=layout.work_cwd,
        jvm_home=layout.jvm_home,
        jvm_tmp=layout.jvm_tmp,
        supervisor=supervisor,
    )
    target_backend = BackendProcess(
        java_path=cfg.java_tool.path,
        jar_spec=cfg.target_jar,
        pg=pg,
        redis_spec=cfg.redis,
        redis_password=redis_password,
        schema_name=schema_name,
        run_id=ledger.run_id,
        base_env=base_env,
        cwd=layout.work_cwd,
        jvm_home=layout.jvm_home,
        jvm_tmp=layout.jvm_tmp,
        supervisor=supervisor,
    )

    fence = MigrationFence(mode="a")

    # 1. Source fresh Exact init + provision two synthetic tenants + seed real PG33 snapshot.
    source_backend.run_migrate(verify_only=False, timeout_seconds=min(45.0, deadline.check_work("1a_source_init")))
    source_backend.run_user_init(
        tenant_name=f"smoke-t1-{ledger.run_id[:8]}",
        username=tenant1_user,
        display_name="Smoke Tenant 1 Owner",
        password=tenant1_pass,
        timeout_seconds=min(20.0, deadline.check_work("1a_user_init_t1")),
    )
    source_backend.run_user_init(
        tenant_name=f"smoke-t2-{ledger.run_id[:8]}",
        username=tenant2_user,
        display_name="Smoke Tenant 2 Owner",
        password=tenant2_pass,
        timeout_seconds=min(20.0, deadline.check_work("1a_user_init_t2")),
    )
    prior_marker = f"PRIOR_HIST_{ledger.run_id[:12]}"
    t1_contrast = f"T1C_{secrets.token_hex(6)}"
    t2_contrast = f"T2C_{secrets.token_hex(6)}"
    rendered_seed = (
        seed_bytes.decode("utf-8")
        .replace("__RUN_ID_SHORT__", ledger.run_id[:12])
        .replace("__PRIOR_MARKER__", prior_marker)
        .replace("__T1_CONTRAST__", t1_contrast)
        .replace("__T2_CONTRAST__", t2_contrast)
        .replace("__STUB_BASE_URL__", stub.base_url("slot-a"))
        .replace("__STUB_API_KEY__", stub_api_key)
        .replace("__TENANT1_USER__", tenant1_user)
        .replace("__TENANT2_USER__", tenant2_user)
    )
    pg.run_psql(rendered_seed, role="maint", schema=schema_name, timeout_seconds=min(20.0, deadline.check_work("1a_seed")))
    source_backend.run_migrate(
        verify_only=True,
        pg_pool_max_size=2,
        timeout_seconds=min(30.0, deadline.check_work("1a_source_exact")),
    )
    source_baseline = _observe_source_baseline(
        pg,
        schema_name,
        prior_marker=prior_marker,
        t1_contrast=t1_contrast,
        t2_contrast=t2_contrast,
        timeout_seconds=min(15.0, deadline.check_work("1a_source_baseline")),
    )
    if source_baseline.get("prior_commit_present") is not True or source_baseline.get("t1_prior_marker_count") != 1:
        raise MigrationError("1a_source_baseline_seed_verification_failed")
    fence.record_step("source_exact")

    # 2. expand -> live-verified rollback-expand -> Source Exact + independent row-digest diff -> re-expand.
    _run_sql_bytes_verified(
        pg,
        sample_name="expand.sql",
        sql_bytes=expand_bytes,
        expected_sha256=mig.sample_file_sha256s["expand.sql"],
        schema=schema_name,
        timeout_seconds=min(20.0, deadline.check_work("1a_expand")),
    )
    fence.record_step("expand")

    extra_rows, gen_bumped = _observe_rollback_expand_preconditions(
        pg,
        schema_name,
        baseline=source_baseline,
        prior_marker=prior_marker,
        t1_contrast=t1_contrast,
        t2_contrast=t2_contrast,
        timeout_seconds=min(15.0, deadline.check_work("1a_pre_rollback_check")),
    )
    fence.assert_rollback_allowed(new_writes_observed=extra_rows, generation_bumped=gen_bumped)
    _run_sql_bytes_verified(
        pg,
        sample_name="rollback-expand.sql",
        sql_bytes=rollback_expand_bytes,
        expected_sha256=mig.sample_file_sha256s["rollback-expand.sql"],
        schema=schema_name,
        timeout_seconds=min(20.0, deadline.check_work("1a_rollback_expand")),
    )
    fence.record_step("rollback_expand")

    source_backend.run_migrate(
        verify_only=True,
        pg_pool_max_size=2,
        timeout_seconds=min(30.0, deadline.check_work("1a_source_exact_after_rollback")),
    )
    post_rollback_baseline = _observe_source_baseline(
        pg,
        schema_name,
        prior_marker=prior_marker,
        t1_contrast=t1_contrast,
        t2_contrast=t2_contrast,
        timeout_seconds=min(15.0, deadline.check_work("1a_post_rollback_baseline")),
    )
    rb_errs = verify_post_rollback_baseline_unchanged(source_baseline, post_rollback_baseline)
    if rb_errs:
        raise MigrationError(f"1a_post_rollback_data_mismatch:{rb_errs[0]}")
    fence.record_step("source_exact_after_rollback")

    _run_sql_bytes_verified(
        pg,
        sample_name="expand.sql",
        sql_bytes=expand_bytes,
        expected_sha256=mig.sample_file_sha256s["expand.sql"],
        schema=schema_name,
        timeout_seconds=min(20.0, deadline.check_work("1a_re_expand")),
    )
    fence.record_step("re_expand")

    # Persist irreversible WRITES_MAY_START fence before booting target!
    store.record_writes_may_start(ledger)
    fence.mark_writes_may_start()

    # 3. Boot target ONCE in RuntimeSubset; keep target & bound port P alive through contract and later stages.
    target_backend.start_serve(deadline)
    fence.record_step("target_runtime_subset_start")

    # 4. Provision U2 shared identity ONCE on target.
    shared_handle = provision_shared_identity(
        cfg=cfg,
        backend=target_backend,
        ledger=ledger,
        store=store,
        layout=layout,
        supervisor=supervisor,
        deadline=deadline,
        tenant1_user=tenant1_user,
        tenant1_pass=tenant1_pass,
        tenant2_user=tenant2_user,
        tenant2_pass=tenant2_pass,
    )

    kodex = shared_handle.installed_kodex_bin
    t1 = shared_handle.tenant1

    # Inspect prior migrated agent via REAL CLI wire shapes (`items`, `cwd`, `llm_config`, `groups[].commits[]`).
    rc_ls, _ol, _el, list_json = run_kodex_cli(
        kodex,
        ["agent", "list"],
        env=t1.env,
        cwd=layout.work_cwd,
        supervisor=supervisor,
        timeout_seconds=min(15.0, deadline.check_work("1a_agent_list")),
        secrets_to_redact=(t1.password,),
    )
    if rc_ls != 0 or list_json is None:
        raise MigrationError(f"1a_agent_list_failed:rc_{rc_ls}")
    items = parse_agent_list_items(list_json)
    migrated_agent_id = select_expected_prior_agent(items, expected_name=f"prior-snapshot-t1-{t1_contrast}")

    rc_rd, _ord, _erd, prior_read_json = run_kodex_cli(
        kodex,
        ["agent", "read", "--agent", str(migrated_agent_id)],
        env=t1.env,
        cwd=layout.work_cwd,
        supervisor=supervisor,
        timeout_seconds=min(15.0, deadline.check_work("1a_agent_read_prior")),
        secrets_to_redact=(t1.password,),
        expect_json=True,
    )
    if rc_rd != 0 or prior_read_json is None:
        raise MigrationError(f"1a_agent_read_prior_failed:rc_{rc_rd}")
    if not any(prior_marker in txt for txt in extract_assistant_final_texts(prior_read_json)):
        raise MigrationError("1a_prior_assistant_history_missing")

    rc_cg, _ocg, _ecg, before_cfg_json = run_kodex_cli(
        kodex,
        ["agent", "config", "get", "--agent", str(migrated_agent_id)],
        env=t1.env,
        cwd=layout.work_cwd,
        supervisor=supervisor,
        timeout_seconds=min(15.0, deadline.check_work("1a_config_get_before")),
        secrets_to_redact=(t1.password,),
    )
    if rc_cg != 0 or before_cfg_json is None:
        raise MigrationError(f"1a_config_get_before_failed:rc_{rc_cg}")
    before_cfg = parse_agent_config(before_cfg_json)
    run_id_short = ledger.run_id[:12]
    prior_cfg_errs = verify_prior_agent_config_baseline(
        before_cfg,
        expected_env_display_name=prior_seed_env_display_name(run_id_short, 1),
        storage_env_id=prior_seed_env_id(run_id_short, 1),
        expected_cwd="/prior/old/cwd/t1",
        expected_provider_id=f"prov-prior-t1-{run_id_short}",
        expected_model="smoke-model-a",
    )
    if prior_cfg_errs:
        raise MigrationError(f"1a_prior_config_mismatch:{prior_cfg_errs[0]}")

    # Rebind cwd onto new U2 enrolled environment via public CLI (NEVER post-hoc DB edits!).
    rc_cs, _ocs, _ecs, _ = run_kodex_cli(
        kodex,
        [
            "agent",
            "config",
            "set",
            "--agent",
            str(migrated_agent_id),
            "--cwd",
            f"{shared_handle.env_name}:{shared_handle.work_cwd}",
            "--resume",
            "false",
        ],
        env=t1.env,
        cwd=layout.work_cwd,
        supervisor=supervisor,
        timeout_seconds=min(15.0, deadline.check_work("1a_config_set_cwd")),
        secrets_to_redact=(t1.password,),
    )
    if rc_cs != 0:
        raise MigrationError(f"1a_config_set_cwd_failed:rc_{rc_cs}")

    rc_cg2, _ocg2, _ecg2, after_cfg_json = run_kodex_cli(
        kodex,
        ["agent", "config", "get", "--agent", str(migrated_agent_id)],
        env=t1.env,
        cwd=layout.work_cwd,
        supervisor=supervisor,
        timeout_seconds=min(15.0, deadline.check_work("1a_config_get_after")),
        secrets_to_redact=(t1.password,),
    )
    if rc_cg2 != 0 or after_cfg_json is None:
        raise MigrationError(f"1a_config_get_after_failed:rc_{rc_cg2}")
    after_cfg = parse_agent_config(after_cfg_json)

    # Submit continuation with DISTINCT prompt vs reply markers, wait for completed_success, verify AssistantMessage.Final!
    cont_prompt_marker = f"PROMPT_{secrets.token_hex(6)}"
    cont_reply_marker = f"REPLY_{secrets.token_hex(6)}"
    stub.state.enqueue("slot-a", StubTurnPlan(kind="normal", text_chunks=(f"migrated-reply-{cont_reply_marker}",)))
    rc_sub, _osub, _esub, _ = run_kodex_cli(
        kodex,
        ["agent", "submit", "--agent", str(migrated_agent_id), "--message", f"continue {cont_prompt_marker}"],
        env=t1.env,
        cwd=layout.work_cwd,
        supervisor=supervisor,
        timeout_seconds=min(20.0, deadline.check_work("1a_submit_continue")),
        secrets_to_redact=(t1.password,),
    )
    if rc_sub != 0:
        raise MigrationError(f"1a_submit_continue_failed:rc_{rc_sub}")

    cont_status = wait_agent_idle(
        kodex_bin=kodex,
        agent_id=migrated_agent_id,
        env=t1.env,
        cwd=layout.work_cwd,
        supervisor=supervisor,
        deadline=deadline,
        password=t1.password,
        stage="1a_continue_settle",
    )
    if cont_status.state_type != "completed_success":
        raise MigrationError(f"1a_continuation_not_completed_success:{cont_status.state_type}")

    rc_rd2, _ord2, _erd2, read_after_json = run_kodex_cli(
        kodex,
        ["agent", "read", "--agent", str(migrated_agent_id)],
        env=t1.env,
        cwd=layout.work_cwd,
        supervisor=supervisor,
        timeout_seconds=min(15.0, deadline.check_work("1a_read_after_continue")),
        secrets_to_redact=(t1.password,),
        expect_json=True,
    )
    if rc_rd2 != 0 or read_after_json is None:
        raise MigrationError(f"1a_read_after_continue_failed:rc_{rc_rd2}")

    rebind_errors = verify_post_start_cwd_rebind(
        before_config=before_cfg,
        after_config=after_cfg,
        expected_new_env=shared_handle.env_name,
        expected_new_cwd=str(shared_handle.work_cwd),
        continuation_read_payload=read_after_json,
        prior_marker=prior_marker,
        continuation_reply_marker=cont_reply_marker,
    )
    if rebind_errors:
        raise MigrationError(f"1a_rebind_failed:{rebind_errors[0]}")
    fence.record_step("post_start_read_and_config_set")

    # 5. Live-verified online contract.sql -> separate connection `migrate --verify-only --pg-pool-max-size 2`.
    old_exec, unsettled, pend_deps = _observe_contract_preconditions(
        pg, schema_name, timeout_seconds=min(15.0, deadline.check_work("1a_pre_contract_check"))
    )
    fence.assert_contract_allowed(
        old_executors_alive=old_exec,
        unsettled_responsibilities=unsettled,
        pending_dependencies=pend_deps,
    )
    _run_sql_bytes_verified(
        pg,
        sample_name="contract.sql",
        sql_bytes=contract_bytes,
        expected_sha256=mig.sample_file_sha256s["contract.sql"],
        schema=schema_name,
        timeout_seconds=min(20.0, deadline.check_work("1a_contract")),
    )
    fence.record_step("contract")

    target_backend.run_migrate(
        verify_only=True,
        pg_pool_max_size=2,
        timeout_seconds=min(30.0, deadline.check_work("1a_target_verify_only_exact")),
    )
    fence.record_step("target_verify_only_exact")

    rc_rd3, _ord3, _erd3, post_exact_json = run_kodex_cli(
        kodex,
        ["agent", "read", "--agent", str(migrated_agent_id)],
        env=t1.env,
        cwd=layout.work_cwd,
        supervisor=supervisor,
        timeout_seconds=min(15.0, deadline.check_work("1a_post_exact_reread")),
        secrets_to_redact=(t1.password,),
        expect_json=True,
    )
    if rc_rd3 != 0 or post_exact_json is None:
        raise MigrationError(f"1a_post_exact_reread_failed:rc_{rc_rd3}")
    final_texts = extract_assistant_final_texts(post_exact_json)
    if not any(prior_marker in t for t in final_texts) or not any(cont_reply_marker in t for t in final_texts):
        raise MigrationError("1a_post_exact_history_missing")
    fence.record_step("post_exact_reread")

    return Stage1AResult(
        migration_mode="a",
        backend=target_backend,
        shared_handle=shared_handle,
        migrated_agent_id=migrated_agent_id,
        t1_contrast_marker=t1_contrast,
        t2_contrast_marker=t2_contrast,
        executed_steps=tuple(fence.executed_steps),
        verification_limits=(
            "rmf38_sample_a_proves_same_version_private_table_cycle_only_not_real_version_edge",
        ),
    )
