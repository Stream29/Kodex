#!/usr/bin/env python3
"""
Kodex PostgreSQL v30 -> v31 offline revert-clock migration tool (post-UUID schema v30).

Python 3.9+ stdlib + psql only (no external packages, no network, no Redis connection).
Implements the revert-clock §C offline cutover contract against the real v29/v30 schema:
  - agent_commits.payload (JSONB):
      * Snapshot.AskUser: entries[].answer.resolved_epoch -> resolved_revert_clock (optional)
      * IndexEvent.Steer.SubagentAsk: expected_epoch -> child_revert_clock (required)
      * Work.Event.DynamicEventObserved: payload (direct or {"body": ...}) ask_answered.epoch -> resolved_revert_clock
      * Work.CompletedTool.AwaitEvent: result(output).value.payload (direct or {"body": ...}) ask_answered.epoch -> resolved_revert_clock
      * CompactionPoint.{Pruned,Repaired}.items[]: recursive AgentCommit transform
      * CompactionPoint.{Native,Summary,Handoff}.retained_items[]: IndexEvent.Steer.SubagentAsk
      * Snapshot.PendingTools: fails closed if legacy inline immediate_outcome is present
  - agent_frozen_outcomes.outcome (JSONB):
      * EventOutcome.Occurred.payload_json (nested JSON string; direct or {"body": ...}) ask_answered.epoch -> resolved_revert_clock
  - pending_events.payload (JSONB):
      * NULL preserved; non-NULL DynamicEventRecordPayload.body (ask_answered) epoch -> resolved_revert_clock
  - pg_wakeup_outbox.payload_json (TEXT, never cast to JSONB):
      * Live unclaimed (dead_letter_error IS NULL AND attempts = 0 AND claim_token IS NULL AND claim_until IS NULL AND not_after_ms IS NULL):
        TurnControl.targetEpoch -> targetRevertClock, Steer.events[], Steer.occurred_event.payload_json (nested JSON string)
      * Live claimed (dead_letter_error IS NULL, not unclaimed): blocks cutover
      * Recoverable dead letters (dead_letter_error = 'DELIVERY_ATTEMPTS_EXHAUSTED' AND (not_after_ms IS NULL OR not_after_ms > redis_now_ms)):
        never rewrites payload_json; legacy/mixed/unparseable rows block unless explicitly quarantined via
        --quarantine-dead-letter-ids (sets dead_letter_error = 'PRE_V31_QUARANTINED:DELIVERY_ATTEMPTS_EXHAUSTED')
      * Unrecoverable dead letters (CORRUPT_PAYLOAD:*, ADMISSION_WINDOW_EXPIRED, CONTROL_CONFLICT, expired exhausted, already quarantined, other):
        counted by (tenant_id, error_class), never parsed, never modified, raw payload_json SHA-256 verified unchanged

Default mode is read-only dry-run/preflight (REPEATABLE READ READ ONLY, always ROLLBACK).
Pass --apply to run the single-transaction locked migration, full residual/metadata/dead-letter/frontier
verification, and final schema_version CAS 30 -> 31 (verify-only when already at v31).
Errors and reports emit coordinates, fixed paths, and reason codes only — never raw payloads or secrets.
"""

from __future__ import annotations

import argparse
from collections import Counter
from dataclasses import dataclass, field
import json
import math
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import threading
from typing import Any, Callable, Dict, List, Optional, Sequence, Set, Tuple


SOURCE_SCHEMA_VERSION = 30
TARGET_SCHEMA_VERSION = 31
LONG_MAX = (1 << 63) - 1
MAX_RECURSION_DEPTH = 64

QUARANTINED_PREFIX = "PRE_V31_QUARANTINED:"
EXHAUSTED_ERROR = "DELIVERY_ATTEMPTS_EXHAUSTED"
QUARANTINED_EXHAUSTED_ERROR = f"{QUARANTINED_PREFIX}{EXHAUSTED_ERROR}"

KNOWN_EVENT_BODY_TYPES: Set[str] = {
    "terminal_exited",
    "ask_answered",
    "subagent_completed",
    "agent_stopped",
    "target_deleted",
}

KNOWN_STEERABLE_TYPES: Set[str] = {
    "IndexEvent.Steer.UserMessage",
    "IndexEvent.Steer.AgentMessage",
    "IndexEvent.Steer.TurnAborted",
    "IndexEvent.Steer.Schedule",
    "IndexEvent.Steer.AskUserAnswered",
    "IndexEvent.Steer.SubagentAsk",
    "IndexEvent.Steer.SubagentCompleted",
    "Work.Event.TerminalExited",
    "Work.Event.DynamicEventObserved",
    "Work.Event.AwaitTimedOut",
}

CONTROL_TYPES_REQUIRED_TARGET: Set[str] = {
    "await_timeout",
    "revert",
    "progress_note",
}

CONTROL_TYPES_OPTIONAL_TARGET: Set[str] = {
    "steer",
    "resume",
    "reconfigure_execution",
    "compact",
}

ALL_CONTROL_TYPES: Set[str] = CONTROL_TYPES_REQUIRED_TARGET | CONTROL_TYPES_OPTIONAL_TARGET

DURATION_RE = re.compile(r"^[0-9]+(ms|s|min)$")
ZERO_OR_DURATION_RE = re.compile(r"^(0|[0-9]+(ms|s|min))$")
SENTINEL_PREFIX = "__KODEX_V31_END_"

JsonPath = Tuple[Any, ...]


class MigrationError(RuntimeError):
    def __init__(self, code: str, message: str, *, unknown_outcome: bool = False) -> None:
        super().__init__(message)
        self.code = code
        self.unknown_outcome = unknown_outcome


class PayloadError(Exception):
    def __init__(self, reason: str, path: JsonPath) -> None:
        super().__init__(f"{reason} at {format_path(path)}")
        self.reason = reason
        self.path = path


def format_path(path: JsonPath) -> str:
    if not path:
        return "$"
    parts: List[str] = ["$"]
    for segment in path:
        if isinstance(segment, int):
            parts.append(f"[{segment}]")
        elif re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", segment):
            parts.append(f".{segment}")
        else:
            parts.append(f"[{json.dumps(segment, ensure_ascii=False)}]")
    return "".join(parts)


def quote_pg_ident(ident: str) -> str:
    if not ident or "\x00" in ident:
        raise MigrationError("invalid_identifier", "PostgreSQL identifier must be non-empty without NUL.")
    return '"' + ident.replace('"', '""') + '"'


def sql_lit(value: str) -> str:
    if "\x00" in value:
        raise MigrationError("invalid_sql_literal", "SQL literal must not contain NUL.")
    return "'" + value.replace("'", "''") + "'"


def hex_to_utf8(hex_text: str) -> str:
    try:
        return bytes.fromhex(hex_text).decode("utf-8")
    except (ValueError, UnicodeDecodeError) as exc:
        raise MigrationError("invalid_utf8_hex", f"Invalid UTF-8 hex received from psql: {exc}") from exc


def utf8_to_hex(text: str) -> str:
    try:
        return text.encode("utf-8").hex()
    except UnicodeEncodeError as exc:
        raise MigrationError("invalid_utf8_encode", f"Failed to encode text as UTF-8: {exc}") from exc


def sql_hex_text(hex_text: str) -> str:
    if not re.fullmatch(r"[0-9a-fA-F]*", hex_text):
        raise MigrationError("invalid_hex", "Internal hex buffer contained non-hex characters.")
    return f"pg_catalog.convert_from(pg_catalog.decode('{hex_text}', 'hex'), 'UTF8')"


def classify_dead_letter_error(raw: str) -> str:
    if raw == EXHAUSTED_ERROR:
        return EXHAUSTED_ERROR
    if raw == "ADMISSION_WINDOW_EXPIRED":
        return "ADMISSION_WINDOW_EXPIRED"
    if raw == "CONTROL_CONFLICT":
        return "CONTROL_CONFLICT"
    if raw.startswith("CORRUPT_PAYLOAD"):
        return "CORRUPT_PAYLOAD"
    if raw.startswith(QUARANTINED_PREFIX):
        return "PRE_V31_QUARANTINED"
    return "OTHER_DEAD_LETTER"


# ---------------------------------------------------------------------------
# Strict JSON codec (exact arbitrary-precision ints, rejects duplicate keys
# and NaN/Infinity, preserves insertion order and escaped \u0000).
# ---------------------------------------------------------------------------

def _reject_constant(token: str) -> Any:
    raise ValueError(f"invalid_json_constant:{token}")


def _strict_object_pairs(pairs: List[Tuple[str, Any]]) -> Dict[str, Any]:
    out: Dict[str, Any] = {}
    for key, val in pairs:
        if key in out:
            raise ValueError("duplicate_json_key")
        out[key] = val
    return out


def strict_json_loads(raw: str, path: JsonPath) -> Any:
    if not isinstance(raw, str):
        raise PayloadError("expected_json_string", path)
    try:
        return json.loads(
            raw,
            object_pairs_hook=_strict_object_pairs,
            parse_constant=_reject_constant,
        )
    except ValueError as exc:
        msg = str(exc)
        if msg == "duplicate_json_key":
            raise PayloadError("duplicate_json_key", path) from exc
        if msg.startswith("invalid_json_constant:"):
            raise PayloadError("invalid_json_constant", path) from exc
        raise PayloadError("malformed_json", path) from exc


def json_dumps_exact(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), allow_nan=False)


def check_revert_clock(value: Any, path: JsonPath) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or value < 0 or value > LONG_MAX:
        raise PayloadError("invalid_revert_clock_value", path)
    return value


def rename_key_in_place(obj: Dict[str, Any], old_key: str, new_key: str) -> Dict[str, Any]:
    out: Dict[str, Any] = {}
    for k, v in obj.items():
        out[new_key if k == old_key else k] = v
    return out


@dataclass
class TransformTrace:
    changed: bool = False
    renames: Dict[Tuple[JsonPath, str], str] = field(default_factory=dict)
    nested_json_paths: Set[JsonPath] = field(default_factory=set)
    renamed_paths: List[str] = field(default_factory=list)
    already_current_paths: List[str] = field(default_factory=list)
    optional_absent_paths: List[str] = field(default_factory=list)

    def record_rename(self, parent: JsonPath, old_key: str, new_key: str, stat_key: str) -> None:
        self.changed = True
        self.renames[(parent, old_key)] = new_key
        self.renamed_paths.append(stat_key)

    def record_current(self, stat_key: str) -> None:
        self.already_current_paths.append(stat_key)

    def record_absent(self, stat_key: str) -> None:
        self.optional_absent_paths.append(stat_key)


def assert_only_target_keys_renamed(
    before: Any,
    after: Any,
    renames: Dict[Tuple[JsonPath, str], str],
    nested_json_paths: Set[JsonPath],
    path: JsonPath = (),
) -> None:
    if type(before) is not type(after):
        raise PayloadError("structural_diff_type_changed", path)
    if isinstance(before, dict):
        if len(before) != len(after):
            raise PayloadError("structural_diff_key_count_changed", path)
        for (bk, bv), (ak, av) in zip(before.items(), after.items()):
            expected_ak = renames.get((path, bk), bk)
            if ak != expected_ak:
                raise PayloadError("structural_diff_unexpected_key_change", path + (bk,))
            child_path = path + (bk,)
            if child_path in nested_json_paths:
                if type(bv) is not str or type(av) is not str:
                    raise PayloadError("structural_diff_nested_json_type_changed", child_path)
                continue
            assert_only_target_keys_renamed(bv, av, renames, nested_json_paths, child_path)
        return
    if isinstance(before, list):
        if len(before) != len(after):
            raise PayloadError("structural_diff_array_length_changed", path)
        for idx, (bv, av) in enumerate(zip(before, after)):
            assert_only_target_keys_renamed(bv, av, renames, nested_json_paths, path + (idx,))
        return
    if isinstance(before, float):
        if before != after or math.copysign(1.0, before) != math.copysign(1.0, after):
            raise PayloadError("structural_diff_float_changed", path)
        return
    if before != after:
        raise PayloadError("structural_diff_value_changed", path)


def _transform_clock_field(
    obj: Dict[str, Any],
    *,
    old_key: str,
    new_key: str,
    required: bool,
    path: JsonPath,
    stat_key: str,
    trace: TransformTrace,
) -> Tuple[Dict[str, Any], Optional[int]]:
    has_old = old_key in obj
    has_new = new_key in obj
    if has_old and has_new:
        raise PayloadError("mixed_clock_keys", path + (old_key,))
    if has_old:
        val = check_revert_clock(obj[old_key], path + (old_key,))
        trace.record_rename(path, old_key, new_key, stat_key)
        return rename_key_in_place(obj, old_key, new_key), val
    if has_new:
        val = check_revert_clock(obj[new_key], path + (new_key,))
        trace.record_current(stat_key)
        return obj, val
    if required:
        raise PayloadError("missing_required_clock_key", path + (old_key,))
    trace.record_absent(stat_key)
    return obj, None


def _transform_ask_answered_body(
    body: Dict[str, Any],
    path: JsonPath,
    stat_prefix: str,
    trace: TransformTrace,
) -> Dict[str, Any]:
    if "body" in body:
        raise PayloadError("ambiguous_event_wrapper", path)
    updated, _ = _transform_clock_field(
        body,
        old_key="epoch",
        new_key="resolved_revert_clock",
        required=True,
        path=path,
        stat_key=f"{stat_prefix}.ask_answered.epoch",
        trace=trace,
    )
    return updated


