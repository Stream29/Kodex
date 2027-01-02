#!/usr/bin/env python3
"""E2E40 R2a single black-box smoke entrypoint:

    python3 -I -B scripts/smoke/run.py local|1a|1b|1c|2a|2b --config /etc/kodex-smoke/<slot>.json [--wrap-systemd]

Also serves as systemd `ExecStopPost` ledger reclamation entrypoint against the SOLE trusted
slot ledger (never accepts an arbitrary ledger path):

    python3 -I -B scripts/smoke/run.py --reclaim-active-ledger --reclaim-mode <mode> --config /etc/kodex-smoke/<slot>.json

Closes P1-01..P1-05, P1-08, P1-10, P1-16, P2-01, and P2-02.
"""

from __future__ import annotations

import argparse
import json
import os
import secrets
import shutil
import subprocess
import sys
import time
from pathlib import Path
from typing import Any, Sequence

if __package__ in (None, ""):
    _smoke_dir = Path(__file__).resolve().parent
    _scripts_dir = _smoke_dir.parent
    if str(_scripts_dir) not in sys.path:
        sys.path.insert(0, str(_scripts_dir))
    from smoke import HARNESS_SPEC_ID, SYSTEMD_MANAGED_MODES, VALID_MODES
    from smoke.config import (
        ConfigError,
        SmokeConfig,
        build_clean_env,
        build_systemd_wrapper_env,
        compute_run_layout,
        detect_host_identity,
        load_readonly_config,
        validate_target_bin_path,
        verify_locked_tool_and_artifact_digests,
    )
    from smoke.ledger import (
        BlockedPrerequisiteError,
        DeadlineExceededError,
        LedgerError,
        LedgerStore,
        MonotonicDeadline,
        ProcessSupervisor,
        QuarantinedLedgerError,
        RunLedger,
        SingleSlotLock,
        assert_inside_systemd_service,
        build_systemd_transient_command,
        compute_effective_cleanup_remaining,
        create_owned_private_dir_exclusive,
        detect_host_boot_id,
        enforce_private_umask,
        generate_run_id,
        merge_errors,
        parse_systemctl_show_properties,
        probe_recorded_writers_dead,
        reconcile_unsettled_ledger,
        sanitize_error_code,
        verify_dir_reclaim_identity,
    )
    from smoke.lifecycle_smoke import run_stage_1b, wait_agent_idle
    from smoke.local_stack import (
        BackendProcess,
        PostgresHarness,
        RedisHarness,
        _BackgroundPipeDrainer,
        parse_and_verify_redeemed_auth_yml,
        parse_connect_unix_command,
        parse_environment_list_status,
        provision_shared_identity,
        run_kodex_cli,
        run_stage_1c,
    )
    from smoke.migration_smoke import (
        check_b_class_prerequisites,
        run_stage_1a,
        verify_all_jar_projection_directive,
    )
    from smoke.rolling_cluster import (
        check_2b_pre_allocation_gates,
        delete_verified_namespace_by_uid,
        run_stage_2b,
    )
    from smoke.static_gate import run_stage_2a
    from smoke.stub_server import LoopbackResponsesStub, SlotScriptState, StubModelSpec, StubTurnPlan
else:
    from . import HARNESS_SPEC_ID, SYSTEMD_MANAGED_MODES, VALID_MODES
    from .config import (
        ConfigError,
        SmokeConfig,
        build_clean_env,
        build_systemd_wrapper_env,
        compute_run_layout,
        detect_host_identity,
        load_readonly_config,
        validate_target_bin_path,
        verify_locked_tool_and_artifact_digests,
    )
    from .ledger import (
        BlockedPrerequisiteError,
        DeadlineExceededError,
        LedgerError,
        LedgerStore,
        MonotonicDeadline,
        ProcessSupervisor,
        QuarantinedLedgerError,
        RunLedger,
        SingleSlotLock,
        assert_inside_systemd_service,
        build_systemd_transient_command,
        compute_effective_cleanup_remaining,
        create_owned_private_dir_exclusive,
        detect_host_boot_id,
        enforce_private_umask,
        generate_run_id,
        merge_errors,
        parse_systemctl_show_properties,
        probe_recorded_writers_dead,
        reconcile_unsettled_ledger,
        sanitize_error_code,
        verify_dir_reclaim_identity,
    )
    from .lifecycle_smoke import run_stage_1b, wait_agent_idle
    from .local_stack import (
        BackendProcess,
        PostgresHarness,
        RedisHarness,
        _BackgroundPipeDrainer,
        parse_and_verify_redeemed_auth_yml,
        parse_connect_unix_command,
        parse_environment_list_status,
        provision_shared_identity,
        run_kodex_cli,
        run_stage_1c,
    )
    from .migration_smoke import (
        check_b_class_prerequisites,
        run_stage_1a,
        verify_all_jar_projection_directive,
    )
    from .rolling_cluster import (
        check_2b_pre_allocation_gates,
        delete_verified_namespace_by_uid,
        run_stage_2b,
    )
    from .static_gate import run_stage_2a
    from .stub_server import LoopbackResponsesStub, SlotScriptState, StubModelSpec, StubTurnPlan


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="run.py",
        description="E2E40 R2a lightweight black-box smoke harness (root-provisioned config only).",
    )
    parser.add_argument(
        "mode",
        nargs="?",
        choices=VALID_MODES,
        help="Smoke execution mode: local (shared 1A->1B->1C), 1a, 1b, 1c, 2a (offline static), or 2b (approved cluster).",
    )
    parser.add_argument(
        "--config",
        required=True,
        help="Absolute path inside /etc/kodex-smoke to root-owned read-only smoke config.",
    )
    parser.add_argument(
        "--reclaim-active-ledger",
        action="store_true",
        help="Reconcile and reclaim the sole trusted slot ledger (used by systemd ExecStopPost).",
    )
    parser.add_argument(
        "--reclaim-mode",
        choices=VALID_MODES,
        default=None,
        help="Original smoke mode for --reclaim-active-ledger (e.g. local or 2b).",
    )
    parser.add_argument(
        "--wrap-systemd",
        action="store_true",
        help="Wrap 1/2B execution in the fixed-allowlist systemd transient service.",
    )
    parser.add_argument(
        "--dry-run-validate",
        action="store_true",
        help="Read-only validation of host locks, tool/artifact digests, and ledger cleanliness (mutually exclusive with live/reclaim).",
    )
    return parser


