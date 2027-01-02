"""U4 1B lifecycle smoke: dual-slot bindings, idle/mid-stream compact, cross-binding
local handoff, auto-compact soft/hard threshold comparison, and SSE truncation recovery/fail-no-dup.

Closes P1-13:
- Parses real `CliAgentStatusOutput` (`state: {"type": ...}`, `turn_clock`, `revert_clock`,
  `latest_index`, `context_window`) and real `projectCompactionStatusResult` (`status == "compacted"`,
  `executed_revert_clock`, `checkpoint_index > 0`).
- Parses real structured `agent read` (`groups[].commits[]`) for `AssistantMessage.Final` and
  `CompactionPoint` commits (never relies on raw substring matching or ignored exit codes).
- Uses stub `current_arrival_seq()` so cross-binding handoff captures EVERY post-switch request
  on slot A without off-by-one `+ 1` skipping or prompt-text guessing.
- Actually wires `evaluate_auto_compact_comparison` into `run_stage_1b` with REAL observed
  `context_window.used_tokens`, real `CompactionPoint` counts, and real continuation proof!
- Separates pre-visible EOF self-recovery from post-visible delta explicit `completed_failure`
  (proving ZERO silent auto-retry before explicit follow-up submit!).
"""

from __future__ import annotations

import secrets
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Mapping, Sequence

from .ledger import MonotonicDeadline, ProcessSupervisor
from .local_stack import SharedIdentityHandle, run_kodex_cli
from .stub_server import LoopbackResponsesStub, RecordedProtocolRequest, StubTurnPlan

# Active/in-flight `AgentStateValue` wire types (`AgentStateValue.kt`).
ACTIVE_AGENT_STATE_TYPES: frozenset[str] = frozenset(
    {
        "running",
        "compacting",
        "resuming",
        "request_started",
        "request_message",
        "request_agent_message",
        "request_reasoning",
        "request_tool_call",
        "request_unknown",
    }
)

# Explicit terminal/idle `AgentStateValue` wire types (`AgentStateValue.kt`; unknown states are NEVER idle!).
IDLE_AGENT_STATE_TYPES: frozenset[str] = frozenset(
    {
        "empty",
        "completed_success",
        "completed_failure",
        "await_pending",
    }
)

# Non-terminal durable intermediate `AgentStateValue` wire types (`AgentStateValue.kt`).
INTERMEDIATE_AGENT_STATE_TYPES: frozenset[str] = frozenset(
    {
        "user_message",
        "assistant_message",
        "tool_pending",
        "tool_completed",
        "external_write",
    }
)

KNOWN_AGENT_STATE_TYPES: frozenset[str] = (
    ACTIVE_AGENT_STATE_TYPES | IDLE_AGENT_STATE_TYPES | INTERMEDIATE_AGENT_STATE_TYPES
)


class LifecycleSmokeError(RuntimeError):
    """Raised when any U4 1B behavioral invariant fails."""


@dataclass(frozen=True)
class ParsedAgentStatus:
    agent_id: int
    state_type: str
    turn_clock: int
    revert_clock: int
    latest_index: int
    effective_window_tokens: int | None
    used_tokens: int | None
    remaining_tokens: int | None
    failure_reason: str | None
    failure_cancelled: bool | None

    def __post_init__(self) -> None:
        for fname, val in (
            ("agent_id", self.agent_id),
            ("turn_clock", self.turn_clock),
            ("revert_clock", self.revert_clock),
            ("latest_index", self.latest_index),
        ):
            if isinstance(val, bool) or not isinstance(val, int) or val < 0:
                raise LifecycleSmokeError(f"agent_status_invalid_{fname}")
        if not isinstance(self.state_type, str) or self.state_type not in KNOWN_AGENT_STATE_TYPES:
            raise LifecycleSmokeError("agent_status_unknown_state_type")
        for fname, val in (
            ("effective_window_tokens", self.effective_window_tokens),
            ("used_tokens", self.used_tokens),
            ("remaining_tokens", self.remaining_tokens),
        ):
            if val is not None and (isinstance(val, bool) or not isinstance(val, int) or val < 0):
                raise LifecycleSmokeError(f"agent_status_invalid_{fname}")
        if self.failure_reason is not None and not isinstance(self.failure_reason, str):
            raise LifecycleSmokeError("agent_status_invalid_failure_reason")
        if self.failure_cancelled is not None and not isinstance(self.failure_cancelled, bool):
            raise LifecycleSmokeError("agent_status_invalid_failure_cancelled")