def transform_event_payload(
    node: Any,
    *,
    require_wrapper: bool,
    path: JsonPath,
    stat_prefix: str,
    trace: TransformTrace,
) -> Any:
    if not isinstance(node, dict):
        raise PayloadError("expected_event_object", path)
    has_type = "type" in node
    has_body = "body" in node
    if require_wrapper:
        if has_type or not has_body:
            raise PayloadError("expected_event_record_wrapper", path)
    if has_body and not has_type:
        body = node["body"]
        if not isinstance(body, dict) or not isinstance(body.get("type"), str):
            raise PayloadError("invalid_event_body_object", path + ("body",))
        body_type = body["type"]
        if body_type not in KNOWN_EVENT_BODY_TYPES:
            raise PayloadError("unknown_event_body_type", path + ("body", "type"))
        if body_type != "ask_answered":
            return node
        new_body = _transform_ask_answered_body(body, path + ("body",), f"{stat_prefix}.body", trace)
        if new_body is body:
            return node
        out = dict(node)
        out["body"] = new_body
        return out
    if has_type and isinstance(node.get("type"), str):
        body_type = node["type"]
        if body_type not in KNOWN_EVENT_BODY_TYPES:
            raise PayloadError("unknown_event_body_type", path + ("type",))
        if body_type == "ask_answered":
            return _transform_ask_answered_body(node, path, stat_prefix, trace)
        return node
    raise PayloadError("invalid_event_payload_shape", path)


def transform_nested_event_json_string(
    container: Dict[str, Any],
    *,
    path: JsonPath,
    stat_prefix: str,
    trace: TransformTrace,
) -> Dict[str, Any]:
    raw_inner = container.get("payload_json")
    if not isinstance(raw_inner, str):
        raise PayloadError("expected_payload_json_string", path + ("payload_json",))
    inner_path = path + ("payload_json",)
    inner_obj = strict_json_loads(raw_inner, inner_path)
    inner_trace = TransformTrace()
    new_inner = transform_event_payload(
        inner_obj,
        require_wrapper=False,
        path=(),
        stat_prefix=f"{stat_prefix}.payload_json",
        trace=inner_trace,
    )
    trace.already_current_paths.extend(inner_trace.already_current_paths)
    trace.optional_absent_paths.extend(inner_trace.optional_absent_paths)
    if not inner_trace.changed:
        return container
    assert_only_target_keys_renamed(inner_obj, new_inner, inner_trace.renames, inner_trace.nested_json_paths)
    encoded_inner = json_dumps_exact(new_inner)
    trace.changed = True
    trace.nested_json_paths.add(inner_path)
    trace.renamed_paths.extend(inner_trace.renamed_paths)
    out = dict(container)
    out["payload_json"] = encoded_inner
    return out


def _transform_subagent_ask(
    obj: Dict[str, Any],
    path: JsonPath,
    stat_prefix: str,
    trace: TransformTrace,
) -> Dict[str, Any]:
    updated, _ = _transform_clock_field(
        obj,
        old_key="expected_epoch",
        new_key="child_revert_clock",
        required=True,
        path=path,
        stat_key=f"{stat_prefix}.SubagentAsk.expected_epoch",
        trace=trace,
    )
    return updated


def _transform_dynamic_event_observed(
    obj: Dict[str, Any],
    path: JsonPath,
    stat_prefix: str,
    trace: TransformTrace,
) -> Dict[str, Any]:
    payload = obj.get("payload")
    if payload is None:
        return obj
    new_payload = transform_event_payload(
        payload,
        require_wrapper=False,
        path=path + ("payload",),
        stat_prefix=f"{stat_prefix}.DynamicEventObserved.payload",
        trace=trace,
    )
    if new_payload is payload:
        return obj
    out = dict(obj)
    out["payload"] = new_payload
    return out


def _transform_ask_user_snapshot(
    obj: Dict[str, Any],
    path: JsonPath,
    stat_prefix: str,
    trace: TransformTrace,
) -> Dict[str, Any]:
    entries = obj.get("entries")
    if not isinstance(entries, list):
        raise PayloadError("expected_ask_entries_array", path + ("entries",))
    new_entries: List[Any] = []
    mutated = False
    for idx, entry in enumerate(entries):
        entry_path = path + ("entries", idx)
        if not isinstance(entry, dict):
            raise PayloadError("expected_ask_entry_object", entry_path)
        answer = entry.get("answer")
        if answer is None:
            new_entries.append(entry)
            continue
        ans_path = entry_path + ("answer",)
        if not isinstance(answer, dict):
            raise PayloadError("expected_ask_answer_object", ans_path)
        new_answer, _ = _transform_clock_field(
            answer,
            old_key="resolved_epoch",
            new_key="resolved_revert_clock",
            required=False,
            path=ans_path,
            stat_key=f"{stat_prefix}.Snapshot.AskUser.entries[].answer.resolved_epoch",
            trace=trace,
        )
        if new_answer is not answer:
            mutated = True
            new_entry = dict(entry)
            new_entry["answer"] = new_answer
            new_entries.append(new_entry)
        else:
            new_entries.append(entry)
    if not mutated:
        return obj
    out = dict(obj)
    out["entries"] = new_entries
    return out


def _check_pending_tools_no_inline_outcome(obj: Dict[str, Any], path: JsonPath) -> None:
    items = obj.get("items")
    if not isinstance(items, list):
        raise PayloadError("expected_pending_tools_items_array", path + ("items",))
    for idx, item in enumerate(items):
        item_path = path + ("items", idx)
        if not isinstance(item, dict):
            raise PayloadError("expected_pending_tool_item_object", item_path)
        if "immediate_outcome" in item:
            raise PayloadError("unexpected_inline_immediate_outcome", item_path + ("immediate_outcome",))


def _transform_await_event_commit(
    obj: Dict[str, Any],
    path: JsonPath,
    stat_prefix: str,
    trace: TransformTrace,
) -> Dict[str, Any]:
    result = obj.get("result")
    res_path = path + ("result",)
    if not isinstance(result, dict) or not isinstance(result.get("type"), str):
        raise PayloadError("invalid_await_event_result", res_path)
    res_type = result["type"]
    if res_type == "failure":
        return obj
    if res_type != "output":
        raise PayloadError("unexpected_await_event_result_type", res_path + ("type",))
    val_path = res_path + ("value",)
    value = result.get("value")
    if not isinstance(value, dict):
        raise PayloadError("invalid_await_event_output_value", val_path)
    payload = value.get("payload")
    if payload is None:
        return obj
    new_payload = transform_event_payload(
        payload,
        require_wrapper=False,
        path=val_path + ("payload",),
        stat_prefix=f"{stat_prefix}.AwaitEvent.result.value.payload",
        trace=trace,
    )
    if new_payload is payload:
        return obj
    new_value = dict(value)
    new_value["payload"] = new_payload
    new_result = dict(result)
    new_result["value"] = new_value
    out = dict(obj)
    out["result"] = new_result
    return out


def transform_agent_commit(
    node: Any,
    *,
    path: JsonPath,
    stat_prefix: str,
    trace: TransformTrace,
    depth: int = 0,
) -> Any:
    if depth > MAX_RECURSION_DEPTH:
        raise PayloadError("max_recursion_depth_exceeded", path)
    if not isinstance(node, dict) or not isinstance(node.get("type"), str):
        raise PayloadError("expected_commit_object_with_type", path)
    ctype = node["type"]
    if ctype == "Snapshot.AskUser":
        return _transform_ask_user_snapshot(node, path, stat_prefix, trace)
    if ctype == "Snapshot.PendingTools":
        _check_pending_tools_no_inline_outcome(node, path)
        return node
    if ctype == "IndexEvent.Steer.SubagentAsk":
        return _transform_subagent_ask(node, path, f"{stat_prefix}.IndexEvent.Steer", trace)
    if ctype == "Work.Event.DynamicEventObserved":
        return _transform_dynamic_event_observed(node, path, f"{stat_prefix}.Work.Event", trace)
    if ctype == "Work.CompletedTool.AwaitEvent":
        return _transform_await_event_commit(node, path, f"{stat_prefix}.Work.CompletedTool", trace)
    if ctype in ("CompactionPoint.Native", "CompactionPoint.Summary", "CompactionPoint.Handoff"):
        if "retained_items" not in node:
            return node
        retained = node["retained_items"]
        if not isinstance(retained, list):
            raise PayloadError("expected_retained_items_array", path + ("retained_items",))
        new_retained: List[Any] = []
        mutated = False
        for idx, item in enumerate(retained):
            item_path = path + ("retained_items", idx)
            if not isinstance(item, dict) or not isinstance(item.get("type"), str):
                raise PayloadError("expected_retained_item_object", item_path)
            if item["type"] == "IndexEvent.Steer.SubagentAsk":
                new_item = _transform_subagent_ask(
                    item,
                    item_path,
                    f"{stat_prefix}.{ctype}.retained_items[]",
                    trace,
                )
                if new_item is not item:
                    mutated = True
                new_retained.append(new_item)
            else:
                new_retained.append(item)
        if not mutated:
            return node
        out = dict(node)
        out["retained_items"] = new_retained
        return out
    if ctype in ("CompactionPoint.Pruned", "CompactionPoint.Repaired"):
        items = node.get("items")
        if not isinstance(items, list):
            raise PayloadError("expected_compaction_items_array", path + ("items",))
        new_items: List[Any] = []
        mutated = False
        for idx, item in enumerate(items):
            new_item = transform_agent_commit(
                item,
                path=path + ("items", idx),
                stat_prefix=f"{stat_prefix}.{ctype}.items[]",
                trace=trace,
                depth=depth + 1,
            )
            if new_item is not item:
                mutated = True
            new_items.append(new_item)
        if not mutated:
            return node
        out = dict(node)
        out["items"] = new_items
        return out
    return node


def transform_frozen_outcome(node: Any, trace: TransformTrace) -> Any:
    if not isinstance(node, dict):
        raise PayloadError("expected_frozen_outcome_object", ())
    if not isinstance(node.get("event_id"), str):
        raise PayloadError("expected_event_id_string", ("event_id",))
    if not isinstance(node.get("payload_json"), str):
        raise PayloadError("expected_payload_json_string", ("payload_json",))
    return transform_nested_event_json_string(
        node,
        path=(),
        stat_prefix="agent_frozen_outcomes.outcome",
        trace=trace,
    )


def transform_pending_event_payload(node: Any, trace: TransformTrace) -> Any:
    return transform_event_payload(
        node,
        require_wrapper=True,
        path=(),
        stat_prefix="pending_events.payload",
        trace=trace,
    )


def transform_turn_control(node: Any, trace: TransformTrace) -> Any:
    if not isinstance(node, dict) or not isinstance(node.get("type"), str):
        raise PayloadError("expected_control_object_with_type", ())
    ctrl_type = node["type"]
    if ctrl_type not in ALL_CONTROL_TYPES:
        raise PayloadError("unknown_control_type", ("type",))
    required = ctrl_type in CONTROL_TYPES_REQUIRED_TARGET
    updated, clock_val = _transform_clock_field(
        node,
        old_key="targetEpoch",
        new_key="targetRevertClock",
        required=required,
        path=(),
        stat_key=f"pg_wakeup_outbox.{ctrl_type}.targetEpoch",
        trace=trace,
    )
    if ctrl_type == "await_timeout":
        anchor = updated.get("anchor")
        if not isinstance(anchor, dict):
            raise PayloadError("expected_await_timeout_anchor_object", ("anchor",))
        anchor_clock = check_revert_clock(anchor.get("revertClock"), ("anchor", "revertClock"))
        if clock_val != anchor_clock:
            raise PayloadError("await_timeout_clock_mismatch", ("anchor", "revertClock"))
    if ctrl_type != "steer":
        return updated
    events = updated.get("events")
    if not isinstance(events, list):
        raise PayloadError("expected_steer_events_array", ("events",))
    new_events: List[Any] = []
    events_mutated = False
    for idx, ev in enumerate(events):
        ev_path: JsonPath = ("events", idx)
        if not isinstance(ev, dict) or not isinstance(ev.get("type"), str):
            raise PayloadError("expected_steer_event_object", ev_path)
        ev_type = ev["type"]
        if ev_type not in KNOWN_STEERABLE_TYPES:
            raise PayloadError("unknown_steerable_event_type", ev_path + ("type",))
        if ev_type == "IndexEvent.Steer.SubagentAsk":
            new_ev = _transform_subagent_ask(ev, ev_path, "pg_wakeup_outbox.steer.events[]", trace)
        elif ev_type == "Work.Event.DynamicEventObserved":
            new_ev = _transform_dynamic_event_observed(ev, ev_path, "pg_wakeup_outbox.steer.events[]", trace)
        else:
            new_ev = ev
        if new_ev is not ev:
            events_mutated = True
        new_events.append(new_ev)
    out = updated
    if events_mutated:
        out = dict(out)
        out["events"] = new_events
    occurred = out.get("occurred_event")
    if occurred is not None:
        if not isinstance(occurred, dict):
            raise PayloadError("expected_occurred_event_object", ("occurred_event",))
        new_occurred = transform_nested_event_json_string(
            occurred,
            path=("occurred_event",),
            stat_prefix="pg_wakeup_outbox.steer.occurred_event",
            trace=trace,
        )
        if new_occurred is not occurred:
            out = dict(out)
            out["occurred_event"] = new_occurred
    return out


# ---------------------------------------------------------------------------
# Independent residual detectors (used in post-update verification & v31 checks)
# ---------------------------------------------------------------------------

def _event_payload_has_residue(node: Any, *, require_wrapper: bool) -> bool:
    if not isinstance(node, dict):
        return False
    if "body" in node and "type" not in node:
        body = node["body"]
        return isinstance(body, dict) and body.get("type") == "ask_answered" and "epoch" in body
    if require_wrapper:
        return False
    return node.get("type") == "ask_answered" and "epoch" in node


def _nested_event_string_has_residue(container: Dict[str, Any]) -> bool:
    raw = container.get("payload_json")
    if not isinstance(raw, str):
        return True
    inner = strict_json_loads(raw, ("payload_json",))
    return _event_payload_has_residue(inner, require_wrapper=False)