def validate_cli_args(args: argparse.Namespace) -> str:
    """Enforce mutual exclusion between `--dry-run-validate`, `--wrap-systemd`, and `--reclaim-active-ledger` (P1-02)."""
    if args.dry_run_validate and (args.wrap_systemd or args.reclaim_active_ledger):
        raise ConfigError("dry_run_validate_mutually_exclusive_with_wrap_and_reclaim")
    if args.reclaim_active_ledger and args.wrap_systemd:
        raise ConfigError("reclaim_mutually_exclusive_with_wrap")
    if args.reclaim_active_ledger:
        if args.reclaim_mode is None:
            raise ConfigError("reclaim_requires_reclaim_mode")
        if args.mode is not None:
            raise ConfigError("reclaim_forbids_positional_mode")
        return str(args.reclaim_mode)
    if args.reclaim_mode is not None:
        raise ConfigError("reclaim_mode_requires_reclaim_active_ledger")
    if args.mode is None:
        raise ConfigError("missing_execution_mode")
    return str(args.mode)


def check_pre_allocation_gates(
    cfg: SmokeConfig,
    mode: str,
    *,
    executing_operator: str | None = None,
) -> None:
    """Zero-side-effect prerequisite gates executed BEFORE any directory, PG, Redis, stub, or K8s allocation (P1-12/P1-15)."""
    if mode in ("local", "1a") and cfg.migration is not None and cfg.migration.mode == "b":
        ok_b, b_missing = check_b_class_prerequisites(cfg.migration, cfg.postgres)
        if not ok_b:
            raise BlockedPrerequisiteError(f"b_class_prerequisites_missing:{b_missing[0]}")
        if cfg.migration.b_projection_dir is not None and cfg.target_jar is not None:
            directive_file = cfg.migration.b_projection_dir / "directive.json"
            if not directive_file.is_file():
                raise BlockedPrerequisiteError("b_class_directive_missing")
            try:
                doc = json.loads(directive_file.read_text(encoding="utf-8"))
            except (OSError, json.JSONDecodeError) as exc:
                raise BlockedPrerequisiteError("b_class_directive_invalid_json") from exc
            dir_errs = verify_all_jar_projection_directive(
                doc,
                expected_jar_sha256=cfg.target_jar.sha256,
                expected_role="all",
                projection_is_readonly=not os.access(cfg.migration.b_projection_dir, os.W_OK),
            )
            if dir_errs:
                raise BlockedPrerequisiteError(f"b_class_directive_invalid:{dir_errs[0]}")
        raise BlockedPrerequisiteError("b_class_not_enabled_for_execution_without_verified_bundle_contract")

    if mode == "2b" and cfg.rolling_cluster is not None:
        check_2b_pre_allocation_gates(
            cfg.rolling_cluster,
            private_root=cfg.private_root,
            executing_operator=executing_operator,
        )


def _make_writer_stop_verifier(
    cfg: SmokeConfig,
    *,
    supervisor: ProcessSupervisor,
    current_pid: int,
    is_prior_run: bool,
    local_writers_stopped: bool = True,
    deadline: MonotonicDeadline,
    cleanup_started: float,
) -> Any:
    """Prove original executor, child process groups, systemd unit, and PG writers have all stopped (P1-04)."""

    def _verify(ledger: RunLedger) -> tuple[bool, str]:
        abs_cleanup_deadline = min(deadline.cleanup_deadline, cleanup_started + deadline.cleanup_seconds)
        if not local_writers_stopped or supervisor.live_children_count() > 0:
            return False, "writers_still_alive_skipping_destructive_reclaim"
        pids_dead, pid_errs = probe_recorded_writers_dead(ledger, current_pid=current_pid)
        if not pids_dead:
            return False, pid_errs[0]
        if is_prior_run and cfg.systemctl_tool is not None and ledger.systemd_unit:
            rem = deadline.remaining_cleanup(cleanup_started)
            if rem <= 0.0:
                return False, "cleanup_deadline_exceeded"
            rc, out, _err = supervisor.run_bounded(
                [
                    str(cfg.systemctl_tool.path),
                    "--user",
                    "show",
                    ledger.systemd_unit,
                    "--property=ActiveState,MainPID,InvocationID",
                ],
                env=build_systemd_wrapper_env(),
                cwd=cfg.private_root,
                timeout_seconds=min(5.0, rem),
                deadline_at=abs_cleanup_deadline,
            )
            if rc != 0:
                return False, "systemctl_show_failed"
            props = parse_systemctl_show_properties(out)
            my_inv = os.environ.get("INVOCATION_ID", "")
            unit_inv = props.get("InvocationID", "")
            if props.get("ActiveState") in ("active", "activating", "deactivating") and unit_inv != my_inv:
                return False, "systemd_unit_still_active_for_prior_run"
        if ledger.mode in ("local", "1a", "1b", "1c") and cfg.postgres is not None and cfg.psql_tool is not None:
            rem = deadline.remaining_cleanup(cleanup_started)
            if rem <= 0.0:
                return False, "cleanup_deadline_exceeded"
            base_env = build_clean_env(
                None,
                home_dir=cfg.private_root,
                kodex_home=cfg.private_root,
                auth_config=cfg.private_root / "reclaim_auth.yml",
                xdg_config=cfg.private_root,
                xdg_cache=cfg.private_root,
                xdg_data=cfg.private_root,
                tmp_dir=cfg.private_root,
                role="psql",
                allow_insecure_loopback=False,
            )
            pg = PostgresHarness(
                cfg.postgres,
                psql_path=cfg.psql_tool.path,
                base_env=base_env,
                cwd=cfg.private_root,
                supervisor=supervisor,
            )
            pg_ok, pg_reason = pg.verify_no_other_writers(timeout_seconds=min(10.0, rem), deadline_at=abs_cleanup_deadline)
            if not pg_ok:
                return False, pg_reason
        return True, "writers_verified_stopped"

    return _verify


