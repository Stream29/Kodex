#!/usr/bin/env python3
"""
Kodex PostgreSQL v9 -> v10 maintenance manifest exporter & pre-cutover auditor.

Python 3.9+ stdlib, psql, and the target JVM runtime for payload and schedule audits.
Implements L1 migration evidence gates 1-4 and parent spec §六:
  1. Single REPEATABLE READ READ ONLY MVCC snapshot of target v9 PostgreSQL schema.
  2. Strict v9 TurnControl codec decoding of every pg_wakeup_outbox row (never prefix-based):
     - Any immediate outbox row (steer/resume/clear_pending/revert/compact/reconfigure/fail_turn) blocks.
     - Any unknown/malformed payload, orphan await_timeout, wrong epoch, duplicate, or deadline mismatch blocks.
     - Verifies normalizeToPostgresMicros(snapshot.timeoutAt) == deliver_after and computes
       ceilMicros(snapshot.timeoutAt) for new L0 scheduled_jobs.scheduled_at from the exact raw value.
  3. Verifies not-claimable proof (audited monotonic clock and future deadline, or audited durable
     non-delivery proof) AND audits Redis :controls, live :turn, :watchdog:*, System dedup, legacy
     unscoped dedup, and terminal leases/meta/outbox (missing Redis keys NEVER prove non-delivery).
  4. Partitions active PendingAwaitRecord entries (including mixed ToolPending batches, orthogonal to
     completion_status) into checked_waits ('scheduled' | 'no_timeout'), verifies terminal exit evidence
     for PendingSpawnTerminalAwait, blocks pending synchronous_cli asks, validates schedules (finite
     trigger_at, IANA zone rejecting localtime/posixrules, full L0 5-field CronExpression + 8y horizon),
     and computes Kodex UUIDv8 terminal_ref_seq high-water mark (skipping legacy random UUIDv4).
  5. Emits deterministic JSON manifest report and pg_temp SQL staging file for v9-to-v10.sql.
"""

from __future__ import annotations

import argparse
import base64
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import socket
import ssl
import struct
import subprocess
import sys
from typing import Any, Dict, Iterable, List, Optional, Sequence, Set, Tuple
import urllib.parse


PG_MIN_SECOND = -210_866_803_200
PG_END_SECOND = 9_224_318_016_000
V8_HI_PREFIX = 0x4B445854_00008000
V8_LO_VALUE_MASK = 0x3FFF_FFFF_FFFF_FFFF

TERMINAL_REF_RE = re.compile(r"^[A-Za-z0-9_-]{21}[AQgw]$")
ISO_INSTANT_RE = re.compile(
    r"^([0-9]{4})-([0-9]{2})-([0-9]{2})[Tt ]"
    r"([0-9]{2}):([0-9]{2}):([0-9]{2})"
    r"(?:\.([0-9]{1,9}))?"
    r"(?:([Zz])|([+-])([0-9]{2}):([0-9]{2})(?::([0-9]{2}))?)$"
)

STATE_HISTORY_TYPES: Set[str] = {
    "user_message",
    "assistant_message_commentary",
    "assistant_message_final",
    "developer_message",
    "agent_message",
    "event_ask_user",
    "event_schedule",
    "event_terminal_exited",
    "event_subagent_completed",
    "tool_spawn_terminal",
    "tool_await_event",
    "tool_patch",
    "tool_read_media",
    "fallback_json_tool",
    "acp_tool_call",
    "tool_invalid_call",
    "tool_server_search",
    "tool_hosted_web_search",
    "tool_hosted_image_generation",
    "reasoning",
    "plan_update",
    "acp_plan_update",
    "compaction_replay",
    "summary_compaction",
    "turn_aborted",
    "error",
}

V9_IMMEDIATE_CONTROL_TYPES: Set[str] = {
    "steer",
    "resume",
    "reconfigure_execution",
    "compact",
    "revert",
    "clear_pending",
    "fail_turn",
}

DISALLOWED_ZONES_LOWER: Set[str] = {"localtime", "posixrules", "factory"}



@dataclass(frozen=True)
class MicroInstant:
    epoch_seconds: int
    micros: int  # 0..999_999

    def to_utc_iso(self) -> str:
        dt = datetime(1970, 1, 1, tzinfo=timezone.utc) + timedelta(
            seconds=self.epoch_seconds, microseconds=self.micros
        )
        return (
            f"{dt.year:04d}-{dt.month:02d}-{dt.day:02d}"
            f"T{dt.hour:02d}:{dt.minute:02d}:{dt.second:02d}.{dt.microsecond:06d}Z"
        )

    def sort_key(self) -> Tuple[int, int]:
        return (self.epoch_seconds, self.micros)

    def __lt__(self, other: MicroInstant) -> bool:
        return self.sort_key() < other.sort_key()

    def __le__(self, other: MicroInstant) -> bool:
        return self.sort_key() <= other.sort_key()

    def __gt__(self, other: MicroInstant) -> bool:
        return self.sort_key() > other.sort_key()

    def __ge__(self, other: MicroInstant) -> bool:
        return self.sort_key() >= other.sort_key()


def parse_iso_instant_ns(raw: str) -> Tuple[int, int]:
    """Parses ISO-8601 instant into (epoch_seconds, nanos_of_second) with exact integer math."""
    if not isinstance(raw, str):
        raise ValueError(f"Expected ISO-8601 string, got {type(raw).__name__}")
    m = ISO_INSTANT_RE.match(raw)
    if not m:
        raise ValueError(f"Invalid ISO-8601 instant: {raw!r}")
    year, month, day = int(m.group(1)), int(m.group(2)), int(m.group(3))
    hour, minute, second = int(m.group(4)), int(m.group(5)), int(m.group(6))
    frac = m.group(7) or ""
    nanos = int(frac.ljust(9, "0"))
    if m.group(8):
        offset_sec = 0
    else:
        sign = 1 if m.group(9) == "+" else -1
        oh, om = int(m.group(10)), int(m.group(11))
        os_ = int(m.group(12) or "0")
        if oh > 23 or om > 59 or os_ > 59:
            raise ValueError(f"Invalid UTC offset in instant: {raw!r}")
        offset_sec = sign * (oh * 3600 + om * 60 + os_)
    tz = timezone(timedelta(seconds=offset_sec))
    dt = datetime(year, month, day, hour, minute, second, tzinfo=tz)
    delta = dt.astimezone(timezone.utc) - datetime(1970, 1, 1, tzinfo=timezone.utc)
    epoch_seconds = delta.days * 86400 + delta.seconds
    if not (PG_MIN_SECOND <= epoch_seconds < PG_END_SECOND):
        raise ValueError(f"Instant outside PostgreSQL finite range: {raw!r}")
    return epoch_seconds, nanos