def commit_has_residue(node: Any, depth: int = 0) -> bool:
    if depth > MAX_RECURSION_DEPTH:
        return True
    if not isinstance(node, dict):
        return False
    ctype = node.get("type")
    if ctype == "Snapshot.AskUser":
        entries = node.get("entries")
        if not isinstance(entries, list):
            return True
        for entry in entries:
            if isinstance(entry, dict) and isinstance(entry.get("answer"), dict) and "resolved_epoch" in entry["answer"]:
                return True
        return False
    if ctype == "Snapshot.PendingTools":
        items = node.get("items")
        if not isinstance(items, list):
            return True
        for item in items:
            if isinstance(item, dict) and "immediate_outcome" in item:
                return True
        return False
    if ctype == "IndexEvent.Steer.SubagentAsk":
        return "expected_epoch" in node
    if ctype == "Work.Event.DynamicEventObserved":
        payload = node.get("payload")
        return payload is not None and _event_payload_has_residue(payload, require_wrapper=False)
    if ctype == "Work.CompletedTool.AwaitEvent":
        res = node.get("result")
        if isinstance(res, dict) and res.get("type") == "output" and isinstance(res.get("value"), dict):
            payload = res["value"].get("payload")
            return payload is not None and _event_payload_has_residue(payload, require_wrapper=False)
        return False
    if ctype in ("CompactionPoint.Native", "CompactionPoint.Summary", "CompactionPoint.Handoff"):
        if "retained_items" not in node:
            return False
        retained = node["retained_items"]
        if not isinstance(retained, list):
            return True
        for item in retained:
            if isinstance(item, dict) and item.get("type") == "IndexEvent.Steer.SubagentAsk" and "expected_epoch" in item:
                return True
        return False
    if ctype in ("CompactionPoint.Pruned", "CompactionPoint.Repaired"):
        items = node.get("items")
        if not isinstance(items, list):
            return True
        return any(commit_has_residue(item, depth + 1) for item in items)
    return False


def control_has_residue(node: Any) -> bool:
    if not isinstance(node, dict):
        return True
    if "targetEpoch" in node:
        return True
    if node.get("type") != "steer":
        return False
    events = node.get("events")
    if not isinstance(events, list):
        return True
    for ev in events:
        if not isinstance(ev, dict):
            return True
        if ev.get("type") == "IndexEvent.Steer.SubagentAsk" and "expected_epoch" in ev:
            return True
        if ev.get("type") == "Work.Event.DynamicEventObserved" and ev.get("payload") is not None:
            if _event_payload_has_residue(ev["payload"], require_wrapper=False):
                return True
    occurred = node.get("occurred_event")
    if occurred is not None:
        if not isinstance(occurred, dict):
            return True
        return _nested_event_string_has_residue(occurred)
    return False


# ---------------------------------------------------------------------------
# Single-session interactive psql transport (strictly one PG transaction).
# ---------------------------------------------------------------------------

class PsqlSession:
    def __init__(self, args: argparse.Namespace) -> None:
        self._cmd = [
            args.psql_bin,
            "-X",
            "-w",
            "-q",
            "-t",
            "-A",
            "-v", "ON_ERROR_STOP=1",
            "--pset=pager=off",
            "--pset=footer=off",
            "-F", "\t",
        ]
        if args.database_url:
            self._cmd.append(args.database_url)
        else:
            if args.pg_host:
                self._cmd.extend(["-h", args.pg_host])
            if args.pg_port:
                self._cmd.extend(["-p", str(args.pg_port)])
            self._cmd.extend(["-d", args.target_database])
            if args.pg_user:
                self._cmd.extend(["-U", args.pg_user])

        self._env = os.environ.copy()
        if args.pg_sslmode:
            self._env["PGSSLMODE"] = args.pg_sslmode
        self._proc: Optional[subprocess.Popen[bytes]] = None
        self._stderr_chunks: List[bytes] = []
        self._stderr_bytes = 0
        self._stderr_cap = 128 * 1024
        self._stderr_thread: Optional[threading.Thread] = None
        self._seq = 0
        self._closed = False
        self._committed = False
        self._commit_in_flight = False

    def __enter__(self) -> PsqlSession:
        self._proc = subprocess.Popen(
            self._cmd,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            env=self._env,
            bufsize=0,
        )
        self._stderr_thread = threading.Thread(target=self._drain_stderr, daemon=True)
        self._stderr_thread.start()
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.close(graceful=self._committed and exc_type is None)

    def _drain_stderr(self) -> None:
        assert self._proc is not None and self._proc.stderr is not None
        while True:
            chunk = self._proc.stderr.read(4096)
            if not chunk:
                break
            if self._stderr_bytes < self._stderr_cap:
                keep = chunk[: self._stderr_cap - self._stderr_bytes]
                self._stderr_chunks.append(keep)
                self._stderr_bytes += len(keep)

    def _stderr_summary(self) -> str:
        if self._stderr_thread is not None:
            self._stderr_thread.join(timeout=2.0)
        text = b"".join(self._stderr_chunks).decode("utf-8", errors="replace").strip()
        # Return only SQLSTATE/ERROR header line; never dump arbitrary SQL/data context lines.
        lines = [ln.strip() for ln in text.splitlines() if ln.strip()]
        if not lines:
            return "(no stderr)"
        head = lines[0]
        return head[:240]

    def query(self, sql: str) -> List[str]:
        if self._closed or self._proc is None or self._proc.stdin is None or self._proc.stdout is None:
            raise MigrationError("psql_closed", "psql session is closed.")
        self._seq += 1
        sentinel = f"{SENTINEL_PREFIX}{self._seq}__"
        payload = f"{sql.rstrip()}\n\\echo {sentinel}\n".encode("utf-8")
        try:
            self._proc.stdin.write(payload)
            self._proc.stdin.flush()
        except BrokenPipeError as exc:
            rc = self.close(graceful=False)
            raise MigrationError(
                "psql_error",
                f"psql terminated (exit={rc}): {self._stderr_summary()}",
                unknown_outcome=self._commit_in_flight,
            ) from exc
        rows: List[str] = []
        while True:
            raw_line = self._proc.stdout.readline()
            if not raw_line:
                rc = self.close(graceful=False)
                raise MigrationError(
                    "psql_error",
                    f"psql closed stdout unexpectedly (exit={rc}): {self._stderr_summary()}",
                    unknown_outcome=self._commit_in_flight,
                )
            line = raw_line.decode("utf-8", errors="strict").rstrip("\r\n")
            if line == sentinel:
                return rows
            rows.append(line)

    def exec(self, sql: str) -> None:
        out = self.query(sql)
        if out:
            raise MigrationError("unexpected_psql_output", f"Expected no output, received {len(out)} line(s).")

    def scalar(self, sql: str) -> str:
        out = self.query(sql)
        if len(out) != 1:
            raise MigrationError("unexpected_scalar_rowcount", f"Expected 1 row, received {len(out)}.")
        return out[0]

    def commit(self) -> None:
        self._commit_in_flight = True
        try:
            self.exec("COMMIT;")
        except MigrationError as exc:
            raise MigrationError("commit_outcome_unknown", str(exc), unknown_outcome=True) from exc
        self._committed = True
        self._commit_in_flight = False
        rc = self.close(graceful=True)
        if rc != 0:
            raise MigrationError(
                "commit_outcome_unknown",
                f"psql exited with code {rc} after COMMIT: {self._stderr_summary()}",
                unknown_outcome=True,
            )

    def rollback_and_close(self) -> None:
        if not self._closed and not self._committed and self._proc is not None and self._proc.poll() is None:
            try:
                self.exec("ROLLBACK;")
            except MigrationError:
                pass
        self.close(graceful=True)

    def close(self, *, graceful: bool) -> int:
        if self._closed:
            return self._proc.returncode if self._proc is not None and self._proc.returncode is not None else 0
        self._closed = True
        if self._proc is None:
            return 0
        if self._proc.stdin is not None:
            try:
                if graceful:
                    self._proc.stdin.write(b"\\q\n")
                    self._proc.stdin.flush()
                self._proc.stdin.close()
            except OSError:
                pass
        try:
            rc = self._proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            self._proc.terminate()
            try:
                rc = self._proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                self._proc.kill()
                rc = self._proc.wait(timeout=5)
        if self._stderr_thread is not None:
            self._stderr_thread.join(timeout=2.0)
        if self._proc.stdout is not None:
            self._proc.stdout.close()
        if self._proc.stderr is not None:
            self._proc.stderr.close()
        return rc


# ---------------------------------------------------------------------------
# Metadata digests & SQL verification helpers
# ---------------------------------------------------------------------------

def _hash_lane_agg(expr_sql: str) -> str:
    h = f"pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to({expr_sql}, 'UTF8')), 'hex')"
    return (
        f"COALESCE(pg_catalog.sum(('x' || pg_catalog.substr({h}, 1, 15))::bit(60)::bigint::numeric)::text, '0') || ':' || "
        f"COALESCE(pg_catalog.bit_xor(('x' || pg_catalog.substr({h}, 1, 16))::bit(64)::bigint)::text, '0') || ':' || "
        f"COALESCE(pg_catalog.bit_xor(('x' || pg_catalog.substr({h}, 17, 16))::bit(64)::bigint)::text, '0') || ':' || "
        f"COALESCE(pg_catalog.bit_xor(('x' || pg_catalog.substr({h}, 33, 16))::bit(64)::bigint)::text, '0') || ':' || "
        f"COALESCE(pg_catalog.bit_xor(('x' || pg_catalog.substr({h}, 49, 16))::bit(64)::bigint)::text, '0')"
    )


def _table_digest(db: PsqlSession, schema_q: str, table: str, expr_sql: str, alias: str = "t") -> Tuple[int, str]:
    sql = (
        f"SELECT pg_catalog.count(*), {_hash_lane_agg(expr_sql)} "
        f"FROM {schema_q}.{quote_pg_ident(table)} {alias};"
    )
    count_s, digest = db.scalar(sql).split("\t", 1)
    return int(count_s), digest


def _ts_utc(expr: str) -> str:
    return (
        f"CASE WHEN {expr} IS NULL THEN '-' "
        f"WHEN pg_catalog.isfinite({expr}) THEN pg_catalog.to_char({expr} AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"') "
        f"ELSE ({expr})::text END"
    )


def capture_metadata_digests(db: PsqlSession, schema_q: str) -> Dict[str, Any]:
    commits_expr = (
        "c.id::text || ':' || c.agent_id::text || ':' || c.commit_index::text || ':' || c.part_index::text || ':' || "
        "c.commit_type || ':' || " + _ts_utc("c.created_at") + " || ':' || "
        "COALESCE(pg_catalog.encode(pg_catalog.convert_to(c.source_event_id, 'UTF8'), 'hex'), '-')"
    )
    frozen_expr = (
        "f.commit_id::text || ':' || f.item_index::text || ':' || "
        "pg_catalog.encode(pg_catalog.convert_to(f.terminal_environments::text, 'UTF8'), 'hex')"
    )
    pending_expr = (
        "pg_catalog.encode(pg_catalog.convert_to(p.event_id, 'UTF8'), 'hex') || ':' || "
        "pg_catalog.encode(pg_catalog.convert_to(p.tenant_id, 'UTF8'), 'hex') || ':' || "
        "COALESCE(pg_catalog.encode(pg_catalog.convert_to(p.terminal_environment_id, 'UTF8'), 'hex'), '-') || ':' || "
        "pg_catalog.array_to_string(p.listeners, ',') || ':' || "
        + _ts_utc("p.deadline") + " || ':' || "
        + _ts_utc("p.created_at") + " || ':' || "
        + _ts_utc("p.updated_at")
    )
    outbox_expr = (
        "o.id::text || ':' || o.agent_id::text || ':' || "
        "pg_catalog.encode(pg_catalog.convert_to(o.command_id, 'UTF8'), 'hex') || ':' || "
        "COALESCE(pg_catalog.encode(pg_catalog.convert_to(o.claim_token, 'UTF8'), 'hex'), '-') || ':' || "
        + _ts_utc("o.claim_until") + " || ':' || "
        "o.attempts::text || ':' || "
        + _ts_utc("o.next_attempt_at") + " || ':' || "
        "COALESCE(o.not_after_ms::text, '-') || ':' || "
        + _ts_utc("o.created_at")
    )
    c_cnt, c_dig = _table_digest(db, schema_q, "agent_commits", commits_expr, "c")
    f_cnt, f_dig = _table_digest(db, schema_q, "agent_frozen_outcomes", frozen_expr, "f")
    p_cnt, p_dig = _table_digest(db, schema_q, "pending_events", pending_expr, "p")
    o_cnt, o_dig = _table_digest(db, schema_q, "pg_wakeup_outbox", outbox_expr, "o")
    agents_cnt = int(db.scalar(f"SELECT pg_catalog.count(*) FROM {schema_q}.agents;"))

    commit_type_rows = db.query(
        f"SELECT pg_catalog.encode(pg_catalog.convert_to(a.tenant_id, 'UTF8'), 'hex'), "
        f"pg_catalog.encode(pg_catalog.convert_to(c.commit_type, 'UTF8'), 'hex'), pg_catalog.count(*) "
        f"FROM {schema_q}.agent_commits c JOIN {schema_q}.agents a ON a.agent_id = c.agent_id "
        f"GROUP BY 1, 2 ORDER BY 1, 2;"
    )
    by_tenant_type = {
        f"{hex_to_utf8(t)}|{hex_to_utf8(ct)}": int(n)
        for t, ct, n in (r.split("\t") for r in commit_type_rows)
    }
    return {
        "agents_count": agents_cnt,
        "agent_commits": {"count": c_cnt, "digest": c_dig, "by_tenant_type": by_tenant_type},
        "agent_frozen_outcomes": {"count": f_cnt, "digest": f_dig},
        "pending_events": {"count": p_cnt, "digest": p_dig},
        "pg_wakeup_outbox": {"count": o_cnt, "digest": o_dig},
    }