def _ensure_ledger_owned_tls_root(
    cfg: SmokeConfig,
    ledger: RunLedger,
    store: LedgerStore,
) -> Path:
    """Return a verified ledger-tracked directory (`tmp-<r>` or `reclaim-tls-<r>`) for 2B reclaim TLS material (P1-05)."""
    layout = compute_run_layout(cfg.private_root, ledger.run_id)
    reclaim_tls_dir = cfg.private_root / f"reclaim-tls-{ledger.run_id}"
    allowed_names = frozenset({layout.run_root.name, layout.tmp_dir.name, layout.target_bin_dir.name, reclaim_tls_dir.name})

    # Prefer existing acquired & verified `private_tmp_dir` (`tmp-<r>`) or `reclaim_tls_dir`.
    for candidate_id, candidate_path in (
        ("private_tmp_dir", layout.tmp_dir),
        ("reclaim_tls_dir", reclaim_tls_dir),
    ):
        existing = next((r for r in ledger.resources if r.entry_id == candidate_id), None)
        if existing is not None and existing.status == "ACQUIRED" and candidate_path.is_dir():
            ok_dir, _reason = verify_dir_reclaim_identity(
                existing,
                ledger_run_id=ledger.run_id,
                ledger_owner_uid=ledger.owner_uid,
                private_root=cfg.private_root,
                expected_exact_dir_names=allowed_names,
            )
            if ok_dir:
                return candidate_path

    # Otherwise register a fresh ledger-owned `reclaim-tls-<r>` directory BEFORE writing any TLS private key!
    marker = f"kodex-e2e40:dir:{ledger.run_id}:reclaim_tls_dir"
    if any(r.entry_id == "reclaim_tls_dir" for r in ledger.resources):
        raise LedgerError("reclaim_tls_dir_unverified_existing_entry")
    store.record_intent(
        ledger,
        entry_id="reclaim_tls_dir",
        kind="private_dir",
        target_endpoint="localfs",
        name=str(reclaim_tls_dir),
        intent="create_reclaim_tls_dir",
        ownership_marker=marker,
    )
    dev_ino, extra_id = create_owned_private_dir_exclusive(
        reclaim_tls_dir,
        private_root=cfg.private_root,
        expected_uid=ledger.owner_uid,
        marker=marker,
    )
    store.record_acquired(ledger, "reclaim_tls_dir", oid_or_uid=dev_ino, extra_identity=extra_id)
    return reclaim_tls_dir


def _make_reclaimer(
    cfg: SmokeConfig,
    store: LedgerStore,
    supervisor: ProcessSupervisor,
    *,
    deadline: MonotonicDeadline,
    cleanup_started: float,
) -> Any:
    """Shared idempotent ownership-verified reclaimer governed by ONE un-extendable absolute deadline (P1-04/P1-05/P1-06)."""
    pg_harness: PostgresHarness | None = None
    redis_harness: RedisHarness | None = None
    abs_cleanup_deadline = min(deadline.cleanup_deadline, cleanup_started + deadline.cleanup_seconds)

    def _get_pg() -> PostgresHarness:
        nonlocal pg_harness
        if pg_harness is None:
            assert cfg.postgres is not None and cfg.psql_tool is not None
            base_env = build_clean_env(
                None,
                home_dir=cfg.private_root,
                kodex_home=cfg.private_root,
                auth_config=cfg.private_root / "reclaim_auth.yml",
                xdg_config=cfg.private_root,
                xdg_cache=cfg.private_root,
                xdg_data=cfg.private_root,
                tmp_dir=cfg.private_root,
                role="psql",
                allow_insecure_loopback=False,
            )
            pg_harness = PostgresHarness(
                cfg.postgres,
                psql_path=cfg.psql_tool.path,
                base_env=base_env,
                cwd=cfg.private_root,
                supervisor=supervisor,
            )
        return pg_harness

    def _get_redis() -> RedisHarness:
        nonlocal redis_harness
        if redis_harness is None:
            assert cfg.redis is not None
            redis_harness = RedisHarness(cfg.redis)
        return redis_harness

    def _reclaim(ledger: RunLedger, entry: Any) -> tuple[bool, str]:
        # P1-04: Strictly enforce ONE shared absolute cleanup deadline — NEVER restart or extend!
        rem = deadline.check_cleanup(f"reclaim:{entry.entry_id}", cleanup_started)
        if entry.kind == "pg_aux_schema":
            # P1-06: B-class migration is NOT delivered; unconditionally refuse any `pg_aux_schema` auto-drop regardless of config booleans!
            return False, "pg_aux_schema_disabled_b_undelivered"
        if entry.kind == "pg_schema":
            if cfg.postgres is None or cfg.psql_tool is None:
                return False, "pg_config_unavailable_for_reclaim"
            return _get_pg().drop_verified_schema(
                ledger,
                entry.entry_id,
                timeout_seconds=min(30.0, rem),
                deadline_at=abs_cleanup_deadline,
                allow_b_aux_schemas=False,
                approved_b_aux_schemas=None,
            )

        if entry.kind == "redis_family":
            if cfg.redis is None:
                return False, "redis_config_unavailable_for_reclaim"
            rh = _get_redis()
            try:
                return rh.cleanup_and_verify_empty(
                    ledger,
                    entry_id=entry.entry_id,
                    ttl_wait_seconds=min(35.0, rem),
                    deadline_at=abs_cleanup_deadline,
                )
            finally:
                rh.close()

        if entry.kind in ("private_dir", "target_bin"):
            layout = compute_run_layout(cfg.private_root, ledger.run_id)
            reclaim_tls_name = f"reclaim-tls-{ledger.run_id}"
            allowed_names = frozenset({layout.run_root.name, layout.tmp_dir.name, layout.target_bin_dir.name, reclaim_tls_name})
            ok, reason = verify_dir_reclaim_identity(
                entry,
                ledger_run_id=ledger.run_id,
                ledger_owner_uid=ledger.owner_uid,
                private_root=cfg.private_root,
                expected_exact_dir_names=allowed_names,
            )
            if not ok:
                return False, reason
            target = Path(entry.name)
            if deadline.remaining_cleanup(cleanup_started) <= 0.0:
                return False, "cleanup_deadline_exceeded"
            if target.exists():
                shutil.rmtree(target, ignore_errors=False)
            if deadline.remaining_cleanup(cleanup_started) <= 0.0:
                return False, "cleanup_deadline_exceeded"
            return (not target.exists()), "dir_removed"

        if entry.kind == "k8s_namespace":
            if cfg.rolling_cluster is None:
                return False, "rolling_cluster_config_unavailable"
            tls_dir = _ensure_ledger_owned_tls_root(cfg, ledger, store)
            return delete_verified_namespace_by_uid(
                rc_spec=cfg.rolling_cluster,
                ledger=ledger,
                entry_id=entry.entry_id,
                timeout_seconds=min(60.0, rem),
                deadline_at=abs_cleanup_deadline,
                tls_work_root=tls_dir,
            )

        return False, "unsupported_resource_kind"

    return _reclaim