def parse_agent_status(payload: Mapping[str, Any]) -> ParsedAgentStatus:
    """Parse real `CliAgentStatusOutput` (`CliOutputModels.kt:176-202` & `AgentStateValue.kt`)."""
    res = payload.get("result") if isinstance(payload.get("result"), Mapping) else payload
    if not isinstance(res, Mapping):
        raise LifecycleSmokeError("agent_status_not_object")
    aid = res.get("agent_id")
    if isinstance(aid, bool) or not isinstance(aid, int) or aid < 0:
        raise LifecycleSmokeError("agent_status_invalid_agent_id")
    state = res.get("state")
    if not isinstance(state, Mapping) or not isinstance(state.get("type"), str) or not state["type"]:
        raise LifecycleSmokeError("agent_status_missing_state_type")
    state_type = state["type"]
    turn_clock = res.get("turn_clock")
    revert_clock = res.get("revert_clock")
    latest_index = res.get("latest_index")
    for name, val in (("turn_clock", turn_clock), ("revert_clock", revert_clock), ("latest_index", latest_index)):
        if isinstance(val, bool) or not isinstance(val, int) or val < 0:
            raise LifecycleSmokeError(f"agent_status_invalid_{name}")

    cw = res.get("context_window")
    eff_tok = used_tok = rem_tok = None
    if isinstance(cw, Mapping):
        if isinstance(cw.get("effective_window_tokens"), int) and not isinstance(cw.get("effective_window_tokens"), bool):
            eff_tok = cw["effective_window_tokens"]
        if isinstance(cw.get("used_tokens"), int) and not isinstance(cw.get("used_tokens"), bool):
            used_tok = cw["used_tokens"]
        if isinstance(cw.get("remaining_tokens"), int) and not isinstance(cw.get("remaining_tokens"), bool):
            rem_tok = cw["remaining_tokens"]

    fail_reason = str(state["reason"]) if state_type == "completed_failure" and state.get("reason") is not None else None
    fail_cancelled = state.get("cancelled") if state_type == "completed_failure" and isinstance(state.get("cancelled"), bool) else None
    return ParsedAgentStatus(
        agent_id=aid,
        state_type=state_type,
        turn_clock=turn_clock,
        revert_clock=revert_clock,
        latest_index=latest_index,
        effective_window_tokens=eff_tok,
        used_tokens=used_tok,
        remaining_tokens=rem_tok,
        failure_reason=fail_reason,
        failure_cancelled=fail_cancelled,
    )


def is_agent_state_idle(status: ParsedAgentStatus) -> bool:
    """Return True ONLY for explicit terminal/idle `AgentStateValue` wire types (closes P1-13)."""
    return status.state_type in IDLE_AGENT_STATE_TYPES


def extract_assistant_final_texts(read_payload: Mapping[str, Any]) -> list[str]:
    """Extract all text items from `AssistantMessage.Final` commits in real `projectAgentReadResult`."""
    res = read_payload.get("result") if isinstance(read_payload.get("result"), Mapping) else read_payload
    groups = res.get("groups") if isinstance(res, Mapping) else None
    if not isinstance(groups, list):
        raise LifecycleSmokeError("agent_read_missing_groups")
    texts: list[str] = []
    for grp in groups:
        if not isinstance(grp, Mapping):
            continue
        commits = grp.get("commits")
        if not isinstance(commits, list):
            continue
        for c in commits:
            if not isinstance(c, Mapping) or c.get("commit_type") != "AssistantMessage.Final":
                continue
            payload = c.get("payload")
            if not isinstance(payload, Mapping):
                continue
            content = payload.get("content")
            if isinstance(content, list):
                for item in content:
                    if isinstance(item, Mapping) and isinstance(item.get("text"), str):
                        texts.append(item["text"])
    return texts


def count_compaction_points(read_payload: Mapping[str, Any]) -> int:
    """Count public `CompactionPoint` commits in real `projectAgentReadResult`."""
    res = read_payload.get("result") if isinstance(read_payload.get("result"), Mapping) else read_payload
    groups = res.get("groups") if isinstance(res, Mapping) else None
    if not isinstance(groups, list):
        raise LifecycleSmokeError("agent_read_missing_groups")
    total = 0
    for grp in groups:
        if not isinstance(grp, Mapping):
            continue
        for c in grp.get("commits") or ():
            if isinstance(c, Mapping) and c.get("commit_type") == "CompactionPoint":
                total += 1
    return total


def verify_compaction_status(
    status_payload: Mapping[str, Any],
    *,
    expected_command_id: str,
    expected_revert_clock: int,
) -> list[str]:
    """Pure U4 verifier for real `projectCompactionStatusResult` (`CliOutputProjectionsImpl.kt:279-316`)."""
    errors: list[str] = []
    res = status_payload.get("result") if isinstance(status_payload.get("result"), Mapping) else status_payload
    if not isinstance(res, Mapping):
        return ["compaction_status_not_object"]
    if res.get("command_id") != expected_command_id:
        errors.append("compaction_command_id_mismatch")
    if res.get("status") != "compacted":
        errors.append("compaction_status_not_compacted")
    exec_clock = res.get("executed_revert_clock")
    if isinstance(exec_clock, bool) or not isinstance(exec_clock, int) or exec_clock != expected_revert_clock:
        errors.append("compaction_executed_revert_clock_mismatch")
    checkpoint = res.get("checkpoint_index")
    if isinstance(checkpoint, bool) or not isinstance(checkpoint, int) or checkpoint <= 0:
        errors.append("compaction_checkpoint_index_invalid")
    return errors