def normalize_to_postgres_micros(raw: str) -> MicroInstant:
    """Exact port of PostgresTables.kt Instant.normalizeToPostgresMicros() (half-up at 500ns)."""
    epoch_seconds, nanos = parse_iso_instant_ns(raw)
    rem = nanos % 1_000
    if rem == 0:
        micros = nanos // 1_000
        return MicroInstant(epoch_seconds, micros)
    rounded = nanos - rem + (1_000 if rem >= 500 else 0)
    if rounded >= 1_000_000_000:
        sec = epoch_seconds + 1
        if not (PG_MIN_SECOND <= sec < PG_END_SECOND):
            raise ValueError(f"Rounded instant outside PostgreSQL finite range: {raw!r}")
        return MicroInstant(sec, 0)
    return MicroInstant(epoch_seconds, rounded // 1_000)


def ceil_micros(raw: str) -> MicroInstant:
    """Exact port of scheduler/contract JobTimeImpl.kt normalizeJobInstant() (ceilMicros)."""
    epoch_seconds, nanos = parse_iso_instant_ns(raw)
    total_micros = (nanos + 999) // 1_000
    sec = epoch_seconds + total_micros // 1_000_000
    rem_micros = total_micros % 1_000_000
    if not (PG_MIN_SECOND <= sec < PG_END_SECOND):
        raise ValueError(f"Ceiling instant outside PostgreSQL finite range: {raw!r}")
    return MicroInstant(sec, rem_micros)


def decode_v8_terminal_seq(ref: str) -> Optional[int]:
    """Exact port of EnvironmentTerminalRef.decodeSequence() for Kodex reversible UUIDv8 refs."""
    if not isinstance(ref, str) or not TERMINAL_REF_RE.match(ref):
        return None
    raw = base64.urlsafe_b64decode(ref + "==")
    if len(raw) != 16:
        return None
    hi, lo = struct.unpack(">QQ", raw)
    if (hi & ~1) != V8_HI_PREFIX:
        return None
    if (lo >> 62) != 2:
        return None
    seq = ((hi & 1) << 62) | (lo & V8_LO_VALUE_MASK)
    return seq if seq > 0 else None


def run_jvm_audit(bridge: str, request: str, expected: int) -> List[str]:
    classpath = os.environ.get("KODEX_MIGRATION_CLASSPATH")
    if not classpath:
        raise ValueError("Set KODEX_MIGRATION_CLASSPATH to the target backend runtime classpath.")
    java_home = os.environ.get("JAVA_HOME")
    java = os.path.join(java_home, "bin", "java") if java_home else "java"
    result = subprocess.run(
        [java, "-cp", classpath, f"io.github.stream29.kodex.agentstorage.postgres.{bridge}"],
        input=request, capture_output=True, encoding="utf-8",
    )
    lines = result.stdout.splitlines()
    if result.returncode or len(lines) != expected:
        raise ValueError(f"{bridge} failed or returned incomplete results: {result.stderr.strip()}")
    return lines


def audit_payloads(rows: List[Tuple[str, str, str]]) -> List[str]:
    if not rows:
        return []
    request = "".join(
        f"{kind}\t{key}\t{base64.b64encode(bytes.fromhex(payload_hex)).decode()}\n"
        for kind, key, payload_hex in rows
    )
    lines = run_jvm_audit("V9MigrationPayloadAudit", request, len(rows))
    errors = []
    for (_, key, _), line in zip(rows, lines):
        fields = line.split("\t", 2)
        if fields == [key, "OK"]:
            continue
        if len(fields) != 3 or fields[:2] != [key, "ERR"]:
            raise ValueError(f"Invalid JVM codec response for {key}")
        errors.append(f"Blocked (v9 Kotlin codec): {key}: {fields[2]}")
    return errors


def audit_cron_schedules(schedules: List[Dict[str, Any]]) -> None:
    """One JVM for the entire batch, using exactly the scheduler that will run the jobs."""
    rows = [s for s in schedules if s["spec_type"] == "cron"]
    if not rows:
        return
    request = "".join(
        f"{s['schedule_id']}\t{s['zone_id']}\t{s['scheduled_at']}\t"
        f"{base64.b64encode(s['cron'].encode()).decode()}\n" for s in rows
    )
    lines = run_jvm_audit("V9ScheduleAudit", request, len(rows))
    for row, line in zip(rows, lines):
        sid, next_at = line.split("\t")
        if sid != str(row["schedule_id"]) or normalize_to_postgres_micros(next_at) <= normalize_to_postgres_micros(row["scheduled_at"]):
            raise ValueError(f"Invalid L0 result for schedule_id={row['schedule_id']}")
        row["next_trigger_at"] = next_at


def timezone_error(zone_id: str, pg_timezone_names: Set[str]) -> Optional[str]:
    if not isinstance(zone_id, str) or not zone_id or zone_id.strip() != zone_id:
        return f"Zone ID {zone_id!r} must be a non-blank trimmed IANA timezone."
    if zone_id.lower() in DISALLOWED_ZONES_LOWER:
        return f"Disallowed timezone {zone_id!r} (localtime/posixrules/factory are rejected)."
    if zone_id.startswith("posix/") or zone_id.startswith("right/"):
        return f"Disallowed POSIX/right timezone prefix: {zone_id!r}."
    if zone_id not in pg_timezone_names:
        return f"Timezone {zone_id!r} is not present in pg_catalog.pg_timezone_names."
    return None


# ---------------------------------------------------------------------------
# Minimal pure-stdlib RESP2 Redis client (no external redis-py required)
# ---------------------------------------------------------------------------

class Resp2Client:
    def __init__(self, url: str, timeout: float = 10.0) -> None:
        parsed = urllib.parse.urlparse(url)
        if parsed.scheme not in ("redis", "rediss"):
            raise ValueError(f"Unsupported Redis URL scheme: {parsed.scheme!r}")
        host = parsed.hostname or "127.0.0.1"
        port = parsed.port or 6379
        db_str = (parsed.path or "/0").lstrip("/")
        db = int(db_str) if db_str else 0
        raw_sock = socket.create_connection((host, port), timeout=timeout)
        if parsed.scheme == "rediss":
            ctx = ssl.create_default_context()
            self._sock: socket.socket = ctx.wrap_socket(raw_sock, server_hostname=host)
        else:
            self._sock = raw_sock
        self._rfile = self._sock.makefile("rb")
        if parsed.password is not None:
            if parsed.username:
                self.command("AUTH", parsed.username, parsed.password)
            else:
                self.command("AUTH", parsed.password)
        if db != 0:
            self.command("SELECT", str(db))

    def close(self) -> None:
        try:
            self._rfile.close()
        finally:
            self._sock.close()

    def __enter__(self) -> Resp2Client:
        return self

    def __exit__(self, *_: Any) -> None:
        self.close()

    def _encode(self, args: Sequence[str]) -> bytes:
        parts = [f"*{len(args)}\r\n".encode("ascii")]
        for arg in args:
            b = arg.encode("utf-8")
            parts.append(f"${len(b)}\r\n".encode("ascii"))
            parts.append(b)
            parts.append(b"\r\n")
        return b"".join(parts)

    def _read_line(self) -> bytes:
        line = self._rfile.readline()
        if not line.endswith(b"\r\n"):
            raise ConnectionError("Unexpected EOF reading from Redis.")
        return line[:-2]

    def _read_reply(self) -> Any:
        line = self._read_line()
        prefix = line[:1]
        body = line[1:]
        if prefix == b"+":
            return body.decode("utf-8", errors="replace")
        if prefix == b"-":
            raise RuntimeError(f"Redis error: {body.decode('utf-8', errors='replace')}")
        if prefix == b":":
            return int(body)
        if prefix == b"$":
            length = int(body)
            if length == -1:
                return None
            data = self._rfile.read(length)
            crlf = self._rfile.read(2)
            if len(data) != length or crlf != b"\r\n":
                raise ConnectionError("Truncated bulk string from Redis.")
            return data
        if prefix == b"*":
            count = int(body)
            if count == -1:
                return None
            return [self._read_reply() for _ in range(count)]
        raise RuntimeError(f"Unexpected RESP2 prefix: {prefix!r}")

    def command(self, *args: str) -> Any:
        self._sock.sendall(self._encode(args))
        return self._read_reply()

    def scan_keys(self, pattern: str) -> List[str]:
        cursor = "0"
        keys: List[str] = []
        while True:
            res = self.command("SCAN", cursor, "MATCH", pattern, "COUNT", "500")
            cursor = res[0].decode("utf-8")
            for k in res[1]:
                keys.append(k.decode("utf-8"))
            if cursor == "0":
                break
        return sorted(set(keys))


@dataclass
class RedisAuditSnapshot:
    turns: Dict[int, str] = field(default_factory=dict)
    watchdog_active_turns: List[str] = field(default_factory=list)
    watchdog_turn_states: Dict[str, str] = field(default_factory=dict)
    watchdog_claims: Dict[str, str] = field(default_factory=dict)
    controls: Dict[int, List[str]] = field(default_factory=dict)
    admission_system: Dict[int, Set[str]] = field(default_factory=dict)
    admission_legacy: Dict[int, Set[str]] = field(default_factory=dict)
    terminal_leases: List[str] = field(default_factory=list)
    terminal_outbox: List[str] = field(default_factory=list)
    terminal_meta: Dict[str, Dict[str, str]] = field(default_factory=dict)


def load_redis_snapshot_from_dump(path: str) -> RedisAuditSnapshot:
    with open(path, "r", encoding="utf-8") as fh:
        raw = json.load(fh)
    if not isinstance(raw, dict):
        raise ValueError("Redis dump JSON must be an object.")
    snap = RedisAuditSnapshot()
    for k, v in (raw.get("turns") or {}).items():
        snap.turns[int(k)] = str(v)
    snap.watchdog_active_turns = [str(x) for x in (raw.get("watchdog_active_turns") or [])]
    for k, v in (raw.get("watchdog_turn_states") or {}).items():
        snap.watchdog_turn_states[str(k)] = str(v)
    for k, v in (raw.get("watchdog_claims") or {}).items():
        snap.watchdog_claims[str(k)] = str(v)
    for k, v in (raw.get("controls") or {}).items():
        snap.controls[int(k)] = [str(item) for item in v]
    for k, v in (raw.get("admission_system") or {}).items():
        snap.admission_system[int(k)] = {str(x) for x in v}
    for k, v in (raw.get("admission_legacy") or {}).items():
        snap.admission_legacy[int(k)] = {str(x) for x in v}
    snap.terminal_leases = [str(x) for x in (raw.get("terminal_leases") or [])]
    snap.terminal_outbox = [str(x) for x in (raw.get("terminal_outbox") or [])]
    for ref, meta in (raw.get("terminal_meta") or {}).items():
        snap.terminal_meta[str(ref)] = {str(mk): str(mv) for mk, mv in meta.items()}
    return snap


def load_redis_snapshot_live(
    redis_url: str, turn_prefix: str, terminal_prefix: str
) -> RedisAuditSnapshot:
    tp = turn_prefix.rstrip(":")
    ep = terminal_prefix.rstrip(":")
    snap = RedisAuditSnapshot()
    agent_turn_re = re.compile(rf"^{re.escape(tp)}:\{{([0-9]+)\}}:turn$")
    agent_controls_re = re.compile(rf"^{re.escape(tp)}:\{{([0-9]+)\}}:controls$")
    agent_adm_sys_re = re.compile(rf"^{re.escape(tp)}:\{{([0-9]+)\}}:admission:system:(.+)$")
    agent_adm_legacy_re = re.compile(rf"^{re.escape(tp)}:\{{([0-9]+)\}}:admission:(.+)$")
    term_meta_re = re.compile(rf"^{re.escape(ep)}:meta:(.+)$")

    with Resp2Client(redis_url) as client:
        for key in client.scan_keys(f"{tp}:{{*}}:turn"):
            m = agent_turn_re.match(key)
            if m:
                val = client.command("GET", key)
                if val is not None:
                    snap.turns[int(m.group(1))] = val.decode("utf-8", errors="replace")

        wd_active = client.command("ZRANGE", f"{tp}:watchdog:active_turns", "0", "-1") or []
        snap.watchdog_active_turns = [x.decode("utf-8", errors="replace") for x in wd_active]

        wd_states = client.command("HGETALL", f"{tp}:watchdog:turn_states") or []
        for i in range(0, len(wd_states), 2):
            snap.watchdog_turn_states[wd_states[i].decode("utf-8", errors="replace")] = wd_states[i + 1].decode(
                "utf-8", errors="replace"
            )

        wd_claims = client.command("HGETALL", f"{tp}:watchdog:claims") or []
        for i in range(0, len(wd_claims), 2):
            snap.watchdog_claims[wd_claims[i].decode("utf-8", errors="replace")] = wd_claims[i + 1].decode(
                "utf-8", errors="replace"
            )

        for key in client.scan_keys(f"{tp}:{{*}}:controls"):
            m = agent_controls_re.match(key)
            if m:
                items = client.command("LRANGE", key, "0", "-1") or []
                snap.controls[int(m.group(1))] = [x.decode("utf-8", errors="replace") for x in items]

        for key in client.scan_keys(f"{tp}:{{*}}:admission:*"):
            m_sys = agent_adm_sys_re.match(key)
            if m_sys:
                snap.admission_system.setdefault(int(m_sys.group(1)), set()).add(m_sys.group(2))
                continue
            m_leg = agent_adm_legacy_re.match(key)
            if m_leg:
                rest = m_leg.group(2)
                if not rest.startswith("client:") and not rest.startswith("system:"):
                    snap.admission_legacy.setdefault(int(m_leg.group(1)), set()).add(rest)

        leases = client.command("ZRANGE", f"{ep}:leases", "0", "-1") or []
        snap.terminal_leases = [x.decode("utf-8", errors="replace") for x in leases]

        t_outbox = client.command("LRANGE", f"{ep}:terminal-event-outbox", "0", "-1") or []
        snap.terminal_outbox = [x.decode("utf-8", errors="replace") for x in t_outbox]

        for key in client.scan_keys(f"{ep}:meta:*"):
            m = term_meta_re.match(key)
            if m:
                raw_h = client.command("HGETALL", key) or []
                meta: Dict[str, str] = {}
                for i in range(0, len(raw_h), 2):
                    meta[raw_h[i].decode("utf-8", errors="replace")] = raw_h[i + 1].decode(
                        "utf-8", errors="replace"
                    )
                snap.terminal_meta[m.group(1)] = meta
    return snap


# ---------------------------------------------------------------------------
# PostgreSQL single REPEATABLE READ READ ONLY snapshot reader via psql
# ---------------------------------------------------------------------------

def _quote_pg_ident(ident: str) -> str:
    if not ident or "\x00" in ident:
        raise ValueError(f"Invalid PostgreSQL identifier: {ident!r}")
    return '"' + ident.replace('"', '""') + '"'


def fetch_pg_v9_snapshot(args: argparse.Namespace) -> Dict[str, Any]:
    s = _quote_pg_ident(args.schema)
    state_types_sql = ", ".join(f"'{t}'" for t in sorted(STATE_HISTORY_TYPES))
    query = f"""
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL search_path TO pg_catalog;
SET LOCAL TimeZone = 'UTC';
SELECT pg_catalog.json_build_object(
    'schema_exists', EXISTS (SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = {sql_lit(args.schema)}),
    'schema_version', (SELECT version FROM {s}.schema_version WHERE singleton),
    'pg_now', pg_catalog.now(),
    'statement_at', pg_catalog.statement_timestamp(),
    'latest_write', GREATEST(
        (SELECT max(created_at) FROM {s}.agent_commits),
        (SELECT max(created_at) FROM {s}.pg_wakeup_outbox),
        (SELECT max(created_at) FROM {s}.schedules),
        (SELECT max(GREATEST(created_at, updated_at, archived_at)) FROM {s}.sessions),
        (SELECT max(updated_at) FROM {s}.acp_client_configs)
    ),
    'pg_timezone_names', COALESCE((SELECT pg_catalog.json_agg(name ORDER BY name) FROM pg_catalog.pg_timezone_names), '[]'::json),
    'agents', COALESCE((
        SELECT pg_catalog.json_agg(pg_catalog.json_build_object(
            'agent_id', a.agent_id,
            'root_agent_id', a.root_agent_id,
            'parent_agent_id', a.parent_agent_id,
            'completion_status', a.completion_status,
            'cache_nonce', a.cache_nonce,
            'turn_clock', a.turn_clock,
            'frontier_kind', a.frontier_kind,
            'has_pending_ask', a.has_pending_ask
        ) ORDER BY a.agent_id)
        FROM {s}.agents a
    ), '[]'::json),
    'latest_state', COALESCE((
        SELECT pg_catalog.json_agg(pg_catalog.json_build_object(
            'agent_id', t.agent_id,
            'commit_index', t.commit_index,
            'type', t.type
        ) ORDER BY t.agent_id)
        FROM (
            SELECT DISTINCT ON (c.agent_id) c.agent_id, c.commit_index, c.type
            FROM {s}.agent_commits c
            WHERE c.type IN ({state_types_sql})
            ORDER BY c.agent_id, c.commit_index DESC, c.ordinal DESC
        ) t
    ), '[]'::json),
    'latest_unstable', COALESCE((
        SELECT pg_catalog.json_agg(pg_catalog.json_build_object(
            'agent_id', t.agent_id,
            'commit_id', t.id,
            'commit_index', t.commit_index,
            'ordinal', t.ordinal,
            'payload_hex', pg_catalog.encode(pg_catalog.convert_to(t.payload_json, 'UTF8'), 'hex')
        ) ORDER BY t.agent_id)
        FROM (
            SELECT DISTINCT ON (c.agent_id) c.agent_id, c.id, c.commit_index, c.ordinal, c.payload_json
            FROM {s}.agent_commits c
            WHERE c.type = 'unstable_snapshot'
            ORDER BY c.agent_id, c.commit_index DESC, c.ordinal DESC
        ) t
    ), '[]'::json),
    'latest_ask', COALESCE((
        SELECT pg_catalog.json_agg(pg_catalog.json_build_object(
            'agent_id', t.agent_id,
            'commit_id', t.id,
            'commit_index', t.commit_index,
            'ordinal', t.ordinal,
            'payload_hex', pg_catalog.encode(pg_catalog.convert_to(t.payload_json, 'UTF8'), 'hex')
        ) ORDER BY t.agent_id)
        FROM (
            SELECT DISTINCT ON (c.agent_id) c.agent_id, c.id, c.commit_index, c.ordinal, c.payload_json
            FROM {s}.agent_commits c
            WHERE c.type = 'ask_user_snapshot'
            ORDER BY c.agent_id, c.commit_index DESC, c.ordinal DESC
        ) t
    ), '[]'::json),
    'outbox', COALESCE((
        SELECT pg_catalog.json_agg(pg_catalog.json_build_object(
            'id', o.id,
            'agent_id', o.agent_id,
            'command_id', o.command_id,
            'deliver_after', CASE WHEN pg_catalog.isfinite(o.deliver_after)
                THEN pg_catalog.to_char(o.deliver_after AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
                ELSE o.deliver_after::text END,
            'deliver_after_finite', pg_catalog.isfinite(o.deliver_after),
            'created_at', CASE WHEN pg_catalog.isfinite(o.created_at)
                THEN pg_catalog.to_char(o.created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
                ELSE o.created_at::text END,
            'created_at_finite', pg_catalog.isfinite(o.created_at),
            'payload_hex', pg_catalog.encode(pg_catalog.convert_to(o.payload_json, 'UTF8'), 'hex')
        ) ORDER BY o.id)
        FROM {s}.pg_wakeup_outbox o
    ), '[]'::json),
    'schedules', COALESCE((
        SELECT pg_catalog.json_agg(pg_catalog.json_build_object(
            'schedule_id', sc.schedule_id,
            'root_agent_id', sc.root_agent_id,
            'trigger_at', CASE WHEN sc.trigger_at IS NULL THEN NULL
                WHEN pg_catalog.isfinite(sc.trigger_at)
                THEN pg_catalog.to_char(sc.trigger_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
                ELSE sc.trigger_at::text END,
            'trigger_at_finite', (sc.trigger_at IS NOT NULL AND pg_catalog.isfinite(sc.trigger_at)),
            'cron', sc.cron,
            'description', sc.description
        ) ORDER BY sc.schedule_id)
        FROM {s}.schedules sc
    ), '[]'::json),
    'terminal_commits', COALESCE((
        SELECT pg_catalog.json_agg(pg_catalog.json_build_object(
            'agent_id', c.agent_id,
            'type', c.type,
            'created_at', pg_catalog.to_char(c.created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
            'payload_hex', pg_catalog.encode(pg_catalog.convert_to(c.payload_json, 'UTF8'), 'hex')
        ) ORDER BY c.id)
        FROM {s}.agent_commits c
        WHERE c.type IN ('tool_spawn_terminal', 'event_terminal_exited', 'unstable_snapshot')
          AND pg_catalog.strpos(c.payload_json, '"terminal_id"') > 0
    ), '[]'::json),
    'captured_at', pg_catalog.clock_timestamp()
)::text;
COMMIT;
"""
    cmd = [args.psql_bin, "-X", "-w", "-v", "ON_ERROR_STOP=1", "-q", "-t", "-A"]
    if args.database_url:
        cmd.append(args.database_url)
    else:
        if args.pg_host:
            cmd.extend(["-h", args.pg_host])
        if args.pg_port:
            cmd.extend(["-p", str(args.pg_port)])
        if args.pg_db:
            cmd.extend(["-d", args.pg_db])
        if args.pg_user:
            cmd.extend(["-U", args.pg_user])

    env = os.environ.copy()
    if args.pg_password is not None:
        env["PGPASSWORD"] = args.pg_password
    if args.pg_sslmode is not None:
        env["PGSSLMODE"] = args.pg_sslmode

    proc = subprocess.run(cmd, input=query, text=True, capture_output=True, env=env, check=False)
    if proc.returncode != 0:
        raise RuntimeError(f"psql snapshot query failed (exit={proc.returncode}): {proc.stderr.strip()}")
    lines = [ln for ln in proc.stdout.splitlines() if ln.strip()]
    if not lines:
        raise RuntimeError("psql snapshot query returned empty output.")
    return json.loads(lines[-1])


def sql_lit(text: str) -> str:
    return "'" + text.replace("'", "''") + "'"


def sql_utf8_text(text: str) -> str:
    """Losslessly passes arbitrary UTF-8 text (including quotes/newlines/non-ASCII) via hex bytea."""
    hex_str = text.encode("utf-8").hex()
    return f"pg_catalog.convert_from(pg_catalog.decode('{hex_str}', 'hex'), 'UTF8')"


def decode_hex_json(hex_payload: str) -> Tuple[bytes, str, Any]:
    raw_bytes = bytes.fromhex(hex_payload)
    text = raw_bytes.decode("utf-8")
    parsed = json.loads(text)
    return raw_bytes, text, parsed


def _parse_int64_field(value: Any) -> Optional[int]:
    if isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value
    if isinstance(value, str) and re.fullmatch(r"-?[0-9]+", value):
        return int(value)
    return None


def _is_v8_completion_clear_pending(obj: Any) -> bool:
    return (
        isinstance(obj, dict)
        and obj.get("type") == "clear_pending"
        and isinstance(obj.get("from_completion"), bool)
        and obj.get("from_completion") is True
    )


def _extract_terminal_refs_and_exits(
    pg: Dict[str, Any],
    redis_snap: RedisAuditSnapshot,
    agents_by_id: Dict[int, Dict[str, Any]],
    extra_verified_exits: Dict[str, Dict[str, Any]],
) -> Tuple[Set[str], Dict[str, Tuple[str, str]]]:
    """
    Collects all observed terminal refs (for v8 high-water mark) and verifiable terminal exit
    records (terminal_ref -> (DynamicEventRecordPayload JSON, occurred_at UTC ISO)).
    """
    all_refs: Set[str] = set()
    verified_exits: Dict[str, Tuple[str, str]] = {}

    def record_exit(
        ref: str,
        name: str,
        command: str,
        status: str,
        exit_code: Optional[int],
        occurred_at: str,
        agent_id: Optional[int],
        environment_id: Optional[str],
    ) -> None:
        if ref in verified_exits:
            return
        root_agent_id = agents_by_id[agent_id]["root_agent_id"] if agent_id in agents_by_id else None
        auth_scope: Dict[str, Any] = {}
        if root_agent_id is not None:
            auth_scope["root_agent_id"] = root_agent_id
        if agent_id is not None:
            auth_scope["agent_id"] = agent_id
        if environment_id:
            auth_scope["environment_id"] = environment_id
        body: Dict[str, Any] = {
            "type": "terminal_exited",
            "terminal_id": ref,
            "name": name,
            "command": command,
            "status": status,
        }
        if exit_code is not None:
            body["exit_code"] = exit_code
        payload = {
            "auth_scope": auth_scope,
            "body": body,
        }
        # Normalize occurred_at to exact PG microsecond UTC ISO.
        norm_ts = normalize_to_postgres_micros(occurred_at).to_utc_iso()
        verified_exits[ref] = (json.dumps(payload, separators=(",", ":"), ensure_ascii=False), norm_ts)

    # 1. Scan PG commits for terminal refs and already-persisted terminal exits.
    for row in pg["terminal_commits"]:
        try:
            _, _, obj = decode_hex_json(row["payload_hex"])
        except Exception:
            continue
        ctype = row["type"]
        aid = int(row["agent_id"])
        created_at = row["created_at"]
        if ctype == "event_terminal_exited" and isinstance(obj, dict):
            ref = obj.get("terminal_id")
            if isinstance(ref, str) and TERMINAL_REF_RE.match(ref):
                all_refs.add(ref)
                status = obj.get("status") or "exited"
                if status in ("exited", "killed", "disconnected"):
                    record_exit(
                        ref=ref,
                        name=str(obj.get("name") or "terminal"),
                        command=str(obj.get("command") or ""),
                        status=status,
                        exit_code=obj.get("exit_code") if isinstance(obj.get("exit_code"), int) else None,
                        occurred_at=created_at,
                        agent_id=aid,
                        environment_id=None,
                    )
        elif ctype == "tool_spawn_terminal" and isinstance(obj, dict):
            res = obj.get("result")
            val = res.get("value") if isinstance(res, dict) and res.get("type") == "output" else None
            if isinstance(val, dict):
                ref = val.get("terminal_id")
                if isinstance(ref, str) and TERMINAL_REF_RE.match(ref):
                    all_refs.add(ref)
                    status = val.get("status")
                    if status in ("exited", "killed", "disconnected"):
                        args_obj = obj.get("arguments") if isinstance(obj.get("arguments"), dict) else {}
                        record_exit(
                            ref=ref,
                            name=str(args_obj.get("name") or "terminal"),
                            command=str(args_obj.get("cmd") or ""),
                            status=status,
                            exit_code=val.get("exit_code") if isinstance(val.get("exit_code"), int) else None,
                            occurred_at=created_at,
                            agent_id=aid,
                            environment_id=None,
                        )
        elif ctype == "unstable_snapshot" and isinstance(obj, list):
            for elem in obj:
                if isinstance(elem, dict):
                    ref = elem.get("terminal_id")
                    if isinstance(ref, str) and TERMINAL_REF_RE.match(ref):
                        all_refs.add(ref)

    # 2. Scan Redis terminal metadata (already-drained terminated terminals only).
    for ref, meta in sorted(redis_snap.terminal_meta.items()):
        if TERMINAL_REF_RE.match(ref):
            all_refs.add(ref)
        status = meta.get("status")
        if status in ("exited", "killed") and TERMINAL_REF_RE.match(ref):
            updated_ms = _parse_int64_field(meta.get("updatedAtMs"))
            if updated_ms is None:
                continue
            occ = MicroInstant(updated_ms // 1000, (updated_ms % 1000) * 1000).to_utc_iso()
            aid_parsed = _parse_int64_field(meta.get("agentId"))
            ec_parsed = _parse_int64_field(meta.get("exitCode"))
            record_exit(
                ref=ref,
                name=meta.get("name") or "terminal",
                command=meta.get("command") or "",
                status=status,
                exit_code=ec_parsed,
                occurred_at=occ,
                agent_id=aid_parsed,
                environment_id=meta.get("environmentId"),
            )

    # 3. Operator-supplied verified terminal exits (for terminals evicted from Redis post-retention).
    for ref, info in sorted(extra_verified_exits.items()):
        if not TERMINAL_REF_RE.match(ref):
            continue
        all_refs.add(ref)
        status = str(info.get("status") or "")
        if status not in ("exited", "killed", "disconnected"):
            continue
        record_exit(
            ref=ref,
            name=str(info.get("name") or "terminal"),
            command=str(info.get("command") or ""),
            status=status,
            exit_code=info.get("exit_code") if isinstance(info.get("exit_code"), int) else None,
            occurred_at=str(info["occurred_at"]),
            agent_id=info.get("agent_id") if isinstance(info.get("agent_id"), int) else None,
            environment_id=info.get("environment_id"),
        )

    return all_refs, verified_exits


def audit_and_build_manifest(
    pg: Dict[str, Any],
    redis_snap: RedisAuditSnapshot,
    target_schema: str,
    default_zone_id: Optional[str],
    schedule_zones: Dict[int, str],
    audited_undelivered_ids: Set[int],
    extra_verified_exits: Dict[str, Dict[str, Any]],
    audited_monotonic_clock: bool = False,
) -> Tuple[Dict[str, Any], List[str], Optional[str]]:
    errors: List[str] = []

    if not pg.get("schema_exists"):
        errors.append(f"Target PostgreSQL schema {target_schema!r} does not exist.")
        return {"ok": False, "errors": errors}, errors, None

    if pg.get("schema_version") != 9:
        errors.append(f"Expected PostgreSQL schema_version = 9, found {pg.get('schema_version')!r}.")

    pg_tz_names: Set[str] = set(pg.get("pg_timezone_names") or [])
    captured_at_raw: str = pg["captured_at"]
    captured_at_micro = normalize_to_postgres_micros(captured_at_raw)

    if default_zone_id is not None:
        default_tz_err = timezone_error(default_zone_id, pg_tz_names)
        if default_tz_err:
            errors.append(f"Invalid --default-timezone: {default_tz_err}")

    # Samples can disprove monotonicity but cannot exclude an earlier forward jump and rollback.
    clock_ok = False
    if pg["outbox"]:
        try:
            pg_now = normalize_to_postgres_micros(pg["pg_now"])
            statement_at = normalize_to_postgres_micros(pg["statement_at"])
            latest = normalize_to_postgres_micros(pg["latest_write"])
            clock_ok = latest <= pg_now <= statement_at <= captured_at_micro
        except (KeyError, TypeError, ValueError, OverflowError):
            pass
        if not clock_ok:
            errors.append(f"Blocked (UnknownOutcome): PG clock rollback or missing clock evidence: "
                          f"latest_write={pg.get('latest_write')} now={pg.get('pg_now')} "
                          f"statement={pg.get('statement_at')} export={captured_at_raw}")

    agents_by_id: Dict[int, Dict[str, Any]] = {int(a["agent_id"]): a for a in pg["agents"]}
    latest_state_by_agent: Dict[int, Dict[str, Any]] = {int(r["agent_id"]): r for r in pg["latest_state"]}

    # -----------------------------------------------------------------------
    # 1. Audit Redis runtime silence & undrained controls/leases/terminals
    # -----------------------------------------------------------------------
    for aid, raw_turn in sorted(redis_snap.turns.items()):
        errors.append(f"Blocked (Redis): live turn lease still exists for agent {aid}: {raw_turn[:120]}")
    if redis_snap.watchdog_turn_states:
        errors.append(
            f"Blocked (Redis): watchdog turn_states is non-empty ({sorted(redis_snap.watchdog_turn_states.keys())})."
        )
    if redis_snap.watchdog_claims:
        errors.append(
            f"Blocked (Redis): watchdog claims is non-empty ({sorted(redis_snap.watchdog_claims.keys())})."
        )
    if redis_snap.watchdog_active_turns:
        errors.append(
            f"Blocked (Redis): watchdog active_turns is non-empty ({sorted(redis_snap.watchdog_active_turns)})."
        )
    if redis_snap.terminal_leases:
        errors.append(
            f"Blocked (Redis): active terminal leases still present ({sorted(redis_snap.terminal_leases)}). Drain terminals first."
        )
    if redis_snap.terminal_outbox:
        errors.append(
            f"Blocked (Redis): {len(redis_snap.terminal_outbox)} undrained entries in terminal-event-outbox."
        )
    for ref, meta in sorted(redis_snap.terminal_meta.items()):
        if meta.get("status") == "running":
            errors.append(f"Blocked (Redis): terminal {ref} is still running. Drain terminals first.")
        elif (meta.get("status") not in ("exited", "killed") or meta.get("ref", ref) != ref
              or not TERMINAL_REF_RE.fullmatch(ref) or _parse_int64_field(meta.get("updatedAtMs")) is None
              or (meta.get("status") == "exited" and _parse_int64_field(meta.get("exitCode")) is None)):
            errors.append(f"Blocked (Redis): terminal {ref} has invalid v9 status or exit metadata.")

    preserved_redis_controls_count = 0
    for aid, items in sorted(redis_snap.controls.items()):
        for idx, raw_item in enumerate(items):
            try:
                ctrl = json.loads(raw_item)
            except Exception as exc:
                errors.append(f"Blocked (Redis): malformed JSON in agent {aid} :controls[{idx}]: {exc}")
                continue
            if not isinstance(ctrl, dict):
                errors.append(f"Blocked (Redis): non-object element in agent {aid} :controls[{idx}].")
                continue
            ctype = ctrl.get("type")
            if ctype == "await_timeout":
                errors.append(
                    f"Blocked (Redis): queued legacy await_timeout in agent {aid} :controls[{idx}] "
                    f"(commandId={ctrl.get('commandId')!r}). Drain under v9 before migrating."
                )
            elif ctype == "fail_turn":
                errors.append(
                    f"Blocked (Redis): unsettled fail_turn (Stop recovery) in agent {aid} :controls[{idx}] "
                    f"(commandId={ctrl.get('commandId')!r}). Drain under v9 before migrating."
                )
            elif _is_v8_completion_clear_pending(ctrl):
                errors.append(
                    f"Blocked (Redis): retired v8 from_completion=true clear_pending in agent {aid} :controls[{idx}]."
                )
            elif ctype not in V9_IMMEDIATE_CONTROL_TYPES:
                errors.append(
                    f"Blocked (Redis): unknown control type {ctype!r} in agent {aid} :controls[{idx}]."
                )
            else:
                preserved_redis_controls_count += 1

    # -----------------------------------------------------------------------
    # 2. Audit latest unstable_snapshot & active PendingAwaitRecord set
    # -----------------------------------------------------------------------
    all_terminal_refs, verified_terminal_exits = _extract_terminal_refs_and_exits(
        pg, redis_snap, agents_by_id, extra_verified_exits
    )

    latest_unstable_rows: List[Dict[str, Any]] = []
    # (agent_id, call_id) -> wait info dict
    active_waits: Dict[Tuple[int, str], Dict[str, Any]] = {}

    payloads: List[Tuple[str, str, str]] = [
        ("outbox_control", f"pg_wakeup_outbox id={row['id']}", row["payload_hex"]) for row in pg["outbox"]
    ]
    for row in pg["latest_unstable"]:
        aid = int(row["agent_id"])
        agent = agents_by_id.get(aid)
        if agent is None:
            errors.append(f"Corrupt PG state: unstable_snapshot exists for missing agent {aid}.")
            continue
        try:
            raw_bytes, _, arr = decode_hex_json(row["payload_hex"])
        except Exception as exc:
            errors.append(f"Corrupt PG state: agent {aid} unstable_snapshot invalid JSON: {exc}")
            continue
        if not isinstance(arr, list):
            errors.append(f"Corrupt PG state: agent {aid} unstable_snapshot is not a JSON array.")
            continue

        latest_unstable_rows.append(
            {
                "agent_id": aid,
                "commit_id": int(row["commit_id"]),
                "commit_index": int(row["commit_index"]),
                "ordinal": int(row["ordinal"]),
                "payload_hex": row["payload_hex"],
                "sha256": hashlib.sha256(raw_bytes).hexdigest(),
            }
        )

        st = latest_state_by_agent.get(aid)
        state_type = st["type"] if st else None
        state_idx = int(st["commit_index"]) if st else None
        pending_idx = int(row["commit_index"])
        is_active = len(arr) > 0 and (state_type != "error" or (state_idx is not None and pending_idx > state_idx))

        fk = agent["frontier_kind"]
        if is_active:
            payloads.append(("unstable_snapshot", f"unstable_snapshot agent={aid} commit={row['commit_id']}", row["payload_hex"]))
            all_await = all(isinstance(el, dict) and el.get("type") in ("await_event", "spawn_terminal_await") for el in arr)
            expected_fk = "await_pending" if all_await else "tool_pending"
            if fk != expected_fk:
                errors.append(
                    f"Blocked (PG frontier mismatch): agent {aid} has frontier_kind={fk!r} but active snapshot expects {expected_fk!r}."
                )
        else:
            if fk in ("await_pending", "tool_pending"):
                errors.append(
                    f"Blocked (PG frontier mismatch): agent {aid} has frontier_kind={fk!r} but latest unstable_snapshot is not active."
                )
            continue

        for elem in arr:
            if not isinstance(elem, dict):
                errors.append(f"Corrupt PG state: non-object element in agent {aid} active unstable_snapshot.")
                continue
            etype = elem.get("type")
            if etype == "spawn_terminal":
                # V9 PendingSpawnTerminal has no ticket, ref or durable pre-dispatch marker.
                reason = "no durable proof of non-dispatch" if isinstance(elem.get("arguments"), dict) else "missing or malformed arguments"
                errors.append(f"Blocked (UnknownOutcome): spawn_terminal ({aid}, {elem.get('call_id')!r}): {reason}.")
                continue
            if etype not in ("await_event", "spawn_terminal_await"):
                continue
            args_obj = elem.get("arguments")
            if not isinstance(args_obj, dict) or not args_obj:
                errors.append(f"Blocked (UnknownOutcome): active {etype} on agent {aid} missing arguments.")
                continue
            call_id = elem.get("call_id")
            if not isinstance(call_id, str) or not call_id:
                errors.append(f"Blocked: active {etype} on agent {aid} missing non-empty call_id.")
                continue
            key = (aid, call_id)
            if key in active_waits:
                errors.append(f"Blocked: duplicate active wait call_id={call_id!r} on agent {aid}.")
                continue

            raw_timeout_at = elem.get("timeout_at")
            if etype == "spawn_terminal_await":
                if (not isinstance(args_obj.get("cmd"), str) or not args_obj["cmd"].strip()
                        or not isinstance(args_obj.get("name"), str) or not args_obj["name"].strip()
                        or type(args_obj.get("timeout")) is not int or not 0 < args_obj["timeout"] < 2**63
                        or not isinstance(elem.get("started_at"), str)):
                    errors.append(f"Blocked (UnknownOutcome): malformed spawn_terminal_await ({aid}, {call_id}).")
                    continue
                tref = elem.get("terminal_id")
                if not isinstance(tref, str) or not TERMINAL_REF_RE.match(tref):
                    errors.append(f"Blocked: spawn_terminal_await ({aid}, {call_id}) has invalid terminal_id={tref!r}.")
                    continue
                all_terminal_refs.add(tref)
                if not isinstance(raw_timeout_at, str) or not raw_timeout_at:
                    errors.append(f"Blocked: spawn_terminal_await ({aid}, {call_id}) missing required timeout_at.")
                    continue
                try:
                    parse_iso_instant_ns(elem["started_at"])
                    norm_exp = normalize_to_postgres_micros(raw_timeout_at)
                    ceil_due = ceil_micros(raw_timeout_at)
                except ValueError as exc:
                    errors.append(f"Blocked: spawn_terminal_await ({aid}, {call_id}) invalid timeout_at: {exc}")
                    continue
                exit_pair = verified_terminal_exits.get(tref)
                if exit_pair is None:
                    errors.append(
                        f"Blocked: spawn_terminal_await ({aid}, {call_id}) terminal {tref} has no verifiable terminal exit state. Drain active terminals under v9 first."
                    )
                    continue
                active_waits[key] = {
                    "agent_id": aid,
                    "epoch": int(agent["cache_nonce"]),
                    "record_type": etype,
                    "call_id": call_id,
                    "partition": "scheduled",
                    "raw_timeout_at": raw_timeout_at,
                    "expires_at": norm_exp,
                    "job_scheduled_at": ceil_due,
                    "terminal_ref": tref,
                    "terminal_exit_json": exit_pair[0],
                    "terminal_occurred_at": exit_pair[1],
                    "outbox_id": None,
                }
            else:
                # await_event: enforce PendingAwait invariants (timeout_at presence vs arguments & armed_for_agent_id).
                events = args_obj.get("events", [])
                timeout = args_obj.get("timeout")
                message = args_obj.get("message", args_obj.get("name"))
                if (not isinstance(message, str) or not message.strip() or not isinstance(events, list)
                        or not all(isinstance(ev, dict) and isinstance(ev.get("type"), str) for ev in events)
                        or (timeout is None and not events)
                        or (timeout is not None and (type(timeout) is not int or timeout <= 0 or events))):
                    errors.append(f"Blocked (UnknownOutcome): malformed await_event ({aid}, {call_id}) arguments.")
                    continue
                has_arg_timeout = timeout is not None or any(ev["type"] == "timeout" for ev in events)
                if raw_timeout_at is None:
                    if has_arg_timeout:
                        errors.append(
                            f"Blocked: await_event ({aid}, {call_id}) has timeout in arguments but missing timeout_at."
                        )
                        continue
                    if elem.get("armed_for_agent_id") is not None:
                        errors.append(
                            f"Blocked: await_event ({aid}, {call_id}) has armed_for_agent_id without timeout_at."
                        )
                        continue
                    active_waits[key] = {
                        "agent_id": aid,
                        "epoch": int(agent["cache_nonce"]),
                        "record_type": etype,
                        "call_id": call_id,
                        "partition": "no_timeout",
                        "raw_timeout_at": None,
                        "expires_at": None,
                        "job_scheduled_at": None,
                        "terminal_ref": None,
                        "terminal_exit_json": None,
                        "terminal_occurred_at": None,
                        "outbox_id": None,
                    }
                else:
                    if not has_arg_timeout:
                        errors.append(
                            f"Blocked: await_event ({aid}, {call_id}) carries timeout_at={raw_timeout_at!r} without timeout in arguments."
                        )
                        continue
                    try:
                        norm_exp = normalize_to_postgres_micros(raw_timeout_at)
                        ceil_due = ceil_micros(raw_timeout_at)
                    except ValueError as exc:
                        errors.append(f"Blocked: await_event ({aid}, {call_id}) invalid timeout_at: {exc}")
                        continue
                    active_waits[key] = {
                        "agent_id": aid,
                        "epoch": int(agent["cache_nonce"]),
                        "record_type": etype,
                        "call_id": call_id,
                        "partition": "scheduled",
                        "raw_timeout_at": raw_timeout_at,
                        "expires_at": norm_exp,
                        "job_scheduled_at": ceil_due,
                        "terminal_ref": None,
                        "terminal_exit_json": None,
                        "terminal_occurred_at": None,
                        "outbox_id": None,
                    }

    # -----------------------------------------------------------------------
    # 3. Audit every pg_wakeup_outbox row with strict v9 codec (1-to-1 wait match)
    # -----------------------------------------------------------------------
    try:
        errors.extend(audit_payloads(payloads))
    except (ValueError, OSError) as exc:
        errors.append(f"Blocked (v9 Kotlin codec): {exc}")

    manifest_outbox_rows: List[Dict[str, Any]] = []
    matched_wait_keys: Set[Tuple[int, str]] = set()

    for row in pg["outbox"]:
        oid = int(row["id"])
        aid = int(row["agent_id"])
        cmd_id = row["command_id"]
        if not row["deliver_after_finite"] or not row["created_at_finite"]:
            errors.append(f"Blocked (outbox): row id={oid} has non-finite deliver_after/created_at.")
            continue
        deliver_after = normalize_to_postgres_micros(row["deliver_after"])
        created_at = normalize_to_postgres_micros(row["created_at"])

        try:
            raw_bytes, _, payload = decode_hex_json(row["payload_hex"])
        except Exception as exc:
            errors.append(f"Blocked (outbox): row id={oid} command_id={cmd_id!r} invalid JSON payload: {exc}")
            continue

        if not isinstance(payload, dict):
            errors.append(f"Blocked (outbox): row id={oid} command_id={cmd_id!r} payload is not a JSON object.")
            continue

        ptype = payload.get("type")
        if ptype in V9_IMMEDIATE_CONTROL_TYPES:
            errors.append(
                f"Blocked (outbox): undrained immediate row id={oid} agent={aid} command_id={cmd_id!r} type={ptype!r}. "
                "Drain ALL immediate outbox obligations under v9 regardless of age before migrating."
            )
            continue

        if ptype != "await_timeout":
            errors.append(
                f"Blocked (outbox): unknown control type {ptype!r} on row id={oid} agent={aid} command_id={cmd_id!r}."
            )
            continue

        agent = agents_by_id.get(aid)
        if agent is None:
            errors.append(f"Blocked (outbox): await_timeout row id={oid} references missing agent {aid}.")
            continue

        payload_cmd = payload.get("commandId")
        payload_epoch = _parse_int64_field(payload.get("targetEpoch"))
        payload_call = payload.get("call_id")
        if (
            not isinstance(payload_cmd, str)
            or payload_cmd != cmd_id
            or payload_epoch is None
            or payload_epoch < 1
            or not isinstance(payload_call, str)
            or not payload_call
        ):
            errors.append(
                f"Blocked (outbox): malformed await_timeout fields on row id={oid} "
                f"(commandId={payload_cmd!r}, targetEpoch={payload.get('targetEpoch')!r}, call_id={payload_call!r})."
            )
            continue

        expected_cmd = f"await-timeout:{payload_epoch}:{payload_call}"
        if cmd_id != expected_cmd:
            errors.append(
                f"Blocked (outbox): row id={oid} command_id={cmd_id!r} != canonical {expected_cmd!r}."
            )
            continue

        if payload_epoch != int(agent["cache_nonce"]):
            errors.append(
                f"Blocked (outbox): stale-epoch await_timeout row id={oid} agent={aid} "
                f"targetEpoch={payload_epoch} != agents.cache_nonce={agent['cache_nonce']}."
            )
            continue

        wkey = (aid, payload_call)
        wait = active_waits.get(wkey)
        if wait is None:
            errors.append(
                f"Blocked (outbox): orphan await_timeout row id={oid} agent={aid} call_id={payload_call!r} "
                "has no matching active PendingAwaitRecord in latest unstable_snapshot."
            )
            continue
        if wait["partition"] != "scheduled":
            errors.append(
                f"Blocked (outbox): await_timeout row id={oid} matches no_timeout wait ({aid}, {payload_call!r})."
            )
            continue
        if wkey in matched_wait_keys:
            errors.append(f"Blocked (outbox): duplicate await_timeout row id={oid} for ({aid}, {payload_call!r}).")
            continue

        if deliver_after != wait["expires_at"]:
            errors.append(
                f"Blocked (outbox): row id={oid} deliver_after={deliver_after.to_utc_iso()} != "
                f"normalizeToPostgresMicros(timeout_at={wait['raw_timeout_at']!r})={wait['expires_at'].to_utc_iso()}."
            )
            continue

        # L1 evidence item 3: Redis dedup checks (System + legacy unscoped).
        if cmd_id in redis_snap.admission_system.get(aid, set()):
            errors.append(
                f"Blocked (Redis dedup): System dedup key already exists for active wait outbox id={oid} "
                f"agent={aid} command_id={cmd_id!r}. Manual audit required."
            )
            continue
        if cmd_id in redis_snap.admission_legacy.get(aid, set()):
            errors.append(
                f"Blocked (Redis dedup): legacy unscoped dedup key already exists for active wait outbox id={oid} "
                f"agent={aid} command_id={cmd_id!r}. Manual audit required."
            )
            continue

        # L1 evidence item 3: not-claimable proof (missing Redis key is NEVER proof!).
        if deliver_after > captured_at_micro and clock_ok and audited_monotonic_clock:
            proof = "future_deliver_after"
        elif oid in audited_undelivered_ids:
            proof = "audited_durable_undelivered"
        else:
            errors.append(
                f"Blocked (claimability): UnknownOutcome for await_timeout row id={oid} agent={aid} command_id={cmd_id!r} "
                f"(deliver_after={deliver_after.to_utc_iso()}, captured_at={captured_at_micro.to_utc_iso()}); "
                "no verified future deadline with --audited-monotonic-clock "
                "and lacks audited durable non-delivery evidence (absence of Redis keys is not proof). "
                "Re-enable v9 drain and re-freeze."
            )
            continue

        matched_wait_keys.add(wkey)
        wait["outbox_id"] = oid
        manifest_outbox_rows.append(
            {
                "id": oid,
                "agent_id": aid,
                "command_id": cmd_id,
                "deliver_after": deliver_after.to_utc_iso(),
                "created_at": created_at.to_utc_iso(),
                "payload_hex": row["payload_hex"],
                "sha256": hashlib.sha256(raw_bytes).hexdigest(),
                "classification": "audited_await_timeout",
                "target_epoch": payload_epoch,
                "call_id": payload_call,
                "not_claimable_proof": proof,
            }
        )

    # Reverse 1-to-1 check: every scheduled active wait MUST have matched an audited outbox row,
    # and no active wait may have a Redis System/legacy dedup trace!
    for wkey, wait in sorted(active_waits.items()):
        aid, call_id = wkey
        cmd_id = f"await-timeout:{wait['epoch']}:{call_id}"
        if cmd_id in redis_snap.admission_system.get(aid, set()) or cmd_id in redis_snap.admission_legacy.get(aid, set()):
            errors.append(
                f"Blocked (Redis dedup): dedup evidence exists for active wait ({aid}, {call_id!r}) command_id={cmd_id!r}."
            )
        if wait["partition"] == "scheduled" and wait["outbox_id"] is None:
            errors.append(
                f"Blocked (wait/outbox mismatch): active scheduled wait ({aid}, {call_id!r}) has timeout_at="
                f"{wait['raw_timeout_at']!r} but no matching pg_wakeup_outbox row (likely already claimed/in-flight). "
                "Drain under v9 and re-freeze."
            )

    # -----------------------------------------------------------------------
    # 4. Audit latest ask_user_snapshot (block pending synchronous_cli asks)
    # -----------------------------------------------------------------------
    latest_ask_rows: List[Dict[str, Any]] = []
    checked_asks: List[Dict[str, Any]] = []
    agents_with_pending_ask: Set[int] = set()

    for row in pg["latest_ask"]:
        aid = int(row["agent_id"])
        agent = agents_by_id.get(aid)
        if agent is None:
            errors.append(f"Corrupt PG state: ask_user_snapshot exists for missing agent {aid}.")
            continue
        try:
            raw_bytes, _, arr = decode_hex_json(row["payload_hex"])
        except Exception as exc:
            errors.append(f"Corrupt PG state: agent {aid} ask_user_snapshot invalid JSON: {exc}")
            continue
        if not isinstance(arr, list):
            errors.append(f"Corrupt PG state: agent {aid} ask_user_snapshot is not a JSON array.")
            continue

        latest_ask_rows.append(
            {
                "agent_id": aid,
                "commit_id": int(row["commit_id"]),
                "commit_index": int(row["commit_index"]),
                "ordinal": int(row["ordinal"]),
                "payload_hex": row["payload_hex"],
                "sha256": hashlib.sha256(raw_bytes).hexdigest(),
            }
        )

        seen_ask_ids: Set[int] = set()
        for entry in arr:
            if not isinstance(entry, dict):
                errors.append(f"Corrupt PG state: non-object entry in agent {aid} ask_user_snapshot.")
                continue
            ask_id = _parse_int64_field(entry.get("ask_id"))
            if ask_id is None or ask_id <= 0:
                errors.append(f"Corrupt PG state: invalid ask_id={entry.get('ask_id')!r} on agent {aid}.")
                continue
            if ask_id in seen_ask_ids:
                errors.append(f"Corrupt PG state: duplicate ask_id={ask_id} on agent {aid}.")
                continue
            seen_ask_ids.add(ask_id)

            has_answer = entry.get("answer") is not None
            has_cancelled = entry.get("cancelled") is not None
            if has_answer and has_cancelled:
                errors.append(f"Corrupt PG state: ask ({aid}, {ask_id}) has both answer and cancelled.")
                continue
            if has_answer or has_cancelled:
                # Settled historical ask: do NOT re-emit event or interest.
                continue

            delivery_mode = entry.get("delivery_mode") or "steer_turn"
            agents_with_pending_ask.add(aid)
            if delivery_mode == "synchronous_cli":
                errors.append(
                    f"Blocked (sync ask): agent {aid} ask_id={ask_id} is a pending synchronous_cli ask. "
                    "Drain or cancel in-flight synchronous CLI asks before migrating."
                )
            elif delivery_mode == "steer_turn":
                checked_asks.append(
                    {
                        "agent_id": aid,
                        "epoch": int(agent["cache_nonce"]),
                        "ask_id": ask_id,
                        "delivery_mode": "steer_turn",
                    }
                )
            else:
                errors.append(f"Blocked (ask): unknown delivery_mode={delivery_mode!r} on agent {aid} ask_id={ask_id}.")

    for aid, agent in sorted(agents_by_id.items()):
        expected_pending = aid in agents_with_pending_ask
        if bool(agent["has_pending_ask"]) != expected_pending:
            errors.append(
                f"Blocked (PG ask projection mismatch): agent {aid} has_pending_ask={agent['has_pending_ask']} "
                f"but latest ask_user_snapshot pending={expected_pending}."
            )

    # -----------------------------------------------------------------------
    # 5. Audit schedules (finite trigger_at, valid zone, real 5-field cron parse)
    # -----------------------------------------------------------------------
    checked_schedules: List[Dict[str, Any]] = []
    for sc in pg["schedules"]:
        sid = int(sc["schedule_id"])
        root_aid = int(sc["root_agent_id"])
        if not sc["trigger_at_finite"] or sc["trigger_at"] is None:
            errors.append(f"Blocked (schedule): schedule_id={sid} has NULL or non-finite trigger_at={sc['trigger_at']!r}.")
            continue
        trig = normalize_to_postgres_micros(sc["trigger_at"])
        raw_cron = sc.get("cron")
        if raw_cron is None:
            checked_schedules.append(
                {
                    "schedule_id": sid,
                    "root_agent_id": root_aid,
                    "spec_type": "one_shot",
                    "cron": None,
                    "zone_id": None,
                    "scheduled_at": trig.to_utc_iso(),
                }
            )
        else:
            trimmed_cron = raw_cron.strip(" ")  # PostgreSQL btrim; L0 handles syntax whitespace.
            zone_id = schedule_zones.get(sid, default_zone_id)
            if zone_id is None:
                errors.append(f"Blocked (schedule): schedule_id={sid} needs --default-timezone or --schedule-zone.")
                continue
            tz_err = timezone_error(zone_id, pg_tz_names)
            if tz_err is not None:
                errors.append(f"Blocked (schedule): schedule_id={sid} invalid timezone: {tz_err}")
                continue
            checked_schedules.append(
                {
                    "schedule_id": sid,
                    "root_agent_id": root_aid,
                    "spec_type": "cron",
                    "cron": trimmed_cron,
                    "zone_id": zone_id,
                    "scheduled_at": trig.to_utc_iso(),
                }
            )

    if not errors:
        try:
            audit_cron_schedules(checked_schedules)
        except (ValueError, OSError) as exc:
            errors.append(f"Blocked (schedule): {exc}")

    # -----------------------------------------------------------------------
    # 6. Compute Kodex UUIDv8 terminal_ref_seq high-water mark (skip v4)
    # -----------------------------------------------------------------------
    checked_terminal_refs: List[Dict[str, Any]] = []
    max_v8_seq = 0
    for ref in sorted(all_terminal_refs):
        seq = decode_v8_terminal_seq(ref)
        if seq is not None and seq > max_v8_seq:
            max_v8_seq = seq
        checked_terminal_refs.append({"terminal_ref": ref, "v8_sequence": seq})

    checked_waits_list: List[Dict[str, Any]] = []
    for (_, _), w in sorted(active_waits.items(), key=lambda kv: (kv[0][0], kv[0][1])):
        checked_waits_list.append(
            {
                "agent_id": w["agent_id"],
                "epoch": w["epoch"],
                "record_type": w["record_type"],
                "call_id": w["call_id"],
                "partition": w["partition"],
                "raw_timeout_at": w["raw_timeout_at"],
                "expires_at": w["expires_at"].to_utc_iso() if w["expires_at"] is not None else None,
                "job_scheduled_at": w["job_scheduled_at"].to_utc_iso() if w["job_scheduled_at"] is not None else None,
                "outbox_id": w["outbox_id"],
                "terminal_ref": w["terminal_ref"],
                "terminal_exit_json": w["terminal_exit_json"],
                "terminal_occurred_at": w["terminal_occurred_at"],
            }
        )

    manifest_report: Dict[str, Any] = {
        "ok": len(errors) == 0,
        "manifest_version": 2,
        "target_schema": target_schema,
        "default_zone_id": default_zone_id,
        "clock_evidence": {"pg_now": pg.get("pg_now"), "statement_at": pg.get("statement_at"),
                           "latest_write": pg.get("latest_write"), "audited_monotonic": audited_monotonic_clock},
        "captured_at": captured_at_micro.to_utc_iso(),
        "redis_audited": True,
        "no_live_leases_verified": len(redis_snap.turns) == 0 and len(redis_snap.watchdog_claims) == 0,
        "no_pending_sync_asks_verified": not any("Blocked (sync ask)" in e for e in errors),
        "summary": {
            "agents": len(agents_by_id),
            "latest_unstable_snapshots": len(latest_unstable_rows),
            "latest_ask_snapshots": len(latest_ask_rows),
            "audited_outbox_rows": len(manifest_outbox_rows),
            "checked_waits_scheduled": sum(1 for w in checked_waits_list if w["partition"] == "scheduled"),
            "checked_waits_no_timeout": sum(1 for w in checked_waits_list if w["partition"] == "no_timeout"),
            "checked_waits_early_resolved_terminal": sum(
                1 for w in checked_waits_list if w["record_type"] == "spawn_terminal_await"
            ),
            "checked_asks_pending_async": len(checked_asks),
            "checked_schedules": len(checked_schedules),
            "preserved_redis_controls": preserved_redis_controls_count,
            "observed_terminal_refs": len(checked_terminal_refs),
            "max_v8_terminal_seq": max_v8_seq,
        },
        "latest_unstable": latest_unstable_rows,
        "latest_ask": latest_ask_rows,
        "outbox": manifest_outbox_rows,
        "checked_waits": checked_waits_list,
        "checked_asks": checked_asks,
        "checked_schedules": checked_schedules,
        "checked_terminal_refs": checked_terminal_refs,
        "errors": errors,
    }

    if errors:
        return manifest_report, errors, None

    staging_sql = render_pg_temp_staging_sql(manifest_report)
    return manifest_report, errors, staging_sql


def render_pg_temp_staging_sql(manifest: Dict[str, Any]) -> str:
    lines: List[str] = [
        "-- Auto-generated by scripts/maintenance/export-v9-migration-manifest.py",
        "-- Consumed inside the single ACID transaction of scripts/maintenance/v9-to-v10.sql.",
        "",
        "CREATE TEMP TABLE v9_manifest_meta (",
        "    manifest_version INTEGER NOT NULL,",
        "    target_schema TEXT NOT NULL,",
        "    default_zone_id TEXT,",
        "    captured_at TIMESTAMPTZ NOT NULL,",
        "    audited_monotonic_clock BOOLEAN NOT NULL,",
        "    redis_audited BOOLEAN NOT NULL,",
        "    no_live_leases_verified BOOLEAN NOT NULL,",
        "    no_pending_sync_asks_verified BOOLEAN NOT NULL",
        ") ON COMMIT DROP;",
        "",
        "INSERT INTO pg_temp.v9_manifest_meta VALUES ("
        f"{int(manifest['manifest_version'])}, "
        f"{sql_utf8_text(manifest['target_schema'])}, "
        f"{sql_utf8_text(manifest['default_zone_id']) if manifest['default_zone_id'] else 'NULL'}, "
        f"{sql_lit(manifest['captured_at'])}::timestamptz, "
        f"{'TRUE' if manifest['clock_evidence']['audited_monotonic'] else 'FALSE'}, "
        "TRUE, TRUE, TRUE);",
        "",
        "CREATE TEMP TABLE v9_manifest_latest_unstable (",
        "    agent_id INTEGER NOT NULL PRIMARY KEY,",
        "    commit_id BIGINT NOT NULL,",
        "    commit_index INTEGER NOT NULL,",
        "    ordinal INTEGER NOT NULL,",
        "    payload_utf8 BYTEA NOT NULL",
        ") ON COMMIT DROP;",
    ]
    for r in manifest["latest_unstable"]:
        lines.append(
            "INSERT INTO pg_temp.v9_manifest_latest_unstable VALUES ("
            f"{r['agent_id']}, {r['commit_id']}, {r['commit_index']}, {r['ordinal']}, "
            f"pg_catalog.decode('{r['payload_hex']}', 'hex'));"
        )

    lines.extend([
        "",
        "CREATE TEMP TABLE v9_manifest_latest_ask (",
        "    agent_id INTEGER NOT NULL PRIMARY KEY,",
        "    commit_id BIGINT NOT NULL,",
        "    commit_index INTEGER NOT NULL,",
        "    ordinal INTEGER NOT NULL,",
        "    payload_utf8 BYTEA NOT NULL",
        ") ON COMMIT DROP;",
    ])
    for r in manifest["latest_ask"]:
        lines.append(
            "INSERT INTO pg_temp.v9_manifest_latest_ask VALUES ("
            f"{r['agent_id']}, {r['commit_id']}, {r['commit_index']}, {r['ordinal']}, "
            f"pg_catalog.decode('{r['payload_hex']}', 'hex'));"
        )

    lines.extend([
        "",
        "CREATE TEMP TABLE v9_manifest_outbox (",
        "    id BIGINT NOT NULL PRIMARY KEY,",
        "    agent_id INTEGER NOT NULL,",
        "    command_id TEXT NOT NULL,",
        "    deliver_after TIMESTAMPTZ NOT NULL,",
        "    created_at TIMESTAMPTZ NOT NULL,",
        "    payload_utf8 BYTEA NOT NULL,",
        "    classification TEXT NOT NULL,",
        "    target_epoch BIGINT NOT NULL,",
        "    call_id TEXT NOT NULL,",
        "    not_claimable_proof TEXT NOT NULL",
        ") ON COMMIT DROP;",
    ])
    for r in manifest["outbox"]:
        lines.append(
            "INSERT INTO pg_temp.v9_manifest_outbox VALUES ("
            f"{r['id']}, {r['agent_id']}, {sql_utf8_text(r['command_id'])}, "
            f"{sql_lit(r['deliver_after'])}::timestamptz, {sql_lit(r['created_at'])}::timestamptz, "
            f"pg_catalog.decode('{r['payload_hex']}', 'hex'), "
            f"{sql_lit(r['classification'])}, {r['target_epoch']}, {sql_utf8_text(r['call_id'])}, "
            f"{sql_lit(r['not_claimable_proof'])});"
        )

    lines.extend([
        "",
        "CREATE TEMP TABLE v9_checked_waits (",
        "    agent_id INTEGER NOT NULL,",
        "    epoch BIGINT NOT NULL,",
        "    record_type TEXT NOT NULL,",
        "    call_id TEXT NOT NULL,",
        "    partition TEXT NOT NULL,",
        "    raw_timeout_at TEXT,",
        "    expires_at TIMESTAMPTZ,",
        "    job_scheduled_at TIMESTAMPTZ,",
        "    outbox_id BIGINT,",
        "    terminal_ref TEXT,",
        "    terminal_exit_json TEXT,",
        "    terminal_occurred_at TIMESTAMPTZ,",
        "    PRIMARY KEY (agent_id, call_id)",
        ") ON COMMIT DROP;",
    ])
    for w in manifest["checked_waits"]:
        raw_t = "NULL" if w["raw_timeout_at"] is None else sql_utf8_text(w["raw_timeout_at"])
        exp_t = "NULL" if w["expires_at"] is None else f"{sql_lit(w['expires_at'])}::timestamptz"
        job_t = "NULL" if w["job_scheduled_at"] is None else f"{sql_lit(w['job_scheduled_at'])}::timestamptz"
        oid_v = "NULL" if w["outbox_id"] is None else str(w["outbox_id"])
        tref = "NULL" if w["terminal_ref"] is None else sql_lit(w["terminal_ref"])
        texit = "NULL" if w["terminal_exit_json"] is None else sql_utf8_text(w["terminal_exit_json"])
        tocc = "NULL" if w["terminal_occurred_at"] is None else f"{sql_lit(w['terminal_occurred_at'])}::timestamptz"
        lines.append(
            "INSERT INTO pg_temp.v9_checked_waits VALUES ("
            f"{w['agent_id']}, {w['epoch']}, {sql_lit(w['record_type'])}, {sql_utf8_text(w['call_id'])}, "
            f"{sql_lit(w['partition'])}, {raw_t}, {exp_t}, {job_t}, {oid_v}, {tref}, {texit}, {tocc});"
        )

    lines.extend([
        "",
        "CREATE TEMP TABLE v9_checked_asks (",
        "    agent_id INTEGER NOT NULL,",
        "    epoch BIGINT NOT NULL,",
        "    ask_id INTEGER NOT NULL,",
        "    delivery_mode TEXT NOT NULL,",
        "    PRIMARY KEY (agent_id, ask_id)",
        ") ON COMMIT DROP;",
    ])
    for a in manifest["checked_asks"]:
        lines.append(
            "INSERT INTO pg_temp.v9_checked_asks VALUES ("
            f"{a['agent_id']}, {a['epoch']}, {a['ask_id']}, {sql_lit(a['delivery_mode'])});"
        )

    lines.extend([
        "",
        "CREATE TEMP TABLE v9_checked_schedules (",
        "    schedule_id BIGINT NOT NULL PRIMARY KEY,",
        "    root_agent_id INTEGER NOT NULL,",
        "    spec_type TEXT NOT NULL,",
        "    cron TEXT,",
        "    zone_id TEXT,",
        "    scheduled_at TIMESTAMPTZ NOT NULL",
        ") ON COMMIT DROP;",
    ])
    for sc in manifest["checked_schedules"]:
        cron_v = "NULL" if sc["cron"] is None else sql_utf8_text(sc["cron"])
        zone_v = "NULL" if sc["zone_id"] is None else sql_utf8_text(sc["zone_id"])
        lines.append(
            "INSERT INTO pg_temp.v9_checked_schedules VALUES ("
            f"{sc['schedule_id']}, {sc['root_agent_id']}, {sql_lit(sc['spec_type'])}, "
            f"{cron_v}, {zone_v}, {sql_lit(sc['scheduled_at'])}::timestamptz);"
        )

    lines.extend([
        "",
        "CREATE TEMP TABLE v9_checked_terminal_refs (",
        "    terminal_ref TEXT NOT NULL PRIMARY KEY,",
        "    v8_sequence BIGINT",
        ") ON COMMIT DROP;",
    ])
    for r in manifest["checked_terminal_refs"]:
        seq_v = "NULL" if r["v8_sequence"] is None else str(r["v8_sequence"])
        lines.append(
            f"INSERT INTO pg_temp.v9_checked_terminal_refs VALUES ({sql_lit(r['terminal_ref'])}, {seq_v});"
        )

    lines.append("")
    return "\n".join(lines)


def preflight_v11() -> None:
    """Exercise both JVM bridges even if the eventual export has no waits or cron jobs."""
    maintenance = Path(__file__).resolve().parent
    for path in (
        maintenance / "v9-to-v10.sql",
        maintenance / "v10-to-v11.sql",
        maintenance.parent.parent / "agent-core/storage/postgres/src/main/resources/cloud-v11.sql",
    ):
        with path.open("rb") as sql:
            if not sql.read(1):
                raise ValueError(f"Empty migration input: {path}")
    errors = audit_payloads([("unstable_snapshot", "preflight", b"[]".hex())])
    if errors:
        raise ValueError(errors[0])
    audit_cron_schedules([{
        "schedule_id": 1, "spec_type": "cron", "zone_id": "Asia/Shanghai",
        "scheduled_at": "2030-07-01T09:30:00Z", "cron": "30 9 * * 1-5",
    }])


def build_arg_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        description="Export and validate the Kodex PG v9 -> v10 migration manifest."
    )
    p.add_argument("--database-url", help="PostgreSQL libpq connection URL")
    p.add_argument("--pg-host", help="PostgreSQL host")
    p.add_argument("--pg-port", type=int, help="PostgreSQL port")
    p.add_argument("--pg-db", help="PostgreSQL database name")
    p.add_argument("--pg-user", help="PostgreSQL user")
    p.add_argument("--pg-password", help="PostgreSQL password (prefer PGPASSWORD env var)")
    p.add_argument("--pg-sslmode", help="PostgreSQL sslmode (prefer PGSSLMODE env var)")
    p.add_argument("--psql-bin", default="psql", help="Path to psql binary (default: psql)")
    p.add_argument(
        "--schema", "--target-schema", dest="schema", default="public",
        help="Target PostgreSQL schema (default: public)",
    )
    p.add_argument("--redis-url", help="Live Redis URL (redis:// or rediss://)")
    p.add_argument("--redis-turn-prefix", default="kodex:turn", help="Redis turn key prefix (default: kodex:turn)")
    p.add_argument(
        "--redis-terminal-prefix", default="kodex:env-terminal:v1",
        help="Redis environment terminal key prefix (default: kodex:env-terminal:v1)",
    )
    p.add_argument(
        "--redis-dump-json",
        help="Offline Redis audit snapshot JSON file (alternative to --redis-url for drills/tests)",
    )
    p.add_argument(
        "--default-timezone",
        help="Original deployment IANA timezone, required for v9 cron schedules without explicit overrides",
    )
    p.add_argument(
        "--audited-monotonic-clock", action="store_true",
        help="Attest that PG clock history was audited from outbox creation through v9 worker shutdown",
    )
    p.add_argument(
        "--schedule-zone", action="append", default=[],
        help="Per-schedule timezone override in '<schedule_id>=<IANA_zone>' form (repeatable)",
    )
    p.add_argument(
        "--audited-undelivered-outbox-ids", default="",
        help="Comma-separated outbox IDs backed by audited durable non-delivery evidence (L1 evidence #3)",
    )
    p.add_argument(
        "--verified-terminal-exits-json",
        help="Optional JSON file mapping terminal_ref -> {name, command, status, exit_code, occurred_at, agent_id?, environment_id?}",
    )
    p.add_argument("--manifest-json", help="Output path for deterministic JSON manifest/audit report")
    p.add_argument("--staging-sql", help="Output path for pg_temp staging SQL consumed by v9-to-v10.sql")
    p.add_argument("--check-only", action="store_true", help="Audit only; do not write --staging-sql")
    p.add_argument("--preflight-v11", action="store_true",
                   help="Check staged SQL inputs and run both JVM audit bridges offline; use alone")
    return p


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)
    if args.preflight_v11:
        if len(sys.argv[1:] if argv is None else argv) != 1:
            parser.error("--preflight-v11 must be used alone; it does not export a manifest.")
        try:
            preflight_v11()
        except (OSError, ValueError) as exc:
            parser.error(str(exc))
        print("Offline v11 preflight: SQL inputs readable; payload and schedule audits passed.")
        return 0

    if not args.redis_url and not args.redis_dump_json:
        args.redis_url = os.environ.get("KODEX_MIGRATION_REDIS_URL")
    if bool(args.redis_url) == bool(args.redis_dump_json):
        parser.error("Specify exactly one of --redis-url or --redis-dump-json for mandatory Redis audit.")

    schedule_zones: Dict[int, str] = {}
    for spec in args.schedule_zone:
        if "=" not in spec:
            parser.error(f"Invalid --schedule-zone {spec!r}; expected '<schedule_id>=<IANA_zone>'.")
        sid_str, zone = spec.split("=", 1)
        schedule_zones[int(sid_str)] = zone

    audited_ids: Set[int] = set()
    if args.audited_undelivered_outbox_ids.strip():
        for tok in args.audited_undelivered_outbox_ids.split(","):
            tok = tok.strip()
            if tok:
                audited_ids.add(int(tok))

    extra_exits: Dict[str, Dict[str, Any]] = {}
    if args.verified_terminal_exits_json:
        with open(args.verified_terminal_exits_json, "r", encoding="utf-8") as fh:
            extra_exits = json.load(fh)

    pg_snapshot = fetch_pg_v9_snapshot(args)
    if args.redis_url:
        redis_snap = load_redis_snapshot_live(args.redis_url, args.redis_turn_prefix, args.redis_terminal_prefix)
    else:
        redis_snap = load_redis_snapshot_from_dump(args.redis_dump_json)

    report, errors, staging_sql = audit_and_build_manifest(
        pg=pg_snapshot,
        redis_snap=redis_snap,
        target_schema=args.schema,
        default_zone_id=args.default_timezone,
        audited_monotonic_clock=args.audited_monotonic_clock,
        schedule_zones=schedule_zones,
        audited_undelivered_ids=audited_ids,
        extra_verified_exits=extra_exits,
    )

    if args.manifest_json:
        with open(args.manifest_json, "w", encoding="utf-8") as fh:
            json.dump(report, fh, indent=2, sort_keys=True, ensure_ascii=False)
            fh.write("\n")

    if errors:
        if args.staging_sql and os.path.exists(args.staging_sql):
            os.remove(args.staging_sql)
        print(f"v9 -> v10 migration audit BLOCKED ({len(errors)} issue(s)):", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 2

    if not args.check_only and args.staging_sql:
        assert staging_sql is not None
        with open(args.staging_sql, "w", encoding="utf-8") as fh:
            fh.write(staging_sql)

    print(json.dumps(report["summary"], sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