def build_standalone_1c_tenant_spawn_argv(
    *,
    marker: str,
    provider_id: str,
    model_id: str,
    env_name: str,
    work_cwd: Path,
) -> list[str]:
    """Build standalone 1C `session spawn` argv ALWAYS binding explicit visible `--cwd <env>:<path>` (closes P1-10)."""
    if not env_name or not env_name.strip():
        raise ValueError("1c_seed_missing_tenant_env_name")
    if not work_cwd.is_absolute():
        raise ValueError("1c_seed_work_cwd_not_absolute")
    return [
        "session",
        "spawn",
        "--name",
        f"contrast-{marker}",
        "--cwd",
        f"{env_name.strip()}:{work_cwd}",
        "--provider",
        provider_id,
        "--model",
        model_id,
        "--reasoning-effort",
        "medium",
        "--message",
        f"seed {marker}",
    ]


def _seed_dual_tenant_contrast_for_standalone_1c(
    *,
    handle: Any,
    stub: LoopbackResponsesStub,
    stub_api_key: str,
    supervisor: ProcessSupervisor,
    deadline: MonotonicDeadline,
) -> tuple[str, str]:
    """Create two independent visible non-empty Agent sessions for standalone `1c` (each tenant has own env, P1-10)."""
    kodex = handle.installed_kodex_bin
    model_a = stub.state.models_for_slot("slot-a")[0].model_id
    markers: list[str] = []

    # Tenant 2 MUST enroll its own independent visible `--scope user` environment & workspace so `AgentCreation.kt` accepts `--cwd`!
    t2 = handle.tenant2
    t2_env_name = f"smoke-t2-env-{secrets.token_hex(4)}"
    t2_work_cwd = t2.home_dir.parent / "workspace"
    t2_work_cwd.mkdir(mode=0o700, exist_ok=True)
    os.chmod(t2_work_cwd, 0o700)

    rc_c2, _oc2, _ec2, conn2_json = run_kodex_cli(
        kodex,
        ["environment", "connect", "--scope", "user", "--name", t2_env_name, "--foreground"],
        env=t2.env,
        cwd=t2_work_cwd,
        supervisor=supervisor,
        timeout_seconds=min(20.0, deadline.check_work("1c_t2_env_connect")),
        secrets_to_redact=(t2.password,),
        expect_json=True,
    )
    if rc_c2 != 0 or conn2_json is None:
        raise RuntimeError(f"1c_t2_env_connect_failed:rc_{rc_c2}")
    res2_obj = conn2_json.get("result") if isinstance(conn2_json.get("result"), dict) else conn2_json
    parsed_cmd2 = parse_connect_unix_command(
        str(res2_obj.get("unix_command") or ""),
        handle.backend_url,
        expected_name=t2_env_name,
        expected_scope=None,
        require_foreground=True,
    )

    t2_daemon = supervisor.register(
        subprocess.Popen(
            [
                str(kodex),
                "daemon",
                "enroll",
                "--backend-url",
                handle.backend_url,
                "--token",
                parsed_cmd2.token,
                "--scope",
                "user",
                "--name",
                t2_env_name,
                "--foreground",
                "--allow-insecure-local",
            ],
            cwd=str(t2_work_cwd),
            env=t2.env,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
    )
    assert t2_daemon.stdout is not None
    t2_drainer = _BackgroundPipeDrainer(t2_daemon.stdout)

    try:
        while True:
            deadline.check_work("1c_t2_wait_online")
            if t2_daemon.poll() is not None:
                raise RuntimeError(f"1c_t2_daemon_exited_early:rc_{t2_daemon.returncode}")
            rc_l2, _ol2, _el2, env_list2 = run_kodex_cli(
                kodex,
                ["environment", "list"],
                env=t2.env,
                cwd=t2_work_cwd,
                supervisor=supervisor,
                timeout_seconds=min(10.0, deadline.check_work("1c_t2_env_list")),
                secrets_to_redact=(t2.password, parsed_cmd2.token),
                expect_json=True,
            )
            if rc_l2 == 0 and env_list2 is not None and parse_environment_list_status(env_list2, t2_env_name) == "online":
                break
            time.sleep(0.25)

        t2_auth_errs, _t2_eid = parse_and_verify_redeemed_auth_yml(
            t2.auth_config.read_text(encoding="utf-8"),
            expected_backend_url=handle.backend_url,
            expected_env_name=t2_env_name,
        )
        if t2_auth_errs:
            raise RuntimeError(f"1c_t2_auth_yml_invalid:{t2_auth_errs[0]}")

        tenant_specs = (
            (1, handle.tenant1, handle.env_name, handle.work_cwd),
            (2, t2, t2_env_name, t2_work_cwd),
        )
        for idx, tenant, t_env_name, t_cwd in tenant_specs:
            marker = f"T{idx}_SQL_CONTRAST_{secrets.token_hex(6)}"
            markers.append(marker)
            rc_p, _op, _ep, p_json = run_kodex_cli(
                kodex,
                ["llm", "add-codex-api", "--label", f"c1-prov-t{idx}-{secrets.token_hex(4)}", "--base-url", stub.base_url("slot-a"), "--stdin"],
                env=tenant.env,
                cwd=t_cwd,
                supervisor=supervisor,
                stdin_text=stub_api_key + "\n",
                timeout_seconds=min(15.0, deadline.check_work(f"1c_seed_prov_t{idx}")),
                secrets_to_redact=(tenant.password, stub_api_key),
            )
            if rc_p != 0 or p_json is None:
                raise RuntimeError(f"1c_seed_add_provider_failed:t{idx}")
            pid = str((p_json.get("result") or p_json).get("id") or "")
            stub.state.enqueue("slot-a", StubTurnPlan(kind="normal", text_chunks=(f"contrast-reply-{marker}",)))
            spawn_argv = build_standalone_1c_tenant_spawn_argv(
                marker=marker,
                provider_id=pid,
                model_id=model_a,
                env_name=t_env_name,
                work_cwd=t_cwd,
            )
            rc_s, _os, _es, s_json = run_kodex_cli(
                kodex,
                spawn_argv,
                env=tenant.env,
                cwd=t_cwd,
                supervisor=supervisor,
                timeout_seconds=min(20.0, deadline.check_work(f"1c_seed_spawn_t{idx}")),
                secrets_to_redact=(tenant.password,),
            )
            if rc_s != 0 or s_json is None:
                raise RuntimeError(f"1c_seed_spawn_failed:t{idx}")
            aid = int((s_json.get("result") or s_json)["agent_id"])
            wait_agent_idle(
                kodex_bin=kodex,
                agent_id=aid,
                env=tenant.env,
                cwd=t_cwd,
                supervisor=supervisor,
                deadline=deadline,
                password=tenant.password,
                stage=f"1c_seed_idle_t{idx}",
            )
    finally:
        if t2_daemon.poll() is None:
            t2_daemon.terminate()
            try:
                t2_daemon.wait(timeout=5.0)
            except subprocess.TimeoutExpired:
                t2_daemon.kill()
                t2_daemon.wait(timeout=2.0)
        t2_drainer.join(timeout_seconds=2.0)
    return markers[0], markers[1]


def main(argv: Sequence[str] | None = None) -> int:
    enforce_private_umask()
    parser = build_arg_parser()
    args = parser.parse_args(argv)

    if sys.version_info < (3, 11):
        sys.stderr.write(f"Error: {HARNESS_SPEC_ID} requires Python 3.11+.\n")
        return 4

    started = time.monotonic()
    supervisor = ProcessSupervisor()
    versions: dict[str, str] = {}
    stage = "init"
    primary_error: BaseException | None = None
    cleanup_errors: list[str] = []
    residuals: list[str] = []
    verification_limits: list[str] = []
    collected_secrets: list[str] = []
    target_ms = 90_000
    run_id = generate_run_id()
    mode = "local"
    dry_run_only = bool(args.dry_run_validate)

    try:
        mode = validate_cli_args(args)
        config_path = Path(args.config)
        host_id_obj = detect_host_identity()
        cfg = load_readonly_config(config_path, mode, host_identity=host_id_obj, enforce_host_match=True)
        budget = cfg.budgets[mode]
        target_ms = budget.target_seconds * 1000
        if cfg.target_jar:
            versions["target_jar"] = cfg.target_jar.version
        if cfg.target_native_cli:
            versions["target_cli"] = cfg.target_native_cli.version

        # P1-01: Verify ALL locked tool/artifact/isolation-proof SHA-256 digests BEFORE touching ANY resource!
        stage = "verify_locked_digests"
        verify_locked_tool_and_artifact_digests(cfg, mode)

        ledger_path = cfg.private_root / "active-ledger.json"
        store = LedgerStore(ledger_path)

        # 1. Read-only `--dry-run-validate` (mutually exclusive with live/wrap/reclaim; checks unsettled ledger!).
        if args.dry_run_validate:
            stage = "dry_run_validate"
            if store.exists():
                residuals.append("unsettled_ledger_present")
                primary_error = QuarantinedLedgerError("unsettled_ledger_blocks_slot")
            outcome = merge_errors(
                run_id=run_id,
                mode=mode,
                stage=stage,
                duration_ms=int((time.monotonic() - started) * 1000),
                target_ms=target_ms,
                versions=versions,
                primary_error=primary_error,
                cleanup_errors=(),
                residuals=residuals,
                verification_limits=("dry_run_validate_only_no_live_stack_executed",),
                dry_run_only=True,
            )
            sys.stdout.write(json.dumps(outcome.to_dict(), ensure_ascii=False) + "\n")
            return outcome.exit_code

        # 2. ExecStopPost `--reclaim-active-ledger` against the SOLE trusted slot ledger with original mode (P1-02/P1-04).
        if args.reclaim_active_ledger:
            stage = "reclaim_active_ledger"
            assert cfg.systemctl_tool is not None
            reclaim_unit, reclaim_managed_r = assert_inside_systemd_service(
                mode,
                cfg.systemd_unit_prefix,
                systemctl_path=cfg.systemctl_tool.path,
                supervisor=supervisor,
                cwd=cfg.private_root,
                expected_runtime_max_seconds=budget.total_deadline_seconds,
                expected_python_executable=Path(sys.executable),
                expected_run_py_path=Path(__file__).resolve(),
                expected_config_path=config_path,
            )
            _ = reclaim_unit
            reclaim_started = time.monotonic()
            with SingleSlotLock(cfg.private_root):
                if not store.exists():
                    retired, errs = True, []
                else:
                    # P1-04: ExecStopPost MUST share the original run's cleanup budget from ledger (never grant a fresh full budget!).
                    peek_ledger = store.load(
                        expected_host_id=host_id_obj.hostname,
                        expected_owner_uid=host_id_obj.uid,
                        expected_mode=mode,
                        expected_unit_prefix=cfg.systemd_unit_prefix,
                        expected_run_id=reclaim_managed_r,
                    )
                    reclaim_boot_id = detect_host_boot_id()
                    eff_cleanup_secs, budget_err = compute_effective_cleanup_remaining(
                        peek_ledger,
                        local_remaining_seconds=budget.cleanup_deadline_seconds,
                        now_monotonic=reclaim_started,
                        current_boot_id=reclaim_boot_id,
                        enforce_shared_run_budget=True,
                    )
                    if budget_err is not None:
                        peek_ledger.cleanup_budget_exhausted = True
                        store.mark_quarantined(peek_ledger, None, budget_err)
                        retired, errs = False, [budget_err]
                    else:
                        reclaim_deadline = MonotonicDeadline(
                            target_seconds=eff_cleanup_secs,
                            work_seconds=eff_cleanup_secs,
                            cleanup_seconds=eff_cleanup_secs,
                        )
                        retired, errs = reconcile_unsettled_ledger(
                            store,
                            _make_reclaimer(cfg, store, supervisor, deadline=reclaim_deadline, cleanup_started=reclaim_started),
                            expected_host_id=host_id_obj.hostname,
                            expected_owner_uid=host_id_obj.uid,
                            expected_mode=mode,
                            expected_unit_prefix=cfg.systemd_unit_prefix,
                            expected_run_id=reclaim_managed_r,
                            verify_writers_stopped=_make_writer_stop_verifier(
                                cfg,
                                supervisor=supervisor,
                                current_pid=os.getpid(),
                                is_prior_run=False,
                                local_writers_stopped=True,
                                deadline=reclaim_deadline,
                                cleanup_started=reclaim_started,
                            ),
                            cleanup_deadline_fn=lambda: reclaim_deadline.remaining_cleanup(reclaim_started),
                            enforce_shared_cleanup_budget=True,
                            current_boot_id=reclaim_boot_id,
                        )
            if not retired:
                residuals.extend(errs)
                primary_error = QuarantinedLedgerError("unsettled_ledger_reclaim_failed")
            outcome = merge_errors(
                run_id=reclaim_managed_r or run_id,
                mode=mode,
                stage=stage,
                duration_ms=int((time.monotonic() - started) * 1000),
                target_ms=target_ms,
                versions=versions,
                primary_error=primary_error,
                cleanup_errors=cleanup_errors,
                residuals=residuals,
            )
            sys.stdout.write(json.dumps(outcome.to_dict(), ensure_ascii=False) + "\n")
            return outcome.exit_code

        # P1-12/P1-15: Zero-side-effect pre-allocation gates MUST block BEFORE slot/dir/PG/Redis/stub/K8s!
        stage = "pre_allocation_gates"
        check_pre_allocation_gates(cfg, mode, executing_operator=host_id_obj.username)

        # 3. Outer `--wrap-systemd`: generates fresh `r` ONCE, passes clean minimal env & explicit cwd (P1-01/P1-02).
        if args.wrap_systemd and mode in SYSTEMD_MANAGED_MODES:
            assert cfg.systemd_run_tool is not None
            fresh_r = generate_run_id()
            cmd = build_systemd_transient_command(
                systemd_run_path=cfg.systemd_run_tool.path,
                unit_prefix=cfg.systemd_unit_prefix,
                mode=mode,
                run_id=fresh_r,
                runtime_max_seconds=budget.total_deadline_seconds,
                python_executable=Path(sys.executable),
                run_py_path=Path(__file__).resolve(),
                config_path=config_path,
            )
            completed = subprocess.run(
                cmd,
                cwd=str(cfg.private_root),
                env=build_systemd_wrapper_env(),
                check=False,
            )
            return completed.returncode

        deadline = MonotonicDeadline(
            target_seconds=budget.target_seconds,
            work_seconds=budget.work_deadline_seconds,
            cleanup_seconds=budget.cleanup_deadline_seconds,
        )

        # 4. Mode 2A: offline static gate inside exclusive single-slot lock (closes P1-14 & P2-01 concurrent rm race!).
        if mode == "2a":
            stage = "2a_static_gate"
            with SingleSlotLock(cfg.private_root):
                supervisor.install_signal_handlers()
                try:
                    res_2a = run_stage_2a(cfg=cfg, supervisor=supervisor, deadline=deadline, run_id=run_id)
                    verification_limits.extend(res_2a.get("verification_limits", ()))
                finally:
                    supervisor.set_on_register(None)
                    supervisor.restore_signal_handlers()
                    cleanup_errors.extend(supervisor.terminate_all(grace_seconds=min(5.0, deadline.remaining_cleanup())))
        else:
            # 5. Layer 1 & 2B: verify real systemd transient service (cgroup + systemctl show) & obtain managed `r`!
            assert cfg.systemctl_tool is not None
            systemd_unit, managed_run_id = assert_inside_systemd_service(
                mode,
                cfg.systemd_unit_prefix,
                systemctl_path=cfg.systemctl_tool.path,
                supervisor=supervisor,
                cwd=cfg.private_root,
                expected_runtime_max_seconds=budget.total_deadline_seconds,
                expected_python_executable=Path(sys.executable),
                expected_run_py_path=Path(__file__).resolve(),
                expected_config_path=config_path,
            )
            assert managed_run_id is not None
            run_id = managed_run_id

            with SingleSlotLock(cfg.private_root):
                stage = "reconcile_previous_ledger"
                pre_reclaim_start = time.monotonic()
                retired, prev_errs = reconcile_unsettled_ledger(
                    store,
                    _make_reclaimer(cfg, store, supervisor, deadline=deadline, cleanup_started=pre_reclaim_start),
                    expected_host_id=host_id_obj.hostname,
                    expected_owner_uid=host_id_obj.uid,
                    expected_unit_prefix=cfg.systemd_unit_prefix,
                    verify_writers_stopped=_make_writer_stop_verifier(
                        cfg,
                        supervisor=supervisor,
                        current_pid=os.getpid(),
                        is_prior_run=True,
                        local_writers_stopped=True,
                        deadline=deadline,
                        cleanup_started=pre_reclaim_start,
                    ),
                    cleanup_deadline_fn=lambda: deadline.remaining_cleanup(pre_reclaim_start),
                )
                if not retired:
                    residuals.extend(prev_errs)
                    raise QuarantinedLedgerError("previous_ledger_quarantined")

                run_boot_id = detect_host_boot_id()
                init_now_u = time.time()
                ledger = RunLedger(
                    run_id=run_id,
                    mode=mode,
                    host_id=host_id_obj.hostname,
                    owner_uid=host_id_obj.uid,
                    systemd_unit=systemd_unit,
                    state="INTENT",
                    executor_pid=os.getpid(),
                    cleanup_boot_id=run_boot_id or None,
                    cleanup_deadline_monotonic=deadline.cleanup_deadline,
                    cleanup_deadline_epoch_utc=init_now_u + float(budget.total_deadline_seconds),
                    cleanup_recorded_epoch_utc=init_now_u,
                    cleanup_budget_exhausted=False,
                )
                store.save_atomic(ledger)

                def _persist_child_pgid(pgid: int) -> None:
                    # P1-03/P1-04: NEVER swallow PGID persistence failure! Stop work & quarantine immediately.
                    if pgid not in ledger.child_pgids:
                        ledger.child_pgids.append(pgid)
                        try:
                            store.save_atomic(ledger)
                        except Exception as exc:
                            ledger.state = "QUARANTINED"
                            ledger.quarantine_reason = "child_pgid_persist_failed"
                            raise LedgerError("child_pgid_persist_failed") from exc

                supervisor.set_on_register(_persist_child_pgid)
                supervisor.install_signal_handlers()

                stub: LoopbackResponsesStub | None = None
                backend: BackendProcess | None = None
                pg_harness: PostgresHarness | None = None
                redis_harness: RedisHarness | None = None

                try:
                    layout = compute_run_layout(cfg.private_root, run_id)

                    # Exclusively create & register ALL THREE direct-sibling private directories (closes P1-03 & P1-08).
                    for eid, kind, dpath in (
                        ("private_run_dir", "private_dir", layout.run_root),
                        ("private_tmp_dir", "private_dir", layout.tmp_dir),
                        ("private_target_bin", "target_bin", layout.target_bin_dir),
                    ):
                        marker = f"kodex-e2e40:dir:{run_id}:{eid}"
                        store.record_intent(
                            ledger,
                            entry_id=eid,
                            kind=kind,
                            target_endpoint="localfs",
                            name=str(dpath),
                            intent=f"create_{kind}",
                            ownership_marker=marker,
                        )
                        dev_ino, extra_id = create_owned_private_dir_exclusive(
                            dpath,
                            private_root=cfg.private_root,
                            expected_uid=host_id_obj.uid,
                            marker=marker,
                        )
                        store.record_acquired(ledger, eid, oid_or_uid=dev_ino, extra_identity=extra_id)

                    for sub in ("home", "kodex_home", "xdg_config", "xdg_cache", "xdg_data", "jvm_home", "jvm_tmp", "workspace"):
                        os.mkdir(str(layout.run_root / sub), 0o700)

                    if mode == "2b":
                        stage = "2b_rolling_cluster"
                        cluster_env = build_clean_env(
                            None,
                            home_dir=layout.run_root / "home",
                            kodex_home=layout.run_root / "kodex_home",
                            auth_config=layout.run_root / "kodex_home" / "auth.yml",
                            xdg_config=layout.run_root / "xdg_config",
                            xdg_cache=layout.run_root / "xdg_cache",
                            xdg_data=layout.run_root / "xdg_data",
                            tmp_dir=layout.tmp_dir,
                            role="cluster_2b",
                            allow_insecure_loopback=False,
                        )
                        res_2b = run_stage_2b(
                            cfg=cfg,
                            ledger=ledger,
                            store=store,
                            clean_env=cluster_env,
                            cwd=layout.work_cwd,
                            tls_work_root=layout.tmp_dir,
                            executing_operator=host_id_obj.username,
                            supervisor=supervisor,
                            deadline=deadline,
                        )
                        verification_limits.extend(res_2b.get("verification_limits", ()))
                    else:
                        assert cfg.postgres is not None and cfg.redis is not None
                        assert cfg.psql_tool is not None and cfg.java_tool is not None and cfg.target_jar is not None

                        validate_target_bin_path(
                            layout.target_bin_dir,
                            layout.tmp_dir,
                            cfg.private_root,
                            expected_uid=cfg.allowed_uid,
                            check_fs=True,
                        )
                        base_env = build_clean_env(
                            None,
                            home_dir=layout.run_root / "home",
                            kodex_home=layout.run_root / "kodex_home",
                            auth_config=layout.run_root / "kodex_home" / "auth.yml",
                            xdg_config=layout.run_root / "xdg_config",
                            xdg_cache=layout.run_root / "xdg_cache",
                            xdg_data=layout.run_root / "xdg_data",
                            tmp_dir=layout.tmp_dir,
                            role="stub",
                            allow_insecure_loopback=False,
                        )

                        stage = "u1_verify_pg_and_redis"
                        pg_harness = PostgresHarness(
                            cfg.postgres,
                            psql_path=cfg.psql_tool.path,
                            base_env=base_env,
                            cwd=layout.work_cwd,
                            supervisor=supervisor,
                        )
                        collected_secrets.extend(pg_harness.secrets)
                        pg_harness.verify_instance_and_roles(timeout_seconds=min(20.0, deadline.check_work(stage)))
                        schema_name, _schema_oid = pg_harness.create_isolated_schema(
                            ledger,
                            store,
                            host_id=host_id_obj.hostname,
                            timeout_seconds=min(20.0, deadline.check_work(stage)),
                        )

                        redis_harness = RedisHarness(cfg.redis)
                        collected_secrets.extend(redis_harness.secrets)
                        redis_harness.verify_and_register(ledger, store)

                        stub_api_key = f"sk-smoke-{secrets.token_hex(12)}"
                        collected_secrets.append(stub_api_key)
                        slot_state = SlotScriptState(
                            {
                                "slot-a": [StubModelSpec("smoke-model-a")],
                                "slot-b": [StubModelSpec("smoke-model-b")],
                            },
                            strict_queue=True,
                        )
                        stub = LoopbackResponsesStub(slot_state, expected_api_key=stub_api_key)
                        stub.start()

                        t1_user = f"smoke_u1_{run_id[:8]}"
                        t2_user = f"smoke_u2_{run_id[:8]}"
                        t1_pass = f"Pass1-{secrets.token_hex(12)}"
                        t2_pass = f"Pass2-{secrets.token_hex(12)}"
                        collected_secrets.extend((t1_pass, t2_pass))
                        t1_contrast_marker: str | None = None
                        t2_contrast_marker: str | None = None

                        if mode in ("local", "1a"):
                            stage = "1a_migration"
                            res_1a = run_stage_1a(
                                cfg=cfg,
                                pg=pg_harness,
                                stub=stub,
                                stub_api_key=stub_api_key,
                                ledger=ledger,
                                store=store,
                                schema_name=schema_name,
                                layout=layout,
                                base_env=base_env,
                                supervisor=supervisor,
                                deadline=deadline,
                                redis_password=redis_harness.password,
                                tenant1_user=t1_user,
                                tenant1_pass=t1_pass,
                                tenant2_user=t2_user,
                                tenant2_pass=t2_pass,
                            )
                            backend = res_1a.backend
                            shared_handle = res_1a.shared_handle
                            t1_contrast_marker = res_1a.t1_contrast_marker
                            t2_contrast_marker = res_1a.t2_contrast_marker
                            verification_limits.extend(res_1a.verification_limits)
                        else:
                            stage = "u1_u2_shared_setup"
                            backend = BackendProcess(
                                java_path=cfg.java_tool.path,
                                jar_spec=cfg.target_jar,
                                pg=pg_harness,
                                redis_spec=cfg.redis,
                                redis_password=redis_harness.password,
                                schema_name=schema_name,
                                run_id=run_id,
                                base_env=base_env,
                                cwd=layout.work_cwd,
                                jvm_home=layout.jvm_home,
                                jvm_tmp=layout.jvm_tmp,
                                supervisor=supervisor,
                            )
                            backend.run_migrate(verify_only=False, timeout_seconds=min(45.0, deadline.check_work(stage)))
                            backend.run_user_init(
                                tenant_name=f"smoke-t1-{run_id[:8]}",
                                username=t1_user,
                                display_name="Smoke T1",
                                password=t1_pass,
                            )
                            backend.run_user_init(
                                tenant_name=f"smoke-t2-{run_id[:8]}",
                                username=t2_user,
                                display_name="Smoke T2",
                                password=t2_pass,
                            )
                            backend.start_serve(deadline)
                            shared_handle = provision_shared_identity(
                                cfg=cfg,
                                backend=backend,
                                ledger=ledger,
                                store=store,
                                layout=layout,
                                supervisor=supervisor,
                                deadline=deadline,
                                tenant1_user=t1_user,
                                tenant1_pass=t1_pass,
                                tenant2_user=t2_user,
                                tenant2_pass=t2_pass,
                            )

                        if mode in ("local", "1b"):
                            stage = "1b_lifecycle"
                            run_stage_1b(
                                handle=shared_handle,
                                stub=stub,
                                stub_api_key=stub_api_key,
                                supervisor=supervisor,
                                deadline=deadline,
                            )

                        if mode in ("local", "1c"):
                            stage = "1c_daemon_sql_acp"
                            seed_cb = (
                                None
                                if (t1_contrast_marker and t2_contrast_marker)
                                else (
                                    lambda: _seed_dual_tenant_contrast_for_standalone_1c(
                                        handle=shared_handle,
                                        stub=stub,
                                        stub_api_key=stub_api_key,
                                        supervisor=supervisor,
                                        deadline=deadline,
                                    )
                                )
                            )
                            run_stage_1c(
                                handle=shared_handle,
                                supervisor=supervisor,
                                deadline=deadline,
                                ensure_dual_tenant_seed=seed_cb,
                                t1_contrast_marker=t1_contrast_marker,
                                t2_contrast_marker=t2_contrast_marker,
                            )

                except BaseException as exc:
                    primary_error = exc
                finally:
                    supervisor.set_on_register(None)
                    supervisor.restore_signal_handlers()
                    cleanup_started = time.monotonic()
                    abs_cleanup_deadline = min(deadline.cleanup_deadline, cleanup_started + deadline.cleanup_seconds)
                    initial_cleanup_rem = deadline.remaining_cleanup(cleanup_started)
                    now_u_cleanup = time.time()
                    tightened_utc = now_u_cleanup + initial_cleanup_rem
                    if ledger.cleanup_boot_id is None:
                        ledger.cleanup_boot_id = detect_host_boot_id() or None
                    if ledger.cleanup_deadline_monotonic is None or abs_cleanup_deadline < ledger.cleanup_deadline_monotonic:
                        ledger.cleanup_deadline_monotonic = abs_cleanup_deadline
                    if ledger.cleanup_deadline_epoch_utc is None or tightened_utc < ledger.cleanup_deadline_epoch_utc:
                        ledger.cleanup_deadline_epoch_utc = tightened_utc
                    ledger.cleanup_recorded_epoch_utc = max(ledger.cleanup_recorded_epoch_utc or 0.0, now_u_cleanup)
                    if initial_cleanup_rem <= 0.0:
                        ledger.cleanup_budget_exhausted = True
                    writers_stopped_cleanly = True
                    # P1-03/P1-04: Persist currently known child PGIDs & shared cleanup deadline; failure MUST quarantine!
                    try:
                        ledger.child_pgids = sorted(set(ledger.child_pgids) | set(supervisor.active_pgids()))
                        store.save_atomic(ledger)
                    except Exception:
                        writers_stopped_cleanly = False
                        cleanup_errors.append("child_pgid_persist_failed")

                    # P1-04: Single un-extendable cleanup deadline — NEVER pad expired budget!
                    if backend is not None:
                        rem = deadline.remaining_cleanup(cleanup_started)
                        if rem <= 0.0:
                            writers_stopped_cleanly = False
                            cleanup_errors.append("cleanup_deadline_exceeded")
                        else:
                            try:
                                backend.stop_gracefully(timeout_seconds=min(10.0, rem))
                            except Exception as exc:
                                writers_stopped_cleanly = False
                                cleanup_errors.append(sanitize_error_code(exc, fallback="backend_stop_failed"))

                    rem = deadline.remaining_cleanup(cleanup_started)
                    term_errs = supervisor.terminate_all(grace_seconds=min(8.0, rem), deadline_at=abs_cleanup_deadline)
                    if term_errs or supervisor.live_children_count() > 0:
                        writers_stopped_cleanly = False
                        cleanup_errors.extend(term_errs or ["live_children_remain"])

                    if stub is not None:
                        rem = deadline.remaining_cleanup(cleanup_started)
                        if rem <= 0.0:
                            writers_stopped_cleanly = False
                            cleanup_errors.append("cleanup_deadline_exceeded")
                        else:
                            try:
                                stub.stop(timeout_seconds=min(5.0, rem))
                            except Exception as exc:
                                writers_stopped_cleanly = False
                                cleanup_errors.append(sanitize_error_code(exc, fallback="stub_stop_failed"))

                    if redis_harness is not None:
                        redis_harness.close()

                    # P1-04: Re-prove writers stopped & strictly share ONE un-extendable cleanup deadline!
                    retired_ok, rec_errs = reconcile_unsettled_ledger(
                        store,
                        _make_reclaimer(cfg, store, supervisor, deadline=deadline, cleanup_started=cleanup_started),
                        expected_host_id=host_id_obj.hostname,
                        expected_owner_uid=host_id_obj.uid,
                        expected_mode=mode,
                        expected_unit_prefix=cfg.systemd_unit_prefix,
                        expected_run_id=run_id,
                        writers_stopped_cleanly=writers_stopped_cleanly,
                        verify_writers_stopped=_make_writer_stop_verifier(
                            cfg,
                            supervisor=supervisor,
                            current_pid=os.getpid(),
                            is_prior_run=False,
                            local_writers_stopped=writers_stopped_cleanly,
                            deadline=deadline,
                            cleanup_started=cleanup_started,
                        ),
                        cleanup_deadline_fn=lambda: deadline.remaining_cleanup(cleanup_started),
                        enforce_shared_cleanup_budget=True,
                    )
                    if not retired_ok:
                        residuals.extend(rec_errs)
                    elif rec_errs:
                        cleanup_errors.extend(rec_errs)
    except BaseException as exc:
        if primary_error is None:
            primary_error = exc
        else:
            cleanup_errors.append(sanitize_error_code(exc, fallback="outer_cleanup_error"))

    outcome = merge_errors(
        run_id=run_id,
        mode=mode,
        stage=stage,
        duration_ms=int((time.monotonic() - started) * 1000),
        target_ms=target_ms,
        versions=versions,
        primary_error=primary_error,
        cleanup_errors=cleanup_errors,
        residuals=residuals,
        verification_limits=verification_limits,
        secrets_to_redact=collected_secrets,
        dry_run_only=dry_run_only,
    )
    sys.stdout.write(json.dumps(outcome.to_dict(), ensure_ascii=False) + "\n")
    return outcome.exit_code


if __name__ == "__main__":
    raise SystemExit(main())