def verify_cross_binding_local_handoff(
    *,
    config_after_payload: Mapping[str, Any],
    read_after_payload: Mapping[str, Any],
    slot_a_records_arrived_after_switch: Sequence[RecordedProtocolRequest],
    slot_b_records: Sequence[RecordedProtocolRequest],
    unfinished_marker: str,
    completion_marker: str,
    expected_new_provider_id: str,
    expected_new_model: str,
) -> list[str]:
    """Pure U4 verifier for unfinished-work cross-binding `agent config set` local handoff (P1-13)."""
    from .migration_smoke import parse_agent_config

    errors: list[str] = []
    cfg = parse_agent_config(config_after_payload)
    if cfg.provider_id != expected_new_provider_id:
        errors.append("handoff_provider_id_mismatch")
    if cfg.model != expected_new_model:
        errors.append("handoff_model_mismatch")
    if slot_a_records_arrived_after_switch:
        errors.append("handoff_old_slot_received_post_switch_request")
    if any(r.unexpected or r.barrier_timed_out for r in slot_b_records):
        errors.append("handoff_unexpected_slot_b_request")
    if not any(unfinished_marker in r.marker_hits and r.terminated_cleanly for r in slot_b_records):
        errors.append("handoff_slot_b_missing_unfinished_marker")
    assistant_texts = extract_assistant_final_texts(read_after_payload)
    if not any(completion_marker in t for t in assistant_texts):
        errors.append("handoff_completion_marker_missing_in_assistant_final")
    return errors


def evaluate_auto_compact_comparison(
    *,
    ctx: int,
    pct: int,
    auto_compact_limit: int,
    observed_effective_window_tokens: int | None,
    below_soft_succeeded: bool,
    below_soft_effective_tokens: int,
    below_soft_compaction_points: int,
    above_soft_succeeded: bool,
    above_soft_effective_tokens: int,
    above_soft_compaction_points: int,
    post_compact_effective_tokens: int,
    continuation_succeeded: bool,
) -> list[str]:
    """Pure U4 evaluator verifying override effective window, both turn outcomes, and soft vs hard auto-compact (P1-13)."""
    errors: list[str] = []
    hard_limit = (ctx * pct) // 100
    if not (0 < auto_compact_limit < hard_limit):
        errors.append("autocompact_invalid_threshold_setup")
    if (
        observed_effective_window_tokens is None
        or isinstance(observed_effective_window_tokens, bool)
        or observed_effective_window_tokens != hard_limit
    ):
        errors.append("autocompact_effective_window_override_not_applied")
    if not below_soft_succeeded:
        errors.append("autocompact_below_soft_turn_failed")
    if below_soft_effective_tokens <= 0 or below_soft_effective_tokens >= auto_compact_limit:
        errors.append("autocompact_below_soft_usage_out_of_range")
    if below_soft_compaction_points != 0:
        errors.append("autocompact_triggered_prematurely_below_soft")
    if not above_soft_succeeded:
        errors.append("autocompact_above_soft_turn_failed")
    if not (auto_compact_limit <= above_soft_effective_tokens < hard_limit):
        errors.append("autocompact_above_soft_usage_out_of_range")
    if above_soft_compaction_points <= below_soft_compaction_points:
        errors.append("autocompact_missing_public_compaction_point")
    if post_compact_effective_tokens <= 0 or post_compact_effective_tokens >= above_soft_effective_tokens:
        errors.append("autocompact_window_did_not_shrink")
    if not continuation_succeeded:
        errors.append("autocompact_continuation_failed")
    return errors


def verify_sse_truncation_evidence(
    *,
    pre_visible_records: Sequence[RecordedProtocolRequest],
    pre_visible_status: ParsedAgentStatus,
    pre_visible_read_payload: Mapping[str, Any],
    pre_visible_marker: str,
    post_visible_status_before_followup: ParsedAgentStatus,
    post_visible_records_before_followup: Sequence[RecordedProtocolRequest],
    post_visible_followup_status: ParsedAgentStatus,
    post_visible_read_payload: Mapping[str, Any],
    post_visible_partial_marker: str,
    post_visible_followup_marker: str,
    pre_visible_prompt_marker: str | None = None,
    post_visible_prompt_marker: str | None = None,
) -> list[str]:
    """Pure U4 verifier for both SSE truncation invariants using real status, records & commit payloads (P1-13)."""
    errors: list[str] = []

    # Case 1: Pre-visible EOF -> product itself retries and completes cleanly.
    if len(pre_visible_records) != 2:
        errors.append("pre_visible_eof_expected_exact_2_attempts")
    else:
        first, second = pre_visible_records[0], pre_visible_records[1]
        if first.plan_kind != "eof_before_visible" or first.sent_visible_delta or first.terminated_cleanly or first.unexpected:
            errors.append("pre_visible_attempt1_contract_mismatch")
        if second.plan_kind != "normal" or not second.terminated_cleanly or second.unexpected or second.barrier_timed_out:
            errors.append("pre_visible_attempt2_not_clean_normal")
        if pre_visible_prompt_marker:
            if pre_visible_prompt_marker not in first.marker_hits or pre_visible_prompt_marker not in second.marker_hits:
                errors.append("pre_visible_records_missing_prompt_binding")
    if pre_visible_status.state_type != "completed_success":
        errors.append("pre_visible_final_state_not_completed_success")
    pre_texts = extract_assistant_final_texts(pre_visible_read_payload)
    if not any(pre_visible_marker in t for t in pre_texts):
        errors.append("pre_visible_marker_missing")

    # Case 2: Post-visible delta EOF -> explicit non-cancelled completed_failure, ZERO silent auto-retry,
    # exact single partial output (neither 0 nor duplicated), followed by explicit new submit completing cleanly.
    if post_visible_status_before_followup.state_type != "completed_failure":
        errors.append("post_visible_must_reach_completed_failure")
    else:
        if post_visible_status_before_followup.failure_cancelled is not False:
            errors.append("post_visible_failure_must_not_be_cancelled")
        if not (post_visible_status_before_followup.failure_reason or "").strip():
            errors.append("post_visible_missing_failure_reason")
    if len(post_visible_records_before_followup) != 1:
        errors.append("post_visible_unexpected_auto_retry_before_followup")
    else:
        rec = post_visible_records_before_followup[0]
        if rec.plan_kind != "eof_after_visible" or not rec.sent_visible_delta or rec.terminated_cleanly or rec.unexpected:
            errors.append("post_visible_truncation_record_mismatch")
        if post_visible_prompt_marker and post_visible_prompt_marker not in rec.marker_hits:
            errors.append("post_visible_record_missing_prompt_binding")
    if post_visible_followup_status.state_type != "completed_success":
        errors.append("post_visible_followup_not_completed_success")
    post_texts = extract_assistant_final_texts(post_visible_read_payload)
    partial_count = sum(t.count(post_visible_partial_marker) for t in post_texts)
    if partial_count == 0:
        errors.append("post_visible_partial_output_missing")
    elif partial_count > 1:
        errors.append("post_visible_duplicate_partial_output")
    if not any(post_visible_followup_marker in t for t in post_texts):
        errors.append("post_visible_followup_marker_missing")

    return errors