def _make_empty_table_report() -> Dict[str, Any]:
    return {
        "total_rows_before": 0,
        "total_rows_after": 0,
        "scanned_candidates": 0,
        "changed_rows": 0,
        "remaining_old_keys": 0,
        "by_tenant": {},
        "by_type": {},
        "by_path": {},
    }


def _record_trace_stats(
    table_rep: Dict[str, Any],
    *,
    tenant_id: str,
    type_name: str,
    trace: TransformTrace,
) -> None:
    table_rep["scanned_candidates"] += 1
    if trace.changed:
        table_rep["changed_rows"] += 1

    t_bucket = table_rep["by_tenant"].setdefault(
        tenant_id,
        {"candidates": 0, "changed": 0, "already_current": 0, "optional_absent": 0, "remaining_old_keys": 0},
    )
    t_bucket["candidates"] += 1
    if trace.changed:
        t_bucket["changed"] += 1
    if trace.already_current_paths:
        t_bucket["already_current"] += len(trace.already_current_paths)
    if trace.optional_absent_paths:
        t_bucket["optional_absent"] += len(trace.optional_absent_paths)

    ty_bucket = table_rep["by_type"].setdefault(
        type_name,
        {"candidates": 0, "changed": 0, "already_current": 0, "optional_absent": 0},
    )
    ty_bucket["candidates"] += 1
    if trace.changed:
        ty_bucket["changed"] += 1
    ty_bucket["already_current"] += len(trace.already_current_paths)
    ty_bucket["optional_absent"] += len(trace.optional_absent_paths)

    for p in trace.renamed_paths:
        pb = table_rep["by_path"].setdefault(p, {"renamed": 0, "already_current": 0, "optional_absent": 0})
        pb["renamed"] += 1
    for p in trace.already_current_paths:
        pb = table_rep["by_path"].setdefault(p, {"renamed": 0, "already_current": 0, "optional_absent": 0})
        pb["already_current"] += 1
    for p in trace.optional_absent_paths:
        pb = table_rep["by_path"].setdefault(p, {"renamed": 0, "already_current": 0, "optional_absent": 0})
        pb["optional_absent"] += 1


# ---------------------------------------------------------------------------
# Preflight & table validators
# ---------------------------------------------------------------------------

def preflight_and_lock(
    db: PsqlSession,
    args: argparse.Namespace,
    *,
    apply_mode: bool,
) -> int:
    schema_lit = sql_lit(args.target_schema)
    db_lit = sql_lit(args.target_database)
    schema_q = quote_pg_ident(args.target_schema)

    if apply_mode:
        db.exec("BEGIN TRANSACTION ISOLATION LEVEL READ COMMITTED;")
    else:
        db.exec("BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;")
    db.exec("SET LOCAL search_path = pg_catalog, pg_temp;")
    db.exec(f"SET LOCAL lock_timeout = {sql_lit(args.lock_timeout)};")
    db.exec(f"SET LOCAL statement_timeout = {sql_lit(args.statement_timeout)};")
    db.exec(f"SET LOCAL idle_in_transaction_session_timeout = {sql_lit(args.idle_in_tx_timeout)};")
    db.exec("SET LOCAL row_security = on;")
    db.exec("SET LOCAL TimeZone = 'UTC';")

    db.exec(
        f"""
        DO $preflight$
        DECLARE
            v_target_db TEXT := {db_lit};
            v_target_schema TEXT := {schema_lit};
            v_ns_oid OID;
            v_bad_grantee TEXT;
        BEGIN
            IF pg_catalog.current_database() IS DISTINCT FROM v_target_db THEN
                RAISE EXCEPTION 'Target database mismatch: expected %, connected %', v_target_db, pg_catalog.current_database();
            END IF;
            IF v_target_schema = '' OR v_target_schema LIKE 'pg\\_%' OR v_target_schema = 'information_schema' THEN
                RAISE EXCEPTION 'Invalid target schema: %', v_target_schema;
            END IF;
            SELECT oid INTO v_ns_oid FROM pg_catalog.pg_namespace WHERE nspname = v_target_schema;
            IF v_ns_oid IS NULL THEN
                RAISE EXCEPTION 'Target schema % does not exist', v_target_schema;
            END IF;
            IF pg_catalog.has_schema_privilege('public', v_ns_oid, 'CREATE') THEN
                RAISE EXCEPTION 'Untrusted schema %: PUBLIC holds CREATE', v_target_schema;
            END IF;
            SELECT CASE WHEN a.grantee = 0 THEN 'PUBLIC' ELSE COALESCE(r.rolname, a.grantee::text) END
            INTO v_bad_grantee
            FROM pg_catalog.pg_namespace n
            CROSS JOIN LATERAL pg_catalog.aclexplode(n.nspacl) a
            LEFT JOIN pg_catalog.pg_roles r ON r.oid = a.grantee
            WHERE n.oid = v_ns_oid
              AND a.privilege_type = 'CREATE'
              AND (a.grantee = 0 OR (NOT COALESCE(r.rolsuper, FALSE) AND NOT pg_catalog.pg_has_role(a.grantee, n.nspowner, 'USAGE')))
            LIMIT 1;
            IF v_bad_grantee IS NOT NULL THEN
                RAISE EXCEPTION 'Untrusted schema %: role % holds CREATE', v_target_schema, v_bad_grantee;
            END IF;
            PERFORM pg_catalog.set_config('search_path', pg_catalog.format('%I, pg_catalog, pg_temp', v_target_schema), TRUE);
            IF pg_catalog.current_schema() IS DISTINCT FROM v_target_schema THEN
                RAISE EXCEPTION 'Failed to select target schema %', v_target_schema;
            END IF;
        END $preflight$;
        """
    )

    if apply_mode:
        db.exec(f"LOCK TABLE ONLY {schema_q}.schema_version IN ACCESS EXCLUSIVE MODE;")

    version_str = db.scalar(
        f"""
        DO $ver_check$
        DECLARE
            v_schema TEXT := {schema_lit};
            v_ns_oid OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = v_schema);
            v_sv_oid OID := (SELECT oid FROM pg_catalog.pg_class WHERE relnamespace = v_ns_oid AND relname = 'schema_version');
            v_actual JSONB;
            v_cnt BIGINT;
            v_ver INTEGER;
        BEGIN
            IF v_sv_oid IS NULL THEN
                RAISE EXCEPTION 'Missing schema_version table';
            END IF;
            SELECT pg_catalog.jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
            INTO v_actual
            FROM pg_catalog.pg_attribute a
            JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
            WHERE a.attrelid = v_sv_oid AND a.attnum > 0 AND NOT a.attisdropped;
            IF v_actual IS DISTINCT FROM '{{"singleton":"bool!","version":"int4!"}}'::jsonb THEN
                RAISE EXCEPTION 'Unexpected schema_version column layout';
            END IF;
            IF NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_constraint k
                WHERE k.conrelid = v_sv_oid AND k.convalidated AND k.contype = 'p'
                  AND pg_catalog.pg_get_constraintdef(k.oid) = 'PRIMARY KEY (singleton)'
            ) OR NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_constraint k
                WHERE k.conrelid = v_sv_oid AND k.convalidated AND k.contype = 'c'
                  AND pg_catalog.pg_get_constraintdef(k.oid) = 'CHECK (singleton)'
            ) THEN
                RAISE EXCEPTION 'Invalid schema_version constraints';
            END IF;
            SELECT pg_catalog.count(*) INTO v_cnt FROM {schema_q}.schema_version;
            IF v_cnt <> 1 OR NOT EXISTS (SELECT 1 FROM {schema_q}.schema_version WHERE singleton IS TRUE) THEN
                RAISE EXCEPTION 'Expected singleton schema_version row';
            END IF;
            SELECT version INTO STRICT v_ver FROM {schema_q}.schema_version WHERE singleton IS TRUE;
            IF v_ver NOT IN ({SOURCE_SCHEMA_VERSION}, {TARGET_SCHEMA_VERSION}) THEN
                RAISE EXCEPTION 'Expected schema_version % or %, found %', {SOURCE_SCHEMA_VERSION}, {TARGET_SCHEMA_VERSION}, v_ver;
            END IF;
        END $ver_check$;
        SELECT version FROM {schema_q}.schema_version WHERE singleton IS TRUE;
        """
    )
    version = int(version_str)

    if apply_mode:
        if version == SOURCE_SCHEMA_VERSION:
            db.exec(f"LOCK TABLE ONLY {schema_q}.agents IN SHARE MODE;")
            db.exec(f"LOCK TABLE ONLY {schema_q}.agent_commits IN SHARE ROW EXCLUSIVE MODE;")
            db.exec(f"LOCK TABLE ONLY {schema_q}.agent_frozen_outcomes IN SHARE ROW EXCLUSIVE MODE;")
            db.exec(f"LOCK TABLE ONLY {schema_q}.pending_events IN SHARE ROW EXCLUSIVE MODE;")
            db.exec(f"LOCK TABLE ONLY {schema_q}.pg_wakeup_outbox IN SHARE ROW EXCLUSIVE MODE;")
        else:
            db.exec(f"LOCK TABLE ONLY {schema_q}.agents IN SHARE MODE;")
            db.exec(f"LOCK TABLE ONLY {schema_q}.agent_commits IN SHARE MODE;")
            db.exec(f"LOCK TABLE ONLY {schema_q}.agent_frozen_outcomes IN SHARE MODE;")
            db.exec(f"LOCK TABLE ONLY {schema_q}.pending_events IN SHARE MODE;")
            db.exec(f"LOCK TABLE ONLY {schema_q}.pg_wakeup_outbox IN SHARE MODE;")

    db.exec(
        f"""
        DO $layout_check$
        DECLARE
            v_schema TEXT := {schema_lit};
            v_ns_oid OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = v_schema);
            v_require_owner BOOLEAN := {'TRUE' if apply_mode and version == SOURCE_SCHEMA_VERSION else 'FALSE'};
            v_tbl TEXT;
            v_oid OID;
            v_cols TEXT[];
            v_spec RECORD;
            v_rls BOOLEAN;
            v_force BOOLEAN;
            v_owner OID;
        BEGIN
            IF pg_catalog.current_setting('row_security') IS DISTINCT FROM 'on' THEN
                RAISE EXCEPTION 'row_security must remain on';
            END IF;
            FOREACH v_tbl IN ARRAY ARRAY['schema_version', 'agents', 'agent_commits', 'agent_frozen_outcomes', 'pending_events', 'pg_wakeup_outbox', 'users', 'tenants'] LOOP
                SELECT c.oid, c.relrowsecurity, c.relforcerowsecurity, c.relowner
                INTO v_oid, v_rls, v_force, v_owner
                FROM pg_catalog.pg_class c
                WHERE c.relnamespace = v_ns_oid AND c.relname = v_tbl
                  AND c.relkind = 'r' AND c.relpersistence = 'p'
                  AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_inherits i WHERE i.inhrelid = c.oid OR i.inhparent = c.oid);
                IF v_oid IS NULL THEN
                    RAISE EXCEPTION 'Missing or non-ordinary table %', v_tbl;
                END IF;
                IF v_require_owner AND v_tbl IN ('schema_version', 'agents', 'agent_commits', 'agent_frozen_outcomes', 'pending_events', 'pg_wakeup_outbox')
                   AND v_owner <> current_user::regrole THEN
                    RAISE EXCEPTION 'Table % must be owned by current_user for offline --apply', v_tbl;
                END IF;
                IF v_tbl IN ('agents', 'agent_commits') THEN
                    IF NOT (v_rls AND v_force) THEN
                        RAISE EXCEPTION 'Expected ENABLE+FORCE RLS on %', v_tbl;
                    END IF;
                    -- Under FORCE RLS, access policies require INSERT privilege for full cross-tenant and private-payload visibility.
                    IF NOT pg_catalog.has_table_privilege(current_user, v_oid, 'INSERT') THEN
                        RAISE EXCEPTION 'Current role lacks INSERT privilege on % required by RLS access policies for full maintenance visibility', v_tbl;
                    END IF;
                ELSIF v_rls THEN
                    RAISE EXCEPTION 'Unexpected RLS enabled on %', v_tbl;
                END IF;
                IF NOT pg_catalog.has_table_privilege(current_user, v_oid, 'SELECT') THEN
                    RAISE EXCEPTION 'Current role lacks SELECT on %', v_tbl;
                END IF;
                IF v_require_owner AND v_tbl IN ('schema_version', 'agent_commits', 'agent_frozen_outcomes', 'pending_events', 'pg_wakeup_outbox')
                   AND NOT pg_catalog.has_table_privilege(current_user, v_oid, 'UPDATE') THEN
                    RAISE EXCEPTION 'Current role lacks UPDATE on %', v_tbl;
                END IF;
            END LOOP;

            -- Verify required v29/v30 column shapes on migrated tables and identity roots.
            FOR v_spec IN
                SELECT * FROM (VALUES
                    ('agents', ARRAY['agent_id:int4!', 'parent_agent_id:int4', 'tenant_id:text!', 'owner_user_id:text!', 'revert_clock:int8!', 'catalog_frontier:text']),
                    ('agent_commits', ARRAY['id:int8!', 'agent_id:int4!', 'commit_index:int8!', 'part_index:int4!', 'commit_type:text!', 'created_at:timestamptz!', 'payload:jsonb!', 'source_event_id:text']),
                    ('agent_frozen_outcomes', ARRAY['commit_id:int8!', 'item_index:int4!', 'outcome:jsonb!', 'terminal_environments:jsonb!']),
                    ('pending_events', ARRAY['event_id:text!', 'tenant_id:text!', 'terminal_environment_id:text', 'listeners:_int4!', 'payload:jsonb', 'deadline:timestamptz', 'created_at:timestamptz!', 'updated_at:timestamptz!']),
                    ('pg_wakeup_outbox', ARRAY['id:int8!', 'agent_id:int4!', 'command_id:text!', 'payload_json:text!', 'claim_token:text', 'claim_until:timestamptz', 'attempts:int4!', 'next_attempt_at:timestamptz!', 'not_after_ms:int8', 'dead_letter_error:text', 'created_at:timestamptz!']),
                    ('tenants', ARRAY['tenant_id:text!']),
                    ('users', ARRAY['user_id:text!', 'tenant_id:text!'])
                ) AS t(tbl, expected)
            LOOP
                SELECT pg_catalog.array_agg(a.attname || ':' || t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
                INTO v_cols
                FROM pg_catalog.pg_attribute a
                JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
                JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
                WHERE c.relnamespace = v_ns_oid AND c.relname = v_spec.tbl AND a.attnum > 0 AND NOT a.attisdropped;
                IF v_spec.tbl IN ('agent_commits', 'agent_frozen_outcomes', 'pending_events', 'pg_wakeup_outbox') THEN
                    IF NOT (v_cols @> v_spec.expected AND v_spec.expected @> v_cols) THEN
                        RAISE EXCEPTION 'Unexpected column layout on %', v_spec.tbl;
                    END IF;
                ELSE
                    IF NOT (v_cols @> v_spec.expected) THEN
                        RAISE EXCEPTION 'Missing required columns on %', v_spec.tbl;
                    END IF;
                END IF;
            END LOOP;

            -- Ensure v29 history functions exist for frontier verification.
            IF pg_catalog.to_regprocedure('agent_history_frontier(integer,bigint)') IS NULL
               AND pg_catalog.to_regprocedure('agent_history_frontier(integer)') IS NULL THEN
                RAISE EXCEPTION 'Missing agent_history_frontier function';
            END IF;
        END $layout_check$;
        """
    )
    return version


# ---------------------------------------------------------------------------
# Batched SQL update helper (single DO block per batch, strict ROW_COUNT check)
# ---------------------------------------------------------------------------

def _flush_updates(
    db: PsqlSession,
    *,
    table_label: str,
    build_update_sql: Callable[[List[Tuple[Any, ...]]], str],
    pending: List[Tuple[Any, ...]],
) -> None:
    if not pending:
        return
    expected = len(pending)
    sql = build_update_sql(pending)
    db.exec(
        f"""
        DO $batch$
        DECLARE
            v_updated BIGINT;
        BEGIN
            {sql}
            GET DIAGNOSTICS v_updated = ROW_COUNT;
            IF v_updated <> {expected} THEN
                RAISE EXCEPTION 'Conditional update row-count mismatch on {table_label}: expected {expected}, updated %', v_updated;
            END IF;
        END $batch$;
        """
    )
    pending.clear()


# ---------------------------------------------------------------------------
# Per-table scanners, migrators, and independent residual verifiers
# ---------------------------------------------------------------------------

def process_agent_commits(
    db: PsqlSession,
    args: argparse.Namespace,
    schema_q: str,
    *,
    mutate: bool,
    errors: List[Dict[str, Any]],
) -> Dict[str, Any]:
    rep = _make_empty_table_report()

    # Fail closed if any v29-forbidden inline immediate_outcome exists on Snapshot.PendingTools.
    inline_hits = db.query(
        f"""
        SELECT c.id, c.agent_id, pg_catalog.encode(pg_catalog.convert_to(a.tenant_id, 'UTF8'), 'hex'),
               c.commit_index, c.part_index
        FROM {schema_q}.agent_commits c
        JOIN {schema_q}.agents a ON a.agent_id = c.agent_id
        WHERE c.commit_type = 'Snapshot.PendingTools'
          AND EXISTS (
              SELECT 1 FROM pg_catalog.jsonb_array_elements(c.payload->'items') AS elem
              WHERE elem ? 'immediate_outcome'
          )
        ORDER BY c.id ASC
        LIMIT 20;
        """
    )
    for line in inline_hits:
        cid, aid, th, cidx, pidx = line.split("\t")
        errors.append({
            "table": "agent_commits",
            "id": int(cid),
            "agent_id": int(aid),
            "tenant_id": hex_to_utf8(th),
            "commit_index": int(cidx),
            "part_index": int(pidx),
            "json_path": "$.items[].immediate_outcome",
            "reason": "unexpected_inline_immediate_outcome",
        })

    def build_update_sql(batch: List[Tuple[Any, ...]]) -> str:
        values = ", ".join(
            f"({row_id}::bigint, '{old_hex}', '{new_hex}')"
            for row_id, old_hex, new_hex in batch
        )
        return (
            f"UPDATE {schema_q}.agent_commits c "
            f"SET payload = pg_catalog.convert_from(pg_catalog.decode(v.new_hex, 'hex'), 'UTF8')::jsonb "
            f"FROM (VALUES {values}) AS v(id, old_hex, new_hex) "
            f"WHERE c.id = v.id "
            f"AND pg_catalog.encode(pg_catalog.convert_to(c.payload::text, 'UTF8'), 'hex') = v.old_hex;"
        )

    last_id = 0
    pending_updates: List[Tuple[Any, ...]] = []
    pending_bytes = 0
    while True:
        rows = db.query(
            f"""
            SELECT c.id, c.agent_id,
                   pg_catalog.encode(pg_catalog.convert_to(a.tenant_id, 'UTF8'), 'hex'),
                   c.commit_index, c.part_index,
                   pg_catalog.encode(pg_catalog.convert_to(c.commit_type, 'UTF8'), 'hex'),
                   pg_catalog.encode(pg_catalog.convert_to(c.payload::text, 'UTF8'), 'hex')
            FROM {schema_q}.agent_commits c
            JOIN {schema_q}.agents a ON a.agent_id = c.agent_id
            WHERE c.id > {last_id}
              AND (
                  (c.commit_type = 'Snapshot.AskUser' AND c.payload->>'type' = 'Snapshot.AskUser')
                  OR (c.commit_type = 'IndexEvent.Steer' AND c.payload->>'type' = 'IndexEvent.Steer.SubagentAsk')
                  OR (c.commit_type = 'Work.Event' AND c.payload->>'type' = 'Work.Event.DynamicEventObserved')
                  OR (c.commit_type = 'Work.CompletedTool' AND c.payload->>'type' = 'Work.CompletedTool.AwaitEvent')
                  OR c.commit_type = 'CompactionPoint'
              )
            ORDER BY c.id ASC
            LIMIT {args.batch_size};
            """
        )
        if not rows:
            break
        for line in rows:
            cid_s, aid_s, tenant_hex, cidx_s, pidx_s, ctype_hex, old_hex = line.split("\t")
            row_id = int(cid_s)
            last_id = row_id
            agent_id = int(aid_s)
            tenant_id = hex_to_utf8(tenant_hex)
            commit_index = int(cidx_s)
            part_index = int(pidx_s)
            commit_type = hex_to_utf8(ctype_hex)
            raw_text = hex_to_utf8(old_hex)
            try:
                obj = strict_json_loads(raw_text, ())
                trace = TransformTrace()
                new_obj = transform_agent_commit(obj, path=(), stat_prefix="agent_commits", trace=trace)
                leaf = obj.get("type") if isinstance(obj, dict) and isinstance(obj.get("type"), str) else commit_type
                _record_trace_stats(rep, tenant_id=tenant_id, type_name=leaf, trace=trace)
                if trace.changed:
                    assert_only_target_keys_renamed(obj, new_obj, trace.renames, trace.nested_json_paths)
                    if mutate:
                        new_hex = utf8_to_hex(json_dumps_exact(new_obj))
                        row_bytes = len(old_hex) + len(new_hex)
                        if pending_updates and pending_bytes + row_bytes > args.max_batch_bytes:
                            _flush_updates(db, table_label="agent_commits", build_update_sql=build_update_sql, pending=pending_updates)
                            pending_bytes = 0
                        pending_updates.append((row_id, old_hex, new_hex))
                        pending_bytes += row_bytes
                    else:
                        # In dry-run/verify-only mode, record existing old keys as remaining.
                        rep["remaining_old_keys"] += 1
                        rep["by_tenant"][tenant_id]["remaining_old_keys"] += 1
            except PayloadError as exc:
                errors.append({
                    "table": "agent_commits",
                    "id": row_id,
                    "agent_id": agent_id,
                    "tenant_id": tenant_id,
                    "commit_index": commit_index,
                    "part_index": part_index,
                    "commit_type": commit_type,
                    "json_path": format_path(exc.path),
                    "reason": exc.reason,
                })
        if mutate and pending_updates:
            _flush_updates(db, table_label="agent_commits", build_update_sql=build_update_sql, pending=pending_updates)
            pending_bytes = 0
    return rep


def verify_agent_commits_no_residue(
    db: PsqlSession,
    args: argparse.Namespace,
    schema_q: str,
    errors: List[Dict[str, Any]],
) -> int:
    remaining = 0
    last_id = 0
    while True:
        rows = db.query(
            f"""
            SELECT c.id, c.agent_id,
                   pg_catalog.encode(pg_catalog.convert_to(a.tenant_id, 'UTF8'), 'hex'),
                   c.commit_index, c.part_index,
                   pg_catalog.encode(pg_catalog.convert_to(c.payload::text, 'UTF8'), 'hex')
            FROM {schema_q}.agent_commits c
            JOIN {schema_q}.agents a ON a.agent_id = c.agent_id
            WHERE c.id > {last_id}
              AND (
                  (c.commit_type = 'Snapshot.AskUser' AND c.payload->>'type' = 'Snapshot.AskUser')
                  OR (c.commit_type = 'Snapshot.PendingTools')
                  OR (c.commit_type = 'IndexEvent.Steer' AND c.payload->>'type' = 'IndexEvent.Steer.SubagentAsk')
                  OR (c.commit_type = 'Work.Event' AND c.payload->>'type' = 'Work.Event.DynamicEventObserved')
                  OR (c.commit_type = 'Work.CompletedTool' AND c.payload->>'type' = 'Work.CompletedTool.AwaitEvent')
                  OR c.commit_type = 'CompactionPoint'
              )
            ORDER BY c.id ASC
            LIMIT {args.batch_size};
            """
        )
        if not rows:
            break
        for line in rows:
            cid_s, aid_s, tenant_hex, cidx_s, pidx_s, payload_hex = line.split("\t")
            row_id = int(cid_s)
            last_id = row_id
            try:
                obj = strict_json_loads(hex_to_utf8(payload_hex), ())
                if commit_has_residue(obj):
                    remaining += 1
                    errors.append({
                        "table": "agent_commits",
                        "id": row_id,
                        "agent_id": int(aid_s),
                        "tenant_id": hex_to_utf8(tenant_hex),
                        "commit_index": int(cidx_s),
                        "part_index": int(pidx_s),
                        "json_path": "$",
                        "reason": "residual_or_invalid_clock_state",
                    })
            except PayloadError as exc:
                remaining += 1
                errors.append({
                    "table": "agent_commits",
                    "id": row_id,
                    "agent_id": int(aid_s),
                    "tenant_id": hex_to_utf8(tenant_hex),
                    "commit_index": int(cidx_s),
                    "part_index": int(pidx_s),
                    "json_path": format_path(exc.path),
                    "reason": exc.reason,
                })
    return remaining


def process_frozen_outcomes(
    db: PsqlSession,
    args: argparse.Namespace,
    schema_q: str,
    *,
    mutate: bool,
    errors: List[Dict[str, Any]],
) -> Dict[str, Any]:
    rep = _make_empty_table_report()

    def build_update_sql(batch: List[Tuple[Any, ...]]) -> str:
        values = ", ".join(
            f"({commit_id}::bigint, {item_index}::integer, '{old_hex}', '{new_hex}')"
            for commit_id, item_index, old_hex, new_hex in batch
        )
        return (
            f"UPDATE {schema_q}.agent_frozen_outcomes f "
            f"SET outcome = pg_catalog.convert_from(pg_catalog.decode(v.new_hex, 'hex'), 'UTF8')::jsonb "
            f"FROM (VALUES {values}) AS v(commit_id, item_index, old_hex, new_hex) "
            f"WHERE f.commit_id = v.commit_id AND f.item_index = v.item_index "
            f"AND pg_catalog.encode(pg_catalog.convert_to(f.outcome::text, 'UTF8'), 'hex') = v.old_hex;"
        )

    last_commit = 0
    last_item = -1
    pending_updates: List[Tuple[Any, ...]] = []
    pending_bytes = 0
    while True:
        rows = db.query(
            f"""
            SELECT f.commit_id, f.item_index, c.agent_id,
                   pg_catalog.encode(pg_catalog.convert_to(a.tenant_id, 'UTF8'), 'hex'),
                   pg_catalog.encode(pg_catalog.convert_to(f.outcome::text, 'UTF8'), 'hex')
            FROM {schema_q}.agent_frozen_outcomes f
            JOIN {schema_q}.agent_commits c ON c.id = f.commit_id
            JOIN {schema_q}.agents a ON a.agent_id = c.agent_id
            WHERE (f.commit_id, f.item_index) > ({last_commit}, {last_item})
            ORDER BY f.commit_id ASC, f.item_index ASC
            LIMIT {args.batch_size};
            """
        )
        if not rows:
            break
        for line in rows:
            cid_s, idx_s, aid_s, tenant_hex, old_hex = line.split("\t")
            commit_id = int(cid_s)
            item_index = int(idx_s)
            last_commit, last_item = commit_id, item_index
            agent_id = int(aid_s)
            tenant_id = hex_to_utf8(tenant_hex)
            try:
                obj = strict_json_loads(hex_to_utf8(old_hex), ())
                trace = TransformTrace()
                new_obj = transform_frozen_outcome(obj, trace)
                _record_trace_stats(rep, tenant_id=tenant_id, type_name="EventOutcome.Occurred", trace=trace)
                if trace.changed:
                    assert_only_target_keys_renamed(obj, new_obj, trace.renames, trace.nested_json_paths)
                    if mutate:
                        new_hex = utf8_to_hex(json_dumps_exact(new_obj))
                        row_bytes = len(old_hex) + len(new_hex)
                        if pending_updates and pending_bytes + row_bytes > args.max_batch_bytes:
                            _flush_updates(db, table_label="agent_frozen_outcomes", build_update_sql=build_update_sql, pending=pending_updates)
                            pending_bytes = 0
                        pending_updates.append((commit_id, item_index, old_hex, new_hex))
                        pending_bytes += row_bytes
                    else:
                        rep["remaining_old_keys"] += 1
                        rep["by_tenant"][tenant_id]["remaining_old_keys"] += 1
            except PayloadError as exc:
                errors.append({
                    "table": "agent_frozen_outcomes",
                    "commit_id": commit_id,
                    "item_index": item_index,
                    "agent_id": agent_id,
                    "tenant_id": tenant_id,
                    "json_path": format_path(exc.path),
                    "reason": exc.reason,
                })
        if mutate and pending_updates:
            _flush_updates(db, table_label="agent_frozen_outcomes", build_update_sql=build_update_sql, pending=pending_updates)
            pending_bytes = 0
    return rep