def wait_agent_idle(
    *,
    kodex_bin: Path,
    agent_id: int,
    env: Mapping[str, str],
    cwd: Path,
    supervisor: ProcessSupervisor,
    deadline: MonotonicDeadline,
    password: str,
    stage: str,
    expected_min_turn_clock: int | None = None,
    expected_min_latest_index: int | None = None,
) -> ParsedAgentStatus:
    """Poll real `CliAgentStatusOutput` verifying agent_id, turn_clock progress, and explicit idle state (closes P1-13)."""
    while True:
        deadline.check_work(stage)
        rc, _o, _err, payload = run_kodex_cli(
            kodex_bin,
            ["agent", "status", "--agent", str(agent_id)],
            env=env,
            cwd=cwd,
            supervisor=supervisor,
            timeout_seconds=min(10.0, deadline.check_work(stage)),
            secrets_to_redact=(password,),
            expect_json=True,
        )
        if rc != 0 or payload is None:
            raise LifecycleSmokeError(f"agent_status_failed:{stage}:rc_{rc}")
        parsed = parse_agent_status(payload)
        if parsed.agent_id != agent_id:
            raise LifecycleSmokeError(f"agent_status_agent_id_mismatch:{stage}")
        clock_ready = (expected_min_turn_clock is None or parsed.turn_clock >= expected_min_turn_clock) and (
            expected_min_latest_index is None or parsed.latest_index >= expected_min_latest_index
        )
        if is_agent_state_idle(parsed) and clock_ready:
            return parsed
        time.sleep(0.15)