def verify_frozen_outcomes_no_residue(
    db: PsqlSession,
    args: argparse.Namespace,
    schema_q: str,
    errors: List[Dict[str, Any]],
) -> int:
    remaining = 0
    last_commit = 0
    last_item = -1
    while True:
        rows = db.query(
            f"""
            SELECT f.commit_id, f.item_index, c.agent_id,
                   pg_catalog.encode(pg_catalog.convert_to(a.tenant_id, 'UTF8'), 'hex'),
                   pg_catalog.encode(pg_catalog.convert_to(f.outcome::text, 'UTF8'), 'hex')
            FROM {schema_q}.agent_frozen_outcomes f
            JOIN {schema_q}.agent_commits c ON c.id = f.commit_id
            JOIN {schema_q}.agents a ON a.agent_id = c.agent_id
            WHERE (f.commit_id, f.item_index) > ({last_commit}, {last_item})
            ORDER BY f.commit_id ASC, f.item_index ASC
            LIMIT {args.batch_size};
            """
        )
        if not rows:
            break
        for line in rows:
            cid_s, idx_s, aid_s, tenant_hex, old_hex = line.split("\t")
            commit_id = int(cid_s)
            item_index = int(idx_s)
            last_commit, last_item = commit_id, item_index
            try:
                obj = strict_json_loads(hex_to_utf8(old_hex), ())
                if not isinstance(obj, dict) or _nested_event_string_has_residue(obj):
                    remaining += 1
                    errors.append({
                        "table": "agent_frozen_outcomes",
                        "commit_id": commit_id,
                        "item_index": item_index,
                        "agent_id": int(aid_s),
                        "tenant_id": hex_to_utf8(tenant_hex),
                        "json_path": "$.payload_json",
                        "reason": "residual_legacy_clock_key",
                    })
            except PayloadError as exc:
                remaining += 1
                errors.append({
                    "table": "agent_frozen_outcomes",
                    "commit_id": commit_id,
                    "item_index": item_index,
                    "agent_id": int(aid_s),
                    "tenant_id": hex_to_utf8(tenant_hex),
                    "json_path": format_path(exc.path),
                    "reason": exc.reason,
                })
    return remaining


def process_pending_events(
    db: PsqlSession,
    args: argparse.Namespace,
    schema_q: str,
    *,
    mutate: bool,
    errors: List[Dict[str, Any]],
) -> Dict[str, Any]:
    rep = _make_empty_table_report()

    def build_update_sql(batch: List[Tuple[Any, ...]]) -> str:
        values = ", ".join(
            f"('{event_hex}', '{old_hex}', '{new_hex}')"
            for event_hex, old_hex, new_hex in batch
        )
        return (
            f"UPDATE {schema_q}.pending_events p "
            f"SET payload = pg_catalog.convert_from(pg_catalog.decode(v.new_hex, 'hex'), 'UTF8')::jsonb "
            f"FROM (VALUES {values}) AS v(event_hex, old_hex, new_hex) "
            f"WHERE p.event_id = pg_catalog.convert_from(pg_catalog.decode(v.event_hex, 'hex'), 'UTF8') "
            f"AND p.payload IS NOT NULL "
            f"AND pg_catalog.encode(pg_catalog.convert_to(p.payload::text, 'UTF8'), 'hex') = v.old_hex;"
        )

    last_event_hex: Optional[str] = None
    pending_updates: List[Tuple[Any, ...]] = []
    pending_bytes = 0
    while True:
        cursor_cond = (
            "TRUE"
            if last_event_hex is None
            else f"p.event_id COLLATE \"C\" > {sql_hex_text(last_event_hex)} COLLATE \"C\""
        )
        rows = db.query(
            f"""
            SELECT pg_catalog.encode(pg_catalog.convert_to(p.event_id, 'UTF8'), 'hex'),
                   pg_catalog.encode(pg_catalog.convert_to(p.tenant_id, 'UTF8'), 'hex'),
                   pg_catalog.encode(pg_catalog.convert_to(p.payload::text, 'UTF8'), 'hex')
            FROM {schema_q}.pending_events p
            WHERE p.payload IS NOT NULL AND {cursor_cond}
            ORDER BY p.event_id COLLATE "C" ASC
            LIMIT {args.batch_size};
            """
        )
        if not rows:
            break
        for line in rows:
            event_hex, tenant_hex, old_hex = line.split("\t")
            last_event_hex = event_hex
            event_id = hex_to_utf8(event_hex)
            tenant_id = hex_to_utf8(tenant_hex)
            try:
                obj = strict_json_loads(hex_to_utf8(old_hex), ())
                trace = TransformTrace()
                new_obj = transform_pending_event_payload(obj, trace)
                body_type = obj["body"]["type"] if isinstance(obj, dict) and isinstance(obj.get("body"), dict) else "unknown"
                _record_trace_stats(rep, tenant_id=tenant_id, type_name=body_type, trace=trace)
                if trace.changed:
                    assert_only_target_keys_renamed(obj, new_obj, trace.renames, trace.nested_json_paths)
                    if mutate:
                        new_hex = utf8_to_hex(json_dumps_exact(new_obj))
                        row_bytes = len(old_hex) + len(new_hex)
                        if pending_updates and pending_bytes + row_bytes > args.max_batch_bytes:
                            _flush_updates(db, table_label="pending_events", build_update_sql=build_update_sql, pending=pending_updates)
                            pending_bytes = 0
                        pending_updates.append((event_hex, old_hex, new_hex))
                        pending_bytes += row_bytes
                    else:
                        rep["remaining_old_keys"] += 1
                        rep["by_tenant"][tenant_id]["remaining_old_keys"] += 1
            except PayloadError as exc:
                errors.append({
                    "table": "pending_events",
                    "event_id": event_id,
                    "tenant_id": tenant_id,
                    "json_path": format_path(exc.path),
                    "reason": exc.reason,
                })
        if mutate and pending_updates:
            _flush_updates(db, table_label="pending_events", build_update_sql=build_update_sql, pending=pending_updates)
            pending_bytes = 0
    return rep


def verify_pending_events_no_residue(
    db: PsqlSession,
    args: argparse.Namespace,
    schema_q: str,
    errors: List[Dict[str, Any]],
) -> int:
    remaining = 0
    last_event_hex: Optional[str] = None
    while True:
        cursor_cond = (
            "TRUE"
            if last_event_hex is None
            else f"p.event_id COLLATE \"C\" > {sql_hex_text(last_event_hex)} COLLATE \"C\""
        )
        rows = db.query(
            f"""
            SELECT pg_catalog.encode(pg_catalog.convert_to(p.event_id, 'UTF8'), 'hex'),
                   pg_catalog.encode(pg_catalog.convert_to(p.tenant_id, 'UTF8'), 'hex'),
                   pg_catalog.encode(pg_catalog.convert_to(p.payload::text, 'UTF8'), 'hex')
            FROM {schema_q}.pending_events p
            WHERE p.payload IS NOT NULL AND {cursor_cond}
            ORDER BY p.event_id COLLATE "C" ASC
            LIMIT {args.batch_size};
            """
        )
        if not rows:
            break
        for line in rows:
            event_hex, tenant_hex, old_hex = line.split("\t")
            last_event_hex = event_hex
            try:
                obj = strict_json_loads(hex_to_utf8(old_hex), ())
                if _event_payload_has_residue(obj, require_wrapper=True):
                    remaining += 1
                    errors.append({
                        "table": "pending_events",
                        "event_id": hex_to_utf8(event_hex),
                        "tenant_id": hex_to_utf8(tenant_hex),
                        "json_path": "$.body.epoch",
                        "reason": "residual_legacy_clock_key",
                    })
            except PayloadError as exc:
                remaining += 1
                errors.append({
                    "table": "pending_events",
                    "event_id": hex_to_utf8(event_hex),
                    "tenant_id": hex_to_utf8(tenant_hex),
                    "json_path": format_path(exc.path),
                    "reason": exc.reason,
                })
    return remaining