def run_stage_1b(
    *,
    handle: SharedIdentityHandle,
    stub: LoopbackResponsesStub,
    stub_api_key: str,
    supervisor: ProcessSupervisor,
    deadline: MonotonicDeadline,
) -> dict[str, Any]:
    """Execute U4 1B lifecycle smoke on two stub slots over the shared U2 online environment."""
    kodex = handle.installed_kodex_bin
    t1 = handle.tenant1
    cwd = handle.work_cwd
    model_a = stub.state.models_for_slot("slot-a")[0].model_id
    model_b = stub.state.models_for_slot("slot-b")[0].model_id

    def _add_provider(slot: str, label: str, override: str | None = None) -> str:
        args = ["llm", "add-codex-api", "--label", label, "--base-url", stub.base_url(slot), "--stdin"]
        if override:
            args.extend(["--model-override", override])
        rc, _o, _err, payload = run_kodex_cli(
            kodex,
            args,
            env=t1.env,
            cwd=cwd,
            supervisor=supervisor,
            stdin_text=stub_api_key + "\n",
            timeout_seconds=min(15.0, deadline.check_work(f"1b_add_provider_{slot}")),
            secrets_to_redact=(t1.password, stub_api_key),
        )
        if rc != 0 or payload is None:
            raise LifecycleSmokeError(f"1b_add_provider_failed:{slot}:rc_{rc}")
        res = payload.get("result") if isinstance(payload.get("result"), Mapping) else payload
        pid = str(res.get("id") or res.get("provider_id") or "")
        if not pid:
            raise LifecycleSmokeError("1b_add_provider_empty_id")
        return pid

    def _read_agent(aid: int, stage: str) -> dict[str, Any]:
        rc, _o, _e, payload = run_kodex_cli(
            kodex,
            ["agent", "read", "--agent", str(aid)],
            env=t1.env,
            cwd=cwd,
            supervisor=supervisor,
            timeout_seconds=min(10.0, deadline.check_work(stage)),
            secrets_to_redact=(t1.password,),
            expect_json=True,
        )
        if rc != 0 or payload is None:
            raise LifecycleSmokeError(f"1b_agent_read_failed:{stage}:rc_{rc}")
        return payload

    provider_a = _add_provider("slot-a", f"smoke-slot-a-{secrets.token_hex(4)}")
    provider_b = _add_provider("slot-b", f"smoke-slot-b-{secrets.token_hex(4)}")

    # 1. Single turn on slot-a.
    m_single = f"M1B_SINGLE_{secrets.token_hex(6)}"
    stub.state.enqueue("slot-a", StubTurnPlan(kind="normal", text_chunks=(f"reply-{m_single}",)))
    rc_sp, _osp, _esp, sp_json = run_kodex_cli(
        kodex,
        [
            "session",
            "spawn",
            "--name",
            f"smoke-1b-{secrets.token_hex(4)}",
            "--cwd",
            f"{handle.env_name}:{cwd}",
            "--provider",
            provider_a,
            "--model",
            model_a,
            "--reasoning-effort",
            "medium",
            "--message",
            f"ping {m_single}",
        ],
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        timeout_seconds=min(20.0, deadline.check_work("1b_session_spawn")),
        secrets_to_redact=(t1.password,),
    )
    if rc_sp != 0 or sp_json is None:
        raise LifecycleSmokeError(f"1b_session_spawn_failed:rc_{rc_sp}")
    sp_res = sp_json.get("result") if isinstance(sp_json.get("result"), Mapping) else sp_json
    agent_id = int(sp_res["agent_id"])
    status_idle = wait_agent_idle(
        kodex_bin=kodex,
        agent_id=agent_id,
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        deadline=deadline,
        password=t1.password,
        stage="1b_single_turn_idle",
    )
    if status_idle.state_type != "completed_success":
        raise LifecycleSmokeError(f"1b_single_turn_failed:{status_idle.state_type}")
    revert_clock = status_idle.revert_clock

    # 2. Idle `agent compact` -> verify real `status == "compacted"` + checkpoint -> continue cleanly.
    stub.state.enqueue("slot-a", StubTurnPlan(kind="normal", text_chunks=("idle-compaction-summary",)))
    rc_c1, _oc1, _ec1, c1_json = run_kodex_cli(
        kodex,
        ["agent", "compact", "--agent", str(agent_id)],
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        timeout_seconds=min(15.0, deadline.check_work("1b_idle_compact")),
        secrets_to_redact=(t1.password,),
    )
    if rc_c1 != 0 or c1_json is None:
        raise LifecycleSmokeError(f"1b_idle_compact_failed:rc_{rc_c1}")
    c1_cmd = str((c1_json.get("result") or c1_json)["command_id"])
    wait_agent_idle(
        kodex_bin=kodex,
        agent_id=agent_id,
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        deadline=deadline,
        password=t1.password,
        stage="1b_idle_compact_settle",
    )
    rc_cs1, _ocs1, _ecs1, cs1_json = run_kodex_cli(
        kodex,
        ["agent", "status", "--agent", str(agent_id), "--compact-command", c1_cmd, "--revert-clock", str(revert_clock)],
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        timeout_seconds=min(10.0, deadline.check_work("1b_idle_compact_status")),
        secrets_to_redact=(t1.password,),
    )
    if rc_cs1 != 0 or cs1_json is None:
        raise LifecycleSmokeError(f"1b_idle_compact_status_failed:rc_{rc_cs1}")
    c1_errs = verify_compaction_status(cs1_json, expected_command_id=c1_cmd, expected_revert_clock=revert_clock)
    if c1_errs:
        raise LifecycleSmokeError(f"1b_idle_compact_invalid:{c1_errs[0]}")

    # 3. Mid-stream `agent compact` synchronized via deterministic stub stream barrier.
    barrier_compact = f"barrier-compact-{secrets.token_hex(4)}"
    stub.state.enqueue(
        "slot-a",
        StubTurnPlan(kind="barrier", text_chunks=("midstream-part-1 ", "midstream-part-2"), barrier_id=barrier_compact),
    )
    stub.state.enqueue("slot-a", StubTurnPlan(kind="normal", text_chunks=("midstream-compaction-summary",)))
    rc_ms, _oms, _ems, _ = run_kodex_cli(
        kodex,
        ["agent", "submit", "--agent", str(agent_id), "--message", "start midstream turn"],
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        timeout_seconds=min(15.0, deadline.check_work("1b_midstream_submit")),
        secrets_to_redact=(t1.password,),
    )
    if rc_ms != 0:
        raise LifecycleSmokeError(f"1b_midstream_submit_failed:rc_{rc_ms}")
    if not stub.state.wait_barrier_entered(barrier_compact, timeout_seconds=min(15.0, deadline.check_work("1b_barrier_compact"))):
        raise LifecycleSmokeError("1b_midstream_barrier_not_entered")

    rc_c2, _oc2, _ec2, c2_json = run_kodex_cli(
        kodex,
        ["agent", "compact", "--agent", str(agent_id)],
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        timeout_seconds=min(15.0, deadline.check_work("1b_midstream_compact")),
        secrets_to_redact=(t1.password,),
    )
    stub.state.release_barrier(barrier_compact)
    if rc_c2 != 0 or c2_json is None:
        raise LifecycleSmokeError(f"1b_midstream_compact_failed:rc_{rc_c2}")
    c2_cmd = str((c2_json.get("result") or c2_json)["command_id"])
    wait_agent_idle(
        kodex_bin=kodex,
        agent_id=agent_id,
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        deadline=deadline,
        password=t1.password,
        stage="1b_midstream_compact_settle",
    )
    rc_cs2, _ocs2, _ecs2, cs2_json = run_kodex_cli(
        kodex,
        ["agent", "status", "--agent", str(agent_id), "--compact-command", c2_cmd, "--revert-clock", str(revert_clock)],
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        timeout_seconds=min(10.0, deadline.check_work("1b_midstream_compact_status")),
        secrets_to_redact=(t1.password,),
    )
    if rc_cs2 != 0 or cs2_json is None:
        raise LifecycleSmokeError(f"1b_midstream_compact_status_failed:rc_{rc_cs2}")
    c2_errs = verify_compaction_status(cs2_json, expected_command_id=c2_cmd, expected_revert_clock=revert_clock)
    if c2_errs:
        raise LifecycleSmokeError(f"1b_midstream_compact_invalid:{c2_errs[0]}")

    # 4. Cross-binding local handoff using arrival-seq fence (ZERO +1 skip!).
    unfinished_marker = f"UNFINISHED_{secrets.token_hex(6)}"
    completion_marker = f"HANDOFF_DONE_{secrets.token_hex(6)}"
    barrier_handoff = f"barrier-handoff-{secrets.token_hex(4)}"
    stub.state.watch_markers(unfinished_marker, completion_marker)
    stub.state.enqueue(
        "slot-a",
        StubTurnPlan(kind="barrier", text_chunks=("interrupted-before-finish",), barrier_id=barrier_handoff),
    )
    stub.state.enqueue("slot-b", StubTurnPlan(kind="normal", text_chunks=(f"completed-{completion_marker}",)))

    rc_uh, _ouh, _euh, _ = run_kodex_cli(
        kodex,
        ["agent", "submit", "--agent", str(agent_id), "--message", f"unfinished task {unfinished_marker}"],
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        timeout_seconds=min(15.0, deadline.check_work("1b_handoff_submit")),
        secrets_to_redact=(t1.password,),
    )
    if rc_uh != 0:
        raise LifecycleSmokeError(f"1b_handoff_submit_failed:rc_{rc_uh}")
    if not stub.state.wait_barrier_entered(barrier_handoff, timeout_seconds=min(15.0, deadline.check_work("1b_barrier_handoff"))):
        raise LifecycleSmokeError("1b_handoff_barrier_not_entered")

    switch_arrival_seq = stub.state.current_arrival_seq()
    rc_sw, _osw, _esw, _ = run_kodex_cli(
        kodex,
        [
            "agent",
            "config",
            "set",
            "--agent",
            str(agent_id),
            "--resume",
            "true",
            "--provider",
            provider_b,
            "--model",
            model_b,
            "--reasoning-effort",
            "medium",
        ],
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        timeout_seconds=min(15.0, deadline.check_work("1b_handoff_config_set")),
        secrets_to_redact=(t1.password,),
    )
    stub.state.release_barrier(barrier_handoff)
    if rc_sw != 0:
        raise LifecycleSmokeError(f"1b_handoff_config_set_failed:rc_{rc_sw}")

    ho_status = wait_agent_idle(
        kodex_bin=kodex,
        agent_id=agent_id,
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        deadline=deadline,
        password=t1.password,
        stage="1b_handoff_settle",
    )
    if ho_status.state_type != "completed_success":
        raise LifecycleSmokeError(f"1b_handoff_final_state_failed:{ho_status.state_type}")
    rc_cg, _ocg, _ecg, cfg_after = run_kodex_cli(
        kodex,
        ["agent", "config", "get", "--agent", str(agent_id)],
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        timeout_seconds=min(10.0, deadline.check_work("1b_handoff_config_get")),
        secrets_to_redact=(t1.password,),
    )
    if rc_cg != 0 or cfg_after is None:
        raise LifecycleSmokeError(f"1b_handoff_config_get_failed:rc_{rc_cg}")
    read_after_ho = _read_agent(agent_id, "1b_handoff_read")
    handoff_errs = verify_cross_binding_local_handoff(
        config_after_payload=cfg_after,
        read_after_payload=read_after_ho,
        slot_a_records_arrived_after_switch=stub.state.records("slot-a", arrived_after_seq=switch_arrival_seq),
        slot_b_records=stub.state.records("slot-b", arrived_after_seq=switch_arrival_seq),
        unfinished_marker=unfinished_marker,
        completion_marker=completion_marker,
        expected_new_provider_id=provider_b,
        expected_new_model=model_b,
    )
    if handoff_errs:
        raise LifecycleSmokeError(f"1b_handoff_invalid:{handoff_errs[0]}")

    # 5. Auto-compact soft vs hard threshold comparison ACTUALLY WIRED to `evaluate_auto_compact_comparison`!
    ctx_limit, pct_limit, auto_compact_limit = 4000, 90, 1200
    provider_ac = _add_provider(
        "slot-b",
        f"smoke-autocompact-{secrets.token_hex(4)}",
        override=f"{model_b}:ctx={ctx_limit},pct={pct_limit},auto_compact={auto_compact_limit}",
    )
    stub.state.enqueue("slot-b", StubTurnPlan(kind="normal", text_chunks=("ac-seed-below-soft",)))
    rc_ac1, _o, _e, ac_spawn = run_kodex_cli(
        kodex,
        [
            "session",
            "spawn",
            "--name",
            f"smoke-1b-ac-{secrets.token_hex(4)}",
            "--cwd",
            f"{handle.env_name}:{cwd}",
            "--provider",
            provider_ac,
            "--model",
            model_b,
            "--reasoning-effort",
            "medium",
            "--message",
            "short below soft seed",
        ],
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        timeout_seconds=min(15.0, deadline.check_work("1b_ac_spawn")),
        secrets_to_redact=(t1.password,),
    )
    if rc_ac1 != 0 or ac_spawn is None:
        raise LifecycleSmokeError(f"1b_ac_spawn_failed:rc_{rc_ac1}")
    ac_agent_id = int((ac_spawn.get("result") or ac_spawn)["agent_id"])
    ac_below_status = wait_agent_idle(
        kodex_bin=kodex,
        agent_id=ac_agent_id,
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        deadline=deadline,
        password=t1.password,
        stage="1b_ac_below_soft_idle",
    )
    ac_below_read = _read_agent(ac_agent_id, "1b_ac_below_read")
    below_cp = count_compaction_points(ac_below_read)
    below_used = ac_below_status.used_tokens or 0

    # Push effective usage across soft limit (1200) while remaining strictly below hard limit (3600).
    long_chunk = "kodex-history-token-block " * 140
    stub.state.enqueue("slot-b", StubTurnPlan(kind="normal", text_chunks=(long_chunk,)))
    rc_ac2, _o2, _e2, _ = run_kodex_cli(
        kodex,
        ["agent", "submit", "--agent", str(ac_agent_id), "--message", long_chunk],
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        timeout_seconds=min(20.0, deadline.check_work("1b_ac_push_above_soft")),
        secrets_to_redact=(t1.password,),
    )
    if rc_ac2 != 0:
        raise LifecycleSmokeError(f"1b_ac_push_submit_failed:rc_{rc_ac2}")
    ac_above_status = wait_agent_idle(
        kodex_bin=kodex,
        agent_id=ac_agent_id,
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        deadline=deadline,
        password=t1.password,
        stage="1b_ac_above_soft_idle",
        expected_min_turn_clock=ac_below_status.turn_clock + 1,
    )
    above_used = ac_above_status.used_tokens or 0

    # Next turn crosses soft limit at safe point -> triggers public auto-compaction + continues cleanly.
    ac_cont_marker = f"AC_CONT_{secrets.token_hex(6)}"
    stub.state.enqueue("slot-b", StubTurnPlan(kind="normal", text_chunks=("auto-compact-summary-ok",)))
    stub.state.enqueue("slot-b", StubTurnPlan(kind="normal", text_chunks=(f"post-ac-{ac_cont_marker}",)))
    rc_ac3, _o3, _e3, _ = run_kodex_cli(
        kodex,
        ["agent", "submit", "--agent", str(ac_agent_id), "--message", "trigger auto compact safe point"],
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        timeout_seconds=min(20.0, deadline.check_work("1b_ac_trigger_compact")),
        secrets_to_redact=(t1.password,),
    )
    if rc_ac3 != 0:
        raise LifecycleSmokeError(f"1b_ac_trigger_submit_failed:rc_{rc_ac3}")
    ac_post_status = wait_agent_idle(
        kodex_bin=kodex,
        agent_id=ac_agent_id,
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        deadline=deadline,
        password=t1.password,
        stage="1b_ac_post_compact_idle",
        expected_min_turn_clock=ac_above_status.turn_clock + 1,
    )
    ac_post_read = _read_agent(ac_agent_id, "1b_ac_post_read")
    post_cp = count_compaction_points(ac_post_read)
    post_used = ac_post_status.used_tokens or 0
    cont_ok = ac_post_status.state_type == "completed_success" and any(
        ac_cont_marker in t for t in extract_assistant_final_texts(ac_post_read)
    )
    ac_errs = evaluate_auto_compact_comparison(
        ctx=ctx_limit,
        pct=pct_limit,
        auto_compact_limit=auto_compact_limit,
        observed_effective_window_tokens=ac_below_status.effective_window_tokens,
        below_soft_succeeded=(ac_below_status.state_type == "completed_success"),
        below_soft_effective_tokens=below_used,
        below_soft_compaction_points=below_cp,
        above_soft_succeeded=(ac_above_status.state_type == "completed_success"),
        above_soft_effective_tokens=above_used,
        above_soft_compaction_points=post_cp,
        post_compact_effective_tokens=post_used,
        continuation_succeeded=cont_ok,
    )
    if ac_errs:
        raise LifecycleSmokeError(f"1b_autocompact_invalid:{ac_errs[0]}")

    # 6. Two SSE truncation scenarios (strictly separated arrival windows & bound prompt markers).
    pre_prompt_marker = f"PRE_PROMPT_{secrets.token_hex(6)}"
    pre_marker = f"PRE_EOF_RECOVERED_{secrets.token_hex(6)}"
    post_prompt_marker = f"POST_PROMPT_{secrets.token_hex(6)}"
    partial_marker = f"POST_EOF_PARTIAL_{secrets.token_hex(6)}"
    followup_marker = f"POST_EOF_FOLLOWUP_{secrets.token_hex(6)}"
    stub.state.watch_markers(pre_prompt_marker, post_prompt_marker)

    pre_base_status = wait_agent_idle(
        kodex_bin=kodex,
        agent_id=agent_id,
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        deadline=deadline,
        password=t1.password,
        stage="1b_pre_eof_baseline_status",
    )
    pre_arr_seq = stub.state.current_arrival_seq()
    stub.state.enqueue("slot-b", StubTurnPlan(kind="eof_before_visible"))
    stub.state.enqueue("slot-b", StubTurnPlan(kind="normal", text_chunks=(pre_marker,)))
    rc_pre, _opre, _epre, _ = run_kodex_cli(
        kodex,
        ["agent", "submit", "--agent", str(agent_id), "--message", f"trigger pre-visible eof {pre_prompt_marker}"],
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        timeout_seconds=min(20.0, deadline.check_work("1b_pre_eof_submit")),
        secrets_to_redact=(t1.password,),
    )
    if rc_pre != 0:
        raise LifecycleSmokeError(f"1b_pre_eof_submit_failed:rc_{rc_pre}")
    pre_status = wait_agent_idle(
        kodex_bin=kodex,
        agent_id=agent_id,
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        deadline=deadline,
        password=t1.password,
        stage="1b_pre_eof_settle",
        expected_min_turn_clock=pre_base_status.turn_clock + 1,
    )
    pre_records = stub.state.records("slot-b", arrived_after_seq=pre_arr_seq)
    pre_read = _read_agent(agent_id, "1b_pre_eof_read")

    post_arr_seq = stub.state.current_arrival_seq()
    stub.state.enqueue("slot-b", StubTurnPlan(kind="eof_after_visible", text_chunks=(partial_marker,)))
    rc_post_sub, _ops, _eps, _ = run_kodex_cli(
        kodex,
        ["agent", "submit", "--agent", str(agent_id), "--message", f"trigger post-visible eof {post_prompt_marker}"],
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        timeout_seconds=min(20.0, deadline.check_work("1b_post_eof_submit")),
        secrets_to_redact=(t1.password,),
    )
    if rc_post_sub != 0:
        raise LifecycleSmokeError(f"1b_post_eof_submit_failed:rc_{rc_post_sub}")
    post_status_before_fu = wait_agent_idle(
        kodex_bin=kodex,
        agent_id=agent_id,
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        deadline=deadline,
        password=t1.password,
        stage="1b_post_eof_settle",
        expected_min_turn_clock=pre_status.turn_clock + 1,
    )
    post_records_before_fu = stub.state.records("slot-b", arrived_after_seq=post_arr_seq)

    stub.state.enqueue("slot-b", StubTurnPlan(kind="normal", text_chunks=(followup_marker,)))
    rc_fu, _ofu, _efu, _ = run_kodex_cli(
        kodex,
        ["agent", "submit", "--agent", str(agent_id), "--message", "followup after truncation"],
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        timeout_seconds=min(20.0, deadline.check_work("1b_post_eof_followup")),
        secrets_to_redact=(t1.password,),
    )
    if rc_fu != 0:
        raise LifecycleSmokeError(f"1b_post_eof_followup_submit_failed:rc_{rc_fu}")
    post_fu_status = wait_agent_idle(
        kodex_bin=kodex,
        agent_id=agent_id,
        env=t1.env,
        cwd=cwd,
        supervisor=supervisor,
        deadline=deadline,
        password=t1.password,
        stage="1b_post_eof_followup_settle",
        expected_min_turn_clock=post_status_before_fu.turn_clock + 1,
    )
    post_read = _read_agent(agent_id, "1b_post_eof_read")

    sse_errs = verify_sse_truncation_evidence(
        pre_visible_records=pre_records,
        pre_visible_status=pre_status,
        pre_visible_read_payload=pre_read,
        pre_visible_marker=pre_marker,
        post_visible_status_before_followup=post_status_before_fu,
        post_visible_records_before_followup=post_records_before_fu,
        post_visible_followup_status=post_fu_status,
        post_visible_read_payload=post_read,
        post_visible_partial_marker=partial_marker,
        post_visible_followup_marker=followup_marker,
        pre_visible_prompt_marker=pre_prompt_marker,
        post_visible_prompt_marker=post_prompt_marker,
    )
    if sse_errs:
        raise LifecycleSmokeError(f"1b_sse_truncation_invalid:{sse_errs[0]}")

    stub_anomalies = stub.state.detect_anomalies()
    if stub_anomalies:
        raise LifecycleSmokeError(f"1b_stub_anomaly:{stub_anomalies[0]}")

    return {
        "dual_slot_providers": [provider_a, provider_b],
        "idle_compact_verified": True,
        "midstream_compact_verified": True,
        "cross_binding_local_handoff_verified": True,
        "auto_compact_override_verified": True,
        "sse_truncation_verified": True,
    }