def process_outbox(
    db: PsqlSession,
    args: argparse.Namespace,
    schema_q: str,
    *,
    mutate: bool,
    quarantine_ids: Set[int],
    errors: List[Dict[str, Any]],
    blockers: List[Dict[str, Any]],
) -> Tuple[Dict[str, Any], Dict[str, Any]]:
    rep = _make_empty_table_report()
    summary: Dict[str, Any] = {
        "live_unclaimed_total": 0,
        "live_unclaimed_changed": 0,
        "live_unclaimed_remaining_old_keys": 0,
        "live_claimed_blockers": 0,
        "recoverable_total": 0,
        "recoverable_already_current": 0,
        "recoverable_blocked": 0,
        "recoverable_quarantined": 0,
        "unrecoverable_dead_letters_total": 0,
        "unrecoverable_by_tenant_and_class": {},
        "dead_letters_total_before": 0,
        "dead_letters_total_after": 0,
        "dead_letters_payload_invariance_ok": None,
        "quarantine_mode": "none",
        "quarantined_ids": [],
    }
    unrecoverable_counts: Counter[Tuple[str, str]] = Counter()
    seen_quarantine_candidates: Set[int] = set()
    quarantine_batch: List[Tuple[int, str]] = []

    if mutate:
        # Snapshot every dead-letter row's raw payload digest and metadata inside PG temp storage.
        db.exec(
            f"""
            CREATE TEMP TABLE pg_temp.kodex_v31_dead_letter_before ON COMMIT DROP AS
            SELECT o.id, o.agent_id, o.command_id, o.attempts, o.claim_token, o.claim_until,
                   o.not_after_ms, o.created_at, o.dead_letter_error,
                   pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(o.payload_json, 'UTF8')), 'hex') AS payload_sha256
            FROM {schema_q}.pg_wakeup_outbox o
            WHERE o.dead_letter_error IS NOT NULL;
            """
        )

    summary["dead_letters_total_before"] = int(
        db.scalar(f"SELECT pg_catalog.count(*) FROM {schema_q}.pg_wakeup_outbox WHERE dead_letter_error IS NOT NULL;")
    )

    # 1. Block any live row that is not proven unclaimed (per §C step 2).
    claimed_rows = db.query(
        f"""
        SELECT o.id, o.agent_id,
               pg_catalog.encode(pg_catalog.convert_to(a.tenant_id, 'UTF8'), 'hex'),
               pg_catalog.encode(pg_catalog.convert_to(o.command_id, 'UTF8'), 'hex'),
               o.attempts,
               (o.claim_token IS NOT NULL),
               (o.claim_until IS NOT NULL),
               (o.not_after_ms IS NOT NULL)
        FROM {schema_q}.pg_wakeup_outbox o
        JOIN {schema_q}.agents a ON a.agent_id = o.agent_id
        WHERE o.dead_letter_error IS NULL
          AND NOT (o.attempts = 0 AND o.claim_token IS NULL AND o.claim_until IS NULL AND o.not_after_ms IS NULL)
        ORDER BY o.id ASC;
        """
    )
    for line in claimed_rows:
        oid_s, aid_s, th, cmd_hex, attempts_s, has_tok, has_until, has_na = line.split("\t")
        summary["live_claimed_blockers"] += 1
        blockers.append({
            "table": "pg_wakeup_outbox",
            "id": int(oid_s),
            "agent_id": int(aid_s),
            "tenant_id": hex_to_utf8(th),
            "command_id": hex_to_utf8(cmd_hex),
            "attempts": int(attempts_s),
            "has_claim_token": has_tok == "t",
            "has_claim_until": has_until == "t",
            "has_not_after_ms": has_na == "t",
            "reason": "unclaimed_precondition_violated",
        })

    # 2. Count unrecoverable dead letters per (tenant_id, error_class); NEVER read or parse payload_json.
    unrec_rows = db.query(
        f"""
        SELECT pg_catalog.encode(pg_catalog.convert_to(a.tenant_id, 'UTF8'), 'hex'),
               pg_catalog.encode(pg_catalog.convert_to(o.dead_letter_error, 'UTF8'), 'hex'),
               pg_catalog.count(*)
        FROM {schema_q}.pg_wakeup_outbox o
        JOIN {schema_q}.agents a ON a.agent_id = o.agent_id
        WHERE o.dead_letter_error IS NOT NULL
          AND NOT (
              o.dead_letter_error = '{EXHAUSTED_ERROR}'
              AND (o.not_after_ms IS NULL OR o.not_after_ms > {args.redis_now_ms})
          )
        GROUP BY 1, 2
        ORDER BY 1, 2;
        """
    )
    for line in unrec_rows:
        th, err_hex, cnt_s = line.split("\t")
        tenant_id = hex_to_utf8(th)
        err_class = classify_dead_letter_error(hex_to_utf8(err_hex))
        cnt = int(cnt_s)
        unrecoverable_counts[(tenant_id, err_class)] += cnt
        summary["unrecoverable_dead_letters_total"] += cnt

    summary["unrecoverable_by_tenant_and_class"] = {
        f"{tenant}|{err_class}": cnt
        for (tenant, err_class), cnt in sorted(unrecoverable_counts.items())
    }

    # 3. Inspect recoverable dead letters matching WakeupOutboxWorker.redriveOutboxDeadLetter (lines 438-459).
    last_id = 0
    while True:
        rows = db.query(
            f"""
            SELECT o.id, o.agent_id,
                   pg_catalog.encode(pg_catalog.convert_to(a.tenant_id, 'UTF8'), 'hex'),
                   pg_catalog.encode(pg_catalog.convert_to(o.command_id, 'UTF8'), 'hex'),
                   COALESCE(o.not_after_ms::text, ''),
                   pg_catalog.encode(pg_catalog.convert_to(o.payload_json, 'UTF8'), 'hex')
            FROM {schema_q}.pg_wakeup_outbox o
            JOIN {schema_q}.agents a ON a.agent_id = o.agent_id
            WHERE o.id > {last_id}
              AND o.dead_letter_error = '{EXHAUSTED_ERROR}'
              AND (o.not_after_ms IS NULL OR o.not_after_ms > {args.redis_now_ms})
            ORDER BY o.id ASC
            LIMIT {args.batch_size};
            """
        )
        if not rows:
            break
        for line in rows:
            oid_s, aid_s, th, cmd_hex, na_s, old_hex = line.split("\t")
            row_id = int(oid_s)
            last_id = row_id
            agent_id = int(aid_s)
            tenant_id = hex_to_utf8(th)
            cmd_id = hex_to_utf8(cmd_hex)
            not_after_kind = "null" if na_s == "" else "future"
            summary["recoverable_total"] += 1
            reason: Optional[str] = None
            bad_path: str = "$"
            try:
                obj = strict_json_loads(hex_to_utf8(old_hex), ())
                trace = TransformTrace()
                transform_turn_control(obj, trace)
                if trace.changed:
                    reason = "recoverable_legacy_dead_letter"
            except PayloadError as exc:
                reason = f"recoverable_dead_letter_{exc.reason}"
                bad_path = format_path(exc.path)
            if reason is None:
                summary["recoverable_already_current"] += 1
                continue
            seen_quarantine_candidates.add(row_id)
            if row_id in quarantine_ids:
                summary["recoverable_quarantined"] += 1
                summary["quarantined_ids"].append(row_id)
                summary["quarantine_mode"] = "applied" if mutate else "planned"
                if mutate:
                    quarantine_batch.append((row_id, old_hex))
            else:
                summary["recoverable_blocked"] += 1
                blockers.append({
                    "table": "pg_wakeup_outbox",
                    "id": row_id,
                    "agent_id": agent_id,
                    "tenant_id": tenant_id,
                    "command_id": cmd_id,
                    "not_after_ms_kind": not_after_kind,
                    "json_path": bad_path,
                    "reason": reason,
                })

    extra_quarantine = sorted(quarantine_ids - seen_quarantine_candidates)
    if extra_quarantine:
        raise MigrationError(
            "invalid_quarantine_ids",
            f"--quarantine-dead-letter-ids contains ID(s) that are not blocked recoverable {EXHAUSTED_ERROR} rows: {extra_quarantine}",
        )

    if mutate and quarantine_batch:
        def build_quarantine_sql(batch: List[Tuple[Any, ...]]) -> str:
            values = ", ".join(f"({rid}::bigint, '{ohex}')" for rid, ohex in batch)
            return (
                f"UPDATE {schema_q}.pg_wakeup_outbox o "
                f"SET dead_letter_error = '{QUARANTINED_EXHAUSTED_ERROR}' "
                f"FROM (VALUES {values}) AS v(id, old_hex) "
                f"WHERE o.id = v.id "
                f"AND o.dead_letter_error = '{EXHAUSTED_ERROR}' "
                f"AND (o.not_after_ms IS NULL OR o.not_after_ms > {args.redis_now_ms}) "
                f"AND o.payload_json IS NOT DISTINCT FROM pg_catalog.convert_from(pg_catalog.decode(v.old_hex, 'hex'), 'UTF8');"
            )
        for i in range(0, len(quarantine_batch), args.batch_size):
            chunk = quarantine_batch[i : i + args.batch_size]
            _flush_updates(db, table_label="pg_wakeup_outbox(quarantine)", build_update_sql=build_quarantine_sql, pending=chunk)

    # 4. Migrate strictly live unclaimed rows (payload_json is TEXT; never cast to JSONB).
    def build_live_update_sql(batch: List[Tuple[Any, ...]]) -> str:
        values = ", ".join(f"({rid}::bigint, '{ohex}', '{nhex}')" for rid, ohex, nhex in batch)
        return (
            f"UPDATE {schema_q}.pg_wakeup_outbox o "
            f"SET payload_json = pg_catalog.convert_from(pg_catalog.decode(v.new_hex, 'hex'), 'UTF8') "
            f"FROM (VALUES {values}) AS v(id, old_hex, new_hex) "
            f"WHERE o.id = v.id "
            f"AND o.dead_letter_error IS NULL "
            f"AND o.attempts = 0 AND o.claim_token IS NULL AND o.claim_until IS NULL AND o.not_after_ms IS NULL "
            f"AND o.payload_json IS NOT DISTINCT FROM pg_catalog.convert_from(pg_catalog.decode(v.old_hex, 'hex'), 'UTF8');"
        )

    last_id = 0
    pending_updates: List[Tuple[Any, ...]] = []
    pending_bytes = 0
    while True:
        rows = db.query(
            f"""
            SELECT o.id, o.agent_id,
                   pg_catalog.encode(pg_catalog.convert_to(a.tenant_id, 'UTF8'), 'hex'),
                   pg_catalog.encode(pg_catalog.convert_to(o.command_id, 'UTF8'), 'hex'),
                   pg_catalog.encode(pg_catalog.convert_to(o.payload_json, 'UTF8'), 'hex')
            FROM {schema_q}.pg_wakeup_outbox o
            JOIN {schema_q}.agents a ON a.agent_id = o.agent_id
            WHERE o.id > {last_id}
              AND o.dead_letter_error IS NULL
              AND o.attempts = 0 AND o.claim_token IS NULL AND o.claim_until IS NULL AND o.not_after_ms IS NULL
            ORDER BY o.id ASC
            LIMIT {args.batch_size};
            """
        )
        if not rows:
            break
        for line in rows:
            oid_s, aid_s, th, cmd_hex, old_hex = line.split("\t")
            row_id = int(oid_s)
            last_id = row_id
            agent_id = int(aid_s)
            tenant_id = hex_to_utf8(th)
            cmd_id = hex_to_utf8(cmd_hex)
            summary["live_unclaimed_total"] += 1
            try:
                obj = strict_json_loads(hex_to_utf8(old_hex), ())
                trace = TransformTrace()
                new_obj = transform_turn_control(obj, trace)
                ctrl_type = obj["type"] if isinstance(obj, dict) and isinstance(obj.get("type"), str) else "unknown"
                _record_trace_stats(rep, tenant_id=tenant_id, type_name=ctrl_type, trace=trace)
                if trace.changed:
                    assert_only_target_keys_renamed(obj, new_obj, trace.renames, trace.nested_json_paths)
                    summary["live_unclaimed_changed"] += 1
                    if mutate:
                        new_hex = utf8_to_hex(json_dumps_exact(new_obj))
                        row_bytes = len(old_hex) + len(new_hex)
                        if pending_updates and pending_bytes + row_bytes > args.max_batch_bytes:
                            _flush_updates(db, table_label="pg_wakeup_outbox", build_update_sql=build_live_update_sql, pending=pending_updates)
                            pending_bytes = 0
                        pending_updates.append((row_id, old_hex, new_hex))
                        pending_bytes += row_bytes
                    else:
                        summary["live_unclaimed_remaining_old_keys"] += 1
                        rep["remaining_old_keys"] += 1
                        rep["by_tenant"][tenant_id]["remaining_old_keys"] += 1
            except PayloadError as exc:
                errors.append({
                    "table": "pg_wakeup_outbox",
                    "id": row_id,
                    "agent_id": agent_id,
                    "tenant_id": tenant_id,
                    "command_id": cmd_id,
                    "json_path": format_path(exc.path),
                    "reason": exc.reason,
                })
        if mutate and pending_updates:
            _flush_updates(db, table_label="pg_wakeup_outbox", build_update_sql=build_live_update_sql, pending=pending_updates)
            pending_bytes = 0

    return rep, summary


def verify_outbox_no_residue_and_dead_letters(
    db: PsqlSession,
    args: argparse.Namespace,
    schema_q: str,
    quarantine_ids: Set[int],
    errors: List[Dict[str, Any]],
) -> Tuple[int, bool, int]:
    remaining = 0
    last_id = 0
    while True:
        rows = db.query(
            f"""
            SELECT o.id, o.agent_id,
                   pg_catalog.encode(pg_catalog.convert_to(a.tenant_id, 'UTF8'), 'hex'),
                   pg_catalog.encode(pg_catalog.convert_to(o.command_id, 'UTF8'), 'hex'),
                   pg_catalog.encode(pg_catalog.convert_to(o.payload_json, 'UTF8'), 'hex')
            FROM {schema_q}.pg_wakeup_outbox o
            JOIN {schema_q}.agents a ON a.agent_id = o.agent_id
            WHERE o.id > {last_id}
              AND o.dead_letter_error IS NULL
              AND o.attempts = 0 AND o.claim_token IS NULL AND o.claim_until IS NULL AND o.not_after_ms IS NULL
            ORDER BY o.id ASC
            LIMIT {args.batch_size};
            """
        )
        if not rows:
            break
        for line in rows:
            oid_s, aid_s, th, cmd_hex, payload_hex = line.split("\t")
            row_id = int(oid_s)
            last_id = row_id
            try:
                obj = strict_json_loads(hex_to_utf8(payload_hex), ())
                if control_has_residue(obj):
                    remaining += 1
                    errors.append({
                        "table": "pg_wakeup_outbox",
                        "id": row_id,
                        "agent_id": int(aid_s),
                        "tenant_id": hex_to_utf8(th),
                        "command_id": hex_to_utf8(cmd_hex),
                        "json_path": "$",
                        "reason": "residual_or_invalid_clock_state",
                    })
            except PayloadError as exc:
                remaining += 1
                errors.append({
                    "table": "pg_wakeup_outbox",
                    "id": row_id,
                    "agent_id": int(aid_s),
                    "tenant_id": hex_to_utf8(th),
                    "command_id": hex_to_utf8(cmd_hex),
                    "json_path": format_path(exc.path),
                    "reason": exc.reason,
                })

    q_list = "ARRAY[]::bigint[]" if not quarantine_ids else f"ARRAY[{','.join(str(i) for i in sorted(quarantine_ids))}]::bigint[]"
    dl_after = int(
        db.scalar(f"SELECT pg_catalog.count(*) FROM {schema_q}.pg_wakeup_outbox WHERE dead_letter_error IS NOT NULL;")
    )
    drift_count = int(
        db.scalar(
            f"""
            SELECT pg_catalog.count(*)
            FROM pg_temp.kodex_v31_dead_letter_before b
            FULL OUTER JOIN (
                SELECT o.id, o.agent_id, o.command_id, o.attempts, o.claim_token, o.claim_until,
                       o.not_after_ms, o.created_at, o.dead_letter_error,
                       pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(o.payload_json, 'UTF8')), 'hex') AS payload_sha256
                FROM {schema_q}.pg_wakeup_outbox o
                WHERE o.dead_letter_error IS NOT NULL
            ) a ON a.id = b.id
            WHERE b.id IS NULL OR a.id IS NULL
               OR a.agent_id IS DISTINCT FROM b.agent_id
               OR a.command_id IS DISTINCT FROM b.command_id
               OR a.attempts IS DISTINCT FROM b.attempts
               OR a.claim_token IS DISTINCT FROM b.claim_token
               OR a.claim_until IS DISTINCT FROM b.claim_until
               OR a.not_after_ms IS DISTINCT FROM b.not_after_ms
               OR a.created_at IS DISTINCT FROM b.created_at
               OR a.payload_sha256 IS DISTINCT FROM b.payload_sha256
               OR a.dead_letter_error IS DISTINCT FROM (
                   CASE WHEN b.id = ANY({q_list}) THEN '{QUARANTINED_EXHAUSTED_ERROR}' ELSE b.dead_letter_error END
               );
            """
        )
    )
    return remaining, (drift_count == 0), dl_after


# ---------------------------------------------------------------------------
# Report writer & argument parsing
# ---------------------------------------------------------------------------

def write_report(path_str: Optional[str], report: Dict[str, Any]) -> None:
    if not path_str:
        return
    target = Path(path_str)
    target.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=f".{target.name}.", dir=str(target.parent))
    try:
        os.chmod(tmp_name, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            json.dump(report, fh, ensure_ascii=False, indent=2, sort_keys=False)
            fh.write("\n")
        os.replace(tmp_name, target)
    except Exception:
        try:
            os.unlink(tmp_name)
        except OSError:
            pass
        raise


def parse_id_list(raw: Optional[str]) -> Set[int]:
    if not raw or not raw.strip():
        return set()
    ids: Set[int] = set()
    for part in raw.split(","):
        token = part.strip()
        if not re.fullmatch(r"[1-9][0-9]*", token):
            raise MigrationError("invalid_quarantine_ids", f"Invalid outbox row ID in --quarantine-dead-letter-ids: {token!r}")
        val = int(token)
        if val > LONG_MAX:
            raise MigrationError("invalid_quarantine_ids", f"Outbox row ID exceeds int64 range: {token!r}")
        ids.add(val)
    return ids


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--target-database", required=True, help="Explicit PostgreSQL database name to verify against current_database().")
    parser.add_argument("--target-schema", required=True, help="Explicit PostgreSQL schema name to verify against current_schema().")
    parser.add_argument("--database-url", help="PostgreSQL DSN (credentials via .pgpass or PGPASSWORD).")
    parser.add_argument("--pg-host")
    parser.add_argument("--pg-port", type=int)
    parser.add_argument("--pg-user")
    parser.add_argument("--pg-sslmode")
    parser.add_argument("--psql-bin", default="psql")
    parser.add_argument("--apply", action="store_true", help="Execute locked single-transaction migration v30 -> v31 (or verify-only on v31).")
    parser.add_argument("--batch-size", type=int, default=200)
    parser.add_argument("--max-batch-bytes", type=int, default=4 * 1024 * 1024)
    parser.add_argument("--lock-timeout", default="30s")
    parser.add_argument("--statement-timeout", default="420s")
    parser.add_argument("--idle-in-tx-timeout", default="120s")
    parser.add_argument(
        "--redis-now-ms",
        type=int,
        default=0,
        help="Stopped Redis TIME in epoch ms used to evaluate redriveOutboxDeadLetter not_after_ms > now (default 0 = strictest fail-closed).",
    )
    parser.add_argument(
        "--quarantine-dead-letter-ids",
        help="Comma-separated pg_wakeup_outbox.id list explicitly approved to quarantine from DELIVERY_ATTEMPTS_EXHAUSTED.",
    )
    parser.add_argument("--report-json", help="Optional path for atomic mode-0600 JSON reconciliation report (no payloads/secrets).")
    args = parser.parse_args(argv)

    if not args.target_database or "\x00" in args.target_database:
        parser.error("--target-database must be non-empty without NUL.")
    if not args.target_schema or "\x00" in args.target_schema or args.target_schema.startswith("pg_") or args.target_schema == "information_schema":
        parser.error("--target-schema must be an explicit non-system schema name.")
    if not (1 <= args.batch_size <= 1000):
        parser.error("--batch-size must be between 1 and 1000.")
    if args.max_batch_bytes < 65536:
        parser.error("--max-batch-bytes must be at least 65536.")
    if not DURATION_RE.fullmatch(args.lock_timeout):
        parser.error("--lock-timeout must match ^[0-9]+(ms|s|min)$.")
    if not ZERO_OR_DURATION_RE.fullmatch(args.statement_timeout):
        parser.error("--statement-timeout must match ^(0|[0-9]+(ms|s|min))$.")
    if not ZERO_OR_DURATION_RE.fullmatch(args.idle_in_tx_timeout):
        parser.error("--idle-in-tx-timeout must match ^(0|[0-9]+(ms|s|min))$.")
    if not (0 <= args.redis_now_ms <= LONG_MAX):
        parser.error("--redis-now-ms must be in [0, 9223372036854775807].")
    if args.pg_port is not None and not (1 <= args.pg_port <= 65535):
        parser.error("--pg-port must be between 1 and 65535.")
    return args


def run(argv: Optional[Sequence[str]] = None) -> int:
    args = parse_args(argv)
    quarantine_ids = parse_id_list(args.quarantine_dead_letter_ids)
    schema_q = quote_pg_ident(args.target_schema)
    report: Dict[str, Any] = {
        "mode": "apply" if args.apply else "dry-run",
        "target_database": args.target_database,
        "target_schema": args.target_schema,
        "redis_now_ms": args.redis_now_ms,
        "schema_version_before": None,
        "schema_version_after": None,
        "tables": {},
        "pg_wakeup_outbox_summary": {},
        "invariants": {
            "frontier_unchanged": None,
            "catalog_frontier_matches_history": None,
            "metadata_digests_unchanged": None,
            "schema_version_cas_updated": False,
        },
        "blockers": [],
        "errors": [],
        "status": "error",
    }
    errors: List[Dict[str, Any]] = report["errors"]
    blockers: List[Dict[str, Any]] = report["blockers"]

    try:
        with PsqlSession(args) as db:
            version = preflight_and_lock(db, args, apply_mode=args.apply)
            report["schema_version_before"] = version
            if version == TARGET_SCHEMA_VERSION and quarantine_ids:
                raise MigrationError(
                    "invalid_quarantine_on_v31",
                    "Schema is already at v31 (verify-only); --quarantine-dead-letter-ids is rejected.",
                )

            mutate = args.apply and version == SOURCE_SCHEMA_VERSION
            if version == TARGET_SCHEMA_VERSION:
                report["mode"] = "verify-only"

            before_digests = capture_metadata_digests(db, schema_q)
            if mutate:
                db.exec(
                    f"""
                    CREATE TEMP TABLE pg_temp.kodex_v31_frontier_before ON COMMIT DROP AS
                    SELECT a.agent_id, agent_history_frontier(a.agent_id) AS frontier
                    FROM {schema_q}.agents a;
                    """
                )

            commits_rep = process_agent_commits(db, args, schema_q, mutate=mutate, errors=errors)
            frozen_rep = process_frozen_outcomes(db, args, schema_q, mutate=mutate, errors=errors)
            pending_rep = process_pending_events(db, args, schema_q, mutate=mutate, errors=errors)
            outbox_rep, outbox_summary = process_outbox(
                db,
                args,
                schema_q,
                mutate=mutate,
                quarantine_ids=quarantine_ids,
                errors=errors,
                blockers=blockers,
            )

            report["tables"] = {
                "agent_commits": commits_rep,
                "agent_frozen_outcomes": frozen_rep,
                "pending_events": pending_rep,
                "pg_wakeup_outbox": outbox_rep,
            }
            report["pg_wakeup_outbox_summary"] = outbox_summary

            for tbl_name, tbl_rep in report["tables"].items():
                tbl_rep["total_rows_before"] = before_digests[tbl_name]["count"]

            if errors or blockers:
                db.rollback_and_close()
                report["status"] = "blocked" if blockers and not errors else "error"
                write_report(args.report_json, report)
                sys.stderr.write(
                    f"v30-to-v31 {report['mode']} aborted ({report['status']}): "
                    f"{len(blockers)} blocker(s), {len(errors)} error(s).\n"
                )
                return 2 if report["status"] == "blocked" else 1

            # Verify catalog_frontier matches history in all modes.
            cat_drift = int(
                db.scalar(
                    f"""
                    SELECT pg_catalog.count(*)
                    FROM {schema_q}.agents a
                    WHERE a.parent_agent_id IS NULL
                      AND a.catalog_frontier IS DISTINCT FROM agent_history_frontier(a.agent_id);
                    """
                )
            )
            report["invariants"]["catalog_frontier_matches_history"] = (cat_drift == 0)
            if cat_drift != 0:
                errors.append({
                    "table": "agents",
                    "json_path": "catalog_frontier",
                    "reason": f"catalog_frontier_mismatch_count:{cat_drift}",
                })

            if not mutate:
                # Dry-run on v30 or verify-only on v31: assert zero writes and report invariants.
                for tbl_name, tbl_rep in report["tables"].items():
                    tbl_rep["total_rows_after"] = tbl_rep["total_rows_before"]
                outbox_summary["dead_letters_total_after"] = outbox_summary["dead_letters_total_before"]
                outbox_summary["dead_letters_payload_invariance_ok"] = True
                report["invariants"]["frontier_unchanged"] = True
                report["invariants"]["metadata_digests_unchanged"] = True
                report["schema_version_after"] = version
                if version == TARGET_SCHEMA_VERSION:
                    rem_total = (
                        commits_rep["remaining_old_keys"]
                        + frozen_rep["remaining_old_keys"]
                        + pending_rep["remaining_old_keys"]
                        + outbox_rep["remaining_old_keys"]
                    )
                    if rem_total != 0:
                        errors.append({
                            "table": "all",
                            "json_path": "$",
                            "reason": f"v31_verify_found_legacy_keys:{rem_total}",
                        })
                db.rollback_and_close()
                if errors:
                    report["status"] = "error"
                    write_report(args.report_json, report)
                    sys.stderr.write(f"v30-to-v31 {report['mode']} failed with {len(errors)} error(s).\n")
                    return 1
                report["status"] = "ok"
                write_report(args.report_json, report)
                print(json.dumps({"status": "ok", "mode": report["mode"], "version": version}, separators=(",", ":")))
                return 0

            # Post-update verification inside the SAME transaction before schema_version CAS.
            commits_rep["remaining_old_keys"] = verify_agent_commits_no_residue(db, args, schema_q, errors)
            frozen_rep["remaining_old_keys"] = verify_frozen_outcomes_no_residue(db, args, schema_q, errors)
            pending_rep["remaining_old_keys"] = verify_pending_events_no_residue(db, args, schema_q, errors)
            outbox_rem, dl_ok, dl_after = verify_outbox_no_residue_and_dead_letters(
                db, args, schema_q, quarantine_ids, errors
            )
            outbox_rep["remaining_old_keys"] = outbox_rem
            outbox_summary["live_unclaimed_remaining_old_keys"] = outbox_rem
            outbox_summary["dead_letters_total_after"] = dl_after
            outbox_summary["dead_letters_payload_invariance_ok"] = dl_ok
            if not dl_ok or dl_after != outbox_summary["dead_letters_total_before"]:
                errors.append({
                    "table": "pg_wakeup_outbox",
                    "json_path": "dead_letter",
                    "reason": "dead_letter_invariance_failed",
                })

            after_digests = capture_metadata_digests(db, schema_q)
            for tbl_name, tbl_rep in report["tables"].items():
                tbl_rep["total_rows_after"] = after_digests[tbl_name]["count"]
            meta_ok = (after_digests == before_digests)
            report["invariants"]["metadata_digests_unchanged"] = meta_ok
            if not meta_ok:
                errors.append({
                    "table": "all",
                    "json_path": "metadata",
                    "reason": "metadata_digest_mismatch",
                })

            frontier_drift = int(
                db.scalar(
                    f"""
                    SELECT pg_catalog.count(*)
                    FROM pg_temp.kodex_v31_frontier_before b
                    FULL OUTER JOIN (
                        SELECT a.agent_id, agent_history_frontier(a.agent_id) AS frontier
                        FROM {schema_q}.agents a
                    ) a ON a.agent_id = b.agent_id
                    WHERE b.agent_id IS NULL OR a.agent_id IS NULL
                       OR a.frontier IS DISTINCT FROM b.frontier;
                    """
                )
            )
            report["invariants"]["frontier_unchanged"] = (frontier_drift == 0)
            if frontier_drift != 0:
                errors.append({
                    "table": "agents",
                    "json_path": "agent_history_frontier",
                    "reason": f"frontier_drift_count:{frontier_drift}",
                })

            if errors:
                db.rollback_and_close()
                report["status"] = "error"
                write_report(args.report_json, report)
                sys.stderr.write(f"v30-to-v31 verification failed; rolled back ({len(errors)} error(s)).\n")
                return 1

            # Final single-transaction version CAS: 30 -> 31, exactly one row.
            db.exec(
                f"""
                DO $cas$
                DECLARE
                    v_changed BIGINT;
                BEGIN
                    UPDATE {schema_q}.schema_version
                    SET version = {TARGET_SCHEMA_VERSION}
                    WHERE singleton IS TRUE AND version = {SOURCE_SCHEMA_VERSION};
                    GET DIAGNOSTICS v_changed = ROW_COUNT;
                    IF v_changed <> 1 THEN
                        RAISE EXCEPTION 'schema_version CAS failed: expected 1 row updated, got %', v_changed;
                    END IF;
                    IF (SELECT pg_catalog.count(*) FROM {schema_q}.schema_version) <> 1
                       OR NOT EXISTS (
                           SELECT 1 FROM {schema_q}.schema_version
                           WHERE singleton IS TRUE AND version = {TARGET_SCHEMA_VERSION}
                       ) THEN
                        RAISE EXCEPTION 'schema_version post-CAS verification failed';
                    END IF;
                END $cas$;
                """
            )
            report["invariants"]["schema_version_cas_updated"] = None
            db.commit()
            report["invariants"]["schema_version_cas_updated"] = True
            report["schema_version_after"] = TARGET_SCHEMA_VERSION
            report["status"] = "ok"
            write_report(args.report_json, report)
            print(json.dumps({"status": "ok", "mode": "apply", "version": TARGET_SCHEMA_VERSION}, separators=(",", ":")))
            return 0
    except MigrationError as exc:
        report["status"] = "outcome_unknown" if exc.unknown_outcome else "error"
        errors.append({"table": "session", "json_path": "$", "reason": f"{exc.code}: {exc}"})
        write_report(args.report_json, report)
        sys.stderr.write(f"v30-to-v31 {report['status']}: {exc.code}: {exc}\n")
        return 3 if exc.unknown_outcome else 1
    except Exception as exc:
        report["status"] = "error"
        errors.append({"table": "session", "json_path": "$", "reason": f"unexpected_error:{type(exc).__name__}"})
        write_report(args.report_json, report)
        sys.stderr.write(f"v30-to-v31 unexpected error: {type(exc).__name__}\n")
        return 1


if __name__ == "__main__":
    raise SystemExit(run())
